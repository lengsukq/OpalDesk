//! Mock-daemon E2E tests for the `opaldesk-linux` integration layer (owner:
//! agent E, Wave 4 — `docs/LINUX_AGENT_TASK_SPLIT.md` §5.9).
//!
//! Each test spawns an in-process TLS mock daemon (rustls + raw OPD1, built
//! exclusively from public workspace APIs) and drives the real
//! `session_runner::start_session` pipeline against it:
//!
//! 1. `handshake_event_sequence_and_video_decode` — full desktop flow:
//!    HELLO (identity + UDP port) → AUTH with UdpOffer → punch →
//!    DEVICE_STATE/VIDEO_CONFIG/VIDEO_FRAME → software decode → presenter.
//! 2. `list_apps_roundtrip` — the headless `list-apps` subcommand against
//!    the mock daemon.
//! 3. `resize_config_followed_by_idr` — RESIZE_CONFIG (fps×100 wire units)
//!    triggers the worker's automatic REQUEST_IDR.
//! 4. `reconnect_persists_token_and_client_id` — abrupt disconnect →
//!    reconnect HELLO carries the rotated token and the same client id.
//! 5. `pairing_rejected_emits_pairing_required` — AUTH ok=false →
//!    `PairingRequired` + terminal `Disconnected`.
//! 6. `latency_report_collects_samples` — the headless `latency-report`
//!    subcommand aggregates PING/PONG round trips into percentiles.
//! 7. `connected_resize_carries_real_window_size_exactly_once` —
//!    DisplayCoordinator initial negotiation: exactly one RESIZE_CONFIG on
//!    cold start, carrying the real window size (headless fallback = HELLO
//!    params) — invariant G3/G4.
//!
//! All test data is bounded (one ≤1 MB ffmpeg-generated H.264 stream per
//! process, shared via `OnceLock`); run tests under the workspace memory
//! cap (`systemd-run --user --scope -p MemoryMax=3G`).

mod common;

use std::collections::HashSet;
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use opal_contract::{flag, frame_type, ControlCommand, SessionEvent, WireFrame};
use opalcast_protocol::{binary_payloads::decode_resize_config, current_timestamp_us};
use opalcast_session::SessionTuning;
use tokio::sync::mpsc::UnboundedReceiver;

use common::{
    app_list_frame, auth_result_frame, daemon_punch_handshake, device_state_frame,
    ffmpeg_available, generate_h264, make_udp_ctx, self_signed_cert, spawn_mock_daemon,
    temp_trust_dir, wait_until, DaemonScript,
};
use opaldesk_linux::display_coordinator::{resize_sink_for, DisplayCoordinator, StreamRequest};
use opaldesk_linux::session_runner::{
    spawn_event_loop, start_session, EventHooks, SessionStartOptions, StartedSession,
};
use std::sync::OnceLock;

/// FNV-1a 64-bit checksum over a byte slice (frame-content fingerprint).
fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for &byte in bytes {
        hash ^= byte as u64;
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

// ---------------------------------------------------------------------------
// Shared harness pieces
// ---------------------------------------------------------------------------

/// ffmpeg stream generated once per test process (bounded, ~200 KB).
/// `None` when the ffmpeg CLI is unavailable (tests then skip themselves).
fn shared_h264() -> Option<&'static common::H264Stream> {
    static STREAM: OnceLock<Option<common::H264Stream>> = OnceLock::new();
    STREAM
        .get_or_init(|| {
            if !ffmpeg_available() {
                eprintln!("SKIP support: ffmpeg CLI unavailable");
                return None;
            }
            Some(generate_h264())
        })
        .as_ref()
}

/// Presenter recorder: (width, height, frame checksum) per decoded frame.
#[derive(Clone)]
struct PresenterLog {
    frames: Arc<Mutex<Vec<(u32, u32, u64)>>>,
}

impl PresenterLog {
    fn new() -> (PresenterLog, opalcast_session::PresenterFn) {
        let log = PresenterLog {
            frames: Arc::new(Mutex::new(Vec::new())),
        };
        let sink = Arc::clone(&log.frames);
        let presenter: opalcast_session::PresenterFn = Arc::new(move |frame| match frame {
            opal_contract::DecodedFrame::Shm(shm) => {
                let checksum = fnv1a64(&shm.data);
                sink.lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    .push((shm.width, shm.height, checksum));
            }
            opal_contract::DecodedFrame::Dmabuf(_) => {
                // Headless software path never produces dmabuf frames.
            }
        });
        (log, presenter)
    }

