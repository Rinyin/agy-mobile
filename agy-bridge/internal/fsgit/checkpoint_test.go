package fsgit

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"testing"
	"time"
	"unicode/utf8"

	"agy-bridge/internal/config"
)

// Reuse the Git-write fixtures: they isolate Git configuration, disable CRLF
// conversion, and give every fixture subprocess an explicit ten-second timeout.
// These fixtures change the process environment and must not run in parallel.
type checkpointTestRepositoryState struct {
	index   []byte
	head    []byte
	stash   string
	reflogs map[string]string
}

func checkpointTestGitPath(t *testing.T, root, name string) string {
	t.Helper()
	path := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "--git-path", name))
	if !filepath.IsAbs(path) {
		path = filepath.Join(root, path)
	}
	return filepath.Clean(path)
}

func checkpointTestRepositorySnapshot(t *testing.T, root string) checkpointTestRepositoryState {
	t.Helper()
	state := checkpointTestRepositoryState{reflogs: make(map[string]string)}
	var err error
	state.index, err = os.ReadFile(checkpointTestGitPath(t, root, "index"))
	if err != nil {
		t.Fatal(err)
	}
	state.head, err = os.ReadFile(checkpointTestGitPath(t, root, "HEAD"))
	if err != nil {
		t.Fatal(err)
	}
	state.stash = gitWriteTestOutput(t, root, "for-each-ref", "--format=%(objectname)", "refs/stash")
	logs := checkpointTestGitPath(t, root, "logs")
	err = filepath.WalkDir(logs, func(path string, entry fs.DirEntry, walkErr error) error {
		if os.IsNotExist(walkErr) {
			return nil
		}
		if walkErr != nil {
			return walkErr
		}
		if entry.IsDir() {
			return nil
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		rel, err := filepath.Rel(logs, path)
		if err != nil {
			return err
		}
		state.reflogs[filepath.ToSlash(rel)] = string(data)
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	return state
}

func assertCheckpointTestRepositoryUnchanged(t *testing.T, root string, before checkpointTestRepositoryState) {
	t.Helper()
	after := checkpointTestRepositorySnapshot(t, root)
	if !bytes.Equal(before.index, after.index) {
		t.Error("checkpoint operation changed the user's index bytes")
	}
	if !bytes.Equal(before.head, after.head) {
		t.Error("checkpoint operation changed HEAD")
	}
	if before.stash != after.stash {
		t.Error("checkpoint operation changed refs/stash")
	}
	if !reflect.DeepEqual(before.reflogs, after.reflogs) {
		t.Errorf("checkpoint operation changed reflogs: before=%v, after=%v", before.reflogs, after.reflogs)
	}
}

func captureCheckpointTest(t *testing.T, root, session, turn, parentRef, phase string) *CheckpointInfo {
	t.Helper()
	info, created, err := CaptureCheckpoint(context.Background(), root, session, turn, parentRef, phase)
	if err != nil || info == nil || !created {
		t.Fatalf("CaptureCheckpoint(%q, %q) = %+v, %v, %v; want a new checkpoint", session, turn, info, created, err)
	}
	if info.TurnID != turn || info.Ref != "refs/tern/checkpoints/"+session+"/"+turn || info.Commit == "" {
		t.Fatalf("checkpoint identity = %+v", info)
	}
	return info
}

func checkpointTestRefExists(t *testing.T, root, ref string) bool {
	t.Helper()
	out, err := runGitWriteTestCommand(t, root, "show-ref", "--verify", "--quiet", ref)
	if err == nil {
		return true
	}
	var exitErr *exec.ExitError
	if !errors.As(err, &exitErr) || exitErr.ExitCode() != 1 {
		t.Fatalf("git show-ref %q failed: %v\n%s", ref, err, out)
	}
	return false
}

func assertCheckpointTestTree(t *testing.T, root, ref string, present map[string]string, absent ...string) {
	t.Helper()
	paths := strings.Split(strings.TrimSpace(gitWriteTestOutput(t, root, "ls-tree", "-r", "--name-only", ref)), "\n")
	for path, want := range present {
		got := gitWriteTestOutput(t, root, "show", ref+":"+path)
		if got != want {
			t.Errorf("checkpoint %q file %q = %q, want %q", ref, path, got, want)
		}
	}
	for _, path := range absent {
		for _, got := range paths {
			if got == path {
				t.Errorf("checkpoint %q retained absent file %q", ref, path)
			}
		}
	}
}

func TestCaptureCheckpointCleanHeadAndGitState(t *testing.T) {
	for _, logAllRefUpdates := range []string{"true", "always"} {
		t.Run(logAllRefUpdates, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			runTestGit(t, root, "config", "core.logAllRefUpdates", logAllRefUpdates)
			writeWorkspaceFile(t, root, "tracked.txt", []byte("saved stash\n"))
			runTestGit(t, root, "stash", "push", "-m", "user stash")
			head := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "HEAD"))
			objects := gitWriteTestOutput(t, root, "count-objects", "-v")
			before := checkpointTestRepositorySnapshot(t, root)

			pre := captureCheckpointTest(t, root, "session-clean", "turn-clean_pre", "", "pre")
			if pre.Commit != head {
				t.Fatalf("clean checkpoint commit = %q, want HEAD %q", pre.Commit, head)
			}
			if got := gitWriteTestOutput(t, root, "count-objects", "-v"); got != objects {
				t.Fatal("clean HEAD fast path created Git objects")
			}
			post, created, err := CaptureCheckpoint(context.Background(), root, "session-clean", "turn-clean", pre.Ref, "post")
			if err != nil || created || post == nil || post.Commit != pre.Commit || post.Ref != pre.Ref {
				t.Fatalf("unchanged post capture = %+v, %v, %v; want existing pre checkpoint", post, created, err)
			}
			if checkpointTestRefExists(t, root, "refs/tern/checkpoints/session-clean/turn-clean") {
				t.Fatal("unchanged post capture created a private ref")
			}
			assertCheckpointTestRepositoryUnchanged(t, root, before)
		})
	}
}

