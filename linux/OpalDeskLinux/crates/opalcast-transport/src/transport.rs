//! The [`FrameTransport`] implementation: a raw OPD1 stream inside rustls TLS
//! (TOFU-verified) plus an optional UDP OPU1 media upgrade with transparent
//! TCP fallback, mirroring the daemon's Wi-Fi direct path.
//!
//! # Lifecycle
//!
//! 1. [`OpalcastTransport::connect`] performs DNS resolution, TCP connect,
//!    TLS handshake (TOFU certificate check) and binds the optional UDP media
//!    socket. The UDP socket must exist **before** HELLO so the session layer
//!    can advertise [`OpalcastTransport::udp_local_port`] in
//!    `HelloInfo::udp_media_port`.
//! 2. The session layer exchanges OPD1 frames via
//!    [`FrameTransport::send_control`] (uplink, always TLS) and the
//!    [`TransportEvent`] channel from [`FrameTransport::events`] (downlink).
//! 3. After a successful AUTH carrying a `UdpOffer`, the session layer calls
//!    [`OpalcastTransport::enable_udp`], which starts the punch/relay task.
//!    Punch success / failure is reported asynchronously as
//!    `TransportEvent::UdpActive(true/false)`; a 1.5 s punch timeout counts
//!    one `tcp_fallbacks` step and the transport keeps serving frames over
//!    TCP (media frames never flow through both paths: the daemon switches
//!    per frame, so no de-duplication is needed client-side).
//! 4. [`FrameTransport::close`] (or dropping the handle) shuts down the TCP
//!    connection, the UDP task and emits a final `TransportEvent::Closed`.
//!
//! # Threading model
//!
//! Three dedicated threads bridge the blocking rustls connection into the
//! async contract without holding locks across socket I/O:
//!
//! - the reader thread performs blocking raw socket reads and only takes the
//!   connection mutex for CPU-bound TLS decryption,
//! - the writer thread drains the control channel and performs the (small)
//!   TLS record writes under the same mutex,
//! - the UDP task owns the punch/relay loop and its reassembler.

use std::io::{ErrorKind, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpStream, ToSocketAddrs, UdpSocket};
use std::os::fd::AsRawFd;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use opal_contract::{
    FrameTransport, TransportError, TransportEvent, TransportStats, UdpOffer, WireFrame,
};
use opalcast_protocol::{encode_frame, FrameDecoder};
use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver, UnboundedSender};

use crate::media::{
    base64_decode_key, build_punch_packet, is_valid_punch_packet, MediaReassembler,
    DEFAULT_PUNCH_TIMEOUT_MS,
};
use crate::tls::{build_client_config, parse_server_name};
use crate::trust::TrustStore;

/// Worker generation staleness: incomplete FEC generations older than this
/// are dropped and counted as `fec_failed` (shards are never retransmitted).
const GENERATION_STALE_MS: u64 = 1_000;
/// Punch keepalive interval while the UDP media path is active (keeps the
/// NAT mapping and the daemon's `peerAddress`/`lastPunchMs` fresh).
const PUNCH_KEEPALIVE: Duration = Duration::from_secs(1);
/// UDP receive poll interval (also bounds punch-phase scheduling).
const UDP_POLL: Duration = Duration::from_millis(100);

/// Configuration for [`OpalcastTransport::connect`].
#[derive(Debug, Clone)]
pub struct TransportConfig {
    /// Device host (IP literal or DNS name).
    pub host: String,
    /// OpalCast TLS port (contract [`DEFAULT_CAST_PORT`]: 19878).
    ///
    /// [`DEFAULT_CAST_PORT`]: opal_contract::DEFAULT_CAST_PORT
    pub port: u16,
    /// TOFU trust directory (default on Linux:
    /// `~/.local/share/opaldesk/trust/`).
    pub trust_dir: PathBuf,
    /// Bind the local UDP media socket at connect time so HELLO can
    /// advertise its port. `false` = never use UDP.
    pub enable_udp: bool,
    /// TCP connect + TLS handshake timeout.
    pub connect_timeout: Duration,
    /// Wrap the OPD1 stream in rustls (TOFU trust store). Default `true`
    /// (the Wi-Fi direct path). `false` = **plain** OPD1 over raw TCP —
    /// the USB/ADB path: `adb forward tcp:<port>
    /// localabstract:opaldesk_stream` exposes the daemon's
    /// `localabstract:opaldesk_stream` `LocalServerSocket`, which speaks
    /// bare OPD1 without TLS (same wire as the web client's
    /// `ws://127.0.0.1:<port>/ws` plaintext mode).
    pub tls: bool,
}

impl TransportConfig {
    /// Creates a config with `enable_udp = true` and a 10 s connect timeout
    /// (the daemon's handshake timeout).
    pub fn new(host: impl Into<String>, port: u16, trust_dir: impl Into<PathBuf>) -> Self {
        Self {
            host: host.into(),
            port,
            trust_dir: trust_dir.into(),
            enable_udp: true,
            connect_timeout: Duration::from_secs(10),
            tls: true,
        }
    }
}

enum ControlMsg {
    Frame(WireFrame),
    Shutdown,
}

/// Atomic counters backing [`TransportStats`].
#[derive(Default)]
struct Stats {
    udp_active: AtomicBool,
    frames_rx: AtomicU64,
    fec_recovered: AtomicU64,
    fec_failed: AtomicU64,
    tcp_fallbacks: AtomicU64,
}

impl Stats {
    fn snapshot(&self) -> TransportStats {
        TransportStats {
            udp_active: self.udp_active.load(Ordering::SeqCst),
            frames_rx: self.frames_rx.load(Ordering::Relaxed),
            fec_recovered: self.fec_recovered.load(Ordering::Relaxed),
            fec_failed: self.fec_failed.load(Ordering::Relaxed),
            tcp_fallbacks: self.tcp_fallbacks.load(Ordering::Relaxed),
        }
    }
}

/// The OPD1 wire carrier: rustls TLS (Wi-Fi direct, TOFU) or plain TCP
/// (USB/ADB forward). Both carry raw OPD1 frames; only the framing layer
/// differs. The UDP punch/relay task is independent of this choice.
#[allow(clippy::large_enum_variant)]
enum WireConn {
    /// rustls client connection (handshake complete).
    Tls(rustls::ClientConnection),
    /// Raw TCP passthrough (no TLS).
    Plain,
}

