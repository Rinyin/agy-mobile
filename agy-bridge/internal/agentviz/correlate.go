package agentviz

import (
	"path/filepath"
	"regexp"
	"strings"
)

var (
	reConversationURI   = regexp.MustCompile(`(?i)conversation://([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[a-zA-Z0-9_-]{8,})`)
	reBrainArtifactPath = regexp.MustCompile(`(?i)(?:^|[/\\])brain[/\\]+([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})[/\\]+([^"'\r\n\s,)}\]]+)`)
	reWorktreeSwarmDir  = regexp.MustCompile(`(?i)worktrees[/\\]+([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})[/\\]+swarm-([a-z0-9][a-z0-9_-]*?)-[0-9a-f]{6,}(?:$|[/\\])`)
	reTokenSplit        = regexp.MustCompile(`[^a-z0-9]+`)
)

var convIDKeys = []string{
	"conversation_id", "conversationId", "ConversationID",
	"session_id", "sessionId", "SessionID",
	"worker_session_id", "workerSessionId",
	"child_session_id", "childSessionId",
	"subagent_id", "subagentId",
	"agent_id", "agentId",
}

var genericFilenameTokens = map[string]struct{}{
	"light": {}, "dark": {}, "test": {}, "file": {}, "image": {},
	"screen": {}, "shot": {}, "report": {}, "output": {}, "index": {},
	"temp": {}, "tmp": {}, "data": {}, "json": {}, "yaml": {}, "text": {},
}

// extractConversationID looks for an official worker/subagent conversation ID across
// primaryMap, metaMap (including common nested envelopes), and raw text snippets,
// skipping parentSessionID so the parent session is never misattributed to a worker.
func extractConversationID(parentSessionID string, primaryMap, metaMap map[string]any, texts ...string) string {
	isValid := func(v string) bool {
		v = strings.TrimSpace(v)
		if len(v) < 6 {
			return false
		}
		if parentSessionID != "" && strings.EqualFold(v, parentSessionID) {
			return false
		}
		return true
	}

	if id := extractConvIDFromMap(primaryMap, isValid, 0); id != "" {
		return id
	}
	if id := extractConvIDFromMap(metaMap, isValid, 0); id != "" {
		return id
	}
	for _, txt := range texts {
		if strings.TrimSpace(txt) == "" {
			continue
		}
		if m := reConversationURI.FindStringSubmatch(txt); len(m) >= 2 && isValid(m[1]) {
			return strings.TrimSpace(m[1])
		}
		if m := reConversationID.FindStringSubmatch(txt); len(m) >= 2 && isValid(m[1]) {
			return strings.TrimSpace(m[1])
		}
	}
	return ""
}

func extractConvIDFromMap(m map[string]any, isValid func(string) bool, depth int) string {
	if m == nil || depth > 3 {
		return ""
	}
	for _, k := range convIDKeys {
		if v := strings.TrimSpace(getString(m, k)); isValid(v) {
			return v
		}
	}
	for _, nestedKey := range []string{"member", "worker", "session", "subagent", "data", "result", "antigravity", "swarm"} {
		if sub := getMap(m, nestedKey); sub != nil {
			if v := extractConvIDFromMap(sub, isValid, depth+1); v != "" {
				return v
			}
		}
	}
	return ""
}

func correlateMetaMembers(sw *SwarmState, metaMap map[string]any, parentSessionID string) bool {
	if sw == nil || metaMap == nil {
		return false
	}
	changed := false
	mapsToCheck := []map[string]any{metaMap}
	if ag := getMap(metaMap, "antigravity"); ag != nil {
		mapsToCheck = append(mapsToCheck, ag)
		if swm := getMap(ag, "swarm"); swm != nil {
			mapsToCheck = append(mapsToCheck, swm)
		}
	}
	if swm := getMap(metaMap, "swarm"); swm != nil {
		mapsToCheck = append(mapsToCheck, swm)
	}
	for _, mp := range mapsToCheck {
		if rawMembers, ok := getSlice(mp, "members", "roster", "workers"); ok {
			for _, item := range rawMembers {
				mm, ok := item.(map[string]any)
				if !ok {
					continue
				}
				m := parseSwarmMemberMap(mm, parentSessionID)
				if m.Name != "" && upsertSwarmMember(sw, m) {
					changed = true
				}
			}
		}
	}
	return changed
}

