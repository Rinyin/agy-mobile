package agentviz

import (
	"encoding/json"
	"fmt"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestSubagentLifecycle_InvokeSendManage(t *testing.T) {
	act := NewActivity()
	t0 := time.Date(2026, 12, 2, 3, 0, 0, 0, time.UTC)

	// 1. invoke_subagent starts running (camelCase & PascalCase input)
	changed := ApplyToolEvent(act, ToolEvent{
		ToolCallID: "tc_sub_1",
		ToolName:   "default_api:invoke_subagent",
		Title:      "Run invoke_subagent",
		Status:     "in_progress",
		RawInput: json.RawMessage(`{
			"Role": "code-auditor",
			"TypeName": "explorer",
			"Model": "gemini-2.5-pro",
			"Prompt": "Inspect security boundaries in internal/permission"
		}`),
	}, t0)
	if !changed {
		t.Fatal("expected changed=true on invoke_subagent start")
	}
	if len(act.Subagents) != 1 {
		t.Fatalf("expected 1 subagent, got %d", len(act.Subagents))
	}
	if act.Subagents[0].Status != "running" || act.Subagents[0].Role != "code-auditor" || act.Subagents[0].TypeName != "explorer" {
		t.Fatalf("unexpected subagent state: %+v", act.Subagents[0])
	}

	// 2. tool_call_update arrives WITHOUT tool_name, with conversationId in text output
	changed = ApplyToolEvent(act, ToolEvent{
		ToolCallID:  "tc_sub_1",
		Status:      "completed",
		ContentText: "Spawned subagent successfully.\nConversation ID: conv_abc12345\n",
	}, t0.Add(2*time.Second))
	if !changed {
		t.Fatal("expected changed=true on tool_call_update")
	}
	if act.Subagents[0].ID != "conv_abc12345" || act.Subagents[0].Status != "completed" {
		t.Fatalf("expected updated ID and completed status, got %+v", act.Subagents[0])
	}

	// 3. send_message updates LastUpdate matched by conversationId
	changed = ApplyToolEvent(act, ToolEvent{
		ToolCallID: "tc_msg_1",
		ToolName:   "send_message",
		Status:     "completed",
		RawInput: json.RawMessage(`{
			"Recipient": "conv_abc12345",
			"Message": "Please also check symlink edge cases"
		}`),
	}, t0.Add(3*time.Second))
	if !changed {
		t.Fatal("expected changed=true on send_message")
	}
	if act.Subagents[0].LastUpdate != "Please also check symlink edge cases" {
		t.Fatalf("unexpected LastUpdate: %q", act.Subagents[0].LastUpdate)
	}

	// 4. Second subagent starts running, then manage_subagents list updates + kill marks killed
	ApplyToolEvent(act, ToolEvent{
		ToolCallID: "tc_sub_2",
		ToolName:   "invoke_subagent",
		Status:     "running",
		RawInput:   json.RawMessage(`{"name":"test-runner","subagentType":"worker","prompt":"run tests"}`),
		RawOutput:  json.RawMessage(`{"conversationId":"conv_run999","status":"running"}`),
	}, t0.Add(4*time.Second))

	sum := Summary(act)
	if sum.SubagentCount != 2 || sum.RunningSubagentCount != 1 || sum.HasSwarm {
		t.Fatalf("unexpected summary: %+v", sum)
	}

	// manage_subagents list
	changed = ApplyToolEvent(act, ToolEvent{
		ToolCallID: "tc_mgr_1",
		ToolName:   "manage_subagents",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"list"}`),
		RawOutput: json.RawMessage(`{
			"subagents": [
				{"conversation_id":"conv_run999","status":"running","model_display_name":"Claude Sonnet","last_update":"Executing go test"}
			]
		}`),
	}, t0.Add(5*time.Second))
	if !changed || act.Subagents[1].Model != "Claude Sonnet" || act.Subagents[1].LastUpdate != "Executing go test" {
		t.Fatalf("expected list update on conv_run999, got %+v", act.Subagents[1])
	}

	// manage_subagents kill_all marks only running subagents as killed (leaves completed untouched)
	changed = ApplyToolEvent(act, ToolEvent{
		ToolCallID: "tc_mgr_2",
		ToolName:   "manage_subagents",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"kill_all"}`),
	}, t0.Add(6*time.Second))
	if !changed {
		t.Fatal("expected changed=true on kill_all")
	}
	if act.Subagents[0].Status != "completed" || act.Subagents[1].Status != "killed" {
		t.Fatalf("unexpected statuses after kill_all: %+v", act.Subagents)
	}
	if Summary(act).RunningSubagentCount != 0 {
		t.Fatalf("expected 0 running subagents after kill_all")
	}
}

