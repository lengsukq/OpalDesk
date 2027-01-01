//! Input mapping and IME text bridge for the OpalDesk Linux client.
//!
//! Owner: Agent I (Wave 2) — `docs/LINUX_AGENT_TASK_SPLIT.md` §5.6.
//!
//! This crate is a **pure** mapping/policy layer: it never touches Wayland,
//! sockets, or threads directly. The `opaldesk-linux` binary bridges raw
//! compositor events (`wl_pointer`, `wl_touch`, `wl_keyboard`,
//! `zwp_text_input_v3`) into the functions below and forwards the returned
//! [`ControlCommand`]s to the session layer, which encodes them as
//! `INPUT_MOUSE`/`INPUT_TOUCH`/`INPUT_KEY`/`INPUT_TEXT` frames via
//! `opalcast-protocol`.
//!
//! Module map:
//!
//! - [`keycode`] — Linux evdev keycode → Android `KeyEvent` keycode table
//!   (ported from the macOS client's `KeyCodeMapper.swift`).
//! - [`meta`] — modifier state → Android `metaState` synthesis
//!   (`KMETA_*` constants aligned with `android.view.KeyEvent`).
//! - [`coords`] — aspect-fit surface → phone-stream coordinate mapping with
//!   letterbox/pillarbox clamping (port of `CoordinateMapper.swift`).
//! - [`mouse`] — pointer events → [`ControlCommand::SendMouse`].
//! - [`touch`] — multi-touch sequences → [`ControlCommand::SendTouch`].
//! - [`route`] — keyboard routing policy and the stateful
//!   [`KeyboardRouter`] (port of `ImeKeyRoutingPolicy.swift`): printable
//!   characters and IME commits → [`ControlCommand::SendText`], control keys
//!   and shortcut chords → [`ControlCommand::SendKey`], focus-related
//!   text-input policy helpers, and IME candidate anchor rects.
//!
//! The only dependency is the frozen [`opal_contract`] crate; the optional
//! `xkbcommon` dependency stays commented out in `Cargo.toml` (the keycode
//! table is hand-ported, no libxkbcommon runtime dependency).

#![forbid(unsafe_code)]
#![deny(missing_docs)]

pub mod coords;
pub mod keycode;
pub mod meta;
pub mod mouse;
pub mod route;
pub mod touch;

pub use coords::CanvasGeometry;
pub use meta::ModifierState;
pub use mouse::map_button;
pub use route::KeyboardRouter;
pub use touch::TouchTracker;

/// `mode` values for [`ControlCommand::SendText`].
///
/// The wire constants are owned by the daemon's `INPUT_TEXT` payload; the
/// Linux client only ever sends the commit/paste mode.
pub mod text_mode {
    /// Commit the text into the focused field (COMMIT_PASTE).
    pub const COMMIT_PASTE: u8 = 0;
    /// Store the text on the device clipboard only (SET_CLIPBOARD_ONLY).
    pub const SET_CLIPBOARD_ONLY: u8 = 1;
}
