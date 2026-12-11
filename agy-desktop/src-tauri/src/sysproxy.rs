use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tauri::{AppHandle, Emitter};

use crate::sidecar::SidecarManager;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct WindowsProxyStatus {
    pub enabled: bool,
    pub server: String,
    pub override_list: String,
    pub auto_config_url: String,
    pub resolved_http: String,
    pub resolved_https: String,
    pub resolved_no_proxy: String,
    pub source: String,
}

impl Default for WindowsProxyStatus {
    fn default() -> Self {
        Self {
            enabled: false,
            server: String::new(),
            override_list: String::new(),
            auto_config_url: String::new(),
            resolved_http: String::new(),
            resolved_https: String::new(),
            resolved_no_proxy: "localhost,127.0.0.1,::1".to_string(),
            source: "direct".to_string(),
        }
    }
}

const SENSITIVE_QUERY_KEYS: &[&str] = &[
    "token",
    "key",
    "password",
    "pass",
    "auth",
    "secret",
    "sig",
    "signature",
];

fn is_sensitive_query_key(key: &str) -> bool {
    let lower = key.trim().to_ascii_lowercase();
    SENSITIVE_QUERY_KEYS.contains(&lower.as_str())
}

/// Masks embedded URL userinfo passwords (`http://user:***@host:port` or
/// `http://***@host:port` when password-only) and sensitive query parameter values
/// (`token`, `key`, `password`, `pass`, `auth`, `secret`, `sig`, `signature` -> `***`).
pub fn redact_proxy_url(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }

    let (scheme_prefix, rest) = match trimmed.find("://") {
        Some(idx) => (&trimmed[..idx + 3], &trimmed[idx + 3..]),
        None => ("", trimmed),
    };

    let (before_frag, frag_suffix) = match rest.find('#') {
        Some(idx) => (&rest[..idx], &rest[idx..]),
        None => (rest, ""),
    };

    let (authority_and_path, query_opt) = match before_frag.find('?') {
        Some(idx) => (&before_frag[..idx], Some(&before_frag[idx + 1..])),
        None => (before_frag, None),
    };

    let (authority, path_suffix) = match authority_and_path.find('/') {
        Some(idx) => (&authority_and_path[..idx], &authority_and_path[idx..]),
        None => (authority_and_path, ""),
    };

    // Split on the rightmost '@' so unencoded '@' characters in passwords stay redacted.
    let redacted_authority = match authority.rfind('@') {
        Some(at_idx) => {
            let userinfo = &authority[..at_idx];
            let host = &authority[at_idx + 1..];
            if let Some(colon_idx) = userinfo.find(':') {
                let user = &userinfo[..colon_idx];
                if user.is_empty() {
                    format!("***@{host}")
                } else {
                    format!("{user}:***@{host}")
                }
            } else {
                authority.to_string()
            }
        }
        None => authority.to_string(),
    };

    let mut out = String::with_capacity(trimmed.len() + 8);
    out.push_str(scheme_prefix);
    out.push_str(&redacted_authority);
    out.push_str(path_suffix);

    if let Some(query) = query_opt {
        out.push('?');
        for (i, pair) in query.split('&').enumerate() {
            if i > 0 {
                out.push('&');
            }
            if let Some((k, _v)) = pair.split_once('=') {
                let decoded_key = url::form_urlencoded::parse(k.as_bytes())
                    .next()
                    .map(|(dk, _)| dk.into_owned())
                    .unwrap_or_else(|| k.to_string());
                if is_sensitive_query_key(&decoded_key) {
                    out.push_str(k);
                    out.push_str("=***");
                } else {
                    out.push_str(pair);
                }
            } else {
                out.push_str(pair);
            }
        }
    }

    out.push_str(frag_suffix);
    out
}

fn find_kv_separator(seg: &str) -> Option<usize> {
    seg.find('=').filter(|&i| {
        let prefix = &seg[..i];
        !prefix.contains("://") && !prefix.contains('?') && !prefix.contains(char::is_whitespace)
    })
}

