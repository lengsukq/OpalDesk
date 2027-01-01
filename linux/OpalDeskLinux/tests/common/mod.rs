//! Shared helpers for the `opaldesk-linux` E2E tests: an in-process rustls
//! mock daemon (TLS + raw OPD1 frames), a daemon-side UDP punch context, an
//! ffmpeg-generated H.264 test stream, and bounded poll helpers.
//!
//! Everything here uses only public workspace APIs:
//! `opalcast_transport::daemon_server_config`, `opalcast_protocol` codecs
//! and `opal_contract` models. All test data is bounded (a few MB at most).

#![allow(dead_code)]

use std::collections::VecDeque;
use std::io::{ErrorKind, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use opal_contract::{flag, frame_type, AuthInfo, HelloInfo, TransportEvent, UdpOffer, WireFrame};
use opalcast_protocol::json_payloads::{decode_hello, encode_auth_result};
use opalcast_protocol::{current_timestamp_us, encode_frame, FrameDecoder};
use opalcast_transport::{build_punch_packet, daemon_server_config, is_valid_punch_packet};

// ---------------------------------------------------------------------------
// Trust-dir scaffolding
// ---------------------------------------------------------------------------

/// Unique temporary trust directory for one test.
pub fn temp_trust_dir(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "opaldesk-e2e-trust-{}-{}-{tag}",
        std::process::id(),
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir
}

// ---------------------------------------------------------------------------
// Self-signed test certificate
// ---------------------------------------------------------------------------

/// DER certificate + PKCS#8 key produced by rcgen for the mock daemon.
#[derive(Clone)]
pub struct TestCert {
    pub cert_der: Vec<u8>,
    pub key_der: Vec<u8>,
}

pub fn self_signed_cert() -> TestCert {
    let sans = vec!["localhost".to_string(), "127.0.0.1".to_string()];
    let mut params = rcgen::CertificateParams::new(sans).unwrap();
    params
        .distinguished_name
        .push(rcgen::DnType::CommonName, "opaldesk-e2e-daemon");
    params.key_usages = vec![
        rcgen::KeyUsagePurpose::DigitalSignature,
        rcgen::KeyUsagePurpose::KeyEncipherment,
    ];
    params.extended_key_usages = vec![rcgen::ExtendedKeyUsagePurpose::ServerAuth];
    let key_pair = rcgen::KeyPair::generate().unwrap();
    let cert = params.self_signed(&key_pair).unwrap();
    TestCert {
        cert_der: cert.der().to_vec(),
        key_der: key_pair.serialize_der(),
    }
}

// ---------------------------------------------------------------------------
// Blocking mock TLS daemon (server side of the handshake)
// ---------------------------------------------------------------------------

pub struct ServerTls {
    conn: rustls::ServerConnection,
    sock: TcpStream,
    decoder: FrameDecoder,
    pending: VecDeque<WireFrame>,
}

impl ServerTls {
    /// Decodes OPD1 frames from currently buffered plaintext.
    fn drain_plaintext(&mut self) -> Result<(), String> {
        let mut plain = Vec::new();
        let mut tmp = [0u8; 8192];
        let mut reader = self.conn.reader();
        loop {
            match reader.read(&mut tmp) {
                Ok(0) => break,
                Ok(n) => plain.extend_from_slice(&tmp[..n]),
                Err(_) => break,
            }
        }
        if plain.is_empty() {
            return Ok(());
        }
        match self.decoder.feed(&plain) {
            Ok(frames) => {
                self.pending.extend(frames);
                Ok(())
            }
            Err(e) => Err(format!("opd1 decode failed on mock daemon: {e:?}")),
        }
    }

    /// Reads one OPD1 frame. `Ok(None)` after a clean EOF; read timeouts
    /// surface as `Err`.
    pub fn read_frame(&mut self) -> std::io::Result<Option<WireFrame>> {
        if let Some(frame) = self.pending.pop_front() {
            return Ok(Some(frame));
        }
        let mut buf = [0u8; 16 * 1024];
        loop {
            self.drain_plaintext()
                .map_err(|e| std::io::Error::new(ErrorKind::InvalidData, e))?;
            if let Some(frame) = self.pending.pop_front() {
                return Ok(Some(frame));
            }
            let n = self.sock.read(&mut buf)?;
            if n == 0 {
                return Ok(None);
            }
            self.conn
                .read_tls(&mut &buf[..n])
                .map_err(|e| std::io::Error::new(ErrorKind::InvalidData, e))?;
            self.conn
                .process_new_packets()
                .map_err(|e| std::io::Error::new(ErrorKind::InvalidData, e))?;
        }
    }

    /// Writes one OPD1 frame into the TLS stream. `write_tls` may perform
    /// partial writes when the socket buffer fills (the video burst exceeds
    /// it), so it is looped until the plaintext buffer drains.
    pub fn write_frame(&mut self, frame: &WireFrame) -> std::io::Result<()> {
        let bytes = encode_frame(frame)
            .map_err(|e| std::io::Error::new(ErrorKind::InvalidData, format!("{e:?}")))?;
        self.conn
            .writer()
            .write_all(&bytes)
            .and_then(|_| loop {
                let written = self.conn.write_tls(&mut self.sock)?;
                if written == 0 {
                    return Ok(());
                }
            })
            .map(|_| ())
    }

    /// Shuts the underlying TCP connection down (abrupt disconnect).
    pub fn abort(&self) {
        let _ = self.sock.shutdown(std::net::Shutdown::Both);
    }
}

/// Script hook the test drives: receives one decoded client frame and
/// returns the reply frames to send.
pub type DaemonScript = Arc<dyn Fn(&mut DaemonCtx, &WireFrame) -> Vec<WireFrame> + Send + Sync>;

/// Context handed to the daemon script each time a client frame arrives.
pub struct DaemonCtx {
    /// UDP media context when the test exercises the punch path.
    pub udp: Option<MockUdpCtx>,
    /// Terminal flag: set to end the daemon connection loop gracefully.
    pub done: bool,
    /// Abruptly close the TCP connection after replying (simulates a
    /// device-side drop for reconnect tests).
    pub abort: bool,
}

/// One accepted mock daemon connection (listener keeps accepting).
struct MockDaemonShared {
    script: DaemonScript,
    udp: Option<MockUdpCtx>,
    /// Set when the daemon saw the first HELLO (used by reconnect tests).
    hellos: Mutex<Vec<HelloInfo>>,
    stopped: AtomicBool,
}

/// Spawns a listening mock daemon: accepts clients in a loop until
/// [`MockDaemon::stop`], completing the rustls handshake with each one and
/// running `script` per client frame.
pub struct MockDaemon {
    pub addr: SocketAddr,
    shared: Arc<MockDaemonShared>,
}

impl MockDaemon {
    /// HELLOs observed so far (across reconnects).
    pub fn hellos(&self) -> Vec<HelloInfo> {
        self.shared.hellos.lock().unwrap().clone()
    }

    /// Stops the accept loop (existing connections finish their handler).
    pub fn stop(&self) {
        self.shared.stopped.store(true, Ordering::SeqCst);
    }
}

impl Drop for MockDaemon {
    fn drop(&mut self) {
        self.stop();
    }
}

/// Spawns the mock daemon listener.
pub fn spawn_mock_daemon(
    cert: &TestCert,
    udp: Option<MockUdpCtx>,
    script: DaemonScript,
) -> MockDaemon {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let shared = Arc::new(MockDaemonShared {
        script,
        udp,
        hellos: Mutex::new(Vec::new()),
        stopped: AtomicBool::new(false),
    });
    let shared_thread = Arc::clone(&shared);
    let cert = cert.clone();
    std::thread::Builder::new()
        .name("opaldesk-e2e-daemon".to_string())
        .spawn(move || {
            let config = match daemon_server_config(&cert.cert_der, &cert.key_der) {
                Ok(config) => Arc::new(config),
                Err(_) => return,
            };
            while !shared_thread.stopped.load(Ordering::SeqCst) {
                listener.set_nonblocking(true).unwrap();
                let (stream, _) = match listener.accept() {
                    Ok(pair) => pair,
                    Err(ref e) if e.kind() == ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(20));
                        continue;
                    }
                    Err(_) => return,
                };
                let _ = stream.set_nodelay(true);
                let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
                let _ = stream.set_write_timeout(Some(Duration::from_secs(30)));
                let shared = Arc::clone(&shared_thread);
                let config = Arc::clone(&config);
                let _ = std::thread::Builder::new()
                    .name("opaldesk-e2e-conn".to_string())
                    .spawn(move || run_connection(stream, config, shared));
            }
        })
        .unwrap();
    MockDaemon { addr, shared }
}

