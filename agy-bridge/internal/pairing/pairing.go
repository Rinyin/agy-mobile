package pairing

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/url"
	"os/exec"
	"strings"
	"time"

	"github.com/mdp/qrterminal/v3"
)

const (
	// URIScheme, URIHost, and URIPath define the v1 AgyMobile pairing URI format:
	//   agybridge://v1/pair?name=<name>&url=<encoded-url>&token=<token>
	URIScheme = "agybridge"
	URIHost   = "v1"
	URIPath   = "/pair"

	// DefaultTailscaleTimeout bounds the `tailscale ip -4` probe command.
	DefaultTailscaleTimeout = 5 * time.Second
)

// Sentinel errors returned by pairing operations.
var (
	ErrTailscaleUnavailable = errors.New("tailscale CLI unavailable or not connected")
	ErrNoPrivateIP          = errors.New("no private IPv4 address found")
	ErrInvalidPairingURI    = errors.New("invalid pairing URI")
)

// Payload holds the structured server connection fields encoded in a pairing URI / QR code.
type Payload struct {
	Name  string `json:"name"`
	URL   string `json:"url"`
	Token string `json:"token"`
}

// tailscaleCmdRunner is a seam for deterministic unit tests.
var tailscaleCmdRunner = func(ctx context.Context) (string, error) {
	cmd := exec.CommandContext(ctx, "tailscale", "ip", "-4")
	cmd.Stdin = bytes.NewReader(nil)
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	if err := cmd.Run(); err != nil {
		msg := strings.TrimSpace(stderr.String())
		if msg != "" {
			return "", fmt.Errorf("%w: %v (%s)", ErrTailscaleUnavailable, err, msg)
		}
		return "", fmt.Errorf("%w: %v", ErrTailscaleUnavailable, err)
	}
	return stdout.String(), nil
}

// DetectTailscaleIP invokes `tailscale ip -4` with a short bounded timeout and returns
// the first valid IPv4 address reported by Tailscale.
func DetectTailscaleIP(ctx context.Context) (string, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	var cancel context.CancelFunc
	if _, hasDeadline := ctx.Deadline(); !hasDeadline {
		ctx, cancel = context.WithTimeout(ctx, DefaultTailscaleTimeout)
		defer cancel()
	}

	out, err := tailscaleCmdRunner(ctx)
	if err != nil {
		return "", err
	}
	for _, line := range strings.Split(out, "\n") {
		cand := strings.TrimSpace(line)
		if cand == "" {
			continue
		}
		if ip := net.ParseIP(cand); ip != nil && ip.To4() != nil {
			return ip.To4().String(), nil
		}
	}
	return "", fmt.Errorf("%w: no IPv4 address returned", ErrTailscaleUnavailable)
}

// DetectLocalPrivateIP inspects active non-loopback network interfaces and returns a
// private IPv4 address, preferring:
//  1. Tailscale/WireGuard CGNAT (100.64.0.0/10)
//  2. Non-virtual/non-bridge RFC1918 interface (e.g. eth0/ens*/wlan*)
//  3. Virtual/bridge RFC1918 fallback (e.g. docker0/br-*) if no physical NIC exists
func DetectLocalPrivateIP() (string, error) {
	ifaces, err := net.Interfaces()
	if err != nil {
		return "", err
	}

	var cgnatCandidate string
	var primaryRFC1918 string
	var virtualRFC1918 string

	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		virtual := isVirtualBridgeInterface(iface.Name)
		for _, addr := range addrs {
			var ip net.IP
			switch v := addr.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			v4 := ip.To4()
			if v4 == nil || v4.IsLoopback() || v4.IsLinkLocalUnicast() {
				continue
			}
			if isTailscaleCGNAT(v4) && cgnatCandidate == "" {
				cgnatCandidate = v4.String()
			} else if isRFC1918(v4) {
				if !virtual && primaryRFC1918 == "" {
					primaryRFC1918 = v4.String()
				} else if virtual && virtualRFC1918 == "" {
					virtualRFC1918 = v4.String()
				}
			}
		}
	}

	if cgnatCandidate != "" {
		return cgnatCandidate, nil
	}
	if primaryRFC1918 != "" {
		return primaryRFC1918, nil
	}
	if virtualRFC1918 != "" {
		return virtualRFC1918, nil
	}
	return "", ErrNoPrivateIP
}

