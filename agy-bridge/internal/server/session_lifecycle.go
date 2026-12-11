package server

import (
	"context"
	"net/http"
	"strings"
	"sync"
	"time"

	"agy-bridge/internal/acp"
)

type sessionOperations struct {
	shared    int
	exclusive bool
}

// A rewind owns the session while it replaces the backing ACP session and history.
// Shared operations can still take the existing concurrent prompt and queue paths.
func (s *Server) beginSessionOperation(w http.ResponseWriter, sessionID string, exclusive bool) (func(), bool) {
	s.sessionOpsMu.Lock()
	state := s.sessionOps[sessionID]
	if state != nil && (state.exclusive || exclusive) {
		s.sessionOpsMu.Unlock()
		writeError(w, http.StatusConflict, CodeSessionBusy, "another operation is changing this session")
		return nil, false
	}
	if state == nil {
		state = &sessionOperations{}
		if s.sessionOps == nil {
			s.sessionOps = make(map[string]*sessionOperations)
		}
		s.sessionOps[sessionID] = state
	}
	if exclusive {
		state.exclusive = true
	} else {
		state.shared++
	}
	s.sessionOpsMu.Unlock()

	return func() {
		s.sessionOpsMu.Lock()
		if exclusive {
			state.exclusive = false
		} else {
			state.shared--
		}
		if state.shared == 0 && !state.exclusive {
			delete(s.sessionOps, sessionID)
		}
		s.sessionOpsMu.Unlock()
	}, true
}

// Hold the read lock while applying an ACP update or registering its permission request.
// Rewind changes the backing and transcript together under the corresponding write lock.
// Unassigned warm sessions and unknown sessions emitting updates while a session/new RPC is
// in flight are suppressed so they never persist orphan events or broadcast over WebSocket.
func (s *Server) beginACPWrite(acpID string) (func(), bool) {
	return s.beginACPWriteInPool(acpID, acp.PoolStandard)
}

func (s *Server) beginACPWriteInPool(acpID, pool string) (func(), bool) {
	sid := strings.TrimSpace(acpID)
	checkedStore := false
	for {
		s.acpRewindMu.RLock()
		s.acpAliasMu.RLock()
		_, retired := s.retiredACPIDs[sid]
		_, warm := s.warmACPIDs[sid]
		_, committed := s.committedACPIDs[sid]
		_, aliased := s.acpToLogical[sid]
		inFlight := s.inFlightSessionCreates > 0 || s.acpMgr.IsDiscoveryQuarantined(pool)
		s.acpAliasMu.RUnlock()
		if retired || warm {
			s.acpRewindMu.RUnlock()
			return nil, false
		}
		if sid != "" && inFlight && !committed && !aliased && !checkedStore {
			s.acpRewindMu.RUnlock()
			checkedStore = true
			if !s.sessionExistsInStore(sid) {
				return nil, false
			}
			continue
		}
		released := false
		return func() {
			if !released {
				released = true
				s.acpRewindMu.RUnlock()
			}
		}, true
	}
}

