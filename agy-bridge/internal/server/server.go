package server

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode/utf8"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/agentviz"
	"agy-bridge/internal/config"
	"agy-bridge/internal/ecosystem"
	"agy-bridge/internal/fsgit"
	"agy-bridge/internal/permission"
	"agy-bridge/internal/store"
	"agy-bridge/internal/sysproxy"
)

// BridgeVersion is the agy-bridge runtime version injected at build time via ldflags.
// Intentionally decoupled from acp.ClientVersion (ToS Red Line 3 honest clientInfo).
var BridgeVersion = "dev"

const (
	maxEmbeddedTextBytes  = 128 * 1024       // 128 KiB inline embeddedContext threshold
	maxPromptAttachments  = 16               // Maximum distinct/raw attachment IDs accepted per prompt
	maxQueuedPromptBytes  = 64 * 1024 * 1024 // 64 MiB cap on retained expanded blocks per session queue
	sessionListSyncMinGap = 5 * time.Second
)

var errServerShuttingDown = errors.New("server is shutting down")

type sessionTurnState struct {
	gen                    uint64
	inFlight               int
	finishing              bool
	skipAutoDequeue        bool
	parkedWaitingSubagents bool
	lastUserMessage        string
	baseCheckpointRef      string
	startedAt              time.Time
	timing                 store.GenerationTiming
	swarmWaitToolIDs       map[string]bool
	openToolCalls          map[string]bool
	cancels                map[uint64]context.CancelFunc
	done                   chan struct{}
}

type sessionSyncFlight struct {
	done chan struct{}
	err  error
}

// Server wires HTTP REST endpoints, WebSocket Hub, SQLite Store, ACP PoolManager,
// permission queue, system proxy lifecycle, official ecosystem CLI, and read-only fsgit inspection.
type Server struct {
	cfgMu            sync.RWMutex
	cfg              *config.Config
	configPath       string
	lastSavedModTime time.Time
	localListenAddr  string
	remoteListenAddr string
	extraListenAddrs []string

	store       *store.Store
	acpMgr      *acp.PoolManager
	permQueue   *permission.Queue
	promptQueue *promptQueue
	eventMu     sync.Mutex // Keeps durable appends and live broadcasts in the same sequence order.
	hub         *Hub
	logger      *slog.Logger
	mux         *http.ServeMux
	handler     http.Handler

	tokenMu     sync.RWMutex
	tokenSHA256 string
	tokenGen    uint64

	turnsMu         sync.Mutex
	activeTurns     map[string]*sessionTurnState
	proxyReloading  bool
	proxyReloadDone chan struct{}
	sessionOpsMu    sync.Mutex
	sessionOps     map[string]*sessionOperations
	acpRewindMu    sync.RWMutex
	acpDiscoveryMu sync.RWMutex

	activityMu       sync.Mutex
	activityTrackers map[string]*agentviz.Tracker

	childParentsMu sync.RWMutex
	childParents   map[string]string // childSessionID -> parentSessionID

	acpAliasMu              sync.RWMutex
	acpToLogical            map[string]string                      // backing acp_session_id -> logical session_id
	retiredACPIDs           map[string]struct{}                    // replaced/ephemeral ACP IDs excluded from session/list sync
	warmACPIDs              map[string]struct{}                    // pre-warmed or not-yet-committed ACP IDs hidden from events & sync
	committedACPIDs         map[string]struct{}                    // logical & backing ACP IDs persisted in SQLite
	ephemeralACP            map[string]func(*acp.NormalizedUpdate) // active /btw ephemeral ACP update listeners
	inFlightSessionCreates  int
	sessionCreateEpoch      uint64
	syncDeferredAfterCreate bool
	lastDeferredSyncEpoch   uint64

	warmPool               *warmPool
	createOpsMu            sync.Mutex
	createOpsWG            sync.WaitGroup
	createOpsClosed        bool
	cleanupMu              sync.Mutex
	cleanupWG              sync.WaitGroup
	cleanupSealed          bool
	disposals              map[disposalKey]*disposalTask
	pendingRetireIDs       map[string]struct{}
	pendingQuarantinePools map[string]struct{}
	statusDeliveryMu       sync.Mutex
	lastStatusSeq          uint64
	commandsMu             sync.Mutex
	lastEmittedCommands    map[string]emittedCommands

	listCacheMu   sync.RWMutex
	cachedACPList []acp.SessionListItem

	syncMu        sync.Mutex
	lastListSync  time.Time
	hasSyncedOnce bool
	syncInFlight  *sessionSyncFlight
	bgMu          sync.Mutex
	bgWG          sync.WaitGroup
	bgClosed      bool
	shuttingDown  atomic.Bool
	acpStarting   atomic.Bool
	startedAt     time.Time

	proxyMgr            *sysproxy.Manager
	proxyReloadMu       sync.Mutex
	proxyMu             sync.Mutex
	proxyDesiredSeq     uint64
	proxyAppliedSeq     uint64
	proxyReloadPending  bool
	proxyLastReloadedAt time.Time

	quota      *quotaService
	ecosystem  *ecosystem.Service
	rootCtx    context.Context
	rootCancel context.CancelFunc
}

// Options configures Server construction.
type Options struct {
	Config           *config.Config
	ConfigPath       string // Optional config.yaml path for atomic runtime persistence
	Store            *store.Store
	Logger           *slog.Logger
	ProcessFactory   acp.ProcessFactory // Optional override for unit tests
	ProxyManager     *sysproxy.Manager  // Optional override for unit tests
	Ecosystem        *ecosystem.Service // Optional override for unit tests
	LocalListenAddr  string             // Optional bound local listener address
	RemoteListenAddr string             // Optional bound remote listener address
	ExtraListenAddrs []string           // Optional additional bound LAN/Tailscale remote listener addresses
}

// New constructs a wired Server instance (call StartACP separately to boot the standard pool).
func New(opts Options) *Server {
	logger := opts.Logger
	if logger == nil {
		logger = slog.Default()
	}

	remoteAddr := strings.TrimSpace(opts.RemoteListenAddr)
	if remoteAddr == "" && opts.Config != nil {
		remoteAddr = strings.TrimSpace(opts.Config.Server.Listen)
	}
	localAddr := strings.TrimSpace(opts.LocalListenAddr)
	if localAddr == "" && opts.Config != nil {
		localAddr = strings.TrimSpace(opts.Config.Server.LocalListen)
	}
	var extraAddrs []string
	if len(opts.ExtraListenAddrs) > 0 {
		extraAddrs = append([]string(nil), opts.ExtraListenAddrs...)
	} else if opts.Config != nil && len(opts.Config.Server.ExtraListen) > 0 {
		extraAddrs = append([]string(nil), opts.Config.Server.ExtraListen...)
	}

	rootCtx, rootCancel := context.WithCancel(context.Background())
	s := &Server{
		cfg:                    opts.Config,
		configPath:             strings.TrimSpace(opts.ConfigPath),
		localListenAddr:        localAddr,
		remoteListenAddr:       remoteAddr,
		extraListenAddrs:       extraAddrs,
		store:                  opts.Store,
		promptQueue:            newPromptQueue(),
		logger:                 logger,
		tokenSHA256:            opts.Config.Server.TokenSHA256,
		activeTurns:            make(map[string]*sessionTurnState),
		activityTrackers:       make(map[string]*agentviz.Tracker),
		childParents:           make(map[string]string),
		acpToLogical:           make(map[string]string),
		retiredACPIDs:          make(map[string]struct{}),
		warmACPIDs:             make(map[string]struct{}),
		disposals:              make(map[disposalKey]*disposalTask),
		pendingRetireIDs:       make(map[string]struct{}),
		pendingQuarantinePools: make(map[string]struct{}),
		lastEmittedCommands:    make(map[string]emittedCommands),
		committedACPIDs:        make(map[string]struct{}),
		ephemeralACP:           make(map[string]func(*acp.NormalizedUpdate)),
		startedAt:              time.Now(),
		rootCtx:                rootCtx,
		rootCancel:             rootCancel,
	}

	if opts.ProxyManager != nil {
		s.proxyMgr = opts.ProxyManager
	} else {
		pm, err := sysproxy.NewManager(sysproxy.Config{
			Mode:          opts.Config.Proxy.Mode,
			ManualURL:     opts.Config.Proxy.ManualURL,
			ManualNoProxy: opts.Config.Proxy.ManualNoProxy,
		})
		if err != nil {
			logger.Warn("invalid proxy config; falling back to default proxy mode", "err", sysproxy.RedactText(err.Error()))
			pm, _ = sysproxy.NewManager(sysproxy.Config{Mode: sysproxy.DefaultMode()})
		}
		s.proxyMgr = pm
	}

	s.hub = NewHub(opts.Store, s.buildInitialSnapshot, logger)

	s.permQueue = permission.NewQueue(permission.HookFuncs{
		Created:  s.onPermissionCreated,
		Resolved: s.onPermissionResolved,
	})

	binPath := opts.Config.Agy.BinaryPath
	if resolved, err := config.ResolveAgyBinary(binPath); err == nil {
		binPath = resolved
	}

	initialEnv := s.effectiveChildEnv()

	s.acpMgr = acp.NewPoolManager(acp.ManagerOptions{
		BinaryPath:            binPath,
		DefaultCwd:            opts.Config.DefaultWorkspaceDir(),
		AppDataDir:            opts.Config.Agy.AppDataDir,
		ExtraAppDataDirs:      opts.Config.Agy.ExtraAppDataDirs,
		ExtraEnv:              opts.Config.Agy.ExtraEnv,
		ProxyEnv:              initialEnv,
		DisableTelemetry:      opts.Config.Agy.DisableTelemetry,
		Logger:                logger,
		OnUpdate:              s.onACPUpdate,
		OnPermission:          s.onACPPermissionRequest,
		OnServerStatusSeq:     s.onACPServerStatusSeq,
		OnLateSessionCreated:  s.onLateSessionCreated,
		OnDiscoveryQuarantine: s.onDiscoveryQuarantine,
		OnCreatesSettled:      s.onCreatesSettled,
		OnSessionCreated:      s.onACPSessionCreated,
		OnPoolExit:            s.onACPPoolExit,
		ProcessFactory:        opts.ProcessFactory,
	})

	s.quota = newQuotaService(binPath, opts.Config.Agy.ExtraEnv, s.acpMgr.CachedTier, rootCtx)
	s.quota.SetProxyEnv(initialEnv)

	if opts.Ecosystem != nil {
		s.ecosystem = opts.Ecosystem
	} else {
		s.ecosystem = ecosystem.NewService(binPath, s.effectiveChildEnv)
	}

	// Restore persisted session pool routing and backing ACP session aliases from SQLite.
	if st := opts.Store; st != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		if sessions, err := st.ListSessions(ctx, ""); err == nil {
			for _, sess := range sessions {
				s.acpMgr.RegisterSessionPool(sess.SessionID, sess.Pool)
				s.markACPSessionCommitted(sess.SessionID, sess.ACPSessionID)
				if acpID := strings.TrimSpace(sess.ACPSessionID); acpID != "" && acpID != sess.SessionID {
					s.bindACPSessionAlias(sess.SessionID, acpID, "")
					s.acpMgr.RegisterSessionPool(acpID, sess.Pool)
				}
			}
		}
		s.restoreRetiredACPSessions(ctx)
		if pools, err := st.ListACPDiscoveryQuarantines(ctx); err == nil {
			for _, pool := range pools {
				s.acpMgr.RestoreQuarantinedPool(pool)
			}
		}
		cancel()
	}

	s.warmPool = newWarmPool(s)

	s.mux = http.NewServeMux()
	s.registerRoutes()
	s.handler = RecoverMiddleware(logger, s.mux)
	return s
}

// SetBoundAddresses records actual bound TCP listener addresses (useful when binding ephemeral ports).
func (s *Server) SetBoundAddresses(remoteAddr, localAddr string) {
	s.cfgMu.Lock()
	if strings.TrimSpace(remoteAddr) != "" {
		s.remoteListenAddr = strings.TrimSpace(remoteAddr)
	}
	s.localListenAddr = strings.TrimSpace(localAddr)
	s.cfgMu.Unlock()
}

// SetExtraBoundAddresses records any additional bound private LAN/Tailscale TCP listener addresses.
func (s *Server) SetExtraBoundAddresses(addrs []string) {
	s.cfgMu.Lock()
	s.extraListenAddrs = append([]string(nil), addrs...)
	s.cfgMu.Unlock()
}

func (s *Server) getExtraListenAddrs() []string {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	if len(s.extraListenAddrs) == 0 {
		return nil
	}
	out := make([]string, len(s.extraListenAddrs))
	copy(out, s.extraListenAddrs)
	return out
}

func (s *Server) getRemoteListenAddr() string {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	if s.remoteListenAddr != "" {
		return s.remoteListenAddr
	}
	return s.cfg.Server.Listen
}

func (s *Server) getLocalListenAddr() string {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	if s.localListenAddr != "" {
		return s.localListenAddr
	}
	return s.cfg.Server.LocalListen
}

func (s *Server) serverName() string {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	return s.cfg.Server.Name
}

func (s *Server) projectByID(id string) (*config.ProjectConfig, bool) {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	return s.cfg.ProjectByID(id)
}

func (s *Server) projectByPath(p string) (*config.ProjectConfig, bool) {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	return s.cfg.ProjectByPath(p)
}

func (s *Server) snapshotProjects() []config.ProjectConfig {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	out := make([]config.ProjectConfig, len(s.cfg.Projects))
	copy(out, s.cfg.Projects)
	return out
}

// saveConfigLocked atomically persists s.cfg to s.configPath if configured. Caller MUST hold s.cfgMu.Lock().
func (s *Server) saveConfigLocked() error {
	if s.configPath == "" {
		return nil
	}
	if err := config.Save(s.configPath, s.cfg); err != nil {
		return err
	}
	if info, err := os.Stat(s.configPath); err == nil {
		s.lastSavedModTime = info.ModTime()
	}
	return nil
}

// LastSavedConfigModTime returns the mtime of the last config write initiated by Server itself.
func (s *Server) LastSavedConfigModTime() time.Time {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	return s.lastSavedModTime
}

// ReloadFromConfig applies live-reloaded configuration (token hash, projects, and proxy settings)
// without restarting active HTTP listeners.
func (s *Server) ReloadFromConfig(reloaded *config.Config) {
	if reloaded == nil {
		return
	}

	s.cfgMu.Lock()
	s.cfg.Server.Name = reloaded.Server.Name
	s.cfg.Server.TokenSHA256 = reloaded.Server.TokenSHA256
	changedToken, tokenGen := s.swapTokenHash(reloaded.Server.TokenSHA256)
	s.cfg.Projects = append([]config.ProjectConfig(nil), reloaded.Projects...)
	s.cfg.Agy.AutoDiscoverWorkspaces = reloaded.Agy.AutoDiscoverWorkspaces
	prevAutoApprove := s.cfg.Agy.AutoApproveAll
	s.cfg.Agy.AutoApproveAll = reloaded.Agy.AutoApproveAll
	prevProxy := s.cfg.Proxy
	s.cfg.Proxy = reloaded.Proxy
	s.cfgMu.Unlock()

	if changedToken && s.hub != nil {
		s.hub.CloseBeforeGenWithStatus(tokenGen, WSCloseTokenRotated, "token rotated")
	}

	if !prevAutoApprove && reloaded.Agy.AutoApproveAll {
		s.flushPendingAutoApprovals("", "auto_approve_all_global")
	}

	if s.proxyMgr != nil && prevProxy != reloaded.Proxy {
		if _, changed, err := s.proxyMgr.UpdateConfig(sysproxy.Config{
			Mode:          reloaded.Proxy.Mode,
			ManualURL:     reloaded.Proxy.ManualURL,
			ManualNoProxy: reloaded.Proxy.ManualNoProxy,
		}); err == nil && changed {
			s.applyProxyReload(false)
		}
	}
}

// Handler returns the root http.Handler (ready for http.Server or httptest.NewServer).
func (s *Server) Handler() http.Handler {
	return s.handler
}

// IsACPStarting reports whether initial asynchronous ACP initialization is in progress
// and the standard pool is not yet ready.
func (s *Server) IsACPStarting() bool {
	return s.acpStarting.Load() && (s.acpMgr == nil || !s.acpMgr.IsPoolReady(acp.PoolStandard))
}

// StartACPAsync starts the standard ACP pool in a supervised background goroutine tied to ctx
// so HTTP listeners and WebSocket endpoints serve SQLite state immediately on cold boot.
func (s *Server) startBackground(fn func()) bool {
	s.bgMu.Lock()
	if s.bgClosed || s.shuttingDown.Load() {
		s.bgMu.Unlock()
		return false
	}
	s.bgWG.Add(1)
	s.bgMu.Unlock()
	go func() {
		defer s.bgWG.Done()
		fn()
	}()
	return true
}

func (s *Server) StartACPAsync(ctx context.Context) {
	if ctx == nil {
		ctx = s.rootCtx
	}
	s.acpStarting.Store(true)
	started := s.startBackground(func() {
		defer s.acpStarting.Store(false)
		bootCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
		defer cancel()
		if err := s.StartACP(bootCtx); err != nil && ctx.Err() == nil && !s.shuttingDown.Load() {
			s.logger.Warn("initial agy acp startup failed (server will still start and retry on demand)", "err", sysproxy.RedactText(err.Error()))
		}
	})
	if !started {
		s.acpStarting.Store(false)
	}
}

// StartACP initializes the standard `agy acp` pool and kicks off warm-pool seeding and initial session/list sync.
func (s *Server) StartACP(ctx context.Context) error {
	s.acpStarting.Store(true)
	defer s.acpStarting.Store(false)
	if _, err := s.acpMgr.Start(ctx); err != nil {
		if s.warmPool != nil && s.warmPool.Enabled() {
			if acp.IsAuthRequiredError(err) {
				s.warmPool.syncAuthFromManager()
			} else {
				s.warmPool.startRecoveryLoop()
			}
		}
		return err
	}
	if s.warmPool != nil {
		s.warmPool.SeedStartup()
	}
	s.startBackground(func() {
		syncCtx, cancel := context.WithTimeout(s.rootCtx, 45*time.Second)
		defer cancel()
		_ = s.syncSessionsFromACP(syncCtx, true)
	})
	return nil
}

// PruneResolvedPermissions evicts resolved/cancelled permission records older than olderThan from memory.
func (s *Server) PruneResolvedPermissions(olderThan time.Duration) int {
	if s == nil || s.permQueue == nil {
		return 0
	}
	return s.permQueue.PruneResolved(olderThan)
}

// swapTokenHash atomically updates the active token digest and increments tokenGen on change.
// Callers persisting config changes must invoke this while holding s.cfgMu so RAM never lags disk.
func (s *Server) swapTokenHash(sha256Hex string) (bool, uint64) {
	next := strings.ToLower(strings.TrimSpace(sha256Hex))
	s.tokenMu.Lock()
	changed := s.tokenSHA256 != next
	if changed {
		s.tokenSHA256 = next
		s.tokenGen++
	}
	gen := s.tokenGen
	s.tokenMu.Unlock()
	return changed, gen
}

// ReloadTokenHash updates the active Bearer token SHA-256 hash safely (e.g., on SIGHUP or rotation)
// and disconnects stale WebSocket connections with close code 4401 when the hash changes.
func (s *Server) ReloadTokenHash(sha256Hex string) {
	changed, gen := s.swapTokenHash(sha256Hex)
	if changed && s.hub != nil {
		s.hub.CloseBeforeGenWithStatus(gen, WSCloseTokenRotated, "token rotated")
	}
}

func (s *Server) currentTokenHash() string {
	s.tokenMu.RLock()
	defer s.tokenMu.RUnlock()
	return s.tokenSHA256
}

func (s *Server) currentTokenSnapshot() (string, uint64) {
	s.tokenMu.RLock()
	defer s.tokenMu.RUnlock()
	return s.tokenSHA256, s.tokenGen
}

func (s *Server) lifecycleContext() context.Context {
	if s.rootCtx != nil {
		return s.rootCtx
	}
	return context.Background()
}

