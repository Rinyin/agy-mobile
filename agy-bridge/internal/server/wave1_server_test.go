package server

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
	"agy-bridge/internal/sysproxy"
)

func newWave1TestServer(t *testing.T) (*httptest.Server, *Server, *store.Store, string, string) {
	t.Helper()
	base := t.TempDir()
	projDir := filepath.Join(base, "repo")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}
	rawToken, tokenHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	disabled := false
	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "wave1-bridge",
			Listen:      "127.0.0.1:8787",
			TokenSHA256: tokenHash,
		},
		Proxy: config.ProxyConfig{
			Mode: sysproxy.ModeDirect,
		},
		Agy: config.AgyConfig{
			BinaryPath: "agy",
			DefaultCwd: filepath.Join(base, "workspace"),
			WarmPool:   config.WarmPoolConfig{Enabled: &disabled},
		},
		Storage: config.StorageConfig{
			DataDir:            filepath.Join(base, "data"),
			UploadDir:          filepath.Join(base, "uploads"),
			MaxUploadMB:        config.DefaultMaxUploadMB,
			AttachmentTTLHours: config.DefaultAttachmentTTLHours,
		},
		Projects: []config.ProjectConfig{
			{ID: "demo", Name: "Demo", Path: projDir},
		},
	}
	st, err := store.Open(filepath.Join(base, "data", "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })

	pm, err := sysproxy.NewManager(sysproxy.Config{Mode: sysproxy.ModeDirect})
	if err != nil {
		t.Fatal(err)
	}
	srv := New(Options{
		Config:       cfg,
		Store:        st,
		ProxyManager: pm,
	})
	t.Cleanup(srv.Shutdown)

	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(ts.Close)
	return ts, srv, st, rawToken, projDir
}

func wave1HTTP(t *testing.T, method, url, token, body string) (*http.Response, []byte) {
	t.Helper()
	var reader io.Reader
	if body != "" {
		reader = strings.NewReader(body)
	}
	req, err := http.NewRequest(method, url, reader)
	if err != nil {
		t.Fatal(err)
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	if body != "" {
		req.Header.Set("Content-Type", "application/json")
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	return resp, data
}

func TestAsyncACPStartingReturns503AndServesSQLite(t *testing.T) {
	ts, srv, st, token, projDir := newWave1TestServer(t)
	_ = st.UpsertSession(context.Background(), store.Session{
		SessionID: "cached-1",
		ProjectID: "demo",
		Cwd:       projDir,
		Title:     "Cached Session",
	})
	srv.acpStarting.Store(true)
	defer srv.acpStarting.Store(false)

	if resp, _ := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/health", "", ""); resp.StatusCode != http.StatusOK {
		t.Fatalf("health status = %d, want 200", resp.StatusCode)
	}
	infoResp, infoRaw := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/info", token, "")
	if infoResp.StatusCode != http.StatusOK {
		t.Fatalf("info status = %d, want 200: %s", infoResp.StatusCode, string(infoRaw))
	}
	var info map[string]any
	if err := json.Unmarshal(infoRaw, &info); err != nil {
		t.Fatal(err)
	}
	if info["agy_ready"] != false {
		t.Fatalf("expected agy_ready=false while starting, got %v", info["agy_ready"])
	}
	if info["db_epoch"] != st.DBEpoch() || st.DBEpoch() == "" {
		t.Fatalf("info db_epoch = %v, want %q", info["db_epoch"], st.DBEpoch())
	}

	if resp, _ := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/sessions", token, ""); resp.StatusCode != http.StatusOK {
		t.Fatalf("sessions status while starting = %d, want 200", resp.StatusCode)
	}

	for _, ep := range []struct {
		path string
		body string
	}{
		{"/api/v1/sessions", `{"project_id":"demo"}`},
		{"/api/v1/sessions/cached-1/prompt", `{"text":"hello"}`},
		{"/api/v1/sessions/cached-1/activate", `{}`},
		{"/api/v1/sessions/cached-1/btw", `{"question":"hi"}`},
	} {
		resp, raw := wave1HTTP(t, http.MethodPost, ts.URL+ep.path, token, ep.body)
		if resp.StatusCode != http.StatusServiceUnavailable {
			t.Fatalf("POST %s status = %d, want 503 (%s)", ep.path, resp.StatusCode, string(raw))
		}
		var payload struct {
			Error     string `json:"error"`
			Code      string `json:"code"`
			Retryable bool   `json:"retryable"`
		}
		if err := json.Unmarshal(raw, &payload); err != nil {
			t.Fatalf("decode 503 payload for %s: %v (%s)", ep.path, err, string(raw))
		}
		if payload.Code != CodeAgyStarting || !payload.Retryable || payload.Error == "" {
			t.Fatalf("POST %s unexpected 503 body: %+v", ep.path, payload)
		}
	}
}

func TestProxyRedactionPreservationAndDiagnostics(t *testing.T) {
	ts, srv, st, token, _ := newWave1TestServer(t)

	resp1, raw1 := wave1HTTP(t, http.MethodPut, ts.URL+"/api/v1/system/proxy", token,
		`{"mode":"manual","manual_url":"http://alice:supersecret@127.0.0.1:8888","manual_no_proxy":"10.*","apply_now":false}`)
	if resp1.StatusCode != http.StatusOK {
		t.Fatalf("PUT proxy status = %d: %s", resp1.StatusCode, string(raw1))
	}
	if strings.Contains(string(raw1), "supersecret") {
		t.Fatalf("PUT proxy response leaked password: %s", string(raw1))
	}
	var st1 sysproxy.Status
	if err := json.Unmarshal(raw1, &st1); err != nil {
		t.Fatal(err)
	}
	if !st1.ManualHasCredentials || st1.ManualURL != "http://alice:***@127.0.0.1:8888" {
		t.Fatalf("unexpected redacted status: %+v", st1)
	}

	// Updating manual_no_proxy while echoing back the redacted URL preserves the stored secret.
	resp2, raw2 := wave1HTTP(t, http.MethodPut, ts.URL+"/api/v1/system/proxy", token,
		`{"mode":"manual","manual_url":"http://alice:***@127.0.0.1:8888","manual_no_proxy":"10.*,192.168.*","apply_now":false}`)
	if resp2.StatusCode != http.StatusOK {
		t.Fatalf("second PUT proxy status = %d: %s", resp2.StatusCode, string(raw2))
	}
	foundRaw := false
	for _, kv := range srv.effectiveChildEnv() {
		if kv == "HTTPS_PROXY=http://alice:supersecret@127.0.0.1:8888" {
			foundRaw = true
			break
		}
	}
	if !foundRaw {
		t.Fatal("expected stored proxy password to be preserved when submitting redacted manual_url")
	}

	diagResp, diagRaw := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/diagnostics", token, "")
	if diagResp.StatusCode != http.StatusOK {
		t.Fatalf("GET diagnostics status = %d: %s", diagResp.StatusCode, string(diagRaw))
	}
	diagText := string(diagRaw)
	if strings.Contains(diagText, "supersecret") || strings.Contains(diagText, token) {
		t.Fatalf("diagnostics leaked secret: %s", diagText)
	}
	var diag map[string]any
	if err := json.Unmarshal(diagRaw, &diag); err != nil {
		t.Fatal(err)
	}
	if diag["bridge_version"] != BridgeVersion || diag["db_epoch"] != st.DBEpoch() {
		t.Fatalf("unexpected diagnostics version/epoch: %+v", diag)
	}
	for _, key := range []string{"uptime_sec", "go_version", "os", "arch", "agy_ready", "proxy", "sqlite", "ws_clients"} {
		if _, ok := diag[key]; !ok {
			t.Fatalf("diagnostics missing key %q: %s", key, diagText)
		}
	}
}

func TestReloadTokenHashClosesWebSocketWith4401(t *testing.T) {
	ts, srv, st, token, _ := newWave1TestServer(t)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	conn := dialLifecyclePeer(t, ctx, ts.URL, token, "")
	snap := readLifecyclePeerSnapshot(t, ctx, conn)
	if snap.DBEpoch != st.DBEpoch() {
		t.Fatalf("snapshot db_epoch = %q, want %q", snap.DBEpoch, st.DBEpoch())
	}

	_, newHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	go srv.ReloadTokenHash(newHash)

	_, _, readErr := conn.Read(ctx)
	if readErr == nil {
		t.Fatal("expected WebSocket connection to close after token rotation")
	}
	if code := websocket.CloseStatus(readErr); code != WSCloseTokenRotated {
		t.Fatalf("WebSocket close status = %d (%v), want %d", code, readErr, WSCloseTokenRotated)
	}
}

func TestReadCursorExportLoopbackPairingAndWorktreeValidation(t *testing.T) {
	ts, srv, st, token, projDir := newWave1TestServer(t)
	ctx := context.Background()

	sid := "sess:unsafe/id"
	_ = st.UpsertSession(ctx, store.Session{
		SessionID: sid,
		ProjectID: "demo",
		Cwd:       projDir,
		Title:     "Export Demo",
		Status:    store.StatusIdle,
	})
	_, _ = st.AppendEvent(ctx, sid, "turn.started", map[string]any{"turn_id": "t1", "user_message": "Check http://u:pw@example.com:8080"})
	_, _ = st.AppendEvent(ctx, sid, "session.update", map[string]any{"kind": "message_chunk", "text": "Hello "})
	_, _ = st.AppendEvent(ctx, sid, "session.update", map[string]any{"kind": "message_chunk", "text": "world"})
	doneEv, _ := st.AppendEvent(ctx, sid, "turn.completed", map[string]any{"turn_id": "t1", "stop_reason": "end_turn"})

	// Connect WS to verify lightweight session.read broadcast.
	wsCtx, wsCancel := context.WithTimeout(ctx, 5*time.Second)
	defer wsCancel()
	conn := dialLifecyclePeer(t, wsCtx, ts.URL, token, "")
	_ = readLifecyclePeerSnapshot(t, wsCtx, conn)

	// Mark read on a path-safe session ID.
	cleanID := "sess-read-1"
	_ = st.UpsertSession(ctx, store.Session{SessionID: cleanID, ProjectID: "demo", Cwd: projDir, Title: "Unread", Status: store.StatusIdle})
	_, _ = st.AppendEvent(ctx, cleanID, "session.update", map[string]any{"kind": "message_chunk", "text": "Done"})
	cleanDone, _ := st.AppendEvent(ctx, cleanID, "turn.completed", map[string]any{"stop_reason": "end_turn"})

	getResp, getRaw := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/sessions/"+cleanID, token, "")
	if getResp.StatusCode != http.StatusOK {
		t.Fatalf("GET session status = %d: %s", getResp.StatusCode, string(getRaw))
	}
	var gotWrap struct {
		Session store.Session `json:"session"`
	}
	_ = json.Unmarshal(getRaw, &gotWrap)
	if !gotWrap.Session.HasUnread || gotWrap.Session.AttentionState != "unread_done" || gotWrap.Session.LatestSeq != cleanDone.Seq {
		t.Fatalf("unexpected GET session attention fields: %+v", gotWrap.Session)
	}

	readResp, readRaw := wave1HTTP(t, http.MethodPost, ts.URL+"/api/v1/sessions/"+cleanID+"/read", token, `{}`)
	if readResp.StatusCode != http.StatusOK {
		t.Fatalf("POST read status = %d: %s", readResp.StatusCode, string(readRaw))
	}
	var rs store.SessionReadState
	_ = json.Unmarshal(readRaw, &rs)
	if rs.SessionID != cleanID || rs.LastReadSeq != cleanDone.Seq || rs.HasUnread || rs.AttentionState != "idle" {
		t.Fatalf("unexpected POST read response: %+v", rs)
	}
	wsEv := readLifecyclePeerEvent(t, wsCtx, conn)
	if wsEv.Type != "session.read" || wsEv.SessionID != cleanID {
		t.Fatalf("expected session.read WS broadcast, got %+v", wsEv)
	}

	// Session export: markdown, json, and invalid format 400.
	_ = st.UpsertSession(ctx, store.Session{SessionID: "exp_1", ProjectID: "demo", Cwd: projDir, Title: "Export Test", Status: store.StatusIdle})
	_, _ = st.AppendEvent(ctx, "exp_1", "turn.started", map[string]any{"user_message": "Proxy http://alice:secret@proxy:8080"})
	_, _ = st.AppendEvent(ctx, "exp_1", "session.update", map[string]any{"kind": "message_chunk", "text": "Merged "})
	_, _ = st.AppendEvent(ctx, "exp_1", "session.update", map[string]any{"kind": "message_chunk", "text": "reply"})
	mdResp, mdRaw := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/sessions/exp_1/export?format=markdown", token, "")
	if mdResp.StatusCode != http.StatusOK || !strings.Contains(mdResp.Header.Get("Content-Type"), "text/markdown") ||
		mdResp.Header.Get("Content-Disposition") != `attachment; filename="exp_1.md"` {
		t.Fatalf("unexpected markdown export headers: status=%d ct=%q cd=%q", mdResp.StatusCode, mdResp.Header.Get("Content-Type"), mdResp.Header.Get("Content-Disposition"))
	}
	if strings.Contains(string(mdRaw), "secret") || !strings.Contains(string(mdRaw), "Merged reply") {
		t.Fatalf("unexpected markdown export content: %s", string(mdRaw))
	}
	jsonResp, jsonRaw := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/sessions/exp_1/export?format=json", token, "")
	if jsonResp.StatusCode != http.StatusOK || !strings.Contains(jsonResp.Header.Get("Content-Type"), "application/json") ||
		strings.Contains(string(jsonRaw), "secret") {
		t.Fatalf("unexpected json export: status=%d ct=%q body=%s", jsonResp.StatusCode, jsonResp.Header.Get("Content-Type"), string(jsonRaw))
	}
	if badResp, _ := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/sessions/exp_1/export?format=xml", token, ""); badResp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 on unknown export format, got %d", badResp.StatusCode)
	}
	if got := sanitizeExportID(sid); strings.ContainsAny(got, ":/\"\\") || got == "" {
		t.Fatalf("sanitizeExportID failed: %q", got)
	}
	_ = doneEv

	// Loopback-only listener must not rewrite pairing URL to external IPs.
	srv.SetBoundAddresses("127.0.0.1:8787", "")
	pInfo := srv.computePairingInfo(ctx)
	if pInfo.url != "http://127.0.0.1:8787" || len(pInfo.urls) != 1 || pInfo.urls[0] != "http://127.0.0.1:8787" {
		t.Fatalf("loopback pairing URL was rewritten: url=%q urls=%v", pInfo.url, pInfo.urls)
	}

	// worktree_path validation fails closed for projectless or unverified directories.
	if resp, _ := wave1HTTP(t, http.MethodPost, ts.URL+"/api/v1/sessions", token, `{"worktree_path":"/tmp/wt"}`); resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for projectless worktree_path, got %d", resp.StatusCode)
	}
	outside := t.TempDir()
	outsideBody, _ := json.Marshal(map[string]string{"project_id": "demo", "worktree_path": outside})
	if resp, _ := wave1HTTP(t, http.MethodPost, ts.URL+"/api/v1/sessions", token, string(outsideBody)); resp.StatusCode < 400 || resp.StatusCode >= 500 {
		t.Fatalf("expected 4xx rejecting unverified worktree_path, got %d", resp.StatusCode)
	}
}

