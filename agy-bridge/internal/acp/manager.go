package acp

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"os/exec"
	"runtime"
	"slices"
	"strings"
	"sync"
	"time"

	"agy-bridge/internal/config"
)

const (
	PoolStandard     = "standard"
	PoolSandbox      = "sandbox"
	PoolAppDirPrefix = "appdir:"

	AuthStatusUnknown         = "unknown"
	AuthStatusAuthenticated   = "authenticated"
	AuthStatusUnauthenticated = "unauthenticated"

	timeoutInitialize = 25 * time.Second
	timeoutList       = 40 * time.Second
	timeoutSessionOp  = 30 * time.Second
	timeoutConfigOp   = 15 * time.Second
	timeoutCancel     = 10 * time.Second
)

// PoolForAppDataDir returns the canonical pool name for an extra official `--app-data-dir`.
func PoolForAppDataDir(appDataDir string) string {
	dir := strings.TrimSpace(appDataDir)
	if dir == "" {
		return PoolStandard
	}
	return PoolAppDirPrefix + dir
}

// AppDataDirFromPool extracts the official `--app-data-dir` identifier from an extra pool name.
func AppDataDirFromPool(pool string) (string, bool) {
	if !strings.HasPrefix(pool, PoolAppDirPrefix) {
		return "", false
	}
	dir := strings.TrimSpace(strings.TrimPrefix(pool, PoolAppDirPrefix))
	if dir == "" {
		return "", false
	}
	return dir, true
}

// BuildOfficialAgyArgs constructs official unmodified `agy acp` CLI arguments for a pool.
func BuildOfficialAgyArgs(pool, primaryAppDataDir string, disableTelemetry bool) []string {
	args := []string{"acp", "--process-per-session"}
	if pool == PoolSandbox {
		args = append(args, "--sandbox")
	}
	appDataDir := strings.TrimSpace(primaryAppDataDir)
	if extraDir, ok := AppDataDirFromPool(pool); ok && extraDir != "" {
		appDataDir = extraDir
	}
	if appDataDir != "" {
		args = append(args, "--app-data-dir", appDataDir)
	}
	if disableTelemetry {
		args = append(args, "--disable-telemetry")
	}
	return args
}

// PermissionCallback handles an inbound `session/request_permission` JSON-RPC request from `agy acp`.
// CRITICAL: Implementations MUST NOT impose an auto-timeout; wait indefinitely until resolved or ctx cancelled.
type PermissionCallback func(ctx context.Context, poolName string, rpcID json.RawMessage, params json.RawMessage) (any, *RPCError)

// UpdateCallback receives normalized `session/update` notifications from `agy acp`.
type UpdateCallback func(poolName string, update *NormalizedUpdate)

// StatusCallback is invoked when `agy` readiness or authentication state changes.
type StatusCallback func(agyReady bool, authStatus string)

// ProcessFactory constructs an RPCClient for a given pool ("standard" or "sandbox").
// Defaults to spawning the unmodified official `agy acp --process-per-session [--sandbox]`.
type ProcessFactory func(poolName string, opts RPCOptions) (*RPCClient, error)

// ManagerOptions configures PoolManager.
type ManagerOptions struct {
	BinaryPath       string
	DefaultCwd       string   // Working directory for spawned `agy acp` processes (ensures projectless sessions map to default_cwd)
	AppDataDir       string   // Optional official `--app-data-dir` for primary standard/sandbox pools
	ExtraAppDataDirs []string // Optional additional official `--app-data-dir` pools to discover/resume sessions from
	ExtraEnv         []string
	ProxyEnv         []string
	DisableTelemetry bool
	Logger           *slog.Logger

	OnUpdate              UpdateCallback
	OnPermission          PermissionCallback
	OnServerStatus        StatusCallback
	OnSessionCreated      func(sessionID string)
	OnPoolExit            func(pool string, generation uint64, intentional bool)
	OnServerStatusSeq     func(ready bool, auth string, seq uint64)
	OnLateSessionCreated  func(ctx context.Context, pool string, generation uint64, client *RPCClient, sessionID string)
	OnDiscoveryQuarantine func(pool string)
	OnCreatesSettled      func(pool string)

	// Optional override for unit tests with mock stdio processes.
	ProcessFactory ProcessFactory
}

type poolState struct {
	name       string
	mu         sync.Mutex
	client     *RPCClient
	init       *InitializeResult
	generation uint64
	epoch      uint64
	flight     *poolInitFlight
}

// PoolManager orchestrates official `agy acp` process pools:
//   - standard pool (`agy acp --process-per-session [--app-data-dir <dir>]`)
//   - lazy sandbox pool (`agy acp --process-per-session --sandbox [--app-data-dir <dir>]`)
//   - optional extra `--app-data-dir` pools (`appdir:<dir>`) for discovering & resuming sessions from
//     other official Antigravity app data directories (e.g. `antigravity-cli` alongside `antigravity`),
//
// and transparently routes every sessionId to its owning pool.
type PoolManager struct {
	opts   ManagerOptions
	logger *slog.Logger

	standard   *poolState
	sandbox    *poolState
	extraMu    sync.Mutex
	extraPools map[string]*poolState

	envMu    sync.RWMutex
	proxyEnv []string

	metaMu          sync.RWMutex
	sessionPools    map[string]string             // sessionId -> "standard" | "sandbox"
	sessionMetas    map[string]*SessionMeta       // sessionId -> latest configOptions/modes
	sessionCommands map[string][]AvailableCommand // sessionId -> latest available_commands
	activePool      map[string]*RPCClient         // sessionId -> worker that loaded the session
	activating      map[string]chan struct{}      // sessionId -> current load/resume operation
	cachedTier      *QuotaTier                    // latest observed _meta.antigravity.tier

	lifeMu            sync.Mutex
	lifeCtx           context.Context
	lifeCancel        context.CancelFunc
	closing           bool
	initWG            sync.WaitGroup
	createWG          sync.WaitGroup
	clientGenerations map[*RPCClient]uint64
	sessionClients    map[string]*RPCClient
	sessionGens       map[string]uint64
	commandsRev       map[string]uint64
	forgottenSessions map[string]*RPCClient
	unresolvedCreates map[poolGeneration]int
	quarantinedPools  map[string]bool
	quarantineEpochs  map[string]uint64

	statusSeq         uint64
	statusQueue       []managerStatus
	statusDispatching bool
	statusMu          sync.RWMutex
	agyReady          bool
	authStatus        string
	agyVersion        string
	agentName         string
}

