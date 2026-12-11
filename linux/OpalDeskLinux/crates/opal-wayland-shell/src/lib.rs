//! Native Wayland window shell for the OpalDesk Linux client.
//!
//! Owner: Agent W (Wave 1) — `docs/LINUX_AGENT_TASK_SPLIT.md` §5.4.
//!
//! Responsibilities: `xdg_toplevel` lifecycle (create/close/title/min-size),
//! server-first `xdg-decoration` with a plain-color client fallback,
//! fractional-scale-v1 + viewporter scaling, `linux-dmabuf-v1` direct attach
//! of [`DmabufFrame`](opal_contract::DmabufFrame) (modifier negotiation) and
//! SHM `wl_buffer` fallback attach of
//! [`ShmFrame`](opal_contract::ShmFrame), a `wl_surface.frame` callback
//! vblank-locked submit loop with a single newest-frame slot, resize
//! reporting, and a built-in test pattern source for decoder-less bring-up.
//!
//! # Architecture
//!
//! The crate is split so that every decision is pure and unit-tested while
//! the Wayland plumbing (compile-checked only; CI has no compositor) stays
//! thin:
//!
//! - [`queue::LatestFrameSlot`] — single-slot newest-frame queue shared by
//!   the decode thread and the commit thread (old frames dropped + counted).
//! - [`debounce::ResizeDebouncer`] — reports configure sizes only once they
//!   stopped changing (feeds the session layer's `RESIZE_CONFIG`).
//! - [`geometry`] — committed logical-size sharing with
//!   [`WindowHandle`](crate::WindowHandle) clones (`current_logical_size`)
//!   and min/max size-bound decisions (`set_size_bounds`).
//! - [`pacing::FramePacer`] — vblank tick measurement + optional commit cap.
//! - [`scaling`] — fractional-scale buffer math and per-commit plan.
//! - [`dmabuf`] — dmabuf capability tracking and plane layout planning.
//! - [`shm`] — SHM frame validation before the pool copy.
//! - [`test_pattern::TestPatternSource`] — animated gradient + frame number
//!   overlay, usable without a decoder.
//! - [`shell::Shell`] — connection, windows, event dispatch, present loop.
//!
//! # Typical integration
//!
//! ```no_run
//! use opal_contract::DecodedFrame;
//! use opal_wayland_shell::{Shell, ShellEvent, WindowConfig};
//!
//! # fn main() -> Result<(), opal_wayland_shell::ShellError> {
//! let mut shell = Shell::new()?;
//! let window = shell.create_window(WindowConfig {
//!     title: "OpalDesk".into(),
//!     test_pattern: true,
//!     ..WindowConfig::default()
//! })?;
//!
//! // Decoder thread: window.present(DecodedFrame::Shm(frame));
//! loop {
//!     for event in shell.dispatch_blocking()? {
//!         match event {
//!             ShellEvent::Resized { width, height, .. } => {
//!                 let _ = (width, height); // -> session RESIZE_CONFIG
//!             }
//!             ShellEvent::CloseRequested { .. } => return Ok(()),
//!             _ => {}
//!         }
//!     }
//! }
//! # }
//! ```
//!
//! # Logging
//!
//! Diagnostics are written to stderr with `OPALDESK_LINUX_` prefixed
//! uppercase tags (e.g. `OPALDESK_LINUX_SHELL:`) to match the daemon's
//! `OPALDESK_*` style for journalctl cross-checking.

#![deny(missing_docs)]
#![forbid(unsafe_code)]

/// Emit one `OPALDESK_LINUX_<TAG>: <message>` line on stderr.
macro_rules! opal_log {
    ($tag:literal, $fmt:literal, $($arg:tt)*) => {{
        eprintln!(concat!("OPALDESK_LINUX_", $tag, ": ", $fmt), $($arg)*);
    }};
}

pub mod debounce;
pub mod dmabuf;
pub mod error;
pub mod event;
pub mod geometry;
pub mod pacing;
pub mod queue;
pub mod scaling;
pub mod shell;
pub mod shm;
pub mod test_pattern;

pub use crate::debounce::ResizeDebouncer;
pub use crate::dmabuf::{
    attach_plan, fourcc, fourcc_code, plane_count, DmabufCaps, Plane, PlaneLayout,
    DRM_FORMAT_MOD_INVALID, DRM_FORMAT_MOD_LINEAR,
};
pub use crate::error::ShellError;
pub use crate::event::{ShellEvent, WindowId};
pub use crate::geometry::{normalize_bounds, should_apply_bounds, LogicalSizeCell, SizeBounds};
pub use crate::pacing::FramePacer;
pub use crate::queue::{FrameQueueStats, LatestFrameSlot, PushOutcome};
pub use crate::scaling::{
    buffer_dimensions, commit_scaling, fractional_scale_from_units, CommitScaling,
    FRACTIONAL_SCALE_DENOMINATOR, OPALDESK_APP_ID,
};
pub use crate::shell::{window_for_surface, FrameReceipt, Shell, WindowConfig, WindowHandle};
pub use crate::shm::shm_frame_ok;
pub use crate::test_pattern::TestPatternSource;

/// `wl_surface` identity exposed by [`WindowHandle::surface_id`](crate::WindowHandle::surface_id);
/// re-exported so the input bridge can route without an extra import path.
pub use wayland_client::backend::ObjectId;

// Convenience re-exports of the contract types this crate consumes, so the
// integration layer can pull everything from one place.
pub use opal_contract::{DecodedFrame, DmabufFrame, ShmFormat, ShmFrame};