// Shutdown gracefully stops running turns, pending permissions, WS connections, and ACP pools.
func (s *Server) Shutdown() {
	s.createOpsMu.Lock()
	s.createOpsClosed = true
	s.shuttingDown.Store(true)
	s.createOpsMu.Unlock()
	s.bgMu.Lock()
	s.bgClosed = true
	s.bgMu.Unlock()
	if s.rootCancel != nil {
		s.rootCancel()
	}
	s.turnsMu.Lock()
	for sid, st := range s.activeTurns {
		st.skipAutoDequeue = true
		for _, cancel := range st.cancels {
			cancel()
		}
		delete(s.activeTurns, sid)
	}
	s.turnsMu.Unlock()

	s.permQueue.CancelAll("shutdown")
	s.hub.CloseAll()
	if s.warmPool != nil {
		warmCtx, warmCancel := context.WithTimeout(context.Background(), warmBatchCloseTimeout)
		s.warmPool.Shutdown(warmCtx)
		warmCancel()
	}
	_ = s.acpMgr.Stop()
	s.createOpsWG.Wait()
	_ = s.acpMgr.Close()
	s.bgWG.Wait()
	s.cleanupMu.Lock()
	s.cleanupSealed = true
	s.cleanupMu.Unlock()
	s.cleanupWG.Wait()
	flushCtx, flushCancel := context.WithTimeout(context.Background(), 3*time.Second)
	s.flushPendingRetires(flushCtx)
	flushCancel()
	s.cleanupMu.Lock()
	pending := len(s.pendingRetireIDs) + len(s.pendingQuarantinePools)
	s.cleanupMu.Unlock()
	if pending > 0 {
		s.logger.Error("shutdown left durable ACP retirement/quarantine writes pending", "count", pending)
	}
}

func (s *Server) registerRoutes() {
	// Optional unauthenticated health probe (contains no sensitive data).
	s.mux.HandleFunc("GET /api/v1/health", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, map[string]any{"status": "ok"})
	})

	authed := func(fn http.HandlerFunc) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			tokenHash, tokenGen := s.currentTokenSnapshot()
			BearerAuthMiddleware(tokenHash, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				fn(w, r.WithContext(withAuthTokenGen(r.Context(), tokenGen)))
			})).ServeHTTP(w, r)
		})
	}

	// System, proxy, permissions, pairing & projects
	s.mux.Handle("GET /api/v1/info", authed(s.handleInfo))
	s.mux.Handle("GET /api/v1/diagnostics", authed(s.handleDiagnostics))
	s.mux.Handle("GET /api/v1/quota", authed(s.handleGetQuota))
	s.mux.Handle("GET /api/v1/system/proxy", authed(s.handleGetSystemProxy))
	s.mux.Handle("PUT /api/v1/system/proxy", authed(s.handlePutSystemProxy))
	s.mux.Handle("POST /api/v1/system/proxy/reload", authed(s.handleReloadSystemProxy))
	s.mux.Handle("GET /api/v1/system/permissions", authed(s.handleGetSystemPermissions))
	s.mux.Handle("PUT /api/v1/system/permissions", authed(s.handlePutSystemPermissions))
	s.mux.Handle("GET /api/v1/pairing", authed(s.handleGetPairing))
	s.mux.Handle("POST /api/v1/pairing/rotate", authed(s.handleRotatePairing))
	s.mux.Handle("GET /api/v1/projects", authed(s.handleListProjects))
	s.mux.Handle("POST /api/v1/projects", authed(s.handleCreateProject))
	s.mux.Handle("DELETE /api/v1/projects/{pid}", authed(s.handleDeleteProject))

	// Official Antigravity Ecosystem CLI (MCP, Plugins, Agents)
	s.mux.Handle("GET /api/v1/ecosystem/mcp", authed(s.handleListMCP))
	s.mux.Handle("POST /api/v1/ecosystem/mcp", authed(s.handleAddMCP))
	s.mux.Handle("POST /api/v1/ecosystem/mcp/{name}/enable", authed(s.handleEnableMCP))
	s.mux.Handle("POST /api/v1/ecosystem/mcp/{name}/disable", authed(s.handleDisableMCP))
	s.mux.Handle("DELETE /api/v1/ecosystem/mcp/{name}", authed(s.handleRemoveMCP))
	s.mux.Handle("GET /api/v1/ecosystem/plugins", authed(s.handleListPlugins))
	s.mux.Handle("POST /api/v1/ecosystem/plugins/install", authed(s.handleInstallPlugin))
	s.mux.Handle("POST /api/v1/ecosystem/plugins/{name}/enable", authed(s.handleEnablePlugin))
	s.mux.Handle("POST /api/v1/ecosystem/plugins/{name}/disable", authed(s.handleDisablePlugin))
	s.mux.Handle("DELETE /api/v1/ecosystem/plugins/{name}", authed(s.handleUninstallPlugin))
	s.mux.Handle("GET /api/v1/ecosystem/agents", authed(s.handleListAgents))

	// Sessions
	s.mux.Handle("GET /api/v1/sessions", authed(s.handleListSessions))
	s.mux.Handle("GET /api/v1/sessions/search", authed(s.handleSearchSessions))
	s.mux.Handle("GET /api/v1/sessions/{id}", authed(s.handleGetSession))
	s.mux.Handle("POST /api/v1/sessions/{id}/read", authed(s.handleMarkSessionRead))
	s.mux.Handle("GET /api/v1/sessions/{id}/export", authed(s.handleExportSession))
	s.mux.Handle("POST /api/v1/sessions", authed(s.handleCreateSession))
	s.mux.Handle("PATCH /api/v1/sessions/{id}", authed(s.handlePatchSessionMeta))
	s.mux.Handle("POST /api/v1/sessions/prewarm", authed(s.handlePrewarmSession))
	s.mux.Handle("POST /api/v1/sessions/{id}/activate", authed(s.handleActivateSession))
	s.mux.Handle("GET /api/v1/sessions/{id}/commands", authed(s.handleGetSessionCommands))
	s.mux.Handle("DELETE /api/v1/sessions/{id}", authed(s.handleDeleteSession))
	s.mux.Handle("GET /api/v1/sessions/{id}/checkpoints", authed(s.handleListSessionCheckpoints))
	s.mux.Handle("GET /api/v1/sessions/{id}/checkpoints/{turn}/diff", authed(s.handleGetSessionCheckpointDiff))
	s.mux.Handle("POST /api/v1/sessions/{id}/checkpoints/{turn}/restore", authed(s.handleRestoreSessionCheckpoint))

	// Events, prompt, interjection queue, activity, cancel, config, attachments, Stage 2 (rewind/fork/branches/btw)
	s.mux.Handle("GET /api/v1/sessions/{id}/events", authed(s.handleGetSessionEvents))
	s.mux.Handle("POST /api/v1/sessions/{id}/prompt", authed(s.handlePrompt))
	s.mux.Handle("GET /api/v1/sessions/{id}/queue", authed(s.handleListSessionQueue))
	s.mux.Handle("DELETE /api/v1/sessions/{id}/queue/{queue_id}", authed(s.handleCancelQueuedPrompt))
	s.mux.Handle("POST /api/v1/sessions/{id}/queue/{queue_id}/send", authed(s.handleSendQueuedPromptNow))
	s.mux.Handle("GET /api/v1/sessions/{id}/activity", authed(s.handleGetSessionActivity))
	s.mux.Handle("POST /api/v1/sessions/{id}/cancel", authed(s.handleCancelSession))
	s.mux.Handle("PATCH /api/v1/sessions/{id}/config", authed(s.handlePatchSessionConfig))
	s.mux.Handle("POST /api/v1/sessions/{id}/rewind", authed(s.handleRewindSession))
	s.mux.Handle("POST /api/v1/sessions/{id}/fork", authed(s.handleForkSession))
	s.mux.Handle("GET /api/v1/sessions/{id}/branches", authed(s.handleListSessionBranches))
	s.mux.Handle("POST /api/v1/sessions/{id}/btw", authed(s.handleBtwSession))
	s.mux.Handle("POST /api/v1/sessions/{id}/attachments", authed(s.handleUploadAttachment))
	s.mux.Handle("GET /api/v1/sessions/{id}/attachments/{att_id}", authed(s.handleDownloadAttachment))

	// Graded permissions
	s.mux.Handle("GET /api/v1/permissions/pending", authed(s.handleListPendingPermissions))
	s.mux.Handle("POST /api/v1/permissions/{req_id}/respond", authed(s.handleRespondPermission))

	// Files & Git
	s.mux.Handle("GET /api/v1/projects/{pid}/tree", authed(s.handleProjectTree))
	s.mux.Handle("GET /api/v1/projects/{pid}/files", authed(s.handleProjectFiles))
	s.mux.Handle("GET /api/v1/projects/{pid}/file", authed(s.handleProjectFile))
	s.mux.Handle("GET /api/v1/projects/{pid}/git/status", authed(s.handleProjectGitStatus))
	s.mux.Handle("GET /api/v1/projects/{pid}/git/diff", authed(s.handleProjectGitDiff))
	s.mux.Handle("GET /api/v1/projects/{pid}/git/log", authed(s.handleProjectGitLog))
	s.mux.Handle("GET /api/v1/projects/{pid}/git/show", authed(s.handleProjectGitShow))
	s.mux.Handle("GET /api/v1/projects/{pid}/worktrees", authed(s.handleListProjectWorktrees))
	s.mux.Handle("POST /api/v1/projects/{pid}/worktrees", authed(s.handleCreateProjectWorktree))
	s.mux.Handle("DELETE /api/v1/projects/{pid}/worktrees", authed(s.handleDeleteProjectWorktree))
	s.mux.Handle("GET /api/v1/projects/{pid}/git/branches", authed(s.handleProjectGitBranches))
	s.mux.Handle("POST /api/v1/projects/{pid}/git/checkout", authed(s.handleProjectGitCheckout))
	s.mux.Handle("POST /api/v1/projects/{pid}/git/stage", authed(s.handleProjectGitStage))
	s.mux.Handle("POST /api/v1/projects/{pid}/git/unstage", authed(s.handleProjectGitUnstage))
	s.mux.Handle("POST /api/v1/projects/{pid}/git/discard", authed(s.handleProjectGitDiscard))
	s.mux.Handle("POST /api/v1/projects/{pid}/git/commit", authed(s.handleProjectGitCommit))

	// WebSocket Event Bus
	s.mux.Handle("GET /api/v1/ws", authed(s.hub.ServeWS))
}

// --- Event persistence & broadcast helper ---

