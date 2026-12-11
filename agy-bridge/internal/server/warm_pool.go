package server

import (
	"context"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
)

const (
	warmRoleMostActive = "most_active"
	warmRoleRecent     = "recent"
	warmRoleNoProject  = "no_project"
	warmRoleHint       = "hint"
	warmRoleRefill     = "refill"

	warmStateWarming = "warming"
	warmStateReady   = "ready"

	warmNoProjectID       = "__none__"
	warmSessionTimeout    = 35 * time.Second
	warmCloseTimeout      = 10 * time.Second
	warmBatchCloseTimeout = 2 * time.Second
	warmStartPoolTimeout  = 25 * time.Second
	warmActiveWindow      = 30 * 24 * time.Hour
)

var defaultWarmBackoff = []time.Duration{
	2 * time.Second,
	5 * time.Second,
	15 * time.Second,
	30 * time.Second,
	30 * time.Second,
}

// WarmPoolSlotStatus describes a single unclaimed warm pool slot without exposing raw IDs or paths.
type WarmPoolSlotStatus struct {
	Pool       string `json:"pool"`
	ProjectID  string `json:"project_id"`
	Role       string `json:"role"`
	State      string `json:"state"`
	CreatedAt  string `json:"created_at"`
	LastUsedAt string `json:"last_used_at"`
}

// WarmPoolStatus reports read-only warm session pool configuration, counters, and unclaimed slots.
type WarmPoolStatus struct {
	Enabled      bool                 `json:"enabled"`
	InitialIdle  int                  `json:"initial_idle"`
	MinIdle      int                  `json:"min_idle"`
	MaxOverflow  int                  `json:"max_overflow"`
	HardCap      int                  `json:"hard_cap"`
	ReadyCount   int                  `json:"ready_count"`
	WarmingCount int                  `json:"warming_count"`
	PausedReason string               `json:"paused_reason"`
	Hits         int64                `json:"hits"`
	InflightHits int64                `json:"inflight_hits"`
	Misses       int64                `json:"misses"`
	Evictions    int64                `json:"evictions"`
	Slots        []WarmPoolSlotStatus `json:"slots"`
}

type warmSeedTarget struct {
	projectID string
	cwd       string
	role      string
}

type warmSlot struct {
	id         uint64
	pool       string
	projectID  string
	cwd        string
	cwdKey     string
	role       string
	state      string
	epoch      uint64
	poolGen    uint64
	client     *acp.RPCClient
	sessionID  string
	meta       *acp.SessionMeta
	err        error
	claimed    bool
	evicted    bool
	createdAt  time.Time
	lastUsedAt time.Time
	cancel     context.CancelFunc
	done       chan struct{}
}

type warmPool struct {
	server      *Server
	enabled     bool
	initialIdle int
	minIdle     int
	maxOverflow int
	hardCap     int

	ctx         context.Context
	cancel      context.CancelFunc
	closeCtx    context.Context
	closeCancel context.CancelFunc
	wg          sync.WaitGroup

	mu               sync.Mutex
	nextSlotID       uint64
	slots            []*warmSlot
	reloadEpoch      uint64
	reloading        bool
	shuttingDown     bool
	pausedReason     string
	recovering       bool
	recoveryPending  bool
	lastAuthSeq      uint64
	invalidatedGen   map[string]uint64
	resources        map[*warmSlot]*warmResource
	resourceChanged  chan struct{}
	recoveryGen      uint64
	recoveryStopCh   chan struct{}
	lastStdProjectID string
	lastStdCwd       string

	hits         int64
	inflightHits int64
	misses       int64
	evictions    int64

	backoffSchedule         []time.Duration
	now                     func() time.Time
	isSessionLiveFn         func(sessionID, pool string, generation uint64) bool
	onDiscardStaleFn        func(sessionID string)
	beforeRecoveryReleaseFn func()
	afterSessionNewFn       func()
}

func newWarmPool(srv *Server) *warmPool {
	enabled := srv.cfg.WarmPoolEnabled()
	initialIdle := srv.cfg.WarmPoolInitialIdle()
	minIdle := srv.cfg.WarmPoolMinIdle()
	maxOverflow := srv.cfg.WarmPoolMaxOverflow()
	hardCap := initialIdle + maxOverflow
	if hardCap < 0 {
		hardCap = 0
	}
	ctx, cancel := context.WithCancel(context.Background())
	closeCtx, closeCancel := context.WithCancel(context.Background())
	backoff := make([]time.Duration, len(defaultWarmBackoff))
	copy(backoff, defaultWarmBackoff)
	return &warmPool{
		server:          srv,
		invalidatedGen:  make(map[string]uint64),
		resources:       make(map[*warmSlot]*warmResource),
		resourceChanged: make(chan struct{}),
		enabled:         enabled,
		initialIdle:     initialIdle,
		minIdle:         minIdle,
		maxOverflow:     maxOverflow,
		hardCap:         hardCap,
		ctx:             ctx,
		cancel:          cancel,
		closeCtx:        closeCtx,
		closeCancel:     closeCancel,
		recoveryStopCh:  make(chan struct{}),
		backoffSchedule: backoff,
		now:             time.Now,
	}
}

func (p *warmPool) Enabled() bool {
	return p != nil && p.enabled
}