    fn count(&self) -> usize {
        self.frames
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .len()
    }

    fn sizes(&self) -> HashSet<(u32, u32)> {
        self.frames
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .iter()
            .map(|(w, h, _)| (*w, *h))
            .collect()
    }
}

/// Test session tuning: fast reconnects, short auth wait, PONG tolerance
/// sized for slow CI machines.
fn test_tuning() -> SessionTuning {
    SessionTuning {
        ping_interval: Duration::from_millis(250),
        ping_miss_limit: 24,
        max_reconnects: 5,
        reconnect_base_delay: Duration::from_millis(100),
        reconnect_max_delay: Duration::from_millis(500),
        connect_timeout: Duration::from_secs(5),
        auth_wait_timeout: Duration::from_secs(10),
        pairing_notice_after: Some(Duration::from_millis(600)),
        ..SessionTuning::default()
    }
}

/// Session options for one E2E client.
fn e2e_options(
    cert_host_port: (String, u16),
    trust_dir: std::path::PathBuf,
    enable_udp: bool,
) -> SessionStartOptions {
    SessionStartOptions {
        host: cert_host_port.0.clone(),
        port: cert_host_port.1,
        token_key: cert_host_port.0,
        role: opalcast_session::SessionRole::Desktop,
        client_id: "e2e-client-id".to_string(),
        auth_token: String::new(),
        pin_code: String::new(),
        enable_udp,
        trust_dir,
        plain: false,
    }
}

/// Starts a session with a recording presenter; returns the started session
/// plus the presenter log.
fn start_recorded(
    options: SessionStartOptions,
    tuning: SessionTuning,
) -> (StartedSession, PresenterLog) {
    let (log, presenter) = PresenterLog::new();
    let deps = opalcast_session::SessionDeps {
        presenter,
        // Deterministic software decode for the E2E (task §5.9: "Decoder(软解)"):
        // the default factory probes VAAPI first, which can silently produce no
        // frames on machines with a /dev/dri node but no working libva driver.
        decoder_factory: Some(Arc::new(|| {
            Box::new(opal_video::OpalVideoDecoder::new_software())
        })),
        audio_sink_factory: None,
    };
    let started = start_session(options, tuning, deps).expect("start session");
    (started, log)
}

/// Drains every currently available session event into `out`.
fn drain_events(rx: &mut UnboundedReceiver<SessionEvent>, out: &mut Vec<SessionEvent>) {
    while let Ok(event) = rx.try_recv() {
        out.push(event);
    }
}

/// PONG echo for a PING frame (the daemon's probe reply).
fn pong_for(ping: &WireFrame) -> WireFrame {
    WireFrame {
        ty: frame_type::PONG,
        flags: 0,
        timestamp_us: current_timestamp_us(),
        payload: ping.payload.clone(),
    }
}

/// Waits for the first event matching `predicate`.
///
/// `seen` accumulates every drained event across calls (try_recv removes
/// events from the channel, so the buffer must outlive one wait) — this
/// both preserves ordering assertions and prints full diagnostics.
fn wait_for_event(
    rx: &mut UnboundedReceiver<SessionEvent>,
    seen: &mut Vec<SessionEvent>,
    timeout: Duration,
    predicate: impl Fn(&SessionEvent) -> bool,
) -> Option<SessionEvent> {
    let found = wait_until(timeout, || {
        drain_events(rx, seen);
        seen.iter().find(|event| predicate(event)).cloned()
    });
    if found.is_none() {
        eprintln!(
            "events seen while waiting: {:?}",
            seen.iter().map(event_tag).collect::<Vec<_>>()
        );
    }
    found
}