func TestCaptureCheckpointPrePostWorkingTreeSnapshots(t *testing.T) {
	for _, tc := range []struct {
		name         string
		before       func(*testing.T, string)
		after        func(*testing.T, string)
		present      map[string]string
		absent       []string
		headFastPath bool
	}{
		{
			name: "modified untracked and deleted",
			after: func(t *testing.T, root string) {
				writeWorkspaceFile(t, root, "tracked.txt", []byte("modified\n"))
				writeWorkspaceFile(t, root, "new.txt", []byte("untracked\n"))
				if err := os.Remove(filepath.Join(root, "deleted.txt")); err != nil {
					t.Fatal(err)
				}
			},
			present: map[string]string{"tracked.txt": "modified\n", "new.txt": "untracked\n"},
			absent:  []string{"deleted.txt"},
		},
		{
			name: "staged file reverted to HEAD between captures",
			before: func(t *testing.T, root string) {
				writeWorkspaceFile(t, root, "staged.txt", []byte("staged before turn\n"))
				runTestGit(t, root, "add", "--", "staged.txt")
			},
			after: func(t *testing.T, root string) {
				writeWorkspaceFile(t, root, "staged.txt", []byte("staged baseline\n"))
				runTestGit(t, root, "add", "--", "staged.txt")
				// Only tracked.txt is dirty against the user's index. The scratch
				// index must also notice staged.txt reverting from the pre tree.
				writeWorkspaceFile(t, root, "tracked.txt", []byte("changed after pre\n"))
			},
			present: map[string]string{"staged.txt": "staged baseline\n", "tracked.txt": "changed after pre\n"},
		},
		{
			name: "dirty pre reverted to clean HEAD",
			before: func(t *testing.T, root string) {
				writeWorkspaceFile(t, root, "tracked.txt", []byte("staged pre content\n"))
				runTestGit(t, root, "add", "--", "tracked.txt")
			},
			after: func(t *testing.T, root string) {
				writeWorkspaceFile(t, root, "tracked.txt", []byte("initial\n"))
				runTestGit(t, root, "add", "--", "tracked.txt")
			},
			present:      map[string]string{"tracked.txt": "initial\n"},
			headFastPath: true,
		},
		{
			name: "rename removes source and captures destination",
			after: func(t *testing.T, root string) {
				runTestGit(t, root, "mv", "--", "old.txt", "renamed.txt")
			},
			present: map[string]string{"renamed.txt": "rename baseline\n"},
			absent:  []string{"old.txt"},
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			for path, content := range map[string]string{
				"deleted.txt": "delete baseline\n", "staged.txt": "staged baseline\n", "old.txt": "rename baseline\n",
			} {
				writeWorkspaceFile(t, root, path, []byte(content))
			}
			runTestGit(t, root, "add", "--", "deleted.txt", "staged.txt", "old.txt")
			runTestGit(t, root, "commit", "-m", "snapshot baseline")
			runTestGit(t, root, "config", "core.logAllRefUpdates", "always")
			if tc.before != nil {
				tc.before(t, root)
			}
			beforePre := checkpointTestRepositorySnapshot(t, root)
			pre := captureCheckpointTest(t, root, "session-snapshot", "turn-snapshot_pre", "", "pre")
			assertCheckpointTestRepositoryUnchanged(t, root, beforePre)
			tc.after(t, root)
			beforePost := checkpointTestRepositorySnapshot(t, root)
			post := captureCheckpointTest(t, root, "session-snapshot", "turn-snapshot", pre.Ref, "post")
			if post.BaseCommit != pre.Commit {
				t.Fatalf("post base = %q, want pre commit %q", post.BaseCommit, pre.Commit)
			}
			if tc.headFastPath {
				head := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "HEAD"))
				if post.Commit != head || post.Commit == pre.Commit {
					t.Errorf("reverted clean post commit = %q, pre=%q; want HEAD %q", post.Commit, pre.Commit, head)
				}
			}
			assertCheckpointTestTree(t, root, post.Ref, tc.present, tc.absent...)
			assertCheckpointTestRepositoryUnchanged(t, root, beforePost)
			list, err := ListCheckpoints(context.Background(), root, "session-snapshot")
			if err != nil || len(list) != 1 || list[0].TurnID != "turn-snapshot" {
				t.Fatalf("visible checkpoints = %+v, %v; want only the post checkpoint", list, err)
			}
		})
	}
}