/// Redacts proxy credentials inside single URLs, WinINET `k=v;...` lists, or WinHTTP PAC chains.
pub fn redact_proxy_server_list(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let parts: Vec<String> = trimmed
        .split(';')
        .map(|entry| {
            let seg = entry.trim();
            if seg.is_empty() {
                return String::new();
            }
            if let Some(eq_idx) = find_kv_separator(seg) {
                let key_eq = &seg[..eq_idx + 1];
                let val = &seg[eq_idx + 1..];
                return format!("{key_eq}{}", redact_proxy_url(val));
            }
            let mut ws = seg.split_whitespace();
            if let (Some(kind), Some(target)) = (ws.next(), ws.next()) {
                let mut rebuilt = format!("{kind} {}", redact_proxy_url(target));
                for extra in ws {
                    rebuilt.push(' ');
                    rebuilt.push_str(&redact_proxy_url(extra));
                }
                return rebuilt;
            }
            redact_proxy_url(seg)
        })
        .collect();
    parts.join("; ")
}

/// Redacts embedded URL credentials and sensitive query parameter values in arbitrary log text.
pub(crate) fn redact_urls_in_text(text: &str) -> String {
    if !text.contains("://") {
        return text.to_string();
    }
    let redact_token = |tok: &str, out: &mut String| {
        if !tok.contains("://") {
            out.push_str(tok);
        } else if let Some(eq_idx) = find_kv_separator(tok) {
            out.push_str(&tok[..eq_idx + 1]);
            out.push_str(&redact_proxy_url(&tok[eq_idx + 1..]));
        } else {
            out.push_str(&redact_proxy_url(tok));
        }
    };
    let mut out = String::with_capacity(text.len());
    let mut token_start: Option<usize> = None;
    for (idx, ch) in text.char_indices() {
        let is_delim = ch.is_whitespace()
            || matches!(
                ch,
                '"' | '\'' | '<' | '>' | '(' | ')' | '[' | ']' | '{' | '}' | ',' | ';'
            );
        if is_delim {
            if let Some(start) = token_start.take() {
                redact_token(&text[start..idx], &mut out);
            }
            out.push(ch);
        } else if token_start.is_none() {
            token_start = Some(idx);
        }
    }
    if let Some(start) = token_start {
        redact_token(&text[start..], &mut out);
    }
    out
}

impl WindowsProxyStatus {
    /// Returns a copy of this status with all proxy and PAC URLs redacted for safe IPC/logging.
    pub fn redacted(&self) -> Self {
        Self {
            enabled: self.enabled,
            server: redact_proxy_server_list(&self.server),
            override_list: self.override_list.clone(),
            auto_config_url: redact_proxy_url(&self.auto_config_url),
            resolved_http: redact_proxy_url(&self.resolved_http),
            resolved_https: redact_proxy_url(&self.resolved_https),
            resolved_no_proxy: self.resolved_no_proxy.clone(),
            source: self.source.clone(),
        }
    }
}

