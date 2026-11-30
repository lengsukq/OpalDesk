//! Shared helpers for the `opalcast-transport` integration tests: a blocking
//! in-process rustls mock daemon, a mock UDP media context with the daemon's
//! punch-listener behaviour, TOFU trust-dir scaffolding, and event-channel
//! await utilities.
#![allow(dead_code)]

use std::collections::VecDeque;
use std::io::{ErrorKind, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use opal_contract::{flag, frame_type, AuthInfo, TransportEvent, UdpOffer, WireFrame};
use opalcast_protocol::json_payloads::encode_auth_result;
use opalcast_protocol::{current_timestamp_us, encode_frame, FrameDecoder};
use opalcast_transport::{
    base64_encode, build_punch_packet, daemon_server_config, is_valid_punch_packet,
};
use tokio::sync::mpsc::UnboundedReceiver;

// ---------------------------------------------------------------------------
// Trust-dir scaffolding
// ---------------------------------------------------------------------------

/// Unique temporary trust directory for one test.
pub fn temp_trust_dir(tag: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "opaldesk-trust-{}-{}-{tag}",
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
        .push(rcgen::DnType::CommonName, "opaldesk-test-daemon");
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
    /// Set of frames decoded from currently buffered plaintext.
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
    /// surface as `Err` with `ErrorKind::WouldBlock`/`TimedOut`.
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
            // rustls read_tls consumes at most 4096 bytes per call (cursor
            // must be drained fully or the remainder is lost) and the
            // deframer buffer only holds one max-size record between
            // process_new_packets calls (must process per iteration).
            let mut cursor: &[u8] = &buf[..n];
            while !cursor.is_empty() {
                let consumed = self
                    .conn
                    .read_tls(&mut cursor)
                    .map_err(|e| std::io::Error::new(ErrorKind::InvalidData, e))?;
                if consumed == 0 {
                    return Err(std::io::Error::new(
                        ErrorKind::InvalidData,
                        "rustls consumed no bytes from a non-empty TLS buffer",
                    ));
                }
                self.conn
                    .process_new_packets()
                    .map_err(|e| std::io::Error::new(ErrorKind::InvalidData, e))?;
            }
        }
    }

    /// Writes one OPD1 frame into the TLS stream.
    pub fn write_frame(&mut self, frame: &WireFrame) -> std::io::Result<()> {
        let bytes = encode_frame(frame)
            .map_err(|e| std::io::Error::new(ErrorKind::InvalidData, format!("{e:?}")))?;
        write_plaintext_fully(&mut self.conn, &mut self.sock, &bytes)
    }

    /// Writes raw plaintext bytes (pre-encoded OPD1 frames) into the TLS
    /// stream as one burst — used to exercise multi-record reads.
    pub fn write_raw_plaintext(&mut self, bytes: &[u8]) -> std::io::Result<()> {
        write_plaintext_fully(&mut self.conn, &mut self.sock, bytes)
    }
}

/// Queues `bytes` as TLS records and flushes every record to the socket
/// (rustls caps the outbound buffer at 64 KiB, so queueing and flushing
/// must be interleaved; see the transport-side twin of this function).
fn write_plaintext_fully(
    conn: &mut rustls::ServerConnection,
    sock: &mut TcpStream,
    bytes: &[u8],
) -> std::io::Result<()> {
    let mut pending: &[u8] = bytes;
    loop {
        let queued = if pending.is_empty() {
            0
        } else {
            let queued = conn.writer().write(pending)?;
            if queued == 0 && !conn.wants_write() {
                return Err(std::io::Error::new(
                    ErrorKind::WriteZero,
                    "rustls accepted no plaintext bytes despite an empty send buffer",
                ));
            }
            queued
        };
        pending = &pending[queued..];
        if conn.wants_write() {
            let sent = conn.write_tls(sock)?;
            if sent == 0 {
                return Err(std::io::Error::new(
                    ErrorKind::WriteZero,
                    "rustls flushed no TLS records despite pending output",
                ));
            }
        }
        if pending.is_empty() && !conn.wants_write() {
            return Ok(());
        }
    }
}

/// One mock daemon instance (accepts exactly one client).
pub struct MockDaemon {
    pub addr: SocketAddr,
    handle: std::thread::JoinHandle<()>,
}

impl MockDaemon {
    /// Waits for the handler thread (panics inside the handler are swallowed
    /// so failure assertions on the client side stay clean).
    pub fn join(self) {
        let _ = self.handle.join();
    }
}

/// Spawns an in-process TLS daemon: accepts one client, completes the rustls
/// handshake, then runs `handler(tls, udp)`.
pub fn spawn_mock_daemon<F>(cert: TestCert, udp: Option<MockUdpCtx>, handler: F) -> MockDaemon
where
    F: FnOnce(&mut ServerTls, Option<&MockUdpCtx>) + Send + 'static,
{
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let handle = std::thread::Builder::new()
        .name("opalcast-mock-daemon".to_string())
        .spawn(move || {
            let (mut stream, _) = match listener.accept() {
                Ok(v) => v,
                Err(_) => return,
            };
            let _ = stream.set_nodelay(true);
            let _ = stream.set_read_timeout(Some(Duration::from_secs(15)));
            let _ = stream.set_write_timeout(Some(Duration::from_secs(15)));
            let config = match daemon_server_config(&cert.cert_der, &cert.key_der) {
                Ok(c) => c,
                Err(_) => return,
            };
            let mut conn = match rustls::ServerConnection::new(Arc::new(config)) {
                Ok(c) => c,
                Err(_) => return,
            };
            // Handshake; a client-side TOFU rejection surfaces here as an
            // error and simply ends the handler.
            let mut rounds = 0;
            while conn.is_handshaking() {
                rounds += 1;
                if rounds > 100 {
                    return;
                }
                if conn.complete_io(&mut stream).is_err() {
                    return;
                }
            }
            let mut tls = ServerTls {
                conn,
                sock: stream,
                decoder: FrameDecoder::new(),
                pending: VecDeque::new(),
            };
            handler(&mut tls, udp.as_ref());
        })
        .unwrap();
    MockDaemon { addr, handle }
}

