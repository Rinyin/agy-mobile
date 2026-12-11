package config

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

func TestIsGeminiPathDoesNotProbeHomeGemini(t *testing.T) {
	safeDir := t.TempDir()

	var (
		mu     sync.Mutex
		probed []string
	)
	origEval := evalSymlinksFn
	evalSymlinksFn = func(p string) (string, error) {
		mu.Lock()
		probed = append(probed, p)
		mu.Unlock()
		return origEval(p)
	}
	t.Cleanup(func() {
		evalSymlinksFn = origEval
	})

	if IsGeminiPath(safeDir) {
		t.Fatalf("expected safe temp dir %q not to be flagged as gemini path", safeDir)
	}
	if _, err := ResolveSafeWorkspacePath(safeDir); err != nil {
		t.Fatalf("expected safe temp dir %q to resolve cleanly, got %v", safeDir, err)
	}

	// Explicit lexical .gemini variants must also reject before calling EvalSymlinks.
	for _, bad := range []string{
		filepath.Join(safeDir, ".gemini"),
		filepath.Join(safeDir, ".gemini."),
		filepath.Join(safeDir, ".GEMINI", "creds.json"),
	} {
		if !IsGeminiPath(bad) {
			t.Fatalf("expected %q to be rejected as gemini path", bad)
		}
	}

	mu.Lock()
	snapshot := append([]string(nil), probed...)
	mu.Unlock()
	for _, p := range snapshot {
		if HasGeminiSegment(p) || strings.Contains(strings.ToLower(p), ".gemini") {
			t.Fatalf("N01 violation: path validation probed forbidden .gemini path %q", p)
		}
	}

	// Symlink pointing to a directory named ".gemini" must still be rejected.
	targetRoot := t.TempDir()
	fakeGemini := filepath.Join(targetRoot, ".gemini")
	if err := os.MkdirAll(fakeGemini, 0700); err != nil {
		t.Fatal(err)
	}
	linkPath := filepath.Join(safeDir, "safe-looking-link")
	if err := os.Symlink(fakeGemini, linkPath); err == nil {
		if !IsGeminiPath(linkPath) {
			t.Fatalf("expected symlink %q -> %q to be rejected", linkPath, fakeGemini)
		}
	}
}

func TestValidateListenAddressPrivateAndPublicIPs(t *testing.T) {
	allowed := []string{
		"127.0.0.1:8080",
		"[::1]:8080",
		"10.0.0.5:8080",
		"172.16.1.2:8080",
		"192.168.1.10:8080",
		"100.100.10.1:8080",
		"[fd7a:115c:a1e0::1]:8080",
		"169.254.1.2:8080",
		"[fe80::1%eth0]:8080",
		"[::ffff:127.0.0.1]:8080",
		"[::ffff:100.64.0.1]:8080",
		"localhost:8080",
	}
	for _, addr := range allowed {
		if err := ValidateListenAddress(addr, false); err != nil {
			t.Errorf("expected private/local listen address %q to be allowed, got %v", addr, err)
		}
	}

	blockedPublic := []string{
		"8.8.8.8:8080",
		"1.1.1.1:8080",
		"[2001:4860:4860::8888]:8080",
		"[::ffff:8.8.8.8]:8080",
		"224.0.0.1:8080",
	}
	for _, addr := range blockedPublic {
		if err := ValidateListenAddress(addr, false); !errors.Is(err, ErrAllInterfacesForbidden) {
			t.Errorf("expected ErrAllInterfacesForbidden for public bind %q with allowAll=false, got %v", addr, err)
		}
		if err := ValidateListenAddress(addr, true); err != nil {
			t.Errorf("expected public bind %q to be allowed with allowAll=true, got %v", addr, err)
		}
	}
}