func TestSwarmLifecycle_LiveTrackerBoardCapAndPlan(t *testing.T) {
	tr := NewTracker(nil)
	t0 := time.Date(2026, 12, 2, 3, 10, 0, 0, time.UTC)

	// Ordinary write_file must NOT create phantom swarm or report changed.
	if tr.Apply(ToolEvent{
		ToolCallID: "tc_ignore",
		ToolName:   "write_file",
		Title:      "Run write_file",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"Path":"/www/rinyi/agy-mobile/README.md","Content":"# hi"}`),
	}, t0) {
		t.Fatal("ordinary write_file should not mutate AgentActivity")
	}
	if HasActivity(tr.Activity()) {
		t.Fatal("expected HasActivity=false after ordinary write_file")
	}

	// 1. swarm title
	if !tr.Apply(ToolEvent{
		ToolCallID: "tc_sw_1",
		ToolName:   "swarm",
		Title:      "Run swarm",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"title","title":"AgyMobile v1 Swarm"}`),
	}, t0) {
		t.Fatal("expected changed=true for swarm title")
	}

	// 2. swarm add (tool_call -> tool_call_update pair via Tracker)
	if !tr.Apply(ToolEvent{
		ToolCallID: "tc_sw_2",
		ToolName:   "swarm",
		Title:      "Run swarm",
		Status:     "in_progress",
		RawInput:   json.RawMessage(`{"action":"add","name":"bridge-sec","model":"gemini-3-pro","brief":"Build agentviz package"}`),
	}, t0.Add(time.Second)) {
		t.Fatal("expected changed=true for swarm add start")
	}
	if !tr.Apply(ToolEvent{
		ToolCallID:  "tc_sw_2",
		Status:      "completed",
		ContentText: "Created At: 2026-12-02T03:10:01+08:00\n{\"name\":\"bridge-sec\",\"conversation_id\":\"conv_bsec\",\"seq\":4,\"time\":\"2026-12-02 03:10:01\"}",
	}, t0.Add(2*time.Second)) {
		t.Fatal("expected changed=true for swarm add completion")
	}

	// 3. write_file .../swarm/plan.json (PascalCase keys per real agy acp v1.5.21 probe)
	planJSON := `{
		"goal": {"title": "Ship Agent Panel", "line": "Add subagent & swarm observability"},
		"tasks": {"bridge-sec": "Implement internal/agentviz", "bridge-core": "Wire REST/WS activity"},
		"threads": [
			{"id": "t1", "title": "Backend", "goal": "Extractor + Bridge API", "tasks": ["bridge-sec", "bridge-core"]}
		]
	}`
	rawPlanInput, _ := json.Marshal(map[string]any{
		"Path":      "/home/user/.gemini/antigravity-cli/brain/abc/swarm/plan.json",
		"Content":   planJSON,
		"Overwrite": true,
	})
	if !tr.Apply(ToolEvent{
		ToolCallID: "tc_plan",
		ToolName:   "edit", // ACP kind instead of tool name
		Title:      "write_file swarm/plan.json",
		Status:     "completed",
		RawInput:   rawPlanInput,
	}, t0.Add(3*time.Second)) {
		t.Fatal("expected changed=true for swarm/plan.json write")
	}

	// 4. post_message split across tool_call + tool_call_update
	tr.Apply(ToolEvent{
		ToolCallID: "tc_post",
		ToolName:   "post_message",
		Status:     "running",
		RawInput:   json.RawMessage(`{"text":"@bridge-sec please start"}`),
	}, t0.Add(4*time.Second))
	if !tr.Apply(ToolEvent{
		ToolCallID: "tc_post",
		Status:     "completed",
		RawOutput:  json.RawMessage(`{"status":"posted","seq":5}`),
	}, t0.Add(5*time.Second)) {
		t.Fatal("expected changed=true for post_message completion")
	}

	// 5. swarm status
	if !tr.Apply(ToolEvent{
		ToolCallID: "tc_stat",
		ToolName:   "swarm",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"status"}`),
		RawOutput: json.RawMessage(`{
			"title": "AgyMobile v1 Swarm",
			"head": 12,
			"members": [
				{"name":"coordinator","role":"coordinator","model_display_name":"Claude Opus","state":"working","last_post_seq":5,"last_post_time":"2026-12-02 03:10:05"},
				{"name":"bridge-sec","role":"worker","model_display_name":"Gemini 3 Pro","state":"waiting","last_post_seq":12,"last_post_time":"2026-12-02 03:12:00"}
			]
		}`),
	}, t0.Add(6*time.Second)) {
		t.Fatal("expected changed=true for swarm status")
	}

	// 6. swarm model + kill
	tr.Apply(ToolEvent{
		ToolCallID: "tc_mod",
		ToolName:   "swarm",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"model","name":"bridge-sec","model":"Gemini 3 Flash"}`),
	}, t0.Add(7*time.Second))
	tr.Apply(ToolEvent{
		ToolCallID: "tc_kill",
		ToolName:   "swarm",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"kill","name":"bridge-core"}`),
	}, t0.Add(8*time.Second))

	// 7. read_board with >200 messages (out-of-order + duplicate seq) verifies dedup, ascending sort & 200 cap
	msgs := make([]map[string]any, 0, 215)
	for seq := 215; seq >= 1; seq-- {
		msgs = append(msgs, map[string]any{
			"seq":   seq,
			"agent": "bridge-sec",
			"text":  fmt.Sprintf("msg #%d", seq),
			"time":  "2026-12-02 03:15:00",
			"kind":  "post",
		})
	}
	boardRaw, _ := json.Marshal(map[string]any{
		"messages": msgs,
		"head":     215,
	})
	if !tr.Apply(ToolEvent{
		ToolCallID:  "tc_rb",
		ToolName:    "read_board",
		Status:      "completed",
		ContentText: "Created At: 2026-12-02T03:15:00+08:00\nCompleted At: 2026-12-02T03:15:01+08:00\n" + string(boardRaw),
	}, t0.Add(9*time.Second)) {
		t.Fatal("expected changed=true for read_board")
	}

	act := tr.Activity()
	if act.Swarm == nil {
		t.Fatal("expected non-nil Swarm")
	}
	sw := act.Swarm
	if sw.Title != "AgyMobile v1 Swarm" || sw.GoalTitle != "Ship Agent Panel" || sw.GoalLine != "Add subagent & swarm observability" {
		t.Fatalf("unexpected swarm header: title=%q goalTitle=%q goalLine=%q", sw.Title, sw.GoalTitle, sw.GoalLine)
	}
	if len(sw.Threads) != 1 || sw.Threads[0].ID != "t1" || len(sw.Threads[0].Tasks) != 2 {
		t.Fatalf("unexpected threads: %+v", sw.Threads)
	}
	if sw.BoardHead != 215 {
		t.Fatalf("expected board_head=215, got %d", sw.BoardHead)
	}
	if len(sw.Messages) != MaxBoardMessages {
		t.Fatalf("expected capped %d messages, got %d", MaxBoardMessages, len(sw.Messages))
	}
	if sw.Messages[0].Seq != 16 || sw.Messages[len(sw.Messages)-1].Seq != 215 {
		t.Fatalf("expected seq range 16..215, got %d..%d", sw.Messages[0].Seq, sw.Messages[len(sw.Messages)-1].Seq)
	}

	// Verify member states, tasks, model switch, and killed state
	memberMap := map[string]SwarmMember{}
	for _, m := range sw.Members {
		memberMap[m.Name] = m
	}
	if memberMap["bridge-sec"].Model != "Gemini 3 Flash" ||
		memberMap["bridge-sec"].Task != "Implement internal/agentviz" ||
		memberMap["bridge-sec"].ConversationID != "conv_bsec" ||
		memberMap["bridge-sec"].LastPostSeq != 215 {
		t.Errorf("unexpected bridge-sec member: %+v", memberMap["bridge-sec"])
	}
	if memberMap["bridge-core"].State != "killed" {
		t.Errorf("expected bridge-core killed, got %+v", memberMap["bridge-core"])
	}

	sum := tr.Summary()
	// coordinator (working) + bridge-sec (waiting), bridge-core (killed excluded from SwarmMemberCount)
	if !sum.HasSwarm || sum.SwarmMemberCount != 2 || sum.SwarmWorkingCount != 1 || sum.SwarmBoardHead != 215 {
		t.Fatalf("unexpected summary: %+v", sum)
	}

	// Verify JSON serialization & roundtrip with snake_case tags matching Android contract
	encoded, err := MarshalActivity(act)
	if err != nil {
		t.Fatalf("MarshalActivity failed: %v", err)
	}
	for _, key := range []string{`"subagents":[]`, `"goal_title"`, `"goal_line"`, `"board_head":215`, `"last_post_seq"`, `"conversation_id"`} {
		if !strings.Contains(encoded, key) {
			t.Errorf("expected JSON to contain %s, got: %s", key, encoded[:min(len(encoded), 400)])
		}
	}
	decoded := UnmarshalActivity(encoded)
	if decoded.Swarm == nil || decoded.Swarm.BoardHead != 215 || len(decoded.Swarm.Messages) != 200 {
		t.Fatalf("roundtrip mismatch: %+v", decoded.Swarm)
	}
}

// TestSessionLoadReplay_EmptyRawOutput verifies reconstruction from agy acp v1.5.21
// session/load replay where kind:"other" tools omit rawOutput/content (per probe #101).
func TestSessionLoadReplay_EmptyRawOutput(t *testing.T) {
	act := NewActivity()
	t0 := time.Date(2026, 12, 2, 3, 20, 0, 0, time.UTC)

	events := []ToolEvent{
		{
			ToolCallID: "r1",
			ToolName:   "other",
			Title:      "Run swarm",
			Status:     "completed",
			RawInput:   json.RawMessage(`{"action":"title","title":"Historical CLI Swarm"}`),
		},
		{
			ToolCallID: "r2",
			ToolName:   "other",
			Title:      "Run swarm",
			Status:     "completed",
			RawInput:   json.RawMessage(`{"action":"add","name":"probe","brief":"Audit environment"}`),
		},
		{
			ToolCallID: "r3",
			ToolName:   "other",
			Title:      "Run post_message",
			Status:     "completed",
			RawInput:   json.RawMessage(`{"text":"@probe go ahead"}`),
		},
		{
			ToolCallID: "r4",
			ToolName:   "other",
			Title:      "Run read_board",
			Status:     "completed",
			RawInput:   json.RawMessage(`{"since":10}`),
		},
	}

	for i, ev := range events {
		if !ApplyToolEvent(act, ev, t0.Add(time.Duration(i)*time.Second)) {
			t.Errorf("event %d (%s) expected changed=true", i, ev.Title)
		}
	}

	if act.Swarm == nil {
		t.Fatal("expected Swarm reconstructed from session/load replay")
	}
	if act.Swarm.Title != "Historical CLI Swarm" {
		t.Errorf("unexpected title: %q", act.Swarm.Title)
	}
	if len(act.Swarm.Members) != 1 || act.Swarm.Members[0].Name != "probe" {
		t.Errorf("unexpected members: %+v", act.Swarm.Members)
	}
	if len(act.Swarm.Messages) != 2 {
		t.Fatalf("expected 2 reconstructed messages (brief + post), got %+v", act.Swarm.Messages)
	}
	if act.Swarm.Messages[0].Kind != "brief" || !strings.Contains(act.Swarm.Messages[0].Text, "@probe") {
		t.Errorf("unexpected brief message: %+v", act.Swarm.Messages[0])
	}
	if act.Swarm.Messages[1].Kind != "post" || act.Swarm.Messages[1].Text != "@probe go ahead" {
		t.Errorf("unexpected post message: %+v", act.Swarm.Messages[1])
	}
	if act.Swarm.BoardHead != 10 {
		t.Errorf("expected BoardHead advanced to 10 from read_board.since, got %d", act.Swarm.BoardHead)
	}
}

func TestTracker_ConcurrentRaceSafety(t *testing.T) {
	tr := NewTracker(nil)
	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			tr.Apply(ToolEvent{
				ToolCallID: fmt.Sprintf("tc_%d", idx),
				ToolName:   "post_message",
				Status:     "completed",
				RawInput:   json.RawMessage(fmt.Sprintf(`{"text":"hello %d"}`, idx)),
				RawOutput:  json.RawMessage(fmt.Sprintf(`{"status":"posted","seq":%d}`, idx+1)),
			}, time.Now())
			_ = tr.Activity()
			_ = tr.Summary()
		}(i)
	}
	wg.Wait()

	act := tr.Activity()
	if act.Swarm == nil || len(act.Swarm.Messages) != 16 || act.Swarm.BoardHead != 16 {
		t.Fatalf("unexpected concurrent result: %+v", act.Swarm)
	}
}

func TestSwarmCompletionDoneSignal_PostAndReadBoard(t *testing.T) {
	t0 := time.Date(2026, 12, 2, 4, 30, 0, 0, time.UTC)

	t.Run("post_message [done] marks swarm inactive and transitions working to waiting", func(t *testing.T) {
		act := NewActivity()
		ApplyToolEvent(act, ToolEvent{
			ToolCallID: "s1",
			ToolName:   "swarm",
			Status:     "completed",
			RawInput:   json.RawMessage(`{"action":"status"}`),
			RawOutput: json.RawMessage(`{
				"title": "Release Swarm",
				"head": 5,
				"members": [
					{"name":"coordinator","state":"working","last_post_seq":4},
					{"name":"bridge-sec","state":"working","last_post_seq":5},
					{"name":"old-worker","state":"stopped","last_post_seq":2},
					{"name":"gone-worker","state":"killed","last_post_seq":1}
				]
			}`),
		}, t0)

		if !act.Swarm.Active || Summary(act).SwarmWorkingCount != 2 {
			t.Fatalf("expected active swarm with 2 working, got active=%v sum=%+v", act.Swarm.Active, Summary(act))
		}

		// Official swarm completion marker (no @mention, starts with [done])
		changed := ApplyToolEvent(act, ToolEvent{
			ToolCallID: "p1",
			ToolName:   "post_message",
			Status:     "completed",
			RawInput:   json.RawMessage(`{"text":"[done] Released v0.3.2 cleanly."}`),
			RawOutput:  json.RawMessage(`{"status":"posted","seq":6}`),
		}, t0.Add(time.Second))
		if !changed {
			t.Fatal("expected changed=true on [done] post_message")
		}
		if act.Swarm.Active {
			t.Fatal("expected Swarm.Active == false after [done] completion post")
		}

		states := map[string]string{}
		for _, m := range act.Swarm.Members {
			states[m.Name] = m.State
		}
		if states["coordinator"] != "waiting" || states["bridge-sec"] != "waiting" {
			t.Errorf("expected working members transitioned to waiting, got %+v", states)
		}
		if states["old-worker"] != "stopped" || states["gone-worker"] != "killed" {
			t.Errorf("expected stopped and killed preserved, got %+v", states)
		}
		sum := Summary(act)
		if sum.SwarmWorkingCount != 0 || sum.SwarmMemberCount != 3 {
			t.Errorf("unexpected summary after [done]: %+v", sum)
		}
	})

	t.Run("read_board [done] at head marks inactive, historical [done] before newer work does not", func(t *testing.T) {
		act := NewActivity()
		ApplyToolEvent(act, ToolEvent{
			ToolCallID: "a1",
			ToolName:   "swarm",
			Status:     "completed",
			RawInput:   json.RawMessage(`{"action":"add","name":"probe","brief":"run probe"}`),
		}, t0)

		// Historical [done] at seq 5 followed by new assignment at seq 6 (head=6): must stay active/working.
		ApplyToolEvent(act, ToolEvent{
			ToolCallID: "rb1",
			ToolName:   "read_board",
			Status:     "completed",
			RawOutput: json.RawMessage(`{
				"head": 6,
				"messages": [
					{"seq":5,"agent":"coordinator","text":"[done] Milestone 1 finished","kind":"post"},
					{"seq":6,"agent":"coordinator","text":"@probe Start milestone 2 and post @coordinator [done] when finished","kind":"post"}
				]
			}`),
		}, t0.Add(time.Second))
		if !act.Swarm.Active || Summary(act).SwarmWorkingCount != 1 {
			t.Fatalf("historical [done] should not clear newer active work: active=%v sum=%+v", act.Swarm.Active, Summary(act))
		}

		// Final [done] at latest head=7: must mark swarm inactive and probe waiting.
		ApplyToolEvent(act, ToolEvent{
			ToolCallID: "rb2",
			ToolName:   "read_board",
			Status:     "completed",
			RawOutput: json.RawMessage(`{
				"head": 7,
				"messages": [
					{"seq":7,"agent":"coordinator","text":"[done] All milestones completed","kind":"post"}
				]
			}`),
		}, t0.Add(2*time.Second))
		if act.Swarm.Active || Summary(act).SwarmWorkingCount != 0 {
			t.Fatalf("expected inactive swarm and 0 working after final [done], got active=%v sum=%+v", act.Swarm.Active, Summary(act))
		}
	})
}

func TestReadBoardMemberDone_TransitionsWorkingMember(t *testing.T) {
	act := NewActivity()
	t0 := time.Date(2026, 12, 2, 4, 35, 0, 0, time.UTC)

	ApplyToolEvent(act, ToolEvent{
		ToolCallID: "st1",
		ToolName:   "swarm",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"status"}`),
		RawOutput: json.RawMessage(`{
			"head": 10,
			"members": [
				{"name":"coordinator","state":"working","last_post_seq":8},
				{"name":"bridge-sec","state":"working","last_post_seq":10},
				{"name":"verifier","state":"working","last_post_seq":12},
				{"name":"retired","state":"killed","last_post_seq":3}
			]
		}`),
	}, t0)

	// 1. Coordinator brief/post mentioning "[done]" inside instructions must NOT transition coordinator.
	// 2. Stale verifier [done] at seq=9 (< LastPostSeq=12) must NOT transition verifier.
	// 3. bridge-sec "@coordinator @verifier [done] ..." at seq=10 (>= LastPostSeq=10) MUST transition bridge-sec -> waiting.
	// 4. killed member remains killed even if a [done] post appears.
	ApplyToolEvent(act, ToolEvent{
		ToolCallID: "rb1",
		ToolName:   "read_board",
		Status:     "completed",
		RawOutput: json.RawMessage(`{
			"head": 13,
			"messages": [
				{"seq":9,"agent":"verifier","text":"@coordinator [done] old milestone","kind":"post"},
				{"seq":10,"agent":"bridge-sec","text":"@coordinator @verifier [done] ReconcileIdle ready","kind":"post"},
				{"seq":11,"agent":"coordinator","text":"@verifier Please audit and post @coordinator [done] when green","kind":"brief"},
				{"seq":13,"agent":"retired","text":"@coordinator [done] goodbye","kind":"post"}
			]
		}`),
	}, t0.Add(time.Second))

	states := map[string]string{}
	for _, m := range act.Swarm.Members {
		states[m.Name] = m.State
	}
	if states["bridge-sec"] != "waiting" {
		t.Errorf("expected bridge-sec transitioned to waiting, got %q", states["bridge-sec"])
	}
	if states["coordinator"] != "working" {
		t.Errorf("expected coordinator still working (brief quoting [done]), got %q", states["coordinator"])
	}
	if states["verifier"] != "working" {
		t.Errorf("expected verifier still working (stale seq 9 < 12), got %q", states["verifier"])
	}
	if states["retired"] != "killed" {
		t.Errorf("expected killed member preserved, got %q", states["retired"])
	}
}

