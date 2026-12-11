package config

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"net/url"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"runtime"
	"strings"

	"gopkg.in/yaml.v3"
)

var (
	ErrInsecurePermissions    = errors.New("config file must have 0600 permissions")
	ErrAllInterfacesForbidden = errors.New("binding to all interfaces (0.0.0.0 / ::) is refused unless --allow-all-interfaces is explicitly set")
	ErrInvalidConfig          = errors.New("invalid configuration")
	ErrForbiddenPath          = errors.New("path references forbidden ~/.gemini directory")

	cgnatPrefix    = netip.MustParsePrefix("100.64.0.0/10")
	evalSymlinksFn = filepath.EvalSymlinks
)

const (
	DefaultListenPort          = 8787
	DefaultMaxUploadMB         = 20
	DefaultAttachmentTTLHours  = 168 // 7 days
	DefaultWarmPoolEnabled     = true
	DefaultWarmPoolInitialIdle = 3
	DefaultWarmPoolMinIdle     = 1
	DefaultWarmPoolMaxOverflow = 1
	MaxWarmPoolInitialIdle     = 16
	MaxWarmPoolMaxOverflow     = 8
)

// Config represents the agy-bridge YAML configuration (DESIGN_SPEC Section 6.4).
type Config struct {
	Server   ServerConfig    `yaml:"server"`
	Proxy    ProxyConfig     `yaml:"proxy,omitempty"`
	Agy      AgyConfig       `yaml:"agy"`
	Storage  StorageConfig   `yaml:"storage"`
	Projects []ProjectConfig `yaml:"projects"`
}

type ServerConfig struct {
	Name        string   `yaml:"name"`
	Listen      string   `yaml:"listen"`
	ExtraListen []string `yaml:"extra_listen,omitempty"`
	LocalListen string   `yaml:"local_listen,omitempty"`
	TokenSHA256 string   `yaml:"token_sha256"`
}

// ProxyConfig configures outbound proxy behavior injected into official `agy` subprocesses.
type ProxyConfig struct {
	Mode          string `yaml:"mode,omitempty"`
	ManualURL     string `yaml:"manual_url,omitempty"`
	ManualNoProxy string `yaml:"manual_no_proxy,omitempty"`
}

// DefaultProxyMode returns "system" on Windows and "env" on non-Windows platforms.
func DefaultProxyMode() string {
	if runtime.GOOS == "windows" {
		return "system"
	}
	return "env"
}

// WarmPoolConfig configures pre-warmed idle ACP sessions kept ready for low-latency creation.
type WarmPoolConfig struct {
	Enabled     *bool `yaml:"enabled,omitempty"`
	InitialIdle *int  `yaml:"initial_idle,omitempty"`
	MinIdle     *int  `yaml:"min_idle,omitempty"`
	MaxOverflow *int  `yaml:"max_overflow,omitempty"`
}

type AgyConfig struct {
	BinaryPath             string         `yaml:"binary_path"`
	DefaultCwd             string         `yaml:"default_cwd,omitempty"`
	AppDataDir             string         `yaml:"app_data_dir,omitempty"`
	ExtraAppDataDirs       []string       `yaml:"extra_app_data_dirs,omitempty"`
	AutoDiscoverWorkspaces bool           `yaml:"auto_discover_workspaces,omitempty"`
	AutoApproveAll         bool           `yaml:"auto_approve_all,omitempty"`
	ExtraEnv               []string       `yaml:"extra_env"`
	DisableTelemetry       bool           `yaml:"disable_telemetry"`
	WarmPool               WarmPoolConfig `yaml:"warm_pool,omitempty"`
}

type StorageConfig struct {
	DataDir            string `yaml:"data_dir"`
	UploadDir          string `yaml:"upload_dir"`
	MaxUploadMB        int    `yaml:"max_upload_mb"`
	AttachmentTTLHours int    `yaml:"attachment_ttl_hours"`
}

type ProjectConfig struct {
	ID   string `yaml:"id"`
	Name string `yaml:"name"`
	Path string `yaml:"path"`
}

// LoadOptions configures how a config file is loaded and validated.
type LoadOptions struct {
	AllowAllInterfaces bool
	SkipPermCheck      bool // Only for tests or read-only diagnostic commands when explicitly requested
}

// DefaultConfigPath returns ~/.config/agy-bridge/config.yaml on Unix (respecting XDG_CONFIG_HOME),
// or %APPDATA%\agy-bridge\config.yaml on Windows (also respecting XDG_CONFIG_HOME if explicitly set).
func DefaultConfigPath() string {
	if xdg := strings.TrimSpace(os.Getenv("XDG_CONFIG_HOME")); xdg != "" {
		return filepath.Join(xdg, "agy-bridge", "config.yaml")
	}
	if runtime.GOOS == "windows" {
		if appData := strings.TrimSpace(os.Getenv("APPDATA")); appData != "" {
			return filepath.Join(appData, "agy-bridge", "config.yaml")
		}
	}
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		return "config.yaml"
	}
	return filepath.Join(home, ".config", "agy-bridge", "config.yaml")
}