func (p *warmPool) ConfigTemplate() *acp.SessionConfigTemplate {
	if p == nil {
		return nil
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	for _, sl := range p.slots {
		if sl.claimed || sl.evicted || sl.state != warmStateReady || sl.meta == nil {
			continue
		}
		if tpl := acp.NewSessionConfigTemplate(sl.meta); tpl != nil {
			return tpl
		}
	}
	return nil
}

func (p *warmPool) AvailableCommandsTemplate() []acp.AvailableCommand {
	if p == nil {
		return nil
	}
	type candidate struct {
		sessionID string
		fallback  []acp.AvailableCommand
	}
	p.mu.Lock()
	candidates := make([]candidate, 0, len(p.slots))
	for _, sl := range p.slots {
		if sl.claimed || sl.evicted || sl.state != warmStateReady {
			continue
		}
		sid := strings.TrimSpace(sl.sessionID)
		var fallback []acp.AvailableCommand
		if sl.meta != nil {
			if sid == "" {
				sid = strings.TrimSpace(sl.meta.SessionID)
			}
			if len(sl.meta.AvailableCommands) > 0 {
				fallback = append([]acp.AvailableCommand(nil), sl.meta.AvailableCommands...)
			}
		}
		if sid == "" && len(fallback) == 0 {
			continue
		}
		candidates = append(candidates, candidate{sessionID: sid, fallback: fallback})
	}
	p.mu.Unlock()
	for _, cand := range candidates {
		if cand.sessionID != "" && p.server != nil && p.server.acpMgr != nil {
			if cmds := acp.NormalizeAvailableCommands(p.server.acpMgr.CachedAvailableCommands(cand.sessionID)); len(cmds) > 0 {
				return cmds
			}
		}
		if cmds := acp.NormalizeAvailableCommands(cand.fallback); len(cmds) > 0 {
			return cmds
		}
	}
	return nil
}

func isManagedWarmPool(pool string) bool {
	trimmed := strings.TrimSpace(pool)
	return trimmed == "" || trimmed == acp.PoolStandard || trimmed == acp.PoolSandbox
}

func normalizeWarmPoolName(pool string) string {
	if strings.TrimSpace(pool) == acp.PoolSandbox {
		return acp.PoolSandbox
	}
	return acp.PoolStandard
}

func isSafeDefaultWorkspacePath(raw string) (string, bool) {
	cwd, err := config.ResolveSafeWorkspacePath(raw)
	return cwd, err == nil
}

func (p *warmPool) checkSessionLive(sessionID, pool string, generation uint64) bool {
	if p.isSessionLiveFn != nil {
		return p.isSessionLiveFn(sessionID, pool, generation)
	}
	return p.server.acpMgr.IsSessionLive(sessionID, pool, generation) && !p.server.isCommittedACPSession(sessionID)
}

func canonicalWarmProjectID(projectID string) string {
	if isProjectlessID(projectID) {
		return warmNoProjectID
	}
	return strings.TrimSpace(projectID)
}

func normalizeCwdKey(cwd string) string {
	trimmed := strings.TrimSpace(cwd)
	if trimmed == "" {
		return ""
	}
	cleaned := filepath.Clean(trimmed)
	if runtime.GOOS == "windows" {
		return strings.ToLower(cleaned)
	}
	return cleaned
}

func evictRoleRank(role string) int {
	switch role {
	case warmRoleRecent:
		return 0
	case warmRoleHint, warmRoleRefill:
		return 1
	case warmRoleNoProject:
		return 2
	case warmRoleMostActive:
		return 3
	default:
		return 1
	}
}

func claimRoleRank(role string) int {
	switch role {
	case warmRoleRecent:
		return 0
	case warmRoleHint:
		return 1
	case warmRoleRefill:
		return 2
	case warmRoleNoProject:
		return 3
	case warmRoleMostActive:
		return 4
	default:
		return 2
	}
}

func slotPrecedes(a, b *warmSlot, rank func(string) int) bool {
	ra, rb := rank(a.role), rank(b.role)
	if ra != rb {
		return ra < rb
	}
	if !a.lastUsedAt.Equal(b.lastUsedAt) {
		return a.lastUsedAt.Before(b.lastUsedAt)
	}
	return a.id < b.id
}

func (p *warmPool) unclaimedCountLocked() int {
	n := 0
	for _, sl := range p.slots {
		if !sl.claimed && !sl.evicted {
			n++
		}
	}
	return n
}

func (p *warmPool) shouldRefillLocked() bool {
	return p.enabled && !p.shuttingDown && !p.reloading && p.pausedReason == "" && p.minIdle > 0 && p.hardCap > 0 && p.unclaimedCountLocked() < min(p.minIdle, p.hardCap)
}

func (p *warmPool) removeSlotLocked(target *warmSlot) {
	for i, sl := range p.slots {
		if sl == target {
			copy(p.slots[i:], p.slots[i+1:])
			p.slots[len(p.slots)-1] = nil
			p.slots = p.slots[:len(p.slots)-1]
			return
		}
	}
}

func (p *warmPool) hasSessionIDLocked(sessionID string) bool {
	if sessionID == "" {
		return false
	}
	for _, sl := range p.slots {
		if sl.sessionID == sessionID && !sl.evicted {
			return true
		}
	}
	return false
}

func (p *warmPool) isSessionIDInUse(sessionID string) bool {
	if sessionID == "" {
		return false
	}
	if p.server.isCommittedACPSession(sessionID) {
		return true
	}
	p.mu.Lock()
	inPool := p.hasSessionIDLocked(sessionID)
	p.mu.Unlock()
	return inPool
}

func (p *warmPool) isSlotEvicted(sl *warmSlot) bool {
	p.mu.Lock()
	ev := sl.evicted
	p.mu.Unlock()
	return ev
}

func (p *warmPool) isStoppedOrStale(epoch uint64) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return !p.enabled || p.shuttingDown || p.reloading || p.pausedReason != "" || p.reloadEpoch != epoch
}

func (p *warmPool) stopRecoveryLocked() {
	p.recoveryGen++
	p.recovering = false
	p.recoveryPending = false
	if p.recoveryStopCh != nil {
		close(p.recoveryStopCh)
		p.recoveryStopCh = make(chan struct{})
	}
}

func (p *warmPool) pickEvictVictimLocked(state string) *warmSlot {
	var best *warmSlot
	for _, sl := range p.slots {
		if sl.claimed || sl.evicted || sl.state != state {
			continue
		}
		if best == nil || slotPrecedes(sl, best, evictRoleRank) {
			best = sl
		}
	}
	return best
}

func (p *warmPool) pickClaimCandidateLocked(pool, cwdKey, state string) *warmSlot {
	var best *warmSlot
	for _, sl := range p.slots {
		if sl.claimed || sl.evicted || sl.state != state {
			continue
		}
		if sl.pool != pool || sl.cwdKey != cwdKey {
			continue
		}
		if best == nil || slotPrecedes(sl, best, claimRoleRank) {
			best = sl
		}
	}
	return best
}

