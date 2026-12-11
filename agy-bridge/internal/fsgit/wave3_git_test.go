package fsgit

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
)

func assertNoGitCredentialFixture(t *testing.T, value any) {
	t.Helper()
	encoded, err := json.Marshal(value)
	if err != nil {
		t.Fatal(err)
	}
	text := strings.ToLower(string(encoded))
	if strings.Contains(text, ".gemini") || strings.Contains(text, "w3_secret") {
		t.Fatalf("forbidden fixture path/content leaked: %s", encoded)
	}
}

func TestGitCredentialExclusions(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	protected := []string{
		".gemini/secret.txt", "sub/.gemini/nested.txt", ".GEMINI/up.txt",
		"sub/.GeMiNi./trailing-dot.txt",
	}
	for _, path := range append(append([]string{}, protected...), "normal.txt", "sub/visible.txt") {
		writeWorkspaceFile(t, root, path, []byte("initial fixture\n"))
	}
	// Fixture commits intentionally contain synthetic forbidden-name paths;
	// they never point at the user's credential directory.
	runTestGit(t, root, "add", "--", ".")
	// Construct trailing-space names in the index, since Windows filesystems
	// need not permit physical creation of every NTFS-normalized alias.
	blob := strings.TrimSpace(checkpointTestGitInput(t, root, "W3_SECRET synthetic object\n", "hash-object", "-w", "--stdin"))
	runTestGit(t, root, "-c", "core.protectNTFS=false", "update-index", "--add", "--cacheinfo", "100644", blob, "sub/.GeMiNi. /virtual.txt")
	runTestGit(t, root, "commit", "-m", "synthetic fixture baseline")
	for _, path := range protected {
		writeWorkspaceFile(t, root, path, []byte("W3_SECRET tracked content\n"))
	}
	for _, path := range []string{".gemini/untracked.txt", "sub/.gemini/untracked.txt", ".GEMINI/new.txt"} {
		writeWorkspaceFile(t, root, path, []byte("W3_SECRET untracked content\n"))
	}
	writeWorkspaceFile(t, root, "normal.txt", []byte("normal visible change\n"))
	writeWorkspaceFile(t, root, "sub/visible.txt", []byte("nested visible change\n"))
	writeWorkspaceFile(t, root, "untracked.txt", []byte("normal untracked content\n"))

	status, err := GitStatus(context.Background(), root)
	if err != nil {
		t.Fatal(err)
	}
	assertNoGitCredentialFixture(t, status)
	assertGitWriteChangedPaths(t, status.Unstaged, "normal.txt", "sub/visible.txt")
	assertGitWriteChangedPaths(t, status.Untracked, "untracked.txt")

	for _, path := range []string{"", "normal.txt", "sub"} {
		diff, err := GitDiff(context.Background(), root, path, false)
		if err != nil {
			t.Fatalf("GitDiff(%q): %v", path, err)
		}
		assertNoGitCredentialFixture(t, diff)
		if !strings.Contains(diff.Diff, "visible change") {
			t.Fatalf("GitDiff(%q) lost normal sibling: %+v", path, diff)
		}
	}
	if diff, err := GitDiff(context.Background(), root, ".gemini/secret.txt", false); err == nil || diff != nil {
		t.Fatalf("single forbidden path accepted: %+v, %v", diff, err)
	}

	runTestGit(t, root, "add", "--", ".")
	staged, err := GitDiff(context.Background(), root, "", true)
	if err != nil {
		t.Fatal(err)
	}
	assertNoGitCredentialFixture(t, staged)
	if !strings.Contains(staged.Diff, "normal visible change") {
		t.Fatalf("staged sibling missing: %+v", staged)
	}
	status, err = GitStatus(context.Background(), root)
	if err != nil {
		t.Fatal(err)
	}
	assertNoGitCredentialFixture(t, status)
	assertGitWriteChangedPaths(t, status.Staged, "normal.txt", "sub/visible.txt", "untracked.txt")
	runTestGit(t, root, "commit", "-m", "synthetic fixture update")
	hash := strings.TrimSpace(gitWriteTestOutput(t, root, "rev-parse", "HEAD"))
	show, err := GitShow(context.Background(), root, hash)
	if err != nil {
		t.Fatal(err)
	}
	assertNoGitCredentialFixture(t, show)
	if !strings.Contains(show.Diff, "normal visible change") || !strings.Contains(show.Stat, "normal.txt") {
		t.Fatalf("GitShow lost normal sibling: %+v", show)
	}
}

func TestSafeGitDiffFilter(t *testing.T) {
	const normal = "diff --git a/normal.txt b/normal.txt\n--- a/normal.txt\n+++ b/normal.txt\n@@ -1 +1 @@\n-old\n+visible\n"
	for _, hidden := range []string{
		"diff --git a/.gemini/secret b/.gemini/secret\n@@ -1 +1 @@\n+W3_SECRET\n",
		"diff --git a/sub/.GEMINI./secret b/sub/.GEMINI./secret\nBinary files a/sub/.GEMINI./secret and b/sub/.GEMINI./secret differ\n",
		"diff --git a/.gemini/secret b/normal.txt\nsimilarity index 100%\nrename from .gemini/secret\nrename to normal.txt\n",
		"diff --git a/normal.txt b/.gemini/secret\nsimilarity index 100%\nrename from normal.txt\nrename to .gemini/secret\n",
		"diff --git a/normal.txt b/normal.txt\nrename from sub/.gemini. /secret\nrename to normal.txt\n",
		"diff --git \"a/\\056gemini/secret\" \"b/\\056gemini/secret\"\nGIT binary patch\nW3_SECRET\n",
		"diff --cc .gemini/secret\nW3_SECRET\n",
	} {
		if got := filterSafeGitDiff(hidden + normal); got != normal {
			t.Fatalf("unsafe section survived or sibling lost: %q", got)
		}
	}
	quoted := "diff --git \"a/normal\\tname\" \"b/normal\\tname\"\n--- \"a/normal\\tname\"\n+++ \"b/normal\\tname\"\n@@ -1 +1 @@\n+visible\n"
	if got := filterSafeGitDiff(quoted); got != quoted {
		t.Fatalf("safe quoted path lost: %q", got)
	}
}

func TestSafeGitStatFiltersCondensedRenames(t *testing.T) {
	const normal = " normal.txt | 2 +-\n 1 file changed, 1 insertion(+), 1 deletion(-)"
	for _, hidden := range []string{
		" sub/{.gemini => safe}/secret.txt | 2 +-\n",
		" sub/{safe => .GEMINI. }/secret.txt | 2 +-\n",
		" .../.GeMiNi./secret.txt | Bin 0 -> 10 bytes\n",
		" \"sub/{\\056gemini => safe}/secret.txt\" | 2 +-\n",
	} {
		if got := filterSafeGitStat(hidden + normal); got != normal {
			t.Fatalf("condensed forbidden stat survived or sibling lost: %q", got)
		}
	}
}
