package fsgit

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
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
		if err := os.Symlink("escape_dir/../README.md", filepath.Join(root, "indirect-traversal")); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(filepath.Join(root, "escape_dir")+"/../README.md", filepath.Join(root, "absolute-indirect-traversal")); err != nil {
			t.Fatal(err)
		}
		badPaths = append(badPaths,
			"escape_file.txt",
			"a/b/nested_escape.txt",
			"dangling_out.txt",
			"indirect-traversal",
			"absolute-indirect-traversal",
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

func writeWorkspaceFile(t *testing.T, root, rel string, data []byte) {
	t.Helper()
	p := filepath.Join(root, filepath.FromSlash(rel))
	if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p, data, 0o644); err != nil {
		t.Fatal(err)
	}
}

func setupGitWorkspace(t *testing.T) string {
	t.Helper()
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("git binary not installed")
	}
	root := t.TempDir()
	runTestGit(t, root, "init", "-b", "main")
	runTestGit(t, root, "config", "user.name", "Test Author")
	runTestGit(t, root, "config", "user.email", "test@example.com")
	writeWorkspaceFile(t, root, "tracked.txt", []byte("initial\n"))
	runTestGit(t, root, "add", "tracked.txt")
	runTestGit(t, root, "commit", "-m", "initial commit", "-m", "First paragraph.\n\nSecond paragraph.")
	return root
}

func TestSafeResolvePath_CredentialSegmentsAndAuthorizedRoot(t *testing.T) {
	forbiddenRoot := filepath.Join(t.TempDir(), ".gemini", "authorized-project")
	writeWorkspaceFile(t, forbiddenRoot, "safe.txt", []byte("safe\n"))
	if _, err := SafeResolvePath(forbiddenRoot, "safe.txt"); !errors.Is(err, ErrPathOutOfBounds) {
		t.Fatalf("project root below credential-named ancestor = %v, want ErrPathOutOfBounds", err)
	}
	root := filepath.Join(t.TempDir(), "authorized-project")
	writeWorkspaceFile(t, root, "safe.txt", []byte("safe\n"))
	if _, err := SafeResolvePath(root, "safe.txt"); err != nil {
		t.Fatalf("authorized project root: %v", err)
	}
	for _, p := range []string{".gemini/token", ".GEMINI/token", "a/.GeMiNi. /token", `a\.gemini..\token`, ".gemini/../safe.txt"} {
		if _, err := SafeResolvePath(root, p); !errors.Is(err, ErrPathOutOfBounds) {
			t.Errorf("SafeResolvePath(%q) = %v", p, err)
		}
	}
	writeWorkspaceFile(t, root, ".GeMiNi./token", []byte("private\n"))
	if err := os.Symlink(".GeMiNi.", filepath.Join(root, "alias")); err != nil {
		if runtime.GOOS == "windows" {
			t.Skip("symlink creation unavailable")
		}
		t.Fatal(err)
	}
	if err := os.Symlink("alias/token", filepath.Join(root, "nested-alias")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(root, ".GeMiNi.", "token"), filepath.Join(root, "absolute-alias")); err != nil {
		t.Fatal(err)
	}
	for _, p := range []string{"alias/token", "nested-alias", "absolute-alias"} {
		if _, err := SafeResolvePath(root, p); !errors.Is(err, ErrPathOutOfBounds) {
			t.Errorf("credential link %q = %v", p, err)
		}
	}
	entries, err := ListTree(root, "")
	if err != nil {
		t.Fatal(err)
	}
	for _, entry := range entries {
		if entry.Name != "safe.txt" {
			t.Errorf("credential entry exposed: %+v", entry)
		}
	}
}

