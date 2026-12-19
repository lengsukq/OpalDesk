//! Binary big-endian payload codecs.
//!
//! Layouts mirror the daemon codecs (`OpalCastMediaPayloads`,
//! `OpalCastInputPayloads`, `OpalCastFilePayloads`,
//! `OpalCastSessionPayloads`) and the daemon test-side client codec
//! (`OpalCastClientTestCodec`); each function documents its exact byte
//! layout and the cross-validated reference pair.

use opal_contract::{
    file_flag, flag, AudioCodec, AudioStreamConfig, ClipboardPayload, ControlCommand, FileChunk,
    KeyAction, KeyEvent, MouseAction, MouseEvent, TouchAction, TouchEvent, TouchPointer,
    VideoCodec, VideoStreamConfig,
};

use crate::error::ProtocolError;
use crate::frame::MAX_PAYLOAD_LEN;

/// Maximum touch pointers accepted by the daemon
/// (`OpalCastProtocol.MAX_TOUCH_POINTERS`).
pub const MAX_TOUCH_POINTERS: usize = 16;

/// Maximum clipboard PNG size accepted by the daemon (8 MiB,
/// `OpalCastProtocol.MAX_CLIPBOARD_IMAGE_BYTES`).
pub const MAX_CLIPBOARD_IMAGE_BYTES: usize = 8 * 1024 * 1024;

/// Daemon `FILE_ACK_OK`: transfer acknowledgement success status.
pub const FILE_ACK_OK: i32 = 0;

/// Daemon `FILE_ACK_ERR`: transfer acknowledgement failure status.
pub const FILE_ACK_ERR: i32 = 1;

/// Daemon `TEXT_MODE_COMMIT_PASTE`: submit text into the focused input.
pub const TEXT_MODE_COMMIT_PASTE: u8 = 0;

/// Daemon `TEXT_MODE_SET_CLIPBOARD_ONLY`: place text on the device clipboard.
pub const TEXT_MODE_SET_CLIPBOARD_ONLY: u8 = 1;

// ---------------------------------------------------------------- helpers

fn invalid(message: String) -> ProtocolError {
    ProtocolError::Invalid(message)
}

fn truncated(expected_min: usize, actual: usize) -> ProtocolError {
    ProtocolError::Truncated {
        expected_min,
        actual,
    }
}

fn be_u16(payload: &[u8], at: usize) -> u16 {
    u16::from_be_bytes([payload[at], payload[at + 1]])
}

fn be_u32(payload: &[u8], at: usize) -> u32 {
    u32::from_be_bytes([
        payload[at],
        payload[at + 1],
        payload[at + 2],
        payload[at + 3],
    ])
}

fn be_u64(payload: &[u8], at: usize) -> u64 {
    let mut bytes = [0u8; 8];
    bytes.copy_from_slice(&payload[at..at + 8]);
    u64::from_be_bytes(bytes)
}

fn be_f32(payload: &[u8], at: usize) -> f32 {
    f32::from_be_bytes([
        payload[at],
        payload[at + 1],
        payload[at + 2],
        payload[at + 3],
    ])
}

/// Converts a wire field wider than the Rust value's natural size.
fn u16_field(value: u32, name: &str) -> Result<u16, ProtocolError> {
    u16::try_from(value).map_err(|_| invalid(format!("{name} {value} exceeds the u16 wire field")))
}

fn video_codec_id(codec: VideoCodec) -> u8 {
    match codec {
        VideoCodec::H264 => 1,
        VideoCodec::Hevc => 2,
    }
}

fn audio_codec_id(codec: AudioCodec) -> u8 {
    match codec {
        AudioCodec::AacLc => 1,
    }
}

// ---------------------------------------------------- VIDEO_CONFIG (0x01)

