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
	"unicode/utf8"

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
	Args       string `json:"args,omitempty"`
	Result     string `json:"result,omitempty"`
}

const (
	maxExportEvents        = 10000
	maxExportBytes         = 16 << 20
	maxExportMetadataBytes = 512 << 10
	exportNotice           = "Export truncated: history exceeded the export size or event limit."
)

// Keep a conservative serialized-size budget, including escaping, redaction
// expansion, entry framing, and reserved metadata/footer space.
type exportAssembler struct {
	ctx        context.Context
	entries    []exportEntry
	pending    exportEntry
	text       strings.Builder
	errorText  strings.Builder
	args       strings.Builder
	result     strings.Builder
	usedBytes  int
	eventCount int
	truncated  bool
}

func redactExportEntry(e exportEntry) exportEntry {
	for _, field := range []*string{&e.Ts, &e.Kind, &e.Text, &e.ToolCallID, &e.ToolName, &e.Title, &e.Status, &e.TurnID, &e.StopReason, &e.Error, &e.Args, &e.Result} {
		*field = sysproxy.RedactText(*field)
	}
	return e
}

func (a *exportAssembler) flush() {
	if a.pending.Kind == "" {
		return
	}
	a.pending.Text = a.text.String()
	a.pending.Error = a.errorText.String()
	a.pending.Args = a.args.String()
	a.pending.Result = a.result.String()
	a.entries = append(a.entries, redactExportEntry(a.pending))
	a.pending = exportEntry{}
	a.text.Reset()
	a.errorText.Reset()
	a.args.Reset()
	a.result.Reset()
}

// JSON fields are decoded before textual redaction, including Windows paths
// whose backslashes would otherwise be hidden by JSON escaping.
func exportRawText(raw json.RawMessage) string {
	if len(raw) == 0 || string(raw) == "null" {
		return ""
	}
	var value any
	if json.Unmarshal(raw, &value) != nil {
		return sysproxy.RedactText(string(raw))
	}
	if s, ok := value.(string); ok {
		return s // Redact after adjoining streamed fields have been assembled.
	}
	var redact func(any) any
	redact = func(v any) any {
		switch v := v.(type) {
		case string:
			return sysproxy.RedactText(v)
		case []any:
			for i := range v {
				v[i] = redact(v[i])
			}
		case map[string]any:
			out := make(map[string]any, len(v))
			for k, item := range v {
				out[sysproxy.RedactText(k)] = redact(item)
			}
			return out
		}
		return v
	}
	encoded, _ := json.Marshal(redact(value))
	return string(encoded)
}

func (a *exportAssembler) add(ev store.Event) bool {
	if a.ctx.Err() != nil {
		return false
	}
	cost := 12*(len(ev.Payload)+len(ev.Ts)+len(ev.Type)) + 1024
	if a.eventCount >= maxExportEvents || cost > maxExportBytes-maxExportMetadataBytes-a.usedBytes {
		a.truncated = true
		return false
	}
	a.eventCount++
	a.usedBytes += cost
	e := exportEntry{Seq: ev.Seq, Ts: ev.Ts}
	switch ev.Type {
	case "turn.started":
		var p struct {
			TurnID      string `json:"turn_id"`
			UserMessage string `json:"user_message"`
		}
		if json.Unmarshal(ev.Payload, &p) == nil && p.UserMessage != "" {
			e.Kind, e.TurnID, e.Text = "user", p.TurnID, p.UserMessage
		}
	case "session.update":
		var p struct {
			Kind       string          `json:"kind"`
			Text       string          `json:"text"`
			Delta      string          `json:"delta"`
			ToolCallID string          `json:"tool_call_id"`
			ToolName   string          `json:"tool_name"`
			Title      string          `json:"title"`
			Status     string          `json:"status"`
			Args       json.RawMessage `json:"args"`
			Input      json.RawMessage `json:"input"`
			RawInput   json.RawMessage `json:"raw_input"`
			Output     json.RawMessage `json:"output"`
			Result     json.RawMessage `json:"result"`
			RawOutput  json.RawMessage `json:"raw_output"`
			Diff       string          `json:"diff_preview"`
		}
		if json.Unmarshal(ev.Payload, &p) != nil {
			return true
		}
		txt := p.Text
		if txt == "" {
			txt = p.Delta
		}
		switch p.Kind {
		case "user_message_chunk":
			e.Kind, e.Text = "user", txt
		case "message_chunk":
			e.Kind, e.Text = "assistant", txt
		case "thought_chunk":
			e.Kind, e.Text = "thought", txt
		case "tool_call", "tool_call_update":
			e.Kind, e.ToolCallID, e.ToolName, e.Title, e.Status = "tool_call", p.ToolCallID, p.ToolName, p.Title, p.Status
			for _, raw := range []json.RawMessage{p.Args, p.Input, p.RawInput} {
				if len(raw) > 0 {
					e.Args = exportRawText(raw)
					break
				}
			}
			for _, raw := range []json.RawMessage{p.Output, p.Result, p.RawOutput} {
				if len(raw) > 0 {
					e.Result = exportRawText(raw)
					break
				}
			}
			e.Text = txt + p.Diff
		}
	case "turn.completed":
		var p struct {
			TurnID     string `json:"turn_id"`
			StopReason string `json:"stop_reason"`
		}
		_ = json.Unmarshal(ev.Payload, &p)
		e.Kind, e.TurnID, e.StopReason = "turn_completed", p.TurnID, p.StopReason
	case "turn.failed", "turn.error":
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
		e.Kind, e.TurnID, e.Error = "turn_failed", p.TurnID, errMsg
	}
	if e.Kind == "" {
		return true
	}
	merge := a.pending.Kind == e.Kind && ev.Type != "turn.started" && e.Kind != "turn_completed"
	if e.Kind == "tool_call" {
		merge = merge && a.pending.ToolCallID == e.ToolCallID
	}
	if e.Kind == "turn_failed" {
		merge = merge && a.pending.TurnID == e.TurnID
	}
	if !merge {
		a.flush()
		a.pending = e
	}
	a.pending.Seq = e.Seq
	if e.ToolName != "" {
		a.pending.ToolName = e.ToolName
	}
	if e.Title != "" {
		a.pending.Title = e.Title
	}
	if e.Status != "" {
		a.pending.Status = e.Status
	}
	a.text.WriteString(e.Text)
	a.errorText.WriteString(e.Error)
	a.args.WriteString(e.Args)
	a.result.WriteString(e.Result)
	return true
}

