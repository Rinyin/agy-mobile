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
	"testing"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/agentviz"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

// TestHelperV042MockACP acts as a mock ACP subprocess testing Swarm correlation/activation,
// TPS/TTFT/cache turn_metrics & session_metrics, and auto_approve_all + mode re-application.
func TestHelperV042MockACP(t *testing.T) {
	if os.Getenv("GO_WANT_V042_MOCK_ACP") != "1" {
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

	permResultCh := make(chan json.RawMessage, 8)
	steerTimingCh := make(chan struct{}, 1)
	parentID := os.Getenv("MOCK_SWARM_PARENT_ID")

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var env struct {
			ID     json.RawMessage `json:"id"`
			Method string          `json:"method"`
			Params json.RawMessage `json:"params"`
			Result json.RawMessage `json:"result"`
		}
		if json.Unmarshal([]byte(line), &env) != nil {
			continue
		}
		if env.Method == "" && len(env.ID) > 0 {
			permResultCh <- env.Result
			continue
		}

		switch env.Method {
		case "initialize":
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"protocolVersion": 1,
					"agentInfo":       map[string]any{"name": "Mock ACP v042", "version": "1.5.21-mock"},
					"agentCapabilities": map[string]any{
						"loadSession":        true,
						"promptCapabilities": map[string]any{"image": true, "audio": false, "embeddedContext": true},
					},
				},
			})

		case "session/list":
			sessions := []map[string]any{}
			if parentID != "" {
				sessions = append(sessions, map[string]any{
					"sessionId": "91fcabcf-eeb2-4199-a07c-0dfe991b92f6",
					"cwd":       `/C:/Users/test/.gemini/antigravity/worktrees/` + parentID + `/swarm-bridge-core-d8adff4f`,
					"title":     "Bridge Core Worker",
					"updatedAt": "2026-12-02T00:10:00Z",
				})
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result":  map[string]any{"sessions": sessions},
			})

		case "session/new":
			sid := "sess-v042-" + fmt.Sprintf("%d", time.Now().UnixNano())
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId": sid,
					"modes": map[string]any{
						"currentModeId": "default",
						"availableModes": []map[string]any{
							{"id": "default", "name": "Default"},
							{"id": "accept-edits", "name": "Accept edits"},
							{"id": "auto", "name": "Auto"},
							{"id": "plan", "name": "Plan"},
						},
					},
					"configOptions": []map[string]any{
						{"id": "model", "name": "Model", "category": "model", "currentValue": "gemini-4-neon", "options": []map[string]any{{"value": "gemini-4-neon", "name": "Gemini 4 Neon"}}},
					},
				},
			})

		case "session/load", "session/resume":
			var p struct {
				SessionID string `json:"sessionId"`
				Cwd       string `json:"cwd"`
			}
			_ = json.Unmarshal(env.Params, &p)
			// Verify caller never passes a non-existent worktree cwd when activating a worker.
			if strings.Contains(strings.ToLower(p.Cwd), "deleted-worktree") {
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      env.ID,
					"error":   map[string]any{"code": -32602, "message": "cwd does not exist: " + p.Cwd},
				})
				continue
			}
			if env.Method == "session/load" {
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "agent_message_chunk",
							"content":       map[string]any{"type": "text", "text": "replayed-worker-history:" + p.SessionID},
						},
					},
				})
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId": p.SessionID,
					"modes": map[string]any{
						"currentModeId": "default",
						"availableModes": []map[string]any{
							{"id": "default", "name": "Default"},
							{"id": "accept-edits", "name": "Accept edits"},
							{"id": "auto", "name": "Auto"},
							{"id": "plan", "name": "Plan"},
						},
					},
					"configOptions": []map[string]any{},
				},
			})

		case "session/set_mode":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})

		case "session/set_config_option":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{"configOptions": []map[string]any{}}})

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
			case strings.Contains(text, "[metrics-turn]"):
				go func() {
					time.Sleep(35 * time.Millisecond)
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_thought_chunk", "content": map[string]any{"type": "text", "text": "thinking..."}},
						},
					})
					if strings.Contains(text, "with tool wait") {
						send(map[string]any{
							"jsonrpc": "2.0", "method": "session/update",
							"params": map[string]any{
								"sessionId": p.SessionID,
								"update": map[string]any{
									"sessionUpdate": "tool_call", "toolCallId": "metrics-read",
									"title": "Read documentation", "kind": "read", "status": "in_progress",
								},
							},
						})
						time.Sleep(300 * time.Millisecond)
						send(map[string]any{
							"jsonrpc": "2.0", "method": "session/update",
							"params": map[string]any{
								"sessionId": p.SessionID,
								"update": map[string]any{
									"sessionUpdate": "tool_call_update", "toolCallId": "metrics-read", "status": "completed",
								},
							},
						})
					}
					time.Sleep(45 * time.Millisecond)
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "metrics answer"}},
						},
					})
					time.Sleep(180 * time.Millisecond)
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": " complete"}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result": map[string]any{
							"stopReason": "end_turn",
							"usage": map[string]any{
								"inputTokens":       11250,
								"outputTokens":      320,
								"cachedReadTokens":  9200,
								"cachedWriteTokens": 1100,
								"thoughtTokens":     90,
								"totalTokens":       11570,
							},
						},
					})
				}()

			case strings.Contains(text, "[timing-park]") || strings.Contains(text, "[timing-steer-"):
				go func() {
					update := func(payload map[string]any) {
						send(map[string]any{
							"jsonrpc": "2.0", "method": "session/update",
							"params": map[string]any{"sessionId": p.SessionID, "update": payload},
						})
					}
					chunk := func(text string) {
						update(map[string]any{
							"sessionUpdate": "agent_message_chunk",
							"content":       map[string]any{"type": "text", "text": text},
						})
					}
					outputTokens := 320
					switch {
					case strings.Contains(text, "[timing-park]"):
						time.Sleep(35 * time.Millisecond)
						chunk("before-park")
						update(map[string]any{
							"sessionUpdate": "tool_call", "toolCallId": "park-dangling",
							"title": "Read documentation", "kind": "read", "status": "in_progress",
						})
						update(map[string]any{
							"sessionUpdate": "tool_call", "toolCallId": "park-swarm",
							"name": "swarm_wait", "title": "Waiting for a message", "status": "in_progress",
						})
						time.Sleep(250 * time.Millisecond)
						chunk("after-park-first")
						time.Sleep(180 * time.Millisecond)
						chunk("after-park-last")
					case strings.Contains(text, "[timing-steer-first]"):
						time.Sleep(35 * time.Millisecond)
						chunk("superseded-first")
						time.Sleep(180 * time.Millisecond)
						chunk("superseded-last")
						<-steerTimingCh
						outputTokens = 999
					case strings.Contains(text, "[timing-steer-next]"):
						steerTimingCh <- struct{}{}
						time.Sleep(70 * time.Millisecond)
						chunk("steered-first")
						time.Sleep(180 * time.Millisecond)
						chunk("steered-last")
					}
					send(map[string]any{
						"jsonrpc": "2.0", "id": reqID,
						"result": map[string]any{
							"stopReason": "end_turn",
							"usage":      map[string]any{"inputTokens": 100, "outputTokens": outputTokens, "totalTokens": 100 + outputTokens},
						},
					})
				}()

			case strings.Contains(text, "[needs-perm]"):
				go func() {
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      88,
						"method":  "session/request_permission",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"toolCall": map[string]any{
								"title":    "Run dangerous shell command",
								"toolName": "run_command",
								"rawInput": map[string]any{"command": "rm -rf dist/"},
							},
							"options": []map[string]any{
								{"optionId": "allow_once", "name": "Allow once", "kind": "allow_once"},
								{"optionId": "allow_always", "name": "Allow always", "kind": "allow_always"},
								{"optionId": "reject_once", "name": "Reject", "kind": "reject_once"},
							},
						},
					})
					resRaw := <-permResultCh
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "perm_ok:" + string(resRaw)}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "end_turn"},
					})
				}()
			}

		case "session/close":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})
		}
	}
	os.Exit(0)
}