func (s *Server) emitEvent(sessionID, evType string, payload any) {
	s.eventMu.Lock()
	defer s.eventMu.Unlock()
	if s.shuttingDown.Load() {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ev, err := s.store.AppendEvent(ctx, sessionID, evType, payload)
	if err != nil {
		if !s.shuttingDown.Load() {
			s.logger.Error("append event failed", "type", evType, "session_id", sessionID, "err", err)
		}
		return
	}
	s.hub.Broadcast(ev)
}

func (s *Server) createSessionWithEvent(ctx context.Context, sess store.Session) error {
	if err := s.rejectRetiredCreate(sess.SessionID); err != nil {
		return err
	}
	s.eventMu.Lock()
	defer s.eventMu.Unlock()
	ev, err := s.store.CreateSessionWithEvent(ctx, sess)
	if err != nil {
		return err
	}
	s.markACPSessionCommitted(sess.SessionID, sess.ACPSessionID)
	s.hub.Broadcast(ev)
	return nil
}

func (s *Server) buildInitialSnapshot(ctx context.Context) (SyncSnapshotPayload, error) {
	s.eventMu.Lock()
	defer s.eventMu.Unlock()
	return s.buildSnapshot(ctx)
}

func (s *Server) buildSnapshot(ctx context.Context) (SyncSnapshotPayload, error) {
	latestSeq, err := s.store.LatestSeq(ctx)
	if err != nil {
		return SyncSnapshotPayload{}, err
	}
	sessions, err := s.store.ListSessions(ctx, "")
	if err != nil {
		return SyncSnapshotPayload{}, err
	}
	s.healStaleSessionStatuses(ctx, sessions)
	s.enrichSessionsAttention(ctx, sessions)
	activeCount := 0
	for _, sess := range sessions {
		if sess.Status == store.StatusRunning || sess.Status == store.StatusWaitingPermission {
			activeCount++
		}
	}
	pending := s.permQueue.ListPending()
	pendingAny := make([]any, 0, len(pending))
	for _, p := range pending {
		pendingAny = append(pendingAny, p)
	}
	return SyncSnapshotPayload{
		DBEpoch:            s.store.DBEpoch(),
		LatestSeq:          latestSeq,
		ActiveTaskCount:    activeCount,
		PendingPermissions: pendingAny,
		SessionsSummary:    sessions,
		QueuedPrompts:      s.promptQueue.ListAll(),
	}, nil
}

// --- ACP & Permission callbacks ---

func (s *Server) onACPUpdate(pool string, upd *acp.NormalizedUpdate) {
	if upd == nil {
		return
	}
	if upd.OriginClient != nil && !s.acpMgr.IsClientCurrent(pool, upd.OriginClient, upd.PoolGeneration, upd.SessionID) {
		return
	}
	receivedAt := time.Now()

	// Ephemeral /btw side-question sessions are completely isolated: collect chunks in memory
	// and never persist events or broadcast them to WebSocket clients.
	if upd.SessionID != "" && s.dispatchEphemeralACPUpdate(upd) {
		return
	}
	if upd.Kind == "available_commands" && upd.SessionID != "" && len(upd.AvailableCommands) > 0 && !s.shuttingDown.Load() && !s.isRetiredACPSession(upd.SessionID) {
		persistCtx, persistCancel := context.WithTimeout(context.Background(), 5*time.Second)
		s.persistAvailableCommandsTemplate(persistCtx, upd.SessionID, upd.AvailableCommands)
		persistCancel()
	}
	finish, ok := s.beginACPWriteInPool(upd.SessionID, pool)
	if !ok {
		return
	}
	defer finish()

	// Remap backing ACP session ID -> stable logical session ID (for rewound sessions).
	rawACPSessionID := upd.SessionID
	if rawACPSessionID != "" {
		if logicalID := s.resolveLogicalSessionID(rawACPSessionID); logicalID != "" && logicalID != rawACPSessionID {
			if upd.Kind == "available_commands" {
				s.acpMgr.MirrorAvailableCommands(rawACPSessionID, logicalID)
			}
			upd.SessionID = logicalID
		}
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	if upd.SessionTitle != "" && upd.SessionID != "" {
		_ = s.store.UpdateSessionTitle(ctx, upd.SessionID, upd.SessionTitle)
	}
	if upd.HasConfigDelta && upd.SessionID != "" {
		_ = s.store.UpdateSessionConfig(ctx, upd.SessionID, upd.ModelValue, upd.ThinkingValue, upd.CurrentModeID)
		s.persistConfigTemplate(ctx, s.acpMgr.CachedSessionMeta(rawACPSessionID))
	}
	if upd.Usage != nil && upd.SessionID != "" {
		patch := store.ContextUsage{
			UsedTokens:           upd.Usage.UsedTokens,
			ContextWindowSize:    upd.Usage.ContextWindowSize,
			RawContextWindowSize: upd.Usage.RawContextWindowSize,
			UsagePercent:         upd.Usage.UsagePercent,
		}
		merged, err := s.store.UpdateSessionContextUsage(ctx, upd.SessionID, patch)
		if err == nil && merged != nil {
			payload := map[string]any{
				"kind":                "usage_update",
				"used_tokens":         merged.UsedTokens,
				"context_window_size": merged.ContextWindowSize,
				"usage_percent":       merged.UsagePercent,
				"usage":               merged,
			}
			if merged.RawContextWindowSize > 0 {
				payload["raw_context_window_size"] = merged.RawContextWindowSize
			}
			s.emitEvent(upd.SessionID, "session.update", payload)
			return
		}
		store.NormalizeContextUsage(&patch)
		patch.UpdatedAt = time.Now().UTC().Format(time.RFC3339)
		payload := map[string]any{
			"kind":                "usage_update",
			"used_tokens":         patch.UsedTokens,
			"context_window_size": patch.ContextWindowSize,
			"usage_percent":       patch.UsagePercent,
			"usage":               patch,
		}
		if patch.RawContextWindowSize > 0 {
			payload["raw_context_window_size"] = patch.RawContextWindowSize
		}
		s.emitEvent(upd.SessionID, "session.update", payload)
		return
	}

	// Track parked coordinator state (waiting on subagents/swarm via swarm_wait) and wake-ups.
	isSwarmWait := false
	shouldParkAfterEmit := false
	var danglingToolsToSettle []string
	emitParkedStatus := false
	if upd.SessionID != "" {
		if upd.ToolRaw != nil {
			isSwarmWait = s.classifyAndTrackToolLifecycle(upd.SessionID, upd.ToolRaw)
		}
		// Wake up parked coordinator when it resumes producing thoughts, text, or non-swarm_wait tools.
		isCoordinatorResume := upd.Kind == "message_chunk" || upd.Kind == "thought_chunk" ||
			(upd.ToolRaw != nil && !isSwarmWait)
		if isCoordinatorResume && s.clearParkedTurnState(upd.SessionID, receivedAt) {
			_ = s.store.UpdateSessionStatus(ctx, upd.SessionID, store.StatusRunning)
			s.emitEvent(upd.SessionID, "session.update", map[string]any{
				"kind":                     "session_status",
				"status":                   store.StatusRunning,
				"parked_waiting_subagents": false,
			})
		}
		if upd.ToolRaw != nil && isSwarmWait {
			shouldParkAfterEmit, danglingToolsToSettle, emitParkedStatus = s.evaluateParkOnSwarmWait(upd.SessionID, upd.ToolRaw, receivedAt)
		}
	}
	s.observeTurnTiming(upd, receivedAt)

	if upd.EmitEvent {
		if upd.Kind == "available_commands" {
			s.publishCommands(upd.SessionID, rawACPSessionID, upd.OriginClient, upd.PoolGeneration, upd.AvailableCommands, upd.CommandsRev)
		} else {
			s.emitEvent(upd.SessionID, "session.update", upd.Payload)
		}
	}
	if shouldParkAfterEmit && upd.SessionID != "" {
		for _, tcID := range danglingToolsToSettle {
			s.setTurnWait(upd.SessionID, "tool:"+tcID, false)
			s.emitEvent(upd.SessionID, "session.update", map[string]any{
				"kind":         "tool_call_update",
				"tool_call_id": tcID,
				"status":       "completed",
			})
		}
		_ = s.store.UpdateSessionStatus(ctx, upd.SessionID, store.StatusIdle)
		if emitParkedStatus {
			s.emitEvent(upd.SessionID, "session.update", map[string]any{
				"kind":                     "session_status",
				"status":                   store.StatusIdle,
				"parked_waiting_subagents": true,
			})
		}
	}
	if upd.ToolRaw != nil && upd.SessionID != "" {
		tracker := s.getOrLoadActivityTracker(ctx, upd.SessionID)
		ev := agentviz.ToolEvent{
			ParentSessionID: upd.SessionID,
			ToolCallID:      upd.ToolRaw.ToolCallID,
			ToolName:        upd.ToolRaw.ToolName,
			Title:           upd.ToolRaw.Title,
			Status:          upd.ToolRaw.Status,
			RawInput:        upd.ToolRaw.RawInput,
			RawOutput:       upd.ToolRaw.RawOutput,
			ContentText:     upd.ToolRaw.ContentText,
			Meta:            upd.ToolRaw.Meta,
			Locations:       upd.ToolRaw.Locations,
		}
		if tracker.Apply(ev, time.Now().UTC()) {
			snap := tracker.Activity()
			s.recordActivityChildLinks(upd.SessionID, snap)
			if rawJSON, err := agentviz.MarshalActivity(snap); err == nil {
				_ = s.store.UpdateSessionAgentActivityJSON(ctx, upd.SessionID, rawJSON)
			}
			s.emitEvent(upd.SessionID, "session.update", map[string]any{
				"kind":     "agent_activity_update",
				"activity": snap,
			})
		}
	}
}

func (s *Server) observeTurnTiming(upd *acp.NormalizedUpdate, at time.Time) {
	s.turnsMu.Lock()
	defer s.turnsMu.Unlock()
	st := s.activeTurns[upd.SessionID]
	if st == nil || st.finishing {
		return
	}
	if upd.EmitEvent && (upd.Kind == "message_chunk" || upd.Kind == "thought_chunk") {
		if text, _ := upd.Payload["text"].(string); text != "" {
			st.timing.ObserveChunk(at)
		}
	}
	if tool := upd.ToolRaw; tool != nil && tool.ToolCallID != "" {
		switch strings.ToLower(strings.TrimSpace(tool.Status)) {
		case "pending", "running", "in_progress", "in-progress", "queued", "started", "":
			st.timing.SetWaiting("tool:"+tool.ToolCallID, true, at)
		default:
			st.timing.SetWaiting("tool:"+tool.ToolCallID, false, at)
		}
	}
}

func (s *Server) setTurnWait(sessionID, source string, waiting bool) {
	s.turnsMu.Lock()
	defer s.turnsMu.Unlock()
	if st := s.activeTurns[sessionID]; st != nil && !st.finishing {
		st.timing.SetWaiting(source, waiting, time.Now())
	}
}

func (s *Server) recordActivityChildLinks(parentSessionID string, act *agentviz.AgentActivity) {
	if act == nil || strings.TrimSpace(parentSessionID) == "" {
		return
	}
	for _, sub := range act.Subagents {
		if id := strings.TrimSpace(sub.ID); id != "" && id != sub.ToolCallID {
			s.recordChildParent(id, parentSessionID)
		}
	}
	if act.Swarm != nil {
		for _, m := range act.Swarm.Members {
			if cid := strings.TrimSpace(m.ConversationID); cid != "" {
				s.recordChildParent(cid, parentSessionID)
			}
		}
	}
}

func (s *Server) setCachedACPList(items []acp.SessionListItem) {
	cp := make([]acp.SessionListItem, len(items))
	copy(cp, items)
	s.listCacheMu.Lock()
	s.cachedACPList = cp
	s.listCacheMu.Unlock()
}

func (s *Server) snapshotCachedACPList() []acp.SessionListItem {
	s.listCacheMu.RLock()
	defer s.listCacheMu.RUnlock()
	if len(s.cachedACPList) == 0 {
		return nil
	}
	cp := make([]acp.SessionListItem, len(s.cachedACPList))
	copy(cp, s.cachedACPList)
	return cp
}

func hasMissingSwarmConversationIDs(act *agentviz.AgentActivity) bool {
	if act == nil || act.Swarm == nil {
		return false
	}
	for _, m := range act.Swarm.Members {
		if strings.TrimSpace(m.Name) != "" && !strings.EqualFold(m.Name, "coordinator") && strings.TrimSpace(m.ConversationID) == "" {
			return true
		}
	}
	return false
}

// backfillSessionActivity resolves missing Swarm member conversation_ids for historical or
// cached sessions using strictly ToS-compliant sources:
//  1. Previously persisted SQLite tool_call/tool_call_update event summaries for sessionID.
//  2. Official ACP `session/list` entries (worktree cwd / workspace / title correlation).
func (s *Server) backfillSessionActivity(ctx context.Context, sess *store.Session, broadcast bool) *agentviz.AgentActivity {
	if sess == nil {
		return agentviz.NewActivity()
	}
	tracker := s.getOrLoadActivityTracker(ctx, sess.SessionID)
	act := tracker.Activity()
	s.recordActivityChildLinks(sess.SessionID, act)
	if !hasMissingSwarmConversationIDs(act) {
		return act
	}

	now := time.Now().UTC()
	changed := false

	// 1. Scan persisted SQLite tool events for brain/<uuid>/<artifact> references.
	if evs, err := s.store.ListSessionEvents(ctx, sess.SessionID, 0, 2000); err == nil && len(evs) > 0 {
		for _, ev := range evs {
			if ev.Type != "session.update" || len(ev.Payload) == 0 {
				continue
			}
			var p struct {
				Kind         string `json:"kind"`
				Title        string `json:"title"`
				InputSummary string `json:"input_summary"`
				Output       string `json:"output"`
			}
			if json.Unmarshal(ev.Payload, &p) != nil {
				continue
			}
			if p.Kind != "tool_call" && p.Kind != "tool_call_update" {
				continue
			}
			if tracker.BackfillFromToolSummary(sess.SessionID, p.Title, p.InputSummary, p.Output, now) {
				changed = true
			}
		}
	}

	// 2. Correlate against official ACP session/list entries (using cached snapshot first).
	if hasMissingSwarmConversationIDs(tracker.Activity()) {
		acpItems := s.snapshotCachedACPList()
		if len(acpItems) == 0 && s.acpMgr != nil {
			if ready, _, _ := s.acpMgr.Status(); ready {
				listCtx, listCancel := context.WithTimeout(ctx, 4*time.Second)
				if fresh, err := s.acpMgr.ListSessions(listCtx); err == nil && len(fresh) > 0 {
					s.setCachedACPList(fresh)
					acpItems = fresh
				}
				listCancel()
			}
		}
		if len(acpItems) > 0 {
			refs := make([]agentviz.SessionRef, 0, len(acpItems))
			for _, it := range acpItems {
				var updatedStr string
				if !it.UpdatedAt.IsZero() {
					updatedStr = it.UpdatedAt.UTC().Format(time.RFC3339)
				}
				refs = append(refs, agentviz.SessionRef{
					SessionID: it.SessionID,
					Cwd:       config.NormalizeACPCwd(it.Cwd),
					Title:     it.Title,
					UpdatedAt: updatedStr,
				})
			}
			if tracker.CorrelateWithSessionList(sess.SessionID, sess.Cwd, refs, now) {
				changed = true
			}
		}
	}

	snap := tracker.Activity()
	s.recordActivityChildLinks(sess.SessionID, snap)
	if changed {
		if rawJSON, err := agentviz.MarshalActivity(snap); err == nil {
			_ = s.store.UpdateSessionAgentActivityJSON(ctx, sess.SessionID, rawJSON)
		}
		if broadcast {
			s.emitEvent(sess.SessionID, "session.update", map[string]any{
				"kind":     "agent_activity_update",
				"activity": snap,
			})
		}
	}
	return snap
}

func (s *Server) getOrLoadActivityTracker(ctx context.Context, sessionID string) *agentviz.Tracker {
	s.activityMu.Lock()
	if tr, ok := s.activityTrackers[sessionID]; ok && tr != nil {
		s.activityMu.Unlock()
		return tr
	}
	s.activityMu.Unlock()

	raw, _ := s.store.GetSessionAgentActivityJSON(ctx, sessionID)
	fresh := agentviz.NewTracker(agentviz.UnmarshalActivity(raw))

	s.activityMu.Lock()
	defer s.activityMu.Unlock()
	if existing, ok := s.activityTrackers[sessionID]; ok && existing != nil {
		return existing
	}
	s.activityTrackers[sessionID] = fresh
	return fresh
}

func (s *Server) hasActiveTurn(sessionID string) bool {
	s.turnsMu.Lock()
	_, ok := s.activeTurns[sessionID]
	s.turnsMu.Unlock()
	return ok
}

// reconcileIdleSessionActivity clears stale "working"/"running" Swarm & subagent states
// when a session has no active turn (e.g., after session/load replay, turn completion/failure,
// cancel, or GET /activity on a legacy idle DB row).
func (s *Server) reconcileIdleSessionActivity(ctx context.Context, sessionID string, broadcast bool) *agentviz.AgentActivity {
	tracker := s.getOrLoadActivityTracker(ctx, sessionID)
	if tracker.ReconcileIdle(time.Now().UTC()) {
		snap := tracker.Activity()
		if rawJSON, err := agentviz.MarshalActivity(snap); err == nil {
			_ = s.store.UpdateSessionAgentActivityJSON(ctx, sessionID, rawJSON)
		}
		if broadcast {
			s.emitEvent(sessionID, "session.update", map[string]any{
				"kind":     "agent_activity_update",
				"activity": snap,
			})
		}
		return snap
	}
	return tracker.Activity()
}

func (s *Server) onACPServerStatus(agyReady bool, authStatus string) {
	if s.acpMgr != nil {
		s.acpMgr.PublishStatus(agyReady, authStatus)
		return
	}
	s.statusDeliveryMu.Lock()
	nextSeq := s.lastStatusSeq + 1
	s.statusDeliveryMu.Unlock()
	s.onACPServerStatusSeq(agyReady, authStatus, nextSeq)
}

func (s *Server) onACPPoolExit(pool string, generation uint64, intentional bool) {
	if intentional || s.shuttingDown.Load() || s.warmPool == nil {
		return
	}
	s.warmPool.HandleUnexpectedExit(pool, generation)
}

func (s *Server) abortUncommittedSession(sessionID string) {
	cl, gen, pool := s.acpMgr.SessionOwner(sessionID)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	s.disposeSession(ctx, sessionID, pool, gen, cl, true)
}

// onACPPermissionRequest handles `session/request_permission` from `agy acp`.
// CRITICAL: NO auto-timeout! Waits indefinitely until the user approves/rejects or the session/process is cancelled.
// If auto_approve_all is enabled globally, on sessionID, or on its parent session, immediately responds
// with the official ACP allow option without queueing a pending approval prompt.
func (s *Server) onACPPermissionRequest(reqCtx context.Context, pool string, rpcID json.RawMessage, params json.RawMessage) (any, *acp.RPCError) {
	var parsed map[string]json.RawMessage
	_ = json.Unmarshal(params, &parsed)
	rawSessionID := extractJSONString(parsed, "sessionId", "session_id")
	if rawSessionID != "" && s.isEphemeralACPSession(rawSessionID) {
		// Ephemeral /btw side-questions must never hang waiting for interactive tool approval.
		return map[string]any{"outcome": map[string]any{"outcome": "cancelled"}}, nil
	}
	finish, ok := s.beginACPWriteInPool(rawSessionID, pool)
	if !ok {
		return map[string]any{"outcome": map[string]any{"outcome": "cancelled"}}, nil
	}
	defer finish()
	sessionID := s.resolveLogicalSessionID(rawSessionID)

	// Determine the project root for risk classification. Missing/unknown projectRoot fails closed to "high".
	projectRoot := ""
	autoApprove := false
	dbCtx, dbCancel := context.WithTimeout(context.Background(), 5*time.Second)
	if sessionID != "" {
		if sess, err := s.store.GetSession(dbCtx, sessionID); err == nil && sess != nil {
			if proj, ok := s.projectByID(sess.ProjectID); ok {
				projectRoot = proj.Path
			} else if proj, ok := s.projectByPath(sess.Cwd); ok {
				projectRoot = proj.Path
			}
		}
	}
	autoApprove = s.isAutoApproveAllEnabled(dbCtx, sessionID)
	dbCancel()

	if autoApprove {
		classified := permission.ClassifyPayload(params, projectRoot)
		if optID := permission.SelectAutoAllowOptionID(classified.Options); optID != "" {
			s.logger.Info("auto-approved ACP permission request via auto_approve_all",
				"session_id", sessionID,
				"tool_name", classified.ToolName,
				"option_id", optID,
			)
			return map[string]any{
				"outcome": map[string]any{
					"outcome":  "selected",
					"optionId": optID,
				},
			}, nil
		}
	}

	req, waiter, err := s.permQueue.RegisterClassified("", sessionID, strings.TrimSpace(string(rpcID)), params, projectRoot)
	finish()
	if err != nil {
		s.logger.Error("register permission request failed", "session_id", sessionID, "err", err)
		return map[string]any{"outcome": map[string]any{"outcome": "cancelled"}}, nil
	}

	select {
	case dec := <-waiter:
		if dec.Status == permission.StatusResolved && dec.OptionID != "" {
			return map[string]any{
				"outcome": map[string]any{
					"outcome":  "selected",
					"optionId": dec.OptionID,
				},
			}, nil
		}
		return map[string]any{
			"outcome": map[string]any{
				"outcome": "cancelled",
			},
		}, nil
	case <-reqCtx.Done():
		_, _, _ = s.permQueue.Cancel(req.ReqID, "acp_closed")
		return map[string]any{
			"outcome": map[string]any{
				"outcome": "cancelled",
			},
		}, nil
	}
}

func (s *Server) onPermissionCreated(req *permission.Request) error {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	payloadBytes, _ := json.Marshal(req)
	if err := s.store.SavePermission(ctx, store.PermissionRecord{
		ReqID:       req.ReqID,
		SessionID:   req.SessionID,
		RPCID:       req.RPCID,
		RiskLevel:   string(req.RiskLevel),
		Summary:     req.Summary,
		PayloadJSON: payloadBytes,
		Status:      store.PermStatusPending,
		CreatedAt:   req.CreatedAt,
	}); err != nil {
		s.logger.Error("persist pending permission failed", "req_id", req.ReqID, "err", err)
	}

	if req.SessionID != "" {
		s.setTurnWait(req.SessionID, "permission:"+req.ReqID, true)
		_ = s.store.UpdateSessionStatus(ctx, req.SessionID, store.StatusWaitingPermission)
	}

	s.emitEvent(req.SessionID, "permission.requested", map[string]any{
		"req_id":          req.ReqID,
		"session_id":      req.SessionID,
		"tool_name":       req.ToolName,
		"title":           req.Title,
		"summary":         req.Summary,
		"command_or_path": req.CommandOrPath,
		"diff_preview":    req.DiffPreview,
		"risk_level":      string(req.RiskLevel),
		"options":         req.Options,
		"created_at":      req.CreatedAt.UTC().Format(time.RFC3339Nano),
	})
	return nil
}

func (s *Server) onPermissionResolved(req *permission.Request, dec permission.Decision) error {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	_ = s.store.ResolvePermission(ctx, req.ReqID, string(dec.Status), dec.OptionID, dec.ResolvedAt)
	s.setTurnWait(req.SessionID, "permission:"+req.ReqID, false)

	if req.SessionID != "" && len(s.permQueue.ListPendingBySession(req.SessionID)) == 0 {
		s.turnsMu.Lock()
		st, isRunning := s.activeTurns[req.SessionID]
		isParked := isRunning && st != nil && st.parkedWaitingSubagents
		s.turnsMu.Unlock()
		if isRunning && !isParked {
			_ = s.store.UpdateSessionStatus(ctx, req.SessionID, store.StatusRunning)
		} else {
			_ = s.store.UpdateSessionStatus(ctx, req.SessionID, store.StatusIdle)
		}
	}

	s.emitEvent(req.SessionID, "permission.resolved", map[string]any{
		"req_id":             req.ReqID,
		"decision_option_id": dec.OptionID,
		"resolved_by":        dec.ResolvedBy,
		"status":             string(dec.Status),
	})
	return nil
}

// --- REST Handlers ---

func (s *Server) resolveConfigTemplate(ctx context.Context) *acp.SessionConfigTemplate {
	if s.warmPool != nil {
		if tpl := s.warmPool.ConfigTemplate(); tpl != nil {
			return tpl
		}
	}
	if s.acpMgr != nil {
		if tpl := s.acpMgr.CachedConfigTemplate(); tpl != nil {
			return tpl
		}
	}
	tpl, err := s.store.GetConfigTemplate(ctx)
	if err != nil {
		s.logger.Warn("read config template failed", "err", err)
		return nil
	}
	return tpl
}

func (s *Server) persistConfigTemplate(ctx context.Context, meta *acp.SessionMeta) {
	tpl := acp.NewSessionConfigTemplate(meta)
	if tpl == nil {
		return
	}
	if _, ok := ctx.Deadline(); !ok {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, 5*time.Second)
		defer cancel()
	}
	if err := s.store.SaveConfigTemplate(ctx, tpl); err != nil {
		s.logger.Warn("persist config template failed", "session_id", meta.SessionID, "err", err)
	}
}

func (s *Server) resolveAvailableCommandsTemplate(ctx context.Context) []acp.AvailableCommand {
	if s.warmPool != nil {
		if cmds := s.warmPool.AvailableCommandsTemplate(); len(cmds) > 0 {
			return cmds
		}
	}
	if s.acpMgr != nil {
		if cmds := acp.NormalizeAvailableCommands(s.acpMgr.CachedAvailableCommandsTemplate()); len(cmds) > 0 {
			return cmds
		}
	}
	if s.store == nil {
		return nil
	}
	cmds, err := s.store.GetAvailableCommandsTemplate(ctx)
	if err != nil {
		s.logger.Warn("read available commands template failed", "err", err)
		return nil
	}
	return cmds
}

func (s *Server) persistAvailableCommandsTemplate(ctx context.Context, sessionID string, cmds []acp.AvailableCommand) {
	if s.store == nil || len(cmds) == 0 {
		return
	}
	normalized := acp.NormalizeAvailableCommands(cmds)
	if len(normalized) == 0 {
		return
	}
	if _, ok := ctx.Deadline(); !ok {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, 5*time.Second)
		defer cancel()
	}
	if err := s.store.SaveAvailableCommandsTemplate(ctx, normalized); err != nil {
		s.logger.Warn("persist available commands template failed", "session_id", sessionID, "err", err)
	}
}

func (s *Server) handleInfo(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()

	latestSeq, _ := s.store.LatestSeq(ctx)
	activeTasks, _ := s.store.CountActiveSessions(ctx)
	agyReady, authStatus, agyVersion := s.acpMgr.Status()
	recentCfg, _ := s.store.GetRecentModelConfig(ctx)

	resp := map[string]any{
		"server_name":              s.serverName(),
		"bridge_version":           BridgeVersion,
		"db_epoch":                 s.store.DBEpoch(),
		"agy_version":              agyVersion,
		"auth_status":              authStatus,
		"agy_ready":                agyReady,
		"latest_seq":               latestSeq,
		"active_task_count":        activeTasks,
		"pending_permission_count": s.permQueue.PendingCount(),
		"platform":                 runtime.GOOS,
		"local_listen":             s.getLocalListenAddr(),
		"remote_listen":            s.getRemoteListenAddr(),
		"proxy":                    s.currentProxyStatus(),
	}
	if recentCfg.Model != "" || recentCfg.ThinkingLevel != "" {
		resp["recent_config"] = recentCfg
	}
	if tpl := s.resolveConfigTemplate(ctx); tpl != nil {
		resp["config_template"] = tpl
	}
	if cmds := s.resolveAvailableCommandsTemplate(ctx); len(cmds) > 0 {
		resp["available_commands"] = cmds
	}
	if s.warmPool != nil {
		resp["warm_pool"] = s.warmPool.Snapshot()
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) autoDiscoverWorkspaces() bool {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	return s.cfg != nil && s.cfg.Agy.AutoDiscoverWorkspaces
}

func (s *Server) hasCompletedInitialSync() bool {
	s.syncMu.Lock()
	defer s.syncMu.Unlock()
	return s.hasSyncedOnce
}

func (s *Server) isSyncInFlight() bool {
	s.syncMu.Lock()
	defer s.syncMu.Unlock()
	return s.syncInFlight != nil
}

func (s *Server) handleListProjects(w http.ResponseWriter, r *http.Request) {
	forceSync := r.URL.Query().Get("sync") == "true"
	needSync := !s.IsACPStarting() && s.autoDiscoverWorkspaces() && (!s.hasCompletedInitialSync() || s.isSyncInFlight() || forceSync)
	timeout := 15 * time.Second
	if needSync {
		timeout = 45 * time.Second
	}
	ctx, cancel := context.WithTimeout(r.Context(), timeout)
	defer cancel()

	if needSync {
		_ = s.syncSessionsFromACP(ctx, forceSync)
	}

	activeByProj, _ := s.store.CountActiveSessionsByProject(ctx)
	projects := s.snapshotProjects()

	type projectSummary struct {
		ID             string `json:"id"`
		Name           string `json:"name"`
		Path           string `json:"path"`
		GitBranch      string `json:"git_branch"`
		DirtyCount     int    `json:"dirty_count"`
		ActiveSessions int    `json:"active_sessions"`
	}

	items := make([]projectSummary, len(projects))
	sem := make(chan struct{}, 6)
	var wg sync.WaitGroup
	for i, p := range projects {
		items[i] = projectSummary{
			ID:             p.ID,
			Name:           p.Name,
			Path:           p.Path,
			ActiveSessions: activeByProj[p.ID],
		}
		wg.Add(1)
		go func(idx int, projPath string) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			gitCtx, gitCancel := context.WithTimeout(ctx, 3*time.Second)
			if st, err := fsgit.GitStatus(gitCtx, projPath); err == nil && st != nil {
				items[idx].GitBranch = st.Branch
				items[idx].DirtyCount = st.DirtyCount
			}
			gitCancel()
		}(i, p.Path)
	}
	wg.Wait()

	writeJSON(w, http.StatusOK, map[string]any{"projects": items})
}

func (s *Server) handleListSessions(w http.ResponseWriter, r *http.Request) {
	includeArchived := true
	if r.URL.Query().Has("include_archived") {
		var err error
		includeArchived, err = strconv.ParseBool(r.URL.Query().Get("include_archived"))
		if err != nil {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid include_archived")
			return
		}
	}
	ctx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
	defer cancel()

	forceSync := r.URL.Query().Get("sync") == "true"
	if !s.IsACPStarting() {
		_ = s.syncSessionsFromACP(ctx, forceSync)
	}

	projectID := strings.TrimSpace(r.URL.Query().Get("project_id"))
	sessions, err := s.store.ListSessionsFiltered(ctx, projectID, includeArchived)
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}
	s.healStaleSessionStatuses(ctx, sessions)
	s.enrichSessionsAttention(ctx, sessions)
	writeJSON(w, http.StatusOK, map[string]any{"sessions": sessions})
}

