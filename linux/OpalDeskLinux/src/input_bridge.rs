//! Bin-side Wayland input bindings: `wl_seat` (`wl_pointer`, `wl_keyboard`,
//! `wl_touch`), `zwp_text_input_v3` (IME commits) and `wl_data_device`
//! (drag-in), feeding `opal-input`'s pure mappers and the upload pump.
//!
//! The thread opens its own `EventQueue` on the shell's connection (with its
//! own `wl_registry`) so the shell's frame-callback loop is never starved;
//! concurrent blocking dispatches of two queues on one connection are
//! supported by wayland-client.
//!
//! Keyboard unicode comes from `xkb_state_key_get_utf32`; modifier state is
//! derived from `wl_keyboard.modifiers` (Alt = Mod1, Super = Mod4, AltGr =
//! ISO_Level3_Shift is deliberately **not** mapped to Alt so AltGr-composed
//! characters stay on the text path) and written into
//! `KeyboardRouter::modifiers_mut`. Keyboard `leave` calls
//! `KeyboardRouter::reset` so no key stays logically stuck.
//!
//! Every input command is routed to the single (desktop) session handle.
//!
//! # Primary-button finger emulation
//!
//! Left-button press/drag/release sequences are delivered as `INPUT_TOUCH`
//! (single `TOOL_TYPE_FINGER` pointer, [`FINGER_POINTER_ID`]) instead of
//! `INPUT_MOUSE`. Real-device A/B (USB plain + Wi-Fi TLS, 2026-11-30): mouse
//! taps act but mouse drags are ignored by the phone side — the daemon
//! injects cast-path mouse events as raw `SOURCE_MOUSE` motion streams that
//! touch-first Android UIs (workstation, H5) do not consume, while an
//! identical `INPUT_TOUCH` drag sequence visibly drags. This mirrors the
//! daemon's own window-path policy
//! (`MouseRoutingPolicy::shouldMapPrimaryMouseClickToTouch`); hover, scroll
//! and secondary/tertiary buttons stay pure mouse (no touch equivalent).

use std::io::Seek;
use std::os::fd::AsFd;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use wayland_client::protocol::{
    wl_data_device, wl_data_device_manager, wl_data_offer, wl_keyboard, wl_pointer, wl_registry,
    wl_seat, wl_touch,
};
use wayland_client::{Connection, Dispatch, EventQueue, Proxy, QueueHandle, WEnum};
use wayland_protocols::wp::text_input::zv3::client::{
    zwp_text_input_manager_v3, zwp_text_input_v3,
};
use xkbcommon::xkb;

use opal_input::mouse::{
    mouse_button_down, mouse_button_up, mouse_hover_exit, mouse_move, mouse_scroll,
};
use opal_input::{map_button, CanvasGeometry, KeyboardRouter, TouchTracker};
use opal_wayland_shell::WindowHandle;
use opalcast_session::SessionHandle;

/// Evdev code of the primary (left) pointer button.
const EVDEV_BTN_LEFT: u16 = 0x110;
/// Android pointer id used for the mouse-emulated finger. Distinct from the
/// compositor's small wl_touch ids (0..) so a concurrent real touch on the
/// phone side can never share the id with the emulated gesture.
const FINGER_POINTER_ID: u32 = 10;

/// Pure decision table for primary-button finger emulation: only the left
/// button is delivered as `INPUT_TOUCH`; every other button (and hover and
/// scroll) keeps the raw `INPUT_MOUSE` channel.
fn is_finger_emulated_button(evdev: u16) -> bool {
    evdev == EVDEV_BTN_LEFT
}

use crate::error::AppError;
use crate::opal_log;
use crate::session_runner::UiShared;
use crate::transfer_bridge::{parse_uri_list, UploadMsg, UploadRequest, MAX_URI_LIST_BYTES};

/// Dependencies shared with the front-end threads.
pub struct InputShared {
    /// The (desktop) session every input command is routed to.
    pub primary: SessionHandle,
    /// The main streaming window (client shortcuts like F11 target it).
    pub primary_window: WindowHandle,
    /// Current fullscreen state (F11 toggle bookkeeping; the compositor's
    /// reconfigure is what actually resizes the window).
    pub fullscreen: AtomicBool,
    /// Window/stream geometry for canvas mapping.
    pub ui: Arc<UiShared>,
    /// IME visibility requests from `SessionEvent::ImeRequest`.
    pub ime_rx: Mutex<std::sync::mpsc::Receiver<bool>>,
    /// Drag-in uploads / upload acks (single pump channel).
    pub upload_tx: Sender<UploadMsg>,
    /// Set when the process is shutting down.
    pub quit: Arc<AtomicBool>,
}

/// Registry global snapshot collected on the input queue.
#[derive(Debug, Default, Clone, Copy)]
struct Globals {
    seat: Option<(u32, u32)>,
    data_device_manager: Option<(u32, u32)>,
    text_input_manager: Option<(u32, u32)>,
}

/// Wayland v1-9 sends one key press/release pair; the client generates
/// repeats using the seat's repeat_info, respecting xkb's per-key repeat flag.
struct KeyRepeat {
    interval: Option<Duration>,
    delay: Duration,
    active: Option<(u16, Instant)>,
}

impl Default for KeyRepeat {
    fn default() -> Self {
        // wl_keyboard v1-3 has no repeat_info; use the conventional fallback
        // until a v4+ compositor supplies its rate/delay (including rate 0).
        let mut repeat = Self {
            interval: None,
            delay: Duration::ZERO,
            active: None,
        };
        repeat.configure(25, 600);
        repeat
    }
}

impl KeyRepeat {
    fn configure(&mut self, rate: i32, delay: i32) {
        self.interval =
            (rate > 0 && delay >= 0).then(|| Duration::from_millis((1000 / rate as u64).max(1)));
        self.delay = Duration::from_millis(delay.max(0) as u64);
        if self.interval.is_none() {
            self.active = None;
        }
    }

    fn press(&mut self, key: u16, repeats: bool, now: Instant) {
        self.active = if repeats && self.interval.is_some() {
            Some((key, now + self.delay))
        } else {
            None
        };
    }

    fn release(&mut self, key: u16) {
        if self.active.is_some_and(|(pressed, _)| pressed == key) {
            self.active = None;
        }
    }

    fn timeout(&self, now: Instant) -> Option<Duration> {
        self.active
            .map(|(_, deadline)| deadline.saturating_duration_since(now))
    }

    fn due(&mut self, now: Instant) -> Option<u16> {
        let (key, deadline) = self.active?;
        if now < deadline {
            return None;
        }
        self.active = Some((key, now + self.interval?));
        Some(key)
    }
}

#[cfg(test)]
mod key_repeat_tests {
    use super::*;

    #[test]
    fn repeat_obeys_delay_interval_release_and_focus_loss() {
        let mut repeat = KeyRepeat::default();
        let start = Instant::now();
        repeat.configure(20, 250);
        repeat.press(14, true, start);
        assert_eq!(repeat.timeout(start), Some(Duration::from_millis(250)));
        assert_eq!(repeat.due(start + Duration::from_millis(249)), None);
        assert_eq!(repeat.due(start + Duration::from_millis(250)), Some(14));
        assert_eq!(repeat.due(start + Duration::from_millis(299)), None);
        assert_eq!(repeat.due(start + Duration::from_millis(300)), Some(14));
        repeat.release(15);
        assert!(repeat.active.is_some());
        repeat.release(14);
        assert_eq!(repeat.due(start + Duration::from_secs(1)), None);
        repeat.press(14, true, start);
        repeat.active = None; // wl_keyboard.leave
        assert_eq!(repeat.due(start + Duration::from_secs(1)), None);
    }

