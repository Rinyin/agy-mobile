package config

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestGenerateAndVerifyToken(t *testing.T) {
	raw, hash, err := GenerateToken()
	if err != nil {
		t.Fatalf("GenerateToken error: %v", err)
	}
	if len(hash) != 64 {
		t.Fatalf("expected 64-char sha256 hex, got len=%d", len(hash))
	}
	if !VerifyToken(raw, hash) {
		t.Fatalf("VerifyToken should accept generated token")
	}
	if VerifyToken(raw+"x", hash) {
		t.Fatalf("VerifyToken should reject modified token")
	}
	if VerifyToken("", hash) {
		t.Fatalf("VerifyToken should reject empty token")
	}
	if VerifyToken(raw, "not-a-sha256") {
		t.Fatalf("VerifyToken should reject malformed hash")
	}
}

func TestValidateListenAddress(t *testing.T) {
	blocked := []string{"0.0.0.0:8787", ":8787", "[::]:8787", "[0:0:0:0:0:0:0:0]:8787"}
	for _, addr := range blocked {
		if err := ValidateListenAddress(addr, false); !errors.Is(err, ErrAllInterfacesForbidden) {
			t.Errorf("expected ErrAllInterfacesForbidden for %q when allowAll=false, got %v", addr, err)
		}
		if err := ValidateListenAddress(addr, true); err != nil {
			t.Errorf("expected nil error for %q when allowAll=true, got %v", addr, err)
		}
	}

	allowed := []string{"100.64.0.10:8787", "127.0.0.1:8787", "[::1]:8787", "192.168.1.10:9000"}
	for _, addr := range allowed {
		if err := ValidateListenAddress(addr, false); err != nil {
			t.Errorf("expected %q to be allowed, got %v", addr, err)
		}
	}

	if err := ValidateListenAddress("", false); !errors.Is(err, ErrInvalidConfig) {
		t.Errorf("expected ErrInvalidConfig for empty listen address, got %v", err)
	}
}

func TestLoadEnforces0600AndParsesConfig(t *testing.T) {
	dir := t.TempDir()
	projDir := filepath.Join(dir, "proj-a")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}

	rawTok, hash, err := GenerateToken()
	if err != nil {
		t.Fatal(err)
	}

	cfg := &Config{
		Server: ServerConfig{
			Name:        "test-box",
			Listen:      "100.64.0.1:8787",
			TokenSHA256: hash,
		},
		Agy: AgyConfig{
			BinaryPath: "/usr/local/bin/agy",
		},
		Storage: StorageConfig{
			DataDir:   filepath.Join(dir, "data"),
			UploadDir: filepath.Join(dir, "uploads"),
		},
		Projects: []ProjectConfig{
			{ID: "alpha", Name: "Alpha", Path: projDir},
		},
	}

	cfgPath := filepath.Join(dir, "config.yaml")
	if err := Save(cfgPath, cfg); err != nil {
		t.Fatalf("Save error: %v", err)
	}

	loaded, err := Load(cfgPath, LoadOptions{})
	if err != nil {
		t.Fatalf("Load valid 0600 config error: %v", err)
	}
	if !VerifyToken(rawTok, loaded.Server.TokenSHA256) {
		t.Fatalf("loaded token hash did not match")
	}
	if loaded.Storage.MaxUploadMB != DefaultMaxUploadMB {
		t.Fatalf("expected default MaxUploadMB=%d, got %d", DefaultMaxUploadMB, loaded.Storage.MaxUploadMB)
	}
	if loaded.Storage.AttachmentTTLHours != DefaultAttachmentTTLHours {
		t.Fatalf("expected default TTL=%d, got %d", DefaultAttachmentTTLHours, loaded.Storage.AttachmentTTLHours)
	}

	p, ok := loaded.ProjectByID("alpha")
	if !ok || p.Path != projDir {
		t.Fatalf("ProjectByID failed: %v, %v", p, ok)
	}
	p2, ok := loaded.ProjectByPath(projDir)
	if !ok || p2.ID != "alpha" {
		t.Fatalf("ProjectByPath failed: %v, %v", p2, ok)
	}

	// Relax permissions -> Load must refuse.
	if err := os.Chmod(cfgPath, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := Load(cfgPath, LoadOptions{}); !errors.Is(err, ErrInsecurePermissions) {
		t.Fatalf("expected ErrInsecurePermissions for 0644 file, got %v", err)
	}
}

func TestRejectsGeminiDirectoryInConfig(t *testing.T) {
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		t.Skip("no home dir")
	}
	_, hash, _ := GenerateToken()
	cfg := &Config{
		Server: ServerConfig{
			Name:        "box",
			Listen:      "127.0.0.1:8787",
			TokenSHA256: hash,
		},
		Projects: []ProjectConfig{
			{ID: "bad", Name: "Bad", Path: filepath.Join(home, ".gemini", "antigravity")},
		},
	}
	_ = cfg.ApplyDefaults()
	if err := cfg.Validate(false); !errors.Is(err, ErrForbiddenPath) {
		t.Fatalf("expected ErrForbiddenPath, got %v", err)
	}
}
