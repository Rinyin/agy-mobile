package sysproxy

import (
	"fmt"
	"net/url"
	"os"
	"strings"
)

var defaultNoProxyEntries = []string{
	"localhost",
	"127.0.0.1",
	"::1",
	"10.0.0.0/8",
	"172.16.0.0/12",
	"192.168.0.0/16",
	"100.64.0.0/10",
	"*.local",
}

// ParseWinINETProxyServer parses Windows Internet Settings `ProxyServer` values.
// Supports both unified values (e.g. "127.0.0.1:7897", "http://127.0.0.1:7897", "socks5://127.0.0.1:1080")
// and per-protocol mappings (e.g. "http=127.0.0.1:7890;https=127.0.0.1:7891;socks=127.0.0.1:7892").
func ParseWinINETProxyServer(raw string) (httpProxy, httpsProxy, allProxy string) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", "", ""
	}

	if !strings.Contains(s, "=") {
		u := ensureProxyScheme(s, "http")
		return u, u, u
	}

	for _, part := range strings.Split(s, ";") {
		part = strings.TrimSpace(part)
		if part == "" {
			continue
		}
		k, v, ok := strings.Cut(part, "=")
		if !ok {
			continue
		}
		k = strings.ToLower(strings.TrimSpace(k))
		v = strings.TrimSpace(v)
		if v == "" {
			continue
		}
		switch k {
		case "http":
			httpProxy = ensureProxyScheme(v, "http")
		case "https":
			httpsProxy = ensureProxyScheme(v, "http")
		case "socks", "socks5", "socks5h":
			allProxy = ensureProxyScheme(v, "socks5")
		case "socks4":
			allProxy = ensureProxyScheme(v, "socks4")
		}
	}

	// If only a SOCKS proxy was configured, populate HTTP/HTTPS too so clients
	// that ignore ALL_PROXY still tunnel traffic cleanly.
	if allProxy != "" && httpProxy == "" && httpsProxy == "" {
		httpProxy = allProxy
		httpsProxy = allProxy
	}
	return httpProxy, httpsProxy, allProxy
}

// ParseWinHTTPProxyString parses proxy strings returned by WinHttpGetProxyForUrl
// (e.g. "PROXY 127.0.0.1:7897; DIRECT", "HTTPS proxy.local:443", "SOCKS5 127.0.0.1:1080", "127.0.0.1:7897", "DIRECT").
func ParseWinHTTPProxyString(raw string) (httpProxy, httpsProxy, allProxy string) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", "", ""
	}
	if strings.Contains(s, "=") {
		return ParseWinINETProxyServer(s)
	}

	for _, entry := range strings.Split(s, ";") {
		entry = strings.TrimSpace(entry)
		if entry == "" {
			continue
		}
		fields := strings.Fields(entry)
		if len(fields) == 0 {
			continue
		}
		head := strings.ToUpper(fields[0])
		if head == "DIRECT" {
			// If DIRECT appears before any proxy, respect DIRECT.
			if httpProxy == "" && httpsProxy == "" && allProxy == "" {
				return "", "", ""
			}
			continue
		}

		if len(fields) >= 2 {
			target := strings.TrimSpace(fields[1])
			switch head {
			case "PROXY", "HTTP":
				u := ensureProxyScheme(target, "http")
				return u, u, u
			case "HTTPS":
				u := ensureProxyScheme(target, "https")
				return u, u, u
			case "SOCKS", "SOCKS5", "SOCKS5H":
				u := ensureProxyScheme(target, "socks5")
				return u, u, u
			case "SOCKS4":
				u := ensureProxyScheme(target, "socks4")
				return u, u, u
			}
		}

		// Bare host:port returned directly by WinHTTP.
		u := ensureProxyScheme(fields[0], "http")
		return u, u, u
	}

	return httpProxy, httpsProxy, allProxy
}

// ParseWinINETProxyOverride converts a Windows ProxyOverride (or comma-separated NO_PROXY)
// list into a deduplicated comma-separated NO_PROXY string, converting `<local>` and
// ALWAYS guaranteeing loopback, RFC1918 LAN, Tailscale CGNAT, and `*.local` are bypassed
// so local and private-network remote-control traffic never routes through an upstream proxy.
func ParseWinINETProxyOverride(raw string) string {
	seen := make(map[string]struct{})
	result := make([]string, 0, 12)
	add := func(item string) {
		item = strings.TrimSpace(item)
		if item == "" {
			return
		}
		key := strings.ToLower(item)
		if _, dup := seen[key]; dup {
			return
		}
		seen[key] = struct{}{}
		result = append(result, item)
	}

	normalized := strings.ReplaceAll(raw, ";", ",")
	for _, token := range strings.Split(normalized, ",") {
		t := strings.TrimSpace(token)
		if t == "" {
			continue
		}
		if strings.EqualFold(t, "<local>") {
			for _, lb := range defaultNoProxyEntries {
				add(lb)
			}
			continue
		}
		add(t)
	}

	for _, lb := range defaultNoProxyEntries {
		add(lb)
	}
	return strings.Join(result, ",")
}

