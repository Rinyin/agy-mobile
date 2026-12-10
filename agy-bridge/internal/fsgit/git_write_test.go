package fsgit

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"testing"
	"time"
)

// Keep Git fixtures independent of the caller's repository, identity, and config.
// These tests change process environment, so they must not run in parallel.
func setupGitWriteRepo(t *testing.T, withCommit bool) string {
	t.Helper()
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("git binary not installed")
	}
	for _, key := range []string{
		"GIT_DIR", "GIT_COMMON_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE",
		"GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES",
		"GIT_CONFIG", "GIT_CONFIG_PARAMETERS", "GIT_CONFIG_COUNT",
		"GIT_AUTHOR_NAME", "GIT_AUTHOR_EMAIL", "GIT_AUTHOR_DATE",
		"GIT_COMMITTER_NAME", "GIT_COMMITTER_EMAIL", "GIT_COMMITTER_DATE",
		"GIT_LITERAL_PATHSPECS", "GIT_GLOB_PATHSPECS", "GIT_NOGLOB_PATHSPECS", "GIT_ICASE_PATHSPECS",
	} {
		// Setenv registers restoration before Unsetenv removes an inherited override.
		t.Setenv(key, "")
		if err := os.Unsetenv(key); err != nil {
			t.Fatal(err)
		}
	}
	t.Setenv("GIT_CONFIG_GLOBAL", os.DevNull)
	t.Setenv("GIT_CONFIG_SYSTEM", os.DevNull)
	t.Setenv("GIT_CONFIG_NOSYSTEM", "1")
	root := t.TempDir()
	runTestGit(t, root, "init", "-b", "main")
	for _, setting := range [][2]string{
		{"user.name", "Git Write Test Author"},
		{"user.email", "git-write@example.invalid"},
		{"core.autocrlf", "false"},
		{"commit.gpgsign", "false"},
	} {
		runTestGit(t, root, "config", setting[0], setting[1])
	}
	if withCommit {
		writeWorkspaceFile(t, root, "tracked.txt", []byte("initial\n"))
		runTestGit(t, root, "add", "--", "tracked.txt")
		runTestGit(t, root, "commit", "-m", "initial commit")
	}
	return root
}

func runGitWriteTestCommand(t *testing.T, root string, args ...string) (string, error) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = root
	cmd.Env = append(os.Environ(), "GIT_TERMINAL_PROMPT=0", "LC_ALL=C")
	out, err := cmd.CombinedOutput()
	return string(out), err
}

func gitWriteTestOutput(t *testing.T, root string, args ...string) string {
	t.Helper()
	out, err := runGitWriteTestCommand(t, root, args...)
	if err != nil {
		t.Fatalf("git %v failed: %v\n%s", args, err, out)
	}
	return out
}

func assertGitWritePathSet(t *testing.T, got []string, want ...string) {
	t.Helper()
	got = slices.Clone(got)
	want = slices.Clone(want)
	slices.Sort(got)
	slices.Sort(want)
	if !slices.Equal(got, want) {
		t.Fatalf("paths = %q, want %q", got, want)
	}
}

func assertGitWriteChangedPaths(t *testing.T, changes []GitFileChange, want ...string) {
	t.Helper()
	paths := make([]string, 0, len(changes))
	for _, change := range changes {
		paths = append(paths, change.Path)
	}
	assertGitWritePathSet(t, paths, want...)
}

func assertGitWriteFile(t *testing.T, root, path, want string) {
	t.Helper()
	data, err := os.ReadFile(filepath.Join(root, filepath.FromSlash(path)))
	if err != nil || string(data) != want {
		t.Fatalf("file %q = %q, %v; want %q", path, data, err, want)
	}
}

func assertGitWriteClean(t *testing.T, status *GitStatusResult) {
	t.Helper()
	if status == nil || !status.Clean || status.DirtyCount != 0 ||
		len(status.Staged)+len(status.Unstaged)+len(status.Untracked) != 0 {
		t.Fatalf("expected clean status, got %+v", status)
	}
}

