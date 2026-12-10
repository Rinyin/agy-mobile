package server

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/fsgit"
	"agy-bridge/internal/permission"
	"agy-bridge/internal/store"
)

type checkpointListResponse struct {
	SessionID   string                 `json:"session_id"`
	Checkpoints []fsgit.CheckpointInfo `json:"checkpoints"`
}

func checkpointCaptureFixture(t *testing.T, cwd, sessionID, turnID, parentRef, phase string) *fsgit.CheckpointInfo {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	info, _, err := fsgit.CaptureCheckpoint(ctx, cwd, sessionID, turnID, parentRef, phase)
	if err != nil || info == nil {
		t.Fatalf("CaptureCheckpoint(%s, %s): info=%+v, err=%v", turnID, phase, info, err)
	}
	return info
}

func checkpointPairFixture(t *testing.T, cwd, sessionID, turnID string) (*fsgit.CheckpointInfo, *fsgit.CheckpointInfo) {
	t.Helper()
	pre := checkpointCaptureFixture(t, cwd, sessionID, turnID+"_pre", "", "pre")
	gitHandlerWrite(t, cwd, "session.txt", "updated session fixture\n")
	gitHandlerWrite(t, cwd, "checkpoint-added.txt", "checkpoint addition\n")
	post := checkpointCaptureFixture(t, cwd, sessionID, turnID, pre.Ref, "post")
	if post.BaseCommit != pre.Commit || post.Commit == pre.Commit || post.FilesChanged != 2 {
		t.Fatalf("unexpected checkpoint pair: pre=%+v, post=%+v", pre, post)
	}
	return pre, post
}

func checkpointAssertError(t *testing.T, method, endpoint, token string, status int, code string) {
	t.Helper()
	var got apiErrorEnvelope
	gitHandlerRequest(t, method, endpoint, token, nil, status, &got)
	if got.Error.Code != code || strings.TrimSpace(got.Error.Message) == "" {
		t.Fatalf("%s %s: error=%+v, want %s with a message", method, endpoint, got.Error, code)
	}
}