/// Encodes a VIDEO_CONFIG payload (binary, big-endian).
///
/// Layout (11 bytes + CSD): codec `u8` (1=H264, 2=HEVC), width `u16`,
/// height `u16`, dpi `u16`, rotation `u8`, fpsX100 `u16`, displayMode `u8`,
/// then the AnnexB CSD bytes. Cross-validated against
/// `OpalCastMediaPayloads.encodeVideoConfig` and
/// `OpalCastClientTestCodec.decodeVideoConfig`.
pub fn encode_video_config(cfg: &VideoStreamConfig) -> Result<Vec<u8>, ProtocolError> {
    let width = u16_field(cfg.width, "width")?;
    let height = u16_field(cfg.height, "height")?;
    let dpi = u16_field(cfg.dpi, "dpi")?;
    let fps_x100 = u16_field(cfg.fps_x100, "fps_x100")?;
    let rotation = u8::try_from(cfg.rotation)
        .map_err(|_| invalid(format!("rotation {} exceeds u8", cfg.rotation)))?;
    let mut out = Vec::with_capacity(11 + cfg.csd_annexb.len());
    out.push(video_codec_id(cfg.codec));
    out.extend_from_slice(&width.to_be_bytes());
    out.extend_from_slice(&height.to_be_bytes());
    out.extend_from_slice(&dpi.to_be_bytes());
    out.push(rotation);
    out.extend_from_slice(&fps_x100.to_be_bytes());
    out.push(cfg.display_mode);
    out.extend_from_slice(&cfg.csd_annexb);
    Ok(out)
}

/// Decodes a VIDEO_CONFIG payload; the trailing bytes are the AnnexB CSD.
pub fn decode_video_config(payload: &[u8]) -> Result<VideoStreamConfig, ProtocolError> {
    if payload.len() < 11 {
        return Err(truncated(11, payload.len()));
    }
    let codec = match payload[0] {
        1 => VideoCodec::H264,
        2 => VideoCodec::Hevc,
        other => return Err(invalid(format!("unknown video codec id {other}"))),
    };
    Ok(VideoStreamConfig {
        codec,
        width: u32::from(be_u16(payload, 1)),
        height: u32::from(be_u16(payload, 3)),
        dpi: u32::from(be_u16(payload, 5)),
        rotation: u32::from(payload[7]),
        fps_x100: u32::from(be_u16(payload, 8)),
        display_mode: payload[10],
        csd_annexb: payload[11..].to_vec(),
    })
}

// ---------------------------------------------------- AUDIO_CONFIG (0x03)

/// Encodes an AUDIO_CONFIG payload (binary, big-endian).
///
/// Layout (6 bytes + ASC): codec `u8` (1=AAC-LC), sampleRate `u32`,
/// channels `u8`, then the AudioSpecificConfig bytes. Cross-validated
/// against `OpalCastMediaPayloads.encodeAudioConfig` and
/// `OpalCastClientTestCodec.decodeAudioConfig`.
pub fn encode_audio_config(cfg: &AudioStreamConfig) -> Vec<u8> {
    let mut out = Vec::with_capacity(6 + cfg.audio_specific_config.len());
    out.push(audio_codec_id(cfg.codec));
    out.extend_from_slice(&cfg.sample_rate.to_be_bytes());
    out.push(cfg.channels);
    out.extend_from_slice(&cfg.audio_specific_config);
    out
}

/// Decodes an AUDIO_CONFIG payload; the trailing bytes are the AAC
/// AudioSpecificConfig.
pub fn decode_audio_config(payload: &[u8]) -> Result<AudioStreamConfig, ProtocolError> {
    if payload.len() < 6 {
        return Err(truncated(6, payload.len()));
    }
    let codec = match payload[0] {
        1 => AudioCodec::AacLc,
        other => return Err(invalid(format!("unknown audio codec id {other}"))),
    };
    Ok(AudioStreamConfig {
        codec,
        sample_rate: be_u32(payload, 1),
        channels: payload[5],
        audio_specific_config: payload[6..].to_vec(),
    })
}

// --------------------------------------------------- RESIZE_CONFIG (0x21)