func TestValidateBranchRefName(t *testing.T) {
	for _, tc := range []struct {
		name  string
		input string
		want  string
	}{
		{"simple", "main", "main"},
		{"nested", "feature/git-write", "feature/git-write"},
		{"punctuation", "release/v1.2_3-rc1", "release/v1.2_3-rc1"},
		{"unicode", "feature/修复", "feature/修复"},
		{"surrounding whitespace is trimmed", " \t feature/topic \n", "feature/topic"},
		{"empty", "", ""},
		{"only whitespace", " \t\n", ""},
		{"leading option", "-topic", ""},
		{"double dot", "feature/../topic", ""},
		{"reflog syntax", "topic@{1}", ""},
		{"double slash", "feature//topic", ""},
		{"lock suffix", "topic.lock", ""},
		{"nested lock suffix", "feature.lock/topic", ""},
		{"trailing slash", "topic/", ""},
		{"leading slash", "/topic", ""},
		{"leading dot", ".topic", ""},
		{"nested leading dot", "feature/.topic", ""},
		{"trailing dot", "topic.", ""},
		{"space", "feature/topic name", ""},
		{"tab", "feature/topic\tname", ""},
		{"unicode whitespace", "feature/topic\u00a0name", ""},
		{"newline", "feature/topic\nname", ""},
		{"nul", "topic\x00name", ""},
		{"control", "topic\x01name", ""},
		{"delete control", "topic\x7fname", ""},
		{"revision operator", "topic~1", ""},
		{"caret", "topic^", ""},
		{"colon", "topic:name", ""},
		{"wildcard", "topic*", ""},
		{"question mark", "topic?", ""},
		{"bracket", "topic[1]", ""},
		{"backslash", `feature\topic`, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			got, err := ValidateBranchRefName(tc.input)
			if tc.want == "" {
				if got != "" || !errors.Is(err, ErrInvalidRevision) {
					t.Fatalf("ValidateBranchRefName(%q) = %q, %v; want ErrInvalidRevision", tc.input, got, err)
				}
			} else if err != nil || got != tc.want {
				t.Fatalf("ValidateBranchRefName(%q) = %q, %v; want %q", tc.input, got, err, tc.want)
			}
		})
	}
}

func TestListGitBranches(t *testing.T) {
	for _, tc := range []struct {
		name     string
		multiple bool
		detached bool
	}{
		{"current branch", false, false},
		{"multiple branches", true, false},
		{"detached HEAD", true, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			wantNames := []string{"main"}
			if tc.multiple {
				runTestGit(t, root, "branch", "alpha")
				runTestGit(t, root, "branch", "feature/zeta")
				runTestGit(t, root, "branch", "--set-upstream-to=alpha", "main")
				wantNames = append(wantNames, "alpha", "feature/zeta")
			}
			if tc.detached {
				runTestGit(t, root, "checkout", "--detach", "HEAD")
			}
			res, err := ListGitBranches(context.Background(), root)
			if err != nil {
				t.Fatal(err)
			}
			wantCurrent := "main"
			if tc.detached {
				wantCurrent = ""
			}
			if res.Current != wantCurrent || res.Detached != tc.detached {
				t.Fatalf("branch state = %+v; want current %q, detached %v", res, wantCurrent, tc.detached)
			}
			head := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "HEAD"))
			names := make([]string, 0, len(res.Branches))
			for _, branch := range res.Branches {
				names = append(names, branch.Name)
				if branch.ShortHash == "" || !strings.HasPrefix(head, branch.ShortHash) ||
					branch.Current != (branch.Name == wantCurrent) {
					t.Fatalf("unexpected branch metadata: %+v", branch)
				}
				wantUpstream := ""
				if tc.multiple && branch.Name == "main" {
					wantUpstream = "alpha"
				}
				if branch.Upstream != wantUpstream {
					t.Fatalf("branch %q upstream = %q, want %q", branch.Name, branch.Upstream, wantUpstream)
				}
			}
			assertGitWritePathSet(t, names, wantNames...)
		})
	}
}

