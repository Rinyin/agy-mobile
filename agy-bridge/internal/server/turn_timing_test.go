package server

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"agy-bridge/internal/store"
)

type timingTurnResult struct {
	TurnID         string               `json:"turn_id"`
	TurnMetrics    store.TurnMetrics    `json:"turn_metrics"`
	SessionMetrics store.SessionMetrics `json:"session_metrics"`
}

func completedTimingTurn(t *testing.T, events []store.Event) timingTurnResult {
	t.Helper()
	var result timingTurnResult
	count := 0
	for _, event := range events {
		if event.Type == "turn.completed" {
			count++
			if err := json.Unmarshal(event.Payload, &result); err != nil {
				t.Fatal(err)
			}
		}
	}
	if count != 1 {
		t.Fatalf("got %d completed turns, want 1", count)
	}
	return result
}

func timingEventAt(t *testing.T, events []store.Event, eventType, text string) time.Time {
	t.Helper()
	for _, event := range events {
		if event.Type == eventType && strings.Contains(string(event.Payload), text) {
			at, err := time.Parse(time.RFC3339Nano, event.Ts)
			if err != nil {
				t.Fatal(err)
			}
			return at
		}
	}
	t.Fatalf("missing %s event containing %q", eventType, text)
	return time.Time{}
}

func TestGenerationTPSExcludesParkedSwarmWait(t *testing.T) {
	ts, srv, token, _, _ := setupV042TestServer(t, "")
	created := doReq(t, http.MethodPost, ts.URL+"/api/v1/sessions", token,
		strings.NewReader(`{"project_id":"demo"}`), "application/json")
	defer created.Body.Close()
	if created.StatusCode != http.StatusCreated {
		t.Fatalf("create session: HTTP %d", created.StatusCode)
	}
	var session store.Session
	if err := json.NewDecoder(created.Body).Decode(&session); err != nil {
		t.Fatal(err)
	}
	prompt := doReq(t, http.MethodPost, ts.URL+"/api/v1/sessions/"+session.SessionID+"/prompt", token,
		strings.NewReader(`{"text":"[timing-park]"}`), "application/json")
	_ = prompt.Body.Close()
	if prompt.StatusCode != http.StatusAccepted {
		t.Fatalf("send prompt: HTTP %d", prompt.StatusCode)
	}
	events := waitForSessionEventContains(t, ts.URL, session.SessionID, token, 0,
		"session.update", `"parked_waiting_subagents":true`, 5*time.Second)
	srv.turnsMu.Lock()
	st := srv.activeTurns[session.SessionID]
	if st == nil {
		srv.turnsMu.Unlock()
		t.Fatal("missing parked turn")
	}
	parked, openTools := st.parkedWaitingSubagents, len(st.openToolCalls)
	probe := st.timing
	at := time.Now()
	probe.ObserveChunk(at)
	probe.ObserveChunk(at.Add(180 * time.Millisecond))
	generationWhileParked := probe.GenerationMillis()
	srv.turnsMu.Unlock()
	if !parked || openTools != 0 || generationWhileParked != 0 {
		t.Fatalf("parked wait lost after dangling tool cleanup: parked=%v open=%d generation=%d", parked, openTools, generationWhileParked)
	}
	settled := map[string]bool{}
	for _, event := range events {
		var payload struct {
			Kind       string `json:"kind"`
			ToolCallID string `json:"tool_call_id"`
			Status     string `json:"status"`
		}
		if err := json.Unmarshal(event.Payload, &payload); err != nil {
			t.Fatal(err)
		}
		if payload.Kind == "tool_call_update" && payload.Status == "completed" {
			settled[payload.ToolCallID] = true
		}
	}
	if !settled["park-dangling"] || !settled["park-swarm"] {
		t.Fatalf("dangling tools were not settled: %v", settled)
	}
	events = waitForSessionEventContains(t, ts.URL, session.SessionID, token, 0, "turn.completed", "", 5*time.Second)
	turn := completedTimingTurn(t, events).TurnMetrics
	first := timingEventAt(t, events, "session.update", "after-park-first")
	last := timingEventAt(t, events, "session.update", "after-park-last")
	parkedAt := timingEventAt(t, events, "session.update", `"parked_waiting_subagents":true`)
	resumedAt := timingEventAt(t, events, "session.update", `"parked_waiting_subagents":false`)
	burstMs := last.Sub(first).Milliseconds()
	if turn.GenerationMs < 150 || turn.GenerationTPS <= turn.TPS || turn.GenerationMs < burstMs-25 || turn.GenerationMs > burstMs+25 {
		t.Fatalf("generation should measure the resumed burst (%d ms): %+v", burstMs, turn)
	}
	parkedMs := resumedAt.Sub(parkedAt).Milliseconds()
	excludedMs := turn.DurationMs - turn.TTFTMs - turn.GenerationMs
	if parkedMs < 225 || excludedMs < parkedMs-25 || resumedAt.After(first) {
		t.Fatalf("parked interval %d ms not fully excluded (%d ms): %+v", parkedMs, excludedMs, turn)
	}
}