/// Encodes a RESIZE_CONFIG payload (14 raw bytes, NOT JSON).
///
/// Layout: width `u16`, height `u16`, dpi `u16`, fpsX100 `u16`,
/// bitrateKbps `u32`, displayMode `u8`, rotation `u8` — all big-endian.
/// Cross-validated against `OpalCastClientTestCodec.encodeResizeConfig` and
/// `OpalCastSessionPayloads.decodeResizeConfig`.
///
/// `fps_x100` is the frame rate multiplied by 100 (the daemon reads the
/// field as `fpsX100`), e.g. `6000` for 60 fps.
pub fn encode_resize_config(
    width: u32,
    height: u32,
    dpi: u32,
    fps_x100: u32,
    bitrate_kbps: u32,
    display_mode: u8,
    rotation: u8,
) -> Result<Vec<u8>, ProtocolError> {
    let width = u16_field(width, "width")?;
    let height = u16_field(height, "height")?;
    let dpi = u16_field(dpi, "dpi")?;
    let fps_x100 = u16_field(fps_x100, "fps_x100")?;
    let mut out = Vec::with_capacity(14);
    out.extend_from_slice(&width.to_be_bytes());
    out.extend_from_slice(&height.to_be_bytes());
    out.extend_from_slice(&dpi.to_be_bytes());
    out.extend_from_slice(&fps_x100.to_be_bytes());
    out.extend_from_slice(&bitrate_kbps.to_be_bytes());
    out.push(display_mode);
    out.push(rotation);
    Ok(out)
}

/// Decodes a RESIZE_CONFIG payload into the contract
/// [`ControlCommand::ResizeConfig`] variant.
///
/// Note: the returned `fps` field carries the wire's `fpsX100` value
/// (frame rate × 100) because the daemon decodes it that way; see the
/// crate delivery report for the suggested contract clarification.
pub fn decode_resize_config(payload: &[u8]) -> Result<ControlCommand, ProtocolError> {
    if payload.len() < 14 {
        return Err(truncated(14, payload.len()));
    }
    Ok(ControlCommand::ResizeConfig {
        width: u32::from(be_u16(payload, 0)),
        height: u32::from(be_u16(payload, 2)),
        dpi: u32::from(be_u16(payload, 4)),
        fps: u32::from(be_u16(payload, 6)),
        bitrate_kbps: be_u32(payload, 8),
        display_mode: payload[12],
        rotation: payload[13],
    })
}

// ----------------------------------------------------- INPUT_MOUSE (0x23)

fn mouse_action_id(action: MouseAction) -> u8 {
    match action {
        MouseAction::MoveAbs => 0,
        MouseAction::ButtonDown => 1,
        MouseAction::ButtonUp => 2,
        MouseAction::Scroll => 3,
        MouseAction::HoverExit => 4,
    }
}

/// Encodes an INPUT_MOUSE payload (25 bytes, infallible).
///
/// Layout: action `u8` (0=MoveAbs, 1=ButtonDown, 2=ButtonUp, 3=Scroll,
/// 4=HoverExit), x `f32`, y `f32`, buttons `u32`, actionButton `u32`,
/// hScroll `f32`, vScroll `f32` — big-endian. Cross-validated against
/// `OpalCastClientTestCodec.encodeMouseEvent` and
/// `OpalCastInputPayloads.decodeMouseEvent`.
pub fn encode_mouse_event(event: &MouseEvent) -> Vec<u8> {
    let mut out = Vec::with_capacity(25);
    out.push(mouse_action_id(event.action));
    out.extend_from_slice(&event.x.to_be_bytes());
    out.extend_from_slice(&event.y.to_be_bytes());
    out.extend_from_slice(&event.buttons.to_be_bytes());
    out.extend_from_slice(&event.action_button.to_be_bytes());
    out.extend_from_slice(&event.h_scroll.to_be_bytes());
    out.extend_from_slice(&event.v_scroll.to_be_bytes());
    out
}

