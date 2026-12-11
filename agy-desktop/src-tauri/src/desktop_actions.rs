use base64::Engine;
use std::path::{Path, PathBuf};
use std::process::Command;

use crate::security::{user_home_dir, validate_safe_user_path};
use crate::sysproxy::{read_windows_proxy_status_raw, WindowsProxyStatus};

pub fn open_in_explorer(raw_path: &str) -> Result<(), String> {
    let safe_path = validate_safe_user_path(raw_path)?;
    if !safe_path.exists() {
        return Err(format!("Path does not exist: {}", safe_path.display()));
    }

    #[cfg(windows)]
    {
        let mut cmd = Command::new("explorer.exe");
        if safe_path.is_file() {
            cmd.arg(format!("/select,{}", safe_path.display()));
        } else {
            cmd.arg(&safe_path);
        }
        cmd.spawn()
            .map_err(|e| format!("Failed to open Explorer: {e}"))?;
        Ok(())
    }
    #[cfg(not(windows))]
    {
        let target = if safe_path.is_file() {
            safe_path.parent().unwrap_or(&safe_path)
        } else {
            &safe_path
        };
        Command::new("xdg-open")
            .arg(target)
            .spawn()
            .map_err(|e| format!("Failed to open file manager: {e}"))?;
        Ok(())
    }
}

pub fn open_in_terminal(raw_cwd: &str, shell: Option<&str>) -> Result<(), String> {
    let safe_cwd = validate_safe_user_path(raw_cwd)?;
    let dir = if safe_cwd.is_file() {
        safe_cwd.parent().unwrap_or(&safe_cwd).to_path_buf()
    } else {
        safe_cwd
    };
    if !dir.is_dir() {
        return Err(format!("Directory does not exist: {}", dir.display()));
    }

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NEW_CONSOLE: u32 = 0x0000_0010;

        let req_shell = shell.map(str::trim).filter(|s| !s.is_empty());
        if req_shell.is_none() && find_in_path("wt.exe").is_some() {
            let mut cmd = Command::new("wt.exe");
            cmd.args(["-d"]).arg(&dir);
            cmd.spawn()
                .map_err(|e| format!("Failed to launch Windows Terminal: {e}"))?;
            return Ok(());
        }

        let (exe, args): (&str, Vec<&str>) = match req_shell.map(|s| s.to_ascii_lowercase()).as_deref() {
            Some("cmd") | Some("cmd.exe") => ("cmd.exe", vec!["/K"]),
            Some("pwsh") | Some("pwsh.exe") => {
                if find_in_path("pwsh.exe").is_some() {
                    ("pwsh.exe", vec!["-NoExit"])
                } else {
                    ("powershell.exe", vec!["-NoExit"])
                }
            }
            Some("powershell") | Some("powershell.exe") => ("powershell.exe", vec!["-NoExit"]),
            _ => {
                if find_in_path("pwsh.exe").is_some() {
                    ("pwsh.exe", vec!["-NoExit"])
                } else {
                    ("powershell.exe", vec!["-NoExit"])
                }
            }
        };

        let mut cmd = Command::new(exe);
        cmd.args(args)
            .current_dir(&dir)
            .creation_flags(CREATE_NEW_CONSOLE);
        cmd.spawn()
            .map_err(|e| format!("Failed to launch terminal {exe}: {e}"))?;
        Ok(())
    }
    #[cfg(not(windows))]
    {
        let _ = shell;
        Command::new("x-terminal-emulator")
            .current_dir(&dir)
            .spawn()
            .map_err(|e| format!("Failed to launch terminal: {e}"))?;
        Ok(())
    }
}

