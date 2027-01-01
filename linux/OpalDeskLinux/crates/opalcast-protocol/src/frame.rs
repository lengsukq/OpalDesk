//! 18-byte OPD1 frame header codec and the streaming frame decoder.
//!
//! Header layout (big-endian, byte-for-byte identical to
//! `OpalCastProtocol.encodeHeader` / `parseHeader` and the macOS
//! `OpalCastFrame.encode`):
//!
//! ```text
//! offset 0  : magic "OPD1" (4 bytes)
//! offset 4  : type        u8
//! offset 5  : flags       u8
//! offset 6  : payloadLen u32 (capped at 16 MiB)
//! offset 10 : timestampUs u64 (sender wall clock, microseconds)
//! ```

use bytes::{BufMut, BytesMut};
use opal_contract::{frame_type, WireFrame};

use crate::error::ProtocolError;

/// OPD1 frame header size in bytes: magic(4) + type(1) + flags(1) + len(4) + timestamp(8).
pub const HEADER_SIZE: usize = 18;

/// `"OPD1"` magic bytes that start every frame.
pub const MAGIC: [u8; 4] = *b"OPD1";

/// Hard payload ceiling shared with the daemon (OOM guard); 16 MiB.
///
/// The daemon accepts exactly this value (`>` comparison), so a length of
/// [`MAX_PAYLOAD_LEN`] itself is legal on the wire.
pub const MAX_PAYLOAD_LEN: usize = 16 * 1024 * 1024;

/// Current wall-clock time in microseconds since the Unix epoch.
///
/// Returns `0` when the system clock is set before the epoch. Callers may
/// override the timestamp on each [`WireFrame`] (the latency probe uses the
/// frame timestamp as its ping id, mirroring the macOS client).
pub fn current_timestamp_us() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_micros() as u64)
        .unwrap_or(0)
}

/// Encodes one frame: 18-byte big-endian header followed by the payload.
///
/// Fails with [`ProtocolError::PayloadTooLarge`] when the payload exceeds
/// [`MAX_PAYLOAD_LEN`].
pub fn encode_frame(frame: &WireFrame) -> Result<Vec<u8>, ProtocolError> {
    if frame.payload.len() > MAX_PAYLOAD_LEN {
        return Err(ProtocolError::PayloadTooLarge(frame.payload.len()));
    }
    let mut out = Vec::with_capacity(HEADER_SIZE + frame.payload.len());
    out.extend_from_slice(&MAGIC);
    out.put_u8(frame.ty);
    out.put_u8(frame.flags);
    out.put_u32(frame.payload.len() as u32);
    out.put_u64(frame.timestamp_us);
    out.extend_from_slice(&frame.payload);
    Ok(out)
}

/// Incremental OPD1 frame decoder for byte-stream transports (TLS/TCP).
///
/// Mirrors the macOS `OpalCastStreamDecoder`: it tolerates arbitrary
/// fragmentation (a frame arriving byte-by-byte) and coalescing (several
/// frames inside one chunk). Feed network bytes with [`FrameDecoder::feed`]
/// and drain complete [`WireFrame`]s from the returned vector.
///
/// On a protocol violation ([`ProtocolError::BadMagic`] or
/// [`ProtocolError::PayloadTooLarge`]) the internal buffer is reset *before*
/// the error is returned, so the next `feed` starts from a clean stream
/// state — identical to the macOS decoder's `reset()` + `throw` behavior.
///
/// Frame types the Linux client does not model (camera, call state, APK
/// install, mic frames, …) are skipped by their declared payload length so
/// forward-compatible daemon extensions never disconnect a session; this can
/// be disabled via [`FrameDecoder::with_skip_unknown_frame_types`].
#[derive(Debug)]
pub struct FrameDecoder {
    buf: BytesMut,
    skip_unknown: bool,
}

impl Default for FrameDecoder {
    fn default() -> Self {
        Self::new()
    }
}

impl FrameDecoder {
    /// Creates a decoder that skips unknown OPD1 frame types.
    pub fn new() -> Self {
        Self {
            buf: BytesMut::new(),
            skip_unknown: true,
        }
    }