/// Decodes an INPUT_MOUSE payload.
pub fn decode_mouse_event(payload: &[u8]) -> Result<MouseEvent, ProtocolError> {
    if payload.len() < 25 {
        return Err(truncated(25, payload.len()));
    }
    let action = match payload[0] {
        0 => MouseAction::MoveAbs,
        1 => MouseAction::ButtonDown,
        2 => MouseAction::ButtonUp,
        3 => MouseAction::Scroll,
        4 => MouseAction::HoverExit,
        other => return Err(invalid(format!("unknown mouse action {other}"))),
    };
    Ok(MouseEvent {
        action,
        x: be_f32(payload, 1),
        y: be_f32(payload, 5),
        buttons: be_u32(payload, 9),
        action_button: be_u32(payload, 13),
        h_scroll: be_f32(payload, 17),
        v_scroll: be_f32(payload, 21),
    })
}

// ----------------------------------------------------- INPUT_TOUCH (0x24)

fn touch_action_id(action: TouchAction) -> u8 {
    match action {
        TouchAction::Down => 0,
        TouchAction::Up => 1,
        TouchAction::Move => 2,
        TouchAction::Cancel => 3,
        TouchAction::PointerDown => 5,
        TouchAction::PointerUp => 6,
    }
}

/// Encodes an INPUT_TOUCH payload.
///
/// Layout: action `u8` (Android MotionEvent actions 0/1/2/3/5/6),
/// actionIndex `u8`, pointerCount `u8`, then per pointer: pointerId `u32`,
/// x `f32`, y `f32`, pressure `f32` (16 bytes each, big-endian). At most
/// [`MAX_TOUCH_POINTERS`] (16) pointers. Cross-validated against
/// `OpalCastClientTestCodec.encodeTouchEvent` and
/// `OpalCastInputPayloads.decodeTouchEvent`.
pub fn encode_touch_event(event: &TouchEvent) -> Result<Vec<u8>, ProtocolError> {
    if event.pointers.len() > MAX_TOUCH_POINTERS {
        return Err(invalid(format!(
            "too many touch pointers: {} (max {MAX_TOUCH_POINTERS})",
            event.pointers.len()
        )));
    }
    let action_index = u8::try_from(event.action_index).map_err(|_| {
        invalid(format!(
            "action_index {} exceeds the u8 wire field",
            event.action_index
        ))
    })?;
    let mut out = Vec::with_capacity(3 + 16 * event.pointers.len());
    out.push(touch_action_id(event.action));
    out.push(action_index);
    out.push(event.pointers.len() as u8);
    for pointer in &event.pointers {
        out.extend_from_slice(&pointer.pointer_id.to_be_bytes());
        out.extend_from_slice(&pointer.x.to_be_bytes());
        out.extend_from_slice(&pointer.y.to_be_bytes());
        out.extend_from_slice(&pointer.pressure.to_be_bytes());
    }
    Ok(out)
}

/// Decodes an INPUT_TOUCH payload.
pub fn decode_touch_event(payload: &[u8]) -> Result<TouchEvent, ProtocolError> {
    if payload.len() < 3 {
        return Err(truncated(3, payload.len()));
    }
    let action = match payload[0] {
        0 => TouchAction::Down,
        1 => TouchAction::Up,
        2 => TouchAction::Move,
        3 => TouchAction::Cancel,
        5 => TouchAction::PointerDown,
        6 => TouchAction::PointerUp,
        other => return Err(invalid(format!("unknown touch action {other}"))),
    };
    let action_index = u32::from(payload[1]);
    let count = usize::from(payload[2]);
    if count > MAX_TOUCH_POINTERS {
        return Err(invalid(format!("excessive touch pointerCount: {count}")));
    }
    if payload.len() < 3 + count * 16 {
        return Err(invalid(format!(
            "INPUT_TOUCH payload truncated for pointerCount={count}"
        )));
    }
    let mut pointers = Vec::with_capacity(count);
    for index in 0..count {
        let base = 3 + index * 16;
        pointers.push(TouchPointer {
            pointer_id: be_u32(payload, base),
            x: be_f32(payload, base + 4),
            y: be_f32(payload, base + 8),
            pressure: be_f32(payload, base + 12),
        });
    }
    Ok(TouchEvent {
        action,
        action_index,
        pointers,
    })
}

