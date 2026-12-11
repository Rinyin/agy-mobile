package acp

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sync/atomic"
)

type poolGeneration struct {
	pool       string
	generation uint64
}
type managerStatus struct {
	ready bool
	auth  string
	seq   uint64
}
type poolInitFlight struct {
	done        chan struct{}
	ctx         context.Context
	cancel      context.CancelFunc
	client      *RPCClient
	init        *InitializeResult
	err         error
	generation  uint64
	epoch       uint64
	exited      bool
	published   bool
	intentional atomic.Bool
}

func (m *PoolManager) closePools() error {
	pools := []*poolState{m.standard, m.sandbox}
	m.extraMu.Lock()
	for _, ps := range m.extraPools {
		pools = append(pools, ps)
	}
	m.extraMu.Unlock()
	var first error
	for _, ps := range pools {
		ps.mu.Lock()
		ps.epoch++
		cl := ps.client
		flight := ps.flight
		ps.client, ps.init = nil, nil
		ps.flight = nil
		if flight != nil {
			flight.intentional.Store(true)
			flight.cancel()
		}
		ps.mu.Unlock()
		if cl != nil {
			if err := cl.Close(); err != nil && first == nil {
				first = err
			}
		}
		if flight != nil {
			ps.mu.Lock()
			pending := flight.client
			ps.mu.Unlock()
			if pending != nil && pending != cl {
				_ = pending.Close()
			}
		}
	}
	return first
}

func (m *PoolManager) ensurePoolWithGen(ctx context.Context, pool string) (*RPCClient, *InitializeResult, uint64, error) {
	if err := ctx.Err(); err != nil {
		return nil, nil, 0, err
	}
	pool = m.normalizePool(pool)
	ps := m.getPoolState(pool)
	ps.mu.Lock()
	m.lifeMu.Lock()
	if m.closing {
		m.lifeMu.Unlock()
		ps.mu.Unlock()
		return nil, nil, 0, ErrClientClosed
	}
	if ps.client != nil && ps.client.Alive() {
		cl, init, gen := ps.client, ps.init, ps.generation
		m.lifeMu.Unlock()
		ps.mu.Unlock()
		return cl, init, gen, nil
	}
	f := ps.flight
	if f == nil || f.published {
		ps.generation++
		initCtx, cancel := context.WithTimeout(m.lifeCtx, timeoutInitialize)
		f = &poolInitFlight{done: make(chan struct{}), ctx: initCtx, cancel: cancel, generation: ps.generation, epoch: ps.epoch}
		ps.flight = f
		m.initWG.Add(1)
		go m.initializeFlight(ps, f)
	}
	m.lifeMu.Unlock()
	ps.mu.Unlock()
	select {
	case <-ctx.Done():
		return nil, nil, f.generation, ctx.Err()
	case <-f.done:
		return f.client, f.init, f.generation, f.err
	}
}

