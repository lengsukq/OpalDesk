//! Shared in-memory mock harness for the opalcast-session integration tests.
//!
//! Everything here is bounded: frames are tiny vectors, decoded frames are
//! 64x48, and counters are atomics — no test allocates more than a few MB.

#![allow(dead_code)]

use std::collections::VecDeque;
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::{Duration, Instant};

use bytes::Bytes;
use opal_contract::{
    frame_type, AudioError, AudioSink, DecodeError, DecodedFrame, FrameTransport, SessionEvent,
    ShmFormat, ShmFrame, TransportError, TransportEvent, TransportStats, UdpOffer, VideoDecoder,
    VideoStreamConfig, WireFrame,
};
use opalcast_protocol::binary_payloads::{
    encode_clipboard_push_text, encode_file_pull_chunk, encode_file_transfer_ack, encode_pong,
    encode_video_config,
};
use opalcast_protocol::json_payloads::{encode_app_list, encode_auth_result, encode_device_state};
pub use opalcast_session::{
    spawn_session, AudioSinkFactory, DecoderFactory, NowUs, PreferredCodec, PresenterFn,
    SessionDeps, SessionHandle, SessionParams, SessionRole, SessionState, SessionTuning,
};
use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver};

/// Standard event-wait timeout.
pub const WAIT: Duration = Duration::from_secs(5);
/// Timeout for the first transport link to appear.
pub const LINK_WAIT: Duration = Duration::from_secs(3);

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

// ============================================================ mock clock

/// Injectable monotonic microsecond clock (atomic, thread-safe).
#[derive(Clone)]
pub struct MockClock {
    us: Arc<AtomicU64>,
}

impl MockClock {
    pub fn new() -> Self {
        Self {
            us: Arc::new(AtomicU64::new(1_000_000_000)),
        }
    }

    pub fn now_us(&self) -> u64 {
        self.us.load(Ordering::SeqCst)
    }

    pub fn advance(&self, us: u64) {
        self.us.fetch_add(us, Ordering::SeqCst);
    }

    pub fn set(&self, us: u64) {
        self.us.store(us, Ordering::SeqCst);
    }

    pub fn fn_handle(&self) -> NowUs {
        let clock = self.clone();
        Arc::new(move || clock.now_us())
    }
}

impl Default for MockClock {
    fn default() -> Self {
        Self::new()
    }
}

// ========================================================= mock transport

struct MockShared {
    events_tx: tokio::sync::mpsc::UnboundedSender<TransportEvent>,
    events_rx: Mutex<Option<UnboundedReceiver<TransportEvent>>>,
    sent: Mutex<Vec<WireFrame>>,
    closed: AtomicBool,
    close_count: AtomicUsize,
    fail_send: AtomicBool,
    udp_offers: Mutex<Vec<UdpOffer>>,
}

/// The [`FrameTransport`] implementation handed to the session.
pub struct MockTransport {
    shared: Arc<MockShared>,
}

impl MockTransport {
    fn new(_udp_port_hint: u16) -> (Self, MockLink) {
        let (events_tx, events_rx) = unbounded_channel();
        let shared = Arc::new(MockShared {
            events_tx,
            events_rx: Mutex::new(Some(events_rx)),
            sent: Mutex::new(Vec::new()),
            closed: AtomicBool::new(false),
            close_count: AtomicUsize::new(0),
            fail_send: AtomicBool::new(false),
            udp_offers: Mutex::new(Vec::new()),
        });
        (
            Self {
                shared: shared.clone(),
            },
            MockLink { shared },
        )
    }

    fn record_udp_offer(&self, offer: &UdpOffer) {
        lock(&self.shared.udp_offers).push(offer.clone());
    }
}

impl FrameTransport for MockTransport {
    fn events(&self) -> tokio::sync::mpsc::UnboundedReceiver<TransportEvent> {
        let mut guard = lock(&self.shared.events_rx);
        guard.take().unwrap_or_else(|| unbounded_channel().1) // already consumed: dummy
    }

    async fn send_control(&self, frame: WireFrame) -> Result<(), TransportError> {
        if self.shared.closed.load(Ordering::SeqCst) {
            return Err(TransportError::Closed);
        }
        if self.shared.fail_send.load(Ordering::SeqCst) {
            return Err(TransportError::Io("mock send failure".to_string()));
        }
        lock(&self.shared.sent).push(frame);
        Ok(())
    }

