//! OpalDesk Linux client — frozen interface contract.
//!
//! This crate is the single source of truth for every type, trait, and
//! constant shared across the `linux/OpalDeskLinux` workspace. It is
//! implemented verbatim from `docs/LINUX_AGENT_TASK_SPLIT.md` §3 and frozen
//! at the end of Wave 0 (§1.4 of the same document); after that point any
//! change is executed by the scheduler only and broadcast to all affected
//! agents.
//!
//! Ownership map:
//!
//! - `opalcast-protocol` (P) encodes/decodes the §3.1 wire container and the
//!   §3.2 data models against the daemon's OpalCast v1.3 byte layout.
//! - `opalcast-transport` (T) implements the §3.4 [`FrameTransport`] trait.
//! - `opal-video` (V) implements the §3.5 [`VideoDecoder`] trait.
//! - `opal-audio` (A) implements the §3.6 [`AudioSink`] trait.
//! - `opalcast-session` (S) orchestrates §3.3 [`SessionEvent`] /
//!   [`ControlCommand`] flows on top of T/V/A.
//! - the `opaldesk-linux` binary (E) consumes every crate above.
//!
//! Dependency policy: `bytes` (+ `std`) only, plus `tokio` with the minimal
//! `sync` feature because the authoritative [`FrameTransport`] signature
//! references `tokio::sync::mpsc::UnboundedReceiver`.

#![forbid(unsafe_code)]
#![deny(missing_docs)]

// ===== 3.1 Wire-format container (encoding/decoding lives in opalcast-protocol) =====

/// One OPD1 protocol frame exchanged with the OpalDesk daemon.
///
/// The 18-byte wire header (magic `OPD1`, type, flags, big-endian length,
/// big-endian timestamp) is encoded and decoded by `opalcast-protocol`; this
/// struct is the decoded in-memory representation. The payload is kept as
/// [`bytes::Bytes`] so consumers can slice it without copying.
#[derive(Debug, Clone, PartialEq)]
pub struct WireFrame {
    /// OPD1 frame type; one of the [`frame_type`] constants.
    pub ty: u8,
    /// Frame flags; one or more of the [`flag`] constants.
    pub flags: u8,
    /// Sender-side timestamp in microseconds (basis of latency accounting).
    pub timestamp_us: u64,
    /// Frame body: UTF-8 JSON, a binary payload, or AnnexB media data,
    /// depending on [`WireFrame::ty`].
    pub payload: bytes::Bytes,
}

