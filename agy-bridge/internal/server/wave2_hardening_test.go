package server

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/textproto"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
	"agy-bridge/internal/sysproxy"
)

func TestWave2ConcurrentTokenRotationMatchesDiskAndRAM(t *testing.T) {
	base := t.TempDir()
	projDir := filepath.Join(base, "repo")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}
	_, initialHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	disabled := false
	cfgPath := filepath.Join(base, "config.yaml")
	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "wave2-rotate",
			Listen:      "127.0.0.1:8787",
			TokenSHA256: initialHash,
		},
		Proxy: config.ProxyConfig{Mode: sysproxy.ModeDirect},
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
		Projects: []config.ProjectConfig{{ID: "demo", Name: "Demo", Path: projDir}},
	}
	if err := config.Save(cfgPath, cfg); err != nil {
		t.Fatal(err)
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
		ConfigPath:   cfgPath,
		Store:        st,
		ProxyManager: pm,
	})
	t.Cleanup(srv.Shutdown)

	const workers = 8
	var wg sync.WaitGroup
	wg.Add(workers)
	for i := 0; i < workers; i++ {
		go func() {
			defer wg.Done()
			req := httptest.NewRequest(http.MethodPost, "/api/v1/pairing/rotate", nil)
			rec := httptest.NewRecorder()
			srv.handleRotatePairing(rec, req)
			if rec.Code != http.StatusOK {
				t.Errorf("concurrent rotation returned HTTP %d: %s", rec.Code, rec.Body.String())
			}
		}()
	}
	wg.Wait()

	diskCfg, err := config.Load(cfgPath, config.LoadOptions{SkipPermCheck: true})
	if err != nil {
		t.Fatalf("load rotated config from disk: %v", err)
	}
	ramHash := srv.currentTokenHash()
	if diskCfg.Server.TokenSHA256 != ramHash {
		t.Fatalf("N02 race: disk token hash %q != active RAM token hash %q", diskCfg.Server.TokenSHA256, ramHash)
	}
	if ramHash == initialHash {
		t.Fatal("expected token hash to change after rotations")
	}
}

