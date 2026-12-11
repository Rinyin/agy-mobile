package server

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"runtime"
	"strings"
	"time"

	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
	"agy-bridge/internal/sysproxy"
)

func (s *Server) pendingPermissionCountsBySession() map[string]int {
	if s == nil || s.permQueue == nil {
		return nil
	}
	pending := s.permQueue.ListPending()
	if len(pending) == 0 {
		return nil
	}
	counts := make(map[string]int, len(pending))
	for _, p := range pending {
		if p != nil && p.SessionID != "" {
			counts[p.SessionID]++
		}
	}
	return counts
}

func (s *Server) enrichSessionsAttention(ctx context.Context, sessions []store.Session) {
	if s == nil || s.store == nil || len(sessions) == 0 {
		return
	}
	_ = s.store.PopulateSessionAttention(ctx, sessions, s.pendingPermissionCountsBySession())
}

func (s *Server) enrichSessionAttention(ctx context.Context, sess *store.Session) {
	if sess == nil {
		return
	}
	slice := []store.Session{*sess}
	s.enrichSessionsAttention(ctx, slice)
	*sess = slice[0]
}

func (s *Server) hasSiblingActiveTurnForCwd(ctx context.Context, excludeSessionID, canonicalCwd string) bool {
	s.turnsMu.Lock()
	activeIDs := make([]string, 0, len(s.activeTurns))
	for sid := range s.activeTurns {
		if sid != excludeSessionID {
			activeIDs = append(activeIDs, sid)
		}
	}
	s.turnsMu.Unlock()
	if len(activeIDs) == 0 {
		return false
	}
	for _, sid := range activeIDs {
		other, err := s.store.GetSession(ctx, sid)
		if err != nil || other == nil {
			continue
		}
		otherCwd := other.Cwd
		if resolved, rerr := config.ResolveSafeWorkspacePath(other.Cwd); rerr == nil {
			otherCwd = resolved
		}
		if config.PathsEqual(otherCwd, canonicalCwd) {
			return true
		}
	}
	return false
}

// handleGetSession serves GET /api/v1/sessions/{id} from SQLite enriched with read cursor and attention fields.
func (s *Server) handleGetSession(w http.ResponseWriter, r *http.Request) {
	sessionID := strings.TrimSpace(r.PathValue("id"))
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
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
	s.healSingleSessionStatus(ctx, sess)
	s.enrichSessionAttention(ctx, sess)
	writeJSON(w, http.StatusOK, map[string]any{"session": sess})
}

// handleMarkSessionRead advances a session's persisted last_read_seq monotonically and broadcasts
// a lightweight (Seq=0, non-event-log-advancing) `session.read` WebSocket update across devices.
func (s *Server) handleMarkSessionRead(w http.ResponseWriter, r *http.Request) {
	sessionID := strings.TrimSpace(r.PathValue("id"))
	var req struct {
		Seq int64 `json:"seq"`
	}
	if r.Body != nil {
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
			return
		}
	}
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()

	pendingCount := len(s.permQueue.ListPendingBySession(sessionID))
	state, err := s.store.MarkSessionRead(ctx, sessionID, req.Seq, pendingCount)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	if s.hub != nil && !s.shuttingDown.Load() {
		if payload, merr := json.Marshal(state); merr == nil {
			s.hub.Broadcast(store.Event{
				Seq:       0,
				Ts:        time.Now().UTC().Format(time.RFC3339Nano),
				SessionID: sessionID,
				Type:      "session.read",
				Payload:   payload,
			})
		}
	}

	writeJSON(w, http.StatusOK, state)
}

type exportSessionMeta struct {
	SessionID     string `json:"session_id"`
	ProjectID     string `json:"project_id"`
	Cwd           string `json:"cwd,omitempty"`
	Pool          string `json:"pool"`
	Title         string `json:"title"`
	Status        string `json:"status"`
	Model         string `json:"model,omitempty"`
	ThinkingLevel string `json:"thinking_level,omitempty"`
	Mode          string `json:"mode,omitempty"`
	CreatedAt     string `json:"created_at"`
	UpdatedAt     string `json:"updated_at"`
}