/// OPD1 frame type constants used by the Linux client.
///
/// Constants in `0x20..` are client-to-device (uplink) commands; the rest
/// are device-to-client (downlink) events.
pub mod frame_type {
    /// Video stream configuration (device to client, binary).
    pub const VIDEO_CONFIG: u8 = 0x01;
    /// Encoded video frame (device to client, AnnexB H.264/HEVC).
    pub const VIDEO_FRAME: u8 = 0x02;
    /// Audio stream configuration (device to client, binary).
    pub const AUDIO_CONFIG: u8 = 0x03;
    /// Encoded audio frame (device to client, AAC-LC).
    pub const AUDIO_FRAME: u8 = 0x04;
    /// Whole-device state snapshot (device to client, JSON).
    pub const DEVICE_STATE: u8 = 0x10;
    /// Clipboard push from the device (device to client).
    pub const CLIPBOARD_PUSH: u8 = 0x11;
    /// Authentication result for a HELLO (device to client, JSON).
    pub const AUTH_RESULT: u8 = 0x12;
    /// Acknowledgement for an upload chunk (device to client).
    pub const FILE_TRANSFER_ACK: u8 = 0x13;
    /// Wi-Fi direct upgrade availability notice (device to client).
    pub const WIFI_UPGRADE_READY: u8 = 0x14;
    /// Launcher application list (device to client, JSON).
    pub const APP_LIST: u8 = 0x15;
    /// Input-method visibility request (device to client, JSON).
    pub const IME_REQUEST: u8 = 0x16;
    /// Microphone state change (device to client).
    pub const MIC_STATE: u8 = 0x17;
    /// Notification forwarded from the device (device to client).
    pub const NOTIFICATION_EVENT: u8 = 0x19;
    /// Media playback state (device to client).
    pub const MEDIA_STATE: u8 = 0x1A;
    /// File operation response (device to client).
    pub const FILE_OP_RESPONSE: u8 = 0x1B;
    /// Download chunk of a pulled file (device to client).
    pub const FILE_PULL_CHUNK: u8 = 0x1C;
    /// Latency probe reply carrying the device-side receive time (RTT).
    pub const PONG: u8 = 0x1F;
    /// Session handshake (client to device, JSON).
    pub const HELLO: u8 = 0x20;
    /// Stream resize request (client to device, JSON).
    pub const RESIZE_CONFIG: u8 = 0x21;
    /// Ask the encoder for an immediate IDR keyframe (client to device).
    pub const REQUEST_IDR: u8 = 0x22;
    /// Mouse input (client to device, binary).
    pub const INPUT_MOUSE: u8 = 0x23;
    /// Touch input (client to device, binary).
    pub const INPUT_TOUCH: u8 = 0x24;
    /// Key input (client to device, binary).
    pub const INPUT_KEY: u8 = 0x25;
    /// Text input (client to device, binary).
    pub const INPUT_TEXT: u8 = 0x26;
    /// System action (client to device).
    pub const SYSTEM_ACTION: u8 = 0x27;
    /// Upload chunk of a pushed file (client to device, binary).
    pub const FILE_TRANSFER_CHUNK: u8 = 0x28;
    /// Request the launcher application list (client to device).
    pub const LIST_APPS: u8 = 0x2A;
    /// Window management action for standalone sessions (client to device).
    pub const WINDOW_ACTION: u8 = 0x2B;
    /// Microphone configuration (client to device).
    pub const MIC_CONFIG: u8 = 0x2C;
    /// Latency probe (client to device).
    pub const PING: u8 = 0x2F;
    /// Remote file browser operation (list/mkdir/rename/delete/pull), JSON payload
    /// (client to device). Contract change approved 2026-11-29 per Agent P report §B-1.
    pub const FILE_OP_REQUEST: u8 = 0x33;
}

/// OPD1 frame flag constants used by the Linux client.
pub mod flag {
    /// The video frame is an IDR keyframe.
    pub const VIDEO_KEYFRAME: u8 = 0x01;
    /// The video config CSD block is inlined in the payload (AnnexB header).
    pub const VIDEO_CONFIG_INLINE: u8 = 0x02;
    /// The clipboard payload carries a PNG image instead of plain text.
    pub const CLIPBOARD_IMAGE_PNG: u8 = 0x01;
}

// ===== 3.2 Client-side data models (encoded directly by the protocol layer) =====

/// Client HELLO payload (UTF-8 JSON, [`frame_type::HELLO`]) describing the
/// requesting client and the desired stream parameters.
///
/// The daemon degrades safely when optional fields are missing, so the
/// protocol layer may treat unknown/absent JSON fields as defaults.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct HelloInfo {
    /// Human readable client name shown on the device.
    pub client_name: String,
    /// Stable client identity string.
    pub client_id: String,
    /// Preferred video codec (`"h264"` or `"hevc"`).
    pub preferred_codec: String,
    /// Requested stream width in pixels.
    pub width: u32,
    /// Requested stream height in pixels.
    pub height: u32,
    /// Requested density in dpi.
    pub dpi: u32,
    /// Requested frame rate.
    pub fps: u32,
    /// Requested video bitrate in kbit/s.
    pub bitrate_kbps: u32,
    /// Display mode (`0` = DEX desktop, `1` = mirror).
    pub display_mode: u8,
    /// Whether audio streaming is requested.
    pub audio_enabled: bool,
    /// Auth token from a previous pairing (empty on first connect).
    pub auth_token: String,
    /// Pairing PIN code (empty once trusted).
    pub pin_code: String,
    /// Transport hint negotiated out of band (empty if none).
    pub transport_hint: String,
    /// Session role (`"desktop"` or `"standalone_app"`).
    pub session_role: String,
    /// Target app package for `standalone_app` sessions (empty otherwise).
    pub app_package: String,
    /// Target app activity override (may be empty).
    pub app_activity: String,
    /// Client platform tag (`"linux"`; the daemon has no special branch).
    pub client_platform: String,
    /// Android user id to launch the standalone app under.
    pub app_user_id: u32,
    /// Client-local UDP listen port (`0` = do not use UDP).
    pub udp_media_port: u16,
    /// Requested FEC redundancy percentage for the UDP media path.
    pub udp_fec_pct: u8,
}

