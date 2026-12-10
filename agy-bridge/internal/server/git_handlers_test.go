package server

import (
	"bytes"
	"context"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"

	"agy-bridge/internal/config"
	"agy-bridge/internal/fsgit"
)

func setupGitHandlerServer(t *testing.T) (*httptest.Server, *Server, string, string) {
	t.Helper()
	t.Setenv("GIT_AUTHOR_NAME", "Tester")
	t.Setenv("GIT_AUTHOR_EMAIL", "t@example.com")
	t.Setenv("GIT_COMMITTER_NAME", "Tester")
	t.Setenv("GIT_COMMITTER_EMAIL", "t@example.com")
	t.Setenv("GIT_CONFIG_GLOBAL", os.DevNull)
	t.Setenv("GIT_CONFIG_NOSYSTEM", "1")
	ts, srv, token, root := setupTestServer(t)
	gitHandlerRun(t, root, "config", "user.name", "Tester")
	gitHandlerRun(t, root, "config", "user.email", "t@example.com")
	gitHandlerRun(t, root, "config", "commit.gpgsign", "false")
	gitHandlerRun(t, root, "config", "core.autocrlf", "false")

	// The shared server fixture also creates file-preview fixtures. Keep them
	// out of Git status so each test can assert the exact index and worktree.
	f, err := os.OpenFile(filepath.Join(root, ".git", "info", "exclude"), os.O_APPEND|os.O_WRONLY, 0644)
	if err != nil {
		t.Fatal(err)
	}
	_, writeErr := f.WriteString("\nbin.dat\nevil_link\nevil_link_dir/\n")
	closeErr := f.Close()
	if writeErr != nil || closeErr != nil {
		t.Fatalf("exclude fixture files: write %v, close %v", writeErr, closeErr)
	}
	return ts, srv, token, root
}

func gitHandlerRun(t *testing.T, dir string, args ...string) string {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	gitArgs := []string{"-c", "core.hooksPath=" + os.DevNull, "-c", "commit.gpgsign=false", "-c", "core.autocrlf=false"}
	cmd := exec.CommandContext(ctx, "git", append(gitArgs, args...)...)
	cmd.Dir = dir
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("git %v in %s: %v (%s)", args, dir, err, out)
	}
	return strings.TrimSpace(string(out))
}

func gitHandlerRequest(t *testing.T, method, endpoint, token string, body any, wantStatus int, out any) {
	t.Helper()
	var reader io.Reader
	contentType := ""
	if body != nil {
		encoded, err := json.Marshal(body)
		if err != nil {
			t.Fatal(err)
		}
		reader = bytes.NewReader(encoded)
		contentType = "application/json"
	}
	resp := doReq(t, method, endpoint, token, reader, contentType)
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != wantStatus {
		t.Fatalf("%s %s: status %d, want %d: %s", method, endpoint, resp.StatusCode, wantStatus, raw)
	}
	if !strings.HasPrefix(resp.Header.Get("Content-Type"), "application/json") || !json.Valid(raw) {
		t.Fatalf("%s %s: expected JSON response, got %q: %s", method, endpoint, resp.Header.Get("Content-Type"), raw)
	}
	if out != nil {
		if err := json.Unmarshal(raw, out); err != nil {
			t.Fatalf("decode %s %s: %v (%s)", method, endpoint, err, raw)
		}
	}
}

func gitHandlerQuery(scope string, values url.Values) string {
	if values == nil {
		values = url.Values{}
	}
	if scope != "" {
		values.Set("worktree_path", scope)
	}
	if encoded := values.Encode(); encoded != "" {
		return "?" + encoded
	}
	return ""
}

func gitHandlerBody(scope string, body map[string]any) map[string]any {
	if scope != "" {
		body["worktree_path"] = scope
	}
	return body
}

func gitHandlerCreateWorktree(t *testing.T, baseURL, token, name string) fsgit.WorktreeInfo {
	t.Helper()
	var got struct {
		Worktree fsgit.WorktreeInfo `json:"worktree"`
	}
	gitHandlerRequest(t, http.MethodPost, baseURL+"/api/v1/projects/demo/worktrees", token,
		map[string]any{"name": name}, http.StatusCreated, &got)
	if got.Worktree.Path == "" || !got.Worktree.Managed || got.Worktree.IsMain || got.Worktree.Dirty || got.Worktree.DirtyCount != 0 {
		t.Fatalf("unexpected created worktree: %+v", got.Worktree)
	}
	return got.Worktree
}

