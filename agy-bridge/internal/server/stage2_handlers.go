package server

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

const (
	maxContextSeedRunes = 16000
	maxBtwContextRunes  = 12000
)

// --- Backing ACP Session Aliasing & Ephemeral /btw Isolation ---

// effectiveACPSessionID returns the backing official ACP session ID for sess,
// falling back to sess.SessionID when no separate rewound backing ID is bound.
func effectiveACPSessionID(sess *store.Session) string {
	if sess == nil {
		return ""
	}
	if id := strings.TrimSpace(sess.ACPSessionID); id != "" {
		return id
	}
	return strings.TrimSpace(sess.SessionID)
}

func (s *Server) bindACPSessionAlias(logicalID, newACPID, oldACPID string) {
	logicalID = strings.TrimSpace(logicalID)
	newACPID = strings.TrimSpace(newACPID)
	oldACPID = strings.TrimSpace(oldACPID)
	if logicalID == "" || newACPID == "" {
		return
	}
	s.acpAliasMu.Lock()
	if oldACPID != "" && oldACPID != newACPID {
		delete(s.acpToLogical, oldACPID)
		delete(s.warmACPIDs, oldACPID)
		delete(s.committedACPIDs, oldACPID)
		s.retiredACPIDs[oldACPID] = struct{}{}
	}
	if newACPID != logicalID {
		delete(s.warmACPIDs, logicalID)
		s.retiredACPIDs[logicalID] = struct{}{}
		s.acpToLogical[newACPID] = logicalID
	}
	delete(s.retiredACPIDs, newACPID)
	delete(s.warmACPIDs, newACPID)
	s.committedACPIDs[logicalID] = struct{}{}
	s.committedACPIDs[newACPID] = struct{}{}
	s.acpAliasMu.Unlock()
}

func (s *Server) unbindACPSessionAliasesForLogical(logicalID string) {
	logicalID = strings.TrimSpace(logicalID)
	if logicalID == "" {
		return
	}
	s.acpAliasMu.Lock()
	delete(s.committedACPIDs, logicalID)
	delete(s.warmACPIDs, logicalID)
	for acpID, logID := range s.acpToLogical {
		if logID == logicalID {
			delete(s.acpToLogical, acpID)
			delete(s.warmACPIDs, acpID)
			delete(s.committedACPIDs, acpID)
			s.retiredACPIDs[acpID] = struct{}{}
		}
	}
	s.acpAliasMu.Unlock()
}

func (s *Server) resolveLogicalSessionID(acpID string) string {
	acpID = strings.TrimSpace(acpID)
	if acpID == "" {
		return ""
	}
	s.acpAliasMu.RLock()
	if logID, ok := s.acpToLogical[acpID]; ok && logID != "" {
		s.acpAliasMu.RUnlock()
		return logID
	}
	s.acpAliasMu.RUnlock()
	return acpID
}

func (s *Server) shouldSkipSyncedACPSession(acpID string) bool {
	acpID = strings.TrimSpace(acpID)
	if acpID == "" {
		return false
	}
	s.acpAliasMu.RLock()
	defer s.acpAliasMu.RUnlock()
	if _, ok := s.acpToLogical[acpID]; ok {
		return true
	}
	if _, ok := s.retiredACPIDs[acpID]; ok {
		return true
	}
	if _, ok := s.ephemeralACP[acpID]; ok {
		return true
	}
	if _, ok := s.warmACPIDs[acpID]; ok {
		return true
	}
	return false
}

func (s *Server) registerEphemeralACP(acpID string, fn func(*acp.NormalizedUpdate)) {
	acpID = strings.TrimSpace(acpID)
	if acpID == "" || fn == nil {
		return
	}
	s.acpAliasMu.Lock()
	s.ephemeralACP[acpID] = fn
	delete(s.warmACPIDs, acpID)
	s.acpAliasMu.Unlock()
}

func (s *Server) unregisterEphemeralACP(acpID string) {
	acpID = strings.TrimSpace(acpID)
	if acpID == "" {
		return
	}
	s.acpAliasMu.Lock()
	delete(s.ephemeralACP, acpID)
	delete(s.warmACPIDs, acpID)
	s.retiredACPIDs[acpID] = struct{}{}
	s.acpAliasMu.Unlock()
}

func (s *Server) isEphemeralACPSession(acpID string) bool {
	acpID = strings.TrimSpace(acpID)
	if acpID == "" {
		return false
	}
	s.acpAliasMu.RLock()
	_, ok := s.ephemeralACP[acpID]
	s.acpAliasMu.RUnlock()
	return ok
}

func (s *Server) dispatchEphemeralACPUpdate(upd *acp.NormalizedUpdate) bool {
	if upd == nil || strings.TrimSpace(upd.SessionID) == "" {
		return false
	}
	s.acpAliasMu.RLock()
	fn, ok := s.ephemeralACP[strings.TrimSpace(upd.SessionID)]
	s.acpAliasMu.RUnlock()
	if !ok {
		return false
	}
	if fn != nil {
		fn(upd)
	}
	return true
}