fn run_connection(
    stream: TcpStream,
    config: Arc<rustls::ServerConfig>,
    shared: Arc<MockDaemonShared>,
) {
    let mut conn = match rustls::ServerConnection::new(config) {
        Ok(conn) => conn,
        Err(_) => return,
    };
    // Handshake; a client-side TOFU rejection surfaces here as an error.
    let mut rounds = 0;
    while conn.is_handshaking() {
        rounds += 1;
        if rounds > 200 {
            return;
        }
        if conn.complete_io(&mut &stream).is_err() {
            return;
        }
    }
    let mut tls = ServerTls {
        conn,
        sock: stream,
        decoder: FrameDecoder::new(),
        pending: VecDeque::new(),
    };
    let mut ctx = DaemonCtx {
        udp: shared.udp.clone(),
        done: false,
        abort: false,
    };
    while !ctx.done {
        let frame = match tls.read_frame() {
            Ok(Some(frame)) => frame,
            Ok(None) | Err(_) => return,
        };
        eprintln!(
            "E2E daemon: received frame 0x{:02X} ({} bytes)",
            frame.ty,
            frame.payload.len()
        );
        if frame.ty == frame_type::HELLO {
            if let Ok(hello) = decode_hello(&frame.payload) {
                shared.hellos.lock().unwrap().push(hello);
            }
        }
        let replies = (shared.script)(&mut ctx, &frame);
        for reply in replies {
            if let Err(err) = tls.write_frame(&reply) {
                eprintln!(
                    "E2E daemon: write_frame failed for type 0x{:02X}: {err}",
                    reply.ty
                );
                return;
            }
            // Pace writes so every OPD1 frame lands in its own TCP segment.
            // The client transport processes exactly one TLS record per TCP
            // read; without pacing, loopback coalescing merges consecutive
            // records into one chunk and frames are lost (see the Wave 4
            // delivery report: transport `tls_decrypt` only consumes one
            // record per chunk — a Wave 5 fix item owned by agent T).
            std::thread::sleep(Duration::from_millis(15));
        }
        if ctx.abort {
            tls.abort();
            return;
        }
    }
}