    #[test]
    fn rate_zero_and_nonrepeatable_keys_never_schedule() {
        let mut repeat = KeyRepeat::default();
        let now = Instant::now();
        repeat.press(14, true, now);
        assert_eq!(repeat.timeout(now), Some(Duration::from_millis(600)));
        repeat.configure(0, 250);
        repeat.press(14, true, now);
        assert!(repeat.active.is_none());
        repeat.configure(20, 250);
        repeat.press(42, false, now); // modifier / non-repeatable xkb key
        assert!(repeat.active.is_none());
        repeat.press(14, true, now);
        repeat.configure(0, 250);
        assert!(repeat.active.is_none());
    }
}

/// Per-thread Wayland + mapping state.
struct InputState {
    shared: Arc<InputShared>,
    globals: Globals,
    seat: Option<wl_seat::WlSeat>,
    text_input: Option<zwp_text_input_v3::ZwpTextInputV3>,
    xkb_context: xkb::Context,
    xkb_state: Option<xkb::State>,
    router: KeyboardRouter,
    key_repeat: KeyRepeat,
    touch: TouchTracker,
    pointer_focused: bool,
    pointer_pos: (f32, f32),
    /// Currently pressed pointer buttons (evdev codes; deduplicated, bounded).
    pressed_buttons: Vec<u16>,
    /// Coordinate-space instrumentation enabled via
    /// `OPALDESK_LINUX_INPUT_DEBUG=1` (verified once at construction).
    debug: bool,
    /// Primary-button finger emulation (`Some` while the left button is
    /// held): pointer motion and the release are delivered as `INPUT_TOUCH`
    /// through this single-pointer tracker instead of `INPUT_MOUSE`.
    ///
    /// Real-device rationale (2026-11-30, USB + Wi-Fi A/B verified): the
    /// daemon injects remote-session mouse events as raw
    /// `SOURCE_MOUSE`/`TOOL_TYPE_MOUSE` motion events. Android touch-first
    /// UIs (the on-device workstation, H5 pages) respond to mouse
    /// down/up for taps but ignore mouse drag move streams, so left-button
    /// drags never moved anything. The daemon's own window path applies the
    /// same policy in Java (`MouseRoutingPolicy.
    /// shouldMapPrimaryMouseClickToTouch`: primary-button down/move/up are
    /// delivered as `SOURCE_TOUCHSCREEN`/`TOOL_TYPE_FINGER`; hover, scroll
    /// and secondary/tertiary buttons stay pure mouse). This mirrors that
    /// policy client-side for the cast path, which the daemon cannot do
    /// without changing its injected event shape.
    finger_drag: Option<TouchTracker>,
    /// Motions delivered during the current finger drag (reported on release).
    drag_motions: u64,
    /// Total hover motions seen (periodic send diagnostics under
    /// `OPALDESK_LINUX_INPUT_DEBUG=1`).
    hover_motions: u64,
    scroll_h: f32,
    scroll_v: f32,
    emit_scroll_on_frame: bool,
    seat_version: u32,
    ime_shown: bool,
    data_device: Option<wl_data_device::WlDataDevice>,
    /// Drag offers seen (id -> proxy); mime lists live in their user data.
    drag_offer: Option<wl_data_offer::WlDataOffer>,
}

impl InputState {
    fn new(shared: Arc<InputShared>) -> InputState {
        InputState {
            shared,
            globals: Globals::default(),
            seat: None,
            text_input: None,
            xkb_context: xkb::Context::new(xkb::CONTEXT_NO_FLAGS),
            xkb_state: None,
            router: KeyboardRouter::new(),
            key_repeat: KeyRepeat::default(),
            touch: TouchTracker::new(CanvasGeometry::new(0, 0, 0, 0)),
            pointer_focused: false,
            pointer_pos: (0.0, 0.0),
            pressed_buttons: Vec::new(),
            debug: std::env::var("OPALDESK_LINUX_INPUT_DEBUG")
                .map(|v| v == "1" || v.eq_ignore_ascii_case("true"))
                .unwrap_or(false),
            finger_drag: None,
            drag_motions: 0,
            hover_motions: 0,
            scroll_h: 0.0,
            scroll_v: 0.0,
            emit_scroll_on_frame: false,
            seat_version: 0,
            ime_shown: false,
            data_device: None,
            drag_offer: None,
        }
    }

    fn geometry(&self) -> CanvasGeometry {
        self.shared.ui.canvas_geometry()
    }

    fn route_pointer(&self) -> SessionHandle {
        self.shared.primary.clone()
    }

    fn route_keyboard(&self) -> SessionHandle {
        self.shared.primary.clone()
    }

    fn route_touch(&self) -> SessionHandle {
        self.shared.primary.clone()
    }

    fn send(&self, session: &SessionHandle, commands: Vec<opal_contract::ControlCommand>) {
        for command in commands {
            let _ = session.command(command);
        }
    }

    fn send_one(&self, session: &SessionHandle, command: Option<opal_contract::ControlCommand>) {
        if let Some(command) = command {
            let _ = session.command(command);
        }
    }

    fn send_key(&mut self, key: u16, action: opal_contract::KeyAction) {
        // Recompute unicode on each repeat so modifier changes while held
        // affect both the text and hardware-key routes.
        let unicode = self.xkb_state.as_ref().and_then(|xkb_state| {
            char::from_u32(xkb_state.key_get_utf32(xkb::Keycode::new(u32::from(key) + 8)))
        });
        let commands = self.router.on_key(key, action, unicode);
        let route = self.route_keyboard();
        self.send(&route, commands);
    }

    /// Pressed-button snapshot for the Android `buttons` bitmask, including
    /// `transitioning` (both press and release carry the full snapshot per
    /// the `opal-input` mapper contract).
    fn button_snapshot(&mut self, evdev: u16, transitioning_down: bool) -> u32 {
        if transitioning_down
            && !self.pressed_buttons.contains(&evdev)
            && self.pressed_buttons.len() < 16
        {
            self.pressed_buttons.push(evdev);
        }
        let mut mask = 0u32;
        for &code in &self.pressed_buttons {
            mask |= map_button(code).unwrap_or(0);
        }
        if !transitioning_down {
            self.pressed_buttons.retain(|&code| code != evdev);
        }
        mask
    }

    /// Syncs the router's modifier state from a `wl_keyboard.modifiers`
    /// event (integration fact: Alt = Mod1, Super = Mod4, AltGr =
    /// ISO_Level3_Shift is NOT mapped to Alt).
    fn sync_modifiers(&mut self, depressed: u32, latched: u32, locked: u32, group: u32) {
        if let Some(state) = &mut self.xkb_state {
            state.update_mask(depressed, latched, locked, 0, 0, group);
        }
        const SHIFT: u32 = 1 << 0;
        const CAPS_LOCK: u32 = 1 << 1;
        const CTRL: u32 = 1 << 2;
        const MOD1_ALT: u32 = 1 << 3;
        const MOD2_NUM_LOCK: u32 = 1 << 4;
        const MOD4_SUPER: u32 = 1 << 6;

        let held = depressed | latched;
        let mods = self.router.modifiers_mut();
        mods.shift_left = held & SHIFT != 0;
        mods.shift_right = false;
        mods.ctrl_left = held & CTRL != 0;
        mods.ctrl_right = false;
        mods.alt_left = held & MOD1_ALT != 0;
        // AltGr (ISO_Level3_Shift, usually Mod5) intentionally stays false:
        // composed characters must remain on the INPUT_TEXT path.
        mods.alt_right = false;
        mods.meta_left = held & MOD4_SUPER != 0;
        mods.meta_right = false;
        mods.caps_lock = locked & CAPS_LOCK != 0;
        mods.num_lock = locked & MOD2_NUM_LOCK != 0;
        mods.scroll_lock = false;
    }