func TestMidRunSteerResetsTurnTiming(t *testing.T) {
	for _, path := range []string{"prompt", "queued-send"} {
		t.Run(path, func(t *testing.T) {
			ts, srv, token, _, _ := setupV042TestServer(t, "")
			created := doReq(t, http.MethodPost, ts.URL+"/api/v1/sessions", token,
				strings.NewReader(`{"project_id":"demo"}`), "application/json")
			defer created.Body.Close()
			if created.StatusCode != http.StatusCreated {
				t.Fatalf("create session: HTTP %d", created.StatusCode)
			}
			var session store.Session
			if err := json.NewDecoder(created.Body).Decode(&session); err != nil {
				t.Fatal(err)
			}
			baseURL := ts.URL + "/api/v1/sessions/" + session.SessionID
			type promptResult struct {
				TurnID  string `json:"turn_id"`
				QueueID string `json:"queue_id"`
				Queued  bool   `json:"queued"`
				Steered bool   `json:"steered"`
			}
			sendPrompt := func(body string) promptResult {
				t.Helper()
				response := doReq(t, http.MethodPost, baseURL+"/prompt", token, strings.NewReader(body), "application/json")
				defer response.Body.Close()
				if response.StatusCode != http.StatusAccepted {
					t.Fatalf("send prompt: HTTP %d", response.StatusCode)
				}
				var result promptResult
				if err := json.NewDecoder(response.Body).Decode(&result); err != nil {
					t.Fatal(err)
				}
				return result
			}
			sendPrompt(`{"text":"[timing-steer-first]"}`)
			waitForSessionEventContains(t, ts.URL, session.SessionID, token, 0, "session.update", "superseded-last", 5*time.Second)
			srv.turnsMu.Lock()
			st := srv.activeTurns[session.SessionID]
			oldStartedAt, oldGenerationMs := st.startedAt, st.timing.GenerationMillis()
			srv.turnsMu.Unlock()
			if oldGenerationMs < 150 {
				t.Fatalf("first generation did not accumulate a decode burst: %d ms", oldGenerationMs)
			}
			var steered promptResult
			var beforeSteer time.Time
			if path == "queued-send" {
				queued := sendPrompt(`{"text":"[timing-steer-next]","mode":"queue"}`)
				if !queued.Queued || queued.QueueID == "" {
					t.Fatalf("expected queued prompt: %+v", queued)
				}
				beforeSteer = time.Now()
				response := doReq(t, http.MethodPost, baseURL+"/queue/"+queued.QueueID+"/send", token, strings.NewReader(`{}`), "application/json")
				defer response.Body.Close()
				if response.StatusCode != http.StatusAccepted {
					t.Fatalf("send queued prompt: HTTP %d", response.StatusCode)
				}
				if err := json.NewDecoder(response.Body).Decode(&steered); err != nil {
					t.Fatal(err)
				}
			} else {
				beforeSteer = time.Now()
				steered = sendPrompt(`{"text":"[timing-steer-next]","mode":"steer"}`)
			}
			if !steered.Steered || steered.Queued {
				t.Fatalf("expected immediate steering: %+v", steered)
			}
			srv.turnsMu.Lock()
			startedAt, gen := st.startedAt, st.gen
			srv.turnsMu.Unlock()
			if gen != 2 || !startedAt.After(oldStartedAt) || startedAt.Before(beforeSteer) {
				t.Fatalf("steered start time not reset: generation=%d old=%s new=%s", gen, oldStartedAt, startedAt)
			}
			events := waitForSessionEventContains(t, ts.URL, session.SessionID, token, 0, "turn.completed", "", 5*time.Second)
			result := completedTimingTurn(t, events)
			turn := result.TurnMetrics
			if result.TurnID != steered.TurnID || turn.OutputTokens != 320 || result.SessionMetrics.TurnCount != 1 || result.SessionMetrics.TotalOutputTokens != 320 {
				t.Fatalf("superseded generation usage must be discarded: %+v", result)
			}
			first := timingEventAt(t, events, "session.update", "steered-first")
			last := timingEventAt(t, events, "session.update", "steered-last")
			completedAt := timingEventAt(t, events, "turn.completed", "")
			burstMs := last.Sub(first).Milliseconds()
			ttftMs := first.Sub(startedAt).Milliseconds()
			durationMs := completedAt.Sub(startedAt).Milliseconds()
			if turn.GenerationMs < 150 || turn.GenerationTPS <= 0 || turn.GenerationMs < burstMs-25 || turn.GenerationMs > burstMs+25 {
				t.Fatalf("generation should measure only gen 2's burst (%d ms): %+v", burstMs, turn)
			}
			if turn.TTFTMs < ttftMs-25 || turn.TTFTMs > ttftMs+25 || turn.DurationMs < durationMs-75 || turn.DurationMs > durationMs+25 {
				t.Fatalf("timing should start with gen 2 (TTFT=%d duration=%d ms): %+v", ttftMs, durationMs, turn)
			}
		})
	}
}
