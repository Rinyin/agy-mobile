package acp

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"sync"
	"testing"
	"time"
)

// TestHelperMockACP runs as a mock stdio NDJSON ACP subprocess when GO_WANT_MOCK_ACP=1.
func TestHelperMockACP(t *testing.T) {
	if os.Getenv("GO_WANT_MOCK_ACP") != "1" {
		return
	}
	pool := os.Getenv("MOCK_ACP_POOL")
	mode := os.Getenv("MOCK_ACP_MODE") // "", "unauth"

	// Emit stderr noise to verify async stderr draining prevents deadlock.
	fmt.Fprintf(os.Stderr, "mock acp booted pool=%s\n", pool)
	// Emit non-JSON stdout noise to verify stdout pure-NDJSON resilience.
	fmt.Fprintln(os.Stdout, "WARNING: non-json startup banner that must not crash parser")

	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64*1024), 4*1024*1024)

	var outMu sync.Mutex
	send := func(v any) {
		b, _ := json.Marshal(v)
		outMu.Lock()
		fmt.Fprintln(os.Stdout, string(b))
		outMu.Unlock()
	}

	permCh := make(chan string, 1)

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var env rpcEnvelope
		if err := json.Unmarshal([]byte(line), &env); err != nil {
			continue
		}

		// Handle response to our server->client session/request_permission!
		if env.Method == "" && len(env.ID) > 0 {
			permCh <- string(env.Result)
			continue
		}

		switch env.Method {
		case "initialize":
			var p InitializeParams
			_ = json.Unmarshal(env.Params, &p)
			if p.ClientInfo.Name != ClientName {
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      env.ID,
					"error":   map[string]any{"code": -32602, "message": "unexpected clientInfo"},
				})
				continue
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"protocolVersion": 1,
					"agentInfo":       map[string]any{"name": "Mock ACP", "version": "1.5.14-mock"},
					"agentCapabilities": map[string]any{
						"loadSession":        true,
						"promptCapabilities": map[string]any{"image": true, "audio": false, "embeddedContext": true},
					},
				},
			})

		case "session/list":
			if mode == "unauth" {
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      env.ID,
					"error":   map[string]any{"code": -32000, "message": "Authentication required"},
				})
				continue
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessions": []map[string]any{
						{"sessionId": "hist-1", "cwd": "/tmp/p1", "title": "Old", "updatedAt": "0001-01-01T00:00:00Z"},
					},
				},
			})

		case "session/new":
			sid := "sess-" + pool + "-1"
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
						{
							"id": "model", "name": "Model", "category": "model", "type": "select", "currentValue": "gemini-4-neon",
							"options": []map[string]any{{"value": "gemini-4-neon", "name": "Gemini 4 Neon"}, {"value": "claude-opus-5-5", "name": "Claude Opus 5.5"}},
						},
						{
							"id": "thought_level", "name": "Thinking Level", "category": "thought_level", "type": "select", "currentValue": "high",
							"options": []map[string]any{{"value": "low", "name": "Low"}, {"value": "high", "name": "High"}},
						},
					},
					"_meta": map[string]any{
						"antigravity": map[string]any{
							"tier": map[string]any{
								"name":       "Google AI Ultra",
								"id":         "g1-ultra-tier",
								"upgradeUri": "",
							},
						},
					},
				},
			})

		case "session/load", "session/resume":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			tierName := "Google AI Pro"
			tierID := "g1-pro-tier"
			if env.Method == "session/resume" {
				tierName = "Google AI Ultra"
				tierID = "g1-ultra-tier"
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId": p.SessionID,
					"modes": map[string]any{
						"currentModeId":  "default",
						"availableModes": []map[string]any{{"id": "default", "name": "Default"}},
					},
					"configOptions": []map[string]any{},
					"_meta": map[string]any{
						"antigravity": map[string]any{
							"tier": map[string]any{
								"name":       tierName,
								"id":         tierID,
								"upgradeUri": "https://example.com/upgrade",
							},
						},
					},
				},
			})

		case "session/set_config_option":
			var p struct {
				SessionID string `json:"sessionId"`
				ConfigID  string `json:"configId"`
				Value     string `json:"value"`
			}
			_ = json.Unmarshal(env.Params, &p)
			modelVal := "gemini-4-neon"
			thoughtVal := "high"
			if p.ConfigID == "model" {
				modelVal = p.Value
			}
			if p.ConfigID == "thought_level" {
				thoughtVal = p.Value
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"configOptions": []map[string]any{
						{"id": "model", "name": "Model", "category": "model", "currentValue": modelVal, "options": []map[string]any{}},
						{"id": "thought_level", "name": "Thinking Level", "category": "thought_level", "currentValue": thoughtVal, "options": []map[string]any{}},
					},
				},
			})

		case "session/set_mode":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})

		case "session/prompt":
			var p struct {
				SessionID string        `json:"sessionId"`
				Prompt    []PromptBlock `json:"prompt"`
			}
			_ = json.Unmarshal(env.Params, &p)
			reqID := env.ID
			go func() {
				// Emit title update, thought chunk, permission request, and message chunk.
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update":    map[string]any{"sessionUpdate": "session_info_update", "title": "Auto Title"},
					},
				})
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update":    map[string]any{"sessionUpdate": "agent_thought_chunk", "content": map[string]any{"type": "text", "text": "thinking..."}},
					},
				})
				// Trigger permission request and wait for Bridge response.
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      99,
					"method":  "session/request_permission",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"toolCall":  map[string]any{"title": "Edit main.go"},
					},
				})
				decision := <-permCh
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "agent_message_chunk",
							"content":       map[string]any{"type": "text", "text": "done:" + decision},
						},
					},
				})
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      reqID,
					"result":  map[string]any{"stopReason": "end_turn"},
				})
			}()

		case "session/close":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})
		}
	}
	os.Exit(0)
}

