package server

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"time"

	"agy-bridge/internal/config"
	"agy-bridge/internal/fsgit"
	"agy-bridge/internal/pairing"
	"agy-bridge/internal/store"
)

func (s *Server) handleCreateProject(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Path string `json:"path"`
		Name string `json:"name"`
		ID   string `json:"id"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}

	rawPath := strings.TrimSpace(req.Path)
	if rawPath == "" {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "project path is required")
		return
	}
	expanded := filepath.Clean(config.ExpandPath(rawPath))
	if !filepath.IsAbs(expanded) {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "project path must be an absolute directory path")
		return
	}

	// Strict ToS red line: reject ~/.gemini or %USERPROFILE%\.gemini (case-insensitive on Windows).
	if config.IsGeminiPath(expanded) {
		writeError(w, http.StatusForbidden, CodeForbiddenPath, "access to ~/.gemini is strictly forbidden")
		return
	}

	info, err := os.Stat(expanded)
	if err != nil {
		if os.IsNotExist(err) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, fmt.Sprintf("directory does not exist: %s", expanded))
			return
		}
		writeError(w, http.StatusBadRequest, CodeBadRequest, fmt.Sprintf("cannot access directory %s: %v", expanded, err))
		return
	}
	if !info.IsDir() {
		writeError(w, http.StatusBadRequest, CodeBadRequest, fmt.Sprintf("path is not a directory: %s", expanded))
		return
	}

	// Re-check resolved real path in case a symlink/junction points into .gemini.
	if resolved, rerr := filepath.EvalSymlinks(expanded); rerr == nil {
		if config.IsGeminiPath(resolved) {
			writeError(w, http.StatusForbidden, CodeForbiddenPath, "directory symlink target inside ~/.gemini is strictly forbidden")
			return
		}
	}

	name := strings.TrimSpace(req.Name)
	if name == "" {
		name = filepath.Base(expanded)
		if name == "" || name == "." || name == string(os.PathSeparator) {
			name = "workspace"
		}
	}

	reqID := strings.TrimSpace(req.ID)
	if reqID != "" {
		if isProjectlessID(reqID) || !isValidProjectID(reqID) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, fmt.Sprintf("invalid project id %q", reqID))
			return
		}
	}

	s.cfgMu.Lock()
	// Prevent duplicate paths (case-insensitive & symlink-aware on Windows).
	if existing, dup := s.cfg.ProjectByPath(expanded); dup {
		s.cfgMu.Unlock()
		writeError(w, http.StatusConflict, CodeConflict, fmt.Sprintf("directory is already registered as project %q", existing.ID))
		return
	}

	pid := reqID
	if pid != "" {
		if _, dup := s.cfg.ProjectByID(pid); dup {
			s.cfgMu.Unlock()
			writeError(w, http.StatusConflict, CodeConflict, fmt.Sprintf("project id %q already exists", pid))
			return
		}
	} else {
		baseSlug := slugifyProjectID(name)
		pid = baseSlug
		for n := 2; ; n++ {
			if _, dup := s.cfg.ProjectByID(pid); !dup && !isProjectlessID(pid) {
				break
			}
			pid = fmt.Sprintf("%s-%d", baseSlug, n)
		}
	}

	proj := config.ProjectConfig{
		ID:   pid,
		Name: name,
		Path: expanded,
	}
	s.cfg.Projects = append(s.cfg.Projects, proj)
	if err := s.saveConfigLocked(); err != nil {
		s.cfg.Projects = s.cfg.Projects[:len(s.cfg.Projects)-1]
		s.cfgMu.Unlock()
		writeError(w, http.StatusInternalServerError, CodeInternalError, "persist config: "+err.Error())
		return
	}
	s.cfgMu.Unlock()

	gitBranch := ""
	dirtyCount := 0
	gitCtx, gitCancel := context.WithTimeout(r.Context(), 3*time.Second)
	if st, gErr := fsgit.GitStatus(gitCtx, proj.Path); gErr == nil && st != nil {
		gitBranch = st.Branch
		dirtyCount = st.DirtyCount
	}
	gitCancel()

	writeJSON(w, http.StatusCreated, map[string]any{
		"project": map[string]any{
			"id":              proj.ID,
			"name":            proj.Name,
			"path":            proj.Path,
			"git_branch":      gitBranch,
			"dirty_count":     dirtyCount,
			"active_sessions": 0,
		},
	})
}

func (s *Server) handleDeleteProject(w http.ResponseWriter, r *http.Request) {
	pid := strings.TrimSpace(r.PathValue("pid"))
	if pid == "" {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "project id is required")
		return
	}

	s.cfgMu.Lock()
	idx := -1
	for i := range s.cfg.Projects {
		if s.cfg.Projects[i].ID == pid {
			idx = i
			break
		}
	}
	if idx < 0 {
		s.cfgMu.Unlock()
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("project %q not found", pid))
		return
	}

	prev := append([]config.ProjectConfig(nil), s.cfg.Projects...)
	s.cfg.Projects = append(s.cfg.Projects[:idx], s.cfg.Projects[idx+1:]...)
	if err := s.saveConfigLocked(); err != nil {
		s.cfg.Projects = prev
		s.cfgMu.Unlock()
		writeError(w, http.StatusInternalServerError, CodeInternalError, "persist config: "+err.Error())
		return
	}
	s.cfgMu.Unlock()

	// Note: ONLY removes project from config whitelist; NEVER deletes files on disk.
	writeJSON(w, http.StatusOK, map[string]any{
		"deleted": true,
		"id":      pid,
	})
}

func (s *Server) handleGetSessionCommands(w http.ResponseWriter, r *http.Request) {
	sessionID := strings.TrimSpace(r.PathValue("id"))
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()

	if _, err := s.store.GetSession(ctx, sessionID); errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	} else if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	cmds := s.acpMgr.CachedAvailableCommands(sessionID)
	writeJSON(w, http.StatusOK, map[string]any{
		"commands": cmds,
	})
}

func (s *Server) handleGetPairing(w http.ResponseWriter, r *http.Request) {
	info := s.computePairingInfo(r.Context())
	writeJSON(w, http.StatusOK, map[string]any{
		"server_name":  info.serverName,
		"url":          info.url,
		"urls":         info.urls,
		"listen":       info.listen,
		"local_listen": info.localListen,
		"tailscale_ip": info.tailscaleIP,
		"private_ip":   info.privateIP,
	})
}

func (s *Server) handleRotatePairing(w http.ResponseWriter, r *http.Request) {
	rawToken, sha256Hex, err := config.GenerateToken()
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	s.cfgMu.Lock()
	prevHash := s.cfg.Server.TokenSHA256
	s.cfg.Server.TokenSHA256 = sha256Hex
	if err := s.saveConfigLocked(); err != nil {
		s.cfg.Server.TokenSHA256 = prevHash
		s.cfgMu.Unlock()
		writeError(w, http.StatusInternalServerError, CodeInternalError, "persist rotated token: "+err.Error())
		return
	}
	changed, tokenGen := s.swapTokenHash(sha256Hex)
	s.cfgMu.Unlock()

	if changed && s.hub != nil {
		s.hub.CloseBeforeGenWithStatus(tokenGen, WSCloseTokenRotated, "token rotated")
	}

	info := s.computePairingInfo(r.Context())
	pairingURI, err := pairing.BuildURI(pairing.Payload{
		Name:  info.serverName,
		URL:   info.url,
		Token: rawToken,
	})
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, "build pairing URI: "+err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"raw_token":   rawToken,
		"sha256":      sha256Hex,
		"pairing_uri": pairingURI,
		"url":         info.url,
		"urls":        info.urls,
		"server_name": info.serverName,
	})
}

type computedPairingInfo struct {
	serverName  string
	listen      string
	localListen string
	url         string
	urls        []string
	tailscaleIP string
	privateIP   string
}

func (s *Server) computePairingInfo(ctx context.Context) computedPairingInfo {
	serverName := s.serverName()
	listen := s.getRemoteListenAddr()
	localListen := s.getLocalListenAddr()
	extraAddrs := s.getExtraListenAddrs()

	probeCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
	reachable := pairing.DetectReachablePrivateIPs(probeCtx)
	cancel()

	var tsIP, privIP string
	for _, cand := range reachable {
		if cand.Source == "tailscale" && tsIP == "" {
			tsIP = cand.IP
		} else if cand.Source != "tailscale" && privIP == "" {
			privIP = cand.IP
		}
	}
	if privIP == "" {
		privIP, _ = pairing.DetectLocalPrivateIP()
	}

	host, port, err := net.SplitHostPort(listen)
	if err != nil {
		host = "127.0.0.1"
		port = fmt.Sprintf("%d", config.DefaultListenPort)
	}
	ip := net.ParseIP(host)
	isWildcard := host == "" || (ip != nil && ip.IsUnspecified())
	if isWildcard {
		if tsIP != "" {
			host = tsIP
		} else if privIP != "" {
			host = privIP
		} else if host == "" {
			host = "127.0.0.1"
		}
	}
	serverURL := fmt.Sprintf("http://%s", net.JoinHostPort(host, port))

	urls := make([]string, 0, 1+len(extraAddrs)+len(reachable))
	seen := make(map[string]struct{})
	addURL := func(u string) {
		u = strings.TrimRight(strings.TrimSpace(u), "/")
		if u == "" {
			return
		}
		if _, dup := seen[u]; dup {
			return
		}
		seen[u] = struct{}{}
		urls = append(urls, u)
	}

	addURL(serverURL)
	for _, extra := range extraAddrs {
		eh, ep, eerr := net.SplitHostPort(strings.TrimSpace(extra))
		if eerr == nil && eh != "" && ep != "" {
			addURL(fmt.Sprintf("http://%s", net.JoinHostPort(eh, ep)))
		}
	}
	// Only append detected Tailscale & LAN IPv4 candidates when bound to a wildcard address;
	// loopback-only listeners (127.0.0.1 / ::1) are unreachable over external interfaces.
	if isWildcard {
		for _, cand := range reachable {
			addURL(fmt.Sprintf("http://%s", net.JoinHostPort(cand.IP, port)))
		}
	}

	return computedPairingInfo{
		serverName:  serverName,
		listen:      listen,
		localListen: localListen,
		url:         serverURL,
		urls:        urls,
		tailscaleIP: tsIP,
		privateIP:   privIP,
	}
}

func validateAdditionalDirs(rawDirs []string) ([]string, int, string, string) {
	if len(rawDirs) == 0 {
		return nil, 0, "", ""
	}
	out := make([]string, 0, len(rawDirs))
	seen := make(map[string]struct{}, len(rawDirs))
	for _, raw := range rawDirs {
		trimmed := strings.TrimSpace(raw)
		if trimmed == "" {
			return nil, http.StatusBadRequest, CodeBadRequest, "additional_dirs entries must not be empty"
		}
		expanded := filepath.Clean(config.ExpandPath(trimmed))
		if !filepath.IsAbs(expanded) {
			return nil, http.StatusBadRequest, CodeBadRequest, fmt.Sprintf("additional_dir %q must be an absolute path", raw)
		}
		if config.IsGeminiPath(expanded) {
			return nil, http.StatusForbidden, CodeForbiddenPath, "additional_dirs cannot reference ~/.gemini"
		}
		info, err := os.Stat(expanded)
		if err != nil || !info.IsDir() {
			return nil, http.StatusBadRequest, CodeBadRequest, fmt.Sprintf("additional_dir %q does not exist or is not a directory", expanded)
		}
		if resolved, rerr := filepath.EvalSymlinks(expanded); rerr == nil {
			if config.IsGeminiPath(resolved) {
				return nil, http.StatusForbidden, CodeForbiddenPath, "additional_dirs symlink target inside ~/.gemini is strictly forbidden"
			}
		}
		key := expanded
		if runtime.GOOS == "windows" {
			key = strings.ToLower(expanded)
		}
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}
		out = append(out, expanded)
	}
	return out, 0, "", ""
}

func slugifyProjectID(name string) string {
	var b strings.Builder
	prevDash := false
	for _, r := range strings.ToLower(strings.TrimSpace(name)) {
		switch {
		case (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9'):
			b.WriteRune(r)
			prevDash = false
		case r == '-' || r == '_' || r == ' ' || r == '.':
			if b.Len() > 0 && !prevDash {
				b.WriteByte('-')
				prevDash = true
			}
		}
		if b.Len() >= 48 {
			break
		}
	}
	out := strings.Trim(b.String(), "-")
	if out == "" {
		return "project"
	}
	return out
}

func isValidProjectID(id string) bool {
	if id == "" || len(id) > 64 {
		return false
	}
	for _, r := range id {
		ok := (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_' || r == '.'
		if !ok {
			return false
		}
	}
	return true
}