func (s *Server) handleSearchSessions(w http.ResponseWriter, r *http.Request) {
	params := r.URL.Query()
	query := strings.TrimSpace(params.Get("q"))
	if utf8.RuneCountInString(query) > 200 {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "q must contain at most 200 characters")
		return
	}
	if query == "" {
		writeJSON(w, http.StatusOK, map[string]any{
			"query": "", "results": []store.SessionSearchHit{}, "truncated": false,
		})
		return
	}

	limit := 20
	if params.Has("limit") {
		var err error
		limit, err = strconv.Atoi(params.Get("limit"))
		if err != nil || limit <= 0 {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid limit")
			return
		}
		limit = min(limit, 50)
	}
	includeArchived := false
	if params.Has("include_archived") {
		var err error
		includeArchived, err = strconv.ParseBool(params.Get("include_archived"))
		if err != nil {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid include_archived")
			return
		}
	}

	role := strings.ToLower(strings.TrimSpace(params.Get("role")))
	switch role {
	case "", "user", "assistant":
	default:
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid role (expected user or assistant)")
		return
	}
	projectID := strings.TrimSpace(params.Get("project_id"))

	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()
	hits, truncated, err := s.store.SearchSessionsWithOptions(ctx, store.SessionSearchOptions{
		Query:           query,
		Limit:           limit,
		IncludeArchived: includeArchived,
		ProjectID:       projectID,
		Role:            role,
	})
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"query": query, "results": hits, "truncated": truncated,
	})
}

func (s *Server) handlePatchSessionMeta(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Title    *string `json:"title"`
		Pinned   *bool   `json:"pinned"`
		Archived *bool   `json:"archived"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	if req.Title == nil && req.Pinned == nil && req.Archived == nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "empty session metadata patch")
		return
	}
	if req.Title != nil {
		*req.Title = strings.TrimSpace(*req.Title)
		if *req.Title == "" || utf8.RuneCountInString(*req.Title) > 200 {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "title must contain 1 to 200 characters")
			return
		}
	}

	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()
	sessionID := r.PathValue("id")
	updated, err := s.store.UpdateSessionMeta(ctx, sessionID, store.SessionMetaPatch{
		Title: req.Title, Pinned: req.Pinned, Archived: req.Archived,
	})
	if err != nil {
		if errors.Is(err, store.ErrNotFound) {
			writeError(w, http.StatusNotFound, CodeNotFound, err.Error())
		} else {
			writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		}
		return
	}
	s.enrichSessionAttention(ctx, updated)
	s.emitEvent(sessionID, "session.updated", map[string]any{"session": updated})
	writeJSON(w, http.StatusOK, map[string]any{"session": updated})
}

func (s *Server) syncSessionsFromACP(ctx context.Context, force bool) error {
	s.syncMu.Lock()
	if fl := s.syncInFlight; fl != nil {
		s.syncMu.Unlock()
		select {
		case <-fl.done:
			return fl.err
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	if !force && s.hasSyncedOnce && time.Since(s.lastListSync) < sessionListSyncMinGap {
		s.syncMu.Unlock()
		return nil
	}
	fl := &sessionSyncFlight{done: make(chan struct{})}
	s.syncInFlight = fl
	s.syncMu.Unlock()

	if !s.startBackground(func() {
		runCtx, cancel := context.WithTimeout(s.rootCtx, 45*time.Second)
		defer cancel()

		changed, skippedUnknown, observedEpoch, err := s.runSyncSessionsFromACP(runCtx)
		if err == nil && skippedUnknown {
			if inFlight, _ := s.sessionCreateSnapshot(); inFlight == 0 && (s.acpMgr == nil || !s.acpMgr.HasAnyUnresolvedCreates()) {
				retryChanged, retrySkipped, retryEpoch, retryErr := s.runSyncSessionsFromACP(runCtx)
				if retryErr == nil {
					changed = changed || retryChanged
					skippedUnknown = retrySkipped
					observedEpoch = retryEpoch
				}
			}
		}

		s.syncMu.Lock()
		if err == nil && !skippedUnknown {
			s.lastListSync = time.Now()
			s.hasSyncedOnce = true
		}
		fl.err = err
		if s.syncInFlight == fl {
			s.syncInFlight = nil
		}
		close(fl.done)
		s.syncMu.Unlock()

		if err == nil && skippedUnknown {
			s.scheduleSyncAfterSessionCreate(observedEpoch)
		}
		if err == nil && changed && !s.shuttingDown.Load() {
			s.broadcastSyncSnapshot()
		}
	}) {
		s.syncMu.Lock()
		fl.err = context.Canceled
		if s.syncInFlight == fl {
			s.syncInFlight = nil
		}
		close(fl.done)
		s.syncMu.Unlock()
		return context.Canceled
	}

	select {
	case <-fl.done:
		return fl.err
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (s *Server) runSyncSessionsFromACP(ctx context.Context) (bool, bool, uint64, error) {
	s.flushPendingRetires(ctx)
	startInFlight, startEpoch := s.sessionCreateSnapshot()
	reconcileEpochs := s.acpMgr.SnapshotPermanentQuarantines()
	items, listedPools, err := s.acpMgr.ListSessionsWithPools(ctx)
	if err != nil {
		return false, false, startEpoch, err
	}
	s.acpDiscoveryMu.RLock()
	defer s.acpDiscoveryMu.RUnlock()
	endInFlight, endEpoch := s.sessionCreateSnapshot()
	overlapped := startInFlight > 0 || endInFlight > 0 || startEpoch != endEpoch
	s.setCachedACPList(items)

	canReconcilePool := func(pool string) bool {
		if overlapped || !listedPools[pool] || len(reconcileEpochs) == 0 {
			return false
		}
		expectedEpoch, ok := reconcileEpochs[pool]
		if !ok || s.acpMgr.HasUnresolvedCreates(pool) {
			return false
		}
		curEpoch, active := s.acpMgr.PermanentQuarantineEpoch(pool)
		return active && curEpoch == expectedEpoch
	}
	reconcileFailed := make(map[string]bool)

	autoDiscover := s.autoDiscoverWorkspaces()
	defaultWorkspace := s.cfg.DefaultWorkspaceDir()
	projectsAdded := false
	sessionsChanged := false
	skippedUnknown := false

	for _, it := range items {
		sessionID := strings.TrimSpace(it.SessionID)
		if sessionID == "" {
			continue
		}
		if s.shouldSkipSyncedACPSession(sessionID) {
			continue
		}
		pool := strings.TrimSpace(it.Pool)
		if pool == "" {
			pool = store.PoolStandard
		}
		existing, getErr := s.store.GetSession(ctx, sessionID)
		isExisting := getErr == nil && existing != nil
		if !isExisting && s.acpMgr.IsDiscoveryQuarantined(pool) {
			if canReconcilePool(pool) {
				if getErr != nil && !errors.Is(getErr, store.ErrNotFound) {
					reconcileFailed[pool] = true
				} else if _, rerr := s.retireWarmACPSessionCtx(ctx, sessionID); rerr != nil {
					reconcileFailed[pool] = true
				}
				continue
			}
			if !s.acpMgr.IsDiscoveryPermanentlyQuarantined(pool) {
				s.acpAliasMu.Lock()
				s.syncDeferredAfterCreate = true
				s.acpAliasMu.Unlock()
				skippedUnknown = true
			}
			continue
		}
		if !isExisting && overlapped {
			skippedUnknown = true
			continue
		}
		// Re-check skip state AFTER quarantine/overlap checks: a late session/new handler
		// always records the session as warm/retired before clearing unresolvedCreates, so
		// ordering this check after IsDiscoveryQuarantined closes the TOCTOU window where a
		// concurrent sync checked shouldSkipSyncedACPSession before the late handler ran.
		if !isExisting && s.shouldSkipSyncedACPSession(sessionID) {
			continue
		}

		normCwd := config.NormalizeACPCwd(it.Cwd)

		var (
			projectID string
			cwd       string
		)
		if !autoDiscover {
			// Hardened remote server mode: strictly import only sessions matching a configured
			// whitelisted project or the configured default CLI workspace (project_id = "").
			if normCwd == "" || config.IsGeminiPath(normCwd) {
				continue
			}
			if proj, ok := s.projectByPath(normCwd); ok {
				projectID = proj.ID
				cwd = proj.Path
			} else if s.cfg.IsDefaultWorkspacePath(normCwd) {
				projectID = ""
				cwd = defaultWorkspace
			} else {
				continue
			}
		} else {
			// Local auto-discovery mode: import every session from official ACP `session/list`,
			// automatically registering valid existing non-.gemini workspace directories and
			// mapping empty/missing/default/.gemini cwds safely to No Project (`project_id = ""`).
			if normCwd != "" && !config.IsGeminiPath(normCwd) {
				if proj, ok := s.projectByPath(normCwd); ok {
					projectID = proj.ID
					cwd = proj.Path
				} else if s.cfg.IsDefaultWorkspacePath(normCwd) || !filepath.IsAbs(normCwd) {
					projectID = ""
					cwd = defaultWorkspace
				} else if isValidAutoDiscoverDir(normCwd) {
					proj, added := s.registerAutoDiscoveredProject(normCwd)
					if added {
						projectsAdded = true
					}
					projectID = proj.ID
					cwd = proj.Path
				} else {
					projectID = ""
					cwd = defaultWorkspace
				}
			} else {
				projectID = ""
				cwd = defaultWorkspace
			}
		}

		if cwd == defaultWorkspace && defaultWorkspace != "" {
			_ = os.MkdirAll(defaultWorkspace, 0755)
		}

		if isExisting {
			desiredPool := pool
			if existing.Pool == store.PoolSandbox {
				desiredPool = store.PoolSandbox
			}
			targetProjectID := existing.ProjectID
			targetCwd := existing.Cwd
			if existing.ProjectID != projectID {
				_, stillValid := s.projectByID(existing.ProjectID)
				if existing.ProjectID == "" || projectID != "" || !stillValid {
					targetProjectID = projectID
					targetCwd = cwd
				}
			} else if !config.PathsEqual(existing.Cwd, cwd) {
				targetCwd = cwd
			}
			needMetaUpdate := (it.Title != "" && existing.Title == "") ||
				existing.Pool != desiredPool ||
				existing.ProjectID != targetProjectID ||
				!config.PathsEqual(existing.Cwd, targetCwd)
			if needMetaUpdate {
				if uerr := s.store.UpdateSessionDiscoveryMeta(ctx, sessionID, targetProjectID, targetCwd, desiredPool, it.Title); uerr == nil {
					sessionsChanged = true
				}
			}
			s.acpMgr.RegisterSessionPool(sessionID, desiredPool)
			continue
		}

		// Final fence immediately before importing an unknown session into SQLite:
		// confirm neither quarantine nor retirement/warm marking raced while resolving cwd.
		if s.acpMgr.IsDiscoveryQuarantined(pool) {
			if !s.acpMgr.IsDiscoveryPermanentlyQuarantined(pool) {
				s.acpAliasMu.Lock()
				s.syncDeferredAfterCreate = true
				s.acpAliasMu.Unlock()
				skippedUnknown = true
			}
			continue
		}
		if s.shouldSkipSyncedACPSession(sessionID) {
			continue
		}
		updated := it.UpdatedAt
		if updated.IsZero() {
			updated = time.Now().UTC()
		}
		if uerr := s.store.UpsertSession(ctx, store.Session{
			SessionID: sessionID,
			ProjectID: projectID,
			Cwd:       cwd,
			Pool:      pool,
			Title:     it.Title,
			Status:    store.StatusIdle,
			CreatedAt: updated,
			UpdatedAt: updated,
		}); uerr == nil {
			sessionsChanged = true
			s.markACPSessionCommitted(sessionID)
		}
		s.acpMgr.RegisterSessionPool(sessionID, pool)
	}

	for pool, expectedEpoch := range reconcileEpochs {
		if reconcileFailed[pool] || !canReconcilePool(pool) {
			continue
		}
		s.cleanupMu.Lock()
		delete(s.pendingQuarantinePools, pool)
		s.cleanupMu.Unlock()
		if err := s.store.ClearACPDiscoveryQuarantine(ctx, pool); err != nil {
			s.cleanupMu.Lock()
			s.pendingQuarantinePools[pool] = struct{}{}
			s.cleanupMu.Unlock()
			s.logger.Warn("clear ACP discovery quarantine failed", "pool", pool, "err", err)
			continue
		}
		if !s.acpMgr.ClearDiscoveryQuarantine(pool, expectedEpoch) && s.acpMgr.IsDiscoveryPermanentlyQuarantined(pool) {
			s.onDiscoveryQuarantine(pool)
		}
	}

	if projectsAdded && !s.shuttingDown.Load() {
		s.cfgMu.Lock()
		if err := s.saveConfigLocked(); err != nil {
			s.logger.Warn("persist auto-discovered workspaces to config failed", "err", err)
		}
		s.cfgMu.Unlock()
	}

	return projectsAdded || sessionsChanged, skippedUnknown, endEpoch, nil
}

// isValidAutoDiscoverDir verifies that dirPath is an existing local directory outside ~/.gemini
// (including after resolving symlinks/NTFS junctions).
func isValidAutoDiscoverDir(dirPath string) bool {
	if strings.TrimSpace(dirPath) == "" || !filepath.IsAbs(dirPath) || config.IsGeminiPath(dirPath) {
		return false
	}
	info, err := os.Stat(dirPath)
	if err != nil || !info.IsDir() {
		return false
	}
	if resolved, rerr := filepath.EvalSymlinks(dirPath); rerr == nil {
		if config.IsGeminiPath(resolved) {
			return false
		}
	}
	return true
}

// registerAutoDiscoveredProject thread-safely registers dirPath in s.cfg.Projects (deduplicating
// case-insensitively on Windows and across symlinks). Caller persists via saveConfigLocked().
func (s *Server) registerAutoDiscoveredProject(dirPath string) (config.ProjectConfig, bool) {
	cleanPath := filepath.Clean(dirPath)

	s.cfgMu.Lock()
	defer s.cfgMu.Unlock()

	if existing, ok := s.cfg.ProjectByPath(cleanPath); ok {
		return *existing, false
	}

	name := filepath.Base(cleanPath)
	if name == "" || name == "." || name == string(os.PathSeparator) || name == "/" {
		if vol := filepath.VolumeName(cleanPath); vol != "" {
			name = strings.TrimSuffix(vol, ":")
		} else {
			name = "workspace"
		}
	}

	baseSlug := slugifyProjectID(name)
	pid := baseSlug
	for n := 2; ; n++ {
		if _, dup := s.cfg.ProjectByID(pid); !dup && !isProjectlessID(pid) {
			break
		}
		pid = fmt.Sprintf("%s-%d", baseSlug, n)
	}

	proj := config.ProjectConfig{
		ID:   pid,
		Name: name,
		Path: cleanPath,
	}
	s.cfg.Projects = append(s.cfg.Projects, proj)
	return proj, true
}

func (s *Server) broadcastSyncSnapshot() {
	if s.hub == nil || s.shuttingDown.Load() {
		return
	}
	s.eventMu.Lock()
	defer s.eventMu.Unlock()
	if s.shuttingDown.Load() {
		return
	}
	ctx, cancel := context.WithTimeout(s.rootCtx, 5*time.Second)
	defer cancel()
	snap, err := s.buildSnapshot(ctx)
	if err != nil {
		return
	}
	payload, err := json.Marshal(snap)
	if err != nil {
		return
	}
	s.hub.Broadcast(store.Event{
		Seq:       0,
		Ts:        time.Now().UTC().Format(time.RFC3339Nano),
		SessionID: "",
		Type:      "sync.snapshot",
		Payload:   payload,
	})
}

func isProjectlessID(id string) bool {
	switch strings.ToLower(strings.TrimSpace(id)) {
	case "", "_cli", "_none", "__none__", "default", "none":
		return true
	default:
		return false
	}
}

func (s *Server) resolveSessionProjectTarget(rawProjectID string, requireDirExists bool) (projectID, cwd string, statusCode int, errCode, errMsg string) {
	trimmed := strings.TrimSpace(rawProjectID)
	if proj, ok := s.projectByID(trimmed); ok {
		resolved, err := config.ResolveSafeWorkspacePath(proj.Path)
		if err != nil {
			return "", "", http.StatusForbidden, CodeForbiddenPath, "project path is unsafe"
		}
		if requireDirExists {
			info, err := os.Stat(resolved)
			if err != nil || !info.IsDir() {
				return "", "", http.StatusBadRequest, CodeBadRequest, fmt.Sprintf("project %q directory does not exist", proj.ID)
			}
		}
		return proj.ID, resolved, 0, "", ""
	}
	if isProjectlessID(trimmed) {
		s.cfgMu.RLock()
		raw := s.cfg.DefaultWorkspaceDir()
		s.cfgMu.RUnlock()
		resolved, err := config.ResolveSafeWorkspacePath(raw)
		if err != nil {
			return "", "", http.StatusForbidden, CodeForbiddenPath, "default workspace path is unsafe"
		}
		resolved, err = config.EnsureSafeWorkspaceDir(resolved)
		if err != nil {
			return "", "", http.StatusInternalServerError, CodeInternalError, fmt.Sprintf("prepare default CLI workspace: %v", err)
		}
		return "", resolved, 0, "", ""
	}
	return "", "", http.StatusNotFound, CodeNotFound, fmt.Sprintf("project %q is not in configured whitelist", rawProjectID)
}

func (s *Server) handlePrewarmSession(w http.ResponseWriter, r *http.Request) {
	var req struct {
		ProjectID string `json:"project_id"`
		Sandbox   bool   `json:"sandbox"`
	}
	if r.Body != nil {
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
			return
		}
	}
	projectID, cwd, statusCode, errCode, errMsg := s.resolveSessionProjectTarget(req.ProjectID, true)
	if errCode != "" {
		writeError(w, statusCode, errCode, errMsg)
		return
	}
	pool := acp.PoolStandard
	if req.Sandbox {
		pool = acp.PoolSandbox
	}
	status := "disabled"
	if s.warmPool != nil {
		status = s.warmPool.Hint(pool, canonicalWarmProjectID(projectID), cwd)
	}
	resp := map[string]any{
		"status":     status,
		"pool":       pool,
		"project_id": projectID,
	}
	cmdCtx, cmdCancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cmdCancel()
	if cmds := s.resolveAvailableCommandsTemplate(cmdCtx); len(cmds) > 0 {
		resp["available_commands"] = cmds
	}
	writeJSON(w, http.StatusAccepted, resp)
}

func (s *Server) handleCreateSession(w http.ResponseWriter, r *http.Request) {
	if s.IsACPStarting() {
		writeAgyStartingError(w)
		return
	}
	var req struct {
		ProjectID      string   `json:"project_id"`
		WorktreePath   string   `json:"worktree_path"`
		Sandbox        bool     `json:"sandbox"`
		Title          string   `json:"title"`
		AdditionalDirs []string `json:"additional_dirs"`
		Model          string   `json:"model"`
		ThinkingLevel  string   `json:"thinking_level"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	useWorktree := strings.TrimSpace(req.WorktreePath) != ""
	if useWorktree && isProjectlessID(req.ProjectID) {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "worktree_path requires project_id")
		return
	}

	additionalDirs, statusCode, errCode, errMsg := validateAdditionalDirs(req.AdditionalDirs)
	if errCode != "" {
		writeError(w, statusCode, errCode, errMsg)
		return
	}

	projectID, cwd, statusCode, errCode, errMsg := s.resolveSessionProjectTarget(req.ProjectID, false)
	if errCode != "" {
		writeError(w, statusCode, errCode, errMsg)
		return
	}
	if useWorktree {
		verified, err := fsgit.ResolveVerifiedWorktree(r.Context(), cwd, req.WorktreePath)
		if err != nil {
			s.writeFSGitError(w, err)
			return
		}
		cwd = verified
	}

	pool := store.PoolStandard
	if req.Sandbox {
		pool = store.PoolSandbox
	}
	warmProjID := canonicalWarmProjectID(projectID)

	ctx, cancel := context.WithTimeout(r.Context(), 35*time.Second)
	defer cancel()
	ctx, endOperation, admitted := s.admitSessionCreate(ctx)
	if !admitted {
		writeError(w, http.StatusServiceUnavailable, CodeInternalError, "server is shutting down")
		return
	}
	defer endOperation()

	var (
		meta          *acp.SessionMeta
		abortSession  func()
		usedWarmClaim bool
		err           error
	)
	if !useWorktree && s.warmPool != nil && s.warmPool.Enabled() && len(additionalDirs) == 0 {
		meta, abortSession, usedWarmClaim = s.warmPool.Claim(ctx, pool, warmProjID, cwd)
	}
	if !usedWarmClaim {
		if ctx.Err() != nil {
			s.writeACPError(w, ctx.Err())
			return
		}
		endCreate := s.beginSessionCreate()
		meta, _, err = s.acpMgr.NewSessionInPoolWithGen(ctx, pool, cwd, additionalDirs)
		endCreate()
		if err != nil {
			s.writeACPError(w, err)
			return
		}
		coldID := meta.SessionID
		coldClient, coldGen, coldPool := s.acpMgr.SessionOwner(coldID)
		abortSession = func() {
			cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cleanupCancel()
			s.disposeSession(cleanupCtx, coldID, coldPool, coldGen, coldClient, true)
		}
	}
	committed := false
	defer func() {
		if !committed && abortSession != nil {
			abortSession()
		}
	}()

	// Default newly created sessions to the most recently used model and thinking intensity
	// (or explicit client draft selections), strictly via official ACP `session/set_config_option`.
	recentCfg, _ := s.store.GetRecentModelConfig(ctx)
	reqModel := strings.TrimSpace(req.Model)
	reqThinking := strings.TrimSpace(req.ThinkingLevel)
	desiredModel := firstNonEmptyString(reqModel, recentCfg.Model)
	desiredThinking := firstNonEmptyString(reqThinking, recentCfg.ThinkingLevel)
	meta = s.applyPreferredSessionConfig(ctx, meta.SessionID, meta, desiredModel, desiredThinking)

	var saveExplicitModel, saveExplicitThinking string
	if reqModel != "" && strings.EqualFold(strings.TrimSpace(meta.CurrentModel), reqModel) {
		saveExplicitModel = meta.CurrentModel
	}
	if reqThinking != "" && strings.EqualFold(strings.TrimSpace(meta.CurrentThinkingLevel), reqThinking) {
		saveExplicitThinking = meta.CurrentThinkingLevel
	}
	if saveExplicitModel != "" || saveExplicitThinking != "" {
		_ = s.store.SaveRecentModelConfig(ctx, saveExplicitModel, saveExplicitThinking)
	}

	now := time.Now().UTC()
	sess := store.Session{
		SessionID:     meta.SessionID,
		ProjectID:     projectID,
		Cwd:           cwd,
		Pool:          pool,
		Title:         strings.TrimSpace(req.Title),
		Status:        store.StatusIdle,
		Model:         meta.CurrentModel,
		ThinkingLevel: meta.CurrentThinkingLevel,
		Mode:          meta.CurrentModeID,
		CreatedAt:     now,
		UpdatedAt:     now,
	}
	s.acpDiscoveryMu.Lock()
	s.acpRewindMu.Lock()
	err = s.createSessionWithEvent(ctx, sess)
	cmds := []acp.AvailableCommand{}
	if err == nil {
		cmds = s.replaySessionCommands(sess.SessionID, sess.SessionID)
	}
	s.acpRewindMu.Unlock()
	s.acpDiscoveryMu.Unlock()
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}
	committed = true
	s.persistConfigTemplate(ctx, meta)
	s.persistAvailableCommandsTemplate(ctx, sess.SessionID, cmds)
	if s.warmPool != nil {
		resumedSeed := s.warmPool.syncAuthFromManager()
		if !useWorktree && !resumedSeed && !usedWarmClaim {
			s.warmPool.EnsureMinIdle(pool, warmProjID, cwd)
		}
	}

	sess.AttentionState = store.ComputeAttentionState(sess.Status, false, 0)
	writeJSON(w, http.StatusCreated, map[string]any{
		"session":            sess,
		"session_id":         sess.SessionID,
		"config_options":     meta.ConfigOptions,
		"modes":              meta.Modes,
		"current_mode_id":    meta.CurrentModeID,
		"available_commands": cmds,
	})
}