type exportEntry struct {
	Seq        int64  `json:"seq"`
	Ts         string `json:"ts"`
	Kind       string `json:"kind"` // user | assistant | thought | tool_call | turn_completed | turn_failed
	Text       string `json:"text,omitempty"`
	ToolCallID string `json:"tool_call_id,omitempty"`
	ToolName   string `json:"tool_name,omitempty"`
	Title      string `json:"title,omitempty"`
	Status     string `json:"status,omitempty"`
	TurnID     string `json:"turn_id,omitempty"`
	StopReason string `json:"stop_reason,omitempty"`
	Error      string `json:"error,omitempty"`
}

func buildExportEntries(events []store.Event) []exportEntry {
	entries := make([]exportEntry, 0, len(events))
	appendMerged := func(seq int64, ts, kind, text string) {
		if text == "" {
			return
		}
		redacted := sysproxy.RedactText(text)
		if n := len(entries); n > 0 && entries[n-1].Kind == kind {
			entries[n-1].Seq = seq
			entries[n-1].Text += redacted
			return
		}
		entries = append(entries, exportEntry{
			Seq:  seq,
			Ts:   ts,
			Kind: kind,
			Text: redacted,
		})
	}

	for _, ev := range events {
		switch ev.Type {
		case "turn.started":
			var p struct {
				TurnID      string `json:"turn_id"`
				UserMessage string `json:"user_message"`
			}
			if json.Unmarshal(ev.Payload, &p) == nil && p.UserMessage != "" {
				entries = append(entries, exportEntry{
					Seq:    ev.Seq,
					Ts:     ev.Ts,
					Kind:   "user",
					TurnID: p.TurnID,
					Text:   sysproxy.RedactText(p.UserMessage),
				})
			}
		case "session.update":
			var p struct {
				Kind       string `json:"kind"`
				Text       string `json:"text"`
				Delta      string `json:"delta"`
				ToolCallID string `json:"tool_call_id"`
				ToolName   string `json:"tool_name"`
				Title      string `json:"title"`
				Status     string `json:"status"`
			}
			if json.Unmarshal(ev.Payload, &p) != nil {
				continue
			}
			txt := p.Text
			if txt == "" {
				txt = p.Delta
			}
			switch p.Kind {
			case "user_message_chunk":
				appendMerged(ev.Seq, ev.Ts, "user", txt)
			case "message_chunk":
				appendMerged(ev.Seq, ev.Ts, "assistant", txt)
			case "thought_chunk":
				appendMerged(ev.Seq, ev.Ts, "thought", txt)
			case "tool_call", "tool_call_update":
				entries = append(entries, exportEntry{
					Seq:        ev.Seq,
					Ts:         ev.Ts,
					Kind:       "tool_call",
					ToolCallID: p.ToolCallID,
					ToolName:   p.ToolName,
					Title:      sysproxy.RedactText(p.Title),
					Status:     p.Status,
				})
			}
		case "turn.completed":
			var p struct {
				TurnID     string `json:"turn_id"`
				StopReason string `json:"stop_reason"`
			}
			_ = json.Unmarshal(ev.Payload, &p)
			entries = append(entries, exportEntry{
				Seq:        ev.Seq,
				Ts:         ev.Ts,
				Kind:       "turn_completed",
				TurnID:     p.TurnID,
				StopReason: p.StopReason,
			})
		case "turn.failed":
			var p struct {
				TurnID  string `json:"turn_id"`
				Message string `json:"message"`
				Error   string `json:"error"`
			}
			_ = json.Unmarshal(ev.Payload, &p)
			errMsg := p.Message
			if errMsg == "" {
				errMsg = p.Error
			}
			entries = append(entries, exportEntry{
				Seq:    ev.Seq,
				Ts:     ev.Ts,
				Kind:   "turn_failed",
				TurnID: p.TurnID,
				Error:  sysproxy.RedactText(errMsg),
			})
		}
	}
	return entries
}