func TestGitCheckout(t *testing.T) {
	for _, tc := range []struct {
		name    string
		create  bool
		baseRef string
	}{
		{"switch", false, ""},
		{"switch with base ref", false, "main"},
		{"create from HEAD", true, ""},
		{"create from base ref", true, "base"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			initialHead := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "HEAD"))
			runTestGit(t, root, "branch", "base")
			runTestGit(t, root, "branch", "existing")
			writeWorkspaceFile(t, root, "tracked.txt", []byte("second commit\n"))
			runTestGit(t, root, "add", "--", "tracked.txt")
			runTestGit(t, root, "commit", "-m", "advance main")
			mainHead := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "HEAD"))
			branch, wantHead, wantFile := "existing", initialHead, "initial\n"
			if tc.create {
				branch = "created"
				if tc.baseRef == "" {
					wantHead, wantFile = mainHead, "second commit\n"
				}
			}
			res, err := GitCheckout(context.Background(), root, branch, tc.baseRef, tc.create)
			if err != nil {
				t.Fatal(err)
			}
			if res.Branch != branch || res.Status == nil || res.Status.Branch != branch {
				t.Fatalf("checkout result = %+v; want branch %q", res, branch)
			}
			assertGitWriteClean(t, res.Status)
			if got := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "HEAD")); got != wantHead {
				t.Fatalf("checked-out HEAD = %q, want %q", got, wantHead)
			}
			if got := strings.TrimSpace(gitWriteTestOutput(t, root, "symbolic-ref", "--short", "HEAD")); got != branch {
				t.Fatalf("checked-out branch = %q, want %q", got, branch)
			}
			assertGitWriteFile(t, root, "tracked.txt", wantFile)
		})
	}
}

func TestGitCheckoutDirtyConflict(t *testing.T) {
	for _, staged := range []bool{false, true} {
		name := "unstaged"
		if staged {
			name = "staged"
		}
		t.Run(name, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			runTestGit(t, root, "checkout", "-b", "target")
			writeWorkspaceFile(t, root, "tracked.txt", []byte("target branch\n"))
			runTestGit(t, root, "add", "--", "tracked.txt")
			runTestGit(t, root, "commit", "-m", "change target")
			runTestGit(t, root, "checkout", "main")
			writeWorkspaceFile(t, root, "tracked.txt", []byte("local changes\n"))
			if staged {
				runTestGit(t, root, "add", "--", "tracked.txt")
			}
			head := gitWriteTestOutput(t, root, "rev-parse", "HEAD")
			index := gitWriteTestOutput(t, root, "diff", "--cached", "--name-only", "-z")
			res, err := GitCheckout(context.Background(), root, "target", "", false)
			if res != nil || !errors.Is(err, ErrGitConflict) {
				t.Fatalf("dirty checkout = %+v, %v; want ErrGitConflict", res, err)
			}
			if got := gitWriteTestOutput(t, root, "rev-parse", "HEAD"); got != head {
				t.Fatal("failed checkout changed HEAD")
			}
			if got := strings.TrimSpace(gitWriteTestOutput(t, root, "symbolic-ref", "--short", "HEAD")); got != "main" {
				t.Fatalf("failed checkout switched to %q", got)
			}
			if got := gitWriteTestOutput(t, root, "diff", "--cached", "--name-only", "-z"); got != index {
				t.Fatal("failed checkout changed staged paths")
			}
			assertGitWriteFile(t, root, "tracked.txt", "local changes\n")
		})
	}
}