func TestCaptureCheckpointExcludesForbiddenPaths(t *testing.T) {
	for _, tc := range []struct {
		name     string
		path     string
		tracked  bool
		ignored  bool
		ntfsName bool
	}{
		{"credential directory", ".gemini/secret", false, false, false},
		{"credential case variant", "nested/.GeMiNi/secret", false, false, false},
		{"credential trailing dot", "nested/.GEMINI./secret", false, false, true},
		{"credential trailing dot and space", "nested/.GeMiNi. /secret", false, false, true},
		{"managed worktrees excluded by info exclude", ".worktrees/child/secret", false, true, false},
		{"nested worktrees case variant", "nested/.WoRkTrEeS/secret", false, false, false},
		{"inherited tracked credentials", ".gemini/secret", true, false, false},
		{"inherited tracked credential NTFS variant", "nested/.GeMiNi. /secret", true, false, true},
		{"inherited tracked worktrees", ".worktrees/child/secret", true, false, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if tc.ntfsName && runtime.GOOS == "windows" {
				t.Skip("Windows normalizes trailing-dot/space filesystem names; virtual-tree coverage is separate")
			}
			root := setupGitWriteRepo(t, true)
			const sentinel = "forbidden fixture contents must never appear in a checkpoint diff\n"
			writeWorkspaceFile(t, root, tc.path, []byte(sentinel))
			if tc.tracked {
				runTestGit(t, root, "add", "--", tc.path)
				runTestGit(t, root, "commit", "-m", "inherited forbidden fixture")
			}
			if tc.ignored {
				writeWorkspaceFile(t, root, ".git/info/exclude", []byte(".worktrees/\n"))
			}
			writeWorkspaceFile(t, root, "tracked.txt", []byte("safe modified content\n"))
			before := checkpointTestRepositorySnapshot(t, root)
			info := captureCheckpointTest(t, root, "session-filter", "turn-filter", "", "post")
			assertCheckpointTestTree(t, root, info.Ref, map[string]string{"tracked.txt": "safe modified content\n"}, tc.path)
			for _, path := range splitNullTerminated(gitWriteTestOutput(t, root, "ls-tree", "-r", "--name-only", "-z", info.Ref)) {
				if HasGeminiSegment(path) || hasWorktreesSegment(path) {
					t.Errorf("forbidden path %q inherited by checkpoint", path)
				}
			}
			diff, err := GetCheckpointDiff(context.Background(), root, "session-filter", "turn-filter", "")
			if err != nil || diff == nil {
				t.Fatalf("filtered diff = %+v, %v", diff, err)
			}
			if strings.Contains(diff.Diff, sentinel) || strings.Contains(strings.ToLower(diff.Diff), ".gemini") || strings.Contains(strings.ToLower(diff.Diff), ".worktrees") {
				t.Fatalf("forbidden parent-tree content exposed in diff: %q", diff.Diff)
			}
			assertCheckpointTestRepositoryUnchanged(t, root, before)
		})
	}
}