// CheckFilePermissions enforces strict 0600 permissions on Unix, and verifies regular
// user-scoped readability (skipping POSIX 0600 mode-bit rejection) on Windows.
func CheckFilePermissions(path string) error {
	if IsGeminiPath(path) {
		return fmt.Errorf("%w: config file must never reside under ~/.gemini", ErrForbiddenPath)
	}
	info, err := os.Stat(path)
	if err != nil {
		return fmt.Errorf("stat config file: %w", err)
	}
	if !info.Mode().IsRegular() {
		return fmt.Errorf("%w: %s is not a regular file", ErrInvalidConfig, path)
	}
	if runtime.GOOS == "windows" {
		// Windows os.Stat reports synthetic 0666 mode bits; verify the current user can open it
		// cleanly without failing on POSIX mode checks.
		f, err := os.Open(path)
		if err != nil {
			return fmt.Errorf("open config file: %w", err)
		}
		_ = f.Close()
		return nil
	}
	perm := info.Mode().Perm()
	if perm != 0600 {
		return fmt.Errorf("%w: %s has mode %04o (fix with: chmod 600 %s)", ErrInsecurePermissions, path, perm, path)
	}
	return nil
}

// Load reads, parses, applies defaults, and validates a YAML config file.
func Load(path string, opts LoadOptions) (*Config, error) {
	if IsGeminiPath(path) {
		return nil, fmt.Errorf("%w: config file must never reside under ~/.gemini", ErrForbiddenPath)
	}
	if !opts.SkipPermCheck {
		if err := CheckFilePermissions(path); err != nil {
			return nil, err
		}
	}

	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("read config file: %w", err)
	}

	var cfg Config
	if err := yaml.Unmarshal(raw, &cfg); err != nil {
		return nil, fmt.Errorf("%w: parse yaml: %v", ErrInvalidConfig, err)
	}

	if err := cfg.ApplyDefaults(); err != nil {
		return nil, err
	}

	if err := cfg.Validate(opts.AllowAllInterfaces); err != nil {
		return nil, err
	}

	return &cfg, nil
}

// Save atomically writes the config YAML to path with strict 0600 file permissions.
func Save(path string, cfg *Config) error {
	if IsGeminiPath(path) {
		return fmt.Errorf("%w: config file must never reside under ~/.gemini", ErrForbiddenPath)
	}
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return fmt.Errorf("create config directory: %w", err)
	}

	data, err := yaml.Marshal(cfg)
	if err != nil {
		return fmt.Errorf("marshal config yaml: %w", err)
	}

	tmp, err := os.CreateTemp(dir, ".config-*.yaml.tmp")
	if err != nil {
		return fmt.Errorf("create temp config file: %w", err)
	}
	tmpPath := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpPath)
		}
	}()

	if runtime.GOOS != "windows" {
		if err := tmp.Chmod(0600); err != nil {
			_ = tmp.Close()
			return fmt.Errorf("chmod temp config file: %w", err)
		}
	}
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("write temp config file: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("sync temp config file: %w", err)
	}
	if err := tmp.Close(); err != nil {
		return fmt.Errorf("close temp config file: %w", err)
	}
	if runtime.GOOS != "windows" {
		if err := os.Chmod(tmpPath, 0600); err != nil {
			return fmt.Errorf("enforce 0600 on temp config file: %w", err)
		}
	}
	if err := os.Rename(tmpPath, path); err != nil {
		return fmt.Errorf("replace config file: %w", err)
	}
	cleanup = false
	return nil
}