/// Parses WinINET `ProxyServer` or WinHTTP proxy strings into `(http_url, https_url)`.
///
/// Supported formats:
/// - `127.0.0.1:7897`
/// - `http://127.0.0.1:7897`
/// - `http=127.0.0.1:7897;https=127.0.0.1:7898`
/// - `socks=127.0.0.1:7891`
/// - `PROXY 127.0.0.1:7897; DIRECT` (WinHTTP PAC result)
pub fn parse_proxy_server(raw: &str) -> (String, String) {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return (String::new(), String::new());
    }

    // Key=Value semicolon format: "http=a:1;https=b:2;socks=c:3"
    let is_kv = trimmed
        .split(';')
        .any(|part| find_kv_separator(part.trim()).is_some());
    if is_kv {
        let mut http_url = String::new();
        let mut https_url = String::new();
        let mut socks_url = String::new();

        for part in trimmed.split(';') {
            let p = part.trim();
            if p.is_empty() {
                continue;
            }
            if let Some(eq_idx) = find_kv_separator(p) {
                let key = p[..eq_idx].trim().to_ascii_lowercase();
                let val = p[eq_idx + 1..].trim();
                if val.is_empty() {
                    continue;
                }
                match key.as_str() {
                    "http" => http_url = ensure_scheme(val, "http"),
                    "https" => https_url = ensure_scheme(val, "http"),
                    "socks" | "socks5" => socks_url = ensure_scheme(val, "socks5"),
                    "socks5h" => socks_url = ensure_scheme(val, "socks5h"),
                    "socks4" | "socks4a" => socks_url = ensure_scheme(val, "socks4"),
                    _ => {}
                }
            }
        }

        if http_url.is_empty() && !socks_url.is_empty() {
            http_url = socks_url.clone();
        }
        if https_url.is_empty() {
            if !http_url.is_empty() {
                https_url = http_url.clone();
            } else if !socks_url.is_empty() {
                https_url = socks_url;
            }
        }
        if http_url.is_empty() && !https_url.is_empty() {
            http_url = https_url.clone();
        }
        return (http_url, https_url);
    }

    // Handle WinHTTP PAC directive chains ("DIRECT; PROXY host:port", "PROXY host:port; DIRECT",
    // "HTTP ...", "HTTPS ...", "SOCKS/SOCKS4/SOCKS4A/SOCKS5/SOCKS5H ...") as well as single host:port.
    for entry in trimmed.split(';') {
        let e = entry.trim();
        if e.is_empty() {
            continue;
        }
        let mut parts = e.split_whitespace();
        let Some(first) = parts.next() else {
            continue;
        };
        let head = first.to_ascii_uppercase();
        if head == "DIRECT" {
            // Respect DIRECT when it precedes any proxy directive.
            return (String::new(), String::new());
        }
        if let Some(addr) = parts.next() {
            let url = match head.as_str() {
                "PROXY" | "HTTP" => ensure_scheme(addr, "http"),
                "HTTPS" => ensure_scheme(addr, "https"),
                "SOCKS" | "SOCKS5" => ensure_scheme(addr, "socks5"),
                "SOCKS5H" => ensure_scheme(addr, "socks5h"),
                "SOCKS4" | "SOCKS4A" => ensure_scheme(addr, "socks4"),
                _ => continue,
            };
            return (url.clone(), url);
        }
        if matches!(
            head.as_str(),
            "PROXY" | "HTTP" | "HTTPS" | "SOCKS" | "SOCKS4" | "SOCKS4A" | "SOCKS5" | "SOCKS5H"
        ) {
            continue;
        }
        let url = ensure_scheme(first, "http");
        return (url.clone(), url);
    }

    (String::new(), String::new())
}

fn ensure_scheme(addr: &str, default_scheme: &str) -> String {
    let trimmed = addr.trim();
    if trimmed.contains("://") {
        trimmed.to_string()
    } else {
        format!("{default_scheme}://{trimmed}")
    }
}

/// Converts Windows `ProxyOverride` (semicolon-separated, with `<local>`) into a
/// comma-separated `NO_PROXY` string, always guaranteeing loopback addresses are bypassed.
pub fn parse_proxy_override(raw: &str) -> String {
    let mut entries: Vec<String> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();

    let mut push_unique = |item: &str| {
        let trimmed = item.trim();
        if trimmed.is_empty() {
            return;
        }
        let key = trimmed.to_ascii_lowercase();
        if seen.insert(key) {
            entries.push(trimmed.to_string());
        }
    };

    for part in raw.split(|c| c == ';' || c == ',') {
        let token = part.trim();
        if token.is_empty() {
            continue;
        }
        if token.eq_ignore_ascii_case("<local>") {
            push_unique("localhost");
            push_unique("127.0.0.1");
            push_unique("::1");
            continue;
        }
        // Normalize wildcard prefixes like "*.local" -> ".local" for wider CLI compatibility
        if let Some(rest) = token.strip_prefix("*.") {
            if !rest.is_empty() {
                push_unique(&format!(".{rest}"));
                continue;
            }
        }
        push_unique(token);
    }

    // Always ensure loopback, RFC1918 LAN, Tailscale CGNAT, and *.local never route through a proxy
    for entry in [
        "localhost",
        "127.0.0.1",
        "::1",
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "100.64.0.0/10",
        "*.local",
    ] {
        push_unique(entry);
    }

    entries.join(",")
}

/// Reads current system proxy status with embedded userinfo passwords and sensitive
/// query parameter values redacted for safe display, IPC responses, events, and logging.
pub fn read_windows_proxy_status() -> WindowsProxyStatus {
    read_windows_proxy_status_raw().redacted()
}

