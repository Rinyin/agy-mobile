package server

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/fsgit"
	"agy-bridge/internal/store"
)

// TestHelperServerMockACP acts as a mock stdio `agy acp` process for end-to-end server tests.
func TestHelperServerMockACP(t *testing.T) {
	if os.Getenv("GO_WANT_SERVER_MOCK_ACP") != "1" {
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

	permResultCh := make(chan json.RawMessage, 4)
	steerArrivalCh := make(chan struct{}, 4)
	cancelCh := make(chan struct{}, 4)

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
		if err := json.Unmarshal([]byte(line), &env); err != nil {
			continue
		}

		if env.Method == "" && len(env.ID) > 0 {
			permResultCh <- env.Result
			continue
		}

		switch env.Method {
		case "session/cancel":
			select {
			case cancelCh <- struct{}{}:
			default:
			}
		case "initialize":
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"protocolVersion": 1,
					"agentInfo":       map[string]any{"name": "Mock ACP", "version": "1.5.14-test"},
					"agentCapabilities": map[string]any{
						"loadSession":        true,
						"promptCapabilities": map[string]any{"image": true, "audio": false, "embeddedContext": true},
					},
				},
			})

		case "session/list":
			listSessions := []map[string]any{}
			if cliDir := os.Getenv("MOCK_CLI_WORKSPACE"); cliDir != "" {
				listSessions = append(listSessions, map[string]any{
					"sessionId": "sess-cli-hist-1",
					"cwd":       cliDir,
					"title":     "CLI Historical Session",
					"updatedAt": "2026-12-01T10:00:00Z",
				})
			}
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{"sessions": listSessions}})

		case "session/new":
			var p struct {
				Cwd string `json:"cwd"`
			}
			_ = json.Unmarshal(env.Params, &p)
			sid := "sess-e2e-1"
			if strings.HasSuffix(p.Cwd, "workspace") {
				sid = "sess-cli-" + fmt.Sprintf("%d", time.Now().UnixNano())
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId": sid,
					"modes": map[string]any{
						"currentModeId":  "default",
						"availableModes": []map[string]any{{"id": "default", "name": "Default"}, {"id": "plan", "name": "Plan"}},
					},
					"configOptions": []map[string]any{
						{"id": "model", "name": "Model", "category": "model", "currentValue": "gemini-4-neon", "options": []map[string]any{{"value": "gemini-4-neon", "name": "Gemini 4 Neon"}}},
						{"id": "thought_level", "name": "Thinking Level", "category": "thought_level", "currentValue": "high", "options": []map[string]any{{"value": "low", "name": "Low"}, {"value": "high", "name": "High"}}},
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

		case "session/load":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			if p.SessionID == "tc-missing-in-acp" {
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      env.ID,
					"error": map[string]any{
						"code":    -32002,
						"message": "Session not found: " + p.SessionID,
					},
				})
				continue
			}
			if p.SessionID == "hist-swarm-idle-1" {
				// Mirror real agy acp session/load replay of a historical Swarm session (no rawOutput on kind:"other" tools).
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "tool_call",
							"toolCallId":    "tc-hist-title",
							"name":          "swarm",
							"title":         "Run swarm",
							"status":        "completed",
							"rawInput":      map[string]any{"action": "title", "title": "Historical Swarm"},
						},
					},
				})
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "tool_call",
							"toolCallId":    "tc-hist-add-mon",
							"name":          "swarm",
							"title":         "Run swarm",
							"status":        "completed",
							"rawInput":      map[string]any{"action": "add", "name": "monitor", "brief": "Watch swarm"},
						},
					},
				})
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "tool_call",
							"toolCallId":    "tc-hist-add-w1",
							"name":          "swarm",
							"title":         "Run swarm",
							"status":        "completed",
							"rawInput":      map[string]any{"action": "add", "name": "worker-1", "brief": "Do work"},
						},
					},
				})
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "tool_call",
							"toolCallId":    "tc-hist-kill-w1",
							"name":          "swarm",
							"title":         "Run swarm",
							"status":        "completed",
							"rawInput":      map[string]any{"action": "kill", "name": "worker-1"},
						},
					},
				})
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "tool_call",
							"toolCallId":    "tc-hist-sub",
							"name":          "invoke_subagent",
							"title":         "Run invoke_subagent",
							"status":        "running",
							"rawInput":      map[string]any{"name": "auditor", "prompt": "Audit"},
						},
					},
				})
			}
			// Replay historical user_message_chunk and agent_message_chunk during session/load.
			send(map[string]any{
				"jsonrpc": "2.0",
				"method":  "session/update",
				"params": map[string]any{
					"sessionId": p.SessionID,
					"update": map[string]any{
						"sessionUpdate": "user_message_chunk",
						"content":       map[string]any{"type": "text", "text": "replayed user question"},
					},
				},
			})
			if strings.HasPrefix(p.SessionID, "child-") {
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "agent_thought_chunk",
							"content":       map[string]any{"type": "text", "text": "replayed child thought"},
						},
					},
				})
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "tool_call",
							"toolCallId":    "tc-child-read",
							"name":          "read_file",
							"title":         "Read hello.go",
							"status":        "completed",
							"rawInput":      map[string]any{"Path": "hello.go"},
						},
					},
				})
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"method":  "session/update",
				"params": map[string]any{
					"sessionId": p.SessionID,
					"update": map[string]any{
						"sessionUpdate": "agent_message_chunk",
						"content":       map[string]any{"type": "text", "text": "replayed agent answer"},
					},
				},
			})
			cfgOpts := []map[string]any{}
			if strings.HasPrefix(p.SessionID, "child-") {
				cfgOpts = []map[string]any{
					{"id": "model", "name": "Model", "category": "model", "currentValue": "gemini-4-neon", "options": []map[string]any{{"value": "gemini-4-neon", "name": "Gemini 4 Neon"}}},
					{"id": "thought_level", "name": "Thinking Level", "category": "thought_level", "currentValue": "high", "options": []map[string]any{{"value": "high", "name": "High"}}},
				}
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
					"configOptions": cfgOpts,
				},
			})

		case "session/resume":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			if p.SessionID == "tc-missing-in-acp" {
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      env.ID,
					"error": map[string]any{
						"code":    -32002,
						"message": "Session not found: " + p.SessionID,
					},
				})
				continue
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
				},
			})

		case "session/set_config_option":
			var p struct {
				ConfigID string `json:"configId"`
				Value    string `json:"value"`
			}
			_ = json.Unmarshal(env.Params, &p)
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"configOptions": []map[string]any{
						{"id": "model", "name": "Model", "category": "model", "currentValue": "gemini-4-neon", "options": []map[string]any{}},
						{"id": "thought_level", "name": "Thinking Level", "category": "thought_level", "currentValue": p.Value, "options": []map[string]any{}},
					},
				},
			})

		case "session/set_mode":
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
			case strings.Contains(text, "[slow-steer]"):
				go func() {
					// Wait for concurrent [steer-now] prompt, then resolve early WITHOUT usage (mirrors agy acp v1.5.21).
					select {
					case <-steerArrivalCh:
					case <-time.After(3 * time.Second):
					}
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "end_turn"},
					})
				}()

			case strings.Contains(text, "[steer-now]"):
				select {
				case steerArrivalCh <- struct{}{}:
				default:
				}
				go func() {
					time.Sleep(120 * time.Millisecond)
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "steered-ok"}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result": map[string]any{
							"stopReason": "end_turn",
							"usage":      map[string]any{"inputTokens": 200, "outputTokens": 50, "totalTokens": 250},
						},
					})
				}()

			case strings.Contains(text, "[slow-queue]"):
				go func() {
					time.Sleep(180 * time.Millisecond)
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "first-done"}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "end_turn"},
					})
				}()

			case strings.Contains(text, "[queued-followup]"):
				go func() {
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "queued-done"}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "end_turn"},
					})
				}()

			case strings.Contains(text, "[slow-interrupt]"):
				go func() {
					select {
					case <-cancelCh:
					case <-time.After(5 * time.Second):
					}
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "cancelled"},
					})
				}()

			case strings.Contains(text, "[interrupt-now]"):
				go func() {
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "interrupted-ok"}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "end_turn"},
					})
				}()

			case strings.Contains(text, "[agentviz-swarm]"):
				go func() {
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call",
								"toolCallId":    "tc-sw-title",
								"name":          "swarm",
								"title":         "Run swarm",
								"status":        "completed",
								"args":          map[string]any{"action": "title", "title": "AgyMobile Build"},
							},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call",
								"toolCallId":    "tc-sw-add",
								"name":          "swarm",
								"title":         "Run swarm",
								"status":        "completed",
								"rawInput":      map[string]any{"action": "add", "name": "worker-a", "brief": "Implement API"},
							},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call",
								"toolCallId":    "tc-plan",
								"name":          "write_file",
								"title":         "Write plan.json",
								"status":        "completed",
								"rawInput": map[string]any{
									"Path":    "/tmp/swarm/plan.json",
									"Content": `{"goal":{"title":"Ship v0.3","line":"Zero lag"},"tasks":{"worker-a":"Build backend"},"threads":[{"id":"t1","title":"Backend","goal":"Ship","tasks":["worker-a"]}]}`,
								},
							},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call_update",
								"toolCallId":    "tc-board",
								"name":          "read_board",
								"title":         "Run read_board",
								"status":        "completed",
								"rawOutput":     map[string]any{"head": 2, "messages": []map[string]any{{"seq": 2, "agent": "worker-a", "text": "@coordinator [done] ready", "time": "2026-12-02 03:00:00", "kind": "post"}}},
							},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call",
								"toolCallId":    "tc-sub-1",
								"name":          "invoke_subagent",
								"title":         "Run invoke_subagent",
								"status":        "running",
								"rawInput":      map[string]any{"name": "reviewer", "prompt": "Audit diffs"},
							},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "end_turn"},
					})
				}()

			case strings.Contains(text, "[agentviz-child-sessions]"):
				go func() {
					// Live swarm add with conversation_id in rawOutput.
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call",
								"toolCallId":    "tc-sw-add-live",
								"name":          "swarm",
								"title":         "Run swarm",
								"status":        "running",
								"rawInput":      map[string]any{"action": "add", "name": "bridge-worker", "role": "backend", "brief": "Build child activate"},
							},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call_update",
								"toolCallId":    "tc-sw-add-live",
								"name":          "swarm",
								"title":         "Run swarm",
								"status":        "completed",
								"rawOutput": map[string]any{
									"name":            "bridge-worker",
									"conversation_id": "child-swarm-uuid-1",
									"state":           "working",
									"seq":             1,
								},
							},
						},
					})
					// Live invoke_subagent with conversation_id in rawOutput.
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call",
								"toolCallId":    "tc-sub-live",
								"name":          "invoke_subagent",
								"title":         "Run invoke_subagent",
								"status":        "running",
								"rawInput":      map[string]any{"name": "reviewer", "prompt": "Inspect PR"},
							},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call_update",
								"toolCallId":    "tc-sub-live",
								"name":          "invoke_subagent",
								"title":         "Run invoke_subagent",
								"status":        "completed",
								"rawOutput": map[string]any{
									"conversation_id": "child-subagent-uuid-2",
									"status":          "completed",
								},
							},
						},
					})
					// A subagent whose ID is only a toolCallId not known to ACP (triggers -32002 rollback test).
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "tool_call",
								"toolCallId":    "tc-missing-in-acp",
								"name":          "invoke_subagent",
								"title":         "Run invoke_subagent",
								"status":        "running",
								"rawInput":      map[string]any{"name": "ephemeral", "prompt": "Pending"},
							},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result":  map[string]any{"stopReason": "end_turn"},
					})
				}()

			default:
				go func() {
					// 0. Emit context window usage_update.
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update": map[string]any{
								"sessionUpdate": "usage_update",
								"used":          11283,
								"size":          1048576,
							},
						},
					})
					// 1. Stream a message chunk.
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "part1-"}},
						},
					})
					// 2. Request high-risk shell permission.
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      77,
						"method":  "session/request_permission",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"toolCall": map[string]any{
								"title":    "Run command",
								"toolName": "run_command",
								"rawInput": map[string]any{"command": "rm -rf build/"},
							},
							"options": []map[string]any{
								{"optionId": "allow_once", "name": "Allow once", "kind": "allow_once"},
								{"optionId": "reject_once", "name": "Reject", "kind": "reject_once"},
							},
						},
					})
					// Wait indefinitely for human decision.
					resRaw := <-permResultCh
					send(map[string]any{
						"jsonrpc": "2.0",
						"method":  "session/update",
						"params": map[string]any{
							"sessionId": p.SessionID,
							"update":    map[string]any{"sessionUpdate": "agent_message_chunk", "content": map[string]any{"type": "text", "text": "resolved:" + string(resRaw)}},
						},
					})
					send(map[string]any{
						"jsonrpc": "2.0",
						"id":      reqID,
						"result": map[string]any{
							"stopReason": "end_turn",
							"usage": map[string]any{
								"inputTokens":       11250,
								"outputTokens":      33,
								"cachedReadTokens":  0,
								"cachedWriteTokens": 0,
								"thoughtTokens":     31,
								"totalTokens":       11283,
							},
						},
					})
				}()
			}

		case "session/close":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})
		}
	}
	os.Exit(0)
}