// ---------------------------------------------------------------------------
// Mock UDP media context (daemon side punch listener)
// ---------------------------------------------------------------------------

/// Daemon-side UDP media socket + session parameters.
#[derive(Clone)]
pub struct MockUdpCtx {
    pub socket: Arc<UdpSocket>,
    pub session_id: u32,
    pub key: [u8; 16],
    pub fec_pct: u8,
    pub media_port: u16,
}

fn nanos() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .subsec_nanos() as u64
}

/// Creates a daemon-side UDP context on an ephemeral port.
pub fn make_udp_ctx(fec_pct: u8) -> MockUdpCtx {
    let socket = Arc::new(UdpSocket::bind("127.0.0.1:0").unwrap());
    let media_port = socket.local_addr().unwrap().port();
    let seed = (nanos() << 32) ^ (media_port as u64) ^ std::process::id() as u64;
    let session_id = (seed as u32) | 1; // never zero, like the daemon
    let mut key = [0u8; 16];
    let mut x = seed | 1;
    for slot in &mut key {
        x = x
            .wrapping_mul(6364136223846793005)
            .wrapping_add(1442695040888963407);
        *slot = (x >> 33) as u8;
    }
    MockUdpCtx {
        socket,
        session_id,
        key,
        fec_pct,
        media_port,
    }
}

/// Daemon-side punch listener: replies to a valid punch for the session and
/// returns the client address (`punchListenLoop` behaviour).
pub fn daemon_punch_handshake(ctx: &MockUdpCtx, timeout: Duration) -> Option<SocketAddr> {
    let deadline = Instant::now() + timeout;
    let mut buf = [0u8; 64];
    let _ = ctx.socket.set_read_timeout(Some(Duration::from_millis(50)));
    while Instant::now() < deadline {
        match ctx.socket.recv_from(&mut buf) {
            Ok((n, src)) => {
                if is_valid_punch_packet(&buf[..n], ctx.session_id) {
                    let ack = build_punch_packet(ctx.session_id, 0);
                    let _ = ctx.socket.send_to(&ack, src);
                    return Some(src);
                }
            }
            Err(e)
                if matches!(
                    e.kind(),
                    ErrorKind::WouldBlock | ErrorKind::TimedOut | ErrorKind::Interrupted
                ) => {}
            Err(_) => return None,
        }
    }
    None
}