fn event_tag(event: &SessionEvent) -> &'static str {
    match event {
        SessionEvent::Connected(_) => "Connected",
        SessionEvent::Disconnected(_) => "Disconnected",
        SessionEvent::PairingRequired { .. } => "PairingRequired",
        SessionEvent::DeviceStateChanged(_) => "DeviceStateChanged",
        SessionEvent::VideoConfigChanged(_) => "VideoConfigChanged",
        SessionEvent::AudioConfigChanged(_) => "AudioConfigChanged",
        SessionEvent::VideoFrame(_) => "VideoFrame",
        SessionEvent::AudioFrame(_) => "AudioFrame",
        SessionEvent::ImeRequest { .. } => "ImeRequest",
        SessionEvent::AppList(_) => "AppList",
        SessionEvent::ClipboardPush(_) => "ClipboardPush",
        SessionEvent::FilePullChunk(_) => "FilePullChunk",
        SessionEvent::FileAck { .. } => "FileAck",
        SessionEvent::Latency(_) => "Latency",
        SessionEvent::UdpActive(_) => "UdpActive",
        SessionEvent::SessionRole(_) => "SessionRole",
    }
}

// ---------------------------------------------------------------------------
// 1. Handshake + event sequence + video decode (+ UDP punch)
// ---------------------------------------------------------------------------

#[test]
fn handshake_event_sequence_and_video_decode() {
    let Some(stream) = shared_h264() else {
        eprintln!("SKIP: ffmpeg CLI not available");
        return;
    };
    let cert = self_signed_cert();
    let udp = make_udp_ctx(20);
    let udp_for_offer = udp.clone();

    // Daemon-side punch listener (ACK any valid punch for the session).
    let punch_ctx = udp.clone();
    std::thread::Builder::new()
        .name("opaldesk-e2e-punch".to_string())
        .spawn(move || {
            daemon_punch_handshake(&punch_ctx, Duration::from_secs(8));
        })
        .unwrap();

    // Pre-build the streaming burst (sent right after AUTH_RESULT).
    let mut burst: Vec<WireFrame> = vec![
        auth_result_frame(
            true,
            "tok-stream",
            Some(opalcast_transport::UdpOffer {
                media_port: udp_for_offer.media_port,
                session_id: udp_for_offer.session_id,
                key_base64: opalcast_transport::base64_encode(&udp_for_offer.key),
                fec_pct: udp_for_offer.fec_pct,
            }),
        ),
        device_state_frame(),
        common::video_config_frame(160, 120, &stream.csd),
    ];
    for (index, unit) in stream.units.iter().enumerate() {
        burst.push(WireFrame {
            ty: frame_type::VIDEO_FRAME,
            flags: if unit.keyframe {
                flag::VIDEO_KEYFRAME
            } else {
                0
            },
            timestamp_us: current_timestamp_us(),
            payload: bytes::Bytes::from(unit.annexb.clone()),
        });
        let _ = index;
    }

    let script: DaemonScript = Arc::new(move |_ctx, frame| match frame.ty {
        frame_type::HELLO => burst.clone(),
        frame_type::PING => vec![pong_for(frame)],
        _ => Vec::new(),
    });

    let trust = temp_trust_dir("handshake");
    let daemon = spawn_mock_daemon(&cert, None, script);
    let (started, log) = start_recorded(
        e2e_options(
            (daemon.addr.ip().to_string(), daemon.addr.port()),
            trust,
            true,
        ),
        test_tuning(),
    );
    let mut events = started.handle.events().expect("session events");
    let mut seen = Vec::new();

    // AUTH + handshake sequence.
    let connected = wait_for_event(&mut events, &mut seen, Duration::from_secs(15), |event| {
        matches!(event, SessionEvent::Connected(_))
    })
    .expect("Connected event");
    let opal_contract::SessionEvent::Connected(auth) = &connected else {
        unreachable!()
    };
    assert!(auth.ok, "AUTH must be ok");
    assert_eq!(auth.auth_token, "tok-stream");
    assert_eq!(auth.device_name, "opaldesk-e2e-device");
    assert!(auth.udp.is_some(), "AUTH carries the UDP offer");

    assert!(
        wait_for_event(&mut events, &mut seen, Duration::from_secs(3), |event| {
            matches!(event, SessionEvent::SessionRole(role) if role == "desktop")
        })
        .is_some(),
        "SessionRole event after Connected"
    );

    let device_state = wait_for_event(&mut events, &mut seen, Duration::from_secs(3), |event| {
        matches!(event, SessionEvent::DeviceStateChanged(_))
    })
    .expect("DeviceStateChanged event");
    let opal_contract::SessionEvent::DeviceStateChanged(state) = &device_state else {
        unreachable!()
    };
    assert_eq!(state.device_name, "opaldesk-e2e-device");
    assert_eq!(state.battery_pct, 88);

    let video_config = wait_for_event(&mut events, &mut seen, Duration::from_secs(3), |event| {
        matches!(event, SessionEvent::VideoConfigChanged(_))
    })
    .expect("VideoConfigChanged event");
    let opal_contract::SessionEvent::VideoConfigChanged(config) = &video_config else {
        unreachable!()
    };
    assert_eq!(config.width, 160);
    assert_eq!(config.height, 120);
    assert_eq!(config.codec, opal_contract::VideoCodec::H264);

    // UDP punch completed.
    let udp_active = wait_for_event(&mut events, &mut seen, Duration::from_secs(8), |event| {
        matches!(event, SessionEvent::UdpActive(true))
    })
    .expect("UdpActive(true) after punch");
    assert!(matches!(udp_active, SessionEvent::UdpActive(true)));

    // Decoded frames reach the presenter (software path → Shm 160x120).
    let count = wait_until(Duration::from_secs(20), || {
        (log.count() >= 3).then_some(log.count())
    })
    .unwrap_or_else(|| panic!("expected >=3 decoded frames, saw {}", log.count()));
    assert!(count >= 3, "presenter must receive decoded frames");
    let sizes = log.sizes();
    assert!(
        sizes.contains(&(160, 120)),
        "decoded frame dimensions must match the bitstream, saw {sizes:?}"
    );

    // HELLO assertions on the daemon side.
    let hellos = daemon.hellos();
    assert_eq!(hellos.len(), 1, "exactly one HELLO for this test");
    let hello = &hellos[0];
    assert_eq!(hello.client_id, "e2e-client-id");
    assert_eq!(hello.session_role, "desktop");
    assert_eq!(hello.client_platform, "linux");
    assert!(
        hello.udp_media_port > 0,
        "UDP enabled: HELLO advertises a local port"
    );
    assert_eq!(hello.fps, 60, "default session fps");

    started.manager.close_all();
    daemon.stop();
}