// --- Parked Coordinator (swarm_wait) & Stale Session Status Self-Healing ---

func looksLikeSwarmWaitTool(tool *acp.ToolRawData) bool {
	if tool == nil {
		return false
	}
	name := strings.ToLower(strings.TrimSpace(tool.ToolName))
	if idx := strings.LastIndexAny(name, ":/"); idx >= 0 {
		name = strings.TrimSpace(name[idx+1:])
	}
	if name == "swarm_wait" {
		return true
	}
	titleLow := strings.ToLower(strings.TrimSpace(tool.Title))
	if strings.Contains(titleLow, "swarm_wait") {
		return true
	}
	// Never match arbitrary tool stdout/file contents (which falsely triggers on read_file/grep_search).
	// Only match the structured "waiting for a message" title prefix when no distinct tool name is supplied.
	return name == "" && strings.HasPrefix(titleLow, "waiting for a message")
}

// classifyAndTrackToolLifecycle updates openToolCalls/swarmWaitToolIDs on the active turn
// for sessionID and returns true if this tool update belongs to a swarm_wait call.
func (s *Server) classifyAndTrackToolLifecycle(sessionID string, tool *acp.ToolRawData) bool {
	if tool == nil || sessionID == "" {
		return false
	}
	matched := looksLikeSwarmWaitTool(tool)
	tcID := strings.TrimSpace(tool.ToolCallID)
	statusLow := strings.ToLower(strings.TrimSpace(tool.Status))

	s.turnsMu.Lock()
	defer s.turnsMu.Unlock()
	st, ok := s.activeTurns[sessionID]
	if !ok || st == nil {
		return matched
	}
	if st.swarmWaitToolIDs == nil {
		st.swarmWaitToolIDs = make(map[string]bool)
	}
	if st.openToolCalls == nil {
		st.openToolCalls = make(map[string]bool)
	}
	if tcID != "" {
		if matched {
			st.swarmWaitToolIDs[tcID] = true
		} else if st.swarmWaitToolIDs[tcID] {
			matched = true
		}
		switch statusLow {
		case "pending", "running", "in_progress", "in-progress", "queued", "started", "":
			st.openToolCalls[tcID] = true
		default:
			delete(st.openToolCalls, tcID)
		}
	}
	return matched
}

// evaluateParkOnSwarmWait checks whether a swarm_wait tool event means the coordinator has
// parked waiting for subagents/swarm workers. Returns any dangling open toolCallIDs to settle
// and whether a fresh session_status=idle event should be emitted.
func (s *Server) evaluateParkOnSwarmWait(sessionID string, tool *acp.ToolRawData, at time.Time) (shouldPark bool, danglingTools []string, emitStatus bool) {
	if tool == nil || sessionID == "" {
		return false, nil, false
	}
	statusLow := strings.ToLower(strings.TrimSpace(tool.Status))
	if statusLow == "failed" || statusLow == "error" || statusLow == "cancelled" || statusLow == "canceled" {
		return false, nil, false
	}

	titleLow := strings.ToLower(tool.Title)
	outLow := strings.ToLower(tool.ContentText + " " + string(tool.RawOutput))
	hasWaitPhrase := strings.Contains(titleLow, "waiting for a message") || strings.Contains(outLow, "waiting for a message")

	s.turnsMu.Lock()
	defer s.turnsMu.Unlock()
	st, ok := s.activeTurns[sessionID]
	if !ok || st == nil {
		return false, nil, false
	}

	otherOpenTools := false
	for id := range st.openToolCalls {
		if !st.swarmWaitToolIDs[id] {
			otherOpenTools = true
			break
		}
	}

	shouldPark = hasWaitPhrase || statusLow == "completed" || !otherOpenTools
	if !shouldPark {
		return false, nil, false
	}

	if len(st.openToolCalls) > 0 {
		danglingTools = make([]string, 0, len(st.openToolCalls))
		for id := range st.openToolCalls {
			danglingTools = append(danglingTools, id)
		}
		sort.Strings(danglingTools)
		st.openToolCalls = make(map[string]bool)
	}

	emitStatus = !st.parkedWaitingSubagents
	st.parkedWaitingSubagents = true
	if !st.finishing {
		st.timing.SetWaiting("parked", true, at)
	}
	return true, danglingTools, emitStatus
}

// clearParkedTurnState clears parkedWaitingSubagents if the session has an active parked turn,
// returning true when transitioning from parked -> actively running.
func (s *Server) clearParkedTurnState(sessionID string, at time.Time) bool {
	if sessionID == "" {
		return false
	}
	s.turnsMu.Lock()
	defer s.turnsMu.Unlock()
	st, ok := s.activeTurns[sessionID]
	if !ok || st == nil || !st.parkedWaitingSubagents {
		return false
	}
	st.parkedWaitingSubagents = false
	if !st.finishing {
		st.timing.SetWaiting("parked", false, at)
	}
	return true
}