func buildExportEntries(ctx context.Context, events []store.Event) ([]exportEntry, bool, error) {
	a := exportAssembler{ctx: ctx, entries: make([]exportEntry, 0)}
	for _, ev := range events {
		if err := ctx.Err(); err != nil {
			return nil, false, err
		}
		if !a.add(ev) {
			break
		}
	}
	if err := ctx.Err(); err != nil {
		return nil, false, err
	}
	// A truncated final stream may end inside a credential. Omit that unfinished
	// entry rather than export an unrecognizable partial secret.
	if !a.truncated {
		a.flush()
	}
	return a.entries, a.truncated, nil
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

	a := exportAssembler{ctx: ctx, entries: make([]exportEntry, 0)}
	truncated, err := s.store.StreamSessionEvents(ctx, sessionID, maxExportEvents, (maxExportBytes-maxExportMetadataBytes)/12, a.add)
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, sysproxy.RedactText(err.Error()))
		return
	}
	if err := ctx.Err(); err != nil {
		writeError(w, http.StatusRequestTimeout, CodeInternalError, "export cancelled")
		return
	}
	truncated = truncated || a.truncated
	if !truncated {
		a.flush()
	}
	entries := a.entries

	exportedAt := time.Now().UTC().Format(time.RFC3339)
	header := exportSessionMeta{
		SessionID:     sess.SessionID,
		ProjectID:     sess.ProjectID,
		Cwd:           sess.Cwd,
		Pool:          sess.Pool,
		Title:         sess.Title,
		Status:        sess.Status,
		Model:         sess.Model,
		ThinkingLevel: sess.ThinkingLevel,
		Mode:          sess.Mode,
		CreatedAt:     sess.CreatedAt.UTC().Format(time.RFC3339),
		UpdatedAt:     sess.UpdatedAt.UTC().Format(time.RFC3339),
	}
	for _, field := range []*string{&header.SessionID, &header.ProjectID, &header.Cwd, &header.Pool, &header.Title, &header.Status, &header.Model, &header.ThinkingLevel, &header.Mode, &header.CreatedAt, &header.UpdatedAt} {
		*field = sysproxy.RedactText(*field)
		if len(*field) > 4096 {
			end := 4096
			for end > 0 && !utf8.RuneStart((*field)[end]) {
				end--
			}
			*field = (*field)[:end] + " [TRUNCATED]"
			truncated = true
		}
	}
	safeID := sanitizeExportID(sysproxy.RedactText(sess.SessionID))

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
			"truncated":   truncated,
			"notice":      exportTruncationNotice(truncated),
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
		if ctx.Err() != nil {
			return
		}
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
			if entry.Args != "" {
				_, _ = fmt.Fprintf(bw, "\nArguments:\n\n%s\n", entry.Args)
			}
			if entry.Result != "" {
				_, _ = fmt.Fprintf(bw, "\nResult:\n\n%s\n", entry.Result)
			}
			if entry.Text != "" {
				_, _ = fmt.Fprintf(bw, "\n%s\n", entry.Text)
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
	if truncated {
		_, _ = fmt.Fprintf(bw, "\n---\n\n> %s\n", exportNotice)
	}
}

func exportTruncationNotice(truncated bool) string {
	if truncated {
		return exportNotice
	}
	return ""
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
