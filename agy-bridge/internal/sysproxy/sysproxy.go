package sysproxy

import (
	"context"
	"errors"
	"fmt"
	"os"
	"runtime"
	"strings"
	"sync"
	"time"
)

const (
	ModeSystem = "system"
	ModeEnv    = "env"
	ModeManual = "manual"
	ModeDirect = "direct"

	// DefaultProbeURL is the official Antigravity Cloud Code endpoint used for Windows PAC/WPAD resolution.
	DefaultProbeURL = "https://daily-cloudcode-pa.googleapis.com"

	// DefaultWatchInterval is the default polling interval for system proxy changes.
	DefaultWatchInterval = 3 * time.Second
)

var ErrInvalidConfig = errors.New("invalid proxy configuration")

// Config mirrors the `proxy:` YAML section.
type Config struct {
	Mode          string `json:"mode" yaml:"mode,omitempty"`
	ManualURL     string `json:"manual_url,omitempty" yaml:"manual_url,omitempty"`
	ManualNoProxy string `json:"manual_no_proxy,omitempty" yaml:"manual_no_proxy,omitempty"`
}

// EffectiveProxy represents the resolved proxy endpoints injected into official `agy` subprocesses.
type EffectiveProxy struct {
	HTTPProxy  string `json:"http_proxy"`
	HTTPSProxy string `json:"https_proxy"`
	AllProxy   string `json:"all_proxy"`
	NoProxy    string `json:"no_proxy"`
	Source     string `json:"source"`
	Enabled    bool   `json:"enabled"`
	RawServer  string `json:"raw_server,omitempty"`
	AutoConfig string `json:"auto_config_url,omitempty"`
}

// PrimaryURL returns the primary proxy URL for display in desktop/mobile UIs.
func (e EffectiveProxy) PrimaryURL() string {
	if e.HTTPSProxy != "" {
		return e.HTTPSProxy
	}
	if e.HTTPProxy != "" {
		return e.HTTPProxy
	}
	return e.AllProxy
}

// Equal reports whether two EffectiveProxy values produce the same effective proxy behavior.
func (e EffectiveProxy) Equal(other EffectiveProxy) bool {
	return e.Enabled == other.Enabled &&
		e.HTTPProxy == other.HTTPProxy &&
		e.HTTPSProxy == other.HTTPSProxy &&
		e.AllProxy == other.AllProxy &&
		e.NoProxy == other.NoProxy &&
		e.Source == other.Source &&
		e.AutoConfig == other.AutoConfig
}

// Redacted returns a copy of EffectiveProxy with embedded URL passwords and sensitive query params masked.
func (e EffectiveProxy) Redacted() EffectiveProxy {
	e.HTTPProxy = RedactProxyURL(e.HTTPProxy)
	e.HTTPSProxy = RedactProxyURL(e.HTTPSProxy)
	e.AllProxy = RedactProxyURL(e.AllProxy)
	e.RawServer = RedactText(RedactProxyURL(e.RawServer))
	e.AutoConfig = RedactProxyURL(e.AutoConfig)
	return e
}

// Status is the JSON schema returned by /api/v1/system/proxy, /api/v1/info (.proxy),
// and WebSocket `proxy.updated` events.
type Status struct {
	Mode                 string `json:"mode"`
	Enabled              bool   `json:"enabled"`
	Source               string `json:"source"`
	HTTPProxy            string `json:"http_proxy"`
	HTTPSProxy           string `json:"https_proxy"`
	AllProxy             string `json:"all_proxy"`
	NoProxy              string `json:"no_proxy"`
	EffectiveURL         string `json:"effective_url"`
	ManualURL            string `json:"manual_url,omitempty"`
	ManualHasCredentials bool   `json:"manual_has_credentials"`
	ManualNoProxy        string `json:"manual_no_proxy,omitempty"`
	AutoConfigURL        string `json:"auto_config_url,omitempty"`
	ReloadPending        bool   `json:"reload_pending"`
	ActiveTurns          int    `json:"active_turns"`
	LastUpdatedAt        string `json:"last_updated_at"`
	LastReloadedAt       string `json:"last_reloaded_at,omitempty"`
	LastError            string `json:"last_error,omitempty"`
}

// Redacted returns a copy of Status with proxy/PAC credentials and sensitive query parameters masked.
func (s Status) Redacted() Status {
	s.HTTPProxy = RedactProxyURL(s.HTTPProxy)
	s.HTTPSProxy = RedactProxyURL(s.HTTPSProxy)
	s.AllProxy = RedactProxyURL(s.AllProxy)
	s.EffectiveURL = RedactProxyURL(s.EffectiveURL)
	s.ManualURL = RedactProxyURL(s.ManualURL)
	s.AutoConfigURL = RedactProxyURL(s.AutoConfigURL)
	s.LastError = RedactText(s.LastError)
	return s
}

// DefaultMode returns "system" on Windows and "env" on non-Windows platforms.
func DefaultMode() string {
	if runtime.GOOS == "windows" {
		return ModeSystem
	}
	return ModeEnv
}