func TestGitIndexRejectsInvalidSelection(t *testing.T) {
	for _, operation := range []struct {
		name string
		run  func(context.Context, string, []string, bool) (*GitStatusResult, error)
	}{
		{"stage", GitStage}, {"unstage", GitUnstage},
	} {
		t.Run(operation.name, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			for _, tc := range []struct {
				name  string
				paths []string
				all   bool
				want  error
			}{
				{"neither paths nor all", nil, false, ErrInvalidPath},
				{"both paths and all", []string{"tracked.txt"}, true, ErrInvalidPath},
				{"empty path", []string{""}, false, ErrInvalidPath},
				{"whitespace path", []string{" \t"}, false, ErrInvalidPath},
				{"escape", []string{"../outside.txt"}, false, ErrPathOutOfBounds},
				{"absolute path", []string{filepath.Join(t.TempDir(), "outside.txt")}, false, ErrPathOutOfBounds},
				{"credential directory", []string{".gemini/private.txt"}, false, ErrPathOutOfBounds},
				{"nested credential directory", []string{"nested/.GeMiNi/private.txt"}, false, ErrPathOutOfBounds},
				{"credential trailing dot", []string{"nested/.gemini./private.txt"}, false, ErrPathOutOfBounds},
				{"credential trailing space", []string{"nested/.gemini /private.txt"}, false, ErrPathOutOfBounds},
				{"credential traversal", []string{".gemini/../tracked.txt"}, false, ErrPathOutOfBounds},
			} {
				t.Run(tc.name, func(t *testing.T) {
					res, err := operation.run(context.Background(), root, tc.paths, tc.all)
					if res != nil || !errors.Is(err, tc.want) {
						t.Fatalf("selection = %+v, %v; want %v", res, err, tc.want)
					}
				})
			}
			assertGitWritePathSet(t, splitNullTerminated(gitWriteTestOutput(t, root, "diff", "--cached", "--name-only", "-z")))
			assertGitWriteFile(t, root, "tracked.txt", "initial\n")
		})
	}
}

func TestGitStagePathsAreLiteral(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	writeWorkspaceFile(t, root, "tracked.txt", []byte("changed\n"))
	writeWorkspaceFile(t, root, "file[1].txt", []byte("selected\n"))
	writeWorkspaceFile(t, root, "file1.txt", []byte("leave untracked\n"))
	res, err := GitStage(context.Background(), root, []string{"tracked.txt", "file[1].txt"}, false)
	if err != nil {
		t.Fatal(err)
	}
	assertGitWriteChangedPaths(t, res.Staged, "tracked.txt", "file[1].txt")
	assertGitWriteChangedPaths(t, res.Unstaged)
	assertGitWriteChangedPaths(t, res.Untracked, "file1.txt")
	assertGitWritePathSet(t, splitNullTerminated(gitWriteTestOutput(t, root, "diff", "--cached", "--name-only", "-z")), "tracked.txt", "file[1].txt")
}

func TestGitStageAllExcludesCredentialAndWorktreeDirectories(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	writeWorkspaceFile(t, root, "removed.txt", []byte("remove me\n"))
	runTestGit(t, root, "add", "--", "removed.txt")
	runTestGit(t, root, "commit", "-m", "add removable file")
	if err := os.Remove(filepath.Join(root, "removed.txt")); err != nil {
		t.Fatal(err)
	}
	writeWorkspaceFile(t, root, "tracked.txt", []byte("changed\n"))
	writeWorkspaceFile(t, root, "new.txt", []byte("new\n"))
	// All credential-named paths here contain synthetic fixture data only.
	protected := []string{".gemini/private.txt", "nested/.GeMiNi/private.txt", ".worktrees/other/private.txt"}
	if runtime.GOOS != "windows" {
		protected = append(protected, "nested/.gemini./private.txt", "nested/.gemini /private.txt")
	}
	for _, path := range protected {
		writeWorkspaceFile(t, root, path, []byte("synthetic private fixture\n"))
	}
	// Stage-all must also remove an already staged credential path from the index.
	runTestGit(t, root, "add", "--", ".gemini/private.txt")
	res, err := GitStage(context.Background(), root, nil, true)
	if err != nil {
		t.Fatal(err)
	}
	assertGitWriteChangedPaths(t, res.Staged, "tracked.txt", "new.txt", "removed.txt")
	assertGitWritePathSet(t, splitNullTerminated(gitWriteTestOutput(t, root, "ls-files", "--cached", "-z")), "tracked.txt", "new.txt")
	for _, path := range protected {
		assertGitWriteFile(t, root, path, "synthetic private fixture\n")
	}
}

