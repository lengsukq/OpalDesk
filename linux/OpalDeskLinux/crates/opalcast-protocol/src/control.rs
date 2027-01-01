//! [`ControlCommand`] → OPD1 uplink [`WireFrame`] mapping.
//!
//! A thin convenience layer over the payload codecs so the session layer
//! never has to touch raw bytes. Semantic decisions that could not be fully
//! cross-validated against the reading list are documented inline and
//! flagged in the crate delivery report:
//!
//! - `ClipboardPush` rides INPUT_TEXT (mode = clipboard-only), matching the
//!   macOS client's `inputText` / `inputImage` builders; the daemon's
//!   CLIPBOARD_PUSH type is device→client only.
//! - `SetAudioEnabled` rides SYSTEM_ACTION with the daemon's
//!   `SYS_SET_AUDIO_ENABLED` action id (inferred mapping).
//! - `Disconnect` has no wire frame; the session closes the transport.
//! - `SendText` uses seq `0` (the contract carries no seq field and the
//!   daemon does not correlate text sequence numbers).

use bytes::Bytes;
use opal_contract::{flag, frame_type, ControlCommand, WireFrame};

use crate::binary_payloads::{
    encode_file_transfer_chunk, encode_image_clipboard_input, encode_key_event, encode_mouse_event,
    encode_ping, encode_resize_config, encode_system_action, encode_text_input, encode_touch_event,
    TEXT_MODE_SET_CLIPBOARD_ONLY,
};
use crate::error::ProtocolError;
use crate::frame::HEADER_SIZE;
use crate::json_payloads::{encode_file_op_request, encode_window_action};

/// Daemon frame type `TYPE_FILE_OP_REQUEST = 0x33`, used by
/// [`ControlCommand::FileOpRequest`].
///
/// Missing from the frozen `opal_contract::frame_type` module; defined here
/// pending the scheduler's contract update (see delivery report).
pub const FRAME_TYPE_FILE_OP_REQUEST: u8 = 0x33;

/// Daemon system action `SYS_HOME`.
pub const SYS_HOME: u8 = 1;
/// Daemon system action `SYS_BACK`.
pub const SYS_BACK: u8 = 2;
/// Daemon system action `SYS_RECENTS`.
pub const SYS_RECENTS: u8 = 3;
/// Daemon system action `SYS_TOGGLE_DISPLAY_MODE`.
pub const SYS_TOGGLE_DISPLAY_MODE: u8 = 4;
/// Daemon system action `SYS_TOGGLE_BLACKOUT`.
pub const SYS_TOGGLE_BLACKOUT: u8 = 5;
/// Daemon system action `SYS_ROTATE_CW`.
pub const SYS_ROTATE_CW: u8 = 6;
/// Daemon system action `SYS_SET_AUDIO_ENABLED` (arg `0`/`1`).
pub const SYS_SET_AUDIO_ENABLED: u8 = 7;
/// Daemon system action `SYS_DISCONNECT`.
pub const SYS_DISCONNECT: u8 = 8;

/// Encodes a [`ControlCommand`] as an uplink [`WireFrame`].
///
/// `timestamp_us` stamps the frame; for [`ControlCommand::Ping`] it doubles
/// as the 8-byte ping id (the macOS client's convention).
///
/// Returns `Ok(None)` for [`ControlCommand::Disconnect`] because the daemon
/// has no disconnect frame — the session layer closes the transport
/// instead. Everything else yields `Ok(Some(frame))`.
pub fn encode_control(
    cmd: &ControlCommand,
    timestamp_us: u64,
) -> Result<Option<WireFrame>, ProtocolError> {
    let frame = |ty: u8, flags: u8, payload: Vec<u8>| WireFrame {
        ty,
        flags,
        timestamp_us,
        payload: Bytes::from(payload),
    };
    match cmd {
        ControlCommand::ResizeConfig {
            width,
            height,
            dpi,
            fps,
            bitrate_kbps,
            display_mode,
            rotation,
        } => {
            // Contract caveat: the daemon reads the wire field as `fpsX100`,
            // so `fps` must carry frame rate × 100 (e.g. 6000 for 60 fps).
            let payload = encode_resize_config(
                *width,
                *height,
                *dpi,
                *fps,
                *bitrate_kbps,
                *display_mode,
                *rotation,
            )?;
            Ok(Some(frame(frame_type::RESIZE_CONFIG, 0, payload)))
        }
        ControlCommand::RequestIdr => Ok(Some(frame(frame_type::REQUEST_IDR, 0, Vec::new()))),
        ControlCommand::Ping => Ok(Some(frame(frame_type::PING, 0, encode_ping(timestamp_us)))),
        ControlCommand::Disconnect => Ok(None),
        ControlCommand::SetAudioEnabled(enabled) => Ok(Some(frame(
            frame_type::SYSTEM_ACTION,
            0,
            encode_system_action(SYS_SET_AUDIO_ENABLED, i32::from(*enabled)),
        ))),
        ControlCommand::SendMouse(event) => Ok(Some(frame(
            frame_type::INPUT_MOUSE,
            0,
            encode_mouse_event(event),
        ))),
        ControlCommand::SendTouch(event) => Ok(Some(frame(
            frame_type::INPUT_TOUCH,
            0,
            encode_touch_event(event)?,
        ))),
        ControlCommand::SendKey(event) => Ok(Some(frame(
            frame_type::INPUT_KEY,
            0,
            encode_key_event(event),
        ))),
        ControlCommand::SendText { text, mode } => Ok(Some(frame(
            frame_type::INPUT_TEXT,
            0,
            encode_text_input(*mode, 0, text),
        ))),
        ControlCommand::ClipboardPush(payload) => match payload.png.as_deref() {
            Some(png) => Ok(Some(frame(
                frame_type::INPUT_TEXT,
                flag::CLIPBOARD_IMAGE_PNG,
                encode_image_clipboard_input(TEXT_MODE_SET_CLIPBOARD_ONLY, payload.seq, png)?,
            ))),
            None => Ok(Some(frame(
                frame_type::INPUT_TEXT,
                0,
                encode_text_input(TEXT_MODE_SET_CLIPBOARD_ONLY, payload.seq, &payload.text),
            ))),
        },
        ControlCommand::FileTransferChunk(chunk) => Ok(Some(frame(
            frame_type::FILE_TRANSFER_CHUNK,
            0,
            encode_file_transfer_chunk(chunk)?,
        ))),
        ControlCommand::FileOpRequest(request) => Ok(Some(frame(
            FRAME_TYPE_FILE_OP_REQUEST,
            0,
            encode_file_op_request(request),
        ))),
        ControlCommand::ListApps => Ok(Some(frame(frame_type::LIST_APPS, 0, Vec::new()))),
        ControlCommand::WindowAction(action) => Ok(Some(frame(
            frame_type::WINDOW_ACTION,
            0,
            encode_window_action(action)?,
        ))),
    }
}

/// Smallest legal frame on the wire (header only); exposed for callers that
/// pre-size buffers. Re-exported constant, see [`crate::frame::HEADER_SIZE`].
pub const MIN_FRAME_SIZE: usize = HEADER_SIZE;