// ---------------------------------------------------------------------------
// 2. list-apps subcommand roundtrip
// ---------------------------------------------------------------------------

#[test]
fn list_apps_roundtrip() {
    let cert = self_signed_cert();
    let script: DaemonScript = Arc::new(|_ctx, frame| match frame.ty {
        frame_type::HELLO => vec![auth_result_frame(true, "tok-apps", None)],
        frame_type::LIST_APPS => vec![app_list_frame()],
        frame_type::PING => vec![pong_for(frame)],
        _ => Vec::new(),
    });
    let trust = temp_trust_dir("list-apps");
    let daemon = spawn_mock_daemon(&cert, None, script);

    let options = e2e_options(
        (daemon.addr.ip().to_string(), daemon.addr.port()),
        trust,
        false,
    );
    let entries =
        opaldesk_linux::commands::run_list_apps(options, test_tuning(), Duration::from_secs(20))
            .expect("list-apps roundtrip");
    assert_eq!(entries.len(), 2);
    assert_eq!(entries[0].pkg, "com.example.launcher");
    assert_eq!(entries[0].label, "Launcher");
    assert_eq!(entries[1].pkg, "com.example.notes");
    assert!(entries[1].running_on_ext);
    assert_eq!(entries[1].user_id, 10);

    // The daemon must have received the LIST_APPS request.
    daemon.stop();
}

// ---------------------------------------------------------------------------
// 3. RESIZE_CONFIG (fps×100) → automatic REQUEST_IDR
// ---------------------------------------------------------------------------