func TestGitStageAllWithExcludedWorktreeDirectory(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	writeWorkspaceFile(t, root, ".git/info/exclude", []byte(".worktrees/\n"))
	writeWorkspaceFile(t, root, ".worktrees/other/private.txt", []byte("synthetic private fixture\n"))
	writeWorkspaceFile(t, root, "tracked.txt", []byte("changed\n"))
	writeWorkspaceFile(t, root, "new.txt", []byte("new\n"))
	res, err := GitStage(context.Background(), root, nil, true)
	if err != nil {
		t.Fatal(err)
	}
	assertGitWriteChangedPaths(t, res.Staged, "tracked.txt", "new.txt")
	assertGitWritePathSet(t, splitNullTerminated(gitWriteTestOutput(t, root, "ls-files", "--cached", "-z")), "tracked.txt", "new.txt")
	assertGitWriteFile(t, root, ".worktrees/other/private.txt", "synthetic private fixture\n")
}

func TestGitUnstage(t *testing.T) {
	for _, all := range []bool{false, true} {
		name := "paths"
		if all {
			name = "all"
		}
		t.Run(name, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			writeWorkspaceFile(t, root, "tracked.txt", []byte("changed\n"))
			writeWorkspaceFile(t, root, "new.txt", []byte("new\n"))
			runTestGit(t, root, "add", "--", "tracked.txt", "new.txt")
			paths := []string{"tracked.txt"}
			if all {
				paths = nil
			}
			res, err := GitUnstage(context.Background(), root, paths, all)
			if err != nil {
				t.Fatal(err)
			}
			assertGitWriteChangedPaths(t, res.Unstaged, "tracked.txt")
			if all {
				assertGitWriteChangedPaths(t, res.Staged)
				assertGitWriteChangedPaths(t, res.Untracked, "new.txt")
			} else {
				assertGitWriteChangedPaths(t, res.Staged, "new.txt")
				assertGitWriteChangedPaths(t, res.Untracked)
			}
			assertGitWriteFile(t, root, "tracked.txt", "changed\n")
			assertGitWriteFile(t, root, "new.txt", "new\n")
		})
	}
}

func TestGitUnstageUnbornRepository(t *testing.T) {
	for _, all := range []bool{false, true} {
		name := "paths"
		if all {
			name = "all"
		}
		t.Run(name, func(t *testing.T) {
			root := setupGitWriteRepo(t, false)
			writeWorkspaceFile(t, root, "nested/new.txt", []byte("selected\n"))
			writeWorkspaceFile(t, root, "other.txt", []byte("other\n"))
			runTestGit(t, root, "add", "--", "nested/new.txt", "other.txt")
			paths := []string{"nested/new.txt"}
			if all {
				paths = nil
			}
			res, err := GitUnstage(context.Background(), root, paths, all)
			if err != nil {
				t.Fatal(err)
			}
			assertGitWriteChangedPaths(t, res.Unstaged)
			if all {
				assertGitWriteChangedPaths(t, res.Staged)
				assertGitWriteChangedPaths(t, res.Untracked, "nested/new.txt", "other.txt")
				assertGitWritePathSet(t, splitNullTerminated(gitWriteTestOutput(t, root, "ls-files", "--cached", "-z")))
			} else {
				assertGitWriteChangedPaths(t, res.Staged, "other.txt")
				assertGitWriteChangedPaths(t, res.Untracked, "nested/new.txt")
				assertGitWritePathSet(t, splitNullTerminated(gitWriteTestOutput(t, root, "ls-files", "--cached", "-z")), "other.txt")
			}
			assertGitWriteFile(t, root, "nested/new.txt", "selected\n")
			assertGitWriteFile(t, root, "other.txt", "other\n")
		})
	}
}

