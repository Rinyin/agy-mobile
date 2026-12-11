package agentviz

import (
	"encoding/json"
	"fmt"
	"io"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	maxPromptRunes            = 600
	maxLastUpdateRunes        = 600
	maxMessageRunes           = 8000
	maxEmbeddedJSONAttempts   = 32
	maxEmbeddedJSONTotalBytes = 512 * 1024
)

var (
	reConversationID = regexp.MustCompile(`(?i)(?:conversation[_\s-]?id|session[_\s-]?id|subagent[_\s-]?id|worker[_\s-]?session[_\s-]?id|child[_\s-]?session[_\s-]?id)\s*["']?\s*[:=]\s*["']?([a-zA-Z0-9_-]{6,})["']?`)
	reSeqNumber      = regexp.MustCompile(`(?i)(?:"seq"\s*:\s*|#|\bseq\s*[:=]\s*)(\d+)`)
)

// ApplyToolEvent incrementally updates act from a single ACP tool_call or tool_call_update event.
// Strictly ToS-compliant: reads ONLY the supplied ToolEvent fields (never touches disk or ~/.gemini/).
// Returns changed=true whenever act was mutated in a meaningful way.
func ApplyToolEvent(act *AgentActivity, ev ToolEvent, now time.Time) bool {
	return applyToolEventWithState(act, ev, now, nil, nil)
}

func applyToolEventWithBriefs(act *AgentActivity, ev ToolEvent, now time.Time, memberBriefs map[string]string) bool {
	return applyToolEventWithState(act, ev, now, memberBriefs, nil)
}

func applyToolEventWithState(act *AgentActivity, ev ToolEvent, now time.Time, memberBriefs map[string]string, idx *trackerIndexes) bool {
	if act == nil {
		return false
	}
	Normalize(act)
	if now.IsZero() {
		now = time.Now().UTC()
	} else {
		now = now.UTC()
	}
	ts := now.Format(time.RFC3339)

	inMap := parseInputMap(ev.RawInput)
	outMap, outText := parseOutputMapAndText(ev.RawOutput, ev.ContentText)
	metaMap := parseInputMap(ev.Meta)

	tool := resolveCanonicalTool(ev.ToolName, ev.Title, inMap, outMap, act, ev.ToolCallID)
	if tool == "" {
		// Non-swarm tools (e.g. read_file on a worker's brain artifact path in official ACP replay)
		// may still carry worker conversation UUIDs in Locations/Title/RawInput/Meta.
		if act.Swarm != nil && correlateToolEventBrainRefs(act.Swarm, ev, inMap, outMap, metaMap, outText, memberBriefs) {
			act.Swarm.UpdatedAt = ts
			act.UpdatedAt = ts
			return true
		}
		return false
	}

	var changed bool
	switch tool {
	case "invoke_subagent":
		changed = applyInvokeSubagent(act, ev, inMap, outMap, metaMap, outText, ts, idx)
	case "manage_subagents":
		changed = applyManageSubagents(act, ev, inMap, outMap, outText, ts, idx)
	case "send_message":
		changed = applySendMessage(act, ev, inMap, outMap, outText, ts, idx)
	case "swarm":
		changed = applySwarm(act, ev, inMap, outMap, metaMap, outText, ts, memberBriefs, idx)
	case "post_message":
		changed = applyPostMessage(act, ev, inMap, outMap, outText, ts, memberBriefs)
	case "read_board":
		changed = applyReadBoard(act, ev, inMap, outMap, outText, ts, memberBriefs, idx)
	case "swarm_wait":
		changed = applySwarmWait(act, ev, inMap, outMap, outText, ts, memberBriefs, idx)
	case "write_plan":
		changed = applyWritePlan(act, ev, inMap, outText, ts)
	default:
		return false
	}

	if changed {
		act.UpdatedAt = ts
	}
	return changed
}

// ReconcileIdle reconciles stale "working" Swarm members and "running" subagents
// when the parent ACP session is no longer running (e.g. idle/error after session/load
// replay, bridge restart, or clean turn completion without an active swarm_wait).
//   - Sets act.Swarm.Active = false and transitions "working" members -> "waiting"
//     (preserving "stopped" and "killed").
//   - Transitions "running" subagents -> "completed" (preserving "failed" and "killed").
//
// Returns true only if at least one field actually changed (updating timestamps accordingly).
func ReconcileIdle(act *AgentActivity, now time.Time) bool {
	if act == nil {
		return false
	}
	if now.IsZero() {
		now = time.Now().UTC()
	} else {
		now = now.UTC()
	}
	ts := now.Format(time.RFC3339)

	changed := false
	for i := range act.Subagents {
		if strings.EqualFold(act.Subagents[i].Status, "running") {
			act.Subagents[i].Status = "completed"
			act.Subagents[i].UpdatedAt = ts
			changed = true
		}
	}

	if act.Swarm != nil {
		swarmChanged := false
		if act.Swarm.Active {
			act.Swarm.Active = false
			swarmChanged = true
		}
		for i := range act.Swarm.Members {
			if strings.EqualFold(act.Swarm.Members[i].State, "working") {
				act.Swarm.Members[i].State = "waiting"
				swarmChanged = true
			}
		}
		if swarmChanged {
			act.Swarm.UpdatedAt = ts
			changed = true
		}
	}

	if changed {
		act.UpdatedAt = ts
	}
	return changed
}

type trackerIndexes struct {
	memberByLower map[string]int
	memberLen     int
	subByID       map[string]int
	subByToolCall map[string]int
	subLen        int
}

func (idx *trackerIndexes) ensureMembers(members []SwarmMember) {
	if idx == nil {
		return
	}
	if idx.memberByLower != nil && idx.memberLen == len(members) {
		return
	}
	idx.rebuildMembers(members)
}

func (idx *trackerIndexes) rebuildMembers(members []SwarmMember) {
	if idx == nil {
		return
	}
	m := make(map[string]int, len(members))
	for i := range members {
		key := strings.ToLower(strings.TrimSpace(members[i].Name))
		if key != "" {
			if _, exists := m[key]; !exists {
				m[key] = i
			}
		}
	}
	idx.memberByLower = m
	idx.memberLen = len(members)
}

func (idx *trackerIndexes) ensureSubagents(subs []SubagentInfo) {
	if idx == nil {
		return
	}
	if idx.subByID != nil && idx.subLen == len(subs) {
		return
	}
	idx.rebuildSubagents(subs)
}

func (idx *trackerIndexes) rebuildSubagents(subs []SubagentInfo) {
	if idx == nil {
		return
	}
	byID := make(map[string]int, len(subs))
	byTC := make(map[string]int, len(subs))
	for i := range subs {
		if subs[i].ID != "" {
			if _, exists := byID[subs[i].ID]; !exists {
				byID[subs[i].ID] = i
			}
		}
		if subs[i].ToolCallID != "" {
			if _, exists := byTC[subs[i].ToolCallID]; !exists {
				byTC[subs[i].ToolCallID] = i
			}
		}
	}
	idx.subByID = byID
	idx.subByToolCall = byTC
	idx.subLen = len(subs)
}

// Tracker is a thread-safe stateful wrapper around ApplyToolEvent that correlates
// tool_call inputs with subsequent tool_call_update outputs using ToolCallID.
type Tracker struct {
	mu      sync.Mutex
	act     *AgentActivity
	pending map[string]cachedToolCall
	briefs  map[string]string // lower(memberName) -> captured brief text for artifact correlation
	idx     *trackerIndexes
}

type cachedToolCall struct {
	toolName string
	title    string
	rawInput json.RawMessage
}

// NewTracker constructs a thread-safe Tracker initialized from initial (or empty if nil).
func NewTracker(initial *AgentActivity) *Tracker {
	return &Tracker{
		act:     Clone(initial),
		pending: make(map[string]cachedToolCall),
		briefs:  make(map[string]string),
		idx:     &trackerIndexes{},
	}
}