// ValidateAndNormalizeConfig validates and normalizes a proxy Config.
func ValidateAndNormalizeConfig(cfg Config) (Config, error) {
	out := Config{
		Mode:          strings.ToLower(strings.TrimSpace(cfg.Mode)),
		ManualURL:     strings.TrimSpace(cfg.ManualURL),
		ManualNoProxy: strings.TrimSpace(cfg.ManualNoProxy),
	}
	if out.Mode == "" {
		out.Mode = DefaultMode()
	}
	switch out.Mode {
	case ModeSystem, ModeEnv, ModeDirect:
		if out.ManualURL != "" {
			if norm, err := NormalizeManualProxyURL(out.ManualURL); err == nil {
				out.ManualURL = norm
			}
		}
		return out, nil
	case ModeManual:
		if out.ManualURL == "" {
			return Config{}, fmt.Errorf("%w: manual_url is required when mode is manual", ErrInvalidConfig)
		}
		norm, err := NormalizeManualProxyURL(out.ManualURL)
		if err != nil {
			return Config{}, fmt.Errorf("%w: %v", ErrInvalidConfig, err)
		}
		out.ManualURL = norm
		return out, nil
	default:
		return Config{}, fmt.Errorf("%w: unsupported proxy mode %q (expected system|env|manual|direct)", ErrInvalidConfig, cfg.Mode)
	}
}

// ManagerOption customizes Manager (primarily for deterministic testing).
type ManagerOption func(*Manager)

// WithSystemDetector overrides platform system proxy detection.
func WithSystemDetector(fn func() (EffectiveProxy, error)) ManagerOption {
	return func(m *Manager) {
		if fn != nil {
			m.detectFn = fn
		}
	}
}

// WithEnvLookup overrides environment variable lookup used in "env" mode.
func WithEnvLookup(fn func(string) string) ManagerOption {
	return func(m *Manager) {
		if fn != nil {
			m.envLookup = fn
		}
	}
}

// Manager tracks proxy configuration, computes effective proxy settings, watches OS changes,
// and builds sanitized child-process environments for official `agy` invocations.
type Manager struct {
	updateMu      sync.Mutex
	mu            sync.RWMutex
	cfgEpoch      uint64
	cfg           Config
	effective     EffectiveProxy
	lastUpdatedAt time.Time
	lastError     string

	detectFn  func() (EffectiveProxy, error)
	envLookup func(string) string
	nowFn     func() time.Time
}

// NewManager creates a Manager and performs initial proxy resolution.
func NewManager(cfg Config, opts ...ManagerOption) (*Manager, error) {
	norm, err := ValidateAndNormalizeConfig(cfg)
	if err != nil {
		return nil, err
	}
	m := &Manager{
		cfg:       norm,
		detectFn:  detectSystemProxy,
		envLookup: os.Getenv,
		nowFn:     func() time.Time { return time.Now().UTC() },
	}
	for _, opt := range opts {
		if opt != nil {
			opt(m)
		}
	}
	m.Refresh()
	return m, nil
}

// Config returns a copy of the current proxy configuration.
func (m *Manager) Config() Config {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.cfg
}

// Effective returns the currently resolved EffectiveProxy.
func (m *Manager) Effective() EffectiveProxy {
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.effective
}

// Refresh re-evaluates the effective proxy and reports whether it changed.
// Results computed against a superseded configuration epoch are discarded.
func (m *Manager) Refresh() (EffectiveProxy, bool) {
	m.mu.RLock()
	epoch := m.cfgEpoch
	cfg := m.cfg
	detectFn := m.detectFn
	envLookup := m.envLookup
	nowFn := m.nowFn
	m.mu.RUnlock()

	eff, err := resolveEffective(cfg, detectFn, envLookup)

	m.mu.Lock()
	defer m.mu.Unlock()
	if m.cfgEpoch != epoch {
		return m.effective, false
	}
	if err != nil {
		m.lastError = RedactText(err.Error())
	} else {
		m.lastError = ""
	}
	changed := !m.effective.Equal(eff)
	if changed || m.lastUpdatedAt.IsZero() {
		m.effective = eff
		m.lastUpdatedAt = nowFn()
	}
	return m.effective, changed
}

// UpdateConfig validates and applies a new proxy configuration, recomputing the effective proxy.
func (m *Manager) UpdateConfig(cfg Config) (EffectiveProxy, bool, error) {
	norm, err := ValidateAndNormalizeConfig(cfg)
	if err != nil {
		return EffectiveProxy{}, false, err
	}

	m.updateMu.Lock()
	defer m.updateMu.Unlock()

	m.mu.Lock()
	m.cfgEpoch++
	prev := m.effective
	prevMode := m.cfg.Mode
	m.cfg = norm
	detectFn := m.detectFn
	envLookup := m.envLookup
	nowFn := m.nowFn
	m.mu.Unlock()

	eff, derr := resolveEffective(norm, detectFn, envLookup)

	m.mu.Lock()
	defer m.mu.Unlock()
	m.effective = eff
	if derr != nil {
		m.lastError = RedactText(derr.Error())
	} else {
		m.lastError = ""
	}
	changed := !prev.Equal(eff) || prevMode != norm.Mode
	if changed || m.lastUpdatedAt.IsZero() {
		m.lastUpdatedAt = nowFn()
	}
	return eff, changed, nil
}