func TestSessionCheckpointHTTPContract(t *testing.T) {
	fake := newWarmFakeACP()
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{Enabled: boolPtr(false)}, []string{"p1"}, fake, nil, false)
	root := dirs["p1"]
	initWorktreeSessionRepo(t, root)
	const sessionID, turnID = "checkpoint-http-session", "turn_http"
	insertHistSession(t, srv.store, sessionID, "p1", root, "", time.Now().UTC())
	pre, post := checkpointPairFixture(t, root, sessionID, turnID)
	endpoint := ts.URL + "/api/v1/sessions/" + sessionID + "/checkpoints"
	var list checkpointListResponse
	gitHandlerRequest(t, http.MethodGet, endpoint, token, nil, http.StatusOK, &list)
	if list.SessionID != sessionID || len(list.Checkpoints) != 1 {
		t.Fatalf("unexpected checkpoint list: %+v, want %+v", list, post)
	}
	listed := list.Checkpoints[0]
	if listed.TurnID != post.TurnID || listed.Ref != post.Ref || listed.Commit != post.Commit || listed.BaseCommit != post.BaseCommit ||
		listed.FilesChanged != post.FilesChanged || listed.Additions != post.Additions || listed.Deletions != post.Deletions || listed.Phase != "post" {
		t.Fatalf("unexpected listed checkpoint: %+v, want %+v", listed, post)
	}
	if _, err := time.Parse(time.RFC3339, listed.CreatedAt); err != nil {
		t.Fatalf("listed checkpoint has no valid timestamp: %+v", listed)
	}
	var diff fsgit.CheckpointDiffResult
	gitHandlerRequest(t, http.MethodGet, endpoint+"/"+turnID+"/diff", token, nil, http.StatusOK, &diff)
	if diff.TurnID != turnID || diff.BaseCommit != pre.Commit || diff.Commit != post.Commit ||
		diff.FilesChanged != 2 || diff.Additions != 2 || diff.Deletions != 1 || diff.Truncated ||
		!strings.Contains(diff.Diff, "+updated session fixture") || !strings.Contains(diff.Diff, "+checkpoint addition") {
		t.Fatalf("unexpected checkpoint diff: %+v", diff)
	}
	gitHandlerRequest(t, http.MethodGet, endpoint+"/"+turnID+"/diff?"+url.Values{"path": {"session.txt"}}.Encode(), token, nil, http.StatusOK, &diff)
	if !strings.Contains(diff.Diff, "+updated session fixture") || strings.Contains(diff.Diff, "checkpoint-added.txt") {
		t.Fatalf("path-filtered checkpoint diff included the wrong files: %+v", diff)
	}
	checkpointAssertError(t, http.MethodGet, endpoint+"/"+turnID+"/diff?"+url.Values{"path": {"../outside.txt"}}.Encode(), token, http.StatusForbidden, CodePathOutOfBounds)

	gitHandlerWrite(t, root, "session.txt", "later working tree edit\n")
	gitHandlerWrite(t, root, "checkpoint-added.txt", "later added-file edit\n")
	var restored fsgit.CheckpointRestoreResult
	gitHandlerRequest(t, http.MethodPost, endpoint+"/"+turnID+"/restore", token, nil, http.StatusOK, &restored)
	if restored.RestoredTurnID != turnID || restored.UndoTurnID == "" || restored.UndoTurnID == turnID || restored.Commit != post.Commit {
		t.Fatalf("unexpected checkpoint restore: %+v", restored)
	}
	for path, want := range map[string]string{"session.txt": "updated session fixture\n", "checkpoint-added.txt": "checkpoint addition\n"} {
		data, err := os.ReadFile(filepath.Join(root, path))
		if err != nil || string(data) != want {
			t.Fatalf("restore %s: got %q, err=%v, want %q", path, data, err, want)
		}
	}
	gitHandlerRequest(t, http.MethodGet, endpoint, token, nil, http.StatusOK, &list)
	if len(list.Checkpoints) != 2 {
		t.Fatalf("restore did not retain an undo checkpoint: %+v", list)
	}
	foundUndo := false
	for _, checkpoint := range list.Checkpoints {
		if checkpoint.TurnID == restored.UndoTurnID {
			foundUndo = checkpoint.Phase == "pre_restore" && checkpoint.Commit != restored.Commit
		}
	}
	if !foundUndo {
		t.Fatalf("missing pre_restore checkpoint %s: %+v", restored.UndoTurnID, list)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	events, err := srv.store.ListSessionEvents(ctx, sessionID, 0, 100)
	if err != nil {
		t.Fatal(err)
	}
	var restoreEvent *fsgit.CheckpointInfo
	for _, event := range events {
		if event.Type != "turn.checkpoint" {
			continue
		}
		var info fsgit.CheckpointInfo
		if err := json.Unmarshal(event.Payload, &info); err != nil {
			t.Fatal(err)
		}
		if info.Phase == "restore" {
			restoreEvent = &info
		}
	}
	if restoreEvent == nil || restoreEvent.TurnID != turnID || restoreEvent.Commit != post.Commit || restoreEvent.Ref != post.Ref ||
		restoreEvent.BaseCommit != "" || restoreEvent.FilesChanged != 0 || restoreEvent.Additions != 0 || restoreEvent.Deletions != 0 {
		t.Fatalf("unexpected restore checkpoint event: %+v", restoreEvent)
	}
	if _, err := time.Parse(time.RFC3339, restoreEvent.CreatedAt); err != nil {
		t.Fatalf("restore checkpoint event has no valid timestamp: %+v", restoreEvent)
	}
	// The undo checkpoint must restore the state that existed immediately before restore.
	gitHandlerRequest(t, http.MethodPost, endpoint+"/"+restored.UndoTurnID+"/restore", token, nil, http.StatusOK, nil)
	if data, err := os.ReadFile(filepath.Join(root, "session.txt")); err != nil || string(data) != "later working tree edit\n" {
		t.Fatalf("undo restore lost the later edit: %q, %v", data, err)
	}
}

