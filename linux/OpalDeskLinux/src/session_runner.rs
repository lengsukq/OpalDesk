//! Headless session bootstrap and the shared `SessionEvent` pump loop.
//!
//! Used by all three subcommands (and by the E2E tests): [`start_session`]
//! builds the `SessionManager` + `OpalcastConnector` + `SessionDeps` wiring
//! and returns the merged global event stream; [`spawn_event_loop`] drives
//! that stream — forwarding UI events to the shell/input/clipboard/file
//! bridges, re-deciding the `RESIZE_CONFIG` through the
//! [`DisplayCoordinator`] on every (re)connect, persisting rotated auth
//! tokens, and flipping the shared quit flag when the session terminates.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;

use opal_contract::{ControlCommand, SessionEvent};
use opal_wayland_shell::WindowHandle;
use opalcast_session::{
    OpalcastConnector, SessionDeps, SessionEnvelope, SessionHandle, SessionManager, SessionParams,
    SessionRole, SessionTuning,
};
use opalcast_transport::{OpalcastTransport, TransportConfig};
use tokio::sync::mpsc::UnboundedReceiver;

use crate::display_coordinator::{DisplayCoordinator, StreamRequest};
use crate::error::AppError;
use crate::opal_log;
use crate::transfer_bridge;

/// Everything needed to start the desktop session.
#[derive(Debug, Clone)]
pub struct SessionStartOptions {
    /// Device host (IP or DNS name).
    pub host: String,
    /// OpalCast TLS port.
    pub port: u16,
    /// Auth-token persistence key. The host a token is stored under and the
    /// host it is looked up under must match, which is why this is explicit:
    /// `--usb` sessions connect to `127.0.0.1` (the adb forward) while their
    /// token belongs to a device identity (explicit host or adb serial).
    pub token_key: String,
    /// Session role (always [`SessionRole::Desktop`]).
    pub role: SessionRole,
    /// Stable persisted client id.
    pub client_id: String,
    /// Auth token from a previous pairing (empty on first connect).
    pub auth_token: String,
    /// Pairing PIN (empty once trusted).
    pub pin_code: String,
    /// Whether the UDP media path may be used (`--no-udp` disables it).
    pub enable_udp: bool,
    /// TOFU trust directory (unused when `plain` is set).
    pub trust_dir: PathBuf,
    /// Plain OPD1 over raw TCP (USB/ADB forward path, no TLS/TOFU).
    pub plain: bool,
}

impl SessionStartOptions {
    /// Builds the [`SessionParams`] (daemon-default stream request values,
    /// identity from the persisted config).
    pub fn build_params(&self) -> SessionParams {
        SessionParams {
            role: self.role.clone(),
            client_id: self.client_id.clone(),
            auth_token: self.auth_token.clone(),
            pin_code: self.pin_code.clone(),
            transport_hint: if self.plain {
                "usb".to_string()
            } else {
                String::new()
            },
            ..SessionParams::default()
        }
    }
}

/// Window/stream geometry shared between the shell, the input bridge and the
/// session event loop (canvas mapping inputs).
///
/// **Coordinate space contract:** `window_size` holds the window's
/// **logical (surface-local)** size — the space `wl_pointer`/`wl_touch`
/// coordinates live in — NOT the buffer (physical) size reported by the
/// shell's `Resized`/`ScaleChanged` events. Feeding physical pixels here
/// shrinks every mapped click by the fractional scale (observed on-device
/// at scale 1.5: clicks landed 2/3 of the way toward the top-left edge,
/// where the daemon's side-navigation suppression silently swallows them).
/// The shell pump converts with [`logical_size_from_buffer`].
#[derive(Debug, Default)]
pub struct UiShared {
    /// Primary window size in **logical (surface-local)** pixels. Seeded
    /// with the HELLO-requested stream size until the first shell event.
    pub window_size: Mutex<(u32, u32)>,
    /// Remote stream size from the latest `VIDEO_CONFIG`.
    pub stream_size: Mutex<(u32, u32)>,
}