impl WireConn {
    /// Turns one TCP chunk into plaintext (multi-record safe for TLS;
    /// identity for plain).
    fn decrypt_chunk(&mut self, chunk: &[u8]) -> Result<Vec<u8>, std::io::Error> {
        match self {
            WireConn::Tls(conn) => tls_decrypt(conn, chunk),
            WireConn::Plain => Ok(chunk.to_vec()),
        }
    }

    /// Queues and fully flushes an uplink payload (TLS record loop; plain
    /// `write_all`).
    fn write_chunk(
        &mut self,
        sock: &mut dyn std::io::Write,
        bytes: &[u8],
    ) -> Result<(), std::io::Error> {
        match self {
            WireConn::Tls(conn) => write_plaintext_fully(conn, sock, bytes),
            WireConn::Plain => sock.write_all(bytes),
        }
    }
}

struct Inner {
    host: String,
    events_tx: UnboundedSender<TransportEvent>,
    events_rx: Mutex<Option<UnboundedReceiver<TransportEvent>>>,
    control_tx: mpsc::Sender<ControlMsg>,
    /// One of the TCP socket dups; `shutdown(Both)` unblocks every thread.
    tcp_sock: Arc<TcpStream>,
    udp_socket: Option<Arc<UdpSocket>>,
    udp_local_port: u16,
    udp_running: Arc<AtomicBool>,
    closed: Arc<AtomicBool>,
    closed_event: Arc<AtomicBool>,
    stats: Arc<Stats>,
}

/// OpalCast client transport: TLS (TOFU) OPD1 channel + optional UDP media.
///
/// Implements the frozen [`FrameTransport`] contract. Not `Clone`: the single
/// handle owns the connection, and dropping it closes the transport.
pub struct OpalcastTransport {
    inner: Arc<Inner>,
}

impl std::fmt::Debug for OpalcastTransport {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("OpalcastTransport")
            .field("host", &self.inner.host)
            .field("udp_local_port", &self.inner.udp_local_port)
            .field(
                "udp_running",
                &self.inner.udp_running.load(Ordering::SeqCst),
            )
            .field("closed", &self.inner.closed.load(Ordering::SeqCst))
            .field("stats", &self.inner.stats.snapshot())
            .finish()
    }
}

impl OpalcastTransport {
    /// Connects to the device: resolves `host`, performs the TCP connect and
    /// the rustls TLS handshake (TOFU verification happens inside the
    /// verifier), binds the optional UDP socket, and starts the I/O threads.
    ///
    /// Must be called from within a tokio runtime (the connect work runs on
    /// `spawn_blocking`).
    pub async fn connect(config: TransportConfig) -> Result<Self, TransportError> {
        tokio::task::spawn_blocking(move || Self::connect_blocking(config))
            .await
            .map_err(|e| TransportError::Io(format!("connect task panicked: {e}")))?
    }

    /// Blocking variant of [`OpalcastTransport::connect`] (also the
    /// implementation body; exposed for non-async embedders and tests).
    pub fn connect_blocking(config: TransportConfig) -> Result<Self, TransportError> {
        // TOFU trust store is a TLS-only concern; plain (USB) mode skips it
        // entirely (no trust-dir I/O, no fingerprint check).
        let store = config
            .tls
            .then(|| TrustStore::open(&config.trust_dir).map(Arc::new))
            .transpose()?;

        let addrs: Vec<SocketAddr> = (config.host.as_str(), config.port)
            .to_socket_addrs()
            .map_err(|e| {
                TransportError::Io(format!(
                    "resolve {}:{} failed: {e}",
                    config.host, config.port
                ))
            })?
            .collect();
        if addrs.is_empty() {
            return Err(TransportError::Io(format!(
                "no addresses for {}",
                config.host
            )));
        }
        let mut stream: Option<TcpStream> = None;
        let mut last_err = TransportError::Io("no address connected".to_string());
        for addr in addrs {
            match TcpStream::connect_timeout(&addr, config.connect_timeout) {
                Ok(s) => {
                    stream = Some(s);
                    break;
                }
                Err(e) => last_err = TransportError::Io(format!("connect {addr} failed: {e}")),
            }
        }
        let mut stream = match stream {
            Some(s) => s,
            None => return Err(last_err),
        };
        stream
            .set_nodelay(true)
            .map_err(|e| TransportError::Io(format!("set_nodelay failed: {e}")))?;
        stream
            .set_read_timeout(Some(config.connect_timeout))
            .map_err(|e| TransportError::Io(format!("set read timeout failed: {e}")))?;
        stream
            .set_write_timeout(Some(config.connect_timeout))
            .map_err(|e| TransportError::Io(format!("set write timeout failed: {e}")))?;

        // TLS handshake; the TOFU trust check runs inside the verifier.
        // Plain mode connects directly — the daemon's USB LocalServerSocket
        // speaks bare OPD1 (the OPD1 magic doubles as the plaintext marker,
        // same as the web client's `ws://…/ws` path).
        let conn = if config.tls {
            let server_name = parse_server_name(&config.host)?;
            let client_config = build_client_config(
                store
                    .as_ref()
                    .expect("tls mode requires a trust store")
                    .clone(),
                TrustStore::sanitize_host(&config.host),
            )?;
            let mut tls = rustls::ClientConnection::new(Arc::new(client_config), server_name)
                .map_err(|e| TransportError::Tls(format!("client connection setup failed: {e}")))?;
            let mut sock = stream;
            let mut rounds = 0u32;
            while tls.is_handshaking() {
                rounds += 1;
                if rounds > 100 {
                    return Err(TransportError::Tls(
                        "TLS handshake did not complete".to_string(),
                    ));
                }
                tls.complete_io(&mut sock)
                    .map_err(|e| TransportError::Tls(format!("TLS handshake failed: {e}")))?;
            }
            stream = sock;
            WireConn::Tls(tls)
        } else {
            WireConn::Plain
        };
        let sock = stream;

        // Split the socket: the reader blocks forever (close() wakes it via
        // shutdown), the writer gets a 10 s send timeout.
        let reader_sock = sock
            .try_clone()
            .map_err(|e| TransportError::Io(format!("socket dup failed: {e}")))?;
        let writer_sock = Arc::new(
            sock.try_clone()
                .map_err(|e| TransportError::Io(format!("socket dup failed: {e}")))?,
        );
        writer_sock
            .set_write_timeout(Some(Duration::from_secs(10)))
            .map_err(|e| TransportError::Io(format!("set write timeout failed: {e}")))?;
        reader_sock
            .set_read_timeout(None)
            .map_err(|e| TransportError::Io(format!("clear read timeout failed: {e}")))?;
        drop(sock);

        // UDP media socket, bound before HELLO so the session layer can
        // advertise its port.
        let (udp_socket, udp_local_port) = if config.enable_udp {
            match UdpSocket::bind("0.0.0.0:0") {
                Ok(s) => {
                    try_set_dscp_ef(&s);
                    let _ = s.set_read_timeout(Some(UDP_POLL));
                    let port = s.local_addr().map(|a| a.port()).unwrap_or(0);
                    (Some(Arc::new(s)), port)
                }
                Err(e) => {
                    log_event(
                        "WARN",
                        &format!("UDP media socket bind failed ({e}); UDP disabled"),
                    );
                    (None, 0)
                }
            }
        } else {
            (None, 0)
        };

        let (events_tx, events_rx) = unbounded_channel::<TransportEvent>();
        let (control_tx, control_rx) = mpsc::channel::<ControlMsg>();
        let conn = Arc::new(Mutex::new(conn));
        let stats = Arc::new(Stats::default());
        let closed = Arc::new(AtomicBool::new(false));
        let closed_event = Arc::new(AtomicBool::new(false));
        let udp_running = Arc::new(AtomicBool::new(false));

        let reader = TcpReader {
            sock: reader_sock,
            conn: conn.clone(),
            events_tx: events_tx.clone(),
            stats: stats.clone(),
            closed: closed.clone(),
            closed_event: closed_event.clone(),
        };
        std::thread::Builder::new()
            .name("opalcast-tcp-read".to_string())
            .spawn(move || reader.run())
            .map_err(|e| TransportError::Io(format!("spawn reader thread failed: {e}")))?;

        let writer = TcpWriter {
            sock: writer_sock.clone(),
            conn,
            control_rx,
            events_tx: events_tx.clone(),
            closed: closed.clone(),
            closed_event: closed_event.clone(),
        };
        std::thread::Builder::new()
            .name("opalcast-tcp-write".to_string())
            .spawn(move || writer.run())
            .map_err(|e| TransportError::Io(format!("spawn writer thread failed: {e}")))?;

        log_event(
            "CONNECTED",
            &format!(
                "host={}:{} udp_local_port={udp_local_port}",
                config.host, config.port
            ),
        );

        Ok(Self {
            inner: Arc::new(Inner {
                host: config.host,
                events_tx,
                events_rx: Mutex::new(Some(events_rx)),
                control_tx,
                tcp_sock: writer_sock,
                udp_socket,
                udp_local_port,
                udp_running,
                closed,
                closed_event,
                stats,
            }),
        })
    }