func (m *PoolManager) initializeFlight(ps *poolState, f *poolInitFlight) {
	defer m.initWG.Done()
	defer f.cancel()
	pool := ps.name
	opts := RPCOptions{Label: pool, Logger: m.logger, Dir: m.opts.DefaultCwd, Env: m.currentProxyEnv()}
	opts.OnNotify = func(method string, params json.RawMessage) {
		ps.mu.Lock()
		cl := f.client
		ps.mu.Unlock()
		m.handleClientNotification(pool, cl, f.generation, method, params)
	}
	opts.OnRequest = func(ctx context.Context, id json.RawMessage, method string, params json.RawMessage) (any, *RPCError) {
		ps.mu.Lock()
		cl := f.client
		ps.mu.Unlock()
		var parsed map[string]json.RawMessage
		_ = json.Unmarshal(params, &parsed)
		sid := extractString(parsed, "sessionId", "session_id")
		if !m.IsClientCurrent(pool, cl, f.generation, sid) {
			return map[string]any{"outcome": map[string]any{"outcome": "cancelled"}}, nil
		}
		return m.handleInboundRequest(ctx, pool, id, method, params)
	}
	opts.OnExit = func(err error) {
		ps.mu.Lock()
		f.exited = true
		published := f.published
		exitedClient := f.client
		current := ps.generation == f.generation && ps.client == exitedClient
		if current {
			ps.client, ps.init = nil, nil
		}
		ps.mu.Unlock()
		if exitedClient != nil {
			m.metaMu.Lock()
			for sid, cl := range m.activePool {
				if cl == exitedClient {
					delete(m.activePool, sid)
				}
			}
			for sid, cl := range m.sessionClients {
				if cl == exitedClient {
					delete(m.sessionClients, sid)
					delete(m.sessionGens, sid)
					delete(m.sessionPools, sid)
					delete(m.sessionMetas, sid)
					delete(m.sessionCommands, sid)
					delete(m.commandsRev, sid)
				}
			}
			delete(m.clientGenerations, exitedClient)
			for sid, cl := range m.forgottenSessions {
				if cl == exitedClient {
					delete(m.forgottenSessions, sid)
				}
			}
			m.metaMu.Unlock()
		}
		if current && pool == PoolStandard {
			m.updatePoolReadiness(ps, nil, f.generation, false)
		}
		if published && m.opts.OnPoolExit != nil {
			m.opts.OnPoolExit(pool, f.generation, f.intentional.Load())
		}
	}
	var cl *RPCClient
	var err error
	if err = f.ctx.Err(); err == nil {
		if m.opts.ProcessFactory != nil {
			cl, err = m.opts.ProcessFactory(pool, opts)
		} else {
			cl, err = m.spawnOfficialAgy(pool, opts)
		}
	}
	ps.mu.Lock()
	f.client = cl
	ps.mu.Unlock()
	var init InitializeResult
	if err == nil {
		params := InitializeParams{ProtocolVersion: ProtocolVer, ClientInfo: ClientInfo{Name: ClientName, Version: ClientVersion}, ClientCapabilities: map[string]any{}}
		err = cl.Call(f.ctx, "initialize", params, &init)
	}
	ps.mu.Lock()
	valid := ps.flight == f && ps.epoch == f.epoch && !f.exited && f.ctx.Err() == nil && cl != nil && cl.Alive()
	authEligible := ps.flight == f && ps.epoch == f.epoch && f.ctx.Err() == nil
	var dispatch bool
	if err == nil && valid {
		f.published = true
		f.init = &init
		ps.client, ps.init = cl, &init
		m.metaMu.Lock()
		m.clientGenerations[cl] = f.generation
		m.metaMu.Unlock()
		m.statusMu.Lock()
		if init.AgentInfo.Version != "" && (pool == PoolStandard || m.agyVersion == "") {
			m.agyVersion = init.AgentInfo.Version
		}
		if init.AgentInfo.Name != "" && (pool == PoolStandard || m.agentName == "") {
			m.agentName = init.AgentInfo.Name
		}
		if pool == PoolStandard {
			dispatch = m.enqueueStatusLocked(true, m.authStatus)
		}
		m.statusMu.Unlock()
	} else {
		if err == nil {
			err = ErrClientClosed
		} else if IsAuthRequiredError(err) && !errors.Is(err, ErrAuthRequired) {
			err = fmt.Errorf("%w: %v", ErrAuthRequired, err)
		}
		f.err = fmt.Errorf("acp %s initialize failed: %w", pool, err)
		if ps.flight == f {
			ps.flight = nil
		}
	}
	ps.mu.Unlock()
	if f.err != nil && IsAuthRequiredError(err) && authEligible {
		m.updateClientStatus(ps, nil, f.generation, false, AuthStatusUnauthenticated)
	}
	if f.err != nil && cl != nil {
		f.intentional.Store(true)
		_ = cl.Close()
	}
	close(f.done)
	if dispatch {
		m.drainStatuses()
	}
}

func (m *PoolManager) PoolClient(pool string) (*RPCClient, uint64) {
	ps := m.getPoolState(pool)
	ps.mu.Lock()
	defer ps.mu.Unlock()
	return ps.client, ps.generation
}

