use base64::Engine;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::fs;
use std::io::{BufRead, BufReader};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::security::{
    app_data_dir, detect_all_private_ips, validate_listen_addr, validate_safe_user_path,
};
use crate::sysproxy::redact_urls_in_text;
use crate::vault::{atomic_write, load_vault, save_vault};

const DEFAULT_REMOTE_PORT: u16 = 8787;
const MIN_REAL_SIDECAR_BYTES: u64 = 1024;
const CONFIG_FILE_NAME: &str = "bridge-config.yaml";
const DEFAULT_PRIMARY_APP_DATA_DIR: &str = "antigravity";
const DEFAULT_EXTRA_APP_DATA_DIR: &str = "antigravity-cli";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LocalBridgeInfo {
    pub status: String,
    pub local_url: String,
    pub remote_url: String,
    #[serde(default)]
    pub remote_urls: Vec<String>,
    pub token: String,
    pub server_name: String,
    pub pairing_uri: String,
    pub error: Option<String>,
}

impl Default for LocalBridgeInfo {
    fn default() -> Self {
        Self {
            status: "stopped".to_string(),
            local_url: String::new(),
            remote_url: String::new(),
            remote_urls: Vec::new(),
            token: String::new(),
            server_name: default_hostname(),
            pairing_uri: String::new(),
            error: None,
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct BridgeConfigYaml {
    #[serde(default)]
    server: BridgeServerYaml,
    #[serde(default)]
    proxy: BridgeProxyYaml,
    #[serde(default)]
    agy: BridgeAgyYaml,
    #[serde(default)]
    storage: BridgeStorageYaml,
    #[serde(default)]
    projects: Vec<serde_yaml::Value>,
    #[serde(default, flatten)]
    extra: BTreeMap<String, serde_yaml::Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct BridgeServerYaml {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    name: Option<String>,
    #[serde(default)]
    listen: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    extra_listen: Vec<String>,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    local_listen: String,
    #[serde(default)]
    token_sha256: String,
    #[serde(default, flatten)]
    extra: BTreeMap<String, serde_yaml::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct BridgeProxyYaml {
    #[serde(default = "default_proxy_mode")]
    mode: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    manual_url: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    manual_no_proxy: String,
    #[serde(default, flatten)]
    extra: BTreeMap<String, serde_yaml::Value>,
}

impl Default for BridgeProxyYaml {
    fn default() -> Self {
        Self {
            mode: default_proxy_mode(),
            manual_url: String::new(),
            manual_no_proxy: String::new(),
            extra: BTreeMap::new(),
        }
    }
}

fn default_proxy_mode() -> String {
    "system".to_string()
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
pub struct BridgeWarmPoolYaml {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub enabled: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub initial_idle: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub min_idle: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max_overflow: Option<u32>,
    #[serde(default, flatten)]
    pub extra: BTreeMap<String, serde_yaml::Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct BridgeAgyYaml {
    #[serde(default)]
    binary_path: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    default_cwd: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    app_data_dir: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    extra_app_data_dirs: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    auto_discover_workspaces: Option<bool>,
    #[serde(default)]
    extra_env: Vec<String>,
    #[serde(default)]
    disable_telemetry: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    auto_approve_all: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub warm_pool: Option<BridgeWarmPoolYaml>,
    #[serde(default, flatten)]
    extra: BTreeMap<String, serde_yaml::Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct BridgeStorageYaml {
    #[serde(default)]
    data_dir: String,
    #[serde(default)]
    upload_dir: String,
    #[serde(default = "default_max_upload_mb")]
    max_upload_mb: i32,
    #[serde(default = "default_attachment_ttl_hours")]
    attachment_ttl_hours: i32,
    #[serde(default, flatten)]
    extra: BTreeMap<String, serde_yaml::Value>,
}

impl Default for BridgeStorageYaml {
    fn default() -> Self {
        Self {
            data_dir: String::new(),
            upload_dir: String::new(),
            max_upload_mb: default_max_upload_mb(),
            attachment_ttl_hours: default_attachment_ttl_hours(),
            extra: BTreeMap::new(),
        }
    }
}

fn default_max_upload_mb() -> i32 {
    20
}

fn default_attachment_ttl_hours() -> i32 {
    168
}

#[derive(Debug, Deserialize)]
struct RotateTokenResponse {
    raw_token: String,
    #[serde(default)]
    pairing_uri: String,
    #[serde(default)]
    url: String,
    #[serde(default)]
    urls: Vec<String>,
    #[serde(default)]
    server_name: String,
}

/// RAII wrapper around a Windows Job Object configured with `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE`.
/// Ensures `agy-bridge.exe` and any spawned `agy.exe` children are automatically terminated
/// when the app exits or crashes.
#[cfg(windows)]
pub(crate) struct JobObjectGuard {
    handle: windows_sys::Win32::Foundation::HANDLE,
}

#[cfg(windows)]
unsafe impl Send for JobObjectGuard {}

#[cfg(windows)]
impl JobObjectGuard {
    pub(crate) fn create_and_assign(child: &Child) -> Result<Self, String> {
        use std::os::windows::io::AsRawHandle;
        use windows_sys::Win32::Foundation::HANDLE;
        Self::create_and_assign_raw(child.as_raw_handle() as HANDLE)
    }

    pub(crate) fn create_and_assign_pid(pid: u32) -> Result<Self, String> {
        use windows_sys::Win32::Foundation::CloseHandle;
        use windows_sys::Win32::System::Threading::{
            OpenProcess, PROCESS_SET_QUOTA, PROCESS_TERMINATE,
        };

        let proc_handle = unsafe { OpenProcess(PROCESS_SET_QUOTA | PROCESS_TERMINATE, 0, pid) };
        if proc_handle.is_null() {
            return Err(format!(
                "OpenProcess({pid}) failed: {}",
                std::io::Error::last_os_error()
            ));
        }
        let result = Self::create_and_assign_raw(proc_handle);
        unsafe {
            CloseHandle(proc_handle);
        }
        result
    }

    fn create_and_assign_raw(
        proc_handle: windows_sys::Win32::Foundation::HANDLE,
    ) -> Result<Self, String> {
        use std::ptr;
        use windows_sys::Win32::Foundation::{CloseHandle, HANDLE};
        use windows_sys::Win32::System::JobObjects::{
            AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation,
            SetInformationJobObject, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
            JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
        };

        let job: HANDLE = unsafe { CreateJobObjectW(ptr::null(), ptr::null()) };
        if job.is_null() {
            return Err(format!(
                "CreateJobObjectW failed: {}",
                std::io::Error::last_os_error()
            ));
        }

        let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = unsafe { std::mem::zeroed() };
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;

        let ok = unsafe {
            SetInformationJobObject(
                job,
                JobObjectExtendedLimitInformation,
                (&info as *const JOBOBJECT_EXTENDED_LIMIT_INFORMATION).cast(),
                std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
            )
        };
        if ok == 0 {
            let err = std::io::Error::last_os_error();
            unsafe {
                CloseHandle(job);
            }
            return Err(format!("SetInformationJobObject failed: {err}"));
        }

        let assigned = unsafe { AssignProcessToJobObject(job, proc_handle) };
        if assigned == 0 {
            let err = std::io::Error::last_os_error();
            unsafe {
                CloseHandle(job);
            }
            return Err(format!("AssignProcessToJobObject failed: {err}"));
        }

        Ok(Self { handle: job })
    }
}

#[cfg(windows)]
impl Drop for JobObjectGuard {
    fn drop(&mut self) {
        if !self.handle.is_null() {
            unsafe {
                windows_sys::Win32::Foundation::CloseHandle(self.handle);
            }
            self.handle = std::ptr::null_mut();
        }
    }
}

struct RunningSidecar {
    child: Child,
    #[cfg(windows)]
    _job: Option<JobObjectGuard>,
}

struct SidecarInner {
    info: LocalBridgeInfo,
    running: Option<RunningSidecar>,
    last_stderr: Arc<Mutex<Vec<String>>>,
    stop_epoch: u64,
    shutting_down: bool,
}

pub struct SidecarManager {
    inner: Mutex<SidecarInner>,
    lifecycle_lock: tokio::sync::Mutex<()>,
    vault_lock: Arc<Mutex<()>>,
}

impl SidecarManager {
    pub fn new(vault_lock: Arc<Mutex<()>>) -> Self {
        Self {
            inner: Mutex::new(SidecarInner {
                info: LocalBridgeInfo {
                    status: "starting".to_string(),
                    ..Default::default()
                },
                running: None,
                last_stderr: Arc::new(Mutex::new(Vec::new())),
                stop_epoch: 0,
                shutting_down: false,
            }),
            lifecycle_lock: tokio::sync::Mutex::new(()),
            vault_lock,
        }
    }

    pub fn current_info(&self) -> LocalBridgeInfo {
        let mut guard = self.inner.lock().expect("sidecar lock poisoned");
        // Verify child process is still alive if we think it is running
        if guard.info.status == "running" {
            if let Some(ref mut running) = guard.running {
                if let Ok(Some(exit_status)) = running.child.try_wait() {
                    guard.info.status = "error".to_string();
                    let tail = guard
                        .last_stderr
                        .lock()
                        .map(|v| v.join(" | "))
                        .unwrap_or_default();
                    guard.info.error = Some(if tail.is_empty() {
                        format!("Local agy-bridge exited unexpectedly ({exit_status}).")
                    } else {
                        format!("Local agy-bridge exited ({exit_status}): {tail}")
                    });
                    guard.running = None;
                }
            }
        }
        guard.info.clone()
    }

    pub async fn start_or_ensure(&self) -> LocalBridgeInfo {
        let _guard = self.lifecycle_lock.lock().await;
        if self.current_info().status == "running" {
            return self.current_info();
        }
        self.start_locked().await
    }

    /// Waits for any in-flight startup to finish, then returns the current bridge info
    /// without endlessly retrying if the bridge previously entered an error state.
    pub async fn wait_or_get_info(&self) -> LocalBridgeInfo {
        let is_starting = self.current_info().status == "starting";
        if is_starting {
            let _guard = self.lifecycle_lock.lock().await;
            let info = self.current_info();
            if info.status == "starting" {
                return self.start_locked().await;
            }
            return info;
        }
        self.current_info()
    }

    pub async fn restart(&self) -> LocalBridgeInfo {
        let _guard = self.lifecycle_lock.lock().await;
        self.stop_locked();
        self.start_locked().await
    }

    pub fn shutdown(&self) {
        self.stop_inner(true);
    }

    fn stop_locked(&self) {
        self.stop_inner(false);
    }

    fn stop_inner(&self, mark_shutting_down: bool) {
        let running = {
            let mut guard = self.inner.lock().expect("sidecar lock poisoned");
            guard.stop_epoch = guard.stop_epoch.wrapping_add(1);
            if mark_shutting_down {
                guard.shutting_down = true;
            }
            guard.info.status = "stopped".to_string();
            guard.running.take()
        };
        if let Some(mut running) = running {
            let _ = running.child.kill();
            let _ = running.child.wait();
            // Dropping `_job` closes the Windows Job Object handle, terminating any remaining child tree
            drop(running);
        }
    }

    fn begin_start_attempt(&self) -> Result<u64, LocalBridgeInfo> {
        let mut guard = self.inner.lock().expect("sidecar lock poisoned");
        if guard.shutting_down {
            guard.info.status = "stopped".to_string();
            return Err(guard.info.clone());
        }
        guard.info.status = "starting".to_string();
        guard.info.error = None;
        Ok(guard.stop_epoch)
    }

    fn can_continue_start(&self, start_epoch: u64) -> Result<(), LocalBridgeInfo> {
        let guard = self.inner.lock().expect("sidecar lock poisoned");
        if guard.shutting_down || guard.stop_epoch != start_epoch {
            return Err(guard.info.clone());
        }
        Ok(())
    }

    async fn start_locked(&self) -> LocalBridgeInfo {
        let start_epoch = match self.begin_start_attempt() {
            Ok(ep) => ep,
            Err(info) => return info,
        };

        let setup = {
            let _vlock = self
                .vault_lock
                .lock()
                .map_err(|_| "Vault lock poisoned".to_string());
            match _vlock {
                Ok(_g) => match prepare_config_and_token() {
                    Ok(s) => s,
                    Err(err) => {
                        return self.record_error_if_epoch(start_epoch, err);
                    }
                },
                Err(err) => return self.record_error_if_epoch(start_epoch, err),
            }
        };

        let bin_path = match locate_sidecar_binary() {
            Ok(p) => p,
            Err(err) => {
                return self.record_error_with_context_if_epoch(
                    start_epoch,
                    err,
                    setup.local_url,
                    setup.remote_url,
                    setup.remote_urls,
                    setup.raw_token,
                    setup.server_name,
                    setup.pairing_uri,
                );
            }
        };

        if let Err(info) = self.can_continue_start(start_epoch) {
            return info;
        }

        let stderr_ring: Arc<Mutex<Vec<String>>> = Arc::new(Mutex::new(Vec::new()));
        let mut cmd = build_sidecar_command(&bin_path, &setup.config_path, &setup.default_cwd);

        let mut child = match cmd.spawn() {
            Ok(c) => c,
            Err(err) => {
                return self.record_error_with_context_if_epoch(
                    start_epoch,
                    format!("Failed to launch agy-bridge at {}: {err}", bin_path.display()),
                    setup.local_url,
                    setup.remote_url,
                    setup.remote_urls,
                    setup.raw_token,
                    setup.server_name,
                    setup.pairing_uri,
                );
            }
        };

        #[cfg(windows)]
        let job = match JobObjectGuard::create_and_assign(&child) {
            Ok(j) => Some(j),
            Err(err) => {
                tracing::error!(
                    "Failed to assign sidecar to Windows Job Object; terminating child: {err}"
                );
                let _ = child.kill();
                let _ = child.wait();
                return self.record_error_with_context_if_epoch(
                    start_epoch,
                    format!("Failed to assign local agy-bridge to Windows Job Object: {err}"),
                    setup.local_url,
                    setup.remote_url,
                    setup.remote_urls,
                    setup.raw_token,
                    setup.server_name,
                    setup.pairing_uri,
                );
            }
        };

        let stdout_pipe = child.stdout.take();
        let stderr_pipe = child.stderr.take();

        let running_sidecar = RunningSidecar {
            child,
            #[cfg(windows)]
            _job: job,
        };
        let commit_res: Result<(), (RunningSidecar, LocalBridgeInfo)> = {
            let mut guard = self.inner.lock().expect("sidecar lock poisoned");
            if guard.shutting_down || guard.stop_epoch != start_epoch {
                Err((running_sidecar, guard.info.clone()))
            } else {
                guard.running = Some(running_sidecar);
                guard.last_stderr = Arc::clone(&stderr_ring);
                guard.info = LocalBridgeInfo {
                    status: "starting".to_string(),
                    local_url: setup.local_url.clone(),
                    remote_url: setup.remote_url.clone(),
                    remote_urls: setup.remote_urls.clone(),
                    token: setup.raw_token.clone(),
                    server_name: setup.server_name.clone(),
                    pairing_uri: setup.pairing_uri.clone(),
                    error: None,
                };
                Ok(())
            }
        };
        if let Err((mut aborted, info)) = commit_res {
            let _ = aborted.child.kill();
            let _ = aborted.child.wait();
            drop(aborted);
            return info;
        }

        // Drain stdout & stderr so child pipes never block (redacting embedded URL secrets).
        if let Some(stdout) = stdout_pipe {
            std::thread::spawn(move || {
                let reader = BufReader::new(stdout);
                for line in reader.lines().map_while(Result::ok) {
                    let safe_line = redact_urls_in_text(&line);
                    tracing::debug!(target: "agy_bridge_stdout", "{safe_line}");
                }
            });
        }
        if let Some(stderr) = stderr_pipe {
            let ring = Arc::clone(&stderr_ring);
            std::thread::spawn(move || {
                let reader = BufReader::new(stderr);
                for line in reader.lines().map_while(Result::ok) {
                    let safe_line = redact_urls_in_text(&line);
                    tracing::info!(target: "agy_bridge_stderr", "{safe_line}");
                    if let Ok(mut buf) = ring.lock() {
                        if buf.len() >= 12 {
                            buf.remove(0);
                        }
                        buf.push(safe_line);
                    }
                }
            });
        }

        // Wait for GET http://127.0.0.1:<local_port>/api/v1/health
        let health_url = format!("{}/api/v1/health", setup.local_url);
        let client = reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(2))
            .build()
            .expect("reqwest client");

        let deadline = Instant::now() + Duration::from_secs(15);
        while Instant::now() < deadline {
            // Check if shutdown/stop superseded this startup or process crashed early
            {
                let mut guard = self.inner.lock().expect("sidecar lock poisoned");
                if guard.shutting_down || guard.stop_epoch != start_epoch || guard.running.is_none()
                {
                    return guard.info.clone();
                }
                if let Some(ref mut running) = guard.running {
                    if let Ok(Some(code)) = running.child.try_wait() {
                        let tail = stderr_ring
                            .lock()
                            .map(|v| v.join(" | "))
                            .unwrap_or_default();
                        guard.running = None;
                        guard.info.status = "error".to_string();
                        guard.info.error = Some(if tail.is_empty() {
                            format!("agy-bridge exited immediately ({code}).")
                        } else {
                            format!("agy-bridge exited ({code}): {tail}")
                        });
                        return guard.info.clone();
                    }
                }
            }

            if let Ok(resp) = client.get(&health_url).send().await {
                if resp.status().is_success() {
                    let mut guard = self.inner.lock().expect("sidecar lock poisoned");
                    if guard.shutting_down
                        || guard.stop_epoch != start_epoch
                        || guard.running.is_none()
                    {
                        return guard.info.clone();
                    }
                    guard.info.status = "running".to_string();
                    guard.info.error = None;
                    tracing::info!(
                        local_url = %guard.info.local_url,
                        remote_url = %guard.info.remote_url,
                        "Local agy-bridge sidecar is healthy"
                    );
                    return guard.info.clone();
                }
            }
            tokio::time::sleep(Duration::from_millis(150)).await;
        }

        if let Err(info) = self.can_continue_start(start_epoch) {
            return info;
        }
        self.stop_locked();
        let tail = stderr_ring
            .lock()
            .map(|v| v.join(" | "))
            .unwrap_or_default();
        let mut guard = self.inner.lock().expect("sidecar lock poisoned");
        if guard.shutting_down {
            return guard.info.clone();
        }
        guard.info = LocalBridgeInfo {
            status: "error".to_string(),
            local_url: setup.local_url,
            remote_url: setup.remote_url,
            remote_urls: setup.remote_urls,
            token: setup.raw_token,
            server_name: setup.server_name,
            pairing_uri: setup.pairing_uri,
            error: Some(if tail.is_empty() {
                format!("Timed out waiting for local agy-bridge health at {health_url}.")
            } else {
                format!("Timed out waiting for agy-bridge health: {tail}")
            }),
        };
        guard.info.clone()
    }

    pub async fn rotate_token(&self) -> Result<LocalBridgeInfo, String> {
        let _guard = self.lifecycle_lock.lock().await;
        let info = self.current_info();
        if info.status != "running" || info.local_url.is_empty() || info.token.is_empty() {
            return Err("Local agy-bridge is not running.".to_string());
        }

        let url = format!("{}/api/v1/pairing/rotate", info.local_url);
        let client = reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(10))
            .build()
            .map_err(|e| format!("Failed to build HTTP client: {e}"))?;

        let resp = client
            .post(&url)
            .bearer_auth(&info.token)
            .json(&serde_json::json!({}))
            .send()
            .await
            .map_err(|e| format!("Failed to call pairing/rotate: {e}"))?;

        let status = resp.status();
        let text = resp
            .text()
            .await
            .map_err(|e| format!("Failed to read pairing/rotate response: {e}"))?;

        if !status.is_success() {
            return Err(format!(
                "Local bridge token rotation failed (HTTP {}): {}",
                status.as_u16(),
                text
            ));
        }

        let parsed: RotateTokenResponse = serde_json::from_str(&text)
            .map_err(|e| format!("Invalid pairing/rotate JSON: {e}"))?;

        if parsed.raw_token.trim().is_empty() {
            return Err("Bridge returned empty rotated token.".to_string());
        }

        // Persist rotated raw token in Windows DPAPI vault under shared vault lock
        {
            let _vlock = self
                .vault_lock
                .lock()
                .map_err(|_| "Vault lock poisoned".to_string())?;
            let mut vault = load_vault()?;
            vault.local_bridge_token = Some(parsed.raw_token.clone());
            save_vault(&vault)?;
        }

        let mut guard = self.inner.lock().expect("sidecar lock poisoned");
        let server_name = if !parsed.server_name.trim().is_empty() {
            parsed.server_name
        } else {
            guard.info.server_name.clone()
        };
        let remote_url = if !parsed.url.trim().is_empty() {
            parsed.url.trim_end_matches('/').to_string()
        } else {
            guard.info.remote_url.clone()
        };
        let pairing_uri = if !parsed.pairing_uri.trim().is_empty() {
            parsed.pairing_uri
        } else {
            build_pairing_uri(&server_name, &remote_url, &parsed.raw_token)
        };

        guard.info.token = parsed.raw_token;
        guard.info.server_name = server_name;
        guard.info.remote_url = remote_url;
        if !parsed.urls.is_empty() {
            guard.info.remote_urls = parsed.urls;
        }
        guard.info.pairing_uri = pairing_uri;
        Ok(guard.info.clone())
    }

    pub async fn notify_proxy_reload(&self, force: bool) -> Result<(), String> {
        let info = self.current_info();
        if info.status != "running" || info.local_url.is_empty() || info.token.is_empty() {
            return Ok(());
        }

        let url = format!("{}/api/v1/system/proxy/reload", info.local_url);
        let client = reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(5))
            .build()
            .map_err(|e| e.to_string())?;

        let resp = client
            .post(&url)
            .bearer_auth(&info.token)
            .json(&serde_json::json!({ "force": force }))
            .send()
            .await
            .map_err(|e| e.to_string())?;

        if !resp.status().is_success() {
            return Err(format!("Proxy reload returned HTTP {}", resp.status()));
        }
        Ok(())
    }

    fn record_error_if_epoch(&self, start_epoch: u64, err: String) -> LocalBridgeInfo {
        let mut guard = self.inner.lock().expect("sidecar lock poisoned");
        if guard.shutting_down || guard.stop_epoch != start_epoch {
            return guard.info.clone();
        }
        guard.info.status = "error".to_string();
        guard.info.error = Some(err);
        guard.info.clone()
    }

    #[allow(clippy::too_many_arguments)]
    fn record_error_with_context_if_epoch(
        &self,
        start_epoch: u64,
        err: String,
        local_url: String,
        remote_url: String,
        remote_urls: Vec<String>,
        token: String,
        server_name: String,
        pairing_uri: String,
    ) -> LocalBridgeInfo {
        let mut guard = self.inner.lock().expect("sidecar lock poisoned");
        if guard.shutting_down || guard.stop_epoch != start_epoch {
            return guard.info.clone();
        }
        guard.info = LocalBridgeInfo {
            status: "error".to_string(),
            local_url,
            remote_url,
            remote_urls,
            token,
            server_name,
            pairing_uri,
            error: Some(err),
        };
        guard.info.clone()
    }
}

impl Drop for SidecarManager {
    fn drop(&mut self) {
        self.shutdown();
    }
}

struct PreparedSidecarSetup {
    config_path: PathBuf,
    default_cwd: PathBuf,
    local_url: String,
    remote_url: String,
    remote_urls: Vec<String>,
    raw_token: String,
    server_name: String,
    pairing_uri: String,
}

fn build_sidecar_command(bin_path: &Path, config_path: &Path, working_dir: &Path) -> Command {
    let mut cmd = Command::new(bin_path);
    cmd.current_dir(working_dir)
        .args(["serve", "--config"])
        .arg(config_path)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    cmd
}

fn load_existing_bridge_config(config_path: &Path) -> Result<Option<BridgeConfigYaml>, String> {
    let raw = match fs::read_to_string(config_path) {
        Ok(content) => content,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(err) => {
            return Err(format!(
                "Failed to read existing {} at {} (refusing to overwrite with defaults): {err}",
                CONFIG_FILE_NAME,
                config_path.display()
            ));
        }
    };
    if raw.trim().is_empty() {
        return Ok(None);
    }
    let parsed: BridgeConfigYaml = serde_yaml::from_str(&raw).map_err(|err| {
        format!(
            "Failed to parse existing {} at {} (refusing to overwrite with defaults): {err}",
            CONFIG_FILE_NAME,
            config_path.display()
        )
    })?;
    Ok(Some(parsed))
}

fn prepare_config_and_token() -> Result<PreparedSidecarSetup, String> {
    let base_dir = app_data_dir()?;
    fs::create_dir_all(&base_dir).map_err(|e| format!("Failed to create app data dir: {e}"))?;

    let config_path = base_dir.join(CONFIG_FILE_NAME);
    let data_dir = base_dir.join("bridge-data");
    let upload_dir = base_dir.join("bridge-uploads");
    let default_cwd = base_dir.join("workspace");
    fs::create_dir_all(&data_dir).map_err(|e| format!("Create bridge-data failed: {e}"))?;
    fs::create_dir_all(&upload_dir).map_err(|e| format!("Create bridge-uploads failed: {e}"))?;
    fs::create_dir_all(&default_cwd).map_err(|e| format!("Create workspace failed: {e}"))?;

    let existing_cfg = load_existing_bridge_config(&config_path)?;

    let mut vault = load_vault()?;
    let (raw_token, token_sha256) = match (&vault.local_bridge_token, &existing_cfg) {
        (Some(tok), Some(cfg))
            if !tok.trim().is_empty()
                && hash_token(tok).eq_ignore_ascii_case(cfg.server.token_sha256.trim()) =>
        {
            (tok.clone(), hash_token(tok))
        }
        (Some(tok), None) if !tok.trim().is_empty() => (tok.clone(), hash_token(tok)),
        _ => {
            let (tok, hash) = generate_bearer_token();
            vault.local_bridge_token = Some(tok.clone());
            save_vault(&vault)?;
            (tok, hash)
        }
    };

    // Detect all active non-virtual Tailscale + physical LAN private IPv4s; fall back to 127.0.0.1 (NEVER 0.0.0.0)
    let detected_ips: Vec<String> = detect_all_private_ips()
        .into_iter()
        .map(|(ip, _)| ip)
        .collect();
    let remote_hosts: Vec<String> = if detected_ips.is_empty() {
        vec!["127.0.0.1".to_string()]
    } else {
        detected_ips
    };

    let remote_host = remote_hosts[0].clone();
    let remote_port = pick_available_port_for_hosts(&remote_hosts, DEFAULT_REMOTE_PORT)?;
    let remote_listen = format!("{remote_host}:{remote_port}");
    validate_listen_addr(&remote_listen)?;

    let mut extra_listen: Vec<String> = Vec::new();
    let mut remote_urls: Vec<String> = vec![format!("http://{remote_listen}")];
    for extra_host in remote_hosts.iter().skip(1) {
        let cand = format!("{extra_host}:{remote_port}");
        if validate_listen_addr(&cand).is_ok() {
            extra_listen.push(cand.clone());
            remote_urls.push(format!("http://{cand}"));
        }
    }

    // Dedicated loopback channel so local Tauri UI never breaks if Wi-Fi/Tailscale changes
    let local_port = pick_free_loopback_port(remote_port)?;
    let local_listen = format!("127.0.0.1:{local_port}");
    validate_listen_addr(&local_listen)?;

    let cfg = build_or_migrate_bridge_config(
        existing_cfg,
        &remote_listen,
        extra_listen,
        &local_listen,
        &token_sha256,
        &data_dir,
        &upload_dir,
        &default_cwd,
    );

    let effective_default_cwd = validate_safe_user_path(&cfg.agy.default_cwd)
        .map_err(|e| format!("Invalid agy.default_cwd in {CONFIG_FILE_NAME}: {e}"))?;
    fs::create_dir_all(&effective_default_cwd)
        .map_err(|e| format!("Create effective default_cwd failed: {e}"))?;

    let yaml_str =
        serde_yaml::to_string(&cfg).map_err(|e| format!("Serialize bridge-config.yaml: {e}"))?;
    atomic_write(&config_path, yaml_str.as_bytes())?;

    let local_url = format!("http://{local_listen}");
    let remote_url = format!("http://{remote_listen}");
    let server_name = cfg
        .server
        .name
        .clone()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(default_hostname);
    let pairing_uri = build_pairing_uri(&server_name, &remote_url, &raw_token);

    Ok(PreparedSidecarSetup {
        config_path,
        default_cwd: effective_default_cwd,
        local_url,
        remote_url,
        remote_urls,
        raw_token,
        server_name,
        pairing_uri,
    })
}

#[allow(clippy::too_many_arguments)]
fn build_or_migrate_bridge_config(
    existing_cfg: Option<BridgeConfigYaml>,
    remote_listen: &str,
    extra_listen: Vec<String>,
    local_listen: &str,
    token_sha256: &str,
    data_dir: &Path,
    upload_dir: &Path,
    default_cwd: &Path,
) -> BridgeConfigYaml {
    let mut cfg = existing_cfg.unwrap_or_else(|| BridgeConfigYaml {
        server: BridgeServerYaml {
            name: Some(default_hostname()),
            listen: remote_listen.to_string(),
            extra_listen: extra_listen.clone(),
            local_listen: local_listen.to_string(),
            token_sha256: token_sha256.to_string(),
            extra: BTreeMap::new(),
        },
        proxy: BridgeProxyYaml::default(),
        agy: BridgeAgyYaml {
            binary_path: String::new(),
            default_cwd: default_cwd.to_string_lossy().into_owned(),
            app_data_dir: DEFAULT_PRIMARY_APP_DATA_DIR.to_string(),
            extra_app_data_dirs: vec![DEFAULT_EXTRA_APP_DATA_DIR.to_string()],
            auto_discover_workspaces: Some(true),
            extra_env: Vec::new(),
            disable_telemetry: false,
            auto_approve_all: None,
            warm_pool: None,
            extra: BTreeMap::new(),
        },
        storage: BridgeStorageYaml {
            data_dir: data_dir.to_string_lossy().into_owned(),
            upload_dir: upload_dir.to_string_lossy().into_owned(),
            max_upload_mb: default_max_upload_mb(),
            attachment_ttl_hours: default_attachment_ttl_hours(),
            extra: BTreeMap::new(),
        },
        projects: Vec::new(),
        extra: BTreeMap::new(),
    });

    if cfg
        .server
        .name
        .as_deref()
        .map(str::trim)
        .unwrap_or("")
        .is_empty()
    {
        cfg.server.name = Some(default_hostname());
    }
    cfg.server.listen = remote_listen.to_string();
    cfg.server.extra_listen = extra_listen;
    cfg.server.local_listen = local_listen.to_string();
    cfg.server.token_sha256 = token_sha256.to_string();

    if cfg.proxy.mode.trim().is_empty() {
        cfg.proxy.mode = "system".to_string();
    }
    if cfg.storage.data_dir.trim().is_empty() {
        cfg.storage.data_dir = data_dir.to_string_lossy().into_owned();
    }
    if cfg.storage.upload_dir.trim().is_empty() {
        cfg.storage.upload_dir = upload_dir.to_string_lossy().into_owned();
    }
    if cfg.agy.default_cwd.trim().is_empty() {
        cfg.agy.default_cwd = default_cwd.to_string_lossy().into_owned();
    }
    // v0.4.0 -> v0.4.1 migration: automatically enable official ACP workspace discovery and
    // Antigravity Desktop App + CLI app-data-dir discovery on local desktop configs unless
    // the user explicitly configured custom values.
    if cfg.agy.auto_discover_workspaces.is_none() {
        cfg.agy.auto_discover_workspaces = Some(true);
    }
    if cfg.agy.app_data_dir.trim().is_empty() {
        cfg.agy.app_data_dir = DEFAULT_PRIMARY_APP_DATA_DIR.to_string();
        if cfg.agy.extra_app_data_dirs.is_empty() {
            cfg.agy.extra_app_data_dirs = vec![DEFAULT_EXTRA_APP_DATA_DIR.to_string()];
        }
    }

    cfg
}

fn pick_available_port_for_hosts(hosts: &[String], preferred: u16) -> Result<u16, String> {
    let primary = hosts.first().map(String::as_str).unwrap_or("127.0.0.1");
    let all_preferred_free = hosts
        .iter()
        .all(|h| TcpListener::bind((h.as_str(), preferred)).is_ok());
    if all_preferred_free {
        return Ok(preferred);
    }
    for _ in 0..8 {
        let listener = TcpListener::bind((primary, 0))
            .map_err(|e| format!("Failed to find available port on {primary}: {e}"))?;
        let port = listener
            .local_addr()
            .map_err(|e| format!("Failed to read local port on {primary}: {e}"))?
            .port();
        drop(listener);
        if hosts
            .iter()
            .skip(1)
            .all(|h| TcpListener::bind((h.as_str(), port)).is_ok())
        {
            return Ok(port);
        }
    }
    pick_available_port(primary, preferred)
}

fn pick_available_port(host: &str, preferred: u16) -> Result<u16, String> {
    if TcpListener::bind((host, preferred)).is_ok() {
        return Ok(preferred);
    }
    let listener = TcpListener::bind((host, 0))
        .map_err(|e| format!("Failed to find available port on {host}: {e}"))?;
    let port = listener
        .local_addr()
        .map_err(|e| format!("Failed to read local port on {host}: {e}"))?
        .port();
    Ok(port)
}

fn pick_free_loopback_port(avoid_port: u16) -> Result<u16, String> {
    for _ in 0..8 {
        let listener = TcpListener::bind(("127.0.0.1", 0))
            .map_err(|e| format!("Failed to allocate local loopback port: {e}"))?;
        let port = listener
            .local_addr()
            .map_err(|e| format!("Failed to read local loopback port: {e}"))?
            .port();
        if port != avoid_port {
            return Ok(port);
        }
    }
    Err("Unable to allocate distinct local loopback port.".to_string())
}

pub fn generate_bearer_token() -> (String, String) {
    let mut bytes = [0u8; 32];
    rand::rngs::OsRng.fill_bytes(&mut bytes);
    let raw = format!(
        "agyb_{}",
        base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(bytes)
    );
    let digest = hash_token(&raw);
    (raw, digest)
}

pub fn hash_token(raw: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(raw.as_bytes());
    hex::encode(hasher.finalize())
}

/// Builds the canonical `agybridge://v1/pair?name=...&url=...&token=...` URI
/// matching `agy-bridge/internal/pairing/pairing.go`.
pub fn build_pairing_uri(name: &str, url: &str, token: &str) -> String {
    format!(
        "agybridge://v1/pair?name={}&url={}&token={}",
        encode_query_component(name.trim()),
        encode_query_component(url.trim().trim_end_matches('/')),
        encode_query_component(token.trim())
    )
}

fn encode_query_component(value: &str) -> String {
    let encoded: String = url::form_urlencoded::byte_serialize(value.as_bytes()).collect();
    encoded.replace('+', "%20")
}

fn default_hostname() -> String {
    #[cfg(windows)]
    {
        if let Ok(name) = std::env::var("COMPUTERNAME") {
            let trimmed = name.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }
    if let Ok(name) = std::env::var("HOSTNAME") {
        let trimmed = name.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    "Antigravity-PC".to_string()
}

fn is_real_binary(p: &Path) -> bool {
    p.metadata()
        .map(|m| m.is_file() && m.len() >= MIN_REAL_SIDECAR_BYTES)
        .unwrap_or(false)
}

/// Locates the bundled `agy-bridge` sidecar binary in production or dev layouts.
pub fn locate_sidecar_binary() -> Result<PathBuf, String> {
    let mut candidates: Vec<PathBuf> = Vec::new();

    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            #[cfg(windows)]
            {
                candidates.push(dir.join("agy-bridge.exe"));
                candidates.push(dir.join("agy-bridge-x86_64-pc-windows-msvc.exe"));
                candidates.push(dir.join("binaries").join("agy-bridge-x86_64-pc-windows-msvc.exe"));
                candidates.push(dir.join("binaries").join("agy-bridge.exe"));
            }
            #[cfg(not(windows))]
            {
                candidates.push(dir.join("agy-bridge"));
                candidates.push(dir.join("binaries").join("agy-bridge"));
            }
        }
    }

    #[cfg(debug_assertions)]
    {
        let manifest_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        #[cfg(windows)]
        {
            candidates.push(
                manifest_dir
                    .join("binaries")
                    .join("agy-bridge-x86_64-pc-windows-msvc.exe"),
            );
            candidates.push(
                manifest_dir
                    .join("..")
                    .join("..")
                    .join("dist")
                    .join("agy-bridge-windows-amd64.exe"),
            );
            candidates.push(
                manifest_dir
                    .join("..")
                    .join("..")
                    .join("agy-bridge")
                    .join("agy-bridge.exe"),
            );
        }
        #[cfg(not(windows))]
        {
            candidates.push(manifest_dir.join("binaries").join("agy-bridge"));
            candidates.push(
                manifest_dir
                    .join("..")
                    .join("..")
                    .join("dist")
                    .join("agy-bridge-linux-amd64"),
            );
        }
    }

    for cand in &candidates {
        if is_real_binary(cand) {
            return Ok(cand.clone());
        }
    }

    Err(format!(
        "Bundled agy-bridge sidecar binary not found. Checked: {}",
        candidates
            .iter()
            .take(4)
            .map(|p| p.display().to_string())
            .collect::<Vec<_>>()
            .join(", ")
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_valid_agyb_token_and_sha256() {
        let (tok, digest) = generate_bearer_token();
        assert!(tok.starts_with("agyb_"));
        assert_eq!(digest.len(), 64);
        assert_eq!(hash_token(&tok), digest);
    }

    #[test]
    fn builds_canonical_pairing_uri() {
        let uri = build_pairing_uri(
            "My Desktop PC",
            "http://100.64.0.10:8787/",
            "agyb_test123",
        );
        assert_eq!(
            uri,
            "agybridge://v1/pair?name=My%20Desktop%20PC&url=http%3A%2F%2F100.64.0.10%3A8787&token=agyb_test123"
        );
    }

    #[test]
    fn picks_free_port_when_preferred_port_is_occupied() {
        let occupied = TcpListener::bind(("127.0.0.1", 0)).expect("bind occupied port");
        let busy_port = occupied.local_addr().expect("busy addr").port();

        let hosts = vec!["127.0.0.1".to_string()];
        let chosen = pick_available_port_for_hosts(&hosts, busy_port)
            .expect("should pick an alternate free port");
        assert_ne!(chosen, busy_port);
        assert!(chosen > 0);
        drop(occupied);
    }

    #[test]
    fn creates_fresh_config_with_auto_discover_and_app_data_dirs() {
        let cfg = build_or_migrate_bridge_config(
            None,
            "100.64.0.5:8787",
            vec!["192.168.1.5:8787".to_string()],
            "127.0.0.1:8788",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            Path::new("C:\\AppData\\agy-desktop\\bridge-data"),
            Path::new("C:\\AppData\\agy-desktop\\bridge-uploads"),
            Path::new("C:\\AppData\\agy-desktop\\workspace"),
        );

        assert_eq!(cfg.agy.auto_discover_workspaces, Some(true));
        assert_eq!(cfg.agy.app_data_dir, "antigravity");
        assert_eq!(
            cfg.agy.extra_app_data_dirs,
            vec!["antigravity-cli".to_string()]
        );

        let yaml = serde_yaml::to_string(&cfg).expect("serialize yaml");
        assert!(yaml.contains("auto_discover_workspaces: true"));
        assert!(yaml.contains("app_data_dir: antigravity"));
        assert!(yaml.contains("antigravity-cli"));
    }

    #[test]
    fn migrates_v040_config_enabling_auto_discover_and_preserving_token_and_projects() {
        let legacy_v040_yaml = r#"
server:
  name: "My-Win-PC"
  listen: "192.168.1.10:8787"
  local_listen: "127.0.0.1:51234"
  token_sha256: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
proxy:
  mode: "manual"
  manual_url: "http://127.0.0.1:7897"
agy:
  binary_path: ""
  default_cwd: "C:\\Users\\Alice\\AppData\\Roaming\\agy-desktop\\workspace"
  extra_env:
    - "CUSTOM_FLAG=1"
  disable_telemetry: true
storage:
  data_dir: "C:\\Users\\Alice\\AppData\\Roaming\\agy-desktop\\bridge-data"
  upload_dir: "C:\\Users\\Alice\\AppData\\Roaming\\agy-desktop\\bridge-uploads"
  max_upload_mb: 25
  attachment_ttl_hours: 72
projects:
  - id: "existing-repo"
    name: "Existing Repo"
    path: "C:\\Users\\Alice\\Projects\\existing-repo"
"#;

        let parsed: BridgeConfigYaml =
            serde_yaml::from_str(legacy_v040_yaml).expect("parse v0.4.0 bridge-config.yaml");
        assert_eq!(parsed.agy.auto_discover_workspaces, None);
        assert!(parsed.agy.app_data_dir.is_empty());

        let migrated = build_or_migrate_bridge_config(
            Some(parsed),
            "192.168.1.10:8787",
            Vec::new(),
            "127.0.0.1:51235",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            Path::new("C:\\Users\\Alice\\AppData\\Roaming\\agy-desktop\\bridge-data"),
            Path::new("C:\\Users\\Alice\\AppData\\Roaming\\agy-desktop\\bridge-uploads"),
            Path::new("C:\\Users\\Alice\\AppData\\Roaming\\agy-desktop\\workspace"),
        );

        assert_eq!(migrated.agy.auto_discover_workspaces, Some(true));
        assert_eq!(migrated.agy.app_data_dir, "antigravity");
        assert_eq!(
            migrated.agy.extra_app_data_dirs,
            vec!["antigravity-cli".to_string()]
        );
        // Existing token, server name, proxy, extra_env, telemetry, and projects MUST be preserved.
        assert_eq!(migrated.server.name.as_deref(), Some("My-Win-PC"));
        assert_eq!(
            migrated.server.token_sha256,
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        );
        assert_eq!(migrated.proxy.mode, "manual");
        assert_eq!(migrated.proxy.manual_url, "http://127.0.0.1:7897");
        assert_eq!(migrated.agy.extra_env, vec!["CUSTOM_FLAG=1".to_string()]);
        assert!(migrated.agy.disable_telemetry);
        assert_eq!(migrated.projects.len(), 1);
        assert_eq!(migrated.projects[0]["id"], "existing-repo");
    }

    #[test]
    fn respects_explicit_user_overrides_on_existing_config() {
        let custom_yaml = r#"
server:
  name: "Hardened-PC"
  listen: "127.0.0.1:8787"
  token_sha256: "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
agy:
  app_data_dir: "custom-app-dir"
  auto_discover_workspaces: false
"#;
        let parsed: BridgeConfigYaml =
            serde_yaml::from_str(custom_yaml).expect("parse custom config");

        let migrated = build_or_migrate_bridge_config(
            Some(parsed),
            "127.0.0.1:8787",
            Vec::new(),
            "127.0.0.1:8788",
            "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            Path::new("C:\\data"),
            Path::new("C:\\uploads"),
            Path::new("C:\\workspace"),
        );

        assert_eq!(migrated.agy.auto_discover_workspaces, Some(false));
        assert_eq!(migrated.agy.app_data_dir, "custom-app-dir");
        assert!(migrated.agy.extra_app_data_dirs.is_empty());
    }

    #[test]
    fn sidecar_command_sets_current_dir_to_default_cwd() {
        let bin = Path::new("C:\\Program Files\\Antigravity\\agy-bridge.exe");
        let cfg = Path::new("C:\\Users\\Alice\\AppData\\Roaming\\agy-desktop\\bridge-config.yaml");
        let cwd = Path::new("C:\\Users\\Alice\\AppData\\Roaming\\agy-desktop\\workspace");

        let cmd = build_sidecar_command(bin, cfg, cwd);
        assert_eq!(cmd.get_current_dir(), Some(cwd));
        let args: Vec<&std::ffi::OsStr> = cmd.get_args().collect();
        assert_eq!(args.len(), 3);
        assert_eq!(args[0], "serve");
        assert_eq!(args[1], "--config");
        assert_eq!(args[2], cfg.as_os_str());
    }

    #[test]
    fn preserves_warm_pool_config_and_omits_when_absent() {
        let fresh = build_or_migrate_bridge_config(
            None,
            "127.0.0.1:8787",
            Vec::new(),
            "127.0.0.1:8788",
            "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
            Path::new("C:\\data"),
            Path::new("C:\\uploads"),
            Path::new("C:\\workspace"),
        );
        assert!(fresh.agy.warm_pool.is_none());
        let fresh_yaml = serde_yaml::to_string(&fresh).expect("serialize fresh config");
        assert!(!fresh_yaml.contains("warm_pool"));

        let yaml_with_warm_pool = r#"
server:
  name: "Warm-PC"
  listen: "127.0.0.1:8787"
  token_sha256: "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
agy:
  app_data_dir: "antigravity"
  auto_discover_workspaces: true
  warm_pool:
    enabled: false
    initial_idle: 0
    min_idle: 0
    max_overflow: 2
    custom_hint: "keep"
"#;
        let parsed: BridgeConfigYaml =
            serde_yaml::from_str(yaml_with_warm_pool).expect("parse config with warm_pool");
        let migrated = build_or_migrate_bridge_config(
            Some(parsed),
            "127.0.0.1:8787",
            Vec::new(),
            "127.0.0.1:8789",
            "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
            Path::new("C:\\data"),
            Path::new("C:\\uploads"),
            Path::new("C:\\workspace"),
        );
        let serialized = serde_yaml::to_string(&migrated).expect("serialize migrated config");
        assert!(serialized.contains("warm_pool:"));
        assert!(!serialized.contains("extra:"));

        let reparsed: BridgeConfigYaml =
            serde_yaml::from_str(&serialized).expect("reparse serialized config");
        let wp = reparsed
            .agy
            .warm_pool
            .expect("warm_pool should survive round-trip");
        assert_eq!(wp.enabled, Some(false));
        assert_eq!(wp.initial_idle, Some(0));
        assert_eq!(wp.min_idle, Some(0));
        assert_eq!(wp.max_overflow, Some(2));
        assert_eq!(
            wp.extra.get("custom_hint"),
            Some(&serde_yaml::Value::String("keep".to_string()))
        );
    }

    #[test]
    fn preserves_auto_approve_all_and_unknown_yaml_keys_across_roundtrip() {
        let yaml_with_extras = r#"
server:
  name: "Extra-PC"
  listen: "127.0.0.1:8787"
  token_sha256: "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"
  allow_all_interfaces: false
  custom_server_flag: "srv-keep"
proxy:
  mode: "system"
  custom_proxy_opt: 42
agy:
  app_data_dir: "antigravity"
  auto_discover_workspaces: true
  auto_approve_all: true
  future_agy_setting:
    nested: true
storage:
  data_dir: "C:\\data"
  upload_dir: "C:\\uploads"
  retention_days: 30
future_top_level: "top-keep"
"#;
        let parsed: BridgeConfigYaml =
            serde_yaml::from_str(yaml_with_extras).expect("parse yaml with extra keys");
        assert_eq!(parsed.agy.auto_approve_all, Some(true));

        let migrated = build_or_migrate_bridge_config(
            Some(parsed),
            "127.0.0.1:8787",
            Vec::new(),
            "127.0.0.1:8790",
            "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
            Path::new("C:\\data"),
            Path::new("C:\\uploads"),
            Path::new("C:\\workspace"),
        );
        let serialized = serde_yaml::to_string(&migrated).expect("serialize migrated yaml");
        assert!(serialized.contains("auto_approve_all: true"));
        assert!(!serialized.contains("extra:"));

        let reparsed: BridgeConfigYaml =
            serde_yaml::from_str(&serialized).expect("reparse migrated yaml");
        assert_eq!(reparsed.agy.auto_approve_all, Some(true));
        assert_eq!(
            reparsed.server.extra.get("custom_server_flag"),
            Some(&serde_yaml::Value::String("srv-keep".to_string()))
        );
        assert_eq!(
            reparsed.server.extra.get("allow_all_interfaces"),
            Some(&serde_yaml::Value::Bool(false))
        );
        assert_eq!(
            reparsed.proxy.extra.get("custom_proxy_opt"),
            Some(&serde_yaml::Value::Number(serde_yaml::Number::from(42)))
        );
        assert!(reparsed.agy.extra.contains_key("future_agy_setting"));
        assert_eq!(
            reparsed.storage.extra.get("retention_days"),
            Some(&serde_yaml::Value::Number(serde_yaml::Number::from(30)))
        );
        assert_eq!(
            reparsed.extra.get("future_top_level"),
            Some(&serde_yaml::Value::String("top-keep".to_string()))
        );
    }

    #[test]
    fn rejects_gemini_default_cwd_from_config() {
        assert!(validate_safe_user_path(r"C:\Users\Alice\.gemini").is_err());
        assert!(validate_safe_user_path(r"\\.\C:\Users\Alice\.gemini.").is_err());
        assert!(validate_safe_user_path(r"C:\Users\Alice\.gemini:$DATA").is_err());
    }

    #[test]
    fn loads_go_valid_yaml_without_server_name_and_preserves_settings() {
        let dir = tempfile::tempdir().expect("tempdir");
        let cfg_path = dir.path().join(CONFIG_FILE_NAME);
        let go_valid_yaml = r#"
server:
  listen: "100.64.0.10:8787"
  token_sha256: "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
proxy:
  mode: "direct"
projects:
  - id: "p1"
    name: "Repo"
    path: "C:\\Work\\Repo"
"#;
        fs::write(&cfg_path, go_valid_yaml).expect("write go-valid yaml");

        let loaded = load_existing_bridge_config(&cfg_path)
            .expect("missing server.name must parse cleanly")
            .expect("existing config should return Some");
        assert!(loaded.server.name.is_none());
        assert_eq!(loaded.proxy.mode, "direct");
        assert_eq!(loaded.projects.len(), 1);

        let migrated = build_or_migrate_bridge_config(
            Some(loaded),
            "100.64.0.10:8787",
            Vec::new(),
            "127.0.0.1:8791",
            "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
            Path::new("C:\\data"),
            Path::new("C:\\uploads"),
            Path::new("C:\\workspace"),
        );
        assert!(migrated
            .server
            .name
            .as_deref()
            .is_some_and(|n| !n.trim().is_empty()));
        assert_eq!(migrated.proxy.mode, "direct");
        assert_eq!(migrated.projects.len(), 1);
    }

    #[test]
    fn load_existing_bridge_config_refuses_malformed_yaml_without_overwriting() {
        let dir = tempfile::tempdir().expect("tempdir");
        let missing_path = dir.path().join("missing-config.yaml");
        assert!(load_existing_bridge_config(&missing_path)
            .expect("missing file initializes defaults")
            .is_none());

        let blank_path = dir.path().join("blank-config.yaml");
        fs::write(&blank_path, "   \n\t\n").expect("write blank file");
        assert!(load_existing_bridge_config(&blank_path)
            .expect("whitespace-only file initializes defaults")
            .is_none());

        let corrupt_path = dir.path().join(CONFIG_FILE_NAME);
        let corrupt_bytes = b"server:\n  listen: [unterminated\nprojects: : invalid\n";
        fs::write(&corrupt_path, corrupt_bytes).expect("write malformed yaml");
        let err = load_existing_bridge_config(&corrupt_path)
            .expect_err("malformed existing bridge-config.yaml must return Err");
        assert!(err.contains(CONFIG_FILE_NAME));
        assert_eq!(
            fs::read(&corrupt_path).expect("read back malformed yaml"),
            corrupt_bytes
        );
    }

    #[test]
    fn sidecar_shutdown_invalidates_racing_start_epoch() {
        let mgr = SidecarManager::new(Arc::new(Mutex::new(())));
        let epoch = mgr
            .begin_start_attempt()
            .expect("initial start attempt should obtain epoch");
        assert!(mgr.can_continue_start(epoch).is_ok());

        // Concurrent shutdown during startup must invalidate the captured start epoch and block further starts.
        mgr.shutdown();
        let aborted = mgr
            .can_continue_start(epoch)
            .expect_err("shutdown must invalidate in-flight start epoch");
        assert_eq!(aborted.status, "stopped");

        // Error recording from the superseded attempt must not clobber stopped status.
        let after_err = mgr.record_error_if_epoch(epoch, "late error".to_string());
        assert_eq!(after_err.status, "stopped");
        assert!(after_err.error.is_none());

        // Subsequent start attempts after shutdown are refused cleanly.
        let refused = mgr
            .begin_start_attempt()
            .expect_err("start after shutdown must be refused");
        assert_eq!(refused.status, "stopped");
    }
}