func TestCheckpointRetentionIsBoundedAndSessionScoped(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	const session = "session-retention"
	other := captureCheckpointTest(t, root, "session-other", "turn-other", "", "post")
	for i := 0; i < MaxCheckpointsPerSession+2; i++ {
		turn := fmt.Sprintf("turn-%02d", i)
		pre := captureCheckpointTest(t, root, session, turn+"_pre", "", "pre")
		if i == MaxCheckpointsPerSession {
			for _, ref := range []string{checkpointRefPrefix(session) + "turn-00", checkpointRefPrefix(session) + "turn-00_pre"} {
				if !checkpointTestRefExists(t, root, ref) {
					t.Fatalf("pre capture evicted %q before the next post checkpoint", ref)
				}
			}
		}
		writeWorkspaceFile(t, root, "tracked.txt", []byte(fmt.Sprintf("version %02d\n", i)))
		captureCheckpointTest(t, root, session, turn, pre.Ref, "post")
	}
	if MaxCheckpointsPerSession != 30 {
		t.Fatalf("retention cap = %d, want 30", MaxCheckpointsPerSession)
	}
	list, err := ListCheckpoints(context.Background(), root, session)
	if err != nil || len(list) != MaxCheckpointsPerSession {
		t.Fatalf("retained checkpoints = %d, %v; want %d", len(list), err, MaxCheckpointsPerSession)
	}
	refs := strings.Fields(gitWriteTestOutput(t, root, "for-each-ref", "--format=%(refname)", "refs/tern/checkpoints/"+session+"/"))
	if len(refs) != 2*MaxCheckpointsPerSession {
		t.Fatalf("retained private refs = %d, want %d checkpoint pairs", len(refs), MaxCheckpointsPerSession)
	}
	retainedRefs := make(map[string]bool, len(refs))
	for _, ref := range refs {
		retainedRefs[ref] = true
	}
	for _, checkpoint := range list {
		if !retainedRefs[checkpoint.Ref+"_pre"] {
			t.Errorf("retained checkpoint %q lost its pre ref", checkpoint.Ref)
		}
	}
	if !checkpointTestRefExists(t, root, "refs/tern/checkpoints/"+session+"/turn-31") {
		t.Error("retention removed the newest checkpoint")
	}
	for _, turn := range []string{"turn-00", "turn-01"} {
		for _, suffix := range []string{"", "_pre"} {
			if ref := checkpointRefPrefix(session) + turn + suffix; retainedRefs[ref] {
				t.Errorf("retention kept evicted ref %q", ref)
			}
		}
	}
	if !checkpointTestRefExists(t, root, other.Ref) {
		t.Fatal("retention deleted another session's checkpoint")
	}
}

func TestCaptureCheckpointRejectsCleanForbiddenHead(t *testing.T) {
	for _, path := range []string{".gemini/secret", ".worktrees/child/secret"} {
		t.Run(path, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			writeWorkspaceFile(t, root, path, []byte("inherited forbidden fixture\n"))
			runTestGit(t, root, "add", "--", path)
			runTestGit(t, root, "commit", "-m", "clean forbidden HEAD fixture")
			before := checkpointTestRepositorySnapshot(t, root)
			info, created, err := CaptureCheckpoint(context.Background(), root, "session-forbidden-head", "turn-forbidden-head", "", "post")
			if info != nil || created || !errors.Is(err, ErrForbiddenPath) {
				t.Fatalf("clean forbidden HEAD capture = %+v, %v, %v; want nil, false, ErrForbiddenPath", info, created, err)
			}
			assertCheckpointTestRepositoryUnchanged(t, root, before)
		})
	}
}

