package server

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

func createLifecycleTestSession(t *testing.T, baseURL, token string) string {
	t.Helper()
	res := doReq(t, "POST", baseURL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo"}`), "application/json")
	defer res.Body.Close()
	var session store.Session
	if err := json.NewDecoder(res.Body).Decode(&session); err != nil || res.StatusCode != http.StatusCreated || session.SessionID == "" {
		t.Fatalf("create session returned %d (%v): %+v", res.StatusCode, err, session)
	}
	return session.SessionID
}

func lifecycleTestWorker(sessionID string, newSession func() string) acp.ProcessFactory {
	return func(_ string, opts acp.RPCOptions) (*acp.RPCClient, error) {
		stdin, bridgeStdin := io.Pipe()
		bridgeStdout, stdout := io.Pipe()
		go func() {
			defer stdin.Close()
			defer stdout.Close()
			decoder, encoder := json.NewDecoder(stdin), json.NewEncoder(stdout)
			loaded := make(map[string]bool)
			for {
				var request struct {
					ID     json.RawMessage `json:"id"`
					Method string          `json:"method"`
					Params struct {
						SessionID string `json:"sessionId"`
					} `json:"params"`
				}
				if decoder.Decode(&request) != nil {
					return
				}
				if len(request.ID) == 0 {
					continue
				}
				id := request.Params.SessionID
				response := map[string]any{"jsonrpc": "2.0", "id": request.ID}
				result := map[string]any{}
				switch request.Method {
				case "initialize":
					result["protocolVersion"] = 1
				case "session/list":
					result["sessions"] = []any{}
				case "session/new":
					id = newSession()
					loaded[id] = true
					result["sessionId"] = id
				case "session/load", "session/resume":
					if id == sessionID {
						loaded[id] = true
						result["sessionId"] = id
					}
				case "session/prompt":
					if !loaded[id] {
						response["error"] = map[string]any{"code": -32602, "message": "session must be loaded first"}
					} else {
						result["stopReason"] = "end_turn"
					}
				case "session/set_config_option":
					if !loaded[id] {
						response["error"] = map[string]any{"code": -32602, "message": "session must be loaded first"}
					}
				}
				if response["error"] == nil {
					response["result"] = result
				}
				if encoder.Encode(response) != nil {
					return
				}
			}
		}()
		return acp.NewPipeRPC(bridgeStdin, bridgeStdout, nil, opts), nil
	}
}

func TestDirectPromptResumesAfterIdleACPReload(t *testing.T) {
	const sessionID = "resumable-session"
	ts, srv, token, _ := setupStage2TestServer(t, lifecycleTestWorker(sessionID, func() string { return sessionID }))
	createLifecycleTestSession(t, ts.URL, token)
	if err := srv.acpMgr.ReloadWithProxy(nil); err != nil {
		t.Fatal(err)
	}
	res := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sessionID+"/prompt", token, strings.NewReader(`{"text":"continue"}`), "application/json")
	res.Body.Close()
	if res.StatusCode != http.StatusAccepted {
		t.Fatalf("prompt returned %d", res.StatusCode)
	}
	waitForSessionEventContains(t, ts.URL, sessionID, token, 0, "turn.completed", "", 5*time.Second)
}

func TestConfigUpdateResumesAfterIdleACPReload(t *testing.T) {
	const sessionID = "configurable-session"
	ts, srv, token, _ := setupStage2TestServer(t, lifecycleTestWorker(sessionID, func() string { return sessionID }))
	createLifecycleTestSession(t, ts.URL, token)
	if err := srv.acpMgr.ReloadWithProxy(nil); err != nil {
		t.Fatal(err)
	}
	res := doReq(t, "PATCH", ts.URL+"/api/v1/sessions/"+sessionID+"/config", token, strings.NewReader(`{"model":"mock-model"}`), "application/json")
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(res.Body)
		t.Fatalf("change config returned %d: %s", res.StatusCode, body)
	}
}