func (s *Server) isTurnParked(sessionID string) bool {
	s.turnsMu.Lock()
	st, ok := s.activeTurns[sessionID]
	parked := ok && st != nil && st.parkedWaitingSubagents
	s.turnsMu.Unlock()
	return parked
}

func (s *Server) healSingleSessionStatus(ctx context.Context, sess *store.Session) {
	if sess == nil || sess.SessionID == "" {
		return
	}
	hasPerm := len(s.permQueue.ListPendingBySession(sess.SessionID)) > 0
	if hasPerm {
		return
	}
	hasTurn := s.hasActiveTurn(sess.SessionID)
	parked := hasTurn && s.isTurnParked(sess.SessionID)

	if sess.Status == store.StatusRunning && (!hasTurn || parked) {
		_ = s.store.UpdateSessionStatus(ctx, sess.SessionID, store.StatusIdle)
		sess.Status = store.StatusIdle
		if !hasTurn {
			_ = s.reconcileIdleSessionActivity(ctx, sess.SessionID, false)
		}
		return
	}
	if sess.Status == store.StatusWaitingPermission {
		target := store.StatusIdle
		if hasTurn && !parked {
			target = store.StatusRunning
		}
		_ = s.store.UpdateSessionStatus(ctx, sess.SessionID, target)
		sess.Status = target
	}
}

func (s *Server) healStaleSessionStatuses(ctx context.Context, sessions []store.Session) {
	for i := range sessions {
		s.healSingleSessionStatus(ctx, &sessions[i])
	}
}

// --- Transcript, Context Seed & Helper Builders ---

func extractUserTextStartingAt(events []store.Event, idx int) (string, bool) {
	ev := events[idx]
	if ev.Type == "turn.started" {
		var p struct {
			UserMessage string            `json:"user_message"`
			Attachments []json.RawMessage `json:"attachments"`
		}
		if json.Unmarshal(ev.Payload, &p) == nil {
			text := strings.TrimSpace(p.UserMessage)
			return text, text != "" || len(p.Attachments) > 0
		}
		return "", false
	}
	if ev.Type == "session.update" {
		var p struct {
			Kind string `json:"kind"`
			Text string `json:"text"`
		}
		if json.Unmarshal(ev.Payload, &p) == nil && p.Kind == "user_message_chunk" {
			var b strings.Builder
			b.WriteString(p.Text)
			for j := idx + 1; j < len(events); j++ {
				if events[j].Type != "session.update" {
					break
				}
				var next struct {
					Kind string `json:"kind"`
					Text string `json:"text"`
				}
				if json.Unmarshal(events[j].Payload, &next) != nil || next.Kind != "user_message_chunk" {
					break
				}
				b.WriteString(next.Text)
			}
			text := strings.TrimSpace(b.String())
			return text, text != ""
		}
	}
	return "", false
}

type transcriptTurn struct {
	role string
	text string
}

func buildConversationTranscript(events []store.Event, maxRunes int) string {
	var turns []transcriptTurn
	appendTurn := func(role, chunk string, mergeSameRole bool) {
		if chunk == "" {
			return
		}
		if mergeSameRole && len(turns) > 0 && turns[len(turns)-1].role == role {
			turns[len(turns)-1].text += chunk
			return
		}
		turns = append(turns, transcriptTurn{role: role, text: chunk})
	}

	for _, ev := range events {
		switch ev.Type {
		case "turn.started":
			var p struct {
				UserMessage string `json:"user_message"`
			}
			if json.Unmarshal(ev.Payload, &p) == nil {
				msg := strings.TrimSpace(p.UserMessage)
				if msg != "" {
					// Avoid duplicating if the previous turn was identical replayed user_message_chunk.
					if len(turns) == 0 || turns[len(turns)-1].role != "User" || strings.TrimSpace(turns[len(turns)-1].text) != msg {
						appendTurn("User", msg, false)
					}
				}
			}
		case "session.update":
			var p struct {
				Kind string `json:"kind"`
				Text string `json:"text"`
			}
			if json.Unmarshal(ev.Payload, &p) != nil {
				continue
			}
			switch p.Kind {
			case "user_message_chunk":
				appendTurn("User", p.Text, true)
			case "message_chunk":
				appendTurn("Assistant", p.Text, true)
			}
		}
	}

	if len(turns) == 0 {
		return ""
	}

	var rendered []string
	for _, t := range turns {
		txt := strings.TrimSpace(t.text)
		if txt == "" {
			continue
		}
		rendered = append(rendered, fmt.Sprintf("%s: %s", t.role, txt))
	}
	if len(rendered) == 0 {
		return ""
	}

	joined := strings.Join(rendered, "\n\n")
	if maxRunes <= 0 {
		return joined
	}
	runes := []rune(joined)
	if len(runes) <= maxRunes {
		return joined
	}
	// Keep the most recent tail of the conversation cleanly within maxRunes.
	const marker = "... [earlier conversation truncated] ...\n\n"
	markerRunes := len([]rune(marker))
	if maxRunes <= markerRunes+64 {
		return string(runes[len(runes)-maxRunes:])
	}
	tail := string(runes[len(runes)-(maxRunes-markerRunes):])
	if nl := strings.Index(tail, "\n"); nl >= 0 && nl < 200 {
		tail = strings.TrimLeft(tail[nl+1:], "\n")
	}
	return marker + tail
}