    fn close(&self) {
        if !self.shared.closed.swap(true, Ordering::SeqCst) {
            self.shared.close_count.fetch_add(1, Ordering::SeqCst);
            let _ = self
                .shared
                .events_tx
                .send(TransportEvent::Closed("closed by mock client".to_string()));
        }
    }

    fn stats(&self) -> TransportStats {
        TransportStats::default()
    }
}

/// Test-side handle for one mock transport: pushes downlink events and
/// inspects the uplink control frames the session sent.
#[derive(Clone)]
pub struct MockLink {
    shared: Arc<MockShared>,
}

impl MockLink {
    pub fn push(&self, event: TransportEvent) {
        let _ = self.shared.events_tx.send(event);
    }

    pub fn push_frame(&self, ty: u8, ts: u64, payload: Vec<u8>) {
        self.push_frame_flags(ty, 0, ts, payload);
    }

    pub fn push_frame_flags(&self, ty: u8, flags: u8, ts: u64, payload: Vec<u8>) {
        self.push(TransportEvent::Frame(WireFrame {
            ty,
            flags,
            timestamp_us: ts,
            payload: Bytes::from(payload),
        }));
    }

    pub fn push_auth_ok(&self, token: &str) {
        self.push_auth_ok_with_offer(token, None);
    }

    pub fn push_auth_ok_with_offer(&self, token: &str, offer: Option<UdpOffer>) {
        // encode_auth_result already emits the leading ok byte.
        let payload = encode_auth_result(&opal_contract::AuthInfo {
            ok: true,
            auth_token: token.to_string(),
            message: "trusted".to_string(),
            device_name: "Pixel Test".to_string(),
            cert_fingerprint: "ab:cd".to_string(),
            permanent: true,
            udp: offer,
        });
        self.push_frame(frame_type::AUTH_RESULT, 0, payload);
    }

    pub fn push_auth_fail(&self, message: &str) {
        let payload = encode_auth_result(&opal_contract::AuthInfo {
            ok: false,
            message: message.to_string(),
            ..opal_contract::AuthInfo::default()
        });
        self.push_frame(frame_type::AUTH_RESULT, 0, payload);
    }

    pub fn push_pong(&self, ping_id: u64) {
        self.push_frame(frame_type::PONG, 0, encode_pong(ping_id));
    }

    pub fn push_udp_active(&self, active: bool) {
        self.push(TransportEvent::UdpActive(active));
    }

    pub fn push_closed(&self, reason: &str) {
        self.push(TransportEvent::Closed(reason.to_string()));
    }

    pub fn push_device_state(&self, ts: u64, width: i32, height: i32) {
        let state = opal_contract::DeviceStateInfo {
            device_name: "Pixel Test".to_string(),
            width,
            height,
            ..opal_contract::DeviceStateInfo::default()
        };
        self.push_frame(frame_type::DEVICE_STATE, ts, encode_device_state(&state));
    }

    pub fn push_app_list(&self, ts: u64) {
        let entry = opal_contract::AppEntry {
            pkg: "com.example.app".to_string(),
            label: "Example".to_string(),
            ..opal_contract::AppEntry::default()
        };
        self.push_frame(frame_type::APP_LIST, ts, encode_app_list(&[entry]));
    }

    pub fn push_file_pull_chunk(&self, ts: u64) {
        let chunk = opal_contract::FileChunk {
            transfer_id: 3,
            flags: opal_contract::file_flag::DATA,
            file_name: "a.txt".to_string(),
            total_size: 2,
            data: vec![1, 2],
        };
        self.push_frame(
            frame_type::FILE_PULL_CHUNK,
            ts,
            encode_file_pull_chunk(&chunk).expect("chunk encodes"),
        );
    }

    pub fn push_clipboard_text(&self, ts: u64, seq: u64, text: &str) {
        self.push_frame(
            frame_type::CLIPBOARD_PUSH,
            ts,
            encode_clipboard_push_text(seq, text),
        );
    }

    pub fn push_file_ack(&self, ts: u64, transfer_id: u32, status: i32) {
        self.push_frame(
            frame_type::FILE_TRANSFER_ACK,
            ts,
            encode_file_transfer_ack(transfer_id, status, "ok"),
        );
    }

    pub fn push_video_config(&self, ts: u64, width: u32, height: u32) {
        let config = VideoStreamConfig {
            codec: opal_contract::VideoCodec::H264,
            width,
            height,
            dpi: 240,
            rotation: 0,
            fps_x100: 6000,
            display_mode: 0,
            csd_annexb: Vec::new(),
        };
        self.push_frame(
            frame_type::VIDEO_CONFIG,
            ts,
            encode_video_config(&config).expect("config encodes"),
        );
    }

