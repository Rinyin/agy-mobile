package server

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

// TestHelperStage2MockACP runs as a mock stdio NDJSON ACP subprocess for Stage 2 & queue/parked tests.
func TestHelperStage2MockACP(t *testing.T) {
	if os.Getenv("GO_WANT_STAGE2_MOCK_ACP") != "1" {
		return
	}
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64*1024), 4*1024*1024)

	var outMu sync.Mutex
	send := func(v any) {
		b, _ := json.Marshal(v)
		outMu.Lock()
		fmt.Fprintln(os.Stdout, string(b))
		outMu.Unlock()
	}

	var (
		seqCounter atomic.Int64
		stateMu    sync.Mutex
		createdIDs []string
		closedIDs  = make(map[string]bool)
		parkWakeCh = make(map[string]chan struct{})
		slowCancel = make(map[string]chan struct{})
	)

	getWakeCh := func(sid string) chan struct{} {
		stateMu.Lock()
		defer stateMu.Unlock()
		ch, ok := parkWakeCh[sid]
		if !ok {
			ch = make(chan struct{}, 4)
			parkWakeCh[sid] = ch
		}
		return ch
	}

	getCancelCh := func(sid string) chan struct{} {
		stateMu.Lock()
		defer stateMu.Unlock()
		ch, ok := slowCancel[sid]
		if !ok {
			ch = make(chan struct{}, 4)
			slowCancel[sid] = ch
		}
		return ch
	}

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var env struct {
			ID     json.RawMessage `json:"id"`
			Method string          `json:"method"`
			Params json.RawMessage `json:"params"`
		}
		if json.Unmarshal([]byte(line), &env) != nil {
			continue
		}

		switch env.Method {
		case "initialize":
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"protocolVersion": 1,
					"agentInfo":       map[string]any{"name": "Mock Stage2 ACP", "version": "1.5.21-mock"},
					"agentCapabilities": map[string]any{
						"loadSession":        true,
						"promptCapabilities": map[string]any{"image": true, "audio": false, "embeddedContext": true},
					},
				},
			})

		case "session/list":
			stateMu.Lock()
			sessions := make([]map[string]any, 0, len(createdIDs))
			for _, id := range createdIDs {
				if closedIDs[id] {
					continue
				}
				sessions = append(sessions, map[string]any{
					"sessionId": id,
					"cwd":       os.Getenv("MOCK_STAGE2_CWD"),
					"title":     "Mock Session " + id,
					"updatedAt": time.Now().UTC().Format(time.RFC3339),
				})
			}
			stateMu.Unlock()
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result":  map[string]any{"sessions": sessions},
			})

		case "session/new":
			n := seqCounter.Add(1)
			sid := fmt.Sprintf("acp-s2-%d", n)
			stateMu.Lock()
			createdIDs = append(createdIDs, sid)
			stateMu.Unlock()
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId": sid,
					"modes": map[string]any{
						"currentModeId": "default",
						"availableModes": []map[string]any{
							{"id": "default", "name": "Default"},
							{"id": "auto", "name": "Auto"},
							{"id": "plan", "name": "Plan"},
						},
					},
					"configOptions": []map[string]any{
						{"id": "model", "name": "Model", "category": "model", "currentValue": "gemini-4-neon", "options": []map[string]any{{"value": "gemini-4-neon", "name": "Gemini 4 Neon"}}},
						{"id": "thought_level", "name": "Thinking", "category": "thought_level", "currentValue": "high", "options": []map[string]any{{"value": "low", "name": "Low"}, {"value": "high", "name": "High"}}},
					},
				},
			})

		case "session/load", "session/resume":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId": p.SessionID,
					"modes": map[string]any{
						"currentModeId":  "default",
						"availableModes": []map[string]any{{"id": "default", "name": "Default"}, {"id": "auto", "name": "Auto"}},
					},
					"configOptions": []map[string]any{},
				},
			})

		case "session/set_mode", "session/set_config_option":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})

		case "session/cancel":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			select {
			case getCancelCh(p.SessionID) <- struct{}{}:
			default:
			}
			select {
			case getWakeCh(p.SessionID) <- struct{}{}:
			default:
			}

		case "session/close":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			stateMu.Lock()
			closedIDs[p.SessionID] = true
			stateMu.Unlock()
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})

		case "session/prompt":
			var p struct {
				SessionID string            `json:"sessionId"`
				Prompt    []acp.PromptBlock `json:"prompt"`
			}
			_ = json.Unmarshal(env.Params, &p)
			reqID := env.ID
			text := ""
			if len(p.Prompt) > 0 {
				text = p.Prompt[0].Text
			}

			switch {
			case strings.Contains(text, "[hold-until-cancel]"):
				ch := getCancelCh(p.SessionID)
				go func() {
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "working-slowly..."}},
						},
					})
					select {
					case <-ch:
					case <-time.After(10 * time.Second):
					}
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "cancelled"},
					})
				}()

			case strings.Contains(text, "[park-swarm-wait]"):
				wakeCh := getWakeCh(p.SessionID)
				go func() {
					// Emit an in_progress tool + swarm_wait "Waiting for a message".
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call",
								"toolCallId":    "tc-wait-1",
								"name":          "swarm_wait",
								"title":         "Waiting for a message",
								"status":        "in_progress",
								"rawInput":      map[string]any{"since": 12},
							},
						},
					})
					// Wait until either woken by steering or timer expires (then coordinator resumes).
					select {
					case <-wakeCh:
						send(map[string]any{
							"jsonrpc": "2.0",
							"id":      reqID,
							"result":  map[string]any{"stopReason": "end_turn"},
						})
					case <-time.After(450 * time.Millisecond):
						send(map[string]any{
							"jsonrpc": "2.0",
							"method":  "session/update",
							"params": map[string]any{
								"sessionId": p.SessionID,
								"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "coordinator-resumed-after-wait"}},
							},
						})
						time.Sleep(150 * time.Millisecond)
						send(map[string]any{
							"jsonrpc": "2.0",
							"id":      reqID,
							"result":  map[string]any{"stopReason": "end_turn"},
						})
					}
				}()

			case strings.Contains(text, "[steer-parked]"):
				// Wake parked swarm_wait call and reply immediately.
				select {
				case getWakeCh(p.SessionID) <- struct{}{}:
				default:
				}
				go func() {
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "steered-while-parked-ok"}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "end_turn"},
					})
				}()

			case strings.Contains(text, "[slow-main-turn]") && !strings.Contains(text, "<conversation_context>"):
				go func() {
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "main-turn-start-"}},
						},
					})
					time.Sleep(350 * time.Millisecond)
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "main-turn-finished"}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "end_turn"},
					})
				}()

			default:
				// Echo whether context_seed or btw context was included so tests can assert exact prompt routing.
				go func() {
					reply := "echo[" + p.SessionID + "]:"
					if strings.Contains(text, "[Restored prior conversation context") {
						reply += "[HAS_SEED]"
					}
					if strings.Contains(text, "<conversation_context>") {
						reply += "[HAS_BTW_CTX]"
					}
					// Keep short tail snippet for assertion.
					if idx := strings.LastIndex(text, "Current user message:\n"); idx >= 0 {
						reply += strings.TrimSpace(text[idx+len("Current user message:\n"):])
					} else if idx := strings.LastIndex(text, "Side question: "); idx >= 0 {
						reply += "btw:" + strings.TrimSpace(text[idx+len("Side question: "):])
						if strings.Contains(text, "AlphaDecision42") {
							reply += "|saw:AlphaDecision42"
						}
					} else {
						reply += text
					}
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": reply}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result": map[string]any{
							"stopReason": "end_turn",
							"usage": map[string]any{
								"inputTokens":  120,
								"outputTokens": 40,
								"totalTokens":  160,
							},
						},
					})
				}()
			}
		}
	}
	os.Exit(0)
}

