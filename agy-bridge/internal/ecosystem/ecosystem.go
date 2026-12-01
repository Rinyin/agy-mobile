package ecosystem

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"net/url"
	"os/exec"
	"sort"
	"strings"
	"time"
)

const (
	defaultCmdTimeout     = 20 * time.Second
	defaultInstallTimeout = 90 * time.Second
	maxOutputBytes        = 1 << 20 // 1 MiB cap per stream
)

// ErrInvalidInput indicates a rejected user-supplied identifier or parameter (e.g. flag injection).
var ErrInvalidInput = errors.New("invalid ecosystem input")

// MCPServer represents one configured MCP server returned by `agy mcp list`.
type MCPServer struct {
	Name         string `json:"name"`
	Transport    string `json:"transport"`
	CommandOrURL string `json:"command_or_url"`
	Enabled      bool   `json:"enabled"`
	Status       string `json:"status"`
	RawLine      string `json:"raw_line"`
}

// MCPListResponse is the JSON schema for GET /api/v1/ecosystem/mcp.
type MCPListResponse struct {
	Available         bool        `json:"available"`
	Servers           []MCPServer `json:"servers"`
	RawOutput         string      `json:"raw_output"`
	UnavailableReason string      `json:"unavailable_reason,omitempty"`
}

// AddMCPRequest is the JSON request body for POST /api/v1/ecosystem/mcp.
type AddMCPRequest struct {
	Name      string            `json:"name"`
	Transport string            `json:"transport"`
	Command   string            `json:"command"`
	Args      []string          `json:"args"`
	URL       string            `json:"url"`
	Env       map[string]string `json:"env"`
	Headers   map[string]string `json:"headers"`
}

// PluginItem represents one installed plugin returned by `agy plugin list --json`.
// NOTE: Strictly omits any local filesystem `path` under ~/.gemini for ToS compliance.
type PluginItem struct {
	Name        string `json:"name"`
	Version     string `json:"version"`
	Description string `json:"description"`
	Enabled     bool   `json:"enabled"`
	Marketplace string `json:"marketplace"`
	Source      string `json:"source"`
}

// PluginListResponse is the JSON schema for GET /api/v1/ecosystem/plugins.
type PluginListResponse struct {
	Available         bool         `json:"available"`
	Plugins           []PluginItem `json:"plugins"`
	UnavailableReason string       `json:"unavailable_reason,omitempty"`
}

// AgentItem represents one official agent returned by `agy agents`.
type AgentItem struct {
	Name        string `json:"name"`
	Description string `json:"description"`
	Source      string `json:"source"`
}

// AgentListResponse is the JSON schema for GET /api/v1/ecosystem/agents.
type AgentListResponse struct {
	Available         bool        `json:"available"`
	Agents            []AgentItem `json:"agents"`
	RawOutput         string      `json:"raw_output"`
	UnavailableReason string      `json:"unavailable_reason,omitempty"`
}

// CommandRunner executes an official `agy` CLI subcommand and returns stdout, stderr, exit code, and error.
type CommandRunner func(ctx context.Context, args []string) (stdout, stderr []byte, exitCode int, err error)

// Service wraps official unmodified `agy mcp`, `agy plugin`, and `agy agents` CLI subcommands
// with strict input sanitization, bounded timeouts, non-interactive stdin, and proxy env injection.
type Service struct {
	binPath        string
	envFn          func() []string
	cmdTimeout     time.Duration
	installTimeout time.Duration
	runner         CommandRunner // Optional seam for deterministic unit tests
}

// NewService creates a new official Antigravity ecosystem CLI wrapper.
func NewService(binPath string, envFn func() []string) *Service {
	if strings.TrimSpace(binPath) == "" {
		binPath = "agy"
	}
	return &Service{
		binPath:        binPath,
		envFn:          envFn,
		cmdTimeout:     defaultCmdTimeout,
		installTimeout: defaultInstallTimeout,
	}
}

// SetRunner overrides command execution for deterministic unit tests.
func (s *Service) SetRunner(r CommandRunner) {
	s.runner = r
}