    fn apply_ime_request(&mut self, show: bool) {
        if show == self.ime_shown {
            return;
        }
        self.ime_shown = show;
        let Some(text_input) = &self.text_input else {
            return;
        };
        if show {
            text_input.enable();
        } else {
            text_input.disable();
        }
        text_input.commit();
    }
}

// ===== User-data markers =====

/// Registry binding marker.
struct RegistryData;
/// wl_seat marker.
struct SeatData;
/// wl_pointer marker.
struct PointerData;
/// wl_keyboard marker.
struct KeyboardData;
/// wl_touch marker.
struct TouchData;
/// text-input marker.
struct TextInputData;
/// wl_data_device_manager / wl_data_device marker.
struct DeviceData;
/// Per-offer mime list shared with the offer dispatcher.
struct OfferData {
    mimes: Mutex<Vec<String>>,
}

// ===== Thread entry =====

/// One `OPALDESK_LINUX_INPUT: DEBUG` line exposing the pointer coordinate
/// spaces end to end (`OPALDESK_LINUX_INPUT_DEBUG=1`):
///
/// ```text
/// DEBUG button-down raw=(x,y) logical_max=(w,h) geo_window=(w,h) mapped=(x,y)
/// ```
///
/// `raw` is the `wl_pointer` surface-local coordinate; `logical_max` and
/// `geo_window` are both the window size fed to [`CanvasGeometry`] (they
/// coincide because `UiShared.window_size` is the single source — the
/// diagnostic value is comparing `raw`'s observed range against them: when
/// `geo_window` exceeds the compositor's true logical extents, every mapped
/// click is shrunk by the fractional scale). `mapped` is the stream-space
/// result sent to the device.
fn log_pointer_debug(tag: &str, raw_x: f32, raw_y: f32, geo: &CanvasGeometry) {
    let mapped = geo
        .map_to_stream(raw_x, raw_y)
        .map(|(x, y)| format!("({x:.1},{y:.1})"))
        .unwrap_or_else(|| "None".to_string());
    opal_log!(
        "INPUT",
        "DEBUG {} raw=({:.1},{:.1}) logical_max=({},{}) geo_window=({},{}) mapped={}",
        tag,
        raw_x,
        raw_y,
        geo.window_width,
        geo.window_height,
        geo.window_width,
        geo.window_height,
        mapped,
    );
}

/// Spawns the input bridge thread. Exits with a log line when the
/// compositor offers no `wl_seat` (headless environments simply run without
/// input).
pub fn spawn(shared: Arc<InputShared>, connection: &Connection) -> std::thread::JoinHandle<()> {
    let connection = connection.clone();
    std::thread::Builder::new()
        .name("opaldesk-input".to_string())
        .spawn(move || {
            if let Err(err) = run(&connection, shared) {
                opal_log!("INPUT", "WARN input bridge stopped: {err}");
            }
        })
        .expect("spawn input bridge thread")
}

fn run(connection: &Connection, shared: Arc<InputShared>) -> Result<(), AppError> {
    let mut queue: EventQueue<InputState> = connection.new_event_queue();
    let qh = queue.handle();
    let display = connection.display();
    let registry = display.get_registry(&qh, RegistryData);

    let mut state = InputState::new(Arc::clone(&shared));
    // One roundtrip collects the global events emitted for our registry.
    queue
        .roundtrip(&mut state)
        .map_err(|e| AppError::Io(format!("input globals roundtrip failed: {e}")))?;

    let globals = state.globals;
    let Some((seat_name, seat_version)) = globals.seat else {
        opal_log!("INPUT", "INFO no wl_seat global; input disabled");
        return Ok(());
    };
    let seat_version = seat_version.min(9);
    state.seat_version = seat_version;
    state.emit_scroll_on_frame = seat_version >= 5;

    let seat: wl_seat::WlSeat = registry.bind(seat_name, seat_version, &qh, SeatData);
    state.seat = Some(seat.clone());
    if let Some((name, version)) = globals.data_device_manager {
        let manager: wl_data_device_manager::WlDataDeviceManager =
            registry.bind(name, version.min(3), &qh, DeviceData);
        let device = manager.get_data_device(&seat, &qh, DeviceData);
        state.data_device = Some(device);
    }
    if let Some((name, version)) = globals.text_input_manager {
        let manager: zwp_text_input_manager_v3::ZwpTextInputManagerV3 =
            registry.bind(name, version.min(1), &qh, TextInputData);
        state.text_input = Some(manager.get_text_input(&seat, &qh, TextInputData));
    }

    opal_log!(
        "INPUT",
        "input bridge ready: seat_v{seat_version} data_device={} text_input={}",
        state.data_device.is_some(),
        state.text_input.is_some()
    );

    loop {
        if state.shared.quit.load(Ordering::SeqCst) {
            return Ok(());
        }
        loop {
            let next_show = state
                .shared
                .ime_rx
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .try_recv()
                .ok();
            let Some(show) = next_show else {
                break;
            };
            state.apply_ime_request(show);
        }
        if state.key_repeat.active.is_none() {
            queue
                .blocking_dispatch(&mut state)
                .map_err(|e| AppError::Io(format!("input dispatch failed: {e}")))?;
        } else {
            queue
                .dispatch_pending(&mut state)
                .map_err(|e| AppError::Io(format!("input dispatch failed: {e}")))?;
            // Drain releases before emitting a due repeat. A prepared read
            // must be dropped on timeout to cancel it before the next poll.
            if let Some(timeout) = state.key_repeat.timeout(Instant::now()) {
                queue
                    .flush()
                    .map_err(|e| AppError::Io(format!("input flush failed: {e}")))?;
                if let Some(guard) = queue.prepare_read() {
                    let fd = guard.connection_fd();
                    let mut fds = [rustix::event::PollFd::new(
                        &fd,
                        rustix::event::PollFlags::IN | rustix::event::PollFlags::ERR,
                    )];
                    let wait = rustix::event::Timespec::try_from(timeout)
                        .map_err(|e| AppError::Io(format!("input timer failed: {e}")))?;
                    let ready = match rustix::event::poll(&mut fds, Some(&wait)) {
                        Ok(ready) => ready,
                        Err(rustix::io::Errno::INTR) => 0,
                        Err(err) => return Err(AppError::Io(format!("input poll failed: {err}"))),
                    };
                    if ready > 0 {
                        guard
                            .read()
                            .map_err(|e| AppError::Io(format!("input read failed: {e}")))?;
                    }
                }
            }
            queue
                .dispatch_pending(&mut state)
                .map_err(|e| AppError::Io(format!("input dispatch failed: {e}")))?;
            if let Some(key) = state.key_repeat.due(Instant::now()) {
                state.send_key(key, opal_contract::KeyAction::Down);
            }
        }
    }
}

// ===== Registry =====

impl Dispatch<wl_registry::WlRegistry, RegistryData> for InputState {
    fn event(
        state: &mut Self,
        _proxy: &wl_registry::WlRegistry,
        event: wl_registry::Event,
        _data: &RegistryData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        if let wl_registry::Event::Global {
            name,
            interface,
            version,
        } = event
        {
            match interface.as_str() {
                "wl_seat" => state.globals.seat = Some((name, version)),
                "wl_data_device_manager" => {
                    state.globals.data_device_manager = Some((name, version));
                }
                "zwp_text_input_manager_v3" => {
                    state.globals.text_input_manager = Some((name, version));
                }
                _ => {}
            }
        }
    }
}

// ===== Seat / pointer / keyboard / touch =====

