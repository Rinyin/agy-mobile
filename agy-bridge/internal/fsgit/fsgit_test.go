package fsgit

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

func setupFSWorkspace(t *testing.T) (root string, outside string, symlinksSupported bool) {
	t.Helper()
	base := t.TempDir()
	root = filepath.Join(base, "project")
	outside = filepath.Join(base, "project_outside") // tests prefix collision too
	if err := os.MkdirAll(filepath.Join(root, "a", "b"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(outside, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "README.md"), []byte("# Hello 世界\nline 2\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "a", "inside.txt"), []byte("inside content\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(outside, "secret.txt"), []byte("top secret\n"), 0o644); err != nil {
		t.Fatal(err)
	}

	// Valid internal symlink (on Windows without Developer Mode, symlink creation may require elevation).
	if err := os.Symlink(filepath.Join("..", "README.md"), filepath.Join(root, "a", "valid_link.md")); err != nil {
		if runtime.GOOS == "windows" {
			// Fallback: create a Windows directory junction (does NOT require elevation!) to still test escape containment.
			_ = exec.Command("cmd", "/c", "mklink", "/J", filepath.Join(root, "escape_dir"), outside).Run()
			return root, outside, false
		}
		t.Fatal(err)
	}
	// Direct symlink escaping outside root
	if err := os.Symlink(filepath.Join(outside, "secret.txt"), filepath.Join(root, "escape_file.txt")); err != nil {
		t.Fatal(err)
	}
	// Directory symlink escaping outside root
	if err := os.Symlink(outside, filepath.Join(root, "escape_dir")); err != nil {
		t.Fatal(err)
	}
	// Nested symlink chain escaping outside root: a/b/nested -> ../../escape_dir/secret.txt
	if err := os.Symlink(filepath.Join("..", "..", "escape_dir", "secret.txt"), filepath.Join(root, "a", "b", "nested_escape.txt")); err != nil {
		t.Fatal(err)
	}
	// Dangling symlink pointing outside root
	if err := os.Symlink(filepath.Join(outside, "nonexistent.txt"), filepath.Join(root, "dangling_out.txt")); err != nil {
		t.Fatal(err)
	}

	return root, outside, true
}

func TestSafeResolvePath_TraversalAndNestedSymlinkEscape(t *testing.T) {
	root, _, symlinksSupported := setupFSWorkspace(t)
	realRoot, err := filepath.EvalSymlinks(root)
	if err != nil {
		t.Fatal(err)
	}

	// Valid paths
	validCases := []struct {
		rel  string
		want string
	}{
		{"", realRoot},
		{".", realRoot},
		{"README.md", filepath.Join(realRoot, "README.md")},
		{"a/inside.txt", filepath.Join(realRoot, "a", "inside.txt")},
		{`a\inside.txt`, filepath.Join(realRoot, "a", "inside.txt")},
		{"a/../README.md", filepath.Join(realRoot, "README.md")},
		{"a/deleted_file.go", filepath.Join(realRoot, "a", "deleted_file.go")},
	}
	if symlinksSupported {
		validCases = append(validCases, struct {
			rel  string
			want string
		}{"a/valid_link.md", filepath.Join(realRoot, "README.md")})
	}
	for _, tc := range validCases {
		got, err := SafeResolvePath(root, tc.rel)
		if err != nil {
			t.Errorf("SafeResolvePath(%q) unexpected error: %v", tc.rel, err)
			continue
		}
		if !fsPathsEqual(got, tc.want) {
			t.Errorf("SafeResolvePath(%q) = %q, want %q", tc.rel, got, tc.want)
		}
	}

	// Forbidden / escaping paths (including Windows drive-relative, UNC, backslash traversal, and junction escapes).
	badPaths := []string{
		"../../etc/passwd",
		"..",
		"a/../../etc/passwd",
		`a\..\..\secret.txt`,
		"../project_outside/secret.txt",
		"/etc/passwd",
		`\Windows\System32\drivers\etc\hosts`,
		`\\server\share\secret.txt`,
		`//server/share/secret.txt`,
		`C:\Windows\System32`,
		`C:secret.txt`,
		`d:..\secret.txt`,
		filepath.Join(root, "README.md"), // absolute path even inside root must be rejected
		"README.md\x00.txt",
		"escape_dir/secret.txt",
		"escape_dir/../project/README.md",
	}
	if symlinksSupported {
		badPaths = append(badPaths,
			"escape_file.txt",
			"a/b/nested_escape.txt",
			"dangling_out.txt",
		)
	}
	for _, bad := range badPaths {
		got, err := SafeResolvePath(root, bad)
		if !errors.Is(err, ErrPathOutOfBounds) {
			t.Errorf("SafeResolvePath(%q) = (%q, %v), expected ErrPathOutOfBounds", bad, got, err)
		}
	}

	if runtime.GOOS == "windows" {
		// Case-insensitive same-volume containment vs different-volume rejection.
		if !isWithinRoot(realRoot, strings.ToUpper(filepath.Join(realRoot, "README.md"))) {
			t.Errorf("expected case-insensitive isWithinRoot to allow same-root uppercase path")
		}
		if isWithinRoot(`C:\proj`, `D:\proj\file.txt`) {
			t.Errorf("expected different Windows drive letter to be rejected")
		}
		if isWithinRoot(`C:\proj`, `C:\proj_outside\file.txt`) {
			t.Errorf("expected sibling prefix collision to be rejected")
		}
	}
}

func TestListTree(t *testing.T) {
	root, _, _ := setupFSWorkspace(t)

	entries, err := ListTree(root, "")
	if err != nil {
		t.Fatalf("ListTree root failed: %v", err)
	}

	// Directory "a" must come before file "README.md"; escaping symlinks must be omitted.
	foundDir := false
	foundReadme := false
	for _, e := range entries {
		if e.Name == "escape_file.txt" || e.Name == "escape_dir" || e.Name == "dangling_out.txt" {
			t.Errorf("escaping symlink %q should not appear in ListTree output", e.Name)
		}
		if e.Name == "a" && e.IsDir && e.Path == "a" {
			foundDir = true
		}
		if e.Name == "README.md" && !e.IsDir && e.Path == "README.md" && e.Size > 0 {
			foundReadme = true
		}
	}
	if !foundDir || !foundReadme {
		t.Fatalf("expected dir 'a' and file 'README.md' in %+v", entries)
	}
	if !entries[0].IsDir {
		t.Errorf("expected directories sorted before files, got %+v", entries)
	}

	if _, err := ListTree(root, "../../etc"); !errors.Is(err, ErrPathOutOfBounds) {
		t.Fatalf("expected ErrPathOutOfBounds for traversal, got %v", err)
	}
}

func TestReadFile_TextBinaryOversizedAndEscape(t *testing.T) {
	root, _, symlinksSupported := setupFSWorkspace(t)

	// Valid UTF-8 text file
	fc, err := ReadFile(root, "README.md", 0)
	if err != nil {
		t.Fatalf("ReadFile valid failed: %v", err)
	}
	if fc.Content != "# Hello 世界\nline 2\n" || fc.Path != "README.md" || fc.Name != "README.md" {
		t.Fatalf("unexpected FileContent: %+v", fc)
	}

	// Binary file containing NUL bytes
	if err := os.WriteFile(filepath.Join(root, "bin_nul.dat"), []byte{'P', 'N', 'G', 0x00, 0x01, 0x02}, 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := ReadFile(root, "bin_nul.dat", 0); !errors.Is(err, ErrBinaryFile) {
		t.Fatalf("expected ErrBinaryFile for NUL byte file, got %v", err)
	}

	// Binary file containing invalid UTF-8 without NUL bytes
	if err := os.WriteFile(filepath.Join(root, "bin_utf8.dat"), []byte{0xff, 0xfe, 0x80, 0x81}, 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := ReadFile(root, "bin_utf8.dat", 0); !errors.Is(err, ErrBinaryFile) {
		t.Fatalf("expected ErrBinaryFile for invalid UTF-8 file, got %v", err)
	}

	// Oversized file
	if err := os.WriteFile(filepath.Join(root, "big.txt"), []byte(strings.Repeat("a", 256)), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := ReadFile(root, "big.txt", 128); !errors.Is(err, ErrFileTooLarge) {
		t.Fatalf("expected ErrFileTooLarge, got %v", err)
	}

	// Traversal & symlink/junction escape
	if _, err := ReadFile(root, "../../etc/passwd", 0); !errors.Is(err, ErrPathOutOfBounds) {
		t.Fatalf("expected ErrPathOutOfBounds, got %v", err)
	}
	if _, err := ReadFile(root, "escape_dir/secret.txt", 0); !errors.Is(err, ErrPathOutOfBounds) {
		t.Fatalf("expected ErrPathOutOfBounds for escape_dir, got %v", err)
	}
	if symlinksSupported {
		if _, err := ReadFile(root, "a/b/nested_escape.txt", 0); !errors.Is(err, ErrPathOutOfBounds) {
			t.Fatalf("expected ErrPathOutOfBounds for nested symlink, got %v", err)
		}
	}
}

func runTestGit(t *testing.T, dir string, args ...string) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "git", args...)
	cmd.Dir = dir
	cmd.Env = append(os.Environ(), "GIT_TERMINAL_PROMPT=0", "LC_ALL=C")
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("git %v failed: %v\n%s", args, err, string(out))
	}
}

func TestGitInspection_RealTempRepo(t *testing.T) {
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("git binary not installed")
	}

	repo := t.TempDir()
	ctx := context.Background()

	// Non-git directory must return ErrNotGitRepo.
	if _, err := GitStatus(ctx, repo); !errors.Is(err, ErrNotGitRepo) {
		t.Fatalf("expected ErrNotGitRepo before git init, got %v", err)
	}

	runTestGit(t, repo, "init", "-b", "main")
	runTestGit(t, repo, "config", "user.name", "Test Author")
	runTestGit(t, repo, "config", "user.email", "test@example.com")

	// Empty repo (0 commits) should succeed cleanly.
	emptyLog, err := GitLog(ctx, repo, 10)
	if err != nil {
		t.Fatalf("GitLog on empty repo failed: %v", err)
	}
	if len(emptyLog) != 0 {
		t.Fatalf("expected 0 commits on empty repo, got %d", len(emptyLog))
	}
	emptyStatus, err := GitStatus(ctx, repo)
	if err != nil {
		t.Fatalf("GitStatus on empty repo failed: %v", err)
	}
	if emptyStatus.Branch != "main" || !emptyStatus.Clean || emptyStatus.DirtyCount != 0 {
		t.Fatalf("unexpected empty repo status: %+v", emptyStatus)
	}

	// Commit 1
	if err := os.WriteFile(filepath.Join(repo, "app.go"), []byte("package main\n\nfunc hello() string {\n\treturn \"v1\"\n}\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(repo, "keep.txt"), []byte("line1\nline2\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(repo, "remove_me.txt"), []byte("bye\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	runTestGit(t, repo, "add", ".")
	runTestGit(t, repo, "commit", "-m", "initial commit")

	// Commit 2
	if err := os.WriteFile(filepath.Join(repo, "keep.txt"), []byte("line1\nline2\nline3\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	runTestGit(t, repo, "add", "keep.txt")
	runTestGit(t, repo, "commit", "-m", "add line3")

	// Verify GitLog ordering & limit
	commits, err := GitLog(ctx, repo, 10)
	if err != nil {
		t.Fatalf("GitLog failed: %v", err)
	}
	if len(commits) != 2 {
		t.Fatalf("expected 2 commits, got %d", len(commits))
	}
	if commits[0].Subject != "add line3" || commits[1].Subject != "initial commit" {
		t.Errorf("unexpected commit order/subjects: %+v", commits)
	}
	if commits[0].Author != "Test Author" || commits[0].Hash == "" || commits[0].ShortHash == "" || commits[0].Date == "" {
		t.Errorf("incomplete commit metadata: %+v", commits[0])
	}
	limited, err := GitLog(ctx, repo, 1)
	if err != nil || len(limited) != 1 || limited[0].Subject != "add line3" {
		t.Fatalf("GitLog limit=1 failed: %+v, err=%v", limited, err)
	}

	// Create staged change, unstaged change, deleted working-tree file, and untracked file.
	if err := os.WriteFile(filepath.Join(repo, "keep.txt"), []byte("line1\nline2\nline3\nstaged4\nstaged5\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	runTestGit(t, repo, "add", "keep.txt")

	if err := os.WriteFile(filepath.Join(repo, "app.go"), []byte("package main\n\nfunc hello() string {\n\treturn \"v2\"\n}\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(filepath.Join(repo, "remove_me.txt")); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(repo, "notes.txt"), []byte("untracked 1\nuntracked 2\n"), 0o644); err != nil {
		t.Fatal(err)
	}

	st, err := GitStatus(ctx, repo)
	if err != nil {
		t.Fatalf("GitStatus failed: %v", err)
	}
	if st.Branch != "main" || st.Clean || st.DirtyCount != 4 {
		t.Fatalf("unexpected GitStatus summary: %+v", st)
	}
	if len(st.Staged) != 1 || st.Staged[0].Path != "keep.txt" || st.Staged[0].Added != 2 || st.Staged[0].Deleted != 0 {
		t.Errorf("unexpected staged entries: %+v", st.Staged)
	}
	if len(st.Unstaged) != 2 {
		t.Errorf("expected 2 unstaged entries (app.go, remove_me.txt), got %+v", st.Unstaged)
	}
	if len(st.Untracked) != 1 || st.Untracked[0].Path != "notes.txt" || st.Untracked[0].Added != 2 {
		t.Errorf("unexpected untracked entries: %+v", st.Untracked)
	}

	// Verify GitDiff: staged, unstaged single file, deleted file, untracked file, and path traversal block.
	stagedDiff, err := GitDiff(ctx, repo, "keep.txt", true)
	if err != nil {
		t.Fatalf("GitDiff staged failed: %v", err)
	}
	if !strings.Contains(stagedDiff.Diff, "+staged4") || !stagedDiff.Staged {
		t.Errorf("unexpected staged diff: %+v", stagedDiff)
	}

	unstagedDiff, err := GitDiff(ctx, repo, "app.go", false)
	if err != nil {
		t.Fatalf("GitDiff unstaged failed: %v", err)
	}
	if !strings.Contains(unstagedDiff.Diff, `-	return "v1"`) || !strings.Contains(unstagedDiff.Diff, `+	return "v2"`) {
		t.Errorf("unexpected unstaged diff: %q", unstagedDiff.Diff)
	}

	deletedDiff, err := GitDiff(ctx, repo, "remove_me.txt", false)
	if err != nil {
		t.Fatalf("GitDiff on deleted working-tree file failed: %v", err)
	}
	if !strings.Contains(deletedDiff.Diff, "-bye") {
		t.Errorf("expected deleted file diff to contain -bye, got %q", deletedDiff.Diff)
	}

	untrackedDiff, err := GitDiff(ctx, repo, "notes.txt", false)
	if err != nil {
		t.Fatalf("GitDiff on untracked file failed: %v", err)
	}
	if !strings.Contains(untrackedDiff.Diff, "+untracked 1") {
		t.Errorf("expected untracked file diff to contain +untracked 1, got %q", untrackedDiff.Diff)
	}

	// Path traversal in GitDiff must return ErrPathOutOfBounds.
	if _, err := GitDiff(ctx, repo, "../../etc/passwd", false); !errors.Is(err, ErrPathOutOfBounds) {
		t.Fatalf("expected ErrPathOutOfBounds for GitDiff traversal, got %v", err)
	}

	// Verify git mv rename parsing in GitStatus (porcelain -z + numstat -z).
	runTestGit(t, repo, "mv", "keep.txt", "renamed_keep.txt")
	stRename, err := GitStatus(ctx, repo)
	if err != nil {
		t.Fatalf("GitStatus after git mv failed: %v", err)
	}
	foundRename := false
	for _, f := range stRename.Staged {
		if f.Path == "renamed_keep.txt" && f.OldPath == "keep.txt" && f.Status == "renamed" {
			foundRename = true
			if f.Added != 2 {
				t.Errorf("expected renamed_keep.txt added=2, got %+v", f)
			}
		}
	}
	if !foundRename {
		t.Errorf("expected renamed_keep.txt (from keep.txt) in staged entries, got %+v", stRename.Staged)
	}
}
