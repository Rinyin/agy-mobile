package server

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"

	"agy-bridge/internal/permission"
)

func (s *Server) globalAutoApproveAll() bool {
	s.cfgMu.RLock()
	defer s.cfgMu.RUnlock()
	return s.cfg != nil && s.cfg.Agy.AutoApproveAll
}

func (s *Server) recordChildParent(childID, parentID string) {
	childID = strings.TrimSpace(childID)
	parentID = strings.TrimSpace(parentID)
	if childID == "" || parentID == "" || strings.EqualFold(childID, parentID) {
		return
	}
	s.childParentsMu.Lock()
	s.childParents[childID] = parentID
	s.childParentsMu.Unlock()
}

func (s *Server) parentOfSession(sessionID string) string {
	s.childParentsMu.RLock()
	p := s.childParents[strings.TrimSpace(sessionID)]
	s.childParentsMu.RUnlock()
	return p
}

func (s *Server) isDescendantSession(candidateID, ancestorID string) bool {
	candidateID = strings.TrimSpace(candidateID)
	ancestorID = strings.TrimSpace(ancestorID)
	if candidateID == "" || ancestorID == "" {
		return false
	}
	cur := candidateID
	for depth := 0; depth < 6; depth++ {
		parent := s.parentOfSession(cur)
		if parent == "" {
			return false
		}
		if strings.EqualFold(parent, ancestorID) {
			return true
		}
		cur = parent
	}
	return false
}

// isAutoApproveAllEnabled checks whether auto_approve_all is enabled globally,
// directly on sessionID, or inherited from an ancestor/parent session (e.g. a Swarm
// coordinator or parent session that spawned this subagent/worker).
func (s *Server) isAutoApproveAllEnabled(ctx context.Context, sessionID string) bool {
	if s.globalAutoApproveAll() {
		return true
	}
	sessionID = strings.TrimSpace(sessionID)
	if sessionID == "" {
		return false
	}

	cur := sessionID
	visited := make(map[string]struct{}, 4)
	for depth := 0; depth < 6 && cur != ""; depth++ {
		if _, seen := visited[cur]; seen {
			break
		}
		visited[cur] = struct{}{}
		if sess, err := s.store.GetSession(ctx, cur); err == nil && sess != nil && sess.AutoApproveAll {
			return true
		}
		cur = s.parentOfSession(cur)
	}

	// Fallback: check active trackers in case a newly spawned child/worker requested
	// permission before being explicitly opened via POST /sessions/{id}/activate.
	s.activityMu.Lock()
	parentCandidates := make([]string, 0, len(s.activityTrackers))
	for pid, tr := range s.activityTrackers {
		if tr == nil || strings.EqualFold(pid, sessionID) {
			continue
		}
		act := tr.Activity()
		if act == nil {
			continue
		}
		matched := false
		for _, sub := range act.Subagents {
			if strings.EqualFold(strings.TrimSpace(sub.ID), sessionID) {
				matched = true
				break
			}
		}
		if !matched && act.Swarm != nil {
			for _, m := range act.Swarm.Members {
				if strings.EqualFold(strings.TrimSpace(m.ConversationID), sessionID) {
					matched = true
					break
				}
			}
		}
		if matched {
			parentCandidates = append(parentCandidates, pid)
		}
	}
	s.activityMu.Unlock()

	for _, pid := range parentCandidates {
		s.recordChildParent(sessionID, pid)
		if sess, err := s.store.GetSession(ctx, pid); err == nil && sess != nil && sess.AutoApproveAll {
			return true
		}
	}
	return false
}

// flushPendingAutoApprovals immediately auto-approves all pending permissions for sessionID
// (plus its child/worker sessions), or across ALL sessions when sessionID == "".
func (s *Server) flushPendingAutoApprovals(sessionID, source string) []permission.Decision {
	target := strings.TrimSpace(sessionID)
	return s.permQueue.AutoApproveMatching(func(req *permission.Request) bool {
		if req == nil {
			return false
		}
		if target == "" {
			return true
		}
		return strings.EqualFold(req.SessionID, target) || s.isDescendantSession(req.SessionID, target)
	}, source)
}

func (s *Server) handleGetSystemPermissions(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"auto_approve_all": s.globalAutoApproveAll(),
	})
}

func (s *Server) handlePutSystemPermissions(w http.ResponseWriter, r *http.Request) {
	var req struct {
		AutoApproveAll *bool `json:"auto_approve_all"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	if req.AutoApproveAll == nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "auto_approve_all boolean field is required")
		return
	}
	enabled := *req.AutoApproveAll

	s.cfgMu.Lock()
	prev := s.cfg.Agy.AutoApproveAll
	s.cfg.Agy.AutoApproveAll = enabled
	if err := s.saveConfigLocked(); err != nil {
		s.cfg.Agy.AutoApproveAll = prev
		s.cfgMu.Unlock()
		writeError(w, http.StatusInternalServerError, CodeInternalError, "persist permissions config: "+err.Error())
		return
	}
	s.cfgMu.Unlock()

	var flushed int
	if enabled {
		flushed = len(s.flushPendingAutoApprovals("", "auto_approve_all_global"))
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"auto_approve_all": enabled,
		"flushed_count":    flushed,
	})
}