// ------------------------------------------------------- INPUT_KEY (0x25)

fn key_action_id(action: KeyAction) -> u8 {
    match action {
        KeyAction::Down => 0,
        KeyAction::Up => 1,
    }
}

/// Encodes an INPUT_KEY payload (13 bytes, infallible).
///
/// Layout: action `u8` (0=Down, 1=Up), androidKeyCode `u32`, metaState
/// `u32`, repeatCount `u32` — big-endian. Cross-validated against
/// `OpalCastClientTestCodec.encodeKeyEvent` and
/// `OpalCastInputPayloads.decodeKeyEvent`.
pub fn encode_key_event(event: &KeyEvent) -> Vec<u8> {
    let mut out = Vec::with_capacity(13);
    out.push(key_action_id(event.action));
    out.extend_from_slice(&event.android_key_code.to_be_bytes());
    out.extend_from_slice(&event.meta_state.to_be_bytes());
    out.extend_from_slice(&event.repeat_count.to_be_bytes());
    out
}

/// Decodes an INPUT_KEY payload.
pub fn decode_key_event(payload: &[u8]) -> Result<KeyEvent, ProtocolError> {
    if payload.len() < 13 {
        return Err(truncated(13, payload.len()));
    }
    let action = match payload[0] {
        0 => KeyAction::Down,
        1 => KeyAction::Up,
        other => return Err(invalid(format!("unknown key action {other}"))),
    };
    Ok(KeyEvent {
        action,
        android_key_code: be_u32(payload, 1),
        meta_state: be_u32(payload, 5),
        repeat_count: be_u32(payload, 9),
    })
}

// ------------------------------------------------------ INPUT_TEXT (0x26)

/// Encodes an INPUT_TEXT payload.
///
/// Layout: mode `u8` ([`TEXT_MODE_COMMIT_PASTE`] / [`TEXT_MODE_SET_CLIPBOARD_ONLY`]),
/// seq `u64`, then UTF-8 text. Cross-validated against
/// `OpalCastClientTestCodec.encodeTextEvent` and
/// `OpalCastInputPayloads.decodeTextEvent`.
pub fn encode_text_input(mode: u8, seq: u64, text: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(9 + text.len());
    out.push(mode);
    out.extend_from_slice(&seq.to_be_bytes());
    out.extend_from_slice(text.as_bytes());
    out
}

/// Decodes an INPUT_TEXT payload into `(mode, seq, text)`.
///
/// Invalid UTF-8 is replaced (matching the daemon's Java `String` decode).
pub fn decode_text_input(payload: &[u8]) -> Result<(u8, u64, String), ProtocolError> {
    if payload.len() < 9 {
        return Err(truncated(9, payload.len()));
    }
    Ok((
        payload[0],
        be_u64(payload, 1),
        String::from_utf8_lossy(&payload[9..]).into_owned(),
    ))
}

/// Encodes the INPUT_TEXT-with-PNG variant (frame flag
/// [`flag::CLIPBOARD_IMAGE_PNG`] set on the OPD1 frame).
///
/// Layout: mode `u8`, seq `u64`, then raw PNG bytes; the PNG is capped at
/// [`MAX_CLIPBOARD_IMAGE_BYTES`]. Cross-validated against
/// `OpalCastClientTestCodec.encodeImageClipboardEvent` and
/// `OpalCastInputPayloads.decodeImageClipboardEvent`.
pub fn encode_image_clipboard_input(
    mode: u8,
    seq: u64,
    png: &[u8],
) -> Result<Vec<u8>, ProtocolError> {
    if png.len() > MAX_CLIPBOARD_IMAGE_BYTES {
        return Err(ProtocolError::PayloadTooLarge(png.len()));
    }
    let mut out = Vec::with_capacity(9 + png.len());
    out.push(mode);
    out.extend_from_slice(&seq.to_be_bytes());
    out.extend_from_slice(png);
    Ok(out)
}

