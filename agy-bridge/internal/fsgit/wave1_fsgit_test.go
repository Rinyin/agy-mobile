package fsgit

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestListFilesCacheRefreshInvalidateAndGeminiFilter(t *testing.T) {
	root := t.TempDir()
	ctx := context.Background()

	if err := os.WriteFile(filepath.Join(root, "alpha.go"), []byte("package a\n"), 0600); err != nil {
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
	if res1.Total != 1 || res1.Files[0].Path != "alpha.go" {
		t.Fatalf("unexpected initial ListFiles result: %+v", res1)
	}

	if err := os.WriteFile(filepath.Join(root, "beta.go"), []byte("package a\n"), 0600); err != nil {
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

	if err := os.WriteFile(filepath.Join(root, "gamma.go"), []byte("package a\n"), 0600); err != nil {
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