func setupTestServer(t *testing.T) (*httptest.Server, *Server, string, string) {
	t.Helper()
	tmp := t.TempDir()
	projDir := filepath.Join(tmp, "repo")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(projDir, "hello.go"), []byte("package main\nfunc main() {}\n"), 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(projDir, "bin.dat"), []byte{0x00, 0x01, 0x02, 0xff}, 0644); err != nil {
		t.Fatal(err)
	}

	// Create outside file + malicious symlink (or Windows NTFS directory junction) inside project pointing outside.
	outsideDir := filepath.Join(tmp, "outside_dir")
	_ = os.MkdirAll(outsideDir, 0755)
	outsideSecret := filepath.Join(outsideDir, "outside.txt")
	_ = os.WriteFile(outsideSecret, []byte("secret"), 0600)
	if err := os.Symlink(outsideSecret, filepath.Join(projDir, "evil_link")); err != nil {
		// On Windows without Developer Mode, create an NTFS directory junction pointing outside instead.
		_ = exec.Command("cmd", "/c", "mklink", "/J", filepath.Join(projDir, "evil_link_dir"), outsideDir).Run()
	}

	// Init real git repo in projDir.
	gitRun := func(args ...string) {
		cmd := exec.Command("git", args...)
		cmd.Dir = projDir
		cmd.Env = append(os.Environ(),
			"GIT_AUTHOR_NAME=Tester", "GIT_AUTHOR_EMAIL=t@example.com",
			"GIT_COMMITTER_NAME=Tester", "GIT_COMMITTER_EMAIL=t@example.com",
		)
		if out, err := cmd.CombinedOutput(); err != nil {
			t.Fatalf("git %v failed: %v (%s)", args, err, string(out))
		}
	}
	gitRun("init")
	gitRun("add", "hello.go")
	gitRun("commit", "-m", "initial commit")

	rawTok, tokHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}

	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "test-bridge",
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
			{ID: "demo", Name: "Demo Repo", Path: projDir},
		},
	}

	st, err := store.Open(filepath.Join(tmp, "data", "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })

	srv := New(Options{
		Config: cfg,
		Store:  st,
		ProcessFactory: func(pool string, opts acp.RPCOptions) (*acp.RPCClient, error) {
			cmd := exec.Command(os.Args[0], "-test.run=TestHelperServerMockACP")
			cmd.Env = append(os.Environ(),
				"GO_WANT_SERVER_MOCK_ACP=1",
				"MOCK_CLI_WORKSPACE="+cfg.DefaultWorkspaceDir(),
			)
			return acp.StartProcessRPC(cmd, opts)
		},
	})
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

func doReq(t *testing.T, method, url, token string, body io.Reader, contentType string) *http.Response {
	t.Helper()
	req, err := http.NewRequest(method, url, body)
	if err != nil {
		t.Fatal(err)
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	client := &http.Client{Timeout: 15 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		t.Fatalf("%s %s failed: %v", method, url, err)
	}
	return resp
}

func TestProjectFilesContract(t *testing.T) {
	ts, srv, token, root := setupTestServer(t)
	if err := os.Mkdir(filepath.Join(root, "src"), 0755); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"src/A.go", "src/z.txt"} {
		if err := os.WriteFile(filepath.Join(root, filepath.FromSlash(name)), []byte("text\n"), 0644); err != nil {
			t.Fatal(err)
		}
	}
	for _, tc := range []struct {
		name, project, query, path string
		status, total              int
		files                      []string
		truncated                  bool
	}{
		{name: "default", project: "demo", status: 200, total: 4, files: []string{"bin.dat", "hello.go", "src/A.go", "src/z.txt"}},
		{name: "query", project: "demo", query: "q=.GO", status: 200, total: 2, files: []string{"hello.go", "src/A.go"}},
		{name: "limit", project: "demo", query: "limit=1", status: 200, total: 4, files: []string{"bin.dat"}, truncated: true},
		{name: "clamped limit", project: "demo", query: "limit=3000", status: 200, total: 4, files: []string{"bin.dat", "hello.go", "src/A.go", "src/z.txt"}},
		{name: "subdirectory", project: "demo", query: "path=src/../src", path: "src", status: 200, total: 2, files: []string{"src/A.go", "src/z.txt"}},
		{name: "empty result", project: "demo", query: "q=absent", status: 200, files: []string{}},
		{name: "invalid limit", project: "demo", query: "limit=x", status: 400},
		{name: "zero limit", project: "demo", query: "limit=0", status: 400},
		{name: "negative limit", project: "demo", query: "limit=-1", status: 400},
		{name: "empty limit", project: "demo", query: "limit=", status: 400},
		{name: "missing path", project: "demo", query: "path=absent", status: 404},
		{name: "not directory", project: "demo", query: "path=hello.go", status: 400},
		{name: "escape", project: "demo", query: "path=..", status: 403},
		{name: "credentials", project: "demo", query: "path=.gemini.", status: 403},
		{name: "missing project", project: "absent", status: 404},
	} {
		t.Run(tc.name, func(t *testing.T) {
			resp := doReq(t, "GET", ts.URL+"/api/v1/projects/"+tc.project+"/files?"+tc.query, token, nil, "")
			defer resp.Body.Close()
			if resp.StatusCode != tc.status {
				body, _ := io.ReadAll(resp.Body)
				t.Fatalf("status %d, want %d: %s", resp.StatusCode, tc.status, body)
			}
			if tc.status != http.StatusOK {
				return
			}
			var got struct {
				ProjectID string              `json:"project_id"`
				Path      string              `json:"path"`
				Files     []fsgit.IndexedFile `json:"files"`
				Total     int                 `json:"total"`
				Truncated bool                `json:"truncated"`
			}
			if err := json.NewDecoder(resp.Body).Decode(&got); err != nil {
				t.Fatal(err)
			}
			paths := make([]string, 0, len(got.Files))
			for _, file := range got.Files {
				paths = append(paths, file.Path)
			}
			if got.ProjectID != "demo" || got.Path != tc.path || got.Total != tc.total || got.Truncated != tc.truncated || got.Files == nil || !reflect.DeepEqual(paths, tc.files) {
				t.Fatalf("unexpected index: %+v, paths %v", got, paths)
			}
		})
	}
	ctx, cancel := context.WithDeadline(context.Background(), time.Now().Add(-time.Second))
	defer cancel()
	req := httptest.NewRequest("GET", "/api/v1/projects/demo/files", nil).WithContext(ctx)
	req.Header.Set("Authorization", "Bearer "+token)
	rec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec, req)
	var timedOut apiErrorEnvelope
	if err := json.Unmarshal(rec.Body.Bytes(), &timedOut); err != nil {
		t.Fatal(err)
	}
	if rec.Code != http.StatusGatewayTimeout || timedOut.Error.Code != CodeInternalError || timedOut.Error.Message != "file index timed out" {
		t.Fatalf("timeout response: %d %s", rec.Code, rec.Body)
	}
}

func TestProjectGitShowContract(t *testing.T) {
	ts, _, token, root := setupTestServer(t)
	ctx, cancel := context.WithTimeout(context.Background(), fsgit.DefaultGitTimeout)
	defer cancel()
	commits, err := fsgit.GitLog(ctx, root, 1)
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name, hash string
		status     int
	}{
		{"commit", commits[0].Hash, 200},
		{"flag", "--stat", 400},
		{"path injection", "HEAD:../.gemini", 400},
		{"empty", "", 400},
		{"unknown commit", strings.Repeat("f", 40), 404},
	} {
		t.Run(tc.name, func(t *testing.T) {
			resp := doReq(t, "GET", ts.URL+"/api/v1/projects/demo/git/show?hash="+url.QueryEscape(tc.hash), token, nil, "")
			defer resp.Body.Close()
			if resp.StatusCode != tc.status {
				body, _ := io.ReadAll(resp.Body)
				t.Fatalf("status %d, want %d: %s", resp.StatusCode, tc.status, body)
			}
			if tc.status == http.StatusOK {
				var got fsgit.GitShowResult
				if err := json.NewDecoder(resp.Body).Decode(&got); err != nil {
					t.Fatal(err)
				}
				if got.Hash != commits[0].Hash || got.ShortHash == "" || got.Author != "Tester" || got.Email != "t@example.com" || got.Date == "" || got.Subject != "initial commit" || got.Message != got.Subject || !strings.Contains(got.Stat, "hello.go") || !strings.Contains(got.Diff, "diff --git a/hello.go b/hello.go") || got.Truncated {
					t.Fatalf("unexpected show: %+v", got)
				}
			} else {
				var got apiErrorEnvelope
				if err := json.NewDecoder(resp.Body).Decode(&got); err != nil {
					t.Fatal(err)
				}
				want := CodeBadRequest
				if tc.status == 404 {
					want = CodeNotFound
				}
				if got.Error.Code != want {
					t.Fatalf("error code %s, want %s", got.Error.Code, want)
				}
			}
		})
	}
}