/// Decodes the INPUT_TEXT-with-PNG payload into `(mode, seq, png_bytes)`.
pub fn decode_image_clipboard_input(payload: &[u8]) -> Result<(u8, u64, Vec<u8>), ProtocolError> {
    if payload.len() < 9 {
        return Err(truncated(9, payload.len()));
    }
    let image_len = payload.len() - 9;
    if image_len > MAX_CLIPBOARD_IMAGE_BYTES {
        return Err(ProtocolError::PayloadTooLarge(image_len));
    }
    Ok((payload[0], be_u64(payload, 1), payload[9..].to_vec()))
}

// -------------------------------------------------- CLIPBOARD_PUSH (0x11)

/// Encodes a device-side text clipboard push (8-byte seq + UTF-8 body).
///
/// Mirrors `OpalCastInputPayloads.encodeClipboardPush`; used by mock
/// daemons and roundtrip tests (the real daemon sends this downlink).
pub fn encode_clipboard_push_text(seq: u64, text: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(8 + text.len());
    out.extend_from_slice(&seq.to_be_bytes());
    out.extend_from_slice(text.as_bytes());
    out
}

/// Encodes a device-side image clipboard push (8-byte seq + PNG body).
///
/// Mirrors `OpalCastInputPayloads.encodeClipboardImagePush`; send with frame
/// flag [`flag::CLIPBOARD_IMAGE_PNG`].
pub fn encode_clipboard_push_image(seq: u64, png: &[u8]) -> Result<Vec<u8>, ProtocolError> {
    if png.len() > MAX_CLIPBOARD_IMAGE_BYTES {
        return Err(ProtocolError::PayloadTooLarge(png.len()));
    }
    let mut out = Vec::with_capacity(8 + png.len());
    out.extend_from_slice(&seq.to_be_bytes());
    out.extend_from_slice(png);
    Ok(out)
}

/// Decodes a CLIPBOARD_PUSH payload with the frame's flag byte.
///
/// When `flags` carries [`flag::CLIPBOARD_IMAGE_PNG`] the body is raw PNG
/// ([`ClipboardPayload::png`]); otherwise it is UTF-8 text (invalid bytes
/// replaced, matching the daemon's Java `String` decode). Mirrors
/// `OpalCastClientTestCodec.decodeClipboardPush` / `decodeClipboardImagePush`.
pub fn decode_clipboard_push(flags: u8, payload: &[u8]) -> Result<ClipboardPayload, ProtocolError> {
    if payload.len() < 8 {
        return Err(truncated(8, payload.len()));
    }
    let seq = be_u64(payload, 0);
    let body = &payload[8..];
    if flags & flag::CLIPBOARD_IMAGE_PNG != 0 {
        if body.len() > MAX_CLIPBOARD_IMAGE_BYTES {
            return Err(ProtocolError::PayloadTooLarge(body.len()));
        }
        Ok(ClipboardPayload {
            seq,
            text: String::new(),
            png: Some(body.to_vec()),
        })
    } else {
        Ok(ClipboardPayload {
            seq,
            text: String::from_utf8_lossy(body).into_owned(),
            png: None,
        })
    }
}

// -------------------------------------------- FILE_TRANSFER_CHUNK (0x28)