func TestWave2PromptAttachmentsDedupCapBudgetGuardedReadAndMimeSniff(t *testing.T) {
	ts, srv, st, token, projDir := newWave1TestServer(t)
	srv.cfgMu.Lock()
	srv.cfg.Storage.MaxUploadMB = 1 // 1 MiB budget for fast deterministic tests
	srv.cfgMu.Unlock()

	sid := "sess-wave2-att"
	now := time.Now().UTC()
	if err := st.UpsertSession(context.Background(), store.Session{
		SessionID: sid,
		ProjectID: "demo",
		Cwd:       projDir,
		Pool:      acp.PoolStandard,
		Status:    store.StatusIdle,
		CreatedAt: now,
		UpdatedAt: now,
	}); err != nil {
		t.Fatal(err)
	}

	uploadPart := func(filename, contentType string, payload []byte) map[string]any {
		t.Helper()
		var buf bytes.Buffer
		mw := multipart.NewWriter(&buf)
		hdr := make(textproto.MIMEHeader)
		hdr.Set("Content-Disposition", fmt.Sprintf(`form-data; name="file"; filename="%s"`, filename))
		if contentType != "" {
			hdr.Set("Content-Type", contentType)
		}
		fw, err := mw.CreatePart(hdr)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := fw.Write(payload); err != nil {
			t.Fatal(err)
		}
		if err := mw.Close(); err != nil {
			t.Fatal(err)
		}
		req, err := http.NewRequest(http.MethodPost, ts.URL+"/api/v1/sessions/"+sid+"/attachments", &buf)
		if err != nil {
			t.Fatal(err)
		}
		req.Header.Set("Authorization", "Bearer "+token)
		req.Header.Set("Content-Type", mw.FormDataContentType())
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusCreated {
			body, _ := io.ReadAll(resp.Body)
			t.Fatalf("upload %s failed (%d): %s", filename, resp.StatusCode, string(body))
		}
		var out map[string]any
		if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
			t.Fatal(err)
		}
		return out
	}

	// 1. Spoofed image/png header with HTML bytes must NOT be classified as image/*.
	spoofed := uploadPart("evil.png", "image/png", []byte("<html><script>alert(1)</script></html>"))
	if spoofed["kind"] != "file" {
		t.Fatalf("expected spoofed HTML upload downgraded to kind=file, got %+v", spoofed)
	}
	if mimeStr, _ := spoofed["mime_type"].(string); strings.HasPrefix(strings.ToLower(mimeStr), "image/") {
		t.Fatalf("expected spoofed upload not to keep image/* MIME, got %q", mimeStr)
	}

	// 2. Real PNG bytes uploaded with generic octet-stream are sniffed as image/png.
	pngPayload := append([]byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'}, bytes.Repeat([]byte{0x01}, 400*1024)...)
	img1 := uploadPart("img1.png", "application/octet-stream", pngPayload)
	if img1["kind"] != "image" || img1["mime_type"] != "image/png" {
		t.Fatalf("expected sniffed image/png, got %+v", img1)
	}
	img1ID := img1["attachment_id"].(string)

	// 3. Raw attachment count cap rejects repeating the same ID > maxPromptAttachments times.
	tooMany := make([]string, maxPromptAttachments+1)
	for i := range tooMany {
		tooMany[i] = img1ID
	}
	if _, _, err := srv.buildPromptBlocks(context.Background(), sid, "boom", tooMany); err == nil {
		t.Fatal("expected error when prompt exceeds maxPromptAttachments")
	}

	// 4. Duplicate attachment IDs within cap are deduplicated (no memory amplification).
	blocks, summaries, err := srv.buildPromptBlocks(context.Background(), sid, "hello", []string{img1ID, img1ID, img1ID})
	if err != nil {
		t.Fatalf("expected deduplicated prompt attachments to succeed, got %v", err)
	}
	if len(summaries) != 1 {
		t.Fatalf("expected 1 deduplicated attachment summary, got %d", len(summaries))
	}
	imgBlocks := 0
	for _, b := range blocks {
		if b.Type == "image" {
			imgBlocks++
		}
	}
	if imgBlocks != 1 {
		t.Fatalf("expected 1 deduplicated image block, got %d", imgBlocks)
	}

	// 5. Cumulative byte budget rejects multiple distinct attachments exceeding 1 MiB.
	img2ID := uploadPart("img2.png", "image/png", pngPayload)["attachment_id"].(string)
	img3ID := uploadPart("img3.png", "image/png", pngPayload)["attachment_id"].(string)
	if _, _, err := srv.buildPromptBlocks(context.Background(), sid, "sum", []string{img1ID, img2ID, img3ID}); err == nil {
		t.Fatal("expected error when cumulative prompt attachments exceed budget")
	}

	// 6. Guarded path check (N08): DB attachment pointing outside upload_dir is rejected during prompt load.
	outsideFile := filepath.Join(t.TempDir(), "secret.png")
	if err := os.WriteFile(outsideFile, []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'}, 0600); err != nil {
		t.Fatal(err)
	}
	if err := st.SaveAttachment(context.Background(), store.Attachment{
		AttachmentID: "att_wave2_escape",
		SessionID:    sid,
		Kind:         "image",
		Filename:     "secret.png",
		MimeType:     "image/png",
		SizeBytes:    8,
		DiskPath:     outsideFile,
		CreatedAt:    now,
	}); err != nil {
		t.Fatal(err)
	}
	if _, _, err := srv.buildPromptBlocks(context.Background(), sid, "escape", []string{"att_wave2_escape"}); err == nil {
		t.Fatal("expected prompt load to reject DB attachment path outside upload_dir")
	}
}

func TestWave2ShutdownRejectsNewPromptAndCancelsRootCtxTurn(t *testing.T) {
	ts, srv, st, token, projDir := newWave1TestServer(t)
	sid := "sess-wave2-shutdown"
	now := time.Now().UTC()
	if err := st.UpsertSession(context.Background(), store.Session{
		SessionID: sid,
		ProjectID: "demo",
		Cwd:       projDir,
		Pool:      acp.PoolStandard,
		Status:    store.StatusIdle,
		CreatedAt: now,
		UpdatedAt: now,
	}); err != nil {
		t.Fatal(err)
	}

	turnCtx, turnCancel := context.WithCancel(srv.lifecycleContext())
	defer turnCancel()

	srv.Shutdown()

	select {
	case <-turnCtx.Done():
	case <-time.After(time.Second):
		t.Fatal("expected lifecycle-derived turn context to cancel on server Shutdown")
	}

	resp, _ := wave1HTTP(t, http.MethodPost, ts.URL+"/api/v1/sessions/"+sid+"/prompt", token, `{"text":"after shutdown"}`)
	if resp.StatusCode != http.StatusServiceUnavailable {
		t.Fatalf("expected 503 after Shutdown, got HTTP %d", resp.StatusCode)
	}
}