// NewPoolManager creates a new multi-pool ACP manager.
func NewPoolManager(opts ManagerOptions) *PoolManager {
	logger := opts.Logger
	if logger == nil {
		logger = slog.Default()
	}
	opts.DefaultCwd = strings.TrimSpace(opts.DefaultCwd)
	opts.AppDataDir = strings.TrimSpace(opts.AppDataDir)
	if len(opts.ExtraAppDataDirs) > 0 {
		seen := make(map[string]struct{}, len(opts.ExtraAppDataDirs)+1)
		if opts.AppDataDir != "" {
			seen[appDirKey(opts.AppDataDir)] = struct{}{}
		}
		clean := make([]string, 0, len(opts.ExtraAppDataDirs))
		for _, d := range opts.ExtraAppDataDirs {
			trimmed := strings.TrimSpace(d)
			if trimmed == "" {
				continue
			}
			k := appDirKey(trimmed)
			if _, dup := seen[k]; dup {
				continue
			}
			seen[k] = struct{}{}
			clean = append(clean, trimmed)
		}
		opts.ExtraAppDataDirs = clean
	}
	var initProxyEnv []string
	if opts.ProxyEnv != nil {
		initProxyEnv = make([]string, len(opts.ProxyEnv))
		copy(initProxyEnv, opts.ProxyEnv)
	}
	lifeCtx, lifeCancel := context.WithCancel(context.Background())
	return &PoolManager{
		lifeCtx: lifeCtx, lifeCancel: lifeCancel,
		clientGenerations: make(map[*RPCClient]uint64),
		sessionClients:    make(map[string]*RPCClient),
		sessionGens:       make(map[string]uint64),
		commandsRev:       make(map[string]uint64),
		forgottenSessions: make(map[string]*RPCClient),
		unresolvedCreates: make(map[poolGeneration]int),
		quarantinedPools:  make(map[string]bool),
		quarantineEpochs:  make(map[string]uint64),
		opts:              opts,
		logger:            logger,
		standard:          &poolState{name: PoolStandard},
		sandbox:           &poolState{name: PoolSandbox},
		extraPools:        make(map[string]*poolState),
		proxyEnv:          initProxyEnv,
		sessionPools:      make(map[string]string),
		sessionMetas:      make(map[string]*SessionMeta),
		sessionCommands:   make(map[string][]AvailableCommand),
		activePool:        make(map[string]*RPCClient),
		activating:        make(map[string]chan struct{}),
		authStatus:        AuthStatusUnknown,
	}
}

func appDirKey(dir string) string {
	if runtime.GOOS == "windows" {
		return strings.ToLower(strings.TrimSpace(dir))
	}
	return strings.TrimSpace(dir)
}

func (m *PoolManager) normalizePool(pool string) string {
	p := strings.TrimSpace(pool)
	if p == PoolSandbox {
		return PoolSandbox
	}
	if dir, ok := AppDataDirFromPool(p); ok {
		if m.opts.AppDataDir != "" && appDirKey(dir) == appDirKey(m.opts.AppDataDir) {
			return PoolStandard
		}
		return PoolAppDirPrefix + dir
	}
	return PoolStandard
}

// Start initializes the resident standard pool. Sandbox and extra pools stay lazy until needed.
func (m *PoolManager) Start(ctx context.Context) (*InitializeResult, error) {
	_, initRes, err := m.ensurePool(ctx, PoolStandard)
	if err != nil {
		if !m.IsPoolReady(PoolStandard) {
			m.updatePoolReadiness(m.standard, nil, m.PoolGeneration(PoolStandard), false)
		}
		return nil, err
	}
	return initRes, nil
}

// Close shuts down standard, sandbox, and any extra app-data-dir pools cleanly.
func (m *PoolManager) Close() error {
	m.lifeMu.Lock()
	m.closing = true
	m.lifeCancel()
	m.lifeMu.Unlock()
	err := m.closePools()
	m.initWG.Wait()
	m.createWG.Wait()
	return err
}

// Stop cancels admission and closes transports without waiting for callback
// producers. Server shutdown uses it to break pipes before draining producers.
func (m *PoolManager) Stop() error {
	m.lifeMu.Lock()
	m.closing = true
	m.lifeCancel()
	m.lifeMu.Unlock()
	return m.closePools()
}

// SetProxyEnv updates the resolved environment variables passed to newly spawned `agy acp` pools.
func (m *PoolManager) SetProxyEnv(env []string) {
	m.envMu.Lock()
	if env == nil {
		m.proxyEnv = nil
	} else {
		cp := make([]string, len(env))
		copy(cp, env)
		m.proxyEnv = cp
	}
	m.envMu.Unlock()
}

func (m *PoolManager) currentProxyEnv() []string {
	m.envMu.RLock()
	defer m.envMu.RUnlock()
	if m.proxyEnv == nil {
		return nil
	}
	cp := make([]string, len(m.proxyEnv))
	copy(cp, m.proxyEnv)
	return cp
}

