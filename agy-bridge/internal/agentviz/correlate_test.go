package agentviz

import (
	"encoding/json"
	"testing"
	"time"
)

func TestSwarmConversationIDExtraction_AllWireShapesAndPreservation(t *testing.T) {
	tr := NewTracker(nil)
	t0 := time.Date(2026, 12, 2, 1, 0, 0, 0, time.UTC)
	const parentID = "ef7183ae-bacb-4cff-98eb-87160617b83f"

	// 1. Failed swarm add must NOT create a ghost member.
	if tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "tc-fail",
		ToolName:        "swarm",
		Status:          "failed",
		RawInput:        json.RawMessage(`{"action":"add","name":"ghost-worker","brief":"failed share"}`),
		RawOutput:       json.RawMessage(`"failed to share every workspace"`),
	}, t0) {
		t.Fatal("failed swarm add should not mutate activity")
	}

	// 2. Worker A: conversation ID provided in _meta on tool_call_update.
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "tc-add-a",
		ToolName:        "swarm",
		Status:          "running",
		RawInput:        json.RawMessage(`{"action":"add","name":"worker-a","brief":"Do A"}`),
	}, t0.Add(time.Second))
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "tc-add-a",
		Status:          "completed",
		Meta:            json.RawMessage(`{"antigravity":{"worker_session_id":"11111111-2222-3333-4444-555555555551"}}`),
	}, t0.Add(2*time.Second))

	// 3. Worker B: conversation:// link inside content_text.
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "tc-add-b",
		ToolName:        "swarm",
		Status:          "completed",
		RawInput:        json.RawMessage(`{"action":"add","name":"worker-b","brief":"Do B"}`),
		ContentText:     "Spawned worker-b at conversation://11111111-2222-3333-4444-555555555552",
	}, t0.Add(3*time.Second))

	// 4. Subsequent plan.json write, live swarm status (omitting conversation_id, with workspace),
	//    and swarm kill MUST preserve existing non-empty ConversationIDs!
	planInput, _ := json.Marshal(map[string]any{
		"Path":    "/tmp/swarm/plan.json",
		"Content": `{"goal":{"title":"Goal"},"tasks":{"worker-a":"Task A","worker-b":"Task B"}}`,
	})
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "tc-plan",
		ToolName:        "write_file",
		Status:          "completed",
		RawInput:        planInput,
	}, t0.Add(4*time.Second))

	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "tc-status",
		ToolName:        "swarm",
		Status:          "completed",
		RawInput:        json.RawMessage(`{"action":"status"}`),
		RawOutput: json.RawMessage(`{
			"title": "Test Swarm",
			"head": 4,
			"members": [
				{"name":"worker-a","role":"worker","state":"waiting","workspace":"/C:/worktrees/ef7183ae-bacb-4cff-98eb-87160617b83f/swarm-worker-a-deadbeef"},
				{"name":"worker-b","role":"worker","state":"working"}
			]
		}`),
	}, t0.Add(5*time.Second))

	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "tc-kill",
		ToolName:        "swarm",
		Status:          "completed",
		RawInput:        json.RawMessage(`{"action":"kill","name":"worker-a"}`),
	}, t0.Add(6*time.Second))

	act := tr.Activity()
	if act.Swarm == nil {
		t.Fatal("expected non-nil Swarm")
	}
	byName := map[string]SwarmMember{}
	for _, m := range act.Swarm.Members {
		byName[m.Name] = m
	}
	if _, hasGhost := byName["ghost-worker"]; hasGhost {
		t.Fatalf("ghost-worker from failed add should not exist: %+v", byName)
	}
	if byName["worker-a"].ConversationID != "11111111-2222-3333-4444-555555555551" || byName["worker-a"].State != "killed" {
		t.Fatalf("worker-a lost conversation_id or wrong state: %+v", byName["worker-a"])
	}
	if byName["worker-a"].Workspace == "" {
		t.Fatalf("expected worker-a workspace preserved from swarm status: %+v", byName["worker-a"])
	}
	if byName["worker-b"].ConversationID != "11111111-2222-3333-4444-555555555552" {
		t.Fatalf("worker-b lost conversation_id: %+v", byName["worker-b"])
	}
}