// SeedStartup asynchronously seeds up to initial_idle unclaimed slots on PoolStandard.
func (p *warmPool) SeedStartup() {
	if p == nil {
		return
	}
	p.mu.Lock()
	if !p.enabled || p.shuttingDown || p.reloading || p.pausedReason != "" || p.initialIdle <= 0 || p.hardCap <= 0 {
		p.mu.Unlock()
		return
	}
	epoch := p.reloadEpoch
	p.wg.Add(1)
	p.mu.Unlock()

	go func() {
		defer p.wg.Done()
		if !p.server.acpMgr.IsPoolReady(acp.PoolStandard) {
			ensureCtx, cancel := context.WithTimeout(p.ctx, warmStartPoolTimeout)
			_, err := p.server.acpMgr.Start(ensureCtx)
			cancel()
			if err != nil {
				if acp.IsAuthRequiredError(err) {
					p.syncAuthFromManager()
				} else if !p.isStoppedOrStale(epoch) {
					p.startRecoveryLoop()
				}
				return
			}
		}

		targets := p.planStartupTargets()
		if len(targets) == 0 {
			return
		}

		p.mu.Lock()
		defer p.mu.Unlock()
		if !p.enabled || p.shuttingDown || p.reloading || p.pausedReason != "" || p.reloadEpoch != epoch {
			return
		}
		if p.lastStdCwd == "" {
			p.lastStdProjectID = targets[0].projectID
			p.lastStdCwd = targets[0].cwd
		}
		limit := min(p.initialIdle, p.hardCap)
		existing := p.unclaimedCountLocked()
		need := limit - existing
		if need <= 0 {
			return
		}

		selected := targets
		if existing > 0 {
			existingByCwd := make(map[string]int)
			for _, sl := range p.slots {
				if !sl.claimed && !sl.evicted && sl.pool == acp.PoolStandard {
					existingByCwd[sl.cwdKey]++
				}
			}
			filtered := make([]warmSeedTarget, 0, len(targets))
			skipped := make([]warmSeedTarget, 0)
			for _, t := range targets {
				key := normalizeCwdKey(t.cwd)
				if existingByCwd[key] > 0 {
					existingByCwd[key]--
					skipped = append(skipped, t)
					continue
				}
				filtered = append(filtered, t)
			}
			selected = append(filtered, skipped...)
		}
		if len(selected) > need {
			selected = selected[:need]
		}
		now := p.now().UTC()
		for _, t := range selected {
			p.nextSlotID++
			sl := &warmSlot{
				id:         p.nextSlotID,
				pool:       acp.PoolStandard,
				projectID:  t.projectID,
				cwd:        t.cwd,
				cwdKey:     normalizeCwdKey(t.cwd),
				role:       t.role,
				state:      warmStateWarming,
				epoch:      epoch,
				createdAt:  now,
				lastUsedAt: now,
			}
			p.spawnSlotLocked(sl)
		}
	}()
}

func (p *warmPool) planStartupTargets() []warmSeedTarget {
	n := min(p.initialIdle, p.hardCap)
	if n <= 0 {
		return nil
	}

	p.server.cfgMu.RLock()
	rawDefaultCwd := p.server.cfg.DefaultWorkspaceDir()
	p.server.cfgMu.RUnlock()
	defaultCwd, defaultSafe := isSafeDefaultWorkspacePath(rawDefaultCwd)
	noProject := warmSeedTarget{
		projectID: warmNoProjectID,
		cwd:       defaultCwd,
		role:      warmRoleNoProject,
	}
	finalize := func(targets []warmSeedTarget) []warmSeedTarget {
		if defaultSafe {
			return targets
		}
		filtered := make([]warmSeedTarget, 0, len(targets))
		for _, t := range targets {
			if t.projectID == warmNoProjectID {
				continue
			}
			filtered = append(filtered, t)
		}
		return filtered
	}

	projects := p.server.snapshotProjects()
	validProjects := make([]config.ProjectConfig, 0, len(projects))
	validByID := make(map[string]config.ProjectConfig, len(projects))
	validByCwd := make(map[string]config.ProjectConfig, len(projects))
	for _, proj := range projects {
		pid := strings.TrimSpace(proj.ID)
		if isProjectlessID(pid) {
			continue
		}
		rawPath := strings.TrimSpace(proj.Path)
		if rawPath == "" {
			continue
		}
		cleanPath, resolveErr := config.ResolveSafeWorkspacePath(rawPath)
		if resolveErr != nil || !isValidAutoDiscoverDir(cleanPath) {
			continue
		}
		p.server.cfgMu.RLock()
		isDef := p.server.cfg.IsDefaultWorkspacePath(cleanPath)
		p.server.cfgMu.RUnlock()
		if isDef {
			continue
		}
		cleanProj := config.ProjectConfig{ID: pid, Name: proj.Name, Path: cleanPath}
		validProjects = append(validProjects, cleanProj)
		validByID[pid] = cleanProj
		validByCwd[normalizeCwdKey(cleanPath)] = cleanProj
	}

	type projStats struct {
		proj      config.ProjectConfig
		count30d  int
		countAll  int
		latestAll time.Time
	}
	statsByID := make(map[string]*projStats)
	if p.server.store != nil {
		ctx, cancel := context.WithTimeout(p.ctx, 5*time.Second)
		rows, err := p.server.store.ListNonChildSessionUsage(ctx)
		cancel()
		if err != nil && p.ctx.Err() == nil {
			p.server.logger.Warn("read warm startup session usage failed", "err", err)
		}
		if err == nil {
			cutoff := p.now().UTC().Add(-warmActiveWindow)
			for _, row := range rows {
				var (
					proj config.ProjectConfig
					ok   bool
				)
				pid := strings.TrimSpace(row.ProjectID)
				if pid != "" {
					if isProjectlessID(pid) {
						continue
					}
					proj, ok = validByID[pid]
				}
				if !ok && pid == "" {
					normCwd := config.NormalizeACPCwd(row.Cwd)
					if normCwd != "" {
						if canonicalCwd, cerr := config.ResolveSafeWorkspacePath(normCwd); cerr == nil {
							normCwd = canonicalCwd
						}
						proj, ok = validByCwd[normalizeCwdKey(normCwd)]
					}
				}
				if !ok {
					continue
				}
				st := statsByID[proj.ID]
				if st == nil {
					st = &projStats{proj: proj}
					statsByID[proj.ID] = st
				}
				st.countAll++
				if !row.UpdatedAt.IsZero() && !row.UpdatedAt.Before(cutoff) {
					st.count30d++
				}
				if row.UpdatedAt.After(st.latestAll) {
					st.latestAll = row.UpdatedAt
				}
			}
		}
	}

	mru := make([]*projStats, 0, len(statsByID))
	has30d := false
	for _, st := range statsByID {
		if st.count30d > 0 {
			has30d = true
		}
		mru = append(mru, st)
	}
	sort.Slice(mru, func(i, j int) bool {
		if !mru[i].latestAll.Equal(mru[j].latestAll) {
			return mru[i].latestAll.After(mru[j].latestAll)
		}
		return mru[i].proj.ID < mru[j].proj.ID
	})

	var mostActive *projStats
	for _, st := range mru {
		if has30d && st.count30d == 0 {
			continue
		}
		if mostActive == nil {
			mostActive = st
			continue
		}
		ca, cb := st.countAll, mostActive.countAll
		if has30d {
			ca, cb = st.count30d, mostActive.count30d
		}
		if ca != cb {
			if ca > cb {
				mostActive = st
			}
			continue
		}
		if !st.latestAll.Equal(mostActive.latestAll) {
			if st.latestAll.After(mostActive.latestAll) {
				mostActive = st
			}
			continue
		}
		if st.proj.ID < mostActive.proj.ID {
			mostActive = st
		}
	}

	asTarget := func(proj config.ProjectConfig, role string) warmSeedTarget {
		return warmSeedTarget{projectID: proj.ID, cwd: proj.Path, role: role}
	}

	if n == 1 {
		if len(mru) > 0 {
			return finalize([]warmSeedTarget{asTarget(mru[0].proj, warmRoleRecent)})
		}
		if len(validProjects) > 0 {
			return finalize([]warmSeedTarget{asTarget(validProjects[0], warmRoleRecent)})
		}
		return finalize([]warmSeedTarget{noProject})
	}
	if n == 2 {
		first := noProject
		if mostActive != nil {
			first = asTarget(mostActive.proj, warmRoleMostActive)
		} else if len(validProjects) > 0 {
			first = asTarget(validProjects[0], warmRoleMostActive)
		}
		return finalize([]warmSeedTarget{first, noProject})
	}

	var base [3]warmSeedTarget
	switch {
	case len(mru) >= 2:
		recent := mru[0].proj
		if recent.ID == mostActive.proj.ID {
			recent = mru[1].proj
		}
		base = [3]warmSeedTarget{
			asTarget(mostActive.proj, warmRoleMostActive),
			asTarget(recent, warmRoleRecent),
			noProject,
		}
	case len(mru) == 1:
		base = [3]warmSeedTarget{
			asTarget(mru[0].proj, warmRoleMostActive),
			asTarget(mru[0].proj, warmRoleRecent),
			noProject,
		}
	case len(validProjects) >= 2:
		base = [3]warmSeedTarget{
			asTarget(validProjects[0], warmRoleMostActive),
			asTarget(validProjects[1], warmRoleRecent),
			noProject,
		}
	case len(validProjects) == 1:
		base = [3]warmSeedTarget{
			asTarget(validProjects[0], warmRoleMostActive),
			asTarget(validProjects[0], warmRoleRecent),
			noProject,
		}
	default:
		base = [3]warmSeedTarget{
			{projectID: warmNoProjectID, cwd: defaultCwd, role: warmRoleMostActive},
			{projectID: warmNoProjectID, cwd: defaultCwd, role: warmRoleRecent},
			noProject,
		}
	}

	if n == 3 {
		return finalize(base[:])
	}

	out := make([]warmSeedTarget, 0, n)
	out = append(out, base[:]...)
	used := map[string]struct{}{
		base[0].projectID: {},
		base[1].projectID: {},
	}
	for _, st := range mru {
		if len(out) >= n {
			break
		}
		if _, dup := used[st.proj.ID]; dup {
			continue
		}
		used[st.proj.ID] = struct{}{}
		out = append(out, asTarget(st.proj, warmRoleRecent))
	}
	if len(out) < n && base[0].projectID != warmNoProjectID {
		out = append(out, warmSeedTarget{
			projectID: base[0].projectID,
			cwd:       base[0].cwd,
			role:      warmRoleMostActive,
		})
	}
	for len(out) < n {
		out = append(out, noProject)
	}
	return finalize(out)
}

