package server

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-bridge/internal/config"
	"agy-bridge/internal/fsgit"
	"agy-bridge/internal/store"
)

func TestWave3HubRejectsLateOldGeneration(t *testing.T) {
	hub := NewHub(nil, nil, nil)
	captured := make(chan *wsClient, 2)
	registered := make(chan bool, 2)
	release := make(chan struct{})
	stop := make(chan struct{})
	defer close(stop)
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
		if err != nil {
			return
		}
		defer conn.CloseNow()
		gen := uint64(1)
		if r.URL.Query().Get("fresh") == "1" {
			gen = 2
		}
		cl := &wsClient{conn: conn, authGen: gen, send: make(chan wsOutboundMsg, 4), done: make(chan struct{})}
		captured <- cl
		<-release
		ok := hub.addClient(cl)
		registered <- ok
		if !ok {
			return
		}
		defer hub.removeClient(cl)
		select {
		case msg := <-cl.send:
			_ = writeWSMessage(r.Context(), conn, msg.data)
		case <-stop:
			return
		}
		<-stop
	}))
	t.Cleanup(ts.Close)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	old, _, err := websocket.Dial(ctx, ts.URL, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer old.CloseNow()
	oldClient := <-captured
	hub.CloseBeforeGenWithStatus(2, WSCloseTokenRotated, "token rotated")
	close(release)
	_, _, err = old.Read(ctx)
	var closeErr websocket.CloseError
	if !errors.As(err, &closeErr) || closeErr.Code != WSCloseTokenRotated || closeErr.Reason != "token rotated" {
		t.Fatalf("late registration close = %v", err)
	}
	if <-registered || hub.ClientCount() != 0 {
		t.Fatal("old generation registered after revocation")
	}
	fresh, _, err := websocket.Dial(ctx, ts.URL+"?fresh=1", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer fresh.CloseNow()
	<-captured
	if !<-registered || hub.ClientCount() != 1 {
		t.Fatal("fresh generation did not register")
	}
	// A delayed older rotation must never lower the accepted generation.
	hub.CloseBeforeGenWithStatus(1, WSCloseTokenRotated, "token rotated")
	hub.Broadcast(store.Event{Seq: 42, Type: "test.future"})
	_, raw, err := fresh.Read(ctx)
	if err != nil || !strings.Contains(string(raw), "test.future") {
		t.Fatalf("fresh peer did not survive: %s %v", raw, err)
	}
	if len(oldClient.send) != 0 {
		t.Fatal("revoked peer received a future event")
	}
}

func TestWave3AttachmentRejectsBeforeAnyProbe(t *testing.T) {
	upload := filepath.Join(t.TempDir(), "uploads")
	outside := filepath.Join(t.TempDir(), "outside.png")
	for _, path := range []string{
		outside, filepath.Join(upload, ".gemini", "secret"), filepath.Join(upload, ".GEMINI. ", "secret"),
		upload + string(filepath.Separator) + ".." + string(filepath.Separator) + "outside.png",
		filepath.Join(upload, "file.png:secret"), `~/.gemini/secret`, `%USERPROFILE%\.gemini\secret`,
		upload + string(filepath.Separator) + ".. ." + string(filepath.Separator) + "outside.png",
	} {
		probes := 0
		root := func(string) (string, error) {
			probes++
			return "", errors.New("unexpected root probe")
		}
		resolve := func(string, string) (string, error) {
			probes++
			return "", errors.New("unexpected path probe")
		}
		stat := func(string) (os.FileInfo, error) {
			probes++
			return nil, errors.New("unexpected stat probe")
		}
		_, status, _, _ := resolveSafeAttachmentPathWithOps(upload, path, root, resolve, stat)
		if status != http.StatusForbidden || probes != 0 {
			t.Fatalf("%q status=%d probes=%d", path, status, probes)
		}
	}
}

func TestWave3AttachmentAllowsCanonicalizedShortRootAndBlocksEscapes(t *testing.T) {
	base := t.TempDir()
	shortUpload := filepath.Join(base, "RUNNER~1", "uploads")
	longUpload := filepath.Join(base, "runneradmin", "uploads")
	diskPath := filepath.Join(shortUpload, "sess1", "att_1-photo.png")
	wantResolved := filepath.Join(longUpload, "sess1", "att_1-photo.png")

	var statTarget string
	root := func(raw string) (string, error) {
		// Mirror config.ResolveSafeWorkspacePath on Windows, which retains 8.3 short segments.
		return filepath.Clean(raw), nil
	}
	resolve := func(rootDir, rel string) (string, error) {
		// Mirror fsgit.SafeResolvePath expanding 8.3 short paths via filepath.EvalSymlinks.
		if rel == "." {
			return longUpload, nil
		}
		return filepath.Join(longUpload, rel), nil
	}
	stat := func(p string) (os.FileInfo, error) {
		statTarget = p
		return nil, nil
	}

	got, status, code, msg := resolveSafeAttachmentPathWithOps(shortUpload, diskPath, root, resolve, stat)
	if status != 0 || code != "" || got != wantResolved || statTarget != wantResolved {
		t.Fatalf("short-vs-long canonicalization failed: got=%q stat=%q status=%d code=%q msg=%q", got, statTarget, status, code, msg)
	}

	if runtime.GOOS == "windows" {
		statTarget = ""
		mixedUpload := strings.ToUpper(shortUpload)
		mixedDisk := strings.ToLower(diskPath)
		mixedCanonical := filepath.Join(base, "RunnerAdmin", "Uploads")
		mixedResolve := func(_ string, rel string) (string, error) {
			if rel == "." {
				return mixedCanonical, nil
			}
			return filepath.Join(mixedCanonical, rel), nil
		}
		gotMixed, stMixed, codeMixed, msgMixed := resolveSafeAttachmentPathWithOps(mixedUpload, mixedDisk, root, mixedResolve, stat)
		if stMixed != 0 || codeMixed != "" || !config.PathsEqual(gotMixed, filepath.Join(mixedCanonical, "sess1", "att_1-photo.png")) {
			t.Fatalf("windows mixed-case short-vs-long failed: got=%q status=%d code=%q msg=%q", gotMixed, stMixed, codeMixed, msgMixed)
		}
	}

	// Escaping canonicalUploadDir or resolving into a .gemini segment must still fail closed before stat.
	for _, escaped := range []string{
		filepath.Join(base, "outside", "secret.png"),
		filepath.Join(longUpload, ".gemini", "secret.png"),
	} {
		statCalled := false
		escapeResolve := func(_ string, rel string) (string, error) {
			if rel == "." {
				return longUpload, nil
			}
			return escaped, nil
		}
		escapeStat := func(string) (os.FileInfo, error) {
			statCalled = true
			return nil, nil
		}
		_, st, c, _ := resolveSafeAttachmentPathWithOps(shortUpload, diskPath, root, escapeResolve, escapeStat)
		if st != http.StatusForbidden || c != CodePathOutOfBounds || statCalled {
			t.Fatalf("escaped %q: status=%d code=%q statCalled=%v", escaped, st, c, statCalled)
		}
	}

	// Real filesystem end-to-end check (covers Windows runner 8.3 TempDir directly with production ops).
	realUpload := filepath.Join(base, "real-uploads")
	realFile := filepath.Join(realUpload, "sess1", "photo.png")
	if err := os.MkdirAll(filepath.Dir(realFile), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(realFile, []byte("ok"), 0600); err != nil {
		t.Fatal(err)
	}
	gotReal, stReal, codeReal, msgReal := resolveSafeAttachmentPathWithOps(realUpload, realFile, config.ResolveSafeWorkspacePath, fsgit.SafeResolvePath, os.Stat)
	if stReal != 0 || codeReal != "" || gotReal == "" {
		t.Fatalf("real attachment resolve failed: got=%q status=%d code=%q msg=%q", gotReal, stReal, codeReal, msgReal)
	}
}

func wave3Event(seq int64, kind, text string) store.Event {
	payload, _ := json.Marshal(map[string]any{"kind": kind, "text": text})
	return store.Event{Seq: seq, Type: "session.update", Payload: payload}
}

func TestWave3ExportAssemblyRedactsAfterMergingAndBounds(t *testing.T) {
	events := []store.Event{
		wave3Event(1, "message_chunk", "http://user:pass"), wave3Event(2, "message_chunk", "word@proxy:8080 "),
		wave3Event(3, "message_chunk", "Authorization: Bearer "), wave3Event(4, "message_chunk", "secret_tok "),
		wave3Event(5, "message_chunk", `sub/.gemini/secret_path`),
	}
	entries, truncated, err := buildExportEntries(context.Background(), events)
	if err != nil || truncated || len(entries) != 1 {
		t.Fatalf("assembly: %+v %v %v", entries, truncated, err)
	}
	for _, secret := range []string{"password", "secret_tok", "secret_path", ".gemini"} {
		if strings.Contains(entries[0].Text, secret) {
			t.Fatalf("merged secret %q leaked: %s", secret, entries[0].Text)
		}
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, _, err := buildExportEntries(ctx, events); !errors.Is(err, context.Canceled) {
		t.Fatalf("cancel error = %v", err)
	}
	huge := wave3Event(1, "message_chunk", strings.Repeat("x", maxExportBytes/12))
	if entries, truncated, err := buildExportEntries(context.Background(), []store.Event{huge}); err != nil || !truncated || len(entries) != 0 {
		t.Fatalf("oversize assembly did not truncate: entries=%d truncated=%v err=%v", len(entries), truncated, err)
	}
	many := make([]store.Event, maxExportEvents+1)
	for i := range many {
		many[i] = wave3Event(int64(i+1), "message_chunk", "x")
	}
	if _, truncated, err := buildExportEntries(context.Background(), many); err != nil || !truncated {
		t.Fatalf("event ceiling: %v %v", truncated, err)
	}
}

func TestWave3ExportBothFormatsRedactEveryFieldAndTruncate(t *testing.T) {
	ts, _, st, token, project := newWave1TestServer(t)
	ctx := context.Background()
	sid := "wave3-export"
	secret := "Bearer secret_tok ~/.gemini/secret_path http://user:password@proxy:8080"
	if err := st.UpsertSession(ctx, store.Session{SessionID: sid, ProjectID: secret, Cwd: project, Title: secret, Model: secret, Mode: secret, Status: store.StatusIdle}); err != nil {
		t.Fatal(err)
	}
	for _, ev := range []struct {
		kind    string
		payload any
	}{
		{"turn.started", map[string]any{"user_message": secret, "turn_id": secret}},
		{"session.update", map[string]any{"kind": "message_chunk", "text": "http://user:pass"}},
		{"session.update", map[string]any{"kind": "message_chunk", "text": "word@proxy:8080 Authorization: Bearer "}},
		{"session.update", map[string]any{"kind": "message_chunk", "text": "secret_tok"}},
		{"session.update", map[string]any{"kind": "thought_chunk", "text": secret}},
		{"session.update", map[string]any{"kind": "tool_call", "tool_call_id": secret, "tool_name": secret, "title": secret, "args": map[string]any{"path": `C:\Users\fixture\.GEMINI.\secret_path`}, "output": secret, "status": secret}},
		{"turn.failed", map[string]any{"error": secret, "turn_id": secret}},
	} {
		if _, err := st.AppendEvent(ctx, sid, ev.kind, ev.payload); err != nil {
			t.Fatal(err)
		}
	}
	for _, format := range []string{"markdown", "json"} {
		resp, body := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/sessions/"+sid+"/export?format="+format, token, "")
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("%s export: %d %s", format, resp.StatusCode, body)
		}
		for _, word := range []string{"password", "secret_tok", "secret_path", ".gemini", ".GEMINI"} {
			if strings.Contains(string(body), word) {
				t.Fatalf("%s leaked %q: %s", format, word, body)
			}
		}
	}
	if _, err := st.AppendEvent(ctx, sid, "session.update", map[string]any{"kind": "message_chunk", "text": strings.Repeat("x", maxExportBytes/12)}); err != nil {
		t.Fatal(err)
	}
	for _, format := range []string{"markdown", "json"} {
		resp, body := wave1HTTP(t, http.MethodGet, ts.URL+"/api/v1/sessions/"+sid+"/export?format="+format, token, "")
		if resp.StatusCode != http.StatusOK || len(body) > maxExportBytes || !strings.Contains(string(body), exportNotice) {
			t.Fatalf("%s truncation: status=%d bytes=%d", format, resp.StatusCode, len(body))
		}
		if format == "json" {
			var result struct {
				Truncated bool `json:"truncated"`
			}
			if err := json.Unmarshal(body, &result); err != nil || !result.Truncated {
				t.Fatalf("JSON truncation marker: %v %+v", err, result)
			}
		}
	}
	cancelledCtx, cancel := context.WithCancel(ctx)
	cancel()
	if _, err := st.StreamSessionEvents(cancelledCtx, sid, maxExportEvents, maxExportBytes/12, func(store.Event) bool {
		t.Fatal("cancelled export visited event")
		return true
	}); !errors.Is(err, context.Canceled) {
		t.Fatalf("stream cancellation: %v", err)
	}
	midCtx, midCancel := context.WithCancel(ctx)
	defer midCancel()
	visited := 0
	if _, err := st.StreamSessionEvents(midCtx, sid, maxExportEvents, maxExportBytes/12, func(store.Event) bool {
		visited++
		midCancel()
		return true
	}); !errors.Is(err, context.Canceled) || visited != 1 {
		t.Fatalf("mid-load cancellation: visited=%d err=%v", visited, err)
	}
}

func TestWave3ExportSplitSecretsAcrossTranscriptRoles(t *testing.T) {
	for _, kind := range []string{"user_message_chunk", "message_chunk", "thought_chunk"} {
		entries, _, err := buildExportEntries(context.Background(), []store.Event{
			wave3Event(1, kind, "Bearer "), wave3Event(2, kind, "role_secret"),
		})
		if err != nil || len(entries) != 1 || strings.Contains(entries[0].Text, "role_secret") {
			t.Fatalf("%s split token leaked: %+v %v", kind, entries, err)
		}
	}
	var events []store.Event
	for i, chunk := range []string{"http://user:pass", "word@proxy:8080"} {
		payload, _ := json.Marshal(map[string]any{"kind": "tool_call_update", "tool_call_id": "tool", "output": chunk})
		events = append(events, store.Event{Seq: int64(i + 1), Type: "session.update", Payload: payload})
	}
	for i, chunk := range []string{"Authorization: Bearer ", "error_secret"} {
		payload, _ := json.Marshal(map[string]any{"turn_id": "turn", "error": chunk})
		events = append(events, store.Event{Seq: int64(i + 3), Type: "turn.failed", Payload: payload})
	}
	entries, _, err := buildExportEntries(context.Background(), events)
	if err != nil || len(entries) != 2 || strings.Contains(entries[0].Result, "password") || strings.Contains(entries[1].Error, "error_secret") {
		t.Fatalf("tool/error split secret leaked: %+v %v", entries, err)
	}
	entries, truncated, err := buildExportEntries(context.Background(), []store.Event{
		wave3Event(1, "message_chunk", "http://user:pass"),
		wave3Event(2, "message_chunk", strings.Repeat("x", maxExportBytes/12)),
	})
	if err != nil || !truncated || len(entries) != 0 {
		t.Fatalf("unfinished truncated credential exported: %+v %v %v", entries, truncated, err)
	}
}
