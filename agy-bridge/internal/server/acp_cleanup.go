package server

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"

	"agy-bridge/internal/acp"
)

type disposalKey struct {
	sid    string
	client *acp.RPCClient
	gen    uint64
}
type disposalTask struct {
	done     chan struct{}
	acquired bool
	disposed bool
	closeErr error
	finished bool
	cancels  []context.CancelFunc
}

func isTerminalCloseRPCError(err error) bool {
	var rpcErr *acp.RPCError
	if !errors.As(err, &rpcErr) || rpcErr == nil {
		return false
	}
	// -32601 (Method not found): upstream runtime does not support session/close.
	if rpcErr.Code == -32601 {
		return true
	}
	msg := strings.ToLower(strings.TrimSpace(rpcErr.Message))
	return strings.Contains(msg, "not found") ||
		strings.Contains(msg, "unknown session") ||
		strings.Contains(msg, "does not exist") ||
		strings.Contains(msg, "already closed") ||
		strings.Contains(msg, "no such session")
}
type emittedCommands struct {
	backing  string
	client   *acp.RPCClient
	gen, rev uint64
}

func (s *Server) admitSessionCreate(ctx context.Context) (context.Context, func(), bool) {
	s.createOpsMu.Lock()
	if s.createOpsClosed {
		s.createOpsMu.Unlock()
		return ctx, nil, false
	}
	s.createOpsWG.Add(1)
	s.createOpsMu.Unlock()
	opCtx, cancel := context.WithCancel(ctx)
	stop := context.AfterFunc(s.rootCtx, cancel)
	var once sync.Once
	return opCtx, func() { once.Do(func() { stop(); cancel(); s.createOpsWG.Done() }) }, true
}

func (s *Server) markWarmRetiredCtx(ctx context.Context, sid string) (bool, error) {
	sid = strings.TrimSpace(sid)
	if sid == "" {
		return false, nil
	}
	for !s.acpRewindMu.TryLock() {
		timer := time.NewTimer(time.Millisecond)
		select {
		case <-ctx.Done():
			timer.Stop()
			return false, ctx.Err()
		case <-timer.C:
		}
	}
	s.acpAliasMu.Lock()
	_, committed := s.committedACPIDs[sid]
	_, aliased := s.acpToLogical[sid]
	if committed || aliased {
		s.acpAliasMu.Unlock()
		s.acpRewindMu.Unlock()
		return false, nil
	}
	delete(s.warmACPIDs, sid)
	s.retiredACPIDs[sid] = struct{}{}
	s.acpAliasMu.Unlock()
	s.commandsMu.Lock()
	for logical, entry := range s.lastEmittedCommands {
		if logical == sid || entry.backing == sid {
			delete(s.lastEmittedCommands, logical)
		}
	}
	s.commandsMu.Unlock()
	s.acpRewindMu.Unlock()
	return true, nil
}

func (s *Server) writeRetire(ctx context.Context, sid string) error {
	if s.store == nil {
		return nil
	}
	err := s.store.RetireACPSession(ctx, sid)
	s.cleanupMu.Lock()
	if err == nil {
		delete(s.pendingRetireIDs, sid)
	} else {
		s.pendingRetireIDs[sid] = struct{}{}
	}
	s.cleanupMu.Unlock()
	if err != nil {
		s.logger.Warn("persist ACP retirement failed", "session_id", sid, "err", err)
	}
	return err
}

func (s *Server) retireWarmACPSessionCtx(ctx context.Context, sid string) (bool, error) {
	acquired, err := s.markWarmRetiredCtx(ctx, sid)
	if err != nil || !acquired {
		return acquired, err
	}
	s.flushPendingRetires(ctx)
	return true, s.writeRetire(ctx, strings.TrimSpace(sid))
}