/// Encodes a FILE_TRANSFER_CHUNK payload (client upload path).
///
/// Layout: transferId `u32`, chunkFlags `u8`; when
/// [`file_flag::START`]: fileNameLen `u16` + UTF-8 file name + totalSize
/// `u64`; when [`file_flag::DATA`]: the chunk bytes. Mirrors
/// `OpalCastClientTestCodec.encodeFileTransferStart` / `encodeFileTransferData`
/// cross-checked with `OpalCastFilePayloads.decodeFileTransferChunk`.
pub fn encode_file_transfer_chunk(chunk: &FileChunk) -> Result<Vec<u8>, ProtocolError> {
    let mut out = Vec::with_capacity(5 + chunk.file_name.len() + 8 + chunk.data.len());
    out.extend_from_slice(&chunk.transfer_id.to_be_bytes());
    out.push(chunk.flags);
    if chunk.flags & file_flag::START != 0 {
        let name = chunk.file_name.as_bytes();
        if name.len() > 0xFFFF {
            return Err(invalid(format!(
                "file name exceeds uint16 length: {} bytes",
                name.len()
            )));
        }
        out.extend_from_slice(&(name.len() as u16).to_be_bytes());
        out.extend_from_slice(name);
        out.extend_from_slice(&chunk.total_size.to_be_bytes());
    }
    if chunk.flags & file_flag::DATA != 0 {
        out.extend_from_slice(&chunk.data);
    }
    Ok(out)
}

/// Decodes a FILE_TRANSFER_CHUNK payload.
///
/// `file_name` / `total_size` are only populated for [`file_flag::START`]
/// chunks (matching the daemon: `""` and `0` otherwise).
pub fn decode_file_transfer_chunk(payload: &[u8]) -> Result<FileChunk, ProtocolError> {
    if payload.len() < 5 {
        return Err(truncated(5, payload.len()));
    }
    let transfer_id = be_u32(payload, 0);
    let flags = payload[4];
    let mut pos = 5usize;
    let (file_name, total_size) = if flags & file_flag::START != 0 {
        if payload.len() - pos < 2 {
            return Err(invalid(
                "FILE_TRANSFER_CHUNK START missing fileNameLen".to_owned(),
            ));
        }
        let name_len = usize::from(be_u16(payload, pos));
        pos += 2;
        if payload.len() - pos < name_len + 8 {
            return Err(invalid("FILE_TRANSFER_CHUNK START truncated".to_owned()));
        }
        let name = String::from_utf8_lossy(&payload[pos..pos + name_len]).into_owned();
        pos += name_len;
        let total = be_u64(payload, pos);
        pos += 8;
        (name, total)
    } else {
        (String::new(), 0u64)
    };
    let data = if flags & file_flag::DATA != 0 && payload.len() > pos {
        payload[pos..].to_vec()
    } else {
        Vec::new()
    };
    Ok(FileChunk {
        transfer_id,
        flags,
        file_name,
        total_size,
        data,
    })
}

// ---------------------------------------------- FILE_PULL_CHUNK (0x1C)

/// Encodes a FILE_PULL_CHUNK payload (device download path; also used by
/// mock daemons).
///
/// Layout: transferId `u32`, chunkFlags `u8`, totalSize `u64`,
/// nameLen `u16`, UTF-8 name/path, chunk bytes — big-endian, unlike
/// FILE_TRANSFER_CHUNK the name and total size appear on *every* chunk.
/// Mirrors `OpalCastFilePayloads.encodeFilePullChunk`.
pub fn encode_file_pull_chunk(chunk: &FileChunk) -> Result<Vec<u8>, ProtocolError> {
    let name = chunk.file_name.as_bytes();
    if name.len() > 0xFFFF {
        return Err(invalid(format!(
            "FILE_PULL_CHUNK nameOrPath exceeds uint16 length: {} bytes",
            name.len()
        )));
    }
    let total_len = 15 + name.len() + chunk.data.len();
    if total_len > MAX_PAYLOAD_LEN {
        return Err(ProtocolError::PayloadTooLarge(total_len));
    }
    let mut out = Vec::with_capacity(total_len);
    out.extend_from_slice(&chunk.transfer_id.to_be_bytes());
    out.push(chunk.flags);
    out.extend_from_slice(&chunk.total_size.to_be_bytes());
    out.extend_from_slice(&(name.len() as u16).to_be_bytes());
    out.extend_from_slice(name);
    out.extend_from_slice(&chunk.data);
    Ok(out)
}