/// Reads unredacted Windows WinINET Registry & WinHTTP PAC proxy configuration strictly
/// for internal change detection and injecting env vars into the official `agy` child process.
#[cfg(windows)]
pub(crate) fn read_windows_proxy_status_raw() -> WindowsProxyStatus {
    let reg = read_wininet_registry();
    let no_proxy = parse_proxy_override(&reg.override_list);

    if reg.proxy_enable && !reg.proxy_server.trim().is_empty() {
        let (resolved_http, resolved_https) = parse_proxy_server(&reg.proxy_server);
        if !resolved_http.is_empty() || !resolved_https.is_empty() {
            return WindowsProxyStatus {
                enabled: true,
                server: reg.proxy_server,
                override_list: reg.override_list,
                auto_config_url: reg.auto_config_url,
                resolved_http,
                resolved_https,
                resolved_no_proxy: no_proxy,
                source: "wininet_manual".to_string(),
            };
        }
    }

    // Try WinHTTP PAC / WPAD resolution when AutoConfigURL or WPAD is active
    if let Some((pac_proxy, source, pac_url)) = resolve_winhttp_pac(&reg.auto_config_url) {
        let (resolved_http, resolved_https) = parse_proxy_server(&pac_proxy);
        if !resolved_http.is_empty() || !resolved_https.is_empty() {
            return WindowsProxyStatus {
                enabled: true,
                server: pac_proxy,
                override_list: reg.override_list,
                auto_config_url: if !reg.auto_config_url.is_empty() {
                    reg.auto_config_url
                } else {
                    pac_url
                },
                resolved_http,
                resolved_https,
                resolved_no_proxy: no_proxy,
                source,
            };
        }
    }

    WindowsProxyStatus {
        enabled: false,
        server: reg.proxy_server,
        override_list: reg.override_list,
        auto_config_url: reg.auto_config_url,
        resolved_http: String::new(),
        resolved_https: String::new(),
        resolved_no_proxy: no_proxy,
        source: "direct".to_string(),
    }
}

#[cfg(not(windows))]
pub(crate) fn read_windows_proxy_status_raw() -> WindowsProxyStatus {
    let http = std::env::var("HTTP_PROXY")
        .or_else(|_| std::env::var("http_proxy"))
        .unwrap_or_default();
    let https = std::env::var("HTTPS_PROXY")
        .or_else(|_| std::env::var("https_proxy"))
        .unwrap_or_default();
    let no_proxy_raw = std::env::var("NO_PROXY")
        .or_else(|_| std::env::var("no_proxy"))
        .unwrap_or_default();
    let enabled = !http.trim().is_empty() || !https.trim().is_empty();
    let server = if !https.is_empty() {
        https.clone()
    } else {
        http.clone()
    };

    WindowsProxyStatus {
        enabled,
        server,
        override_list: no_proxy_raw.clone(),
        auto_config_url: String::new(),
        resolved_http: http,
        resolved_https: https,
        resolved_no_proxy: parse_proxy_override(&no_proxy_raw),
        source: if enabled { "env" } else { "direct" }.to_string(),
    }
}

#[cfg(windows)]
#[derive(Default)]
struct WinInetRegistryValues {
    proxy_enable: bool,
    proxy_server: String,
    override_list: String,
    auto_config_url: String,
}

#[cfg(windows)]
fn to_wide_null(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

#[cfg(windows)]
fn read_wininet_registry() -> WinInetRegistryValues {
    use std::ptr;
    use windows_sys::Win32::System::Registry::{
        RegCloseKey, RegOpenKeyExW, HKEY, HKEY_CURRENT_USER, KEY_READ,
    };

    let subkey = to_wide_null(r"Software\Microsoft\Windows\CurrentVersion\Internet Settings");
    let mut hkey: HKEY = ptr::null_mut();
    let status = unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_READ, &mut hkey) };
    if status != 0 {
        return WinInetRegistryValues::default();
    }

    let values = WinInetRegistryValues {
        proxy_enable: reg_read_dword(hkey, "ProxyEnable").unwrap_or(0) != 0,
        proxy_server: reg_read_string(hkey, "ProxyServer").unwrap_or_default(),
        override_list: reg_read_string(hkey, "ProxyOverride").unwrap_or_default(),
        auto_config_url: reg_read_string(hkey, "AutoConfigURL").unwrap_or_default(),
    };

    unsafe {
        RegCloseKey(hkey);
    }

    values
}