func gitHandlerStatus(t *testing.T, baseURL, token, scope string) *fsgit.GitStatusResult {
	t.Helper()
	var status fsgit.GitStatusResult
	gitHandlerRequest(t, http.MethodGet, baseURL+"/api/v1/projects/demo/git/status"+gitHandlerQuery(scope, nil), token, nil, http.StatusOK, &status)
	return &status
}

func gitHandlerAssertStatus(t *testing.T, status *fsgit.GitStatusResult, branch string, staged, unstaged, untracked []string) {
	t.Helper()
	if status == nil {
		t.Fatal("missing status")
	}
	paths := func(entries []fsgit.GitFileChange) []string {
		got := make([]string, 0, len(entries))
		for _, entry := range entries {
			got = append(got, entry.Path)
		}
		slices.Sort(got)
		return got
	}
	dirtyCount := len(staged) + len(unstaged) + len(untracked)
	if status.Branch != branch || status.Clean != (dirtyCount == 0) || status.DirtyCount != dirtyCount ||
		!slices.Equal(paths(status.Staged), staged) || !slices.Equal(paths(status.Unstaged), unstaged) || !slices.Equal(paths(status.Untracked), untracked) {
		t.Fatalf("unexpected status for %s: %+v; want staged %v, unstaged %v, untracked %v", branch, status, staged, unstaged, untracked)
	}
}

func gitHandlerWrite(t *testing.T, dir, path, content string) {
	t.Helper()
	if err := os.WriteFile(filepath.Join(dir, path), []byte(content), 0644); err != nil {
		t.Fatal(err)
	}
}