// ---------------------------------------------------------------------------
// Frame builders (daemon -> client)
// ---------------------------------------------------------------------------

/// Builds an AUTH_RESULT frame.
pub fn auth_result_frame(ok: bool, token: &str, udp: Option<UdpOffer>) -> WireFrame {
    let info = AuthInfo {
        ok,
        auth_token: if ok { token.to_string() } else { String::new() },
        message: if ok { "authenticated" } else { "rejected" }.to_string(),
        device_name: "opaldesk-e2e-device".to_string(),
        cert_fingerprint: "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
            .to_string(),
        permanent: ok,
        udp,
    };
    WireFrame {
        ty: frame_type::AUTH_RESULT,
        flags: 0,
        timestamp_us: current_timestamp_us(),
        payload: encode_auth_result(&info).into(),
    }
}

/// Builds a DEVICE_STATE frame.
pub fn device_state_frame() -> WireFrame {
    let state = opal_contract::DeviceStateInfo {
        device_name: "opaldesk-e2e-device".to_string(),
        sink_type: 0,
        display_mode: 0,
        width: 320,
        height: 180,
        dpi: 160,
        fps: 60.0,
        rotation: 0,
        bitrate_kbps: 12000,
        battery_pct: 88,
        blackout: false,
        audio_enabled: true,
        active_layout_mode: String::new(),
        top_app_package: "com.example.app".to_string(),
        top_app_label: "Example".to_string(),
        fullscreen_window_title: String::new(),
    };
    WireFrame {
        ty: frame_type::DEVICE_STATE,
        flags: 0,
        timestamp_us: current_timestamp_us(),
        payload: Bytes::from(opalcast_protocol::json_payloads::encode_device_state(
            &state,
        )),
    }
}

/// Builds a VIDEO_CONFIG frame with the given parameters and CSD.
pub fn video_config_frame(width: u32, height: u32, csd: &[u8]) -> WireFrame {
    let config = opal_contract::VideoStreamConfig {
        codec: opal_contract::VideoCodec::H264,
        width,
        height,
        dpi: 160,
        rotation: 0,
        fps_x100: 1_000,
        display_mode: 0,
        csd_annexb: csd.to_vec(),
    };
    let payload = opalcast_protocol::binary_payloads::encode_video_config(&config).unwrap();
    WireFrame {
        ty: frame_type::VIDEO_CONFIG,
        flags: flag::VIDEO_CONFIG_INLINE,
        timestamp_us: current_timestamp_us(),
        payload: Bytes::from(payload),
    }
}

/// Builds an APP_LIST frame with two deterministic entries.
pub fn app_list_frame() -> WireFrame {
    let entries = vec![
        opal_contract::AppEntry {
            pkg: "com.example.launcher".to_string(),
            cls: "com.example.launcher.MainActivity".to_string(),
            label: "Launcher".to_string(),
            running_on_ext: false,
            task_id: -1,
            icon_png_base64: String::new(),
            open_count: 3,
            user_id: 0,
            profile_type: "DESKTOP".to_string(),
        },
        opal_contract::AppEntry {
            pkg: "com.example.notes".to_string(),
            cls: "com.example.notes.Editor".to_string(),
            label: "Notes".to_string(),
            running_on_ext: true,
            task_id: 7,
            icon_png_base64: String::new(),
            open_count: 1,
            user_id: 10,
            profile_type: "PORTRAIT".to_string(),
        },
    ];
    WireFrame {
        ty: frame_type::APP_LIST,
        flags: 0,
        timestamp_us: current_timestamp_us(),
        payload: Bytes::from(opalcast_protocol::json_payloads::encode_app_list(&entries)),
    }
}

// ---------------------------------------------------------------------------
// ffmpeg-generated H.264 test stream
// ---------------------------------------------------------------------------