func TestPatchSessionMetadataContract(t *testing.T) {
	ts, srv, token, root := setupTestServer(t)
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	const id = "metadata-session"
	if err := srv.store.UpsertSession(ctx, store.Session{SessionID: id, ProjectID: "demo", Cwd: root, Title: "Original"}); err != nil {
		t.Fatal(err)
	}
	peer := dialLifecyclePeer(t, ctx, ts.URL, token, "")
	readLifecyclePeerSnapshot(t, ctx, peer)
	for _, tc := range []struct {
		name, sessionID, body string
		status                int
	}{
		{"empty patch", id, `{}`, 400},
		{"null patch", id, `{"title":null,"pinned":null}`, 400},
		{"blank title", id, `{"title":"  "}`, 400},
		{"long title", id, `{"title":"` + strings.Repeat("界", 201) + `"}`, 400},
		{"invalid type", id, `{"pinned":"true"}`, 400},
		{"invalid json", id, `{`, 400},
		{"oversized body", id, `{"title":"` + strings.Repeat("x", 64<<10) + `"}`, 400},
		{"missing session", "absent", `{"pinned":true}`, 404},
	} {
		t.Run(tc.name, func(t *testing.T) {
			resp := doReq(t, "PATCH", ts.URL+"/api/v1/sessions/"+tc.sessionID, token, strings.NewReader(tc.body), "application/json")
			defer resp.Body.Close()
			var got apiErrorEnvelope
			if err := json.NewDecoder(resp.Body).Decode(&got); err != nil {
				t.Fatal(err)
			}
			want := CodeBadRequest
			if tc.status == 404 {
				want = CodeNotFound
			}
			if resp.StatusCode != tc.status || got.Error.Code != want {
				t.Fatalf("status %d, error %+v", resp.StatusCode, got)
			}
		})
	}
	var first store.Session
	for i, body := range []string{`{"title":"  Renamed  ","pinned":true,"archived":true}`, `{"pinned":true,"archived":true}`, `{"pinned":false,"archived":false}`} {
		resp := doReq(t, "PATCH", ts.URL+"/api/v1/sessions/"+id, token, strings.NewReader(body), "application/json")
		var got struct {
			Session store.Session `json:"session"`
		}
		err := json.NewDecoder(resp.Body).Decode(&got)
		resp.Body.Close()
		if err != nil || resp.StatusCode != http.StatusOK {
			t.Fatalf("patch %d: status %d, error %v", i, resp.StatusCode, err)
		}
		pinned := i < 2
		if got.Session.Title != "Renamed" || got.Session.Pinned != pinned || got.Session.Archived != pinned {
			t.Fatalf("patch %d: %+v", i, got.Session)
		}
		if i == 0 {
			first = got.Session
			if first.PinnedAt == "" || first.ArchivedAt == "" {
				t.Fatalf("missing metadata timestamps: %+v", first)
			}
		} else if got.Session.UpdatedAt != first.UpdatedAt || (i == 1 && (got.Session.PinnedAt != first.PinnedAt || got.Session.ArchivedAt != first.ArchivedAt)) || (i == 2 && (got.Session.PinnedAt != "" || got.Session.ArchivedAt != "")) {
			t.Fatalf("patch %d changed timestamps unexpectedly: %+v", i, got.Session)
		}
		persisted, err := srv.store.GetSession(ctx, id)
		if err == nil {
			srv.enrichSessionAttention(ctx, persisted)
		}
		if err != nil || !reflect.DeepEqual(*persisted, got.Session) {
			t.Fatalf("patch not persisted: persisted=%+v got=%+v (%v)", persisted, got.Session, err)
		}
		ev := waitForLifecyclePeerEvent(t, ctx, peer, "session.updated", id)
		var payload struct {
			Session store.Session `json:"session"`
		}
		if err := json.Unmarshal(ev.Payload, &payload); err != nil || ev.Type != "session.updated" || ev.SessionID != id || ev.Seq <= 0 || !reflect.DeepEqual(payload.Session, got.Session) {
			t.Fatalf("unexpected broadcast: %+v (%v)", ev, err)
		}
		if i == 0 {
			for _, query := range []string{"", "?include_archived=true", "?include_archived=false", "?include_archived=invalid"} {
				resp := doReq(t, "GET", ts.URL+"/api/v1/sessions"+query, token, nil, "")
				if query == "?include_archived=invalid" {
					resp.Body.Close()
					if resp.StatusCode != http.StatusBadRequest {
						t.Fatalf("invalid archive filter: %d", resp.StatusCode)
					}
					continue
				}
				var list struct {
					Sessions []store.Session `json:"sessions"`
				}
				err := json.NewDecoder(resp.Body).Decode(&list)
				resp.Body.Close()
				if err != nil || resp.StatusCode != http.StatusOK {
					t.Fatalf("list sessions: status %d (%v)", resp.StatusCode, err)
				}
				found := false
				for _, session := range list.Sessions {
					if session.SessionID == id {
						found = true
					}
				}
				if found != (query != "?include_archived=false") {
					t.Fatalf("filter %q returned session: %v", query, found)
				}
			}
		}
	}
	events, err := srv.store.ListSessionEvents(ctx, id, 0, 10)
	if err != nil || len(events) != 3 {
		t.Fatalf("metadata event persistence: %v (%v)", events, err)
	}
}