func TestGitDiscardRejectsInvalidPaths(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	writeWorkspaceFile(t, root, "tracked.txt", []byte("keep changes\n"))
	for _, tc := range []struct {
		name  string
		paths []string
		want  error
	}{
		{"empty selection", nil, ErrInvalidPath},
		{"empty path", []string{""}, ErrInvalidPath},
		{"escape", []string{"../outside.txt"}, ErrPathOutOfBounds},
		{"credential path", []string{".gemini/private.txt"}, ErrPathOutOfBounds},
		{"nested credential path", []string{"nested/.GeMiNi/private.txt"}, ErrPathOutOfBounds},
		{"credential trailing dot", []string{".gemini./private.txt"}, ErrPathOutOfBounds},
		{"credential trailing space", []string{".gemini /private.txt"}, ErrPathOutOfBounds},
		{"valid before invalid", []string{"tracked.txt", "../outside.txt"}, ErrPathOutOfBounds},
	} {
		t.Run(tc.name, func(t *testing.T) {
			res, err := GitDiscard(context.Background(), root, tc.paths)
			if res != nil || !errors.Is(err, tc.want) {
				t.Fatalf("discard = %+v, %v; want %v", res, err, tc.want)
			}
			assertGitWriteFile(t, root, "tracked.txt", "keep changes\n")
		})
	}
}

func TestGitDiscardTracked(t *testing.T) {
	for _, staged := range []bool{false, true} {
		name := "restore committed contents"
		if staged {
			name = "restore staged contents"
		}
		t.Run(name, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			want := "initial\n"
			if staged {
				want = "staged contents\n"
				writeWorkspaceFile(t, root, "tracked.txt", []byte(want))
				runTestGit(t, root, "add", "--", "tracked.txt")
			}
			writeWorkspaceFile(t, root, "tracked.txt", []byte("discard this\n"))
			res, err := GitDiscard(context.Background(), root, []string{"tracked.txt"})
			if err != nil {
				t.Fatal(err)
			}
			assertGitWritePathSet(t, res.Discarded, "tracked.txt")
			assertGitWriteFile(t, root, "tracked.txt", want)
			if staged {
				if res.Status == nil {
					t.Fatal("discard returned no status")
				}
				assertGitWriteChangedPaths(t, res.Status.Staged, "tracked.txt")
				assertGitWriteChangedPaths(t, res.Status.Unstaged)
			} else {
				assertGitWriteClean(t, res.Status)
			}
		})
	}
}

func TestGitDiscardUntracked(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	writeWorkspaceFile(t, root, "nested/remove.txt", []byte("remove\n"))
	writeWorkspaceFile(t, root, "nested/keep.txt", []byte("keep\n"))
	res, err := GitDiscard(context.Background(), root, []string{"nested/remove.txt"})
	if err != nil {
		t.Fatal(err)
	}
	assertGitWritePathSet(t, res.Discarded, "nested/remove.txt")
	if _, err := os.Lstat(filepath.Join(root, "nested", "remove.txt")); !os.IsNotExist(err) {
		t.Fatalf("discarded untracked file still exists: %v", err)
	}
	assertGitWriteFile(t, root, "nested/keep.txt", "keep\n")
	if res.Status == nil {
		t.Fatal("discard returned no status")
	}
	assertGitWriteChangedPaths(t, res.Status.Untracked, "nested/keep.txt")
	assertGitWriteChangedPaths(t, res.Status.Staged)
	assertGitWriteChangedPaths(t, res.Status.Unstaged)
}