// ApplyDefaults fills missing optional fields and normalizes paths.
func (c *Config) ApplyDefaults() error {
	if strings.TrimSpace(c.Server.Name) == "" {
		if host, err := os.Hostname(); err == nil && host != "" {
			c.Server.Name = host
		} else {
			c.Server.Name = "agy-bridge"
		}
	}
	c.Server.Listen = strings.TrimSpace(c.Server.Listen)
	c.Server.LocalListen = strings.TrimSpace(c.Server.LocalListen)
	if len(c.Server.ExtraListen) > 0 {
		seen := map[string]struct{}{
			strings.ToLower(c.Server.Listen):      {},
			strings.ToLower(c.Server.LocalListen): {},
		}
		clean := make([]string, 0, len(c.Server.ExtraListen))
		for _, addr := range c.Server.ExtraListen {
			trimmed := strings.TrimSpace(addr)
			if trimmed == "" {
				continue
			}
			key := strings.ToLower(trimmed)
			if _, dup := seen[key]; dup {
				continue
			}
			seen[key] = struct{}{}
			clean = append(clean, trimmed)
		}
		c.Server.ExtraListen = clean
	}
	c.Server.TokenSHA256 = strings.ToLower(strings.TrimSpace(c.Server.TokenSHA256))

	c.Proxy.Mode = strings.ToLower(strings.TrimSpace(c.Proxy.Mode))
	if c.Proxy.Mode == "" {
		c.Proxy.Mode = DefaultProxyMode()
	}
	c.Proxy.ManualURL = strings.TrimSpace(c.Proxy.ManualURL)
	c.Proxy.ManualNoProxy = strings.TrimSpace(c.Proxy.ManualNoProxy)

	if strings.TrimSpace(c.Agy.BinaryPath) == "" {
		c.Agy.BinaryPath = "agy"
	} else {
		c.Agy.BinaryPath = expandPath(c.Agy.BinaryPath)
	}
	c.Agy.AppDataDir = strings.TrimSpace(c.Agy.AppDataDir)
	if len(c.Agy.ExtraAppDataDirs) > 0 {
		seenDirs := make(map[string]struct{}, len(c.Agy.ExtraAppDataDirs)+1)
		normKey := func(s string) string {
			if runtime.GOOS == "windows" {
				return strings.ToLower(s)
			}
			return s
		}
		if c.Agy.AppDataDir != "" {
			seenDirs[normKey(c.Agy.AppDataDir)] = struct{}{}
		}
		cleanExtra := make([]string, 0, len(c.Agy.ExtraAppDataDirs))
		for _, d := range c.Agy.ExtraAppDataDirs {
			trimmed := strings.TrimSpace(d)
			if trimmed == "" {
				continue
			}
			key := normKey(trimmed)
			if _, dup := seenDirs[key]; dup {
				continue
			}
			seenDirs[key] = struct{}{}
			cleanExtra = append(cleanExtra, trimmed)
		}
		c.Agy.ExtraAppDataDirs = cleanExtra
	}

	if strings.TrimSpace(c.Storage.DataDir) == "" {
		home, _ := os.UserHomeDir()
		if home != "" {
			c.Storage.DataDir = filepath.Join(home, ".local", "share", "agy-bridge")
		} else {
			c.Storage.DataDir = filepath.Join(os.TempDir(), "agy-bridge-data")
		}
	} else {
		c.Storage.DataDir = expandPath(c.Storage.DataDir)
	}

	if strings.TrimSpace(c.Storage.UploadDir) == "" {
		c.Storage.UploadDir = filepath.Join(os.TempDir(), "agy-bridge-uploads")
	} else {
		c.Storage.UploadDir = expandPath(c.Storage.UploadDir)
	}

	if strings.TrimSpace(c.Agy.DefaultCwd) == "" {
		c.Agy.DefaultCwd = filepath.Join(c.Storage.DataDir, "workspace")
	} else {
		c.Agy.DefaultCwd = filepath.Clean(expandPath(c.Agy.DefaultCwd))
	}

	if c.Storage.MaxUploadMB <= 0 {
		c.Storage.MaxUploadMB = DefaultMaxUploadMB
	}
	if c.Storage.AttachmentTTLHours <= 0 {
		c.Storage.AttachmentTTLHours = DefaultAttachmentTTLHours
	}

	for i := range c.Projects {
		c.Projects[i].ID = strings.TrimSpace(c.Projects[i].ID)
		c.Projects[i].Name = strings.TrimSpace(c.Projects[i].Name)
		c.Projects[i].Path = filepath.Clean(expandPath(c.Projects[i].Path))
		if c.Projects[i].Name == "" {
			c.Projects[i].Name = c.Projects[i].ID
		}
	}

	return nil
}

// Validate enforces security policies and structural integrity.
func (c *Config) Validate(allowAllInterfaces bool) error {
	if err := ValidateListenAddress(c.Server.Listen, allowAllInterfaces); err != nil {
		return err
	}
	if strings.TrimSpace(c.Server.LocalListen) != "" {
		if err := ValidateListenAddress(c.Server.LocalListen, allowAllInterfaces); err != nil {
			return fmt.Errorf("server.local_listen: %w", err)
		}
	}
	for _, extra := range c.Server.ExtraListen {
		if err := ValidateListenAddress(extra, allowAllInterfaces); err != nil {
			return fmt.Errorf("server.extra_listen (%s): %w", extra, err)
		}
	}

	if !isValidSHA256Hex(c.Server.TokenSHA256) {
		return fmt.Errorf("%w: server.token_sha256 must be a 64-character hex SHA-256 digest (generate one with: agy-bridge token)", ErrInvalidConfig)
	}

	switch strings.ToLower(strings.TrimSpace(c.Proxy.Mode)) {
	case "", "system", "env", "direct":
	case "manual":
		if strings.TrimSpace(c.Proxy.ManualURL) == "" {
			return fmt.Errorf("%w: proxy.manual_url is required when proxy.mode is manual", ErrInvalidConfig)
		}
	default:
		return fmt.Errorf("%w: unsupported proxy.mode %q (expected system|env|manual|direct)", ErrInvalidConfig, c.Proxy.Mode)
	}

	if IsGeminiPath(c.Storage.DataDir) || IsGeminiPath(c.Storage.UploadDir) || IsGeminiPath(c.Agy.DefaultCwd) || IsGeminiPath(c.Agy.BinaryPath) {
		return fmt.Errorf("%w: storage, binary_path, or default_cwd path must never reside under ~/.gemini", ErrForbiddenPath)
	}
	if c.Agy.DefaultCwd != "" && !filepath.IsAbs(c.Agy.DefaultCwd) {
		return fmt.Errorf("%w: agy.default_cwd must be an absolute path", ErrInvalidConfig)
	}
	if c.Agy.AppDataDir != "" && !IsValidAppDataDir(c.Agy.AppDataDir) {
		return fmt.Errorf("%w: agy.app_data_dir %q must be a safe official identifier (letters, digits, '-' or '_')", ErrInvalidConfig, c.Agy.AppDataDir)
	}
	for _, extraDir := range c.Agy.ExtraAppDataDirs {
		if !IsValidAppDataDir(extraDir) {
			return fmt.Errorf("%w: agy.extra_app_data_dirs entry %q must be a safe official identifier (letters, digits, '-' or '_')", ErrInvalidConfig, extraDir)
		}
	}

	initialIdle := c.WarmPoolInitialIdle()
	if initialIdle < 0 || initialIdle > MaxWarmPoolInitialIdle {
		return fmt.Errorf("%w: agy.warm_pool.initial_idle must be between 0 and %d", ErrInvalidConfig, MaxWarmPoolInitialIdle)
	}
	minIdle := c.WarmPoolMinIdle()
	if minIdle < 0 || minIdle > initialIdle {
		return fmt.Errorf("%w: agy.warm_pool.min_idle must be between 0 and initial_idle (%d)", ErrInvalidConfig, initialIdle)
	}
	maxOverflow := c.WarmPoolMaxOverflow()
	if maxOverflow < 0 || maxOverflow > MaxWarmPoolMaxOverflow {
		return fmt.Errorf("%w: agy.warm_pool.max_overflow must be between 0 and %d", ErrInvalidConfig, MaxWarmPoolMaxOverflow)
	}

	seenIDs := make(map[string]struct{}, len(c.Projects))
	for _, p := range c.Projects {
		if p.ID == "" {
			return fmt.Errorf("%w: project id must not be empty", ErrInvalidConfig)
		}
		if _, dup := seenIDs[p.ID]; dup {
			return fmt.Errorf("%w: duplicate project id %q", ErrInvalidConfig, p.ID)
		}
		seenIDs[p.ID] = struct{}{}

		if p.Path == "" || !filepath.IsAbs(p.Path) {
			return fmt.Errorf("%w: project %q path must be an absolute path", ErrInvalidConfig, p.ID)
		}
		if IsGeminiPath(p.Path) {
			return fmt.Errorf("%w: project %q cannot point into ~/.gemini", ErrForbiddenPath, p.ID)
		}
	}

	return nil
}

