use portable_pty::{native_pty_system, Child, CommandBuilder, MasterPty, PtySize};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::io::{Read, Write};
use std::sync::{Arc, Mutex};
use tauri::{AppHandle, Emitter};
use uuid::Uuid;

use crate::security::validate_safe_user_path;

pub const MAX_PTY_SESSIONS: usize = 16;

#[derive(Debug, Clone, Deserialize)]
pub struct PtySpawnRequest {
    pub cwd: String,
    pub shell: Option<String>,
    pub cols: Option<u16>,
    pub rows: Option<u16>,
}

#[derive(Debug, Clone, Serialize)]
pub struct PtySpawnResponse {
    pub pty_id: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PtyWriteRequest {
    pub pty_id: String,
    pub data: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PtyResizeRequest {
    pub pty_id: String,
    pub cols: u16,
    pub rows: u16,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PtyKillRequest {
    pub pty_id: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct PtyOutputPayload {
    pub pty_id: String,
    pub data: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct PtyExitPayload {
    pub pty_id: String,
    pub code: Option<u32>,
}

struct PtySession {
    master: Box<dyn MasterPty + Send>,
    writer: Arc<Mutex<Box<dyn Write + Send>>>,
    child: Arc<Mutex<Box<dyn Child + Send + Sync>>>,
    #[cfg(windows)]
    _job: Option<crate::sidecar::JobObjectGuard>,
}

pub struct PtyManager {
    sessions: Arc<Mutex<HashMap<String, PtySession>>>,
    max_sessions: usize,
}

impl PtyManager {
    pub fn new() -> Self {
        Self::with_max_sessions(MAX_PTY_SESSIONS)
    }

    pub fn with_max_sessions(max_sessions: usize) -> Self {
        Self {
            sessions: Arc::new(Mutex::new(HashMap::new())),
            max_sessions,
        }
    }

    pub fn spawn(&self, app: AppHandle, req: PtySpawnRequest) -> Result<PtySpawnResponse, String> {
        let app_out = app.clone();
        let app_exit = app;
        let pty_id = self.spawn_with_callbacks(
            req,
            move |id, data| {
                let _ = app_out.emit("pty-output", PtyOutputPayload { pty_id: id, data });
            },
            move |id, code| {
                let _ = app_exit.emit("pty-exit", PtyExitPayload { pty_id: id, code });
            },
        )?;
        Ok(PtySpawnResponse { pty_id })
    }

    pub fn spawn_with_callbacks<FOut, FExit>(
        &self,
        req: PtySpawnRequest,
        on_output: FOut,
        on_exit: FExit,
    ) -> Result<String, String>
    where
        FOut: Fn(String, String) + Send + 'static,
        FExit: Fn(String, Option<u32>) + Send + 'static,
    {
        let safe_cwd = validate_safe_user_path(&req.cwd)?;
        if !safe_cwd.is_dir() {
            return Err(format!(
                "Terminal working directory does not exist: {}",
                safe_cwd.display()
            ));
        }

        let cols = req.cols.unwrap_or(100).clamp(10, 500);
        let rows = req.rows.unwrap_or(28).clamp(4, 200);

        {
            let map = self
                .sessions
                .lock()
                .map_err(|_| "PTY session registry lock poisoned".to_string())?;
            if map.len() >= self.max_sessions {
                return Err(format!(
                    "Maximum concurrent terminal sessions ({}) reached",
                    self.max_sessions
                ));
            }
        }

        let pty_system = native_pty_system();
        let pair = pty_system
            .openpty(PtySize {
                rows,
                cols,
                pixel_width: 0,
                pixel_height: 0,
            })
            .map_err(|e| format!("Failed to open ConPTY: {e}"))?;

        let (shell_program, shell_args) = resolve_shell(req.shell.as_deref());
        let mut cmd = CommandBuilder::new(&shell_program);
        for arg in &shell_args {
            cmd.arg(arg);
        }
        cmd.cwd(&safe_cwd);
        cmd.env("TERM", "xterm-256color");

        let mut child = pair
            .slave
            .spawn_command(cmd)
            .map_err(|e| format!("Failed to spawn shell {shell_program:?}: {e}"))?;
        drop(pair.slave);

        #[cfg(windows)]
        let job = match child.process_id() {
            Some(pid) => match crate::sidecar::JobObjectGuard::create_and_assign_pid(pid) {
                Ok(guard) => Some(guard),
                Err(err) => {
                    tracing::warn!(
                        pid,
                        "Could not assign ConPTY child to Windows Job Object: {err}"
                    );
                    None
                }
            },
            None => {
                tracing::warn!(
                    "Spawned ConPTY child exposed no PID; skipping Windows Job Object assignment"
                );
                None
            }
        };

        let mut reader = match pair.master.try_clone_reader() {
            Ok(reader) => reader,
            Err(e) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(format!("Failed to attach PTY reader: {e}"));
            }
        };
        let writer = match pair.master.take_writer() {
            Ok(writer) => writer,
            Err(e) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(format!("Failed to attach PTY writer: {e}"));
            }
        };

        let pty_id = format!("pty_{}", Uuid::new_v4().simple());

        let child_arc = {
            let mut map = self.sessions.lock().map_err(|_| {
                let _ = child.kill();
                let _ = child.wait();
                "PTY session registry lock poisoned".to_string()
            })?;
            if map.len() >= self.max_sessions {
                let _ = child.kill();
                let _ = child.wait();
                drop(pair.master);
                return Err(format!(
                    "Maximum concurrent terminal sessions ({}) reached",
                    self.max_sessions
                ));
            }
            let child_arc: Arc<Mutex<Box<dyn Child + Send + Sync>>> = Arc::new(Mutex::new(child));
            map.insert(
                pty_id.clone(),
                PtySession {
                    master: pair.master,
                    writer: Arc::new(Mutex::new(writer)),
                    child: Arc::clone(&child_arc),
                    #[cfg(windows)]
                    _job: job,
                },
            );
            child_arc
        };

        let sessions_ref = Arc::clone(&self.sessions);
        let id_for_thread = pty_id.clone();
        std::thread::Builder::new()
            .name(format!("pty-reader-{pty_id}"))
            .spawn(move || {
                let mut buf = [0u8; 4096];
                let mut pending = Vec::<u8>::new();

                loop {
                    match reader.read(&mut buf) {
                        Ok(0) => break,
                        Ok(n) => {
                            pending.extend_from_slice(&buf[..n]);
                            let emitted = drain_valid_utf8(&mut pending);
                            if !emitted.is_empty() {
                                on_output(id_for_thread.clone(), emitted);
                            }
                        }
                        Err(_) => break,
                    }
                }

                if !pending.is_empty() {
                    let tail = String::from_utf8_lossy(&pending).into_owned();
                    if !tail.is_empty() {
                        on_output(id_for_thread.clone(), tail);
                    }
                }

                let exit_code = child_arc
                    .lock()
                    .ok()
                    .and_then(|mut c| c.wait().ok())
                    .map(|status| status.exit_code());

                if let Ok(mut map) = sessions_ref.lock() {
                    map.remove(&id_for_thread);
                }
                on_exit(id_for_thread, exit_code);
            })
            .map_err(|e| {
                let _ = self.kill(&pty_id);
                format!("Failed to start PTY reader thread: {e}")
            })?;

        Ok(pty_id)
    }

    pub fn write(&self, req: &PtyWriteRequest) -> Result<(), String> {
        let writer = {
            let map = self
                .sessions
                .lock()
                .map_err(|_| "PTY session registry lock poisoned".to_string())?;
            let sess = map
                .get(&req.pty_id)
                .ok_or_else(|| format!("PTY session {:?} not found.", req.pty_id))?;
            Arc::clone(&sess.writer)
        };
        let mut writer_guard = writer
            .lock()
            .map_err(|_| "PTY writer lock poisoned".to_string())?;
        writer_guard
            .write_all(req.data.as_bytes())
            .and_then(|_| writer_guard.flush())
            .map_err(|e| format!("Failed writing to PTY: {e}"))
    }

    pub fn resize(&self, req: &PtyResizeRequest) -> Result<(), String> {
        let map = self
            .sessions
            .lock()
            .map_err(|_| "PTY session registry lock poisoned".to_string())?;
        let sess = map
            .get(&req.pty_id)
            .ok_or_else(|| format!("PTY session {:?} not found.", req.pty_id))?;
        sess.master
            .resize(PtySize {
                rows: req.rows.clamp(4, 200),
                cols: req.cols.clamp(10, 500),
                pixel_width: 0,
                pixel_height: 0,
            })
            .map_err(|e| format!("Failed resizing PTY: {e}"))
    }

    pub fn kill(&self, pty_id: &str) -> Result<(), String> {
        let removed = {
            let mut map = self
                .sessions
                .lock()
                .map_err(|_| "PTY session registry lock poisoned".to_string())?;
            map.remove(pty_id)
        };
        if let Some(sess) = removed {
            if let Ok(mut child) = sess.child.lock() {
                let _ = child.kill();
            }
            drop(sess);
        }
        Ok(())
    }

    pub fn kill_all(&self) {
        let drained: Vec<PtySession> = {
            let mut map = self.sessions.lock().unwrap_or_else(|e| e.into_inner());
            map.drain().map(|(_, s)| s).collect()
        };
        for sess in drained {
            if let Ok(mut child) = sess.child.lock() {
                let _ = child.kill();
            }
            drop(sess);
        }
    }
}

impl Drop for PtyManager {
    fn drop(&mut self) {
        self.kill_all();
    }
}

/// Extracts the longest valid UTF-8 prefix from `buf`, replacing invalid byte sequences
/// with U+FFFD and retaining any trailing incomplete multi-byte UTF-8 sequence for the
/// next read chunk. Runs iteratively in O(N) time with a single trailing drain.
fn drain_valid_utf8(buf: &mut Vec<u8>) -> String {
    if buf.is_empty() {
        return String::new();
    }
    let mut out = String::with_capacity(buf.len());
    let mut cursor = 0usize;

    while cursor < buf.len() {
        match std::str::from_utf8(&buf[cursor..]) {
            Ok(valid) => {
                out.push_str(valid);
                cursor = buf.len();
            }
            Err(err) => {
                let valid_up_to = err.valid_up_to();
                if valid_up_to > 0 {
                    if let Ok(valid) = std::str::from_utf8(&buf[cursor..cursor + valid_up_to]) {
                        out.push_str(valid);
                    }
                    cursor += valid_up_to;
                }
                if let Some(invalid_len) = err.error_len() {
                    out.push('\u{FFFD}');
                    cursor += invalid_len;
                } else {
                    // Incomplete multi-byte sequence at the end; retain trailing bytes for next chunk
                    break;
                }
            }
        }
    }

    if cursor == buf.len() {
        buf.clear();
    } else if cursor > 0 {
        buf.drain(..cursor);
    }
    out
}

fn resolve_shell(requested: Option<&str>) -> (String, Vec<String>) {
    #[cfg(windows)]
    {
        if let Some(raw) = requested.map(str::trim).filter(|s| !s.is_empty()) {
            let lower = raw.to_ascii_lowercase();
            return match lower.as_str() {
                "pwsh" | "pwsh.exe" => {
                    if command_exists("pwsh.exe") {
                        ("pwsh.exe".to_string(), vec!["-NoLogo".to_string()])
                    } else {
                        ("powershell.exe".to_string(), vec!["-NoLogo".to_string()])
                    }
                }
                "powershell" | "powershell.exe" => {
                    ("powershell.exe".to_string(), vec!["-NoLogo".to_string()])
                }
                "cmd" | "cmd.exe" => ("cmd.exe".to_string(), Vec::new()),
                _ => (raw.to_string(), Vec::new()),
            };
        }

        if command_exists("pwsh.exe") {
            ("pwsh.exe".to_string(), vec!["-NoLogo".to_string()])
        } else if command_exists("powershell.exe") {
            ("powershell.exe".to_string(), vec!["-NoLogo".to_string()])
        } else {
            ("cmd.exe".to_string(), Vec::new())
        }
    }
    #[cfg(not(windows))]
    {
        if let Some(raw) = requested.map(str::trim).filter(|s| !s.is_empty()) {
            return (raw.to_string(), Vec::new());
        }
        let sh = std::env::var("SHELL").unwrap_or_else(|_| "/bin/sh".to_string());
        (sh, Vec::new())
    }
}

#[cfg(windows)]
fn command_exists(exe: &str) -> bool {
    if let Ok(path_var) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_var) {
            if dir.join(exe).is_file() {
                return true;
            }
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc;
    use std::time::Duration;

    #[test]
    fn rejects_max_sessions_without_spawning() {
        let mgr = PtyManager::with_max_sessions(0);
        let tmp = tempfile::tempdir().expect("tempdir");
        let res = mgr.spawn_with_callbacks(
            PtySpawnRequest {
                cwd: tmp.path().to_string_lossy().into_owned(),
                shell: None,
                cols: None,
                rows: None,
            },
            |_, _| {},
            |_, _| {},
        );
        assert_eq!(
            res.unwrap_err(),
            "Maximum concurrent terminal sessions (0) reached"
        );
    }

    #[test]
    fn poisoned_registry_returns_error_and_allows_cleanup() {
        let mgr = PtyManager::new();
        let sessions = Arc::clone(&mgr.sessions);
        assert!(std::thread::spawn(move || {
            let _guard = sessions.lock().unwrap();
            panic!("poison PTY session registry");
        })
        .join()
        .is_err());

        assert_eq!(
            mgr.kill("pty_missing").unwrap_err(),
            "PTY session registry lock poisoned"
        );
        mgr.kill_all();
    }

    #[test]
    fn rejects_gemini_cwd_for_pty() {
        let mgr = PtyManager::new();
        let res = mgr.spawn_with_callbacks(
            PtySpawnRequest {
                cwd: "~/.gemini".to_string(),
                shell: None,
                cols: Some(80),
                rows: Some(24),
            },
            |_, _| {},
            |_, _| {},
        );
        assert!(res.is_err());
    }

    #[test]
    fn pty_spawn_echo_and_kill_roundtrip() {
        let mgr = PtyManager::new();
        let tmp = tempfile::tempdir().expect("tempdir");
        let (tx, rx) = mpsc::channel::<String>();

        let shell = if cfg!(windows) {
            Some("cmd.exe".to_string())
        } else {
            Some("/bin/sh".to_string())
        };

        let pty_id = mgr
            .spawn_with_callbacks(
                PtySpawnRequest {
                    cwd: tmp.path().to_string_lossy().into_owned(),
                    shell,
                    cols: Some(80),
                    rows: Some(24),
                },
                move |_, chunk| {
                    let _ = tx.send(chunk);
                },
                |_, _| {},
            )
            .expect("spawn pty");

        let marker = "AGY_PTY_ECHO_OK_98765";
        let cmd_line = if cfg!(windows) {
            format!("echo {marker}\r\n")
        } else {
            format!("echo {marker}\n")
        };
        mgr.write(&PtyWriteRequest {
            pty_id: pty_id.clone(),
            data: cmd_line,
        })
        .expect("write to pty");

        let mut collected = String::new();
        let deadline = std::time::Instant::now() + Duration::from_secs(8);
        while std::time::Instant::now() < deadline {
            if let Ok(chunk) = rx.recv_timeout(Duration::from_millis(250)) {
                collected.push_str(&chunk);
                if collected.contains(marker) {
                    break;
                }
            }
        }

        mgr.kill(&pty_id).expect("kill pty");
        assert!(
            collected.contains(marker),
            "Expected PTY output to contain {marker:?}, got: {collected:?}"
        );
    }

    #[test]
    fn utf8_chunk_boundary_handling() {
        let mut buf = Vec::new();
        let emoji = "你好🚀";
        let bytes = emoji.as_bytes();
        // Split mid-character
        buf.extend_from_slice(&bytes[..4]);
        let part1 = drain_valid_utf8(&mut buf);
        assert_eq!(part1, "你");
        assert_eq!(buf.len(), 1);
        buf.extend_from_slice(&bytes[4..]);
        let part2 = drain_valid_utf8(&mut buf);
        assert_eq!(part2, "好🚀");
        assert!(buf.is_empty());
    }

    #[test]
    fn drain_valid_utf8_handles_ascii_invalid_bytes_and_large_200kb_slice() {
        let mut empty = Vec::new();
        assert_eq!(drain_valid_utf8(&mut empty), "");
        assert!(empty.is_empty());

        let mut ascii = b"hello terminal 123".to_vec();
        assert_eq!(drain_valid_utf8(&mut ascii), "hello terminal 123");
        assert!(ascii.is_empty());

        // Mix ASCII, invalid standalone bytes, and a truncated 3-byte UTF-8 lead ("你" = E4 BD A0).
        let mut mixed = vec![b'a', 0xFF, b'b', 0xFE, 0xE4, 0xBD];
        assert_eq!(drain_valid_utf8(&mut mixed), "a\u{FFFD}b\u{FFFD}");
        assert_eq!(mixed, vec![0xE4, 0xBD]);
        mixed.push(0xA0);
        assert_eq!(drain_valid_utf8(&mut mixed), "你");
        assert!(mixed.is_empty());

        // Large 200 KiB invalid payload must drain iteratively without stack overflow.
        let size = 200 * 1024;
        let mut large_invalid = vec![0xFFu8; size];
        let drained_invalid = drain_valid_utf8(&mut large_invalid);
        assert!(large_invalid.is_empty());
        assert_eq!(drained_invalid.chars().count(), size);
        assert!(drained_invalid.chars().all(|c| c == '\u{FFFD}'));
    }
}