func setupV042TestServer(t *testing.T, parentID string) (*httptest.Server, *Server, string, string, string) {
	t.Helper()
	tmp := t.TempDir()
	projDir := filepath.Join(tmp, "repo")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}
	cfgPath := filepath.Join(tmp, "config.yaml")
	rawTok, tokHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "v042-bridge",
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
	if err := config.Save(cfgPath, cfg); err != nil {
		t.Fatal(err)
	}
	st, err := store.Open(filepath.Join(tmp, "data", "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })

	srv := New(Options{
		Config:     cfg,
		ConfigPath: cfgPath,
		Store:      st,
		ProcessFactory: func(pool string, opts acp.RPCOptions) (*acp.RPCClient, error) {
			cmd := exec.Command(os.Args[0], "-test.run=TestHelperV042MockACP")
			cmd.Env = append(os.Environ(),
				"GO_WANT_V042_MOCK_ACP=1",
				"MOCK_SWARM_PARENT_ID="+parentID,
			)
			return acp.StartProcessRPC(cmd, opts)
		},
	})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatalf("StartACP failed: %v", err)
	}
	t.Cleanup(func() { srv.Shutdown() })

	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(ts.Close)
	return ts, srv, rawTok, projDir, cfgPath
}

func TestSwarmBackfillAndKilledWorkerActivation(t *testing.T) {
	const parentID = "ef7183ae-bacb-4cff-98eb-87160617b83f"
	ts, srv, token, projDir, _ := setupV042TestServer(t, parentID)
	ctx := context.Background()

	// Seed a historical cached parent session in SQLite whose Swarm members had empty conversation_ids.
	cachedAct, err := agentviz.MarshalActivity(&agentviz.AgentActivity{
		Subagents: []agentviz.SubagentInfo{},
		Swarm: &agentviz.SwarmState{
			Active: false,
			Title:  "Cached Historical Swarm",
			Members: []agentviz.SwarmMember{
				{Name: "verifier", Role: "worker", State: "killed", Task: "Audit desktop UI screenshots"},
				{Name: "bridge-core", Role: "worker", State: "killed", Task: "Implement bridge core"},
			},
			Threads:  []agentviz.SwarmThread{},
			Messages: []agentviz.SwarmBoardMessage{},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := srv.store.UpsertSession(ctx, store.Session{
		SessionID:         parentID,
		ProjectID:         "demo",
		Cwd:               projDir,
		Pool:              store.PoolStandard,
		Title:             "Cached Historical Swarm",
		Status:            store.StatusIdle,
		AgentActivityJSON: cachedAct,
	}); err != nil {
		t.Fatal(err)
	}
	// Seed a historical persisted read_file event referencing verifier's brain artifact.
	if _, err := srv.store.AppendEvent(ctx, parentID, "session.update", map[string]any{
		"kind":          "tool_call",
		"tool_call_id":  "tc-read-ver",
		"tool_name":     "read_file",
		"title":         "File /C:/Users/test/.gemini/antigravity/brain/a9be2ca0-55cb-4f49-b3c2-11950e2d12c0/verifier-light-1360x860.png",
		"status":        "completed",
		"input_summary": `{"Path":"C:\\Users\\test\\.gemini\\antigravity\\brain\\a9be2ca0-55cb-4f49-b3c2-11950e2d12c0\\verifier-light-1360x860.png"}`,
	}); err != nil {
		t.Fatal(err)
	}

	// GET /activity must backfill BOTH verifier (from persisted tool events) AND bridge-core (from official session/list worktree).
	ra := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+parentID+"/activity", token, nil, "")
	if ra.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(ra.Body)
		t.Fatalf("expected 200 GET /activity, got %d: %s", ra.StatusCode, string(body))
	}
	var actOut struct {
		Activity agentviz.AgentActivity `json:"activity"`
	}
	_ = json.NewDecoder(ra.Body).Decode(&actOut)
	_ = ra.Body.Close()

	byName := map[string]agentviz.SwarmMember{}
	for _, m := range actOut.Activity.Swarm.Members {
		byName[m.Name] = m
	}
	if byName["verifier"].ConversationID != "a9be2ca0-55cb-4f49-b3c2-11950e2d12c0" {
		t.Fatalf("expected verifier backfilled from persisted tool event, got %+v", byName["verifier"])
	}
	if byName["bridge-core"].ConversationID != "91fcabcf-eeb2-4199-a07c-0dfe991b92f6" {
		t.Fatalf("expected bridge-core backfilled from official session/list worktree, got %+v", byName["bridge-core"])
	}

	// Activate killed verifier worker session via parent_session_id -> must return 200 OK with full replayed history!
	rAct := doReq(t, "POST", ts.URL+"/api/v1/sessions/a9be2ca0-55cb-4f49-b3c2-11950e2d12c0/activate", token,
		strings.NewReader(fmt.Sprintf(`{"parent_session_id":%q,"title":"verifier"}`, parentID)), "application/json")
	if rAct.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rAct.Body)
		t.Fatalf("expected 200 activating killed verifier worker, got %d: %s", rAct.StatusCode, string(body))
	}
	_ = rAct.Body.Close()

	// Seed an existing worker row whose worktree cwd was deleted -> activate must fall back to valid parent cwd and succeed!
	if err := srv.store.UpsertSession(ctx, store.Session{
		SessionID: "91fcabcf-eeb2-4199-a07c-0dfe991b92f6",
		ProjectID: "demo",
		Cwd:       filepath.Join(projDir, "worktrees", "deleted-worktree"),
		Pool:      store.PoolStandard,
		Title:     "bridge-core",
		Status:    store.StatusIdle,
	}); err != nil {
		t.Fatal(err)
	}
	rDelWt := doReq(t, "POST", ts.URL+"/api/v1/sessions/91fcabcf-eeb2-4199-a07c-0dfe991b92f6/activate", token,
		strings.NewReader(fmt.Sprintf(`{"parent_session_id":%q}`, parentID)), "application/json")
	if rDelWt.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rDelWt.Body)
		t.Fatalf("expected 200 activating worker with deleted worktree cwd, got %d: %s", rDelWt.StatusCode, string(body))
	}
	_ = rDelWt.Body.Close()
}