    /// Local UDP media port bound at connect time; `0` when UDP is disabled
    /// (advertise this in `HelloInfo::udp_media_port`).
    pub fn udp_local_port(&self) -> u16 {
        self.inner.udp_local_port
    }

    /// Starts the UDP punch/relay task with the offer from `AUTH_RESULT`.
    ///
    /// - Idempotent while the task is running.
    /// - The result is asynchronous: `TransportEvent::UdpActive(true)` on
    ///   success, `UdpActive(false)` + `stats().tcp_fallbacks += 1` when no
    ///   punch ACK arrives within [`DEFAULT_PUNCH_TIMEOUT_MS`]. Media frames
    ///   keep flowing over TCP in the meantime.
    /// - The AES key is decoded from `UdpOffer::key_base64` and must be 16
    ///   bytes (AES-128).
    pub fn enable_udp(&self, offer: &UdpOffer) -> Result<(), TransportError> {
        if self.inner.closed.load(Ordering::SeqCst) {
            return Err(TransportError::Closed);
        }
        let Some(socket) = self.inner.udp_socket.clone() else {
            return Err(TransportError::Protocol(
                "UDP media socket not bound (TransportConfig::enable_udp = false or bind failed)"
                    .to_string(),
            ));
        };
        if self.inner.udp_running.swap(true, Ordering::SeqCst) {
            return Ok(());
        }
        let Some(aes_key) = base64_decode_key(&offer.key_base64) else {
            self.inner.udp_running.store(false, Ordering::SeqCst);
            return Err(TransportError::Protocol(
                "UdpOffer.key_base64 is not a 16-byte AES-128 key".to_string(),
            ));
        };
        let task = UdpTask {
            socket,
            host: self.inner.host.clone(),
            media_port: offer.media_port,
            session_id: offer.session_id,
            aes_key,
            events_tx: self.inner.events_tx.clone(),
            stats: self.inner.stats.clone(),
            closed: self.inner.closed.clone(),
            udp_running: self.inner.udp_running.clone(),
        };
        std::thread::Builder::new()
            .name("opalcast-udp-punch".to_string())
            .spawn(move || task.run())
            .map(|_| ())
            .map_err(|e| {
                self.inner.udp_running.store(false, Ordering::SeqCst);
                TransportError::Io(format!("spawn UDP punch thread failed: {e}"))
            })
    }

    /// `true` while the punch/relay task is running (punching or relaying).
    pub fn udp_task_running(&self) -> bool {
        self.inner.udp_running.load(Ordering::SeqCst)
    }

    fn close_internal(&self) {
        if self.inner.closed.swap(true, Ordering::SeqCst) {
            return;
        }
        let _ = self.inner.control_tx.send(ControlMsg::Shutdown);
        // Wakes the blocked reader (and any blocked write).
        let _ = self.inner.tcp_sock.shutdown(Shutdown::Both);
        if !self.inner.closed_event.swap(true, Ordering::SeqCst) {
            log_event("CLOSED", "closed by client");
            let _ = self
                .inner
                .events_tx
                .send(TransportEvent::Closed("closed by client".to_string()));
        }
    }
}

impl Drop for OpalcastTransport {
    fn drop(&mut self) {
        self.close_internal();
    }
}

impl FrameTransport for OpalcastTransport {
    fn events(&self) -> UnboundedReceiver<TransportEvent> {
        self.inner
            .events_rx
            .lock()
            .expect("events receiver lock poisoned")
            .take()
            .unwrap_or_else(|| {
                // A second call would split the event stream, so it gets an
                // already-closed receiver instead.
                let (tx, rx) = unbounded_channel::<TransportEvent>();
                drop(tx);
                rx
            })
    }

    async fn send_control(&self, frame: WireFrame) -> Result<(), TransportError> {
        if self.inner.closed.load(Ordering::SeqCst) {
            return Err(TransportError::Closed);
        }
        self.inner
            .control_tx
            .send(ControlMsg::Frame(frame))
            .map_err(|_| TransportError::Closed)
    }