// ReloadWithProxy updates the child process environment and gracefully closes running ACP pools
// so fresh `agy acp` workers pick up the updated proxy environment immediately.
func (m *PoolManager) ReloadWithProxy(env []string) error {
	m.SetProxyEnv(env)
	return m.closePools()
}

// RegisterSessionPool records which pool owns a session (e.g., restored from SQLite on boot).
func (m *PoolManager) RegisterSessionPool(sessionID, pool string) {
	pool = m.normalizePool(pool)
	m.metaMu.Lock()
	m.sessionPools[sessionID] = pool
	m.metaMu.Unlock()
}

// SessionPool returns the recorded pool for a session (defaulting to standard).
func (m *PoolManager) SessionPool(sessionID string) string {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	if p, ok := m.sessionPools[sessionID]; ok {
		return p
	}
	return PoolStandard
}

// CachedSessionMeta returns a deep copy of the most recently observed SessionMeta
// (configOptions, modes, and available commands) for a session.
func (m *PoolManager) CachedSessionMeta(sessionID string) *SessionMeta {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	sm := cloneSessionMeta(m.sessionMetas[sessionID])
	if sm != nil && len(sm.AvailableCommands) == 0 {
		if cmds := m.sessionCommands[sessionID]; len(cmds) > 0 {
			sm.AvailableCommands = cloneAvailableCommands(cmds)
		}
	}
	return sm
}

func (m *PoolManager) CachedConfigTemplate() *SessionConfigTemplate {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	ids := make([]string, 0, len(m.sessionMetas))
	for id := range m.sessionMetas {
		ids = append(ids, id)
	}
	slices.Sort(ids)
	for _, id := range ids {
		if tpl := NewSessionConfigTemplate(m.sessionMetas[id]); tpl != nil {
			return tpl
		}
	}
	return nil
}

// CachedAvailableCommands returns a copy of the latest slash commands received via
// ACP `available_commands_update` for sessionID (always non-nil slice).
func (m *PoolManager) CachedAvailableCommands(sessionID string) []AvailableCommand {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	cmds := m.sessionCommands[sessionID]
	if len(cmds) == 0 {
		return []AvailableCommand{}
	}
	return cloneAvailableCommands(cmds)
}

// CachedAvailableCommandsTemplate returns a copy of the first non-empty cached slash
// command list in deterministic sorted session-ID order, or nil if none is cached.
func (m *PoolManager) CachedAvailableCommandsTemplate() []AvailableCommand {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	ids := make([]string, 0, len(m.sessionCommands))
	for id := range m.sessionCommands {
		ids = append(ids, id)
	}
	slices.Sort(ids)
	for _, id := range ids {
		if cmds := m.sessionCommands[id]; len(cmds) > 0 {
			return cloneAvailableCommands(cmds)
		}
	}
	return nil
}

// MirrorAvailableCommands copies cached slash commands from a backing ACP session ID
// to a logical bridge session ID (used when a rewound session points to a fresh ACP session).
func (m *PoolManager) MirrorAvailableCommands(fromSessionID, toSessionID string) {
	if fromSessionID == "" || toSessionID == "" || fromSessionID == toSessionID {
		return
	}
	m.metaMu.Lock()
	defer m.metaMu.Unlock()
	if cmds, exists := m.sessionCommands[fromSessionID]; exists {
		m.sessionCommands[toSessionID] = cloneAvailableCommands(cmds)
		m.commandsRev[toSessionID] = m.commandsRev[fromSessionID]
	}
}

func cloneAvailableCommands(cmds []AvailableCommand) []AvailableCommand {
	if cmds == nil {
		return nil
	}
	out := make([]AvailableCommand, len(cmds))
	copy(out, cmds)
	return out
}

// CachedTier returns a copy of the most recently observed subscription tier from
// ACP session/new, session/load, or session/resume `_meta.antigravity.tier`.
func (m *PoolManager) CachedTier() *QuotaTier {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	return cloneQuotaTier(m.cachedTier)
}

func cloneQuotaTier(t *QuotaTier) *QuotaTier {
	if t == nil {
		return nil
	}
	cp := *t
	return &cp
}

func cloneSessionMeta(sm *SessionMeta) *SessionMeta {
	if sm == nil {
		return nil
	}
	cp := *sm
	cp.ConfigOptions = cloneConfigOptions(sm.ConfigOptions)
	if sm.Modes != nil {
		cp.Modes = make([]ModeOption, len(sm.Modes))
		copy(cp.Modes, sm.Modes)
	}
	cp.Tier = cloneQuotaTier(sm.Tier)
	cp.AvailableCommands = cloneAvailableCommands(sm.AvailableCommands)
	return &cp
}

func cloneConfigOptions(opts []ConfigOption) []ConfigOption {
	if opts == nil {
		return nil
	}
	out := make([]ConfigOption, len(opts))
	for i, opt := range opts {
		cp := opt
		if opt.Options != nil {
			cp.Options = make([]ConfigOptionChoice, len(opt.Options))
			copy(cp.Options, opt.Options)
		}
		out[i] = cp
	}
	return out
}

// Status returns current agy readiness, auth status, and detected agent version.
func (m *PoolManager) Status() (agyReady bool, authStatus string, agyVersion string) {
	m.statusMu.RLock()
	defer m.statusMu.RUnlock()
	return m.agyReady, m.authStatus, m.agyVersion
}

// AuthStatus returns the last known auth status.
func (m *PoolManager) AuthStatus() string {
	m.statusMu.RLock()
	defer m.statusMu.RUnlock()
	return m.authStatus
}

// ListSessions calls `session/list` on the standard pool and any configured extra `--app-data-dir`
// pools in parallel, stamping each returned SessionListItem with its owning pool name.
func (m *PoolManager) ListSessions(ctx context.Context) ([]SessionListItem, error) {
	items, _, err := m.ListSessionsWithPools(ctx)
	return items, err
}