func TestProjectWorktreeHTTPContract(t *testing.T) {
	ts, _, token, root := setupGitHandlerServer(t)
	root, err := filepath.EvalSymlinks(root)
	if err != nil {
		t.Fatal(err)
	}
	endpoint := ts.URL + "/api/v1/projects/demo/worktrees"
	initialHead := gitHandlerRun(t, root, "rev-parse", "HEAD")
	initialBranch := gitHandlerRun(t, root, "branch", "--show-current")
	var list struct {
		ProjectID string               `json:"project_id"`
		Worktrees []fsgit.WorktreeInfo `json:"worktrees"`
	}
	gitHandlerRequest(t, http.MethodGet, endpoint, token, nil, http.StatusOK, &list)
	if list.ProjectID != "demo" || len(list.Worktrees) != 1 || !list.Worktrees[0].IsMain || list.Worktrees[0].Managed ||
		!config.PathsEqual(list.Worktrees[0].Path, root) || list.Worktrees[0].Head != initialHead || list.Worktrees[0].Branch != initialBranch || list.Worktrees[0].Dirty {
		t.Fatalf("unexpected initial worktree list: %+v", list)
	}

	// Omitting create_branch must create a branch, including its default name.
	wt := gitHandlerCreateWorktree(t, ts.URL, token, "Feature One")
	if wt.Slug != "feature-one" || wt.Branch != "tern/feature-one" || wt.Head != initialHead ||
		!config.PathsEqual(wt.Path, filepath.Join(root, ".worktrees", "feature-one")) {
		t.Fatalf("unexpected default worktree: %+v", wt)
	}
	if got := gitHandlerRun(t, wt.Path, "branch", "--show-current"); got != wt.Branch {
		t.Fatalf("worktree branch %q, want %q", got, wt.Branch)
	}
	gitHandlerAssertStatus(t, gitHandlerStatus(t, ts.URL, token, ""), initialBranch, nil, nil, nil)

	var duplicate apiErrorEnvelope
	gitHandlerRequest(t, http.MethodPost, endpoint, token, map[string]any{"name": "Feature One"}, http.StatusConflict, &duplicate)
	if duplicate.Error.Code != CodeConflict {
		t.Fatalf("duplicate error: %+v", duplicate)
	}
	gitHandlerWrite(t, wt.Path, "hello.go", "package main\n// worktree edit\nfunc main() {}\n")
	gitHandlerWrite(t, wt.Path, "worktree-only.txt", "untracked worktree file\n")
	gitHandlerRequest(t, http.MethodGet, endpoint, token, nil, http.StatusOK, &list)
	if list.ProjectID != "demo" || len(list.Worktrees) != 2 {
		t.Fatalf("unexpected linked worktree list: %+v", list)
	}
	foundManaged := false
	for _, entry := range list.Worktrees {
		if config.PathsEqual(entry.Path, wt.Path) {
			foundManaged = true
			if !entry.Managed || entry.IsMain || !entry.Dirty || entry.DirtyCount != 2 || entry.Branch != wt.Branch || entry.Slug != wt.Slug {
				t.Fatalf("unexpected dirty worktree: %+v", entry)
			}
		} else if !entry.IsMain || entry.Dirty || entry.DirtyCount != 0 {
			t.Fatalf("project root changed with worktree: %+v", entry)
		}
	}
	if !foundManaged {
		t.Fatal("created worktree is missing from list")
	}
	deleteURL := endpoint + "?" + url.Values{"path": {wt.Path}}.Encode()
	var dirty apiErrorEnvelope
	gitHandlerRequest(t, http.MethodDelete, deleteURL, token, nil, http.StatusConflict, &dirty)
	if dirty.Error.Code != CodeConflict {
		t.Fatalf("dirty worktree error: %+v", dirty)
	}
	if data, err := os.ReadFile(filepath.Join(wt.Path, "worktree-only.txt")); err != nil || string(data) != "untracked worktree file\n" {
		t.Fatalf("refused deletion changed worktree: %q, %v", data, err)
	}
	var removed struct {
		Removed bool   `json:"removed"`
		Path    string `json:"path"`
	}
	gitHandlerRequest(t, http.MethodDelete, deleteURL+"&force=true&delete_branch=true", token, nil, http.StatusOK, &removed)
	if !removed.Removed || !config.PathsEqual(removed.Path, wt.Path) {
		t.Fatalf("unexpected deletion result: %+v", removed)
	}
	if _, err := os.Lstat(wt.Path); !os.IsNotExist(err) {
		t.Fatalf("worktree directory remains: %v", err)
	}
	if got := gitHandlerRun(t, root, "branch", "--list", wt.Branch); got != "" {
		t.Fatalf("delete_branch left branch: %q", got)
	}
	if got := gitHandlerRun(t, root, "rev-parse", "HEAD"); got != initialHead {
		t.Fatalf("root HEAD changed: %s", got)
	}
	gitHandlerAssertStatus(t, gitHandlerStatus(t, ts.URL, token, ""), initialBranch, nil, nil, nil)
	gitHandlerRequest(t, http.MethodGet, endpoint, token, nil, http.StatusOK, &list)
	if len(list.Worktrees) != 1 || !list.Worktrees[0].IsMain {
		t.Fatalf("removed worktree is still registered: %+v", list)
	}

	// Explicit false must reuse an existing branch rather than trying to create it.
	gitHandlerRun(t, root, "branch", "existing-topic")
	var existing struct {
		Worktree fsgit.WorktreeInfo `json:"worktree"`
	}
	gitHandlerRequest(t, http.MethodPost, endpoint, token,
		map[string]any{"name": "Existing Topic", "branch": "existing-topic", "create_branch": false}, http.StatusCreated, &existing)
	if existing.Worktree.Branch != "existing-topic" || !existing.Worktree.Managed || existing.Worktree.Head != initialHead {
		t.Fatalf("unexpected existing-branch worktree: %+v", existing)
	}
	gitHandlerRequest(t, http.MethodDelete, endpoint+"?"+url.Values{"path": {existing.Worktree.Path}}.Encode(), token, nil, http.StatusOK, &removed)
	if !removed.Removed || !config.PathsEqual(removed.Path, existing.Worktree.Path) || gitHandlerRun(t, root, "branch", "--list", "existing-topic") == "" {
		t.Fatalf("clean deletion should retain its branch: %+v", removed)
	}
}