func TestSessionSearchHTTPContract(t *testing.T) {
	st, err := store.Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	ctx := context.Background()
	updatedAt := time.Date(2026, 12, 11, 6, 0, 0, 0, time.UTC)
	for i := 0; i < 60; i++ {
		if err := st.UpsertSession(ctx, store.Session{
			SessionID: fmt.Sprintf("search-%02d", i), ProjectID: "p1", Title: fmt.Sprintf("Needle %02d", i),
			Pinned: i == 0, UpdatedAt: updatedAt.Add(time.Duration(i) * time.Minute),
		}); err != nil {
			t.Fatal(err)
		}
	}
	for _, session := range []store.Session{
		{SessionID: "archived", Title: "archive-only", Archived: true},
		{SessionID: "symbols", Title: `100% snake_case folder\name`},
		{SessionID: "unicode", Title: strings.Repeat("界", 200)},
		{SessionID: "message", ProjectID: "p2", Title: "Unrelated"},
	} {
		if err := st.UpsertSession(ctx, session); err != nil {
			t.Fatal(err)
		}
	}
	messageEvent, err := st.AppendEvent(ctx, "message", "turn.started", map[string]any{"user_message": "Message-only result"})
	if err != nil {
		t.Fatal(err)
	}
	token, hash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	srv := &Server{store: st, tokenSHA256: hash, mux: http.NewServeMux(), hub: &Hub{}}
	srv.registerRoutes()
	for _, tc := range []struct {
		name, query, limit, archived, auth string
		status                             int
		count                              int
		truncated                          bool
		firstID                            string
	}{
		{name: "missing auth", query: "needle", status: http.StatusUnauthorized},
		{name: "wrong auth", query: "needle", auth: "Bearer wrong-token", status: http.StatusUnauthorized},
		{name: "invalid auth scheme", query: "needle", auth: "Basic " + token, status: http.StatusUnauthorized},
		{name: "auth before empty query", status: http.StatusUnauthorized},
		{name: "empty", auth: "Bearer " + token, status: http.StatusOK},
		{name: "whitespace", query: " \t\n\u3000", auth: "Bearer " + token, status: http.StatusOK},
		{name: "default limit and trimmed query", query: "  NeEdLe  ", auth: "Bearer " + token, status: http.StatusOK, count: 20, truncated: true, firstID: "search-00"},
		{name: "explicit limit", query: "needle", limit: "2", auth: "Bearer " + token, status: http.StatusOK, count: 2, truncated: true, firstID: "search-00"},
		{name: "max limit", query: "needle", limit: "50", auth: "Bearer " + token, status: http.StatusOK, count: 50, truncated: true, firstID: "search-00"},
		{name: "clamped limit", query: "needle", limit: "999", auth: "Bearer " + token, status: http.StatusOK, count: 50, truncated: true, firstID: "search-00"},
		{name: "no matches", query: "absent-token", auth: "Bearer " + token, status: http.StatusOK},
		{name: "archived default false", query: "archive-only", auth: "Bearer " + token, status: http.StatusOK},
		{name: "archived explicit false", query: "archive-only", archived: "false", auth: "Bearer " + token, status: http.StatusOK},
		{name: "include archived", query: "archive-only", archived: "true", auth: "Bearer " + token, status: http.StatusOK, count: 1, firstID: "archived"},
		{name: "ParseBool form", query: "archive-only", archived: "1", auth: "Bearer " + token, status: http.StatusOK, count: 1, firstID: "archived"},
		{name: "percent", query: "%", auth: "Bearer " + token, status: http.StatusOK, count: 1, firstID: "symbols"},
		{name: "underscore", query: "_", auth: "Bearer " + token, status: http.StatusOK, count: 1, firstID: "symbols"},
		{name: "backslash", query: `\`, auth: "Bearer " + token, status: http.StatusOK, count: 1, firstID: "symbols"},
		{name: "message", query: "message-only", auth: "Bearer " + token, status: http.StatusOK, count: 1, firstID: "message"},
		{name: "200 runes accepted", query: strings.Repeat("界", 200), auth: "Bearer " + token, status: http.StatusOK, count: 1, firstID: "unicode"},
		{name: "query too long", query: strings.Repeat("界", 201), auth: "Bearer " + token, status: http.StatusBadRequest},
		{name: "limit not integer", query: "needle", limit: "many", auth: "Bearer " + token, status: http.StatusBadRequest},
		{name: "fractional limit", query: "needle", limit: "1.5", auth: "Bearer " + token, status: http.StatusBadRequest},
		{name: "zero limit", query: "needle", limit: "0", auth: "Bearer " + token, status: http.StatusBadRequest},
		{name: "negative limit", query: "needle", limit: "-1", auth: "Bearer " + token, status: http.StatusBadRequest},
		{name: "overflow limit", query: "needle", limit: strings.Repeat("9", 40), auth: "Bearer " + token, status: http.StatusBadRequest},
		{name: "invalid archive flag", query: "needle", archived: "invalid", auth: "Bearer " + token, status: http.StatusBadRequest},
	} {
		t.Run(tc.name, func(t *testing.T) {
			params := url.Values{"q": {tc.query}}
			if tc.limit != "" {
				params.Set("limit", tc.limit)
			}
			if tc.archived != "" {
				params.Set("include_archived", tc.archived)
			}
			req := httptest.NewRequest(http.MethodGet, "/api/v1/sessions/search?"+params.Encode(), nil)
			if tc.auth != "" {
				req.Header.Set("Authorization", tc.auth)
			}
			resp := httptest.NewRecorder()
			srv.mux.ServeHTTP(resp, req)
			if resp.Code != tc.status {
				t.Fatalf("status=%d, want %d: %s", resp.Code, tc.status, resp.Body.String())
			}
			if tc.status != http.StatusOK {
				var got apiErrorEnvelope
				if err := json.Unmarshal(resp.Body.Bytes(), &got); err != nil {
					t.Fatal(err)
				}
				want := CodeBadRequest
				if tc.status == http.StatusUnauthorized {
					want = CodeUnauthorized
				}
				if got.Error.Code != want {
					t.Fatalf("error=%+v, want %s", got, want)
				}
				return
			}
			var got struct {
				Query     string                   `json:"query"`
				Results   []store.SessionSearchHit `json:"results"`
				Truncated bool                     `json:"truncated"`
			}
			if err := json.Unmarshal(resp.Body.Bytes(), &got); err != nil {
				t.Fatal(err)
			}
			if got.Query != strings.TrimSpace(tc.query) || got.Results == nil || len(got.Results) != tc.count || got.Truncated != tc.truncated {
				t.Fatalf("response=%+v, want %d results, truncated=%v", got, tc.count, tc.truncated)
			}
			if tc.count > 0 && got.Results[0].SessionID != tc.firstID {
				t.Fatalf("first result=%+v, want %s", got.Results[0], tc.firstID)
			}
			if tc.firstID == "search-00" {
				hit := got.Results[0]
				if hit.ProjectID != "p1" || hit.Title != "Needle 00" || hit.Archived || !hit.Pinned || hit.MatchSource != "title" ||
					hit.Seq != 0 || hit.Snippet != "Needle 00" || !hit.UpdatedAt.Equal(updatedAt) {
					t.Fatalf("title hit=%+v", hit)
				}
				var raw struct {
					Results []map[string]json.RawMessage `json:"results"`
				}
				if err := json.Unmarshal(resp.Body.Bytes(), &raw); err != nil {
					t.Fatal(err)
				}
				for _, key := range []string{"session_id", "project_id", "title", "archived", "pinned", "match_source", "seq", "snippet", "updated_at"} {
					if _, ok := raw.Results[0][key]; !ok {
						t.Fatalf("missing JSON field %q: %s", key, resp.Body.String())
					}
				}
			}
			if tc.firstID == "message" {
				hit := got.Results[0]
				if hit.MatchSource != "message" || hit.Seq != messageEvent.Seq || hit.Snippet != "Message-only result" {
					t.Fatalf("message hit=%+v", hit)
				}
			}
		})
	}
}

func TestSessionSearchEmptyWithoutStore(t *testing.T) {
	token, hash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	srv := &Server{tokenSHA256: hash, mux: http.NewServeMux(), hub: &Hub{}}
	srv.registerRoutes()
	for _, params := range []url.Values{
		{},
		{"q": {""}},
		{"q": {" \t\n\u3000 "}},
		{"q": {" "}, "limit": {"invalid"}, "include_archived": {"invalid"}},
	} {
		t.Run(params.Encode(), func(t *testing.T) {
			req := httptest.NewRequest(http.MethodGet, "/api/v1/sessions/search?"+params.Encode(), nil)
			req.Header.Set("Authorization", "Bearer "+token)
			resp := httptest.NewRecorder()
			srv.mux.ServeHTTP(resp, req)
			var got struct {
				Query     string                   `json:"query"`
				Results   []store.SessionSearchHit `json:"results"`
				Truncated bool                     `json:"truncated"`
			}
			if err := json.Unmarshal(resp.Body.Bytes(), &got); err != nil {
				t.Fatal(err)
			}
			if resp.Code != http.StatusOK || got.Query != "" || got.Results == nil || len(got.Results) != 0 || got.Truncated {
				t.Fatalf("status=%d, response=%+v", resp.Code, got)
			}
		})
	}
}

func TestWave1RoutesRequireAuthentication(t *testing.T) {
	ts, _, _, _ := setupTestServer(t)
	for _, tc := range []struct{ method, path string }{
		{"GET", "/api/v1/projects/demo/files"},
		{"GET", "/api/v1/projects/demo/git/show?hash=1234"},
		{"PATCH", "/api/v1/sessions/absent"},
	} {
		resp := doReq(t, tc.method, ts.URL+tc.path, "", strings.NewReader(`{"pinned":true}`), "application/json")
		resp.Body.Close()
		if resp.StatusCode != http.StatusUnauthorized {
			t.Fatalf("%s %s: status %d", tc.method, tc.path, resp.StatusCode)
		}
	}
}

func TestPutSystemProxyAcceptsEnv(t *testing.T) {
	ts, srv, token, _ := setupTestServer(t)
	resp := doReq(t, "PUT", ts.URL+"/api/v1/system/proxy", token, strings.NewReader(`{"mode":"env","apply_now":false}`), "application/json")
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(resp.Body)
		t.Fatalf("env mode: status %d: %s", resp.StatusCode, body)
	}
	if srv.cfg.Proxy.Mode != "env" {
		t.Fatalf("proxy mode %q", srv.cfg.Proxy.Mode)
	}
}

func TestEndToEndRESTAuthFilesGitPermissionsAndWSReplay(t *testing.T) {
	ts, _, token, projDir := setupTestServer(t)

	// 1. Auth rejection (missing & wrong token -> 401 UNAUTHORIZED).
	resp := doReq(t, "GET", ts.URL+"/api/v1/info", "", nil, "")
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", resp.StatusCode)
	}
	_ = resp.Body.Close()

	resp = doReq(t, "GET", ts.URL+"/api/v1/info", "wrong-token", nil, "")
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 with wrong token, got %d", resp.StatusCode)
	}
	_ = resp.Body.Close()

	// 2. Valid GET /api/v1/info.
	resp = doReq(t, "GET", ts.URL+"/api/v1/info", token, nil, "")
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on info, got %d", resp.StatusCode)
	}
	var info map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&info)
	_ = resp.Body.Close()
	if info["server_name"] != "test-bridge" || info["agy_ready"] != true {
		t.Fatalf("unexpected info payload: %+v", info)
	}

	// 3. Path traversal & symlink/junction escape -> 403 PATH_OUT_OF_BOUNDS.
	badPaths := []string{"../../etc/passwd"}
	if _, err := os.Lstat(filepath.Join(projDir, "evil_link")); err == nil {
		badPaths = append(badPaths, "evil_link")
	} else {
		badPaths = append(badPaths, "evil_link_dir/outside.txt")
	}
	for _, badPath := range badPaths {
		r := doReq(t, "GET", ts.URL+"/api/v1/projects/demo/file?path="+badPath, token, nil, "")
		if r.StatusCode != http.StatusForbidden {
			t.Fatalf("expected 403 for %s, got %d", badPath, r.StatusCode)
		}
		var errEnv apiErrorEnvelope
		_ = json.NewDecoder(r.Body).Decode(&errEnv)
		_ = r.Body.Close()
		if errEnv.Error.Code != CodePathOutOfBounds {
			t.Fatalf("expected PATH_OUT_OF_BOUNDS for %s, got %+v", badPath, errEnv)
		}
	}

	// 4. Valid file read, binary file detection, and git log.
	r := doReq(t, "GET", ts.URL+"/api/v1/projects/demo/file?path=hello.go", token, nil, "")
	if r.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 reading hello.go, got %d", r.StatusCode)
	}
	var fileRes map[string]any
	_ = json.NewDecoder(r.Body).Decode(&fileRes)
	_ = r.Body.Close()
	if fileRes["is_binary"] != false || !strings.Contains(fileRes["content"].(string), "package main") {
		t.Fatalf("unexpected fileRes: %+v", fileRes)
	}

	r = doReq(t, "GET", ts.URL+"/api/v1/projects/demo/file?path=bin.dat", token, nil, "")
	var binRes map[string]any
	_ = json.NewDecoder(r.Body).Decode(&binRes)
	_ = r.Body.Close()
	if binRes["is_binary"] != true {
		t.Fatalf("expected is_binary=true for bin.dat, got %+v", binRes)
	}

	r = doReq(t, "GET", ts.URL+"/api/v1/projects/demo/git/log?limit=5", token, nil, "")
	var logRes struct {
		Entries []map[string]any `json:"entries"`
	}
	_ = json.NewDecoder(r.Body).Decode(&logRes)
	_ = r.Body.Close()
	if len(logRes.Entries) != 1 || logRes.Entries[0]["message"] != "initial commit" {
		t.Fatalf("unexpected git log: %+v", logRes)
	}

	// 5. Create session + upload attachment (verify NOT created inside project git dir!).
	r = doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo","sandbox":false}`), "application/json")
	if r.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 create session, got %d", r.StatusCode)
	}
	var createRes struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(r.Body).Decode(&createRes)
	_ = r.Body.Close()
	sid := createRes.SessionID
	if sid == "" {
		t.Fatalf("empty session_id")
	}

	var mpBuf bytes.Buffer
	mw := multipart.NewWriter(&mpBuf)
	fw, _ := mw.CreateFormFile("file", "notes.txt")
	_, _ = fw.Write([]byte("attached context text"))
	_ = mw.Close()

	r = doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/attachments", token, &mpBuf, mw.FormDataContentType())
	if r.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 upload attachment, got %d", r.StatusCode)
	}
	var attRes map[string]any
	_ = json.NewDecoder(r.Body).Decode(&attRes)
	_ = r.Body.Close()
	attID := attRes["attachment_id"].(string)
	if _, err := os.Stat(filepath.Join(projDir, "notes.txt")); !os.IsNotExist(err) {
		t.Fatalf("attachment leaked into project directory!")
	}

	// 6. Send prompt -> wait for high-risk permission request -> approve idempotently -> wait turn.completed.
	promptBody := fmt.Sprintf(`{"text":"run build cleanup","attachment_ids":[%q]}`, attID)
	r = doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(promptBody), "application/json")
	if r.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 prompt, got %d", r.StatusCode)
	}
	_ = r.Body.Close()

	// Poll pending permissions until the mock ACP's high-risk shell request arrives.
	var pendingReqID string
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		pr := doReq(t, "GET", ts.URL+"/api/v1/permissions/pending", token, nil, "")
		var pList struct {
			Permissions []struct {
				ReqID     string `json:"req_id"`
				RiskLevel string `json:"risk_level"`
			} `json:"permissions"`
		}
		_ = json.NewDecoder(pr.Body).Decode(&pList)
		_ = pr.Body.Close()
		if len(pList.Permissions) > 0 {
			if pList.Permissions[0].RiskLevel != "high" {
				t.Fatalf("expected shell command classified as high risk, got %s", pList.Permissions[0].RiskLevel)
			}
			pendingReqID = pList.Permissions[0].ReqID
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if pendingReqID == "" {
		t.Fatalf("timed out waiting for pending permission")
	}

	// Respond TWICE to verify idempotency.
	for i := 0; i < 2; i++ {
		rr := doReq(t, "POST", ts.URL+"/api/v1/permissions/"+pendingReqID+"/respond", token, strings.NewReader(`{"option_id":"allow_once","source":"app"}`), "application/json")
		if rr.StatusCode != http.StatusOK {
			t.Fatalf("attempt %d: expected 200 on permission respond, got %d", i, rr.StatusCode)
		}
		_ = rr.Body.Close()
	}

	// Wait for turn.completed to land in SQLite.
	var allEvents []store.Event
	deadline = time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		er := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sid+"/events?after_seq=0&limit=100", token, nil, "")
		var evResp struct {
			Events []store.Event `json:"events"`
		}
		_ = json.NewDecoder(er.Body).Decode(&evResp)
		_ = er.Body.Close()
		allEvents = evResp.Events
		if len(allEvents) > 0 && allEvents[len(allEvents)-1].Type == "turn.completed" {
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if len(allEvents) < 5 || allEvents[len(allEvents)-1].Type != "turn.completed" {
		t.Fatalf("expected complete turn event sequence, got %+v", allEvents)
	}

	// Verify usage_update event + turn.completed usage breakdown + GET /sessions context_usage.
	var sawUsageUpdate bool
	for _, ev := range allEvents {
		if ev.Type == "session.update" {
			var p map[string]any
			_ = json.Unmarshal(ev.Payload, &p)
			if p["kind"] == "usage_update" {
				sawUsageUpdate = true
				if p["used_tokens"].(float64) != 11283 || p["context_window_size"].(float64) != float64(store.EffectiveMaxContextWindow) || p["raw_context_window_size"].(float64) != 1048576 || p["usage_percent"].(float64) != 2.15 {
					t.Fatalf("unexpected usage_update payload: %+v", p)
				}
			}
		}
	}
	if !sawUsageUpdate {
		t.Fatalf("expected session.update usage_update event in %+v", allEvents)
	}
	var completedPayload struct {
		Usage *store.ContextUsage `json:"usage"`
	}
	_ = json.Unmarshal(allEvents[len(allEvents)-1].Payload, &completedPayload)
	if completedPayload.Usage == nil || completedPayload.Usage.InputTokens != 11250 || completedPayload.Usage.ThoughtTokens != 31 || completedPayload.Usage.ContextWindowSize != store.EffectiveMaxContextWindow || completedPayload.Usage.RawContextWindowSize != 1048576 || completedPayload.Usage.UsagePercent != 2.15 {
		t.Fatalf("unexpected turn.completed usage: %+v", completedPayload.Usage)
	}

	sr := doReq(t, "GET", ts.URL+"/api/v1/sessions", token, nil, "")
	var sessList struct {
		Sessions []store.Session `json:"sessions"`
	}
	_ = json.NewDecoder(sr.Body).Decode(&sessList)
	_ = sr.Body.Close()
	if len(sessList.Sessions) == 0 || sessList.Sessions[0].ContextUsage == nil || sessList.Sessions[0].ContextUsage.UsedTokens != 11283 || sessList.Sessions[0].ContextUsage.InputTokens != 11250 {
		t.Fatalf("expected context_usage on GET /api/v1/sessions, got %+v", sessList.Sessions)
	}

	// 7. Connect WebSocket with after_seq = second event seq and verify sync.snapshot + exact catchup replay!
	afterSeq := allEvents[1].Seq
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + fmt.Sprintf("/api/v1/ws?after_seq=%d", afterSeq)
	wsCtx, wsCancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer wsCancel()
	wsConn, _, err := websocket.Dial(wsCtx, wsURL, &websocket.DialOptions{
		HTTPHeader: http.Header{"Authorization": []string{"Bearer " + token}},
	})
	if err != nil {
		t.Fatalf("websocket dial failed: %v", err)
	}
	defer wsConn.CloseNow()

	// First frame MUST be sync.snapshot with envelope seq=0 (watermark lives in payload.latest_seq).
	_, firstBytes, err := wsConn.Read(wsCtx)
	if err != nil {
		t.Fatalf("read ws snapshot failed: %v", err)
	}
	var snapEv store.Event
	_ = json.Unmarshal(firstBytes, &snapEv)
	if snapEv.Type != "sync.snapshot" {
		t.Fatalf("expected first ws frame sync.snapshot, got %s", snapEv.Type)
	}
	if snapEv.Seq != 0 {
		t.Fatalf("expected sync.snapshot envelope seq=0 so clients do not advance last_acked_seq prematurely, got %d", snapEv.Seq)
	}
	var snapPayload SyncSnapshotPayload
	if err := json.Unmarshal(snapEv.Payload, &snapPayload); err != nil {
		t.Fatalf("unmarshal sync.snapshot payload: %v", err)
	}
	if snapPayload.LatestSeq < allEvents[len(allEvents)-1].Seq {
		t.Fatalf("expected sync.snapshot payload.latest_seq >= %d, got %d", allEvents[len(allEvents)-1].Seq, snapPayload.LatestSeq)
	}
	if len(snapPayload.SessionsSummary) == 0 || snapPayload.SessionsSummary[0].ContextUsage == nil || snapPayload.SessionsSummary[0].ContextUsage.UsagePercent != 2.15 {
		t.Fatalf("expected context_usage in sync.snapshot sessions_summary, got %+v", snapPayload.SessionsSummary)
	}

	// Next frames MUST be strictly the missed events with seq > afterSeq in order.
	expectedMissed := allEvents[2:]
	for i, exp := range expectedMissed {
		_, raw, err := wsConn.Read(wsCtx)
		if err != nil {
			t.Fatalf("read replayed frame %d failed: %v", i, err)
		}
		var got store.Event
		_ = json.Unmarshal(raw, &got)
		if got.Seq != exp.Seq || got.Type != exp.Type {
			t.Fatalf("replay[%d] expected seq=%d type=%s, got seq=%d type=%s", i, exp.Seq, exp.Type, got.Seq, got.Type)
		}
	}

	// 8. Verify PATCH /config (thinking_level -> thought_level + mode), tree, git/status, git/diff, SESSION_BUSY, cancel, and delete.
	r = doReq(t, "PATCH", ts.URL+"/api/v1/sessions/"+sid+"/config", token, strings.NewReader(`{"thinking_level":"low","mode":"plan"}`), "application/json")
	if r.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on PATCH config, got %d", r.StatusCode)
	}
	var patchRes struct {
		Session       store.Session `json:"session"`
		CurrentModeID string        `json:"current_mode_id"`
	}
	_ = json.NewDecoder(r.Body).Decode(&patchRes)
	_ = r.Body.Close()
	if patchRes.CurrentModeID != "plan" || patchRes.Session.ThinkingLevel != "low" {
		t.Fatalf("unexpected patch config result: %+v", patchRes)
	}

	// Modify hello.go to verify git/status and git/diff.
	_ = os.WriteFile(filepath.Join(projDir, "hello.go"), []byte("package main\nfunc main() { println(\"hi\") }\n"), 0644)

	r = doReq(t, "GET", ts.URL+"/api/v1/projects/demo/tree?path=", token, nil, "")
	if r.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on tree, got %d", r.StatusCode)
	}
	var treeRes struct {
		Entries []map[string]any `json:"entries"`
	}
	_ = json.NewDecoder(r.Body).Decode(&treeRes)
	_ = r.Body.Close()
	if len(treeRes.Entries) < 2 {
		t.Fatalf("expected >=2 tree entries, got %+v", treeRes)
	}

	r = doReq(t, "GET", ts.URL+"/api/v1/projects/demo/git/status", token, nil, "")
	if r.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on git/status, got %d", r.StatusCode)
	}
	var gsRes struct {
		DirtyCount     int              `json:"dirty_count"`
		Unstaged       []map[string]any `json:"unstaged"`
		TotalAdditions int              `json:"total_additions"`
	}
	_ = json.NewDecoder(r.Body).Decode(&gsRes)
	_ = r.Body.Close()
	if gsRes.DirtyCount == 0 || len(gsRes.Unstaged) == 0 || gsRes.TotalAdditions == 0 {
		t.Fatalf("unexpected git status: %+v", gsRes)
	}

	r = doReq(t, "GET", ts.URL+"/api/v1/projects/demo/git/diff?path=hello.go&staged=false", token, nil, "")
	if r.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on git/diff, got %d", r.StatusCode)
	}
	var gdRes struct {
		Diff string `json:"diff"`
	}
	_ = json.NewDecoder(r.Body).Decode(&gdRes)
	_ = r.Body.Close()
	if !strings.Contains(gdRes.Diff, `println("hi")`) {
		t.Fatalf("unexpected git diff: %q", gdRes.Diff)
	}

	// Trigger a second prompt (which blocks on permission) -> second concurrent prompt MUST enqueue (202 queued=true) -> cancel queued item -> cancel active turn!
	r = doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"second turn"}`), "application/json")
	if r.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 on second prompt, got %d", r.StatusCode)
	}
	_ = r.Body.Close()

	// Wait until mock ACP emits its pending permission so session is waiting_permission.
	deadline = time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		pr := doReq(t, "GET", ts.URL+"/api/v1/permissions/pending", token, nil, "")
		var pList struct {
			Permissions []map[string]any `json:"permissions"`
		}
		_ = json.NewDecoder(pr.Body).Decode(&pList)
		_ = pr.Body.Close()
		if len(pList.Permissions) > 0 {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}

	r = doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"queued interjection","mode":"auto"}`), "application/json")
	if r.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 queued interjection while waiting_permission, got %d", r.StatusCode)
	}
	var qResp struct {
		QueueID  string `json:"queue_id"`
		Accepted bool   `json:"accepted"`
		Queued   bool   `json:"queued"`
		Position int    `json:"position"`
	}
	_ = json.NewDecoder(r.Body).Decode(&qResp)
	_ = r.Body.Close()
	if !qResp.Accepted || !qResp.Queued || qResp.QueueID == "" || qResp.Position != 1 {
		t.Fatalf("unexpected queued response: %+v", qResp)
	}

	// Verify GET /queue lists it and DELETE /queue/{queue_id} cancels it cleanly.
	rq := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sid+"/queue", token, nil, "")
	var qList struct {
		QueuedPrompts []QueuedPromptSummary `json:"queued_prompts"`
	}
	_ = json.NewDecoder(rq.Body).Decode(&qList)
	_ = rq.Body.Close()
	if len(qList.QueuedPrompts) != 1 || qList.QueuedPrompts[0].QueueID != qResp.QueueID {
		t.Fatalf("expected 1 queued prompt in GET /queue, got %+v", qList.QueuedPrompts)
	}

	rd := doReq(t, "DELETE", ts.URL+"/api/v1/sessions/"+sid+"/queue/"+qResp.QueueID, token, nil, "")
	if rd.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on DELETE queued prompt, got %d", rd.StatusCode)
	}
	_ = rd.Body.Close()

	r = doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/cancel", token, strings.NewReader(`{}`), "application/json")
	if r.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on cancel, got %d", r.StatusCode)
	}
	_ = r.Body.Close()

	// Delete session cleanly.
	r = doReq(t, "DELETE", ts.URL+"/api/v1/sessions/"+sid, token, nil, "")
	if r.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on delete session, got %d", r.StatusCode)
	}
	_ = r.Body.Close()

	r = doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sid+"/events", token, nil, "")
	if r.StatusCode != http.StatusNotFound {
		t.Fatalf("expected 404 after deleting session, got %d", r.StatusCode)
	}
	_ = r.Body.Close()
}