    /// Creates a decoder with an explicit unknown-frame-type policy.
    ///
    /// With `skip_unknown = false`, encountering an unmodeled frame type
    /// fails with [`ProtocolError::Invalid`] (strict mode, like the macOS
    /// decoder default).
    pub fn with_skip_unknown_frame_types(skip_unknown: bool) -> Self {
        Self {
            buf: BytesMut::new(),
            skip_unknown,
        }
    }

    /// Whether unknown frame types are currently skipped.
    pub fn skip_unknown_frame_types(&self) -> bool {
        self.skip_unknown
    }

    /// Number of bytes currently buffered awaiting a complete frame.
    pub fn buffered_len(&self) -> usize {
        self.buf.len()
    }

    /// Drops every buffered byte; the next `feed` starts a fresh stream.
    pub fn reset(&mut self) {
        self.buf.clear();
    }

    /// Appends `chunk` to the internal buffer and extracts every complete
    /// frame it completes.
    ///
    /// Partial frames are retained for the next call. On error the buffer is
    /// reset first (see the struct documentation); frames already extracted
    /// from *this* chunk are discarded together with it.
    pub fn feed(&mut self, chunk: &[u8]) -> Result<Vec<WireFrame>, ProtocolError> {
        self.buf.extend_from_slice(chunk);
        let mut frames = Vec::new();
        loop {
            if self.buf.len() < HEADER_SIZE {
                return Ok(frames);
            }
            if self.buf[..4] != MAGIC[..] {
                let bad = [self.buf[0], self.buf[1], self.buf[2], self.buf[3]];
                self.reset();
                return Err(ProtocolError::BadMagic(bad));
            }
            let payload_len =
                u32::from_be_bytes([self.buf[6], self.buf[7], self.buf[8], self.buf[9]]) as usize;
            if payload_len > MAX_PAYLOAD_LEN {
                self.reset();
                return Err(ProtocolError::PayloadTooLarge(payload_len));
            }
            let total = HEADER_SIZE + payload_len;
            if self.buf.len() < total {
                return Ok(frames);
            }
            let mut frame_bytes = self.buf.split_to(total);
            let header = frame_bytes.split_to(HEADER_SIZE);
            let ty = header[4];
            let flags = header[5];
            let timestamp_us = u64::from_be_bytes(
                header[10..HEADER_SIZE]
                    .try_into()
                    .expect("header slice is exactly 18 bytes, so bytes 10..18 always exist"),
            );
            if !is_known_frame_type(ty) {
                if !self.skip_unknown {
                    self.reset();
                    return Err(ProtocolError::Invalid(format!(
                        "unknown OPD1 frame type 0x{ty:02X} ({payload_len} bytes)"
                    )));
                }
                continue;
            }
            frames.push(opal_contract::WireFrame {
                ty,
                flags,
                timestamp_us,
                payload: frame_bytes.freeze(),
            });
        }
    }
}

/// True when `ty` is one of the contract [`frame_type`] constants.
fn is_known_frame_type(ty: u8) -> bool {
    matches!(
        ty,
        frame_type::VIDEO_CONFIG
            | frame_type::VIDEO_FRAME
            | frame_type::AUDIO_CONFIG
            | frame_type::AUDIO_FRAME
            | frame_type::DEVICE_STATE
            | frame_type::CLIPBOARD_PUSH
            | frame_type::AUTH_RESULT
            | frame_type::FILE_TRANSFER_ACK
            | frame_type::WIFI_UPGRADE_READY
            | frame_type::APP_LIST
            | frame_type::IME_REQUEST
            | frame_type::MIC_STATE
            | frame_type::NOTIFICATION_EVENT
            | frame_type::MEDIA_STATE
            | frame_type::FILE_OP_RESPONSE
            | frame_type::FILE_PULL_CHUNK
            | frame_type::PONG
            | frame_type::HELLO
            | frame_type::RESIZE_CONFIG
            | frame_type::REQUEST_IDR
            | frame_type::INPUT_MOUSE
            | frame_type::INPUT_TOUCH
            | frame_type::INPUT_KEY
            | frame_type::INPUT_TEXT
            | frame_type::SYSTEM_ACTION
            | frame_type::FILE_TRANSFER_CHUNK
            | frame_type::LIST_APPS
            | frame_type::WINDOW_ACTION
            | frame_type::MIC_CONFIG
            | frame_type::PING
    )
}