// ChildEnv builds an environment slice suitable for exec.Cmd.Env that injects (or strips in direct mode)
// effective proxy settings into official `agy` subprocesses.
func (m *Manager) ChildEnv(baseEnv, extraEnv []string) []string {
	m.mu.RLock()
	eff := m.effective
	mode := m.cfg.Mode
	m.mu.RUnlock()
	return BuildChildEnv(baseEnv, extraEnv, eff, mode)
}

// Status constructs a JSON-ready Status view combining manager state with server lifecycle state.
func (m *Manager) Status(reloadPending bool, activeTurns int, lastReloadedAt time.Time) Status {
	m.mu.RLock()
	cfg := m.cfg
	eff := m.effective
	updated := m.lastUpdatedAt
	lastErr := m.lastError
	m.mu.RUnlock()

	st := Status{
		Mode:                 cfg.Mode,
		Enabled:              eff.Enabled,
		Source:               eff.Source,
		HTTPProxy:            eff.HTTPProxy,
		HTTPSProxy:           eff.HTTPSProxy,
		AllProxy:             eff.AllProxy,
		NoProxy:              eff.NoProxy,
		EffectiveURL:         eff.PrimaryURL(),
		ManualURL:            cfg.ManualURL,
		ManualHasCredentials: URLHasCredentials(cfg.ManualURL),
		ManualNoProxy:        cfg.ManualNoProxy,
		AutoConfigURL:        eff.AutoConfig,
		ReloadPending:        reloadPending,
		ActiveTurns:          activeTurns,
		LastError:            lastErr,
	}
	if !updated.IsZero() {
		st.LastUpdatedAt = updated.UTC().Format(time.RFC3339)
	}
	if !lastReloadedAt.IsZero() {
		st.LastReloadedAt = lastReloadedAt.UTC().Format(time.RFC3339)
	}
	return st.Redacted()
}

// Watch periodically re-checks system proxy state until ctx is cancelled,
// invoking onChange whenever the effective proxy changes.
func (m *Manager) Watch(ctx context.Context, interval time.Duration, onChange func(EffectiveProxy)) {
	if interval <= 0 {
		interval = DefaultWatchInterval
	}
	ticker := time.NewTicker(interval)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			m.mu.RLock()
			mode := m.cfg.Mode
			m.mu.RUnlock()
			if mode != ModeSystem && mode != ModeEnv {
				continue
			}
			eff, changed := m.Refresh()
			if changed && onChange != nil {
				onChange(eff)
			}
		}
	}
}

func resolveEffective(cfg Config, detectFn func() (EffectiveProxy, error), envLookup func(string) string) (EffectiveProxy, error) {
	switch cfg.Mode {
	case ModeDirect:
		return EffectiveProxy{
			Source:  "direct",
			Enabled: false,
		}, nil

	case ModeManual:
		norm, err := NormalizeManualProxyURL(cfg.ManualURL)
		if err != nil {
			return EffectiveProxy{Source: "manual", Enabled: false}, err
		}
		return EffectiveProxy{
			HTTPProxy:  norm,
			HTTPSProxy: norm,
			AllProxy:   norm,
			NoProxy:    ParseWinINETProxyOverride(cfg.ManualNoProxy),
			Source:     "manual",
			Enabled:    true,
			RawServer:  cfg.ManualURL,
		}, nil

	case ModeEnv:
		return detectEnvProxy(envLookup), nil

	default: // ModeSystem
		if detectFn != nil {
			return detectFn()
		}
		return detectEnvProxy(envLookup), nil
	}
}

func detectEnvProxy(lookup func(string) string) EffectiveProxy {
	if lookup == nil {
		lookup = os.Getenv
	}
	first := func(keys ...string) string {
		for _, k := range keys {
			if v := strings.TrimSpace(lookup(k)); v != "" {
				return v
			}
		}
		return ""
	}
	httpP := first("HTTP_PROXY", "http_proxy")
	httpsP := first("HTTPS_PROXY", "https_proxy")
	allP := first("ALL_PROXY", "all_proxy")
	noP := first("NO_PROXY", "no_proxy")

	enabled := httpP != "" || httpsP != "" || allP != ""
	src := "none"
	if enabled {
		src = "env"
		noP = ParseWinINETProxyOverride(noP)
	}
	return EffectiveProxy{
		HTTPProxy:  httpP,
		HTTPSProxy: httpsP,
		AllProxy:   allP,
		NoProxy:    noP,
		Source:     src,
		Enabled:    enabled,
	}
}