func TestSwarmConversationID_BrainArtifactCorrelationAndBackfill(t *testing.T) {
	tr := NewTracker(nil)
	t0 := time.Date(2026, 12, 2, 1, 10, 0, 0, time.UTC)
	const parentID = "ef7183ae-bacb-4cff-98eb-87160617b83f"

	// Mirror exact agy acp v1.5.21 session/load replay: kind:"other" swarm tools omit rawOutput.
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t1",
		ToolName:        "swarm",
		Status:          "completed",
		RawInput:        json.RawMessage(`{"action":"add","name":"desktop-rust","brief":"Build Tauri v2 Rust sidecar and DPAPI vault"}`),
	}, t0)
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t2",
		ToolName:        "swarm",
		Status:          "completed",
		RawInput:        json.RawMessage(`{"action":"add","name":"desktop-ui","brief":"Build React desktop UI with Playwright 1360x860 light and dark screenshots"}`),
	}, t0.Add(time.Second))
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t3",
		ToolName:        "swarm",
		Status:          "completed",
		RawInput:        json.RawMessage(`{"action":"add","name":"verifier","brief":"Run independent ToS audit and desktop verification screenshots"}`),
	}, t0.Add(2*time.Second))

	// Parent's own plan.json brain path MUST be ignored.
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t-plan",
		ToolName:        "write_file",
		Title:           "File /C:/Users/Rinyi/.gemini/antigravity/brain/" + parentID + "/.system_generated/swarm/plan.json",
		Status:          "completed",
		Locations:       []string{"/C:/Users/Rinyi/.gemini/antigravity/brain/" + parentID + "/.system_generated/swarm/plan.json"},
		RawInput: json.RawMessage(`{
			"Path": "C:\\Users\\Rinyi\\.gemini\\antigravity\\brain\\` + parentID + `\\.system_generated\\swarm\\plan.json",
			"Content": "{\"goal\":{\"title\":\"Ship Desktop\"},\"tasks\":{\"desktop-ui\":\"Build React UI\",\"desktop-rust\":\"Build Rust sidecar\",\"verifier\":\"Audit build\"}}"
		}`),
	}, t0.Add(3*time.Second))

	// Coordinator reads desktop-ui's screenshot artifact during session/load replay.
	if !tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t-read-ui",
		ToolName:        "read_file",
		Title:           "File /C:/Users/Rinyi/.gemini/antigravity/brain/125bd3f1-9bba-45b0-993a-c83f44d072bb/desktop-light-1360x860.png",
		Status:          "completed",
		Locations:       []string{"/C:/Users/Rinyi/.gemini/antigravity/brain/125bd3f1-9bba-45b0-993a-c83f44d072bb/desktop-light-1360x860.png"},
	}, t0.Add(4*time.Second)) {
		t.Fatal("expected read_file brain artifact to correlate desktop-ui")
	}

	// Kill desktop-ui, then coordinator reads verifier's artifact.
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t-kill-ui",
		ToolName:        "swarm",
		Status:          "completed",
		RawInput:        json.RawMessage(`{"action":"kill","name":"desktop-ui"}`),
	}, t0.Add(5*time.Second))

	if !tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t-read-ver",
		ToolName:        "read_file",
		Title:           "File /C:/Users/Rinyi/.gemini/antigravity/brain/a9be2ca0-55cb-4f49-b3c2-11950e2d12c0/verifier-light-1360x860.png",
		Status:          "completed",
		Locations:       []string{"/C:/Users/Rinyi/.gemini/antigravity/brain/a9be2ca0-55cb-4f49-b3c2-11950e2d12c0/verifier-light-1360x860.png"},
	}, t0.Add(6*time.Second)) {
		t.Fatal("expected read_file brain artifact to correlate verifier")
	}

	// Spawn fix-desktop later, then read its draft-canvas screenshot.
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t-add-fix",
		ToolName:        "swarm",
		Status:          "completed",
		RawInput:        json.RawMessage(`{"action":"add","name":"fix-desktop","brief":"Fix draft canvas layout and capture draft-canvas-light.png screenshot"}`),
	}, t0.Add(7*time.Second))
	if !tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t-read-fix",
		ToolName:        "read_file",
		Title:           "File /C:/Users/Rinyi/.gemini/antigravity/brain/2f1b9c28-bc9e-4fba-b5e7-0c79d64c0857/draft-canvas-light.png",
		Status:          "completed",
		Locations:       []string{"/C:/Users/Rinyi/.gemini/antigravity/brain/2f1b9c28-bc9e-4fba-b5e7-0c79d64c0857/draft-canvas-light.png"},
	}, t0.Add(8*time.Second)) {
		t.Fatal("expected read_file brain artifact to correlate fix-desktop")
	}

	// Board message authored by worker carrying its own conversation:// link.
	tr.Apply(ToolEvent{
		ParentSessionID: parentID,
		ToolCallID:      "t-rb",
		ToolName:        "read_board",
		Status:          "completed",
		RawOutput: json.RawMessage(`{
			"head": 9,
			"messages": [
				{"seq":9,"agent":"desktop-rust","text":"@coordinator [done] see conversation://3ad4f995-6a9d-46f9-8bdb-c61d46bf5723","kind":"post"}
			]
		}`),
	}, t0.Add(9*time.Second))

	byName := map[string]SwarmMember{}
	for _, m := range tr.Activity().Swarm.Members {
		byName[m.Name] = m
	}
	if byName["desktop-ui"].ConversationID != "125bd3f1-9bba-45b0-993a-c83f44d072bb" {
		t.Errorf("desktop-ui mismatch: %+v", byName["desktop-ui"])
	}
	if byName["verifier"].ConversationID != "a9be2ca0-55cb-4f49-b3c2-11950e2d12c0" {
		t.Errorf("verifier mismatch: %+v", byName["verifier"])
	}
	if byName["fix-desktop"].ConversationID != "2f1b9c28-bc9e-4fba-b5e7-0c79d64c0857" {
		t.Errorf("fix-desktop mismatch: %+v", byName["fix-desktop"])
	}
	if byName["desktop-rust"].ConversationID != "3ad4f995-6a9d-46f9-8bdb-c61d46bf5723" {
		t.Errorf("desktop-rust mismatch: %+v", byName["desktop-rust"])
	}

	// Verify BackfillFromToolSummary also handles JSON-escaped Windows backslashes on cached activities.
	cached := &AgentActivity{
		Subagents: []SubagentInfo{},
		Swarm: &SwarmState{
			Members: []SwarmMember{
				{Name: "verifier", State: "killed", Task: "Audit diffs"},
			},
		},
	}
	if !BackfillFromToolSummary(cached, parentID, "", `{"Path":"C:\\Users\\Rinyi\\.gemini\\antigravity\\brain\\a9be2ca0-55cb-4f49-b3c2-11950e2d12c0\\verifier-report.png"}`, "") {
		t.Fatal("expected BackfillFromToolSummary to match JSON-escaped Windows brain path")
	}
	if cached.Swarm.Members[0].ConversationID != "a9be2ca0-55cb-4f49-b3c2-11950e2d12c0" {
		t.Fatalf("unexpected backfilled ID: %+v", cached.Swarm.Members[0])
	}
}