func buildContextSeed(events []store.Event, maxRunes int) string {
	transcript := buildConversationTranscript(events, maxRunes)
	if strings.TrimSpace(transcript) == "" {
		return ""
	}
	return "[Restored prior conversation context — continue seamlessly from this point]\n" +
		transcript +
		"\n[End of restored prior conversation context]"
}

func prependContextSeed(blocks []acp.PromptBlock, seed string) []acp.PromptBlock {
	seed = strings.TrimSpace(seed)
	if seed == "" {
		return blocks
	}
	out := make([]acp.PromptBlock, len(blocks))
	copy(out, blocks)
	for i := range out {
		if out[i].Type == "text" {
			out[i].Text = seed + "\n\nCurrent user message:\n" + out[i].Text
			return out
		}
	}
	return append([]acp.PromptBlock{{Type: "text", Text: seed}}, out...)
}

func buildBtwPrompt(events []store.Event, question string) string {
	transcript := buildConversationTranscript(events, maxBtwContextRunes)
	var b strings.Builder
	b.WriteString("You are answering a quick side-question (\"/btw\") about an ongoing conversation.\n")
	b.WriteString("Answer concisely and directly based on the conversation context below. Do NOT modify files or run mutating commands.\n")
	if transcript != "" {
		b.WriteString("\n<conversation_context>\n")
		b.WriteString(transcript)
		b.WriteString("\n</conversation_context>\n")
	}
	b.WriteString("\nSide question: ")
	b.WriteString(strings.TrimSpace(question))
	return b.String()
}

func extractLastActivityJSON(events []store.Event) string {
	for i := len(events) - 1; i >= 0; i-- {
		if events[i].Type != "session.update" {
			continue
		}
		var p struct {
			Kind     string          `json:"kind"`
			Activity json.RawMessage `json:"activity"`
		}
		if json.Unmarshal(events[i].Payload, &p) == nil && p.Kind == "agent_activity_update" && len(p.Activity) > 0 {
			return string(p.Activity)
		}
	}
	return ""
}

func (s *Server) applyInheritedSessionConfig(ctx context.Context, acpSessionID string, meta *acp.SessionMeta, model, thinkingLevel, mode string) *acp.SessionMeta {
	model = strings.TrimSpace(model)
	thinkingLevel = strings.TrimSpace(thinkingLevel)
	mode = strings.TrimSpace(mode)
	if mode != "" && !modeSupportedByMeta(meta, mode) {
		mode = ""
	}
	if model == "" && thinkingLevel == "" && mode == "" {
		return meta
	}
	updated, err := s.acpMgr.SetConfig(ctx, acpSessionID, model, thinkingLevel, mode)
	if err != nil {
		s.logger.Warn("apply inherited config on fresh ACP session failed; continuing with defaults",
			"acp_session_id", acpSessionID,
			"model", model,
			"thinking_level", thinkingLevel,
			"mode", mode,
			"err", err,
		)
		return meta
	}
	if updated != nil {
		return updated
	}
	return meta
}

func (s *Server) startFreshTurnOnIdleSession(ctx context.Context, sess *store.Session, text string, attSummaries []map[string]any, blocks []acp.PromptBlock) string {
	if s.shuttingDown.Load() {
		return ""
	}
	turnCtx, turnCancel := context.WithCancel(context.Background())
	st := &sessionTurnState{
		gen:              1,
		inFlight:         1,
		lastUserMessage:  text,
		startedAt:        time.Now().UTC(),
		swarmWaitToolIDs: make(map[string]bool),
		openToolCalls:    make(map[string]bool),
		cancels:          map[uint64]context.CancelFunc{1: turnCancel},
		done:             make(chan struct{}),
	}
	s.lockTurnsForStart()
	if s.shuttingDown.Load() {
		s.turnsMu.Unlock()
		turnCancel()
		return ""
	}
	s.activeTurns[sess.SessionID] = st
	s.turnsMu.Unlock()

	turnID := "turn_" + randomHex(8)
	_ = s.store.UpdateSessionStatus(ctx, sess.SessionID, store.StatusRunning)
	s.emitEvent(sess.SessionID, "turn.started", map[string]any{
		"turn_id":      turnID,
		"user_message": text,
		"attachments":  attSummaries,
	})
	go s.runTurn(turnCtx, turnCancel, *sess, turnID, blocks, 1, st)
	return turnID
}