func mockFactory(t *testing.T, mode string) ProcessFactory {
	t.Helper()
	return func(poolName string, opts RPCOptions) (*RPCClient, error) {
		cmd := exec.Command(os.Args[0], "-test.run=TestHelperMockACP")
		cmd.Env = append(os.Environ(),
			"GO_WANT_MOCK_ACP=1",
			"MOCK_ACP_POOL="+poolName,
			"MOCK_ACP_MODE="+mode,
		)
		return StartProcessRPC(cmd, opts)
	}
}

func TestPoolManagerDualPoolPromptAndPermission(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	var (
		mu       sync.Mutex
		updates  []*NormalizedUpdate
		permSeen chan struct{} = make(chan struct{}, 1)
	)

	mgr := NewPoolManager(ManagerOptions{
		ProcessFactory: mockFactory(t, ""),
		OnUpdate: func(pool string, upd *NormalizedUpdate) {
			mu.Lock()
			updates = append(updates, upd)
			mu.Unlock()
		},
		OnPermission: func(reqCtx context.Context, pool string, rpcID json.RawMessage, params json.RawMessage) (any, *RPCError) {
			select {
			case permSeen <- struct{}{}:
			default:
			}
			// Simulate async human decision without auto-timeout.
			time.Sleep(50 * time.Millisecond)
			return map[string]any{"outcome": map[string]any{"outcome": "selected", "optionId": "allow_once"}}, nil
		},
	})
	defer mgr.Close()

	initRes, err := mgr.Start(ctx)
	if err != nil {
		t.Fatalf("Start error: %v", err)
	}
	if initRes.AgentInfo.Version != "1.5.14-mock" {
		t.Fatalf("unexpected version: %+v", initRes.AgentInfo)
	}

	// Verify zero-timestamp handling in session/list.
	list, err := mgr.ListSessions(ctx)
	if err != nil {
		t.Fatalf("ListSessions error: %v", err)
	}
	if len(list) != 1 || !list[0].UpdatedAt.IsZero() {
		t.Fatalf("expected zero timestamp normalized, got %+v", list)
	}

	// Create standard session and lazy sandbox session.
	stdMeta, err := mgr.NewSession(ctx, "/tmp/proj", false)
	if err != nil {
		t.Fatalf("NewSession standard error: %v", err)
	}
	if stdMeta.SessionID != "sess-standard-1" || stdMeta.CurrentThinkingLevel != "high" {
		t.Fatalf("unexpected standard meta: %+v", stdMeta)
	}

	sbxMeta, err := mgr.NewSession(ctx, "/tmp/proj", true)
	if err != nil {
		t.Fatalf("NewSession sandbox error: %v", err)
	}
	if sbxMeta.SessionID != "sess-sandbox-1" || mgr.SessionPool(sbxMeta.SessionID) != PoolSandbox {
		t.Fatalf("unexpected sandbox routing: %+v, pool=%s", sbxMeta, mgr.SessionPool(sbxMeta.SessionID))
	}

	// Verify thinking_level -> thought_level config mapping.
	updatedMeta, err := mgr.SetConfig(ctx, stdMeta.SessionID, "", "low", "plan")
	if err != nil {
		t.Fatalf("SetConfig error: %v", err)
	}
	if updatedMeta.CurrentThinkingLevel != "low" || updatedMeta.CurrentModeID != "plan" {
		t.Fatalf("expected thought_level=low & mode=plan, got %+v", updatedMeta)
	}

	// Run prompt that triggers title update, thought chunk, permission request, and message chunk.
	res, err := mgr.Prompt(ctx, stdMeta.SessionID, []PromptBlock{{Type: "text", Text: "hello"}})
	if err != nil {
		t.Fatalf("Prompt error: %v", err)
	}
	if res.StopReason != "end_turn" {
		t.Fatalf("unexpected stop reason: %+v", res)
	}

	select {
	case <-permSeen:
	default:
		t.Fatalf("expected permission callback to be invoked")
	}

	mu.Lock()
	defer mu.Unlock()
	var gotTitle, gotThought, gotMsg bool
	for _, u := range updates {
		if u.SessionTitle == "Auto Title" {
			gotTitle = true
		}
		if u.EmitEvent && u.Payload["kind"] == "thought_chunk" {
			gotThought = true
		}
		if u.EmitEvent && u.Payload["kind"] == "message_chunk" && strings.Contains(u.Payload["text"].(string), "allow_once") {
			gotMsg = true
		}
	}
	if !gotTitle || !gotThought || !gotMsg {
		t.Fatalf("missing normalized updates: title=%v thought=%v msg=%v", gotTitle, gotThought, gotMsg)
	}
}

func TestPoolManagerAuthRequiredDetection(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	mgr := NewPoolManager(ManagerOptions{
		ProcessFactory: mockFactory(t, "unauth"),
	})
	defer mgr.Close()

	if _, err := mgr.Start(ctx); err != nil {
		t.Fatalf("Start error: %v", err)
	}

	_, err := mgr.ListSessions(ctx)
	if !errors.Is(err, ErrAuthRequired) {
		t.Fatalf("expected ErrAuthRequired on -32000, got %v", err)
	}
	if mgr.AuthStatus() != AuthStatusUnauthenticated {
		t.Fatalf("expected auth status unauthenticated, got %s", mgr.AuthStatus())
	}
}