// ValidateListenAddress rejects empty, wildcard (0.0.0.0, ::, :port), or concrete public/non-private
// numeric bind addresses unless allowAllInterfaces is explicitly true.
// Concrete numeric IPs are restricted to loopback, RFC1918 private, CGNAT/Tailscale (100.64.0.0/10),
// IPv6 ULA (fc00::/7), and link-local unicast ranges. Hostnames are restricted to
// local/mesh suffixes and single-label LAN names, without performing DNS lookups.
func ValidateListenAddress(listen string, allowAllInterfaces bool) error {
	listen = strings.TrimSpace(listen)
	if listen == "" {
		return fmt.Errorf("%w: server.listen must not be empty (recommended: <tailscale-ip>:8787)", ErrInvalidConfig)
	}
	host, port, err := net.SplitHostPort(listen)
	if err != nil {
		return fmt.Errorf("%w: invalid server.listen %q: %v", ErrInvalidConfig, listen, err)
	}
	if port == "" {
		return fmt.Errorf("%w: server.listen %q is missing a port", ErrInvalidConfig, listen)
	}

	if host == "" {
		if !allowAllInterfaces {
			return fmt.Errorf("%w: %q binds all interfaces", ErrAllInterfacesForbidden, listen)
		}
		return nil
	}

	if addr, parseErr := netip.ParseAddr(host); parseErr == nil {
		ip := addr.WithZone("").Unmap()
		if ip.IsUnspecified() {
			if !allowAllInterfaces {
				return fmt.Errorf("%w: %q", ErrAllInterfacesForbidden, listen)
			}
			return nil
		}
		if !allowAllInterfaces && !isAllowedPrivateBindAddr(ip) {
			return fmt.Errorf("%w: non-private bind address %q requires --allow-all-interfaces", ErrAllInterfacesForbidden, listen)
		}
		return nil
	}

	if strings.EqualFold(host, "0.0.0.0") || host == "::" || host == "*" {
		if !allowAllInterfaces {
			return fmt.Errorf("%w: %q", ErrAllInterfacesForbidden, listen)
		}
	}
	if !allowAllInterfaces && !isAllowedLocalBindHost(host) {
		return fmt.Errorf("%w: non-local bind hostname %q requires --allow-all-interfaces", ErrAllInterfacesForbidden, listen)
	}

	return nil
}

func isAllowedLocalBindHost(host string) bool {
	// A single DNS root dot is harmless; trimming all dots could turn malformed
	// or public names into an accepted single-label hostname.
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	if host == "" || len(host) > 253 {
		return false
	}
	for _, label := range strings.Split(host, ".") {
		if label == "" || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, c := range label {
			if c != '-' && (c < 'a' || c > 'z') && (c < '0' || c > '9') {
				return false
			}
		}
	}
	if !strings.Contains(host, ".") {
		return true
	}
	for _, suffix := range []string{".localhost", ".local", ".ts.net", ".internal"} {
		if strings.HasSuffix(host, suffix) {
			return true
		}
	}
	return false
}

