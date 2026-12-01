use serde::Deserialize;
use std::sync::Mutex;
use tauri::image::Image;
use tauri::menu::{MenuBuilder, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIcon, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager, Wry};

use crate::AppState;

const TRAY_ID: &str = "antigravity-tray";
const MENU_SHOW_HIDE: &str = "tray_show_hide";
const MENU_STATUS: &str = "tray_status";
const MENU_PAIRING: &str = "tray_open_pairing";
const MENU_QUIT: &str = "tray_quit";

#[derive(Debug, Clone, Deserialize)]
pub struct TrayBadgePayload {
    pub running_count: u32,
    pub pending_permissions: u32,
}

pub struct TrayController {
    tray: TrayIcon<Wry>,
    status_item: MenuItem<Wry>,
}

pub struct TrayState {
    inner: Mutex<Option<TrayController>>,
}

impl TrayState {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(None),
        }
    }

    pub fn set_controller(&self, controller: TrayController) {
        if let Ok(mut guard) = self.inner.lock() {
            *guard = Some(controller);
        }
    }

    pub fn update_badge(&self, payload: &TrayBadgePayload) -> Result<(), String> {
        let label = format_tray_status(payload.running_count, payload.pending_permissions);
        let tooltip = format!("Antigravity — {label}");
        let guard = self.inner.lock().map_err(|_| "Tray state lock poisoned")?;
        if let Some(ref ctrl) = *guard {
            let _ = ctrl.status_item.set_text(&label);
            let _ = ctrl.tray.set_tooltip(Some(&tooltip));
        }
        Ok(())
    }
}

pub fn format_tray_status(running_count: u32, pending_permissions: u32) -> String {
    match (running_count, pending_permissions) {
        (0, 0) => "Idle".to_string(),
        (r, 0) => format!("{r} Running"),
        (0, 1) => "1 Pending Approval".to_string(),
        (0, p) => format!("{p} Pending Approvals"),
        (r, 1) => format!("{r} Running · 1 Pending Approval"),
        (r, p) => format!("{r} Running · {p} Pending Approvals"),
    }
}

pub fn setup_system_tray(app: &AppHandle) -> Result<(), String> {
    let show_hide = MenuItem::with_id(app, MENU_SHOW_HIDE, "Show / Hide Antigravity", true, None::<&str>)
        .map_err(|e| format!("Tray show/hide item: {e}"))?;
    let status_item = MenuItem::with_id(app, MENU_STATUS, "Idle", false, None::<&str>)
        .map_err(|e| format!("Tray status item: {e}"))?;
    let sep1 = PredefinedMenuItem::separator(app).map_err(|e| format!("Tray sep1: {e}"))?;
    let open_pairing = MenuItem::with_id(app, MENU_PAIRING, "Open Local Pairing QR", true, None::<&str>)
        .map_err(|e| format!("Tray pairing item: {e}"))?;
    let sep2 = PredefinedMenuItem::separator(app).map_err(|e| format!("Tray sep2: {e}"))?;
    let quit = MenuItem::with_id(app, MENU_QUIT, "Quit Antigravity", true, None::<&str>)
        .map_err(|e| format!("Tray quit item: {e}"))?;

    let menu = MenuBuilder::new(app)
        .items(&[&show_hide, &status_item, &sep1, &open_pairing, &sep2, &quit])
        .build()
        .map_err(|e| format!("Build tray menu: {e}"))?;

    let icon = Image::from_bytes(include_bytes!("../icons/tray-icon.png"))
        .map_err(|e| format!("Load embedded tray icon: {e}"))?;

    let tray = TrayIconBuilder::with_id(TRAY_ID)
        .icon(icon)
        .tooltip("Antigravity — Idle")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id().as_ref() {
            MENU_SHOW_HIDE => {
                toggle_main_window(app);
            }
            MENU_PAIRING => {
                show_and_focus_main_window(app);
                let _ = app.emit("tray-open-pairing", serde_json::json!({}));
            }
            MENU_QUIT => {
                if let Some(state) = app.try_state::<AppState>() {
                    state.shutdown_all();
                }
                app.exit(0);
            }
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_and_focus_main_window(tray.app_handle());
            }
        })
        .build(app)
        .map_err(|e| format!("Build tray icon: {e}"))?;

    if let Some(state) = app.try_state::<AppState>() {
        state.tray.set_controller(TrayController { tray, status_item });
    }
    Ok(())
}

pub fn show_and_focus_main_window(app: &AppHandle) {
    if let Some(win) = app.get_webview_window("main") {
        let _ = win.unminimize();
        let _ = win.show();
        let _ = win.set_focus();
    }
}

fn toggle_main_window(app: &AppHandle) {
    if let Some(win) = app.get_webview_window("main") {
        let visible = win.is_visible().unwrap_or(false);
        let minimized = win.is_minimized().unwrap_or(false);
        if visible && !minimized {
            let _ = win.hide();
        } else {
            let _ = win.unminimize();
            let _ = win.show();
            let _ = win.set_focus();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_tray_badge_labels_cleanly() {
        assert_eq!(format_tray_status(0, 0), "Idle");
        assert_eq!(format_tray_status(2, 0), "2 Running");
        assert_eq!(format_tray_status(0, 1), "1 Pending Approval");
        assert_eq!(format_tray_status(0, 3), "3 Pending Approvals");
        assert_eq!(format_tray_status(2, 1), "2 Running · 1 Pending Approval");
        assert_eq!(format_tray_status(4, 2), "4 Running · 2 Pending Approvals");
    }
}
