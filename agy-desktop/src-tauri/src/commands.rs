use serde::Deserialize;
use tauri::{AppHandle, Manager, State};
use tauri_plugin_autostart::ManagerExt as AutostartExt;
use tauri_plugin_dialog::DialogExt;
use tauri_plugin_notification::NotificationExt;

use crate::bridge_io::{
    execute_http_request, execute_upload_file, BridgeHttpRequest, BridgeHttpResponse,
    BridgeUploadRequest, BridgeUploadResponse, BridgeWsConnectRequest,
};
use crate::clipboard::{self, ClipboardAttachment};
use crate::desktop_actions;
use crate::pty::{PtyKillRequest, PtyResizeRequest, PtySpawnRequest, PtySpawnResponse, PtyWriteRequest};
use crate::security::validate_safe_user_path;
use crate::sidecar::LocalBridgeInfo;
use crate::sysproxy::{read_windows_proxy_status, WindowsProxyStatus};
use crate::tray::TrayBadgePayload;
use crate::vault::{
    apply_preferences_patch, load_vault, remove_remote_server, save_preferences, save_vault,
    upsert_remote_server, AppPreferences, RemoteServerProfile, SaveRemoteServerInput,
    UpdateAppPreferencesInput,
};
use crate::AppState;

#[derive(Debug, Clone, Deserialize)]
pub struct DialogFileFilter {
    pub name: String,
    pub extensions: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct NativeNotificationPayload {
    pub title: String,
    pub body: String,
    #[allow(dead_code)]
    pub tag: Option<String>,
    #[allow(dead_code)]
    pub urgency: Option<String>,
}

// --- Local Sidecar Bridge Commands ---

#[tauri::command(rename_all = "snake_case")]
pub async fn get_local_bridge_info(state: State<'_, AppState>) -> Result<LocalBridgeInfo, String> {
    Ok(state.sidecar.wait_or_get_info().await)
}

#[tauri::command(rename_all = "snake_case")]
pub async fn restart_local_bridge(state: State<'_, AppState>) -> Result<LocalBridgeInfo, String> {
    Ok(state.sidecar.restart().await)
}

#[tauri::command(rename_all = "snake_case")]
pub async fn rotate_local_bridge_token(
    state: State<'_, AppState>,
) -> Result<LocalBridgeInfo, String> {
    state.sidecar.rotate_token().await
}

// --- DPAPI-Protected Remote Server Profile Commands ---

#[tauri::command(rename_all = "snake_case")]
pub fn list_remote_servers(state: State<'_, AppState>) -> Result<Vec<RemoteServerProfile>, String> {
    let _lock = state.vault_lock.lock().map_err(|_| "Vault lock poisoned")?;
    let vault = load_vault()?;
    Ok(vault.remote_servers)
}

#[tauri::command(rename_all = "snake_case")]
pub fn save_remote_server(
    state: State<'_, AppState>,
    server: SaveRemoteServerInput,
) -> Result<RemoteServerProfile, String> {
    let _lock = state.vault_lock.lock().map_err(|_| "Vault lock poisoned")?;
    let mut vault = load_vault()?;
    let saved = upsert_remote_server(&mut vault, server)?;
    save_vault(&vault)?;
    Ok(saved)
}

#[tauri::command(rename_all = "snake_case")]
pub fn delete_remote_server(
    app: AppHandle,
    state: State<'_, AppState>,
    id: String,
) -> Result<(), String> {
    state.ws.disconnect(&app, &id);
    let _lock = state.vault_lock.lock().map_err(|_| "Vault lock poisoned")?;
    let mut vault = load_vault()?;
    remove_remote_server(&mut vault, &id);
    save_vault(&vault)
}

// --- Direct HTTP / Upload / WebSocket Bridge Transport (Bypasses Windows System Proxy by default) ---

#[tauri::command(rename_all = "snake_case")]
pub async fn bridge_http_request(
    state: State<'_, AppState>,
    req: BridgeHttpRequest,
) -> Result<BridgeHttpResponse, String> {
    execute_http_request(&state.http_clients, req).await
}

#[tauri::command(rename_all = "snake_case")]
pub async fn bridge_upload_file(
    state: State<'_, AppState>,
    req: BridgeUploadRequest,
) -> Result<BridgeUploadResponse, String> {
    execute_upload_file(&state.http_clients, req).await
}

#[tauri::command(rename_all = "snake_case")]
pub fn bridge_ws_connect(
    app: AppHandle,
    state: State<'_, AppState>,
    req: BridgeWsConnectRequest,
) -> Result<(), String> {
    state.ws.connect(app, req)
}

#[tauri::command(rename_all = "snake_case")]
pub fn bridge_ws_disconnect(
    app: AppHandle,
    state: State<'_, AppState>,
    server_id: String,
) -> Result<(), String> {
    state.ws.disconnect(&app, &server_id);
    Ok(())
}

// --- Windows System Proxy Status ---

#[tauri::command(rename_all = "snake_case")]
pub async fn get_windows_proxy_status() -> Result<WindowsProxyStatus, String> {
    tauri::async_runtime::spawn_blocking(read_windows_proxy_status)
        .await
        .map_err(|e| format!("Windows proxy status task failed: {e}"))
}

// --- Native File / Folder Dialogs (strictly rejecting ~/.gemini) ---

#[tauri::command(rename_all = "snake_case")]
pub async fn pick_folder_dialog(
    app: AppHandle,
    title: Option<String>,
) -> Result<Option<String>, String> {
    let picked = tokio::task::spawn_blocking(move || {
        let mut builder = app.dialog().file();
        if let Some(t) = title.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            builder = builder.set_title(t);
        }
        builder.blocking_pick_folder()
    })
    .await
    .map_err(|e| format!("Folder dialog task failed: {e}"))?;