// NormalizeManualProxyURL validates and normalizes a user-supplied manual proxy URL.
func NormalizeManualProxyURL(raw string) (string, error) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", fmt.Errorf("proxy URL must not be empty")
	}
	if strings.ContainsAny(s, "\r\n\x00") {
		return "", fmt.Errorf("proxy URL contains invalid control characters")
	}
	if !strings.Contains(s, "://") {
		s = "http://" + s
	}
	u, err := url.Parse(s)
	if err != nil {
		return "", fmt.Errorf("invalid proxy URL %q: %w", raw, err)
	}
	scheme := strings.ToLower(u.Scheme)
	switch scheme {
	case "http", "https", "socks5", "socks5h", "socks4":
	case "socks":
		u.Scheme = "socks5"
	default:
		return "", fmt.Errorf("unsupported proxy scheme %q (expected http, https, socks5, socks5h, or socks4)", u.Scheme)
	}
	if u.Host == "" {
		return "", fmt.Errorf("proxy URL %q is missing host", raw)
	}
	return u.String(), nil
}

// BuildChildEnv constructs the environment variable list for official `agy` child processes.
//   - In "direct" mode: strips all HTTP_PROXY/HTTPS_PROXY/ALL_PROXY/NO_PROXY (both cases).
//   - When eff.Enabled is true: injects BOTH lowercase and uppercase proxy variables (lowercase first,
//     uppercase second so Unix receives all 8 and Windows case-insensitive dedup keeps canonical uppercase).
//   - In "system" mode when disabled: strips stale inherited proxy vars from baseEnv while preserving extraEnv.
func BuildChildEnv(baseEnv, extraEnv []string, eff EffectiveProxy, mode string) []string {
	if baseEnv == nil {
		baseEnv = os.Environ()
	}

	stripBaseProxy := mode == ModeDirect || mode == ModeManual || mode == ModeSystem || eff.Enabled

	out := make([]string, 0, len(baseEnv)+len(extraEnv)+8)
	for _, kv := range baseEnv {
		if stripBaseProxy && isProxyEnvKV(kv) {
			continue
		}
		out = append(out, kv)
	}

	// Apply user-configured extraEnv (unless direct/manual/active effective proxy overrides proxy keys).
	for _, kv := range extraEnv {
		if isProxyEnvKV(kv) && (mode == ModeDirect || mode == ModeManual || eff.Enabled) {
			continue
		}
		out = append(out, kv)
	}

	if mode == ModeDirect || !eff.Enabled {
		return out
	}

	noProxy := ParseWinINETProxyOverride(eff.NoProxy)

	// Append lowercase first, then uppercase (on Unix both cases exist; on Windows os/exec
	// deduplicates case-insensitively keeping the canonical uppercase key name).
	if eff.HTTPProxy != "" {
		out = append(out, "http_proxy="+eff.HTTPProxy)
	}
	if eff.HTTPSProxy != "" {
		out = append(out, "https_proxy="+eff.HTTPSProxy)
	}
	if eff.AllProxy != "" {
		out = append(out, "all_proxy="+eff.AllProxy)
	}
	if noProxy != "" {
		out = append(out, "no_proxy="+noProxy)
	}

	if eff.HTTPProxy != "" {
		out = append(out, "HTTP_PROXY="+eff.HTTPProxy)
	}
	if eff.HTTPSProxy != "" {
		out = append(out, "HTTPS_PROXY="+eff.HTTPSProxy)
	}
	if eff.AllProxy != "" {
		out = append(out, "ALL_PROXY="+eff.AllProxy)
	}
	if noProxy != "" {
		out = append(out, "NO_PROXY="+noProxy)
	}

	return out
}

func isProxyEnvKV(kv string) bool {
	k, _, ok := strings.Cut(kv, "=")
	if !ok {
		return false
	}
	switch strings.ToLower(strings.TrimSpace(k)) {
	case "http_proxy", "https_proxy", "all_proxy", "no_proxy":
		return true
	default:
		return false
	}
}

func ensureProxyScheme(val, defaultScheme string) string {
	v := strings.TrimSpace(val)
	if v == "" {
		return ""
	}
	if strings.Contains(v, "://") {
		if strings.HasPrefix(strings.ToLower(v), "socks://") {
			return "socks5://" + v[len("socks://"):]
		}
		return v
	}
	return defaultScheme + "://" + v
}