// startDisposal is the single ownership handoff. All jobs are admitted before
// cleanupSealed; shutdown seals only after HTTP, warm and manager producers end.
func (s *Server) startDisposal(ctx context.Context, sid, pool string, gen uint64, client *acp.RPCClient, closeUpstream bool) *disposalTask {
	key := disposalKey{strings.TrimSpace(sid), client, gen}
	s.cleanupMu.Lock()
	if task := s.disposals[key]; task != nil {
		s.cleanupMu.Unlock()
		return task
	}
	task := &disposalTask{done: make(chan struct{})}
	s.disposals[key] = task
	sealed := s.cleanupSealed
	if !sealed {
		s.cleanupWG.Add(1)
	}
	s.cleanupMu.Unlock()
	// The tracked job establishes the memory fence before both I/O operations.
	run := func() {
		defer func() {
			s.cleanupMu.Lock()
			task.finished = true
			cancels := task.cancels
			task.cancels = nil
			_, pendingRetire := s.pendingRetireIDs[key.sid]
			if s.disposals[key] == task && !pendingRetire && (task.disposed || client == nil || client.IsClosed()) {
				delete(s.disposals, key)
			}
			s.cleanupMu.Unlock()
			for _, cancel := range cancels {
				cancel()
			}
			close(task.done)
			if !sealed {
				s.cleanupWG.Done()
			}
		}()
		var markErr error
		task.acquired, markErr = s.markWarmRetiredCtx(ctx, key.sid)
		if markErr != nil {
			finishCtx, finishCancel := context.WithTimeout(context.Background(), warmCloseTimeout)
			task.acquired, markErr = s.markWarmRetiredCtx(finishCtx, key.sid)
			finishCancel()
		}
		if markErr != nil {
			s.logger.Error("could not establish ACP retirement fence", "session_id", key.sid, "err", markErr)
		}
		if !task.acquired {
			if markErr == nil && s.warmPool != nil {
				s.warmPool.releaseSessionResource(key.sid, client, gen)
			}
			return
		}
		var pair sync.WaitGroup
		pair.Add(2)
		go func() { defer pair.Done(); _ = s.writeRetire(ctx, key.sid) }()
		go func() {
			defer pair.Done()
			if closeUpstream {
				task.closeErr = s.acpMgr.CloseSessionOnClient(ctx, client, key.sid)
			}
		}()
		pair.Wait()
		// A batch timeout transfers close responsibility to this tracked job.
		if closeUpstream && task.closeErr != nil && client != nil && client.Alive() && (errors.Is(task.closeErr, context.DeadlineExceeded) || errors.Is(task.closeErr, context.Canceled)) {
			retryCtx, cancel := context.WithTimeout(context.Background(), warmCloseTimeout)
			task.closeErr = s.acpMgr.CloseSessionOnClient(retryCtx, client, key.sid)
			cancel()
		}
		if task.closeErr != nil {
			s.logger.Warn("close retired ACP session failed", "pool", pool, "generation", gen, "err", task.closeErr)
		}
		disposed := (closeUpstream && (task.closeErr == nil || isTerminalCloseRPCError(task.closeErr))) || client == nil || client.IsClosed()
		task.disposed = disposed
		if disposed {
			s.acpMgr.ForgetSession(key.sid, client, gen)
			if s.warmPool != nil {
				s.warmPool.releaseSessionResource(key.sid, client, gen)
			}
		}
	}
	if sealed {
		run()
	} else {
		go run()
	}
	return task
}

func (s *Server) disposeSession(ctx context.Context, sid, pool string, gen uint64, client *acp.RPCClient, closeUpstream bool) bool {
	task := s.startDisposal(ctx, sid, pool, gen, client, closeUpstream)
	select {
	case <-task.done:
		return task.acquired
	case <-ctx.Done():
		return false
	}
}

func (s *Server) flushPendingRetires(ctx context.Context) {
	if s.store == nil {
		return
	}
	s.cleanupMu.Lock()
	ids := make([]string, 0, len(s.pendingRetireIDs))
	for sid := range s.pendingRetireIDs {
		ids = append(ids, sid)
	}
	pools := make([]string, 0, len(s.pendingQuarantinePools))
	for pool := range s.pendingQuarantinePools {
		pools = append(pools, pool)
	}
	s.cleanupMu.Unlock()
	for _, sid := range ids {
		if ctx.Err() != nil {
			return
		}
		_ = s.writeRetire(ctx, sid)
	}
	for _, pool := range pools {
		if ctx.Err() != nil {
			return
		}
		err := s.store.RecordACPDiscoveryQuarantine(ctx, pool)
		if err == nil {
			s.cleanupMu.Lock()
			delete(s.pendingQuarantinePools, pool)
			s.cleanupMu.Unlock()
		}
	}
}