func isVirtualBridgeInterface(name string) bool {
	n := strings.ToLower(strings.TrimSpace(name))
	if n == "" {
		return false
	}
	// Never treat Tailscale mesh adapters as virtual container/VM bridges.
	if strings.Contains(n, "tailscale") {
		return false
	}
	for _, prefix := range []string{"docker", "br-", "veth", "virbr", "cni", "flannel", "kube", "podman"} {
		if strings.HasPrefix(n, prefix) {
			return true
		}
	}
	// Windows virtual, TUN, VM, ICS hotspot, and loopback adapters.
	if n == "meta" || strings.HasPrefix(n, "meta ") || strings.HasPrefix(n, "meta-") || strings.HasPrefix(n, "meta_") {
		return true
	}
	for _, token := range []string{
		"wintun",
		"vmware",
		"vmnet",
		"hyper-v",
		"vethernet",
		"wsl",
		"loopback",
		"virtualbox",
		"vbox",
		"local area connection*",
		"本地连接*",
		"bluetooth",
		"蓝牙",
		"teredo",
		"isatap",
		"npcap",
		"sing-box",
		"clash",
		"mihomo",
	} {
		if strings.Contains(n, token) {
			return true
		}
	}
	return false
}

// ReachableIP describes an active non-virtual private IPv4 address suitable for LAN/Tailscale pairing.
type ReachableIP struct {
	IP     string `json:"ip"`
	Source string `json:"source"` // "tailscale" | "lan"
}

// DetectReachablePrivateIPs returns all active non-virtual private IPv4 candidates
// ordered with Tailscale CGNAT (100.64.0.0/10) first, followed by physical RFC1918 LAN IPs.
// Virtual/TUN/VM/FakeIP adapters are excluded.
func DetectReachablePrivateIPs(ctx context.Context) []ReachableIP {
	seen := make(map[string]struct{})
	var tailscaleList []ReachableIP
	var lanList []ReachableIP

	add := func(ipStr, source string) {
		if ipStr == "" {
			return
		}
		if _, dup := seen[ipStr]; dup {
			return
		}
		seen[ipStr] = struct{}{}
		item := ReachableIP{IP: ipStr, Source: source}
		if source == "tailscale" {
			tailscaleList = append(tailscaleList, item)
		} else {
			lanList = append(lanList, item)
		}
	}

	if tsIP, err := DetectTailscaleIP(ctx); err == nil && tsIP != "" {
		add(tsIP, "tailscale")
	}

	ifaces, err := net.Interfaces()
	if err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
				continue
			}
			addrs, err := iface.Addrs()
			if err != nil {
				continue
			}
			virtual := isVirtualBridgeInterface(iface.Name)
			for _, addr := range addrs {
				var ip net.IP
				switch v := addr.(type) {
				case *net.IPNet:
					ip = v.IP
				case *net.IPAddr:
					ip = v.IP
				}
				v4 := ip.To4()
				if v4 == nil || v4.IsLoopback() || v4.IsLinkLocalUnicast() || isFakeIPRange(v4) {
					continue
				}
				if isTailscaleCGNAT(v4) {
					add(v4.String(), "tailscale")
				} else if !virtual && isRFC1918(v4) {
					add(v4.String(), "lan")
				}
			}
		}
	}

	return append(tailscaleList, lanList...)
}

// DetectBestIP tries DetectTailscaleIP first and falls back to DetectLocalPrivateIP.
// The returned source is "tailscale" or "private".
func DetectBestIP(ctx context.Context) (ip string, source string, err error) {
	if tsIP, tsErr := DetectTailscaleIP(ctx); tsErr == nil {
		return tsIP, "tailscale", nil
	}
	privIP, privErr := DetectLocalPrivateIP()
	if privErr != nil {
		return "", "", privErr
	}
	return privIP, "private", nil
}

// DetectListenAddress selects a safe private-network host:port for binding (Tailscale CGNAT first,
// then physical RFC1918 LAN IP, falling back to 127.0.0.1 if no private IP is active).
// It NEVER returns a wildcard bind address (0.0.0.0 / ::).
func DetectListenAddress(ctx context.Context, port int) (listenAddr string, source string) {
	if port <= 0 {
		port = 8787
	}
	if ip, src, err := DetectBestIP(ctx); err == nil && ip != "" {
		return net.JoinHostPort(ip, fmt.Sprintf("%d", port)), src
	}
	return net.JoinHostPort("127.0.0.1", fmt.Sprintf("%d", port)), "loopback"
}

func isTailscaleCGNAT(ip net.IP) bool {
	v4 := ip.To4()
	if v4 == nil {
		return false
	}
	// 100.64.0.0/10 -> first octet 100, second octet 64..127.
	return v4[0] == 100 && v4[1] >= 64 && v4[1] <= 127
}

