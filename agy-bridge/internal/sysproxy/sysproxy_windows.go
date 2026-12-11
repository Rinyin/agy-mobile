//go:build windows

package sysproxy

import (
	"fmt"
	"strings"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

const (
	internetSettingsKeyPath = `Software\Microsoft\Windows\CurrentVersion\Internet Settings`

	winhttpAccessTypeNoProxy    = 1
	winhttpAccessTypeNamedProxy = 3

	winhttpAutoProxyAutoDetect    = 0x00000001
	winhttpAutoProxyConfigURL     = 0x00000002
	winhttpAutoDetectTypeDHCP = 0x00000001
	winhttpAutoDetectTypeDNSA = 0x00000002

	winhttpResolveTimeoutMs = 2000
	winhttpConnectTimeoutMs = 2000
	winhttpSendTimeoutMs    = 2000
	winhttpReceiveTimeoutMs = 3000
)

var (
	modWinHTTP                                = windows.NewLazySystemDLL("winhttp.dll")
	procWinHttpOpen                           = modWinHTTP.NewProc("WinHttpOpen")
	procWinHttpSetTimeouts                    = modWinHTTP.NewProc("WinHttpSetTimeouts")
	procWinHttpCloseHandle                    = modWinHTTP.NewProc("WinHttpCloseHandle")
	procWinHttpGetIEProxyConfigForCurrentUser = modWinHTTP.NewProc("WinHttpGetIEProxyConfigForCurrentUser")
	procWinHttpGetProxyForUrl                 = modWinHTTP.NewProc("WinHttpGetProxyForUrl")

	modKernel32    = windows.NewLazySystemDLL("kernel32.dll")
	procGlobalFree = modKernel32.NewProc("GlobalFree")
)

type winhttpCurrentUserIEProxyConfig struct {
	AutoDetect    int32
	AutoConfigURL *uint16
	Proxy         *uint16
	ProxyBypass   *uint16
}

type winhttpAutoProxyOptions struct {
	Flags                 uint32
	AutoDetectFlags       uint32
	AutoConfigURL         *uint16
	ReservedPtr           uintptr
	Reserved              uint32
	AutoLogonIfChallenged int32
}

type winhttpProxyInfo struct {
	AccessType  uint32
	Proxy       *uint16
	ProxyBypass *uint16
}

func detectSystemProxy() (EffectiveProxy, error) {
	// 1. Read WinINET Registry settings (fast, zero-CGO, catches Clash/v2rayN/Mihomo/Windows Settings).
	var (
		proxyEnable   uint64
		proxyServer   string
		proxyOverride string
		autoConfigURL string
	)
	k, err := registry.OpenKey(registry.CURRENT_USER, internetSettingsKeyPath, registry.QUERY_VALUE)
	if err == nil {
		defer k.Close()
		if v, _, err := k.GetIntegerValue("ProxyEnable"); err == nil {
			proxyEnable = v
		}
		if v, _, err := k.GetStringValue("ProxyServer"); err == nil {
			proxyServer = strings.TrimSpace(v)
		}
		if v, _, err := k.GetStringValue("ProxyOverride"); err == nil {
			proxyOverride = strings.TrimSpace(v)
		}
		if v, _, err := k.GetStringValue("AutoConfigURL"); err == nil {
			autoConfigURL = strings.TrimSpace(v)
		}
	}

	if proxyEnable != 0 && proxyServer != "" {
		httpP, httpsP, allP := ParseWinINETProxyServer(proxyServer)
		if httpP != "" || httpsP != "" || allP != "" {
			return EffectiveProxy{
				HTTPProxy:  httpP,
				HTTPSProxy: httpsP,
				AllProxy:   allP,
				NoProxy:    ParseWinINETProxyOverride(proxyOverride),
				Source:     "wininet_registry",
				Enabled:    true,
				RawServer:  proxyServer,
				AutoConfig: autoConfigURL,
			}, nil
		}
	}

	// 2. Check WinHTTP IE proxy config for PAC (AutoConfigURL) or WPAD (AutoDetect).
	var ieCfg winhttpCurrentUserIEProxyConfig
	autoDetect := false
	if r1, _, _ := procWinHttpGetIEProxyConfigForCurrentUser.Call(uintptr(unsafe.Pointer(&ieCfg))); r1 != 0 {
		defer func() {
			globalFreeUTF16(ieCfg.AutoConfigURL)
			globalFreeUTF16(ieCfg.Proxy)
			globalFreeUTF16(ieCfg.ProxyBypass)
		}()
		autoDetect = ieCfg.AutoDetect != 0
		if autoConfigURL == "" && ieCfg.AutoConfigURL != nil {
			autoConfigURL = strings.TrimSpace(windows.UTF16PtrToString(ieCfg.AutoConfigURL))
		}
		if proxyOverride == "" && ieCfg.ProxyBypass != nil {
			proxyOverride = strings.TrimSpace(windows.UTF16PtrToString(ieCfg.ProxyBypass))
		}
		// Fallback if IE config reports an active manual proxy that wasn't seen in Registry.
		if proxyEnable == 0 && ieCfg.Proxy != nil {
			if ieProxy := strings.TrimSpace(windows.UTF16PtrToString(ieCfg.Proxy)); ieProxy != "" {
				httpP, httpsP, allP := ParseWinINETProxyServer(ieProxy)
				if httpP != "" || httpsP != "" || allP != "" {
					return EffectiveProxy{
						HTTPProxy:  httpP,
						HTTPSProxy: httpsP,
						AllProxy:   allP,
						NoProxy:    ParseWinINETProxyOverride(proxyOverride),
						Source:     "wininet_registry",
						Enabled:    true,
						RawServer:  ieProxy,
						AutoConfig: autoConfigURL,
					}, nil
				}
			}
		}
	}

	if autoConfigURL != "" || autoDetect {
		eff, pacErr := resolveWinHTTPAutoProxy(DefaultProbeURL, autoConfigURL, autoDetect, proxyOverride)
		if pacErr == nil && eff.Enabled {
			return eff, nil
		}
		if pacErr != nil {
			return EffectiveProxy{
				Source:     "none",
				Enabled:    false,
				AutoConfig: autoConfigURL,
			}, pacErr
		}
	}

	return EffectiveProxy{
		Source:     "none",
		Enabled:    false,
		AutoConfig: autoConfigURL,
	}, nil
}

func resolveWinHTTPAutoProxy(probeURL, autoConfigURL string, autoDetect bool, extraBypass string) (EffectiveProxy, error) {
	uaPtr, err := syscall.UTF16PtrFromString("agy-bridge/1.0")
	if err != nil {
		return EffectiveProxy{}, err
	}
	hSession, _, callErr := procWinHttpOpen.Call(
		uintptr(unsafe.Pointer(uaPtr)),
		uintptr(winhttpAccessTypeNoProxy),
		0,
		0,
		0,
	)
	if hSession == 0 {
		return EffectiveProxy{}, fmt.Errorf("WinHttpOpen failed: %w", callErr)
	}
	defer procWinHttpCloseHandle.Call(hSession)

	_, _, _ = procWinHttpSetTimeouts.Call(
		hSession,
		uintptr(winhttpResolveTimeoutMs),
		uintptr(winhttpConnectTimeoutMs),
		uintptr(winhttpSendTimeoutMs),
		uintptr(winhttpReceiveTimeoutMs),
	)

	urlPtr, err := syscall.UTF16PtrFromString(probeURL)
	if err != nil {
		return EffectiveProxy{}, err
	}

	var opts winhttpAutoProxyOptions
	opts.AutoLogonIfChallenged = 0
	source := "winhttp_wpad"

	if autoConfigURL != "" {
		pacPtr, err := syscall.UTF16PtrFromString(autoConfigURL)
		if err != nil {
			return EffectiveProxy{}, err
		}
		opts.Flags = winhttpAutoProxyConfigURL
		opts.AutoConfigURL = pacPtr
		source = "winhttp_pac"
	} else if autoDetect {
		opts.Flags = winhttpAutoProxyAutoDetect
		opts.AutoDetectFlags = winhttpAutoDetectTypeDHCP | winhttpAutoDetectTypeDNSA
	} else {
		return EffectiveProxy{Source: "none", Enabled: false}, nil
	}

	var info winhttpProxyInfo
	r1, _, callErr := procWinHttpGetProxyForUrl.Call(
		hSession,
		uintptr(unsafe.Pointer(urlPtr)),
		uintptr(unsafe.Pointer(&opts)),
		uintptr(unsafe.Pointer(&info)),
	)
	if r1 == 0 {
		return EffectiveProxy{}, fmt.Errorf("WinHttpGetProxyForUrl failed: %w", callErr)
	}
	defer func() {
		globalFreeUTF16(info.Proxy)
		globalFreeUTF16(info.ProxyBypass)
	}()

	if info.AccessType != winhttpAccessTypeNamedProxy || info.Proxy == nil {
		return EffectiveProxy{
			Source:     "none",
			Enabled:    false,
			AutoConfig: autoConfigURL,
		}, nil
	}

	rawProxy := strings.TrimSpace(windows.UTF16PtrToString(info.Proxy))
	rawBypass := extraBypass
	if info.ProxyBypass != nil {
		b := strings.TrimSpace(windows.UTF16PtrToString(info.ProxyBypass))
		if b != "" {
			if rawBypass != "" {
				rawBypass = b + ";" + rawBypass
			} else {
				rawBypass = b
			}
		}
	}

	httpP, httpsP, allP := ParseWinHTTPProxyString(rawProxy)
	if httpP == "" && httpsP == "" && allP == "" {
		return EffectiveProxy{
			Source:     "none",
			Enabled:    false,
			AutoConfig: autoConfigURL,
		}, nil
	}
	return EffectiveProxy{
		HTTPProxy:  httpP,
		HTTPSProxy: httpsP,
		AllProxy:   allP,
		NoProxy:    ParseWinINETProxyOverride(rawBypass),
		Source:     source,
		Enabled:    true,
		RawServer:  rawProxy,
		AutoConfig: autoConfigURL,
	}, nil
}

func globalFreeUTF16(p *uint16) {
	if p != nil {
		_, _, _ = procGlobalFree.Call(uintptr(unsafe.Pointer(p)))
	}
}