/// Authentication result payload (UTF-8 JSON, [`frame_type::AUTH_RESULT`]).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct AuthInfo {
    /// Whether authentication succeeded.
    pub ok: bool,
    /// Token to reuse for reconnects (empty when rejected).
    pub auth_token: String,
    /// Human readable status message.
    pub message: String,
    /// Device-side display name.
    pub device_name: String,
    /// SHA-256 fingerprint of the device TLS certificate.
    pub cert_fingerprint: String,
    /// Whether the pairing was stored permanently on the device.
    pub permanent: bool,
    /// UDP media offer, present when the device supports the UDP path.
    pub udp: Option<UdpOffer>,
}

/// UDP media path offer carried inside [`AuthInfo::udp`].
#[derive(Debug, Clone, Default, PartialEq)]
pub struct UdpOffer {
    /// Device-side UDP media port to punch towards.
    pub media_port: u16,
    /// Session id mixed into every media packet IV.
    pub session_id: u32,
    /// Base64-encoded AES-128 key for the media channel.
    pub key_base64: String,
    /// FEC redundancy percentage used by the device.
    pub fec_pct: u8,
}

/// Whole-device state snapshot (UTF-8 JSON, [`frame_type::DEVICE_STATE`]).
///
/// The device JSON is multi-version with optional fields; the Rust struct
/// takes the union ("superset") of all versions. Field optionality may be
/// refined by agent P through the scheduler (see the §3 note).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct DeviceStateInfo {
    /// Device display name.
    pub device_name: String,
    /// Audio sink type reported by the device.
    pub sink_type: i32,
    /// Current display mode (DEX desktop vs mirror).
    pub display_mode: i32,
    /// Current stream width in pixels.
    pub width: i32,
    /// Current stream height in pixels.
    pub height: i32,
    /// Current density in dpi.
    pub dpi: i32,
    /// Current frame rate.
    pub fps: f64,
    /// Current display rotation.
    pub rotation: i32,
    /// Current video bitrate in kbit/s.
    pub bitrate_kbps: i32,
    /// Device battery percentage.
    pub battery_pct: i32,
    /// Whether the device screen is blacked out.
    pub blackout: bool,
    /// Whether audio streaming is enabled.
    pub audio_enabled: bool,
    /// Active layout mode string reported by the device.
    pub active_layout_mode: String,
    /// Package name of the top app on the device.
    pub top_app_package: String,
    /// Label of the top app on the device.
    pub top_app_label: String,
    /// Title of the current fullscreen window (may be empty).
    pub fullscreen_window_title: String,
}

/// Video stream configuration (binary, [`frame_type::VIDEO_CONFIG`]).
#[derive(Debug, Clone, PartialEq)]
pub struct VideoStreamConfig {
    /// Negotiated video codec.
    pub codec: VideoCodec,
    /// Stream width in pixels.
    pub width: u32,
    /// Stream height in pixels.
    pub height: u32,
    /// Density in dpi.
    pub dpi: u32,
    /// Display rotation.
    pub rotation: u32,
    /// Frame rate multiplied by 100 (e.g. `6000` for 60 fps).
    pub fps_x100: u32,
    /// Display mode (`0` = DEX desktop, `1` = mirror).
    pub display_mode: u8,
    /// CSD (codec specific data) as AnnexB parameter sets.
    pub csd_annexb: Vec<u8>,
}