// ListMCP runs `agy mcp list` and returns parsed MCP server metadata.
func (s *Service) ListMCP(ctx context.Context) MCPListResponse {
	stdout, stderr, exitCode, err := s.execCLI(ctx, s.cmdTimeout, "mcp", "list")
	rawOut := strings.TrimSpace(string(stdout))
	if err != nil {
		reason := firstNonEmpty(strings.TrimSpace(string(stderr)), rawOut, err.Error())
		return MCPListResponse{
			Available:         false,
			Servers:           []MCPServer{},
			RawOutput:         rawOut,
			UnavailableReason: fmt.Sprintf("agy mcp list failed (exit %d): %s", exitCode, truncateText(reason, 400)),
		}
	}
	servers := ParseMCPList(string(stdout))
	return MCPListResponse{
		Available: true,
		Servers:   servers,
		RawOutput: rawOut,
	}
}

// AddMCP validates req and executes `agy mcp add [flags] <name> ...`.
func (s *Service) AddMCP(ctx context.Context, req AddMCPRequest) (string, error) {
	args, err := BuildAddMCPArgs(req)
	if err != nil {
		return "", err
	}
	stdout, stderr, exitCode, runErr := s.execCLI(ctx, s.cmdTimeout, args...)
	if runErr != nil {
		detail := firstNonEmpty(strings.TrimSpace(string(stderr)), strings.TrimSpace(string(stdout)), runErr.Error())
		return "", fmt.Errorf("agy mcp add failed (exit %d): %s", exitCode, truncateText(detail, 400))
	}
	return strings.TrimSpace(string(stdout)), nil
}

// EnableMCP executes `agy mcp enable <name>`.
func (s *Service) EnableMCP(ctx context.Context, name string) error {
	clean, err := ValidateMCPName(name)
	if err != nil {
		return err
	}
	stdout, stderr, exitCode, runErr := s.execCLI(ctx, s.cmdTimeout, "mcp", "enable", clean)
	if runErr != nil {
		detail := firstNonEmpty(strings.TrimSpace(string(stderr)), strings.TrimSpace(string(stdout)), runErr.Error())
		return fmt.Errorf("agy mcp enable failed (exit %d): %s", exitCode, truncateText(detail, 400))
	}
	return nil
}

// DisableMCP executes `agy mcp disable <name>`.
func (s *Service) DisableMCP(ctx context.Context, name string) error {
	clean, err := ValidateMCPName(name)
	if err != nil {
		return err
	}
	stdout, stderr, exitCode, runErr := s.execCLI(ctx, s.cmdTimeout, "mcp", "disable", clean)
	if runErr != nil {
		detail := firstNonEmpty(strings.TrimSpace(string(stderr)), strings.TrimSpace(string(stdout)), runErr.Error())
		return fmt.Errorf("agy mcp disable failed (exit %d): %s", exitCode, truncateText(detail, 400))
	}
	return nil
}

// RemoveMCP executes `agy mcp remove <name>`.
func (s *Service) RemoveMCP(ctx context.Context, name string) error {
	clean, err := ValidateMCPName(name)
	if err != nil {
		return err
	}
	stdout, stderr, exitCode, runErr := s.execCLI(ctx, s.cmdTimeout, "mcp", "remove", clean)
	if runErr != nil {
		detail := firstNonEmpty(strings.TrimSpace(string(stderr)), strings.TrimSpace(string(stdout)), runErr.Error())
		return fmt.Errorf("agy mcp remove failed (exit %d): %s", exitCode, truncateText(detail, 400))
	}
	return nil
}

// ListPlugins runs `agy plugin list --json` and returns normalized plugin entries.
func (s *Service) ListPlugins(ctx context.Context) PluginListResponse {
	stdout, stderr, exitCode, err := s.execCLI(ctx, s.cmdTimeout, "plugin", "list", "--json")
	if err != nil {
		reason := firstNonEmpty(strings.TrimSpace(string(stderr)), strings.TrimSpace(string(stdout)), err.Error())
		return PluginListResponse{
			Available:         false,
			Plugins:           []PluginItem{},
			UnavailableReason: fmt.Sprintf("agy plugin list failed (exit %d): %s", exitCode, truncateText(reason, 400)),
		}
	}
	plugins, perr := ParsePluginListJSON(stdout)
	if perr != nil {
		return PluginListResponse{
			Available:         false,
			Plugins:           []PluginItem{},
			UnavailableReason: fmt.Sprintf("parse agy plugin list output: %v", perr),
		}
	}
	return PluginListResponse{
		Available: true,
		Plugins:   plugins,
	}
}

