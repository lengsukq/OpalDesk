//! Session parameters, tuning knobs and dependency-injection types.

use std::sync::Arc;
use std::time::Duration;

use opal_contract::{AudioError, AudioSink, DecodedFrame, VideoDecoder};

use opalcast_transport::DEFAULT_FEC_PCT;

/// Monotonic microsecond clock used by the session worker for PING ids,
/// RTT accounting and frame-arrival samples. Injectable so tests can drive
/// the pipeline deterministically.
///
/// The clock domain is entirely local: PING ids and arrival offsets are both
/// produced by (and compared against) this same function, so any monotonic
/// implementation works.
pub type NowUs = Arc<dyn Fn() -> u64 + Send + Sync + 'static>;

/// Presentation callback invoked by the video decode thread with every
/// decoded frame. The integration layer forwards these to
/// `opal_wayland_shell::WindowHandle::present`.
pub type PresenterFn = Arc<dyn Fn(DecodedFrame) + Send + Sync + 'static>;

/// Constructs the [`VideoDecoder`] used by the decode thread (called once per
/// session). `None` in [`SessionDeps`] selects the crate default
/// ([`crate::default_video_decoder_factory`]).
pub type DecoderFactory = Arc<dyn Fn() -> Box<dyn VideoDecoder> + Send + Sync + 'static>;

/// Constructs the [`AudioSink`] used by the audio thread. `None` in
/// [`SessionDeps`] selects the crate default
/// ([`crate::default_audio_sink_factory`]).
pub type AudioSinkFactory =
    Arc<dyn Fn() -> Result<Box<dyn AudioSink>, AudioError> + Send + Sync + 'static>;

/// Session role, mirroring the daemon's HELLO `sessionRole` handling
/// (`RemoteAuthHandshakeHandler.readAndValidateHello`). The Linux client
/// only opens full desktop streams.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionRole {
    /// Full desktop stream (DEX desktop on a dedicated virtual display).
    Desktop,
}

impl SessionRole {
    /// HELLO `sessionRole` wire value.
    pub fn wire_role(&self) -> &'static str {
        "desktop"
    }

    /// Target app package (always `None`: this client opens desktop
    /// streams only).
    pub fn app_package(&self) -> Option<&str> {
        None
    }

    /// Target app activity override (empty string for desktop).
    pub fn app_activity(&self) -> &str {
        ""
    }

    /// Android user id (always 0 for the desktop-only client).
    pub fn app_user_id(&self) -> u32 {
        0
    }
}

/// Preferred video codec requested in HELLO. The daemon treats anything but
/// `"h264"` as its HEVC-capable auto path; `"h264"` is the safe fallback and
/// therefore the default.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum PreferredCodec {
    /// H.264/AVC (universally supported by device encoders).
    #[default]
    H264,
    /// H.265/HEVC (lower bandwidth when the device encoder supports it).
    Hevc,
}

impl PreferredCodec {
    /// HELLO `preferredCodec` wire value.
    pub fn wire_str(&self) -> &'static str {
        match self {
            PreferredCodec::H264 => "h264",
            PreferredCodec::Hevc => "hevc",
        }
    }
}

/// Per-session HELLO parameters and identity.
///
/// [`SessionParams::default`] matches the daemon's documented defaults
/// (1920×1080@240dpi, 60 fps, 12000 kbps, H.264, audio on). The integration
/// layer should set a stable `client_id` (it keys the daemon's trust store).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionParams {
    /// Session role (drives HELLO `sessionRole`; always desktop for this
    /// client).
    pub role: SessionRole,
    /// Human readable client name shown on the device.
    pub client_name: String,
    /// Stable client identity string (daemon trust-store key).
    pub client_id: String,
    /// Preferred video codec (`"h264"` is the safe fallback).
    pub preferred_codec: PreferredCodec,
    /// Requested stream width in pixels.
    pub width: u32,
    /// Requested stream height in pixels.
    pub height: u32,
    /// Requested density in dpi.
    pub dpi: u32,
    /// Requested frame rate in fps (plain units; the daemon clamps it).
    pub fps: u32,
    /// Requested video bitrate in kbit/s.
    pub bitrate_kbps: u32,
    /// Display mode (`0` = DEX desktop, `1` = mirror).
    pub display_mode: u8,
    /// Whether audio streaming is requested.
    pub audio_enabled: bool,
    /// Auth token from a previous pairing (empty on first connect). The
    /// session refreshes this from the handle after every successful AUTH.
    pub auth_token: String,
    /// Pairing PIN code (empty once trusted).
    pub pin_code: String,
    /// Out-of-band transport hint recorded by the daemon (e.g. `"usb"` for
    /// the ADB local-socket path; empty for Wi-Fi/UDP connects).
    pub transport_hint: String,
    /// Requested FEC redundancy percentage for the UDP media path.
    pub udp_fec_pct: u8,
}