    fn close(&self) {
        self.close_internal();
    }

    fn stats(&self) -> TransportStats {
        self.inner.stats.snapshot()
    }
}

/// Drain helper: TLS-decrypt a raw socket chunk and return the plaintext
/// bytes.
///
/// Two rustls constraints shape this loop:
///
/// 1. `read_tls` consumes at most `READ_SIZE` (4096) bytes of the source per
///    call and leaves the rest in the cursor — any byte we do not hand to
///    rustls is dropped, so the cursor MUST be drained in a loop (chunks are
///    routinely larger than 4 KiB on TCP; single-shot reads silently lost
///    everything past the first deframer read and desynchronised the OPD1
///    stream).
/// 2. The deframer buffer only holds up to `MAX_WIRE_SIZE` (~16.4 KiB) of
///    ciphertext between `process_new_packets` calls ("message buffer full"
///    otherwise), and the received-plaintext buffer is bounded too, so
///    `process_new_packets` + plaintext drain must run after EVERY
///    `read_tls`, not once at the end.
///
/// Incomplete TLS records stay buffered inside rustls across iterations, so
/// mid-record chunk boundaries are lossless.
fn tls_decrypt(
    conn: &mut rustls::ClientConnection,
    chunk: &[u8],
) -> Result<Vec<u8>, std::io::Error> {
    let mut cursor: &[u8] = chunk;
    let mut plain = Vec::new();
    let mut tmp = [0u8; 8192];
    while !cursor.is_empty() {
        let consumed = conn.read_tls(&mut cursor)?;
        if consumed == 0 {
            // Progress guard: a non-empty cursor with zero consumption would
            // spin forever (never happens for an in-memory slice read).
            return Err(std::io::Error::new(
                ErrorKind::InvalidData,
                "rustls consumed no bytes from a non-empty TLS buffer",
            ));
        }
        conn.process_new_packets()
            .map_err(|e| std::io::Error::new(ErrorKind::InvalidData, e))?;
        let mut reader = conn.reader();
        loop {
            match reader.read(&mut tmp) {
                Ok(0) => break,
                Ok(n) => plain.extend_from_slice(&tmp[..n]),
                Err(_) => break,
            }
        }
    }
    Ok(plain)
}

fn is_transient_io(kind: ErrorKind) -> bool {
    kind == ErrorKind::WouldBlock || kind == ErrorKind::Interrupted || kind == ErrorKind::TimedOut
}

fn log_event(tag: &str, msg: &str) {
    eprintln!("OPALDESK_LINUX_TRANSPORT_{tag} {msg}");
}

/// Field diagnostics gate: `OPALDESK_LINUX_TRANSPORT_UDP_DEBUG=1` (or
/// `true`/`yes`) enables per-datagram rejection dumps, per-media-header
/// dumps, periodic UDP path summaries and periodic TCP frame-type counts.
/// Off by default; zero cost when disabled.
fn transport_debug_enabled() -> bool {
    static DEBUG: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *DEBUG.get_or_init(|| {
        std::env::var("OPALDESK_LINUX_TRANSPORT_UDP_DEBUG")
            .map(|v| {
                let v = v.to_ascii_lowercase();
                v == "1" || v == "true" || v == "yes"
            })
            .unwrap_or(false)
    })
}

fn hex_prefix(data: &[u8], max: usize) -> String {
    let take = data.len().min(max);
    data[..take]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect::<Vec<_>>()
        .join("")
}

/// Externally derivable rejection reason for one UDP datagram (complements
/// the internal [`MediaReassembler`] counters, which the summary line
/// reports separately).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum UdpReject {
    TooShort,
    BadMagic,
    SessionMismatch,
    Punch,
    UnknownMediaType,
    TruncatedShard,
    NoDataShards,
}

impl UdpReject {
    fn name(self) -> &'static str {
        match self {
            UdpReject::TooShort => "too_short",
            UdpReject::BadMagic => "bad_magic",
            UdpReject::SessionMismatch => "session_mismatch",
            UdpReject::Punch => "punch",
            UdpReject::UnknownMediaType => "unknown_media_type",
            UdpReject::TruncatedShard => "truncated_shard",
            UdpReject::NoDataShards => "no_data_shards",
        }
    }
}

/// Classifies a datagram the same way `MediaReassembler::accept` does before
/// its internal bookkeeping, purely from the wire bytes.
fn classify_udp_reject(datagram: &[u8], session_id: u32) -> Option<UdpReject> {
    if datagram.len() < crate::media::OPU1_HEADER_SIZE {
        return Some(UdpReject::TooShort);
    }
    let magic = u32::from_be_bytes([datagram[0], datagram[1], datagram[2], datagram[3]]);
    if magic != crate::media::OPU1_MAGIC {
        return Some(UdpReject::BadMagic);
    }
    let sid = u32::from_be_bytes([datagram[4], datagram[5], datagram[6], datagram[7]]);
    if sid != session_id {
        return Some(UdpReject::SessionMismatch);
    }
    let media_type = datagram[12];
    if media_type == crate::media::MEDIA_TYPE_PUNCH {
        return Some(UdpReject::Punch);
    }
    if media_type != crate::media::MEDIA_TYPE_VIDEO && media_type != crate::media::MEDIA_TYPE_AUDIO
    {
        return Some(UdpReject::UnknownMediaType);
    }
    let shard_size = u16::from_be_bytes([datagram[17], datagram[18]]) as usize;
    if datagram.len() < crate::media::OPU1_HEADER_SIZE + shard_size {
        return Some(UdpReject::TruncatedShard);
    }
    if datagram[15] == 0 {
        return Some(UdpReject::NoDataShards);
    }
    None
}

/// Field diagnostic state for the UDP task (owned by the run loop).
struct UdpDebug {
    started: Instant,
    last_report: Instant,
    datagrams_rx: u64,
    punch_rx: u64,
    shards_pending: u64,
    frames_out: u64,
    video_frames_out: u64,
    audio_frames_out: u64,
    decode_errs: u64,
    rej: [u64; 7],
    logged_rejects: usize,
    logged_media: usize,
}

const MAX_DEBUG_DUMP: usize = 32;
const MAX_MEDIA_HEADER_DUMP: usize = 8;

impl UdpDebug {
    fn new() -> Self {
        let now = Instant::now();
        Self {
            started: now,
            last_report: now,
            datagrams_rx: 0,
            punch_rx: 0,
            shards_pending: 0,
            frames_out: 0,
            video_frames_out: 0,
            audio_frames_out: 0,
            decode_errs: 0,
            rej: [0; 7],
            logged_rejects: 0,
            logged_media: 0,
        }
    }

