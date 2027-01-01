//! Live-device input probe (NOT part of CI; `#[ignore]`d).
//!
//! Connects a minimal OPD1 session to the real daemon (USB plain forward or
//! Wi-Fi TLS), performs the same HELLO/AUTH handshake as the client, then
//! injects a deterministic INPUT_MOUSE sequence so the phone side can be
//! observed independently of the Wayland input bridge:
//!
//! ```bash
//! adb forward tcp:19878 localabstract:opaldesk_stream
//! OPALDESK_PROBE_RUN=usb \
//!   cargo test --test input_probe -- --ignored --nocapture --test-threads=1
//! ```
//!
//! Set `OPALDESK_PROBE_RUN=wifi` (TLS to `OPALDESK_PROBE_HOST`, default the
//! last paired LAN host) for the Wi-Fi A/B run; `OPALDESK_PROBE_TOKEN`
//! overrides the persisted auth token lookup.

use std::time::{Duration, Instant};

use opal_contract::{
    frame_type, ControlCommand, FrameTransport, HelloInfo, MouseAction, MouseEvent, SessionEvent,
    TouchAction, TouchEvent, TouchPointer, TransportEvent, WireFrame,
};
use opalcast_protocol::control::encode_control;
use opalcast_protocol::json_payloads::{decode_auth_result, encode_hello};
use opalcast_transport::{OpalcastTransport, TransportConfig};
use tokio::sync::mpsc::UnboundedReceiver;

fn env_or(key: &str, default: &str) -> String {
    std::env::var(key).unwrap_or_else(|_| default.to_string())
}

fn load_token(host: &str) -> String {
    if let Ok(token) = std::env::var("OPALDESK_PROBE_TOKEN") {
        return token;
    }
    let path = format!(
        "{}/.local/share/opaldesk/linux-client.json",
        std::env::var("HOME").unwrap_or_else(|_| "/root".to_string())
    );
    let Ok(text) = std::fs::read_to_string(&path) else {
        println!("PROBE: no client config at {path}; connecting un-paired");
        return String::new();
    };
    let value: serde_json::Value = serde_json::from_str(&text).expect("client config JSON");
    let host_key = value["auth_tokens"]
        .as_object()
        .and_then(|tokens| {
            tokens
                .get(host)
                .map(|t| t.as_str().map(str::to_string))
                .unwrap_or(None)
        })
        .or_else(|| {
            // Fall back to the first stored token (any host) — the daemon
            // binds tokens per client_id, not per host, on the USB path.
            value["auth_tokens"]
                .as_object()
                .and_then(|tokens| tokens.values().next())
                .and_then(|t| t.as_str().map(str::to_string))
        });
    host_key.unwrap_or_default()
}

async fn connect_probe(run: &str, host: &str, port: u16) -> OpalcastTransport {
    let mut config = TransportConfig::new(host, port, std::path::PathBuf::from("/tmp"));
    config.enable_udp = run == "wifi";
    config.tls = run == "wifi";
    OpalcastTransport::connect(config)
        .await
        .expect("transport connect")
}

fn hello_frame(token: &str, udp_port: u16) -> WireFrame {
    let info = HelloInfo {
        client_name: "OpalDesk Linux (input probe)".to_string(),
        client_id: "opaldesk-linux-250a1032509562ca".to_string(),
        preferred_codec: "h264".to_string(),
        width: 1920,
        height: 1080,
        dpi: 240,
        fps: 60,
        bitrate_kbps: 12000,
        display_mode: 0,
        audio_enabled: true,
        auth_token: token.to_string(),
        pin_code: String::new(),
        transport_hint: "usb".to_string(),
        session_role: "desktop".to_string(),
        app_package: String::new(),
        app_activity: String::new(),
        client_platform: "linux".to_string(),
        app_user_id: 0,
        udp_media_port: udp_port,
        udp_fec_pct: 20,
    };
    WireFrame {
        ty: frame_type::HELLO,
        flags: 0,
        timestamp_us: 0,
        payload: bytes::Bytes::from(encode_hello(&info)),
    }
}

fn mouse(action: MouseAction, x: f32, y: f32, buttons: u32, action_button: u32) -> WireFrame {
    let event = MouseEvent {
        action,
        x,
        y,
        buttons,
        action_button,
        h_scroll: 0.0,
        v_scroll: 0.0,
    };
    encode_control(&ControlCommand::SendMouse(event), 0)
        .expect("mouse encode")
        .expect("mouse maps to a frame")
}