func setupStage2TestServer(t *testing.T, factories ...acp.ProcessFactory) (*httptest.Server, *Server, string, string) {
	t.Helper()
	tmp := t.TempDir()
	projDir := filepath.Join(tmp, "proj")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}
	rawTok, tokHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "stage2-test-bridge",
			Listen:      "127.0.0.1:0",
			TokenSHA256: tokHash,
		},
		Storage: config.StorageConfig{
			DataDir:            filepath.Join(tmp, "data"),
			UploadDir:          filepath.Join(tmp, "uploads"),
			MaxUploadMB:        5,
			AttachmentTTLHours: 168,
		},
		Projects: []config.ProjectConfig{
			{ID: "demo", Name: "Demo", Path: projDir},
		},
	}
	st, err := store.Open(filepath.Join(tmp, "data", "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })

	var factory acp.ProcessFactory
	if len(factories) > 0 {
		factory = factories[0]
	} else {
		factory = func(pool string, opts acp.RPCOptions) (*acp.RPCClient, error) {
			cmd := exec.Command(os.Args[0], "-test.run=TestHelperStage2MockACP")
			cmd.Env = append(os.Environ(),
				"GO_WANT_STAGE2_MOCK_ACP=1",
				"MOCK_STAGE2_CWD="+projDir,
			)
			return acp.StartProcessRPC(cmd, opts)
		}
	}
	srv := New(Options{Config: cfg, Store: st, ProcessFactory: factory})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatalf("StartACP failed: %v", err)
	}
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		ts.Close()
		srv.Shutdown()
	})
	return ts, srv, rawTok, projDir
}