// ---------------------------------------------------------------------------
// Mock UDP media context (daemon side)
// ---------------------------------------------------------------------------

/// Daemon-side UDP media socket + session parameters (mirrors
/// `OpalCastUdpMediaChannel.create`).
pub struct MockUdpCtx {
    pub socket: UdpSocket,
    pub session_id: u32,
    pub key: [u8; 16],
    pub fec_pct: u8,
    pub media_port: u16,
}

/// Deterministic-ish randomness from the wall clock (unique per test run).
fn nanos() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .subsec_nanos() as u64
}

pub fn make_udp_ctx(fec_pct: u8) -> MockUdpCtx {
    let socket = UdpSocket::bind("127.0.0.1:0").unwrap();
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

/// Daemon-side punch listener: waits for a valid punch packet for the
/// session, replies with the ACK (from the same socket), and returns the
/// client peer address — the behaviour of `punchListenLoop`.
pub fn daemon_punch_handshake(ctx: &MockUdpCtx, timeout: Duration) -> Option<SocketAddr> {
    let deadline = Instant::now() + timeout;
    let mut buf = [0u8; 64];
    let _ = ctx
        .socket
        .set_read_timeout(Some(Duration::from_millis(100)));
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

/// Builds the AUTH_RESULT frame the mock daemon answers with.
pub fn auth_result_frame(ok: bool, udp: Option<UdpOffer>) -> WireFrame {
    let info = AuthInfo {
        ok,
        auth_token: if ok {
            "test-auth-token".to_string()
        } else {
            String::new()
        },
        message: if ok { "authenticated" } else { "rejected" }.to_string(),
        device_name: "opaldesk-test-device".to_string(),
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

/// Builds a desktop-role HELLO frame advertising `udp_media_port`.
pub fn hello_frame(udp_media_port: u16) -> WireFrame {
    let info = opal_contract::HelloInfo {
        client_name: "OpalDeskLinux-Test".to_string(),
        client_id: "opalcast-test-client".to_string(),
        preferred_codec: "h264".to_string(),
        session_role: "desktop".to_string(),
        client_platform: "linux".to_string(),
        udp_media_port,
        udp_fec_pct: 30,
        ..Default::default()
    };
    WireFrame {
        ty: frame_type::HELLO,
        flags: 0,
        timestamp_us: current_timestamp_us(),
        payload: opalcast_protocol::json_payloads::encode_hello(&info).into(),
    }
}

// ---------------------------------------------------------------------------
// Event-channel await utilities
// ---------------------------------------------------------------------------

/// Awaits the next event with a deadline.
pub async fn next_event(rx: &mut UnboundedReceiver<TransportEvent>, secs: u64) -> TransportEvent {
    match tokio::time::timeout(Duration::from_secs(secs), rx.recv()).await {
        Ok(Some(ev)) => ev,
        Ok(None) => panic!("transport event channel closed unexpectedly"),
        Err(_) => panic!("timed out waiting for a transport event"),
    }
}

/// Awaits the first event matching `pred` (others are consumed).
pub async fn wait_for_event(
    rx: &mut UnboundedReceiver<TransportEvent>,
    secs: u64,
    pred: impl Fn(&TransportEvent) -> bool,
) -> TransportEvent {
    let deadline = Instant::now() + Duration::from_secs(secs);
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        assert!(!remaining.is_zero(), "timed out waiting for expected event");
        let ev = match tokio::time::timeout(remaining, rx.recv()).await {
            Ok(Some(ev)) => ev,
            Ok(None) => panic!("transport event channel closed unexpectedly"),
            Err(_) => panic!("timed out waiting for expected event"),
        };
        if pred(&ev) {
            return ev;
        }
    }
}

/// True when `ev` is a frame of the given type.
pub fn is_frame(ev: &TransportEvent, ty: u8) -> bool {
    matches!(ev, TransportEvent::Frame(f) if f.ty == ty)
}

/// `flag::VIDEO_KEYFRAME` re-export for tests.
pub const VIDEO_KEYFRAME: u8 = flag::VIDEO_KEYFRAME;

/// Deterministic byte payload builder for media tests.
pub fn pattern_payload(len: usize, stride: u32) -> Vec<u8> {
    (0..len as u32)
        .map(|i| (i.wrapping_mul(stride)) as u8)
        .collect()
}

/// Unused-bytes placeholder so `Bytes` stays imported where handy.
pub fn empty_payload() -> Bytes {
    Bytes::new()
}

/// Base64-encode a key for `UdpOffer` payloads.
pub fn offer_for(ctx: &MockUdpCtx) -> UdpOffer {
    UdpOffer {
        media_port: ctx.media_port,
        session_id: ctx.session_id,
        key_base64: base64_encode(&ctx.key),
        fec_pct: ctx.fec_pct,
    }
}