// --- Stage 2 REST Handlers ---

// handleRewindSession handles POST /api/v1/sessions/{id}/rewind.
func (s *Server) handleRewindSession(w http.ResponseWriter, r *http.Request) {
	sessionID := strings.TrimSpace(r.PathValue("id"))
	var req struct {
		TargetSeq     int64    `json:"target_seq"`
		EditText      string   `json:"edit_text"`
		AttachmentIDs []string `json:"attachment_ids"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	if req.TargetSeq <= 0 {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "target_seq must be > 0")
		return
	}
	req.EditText = strings.TrimSpace(req.EditText)

	ctx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
	defer cancel()
	release, ok := s.beginSessionOperation(w, sessionID, true)
	if !ok {
		return
	}
	defer release()

	sess, err := s.store.GetSession(ctx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	// Validate edit_text / attachment_ids BEFORE mutating session events.
	var (
		editBlocks   []acp.PromptBlock
		attSummaries []map[string]any
		hasEditSend  = req.EditText != "" || len(req.AttachmentIDs) > 0
	)
	if hasEditSend {
		editBlocks, attSummaries, err = s.buildPromptBlocks(ctx, sessionID, req.EditText, req.AttachmentIDs)
		if err != nil {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
	}

	// Validate against this session's transcript before cancelling work or changing history.
	allEvents, err := s.store.ListSessionEventsAll(ctx, sessionID)
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}
	target := sort.Search(len(allEvents), func(i int) bool { return allEvents[i].Seq >= req.TargetSeq })
	if target == len(allEvents) || allEvents[target].Seq != req.TargetSeq {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "target_seq does not identify a user message in this session")
		return
	}
	restoredText, validTarget := extractUserTextStartingAt(allEvents, target)
	if !validTarget {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "target_seq does not identify a user message in this session")
		return
	}
	prefixEvents := allEvents[:target]
	seed := buildContextSeed(prefixEvents, maxContextSeedRunes)

	// Prepare the replacement before interrupting the current session.
	safeCwd := s.resolveSafeActivateCwd(ctx, sess, "")
	if safeCwd != "" {
		var pathErr error
		safeCwd, pathErr = config.EnsureSafeWorkspaceDir(safeCwd)
		if pathErr != nil {
			writeError(w, http.StatusForbidden, CodeForbiddenPath, "unsafe session workspace")
			return
		}
	}
	ctx, endOperation, admitted := s.admitSessionCreate(ctx)
	if !admitted {
		writeError(w, http.StatusServiceUnavailable, CodeInternalError, "server is shutting down")
		return
	}
	defer endOperation()
	endCreate := s.beginSessionCreate()
	meta, err := s.acpMgr.NewSessionInPool(ctx, safeCwd, sess.Pool)
	endCreate()
	if err != nil {
		s.writeACPError(w, err)
		return
	}
	createdClient, createdGen, createdPool := s.acpMgr.SessionOwner(meta.SessionID)
	oldACPID := effectiveACPSessionID(sess)
	if meta.SessionID == oldACPID {
		writeError(w, http.StatusBadGateway, CodeInternalError, "ACP reused the current session ID during rewind")
		return
	}
	s.acpDiscoveryMu.Lock()
	s.acpRewindMu.Lock()
	s.markRetiredACPSession(meta.SessionID)
	s.acpRewindMu.Unlock()
	s.acpDiscoveryMu.Unlock()
	committed := false
	defer func() {
		if !committed {
			cleanupCtx, cleanupCancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cleanupCancel()
			s.disposeSession(cleanupCtx, meta.SessionID, createdPool, createdGen, createdClient, true)
		}
	}()
	meta = s.applyInheritedSessionConfig(ctx, meta.SessionID, meta, sess.Model, sess.ThinkingLevel, sess.Mode)

	if done := s.cancelActiveTurn(sessionID, true); done != nil {
		s.permQueue.CancelSession(sessionID)
		cancelCtx, cancelTurn := context.WithTimeout(ctx, 5*time.Second)
		_ = s.acpMgr.Cancel(cancelCtx, oldACPID)
		select {
		case <-done:
		case <-cancelCtx.Done():
			cancelTurn()
			writeError(w, http.StatusRequestTimeout, CodeSessionBusy, "timed out cancelling active turn before rewind")
			return
		}
		cancelTurn()
	}

	rewound := *sess
	rewound.ACPSessionID = meta.SessionID
	rewound.ContextSeed = seed
	rewound.Model = firstNonEmptyString(meta.CurrentModel, sess.Model)
	rewound.ThinkingLevel = firstNonEmptyString(meta.CurrentThinkingLevel, sess.ThinkingLevel)
	rewound.Mode = firstNonEmptyString(meta.CurrentModeID, sess.Mode)
	rewound.Status = store.StatusIdle
	rewound.AgentActivityJSON = extractLastActivityJSON(prefixEvents)
	rewound.ContextUsage = nil
	rewound.Metrics = store.SessionMetricsFromEvents(prefixEvents)

	s.acpDiscoveryMu.Lock()
	s.acpRewindMu.Lock()
	s.eventMu.Lock()
	ev, err := s.store.RewindSession(ctx, req.TargetSeq, oldACPID, restoredText, rewound)
	if err != nil {
		s.eventMu.Unlock()
		s.acpRewindMu.Unlock()
		s.acpDiscoveryMu.Unlock()
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}
	committed = true
	s.bindACPSessionAlias(sessionID, meta.SessionID, oldACPID)
	s.acpMgr.MirrorAvailableCommands(meta.SessionID, sessionID)
	s.activityMu.Lock()
	delete(s.activityTrackers, sessionID)
	s.activityMu.Unlock()
	s.promptQueue.ClearSession(sessionID)
	s.hub.Broadcast(ev)
	s.eventMu.Unlock()
	s.replaySessionCommands(sessionID, meta.SessionID)
	s.acpRewindMu.Unlock()
	s.acpDiscoveryMu.Unlock()
	s.permQueue.CancelSession(sessionID)
	if oldACPID != "" {
		closeCtx, closeCancel := context.WithTimeout(context.Background(), 5*time.Second)
		_ = s.acpMgr.CloseSession(closeCtx, oldACPID)
		closeCancel()
	}

	sess = &rewound
	if refreshed, rerr := s.store.GetSession(ctx, sessionID); rerr == nil && refreshed != nil {
		sess = refreshed
	}

	turnID := ""
	if hasEditSend {
		turnID = s.startFreshTurnOnIdleSession(ctx, sess, req.EditText, attSummaries, editBlocks)
		if refreshed, rerr := s.store.GetSession(ctx, sessionID); rerr == nil && refreshed != nil {
			sess = refreshed
		}
	}

	resp := map[string]any{
		"session":          sess,
		"rewound_to_seq":   req.TargetSeq,
		"rewind_event_seq": ev.Seq,
		"restored_text":    restoredText,
	}
	if turnID != "" {
		resp["turn_id"] = turnID
	}
	writeJSON(w, http.StatusOK, resp)
}

// handleForkSession handles POST /api/v1/sessions/{id}/fork.
func (s *Server) handleForkSession(w http.ResponseWriter, r *http.Request) {
	srcID := strings.TrimSpace(r.PathValue("id"))
	var req struct {
		UpToSeq       int64  `json:"up_to_seq"`
		Title         string `json:"title"`
		BranchLabel   string `json:"branch_label"`
		InitialPrompt string `json:"initial_prompt"`
	}
	if r.Body != nil {
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4<<20)).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
			return
		}
	}
	req.Title = strings.TrimSpace(req.Title)
	req.BranchLabel = strings.TrimSpace(req.BranchLabel)
	req.InitialPrompt = strings.TrimSpace(req.InitialPrompt)

	ctx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
	defer cancel()
	release, ok := s.beginSessionOperation(w, srcID, false)
	if !ok {
		return
	}
	defer release()

	src, err := s.store.GetSession(ctx, srcID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", srcID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	prefixEvents, err := s.store.ListSessionEventsUpTo(ctx, srcID, req.UpToSeq)
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	branchFromSeq := req.UpToSeq
	if branchFromSeq <= 0 && len(prefixEvents) > 0 {
		branchFromSeq = prefixEvents[len(prefixEvents)-1].Seq
	}
	seed := buildContextSeed(prefixEvents, maxContextSeedRunes)

	safeCwd := s.resolveSafeActivateCwd(ctx, src, "")
	if safeCwd != "" {
		var pathErr error
		safeCwd, pathErr = config.EnsureSafeWorkspaceDir(safeCwd)
		if pathErr != nil {
			writeError(w, http.StatusForbidden, CodeForbiddenPath, "unsafe session workspace")
			return
		}
	}
	ctx, endOperation, admitted := s.admitSessionCreate(ctx)
	if !admitted {
		writeError(w, http.StatusServiceUnavailable, CodeInternalError, "server is shutting down")
		return
	}
	defer endOperation()
	endCreate := s.beginSessionCreate()
	meta, err := s.acpMgr.NewSessionInPool(ctx, safeCwd, src.Pool)
	endCreate()
	if err != nil {
		s.writeACPError(w, err)
		return
	}
	createdClient, createdGen, createdPool := s.acpMgr.SessionOwner(meta.SessionID)
	s.acpDiscoveryMu.Lock()
	s.acpRewindMu.Lock()
	s.markRetiredACPSession(meta.SessionID)
	s.acpRewindMu.Unlock()
	s.acpDiscoveryMu.Unlock()
	committed := false
	defer func() {
		if !committed {
			closeCtx, closeCancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer closeCancel()
			s.disposeSession(closeCtx, meta.SessionID, createdPool, createdGen, createdClient, true)
		}
	}()
	releaseBranch, ok := s.beginSessionOperation(w, meta.SessionID, true)
	if !ok {
		return
	}
	defer releaseBranch()
	meta = s.applyInheritedSessionConfig(ctx, meta.SessionID, meta, src.Model, src.ThinkingLevel, src.Mode)

	branchLabel := req.BranchLabel
	if branchLabel == "" {
		branchLabel = "Branch"
	}
	title := req.Title
	if title == "" {
		baseTitle := strings.TrimSpace(src.Title)
		if baseTitle == "" {
			title = "Forked Session"
		} else {
			title = baseTitle + " (" + branchLabel + ")"
		}
	}

	modelVal := firstNonEmptyString(meta.CurrentModel, src.Model)
	thinkingVal := firstNonEmptyString(meta.CurrentThinkingLevel, src.ThinkingLevel)
	modeVal := firstNonEmptyString(meta.CurrentModeID, src.Mode)

	now := time.Now().UTC()
	newSess := store.Session{
		SessionID:         meta.SessionID,
		ProjectID:         src.ProjectID,
		Cwd:               safeCwd,
		Pool:              src.Pool,
		Title:             title,
		Status:            store.StatusIdle,
		Model:             modelVal,
		ThinkingLevel:     thinkingVal,
		Mode:              modeVal,
		AutoApproveAll:    src.AutoApproveAll,
		ParentSessionID:   src.SessionID,
		BranchFromSeq:     branchFromSeq,
		BranchLabel:       branchLabel,
		ACPSessionID:      meta.SessionID,
		ContextSeed:       seed,
		Metrics:           store.SessionMetricsFromEvents(prefixEvents),
		AgentActivityJSON: extractLastActivityJSON(prefixEvents),
		CreatedAt:         now,
		UpdatedAt:         now,
	}
	s.acpDiscoveryMu.Lock()
	s.acpRewindMu.Lock()
	s.eventMu.Lock()
	ev, err := s.store.CreateSessionBranch(ctx, newSess, prefixEvents)
	if err == nil {
		committed = true
		s.bindACPSessionAlias(newSess.SessionID, newSess.SessionID, "")
		s.hub.Broadcast(ev)
	}
	s.eventMu.Unlock()
	if err == nil {
		s.replaySessionCommands(newSess.SessionID, newSess.SessionID)
	}
	s.acpRewindMu.Unlock()
	s.acpDiscoveryMu.Unlock()
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	turnID := ""
	if req.InitialPrompt != "" {
		blocks := []acp.PromptBlock{{Type: "text", Text: req.InitialPrompt}}
		turnID = s.startFreshTurnOnIdleSession(ctx, &newSess, req.InitialPrompt, nil, blocks)
	}

	if refreshed, rerr := s.store.GetSession(ctx, newSess.SessionID); rerr == nil && refreshed != nil {
		newSess = *refreshed
	}

	resp := map[string]any{
		"session":         newSess,
		"session_id":      newSess.SessionID,
		"branch_from_seq": branchFromSeq,
	}
	if turnID != "" {
		resp["turn_id"] = turnID
	}
	writeJSON(w, http.StatusCreated, resp)
}

// handleListSessionBranches handles GET /api/v1/sessions/{id}/branches.
func (s *Server) handleListSessionBranches(w http.ResponseWriter, r *http.Request) {
	sessionID := strings.TrimSpace(r.PathValue("id"))
	ctx, cancel := context.WithTimeout(r.Context(), 10*time.Second)
	defer cancel()

	cur, err := s.store.GetSession(ctx, sessionID)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, http.StatusNotFound, CodeNotFound, fmt.Sprintf("session %q not found", sessionID))
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	allSessions, err := s.store.ListSessions(ctx, "")
	if err != nil {
		writeError(w, http.StatusInternalServerError, CodeInternalError, err.Error())
		return
	}

	byID := make(map[string]store.Session, len(allSessions))
	children := make(map[string][]string)
	for _, sess := range allSessions {
		byID[sess.SessionID] = sess
		if pid := strings.TrimSpace(sess.ParentSessionID); pid != "" {
			children[pid] = append(children[pid], sess.SessionID)
		}
	}

	// Walk upwards along parent_session_id to find the root of this branch tree.
	rootID := cur.SessionID
	visitedUp := map[string]bool{rootID: true}
	for depth := 0; depth < 64; depth++ {
		node, ok := byID[rootID]
		if !ok {
			break
		}
		pid := strings.TrimSpace(node.ParentSessionID)
		if pid == "" || visitedUp[pid] {
			break
		}
		if _, parentExists := byID[pid]; !parentExists {
			break
		}
		visitedUp[pid] = true
		rootID = pid
	}

	// BFS downwards from rootID to gather every branch sharing this root.
	branches := make([]store.Session, 0)
	seen := map[string]bool{rootID: true}
	queue := []string{rootID}
	for len(queue) > 0 {
		id := queue[0]
		queue = queue[1:]
		if sess, ok := byID[id]; ok {
			branches = append(branches, sess)
		}
		for _, cid := range children[id] {
			if !seen[cid] {
				seen[cid] = true
				queue = append(queue, cid)
			}
		}
	}

	s.healStaleSessionStatuses(ctx, branches)
	s.enrichSessionsAttention(ctx, branches)
	sort.Slice(branches, func(i, j int) bool {
		if !branches[i].CreatedAt.Equal(branches[j].CreatedAt) {
			return branches[i].CreatedAt.Before(branches[j].CreatedAt)
		}
		return branches[i].SessionID < branches[j].SessionID
	})

	writeJSON(w, http.StatusOK, map[string]any{
		"root_session_id":    rootID,
		"current_session_id": sessionID,
		"branches":           branches,
	})
}

// handleBtwSession handles POST /api/v1/sessions/{id}/btw.
// Runs a completely ephemeral side-question against a fresh official `agy acp` session
// without interrupting any active turn or writing any events to the main session.
func (s *Server) handleBtwSession(w http.ResponseWriter, r *http.Request) {
	if s.IsACPStarting() {
		writeAgyStartingError(w)
		return
	}
	sessionID := strings.TrimSpace(r.PathValue("id"))
	var req struct {
		Question string `json:"question"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	req.Question = strings.TrimSpace(req.Question)
	if req.Question == "" {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "question is required")
		return
	}

	ctx, cancel := context.WithTimeout(r.Context(), 120*time.Second)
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
	btwPrompt := buildBtwPrompt(events, req.Question)

	safeCwd := s.resolveSafeActivateCwd(ctx, sess, "")
	if safeCwd != "" {
		var pathErr error
		safeCwd, pathErr = config.EnsureSafeWorkspaceDir(safeCwd)
		if pathErr != nil {
			writeError(w, http.StatusForbidden, CodeForbiddenPath, "unsafe session workspace")
			return
		}
	}
	ctx, endOperation, admitted := s.admitSessionCreate(ctx)
	if !admitted {
		writeError(w, http.StatusServiceUnavailable, CodeInternalError, "server is shutting down")
		return
	}
	defer endOperation()
	endCreate := s.beginSessionCreate()
	meta, err := s.acpMgr.NewSessionInPool(ctx, safeCwd, sess.Pool)
	endCreate()
	if err != nil {
		s.writeACPError(w, err)
		return
	}
	createdClient, createdGen, createdPool := s.acpMgr.SessionOwner(meta.SessionID)
	ephemeralID := meta.SessionID

	var (
		ansMu sync.Mutex
		ans   strings.Builder
	)
	s.acpDiscoveryMu.Lock()
	s.registerEphemeralACP(ephemeralID, func(upd *acp.NormalizedUpdate) {
		if upd == nil || upd.Kind != "message_chunk" || upd.Payload == nil {
			return
		}
		if txt, ok := upd.Payload["text"].(string); ok && txt != "" {
			ansMu.Lock()
			ans.WriteString(txt)
			ansMu.Unlock()
		}
	})
	s.acpDiscoveryMu.Unlock()
	defer func() {
		s.acpRewindMu.Lock()
		s.unregisterEphemeralACP(ephemeralID)
		s.acpRewindMu.Unlock()
		if ctx.Err() != nil && s.acpMgr != nil {
			cancelCtx, cancelDone := context.WithTimeout(context.Background(), 3*time.Second)
			_ = s.acpMgr.Cancel(cancelCtx, ephemeralID)
			cancelDone()
		}
		closeCtx, closeCancel := context.WithTimeout(context.Background(), 10*time.Second)
		s.disposeSession(closeCtx, ephemeralID, createdPool, createdGen, createdClient, true)
		closeCancel()
	}()

	if strings.TrimSpace(sess.Model) != "" {
		_ = s.applyInheritedSessionConfig(ctx, ephemeralID, meta, sess.Model, "", "")
	}

	startedAt := time.Now().UTC()
	res, err := s.acpMgr.Prompt(ctx, ephemeralID, []acp.PromptBlock{{Type: "text", Text: btwPrompt}})
	if err != nil {
		s.writeACPError(w, err)
		return
	}
	durationMs := time.Since(startedAt).Milliseconds()
	if durationMs == 0 && time.Since(startedAt) > 0 {
		durationMs = 1
	}

	ansMu.Lock()
	answerText := strings.TrimSpace(ans.String())
	ansMu.Unlock()

	resp := map[string]any{
		"question":    req.Question,
		"answer":      answerText,
		"duration_ms": durationMs,
	}
	if res != nil && res.Usage != nil {
		resp["usage"] = res.Usage
	}
	writeJSON(w, http.StatusOK, resp)
}