// applyPreferredSessionConfig applies preferred model and thinking intensity onto a fresh ACP session
// using only option IDs/values returned by official `agy acp`:
//  1. Apply model first (only if offered in configOptions and different from currentValue),
//     updating meta from the response since valid thinking levels can depend on the selected model.
//  2. Inspect the refreshed configOptions and apply thinking intensity only if offered and different.
//
// Unsupported/deprecated values or RPC errors are gracefully skipped so session creation never fails.
func (s *Server) applyPreferredSessionConfig(
	ctx context.Context,
	acpSessionID string,
	meta *acp.SessionMeta,
	desiredModel string,
	desiredThinking string,
) *acp.SessionMeta {
	if meta == nil {
		return nil
	}
	desiredModel = strings.TrimSpace(desiredModel)
	desiredThinking = strings.TrimSpace(desiredThinking)

	if desiredModel != "" {
		if modelOpt := meta.FindModelOption(); modelOpt != nil {
			if canonical, ok := acp.MatchConfigOptionValue(modelOpt, desiredModel); ok && canonical != modelOpt.CurrentValue {
				if updated, err := s.acpMgr.SetConfig(ctx, acpSessionID, canonical, "", ""); err != nil {
					s.logger.Warn("apply preferred model on new session failed; keeping ACP default",
						"session_id", acpSessionID,
						"model", canonical,
						"err", err,
					)
				} else if updated != nil {
					meta = updated
				}
			}
		}
	}

	if desiredThinking != "" {
		if thinkingOpt := meta.FindThinkingOption(); thinkingOpt != nil {
			if canonical, ok := acp.MatchConfigOptionValue(thinkingOpt, desiredThinking); ok && canonical != thinkingOpt.CurrentValue {
				if updated, err := s.acpMgr.SetConfig(ctx, acpSessionID, "", canonical, ""); err != nil {
					s.logger.Warn("apply preferred thinking_level on new session failed; keeping ACP default",
						"session_id", acpSessionID,
						"thinking_level", canonical,
						"err", err,
					)
				} else if updated != nil {
					meta = updated
				}
			}
		}
	}

	return meta
}

func (s *Server) handleActivateSession(w http.ResponseWriter, r *http.Request) {
	if s.IsACPStarting() {
		writeAgyStartingError(w)
		return
	}
	sessionID := strings.TrimSpace(r.PathValue("id"))
	if sessionID == "" {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "session id is required")
		return
	}

	var req struct {
		ParentSessionID string `json:"parent_session_id"`
		Title           string `json:"title"`
		Role            string `json:"role"`
	}
	if r.Body != nil {
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
			return
		}
	}
	req.ParentSessionID = strings.TrimSpace(req.ParentSessionID)
	req.Title = strings.TrimSpace(req.Title)
	req.Role = strings.TrimSpace(req.Role)
	release, ok := s.beginSessionOperation(w, sessionID, false)
	if !ok {
		return
	}
	defer release()

	ctx, cancel := context.WithTimeout(r.Context(), 35*time.Second)
	defer cancel()

	var createdChild bool
	sess, err := s.store.GetSession(ctx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		if req.ParentSessionID == "" || s.shouldSkipSyncedACPSession(sessionID) {
			writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
			return
		}
		childSess, statusCode, errCode, errMsg := s.authorizeAndBuildChildSession(ctx, sessionID, req.ParentSessionID, req.Title, req.Role)
		if errCode != "" {
			writeError(w, statusCode, errCode, errMsg)
			return
		}
		if err := s.store.UpsertSession(ctx, *childSess); err != nil {
			writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
			return
		}
		s.markACPSessionCommitted(sessionID)
		s.acpMgr.RegisterSessionPool(sessionID, childSess.Pool)
		sess = childSess
		createdChild = true
	} else if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	} else if req.ParentSessionID != "" {
		s.recordChildParent(sessionID, req.ParentSessionID)
		if parent, perr := s.store.GetSession(ctx, req.ParentSessionID); perr == nil && parent != nil {
			if sess.Pool == "" && parent.Pool != "" {
				sess.Pool = parent.Pool
				s.acpMgr.RegisterSessionPool(sessionID, sess.Pool)
			}
			if parent.AutoApproveAll && !sess.AutoApproveAll {
				sess.AutoApproveAll = true
				_ = s.store.UpdateSessionAutoApproveAll(ctx, sessionID, true)
			}
		}
	}

	activateCwd := s.resolveSafeActivateCwd(ctx, sess, req.ParentSessionID)
	acpSessionID := effectiveACPSessionID(sess)

	existingEvents, _ := s.store.ListSessionEvents(ctx, sessionID, 0, 1)
	preferResume := len(existingEvents) > 0

	meta, err := s.acpMgr.ActivateSession(ctx, acpSessionID, activateCwd, sess.Pool, preferResume)
	if err != nil {
		if createdChild {
			cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 5*time.Second)
			_ = s.store.DeleteSession(cleanupCtx, sessionID)
			cleanupCancel()
			s.acpAliasMu.Lock()
			delete(s.committedACPIDs, sessionID)
			s.acpAliasMu.Unlock()
			s.activityMu.Lock()
			delete(s.activityTrackers, sessionID)
			s.activityMu.Unlock()
		}
		if isACPSessionNotFoundError(err) {
			writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
			return
		}
		s.writeACPError(w, err)
		return
	}

	// Re-apply persisted non-empty execution mode (or "auto" when auto_approve_all is enabled)
	// so activating/resuming a session never silently drifts back to "default".
	persistedMode := strings.TrimSpace(sess.Mode)
	desiredMode := persistedMode
	if sess.AutoApproveAll && desiredMode == "" {
		desiredMode = "auto"
	}
	if desiredMode != "" && !strings.EqualFold(meta.CurrentModeID, desiredMode) && modeSupportedByMeta(meta, desiredMode) {
		if updatedMeta, setErr := s.acpMgr.SetConfig(ctx, acpSessionID, "", "", desiredMode); setErr == nil && updatedMeta != nil {
			meta = updatedMeta
		}
	}
	modeToSave := meta.CurrentModeID
	if persistedMode != "" && (modeToSave == "" || (strings.EqualFold(modeToSave, "default") && !strings.EqualFold(persistedMode, "default") && !modeSupportedByMeta(meta, persistedMode))) {
		modeToSave = persistedMode
	}

	_ = s.store.UpdateSessionConfig(ctx, sessionID, meta.CurrentModel, meta.CurrentThinkingLevel, modeToSave)
	s.persistConfigTemplate(ctx, meta)
	if sess.Title == "" && req.Title != "" {
		_ = s.store.UpdateSessionTitle(ctx, sessionID, req.Title)
	}
	s.healSingleSessionStatus(ctx, sess)
	if !s.hasActiveTurn(sessionID) && sess.Status != store.StatusRunning && sess.Status != store.StatusWaitingPermission {
		s.reconcileIdleSessionActivity(ctx, sessionID, true)
	}
	s.backfillSessionActivity(ctx, sess, true)
	if refreshed, err := s.store.GetSession(ctx, sessionID); err == nil {
		sess = refreshed
		s.healSingleSessionStatus(ctx, sess)
	}

	cmds := s.acpMgr.CachedAvailableCommands(acpSessionID)
	if len(cmds) == 0 && acpSessionID != sessionID {
		cmds = s.acpMgr.CachedAvailableCommands(sessionID)
	}
	s.persistAvailableCommandsTemplate(ctx, sessionID, cmds)
	s.enrichSessionAttention(ctx, sess)
	if createdChild {
		s.emitEvent(sessionID, "session.created", map[string]any{"session": sess})
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"session":            sess,
		"session_id":         sessionID,
		"config_options":     meta.ConfigOptions,
		"modes":              meta.Modes,
		"current_mode_id":    meta.CurrentModeID,
		"auto_approve_all":   sess.AutoApproveAll,
		"available_commands": cmds,
	})
}

