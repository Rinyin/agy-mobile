#[cfg(not(windows))]
use std::path::Path;
use std::path::PathBuf;
use std::process::Command;

use crate::security::{user_home_dir, validate_safe_user_path};
use crate::sysproxy::read_windows_proxy_status;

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

/// Launches an interactive visible Windows terminal executing official unmodified
/// `agy acp --login`, with current Windows system proxy env vars injected so login
/// succeeds without TUN mode. NEVER touches `~/.gemini` directly.
pub fn launch_agy_login() -> Result<(), String> {
    let agy_bin = resolve_official_agy_binary()?;
    let proxy = read_windows_proxy_status();

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NEW_CONSOLE: u32 = 0x0000_0010;

        let ps_exe = if find_in_path("pwsh.exe").is_some() {
            "pwsh.exe"
        } else {
            "powershell.exe"
        };

        let escaped_bin = agy_bin.to_string_lossy().replace('\'', "''");
        let ps_script = format!(
            "$Host.UI.RawUI.WindowTitle = 'Antigravity Official Login (agy acp --login)'; \
             Write-Host 'Launching official Antigravity login...' -ForegroundColor Cyan; \
             & '{escaped_bin}' acp --login; \
             Write-Host ''; \
             Write-Host 'Login command finished. You may close this window.' -ForegroundColor Green"
        );

        let mut cmd = if find_in_path("wt.exe").is_some() {
            let mut c = Command::new("wt.exe");
            c.args(["--title", "Antigravity Login", ps_exe, "-NoExit", "-Command", &ps_script]);
            c
        } else {
            let mut c = Command::new(ps_exe);
            c.args(["-NoExit", "-Command", &ps_script]);
            c.creation_flags(CREATE_NEW_CONSOLE);
            c
        };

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
                candidates.push(PathBuf::from(trimmed).join("agy").join("bin").join("agy.exe"));
            }
        }
        if let Some(home) = user_home_dir() {
            candidates.push(home.join("AppData").join("Local").join("agy").join("bin").join("agy.exe"));
            candidates.push(home.join(".local").join("bin").join("agy.exe"));
        }
        for cand in candidates {
            if cand.is_file() {
                return Ok(cand);
            }
        }
        Err("Official `agy.exe` binary not found in PATH or %LOCALAPPDATA%\\agy\\bin\\agy.exe.".to_string())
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
}
