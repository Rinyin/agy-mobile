package config

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestGeminiGuardsADSandUserProfile(t *testing.T) {
	tmpHome := t.TempDir()
	t.Setenv("USERPROFILE", tmpHome)

	expanded := ExpandPath(`%USERPROFILE%\workspace`)
	if !strings.HasPrefix(expanded, tmpHome) {
		t.Fatalf("ExpandPath did not expand %%USERPROFILE%%: got %q, want prefix %q", expanded, tmpHome)
	}

	blocked := []string{
		filepath.Join(tmpHome, ".gemini", "oauth.json"),
		`%USERPROFILE%\.gemini\oauth.json`,
		`%userprofile%/.gemini/settings.json`,
		`C:\Users\demo\.gemini:$DATA`,
		`C:\Users\demo\.gemini.:$I30:$INDEX_ALLOCATION\secret`,
		`C:\Users\demo\project\notes.txt:hidden`,
		`/tmp/safe/.gemini:$DATA`,
		`\\.\PhysicalDrive0`,
	}
	for _, p := range blocked {
		if !IsGeminiPath(p) {
			t.Errorf("expected IsGeminiPath(%q) = true", p)
		}
	}

	if IsGeminiPath("file:///C:/Users/demo/project") {
		t.Error("expected benign file URI outside .gemini not to be flagged")
	}
	if !IsGeminiPath("file:///C:/Users/demo/.gemini/creds.json") {
		t.Error("expected file URI inside .gemini to be flagged")
	}
	if _, err := normalizeWindowsPathForMatch(`\\.\GLOBALROOT\Device\Harddisk0`); !errors.Is(err, ErrForbiddenPath) {
		t.Fatalf("expected ErrForbiddenPath on device namespace, got %v", err)
	}
}

func TestLoadRejectsGeminiEvenWithSkipPermCheck(t *testing.T) {
	geminiDir := filepath.Join(t.TempDir(), ".gemini")
	if err := os.MkdirAll(geminiDir, 0700); err != nil {
		t.Fatal(err)
	}
	cfgPath := filepath.Join(geminiDir, "config.yaml")
	if err := os.WriteFile(cfgPath, []byte("server:\n  listen: 127.0.0.1:8787\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := Load(cfgPath, LoadOptions{SkipPermCheck: true}); !errors.Is(err, ErrForbiddenPath) {
		t.Fatalf("expected ErrForbiddenPath when loading config inside .gemini with SkipPermCheck=true, got %v", err)
	}

	_, hash, err := GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	base := t.TempDir()
	cfg := Config{
		Server: ServerConfig{
			Listen:      "127.0.0.1:8787",
			TokenSHA256: hash,
		},
		Agy: AgyConfig{
			BinaryPath: filepath.Join(base, ".gemini", "agy"),
			DefaultCwd: filepath.Join(base, "ws"),
		},
		Storage: StorageConfig{
			DataDir:   filepath.Join(base, "data"),
			UploadDir: filepath.Join(base, "uploads"),
		},
	}
	if err := cfg.Validate(false); !errors.Is(err, ErrForbiddenPath) {
		t.Fatalf("expected Validate to reject agy.binary_path under .gemini, got %v", err)
	}
}