func (s *Server) onDiscoveryQuarantine(pool string) {
	s.cleanupMu.Lock()
	s.pendingQuarantinePools[pool] = struct{}{}
	s.cleanupMu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	s.flushPendingRetires(ctx)
}

func (s *Server) onCreatesSettled(pool string) {
	if s.shuttingDown.Load() || s.acpMgr == nil || s.acpMgr.IsDiscoveryQuarantined(pool) {
		return
	}
	s.acpAliasMu.Lock()
	pending := s.syncDeferredAfterCreate && s.inFlightSessionCreates == 0
	if pending {
		s.syncDeferredAfterCreate = false
	}
	s.acpAliasMu.Unlock()
	if pending {
		s.launchDeferredSessionSync()
	}
}

func (s *Server) onLateSessionCreated(ctx context.Context, pool string, gen uint64, client *acp.RPCClient, sid string) {
	s.disposeSession(ctx, sid, pool, gen, client, true)
}

func (s *Server) onACPServerStatusSeq(ready bool, auth string, seq uint64) {
	s.applyServerStatusSeq(ready, auth, seq)
}

func (s *Server) applyServerStatusSeq(ready bool, auth string, seq uint64) bool {
	s.statusDeliveryMu.Lock()
	defer s.statusDeliveryMu.Unlock()
	if seq <= s.lastStatusSeq || s.shuttingDown.Load() {
		return false
	}
	s.lastStatusSeq = seq
	resumed := false
	if s.warmPool != nil {
		resumed = s.warmPool.applyAuthStatus(auth, seq)
	}
	s.emitEvent("", "server.status", map[string]any{"agy_ready": ready, "auth_status": auth})
	return resumed
}

// eventMu guards both the revision ledger and the durable/live publication.
func (s *Server) publishCommands(logical, backing string, client *acp.RPCClient, gen uint64, cmds []acp.AvailableCommand, rev uint64) {
	s.eventMu.Lock()
	defer s.eventMu.Unlock()
	if s.shuttingDown.Load() {
		return
	}
	s.commandsMu.Lock()
	previous, exists := s.lastEmittedCommands[logical]
	s.commandsMu.Unlock()
	if rev > 0 && exists && previous.backing == backing && previous.client == client && previous.gen == gen && rev <= previous.rev {
		return
	}
	if rev == 0 && len(cmds) == 0 {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ev, err := s.store.AppendEvent(ctx, logical, "session.update", map[string]any{"kind": "available_commands", "commands": cmds})
	if err != nil {
		s.logger.Error("publish ACP commands failed", "err", err)
		return
	}
	s.commandsMu.Lock()
	s.lastEmittedCommands[logical] = emittedCommands{backing, client, gen, rev}
	s.commandsMu.Unlock()
	s.hub.Broadcast(ev)
}

func (s *Server) replaySessionCommands(logical, backing string) []acp.AvailableCommand {
	cmds, rev := s.acpMgr.CachedAvailableCommandsWithRev(backing)
	client, gen, _ := s.acpMgr.SessionOwner(backing)
	s.publishCommands(logical, backing, client, gen, cmds, rev)
	return cmds
}

func (s *Server) rejectRetiredCreate(sid string) error {
	s.acpAliasMu.RLock()
	_, retired := s.retiredACPIDs[sid]
	s.acpAliasMu.RUnlock()
	if retired {
		return fmt.Errorf("ACP session was retired before commit")
	}
	return nil
}

func (s *Server) trackDisposalCancel(task *disposalTask, cancel context.CancelFunc) {
	s.cleanupMu.Lock()
	if task.finished {
		s.cleanupMu.Unlock()
		cancel()
		return
	}
	task.cancels = append(task.cancels, cancel)
	s.cleanupMu.Unlock()
}