#[test]
fn resize_config_followed_by_idr() {
    let cert = self_signed_cert();
    let observed: Arc<Mutex<Vec<(u8, u32)>>> = Arc::new(Mutex::new(Vec::new()));
    let observed_script = Arc::clone(&observed);
    let script: DaemonScript = Arc::new(move |_ctx, frame| {
        if frame.ty == frame_type::RESIZE_CONFIG {
            // Verify the fps×100 wire unit: 60 fps MUST arrive as 6000.
            let fps = match decode_resize_config(&frame.payload) {
                Ok(ControlCommand::ResizeConfig { fps, .. }) => fps,
                other => panic!("RESIZE_CONFIG decode failed: {other:?}"),
            };
            observed_script
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .push((frame.ty, fps));
        } else if frame.ty == frame_type::REQUEST_IDR {
            observed_script
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .push((frame.ty, 0));
        }
        match frame.ty {
            frame_type::PING => vec![pong_for(frame)],
            frame_type::HELLO => vec![auth_result_frame(true, "tok-resize", None)],
            _ => Vec::new(),
        }
    });
    let trust = temp_trust_dir("resize");
    let daemon = spawn_mock_daemon(&cert, None, script);
    let (started, _log) = start_recorded(
        e2e_options(
            (daemon.addr.ip().to_string(), daemon.addr.port()),
            trust,
            false,
        ),
        test_tuning(),
    );
    let mut events = started.handle.events().expect("session events");
    let mut seen = Vec::new();
    wait_for_event(&mut events, &mut seen, Duration::from_secs(15), |event| {
        matches!(event, SessionEvent::Connected(_))
    })
    .expect("Connected");

    // Front-end resize: 60 fps MUST be sent as fps×100 = 6000 (§B-2).
    started
        .handle
        .command(ControlCommand::ResizeConfig {
            width: 1280,
            height: 720,
            dpi: 240,
            fps: 6000,
            bitrate_kbps: 12000,
            display_mode: 0,
            rotation: 0,
        })
        .expect("resize command");

    let saw_sequence = wait_until(Duration::from_secs(10), || {
        let observed = observed
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone();
        // RESIZE_CONFIG (0x21) immediately followed by REQUEST_IDR (0x22).
        for window in observed.windows(2) {
            if window[0].0 == frame_type::RESIZE_CONFIG && window[1].0 == frame_type::REQUEST_IDR {
                return Some(observed);
            }
        }
        None
    })
    .expect("RESIZE_CONFIG must be followed by REQUEST_IDR");
    let resize_fps = saw_sequence
        .iter()
        .find(|(ty, _)| *ty == frame_type::RESIZE_CONFIG)
        .map(|(_, fps)| *fps)
        .expect("resize record");
    assert_eq!(
        resize_fps, 6000,
        "fps must be encoded as fps×100 (60 fps -> 6000)"
    );

    started.manager.close_all();
    daemon.stop();
}

// ---------------------------------------------------------------------------
// 4. Reconnect: token + client id persistence across connections
// ---------------------------------------------------------------------------

#[test]
fn reconnect_persists_token_and_client_id() {
    let cert = self_signed_cert();
    let script: DaemonScript = Arc::new(|ctx, frame| {
        match frame.ty {
            frame_type::HELLO => {
                let hello = opalcast_protocol::json_payloads::decode_hello(&frame.payload)
                    .expect("decode HELLO");
                if hello.auth_token.is_empty() {
                    // First pairing: grant a token, then drop the connection
                    // abruptly to force the reconnect chain.
                    ctx.abort = true;
                    vec![auth_result_frame(true, "tok-e2e-1", None)]
                } else {
                    // Reconnect: keep the connection alive.
                    vec![auth_result_frame(true, "tok-e2e-2", None)]
                }
            }
            frame_type::PING => vec![pong_for(frame)],
            _ => Vec::new(),
        }
    });
    let trust = temp_trust_dir("reconnect");
    let daemon = spawn_mock_daemon(&cert, None, script);
    let (started, _log) = start_recorded(
        e2e_options(
            (daemon.addr.ip().to_string(), daemon.addr.port()),
            trust,
            false,
        ),
        test_tuning(),
    );
    let mut events = started.handle.events().expect("session events");
    let mut seen = Vec::new();

    // First AUTH (no token yet).
    wait_for_event(
        &mut events,
        &mut seen,
        Duration::from_secs(15),
        |event| matches!(event, SessionEvent::Connected(a) if a.auth_token == "tok-e2e-1"),
    )
    .expect("first Connected with tok-e2e-1");

    // Handle-side token mirror is refreshed by the worker.
    assert_eq!(started.handle.auth_token(), "tok-e2e-1");

    // The abrupt drop triggers the backoff reconnect; the second HELLO must
    // carry the rotated token and the same client id.
    wait_for_event(
        &mut events,
        &mut seen,
        Duration::from_secs(15),
        |event| matches!(event, SessionEvent::Connected(a) if a.auth_token == "tok-e2e-2"),
    )
    .expect("reconnected with rotated token tok-e2e-2");

    let hellos = daemon.hellos();
    assert!(
        hellos.len() >= 2,
        "expected the original + reconnect HELLO, saw {}",
        hellos.len()
    );
    assert!(
        hellos[0].auth_token.is_empty(),
        "first HELLO carries no token"
    );
    assert_eq!(hellos[0].client_id, "e2e-client-id");
    assert_eq!(
        hellos[1].auth_token, "tok-e2e-1",
        "reconnect HELLO must carry the token from the first AUTH"
    );
    assert_eq!(
        hellos[1].client_id, hellos[0].client_id,
        "client id must be stable across reconnects"
    );

    started.manager.close_all();
    daemon.stop();
}

