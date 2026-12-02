package server

import (
	"context"
	"net/http"
	"strings"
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
func (s *Server) beginACPWrite(acpID string) (func(), bool) {
	s.acpRewindMu.RLock()
	s.acpAliasMu.RLock()
	_, retired := s.retiredACPIDs[strings.TrimSpace(acpID)]
	s.acpAliasMu.RUnlock()
	if retired {
		s.acpRewindMu.RUnlock()
		return nil, false
	}
	released := false
	return func() {
		if !released {
			released = true
			s.acpRewindMu.RUnlock()
		}
	}, true
}

// markRetiredACPSession is called while the caller holds acpRewindMu for writing.
func (s *Server) markRetiredACPSession(acpID string) {
	if acpID == "" {
		return
	}
	s.acpAliasMu.Lock()
	delete(s.acpToLogical, acpID)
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