/// Video codecs supported by OpalCast v1.3.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VideoCodec {
    /// H.264 (AVC).
    H264,
    /// H.265 (HEVC).
    Hevc,
}

/// Audio stream configuration (binary, [`frame_type::AUDIO_CONFIG`]).
#[derive(Debug, Clone, PartialEq)]
pub struct AudioStreamConfig {
    /// Negotiated audio codec.
    pub codec: AudioCodec,
    /// Sample rate in Hz.
    pub sample_rate: u32,
    /// Channel count.
    pub channels: u8,
    /// AAC AudioSpecificConfig bytes feeding the decoder.
    pub audio_specific_config: Vec<u8>,
}

/// Audio codecs supported by OpalCast v1.3.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AudioCodec {
    /// AAC low complexity.
    AacLc,
}

/// One launcher application entry (UTF-8 JSON, [`frame_type::APP_LIST`]).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct AppEntry {
    /// Android package name.
    pub pkg: String,
    /// Activity class name.
    pub cls: String,
    /// Display label.
    pub label: String,
    /// Whether the app is currently running on the external display.
    pub running_on_ext: bool,
    /// Android task id when running, otherwise `-1`.
    pub task_id: i32,
    /// Base64-encoded PNG launcher icon (may be empty).
    pub icon_png_base64: String,
    /// Number of times the app was opened from the launcher.
    pub open_count: u32,
    /// Android user id owning the app.
    pub user_id: u32,
    /// Window profile type reported by the device.
    pub profile_type: String,
}

/// One mouse input event (binary, [`frame_type::INPUT_MOUSE`]).
#[derive(Debug, Clone, PartialEq)]
pub struct MouseEvent {
    /// Event kind.
    pub action: MouseAction,
    /// X coordinate in stream pixels.
    pub x: f32,
    /// Y coordinate in stream pixels.
    pub y: f32,
    /// Bitmask of currently pressed buttons.
    pub buttons: u32,
    /// Button that triggered this event (for down/up).
    pub action_button: u32,
    /// Horizontal scroll delta.
    pub h_scroll: f32,
    /// Vertical scroll delta.
    pub v_scroll: f32,
}

/// Mouse event kinds accepted by the device.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MouseAction {
    /// Absolute move to (`x`, `y`).
    MoveAbs,
    /// Press [`MouseEvent::action_button`].
    ButtonDown,
    /// Release [`MouseEvent::action_button`].
    ButtonUp,
    /// Scroll by (`h_scroll`, `v_scroll`).
    Scroll,
    /// Pointer left the window surface.
    HoverExit,
}

/// One finger inside a [`TouchEvent`].
#[derive(Debug, Clone, PartialEq)]
pub struct TouchPointer {
    /// Android pointer id.
    pub pointer_id: u32,
    /// X coordinate in stream pixels.
    pub x: f32,
    /// Y coordinate in stream pixels.
    pub y: f32,
    /// Pressure in `[0.0, 1.0]`.
    pub pressure: f32,
}

/// One multi-touch input event (binary, [`frame_type::INPUT_TOUCH`]).
#[derive(Debug, Clone, PartialEq)]
pub struct TouchEvent {
    /// Event kind.
    pub action: TouchAction,
    /// Index into [`TouchEvent::pointers`] the action applies to.
    pub action_index: u32,
    /// All active pointers in Android event order.
    pub pointers: Vec<TouchPointer>,
}