func TestTurnMetricsAndSessionMetricsE2E(t *testing.T) {
	ts, _, token, _, _ := setupV042TestServer(t, "")

	rc := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo"}`), "application/json")
	var created struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(rc.Body).Decode(&created)
	_ = rc.Body.Close()
	sid := created.SessionID

	rp := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[metrics-turn]"}`), "application/json")
	if rp.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202, got %d", rp.StatusCode)
	}
	_ = rp.Body.Close()

	var completedPayload map[string]json.RawMessage
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		er := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sid+"/events?after_seq=0&limit=100", token, nil, "")
		var evResp struct {
			Events []store.Event `json:"events"`
		}
		_ = json.NewDecoder(er.Body).Decode(&evResp)
		_ = er.Body.Close()
		for _, ev := range evResp.Events {
			if ev.Type == "turn.completed" {
				_ = json.Unmarshal(ev.Payload, &completedPayload)
				break
			}
		}
		if completedPayload != nil {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if completedPayload == nil {
		t.Fatal("timed out waiting for turn.completed")
	}

	var tm store.TurnMetrics
	if err := json.Unmarshal(completedPayload["turn_metrics"], &tm); err != nil {
		t.Fatalf("decode turn_metrics: %v", err)
	}
	if tm.DurationMs <= 0 || tm.TTFTMs <= 0 || tm.GenerationMs <= 0 || tm.TPS <= 0 || tm.GenerationTPS <= 0 {
		t.Fatalf("expected positive timing & TPS metrics, got %+v", tm)
	}
	if tm.UncachedInputTokens != 2050 || tm.CacheSavedTokens != 9200 || tm.CacheHitPercent != 81.8 {
		t.Fatalf("unexpected cache metrics on turn.completed: %+v", tm)
	}

	var sm store.SessionMetrics
	if err := json.Unmarshal(completedPayload["session_metrics"], &sm); err != nil {
		t.Fatalf("decode session_metrics: %v", err)
	}
	if sm.TurnCount != 1 || sm.CacheHitPercent != 81.8 || sm.LastTTFTMs != tm.TTFTMs {
		t.Fatalf("unexpected session_metrics: %+v", sm)
	}

	// Verify GET /api/v1/sessions exposes persisted session.metrics.
	rs := doReq(t, "GET", ts.URL+"/api/v1/sessions", token, nil, "")
	var sList struct {
		Sessions []store.Session `json:"sessions"`
	}
	_ = json.NewDecoder(rs.Body).Decode(&sList)
	_ = rs.Body.Close()
	found := false
	for _, s := range sList.Sessions {
		if s.SessionID == sid {
			found = true
			if s.Metrics == nil || s.Metrics.TurnCount != 1 || s.Metrics.CacheHitPercent != 81.8 {
				t.Fatalf("expected persisted session.metrics on GET /sessions, got %+v", s.Metrics)
			}
		}
	}
	if !found {
		t.Fatalf("session %s missing from GET /sessions", sid)
	}
}