func TestSwarmWaitToolAndTPSToolWaitCleanup(t *testing.T) {
	if looksLikeSwarmWaitTool(&acp.ToolRawData{
		ToolName:    "read_file",
		Title:       "Read stage2_handlers.go",
		ContentText: `if strings.Contains(outLow, "waiting for a message")`,
	}) {
		t.Fatal("read_file output containing 'waiting for a message' must not match swarm_wait")
	}
	if looksLikeSwarmWaitTool(&acp.ToolRawData{
		ToolName:  "grep_search",
		Title:     "Search waiting for a message",
		RawOutput: json.RawMessage(`{"text":"waiting for a message"}`),
	}) {
		t.Fatal("grep_search mentioning 'waiting for a message' must not match swarm_wait")
	}
	if !looksLikeSwarmWaitTool(&acp.ToolRawData{ToolName: "swarm_wait"}) {
		t.Fatal("explicit swarm_wait tool must match")
	}
	if !looksLikeSwarmWaitTool(&acp.ToolRawData{ToolName: "default_api:swarm_wait"}) {
		t.Fatal("namespaced default_api:swarm_wait tool must match")
	}

	_, srv, _, _, _ := newWave1TestServer(t)
	turn := &sessionTurnState{}
	srv.turnsMu.Lock()
	srv.activeTurns["s-tps"] = turn
	srv.turnsMu.Unlock()

	t0 := time.Now()
	srv.observeTurnTiming(&acp.NormalizedUpdate{
		SessionID: "s-tps",
		ToolRaw:   &acp.ToolRawData{ToolCallID: "tc-1", Status: "in_progress"},
	}, t0)
	srv.observeTurnTiming(&acp.NormalizedUpdate{
		SessionID: "s-tps",
		ToolRaw:   &acp.ToolRawData{ToolCallID: "tc-1", Status: "succeeded"},
	}, t0.Add(100*time.Millisecond))
	srv.observeTurnTiming(&acp.NormalizedUpdate{
		SessionID: "s-tps",
		Kind:      "message_chunk",
		EmitEvent: true,
		Payload:   map[string]any{"text": "hello"},
	}, t0.Add(150*time.Millisecond))
	srv.observeTurnTiming(&acp.NormalizedUpdate{
		SessionID: "s-tps",
		Kind:      "message_chunk",
		EmitEvent: true,
		Payload:   map[string]any{"text": " world"},
	}, t0.Add(450*time.Millisecond))

	srv.turnsMu.Lock()
	genMs := turn.timing.GenerationMillis()
	srv.turnsMu.Unlock()
	if genMs < 250 {
		t.Fatalf("expected tool wait cleared on 'succeeded' status (genMs >= 250), got %d", genMs)
	}
}