func TestReconcileIdle_SessionLoadReplayAndPreservesStates(t *testing.T) {
	tr := NewTracker(nil)
	t0 := time.Date(2026, 12, 2, 4, 40, 0, 0, time.UTC)

	// Simulate session/load replay of an idle historical session:
	// - swarm add sets members working while swarm status has empty rawOutput
	// - stopped and killed members exist
	// - async invoke_subagent left running + failed + killed subagents exist
	tr.Apply(ToolEvent{
		ToolCallID: "r1",
		ToolName:   "other",
		Title:      "Run swarm",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"add","name":"bridge-sec","brief":"build agentviz"}`),
	}, t0)
	tr.Apply(ToolEvent{
		ToolCallID: "r2",
		ToolName:   "other",
		Title:      "Run swarm",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"status"}`),
		RawOutput: json.RawMessage(`{
			"head": 4,
			"members": [
				{"name":"bridge-sec","state":"working"},
				{"name":"paused-one","state":"stopped"},
				{"name":"killed-one","state":"killed"}
			]
		}`),
	}, t0.Add(time.Second))
	tr.Apply(ToolEvent{
		ToolCallID: "sub1",
		ToolName:   "invoke_subagent",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"role":"runner","prompt":"run check"}`),
		RawOutput:  json.RawMessage(`{"conversation_id":"conv_1","status":"running"}`),
	}, t0.Add(2*time.Second))
	tr.Apply(ToolEvent{
		ToolCallID: "sub2",
		ToolName:   "invoke_subagent",
		Status:     "failed",
		RawInput:   json.RawMessage(`{"role":"broken","prompt":"fail"}`),
	}, t0.Add(3*time.Second))
	tr.Apply(ToolEvent{
		ToolCallID: "sub3",
		ToolName:   "invoke_subagent",
		Status:     "running",
		RawInput:   json.RawMessage(`{"role":"cancelled","prompt":"cancel"}`),
		RawOutput:  json.RawMessage(`{"conversation_id":"conv_3","status":"running"}`),
	}, t0.Add(4*time.Second))
	tr.Apply(ToolEvent{
		ToolCallID: "m1",
		ToolName:   "manage_subagents",
		Status:     "completed",
		RawInput:   json.RawMessage(`{"action":"kill","conversation_id":"conv_3"}`),
	}, t0.Add(5*time.Second))

	beforeSum := tr.Summary()
	if beforeSum.SwarmWorkingCount != 1 || beforeSum.RunningSubagentCount != 1 {
		t.Fatalf("expected 1 working member and 1 running subagent before reconcile, got %+v", beforeSum)
	}

	// ReconcileIdle on Tracker
	tReconcile := t0.Add(10 * time.Second)
	if !tr.ReconcileIdle(tReconcile) {
		t.Fatal("expected ReconcileIdle to return true on first call")
	}

	act := tr.Activity()
	if act.Swarm == nil || act.Swarm.Active {
		t.Fatalf("expected Swarm.Active == false after ReconcileIdle, got %+v", act.Swarm)
	}
	if act.UpdatedAt != tReconcile.Format(time.RFC3339) || act.Swarm.UpdatedAt != tReconcile.Format(time.RFC3339) {
		t.Errorf("expected UpdatedAt updated to %s, got act=%q swarm=%q", tReconcile.Format(time.RFC3339), act.UpdatedAt, act.Swarm.UpdatedAt)
	}

	memberStates := map[string]string{}
	for _, m := range act.Swarm.Members {
		memberStates[m.Name] = m.State
	}
	if memberStates["bridge-sec"] != "waiting" || memberStates["paused-one"] != "stopped" || memberStates["killed-one"] != "killed" {
		t.Errorf("unexpected member states after ReconcileIdle: %+v", memberStates)
	}

	subStates := map[string]string{}
	for _, s := range act.Subagents {
		subStates[s.Role] = s.Status
	}
	if subStates["runner"] != "completed" || subStates["broken"] != "failed" || subStates["cancelled"] != "killed" {
		t.Errorf("unexpected subagent states after ReconcileIdle: %+v", subStates)
	}

	afterSum := tr.Summary()
	if afterSum.SwarmWorkingCount != 0 || afterSum.RunningSubagentCount != 0 || !afterSum.HasSwarm || afterSum.SwarmMemberCount != 2 || afterSum.SubagentCount != 3 {
		t.Fatalf("unexpected Summary after ReconcileIdle: %+v", afterSum)
	}

	// Second call must be idempotent (returns false and leaves UpdatedAt unchanged).
	if tr.ReconcileIdle(tReconcile.Add(time.Minute)) {
		t.Fatal("expected second ReconcileIdle call to return false")
	}
	if tr.Activity().UpdatedAt != tReconcile.Format(time.RFC3339) {
		t.Errorf("expected UpdatedAt unchanged on no-op ReconcileIdle")
	}
	if ReconcileIdle(nil, tReconcile) {
		t.Fatal("expected ReconcileIdle(nil) to return false")
	}
}
