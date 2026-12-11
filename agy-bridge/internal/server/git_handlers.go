package server

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"agy-bridge/internal/config"
	"agy-bridge/internal/fsgit"
	"agy-bridge/internal/store"
)

func (s *Server) resolveProjectGitDir(ctx context.Context, w http.ResponseWriter, pid, worktreePath string) (string, bool) {
	proj, ok := s.projectByID(pid)
	if !ok {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("project %q not found", pid))
		return "", false
	}
	if strings.TrimSpace(worktreePath) == "" {
		return proj.Path, true
	}
	dir, err := fsgit.ResolveVerifiedWorktree(ctx, proj.Path, worktreePath)
	if err != nil {
		s.writeFSGitError(w, err)
		return "", false
	}
	return dir, true
}

func (s *Server) handleListProjectWorktrees(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	pid := r.PathValue("pid")
	dir, ok := s.resolveProjectGitDir(ctx, w, pid, "")
	if !ok {
		return
	}
	list, err := fsgit.ListWorktrees(ctx, dir)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"project_id": pid, "worktrees": list})
}

func (s *Server) handleCreateProjectWorktree(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Name         string `json:"name"`
		Branch       string `json:"branch"`
		BaseRef      string `json:"base_ref"`
		CreateBranch *bool  `json:"create_branch"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, r.PathValue("pid"), "")
	if !ok {
		return
	}
	wt, err := fsgit.CreateWorktree(ctx, dir, fsgit.CreateWorktreeOptions{
		Name: req.Name, Branch: req.Branch, BaseRef: req.BaseRef,
		CreateBranch: req.CreateBranch == nil || *req.CreateBranch,
	})
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	fsgit.InvalidateFileIndexCache(dir)
	writeJSON(w, http.StatusCreated, map[string]any{"worktree": wt})
}

func (s *Server) handleDeleteProjectWorktree(w http.ResponseWriter, r *http.Request) {
	query := r.URL.Query()
	path := query.Get("path")
	if strings.TrimSpace(path) == "" {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "path is required")
		return
	}
	parseBool := func(key string) (bool, error) {
		if raw := query.Get(key); raw != "" {
			return strconv.ParseBool(raw)
		}
		return false, nil
	}
	force, err := parseBool("force")
	if err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid force")
		return
	}
	deleteBranch, err := parseBool("delete_branch")
	if err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid delete_branch")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, r.PathValue("pid"), "")
	if !ok {
		return
	}
	target, err := fsgit.ResolveVerifiedWorktree(ctx, dir, path)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	sessions, err := s.store.ListSessions(ctx, "")
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}
	for _, sess := range sessions {
		if !config.PathsEqual(sess.Cwd, target) || !s.hasActiveTurn(sess.SessionID) {
			continue
		}
		s.permQueue.CancelSession(sess.SessionID)
		done := s.cancelActiveTurn(sess.SessionID, true)
		if err := s.acpMgr.Cancel(ctx, effectiveACPSessionID(&sess)); err != nil {
			s.writeACPError(w, err)
			return
		}
		if done != nil {
			select {
			case <-done:
			case <-ctx.Done():
				s.writeFSGitError(w, ctx.Err())
				return
			}
		}
	}
	if err := fsgit.DeleteWorktree(ctx, dir, fsgit.DeleteWorktreeOptions{Path: target, Force: force, DeleteBranch: deleteBranch}); err != nil {
		s.writeFSGitError(w, err)
		return
	}
	fsgit.InvalidateFileIndexCache(dir)
	fsgit.InvalidateFileIndexCache(target)
	writeJSON(w, http.StatusOK, map[string]any{"removed": true, "path": target})
}

func (s *Server) handleProjectGitBranches(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, r.PathValue("pid"), r.URL.Query().Get("worktree_path"))
	if !ok {
		return
	}
	res, err := fsgit.ListGitBranches(ctx, dir)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) handleProjectGitCheckout(w http.ResponseWriter, r *http.Request) {
	var req struct {
		WorktreePath string `json:"worktree_path"`
		Branch       string `json:"branch"`
		BaseRef      string `json:"base_ref"`
		Create       bool   `json:"create"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 256<<10)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, r.PathValue("pid"), req.WorktreePath)
	if !ok {
		return
	}
	res, err := fsgit.GitCheckout(ctx, dir, req.Branch, req.BaseRef, req.Create)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	fsgit.InvalidateFileIndexCache(dir)
	writeJSON(w, http.StatusOK, res)
}

type gitPathsRequest struct {
	WorktreePath string   `json:"worktree_path"`
	Paths        []string `json:"paths"`
	All          bool     `json:"all"`
}

func (s *Server) handleProjectGitStage(w http.ResponseWriter, r *http.Request) {
	s.handleProjectGitIndex(w, r, fsgit.GitStage)
}

func (s *Server) handleProjectGitUnstage(w http.ResponseWriter, r *http.Request) {
	s.handleProjectGitIndex(w, r, fsgit.GitUnstage)
}

func (s *Server) handleProjectGitIndex(w http.ResponseWriter, r *http.Request, operation func(context.Context, string, []string, bool) (*fsgit.GitStatusResult, error)) {
	var req gitPathsRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 256<<10)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, r.PathValue("pid"), req.WorktreePath)
	if !ok {
		return
	}
	status, err := operation(ctx, dir, req.Paths, req.All)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	fsgit.InvalidateFileIndexCache(dir)
	writeJSON(w, http.StatusOK, map[string]any{"status": status})
}