func TestWave2IdleCancelRestoresQueuedPromptOnStartFailure(t *testing.T) {
	ts, srv, st, token, projDir := newWave1TestServer(t)
	sid := "sess-wave2-cancel-queue"
	now := time.Now().UTC()
	if err := st.UpsertSession(context.Background(), store.Session{
		SessionID: sid,
		ProjectID: "demo",
		Cwd:       projDir,
		Pool:      acp.PoolStandard,
		Status:    store.StatusIdle,
		CreatedAt: now,
		UpdatedAt: now,
	}); err != nil {
		t.Fatal(err)
	}

	srv.promptQueue.Enqueue(&queuedPromptEntry{
		QueueID:   "q_head",
		SessionID: sid,
		Text:      "first queued prompt",
		Blocks:    []acp.PromptBlock{{Type: "text", Text: "first queued prompt"}},
	})
	srv.promptQueue.Enqueue(&queuedPromptEntry{
		QueueID:   "q_second",
		SessionID: sid,
		Text:      "second queued prompt",
		Blocks:    []acp.PromptBlock{{Type: "text", Text: "second queued prompt"}},
	})

	// Force startQueuedEntryNow to fail deterministically during idle cancel.
	srv.shuttingDown.Store(true)
	defer srv.shuttingDown.Store(false)

	resp, body := wave1HTTP(t, http.MethodPost, ts.URL+"/api/v1/sessions/"+sid+"/cancel", token, `{}`)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on idle cancel, got %d: %s", resp.StatusCode, string(body))
	}
	var payload struct {
		DispatchedQueued bool                  `json:"dispatched_queued"`
		DispatchError    string                `json:"dispatch_error"`
		QueuedPrompts    []QueuedPromptSummary `json:"queued_prompts"`
	}
	if err := json.Unmarshal(body, &payload); err != nil {
		t.Fatal(err)
	}
	if payload.DispatchedQueued {
		t.Fatal("expected dispatched_queued=false when start failed")
	}
	if payload.DispatchError == "" {
		t.Fatal("expected dispatch_error populated when idle cancel start failed")
	}
	if len(payload.QueuedPrompts) != 2 || payload.QueuedPrompts[0].QueueID != "q_head" || payload.QueuedPrompts[1].QueueID != "q_second" {
		t.Fatalf("expected popped head prompt restored in front FIFO order, got %+v", payload.QueuedPrompts)
	}
}

func TestWave2TransientCloseRPCErrorPreservesWarmResource(t *testing.T) {
	if !isTerminalCloseRPCError(&acp.RPCError{Code: -32601, Message: "method not found"}) {
		t.Fatal("expected -32601 to be treated as terminal close RPC error")
	}
	if !isTerminalCloseRPCError(&acp.RPCError{Code: -32004, Message: "Session not found"}) {
		t.Fatal("expected session not found to be treated as terminal close RPC error")
	}
	if isTerminalCloseRPCError(&acp.RPCError{Code: -32603, Message: "internal transient error"}) {
		t.Fatal("expected -32603 internal error NOT to be treated as terminal close RPC error")
	}

	fake := newWarmFakeACP()
	fake.closeErrFn = func(sid string) *acp.RPCError {
		return &acp.RPCError{Code: -32603, Message: "transient internal error"}
	}
	_, srv, _, dirs := setupWarmPoolTestEnv(t, hardeningPoolConfig(1, 0), []string{"p1", "p2"}, fake, nil, false)
	if st := srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"]); st != "queued" {
		t.Fatalf("expected p1 queued, got %s", st)
	}
	waitWarmCond(t, 3*time.Second, "p1 ready", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 1
	})
	if st := srv.warmPool.Hint(acp.PoolStandard, "p2", dirs["p2"]); st != "queued" {
		t.Fatalf("expected p2 queued evicting p1, got %s", st)
	}
	waitWarmCond(t, 3*time.Second, "close attempted on p1", func() bool {
		return len(fake.getClosedIDs()) == 1
	})
	time.Sleep(150 * time.Millisecond)
	if got := len(fake.getNewReqs()); got != 1 {
		t.Fatalf("N11 regression: transient close error prematurely released warm budget (newReqs=%d, want 1)", got)
	}
}