/// Touch event kinds mirroring the Android `MotionEvent` actions.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TouchAction {
    /// First pointer went down.
    Down,
    /// Last pointer went up.
    Up,
    /// Pointers moved.
    Move,
    /// Gesture cancelled.
    Cancel,
    /// Additional pointer went down.
    PointerDown,
    /// Additional pointer went up.
    PointerUp,
}

/// One keyboard input event (binary, [`frame_type::INPUT_KEY`]).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct KeyEvent {
    /// Event kind.
    pub action: KeyAction,
    /// Android keycode.
    pub android_key_code: u32,
    /// Android meta state bitmask (Shift/Ctrl/Alt/Meta...).
    pub meta_state: u32,
    /// Key repeat count (0 on the initial press).
    pub repeat_count: u32,
}

/// Key event kinds accepted by the device.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyAction {
    /// Key press.
    Down,
    /// Key release.
    Up,
}

/// Clipboard content pushed in either direction
/// ([`frame_type::CLIPBOARD_PUSH`] / [`ControlCommand::ClipboardPush`]).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct ClipboardPayload {
    /// Monotonic sequence for de-duplication.
    pub seq: u64,
    /// Plain text content (may be empty for image-only payloads).
    pub text: String,
    /// Raw PNG bytes when the payload is an image
    /// ([`flag::CLIPBOARD_IMAGE_PNG`]).
    pub png: Option<Vec<u8>>,
}

/// One file transfer chunk (binary, [`frame_type::FILE_TRANSFER_CHUNK`] /
/// [`frame_type::FILE_PULL_CHUNK`]).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct FileChunk {
    /// Transfer this chunk belongs to.
    pub transfer_id: u32,
    /// Phase flags; one or more of the [`file_flag`] constants.
    pub flags: u8,
    /// File name (sanitized by both sides).
    pub file_name: String,
    /// Total file size in bytes (`START` chunks only).
    pub total_size: u64,
    /// Chunk payload bytes (empty for control chunks).
    pub data: Vec<u8>,
}

/// File transfer phase flag constants ([`FileChunk::flags`]).
pub mod file_flag {
    /// First chunk of a transfer (carries the total size).
    pub const START: u8 = 0x01;
    /// Payload chunk.
    pub const DATA: u8 = 0x02;
    /// Final chunk; the transfer is complete.
    pub const END: u8 = 0x04;
    /// Transfer aborted by either side.
    pub const ABORT: u8 = 0x08;
}

// ===== 3.3 Session events & control commands (session layer ↔ front-end channel payloads) =====

/// Session-level event delivered from `opalcast-session` to the front-end.
#[derive(Debug, Clone)]
pub enum SessionEvent {
    /// Transport connected and authentication succeeded.
    Connected(AuthInfo),
    /// Session ended; the string carries a human readable reason.
    Disconnected(String),
    /// The device requires pairing before streaming can start.
    PairingRequired {
        /// Human readable pairing instructions.
        message: String,
    },
    /// Whole-device state snapshot.
    DeviceStateChanged(Box<DeviceStateInfo>),
    /// New video stream configuration (codec/size/CSD).
    VideoConfigChanged(VideoStreamConfig),
    /// New audio stream configuration (codec/rate/ASC).
    AudioConfigChanged(AudioStreamConfig),
    /// One video frame ready for decoding (payload = AnnexB).
    VideoFrame(WireFrame),
    /// One raw AAC-LC audio frame payload.
    AudioFrame(Vec<u8>),
    /// Input-method visibility request from the device.
    ImeRequest {
        /// Whether the IME should be shown.
        show: bool,
        /// Android input type classification.
        input_type: u32,
    },
    /// Launcher application list snapshot.
    AppList(Vec<AppEntry>),
    /// Clipboard content pushed by the device.
    ClipboardPush(ClipboardPayload),
    /// Chunk of a file pulled from the device.
    FilePullChunk(FileChunk),
    /// Upload acknowledgement for a pushed file.
    FileAck {
        /// Transfer this acknowledgement belongs to.
        transfer_id: u32,
        /// Device-side status code.
        status: i32,
    },
    /// Periodic latency report (RTT / net age / decode / commit / fps).
    Latency(LatencyReport),
    /// Whether the UDP media path is currently active.
    UdpActive(bool),
    /// Effective session role reported by the device.
    SessionRole(String),
}