func isRFC1918(ip net.IP) bool {
	v4 := ip.To4()
	if v4 == nil {
		return false
	}
	return v4[0] == 10 ||
		(v4[0] == 172 && v4[1] >= 16 && v4[1] <= 31) ||
		(v4[0] == 192 && v4[1] == 168)
}

func isFakeIPRange(ip net.IP) bool {
	v4 := ip.To4()
	if v4 == nil {
		return false
	}
	return v4[0] == 198 && (v4[1] == 18 || v4[1] == 19)
}

// BuildURI constructs a validated pairing URI:
//
//	agybridge://v1/pair?name=<name>&url=<encoded-url>&token=<token>
func BuildURI(p Payload) (string, error) {
	clean, err := validatePayload(p)
	if err != nil {
		return "", err
	}
	// Preserve canonical spec parameter order and encode spaces as %20 for
	// consistent decoding across Go url.ParseQuery and Android Uri.
	rawQuery := fmt.Sprintf("name=%s&url=%s&token=%s",
		encodeQueryValue(clean.Name),
		encodeQueryValue(clean.URL),
		encodeQueryValue(clean.Token),
	)
	u := &url.URL{
		Scheme:   URIScheme,
		Host:     URIHost,
		Path:     URIPath,
		RawQuery: rawQuery,
	}
	return u.String(), nil
}

// ParseURI parses and validates an agybridge://v1/pair?... URI into a Payload.
func ParseURI(rawURI string) (Payload, error) {
	trimmed := strings.TrimSpace(rawURI)
	if trimmed == "" {
		return Payload{}, fmt.Errorf("%w: empty URI", ErrInvalidPairingURI)
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return Payload{}, fmt.Errorf("%w: %v", ErrInvalidPairingURI, err)
	}
	if u.Scheme != URIScheme {
		return Payload{}, fmt.Errorf("%w: unexpected scheme %q", ErrInvalidPairingURI, u.Scheme)
	}
	if u.Host != URIHost {
		return Payload{}, fmt.Errorf("%w: unexpected version/host %q", ErrInvalidPairingURI, u.Host)
	}
	if u.Path != URIPath {
		return Payload{}, fmt.Errorf("%w: unexpected path %q", ErrInvalidPairingURI, u.Path)
	}

	q := u.Query()
	return validatePayload(Payload{
		Name:  q.Get("name"),
		URL:   q.Get("url"),
		Token: q.Get("token"),
	})
}

func validatePayload(p Payload) (Payload, error) {
	clean := Payload{
		Name:  strings.TrimSpace(p.Name),
		URL:   strings.TrimSpace(p.URL),
		Token: strings.TrimSpace(p.Token),
	}
	if clean.Name == "" {
		return Payload{}, fmt.Errorf("%w: missing server name", ErrInvalidPairingURI)
	}
	if clean.Token == "" {
		return Payload{}, fmt.Errorf("%w: missing token", ErrInvalidPairingURI)
	}
	if clean.URL == "" {
		return Payload{}, fmt.Errorf("%w: missing server url", ErrInvalidPairingURI)
	}
	parsedURL, err := url.Parse(clean.URL)
	if err != nil {
		return Payload{}, fmt.Errorf("%w: invalid server url: %v", ErrInvalidPairingURI, err)
	}
	scheme := strings.ToLower(parsedURL.Scheme)
	if scheme != "http" && scheme != "https" {
		return Payload{}, fmt.Errorf("%w: server url must use http or https", ErrInvalidPairingURI)
	}
	if parsedURL.Host == "" {
		return Payload{}, fmt.Errorf("%w: server url missing host", ErrInvalidPairingURI)
	}
	clean.URL = strings.TrimRight(clean.URL, "/")
	return clean, nil
}

func encodeQueryValue(s string) string {
	return strings.ReplaceAll(url.QueryEscape(s), "+", "%20")
}

// RenderQR writes a compact terminal ASCII/UTF-8 half-block QR code for content to w.
func RenderQR(w io.Writer, content string) error {
	if w == nil {
		return errors.New("qr output writer must not be nil")
	}
	if strings.TrimSpace(content) == "" {
		return errors.New("qr content must not be empty")
	}
	qrterminal.GenerateWithConfig(content, qrterminal.Config{
		Level:      qrterminal.M,
		Writer:     w,
		HalfBlocks: true,
		QuietZone:  1,
	})
	return nil
}

// RenderPairingQR builds the validated pairing URI and renders its QR code to w.
// Returns the built pairing URI string.
func RenderPairingQR(w io.Writer, p Payload) (string, error) {
	uri, err := BuildURI(p)
	if err != nil {
		return "", err
	}
	if err := RenderQR(w, uri); err != nil {
		return "", err
	}
	return uri, nil
}
