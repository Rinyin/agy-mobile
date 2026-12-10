package server

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/fsgit"
	"agy-bridge/internal/store"
)

func runWorktreeSessionGit(t *testing.T, dir string, args ...string) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	gitArgs := []string{
		"-c", "core.hooksPath=" + filepath.Join(dir, "disabled-hooks"),
		"-c", "core.fsmonitor=false",
		"-c", "commit.gpgsign=false",
	}
	cmd := exec.CommandContext(ctx, "git", append(gitArgs, args...)...)
	cmd.Dir = dir
	for _, entry := range os.Environ() {
		key, _, _ := strings.Cut(entry, "=")
		if !strings.HasPrefix(strings.ToUpper(key), "GIT_") {
			cmd.Env = append(cmd.Env, entry)
		}
	}
	cmd.Env = append(cmd.Env,
		"GIT_CONFIG_GLOBAL="+os.DevNull,
		"GIT_CONFIG_SYSTEM="+os.DevNull,
		"GIT_CONFIG_NOSYSTEM=1",
		"GIT_TERMINAL_PROMPT=0",
		"GIT_AUTHOR_NAME=Worktree Session Tester",
		"GIT_AUTHOR_EMAIL=worktree-session@example.test",
		"GIT_COMMITTER_NAME=Worktree Session Tester",
		"GIT_COMMITTER_EMAIL=worktree-session@example.test",
	)
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("git %v failed: %v (%s)", args, err, out)
	}
}

func initWorktreeSessionRepo(t *testing.T, root string) {
	t.Helper()
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("git is unavailable")
	}
	if err := os.WriteFile(filepath.Join(root, "session.txt"), []byte("session fixture\n"), 0644); err != nil {
		t.Fatal(err)
	}
	runWorktreeSessionGit(t, root, "init", "--initial-branch=main")
	runWorktreeSessionGit(t, root, "add", "--", "session.txt")
	runWorktreeSessionGit(t, root, "commit", "-m", "Initial session fixture")
}

func createWorktreeSessionFixture(t *testing.T, root, name string) *fsgit.WorktreeInfo {
	t.Helper()
	wt, err := fsgit.CreateWorktree(context.Background(), root, fsgit.CreateWorktreeOptions{
		Name: name, CreateBranch: true,
	})
	if err != nil {
		t.Fatalf("CreateWorktree(%s): %v", name, err)
	}
	return wt
}

