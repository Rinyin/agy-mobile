use std::ffi::OsString;
use std::net::Ipv4Addr;
use std::path::{Component, Path, PathBuf};

/// Checks whether a path points to or resides inside the forbidden `~/.gemini`
/// (`%USERPROFILE%\.gemini`) directory, or uses an embedded NUL byte or unsupported
/// Windows device namespace.
///
/// Enforced case-insensitively on Windows (and also handles forward/backward
/// slashes, `~`, `%USERPROFILE%`, `\\?\` / `\\.\` / `//?/` / `//./` / UNC prefixes,
/// NTFS alternate data stream suffixes, trailing dot/space normalization variants,
/// traversal segments, and symlink/junction targets including non-existent leaf tails).
pub fn is_gemini_path(path: &Path) -> bool {
    let raw = path.to_string_lossy();
    if raw.contains('\0') {
        return true;
    }
    let ns_raw = match normalize_windows_namespace(&raw) {
        Ok(s) => s,
        Err(_) => return true,
    };
    if has_raw_gemini_segment(&raw) || has_raw_gemini_segment(&ns_raw) {
        return true;
    }

    let expanded = expand_user_prefix(&ns_raw);
    let expanded_str = expanded.to_string_lossy();
    let ns_expanded = match normalize_windows_namespace(&expanded_str) {
        Ok(s) => s,
        Err(_) => return true,
    };
    if has_raw_gemini_segment(&ns_expanded) {
        return true;
    }

    let candidate = PathBuf::from(&ns_expanded);
    if check_gemini_components(&candidate) {
        return true;
    }

    if check_canonical_with_missing_tail(&candidate) {
        return true;
    }

    if has_parent_dir_segment(&ns_expanded) {
        let mut prefix = PathBuf::new();
        for comp in candidate.components() {
            if matches!(comp, Component::ParentDir)
                && !prefix.as_os_str().is_empty()
                && check_canonical_with_missing_tail(&prefix)
            {
                return true;
            }
            prefix.push(comp.as_os_str());
        }
        let lex = normalize_lexical(&candidate);
        if check_canonical_with_missing_tail(&lex) {
            return true;
        }
    }

    false
}

fn expand_user_prefix(raw: &str) -> PathBuf {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return PathBuf::new();
    }

    let normalized = trimmed.replace('/', std::path::MAIN_SEPARATOR_STR);
    let lower = normalized.to_ascii_lowercase();

    if let Some(home) = user_home_dir() {
        if trimmed == "~" {
            return home;
        }
        if let Some(rest) = trimmed.strip_prefix("~/").or_else(|| trimmed.strip_prefix("~\\")) {
            return home.join(rest.trim_start_matches(['/', '\\']));
        }
        if lower == "%userprofile%" {
            return home;
        }
        if lower.starts_with("%userprofile%\\") || lower.starts_with("%userprofile%/") {
            let rest = &normalized["%userprofile%\\".len()..];
            return home.join(rest.trim_start_matches(['/', '\\']));
        }
    }

    PathBuf::from(trimmed)
}