// Hint records a client draft intent and asynchronously ensures a matching warm session slot,
// overflowing up to hard_cap = initial_idle + max_overflow before evicting by role priority.
func (p *warmPool) Hint(pool, projectID, cwd string) string {
	if p == nil || !p.enabled {
		return "disabled"
	}
	normPool := normalizeWarmPoolName(pool)
	cleanCwd, resolveErr := config.ResolveSafeWorkspacePath(cwd)
	if resolveErr != nil {
		return "skipped"
	}
	cwdKey := normalizeCwdKey(cleanCwd)
	projID := canonicalWarmProjectID(projectID)

	var (
		evictedCancel  context.CancelFunc
		evictedReadyID string
	)

	p.mu.Lock()
	if !p.enabled {
		p.mu.Unlock()
		return "disabled"
	}
	if p.shuttingDown || p.reloading || p.pausedReason != "" || p.hardCap <= 0 {
		p.mu.Unlock()
		return "skipped"
	}
	if normPool == acp.PoolStandard {
		p.lastStdProjectID = projID
		p.lastStdCwd = cleanCwd
	}

	for {
		if !p.enabled {
			p.mu.Unlock()
			return "disabled"
		}
		if p.shuttingDown || p.reloading || p.pausedReason != "" || p.hardCap <= 0 {
			p.mu.Unlock()
			return "skipped"
		}
		ready := p.pickClaimCandidateLocked(normPool, cwdKey, warmStateReady)
		if ready == nil {
			break
		}
		sid := ready.sessionID
		gen := ready.poolGen
		p.mu.Unlock()
		live := p.checkSessionLive(sid, normPool, gen)
		p.mu.Lock()
		if !p.enabled {
			p.mu.Unlock()
			return "disabled"
		}
		if p.shuttingDown || p.reloading || p.pausedReason != "" || p.hardCap <= 0 {
			p.mu.Unlock()
			return "skipped"
		}
		if live {
			if !ready.claimed && !ready.evicted {
				ready.lastUsedAt = p.now().UTC()
				p.mu.Unlock()
				return "hit_ready"
			}
			continue
		}
		if !ready.claimed && !ready.evicted {
			ready.evicted = true
			p.removeSlotLocked(ready)
			p.mu.Unlock()
			if p.onDiscardStaleFn != nil {
				p.onDiscardStaleFn(sid)
			}
			if !p.isSessionIDInUse(sid) {
				p.closeAndRetireAsync(sid)
			}
			p.mu.Lock()
		}
	}

	if warming := p.pickClaimCandidateLocked(normPool, cwdKey, warmStateWarming); warming != nil {
		warming.lastUsedAt = p.now().UTC()
		p.mu.Unlock()
		return "hit_warming"
	}

	if p.unclaimedCountLocked() >= p.hardCap {
		victim := p.pickEvictVictimLocked(warmStateReady)
		if victim == nil {
			victim = p.pickEvictVictimLocked(warmStateWarming)
		}
		if victim == nil {
			p.mu.Unlock()
			return "skipped"
		}
		victim.evicted = true
		p.removeSlotLocked(victim)
		p.evictions++
		if victim.state == warmStateReady && victim.sessionID != "" {
			evictedReadyID = victim.sessionID
		} else if victim.cancel != nil {
			evictedCancel = victim.cancel
		}
	}

	now := p.now().UTC()
	p.nextSlotID++
	sl := &warmSlot{
		id:         p.nextSlotID,
		pool:       normPool,
		projectID:  projID,
		cwd:        cleanCwd,
		cwdKey:     cwdKey,
		role:       warmRoleHint,
		state:      warmStateWarming,
		epoch:      p.reloadEpoch,
		createdAt:  now,
		lastUsedAt: now,
	}
	p.spawnSlotLocked(sl)
	p.mu.Unlock()

	if evictedCancel != nil {
		evictedCancel()
	}
	if evictedReadyID != "" && !p.isSessionIDInUse(evictedReadyID) {
		p.closeAndRetireAsync(evictedReadyID)
	}
	return "queued"
}