func TestWorktreeSessionUsesVerifiedCwdAndBypassesWarmPool(t *testing.T) {
	for _, tc := range []struct {
		name    string
		pool    string
		sandbox bool
	}{
		{name: "standard", pool: acp.PoolStandard},
		{name: "sandbox", pool: acp.PoolSandbox, sandbox: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			fake := newWarmFakeACP()
			ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{
				InitialIdle: intPtr(0), MinIdle: intPtr(0), MaxOverflow: intPtr(1),
			}, []string{"p1"}, fake, nil, true)
			root := dirs["p1"]
			initWorktreeSessionRepo(t, root)
			wt := createWorktreeSessionFixture(t, root, "Session Workspace")

			if status := srv.warmPool.Hint(tc.pool, "p1", root); status != "queued" {
				t.Fatalf("prewarm status %q, want queued", status)
			}
			waitWarmCond(t, 5*time.Second, "project-root warm session ready", func() bool {
				return srv.warmPool.Snapshot().ReadyCount == 1
			})
			beforeWarm := srv.warmPool.Snapshot()
			beforeReqs := fake.getNewReqs()
			if len(beforeReqs) != 1 || beforeReqs[0].Pool != tc.pool || !config.PathsEqual(beforeReqs[0].Cwd, root) {
				t.Fatalf("unexpected prewarm requests: %+v", beforeReqs)
			}
			srv.warmPool.mu.Lock()
			warmID := srv.warmPool.slots[0].sessionID
			srv.warmPool.mu.Unlock()
			if warmID != beforeReqs[0].SessionID {
				t.Fatalf("ready warm ID %q, want %q", warmID, beforeReqs[0].SessionID)
			}

			body, err := json.Marshal(map[string]any{
				"project_id": "p1", "worktree_path": wt.Path,
				"sandbox": tc.sandbox, "title": "Worktree session",
			})
			if err != nil {
				t.Fatal(err)
			}
			resp := doReq(t, http.MethodPost, ts.URL+"/api/v1/sessions", token, bytes.NewReader(body), "application/json")
			defer resp.Body.Close()
			if resp.StatusCode != http.StatusCreated {
				data, _ := io.ReadAll(resp.Body)
				t.Fatalf("status %d, want 201: %s", resp.StatusCode, data)
			}
			var got struct {
				SessionID string        `json:"session_id"`
				Session   store.Session `json:"session"`
			}
			if err := json.NewDecoder(resp.Body).Decode(&got); err != nil {
				t.Fatal(err)
			}
			if got.SessionID == "" || got.Session.SessionID != got.SessionID || got.Session.ProjectID != "p1" ||
				!config.PathsEqual(got.Session.Cwd, wt.Path) || got.Session.Pool != tc.pool ||
				got.Session.Title != "Worktree session" || got.Session.Status != store.StatusIdle {
				t.Fatalf("unexpected worktree session: %+v", got)
			}
			reqs := fake.getNewReqs()
			if len(reqs) != len(beforeReqs)+1 {
				t.Fatalf("session/new requests = %d, want %d: %+v", len(reqs), len(beforeReqs)+1, reqs)
			}
			last := reqs[len(reqs)-1]
			if last.SessionID != got.SessionID || last.Pool != tc.pool || !config.PathsEqual(last.Cwd, wt.Path) || len(last.AdditionalDirs) != 0 {
				t.Fatalf("ACP session/new did not target the verified worktree: %+v", last)
			}
			if got.SessionID == beforeReqs[0].SessionID {
				t.Fatal("worktree session claimed the project-root warm session")
			}
			if afterWarm := srv.warmPool.Snapshot(); !reflect.DeepEqual(afterWarm, beforeWarm) {
				t.Fatalf("worktree session changed warm pool: before=%+v after=%+v", beforeWarm, afterWarm)
			}
			srv.warmPool.mu.Lock()
			retainedWarmID := ""
			if len(srv.warmPool.slots) == 1 && !srv.warmPool.slots[0].claimed && !srv.warmPool.slots[0].evicted {
				retainedWarmID = srv.warmPool.slots[0].sessionID
			}
			srv.warmPool.mu.Unlock()
			if retainedWarmID != warmID {
				t.Fatalf("retained warm ID %q, want %q", retainedWarmID, warmID)
			}
			stored, err := srv.store.GetSession(context.Background(), got.SessionID)
			if err != nil {
				t.Fatal(err)
			}
			if stored == nil {
				t.Fatalf("created session %q is missing from the store", got.SessionID)
			}
			if stored.ProjectID != "p1" || stored.Pool != tc.pool || !config.PathsEqual(stored.Cwd, wt.Path) {
				t.Fatalf("stored session did not retain verified worktree cwd: %+v", stored)
			}
			if closed := fake.getClosedIDs(); len(closed) != 0 {
				t.Fatalf("worktree session disposed warm sessions: %v", closed)
			}
		})
	}
}