impl Dispatch<wl_seat::WlSeat, SeatData> for InputState {
    fn event(
        _state: &mut Self,
        seat: &wl_seat::WlSeat,
        event: wl_seat::Event,
        _data: &SeatData,
        _conn: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_seat::Event::Capabilities { capabilities } = event {
            let caps = match capabilities {
                WEnum::Value(caps) => caps,
                WEnum::Unknown(_) => return,
            };
            if caps.contains(wl_seat::Capability::Pointer) {
                seat.get_pointer(qh, PointerData);
            }
            if caps.contains(wl_seat::Capability::Keyboard) {
                seat.get_keyboard(qh, KeyboardData);
            }
            if caps.contains(wl_seat::Capability::Touch) {
                seat.get_touch(qh, TouchData);
            }
        }
    }
}

impl Dispatch<wl_pointer::WlPointer, PointerData> for InputState {
    fn event(
        state: &mut Self,
        _proxy: &wl_pointer::WlPointer,
        event: wl_pointer::Event,
        _data: &PointerData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        let geo = state.geometry();
        let route = state.route_pointer();
        match event {
            wl_pointer::Event::Enter {
                surface_x,
                surface_y,
                ..
            } => {
                state.pointer_focused = true;
                state.pointer_pos = (surface_x as f32, surface_y as f32);
            }
            wl_pointer::Event::Leave { .. } => {
                state.pointer_focused = false;
                let route = state.route_pointer();
                if let Some(mut tracker) = state.finger_drag.take() {
                    // The pointer left the surface mid-drag: lift the
                    // emulated finger so the gesture terminates cleanly
                    // instead of leaving the phone stuck in a drag.
                    let command = tracker.up(FINGER_POINTER_ID);
                    state.send_one(&route, command);
                }
                state.send_one(&route, Some(mouse_hover_exit()));
            }
            wl_pointer::Event::Motion {
                surface_x,
                surface_y,
                ..
            } => {
                state.pointer_pos = (surface_x as f32, surface_y as f32);
                if state.pointer_focused {
                    let finger_command = match state.finger_drag.as_mut() {
                        // Left-button drag: deliver the move stream as an
                        // emulated finger (see `finger_drag` for rationale).
                        Some(tracker) => {
                            state.drag_motions += 1;
                            if state.debug {
                                log_pointer_debug(
                                    "motion(drag:touch)",
                                    surface_x as f32,
                                    surface_y as f32,
                                    &geo,
                                );
                            }
                            tracker.motion(FINGER_POINTER_ID, surface_x as f32, surface_y as f32)
                        }
                        // Hover send diagnostics (bounded): first motion after
                        // focus, then every 50th, prove the wl_pointer -> SendMouse
                        // -> worker pipeline is alive on this transport.
                        None => {
                            state.hover_motions += 1;
                            if state.debug
                                && (state.hover_motions == 1
                                    || state.hover_motions.is_multiple_of(50))
                            {
                                log_pointer_debug(
                                    "motion(hover)",
                                    surface_x as f32,
                                    surface_y as f32,
                                    &geo,
                                );
                            }
                            mouse_move(surface_x as f32, surface_y as f32, &geo)
                        }
                    };
                    state.send_one(&route, finger_command);
                }
            }
            wl_pointer::Event::Button {
                button,
                state: button_state,
                ..
            } => {
                if !state.pointer_focused {
                    return;
                }
                let evdev = button as u16;
                match button_state {
                    WEnum::Value(wl_pointer::ButtonState::Pressed) => {
                        let pressed = state.button_snapshot(evdev, true);
                        if is_finger_emulated_button(evdev) {
                            // Primary button: emulate a finger instead of a
                            // mouse click (drags are ignored by touch-first
                            // Android UIs when delivered as SOURCE_MOUSE).
                            if state.debug {
                                log_pointer_debug(
                                    "button-down(finger)",
                                    state.pointer_pos.0,
                                    state.pointer_pos.1,
                                    &geo,
                                );
                            }
                            let mut tracker = TouchTracker::new(geo);
                            let command = tracker.down(
                                FINGER_POINTER_ID,
                                state.pointer_pos.0,
                                state.pointer_pos.1,
                            );
                            state.finger_drag = Some(tracker);
                            state.drag_motions = 0;
                            state.send_one(&route, command);
                        } else {
                            if state.debug {
                                log_pointer_debug(
                                    "button-down",
                                    state.pointer_pos.0,
                                    state.pointer_pos.1,
                                    &geo,
                                );
                            }
                            state.drag_motions = 0;
                            state.send_one(
                                &route,
                                mouse_button_down(
                                    evdev,
                                    pressed,
                                    state.pointer_pos.0,
                                    state.pointer_pos.1,
                                    &geo,
                                ),
                            );
                        }
                    }
                    WEnum::Value(wl_pointer::ButtonState::Released) => {
                        let pressed = state.button_snapshot(evdev, false);
                        if is_finger_emulated_button(evdev) {
                            if let Some(mut tracker) = state.finger_drag.take() {
                                if state.debug {
                                    opal_log!(
                                        "INPUT",
                                        "DEBUG finger drag ended: {} motion event(s) \
                                         delivered while held",
                                        state.drag_motions
                                    );
                                }
                                let command = tracker.up(FINGER_POINTER_ID);
                                state.send_one(&route, command);
                            } else {
                                // The gesture was already terminated (pointer
                                // left the surface mid-drag): never send a
                                // stray mouse ACTION_UP without its DOWN.
                                if state.debug {
                                    opal_log!(
                                        "INPUT",
                                        "DEBUG left release with no finger gesture; \
                                         ignored"
                                    );
                                }
                            }
                        } else {
                            if state.pointer_focused && state.debug {
                                log_pointer_debug(
                                    "button-up",
                                    state.pointer_pos.0,
                                    state.pointer_pos.1,
                                    &geo,
                                );
                            }
                            state.send_one(
                                &route,
                                mouse_button_up(
                                    evdev,
                                    pressed,
                                    state.pointer_pos.0,
                                    state.pointer_pos.1,
                                    &geo,
                                ),
                            );
                        }
                    }
                    _ => {}
                }
            }
            wl_pointer::Event::Axis { axis, value, .. } => {
                if !state.pointer_focused {
                    return;
                }
                let axis = match axis {
                    WEnum::Value(axis) => axis,
                    WEnum::Unknown(_) => return,
                };
                let (h, v) = match axis {
                    wl_pointer::Axis::HorizontalScroll => (value as f32, 0.0),
                    wl_pointer::Axis::VerticalScroll => (0.0, value as f32),
                    _ => (0.0, 0.0),
                };
                if state.emit_scroll_on_frame {
                    state.scroll_h += h;
                    state.scroll_v += v;
                } else {
                    state.send_one(
                        &route,
                        mouse_scroll(h, v, state.pointer_pos.0, state.pointer_pos.1, &geo),
                    );
                }
            }
            wl_pointer::Event::Frame
                if state.pointer_focused && (state.scroll_h != 0.0 || state.scroll_v != 0.0) =>
            {
                let (h, v) = (state.scroll_h, state.scroll_v);
                state.scroll_h = 0.0;
                state.scroll_v = 0.0;
                state.send_one(
                    &route,
                    mouse_scroll(h, v, state.pointer_pos.0, state.pointer_pos.1, &geo),
                );
            }
            _ => {}
        }
    }
}

