package server

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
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

// TestHelperRecentConfigMockACP simulates official `agy acp` with model-dependent thinking options
// and records every `session/set_config_option` call into MOCK_SET_CONFIG_LOG for strict ordering checks.
func TestHelperRecentConfigMockACP(t *testing.T) {
	if os.Getenv("GO_WANT_RECENT_CONFIG_MOCK_ACP") != "1" {
		return
	}

	logPath := os.Getenv("MOCK_SET_CONFIG_LOG")
	appendLog := func(entry map[string]string) {
		if logPath == "" {
			return
		}
		f, err := os.OpenFile(logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600)
		if err != nil {
			return
		}
		defer f.Close()
		b, _ := json.Marshal(entry)
		_, _ = f.Write(append(b, '\n'))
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

	type sessState struct {
		model    string
		thinking string
		mode     string
	}
	sessions := make(map[string]*sessState)
	var counter atomic.Int64

	buildConfigOptions := func(st *sessState) []map[string]any {
		opts := []map[string]any{
			{
				"id":           "model",
				"name":         "Model",
				"category":     "model",
				"type":         "select",
				"currentValue": st.model,
				"options": []map[string]any{
					{"value": "gemini-4-neon", "name": "Gemini 4 Neon"},
					{"value": "claude-opus-5-5", "name": "Claude Opus 5.5"},
					{"value": "claude-fast", "name": "Claude Fast"},
				},
			},
		}
		switch st.model {
		case "gemini-4-neon":
			opts = append(opts, map[string]any{
				"id":           "thought_level",
				"name":         "Thinking Level",
				"category":     "thought_level",
				"type":         "select",
				"currentValue": st.thinking,
				"options": []map[string]any{
					{"value": "low", "name": "Low"},
					{"value": "medium", "name": "Medium"},
					{"value": "high", "name": "High"},
					{"value": "xhigh", "name": "Extra"},
				},
			})
		case "claude-opus-5-5":
			// claude-opus-5-5 supports low/medium/high (NOT xhigh!).
			opts = append(opts, map[string]any{
				"id":           "thought_level",
				"name":         "Thinking Level",
				"category":     "thought_level",
				"type":         "select",
				"currentValue": st.thinking,
				"options": []map[string]any{
					{"value": "low", "name": "Low"},
					{"value": "medium", "name": "Medium"},
					{"value": "high", "name": "High"},
				},
			})
		case "claude-fast":
			// claude-fast has no thinking option at all.
		}
		opts = append(opts, map[string]any{
			"id":           "mode",
			"name":         "Mode",
			"category":     "mode",
			"type":         "select",
			"currentValue": st.mode,
			"options": []map[string]any{
				{"value": "default", "name": "Default"},
				{"value": "plan", "name": "Plan"},
				{"value": "auto", "name": "Auto"},
			},
		})
		return opts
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
					"agentInfo":       map[string]any{"name": "RecentConfig Mock ACP", "version": "1.5.21-test"},
					"agentCapabilities": map[string]any{
						"loadSession":        true,
						"promptCapabilities": map[string]any{"image": true, "audio": false, "embeddedContext": true},
					},
				},
			})

		case "session/list":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{"sessions": []any{}}})

		case "session/new":
			id := fmt.Sprintf("sess-rc-%d", counter.Add(1))
			st := &sessState{model: "gemini-4-neon", thinking: "high", mode: "default"}
			sessions[id] = st
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId": id,
					"modes": map[string]any{
						"currentModeId": st.mode,
						"availableModes": []map[string]any{
							{"id": "default", "name": "Default"},
							{"id": "plan", "name": "Plan"},
							{"id": "auto", "name": "Auto"},
						},
					},
					"configOptions": buildConfigOptions(st),
				},
			})

		case "session/set_config_option":
			var p struct {
				SessionID string `json:"sessionId"`
				ConfigID  string `json:"configId"`
				Value     string `json:"value"`
			}
			_ = json.Unmarshal(env.Params, &p)
			appendLog(map[string]string{
				"session_id": p.SessionID,
				"config_id":  p.ConfigID,
				"value":      p.Value,
			})
			st, ok := sessions[p.SessionID]
			if !ok {
				st = &sessState{model: "gemini-4-neon", thinking: "high", mode: "default"}
				sessions[p.SessionID] = st
			}
			switch p.ConfigID {
			case "model":
				switch p.Value {
				case "gemini-4-neon":
					st.model = p.Value
					if st.thinking == "" {
						st.thinking = "high"
					}
				case "claude-opus-5-5":
					st.model = p.Value
					// Changing to claude-opus-5-5 defaults thinking to "medium" if previous was unsupported (e.g. xhigh) or default.
					if st.thinking == "" || st.thinking == "xhigh" || st.thinking == "high" {
						st.thinking = "medium"
					}
				case "claude-fast":
					st.model = p.Value
					st.thinking = ""
				default:
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      env.ID,
						"error":   map[string]any{"code": -32602, "message": "unsupported model: " + p.Value},
					})
					continue
				}
			case "thought_level":
				if st.model == "claude-fast" || (st.model == "claude-opus-5-5" && p.Value == "xhigh") {
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      env.ID,
						"error":   map[string]any{"code": -32602, "message": "unsupported thought_level: " + p.Value},
					})
					continue
				}
				st.thinking = p.Value
			case "mode":
				st.mode = p.Value
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"configOptions": buildConfigOptions(st),
				},
			})

		case "session/set_mode":
			var p struct {
				SessionID string `json:"sessionId"`
				ModeID    string `json:"modeId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			if st, ok := sessions[p.SessionID]; ok {
				st.mode = p.ModeID
			}
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})

		case "session/close":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})
		}
	}
	os.Exit(0)
}

func TestRecentModelAndThinkingDefaultsOnNewSession(t *testing.T) {
	tmp := t.TempDir()
	projDir := filepath.Join(tmp, "proj")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}
	logPath := filepath.Join(tmp, "set-config.jsonl")

	const plainToken = "recent-config-test-token"
	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "test-recent-cfg",
			Listen:      "127.0.0.1:0",
			TokenSHA256: config.HashToken(plainToken),
		},
		Agy: config.AgyConfig{
			DefaultCwd: filepath.Join(tmp, "workspace"),
		},
		Storage: config.StorageConfig{
			DataDir:     tmp,
			UploadDir:   filepath.Join(tmp, "uploads"),
			MaxUploadMB: 10,
		},
		Projects: []config.ProjectConfig{
			{ID: "p1", Name: "proj", Path: projDir},
		},
	}

	st, err := store.Open(filepath.Join(tmp, "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	srv := New(Options{
		Config: cfg,
		Store:  st,
		ProcessFactory: func(poolName string, opts acp.RPCOptions) (*acp.RPCClient, error) {
			cmd := exec.Command(os.Args[0], "-test.run=TestHelperRecentConfigMockACP")
			cmd.Env = append(os.Environ(),
				"GO_WANT_RECENT_CONFIG_MOCK_ACP=1",
				"MOCK_SET_CONFIG_LOG="+logPath,
			)
			return acp.StartProcessRPC(cmd, opts)
		},
	})
	defer srv.Shutdown()

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatalf("StartACP: %v", err)
	}

	ts := httptest.NewServer(srv.Handler())
	defer ts.Close()

	doJSON := func(method, path string, body any) (*http.Response, map[string]any) {
		t.Helper()
		var buf bytes.Buffer
		if body != nil {
			_ = json.NewEncoder(&buf).Encode(body)
		}
		req, err := http.NewRequest(method, ts.URL+path, &buf)
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Authorization", "Bearer "+plainToken)
		req.Header.Set("Content-Type", "application/json")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var out map[string]any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		return resp, out
	}

	readSetConfigLog := func() []map[string]string {
		raw, err := os.ReadFile(logPath)
		if err != nil {
			return nil
		}
		var entries []map[string]string
		for _, line := range strings.Split(strings.TrimSpace(string(raw)), "\n") {
			if strings.TrimSpace(line) == "" {
				continue
			}
			var e map[string]string
			if json.Unmarshal([]byte(line), &e) == nil {
				entries = append(entries, e)
			}
		}
		return entries
	}
	clearSetConfigLog := func() {
		_ = os.Remove(logPath)
	}

	// 1. Fresh bridge with no persisted preference -> session 1 gets ACP default (gemini-4-neon / high) with 0 set_config_option RPCs.
	resp, body := doJSON(http.MethodPost, "/api/v1/sessions", map[string]any{"project_id": "p1"})
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("create session 1 status=%d body=%+v", resp.StatusCode, body)
	}
	sess1ID := body["session_id"].(string)
	sess1Obj := body["session"].(map[string]any)
	if sess1Obj["model"] != "gemini-4-neon" || sess1Obj["thinking_level"] != "high" {
		t.Fatalf("expected default gemini-4-neon/high, got %+v", sess1Obj)
	}
	if calls := readSetConfigLog(); len(calls) != 0 {
		t.Fatalf("expected 0 set_config_option calls on fresh bridge, got %+v", calls)
	}

	// 2. User changes model to claude-opus-5-5 and thinking_level to low via PATCH /config.
	resp, body = doJSON(http.MethodPatch, "/api/v1/sessions/"+sess1ID+"/config", map[string]any{
		"model":          "claude-opus-5-5",
		"thinking_level": "low",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("patch session 1 status=%d body=%+v", resp.StatusCode, body)
	}

	// Verify GET /api/v1/info exposes recent_config.
	resp, infoBody := doJSON(http.MethodGet, "/api/v1/info", nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /info status=%d", resp.StatusCode)
	}
	rcMap, ok := infoBody["recent_config"].(map[string]any)
	if !ok || rcMap["model"] != "claude-opus-5-5" || rcMap["thinking_level"] != "low" {
		t.Fatalf("expected info.recent_config claude-opus-5-5/low, got %+v", infoBody["recent_config"])
	}

	// 3. Mode-only PATCH must NOT overwrite persisted recent model/thinking.
	resp, _ = doJSON(http.MethodPatch, "/api/v1/sessions/"+sess1ID+"/config", map[string]any{
		"mode": "plan",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("mode-only patch failed: %d", resp.StatusCode)
	}
	if got, err := st.GetRecentModelConfig(ctx); err != nil || got.Model != "claude-opus-5-5" || got.ThinkingLevel != "low" {
		t.Fatalf("mode-only patch should not alter recent config, got %+v err=%v", got, err)
	}

	// 4. Create session 2 -> bridge MUST apply model FIRST, then thinking_level SECOND!
	clearSetConfigLog()
	resp, body = doJSON(http.MethodPost, "/api/v1/sessions", map[string]any{"project_id": "p1"})
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("create session 2 status=%d body=%+v", resp.StatusCode, body)
	}
	sess2Obj := body["session"].(map[string]any)
	if sess2Obj["model"] != "claude-opus-5-5" || sess2Obj["thinking_level"] != "low" {
		t.Fatalf("expected session 2 claude-opus-5-5/low, got %+v", sess2Obj)
	}
	calls := readSetConfigLog()
	if len(calls) != 2 {
		t.Fatalf("expected exactly 2 set_config_option calls (model then thought_level), got %+v", calls)
	}
	if calls[0]["config_id"] != "model" || calls[0]["value"] != "claude-opus-5-5" {
		t.Fatalf("expected 1st call model=claude-opus-5-5, got %+v", calls[0])
	}
	if calls[1]["config_id"] != "thought_level" || calls[1]["value"] != "low" {
		t.Fatalf("expected 2nd call thought_level=low, got %+v", calls[1])
	}

	// 5. Model-dependent thinking fallback: saved thinking is "xhigh" (valid on gemini-4-neon, INVALID on claude-opus-5-5).
	if err := st.SaveRecentModelConfig(ctx, "claude-opus-5-5", "xhigh"); err != nil {
		t.Fatal(err)
	}
	clearSetConfigLog()
	resp, body = doJSON(http.MethodPost, "/api/v1/sessions", map[string]any{"project_id": "p1"})
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("create session 3 should succeed despite unsupported thinking_level, status=%d body=%+v", resp.StatusCode, body)
	}
	sess3Obj := body["session"].(map[string]any)
	if sess3Obj["model"] != "claude-opus-5-5" || sess3Obj["thinking_level"] != "medium" {
		t.Fatalf("expected claude-opus-5-5 with ACP default medium thinking, got %+v", sess3Obj)
	}
	calls = readSetConfigLog()
	if len(calls) != 1 || calls[0]["config_id"] != "model" || calls[0]["value"] != "claude-opus-5-5" {
		t.Fatalf("expected only model call (skipping unsupported xhigh), got %+v", calls)
	}

	// 6. Deprecated model fallback: saved model is no longer offered -> skip model, still apply valid thinking_level ("low").
	if err := st.SaveRecentModelConfig(ctx, "deprecated-model-v0", "low"); err != nil {
		t.Fatal(err)
	}
	clearSetConfigLog()
	resp, body = doJSON(http.MethodPost, "/api/v1/sessions", map[string]any{"project_id": "p1"})
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("create session 4 should succeed despite deprecated model, status=%d body=%+v", resp.StatusCode, body)
	}
	sess4Obj := body["session"].(map[string]any)
	if sess4Obj["model"] != "gemini-4-neon" || sess4Obj["thinking_level"] != "low" {
		t.Fatalf("expected default gemini-4-neon + persisted thinking low, got %+v", sess4Obj)
	}
	calls = readSetConfigLog()
	if len(calls) != 1 || calls[0]["config_id"] != "thought_level" || calls[0]["value"] != "low" {
		t.Fatalf("expected only thought_level=low call, got %+v", calls)
	}

	// 7. No-op when saved preference already equals ACP default (gemini-4-neon / high) -> 0 set_config_option RPCs.
	if err := st.SaveRecentModelConfig(ctx, "gemini-4-neon", "high"); err != nil {
		t.Fatal(err)
	}
	clearSetConfigLog()
	resp, body = doJSON(http.MethodPost, "/api/v1/sessions", map[string]any{"project_id": "p1"})
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("create session 5 status=%d body=%+v", resp.StatusCode, body)
	}
	if calls := readSetConfigLog(); len(calls) != 0 {
		t.Fatalf("expected 0 set_config_option calls when defaults already match, got %+v", calls)
	}

	// 8. Model without thinking option ("claude-fast") clears stale thinking_level cleanly.
	if err := st.SaveRecentModelConfig(ctx, "claude-fast", "high"); err != nil {
		t.Fatal(err)
	}
	clearSetConfigLog()
	resp, body = doJSON(http.MethodPost, "/api/v1/sessions", map[string]any{"project_id": "p1"})
	if resp.StatusCode != http.StatusCreated {
		t.Fatalf("create session 6 status=%d body=%+v", resp.StatusCode, body)
	}
	sess6Obj := body["session"].(map[string]any)
	if sess6Obj["model"] != "claude-fast" || sess6Obj["thinking_level"] != "" {
		t.Fatalf("expected claude-fast with empty thinking_level, got %+v", sess6Obj)
	}
	calls = readSetConfigLog()
	if len(calls) != 1 || calls[0]["config_id"] != "model" || calls[0]["value"] != "claude-fast" {
		t.Fatalf("expected only model=claude-fast call, got %+v", calls)
	}
}