async fn wait_auth(events: &mut UnboundedReceiver<TransportEvent>) -> Option<u16> {
    let deadline = Instant::now() + Duration::from_secs(10);
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return None;
        }
        match tokio::time::timeout(remaining, events.recv()).await {
            Ok(Some(TransportEvent::Frame(frame))) => {
                println!(
                    "PROBE rx type=0x{:02X} flags=0x{:02X} len={}",
                    frame.ty,
                    frame.flags,
                    frame.payload.len()
                );
                if frame.ty == frame_type::AUTH_RESULT {
                    let auth = decode_auth_result(&frame.payload).expect("auth decode");
                    println!(
                        "PROBE auth ok={} message='{}' udp_offer={}",
                        auth.ok,
                        auth.message,
                        auth.udp.is_some()
                    );
                    return if auth.ok {
                        Some(auth.auth_token.len() as u16)
                    } else {
                        None
                    };
                }
            }
            Ok(Some(_)) => {}
            Ok(None) => return None,
            Err(_) => return None,
        }
    }
}

/// Drives one probe session: HELLO → AUTH → RESIZE → mouse choreography.
#[tokio::test]
#[ignore = "live-device probe; run with --ignored"]
async fn live_input_probe() {
    let run = env_or("OPALDESK_PROBE_RUN", "usb");
    let (host, port) = match run.as_str() {
        "usb" => ("127.0.0.1".to_string(), 19878),
        _ => (env_or("OPALDESK_PROBE_HOST", "192.168.0.106"), 19878),
    };
    let token = load_token(if run == "usb" { "127.0.0.1" } else { &host });
    println!(
        "PROBE run={run} host={host}:{port} token_len={} udp={}",
        token.len(),
        run == "wifi"
    );

    let transport = connect_probe(&run, &host, port).await;
    let mut events = transport.events();
    transport
        .send_control(hello_frame(&token, transport.udp_local_port()))
        .await
        .expect("HELLO send");
    println!(
        "PROBE HELLO sent (transport_hint=usb token_len={})",
        token.len()
    );

    let Some(_auth) = wait_auth(&mut events).await else {
        panic!("PROBE: no AUTH_RESULT ok within 10 s");
    };
    println!("PROBE authenticated; sending RESIZE_CONFIG + IDR");

    let resize = encode_control(
        &ControlCommand::ResizeConfig {
            width: 1920,
            height: 1080,
            dpi: 240,
            fps: 6000,
            bitrate_kbps: 12000,
            display_mode: 0,
            rotation: 0,
        },
        0,
    )
    .expect("resize encode")
    .expect("resize maps to a frame");
    transport.send_control(resize).await.expect("resize send");
    let idr = encode_control(&ControlCommand::RequestIdr, 0)
        .expect("idr encode")
        .expect("idr maps to a frame");
    transport.send_control(idr).await.expect("idr send");

    // Let the daemon set up the virtual display and launch the desktop host.
    tokio::time::sleep(Duration::from_secs(4)).await;
    println!("PROBE === BEGIN mouse choreography (hover sweep + drag + tap) ===");

    let primary = opal_input::mouse::button::PRIMARY;
    // 1. Hover sweep: 6 absolute moves across the stream canvas.
    for step in 0..6u32 {
        let x = 200.0 + step as f32 * 152.0;
        let y = 200.0 + step as f32 * 68.0;
        transport
            .send_control(mouse(MouseAction::MoveAbs, x, y, 0, 0))
            .await
            .expect("hover send");
        println!("PROBE hover step={step} ({x:.0},{y:.0})");
        tokio::time::sleep(Duration::from_millis(120)).await;
    }
    // 2. Press-and-drag at centre.
    transport
        .send_control(mouse(
            MouseAction::ButtonDown,
            960.0,
            540.0,
            primary,
            primary,
        ))
        .await
        .expect("down send");
    println!("PROBE down at (960,540) buttons=1");
    tokio::time::sleep(Duration::from_millis(120)).await;
    for step in 0..4u32 {
        let x = 960.0 + step as f32 * 90.0;
        let y = 540.0 + step as f32 * 40.0;
        transport
            .send_control(mouse(MouseAction::MoveAbs, x, y, primary, 0))
            .await
            .expect("drag send");
        println!("PROBE drag step={step} ({x:.0},{y:.0})");
        tokio::time::sleep(Duration::from_millis(120)).await;
    }
    transport
        .send_control(mouse(MouseAction::ButtonUp, 1290.0, 660.0, 0, primary))
        .await
        .expect("up send");
    println!("PROBE up at (1290,660)");
    tokio::time::sleep(Duration::from_millis(400)).await;

    // 3. Plain left-click tap (down+up same point, no drag).
    transport
        .send_control(mouse(MouseAction::MoveAbs, 500.0, 800.0, 0, 0))
        .await
        .expect("tap move send");
    tokio::time::sleep(Duration::from_millis(120)).await;
    transport
        .send_control(mouse(
            MouseAction::ButtonDown,
            500.0,
            800.0,
            primary,
            primary,
        ))
        .await
        .expect("tap down send");
    tokio::time::sleep(Duration::from_millis(80)).await;
    transport
        .send_control(mouse(MouseAction::ButtonUp, 500.0, 800.0, 0, primary))
        .await
        .expect("tap up send");
    println!("PROBE tap at (500,800) done");

    // Keep the session open so the phone side can be observed (screencap /
    // dumpsys) while the pointer idles at the tap position.
    println!("PROBE === holding session 12 s for phone-side observation ===");
    tokio::time::sleep(Duration::from_secs(12)).await;

    transport
        .send_control(
            encode_control(&ControlCommand::Disconnect, 0)
                .expect("disconnect encode")
                .expect("disconnect maps to a frame"),
        )
        .await
        .ok();
    println!("PROBE Disconnect sent; closing");
    transport.close();
}