// ---------------------------------------------------------------------------
// 5. Pairing rejected → PairingRequired + terminal Disconnected
// ---------------------------------------------------------------------------

#[test]
fn pairing_rejected_emits_pairing_required() {
    let cert = self_signed_cert();
    let script: DaemonScript = Arc::new(|_ctx, frame| match frame.ty {
        frame_type::HELLO => vec![auth_result_frame(false, "", None)],
        _ => Vec::new(),
    });
    let trust = temp_trust_dir("pairing");
    let daemon = spawn_mock_daemon(&cert, None, script);
    let (started, _log) = start_recorded(
        e2e_options(
            (daemon.addr.ip().to_string(), daemon.addr.port()),
            trust,
            false,
        ),
        test_tuning(),
    );
    let mut events = started.handle.events().expect("session events");
    let mut seen = Vec::new();

    let pairing = wait_for_event(&mut events, &mut seen, Duration::from_secs(15), |event| {
        matches!(event, SessionEvent::PairingRequired { .. })
    })
    .expect("PairingRequired on rejection");
    let opal_contract::SessionEvent::PairingRequired { message } = &pairing else {
        unreachable!()
    };
    assert!(message.contains("rejected"));

    let disconnected = wait_for_event(&mut events, &mut seen, Duration::from_secs(10), |event| {
        matches!(event, SessionEvent::Disconnected(_))
    })
    .expect("terminal Disconnected");
    let opal_contract::SessionEvent::Disconnected(reason) = &disconnected else {
        unreachable!()
    };
    assert!(reason.contains("pairing rejected"), "reason: {reason}");
    assert_eq!(
        started.handle.state(),
        opalcast_session::SessionState::Closed
    );

    daemon.stop();
}

// ---------------------------------------------------------------------------
// 7. DisplayCoordinator initial fit negotiation (G3/G4)
// ---------------------------------------------------------------------------

/// One daemon-side observation of a negotiation-relevant client frame:
/// `RESIZE_CONFIG` (with decoded `(width, height, dpi, fps_x100)`) or
/// `LIST_APPS` (no payload).
#[derive(Debug, Clone, PartialEq)]
struct WireRecord {
    frame: u8,
    resize: Option<(u32, u32, u32, u32)>,
}

/// Shared recorder the mock-daemon script pushes observations into.
type RecordLog = Arc<Mutex<Vec<WireRecord>>>;

fn record_script(log: RecordLog) -> DaemonScript {
    Arc::new(move |_ctx, frame| match frame.ty {
        frame_type::RESIZE_CONFIG => {
            if let Ok(ControlCommand::ResizeConfig {
                width,
                height,
                dpi,
                fps,
                ..
            }) = decode_resize_config(&frame.payload)
            {
                log.lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    .push(WireRecord {
                        frame: frame.ty,
                        resize: Some((width, height, dpi, fps)),
                    });
            }
            Vec::new()
        }
        frame_type::LIST_APPS => {
            log.lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .push(WireRecord {
                    frame: frame.ty,
                    resize: None,
                });
            Vec::new()
        }
        frame_type::HELLO => vec![auth_result_frame(true, "tok-fit", None)],
        frame_type::PING => vec![pong_for(frame)],
        _ => Vec::new(),
    })
}