// Apply merges any previously seen tool_call metadata for ev.ToolCallID and applies ev.
func (t *Tracker) Apply(ev ToolEvent, now time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()

	if id := strings.TrimSpace(ev.ToolCallID); id != "" {
		if prev, ok := t.pending[id]; ok {
			if strings.TrimSpace(ev.ToolName) == "" {
				ev.ToolName = prev.toolName
			}
			if strings.TrimSpace(ev.Title) == "" {
				ev.Title = prev.title
			}
			if len(ev.RawInput) == 0 && len(prev.rawInput) > 0 {
				ev.RawInput = prev.rawInput
			}
		}
		// Cache or refresh metadata until terminal completion.
		cur := cachedToolCall{
			toolName: ev.ToolName,
			title:    ev.Title,
			rawInput: cloneRaw(ev.RawInput),
		}
		st := normalizeToolCallStatus(ev.Status)
		if st == "completed" || st == "failed" {
			delete(t.pending, id)
		} else {
			// Cap map size defensively against leaked unfinished calls.
			if len(t.pending) > 512 {
				for k := range t.pending {
					delete(t.pending, k)
					break
				}
			}
			t.pending[id] = cur
		}
	}

	return applyToolEventWithState(t.act, ev, now, t.briefs, t.idx)
}

// CorrelateWithSessionList backfills missing Swarm member ConversationIDs using ONLY
// official ACP session/list entries (worktree cwd or unique title matches).
func (t *Tracker) CorrelateWithSessionList(parentSessionID, parentCwd string, items []SessionRef, now time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	if CorrelateWithSessionList(t.act, parentSessionID, parentCwd, items) {
		if now.IsZero() {
			now = time.Now().UTC()
		} else {
			now = now.UTC()
		}
		ts := now.Format(time.RFC3339)
		if t.act.Swarm != nil {
			t.act.Swarm.UpdatedAt = ts
		}
		t.act.UpdatedAt = ts
		return true
	}
	return false
}

// BackfillFromToolSummary backfills Swarm member ConversationIDs from persisted SQLite
// tool event summaries under the Tracker mutex.
func (t *Tracker) BackfillFromToolSummary(parentSessionID, title, inputSummary, output string, now time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	if BackfillFromToolSummary(t.act, parentSessionID, title, inputSummary, output) {
		if now.IsZero() {
			now = time.Now().UTC()
		} else {
			now = now.UTC()
		}
		ts := now.Format(time.RFC3339)
		if t.act.Swarm != nil {
			t.act.Swarm.UpdatedAt = ts
		}
		t.act.UpdatedAt = ts
		return true
	}
	return false
}

// Activity returns a deep-copied snapshot safe for JSON serialization or broadcasting.
func (t *Tracker) Activity() *AgentActivity {
	t.mu.Lock()
	defer t.mu.Unlock()
	return Clone(t.act)
}

// Summary returns lightweight summary counters for the current activity state.
func (t *Tracker) Summary() ActivitySummary {
	t.mu.Lock()
	defer t.mu.Unlock()
	return Summary(t.act)
}

// ReconcileIdle reconciles stale "working"/"running" states on the tracked activity
// when the owning session is idle, clearing any pending tool-call correlation entries.
func (t *Tracker) ReconcileIdle(now time.Time) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	if len(t.pending) > 0 {
		clear(t.pending)
	}
	return ReconcileIdle(t.act, now)
}

// --- Tool identification ---

func resolveCanonicalTool(toolName, title string, inMap, outMap map[string]any, act *AgentActivity, toolCallID string) string {
	candidates := []string{
		normalizeName(toolName),
		normalizeName(extractToolNameFromTitle(title)),
	}
	for _, c := range candidates {
		switch c {
		case "invoke_subagent", "subagent_invoke", "spawn_subagent":
			return "invoke_subagent"
		case "manage_subagents", "manage_subagent":
			return "manage_subagents"
		case "send_message":
			return "send_message"
		case "swarm":
			return "swarm"
		case "post_message":
			return "post_message"
		case "read_board":
			return "read_board"
		case "swarm_wait":
			return "swarm_wait"
		case "write_file", "write_to_file", "edit_file", "create_file", "save_file":
			if isSwarmPlanWrite(inMap, title) {
				return "write_plan"
			}
			return ""
		}
	}

	// Title-based / plan-path detection when ACP only emits kind ("edit"/"other") as tool_name.
	if isSwarmPlanWrite(inMap, title) {
		return "write_plan"
	}

	// Match existing subagent by ToolCallID on tool_call_update when toolName is omitted.
	if id := strings.TrimSpace(toolCallID); id != "" && act != nil {
		for i := range act.Subagents {
			if act.Subagents[i].ToolCallID == id {
				return "invoke_subagent"
			}
		}
	}

	// Signature inference from input/output maps for bare tool_call_update payloads.
	if inMap != nil {
		if _, hasAction := getStringOK(inMap, "action"); hasAction {
			actVal := strings.ToLower(getString(inMap, "action"))
			if _, hasBrief := getStringOK(inMap, "brief"); hasBrief {
				return "swarm"
			}
			if _, hasTitle := getStringOK(inMap, "title"); hasTitle && actVal == "title" {
				return "swarm"
			}
			if actVal == "kill_all" {
				return "manage_subagents"
			}
		}
		if getString(inMap, "recipient", "Recipient") != "" && getString(inMap, "message", "Message", "text", "content") != "" {
			return "send_message"
		}
		if getString(inMap, "subagent_type", "subagentType", "type_name", "typeName", "SubagentType", "TypeName") != "" {
			return "invoke_subagent"
		}
	}

	if outMap != nil {
		if _, ok := getSlice(outMap, "messages"); ok {
			return "read_board"
		}
		if _, ok := getSlice(outMap, "members", "roster"); ok {
			return "swarm"
		}
		if _, ok := getSlice(outMap, "subagents"); ok {
			return "manage_subagents"
		}
		if strings.EqualFold(getString(outMap, "status"), "posted") && getInt(outMap, "seq") > 0 {
			return "post_message"
		}
	}

	return ""
}