func TestProjectlessCLISessionAndUserMessageChunkReplay(t *testing.T) {
	ts, srv, token, _ := setupTestServer(t)

	// 1. Create projectless session with empty `{}` JSON body -> 201 OK with project_id == "" and default workspace cwd.
	r := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{}`), "application/json")
	if r.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 for projectless {}, got %d", r.StatusCode)
	}
	var c1 struct {
		Session store.Session `json:"session"`
	}
	_ = json.NewDecoder(r.Body).Decode(&c1)
	_ = r.Body.Close()
	if c1.Session.ProjectID != "" || c1.Session.Cwd != srv.cfg.DefaultWorkspaceDir() {
		t.Fatalf("unexpected projectless session: %+v", c1.Session)
	}

	// 2. Also accept explicit sentinels ("_cli", "none"), while still rejecting unknown project IDs with 404.
	for _, body := range []string{`{"project_id":"_cli"}`, `{"project_id":"none"}`} {
		rc := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(body), "application/json")
		if rc.StatusCode != http.StatusCreated {
			t.Fatalf("expected 201 for %s, got %d", body, rc.StatusCode)
		}
		_ = rc.Body.Close()
	}
	rBad := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"does-not-exist"}`), "application/json")
	if rBad.StatusCode != http.StatusNotFound {
		t.Fatalf("expected 404 for unknown project_id, got %d", rBad.StatusCode)
	}
	_ = rBad.Body.Close()

	// 3. Create one project-bound session and verify GET /sessions filtering (all vs _none vs __none__ vs demo) + CLI session/list sync.
	rp := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo"}`), "application/json")
	if rp.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 for demo session, got %d", rp.StatusCode)
	}
	_ = rp.Body.Close()

	rAll := doReq(t, "GET", ts.URL+"/api/v1/sessions?sync=true", token, nil, "")
	var allList struct {
		Sessions []store.Session `json:"sessions"`
	}
	_ = json.NewDecoder(rAll.Body).Decode(&allList)
	_ = rAll.Body.Close()
	var sawHistCLI bool
	for _, s := range allList.Sessions {
		if s.SessionID == "sess-cli-hist-1" && s.ProjectID == "" {
			sawHistCLI = true
		}
	}
	if !sawHistCLI {
		t.Fatalf("expected synced historical CLI session sess-cli-hist-1, got %+v", allList.Sessions)
	}

	for _, sentinel := range []string{"_none", "__none__"} {
		rNone := doReq(t, "GET", ts.URL+"/api/v1/sessions?project_id="+sentinel, token, nil, "")
		var noneList struct {
			Sessions []store.Session `json:"sessions"`
		}
		_ = json.NewDecoder(rNone.Body).Decode(&noneList)
		_ = rNone.Body.Close()
		if len(noneList.Sessions) < 3 {
			t.Fatalf("filter %s expected >=3 projectless sessions, got %+v", sentinel, noneList.Sessions)
		}
		for _, s := range noneList.Sessions {
			if s.ProjectID != "" {
				t.Fatalf("filter %s returned non-projectless session %+v", sentinel, s)
			}
		}
	}

	// 4. Activate historical CLI session (triggers session/load) and verify replayed user_message_chunk is persisted!
	rAct := doReq(t, "POST", ts.URL+"/api/v1/sessions/sess-cli-hist-1/activate", token, strings.NewReader(`{}`), "application/json")
	if rAct.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 activating sess-cli-hist-1, got %d", rAct.StatusCode)
	}
	_ = rAct.Body.Close()

	var sawUserChunk bool
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		rEv := doReq(t, "GET", ts.URL+"/api/v1/sessions/sess-cli-hist-1/events?after_seq=0&limit=50", token, nil, "")
		var evResp struct {
			Events []store.Event `json:"events"`
		}
		_ = json.NewDecoder(rEv.Body).Decode(&evResp)
		_ = rEv.Body.Close()
		for _, ev := range evResp.Events {
			if ev.Type == "session.update" {
				var p map[string]any
				_ = json.Unmarshal(ev.Payload, &p)
				if p["kind"] == "user_message_chunk" && p["text"] == "replayed user question" {
					sawUserChunk = true
					break
				}
			}
		}
		if sawUserChunk {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if !sawUserChunk {
		t.Fatalf("expected replayed user_message_chunk in sess-cli-hist-1 events")
	}

	// 5. Security check: fsgit project routes must still reject _none / non-whitelisted IDs.
	rTree := doReq(t, "GET", ts.URL+"/api/v1/projects/_none/tree?path=", token, nil, "")
	if rTree.StatusCode != http.StatusNotFound {
		t.Fatalf("expected 404 for /projects/_none/tree, got %d", rTree.StatusCode)
	}
	_ = rTree.Body.Close()
}