impl Dispatch<wl_keyboard::WlKeyboard, KeyboardData> for InputState {
    fn event(
        state: &mut Self,
        _proxy: &wl_keyboard::WlKeyboard,
        event: wl_keyboard::Event,
        _data: &KeyboardData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        match event {
            wl_keyboard::Event::Keymap { format, fd, size } => {
                if format != WEnum::Value(wl_keyboard::KeymapFormat::XkbV1) {
                    opal_log!("INPUT", "WARN unsupported keymap format {format:?}");
                    return;
                }
                match read_keymap_string(fd.as_fd(), size) {
                    Ok(string) => {
                        if string.len() != size as usize {
                            // The reader strips trailing NULs and reads to
                            // EOF; a mismatch means the compositor's `size`
                            // disagrees with the fd content (diagnostic
                            // value only — the content is what we compile).
                            opal_log!(
                                "INPUT",
                                "INFO keymap size mismatch: event says {size}, fd holds {} bytes",
                                string.len()
                            );
                        }
                        let keymap = xkb::Keymap::new_from_string(
                            &state.xkb_context,
                            string,
                            xkb::KEYMAP_FORMAT_TEXT_V1,
                            xkb::KEYMAP_COMPILE_NO_FLAGS,
                        );
                        match keymap {
                            Some(keymap) => {
                                state.xkb_state = Some(xkb::State::new(&keymap));
                                state.key_repeat.active = None;
                            }
                            None => opal_log!("INPUT", "WARN xkb keymap compile failed"),
                        }
                    }
                    Err(err) => opal_log!("INPUT", "WARN keymap read failed: {err}"),
                }
            }
            wl_keyboard::Event::Key {
                key,
                state: key_state,
                ..
            } => {
                let action = match key_state {
                    WEnum::Value(wl_keyboard::KeyState::Pressed) => opal_contract::KeyAction::Down,
                    WEnum::Value(wl_keyboard::KeyState::Released) => opal_contract::KeyAction::Up,
                    _ => return,
                };
                if action == opal_contract::KeyAction::Up {
                    state.key_repeat.release(key as u16);
                }
                // Client shortcut: F11 (evdev 87) toggles window fullscreen
                // locally — consumed here, never forwarded to the device.
                if key == 87 {
                    if action == opal_contract::KeyAction::Down {
                        let fullscreen = !state
                            .shared
                            .fullscreen
                            .load(std::sync::atomic::Ordering::SeqCst);
                        state
                            .shared
                            .fullscreen
                            .store(fullscreen, std::sync::atomic::Ordering::SeqCst);
                        state.shared.primary_window.set_fullscreen(fullscreen);
                        opal_log!(
                            "INPUT",
                            "F11 -> window {} (compositor reconfigure follows)",
                            if fullscreen { "fullscreen" } else { "windowed" }
                        );
                    }
                    return;
                }
                if action == opal_contract::KeyAction::Down {
                    let repeats = state.xkb_state.as_ref().is_none_or(|xkb_state| {
                        xkb_state
                            .get_keymap()
                            .key_repeats(xkb::Keycode::new(key + 8))
                    });
                    state.key_repeat.press(key as u16, repeats, Instant::now());
                }
                state.send_key(key as u16, action);
            }
            wl_keyboard::Event::Modifiers {
                mods_depressed,
                mods_latched,
                mods_locked,
                group,
                ..
            } => {
                state.sync_modifiers(mods_depressed, mods_latched, mods_locked, group);
            }
            wl_keyboard::Event::Leave { .. } => {
                // Keyboard focus lost: no key may stay logically stuck.
                state.router.reset();
                state.key_repeat.active = None;
            }
            wl_keyboard::Event::RepeatInfo { rate, delay } => {
                state.key_repeat.configure(rate, delay);
            }
            _ => {}
        }
    }
}

/// Sanity bound for a compositor-supplied keymap: real keymaps are tens of
/// kilobytes; anything beyond this is a hostile or broken compositor.
pub const KEYMAP_MAX_BYTES: usize = 4 * 1024 * 1024;

/// Reads the XKB keymap payload sent over a Wayland fd (bounded at
/// [`KEYMAP_MAX_BYTES`]).
///
/// Two protocol realities this must handle (both verified against KWin):
///
/// 1. **The delivered fd shares the compositor's file offset.** SCM_RIGHTS
///    duplicates the *open file description*, and the compositor has just
///    written the keymap into the memfd when the event goes out — the
///    offset therefore sits at EOF. Rewind before reading, or the read
///    yields 0 bytes and the (empty) keymap fails to compile
///    (`XKB-822 Failed to parse input xkb string`).
/// 2. **Some compositors NUL-terminate the memfd content** (the byte may be
///    included in `size`). The `xkbcommon` crate's `Keymap::new_from_string`
///    panics on *any* interior NUL (`CString::new(..).unwrap()`), while
///    libxkbcommon's own `xkb_keymap_new_from_buffer` tolerates trailing
///    NULs — strip trailing NULs and reject embedded ones to stay
///    panic-free.
fn read_keymap_string(fd: impl std::os::fd::AsFd, size: u32) -> Result<String, String> {
    use std::io::Read;
    let owned: std::os::fd::OwnedFd = fd
        .as_fd()
        .try_clone_to_owned()
        .map_err(|e| format!("keymap fd clone failed: {e}"))?;
    let mut file = std::fs::File::from(owned);
    file.seek(std::io::SeekFrom::Start(0))
        .map_err(|e| format!("keymap seek failed: {e}"))?;
    let mut buf = Vec::new();
    (&mut file)
        .take(KEYMAP_MAX_BYTES as u64)
        .read_to_end(&mut buf)
        .map_err(|e| format!("keymap read failed: {e}"))?;
    if buf.is_empty() {
        return Err(format!("keymap fd delivered no bytes (size {size})"));
    }
    while buf.last() == Some(&0) {
        buf.pop();
    }
    if let Some(position) = buf.iter().position(|&b| b == 0) {
        return Err(format!(
            "keymap contains an embedded NUL at byte {position} (expected at most a terminator)"
        ));
    }
    String::from_utf8(buf).map_err(|_| "keymap is not valid UTF-8".to_string())
}

impl Dispatch<wl_touch::WlTouch, TouchData> for InputState {
    fn event(
        state: &mut Self,
        _proxy: &wl_touch::WlTouch,
        event: wl_touch::Event,
        _data: &TouchData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        let geo = state.geometry();
        state.touch.set_geometry(geo);
        match event {
            wl_touch::Event::Down { id, x, y, .. } => {
                let route = state.route_touch();
                let command = state.touch.down(id as u32, x as f32, y as f32);
                state.send_one(&route, command);
            }
            wl_touch::Event::Motion { id, x, y, .. } => {
                let route = state.route_touch();
                let command = state.touch.motion(id as u32, x as f32, y as f32);
                state.send_one(&route, command);
            }
            wl_touch::Event::Up { id, .. } => {
                let route = state.route_touch();
                let command = state.touch.up(id as u32);
                state.send_one(&route, command);
            }
            wl_touch::Event::Cancel => {
                let route = state.route_touch();
                let command = state.touch.cancel();
                state.send_one(&route, command);
            }
            _ => {}
        }
    }
}

// ===== Text input (IME) =====

/// Applies one `text-input-v3.preedit_string` event to the keyboard router
/// (pure, table-testable). The composition is active exactly while the
/// preedit text is non-empty — empty preedit (`None` or `""`) releases the
/// keyboard. This is the F1 fix: fcitx5 commit transactions end with
/// `preedit_string("")` and must never re-latch the hardware-key swallow.
fn apply_preedit(router: &mut KeyboardRouter, text: Option<&str>) {
    let active = text.is_some_and(|text| !text.is_empty());
    router.set_preedit_active(active);
}