func TestWave2CancelAllActiveTurnsCancelsRewoundBackingIDAndMonotonicClock(t *testing.T) {
	base := t.TempDir()
	projDir := filepath.Join(base, "repo")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}
	canceledIDs := make(chan string, 4)
	factory := func(pool string, opts acp.RPCOptions) (*acp.RPCClient, error) {
		serverIn, bridgeIn := io.Pipe()
		bridgeOut, serverOut := io.Pipe()
		cl := acp.NewPipeRPC(bridgeIn, bridgeOut, nil, opts)
		go func() {
			defer serverIn.Close()
			defer serverOut.Close()
			dec := json.NewDecoder(serverIn)
			enc := json.NewEncoder(serverOut)
			for {
				var req struct {
					ID     json.RawMessage `json:"id"`
					Method string          `json:"method"`
					Params json.RawMessage `json:"params"`
				}
				if err := dec.Decode(&req); err != nil {
					return
				}
				switch req.Method {
				case "initialize":
					_ = enc.Encode(map[string]any{
						"jsonrpc": "2.0",
						"id":      req.ID,
						"result":  map[string]any{"protocolVersion": 1},
					})
				case "session/cancel":
					var p struct {
						SessionID string `json:"sessionId"`
					}
					_ = json.Unmarshal(req.Params, &p)
					canceledIDs <- p.SessionID
				default:
					if len(req.ID) > 0 {
						_ = enc.Encode(map[string]any{
							"jsonrpc": "2.0",
							"id":      req.ID,
							"result":  map[string]any{},
						})
					}
				}
			}
		}()
		return cl, nil
	}

	_, tokenHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	disabled := false
	cfg := &config.Config{
		Server: config.ServerConfig{Name: "wave2-cancel", Listen: "127.0.0.1:8787", TokenSHA256: tokenHash},
		Proxy:  config.ProxyConfig{Mode: sysproxy.ModeDirect},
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
		Projects: []config.ProjectConfig{{ID: "demo", Name: "Demo", Path: projDir}},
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
		Config:         cfg,
		Store:          st,
		ProxyManager:   pm,
		ProcessFactory: factory,
	})
	t.Cleanup(srv.Shutdown)

	// Verify server.startedAt preserves Go monotonic clock reading (m=...).
	if !strings.Contains(srv.startedAt.String(), "m=") {
		t.Fatalf("expected srv.startedAt to preserve monotonic reading, got %q", srv.startedAt.String())
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if _, err := srv.acpMgr.Start(ctx); err != nil {
		t.Fatal(err)
	}

	now := time.Now().UTC()
	if err := st.UpsertSession(ctx, store.Session{
		SessionID:    "logical-rewound-1",
		ACPSessionID: "backing-rewound-99",
		ProjectID:    "demo",
		Cwd:          projDir,
		Pool:         acp.PoolStandard,
		Status:       store.StatusRunning,
		CreatedAt:    now,
		UpdatedAt:    now,
	}); err != nil {
		t.Fatal(err)
	}
	srv.bindACPSessionAlias("logical-rewound-1", "backing-rewound-99", "logical-rewound-1")

	turnCtx, turnCancel := context.WithCancel(srv.lifecycleContext())
	defer turnCancel()
	srv.turnsMu.Lock()
	srv.activeTurns["logical-rewound-1"] = &sessionTurnState{
		gen:       1,
		inFlight:  1,
		startedAt: time.Now(),
		cancels:   map[uint64]context.CancelFunc{1: turnCancel},
		done:      make(chan struct{}),
	}
	srv.turnsMu.Unlock()

	srv.cancelAllActiveTurns()

	select {
	case gotID := <-canceledIDs:
		if gotID != "backing-rewound-99" {
			t.Fatalf("expected rewound backing session ID 'backing-rewound-99' to be canceled, got %q", gotID)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for session/cancel notification")
	}
	select {
	case <-turnCtx.Done():
	case <-time.After(time.Second):
		t.Fatal("expected active turn cancel func to be invoked")
	}
}