// correlateBoardMessageForID extracts worker conversation IDs referenced inside a Swarm
// board message (e.g. a worker posting its own conversation://<uuid> or brain/<uuid>/<file>
// artifact path). Strictly reads only ACP message text, never touches disk.
func correlateBoardMessageForID(sw *SwarmState, msg SwarmBoardMessage, parentSessionID string, memberBriefs map[string]string) bool {
	if sw == nil || strings.TrimSpace(msg.Text) == "" {
		return false
	}
	changed := false
	agent := strings.TrimSpace(msg.Agent)
	isWorkerAuthor := agent != "" && !strings.EqualFold(agent, "coordinator")

	if isWorkerAuthor {
		// If a worker itself posts conversation://<uuid> or a brain/<uuid>/... artifact path,
		// bind that UUID directly to the worker when it doesn't already have one.
		if idx := findSwarmMemberIndex(sw, agent); idx >= 0 && sw.Members[idx].ConversationID == "" {
			if id := extractConversationID(parentSessionID, nil, nil, msg.Text); id != "" && !isConversationIDAssigned(sw, id) {
				sw.Members[idx].ConversationID = id
				return true
			}
			for _, m := range reBrainArtifactPath.FindAllStringSubmatch(msg.Text, -1) {
				if len(m) >= 3 {
					uid := strings.ToLower(strings.TrimSpace(m[1]))
					if uid != "" && !strings.EqualFold(uid, parentSessionID) && !isSwarmInternalFile(m[2]) && !isConversationIDAssigned(sw, uid) {
						sw.Members[idx].ConversationID = uid
						return true
					}
				}
			}
		}
	}

	// Coordinator / general posts referencing brain/<uuid>/<file> can also be matched safely.
	if !strings.EqualFold(msg.Kind, "brief") {
		for _, m := range reBrainArtifactPath.FindAllStringSubmatch(msg.Text, -1) {
			if len(m) >= 3 {
				if correlateBrainArtifactToMember(sw, m[1], m[2], parentSessionID, memberBriefs) {
					changed = true
				}
			}
		}
	}
	return changed
}

// correlateToolEventBrainRefs inspects official ACP tool call metadata (Locations, Title,
// RawInput file paths, Meta) for worker brain artifact paths (brain/<uuid>/<file>) emitted
// during session/load replay or live execution when the coordinator inspects a worker's output.
// Strictly ToS-compliant: parses ONLY strings present in official ACP notifications.
func correlateToolEventBrainRefs(sw *SwarmState, ev ToolEvent, inMap, outMap, metaMap map[string]any, outText string, memberBriefs map[string]string) bool {
	if sw == nil || len(sw.Members) == 0 {
		return false
	}

	candidates := make([]string, 0, len(ev.Locations)+6)
	candidates = append(candidates, ev.Locations...)
	if strings.TrimSpace(ev.Title) != "" {
		candidates = append(candidates, ev.Title)
	}
	if inMap != nil {
		for _, k := range []string{"Path", "path", "filePath", "file_path", "target_file", "targetFile", "TargetFile", "uri", "URI"} {
			if p := getString(inMap, k); p != "" {
				candidates = append(candidates, p)
			}
		}
	}
	if metaMap != nil {
		if correlateMetaMembers(sw, metaMap, ev.ParentSessionID) {
			return true
		}
	}

	changed := false
	for _, s := range candidates {
		if !strings.Contains(strings.ToLower(s), "brain") {
			continue
		}
		for _, m := range reBrainArtifactPath.FindAllStringSubmatch(s, -1) {
			if len(m) >= 3 {
				if correlateBrainArtifactToMember(sw, m[1], m[2], ev.ParentSessionID, memberBriefs) {
					changed = true
				}
			}
		}
	}
	return changed
}

