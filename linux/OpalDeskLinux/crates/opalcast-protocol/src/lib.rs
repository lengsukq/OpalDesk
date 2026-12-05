//! OPD1 wire-format container and OpalCast v1.3 payload codecs.
//!
//! Owner: Agent P (Wave 1) — `docs/LINUX_AGENT_TASK_SPLIT.md` §5.1.
//!
//! This crate is byte-level compatible with the Android daemon
//! (`bridge/.../stream/OpalCastProtocol.java` and its payload delegates) and
//! with the macOS client (`macos/.../Protocol/OpalCastFrame.swift`). Every
//! codec was cross-validated against at least two of: the daemon encoder,
//! the daemon decoder, the daemon test-side client codec
//! (`OpalCastClientTestCodec.java`), and the macOS frame builders.
//!
//! # Wire format summary
//!
//! - 18-byte frame header: magic `OPD1` (4 bytes), type `u8`, flags `u8`,
//!   payload length `u32` big-endian (capped at 16 MiB), timestamp
//!   microseconds `u64` big-endian. See [`frame`].
//! - UTF-8 JSON payloads: HELLO, AUTH_RESULT (after a 1-byte ok flag),
//!   DEVICE_STATE, APP_LIST, IME_REQUEST, WINDOW_ACTION, FILE_OP_REQUEST.
//!   Missing/legacy fields fall back to the daemon's documented defaults.
//! - Binary big-endian payloads: VIDEO_CONFIG, AUDIO_CONFIG, RESIZE_CONFIG
//!   (14 bytes), INPUT_MOUSE (25 bytes), INPUT_TOUCH, INPUT_KEY (13 bytes),
//!   INPUT_TEXT (9-byte header + UTF-8/PNG), CLIPBOARD_PUSH (8-byte seq +
//!   body), FILE_TRANSFER_CHUNK, FILE_PULL_CHUNK, FILE_TRANSFER_ACK, and
//!   PING/PONG (8-byte big-endian id).
//! - VIDEO_FRAME / AUDIO_FRAME / REQUEST_IDR / LIST_APPS payloads are raw
//!   (AnnexB / AAC-LC / empty) and need no codec here.
//!
//! The contract data models from `opal-contract` are reused directly; this
//! crate introduces no parallel public models. Base64 icon strings
//! ([`AppEntry::icon_png_base64`]) travel verbatim inside the APP_LIST JSON,
//! so no base64 dependency is required at this layer.
//!
//! # Layout
//!
//! - [`frame`]: 18-byte header encode, streaming [`frame::FrameDecoder`].
//! - [`json_payloads`]: all UTF-8 JSON payload codecs.
//! - [`binary_payloads`]: all binary payload codecs.
//! - [`control`]: `ControlCommand` → uplink `WireFrame` mapping.
//! - [`error`]: the [`ProtocolError`] type shared by every codec.

#![forbid(unsafe_code)]
#![deny(missing_docs)]

pub mod binary_payloads;
pub mod control;
pub mod error;
pub mod frame;
pub mod json_payloads;

pub use error::ProtocolError;
pub use frame::{
    current_timestamp_us, encode_frame, FrameDecoder, HEADER_SIZE, MAGIC, MAX_PAYLOAD_LEN,
};

// Wire container and constants re-exported from the frozen contract.
pub use opal_contract::{file_flag, flag, frame_type, OPALCAST_PROTOCOL_VERSION};

// Contract data models reused directly by the codec signatures below.
pub use opal_contract::{
    AppEntry, AudioCodec, AudioStreamConfig, AuthInfo, ClipboardPayload, ControlCommand,
    DeviceStateInfo, FileChunk, FileOpRequest, HelloInfo, KeyAction, KeyEvent, MouseAction,
    MouseEvent, TouchAction, TouchEvent, TouchPointer, UdpOffer, VideoCodec, VideoStreamConfig,
    WindowActionCmd, WireFrame,
};