func TestSessionCheckpointMissingAndAuthentication(t *testing.T) {
	fake := newWarmFakeACP()
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{Enabled: boolPtr(false)}, []string{"p1"}, fake, nil, false)
	root := dirs["p1"]
	initWorktreeSessionRepo(t, root)
	const sessionID = "checkpoint-missing-session"
	insertHistSession(t, srv.store, sessionID, "p1", root, "", time.Now().UTC())
	endpoint := ts.URL + "/api/v1/sessions/" + sessionID + "/checkpoints"
	for _, route := range []struct{ method, suffix string }{
		{http.MethodGet, ""}, {http.MethodGet, "/turn_missing/diff"}, {http.MethodPost, "/turn_missing/restore"},
	} {
		checkpointAssertError(t, route.method, endpoint+route.suffix, "", http.StatusUnauthorized, CodeUnauthorized)
	}
	checkpointAssertError(t, http.MethodGet, endpoint+"/turn_missing/diff", token, http.StatusNotFound, CodeNotFound)
	checkpointAssertError(t, http.MethodPost, endpoint+"/turn_missing/restore", token, http.StatusNotFound, CodeNotFound)
	checkpointAssertError(t, http.MethodGet, ts.URL+"/api/v1/sessions/absent/checkpoints", token, http.StatusNotFound, CodeNotFound)
	checkpointAssertError(t, http.MethodGet, ts.URL+"/api/v1/sessions/absent/checkpoints/turn_missing/diff", token, http.StatusNotFound, CodeNotFound)
	checkpointAssertError(t, http.MethodPost, ts.URL+"/api/v1/sessions/absent/checkpoints/turn_missing/restore", token, http.StatusNotFound, CodeNotFound)
}

func TestSessionCheckpointRestoreRejectsBusySession(t *testing.T) {
	fake := newWarmFakeACP()
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{Enabled: boolPtr(false)}, []string{"p1"}, fake, nil, false)
	root := dirs["p1"]
	initWorktreeSessionRepo(t, root)
	const sessionID, turnID = "checkpoint-busy-session", "turn_busy"
	insertHistSession(t, srv.store, sessionID, "p1", root, "", time.Now().UTC())
	_, _ = checkpointPairFixture(t, root, sessionID, turnID)
	gitHandlerWrite(t, root, "session.txt", "busy session edit\n")
	endpoint := ts.URL + "/api/v1/sessions/" + sessionID + "/checkpoints/" + turnID + "/restore"

	_, _, err := srv.permQueue.Register(permission.Request{ReqID: "checkpoint-pending", SessionID: sessionID, RPCID: "permission-rpc", ToolName: "edit_file"})
	if err != nil {
		t.Fatal(err)
	}
	checkpointAssertError(t, http.MethodPost, endpoint, token, http.StatusConflict, CodeSessionBusy)
	if pending := srv.permQueue.ListPendingBySession(sessionID); len(pending) != 1 || pending[0].ReqID != "checkpoint-pending" {
		t.Fatalf("rejected restore changed pending permissions: %+v", pending)
	}
	srv.permQueue.CancelSession(sessionID)
	for _, state := range []struct {
		name string
		turn *sessionTurnState
	}{
		{"active prompt", &sessionTurnState{inFlight: 1}},
		{"finishing turn", &sessionTurnState{finishing: true}},
		{"parked turn", &sessionTurnState{parkedWaitingSubagents: true}},
	} {
		t.Run(state.name, func(t *testing.T) {
			srv.turnsMu.Lock()
			srv.activeTurns[sessionID] = state.turn
			srv.turnsMu.Unlock()
			defer func() {
				srv.turnsMu.Lock()
				delete(srv.activeTurns, sessionID)
				srv.turnsMu.Unlock()
			}()
			checkpointAssertError(t, http.MethodPost, endpoint, token, http.StatusConflict, CodeSessionBusy)
		})
	}
	if data, err := os.ReadFile(filepath.Join(root, "session.txt")); err != nil || string(data) != "busy session edit\n" {
		t.Fatalf("busy restore changed the working tree: %q, %v", data, err)
	}
	var list checkpointListResponse
	gitHandlerRequest(t, http.MethodGet, strings.TrimSuffix(endpoint, "/"+turnID+"/restore"), token, nil, http.StatusOK, &list)
	if len(list.Checkpoints) != 1 {
		t.Fatalf("busy restore created an undo checkpoint: %+v", list)
	}

	// A restore owns the same exclusive session gate that prompt uses.
	writer := httptest.NewRecorder()
	release, ok := srv.beginSessionOperation(writer, sessionID, true)
	if !ok {
		t.Fatalf("could not acquire exclusive session operation: %s", writer.Body.String())
	}
	defer release()
	var rejected apiErrorEnvelope
	gitHandlerRequest(t, http.MethodPost, ts.URL+"/api/v1/sessions/"+sessionID+"/prompt", token,
		map[string]any{"text": "concurrent prompt"}, http.StatusConflict, &rejected)
	if rejected.Error.Code != CodeSessionBusy || fake.getSpawnCount(acp.PoolStandard) != 0 {
		t.Fatalf("exclusive checkpoint operation allowed a prompt: %+v", rejected)
	}
	checkpointAssertError(t, http.MethodPost, endpoint, token, http.StatusConflict, CodeSessionBusy)
}

