package sysproxy

import (
	"context"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestParseWinINETProxyServer(t *testing.T) {
	cases := []struct {
		name      string
		raw       string
		wantHTTP  string
		wantHTTPS string
		wantAll   string
	}{
		{
			name:      "clash/v2rayn host:port",
			raw:       "127.0.0.1:7897",
			wantHTTP:  "http://127.0.0.1:7897",
			wantHTTPS: "http://127.0.0.1:7897",
			wantAll:   "http://127.0.0.1:7897",
		},
		{
			name:      "explicit http scheme",
			raw:       "http://127.0.0.1:7890",
			wantHTTP:  "http://127.0.0.1:7890",
			wantHTTPS: "http://127.0.0.1:7890",
			wantAll:   "http://127.0.0.1:7890",
		},
		{
			name:      "per-protocol mapping",
			raw:       "http=127.0.0.1:7890;https=127.0.0.1:7891;socks=127.0.0.1:7892",
			wantHTTP:  "http://127.0.0.1:7890",
			wantHTTPS: "http://127.0.0.1:7891",
			wantAll:   "socks5://127.0.0.1:7892",
		},
		{
			name:      "socks-only populates http and https too",
			raw:       "socks=127.0.0.1:1080",
			wantHTTP:  "socks5://127.0.0.1:1080",
			wantHTTPS: "socks5://127.0.0.1:1080",
			wantAll:   "socks5://127.0.0.1:1080",
		},
		{
			name: "empty",
			raw:  "   ",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			h, hs, all := ParseWinINETProxyServer(tc.raw)
			if h != tc.wantHTTP || hs != tc.wantHTTPS || all != tc.wantAll {
				t.Fatalf("ParseWinINETProxyServer(%q) = (%q, %q, %q), want (%q, %q, %q)",
					tc.raw, h, hs, all, tc.wantHTTP, tc.wantHTTPS, tc.wantAll)
			}
		})
	}
}

func TestParseWinHTTPProxyString(t *testing.T) {
	cases := []struct {
		raw       string
		wantHTTP  string
		wantHTTPS string
		wantAll   string
	}{
		{"PROXY 127.0.0.1:7897; DIRECT", "http://127.0.0.1:7897", "http://127.0.0.1:7897", "http://127.0.0.1:7897"},
		{"HTTPS corp-proxy.internal:8443; DIRECT", "https://corp-proxy.internal:8443", "https://corp-proxy.internal:8443", "https://corp-proxy.internal:8443"},
		{"SOCKS5 127.0.0.1:1080", "socks5://127.0.0.1:1080", "socks5://127.0.0.1:1080", "socks5://127.0.0.1:1080"},
		{"DIRECT; PROXY 127.0.0.1:7897", "", "", ""},
		{"127.0.0.1:8888", "http://127.0.0.1:8888", "http://127.0.0.1:8888", "http://127.0.0.1:8888"},
	}

	for _, tc := range cases {
		h, hs, all := ParseWinHTTPProxyString(tc.raw)
		if h != tc.wantHTTP || hs != tc.wantHTTPS || all != tc.wantAll {
			t.Errorf("ParseWinHTTPProxyString(%q) = (%q, %q, %q), want (%q, %q, %q)",
				tc.raw, h, hs, all, tc.wantHTTP, tc.wantHTTPS, tc.wantAll)
		}
	}
}

func TestParseWinINETProxyOverride(t *testing.T) {
	got := ParseWinINETProxyOverride("192.168.*;10.*;<local>;localhost;127.0.0.1")
	parts := strings.Split(got, ",")
	mustHave := []string{
		"192.168.*",
		"10.*",
		"localhost",
		"127.0.0.1",
		"::1",
		"10.0.0.0/8",
		"172.16.0.0/12",
		"192.168.0.0/16",
		"100.64.0.0/10",
		"*.local",
	}
	for _, want := range mustHave {
		found := false
		for _, p := range parts {
			if p == want {
				found = true
				break
			}
		}
		if !found {
			t.Errorf("expected %q in %q", want, got)
		}
	}
	if strings.Contains(got, "<local>") || strings.Contains(got, ";") {
		t.Errorf("override should expand <local> and replace semicolons: %q", got)
	}
	// Deduplication check
	countLocalhost := 0
	for _, p := range parts {
		if strings.EqualFold(p, "localhost") {
			countLocalhost++
		}
	}
	if countLocalhost != 1 {
		t.Errorf("expected localhost exactly once, got %d in %q", countLocalhost, got)
	}

	// Empty override must still protect loopback, RFC1918 LAN, Tailscale CGNAT, and *.local.
	empty := ParseWinINETProxyOverride("")
	wantEmpty := "localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,100.64.0.0/10,*.local"
	if empty != wantEmpty {
		t.Errorf("empty override = %q, want %q", empty, wantEmpty)
	}
}