#[cfg(windows)]
fn reg_read_dword(hkey: windows_sys::Win32::System::Registry::HKEY, name: &str) -> Option<u32> {
    use windows_sys::Win32::System::Registry::{RegQueryValueExW, REG_DWORD};

    let wname = to_wide_null(name);
    let mut value: u32 = 0;
    let mut val_type: u32 = 0;
    let mut size: u32 = std::mem::size_of::<u32>() as u32;
    let status = unsafe {
        RegQueryValueExW(
            hkey,
            wname.as_ptr(),
            std::ptr::null_mut(),
            &mut val_type,
            (&mut value as *mut u32).cast::<u8>(),
            &mut size,
        )
    };
    if status == 0 && val_type == REG_DWORD {
        Some(value)
    } else {
        None
    }
}

#[cfg(windows)]
fn reg_read_string(hkey: windows_sys::Win32::System::Registry::HKEY, name: &str) -> Option<String> {
    use windows_sys::Win32::System::Registry::{RegQueryValueExW, REG_EXPAND_SZ, REG_SZ};

    let wname = to_wide_null(name);
    let mut val_type: u32 = 0;
    let mut size: u32 = 0;
    let status = unsafe {
        RegQueryValueExW(
            hkey,
            wname.as_ptr(),
            std::ptr::null_mut(),
            &mut val_type,
            std::ptr::null_mut(),
            &mut size,
        )
    };
    if status != 0 || size == 0 || (val_type != REG_SZ && val_type != REG_EXPAND_SZ) {
        return None;
    }

    let u16_len = (size as usize).div_ceil(2);
    let mut buf = vec![0u16; u16_len];
    let mut actual_size = (buf.len() * 2) as u32;
    let status = unsafe {
        RegQueryValueExW(
            hkey,
            wname.as_ptr(),
            std::ptr::null_mut(),
            &mut val_type,
            buf.as_mut_ptr().cast::<u8>(),
            &mut actual_size,
        )
    };
    if status != 0 {
        return None;
    }

    let end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    Some(String::from_utf16_lossy(&buf[..end]).trim().to_string())
}

#[cfg(windows)]
unsafe fn wide_ptr_to_string(ptr: *mut u16) -> String {
    if ptr.is_null() {
        return String::new();
    }
    let mut len = 0usize;
    while *ptr.add(len) != 0 {
        len += 1;
    }
    String::from_utf16_lossy(std::slice::from_raw_parts(ptr, len))
}