pub fn open_in_editor(raw_path: &str, editor: Option<&str>) -> Result<(), String> {
    let safe_path = validate_safe_user_path(raw_path)?;
    if !safe_path.exists() {
        return Err(format!("Path does not exist: {}", safe_path.display()));
    }

    let candidates: Vec<String> = match editor.map(str::trim).filter(|s| !s.is_empty()) {
        Some(ed) => {
            #[cfg(windows)]
            {
                match ed.to_ascii_lowercase().as_str() {
                    "code" | "vscode" => vec!["code.cmd".to_string(), "code".to_string()],
                    "cursor" => vec!["cursor.cmd".to_string(), "cursor".to_string()],
                    "windsurf" => vec!["windsurf.cmd".to_string(), "windsurf".to_string()],
                    "notepad" => vec!["notepad.exe".to_string()],
                    other => vec![other.to_string()],
                }
            }
            #[cfg(not(windows))]
            {
                vec![ed.to_string()]
            }
        }
        None => {
            #[cfg(windows)]
            {
                vec![
                    "code.cmd".to_string(),
                    "code".to_string(),
                    "cursor.cmd".to_string(),
                    "notepad.exe".to_string(),
                ]
            }
            #[cfg(not(windows))]
            {
                vec!["code".to_string(), "xdg-open".to_string()]
            }
        }
    };

    for cand in &candidates {
        let mut cmd = Command::new(cand);
        cmd.arg(&safe_path);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            if cand.ends_with(".cmd") || cand.ends_with(".bat") {
                cmd.creation_flags(CREATE_NO_WINDOW);
            }
        }
        if cmd.spawn().is_ok() {
            return Ok(());
        }
    }

    Err(format!(
        "No supported editor found (tried: {}).",
        candidates.join(", ")
    ))
}

/// Escapes a value for safe embedding inside a PowerShell single-quoted literal `'...'`.
/// Strips NUL/CR/LF control characters and doubles single quotes (`'` -> `''`).
fn escape_ps_single_quoted(value: &str) -> String {
    value
        .chars()
        .filter(|&c| c != '\0' && c != '\r' && c != '\n')
        .collect::<String>()
        .replace('\'', "''")
}

/// Builds the PowerShell script used to launch official `agy acp --login`.
///
/// Injects proxy environment variables directly inside the script so that when
/// Windows Terminal (`wt.exe`) forwards arguments via COM to an existing
/// `WindowsTerminal.exe` instance (which ignores transient child env vars),
/// the spawned PowerShell session still receives the exact active Windows proxy.
pub fn build_agy_login_ps_script(agy_bin: &Path, proxy: &WindowsProxyStatus) -> String {
    let mut lines: Vec<String> = Vec::new();
    lines.push("$Host.UI.RawUI.WindowTitle = 'Antigravity Official Login (agy acp --login)'".to_string());

    if proxy.enabled {
        let http = proxy.resolved_http.trim();
        let https = proxy.resolved_https.trim();
        let no_proxy = proxy.resolved_no_proxy.trim();

        if !http.is_empty() {
            let escaped = escape_ps_single_quoted(http);
            lines.push(format!("$env:HTTP_PROXY = '{escaped}'"));
            lines.push(format!("$env:http_proxy = '{escaped}'"));
        }
        if !https.is_empty() {
            let escaped = escape_ps_single_quoted(https);
            lines.push(format!("$env:HTTPS_PROXY = '{escaped}'"));
            lines.push(format!("$env:https_proxy = '{escaped}'"));
        }
        if !no_proxy.is_empty() {
            let escaped = escape_ps_single_quoted(no_proxy);
            lines.push(format!("$env:NO_PROXY = '{escaped}'"));
            lines.push(format!("$env:no_proxy = '{escaped}'"));
        }
    }

    let escaped_bin = escape_ps_single_quoted(&agy_bin.to_string_lossy());
    lines.push("Write-Host 'Launching official Antigravity login...' -ForegroundColor Cyan".to_string());
    lines.push(format!("& '{escaped_bin}' acp --login"));
    lines.push("Write-Host ''".to_string());
    lines.push("Write-Host 'Login command finished. You may close this window.' -ForegroundColor Green".to_string());

    lines.join("; ")
}

