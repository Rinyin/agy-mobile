package fsgit

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestWorktreeSlug(t *testing.T) {
	for _, tc := range []struct {
		name string
		want string
	}{
		{"Feature One!", "feature-one"}, {"__Fix...Bug__", "fix...bug"},
		{"a / b", "a-b"}, {"", ""}, {"...", ""}, {"___", ""},
		{".git", ""}, {".gemini", ""}, {".GEMINI.", ""}, {".gemini ", ""},
		{"a/.GeMiNi. /b", ""}, {strings.Repeat("a", 64), ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			got, err := worktreeSlug(tc.name)
			if tc.want == "" {
				if !errors.Is(err, ErrInvalidWorktree) {
					t.Fatalf("slug %q = %q, %v", tc.name, got, err)
				}
			} else if err != nil || got != tc.want {
				t.Fatalf("slug = %q, %v; want %q", got, err, tc.want)
			}
		})
	}
}

func createTestWorktree(t *testing.T, root, name string) *WorktreeInfo {
	 t.Helper()
	wt, err := CreateWorktree(context.Background(), root, CreateWorktreeOptions{Name: name, CreateBranch: true})
	if err != nil {
		t.Fatal(err)
	}
	return wt
}

func TestWorktreeLifecycleAndExclude(t *testing.T) {
	root := setupGitWorkspace(t)
	ctx := context.Background()
	first := createTestWorktree(t, root, "Feature One")
	second := createTestWorktree(t, root, "Feature Two")
	if first.Slug != "feature-one" || first.Branch != "tern/feature-one" || !first.Managed || first.IsMain || first.Head == "" || first.Dirty {
		t.Fatalf("unexpected worktree: %+v", first)
	}
	exclude, err := os.ReadFile(filepath.Join(root, ".git", "info", "exclude"))
	if err != nil || strings.Count(string(exclude), ".worktrees/\n") != 1 {
		t.Fatalf("exclude not idempotent: %q, %v", exclude, err)
	}
	if _, err := os.Stat(filepath.Join(root, ".gitignore")); !os.IsNotExist(err) {
		t.Fatalf("tracked ignore file was created: %v", err)
	}
	if _, err := CreateWorktree(ctx, root, CreateWorktreeOptions{Name: "Feature One", CreateBranch: true}); !errors.Is(err, ErrWorktreeExists) {
		t.Fatalf("duplicate: %v", err)
	}
	if _, err := CreateWorktree(ctx, root, CreateWorktreeOptions{Name: "another", Branch: first.Branch, CreateBranch: true}); !errors.Is(err, ErrGitConflict) {
		t.Fatalf("duplicate branch: %v", err)
	}
	writeWorkspaceFile(t, second.Path, "extra.txt", []byte("untracked\n"))
	list, err := ListWorktrees(ctx, root)
	if err != nil || len(list) != 3 {
		t.Fatalf("list: %+v, %v", list, err)
	}
	for _, wt := range list {
		if fsPathsEqual(wt.Path, root) && (!wt.IsMain || wt.Managed || wt.Slug != "" || wt.Dirty) {
			t.Fatalf("main: %+v", wt)
		}
		if wt.Path == second.Path && (!wt.Dirty || wt.DirtyCount != 1) {
			t.Fatalf("dirty count: %+v", wt)
		}
	}
	files, err := ListFiles(ctx, root, "", "", 100)
	if err != nil {
		t.Fatal(err)
	}
	for _, file := range files.Files {
		if strings.Contains(strings.ToLower(file.Path), ".worktrees/") {
			t.Fatalf("worktree leaked into file index: %+v", file)
		}
	}
	if err := DeleteWorktree(ctx, root, DeleteWorktreeOptions{Path: first.Path, DeleteBranch: true}); err != nil {
		t.Fatal(err)
	}
	if _, err := ResolveVerifiedWorktree(ctx, root, first.Path); !errors.Is(err, ErrWorktreeNotFound) {
		t.Fatalf("removed worktree: %v", err)
	}
	branches, err := ListGitBranches(ctx, root)
	if err != nil {
		t.Fatal(err)
	}
	for _, branch := range branches.Branches {
		if branch.Name == first.Branch {
			t.Fatal("managed branch survived delete_branch")
		}
	}
	if err := DeleteWorktree(ctx, root, DeleteWorktreeOptions{Path: second.Path, Force: true}); err != nil {
		t.Fatal(err)
	}
}