func (m *PoolManager) SessionOwner(sid string) (*RPCClient, uint64, string) {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	return m.sessionClients[sid], m.sessionGens[sid], m.sessionPools[sid]
}

func (m *PoolManager) ForgetSession(sid string, expectedClient *RPCClient, expectedGen uint64) {
	m.metaMu.Lock()
	defer m.metaMu.Unlock()
	if m.sessionClients[sid] != expectedClient || m.sessionGens[sid] != expectedGen {
		return
	}
	delete(m.activePool, sid)
	delete(m.sessionMetas, sid)
	delete(m.sessionCommands, sid)
	delete(m.sessionPools, sid)
	delete(m.sessionClients, sid)
	delete(m.sessionGens, sid)
	delete(m.commandsRev, sid)
	m.forgottenSessions[sid] = expectedClient
}

func (m *PoolManager) IsClientCurrent(pool string, cl *RPCClient, gen uint64, sid string) bool {
	if cl == nil {
		return false
	}
	ps := m.getPoolState(pool)
	ps.mu.Lock()
	defer ps.mu.Unlock()
	if ps.client != cl || ps.generation != gen || !cl.Alive() {
		return false
	}
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	if forgotten := m.forgottenSessions[sid]; forgotten != nil && forgotten == cl {
		return false
	}
	owner := m.activePool[sid]
	return owner == nil || owner == cl
}

func (m *PoolManager) handleClientNotification(pool string, cl *RPCClient, gen uint64, method string, params json.RawMessage) {
	if method != "session/update" || cl == nil {
		return
	}
	norm, ok := NormalizeSessionUpdate(params)
	if !ok {
		return
	}
	ps := m.getPoolState(pool)
	ps.mu.Lock()
	if ps.client != cl || ps.generation != gen || !cl.Alive() {
		ps.mu.Unlock()
		return
	}
	m.metaMu.Lock()
	if forgotten := m.forgottenSessions[norm.SessionID]; forgotten != nil && forgotten == cl {
		m.metaMu.Unlock()
		ps.mu.Unlock()
		return
	}
	if owner := m.activePool[norm.SessionID]; owner != nil && owner != cl {
		m.metaMu.Unlock()
		ps.mu.Unlock()
		return
	}
	if norm.SessionID != "" {
		m.sessionClients[norm.SessionID], m.sessionGens[norm.SessionID] = cl, gen
		m.sessionPools[norm.SessionID] = m.normalizePool(pool)
	}
	if norm.HasConfigDelta && norm.SessionID != "" {
		sm := m.sessionMetas[norm.SessionID]
		if sm == nil {
			sm = &SessionMeta{SessionID: norm.SessionID}
			m.sessionMetas[norm.SessionID] = sm
		}
		if len(norm.ConfigOptions) > 0 {
			sm.ConfigOptions = cloneConfigOptions(norm.ConfigOptions)
		}
		if norm.ModelValue != "" {
			sm.CurrentModel = norm.ModelValue
		}
		if norm.ThinkingValue != "" {
			sm.CurrentThinkingLevel = norm.ThinkingValue
		}
		if norm.CurrentModeID != "" {
			sm.CurrentModeID = norm.CurrentModeID
		}
	}
	if norm.Kind == "available_commands" && norm.SessionID != "" {
		cmds := cloneAvailableCommands(norm.AvailableCommands)
		m.sessionCommands[norm.SessionID] = cmds
		m.commandsRev[norm.SessionID]++
		norm.CommandsRev = m.commandsRev[norm.SessionID]
		if sm := m.sessionMetas[norm.SessionID]; sm != nil {
			sm.AvailableCommands = cloneAvailableCommands(cmds)
		}
	}
	m.metaMu.Unlock()
	ps.mu.Unlock()
	norm.OriginClient, norm.PoolGeneration = cl, gen
	if m.opts.OnUpdate != nil {
		m.opts.OnUpdate(pool, norm)
	}
}