func TestListFiles_FiltersSortsAndSkips(t *testing.T) {
	root, _, symlinksSupported := setupFSWorkspace(t)
	for _, name := range []string{".GIT", "NODE_MODULES", "DIST", "TARGET", "BUILD", ".GRADLE", ".NEXT", ".TURBO", "__PYCACHE__", ".VENV", ".gemini", ".GeMiNi."} {
		writeWorkspaceFile(t, root, name+"/hidden.txt", []byte("hidden\n"))
	}
	const credentialAlias = ".GEMINI. /hidden.txt"
	if runtime.GOOS != "windows" {
		writeWorkspaceFile(t, root, credentialAlias, []byte("hidden\n"))
	}
	if _, err := SafeResolvePath(root, credentialAlias); !errors.Is(err, ErrPathOutOfBounds) {
		t.Errorf("SafeResolvePath(%q) = %v", credentialAlias, err)
	}
	if !HasGeminiSegment(credentialAlias) {
		t.Errorf("HasGeminiSegment(%q) = false", credentialAlias)
	}
	writeWorkspaceFile(t, root, "a/A.txt", []byte("A\n"))
	writeWorkspaceFile(t, root, "a/z.txt", []byte("z\n"))
	if symlinksSupported {
		if err := os.Symlink("a", filepath.Join(root, "directory-link")); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(".gemini/hidden.txt", filepath.Join(root, "credential-link.txt")); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink("missing.txt", filepath.Join(root, "dangling.txt")); err != nil {
			t.Fatal(err)
		}
		res, err := ListFiles(context.Background(), root, "directory-link", "", 0)
		if err != nil || res.Total != 0 || res.Files == nil {
			t.Fatalf("directory link target indexed: %+v, %v", res, err)
		}
	}
	res, err := ListFiles(context.Background(), root, "", "  A/  ", 2)
	if err != nil {
		t.Fatal(err)
	}
	wantTotal := 3
	if symlinksSupported {
		wantTotal++
	}
	if res.Total != wantTotal || !res.Truncated || len(res.Files) != 2 {
		t.Fatalf("unexpected index: %+v", res)
	}
	if res.Files[0].Path != "a/A.txt" || res.Files[1].Path != "a/inside.txt" || res.Files[0].Name != "A.txt" || res.Files[0].Dir != "a" || res.Files[0].IsDir {
		t.Fatalf("unexpected ordering or metadata: %+v", res.Files)
	}
	all, err := ListFiles(context.Background(), root, "", "", 0)
	if err != nil {
		t.Fatal(err)
	}
	for _, f := range all.Files {
		if strings.Contains(f.Path, "hidden") || strings.Contains(f.Path, "escape") || strings.Contains(f.Path, "dangling") || strings.Contains(f.Path, "directory-link/") || strings.Contains(f.Path, "credential-link") {
			t.Errorf("unsafe/generated file indexed: %+v", f)
		}
		if f.Path == "README.md" && f.Dir != "" {
			t.Errorf("root file parent should be empty: %+v", f)
		}
	}
	if _, err := ListFiles(context.Background(), root, "README.md", "", 0); !errors.Is(err, ErrNotDirectory) {
		t.Fatalf("file target error = %v", err)
	}
	if _, err := ListFiles(context.Background(), root, "../outside", "", 0); !errors.Is(err, ErrPathOutOfBounds) {
		t.Fatalf("escape target error = %v", err)
	}
	sub, err := ListFiles(context.Background(), root, "a", "Z.TXT", 10)
	if err != nil || len(sub.Files) != 1 || sub.Files[0].Path != "a/z.txt" {
		t.Fatalf("subdirectory query = %+v, %v", sub, err)
	}
	empty, err := ListFiles(context.Background(), root, "", "no matches", 0)
	if err != nil {
		t.Fatal(err)
	}
	encoded, err := json.Marshal(empty)
	if err != nil || string(encoded) != `{"files":[],"total":0,"truncated":false}` {
		t.Fatalf("empty JSON = %s, %v", encoded, err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := ListFiles(ctx, root, "", "", 0); !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled index error = %v", err)
	}
	ctx, cancel = context.WithDeadline(context.Background(), time.Now().Add(-time.Second))
	defer cancel()
	if _, err := ListFiles(ctx, root, "", "", 0); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expired index error = %v", err)
	}
}