// Claim attempts to take a ready matching warm session or coalesce onto an in-flight warmup.
// On success it returns the session metadata and an abort cleanup closure the caller must invoke
// if committing the claimed session to SQLite fails.
func (p *warmPool) Claim(ctx context.Context, pool, projectID, cwd string) (*acp.SessionMeta, func(), bool) {
	if p == nil || !p.enabled {
		return nil, nil, false
	}
	normPool := normalizeWarmPoolName(pool)
	cleanCwd, resolveErr := config.ResolveSafeWorkspacePath(cwd)
	if resolveErr != nil {
		return nil, nil, false
	}
	cwdKey := normalizeCwdKey(cleanCwd)
	projID := canonicalWarmProjectID(projectID)

	p.mu.Lock()
	if !p.enabled {
		p.mu.Unlock()
		return nil, nil, false
	}
	if normPool == acp.PoolStandard {
		p.lastStdProjectID = projID
		p.lastStdCwd = cleanCwd
	}

	for {
		ready := p.pickClaimCandidateLocked(normPool, cwdKey, warmStateReady)
		if ready == nil {
			break
		}
		ready.claimed = true
		sid := ready.sessionID
		gen := ready.poolGen
		fallbackMeta := ready.meta
		p.mu.Unlock()

		live := p.checkSessionLive(sid, normPool, gen)
		if live {
			p.mu.Lock()
			invalid := ready.poolGen <= p.invalidatedGen[normPool] || ready.evicted || p.shuttingDown || p.reloading || p.pausedReason != ""
			wasEvicted := ready.evicted
			if !invalid {
				p.removeSlotLocked(ready)
				p.releaseResourceLocked(ready)
				p.hits++
				needRefill := p.shouldRefillLocked()
				p.mu.Unlock()
				meta := p.server.acpMgr.CachedSessionMeta(sid)
				if meta == nil {
					meta = fallbackMeta
				}
				if needRefill {
					p.EnsureMinIdle(normPool, projID, cleanCwd)
				}
				return meta, p.makeAbortCleanup(sid), true
			}
			ready.evicted = true
			p.removeSlotLocked(ready)
			p.mu.Unlock()
			if !wasEvicted && !p.isSessionIDInUse(sid) {
				p.closeAndRetireAsync(sid)
			}
			p.mu.Lock()
			continue
		}

		p.mu.Lock()
		wasEvicted := ready.evicted
		ready.evicted = true
		p.removeSlotLocked(ready)
		p.mu.Unlock()
		if !wasEvicted && !p.isSessionIDInUse(sid) {
			p.closeAndRetireAsync(sid)
		}
		p.mu.Lock()
	}

	if ctx.Err() != nil {
		p.mu.Unlock()
		return nil, nil, false
	}

	warming := p.pickClaimCandidateLocked(normPool, cwdKey, warmStateWarming)
	if warming == nil {
		p.misses++
		p.mu.Unlock()
		return nil, nil, false
	}

	warming.claimed = true
	done := warming.done
	needRefill := p.shouldRefillLocked()
	p.mu.Unlock()

	if needRefill {
		p.EnsureMinIdle(normPool, projID, cleanCwd)
	}

	select {
	case <-done:
		if warming.err == nil && warming.sessionID != "" && p.checkSessionLive(warming.sessionID, normPool, warming.poolGen) {
			p.mu.Lock()
			invalid := warming.poolGen <= p.invalidatedGen[normPool] || warming.evicted || p.shuttingDown || p.reloading || p.pausedReason != "" || warming.epoch != p.reloadEpoch
			wasEvicted := warming.evicted
			if !invalid {
				p.releaseResourceLocked(warming)
				p.inflightHits++
				p.mu.Unlock()
				meta := p.server.acpMgr.CachedSessionMeta(warming.sessionID)
				if meta == nil {
					meta = warming.meta
				}
				return meta, p.makeAbortCleanup(warming.sessionID), true
			}
			warming.evicted = true
			p.mu.Unlock()
			if !wasEvicted && !p.isSessionIDInUse(warming.sessionID) {
				p.closeAndRetireAsync(warming.sessionID)
			}
		} else if warming.err == nil && warming.sessionID != "" && !p.isSlotEvicted(warming) && !p.isSessionIDInUse(warming.sessionID) {
			p.closeAndRetireAsync(warming.sessionID)
		}
		p.mu.Lock()
		p.misses++
		needRefillAfter := p.shouldRefillLocked()
		p.mu.Unlock()
		if needRefillAfter {
			p.EnsureMinIdle(normPool, projID, cleanCwd)
		}
		return nil, nil, false

	case <-ctx.Done():
		var (
			cancelExcess context.CancelFunc
			discardID    string
		)
		p.mu.Lock()
		select {
		case <-done:
			sid := warming.sessionID
			gen := warming.poolGen
			canConsider := warming.err == nil && sid != "" && !warming.evicted &&
				!p.shuttingDown && !p.reloading && p.pausedReason == "" &&
				warming.epoch == p.reloadEpoch && p.unclaimedCountLocked() < p.hardCap &&
				!p.hasSessionIDLocked(sid)
			p.mu.Unlock()
			if canConsider && p.checkSessionLive(sid, normPool, gen) {
				p.mu.Lock()
				if !warming.evicted && warming.poolGen > p.invalidatedGen[normPool] && !p.shuttingDown && !p.reloading && p.pausedReason == "" &&
					warming.epoch == p.reloadEpoch && p.unclaimedCountLocked() < p.hardCap &&
					!p.hasSessionIDLocked(sid) {
					warming.claimed = false
					warming.state = warmStateReady
					p.slots = append(p.slots, warming)
					sid = ""
				}
				p.mu.Unlock()
			}
			if warming.err == nil && sid != "" {
				if !p.isSessionIDInUse(sid) {
					discardID = sid
				} else {
					p.mu.Lock()
					p.releaseResourceLocked(warming)
					p.mu.Unlock()
				}
			}
		default:
			if !warming.evicted && (warming.poolGen == 0 || warming.poolGen > p.invalidatedGen[normPool]) && !p.shuttingDown && !p.reloading && p.pausedReason == "" &&
				warming.epoch == p.reloadEpoch && p.unclaimedCountLocked() < p.hardCap {
				warming.claimed = false
			} else {
				warming.evicted = true
				p.removeSlotLocked(warming)
				cancelExcess = warming.cancel
			}
			p.mu.Unlock()
		}
		if cancelExcess != nil {
			cancelExcess()
		}
		if discardID != "" {
			p.closeAndRetireAsync(discardID)
		}
		return nil, nil, false
	}
}