func isAllowedPrivateBindAddr(ip netip.Addr) bool {
	return ip.IsLoopback() ||
		ip.IsPrivate() ||
		ip.IsLinkLocalUnicast() ||
		cgnatPrefix.Contains(ip)
}

// GenerateToken produces a cryptographically secure random bearer token and its lowercase hex SHA-256 digest.
func GenerateToken() (rawToken string, sha256Hex string, err error) {
	buf := make([]byte, 32)
	if _, err := rand.Read(buf); err != nil {
		return "", "", fmt.Errorf("generate random token: %w", err)
	}
	rawToken = "agyb_" + base64.RawURLEncoding.EncodeToString(buf)
	return rawToken, HashToken(rawToken), nil
}

// HashToken returns the lowercase hexadecimal SHA-256 digest of a raw bearer token.
func HashToken(rawToken string) string {
	sum := sha256.Sum256([]byte(rawToken))
	return hex.EncodeToString(sum[:])
}

// VerifyToken checks rawToken against expectedSHA256Hex using constant-time comparison.
func VerifyToken(rawToken, expectedSHA256Hex string) bool {
	if rawToken == "" {
		return false
	}
	expected := strings.ToLower(strings.TrimSpace(expectedSHA256Hex))
	if !isValidSHA256Hex(expected) {
		return false
	}
	actual := HashToken(rawToken)
	return subtle.ConstantTimeCompare([]byte(actual), []byte(expected)) == 1
}

// ProjectByID looks up a whitelisted project by its configured ID.
func (c *Config) ProjectByID(id string) (*ProjectConfig, bool) {
	for i := range c.Projects {
		if c.Projects[i].ID == id {
			p := c.Projects[i]
			return &p, true
		}
	}
	return nil, false
}

// ProjectByPath matches a directory path against whitelisted projects, normalizing
// ACP URI-style Windows paths and resolving symlinks when possible.
// On Windows, path comparisons are case-insensitive.
func (c *Config) ProjectByPath(dirPath string) (*ProjectConfig, bool) {
	normalized := NormalizeACPCwd(dirPath)
	if normalized == "" {
		return nil, false
	}
	target := resolveBestEffort(normalized)
	for i := range c.Projects {
		projPath := resolveBestEffort(c.Projects[i].Path)
		if PathsEqual(projPath, target) {
			p := c.Projects[i]
			return &p, true
		}
	}
	return nil, false
}

// ProjectRoots returns all whitelisted project root paths.
func (c *Config) ProjectRoots() []string {
	roots := make([]string, 0, len(c.Projects))
	for _, p := range c.Projects {
		roots = append(roots, p.Path)
	}
	return roots
}

// MaxUploadBytes returns the configured upload size limit in bytes.
func (c *Config) MaxUploadBytes() int64 {
	mb := c.Storage.MaxUploadMB
	if mb <= 0 {
		mb = DefaultMaxUploadMB
	}
	return int64(mb) * 1024 * 1024
}

// WarmPoolEnabled reports whether background ACP session pre-warming is enabled (default true).
func (c *Config) WarmPoolEnabled() bool {
	if c != nil && c.Agy.WarmPool.Enabled != nil {
		return *c.Agy.WarmPool.Enabled
	}
	return DefaultWarmPoolEnabled
}

// WarmPoolInitialIdle returns the target startup warm session count (default 3).
func (c *Config) WarmPoolInitialIdle() int {
	if c != nil && c.Agy.WarmPool.InitialIdle != nil {
		return *c.Agy.WarmPool.InitialIdle
	}
	return DefaultWarmPoolInitialIdle
}

// WarmPoolMinIdle returns the low-watermark idle session count before refilling (default 1,
// defaulting to 0 when initial_idle is explicitly configured to 0).
func (c *Config) WarmPoolMinIdle() int {
	if c != nil && c.Agy.WarmPool.MinIdle != nil {
		return *c.Agy.WarmPool.MinIdle
	}
	if initial := c.WarmPoolInitialIdle(); initial >= 0 && initial < DefaultWarmPoolMinIdle {
		return initial
	}
	return DefaultWarmPoolMinIdle
}

// WarmPoolMaxOverflow returns the allowed overflow above initial_idle for prewarm hints (default 1).
func (c *Config) WarmPoolMaxOverflow() int {
	if c != nil && c.Agy.WarmPool.MaxOverflow != nil {
		return *c.Agy.WarmPool.MaxOverflow
	}
	return DefaultWarmPoolMaxOverflow
}

// DefaultWorkspaceDir returns the directory used as `cwd` for projectless / CLI sessions.
func (c *Config) DefaultWorkspaceDir() string {
	if strings.TrimSpace(c.Agy.DefaultCwd) != "" {
		return filepath.Clean(expandPath(c.Agy.DefaultCwd))
	}
	if strings.TrimSpace(c.Storage.DataDir) != "" {
		return filepath.Join(filepath.Clean(expandPath(c.Storage.DataDir)), "workspace")
	}
	return filepath.Join(os.TempDir(), "agy-bridge-workspace")
}

// IsDefaultWorkspacePath reports whether dirPath resolves to the configured default CLI workspace.
func (c *Config) IsDefaultWorkspacePath(dirPath string) bool {
	normalized := NormalizeACPCwd(dirPath)
	if normalized == "" {
		return false
	}
	return PathsEqual(resolveBestEffort(normalized), resolveBestEffort(c.DefaultWorkspaceDir()))
}