// InstallPlugin executes `agy plugin install <target>`.
func (s *Service) InstallPlugin(ctx context.Context, target string) (string, error) {
	clean, err := ValidatePluginTarget(target)
	if err != nil {
		return "", err
	}
	stdout, stderr, exitCode, runErr := s.execCLI(ctx, s.installTimeout, "plugin", "install", clean)
	if runErr != nil {
		detail := firstNonEmpty(strings.TrimSpace(string(stderr)), strings.TrimSpace(string(stdout)), runErr.Error())
		return "", fmt.Errorf("agy plugin install failed (exit %d): %s", exitCode, truncateText(detail, 400))
	}
	return strings.TrimSpace(string(stdout)), nil
}

// EnablePlugin executes `agy plugin enable <name>`.
func (s *Service) EnablePlugin(ctx context.Context, name string) error {
	clean, err := ValidatePluginName(name)
	if err != nil {
		return err
	}
	stdout, stderr, exitCode, runErr := s.execCLI(ctx, s.cmdTimeout, "plugin", "enable", clean)
	if runErr != nil {
		detail := firstNonEmpty(strings.TrimSpace(string(stderr)), strings.TrimSpace(string(stdout)), runErr.Error())
		return fmt.Errorf("agy plugin enable failed (exit %d): %s", exitCode, truncateText(detail, 400))
	}
	return nil
}

// DisablePlugin executes `agy plugin disable <name>`.
func (s *Service) DisablePlugin(ctx context.Context, name string) error {
	clean, err := ValidatePluginName(name)
	if err != nil {
		return err
	}
	stdout, stderr, exitCode, runErr := s.execCLI(ctx, s.cmdTimeout, "plugin", "disable", clean)
	if runErr != nil {
		detail := firstNonEmpty(strings.TrimSpace(string(stderr)), strings.TrimSpace(string(stdout)), runErr.Error())
		return fmt.Errorf("agy plugin disable failed (exit %d): %s", exitCode, truncateText(detail, 400))
	}
	return nil
}

// UninstallPlugin executes `agy plugin uninstall <name>`.
func (s *Service) UninstallPlugin(ctx context.Context, name string) error {
	clean, err := ValidatePluginName(name)
	if err != nil {
		return err
	}
	stdout, stderr, exitCode, runErr := s.execCLI(ctx, s.cmdTimeout, "plugin", "uninstall", clean)
	if runErr != nil {
		detail := firstNonEmpty(strings.TrimSpace(string(stderr)), strings.TrimSpace(string(stdout)), runErr.Error())
		return fmt.Errorf("agy plugin uninstall failed (exit %d): %s", exitCode, truncateText(detail, 400))
	}
	return nil
}

// ListAgents runs `agy agents` and returns normalized agent definitions.
func (s *Service) ListAgents(ctx context.Context) AgentListResponse {
	stdout, stderr, exitCode, err := s.execCLI(ctx, s.cmdTimeout, "agents")
	rawOut := strings.TrimSpace(string(stdout))
	if err != nil {
		reason := firstNonEmpty(strings.TrimSpace(string(stderr)), rawOut, err.Error())
		return AgentListResponse{
			Available:         false,
			Agents:            []AgentItem{},
			RawOutput:         rawOut,
			UnavailableReason: fmt.Sprintf("agy agents failed (exit %d): %s", exitCode, truncateText(reason, 400)),
		}
	}
	agents := ParseAgentsList(string(stdout))
	return AgentListResponse{
		Available: true,
		Agents:    agents,
		RawOutput: rawOut,
	}
}

func (s *Service) execCLI(ctx context.Context, timeout time.Duration, args ...string) (stdout, stderr []byte, exitCode int, err error) {
	if ctx == nil {
		ctx = context.Background()
	}
	runCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	if s.runner != nil {
		return s.runner(runCtx, args)
	}

	cmd := exec.CommandContext(runCtx, s.binPath, args...)
	// Guaranteed non-interactive execution.
	cmd.Stdin = nil
	if s.envFn != nil {
		if env := s.envFn(); env != nil {
			cmd.Env = env
		}
	}

	var outBuf, errBuf limitedBuffer
	outBuf.limit = maxOutputBytes
	errBuf.limit = maxOutputBytes
	cmd.Stdout = &outBuf
	cmd.Stderr = &errBuf

	runErr := cmd.Run()
	if runErr != nil {
		var exitErr *exec.ExitError
		if errors.As(runErr, &exitErr) {
			return outBuf.Bytes(), errBuf.Bytes(), exitErr.ExitCode(), runErr
		}
		return outBuf.Bytes(), errBuf.Bytes(), -1, runErr
	}
	return outBuf.Bytes(), errBuf.Bytes(), 0, nil
}