impl Dispatch<zwp_text_input_manager_v3::ZwpTextInputManagerV3, TextInputData> for InputState {
    fn event(
        _state: &mut Self,
        _proxy: &zwp_text_input_manager_v3::ZwpTextInputManagerV3,
        _event: zwp_text_input_manager_v3::Event,
        _data: &TextInputData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        // The manager interface has no events.
    }
}

impl Dispatch<zwp_text_input_v3::ZwpTextInputV3, TextInputData> for InputState {
    fn event(
        state: &mut Self,
        _proxy: &zwp_text_input_v3::ZwpTextInputV3,
        event: zwp_text_input_v3::Event,
        _data: &TextInputData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        match event {
            zwp_text_input_v3::Event::PreeditString { text, .. } => {
                // Per-event composition tracking (macOS
                // `ImeKeyRoutingPolicy` semantics: "is composing *now*",
                // never a cross-event latch). An **empty** preedit (fcitx5's
                // commit transaction ends with `preedit_string("")`) means
                // the composition has ended — the keyboard must be released
                // immediately, or hardware keys (Backspace/arrows/Enter)
                // would stay swallowed until the next commit.
                apply_preedit(&mut state.router, text.as_deref());
            }
            zwp_text_input_v3::Event::CommitString { text } => {
                let committed = text.unwrap_or_default();
                let route = state.route_keyboard();
                if let Some(command) = state.router.on_ime_commit(&committed) {
                    state.send_one(&route, Some(command));
                } else {
                    state.router.set_preedit_active(false);
                }
            }
            zwp_text_input_v3::Event::Done { .. } => {
                // Pending state applied; commit_string already routed.
            }
            _ => {}
        }
    }
}

// ===== Data device (drag-in) =====

impl Dispatch<wl_data_device_manager::WlDataDeviceManager, DeviceData> for InputState {
    fn event(
        _state: &mut Self,
        _proxy: &wl_data_device_manager::WlDataDeviceManager,
        _event: wl_data_device_manager::Event,
        _data: &DeviceData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        // Event-less interface.
    }
}

impl Dispatch<wl_data_device::WlDataDevice, DeviceData> for InputState {
    fn event(
        state: &mut Self,
        _proxy: &wl_data_device::WlDataDevice,
        event: wl_data_device::Event,
        _data: &DeviceData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        match event {
            wl_data_device::Event::DataOffer { id } => {
                // The offer proxy and its mime list arrive before enter.
                state.drag_offer = Some(id);
            }
            wl_data_device::Event::Enter {
                serial,
                id: Some(offer),
                ..
            } => {
                // Wayland expects the drag destination to accept one of the
                // offered MIME types while the pointer is inside the surface:
                // an offer that never accepts any type gets cancelled and
                // file managers may then not even send the URI list on drop.
                accept_drag_offer(&offer, serial);
                state.drag_offer = Some(offer);
            }
            wl_data_device::Event::Leave => {
                if let Some(offer) = state.drag_offer.take() {
                    offer.destroy();
                }
            }
            wl_data_device::Event::Drop => {
                if let Some(offer) = state.drag_offer.take() {
                    handle_drop(offer, &state.shared);
                }
            }
            wl_data_device::Event::Selection { .. } => {
                // Clipboard selection is owned by the data-control bridge.
            }
            _ => {}
        }
    }

    wayland_client::event_created_child!(InputState, wl_data_device::WlDataDevice, [
        wl_data_device::EVT_DATA_OFFER_OPCODE => (wl_data_offer::WlDataOffer, OfferData {
            mimes: Mutex::new(Vec::new()),
        }),
    ]);
}

impl Dispatch<wl_data_offer::WlDataOffer, OfferData> for InputState {
    fn event(
        _state: &mut Self,
        _proxy: &wl_data_offer::WlDataOffer,
        event: wl_data_offer::Event,
        data: &OfferData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        if let wl_data_offer::Event::Offer { mime_type } = event {
            data.mimes
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .push(mime_type);
        }
    }
}

/// Accepts the most useful offered MIME type at drag-enter time and, for
/// version 3+ offers, negotiates a copy DnD action.
///
/// Without an explicit `wl_data_offer.accept` during drag-over, compositors
/// treat the offer as declined: the drag is cancelled and a v3 source will
/// never deliver the data. `set_actions` (v3+) must be sent before drop for
/// the source to pick a final action — only `copy` makes sense here (the
/// daemon writes the file into its download directory).
fn accept_drag_offer(offer: &wl_data_offer::WlDataOffer, serial: u32) {
    let mimes = offer
        .data::<OfferData>()
        .map(|data| {
            data.mimes
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .clone()
        })
        .unwrap_or_default();
    let Some(chosen) = pick_mime(&mimes) else {
        opal_log!(
            "INPUT",
            "INFO drag ignored: no usable MIME type in {mimes:?}"
        );
        // Explicitly decline: accepting `None` cancels the drag cleanly.
        offer.accept(serial, None);
        return;
    };
    opal_log!(
        "INPUT",
        "drag-enter: accepting mime '{chosen}' ({} offered types)",
        mimes.len()
    );
    offer.accept(serial, Some(chosen));
    if offer.version() >= 3 {
        offer.set_actions(
            wl_data_device_manager::DndAction::Copy,
            wl_data_device_manager::DndAction::Copy,
        );
    }
}

/// Finalizes a drag-in: picks the most useful MIME type, receives it through
/// a socketpair, resolves local file paths (uri-list) and queues uploads.
struct DestroyOfferOnDrop<'a>(&'a wl_data_offer::WlDataOffer);

impl Drop for DestroyOfferOnDrop<'_> {
    fn drop(&mut self) {
        self.0.destroy();
    }
}

fn handle_drop(offer: wl_data_offer::WlDataOffer, shared: &Arc<InputShared>) {
    // Every return path (including socket/read failure and unsupported MIME)
    // must destroy the offer; after finish, destroy is the only legal request.
    let _destroy = DestroyOfferOnDrop(&offer);
    let mimes = offer
        .data::<OfferData>()
        .map(|data| {
            data.mimes
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .clone()
        })
        .unwrap_or_default();
    let Some(chosen) = pick_mime(&mimes) else {
        opal_log!(
            "INPUT",
            "INFO drop ignored: no usable MIME type in {mimes:?}"
        );
        return;
    };
    opal_log!(
        "INPUT",
        "drop received with mime '{chosen}' ({} offered types)",
        mimes.len()
    );

    // A socketpair works as the receive target (no libc pipe needed).
    let (mut read_end, write_end) = match std::os::unix::net::UnixStream::pair() {
        Ok(pair) => pair,
        Err(err) => {
            opal_log!("INPUT", "WARN socketpair failed: {err}");
            return;
        }
    };
    let _ = read_end.set_read_timeout(Some(std::time::Duration::from_secs(3)));
    offer.receive(chosen.clone(), write_end.as_fd());
    drop(write_end); // half-close: EOF when the source finishes

    let body = match read_bounded(&mut read_end, MAX_URI_LIST_BYTES) {
        Ok(body) => body,
        Err(err) => {
            opal_log!("INPUT", "WARN drop read failed: {err}");
            return;
        }
    };
    // Version 3+ DnD contract: after the transfer completed (EOF reached),
    // the destination must `finish` so the source learns the drop succeeded
    // instead of treating it as cancelled.
    if offer.version() >= 3 {
        offer.finish();
    }
    if chosen == "text/uri-list" {
        let body = String::from_utf8_lossy(&body).into_owned();
        let paths = parse_uri_list(&body);
        if paths.is_empty() {
            opal_log!("INPUT", "INFO drop carried no resolvable file:// URI");
            return;
        }
        for path in paths {
            opal_log!("INPUT", "drag-in file: {}", path.display());
            let _ = shared.upload_tx.send(UploadMsg::Upload(UploadRequest {
                path,
                remote_name: String::new(),
            }));
        }
    } else {
        // Raw content offer: persist to a bounded temp file and upload it.
        match persist_temp(&body) {
            Ok(path) => {
                let _ = shared.upload_tx.send(UploadMsg::Upload(UploadRequest {
                    path,
                    remote_name: "dropped-content.bin".to_string(),
                }));
            }
            Err(err) => opal_log!("INPUT", "WARN drop temp persist failed: {err}"),
        }
    }
}