// ListSessionsWithPools calls `session/list` on the standard pool and any configured extra
// `--app-data-dir` pools in parallel, returning the merged items and the set of pools whose query succeeded.
func (m *PoolManager) ListSessionsWithPools(ctx context.Context) ([]SessionListItem, map[string]bool, error) {
	if len(m.opts.ExtraAppDataDirs) == 0 {
		items, err := m.listSessionsInPool(ctx, PoolStandard)
		if err != nil {
			return nil, nil, err
		}
		return items, map[string]bool{PoolStandard: true}, nil
	}

	poolNames := make([]string, 0, 1+len(m.opts.ExtraAppDataDirs))
	poolNames = append(poolNames, PoolStandard)
	for _, dir := range m.opts.ExtraAppDataDirs {
		poolNames = append(poolNames, PoolForAppDataDir(dir))
	}

	type outcome struct {
		pool  string
		items []SessionListItem
		err   error
	}
	results := make([]outcome, len(poolNames))
	var wg sync.WaitGroup
	for i, pn := range poolNames {
		wg.Add(1)
		go func(idx int, poolName string) {
			defer wg.Done()
			items, err := m.listSessionsInPool(ctx, poolName)
			results[idx] = outcome{pool: poolName, items: items, err: err}
		}(i, pn)
	}
	wg.Wait()

	anySuccess := false
	listedPools := make(map[string]bool, len(poolNames))
	seen := make(map[string]struct{})
	merged := make([]SessionListItem, 0)
	for _, res := range results {
		if res.err != nil {
			m.logger.Warn("acp session/list failed for pool", "pool", res.pool, "err", res.err)
			continue
		}
		anySuccess = true
		listedPools[res.pool] = true
		for _, it := range res.items {
			if it.SessionID == "" {
				continue
			}
			if _, dup := seen[it.SessionID]; dup {
				continue
			}
			seen[it.SessionID] = struct{}{}
			merged = append(merged, it)
		}
	}

	if !anySuccess {
		return nil, nil, results[0].err
	}
	return merged, listedPools, nil
}

func (m *PoolManager) listSessionsInPool(ctx context.Context, pool string) ([]SessionListItem, error) {
	pool = m.normalizePool(pool)
	cl, _, err := m.ensurePool(ctx, pool)
	if err != nil {
		return nil, err
	}

	callCtx, cancel := withDefaultTimeout(ctx, timeoutList)
	defer cancel()

	var raw struct {
		Sessions []SessionListItem `json:"sessions"`
	}
	if err := cl.Call(callCtx, "session/list", map[string]any{}, &raw); err != nil {
		return nil, m.classifyRPCErrorForClient(cl, err)
	}
	m.markAuthenticatedForClient(cl)
	for i := range raw.Sessions {
		raw.Sessions[i].Pool = pool
	}
	return raw.Sessions, nil
}

// NewSession calls `session/new` on either the standard or sandbox pool,
// optionally forwarding validated additionalDirectories when non-empty.
func (m *PoolManager) NewSession(ctx context.Context, cwd string, sandbox bool, additionalDirs ...string) (*SessionMeta, error) {
	pool := PoolStandard
	if sandbox {
		pool = PoolSandbox
	}
	return m.NewSessionInPool(ctx, cwd, pool, additionalDirs...)
}

// NewSessionInPool calls `session/new` on an explicit pool ("standard", "sandbox", or "appdir:<dir>"),
// optionally forwarding validated additionalDirectories when non-empty.
func (m *PoolManager) NewSessionInPool(ctx context.Context, cwd, pool string, additionalDirs ...string) (*SessionMeta, error) {
	meta, _, err := m.NewSessionInPoolWithGen(ctx, pool, cwd, additionalDirs)
	return meta, err
}

// NewSessionInPoolWithGen calls `session/new` on an explicit pool ("standard", "sandbox", or "appdir:<dir>")
// and returns the parsed SessionMeta together with the owning pool generation.
func (m *PoolManager) NewSessionInPoolWithGen(ctx context.Context, pool, cwd string, additionalDirs []string) (*SessionMeta, uint64, error) {
	return m.NewSessionInPoolAssigned(ctx, pool, cwd, additionalDirs, nil)
}

type SessionCreateHooks struct {
	Assigned func(*RPCClient, uint64) bool
	Late     func(context.Context, string, uint64, *RPCClient, string)
	Finished func(*RPCClient, uint64, string, bool)
}

// NewSessionInPoolAssigned identifies the owning client before a request is sent.
func (m *PoolManager) NewSessionInPoolAssigned(ctx context.Context, pool, cwd string, additionalDirs []string, onGen func(*RPCClient, uint64) bool) (*SessionMeta, uint64, error) {
	return m.NewSessionInPoolWithHooks(ctx, pool, cwd, additionalDirs, SessionCreateHooks{Assigned: onGen})
}