func TestGenerationTPSExcludesObservedToolWait(t *testing.T) {
	ts, _, token, _, _ := setupV042TestServer(t, "")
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
		strings.NewReader(`{"text":"[metrics-turn] with tool wait"}`), "application/json")
	_ = prompt.Body.Close()
	if prompt.StatusCode != http.StatusAccepted {
		t.Fatalf("send prompt: HTTP %d", prompt.StatusCode)
	}
	events := waitForSessionEventContains(t, ts.URL, session.SessionID, token, 0, "turn.completed", "", 5*time.Second)
	for _, event := range events {
		if event.Type != "turn.completed" {
			continue
		}
		var result struct {
			TurnMetrics store.TurnMetrics `json:"turn_metrics"`
		}
		if err := json.Unmarshal(event.Payload, &result); err != nil {
			t.Fatal(err)
		}
		turn := result.TurnMetrics
		if turn.OutputTokens != 320 || turn.GenerationMs == 0 || turn.GenerationTPS <= turn.TPS {
			t.Fatalf("expected a measured generation interval and 320 output tokens, got %+v", turn)
		}
		// Compare intervals from the same turn so machine speed cannot explain
		// the difference. The mock adds a 300 ms wait after the first chunk.
		if excluded := turn.DurationMs - turn.TTFTMs - turn.GenerationMs; excluded < 250 {
			t.Fatalf("only %d ms excluded from generation timing, want the tool wait excluded: %+v", excluded, turn)
		}
		return
	}
	t.Fatal("missing turn.completed")
}

