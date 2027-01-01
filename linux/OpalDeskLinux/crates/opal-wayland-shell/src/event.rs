//! Shell events reported to the integration layer.

/// Opaque identifier of a shell window.
///
/// Stable for the lifetime of a window; used to correlate
/// [`ShellEvent`](crate::ShellEvent) values with
/// [`WindowHandle`](crate::WindowHandle) instances.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct WindowId(pub(crate) u64);

impl WindowId {
    pub(crate) fn from_raw(raw: u64) -> Self {
        WindowId(raw)
    }

    /// Raw numeric id (useful for logging).
    pub fn raw(self) -> u64 {
        self.0
    }
}

/// Event produced by the Wayland shell and drained by
/// [`Shell::poll_events`](crate::Shell::poll_events) /
/// [`Shell::dispatch_blocking`](crate::Shell::dispatch_blocking).
///
/// Geometry semantics (kept consistent across the two geometry events):
///
/// - [`ShellEvent::Resized`] fires **only** when the logical (surface-local)
///   size changed (after the configure debounce). A pure scale change never
///   triggers it.
/// - [`ShellEvent::ScaleChanged`] fires when the compositor preferred scale
///   changed while the logical size stayed the same. Both events always
///   carry the committed **buffer (physical pixel)** dimensions after the
///   geometry change.
/// - If scale and logical size change at the same time (e.g. dragging a
///   window across outputs with different scales), [`ShellEvent::ScaleChanged`]
///   fires first (the scale is applied immediately) and
///   [`ShellEvent::Resized`] follows once the new size passes the debounce
///   window. Consumers should treat both as "refresh geometry now" and use
///   the carried buffer dimensions.
#[derive(Debug, Clone, PartialEq)]
pub enum ShellEvent {
    /// The window reached a stable (debounced) size and the new geometry has
    /// been committed. `width`/`height` are the committed **buffer (physical)
    /// pixel** dimensions; `fractional_scale` is the compositor's preferred
    /// scale (1.0 = 100%). The session layer should translate this into a
    /// `RESIZE_CONFIG` command.
    Resized {
        /// Window this event belongs to.
        window: WindowId,
        /// Buffer width in physical pixels.
        width: u32,
        /// Buffer height in physical pixels.
        height: u32,
        /// Compositor preferred fractional scale (1.0 = 100%).
        fractional_scale: f64,
    },
    /// The compositor preferred scale changed while the logical size stayed
    /// the same; the geometry has been re-applied and `width`/`height` are
    /// the new **buffer (physical pixel)** dimensions. Fires before
    /// [`ShellEvent::Resized`] when both change together.
    ScaleChanged {
        /// Window this event belongs to.
        window: WindowId,
        /// Buffer width in physical pixels after the scale change.
        width: u32,
        /// Buffer height in physical pixels after the scale change.
        height: u32,
        /// New compositor preferred fractional scale (1.0 = 100%).
        fractional_scale: f64,
    },
    /// The user / compositor requested closing the window (xdg_toplevel
    /// close event). The session should tear down and the shell window is
    /// expected to be closed by the integration layer.
    CloseRequested {
        /// Window this event belongs to.
        window: WindowId,
    },
    /// Server-side decoration negotiation finished.
    /// `server_side == false` means the shell falls back to its plain-color
    /// client decoration (no server title bar).
    DecorationMode {
        /// Window this event belongs to.
        window: WindowId,
        /// Whether the compositor draws server-side decorations.
        server_side: bool,
    },
    /// Non-fatal problem (e.g. a dmabuf frame whose format/modifier pair is
    /// not supported by the compositor and had to be dropped). Reported at
    /// most once per failure category per window.
    Error {
        /// Window this event belongs to (zero for shell-wide errors).
        window: WindowId,
        /// Human readable description.
        message: String,
    },
}
