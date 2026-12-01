package pairing

import (
	"bytes"
	"context"
	"errors"
	"net"
	"strings"
	"testing"
	"time"
)

func TestBuildAndParseURI_Roundtrip(t *testing.T) {
	cases := []struct {
		name    string
		payload Payload
		wantURL string
	}{
		{
			name: "spec canonical format",
			payload: Payload{
				Name:  "ubuntu-dev-01",
				URL:   "http://100.64.0.10:8787",
				Token: "tok_secret_12345",
			},
			wantURL: "http://100.64.0.10:8787",
		},
		{
			name: "spaces unicode and trailing slash normalization",
			payload: Payload{
				Name:  "Ubuntu 主机 01",
				URL:   "https://100.88.12.34:8787/",
				Token: "abc+def/ghi=123",
			},
			wantURL: "https://100.88.12.34:8787",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			uri, err := BuildURI(tc.payload)
			if err != nil {
				t.Fatalf("BuildURI failed: %v", err)
			}
			if !strings.HasPrefix(uri, "agybridge://v1/pair?name=") {
				t.Errorf("unexpected URI prefix: %q", uri)
			}
			if strings.Contains(uri, "+") {
				t.Errorf("expected spaces/plus properly percent-encoded in query: %q", uri)
			}

			got, err := ParseURI(uri)
			if err != nil {
				t.Fatalf("ParseURI(%q) failed: %v", uri, err)
			}
			if got.Name != tc.payload.Name || got.URL != tc.wantURL || got.Token != tc.payload.Token {
				t.Errorf("roundtrip mismatch: got %+v, want name=%q url=%q token=%q",
					got, tc.payload.Name, tc.wantURL, tc.payload.Token)
			}
		})
	}
}

func TestParseURI_InvalidCases(t *testing.T) {
	badURIs := []string{
		"",
		"http://v1/pair?name=a&url=http://100.64.0.1:8787&token=t",
		"agybridge://v2/pair?name=a&url=http://100.64.0.1:8787&token=t",
		"agybridge://v1/other?name=a&url=http://100.64.0.1:8787&token=t",
		"agybridge://v1/pair?url=http://100.64.0.1:8787&token=t",
		"agybridge://v1/pair?name=a&token=t",
		"agybridge://v1/pair?name=a&url=http://100.64.0.1:8787",
		"agybridge://v1/pair?name=a&url=javascript:alert(1)&token=t",
		"agybridge://v1/pair?name=a&url=file:///etc/passwd&token=t",
		"agybridge://v1/pair?name=a&url=http://&token=t",
	}
	for _, raw := range badURIs {
		if _, err := ParseURI(raw); !errors.Is(err, ErrInvalidPairingURI) {
			t.Errorf("ParseURI(%q) expected ErrInvalidPairingURI, got %v", raw, err)
		}
	}
}

func TestRenderQR_And_RenderPairingQR(t *testing.T) {
	var buf bytes.Buffer
	p := Payload{
		Name:  "ubuntu-dev-01",
		URL:   "http://100.64.0.10:8787",
		Token: "sample-token-xyz",
	}

	uri, err := RenderPairingQR(&buf, p)
	if err != nil {
		t.Fatalf("RenderPairingQR failed: %v", err)
	}
	if uri != "agybridge://v1/pair?name=ubuntu-dev-01&url=http%3A%2F%2F100.64.0.10%3A8787&token=sample-token-xyz" {
		t.Errorf("unexpected built URI: %q", uri)
	}
	qrOut := buf.String()
	lines := strings.Split(strings.TrimSpace(qrOut), "\n")
	if len(lines) < 10 {
		t.Fatalf("expected multi-line QR output, got %d lines:\n%s", len(lines), qrOut)
	}

	if err := RenderQR(nil, "test"); err == nil {
		t.Error("expected error for nil writer")
	}
	if err := RenderQR(&buf, "   "); err == nil {
		t.Error("expected error for empty content")
	}
}