func TestAutoApproveAll_BypassPendingFlushGlobalAndModeReapply(t *testing.T) {
	ts, srv, token, _, cfgPath := setupV042TestServer(t, "")

	// Helper to create session
	newSession := func() string {
		r := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo"}`), "application/json")
		if r.StatusCode != http.StatusCreated {
			t.Fatalf("create session failed: %d", r.StatusCode)
		}
		var out struct {
			SessionID string `json:"session_id"`
		}
		_ = json.NewDecoder(r.Body).Decode(&out)
		_ = r.Body.Close()
		return out.SessionID
	}

	waitTurnDone := func(sid string, afterSeq int64) (int64, string) {
		deadline := time.Now().Add(5 * time.Second)
		for time.Now().Before(deadline) {
			er := doReq(t, "GET", fmt.Sprintf("%s/api/v1/sessions/%s/events?after_seq=%d&limit=100", ts.URL, sid, afterSeq), token, nil, "")
			var evResp struct {
				Events []store.Event `json:"events"`
			}
			_ = json.NewDecoder(er.Body).Decode(&evResp)
			_ = er.Body.Close()
			var maxSeq int64 = afterSeq
			var permOut string
			done := false
			for _, ev := range evResp.Events {
				if ev.Seq > maxSeq {
					maxSeq = ev.Seq
				}
				if strings.Contains(string(ev.Payload), "perm_ok:") {
					permOut = string(ev.Payload)
				}
				if ev.Type == "turn.completed" {
					done = true
				}
			}
			if done {
				return maxSeq, permOut
			}
			time.Sleep(25 * time.Millisecond)
		}
		t.Fatalf("timed out waiting for turn.completed on %s", sid)
		return afterSeq, ""
	}

	// 1. Start a turn that blocks on a pending high-risk permission, then toggle bypass mode ON -> MUST flush immediately!
	sid1 := newSession()
	rp := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid1+"/prompt", token, strings.NewReader(`{"text":"[needs-perm]"}`), "application/json")
	if rp.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202, got %d", rp.StatusCode)
	}
	_ = rp.Body.Close()

	// Wait for pending permission to appear.
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		rPerm := doReq(t, "GET", ts.URL+"/api/v1/permissions/pending", token, nil, "")
		var pOut struct {
			Permissions []map[string]any `json:"permissions"`
		}
		_ = json.NewDecoder(rPerm.Body).Decode(&pOut)
		_ = rPerm.Body.Close()
		if len(pOut.Permissions) == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}

	// PATCH config with mode="bypass" -> enables auto_approve_all, flushes pending permission using allow_once (least-privilege)!
	rPatch := doReq(t, "PATCH", ts.URL+"/api/v1/sessions/"+sid1+"/config", token, strings.NewReader(`{"mode":"bypass"}`), "application/json")
	if rPatch.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rPatch.Body)
		t.Fatalf("expected 200 PATCH bypass, got %d: %s", rPatch.StatusCode, string(body))
	}
	var patchResp struct {
		AutoApproveAll bool          `json:"auto_approve_all"`
		Session        store.Session `json:"session"`
	}
	_ = json.NewDecoder(rPatch.Body).Decode(&patchResp)
	_ = rPatch.Body.Close()
	if !patchResp.AutoApproveAll || !patchResp.Session.AutoApproveAll {
		t.Fatalf("expected auto_approve_all=true after bypass patch, got %+v", patchResp)
	}

	seq1, out1 := waitTurnDone(sid1, 0)
	if !strings.Contains(out1, "allow_once") {
		t.Fatalf("expected pending permission flushed with allow_once, got %s", out1)
	}

	// 2. Subsequent turn on the same bypass session MUST complete immediately WITHOUT queuing any permission!
	rp2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid1+"/prompt", token, strings.NewReader(`{"text":"[needs-perm]"}`), "application/json")
	if rp2.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 second bypass turn, got %d", rp2.StatusCode)
	}
	_ = rp2.Body.Close()
	_, out2 := waitTurnDone(sid1, seq1)
	if !strings.Contains(out2, "allow_once") {
		t.Fatalf("expected second turn auto-approved immediately with allow_once, got %s", out2)
	}
	// Verify zero permission.requested events were emitted during second turn.
	er2 := doReq(t, "GET", fmt.Sprintf("%s/api/v1/sessions/%s/events?after_seq=%d&limit=100", ts.URL, sid1, seq1), token, nil, "")
	var evResp2 struct {
		Events []store.Event `json:"events"`
	}
	_ = json.NewDecoder(er2.Body).Decode(&evResp2)
	_ = er2.Body.Close()
	for _, ev := range evResp2.Events {
		if ev.Type == "permission.requested" {
			t.Fatalf("bypass session should NOT have emitted permission.requested: %+v", ev)
		}
	}

	// 2b. Child/Swarm worker opened from a bypass parent inherits auto_approve_all immediately!
	parentAct, _ := agentviz.MarshalActivity(&agentviz.AgentActivity{
		Subagents: []agentviz.SubagentInfo{},
		Swarm: &agentviz.SwarmState{
			Members: []agentviz.SwarmMember{
				{Name: "child-worker", State: "working", ConversationID: "child-bypass-uuid-1"},
			},
			Threads:  []agentviz.SwarmThread{},
			Messages: []agentviz.SwarmBoardMessage{},
		},
	})
	_ = srv.store.UpdateSessionAgentActivityJSON(context.Background(), sid1, parentAct)
	srv.activityMu.Lock()
	delete(srv.activityTrackers, sid1)
	srv.activityMu.Unlock()

	rChildAct := doReq(t, "POST", ts.URL+"/api/v1/sessions/child-bypass-uuid-1/activate", token,
		strings.NewReader(fmt.Sprintf(`{"parent_session_id":%q,"title":"child-worker"}`, sid1)), "application/json")
	if rChildAct.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rChildAct.Body)
		t.Fatalf("expected 200 activating child of bypass parent, got %d: %s", rChildAct.StatusCode, string(body))
	}
	var childActResp struct {
		AutoApproveAll bool `json:"auto_approve_all"`
	}
	_ = json.NewDecoder(rChildAct.Body).Decode(&childActResp)
	_ = rChildAct.Body.Close()
	if !childActResp.AutoApproveAll {
		t.Fatal("expected child session opened from bypass parent to inherit auto_approve_all=true")
	}
	rChildPrompt := doReq(t, "POST", ts.URL+"/api/v1/sessions/child-bypass-uuid-1/prompt", token, strings.NewReader(`{"text":"[needs-perm]"}`), "application/json")
	if rChildPrompt.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 child prompt, got %d", rChildPrompt.StatusCode)
	}
	_ = rChildPrompt.Body.Close()
	_, childOut := waitTurnDone("child-bypass-uuid-1", 0)
	if !strings.Contains(childOut, "allow_once") {
		t.Fatalf("expected child of bypass parent auto-approved immediately with allow_once, got %s", childOut)
	}

	// 3. Switching mode explicitly to "plan" disables auto_approve_all, and activating preserves "plan".
	rPlan := doReq(t, "PATCH", ts.URL+"/api/v1/sessions/"+sid1+"/config", token, strings.NewReader(`{"mode":"plan"}`), "application/json")
	if rPlan.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 PATCH plan, got %d", rPlan.StatusCode)
	}
	var planResp struct {
		AutoApproveAll bool `json:"auto_approve_all"`
	}
	_ = json.NewDecoder(rPlan.Body).Decode(&planResp)
	_ = rPlan.Body.Close()
	if planResp.AutoApproveAll {
		t.Fatal("expected switching mode to plan to disable auto_approve_all")
	}

	// 4. Global GET/PUT /api/v1/system/permissions persists to config.yaml and flushes pending requests across sessions!
	rGetPerm := doReq(t, "GET", ts.URL+"/api/v1/system/permissions", token, nil, "")
	var sysPermGet struct {
		AutoApproveAll bool `json:"auto_approve_all"`
	}
	_ = json.NewDecoder(rGetPerm.Body).Decode(&sysPermGet)
	_ = rGetPerm.Body.Close()
	if sysPermGet.AutoApproveAll {
		t.Fatal("expected global auto_approve_all=false initially")
	}

	sid2 := newSession()
	rp3 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid2+"/prompt", token, strings.NewReader(`{"text":"[needs-perm]"}`), "application/json")
	_ = rp3.Body.Close()
	deadline = time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		rPerm := doReq(t, "GET", ts.URL+"/api/v1/permissions/pending", token, nil, "")
		var pOut struct {
			Permissions []map[string]any `json:"permissions"`
		}
		_ = json.NewDecoder(rPerm.Body).Decode(&pOut)
		_ = rPerm.Body.Close()
		if len(pOut.Permissions) == 1 {
			break
		}
		time.Sleep(20 * time.Millisecond)
	}

	rPutPerm := doReq(t, "PUT", ts.URL+"/api/v1/system/permissions", token, strings.NewReader(`{"auto_approve_all":true}`), "application/json")
	if rPutPerm.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rPutPerm.Body)
		t.Fatalf("expected 200 PUT /system/permissions, got %d: %s", rPutPerm.StatusCode, string(body))
	}
	var sysPermPut struct {
		AutoApproveAll bool `json:"auto_approve_all"`
		FlushedCount   int  `json:"flushed_count"`
	}
	_ = json.NewDecoder(rPutPerm.Body).Decode(&sysPermPut)
	_ = rPutPerm.Body.Close()
	if !sysPermPut.AutoApproveAll || sysPermPut.FlushedCount != 1 {
		t.Fatalf("expected global auto_approve_all=true and flushed_count=1, got %+v", sysPermPut)
	}
	waitTurnDone(sid2, 0)

	// Verify persisted to config.yaml cleanly.
	loadedCfg, err := config.Load(cfgPath, config.LoadOptions{SkipPermCheck: true})
	if err != nil {
		t.Fatalf("reload saved config.yaml failed: %v", err)
	}
	if !loadedCfg.Agy.AutoApproveAll {
		t.Fatal("expected agy.auto_approve_all=true persisted in config.yaml")
	}

	// 5. Persisted mode ("plan") is re-applied when activating a cold session whose ACP load returns "default".
	sid3 := "cold-plan-sess-1"
	if err := srv.store.UpsertSession(context.Background(), store.Session{
		SessionID: sid3,
		ProjectID: "demo",
		Cwd:       loadedCfg.Projects[0].Path,
		Pool:      store.PoolStandard,
		Title:     "Persisted Plan Session",
		Mode:      "plan",
		Status:    store.StatusIdle,
	}); err != nil {
		t.Fatal(err)
	}
	rColdAct := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid3+"/activate", token, nil, "")
	if rColdAct.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rColdAct.Body)
		t.Fatalf("expected 200 cold activate, got %d: %s", rColdAct.StatusCode, string(body))
	}
	var coldResp struct {
		CurrentModeID string        `json:"current_mode_id"`
		Session       store.Session `json:"session"`
	}
	_ = json.NewDecoder(rColdAct.Body).Decode(&coldResp)
	_ = rColdAct.Body.Close()
	if coldResp.CurrentModeID != "plan" || coldResp.Session.Mode != "plan" {
		t.Fatalf("expected persisted mode 'plan' re-applied on activate (not drifted to default), got %+v", coldResp)
	}
}