func TestListFiles_LimitsAndVisitCap(t *testing.T) {
	root := t.TempDir()
	for i := 0; i <= MaxFileIndexLimit; i++ {
		writeWorkspaceFile(t, root, fmt.Sprintf("file-%05d.txt", i), nil)
	}
	for _, tc := range []struct{ limit, want int }{{0, DefaultFileIndexLimit}, {-1, DefaultFileIndexLimit}, {MaxFileIndexLimit + 1, MaxFileIndexLimit}} {
		res, err := ListFiles(context.Background(), root, "", "", tc.limit)
		if err != nil || res.Total != MaxFileIndexLimit+1 || len(res.Files) != tc.want || !res.Truncated {
			t.Fatalf("limit %d = %+v, %v", tc.limit, res, err)
		}
	}
	for i := MaxFileIndexLimit + 1; i < MaxFileIndexVisited; i++ {
		writeWorkspaceFile(t, root, fmt.Sprintf("file-%05d.txt", i), nil)
	}
	res, err := ListFiles(context.Background(), root, "", "no matches", 0)
	if err != nil || res.Total != 0 || !res.Truncated || res.Files == nil {
		t.Fatalf("visit cap = %+v, %v", res, err)
	}
}

func TestGitDiff_UntrackedPreviews(t *testing.T) {
	root := setupGitWorkspace(t)
	files := map[string][]byte{
		"lf.txt": []byte("one\ntwo\n"), "no-lf.txt": []byte("last line"), "empty.txt": {},
		"crlf.txt": []byte("one\r\ntwo\r\n"), "binary.dat": {'a', 0, 'b'}, "invalid.dat": {0xff},
		"oversized.txt":    []byte(strings.Repeat("x", int(MaxUntrackedFileBytes)+1)),
		"large-binary.dat": append([]byte{0}, []byte(strings.Repeat("x", int(MaxUntrackedFileBytes)))...),
	}
	for p, data := range files {
		writeWorkspaceFile(t, root, p, data)
	}
	res, err := GitDiff(context.Background(), root, "", false)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{
		"+++ b/lf.txt\n@@ -0,0 +1,2 @@\n+one\n+two\n",
		"+++ b/no-lf.txt\n@@ -0,0 +1,1 @@\n+last line\n\\ No newline at end of file\n",
		"diff --git a/empty.txt b/empty.txt\nnew file mode 100644\n",
		"+++ b/crlf.txt\n@@ -0,0 +1,2 @@\n+one\r\n+two\r\n",
		"Binary files /dev/null and b/binary.dat differ\n",
		"Binary files /dev/null and b/invalid.dat differ\n",
		"Binary files /dev/null and b/large-binary.dat differ\n",
		"+++ b/oversized.txt\n@@ -0,0 +1,1 @@\n+[untracked file truncated: exceeds 256 KiB preview limit]\n",
	} {
		if !strings.Contains(res.Diff, want) {
			t.Errorf("missing preview %q in %q", want, res.Diff)
		}
	}
	if !res.Truncated || strings.Contains(res.Diff, "+++ b/empty.txt") {
		t.Fatalf("unexpected truncation or empty hunk: %+v", res)
	}
	for _, p := range []string{"lf.txt", "no-lf.txt", "empty.txt", "binary.dat", "oversized.txt"} {
		single, err := GitDiff(context.Background(), root, p, false)
		if err != nil || !strings.Contains(single.Diff, "diff --git a/"+p+" b/"+p+"\n") {
			t.Errorf("single %q = %+v, %v", p, single, err)
		}
	}
	writeWorkspaceFile(t, root, "tracked.txt", []byte("changed\n"))
	res, err = GitDiff(context.Background(), root, "", false)
	if err != nil || !strings.Contains(res.Diff, "+changed\n") || !strings.Contains(res.Diff, "+last line\n") {
		t.Fatalf("tracked and untracked combined = %+v, %v", res, err)
	}
	staged, err := GitDiff(context.Background(), root, "", true)
	if err != nil || staged.Diff != "" || staged.Truncated {
		t.Fatalf("staged includes untracked = %+v, %v", staged, err)
	}
}

