package sysproxy

import (
	"strings"
	"testing"
	"time"
)

func TestRedactProxyURLAndText(t *testing.T) {
	cases := []struct {
		in   string
		want string
	}{
		{"", ""},
		{"http://127.0.0.1:7897", "http://127.0.0.1:7897"},
		{"http://alice:s3cr3t@proxy.example:8080", "http://alice:***@proxy.example:8080"},
		{"http://:onlypass@proxy.example:8080", "http://***@proxy.example:8080"},
		{"socks5://bob:hunter2@10.0.0.2:1080", "socks5://bob:***@10.0.0.2:1080"},
		{
			"https://pac.example/proxy.pac?token=abc&mode=fast&sig=xyz&signature=qrs&key=k1&password=p1&pass=p2&auth=a1&secret=s1",
			"https://pac.example/proxy.pac?token=***&mode=fast&sig=***&signature=***&key=***&password=***&pass=***&auth=***&secret=***",
		},
		{"alice:s3cr3t@proxy.example:8080", "alice:***@proxy.example:8080"},
	}
	for _, tc := range cases {
		if got := RedactProxyURL(tc.in); got != tc.want {
			t.Errorf("RedactProxyURL(%q) = %q, want %q", tc.in, got, tc.want)
		}
	}

	if got := RedactProxyURL("http://alice:p@ss@proxy.example:8080?token=secretval"); strings.Contains(got, "p@ss") || strings.Contains(got, "secretval") {
		t.Fatalf("fallback redaction leaked secret: %q", got)
	}
	if got := RedactText(`dial tcp via http://alice:topsecret@10.0.0.1:8080/p?token=my-tok; failed`); strings.Contains(got, "topsecret") || strings.Contains(got, "my-tok") {
		t.Fatalf("RedactText leaked secret: %q", got)
	}
	if _, err := NormalizeManualProxyURL("http://alice:topsecret@"); err == nil || strings.Contains(err.Error(), "topsecret") {
		t.Fatalf("NormalizeManualProxyURL error leaked secret or was nil: %v", err)
	}
}

func TestShouldPreserveManualURL(t *testing.T) {
	stored := "http://alice:s3cr3t@proxy.example:8080"
	if !URLHasCredentials(stored) {
		t.Fatal("expected URLHasCredentials=true for passworded proxy URL")
	}
	if URLHasCredentials("http://proxy.example:8080") {
		t.Fatal("expected URLHasCredentials=false for unauthenticated proxy URL")
	}
	if !ShouldPreserveManualURL("http://alice:***@proxy.example:8080", stored) {
		t.Fatal("expected exact redacted URL to preserve stored credentials")
	}
	if !ShouldPreserveManualURL("alice:***@proxy.example:8080", stored) {
		t.Fatal("expected schemeless redacted sentinel to preserve stored credentials")
	}
	if ShouldPreserveManualURL("http://alice:newpass@proxy.example:8080", stored) {
		t.Fatal("must not preserve stored credentials when user submits a new password")
	}
	if ShouldPreserveManualURL("", stored) {
		t.Fatal("must not preserve stored credentials when manual_url is cleared")
	}
	if !ShouldPreserveManualURL("http://***@proxy.example:8080", "http://:onlypass@proxy.example:8080") {
		t.Fatal("expected password-only sentinel to preserve stored credentials")
	}

	pacStored := "https://pac.example/p.pac?token=oldtok&v=1"
	if !ShouldPreserveManualURL("https://pac.example/p.pac?token=***&v=1", pacStored) {
		t.Fatal("expected redacted query token sentinel to preserve stored URL")
	}
	if ShouldPreserveManualURL("https://pac.example/p.pac?token=newtok&v=1", pacStored) {
		t.Fatal("must overwrite when user updates sensitive query token")
	}
}

func TestManagerStatusRedactsWhileChildEnvKeepsRaw(t *testing.T) {
	mgr, err := NewManager(Config{
		Mode:      ModeManual,
		ManualURL: "http://alice:realpass@127.0.0.1:8080",
	})
	if err != nil {
		t.Fatal(err)
	}
	st := mgr.Status(false, 0, time.Time{})
	if !st.ManualHasCredentials {
		t.Fatal("expected manual_has_credentials=true")
	}
	for label, val := range map[string]string{
		"http_proxy":    st.HTTPProxy,
		"https_proxy":   st.HTTPSProxy,
		"all_proxy":     st.AllProxy,
		"effective_url": st.EffectiveURL,
		"manual_url":    st.ManualURL,
	} {
		if strings.Contains(val, "realpass") {
			t.Fatalf("status.%s leaked password: %q", label, val)
		}
		if val != "http://alice:***@127.0.0.1:8080" {
			t.Fatalf("status.%s = %q, want redacted form", label, val)
		}
	}
	env := mgr.ChildEnv([]string{}, nil)
	foundRaw := false
	for _, kv := range env {
		if kv == "HTTPS_PROXY=http://alice:realpass@127.0.0.1:8080" {
			foundRaw = true
			break
		}
	}
	if !foundRaw {
		t.Fatalf("expected ChildEnv to keep raw proxy credentials for official agy subprocess, got %v", env)
	}
}

func TestManagerRefreshDiscardsStaleEpoch(t *testing.T) {
	started := make(chan struct{})
	release := make(chan struct{})
	calls := 0
	mgr, err := NewManager(Config{Mode: ModeSystem}, WithSystemDetector(func() (EffectiveProxy, error) {
		calls++
		if calls == 1 {
			return EffectiveProxy{Source: "none", Enabled: false}, nil
		}
		close(started)
		<-release
		return EffectiveProxy{Source: "winhttp_pac", Enabled: true, HTTPProxy: "http://stale:8080", HTTPSProxy: "http://stale:8080"}, nil
	}))
	if err != nil {
		t.Fatal(err)
	}

	done := make(chan bool, 1)
	go func() {
		_, changed := mgr.Refresh()
		done <- changed
	}()
	<-started

	if _, _, err := mgr.UpdateConfig(Config{Mode: ModeDirect}); err != nil {
		t.Fatal(err)
	}
	close(release)

	if changed := <-done; changed {
		t.Fatal("expected stale Refresh from prior cfgEpoch to be discarded")
	}
	if eff := mgr.Effective(); eff.Enabled || eff.Source != "direct" {
		t.Fatalf("stale Refresh overwrote direct mode: %+v", eff)
	}
}