// IsValidAppDataDir checks that an official `--app-data-dir` identifier is a safe,
// non-flag single directory name (e.g. "antigravity", "antigravity-cli"), never a filesystem path.
func IsValidAppDataDir(name string) bool {
	name = strings.TrimSpace(name)
	if name == "" || len(name) > 64 {
		return false
	}
	for i, r := range name {
		if i == 0 {
			if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9')) {
				return false
			}
			continue
		}
		if !((r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_') {
			return false
		}
	}
	return true
}

// NormalizeACPCwd normalizes working directory strings returned by official `agy acp`
// `session/list` (including Windows URI-style `/C:/...`, `/c%3A/...`, `file:///c%3A/...`,
// percent-encoded UTF-8/space segments, mixed slashes, and drive-letter casing) into a clean
// OS-native filesystem path. Plain native Windows paths (`C:\...`) are never percent-unescaped
// so literal `%` characters in directory names are preserved.
func NormalizeACPCwd(raw string) string {
	return normalizeACPCwdForOS(raw, runtime.GOOS)
}

func normalizeACPCwdForOS(raw, goos string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}

	isURIStyle := false
	lower := strings.ToLower(s)
	if strings.HasPrefix(lower, "file://") {
		isURIStyle = true
		s = s[len("file://"):]
		if strings.HasPrefix(strings.ToLower(s), "localhost/") {
			s = s[len("localhost"):]
		}
	}

	if goos == "windows" {
		// Official `agy acp` on Windows frequently returns URI-style paths such as
		// `/C:/Users/...` or `/c%3A/Users/.../%E6%B5%8B%E8%AF%95`.
		// Single leading `/` (not UNC `//server/share`) indicates URI-style encoding.
		if isURIStyle || (strings.HasPrefix(s, "/") && !strings.HasPrefix(s, "//")) {
			if unescaped, err := url.PathUnescape(s); err == nil {
				s = unescaped
			} else {
				// Preserve unescaped literal `%` while still fixing `%3A`/`%3a` drive colon.
				s = strings.ReplaceAll(s, "%3A", ":")
				s = strings.ReplaceAll(s, "%3a", ":")
			}
			if len(s) >= 3 && s[0] == '/' && isASCIIAlpha(s[1]) && s[2] == ':' && (len(s) == 3 || s[3] == '/' || s[3] == '\\') {
				s = s[1:]
			}
		}
		s = expandPath(s)
		if normalized, err := normalizeWindowsNamespace(s); err == nil {
			s = normalized
		} else {
			return s
		}
		s = strings.ReplaceAll(s, "/", `\`)
		if len(s) == 2 && isASCIIAlpha(s[0]) && s[1] == ':' {
			s += `\`
		}
		if runtime.GOOS == "windows" {
			s = filepath.Clean(s)
		} else {
			s = cleanWindowsPathCrossPlatform(s)
		}
		if len(s) >= 2 && isASCIIAlpha(s[0]) && s[1] == ':' {
			s = strings.ToUpper(s[:1]) + s[1:]
		}
		return s
	}

	if isURIStyle {
		if unescaped, err := url.PathUnescape(s); err == nil {
			s = unescaped
		}
	}
	if runtime.GOOS != "windows" {
		return filepath.Clean(expandPath(s))
	}
	return path.Clean(expandPath(s))
}

func isASCIIAlpha(b byte) bool {
	return (b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z')
}

func cleanWindowsPathCrossPlatform(s string) string {
	isUNC := strings.HasPrefix(s, `\\`)
	raw := strings.ReplaceAll(s, `\`, "/")
	if isUNC {
		raw = strings.TrimPrefix(raw, "//")
		cleaned := filepath.ToSlash(filepath.Clean("/" + raw))
		return `\\` + strings.ReplaceAll(strings.TrimPrefix(cleaned, "/"), "/", `\`)
	}
	if len(raw) >= 2 && isASCIIAlpha(raw[0]) && raw[1] == ':' {
		drive := raw[:2]
		rest := raw[2:]
		if rest == "" || rest == "/" {
			return drive + `\`
		}
		cleanedRest := filepath.ToSlash(filepath.Clean("/" + rest))
		return drive + strings.ReplaceAll(cleanedRest, "/", `\`)
	}
	return strings.ReplaceAll(filepath.ToSlash(filepath.Clean(raw)), "/", `\`)
}

// ResolveAgyBinary locates the unmodified official `agy` executable, checking
// the configured path first, then PATH, then common user/system install locations
// (including %LOCALAPPDATA%\agy\bin\agy.exe and %USERPROFILE%\.local\bin\agy.exe on Windows,
// and ~/.local/bin/agy on Unix).
func ResolveAgyBinary(configured string) (string, error) {
	trimmed := strings.TrimSpace(configured)
	isDefaultName := trimmed == "" || trimmed == "agy" ||
		(runtime.GOOS == "windows" && strings.EqualFold(trimmed, "agy.exe"))

	if !isDefaultName {
		if IsGeminiPath(trimmed) {
			return "", ErrForbiddenPath
		}
		expanded := expandPath(trimmed)
		if IsGeminiPath(expanded) {
			return "", ErrForbiddenPath
		}
		if info, err := os.Stat(expanded); err == nil && !info.IsDir() {
			return expanded, nil
		}
		if lp, err := exec.LookPath(expanded); err == nil {
			if IsGeminiPath(lp) {
				return "", ErrForbiddenPath
			}
			return lp, nil
		}
		return "", fmt.Errorf("configured agy binary not found at %q", expanded)
	}

	if runtime.GOOS == "windows" {
		for _, binName := range []string{"agy.exe", "agy"} {
			if lp, err := exec.LookPath(binName); err == nil {
				return lp, nil
			}
		}
		candidates := make([]string, 0, 4)
		if localAppData := strings.TrimSpace(os.Getenv("LOCALAPPDATA")); localAppData != "" {
			candidates = append(candidates,
				filepath.Join(localAppData, "agy", "bin", "agy.exe"),
				filepath.Join(localAppData, "Programs", "agy", "agy.exe"),
			)
		}
		if userProfile := strings.TrimSpace(os.Getenv("USERPROFILE")); userProfile != "" {
			candidates = append(candidates, filepath.Join(userProfile, ".local", "bin", "agy.exe"))
		}
		if home, err := os.UserHomeDir(); err == nil && home != "" {
			candidates = append(candidates, filepath.Join(home, ".local", "bin", "agy.exe"))
		}
		for _, cand := range candidates {
			if info, err := os.Stat(cand); err == nil && !info.IsDir() {
				return cand, nil
			}
		}
		return "", errors.New(`agy binary not found in PATH, %LOCALAPPDATA%\agy\bin\agy.exe, or %USERPROFILE%\.local\bin\agy.exe; set agy.binary_path explicitly`)
	}

	if lp, err := exec.LookPath("agy"); err == nil {
		return lp, nil
	}

	candidates := []string{}
	if home, err := os.UserHomeDir(); err == nil && home != "" {
		candidates = append(candidates, filepath.Join(home, ".local", "bin", "agy"))
	}
	candidates = append(candidates, "/usr/local/bin/agy", "/usr/bin/agy")

	for _, cand := range candidates {
		if info, err := os.Stat(cand); err == nil && !info.IsDir() {
			return cand, nil
		}
	}
	return "", errors.New("agy binary not found in PATH or ~/.local/bin/agy; set agy.binary_path explicitly")
}

func isValidSHA256Hex(s string) bool {
	if len(s) != 64 {
		return false
	}
	_, err := hex.DecodeString(s)
	return err == nil
}

// ExpandPath expands leading ~/, ~\, ~, or %USERPROFILE% to the user's home directory.
func ExpandPath(p string) string {
	return expandPath(p)
}

func expandPath(p string) string {
	p = strings.TrimSpace(p)
	if p == "" {
		return ""
	}
	if p == "~" || strings.HasPrefix(p, "~/") || strings.HasPrefix(p, `~\`) {
		if home, err := os.UserHomeDir(); err == nil && home != "" {
			if p == "~" {
				return home
			}
			tail := p[2:]
			if runtime.GOOS != "windows" {
				tail = strings.ReplaceAll(tail, `\`, "/")
			}
			return filepath.Join(home, tail)
		}
	}
	const userProfileVar = "%userprofile%"
	if len(p) >= len(userProfileVar) && strings.EqualFold(p[:len(userProfileVar)], userProfileVar) {
		rest := p[len(userProfileVar):]
		if rest == "" || rest[0] == '/' || rest[0] == '\\' {
			home := strings.TrimSpace(os.Getenv("USERPROFILE"))
			if home == "" {
				if h, err := os.UserHomeDir(); err == nil {
					home = strings.TrimSpace(h)
				}
			}
			if home != "" {
				if rest == "" {
					return home
				}
				tail := rest[1:]
				if runtime.GOOS != "windows" {
					tail = strings.ReplaceAll(tail, `\`, "/")
				}
				return filepath.Join(home, tail)
			}
		}
	}
	return p
}

// PathsEqual compares two cleaned paths, case-insensitively on Windows.
func PathsEqual(a, b string) bool {
	ca := filepath.Clean(a)
	cb := filepath.Clean(b)
	if runtime.GOOS == "windows" {
		return strings.EqualFold(ca, cb)
	}
	return ca == cb
}

func pathWithinRoot(candidate, root string) bool {
	c := filepath.Clean(candidate)
	r := filepath.Clean(root)
	if runtime.GOOS == "windows" {
		var err error
		c, err = normalizeWindowsPathForMatch(c)
		if err != nil {
			// Fail closed when Windows namespace normalization rejects the candidate.
			return true
		}
		r, err = normalizeWindowsPathForMatch(r)
		if err != nil {
			return true
		}
	}
	if PathsEqual(c, r) {
		return true
	}
	prefix := r
	if !strings.HasSuffix(prefix, string(os.PathSeparator)) {
		prefix += string(os.PathSeparator)
	}
	if runtime.GOOS == "windows" {
		return strings.HasPrefix(strings.ToLower(c), strings.ToLower(prefix))
	}
	return strings.HasPrefix(c, prefix)
}

// normalizeWindowsPathForMatch strips NTFS Alternate Data Stream suffixes and trailing
// dots/spaces from each path segment so paths like `C:\Users\me\.gemini.` or
// `C:\Users\me\.gemini:$DATA` cannot bypass containment checks on Windows.
func normalizeWindowsPathForMatch(p string) (string, error) {
	normalized, err := normalizeWindowsNamespace(p)
	if err != nil {
		return "", err
	}
	p = normalized
	vol := filepath.VolumeName(p)
	rest := strings.TrimPrefix(p, vol)
	segs := strings.Split(strings.ReplaceAll(rest, "/", `\`), `\`)
	for i, seg := range segs {
		if seg == "" || seg == "." || seg == ".." {
			continue
		}
		segs[i] = StripWindowsADSAndTrailing(seg)
	}
	return filepath.Clean(vol + strings.Join(segs, `\`)), nil
}

func resolveBestEffort(p string) string {
	cleaned := filepath.Clean(expandPath(p))
	if resolved, err := ResolveSafeWorkspacePath(cleaned); err == nil {
		return resolved
	}
	return cleaned
}

// IsGeminiPath reports whether p points to or inside ~/.gemini (or %USERPROFILE%\.gemini),
// including via symlinks or case variations on Windows.
func IsGeminiPath(p string) bool {
	return isGeminiPath(p)
}

func isGeminiPath(p string) bool {
	trimmed := strings.TrimSpace(p)
	if trimmed == "" {
		return false
	}
	if strings.HasPrefix(strings.ToLower(trimmed), "file://") {
		norm := NormalizeACPCwd(trimmed)
		if norm == "" {
			return true
		}
		return isGeminiPathSingle(norm)
	}
	if norm := NormalizeACPCwd(trimmed); norm != "" && norm != trimmed {
		if isGeminiPathSingle(norm) {
			return true
		}
	}
	return isGeminiPathSingle(trimmed)
}

func matchesResolvedGeminiRoot(candidates ...string) bool {
	if len(candidates) == 0 {
		return false
	}
	// Match canonical candidates as well as their original paths: Windows 8.3
	// aliases must compare against canonical home/.gemini paths without ever
	// probing ~/.gemini on disk. Resolve only permitted existing ancestors.
	for _, cand := range candidates {
		if strings.TrimSpace(cand) == "" {
			continue
		}
		if forbiddenWorkspaceLexical(cand) {
			return true
		}
		ancestor, tail := filepath.Clean(cand), ""
		for {
			if forbiddenWorkspaceLexical(ancestor) {
				return true
			}
			if resolved, err := evalSymlinksFn(ancestor); err == nil {
				joined := filepath.Join(resolved, tail)
				if forbiddenWorkspaceLexical(joined) {
					return true
				}
				candidates = append(candidates, joined)
				break
			} else if !os.IsNotExist(err) {
				break
			}
			parent := filepath.Dir(ancestor)
			if parent == ancestor {
				break
			}
			tail = filepath.Join(filepath.Base(ancestor), tail)
			ancestor = parent
		}
	}
	var homes []string
	if home, err := os.UserHomeDir(); err == nil && strings.TrimSpace(home) != "" {
		homes = append(homes, filepath.Clean(home))
	}
	if up := strings.TrimSpace(os.Getenv("USERPROFILE")); up != "" {
		homes = append(homes, filepath.Clean(up))
	}
	for _, home := range homes {
		geminiRoots := []string{filepath.Join(home, ".gemini")}
		if !forbiddenWorkspaceLexical(home) {
			if resHome, err := evalSymlinksFn(home); err == nil && strings.TrimSpace(resHome) != "" {
				geminiRoots = append(geminiRoots, filepath.Join(filepath.Clean(resHome), ".gemini"))
			}
		}
		for _, cand := range candidates {
			if strings.TrimSpace(cand) == "" {
				continue
			}
			for _, gRoot := range geminiRoots {
				if pathWithinRoot(cand, gRoot) {
					return true
				}
			}
		}
	}
	return false
}

func isGeminiPathSingle(trimmed string) bool {
	if forbiddenWorkspaceLexical(trimmed) {
		return true
	}
	cleaned := expandPath(trimmed)
	if forbiddenWorkspaceLexical(cleaned) {
		return true
	}
	abs, absErr := filepath.Abs(cleaned)
	if absErr != nil {
		return true
	}
	cleaned = abs
	resolved, err := ResolveSafeWorkspacePath(cleaned)
	if errors.Is(err, ErrForbiddenPath) {
		return true
	}
	if err != nil && !errors.Is(err, ErrInvalidConfig) && !os.IsNotExist(err) {
		return true
	}
	candidates := []string{filepath.Clean(cleaned)}
	if err == nil && resolved != "" {
		candidates = append(candidates, resolved)
	}
	return matchesResolvedGeminiRoot(candidates...)
}

// resolvePathFollowJunctions resolves both POSIX symlinks and Windows NTFS directory junctions
// (where Go's os.Lstat reports os.ModeIrregular and only os.Readlink dereferences them).
func resolvePathFollowJunctions(p string) (string, error) {
	return ResolveSafeWorkspacePath(p)
}