func TestNormalizeSessionUpdatePlanManySteps(t *testing.T) {
	entries := make([]map[string]any, 12)
	for i := 0; i < 12; i++ {
		entries[i] = map[string]any{
			"content": fmt.Sprintf("Step %d", i+1),
			"status":  "pending",
		}
	}
	raw, _ := json.Marshal(map[string]any{
		"sessionId": "s-plan",
		"update": map[string]any{
			"sessionUpdate": "plan",
			"entries":       entries,
		},
	})
	norm, ok := NormalizeSessionUpdate(raw)
	if !ok || !norm.EmitEvent {
		t.Fatalf("expected normalized plan update")
	}
	steps, ok := norm.Payload["steps"].([]map[string]string)
	if !ok || len(steps) != 12 {
		t.Fatalf("expected 12 plan steps, got %#v", norm.Payload["steps"])
	}
	for i, st := range steps {
		want := fmt.Sprintf("%d", i+1)
		if st["id"] != want {
			t.Fatalf("step %d: expected id %q, got %q", i, want, st["id"])
		}
	}
}

func TestPoolManagerConcurrentSetConfigAndCachedMetaNoRace(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	mgr := NewPoolManager(ManagerOptions{
		ProcessFactory: mockFactory(t, ""),
	})
	defer mgr.Close()

	if _, err := mgr.Start(ctx); err != nil {
		t.Fatalf("Start error: %v", err)
	}
	meta, err := mgr.NewSession(ctx, "/tmp/proj", false)
	if err != nil {
		t.Fatalf("NewSession error: %v", err)
	}
	// Seed a mode option in configOptions so SetConfig mutates ConfigOptions[i].CurrentValue.
	mgr.metaMu.Lock()
	mgr.sessionMetas[meta.SessionID].ConfigOptions = append(mgr.sessionMetas[meta.SessionID].ConfigOptions, ConfigOption{
		ID:           "mode",
		Name:         "Mode",
		Category:     "mode",
		CurrentValue: "default",
		Options:      []ConfigOptionChoice{{Value: "default", Label: "Default"}, {Value: "plan", Label: "Plan"}},
	})
	mgr.metaMu.Unlock()

	var wg sync.WaitGroup
	for g := 0; g < 6; g++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			modes := []string{"plan", "default"}
			for i := 0; i < 15; i++ {
				if id%2 == 0 {
					_, _ = mgr.SetConfig(ctx, meta.SessionID, "", "", modes[i%2])
				} else {
					cm := mgr.CachedSessionMeta(meta.SessionID)
					if cm != nil && len(cm.ConfigOptions) > 0 {
						// Reading & mutating returned copy must never race with PoolManager.
						_ = cm.ConfigOptions[0].CurrentValue
						cm.ConfigOptions[0].CurrentValue = "caller-mutated"
					}
					act, _ := mgr.ActivateSession(ctx, meta.SessionID, "/tmp/proj", PoolStandard, true)
					if act != nil && len(act.ConfigOptions) > 0 {
						_ = act.ConfigOptions[0].CurrentValue
						act.ConfigOptions[0].CurrentValue = "caller-mutated"
					}
				}
			}
		}(g)
	}
	wg.Wait()
}

func TestNormalizeUsageUpdateAndPromptUsage(t *testing.T) {
	// Standard ACP usage_update payload from real probe.
	raw, _ := json.Marshal(map[string]any{
		"sessionId": "s-usage",
		"update": map[string]any{
			"sessionUpdate": "usage_update",
			"used":          11283,
			"size":          1048576,
		},
	})
	norm, ok := NormalizeSessionUpdate(raw)
	if !ok || !norm.EmitEvent || norm.Kind != "usage_update" || norm.Usage == nil {
		t.Fatalf("expected normalized usage_update, got %+v ok=%v", norm, ok)
	}
	if norm.Usage.UsedTokens != 11283 || norm.Usage.ContextWindowSize != EffectiveMaxContextWindow || norm.Usage.RawContextWindowSize != 1048576 || norm.Usage.UsagePercent != 2.15 {
		t.Fatalf("unexpected 512K-capped usage_update values: %+v", norm.Usage)
	}
	if norm.Payload["context_window_size"] != EffectiveMaxContextWindow || norm.Payload["raw_context_window_size"] != int64(1048576) {
		t.Fatalf("unexpected usage_update payload window fields: %+v", norm.Payload)
	}

	// Smaller window (< 512K) must stay untouched without raw_context_window_size.
	rawSmall, _ := json.Marshal(map[string]any{
		"sessionId": "s-usage",
		"update": map[string]any{
			"sessionUpdate": "usage_update",
			"used":          50000,
			"size":          200000,
		},
	})
	normSmall, ok := NormalizeSessionUpdate(rawSmall)
	if !ok || normSmall.Usage == nil || normSmall.Usage.ContextWindowSize != 200000 || normSmall.Usage.RawContextWindowSize != 0 || normSmall.Usage.UsagePercent != 25 {
		t.Fatalf("expected <512K window untouched, got %+v", normSmall)
	}

	// Usage exceeding 512K ceiling clamps usage_percent to 100.
	rawOver, _ := json.Marshal(map[string]any{
		"sessionId": "s-usage",
		"update": map[string]any{
			"sessionUpdate": "usage_update",
			"used":          600000,
			"size":          1048576,
		},
	})
	normOver, ok := NormalizeSessionUpdate(rawOver)
	if !ok || normOver.Usage == nil || normOver.Usage.ContextWindowSize != EffectiveMaxContextWindow || normOver.Usage.UsagePercent != 100 {
		t.Fatalf("expected over-512K usage clamped to 100%%, got %+v", normOver)
	}

	// Zero size must produce usage_percent == 0 without NaN/Inf.
	rawZero, _ := json.Marshal(map[string]any{
		"session_id": "s-usage",
		"update": map[string]any{
			"session_update":      "usage_update",
			"used_tokens":         500,
			"context_window_size": 0,
		},
	})
	normZero, ok := NormalizeSessionUpdate(rawZero)
	if !ok || normZero.Usage == nil || normZero.Usage.UsagePercent != 0 {
		t.Fatalf("expected usage_percent=0 when size=0, got %+v", normZero)
	}

	// PromptResult camelCase usage decoding.
	var pr PromptResult
	if err := json.Unmarshal([]byte(`{
		"stopReason": "end_turn",
		"usage": {
			"inputTokens": 11250,
			"outputTokens": 33,
			"cachedReadTokens": 120,
			"cachedWriteTokens": 40,
			"thoughtTokens": 31,
			"totalTokens": 11283
		}
	}`), &pr); err != nil {
		t.Fatalf("unmarshal PromptResult: %v", err)
	}
	if pr.StopReason != "end_turn" || pr.Usage == nil {
		t.Fatalf("unexpected PromptResult: %+v", pr)
	}
	if pr.Usage.InputTokens != 11250 || pr.Usage.OutputTokens != 33 || pr.Usage.CachedReadTokens != 120 || pr.Usage.CachedWriteTokens != 40 || pr.Usage.ThoughtTokens != 31 || pr.Usage.TotalTokens != 11283 {
		t.Fatalf("unexpected PromptResult.Usage: %+v", pr.Usage)
	}
}