func waitForSessionEventContains(t *testing.T, tsURL, sid, token string, afterSeq int64, eventType, substr string, timeout time.Duration) []store.Event {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		r := doReq(t, "GET", fmt.Sprintf("%s/api/v1/sessions/%s/events?after_seq=%d&limit=200", tsURL, sid, afterSeq), token, nil, "")
		var resp struct {
			Events []store.Event `json:"events"`
		}
		_ = json.NewDecoder(r.Body).Decode(&resp)
		_ = r.Body.Close()
		for _, ev := range resp.Events {
			if (eventType == "" || ev.Type == eventType) && (substr == "" || strings.Contains(string(ev.Payload), substr)) {
				return resp.Events
			}
		}
		time.Sleep(25 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for event type=%q substr=%q on session %s", eventType, substr, sid)
	return nil
}

func TestInterjectionCancelDispatchSendNowAndIdleNoQueue(t *testing.T) {
	ts, srv, token, _ := setupStage2TestServer(t)

	// Create session.
	rc := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo","title":"Queue Fix"}`), "application/json")
	var created struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(rc.Body).Decode(&created)
	_ = rc.Body.Close()
	sid := created.SessionID

	// 1. When idle, even mode="queue" MUST start immediately and NEVER enqueue!
	rIdle := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"hello-when-idle","mode":"queue"}`), "application/json")
	var idleResp map[string]any
	_ = json.NewDecoder(rIdle.Body).Decode(&idleResp)
	_ = rIdle.Body.Close()
	if rIdle.StatusCode != http.StatusAccepted || idleResp["queued"] != false {
		t.Fatalf("expected idle prompt to start immediately (queued=false), got %d %+v", rIdle.StatusCode, idleResp)
	}
	evs := waitForSessionEventContains(t, ts.URL, sid, token, 0, "turn.completed", "", 5*time.Second)
	lastSeq := evs[len(evs)-1].Seq

	// 2. Start blocking turn -> enqueue followup -> POST /cancel (default dispatch_queued=true) MUST immediately dispatch the queued prompt and return last_user_message!
	rHold := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[hold-until-cancel] first stuck msg","mode":"auto"}`), "application/json")
	_ = rHold.Body.Close()
	waitForSessionEventContains(t, ts.URL, sid, token, lastSeq, "session.update", "working-slowly...", 5*time.Second)

	rQ := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"dispatched-after-cancel","mode":"queue"}`), "application/json")
	var qResp map[string]any
	_ = json.NewDecoder(rQ.Body).Decode(&qResp)
	_ = rQ.Body.Close()
	if qResp["queued"] != true {
		t.Fatalf("expected queued=true while busy, got %+v", qResp)
	}

	rCan := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/cancel", token, strings.NewReader(`{}`), "application/json")
	var canResp struct {
		Cancelled        bool   `json:"cancelled"`
		LastUserMessage  string `json:"last_user_message"`
		DispatchedQueued bool   `json:"dispatched_queued"`
	}
	_ = json.NewDecoder(rCan.Body).Decode(&canResp)
	_ = rCan.Body.Close()
	if rCan.StatusCode != http.StatusOK || !canResp.Cancelled || !canResp.DispatchedQueued {
		t.Fatalf("expected cancel to auto-dispatch queued prompt, got %d %+v", rCan.StatusCode, canResp)
	}
	if !strings.Contains(canResp.LastUserMessage, "[hold-until-cancel]") {
		t.Fatalf("expected last_user_message in cancel response, got %q", canResp.LastUserMessage)
	}
	evs = waitForSessionEventContains(t, ts.URL, sid, token, lastSeq, "session.update", "dispatched-after-cancel", 5*time.Second)
	evs = waitForSessionEventContains(t, ts.URL, sid, token, evs[len(evs)-1].Seq-1, "turn.completed", "", 5*time.Second)
	lastSeq = evs[len(evs)-1].Seq

	// 3. Cancel with dispatch_queued=false -> queued prompt stays in queue on idle session -> POST /queue/{queue_id}/send MUST start it immediately!
	rHold2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[hold-until-cancel] second","mode":"auto"}`), "application/json")
	_ = rHold2.Body.Close()
	waitForSessionEventContains(t, ts.URL, sid, token, lastSeq, "session.update", "working-slowly...", 5*time.Second)

	rQ2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"send-now-from-idle-queue","mode":"queue"}`), "application/json")
	var q2Resp struct {
		QueueID string `json:"queue_id"`
		Queued  bool   `json:"queued"`
	}
	_ = json.NewDecoder(rQ2.Body).Decode(&q2Resp)
	_ = rQ2.Body.Close()
	if !q2Resp.Queued || q2Resp.QueueID == "" {
		t.Fatalf("expected queued entry, got %+v", q2Resp)
	}

	rCanNoDisp := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/cancel", token, strings.NewReader(`{"dispatch_queued":false}`), "application/json")
	_ = rCanNoDisp.Body.Close()
	waitForSessionEventContains(t, ts.URL, sid, token, lastSeq, "turn.failed", "CANCELLED", 5*time.Second)
	// Ensure active turn has completely exited before testing send-from-idle-queue.
	waitDeadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(waitDeadline) && srv.hasActiveTurn(sid) {
		time.Sleep(15 * time.Millisecond)
	}

	rSendNow := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/queue/"+q2Resp.QueueID+"/send", token, strings.NewReader(`{}`), "application/json")
	var sendNowResp map[string]any
	_ = json.NewDecoder(rSendNow.Body).Decode(&sendNowResp)
	_ = rSendNow.Body.Close()
	if rSendNow.StatusCode != http.StatusAccepted || sendNowResp["accepted"] != true || sendNowResp["queued"] != false {
		t.Fatalf("expected 202 immediate send from idle queue, got %d %+v", rSendNow.StatusCode, sendNowResp)
	}
	evs = waitForSessionEventContains(t, ts.URL, sid, token, lastSeq, "session.update", "send-now-from-idle-queue", 5*time.Second)
	_ = waitForSessionEventContains(t, ts.URL, sid, token, evs[len(evs)-1].Seq-1, "turn.completed", "", 5*time.Second)
}

func TestParkedSwarmWaitStatusWakeupSteerAndStaleSelfHealing(t *testing.T) {
	ts, srv, token, _ := setupStage2TestServer(t)

	rc := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo","title":"Swarm Coordinator"}`), "application/json")
	var created struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(rc.Body).Decode(&created)
	_ = rc.Body.Close()
	sid := created.SessionID

	// 1. Trigger [park-swarm-wait]: emits swarm_wait ("Waiting for a message") -> status MUST flip to idle (parked_waiting_subagents=true) and settle dangling tool spinner!
	rp := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[park-swarm-wait]"}`), "application/json")
	_ = rp.Body.Close()

	evs := waitForSessionEventContains(t, ts.URL, sid, token, 0, "session.update", `"parked_waiting_subagents":true`, 5*time.Second)
	var sawSettledSpinner bool
	for _, ev := range evs {
		if ev.Type == "session.update" && strings.Contains(string(ev.Payload), `"tc-wait-1"`) && strings.Contains(string(ev.Payload), `"completed"`) {
			sawSettledSpinner = true
		}
	}
	if !sawSettledSpinner {
		t.Fatalf("expected dangling swarm_wait tool spinner to be settled to completed, events=%+v", evs)
	}

	// While parked, GET /sessions and GET /info MUST report idle & 0 active tasks!
	rs := doReq(t, "GET", ts.URL+"/api/v1/sessions", token, nil, "")
	var sList struct {
		Sessions []store.Session `json:"sessions"`
	}
	_ = json.NewDecoder(rs.Body).Decode(&sList)
	_ = rs.Body.Close()
	for _, s := range sList.Sessions {
		if s.SessionID == sid && s.Status != store.StatusIdle {
			t.Fatalf("expected parked coordinator status=idle in GET /sessions, got %q", s.Status)
		}
	}

	ri := doReq(t, "GET", ts.URL+"/api/v1/info", token, nil, "")
	var info map[string]any
	_ = json.NewDecoder(ri.Body).Decode(&info)
	_ = ri.Body.Close()
	if info["active_task_count"].(float64) != 0 {
		t.Fatalf("expected active_task_count=0 while coordinator parked in swarm_wait, got %+v", info)
	}

	// Wait for coordinator to naturally wake up -> MUST emit session_status running (parked_waiting_subagents=false) and finish!
	evs = waitForSessionEventContains(t, ts.URL, sid, token, 0, "session.update", `"parked_waiting_subagents":false`, 5*time.Second)
	evs = waitForSessionEventContains(t, ts.URL, sid, token, evs[len(evs)-1].Seq-1, "turn.completed", "", 5*time.Second)
	lastSeq := evs[len(evs)-1].Seq

	// 2. Steering while parked via mode="auto" MUST wake and complete immediately!
	rp2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[park-swarm-wait]"}`), "application/json")
	_ = rp2.Body.Close()
	waitForSessionEventContains(t, ts.URL, sid, token, lastSeq, "session.update", `"parked_waiting_subagents":true`, 5*time.Second)

	rSteer := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[steer-parked]","mode":"auto"}`), "application/json")
	var steerResp map[string]any
	_ = json.NewDecoder(rSteer.Body).Decode(&steerResp)
	_ = rSteer.Body.Close()
	if rSteer.StatusCode != http.StatusAccepted || steerResp["steered"] != true || steerResp["queued"] != false {
		t.Fatalf("expected immediate steering while parked in swarm_wait, got %d %+v", rSteer.StatusCode, steerResp)
	}
	evs = waitForSessionEventContains(t, ts.URL, sid, token, lastSeq, "session.update", "steered-while-parked-ok", 5*time.Second)
	_ = waitForSessionEventContains(t, ts.URL, sid, token, evs[len(evs)-1].Seq-1, "turn.completed", "", 5*time.Second)

	// 3. Stale DB row stuck as "running" with NO active turn -> MUST self-heal to "idle" on GET /sessions & buildSnapshot!
	if err := srv.store.UpdateSessionStatus(context.Background(), sid, store.StatusRunning); err != nil {
		t.Fatal(err)
	}
	snap, err := srv.buildSnapshot(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if snap.ActiveTaskCount != 0 {
		t.Fatalf("expected buildSnapshot to self-heal stale running session (active=0), got %d", snap.ActiveTaskCount)
	}
	gotSess, _ := srv.store.GetSession(context.Background(), sid)
	if gotSess.Status != store.StatusIdle {
		t.Fatalf("expected DB status self-healed to idle, got %q", gotSess.Status)
	}
}