func isSwarmPlanWrite(inMap map[string]any, title string) bool {
	if inMap != nil {
		p := getString(inMap, "path", "Path", "file_path", "filePath", "target_file", "targetFile", "TargetFile")
		if isSwarmPlanPath(p) {
			return true
		}
	}
	lowerTitle := strings.ToLower(strings.ReplaceAll(title, `\`, "/"))
	return strings.Contains(lowerTitle, "swarm/plan.json")
}

func isSwarmPlanPath(p string) bool {
	norm := strings.ToLower(strings.TrimSpace(strings.ReplaceAll(p, `\`, "/")))
	return norm == "swarm/plan.json" || strings.HasSuffix(norm, "/swarm/plan.json")
}

// --- Subagent handlers ---

func applyInvokeSubagent(act *AgentActivity, ev ToolEvent, inMap, outMap, metaMap map[string]any, outText, ts string, tIdx *trackerIndexes) bool {
	toolCallID := strings.TrimSpace(ev.ToolCallID)
	role := firstNonEmpty(
		getString(inMap, "role", "Role", "name", "Name", "subagent_name", "subagentName", "agent_name", "agentName", "description", "Description"),
		getString(outMap, "role", "Role", "name", "Name"),
	)
	typeName := firstNonEmpty(
		getString(inMap, "type_name", "typeName", "TypeName", "subagent_type", "subagentType", "SubagentType", "agent_type", "agentType", "type", "Type"),
		getString(outMap, "type_name", "typeName", "subagent_type", "subagentType", "type"),
	)
	model := firstNonEmpty(
		getString(outMap, "model_display_name", "modelDisplayName", "model", "Model"),
		getString(inMap, "model", "Model", "model_name", "modelName"),
	)
	prompt := truncateRunes(firstNonEmpty(
		getString(inMap, "prompt", "Prompt", "task", "Task", "instruction", "Instruction", "message", "Message", "brief", "Brief"),
	), maxPromptRunes)

	convID := extractConversationID(ev.ParentSessionID, outMap, metaMap, outText, string(ev.RawOutput), string(ev.Meta))
	if convID == "" {
		if idFallback := getString(outMap, "id"); idFallback != "" && !strings.EqualFold(idFallback, ev.ParentSessionID) {
			convID = idFallback
		}
	}
	lastUpdate := truncateRunes(firstNonEmpty(
		getString(outMap, "summary", "last_update", "lastUpdate", "message", "result", "output", "error"),
		strings.TrimSpace(outText),
	), maxLastUpdateRunes)

	status := deriveSubagentStatus(ev.Status, outMap)

	pos := findSubagentIndexIndexed(act.Subagents, toolCallID, convID, tIdx)
	if pos < 0 {
		id := convID
		if id == "" {
			id = toolCallID
		}
		if id == "" {
			id = fmt.Sprintf("sub_%d", len(act.Subagents)+1)
		}
		if role == "" {
			role = firstNonEmpty(typeName, strings.TrimSpace(ev.Title), "subagent")
		}
		act.Subagents = appendSubagentBounded(act.Subagents, SubagentInfo{
			ID:         id,
			ToolCallID: toolCallID,
			Role:       role,
			TypeName:   typeName,
			Model:      model,
			Status:     status,
			Prompt:     prompt,
			LastUpdate: lastUpdate,
			StartedAt:  ts,
			UpdatedAt:  ts,
		}, tIdx)
		return true
	}

	sub := &act.Subagents[pos]
	before := *sub
	if convID != "" && (sub.ID == "" || sub.ID == sub.ToolCallID) {
		sub.ID = convID
	}
	if toolCallID != "" && sub.ToolCallID == "" {
		sub.ToolCallID = toolCallID
	}
	if role != "" {
		sub.Role = role
	}
	if typeName != "" {
		sub.TypeName = typeName
	}
	if model != "" {
		sub.Model = model
	}
	if prompt != "" && sub.Prompt == "" {
		sub.Prompt = prompt
	}
	if lastUpdate != "" {
		sub.LastUpdate = lastUpdate
	}
	if status != "" && !(sub.Status == "killed" && status == "running") {
		sub.Status = status
	}
	if sub.StartedAt == "" {
		sub.StartedAt = ts
	}
	if *sub != before {
		sub.UpdatedAt = ts
		if tIdx != nil && (sub.ID != before.ID || sub.ToolCallID != before.ToolCallID) {
			tIdx.rebuildSubagents(act.Subagents)
		}
		return true
	}
	return false
}

func applyManageSubagents(act *AgentActivity, ev ToolEvent, inMap, outMap map[string]any, outText, ts string, tIdx *trackerIndexes) bool {
	action := strings.ToLower(strings.TrimSpace(firstNonEmpty(
		getString(inMap, "action", "Action", "operation"),
		getString(outMap, "action"),
	)))
	targetID := firstNonEmpty(
		getString(inMap, "conversation_id", "conversationId", "ConversationID", "subagent_id", "subagentId", "SubagentID", "agent_id", "agentId", "id", "ID", "target_id"),
		getString(outMap, "conversation_id", "conversationId", "id"),
	)

	changed := false
	switch action {
	case "kill", "stop", "cancel":
		if targetID != "" {
			if pos := findSubagentIndexIndexed(act.Subagents, targetID, targetID, tIdx); pos >= 0 {
				if act.Subagents[pos].Status != "killed" {
					act.Subagents[pos].Status = "killed"
					act.Subagents[pos].UpdatedAt = ts
					changed = true
				}
			}
		}
	case "kill_all", "stop_all":
		for i := range act.Subagents {
			if act.Subagents[i].Status == "running" {
				act.Subagents[i].Status = "killed"
				act.Subagents[i].UpdatedAt = ts
				changed = true
			}
		}
	}

	// Parse list/status output array (also handles bare list output without action).
	items := extractSubagentList(outMap, ev.RawOutput, outText)
	if tIdx == nil && len(items) > 8 {
		tIdx = &trackerIndexes{}
	}
	for _, item := range items {
		id := firstNonEmpty(
			getString(item, "conversation_id", "conversationId", "id", "subagent_id", "subagentId", "agent_id"),
		)
		if id == "" {
			continue
		}
		role := getString(item, "role", "name", "subagent_name", "agent_name")
		typeName := getString(item, "type_name", "typeName", "subagent_type", "subagentType", "type")
		model := getString(item, "model_display_name", "modelDisplayName", "model")
		status := normalizeSubagentStatus(getString(item, "status", "state"))
		lastUpd := truncateRunes(getString(item, "last_update", "lastUpdate", "summary", "message"), maxLastUpdateRunes)

		pos := findSubagentIndexIndexed(act.Subagents, id, id, tIdx)
		if pos < 0 {
			if role == "" {
				role = firstNonEmpty(typeName, id)
			}
			if status == "" {
				status = "running"
			}
			act.Subagents = appendSubagentBounded(act.Subagents, SubagentInfo{
				ID:         id,
				Role:       role,
				TypeName:   typeName,
				Model:      model,
				Status:     status,
				LastUpdate: lastUpd,
				StartedAt:  ts,
				UpdatedAt:  ts,
			}, tIdx)
			changed = true
			continue
		}
		sub := &act.Subagents[pos]
		before := *sub
		if role != "" {
			sub.Role = role
		}
		if typeName != "" {
			sub.TypeName = typeName
		}
		if model != "" {
			sub.Model = model
		}
		if status != "" {
			sub.Status = status
		}
		if lastUpd != "" {
			sub.LastUpdate = lastUpd
		}
		if *sub != before {
			sub.UpdatedAt = ts
			changed = true
		}
	}

	return changed
}

func applySendMessage(act *AgentActivity, _ ToolEvent, inMap, outMap map[string]any, outText, ts string, tIdx *trackerIndexes) bool {
	recipient := firstNonEmpty(
		getString(inMap, "recipient", "Recipient", "conversation_id", "conversationId", "ConversationID", "subagent_id", "subagentId", "target", "to", "agent_id"),
		getString(outMap, "recipient", "conversation_id", "conversationId"),
	)
	msg := truncateRunes(firstNonEmpty(
		getString(inMap, "message", "Message", "text", "Text", "content", "Content", "body"),
		getString(outMap, "message", "summary"),
		strings.TrimSpace(outText),
	), maxLastUpdateRunes)
	if recipient == "" || msg == "" {
		return false
	}

	pos := findSubagentIndexIndexed(act.Subagents, recipient, recipient, tIdx)
	if pos < 0 {
		// Fallback: match by role name if recipient is a role string.
		for i := range act.Subagents {
			if strings.EqualFold(act.Subagents[i].Role, recipient) {
				pos = i
				break
			}
		}
	}
	if pos < 0 {
		return false
	}

	if act.Subagents[pos].LastUpdate == msg {
		return false
	}
	act.Subagents[pos].LastUpdate = msg
	act.Subagents[pos].UpdatedAt = ts
	return true
}

// --- Swarm handlers ---

func ensureSwarm(act *AgentActivity, ts string) *SwarmState {
	if act.Swarm == nil {
		act.Swarm = &SwarmState{
			Active:    true,
			Members:   []SwarmMember{},
			Threads:   []SwarmThread{},
			Messages:  []SwarmBoardMessage{},
			UpdatedAt: ts,
		}
	}
	Normalize(act)
	return act.Swarm
}

func applySwarm(act *AgentActivity, ev ToolEvent, inMap, outMap, metaMap map[string]any, outText, ts string, memberBriefs map[string]string, tIdx *trackerIndexes) bool {
	action := strings.ToLower(strings.TrimSpace(firstNonEmpty(
		getString(inMap, "action", "Action"),
		getString(outMap, "action"),
	)))

	// If tool_call_update arrives without action/input, infer from output structure.
	if action == "" && outMap != nil {
		if _, ok := getSlice(outMap, "members", "roster"); ok {
			action = "status"
		} else if getString(outMap, "title") != "" && getString(outMap, "name") == "" {
			action = "title"
		}
	}
	if action == "" || action == "models" {
		return false
	}

	sw := ensureSwarm(act, ts)
	changed := false

	switch action {
	case "title":
		title := firstNonEmpty(
			getString(inMap, "title", "Title"),
			getString(outMap, "title", "Title"),
		)
		if title != "" && sw.Title != title {
			sw.Title = title
			sw.Active = true
			changed = true
		}

	case "add":
		changed = applySwarmAdd(sw, ev, inMap, outMap, metaMap, outText, ts, memberBriefs, tIdx)

	case "status":
		changed = applySwarmStatus(sw, outMap, metaMap, ev.ParentSessionID, ts, tIdx)

	case "model":
		name := firstNonEmpty(
			getString(inMap, "name", "Name"),
			getString(outMap, "name", "Name"),
			"coordinator",
		)
		model := firstNonEmpty(
			getString(outMap, "model_display_name", "modelDisplayName", "model", "Model"),
			getString(inMap, "model", "Model"),
		)
		if name != "" && model != "" {
			if upsertSwarmMemberIndexed(sw, SwarmMember{Name: name, Model: model}, tIdx) {
				changed = true
			}
		}

	case "kill":
		name := firstNonEmpty(
			getString(inMap, "name", "Name"),
			getString(outMap, "name", "Name"),
		)
		if name != "" {
			if upsertSwarmMemberIndexed(sw, SwarmMember{Name: name, State: "killed"}, tIdx) {
				changed = true
			}
			active := anyWorkingMember(sw.Members)
			if sw.Active != active {
				sw.Active = active
				changed = true
			}
		}
	}

	if changed {
		sw.UpdatedAt = ts
	}
	return changed
}

func applySwarmAdd(sw *SwarmState, ev ToolEvent, inMap, outMap, metaMap map[string]any, outText, ts string, memberBriefs map[string]string, tIdx *trackerIndexes) bool {
	// Ignore failed swarm{action:"add"} calls (e.g. failed worktree share retry) so we don't record ghost members.
	if normalizeToolCallStatus(ev.Status) == "failed" {
		return false
	}
	changed := false
	baseName := strings.TrimSpace(firstNonEmpty(
		getString(inMap, "name"),
		getString(outMap, "name"),
	))
	model := firstNonEmpty(
		getString(outMap, "model_display_name", "modelDisplayName", "model"),
		getString(inMap, "model"),
	)
	brief := strings.TrimSpace(getString(inMap, "brief"))
	role := getString(inMap, "role")
	convID := extractConversationID(ev.ParentSessionID, outMap, metaMap, outText, string(ev.RawOutput), string(ev.Meta))
	workspace := getString(outMap, "workspace", "cwd", "worktree")
	state := normalizeSwarmMemberState(getString(outMap, "state", "status"))
	if state == "" {
		state = "working"
	}

	recordBrief := func(name, b string) {
		recordBoundedBrief(sw, memberBriefs, name, b, tIdx)
	}

	// Handle output containing multiple added members (e.g. n > 1 or tasks sharding).
	if rawMembers, ok := getSlice(outMap, "members", "added", "workers"); ok && len(rawMembers) > 0 {
		if tIdx == nil && len(rawMembers) > 8 {
			tIdx = &trackerIndexes{}
		}
		for _, item := range rawMembers {
			switch tv := item.(type) {
			case string:
				if strings.TrimSpace(tv) != "" {
					wName := strings.TrimSpace(tv)
					recordBrief(wName, brief)
					if upsertSwarmMemberIndexed(sw, SwarmMember{Name: wName, Role: role, Model: model, State: state, Workspace: workspace}, tIdx) {
						changed = true
					}
				}
			case map[string]any:
				m := parseSwarmMemberMap(tv, ev.ParentSessionID)
				if m.Model == "" {
					m.Model = model
				}
				if m.State == "" {
					m.State = state
				}
				if m.Workspace == "" {
					m.Workspace = workspace
				}
				recordBrief(m.Name, brief)
				if m.Name != "" && upsertSwarmMemberIndexed(sw, m, tIdx) {
					changed = true
				}
			}
		}
	} else if baseName != "" {
		// Check sharded input: tasks[] or n > 1
		tasksSlice, hasTasks := getSlice(inMap, "tasks")
		nVal := getInt(inMap, "n")
		if hasTasks && len(tasksSlice) > 0 {
			if tIdx == nil && len(tasksSlice) > 8 {
				tIdx = &trackerIndexes{}
			}
			for i, tItem := range tasksSlice {
				workerName := fmt.Sprintf("%s-%d", baseName, i+1)
				taskStr, _ := tItem.(string)
				recordBrief(workerName, brief+" "+taskStr)
				if upsertSwarmMemberIndexed(sw, SwarmMember{
					Name:  workerName,
					Role:  role,
					Model: model,
					State: state,
					Task:  strings.TrimSpace(taskStr),
				}, tIdx) {
					changed = true
				}
			}
		} else if nVal > 1 {
			if tIdx == nil && nVal > 8 {
				tIdx = &trackerIndexes{}
			}
			for i := 1; i <= nVal && i <= 64; i++ {
				workerName := fmt.Sprintf("%s-%d", baseName, i)
				recordBrief(workerName, brief)
				if upsertSwarmMemberIndexed(sw, SwarmMember{
					Name:  workerName,
					Role:  role,
					Model: model,
					State: state,
				}, tIdx) {
					changed = true
				}
			}
		} else {
			recordBrief(baseName, brief)
			if upsertSwarmMemberIndexed(sw, SwarmMember{
				Name:           baseName,
				Role:           role,
				Model:          model,
				State:          state,
				ConversationID: convID,
				Workspace:      workspace,
			}, tIdx) {
				changed = true
			}
		}
	}

	// Record initial brief message on board:
	// - Live tool_call_update provides exact seq in rawOutput.
	// - During session/load replay, agy acp omits rawOutput on kind:"other" tools while setting
	//   status="completed" and full rawInput; synthesize sequential seq so historical briefs still render.
	seq := getInt(outMap, "seq", "brief_seq", "briefSeq")
	msgText := firstNonEmpty(
		getString(outMap, "text"),
		formatBriefText(baseName, brief),
	)
	msgTime := firstNonEmpty(getString(outMap, "time"), ts)
	agent := firstNonEmpty(getString(outMap, "agent"), "coordinator")
	if seq <= 0 && msgText != "" && normalizeToolCallStatus(ev.Status) == "completed" {
		trunc := truncateRunes(msgText, maxMessageRunes)
		dup := false
		for i := len(sw.Messages) - 1; i >= 0 && i >= len(sw.Messages)-10; i-- {
			if sw.Messages[i].Agent == agent && sw.Messages[i].Kind == "brief" && sw.Messages[i].Text == trunc {
				dup = true
				break
			}
		}
		if !dup {
			seq = sw.BoardHead + 1
		}
	}
	if seq > 0 && msgText != "" {
		if upsertBoardMessage(sw, SwarmBoardMessage{
			Seq:   seq,
			Agent: agent,
			Text:  truncateRunes(msgText, maxMessageRunes),
			Time:  msgTime,
			Kind:  "brief",
		}) {
			changed = true
		}
		if seq > sw.BoardHead {
			sw.BoardHead = seq
			changed = true
		}
	}

	if changed {
		sw.Active = true
	}
	return changed
}

func applySwarmStatus(sw *SwarmState, outMap, metaMap map[string]any, parentSessionID, ts string, tIdx *trackerIndexes) bool {
	if outMap == nil && metaMap == nil {
		return false
	}
	changed := false

	if outMap != nil {
		if title := getString(outMap, "title", "Title"); title != "" && sw.Title != title {
			sw.Title = title
			changed = true
		}
		if head := getInt(outMap, "head", "board_head", "boardHead"); head > sw.BoardHead {
			sw.BoardHead = head
			changed = true
		}

		if rawMembers, ok := getSlice(outMap, "members", "roster"); ok {
			if tIdx == nil && len(rawMembers) > 8 {
				tIdx = &trackerIndexes{}
			}
			for _, item := range rawMembers {
				mm, ok := item.(map[string]any)
				if !ok {
					continue
				}
				m := parseSwarmMemberMap(mm, parentSessionID)
				if m.Name == "" {
					continue
				}
				if upsertSwarmMemberIndexed(sw, m, tIdx) {
					changed = true
				}
				if m.LastPostSeq > sw.BoardHead {
					sw.BoardHead = m.LastPostSeq
					changed = true
				}
			}
			if len(sw.Members) > 0 {
				active := anyWorkingMember(sw.Members)
				if sw.Active != active {
					sw.Active = active
					changed = true
				}
			}
		}
	}
	if metaMap != nil {
		if correlateMetaMembers(sw, metaMap, parentSessionID) {
			changed = true
		}
	}
	if changed {
		sw.UpdatedAt = ts
	}
	return changed
}

func applyPostMessage(act *AgentActivity, ev ToolEvent, inMap, outMap map[string]any, outText, ts string, memberBriefs map[string]string) bool {
	text := strings.TrimSpace(firstNonEmpty(
		getString(inMap, "text", "Text", "message", "Message"),
		getString(outMap, "text", "Text"),
	))
	seq := getInt(outMap, "seq", "Seq")
	if seq == 0 && outText != "" {
		if rawNum := extractRegexGroup(reSeqNumber, outText); rawNum != "" {
			seq, _ = strconv.Atoi(rawNum)
		}
	}
	agent := firstNonEmpty(
		getString(outMap, "agent", "Agent", "sender"),
		getString(inMap, "agent", "Agent"),
		"coordinator",
	)
	msgTime := firstNonEmpty(getString(outMap, "time", "Time"), ts)
	kind := firstNonEmpty(getString(outMap, "kind", "Kind"), "post")

	// Wait for completion/seq so tool_call + tool_call_update don't create duplicate seq=0 rows.
	if seq <= 0 {
		if text == "" || normalizeToolCallStatus(ev.Status) != "completed" {
			return false
		}
		sw := ensureSwarm(act, ts)
		// Avoid duplicating an identical recent message when seq wasn't reported.
		for i := len(sw.Messages) - 1; i >= 0 && i >= len(sw.Messages)-5; i-- {
			if sw.Messages[i].Agent == agent && sw.Messages[i].Text == truncateRunes(text, maxMessageRunes) {
				return false
			}
		}
		seq = sw.BoardHead + 1
	}

	sw := ensureSwarm(act, ts)
	msg := SwarmBoardMessage{
		Seq:   seq,
		Agent: agent,
		Text:  truncateRunes(text, maxMessageRunes),
		Time:  msgTime,
		Kind:  kind,
	}
	changed := upsertBoardMessage(sw, msg)
	prevLastSeq := memberLastPostSeq(sw, agent)
	if seq > sw.BoardHead {
		sw.BoardHead = seq
		changed = true
	}
	if updateMemberLastPost(sw, agent, seq, msgTime) {
		changed = true
	}
	if correlateBoardMessageForID(sw, msg, ev.ParentSessionID, memberBriefs) {
		changed = true
	}
	if isSwarmCompletionMessage(text) {
		if markSwarmCompleted(sw) {
			changed = true
		}
	} else if !strings.EqualFold(kind, "brief") && hasMemberDoneMarker(text) && seq >= prevLastSeq {
		if transitionMemberWorkingToWaiting(sw, agent) {
			changed = true
		}
	}
	if changed {
		sw.UpdatedAt = ts
	}
	return changed
}

func applyReadBoard(act *AgentActivity, ev ToolEvent, inMap map[string]any, outMap map[string]any, _ string, ts string, memberBriefs map[string]string, tIdx *trackerIndexes) bool {
	if outMap == nil {
		// During session/load replay, agy acp may omit rawOutput on read_board;
		// still advance BoardHead if rawInput.since proves a higher seq existed.
		if since := getInt(inMap, "since"); since > 0 {
			sw := ensureSwarm(act, ts)
			if since > sw.BoardHead {
				sw.BoardHead = since
				sw.UpdatedAt = ts
				return true
			}
		}
		return false
	}

	rawMsgs, hasMsgs := getSlice(outMap, "messages")
	_, hasMembers := getSlice(outMap, "members", "roster")
	head := getInt(outMap, "head", "board_head", "boardHead")
	if !hasMsgs && !hasMembers && head <= 0 {
		return false
	}

	sw := ensureSwarm(act, ts)
	changed := false

	if hasMembers {
		if applySwarmStatus(sw, outMap, nil, ev.ParentSessionID, ts, tIdx) {
			changed = true
		}
	}

	if hasMsgs {
		parsed := make([]SwarmBoardMessage, 0, len(rawMsgs))
		maxMsgSeq := 0
		for _, item := range rawMsgs {
			mm, ok := item.(map[string]any)
			if !ok {
				continue
			}
			seq := getInt(mm, "seq", "Seq")
			if seq <= 0 {
				continue
			}
			parsed = append(parsed, SwarmBoardMessage{
				Seq:   seq,
				Agent: getString(mm, "agent", "Agent", "sender"),
				Text:  truncateRunes(getString(mm, "text", "Text", "message"), maxMessageRunes),
				Time:  getString(mm, "time", "Time"),
				Kind:  firstNonEmpty(getString(mm, "kind", "Kind"), "post"),
			})
			if seq > maxMsgSeq {
				maxMsgSeq = seq
			}
		}
		sort.Slice(parsed, func(i, j int) bool {
			return parsed[i].Seq < parsed[j].Seq
		})

		effectiveHead := sw.BoardHead
		if head > effectiveHead {
			effectiveHead = head
		}
		if maxMsgSeq > effectiveHead {
			effectiveHead = maxMsgSeq
		}

		for _, msg := range parsed {
			if upsertBoardMessage(sw, msg) {
				changed = true
			}
			if msg.Seq > sw.BoardHead {
				sw.BoardHead = msg.Seq
				changed = true
			}
			prevLastSeq := memberLastPostSeq(sw, msg.Agent)
			if msg.Agent != "" && updateMemberLastPost(sw, msg.Agent, msg.Seq, msg.Time) {
				changed = true
			}
			if correlateBoardMessageForID(sw, msg, ev.ParentSessionID, memberBriefs) {
				changed = true
			}
			if !strings.EqualFold(msg.Kind, "brief") && msg.Agent != "" && hasMemberDoneMarker(msg.Text) && msg.Seq >= prevLastSeq {
				if transitionMemberWorkingToWaiting(sw, msg.Agent) {
					changed = true
				}
			}
			if isSwarmCompletionMessage(msg.Text) && msg.Seq >= effectiveHead {
				if markSwarmCompleted(sw) {
					changed = true
				}
			}
		}
	}

	if head > sw.BoardHead {
		sw.BoardHead = head
		changed = true
	}
	if changed {
		sw.UpdatedAt = ts
	}
	return changed
}

func applySwarmWait(act *AgentActivity, ev ToolEvent, inMap, outMap map[string]any, _ string, ts string, memberBriefs map[string]string, tIdx *trackerIndexes) bool {
	// If swarm_wait output carries messages or head (wakeup payload), ingest them just like read_board.
	if outMap != nil {
		if _, hasMsgs := getSlice(outMap, "messages"); hasMsgs {
			return applyReadBoard(act, ev, inMap, outMap, "", ts, memberBriefs, tIdx)
		}
		if head := getInt(outMap, "head", "board_head", "boardHead"); head > 0 {
			sw := ensureSwarm(act, ts)
			if head > sw.BoardHead {
				sw.BoardHead = head
				sw.UpdatedAt = ts
				return true
			}
		}
	}
	return false
}

func applyWritePlan(act *AgentActivity, _ ToolEvent, inMap map[string]any, outText, ts string) bool {
	content := strings.TrimSpace(firstNonEmpty(
		getString(inMap, "content", "text", "code_content", "new_text", "newText"),
		outText,
	))
	if content == "" {
		return false
	}
	var plan map[string]any
	if err := json.Unmarshal([]byte(content), &plan); err != nil || plan == nil {
		plan = extractEmbeddedJSONMap(content)
		if plan == nil {
			return false
		}
	}

	sw := ensureSwarm(act, ts)
	changed := false

	// Parse goal.{title, line} or flat goal_title/goal_line/goal string.
	if goalMap := getMap(plan, "goal"); goalMap != nil {
		if gt := getString(goalMap, "title"); gt != "" && sw.GoalTitle != gt {
			sw.GoalTitle = gt
			changed = true
		}
		if gl := getString(goalMap, "line", "summary", "description"); gl != "" && sw.GoalLine != gl {
			sw.GoalLine = gl
			changed = true
		}
	} else if gs := getString(plan, "goal"); gs != "" && sw.GoalLine != gs {
		sw.GoalLine = gs
		changed = true
	}
	if gt := getString(plan, "goal_title", "goalTitle"); gt != "" && sw.GoalTitle != gt {
		sw.GoalTitle = gt
		changed = true
	}
	if gl := getString(plan, "goal_line", "goalLine"); gl != "" && sw.GoalLine != gl {
		sw.GoalLine = gl
		changed = true
	}
	if title := getString(plan, "title"); title != "" && sw.Title == "" {
		sw.Title = title
		changed = true
	}

	// Parse tasks: map[memberName]taskDesc (or array of {owner/member/name, task/title/summary}).
	if tasksMap := getMap(plan, "tasks"); tasksMap != nil {
		memberNames := make([]string, 0, len(tasksMap))
		for k := range tasksMap {
			memberNames = append(memberNames, k)
		}
		sort.Strings(memberNames)
		for _, name := range memberNames {
			taskDesc := extractTaskString(tasksMap[name])
			if taskDesc == "" {
				continue
			}
			if upsertSwarmMember(sw, SwarmMember{
				Name: name,
				Task: taskDesc,
			}) {
				changed = true
			}
		}
	} else if tasksSlice, ok := getSlice(plan, "tasks"); ok {
		for _, item := range tasksSlice {
			tm, ok := item.(map[string]any)
			if !ok {
				continue
			}
			owner := getString(tm, "owner", "member", "agent", "worker", "assignee", "name")
			taskDesc := firstNonEmpty(
				getString(tm, "task", "title", "summary", "goal", "description"),
			)
			if owner != "" && taskDesc != "" {
				if upsertSwarmMember(sw, SwarmMember{Name: owner, Task: taskDesc}) {
					changed = true
				}
			}
		}
	}

	// Parse threads[]: {id, title, goal, tasks: []string}
	if rawThreads, ok := getSlice(plan, "threads", "Threads"); ok {
		parsed := make([]SwarmThread, 0, len(rawThreads))
		for i, item := range rawThreads {
			tm, ok := item.(map[string]any)
			if !ok {
				continue
			}
			id := firstNonEmpty(getString(tm, "id", "ID"), fmt.Sprintf("thread-%d", i+1))
			title := getString(tm, "title", "Title", "name", "Name")
			goal := getString(tm, "goal", "Goal", "line", "description")
			tasks := []string{}
			if tSlice, ok := getSlice(tm, "tasks", "Tasks", "items", "members"); ok {
				for _, ti := range tSlice {
					if s := extractTaskString(ti); s != "" {
						tasks = append(tasks, s)
					}
				}
			}
			parsed = append(parsed, SwarmThread{
				ID:    id,
				Title: title,
				Goal:  goal,
				Tasks: tasks,
			})
		}
		if !threadsEqual(sw.Threads, parsed) {
			sw.Threads = parsed
			changed = true
		}
	}

	if changed {
		sw.UpdatedAt = ts
	}
	return changed
}

// --- Helpers ---

func parseSwarmMemberMap(mm map[string]any, parentSessionID string) SwarmMember {
	name := getString(mm, "name", "Name", "agent", "id")
	role := getString(mm, "role", "Role")
	model := firstNonEmpty(
		getString(mm, "model_display_name", "modelDisplayName", "model_name", "modelName", "model", "Model"),
	)
	state := normalizeSwarmMemberState(getString(mm, "state", "State", "status", "Status"))
	task := getString(mm, "task", "Task", "parked_on", "parkedOn")
	lastPostSeq := getInt(mm, "last_post_seq", "lastPostSeq", "last_seq", "lastSeq")
	lastPostTime := getString(mm, "last_post_time", "lastPostTime")
	if lp := getMap(mm, "last_post", "lastPost"); lp != nil {
		if lastPostSeq == 0 {
			lastPostSeq = getInt(lp, "seq", "Seq")
		}
		if lastPostTime == "" {
			lastPostTime = getString(lp, "time", "Time")
		}
	}
	convID := extractConversationID(parentSessionID, mm, nil)
	workspace := getString(mm, "workspace", "Workspace", "cwd", "worktree")
	return SwarmMember{
		Name:           name,
		Role:           role,
		Model:          model,
		State:          state,
		Task:           task,
		LastPostSeq:    lastPostSeq,
		LastPostTime:   lastPostTime,
		ConversationID: convID,
		Workspace:      workspace,
	}
}

func truncateUTF8Bytes(s string, maxBytes int) string {
	if maxBytes <= 0 || len(s) <= maxBytes {
		return s
	}
	cut := maxBytes
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut]
}

func recordBoundedBrief(sw *SwarmState, memberBriefs map[string]string, name, brief string, tIdx *trackerIndexes) {
	if memberBriefs == nil {
		return
	}
	key := strings.ToLower(strings.TrimSpace(name))
	val := truncateUTF8Bytes(strings.TrimSpace(brief), MaxBriefBytes)
	if key == "" || val == "" {
		return
	}
	if _, exists := memberBriefs[key]; !exists && len(memberBriefs) >= MaxTrackedBriefs {
		evicted := ""
		if sw != nil && len(sw.Members) > 0 {
			if tIdx != nil {
				tIdx.ensureMembers(sw.Members)
			}
			for k := range memberBriefs {
				present := false
				if tIdx != nil && tIdx.memberByLower != nil {
					if pos, ok := tIdx.memberByLower[k]; ok && pos < len(sw.Members) {
						present = !strings.EqualFold(sw.Members[pos].State, "killed")
					}
				} else {
					for i := range sw.Members {
						if strings.EqualFold(sw.Members[i].Name, k) {
							present = !strings.EqualFold(sw.Members[i].State, "killed")
							break
						}
					}
				}
				if !present {
					evicted = k
					break
				}
			}
		}
		if evicted == "" {
			for k := range memberBriefs {
				evicted = k
				break
			}
		}
		if evicted != "" {
			delete(memberBriefs, evicted)
		}
	}
	memberBriefs[key] = val
}

func upsertSwarmMember(sw *SwarmState, incoming SwarmMember) bool {
	return upsertSwarmMemberIndexed(sw, incoming, nil)
}

func upsertSwarmMemberIndexed(sw *SwarmState, incoming SwarmMember, tIdx *trackerIndexes) bool {
	name := strings.TrimSpace(incoming.Name)
	if name == "" {
		return false
	}
	lower := strings.ToLower(name)
	matchIdx := -1
	if tIdx != nil {
		tIdx.ensureMembers(sw.Members)
		if pos, ok := tIdx.memberByLower[lower]; ok && pos >= 0 && pos < len(sw.Members) && strings.EqualFold(sw.Members[pos].Name, name) {
			matchIdx = pos
		}
	} else {
		for i := range sw.Members {
			if strings.EqualFold(sw.Members[i].Name, name) {
				matchIdx = i
				break
			}
		}
	}
	if matchIdx >= 0 {
		cur := &sw.Members[matchIdx]
		before := *cur
		if incoming.Role != "" {
			cur.Role = incoming.Role
		}
		if incoming.Model != "" {
			cur.Model = incoming.Model
		}
		if incoming.State != "" {
			cur.State = incoming.State
		}
		if incoming.Task != "" {
			cur.Task = incoming.Task
		}
		if incoming.LastPostSeq > cur.LastPostSeq {
			cur.LastPostSeq = incoming.LastPostSeq
		}
		if incoming.LastPostTime != "" && (cur.LastPostTime == "" || incoming.LastPostSeq >= cur.LastPostSeq) {
			cur.LastPostTime = incoming.LastPostTime
		}
		if incoming.ConversationID != "" {
			cur.ConversationID = incoming.ConversationID
		}
		if incoming.Workspace != "" {
			cur.Workspace = incoming.Workspace
		}
		return *cur != before
	}
	if incoming.State == "" {
		incoming.State = "waiting"
	}
	if len(sw.Members) >= MaxSwarmMembers {
		evict := selectEvictSwarmMemberIndex(sw.Members)
		copy(sw.Members[evict:], sw.Members[evict+1:])
		sw.Members[len(sw.Members)-1] = incoming
		if tIdx != nil {
			tIdx.rebuildMembers(sw.Members)
		}
		return true
	}
	sw.Members = append(sw.Members, incoming)
	if tIdx != nil {
		if tIdx.memberByLower == nil {
			tIdx.rebuildMembers(sw.Members)
		} else {
			tIdx.memberByLower[lower] = len(sw.Members) - 1
			tIdx.memberLen = len(sw.Members)
		}
	}
	return true
}

func selectEvictSwarmMemberIndex(members []SwarmMember) int {
	for _, targetState := range []string{"killed", "stopped", "waiting"} {
		for i := range members {
			if strings.EqualFold(members[i].State, targetState) {
				return i
			}
		}
	}
	return 0
}

func updateMemberLastPost(sw *SwarmState, agent string, seq int, msgTime string) bool {
	if agent == "" || seq <= 0 {
		return false
	}
	for i := range sw.Members {
		if strings.EqualFold(sw.Members[i].Name, agent) {
			changed := false
			if seq > sw.Members[i].LastPostSeq {
				sw.Members[i].LastPostSeq = seq
				changed = true
				if msgTime != "" {
					sw.Members[i].LastPostTime = msgTime
				}
			} else if seq == sw.Members[i].LastPostSeq && sw.Members[i].LastPostTime == "" && msgTime != "" {
				sw.Members[i].LastPostTime = msgTime
				changed = true
			}
			return changed
		}
	}
	return false
}

func upsertBoardMessage(sw *SwarmState, msg SwarmBoardMessage) bool {
	if msg.Seq <= 0 {
		return false
	}
	if msg.Kind == "" {
		msg.Kind = "post"
	}
	for i := range sw.Messages {
		if sw.Messages[i].Seq == msg.Seq {
			cur := &sw.Messages[i]
			before := *cur
			if msg.Agent != "" {
				cur.Agent = msg.Agent
			}
			if msg.Text != "" {
				cur.Text = msg.Text
			}
			if msg.Time != "" {
				cur.Time = msg.Time
			}
			if msg.Kind != "" && (cur.Kind == "" || msg.Kind == "brief") {
				cur.Kind = msg.Kind
			}
			return *cur != before
		}
	}

	sw.Messages = append(sw.Messages, msg)
	sort.Slice(sw.Messages, func(i, j int) bool {
		return sw.Messages[i].Seq < sw.Messages[j].Seq
	})
	if len(sw.Messages) > MaxBoardMessages {
		sw.Messages = append([]SwarmBoardMessage(nil), sw.Messages[len(sw.Messages)-MaxBoardMessages:]...)
	}
	return true
}

func anyWorkingMember(members []SwarmMember) bool {
	for _, m := range members {
		if strings.EqualFold(m.State, "working") {
			return true
		}
	}
	return false
}

func memberLastPostSeq(sw *SwarmState, agent string) int {
	if sw == nil || agent == "" {
		return 0
	}
	for i := range sw.Members {
		if strings.EqualFold(sw.Members[i].Name, agent) {
			return sw.Members[i].LastPostSeq
		}
	}
	return 0
}

func transitionMemberWorkingToWaiting(sw *SwarmState, agent string) bool {
	if sw == nil || agent == "" {
		return false
	}
	for i := range sw.Members {
		if strings.EqualFold(sw.Members[i].Name, agent) {
			if strings.EqualFold(sw.Members[i].State, "working") {
				sw.Members[i].State = "waiting"
				return true
			}
			return false
		}
	}
	return false
}

func markSwarmCompleted(sw *SwarmState) bool {
	if sw == nil {
		return false
	}
	changed := false
	if sw.Active {
		sw.Active = false
		changed = true
	}
	for i := range sw.Members {
		if strings.EqualFold(sw.Members[i].State, "working") {
			sw.Members[i].State = "waiting"
			changed = true
		}
	}
	return changed
}

// isSwarmCompletionMessage reports whether text starts with the official swarm-level
// "[done]" completion marker (with no leading @mention).
func isSwarmCompletionMessage(text string) bool {
	return startsWithDoneToken(strings.TrimSpace(text))
}

// hasMemberDoneMarker reports whether a member post begins with "[done]" right after
// zero or more leading @mentions (e.g. "@coordinator [done] ...", "@verifier [done] ...").
// Matching only the leading header avoids false positives when a coordinator prompt
// mentions "[done]" inside instructions.
func hasMemberDoneMarker(text string) bool {
	s := strings.TrimSpace(text)
	for strings.HasPrefix(s, "@") {
		// Consume "@mention" token up to whitespace or comma.
		idx := strings.IndexAny(s, " \t\r\n,")
		if idx < 0 {
			return false
		}
		s = strings.TrimLeft(s[idx:], " \t\r\n,")
	}
	return startsWithDoneToken(s)
}

func startsWithDoneToken(s string) bool {
	const marker = "[done]"
	if len(s) < len(marker) || !strings.EqualFold(s[:len(marker)], marker) {
		return false
	}
	if len(s) == len(marker) {
		return true
	}
	next := s[len(marker)]
	return next == ' ' || next == '\t' || next == '\n' || next == '\r' || next == ':' || next == '-' || next == '.' || next == ','
}

func findSubagentIndex(subs []SubagentInfo, toolCallID, convID string) int {
	return findSubagentIndexIndexed(subs, toolCallID, convID, nil)
}

func findSubagentIndexIndexed(subs []SubagentInfo, toolCallID, convID string, tIdx *trackerIndexes) int {
	if tIdx != nil {
		tIdx.ensureSubagents(subs)
		if convID != "" {
			if pos, ok := tIdx.subByID[convID]; ok && pos >= 0 && pos < len(subs) && subs[pos].ID == convID {
				return pos
			}
		}
		if toolCallID != "" {
			if pos, ok := tIdx.subByToolCall[toolCallID]; ok && pos >= 0 && pos < len(subs) && subs[pos].ToolCallID == toolCallID {
				return pos
			}
			if pos, ok := tIdx.subByID[toolCallID]; ok && pos >= 0 && pos < len(subs) && subs[pos].ID == toolCallID {
				return pos
			}
		}
		return -1
	}
	if convID != "" {
		for i := range subs {
			if subs[i].ID == convID {
				return i
			}
		}
	}
	if toolCallID != "" {
		for i := range subs {
			if subs[i].ToolCallID == toolCallID || subs[i].ID == toolCallID {
				return i
			}
		}
	}
	return -1
}

func appendSubagentBounded(subs []SubagentInfo, sub SubagentInfo, tIdx *trackerIndexes) []SubagentInfo {
	if len(subs) >= MaxSubagents {
		evict := 0
		for i := range subs {
			st := strings.ToLower(subs[i].Status)
			if st == "completed" || st == "failed" || st == "killed" {
				evict = i
				break
			}
		}
		copy(subs[evict:], subs[evict+1:])
		subs[len(subs)-1] = sub
		if tIdx != nil {
			tIdx.rebuildSubagents(subs)
		}
		return subs
	}
	subs = append(subs, sub)
	if tIdx != nil {
		if tIdx.subByID == nil {
			tIdx.rebuildSubagents(subs)
		} else {
			pos := len(subs) - 1
			if sub.ID != "" {
				if _, exists := tIdx.subByID[sub.ID]; !exists {
					tIdx.subByID[sub.ID] = pos
				}
			}
			if sub.ToolCallID != "" {
				if _, exists := tIdx.subByToolCall[sub.ToolCallID]; !exists {
					tIdx.subByToolCall[sub.ToolCallID] = pos
				}
			}
			tIdx.subLen = len(subs)
		}
	}
	return subs
}

func deriveSubagentStatus(evStatus string, outMap map[string]any) string {
	if outMap != nil {
		if s := normalizeSubagentStatus(getString(outMap, "status", "state")); s != "" {
			return s
		}
	}
	switch normalizeToolCallStatus(evStatus) {
	case "completed":
		return "completed"
	case "failed":
		return "failed"
	case "killed":
		return "killed"
	default:
		return "running"
	}
}

func normalizeToolCallStatus(s string) string {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "completed", "complete", "done", "succeeded", "success", "finished":
		return "completed"
	case "failed", "failure", "error", "errored":
		return "failed"
	case "killed", "cancelled", "canceled", "aborted", "stopped":
		return "killed"
	case "running", "in_progress", "in-progress", "pending", "started", "queued", "working":
		return "running"
	default:
		return ""
	}
}

func normalizeSubagentStatus(s string) string {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "running", "working", "in_progress", "in-progress", "started", "spawned", "active", "pending", "waiting":
		return "running"
	case "completed", "complete", "done", "finished", "succeeded", "success":
		return "completed"
	case "failed", "failure", "error", "errored":
		return "failed"
	case "killed", "cancelled", "canceled", "stopped", "terminated":
		return "killed"
	default:
		return ""
	}
}

func normalizeSwarmMemberState(s string) string {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "working", "running", "active", "busy", "in_progress":
		return "working"
	case "waiting", "idle", "sleeping", "ready", "added":
		return "waiting"
	case "stopped", "paused", "offline":
		return "stopped"
	case "killed", "terminated", "removed", "dead":
		return "killed"
	default:
		return ""
	}
}

func extractSubagentList(outMap map[string]any, rawOutput json.RawMessage, outText string) []map[string]any {
	var out []map[string]any
	if outMap != nil {
		if sl, ok := getSlice(outMap, "subagents", "agents", "items", "list"); ok {
			for _, it := range sl {
				if m, ok := it.(map[string]any); ok {
					out = append(out, m)
				}
			}
			if len(out) > 0 {
				return out
			}
		}
	}
	// Handle top-level JSON array in RawOutput or ContentText.
	if len(rawOutput) > 0 {
		var arr []map[string]any
		if json.Unmarshal(rawOutput, &arr) == nil && len(arr) > 0 {
			return arr
		}
	}
	if idx := strings.IndexByte(outText, '['); idx >= 0 {
		dec := json.NewDecoder(strings.NewReader(outText[idx:]))
		var arr []map[string]any
		if dec.Decode(&arr) == nil && len(arr) > 0 {
			return arr
		}
	}
	return out
}

func parseInputMap(raw json.RawMessage) map[string]any {
	trimmed := strings.TrimSpace(string(raw))
	if trimmed == "" || trimmed == "null" {
		return nil
	}
	var m map[string]any
	if json.Unmarshal([]byte(trimmed), &m) == nil && m != nil {
		return m
	}
	// Tolerate double-encoded JSON string.
	var s string
	if json.Unmarshal([]byte(trimmed), &s) == nil {
		if parsed := extractEmbeddedJSONMap(s); parsed != nil {
			return parsed
		}
	}
	return nil
}

func parseOutputMapAndText(raw json.RawMessage, contentText string) (map[string]any, string) {
	trimmed := strings.TrimSpace(string(raw))
	text := strings.TrimSpace(contentText)

	if trimmed != "" && trimmed != "null" {
		var m map[string]any
		if json.Unmarshal([]byte(trimmed), &m) == nil && m != nil {
			// If wrapped inside {"output": "{...}"} / {"text": "{...}"} / {"result": ...} without domain keys, unwrap.
			if unwrapped := unwrapNestedOutputMap(m); unwrapped != nil {
				return unwrapped, firstNonEmpty(text, getString(m, "output", "text", "content", "result"))
			}
			return m, text
		}
		var s string
		if json.Unmarshal([]byte(trimmed), &s) == nil {
			if text == "" {
				text = strings.TrimSpace(s)
			}
			if embedded := extractEmbeddedJSONMap(s); embedded != nil {
				return embedded, text
			}
		}
	}

	if text != "" {
		if embedded := extractEmbeddedJSONMap(text); embedded != nil {
			return embedded, text
		}
	}
	return nil, text
}

func unwrapNestedOutputMap(m map[string]any) map[string]any {
	// If the map already has domain keys, keep it as-is.
	for _, k := range []string{"messages", "members", "roster", "subagents", "seq", "head", "board_head", "conversation_id", "conversationId", "status"} {
		if _, ok := m[k]; ok {
			return nil
		}
	}
	for _, k := range []string{"result", "data", "payload", "output", "content", "text"} {
		v, ok := m[k]
		if !ok {
			continue
		}
		switch tv := v.(type) {
		case map[string]any:
			return tv
		case string:
			if embedded := extractEmbeddedJSONMap(tv); embedded != nil {
				return embedded
			}
		}
	}
	return nil
}

// extractEmbeddedJSONMap scans s for a valid JSON object (handling headers like "Created At: ...\n{...}"),
// with fast pre-filtering and bounded decode attempts/bytes to prevent quadratic blowup on adversarial text.
func extractEmbeddedJSONMap(s string) map[string]any {
	attempts := 0
	var scannedBytes int64
	for start := 0; start < len(s) && attempts < maxEmbeddedJSONAttempts && scannedBytes < maxEmbeddedJSONTotalBytes; {
		rel := strings.IndexByte(s[start:], '{')
		if rel < 0 {
			return nil
		}
		pos := start + rel
		// Valid JSON objects must begin with '"' or '}' after optional ASCII whitespace.
		next := pos + 1
		for next < len(s) && (s[next] == ' ' || s[next] == '\t' || s[next] == '\r' || s[next] == '\n') {
			next++
		}
		if next >= len(s) || (s[next] != '"' && s[next] != '}') {
			start = pos + 1
			continue
		}
		attempts++
		remaining := maxEmbeddedJSONTotalBytes - scannedBytes
		dec := json.NewDecoder(io.LimitReader(strings.NewReader(s[pos:]), remaining))
		var m map[string]any
		err := dec.Decode(&m)
		consumed := dec.InputOffset()
		if consumed <= 0 {
			consumed = 1
		}
		scannedBytes += consumed
		if err == nil && m != nil {
			return m
		}
		start = pos + 1
	}
	return nil
}

func normalizeName(name string) string {
	s := strings.TrimSpace(name)
	if idx := strings.LastIndexAny(s, ":/"); idx >= 0 {
		s = s[idx+1:]
	}
	var b strings.Builder
	b.Grow(len(s) + 4)
	for i, r := range s {
		if r == '-' || r == '.' || r == ' ' {
			b.WriteByte('_')
			continue
		}
		if r >= 'A' && r <= 'Z' {
			if i > 0 {
				prev := s[i-1]
				if (prev >= 'a' && prev <= 'z') || (prev >= '0' && prev <= '9') {
					b.WriteByte('_')
				}
			}
			b.WriteByte(byte(r + ('a' - 'A')))
		} else {
			b.WriteRune(r)
		}
	}
	res := strings.Trim(b.String(), "_")
	for strings.Contains(res, "__") {
		res = strings.ReplaceAll(res, "__", "_")
	}
	return res
}

func extractToolNameFromTitle(title string) string {
	t := strings.TrimSpace(title)
	if t == "" {
		return ""
	}
	// Strip common ACP tool title prefixes like "Run swarm", "Run post_message", "Call read_board".
	lower := strings.ToLower(t)
	for _, prefix := range []string{"run ", "call ", "execute ", "invoke "} {
		if strings.HasPrefix(lower, prefix) {
			t = strings.TrimSpace(t[len(prefix):])
			break
		}
	}
	// Take leading token before space, colon, or '(' (e.g. "swarm: status" or "read_board(since=10)").
	if idx := strings.IndexAny(t, " :(\t\n"); idx > 0 {
		return t[:idx]
	}
	return t
}

func formatBriefText(name, brief string) string {
	if brief == "" {
		return ""
	}
	if name != "" && !strings.HasPrefix(brief, "@") {
		return "@" + name + " " + brief
	}
	return brief
}

func extractTaskString(v any) string {
	switch tv := v.(type) {
	case string:
		return strings.TrimSpace(tv)
	case map[string]any:
		return firstNonEmpty(
			getString(tv, "task", "Task", "title", "Title", "summary", "Summary", "goal", "Goal", "description", "name"),
		)
	default:
		return ""
	}
}

func threadsEqual(a, b []SwarmThread) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i].ID != b[i].ID || a[i].Title != b[i].Title || a[i].Goal != b[i].Goal || len(a[i].Tasks) != len(b[i].Tasks) {
			return false
		}
		for j := range a[i].Tasks {
			if a[i].Tasks[j] != b[i].Tasks[j] {
				return false
			}
		}
	}
	return true
}

func extractRegexGroup(re *regexp.Regexp, s string) string {
	if s == "" {
		return ""
	}
	m := re.FindStringSubmatch(s)
	if len(m) >= 2 {
		return strings.TrimSpace(m[1])
	}
	return ""
}

func truncateRunes(s string, max int) string {
	if max <= 0 {
		return ""
	}
	runes := []rune(s)
	if len(runes) <= max {
		return s
	}
	if max <= 3 {
		return string(runes[:max])
	}
	return string(runes[:max-3]) + "..."
}

func cloneRaw(b json.RawMessage) json.RawMessage {
	if len(b) == 0 {
		return nil
	}
	cp := make(json.RawMessage, len(b))
	copy(cp, b)
	return cp
}

func lookupValue(m map[string]any, keys ...string) (any, bool) {
	if m == nil {
		return nil, false
	}
	for _, k := range keys {
		if v, ok := m[k]; ok {
			return v, true
		}
	}
	// Case-insensitive fallback (handles PascalCase / camelCase / snake_case differences seamlessly).
	for _, k := range keys {
		for mk, mv := range m {
			if strings.EqualFold(mk, k) {
				return mv, true
			}
		}
	}
	return nil, false
}

func getMap(m map[string]any, keys ...string) map[string]any {
	v, ok := lookupValue(m, keys...)
	if !ok {
		return nil
	}
	sub, _ := v.(map[string]any)
	return sub
}

func getSlice(m map[string]any, keys ...string) ([]any, bool) {
	v, ok := lookupValue(m, keys...)
	if !ok {
		return nil, false
	}
	sl, ok := v.([]any)
	return sl, ok
}

func getString(m map[string]any, keys ...string) string {
	s, _ := getStringOK(m, keys...)
	return s
}

func getStringOK(m map[string]any, keys ...string) (string, bool) {
	v, ok := lookupValue(m, keys...)
	if !ok {
		return "", false
	}
	s, ok := v.(string)
	return s, ok
}

func getInt(m map[string]any, keys ...string) int {
	v, ok := lookupValue(m, keys...)
	if !ok || v == nil {
		return 0
	}
	switch tv := v.(type) {
	case float64:
		return int(tv)
	case int:
		return tv
	case int64:
		return int(tv)
	case json.Number:
		if n, err := tv.Int64(); err == nil {
			return int(n)
		}
	case string:
		if n, err := strconv.Atoi(strings.TrimSpace(tv)); err == nil {
			return n
		}
	}
	return 0
}

func firstNonEmpty(values ...string) string {
	for _, v := range values {
		if trimmed := strings.TrimSpace(v); trimmed != "" {
			return trimmed
		}
	}
	return ""
}