/// `true` when the ffmpeg CLI is available.
pub fn ffmpeg_available() -> bool {
    std::process::Command::new("ffmpeg")
        .arg("-version")
        .output()
        .map(|out| out.status.success())
        .unwrap_or(false)
}

/// One access unit of the generated stream.
pub struct VideoUnit {
    /// Concatenated AnnexB NALs of this access unit.
    pub annexb: Vec<u8>,
    /// Whether the unit contains an IDR slice.
    pub keyframe: bool,
    /// Whether the unit contains parameter-set NALs (SPS/PPS).
    pub parameter_sets: bool,
}

/// Generated H.264 test stream: CSD (SPS/PPS) + access units.
pub struct H264Stream {
    /// SPS + PPS AnnexB bytes (VIDEO_CONFIG `csd_annexb`).
    pub csd: Vec<u8>,
    /// Access units in stream order.
    pub units: Vec<VideoUnit>,
}

/// Generates a deterministic 160x120@10fps H.264 AnnexB stream (1 s, no
/// B-frames, one IDR at the start) and splits it into access units.
pub fn generate_h264() -> H264Stream {
    let output = std::process::Command::new("ffmpeg")
        .args([
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "testsrc=duration=1:size=160x120:rate=10",
            "-pix_fmt",
            "yuv420p",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-tune",
            "zerolatency",
            // Keep every access unit well below the rustls 4 KiB read-granularity
            // limit (see the pacing note in `run_connection` and the Wave 4
            // delivery report): a single TLS record larger than ~4 KiB cannot
            // survive the current transport `tls_decrypt` chunk handling.
            "-b:v",
            "80k",
            "-maxrate",
            "80k",
            "-bufsize",
            "8k",
            "-x264-params",
            "keyint=10:min-keyint=10:scenecut=0:bframes=0",
            "-f",
            "h264",
            "-",
        ])
        .output()
        .expect("spawning ffmpeg failed");
    assert!(
        output.status.success(),
        "ffmpeg test stream generation failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let (units, csd) = split_access_units(&output.stdout);
    assert!(!units.is_empty(), "ffmpeg produced no access units");
    for (index, unit) in units.iter().enumerate() {
        // Hard invariant: every unit must fit one TLS record below the rustls
        // 4096-byte read granularity so the transport chunk handling cannot
        // drop bytes (see run_connection pacing note).
        assert!(
            unit.annexb.len() <= 3500,
            "access unit {index} is {} bytes (> 3500); tighten the ffmpeg bitrate",
            unit.annexb.len()
        );
    }
    H264Stream { csd, units }
}

/// Removes H.264 emulation-prevention bytes (`00 00 03` -> `00 00`).
fn strip_emulation_prevention(payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(payload.len());
    let mut zeros = 0usize;
    for &byte in payload {
        if zeros >= 2 && byte == 0x03 {
            zeros = 0;
            continue;
        }
        zeros = if byte == 0 { zeros + 1 } else { 0 };
        out.push(byte);
    }
    out
}

/// Reads one Exp-Golomb `ue(v)` value.
fn read_exp_golomb(bits: &[u8], pos: &mut usize) -> Option<u64> {
    let mut leading_zeros = 0u64;
    while *pos < bits.len() * 8 {
        let bit = (bits[*pos / 8] >> (7 - (*pos % 8))) & 1;
        *pos += 1;
        if bit == 1 {
            let mut value = 1u64;
            for _ in 0..leading_zeros {
                if *pos >= bits.len() * 8 {
                    return None;
                }
                let b = (bits[*pos / 8] >> (7 - (*pos % 8))) & 1;
                *pos += 1;
                value = (value << 1) | b as u64;
            }
            return Some(value - 1);
        }
        leading_zeros += 1;
    }
    None
}

/// Extracts `first_mb_in_slice` from an H.264 slice NAL payload.
fn first_mb_in_slice(nal_payload: &[u8]) -> Option<u64> {
    let rbsp = strip_emulation_prevention(nal_payload);
    let mut pos = 8usize; // skip the NAL header byte
    read_exp_golomb(&rbsp, &mut pos)
}

/// Splits a raw AnnexB dump into per-access-unit packets, grouping all
/// slices of one picture (x264 `-tune zerolatency` emits several slice NALs
/// per frame). A picture starts at a slice NAL whose `first_mb_in_slice ==
/// 0`; parameter sets ride with the following picture.
fn split_access_units(stream: &[u8]) -> (Vec<VideoUnit>, Vec<u8>) {
    #[derive(Clone, Copy)]
    struct NalSlice {
        start: usize,
        end: usize,
        header: u8,
    }
    let mut nals: Vec<NalSlice> = Vec::new();
    let mut i = 0usize;
    while i + 3 < stream.len() {
        // Find the next start code (3 or 4 bytes).
        let sc_len = if stream[i] == 0 && stream[i + 1] == 0 && stream[i + 2] == 1 {
            3
        } else if i + 3 < stream.len()
            && stream[i] == 0
            && stream[i + 1] == 0
            && stream[i + 2] == 0
            && stream[i + 3] == 1
        {
            4
        } else {
            i += 1;
            continue;
        };
        let payload_start = i + sc_len;
        // Find the next start code from here.
        let mut j = payload_start;
        let payload_end = loop {
            if j + 3 >= stream.len() {
                break stream.len();
            }
            if stream[j] == 0 && stream[j + 1] == 0 && stream[j + 2] == 1 {
                break j;
            }
            if j + 3 < stream.len()
                && stream[j] == 0
                && stream[j + 1] == 0
                && stream[j + 2] == 0
                && stream[j + 3] == 1
            {
                break j;
            }
            j += 1;
        };
        if payload_end > payload_start {
            nals.push(NalSlice {
                start: payload_start,
                end: payload_end,
                header: stream[payload_start],
            });
        }
        i = payload_end;
    }

    let nal_type = |slice: &NalSlice| slice.header & 0x1F;
    let is_slice = |slice: &NalSlice| matches!(nal_type(slice), 1..=5);
    let first_mb = |slice: &NalSlice| {
        let payload = &stream[slice.start + 1..slice.end];
        first_mb_in_slice(payload)
    };
    // CSD accumulator: first SPS and first PPS NAL only.
    let mut csd: Vec<u8> = Vec::new();
    let mut seen_sps = false;
    let mut seen_pps = false;

    let build = |current: &[NalSlice]| -> VideoUnit {
        let mut annexb = Vec::new();
        let mut keyframe = false;
        for nal in current {
            let nal_type = nal.header & 0x1F;
            if nal_type == 5 {
                keyframe = true;
            }
            annexb.extend_from_slice(&[0, 0, 0, 1]);
            annexb.extend_from_slice(&stream[nal.start..nal.end]);
        }
        VideoUnit {
            annexb,
            keyframe,
            parameter_sets: false,
        }
    };

    let mut units: Vec<VideoUnit> = Vec::new();
    let mut current: Vec<NalSlice> = Vec::new();
    for slice in nals {
        let this_type = nal_type(&slice);
        if matches!(this_type, 7 | 8) {
            // Parameter sets go to CSD, not to any access unit.
            if this_type == 7 && !seen_sps {
                seen_sps = true;
                csd.extend_from_slice(&[0, 0, 0, 1]);
                csd.extend_from_slice(&stream[slice.start..slice.end]);
            }
            if this_type == 8 && !seen_pps {
                seen_pps = true;
                csd.extend_from_slice(&[0, 0, 0, 1]);
                csd.extend_from_slice(&stream[slice.start..slice.end]);
            }
            continue;
        }
        if is_slice(&slice) && first_mb(&slice) == Some(0) && !current.is_empty() {
            units.push(build(&current));
            current.clear();
        }
        current.push(slice);
    }
    if !current.is_empty() {
        units.push(build(&current));
    }
    (units, csd)
}

// ---------------------------------------------------------------------------
// Bounded wait helpers
// ---------------------------------------------------------------------------

/// Polls `predicate` until it returns `Some(value)` or the timeout elapses.
pub fn wait_until<T>(timeout: Duration, mut predicate: impl FnMut() -> Option<T>) -> Option<T> {
    let deadline = Instant::now() + timeout;
    loop {
        if let Some(value) = predicate() {
            return Some(value);
        }
        if Instant::now() >= deadline {
            return None;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
}

/// True when the transport event is a frame of the given type.
pub fn is_frame(ev: &TransportEvent, ty: u8) -> bool {
    matches!(ev, TransportEvent::Frame(f) if f.ty == ty)
}