/// MIME priority for drops: file URIs first, then plain text, then anything.
fn pick_mime(mimes: &[String]) -> Option<String> {
    for wanted in ["text/uri-list", "text/plain;charset=utf-8", "text/plain"] {
        if mimes.iter().any(|m| m == wanted) {
            return Some(wanted.to_string());
        }
    }
    mimes.first().cloned()
}

/// Bounded read of a drop payload (memory discipline).
fn read_bounded(
    stream: &mut std::os::unix::net::UnixStream,
    cap: usize,
) -> Result<Vec<u8>, String> {
    use std::io::Read;
    let mut out = Vec::new();
    let mut chunk = [0u8; 8 * 1024];
    loop {
        match stream.read(&mut chunk) {
            Ok(0) => return Ok(out),
            Ok(n) => {
                if out.len() + n > cap {
                    return Err(format!("drop content exceeds {cap} byte cap"));
                }
                out.extend_from_slice(&chunk[..n]);
            }
            Err(err) => return Err(err.to_string()),
        }
    }
}

/// Persists a raw content drop to a unique temp file.
fn persist_temp(body: &[u8]) -> Result<std::path::PathBuf, String> {
    let dir = std::env::temp_dir();
    for index in 0..1000u32 {
        let path = dir.join(format!(
            "opaldesk-drop-{}-{}-{}.bin",
            std::process::id(),
            monotonic_nanos(),
            index
        ));
        if !path.exists() {
            std::fs::write(&path, body).map_err(|e| e.to_string())?;
            return Ok(path);
        }
    }
    Err("no free temp file name".to_string())
}

fn monotonic_nanos() -> u128 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The finger-emulation gesture reproduces the exact delivery the
    /// real-device probe validated: left press -> INPUT_TOUCH Down, drag
    /// motions -> INPUT_TOUCH Move with aspect-fit mapped coordinates, left
    /// release -> INPUT_TOUCH Up carrying the lifted pointer.
    #[test]
    fn finger_emulation_down_move_up_matches_probe_semantics() {
        // The on-device geometry: 1280x720-logical window, 1920x1080 stream
        // (fractional scale 1.5), where the mouse-drag delivery was ignored.
        let mut tracker = TouchTracker::new(CanvasGeometry::new(1280, 720, 1920, 1080));

        let down = tracker.down(FINGER_POINTER_ID, 400.0, 300.0).expect("down");
        let opal_contract::TouchEvent {
            action,
            action_index,
            pointers,
        } = match down {
            opal_contract::ControlCommand::SendTouch(event) => event,
            other => panic!("expected SendTouch, got {other:?}"),
        };
        assert_eq!(action, opal_contract::TouchAction::Down);
        assert_eq!(action_index, 0);
        assert_eq!(pointers.len(), 1);
        assert_eq!(pointers[0].pointer_id, FINGER_POINTER_ID);
        // 400/1280 * (1920-1) and 300/720 * (1080-1): the mapper scales onto
        // `stream - 1` (macOS port convention), not `stream`.
        assert!(
            (pointers[0].x - 599.6875).abs() < 1e-3,
            "x {}",
            pointers[0].x
        );
        assert!(
            (pointers[0].y - 449.5833).abs() < 1e-3,
            "y {}",
            pointers[0].y
        );
        assert!((pointers[0].pressure - 1.0).abs() < 1e-6);

        let motion = tracker
            .motion(FINGER_POINTER_ID, 640.0, 360.0)
            .expect("motion");
        let event = match motion {
            opal_contract::ControlCommand::SendTouch(event) => event,
            other => panic!("expected SendTouch, got {other:?}"),
        };
        assert_eq!(event.action, opal_contract::TouchAction::Move);
        assert!((event.pointers[0].x - 959.5).abs() < 1e-3);
        assert!((event.pointers[0].y - 539.5).abs() < 1e-3);

        let up = tracker.up(FINGER_POINTER_ID).expect("up");
        let event = match up {
            opal_contract::ControlCommand::SendTouch(event) => event,
            other => panic!("expected SendTouch, got {other:?}"),
        };
        assert_eq!(event.action, opal_contract::TouchAction::Up);
        // Android convention: the lifted pointer rides the UP event.
        assert_eq!(event.pointers.len(), 1);
        assert_eq!(event.pointers[0].pointer_id, FINGER_POINTER_ID);
        assert!(tracker.up(FINGER_POINTER_ID).is_none(), "no double lift");
    }

    /// Only the primary button is finger-emulated; every other button must
    /// keep the raw mouse delivery (there is no touch equivalent for
    /// right/middle/side buttons, and hover + scroll stay mouse too).
    #[test]
    fn only_primary_button_emulates_finger() {
        // Evdev BTN_RIGHT (0x111) / BTN_MIDDLE (0x112) / BTN_SIDE (0x113).
        assert!(is_finger_emulated_button(0x110));
        assert!(!is_finger_emulated_button(0x111));
        assert!(!is_finger_emulated_button(0x112));
        assert!(!is_finger_emulated_button(0x113));
        // The emulated button is the same evdev code the mouse mapper
        // translates to Android BUTTON_PRIMARY, so the pressed-button mask
        // bookkeeping stays coherent between the two channels.
        assert_eq!(
            map_button(EVDEV_BTN_LEFT),
            Some(opal_input::mouse::button::PRIMARY)
        );
    }

    /// The emulated finger uses a distinct Android pointer id so a
    /// concurrent real touch on the phone side cannot share the id.
    #[test]
    fn finger_pointer_id_is_outside_typical_touch_ids() {
        // Ids are frozen constants; the assertions document the Android
        // MotionEvent pointer-id envelope the daemon relies on.
        const { assert!(FINGER_POINTER_ID > 5) };
        const { assert!(FINGER_POINTER_ID <= 15) };
    }

    /// Writes `content` to a temp file and returns an opened `File` whose
    /// cursor sits at EOF — reproducing the SCM_RIGHTS situation where the
    /// compositor's write offset is shared with the delivered fd.
    fn keymap_file_at_eof(content: &[u8]) -> (std::fs::File, tempfile::TempDir, usize) {
        use std::io::Write;
        let dir = tempfile::tempdir().expect("tempdir");
        let path = dir.path().join("keymap");
        let mut file = std::fs::File::create(&path).expect("create");
        file.write_all(content).expect("write");
        file.flush().expect("flush");
        let size = content.len();
        drop(file);
        let mut opened = std::fs::File::open(&path).expect("open");
        // Seek to EOF: the state the compositor leaves the fd in after
        // writing the keymap (offset shared through the fd passing).
        opened.seek(std::io::SeekFrom::End(0)).expect("seek to end");
        (opened, dir, size)
    }

    const SAMPLE_KEYMAP: &str = "xkb_keymap {\n\
        xkb_keycodes \"evdev\" { minimum = 8; maximum = 255; };\n\
        xkb_types \"complete\" { };\n\
        xkb_symbols \"us\" { };\n\
        xkb_compatibility \"complete\" { };\n\
        };\n";

    #[test]
    fn keymap_read_rewinds_shared_offset() {
        // Regression for the real-device bug: without the seek(0) the read
        // started at the compositor's EOF offset and returned 0 bytes.
        let content = SAMPLE_KEYMAP.as_bytes();
        let (file, _guard, size) = keymap_file_at_eof(content);
        let string = read_keymap_string(file.as_fd(), size as u32).expect("read");
        assert_eq!(string, SAMPLE_KEYMAP);
    }

    #[test]
    fn keymap_read_strips_trailing_nul() {
        // Some compositors NUL-terminate the memfd content; the xkbcommon
        // crate's new_from_string panics on interior NULs, so trailing NULs
        // must be stripped before compiling.
        let mut content = SAMPLE_KEYMAP.as_bytes().to_vec();
        content.push(0);
        let (file, _guard, size) = keymap_file_at_eof(&content);
        let string = read_keymap_string(file.as_fd(), size as u32).expect("read");
        assert_eq!(string, SAMPLE_KEYMAP);
        assert!(!string.contains('\u{0}'));
    }

    #[test]
    fn keymap_read_rejects_interior_nul() {
        let mut content = SAMPLE_KEYMAP.as_bytes().to_vec();
        let middle = content.len() / 2;
        content[middle] = 0;
        let (file, _guard, size) = keymap_file_at_eof(&content);
        let err = read_keymap_string(file.as_fd(), size as u32).expect_err("must reject");
        assert!(err.contains("embedded NUL"), "unexpected error: {err}");
    }

    #[test]
    fn keymap_read_reports_empty_fd() {
        let (file, _guard, size) = keymap_file_at_eof(b"");
        let err = read_keymap_string(file.as_fd(), size as u32).expect_err("must error");
        assert!(err.contains("no bytes"), "unexpected error: {err}");
    }

    #[test]
    fn keymap_read_ignores_stale_size_field() {
        // The reader trusts the fd content over the event's `size` (the
        // mismatch is logged by the caller): an under-reported size must not
        // truncate the keymap.
        let content = SAMPLE_KEYMAP.as_bytes();
        let (file, _guard, _size) = keymap_file_at_eof(content);
        let string = read_keymap_string(file.as_fd(), 5).expect("read");
        assert_eq!(string, SAMPLE_KEYMAP);
    }

    /// End-to-end regression: a compositor-style keymap (RMLVO-compiled text,
    /// read back from an EOF-offset fd) must compile through the exact
    /// `read_keymap_string` + `Keymap::new_from_string` path the input
    /// bridge uses. Skipped when libxkbcommon or the keymap data is absent.
    #[test]
    fn keymap_read_then_compile_matches_compositor_flow() {
        let context = xkb::Context::new(xkb::CONTEXT_NO_FLAGS);
        let Some(keymap) = xkb::Keymap::new_from_names(
            &context,
            "evdev",
            "",
            "us",
            "",
            None,
            xkb::KEYMAP_COMPILE_NO_FLAGS,
        ) else {
            eprintln!("SKIP: libxkbcommon keymap data unavailable");
            return;
        };
        let text = keymap.get_as_string(xkb::KEYMAP_FORMAT_TEXT_V1);
        assert!(!text.is_empty());
        assert!(
            !text.contains('\u{0}'),
            "serialized keymap must be NUL-free"
        );

        let (file, _guard, size) = keymap_file_at_eof(text.as_bytes());
        let read_back = read_keymap_string(file.as_fd(), size as u32).expect("read");
        assert_eq!(read_back, text);

        let compiled = xkb::Keymap::new_from_string(
            &context,
            read_back,
            xkb::KEYMAP_FORMAT_TEXT_V1,
            xkb::KEYMAP_COMPILE_NO_FLAGS,
        );
        assert!(compiled.is_some(), "round-tripped keymap must compile");
    }
}