func sanitizeExportID(id string) string {
	var b strings.Builder
	b.Grow(min(len(id), 80))
	for i := 0; i < len(id) && b.Len() < 80; i++ {
		ch := id[i]
		isSafe := (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-'
		if isSafe {
			b.WriteByte(ch)
		} else {
			b.WriteByte('_')
		}
	}
	out := strings.TrimLeft(b.String(), "._")
	if out == "" {
		return "session"
	}
	return out
}

// handleExportSession serves GET /api/v1/sessions/{id}/export?format=markdown|json.
func (s *Server) handleExportSession(w http.ResponseWriter, r *http.Request) {
	format := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("format")))
	if format == "" {
		format = "markdown"
	}
	if format != "markdown" && format != "json" {
		writeError(w, http.StatusBadRequest, CodeBadRequest, fmt.Sprintf("unsupported export format %q (expected markdown or json)", format))
		return
	}

	sessionID := strings.TrimSpace(r.PathValue("id"))
	ctx, cancel := context.WithTimeout(r.Context(), 30*time.Second)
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

	events, err := s.store.ListSessionEventsAll(ctx, sessionID)
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	exportedAt := time.Now().UTC().Format(time.RFC3339)
	safeCwd := ""
	if sess.Cwd != "" && !config.IsGeminiPath(sess.Cwd) {
		safeCwd = sysproxy.RedactText(sess.Cwd)
	}
	header := exportSessionMeta{
		SessionID:     sess.SessionID,
		ProjectID:     sess.ProjectID,
		Cwd:           safeCwd,
		Pool:          sess.Pool,
		Title:         sysproxy.RedactText(sess.Title),
		Status:        sess.Status,
		Model:         sess.Model,
		ThinkingLevel: sess.ThinkingLevel,
		Mode:          sess.Mode,
		CreatedAt:     sess.CreatedAt.UTC().Format(time.RFC3339),
		UpdatedAt:     sess.UpdatedAt.UTC().Format(time.RFC3339),
	}
	entries := buildExportEntries(events)
	safeID := sanitizeExportID(sess.SessionID)

	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Cache-Control", "no-store")
	bw := bufio.NewWriterSize(w, 32*1024)
	defer bw.Flush()

	if format == "json" {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s.json"`, safeID))
		w.WriteHeader(http.StatusOK)
		enc := json.NewEncoder(bw)
		enc.SetIndent("", "  ")
		_ = enc.Encode(map[string]any{
			"exported_at": exportedAt,
			"session":     header,
			"entries":     entries,
		})
		return
	}

	w.Header().Set("Content-Type", "text/markdown; charset=utf-8")
	w.Header().Set("Content-Disposition", fmt.Sprintf(`attachment; filename="%s.md"`, safeID))
	w.WriteHeader(http.StatusOK)

	title := header.Title
	if title == "" {
		title = header.SessionID
	}
	_, _ = fmt.Fprintf(bw, "# %s\n\n", title)
	_, _ = fmt.Fprintf(bw, "- **Session ID**: `%s`\n", header.SessionID)
	if header.ProjectID != "" {
		_, _ = fmt.Fprintf(bw, "- **Project ID**: `%s`\n", header.ProjectID)
	}
	if header.Cwd != "" {
		_, _ = fmt.Fprintf(bw, "- **Workspace**: `%s`\n", header.Cwd)
	}
	if header.Model != "" {
		_, _ = fmt.Fprintf(bw, "- **Model**: `%s`\n", header.Model)
	}
	if header.ThinkingLevel != "" {
		_, _ = fmt.Fprintf(bw, "- **Thinking Level**: `%s`\n", header.ThinkingLevel)
	}
	if header.Mode != "" {
		_, _ = fmt.Fprintf(bw, "- **Mode**: `%s`\n", header.Mode)
	}
	_, _ = fmt.Fprintf(bw, "- **Status**: `%s`\n", header.Status)
	_, _ = fmt.Fprintf(bw, "- **Created At**: %s\n", header.CreatedAt)
	_, _ = fmt.Fprintf(bw, "- **Updated At**: %s\n", header.UpdatedAt)
	_, _ = fmt.Fprintf(bw, "- **Exported At**: %s\n\n---\n\n", exportedAt)

	for _, entry := range entries {
		switch entry.Kind {
		case "user":
			_, _ = fmt.Fprintf(bw, "## User\n\n%s\n\n", strings.TrimSpace(entry.Text))
		case "assistant":
			_, _ = fmt.Fprintf(bw, "## Assistant\n\n%s\n\n", strings.TrimSpace(entry.Text))
		case "thought":
			_, _ = fmt.Fprintf(bw, "<details>\n<summary>Thought</summary>\n\n%s\n\n</details>\n\n", strings.TrimSpace(entry.Text))
		case "tool_call":
			label := entry.Title
			if label == "" {
				label = entry.ToolName
			}
			if label == "" {
				label = entry.ToolCallID
			}
			if entry.Status != "" {
				_, _ = fmt.Fprintf(bw, "- Tool: `%s` (%s)\n", label, entry.Status)
			} else {
				_, _ = fmt.Fprintf(bw, "- Tool: `%s`\n", label)
			}
		case "turn_completed":
			if entry.StopReason != "" {
				_, _ = fmt.Fprintf(bw, "\n*Turn completed (%s).*\n\n---\n\n", entry.StopReason)
			} else {
				_, _ = fmt.Fprint(bw, "\n---\n\n")
			}
		case "turn_failed":
			if entry.Error != "" {
				_, _ = fmt.Fprintf(bw, "\n> **Turn failed**: %s\n\n---\n\n", entry.Error)
			} else {
				_, _ = fmt.Fprint(bw, "\n> **Turn failed**\n\n---\n\n")
			}
		}
	}
}