func TestGetCheckpointDiff(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	writeWorkspaceFile(t, root, "deleted.txt", []byte("removed line\n"))
	runTestGit(t, root, "add", "--", "deleted.txt")
	runTestGit(t, root, "commit", "-m", "diff baseline")
	pre := captureCheckpointTest(t, root, "session-diff", "turn-diff_pre", "", "pre")
	writeWorkspaceFile(t, root, "tracked.txt", []byte("changed line\n"))
	writeWorkspaceFile(t, root, "new.txt", []byte("added line\n"))
	if err := os.Remove(filepath.Join(root, "deleted.txt")); err != nil {
		t.Fatal(err)
	}
	post := captureCheckpointTest(t, root, "session-diff", "turn-diff", pre.Ref, "post")
	for _, tc := range []struct {
		name string
		path string
		want []string
		omit []string
	}{
		{"full", "", []string{"a/tracked.txt", "b/new.txt", "a/deleted.txt", "+changed line", "+added line", "-removed line"}, nil},
		{"single path", "tracked.txt", []string{"a/tracked.txt", "+changed line", "-initial"}, []string{"new.txt", "deleted.txt"}},
		{"absent path", "missing.txt", nil, []string{"diff --git"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			res, err := GetCheckpointDiff(context.Background(), root, "session-diff", "turn-diff", tc.path)
			if err != nil || res == nil || res.TurnID != post.TurnID || res.Commit != post.Commit || res.BaseCommit != pre.Commit || res.Truncated {
				t.Fatalf("checkpoint diff = %+v, %v", res, err)
			}
			for _, want := range tc.want {
				if !strings.Contains(res.Diff, want) {
					t.Errorf("diff does not contain %q: %q", want, res.Diff)
				}
			}
			for _, omit := range tc.omit {
				if strings.Contains(res.Diff, omit) {
					t.Errorf("diff contains excluded %q: %q", omit, res.Diff)
				}
			}
			if tc.path == "" && (res.FilesChanged != 3 || res.Additions != 2 || res.Deletions != 2) {
				t.Errorf("full diff stats = %d files, +%d/-%d; want 3, +2/-2", res.FilesChanged, res.Additions, res.Deletions)
			}
		})
	}
	for _, tc := range []struct {
		path string
		want error
	}{
		{".gemini/secret", ErrPathOutOfBounds},
		{"nested/.GeMiNi. /secret", ErrPathOutOfBounds},
		{`nested\.GEMINI..\secret`, ErrPathOutOfBounds},
		{".worktrees/child/file", ErrForbiddenPath},
		{"nested/.WoRkTrEeS/file", ErrForbiddenPath},
		{"../outside.txt", ErrPathOutOfBounds},
	} {
		t.Run("forbidden "+tc.path, func(t *testing.T) {
			if _, err := GetCheckpointDiff(context.Background(), root, "session-diff", "turn-diff", tc.path); !errors.Is(err, tc.want) {
				t.Fatalf("diff path %q error = %v, want %v", tc.path, err, tc.want)
			}
		})
	}
	if _, err := GetCheckpointDiff(context.Background(), root, "session-diff", "turn-missing", ""); !errors.Is(err, ErrCheckpointNotFound) {
		t.Fatalf("missing checkpoint diff error = %v, want ErrCheckpointNotFound", err)
	}
}

func TestGetCheckpointDiffTruncatesAtUTF8Boundary(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	pre := captureCheckpointTest(t, root, "session-large", "turn-large_pre", "", "pre")
	writeWorkspaceFile(t, root, "tracked.txt", []byte(strings.Repeat("世界\n", MaxCheckpointDiffBytes/6)))
	captureCheckpointTest(t, root, "session-large", "turn-large", pre.Ref, "post")
	res, err := GetCheckpointDiff(context.Background(), root, "session-large", "turn-large", "")
	if err != nil || res == nil {
		t.Fatalf("large checkpoint diff = %+v, %v", res, err)
	}
	if MaxCheckpointDiffBytes != 2<<20 || !res.Truncated || len(res.Diff) > MaxCheckpointDiffBytes || !utf8.ValidString(res.Diff) {
		t.Fatalf("diff limit: cap=%d, bytes=%d, truncated=%v, utf8=%v", MaxCheckpointDiffBytes, len(res.Diff), res.Truncated, utf8.ValidString(res.Diff))
	}
}