/// Derives the window's logical (surface-local) size from the shell
/// events' buffer (physical) dimensions and the compositor's preferred
/// fractional scale (`logical = physical / scale`).
///
/// The scale is floored at a small positive epsilon so a degenerate 0.0
/// scale cannot produce an infinite/zero size; the result is rounded to
/// whole pixels and floored at 1 so the canvas geometry stays valid.
pub fn logical_size_from_buffer(width: u32, height: u32, fractional_scale: f64) -> (u32, u32) {
    let scale = if fractional_scale.is_finite() && fractional_scale > f64::EPSILON {
        fractional_scale
    } else {
        1.0
    };
    let logical_w = (f64::from(width) / scale).round().max(1.0) as u32;
    let logical_h = (f64::from(height) / scale).round().max(1.0) as u32;
    (logical_w, logical_h)
}

impl UiShared {
    /// Snapshot for `opal_input::CanvasGeometry::new` (the fit rect and the
    /// input mapping use the stream aspect).
    pub fn canvas_geometry(&self) -> opal_input::CanvasGeometry {
        let window = self
            .window_size
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let stream = self
            .stream_size
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        opal_input::CanvasGeometry::new(window.0, window.1, stream.0, stream.1)
    }

    fn set_window_size(&self, width: u32, height: u32) {
        *self
            .window_size
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner) = (width, height);
    }

    fn set_stream_size(&self, width: u32, height: u32) {
        *self
            .stream_size
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner) = (width, height);
    }
}

/// The started session plus its merged event stream and shared UI state.
pub struct StartedSession {
    /// Session manager (own it: keeps the global event stream alive).
    pub manager: Arc<SessionManager<OpalcastTransport>>,
    /// Handle of the spawned desktop session.
    pub handle: SessionHandle,
    /// Merged global event stream (single consumer).
    pub events: UnboundedReceiver<SessionEnvelope>,
    /// Window/stream geometry shared with the front-end threads.
    pub ui: Arc<UiShared>,
    /// Effective HELLO parameters (fps/dpi/bitrate for RESIZE resends).
    pub params: SessionParams,
}

/// Starts the desktop session against the real TLS transport.
pub fn start_session(
    opts: SessionStartOptions,
    tuning: SessionTuning,
    deps: SessionDeps,
) -> Result<StartedSession, AppError> {
    let params = opts.build_params();

    let mut config = TransportConfig::new(&opts.host, opts.port, opts.trust_dir);
    config.enable_udp = opts.enable_udp;
    config.tls = !opts.plain;
    let connector = Arc::new(OpalcastConnector { config });

    let manager = Arc::new(SessionManager::<OpalcastTransport>::with_tuning(tuning));
    let handle = manager.create_desktop(params.clone(), connector, deps)?;
    let events = manager
        .take_global_events()
        .expect("fresh manager event stream");

    let ui = Arc::new(UiShared::default());
    ui.set_window_size(params.width, params.height);
    ui.set_stream_size(params.width, params.height);

    Ok(StartedSession {
        manager,
        handle,
        events,
        ui,
        params,
    })
}

/// Callback persisting a rotated auth token (`fn(host, token)`).
pub type AuthTokenSink = Arc<dyn Fn(&str, &str) + Send + Sync>;

/// Bridges the session event loop talks to. Every hook is optional so the
/// headless subcommands and tests can run without the Wayland front-end.
#[derive(Default)]
pub struct EventHooks {
    /// Window/stream geometry store (filled by the shell; default sizes are
    /// seeded from the session params by [`start_session`]).
    pub ui: Option<Arc<UiShared>>,
    /// The desktop streaming window (`set_title` updates and the REAL
    /// committed logical size for the Connected RESIZE).
    pub windows: Option<WindowHandle>,
    /// Persists a rotated auth token: `fn(host, token)`.
    pub on_auth_token: Option<AuthTokenSink>,
    /// Device pushed clipboard content (remote-push bridge channel).
    pub clipboard_tx: Option<std::sync::mpsc::Sender<opal_contract::ClipboardPayload>>,
    /// Upload acknowledgements for the file sender pump (shared
    /// `UploadMsg` channel also carries drag-in upload requests).
    pub ack_tx: Option<std::sync::mpsc::Sender<crate::transfer_bridge::UploadMsg>>,
    /// IME visibility requests for the input bridge (`show`).
    pub ime_tx: Option<std::sync::mpsc::Sender<bool>>,
    /// Latency report sink (latency-report subcommand).
    pub latency_tx: Option<std::sync::mpsc::Sender<opal_contract::LatencyReport>>,
    /// Application list sink (list-apps subcommand).
    pub app_list_tx: Option<std::sync::mpsc::Sender<Vec<opal_contract::AppEntry>>>,
    /// Log every latency report to stderr (`--latency-log`).
    pub latency_log: bool,
    /// The geometry-negotiation coordinator for the desktop session (G4:
    /// the ONLY component that decides and emits `RESIZE_CONFIG`). When
    /// `None` (headless subcommands, tests), a no-op-sink headless
    /// coordinator is substituted so the invariant holds uniformly.
    pub coordinator: Option<Arc<crate::display_coordinator::DisplayCoordinator>>,
    /// Commands sent through the session handle right after the RESIZE
    /// resend on every (re)connect (e.g. `ListApps` for the list-apps flow).
    pub send_on_connected: Vec<ControlCommand>,
    /// Host key for token persistence.
    pub host: String,
    /// Set when every session terminated.
    pub quit: Arc<AtomicBool>,
    /// Terminal exit reason (client-side clean closes carry a descriptive
    /// string as well).
    pub exit_reason: Arc<Mutex<String>>,
}

