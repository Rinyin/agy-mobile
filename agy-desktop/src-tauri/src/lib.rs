pub mod bridge_io;
pub mod clipboard;
pub mod commands;
pub mod desktop_actions;
pub mod pty;
pub mod security;
pub mod sidecar;
pub mod sysproxy;
pub mod tray;
pub mod vault;

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use tauri::{Manager, RunEvent, WindowEvent};
use tauri_plugin_autostart::MacosLauncher;

use bridge_io::{HttpClients, WsManager};
use pty::PtyManager;
use sidecar::SidecarManager;
use tray::TrayState;
use vault::{load_preferences, AppPreferences};

pub struct AppState {
    pub sidecar: Arc<SidecarManager>,
    pub http_clients: HttpClients,
    pub ws: Arc<WsManager>,
    pub pty: PtyManager,
    pub tray: TrayState,
    pub preferences: Mutex<AppPreferences>,
    pub vault_lock: Arc<Mutex<()>>,
    pub shutdown_flag: Arc<AtomicBool>,
}

impl AppState {
    pub fn new() -> Self {
        let vault_lock = Arc::new(Mutex::new(()));
        Self {
            sidecar: Arc::new(SidecarManager::new(Arc::clone(&vault_lock))),
            http_clients: HttpClients::new(),
            ws: Arc::new(WsManager::new()),
            pty: PtyManager::new(),
            tray: TrayState::new(),
            preferences: Mutex::new(load_preferences()),
            vault_lock,
            shutdown_flag: Arc::new(AtomicBool::new(false)),
        }
    }

    pub fn close_to_tray(&self) -> bool {
        self.preferences
            .lock()
            .map(|p| p.close_to_tray)
            .unwrap_or(true)
    }

    pub fn shutdown_all(&self) {
        if self.shutdown_flag.swap(true, Ordering::SeqCst) {
            return;
        }
        tracing::info!("Shutting down Antigravity desktop backend (WS, PTYs, sidecar)...");
        self.ws.disconnect_all();
        self.pty.kill_all();
        self.sidecar.shutdown();
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let _ = tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .try_init();

    let state = AppState::new();

    let app = tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_autostart::init(
            MacosLauncher::LaunchAgent,
            None,
        ))
        .manage(state)
        .invoke_handler(tauri::generate_handler![
            commands::get_local_bridge_info,
            commands::restart_local_bridge,
            commands::rotate_local_bridge_token,
            commands::list_remote_servers,
            commands::save_remote_server,
            commands::delete_remote_server,
            commands::bridge_http_request,
            commands::bridge_upload_file,
            commands::bridge_ws_connect,
            commands::bridge_ws_disconnect,
            commands::get_windows_proxy_status,
            commands::pick_folder_dialog,
            commands::pick_files_dialog,
            commands::read_clipboard_attachments,
            commands::open_in_explorer,
            commands::open_in_terminal,
            commands::open_in_editor,
            commands::launch_agy_login,
            commands::show_native_notification,
            commands::get_app_preferences,
            commands::set_app_preferences,
            commands::update_tray_badge,
            commands::pty_spawn,
            commands::pty_write,
            commands::pty_resize,
            commands::pty_kill,
            commands::window_minimize,
            commands::window_toggle_maximize,
            commands::window_is_maximized,
            commands::window_close,
        ])
        .setup(|app| {
            let handle = app.handle().clone();
            if let Err(err) = tray::setup_system_tray(&handle) {
                tracing::error!("Failed to initialize system tray: {err}");
            }

            let state = app.state::<AppState>();
            let sidecar_boot = Arc::clone(&state.sidecar);
            tauri::async_runtime::spawn(async move {
                let info = sidecar_boot.start_or_ensure().await;
                if let Some(ref err) = info.error {
                    tracing::warn!("Initial local agy-bridge start error: {err}");
                }
            });

            sysproxy::spawn_windows_proxy_watcher(
                handle,
                Arc::clone(&state.sidecar),
                Arc::clone(&state.shutdown_flag),
            );

            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                let app = window.app_handle();
                let should_hide = app
                    .try_state::<AppState>()
                    .map(|s| s.close_to_tray())
                    .unwrap_or(false);
                if should_hide {
                    api.prevent_close();
                    let _ = window.hide();
                }
            }
        })
        .build(tauri::generate_context!())
        .expect("error while building Antigravity Tauri application");

    app.run(|app_handle, event| {
        if let RunEvent::Exit = event {
            if let Some(state) = app_handle.try_state::<AppState>() {
                state.shutdown_all();
            }
        }
    });
}