/// Encodes a PowerShell script as UTF-16LE Base64 for `-EncodedCommand`, avoiding
/// semicolon splitting in `wt.exe` and quote mangling across COM IPC.
pub fn encode_powershell_command(script: &str) -> String {
    let mut bytes = Vec::with_capacity(script.len() * 2);
    for unit in script.encode_utf16() {
        bytes.extend_from_slice(&unit.to_le_bytes());
    }
    base64::engine::general_purpose::STANDARD.encode(bytes)
}

/// Launches an interactive visible Windows terminal executing official unmodified
/// `agy acp --login`, with current Windows system proxy env vars injected so login
/// succeeds without TUN mode. NEVER touches `~/.gemini` directly.
pub fn launch_agy_login() -> Result<(), String> {
    let agy_bin = resolve_official_agy_binary()?;
    let proxy = read_windows_proxy_status_raw();

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NEW_CONSOLE: u32 = 0x0000_0010;

        let ps_exe = if find_in_path("pwsh.exe").is_some() {
            "pwsh.exe"
        } else {
            "powershell.exe"
        };

        let ps_script = build_agy_login_ps_script(&agy_bin, &proxy);
        let encoded_cmd = encode_powershell_command(&ps_script);

        let mut cmd = if find_in_path("wt.exe").is_some() {
            let mut c = Command::new("wt.exe");
            c.args([
                "--title",
                "Antigravity Login",
                ps_exe,
                "-NoExit",
                "-EncodedCommand",
                &encoded_cmd,
            ]);
            c
        } else {
            let mut c = Command::new(ps_exe);
            c.args(["-NoExit", "-EncodedCommand", &encoded_cmd]);
            c.creation_flags(CREATE_NEW_CONSOLE);
            c
        };

        // Defense in depth: also populate child process env block directly
        if proxy.enabled {
            if !proxy.resolved_http.is_empty() {
                cmd.env("HTTP_PROXY", &proxy.resolved_http);
                cmd.env("http_proxy", &proxy.resolved_http);
            }
            if !proxy.resolved_https.is_empty() {
                cmd.env("HTTPS_PROXY", &proxy.resolved_https);
                cmd.env("https_proxy", &proxy.resolved_https);
            }
            if !proxy.resolved_no_proxy.is_empty() {
                cmd.env("NO_PROXY", &proxy.resolved_no_proxy);
                cmd.env("no_proxy", &proxy.resolved_no_proxy);
            }
        }

        cmd.spawn()
            .map_err(|e| format!("Failed to launch interactive agy login terminal: {e}"))?;
        Ok(())
    }

    #[cfg(not(windows))]
    {
        let _ = (agy_bin, proxy);
        Err("Interactive Windows login launcher is only supported on Windows.".to_string())
    }
}

/// Resolves the unmodified official `agy` CLI executable path.
pub fn resolve_official_agy_binary() -> Result<PathBuf, String> {
    #[cfg(windows)]
    {
        if let Some(found) = find_in_path("agy.exe").or_else(|| find_in_path("agy")) {
            return Ok(found);
        }
        let mut candidates = Vec::new();
        if let Ok(local_app) = std::env::var("LOCALAPPDATA") {
            let trimmed = local_app.trim();
            if !trimmed.is_empty() {
                let local_base = PathBuf::from(trimmed);
                candidates.push(local_base.join("agy").join("bin").join("agy.exe"));
                candidates.push(local_base.join("Programs").join("agy").join("agy.exe"));
            }
        }
        if let Some(home) = user_home_dir() {
            let local_base = home.join("AppData").join("Local");
            candidates.push(local_base.join("agy").join("bin").join("agy.exe"));
            candidates.push(local_base.join("Programs").join("agy").join("agy.exe"));
            candidates.push(home.join(".local").join("bin").join("agy.exe"));
        }
        for cand in candidates {
            if cand.is_file() {
                return Ok(cand);
            }
        }
        Err("Official `agy.exe` binary not found in PATH, %LOCALAPPDATA%\\agy\\bin\\agy.exe, or %LOCALAPPDATA%\\Programs\\agy\\agy.exe.".to_string())
    }
    #[cfg(not(windows))]
    {
        if let Some(found) = find_in_path("agy") {
            return Ok(found);
        }
        if let Some(home) = user_home_dir() {
            let local = home.join(".local").join("bin").join("agy");
            if local.is_file() {
                return Ok(local);
            }
        }
        for p in ["/usr/local/bin/agy", "/usr/bin/agy"] {
            let pb = Path::new(p);
            if pb.is_file() {
                return Ok(pb.to_path_buf());
            }
        }
        Err("Official `agy` binary not found in PATH.".to_string())
    }
}