func TestMidRunInterjectionSteerQueueAndInterrupt(t *testing.T) {
	ts, _, token, _ := setupTestServer(t)

	rc := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{}`), "application/json")
	if rc.StatusCode != http.StatusCreated {
		t.Fatalf("create session failed: %d", rc.StatusCode)
	}
	var created struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(rc.Body).Decode(&created)
	_ = rc.Body.Close()
	sid := created.SessionID

	// 1. Native concurrent steer: prompt #1 resolves early without usage, prompt #2 finishes with usage -> ONLY 1 turn.completed!
	r1 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[slow-steer]","mode":"auto"}`), "application/json")
	if r1.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 for slow-steer, got %d", r1.StatusCode)
	}
	_ = r1.Body.Close()

	time.Sleep(30 * time.Millisecond)
	r2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[steer-now]","mode":"steer"}`), "application/json")
	if r2.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 for steer-now, got %d", r2.StatusCode)
	}
	var steerResp map[string]any
	_ = json.NewDecoder(r2.Body).Decode(&steerResp)
	_ = r2.Body.Close()
	if steerResp["queued"] != false || steerResp["steered"] != true {
		t.Fatalf("expected steered=true queued=false, got %+v", steerResp)
	}

	deadline := time.Now().Add(5 * time.Second)
	var completedCount int
	var gotSteeredText bool
	var lastSeq int64
	for time.Now().Before(deadline) {
		er := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sid+"/events?after_seq=0&limit=100", token, nil, "")
		var evResp struct {
			Events []store.Event `json:"events"`
		}
		_ = json.NewDecoder(er.Body).Decode(&evResp)
		_ = er.Body.Close()
		completedCount = 0
		gotSteeredText = false
		for _, ev := range evResp.Events {
			if ev.Seq > lastSeq {
				lastSeq = ev.Seq
			}
			if ev.Type == "turn.completed" {
				completedCount++
			}
			if ev.Type == "session.update" && strings.Contains(string(ev.Payload), "steered-ok") {
				gotSteeredText = true
			}
		}
		if completedCount >= 1 && gotSteeredText {
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if completedCount != 1 || !gotSteeredText {
		t.Fatalf("expected exactly 1 turn.completed with steered-ok, got completed=%d text=%v", completedCount, gotSteeredText)
	}

	// 2. Explicit FIFO queue mode -> auto-dequeues after first turn finishes!
	rq1 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[slow-queue]","mode":"auto"}`), "application/json")
	if rq1.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 slow-queue, got %d", rq1.StatusCode)
	}
	_ = rq1.Body.Close()

	rq2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[queued-followup]","mode":"queue"}`), "application/json")
	if rq2.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 queued-followup, got %d", rq2.StatusCode)
	}
	var qResp map[string]any
	_ = json.NewDecoder(rq2.Body).Decode(&qResp)
	_ = rq2.Body.Close()
	if qResp["queued"] != true || qResp["position"].(float64) != 1 {
		t.Fatalf("expected queued=true position=1, got %+v", qResp)
	}

	var sawDequeued, sawQueuedDone bool
	deadline = time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		er := doReq(t, "GET", fmt.Sprintf("%s/api/v1/sessions/%s/events?after_seq=%d&limit=100", ts.URL, sid, lastSeq), token, nil, "")
		var evResp struct {
			Events []store.Event `json:"events"`
		}
		_ = json.NewDecoder(er.Body).Decode(&evResp)
		_ = er.Body.Close()
		sawDequeued = false
		sawQueuedDone = false
		for _, ev := range evResp.Events {
			if ev.Type == "turn.dequeued" {
				sawDequeued = true
			}
			if ev.Type == "session.update" && strings.Contains(string(ev.Payload), "queued-done") {
				sawQueuedDone = true
			}
		}
		if sawDequeued && sawQueuedDone {
			if len(evResp.Events) > 0 {
				lastSeq = evResp.Events[len(evResp.Events)-1].Seq
			}
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if !sawDequeued || !sawQueuedDone {
		t.Fatalf("expected turn.dequeued & queued-done, got dequeued=%v done=%v", sawDequeued, sawQueuedDone)
	}

	// 3. Interrupt mode -> cancels active slow-interrupt and completes interrupt-now!
	ri1 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[slow-interrupt]"}`), "application/json")
	if ri1.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 slow-interrupt, got %d", ri1.StatusCode)
	}
	_ = ri1.Body.Close()
	time.Sleep(30 * time.Millisecond)

	ri2 := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[interrupt-now]","mode":"interrupt"}`), "application/json")
	if ri2.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 interrupt-now, got %d", ri2.StatusCode)
	}
	_ = ri2.Body.Close()

	var sawInterruptedOK bool
	deadline = time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		er := doReq(t, "GET", fmt.Sprintf("%s/api/v1/sessions/%s/events?after_seq=%d&limit=100", ts.URL, sid, lastSeq), token, nil, "")
		var evResp struct {
			Events []store.Event `json:"events"`
		}
		_ = json.NewDecoder(er.Body).Decode(&evResp)
		_ = er.Body.Close()
		for _, ev := range evResp.Events {
			if ev.Type == "session.update" && strings.Contains(string(ev.Payload), "interrupted-ok") {
				sawInterruptedOK = true
			}
		}
		if sawInterruptedOK {
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if !sawInterruptedOK {
		t.Fatalf("expected interrupted-ok after interrupt mode")
	}
}