#[cfg(windows)]
fn resolve_winhttp_pac(known_pac_url: &str) -> Option<(String, String, String)> {
    use std::ptr;
    use windows_sys::Win32::Foundation::GlobalFree;
    use windows_sys::Win32::Networking::WinHttp::{
        WinHttpCloseHandle, WinHttpGetIEProxyConfigForCurrentUser, WinHttpGetProxyForUrl,
        WinHttpOpen, WinHttpSetTimeouts, WINHTTP_ACCESS_TYPE_NO_PROXY,
        WINHTTP_AUTOPROXY_AUTO_DETECT, WINHTTP_AUTOPROXY_CONFIG_URL, WINHTTP_AUTOPROXY_OPTIONS,
        WINHTTP_AUTO_DETECT_TYPE_DHCP, WINHTTP_AUTO_DETECT_TYPE_DNS_A,
        WINHTTP_CURRENT_USER_IE_PROXY_CONFIG, WINHTTP_PROXY_INFO,
    };

    let mut ie_cfg: WINHTTP_CURRENT_USER_IE_PROXY_CONFIG = unsafe { std::mem::zeroed() };
    let got_ie = unsafe { WinHttpGetIEProxyConfigForCurrentUser(&mut ie_cfg) } != 0;

    let auto_detect = got_ie && ie_cfg.fAutoDetect != 0;
    let ie_pac_url = if got_ie {
        unsafe { wide_ptr_to_string(ie_cfg.lpszAutoConfigUrl) }
    } else {
        String::new()
    };

    // Free WinHTTP-allocated strings from ie_cfg immediately after reading them
    if got_ie {
        unsafe {
            if !ie_cfg.lpszAutoConfigUrl.is_null() {
                GlobalFree(ie_cfg.lpszAutoConfigUrl as _);
            }
            if !ie_cfg.lpszProxy.is_null() {
                GlobalFree(ie_cfg.lpszProxy as _);
            }
            if !ie_cfg.lpszProxyBypass.is_null() {
                GlobalFree(ie_cfg.lpszProxyBypass as _);
            }
        }
    }

    let effective_pac = if !known_pac_url.trim().is_empty() {
        known_pac_url.trim().to_string()
    } else {
        ie_pac_url
    };

    if effective_pac.is_empty() && !auto_detect {
        return None;
    }

    let agent = to_wide_null("AntigravityDesktop/0.1");
    let session = unsafe {
        WinHttpOpen(
            agent.as_ptr(),
            WINHTTP_ACCESS_TYPE_NO_PROXY,
            ptr::null(),
            ptr::null(),
            0,
        )
    };
    if session.is_null() {
        return None;
    }

    // Bound DNS resolve, connect, send, and receive timeouts (ms) for WPAD/PAC lookups.
    if unsafe { WinHttpSetTimeouts(session, 2_000, 2_000, 2_000, 3_000) } == 0 {
        tracing::debug!("WinHttpSetTimeouts failed during PAC lookup");
    }

    let target_url = to_wide_null("https://daily-cloudcode-pa.googleapis.com");
    let pac_wide = if !effective_pac.is_empty() {
        Some(to_wide_null(&effective_pac))
    } else {
        None
    };

    let mut opts: WINHTTP_AUTOPROXY_OPTIONS = unsafe { std::mem::zeroed() };
    let source = if let Some(ref pw) = pac_wide {
        opts.dwFlags = WINHTTP_AUTOPROXY_CONFIG_URL;
        opts.lpszAutoConfigUrl = pw.as_ptr();
        "winhttp_pac".to_string()
    } else {
        opts.dwFlags = WINHTTP_AUTOPROXY_AUTO_DETECT;
        opts.dwAutoDetectFlags = WINHTTP_AUTO_DETECT_TYPE_DHCP | WINHTTP_AUTO_DETECT_TYPE_DNS_A;
        "wpad".to_string()
    };
    opts.fAutoLogonIfChallenged = 0;

    let mut proxy_info: WINHTTP_PROXY_INFO = unsafe { std::mem::zeroed() };
    let ok =
        unsafe { WinHttpGetProxyForUrl(session, target_url.as_ptr(), &mut opts, &mut proxy_info) };

    let resolved = if ok != 0 && !proxy_info.lpszProxy.is_null() {
        let raw = unsafe { wide_ptr_to_string(proxy_info.lpszProxy) };
        if raw.trim().is_empty() {
            None
        } else {
            Some((raw, source, effective_pac))
        }
    } else {
        None
    };

    unsafe {
        if !proxy_info.lpszProxy.is_null() {
            GlobalFree(proxy_info.lpszProxy as _);
        }
        if !proxy_info.lpszProxyBypass.is_null() {
            GlobalFree(proxy_info.lpszProxyBypass as _);
        }
        WinHttpCloseHandle(session);
    }

    resolved
}

/// Spawns a background watcher that monitors Windows WinINET Registry changes,
/// emits `"windows-proxy-changed"` Tauri events, and notifies the local `agy-bridge`
/// via `POST /api/v1/system/proxy/reload`.
pub fn spawn_windows_proxy_watcher(
    app: AppHandle,
    sidecar: Arc<SidecarManager>,
    shutdown: Arc<AtomicBool>,
) {
    std::thread::Builder::new()
        .name("windows-proxy-watcher".to_string())
        .spawn(move || {
            let mut last = read_windows_proxy_status_raw();

            #[cfg(windows)]
            {
                use std::ptr;
                use windows_sys::Win32::Foundation::{CloseHandle, WAIT_OBJECT_0};
                use windows_sys::Win32::System::Registry::{
                    RegCloseKey, RegNotifyChangeKeyValue, RegOpenKeyExW, HKEY, HKEY_CURRENT_USER,
                    KEY_NOTIFY, KEY_READ, REG_NOTIFY_CHANGE_LAST_SET,
                };
                use windows_sys::Win32::System::Threading::{
                    CreateEventW, ResetEvent, WaitForSingleObject,
                };

                let subkey =
                    to_wide_null(r"Software\Microsoft\Windows\CurrentVersion\Internet Settings");
                let mut hkey: HKEY = ptr::null_mut();
                let opened = unsafe {
                    RegOpenKeyExW(
                        HKEY_CURRENT_USER,
                        subkey.as_ptr(),
                        0,
                        KEY_READ | KEY_NOTIFY,
                        &mut hkey,
                    )
                };
                let event = unsafe { CreateEventW(ptr::null(), 1, 0, ptr::null()) };

                if opened == 0 && !event.is_null() {
                    let mut armed = false;
                    while !shutdown.load(Ordering::Relaxed) {
                        if !armed {
                            unsafe {
                                ResetEvent(event);
                            }
                            let reg_res = unsafe {
                                RegNotifyChangeKeyValue(
                                    hkey,
                                    0,
                                    REG_NOTIFY_CHANGE_LAST_SET,
                                    event,
                                    1,
                                )
                            };
                            if reg_res != 0 {
                                std::thread::sleep(Duration::from_secs(2));
                                check_and_notify_proxy_change(&app, &sidecar, &mut last);
                                continue;
                            }
                            armed = true;
                        }

                        let wait = unsafe { WaitForSingleObject(event, 1000) };
                        if wait == WAIT_OBJECT_0 {
                            armed = false;
                            // Debounce rapid multi-value Registry updates
                            std::thread::sleep(Duration::from_millis(250));
                            check_and_notify_proxy_change(&app, &sidecar, &mut last);
                        }
                    }

                    unsafe {
                        CloseHandle(event);
                        RegCloseKey(hkey);
                    }
                    return;
                } else {
                    if !event.is_null() {
                        unsafe {
                            CloseHandle(event);
                        }
                    }
                    if opened == 0 {
                        unsafe {
                            RegCloseKey(hkey);
                        }
                    }
                }
            }

            // Fallback polling loop if Registry notification couldn't be armed or on non-Windows
            while !shutdown.load(Ordering::Relaxed) {
                std::thread::sleep(Duration::from_secs(3));
                if shutdown.load(Ordering::Relaxed) {
                    break;
                }
                check_and_notify_proxy_change(&app, &sidecar, &mut last);
            }
        })
        .ok();
}