func (m *PoolManager) NewSessionInPoolWithHooks(ctx context.Context, pool, cwd string, additionalDirs []string, hooks SessionCreateHooks) (*SessionMeta, uint64, error) {
	m.lifeMu.Lock()
	if m.closing {
		m.lifeMu.Unlock()
		return nil, 0, ErrClientClosed
	}
	m.createWG.Add(1)
	m.lifeMu.Unlock()
	var finishOnce sync.Once
	var producerClient *RPCClient
	var producerGen uint64
	var completedSID string
	var abandoned bool
	finishProducer := func() {
		finishOnce.Do(func() {
			if hooks.Finished != nil {
				hooks.Finished(producerClient, producerGen, completedSID, abandoned)
			}
			m.createWG.Done()
		})
	}
	pool = m.normalizePool(pool)
	cl, _, gen, err := m.ensurePoolWithGen(ctx, pool)
	producerClient, producerGen = cl, gen
	if err != nil {
		finishProducer()
		return nil, 0, err
	}
	if hooks.Assigned != nil && !hooks.Assigned(cl, gen) {
		finishProducer()
		return nil, gen, context.Canceled
	}
	key := poolGeneration{pool, gen}
	m.metaMu.Lock()
	m.unresolvedCreates[key]++
	m.metaMu.Unlock()
	settle := func(uncertain bool) {
		if uncertain {
			m.QuarantineDiscoveryPool(pool)
		}
		m.metaMu.Lock()
		m.unresolvedCreates[key]--
		if m.unresolvedCreates[key] == 0 {
			delete(m.unresolvedCreates, key)
		}
		m.metaMu.Unlock()
		if m.opts.OnCreatesSettled != nil {
			m.opts.OnCreatesSettled(pool)
		}
		finishProducer()
	}
	callCtx, cancel := withDefaultTimeout(ctx, timeoutSessionOp)
	defer cancel()
	params := map[string]any{"cwd": cwd, "mcpServers": []any{}}
	if len(additionalDirs) > 0 {
		params["additionalDirectories"] = additionalDirs
	}
	var raw map[string]json.RawMessage
	detached, err := cl.CallWithLateHandler(callCtx, "session/new", params, &raw, func(resp rpcResponse) {
		var lateRaw map[string]json.RawMessage
		var decodeErr error
		if resp.Err == nil {
			if len(resp.Result) > 0 && strings.TrimSpace(string(resp.Result)) != "null" {
				decodeErr = json.Unmarshal(resp.Result, &lateRaw)
			}
		}
		meta := parseSessionMetaRaw(lateRaw)
		completedSID, abandoned = meta.SessionID, true
		if meta.SessionID != "" {
			if m.opts.OnSessionCreated != nil {
				m.opts.OnSessionCreated(meta.SessionID)
			}
			cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), timeoutCancel)
			if hooks.Late != nil {
				hooks.Late(cleanupCtx, pool, gen, cl, meta.SessionID)
			} else if m.opts.OnLateSessionCreated != nil {
				m.opts.OnLateSessionCreated(cleanupCtx, pool, gen, cl, meta.SessionID)
			} else {
				_ = m.CloseSessionOnClient(cleanupCtx, cl, meta.SessionID)
			}
			cleanupCancel()
		}
		// Quarantine discovery whenever a possibly-sent create finishes without a usable sessionId
		// (stream EOF, malformed/non-object JSON result, or empty-ID success such as {} / [] / null).
		uncertain := resp.Sent && meta.SessionID == "" && (resp.StreamEnded || resp.Err == nil || decodeErr != nil)
		settle(uncertain)
	})
	if err != nil {
		if !detached {
			settle(errors.Is(err, errDecodeResult) || errors.Is(err, errAmbiguousStreamEnd))
		}
		return nil, gen, m.classifyClientRPCError(cl, pool, gen, err)
	}
	meta := parseSessionMetaRaw(raw)
	if meta.SessionID == "" {
		settle(true)
		return nil, gen, errors.New("acp session/new returned empty sessionId")
	}
	if m.opts.OnSessionCreated != nil {
		m.opts.OnSessionCreated(meta.SessionID)
	}
	m.metaMu.Lock()
	delete(m.forgottenSessions, meta.SessionID)
	m.sessionPools[meta.SessionID] = pool
	if cmds := m.sessionCommands[meta.SessionID]; len(cmds) > 0 && len(meta.AvailableCommands) == 0 {
		meta.AvailableCommands = cloneAvailableCommands(cmds)
	}
	m.sessionMetas[meta.SessionID] = cloneSessionMeta(&meta)
	m.activePool[meta.SessionID] = cl
	m.sessionClients[meta.SessionID] = cl
	m.sessionGens[meta.SessionID] = gen
	if meta.Tier != nil {
		m.cachedTier = cloneQuotaTier(meta.Tier)
	}
	m.metaMu.Unlock()
	completedSID = meta.SessionID
	m.markClientAuthenticated(cl, pool, gen)
	settle(false)
	return cloneSessionMeta(&meta), gen, nil
}

// IsSessionLive reports whether sessionID is still registered and active on the live client
// matching pool and generation.
func (m *PoolManager) IsSessionLive(sessionID, pool string, generation uint64) bool {
	if strings.TrimSpace(sessionID) == "" {
		return false
	}
	ps := m.getPoolState(pool)
	ps.mu.Lock()
	cl := ps.client
	curGen := ps.generation
	ps.mu.Unlock()
	if cl == nil || cl.IsClosed() || curGen != generation {
		return false
	}
	m.metaMu.RLock()
	live := m.activePool[sessionID] == cl && m.sessionMetas[sessionID] != nil
	m.metaMu.RUnlock()
	return live
}

// PoolGeneration returns the current spawn generation counter for pool.
func (m *PoolManager) PoolGeneration(pool string) uint64 {
	ps := m.getPoolState(pool)
	ps.mu.Lock()
	defer ps.mu.Unlock()
	return ps.generation
}

// IsPoolReady reports whether pool currently has an initialized, open RPC client.
func (m *PoolManager) IsPoolReady(pool string) bool {
	ps := m.getPoolState(pool)
	ps.mu.Lock()
	defer ps.mu.Unlock()
	return ps.client != nil && !ps.client.IsClosed()
}