// handleDiagnostics serves GET /api/v1/diagnostics with a redacted operational telemetry snapshot
// containing zero bearer tokens, zero proxy passwords/query secrets, zero OAuth data, and zero ~/.gemini paths.
func (s *Server) handleDiagnostics(w http.ResponseWriter, r *http.Request) {
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()

	var agyReady bool
	if s.acpMgr != nil {
		agyReady, _, _ = s.acpMgr.Status()
	}
	uptimeSec := int64(time.Since(s.startedAt).Seconds())
	if uptimeSec < 0 {
		uptimeSec = 0
	}

	var warmSummary map[string]any
	if s.warmPool != nil {
		snap := s.warmPool.Snapshot()
		warmSummary = map[string]any{
			"enabled":       snap.Enabled,
			"initial_idle":  snap.InitialIdle,
			"min_idle":      snap.MinIdle,
			"max_overflow":  snap.MaxOverflow,
			"hard_cap":      snap.HardCap,
			"ready_count":   snap.ReadyCount,
			"warming_count": snap.WarmingCount,
			"paused_reason": snap.PausedReason,
			"hits":          snap.Hits,
			"inflight_hits": snap.InflightHits,
			"misses":        snap.Misses,
			"evictions":     snap.Evictions,
		}
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"bridge_version": BridgeVersion,
		"db_epoch":       s.store.DBEpoch(),
		"uptime_sec":     uptimeSec,
		"go_version":     runtime.Version(),
		"os":             runtime.GOOS,
		"arch":           runtime.GOARCH,
		"agy_ready":      agyReady,
		"warm_pool":      warmSummary,
		"proxy":          s.currentProxyStatus().Redacted(),
		"sqlite":         s.store.DiagnosticsStats(ctx),
		"ws_clients":     s.hub.ClientCount(),
	})
}