fn touch(action: TouchAction, id: u32, x: f32, y: f32) -> WireFrame {
    let event = TouchEvent {
        action,
        action_index: 0,
        pointers: vec![TouchPointer {
            pointer_id: id,
            x,
            y,
            pressure: 1.0,
        }],
    };
    encode_control(&ControlCommand::SendTouch(event), 0)
        .expect("touch encode")
        .expect("touch maps to a frame")
}

/// Finger-emulated drag probe: INPUT_TOUCH down → move → up. Contrasts with
/// the mouse drag above to decide whether the phone-side drag failure is
/// specific to injected SOURCE_MOUSE move sequences.
#[tokio::test]
#[ignore = "live-device probe; run with --ignored"]
async fn live_touch_drag_probe() {
    let run = env_or("OPALDESK_PROBE_RUN", "usb");
    let (host, port) = match run.as_str() {
        "usb" => ("127.0.0.1".to_string(), 19878),
        _ => (env_or("OPALDESK_PROBE_HOST", "192.168.0.106"), 19878),
    };
    let token = load_token(if run == "usb" { "127.0.0.1" } else { &host });
    println!("PROBE touch-drag run={run} host={host}:{port}");

    let transport = connect_probe(&run, &host, port).await;
    let mut events = transport.events();
    transport
        .send_control(hello_frame(&token, transport.udp_local_port()))
        .await
        .expect("HELLO send");
    let Some(_auth) = wait_auth(&mut events).await else {
        panic!("PROBE: no AUTH_RESULT ok within 10 s");
    };

    let resize = encode_control(
        &ControlCommand::ResizeConfig {
            width: 1920,
            height: 1080,
            dpi: 240,
            fps: 6000,
            bitrate_kbps: 12000,
            display_mode: 0,
            rotation: 0,
        },
        0,
    )
    .expect("resize encode")
    .expect("resize maps to a frame");
    transport.send_control(resize).await.expect("resize send");
    let idr = encode_control(&ControlCommand::RequestIdr, 0)
        .expect("idr encode")
        .expect("idr maps to a frame");
    transport.send_control(idr).await.expect("idr send");

    tokio::time::sleep(Duration::from_secs(4)).await;
    println!("PROBE === finger drag: down (600,500) → move → (1200,650) → up ===");

    transport
        .send_control(touch(TouchAction::Down, 1, 600.0, 500.0))
        .await
        .expect("touch down send");
    tokio::time::sleep(Duration::from_millis(150)).await;
    for step in 1..=10u32 {
        let x = 600.0 + step as f32 * 60.0;
        let y = 500.0 + step as f32 * 15.0;
        transport
            .send_control(touch(TouchAction::Move, 1, x, y))
            .await
            .expect("touch move send");
        println!("PROBE touch move step={step} ({x:.0},{y:.0})");
        tokio::time::sleep(Duration::from_millis(90)).await;
    }
    transport
        .send_control(touch(TouchAction::Up, 1, 1200.0, 650.0))
        .await
        .expect("touch up send");
    println!("PROBE touch up done; holding 10 s for observation");

    tokio::time::sleep(Duration::from_secs(10)).await;
    transport.close();
}

// Keep SessionEvent imported only if referenced (silences unused warnings if
// the choreography above never listens for session-level events).
#[allow(unused)]
fn _assert_event_in_scope(_e: SessionEvent) {}