func TestResolveVerifiedWorktreeIdentity(t *testing.T) {
	for _, tc := range []struct {
		name string
		kind string
		want error
	}{
		{"valid", "valid", nil}, {"main", "main", ErrInvalidWorktree},
		{"missing", "missing", ErrWorktreeNotFound}, {"unregistered", "unregistered", ErrWorktreeNotFound},
		{"symlink", "symlink", ErrInvalidWorktree}, {"marker directory", "directory", ErrInvalidWorktree},
		{"marker symlink", "marker-link", ErrInvalidWorktree}, {"outside admin", "outside", ErrInvalidWorktree},
		{"other admin", "other", ErrInvalidWorktree}, {"credentials", "credentials", ErrInvalidWorktree},
	} {
		t.Run(tc.name, func(t *testing.T) {
			root := setupGitWorkspace(t)
			wt := createTestWorktree(t, root, "identity")
			candidate := wt.Path
			marker := filepath.Join(candidate, ".git")
			switch tc.kind {
			case "main":
				candidate = root
			case "missing":
				candidate = filepath.Join(root, ".worktrees", "missing")
			case "unregistered":
				candidate = filepath.Join(root, ".worktrees", "unregistered")
				if err := os.Mkdir(candidate, 0755); err != nil { t.Fatal(err) }
			case "symlink":
				candidate = filepath.Join(root, ".worktrees", "alias")
				if err := os.Symlink(wt.Path, candidate); err != nil { t.Skipf("symlink unavailable: %v", err) }
			case "directory", "marker-link":
				if err := os.Remove(marker); err != nil { t.Fatal(err) }
				if tc.kind == "directory" {
					if err := os.Mkdir(marker, 0755); err != nil { t.Fatal(err) }
				} else if err := os.Symlink(filepath.Join(root, ".git"), marker); err != nil { t.Skipf("symlink unavailable: %v", err) }
			case "outside":
				if err := os.Remove(marker); err != nil { t.Fatal(err) }
				if err := os.WriteFile(marker, []byte("gitdir: "+t.TempDir()+"\n"), 0644); err != nil { t.Fatal(err) }
			case "other":
				other := createTestWorktree(t, root, "other")
				content, err := os.ReadFile(filepath.Join(other.Path, ".git"))
				if err != nil { t.Fatal(err) }
				if err := os.Remove(marker); err != nil { t.Fatal(err) }
				if err := os.WriteFile(marker, content, 0644); err != nil { t.Fatal(err) }
			case "credentials":
				candidate = filepath.Join(root, ".worktrees", ".GeMiNi.")
			}
			got, err := ResolveVerifiedWorktree(context.Background(), root, candidate)
			if tc.want == nil {
				if err != nil || !fsPathsEqual(got, candidate) { t.Fatalf("verify = %q, %v", got, err) }
			} else if !errors.Is(err, tc.want) {
				t.Fatalf("verify error = %v; want %v", err, tc.want)
			}
		})
	}
}

func TestDeleteWorktreeGuards(t *testing.T) {
	for _, tc := range []struct {
		name string
		flag string
		want error
	}{
		{"locked", "locked", ErrWorktreeLocked}, {"dirty", "dirty", ErrWorktreeDirty},
		{"skip-worktree", "--skip-worktree", ErrWorktreeDirty},
		{"assume-unchanged", "--assume-unchanged", ErrWorktreeDirty},
		{"nested worktree", "nested", ErrInvalidWorktree},
	} {
		t.Run(tc.name, func(t *testing.T) {
			root := setupGitWorkspace(t)
			wt := createTestWorktree(t, root, "guard")
			switch tc.flag {
			case "locked":
				runTestGit(t, root, "worktree", "lock", wt.Path)
			case "nested":
				runTestGit(t, root, "worktree", "add", "-b", "nested", "--", filepath.Join(wt.Path, "nested"), "HEAD")
			default:
				if tc.flag != "dirty" { runTestGit(t, wt.Path, "update-index", tc.flag, "--", "tracked.txt") }
				writeWorkspaceFile(t, wt.Path, "tracked.txt", []byte("changed\n"))
			}
			if err := DeleteWorktree(context.Background(), root, DeleteWorktreeOptions{Path: wt.Path}); !errors.Is(err, tc.want) {
				t.Fatalf("delete = %v; want %v", err, tc.want)
			}
			if _, err := os.Stat(filepath.Join(wt.Path, "tracked.txt")); err != nil { t.Fatalf("refused deletion damaged files: %v", err) }
			if tc.flag == "locked" || tc.flag == "nested" {
				if err := DeleteWorktree(context.Background(), root, DeleteWorktreeOptions{Path: wt.Path, Force: true}); !errors.Is(err, tc.want) { t.Fatalf("force bypassed guard: %v", err) }
			} else if err := DeleteWorktree(context.Background(), root, DeleteWorktreeOptions{Path: wt.Path, Force: true, DeleteBranch: true}); err != nil { t.Fatal(err) }
		})
	}
}

func TestDeleteWorktreeDoesNotFollowLinks(t *testing.T) {
	root := setupGitWorkspace(t)
	wt := createTestWorktree(t, root, "links")
	outside := t.TempDir()
	writeWorkspaceFile(t, outside, "keep.txt", []byte("keep\n"))
	if err := os.Symlink(outside, filepath.Join(wt.Path, "outside")); err != nil { t.Skipf("symlink unavailable: %v", err) }
	if err := DeleteWorktree(context.Background(), root, DeleteWorktreeOptions{Path: wt.Path, Force: true}); err != nil { t.Fatal(err) }
	if data, err := os.ReadFile(filepath.Join(outside, "keep.txt")); err != nil || string(data) != "keep\n" { t.Fatalf("followed deletion link: %q, %v", data, err) }
}

func TestListFilesSkipsWorktreesCaseInsensitively(t *testing.T) {
	root := t.TempDir()
	writeWorkspaceFile(t, root, ".WoRkTrEeS/hidden.txt", []byte("hidden"))
	writeWorkspaceFile(t, root, "visible.txt", []byte("visible"))
	list, err := ListFiles(context.Background(), root, "", "", 10)
	if err != nil || len(list.Files) != 1 || list.Files[0].Path != "visible.txt" { t.Fatalf("index = %+v, %v", list, err) }
}