func (s *Server) sessionExistsInStore(sessionID string) bool {
	if s.store == nil || sessionID == "" {
		return false
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	sess, err := s.store.GetSession(ctx, sessionID)
	if err == nil && sess != nil {
		s.markACPSessionCommitted(sessionID, effectiveACPSessionID(sess))
		return true
	}
	return false
}

func (s *Server) beginSessionCreate() func() {
	s.acpAliasMu.Lock()
	s.inFlightSessionCreates++
	s.sessionCreateEpoch++
	s.acpAliasMu.Unlock()

	var once sync.Once
	return func() {
		once.Do(func() {
			s.acpAliasMu.Lock()
			if s.inFlightSessionCreates > 0 {
				s.inFlightSessionCreates--
			}
			s.sessionCreateEpoch++
			epoch := s.sessionCreateEpoch
			triggerSync := s.inFlightSessionCreates == 0 && s.syncDeferredAfterCreate && s.lastDeferredSyncEpoch != epoch && !s.shuttingDown.Load()
			if triggerSync {
				s.syncDeferredAfterCreate = false
				s.lastDeferredSyncEpoch = epoch
			}
			s.acpAliasMu.Unlock()
			if triggerSync {
				s.launchDeferredSessionSync()
			}
		})
	}
}

func (s *Server) sessionCreateSnapshot() (inFlight int, epoch uint64) {
	s.acpAliasMu.RLock()
	inFlight = s.inFlightSessionCreates
	epoch = s.sessionCreateEpoch
	s.acpAliasMu.RUnlock()
	return inFlight, epoch
}

func (s *Server) scheduleSyncAfterSessionCreate(observedEpoch uint64) {
	s.acpAliasMu.Lock()
	if s.shuttingDown.Load() {
		s.acpAliasMu.Unlock()
		return
	}
	if s.inFlightSessionCreates > 0 || (s.acpMgr != nil && s.acpMgr.HasAnyUnresolvedCreates()) {
		s.syncDeferredAfterCreate = true
		s.acpAliasMu.Unlock()
		return
	}
	triggerNow := s.lastDeferredSyncEpoch != observedEpoch
	if triggerNow {
		s.lastDeferredSyncEpoch = observedEpoch
	}
	s.acpAliasMu.Unlock()
	if triggerNow {
		s.launchDeferredSessionSync()
	}
}

func (s *Server) launchDeferredSessionSync() {
	if s.shuttingDown.Load() {
		return
	}
	go func() {
		ctx, cancel := context.WithTimeout(s.rootCtx, 45*time.Second)
		defer cancel()
		_ = s.syncSessionsFromACP(ctx, true)
	}()
}

// onACPSessionCreated immediately guards newly returned ACP session IDs in warmACPIDs
// before NewSessionInPoolWithGen returns, skipping IDs already owned by a committed session.
func (s *Server) onACPSessionCreated(sessionID string) {
	sid := strings.TrimSpace(sessionID)
	if sid == "" {
		return
	}
	s.acpAliasMu.Lock()
	_, committed := s.committedACPIDs[sid]
	_, aliased := s.acpToLogical[sid]
	_, retired := s.retiredACPIDs[sid]
	_, ephemeral := s.ephemeralACP[sid]
	if !committed && !aliased && !retired && !ephemeral {
		s.warmACPIDs[sid] = struct{}{}
	}
	s.acpAliasMu.Unlock()
}

func (s *Server) markACPSessionCommitted(ids ...string) {
	s.acpAliasMu.Lock()
	for _, raw := range ids {
		id := strings.TrimSpace(raw)
		if id == "" {
			continue
		}
		delete(s.warmACPIDs, id)
		s.committedACPIDs[id] = struct{}{}
	}
	s.acpAliasMu.Unlock()
}

func (s *Server) isCommittedACPSession(acpID string) bool {
	sid := strings.TrimSpace(acpID)
	if sid == "" {
		return false
	}
	s.acpAliasMu.RLock()
	_, committed := s.committedACPIDs[sid]
	_, aliased := s.acpToLogical[sid]
	s.acpAliasMu.RUnlock()
	return committed || aliased
}

func (s *Server) isRetiredACPSession(acpID string) bool {
	sid := strings.TrimSpace(acpID)
	if sid == "" {
		return false
	}
	s.acpAliasMu.RLock()
	_, retired := s.retiredACPIDs[sid]
	s.acpAliasMu.RUnlock()
	return retired
}

// retireWarmACPSession marks an unused/evicted warm ACP session retired both in memory and
// in SQLite (when available), never disturbing an ID already owned by a committed session.
func (s *Server) retireWarmACPSession(acpID string) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	_, _ = s.retireWarmACPSessionCtx(ctx, acpID)
}

// markRetiredACPSession is called while the caller holds acpRewindMu for writing.
func (s *Server) markRetiredACPSession(acpID string) {
	if acpID == "" {
		return
	}
	s.acpAliasMu.Lock()
	delete(s.acpToLogical, acpID)
	delete(s.warmACPIDs, acpID)
	delete(s.committedACPIDs, acpID)
	s.retiredACPIDs[acpID] = struct{}{}
	s.acpAliasMu.Unlock()
}

func (s *Server) restoreRetiredACPSessions(ctx context.Context) {
	ids, err := s.store.ListRetiredACPSessions(ctx)
	if err != nil {
		s.logger.Warn("failed to restore retired ACP sessions", "err", err)
		return
	}
	s.acpRewindMu.Lock()
	defer s.acpRewindMu.Unlock()
	for _, id := range ids {
		s.markRetiredACPSession(id)
	}
}
