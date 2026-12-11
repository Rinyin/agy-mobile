package config

import (
	"errors"
	"os"
	"path/filepath"
	"runtime"
	"strings"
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

func TestValidateListenAddressLocalHostnames(t *testing.T) {
	for _, host := range []string{"localhost", "localhost.", "app.localhost", "box.ts.net", "host.local", "host.local.", "host.internal", "workstation", "WORKSTATION."} {
		if err := ValidateListenAddress(host+":8787", false); err != nil {
			t.Errorf("local hostname %q rejected: %v", host, err)
		}
	}
	for _, host := range []string{"api.example.com", "example.com.", "evil.public.net", "ts.net", "example.com.local.evil", "localhost..", "bad name", "-host", "host-", "*"} {
		if err := ValidateListenAddress(host+":8787", false); !errors.Is(err, ErrAllInterfacesForbidden) {
			t.Errorf("hostname %q should require override: %v", host, err)
		}
		if err := ValidateListenAddress(host+":8787", true); err != nil {
			t.Errorf("hostname %q rejected with explicit override: %v", host, err)
		}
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

	// Relax permissions -> Load must refuse on Unix; on Windows POSIX mode bits are skipped.
	if err := os.Chmod(cfgPath, 0644); err != nil {
		t.Fatal(err)
	}
	if runtime.GOOS != "windows" {
		if _, err := Load(cfgPath, LoadOptions{}); !errors.Is(err, ErrInsecurePermissions) {
			t.Fatalf("expected ErrInsecurePermissions for 0644 file, got %v", err)
		}
	} else {
		if _, err := Load(cfgPath, LoadOptions{}); err != nil {
			t.Fatalf("expected Windows Load to accept user-scoped file without POSIX 0600 error, got %v", err)
		}
	}
}

func TestDualListenerAndProxyValidation(t *testing.T) {
	_, hash, _ := GenerateToken()
	base := func(localListen string, proxy ProxyConfig) *Config {
		c := &Config{
			Server: ServerConfig{
				Name:        "win-box",
				Listen:      "100.64.0.10:8787",
				LocalListen: localListen,
				TokenSHA256: hash,
			},
			Proxy: proxy,
		}
		_ = c.ApplyDefaults()
		return c
	}

	// Valid dual listener + manual proxy
	if err := base("127.0.0.1:8788", ProxyConfig{Mode: "manual", ManualURL: "http://127.0.0.1:7897"}).Validate(false); err != nil {
		t.Fatalf("expected valid dual-listener config, got %v", err)
	}

	// Wildcard local_listen must be refused when allowAll=false
	if err := base("0.0.0.0:8788", ProxyConfig{Mode: "system"}).Validate(false); !errors.Is(err, ErrAllInterfacesForbidden) {
		t.Fatalf("expected ErrAllInterfacesForbidden for local_listen=0.0.0.0:8788, got %v", err)
	}
	if err := base("[::]:8788", ProxyConfig{Mode: "direct"}).Validate(false); !errors.Is(err, ErrAllInterfacesForbidden) {
		t.Fatalf("expected ErrAllInterfacesForbidden for local_listen=[::]:8788, got %v", err)
	}

	// Manual mode without URL rejected
	if err := base("", ProxyConfig{Mode: "manual"}).Validate(false); !errors.Is(err, ErrInvalidConfig) {
		t.Fatalf("expected ErrInvalidConfig for manual proxy without URL, got %v", err)
	}
	// Invalid proxy mode rejected
	if err := base("", ProxyConfig{Mode: "bogus"}).Validate(false); !errors.Is(err, ErrInvalidConfig) {
		t.Fatalf("expected ErrInvalidConfig for bogus proxy mode, got %v", err)
	}
}

func TestCaseInsensitiveWindowsGeminiAndProjectPath(t *testing.T) {
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		t.Skip("no home dir")
	}
	if !IsGeminiPath(filepath.Join(home, ".gemini", "antigravity")) {
		t.Fatal("expected ~/.gemini/antigravity to be rejected")
	}
	if runtime.GOOS == "windows" {
		upperGemini := filepath.Join(strings.ToUpper(home), ".GEMINI", "Antigravity")
		if !IsGeminiPath(upperGemini) {
			t.Fatalf("expected case-insensitive Windows .GEMINI path %q to be rejected", upperGemini)
		}
		trailingDotGemini := filepath.Join(home, ".gemini.", "creds")
		if !IsGeminiPath(trailingDotGemini) {
			t.Fatalf("expected NTFS trailing-dot Windows .gemini. path %q to be rejected", trailingDotGemini)
		}
		dir := t.TempDir()
		cfg := &Config{
			Projects: []ProjectConfig{{ID: "p1", Name: "P1", Path: dir}},
		}
		if p, ok := cfg.ProjectByPath(strings.ToUpper(dir)); !ok || p.ID != "p1" {
			t.Fatalf("expected Windows case-insensitive ProjectByPath match for %q", strings.ToUpper(dir))
		}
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

func TestNormalizeACPCwd(t *testing.T) {
	winCases := []struct {
		name string
		in   string
		want string
	}{
		{name: "uri uppercase drive", in: "/C:/Users/Rinyi/Documents/agy-mobile", want: `C:\Users\Rinyi\Documents\agy-mobile`},
		{name: "uri lowercase encoded colon", in: "/c%3A/Users/Rinyi/Documents/agy-mobile", want: `C:\Users\Rinyi\Documents\agy-mobile`},
		{name: "uri utf8 and spaces", in: "/c%3A/Users/Rinyi/Documents/%E6%B5%8B%E8%AF%95%20%E9%A1%B9%E7%9B%AE", want: `C:\Users\Rinyi\Documents\测试 项目`},
		{name: "file scheme triple slash", in: "file:///c%3A/Users/Rinyi/Documents/agy-mobile/", want: `C:\Users\Rinyi\Documents\agy-mobile`},
		{name: "file scheme localhost", in: "file://localhost/c:/Users/Rinyi/Documents/agy-mobile", want: `C:\Users\Rinyi\Documents\agy-mobile`},
		{name: "native preserves literal percent", in: `C:\Users\Rinyi\100%real`, want: `C:\Users\Rinyi\100%real`},
		{name: "lowercase drive forward slashes", in: "c:/Users/Rinyi/Documents/agy-mobile/", want: `C:\Users\Rinyi\Documents\agy-mobile`},
		{name: "bare uri drive", in: "/c%3A", want: `C:\`},
		{name: "empty", in: "   ", want: ""},
	}
	for _, tc := range winCases {
		got := normalizeACPCwdForOS(tc.in, "windows")
		if got != tc.want {
			t.Errorf("windows case %q (%q): got %q, want %q", tc.name, tc.in, got, tc.want)
		}
	}

	if got := normalizeACPCwdForOS("/home/user/100%real", "linux"); got != "/home/user/100%real" {
		t.Errorf("linux native percent path mutated: got %q", got)
	}
	if got := normalizeACPCwdForOS("file:///home/user/my%20proj/", "linux"); got != "/home/user/my proj" {
		t.Errorf("linux file:// path failed: got %q", got)
	}
}

func TestAppDataDirValidationAndDeduplication(t *testing.T) {
	_, hash, _ := GenerateToken()
	cfg := &Config{
		Server: ServerConfig{
			Name:        "desktop",
			Listen:      "127.0.0.1:8787",
			TokenSHA256: hash,
		},
		Agy: AgyConfig{
			AppDataDir:       " antigravity ",
			ExtraAppDataDirs: []string{"antigravity-cli", "antigravity", " ", "antigravity-cli"},
		},
	}
	if err := cfg.ApplyDefaults(); err != nil {
		t.Fatalf("ApplyDefaults error: %v", err)
	}
	if cfg.Agy.AppDataDir != "antigravity" {
		t.Fatalf("expected trimmed app_data_dir, got %q", cfg.Agy.AppDataDir)
	}
	if len(cfg.Agy.ExtraAppDataDirs) != 1 || cfg.Agy.ExtraAppDataDirs[0] != "antigravity-cli" {
		t.Fatalf("expected deduplicated extra_app_data_dirs=[antigravity-cli], got %v", cfg.Agy.ExtraAppDataDirs)
	}
	if err := cfg.Validate(false); err != nil {
		t.Fatalf("expected valid config, got %v", err)
	}

	for _, bad := range []string{"--sandbox", ".gemini", "../escape", `C:\foo`, "a/b", "has space"} {
		badCfg := *cfg
		badCfg.Agy.AppDataDir = bad
		if err := badCfg.Validate(false); !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("expected ErrInvalidConfig for app_data_dir=%q, got %v", bad, err)
		}
		badExtra := *cfg
		badExtra.Agy.AppDataDir = "antigravity"
		badExtra.Agy.ExtraAppDataDirs = []string{bad}
		if err := badExtra.Validate(false); !errors.Is(err, ErrInvalidConfig) {
			t.Errorf("expected ErrInvalidConfig for extra_app_data_dirs=[%q], got %v", bad, err)
		}
	}
}

func TestURIStyleWindowsGeminiAndProjectMatching(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("windows URI path test")
	}
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		t.Skip("no home dir")
	}
	// Convert C:\Users\... -> /c%3A/Users/.../.gemini/antigravity
	slashHome := filepath.ToSlash(home)
	uriHome := "/" + strings.ToLower(slashHome[:1]) + "%3A" + slashHome[2:]
	uriGemini := uriHome + "/.gemini/antigravity"
	if !IsGeminiPath(uriGemini) {
		t.Fatalf("expected URI-style .gemini path %q to be rejected", uriGemini)
	}

	dir := t.TempDir()
	slashDir := filepath.ToSlash(dir)
	uriDir := "/" + strings.ToLower(slashDir[:1]) + "%3A" + slashDir[2:]
	cfg := &Config{
		Projects: []ProjectConfig{{ID: "p-uri", Name: "URI Proj", Path: dir}},
	}
	if p, ok := cfg.ProjectByPath(uriDir); !ok || p.ID != "p-uri" {
		t.Fatalf("expected ProjectByPath to match URI-style path %q against %q", uriDir, dir)
	}
}

func TestWarmPoolConfigDefaultsAndValidation(t *testing.T) {
	_, hash, _ := GenerateToken()
	boolPtr := func(v bool) *bool { return &v }
	intPtr := func(v int) *int { return &v }

	base := func(wp WarmPoolConfig) *Config {
		cfg := &Config{
			Server: ServerConfig{
				Name:        "warm-test",
				Listen:      "127.0.0.1:8787",
				TokenSHA256: hash,
			},
			Agy: AgyConfig{
				WarmPool: wp,
			},
		}
		if err := cfg.ApplyDefaults(); err != nil {
			t.Fatalf("ApplyDefaults error: %v", err)
		}
		return cfg
	}

	// Default getters when unset.
	defCfg := base(WarmPoolConfig{})
	if err := defCfg.Validate(false); err != nil {
		t.Fatalf("expected default warm_pool valid, got %v", err)
	}
	if !defCfg.WarmPoolEnabled() || defCfg.WarmPoolInitialIdle() != 3 || defCfg.WarmPoolMinIdle() != 1 || defCfg.WarmPoolMaxOverflow() != 1 {
		t.Fatalf("unexpected defaults: enabled=%v initial=%d min=%d overflow=%d",
			defCfg.WarmPoolEnabled(), defCfg.WarmPoolInitialIdle(), defCfg.WarmPoolMinIdle(), defCfg.WarmPoolMaxOverflow())
	}

	// Explicit false and zeros are preserved and valid.
	zeroCfg := base(WarmPoolConfig{
		Enabled:     boolPtr(false),
		InitialIdle: intPtr(0),
		MinIdle:     intPtr(0),
		MaxOverflow: intPtr(0),
	})
	if err := zeroCfg.Validate(false); err != nil {
		t.Fatalf("expected explicit zero/false warm_pool valid, got %v", err)
	}
	if zeroCfg.WarmPoolEnabled() || zeroCfg.WarmPoolInitialIdle() != 0 || zeroCfg.WarmPoolMinIdle() != 0 || zeroCfg.WarmPoolMaxOverflow() != 0 {
		t.Fatalf("explicit zeros/false not preserved: enabled=%v initial=%d min=%d overflow=%d",
			zeroCfg.WarmPoolEnabled(), zeroCfg.WarmPoolInitialIdle(), zeroCfg.WarmPoolMinIdle(), zeroCfg.WarmPoolMaxOverflow())
	}

	// Explicit initial_idle=0 with min_idle omitted defaults min_idle to 0 and stays valid.
	zeroInitOnly := base(WarmPoolConfig{InitialIdle: intPtr(0)})
	if err := zeroInitOnly.Validate(false); err != nil {
		t.Fatalf("expected initial_idle=0 with omitted min_idle valid, got %v", err)
	}
	if zeroInitOnly.WarmPoolMinIdle() != 0 {
		t.Fatalf("expected inferred min_idle=0 when initial_idle=0, got %d", zeroInitOnly.WarmPoolMinIdle())
	}

	// Upper boundary values are valid.
	maxCfg := base(WarmPoolConfig{
		Enabled:     boolPtr(true),
		InitialIdle: intPtr(16),
		MinIdle:     intPtr(16),
		MaxOverflow: intPtr(8),
	})
	if err := maxCfg.Validate(false); err != nil {
		t.Fatalf("expected boundary max warm_pool valid, got %v", err)
	}

	// YAML round-trip preserves explicit false and 0 values.
	cfgPath := filepath.Join(t.TempDir(), "config.yaml")
	if err := Save(cfgPath, zeroCfg); err != nil {
		t.Fatalf("Save error: %v", err)
	}
	loaded, err := Load(cfgPath, LoadOptions{})
	if err != nil {
		t.Fatalf("Load error: %v", err)
	}
	if loaded.WarmPoolEnabled() || loaded.WarmPoolInitialIdle() != 0 || loaded.WarmPoolMinIdle() != 0 || loaded.WarmPoolMaxOverflow() != 0 {
		t.Fatalf("YAML round-trip lost explicit false/0: enabled=%v initial=%d min=%d overflow=%d",
			loaded.WarmPoolEnabled(), loaded.WarmPoolInitialIdle(), loaded.WarmPoolMinIdle(), loaded.WarmPoolMaxOverflow())
	}

	// Invalid bounds rejected with ErrInvalidConfig.
	invalidCases := []struct {
		name string
		wp   WarmPoolConfig
	}{
		{"negative initial_idle", WarmPoolConfig{InitialIdle: intPtr(-1)}},
		{"initial_idle > 16", WarmPoolConfig{InitialIdle: intPtr(17)}},
		{"negative min_idle", WarmPoolConfig{MinIdle: intPtr(-1)}},
		{"min_idle > initial_idle explicit", WarmPoolConfig{InitialIdle: intPtr(2), MinIdle: intPtr(3)}},
		{"min_idle=1 with initial_idle=0", WarmPoolConfig{InitialIdle: intPtr(0), MinIdle: intPtr(1)}},
		{"min_idle > default initial_idle", WarmPoolConfig{MinIdle: intPtr(4)}},
		{"negative max_overflow", WarmPoolConfig{MaxOverflow: intPtr(-1)}},
		{"max_overflow > 8", WarmPoolConfig{MaxOverflow: intPtr(9)}},
	}
	for _, tc := range invalidCases {
		t.Run(tc.name, func(t *testing.T) {
			if err := base(tc.wp).Validate(false); !errors.Is(err, ErrInvalidConfig) {
				t.Fatalf("expected ErrInvalidConfig for %s, got %v", tc.name, err)
			}
		})
	}
}