    pub fn sent_snapshot(&self) -> Vec<WireFrame> {
        lock(&self.shared.sent).clone()
    }

    pub fn sent_of_type(&self, ty: u8) -> Vec<WireFrame> {
        lock(&self.shared.sent)
            .iter()
            .filter(|frame| frame.ty == ty)
            .cloned()
            .collect()
    }

    pub fn sent_len(&self) -> usize {
        lock(&self.shared.sent).len()
    }

    pub async fn wait_for_sent(
        &self,
        pred: impl Fn(&WireFrame) -> bool,
        timeout: Duration,
    ) -> Option<WireFrame> {
        let deadline = Instant::now() + timeout;
        loop {
            {
                let sent = lock(&self.shared.sent);
                if let Some(frame) = sent.iter().rev().find(|frame| pred(frame)) {
                    return Some(frame.clone());
                }
            }
            if Instant::now() >= deadline {
                return None;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    }

    pub fn is_closed(&self) -> bool {
        self.shared.closed.load(Ordering::SeqCst)
    }

    pub fn close_count(&self) -> usize {
        self.shared.close_count.load(Ordering::SeqCst)
    }

    pub fn set_fail_send(&self, fail: bool) {
        self.shared.fail_send.store(fail, Ordering::SeqCst);
    }

    pub fn udp_offers(&self) -> Vec<UdpOffer> {
        lock(&self.shared.udp_offers).clone()
    }
}

// ========================================================= mock connector

/// One scripted connect outcome.
#[derive(Clone)]
pub enum MockConnectOutcome {
    /// Fresh mock transport bound at `udp_port`.
    Ok { udp_port: u16 },
    /// Immediate connect failure.
    Err(String),
    /// Future that never resolves (simulates a hung handshake).
    Hang,
}

/// Scripted [`opalcast_session::TransportConnector`] for mocks.
pub struct MockConnector {
    script: Mutex<VecDeque<MockConnectOutcome>>,
    default_outcome: MockConnectOutcome,
    calls: AtomicUsize,
    links: Mutex<Vec<MockLink>>,
}

impl MockConnector {
    fn new(default_outcome: MockConnectOutcome, script: Vec<MockConnectOutcome>) -> Arc<Self> {
        Arc::new(Self {
            script: Mutex::new(script.into_iter().collect()),
            default_outcome,
            calls: AtomicUsize::new(0),
            links: Mutex::new(Vec::new()),
        })
    }

    /// Every connect attempt succeeds with a fresh mock transport.
    pub fn always_ok(udp_port: u16) -> Arc<Self> {
        Self::new(MockConnectOutcome::Ok { udp_port }, Vec::new())
    }

    /// `ok_count` successes, then immediate failures forever.
    pub fn ok_then_err(ok_count: usize, udp_port: u16) -> Arc<Self> {
        let script = (0..ok_count)
            .map(|_| MockConnectOutcome::Ok { udp_port })
            .collect();
        Self::new(
            MockConnectOutcome::Err("mock connect refused".to_string()),
            script,
        )
    }

    /// Every connect attempt fails immediately.
    pub fn always_err() -> Arc<Self> {
        Self::new(
            MockConnectOutcome::Err("mock connect refused".to_string()),
            Vec::new(),
        )
    }

    /// Every connect attempt hangs forever.
    pub fn hanging() -> Arc<Self> {
        Self::new(MockConnectOutcome::Hang, Vec::new())
    }

    pub fn calls(&self) -> usize {
        self.calls.load(Ordering::SeqCst)
    }

    pub fn link(&self, index: usize) -> Option<MockLink> {
        lock(&self.links).get(index).cloned()
    }

    pub async fn wait_link(&self, index: usize, timeout: Duration) -> Option<MockLink> {
        assert!(
            wait_until(|| self.link(index).is_some(), timeout).await,
            "connector link {index} never appeared"
        );
        self.link(index)
    }
}

impl opalcast_session::TransportConnector<MockTransport> for MockConnector {
    fn connect(
        &self,
    ) -> Pin<
        Box<
            dyn Future<
                    Output = Result<
                        opalcast_session::TransportStartup<MockTransport>,
                        TransportError,
                    >,
                > + '_,
        >,
    > {
        self.calls.fetch_add(1, Ordering::SeqCst);
        let outcome = {
            let mut script = lock(&self.script);
            script
                .pop_front()
                .unwrap_or_else(|| self.default_outcome.clone())
        };
        Box::pin(async move {
            match outcome {
                MockConnectOutcome::Ok { udp_port } => {
                    let (transport, link) = MockTransport::new(udp_port);
                    lock(&self.links).push(link);
                    Ok(opalcast_session::TransportStartup {
                        transport,
                        udp_local_port: udp_port,
                    })
                }
                MockConnectOutcome::Err(message) => Err(TransportError::Io(message)),
                MockConnectOutcome::Hang => {
                    std::future::pending::<()>().await;
                    unreachable!()
                }
            }
        })
    }

    fn enable_udp(
        &self,
        transport: &MockTransport,
        offer: &UdpOffer,
    ) -> Result<(), TransportError> {
        transport.record_udp_offer(offer);
        Ok(())
    }
}

// ================================================== mock decoder and sink

/// Atomics observed by the tests for one decoder instance.
#[derive(Default)]
pub struct MockDecoderCounters {
    pub configure: AtomicUsize,
    pub decode: AtomicUsize,
    pub flush: AtomicUsize,
    pub fail: AtomicBool,
}

/// [`VideoDecoder`] wrapper sharing its counters with the test.
pub struct SharedMockDecoder {
    counters: Arc<MockDecoderCounters>,
}

impl VideoDecoder for SharedMockDecoder {
    fn configure(&mut self, _cfg: &VideoStreamConfig) -> Result<(), DecodeError> {
        self.counters.configure.fetch_add(1, Ordering::SeqCst);
        Ok(())
    }

    fn decode(
        &mut self,
        _annexb: &[u8],
        _pts_us: u64,
    ) -> Result<Option<DecodedFrame>, DecodeError> {
        self.counters.decode.fetch_add(1, Ordering::SeqCst);
        if self.counters.fail.load(Ordering::SeqCst) {
            return Err(DecodeError::Sw("mock decode failure".to_string()));
        }
        Ok(Some(DecodedFrame::Shm(ShmFrame {
            data: vec![0u8; 64 * 48 * 4],
            width: 64,
            height: 48,
            stride: 64 * 4,
            format: ShmFormat::Argb8888,
        })))
    }

    fn flush(&mut self) {
        self.counters.flush.fetch_add(1, Ordering::SeqCst);
    }

    fn backend_name(&self) -> &'static str {
        "mock"
    }
}

/// Creates a decoder factory whose instances are registered for inspection.
pub fn mock_decoder_factory(registry: Arc<Mutex<Vec<Arc<MockDecoderCounters>>>>) -> DecoderFactory {
    Arc::new(move || {
        let counters = Arc::new(MockDecoderCounters::default());
        lock(&registry).push(counters.clone());
        Box::new(SharedMockDecoder { counters })
    })
}

/// Atomics observed by the tests for one audio sink instance.
#[derive(Default)]
pub struct MockSinkState {
    pub configure_calls: AtomicUsize,
    pub write_calls: AtomicUsize,
    pub flush_calls: AtomicUsize,
}

struct MockSink {
    state: Arc<MockSinkState>,
}

impl AudioSink for MockSink {
    fn configure(&mut self, _sample_rate: u32, _channels: u8) -> Result<(), AudioError> {
        self.state.configure_calls.fetch_add(1, Ordering::SeqCst);
        Ok(())
    }