impl SessionParams {
    /// Desktop session parameters (the crate default).
    pub fn desktop() -> Self {
        Self::default()
    }

    /// Builds the HELLO JSON model for one connect attempt
    /// (`opal_contract::HelloInfo`, encoded by `opalcast-protocol`).
    pub(crate) fn build_hello(
        &self,
        udp_local_port: u16,
        auth_token: &str,
    ) -> opal_contract::HelloInfo {
        opal_contract::HelloInfo {
            client_name: self.client_name.clone(),
            client_id: self.client_id.clone(),
            preferred_codec: self.preferred_codec.wire_str().to_string(),
            width: self.width,
            height: self.height,
            dpi: self.dpi,
            fps: self.fps,
            bitrate_kbps: self.bitrate_kbps,
            display_mode: self.display_mode,
            audio_enabled: self.audio_enabled,
            auth_token: auth_token.to_string(),
            pin_code: self.pin_code.clone(),
            transport_hint: self.transport_hint.clone(),
            session_role: self.role.wire_role().to_string(),
            app_package: self.role.app_package().unwrap_or("").to_string(),
            app_activity: self.role.app_activity().to_string(),
            client_platform: "linux".to_string(),
            app_user_id: self.role.app_user_id(),
            udp_media_port: udp_local_port,
            udp_fec_pct: self.udp_fec_pct,
        }
    }
}

impl Default for SessionParams {
    fn default() -> Self {
        Self {
            role: SessionRole::Desktop,
            client_name: "OpalDesk Linux".to_string(),
            client_id: default_client_id(),
            preferred_codec: PreferredCodec::H264,
            width: 1920,
            height: 1080,
            dpi: 240,
            fps: 60,
            bitrate_kbps: 12000,
            display_mode: 0,
            audio_enabled: true,
            auth_token: String::new(),
            pin_code: String::new(),
            transport_hint: String::new(),
            udp_fec_pct: DEFAULT_FEC_PCT,
        }
    }
}

/// Fallback client id derived from the process start time and pid.
///
/// Not stable across runs; the integration layer should load a persisted id
/// from its config store instead (the daemon trust store keys on it).
fn default_client_id() -> String {
    use std::collections::hash_map::DefaultHasher;
    use std::hash::{Hash, Hasher};
    use std::time::{SystemTime, UNIX_EPOCH};

    let mut hasher = DefaultHasher::new();
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos()
        .hash(&mut hasher);
    std::process::id().hash(&mut hasher);
    format!("opaldesk-linux-{:016x}", hasher.finish())
}