func (s *Server) resolveSafeActivateCwd(ctx context.Context, sess *store.Session, parentSessionID string) string {
	cwd := strings.TrimSpace(sess.Cwd)
	normalized := strings.ToLower(strings.ReplaceAll(cwd, `\`, "/"))
	isWorktreePath := strings.Contains(normalized, "/worktrees/") || strings.Contains(normalized, "/.worktrees/")
	needFallback := cwd == "" || (isWorktreePath && !dirExists(cwd)) || (parentSessionID != "" && !dirExists(cwd))
	if !needFallback {
		return cwd
	}
	if parentSessionID != "" {
		if parent, err := s.store.GetSession(ctx, parentSessionID); err == nil && parent != nil {
			if dirExists(parent.Cwd) {
				return parent.Cwd
			}
			if proj, ok := s.projectByID(parent.ProjectID); ok && dirExists(proj.Path) {
				return proj.Path
			}
		}
	}
	if proj, ok := s.projectByID(sess.ProjectID); ok && dirExists(proj.Path) {
		return proj.Path
	}
	s.cfgMu.RLock()
	def := s.cfg.DefaultWorkspaceDir()
	s.cfgMu.RUnlock()
	if def != "" {
		_ = os.MkdirAll(def, 0755)
		return def
	}
	return cwd
}

func dirExists(p string) bool {
	if strings.TrimSpace(p) == "" {
		return false
	}
	info, err := os.Stat(p)
	return err == nil && info.IsDir()
}

func modeSupportedByMeta(meta *acp.SessionMeta, mode string) bool {
	if meta == nil || strings.TrimSpace(mode) == "" {
		return false
	}
	if len(meta.Modes) == 0 {
		return true
	}
	for _, m := range meta.Modes {
		if strings.EqualFold(strings.TrimSpace(m.ID), mode) {
			return true
		}
	}
	return false
}

func (s *Server) authorizeAndBuildChildSession(
	ctx context.Context,
	childID, parentID, reqTitle, reqRole string,
) (*store.Session, int, string, string) {
	parent, err := s.store.GetSession(ctx, parentID)
	if errors.Is(err, store.ErrNotFound) {
		return nil, http.StatusNotFound, CodeNotFound, fmt.Sprintf("parent session %q not found", parentID)
	}
	if err != nil {
		return nil, http.StatusInternalServerError, CodeInternalError, err.Error()
	}

	act := s.backfillSessionActivity(ctx, parent, false)

	var (
		authorized   bool
		matchedTitle string
		matchedRole  string
	)

	// 1. Validate against parent's tracked Subagents[].ID.
	if act != nil {
		for _, sub := range act.Subagents {
			if strings.TrimSpace(sub.ID) == childID {
				authorized = true
				matchedTitle = firstNonEmptyString(sub.Role, sub.TypeName)
				matchedRole = strings.TrimSpace(sub.Role)
				break
			}
		}
	}

	// 2. Validate against parent's tracked Swarm.Members[].ConversationID.
	if !authorized && act != nil && act.Swarm != nil {
		for _, m := range act.Swarm.Members {
			if strings.TrimSpace(m.ConversationID) == childID {
				authorized = true
				matchedTitle = strings.TrimSpace(m.Name)
				matchedRole = strings.TrimSpace(m.Role)
				break
			}
		}
	}

	// 3. Fallback: if parent has AgentActivity and childID is present in ACP session/list
	// within the exact same workspace/project boundary (or parent's swarm worktree), validate it.
	if !authorized && agentviz.HasActivity(act) {
		listCtx, listCancel := context.WithTimeout(ctx, 10*time.Second)
		items, listErr := s.acpMgr.ListSessions(listCtx)
		listCancel()
		if listErr == nil {
			s.setCachedACPList(items)
			for _, it := range items {
				if strings.TrimSpace(it.SessionID) == childID && s.cwdMatchesParent(it.Cwd, parent) {
					authorized = true
					matchedTitle = strings.TrimSpace(it.Title)
					break
				}
			}
		}
	}

	if !authorized {
		return nil, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", childID)
	}

	title := firstNonEmptyString(reqTitle, matchedTitle, reqRole, matchedRole, "子代理")
	pool := parent.Pool
	if pool == "" {
		pool = store.PoolStandard
	}
	childCwd := parent.Cwd
	if !dirExists(childCwd) {
		if def := s.cfg.DefaultWorkspaceDir(); def != "" {
			_ = os.MkdirAll(def, 0755)
			childCwd = def
		}
	}
	s.recordChildParent(childID, parent.SessionID)
	now := time.Now().UTC()
	return &store.Session{
		SessionID:      childID,
		ProjectID:      parent.ProjectID,
		Cwd:            childCwd,
		Pool:           pool,
		Title:          title,
		Status:         store.StatusIdle,
		AutoApproveAll: parent.AutoApproveAll,
		CreatedAt:      now,
		UpdatedAt:      now,
	}, 0, "", ""
}

func (s *Server) cwdMatchesParent(itemCwd string, parent *store.Session) bool {
	if parent == nil {
		return false
	}
	itemCwd = config.NormalizeACPCwd(itemCwd)
	if itemCwd == "" {
		return false
	}
	if parent.SessionID != "" && strings.Contains(strings.ToLower(itemCwd), strings.ToLower(parent.SessionID)) {
		return true
	}
	if parent.ProjectID != "" {
		proj, ok := s.projectByPath(itemCwd)
		return ok && proj.ID == parent.ProjectID
	}
	if s.cfg.IsDefaultWorkspacePath(parent.Cwd) {
		return s.cfg.IsDefaultWorkspacePath(itemCwd)
	}
	return config.PathsEqual(itemCwd, parent.Cwd)
}

func isACPSessionNotFoundError(err error) bool {
	var rpcErr *acp.RPCError
	if errors.As(err, &rpcErr) {
		if rpcErr.Code == -32002 {
			return true
		}
		if strings.Contains(strings.ToLower(rpcErr.Message), "session not found") {
			return true
		}
	}
	return false
}

func firstNonEmptyString(values ...string) string {
	for _, v := range values {
		if trimmed := strings.TrimSpace(v); trimmed != "" {
			return trimmed
		}
	}
	return ""
}

func (s *Server) handleDeleteSession(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	release, ok := s.beginSessionOperation(w, sessionID, true)
	if !ok {
		return
	}
	defer release()
	ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
	defer cancel()

	sess, err := s.store.GetSession(ctx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	acpID := effectiveACPSessionID(sess)
	done := s.cancelActiveTurn(sessionID, true)
	s.permQueue.CancelSession(sessionID)
	if done != nil {
		_ = s.acpMgr.Cancel(ctx, acpID)
		select {
		case <-done:
		case <-ctx.Done():
			writeError(w, http.StatusRequestTimeout, CodeInternalError, "active turn did not stop")
			return
		}
	}
	if err := s.deleteSessionWithEvent(ctx, sessionID, acpID); err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}
	cpCtx, cpCancel := context.WithTimeout(context.Background(), fsgit.DefaultCheckpointHookTimeout)
	if err := fsgit.CleanupSessionCheckpointIndex(cpCtx, sess.Cwd, sessionID); err != nil && !errors.Is(err, fsgit.ErrNotGitRepo) {
		s.logger.Warn("checkpoint index cleanup failed", "session_id", sessionID, "err", err)
	}
	cpCancel()
	s.promptQueue.ClearSession(sessionID)
	s.activityMu.Lock()
	delete(s.activityTrackers, sessionID)
	s.activityMu.Unlock()
	s.childParentsMu.Lock()
	delete(s.childParents, sessionID)
	s.childParentsMu.Unlock()
	_ = s.acpMgr.CloseSession(ctx, acpID)
	_ = os.RemoveAll(filepath.Join(s.cfg.Storage.UploadDir, sanitizePathSegment(sessionID)))

	writeJSON(w, http.StatusOK, map[string]any{
		"deleted":    true,
		"session_id": sessionID,
	})
}

func (s *Server) deleteSessionWithEvent(ctx context.Context, sessionID, acpID string) error {
	s.acpDiscoveryMu.Lock()
	defer s.acpDiscoveryMu.Unlock()
	s.acpRewindMu.Lock()
	defer s.acpRewindMu.Unlock()
	s.eventMu.Lock()
	defer s.eventMu.Unlock()
	ev, err := s.store.DeleteSessionWithEvent(ctx, sessionID, acpID)
	if err != nil {
		return err
	}
	s.unbindACPSessionAliasesForLogical(sessionID)
	s.commandsMu.Lock()
	delete(s.lastEmittedCommands, sessionID)
	s.commandsMu.Unlock()
	s.markRetiredACPSession(acpID)
	s.hub.Broadcast(ev)
	return nil
}

func (s *Server) handleGetSessionEvents(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()

	if _, err := s.store.GetSession(ctx, sessionID); errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}

	var afterSeq int64
	if raw := r.URL.Query().Get("after_seq"); raw != "" {
		v, err := strconv.ParseInt(raw, 10, 64)
		if err != nil || v < 0 {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid after_seq")
			return
		}
		afterSeq = v
	}
	limit := 200
	if raw := r.URL.Query().Get("limit"); raw != "" {
		v, err := strconv.Atoi(raw)
		if err != nil || v <= 0 {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid limit")
			return
		}
		if v > 2000 {
			v = 2000
		}
		limit = v
	}

	events, err := s.store.ListSessionEvents(ctx, sessionID, afterSeq, limit)
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}
	latestSeq, _ := s.store.LatestSeq(ctx)

	writeJSON(w, http.StatusOK, map[string]any{
		"events":     events,
		"latest_seq": latestSeq,
	})
}

func (s *Server) handlePrompt(w http.ResponseWriter, r *http.Request) {
	if s.shuttingDown.Load() {
		writeError(w, http.StatusServiceUnavailable, CodeInternalError, "server is shutting down")
		return
	}
	if s.IsACPStarting() {
		writeAgyStartingError(w)
		return
	}
	sessionID := r.PathValue("id")
	var req struct {
		Text          string   `json:"text"`
		AttachmentIDs []string `json:"attachment_ids"`
		Mode          string   `json:"mode"` // auto (default) | steer | queue | interrupt
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	req.Text = strings.TrimSpace(req.Text)
	if req.Text == "" && len(req.AttachmentIDs) == 0 {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "prompt text or attachment_ids is required")
		return
	}

	mode := strings.ToLower(strings.TrimSpace(req.Mode))
	if mode == "" {
		mode = "auto"
	}
	switch mode {
	case "auto", "steer", "queue", "interrupt":
	default:
		writeError(w, http.StatusBadRequest, CodeBadRequest, fmt.Sprintf("invalid prompt mode %q (expected auto|steer|queue|interrupt)", req.Mode))
		return
	}
	release, ok := s.beginSessionOperation(w, sessionID, false)
	if !ok {
		return
	}
	defer release()

	dbCtx, dbCancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer dbCancel()

	sess, err := s.store.GetSession(dbCtx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	// Build ACP prompt content blocks from text + attachments.
	blocks, attSummaries, err := s.buildPromptBlocks(dbCtx, sessionID, req.Text, req.AttachmentIDs)
	if err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
		return
	}

	// If mode == "interrupt" and a turn is currently active, cancel it and wait briefly for wind-down.
	if mode == "interrupt" {
		if doneCh := s.cancelActiveTurn(sessionID, true); doneCh != nil {
			s.permQueue.CancelSession(sessionID)
			cancelCtx, cancelTimeout := context.WithTimeout(r.Context(), 5*time.Second)
			_ = s.acpMgr.Cancel(cancelCtx, effectiveACPSessionID(sess))
			cancelTimeout()
			select {
			case <-doneCh:
			case <-time.After(5 * time.Second):
			case <-r.Context().Done():
				writeError(w, http.StatusRequestTimeout, CodeInternalError, "cancelled while interrupting active turn")
				return
			}
		}
	}

	hasPendingPerm := len(s.permQueue.ListPendingBySession(sessionID)) > 0

	turnCtx, turnCancel := context.WithCancel(s.lifecycleContext())
	s.lockTurnsForStart()
	if s.shuttingDown.Load() {
		s.turnsMu.Unlock()
		turnCancel()
		writeError(w, http.StatusServiceUnavailable, CodeInternalError, "server is shutting down")
		return
	}
	existing := s.activeTurns[sessionID]
	switch {
	case existing == nil:
		// Session idle -> NEVER enqueue; always start a fresh turn immediately.
		st := &sessionTurnState{
			gen:              1,
			inFlight:         1,
			lastUserMessage:  req.Text,
			startedAt:        time.Now(),
			swarmWaitToolIDs: make(map[string]bool),
			openToolCalls:    make(map[string]bool),
			cancels:          map[uint64]context.CancelFunc{1: turnCancel},
			done:             make(chan struct{}),
		}
		s.activeTurns[sessionID] = st
		s.turnsMu.Unlock()

		turnID := "turn_" + randomHex(8)
		_ = s.store.UpdateSessionStatus(dbCtx, sessionID, store.StatusRunning)
		s.emitEvent(sessionID, "turn.started", map[string]any{
			"turn_id":      turnID,
			"user_message": req.Text,
			"attachments":  attSummaries,
		})
		go s.runTurn(turnCtx, turnCancel, *sess, turnID, blocks, 1, st)

		writeJSON(w, http.StatusAccepted, map[string]any{
			"turn_id":  turnID,
			"accepted": true,
			"queued":   false,
		})
		return

	case (mode == "auto" || mode == "steer") && !existing.finishing && !hasPendingPerm:
		// Native concurrent ACP mid-run steering (verified on agy acp v1.5.21, incl. while parked in swarm_wait).
		wasParked := existing.parkedWaitingSubagents
		existing.parkedWaitingSubagents = false
		existing.startedAt = time.Now()
		existing.timing = store.GenerationTiming{}
		existing.lastUserMessage = req.Text
		existing.gen++
		myGen := existing.gen
		existing.inFlight++
		existing.cancels[myGen] = turnCancel
		st := existing
		s.turnsMu.Unlock()

		turnID := "turn_" + randomHex(8)
		_ = s.store.UpdateSessionStatus(dbCtx, sessionID, store.StatusRunning)
		if wasParked {
			s.emitEvent(sessionID, "session.update", map[string]any{
				"kind":                     "session_status",
				"status":                   store.StatusRunning,
				"parked_waiting_subagents": false,
			})
		}
		s.emitEvent(sessionID, "turn.started", map[string]any{
			"turn_id":      turnID,
			"user_message": req.Text,
			"attachments":  attSummaries,
			"steered":      true,
		})
		go s.runTurn(turnCtx, turnCancel, *sess, turnID, blocks, myGen, st)

		writeJSON(w, http.StatusAccepted, map[string]any{
			"turn_id":  turnID,
			"accepted": true,
			"queued":   false,
			"steered":  true,
		})
		return

	default:
		// Enqueue atomically while still holding turnsMu so runTurn Step 3 cannot exit and strand entry!
		queueID := "q_" + randomHex(8)
		entry := &queuedPromptEntry{
			QueueID:       queueID,
			SessionID:     sessionID,
			Text:          req.Text,
			AttachmentIDs: req.AttachmentIDs,
			Attachments:   attSummaries,
			Blocks:        blocks,
			CreatedAt:     time.Now().UTC().Format(time.RFC3339Nano),
		}
		pos, fits := s.promptQueue.EnqueueWithBudget(entry, maxQueuedPromptBytes)
		s.turnsMu.Unlock()
		turnCancel()
		if !fits {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "queued prompts exceed per-session payload memory limit")
			return
		}

		s.emitEvent(sessionID, "turn.queued", map[string]any{
			"queue_id":    queueID,
			"text":        req.Text,
			"attachments": attSummaries,
			"position":    pos,
		})

		writeJSON(w, http.StatusAccepted, map[string]any{
			"turn_id":  "",
			"queue_id": queueID,
			"accepted": true,
			"queued":   true,
			"position": pos,
		})
		return
	}
}

func (s *Server) handleListSessionQueue(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()

	if _, err := s.store.GetSession(ctx, sessionID); errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"queued_prompts": s.promptQueue.List(sessionID),
	})
}

func (s *Server) handleCancelQueuedPrompt(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	queueID := r.PathValue("queue_id")
	release, ok := s.beginSessionOperation(w, sessionID, false)
	if !ok {
		return
	}
	defer release()
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()

	if _, err := s.store.GetSession(ctx, sessionID); errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}

	if _, ok := s.promptQueue.Cancel(sessionID, queueID); !ok {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("queued prompt %q not found", queueID))
		return
	}

	s.emitEvent(sessionID, "turn.queue_cancelled", map[string]any{
		"queue_id": queueID,
	})
	writeJSON(w, http.StatusOK, map[string]any{
		"cancelled":      true,
		"queue_id":       queueID,
		"queued_prompts": s.promptQueue.List(sessionID),
	})
}

func (s *Server) handleSendQueuedPromptNow(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	queueID := r.PathValue("queue_id")

	var req struct {
		Interrupt bool `json:"interrupt"`
	}
	if r.Body != nil {
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
			return
		}
	}

	release, ok := s.beginSessionOperation(w, sessionID, false)
	if !ok {
		return
	}
	defer release()
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()

	sess, err := s.store.GetSession(ctx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	entry, ok := s.promptQueue.Cancel(sessionID, queueID)
	if !ok {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("queued prompt %q not found", queueID))
		return
	}

	turnID, steered, err := s.startQueuedEntryNow(ctx, sess, entry, req.Interrupt)
	if err != nil {
		// Restore to the front of the queue so the user never loses their prompt or ordering.
		s.promptQueue.Prepend(entry)
		if errors.Is(err, errServerShuttingDown) {
			writeError(w, http.StatusServiceUnavailable, CodeInternalError, err.Error())
			return
		}
		writeError(w, http.StatusRequestTimeout, CodeInternalError, err.Error())
		return
	}

	writeJSON(w, http.StatusAccepted, map[string]any{
		"turn_id":        turnID,
		"queue_id":       entry.QueueID,
		"accepted":       true,
		"queued":         false,
		"steered":        steered,
		"queued_prompts": s.promptQueue.List(sessionID),
	})
}

func (s *Server) startQueuedEntryNow(ctx context.Context, sess *store.Session, entry *queuedPromptEntry, interruptActive bool) (turnID string, steered bool, err error) {
	sessionID := sess.SessionID

	if interruptActive || len(s.permQueue.ListPendingBySession(sessionID)) > 0 {
		if doneCh := s.cancelActiveTurn(sessionID, true); doneCh != nil {
			s.permQueue.CancelSession(sessionID)
			cancelCtx, cancelTimeout := context.WithTimeout(ctx, 5*time.Second)
			_ = s.acpMgr.Cancel(cancelCtx, effectiveACPSessionID(sess))
			cancelTimeout()
			select {
			case <-doneCh:
			case <-time.After(5 * time.Second):
			case <-ctx.Done():
				return "", false, ctx.Err()
			}
		}
	}

	for attempt := 0; attempt < 3; attempt++ {
		hasPendingPerm := len(s.permQueue.ListPendingBySession(sessionID)) > 0
		turnCtx, turnCancel := context.WithCancel(s.lifecycleContext())

		s.lockTurnsForStart()
		if s.shuttingDown.Load() {
			s.turnsMu.Unlock()
			turnCancel()
			return "", false, errServerShuttingDown
		}
		existing := s.activeTurns[sessionID]
		switch {
		case existing == nil:
			st := &sessionTurnState{
				gen:              1,
				inFlight:         1,
				lastUserMessage:  entry.Text,
				startedAt:        time.Now(),
				swarmWaitToolIDs: make(map[string]bool),
				openToolCalls:    make(map[string]bool),
				cancels:          map[uint64]context.CancelFunc{1: turnCancel},
				done:             make(chan struct{}),
			}
			s.activeTurns[sessionID] = st
			s.turnsMu.Unlock()

			turnID = "turn_" + randomHex(8)
			dbCtx, dbCancel := context.WithTimeout(context.Background(), 5*time.Second)
			_ = s.store.UpdateSessionStatus(dbCtx, sessionID, store.StatusRunning)
			dbCancel()

			s.emitEvent(sessionID, "turn.dequeued", map[string]any{
				"queue_id": entry.QueueID,
				"turn_id":  turnID,
			})
			s.emitEvent(sessionID, "turn.started", map[string]any{
				"turn_id":      turnID,
				"user_message": entry.Text,
				"attachments":  entry.Attachments,
				"queue_id":     entry.QueueID,
			})
			go s.runTurn(turnCtx, turnCancel, *sess, turnID, entry.Blocks, 1, st)
			return turnID, false, nil

		case !existing.finishing && !hasPendingPerm && !interruptActive:
			wasParked := existing.parkedWaitingSubagents
			existing.parkedWaitingSubagents = false
			existing.startedAt = time.Now()
			existing.timing = store.GenerationTiming{}
			existing.lastUserMessage = entry.Text
			existing.gen++
			myGen := existing.gen
			existing.inFlight++
			existing.cancels[myGen] = turnCancel
			st := existing
			s.turnsMu.Unlock()

			turnID = "turn_" + randomHex(8)
			dbCtx, dbCancel := context.WithTimeout(context.Background(), 5*time.Second)
			_ = s.store.UpdateSessionStatus(dbCtx, sessionID, store.StatusRunning)
			dbCancel()

			if wasParked {
				s.emitEvent(sessionID, "session.update", map[string]any{
					"kind":                     "session_status",
					"status":                   store.StatusRunning,
					"parked_waiting_subagents": false,
				})
			}
			s.emitEvent(sessionID, "turn.dequeued", map[string]any{
				"queue_id": entry.QueueID,
				"turn_id":  turnID,
			})
			s.emitEvent(sessionID, "turn.started", map[string]any{
				"turn_id":      turnID,
				"user_message": entry.Text,
				"attachments":  entry.Attachments,
				"queue_id":     entry.QueueID,
				"steered":      true,
			})
			go s.runTurn(turnCtx, turnCancel, *sess, turnID, entry.Blocks, myGen, st)
			return turnID, true, nil

		default:
			doneCh := existing.done
			existing.skipAutoDequeue = true
			s.turnsMu.Unlock()
			turnCancel()
			select {
			case <-doneCh:
			case <-time.After(3 * time.Second):
			case <-ctx.Done():
				return "", false, ctx.Err()
			}
		}
	}

	return "", false, errors.New("timed out waiting for previous turn to settle")
}

func (s *Server) handleGetSessionActivity(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()

	sess, err := s.store.GetSession(ctx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	if !s.hasActiveTurn(sessionID) && sess.Status != store.StatusRunning && sess.Status != store.StatusWaitingPermission {
		_ = s.reconcileIdleSessionActivity(ctx, sessionID, false)
	}
	act := s.backfillSessionActivity(ctx, sess, false)
	writeJSON(w, http.StatusOK, map[string]any{
		"activity":       act,
		"queued_prompts": s.promptQueue.List(sessionID),
	})
}

func (s *Server) maxPromptAttachmentBytes() int64 {
	s.cfgMu.RLock()
	var maxBytes int64
	if s.cfg != nil {
		maxBytes = s.cfg.MaxUploadBytes()
	}
	s.cfgMu.RUnlock()
	if maxBytes <= 0 {
		maxBytes = int64(config.DefaultMaxUploadMB) << 20
	}
	return maxBytes
}

func (s *Server) buildPromptBlocks(ctx context.Context, sessionID, text string, attIDs []string) ([]acp.PromptBlock, []map[string]any, error) {
	if len(attIDs) > maxPromptAttachments {
		return nil, nil, fmt.Errorf("too many attachments (%d exceeds limit of %d)", len(attIDs), maxPromptAttachments)
	}

	uniqueIDs := make([]string, 0, len(attIDs))
	seen := make(map[string]struct{}, len(attIDs))
	for _, rawID := range attIDs {
		aid := strings.TrimSpace(rawID)
		if aid == "" {
			continue
		}
		if _, dup := seen[aid]; dup {
			continue
		}
		seen[aid] = struct{}{}
		uniqueIDs = append(uniqueIDs, aid)
	}

	maxTotalBytes := s.maxPromptAttachmentBytes()
	var totalReadBytes int64

	blocks := make([]acp.PromptBlock, 0, 1+len(uniqueIDs))
	summaries := make([]map[string]any, 0, len(uniqueIDs))
	var pathHints []string
	var extraBlocks []acp.PromptBlock

	for _, aid := range uniqueIDs {
		att, err := s.store.GetAttachment(ctx, aid)
		if err != nil {
			return nil, nil, fmt.Errorf("attachment %q not found", aid)
		}
		if att.SessionID != sessionID {
			return nil, nil, fmt.Errorf("attachment %q does not belong to session %q", aid, sessionID)
		}
		realPath, _, errCode, errMsg := s.resolveSafeAttachmentPath(att.DiskPath)
		if errCode != "" {
			return nil, nil, fmt.Errorf("attachment %q: %s", aid, errMsg)
		}

		f, err := os.Open(realPath)
		if err != nil {
			return nil, nil, fmt.Errorf("open attachment %q: %w", aid, err)
		}
		info, statErr := f.Stat()
		if statErr != nil || !info.Mode().IsRegular() {
			_ = f.Close()
			return nil, nil, fmt.Errorf("attachment %q is not a regular file", aid)
		}

		summaries = append(summaries, map[string]any{
			"attachment_id": att.AttachmentID,
			"kind":          att.Kind,
			"filename":      att.Filename,
			"mime_type":     att.MimeType,
			"size":          att.SizeBytes,
		})

		if att.Kind == "image" {
			remaining := maxTotalBytes - totalReadBytes
			if remaining <= 0 {
				_ = f.Close()
				return nil, nil, fmt.Errorf("prompt attachments exceed %d-byte cumulative budget", maxTotalBytes)
			}
			data, readErr := io.ReadAll(io.LimitReader(f, remaining+1))
			_ = f.Close()
			if readErr != nil {
				return nil, nil, fmt.Errorf("read image attachment %q: %w", aid, readErr)
			}
			if int64(len(data)) > remaining {
				return nil, nil, fmt.Errorf("prompt attachments exceed %d-byte cumulative budget", maxTotalBytes)
			}
			totalReadBytes += int64(len(data))
			extraBlocks = append(extraBlocks, acp.PromptBlock{
				Type:     "image",
				Data:     base64.StdEncoding.EncodeToString(data),
				MimeType: att.MimeType,
			})
			continue
		}

		// Non-image file: stays isolated in upload_dir (outside project git dir).
		pathHints = append(pathHints, fmt.Sprintf("[Attached file %q (%s, %d bytes) located at: %s]", att.Filename, att.MimeType, info.Size(), realPath))

		// Small UTF-8 text files are also sent via ACP `embeddedContext` (`resource`), bounded by
		// both the inline threshold and the remaining cumulative prompt attachment byte budget.
		remaining := maxTotalBytes - totalReadBytes
		embedLimit := int64(maxEmbeddedTextBytes)
		if remaining < embedLimit {
			embedLimit = remaining
		}
		if embedLimit > 0 && info.Size() <= embedLimit {
			data, readErr := io.ReadAll(io.LimitReader(f, embedLimit+1))
			if readErr == nil && int64(len(data)) <= embedLimit && utf8.Valid(data) && !containsNullByte(data) {
				totalReadBytes += int64(len(data))
				extraBlocks = append(extraBlocks, acp.PromptBlock{
					Type: "resource",
					Resource: &acp.EmbeddedResource{
						URI:      "file://" + realPath,
						MimeType: att.MimeType,
						Text:     string(data),
					},
				})
			}
		}
		_ = f.Close()
	}

	fullText := text
	if len(pathHints) > 0 {
		hintBlock := strings.Join(pathHints, "\n")
		if fullText != "" {
			fullText = fullText + "\n\n" + hintBlock
		} else {
			fullText = hintBlock
		}
	}
	if fullText != "" {
		blocks = append(blocks, acp.PromptBlock{Type: "text", Text: fullText})
	}
	blocks = append(blocks, extraBlocks...)
	return blocks, summaries, nil
}

func (s *Server) runTurn(turnCtx context.Context, turnCancel context.CancelFunc, sess store.Session, turnID string, blocks []acp.PromptBlock, myGen uint64, st *sessionTurnState) {
	defer turnCancel()

	// Refresh latest session binding (acp_session_id, context_seed) from SQLite so queued or
	// post-rewind/fork turns always route to the current official backing ACP session.
	{
		freshCtx, freshCancel := context.WithTimeout(context.Background(), 5*time.Second)
		if fresh, ferr := s.store.GetSession(freshCtx, sess.SessionID); ferr == nil && fresh != nil {
			sess = *fresh
		}
		freshCancel()
	}

	acpID := effectiveACPSessionID(&sess)
	safeCwd := sess.Cwd
	if !dirExists(safeCwd) {
		s.cfgMu.RLock()
		def := s.cfg.DefaultWorkspaceDir()
		s.cfgMu.RUnlock()
		if def != "" {
			if ensured, err := config.EnsureSafeWorkspaceDir(def); err == nil {
				safeCwd = ensured
			}
		}
	}

	seed := strings.TrimSpace(sess.ContextSeed)
	effectiveBlocks := blocks
	if seed != "" {
		effectiveBlocks = prependContextSeed(blocks, seed)
	}

	if myGen == 1 && turnID != "" {
		cpCtx, cpCancel := context.WithTimeout(context.Background(), fsgit.DefaultCheckpointHookTimeout)
		info, _, cpErr := fsgit.CaptureCheckpoint(cpCtx, sess.Cwd, sess.SessionID, turnID+"_pre", "", "pre")
		cpCancel()
		if cpErr != nil && !errors.Is(cpErr, fsgit.ErrNotGitRepo) {
			s.logger.Warn("pre-turn checkpoint failed", "session_id", sess.SessionID, "turn_id", turnID, "err", cpErr)
		}
		if cpErr == nil && info != nil {
			s.turnsMu.Lock()
			st.baseCheckpointRef = info.Ref
			s.turnsMu.Unlock()
		}
	}
	res, err := s.acpMgr.PromptSession(turnCtx, acpID, safeCwd, sess.Pool, effectiveBlocks)

	// Step 1: Decrement inFlight under turnsMu. If another steered prompt is still running,
	// return immediately so we never emit premature turn.completed or mark session idle.
	s.turnsMu.Lock()
	delete(st.cancels, myGen)
	st.inFlight--
	turnFirstChunkAt := st.timing.FirstChunkAt()
	hasFirstChunk := !turnFirstChunkAt.IsZero()
	if st.inFlight > 0 {
		s.turnsMu.Unlock()
		if seed != "" && (err == nil || hasFirstChunk) {
			clearCtx, clearCancel := context.WithTimeout(context.Background(), 5*time.Second)
			_ = s.store.ClearSessionContextSeed(clearCtx, sess.SessionID)
			clearCancel()
		}
		return
	}
	st.finishing = true
	turnStartedAt := st.startedAt
	generationMs := st.timing.GenerationMillis()
	baseCheckpointRef := st.baseCheckpointRef
	s.turnsMu.Unlock()

	if seed != "" && (err == nil || hasFirstChunk) {
		clearCtx, clearCancel := context.WithTimeout(context.Background(), 5*time.Second)
		_ = s.store.ClearSessionContextSeed(clearCtx, sess.SessionID)
		clearCancel()
	}

	// Step 2: Emit turn completion/failure and update DB status outside turnsMu.
	if err != nil {
		s.finishTurnFailed(sess.SessionID, turnID, err)
	} else {
		s.permQueue.CancelSession(sess.SessionID)

		finishedAt := time.Now()
		var durationMs int64
		if !turnStartedAt.IsZero() && !finishedAt.Before(turnStartedAt) {
			durationMs = finishedAt.Sub(turnStartedAt).Milliseconds()
			if durationMs == 0 && finishedAt.Sub(turnStartedAt) > 0 {
				durationMs = 1
			}
		}
		var ttftMs int64
		if !turnStartedAt.IsZero() && !turnFirstChunkAt.IsZero() && !turnFirstChunkAt.Before(turnStartedAt) {
			ttftMs = turnFirstChunkAt.Sub(turnStartedAt).Milliseconds()
		}

		changedCount := 0
		gitCtx, gitCancel := context.WithTimeout(context.Background(), 3*time.Second)
		if gs, gErr := fsgit.GitStatus(gitCtx, sess.Cwd); gErr == nil && gs != nil {
			changedCount = gs.DirtyCount
		}
		gitCancel()

		dbCtx, dbCancel := context.WithTimeout(context.Background(), 5*time.Second)
		_ = s.store.UpdateSessionStatus(dbCtx, sess.SessionID, store.StatusIdle)
		s.reconcileIdleSessionActivity(dbCtx, sess.SessionID, true)
		var (
			mergedUsage *store.ContextUsage
			resUsage    *acp.PromptUsage
		)
		if res != nil && res.Usage != nil {
			resUsage = res.Usage
			patch := store.ContextUsage{
				InputTokens:       res.Usage.InputTokens,
				OutputTokens:      res.Usage.OutputTokens,
				CachedReadTokens:  res.Usage.CachedReadTokens,
				CachedWriteTokens: res.Usage.CachedWriteTokens,
				ThoughtTokens:     res.Usage.ThoughtTokens,
				TotalTokens:       res.Usage.TotalTokens,
			}
			if u, uerr := s.store.UpdateSessionContextUsage(dbCtx, sess.SessionID, patch); uerr == nil && u != nil {
				mergedUsage = u
			} else {
				if patch.UsedTokens == 0 && patch.TotalTokens > 0 {
					patch.UsedTokens = patch.TotalTokens
				}
				patch.UpdatedAt = time.Now().UTC().Format(time.RFC3339)
				mergedUsage = &patch
			}
		}
		turnMetrics := store.ComputeTurnMetricsWithGeneration(resUsage, durationMs, ttftMs, generationMs)
		dbCancel()

		stopReason := "end_turn"
		if res != nil && res.StopReason != "" {
			stopReason = res.StopReason
		}
		completedPayload := map[string]any{
			"turn_id":             turnID,
			"stop_reason":         stopReason,
			"changed_files_count": changedCount,
			"turn_metrics":        turnMetrics,
		}
		if mergedUsage != nil {
			completedPayload["usage"] = mergedUsage
		}
		if turnID != "" {
			cpCtx, cpCancel := context.WithTimeout(context.Background(), fsgit.DefaultCheckpointHookTimeout)
			info, created, cpErr := fsgit.CaptureCheckpoint(cpCtx, sess.Cwd, sess.SessionID, turnID, baseCheckpointRef, "post")
			cpCancel()
			if cpErr != nil && !errors.Is(cpErr, fsgit.ErrNotGitRepo) {
				s.logger.Warn("post-turn checkpoint failed", "session_id", sess.SessionID, "turn_id", turnID, "err", cpErr)
			}
			if cpErr == nil && info != nil && (created || info.FilesChanged > 0) {
				s.emitEvent(sess.SessionID, "turn.checkpoint", info)
				completedPayload["checkpoint"] = info
			}
		}
		s.publishCompletedTurn(sess.SessionID, turnMetrics, completedPayload)
	}

	// Step 3: Atomically hand off to the next queued interjection (if any) or clear activeTurns.
	s.turnsMu.Lock()
	skipAuto := st.skipAutoDequeue || s.shuttingDown.Load()
	var nextEntry *queuedPromptEntry
	if !skipAuto {
		nextEntry, _ = s.promptQueue.Dequeue(sess.SessionID)
	}
	if nextEntry != nil {
		nextCtx, nextCancel := context.WithCancel(s.lifecycleContext())
		nextSt := &sessionTurnState{
			gen:              1,
			inFlight:         1,
			lastUserMessage:  nextEntry.Text,
			startedAt:        time.Now(),
			swarmWaitToolIDs: make(map[string]bool),
			openToolCalls:    make(map[string]bool),
			cancels:          map[uint64]context.CancelFunc{1: nextCancel},
			done:             make(chan struct{}),
		}
		s.activeTurns[sess.SessionID] = nextSt
		close(st.done)
		s.turnsMu.Unlock()

		nextTurnID := "turn_" + randomHex(8)
		dbCtx, dbCancel := context.WithTimeout(context.Background(), 5*time.Second)
		_ = s.store.UpdateSessionStatus(dbCtx, sess.SessionID, store.StatusRunning)
		dbCancel()

		s.emitEvent(sess.SessionID, "turn.dequeued", map[string]any{
			"queue_id": nextEntry.QueueID,
			"turn_id":  nextTurnID,
		})
		s.emitEvent(sess.SessionID, "turn.started", map[string]any{
			"turn_id":      nextTurnID,
			"user_message": nextEntry.Text,
			"attachments":  nextEntry.Attachments,
			"queue_id":     nextEntry.QueueID,
		})
		go s.runTurn(nextCtx, nextCancel, sess, nextTurnID, nextEntry.Blocks, 1, nextSt)
		return
	}

	if s.activeTurns[sess.SessionID] == st {
		delete(s.activeTurns, sess.SessionID)
	}
	allIdle := len(s.activeTurns) == 0
	close(st.done)
	s.turnsMu.Unlock()

	// If a system/manual proxy reload was deferred while turns were running, apply it now that all turns finished.
	if allIdle && !s.shuttingDown.Load() && s.isProxyReloadPending() {
		go s.applyProxyReload(false)
	}
}

func (s *Server) publishCompletedTurn(sessionID string, metrics store.TurnMetrics, payload map[string]any) {
	s.eventMu.Lock()
	defer s.eventMu.Unlock()
	if s.shuttingDown.Load() {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ev, err := s.store.CompleteTurnWithEvent(ctx, sessionID, metrics, payload)
	if err != nil {
		s.logger.Error("persist completed turn failed", "session_id", sessionID, "err", err)
		return
	}
	s.hub.Broadcast(ev)
}

func (s *Server) finishTurnFailed(sessionID, turnID string, err error) {
	s.permQueue.CancelSession(sessionID)

	errCode := CodeInternalError
	status := store.StatusError
	switch {
	case errors.Is(err, context.Canceled):
		errCode = "CANCELLED"
		status = store.StatusIdle
	case acp.IsAuthRequiredError(err):
		errCode = CodeAgyAuthRequired
		status = store.StatusIdle
	}

	dbCtx, dbCancel := context.WithTimeout(context.Background(), 5*time.Second)
	_ = s.store.UpdateSessionStatus(dbCtx, sessionID, status)
	s.reconcileIdleSessionActivity(dbCtx, sessionID, true)
	dbCancel()

	s.emitEvent(sessionID, "turn.failed", map[string]any{
		"turn_id":    turnID,
		"error_code": errCode,
		"message":    err.Error(),
	})
}

func (s *Server) handleCancelSession(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	var req struct {
		ClearQueue     bool  `json:"clear_queue"`
		DispatchQueued *bool `json:"dispatch_queued"`
	}
	if r.Body != nil {
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
			return
		}
	}

	release, ok := s.beginSessionOperation(w, sessionID, false)
	if !ok {
		return
	}
	defer release()
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()

	sess, err := s.store.GetSession(ctx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	// Capture last user message so UI can offer "取消并撤回输入" (cancel-to-draft).
	s.turnsMu.Lock()
	lastUserMsg := ""
	if st, ok := s.activeTurns[sessionID]; ok && st != nil {
		lastUserMsg = strings.TrimSpace(st.lastUserMessage)
	}
	s.turnsMu.Unlock()
	if lastUserMsg == "" {
		if storedMsg, merr := s.store.LastUserMessage(ctx, sessionID); merr == nil {
			lastUserMsg = strings.TrimSpace(storedMsg)
		}
	}

	dispatchQueued := !req.ClearQueue && (req.DispatchQueued == nil || *req.DispatchQueued)
	if req.ClearQueue {
		for _, cleared := range s.promptQueue.ClearSession(sessionID) {
			s.emitEvent(sessionID, "turn.queue_cancelled", map[string]any{
				"queue_id": cleared.QueueID,
			})
		}
	}

	hadQueuedBeforeCancel := dispatchQueued && s.promptQueue.Len(sessionID) > 0
	s.permQueue.CancelSession(sessionID)
	doneCh := s.cancelActiveTurn(sessionID, !dispatchQueued)
	_ = s.acpMgr.Cancel(ctx, effectiveACPSessionID(sess))

	dispatchedQueued := false
	var dispatchErrMsg string
	if doneCh != nil {
		if hadQueuedBeforeCancel {
			dispatchedQueued = true
			// Give the cancelled runTurn a brief moment to complete Step 3 handoff to the head of queue.
			select {
			case <-doneCh:
			case <-time.After(750 * time.Millisecond):
			case <-ctx.Done():
			}
		} else {
			select {
			case <-doneCh:
			case <-time.After(250 * time.Millisecond):
			case <-ctx.Done():
			}
			if !s.hasActiveTurn(sessionID) {
				_ = s.store.UpdateSessionStatus(ctx, sessionID, store.StatusIdle)
				s.reconcileIdleSessionActivity(ctx, sessionID, true)
			}
		}
	} else {
		// Session already idle: if a queued prompt was waiting, dispatch head immediately when allowed!
		if dispatchQueued {
			if nextEntry, ok := s.promptQueue.Dequeue(sessionID); ok && nextEntry != nil {
				if _, _, serr := s.startQueuedEntryNow(ctx, sess, nextEntry, false); serr == nil {
					dispatchedQueued = true
				} else {
					s.promptQueue.Prepend(nextEntry)
					dispatchErrMsg = serr.Error()
					s.logger.Warn("failed to dispatch queued prompt on idle cancel; restored to queue", "session_id", sessionID, "queue_id", nextEntry.QueueID, "err", serr)
				}
			}
		}
		if !dispatchedQueued {
			_ = s.store.UpdateSessionStatus(ctx, sessionID, store.StatusIdle)
			s.reconcileIdleSessionActivity(ctx, sessionID, true)
		}
	}

	resp := map[string]any{
		"cancelled":         true,
		"session_id":        sessionID,
		"last_user_message": lastUserMsg,
		"dispatched_queued": dispatchedQueued,
		"queued_prompts":    s.promptQueue.List(sessionID),
	}
	if dispatchErrMsg != "" {
		resp["dispatch_error"] = dispatchErrMsg
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) cancelActiveTurn(sessionID string, skipAutoDequeue bool) <-chan struct{} {
	s.turnsMu.Lock()
	st, ok := s.activeTurns[sessionID]
	if !ok || st == nil {
		s.turnsMu.Unlock()
		return nil
	}
	if skipAutoDequeue {
		st.skipAutoDequeue = true
	}
	cancels := make([]context.CancelFunc, 0, len(st.cancels))
	for _, cancel := range st.cancels {
		cancels = append(cancels, cancel)
	}
	doneCh := st.done
	s.turnsMu.Unlock()

	for _, cancel := range cancels {
		cancel()
	}
	return doneCh
}

func (s *Server) handlePatchSessionConfig(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	var req struct {
		Model          string `json:"model"`
		ThinkingLevel  string `json:"thinking_level"`
		Mode           string `json:"mode"`
		AutoApproveAll *bool  `json:"auto_approve_all"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}

	release, ok := s.beginSessionOperation(w, sessionID, false)
	if !ok {
		return
	}
	defer release()
	ctx, cancel := context.WithTimeout(r.Context(), 25*time.Second)
	defer cancel()

	sess, err := s.store.GetSession(ctx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	modelReq := strings.TrimSpace(req.Model)
	thinkingReq := strings.TrimSpace(req.ThinkingLevel)
	modeReq := strings.TrimSpace(req.Mode)
	modeLow := strings.ToLower(modeReq)

	isBypassMode := modeLow == "bypass" || modeLow == "allow-all" || modeLow == "allow_all" || modeLow == "auto_approve_all"

	targetAutoApprove := sess.AutoApproveAll
	autoApproveExplicit := false
	acpMode := modeReq

	acpSessionID := effectiveACPSessionID(sess)

	switch {
	case isBypassMode:
		targetAutoApprove = true
		autoApproveExplicit = true
		// Forward official ACP "auto" mode if supported by the session.
		cached := s.acpMgr.CachedSessionMeta(acpSessionID)
		if cached == nil || modeSupportedByMeta(cached, "auto") {
			acpMode = "auto"
		} else {
			acpMode = ""
		}
	case req.AutoApproveAll != nil:
		targetAutoApprove = *req.AutoApproveAll
		autoApproveExplicit = true
	case modeReq != "":
		// Explicitly switching execution mode (default/plan/accept-edits/auto) disables bypass unless auto_approve_all=true.
		targetAutoApprove = false
		autoApproveExplicit = true
	}

	// Persist auto_approve_all and flush any pending permissions BEFORE calling upstream
	// ACP SetConfig so a worker blocked on session/request_permission can never deadlock
	// waiting for its permission decision while handling session/set_mode.
	if autoApproveExplicit {
		if err := s.store.UpdateSessionAutoApproveAll(ctx, sessionID, targetAutoApprove); err != nil {
			writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
			return
		}
	}
	if targetAutoApprove {
		s.flushPendingAutoApprovals(sessionID, "auto_approve_all")
	}

	var meta *acp.SessionMeta
	if modelReq != "" || thinkingReq != "" || acpMode != "" {
		meta, err = s.acpMgr.SetSessionConfig(ctx, acpSessionID, s.resolveSafeActivateCwd(ctx, sess, ""), sess.Pool, modelReq, thinkingReq, acpMode)
		if err != nil {
			// If caller was only enabling bypass mode and upstream rejected optional "auto" mode switch,
			// fall back cleanly to cached metadata so auto_approve_all still takes effect immediately.
			if isBypassMode && modelReq == "" && thinkingReq == "" {
				s.logger.Warn("acp optional auto mode switch during bypass failed; continuing with bridge auto_approve_all", "session_id", sessionID, "err", err)
				meta = s.acpMgr.CachedSessionMeta(acpSessionID)
			} else {
				s.writeACPError(w, err)
				return
			}
		}
	} else {
		meta = s.acpMgr.CachedSessionMeta(acpSessionID)
	}
	if meta == nil {
		meta = &acp.SessionMeta{
			SessionID:            sessionID,
			ConfigOptions:        []acp.ConfigOption{},
			Modes:                []acp.ModeOption{},
			CurrentModel:         sess.Model,
			CurrentThinkingLevel: sess.ThinkingLevel,
			CurrentModeID:        sess.Mode,
		}
	}

	_ = s.store.UpdateSessionConfig(ctx, sessionID, meta.CurrentModel, meta.CurrentThinkingLevel, meta.CurrentModeID)
	s.persistConfigTemplate(ctx, meta)

	// Persist recently used model and/or thinking intensity for future new sessions.
	var recentModelToSave, recentThinkingToSave string
	if modelReq != "" {
		recentModelToSave = firstNonEmptyString(meta.CurrentModel, modelReq)
	}
	if thinkingReq != "" {
		recentThinkingToSave = firstNonEmptyString(meta.CurrentThinkingLevel, thinkingReq)
	}
	if recentModelToSave != "" || recentThinkingToSave != "" {
		if err := s.store.SaveRecentModelConfig(ctx, recentModelToSave, recentThinkingToSave); err != nil {
			s.logger.Warn("persist recent model config failed", "session_id", sessionID, "err", err)
		}
	}

	if refreshed, err := s.store.GetSession(ctx, sessionID); err == nil {
		sess = refreshed
	}

	cmds := s.acpMgr.CachedAvailableCommands(acpSessionID)
	if len(cmds) == 0 && acpSessionID != sessionID {
		cmds = s.acpMgr.CachedAvailableCommands(sessionID)
	}
	s.persistAvailableCommandsTemplate(ctx, sessionID, cmds)
	writeJSON(w, http.StatusOK, map[string]any{
		"session":            sess,
		"session_id":         sessionID,
		"config_options":     meta.ConfigOptions,
		"modes":              meta.Modes,
		"current_mode_id":    meta.CurrentModeID,
		"auto_approve_all":   sess.AutoApproveAll,
		"available_commands": cmds,
	})
}

func (s *Server) handleUploadAttachment(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	checkCtx, checkCancel := context.WithTimeout(r.Context(), 10*time.Second)
	_, err := s.store.GetSession(checkCtx, sessionID)
	checkCancel()
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	s.cfgMu.RLock()
	maxBytes := s.cfg.MaxUploadBytes()
	maxUploadMB := s.cfg.Storage.MaxUploadMB
	uploadDir := s.cfg.Storage.UploadDir
	s.cfgMu.RUnlock()
	r.Body = http.MaxBytesReader(w, r.Body, maxBytes+2*1024*1024)
	if err := r.ParseMultipartForm(8 << 20); err != nil {
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			writeError(w, http.StatusRequestEntityTooLarge, CodeFileTooLarge, fmt.Sprintf("attachment exceeds %dMB limit", maxUploadMB))
			return
		}
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid multipart/form-data upload: "+err.Error())
		return
	}
	defer func() {
		if r.MultipartForm != nil {
			_ = r.MultipartForm.RemoveAll()
		}
	}()

	file, header, err := r.FormFile("file")
	if err != nil {
		// Fallback to the first uploaded file part under any field name.
		var found bool
		for _, fhs := range r.MultipartForm.File {
			if len(fhs) > 0 {
				header = fhs[0]
				file, err = header.Open()
				found = true
				break
			}
		}
		if !found || err != nil {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "missing multipart file field")
			return
		}
	}
	defer file.Close()

	attID := "att_" + randomHex(8)
	safeName := sanitizeFilename(header.Filename)
	sessUploadDir := filepath.Join(uploadDir, sanitizePathSegment(sessionID))
	if err := os.MkdirAll(sessUploadDir, 0700); err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, "prepare upload directory failed")
		return
	}
	diskPath := filepath.Join(sessUploadDir, attID+"-"+safeName)

	dst, err := os.OpenFile(diskPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0600)
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, "create upload file failed")
		return
	}

	// Copy with strict maxBytes+1 check and sniff first 512 bytes for MIME type.
	limited := io.LimitReader(file, maxBytes+1)
	headBuf := make([]byte, 512)
	nHead, headErr := io.ReadFull(limited, headBuf)
	if headErr != nil && !errors.Is(headErr, io.EOF) && !errors.Is(headErr, io.ErrUnexpectedEOF) {
		_ = dst.Close()
		_ = os.Remove(diskPath)
		writeError(w, http.StatusBadRequest, CodeBadRequest, "failed to read uploaded file")
		return
	}
	headBuf = headBuf[:nHead]

	var total int64
	if nHead > 0 {
		nw, werr := dst.Write(headBuf)
		total += int64(nw)
		if werr != nil {
			_ = dst.Close()
			_ = os.Remove(diskPath)
			writeError(w, http.StatusInternalServerError, CodeInternalError, "write upload file failed")
			return
		}
	}
	ncopy, cerr := io.Copy(dst, limited)
	total += ncopy
	closeErr := dst.Close()
	if cerr != nil || closeErr != nil {
		_ = os.Remove(diskPath)
		writeError(w, http.StatusInternalServerError, CodeInternalError, "save upload file failed")
		return
	}
	if total > maxBytes {
		_ = os.Remove(diskPath)
		writeError(w, http.StatusRequestEntityTooLarge, CodeFileTooLarge, fmt.Sprintf("attachment exceeds %dMB limit", maxUploadMB))
		return
	}

	declaredMIME := strings.TrimSpace(header.Header.Get("Content-Type"))
	if semi := strings.Index(declaredMIME, ";"); semi > 0 {
		declaredMIME = strings.TrimSpace(declaredMIME[:semi])
	}
	sniffedMIME := "application/octet-stream"
	if len(headBuf) > 0 {
		sniffedMIME = http.DetectContentType(headBuf)
		if semi := strings.Index(sniffedMIME, ";"); semi > 0 {
			sniffedMIME = strings.TrimSpace(sniffedMIME[:semi])
		}
	}

	isSupportedRasterImage := func(m string) bool {
		switch strings.ToLower(m) {
		case "image/png", "image/jpeg", "image/webp", "image/gif":
			return true
		default:
			return false
		}
	}

	var mimeType string
	kind := "file"
	switch {
	case isSupportedRasterImage(sniffedMIME):
		// Classify as image strictly from sniffed content bytes, never solely from client headers.
		mimeType = strings.ToLower(sniffedMIME)
		kind = "image"
	case declaredMIME == "" || strings.EqualFold(declaredMIME, "application/octet-stream") || isSupportedRasterImage(declaredMIME):
		// Reject/downgrade spoofed raster image Content-Type headers when content bytes are non-image.
		mimeType = sniffedMIME
	default:
		mimeType = declaredMIME
	}

	att := store.Attachment{
		AttachmentID: attID,
		SessionID:    sessionID,
		Kind:         kind,
		Filename:     safeName,
		MimeType:     mimeType,
		SizeBytes:    total,
		DiskPath:     diskPath,
		CreatedAt:    time.Now().UTC(),
	}
	saveCtx, saveCancel := context.WithTimeout(r.Context(), 10*time.Second)
	err = s.store.SaveAttachmentIfSessionExists(saveCtx, att)
	saveCancel()
	if err != nil {
		_ = os.Remove(diskPath)
		if errors.Is(err, store.ErrNotFound) {
			writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
			return
		}
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	writeJSON(w, http.StatusCreated, map[string]any{
		"attachment_id": att.AttachmentID,
		"kind":          att.Kind,
		"filename":      att.Filename,
		"mime_type":     att.MimeType,
		"size":          att.SizeBytes,
	})
}