func TestRewindRejectsConcurrentPromptAndRetiresOldBacking(t *testing.T) {
	const sessionID = "rewind-original"
	const newBacking = "rewind-replacement"
	creating, proceed := make(chan struct{}), make(chan struct{})
	var allowOnce sync.Once
	allow := func() { allowOnce.Do(func() { close(proceed) }) }
	defer allow()
	newCount := 0
	factory := lifecycleTestWorker(sessionID, func() string {
		newCount++
		if newCount == 1 {
			return sessionID
		}
		close(creating)
		<-proceed
		return newBacking
	})
	// Disable warm pool so newCount deterministically observes only the initial session and the rewind replacement.
	tmp := t.TempDir()
	projDir := filepath.Join(tmp, "demo")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}
	token, tokHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	warmDisabled := false
	cfg := &config.Config{
		Server:  config.ServerConfig{Name: "lifecycle-test-bridge", Listen: "127.0.0.1:0", TokenSHA256: tokHash},
		Agy:     config.AgyConfig{WarmPool: config.WarmPoolConfig{Enabled: &warmDisabled}},
		Storage: config.StorageConfig{DataDir: filepath.Join(tmp, "data"), UploadDir: filepath.Join(tmp, "uploads"), MaxUploadMB: 5, AttachmentTTLHours: 168},
		Projects: []config.ProjectConfig{
			{ID: "demo", Name: "Demo", Path: projDir},
		},
	}
	if err := os.MkdirAll(cfg.Storage.DataDir, 0700); err != nil {
		t.Fatal(err)
	}
	st, err := store.Open(filepath.Join(cfg.Storage.DataDir, "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })
	srv := New(Options{Config: cfg, Store: st, ProcessFactory: factory})
	startCtx, startCancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer startCancel()
	if err := srv.StartACP(startCtx); err != nil {
		t.Fatalf("StartACP failed: %v", err)
	}
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		ts.Close()
		srv.Shutdown()
	})
	createLifecycleTestSession(t, ts.URL, token)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	target, err := srv.store.AppendEvent(ctx, sessionID, "turn.started", map[string]any{"user_message": "old prompt"})
	if err != nil {
		t.Fatal(err)
	}
	base := ts.URL + "/api/v1/sessions/" + sessionID
	req, err := http.NewRequestWithContext(ctx, "POST", base+"/rewind", strings.NewReader(fmt.Sprintf(`{"target_seq":%d}`, target.Seq)))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Content-Type", "application/json")
	status := make(chan int, 1)
	go func() {
		res, err := ts.Client().Do(req)
		if err != nil {
			status <- 0
			return
		}
		res.Body.Close()
		status <- res.StatusCode
	}()
	select {
	case <-creating:
	case <-ctx.Done():
		t.Fatal("rewind did not request a replacement")
	}
	res := doReq(t, "POST", base+"/prompt", token, strings.NewReader(`{"text":"concurrent phone prompt"}`), "application/json")
	res.Body.Close()
	allow()
	if res.StatusCode != http.StatusConflict {
		t.Fatalf("concurrent prompt returned %d, want 409", res.StatusCode)
	}
	select {
	case got := <-status:
		if got != http.StatusOK {
			t.Fatalf("rewind returned %d", got)
		}
	case <-ctx.Done():
		t.Fatal("rewind did not finish")
	}

	// Notifications already in flight can arrive after the retired worker was closed.
	later := &acp.NormalizedUpdate{SessionID: sessionID, Kind: "message_chunk", EmitEvent: true, Payload: map[string]any{"text": "late old reply"}}
	srv.onACPUpdate(acp.PoolStandard, later)
	reopened := New(Options{Config: srv.cfg, Store: srv.store})
	defer reopened.Shutdown()
	reopened.onACPUpdate(acp.PoolStandard, later)
	events, err := srv.store.ListSessionEvents(ctx, sessionID, target.Seq, 50)
	if err != nil || len(events) != 1 || events[0].Type != "session.rewound" {
		t.Fatalf("rewind left inconsistent history: %+v (%v)", events, err)
	}
}

func TestRewindValidatesTargetAndRollsBackOnBindingFailure(t *testing.T) {
	ts, srv, token, projDir := setupStage2TestServer(t)
	sessionID := createLifecycleTestSession(t, ts.URL, token)
	ctx := context.Background()
	user, err := srv.store.AppendEvent(ctx, sessionID, "turn.started", map[string]any{"user_message": "keep this on failure"})
	if err != nil {
		t.Fatal(err)
	}
	assistant, err := srv.store.AppendEvent(ctx, sessionID, "session.update", map[string]any{"kind": "message_chunk", "text": "keep this too"})
	if err != nil {
		t.Fatal(err)
	}
	rewind := func(seq int64) int {
		res := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sessionID+"/rewind", token, strings.NewReader(fmt.Sprintf(`{"target_seq":%d}`, seq)), "application/json")
		res.Body.Close()
		return res.StatusCode
	}
	if code := rewind(assistant.Seq); code != http.StatusBadRequest {
		t.Fatalf("rewinding to assistant message returned %d, want 400", code)
	}
	db, err := sql.Open("sqlite", filepath.Join(filepath.Dir(projDir), "data", "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(`CREATE TRIGGER fail_rewind_binding BEFORE UPDATE OF acp_session_id ON sessions BEGIN SELECT RAISE(FAIL, 'simulated binding failure'); END;`); err != nil {
		t.Fatal(err)
	}
	if code := rewind(user.Seq); code != http.StatusInternalServerError {
		t.Fatalf("rewinding with a failed binding returned %d, want 500", code)
	}
	events, err := srv.store.ListSessionEvents(ctx, sessionID, user.Seq-1, 50)
	if err != nil || len(events) != 2 || events[0].Seq != user.Seq || events[1].Seq != assistant.Seq {
		t.Fatalf("failed rewind changed the transcript: %+v (%v)", events, err)
	}
}