/// Timing, buffering and routing knobs for one session. Defaults match the
/// task-book recommendations (2 s PING period, 3 missed pings = dead,
/// exponential backoff with at most 5 reconnect attempts).
#[derive(Clone)]
pub struct SessionTuning {
    /// PING probe period. Default 2 s.
    pub ping_interval: Duration,
    /// Consecutive unanswered PINGs that declare the connection dead.
    /// Default 3.
    pub ping_miss_limit: u32,
    /// Maximum consecutive failed connect attempts (including the first
    /// connection) before the session gives up. Default 5.
    pub max_reconnects: u32,
    /// Exponential backoff base delay: `base * 2^failures`. Default 1 s.
    pub reconnect_base_delay: Duration,
    /// Backoff delay cap. Default 16 s.
    pub reconnect_max_delay: Duration,
    /// Single connect attempt timeout (TCP + TLS handshake). Default 10 s.
    pub connect_timeout: Duration,
    /// How long to wait for AUTH_RESULT. Must cover the daemon's on-device
    /// pairing approval window (~60 s + socket slack). Default 90 s.
    pub auth_wait_timeout: Duration,
    /// Emit one proactive [`SessionEvent::PairingRequired`] notice after this
    /// much AUTH silence (the phone is showing its approval dialog while the
    /// connection stays open). `None` disables the notice. Default 5 s.
    pub pairing_notice_after: Option<Duration>,
    /// Also forward every raw video frame as
    /// [`SessionEvent::VideoFrame`] (decoding happens internally regardless).
    /// Default `false` to keep the event streams light.
    pub forward_raw_video: bool,
    /// Also forward every raw AAC frame as [`SessionEvent::AudioFrame`].
    /// Default `false` to keep the event streams light.
    pub forward_raw_audio: bool,
    /// Bounded audio frame queue depth (drop-oldest overflow policy).
    /// Default 32 frames (~0.6 s of AAC frames).
    pub audio_queue_frames: usize,
    /// Consecutive AAC decoder errors before audio degrades to disabled
    /// until the next AUDIO_CONFIG re-creates the pipeline. Default 30.
    pub audio_error_degrade_after: u32,
    /// Capacity of the outbound file-transfer byte budget (see
    /// [`crate::budget`]): the upper bound on upload payload bytes queued in
    /// the command channel but not yet written to the wire. Default
    /// [`DEFAULT_FILE_BUDGET_BYTES`] (32 MiB).
    pub file_budget_bytes: usize,
    /// Monotonic microsecond clock for PING ids, RTT and arrival offsets.
    /// Defaults to the wall-clock-based `current_timestamp_us` from the
    /// protocol crate (consistent within one session).
    pub now_us: NowUs,
}

impl Default for SessionTuning {
    fn default() -> Self {
        Self {
            ping_interval: Duration::from_secs(2),
            ping_miss_limit: 3,
            max_reconnects: 5,
            reconnect_base_delay: Duration::from_secs(1),
            reconnect_max_delay: Duration::from_secs(16),
            connect_timeout: Duration::from_secs(10),
            auth_wait_timeout: Duration::from_secs(90),
            pairing_notice_after: Some(Duration::from_secs(5)),
            forward_raw_video: false,
            forward_raw_audio: false,
            audio_queue_frames: 32,
            audio_error_degrade_after: 30,
            file_budget_bytes: crate::DEFAULT_FILE_BUDGET_BYTES,
            now_us: Arc::new(opalcast_protocol::current_timestamp_us),
        }
    }
}

impl std::fmt::Debug for SessionTuning {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionTuning")
            .field("ping_interval", &self.ping_interval)
            .field("ping_miss_limit", &self.ping_miss_limit)
            .field("max_reconnects", &self.max_reconnects)
            .field("reconnect_base_delay", &self.reconnect_base_delay)
            .field("reconnect_max_delay", &self.reconnect_max_delay)
            .field("connect_timeout", &self.connect_timeout)
            .field("auth_wait_timeout", &self.auth_wait_timeout)
            .field("pairing_notice_after", &self.pairing_notice_after)
            .field("forward_raw_video", &self.forward_raw_video)
            .field("forward_raw_audio", &self.forward_raw_audio)
            .field("audio_queue_frames", &self.audio_queue_frames)
            .field("audio_error_degrade_after", &self.audio_error_degrade_after)
            .field("file_budget_bytes", &self.file_budget_bytes)
            .finish_non_exhaustive()
    }
}

/// Concrete per-session dependencies injected by the integration layer.
pub struct SessionDeps {
    /// Called from the decode thread for every decoded frame.
    pub presenter: PresenterFn,
    /// Video decoder constructor; `None` selects the crate default
    /// (VAAPI-probing decoder with software fallback).
    pub decoder_factory: Option<DecoderFactory>,
    /// Audio sink constructor; `None` selects the crate default (cpal).
    pub audio_sink_factory: Option<AudioSinkFactory>,
}

impl std::fmt::Debug for SessionDeps {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionDeps")
            .field("presenter", &"PresenterFn(...)")
            .field(
                "decoder_factory",
                &self.decoder_factory.as_ref().map(|_| "DecoderFactory(...)"),
            )
            .field(
                "audio_sink_factory",
                &self
                    .audio_sink_factory
                    .as_ref()
                    .map(|_| "AudioSinkFactory(...)"),
            )
            .finish()
    }
}