// EnsureMinIdle spawns async refill slot(s) for (pool, projectID, cwd) only when unclaimedCount < min_idle.
func (p *warmPool) EnsureMinIdle(pool, projectID, cwd string) {
	if p == nil || !p.enabled {
		return
	}
	normPool := normalizeWarmPoolName(pool)
	rawCwd := strings.TrimSpace(cwd)
	if rawCwd == "" {
		return
	}
	cleanCwd, resolveErr := config.ResolveSafeWorkspacePath(rawCwd)
	if resolveErr != nil {
		return
	}
	cwdKey := normalizeCwdKey(cleanCwd)
	projID := canonicalWarmProjectID(projectID)

	p.mu.Lock()
	defer p.mu.Unlock()
	if !p.enabled || p.shuttingDown || p.reloading || p.pausedReason != "" || p.minIdle <= 0 || p.hardCap <= 0 {
		return
	}
	if normPool == acp.PoolStandard {
		p.lastStdProjectID = projID
		p.lastStdCwd = cleanCwd
	}
	target := min(p.minIdle, p.hardCap)
	now := p.now().UTC()
	for p.unclaimedCountLocked() < target {
		p.nextSlotID++
		sl := &warmSlot{
			id:         p.nextSlotID,
			pool:       normPool,
			projectID:  projID,
			cwd:        cleanCwd,
			cwdKey:     cwdKey,
			role:       warmRoleRefill,
			state:      warmStateWarming,
			epoch:      p.reloadEpoch,
			createdAt:  now,
			lastUsedAt: now,
		}
		p.spawnSlotLocked(sl)
	}
}

func (p *warmPool) spawnSlotLocked(sl *warmSlot) {
	slotCtx, cancel := context.WithTimeout(p.ctx, warmSessionTimeout)
	sl.cancel = cancel
	sl.done = make(chan struct{})
	p.slots = append(p.slots, sl)
	p.wg.Add(1)
	go p.runWarmSlot(slotCtx, sl)
}

func (p *warmPool) runWarmSlot(slotCtx context.Context, sl *warmSlot) {
	defer p.wg.Done()
	defer sl.cancel()

	if sl.projectID == warmNoProjectID {
		safeCwd, ok := isSafeDefaultWorkspacePath(sl.cwd)
		if !ok {
			p.failWarmSlot(sl, config.ErrForbiddenPath, false)
			return
		}
		if _, err := config.EnsureSafeWorkspaceDir(safeCwd); err != nil {
			p.failWarmSlot(sl, err, false)
			return
		}
	} else if !isValidAutoDiscoverDir(sl.cwd) {
		p.failWarmSlot(sl, os.ErrNotExist, false)
		return
	}

	if err := p.acquireResource(slotCtx, sl); err != nil {
		p.failWarmSlot(sl, err, false)
		return
	}
	endCreate := p.server.beginSessionCreate()
	meta, poolGen, err := p.server.acpMgr.NewSessionInPoolWithHooks(slotCtx, sl.pool, sl.cwd, nil, acp.SessionCreateHooks{
		Assigned: func(client *acp.RPCClient, gen uint64) bool {
			p.mu.Lock()
			defer p.mu.Unlock()
			sl.poolGen, sl.client = gen, client
			if resource := p.resources[sl]; resource != nil {
				resource.client, resource.gen = client, gen
			}
			return !sl.evicted && !p.shuttingDown && !p.reloading && p.pausedReason == "" && sl.epoch == p.reloadEpoch && gen > p.invalidatedGen[sl.pool]
		},
		Late: func(ctx context.Context, pool string, gen uint64, client *acp.RPCClient, sid string) {
			p.mu.Lock()
			if resource := p.resources[sl]; resource != nil {
				resource.sid = sid
			}
			p.mu.Unlock()
			p.server.disposeSession(ctx, sid, pool, gen, client, true)
		},
		Finished: func(client *acp.RPCClient, gen uint64, sid string, abandoned bool) {
			p.mu.Lock()
			if resource := p.resources[sl]; resource != nil {
				resource.sid = sid
			}
			if sid == "" || abandoned && (client == nil || client.IsClosed()) {
				p.releaseResourceLocked(sl)
			}
			p.mu.Unlock()
		},
	})
	endCreate()
	if err != nil {
		p.failWarmSlot(sl, err, acp.IsAuthRequiredError(err))
		return
	}

	if p.afterSessionNewFn != nil {
		p.afterSessionNewFn()
	}
	sid := meta.SessionID
	live := p.server.acpMgr.IsSessionLive(sid, sl.pool, poolGen)
	committed := p.server.isCommittedACPSession(sid)

	p.mu.Lock()
	dupInPool := p.hasSessionIDLocked(sid)
	isDup := dupInPool || committed
	sl.meta = meta
	sl.sessionID = sid
	sl.poolGen = poolGen

	if sl.claimed {
		p.removeSlotLocked(sl)
		valid := !sl.evicted && !p.shuttingDown && !p.reloading && p.pausedReason == "" && sl.epoch == p.reloadEpoch && sl.poolGen > p.invalidatedGen[sl.pool] && live && !committed
		if !valid {
			sl.err = context.Canceled
			if isDup {
				p.releaseResourceLocked(sl)
			}
			close(sl.done)
			p.mu.Unlock()
			if !isDup {
				p.closeAndRetireAsync(sid)
			}
			return
		}
		sl.state = warmStateReady
		close(sl.done)
		p.mu.Unlock()
		return
	}

	keep := !sl.evicted && !p.shuttingDown && !p.reloading && p.pausedReason == "" &&
		sl.epoch == p.reloadEpoch && sl.poolGen > p.invalidatedGen[sl.pool] && live && !isDup && p.unclaimedCountLocked() <= p.hardCap
	if keep {
		sl.state = warmStateReady
		close(sl.done)
		p.mu.Unlock()
		return
	}

	sl.err = context.Canceled
	p.removeSlotLocked(sl)
	if isDup {
		p.releaseResourceLocked(sl)
	}
	close(sl.done)
	p.mu.Unlock()
	if !isDup {
		p.closeAndRetireAsync(sid)
	}
}

func (p *warmPool) failWarmSlot(sl *warmSlot, err error, authRequired bool) {
	p.mu.Lock()
	sl.err = err
	p.removeSlotLocked(sl)
	close(sl.done)
	p.mu.Unlock()
	if authRequired {
		p.syncAuthFromManager()
	}
}