func TestCommitGitRejectsInvalidMessage(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	for _, tc := range []struct {
		name    string
		message string
	}{
		{"empty", ""}, {"whitespace", " \t\n"},
		{"too many runes", strings.Repeat("界", 4097)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			res, err := CommitGit(context.Background(), root, tc.message)
			if res != nil || !errors.Is(err, ErrInvalidRevision) {
				t.Fatalf("commit = %+v, %v; want ErrInvalidRevision", res, err)
			}
		})
	}
}

func TestCommitGitNothingStaged(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	writeWorkspaceFile(t, root, "tracked.txt", []byte("unstaged changes\n"))
	writeWorkspaceFile(t, root, "new.txt", []byte("untracked\n"))
	head := gitWriteTestOutput(t, root, "rev-parse", "HEAD")
	res, err := CommitGit(context.Background(), root, "no staged changes")
	if res != nil || !errors.Is(err, ErrNothingToCommit) {
		t.Fatalf("commit = %+v, %v; want ErrNothingToCommit", res, err)
	}
	if got := gitWriteTestOutput(t, root, "rev-parse", "HEAD"); got != head {
		t.Fatal("nothing-to-commit changed HEAD")
	}
	assertGitWriteFile(t, root, "tracked.txt", "unstaged changes\n")
	assertGitWriteFile(t, root, "new.txt", "untracked\n")
}

func TestCommitGitConfiguredIdentityAndDisabledHooks(t *testing.T) {
	for _, hook := range []bool{false, true} {
		name := "configured identity"
		if hook {
			name = "failing pre-commit hook is disabled"
		}
		t.Run(name, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			before := gitWriteTestOutput(t, root, "rev-parse", "HEAD")
			writeWorkspaceFile(t, root, "tracked.txt", []byte("committed changes\n"))
			runTestGit(t, root, "add", "--", "tracked.txt")
			if hook {
				hookPath := filepath.Join(root, ".git", "hooks", "pre-commit")
				if err := os.MkdirAll(filepath.Dir(hookPath), 0o755); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(hookPath, []byte("#!/bin/sh\necho 'fixture pre-commit rejected' >&2\nexit 1\n"), 0o755); err != nil {
					t.Fatal(err)
				}
				out, err := runGitWriteTestCommand(t, root, "commit", "-m", "ordinary control commit")
				var exitErr *exec.ExitError
				if !errors.As(err, &exitErr) || exitErr.ExitCode() != 1 || !strings.Contains(out, "fixture pre-commit rejected") {
					t.Fatalf("ordinary commit did not fail in the fixture hook: %v\n%s", err, out)
				}
				if got := gitWriteTestOutput(t, root, "rev-parse", "HEAD"); got != before {
					t.Fatal("rejected control commit changed HEAD")
				}
			}
			res, err := CommitGit(context.Background(), root, " \t Commit staged changes \n")
			if err != nil {
				t.Fatal(err)
			}
			head := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "HEAD"))
			if head == strings.TrimSpace(before) || res.Commit.Hash != head || res.Commit.ShortHash == "" || !strings.HasPrefix(head, res.Commit.ShortHash) {
				t.Fatalf("unexpected committed hash: %+v; HEAD = %q", res.Commit, head)
			}
			if res.Commit.Author != "Git Write Test Author" || res.Commit.Email != "git-write@example.invalid" ||
				res.Commit.Subject != "Commit staged changes" || res.Commit.Message != "Commit staged changes" {
				t.Fatalf("unexpected commit metadata: %+v", res.Commit)
			}
			if _, err := time.Parse(time.RFC3339, res.Commit.Date); err != nil {
				t.Fatalf("invalid commit date %q: %v", res.Commit.Date, err)
			}
			assertGitWriteClean(t, res.Status)
			assertGitWriteFile(t, root, "tracked.txt", "committed changes\n")
		})
	}
}