func TestRestoreCheckpointPreservesIndexHeadWorktreesAndCreatesUndo(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	writeWorkspaceFile(t, root, "deleted.txt", []byte("baseline deletion\n"))
	runTestGit(t, root, "add", "--", "deleted.txt")
	runTestGit(t, root, "commit", "-m", "restore baseline")
	runTestGit(t, root, "config", "core.logAllRefUpdates", "always")
	writeWorkspaceFile(t, root, ".git/info/exclude", []byte(".worktrees/\n"))
	pre := captureCheckpointTest(t, root, "session-restore", "turn-restore_pre", "", "pre")
	writeWorkspaceFile(t, root, "tracked.txt", []byte("checkpoint content\n"))
	writeWorkspaceFile(t, root, "captured.txt", []byte("captured untracked\n"))
	if err := os.Remove(filepath.Join(root, "deleted.txt")); err != nil {
		t.Fatal(err)
	}
	checkpoint := captureCheckpointTest(t, root, "session-restore", "turn-restore", pre.Ref, "post")

	writeWorkspaceFile(t, root, "tracked.txt", []byte("user staged content\n"))
	runTestGit(t, root, "add", "--", "tracked.txt")
	writeWorkspaceFile(t, root, "tracked.txt", []byte("future working content\n"))
	writeWorkspaceFile(t, root, "deleted.txt", []byte("future resurrected file\n"))
	writeWorkspaceFile(t, root, "later.txt", []byte("future untracked\n"))
	writeWorkspaceFile(t, root, ".worktrees/child/keep.txt", []byte("managed worktree must remain\n"))
	if err := os.Remove(filepath.Join(root, "captured.txt")); err != nil {
		t.Fatal(err)
	}
	before := checkpointTestRepositorySnapshot(t, root)
	res, err := RestoreCheckpoint(context.Background(), root, "session-restore", "turn-restore")
	if err != nil || res == nil || res.RestoredTurnID != "turn-restore" || res.UndoTurnID == "" || res.Commit != checkpoint.Commit {
		t.Fatalf("restore result = %+v, %v", res, err)
	}
	if !strings.HasPrefix(res.UndoTurnID, "pre_restore_") {
		t.Fatalf("undo turn ID = %q, want pre_restore_ prefix", res.UndoTurnID)
	}
	assertGitWriteFile(t, root, "tracked.txt", "checkpoint content\n")
	assertGitWriteFile(t, root, "captured.txt", "captured untracked\n")
	assertGitWriteFile(t, root, ".worktrees/child/keep.txt", "managed worktree must remain\n")
	for _, path := range []string{"deleted.txt", "later.txt"} {
		if _, err := os.Stat(filepath.Join(root, path)); !os.IsNotExist(err) {
			t.Errorf("restored tree should remove %q, got %v", path, err)
		}
	}
	undoRef := "refs/tern/checkpoints/session-restore/" + res.UndoTurnID
	assertCheckpointTestTree(t, root, undoRef, map[string]string{
		"tracked.txt": "future working content\n", "deleted.txt": "future resurrected file\n", "later.txt": "future untracked\n",
	}, "captured.txt", ".worktrees/child/keep.txt")
	list, err := ListCheckpoints(context.Background(), root, "session-restore")
	if err != nil {
		t.Fatal(err)
	}
	foundUndo := false
	for _, info := range list {
		if info.TurnID == res.UndoTurnID {
			foundUndo = true
			if info.Phase != "pre_restore" {
				t.Errorf("undo phase = %q, want pre_restore", info.Phase)
			}
		}
	}
	if !foundUndo {
		t.Fatal("restore did not preserve a visible undo checkpoint")
	}
	assertCheckpointTestRepositoryUnchanged(t, root, before)

	if _, err := RestoreCheckpoint(context.Background(), root, "session-restore", res.UndoTurnID); err != nil {
		t.Fatalf("restore undo checkpoint: %v", err)
	}
	assertGitWriteFile(t, root, "tracked.txt", "future working content\n")
	assertGitWriteFile(t, root, "deleted.txt", "future resurrected file\n")
	assertGitWriteFile(t, root, "later.txt", "future untracked\n")
	assertGitWriteFile(t, root, ".worktrees/child/keep.txt", "managed worktree must remain\n")
	if _, err := os.Stat(filepath.Join(root, "captured.txt")); !os.IsNotExist(err) {
		t.Errorf("undo should remove captured.txt, got %v", err)
	}
	assertCheckpointTestRepositoryUnchanged(t, root, before)
}

// Build adversarial paths entirely inside Git objects, so these fixtures also
// cover NTFS-normalized names without creating trailing-dot/space Windows files.
func checkpointTestGitInput(t *testing.T, root, input string, args ...string) string {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = root
	cmd.Env = append(os.Environ(), "GIT_TERMINAL_PROMPT=0", "LC_ALL=C")
	cmd.Stdin = strings.NewReader(input)
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("git %v failed: %v\n%s", args, err, out)
	}
	return strings.TrimSpace(string(out))
}