func TestAgentVizSwarmSubagentTracking(t *testing.T) {
	ts, _, token, _ := setupTestServer(t)

	rc := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo"}`), "application/json")
	var created struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(rc.Body).Decode(&created)
	_ = rc.Body.Close()
	sid := created.SessionID

	rp := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"[agentviz-swarm]"}`), "application/json")
	if rp.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 agentviz-swarm, got %d", rp.StatusCode)
	}
	_ = rp.Body.Close()

	// Wait for turn.completed and verify agent_activity_update event was emitted.
	var sawActivityUpdate bool
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		er := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sid+"/events?after_seq=0&limit=100", token, nil, "")
		var evResp struct {
			Events []store.Event `json:"events"`
		}
		_ = json.NewDecoder(er.Body).Decode(&evResp)
		_ = er.Body.Close()
		var done bool
		for _, ev := range evResp.Events {
			if ev.Type == "session.update" && strings.Contains(string(ev.Payload), `"agent_activity_update"`) {
				sawActivityUpdate = true
			}
			if ev.Type == "turn.completed" {
				done = true
			}
		}
		if done {
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if !sawActivityUpdate {
		t.Fatalf("expected agent_activity_update event")
	}

	// Verify GET /api/v1/sessions/{id}/activity returns populated subagents, swarm roster, plan threads, and board messages.
	ra := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sid+"/activity", token, nil, "")
	if ra.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 GET /activity, got %d", ra.StatusCode)
	}
	var actResp struct {
		Activity struct {
			Subagents []struct {
				Role   string `json:"role"`
				Status string `json:"status"`
			} `json:"subagents"`
			Swarm *struct {
				Active    bool   `json:"active"`
				Title     string `json:"title"`
				GoalTitle string `json:"goal_title"`
				Members   []struct {
					Name  string `json:"name"`
					State string `json:"state"`
					Task  string `json:"task"`
				} `json:"members"`
				Threads []struct {
					Title string `json:"title"`
				} `json:"threads"`
				Messages []struct {
					Seq   int    `json:"seq"`
					Agent string `json:"agent"`
				} `json:"messages"`
			} `json:"swarm"`
		} `json:"activity"`
		QueuedPrompts []QueuedPromptSummary `json:"queued_prompts"`
	}
	_ = json.NewDecoder(ra.Body).Decode(&actResp)
	_ = ra.Body.Close()

	// Turn completed cleanly -> idle reconciliation clears stale running/working states.
	if len(actResp.Activity.Subagents) != 1 || actResp.Activity.Subagents[0].Status != "completed" {
		t.Fatalf("expected reconciled completed subagent after turn completion, got %+v", actResp.Activity.Subagents)
	}
	if actResp.Activity.Swarm == nil || actResp.Activity.Swarm.Title != "AgyMobile Build" || actResp.Activity.Swarm.GoalTitle != "Ship v0.3" || actResp.Activity.Swarm.Active {
		t.Fatalf("expected inactive reconciled swarm after turn completion, got %+v", actResp.Activity.Swarm)
	}
	if len(actResp.Activity.Swarm.Members) == 0 || len(actResp.Activity.Swarm.Threads) != 1 || len(actResp.Activity.Swarm.Messages) == 0 {
		t.Fatalf("expected swarm members/threads/messages, got %+v", actResp.Activity.Swarm)
	}

	// Verify GET /api/v1/sessions summary counters reflect idle reconciled agentviz state.
	rs := doReq(t, "GET", ts.URL+"/api/v1/sessions", token, nil, "")
	var sList struct {
		Sessions []store.Session `json:"sessions"`
	}
	_ = json.NewDecoder(rs.Body).Decode(&sList)
	_ = rs.Body.Close()
	var found bool
	for _, s := range sList.Sessions {
		if s.SessionID == sid {
			found = true
			if s.Status != store.StatusIdle || s.SubagentCount != 1 || s.RunningSubagentCount != 0 || !s.HasSwarm || s.SwarmMemberCount < 1 || s.SwarmWorkingCount != 0 {
				t.Fatalf("unexpected session activity summary counters: %+v", s)
			}
		}
	}
	if !found {
		t.Fatalf("session %s not found in GET /sessions", sid)
	}
}

func TestDownloadAttachmentSecurityAndHeaders(t *testing.T) {
	ts, srv, token, _ := setupTestServer(t)

	// Create two sessions (A and B) to verify cross-session IDOR protection.
	createSess := func() string {
		r := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{}`), "application/json")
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
	sidA := createSess()
	sidB := createSess()

	upload := func(sid, filename, contentType string, data []byte) string {
		var mpBuf bytes.Buffer
		mw := multipart.NewWriter(&mpBuf)
		hdr := make(map[string][]string)
		hdr["Content-Disposition"] = []string{fmt.Sprintf(`form-data; name="file"; filename="%s"`, filename)}
		if contentType != "" {
			hdr["Content-Type"] = []string{contentType}
		}
		fw, err := mw.CreatePart(hdr)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = fw.Write(data)
		_ = mw.Close()

		r := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/attachments", token, &mpBuf, mw.FormDataContentType())
		if r.StatusCode != http.StatusCreated {
			body, _ := io.ReadAll(r.Body)
			t.Fatalf("upload %s failed (%d): %s", filename, r.StatusCode, string(body))
		}
		var out struct {
			AttachmentID string `json:"attachment_id"`
		}
		_ = json.NewDecoder(r.Body).Decode(&out)
		_ = r.Body.Close()
		return out.AttachmentID
	}

	// 1. Valid PNG image & UTF-8 text download -> 200 OK with security headers.
	pngBytes := []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0x00, 0x00, 0x00, 0x0d}
	imgID := upload(sidA, "photo.png", "image/png", pngBytes)
	txtBytes := []byte("hello attachment content\nline 2\n")
	txtID := upload(sidA, "notes.txt", "text/plain", txtBytes)

	rImg := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sidA+"/attachments/"+imgID, token, nil, "")
	gotImg, _ := io.ReadAll(rImg.Body)
	_ = rImg.Body.Close()
	if rImg.StatusCode != http.StatusOK || !bytes.Equal(gotImg, pngBytes) {
		t.Fatalf("expected 200 and exact png bytes, got %d len=%d", rImg.StatusCode, len(gotImg))
	}
	if rImg.Header.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("missing nosniff header: %q", rImg.Header.Get("X-Content-Type-Options"))
	}
	if rImg.Header.Get("Content-Security-Policy") != "sandbox" {
		t.Fatalf("missing CSP sandbox header: %q", rImg.Header.Get("Content-Security-Policy"))
	}
	if rImg.Header.Get("Content-Type") != "image/png" {
		t.Fatalf("expected image/png, got %q", rImg.Header.Get("Content-Type"))
	}
	if rImg.Header.Get("Cache-Control") != "private, max-age=3600" {
		t.Fatalf("unexpected Cache-Control: %q", rImg.Header.Get("Cache-Control"))
	}
	if !strings.Contains(rImg.Header.Get("Content-Disposition"), `inline; filename="photo.png"`) {
		t.Fatalf("unexpected Content-Disposition: %q", rImg.Header.Get("Content-Disposition"))
	}

	rTxt := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sidA+"/attachments/"+txtID, token, nil, "")
	gotTxt, _ := io.ReadAll(rTxt.Body)
	_ = rTxt.Body.Close()
	if rTxt.StatusCode != http.StatusOK || !bytes.Equal(gotTxt, txtBytes) {
		t.Fatalf("expected 200 and exact text bytes, got %d", rTxt.StatusCode)
	}

	// 2. Active HTML and SVG payloads must be coerced to safe non-active MIME types.
	htmlID := upload(sidA, "page.html", "text/html", []byte("<html><script>alert(1)</script></html>"))
	svgID := upload(sidA, "vec.svg", "image/svg+xml", []byte("<svg onload=alert(1)/>"))

	rHTML := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sidA+"/attachments/"+htmlID, token, nil, "")
	_ = rHTML.Body.Close()
	if rHTML.StatusCode != http.StatusOK || !strings.HasPrefix(rHTML.Header.Get("Content-Type"), "text/plain") {
		t.Fatalf("expected text/html coerced to text/plain, got %d %q", rHTML.StatusCode, rHTML.Header.Get("Content-Type"))
	}
	rSVG := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sidA+"/attachments/"+svgID, token, nil, "")
	_ = rSVG.Body.Close()
	if rSVG.StatusCode != http.StatusOK || rSVG.Header.Get("Content-Type") != "application/octet-stream" {
		t.Fatalf("expected image/svg+xml coerced to application/octet-stream, got %d %q", rSVG.StatusCode, rSVG.Header.Get("Content-Type"))
	}

	// 3. Unauthorized -> 401 UNAUTHORIZED.
	rUnauth := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sidA+"/attachments/"+imgID, "", nil, "")
	_ = rUnauth.Body.Close()
	if rUnauth.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", rUnauth.StatusCode)
	}

	// 4. Cross-session IDOR -> 404 NOT_FOUND.
	rIDOR := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sidB+"/attachments/"+imgID, token, nil, "")
	_ = rIDOR.Body.Close()
	if rIDOR.StatusCode != http.StatusNotFound {
		t.Fatalf("expected 404 on cross-session IDOR, got %d", rIDOR.StatusCode)
	}

	// 5. Expired/deleted file on disk -> 404 NOT_FOUND.
	attRec, err := srv.store.GetAttachment(context.Background(), txtID)
	if err != nil {
		t.Fatal(err)
	}
	_ = os.Remove(attRec.DiskPath)
	rGone := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sidA+"/attachments/"+txtID, token, nil, "")
	_ = rGone.Body.Close()
	if rGone.StatusCode != http.StatusNotFound {
		t.Fatalf("expected 404 when disk file expired/removed, got %d", rGone.StatusCode)
	}

	// 6. Direct path escape outside upload_dir -> 403 PATH_OUT_OF_BOUNDS.
	outsideFile := filepath.Join(t.TempDir(), "secret.txt")
	_ = os.WriteFile(outsideFile, []byte("top-secret"), 0600)
	_ = srv.store.SaveAttachment(context.Background(), store.Attachment{
		AttachmentID: "att_escape_direct",
		SessionID:    sidA,
		Kind:         "file",
		Filename:     "secret.txt",
		MimeType:     "text/plain",
		SizeBytes:    10,
		DiskPath:     outsideFile,
		CreatedAt:    time.Now().UTC(),
	})
	rEsc1 := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sidA+"/attachments/att_escape_direct", token, nil, "")
	var errEnv1 apiErrorEnvelope
	_ = json.NewDecoder(rEsc1.Body).Decode(&errEnv1)
	_ = rEsc1.Body.Close()
	if rEsc1.StatusCode != http.StatusForbidden || errEnv1.Error.Code != CodePathOutOfBounds {
		t.Fatalf("expected 403 PATH_OUT_OF_BOUNDS for direct escape, got %d %+v", rEsc1.StatusCode, errEnv1)
	}

	// 7. Symlink or Windows NTFS directory junction inside upload_dir pointing outside upload_dir -> 403 PATH_OUT_OF_BOUNDS.
	symlinkPath := filepath.Join(srv.cfg.Storage.UploadDir, "evil_att_link.txt")
	_ = os.MkdirAll(srv.cfg.Storage.UploadDir, 0700)
	if err := os.Symlink(outsideFile, symlinkPath); err != nil {
		// On Windows without Developer Mode, create an NTFS directory junction inside upload_dir pointing outside.
		juncDir := filepath.Join(srv.cfg.Storage.UploadDir, "evil_att_junc")
		if jErr := exec.Command("cmd", "/c", "mklink", "/J", juncDir, filepath.Dir(outsideFile)).Run(); jErr != nil {
			t.Fatalf("failed to create symlink (%v) or junction (%v)", err, jErr)
		}
		symlinkPath = filepath.Join(juncDir, filepath.Base(outsideFile))
	}
	_ = srv.store.SaveAttachment(context.Background(), store.Attachment{
		AttachmentID: "att_escape_symlink",
		SessionID:    sidA,
		Kind:         "file",
		Filename:     "evil.txt",
		MimeType:     "text/plain",
		SizeBytes:    10,
		DiskPath:     symlinkPath,
		CreatedAt:    time.Now().UTC(),
	})
	rEsc2 := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sidA+"/attachments/att_escape_symlink", token, nil, "")
	var errEnv2 apiErrorEnvelope
	_ = json.NewDecoder(rEsc2.Body).Decode(&errEnv2)
	_ = rEsc2.Body.Close()
	if rEsc2.StatusCode != http.StatusForbidden || errEnv2.Error.Code != CodePathOutOfBounds {
		t.Fatalf("expected 403 PATH_OUT_OF_BOUNDS for symlink escape, got %d %+v", rEsc2.StatusCode, errEnv2)
	}
}