func TestNormalizeUserMessageChunk(t *testing.T) {
	raw, _ := json.Marshal(map[string]any{
		"sessionId": "s-hist",
		"update": map[string]any{
			"sessionUpdate": "user_message_chunk",
			"content":       map[string]any{"type": "text", "text": "hello from cli history"},
		},
	})
	norm, ok := NormalizeSessionUpdate(raw)
	if !ok || !norm.EmitEvent || norm.Kind != "user_message_chunk" {
		t.Fatalf("expected emitted user_message_chunk, got %+v ok=%v", norm, ok)
	}
	if norm.Payload["kind"] != "user_message_chunk" || norm.Payload["text"] != "hello from cli history" {
		t.Fatalf("unexpected user_message_chunk payload: %+v", norm.Payload)
	}
}

func TestPoolManagerCachedTierCapture(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	mgr := NewPoolManager(ManagerOptions{
		ProcessFactory: mockFactory(t, ""),
	})
	defer mgr.Close()

	if _, err := mgr.Start(ctx); err != nil {
		t.Fatalf("Start error: %v", err)
	}
	if mgr.CachedTier() != nil {
		t.Fatalf("expected nil CachedTier before any session call, got %+v", mgr.CachedTier())
	}

	// 1. session/new captures _meta.antigravity.tier.
	meta, err := mgr.NewSession(ctx, "/tmp/proj", false)
	if err != nil {
		t.Fatalf("NewSession error: %v", err)
	}
	if meta.Tier == nil || meta.Tier.Name != "Google AI Ultra" || meta.Tier.ID != "g1-ultra-tier" {
		t.Fatalf("unexpected meta.Tier: %+v", meta.Tier)
	}
	tier := mgr.CachedTier()
	if tier == nil || tier.Name != "Google AI Ultra" || tier.ID != "g1-ultra-tier" {
		t.Fatalf("unexpected CachedTier after NewSession: %+v", tier)
	}
	// Mutating returned copy must not corrupt internal cache.
	tier.Name = "mutated"
	if mgr.CachedTier().Name != "Google AI Ultra" {
		t.Fatalf("CachedTier did not return a defensive copy")
	}

	// 2. session/load updates CachedTier.
	loadMeta, err := mgr.ActivateSession(ctx, "hist-load-1", "/tmp/proj", PoolStandard, false)
	if err != nil {
		t.Fatalf("ActivateSession load error: %v", err)
	}
	if loadMeta.Tier == nil || loadMeta.Tier.Name != "Google AI Pro" || loadMeta.Tier.UpgradeURI != "https://example.com/upgrade" {
		t.Fatalf("unexpected loadMeta.Tier: %+v", loadMeta.Tier)
	}
	if got := mgr.CachedTier(); got == nil || got.ID != "g1-pro-tier" {
		t.Fatalf("expected CachedTier updated from session/load, got %+v", got)
	}

	// 3. session/resume updates CachedTier.
	resMeta, err := mgr.ActivateSession(ctx, "hist-resume-2", "/tmp/proj", PoolStandard, true)
	if err != nil {
		t.Fatalf("ActivateSession resume error: %v", err)
	}
	if resMeta.Tier == nil || resMeta.Tier.ID != "g1-ultra-tier" {
		t.Fatalf("unexpected resMeta.Tier: %+v", resMeta.Tier)
	}
	if got := mgr.CachedTier(); got == nil || got.ID != "g1-ultra-tier" {
		t.Fatalf("expected CachedTier updated from session/resume, got %+v", got)
	}
}