fn check_and_notify_proxy_change(
    app: &AppHandle,
    sidecar: &Arc<SidecarManager>,
    last: &mut WindowsProxyStatus,
) {
    let current = read_windows_proxy_status_raw();
    if current == *last {
        return;
    }
    let redacted = current.redacted();
    tracing::info!(
        enabled = redacted.enabled,
        source = %redacted.source,
        https = %redacted.resolved_https,
        pac = %redacted.auto_config_url,
        "Windows system proxy changed"
    );
    *last = current;
    let _ = app.emit("windows-proxy-changed", &redacted);

    let sidecar_clone = Arc::clone(sidecar);
    tauri::async_runtime::spawn(async move {
        if let Err(err) = sidecar_clone.notify_proxy_reload(false).await {
            tracing::debug!("Notify local bridge proxy reload skipped/failed: {err}");
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_plain_and_protocol_proxy_servers() {
        assert_eq!(
            parse_proxy_server("127.0.0.1:7897"),
            (
                "http://127.0.0.1:7897".to_string(),
                "http://127.0.0.1:7897".to_string()
            )
        );
        assert_eq!(
            parse_proxy_server("http://127.0.0.1:7897"),
            (
                "http://127.0.0.1:7897".to_string(),
                "http://127.0.0.1:7897".to_string()
            )
        );
        assert_eq!(
            parse_proxy_server("http=127.0.0.1:8080;https=127.0.0.1:8443"),
            (
                "http://127.0.0.1:8080".to_string(),
                "http://127.0.0.1:8443".to_string()
            )
        );
        assert_eq!(
            parse_proxy_server("socks=127.0.0.1:7891"),
            (
                "socks5://127.0.0.1:7891".to_string(),
                "socks5://127.0.0.1:7891".to_string()
            )
        );
        assert_eq!(
            parse_proxy_server("PROXY 127.0.0.1:7897; DIRECT"),
            (
                "http://127.0.0.1:7897".to_string(),
                "http://127.0.0.1:7897".to_string()
            )
        );
        assert_eq!(parse_proxy_server("DIRECT"), (String::new(), String::new()));
    }

    #[test]
    fn converts_proxy_override_to_no_proxy_with_loopback() {
        let out = parse_proxy_override("localhost;127.*;10.*;*.local;<local>");
        let parts: Vec<&str> = out.split(',').collect();
        assert!(parts.contains(&"localhost"));
        assert!(parts.contains(&"127.0.0.1"));
        assert!(parts.contains(&"::1"));
        assert!(parts.contains(&"127.*"));
        assert!(parts.contains(&"10.*"));
        assert!(parts.contains(&".local"));

        // Even empty override must still include loopback, RFC1918 LAN, Tailscale CGNAT, and *.local
        assert_eq!(
            parse_proxy_override(""),
            "localhost,127.0.0.1,::1,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,100.64.0.0/10,*.local"
        );
    }

    #[test]
    fn parses_pac_direct_precedence_and_extended_schemes() {
        assert_eq!(
            parse_proxy_server("DIRECT; PROXY 127.0.0.1:7897"),
            (String::new(), String::new())
        );
        assert_eq!(
            parse_proxy_server("direct ; HTTPS proxy.example:443"),
            (String::new(), String::new())
        );
        assert_eq!(
            parse_proxy_server("; DIRECT; PROXY 127.0.0.1:7897"),
            (String::new(), String::new())
        );
        assert_eq!(
            parse_proxy_server("HTTP 127.0.0.1:8080; DIRECT"),
            (
                "http://127.0.0.1:8080".to_string(),
                "http://127.0.0.1:8080".to_string()
            )
        );
        assert_eq!(
            parse_proxy_server("HTTPS proxy.example:443; DIRECT"),
            (
                "https://proxy.example:443".to_string(),
                "https://proxy.example:443".to_string()
            )
        );
        assert_eq!(
            parse_proxy_server("SOCKS4 127.0.0.1:1080"),
            (
                "socks4://127.0.0.1:1080".to_string(),
                "socks4://127.0.0.1:1080".to_string()
            )
        );
        assert_eq!(
            parse_proxy_server("SOCKS5H 127.0.0.1:1081"),
            (
                "socks5h://127.0.0.1:1081".to_string(),
                "socks5h://127.0.0.1:1081".to_string()
            )
        );
    }

    #[test]
    fn redacts_proxy_userinfo_passwords_and_sensitive_query_params() {
        assert_eq!(
            redact_proxy_url("http://alice:s3cr3t@proxy.example:8080"),
            "http://alice:***@proxy.example:8080"
        );
        assert_eq!(
            redact_proxy_url("http://alice:p@ss:word@proxy.example:8080"),
            "http://alice:***@proxy.example:8080"
        );
        assert_eq!(
            redact_proxy_url("http://:onlysecret@proxy.example:8080"),
            "http://***@proxy.example:8080"
        );
        assert_eq!(
            redact_proxy_url(
                "https://alice:pw@pac.example/proxy.pac?token=t1&key=k1&password=p1&pass=p2&auth=a1&secret=s1&sig=g1&Signature=g2&env=prod#top"
            ),
            "https://alice:***@pac.example/proxy.pac?token=***&key=***&password=***&pass=***&auth=***&secret=***&sig=***&Signature=***&env=prod#top"
        );
        assert_eq!(
            redact_proxy_url("http://127.0.0.1:7897"),
            "http://127.0.0.1:7897"
        );

        let status = WindowsProxyStatus {
            enabled: true,
            server: "http=alice:pw1@127.0.0.1:8080;https=bob:pw2@127.0.0.1:8443".to_string(),
            override_list: "localhost".to_string(),
            auto_config_url: "https://pac.example/wpad.dat?token=secret123&v=2".to_string(),
            resolved_http: "http://alice:pw1@127.0.0.1:8080".to_string(),
            resolved_https: "http://:pw2@127.0.0.1:8443".to_string(),
            resolved_no_proxy: "localhost".to_string(),
            source: "wininet_manual".to_string(),
        };
        let redacted = status.redacted();
        assert_eq!(
            redacted.server,
            "http=alice:***@127.0.0.1:8080; https=bob:***@127.0.0.1:8443"
        );
        assert_eq!(
            redacted.auto_config_url,
            "https://pac.example/wpad.dat?token=***&v=2"
        );
        assert_eq!(redacted.resolved_http, "http://alice:***@127.0.0.1:8080");
        assert_eq!(redacted.resolved_https, "http://***@127.0.0.1:8443");

        assert_eq!(
            redact_urls_in_text("proxy updated HTTPS_PROXY=http://u:secret@10.0.0.2:7897 ok"),
            "proxy updated HTTPS_PROXY=http://u:***@10.0.0.2:7897 ok"
        );
    }

    #[test]
    fn live_windows_proxy_read_returns_well_formed_status() {
        let status = read_windows_proxy_status();
        assert!(status.resolved_no_proxy.contains("localhost"));
        assert!(status.resolved_no_proxy.contains("127.0.0.1"));
        assert!(!status.source.is_empty());
    }
}
