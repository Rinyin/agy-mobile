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
	"os"
	"os/exec"
	"path/filepath"
	"strings"

	"gopkg.in/yaml.v3"
)

var (
	ErrInsecurePermissions   = errors.New("config file must have 0600 permissions")
	ErrAllInterfacesForbidden = errors.New("binding to all interfaces (0.0.0.0 / ::) is refused unless --allow-all-interfaces is explicitly set")
	ErrInvalidConfig         = errors.New("invalid configuration")
	ErrForbiddenPath         = errors.New("path references forbidden ~/.gemini directory")
)

const (
	DefaultListenPort        = 8787
	DefaultMaxUploadMB       = 20
	DefaultAttachmentTTLHours = 168 // 7 days
)

// Config represents the agy-bridge YAML configuration (DESIGN_SPEC Section 6.4).
type Config struct {
	Server   ServerConfig    `yaml:"server"`
	Agy      AgyConfig       `yaml:"agy"`
	Storage  StorageConfig   `yaml:"storage"`
	Projects []ProjectConfig `yaml:"projects"`
}

type ServerConfig struct {
	Name        string `yaml:"name"`
	Listen      string `yaml:"listen"`
	TokenSHA256 string `yaml:"token_sha256"`
}

type AgyConfig struct {
	BinaryPath       string   `yaml:"binary_path"`
	DefaultCwd       string   `yaml:"default_cwd,omitempty"`
	ExtraEnv         []string `yaml:"extra_env"`
	DisableTelemetry bool     `yaml:"disable_telemetry"`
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

// DefaultConfigPath returns ~/.config/agy-bridge/config.yaml (respecting XDG_CONFIG_HOME).
func DefaultConfigPath() string {
	if xdg := strings.TrimSpace(os.Getenv("XDG_CONFIG_HOME")); xdg != "" {
		return filepath.Join(xdg, "agy-bridge", "config.yaml")
	}
	home, err := os.UserHomeDir()
	if err != nil || home == "" {
		return "config.yaml"
	}
	return filepath.Join(home, ".config", "agy-bridge", "config.yaml")
}

// CheckFilePermissions enforces strict 0600 permissions on the configuration file.
func CheckFilePermissions(path string) error {
	info, err := os.Stat(path)
	if err != nil {
		return fmt.Errorf("stat config file: %w", err)
	}
	if !info.Mode().IsRegular() {
		return fmt.Errorf("%w: %s is not a regular file", ErrInvalidConfig, path)
	}
	perm := info.Mode().Perm()
	if perm != 0600 {
		return fmt.Errorf("%w: %s has mode %04o (fix with: chmod 600 %s)", ErrInsecurePermissions, path, perm, path)
	}
	return nil
}

// Load reads, parses, applies defaults, and validates a YAML config file.
func Load(path string, opts LoadOptions) (*Config, error) {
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

	if err := tmp.Chmod(0600); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("chmod temp config file: %w", err)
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
	if err := os.Chmod(tmpPath, 0600); err != nil {
		return fmt.Errorf("enforce 0600 on temp config file: %w", err)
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
	c.Server.TokenSHA256 = strings.ToLower(strings.TrimSpace(c.Server.TokenSHA256))

	if strings.TrimSpace(c.Agy.BinaryPath) == "" {
		c.Agy.BinaryPath = "agy"
	} else {
		c.Agy.BinaryPath = expandPath(c.Agy.BinaryPath)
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

	if !isValidSHA256Hex(c.Server.TokenSHA256) {
		return fmt.Errorf("%w: server.token_sha256 must be a 64-character hex SHA-256 digest (generate one with: agy-bridge token)", ErrInvalidConfig)
	}

	if isGeminiPath(c.Storage.DataDir) || isGeminiPath(c.Storage.UploadDir) || isGeminiPath(c.Agy.DefaultCwd) {
		return fmt.Errorf("%w: storage or default_cwd path must never reside under ~/.gemini", ErrForbiddenPath)
	}
	if c.Agy.DefaultCwd != "" && !filepath.IsAbs(c.Agy.DefaultCwd) {
		return fmt.Errorf("%w: agy.default_cwd must be an absolute path", ErrInvalidConfig)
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
		if isGeminiPath(p.Path) {
			return fmt.Errorf("%w: project %q cannot point into ~/.gemini", ErrForbiddenPath, p.ID)
		}
	}

	return nil
}

// ValidateListenAddress rejects empty or wildcard bind addresses (0.0.0.0, ::, :port)
// unless allowAllInterfaces is explicitly true.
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

	ip := net.ParseIP(host)
	if ip != nil && ip.IsUnspecified() {
		if !allowAllInterfaces {
			return fmt.Errorf("%w: %q", ErrAllInterfacesForbidden, listen)
		}
		return nil
	}

	if strings.EqualFold(host, "0.0.0.0") || host == "::" || host == "*" {
		if !allowAllInterfaces {
			return fmt.Errorf("%w: %q", ErrAllInterfacesForbidden, listen)
		}
	}

	return nil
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

// ProjectByPath matches a directory path against whitelisted projects, resolving symlinks when possible.
func (c *Config) ProjectByPath(dirPath string) (*ProjectConfig, bool) {
	if strings.TrimSpace(dirPath) == "" {
		return nil, false
	}
	target := resolveBestEffort(dirPath)
	for i := range c.Projects {
		projPath := resolveBestEffort(c.Projects[i].Path)
		if projPath == target {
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
	if strings.TrimSpace(dirPath) == "" {
		return false
	}
	return resolveBestEffort(dirPath) == resolveBestEffort(c.DefaultWorkspaceDir())
}

// ResolveAgyBinary locates the unmodified official `agy` executable, checking
// the configured path first, then PATH, then common user/system install locations
// such as ~/.local/bin/agy (which may be absent from non-login systemd PATH).
func ResolveAgyBinary(configured string) (string, error) {
	if configured != "" && configured != "agy" {
		expanded := expandPath(configured)
		if info, err := os.Stat(expanded); err == nil && !info.IsDir() {
			return expanded, nil
		}
		if lp, err := exec.LookPath(expanded); err == nil {
			return lp, nil
		}
		return "", fmt.Errorf("configured agy binary not found at %q", expanded)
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

func expandPath(p string) string {
	p = strings.TrimSpace(p)
	if p == "" {
		return ""
	}
	if p == "~" || strings.HasPrefix(p, "~/") {
		if home, err := os.UserHomeDir(); err == nil && home != "" {
			if p == "~" {
				return home
			}
			return filepath.Join(home, p[2:])
		}
	}
	return p
}

func resolveBestEffort(p string) string {
	cleaned := filepath.Clean(expandPath(p))
	if resolved, err := filepath.EvalSymlinks(cleaned); err == nil {
		return filepath.Clean(resolved)
	}
	return cleaned
}

func isGeminiPath(p string) bool {
	cleaned := filepath.Clean(expandPath(p))
	home, err := os.UserHomeDir()
	if err == nil && home != "" {
		geminiRoot := filepath.Join(filepath.Clean(home), ".gemini")
		if cleaned == geminiRoot || strings.HasPrefix(cleaned, geminiRoot+string(os.PathSeparator)) {
			return true
		}
		if resolved, err := filepath.EvalSymlinks(cleaned); err == nil {
			resolved = filepath.Clean(resolved)
			if resolved == geminiRoot || strings.HasPrefix(resolved, geminiRoot+string(os.PathSeparator)) {
				return true
			}
		}
	}
	return false
}