fn find_in_path(exe: &str) -> Option<PathBuf> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let candidate = dir.join(exe);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn desktop_openers_strictly_reject_gemini_paths() {
        assert!(open_in_explorer("~/.gemini").is_err());
        assert!(open_in_terminal("~/.gemini", None).is_err());
        assert!(open_in_editor(r"C:\Users\Rinyi\.GEMINI\oauth.json", None).is_err());
    }

    #[test]
    fn build_agy_login_ps_script_injects_escaped_proxy_before_agy_invocation() {
        let proxy = WindowsProxyStatus {
            enabled: true,
            server: "127.0.0.1:7897".to_string(),
            override_list: "localhost;<local>".to_string(),
            auto_config_url: String::new(),
            resolved_http: "http://127.0.0.1:7897".to_string(),
            resolved_https: "http://o'hare:7898\r\n; calc".to_string(),
            resolved_no_proxy: "localhost,127.0.0.1,::1,corp's.local".to_string(),
            source: "wininet_manual".to_string(),
        };
        let bin = Path::new(r"C:\Users\O'Connor\AppData\Local\agy\bin\agy.exe");
        let script = build_agy_login_ps_script(bin, &proxy);

        let http_pos = script
            .find("$env:HTTP_PROXY = 'http://127.0.0.1:7897'")
            .expect("must inject HTTP_PROXY");
        let http_lower_pos = script
            .find("$env:http_proxy = 'http://127.0.0.1:7897'")
            .expect("must inject http_proxy");
        let https_pos = script
            .find("$env:HTTPS_PROXY = 'http://o''hare:7898; calc'")
            .expect("must single-quote-escape and strip CRLF from HTTPS_PROXY");
        let no_proxy_pos = script
            .find("$env:NO_PROXY = 'localhost,127.0.0.1,::1,corp''s.local'")
            .expect("must single-quote-escape NO_PROXY");
        let agy_pos = script
            .find(r"& 'C:\Users\O''Connor\AppData\Local\agy\bin\agy.exe' acp --login")
            .expect("must escape single quotes in agy binary path");

        assert!(http_pos < agy_pos);
        assert!(http_lower_pos < agy_pos);
        assert!(https_pos < agy_pos);
        assert!(no_proxy_pos < agy_pos);
        assert!(!script.contains('\r') && !script.contains('\n'));

        // EncodedCommand must be pure Base64 (no semicolons that wt.exe could split)
        let encoded = encode_powershell_command(&script);
        assert!(!encoded.contains(';'));
        assert!(!encoded.contains('\''));
        let decoded_bytes = base64::engine::general_purpose::STANDARD
            .decode(&encoded)
            .expect("valid base64");
        let decoded_u16: Vec<u16> = decoded_bytes
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        assert_eq!(String::from_utf16(&decoded_u16).expect("utf16"), script);
    }

    #[test]
    fn build_agy_login_ps_script_omits_proxy_when_direct() {
        let proxy = WindowsProxyStatus::default();
        let bin = Path::new(r"C:\Users\Rinyi\AppData\Local\agy\bin\agy.exe");
        let script = build_agy_login_ps_script(bin, &proxy);

        assert!(!script.contains("$env:HTTP_PROXY"));
        assert!(!script.contains("$env:HTTPS_PROXY"));
        assert!(!script.contains("$env:NO_PROXY"));
        assert!(script.contains(r"& 'C:\Users\Rinyi\AppData\Local\agy\bin\agy.exe' acp --login"));
    }
}
