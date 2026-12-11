package sysproxy

import (
	"fmt"
	"net/url"
	"os"
	"regexp"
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
		return "", fmt.Errorf("invalid proxy URL %q: %s", RedactProxyURL(raw), RedactText(err.Error()))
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
		return "", fmt.Errorf("proxy URL %q is missing host", RedactProxyURL(raw))
	}
	return u.String(), nil
}

const redactedSecretSentinel = "***"

var sensitiveProxyQueryKeys = map[string]struct{}{
	"token":     {},
	"key":       {},
	"password":  {},
	"pass":      {},
	"auth":      {},
	"secret":    {},
	"sig":       {},
	"signature": {},
}

var proxyURLSchemes = []string{"https://", "http://", "socks5h://", "socks5://", "socks4://", "socks://"}

// RedactProxyURL masks embedded userinfo passwords and sensitive query parameter values
// in a proxy or PAC URL with "***". Usernames are preserved when present
// (e.g. "http://user:***@proxy.example:8080", or "http://***@proxy.example:8080" for password-only).
func RedactProxyURL(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	hadScheme := strings.Contains(s, "://")
	candidate := s
	if !hadScheme {
		if !strings.ContainsAny(s, "@?") {
			return s
		}
		candidate = "http://" + s
	}

	u, err := url.Parse(candidate)
	if err != nil || u.Host == "" {
		redacted := redactRawProxyFallback(candidate)
		if !hadScheme {
			return strings.TrimPrefix(redacted, "http://")
		}
		return redacted
	}

	var b strings.Builder
	if hadScheme {
		b.WriteString(u.Scheme)
		b.WriteString("://")
	}
	if u.User != nil {
		user := u.User.Username()
		_, hasPass := u.User.Password()
		if hasPass {
			if user != "" {
				b.WriteString(url.User(user).String())
				b.WriteByte(':')
				b.WriteString(redactedSecretSentinel)
			} else {
				b.WriteString(redactedSecretSentinel)
			}
		} else if user != "" {
			b.WriteString(url.User(user).String())
		}
		b.WriteByte('@')
	}
	b.WriteString(u.Host)
	b.WriteString(u.EscapedPath())
	if u.RawQuery != "" {
		b.WriteByte('?')
		b.WriteString(redactRawQuery(u.RawQuery))
	}
	if u.Fragment != "" {
		b.WriteByte('#')
		b.WriteString(u.EscapedFragment())
	}
	return b.String()
}

func redactRawProxyFallback(s string) string {
	prefix := ""
	rest := s
	if idx := strings.Index(s, "://"); idx >= 0 {
		prefix = s[:idx+3]
		rest = s[idx+3:]
	}
	frag := ""
	if fIdx := strings.IndexByte(rest, '#'); fIdx >= 0 {
		frag = rest[fIdx:]
		rest = rest[:fIdx]
	}
	query := ""
	hasQuery := false
	if qIdx := strings.IndexByte(rest, '?'); qIdx >= 0 {
		query = redactRawQuery(rest[qIdx+1:])
		hasQuery = true
		rest = rest[:qIdx]
	}
	authEnd := strings.IndexByte(rest, '/')
	authority := rest
	pathPart := ""
	if authEnd >= 0 {
		authority = rest[:authEnd]
		pathPart = rest[authEnd:]
	}
	if atIdx := strings.LastIndexByte(authority, '@'); atIdx >= 0 {
		userinfo := authority[:atIdx]
		host := authority[atIdx+1:]
		if user, _, hasColon := strings.Cut(userinfo, ":"); hasColon {
			if user != "" {
				authority = user + ":" + redactedSecretSentinel + "@" + host
			} else {
				authority = redactedSecretSentinel + "@" + host
			}
		} else {
			authority = redactedSecretSentinel + "@" + host
		}
	}
	out := prefix + authority + pathPart
	if hasQuery {
		out += "?" + query
	}
	return out + frag
}

func redactRawQuery(rawQuery string) string {
	if rawQuery == "" {
		return ""
	}
	parts := strings.Split(rawQuery, "&")
	changed := false
	for i, part := range parts {
		if part == "" {
			continue
		}
		rawKey, _, hasEq := strings.Cut(part, "=")
		if !hasEq {
			continue
		}
		key := rawKey
		if unesc, err := url.QueryUnescape(rawKey); err == nil {
			key = unesc
		}
		if _, sensitive := sensitiveProxyQueryKeys[strings.ToLower(strings.TrimSpace(key))]; sensitive {
			parts[i] = rawKey + "=" + redactedSecretSentinel
			changed = true
		}
	}
	if !changed {
		return rawQuery
	}
	return strings.Join(parts, "&")
}

// URLHasCredentials reports whether raw embeds proxy userinfo credentials or sensitive query parameters.
func URLHasCredentials(raw string) bool {
	s := strings.TrimSpace(raw)
	if s == "" {
		return false
	}
	candidate := s
	if !strings.Contains(s, "://") {
		if !strings.ContainsAny(s, "@?") {
			return false
		}
		candidate = "http://" + s
	}
	u, err := url.Parse(candidate)
	if err != nil {
		if idx := strings.Index(candidate, "://"); idx >= 0 {
			rest := candidate[idx+3:]
			if cut := strings.IndexAny(rest, "/?#"); cut >= 0 {
				rest = rest[:cut]
			}
			if strings.ContainsRune(rest, '@') {
				return true
			}
		}
		return false
	}
	if u.User != nil {
		if _, hasPass := u.User.Password(); hasPass {
			return true
		}
	}
	if u.RawQuery != "" && redactRawQuery(u.RawQuery) != u.RawQuery {
		for _, part := range strings.Split(u.RawQuery, "&") {
			rawKey, rawVal, hasEq := strings.Cut(part, "=")
			if !hasEq || rawVal == "" {
				continue
			}
			key := rawKey
			if unesc, uerr := url.QueryUnescape(rawKey); uerr == nil {
				key = unesc
			}
			if _, sensitive := sensitiveProxyQueryKeys[strings.ToLower(strings.TrimSpace(key))]; sensitive {
				return true
			}
		}
	}
	return false
}