func TestStage2RewindForkBranchesAndBtw(t *testing.T) {
	ts, srv, token, _ := setupStage2TestServer(t)

	// Create root session with auto_approve_all=true to verify fork inheritance too.
	rc := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo","title":"Main Design"}`), "application/json")
	var created struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(rc.Body).Decode(&created)
	_ = rc.Body.Close()
	rootID := created.SessionID

	rCfg := doReq(t, "PATCH", ts.URL+"/api/v1/sessions/"+rootID+"/config", token, strings.NewReader(`{"auto_approve_all":true,"mode":"auto"}`), "application/json")
	_ = rCfg.Body.Close()

	// Run Turn 1 and Turn 2 on rootID.
	rp1 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+rootID+"/prompt", token, strings.NewReader(`{"text":"We chose AlphaDecision42"}`), "application/json")
	_ = rp1.Body.Close()
	evs1 := waitForSessionEventContains(t, ts.URL, rootID, token, 0, "turn.completed", "", 5*time.Second)
	turn1EndSeq := evs1[len(evs1)-1].Seq

	rp2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+rootID+"/prompt", token, strings.NewReader(`{"text":"Wrong direction turn 2"}`), "application/json")
	_ = rp2.Body.Close()
	evs2 := waitForSessionEventContains(t, ts.URL, rootID, token, turn1EndSeq, "turn.completed", "", 5*time.Second)

	var turn2StartSeq int64
	for _, ev := range evs2 {
		if ev.Type == "turn.started" && strings.Contains(string(ev.Payload), "Wrong direction turn 2") {
			turn2StartSeq = ev.Seq
			break
		}
	}
	if turn2StartSeq == 0 {
		t.Fatalf("could not locate turn 2 turn.started seq in %+v", evs2)
	}

	// 1. Rewind WITHOUT edit_text -> truncates >= turn2StartSeq, binds fresh ACP session, returns restored_text, keeps rootID stable.
	rRew := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+rootID+"/rewind", token,
		strings.NewReader(fmt.Sprintf(`{"target_seq":%d}`, turn2StartSeq)), "application/json")
	if rRew.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rRew.Body)
		t.Fatalf("expected 200 on rewind, got %d: %s", rRew.StatusCode, string(body))
	}
	var rewResp struct {
		Session      store.Session `json:"session"`
		RewoundToSeq int64         `json:"rewound_to_seq"`
		RestoredText string        `json:"restored_text"`
		TurnID       string        `json:"turn_id"`
	}
	_ = json.NewDecoder(rRew.Body).Decode(&rewResp)
	_ = rRew.Body.Close()
	if rewResp.RewoundToSeq != turn2StartSeq || rewResp.RestoredText != "Wrong direction turn 2" || rewResp.TurnID != "" {
		t.Fatalf("unexpected rewind response: %+v", rewResp)
	}

	dbRoot, _ := srv.store.GetSession(context.Background(), rootID)
	if dbRoot.ACPSessionID == "" || dbRoot.ACPSessionID == rootID || dbRoot.ContextSeed == "" {
		t.Fatalf("expected fresh backing ACPSessionID and non-empty ContextSeed after rewind, got acp=%q seed_len=%d", dbRoot.ACPSessionID, len(dbRoot.ContextSeed))
	}
	backingAfterRewind1 := dbRoot.ACPSessionID

	// Verify session/list sync does NOT create a duplicate session row for backingAfterRewind1!
	rList := doReq(t, "GET", ts.URL+"/api/v1/sessions?sync=true", token, nil, "")
	var listResp struct {
		Sessions []store.Session `json:"sessions"`
	}
	_ = json.NewDecoder(rList.Body).Decode(&listResp)
	_ = rList.Body.Close()
	for _, s := range listResp.Sessions {
		if s.SessionID == backingAfterRewind1 {
			t.Fatalf("backing ACP session %q leaked into GET /sessions list!", backingAfterRewind1)
		}
	}

	// Next prompt on rootID MUST route to backingAfterRewind1, prepend context_seed ONCE, and remap chunks back to rootID!
	rAfterRew := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+rootID+"/prompt", token, strings.NewReader(`{"text":"Corrected turn 2"}`), "application/json")
	_ = rAfterRew.Body.Close()
	evsAfter1 := waitForSessionEventContains(t, ts.URL, rootID, token, turn2StartSeq, "session.update", "[HAS_SEED]Corrected turn 2", 5*time.Second)
	var sawBackingEcho bool
	for _, ev := range evsAfter1 {
		if strings.Contains(string(ev.Payload), "echo["+backingAfterRewind1+"]:[HAS_SEED]Corrected turn 2") {
			sawBackingEcho = true
		}
	}
	if !sawBackingEcho {
		t.Fatalf("expected prompt routed to fresh backing ACP session %s with context_seed, got %+v", backingAfterRewind1, evsAfter1)
	}
	evsAfter1 = waitForSessionEventContains(t, ts.URL, rootID, token, evsAfter1[len(evsAfter1)-1].Seq-1, "turn.completed", "", 5*time.Second)
	seqAfterCorrected := evsAfter1[len(evsAfter1)-1].Seq

	// Second prompt after rewind MUST NOT re-send context_seed!
	rAfterRew2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+rootID+"/prompt", token, strings.NewReader(`{"text":"Turn 3 no seed"}`), "application/json")
	_ = rAfterRew2.Body.Close()
	evsAfter2 := waitForSessionEventContains(t, ts.URL, rootID, token, seqAfterCorrected, "session.update", "Turn 3 no seed", 5*time.Second)
	for _, ev := range evsAfter2 {
		if strings.Contains(string(ev.Payload), "[HAS_SEED]") {
			t.Fatalf("context_seed should have been cleared after first turn, got %s", string(ev.Payload))
		}
	}
	_ = waitForSessionEventContains(t, ts.URL, rootID, token, evsAfter2[len(evsAfter2)-1].Seq-1, "turn.completed", "", 5*time.Second)

	// 2. Rewind WITH edit_text -> immediately starts a new turn and returns turn_id!
	var turn3StartSeq int64
	for _, ev := range evsAfter2 {
		if ev.Type == "turn.started" && strings.Contains(string(ev.Payload), "Turn 3 no seed") {
			turn3StartSeq = ev.Seq
			break
		}
	}
	rRewEdit := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+rootID+"/rewind", token,
		strings.NewReader(fmt.Sprintf(`{"target_seq":%d,"edit_text":"Edited turn 3"}`, turn3StartSeq)), "application/json")
	var rewEditResp struct {
		TurnID       string `json:"turn_id"`
		RestoredText string `json:"restored_text"`
	}
	_ = json.NewDecoder(rRewEdit.Body).Decode(&rewEditResp)
	_ = rRewEdit.Body.Close()
	if rRewEdit.StatusCode != http.StatusOK || rewEditResp.TurnID == "" || rewEditResp.RestoredText != "Turn 3 no seed" {
		t.Fatalf("unexpected rewind+edit response: %d %+v", rRewEdit.StatusCode, rewEditResp)
	}
	evsEdited := waitForSessionEventContains(t, ts.URL, rootID, token, turn3StartSeq, "session.update", "[HAS_SEED]Edited turn 3", 5*time.Second)
	_ = waitForSessionEventContains(t, ts.URL, rootID, token, evsEdited[len(evsEdited)-1].Seq-1, "turn.completed", "", 5*time.Second)

	// 3. Fork from turn1EndSeq with initial_prompt + create grandchild branch + list full branch tree!
	rFork1 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+rootID+"/fork", token,
		strings.NewReader(fmt.Sprintf(`{"up_to_seq":%d,"branch_label":"Option B","initial_prompt":"Explore Option B"}`, turn1EndSeq)), "application/json")
	if rFork1.StatusCode != http.StatusCreated {
		body, _ := io.ReadAll(rFork1.Body)
		t.Fatalf("expected 201 on fork, got %d: %s", rFork1.StatusCode, string(body))
	}
	var fork1Resp struct {
		Session       store.Session `json:"session"`
		BranchFromSeq int64         `json:"branch_from_seq"`
		TurnID        string        `json:"turn_id"`
	}
	_ = json.NewDecoder(rFork1.Body).Decode(&fork1Resp)
	_ = rFork1.Body.Close()
	fork1ID := fork1Resp.Session.SessionID
	if fork1ID == "" || fork1Resp.Session.ParentSessionID != rootID || fork1Resp.BranchFromSeq != turn1EndSeq || fork1Resp.Session.BranchLabel != "Option B" || !fork1Resp.Session.AutoApproveAll || fork1Resp.TurnID == "" {
		t.Fatalf("unexpected fork1 response: %+v", fork1Resp)
	}
	// Verify fork1 received copied prefix + ran initial_prompt with context_seed!
	fork1Evs := waitForSessionEventContains(t, ts.URL, fork1ID, token, 0, "session.update", "[HAS_SEED]Explore Option B", 5*time.Second)
	var sawCopiedTurn1 bool
	for _, ev := range fork1Evs {
		if strings.Contains(string(ev.Payload), "AlphaDecision42") {
			sawCopiedTurn1 = true
		}
	}
	if !sawCopiedTurn1 {
		t.Fatalf("expected copied prefix Turn 1 in fork1 events, got %+v", fork1Evs)
	}
	_ = waitForSessionEventContains(t, ts.URL, fork1ID, token, fork1Evs[len(fork1Evs)-1].Seq-1, "turn.completed", "", 5*time.Second)

	// Fork grandchild from fork1.
	rFork2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+fork1ID+"/fork", token, strings.NewReader(`{"branch_label":"Option B2"}`), "application/json")
	var fork2Resp struct {
		Session store.Session `json:"session"`
	}
	_ = json.NewDecoder(rFork2.Body).Decode(&fork2Resp)
	_ = rFork2.Body.Close()
	if rFork2.StatusCode != http.StatusCreated || fork2Resp.Session.ParentSessionID != fork1ID {
		t.Fatalf("unexpected grandchild fork response: %d %+v", rFork2.StatusCode, fork2Resp)
	}
	fork2ID := fork2Resp.Session.SessionID

	// GET /branches from grandchild MUST return root_session_id=rootID and all 3 sessions sorted by created_at!
	rBr := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+fork2ID+"/branches", token, nil, "")
	var brResp struct {
		RootSessionID    string          `json:"root_session_id"`
		CurrentSessionID string          `json:"current_session_id"`
		Branches         []store.Session `json:"branches"`
	}
	_ = json.NewDecoder(rBr.Body).Decode(&brResp)
	_ = rBr.Body.Close()
	if rBr.StatusCode != http.StatusOK || brResp.RootSessionID != rootID || brResp.CurrentSessionID != fork2ID || len(brResp.Branches) != 3 {
		t.Fatalf("unexpected GET /branches response: %d %+v", rBr.StatusCode, brResp)
	}

	// 4. POST /btw while rootID has an ACTIVE slow turn -> answers with context, does NOT interrupt main turn, writes ZERO events to rootID!
	preBtwEvs, _ := srv.store.ListSessionEventsAll(context.Background(), rootID)
	lastPreBtwSeq := preBtwEvs[len(preBtwEvs)-1].Seq

	rSlow := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+rootID+"/prompt", token, strings.NewReader(`{"text":"[slow-main-turn]"}`), "application/json")
	_ = rSlow.Body.Close()
	waitForSessionEventContains(t, ts.URL, rootID, token, lastPreBtwSeq, "session.update", "main-turn-start-", 5*time.Second)

	rBtw := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+rootID+"/btw", token, strings.NewReader(`{"question":"What was our decision?"}`), "application/json")
	if rBtw.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rBtw.Body)
		t.Fatalf("expected 200 on POST /btw, got %d: %s", rBtw.StatusCode, string(body))
	}
	var btwResp struct {
		Question   string           `json:"question"`
		Answer     string           `json:"answer"`
		DurationMs int64            `json:"duration_ms"`
		Usage      *acp.PromptUsage `json:"usage"`
	}
	_ = json.NewDecoder(rBtw.Body).Decode(&btwResp)
	_ = rBtw.Body.Close()
	if btwResp.Question != "What was our decision?" || !strings.Contains(btwResp.Answer, "[HAS_BTW_CTX]") || !strings.Contains(btwResp.Answer, "saw:AlphaDecision42") || btwResp.Usage == nil || btwResp.Usage.TotalTokens != 160 {
		t.Fatalf("unexpected /btw response: %+v", btwResp)
	}

	// Main turn MUST still finish cleanly, and ZERO /btw events may appear in rootID's event history!
	postMainEvs := waitForSessionEventContains(t, ts.URL, rootID, token, lastPreBtwSeq, "session.update", "main-turn-finished", 5*time.Second)
	postMainEvs = waitForSessionEventContains(t, ts.URL, rootID, token, postMainEvs[len(postMainEvs)-1].Seq-1, "turn.completed", "", 5*time.Second)
	for _, ev := range postMainEvs {
		if strings.Contains(string(ev.Payload), "What was our decision?") || strings.Contains(string(ev.Payload), "[HAS_BTW_CTX]") {
			t.Fatalf("/btw leaked into main session SQLite events: %s", string(ev.Payload))
		}
	}
}