/// Periodic latency accounting snapshot ([`SessionEvent::Latency`]).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct LatencyReport {
    /// Round-trip time of the last PING in milliseconds.
    pub rtt_ms: f64,
    /// Age of the newest frame (`now - timestamp_us`) in milliseconds.
    pub net_age_ms: f64,
    /// Decode duration of the newest frame in milliseconds.
    pub decode_ms: f64,
    /// Surface commit (present) duration in milliseconds.
    pub commit_ms: f64,
    /// Observed presentation frame rate.
    pub fps: f64,
}

/// Command sent from the front-end into `opalcast-session`.
#[derive(Debug, Clone)]
pub enum ControlCommand {
    /// Resize the mirrored stream (sent as [`frame_type::RESIZE_CONFIG`]).
    ResizeConfig {
        /// Stream width in pixels.
        width: u32,
        /// Stream height in pixels.
        height: u32,
        /// Density in dpi.
        dpi: u32,
        /// Target frame rate in **fps × 100** units on the wire: 60 fps MUST be
        /// passed as `6000` (RESIZE_CONFIG encodes this field as `fpsX100: u16`).
        /// Contract clarification approved 2026-11-29 per Agent P report §B-2.
        fps: u32,
        /// Target video bitrate in kbit/s.
        bitrate_kbps: u32,
        /// Display mode (`0` = DEX desktop, `1` = mirror).
        display_mode: u8,
        /// Display rotation.
        rotation: u8,
    },
    /// Ask for an immediate IDR keyframe.
    RequestIdr,
    /// Latency probe.
    Ping,
    /// Close the session.
    Disconnect,
    /// Enable or disable audio streaming.
    SetAudioEnabled(bool),
    /// Forward a mouse event to the device.
    SendMouse(MouseEvent),
    /// Forward a touch event to the device.
    SendTouch(TouchEvent),
    /// Forward a key event to the device.
    SendKey(KeyEvent),
    /// Submit text to the device.
    SendText {
        /// Text to submit.
        text: String,
        /// `0` = commit/paste, `1` = set clipboard only.
        mode: u8,
    },
    /// Push clipboard content to the device.
    ClipboardPush(ClipboardPayload),
    /// Upload one file chunk to the device.
    FileTransferChunk(FileChunk),
    /// Issue a device-side file operation.
    FileOpRequest(FileOpRequest),
    /// Request the launcher application list.
    ListApps,
    /// Manipulate a standalone app window.
    WindowAction(WindowActionCmd),
}

/// Device-side file operation request (binary, [`frame_type::FILE_OP_RESPONSE`]
/// is the reply).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct FileOpRequest {
    /// Client-side correlation id.
    pub request_id: u32,
    /// Operation name (e.g. list/mkdir/delete/rename).
    pub op: String,
    /// Target path on the device.
    pub path: String,
    /// Destination path for rename/copy operations.
    pub new_path: String,
    /// Transfer id for operations that stream content.
    pub transfer_id: u32,
    /// Recursion depth limit for tree operations.
    pub max_depth: u32,
}

/// Standalone app window management command (binary,
/// [`frame_type::WINDOW_ACTION`]).
#[derive(Debug, Clone, Default, PartialEq)]
pub struct WindowActionCmd {
    /// Action name (e.g. launch/resize/move/close).
    pub action: String,
    /// Target app package name.
    pub pkg: String,
    /// Target activity class name.
    pub cls: String,
    /// Android task id, `-1` when unknown.
    pub task_id: i32,
    /// Window left edge in stream pixels.
    pub left: i32,
    /// Window top edge in stream pixels.
    pub top: i32,
    /// Window right edge in stream pixels.
    pub right: i32,
    /// Window bottom edge in stream pixels.
    pub bottom: i32,
    /// Whether [`WindowActionCmd::left`]..[`WindowActionCmd::bottom`] are valid.
    pub has_bounds: bool,
    /// Android user id owning the window.
    pub user_id: i32,
}