func TestProjectGitHTTPIsolation(t *testing.T) {
	for _, scoped := range []bool{false, true} {
		name := "project root"
		if scoped {
			name = "managed worktree"
		}
		t.Run(name, func(t *testing.T) {
			ts, _, token, root := setupGitHandlerServer(t)
			wt := gitHandlerCreateWorktree(t, ts.URL, token, "Scoped Git")
			rootBranch := gitHandlerRun(t, root, "branch", "--show-current")
			initialHead := gitHandlerRun(t, root, "rev-parse", "HEAD")
			targetDir, targetScope, targetBranch := root, "", rootBranch
			otherDir, otherScope, otherBranch := wt.Path, wt.Path, wt.Branch
			if scoped {
				targetDir, targetScope, targetBranch = wt.Path, wt.Path, wt.Branch
				otherDir, otherScope, otherBranch = root, "", rootBranch
			}
			gitURL := ts.URL + "/api/v1/projects/demo/git/"
			original := "package main\nfunc main() {}\n"
			otherContent := "package main\n// other workspace change\nfunc main() {}\n"
			targetContent := "package main\n// target workspace change\nfunc main() {}\n"
			gitHandlerWrite(t, otherDir, "hello.go", otherContent)
			gitHandlerWrite(t, otherDir, "other-only.txt", "other workspace file\n")
			gitHandlerRun(t, otherDir, "add", "hello.go")
			otherStatus := gitHandlerStatus(t, ts.URL, token, otherScope)
			gitHandlerAssertStatus(t, otherStatus, otherBranch, []string{"hello.go"}, nil, []string{"other-only.txt"})
			otherIndex := gitHandlerRun(t, otherDir, "diff", "--cached", "--", "hello.go")
			assertOtherUnchanged := func(t *testing.T) {
				t.Helper()
				if got := gitHandlerStatus(t, ts.URL, token, otherScope); !reflect.DeepEqual(got, otherStatus) {
					t.Fatalf("operation changed the other workspace status: %+v, before %+v", got, otherStatus)
				}
				if got := gitHandlerRun(t, otherDir, "diff", "--cached", "--", "hello.go"); got != otherIndex {
					t.Fatalf("operation changed the other workspace index: %s", got)
				}
				if got := gitHandlerRun(t, otherDir, "rev-parse", "HEAD"); got != initialHead {
					t.Fatalf("operation changed the other workspace HEAD: %s", got)
				}
				if data, err := os.ReadFile(filepath.Join(otherDir, "hello.go")); err != nil || string(data) != otherContent {
					t.Fatalf("operation changed the other workspace file: %q, %v", data, err)
				}
			}

			gitHandlerWrite(t, targetDir, "hello.go", targetContent)
			gitHandlerWrite(t, targetDir, "target-only.txt", "target workspace file\n")
			gitHandlerAssertStatus(t, gitHandlerStatus(t, ts.URL, token, targetScope), targetBranch, nil, []string{"hello.go"}, []string{"target-only.txt"})
			var diff fsgit.GitDiffResult
			gitHandlerRequest(t, http.MethodGet, gitURL+"diff"+gitHandlerQuery(targetScope, url.Values{"path": {"hello.go"}}), token, nil, http.StatusOK, &diff)
			if diff.Path != "hello.go" || diff.Staged || !strings.Contains(diff.Diff, "+// target workspace change") || strings.Contains(diff.Diff, "other workspace") {
				t.Fatalf("diff leaked across workspaces: %+v", diff)
			}
			var indexed struct {
				Status *fsgit.GitStatusResult `json:"status"`
			}
			gitHandlerRequest(t, http.MethodPost, gitURL+"stage", token,
				gitHandlerBody(targetScope, map[string]any{"paths": []string{"hello.go"}}), http.StatusOK, &indexed)
			gitHandlerAssertStatus(t, indexed.Status, targetBranch, []string{"hello.go"}, nil, []string{"target-only.txt"})
			gitHandlerRequest(t, http.MethodGet, gitURL+"diff"+gitHandlerQuery(targetScope, url.Values{"path": {"hello.go"}, "staged": {"true"}}), token, nil, http.StatusOK, &diff)
			if !diff.Staged || !strings.Contains(diff.Diff, "+// target workspace change") || strings.Contains(diff.Diff, "other workspace") {
				t.Fatalf("staged diff leaked across indexes: %+v", diff)
			}
			assertOtherUnchanged(t)
			gitHandlerRequest(t, http.MethodPost, gitURL+"unstage", token,
				gitHandlerBody(targetScope, map[string]any{"paths": []string{"hello.go"}}), http.StatusOK, &indexed)
			gitHandlerAssertStatus(t, indexed.Status, targetBranch, nil, []string{"hello.go"}, []string{"target-only.txt"})
			gitHandlerRequest(t, http.MethodPost, gitURL+"stage", token,
				gitHandlerBody(targetScope, map[string]any{"all": true}), http.StatusOK, &indexed)
			gitHandlerAssertStatus(t, indexed.Status, targetBranch, []string{"hello.go", "target-only.txt"}, nil, nil)
			gitHandlerRequest(t, http.MethodPost, gitURL+"unstage", token,
				gitHandlerBody(targetScope, map[string]any{"all": true}), http.StatusOK, &indexed)
			gitHandlerAssertStatus(t, indexed.Status, targetBranch, nil, []string{"hello.go"}, []string{"target-only.txt"})
			assertOtherUnchanged(t)

			var discarded fsgit.GitDiscardResult
			gitHandlerRequest(t, http.MethodPost, gitURL+"discard", token,
				gitHandlerBody(targetScope, map[string]any{"paths": []string{"hello.go", "target-only.txt"}}), http.StatusOK, &discarded)
			slices.Sort(discarded.Discarded)
			if !slices.Equal(discarded.Discarded, []string{"hello.go", "target-only.txt"}) {
				t.Fatalf("unexpected discarded paths: %+v", discarded)
			}
			gitHandlerAssertStatus(t, discarded.Status, targetBranch, nil, nil, nil)
			if data, err := os.ReadFile(filepath.Join(targetDir, "hello.go")); err != nil || string(data) != original {
				t.Fatalf("discard did not restore tracked file: %q, %v", data, err)
			}
			if _, err := os.Lstat(filepath.Join(targetDir, "target-only.txt")); !os.IsNotExist(err) {
				t.Fatalf("discard did not remove untracked file: %v", err)
			}
			assertOtherUnchanged(t)

			var checkout fsgit.GitCheckoutResult
			gitHandlerRequest(t, http.MethodPost, gitURL+"checkout", token,
				gitHandlerBody(targetScope, map[string]any{"branch": "checkout-topic", "base_ref": rootBranch, "create": true}), http.StatusOK, &checkout)
			if checkout.Branch != "checkout-topic" {
				t.Fatalf("unexpected checkout: %+v", checkout)
			}
			gitHandlerAssertStatus(t, checkout.Status, "checkout-topic", nil, nil, nil)
			assertOtherUnchanged(t)
			gitHandlerRequest(t, http.MethodPost, gitURL+"checkout", token,
				gitHandlerBody(targetScope, map[string]any{"branch": targetBranch}), http.StatusOK, &checkout)
			if checkout.Branch != targetBranch {
				t.Fatalf("unexpected existing-branch checkout: %+v", checkout)
			}
			gitHandlerAssertStatus(t, checkout.Status, targetBranch, nil, nil, nil)

			gitHandlerWrite(t, targetDir, "hello.go", targetContent)
			gitHandlerWrite(t, targetDir, "target-only.txt", "target workspace file\n")
			gitHandlerRequest(t, http.MethodPost, gitURL+"stage", token,
				gitHandlerBody(targetScope, map[string]any{"all": true}), http.StatusOK, &indexed)
			var committed fsgit.GitCommitResult
			gitHandlerRequest(t, http.MethodPost, gitURL+"commit", token,
				gitHandlerBody(targetScope, map[string]any{"message": "target workspace commit"}), http.StatusCreated, &committed)
			commit := committed.Commit
			_, hashErr := hex.DecodeString(commit.Hash)
			_, dateErr := time.Parse(time.RFC3339, commit.Date)
			if len(commit.Hash) < 40 || hashErr != nil || commit.ShortHash == "" || !strings.HasPrefix(commit.Hash, commit.ShortHash) ||
				commit.Author != "Tester" || commit.Email != "t@example.com" || dateErr != nil || commit.Subject != "target workspace commit" || commit.Message != commit.Subject {
				t.Fatalf("unexpected commit metadata: %+v (hash %v, date %v)", commit, hashErr, dateErr)
			}
			if got := gitHandlerRun(t, targetDir, "rev-parse", "HEAD"); got != commit.Hash || got == initialHead {
				t.Fatalf("commit did not advance target HEAD: %s, response %+v", got, committed)
			}
			gitHandlerAssertStatus(t, committed.Status, targetBranch, nil, nil, nil)
			assertOtherUnchanged(t)

			var log struct {
				Entries []fsgit.GitCommit `json:"entries"`
			}
			gitHandlerRequest(t, http.MethodGet, gitURL+"log"+gitHandlerQuery(targetScope, url.Values{"limit": {"5"}}), token, nil, http.StatusOK, &log)
			if len(log.Entries) != 2 || !reflect.DeepEqual(log.Entries[0], commit) || log.Entries[1].Hash != initialHead {
				t.Fatalf("log did not use the target HEAD: %+v", log)
			}
			gitHandlerRequest(t, http.MethodGet, gitURL+"log"+gitHandlerQuery(otherScope, url.Values{"limit": {"5"}}), token, nil, http.StatusOK, &log)
			if len(log.Entries) != 1 || log.Entries[0].Hash != initialHead {
				t.Fatalf("commit leaked into the other workspace history: %+v", log)
			}
			var show fsgit.GitShowResult
			gitHandlerRequest(t, http.MethodGet, gitURL+"show"+gitHandlerQuery(targetScope, url.Values{"hash": {commit.Hash}}), token, nil, http.StatusOK, &show)
			if show.Hash != commit.Hash || show.ShortHash != commit.ShortHash || show.Author != commit.Author || show.Email != commit.Email || show.Date != commit.Date ||
				show.Subject != commit.Subject || show.Message != commit.Message || !strings.Contains(show.Stat, "target-only.txt") ||
				!strings.Contains(show.Diff, "+// target workspace change") || strings.Contains(show.Diff, "other workspace") || show.Truncated {
				t.Fatalf("unexpected scoped commit show: %+v", show)
			}
			for _, workspace := range []struct{ scope, branch string }{{targetScope, targetBranch}, {otherScope, otherBranch}} {
				var branches fsgit.GitBranchesResult
				gitHandlerRequest(t, http.MethodGet, gitURL+"branches"+gitHandlerQuery(workspace.scope, nil), token, nil, http.StatusOK, &branches)
				currentCount := 0
				for _, branch := range branches.Branches {
					if branch.Current {
						currentCount++
						if branch.Name != workspace.branch || branch.ShortHash == "" {
							t.Fatalf("current branch leaked across workspaces: %+v", branches)
						}
					}
				}
				if branches.Current != workspace.branch || branches.Detached || currentCount != 1 {
					t.Fatalf("unexpected scoped branches: %+v", branches)
				}
			}
			gitHandlerAssertStatus(t, gitHandlerStatus(t, ts.URL, token, targetScope), targetBranch, nil, nil, nil)
		})
	}
}