// BackfillFromToolSummary backfills Swarm member ConversationIDs from previously persisted
// SQLite tool_call/tool_call_update event summaries (Title, input_summary, output) so
// historical cached sessions gain worker session IDs without re-triggering session/load.
func BackfillFromToolSummary(act *AgentActivity, parentSessionID, title, inputSummary, output string) bool {
	if act == nil || act.Swarm == nil || len(act.Swarm.Members) == 0 {
		return false
	}
	changed := false
	for _, s := range []string{title, inputSummary, output} {
		if !strings.Contains(strings.ToLower(s), "brain") {
			continue
		}
		for _, m := range reBrainArtifactPath.FindAllStringSubmatch(s, -1) {
			if len(m) >= 3 {
				if correlateBrainArtifactToMember(act.Swarm, m[1], m[2], parentSessionID, nil) {
					changed = true
				}
			}
		}
	}
	return changed
}

func correlateBrainArtifactToMember(sw *SwarmState, rawUUID, relPath, parentSessionID string, memberBriefs map[string]string) bool {
	if sw == nil {
		return false
	}
	uid := strings.ToLower(strings.TrimSpace(rawUUID))
	if uid == "" || strings.EqualFold(uid, parentSessionID) {
		return false
	}
	if isSwarmInternalFile(relPath) {
		return false
	}
	if isConversationIDAssigned(sw, uid) {
		return false
	}

	normRel := strings.ReplaceAll(strings.TrimSpace(relPath), `\`, "/")
	base := normRel
	if idx := strings.LastIndex(normRel, "/"); idx >= 0 {
		base = normRel[idx+1:]
	}
	baseLow := strings.ToLower(base)
	relLow := strings.ToLower(normRel)
	ext := strings.ToLower(filepath.Ext(baseLow))
	stem := strings.TrimSuffix(baseLow, ext)
	isImage := ext == ".png" || ext == ".jpg" || ext == ".jpeg" || ext == ".webp" || ext == ".gif"

	tokens := splitSignificantTokens(stem)

	// Build fallback brief text map from sw.Messages (kind=="brief") when memberBriefs isn't populated.
	briefIndex := buildMemberBriefIndex(sw, memberBriefs)

	bestIdx := -1
	bestScore := 0
	secondBest := 0

	for i, m := range sw.Members {
		name := strings.TrimSpace(m.Name)
		if name == "" || strings.EqualFold(name, "coordinator") || m.ConversationID != "" {
			continue
		}
		nameLow := strings.ToLower(name)
		score := 0

		// 1. Direct member name match in artifact filename or relative path.
		if containsWordToken(stem, nameLow) {
			score += 100
		} else if containsWordToken(relLow, nameLow) {
			score += 80
		}

		// 2. Significant filename tokens appearing in member name (e.g. "desktop" in "desktop-ui").
		nameTokens := splitSignificantTokens(nameLow)
		for _, tok := range tokens {
			if _, generic := genericFilenameTokens[tok]; generic {
				continue
			}
			for _, nt := range nameTokens {
				if tok == nt {
					score += 25
					break
				}
			}
		}

		// 3. Filename / token correlation against member's brief and task.
		contextText := strings.ToLower(m.Task + " " + briefIndex[nameLow])
		if contextText != "" {
			if baseLow != "" && strings.Contains(contextText, baseLow) {
				score += 60
			}
			matchedTokens := 0
			for _, tok := range tokens {
				if _, generic := genericFilenameTokens[tok]; generic {
					continue
				}
				if strings.Contains(contextText, tok) {
					matchedTokens++
				}
			}
			if matchedTokens > 4 {
				matchedTokens = 4
			}
			score += matchedTokens * 15

			if isImage && hasUIArtifactKeywords(contextText) {
				score += 20
			}
		}

		// 4. Chronological liveness tie-breaker during session/load replay:
		// when a coordinator inspects a worker's artifact, that worker is typically not yet killed.
		if score > 0 && !strings.EqualFold(m.State, "killed") {
			score += 15
		}

		if score > bestScore {
			secondBest = bestScore
			bestScore = score
			bestIdx = i
		} else if score > secondBest {
			secondBest = score
		}
	}

	// Require a clear, unique match (never guess on ties or weak signals).
	if bestIdx >= 0 && bestScore >= 40 && bestScore > secondBest {
		sw.Members[bestIdx].ConversationID = uid
		return true
	}
	return false
}

// CorrelateWithSessionList resolves missing Swarm member ConversationIDs strictly from
// official ACP `session/list` items (never touches ~/.gemini/ on disk):
//  1. Worktree CWD match: item.Cwd matches member.Workspace or contains
//     `worktrees/<parentSessionID>/swarm-<memberName>-<hash>`.
//  2. Same-workspace title match: item shares parentCwd (or parent worktree) and its
//     title explicitly identifies a unique unmatched member name.
func CorrelateWithSessionList(act *AgentActivity, parentSessionID, parentCwd string, items []SessionRef) bool {
	if act == nil || act.Swarm == nil || len(act.Swarm.Members) == 0 || len(items) == 0 {
		return false
	}
	sw := act.Swarm
	changed := false
	normParentCwd := normalizeSlashPath(parentCwd)

	// Pass 1: exact worktree / workspace CWD correlation.
	for _, it := range items {
		sid := strings.TrimSpace(it.SessionID)
		if sid == "" || strings.EqualFold(sid, parentSessionID) || isConversationIDAssigned(sw, sid) {
			continue
		}
		normCwd := normalizeSlashPath(it.Cwd)
		if normCwd == "" {
			continue
		}

		// 1a. Match against recorded SwarmMember.Workspace (from live swarm status/add).
		matched := false
		for i := range sw.Members {
			if sw.Members[i].ConversationID != "" || sw.Members[i].Workspace == "" {
				continue
			}
			if strings.EqualFold(normalizeSlashPath(sw.Members[i].Workspace), normCwd) {
				sw.Members[i].ConversationID = sid
				changed = true
				matched = true
				break
			}
		}
		if matched {
			continue
		}

		// 1b. Parse official ACP worktree path pattern `worktrees/<parentID>/swarm-<name>-<hash>`.
		if m := reWorktreeSwarmDir.FindStringSubmatch(normCwd); len(m) >= 3 {
			wtParent := strings.TrimSpace(m[1])
			wtMember := strings.TrimSpace(m[2])
			if parentSessionID != "" && !strings.EqualFold(wtParent, parentSessionID) {
				continue
			}
			if idx := findSwarmMemberIndex(sw, wtMember); idx >= 0 && sw.Members[idx].ConversationID == "" {
				sw.Members[idx].ConversationID = sid
				if sw.Members[idx].Workspace == "" {
					sw.Members[idx].Workspace = it.Cwd
				}
				changed = true
			}
		}
	}

	// Pass 2: unique title correlation for items scoped to the parent's workspace/worktree.
	for _, it := range items {
		sid := strings.TrimSpace(it.SessionID)
		title := strings.TrimSpace(it.Title)
		if sid == "" || title == "" || strings.EqualFold(sid, parentSessionID) || isConversationIDAssigned(sw, sid) {
			continue
		}
		normCwd := normalizeSlashPath(it.Cwd)
		sameScope := (normParentCwd != "" && strings.EqualFold(normCwd, normParentCwd)) ||
			(parentSessionID != "" && strings.Contains(strings.ToLower(normCwd), strings.ToLower(parentSessionID)))
		if !sameScope {
			continue
		}

		titleLow := strings.ToLower(title)
		matchedIdx := -1
		matchCount := 0
		for i, m := range sw.Members {
			name := strings.TrimSpace(m.Name)
			if name == "" || strings.EqualFold(name, "coordinator") || m.ConversationID != "" {
				continue
			}
			if matchesMemberTitle(titleLow, strings.ToLower(name)) {
				matchedIdx = i
				matchCount++
			}
		}
		if matchCount == 1 && matchedIdx >= 0 {
			sw.Members[matchedIdx].ConversationID = sid
			changed = true
		}
	}

	return changed
}

func matchesMemberTitle(titleLow, nameLow string) bool {
	if len(nameLow) < 3 {
		return false
	}
	if titleLow == nameLow {
		return true
	}
	for _, pat := range []string{
		"@" + nameLow,
		"[" + nameLow + "]",
		"(" + nameLow + ")",
		nameLow + ":",
		"swarm: " + nameLow,
		"swarm " + nameLow,
	} {
		if strings.Contains(titleLow, pat) {
			return true
		}
	}
	return false
}

func buildMemberBriefIndex(sw *SwarmState, explicit map[string]string) map[string]string {
	idx := make(map[string]string, len(sw.Members))
	for k, v := range explicit {
		idx[strings.ToLower(k)] = v
	}
	for _, msg := range sw.Messages {
		if !strings.EqualFold(msg.Kind, "brief") {
			continue
		}
		txt := strings.TrimSpace(msg.Text)
		if strings.HasPrefix(txt, "@") {
			end := strings.IndexAny(txt, " \t\r\n,:")
			if end > 1 {
				target := strings.ToLower(strings.TrimSpace(txt[1:end]))
				if target != "" && idx[target] == "" {
					idx[target] = txt
				}
			}
		}
	}
	return idx
}

func isSwarmInternalFile(relPath string) bool {
	norm := strings.ToLower(strings.ReplaceAll(strings.TrimSpace(relPath), `\`, "/"))
	return strings.Contains(norm, "swarm/plan.json") ||
		strings.Contains(norm, ".system_generated/") ||
		strings.HasSuffix(norm, "/transcript.jsonl") ||
		strings.HasSuffix(norm, "/transcript_full.jsonl")
}

func findSwarmMemberIndex(sw *SwarmState, name string) int {
	if sw == nil || strings.TrimSpace(name) == "" {
		return -1
	}
	for i := range sw.Members {
		if strings.EqualFold(sw.Members[i].Name, name) {
			return i
		}
	}
	return -1
}

func isConversationIDAssigned(sw *SwarmState, convID string) bool {
	if sw == nil || strings.TrimSpace(convID) == "" {
		return false
	}
	for _, m := range sw.Members {
		if strings.EqualFold(strings.TrimSpace(m.ConversationID), convID) {
			return true
		}
	}
	return false
}

func splitSignificantTokens(s string) []string {
	raw := reTokenSplit.Split(strings.ToLower(s), -1)
	seen := make(map[string]struct{}, len(raw))
	out := make([]string, 0, len(raw))
	for _, tok := range raw {
		if len(tok) < 4 {
			continue
		}
		if _, dup := seen[tok]; dup {
			continue
		}
		seen[tok] = struct{}{}
		out = append(out, tok)
	}
	return out
}

func containsWordToken(haystack, needle string) bool {
	if needle == "" || haystack == "" {
		return false
	}
	pos := 0
	for {
		rel := strings.Index(haystack[pos:], needle)
		if rel < 0 {
			return false
		}
		start := pos + rel
		end := start + len(needle)
		leftOK := start == 0 || !isWordChar(haystack[start-1])
		rightOK := end == len(haystack) || !isWordChar(haystack[end])
		if leftOK && rightOK {
			return true
		}
		pos = start + 1
	}
}

func isWordChar(b byte) bool {
	return (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9')
}

func hasUIArtifactKeywords(text string) bool {
	for _, kw := range []string{"screenshot", "playwright", "1360x860", "canvas", "react", "visual", "desktop ui", "theme", "light", "dark"} {
		if strings.Contains(text, kw) {
			return true
		}
	}
	return false
}

func normalizeSlashPath(p string) string {
	s := strings.TrimSpace(p)
	if s == "" {
		return ""
	}
	s = strings.TrimPrefix(s, "file://")
	s = strings.ReplaceAll(s, "%3A", ":")
	s = strings.ReplaceAll(s, "%3a", ":")
	s = strings.ReplaceAll(s, `\`, "/")
	if len(s) >= 3 && s[0] == '/' && ((s[1] >= 'a' && s[1] <= 'z') || (s[1] >= 'A' && s[1] <= 'Z')) && s[2] == ':' {
		s = s[1:]
	}
	return strings.TrimRight(s, "/")
}