func (p *warmPool) makeAbortCleanup(sessionID string) func() {
	var once sync.Once
	client, gen, pool := p.sessionResourceOwner(sessionID)
	return func() {
		once.Do(func() {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			p.server.disposeSession(ctx, sessionID, pool, gen, client, true)
		})
	}
}

// BeginReload cancels in-flight warmups, bumps the reload epoch, and closes/retires ready unclaimed
// slots in parallel within a 2s bound before ACP pools are torn down for proxy reload.
func (p *warmPool) BeginReload(ctx context.Context) uint64 {
	if p == nil {
		return 0
	}
	p.mu.Lock()
	p.reloading = true
	p.reloadEpoch++
	epoch := p.reloadEpoch
	p.stopRecoveryLocked()
	cancels, readyIDs := p.drainAllSlotsLocked()
	p.mu.Unlock()

	p.closeAndRetireBatch(ctx, readyIDs)
	for _, c := range cancels {
		c()
	}
	return epoch
}

// FinishReload completes a proxy reload wave matching epoch and re-seeds, pauses, or starts backoff recovery.
func (p *warmPool) FinishReload(epoch uint64, startErr error) {
	if p == nil {
		return
	}
	p.mu.Lock()
	if p.reloadEpoch != epoch || p.shuttingDown {
		p.mu.Unlock()
		return
	}
	p.reloading = false
	enabled := p.enabled
	p.mu.Unlock()

	if !enabled {
		return
	}
	if startErr == nil {
		p.SeedStartup()
		return
	}
	if acp.IsAuthRequiredError(startErr) {
		p.syncAuthFromManager()
		return
	}
	p.startRecoveryLoop()
}

// InvalidatePool drops warming and ready slots associated with pool and generation (retiring ready IDs).
func (p *warmPool) InvalidatePool(pool string, generation uint64) {
	if p == nil || !isManagedWarmPool(pool) {
		return
	}
	cancels, readyIDs := p.invalidatePoolSlots(pool, generation)
	for _, c := range cancels {
		c()
	}
	for _, sid := range readyIDs {
		p.retireAsync(sid)
	}
}

func (p *warmPool) invalidatePoolSlots(pool string, generation uint64) ([]context.CancelFunc, []string) {
	if !isManagedWarmPool(pool) {
		return nil, nil
	}
	normPool := normalizeWarmPoolName(pool)
	p.mu.Lock()
	defer p.mu.Unlock()
	p.invalidatedGen[normPool] = max(p.invalidatedGen[normPool], generation)
	for sl, resource := range p.resources {
		if resource.pool == normPool && resource.gen <= generation && resource.client != nil && resource.client.IsClosed() {
			p.releaseResourceLocked(sl)
		}
	}
	kept := p.slots[:0]
	var (
		cancels  []context.CancelFunc
		readyIDs []string
	)
	for _, sl := range p.slots {
		if sl.pool == normPool && sl.poolGen != 0 && sl.poolGen <= generation {
			sl.evicted = true
			if sl.cancel != nil {
				cancels = append(cancels, sl.cancel)
			}
			if sl.state == warmStateReady && sl.sessionID != "" {
				readyIDs = append(readyIDs, sl.sessionID)
			}
			continue
		}
		kept = append(kept, sl)
	}
	for i := len(kept); i < len(p.slots); i++ {
		p.slots[i] = nil
	}
	p.slots = kept
	return cancels, readyIDs
}

func (p *warmPool) HandleUnexpectedExit(pool string, generation uint64) {
	if p == nil || !isManagedWarmPool(pool) {
		return
	}
	p.InvalidatePool(pool, generation)
	normPool := normalizeWarmPoolName(pool)

	p.mu.Lock()
	active := p.enabled && !p.shuttingDown && !p.reloading && p.pausedReason == ""
	needRefill := p.shouldRefillLocked()
	lastProj := p.lastStdProjectID
	lastCwd := p.lastStdCwd
	p.mu.Unlock()

	if !active {
		return
	}
	if normPool == acp.PoolStandard {
		if p.server.acpMgr.PoolGeneration(normPool) > generation && p.server.acpMgr.IsPoolReady(normPool) {
			return
		}
		p.startRecoveryLoop()
		return
	}
	if needRefill && p.server.acpMgr.IsPoolReady(acp.PoolStandard) {
		if lastCwd == "" {
			lastProj = warmNoProjectID
			p.server.cfgMu.RLock()
			rawDef := p.server.cfg.DefaultWorkspaceDir()
			p.server.cfgMu.RUnlock()
			safeDef, ok := isSafeDefaultWorkspacePath(rawDef)
			if !ok {
				return
			}
			lastCwd = safeDef
		}
		p.EnsureMinIdle(acp.PoolStandard, lastProj, lastCwd)
	}
}

func (p *warmPool) startRecoveryLoop() {
	if p == nil {
		return
	}
	p.mu.Lock()
	if !p.enabled || p.shuttingDown || p.reloading || p.pausedReason != "" {
		p.mu.Unlock()
		return
	}
	if p.recovering {
		p.recoveryPending = true
		p.mu.Unlock()
		return
	}
	p.recovering = true
	recGen, epoch, stopCh := p.recoveryGen, p.reloadEpoch, p.recoveryStopCh
	schedule := append([]time.Duration(nil), p.backoffSchedule...)
	if len(schedule) == 0 {
		schedule = append(schedule, defaultWarmBackoff...)
	}
	p.wg.Add(1)
	p.mu.Unlock()
	go func() {
		released := false
		defer func() {
			p.mu.Lock()
			if !released && p.recoveryGen == recGen {
				p.recovering = false
			}
			p.mu.Unlock()
			p.wg.Done()
		}()
		for attempt := 0; ; attempt++ {
			timer := time.NewTimer(schedule[min(attempt, len(schedule)-1)])
			select {
			case <-timer.C:
			case <-stopCh:
				timer.Stop()
				return
			case <-p.ctx.Done():
				timer.Stop()
				return
			}
			p.mu.Lock()
			active := p.recoveryGen == recGen && p.reloadEpoch == epoch && !p.shuttingDown && !p.reloading && p.pausedReason == ""
			if active {
				p.recoveryPending = false
			}
			p.mu.Unlock()
			if !active {
				return
			}
			var err error
			if !p.server.acpMgr.IsPoolReady(acp.PoolStandard) {
				ctx, cancel := context.WithTimeout(p.ctx, warmStartPoolTimeout)
				_, err = p.server.acpMgr.Start(ctx)
				cancel()
			}
			if err != nil {
				if acp.IsAuthRequiredError(err) {
					p.syncAuthFromManager()
					return
				}
				continue
			}
			p.SeedStartup()
			if p.beforeRecoveryReleaseFn != nil {
				p.beforeRecoveryReleaseFn()
			}
			p.mu.Lock()
			active = p.recoveryGen == recGen && p.reloadEpoch == epoch && !p.shuttingDown && !p.reloading && p.pausedReason == ""
			if active && p.recoveryPending {
				p.recoveryPending = false
				attempt = -1
				p.mu.Unlock()
				continue
			}
			if p.recoveryGen == recGen {
				p.recovering = false
			}
			released = true
			p.mu.Unlock()
			return
		}
	}()
}