/// Decodes a FILE_PULL_CHUNK payload into a contract [`FileChunk`]
/// (`file_name` carries the device-side name-or-path).
pub fn decode_file_pull_chunk(payload: &[u8]) -> Result<FileChunk, ProtocolError> {
    if payload.len() < 15 {
        return Err(truncated(15, payload.len()));
    }
    let transfer_id = be_u32(payload, 0);
    let flags = payload[4];
    let total_size = be_u64(payload, 5);
    let name_len = usize::from(be_u16(payload, 13));
    if payload.len() - 15 < name_len {
        return Err(invalid(format!(
            "FILE_PULL_CHUNK truncated nameOrPath: need {name_len}"
        )));
    }
    let file_name = String::from_utf8_lossy(&payload[15..15 + name_len]).into_owned();
    let data = payload[15 + name_len..].to_vec();
    Ok(FileChunk {
        transfer_id,
        flags,
        file_name,
        total_size,
        data,
    })
}

// -------------------------------------------- FILE_TRANSFER_ACK (0x13)

/// Encodes a FILE_TRANSFER_ACK payload.
///
/// Layout: transferId `u32`, status `u8` (see [`FILE_ACK_OK`] /
/// [`FILE_ACK_ERR`]), then UTF-8 path-or-error. Mirrors
/// `OpalCastFilePayloads.encodeFileTransferAck`.
pub fn encode_file_transfer_ack(transfer_id: u32, status: i32, path_or_error: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(5 + path_or_error.len());
    out.extend_from_slice(&transfer_id.to_be_bytes());
    out.push(status as u8);
    out.extend_from_slice(path_or_error.as_bytes());
    out
}

/// Decodes a FILE_TRANSFER_ACK payload into
/// `(transfer_id, status, path_or_error)`.
pub fn decode_file_transfer_ack(payload: &[u8]) -> Result<(u32, i32, String), ProtocolError> {
    if payload.len() < 5 {
        return Err(truncated(5, payload.len()));
    }
    Ok((
        be_u32(payload, 0),
        i32::from(payload[4]),
        String::from_utf8_lossy(&payload[5..]).into_owned(),
    ))
}

// ------------------------------------------------- PING/PONG (0x2F/0x1F)

/// Encodes a PING payload: the 8-byte big-endian ping id.
///
/// The macOS client uses the frame timestamp as the ping id, so callers can
/// pass [`crate::frame::current_timestamp_us()`]. Mirrors
/// `OpalCastSessionPayloads.encodePingPong`.
pub fn encode_ping(ping_id: u64) -> Vec<u8> {
    ping_id.to_be_bytes().to_vec()
}

/// Encodes a PONG payload (same layout as [`encode_ping`]; used by mock
/// daemons).
pub fn encode_pong(ping_id: u64) -> Vec<u8> {
    encode_ping(ping_id)
}

/// Decodes a PING or PONG payload into the ping id.
///
/// Reads the first 8 bytes; shorter payloads fail like the daemon's
/// `decodePingPong`.
pub fn decode_ping_pong(payload: &[u8]) -> Result<u64, ProtocolError> {
    if payload.len() < 8 {
        return Err(truncated(8, payload.len()));
    }
    Ok(be_u64(payload, 0))
}

// --------------------------------------------------- SYSTEM_ACTION (0x27)

/// Encodes a SYSTEM_ACTION payload: action `u8` + argument `i32`.
///
/// Mirrors `OpalCastClientTestCodec.encodeSystemAction` and
/// `OpalCastInputPayloads.decodeSystemAction`.
pub fn encode_system_action(action: u8, arg: i32) -> Vec<u8> {
    let mut out = Vec::with_capacity(5);
    out.push(action);
    out.extend_from_slice(&arg.to_be_bytes());
    out
}

/// Decodes a SYSTEM_ACTION payload into `(action, arg)`.
pub fn decode_system_action(payload: &[u8]) -> Result<(u8, i32), ProtocolError> {
    if payload.len() < 5 {
        return Err(truncated(5, payload.len()));
    }
    Ok((
        payload[0],
        i32::from_be_bytes([payload[1], payload[2], payload[3], payload[4]]),
    ))
}