func TestDeleteSessionCleansCheckpointIndexAndPreservesRefs(t *testing.T) {
	fake := newWarmFakeACP()
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{Enabled: boolPtr(false)}, []string{"p1"}, fake, nil, false)
	root := dirs["p1"]
	initWorktreeSessionRepo(t, root)
	const sessionID, turnID = "checkpoint-delete-session", "turn_delete"
	insertHistSession(t, srv.store, sessionID, "p1", root, "", time.Now().UTC())
	_, post := checkpointPairFixture(t, root, sessionID, turnID)
	index := filepath.Join(root, ".git", "tern-checkpoint-indexes", sessionID+".idx")
	if info, err := os.Lstat(index); err != nil || !info.Mode().IsRegular() {
		t.Fatalf("checkpoint did not create its scratch index: %v", err)
	}
	if err := os.WriteFile(index+".lock", []byte("stale checkpoint lock\n"), 0600); err != nil {
		t.Fatal(err)
	}
	gitHandlerRequest(t, http.MethodDelete, ts.URL+"/api/v1/sessions/"+sessionID, token, nil, http.StatusOK, nil)
	for _, path := range []string{index, index + ".lock"} {
		if _, err := os.Lstat(path); !os.IsNotExist(err) {
			t.Fatalf("session deletion retained checkpoint scratch file %s: %v", path, err)
		}
	}
	if got := gitHandlerRun(t, root, "rev-parse", "--verify", post.Ref); got != post.Commit {
		t.Fatalf("session deletion removed the durable checkpoint ref: %s, want %s", got, post.Commit)
	}
}