    fn names() -> [&'static str; 7] {
        [
            "too_short",
            "bad_magic",
            "session",
            "punch",
            "media_type",
            "trunc",
            "nodata",
        ]
    }

    fn note_datagram(&mut self, datagram: &[u8], src: SocketAddr, session_id: u32) {
        self.datagrams_rx += 1;
        if let Some(reason) = classify_udp_reject(datagram, session_id) {
            let idx = match reason {
                UdpReject::TooShort => 0,
                UdpReject::BadMagic => 1,
                UdpReject::SessionMismatch => 2,
                UdpReject::Punch => 3,
                UdpReject::UnknownMediaType => 4,
                UdpReject::TruncatedShard => 5,
                UdpReject::NoDataShards => 6,
            };
            self.rej[idx] += 1;
            if reason == UdpReject::Punch {
                self.punch_rx += 1;
            }
            if self.logged_rejects < MAX_DEBUG_DUMP {
                self.logged_rejects += 1;
                log_event(
                    "UDP_DEBUG",
                    &format!(
                        "reject#{} src={src} len={} reason={} hex={}",
                        self.logged_rejects,
                        datagram.len(),
                        reason.name(),
                        hex_prefix(datagram, 40)
                    ),
                );
            }
            return;
        }
        self.shards_pending += 1;
        if self.logged_media < MAX_MEDIA_HEADER_DUMP {
            self.logged_media += 1;
            log_event(
                "UDP_DEBUG",
                &format!(
                    "media#{} src={src} len={} hdr(session={:08x} seq={} type=0x{:02x} flags=0x{:02x} idx={} d={} p={} size={} res={})",
                    self.logged_media,
                    datagram.len(),
                    u32::from_be_bytes([datagram[4], datagram[5], datagram[6], datagram[7]]),
                    u32::from_be_bytes([datagram[8], datagram[9], datagram[10], datagram[11]]),
                    datagram[12],
                    datagram[13],
                    datagram[14],
                    datagram[15],
                    datagram[16],
                    u16::from_be_bytes([datagram[17], datagram[18]]),
                    datagram[19],
                ),
            );
        }
    }

    fn maybe_report(
        &mut self,
        reassembler: &MediaReassembler,
        guard: &DeliveryGuard,
        stats: &Stats,
        force: bool,
    ) {
        if !transport_debug_enabled() {
            return;
        }
        let now = Instant::now();
        if !force && now.duration_since(self.last_report) < Duration::from_secs(2) {
            return;
        }
        self.last_report = now;
        let internal = reassembler.internal_rejection_counts();
        let snap = stats.snapshot();
        log_event(
            "UDP_DEBUG",
            &format!(
                "t={:.1}s rx={} punch_rx={} shards_pending={} frames_out={} (video={} audio={}) fec_recovered={} fec_failed={} pend_gen={} stale_delivered={} (streak={}) internal[retired={} geo={} overload={} bad_idx={}] rej[{}] decode_err={}",
                self.started.elapsed().as_secs_f32(),
                self.datagrams_rx,
                self.punch_rx,
                self.shards_pending,
                snap.frames_rx,
                self.video_frames_out,
                self.audio_frames_out,
                snap.fec_recovered,
                snap.fec_failed,
                reassembler.pending_generations(),
                guard.stale_delivered(),
                guard.stale_streak(),
                internal[0],
                internal[1],
                internal[2],
                internal[3],
                Self::names()
                    .iter()
                    .zip(self.rej)
                    .map(|(n, v)| format!("{n}={v}"))
                    .collect::<Vec<_>>()
                    .join(" "),
                self.decode_errs,
            ),
        );
    }
}

struct TcpReader {
    sock: TcpStream,
    conn: Arc<Mutex<WireConn>>,
    events_tx: UnboundedSender<TransportEvent>,
    stats: Arc<Stats>,
    closed: Arc<AtomicBool>,
    closed_event: Arc<AtomicBool>,
}

/// Field diagnostic state for the TCP reader (frame types received on the
/// control channel; rides the same debug env gate as the UDP diagnostics).
struct TcpDebug {
    started: Instant,
    last_report: Instant,
    frames: u64,
    by_type: Vec<(u8, u64)>,
    logged_first: usize,
}

const MAX_TCP_FIRST_DUMP: usize = 16;

impl TcpDebug {
    fn new() -> Self {
        let now = Instant::now();
        Self {
            started: now,
            last_report: now,
            frames: 0,
            by_type: Vec::new(),
            logged_first: 0,
        }
    }

    fn note_frame(&mut self, frame: &WireFrame) {
        self.frames += 1;
        match self.by_type.iter_mut().find(|(ty, _)| *ty == frame.ty) {
            Some((_, count)) => *count += 1,
            None => self.by_type.push((frame.ty, 1)),
        }
        if self.logged_first < MAX_TCP_FIRST_DUMP {
            self.logged_first += 1;
            log_event(
                "TCP_DEBUG",
                &format!(
                    "frame#{} type=0x{:02x} flags=0x{:02x} len={} ts={}",
                    self.logged_first,
                    frame.ty,
                    frame.flags,
                    frame.payload.len(),
                    frame.timestamp_us
                ),
            );
        }
        let now = Instant::now();
        if now.duration_since(self.last_report) >= Duration::from_secs(2) {
            self.last_report = now;
            let types = self
                .by_type
                .iter()
                .map(|(ty, c)| format!("{ty:02x}:{c}"))
                .collect::<Vec<_>>()
                .join(",");
            log_event(
                "TCP_DEBUG",
                &format!(
                    "t={:.1}s frames={} types{{{}}}",
                    self.started.elapsed().as_secs_f32(),
                    self.frames,
                    types
                ),
            );
        }
    }
}

impl TcpReader {
    fn emit_closed(&self, reason: String) {
        if !self.closed_event.swap(true, Ordering::SeqCst) {
            log_event("CLOSED", &reason);
            let _ = self.events_tx.send(TransportEvent::Closed(reason));
        }
    }