func TestGitDiff_OversizedUTF8SampleBoundary(t *testing.T) {
	root := setupGitWorkspace(t)
	data := []byte(strings.Repeat("x", 8191) + "世" + strings.Repeat("x", int(MaxUntrackedFileBytes)))
	writeWorkspaceFile(t, root, "oversized-utf8.txt", data)

	res, err := GitDiff(context.Background(), root, "oversized-utf8.txt", false)
	if err != nil {
		t.Fatal(err)
	}
	if !res.Truncated || !strings.Contains(res.Diff, "[untracked file truncated: exceeds 256 KiB preview limit]") || strings.Contains(res.Diff, "Binary files") {
		t.Fatalf("oversized UTF-8 preview = %+v", res)
	}
}

func TestGitDiff_UntrackedCredentialsAndLinks(t *testing.T) {
	root := setupGitWorkspace(t)
	for _, dir := range []string{".gemini", ".GEMINI."} {
		writeWorkspaceFile(t, root, dir+"/token.txt", []byte("private credential\n"))
	}
	const credentialAlias = ".GeMiNi. /token.txt"
	if runtime.GOOS != "windows" {
		writeWorkspaceFile(t, root, credentialAlias, []byte("private credential\n"))
	}
	if _, err := SafeResolvePath(root, credentialAlias); !errors.Is(err, ErrPathOutOfBounds) {
		t.Errorf("SafeResolvePath(%q) = %v", credentialAlias, err)
	}
	if !HasGeminiSegment(credentialAlias) {
		t.Errorf("HasGeminiSegment(%q) = false", credentialAlias)
	}
	for _, dir := range []string{".gemini", ".GEMINI.", ".GeMiNi. "} {
		if _, err := GitDiff(context.Background(), root, dir+"/token.txt", false); !errors.Is(err, ErrPathOutOfBounds) {
			t.Errorf("credential path %q = %v", dir, err)
		}
	}
	writeWorkspaceFile(t, root, "safe.txt", []byte("safe\n"))
	outside := t.TempDir()
	writeWorkspaceFile(t, outside, "secret.txt", []byte("outside secret\n"))
	for name, target := range map[string]string{
		"safe-link.txt": "safe.txt", "credential-link.txt": ".gemini/token.txt",
		"escape-link.txt": filepath.Join(outside, "secret.txt"), "dangling-link.txt": "missing.txt", "dir-link": ".gemini",
	} {
		if err := os.Symlink(target, filepath.Join(root, name)); err != nil {
			if runtime.GOOS == "windows" {
				continue
			}
			t.Fatal(err)
		}
	}
	res, err := GitDiff(context.Background(), root, "", false)
	if err != nil {
		t.Fatal(err)
	}
	if res.Truncated || !strings.Contains(res.Diff, "+safe\n") || strings.Contains(res.Diff, "credential") || strings.Contains(res.Diff, "secret") || strings.Contains(res.Diff, "link") || strings.Contains(strings.ToLower(res.Diff), ".gemini") {
		t.Fatalf("unsafe untracked output: %+v", res)
	}
	if _, err := os.Lstat(filepath.Join(root, "safe-link.txt")); err == nil {
		res, err := GitDiff(context.Background(), root, "safe-link.txt", false)
		if err != nil || res.Diff != "" {
			t.Fatalf("single link = %+v, %v", res, err)
		}
	}
}