    match picked {
        Some(fp) => {
            let path = fp
                .into_path()
                .map_err(|e| format!("Invalid selected folder path: {e}"))?;
            let path_str = path.to_string_lossy().into_owned();
            validate_safe_user_path(&path_str)?;
            Ok(Some(path_str))
        }
        None => Ok(None),
    }
}

#[tauri::command(rename_all = "snake_case")]
pub async fn pick_files_dialog(
    app: AppHandle,
    multiple: Option<bool>,
    filters: Option<Vec<DialogFileFilter>>,
) -> Result<Vec<String>, String> {
    let allow_multiple = multiple.unwrap_or(true);
    let picked = tokio::task::spawn_blocking(move || {
        let mut builder = app.dialog().file();
        if let Some(list) = filters {
            for f in list {
                let ext_refs: Vec<&str> = f.extensions.iter().map(String::as_str).collect();
                if !ext_refs.is_empty() {
                    builder = builder.add_filter(&f.name, &ext_refs);
                }
            }
        }
        if allow_multiple {
            builder.blocking_pick_files()
        } else {
            builder.blocking_pick_file().map(|one| vec![one])
        }
    })
    .await
    .map_err(|e| format!("File dialog task failed: {e}"))?;

    match picked {
        Some(files) => {
            let mut out = Vec::with_capacity(files.len());
            for fp in files {
                let path = fp
                    .into_path()
                    .map_err(|e| format!("Invalid selected file path: {e}"))?;
                let path_str = path.to_string_lossy().into_owned();
                validate_safe_user_path(&path_str)?;
                out.push(path_str);
            }
            Ok(out)
        }
        None => Ok(Vec::new()),
    }
}

#[tauri::command(rename_all = "snake_case")]
pub fn read_clipboard_attachments() -> Result<Vec<ClipboardAttachment>, String> {
    clipboard::read_clipboard_attachments()
}

// --- Native OS Launchers & Official agy Login ---

#[tauri::command(rename_all = "snake_case")]
pub fn open_in_explorer(path: String) -> Result<(), String> {
    desktop_actions::open_in_explorer(&path)
}

#[tauri::command(rename_all = "snake_case")]
pub fn open_in_terminal(cwd: String, shell: Option<String>) -> Result<(), String> {
    desktop_actions::open_in_terminal(&cwd, shell.as_deref())
}

#[tauri::command(rename_all = "snake_case")]
pub fn open_in_editor(path: String, editor: Option<String>) -> Result<(), String> {
    desktop_actions::open_in_editor(&path, editor.as_deref())
}

#[tauri::command(rename_all = "snake_case")]
pub fn launch_agy_login() -> Result<(), String> {
    desktop_actions::launch_agy_login()
}

// --- Notifications, Preferences, Autostart & Tray ---