    fn run(mut self) {
        let mut decoder = FrameDecoder::new();
        let mut buf = [0u8; 16 * 1024];
        let mut dbg = TcpDebug::new();
        loop {
            if self.closed.load(Ordering::SeqCst) {
                self.emit_closed("closed by client".to_string());
                return;
            }
            let n = match self.sock.read(&mut buf) {
                Ok(0) => {
                    self.emit_closed("connection closed by server".to_string());
                    return;
                }
                Ok(n) => n,
                Err(e) if is_transient_io(e.kind()) => continue,
                Err(e) => {
                    self.emit_closed(format!("tcp read failed: {e}"));
                    return;
                }
            };
            let plain = {
                let mut conn = self
                    .conn
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                match conn.decrypt_chunk(&buf[..n]) {
                    Ok(p) => p,
                    Err(e) => {
                        drop(conn);
                        self.emit_closed(format!("stream read error: {e}"));
                        return;
                    }
                }
            };
            match decoder.feed(&plain) {
                Ok(frames) => {
                    for frame in frames {
                        if transport_debug_enabled() {
                            dbg.note_frame(&frame);
                        }
                        self.stats.frames_rx.fetch_add(1, Ordering::Relaxed);
                        let _ = self.events_tx.send(TransportEvent::Frame(frame));
                    }
                }
                Err(e) => {
                    self.emit_closed(format!("opd1 protocol error: {e:?}"));
                    return;
                }
            }
        }
    }
}

struct TcpWriter {
    sock: Arc<TcpStream>,
    conn: Arc<Mutex<WireConn>>,
    control_rx: mpsc::Receiver<ControlMsg>,
    events_tx: UnboundedSender<TransportEvent>,
    closed: Arc<AtomicBool>,
    closed_event: Arc<AtomicBool>,
}

impl TcpWriter {
    fn emit_closed(&self, reason: String) {
        if !self.closed_event.swap(true, Ordering::SeqCst) {
            log_event("CLOSED", &reason);
            let _ = self.events_tx.send(TransportEvent::Closed(reason));
        }
    }

    fn run(self) {
        while let Ok(msg) = self.control_rx.recv() {
            let ControlMsg::Frame(frame) = msg else {
                return; // Shutdown
            };
            if self.closed.load(Ordering::SeqCst) {
                return;
            }
            let bytes = match encode_frame(&frame) {
                Ok(b) => b,
                Err(e) => {
                    self.emit_closed(format!("uplink encode failed: {e:?}"));
                    return;
                }
            };
            let mut sock_ref = &*self.sock;
            let write_result = {
                let mut conn = self
                    .conn
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                conn.write_chunk(&mut sock_ref, &bytes)
            };
            match write_result {
                Ok(()) => {}
                Err(e) => {
                    if is_transient_io(e.kind()) {
                        self.emit_closed("tcp write timeout".to_string());
                    } else {
                        self.emit_closed(format!("tcp write failed: {e}"));
                    }
                    return;
                }
            }
        }
        self.emit_closed("control channel disconnected".to_string());
    }
}