// ===== 3.4 Transport contract (implemented by transport, consumed by session) =====

/// Error returned by transport implementations.
#[derive(Debug, Clone)]
pub enum TransportError {
    /// Socket / I/O failure.
    Io(String),
    /// TLS handshake or certificate verification failure.
    Tls(String),
    /// Wire protocol violation (bad magic, oversized frame, ...).
    Protocol(String),
    /// Transport closed (peer disconnect or local close).
    Closed,
}

/// Event produced by the [`FrameTransport`] downlink.
#[derive(Debug, Clone)]
pub enum TransportEvent {
    /// One decoded OPD1 frame (video/audio may be UDP-reassembled).
    Frame(WireFrame),
    /// UDP media path activation state changed.
    UdpActive(bool),
    /// Transport closed with a human readable reason.
    Closed(String),
}

/// Transport contract implemented by `opalcast-transport` (T) and consumed
/// by `opalcast-session` (S).
///
/// The trait is **not dyn-compatible** because of the `async fn`; use static
/// dispatch (generics) instead.
// The rustc `async_fn_in_trait` lint is suppressed because the §3.4
// authoritative signature mandates `async fn send_control` verbatim.
// Implementors built on channel sends naturally produce `Send` futures;
// if the session layer later needs a `Send`-bound future, the scheduler
// may desugar this signature into `impl Future<...> + Send` (§1.4).
#[allow(async_fn_in_trait)]
pub trait FrameTransport: Send + 'static {
    /// Downlink frame stream (video/audio may come from UDP reassembly,
    /// everything else from TCP; ordering is guaranteed per channel).
    fn events(&self) -> tokio::sync::mpsc::UnboundedReceiver<TransportEvent>;

    /// Uplink control frame (always sent over the TCP/TLS channel).
    async fn send_control(&self, frame: WireFrame) -> Result<(), TransportError>;

    /// Close the transport and release all sockets.
    fn close(&self);

    /// Snapshot of the current transport statistics.
    fn stats(&self) -> TransportStats;
}

/// Counters describing the health of a transport connection.
#[derive(Default, Clone, Debug, PartialEq, Eq)]
pub struct TransportStats {
    /// Whether the UDP media path is currently active.
    pub udp_active: bool,
    /// Total downlink frames delivered.
    pub frames_rx: u64,
    /// Frames recovered from FEC parity shards.
    pub fec_recovered: u64,
    /// Frames lost despite FEC.
    pub fec_failed: u64,
    /// Times the media path fell back from UDP to TCP.
    pub tcp_fallbacks: u64,
}

// ===== 3.5 Decode contract (implemented by video, consumed by the shell) =====

/// One decoded video frame ready for presentation.
#[derive(Debug)]
pub enum DecodedFrame {
    /// Hardware-decoded frame exported as a dmabuf file descriptor.
    Dmabuf(DmabufFrame),
    /// Software-decoded frame in a shared-memory layout.
    Shm(ShmFrame),
}