func TestSwarmConversationID_SessionListCorrelation(t *testing.T) {
	const parentID = "ef7183ae-bacb-4cff-98eb-87160617b83f"
	act := &AgentActivity{
		Subagents: []SubagentInfo{},
		Swarm: &SwarmState{
			Members: []SwarmMember{
				{Name: "coordinator", Role: "coordinator", State: "waiting"},
				{Name: "bridge-core", Role: "worker", State: "killed", Workspace: `/C:/Users/Rinyi/.gemini/antigravity/worktrees/` + parentID + `/swarm-bridge-core-d8adff4f`},
				{Name: "android-sync", Role: "worker", State: "killed"},
				{Name: "env-setup", Role: "worker", State: "killed"},
				{Name: "already-set", Role: "worker", State: "waiting", ConversationID: "existing-id-1234"},
			},
		},
	}

	items := []SessionRef{
		// Parent itself must never be bound to a worker.
		{SessionID: parentID, Cwd: `C:\Users\Rinyi\Documents\agy-mobile`, Title: "Windows Antigravity Client Development"},
		// Exact workspace match for bridge-core.
		{SessionID: "91fcabcf-eeb2-4199-a07c-0dfe991b92f6", Cwd: `C:\Users\Rinyi\.gemini\antigravity\worktrees\` + parentID + `\swarm-bridge-core-d8adff4f`, Title: "Bridge"},
		// Worktree naming match for android-sync (no recorded Workspace field).
		{SessionID: "39a96386-93c3-419d-bb03-1f1eb3a92ed1", Cwd: `/c%3A/Users/Rinyi/.gemini/antigravity/worktrees/` + parentID + `/swarm-android-sync-1aa3694c`, Title: "Android"},
		// Unique same-scope title match for env-setup.
		{SessionID: "f3047e3f-0482-4288-9759-446fd0f5884b", Cwd: `C:\Users\Rinyi\Documents\agy-mobile`, Title: "[env-setup] Provision Windows toolchains"},
		// Different parent's worktree must NOT match.
		{SessionID: "other-parent-worker", Cwd: `C:\Users\Rinyi\.gemini\antigravity\worktrees\00000000-0000-0000-0000-000000000000\swarm-already-set-abcdef12`, Title: "Wrong parent"},
	}

	if !CorrelateWithSessionList(act, parentID, `C:\Users\Rinyi\Documents\agy-mobile`, items) {
		t.Fatal("expected CorrelateWithSessionList to return true")
	}

	byName := map[string]SwarmMember{}
	for _, m := range act.Swarm.Members {
		byName[m.Name] = m
	}
	if byName["bridge-core"].ConversationID != "91fcabcf-eeb2-4199-a07c-0dfe991b92f6" {
		t.Errorf("bridge-core mismatch: %+v", byName["bridge-core"])
	}
	if byName["android-sync"].ConversationID != "39a96386-93c3-419d-bb03-1f1eb3a92ed1" {
		t.Errorf("android-sync mismatch: %+v", byName["android-sync"])
	}
	if byName["env-setup"].ConversationID != "f3047e3f-0482-4288-9759-446fd0f5884b" {
		t.Errorf("env-setup mismatch: %+v", byName["env-setup"])
	}
	if byName["already-set"].ConversationID != "existing-id-1234" {
		t.Errorf("already-set should not be overwritten: %+v", byName["already-set"])
	}
	if byName["coordinator"].ConversationID != "" {
		t.Errorf("coordinator should not be bound to a worker session: %+v", byName["coordinator"])
	}
}