func TestRestoreCheckpointRejectsForbiddenTargetTree(t *testing.T) {
	for _, directory := range []string{".gemini", ".GEMINI", ".GeMiNi. ", ".worktrees"} {
		t.Run(directory, func(t *testing.T) {
			root := setupGitWriteRepo(t, true)
			blob := checkpointTestGitInput(t, root, "malicious fixture must not be restored\n", "hash-object", "-w", "--stdin")
			childTree := checkpointTestGitInput(t, root, "100644 blob "+blob+"\tsecret\n", "mktree")
			trackedBlob := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "HEAD:tracked.txt"))
			tree := checkpointTestGitInput(t, root, "040000 tree "+childTree+"\t"+directory+"\n100644 blob "+trackedBlob+"\ttracked.txt\n", "mktree")
			commit := checkpointTestGitInput(t, root, "malicious target fixture\n", "commit-tree", tree, "-p", "HEAD")
			runTestGit(t, root, "update-ref", "refs/tern/checkpoints/session-malicious/turn-malicious", commit)
			writeWorkspaceFile(t, root, "tracked.txt", []byte("safe current working content\n"))
			before := checkpointTestRepositorySnapshot(t, root)
			if _, err := RestoreCheckpoint(context.Background(), root, "session-malicious", "turn-malicious"); !errors.Is(err, ErrForbiddenPath) || !errors.Is(err, config.ErrForbiddenPath) {
				t.Fatalf("malicious target restore error = %v, want aliased ErrForbiddenPath", err)
			}
			assertGitWriteFile(t, root, "tracked.txt", "safe current working content\n")
			if _, err := os.Lstat(filepath.Join(root, directory)); !os.IsNotExist(err) {
				t.Errorf("forbidden target directory was materialized: %v", err)
			}
			assertCheckpointTestRepositoryUnchanged(t, root, before)
		})
	}
}

func TestCaptureCheckpointWithoutCommittedRepository(t *testing.T) {
	for _, gitRepository := range []bool{false, true} {
		name := "non Git directory"
		if gitRepository {
			name = "unborn HEAD"
		}
		t.Run(name, func(t *testing.T) {
			root := setupGitWriteRepo(t, false)
			if !gitRepository {
				root = t.TempDir()
			}
			writeWorkspaceFile(t, root, "untracked.txt", []byte("no committed history\n"))
			info, created, err := CaptureCheckpoint(context.Background(), root, "session-empty", "turn-empty", "", "post")
			if info != nil || created {
				t.Fatalf("capture without committed repository = %+v, %v, %v; want nil, false", info, created, err)
			}
			if gitRepository && err != nil {
				t.Fatalf("unborn HEAD capture error = %v, want nil", err)
			}
			if !gitRepository && !errors.Is(err, ErrNotGitRepo) {
				t.Fatalf("non Git capture error = %v, want ErrNotGitRepo", err)
			}
		})
	}
}

func TestCheckpointIdentifierValidation(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	for _, invalid := range []string{"", " ", "-option", ".", "..", "session/name", `session\name`, "name@{1}", "name:other", "name\x00other", "name\nother", "会话"} {
		for _, field := range []string{"session", "turn"} {
			t.Run(field+" "+fmt.Sprintf("%q", invalid), func(t *testing.T) {
				session, turn := "session-valid", "turn-valid"
				if field == "session" {
					session = invalid
				} else {
					turn = invalid
				}
				if _, _, err := CaptureCheckpoint(context.Background(), root, session, turn, "", "post"); !errors.Is(err, ErrInvalidCheckpoint) {
					t.Errorf("capture invalid %s = %v, want ErrInvalidCheckpoint", field, err)
				}
				if _, err := GetCheckpointDiff(context.Background(), root, session, turn, ""); !errors.Is(err, ErrInvalidCheckpoint) {
					t.Errorf("diff invalid %s = %v, want ErrInvalidCheckpoint", field, err)
				}
				if _, err := RestoreCheckpoint(context.Background(), root, session, turn); !errors.Is(err, ErrInvalidCheckpoint) {
					t.Errorf("restore invalid %s = %v, want ErrInvalidCheckpoint", field, err)
				}
				if field == "session" {
					if _, err := ListCheckpoints(context.Background(), root, session); !errors.Is(err, ErrInvalidCheckpoint) {
						t.Errorf("list invalid session = %v, want ErrInvalidCheckpoint", err)
					}
				}
			})
		}
	}
	for _, tc := range []struct {
		name    string
		session string
		turn    string
	}{
		{"session longer than 80 bytes", strings.Repeat("a", 81), "turn-valid"},
		{"turn longer than 64 bytes", "session-valid", strings.Repeat("a", 65)},
		{"dot in turn ID", "session-valid", "turn.invalid"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if _, _, err := CaptureCheckpoint(context.Background(), root, tc.session, tc.turn, "", "post"); !errors.Is(err, ErrInvalidCheckpoint) {
				t.Fatalf("invalid identifier capture error = %v, want ErrInvalidCheckpoint", err)
			}
		})
	}
	if info := captureCheckpointTest(t, root, "session.v2", "turn-valid", "", "post"); info.Ref != "refs/tern/checkpoints/session.v2/turn-valid" {
		t.Fatalf("dotted session checkpoint ref = %q", info.Ref)
	}
}

