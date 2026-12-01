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
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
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
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{"sessions": []any{}}})

		case "session/new":
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId": "sess-e2e-1",
					"modes": map[string]any{
						"currentModeId":  "default",
						"availableModes": []map[string]any{{"id": "default", "name": "Default"}, {"id": "plan", "name": "Plan"}},
					},
					"configOptions": []map[string]any{
						{"id": "model", "name": "Model", "category": "model", "currentValue": "gemini-4-neon", "options": []map[string]any{{"value": "gemini-4-neon", "name": "Gemini 4 Neon"}}},
						{"id": "thought_level", "name": "Thinking Level", "category": "thought_level", "currentValue": "high", "options": []map[string]any{{"value": "low", "name": "Low"}, {"value": "high", "name": "High"}}},
					},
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

	// Create outside file + malicious symlink inside project pointing outside.
	outsideSecret := filepath.Join(tmp, "outside.txt")
	_ = os.WriteFile(outsideSecret, []byte("secret"), 0600)
	_ = os.Symlink(outsideSecret, filepath.Join(projDir, "evil_link"))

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
			cmd.Env = append(os.Environ(), "GO_WANT_SERVER_MOCK_ACP=1")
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

	// 3. Path traversal & symlink escape -> 403 PATH_OUT_OF_BOUNDS.
	for _, badPath := range []string{"../../etc/passwd", "evil_link"} {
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
				if p["used_tokens"].(float64) != 11283 || p["context_window_size"].(float64) != 1048576 || p["usage_percent"].(float64) != 1.08 {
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
	if completedPayload.Usage == nil || completedPayload.Usage.InputTokens != 11250 || completedPayload.Usage.ThoughtTokens != 31 || completedPayload.Usage.ContextWindowSize != 1048576 || completedPayload.Usage.UsagePercent != 1.08 {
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
	if len(snapPayload.SessionsSummary) == 0 || snapPayload.SessionsSummary[0].ContextUsage == nil || snapPayload.SessionsSummary[0].ContextUsage.UsagePercent != 1.08 {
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

	// Trigger a second prompt (which blocks on permission) -> second concurrent prompt MUST return 409 SESSION_BUSY -> then cancel!
	r = doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"second turn"}`), "application/json")
	if r.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 on second prompt, got %d", r.StatusCode)
	}
	_ = r.Body.Close()

	r = doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, strings.NewReader(`{"text":"concurrent turn"}`), "application/json")
	if r.StatusCode != http.StatusConflict {
		t.Fatalf("expected 409 SESSION_BUSY on concurrent prompt, got %d", r.StatusCode)
	}
	var busyErr apiErrorEnvelope
	_ = json.NewDecoder(r.Body).Decode(&busyErr)
	_ = r.Body.Close()
	if busyErr.Error.Code != CodeSessionBusy {
		t.Fatalf("expected SESSION_BUSY error code, got %+v", busyErr)
	}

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
