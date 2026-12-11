package fsgit

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestListFilesCacheRefreshInvalidateAndGeminiFilter(t *testing.T) {
	root := t.TempDir()
	sub := filepath.Join(root, "sub")
	ctx := context.Background()

	if err := os.MkdirAll(sub, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(sub, "alpha.go"), []byte("package a\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Join(root, ".gemini"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, ".gemini", "secret.json"), []byte("{}"), 0600); err != nil {
		t.Fatal(err)
	}

	res1, err := ListFilesWithOptions(ctx, root, "", "", 100, true)
	if err != nil {
		t.Fatal(err)
	}
	if res1.Total != 1 || res1.Files[0].Path != "sub/alpha.go" {
		t.Fatalf("unexpected initial ListFiles result: %+v", res1)
	}

	canceledCtx, cancel := context.WithCancel(ctx)
	cancel()
	if _, err := ListFiles(canceledCtx, root, "", "", 100); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled on warm cache, got %v", err)
	}

	// Mutating inside an existing subdirectory keeps root directory stat unchanged so TTL caching applies.
	if err := os.WriteFile(filepath.Join(sub, "beta.go"), []byte("package a\n"), 0600); err != nil {
		t.Fatal(err)
	}
	resCached, err := ListFiles(ctx, root, "", "", 100)
	if err != nil {
		t.Fatal(err)
	}
	if resCached.Total != 1 {
		t.Fatalf("expected cached count 1 within TTL, got %+v", resCached)
	}

	resRefreshed, err := ListFilesWithOptions(ctx, root, "", "", 100, true)
	if err != nil {
		t.Fatal(err)
	}
	if resRefreshed.Total != 2 {
		t.Fatalf("expected refreshed count 2, got %+v", resRefreshed)
	}

	if err := os.WriteFile(filepath.Join(sub, "gamma.go"), []byte("package a\n"), 0600); err != nil {
		t.Fatal(err)
	}
	InvalidateFileIndexCache(root)
	resAfterInvalidate, err := ListFiles(ctx, root, "", "", 100)
	if err != nil {
		t.Fatal(err)
	}
	if resAfterInvalidate.Total != 3 {
		t.Fatalf("expected count 3 after InvalidateFileIndexCache, got %+v", resAfterInvalidate)
	}

	if err := os.WriteFile(filepath.Join(root, "top.go"), []byte("package main\n"), 0600); err != nil {
		t.Fatal(err)
	}
	future := time.Now().Add(2 * time.Second)
	if err := os.Chtimes(root, future, future); err != nil {
		t.Fatal(err)
	}
	resAfterRootChange, err := ListFiles(ctx, root, "", "", 100)
	if err != nil {
		t.Fatal(err)
	}
	if resAfterRootChange.Total != 4 {
		t.Fatalf("expected count 4 after root directory mtime update, got %+v", resAfterRootChange)
	}

	if _, err := SafeResolvePath(filepath.Join(root, ".gemini"), "."); !errors.Is(err, ErrPathOutOfBounds) {
		t.Fatalf("expected ErrPathOutOfBounds for .gemini project root, got %v", err)
	}
	if _, err := SafeResolvePath(root, "alpha.go:stream"); !errors.Is(err, ErrPathOutOfBounds) {
		t.Fatalf("expected ErrPathOutOfBounds for ADS colon segment, got %v", err)
	}
}

func TestGitStatusFiltersGeminiPaths(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	if err := os.MkdirAll(filepath.Join(root, ".gemini"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, ".gemini", "oauth.json"), []byte("secret"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(root, "visible.txt"), []byte("ok\n"), 0600); err != nil {
		t.Fatal(err)
	}
	st, err := GitStatus(context.Background(), root)
	if err != nil {
		t.Fatal(err)
	}
	if st.DirtyCount != 1 || len(st.Untracked) != 1 || st.Untracked[0].Path != "visible.txt" {
		t.Fatalf("expected .gemini filtered from GitStatus, got %+v", st)
	}
}