// --- Input validation & safe argument building ---

// ValidateMCPName ensures an MCP server identifier is safe and cannot trigger CLI flag injection.
func ValidateMCPName(name string) (string, error) {
	clean := strings.TrimSpace(name)
	if clean == "" {
		return "", fmt.Errorf("%w: MCP server name is required", ErrInvalidInput)
	}
	if len(clean) > 128 {
		return "", fmt.Errorf("%w: MCP server name exceeds 128 characters", ErrInvalidInput)
	}
	if strings.HasPrefix(clean, "-") {
		return "", fmt.Errorf("%w: MCP server name must not start with '-'", ErrInvalidInput)
	}
	for i, r := range clean {
		if isControlRune(r) || r == ' ' || r == '\t' || r == '/' || r == '\\' {
			return "", fmt.Errorf("%w: MCP server name contains forbidden character", ErrInvalidInput)
		}
		ok := (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') ||
			(i > 0 && (r == '-' || r == '_' || r == '.' || r == '@'))
		if !ok {
			return "", fmt.Errorf("%w: MCP server name %q contains unsupported characters", ErrInvalidInput, clean)
		}
	}
	return clean, nil
}

// ValidatePluginName ensures a plugin name is safe and cannot trigger CLI flag injection.
func ValidatePluginName(name string) (string, error) {
	return validatePluginIdentifier(name, "plugin name")
}

// ValidatePluginTarget ensures an `agy plugin install <target>` argument is safe.
func ValidatePluginTarget(target string) (string, error) {
	return validatePluginIdentifier(target, "plugin target")
}

func validatePluginIdentifier(raw, label string) (string, error) {
	clean := strings.TrimSpace(raw)
	if clean == "" {
		return "", fmt.Errorf("%w: %s is required", ErrInvalidInput, label)
	}
	if len(clean) > 160 {
		return "", fmt.Errorf("%w: %s exceeds 160 characters", ErrInvalidInput, label)
	}
	if strings.HasPrefix(clean, "-") {
		return "", fmt.Errorf("%w: %s must not start with '-'", ErrInvalidInput, label)
	}
	if strings.Contains(clean, "..") || strings.Contains(strings.ToLower(clean), ".gemini") {
		return "", fmt.Errorf("%w: %s contains forbidden path sequence", ErrInvalidInput, label)
	}
	for _, r := range clean {
		if isControlRune(r) || r == ' ' || r == '\t' || r == '\\' {
			return "", fmt.Errorf("%w: %s contains forbidden character", ErrInvalidInput, label)
		}
		ok := (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') ||
			r == '-' || r == '_' || r == '.' || r == '@' || r == '/' || r == ':'
		if !ok {
			return "", fmt.Errorf("%w: %s %q contains unsupported characters", ErrInvalidInput, label, clean)
		}
	}
	return clean, nil
}

// BuildAddMCPArgs validates AddMCPRequest and returns exact `agy mcp add` argv tokens
// (flags placed strictly before `<name>`, and `--` before stdio command/args per `agy mcp add --help`).
func BuildAddMCPArgs(req AddMCPRequest) ([]string, error) {
	name, err := ValidateMCPName(req.Name)
	if err != nil {
		return nil, err
	}

	transport := strings.ToLower(strings.TrimSpace(req.Transport))
	if transport == "" {
		if strings.TrimSpace(req.URL) != "" && strings.TrimSpace(req.Command) == "" {
			transport = "http"
		} else {
			transport = "stdio"
		}
	}
	if transport == "sse" {
		// Official `agy mcp add --type` supports 'stdio' or 'http'.
		transport = "http"
	}
	if transport != "stdio" && transport != "http" {
		return nil, fmt.Errorf("%w: unsupported MCP transport %q (expected stdio or http)", ErrInvalidInput, req.Transport)
	}

	argv := []string{"mcp", "add", "--type", transport}

	// Deterministic sorted --env flags BEFORE <name>.
	if len(req.Env) > 0 {
		keys := make([]string, 0, len(req.Env))
		for k := range req.Env {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			ck := strings.TrimSpace(k)
			if !isValidEnvVarName(ck) {
				return nil, fmt.Errorf("%w: invalid env variable name %q", ErrInvalidInput, k)
			}
			v := req.Env[k]
			if hasControlChars(v) {
				return nil, fmt.Errorf("%w: env value for %q contains control characters", ErrInvalidInput, ck)
			}
			argv = append(argv, "--env", ck+"="+v)
		}
	}

	// Deterministic sorted --header flags BEFORE <name>.
	if len(req.Headers) > 0 {
		keys := make([]string, 0, len(req.Headers))
		for k := range req.Headers {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			ck := strings.TrimSpace(k)
			if ck == "" || strings.ContainsAny(ck, ": \t\r\n\x00") || hasControlChars(ck) {
				return nil, fmt.Errorf("%w: invalid HTTP header name %q", ErrInvalidInput, k)
			}
			v := strings.TrimSpace(req.Headers[k])
			if hasControlChars(v) {
				return nil, fmt.Errorf("%w: HTTP header value for %q contains control characters", ErrInvalidInput, ck)
			}
			argv = append(argv, "--header", ck+": "+v)
		}
	}

	argv = append(argv, name)

	if transport == "http" {
		rawURL := strings.TrimSpace(req.URL)
		if rawURL == "" {
			return nil, fmt.Errorf("%w: url is required for http MCP server", ErrInvalidInput)
		}
		if hasControlChars(rawURL) || strings.HasPrefix(rawURL, "-") {
			return nil, fmt.Errorf("%w: invalid MCP server url", ErrInvalidInput)
		}
		parsed, uerr := url.Parse(rawURL)
		if uerr != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" {
			return nil, fmt.Errorf("%w: MCP url must be a valid http:// or https:// URL", ErrInvalidInput)
		}
		argv = append(argv, rawURL)
		return argv, nil
	}

	// stdio transport
	command := strings.TrimSpace(req.Command)
	if command == "" {
		return nil, fmt.Errorf("%w: command is required for stdio MCP server", ErrInvalidInput)
	}
	if hasControlChars(command) || strings.HasPrefix(command, "-") {
		return nil, fmt.Errorf("%w: invalid stdio command", ErrInvalidInput)
	}
	for _, a := range req.Args {
		if hasControlChars(a) {
			return nil, fmt.Errorf("%w: stdio arg contains control characters", ErrInvalidInput)
		}
	}
	// Official `agy mcp add --help` recommends `--` before the command so args starting with '-'
	// (e.g. `npx -y ...`) are passed directly to the stdio command instead of parsed as `agy` flags.
	argv = append(argv, "--", command)
	argv = append(argv, req.Args...)
	return argv, nil
}

func isControlRune(r rune) bool {
	return r < 0x20 || r == 0x7f
}

func hasControlChars(s string) bool {
	for _, r := range s {
		if isControlRune(r) {
			return true
		}
	}
	return false
}

func isValidEnvVarName(k string) bool {
	if k == "" || len(k) > 128 {
		return false
	}
	for i, r := range k {
		isLetter := (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || r == '_'
		isDigit := r >= '0' && r <= '9'
		if i == 0 && !isLetter {
			return false
		}
		if !isLetter && !isDigit {
			return false
		}
	}
	return true
}

func firstNonEmpty(values ...string) string {
	for _, v := range values {
		if t := strings.TrimSpace(v); t != "" {
			return t
		}
	}
	return ""
}

func truncateText(s string, maxRunes int) string {
	s = strings.TrimSpace(s)
	runes := []rune(s)
	if len(runes) <= maxRunes {
		return s
	}
	if maxRunes <= 3 {
		return string(runes[:maxRunes])
	}
	return string(runes[:maxRunes-3]) + "..."
}

type limitedBuffer struct {
	buf   bytes.Buffer
	limit int
}

func (b *limitedBuffer) Write(p []byte) (int, error) {
	if b.limit > 0 {
		rem := b.limit - b.buf.Len()
		if rem > 0 {
			if len(p) <= rem {
				_, _ = b.buf.Write(p)
			} else {
				_, _ = b.buf.Write(p[:rem])
			}
		}
	} else {
		_, _ = b.buf.Write(p)
	}
	return len(p), nil
}

func (b *limitedBuffer) Bytes() []byte {
	return b.buf.Bytes()
}
