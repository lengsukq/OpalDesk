use serde_json::Value;
use std::sync::Mutex;
use tauri::{
    AppHandle, Emitter, Manager, PhysicalPosition, WebviewUrl, WebviewWindow, WebviewWindowBuilder,
};

pub const CALL_HUD_LABEL: &str = "call-hud";
/// Visible iOS pill banner is ~384×84 (expands cleanly up to ~134 when SMS chips open)
/// inside a 432×184 transparent canvas (24px margin on all sides) with native DWM window
/// shadow disabled (`shadow(false)`) so the CSS rounded pill shadow feathers cleanly with
/// zero square corners or rectangular clipping.
const CALL_HUD_WIDTH: f64 = 432.0;
const CALL_HUD_HEIGHT: f64 = 184.0;
const CALL_HUD_SHADOW_MARGIN_X: f64 = 24.0;
const CALL_HUD_SHADOW_MARGIN_TOP: f64 = 18.0;

#[cfg(target_os = "windows")]
const CALL_HUD_BROWSER_ARGS: &str =
    "--disable-features=msWebOOUI,msPdfOOUI,msSmartScreenProtection --autoplay-policy=no-user-gesture-required";

#[derive(Default)]
pub struct CallHudManager {
    latest_state: Mutex<Option<Value>>,
}

impl CallHudManager {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn current_state(&self) -> Option<Value> {
        self.latest_state
            .lock()
            .ok()
            .and_then(|guard| guard.clone())
    }

    pub fn update_state(&self, app: &AppHandle, state: Value) -> Result<bool, String> {
        if let Ok(mut guard) = self.latest_state.lock() {
            *guard = Some(state.clone());
        }
        let win = ensure_call_hud_window(app)?;
        let _ = win.set_focusable(false);
        position_top_right(&win);
        show_window_without_activating(&win);
        let _ = win.emit("opaldesk:call-state", &state);
        Ok(true)
    }

    pub fn hide(&self, app: &AppHandle) -> bool {
        if let Ok(mut guard) = self.latest_state.lock() {
            *guard = None;
        }
        if let Some(win) = app.get_webview_window(CALL_HUD_LABEL) {
            hide_window_silently(&win);
            return true;
        }
        false
    }

    /// Destroys the Call HUD window completely (used during app shutdown so a hidden HUD
    /// never keeps the process alive as a zombie when `hide_to_tray_on_close` is false).
    pub fn destroy(&self, app: &AppHandle) {
        if let Ok(mut guard) = self.latest_state.lock() {
            *guard = None;
        }
        if let Some(win) = app.get_webview_window(CALL_HUD_LABEL) {
            let _ = win.destroy();
        }
    }

    pub fn dispatch_action(&self, app: &AppHandle, action: Value) -> Result<bool, String> {
        app.emit_to("main", "opaldesk:call-hud-action", action)
            .map_err(|e| format!("无法转发通话控制指令: {e}"))?;
        Ok(true)
    }
}

fn ensure_call_hud_window(app: &AppHandle) -> Result<WebviewWindow, String> {
    if let Some(existing) = app.get_webview_window(CALL_HUD_LABEL) {
        return Ok(existing);
    }

    let builder = WebviewWindowBuilder::new(
        app,
        CALL_HUD_LABEL,
        WebviewUrl::App("call-hud.html".into()),
    )
    .title("OpalDesk Call")
    .inner_size(CALL_HUD_WIDTH, CALL_HUD_HEIGHT)
    .decorations(false)
    .shadow(false)
    .transparent(true)
    .always_on_top(true)
    .skip_taskbar(true)
    .resizable(false)
    .focused(false)
    .visible(false)
    .disable_drag_drop_handler();

    #[cfg(target_os = "windows")]
    let builder = builder.additional_browser_args(CALL_HUD_BROWSER_ARGS);

    let win = builder
        .build()
        .map_err(|e| format!("无法创建来电悬浮控制窗: {e}"))?;
    let _ = win.set_focusable(false);
    position_top_right(&win);
    Ok(win)
}

fn show_window_without_activating(win: &WebviewWindow) {
    #[cfg(target_os = "windows")]
    {
        if let Ok(hwnd) = win.hwnd() {
            #[link(name = "user32")]
            extern "system" {
                fn ShowWindow(hwnd: *mut std::ffi::c_void, n_cmd_show: i32) -> i32;
                fn SetWindowPos(
                    hwnd: *mut std::ffi::c_void,
                    hwnd_insert_after: *mut std::ffi::c_void,
                    x: i32,
                    y: i32,
                    cx: i32,
                    cy: i32,
                    u_flags: u32,
                ) -> i32;
            }
            const SW_SHOWNOACTIVATE: i32 = 4;
            const SWP_NOSIZE: u32 = 0x0001;
            const SWP_NOMOVE: u32 = 0x0002;
            const SWP_NOACTIVATE: u32 = 0x0010;
            const SWP_SHOWWINDOW: u32 = 0x0040;
            let raw_hwnd = hwnd.0 as *mut std::ffi::c_void;
            let hwnd_topmost = (-1isize) as *mut std::ffi::c_void;
            unsafe {
                let _ = ShowWindow(raw_hwnd, SW_SHOWNOACTIVATE);
                let _ = SetWindowPos(
                    raw_hwnd,
                    hwnd_topmost,
                    0,
                    0,
                    0,
                    0,
                    SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW,
                );
            }
            return;
        }
    }
    let _ = win.show();
}

fn hide_window_silently(win: &WebviewWindow) {
    #[cfg(target_os = "windows")]
    {
        if let Ok(hwnd) = win.hwnd() {
            #[link(name = "user32")]
            extern "system" {
                fn ShowWindow(hwnd: *mut std::ffi::c_void, n_cmd_show: i32) -> i32;
            }
            const SW_HIDE: i32 = 0;
            unsafe {
                let _ = ShowWindow(hwnd.0 as *mut std::ffi::c_void, SW_HIDE);
            }
        }
    }
    let _ = win.hide();
}

fn position_top_right(win: &WebviewWindow) {
    if let Ok(Some(monitor)) = win.primary_monitor() {
        let scale = monitor.scale_factor();
        let mon_size = monitor.size();
        let mon_pos = monitor.position();
        let hud_w = (CALL_HUD_WIDTH * scale).round() as i32;
        let visible_margin_x = ((16.0 - CALL_HUD_SHADOW_MARGIN_X) * scale).round() as i32;
        let visible_margin_y = ((18.0 - CALL_HUD_SHADOW_MARGIN_TOP) * scale).round() as i32;
        let x = mon_pos.x + (mon_size.width as i32) - hud_w - visible_margin_x;
        let y = mon_pos.y + visible_margin_y.max(0);
        let _ = win.set_position(PhysicalPosition::new(x.max(mon_pos.x), y));
    }
}