/// Spawns the merged session event pump on a dedicated thread.
///
/// Consumes [`StartedSession::events`]. The pump terminates when the manager
/// and all handles are dropped (the global event channel closes) or — for
/// sessions that end on their own — after setting [`EventHooks::quit`].
pub fn spawn_event_loop(started: StartedSession, hooks: EventHooks) -> JoinHandle<()> {
    let StartedSession {
        manager,
        handle: _,
        mut events,
        ui,
        params,
    } = started;
    let mut hooks = hooks;
    hooks.ui = Some(ui);
    let host = hooks.host.clone();
    let mut file_receiver = opal_deskextras::file_transfer::FileReceiver::new();
    std::thread::Builder::new()
        .name("opalcast-events".to_string())
        .spawn(move || {
            run_event_loop(
                &manager,
                &mut events,
                params,
                hooks,
                &host,
                &mut file_receiver,
            )
        })
        .expect("spawn session events thread")
}

#[allow(clippy::too_many_lines)]
fn run_event_loop(
    manager: &Arc<SessionManager<OpalcastTransport>>,
    events: &mut UnboundedReceiver<SessionEnvelope>,
    params: SessionParams,
    hooks: EventHooks,
    host: &str,
    file_receiver: &mut opal_deskextras::file_transfer::FileReceiver,
) {
    use opal_deskextras::file_transfer::ReceiveOutcome;

    // G4: every RESIZE_CONFIG decision goes through a coordinator. When the
    // caller did not supply one (headless subcommands / tests), one is
    // lazily built at the first need with a REAL resize sink on the session
    // handle, preserving the Connected RESIZE behaviour of headless flows.
    let fallback: Mutex<Option<Arc<DisplayCoordinator>>> = Mutex::new(None);
    let resolve_coordinator = |slot: &Mutex<Option<Arc<DisplayCoordinator>>>,
                               handle: SessionHandle|
     -> Arc<DisplayCoordinator> {
        let mut slot = slot
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        slot.get_or_insert_with(|| {
            Arc::new(crate::display_coordinator::DisplayCoordinator::new(
                StreamRequest::new(params.width, params.height, params.dpi),
                crate::display_coordinator::resize_sink_for(handle, params.clone()),
            ))
        })
        .clone()
    };

    while let Some(envelope) = events.blocking_recv() {
        let SessionEnvelope {
            session_id,
            app_package,
            event,
        } = envelope;
        match event {
            SessionEvent::Connected(auth) => {
                opal_log!(
                    "SESSION",
                    "session {session_id} connected device='{}' token={}",
                    auth.device_name,
                    if auth.auth_token.is_empty() {
                        "none"
                    } else {
                        "rotated"
                    }
                );
                if let Some(on_token) = &hooks.on_auth_token {
                    on_token(host, &auth.auth_token);
                }
                // Integration fact: commands issued while disconnected are
                // dropped by the worker, so the RESIZE_CONFIG is re-sent on
                // every (re)connect. G3: the size MUST be the shell's REAL
                // committed logical size (`WindowHandle::current_logical_size`,
                // read from the shared cell the pump updates on every applied
                // geometry) — the seeded `UiShared` value is only a fallback
                // for headless runs without a window.
                let real_window_size = hooks
                    .windows
                    .as_ref()
                    .map(WindowHandle::current_logical_size)
                    .unwrap_or((params.width, params.height));
                if let Some(handle) = manager.get(session_id) {
                    let coordinator = hooks
                        .coordinator
                        .clone()
                        .unwrap_or_else(|| resolve_coordinator(&fallback, handle.clone()));
                    coordinator.on_connected(real_window_size);
                    for command in &hooks.send_on_connected {
                        let _ = handle.command(command.clone());
                    }
                }
            }
            SessionEvent::SessionRole(role) => {
                opal_log!("SESSION", "session {session_id} role confirmed: {role}");
            }
            SessionEvent::DeviceStateChanged(state) => {
                opal_log!(
                    "SESSION",
                    "session {session_id} device: {} {}x{}@{}dpi {:.0}fps battery={}%",
                    state.device_name,
                    state.width,
                    state.height,
                    state.dpi,
                    state.fps,
                    state.battery_pct
                );
                let title = format!("OpalDesk — {} ({}%)", state.device_name, state.battery_pct);
                if let Some(window) = hooks.windows.as_ref() {
                    window.set_title(title);
                }
            }
            SessionEvent::VideoConfigChanged(config) => {
                opal_log!(
                    "SESSION",
                    "session {session_id} video: {:?} {}x{}@{} fps_x100={} rot={} csd={}B",
                    config.codec,
                    config.width,
                    config.height,
                    config.dpi,
                    config.fps_x100,
                    config.rotation,
                    config.csd_annexb.len()
                );
                if let Some(ui) = &hooks.ui {
                    ui.set_stream_size(config.width, config.height);
                }
            }
            SessionEvent::AudioConfigChanged(config) => {
                opal_log!(
                    "SESSION",
                    "session {session_id} audio: {:?} {}Hz {}ch",
                    config.codec,
                    config.sample_rate,
                    config.channels
                );
            }
            SessionEvent::PairingRequired { message } => {
                opal_log!(
                    "SESSION",
                    "PAIRING REQUIRED (session {session_id}): {message}"
                );
                eprintln!(
                    "opaldesk-linux: pairing required — approve the prompt on the phone screen. \
                     Keep this command running: the session continues automatically once the \
                     device grants trust. If the device rejected the request, re-run with \
                     --pin <PIN>."
                );
            }
            SessionEvent::ImeRequest { show, input_type } => {
                opal_log!(
                    "SESSION",
                    "session {session_id} ime request show={show} input_type={input_type}"
                );
                if let Some(ime_tx) = &hooks.ime_tx {
                    let _ = ime_tx.send(show);
                }
            }
            SessionEvent::AppList(entries) => {
                opal_log!(
                    "SESSION",
                    "session {session_id} app list: {} entries",
                    entries.len()
                );
                if let Some(tx) = &hooks.app_list_tx {
                    let _ = tx.send(entries);
                }
            }
            SessionEvent::ClipboardPush(payload) => {
                opal_log!(
                    "CLIPBOARD",
                    "session {session_id} remote push: {} bytes text, {} bytes png",
                    payload.text.len(),
                    payload.png.as_ref().map_or(0, Vec::len)
                );
                if let Some(tx) = &hooks.clipboard_tx {
                    let _ = tx.send(payload);
                }
            }
            SessionEvent::FilePullChunk(chunk) => match file_receiver.on_chunk(chunk) {
                ReceiveOutcome::Accepted => {}
                ReceiveOutcome::Saved { transfer_id, path } => {
                    opal_log!(
                        "FILE",
                        "device file saved: {} (transfer {transfer_id}); offered on the \
                         clipboard as a file:// URI",
                        path.display()
                    );
                    transfer_bridge::offer_file_via_clipboard(&path);
                }
                ReceiveOutcome::Rejected { abort, reason } => {
                    opal_log!("FILE", "WARN receive rejected: {reason}");
                    if let Some(handle) = manager.get(session_id) {
                        let _ = handle.command(abort);
                    }
                }
                ReceiveOutcome::Aborted { transfer_id } => {
                    opal_log!("FILE", "device aborted inbound transfer {transfer_id}");
                }
            },
            SessionEvent::FileAck {
                transfer_id,
                status,
            } => {
                if let Some(tx) = &hooks.ack_tx {
                    let _ = tx.send(crate::transfer_bridge::UploadMsg::Ack {
                        transfer_id,
                        status,
                    });
                }
            }
            SessionEvent::Latency(report) => {
                if hooks.latency_log {
                    opal_log!(
                        "LATENCY",
                        "session {session_id} rtt={:.1}ms net_age={:.1}ms decode={:.1}ms \
                         commit={:.1}ms fps={:.1}",
                        report.rtt_ms,
                        report.net_age_ms,
                        report.decode_ms,
                        report.commit_ms,
                        report.fps
                    );
                }
                if let Some(tx) = &hooks.latency_tx {
                    let _ = tx.send(report);
                }
            }
            SessionEvent::UdpActive(active) => {
                // The UDP state of record is this event (integration fact:
                // "UDP 状态以 UdpActive 事件为准").
                opal_log!(
                    "TRANSPORT",
                    "session {session_id} udp media path {}",
                    if active {
                        "ACTIVE"
                    } else {
                        "inactive (TCP fallback)"
                    }
                );
            }
            SessionEvent::VideoFrame(_) | SessionEvent::AudioFrame(_) => {
                // Raw frame forwarding is disabled in SessionTuning; frames
                // flow through the decode pipeline instead.
            }
            SessionEvent::Disconnected(reason) => {
                opal_log!("SESSION", "session {session_id} disconnected: {reason}");
                let _ = app_package; // envelope attribution; manager prunes itself
                if manager.list().is_empty() {
                    *hooks
                        .exit_reason
                        .lock()
                        .unwrap_or_else(std::sync::PoisonError::into_inner) = reason;
                    hooks.quit.store(true, Ordering::SeqCst);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn logical_size_divides_by_scale() {
        // The observed on-device geometry: buffer 2880x1620 @ 1.50.
        assert_eq!(logical_size_from_buffer(2880, 1620, 1.5), (1920, 1080));
        // Integer scale 2.0.
        assert_eq!(logical_size_from_buffer(3840, 2160, 2.0), (1920, 1080));
        // Scale 1.0 is the identity (headless / unscaled case).
        assert_eq!(logical_size_from_buffer(1920, 1080, 1.0), (1920, 1080));
    }

    #[test]
    fn logical_size_rounds_to_whole_pixels() {
        // Fractional result (250% of 1000) rounds to the nearest pixel.
        assert_eq!(logical_size_from_buffer(1000, 1000, 2.5), (400, 400));
        assert_eq!(logical_size_from_buffer(1001, 999, 2.0), (501, 500));
    }

    #[test]
    fn logical_size_rejects_degenerate_scale() {
        // A compositor sending scale 0 / NaN must not divide by zero:
        // fall back to identity.
        assert_eq!(logical_size_from_buffer(1920, 1080, 0.0), (1920, 1080));
        assert_eq!(logical_size_from_buffer(1920, 1080, f64::NAN), (1920, 1080));
        assert_eq!(logical_size_from_buffer(1920, 1080, -1.5), (1920, 1080));
    }

    #[test]
    fn logical_size_floors_at_one_pixel() {
        assert_eq!(logical_size_from_buffer(1, 1, 100.0), (1, 1));
        assert_eq!(logical_size_from_buffer(0, 0, 1.0), (1, 1));
    }

    /// Regression for the real-device input bug: the canvas geometry built
    /// from the LOGICAL size must map the window centre onto the stream
    /// centre; the previous physical-size feed shrunk every click by the
    /// fractional scale (centre 960,540 -> 639,359 at scale 1.5).
    #[test]
    fn canvas_geometry_logical_space_maps_centre_correctly() {
        let geo = opal_input::CanvasGeometry::new(1920, 1080, 1920, 1080);
        let (x, y) = geo.map_to_stream(960.0, 540.0).expect("centre maps");
        assert!((x - 1919.0 / 2.0).abs() < 1.0, "mapped x {x} off centre");
        assert!((y - 1079.0 / 2.0).abs() < 1.0, "mapped y {y} off centre");

        // The buggy feed for contrast: physical window dims shrink the
        // mapping by 1/scale (documents why the fix is required).
        let physical = opal_input::CanvasGeometry::new(2880, 1620, 1920, 1080);
        let (x_bad, _) = physical.map_to_stream(960.0, 540.0).expect("maps");
        assert!(
            (x_bad - 639.0).abs() < 2.0,
            "physical feed must misplace the centre (got {x_bad})"
        );
    }
}