fn normalize_windows_namespace(raw: &str) -> Result<String, ()> {
    if raw.contains('\0') {
        return Err(());
    }
    let normalized = raw.replace('/', "\\");
    if let Some(rest) = normalized
        .strip_prefix(r"\\?\")
        .or_else(|| normalized.strip_prefix(r"\\.\"))
    {
        if rest
            .as_bytes()
            .get(..4)
            .map(|b| b.eq_ignore_ascii_case(br"UNC\"))
            .unwrap_or(false)
        {
            let unc_rest = &rest[4..];
            let mut parts = unc_rest.split('\\');
            let server = parts.next().unwrap_or("");
            let share = parts.next().unwrap_or("");
            if server.is_empty() || share.is_empty() {
                return Err(());
            }
            return Ok(format!(r"\\{unc_rest}"));
        }
        let bytes = rest.as_bytes();
        if bytes.len() < 3
            || !bytes[0].is_ascii_alphabetic()
            || bytes[1] != b':'
            || bytes[2] != b'\\'
        {
            return Err(());
        }
        return Ok(rest.to_string());
    }
    Ok(raw.to_string())
}

fn is_windows_drive_prefix(seg: &str) -> bool {
    let b = seg.as_bytes();
    b.len() == 2 && b[0].is_ascii_alphabetic() && b[1] == b':'
}

fn has_ntfs_ads(s: &str) -> bool {
    for (idx, seg) in s.split(['/', '\\']).enumerate() {
        if idx == 0 && is_windows_drive_prefix(seg) {
            continue;
        }
        if seg.contains(':') {
            return true;
        }
    }
    false
}

fn has_parent_dir_segment(s: &str) -> bool {
    s.split(['/', '\\']).any(|seg| seg == "..")
}

fn segment_is_gemini(seg: &str) -> bool {
    let base = seg.split(':').next().unwrap_or(seg);
    let trimmed = base.trim_end_matches(|c| c == '.' || c == ' ');
    trimmed.eq_ignore_ascii_case(".gemini")
}

fn has_raw_gemini_segment(s: &str) -> bool {
    s.split(['/', '\\']).any(segment_is_gemini)
}

fn strip_windows_verbatim_prefix(p: &Path) -> PathBuf {
    let s = p.to_string_lossy();
    match normalize_windows_namespace(&s) {
        Ok(norm) => PathBuf::from(norm),
        Err(_) => p.to_path_buf(),
    }
}

fn check_canonical_with_missing_tail(path: &Path) -> bool {
    let mut missing_tail: Vec<OsString> = Vec::new();
    let mut cursor: &Path = path;

    loop {
        if let Ok(canon) = std::fs::canonicalize(cursor) {
            let canon_str = canon.to_string_lossy();
            let mut combined = match normalize_windows_namespace(&canon_str) {
                Ok(s) => PathBuf::from(s),
                Err(_) => return true,
            };
            for part in missing_tail.iter().rev() {
                if segment_is_gemini(&part.to_string_lossy()) {
                    return true;
                }
                combined.push(part);
            }
            return check_gemini_components(&combined);
        }

        if let Ok(target) = std::fs::read_link(cursor) {
            let target_str = target.to_string_lossy();
            let target_norm = match normalize_windows_namespace(&target_str) {
                Ok(s) => s,
                Err(_) => return true,
            };
            if has_raw_gemini_segment(&target_norm) {
                return true;
            }
        }

        let last = match cursor.components().next_back() {
            Some(c) => c.as_os_str().to_os_string(),
            None => return false,
        };
        let parent = match cursor.parent() {
            Some(p) if p != cursor && !p.as_os_str().is_empty() => p,
            _ => return false,
        };
        missing_tail.push(last);
        cursor = parent;
    }
}

fn normalize_lexical(path: &Path) -> PathBuf {
    let stripped = strip_windows_verbatim_prefix(path);
    let mut out = PathBuf::new();
    for comp in stripped.components() {
        match comp {
            Component::CurDir => {}
            Component::ParentDir => {
                out.pop();
            }
            other => out.push(other.as_os_str()),
        }
    }
    out
}

fn check_gemini_components(path: &Path) -> bool {
    if has_raw_gemini_segment(&path.to_string_lossy()) {
        return true;
    }
    let norm = normalize_lexical(path);
    if let Some(home) = user_home_dir() {
        let home_norm = normalize_lexical(&home);
        let gemini_root = home_norm.join(".gemini");
        if path_is_same_or_inside(&norm, &gemini_root) {
            return true;
        }
        if let Ok(home_canon) = std::fs::canonicalize(&home_norm) {
            let canon_gemini = normalize_lexical(&home_canon).join(".gemini");
            if path_is_same_or_inside(&norm, &canon_gemini) {
                return true;
            }
        }
    }

    // Defense in depth: reject any explicit `.gemini` directory segment (including Windows
    // NTFS alternate data stream suffixes and trailing dot/space normalization variants).
    for comp in norm.components() {
        if let Component::Normal(seg) = comp {
            if segment_is_gemini(&seg.to_string_lossy()) {
                return true;
            }
        }
    }

    false
}

fn path_is_same_or_inside(candidate: &Path, root: &Path) -> bool {
    let c_str = normalize_for_compare(candidate);
    let r_str = normalize_for_compare(root);
    if c_str.is_empty() || r_str.is_empty() {
        return false;
    }
    if c_str == r_str {
        return true;
    }
    let sep = if cfg!(windows) { '\\' } else { '/' };
    let prefix = if r_str.ends_with(sep) {
        r_str
    } else {
        format!("{r_str}{sep}")
    };
    c_str.starts_with(&prefix)
}

fn normalize_for_compare(p: &Path) -> String {
    let s = p.to_string_lossy().replace('/', std::path::MAIN_SEPARATOR_STR);
    let trimmed = s.trim_end_matches(std::path::MAIN_SEPARATOR);
    if cfg!(windows) {
        trimmed.to_ascii_lowercase()
    } else {
        trimmed.to_string()
    }
}

/// Validates a user-supplied filesystem path, strictly forbidding `~/.gemini` / `%USERPROFILE%\.gemini`,
/// embedded NUL bytes, unknown Windows device namespaces, raw `..` traversal components, and NTFS ADS (`:`).
pub fn validate_safe_user_path(raw: &str) -> Result<PathBuf, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Path must not be empty.".to_string());
    }
    if trimmed.contains('\0') {
        return Err("Path must not contain NUL bytes.".to_string());
    }
    let ns_raw = normalize_windows_namespace(trimmed)
        .map_err(|_| "Unsupported or unsafe Windows device path namespace.".to_string())?;
    if has_parent_dir_segment(&ns_raw) {
        return Err("Path traversal ('..') segments are not allowed.".to_string());
    }
    if has_ntfs_ads(&ns_raw) {
        return Err("NTFS alternate data stream paths (':') are not allowed.".to_string());
    }
    let expanded = expand_user_prefix(&ns_raw);
    let expanded_str = expanded.to_string_lossy();
    let ns_expanded = normalize_windows_namespace(&expanded_str)
        .map_err(|_| "Unsupported or unsafe Windows device path namespace.".to_string())?;
    if has_parent_dir_segment(&ns_expanded) {
        return Err("Path traversal ('..') segments are not allowed.".to_string());
    }
    if has_ntfs_ads(&ns_expanded) {
        return Err("NTFS alternate data stream paths (':') are not allowed.".to_string());
    }
    let p = PathBuf::from(ns_expanded);
    if is_gemini_path(&p) {
        return Err(
            "Access to ~/.gemini (%USERPROFILE%\\.gemini) is strictly forbidden for agy ToS compliance."
                .to_string(),
        );
    }
    Ok(p)
}

pub fn user_home_dir() -> Option<PathBuf> {
    #[cfg(windows)]
    {
        if let Ok(up) = std::env::var("USERPROFILE") {
            let trimmed = up.trim();
            if !trimmed.is_empty() {
                return Some(PathBuf::from(trimmed));
            }
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        let trimmed = home.trim();
        if !trimmed.is_empty() {
            return Some(PathBuf::from(trimmed));
        }
    }
    None
}

/// Returns `%APPDATA%\agy-desktop` on Windows (or XDG data dir on non-Windows).
/// Never resides under `~/.gemini`.
pub fn app_data_dir() -> Result<PathBuf, String> {
    #[cfg(windows)]
    {
        if let Ok(appdata) = std::env::var("APPDATA") {
            let trimmed = appdata.trim();
            if !trimmed.is_empty() {
                return Ok(PathBuf::from(trimmed).join("agy-desktop"));
            }
        }
        if let Some(home) = user_home_dir() {
            return Ok(home.join("AppData").join("Roaming").join("agy-desktop"));
        }
    }
    #[cfg(not(windows))]
    {
        if let Ok(xdg) = std::env::var("XDG_DATA_HOME") {
            let trimmed = xdg.trim();
            if !trimmed.is_empty() {
                return Ok(PathBuf::from(trimmed).join("agy-desktop"));
            }
        }
        if let Some(home) = user_home_dir() {
            return Ok(home.join(".local").join("share").join("agy-desktop"));
        }
    }
    Err("Unable to resolve user application data directory.".to_string())
}

/// Validates that a `host:port` bind address never uses wildcard interfaces (`0.0.0.0`, `::`, `*`).
pub fn validate_listen_addr(addr: &str) -> Result<(), String> {
    let trimmed = addr.trim();
    if trimmed.is_empty() {
        return Err("Listen address must not be empty.".to_string());
    }

    let (host, port_str) = split_host_port(trimmed)
        .ok_or_else(|| format!("Invalid listen address {trimmed:?}: expected host:port"))?;

    let port: u16 = port_str
        .parse()
        .map_err(|_| format!("Invalid port in listen address {trimmed:?}"))?;
    if port == 0 {
        return Err(format!("Listen address {trimmed:?} must use a non-zero port."));
    }

    if is_forbidden_wildcard_host(host) {
        return Err(format!(
            "Refusing to bind wildcard address {trimmed:?} (0.0.0.0 / :: is forbidden)."
        ));
    }

    Ok(())
}

pub fn is_forbidden_wildcard_host(host: &str) -> bool {
    let h = host.trim().trim_start_matches('[').trim_end_matches(']');
    if h.is_empty() || h == "*" || h == "0.0.0.0" || h == "::" {
        return true;
    }
    if let Ok(ip) = h.parse::<std::net::IpAddr>() {
        return ip.is_unspecified();
    }
    false
}

fn split_host_port(addr: &str) -> Option<(&str, &str)> {
    if let Some(rest) = addr.strip_prefix('[') {
        let close = rest.find(']')?;
        let host = &rest[..close];
        let after = &rest[close + 1..];
        let port = after.strip_prefix(':')?;
        Some((host, port))
    } else {
        let idx = addr.rfind(':')?;
        let host = &addr[..idx];
        let port = &addr[idx + 1..];
        if host.contains(':') {
            // Bare IPv6 without brackets
            return None;
        }
        Some((host, port))
    }
}

pub fn is_tailscale_cgnat(ip: Ipv4Addr) -> bool {
    let [a, b, _, _] = ip.octets();
    a == 100 && (64..=127).contains(&b)
}

pub fn is_rfc1918(ip: Ipv4Addr) -> bool {
    let [a, b, _, _] = ip.octets();
    a == 10 || (a == 172 && (16..=31).contains(&b)) || (a == 192 && b == 168)
}

/// Filters Clash/Mihomo/sing-box FakeIP benchmark range (`198.18.0.0/15`).
pub fn is_fake_ip_range(ip: Ipv4Addr) -> bool {
    let [a, b, _, _] = ip.octets();
    a == 198 && (b == 18 || b == 19)
}

/// Identifies Windows/Linux virtual, TUN, VPN-proxy, hypervisor, and container adapters
/// that should NOT be selected as the physical LAN pairing IP.
pub fn is_virtual_adapter_name(name: &str) -> bool {
    let lower = name.trim().to_ascii_lowercase();
    if lower.is_empty() {
        return false;
    }
    // Tailscale adapters are explicitly handled via CGNAT priority, never treated as junk.
    if lower.contains("tailscale") {
        return false;
    }

    const VIRTUAL_TOKENS: &[&str] = &[
        "meta",
        "mihomo",
        "clash",
        "sing-box",
        "wintun",
        "vmnet",
        "vmware",
        "hyper-v",
        "vethernet",
        "wsl",
        "loopback",
        "virtualbox",
        "vbox",
        "docker",
        "podman",
        "virbr",
        "veth",
        "br-",
        "cni",
        "flannel",
        "kube",
        "teredo",
        "isatap",
        "bluetooth",
        "npcap",
    ];

    VIRTUAL_TOKENS.iter().any(|tok| lower.contains(tok))
}

/// Pure, deterministic selector returning ALL reachable non-virtual private IPv4 addresses:
/// 1. Tailscale CGNAT (`100.64.0.0/10`) first
/// 2. All non-virtual physical LAN RFC1918 (`10/8`, `172.16/12`, `192.168/16`), excluding `198.18/15` & virtual NICs
/// Deduplicated preserving priority order.
pub fn select_all_private_ipv4s(candidates: &[(String, Ipv4Addr)]) -> Vec<(Ipv4Addr, &'static str)> {
    let mut tailscale_ips: Vec<(Ipv4Addr, &'static str)> = Vec::new();
    let mut lan_ips: Vec<(Ipv4Addr, &'static str)> = Vec::new();
    let mut seen: std::collections::HashSet<Ipv4Addr> = std::collections::HashSet::new();

    for (name, ip) in candidates {
        if ip.is_loopback() || ip.is_link_local() || ip.is_unspecified() || ip.is_multicast() {
            continue;
        }
        if is_fake_ip_range(*ip) {
            continue;
        }
        if is_tailscale_cgnat(*ip) {
            if seen.insert(*ip) {
                tailscale_ips.push((*ip, "tailscale"));
            }
            continue;
        }
        if is_virtual_adapter_name(name) {
            continue;
        }
        if is_rfc1918(*ip) && seen.insert(*ip) {
            lan_ips.push((*ip, "lan"));
        }
    }

    tailscale_ips.extend(lan_ips);
    tailscale_ips
}

/// Pure, deterministic private IP selector:
/// 1. Tailscale CGNAT (`100.64.0.0/10`)
/// 2. Non-virtual physical LAN RFC1918 (`10/8`, `172.16/12`, `192.168/16`), excluding `198.18/15` & virtual NICs
/// 3. `None` (caller falls back cleanly to `127.0.0.1`)
pub fn select_best_private_ipv4(candidates: &[(String, Ipv4Addr)]) -> Option<(Ipv4Addr, &'static str)> {
    select_all_private_ipv4s(candidates).into_iter().next()
}

/// Detects ALL reachable private IPv4 addresses on this machine (Tailscale first, then physical LANs).
pub fn detect_all_private_ips() -> Vec<(String, &'static str)> {
    let mut out: Vec<(String, &'static str)> = Vec::new();
    let mut seen: std::collections::HashSet<String> = std::collections::HashSet::new();

    if let Some(ts_ip) = detect_tailscale_cli_ipv4() {
        let s = ts_ip.to_string();
        if seen.insert(s.clone()) {
            out.push((s, "tailscale"));
        }
    }

    if let Ok(addrs) = if_addrs::get_if_addrs() {
        let candidates: Vec<(String, Ipv4Addr)> = addrs
            .into_iter()
            .filter_map(|iface| match iface.addr {
                if_addrs::IfAddr::V4(v4) => Some((iface.name, v4.ip)),
                if_addrs::IfAddr::V6(_) => None,
            })
            .collect();
        for (ip, src) in select_all_private_ipv4s(&candidates) {
            let s = ip.to_string();
            if seen.insert(s.clone()) {
                out.push((s, src));
            }
        }
    }

    out
}

/// Detects the best private IPv4 address on this machine:
/// 1. `tailscale ip -4` CLI if installed and connected
/// 2. Active network interfaces via `if_addrs` (Tailscale CGNAT -> physical LAN RFC1918)
pub fn detect_best_private_ip() -> Option<(String, &'static str)> {
    detect_all_private_ips().into_iter().next()
}

fn detect_tailscale_cli_ipv4() -> Option<Ipv4Addr> {
    let mut cmd = std::process::Command::new("tailscale");
    cmd.args(["ip", "-4"]);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let output = cmd.output().ok()?;
    if !output.status.success() {
        return None;
    }
    let stdout = String::from_utf8_lossy(&output.stdout);
    for line in stdout.lines() {
        if let Ok(ip) = line.trim().parse::<Ipv4Addr>() {
            if !ip.is_loopback() && !ip.is_unspecified() {
                return Some(ip);
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn blocks_gemini_paths_case_insensitively() {
        let home = user_home_dir().unwrap_or_else(|| PathBuf::from(r"C:\Users\TestUser"));
        assert!(is_gemini_path(&home.join(".gemini")));
        assert!(is_gemini_path(&home.join(".gemini").join("oauth_creds.json")));
        assert!(is_gemini_path(&home.join(".GEMINI").join("antigravity")));
        assert!(is_gemini_path(Path::new("~/.gemini")));
        assert!(is_gemini_path(Path::new("~/.gemini/settings.json")));
        assert!(validate_safe_user_path("~/.gemini").is_err());
        assert!(validate_safe_user_path(r"C:\Users\Rinyi\.GeMiNi\config").is_err());
        assert!(validate_safe_user_path(r"C:\Users\Rinyi\.gemini.\settings.json").is_err());

        // Safe sibling paths must be allowed
        assert!(!is_gemini_path(&home.join("Projects").join("my-app")));
        assert!(validate_safe_user_path(r"C:\Users\Rinyi\Projects\demo").is_ok());
    }

    #[test]
    fn blocks_extended_prefixes_ads_trailing_chars_and_traversal() {
        assert!(is_gemini_path(Path::new(r"\\?\C:\Users\Rinyi\.gemini\oauth.json")));
        assert!(is_gemini_path(Path::new(r"\\.\C:\Users\Rinyi\.gemini\oauth.json")));
        assert!(is_gemini_path(Path::new("//?/C:/Users/Rinyi/.gemini/oauth.json")));
        assert!(is_gemini_path(Path::new("//./C:/Users/Rinyi/.gemini/oauth.json")));
        assert!(is_gemini_path(Path::new(r"\\?\unc\server\share\.gemini\creds.json")));
        assert!(is_gemini_path(Path::new("//?/UnC/server/share/.gemini/creds.json")));
        assert!(is_gemini_path(Path::new(r"\\.\PhysicalDrive0")));
        assert!(is_gemini_path(Path::new(r"\\?\unc\onlyserver")));
        assert!(is_gemini_path(Path::new(r"C:\Users\Rinyi\.gemini   \creds.json")));
        assert!(is_gemini_path(Path::new(r"C:\Users\Rinyi\.gemini. . \creds.json")));
        assert!(is_gemini_path(Path::new(r"C:\Users\Rinyi\.gemini:$DATA")));
        assert!(is_gemini_path(Path::new(
            r"C:\Users\Rinyi\.gemini:$I30:$INDEX_ALLOCATION\creds.json"
        )));
        assert!(is_gemini_path(Path::new(r"C:\Users\Rinyi\.gemini\..\Projects\safe")));
        assert!(is_gemini_path(Path::new("C:\\Users\\Rinyi\\Projects\0\\demo")));

        assert!(validate_safe_user_path(r"\\.\C:\Users\Rinyi\.gemini").is_err());
        assert!(validate_safe_user_path("//?/C:/Users/Rinyi/.gemini").is_err());
        assert!(validate_safe_user_path("//./C:/Users/Rinyi/.gemini").is_err());
        assert!(validate_safe_user_path(r"\\?\unc\server\share\.gemini").is_err());
        assert!(validate_safe_user_path("//?/unc/server/share/.gemini").is_err());
        assert!(validate_safe_user_path(r"C:\Users\Rinyi\notes.txt:hidden").is_err());
        assert!(validate_safe_user_path(r"C:\Users\Rinyi\.gemini:$DATA").is_err());
        assert!(validate_safe_user_path(r"C:\Users\Rinyi\Projects\..\other").is_err());
        assert!(validate_safe_user_path(r"C:\Users\Rinyi\.gemini\..\safe").is_err());
        assert!(validate_safe_user_path("C:\\Users\\Rinyi\\safe\0.txt").is_err());
        assert!(validate_safe_user_path(r"%USERPROFILE%\.gemini\oauth.json").is_err());

        // Valid normalized drive and UNC paths without traversal or ADS remain allowed.
        assert!(validate_safe_user_path(r"\\?\C:\Users\Rinyi\Projects\demo").is_ok());
        assert!(validate_safe_user_path(r"\\?\unc\server\share\Projects\demo").is_ok());
        assert!(validate_safe_user_path("//?/unc/server/share/Projects/demo").is_ok());
    }

    #[test]
    fn blocks_non_existent_leaf_under_gemini_link() {
        let tmp = tempfile::tempdir().expect("tempdir");
        let gemini_dir = tmp.path().join(".gemini");
        let safe_dir = tmp.path().join("safe_project");
        std::fs::create_dir_all(&gemini_dir).expect("create test .gemini dir inside tempdir");
        std::fs::create_dir_all(&safe_dir).expect("create safe dir inside tempdir");

        let link_gemini = tmp.path().join("alias_dir");
        let link_safe = tmp.path().join("safe_alias");

        #[cfg(windows)]
        {
            let status_g = std::process::Command::new("cmd")
                .args(["/C", "mklink", "/J"])
                .arg(&link_gemini)
                .arg(&gemini_dir)
                .status()
                .expect("invoke mklink /J for gemini alias");
            assert!(status_g.success(), "mklink /J for gemini alias failed");

            let status_s = std::process::Command::new("cmd")
                .args(["/C", "mklink", "/J"])
                .arg(&link_safe)
                .arg(&safe_dir)
                .status()
                .expect("invoke mklink /J for safe alias");
            assert!(status_s.success(), "mklink /J for safe alias failed");
        }

        #[cfg(unix)]
        {
            std::os::unix::fs::symlink(&gemini_dir, &link_gemini).expect("symlink gemini alias");
            std::os::unix::fs::symlink(&safe_dir, &link_safe).expect("symlink safe alias");
        }

        let missing_under_gemini = link_gemini.join("nested").join("does_not_exist.json");
        assert!(is_gemini_path(&missing_under_gemini));
        assert!(validate_safe_user_path(&missing_under_gemini.to_string_lossy()).is_err());

        let missing_under_safe = link_safe.join("nested").join("new_file.txt");
        assert!(!is_gemini_path(&missing_under_safe));
        assert!(validate_safe_user_path(&missing_under_safe.to_string_lossy()).is_ok());

        let traverse_through_gemini = link_gemini.join("..").join("safe_project");
        assert!(is_gemini_path(&traverse_through_gemini));
        assert!(validate_safe_user_path(&traverse_through_gemini.to_string_lossy()).is_err());
    }

    #[test]
    fn rejects_wildcard_listen_addresses() {
        assert!(validate_listen_addr("0.0.0.0:8787").is_err());
        assert!(validate_listen_addr("[::]:8787").is_err());
        assert!(validate_listen_addr(":8787").is_err());
        assert!(validate_listen_addr("*:8787").is_err());
        assert!(validate_listen_addr("127.0.0.1:0").is_err());

        assert!(validate_listen_addr("127.0.0.1:8787").is_ok());
        assert!(validate_listen_addr("100.64.0.12:8787").is_ok());
        assert!(validate_listen_addr("192.168.1.50:8787").is_ok());
    }

    #[test]
    fn private_ip_selection_prefers_tailscale_and_filters_virtual_and_fakeip() {
        let mixed = vec![
            ("Meta".to_string(), Ipv4Addr::new(198, 18, 0, 1)),
            ("VMware Network Adapter VMnet8".to_string(), Ipv4Addr::new(192, 168, 145, 1)),
            ("vEthernet (WSL (Hyper-V firewall))".to_string(), Ipv4Addr::new(172, 28, 160, 1)),
            ("Wi-Fi".to_string(), Ipv4Addr::new(192, 168, 1, 42)),
            ("Tailscale".to_string(), Ipv4Addr::new(100, 101, 102, 103)),
        ];
        assert_eq!(
            select_best_private_ipv4(&mixed),
            Some((Ipv4Addr::new(100, 101, 102, 103), "tailscale"))
        );
        assert_eq!(
            select_all_private_ipv4s(&mixed),
            vec![
                (Ipv4Addr::new(100, 101, 102, 103), "tailscale"),
                (Ipv4Addr::new(192, 168, 1, 42), "lan"),
            ]
        );

        let lan_only = vec![
            ("Meta".to_string(), Ipv4Addr::new(198, 18, 0, 1)),
            ("VMnet1".to_string(), Ipv4Addr::new(192, 168, 80, 1)),
            ("vEthernet (Default Switch)".to_string(), Ipv4Addr::new(172, 24, 32, 1)),
            ("Ethernet".to_string(), Ipv4Addr::new(192, 168, 31, 88)),
        ];
        assert_eq!(
            select_best_private_ipv4(&lan_only),
            Some((Ipv4Addr::new(192, 168, 31, 88), "lan"))
        );

        let virtual_only = vec![
            ("Meta".to_string(), Ipv4Addr::new(198, 18, 0, 1)),
            ("VMware Network Adapter VMnet1".to_string(), Ipv4Addr::new(192, 168, 80, 1)),
            ("vEthernet (WSL)".to_string(), Ipv4Addr::new(172, 22, 0, 1)),
            ("Loopback Pseudo-Interface 1".to_string(), Ipv4Addr::new(127, 0, 0, 1)),
        ];
        assert_eq!(select_best_private_ipv4(&virtual_only), None);
    }
}