func TestWorktreeSessionRejectsUnverifiedAndEscapedPaths(t *testing.T) {
	fake := newWarmFakeACP()
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{
		Enabled: boolPtr(false),
	}, []string{"p1", "p2"}, fake, nil, false)
	root := dirs["p1"]
	initWorktreeSessionRepo(t, root)
	initWorktreeSessionRepo(t, dirs["p2"])
	wt := createWorktreeSessionFixture(t, root, "Verified")
	foreign := createWorktreeSessionFixture(t, dirs["p2"], "Foreign")
	ordinary := filepath.Join(root, "ordinary")
	unregistered := filepath.Join(root, ".worktrees", "unregistered")
	outside := filepath.Join(filepath.Dir(root), "outside")
	prefixSibling := filepath.Join(root, ".worktrees-other", "candidate")
	for _, dir := range []string{ordinary, unregistered, outside, prefixSibling} {
		if err := os.MkdirAll(dir, 0755); err != nil {
			t.Fatal(err)
		}
	}
	// A real registered worktree still requires the managed .worktrees boundary.
	externalWorktree := filepath.Join(filepath.Dir(root), "external-worktree")
	runWorktreeSessionGit(t, root, "worktree", "add", "-b", "external-session", "--", externalWorktree, "HEAD")
	// Registration alone does not authenticate a marker pointing at an unrelated admin directory.
	tampered := createWorktreeSessionFixture(t, root, "Tampered")
	dotGit := filepath.Join(tampered.Path, ".git")
	if err := os.Remove(dotGit); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(dotGit, []byte("gitdir: "+outside+"\n"), 0644); err != nil {
		t.Fatal(err)
	}
	sep := string(os.PathSeparator)
	escaped := filepath.Join(root, ".worktrees") + sep + ".." + sep + ".." + sep + "outside"

	for _, tc := range []struct {
		name, projectID, path string
		status                int
		code                  string
	}{
		{name: "missing project", path: wt.Path, status: http.StatusBadRequest, code: CodeBadRequest},
		{name: "projectless alias", projectID: "__none__", path: wt.Path, status: http.StatusBadRequest, code: CodeBadRequest},
		{name: "unknown project", projectID: "absent", path: wt.Path, status: http.StatusNotFound, code: CodeNotFound},
		{name: "main checkout", projectID: "p1", path: root, status: http.StatusBadRequest, code: CodeBadRequest},
		{name: "ordinary directory", projectID: "p1", path: ordinary, status: http.StatusBadRequest, code: CodeBadRequest},
		{name: "missing worktree", projectID: "p1", path: filepath.Join(root, ".worktrees", "missing"), status: http.StatusNotFound, code: CodeNotFound},
		{name: "unregistered directory", projectID: "p1", path: unregistered, status: http.StatusNotFound, code: CodeNotFound},
		{name: "outside directory", projectID: "p1", path: outside, status: http.StatusBadRequest, code: CodeBadRequest},
		{name: "parent traversal", projectID: "p1", path: escaped, status: http.StatusBadRequest, code: CodeBadRequest},
		{name: "managed prefix sibling", projectID: "p1", path: prefixSibling, status: http.StatusBadRequest, code: CodeBadRequest},
		{name: "registered outside managed root", projectID: "p1", path: externalWorktree, status: http.StatusBadRequest, code: CodeBadRequest},
		{name: "other project worktree", projectID: "p1", path: foreign.Path, status: http.StatusBadRequest, code: CodeBadRequest},
		{name: "tampered marker", projectID: "p1", path: tampered.Path, status: http.StatusBadRequest, code: CodeBadRequest},
	} {
		t.Run(tc.name, func(t *testing.T) {
			body, err := json.Marshal(map[string]any{
				"project_id": tc.projectID, "worktree_path": tc.path,
			})
			if err != nil {
				t.Fatal(err)
			}
			resp := doReq(t, http.MethodPost, ts.URL+"/api/v1/sessions", token, bytes.NewReader(body), "application/json")
			defer resp.Body.Close()
			if resp.StatusCode != tc.status {
				data, _ := io.ReadAll(resp.Body)
				t.Fatalf("status %d, want %d: %s", resp.StatusCode, tc.status, data)
			}
			var got apiErrorEnvelope
			if err := json.NewDecoder(resp.Body).Decode(&got); err != nil {
				t.Fatal(err)
			}
			if got.Error.Code != tc.code || strings.TrimSpace(got.Error.Message) == "" {
				t.Fatalf("error = %+v, want code %s with a message", got.Error, tc.code)
			}
			if reqs := fake.getNewReqs(); len(reqs) != 0 {
				t.Fatalf("rejected worktree path reached ACP session/new: %+v", reqs)
			}
			if fake.getSpawnCount(acp.PoolStandard) != 0 || fake.getSpawnCount(acp.PoolSandbox) != 0 {
				t.Fatal("rejected worktree path started an ACP process")
			}
			sessions, err := srv.store.ListSessions(context.Background(), "")
			if err != nil {
				t.Fatal(err)
			}
			if len(sessions) != 0 {
				t.Fatalf("rejected worktree path persisted sessions: %+v", sessions)
			}
			seq, err := srv.store.LatestSeq(context.Background())
			if err != nil {
				t.Fatal(err)
			}
			if seq != 0 {
				t.Fatalf("rejected worktree path persisted events: latest seq %d", seq)
			}
		})
	}
}
