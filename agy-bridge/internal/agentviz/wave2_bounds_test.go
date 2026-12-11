package agentviz

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

func TestAgentVizBoundsMembersSubagentsAndBriefs(t *testing.T) {
	tr := NewTracker(nil)
	t0 := time.Date(2026, 12, 11, 12, 0, 0, 0, time.UTC)

	// Exceed MaxSwarmMembers and MaxTrackedBriefs with oversized multi-byte UTF-8 briefs.
	oversizedBrief := strings.Repeat("中文任务说明-", 2000) // > 30 KiB UTF-8
	for i := 0; i < MaxSwarmMembers+40; i++ {
		name := fmt.Sprintf("worker-%03d", i)
		rawIn, _ := json.Marshal(map[string]any{
			"action": "add",
			"name":   name,
			"brief":  oversizedBrief,
		})
		state := "working"
		if i < 50 {
			state = "killed"
		}
		rawOut, _ := json.Marshal(map[string]any{
			"name":  name,
			"state": state,
		})
		tr.Apply(ToolEvent{
			ToolCallID: fmt.Sprintf("tc_add_%d", i),
			ToolName:   "swarm",
			Status:     "completed",
			RawInput:   rawIn,
			RawOutput:  rawOut,
		}, t0.Add(time.Duration(i)*time.Second))
	}

	act := tr.Activity()
	if act.Swarm == nil {
		t.Fatal("expected swarm state to be initialized")
	}
	if len(act.Swarm.Members) != MaxSwarmMembers {
		t.Fatalf("expected members capped at %d, got %d", MaxSwarmMembers, len(act.Swarm.Members))
	}
	// Newest working member must be retained after evicting older killed members.
	last := act.Swarm.Members[len(act.Swarm.Members)-1]
	if last.Name != fmt.Sprintf("worker-%03d", MaxSwarmMembers+39) {
		t.Fatalf("expected newest worker retained at tail, got %q", last.Name)
	}

	tr.mu.Lock()
	briefCount := len(tr.briefs)
	for k, v := range tr.briefs {
		if len(v) > MaxBriefBytes {
			tr.mu.Unlock()
			t.Fatalf("brief for %q exceeded MaxBriefBytes (%d > %d)", k, len(v), MaxBriefBytes)
		}
		if !utf8.ValidString(v) {
			tr.mu.Unlock()
			t.Fatalf("brief for %q was truncated mid-UTF-8 rune", k)
		}
	}
	tr.mu.Unlock()
	if briefCount > MaxTrackedBriefs {
		t.Fatalf("expected tracked briefs <= %d, got %d", MaxTrackedBriefs, briefCount)
	}

	// Exceed MaxSubagents and confirm cap + eviction preference for terminal entries.
	for i := 0; i < MaxSubagents+30; i++ {
		status := "completed"
		if i >= MaxSubagents-5 {
			status = "running"
		}
		rawIn, _ := json.Marshal(map[string]any{
			"role": fmt.Sprintf("sub-%03d", i),
		})
		rawOut, _ := json.Marshal(map[string]any{
			"conversationId": fmt.Sprintf("conv-%03d", i),
			"status":         status,
		})
		tr.Apply(ToolEvent{
			ToolCallID: fmt.Sprintf("tc_sub_%d", i),
			ToolName:   "invoke_subagent",
			Status:     status,
			RawInput:   rawIn,
			RawOutput:  rawOut,
		}, t0.Add(time.Duration(i)*time.Second))
	}

	act = tr.Activity()
	if len(act.Subagents) != MaxSubagents {
		t.Fatalf("expected subagents capped at %d, got %d", MaxSubagents, len(act.Subagents))
	}
	runningCount := 0
	for _, s := range act.Subagents {
		if s.Status == "running" {
			runningCount++
		}
	}
	if runningCount != 35 {
		t.Fatalf("expected all 35 running subagents preserved when evicting completed ones, got %d", runningCount)
	}
}

func TestExtractEmbeddedJSONMapAdversarialInputsBounded(t *testing.T) {
	start := time.Now()
	if got := extractEmbeddedJSONMap(strings.Repeat("{ ", 40000)); got != nil {
		t.Fatalf("expected nil on invalid brace flood, got %+v", got)
	}
	if got := extractEmbeddedJSONMap(strings.Repeat(`{"a":`, 8000)); got != nil {
		t.Fatalf("expected nil on unclosed nested JSON flood, got %+v", got)
	}
	if elapsed := time.Since(start); elapsed > 2*time.Second {
		t.Fatalf("adversarial embedded JSON scan took too long: %v", elapsed)
	}

	valid := extractEmbeddedJSONMap("Created At: 2026-12-11\nNote: {not json}\n{\"seq\": 42, \"status\": \"posted\"}")
	if valid == nil || getInt(valid, "seq") != 42 {
		t.Fatalf("expected valid embedded JSON after non-JSON brace, got %+v", valid)
	}
}