func TestGitDiff_UntrackedCaps(t *testing.T) {
	t.Run("files", func(t *testing.T) {
		root := setupGitWorkspace(t)
		for i := 0; i <= MaxUntrackedDiffFiles; i++ {
			writeWorkspaceFile(t, root, fmt.Sprintf("file-%02d.txt", i), []byte("text\n"))
		}
		res, err := GitDiff(context.Background(), root, "", false)
		if err != nil || !res.Truncated || strings.Count(res.Diff, "diff --git ") != MaxUntrackedDiffFiles || strings.Contains(res.Diff, "file-50.txt") {
			t.Fatalf("file cap = %+v, %v", res, err)
		}
		if strings.Index(res.Diff, "file-00.txt") > strings.Index(res.Diff, "file-01.txt") {
			t.Fatal("untracked patches are not lexically sorted")
		}
	})
	t.Run("bytes", func(t *testing.T) {
		root := setupGitWorkspace(t)
		for i := 0; i < 20; i++ {
			writeWorkspaceFile(t, root, fmt.Sprintf("file-%02d.txt", i), []byte(strings.Repeat("x\n", int(MaxUntrackedFileBytes)/2)))
		}
		res, err := GitDiff(context.Background(), root, "", false)
		if err != nil || !res.Truncated || len(res.Diff) > MaxTotalUntrackedDiffBytes || strings.Count(res.Diff, "diff --git ") >= 20 {
			t.Fatalf("byte cap length=%d, truncated=%v, err=%v", len(res.Diff), res.Truncated, err)
		}
	})
}

func TestGitShow_NonGitDirectory(t *testing.T) {
	if _, err := exec.LookPath("git"); err != nil {
		t.Skip("git binary not installed")
	}
	if _, err := GitShow(context.Background(), t.TempDir(), strings.Repeat("a", 40)); !errors.Is(err, ErrNotGitRepo) {
		t.Fatalf("expected ErrNotGitRepo, got %v", err)
	}
}

func TestGitShow_MetadataValidationAndUnknownCommit(t *testing.T) {
	root := setupGitWorkspace(t)
	commits, err := GitLog(context.Background(), root, 1)
	if err != nil {
		t.Fatal(err)
	}
	res, err := GitShow(context.Background(), root, " "+commits[0].Hash+" ")
	if err != nil {
		t.Fatal(err)
	}
	if res.Hash != commits[0].Hash || res.ShortHash != commits[0].ShortHash || res.Author != "Test Author" || res.Email != "test@example.com" || res.Date == "" || res.Subject != "initial commit" || res.Message != res.Subject || res.Body != "First paragraph.\n\nSecond paragraph." || res.Truncated {
		t.Fatalf("commit metadata = %+v", res)
	}
	if !strings.Contains(res.Stat, "tracked.txt") || !strings.Contains(res.Stat, "1 file changed") || !strings.HasPrefix(res.Diff, "diff --git a/tracked.txt b/tracked.txt\n") || !strings.Contains(res.Diff, "+initial\n") || strings.Contains(res.Stat, "diff --git") {
		t.Fatalf("commit stat or diff = %+v", res)
	}
	for _, hash := range []string{"--stat", "-n1", "HEAD:../.gemini", "..", "", "abc", strings.Repeat("a", 65)} {
		if _, err := GitShow(context.Background(), "missing project", hash); !errors.Is(err, ErrInvalidRevision) {
			t.Errorf("invalid revision %q = %v", hash, err)
		}
	}
	if _, err := GitShow(context.Background(), root, strings.Repeat("f", 40)); !errors.Is(err, ErrCommitNotFound) {
		t.Fatalf("unknown commit = %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := GitShow(ctx, root, commits[0].Hash); !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled show = %v", err)
	}
}

func TestGitShow_TruncatesAtRuneBoundary(t *testing.T) {
	root := setupGitWorkspace(t)
	writeWorkspaceFile(t, root, "large.txt", []byte(strings.Repeat("世界\n", MaxGitShowDiffBytes/6)))
	runTestGit(t, root, "add", "large.txt")
	runTestGit(t, root, "commit", "-m", "large text")
	commits, err := GitLog(context.Background(), root, 1)
	if err != nil {
		t.Fatal(err)
	}
	res, err := GitShow(context.Background(), root, commits[0].Hash)
	if err != nil || !res.Truncated || len(res.Diff) > MaxGitShowDiffBytes || !utf8.ValidString(res.Diff) {
		t.Fatalf("show cap: len=%d, truncated=%v, err=%v", len(res.Diff), res.Truncated, err)
	}
}