#[cfg(test)]
mod ime_fix_tests {
    use super::*;
    use opal_contract::KeyAction;
    use opal_input::keycode::evdev;

    /// F1 regression: fcitx5's commit transaction is
    /// `commit_string + preedit_string("") + done`. The empty preedit must
    /// release the keyboard (no sticky latch), so a Backspace right after a
    /// Chinese commit is forwarded as a hardware key.
    #[test]
    fn empty_preedit_releases_keyboard() {
        let mut router = KeyboardRouter::new();

        // Composition starts: non-empty preedit latches the gate.
        apply_preedit(&mut router, Some("nihao"));
        assert!(router.is_preedit_active());
        let cmds = router.on_key(evdev::KEY_BACKSPACE, KeyAction::Down, None);
        assert!(cmds.is_empty(), "hardware key swallowed during preedit");

        // fcitx5 commit transaction tail: empty preedit must unlatch.
        apply_preedit(&mut router, Some(""));
        assert!(
            !router.is_preedit_active(),
            "empty preedit must NOT re-latch the gate"
        );
        let cmds = router.on_key(evdev::KEY_BACKSPACE, KeyAction::Down, None);
        assert_eq!(cmds.len(), 1, "Backspace forwarded after empty preedit");
        assert!(matches!(cmds[0], opal_contract::ControlCommand::SendKey(_)));
    }

    /// F1: a `None` preedit (protocol null string) also releases the gate —
    /// only a genuinely non-empty composition owns the keyboard.
    #[test]
    fn null_preedit_releases_keyboard() {
        let mut router = KeyboardRouter::new();
        apply_preedit(&mut router, Some("拼音"));
        assert!(router.is_preedit_active());
        apply_preedit(&mut router, None);
        assert!(!router.is_preedit_active());
    }

    /// F1 cancel path: clearing the composition by backspacing the pinyin
    /// (no commit) must end in a released gate — the exact sequence the
    /// user report locked up before the fix.
    #[test]
    fn cancel_composition_does_not_stick() {
        let mut router = KeyboardRouter::new();
        apply_preedit(&mut router, Some("nihao"));
        apply_preedit(&mut router, Some("niha"));
        apply_preedit(&mut router, Some("nih"));
        apply_preedit(&mut router, Some(""));
        assert!(!router.is_preedit_active(), "cancel must not latch");
        let cmds = router.on_key(evdev::KEY_DELETE, KeyAction::Down, None);
        assert_eq!(cmds.len(), 1, "ForwardDelete forwarded after cancel");
    }

    /// F2: with no xkb state (keymap compile failed), hardware keys still
    /// reach the router with `unicode = None` — control keys map through
    /// `evdev_to_android` and letter keys degrade to the phone-side
    /// KeyCharacterMap instead of the whole keyboard going silent.
    #[test]
    fn key_without_xkb_state_still_forwards() {
        let mut router = KeyboardRouter::new();

        // Simulate the degraded unicode derivation (what the Key handler
        // computes when `xkb_state` is None).
        let unicode: Option<char> = None;

        // Control key: full mapping survives.
        let cmds = router.on_key(evdev::KEY_BACKSPACE, KeyAction::Down, unicode);
        assert_eq!(cmds.len(), 1, "Backspace must be forwarded without xkb");
        let opal_contract::ControlCommand::SendKey(event) = &cmds[0] else {
            panic!("expected SendKey, got {:?}", cmds[0]);
        };
        assert_eq!(event.android_key_code, 67, "KEY_BACKSPACE -> KEYCODE_DEL");

        // Letter key: also forwarded (phone-side KeyCharacterMap decodes it).
        let cmds = router.on_key(evdev::KEY_A, KeyAction::Down, unicode);
        assert_eq!(cmds.len(), 1, "letter key forwarded without xkb");
        let opal_contract::ControlCommand::SendKey(event) = &cmds[0] else {
            panic!("expected SendKey, got {:?}", cmds[0]);
        };
        assert_eq!(event.android_key_code, 29, "KEY_A -> KEYCODE_A");
    }
}