func TestSessionCheckpointCwdAllowlist(t *testing.T) {
	fake := newWarmFakeACP()
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{Enabled: boolPtr(false)}, []string{"p1", "p2"}, fake, nil, false)
	root := dirs["p1"]
	initWorktreeSessionRepo(t, root)
	initWorktreeSessionRepo(t, dirs["p2"])
	srv.cfgMu.Lock()
	srv.cfg.Projects = append(srv.cfg.Projects, config.ProjectConfig{ID: "nongit", Name: "Non-Git", Path: dirs[warmNoProjectID]})
	srv.cfgMu.Unlock()
	verified := createWorktreeSessionFixture(t, root, "checkpoint-verified")
	foreign := createWorktreeSessionFixture(t, dirs["p2"], "checkpoint-foreign")
	unregistered := filepath.Join(root, ".worktrees", "checkpoint-unregistered")
	outside := filepath.Join(filepath.Dir(root), "checkpoint-outside")
	for _, dir := range []string{unregistered, outside} {
		if err := os.MkdirAll(dir, 0755); err != nil {
			t.Fatal(err)
		}
	}
	for i, tc := range []struct {
		name, projectID, cwd string
		allowed              bool
	}{
		{"project root", "p1", root, true},
		{"verified worktree", "p1", verified.Path, true},
		{"projectless project fallback", "", root, true},
		{"projectless verified worktree fallback", "", verified.Path, true},
		{"projectless non-Git project fallback", "", dirs[warmNoProjectID], true},
		{"non-Git project", "nongit", dirs[warmNoProjectID], true},
		{"unregistered worktree", "p1", unregistered, false},
		{"projectless unregistered worktree", "", unregistered, false},
		{"outside project", "p1", outside, false},
		{"projectless outside allowlist", "", outside, false},
		{"foreign project worktree", "p1", foreign.Path, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			sid := fmt.Sprintf("checkpoint-path-%d", i)
			insertHistSession(t, srv.store, sid, tc.projectID, tc.cwd, "", time.Now().UTC())
			endpoint := ts.URL + "/api/v1/sessions/" + sid + "/checkpoints"
			if !tc.allowed {
				checkpointAssertError(t, http.MethodGet, endpoint, token, http.StatusForbidden, CodeForbiddenPath)
				checkpointAssertError(t, http.MethodGet, endpoint+"/turn_missing/diff", token, http.StatusForbidden, CodeForbiddenPath)
				checkpointAssertError(t, http.MethodPost, endpoint+"/turn_missing/restore", token, http.StatusForbidden, CodeForbiddenPath)
				return
			}
			var list checkpointListResponse
			if config.PathsEqual(tc.cwd, dirs[warmNoProjectID]) {
				gitHandlerRequest(t, http.MethodGet, endpoint, token, nil, http.StatusOK, &list)
				if list.SessionID != sid || list.Checkpoints == nil || len(list.Checkpoints) != 0 {
					t.Fatalf("non-Git session must return an empty JSON array: %+v", list)
				}
				return
			}
			info := checkpointCaptureFixture(t, tc.cwd, sid, "turn_allowed", "", "post")
			gitHandlerRequest(t, http.MethodGet, endpoint, token, nil, http.StatusOK, &list)
			if list.SessionID != sid || len(list.Checkpoints) != 1 || list.Checkpoints[0].Commit != info.Commit {
				t.Fatalf("allowed checkpoint cwd returned the wrong checkpoint: %+v", list)
			}
			gitHandlerRequest(t, http.MethodGet, endpoint+"/turn_allowed/diff", token, nil, http.StatusOK, nil)
			gitHandlerRequest(t, http.MethodPost, endpoint+"/turn_allowed/restore", token, nil, http.StatusOK, nil)
		})
	}
}