func TestNormalizeToolCallStatusAliasesOutputInferenceAndIDs(t *testing.T) {
	// 1. Exact forensic live wire pattern: tool_call(in_progress) -> tool_call_update(completed, no output).
	rawStart, _ := json.Marshal(map[string]any{
		"sessionId": "46694583",
		"update": map[string]any{
			"sessionUpdate": "tool_call",
			"toolCallId":    "call_12902793099836301165",
			"name":          "read_board",
			"title":         "Run read_board",
			"status":        "in_progress",
			"rawInput":      map[string]any{"since": 170},
		},
	})
	normStart, ok := NormalizeSessionUpdate(rawStart)
	if !ok || normStart.Payload["status"] != "running" || normStart.Payload["tool_call_id"] != "call_12902793099836301165" {
		t.Fatalf("unexpected start normalization: %+v ok=%v", normStart, ok)
	}

	rawDoneNoOut, _ := json.Marshal(map[string]any{
		"sessionId": "46694583",
		"update": map[string]any{
			"sessionUpdate": "tool_call_update",
			"toolCallId":    "call_12902793099836301165",
			"name":          "read_board",
			"title":         "Run read_board",
			"status":        "completed",
		},
	})
	normDone, ok := NormalizeSessionUpdate(rawDoneNoOut)
	if !ok || normDone.Payload["status"] != "completed" || normDone.Payload["tool_call_id"] != "call_12902793099836301165" {
		t.Fatalf("unexpected completed no-output update normalization: %+v ok=%v", normDone, ok)
	}

	// 2. Completion & failure status variant normalization.
	for _, s := range []string{"completed", "complete", "done", "success", "succeeded", "ok", "finished", " DONE "} {
		raw, _ := json.Marshal(map[string]any{
			"sessionId": "s1",
			"update": map[string]any{
				"sessionUpdate": "tool_call_update",
				"callId":        "cid-comp",
				"status":        s,
			},
		})
		norm, ok := NormalizeSessionUpdate(raw)
		if !ok || norm.Payload["status"] != "completed" || norm.Payload["tool_call_id"] != "cid-comp" {
			t.Fatalf("status %q expected completed, got %+v", s, norm)
		}
	}
	for _, s := range []string{"failed", "error", "cancelled", "canceled", "denied", "rejected"} {
		raw, _ := json.Marshal(map[string]any{
			"sessionId": "s1",
			"update": map[string]any{
				"sessionUpdate": "tool_call_update",
				"call_id":       "cid-fail",
				"status":        s,
				"rawOutput":     "permission denied",
			},
		})
		norm, ok := NormalizeSessionUpdate(raw)
		if !ok || norm.Payload["status"] != "failed" || norm.Payload["tool_call_id"] != "cid-fail" {
			t.Fatalf("status %q with output must remain failed (never inferred completed), got %+v", s, norm)
		}
	}

	// 3. tool_call_update with non-empty output/rawOutput/content and empty/non-terminal status infers "completed".
	for _, tc := range []struct {
		name   string
		update map[string]any
	}{
		{
			name: "blank status with rawOutput",
			update: map[string]any{
				"sessionUpdate": "tool_call_update",
				"tool_call_id":  "cid-inf-1",
				"rawOutput":     "command succeeded",
			},
		},
		{
			name: "in_progress status with content text",
			update: map[string]any{
				"sessionUpdate": "tool_call_update",
				"id":            "cid-inf-2",
				"status":        "in_progress",
				"content":       []map[string]any{{"type": "content", "content": map[string]any{"type": "text", "text": "done output"}}},
			},
		},
		{
			name: "pending status with output JSON",
			update: map[string]any{
				"sessionUpdate": "tool_call_update",
				"callId":        "cid-inf-3",
				"status":        "pending",
				"output":        map[string]any{"seq": 42},
			},
		},
	} {
		raw, _ := json.Marshal(map[string]any{"sessionId": "s1", "update": tc.update})
		norm, ok := NormalizeSessionUpdate(raw)
		if !ok || norm.Payload["status"] != "completed" {
			t.Fatalf("%s: expected inferred completed, got %+v", tc.name, norm)
		}
	}

	// 4. Placeholder empty output ({}, [], null) with non-terminal status must NOT prematurely complete.
	for _, placeholder := range []any{"{}", "[]", "", map[string]any{}, []any{}} {
		raw, _ := json.Marshal(map[string]any{
			"sessionId": "s1",
			"update": map[string]any{
				"sessionUpdate": "tool_call_update",
				"toolCallId":    "cid-still-running",
				"status":        "in_progress",
				"rawOutput":     placeholder,
			},
		})
		norm, ok := NormalizeSessionUpdate(raw)
		if !ok || norm.Payload["status"] != "running" {
			t.Fatalf("placeholder output %#v must stay running, got %+v", placeholder, norm)
		}
	}

	// 5. Consistent tool_call_id extraction across all 5 aliases on tool_call too.
	for _, key := range []string{"toolCallId", "tool_call_id", "callId", "call_id", "id"} {
		raw, _ := json.Marshal(map[string]any{
			"sessionId": "s1",
			"update": map[string]any{
				"sessionUpdate": "tool_call",
				key:             "id-val-" + key,
				"name":          "read_file",
				"status":        "done",
				"rawOutput":     "file content",
			},
		})
		norm, ok := NormalizeSessionUpdate(raw)
		if !ok || norm.Payload["tool_call_id"] != "id-val-"+key || norm.Payload["status"] != "completed" || norm.Payload["output"] != "file content" {
			t.Fatalf("key %q failed: %+v", key, norm)
		}
	}
}