func TestBuildChildEnv_DirectManualSystem(t *testing.T) {
	base := []string{
		"PATH=/usr/bin",
		"HTTP_PROXY=http://stale:1111",
		"https_proxy=http://stale:2222",
		"ALL_PROXY=socks5://stale:3333",
		"NO_PROXY=stale.local",
	}

	// Direct mode strips ALL proxy variables (including from extraEnv).
	directEnv := BuildChildEnv(base, []string{"CUSTOM=1", "HTTPS_PROXY=http://extra:9999"}, EffectiveProxy{Enabled: false, Source: "direct"}, ModeDirect)
	for _, kv := range directEnv {
		low := strings.ToLower(kv)
		if strings.HasPrefix(low, "http_proxy=") || strings.HasPrefix(low, "https_proxy=") || strings.HasPrefix(low, "all_proxy=") || strings.HasPrefix(low, "no_proxy=") {
			t.Fatalf("direct mode leaked proxy env %q", kv)
		}
	}
	if !containsEnv(directEnv, "CUSTOM=1") || !containsEnv(directEnv, "PATH=/usr/bin") {
		t.Fatalf("direct mode dropped non-proxy env: %v", directEnv)
	}

	// System/manual enabled injects BOTH lowercase and uppercase vars, with uppercase last.
	eff := EffectiveProxy{
		HTTPProxy:  "http://127.0.0.1:7897",
		HTTPSProxy: "http://127.0.0.1:7897",
		AllProxy:   "http://127.0.0.1:7897",
		NoProxy:    "localhost,127.0.0.1,::1,192.168.*",
		Enabled:    true,
		Source:     "wininet_registry",
	}
	sysEnv := BuildChildEnv(base, []string{"CUSTOM=2"}, eff, ModeSystem)
	wantNoProxy := "localhost,127.0.0.1,::1,192.168.*,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,100.64.0.0/10,*.local"
	wantKVs := []string{
		"http_proxy=http://127.0.0.1:7897",
		"https_proxy=http://127.0.0.1:7897",
		"all_proxy=http://127.0.0.1:7897",
		"no_proxy=" + wantNoProxy,
		"HTTP_PROXY=http://127.0.0.1:7897",
		"HTTPS_PROXY=http://127.0.0.1:7897",
		"ALL_PROXY=http://127.0.0.1:7897",
		"NO_PROXY=" + wantNoProxy,
		"CUSTOM=2",
	}
	for _, want := range wantKVs {
		if !containsEnv(sysEnv, want) {
			t.Errorf("missing expected env %q in %v", want, sysEnv)
		}
	}
	if containsEnv(sysEnv, "HTTP_PROXY=http://stale:1111") {
		t.Errorf("stale HTTP_PROXY was not replaced: %v", sysEnv)
	}
}

func TestManagerModesValidationAndWatcher(t *testing.T) {
	// Invalid manual config (missing URL)
	if _, err := NewManager(Config{Mode: ModeManual}); err == nil {
		t.Fatal("expected error when mode=manual without manual_url")
	}
	if _, err := NewManager(Config{Mode: ModeManual, ManualURL: "ftp://127.0.0.1:21"}); err == nil {
		t.Fatal("expected error for unsupported proxy scheme ftp")
	}

	var toggle atomic.Int32
	mgr, err := NewManager(
		Config{Mode: ModeSystem},
		WithSystemDetector(func() (EffectiveProxy, error) {
			if toggle.Load() == 0 {
				return EffectiveProxy{
					HTTPProxy:  "http://127.0.0.1:7897",
					HTTPSProxy: "http://127.0.0.1:7897",
					NoProxy:    "localhost,127.0.0.1,::1",
					Enabled:    true,
					Source:     "wininet_registry",
				}, nil
			}
			return EffectiveProxy{
				HTTPProxy:  "http://127.0.0.1:10809",
				HTTPSProxy: "http://127.0.0.1:10809",
				NoProxy:    "localhost,127.0.0.1,::1",
				Enabled:    true,
				Source:     "wininet_registry",
			}, nil
		}),
	)
	if err != nil {
		t.Fatalf("NewManager failed: %v", err)
	}
	if got := mgr.Status(false, 0, time.Time{}); got.EffectiveURL != "http://127.0.0.1:7897" || !got.Enabled {
		t.Fatalf("unexpected initial status: %+v", got)
	}

	// Watcher fires onChange when system proxy updates.
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	changedCh := make(chan EffectiveProxy, 2)
	go mgr.Watch(ctx, 20*time.Millisecond, func(eff EffectiveProxy) {
		changedCh <- eff
	})

	toggle.Store(1)
	select {
	case eff := <-changedCh:
		if eff.PrimaryURL() != "http://127.0.0.1:10809" {
			t.Fatalf("unexpected updated proxy: %+v", eff)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for proxy watcher onChange")
	}
	cancel()

	// Switch to manual mode (bare host:port normalized to http://).
	eff, changed, err := mgr.UpdateConfig(Config{Mode: ModeManual, ManualURL: "127.0.0.1:8080", ManualNoProxy: "10.*"})
	if err != nil || !changed || eff.HTTPSProxy != "http://127.0.0.1:8080" || !strings.Contains(eff.NoProxy, "10.*") || !strings.Contains(eff.NoProxy, "127.0.0.1") {
		t.Fatalf("manual UpdateConfig failed: eff=%+v changed=%v err=%v", eff, changed, err)
	}

	// Switch to direct mode.
	eff, changed, err = mgr.UpdateConfig(Config{Mode: ModeDirect})
	if err != nil || !changed || eff.Enabled || eff.Source != "direct" {
		t.Fatalf("direct UpdateConfig failed: eff=%+v changed=%v err=%v", eff, changed, err)
	}
}

func TestWindowsLiveDetectSystemProxySmoke(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("windows-only live registry/WinHTTP smoke test")
	}
	eff, err := detectSystemProxy()
	if err != nil {
		t.Logf("detectSystemProxy returned non-fatal error (e.g. unreachable PAC): %v", err)
	}
	if eff.Enabled && !strings.Contains(eff.NoProxy, "127.0.0.1") {
		t.Fatalf("expected loopback in NoProxy when enabled, got %+v", eff)
	}
	t.Logf("Windows detected system proxy: enabled=%v source=%s url=%s no_proxy=%s", eff.Enabled, eff.Source, eff.PrimaryURL(), eff.NoProxy)
}

func containsEnv(env []string, target string) bool {
	for _, kv := range env {
		if kv == target {
			return true
		}
	}
	return false
}