// checkpointPromptWorker uses the same pipe-backed process factory as the other
// server lifecycle tests, with a Go callback at the official session/prompt boundary.
func checkpointPromptWorker(sessionID string, onPrompt func(string) error) acp.ProcessFactory {
	return func(_ string, opts acp.RPCOptions) (*acp.RPCClient, error) {
		stdin, bridgeStdin := io.Pipe()
		bridgeStdout, stdout := io.Pipe()
		go func() {
			defer stdin.Close()
			defer stdout.Close()
			decoder, encoder := json.NewDecoder(stdin), json.NewEncoder(stdout)
			cwd := ""
			for {
				var request struct {
					ID     json.RawMessage `json:"id"`
					Method string          `json:"method"`
					Params struct {
						SessionID string `json:"sessionId"`
						Cwd       string `json:"cwd"`
					} `json:"params"`
				}
				if decoder.Decode(&request) != nil {
					return
				}
				if len(request.ID) == 0 {
					continue
				}
				response := map[string]any{"jsonrpc": "2.0", "id": request.ID}
				result := map[string]any{}
				switch request.Method {
				case "initialize":
					result["protocolVersion"] = 1
					result["agentCapabilities"] = map[string]any{"loadSession": true}
				case "session/list":
					result["sessions"] = []any{}
				case "session/new", "session/load", "session/resume":
					cwd = request.Params.Cwd
					result["sessionId"] = sessionID
				case "session/prompt":
					if request.Params.SessionID != sessionID || cwd == "" {
						response["error"] = map[string]any{"code": -32602, "message": "session must be loaded before prompt"}
					} else if onPrompt != nil {
						if err := onPrompt(cwd); err != nil {
							response["error"] = map[string]any{"code": -32603, "message": err.Error()}
						}
					}
					result["stopReason"] = "end_turn"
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

func setupCheckpointPromptServer(t *testing.T, factory acp.ProcessFactory) (*httptest.Server, *Server, string, string) {
	t.Helper()
	tmp := t.TempDir()
	root := filepath.Join(tmp, "project")
	dataDir := filepath.Join(tmp, "data")
	uploadDir := filepath.Join(tmp, "uploads")
	for _, dir := range []string{root, dataDir, uploadDir} {
		if err := os.MkdirAll(dir, 0755); err != nil {
			t.Fatal(err)
		}
	}
	token, tokenHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	cfg := &config.Config{
		Server:   config.ServerConfig{Name: "checkpoint-test", Listen: "127.0.0.1:0", TokenSHA256: tokenHash},
		Agy:      config.AgyConfig{WarmPool: config.WarmPoolConfig{Enabled: boolPtr(false)}},
		Storage:  config.StorageConfig{DataDir: dataDir, UploadDir: uploadDir, MaxUploadMB: 5, AttachmentTTLHours: 168},
		Projects: []config.ProjectConfig{{ID: "demo", Name: "Demo", Path: root}},
	}
	st, err := store.Open(filepath.Join(dataDir, "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })
	srv := New(Options{Config: cfg, Store: st, ProcessFactory: factory})
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatal(err)
	}
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() { ts.Close(); srv.Shutdown() })
	return ts, srv, token, root
}

func TestRunTurnCapturesCheckpointBeforePromptAndPublishesCompletedCheckpoint(t *testing.T) {
	const sessionID = "checkpoint-prompt-session"
	turnIDs := make(chan string, 1)
	checked := make(chan error, 1)
	factory := checkpointPromptWorker(sessionID, func(cwd string) error {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		var turnID string
		select {
		case turnID = <-turnIDs:
		case <-ctx.Done():
			checked <- ctx.Err()
			return ctx.Err()
		}
		pre, err := fsgit.GetCheckpointDiff(ctx, cwd, sessionID, turnID+"_pre", "")
		if err == nil && (pre == nil || pre.FilesChanged != 0) {
			err = fmt.Errorf("unexpected pre-prompt checkpoint: %+v", pre)
		}
		if err == nil {
			err = os.WriteFile(filepath.Join(cwd, "session.txt"), []byte("prompt changed this file\n"), 0644)
		}
		checked <- err
		return err
	})
	ts, srv, token, root := setupCheckpointPromptServer(t, factory)
	initWorktreeSessionRepo(t, root)
	if got := createLifecycleTestSession(t, ts.URL, token); got != sessionID {
		t.Fatalf("created session %s, want %s", got, sessionID)
	}
	var accepted struct {
		TurnID   string `json:"turn_id"`
		Accepted bool   `json:"accepted"`
	}
	gitHandlerRequest(t, http.MethodPost, ts.URL+"/api/v1/sessions/"+sessionID+"/prompt", token,
		map[string]any{"text": "edit the fixture"}, http.StatusAccepted, &accepted)
	if !accepted.Accepted || accepted.TurnID == "" {
		t.Fatalf("prompt was not accepted: %+v", accepted)
	}
	turnIDs <- accepted.TurnID
	select {
	case err := <-checked:
		if err != nil {
			t.Fatalf("pre-prompt checkpoint verification: %v", err)
		}
	case <-time.After(15 * time.Second):
		t.Fatal("ACP prompt callback did not run")
	}
	events := waitForSessionEventContains(t, ts.URL, sessionID, token, 0, "turn.completed", "", 15*time.Second)
	var completed struct {
		TurnID            string                `json:"turn_id"`
		ChangedFilesCount int                   `json:"changed_files_count"`
		Checkpoint        *fsgit.CheckpointInfo `json:"checkpoint"`
	}
	var checkpoint *fsgit.CheckpointInfo
	var checkpointSeq, completedSeq int64
	for _, event := range events {
		switch event.Type {
		case "turn.checkpoint":
			var info fsgit.CheckpointInfo
			if err := json.Unmarshal(event.Payload, &info); err != nil {
				t.Fatal(err)
			}
			checkpoint, checkpointSeq = &info, event.Seq
		case "turn.completed":
			if err := json.Unmarshal(event.Payload, &completed); err != nil {
				t.Fatal(err)
			}
			completedSeq = event.Seq
		case "turn.failed":
			t.Fatalf("checkpoint-enabled prompt failed: %s", event.Payload)
		}
	}
	if completed.TurnID != accepted.TurnID || completed.ChangedFilesCount != 1 || completed.Checkpoint == nil || checkpoint == nil ||
		!reflect.DeepEqual(completed.Checkpoint, checkpoint) || checkpoint.TurnID != accepted.TurnID || checkpoint.Phase != "post" ||
		checkpoint.FilesChanged != 1 || checkpoint.Additions != 1 || checkpoint.Deletions != 1 || checkpointSeq >= completedSeq {
		t.Fatalf("checkpoint publication mismatch: checkpoint=%+v seq=%d, completed=%+v seq=%d", checkpoint, checkpointSeq, completed, completedSeq)
	}
	var diff fsgit.CheckpointDiffResult
	gitHandlerRequest(t, http.MethodGet, ts.URL+"/api/v1/sessions/"+sessionID+"/checkpoints/"+accepted.TurnID+"/diff", token, nil, http.StatusOK, &diff)
	if diff.BaseCommit != checkpoint.BaseCommit || diff.Commit != checkpoint.Commit || !strings.Contains(diff.Diff, "+prompt changed this file") {
		t.Fatalf("published checkpoint cannot be diffed: %+v", diff)
	}
	waitWarmCond(t, 5*time.Second, "checkpoint turn becomes idle", func() bool { return !srv.hasActiveTurn(sessionID) })
}

func TestRunTurnNonGitStillCompletesWithoutCheckpoint(t *testing.T) {
	const sessionID = "checkpoint-nongit-session"
	ts, srv, token, _ := setupCheckpointPromptServer(t, checkpointPromptWorker(sessionID, nil))
	createLifecycleTestSession(t, ts.URL, token)
	gitHandlerRequest(t, http.MethodPost, ts.URL+"/api/v1/sessions/"+sessionID+"/prompt", token,
		map[string]any{"text": "answer without editing files"}, http.StatusAccepted, nil)
	events := waitForSessionEventContains(t, ts.URL, sessionID, token, 0, "turn.completed", "", 15*time.Second)
	for _, event := range events {
		if event.Type == "turn.checkpoint" || event.Type == "turn.failed" {
			t.Fatalf("non-Git prompt produced %s: %s", event.Type, event.Payload)
		}
		if event.Type == "turn.completed" {
			var payload map[string]json.RawMessage
			if err := json.Unmarshal(event.Payload, &payload); err != nil {
				t.Fatal(err)
			}
			if checkpoint, ok := payload["checkpoint"]; ok && string(checkpoint) != "null" {
				t.Fatalf("non-Git turn completed with a checkpoint: %s", event.Payload)
			}
		}
	}
	var list checkpointListResponse
	gitHandlerRequest(t, http.MethodGet, ts.URL+"/api/v1/sessions/"+sessionID+"/checkpoints", token, nil, http.StatusOK, &list)
	if list.SessionID != sessionID || list.Checkpoints == nil || len(list.Checkpoints) != 0 {
		t.Fatalf("non-Git checkpoint list must be an empty array: %+v", list)
	}
	waitWarmCond(t, 5*time.Second, "non-Git checkpoint turn becomes idle", func() bool { return !srv.hasActiveTurn(sessionID) })
}