// Pause halts warming, cancels in-flight warmups, and closes/retires ready unclaimed slots.
func (p *warmPool) Pause(reason string) {
	if p == nil {
		return
	}
	p.mu.Lock()
	p.pausedReason = reason
	p.stopRecoveryLocked()
	cancels, readyIDs := p.drainAllSlotsLocked()
	p.mu.Unlock()

	for _, c := range cancels {
		c()
	}
	for _, sid := range readyIDs {
		if !p.isSessionIDInUse(sid) {
			p.closeAndRetireAsync(sid)
		}
	}
}

// Resume clears pausedReason, resets backoff recovery, and re-seeds startup slots if idle count is 0.
// It reports whether a startup seed wave was initiated.
func (p *warmPool) Resume() bool {
	if p == nil {
		return false
	}
	p.mu.Lock()
	if p.pausedReason == "" {
		p.mu.Unlock()
		return false
	}
	p.pausedReason = ""
	p.stopRecoveryLocked()
	shouldSeed := p.enabled && !p.shuttingDown && !p.reloading && p.unclaimedCountLocked() == 0
	p.mu.Unlock()

	if shouldSeed {
		p.SeedStartup()
		return true
	}
	return false
}

// Shutdown cancels all warmups, closes/retires ready unclaimed slots in parallel (bounded by ctx/2s),
// and waits for all tracked warm pool goroutines to exit.
func (p *warmPool) Shutdown(ctx context.Context) {
	if p == nil {
		return
	}
	shutCtx, cancel := context.WithTimeout(ctx, warmBatchCloseTimeout)
	defer cancel()

	p.mu.Lock()
	already := p.shuttingDown
	var (
		cancels  []context.CancelFunc
		readyIDs []string
	)
	if !already {
		p.shuttingDown = true
		p.reloadEpoch++
		p.stopRecoveryLocked()
		cancels, readyIDs = p.drainAllSlotsLocked()
	}
	p.mu.Unlock()

	if !already {
		// Close and retire ready unclaimed warm sessions before cancelling in-flight warmups:
		// cancelling a concurrent session/new whose stdin write has not yet marked writeFinished
		// can trigger RPCClient.abortWrite() and close the shared pool client prematurely.
		p.closeAndRetireBatch(shutCtx, readyIDs)
		p.cancel()
		for _, c := range cancels {
			c()
		}
	}

	done := make(chan struct{})
	go func() {
		defer close(done)
		p.wg.Wait()
	}()
	select {
	case <-done:
		p.closeCancel()
	case <-shutCtx.Done():
		p.closeCancel()
		_ = p.server.acpMgr.Stop()
		<-done
	}
}

func (p *warmPool) drainAllSlotsLocked() ([]context.CancelFunc, []string) {
	var (
		cancels  []context.CancelFunc
		readyIDs []string
	)
	for _, sl := range p.slots {
		sl.evicted = true
		if sl.cancel != nil {
			cancels = append(cancels, sl.cancel)
		}
		if sl.state == warmStateReady && sl.sessionID != "" {
			readyIDs = append(readyIDs, sl.sessionID)
		}
	}
	p.slots = nil
	return cancels, readyIDs
}

func (p *warmPool) closeAndRetireBatch(ctx context.Context, sessionIDs []string) {
	batchCtx, cancel := context.WithTimeout(ctx, warmBatchCloseTimeout)
	defer cancel()
	var tasks []*disposalTask
	for _, sid := range sessionIDs {
		if sid == "" || p.isSessionIDInUse(sid) {
			continue
		}
		client, gen, pool := p.sessionResourceOwner(sid)
		tasks = append(tasks, p.server.startDisposal(batchCtx, sid, pool, gen, client, true))
	}
	for _, task := range tasks {
		select {
		case <-task.done:
		case <-batchCtx.Done():
			return
		}
	}
}

func (p *warmPool) closeAndRetireAsync(sid string) {
	if sid == "" || p.isSessionIDInUse(sid) {
		return
	}
	client, gen, pool := p.sessionResourceOwner(sid)
	ctx, cancel := context.WithTimeout(context.Background(), warmCloseTimeout)
	task := p.server.startDisposal(ctx, sid, pool, gen, client, true)
	// Cancellation is owned by the tracked cleanup job, not an untracked waiter.
	p.server.trackDisposalCancel(task, cancel)
}

func (p *warmPool) retireAsync(sid string) {
	if sid == "" || p.isSessionIDInUse(sid) {
		return
	}
	client, gen, pool := p.sessionResourceOwner(sid)
	ctx, cancel := context.WithTimeout(context.Background(), warmCloseTimeout)
	task := p.server.startDisposal(ctx, sid, pool, gen, client, false)
	p.server.trackDisposalCancel(task, cancel)
}

// Snapshot returns a sanitized copy of warm pool metrics and unclaimed slots for GET /api/v1/info.
func (p *warmPool) Snapshot() WarmPoolStatus {
	p.mu.Lock()
	defer p.mu.Unlock()
	slots := make([]WarmPoolSlotStatus, 0, len(p.slots))
	var readyCount, warmingCount int
	for _, sl := range p.slots {
		if sl.claimed || sl.evicted {
			continue
		}
		if sl.state == warmStateReady {
			readyCount++
		} else {
			warmingCount++
		}
		slots = append(slots, WarmPoolSlotStatus{
			Pool:       sl.pool,
			ProjectID:  sl.projectID,
			Role:       sl.role,
			State:      sl.state,
			CreatedAt:  sl.createdAt.UTC().Format(time.RFC3339Nano),
			LastUsedAt: sl.lastUsedAt.UTC().Format(time.RFC3339Nano),
		})
	}
	return WarmPoolStatus{
		Enabled:      p.enabled,
		InitialIdle:  p.initialIdle,
		MinIdle:      p.minIdle,
		MaxOverflow:  p.maxOverflow,
		HardCap:      p.hardCap,
		ReadyCount:   readyCount,
		WarmingCount: warmingCount,
		PausedReason: p.pausedReason,
		Hits:         p.hits,
		InflightHits: p.inflightHits,
		Misses:       p.misses,
		Evictions:    p.evictions,
		Slots:        slots,
	}
}