func (s *Server) handleDownloadAttachment(w http.ResponseWriter, r *http.Request) {
	sessionID := r.PathValue("id")
	attID := r.PathValue("att_id")

	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()

	att, err := s.store.GetAttachment(ctx, attID)
	if errors.Is(err, store.ErrNotFound) || att == nil || att.SessionID != sessionID {
		// Return 404 on missing or mismatched session_id to prevent cross-session IDOR.
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("attachment %q not found", attID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	realPath, statusCode, errCode, errMsg := s.resolveSafeAttachmentPath(att.DiskPath)
	if errCode != "" {
		writeError(w, statusCode, errCode, errMsg)
		return
	}

	f, err := os.Open(realPath)
	if err != nil {
		if os.IsNotExist(err) {
			writeError(w, http.StatusNotFound, CodeNotFound, "attachment file is no longer available on disk")
			return
		}
		writeError(w, http.StatusInternalServerError, CodeInternalError, "open attachment failed")
		return
	}
	defer f.Close()

	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() {
		writeError(w, http.StatusNotFound, CodeNotFound, "attachment is not a regular file")
		return
	}

	safeName := sanitizeFilename(att.Filename)
	safeMIME := safeAttachmentContentType(att.MimeType)

	w.Header().Set("Content-Type", safeMIME)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "sandbox")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`inline; filename="%s"`, safeName))
	w.Header().Set("Cache-Control", "private, max-age=3600")

	http.ServeContent(w, r, safeName, info.ModTime(), f)
}