func TestNormalizeAvailableCommandsUpdate(t *testing.T) {
	raw, _ := json.Marshal(map[string]any{
		"sessionId": "s-cmd",
		"update": map[string]any{
			"sessionUpdate": "available_commands_update",
			"availableCommands": []map[string]any{
				{"name": "/compact", "description": "Compact conversation context"},
				{"name": "plan", "description": "Enter planning mode"},
				{"name": "COMPACT", "description": "Duplicate should be deduplicated"},
			},
		},
	})
	norm, ok := NormalizeSessionUpdate(raw)
	if !ok || !norm.EmitEvent || norm.Kind != "available_commands" {
		t.Fatalf("expected emitted available_commands update, got %+v ok=%v", norm, ok)
	}
	if len(norm.AvailableCommands) != 2 {
		t.Fatalf("expected 2 deduplicated commands, got %+v", norm.AvailableCommands)
	}
	if norm.AvailableCommands[0].Name != "compact" || norm.AvailableCommands[1].Name != "plan" {
		t.Fatalf("unexpected commands: %+v", norm.AvailableCommands)
	}
	if norm.Payload["kind"] != "available_commands" {
		t.Fatalf("unexpected payload kind: %+v", norm.Payload)
	}
}

func TestPoolManagerReloadWithProxyPassesNewEnv(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	var (
		mu         sync.Mutex
		spawnedEnv [][]string
	)
	mgr := NewPoolManager(ManagerOptions{
		ProxyEnv: []string{"HTTPS_PROXY=http://127.0.0.1:7897"},
		ProcessFactory: func(poolName string, opts RPCOptions) (*RPCClient, error) {
			mu.Lock()
			spawnedEnv = append(spawnedEnv, append([]string(nil), opts.Env...))
			mu.Unlock()
			cmd := exec.Command(os.Args[0], "-test.run=TestHelperMockACP")
			cmd.Env = append(os.Environ(), "GO_WANT_MOCK_ACP=1", "MOCK_ACP_POOL="+poolName)
			return StartProcessRPC(cmd, opts)
		},
	})
	defer mgr.Close()

	if _, err := mgr.Start(ctx); err != nil {
		t.Fatalf("initial Start failed: %v", err)
	}

	if err := mgr.ReloadWithProxy([]string{"HTTPS_PROXY=http://127.0.0.1:10809"}); err != nil {
		t.Fatalf("ReloadWithProxy failed: %v", err)
	}

	if _, err := mgr.Start(ctx); err != nil {
		t.Fatalf("post-reload Start failed: %v", err)
	}

	mu.Lock()
	defer mu.Unlock()
	if len(spawnedEnv) != 2 {
		t.Fatalf("expected 2 spawns across reload, got %d", len(spawnedEnv))
	}
	if len(spawnedEnv[0]) != 1 || spawnedEnv[0][0] != "HTTPS_PROXY=http://127.0.0.1:7897" {
		t.Fatalf("unexpected initial proxy env: %v", spawnedEnv[0])
	}
	if len(spawnedEnv[1]) != 1 || spawnedEnv[1][0] != "HTTPS_PROXY=http://127.0.0.1:10809" {
		t.Fatalf("unexpected reloaded proxy env: %v", spawnedEnv[1])
	}
}

func TestBuildOfficialAgyArgs(t *testing.T) {
	cases := []struct {
		pool    string
		primary string
		noTel   bool
		want    []string
	}{
		{
			pool: PoolStandard, primary: "", noTel: false,
			want: []string{"acp", "--process-per-session"},
		},
		{
			pool: PoolStandard, primary: "antigravity", noTel: false,
			want: []string{"acp", "--process-per-session", "--app-data-dir", "antigravity"},
		},
		{
			pool: PoolSandbox, primary: "antigravity", noTel: true,
			want: []string{"acp", "--process-per-session", "--sandbox", "--app-data-dir", "antigravity", "--disable-telemetry"},
		},
		{
			pool: PoolForAppDataDir("antigravity-cli"), primary: "antigravity", noTel: false,
			want: []string{"acp", "--process-per-session", "--app-data-dir", "antigravity-cli"},
		},
	}
	for _, tc := range cases {
		got := BuildOfficialAgyArgs(tc.pool, tc.primary, tc.noTel)
		if strings.Join(got, "|") != strings.Join(tc.want, "|") {
			t.Errorf("BuildOfficialAgyArgs(%q, %q, %v) = %v, want %v", tc.pool, tc.primary, tc.noTel, got, tc.want)
		}
	}
}

func TestHelperMultiPoolMockACP(t *testing.T) {
	if os.Getenv("GO_WANT_MULTI_POOL_MOCK_ACP") != "1" {
		return
	}
	pool := os.Getenv("MOCK_ACP_POOL")
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64*1024), 4*1024*1024)
	send := func(v any) {
		b, _ := json.Marshal(v)
		fmt.Fprintln(os.Stdout, string(b))
	}
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var env rpcEnvelope
		if err := json.Unmarshal([]byte(line), &env); err != nil {
			continue
		}
		switch env.Method {
		case "initialize":
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"protocolVersion": 1,
					"agentInfo":       map[string]any{"name": "MultiMock", "version": "1.5.21"},
					"agentCapabilities": map[string]any{
						"loadSession": true,
					},
				},
			})
		case "session/list":
			sessions := []map[string]any{}
			if pool == PoolStandard {
				sessions = append(sessions, map[string]any{"sessionId": "app-sess-1", "cwd": "/tmp/app", "title": "App Session"})
			} else if pool == PoolForAppDataDir("antigravity-cli") {
				sessions = append(sessions, map[string]any{"sessionId": "cli-sess-1", "cwd": "/tmp/cli", "title": "CLI Session"})
			}
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{"sessions": sessions}})
		case "session/load", "session/resume":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			// Enforce strict pool ownership just like real agy.exe!
			if (p.SessionID == "app-sess-1" && pool != PoolStandard) ||
				(p.SessionID == "cli-sess-1" && pool != PoolForAppDataDir("antigravity-cli")) {
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      env.ID,
					"error":   map[string]any{"code": -32002, "message": "Session belongs to another app data dir"},
				})
				continue
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId": p.SessionID,
					"modes":     map[string]any{"currentModeId": "default", "availableModes": []any{}},
				},
			})
		}
	}
	os.Exit(0)
}

