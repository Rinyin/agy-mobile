package config

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"testing"
)

func TestWorkspaceWindowsNamespaces(t *testing.T) {
	for _, tc := range []struct{ raw, want string }{
		{`\\?\C:\work\p`, `C:\work\p`},
		{`\\.\C:\work\p`, `C:\work\p`},
		{`//?/C:/work/p`, `C:\work\p`},
		{`//./C:/work/p`, `C:\work\p`},
		{`\\?\UNC\server\share\p`, `\\server\share\p`},
		{`\\.\UNC\server\share\p`, `\\server\share\p`},
		{`//?/UNC/server/share/p`, `\\server\share\p`},
		{`//./UNC/server/share/p`, `\\server\share\p`},
	} {
		got, err := normalizeWindowsNamespace(tc.raw)
		if err != nil || got != tc.want {
			t.Fatalf("normalize %q = %q, %v; want %q", tc.raw, got, err, tc.want)
		}
	}
	for _, raw := range []string{`\\.\PhysicalDrive0`, `\\?\Volume{test}\p`, `\\?\GLOBALROOT\Device\p`, `//./PhysicalDrive0`, `//?/GLOBALROOT/Device/p`, `\\?\UNC\server`} {
		if _, err := normalizeWindowsNamespace(raw); !errors.Is(err, ErrForbiddenPath) {
			t.Fatalf("device namespace accepted: %q (%v)", raw, err)
		}
		if _, err := ResolveSafeWorkspacePath(raw); !errors.Is(err, ErrForbiddenPath) {
			t.Fatalf("resolver accepted device namespace: %q (%v)", raw, err)
		}
	}
	for _, raw := range []string{`\\?\C:\users\test\.gemini\p`, `\\.\C:\users\test\.GEMINI. \p`, `//?/C:/users/test/.gemini./p`} {
		if !IsGeminiPath(raw) {
			t.Fatalf("forbidden lexical alias accepted: %q", raw)
		}
	}
}

func workspaceSymlink(t *testing.T, target, link string) {
	t.Helper()
	if err := os.Symlink(target, link); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}
}

func TestWorkspaceDanglingChainAndHopLimit(t *testing.T) {
	root := t.TempDir()
	// The forbidden target is never created or probed; it is a lexical fixture.
	second := filepath.Join(root, "second")
	first := filepath.Join(root, "first")
	workspaceSymlink(t, filepath.Join(root, ".gemini", "nonexistent"), second)
	workspaceSymlink(t, "second", first)
	for _, resolve := range []func(string) (string, error){ResolveSafeWorkspacePath, resolvePathFollowJunctions} {
		if _, err := resolve(filepath.Join(first, "tail")); !errors.Is(err, ErrForbiddenPath) {
			t.Fatalf("dangling forbidden chain accepted: %v", err)
		}
	}
	for i := maxWorkspaceLinkHops; i >= 0; i-- {
		target := filepath.Join(root, "missing")
		if i < maxWorkspaceLinkHops {
			target = fmt.Sprintf("hop-%d", i+1)
		}
		workspaceSymlink(t, target, filepath.Join(root, fmt.Sprintf("hop-%d", i)))
	}
	if _, err := ResolveSafeWorkspacePath(filepath.Join(root, "hop-0")); !errors.Is(err, ErrForbiddenPath) {
		t.Fatalf("hop exhaustion did not fail closed: %v", err)
	}
	safe := filepath.Join(root, "safe-dangling")
	workspaceSymlink(t, filepath.Join(root, "missing", "safe"), safe)
	want := filepath.Join(root, "missing", "safe", "tail")
	got, err := ResolveSafeWorkspacePath(filepath.Join(safe, "tail"))
	if err != nil || !PathsEqual(got, want) {
		t.Fatalf("safe dangling tail lost: %q %v", got, err)
	}
}

func TestEnsureWorkspaceCanonicalAndEEXISTRace(t *testing.T) {
	root := t.TempDir()
	target := filepath.Join(root, "target")
	if err := os.Mkdir(target, 0755); err != nil {
		t.Fatal(err)
	}
	alias := filepath.Join(root, "alias")
	workspaceSymlink(t, target, alias)
	canonical, err := ResolveSafeWorkspacePath(target)
	if err != nil {
		t.Fatal(err)
	}
	got, err := EnsureSafeWorkspaceDir(filepath.Join(alias, "new", "leaf"))
	if err != nil || !PathsEqual(got, filepath.Join(canonical, "new", "leaf")) {
		t.Fatalf("canonical workspace = %q, %v", got, err)
	}
	raced := filepath.Join(canonical, "raced")
	_, err = ensureSafeWorkspaceDir(raced, func(path string, mode os.FileMode) error {
		if PathsEqual(path, raced) {
			if err := os.Symlink(target, path); err != nil {
				return err
			}
		}
		return os.Mkdir(path, mode)
	})
	if !errors.Is(err, ErrForbiddenPath) {
		t.Fatalf("EEXIST symlink accepted: %v", err)
	}
}

func TestIsGeminiPathBlocksSymlinkedGeminiTarget(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)

	// Per RL2 / N01, validating unrelated safe paths must NEVER probe ~/.gemini on disk.
	// However, any path under ~/.gemini (including when ~/.gemini itself is symlinked)
	// AND any candidate symlink pointing into a .gemini directory MUST be rejected.
	realTarget := filepath.Join(t.TempDir(), "redirected-store")
	if err := os.MkdirAll(realTarget, 0755); err != nil {
		t.Fatal(err)
	}
	homeGemini := filepath.Join(home, ".gemini")
	workspaceSymlink(t, realTarget, homeGemini)
	if !IsGeminiPath(homeGemini) {
		t.Fatalf("expected symlinked ~/.gemini %q to be rejected by IsGeminiPath", homeGemini)
	}
	if !IsGeminiPath(filepath.Join(homeGemini, "sub")) {
		t.Fatalf("expected nested path under symlinked ~/.gemini to be rejected by IsGeminiPath")
	}
	if _, err := ResolveSafeWorkspacePath(filepath.Join(homeGemini, "sub")); !errors.Is(err, ErrForbiddenPath) {
		t.Fatalf("expected ResolveSafeWorkspacePath to reject ~/.gemini/sub, got %v", err)
	}

	// Candidate symlink pointing into ~/.gemini must be rejected via permitted-ancestor resolution.
	safeAlias := filepath.Join(t.TempDir(), "safe-alias")
	workspaceSymlink(t, homeGemini, safeAlias)
	if !IsGeminiPath(safeAlias) {
		t.Fatalf("expected candidate symlink %q -> ~/.gemini to be rejected by IsGeminiPath", safeAlias)
	}
	if _, err := ResolveSafeWorkspacePath(filepath.Join(safeAlias, "sub")); !errors.Is(err, ErrForbiddenPath) {
		t.Fatalf("expected ResolveSafeWorkspacePath to reject alias into ~/.gemini, got %v", err)
	}
}