func (m *PoolManager) CachedAvailableCommandsWithRev(sid string) ([]AvailableCommand, uint64) {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	cmds := cloneAvailableCommands(m.sessionCommands[sid])
	if cmds == nil {
		cmds = []AvailableCommand{}
	}
	return cmds, m.commandsRev[sid]
}

func (m *PoolManager) hasUnresolvedCreatesLocked(pool string) bool {
	for key, count := range m.unresolvedCreates {
		if key.pool == pool && count > 0 {
			return true
		}
	}
	return false
}

func (m *PoolManager) HasUnresolvedCreates(pool string) bool {
	pool = m.normalizePool(pool)
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	return m.hasUnresolvedCreatesLocked(pool)
}

func (m *PoolManager) HasAnyUnresolvedCreates() bool {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	for _, count := range m.unresolvedCreates {
		if count > 0 {
			return true
		}
	}
	return false
}

func (m *PoolManager) IsDiscoveryQuarantined(pool string) bool {
	pool = m.normalizePool(pool)
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	return m.quarantinedPools[pool] || m.hasUnresolvedCreatesLocked(pool)
}

func (m *PoolManager) QuarantineDiscoveryPool(pool string) {
	pool = m.normalizePool(pool)
	m.metaMu.Lock()
	fresh := !m.quarantinedPools[pool]
	m.quarantinedPools[pool] = true
	m.quarantineEpochs[pool]++
	m.metaMu.Unlock()
	if fresh && m.opts.OnDiscoveryQuarantine != nil {
		m.opts.OnDiscoveryQuarantine(pool)
	}
}

// RestoreQuarantinedPool hydrates a persisted pool quarantine during startup without firing persistence callbacks.
func (m *PoolManager) RestoreQuarantinedPool(pool string) {
	pool = m.normalizePool(pool)
	m.metaMu.Lock()
	m.quarantinedPools[pool] = true
	m.quarantineEpochs[pool]++
	m.metaMu.Unlock()
}

// SnapshotPermanentQuarantines returns epoch snapshots for persistently quarantined pools with no unresolved creates.
func (m *PoolManager) SnapshotPermanentQuarantines() map[string]uint64 {
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	if len(m.quarantinedPools) == 0 {
		return nil
	}
	var out map[string]uint64
	for pool, active := range m.quarantinedPools {
		if !active || m.hasUnresolvedCreatesLocked(pool) {
			continue
		}
		if out == nil {
			out = make(map[string]uint64, len(m.quarantinedPools))
		}
		out[pool] = m.quarantineEpochs[pool]
	}
	return out
}

func (m *PoolManager) PermanentQuarantineEpoch(pool string) (uint64, bool) {
	pool = m.normalizePool(pool)
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	if !m.quarantinedPools[pool] {
		return 0, false
	}
	return m.quarantineEpochs[pool], true
}

// ClearDiscoveryQuarantine removes a persistent pool quarantine only if its epoch still matches
// and no unresolved session/new requests remain for that pool.
func (m *PoolManager) ClearDiscoveryQuarantine(pool string, expectedEpoch uint64) bool {
	pool = m.normalizePool(pool)
	m.metaMu.Lock()
	defer m.metaMu.Unlock()
	if !m.quarantinedPools[pool] || m.quarantineEpochs[pool] != expectedEpoch || m.hasUnresolvedCreatesLocked(pool) {
		return false
	}
	delete(m.quarantinedPools, pool)
	return true
}

// PublishStatus enqueues a status transition through PoolManager's serialized, sequenced status queue.
func (m *PoolManager) PublishStatus(ready bool, auth string) {
	m.updateStatus(ready, auth)
}

func (m *PoolManager) AuthStatusWithSeq() (string, uint64) {
	m.statusMu.RLock()
	defer m.statusMu.RUnlock()
	return m.authStatus, m.statusSeq
}