func TestPoolManagerMultiAppDataDirDiscoveryAndRouting(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	var (
		mu      sync.Mutex
		spawned []string
	)
	mgr := NewPoolManager(ManagerOptions{
		AppDataDir:       "antigravity",
		ExtraAppDataDirs: []string{"antigravity-cli", "antigravity"}, // duplicate primary must be ignored
		ProcessFactory: func(poolName string, opts RPCOptions) (*RPCClient, error) {
			mu.Lock()
			spawned = append(spawned, poolName)
			mu.Unlock()
			cmd := exec.Command(os.Args[0], "-test.run=TestHelperMultiPoolMockACP")
			cmd.Env = append(os.Environ(), "GO_WANT_MULTI_POOL_MOCK_ACP=1", "MOCK_ACP_POOL="+poolName)
			return StartProcessRPC(cmd, opts)
		},
	})
	defer mgr.Close()

	items, err := mgr.ListSessions(ctx)
	if err != nil {
		t.Fatalf("ListSessions failed: %v", err)
	}
	if len(items) != 2 {
		t.Fatalf("expected 2 merged sessions across both pools, got %+v", items)
	}
	byID := map[string]SessionListItem{}
	for _, it := range items {
		byID[it.SessionID] = it
	}
	if byID["app-sess-1"].Pool != PoolStandard {
		t.Fatalf("expected app-sess-1 in standard pool, got %q", byID["app-sess-1"].Pool)
	}
	if byID["cli-sess-1"].Pool != PoolForAppDataDir("antigravity-cli") {
		t.Fatalf("expected cli-sess-1 in appdir:antigravity-cli pool, got %q", byID["cli-sess-1"].Pool)
	}

	// Activate both sessions via their owning pools -> both MUST succeed without -32002 cross-pool errors!
	if _, err := mgr.ActivateSession(ctx, "app-sess-1", "/tmp/app", byID["app-sess-1"].Pool, false); err != nil {
		t.Fatalf("ActivateSession app-sess-1 failed: %v", err)
	}
	if _, err := mgr.ActivateSession(ctx, "cli-sess-1", "/tmp/cli", byID["cli-sess-1"].Pool, false); err != nil {
		t.Fatalf("ActivateSession cli-sess-1 failed: %v", err)
	}
	if got := mgr.SessionPool("cli-sess-1"); got != PoolForAppDataDir("antigravity-cli") {
		t.Fatalf("expected SessionPool(cli-sess-1)=appdir:antigravity-cli, got %q", got)
	}

	// Pool matching primary AppDataDir should normalize back to standard (no duplicate pool spawned).
	mgr.RegisterSessionPool("norm-check", PoolForAppDataDir("antigravity"))
	if got := mgr.SessionPool("norm-check"); got != PoolStandard {
		t.Fatalf("expected appdir matching primary to normalize to standard, got %q", got)
	}
}