func TestProjectGitRejectsUnverifiedWorktreeScopes(t *testing.T) {
	ts, _, token, root := setupGitHandlerServer(t)
	wt := gitHandlerCreateWorktree(t, ts.URL, token, "Verified")
	initialHead := gitHandlerRun(t, root, "rev-parse", "HEAD")
	initialBranch := gitHandlerRun(t, root, "branch", "--show-current")
	unregistered := filepath.Join(root, ".worktrees", "unregistered")
	outside := filepath.Join(filepath.Dir(root), "scope-outside")
	for _, dir := range []string{unregistered, outside} {
		if err := os.MkdirAll(dir, 0755); err != nil {
			t.Fatal(err)
		}
		gitHandlerWrite(t, dir, "hello.go", "must remain untouched\n")
	}
	escaped := filepath.Join(root, ".worktrees") + string(os.PathSeparator) + ".." + string(os.PathSeparator) + ".." + string(os.PathSeparator) + "scope-outside"
	for _, scope := range []struct {
		name, path string
		status     int
		code       string
	}{
		{"unregistered directory", unregistered, http.StatusNotFound, CodeNotFound},
		{"outside project", outside, http.StatusBadRequest, CodeBadRequest},
		{"escaped managed directory", escaped, http.StatusBadRequest, CodeBadRequest},
	} {
		t.Run(scope.name, func(t *testing.T) {
			for _, route := range []struct {
				method, endpoint string
				values           url.Values
				body             map[string]any
			}{
				{method: http.MethodGet, endpoint: "status"},
				{method: http.MethodGet, endpoint: "diff", values: url.Values{"path": {"hello.go"}}},
				{method: http.MethodGet, endpoint: "log"},
				{method: http.MethodGet, endpoint: "show", values: url.Values{"hash": {initialHead}}},
				{method: http.MethodGet, endpoint: "branches"},
				{method: http.MethodPost, endpoint: "stage", body: map[string]any{"paths": []string{"hello.go"}}},
				{method: http.MethodPost, endpoint: "unstage", body: map[string]any{"paths": []string{"hello.go"}}},
				{method: http.MethodPost, endpoint: "discard", body: map[string]any{"paths": []string{"hello.go"}}},
				{method: http.MethodPost, endpoint: "checkout", body: map[string]any{"branch": "must-not-create", "create": true}},
				{method: http.MethodPost, endpoint: "commit", body: map[string]any{"message": "must not commit"}},
			} {
				t.Run(route.method+" "+route.endpoint, func(t *testing.T) {
					endpoint := ts.URL + "/api/v1/projects/demo/git/" + route.endpoint
					var body any
					if route.body != nil {
						body = gitHandlerBody(scope.path, route.body)
					} else {
						endpoint += gitHandlerQuery(scope.path, route.values)
					}
					var got apiErrorEnvelope
					gitHandlerRequest(t, route.method, endpoint, token, body, scope.status, &got)
					if got.Error.Code != scope.code {
						t.Fatalf("scope error %+v, want %s", got, scope.code)
					}
				})
			}
		})
	}
	gitHandlerAssertStatus(t, gitHandlerStatus(t, ts.URL, token, ""), initialBranch, nil, nil, nil)
	gitHandlerAssertStatus(t, gitHandlerStatus(t, ts.URL, token, wt.Path), wt.Branch, nil, nil, nil)
	if gitHandlerRun(t, root, "rev-parse", "HEAD") != initialHead || gitHandlerRun(t, wt.Path, "rev-parse", "HEAD") != initialHead ||
		gitHandlerRun(t, root, "branch", "--list", "must-not-create") != "" {
		t.Fatal("invalid scopes changed repository refs")
	}
	for _, dir := range []string{unregistered, outside} {
		if data, err := os.ReadFile(filepath.Join(dir, "hello.go")); err != nil || string(data) != "must remain untouched\n" {
			t.Fatalf("invalid scope changed candidate files: %q, %v", data, err)
		}
	}
}