    fn write_pcm16(&mut self, _interleaved: &[i16]) -> Result<(), AudioError> {
        self.state.write_calls.fetch_add(1, Ordering::SeqCst);
        Ok(())
    }

    fn flush(&mut self) {
        self.state.flush_calls.fetch_add(1, Ordering::SeqCst);
    }
}

/// Creates an audio sink factory whose sinks are registered for inspection.
pub fn mock_sink_factory(registry: Arc<Mutex<Vec<Arc<MockSinkState>>>>) -> AudioSinkFactory {
    Arc::new(move || {
        let state = Arc::new(MockSinkState::default());
        lock(&registry).push(state.clone());
        Ok(Box::new(MockSink { state }) as Box<dyn AudioSink>)
    })
}

// ============================================================== helpers

/// Recorded frame dimensions per presenter call.
pub type PresentedFrames = Arc<Mutex<Vec<(u32, u32)>>>;

/// Presenter that records the dimensions of every presented frame.
pub fn presenter_recorder() -> (PresenterFn, PresentedFrames) {
    let presented: Arc<Mutex<Vec<(u32, u32)>>> = Arc::new(Mutex::new(Vec::new()));
    let presenter: PresenterFn = {
        let presented = presented.clone();
        Arc::new(move |frame: DecodedFrame| match frame {
            DecodedFrame::Shm(shm) => lock(&presented).push((shm.width, shm.height)),
            DecodedFrame::Dmabuf(dmabuf) => lock(&presented).push((dmabuf.width, dmabuf.height)),
        })
    };
    (presenter, presented)
}

/// Session dependencies with mock decoder + mock audio sink factories.
pub fn mock_deps(presenter: PresenterFn) -> SessionDeps {
    SessionDeps {
        presenter,
        decoder_factory: Some(mock_decoder_factory(Arc::new(Mutex::new(Vec::new())))),
        audio_sink_factory: Some(mock_sink_factory(Arc::new(Mutex::new(Vec::new())))),
    }
}

/// Fast timing profile driven by the mock clock (keeps tests sub-second).
pub fn fast_tuning(clock: &MockClock) -> SessionTuning {
    SessionTuning {
        ping_interval: Duration::from_millis(50),
        ping_miss_limit: 1000,
        max_reconnects: 5,
        reconnect_base_delay: Duration::from_millis(10),
        reconnect_max_delay: Duration::from_millis(60),
        connect_timeout: Duration::from_millis(500),
        auth_wait_timeout: Duration::from_secs(5),
        pairing_notice_after: None,
        forward_raw_video: false,
        forward_raw_audio: false,
        audio_queue_frames: 16,
        audio_error_degrade_after: 30,
        // Small budget: mock-link tests never stream files, but the field
        // must stay explicit so a future upload test notices it here.
        file_budget_bytes: 64 * 1024,
        now_us: clock.fn_handle(),
    }
}

/// Desktop params with a fixed client identity for assertions.
pub fn desktop_params() -> SessionParams {
    SessionParams {
        client_id: "test-client".to_string(),
        ..SessionParams::desktop()
    }
}

/// Spawns a session and drives it into the Active state; returns the handle,
/// the (already partially drained) event receiver, and the live mock link.
pub async fn start_active_session(
    params: SessionParams,
    tuning: SessionTuning,
    connector: Arc<MockConnector>,
    deps: SessionDeps,
) -> (SessionHandle, UnboundedReceiver<SessionEvent>, MockLink) {
    let handle = spawn_session(params, connector.clone(), deps, tuning).expect("session spawns");
    let mut events = handle.events().expect("events once");
    let link = connector.wait_link(0, LINK_WAIT).await.expect("first link");
    link.push_auth_ok("T-1");
    let connected = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::Connected(_)),
        WAIT,
    )
    .await
    .expect("Connected event");
    let SessionEvent::Connected(auth) = connected else {
        panic!("expected Connected, got {connected:?}");
    };
    assert_eq!(auth.auth_token, "T-1");
    let role = wait_event(
        &mut events,
        |event| matches!(event, SessionEvent::SessionRole(_)),
        WAIT,
    )
    .await
    .expect("SessionRole event");
    assert!(matches!(role, SessionEvent::SessionRole(_)));
    (handle, events, link)
}

/// Waits for the first item matching `pred`; skips non-matching items.
pub async fn wait_event<T>(
    events: &mut UnboundedReceiver<T>,
    pred: impl Fn(&T) -> bool,
    timeout: Duration,
) -> Option<T> {
    let deadline = Instant::now() + timeout;
    loop {
        match tokio::time::timeout(Duration::from_millis(20), events.recv()).await {
            Ok(Some(event)) => {
                if pred(&event) {
                    return Some(event);
                }
            }
            Ok(None) => return None,
            Err(_) => {}
        }
        if Instant::now() >= deadline {
            return None;
        }
    }
}

/// Polls `pred` until it holds or the timeout elapses.
pub async fn wait_until(pred: impl Fn() -> bool, timeout: Duration) -> bool {
    let deadline = Instant::now() + timeout;
    loop {
        if pred() {
            return true;
        }
        if Instant::now() >= deadline {
            return false;
        }
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
}

/// Silence unused-import warnings for helpers used only in some test files.
pub fn touch() -> (PreferredCodec, SessionRole, SessionState) {
    (
        PreferredCodec::default(),
        SessionRole::Desktop,
        SessionState::Closed,
    )
}