func TestCleanupSessionCheckpointIndex(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	writeWorkspaceFile(t, root, "tracked.txt", []byte("dirty checkpoint\n"))
	info := captureCheckpointTest(t, root, "session-cleanup", "turn-cleanup", "", "post")
	commonDir := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "--git-common-dir"))
	if !filepath.IsAbs(commonDir) {
		commonDir = filepath.Join(root, commonDir)
	}
	indexDir := filepath.Join(commonDir, "tern-checkpoint-indexes")
	index := filepath.Join(indexDir, "session-cleanup.idx")
	if _, err := os.Stat(index); err != nil {
		t.Fatalf("capture did not create its scratch index %q: %v", index, err)
	}
	otherIndex := filepath.Join(indexDir, "session-other.idx")
	if err := os.WriteFile(otherIndex, []byte("another session's index fixture"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(index+".lock", []byte("stale scratch lock fixture"), 0o600); err != nil {
		t.Fatal(err)
	}
	before := checkpointTestRepositorySnapshot(t, root)
	for i := 0; i < 2; i++ {
		if err := CleanupSessionCheckpointIndex(context.Background(), root, "session-cleanup"); err != nil {
			t.Fatalf("cleanup attempt %d: %v", i+1, err)
		}
	}
	for _, path := range []string{index, index + ".lock"} {
		if _, err := os.Stat(path); !os.IsNotExist(err) {
			t.Errorf("scratch file %q survived cleanup: %v", path, err)
		}
	}
	if data, err := os.ReadFile(otherIndex); err != nil || string(data) != "another session's index fixture" {
		t.Errorf("cleanup changed another session's scratch index: %q, %v", data, err)
	}
	if !checkpointTestRefExists(t, root, info.Ref) {
		t.Error("scratch cleanup deleted the durable checkpoint ref")
	}
	assertCheckpointTestRepositoryUnchanged(t, root, before)
}

func TestCheckpointOperationsRespectSessionLockDeadline(t *testing.T) {
	const session = "session-lock-deadline"
	// A non-repository directory ensures the operation must stop while waiting
	// for the canonical-root lock, before attempting any Git subprocess or filesystem writes.
	root := t.TempDir()
	lockRoot, err := resolveCheckpointLockRoot(root)
	if err != nil {
		t.Fatal(err)
	}
	unlock, err := lockCheckpointRoot(context.Background(), lockRoot)
	if err != nil {
		t.Fatal(err)
	}
	defer unlock()
	for _, tc := range []struct {
		name string
		call func(context.Context) error
	}{
		{"capture", func(ctx context.Context) error {
			_, _, err := CaptureCheckpoint(ctx, root, session, "turn-lock", "", "post")
			return err
		}},
		{"list", func(ctx context.Context) error {
			_, err := ListCheckpoints(ctx, root, session)
			return err
		}},
		{"diff", func(ctx context.Context) error {
			_, err := GetCheckpointDiff(ctx, root, session, "turn-lock", "")
			return err
		}},
		{"restore", func(ctx context.Context) error {
			_, err := RestoreCheckpoint(ctx, root, session, "turn-lock")
			return err
		}},
		{"cleanup", func(ctx context.Context) error {
			return CleanupSessionCheckpointIndex(ctx, root, session)
		}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 10*time.Millisecond)
			defer cancel()
			if err := tc.call(ctx); !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("blocked %s error = %v, want context.DeadlineExceeded", tc.name, err)
			}
		})
	}
}