func TestProjectGitAndWorktreeRoutesRequireAuthentication(t *testing.T) {
	ts, _, _, root := setupGitHandlerServer(t)
	path := filepath.Join(root, ".worktrees", "unauthorized")
	hash := gitHandlerRun(t, root, "rev-parse", "HEAD")
	for _, route := range []struct {
		method, endpoint string
		body             any
	}{
		{http.MethodGet, "worktrees", nil},
		{http.MethodPost, "worktrees", map[string]any{"name": "unauthorized"}},
		{http.MethodDelete, "worktrees?" + url.Values{"path": {path}, "force": {"true"}}.Encode(), nil},
		{http.MethodGet, "git/status" + gitHandlerQuery(path, nil), nil},
		{http.MethodGet, "git/diff" + gitHandlerQuery(path, url.Values{"path": {"hello.go"}}), nil},
		{http.MethodGet, "git/log" + gitHandlerQuery(path, nil), nil},
		{http.MethodGet, "git/show" + gitHandlerQuery(path, url.Values{"hash": {hash}}), nil},
		{http.MethodGet, "git/branches" + gitHandlerQuery(path, nil), nil},
		{http.MethodPost, "git/stage", gitHandlerBody(path, map[string]any{"all": true})},
		{http.MethodPost, "git/unstage", gitHandlerBody(path, map[string]any{"all": true})},
		{http.MethodPost, "git/discard", gitHandlerBody(path, map[string]any{"paths": []string{"hello.go"}})},
		{http.MethodPost, "git/checkout", gitHandlerBody(path, map[string]any{"branch": "unauthorized", "create": true})},
		{http.MethodPost, "git/commit", gitHandlerBody(path, map[string]any{"message": "unauthorized"})},
	} {
		t.Run(route.method+" "+route.endpoint, func(t *testing.T) {
			var got apiErrorEnvelope
			gitHandlerRequest(t, route.method, ts.URL+"/api/v1/projects/demo/"+route.endpoint, "", route.body, http.StatusUnauthorized, &got)
			if got.Error.Code != CodeUnauthorized {
				t.Fatalf("unexpected authentication error: %+v", got)
			}
		})
	}
	if _, err := os.Lstat(path); !os.IsNotExist(err) {
		t.Fatalf("unauthorized request created a worktree: %v", err)
	}
	if gitHandlerRun(t, root, "rev-parse", "HEAD") != hash || gitHandlerRun(t, root, "branch", "--list", "unauthorized") != "" {
		t.Fatal("unauthorized requests changed repository refs")
	}
}