// ActivateSession ensures a historical session is loaded/resumed inside its ACP pool.
// If preferResume is true (e.g. Bridge already has cached events in SQLite), tries `session/resume`
// first to avoid replaying duplicate history, falling back to `session/load`.
func (m *PoolManager) ActivateSession(ctx context.Context, sessionID, cwd, pool string, preferResume bool) (*SessionMeta, error) {
	meta, _, err := m.activateSession(ctx, sessionID, cwd, pool, preferResume)
	return meta, err
}

func (m *PoolManager) activateSession(ctx context.Context, sessionID, cwd, pool string, preferResume bool) (*SessionMeta, *RPCClient, error) {
	if pool == "" {
		pool = m.SessionPool(sessionID)
	}
	pool = m.normalizePool(pool)
	m.RegisterSessionPool(sessionID, pool)

	var cl *RPCClient
	for {
		var err error
		cl, _, err = m.ensurePool(ctx, pool)
		if err != nil {
			return nil, nil, err
		}
		m.metaMu.Lock()
		if m.activePool[sessionID] == cl && m.sessionMetas[sessionID] != nil {
			meta := cloneSessionMeta(m.sessionMetas[sessionID])
			m.metaMu.Unlock()
			return meta, cl, nil
		}
		if done := m.activating[sessionID]; done != nil {
			m.metaMu.Unlock()
			select {
			case <-done:
				continue
			case <-ctx.Done():
				return nil, nil, ctx.Err()
			}
		}
		done := make(chan struct{})
		m.activating[sessionID] = done
		m.metaMu.Unlock()
		defer func() {
			m.metaMu.Lock()
			delete(m.activating, sessionID)
			close(done)
			m.metaMu.Unlock()
		}()
		break
	}

	callCtx, cancel := withDefaultTimeout(ctx, timeoutSessionOp)
	defer cancel()

	params := map[string]any{
		"sessionId":  sessionID,
		"cwd":        cwd,
		"mcpServers": []any{},
	}

	methods := []string{"session/load", "session/resume"}
	if preferResume {
		methods = []string{"session/resume", "session/load"}
	}

	var raw map[string]json.RawMessage
	var lastErr error
	for _, method := range methods {
		raw = nil
		err := cl.Call(callCtx, method, params, &raw)
		if err == nil {
			lastErr = nil
			break
		}
		lastErr = m.classifyRPCErrorForClient(cl, err)
		if IsAuthRequiredError(lastErr) {
			return nil, nil, lastErr
		}
		m.logger.Debug("acp activate fallback", "method", method, "session_id", sessionID, "err", err)
	}
	if lastErr != nil {
		return nil, nil, lastErr
	}
	m.markAuthenticatedForClient(cl)

	meta := parseSessionMetaRaw(raw)
	if meta.SessionID == "" {
		meta.SessionID = sessionID
	}

	m.metaMu.Lock()
	delete(m.forgottenSessions, sessionID)
	m.sessionPools[sessionID] = pool
	if cmds := m.sessionCommands[sessionID]; len(cmds) > 0 && len(meta.AvailableCommands) == 0 {
		meta.AvailableCommands = cloneAvailableCommands(cmds)
	}
	m.sessionMetas[sessionID] = cloneSessionMeta(&meta)
	m.activePool[sessionID] = cl
	m.sessionClients[sessionID] = cl
	m.sessionGens[sessionID] = m.clientGenerations[cl]
	if meta.Tier != nil {
		m.cachedTier = cloneQuotaTier(meta.Tier)
	}
	m.metaMu.Unlock()

	return cloneSessionMeta(&meta), cl, nil
}

// CloseSession closes an ACP session and cleans up its pool routing state.
func (m *PoolManager) CloseSession(ctx context.Context, sessionID string) error {
	cl, gen, _ := m.SessionOwner(sessionID)
	err := m.CloseSessionOnClient(ctx, cl, sessionID)
	m.ForgetSession(sessionID, cl, gen)
	return err
}

// CloseSessionOnClient never routes a retired ID to a replacement worker.
func (m *PoolManager) CloseSessionOnClient(ctx context.Context, cl *RPCClient, sessionID string) error {
	if cl == nil || !cl.Alive() {
		return nil
	}
	callCtx, cancel := withDefaultTimeout(ctx, timeoutSessionOp)
	defer cancel()
	return cl.Call(callCtx, "session/close", map[string]any{"sessionId": sessionID}, nil)
}

// Prompt sends a `session/prompt` turn and blocks until `agy acp` finishes the turn or ctx is cancelled.
// Streaming tokens arrive asynchronously via OnUpdate; permission prompts arrive via OnPermission.
func (m *PoolManager) Prompt(ctx context.Context, sessionID string, blocks []PromptBlock) (*PromptResult, error) {
	pool := m.SessionPool(sessionID)
	cl, _, err := m.ensurePool(ctx, pool)
	if err != nil {
		return nil, err
	}
	return m.prompt(ctx, cl, sessionID, blocks)
}

// PromptSession resumes an existing session on the same ACP worker that will run its prompt.
func (m *PoolManager) PromptSession(ctx context.Context, sessionID, cwd, pool string, blocks []PromptBlock) (*PromptResult, error) {
	activateCtx, cancel := context.WithTimeout(ctx, timeoutSessionOp)
	_, cl, err := m.activateSession(activateCtx, sessionID, cwd, pool, true)
	cancel()
	if err != nil {
		return nil, err
	}
	return m.prompt(ctx, cl, sessionID, blocks)
}

func (m *PoolManager) prompt(ctx context.Context, cl *RPCClient, sessionID string, blocks []PromptBlock) (*PromptResult, error) {
	var res PromptResult
	params := map[string]any{
		"sessionId": sessionID,
		"prompt":    blocks,
	}
	if err := cl.Call(ctx, "session/prompt", params, &res); err != nil {
		return nil, m.classifyRPCErrorForClient(cl, err)
	}
	m.markAuthenticatedForClient(cl)
	return &res, nil
}