// TestLiveACP_SwarmActivityAndWorkerActivation runs an opt-in live end-to-end verification
// against the official unmodified `agy` binary when AGY_LIVE_VERIFY=1 is set.
func TestLiveACP_SwarmActivityAndWorkerActivation(t *testing.T) {
	if os.Getenv("AGY_LIVE_VERIFY") != "1" {
		t.Skip("set AGY_LIVE_VERIFY=1 to run live official agy acp verification")
	}
	binPath, err := config.ResolveAgyBinary("")
	if err != nil {
		t.Fatalf("resolve official agy binary: %v", err)
	}
	targetSession := strings.TrimSpace(os.Getenv("AGY_LIVE_SESSION_ID"))
	if targetSession == "" {
		targetSession = "ef7183ae-bacb-4cff-98eb-87160617b83f"
	}
	projDir := strings.TrimSpace(os.Getenv("AGY_LIVE_PROJECT_DIR"))
	if projDir == "" {
		projDir = `C:\Users\Rinyi\Documents\agy-mobile`
	}

	tmp := t.TempDir()
	rawTok, tokHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "live-verify-bridge",
			Listen:      "127.0.0.1:0",
			TokenSHA256: tokHash,
		},
		Proxy: config.ProxyConfig{Mode: config.DefaultProxyMode()},
		Agy: config.AgyConfig{
			BinaryPath: binPath,
			AppDataDir: "antigravity",
		},
		Storage: config.StorageConfig{
			DataDir:            filepath.Join(tmp, "data"),
			UploadDir:          filepath.Join(tmp, "uploads"),
			MaxUploadMB:        5,
			AttachmentTTLHours: 168,
		},
		Projects: []config.ProjectConfig{
			{ID: "agy-mobile", Name: "agy-mobile", Path: projDir},
		},
	}
	st, err := store.Open(filepath.Join(tmp, "data", "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	srv := New(Options{Config: cfg, Store: st})
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatalf("StartACP live failed: %v", err)
	}
	defer srv.Shutdown()

	if err := st.UpsertSession(ctx, store.Session{
		SessionID: targetSession,
		ProjectID: "agy-mobile",
		Cwd:       projDir,
		Pool:      store.PoolStandard,
		Title:     "Live Swarm Session",
		Status:    store.StatusIdle,
	}); err != nil {
		t.Fatal(err)
	}

	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	// 1. Activate parent session via real official `agy acp --process-per-session --app-data-dir antigravity`.
	rAct := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+targetSession+"/activate", rawTok, nil, "")
	if rAct.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rAct.Body)
		t.Fatalf("live activate parent failed (%d): %s", rAct.StatusCode, string(body))
	}
	_ = rAct.Body.Close()

	// 2. Inspect GET /api/v1/sessions/{id}/activity and report every resolved worker conversation_id.
	rActivity := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+targetSession+"/activity", rawTok, nil, "")
	if rActivity.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rActivity.Body)
		t.Fatalf("live GET /activity failed (%d): %s", rActivity.StatusCode, string(body))
	}
	var actResp struct {
		Activity agentviz.AgentActivity `json:"activity"`
	}
	_ = json.NewDecoder(rActivity.Body).Decode(&actResp)
	_ = rActivity.Body.Close()

	if actResp.Activity.Swarm == nil || len(actResp.Activity.Swarm.Members) == 0 {
		t.Fatalf("expected live Swarm members on %s, got %+v", targetSession, actResp.Activity)
	}

	var firstResolved agentviz.SwarmMember
	resolvedCount := 0
	for _, m := range actResp.Activity.Swarm.Members {
		t.Logf("LIVE SWARM MEMBER: name=%-16s state=%-8s conversation_id=%q", m.Name, m.State, m.ConversationID)
		if m.ConversationID != "" {
			resolvedCount++
			if firstResolved.ConversationID == "" {
				firstResolved = m
			}
		}
	}
	if resolvedCount == 0 {
		t.Fatalf("expected at least 1 resolved Swarm member conversation_id from live ACP replay")
	}

	// 3. Activate the first resolved historical Swarm worker session via POST /sessions/{id}/activate + parent_session_id!
	rWorker := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+firstResolved.ConversationID+"/activate", rawTok,
		strings.NewReader(fmt.Sprintf(`{"parent_session_id":%q,"title":%q}`, targetSession, firstResolved.Name)), "application/json")
	workerBody, _ := io.ReadAll(rWorker.Body)
	_ = rWorker.Body.Close()
	if rWorker.StatusCode != http.StatusOK {
		t.Fatalf("live activate worker %s (%s) failed (%d): %s", firstResolved.Name, firstResolved.ConversationID, rWorker.StatusCode, string(workerBody))
	}

	rWorkerEvs := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+firstResolved.ConversationID+"/events?after_seq=0&limit=50", rawTok, nil, "")
	var evOut struct {
		Events []store.Event `json:"events"`
	}
	_ = json.NewDecoder(rWorkerEvs.Body).Decode(&evOut)
	_ = rWorkerEvs.Body.Close()
	if len(evOut.Events) == 0 {
		t.Fatalf("expected non-empty replayed history events for worker %s (%s)", firstResolved.Name, firstResolved.ConversationID)
	}
	t.Logf("LIVE WORKER ACTIVATE OK: name=%s id=%s replayed_events=%d", firstResolved.Name, firstResolved.ConversationID, len(evOut.Events))
}