func (s *Server) handleProjectGitDiscard(w http.ResponseWriter, r *http.Request) {
	var req gitPathsRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 256<<10)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	if req.All {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "discard requires explicit paths")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, r.PathValue("pid"), req.WorktreePath)
	if !ok {
		return
	}
	res, err := fsgit.GitDiscard(ctx, dir, req.Paths)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	fsgit.InvalidateFileIndexCache(dir)
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) handleProjectGitCommit(w http.ResponseWriter, r *http.Request) {
	var req struct {
		WorktreePath string `json:"worktree_path"`
		Message      string `json:"message"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 256<<10)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	dir, ok := s.resolveProjectGitDir(ctx, w, r.PathValue("pid"), req.WorktreePath)
	if !ok {
		return
	}
	res, err := fsgit.CommitGit(ctx, dir, req.Message)
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	fsgit.InvalidateFileIndexCache(dir)
	writeJSON(w, http.StatusCreated, res)
}

func (s *Server) resolveSessionCheckpointCwd(ctx context.Context, w http.ResponseWriter, sessionID string) (*store.Session, string, bool) {
	sess, err := s.store.GetSession(ctx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return nil, "", false
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return nil, "", false
	}
	cwd, err := config.ResolveSafeWorkspacePath(sess.Cwd)
	if err != nil {
		writeError(w, http.StatusForbidden, CodeForbiddenPath, "unsafe session workspace")
		return nil, "", false
	}
	var roots []string
	for _, project := range s.snapshotProjects() {
		if sess.ProjectID != "" && project.ID != sess.ProjectID {
			continue
		}
		root, err := config.ResolveSafeWorkspacePath(project.Path)
		if err != nil {
			s.writeFSGitError(w, err)
			return nil, "", false
		}
		if config.PathsEqual(root, cwd) {
			return sess, cwd, true
		}
		roots = append(roots, root)
	}
	for _, root := range roots {
		verified, err := fsgit.ResolveVerifiedWorktree(ctx, root, cwd)
		if err == nil {
			return sess, verified, true
		}
		if !errors.Is(err, fsgit.ErrInvalidWorktree) && !errors.Is(err, fsgit.ErrWorktreeNotFound) && !errors.Is(err, fsgit.ErrNotGitRepo) {
			s.writeFSGitError(w, err)
			return nil, "", false
		}
	}
	writeError(w, http.StatusForbidden, CodeForbiddenPath, "session workspace is not a configured project or verified worktree")
	return nil, "", false
}

func (s *Server) handleListSessionCheckpoints(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	sessionID := r.PathValue("id")
	_, cwd, ok := s.resolveSessionCheckpointCwd(ctx, w, sessionID)
	if !ok {
		return
	}
	checkpoints, err := fsgit.ListCheckpoints(ctx, cwd, sessionID)
	if errors.Is(err, fsgit.ErrNotGitRepo) {
		checkpoints = []fsgit.CheckpointInfo{}
	} else if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"session_id": sessionID, "checkpoints": checkpoints})
}

func (s *Server) handleGetSessionCheckpointDiff(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 15*time.Second)
	defer cancel()
	sessionID := r.PathValue("id")
	_, cwd, ok := s.resolveSessionCheckpointCwd(ctx, w, sessionID)
	if !ok {
		return
	}
	res, err := fsgit.GetCheckpointDiff(ctx, cwd, sessionID, r.PathValue("turn"), r.URL.Query().Get("path"))
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) handleRestoreSessionCheckpoint(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
	defer cancel()
	sessionID := r.PathValue("id")
	release, ok := s.beginSessionOperation(w, sessionID, true)
	if !ok {
		return
	}
	defer release()
	_, cwd, ok := s.resolveSessionCheckpointCwd(ctx, w, sessionID)
	if !ok {
		return
	}
	if s.hasActiveTurn(sessionID) {
		writeError(w, http.StatusConflict, CodeSessionBusy, "session has an active turn")
		return
	}
	if s.hasSiblingActiveTurnForCwd(ctx, sessionID, cwd) {
		writeError(w, http.StatusConflict, CodeSessionBusy, "another session in this workspace has an active turn")
		return
	}
	if len(s.permQueue.ListPendingBySession(sessionID)) > 0 {
		writeError(w, http.StatusConflict, CodeSessionBusy, "session has a pending permission")
		return
	}
	res, err := fsgit.RestoreCheckpoint(ctx, cwd, sessionID, r.PathValue("turn"))
	if err != nil {
		s.writeFSGitError(w, err)
		return
	}
	fsgit.InvalidateFileIndexCache(cwd)
	s.emitEvent(sessionID, "turn.checkpoint", map[string]any{
		"turn_id": res.RestoredTurnID, "ref": "refs/tern/checkpoints/" + sessionID + "/" + res.RestoredTurnID,
		"commit": res.Commit, "base_commit": "", "files_changed": 0, "additions": 0, "deletions": 0,
		"created_at": time.Now().UTC().Format(time.RFC3339), "phase": "restore",
	})
	writeJSON(w, http.StatusOK, res)
}