func TestActivateChildSubagentAndSwarmSession(t *testing.T) {
	ts, srv, token, projDir := setupTestServer(t)

	// 1. Create parent session in project "demo".
	rc := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo","title":"Main Swarm"}`), "application/json")
	if rc.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 create parent session, got %d", rc.StatusCode)
	}
	var created struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(rc.Body).Decode(&created)
	_ = rc.Body.Close()
	parentID := created.SessionID

	// 2. Run prompt that emits live Swarm worker + subagent with conversation_ids.
	rp := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+parentID+"/prompt", token, strings.NewReader(`{"text":"[agentviz-child-sessions]"}`), "application/json")
	if rp.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 agentviz-child-sessions, got %d", rp.StatusCode)
	}
	_ = rp.Body.Close()

	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		er := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+parentID+"/events?after_seq=0&limit=100", token, nil, "")
		var evResp struct {
			Events []store.Event `json:"events"`
		}
		_ = json.NewDecoder(er.Body).Decode(&evResp)
		_ = er.Body.Close()
		done := false
		for _, ev := range evResp.Events {
			if ev.Type == "turn.completed" {
				done = true
				break
			}
		}
		if done {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}

	// Verify activity endpoint captured SwarmMember.ConversationID and SubagentInfo.ID.
	ra := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+parentID+"/activity", token, nil, "")
	if ra.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 GET /activity, got %d", ra.StatusCode)
	}
	var actResp struct {
		Activity struct {
			Subagents []struct {
				ID   string `json:"id"`
				Role string `json:"role"`
			} `json:"subagents"`
			Swarm *struct {
				Members []struct {
					Name           string `json:"name"`
					ConversationID string `json:"conversation_id"`
				} `json:"members"`
			} `json:"swarm"`
		} `json:"activity"`
	}
	_ = json.NewDecoder(ra.Body).Decode(&actResp)
	_ = ra.Body.Close()
	if actResp.Activity.Swarm == nil || len(actResp.Activity.Swarm.Members) != 1 || actResp.Activity.Swarm.Members[0].ConversationID != "child-swarm-uuid-1" {
		t.Fatalf("expected swarm member with conversation_id=child-swarm-uuid-1, got %+v", actResp.Activity.Swarm)
	}

	// 3. Forged / unrelated child_id with valid parent_session_id MUST return 404 NOT_FOUND.
	rForged := doReq(
		t,
		"POST",
		ts.URL+"/api/v1/sessions/forged-child-999/activate",
		token,
		strings.NewReader(fmt.Sprintf(`{"parent_session_id":%q,"title":"Evil"}`, parentID)),
		"application/json",
	)
	var forgedErr apiErrorEnvelope
	_ = json.NewDecoder(rForged.Body).Decode(&forgedErr)
	_ = rForged.Body.Close()
	if rForged.StatusCode != http.StatusNotFound || forgedErr.Error.Code != CodeNotFound {
		t.Fatalf("expected 404 NOT_FOUND for forged child_id, got %d %+v", rForged.StatusCode, forgedErr)
	}
	if _, err := srv.store.GetSession(context.Background(), "forged-child-999"); err == nil {
		t.Fatalf("forged child session should NOT have been persisted in SQLite")
	}

	// 4. Unknown parent_session_id MUST return 404 NOT_FOUND.
	rBadParent := doReq(
		t,
		"POST",
		ts.URL+"/api/v1/sessions/child-swarm-uuid-1/activate",
		token,
		strings.NewReader(`{"parent_session_id":"nonexistent-parent","title":"Worker"}`),
		"application/json",
	)
	_ = rBadParent.Body.Close()
	if rBadParent.StatusCode != http.StatusNotFound {
		t.Fatalf("expected 404 for unknown parent_session_id, got %d", rBadParent.StatusCode)
	}

	// 5. Missing parent_session_id (empty body) for unknown session MUST stay 404 NOT_FOUND (backwards compatible).
	rNoParent := doReq(t, "POST", ts.URL+"/api/v1/sessions/child-swarm-uuid-1/activate", token, nil, "")
	_ = rNoParent.Body.Close()
	if rNoParent.StatusCode != http.StatusNotFound {
		t.Fatalf("expected 404 without parent_session_id, got %d", rNoParent.StatusCode)
	}

	// 6. Malformed JSON body MUST return 400 BAD_REQUEST.
	rBadJSON := doReq(t, "POST", ts.URL+"/api/v1/sessions/child-swarm-uuid-1/activate", token, strings.NewReader(`{not-json`), "application/json")
	_ = rBadJSON.Body.Close()
	if rBadJSON.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for malformed JSON body, got %d", rBadJSON.StatusCode)
	}

	// 7. Activate genuine Swarm member child session -> upserts in SQLite, replays events via session/load, returns "session".
	rSwarmChild := doReq(
		t,
		"POST",
		ts.URL+"/api/v1/sessions/child-swarm-uuid-1/activate",
		token,
		strings.NewReader(fmt.Sprintf(`{"parent_session_id":%q,"title":"bridge-worker","role":"backend"}`, parentID)),
		"application/json",
	)
	if rSwarmChild.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rSwarmChild.Body)
		t.Fatalf("expected 200 activating swarm child session, got %d: %s", rSwarmChild.StatusCode, string(body))
	}
	var swarmActResp struct {
		Session       *store.Session     `json:"session"`
		SessionID     string             `json:"session_id"`
		ConfigOptions []acp.ConfigOption `json:"config_options"`
		Modes         []acp.ModeOption   `json:"modes"`
		CurrentModeID string             `json:"current_mode_id"`
	}
	_ = json.NewDecoder(rSwarmChild.Body).Decode(&swarmActResp)
	_ = rSwarmChild.Body.Close()

	if swarmActResp.Session == nil {
		t.Fatalf("expected non-nil session summary in activate response")
	}
	if swarmActResp.Session.SessionID != "child-swarm-uuid-1" || swarmActResp.Session.ProjectID != "demo" ||
		swarmActResp.Session.Cwd != projDir || swarmActResp.Session.Pool != store.PoolStandard ||
		swarmActResp.Session.Title != "bridge-worker" || swarmActResp.Session.Status != store.StatusIdle {
		t.Fatalf("unexpected child session metadata: %+v", swarmActResp.Session)
	}
	if swarmActResp.Session.Model != "gemini-4-neon" || swarmActResp.Session.ThinkingLevel != "high" {
		t.Fatalf("expected child config synced from session/load, got model=%q thinking=%q", swarmActResp.Session.Model, swarmActResp.Session.ThinkingLevel)
	}
	if len(swarmActResp.ConfigOptions) != 2 || len(swarmActResp.Modes) != 1 || swarmActResp.CurrentModeID != "default" {
		t.Fatalf("unexpected config_options/modes: %+v", swarmActResp)
	}

	// Verify historical events were replayed into SQLite and are readable via GET /events.
	rEv := doReq(t, "GET", ts.URL+"/api/v1/sessions/child-swarm-uuid-1/events?after_seq=0&limit=50", token, nil, "")
	if rEv.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 GET child events, got %d", rEv.StatusCode)
	}
	var childEvents struct {
		Events []store.Event `json:"events"`
	}
	_ = json.NewDecoder(rEv.Body).Decode(&childEvents)
	_ = rEv.Body.Close()

	var sawUser, sawThought, sawTool, sawAgent bool
	for _, ev := range childEvents.Events {
		p := string(ev.Payload)
		if strings.Contains(p, `"user_message_chunk"`) && strings.Contains(p, "replayed user question") {
			sawUser = true
		}
		if strings.Contains(p, `"thought_chunk"`) && strings.Contains(p, "replayed child thought") {
			sawThought = true
		}
		if strings.Contains(p, `"tool_call"`) && strings.Contains(p, "read_file") {
			sawTool = true
		}
		if strings.Contains(p, `"message_chunk"`) && strings.Contains(p, "replayed agent answer") {
			sawAgent = true
		}
	}
	if !sawUser || !sawThought || !sawTool || !sawAgent {
		t.Fatalf("expected full child event replay (user=%v thought=%v tool=%v agent=%v), got %d events",
			sawUser, sawThought, sawTool, sawAgent, len(childEvents.Events))
	}
	initialEventCount := len(childEvents.Events)

	// Re-activating existing child session with empty body MUST succeed without duplicating replayed events.
	rReactivate := doReq(t, "POST", ts.URL+"/api/v1/sessions/child-swarm-uuid-1/activate", token, nil, "")
	if rReactivate.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on empty-body re-activate, got %d", rReactivate.StatusCode)
	}
	_ = rReactivate.Body.Close()

	rEv2 := doReq(t, "GET", ts.URL+"/api/v1/sessions/child-swarm-uuid-1/events?after_seq=0&limit=50", token, nil, "")
	var childEvents2 struct {
		Events []store.Event `json:"events"`
	}
	_ = json.NewDecoder(rEv2.Body).Decode(&childEvents2)
	_ = rEv2.Body.Close()
	if len(childEvents2.Events) != initialEventCount {
		t.Fatalf("re-activating child duplicated events: before=%d after=%d", initialEventCount, len(childEvents2.Events))
	}

	// 8. Activate genuine Subagent child session without explicit title -> inherits role as title.
	rSubChild := doReq(
		t,
		"POST",
		ts.URL+"/api/v1/sessions/child-subagent-uuid-2/activate",
		token,
		strings.NewReader(fmt.Sprintf(`{"parent_session_id":%q}`, parentID)),
		"application/json",
	)
	if rSubChild.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rSubChild.Body)
		t.Fatalf("expected 200 activating subagent child session, got %d: %s", rSubChild.StatusCode, string(body))
	}
	var subActResp struct {
		Session *store.Session `json:"session"`
	}
	_ = json.NewDecoder(rSubChild.Body).Decode(&subActResp)
	_ = rSubChild.Body.Close()
	if subActResp.Session == nil || subActResp.Session.Title != "reviewer" {
		t.Fatalf("expected subagent child session with inferred title 'reviewer', got %+v", subActResp.Session)
	}

	// 9. Tracked toolCallId-only subagent rejected by ACP (-32002 Session not found) -> returns 404 and rolls back SQLite row.
	rMissingACP := doReq(
		t,
		"POST",
		ts.URL+"/api/v1/sessions/tc-missing-in-acp/activate",
		token,
		strings.NewReader(fmt.Sprintf(`{"parent_session_id":%q,"title":"ephemeral"}`, parentID)),
		"application/json",
	)
	var missingErr apiErrorEnvelope
	_ = json.NewDecoder(rMissingACP.Body).Decode(&missingErr)
	_ = rMissingACP.Body.Close()
	if rMissingACP.StatusCode != http.StatusNotFound || missingErr.Error.Code != CodeNotFound {
		t.Fatalf("expected 404 NOT_FOUND when ACP returns -32002, got %d %+v", rMissingACP.StatusCode, missingErr)
	}
	if _, err := srv.store.GetSession(context.Background(), "tc-missing-in-acp"); err == nil {
		t.Fatalf("failed child activation should have rolled back SQLite row")
	}
}

func TestIdleSwarmSessionLoadReplayReconcilesToNotRunning(t *testing.T) {
	ts, srv, token, projDir := setupTestServer(t)

	// Seed an idle historical session (0 local events so activate triggers session/load replay).
	const sid = "hist-swarm-idle-1"
	if err := srv.store.UpsertSession(context.Background(), store.Session{
		SessionID: sid,
		ProjectID: "demo",
		Cwd:       projDir,
		Pool:      store.PoolStandard,
		Title:     "Historical Swarm",
		Status:    store.StatusIdle,
	}); err != nil {
		t.Fatal(err)
	}

	// Activate triggers session/load replay of historical swarm add (monitor + killed worker) & running subagent.
	rAct := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/activate", token, nil, "")
	if rAct.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(rAct.Body)
		t.Fatalf("expected 200 activate hist-swarm-idle-1, got %d: %s", rAct.StatusCode, string(body))
	}
	var actResp struct {
		Session *store.Session `json:"session"`
	}
	_ = json.NewDecoder(rAct.Body).Decode(&actResp)
	_ = rAct.Body.Close()

	if actResp.Session == nil || actResp.Session.Status != store.StatusIdle {
		t.Fatalf("expected session status=idle after session/load replay, got %+v", actResp.Session)
	}
	if !actResp.Session.HasSwarm || actResp.Session.SwarmMemberCount != 1 || actResp.Session.SwarmWorkingCount != 0 || actResp.Session.RunningSubagentCount != 0 {
		t.Fatalf("expected reconciled idle swarm counts (working=0 running=0), got %+v", actResp.Session)
	}

	// GET /activity must report swarm.active=false, monitor=waiting, worker-1=killed, subagent=completed.
	ra := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sid+"/activity", token, nil, "")
	if ra.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 GET /activity, got %d", ra.StatusCode)
	}
	var activityOut struct {
		Activity struct {
			Subagents []struct {
				Role   string `json:"role"`
				Status string `json:"status"`
			} `json:"subagents"`
			Swarm *struct {
				Active  bool `json:"active"`
				Members []struct {
					Name  string `json:"name"`
					State string `json:"state"`
				} `json:"members"`
			} `json:"swarm"`
		} `json:"activity"`
	}
	_ = json.NewDecoder(ra.Body).Decode(&activityOut)
	_ = ra.Body.Close()

	if activityOut.Activity.Swarm == nil || activityOut.Activity.Swarm.Active {
		t.Fatalf("expected swarm.active=false on idle replayed session, got %+v", activityOut.Activity.Swarm)
	}
	states := make(map[string]string)
	for _, m := range activityOut.Activity.Swarm.Members {
		states[m.Name] = m.State
	}
	if states["monitor"] != "waiting" || states["worker-1"] != "killed" {
		t.Fatalf("expected monitor=waiting and worker-1=killed, got %+v", states)
	}
	if len(activityOut.Activity.Subagents) != 1 || activityOut.Activity.Subagents[0].Status != "completed" {
		t.Fatalf("expected subagent reconciled to completed, got %+v", activityOut.Activity.Subagents)
	}

	// GET /sessions must also confirm status=idle, swarm_working_count=0, running_subagent_count=0.
	rs := doReq(t, "GET", ts.URL+"/api/v1/sessions", token, nil, "")
	var sList struct {
		Sessions []store.Session `json:"sessions"`
	}
	_ = json.NewDecoder(rs.Body).Decode(&sList)
	_ = rs.Body.Close()
	for _, s := range sList.Sessions {
		if s.SessionID == sid {
			if s.Status != store.StatusIdle || s.SwarmWorkingCount != 0 || s.RunningSubagentCount != 0 {
				t.Fatalf("GET /sessions reported stale active state on idle swarm: %+v", s)
			}
		}
	}
}