// Registration occurs under statusMu; one synchronous drainer owns callbacks.
// No callback runs under statusMu and no permanent dispatch goroutine is needed.
func (m *PoolManager) enqueueStatusLocked(ready bool, auth string) bool {
	if m.agyReady == ready && m.authStatus == auth {
		return false
	}
	m.agyReady, m.authStatus = ready, auth
	m.statusSeq++
	m.statusQueue = append(m.statusQueue, managerStatus{ready, auth, m.statusSeq})
	if m.statusDispatching {
		return false
	}
	m.statusDispatching = true
	return true
}

func (m *PoolManager) drainStatuses() {
	for {
		m.statusMu.Lock()
		if len(m.statusQueue) == 0 {
			m.statusDispatching = false
			m.statusMu.Unlock()
			return
		}
		status := m.statusQueue[0]
		m.statusQueue[0] = managerStatus{}
		m.statusQueue = m.statusQueue[1:]
		if len(m.statusQueue) == 0 {
			m.statusQueue = nil
		}
		m.statusMu.Unlock()
		if m.opts.OnServerStatusSeq != nil {
			m.opts.OnServerStatusSeq(status.ready, status.auth, status.seq)
		} else if m.opts.OnServerStatus != nil {
			m.opts.OnServerStatus(status.ready, status.auth)
		}
	}
}

func (m *PoolManager) updateStatus(ready bool, auth string) {
	m.statusMu.Lock()
	dispatch := m.enqueueStatusLocked(ready, auth)
	m.statusMu.Unlock()
	if dispatch {
		m.drainStatuses()
	}
}

func (m *PoolManager) updateClientStatus(ps *poolState, cl *RPCClient, gen uint64, ready bool, auth string) {
	ps.mu.Lock()
	if ps.generation != gen || ps.client != cl {
		ps.mu.Unlock()
		return
	}
	m.statusMu.Lock()
	dispatch := m.enqueueStatusLocked(ready, auth)
	m.statusMu.Unlock()
	ps.mu.Unlock()
	if dispatch {
		m.drainStatuses()
	}
}

func (m *PoolManager) markClientAuthenticated(cl *RPCClient, pool string, gen uint64) {
	if cl != nil && cl.Alive() {
		m.updateClientStatus(m.getPoolState(pool), cl, gen, true, AuthStatusAuthenticated)
	}
}

func (m *PoolManager) classifyClientRPCError(cl *RPCClient, pool string, gen uint64, err error) error {
	if IsAuthRequiredError(err) {
		m.updateClientStatus(m.getPoolState(pool), cl, gen, cl != nil && cl.Alive(), AuthStatusUnauthenticated)
		return fmt.Errorf("%w: %v", ErrAuthRequired, err)
	}
	return err
}

func (m *PoolManager) StatusWithSeq() (bool, string, uint64) {
	m.statusMu.RLock()
	defer m.statusMu.RUnlock()
	return m.agyReady, m.authStatus, m.statusSeq
}

func (m *PoolManager) IsDiscoveryPermanentlyQuarantined(pool string) bool {
	pool = m.normalizePool(pool)
	m.metaMu.RLock()
	defer m.metaMu.RUnlock()
	return m.quarantinedPools[pool]
}

func (m *PoolManager) classifyRPCErrorForClient(cl *RPCClient, err error) error {
	m.metaMu.RLock()
	gen := m.clientGenerations[cl]
	m.metaMu.RUnlock()
	return m.classifyClientRPCError(cl, cl.label, gen, err)
}
func (m *PoolManager) markAuthenticatedForClient(cl *RPCClient) {
	m.metaMu.RLock()
	gen := m.clientGenerations[cl]
	m.metaMu.RUnlock()
	m.markClientAuthenticated(cl, cl.label, gen)
}

func (m *PoolManager) updatePoolReadiness(ps *poolState, cl *RPCClient, gen uint64, ready bool) {
	ps.mu.Lock()
	if ps.generation != gen || ps.client != cl {
		ps.mu.Unlock()
		return
	}
	m.statusMu.Lock()
	dispatch := m.enqueueStatusLocked(ready, m.authStatus)
	m.statusMu.Unlock()
	ps.mu.Unlock()
	if dispatch {
		m.drainStatuses()
	}
}