// Cancel sends `session/cancel` to interrupt an active turn.
func (m *PoolManager) Cancel(ctx context.Context, sessionID string) error {
	pool := m.SessionPool(sessionID)
	ps := m.getPoolState(pool)
	ps.mu.Lock()
	cl := ps.client
	ps.mu.Unlock()
	if cl == nil || !cl.Alive() {
		return nil
	}

	callCtx, cancel := withDefaultTimeout(ctx, timeoutCancel)
	defer cancel()

	return cl.NotifyContext(callCtx, "session/cancel", map[string]any{"sessionId": sessionID})
}

// SetConfig updates model, thinking_level (mapped to ACP `thought_level`), and/or mode on a session.
// Returns the refreshed SessionMeta with updated dynamic configOptions.
func (m *PoolManager) SetConfig(ctx context.Context, sessionID, model, thinkingLevel, mode string) (*SessionMeta, error) {
	pool := m.SessionPool(sessionID)
	cl, _, err := m.ensurePool(ctx, pool)
	if err != nil {
		return nil, err
	}

	meta := m.CachedSessionMeta(sessionID)
	if meta == nil {
		meta = &SessionMeta{SessionID: sessionID}
	}
	return m.setConfig(ctx, cl, meta, sessionID, model, thinkingLevel, mode)
}

// SetSessionConfig resumes an existing session on the worker that will change its configuration.
func (m *PoolManager) SetSessionConfig(ctx context.Context, sessionID, cwd, pool, model, thinkingLevel, mode string) (*SessionMeta, error) {
	meta, cl, err := m.activateSession(ctx, sessionID, cwd, pool, true)
	if err != nil {
		return nil, err
	}
	return m.setConfig(ctx, cl, meta, sessionID, model, thinkingLevel, mode)
}

func (m *PoolManager) setConfig(ctx context.Context, cl *RPCClient, meta *SessionMeta, sessionID, model, thinkingLevel, mode string) (*SessionMeta, error) {
	applyConfigOption := func(configID, value string) error {
		callCtx, cancel := withDefaultTimeout(ctx, timeoutConfigOp)
		defer cancel()
		var raw map[string]json.RawMessage
		err := cl.Call(callCtx, "session/set_config_option", map[string]any{
			"sessionId": sessionID,
			"configId":  configID,
			"value":     value,
		}, &raw)
		if err != nil {
			return m.classifyRPCErrorForClient(cl, err)
		}
		if len(raw) > 0 {
			updated := parseSessionMetaRaw(raw)
			if len(updated.ConfigOptions) > 0 {
				meta.ConfigOptions = updated.ConfigOptions
				if updated.FindThinkingOption() == nil {
					meta.CurrentThinkingLevel = ""
				}
			}
			if len(updated.Modes) > 0 {
				meta.Modes = updated.Modes
			}
			if updated.CurrentModel != "" {
				meta.CurrentModel = updated.CurrentModel
			}
			if updated.CurrentThinkingLevel != "" {
				meta.CurrentThinkingLevel = updated.CurrentThinkingLevel
			}
			if updated.CurrentModeID != "" {
				meta.CurrentModeID = updated.CurrentModeID
			}
		}
		return nil
	}

	persistMeta := func() {
		m.metaMu.Lock()
		if cmds, ok := m.sessionCommands[sessionID]; ok {
			meta.AvailableCommands = cloneAvailableCommands(cmds)
		}
		m.sessionMetas[sessionID] = cloneSessionMeta(meta)
		m.metaMu.Unlock()
	}
	dirty := false

	// Order matters per probe finding: changing model updates valid thought_level options.
	if model != "" {
		if err := applyConfigOption(meta.ModelConfigID(), model); err != nil {
			return nil, err
		}
		if meta.CurrentModel == "" {
			meta.CurrentModel = model
		}
		dirty = true
	}

	if thinkingLevel != "" {
		if err := applyConfigOption(meta.ThinkingConfigID(), thinkingLevel); err != nil {
			if dirty {
				persistMeta()
			}
			return nil, err
		}
		if meta.CurrentThinkingLevel == "" {
			meta.CurrentThinkingLevel = thinkingLevel
		}
		dirty = true
	}

	if mode != "" {
		callCtx, cancel := withDefaultTimeout(ctx, timeoutConfigOp)
		err := cl.Call(callCtx, "session/set_mode", map[string]any{
			"sessionId": sessionID,
			"modeId":    mode,
		}, nil)
		cancel()
		if err != nil {
			// Fallback to config option "mode" if set_mode isn't accepted by a specific server.
			if err2 := applyConfigOption("mode", mode); err2 != nil {
				if dirty {
					persistMeta()
				}
				return nil, m.classifyRPCErrorForClient(cl, err)
			}
		} else {
			meta.CurrentModeID = mode
			for i := range meta.ConfigOptions {
				if meta.ConfigOptions[i].ID == "mode" || meta.ConfigOptions[i].Category == "mode" {
					meta.ConfigOptions[i].CurrentValue = mode
				}
			}
		}
	}

	persistMeta()
	return cloneSessionMeta(meta), nil
}

// Probe runs a one-shot `initialize` (+ optional `session/list` auth check) against `agy acp`
// and cleanly terminates the process. Ideal for `agy-bridge doctor --probe`.
func Probe(ctx context.Context, binaryPath string, extraEnv []string, disableTelemetry bool, sandbox bool, logger *slog.Logger) (*InitializeResult, string, error) {
	return ProbeWithProxyEnv(ctx, binaryPath, extraEnv, nil, disableTelemetry, sandbox, logger)
}