func TestBuildOfficialAgyCommandCreatesAndSetsDefaultCwd(t *testing.T) {
	defaultCwd := t.TempDir() + string(os.PathSeparator) + "nested-default-workspace"
	if _, err := os.Stat(defaultCwd); !os.IsNotExist(err) {
		t.Fatalf("expected %q not to exist before BuildOfficialAgyCommand", defaultCwd)
	}

	cmd, err := BuildOfficialAgyCommand("agy", PoolStandard, "antigravity", defaultCwd, false, []string{"FOO=bar"})
	if err != nil {
		t.Fatalf("BuildOfficialAgyCommand failed: %v", err)
	}
	if cmd.Dir != defaultCwd {
		t.Fatalf("expected cmd.Dir=%q, got %q", defaultCwd, cmd.Dir)
	}
	info, err := os.Stat(defaultCwd)
	if err != nil || !info.IsDir() {
		t.Fatalf("expected BuildOfficialAgyCommand to create defaultCwd directory %q", defaultCwd)
	}

	// Verify PoolManager forwards DefaultCwd to RPCOptions.Dir for every spawned pool.
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	var gotDirs []string
	var mu sync.Mutex
	mgr := NewPoolManager(ManagerOptions{
		DefaultCwd:       defaultCwd,
		AppDataDir:       "antigravity",
		ExtraAppDataDirs: []string{"antigravity-cli"},
		ProcessFactory: func(poolName string, opts RPCOptions) (*RPCClient, error) {
			mu.Lock()
			gotDirs = append(gotDirs, opts.Dir)
			mu.Unlock()
			c := exec.Command(os.Args[0], "-test.run=TestHelperMultiPoolMockACP")
			c.Dir = opts.Dir
			c.Env = append(os.Environ(), "GO_WANT_MULTI_POOL_MOCK_ACP=1", "MOCK_ACP_POOL="+poolName)
			return StartProcessRPC(c, opts)
		},
	})
	defer mgr.Close()

	if _, err := mgr.ListSessions(ctx); err != nil {
		t.Fatalf("ListSessions failed: %v", err)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(gotDirs) != 2 {
		t.Fatalf("expected 2 spawned pools with DefaultCwd, got %v", gotDirs)
	}
	for _, d := range gotDirs {
		if d != defaultCwd {
			t.Fatalf("expected opts.Dir=%q, got %q", defaultCwd, d)
		}
	}
}

func TestNormalizeToolCallPreservesMetaLocationsAndResult(t *testing.T) {
	rawCall, _ := json.Marshal(map[string]any{
		"sessionId": "parent-sess",
		"update": map[string]any{
			"sessionUpdate": "tool_call",
			"toolCallId":    "tc-loc-1",
			"name":          "read_file",
			"title":         "File /C:/Users/demo/.gemini/antigravity/brain/125bd3f1-9bba-45b0-993a-c83f44d072bb/desktop-light.png",
			"status":        "completed",
			"locations": []map[string]any{
				{"path": "/C:/Users/demo/.gemini/antigravity/brain/125bd3f1-9bba-45b0-993a-c83f44d072bb/desktop-light.png"},
			},
			"_meta": map[string]any{
				"antigravity": map[string]any{"worker_session_id": "125bd3f1-9bba-45b0-993a-c83f44d072bb"},
			},
			"result": map[string]any{"ok": true},
		},
	})
	norm, ok := NormalizeSessionUpdate(rawCall)
	if !ok || norm.ToolRaw == nil {
		t.Fatalf("expected normalized tool_call with ToolRaw, got %+v ok=%v", norm, ok)
	}
	if len(norm.ToolRaw.Locations) != 1 || !strings.Contains(norm.ToolRaw.Locations[0], "125bd3f1-9bba-45b0-993a-c83f44d072bb") {
		t.Fatalf("expected Locations preserved, got %+v", norm.ToolRaw.Locations)
	}
	if !strings.Contains(string(norm.ToolRaw.Meta), "worker_session_id") {
		t.Fatalf("expected _meta preserved, got %s", string(norm.ToolRaw.Meta))
	}
	if !strings.Contains(string(norm.ToolRaw.RawOutput), `"ok":true`) {
		t.Fatalf("expected result alias preserved in RawOutput, got %s", string(norm.ToolRaw.RawOutput))
	}

	rawUpd, _ := json.Marshal(map[string]any{
		"sessionId": "parent-sess",
		"update": map[string]any{
			"sessionUpdate": "tool_call_update",
			"toolCallId":    "tc-upd-1",
			"status":        "completed",
			"locations":     []string{"/C:/brain/a9be2ca0-55cb-4f49-b3c2-11950e2d12c0/verifier.png"},
			"_meta":         map[string]any{"conversation_id": "a9be2ca0-55cb-4f49-b3c2-11950e2d12c0"},
			"content": []map[string]any{
				{"type": "resource", "resource": map[string]any{"uri": "conversation://a9be2ca0-55cb-4f49-b3c2-11950e2d12c0", "text": "conversation_id: a9be2ca0-55cb-4f49-b3c2-11950e2d12c0"}},
			},
		},
	})
	normUpd, ok := NormalizeSessionUpdate(rawUpd)
	if !ok || normUpd.ToolRaw == nil {
		t.Fatalf("expected normalized tool_call_update with ToolRaw, got %+v ok=%v", normUpd, ok)
	}
	if len(normUpd.ToolRaw.Locations) != 1 || !strings.Contains(string(normUpd.ToolRaw.Meta), "a9be2ca0") || !strings.Contains(normUpd.ToolRaw.ContentText, "a9be2ca0") {
		t.Fatalf("expected tool_call_update meta/locations/resource text preserved, got %+v", normUpd.ToolRaw)
	}
}

func TestFlexibleModelAndThinkingConfigOptionMatching(t *testing.T) {
	for _, tc := range []struct {
		name string
		id   string
		cat  string
	}{
		{"thought_level", "thought_level", "thought_level"},
		{"thinking_level", "thinking_level", ""},
		{"thinking", "thinking", "thinking"},
		{"reasoning_effort", "reasoning_effort", "reasoning_effort"},
		{"thinking_budget", "thinking_budget", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			raw := map[string]json.RawMessage{
				"sessionId": json.RawMessage(`"sess-1"`),
				"configOptions": json.RawMessage(fmt.Sprintf(`[
					{"id":"model","name":"Model","category":"model","currentValue":"gemini-4-neon","options":[{"value":"gemini-4-neon","name":"Gemini 4 Neon"},{"value":"claude-opus-5-5","name":"Claude Opus 5.5"}]},
					{"id":%q,"name":"Thinking","category":%q,"currentValue":"medium","options":[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"high","name":"High"}]}
				]`, tc.id, tc.cat)),
			}
			meta := parseSessionMetaRaw(raw)
			if meta.CurrentModel != "gemini-4-neon" {
				t.Fatalf("expected model gemini-4-neon, got %q", meta.CurrentModel)
			}
			if meta.CurrentThinkingLevel != "medium" {
				t.Fatalf("expected thinking medium, got %q", meta.CurrentThinkingLevel)
			}
			if gotID := meta.ThinkingConfigID(); gotID != tc.id {
				t.Fatalf("expected ThinkingConfigID %q, got %q", tc.id, gotID)
			}
			modelOpt := meta.FindModelOption()
			if val, ok := MatchConfigOptionValue(modelOpt, "CLAUDE-OPUS-5-5"); !ok || val != "claude-opus-5-5" {
				t.Fatalf("expected case-insensitive canonical model match, got %q ok=%v", val, ok)
			}
			if _, ok := MatchConfigOptionValue(modelOpt, "nonexistent-model"); ok {
				t.Fatalf("expected nonexistent model not to match")
			}
			thinkOpt := meta.FindThinkingOption()
			if val, ok := MatchConfigOptionValue(thinkOpt, "high"); !ok || val != "high" {
				t.Fatalf("expected thinking option match 'high', got %q ok=%v", val, ok)
			}
			if _, ok := MatchConfigOptionValue(thinkOpt, "xhigh"); ok {
				t.Fatalf("expected unsupported xhigh not to match")
			}
		})
	}
}