#[tauri::command(rename_all = "snake_case")]
pub fn show_native_notification(
    app: AppHandle,
    payload: NativeNotificationPayload,
) -> Result<(), String> {
    let title = payload.title.trim();
    let body = payload.body.trim();
    if title.is_empty() && body.is_empty() {
        return Ok(());
    }

    app.notification()
        .builder()
        .title(if title.is_empty() { "Tern" } else { title })
        .body(body)
        .show()
        .map_err(|e| format!("Failed to display notification: {e}"))
}

#[tauri::command(rename_all = "snake_case")]
pub fn get_app_preferences(
    app: AppHandle,
    state: State<'_, AppState>,
) -> Result<AppPreferences, String> {
    let mut prefs = state
        .preferences
        .lock()
        .map_err(|_| "Preferences lock poisoned")?
        .clone();
    if let Ok(actual_autostart) = app.autolaunch().is_enabled() {
        prefs.launch_at_login = actual_autostart;
    }
    Ok(prefs)
}

#[tauri::command(rename_all = "snake_case")]
pub fn set_app_preferences(
    app: AppHandle,
    state: State<'_, AppState>,
    prefs: UpdateAppPreferencesInput,
) -> Result<AppPreferences, String> {
    let want_autostart = prefs.launch_at_login;
    let next = {
        let mut guard = state
            .preferences
            .lock()
            .map_err(|_| "Preferences lock poisoned")?;
        let updated = apply_preferences_patch(&guard, prefs)?;
        save_preferences(&updated)?;
        *guard = updated.clone();
        updated
    };

    if let Some(enable) = want_autostart {
        let mgr = app.autolaunch();
        let res = if enable { mgr.enable() } else { mgr.disable() };
        if let Err(err) = res {
            tracing::warn!("Failed to update autostart setting ({enable}): {err}");
            return Err(format!("Failed to update Launch at Login setting: {err}"));
        }
    }

    Ok(next)
}

#[tauri::command(rename_all = "snake_case")]
pub fn update_tray_badge(
    state: State<'_, AppState>,
    payload: TrayBadgePayload,
) -> Result<(), String> {
    state.tray.update_badge(&payload)
}

// --- ConPTY Interactive Terminal ---

#[tauri::command(rename_all = "snake_case")]
pub fn pty_spawn(
    app: AppHandle,
    state: State<'_, AppState>,
    req: PtySpawnRequest,
) -> Result<PtySpawnResponse, String> {
    state.pty.spawn(app, req)
}

#[tauri::command(rename_all = "snake_case")]
pub fn pty_write(state: State<'_, AppState>, req: PtyWriteRequest) -> Result<(), String> {
    state.pty.write(&req)
}

#[tauri::command(rename_all = "snake_case")]
pub fn pty_resize(state: State<'_, AppState>, req: PtyResizeRequest) -> Result<(), String> {
    state.pty.resize(&req)
}

#[tauri::command(rename_all = "snake_case")]
pub fn pty_kill(state: State<'_, AppState>, req: PtyKillRequest) -> Result<(), String> {
    state.pty.kill(&req.pty_id)
}

// --- Custom Titlebar Window Controls (supplementing core:window:allow-*) ---

#[tauri::command(rename_all = "snake_case")]
pub fn window_minimize(app: AppHandle) -> Result<(), String> {
    if let Some(win) = app.get_webview_window("main") {
        win.minimize().map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command(rename_all = "snake_case")]
pub fn window_toggle_maximize(app: AppHandle) -> Result<bool, String> {
    if let Some(win) = app.get_webview_window("main") {
        let maximized = win.is_maximized().map_err(|e| e.to_string())?;
        if maximized {
            win.unmaximize().map_err(|e| e.to_string())?;
            return Ok(false);
        } else {
            win.maximize().map_err(|e| e.to_string())?;
            return Ok(true);
        }
    }
    Ok(false)
}

#[tauri::command(rename_all = "snake_case")]
pub fn window_is_maximized(app: AppHandle) -> Result<bool, String> {
    if let Some(win) = app.get_webview_window("main") {
        return win.is_maximized().map_err(|e| e.to_string());
    }
    Ok(false)
}

#[tauri::command(rename_all = "snake_case")]
pub fn window_close(app: AppHandle, state: State<'_, AppState>) -> Result<(), String> {
    if state.close_to_tray() {
        if let Some(win) = app.get_webview_window("main") {
            let _ = win.hide();
        }
    } else {
        state.shutdown_all();
        app.exit(0);
    }
    Ok(())
}