/// A dmabuf-backed decoded frame (VAAPI `vaDeriveImage` export).
#[derive(Debug)]
pub struct DmabufFrame {
    /// Owned dmabuf file descriptor.
    pub fd: std::os::fd::OwnedFd,
    /// Frame width in pixels.
    pub width: u32,
    /// Frame height in pixels.
    pub height: u32,
    /// Row stride in bytes.
    pub stride: u32,
    /// Plane 0 (luma / single-plane) offset in bytes.
    pub offset: u32,
    /// Offset of the second plane in bytes (UV plane for NV12/NV21). Must be `0`
    /// for single-plane formats. Fill from the actual DRM prime descriptor
    /// (`planes[1].offset`); never derive it from height, because VAAPI drivers
    /// align surface height (e.g. 1080 -> 1088). Contract extension approved
    /// 2026-11-29 per Agent V layout report (调度者裁决 v1.2).
    pub plane1_offset: u32,
    /// DRM fourcc pixel format (e.g. AR24 / XR24 / NV12).
    pub fourcc: u32,
    /// DRM format modifier from the buffer allocation.
    pub modifier: u64,
}

/// A shared-memory decoded frame (software fallback path).
#[derive(Debug, Clone, PartialEq)]
pub struct ShmFrame {
    /// Pixel buffer laid out according to [`ShmFrame::format`].
    pub data: Vec<u8>,
    /// Frame width in pixels.
    pub width: u32,
    /// Frame height in pixels.
    pub height: u32,
    /// Row stride in bytes.
    pub stride: u32,
    /// Pixel format of [`ShmFrame::data`].
    pub format: ShmFormat,
}

/// Pixel formats available on the shared-memory path.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum ShmFormat {
    /// 32-bit ARGB8888 (premultiplied alpha).
    Argb8888,
    /// 32-bit XRGB8888 (alpha ignored).
    Xrgb8888,
}

/// Error returned by video decoder implementations.
#[derive(Debug, Clone)]
pub enum DecodeError {
    /// Invalid or unsupported stream configuration.
    Config(String),
    /// Hardware decoder failure.
    Hw(String),
    /// Software decoder failure.
    Sw(String),
    /// End of stream.
    Eof,
}

/// Video decoding contract implemented by `opal-video` (V) and consumed by
/// the Wayland shell / integration layer.
pub trait VideoDecoder: Send {
    /// (Re)configure the decoder for the given stream configuration.
    fn configure(&mut self, cfg: &VideoStreamConfig) -> Result<(), DecodeError>;

    /// Feed one AnnexB frame; `Ok(Some(_))` yields one decoded frame.
    /// The "keep only the newest frame" presentation policy is enforced by
    /// the caller, not by the decoder.
    fn decode(&mut self, annexb: &[u8], pts_us: u64) -> Result<Option<DecodedFrame>, DecodeError>;

    /// Drop all buffered input and output.
    fn flush(&mut self);

    /// Human readable backend name (e.g. `"vaapi"` or `"sw"`).
    fn backend_name(&self) -> &'static str;
}

// ===== 3.6 Audio contract (implemented by audio, consumed by session) =====

/// Error returned by audio sink implementations.
#[derive(Debug, Clone)]
pub enum AudioError {
    /// Invalid configuration (unsupported rate/channel count).
    Config(String),
    /// Backend/device failure.
    Backend(String),
}

/// Audio playback contract implemented by `opal-audio` (A) and consumed by
/// `opalcast-session` (S).
pub trait AudioSink: Send {
    /// (Re)configure the sink; stops any previous stream.
    fn configure(&mut self, sample_rate: u32, channels: u8) -> Result<(), AudioError>;

    /// Write one block of interleaved PCM16 samples. The sink applies
    /// blocking backpressure when the device buffer is full (zero jitter
    /// buffer policy).
    fn write_pcm16(&mut self, interleaved: &[i16]) -> Result<(), AudioError>;

    /// Drop all buffered audio.
    fn flush(&mut self);
}

// ===== 3.7 Constants =====

/// OpalCast protocol version negotiated in HELLO (`protocolVersion`).
pub const OPALCAST_PROTOCOL_VERSION: i32 = 1;

/// Hard daemon-side limit on concurrent standalone app sessions
/// (`RemoteStreamServer.java` L28).
pub const MAX_STANDALONE_SESSIONS: usize = 3;

/// Default OpalCast TLS server port.
pub const DEFAULT_CAST_PORT: u16 = 19878;