// ShouldPreserveManualURL reports whether a newly submitted manual_url represents the unchanged
// redacted projection of stored (or matches stored's scheme/host/port/username/path with the "***"
// password sentinel), allowing callers to update sibling fields like manual_no_proxy without
// overwriting stored proxy credentials.
func ShouldPreserveManualURL(submitted, stored string) bool {
	sub := strings.TrimSpace(submitted)
	cur := strings.TrimSpace(stored)
	if sub == "" || cur == "" || !URLHasCredentials(cur) {
		return false
	}
	if sub == RedactProxyURL(cur) {
		return true
	}
	curNorm := cur
	if n, err := NormalizeManualProxyURL(cur); err == nil {
		curNorm = n
	}
	subNorm := sub
	if n, err := NormalizeManualProxyURL(sub); err == nil {
		subNorm = n
	}
	if subNorm == RedactProxyURL(curNorm) {
		return true
	}
	su, serr := url.Parse(subNorm)
	cu, cerr := url.Parse(curNorm)
	if serr != nil || cerr != nil || su.Host == "" || cu.Host == "" {
		return false
	}
	if !strings.EqualFold(su.Scheme, cu.Scheme) || !strings.EqualFold(su.Host, cu.Host) || su.EscapedPath() != cu.EscapedPath() {
		return false
	}
	if cu.User != nil {
		cuUser := cu.User.Username()
		_, cuHasPass := cu.User.Password()
		if cuHasPass {
			if su.User == nil {
				return false
			}
			suUser := su.User.Username()
			suPass, suHasPass := su.User.Password()
			passwordSentinelMatch := (cuUser != "" && suUser == cuUser && suHasPass && suPass == redactedSecretSentinel) ||
				(cuUser == "" && ((suUser == "" && suHasPass && suPass == redactedSecretSentinel) || (suUser == redactedSecretSentinel && !suHasPass)))
			if !passwordSentinelMatch {
				return false
			}
		} else if su.User == nil || su.User.Username() != cuUser {
			return false
		}
	} else if su.User != nil {
		return false
	}
	return queryMatchesOrPreservesRedacted(su.RawQuery, cu.RawQuery)
}

func queryMatchesOrPreservesRedacted(submittedQuery, storedQuery string) bool {
	if submittedQuery == storedQuery {
		return true
	}
	subParts := strings.Split(submittedQuery, "&")
	curParts := strings.Split(storedQuery, "&")
	if len(subParts) != len(curParts) {
		return false
	}
	for i := range subParts {
		if subParts[i] == curParts[i] {
			continue
		}
		sk, sv, sHasEq := strings.Cut(subParts[i], "=")
		ck, _, cHasEq := strings.Cut(curParts[i], "=")
		if !sHasEq || !cHasEq || sk != ck || sv != redactedSecretSentinel {
			return false
		}
		key := sk
		if unesc, err := url.QueryUnescape(sk); err == nil {
			key = unesc
		}
		if _, sensitive := sensitiveProxyQueryKeys[strings.ToLower(strings.TrimSpace(key))]; !sensitive {
			return false
		}
	}
	return true
}

var bearerTextPattern = regexp.MustCompile(`(?i)\bBearer[ \t]+[^\s"'` + "`" + `<>(),;]+`)
var geminiTextPattern = regexp.MustCompile(`(?i)(?:[^\s"'` + "`" + `<>|()\[\]{},;]*[\\/])?\.gemini(?:[. ]*[\\/][^\s"'` + "`" + `<>|()\[\]{},;]*|[. ]*(?:$|[\s"'` + "`" + `<>|()\[\]{},;]))`)
var proxyTextPattern = regexp.MustCompile(`(?i)[a-z][a-z0-9+.-]*://[^\x00-\x20"'` + "`" + `<>)\],;]*`)
var quotedTextPattern = regexp.MustCompile(`"[^"\r\n]*"|'[^'\r\n]*'|` + "`[^`\r\n]*`")
var geminiSegmentTextPattern = regexp.MustCompile(`(?i)(?:^|[\\/])\.gemini[. ]*(?:[\\/]|$)`)

// RedactText sanitizes textual secrets without probing any referenced path.
func RedactText(s string) string {
	if s == "" {
		return s
	}
	s = quotedTextPattern.ReplaceAllStringFunc(s, func(value string) string {
		if geminiSegmentTextPattern.MatchString(value[1:len(value)-1]) {
			return value[:1] + "[REDACTED_PATH]" + value[len(value)-1:]
		}
		return value
	})
	s = proxyTextPattern.ReplaceAllStringFunc(s, RedactProxyURL)
	s = bearerTextPattern.ReplaceAllStringFunc(s, func(value string) string {
		end := strings.IndexAny(value, " \t")
		for end < len(value) && (value[end] == ' ' || value[end] == '\t') {
			end++
		}
		return value[:end] + "[REDACTED]"
	})
	return geminiTextPattern.ReplaceAllStringFunc(s, func(value string) string {
		// Retain a consumed closing delimiter so surrounding prose stays readable.
		last := value[len(value)-1]
		if strings.ContainsRune("\r\n\t\"'`<>|()[]{},;", rune(last)) {
			return "[REDACTED_PATH]" + string(last)
		}
		if last == ' ' {
			return "[REDACTED_PATH] "
		}
		return "[REDACTED_PATH]"
	})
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