func TestDetectTailscaleIP(t *testing.T) {
	orig := tailscaleCmdRunner
	t.Cleanup(func() { tailscaleCmdRunner = orig })

	t.Run("valid tailscale IPv4", func(t *testing.T) {
		tailscaleCmdRunner = func(ctx context.Context) (string, error) {
			if _, ok := ctx.Deadline(); !ok {
				t.Error("expected DetectTailscaleIP to enforce context deadline")
			}
			return "100.64.12.34\n", nil
		}
		ip, err := DetectTailscaleIP(context.Background())
		if err != nil {
			t.Fatalf("DetectTailscaleIP failed: %v", err)
		}
		if ip != "100.64.12.34" {
			t.Errorf("got %q, want 100.64.12.34", ip)
		}
	})

	t.Run("no valid IPv4 returned", func(t *testing.T) {
		tailscaleCmdRunner = func(ctx context.Context) (string, error) {
			return "fd7a:115c:a1e0::1\n", nil
		}
		if _, err := DetectTailscaleIP(context.Background()); !errors.Is(err, ErrTailscaleUnavailable) {
			t.Fatalf("expected ErrTailscaleUnavailable, got %v", err)
		}
	})

	t.Run("timeout propagated", func(t *testing.T) {
		tailscaleCmdRunner = func(ctx context.Context) (string, error) {
			<-ctx.Done()
			return "", ctx.Err()
		}
		ctx, cancel := context.WithTimeout(context.Background(), 30*time.Millisecond)
		defer cancel()
		if _, err := DetectTailscaleIP(ctx); !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("expected context.DeadlineExceeded, got %v", err)
		}
	})
}

func TestIPRangeHelpersAndLocalFallback(t *testing.T) {
	cgnatCases := map[string]bool{
		"100.64.0.1":      true,
		"100.127.255.254": true,
		"100.63.255.255":  false,
		"100.128.0.1":     false,
		"192.168.1.1":     false,
	}
	for ipStr, want := range cgnatCases {
		if got := isTailscaleCGNAT(net.ParseIP(ipStr)); got != want {
			t.Errorf("isTailscaleCGNAT(%s) = %v, want %v", ipStr, got, want)
		}
	}

	rfcCases := map[string]bool{
		"10.0.0.1":      true,
		"172.16.0.1":    true,
		"172.31.255.1":  true,
		"172.32.0.1":    false,
		"192.168.0.100": true,
		"8.8.8.8":       false,
		"127.0.0.1":     false,
	}
	for ipStr, want := range rfcCases {
		if got := isRFC1918(net.ParseIP(ipStr)); got != want {
			t.Errorf("isRFC1918(%s) = %v, want %v", ipStr, got, want)
		}
	}

	// Smoke test real interface inspection on host.
	ip, err := DetectLocalPrivateIP()
	if err != nil && !errors.Is(err, ErrNoPrivateIP) {
		t.Fatalf("DetectLocalPrivateIP returned unexpected error: %v", err)
	}
	if err == nil {
		parsed := net.ParseIP(ip)
		if parsed == nil || parsed.To4() == nil {
			t.Fatalf("expected valid IPv4, got %q", ip)
		}
	}
}

func TestIsVirtualBridgeInterface_WindowsAndLinux(t *testing.T) {
	virtual := []string{
		"docker0",
		"br-1234abcd",
		"veth99a",
		"Meta",
		"meta-tun",
		"Wintun Userspace Tunnel",
		"VMware Network Adapter VMnet8",
		"VMware Network Adapter VMnet1",
		"vEthernet (WSL (Hyper-V firewall))",
		"Hyper-V Virtual Ethernet Adapter",
		"Loopback Pseudo-Interface 1",
		"Local Area Connection* 10",
		"本地连接* 10",
		"VirtualBox Host-Only Ethernet Adapter",
	}
	for _, name := range virtual {
		if !isVirtualBridgeInterface(name) {
			t.Errorf("expected %q to be classified as virtual adapter", name)
		}
	}

	physicalOrMesh := []string{
		"eth0",
		"ens33",
		"wlan0",
		"Ethernet",
		"Wi-Fi",
		"以太网",
		"Tailscale",
		"Tailscale Tunnel",
	}
	for _, name := range physicalOrMesh {
		if isVirtualBridgeInterface(name) {
			t.Errorf("expected %q NOT to be classified as virtual adapter", name)
		}
	}
}

func TestDetectListenAddressNeverWildcard(t *testing.T) {
	orig := tailscaleCmdRunner
	t.Cleanup(func() { tailscaleCmdRunner = orig })

	tailscaleCmdRunner = func(ctx context.Context) (string, error) {
		return "100.64.10.20\n", nil
	}
	addr, src := DetectListenAddress(context.Background(), 8787)
	if addr != "100.64.10.20:8787" || src != "tailscale" {
		t.Fatalf("got (%q, %q), want (100.64.10.20:8787, tailscale)", addr, src)
	}

	reachable := DetectReachablePrivateIPs(context.Background())
	if len(reachable) == 0 || reachable[0].IP != "100.64.10.20" || reachable[0].Source != "tailscale" {
		t.Fatalf("expected tailscale IP first in DetectReachablePrivateIPs, got %+v", reachable)
	}
	if !isFakeIPRange(net.ParseIP("198.18.0.1")) || isFakeIPRange(net.ParseIP("192.168.1.50")) {
		t.Fatalf("isFakeIPRange mismatch")
	}
}
