//go:build linux

package fsgit

import (
	"context"
	"path/filepath"
	"syscall"
	"testing"
	"time"
)

func TestGitStatusPrunesExcludedDirectoryBeforeGitignoreRead(t *testing.T) {
	root := setupGitWriteRepo(t, true)
	for _, dir := range []string{".gemini", "sub/.GEMINI."} {
		writeWorkspaceFile(t, root, dir+"/deep/synthetic.txt", []byte("W3_SECRET\n"))
		// Reading this ignore file would block. Successful status therefore
		// proves excluded directories are pruned before Git reads their files.
		if err := syscall.Mkfifo(filepath.Join(root, dir, ".gitignore"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	writeWorkspaceFile(t, root, "normal.txt", []byte("visible\n"))
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	status, err := GitStatus(ctx, root)
	if err != nil {
		t.Fatalf("status accessed excluded directory: %v", err)
	}
	assertNoGitCredentialFixture(t, status)
	assertGitWriteChangedPaths(t, status.Untracked, "normal.txt")
}