func (s *Server) resolveSafeAttachmentPath(diskPath string) (realPath string, status int, code string, msg string) {
	if strings.TrimSpace(diskPath) == "" || !filepath.IsAbs(diskPath) {
		return "", http.StatusForbidden, CodePathOutOfBounds, "attachment path is outside upload directory"
	}

	s.cfgMu.RLock()
	cleanUploadDir := filepath.Clean(s.cfg.Storage.UploadDir)
	s.cfgMu.RUnlock()
	realUploadDir := cleanUploadDir
	if resolved, err := filepath.EvalSymlinks(cleanUploadDir); err == nil {
		realUploadDir = filepath.Clean(resolved)
	}

	cleanDisk := filepath.Clean(diskPath)

	// Walk segments under uploadDir using fsgit.SafeResolvePath when inside uploadDir so
	// symlinks AND Windows NTFS directory junctions pointing outside uploadDir are always rejected.
	if isStrictlyWithinDir(cleanUploadDir, cleanDisk) || isStrictlyWithinDir(realUploadDir, cleanDisk) {
		rel, relErr := filepath.Rel(cleanUploadDir, cleanDisk)
		if relErr != nil || strings.HasPrefix(rel, "..") {
			rel, relErr = filepath.Rel(realUploadDir, cleanDisk)
		}
		if relErr == nil && !strings.HasPrefix(rel, "..") {
			resolvedSafe, serr := fsgit.SafeResolvePath(realUploadDir, rel)
			if serr != nil {
				if errors.Is(serr, fsgit.ErrPathOutOfBounds) {
					return "", http.StatusForbidden, CodePathOutOfBounds, "attachment path escapes upload directory"
				}
				return "", http.StatusForbidden, CodePathOutOfBounds, "attachment path resolution failed"
			}
			if _, statErr := os.Stat(resolvedSafe); statErr != nil {
				if os.IsNotExist(statErr) {
					return "", http.StatusNotFound, CodeNotFound, "attachment file has expired or been removed"
				}
				return "", http.StatusForbidden, CodePathOutOfBounds, "attachment path cannot be accessed"
			}
			if !isStrictlyWithinDir(realUploadDir, resolvedSafe) {
				return "", http.StatusForbidden, CodePathOutOfBounds, "attachment path escapes upload directory"
			}
			return resolvedSafe, 0, "", ""
		}
	}

	linfo, lerr := os.Lstat(cleanDisk)
	if lerr != nil {
		if os.IsNotExist(lerr) {
			if !isStrictlyWithinDir(cleanUploadDir, cleanDisk) && !isStrictlyWithinDir(realUploadDir, cleanDisk) {
				return "", http.StatusForbidden, CodePathOutOfBounds, "attachment path is outside upload directory"
			}
			return "", http.StatusNotFound, CodeNotFound, "attachment file has expired or been removed"
		}
		return "", http.StatusForbidden, CodePathOutOfBounds, "attachment path cannot be accessed"
	}

	resolvedDisk, rerr := filepath.EvalSymlinks(cleanDisk)
	if rerr != nil {
		if linfo.Mode()&os.ModeSymlink != 0 {
			return "", http.StatusForbidden, CodePathOutOfBounds, "attachment symlink target escapes upload directory"
		}
		if os.IsNotExist(rerr) {
			return "", http.StatusNotFound, CodeNotFound, "attachment file has expired or been removed"
		}
		return "", http.StatusForbidden, CodePathOutOfBounds, "attachment path resolution failed"
	}
	resolvedDisk = filepath.Clean(resolvedDisk)

	if !isStrictlyWithinDir(realUploadDir, resolvedDisk) {
		return "", http.StatusForbidden, CodePathOutOfBounds, "attachment path escapes upload directory"
	}
	return resolvedDisk, 0, "", ""
}

func isStrictlyWithinDir(rootDir, targetPath string) bool {
	root := filepath.Clean(rootDir)
	target := filepath.Clean(targetPath)
	if root == "" || target == "" || config.PathsEqual(root, target) {
		return false
	}
	prefix := root
	if !strings.HasSuffix(prefix, string(filepath.Separator)) {
		prefix += string(filepath.Separator)
	}
	if runtime.GOOS == "windows" {
		return strings.HasPrefix(strings.ToLower(target), strings.ToLower(prefix))
	}
	return strings.HasPrefix(target, prefix)
}

func safeAttachmentContentType(raw string) string {
	clean := strings.TrimSpace(raw)
	if idx := strings.IndexAny(clean, ";\r\n"); idx >= 0 {
		clean = strings.TrimSpace(clean[:idx])
	}
	lower := strings.ToLower(clean)
	if lower == "" || !strings.Contains(lower, "/") {
		return "application/octet-stream"
	}
	switch lower {
	case "text/html", "application/xhtml+xml", "text/javascript", "application/javascript":
		return "text/plain; charset=utf-8"
	case "image/svg+xml":
		return "application/octet-stream"
	default:
		return lower
	}
}

func (s *Server) handleListPendingPermissions(w http.ResponseWriter, r *http.Request) {
	pending := s.permQueue.ListPending()
	writeJSON(w, http.StatusOK, map[string]any{
		"permissions": pending,
	})
}

func (s *Server) handleRespondPermission(w http.ResponseWriter, r *http.Request) {
	reqID := r.PathValue("req_id")
	var req struct {
		OptionID string `json:"option_id"`
		Source   string `json:"source"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}

	dec, _, err := s.permQueue.Respond(reqID, req.OptionID, req.Source)
	if err != nil {
		if errors.Is(err, permission.ErrInvalidOption) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
		if errors.Is(err, permission.ErrPermissionNotFound) {
			// Check SQLite history for idempotent replay across daemon restarts.
			ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
			rec, dbErr := s.store.GetPermission(ctx, reqID)
			cancel()
			if dbErr == nil && rec != nil && rec.Status != store.PermStatusPending {
				writeJSON(w, http.StatusOK, map[string]any{
					"req_id":             rec.ReqID,
					"status":             rec.Status,
					"decision_option_id": rec.Decision,
					"resolved_by":        "history",
				})
				return
			}
			writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("permission request %q not found", reqID))
			return
		}
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"req_id":             dec.ReqID,
		"status":             string(dec.Status),
		"decision_option_id": dec.OptionID,
		"resolved_by":        dec.ResolvedBy,
	})
}

func (s *Server) handleProjectTree(w http.ResponseWriter, r *http.Request) {
	pid := r.PathValue("pid")
	proj, ok := s.projectByID(pid)
	if !ok {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("project %q not found", pid))
		return
	}

	relPath := r.URL.Query().Get("path")
	entries, err := fsgit.ListTree(proj.Path, relPath)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"project_id": pid,
		"path":       relPath,
		"entries":    entries,
	})
}

func (s *Server) handleProjectFiles(w http.ResponseWriter, r *http.Request) {
	pid := r.PathValue("pid")
	proj, ok := s.projectByID(pid)
	if !ok {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("project %q not found", pid))
		return
	}
	limit := fsgit.DefaultFileIndexLimit
	if r.URL.Query().Has("limit") {
		var err error
		limit, err = strconv.Atoi(r.URL.Query().Get("limit"))
		if err != nil || limit <= 0 {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid limit")
			return
		}
	}
	limit = min(limit, fsgit.MaxFileIndexLimit)
	relPath := r.URL.Query().Get("path")
	refreshParam := strings.TrimSpace(r.URL.Query().Get("refresh"))
	refresh := refreshParam == "1" || strings.EqualFold(refreshParam, "true")
	ctx, cancel := context.WithTimeout(r.Context(), fsgit.DefaultFileIndexTimeout)
	defer cancel()
	res, err := fsgit.ListFilesWithOptions(ctx, proj.Path, relPath, r.URL.Query().Get("q"), limit, refresh)
	if err != nil {
		if errors.Is(err, context.DeadlineExceeded) {
			writeError(w, http.StatusGatewayTimeout, CodeInternalError, "file index timed out")
		} else {
			s.writeFSGitError(w, err)
		}
		return
	}
	cleanRel := filepath.ToSlash(filepath.Clean(strings.ReplaceAll(strings.TrimSpace(relPath), `\`, "/")))
	if cleanRel == "." {
		cleanRel = ""
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"project_id": pid,
		"path":       cleanRel,
		"files":      res.Files,
		"total":      res.Total,
		"truncated":  res.Truncated,
	})
}

func (s *Server) handleProjectFile(w http.ResponseWriter, r *http.Request) {
	pid := r.PathValue("pid")
	proj, ok := s.projectByID(pid)
	if !ok {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("project %q not found", pid))
		return
	}

	relPath := r.URL.Query().Get("path")
	if strings.TrimSpace(relPath) == "" {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "path query parameter is required")
		return
	}

	fc, err := fsgit.ReadFile(proj.Path, relPath, fsgit.DefaultMaxFileBytes)
	if err != nil {
		if errors.Is(err, fsgit.ErrBinaryFile) {
			writeJSON(w, http.StatusOK, map[string]any{
				"project_id": pid,
				"path":       relPath,
				"content":    "",
				"is_binary":  true,
				"truncated":  false,
				"size":       0,
				"language":   "",
				"message":    "Binary file cannot be previewed as text",
			})
			return
		}
		s.writeFSGitError(w, err)
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"project_id": pid,
		"path":       fc.Path,
		"content":    fc.Content,
		"is_binary":  false,
		"truncated":  false,
		"size":       fc.Size,
		"language":   inferLanguage(fc.Path),
		"message":    "",
	})
}

func (s *Server) handleProjectGitStatus(w http.ResponseWriter, r *http.Request) {
	pid := r.PathValue("pid")
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, pid, r.URL.Query().Get("worktree_path"))
	if !ok {
		return
	}

	st, err := fsgit.GitStatus(ctx, dir)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}

	type gitEntryDTO struct {
		Path      string `json:"path"`
		OldPath   string `json:"old_path,omitempty"`
		Status    string `json:"status"`
		Staged    bool   `json:"staged"`
		Additions int    `json:"additions"`
		Deletions int    `json:"deletions"`
		Binary    bool   `json:"binary,omitempty"`
	}

	totalAdd := 0
	totalDel := 0
	convert := func(in []fsgit.GitFileChange) []gitEntryDTO {
		out := make([]gitEntryDTO, 0, len(in))
		for _, c := range in {
			totalAdd += c.Added
			totalDel += c.Deleted
			out = append(out, gitEntryDTO{
				Path:      c.Path,
				OldPath:   c.OldPath,
				Status:    c.Status,
				Staged:    c.Staged,
				Additions: c.Added,
				Deletions: c.Deleted,
				Binary:    c.Binary,
			})
		}
		return out
	}

	staged := convert(st.Staged)
	unstaged := convert(st.Unstaged)
	untracked := convert(st.Untracked)

	writeJSON(w, http.StatusOK, map[string]any{
		"branch":          st.Branch,
		"upstream":        st.Upstream,
		"ahead":           st.Ahead,
		"behind":          st.Behind,
		"clean":           st.Clean,
		"dirty_count":     st.DirtyCount,
		"staged":          staged,
		"unstaged":        unstaged,
		"untracked":       untracked,
		"total_additions": totalAdd,
		"total_deletions": totalDel,
	})
}

func (s *Server) handleProjectGitDiff(w http.ResponseWriter, r *http.Request) {
	pid := r.PathValue("pid")
	relPath := r.URL.Query().Get("path")
	staged := strings.EqualFold(r.URL.Query().Get("staged"), "true")

	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, pid, r.URL.Query().Get("worktree_path"))
	if !ok {
		return
	}

	res, err := fsgit.GitDiff(ctx, dir, relPath, staged)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}

	writeJSON(w, http.StatusOK, res)
}

func (s *Server) handleProjectGitLog(w http.ResponseWriter, r *http.Request) {
	pid := r.PathValue("pid")
	limit := fsgit.DefaultGitLogLimit
	if raw := r.URL.Query().Get("limit"); raw != "" {
		v, err := strconv.Atoi(raw)
		if err != nil || v <= 0 {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid limit")
			return
		}
		limit = v
	}

	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, pid, r.URL.Query().Get("worktree_path"))
	if !ok {
		return
	}

	commits, err := fsgit.GitLog(ctx, dir, limit)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}

	type commitDTO struct {
		Hash      string `json:"hash"`
		ShortHash string `json:"short_hash"`
		Author    string `json:"author"`
		Email     string `json:"email"`
		Date      string `json:"date"`
		Message   string `json:"message"`
		Subject   string `json:"subject"`
	}
	entries := make([]commitDTO, 0, len(commits))
	for _, c := range commits {
		entries = append(entries, commitDTO{
			Hash:      c.Hash,
			ShortHash: c.ShortHash,
			Author:    c.Author,
			Email:     c.Email,
			Date:      c.Date,
			Message:   c.Subject,
			Subject:   c.Subject,
		})
	}

	writeJSON(w, http.StatusOK, map[string]any{"entries": entries})
}

func (s *Server) handleProjectGitShow(w http.ResponseWriter, r *http.Request) {
	pid := r.PathValue("pid")
	ctx, cancel := context.WithTimeout(r.Context(), fsgit.DefaultGitTimeout)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, pid, r.URL.Query().Get("worktree_path"))
	if !ok {
		return
	}
	res, err := fsgit.GitShow(ctx, dir, r.URL.Query().Get("hash"))
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) writeACPError(w http.ResponseWriter, err error) {
	if acp.IsAuthRequiredError(err) {
		writeError(w, http.StatusUnauthorized, CodeAgyAuthRequired, "Antigravity CLI is not authenticated. Run `agy acp --login` on the host machine.")
		return
	}
	writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
}

func (s *Server) writeFSGitError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, fsgit.ErrWorktreeDirty), errors.Is(err, fsgit.ErrWorktreeLocked), errors.Is(err, fsgit.ErrWorktreeExists), errors.Is(err, fsgit.ErrGitConflict), errors.Is(err, fsgit.ErrNothingToCommit):
		writeError(w, http.StatusConflict, CodeConflict, err.Error())
	case errors.Is(err, fsgit.ErrWorktreeNotFound), errors.Is(err, fsgit.ErrCheckpointNotFound):
		writeError(w, http.StatusNotFound, CodeNotFound, err.Error())
	case errors.Is(err, fsgit.ErrInvalidWorktree), errors.Is(err, fsgit.ErrInvalidPath), errors.Is(err, fsgit.ErrInvalidCheckpoint):
		writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
	case errors.Is(err, fsgit.ErrForbiddenPath):
		writeError(w, http.StatusForbidden, CodeForbiddenPath, err.Error())
	case errors.Is(err, fsgit.ErrPathOutOfBounds):
		writeError(w, http.StatusForbidden, CodePathOutOfBounds, err.Error())
	case errors.Is(err, fsgit.ErrFileTooLarge):
		writeError(w, http.StatusRequestEntityTooLarge, CodeFileTooLarge, err.Error())
	case errors.Is(err, fsgit.ErrBinaryFile):
		writeError(w, http.StatusUnprocessableEntity, CodeBinaryFile, err.Error())
	case errors.Is(err, fsgit.ErrInvalidRevision):
		writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
	case errors.Is(err, fsgit.ErrCommitNotFound):
		writeError(w, http.StatusNotFound, CodeNotFound, err.Error())
	case errors.Is(err, fsgit.ErrNotDirectory), errors.Is(err, fsgit.ErrIsDirectory), errors.Is(err, fsgit.ErrNotGitRepo):
		writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
	case os.IsNotExist(err):
		writeError(w, http.StatusNotFound, CodeNotFound, err.Error())
	default:
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
	}
}

func randomHex(nBytes int) string {
	b := make([]byte, nBytes)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func sanitizeFilename(name string) string {
	base := filepath.Base(strings.ReplaceAll(name, `\`, "/"))
	var b strings.Builder
	for _, r := range base {
		switch {
		case (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '.' || r == '-' || r == '_':
			b.WriteRune(r)
		default:
			b.WriteByte('_')
		}
	}
	out := strings.Trim(b.String(), "._")
	if out == "" {
		return "upload.bin"
	}
	if len(out) > 120 {
		out = out[:120]
	}
	return out
}

func sanitizePathSegment(seg string) string {
	var b strings.Builder
	for _, r := range seg {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_' {
			b.WriteRune(r)
		} else {
			b.WriteByte('_')
		}
	}
	out := b.String()
	if out == "" {
		return "session"
	}
	return out
}

func containsNullByte(data []byte) bool {
	for _, b := range data {
		if b == 0 {
			return true
		}
	}
	return false
}

func extractJSONString(m map[string]json.RawMessage, keys ...string) string {
	for _, k := range keys {
		if raw, ok := m[k]; ok {
			var s string
			if json.Unmarshal(raw, &s) == nil && s != "" {
				return s
			}
		}
	}
	return ""
}

func inferLanguage(path string) string {
	switch strings.ToLower(filepath.Ext(path)) {
	case ".go":
		return "go"
	case ".kt", ".kts":
		return "kotlin"
	case ".java":
		return "java"
	case ".py":
		return "python"
	case ".ts", ".tsx":
		return "typescript"
	case ".js", ".jsx":
		return "javascript"
	case ".rs":
		return "rust"
	case ".sh", ".bash":
		return "bash"
	case ".yaml", ".yml":
		return "yaml"
	case ".json":
		return "json"
	case ".md":
		return "markdown"
	case ".sql":
		return "sql"
	case ".xml":
		return "xml"
	case ".toml":
		return "toml"
	case ".c", ".h":
		return "c"
	case ".cpp", ".cc", ".hpp":
		return "cpp"
	default:
		return "text"
	}
}