/// Starts a headless session (no Wayland window) — the coordinator then
/// reads the HELLO-shaped fallback size, the documented headless mode.
fn start_headless(options: SessionStartOptions, tuning: SessionTuning) -> StartedSession {
    let deps = opalcast_session::SessionDeps {
        presenter: Arc::new(|_| {}),
        decoder_factory: None,
        audio_sink_factory: None,
    };
    start_session(options, tuning, deps).expect("start session")
}

/// Hooks wired with an EXPLICIT coordinator using the real resize sink —
/// the same wiring shape as the interactive front-end.
fn explicit_hooks(
    options: &SessionStartOptions,
    handle: opalcast_session::SessionHandle,
) -> EventHooks {
    EventHooks {
        host: options.host.clone(),
        quit: Arc::new(AtomicBool::new(false)),
        exit_reason: Arc::new(Mutex::new(String::new())),
        coordinator: Some(Arc::new(DisplayCoordinator::new(
            StreamRequest::new(1920, 1080, 240),
            resize_sink_for(handle, opalcast_session::SessionParams::default()),
        ))),
        ..EventHooks::default()
    }
}

/// Cold-start desktop connect: exactly ONE RESIZE_CONFIG reaches the daemon
/// and it carries the real window size (headless fallback = HELLO params
/// 1920×1080@240, fps×100 = 6000) — invariant G3 (no seed double-reconfig)
/// and G4 (the coordinator is the sole emitter).
#[test]
fn connected_resize_carries_real_window_size_exactly_once() {
    let cert = self_signed_cert();
    let log: RecordLog = Arc::new(Mutex::new(Vec::new()));
    let daemon = spawn_mock_daemon(&cert, None, record_script(Arc::clone(&log)));

    let options = e2e_options(
        (daemon.addr.ip().to_string(), daemon.addr.port()),
        temp_trust_dir("fit-desktop"),
        false,
    );
    let started = start_headless(options.clone(), test_tuning());
    let manager = Arc::clone(&started.manager);
    let handle = started.handle.clone();
    spawn_event_loop(started, explicit_hooks(&options, handle));

    let records = wait_until(Duration::from_secs(15), || {
        let records = log
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone();
        (!records.is_empty()).then_some(records)
    })
    .expect("Connected must trigger the first RESIZE_CONFIG");

    assert_eq!(
        records.len(),
        1,
        "cold start must reconfigure exactly once (G3), saw {records:?}"
    );
    assert_eq!(records[0].frame, frame_type::RESIZE_CONFIG);
    assert_eq!(
        records[0].resize,
        Some((1920, 1080, 240, 6000)),
        "real window size (headless fallback = HELLO params), dpi kept, fps×100 wire units"
    );

    // Settle: a quiet connection (PINGs only) must not produce further
    // RESIZE_CONFIG frames.
    std::thread::sleep(Duration::from_millis(700));
    assert_eq!(
        log.lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .len(),
        1,
        "no extra RESIZE_CONFIG after the Connected negotiation"
    );

    manager.close_all();
    daemon.stop();
}

// ---------------------------------------------------------------------------
// 6. latency-report subcommand (PING/PONG → percentile summary)
// ---------------------------------------------------------------------------

#[test]
fn latency_report_collects_samples() {
    let cert = self_signed_cert();
    let script: DaemonScript = Arc::new(|_ctx, frame| match frame.ty {
        frame_type::HELLO => vec![auth_result_frame(true, "tok-latency", None)],
        frame_type::PING => vec![pong_for(frame)],
        _ => Vec::new(),
    });
    let trust = temp_trust_dir("latency");
    let daemon = spawn_mock_daemon(&cert, None, script);
    let options = e2e_options(
        (daemon.addr.ip().to_string(), daemon.addr.port()),
        trust,
        false,
    );
    let summary = opaldesk_linux::commands::run_latency_report(
        options,
        test_tuning(),
        Duration::from_secs(4),
    )
    .expect("latency report");
    assert!(
        summary.samples >= 2,
        "expected >=2 latency samples, got {}",
        summary.samples
    );
    // Loopback PING/PONG: sub-second RTT.
    assert!(
        summary.rtt.p50 < 500.0,
        "loopback rtt p50 should be small, got {}",
        summary.rtt.p50
    );
    assert!(summary.rtt.p50 <= summary.rtt.p90);
    assert!(summary.rtt.p90 <= summary.rtt.p99);
    daemon.stop();
}