/// Queues `bytes` as TLS records and flushes every record to the socket.
///
/// rustls caps its outbound buffer at 64 KiB (`DEFAULT_BUFFER_LIMIT`):
/// once full, [`rustls::ConnectionCommon::writer`]'s `write` returns
/// `Ok(0)` (so `write_all` fails with `WriteZero`) and `write_tls` may
/// flush fewer bytes than are pending. Queueing and flushing must
/// therefore be interleaved in a loop until the plaintext is fully
/// consumed and `wants_write()` clears. Uplink frames larger than 64 KiB
/// (e.g. 512 KiB file-transfer chunks) rely on this.
fn write_plaintext_fully(
    conn: &mut rustls::ClientConnection,
    sock: &mut dyn Write,
    bytes: &[u8],
) -> std::io::Result<()> {
    let mut pending: &[u8] = bytes;
    loop {
        let queued = if pending.is_empty() {
            0
        } else {
            let queued = conn.writer().write(pending)?;
            // `Ok(0)` is legal only when the outbound buffer is at its
            // limit (then `wants_write()` is true and the flush below
            // drains it). Anything else is a no-progress deadlock.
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

/// Per-media-type delivery monotonic guard for the UDP task (design doc
/// `LINUX_DISPLAY_FIT_ROTATION_DDD.md` §4.7 C2).
///
/// Upstream daemon v1.0.26 split the UDP frame-seq counter per media type,
/// so a generation that lost shards can complete *after* its successor was
/// already delivered (the [`MediaReassembler`] retires per
/// `(media_type, seq)` but does not know the delivery order). Feeding such
/// a late frame into the session layer's FIFO audio slot would play stale
/// audio out of order — the Android receiver applies the same
/// `lastDeliveredAudioSeq` guard. Frames with `seq <= last_delivered` for
/// their media type are dropped at the delivery point, counted in
/// [`DeliveryGuard::stale_delivered`], and logged with first-drop-only
/// throttling (a streak summary is logged once delivery resumes).
struct DeliveryGuard {
    /// Last delivered frame seq per media type (slot 0 = video, 1 = audio).
    last_delivered: [Option<u32>; 2],
    stale_delivered: u64,
    /// Consecutive stale drops since the last admitted frame (log throttle).
    stale_streak: u32,
}

impl DeliveryGuard {
    fn new() -> Self {
        Self {
            last_delivered: [None; 2],
            stale_delivered: 0,
            stale_streak: 0,
        }
    }

    fn slot(media_type: u8) -> usize {
        usize::from(media_type == crate::media::MEDIA_TYPE_AUDIO)
    }

    /// Total stale frames dropped at the delivery point so far.
    fn stale_delivered(&self) -> u64 {
        self.stale_delivered
    }

    /// Consecutive stale drops since the last admitted frame.
    fn stale_streak(&self) -> u32 {
        self.stale_streak
    }

    /// Admits one reassembled frame at the delivery point: `true` = deliver
    /// to the event channel, `false` = stale (seq not ahead of the last
    /// delivered seq for its media type), drop it. Unknown media types are
    /// admitted untouched (they cannot come out of [`MediaReassembler`]).
    fn admit(&mut self, media_type: u8, frame_seq: u32) -> bool {
        if media_type != crate::media::MEDIA_TYPE_VIDEO
            && media_type != crate::media::MEDIA_TYPE_AUDIO
        {
            return true;
        }
        let slot = Self::slot(media_type);
        if matches!(self.last_delivered[slot], Some(last) if frame_seq <= last) {
            self.stale_delivered += 1;
            let first_of_streak = self.stale_streak == 0;
            self.stale_streak = self.stale_streak.saturating_add(1);
            if first_of_streak {
                log_event(
                    "WARN",
                    &format!(
                        "stale media frame dropped at delivery (media_type=0x{media_type:02x} seq={frame_seq}); further consecutive drops are only counted"
                    ),
                );
            }
            return false;
        }
        self.last_delivered[slot] = Some(frame_seq);
        if self.stale_streak != 0 {
            log_event(
                "WARN",
                &format!(
                    "media delivery resumed after {} consecutive stale frame(s); {} dropped in total",
                    self.stale_streak, self.stale_delivered
                ),
            );
            self.stale_streak = 0;
        }
        true
    }
}

struct UdpTask {
    socket: Arc<UdpSocket>,
    host: String,
    media_port: u16,
    session_id: u32,
    aes_key: [u8; 16],
    events_tx: UnboundedSender<TransportEvent>,
    stats: Arc<Stats>,
    closed: Arc<AtomicBool>,
    udp_running: Arc<AtomicBool>,
}

impl UdpTask {
    fn elapsed_ms(&self, t0: Instant) -> u64 {
        t0.elapsed().as_millis() as u64
    }

    fn finish(&self) {
        self.udp_running.store(false, Ordering::SeqCst);
    }

    /// Gives up on UDP: bumps `tcp_fallbacks`, reports `UdpActive(false)`.
    fn fallback(&self, reason: String) {
        self.stats.tcp_fallbacks.fetch_add(1, Ordering::Relaxed);
        self.stats.udp_active.store(false, Ordering::SeqCst);
        let _ = self.events_tx.send(TransportEvent::UdpActive(false));
        log_event("UDP_FALLBACK", &reason);
        self.finish();
    }

    fn handle_media(
        &self,
        dbg: &mut UdpDebug,
        guard: &mut DeliveryGuard,
        reassembler: &mut MediaReassembler,
        datagram: &[u8],
        src: SocketAddr,
        now_ms: u64,
    ) {
        if transport_debug_enabled() {
            dbg.note_datagram(datagram, src, self.session_id);
        }
        match reassembler.accept(datagram, now_ms) {
            Ok(Some(reassembled)) => {
                // C2: per-media-type seq monotonic guard at the delivery
                // point — a late-completing generation must not reach the
                // session layer's FIFO slots after its successor.
                if !guard.admit(reassembled.media_type, reassembled.frame_seq) {
                    return;
                }
                self.stats.frames_rx.fetch_add(1, Ordering::Relaxed);
                if reassembled.fec_recovered {
                    self.stats.fec_recovered.fetch_add(1, Ordering::Relaxed);
                }
                dbg.frames_out += 1;
                match reassembled.media_type {
                    crate::media::MEDIA_TYPE_VIDEO => dbg.video_frames_out += 1,
                    crate::media::MEDIA_TYPE_AUDIO => dbg.audio_frames_out += 1,
                    _ => {}
                }
                let _ = self
                    .events_tx
                    .send(TransportEvent::Frame(reassembled.frame));
            }
            Ok(None) => {}
            Err(e) => {
                dbg.decode_errs += 1;
                log_event("WARN", &format!("dropping corrupt media generation: {e:?}"));
            }
        }
    }

    fn run(self) {
        let t0 = Instant::now();
        let mut reassembler = MediaReassembler::new(self.session_id, self.aes_key);
        let mut delivery_guard = DeliveryGuard::new();
        let mut punch_seq: u32 = 0;
        let mut buf = vec![0u8; 2048];
        let mut dbg = UdpDebug::new();

        let target: SocketAddr = match (self.host.as_str(), self.media_port).to_socket_addrs() {
            Ok(mut addrs) => match addrs.next() {
                Some(addr) => addr,
                None => {
                    self.fallback(format!(
                        "session={:08x} cannot resolve {}:{}; media stays on TCP",
                        self.session_id, self.host, self.media_port
                    ));
                    return;
                }
            },
            Err(e) => {
                self.fallback(format!(
                    "session={:08x} cannot resolve {}:{} ({e}); media stays on TCP",
                    self.session_id, self.host, self.media_port
                ));
                return;
            }
        };

        // Phase 1: NAT punch (send punch packets until an ACK arrives).
        let deadline = Instant::now() + Duration::from_millis(DEFAULT_PUNCH_TIMEOUT_MS);
        let mut peer: Option<SocketAddr> = None;
        while Instant::now() < deadline {
            if self.closed.load(Ordering::SeqCst) {
                self.finish();
                return;
            }
            let _ = self
                .socket
                .send_to(&build_punch_packet(self.session_id, punch_seq), target);
            punch_seq = punch_seq.wrapping_add(1);
            match self.socket.recv_from(&mut buf) {
                Ok((n, src)) => {
                    if is_valid_punch_packet(&buf[..n], self.session_id) {
                        peer = Some(src);
                        break;
                    }
                    self.handle_media(
                        &mut dbg,
                        &mut delivery_guard,
                        &mut reassembler,
                        &buf[..n],
                        src,
                        self.elapsed_ms(t0),
                    );
                    dbg.maybe_report(&reassembler, &delivery_guard, &self.stats, false);
                }
                Err(e) if is_transient_io(e.kind()) => {}
                Err(e) => {
                    if self.closed.load(Ordering::SeqCst) {
                        self.finish();
                        return;
                    }
                    log_event("WARN", &format!("udp punch recv error: {e}"));
                }
            }
        }
        dbg.maybe_report(&reassembler, &delivery_guard, &self.stats, true);
        let Some(mut peer) = peer else {
            self.fallback(format!(
                "session={:08x} no punch ACK within {} ms; media stays on TCP",
                self.session_id, DEFAULT_PUNCH_TIMEOUT_MS
            ));
            return;
        };
        self.stats.udp_active.store(true, Ordering::SeqCst);
        let _ = self.events_tx.send(TransportEvent::UdpActive(true));
        log_event(
            "UDP_PUNCH_OK",
            &format!("session={:08x} peer={peer}", self.session_id),
        );

        // Phase 2: media relay with periodic punch keepalive.
        let mut next_keepalive = Instant::now() + PUNCH_KEEPALIVE;
        loop {
            if self.closed.load(Ordering::SeqCst) {
                self.finish();
                return;
            }
            let now = Instant::now();
            if now >= next_keepalive {
                let _ = self
                    .socket
                    .send_to(&build_punch_packet(self.session_id, punch_seq), peer);
                punch_seq = punch_seq.wrapping_add(1);
                next_keepalive = now + PUNCH_KEEPALIVE;
            }
            let now_ms = self.elapsed_ms(t0);
            let expired = reassembler.expire_before(now_ms, GENERATION_STALE_MS);
            if expired > 0 {
                self.stats
                    .fec_failed
                    .fetch_add(expired as u64, Ordering::Relaxed);
            }
            match self.socket.recv_from(&mut buf) {
                Ok((n, src)) => {
                    if is_valid_punch_packet(&buf[..n], self.session_id) {
                        if src != peer {
                            log_event("UDP_PEER_CHANGED", &format!("old={peer} new={src}"));
                            peer = src;
                        }
                        continue;
                    }
                    self.handle_media(
                        &mut dbg,
                        &mut delivery_guard,
                        &mut reassembler,
                        &buf[..n],
                        src,
                        now_ms,
                    );
                    dbg.maybe_report(&reassembler, &delivery_guard, &self.stats, false);
                }
                Err(e) if is_transient_io(e.kind()) => {}
                Err(e) => {
                    if self.closed.load(Ordering::SeqCst) {
                        self.finish();
                        return;
                    }
                    log_event("WARN", &format!("udp media recv error: {e}"));
                }
            }
        }
    }
}

/// Best-effort DSCP EF (`0xB8`) marking on the UDP media socket via
/// `setsockopt(IP_TOS)`; failure is ignored exactly like the daemon's
/// `setTrafficClass` call. Linux-only; other platforms skip the call.
#[cfg(target_os = "linux")]
fn try_set_dscp_ef(socket: &UdpSocket) {
    extern "C" {
        fn setsockopt(
            fd: i32,
            level: i32,
            optname: i32,
            optval: *const std::ffi::c_void,
            optlen: u32,
        ) -> i32;
    }
    const IPPROTO_IP: i32 = 0;
    const IP_TOS: i32 = 1;
    /// DSCP EF shifted into the TOS byte (0x2E << 2), ECN bits zeroed.
    const DSCP_EF_TOS: u32 = 0xB8;
    let tos = DSCP_EF_TOS;
    // Safety: `socket.as_raw_fd()` is a valid open fd for the lifetime of the
    // call, and we pass a correctly-sized `u32` for the `IP_TOS` option.
    let rc = unsafe {
        setsockopt(
            socket.as_raw_fd(),
            IPPROTO_IP,
            IP_TOS,
            std::ptr::addr_of!(tos).cast(),
            std::mem::size_of::<u32>() as u32,
        )
    };
    if rc != 0 {
        log_event("WARN", "DSCP EF marking not applied (ignored)");
    }
}

#[cfg(not(target_os = "linux"))]
fn try_set_dscp_ef(_socket: &UdpSocket) {}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::media::{build_frame_packets, build_punch_packet, MEDIA_TYPE_VIDEO};

    #[test]
    fn classify_udp_reject_matches_accept_semantics() {
        let session = 0x0FBB_7381u32;
        let key = [7u8; 16];
        let pkt =
            build_frame_packets(session, 1, MEDIA_TYPE_VIDEO, 0, 0, &[b'x'; 60], &key, 0).unwrap();
        assert_eq!(classify_udp_reject(&pkt[0], session), None, "valid shard");
        assert_eq!(
            classify_udp_reject(&pkt[0], 0x1234),
            Some(UdpReject::SessionMismatch)
        );
        assert_eq!(
            classify_udp_reject(&pkt[0][..25], session),
            Some(UdpReject::TruncatedShard)
        );
        assert_eq!(
            classify_udp_reject(&build_punch_packet(session, 0), session),
            Some(UdpReject::Punch)
        );
        assert_eq!(classify_udp_reject(b"", session), Some(UdpReject::TooShort));
        assert_eq!(
            classify_udp_reject(b"garbage-not-a-real-opu1-packet", session),
            Some(UdpReject::BadMagic)
        );
    }

    /// C2 table: the delivery guard must be monotonic **per media type** —
    /// video/audio seq spaces are independent since upstream v1.0.26 split
    /// the counters, and `seq <= last_delivered` drops (including exact
    /// duplicates) while any newer seq is admitted.
    #[test]
    fn delivery_guard_is_monotonic_per_media_type() {
        use crate::media::MEDIA_TYPE_AUDIO;
        let mut g = DeliveryGuard::new();
        // (media_type, seq, expected admit)
        let steps: [(u8, u32, bool); 11] = [
            (MEDIA_TYPE_VIDEO, 1, true),
            (MEDIA_TYPE_VIDEO, 2, true),
            (MEDIA_TYPE_VIDEO, 2, false), // duplicate of the delivered seq
            (MEDIA_TYPE_VIDEO, 1, false), // stale
            (MEDIA_TYPE_AUDIO, 1, true),  // independent seq space
            (MEDIA_TYPE_AUDIO, 0, false),
            (MEDIA_TYPE_VIDEO, 3, true),
            (MEDIA_TYPE_AUDIO, 7, true),
            (MEDIA_TYPE_AUDIO, 3, false),
            (MEDIA_TYPE_VIDEO, 2, false), // far stale
            (0x11, 0, true),              // unknown types pass through
        ];
        let mut dropped = 0u64;
        for (ty, seq, admit) in steps {
            assert_eq!(g.admit(ty, seq), admit, "media_type=0x{ty:02x} seq={seq}");
            if !admit {
                dropped += 1;
            }
            assert_eq!(g.stale_delivered(), dropped, "stale counter drift");
        }
    }

    /// C2 throttle state: consecutive stale drops extend one streak (only
    /// the first is logged, by construction in `admit`); an admitted frame
    /// closes the streak while the total stale counter keeps growing.
    #[test]
    fn delivery_guard_throttle_state_tracks_streaks() {
        use crate::media::MEDIA_TYPE_VIDEO;
        let mut g = DeliveryGuard::new();
        assert!(g.admit(MEDIA_TYPE_VIDEO, 10));
        for _ in 0..5 {
            assert!(!g.admit(MEDIA_TYPE_VIDEO, 10), "duplicate must drop");
        }
        assert_eq!(g.stale_streak(), 5, "one open streak of 5 drops");
        assert_eq!(g.stale_delivered(), 5);
        assert!(g.admit(MEDIA_TYPE_VIDEO, 11), "newer seq admitted");
        assert_eq!(g.stale_streak(), 0, "admission closes the streak");
        assert_eq!(g.stale_delivered(), 5, "total keeps growing");
        // A new streak starts; its first drop is logged once more.
        assert!(!g.admit(MEDIA_TYPE_VIDEO, 11));
        assert_eq!(g.stale_streak(), 1);
        assert_eq!(g.stale_delivered(), 6);
    }
}