// ProbeWithProxyEnv runs Probe using an explicit resolved child process environment (e.g. from sysproxy).
func ProbeWithProxyEnv(ctx context.Context, binaryPath string, extraEnv []string, proxyEnv []string, disableTelemetry bool, sandbox bool, logger *slog.Logger) (*InitializeResult, string, error) {
	return ProbeWithAppDataDir(ctx, binaryPath, "", extraEnv, proxyEnv, disableTelemetry, sandbox, logger)
}

// ProbeWithAppDataDir runs Probe using an optional official `--app-data-dir` and explicit child environment.
func ProbeWithAppDataDir(ctx context.Context, binaryPath, appDataDir string, extraEnv []string, proxyEnv []string, disableTelemetry bool, sandbox bool, logger *slog.Logger) (*InitializeResult, string, error) {
	mgr := NewPoolManager(ManagerOptions{
		BinaryPath:       binaryPath,
		AppDataDir:       appDataDir,
		ExtraEnv:         extraEnv,
		ProxyEnv:         proxyEnv,
		DisableTelemetry: disableTelemetry,
		Logger:           logger,
	})
	defer mgr.Close()

	pool := PoolStandard
	if sandbox {
		pool = PoolSandbox
	}
	_, initRes, err := mgr.ensurePool(ctx, pool)
	if err != nil {
		return nil, AuthStatusUnknown, err
	}

	// Check auth state via session/list (standard pool).
	if !sandbox {
		_, listErr := mgr.ListSessions(ctx)
		if listErr != nil {
			if IsAuthRequiredError(listErr) {
				return initRes, AuthStatusUnauthenticated, nil
			}
			return initRes, AuthStatusUnknown, listErr
		}
		return initRes, AuthStatusAuthenticated, nil
	}
	return initRes, AuthStatusUnknown, nil
}

func (m *PoolManager) getPoolState(pool string) *poolState {
	norm := m.normalizePool(pool)
	if norm == PoolSandbox {
		return m.sandbox
	}
	if strings.HasPrefix(norm, PoolAppDirPrefix) {
		m.extraMu.Lock()
		defer m.extraMu.Unlock()
		ps, ok := m.extraPools[norm]
		if !ok {
			ps = &poolState{name: norm}
			m.extraPools[norm] = ps
		}
		return ps
	}
	return m.standard
}

func (m *PoolManager) ensurePool(ctx context.Context, pool string) (*RPCClient, *InitializeResult, error) {
	cl, initRes, _, err := m.ensurePoolWithGen(ctx, pool)
	return cl, initRes, err
}

// BuildOfficialAgyCommand builds the exec.Cmd for spawning an official unmodified `agy acp` pool,
// ensuring defaultCwd exists and setting cmd.Dir so projectless ACP sessions always report defaultCwd
// instead of inheriting the bridge's launch directory.
func BuildOfficialAgyCommand(bin, pool, primaryAppDataDir, defaultCwd string, disableTelemetry bool, env []string) (*exec.Cmd, error) {
	if strings.TrimSpace(bin) == "" {
		bin = "agy"
	}
	args := BuildOfficialAgyArgs(pool, primaryAppDataDir, disableTelemetry)
	cmd := exec.Command(bin, args...)
	if dir := strings.TrimSpace(defaultCwd); dir != "" {
		safeDir, err := config.EnsureSafeWorkspaceDir(dir)
		if err != nil {
			return nil, fmt.Errorf("prepare acp default_cwd %q: %w", dir, err)
		}
		cmd.Dir = safeDir
	}
	if env != nil {
		envCopy := make([]string, len(env))
		copy(envCopy, env)
		cmd.Env = envCopy
	}
	return cmd, nil
}

// spawnOfficialAgy launches ONLY the unmodified official `agy acp` binary.
func (m *PoolManager) spawnOfficialAgy(pool string, opts RPCOptions) (*RPCClient, error) {
	var env []string
	if opts.Env != nil {
		env = opts.Env
	} else if len(m.opts.ExtraEnv) > 0 {
		env = append(os.Environ(), m.opts.ExtraEnv...)
	}
	defaultCwd := strings.TrimSpace(opts.Dir)
	if defaultCwd == "" {
		defaultCwd = m.opts.DefaultCwd
	}
	cmd, err := BuildOfficialAgyCommand(m.opts.BinaryPath, pool, m.opts.AppDataDir, defaultCwd, m.opts.DisableTelemetry, env)
	if err != nil {
		return nil, err
	}
	return StartProcessRPC(cmd, opts)
}

func (m *PoolManager) handleNotification(pool, method string, params json.RawMessage) {
	cl, gen := m.PoolClient(pool)
	m.handleClientNotification(pool, cl, gen, method, params)
}

func (m *PoolManager) handleInboundRequest(ctx context.Context, pool string, id json.RawMessage, method string, params json.RawMessage) (any, *RPCError) {
	if method == "session/request_permission" {
		if m.opts.OnPermission != nil {
			return m.opts.OnPermission(ctx, pool, id, params)
		}
		return nil, &RPCError{Code: -32603, Message: "permission handler not configured"}
	}
	return nil, &RPCError{Code: -32601, Message: fmt.Sprintf("unsupported client method %q", method)}
}

func (m *PoolManager) classifyRPCError(err error) error {
	if IsAuthRequiredError(err) {
		m.updateStatus(true, AuthStatusUnauthenticated)
		return fmt.Errorf("%w: %v", ErrAuthRequired, err)
	}
	return err
}

func (m *PoolManager) markAuthenticated() {
	m.updateStatus(true, AuthStatusAuthenticated)
}

func withDefaultTimeout(ctx context.Context, d time.Duration) (context.Context, context.CancelFunc) {
	if _, hasDeadline := ctx.Deadline(); hasDeadline {
		return ctx, func() {}
	}
	return context.WithTimeout(ctx, d)
}
