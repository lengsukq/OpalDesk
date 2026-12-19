//! Wayland window shell: `xdg_toplevel` lifecycle, decorations, fractional
//! scaling, dmabuf/SHM present loop, single newest-frame slot.
//!
//! Real-compositor paths are compile-checked only (CI has no Wayland
//! compositor); all decision logic lives in the pure modules
//! ([`queue`], [`debounce`], [`pacing`], [`scaling`], [`dmabuf`], [`shm`],
//! [`test_pattern`]) and is unit-tested there.

use std::collections::HashMap;
use std::io::ErrorKind;
use std::os::fd::AsFd;
use std::sync::{Arc, Mutex};
use std::time::Instant;

use wayland_client::backend::{ObjectId, WaylandError};
use wayland_client::globals::{registry_queue_init, GlobalListContents};
use wayland_client::protocol::{
    wl_buffer, wl_callback, wl_compositor, wl_registry, wl_shm, wl_surface,
};
use wayland_client::{Connection, Dispatch, EventQueue, Proxy, QueueHandle, WEnum};

use wayland_protocols::wp::fractional_scale::v1::client::{
    wp_fractional_scale_manager_v1, wp_fractional_scale_v1,
};
use wayland_protocols::wp::linux_dmabuf::zv1::client::{
    zwp_linux_buffer_params_v1, zwp_linux_dmabuf_feedback_v1,
};
use wayland_protocols::wp::viewporter::client::{wp_viewport, wp_viewporter};
use wayland_protocols::xdg::decoration::zv1::client::{
    zxdg_decoration_manager_v1, zxdg_toplevel_decoration_v1,
};
use wayland_protocols::xdg::shell::client::{xdg_surface, xdg_toplevel, xdg_wm_base};

use smithay_client_toolkit::dmabuf::{DmabufFeedback, DmabufHandler, DmabufState};
use smithay_client_toolkit::shm::slot::SlotPool;
use smithay_client_toolkit::shm::{Shm, ShmHandler};

use opal_contract::{DecodedFrame, DmabufFrame, ShmFormat, ShmFrame};

use crate::debounce::ResizeDebouncer;
use crate::dmabuf::{attach_plan, DmabufCaps, PlaneLayout};
use crate::error::ShellError;
use crate::event::{ShellEvent, WindowId};
use crate::geometry::{normalize_bounds, LogicalSizeCell, SizeBounds};
use crate::pacing::FramePacer;
use crate::queue::{FrameQueueStats, LatestFrameSlot, PushOutcome};
use crate::scaling::{
    commit_scaling, fractional_scale_from_units, video_fit_plan, FALLBACK_COLOR, OPALDESK_APP_ID,
};
use crate::shm::shm_frame_ok;
use crate::test_pattern::TestPatternSource;

// ===== Public configuration & handle types =====

/// Configuration for a new shell window.
#[derive(Debug, Clone)]
pub struct WindowConfig {
    /// Window title (xdg_toplevel.set_title).
    pub title: String,
    /// Wayland app id (xdg_toplevel.set_app_id). Defaults to
    /// `io.github.lengsukq.opaldesk.linux`.
    pub app_id: String,
    /// Initial logical (surface-local) size in pixels.
    pub initial_logical_size: (u32, u32),
    /// Optional minimum logical size (xdg_toplevel.set_min_size).
    pub min_logical_size: Option<(u32, u32)>,
    /// Optional commit-rate cap (frames per second); `None` commits on every
    /// vblank tick.
    pub max_fps: Option<u32>,
    /// Configure-size debounce window in milliseconds (a resize is reported
    /// once the proposed size stayed stable this long).
    pub resize_debounce_ms: u64,
    /// Enable the built-in animated test pattern (renders whenever no
    /// decoded frame is queued; for decoder-less bring-up).
    pub test_pattern: bool,
}

impl Default for WindowConfig {
    /// Placeholder defaults. Note on `initial_logical_size` (G2): the
    /// integration layer MUST always supply the negotiated size — the
    /// coordinator computes it from the stream request (desktop = HELLO
    /// stream size). This placeholder is never relied upon by the client
    /// itself.
    fn default() -> Self {
        WindowConfig {
            title: "OpalDesk".to_string(),
            app_id: OPALDESK_APP_ID.to_string(),
            initial_logical_size: (1280, 720),
            min_logical_size: None,
            max_fps: None,
            resize_debounce_ms: 120,
            test_pattern: false,
        }
    }
}

/// Receipt returned by [`WindowHandle::present`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameReceipt {
    /// Sequence number assigned to the pushed frame.
    pub seq: u64,
    /// Total frames dropped (superseded) by the slot so far.
    pub dropped_total: u64,
}

/// Thread-safe handle to one shell window.
///
/// Cheap to clone; [`present`](WindowHandle::present) may be called from the
/// decode thread while the shell event loop runs elsewhere.
#[derive(Clone)]
pub struct WindowHandle {
    id: WindowId,
    surface_id: ObjectId,
    queue: Arc<LatestFrameSlot>,
    /// Committed logical (surface-local) size, written by the shell pump on
    /// every applied geometry; read by [`WindowHandle::current_logical_size`].
    logical: std::sync::Arc<LogicalSizeCell>,
    commands: Arc<Mutex<Vec<CommandEntry>>>,
}

impl WindowHandle {
    /// Opaque window id (matches [`ShellEvent`] `window` fields).
    pub fn id(&self) -> WindowId {
        self.id
    }

    /// [`ObjectId`] of this window's `wl_surface`.
    ///
    /// Input bridges compare this against the surface carried by
    /// `wl_pointer` / `wl_keyboard` events to route input to the owning
    /// window (`ObjectId` equality is exact: two values only compare equal
    /// when they represent the same protocol object, per the wayland-backend
    /// contract). The id stays valid until the window is destroyed.
    pub fn surface_id(&self) -> ObjectId {
        self.surface_id.clone()
    }

    /// Whether this window owns the given surface (input-routing helper;
    /// equivalent to `self.surface_id() == *surface` without cloning).
    pub fn owns_surface(&self, surface: &ObjectId) -> bool {
        self.surface_id == *surface
    }

    /// Queue the newest decoded frame for presentation.
    ///
    /// Only the newest frame is kept: if the commit loop has not drained the
    /// previous frame yet, it is dropped and counted (macOS-style backlog
    /// policy). The frame is presented on the next `wl_surface.frame`
    /// callback, keeping commits vblank-locked.
    pub fn present(&self, frame: DecodedFrame) -> FrameReceipt {
        let outcome = self.queue.push(frame);
        let seq = match outcome {
            PushOutcome::Queued { seq } => seq,
            PushOutcome::Superseded { queued_seq, .. } => queued_seq,
        };
        FrameReceipt {
            seq,
            dropped_total: self.queue.stats().dropped,
        }
    }

    /// Queue snapshot (pushes / drops / presents counters).
    pub fn queue_stats(&self) -> FrameQueueStats {
        self.queue.stats()
    }

    /// Current committed logical (surface-local) size of the window.
    ///
    /// The value is the shell pump's last applied geometry: seeded with
    /// `WindowConfig.initial_logical_size` at creation and updated on every
    /// committed configure/rescale (including the initial first-configure
    /// paint). Reading it yields the REAL window size — the session layer
    /// must use this (not a seeded HELLO default) for the first
    /// `RESIZE_CONFIG` after connect.
    ///
    /// This is a lock-and-copy snapshot, safe from any thread.
    pub fn current_logical_size(&self) -> (u32, u32) {
        self.logical.get()
    }

    /// Set or clear `xdg_toplevel` min/max logical sizes.
    ///
    /// - `Some((min, max))`: requests the bounds from the compositor. The
    ///   pair is normalized first ([`crate::geometry::normalize_bounds`]):
    ///   any zero dimension clears the bounds and `min > max` raises the
    ///   max to the min. Compositors may ignore or partially honor bounds
    ///   (per spec they are advisory); a rejection is expected, observable
    ///   behaviour, not an error.
    /// - `None`: clears both bounds (`set_min_size(0,0)` + `set_max_size(0,0)`).
    ///
    /// Applied on the next pump iteration via the shared command channel
    /// (like `set_title` / `set_fullscreen`).
    pub fn set_size_bounds(&self, bounds: Option<SizeBounds>) {
        let normalized = normalize_bounds(bounds);
        if normalized.is_none() && bounds.is_some() {
            opal_log!(
                "SHELL",
                "set_size_bounds: dropping illegal bounds {:?}",
                bounds
            );
        }
        self.push_command(WindowCommand::SetSizeBounds(normalized));
    }

    /// Update the window title (applied on the next commit).
    pub fn set_title(&self, title: String) {
        self.push_command(WindowCommand::SetTitle(title));
    }

    /// Ask the shell to destroy the window (client-initiated close).
    pub fn request_close(&self) {
        self.push_command(WindowCommand::Close);
    }

    /// Enter/leave `xdg_toplevel` fullscreen (runtime window command via
    /// the shared command channel; applied on the next pump iteration).
    ///
    /// The compositor answers with a configure proposing the output size;
    /// the resize flows back as [`ShellEvent::Resized`] (debounced) so the
    /// integration layer can send an updated RESIZE_CONFIG.
    pub fn set_fullscreen(&self, fullscreen: bool) {
        self.push_command(WindowCommand::SetFullscreen(fullscreen));
    }

    /// Enter/leave `xdg_toplevel` maximized (runtime window command).
    pub fn set_maximized(&self, maximized: bool) {
        self.push_command(WindowCommand::SetMaximized(maximized));
    }

    fn push_command(&self, cmd: WindowCommand) {
        let mut cmds = self
            .commands
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        cmds.push(CommandEntry { id: self.id.0, cmd });
    }
}

/// Route a surface [`ObjectId`] (e.g. from a `wl_pointer` enter/motion
/// event) to its owning [`WindowHandle`].
///
/// Returns the first matching handle; distinct windows always have distinct
/// surface ids (guaranteed by the wayland-backend ObjectId equality
/// contract). Returns `None` when no window owns the surface (e.g. the
/// pointer is over a foreign surface such as the shell's own decorations).
pub fn window_for_surface(handles: &[WindowHandle], surface: &ObjectId) -> Option<WindowHandle> {
    handles.iter().find(|h| h.owns_surface(surface)).cloned()
}

// ===== Internal command plumbing (WindowHandle -> Shell) =====

#[derive(Debug)]
enum WindowCommand {
    SetTitle(String),
    Close,
    /// `xdg_toplevel.set_fullscreen` / `unset_fullscreen` (`None` surface:
    /// the compositor picks the target output).
    SetFullscreen(bool),
    /// `xdg_toplevel.set_maximized` / `unset_maximized`.
    SetMaximized(bool),
    /// `xdg_toplevel.set_min_size` + `set_max_size`; `None` clears both
    /// (0 is the protocol's "unset" marker).
    SetSizeBounds(Option<SizeBounds>),
}

#[derive(Debug)]
struct CommandEntry {
    id: u64,
    cmd: WindowCommand,
}

// ===== Dispatch user data =====

#[derive(Debug, Clone, Copy)]
struct WindowData {
    id: u64,
}

#[derive(Debug, Clone, Copy)]
struct FrameCbData {
    window: u64,
}

/// User data for globals bound by the shell itself (not via sctk).
#[derive(Debug, Clone, Copy)]
struct ShellBind;

// ===== Per-window Wayland state =====

struct WindowState {
    id: u64,
    surface: wl_surface::WlSurface,
    xdg_surface: xdg_surface::XdgSurface,
    toplevel: xdg_toplevel::XdgToplevel,
    decoration: Option<zxdg_toplevel_decoration_v1::ZxdgToplevelDecorationV1>,
    viewport: Option<wp_viewport::WpViewport>,
    fractional: Option<wp_fractional_scale_v1::WpFractionalScaleV1>,
    pool: SlotPool,
    queue: Arc<LatestFrameSlot>,
    test_pattern: Option<TestPatternSource>,

    /// Committed logical (surface-local) size.
    logical: (u32, u32),
    /// Shared cell mirror of `logical` (written on every applied geometry so
    /// `WindowHandle::current_logical_size` can read it from any thread).
    logical_cell: Arc<LogicalSizeCell>,
    /// Last bounds applied through `WindowCommand::SetSizeBounds` (dedup).
    bounds: Option<SizeBounds>,
    /// Buffer dimensions implied by the last applied geometry.
    buffer_dims: (u32, u32),
    /// Current fractional scale (1.0 until preferred_scale arrives).
    scale: f64,
    /// `wl_surface.preferred_buffer_scale` fallback (no fractional protocol).
    integer_scale: i32,
    /// Last buffer_scale actually set on the surface (avoid churn).
    last_buffer_scale: i32,

    /// Latest unacknowledged xdg_surface.configure serial.
    need_ack: Option<u32>,
    /// Last size proposal seen from xdg_toplevel.configure (dedup).
    last_proposal: (u32, u32),
    /// Debounced configure sizes.
    debounce: ResizeDebouncer,
    /// Vblank pacing gate.
    pacer: FramePacer,

    /// dmabuf wl_buffers awaiting compositor release.
    in_flight_dmabuf: Vec<wl_buffer::WlBuffer>,
    /// Whether the first configure has been applied (initial paint done).
    painted: bool,
    /// Set when preferred_scale changed and geometry must be re-applied.
    needs_rescale: bool,
    /// Fullscreen requested before the first configure was acked: KWin
    /// (and possibly other compositors) intermittently ignore
    /// `set_fullscreen` sent prior to the initial configure/ack handshake,
    /// so the state is stashed here and re-asserted right after the first
    /// configure is applied.
    pending_fullscreen: Option<bool>,
    /// Same deferral for the maximized state.
    pending_maximized: Option<bool>,
    /// Reported "dmabuf unsupported" once per window.
    dmabuf_error_reported: bool,
    /// Reported "bad shm frame" once per window.
    shm_error_reported: bool,
    /// Server-side decoration active (from xdg_decoration configure).
    server_side_decor: bool,
}

impl WindowState {
    /// Effective fractional scale for `commit_scaling` (only when the
    /// fractional protocol is bound; it requires the viewporter).
    fn fractional_enabled(&self) -> Option<f64> {
        self.fractional.as_ref().map(|_| self.scale)
    }

    fn request_frame_cb(&self, qh: &QueueHandle<ShellState>) {
        self.surface.frame(qh, FrameCbData { window: self.id });
    }
}

// ===== Shell state (single Dispatch target) =====

struct ShellState {
    conn: Connection,
    compositor: wl_compositor::WlCompositor,
    shm: Shm,
    dmabuf: DmabufState,
    dmabuf_caps: DmabufCaps,
    xdg_wm_base: Option<xdg_wm_base::XdgWmBase>,
    viewporter: Option<wp_viewporter::WpViewporter>,
    fractional_manager: Option<wp_fractional_scale_manager_v1::WpFractionalScaleManagerV1>,
    decoration_manager: Option<zxdg_decoration_manager_v1::ZxdgDecorationManagerV1>,
    windows: HashMap<u64, WindowState>,
    events: Vec<ShellEvent>,
    next_window_id: u64,
    start: Instant,
    /// Bound globals snapshot (interface -> (global name, version)) for
    /// diagnostics and removal tracking.
    globals: HashMap<String, (u32, u32)>,
}

/// What the next commit should carry.
enum CommitAction {
    /// Re-apply geometry at the given logical size (and emit an event).
    Geometry((u32, u32), Emit),
    /// Present newest queued content (frame / test pattern / nothing).
    Repaint,
    /// Empty commit (keeps the frame callback loop alive).
    Empty,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Emit {
    Resized,
    ScaleChanged,
    None,
}

enum PendingContent {
    Dmabuf {
        frame: DmabufFrame,
        layout: PlaneLayout,
    },
    Shm(ShmFrame),
    Solid,
}

fn zwp_params_flags_empty() -> zwp_linux_buffer_params_v1::Flags {
    zwp_linux_buffer_params_v1::Flags::empty()
}

/// Applies the aspect-fit viewport destination and centered window geometry
/// for one video frame (logical pixels).
///
/// Without an explicit `set_destination`, the viewporter spec makes the
/// surface size become the *source* rectangle size — a 1920x1080 stream on a
/// 1280x720-logical window would then commit a 1.5x oversized surface whose
/// bottom (the streamed dock) falls off the visible screen (observed on
/// device at fractional scale 1.5). Setting the destination to the fitted
/// size and anchoring `set_window_geometry` at the centered origin keeps the
/// committed surface exactly the letterboxed stream rectangle inside the
/// configured window — matching `opal_input::CanvasGeometry::content_rect`,
/// the input mapper's assumption.
fn apply_video_fit(
    xdg_surface: &xdg_surface::XdgSurface,
    vp: &wp_viewport::WpViewport,
    logical: (u32, u32),
    frame_w: u32,
    frame_h: u32,
) {
    let fit = video_fit_plan(logical, (frame_w, frame_h));
    vp.set_destination(fit.destination.0 as i32, fit.destination.1 as i32);
    xdg_surface.set_window_geometry(
        fit.geometry_origin.0,
        fit.geometry_origin.1,
        fit.destination.0 as i32,
        fit.destination.1 as i32,
    );
}

impl ShellState {
    fn now_ms(&self) -> u64 {
        self.start.elapsed().as_millis() as u64
    }

    fn push_event(&mut self, event: ShellEvent) {
        self.events.push(event);
    }

    /// Decide what the next commit should be (borrows the window briefly).
    /// Does NOT record a vblank tick — callers do that explicitly.
    fn decide_next_commit(&mut self, id: u64, now_ms: u64) -> Option<CommitAction> {
        if let Some(geometry) = self.take_geometry_update(id, now_ms) {
            return Some(geometry);
        }
        let w = self.windows.get_mut(&id)?;
        if w.pacer.should_commit(now_ms) {
            w.pacer.record_commit(now_ms);
            Some(CommitAction::Repaint)
        } else {
            Some(CommitAction::Empty)
        }
    }

    /// Consume any pending geometry update (debounced resize or rescale).
    /// Returns `None` when the geometry is unchanged.
    fn take_geometry_update(&mut self, id: u64, now_ms: u64) -> Option<CommitAction> {
        let w = self.windows.get_mut(&id)?;
        if std::mem::take(&mut w.needs_rescale) {
            return Some(CommitAction::Geometry(w.logical, Emit::ScaleChanged));
        }
        match w.debounce.ready(now_ms) {
            Some(size) if size == w.logical => None,
            Some(size) => Some(CommitAction::Geometry(size, Emit::Resized)),
            None => None,
        }
    }

    /// One vblank tick: apply pending geometry, present the newest queued
    /// frame (or repaint), and keep the frame callback loop alive.
    fn on_frame_tick(&mut self, id: u64, qh: &QueueHandle<ShellState>) {
        let now_ms = self.now_ms();
        if let Some(w) = self.windows.get_mut(&id) {
            w.pacer.record_tick(now_ms);
        }
        let Some(action) = self.decide_next_commit(id, now_ms) else {
            return;
        };
        match action {
            CommitAction::Geometry(size, emit) => self.apply_geometry(id, size, emit, qh),
            CommitAction::Repaint => self.commit_content(id, false, qh),
            CommitAction::Empty => self.commit_empty(id, qh),
        }
    }

    /// Re-apply window geometry and commit; emits [`ShellEvent::Resized`] or
    /// [`ShellEvent::ScaleChanged`] with the new buffer dimensions.
    fn apply_geometry(
        &mut self,
        id: u64,
        logical: (u32, u32),
        emit: Emit,
        qh: &QueueHandle<ShellState>,
    ) {
        let (plan, scale) = {
            let Some(w) = self.windows.get_mut(&id) else {
                return;
            };
            w.logical = logical;
            // Publish the committed logical size to WindowHandle readers
            // (current_logical_size) — every geometry change flows through
            // here, including the initial first-configure paint.
            w.logical_cell.set(logical);
            let plan = commit_scaling(
                self.viewporter.is_some(),
                w.fractional_enabled(),
                w.integer_scale,
                logical,
            );
            w.buffer_dims = plan.buffer;
            if plan.buffer_scale != w.last_buffer_scale {
                // With fractional-scale-v1 the buffer_scale must stay 1 and
                // scaling is expressed through the viewport instead.
                w.surface.set_buffer_scale(plan.buffer_scale);
                w.last_buffer_scale = plan.buffer_scale;
            }
            (plan, w.scale)
        };
        match emit {
            Emit::Resized => self.events.push(ShellEvent::Resized {
                window: WindowId::from_raw(id),
                width: plan.buffer.0,
                height: plan.buffer.1,
                fractional_scale: scale,
            }),
            Emit::ScaleChanged => self.events.push(ShellEvent::ScaleChanged {
                window: WindowId::from_raw(id),
                width: plan.buffer.0,
                height: plan.buffer.1,
                fractional_scale: scale,
            }),
            Emit::None => {}
        }
        // Geometry changes repaint with fresh content (a queued frame, the
        // test pattern, or the solid fallback at the new size).
        self.commit_content(id, true, qh);
    }

    /// Present the newest queued frame; fall back to the test pattern or the
    /// solid fallback color when the slot is empty.
    fn commit_content(&mut self, id: u64, solid_if_empty: bool, qh: &QueueHandle<ShellState>) {
        // Phase 1 (window borrowed): take the frame and plan the attach.
        let plan = {
            let Some(w) = self.windows.get_mut(&id) else {
                return;
            };
            match w.queue.take() {
                Some((_seq, DecodedFrame::Dmabuf(frame))) => {
                    match attach_plan(&self.dmabuf_caps, &frame) {
                        Some(layout) => PendingContent::Dmabuf { frame, layout },
                        None => {
                            if !w.dmabuf_error_reported {
                                w.dmabuf_error_reported = true;
                                self.events.push(ShellEvent::Error {
                                    window: WindowId::from_raw(id),
                                    message: format!(
                                        "dropping dmabuf frame: compositor does not advertise \
                                         fourcc=0x{:08x} modifier=0x{:016x}",
                                        frame.fourcc, frame.modifier
                                    ),
                                });
                            }
                            PendingContent::Solid
                        }
                    }
                }
                Some((_seq, DecodedFrame::Shm(frame))) => match shm_frame_ok(&frame) {
                    Ok(()) => PendingContent::Shm(frame),
                    Err(reason) => {
                        if !w.shm_error_reported {
                            w.shm_error_reported = true;
                            self.events.push(ShellEvent::Error {
                                window: WindowId::from_raw(id),
                                message: format!("dropping shm frame: {reason}"),
                            });
                        }
                        PendingContent::Solid
                    }
                },
                None => PendingContent::Solid,
            }
        };

        // Phase 2: build the buffer and attach it.
        match plan {
            PendingContent::Dmabuf { frame, layout } => self.commit_dmabuf(id, frame, layout, qh),
            PendingContent::Shm(frame) => self.commit_shm(id, frame, qh),
            PendingContent::Solid => {
                let want_solid = solid_if_empty
                    || self
                        .windows
                        .get(&id)
                        .map(|w| w.test_pattern.is_some())
                        .unwrap_or(false);
                if want_solid {
                    self.commit_solid_or_pattern(id, qh);
                } else {
                    self.commit_empty(id, qh);
                }
            }
        }
    }

    /// Attach a dmabuf frame via `zwp_linux_dmabuf_v1` params (immediate
    /// buffer creation). Falls back to an empty commit on import failure.
    fn commit_dmabuf(
        &mut self,
        id: u64,
        frame: DmabufFrame,
        layout: PlaneLayout,
        qh: &QueueHandle<ShellState>,
    ) {
        let params = match self.dmabuf.create_params(qh) {
            Ok(params) => params,
            Err(e) => {
                let report = {
                    let Some(w) = self.windows.get_mut(&id) else {
                        return;
                    };
                    let first = !w.dmabuf_error_reported;
                    w.dmabuf_error_reported = true;
                    first
                };
                if report {
                    self.events.push(ShellEvent::Error {
                        window: WindowId::from_raw(id),
                        message: format!("zwp_linux_dmabuf_v1 unavailable ({e}); frame dropped"),
                    });
                }
                self.commit_empty(id, qh);
                return;
            }
        };
        for plane in &layout.planes {
            params.add(
                frame.fd.as_fd(),
                plane.index,
                plane.offset,
                plane.stride,
                layout.modifier,
            );
        }
        let (buffer, params) = params.create_immed(
            frame.width as i32,
            frame.height as i32,
            layout.format,
            zwp_params_flags_empty(),
            qh,
        );
        params.destroy();

        let Some(w) = self.windows.get_mut(&id) else {
            return;
        };
        let (logical_w, logical_h) = w.logical;
        let surface = w.surface.clone();
        if let Some(vp) = &w.viewport {
            vp.set_source(0.0, 0.0, f64::from(frame.width), f64::from(frame.height));
            apply_video_fit(
                &w.xdg_surface,
                vp,
                (logical_w, logical_h),
                frame.width,
                frame.height,
            );
        }
        w.in_flight_dmabuf.push(buffer.clone());
        w.queue.mark_presented();
        w.request_frame_cb(qh);
        if let Some(serial) = w.need_ack.take() {
            w.xdg_surface.ack_configure(serial);
        }
        surface.damage_buffer(0, 0, i32::MAX, i32::MAX);
        surface.attach(Some(&buffer), 0, 0);
        surface.commit();
        let _ = self.conn.flush();
    }

    /// Copy an SHM frame into a pooled wl_shm buffer and attach it.
    fn commit_shm(&mut self, id: u64, frame: ShmFrame, qh: &QueueHandle<ShellState>) {
        let Some(w) = self.windows.get_mut(&id) else {
            return;
        };
        let format = match frame.format {
            ShmFormat::Argb8888 => wl_shm::Format::Argb8888,
            ShmFormat::Xrgb8888 => wl_shm::Format::Xrgb8888,
        };
        let buffer = match w.pool.create_buffer(
            frame.width as i32,
            frame.height as i32,
            frame.stride as i32,
            format,
        ) {
            Ok((buffer, canvas)) => {
                let copy_len = frame.data.len().min(canvas.len());
                canvas[..copy_len].copy_from_slice(&frame.data[..copy_len]);
                buffer
            }
            Err(e) => {
                let report = {
                    let w = &mut *w;
                    let first = !w.shm_error_reported;
                    w.shm_error_reported = true;
                    first
                };
                if report {
                    self.events.push(ShellEvent::Error {
                        window: WindowId::from_raw(id),
                        message: format!("wl_shm pool buffer allocation failed: {e}"),
                    });
                }
                w.request_frame_cb(qh);
                if let Some(serial) = w.need_ack.take() {
                    w.xdg_surface.ack_configure(serial);
                }
                w.surface.commit();
                return;
            }
        };
        let (logical_w, logical_h) = w.logical;
        let surface = w.surface.clone();
        if let Some(vp) = &w.viewport {
            vp.set_source(0.0, 0.0, f64::from(frame.width), f64::from(frame.height));
            apply_video_fit(
                &w.xdg_surface,
                vp,
                (logical_w, logical_h),
                frame.width,
                frame.height,
            );
        }
        w.queue.mark_presented();
        w.request_frame_cb(qh);
        if let Some(serial) = w.need_ack.take() {
            w.xdg_surface.ack_configure(serial);
        }
        surface.damage_buffer(0, 0, i32::MAX, i32::MAX);
        // Fresh buffers are never active; this cannot fail in practice.
        let _ = buffer.attach_to(&surface);
        surface.commit();
        let _ = self.conn.flush();
    }

    /// Render the test pattern (or the plain fallback color) at the current
    /// buffer dimensions and attach it.
    fn commit_solid_or_pattern(&mut self, id: u64, qh: &QueueHandle<ShellState>) {
        let (bw, bh) = match self.windows.get(&id) {
            Some(w) => w.buffer_dims,
            None => return,
        };
        if bw == 0 || bh == 0 {
            self.commit_empty(id, qh);
            return;
        }
        let stride = bw.saturating_mul(4);
        let buffer = {
            let Some(w) = self.windows.get_mut(&id) else {
                return;
            };
            match w.pool.create_buffer(
                bw as i32,
                bh as i32,
                stride as i32,
                wl_shm::Format::Argb8888,
            ) {
                Ok((buffer, canvas)) => {
                    match &mut w.test_pattern {
                        Some(pattern) => {
                            pattern.resize(bw, bh);
                            pattern.render_argb8888(canvas, stride as usize);
                        }
                        None => {
                            for px in canvas.as_chunks_mut::<4>().0 {
                                px.copy_from_slice(&FALLBACK_COLOR);
                            }
                        }
                    }
                    Ok(buffer)
                }
                Err(e) => Err(e.to_string()),
            }
        };
        let buffer = match buffer {
            Ok(buffer) => buffer,
            Err(e) => {
                self.events.push(ShellEvent::Error {
                    window: WindowId::from_raw(id),
                    message: format!("wl_shm pool buffer allocation failed: {e}"),
                });
                self.commit_empty(id, qh);
                return;
            }
        };
        let Some(w) = self.windows.get_mut(&id) else {
            return;
        };
        let (logical_w, logical_h) = w.logical;
        let surface = w.surface.clone();
        if let Some(vp) = &w.viewport {
            vp.set_source(0.0, 0.0, f64::from(bw), f64::from(bh));
            // The solid/pattern buffer always fills the whole window (no
            // letterbox): the fallback canvas IS the window-sized image.
            vp.set_destination(logical_w as i32, logical_h as i32);
            w.xdg_surface
                .set_window_geometry(0, 0, logical_w as i32, logical_h as i32);
        }
        w.request_frame_cb(qh);
        if let Some(serial) = w.need_ack.take() {
            w.xdg_surface.ack_configure(serial);
        }
        surface.damage_buffer(0, 0, i32::MAX, i32::MAX);
        let _ = buffer.attach_to(&surface);
        surface.commit();
        let _ = self.conn.flush();
    }

    /// Commit without a buffer (keeps the frame callback loop alive and
    /// carries pending toplevel state such as titles).
    fn commit_empty(&mut self, id: u64, qh: &QueueHandle<ShellState>) {
        let Some(w) = self.windows.get_mut(&id) else {
            return;
        };
        let surface = w.surface.clone();
        w.request_frame_cb(qh);
        if let Some(serial) = w.need_ack.take() {
            w.xdg_surface.ack_configure(serial);
        }
        surface.commit();
        let _ = self.conn.flush();
    }

    /// Destroy a window and all of its protocol objects.
    fn destroy_window(&mut self, id: u64) {
        let Some(w) = self.windows.remove(&id) else {
            return;
        };
        for buffer in &w.in_flight_dmabuf {
            buffer.destroy();
        }
        if let Some(d) = &w.decoration {
            d.destroy();
        }
        if let Some(vp) = &w.viewport {
            vp.destroy();
        }
        if let Some(fr) = &w.fractional {
            fr.destroy();
        }
        w.toplevel.destroy();
        w.xdg_surface.destroy();
        w.surface.destroy();
    }
}

// ===== Shell (public face) =====

/// Native Wayland window shell.
///
/// One `Shell` owns the Wayland connection and the event queue. Windows are
/// created with [`Shell::create_window`] and present frames through their
/// [`WindowHandle`]; events are drained with [`Shell::poll_events`] (non
/// blocking) or [`Shell::dispatch_blocking`] (dedicated-thread loop).
pub struct Shell {
    conn: Connection,
    queue: EventQueue<ShellState>,
    state: ShellState,
    qh: QueueHandle<ShellState>,
    commands: Arc<Mutex<Vec<CommandEntry>>>,
}

impl Shell {
    /// Connect to the compositor from `WAYLAND_DISPLAY` / `WAYLAND_SOCKET`,
    /// bind the required globals and collect dmabuf capabilities.
    ///
    /// Required globals: `wl_compositor` (>=3), `wl_shm`, `xdg_wm_base`.
    /// Optional globals: `wp_viewporter`, `wp_fractional_scale_manager_v1`,
    /// `zxdg_decoration_manager_v1`, `zwp_linux_dmabuf_v1` (>=3 enables the
    /// dmabuf path; otherwise SHM-only).
    #[allow(clippy::new_without_default)]
    pub fn new() -> Result<Shell, ShellError> {
        let conn = Connection::connect_to_env().map_err(|e| ShellError::Connect(e.to_string()))?;
        let (globals, queue) = registry_queue_init::<ShellState>(&conn)
            .map_err(|e| ShellError::Bind(e.to_string()))?;
        let qh = queue.handle();

        let state = ShellState {
            conn: conn.clone(),
            compositor: globals.bind(&qh, 3..=6, ShellBind).map_err(|_| {
                ShellError::MissingGlobal {
                    name: "wl_compositor",
                }
            })?,
            shm: Shm::bind(&globals, &qh)
                .map_err(|_| ShellError::MissingGlobal { name: "wl_shm" })?,
            dmabuf: DmabufState::new(&globals, &qh),
            dmabuf_caps: DmabufCaps::new(0),
            xdg_wm_base: Some(globals.bind(&qh, 1..=6, ShellBind).map_err(|_| {
                ShellError::MissingGlobal {
                    name: "xdg_wm_base",
                }
            })?),
            viewporter: globals.bind(&qh, 1..=1, ShellBind).ok(),
            fractional_manager: globals.bind(&qh, 1..=1, ShellBind).ok(),
            decoration_manager: globals.bind(&qh, 1..=2, ShellBind).ok(),
            windows: HashMap::new(),
            events: Vec::new(),
            next_window_id: 1,
            start: Instant::now(),
            globals: HashMap::new(),
        };

        let mut shell = Shell {
            conn,
            queue,
            state,
            qh,
            commands: Arc::new(Mutex::new(Vec::new())),
        };
        shell.collect_dmabuf_caps()?;
        opal_log!(
            "SHELL",
            "connected: viewporter={} fractional-scale={} xdg-decoration={} dmabuf_v{} pairs={}",
            shell.state.viewporter.is_some(),
            shell.state.fractional_manager.is_some(),
            shell.state.decoration_manager.is_some(),
            shell.state.dmabuf_caps.version,
            shell.state.dmabuf_caps.pairs.len()
        );
        Ok(shell)
    }

    /// Bind dmabuf and wait one roundtrip so format/modifier information
    /// (v3 modifier events or v4 feedback) is collected.
    fn collect_dmabuf_caps(&mut self) -> Result<(), ShellError> {
        self.state.dmabuf_caps.version = self.state.dmabuf.version().unwrap_or(0);
        if self.state.dmabuf_caps.version >= 4 {
            // The default feedback covers the common single-GPU case;
            // per-surface feedback would be identical here.
            if let Ok(_feedback) = self.state.dmabuf.get_default_feedback(&self.qh) {
                self.roundtrip()?;
            }
        } else if self.state.dmabuf_caps.version >= 3 {
            for entry in self.state.dmabuf.modifiers() {
                self.state
                    .dmabuf_caps
                    .add_pair(entry.format, entry.modifier);
            }
            self.roundtrip()?;
        }
        Ok(())
    }

    fn roundtrip(&mut self) -> Result<(), ShellError> {
        self.queue
            .roundtrip(&mut self.state)
            .map(|_| ())
            .map_err(|e| ShellError::Protocol(e.to_string()))
    }

    /// Create a new `xdg_toplevel` window and return a thread-safe handle
    /// for presenting frames.
    ///
    /// The initial empty commit triggers the first `xdg_surface.configure`;
    /// the first buffer is painted right after the configure is
    /// acknowledged, and every subsequent commit is driven by
    /// `wl_surface.frame` callbacks (vblank locked).
    pub fn create_window(&mut self, config: WindowConfig) -> Result<WindowHandle, ShellError> {
        let xdg_wm_base = self
            .state
            .xdg_wm_base
            .clone()
            .ok_or(ShellError::MissingGlobal {
                name: "xdg_wm_base",
            })?;
        let id = self.state.next_window_id;
        self.state.next_window_id += 1;
        let data = WindowData { id };

        let surface = self.state.compositor.create_surface(&self.qh, data);
        let xdg_surface = xdg_wm_base.get_xdg_surface(&surface, &self.qh, data);
        let toplevel = xdg_surface.get_toplevel(&self.qh, data);
        toplevel.set_title(config.title.clone());
        toplevel.set_app_id(config.app_id.clone());
        if let Some((min_w, min_h)) = config.min_logical_size {
            toplevel.set_min_size(min_w as i32, min_h as i32);
        }
        let decoration = self.state.decoration_manager.as_ref().map(|manager| {
            let deco = manager.get_toplevel_decoration(&toplevel, &self.qh, data);
            // Server-first decoration policy; the compositor may still
            // answer with ClientSide (plain-color fallback on our side).
            deco.set_mode(zxdg_toplevel_decoration_v1::Mode::ServerSide);
            deco
        });
        let viewport = self
            .state
            .viewporter
            .as_ref()
            .map(|vp| vp.get_viewport(&surface, &self.qh, data));
        let fractional = self
            .state
            .fractional_manager
            .as_ref()
            .map(|fm| fm.get_fractional_scale(&surface, &self.qh, data));

        let pool =
            SlotPool::new(1 << 20, &self.state.shm).map_err(|e| ShellError::Io(e.to_string()))?;
        let queue = Arc::new(LatestFrameSlot::new());
        let logical_cell = Arc::new(LogicalSizeCell::new(config.initial_logical_size));
        let test_pattern = config.test_pattern.then(|| {
            TestPatternSource::new(config.initial_logical_size.0, config.initial_logical_size.1)
        });
        // Captured before the surface proxy moves into the window state: the
        // input bridge (agent E) routes wl_pointer/wl_keyboard events by
        // comparing this id against the surface carried by input events.
        let surface_id = surface.id();

        self.state.windows.insert(
            id,
            WindowState {
                id,
                surface,
                xdg_surface,
                toplevel,
                decoration,
                viewport,
                fractional,
                pool,
                queue: Arc::clone(&queue),
                test_pattern,
                logical: config.initial_logical_size,
                logical_cell: Arc::clone(&logical_cell),
                bounds: None,
                buffer_dims: (config.initial_logical_size.0, config.initial_logical_size.1),
                scale: 1.0,
                integer_scale: 1,
                last_buffer_scale: 1,
                need_ack: None,
                last_proposal: (0, 0),
                debounce: ResizeDebouncer::new(config.resize_debounce_ms),
                pacer: FramePacer::new(config.max_fps),
                in_flight_dmabuf: Vec::new(),
                painted: false,
                needs_rescale: false,
                pending_fullscreen: None,
                pending_maximized: None,
                dmabuf_error_reported: false,
                shm_error_reported: false,
                server_side_decor: false,
            },
        );

        // Initial (empty) commit: makes the compositor send the first
        // xdg_surface.configure, which triggers the first painted commit.
        self.state
            .windows
            .get(&id)
            .expect("just inserted")
            .surface
            .commit();
        let _ = self.conn.flush();

        opal_log!(
            "SHELL",
            "window {} created: title='{}' app_id='{}' test_pattern={}",
            id,
            config.title,
            config.app_id,
            config.test_pattern
        );
        Ok(WindowHandle {
            id: WindowId::from_raw(id),
            surface_id,
            queue,
            logical: logical_cell,
            commands: Arc::clone(&self.commands),
        })
    }

    /// Non-blocking event pump.
    ///
    /// Applies queued window commands, performs one non-blocking socket read
    /// attempt, dispatches all pending events (frame callbacks drive the
    /// present loop), applies time-based work (debounced resize / rescale)
    /// and returns the events collected since the last call.
    ///
    /// Use [`Shell::dispatch_blocking`] on a dedicated shell thread;
    /// `poll_events` alone never blocks on the socket.
    pub fn poll_events(&mut self) -> Result<Vec<ShellEvent>, ShellError> {
        self.apply_commands();
        if let Some(guard) = self.conn.prepare_read() {
            match guard.read() {
                Ok(_) => {}
                Err(WaylandError::Io(e)) if e.kind() == ErrorKind::WouldBlock => {}
                Err(e) => return Err(ShellError::Io(e.to_string())),
            }
        }
        self.queue
            .dispatch_pending(&mut self.state)
            .map_err(|e| ShellError::Protocol(e.to_string()))?;
        self.apply_time_based_work();
        let _ = self.conn.flush();
        Ok(std::mem::take(&mut self.state.events))
    }

    /// Blocking event pump for a dedicated shell thread: blocks until the
    /// compositor sends an event (including frame callbacks), then dispatches
    /// and returns collected events. Interactive resizes keep events flowing,
    /// so the resize debounce completes within a couple of vblanks.
    pub fn dispatch_blocking(&mut self) -> Result<Vec<ShellEvent>, ShellError> {
        self.apply_commands();
        self.queue
            .blocking_dispatch(&mut self.state)
            .map_err(|e| ShellError::Protocol(e.to_string()))?;
        self.apply_time_based_work();
        let _ = self.conn.flush();
        Ok(std::mem::take(&mut self.state.events))
    }

    /// Apply debounced resizes / pending rescales even when no Wayland event
    /// arrived since the last poll. Commit-rate and repaint decisions belong
    /// to the frame callback loop only, so this never commits.
    fn apply_time_based_work(&mut self) {
        let now_ms = self.state.now_ms();
        let ids: Vec<u64> = self.state.windows.keys().copied().collect();
        for id in ids {
            if let Some(CommitAction::Geometry(size, emit)) =
                self.state.take_geometry_update(id, now_ms)
            {
                self.state.apply_geometry(id, size, emit, &self.qh);
            }
        }
    }

    /// Drain window commands queued through [`WindowHandle`]s and apply them
    /// to the corresponding protocol objects.
    fn apply_commands(&mut self) {
        let drained: Vec<CommandEntry> = self
            .commands
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .drain(..)
            .collect();
        for entry in drained {
            match entry.cmd {
                WindowCommand::SetTitle(title) => {
                    if let Some(w) = self.state.windows.get(&entry.id) {
                        w.toplevel.set_title(title);
                    }
                }
                WindowCommand::Close => self.state.destroy_window(entry.id),
                WindowCommand::SetFullscreen(fullscreen) => {
                    if let Some(w) = self.state.windows.get_mut(&entry.id) {
                        if w.painted {
                            if fullscreen {
                                w.toplevel.set_fullscreen(None);
                            } else {
                                w.toplevel.unset_fullscreen();
                            }
                        } else {
                            // Unmapped window: defer (see the field docs).
                            w.pending_fullscreen = Some(fullscreen);
                        }
                    }
                }
                WindowCommand::SetMaximized(maximized) => {
                    if let Some(w) = self.state.windows.get_mut(&entry.id) {
                        if w.painted {
                            if maximized {
                                w.toplevel.set_maximized();
                            } else {
                                w.toplevel.unset_maximized();
                            }
                        } else {
                            w.pending_maximized = Some(maximized);
                        }
                    }
                }
                WindowCommand::SetSizeBounds(bounds) => {
                    if let Some(w) = self.state.windows.get_mut(&entry.id) {
                        // Dedup: repeated identical profile decisions must not
                        // spam set_min_size/set_max_size round-trips.
                        if w.bounds == bounds {
                            continue;
                        }
                        w.bounds = bounds;
                        match bounds {
                            Some(((min_w, min_h), (max_w, max_h))) => {
                                w.toplevel.set_min_size(min_w as i32, min_h as i32);
                                w.toplevel.set_max_size(max_w as i32, max_h as i32);
                            }
                            None => {
                                // 0 is the protocol's "unset" marker.
                                w.toplevel.set_min_size(0, 0);
                                w.toplevel.set_max_size(0, 0);
                            }
                        }
                    }
                }
            }
        }
    }

    /// Flush the Wayland connection.
    pub fn flush(&mut self) -> Result<(), ShellError> {
        self.conn.flush().map_err(|e| ShellError::Io(e.to_string()))
    }

    /// Access the underlying connection (e.g. for the integration layer to
    /// bind `wl_seat` on its own queue for the input agent).
    pub fn connection(&self) -> &Connection {
        &self.conn
    }
}

// ===== Dispatch implementations =====

impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for ShellState {
    fn event(
        state: &mut Self,
        _proxy: &wl_registry::WlRegistry,
        event: wl_registry::Event,
        _data: &GlobalListContents,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        match event {
            wl_registry::Event::Global {
                name,
                interface,
                version,
            } => {
                state.globals.insert(interface, (name, version));
            }
            wl_registry::Event::GlobalRemove { name } => {
                state
                    .globals
                    .retain(|_, (global_name, _)| *global_name != name);
            }
            _ => {}
        }
    }
}

impl Dispatch<wl_callback::WlCallback, FrameCbData> for ShellState {
    fn event(
        state: &mut Self,
        _proxy: &wl_callback::WlCallback,
        event: wl_callback::Event,
        data: &FrameCbData,
        _conn: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_callback::Event::Done { .. } = event {
            state.on_frame_tick(data.window, qh);
        }
    }
}

impl Dispatch<wl_surface::WlSurface, WindowData> for ShellState {
    fn event(
        state: &mut Self,
        _proxy: &wl_surface::WlSurface,
        event: wl_surface::Event,
        data: &WindowData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        if let wl_surface::Event::PreferredBufferScale { factor } = event {
            let Some(w) = state.windows.get_mut(&data.id) else {
                return;
            };
            // Integer fallback only matters when fractional scaling is
            // unavailable; non-positive values are ignored.
            let factor = factor.max(1);
            if w.fractional.is_none() && factor != w.integer_scale {
                w.integer_scale = factor;
                w.needs_rescale = true;
            }
        }
    }
}

impl Dispatch<xdg_wm_base::XdgWmBase, ShellBind> for ShellState {
    fn event(
        _state: &mut Self,
        proxy: &xdg_wm_base::XdgWmBase,
        event: xdg_wm_base::Event,
        _data: &ShellBind,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        if let xdg_wm_base::Event::Ping { serial } = event {
            proxy.pong(serial);
        }
    }
}

impl Dispatch<xdg_surface::XdgSurface, WindowData> for ShellState {
    fn event(
        state: &mut Self,
        _proxy: &xdg_surface::XdgSurface,
        event: xdg_surface::Event,
        data: &WindowData,
        _conn: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let xdg_surface::Event::Configure { serial } = event {
            let first_configure = {
                let Some(w) = state.windows.get_mut(&data.id) else {
                    return;
                };
                w.need_ack = Some(serial);
                let first = !w.painted;
                w.painted = true;
                first
            };
            if first_configure {
                // First configure: paint immediately so the window becomes
                // visible (solid / test-pattern buffer), then let the frame
                // callback loop take over.
                let logical = state
                    .windows
                    .get(&data.id)
                    .map(|w| w.logical)
                    .unwrap_or_default();
                state.apply_geometry(data.id, logical, Emit::None, qh);
                // Re-assert window states that were requested before the
                // window was mapped (compositors intermittently drop them).
                let deferred = state
                    .windows
                    .get_mut(&data.id)
                    .map(|w| (w.pending_fullscreen.take(), w.pending_maximized.take()))
                    .unwrap_or((None, None));
                let Some(w) = state.windows.get_mut(&data.id) else {
                    return;
                };
                if let Some(fullscreen) = deferred.0 {
                    if fullscreen {
                        w.toplevel.set_fullscreen(None);
                    } else {
                        w.toplevel.unset_fullscreen();
                    }
                }
                if let Some(maximized) = deferred.1 {
                    if maximized {
                        w.toplevel.set_maximized();
                    } else {
                        w.toplevel.unset_maximized();
                    }
                }
            }
        }
    }
}

impl Dispatch<xdg_toplevel::XdgToplevel, WindowData> for ShellState {
    fn event(
        state: &mut Self,
        _proxy: &xdg_toplevel::XdgToplevel,
        event: xdg_toplevel::Event,
        data: &WindowData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        match event {
            xdg_toplevel::Event::Configure { width, height, .. } => {
                let now_ms = state.now_ms();
                let Some(w) = state.windows.get_mut(&data.id) else {
                    return;
                };
                if width > 0 && height > 0 {
                    let proposal = (width as u32, height as u32);
                    if proposal != w.last_proposal {
                        w.last_proposal = proposal;
                        w.debounce.push(proposal.0, proposal.1, now_ms);
                    }
                }
            }
            xdg_toplevel::Event::Close => {
                state.push_event(ShellEvent::CloseRequested {
                    window: WindowId::from_raw(data.id),
                });
            }
            _ => {}
        }
    }
}

impl Dispatch<zxdg_toplevel_decoration_v1::ZxdgToplevelDecorationV1, WindowData> for ShellState {
    fn event(
        state: &mut Self,
        _proxy: &zxdg_toplevel_decoration_v1::ZxdgToplevelDecorationV1,
        event: zxdg_toplevel_decoration_v1::Event,
        data: &WindowData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        if let zxdg_toplevel_decoration_v1::Event::Configure { mode } = event {
            let server_side = matches!(
                mode,
                WEnum::Value(zxdg_toplevel_decoration_v1::Mode::ServerSide)
            );
            let Some(w) = state.windows.get_mut(&data.id) else {
                return;
            };
            w.server_side_decor = server_side;
            state.push_event(ShellEvent::DecorationMode {
                window: WindowId::from_raw(data.id),
                server_side,
            });
        }
    }
}

impl Dispatch<wp_fractional_scale_v1::WpFractionalScaleV1, WindowData> for ShellState {
    fn event(
        state: &mut Self,
        _proxy: &wp_fractional_scale_v1::WpFractionalScaleV1,
        event: wp_fractional_scale_v1::Event,
        data: &WindowData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
        let units = match event {
            wp_fractional_scale_v1::Event::PreferredScale { scale } => scale,
            _ => return,
        };
        let Some(w) = state.windows.get_mut(&data.id) else {
            return;
        };
        let new_scale = fractional_scale_from_units(units);
        if (new_scale - w.scale).abs() > f64::EPSILON {
            w.scale = new_scale;
            w.needs_rescale = true;
        }
    }
}

// Event-less interfaces still require Dispatch impls.

impl Dispatch<wl_compositor::WlCompositor, ShellBind> for ShellState {
    fn event(
        _state: &mut Self,
        _proxy: &wl_compositor::WlCompositor,
        _event: wl_compositor::Event,
        _data: &ShellBind,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wp_viewporter::WpViewporter, ShellBind> for ShellState {
    fn event(
        _state: &mut Self,
        _proxy: &wp_viewporter::WpViewporter,
        _event: wp_viewporter::Event,
        _data: &ShellBind,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wp_viewport::WpViewport, WindowData> for ShellState {
    fn event(
        _state: &mut Self,
        _proxy: &wp_viewport::WpViewport,
        _event: wp_viewport::Event,
        _data: &WindowData,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wp_fractional_scale_manager_v1::WpFractionalScaleManagerV1, ShellBind>
    for ShellState
{
    fn event(
        _state: &mut Self,
        _proxy: &wp_fractional_scale_manager_v1::WpFractionalScaleManagerV1,
        _event: wp_fractional_scale_manager_v1::Event,
        _data: &ShellBind,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zxdg_decoration_manager_v1::ZxdgDecorationManagerV1, ShellBind> for ShellState {
    fn event(
        _state: &mut Self,
        _proxy: &zxdg_decoration_manager_v1::ZxdgDecorationManagerV1,
        _event: zxdg_decoration_manager_v1::Event,
        _data: &ShellBind,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
    ) {
    }
}

// sctk delegation: wl_shm + linux-dmabuf family.

impl ShmHandler for ShellState {
    fn shm_state(&mut self) -> &mut Shm {
        &mut self.shm
    }
}

smithay_client_toolkit::delegate_shm!(ShellState);

impl DmabufHandler for ShellState {
    fn dmabuf_state(&mut self) -> &mut DmabufState {
        &mut self.dmabuf
    }

    fn dmabuf_feedback(
        &mut self,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
        _proxy: &zwp_linux_dmabuf_feedback_v1::ZwpLinuxDmabufFeedbackV1,
        feedback: DmabufFeedback,
    ) {
        // Union of every tranche's format table entries. Tranche preference
        // order is ignored on purpose: the decoder picks the modifier, we
        // only need an accept/reject answer.
        let table = feedback.format_table();
        for tranche in feedback.tranches() {
            for index in &tranche.formats {
                if let Some(entry) = table.get(*index as usize) {
                    self.dmabuf_caps.add_pair(entry.format, entry.modifier);
                }
            }
        }
    }

    fn created(
        &mut self,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
        _params: &zwp_linux_buffer_params_v1::ZwpLinuxBufferParamsV1,
        _buffer: wl_buffer::WlBuffer,
    ) {
        // Only create_immed is used, so the Created event never fires.
    }

    fn failed(
        &mut self,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
        _params: &zwp_linux_buffer_params_v1::ZwpLinuxBufferParamsV1,
    ) {
        // create_immed surfaces failures as protocol errors instead.
    }

    fn released(
        &mut self,
        _conn: &Connection,
        _qh: &QueueHandle<Self>,
        buffer: &wl_buffer::WlBuffer,
    ) {
        // The compositor released the buffer: drop our reference and destroy
        // the protocol object.
        for w in self.windows.values_mut() {
            w.in_flight_dmabuf.retain(|b| b != buffer);
        }
        buffer.destroy();
    }
}

smithay_client_toolkit::delegate_dmabuf!(ShellState);

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn surface_id_null_contract_and_lookup() {
        // ObjectId::null() is the only fabricatable id without a compositor;
        // value equality of clones is a backend contract that the routing
        // relies on.
        let id = ObjectId::null();
        assert!(id.is_null());
        assert_eq!(id.clone(), id, "cloned ObjectIds must compare equal");

        let handle = WindowHandle {
            id: WindowId::from_raw(7),
            surface_id: id.clone(),
            queue: Arc::new(LatestFrameSlot::new()),
            logical: Arc::new(LogicalSizeCell::new((1280, 720))),
            commands: Arc::new(Mutex::new(Vec::new())),
        };
        assert_eq!(handle.id(), WindowId::from_raw(7));
        assert_eq!(handle.current_logical_size(), (1280, 720));
        assert_eq!(handle.surface_id(), id);
        assert!(
            handle.owns_surface(&id),
            "the owning handle must match its own surface id"
        );
        assert!(
            handle.owns_surface(&id.clone()),
            "ownership must survive id clones"
        );

        // Lookup: first match wins, empty list / no match yield None.
        let handles = vec![handle.clone(), handle];
        let found = window_for_surface(&handles, &id).expect("surface routed to a window");
        assert_eq!(found.id(), WindowId::from_raw(7));
        assert!(window_for_surface(&handles, &ObjectId::null()).is_some());
        assert!(window_for_surface(&[], &id).is_none());
    }

    #[test]
    fn surface_id_is_real_and_rejects_foreign_ids() {
        // A socketpair-backed connection (WAYLAND_SOCKET) yields real,
        // non-null ObjectIds without any compositor: connect_to_env performs
        // no protocol exchange, and the wl_display proxy exists client-side.
        // Skipped (not failed) when no libwayland backend is available.
        let (client, _server) = match std::os::unix::net::UnixStream::pair() {
            Ok(pair) => pair,
            Err(_) => return,
        };
        let fd = std::os::unix::io::IntoRawFd::into_raw_fd(client);
        std::env::set_var("WAYLAND_SOCKET", fd.to_string());
        let conn = match Connection::connect_to_env() {
            Ok(conn) => conn,
            Err(_) => {
                std::env::remove_var("WAYLAND_SOCKET");
                eprintln!("OPALDESK_LINUX_TEST: no wayland backend available, skipping");
                return;
            }
        };
        let display_id = conn.display().id();
        assert!(!display_id.is_null(), "a live connection yields real ids");
        std::env::remove_var("WAYLAND_SOCKET");

        let handle = WindowHandle {
            id: WindowId::from_raw(3),
            surface_id: display_id.clone(),
            queue: Arc::new(LatestFrameSlot::new()),
            logical: Arc::new(LogicalSizeCell::new((1280, 720))),
            commands: Arc::new(Mutex::new(Vec::new())),
        };
        assert!(handle.owns_surface(&display_id));
        assert!(handle.owns_surface(&display_id.clone()));
        // A different object's id must not be attributed to this window:
        // null ids (never valid) and any real foreign id differ from the
        // display's id, per the backend equality contract.
        assert!(!handle.owns_surface(&ObjectId::null()));
        let handles = vec![handle];
        assert!(window_for_surface(&handles, &display_id).is_some());
        assert!(window_for_surface(&handles, &ObjectId::null()).is_none());
        drop(conn);
    }

    #[test]
    fn scale_changed_carries_buffer_dimensions() {
        // The event variant must always expose the committed buffer
        // dimensions so the integration layer can refresh its canvas
        // geometry on pure scale changes.
        let event = ShellEvent::ScaleChanged {
            window: WindowId::from_raw(1),
            width: 1600,
            height: 900,
            fractional_scale: 1.25,
        };
        match event {
            ShellEvent::ScaleChanged {
                window,
                width,
                height,
                fractional_scale,
            } => {
                assert_eq!(window, WindowId::from_raw(1));
                assert_eq!((width, height), (1600, 900));
                assert!((fractional_scale - 1.25).abs() < f64::EPSILON);
            }
            other => panic!("unexpected variant: {other:?}"),
        }
    }

    #[test]
    fn geometry_events_carry_consistent_dimensions() {
        // Resized and ScaleChanged share the same geometry fields: both must
        // report buffer (physical) pixels for the committed geometry.
        let resized = ShellEvent::Resized {
            window: WindowId::from_raw(2),
            width: 1280,
            height: 720,
            fractional_scale: 1.0,
        };
        let scaled = ShellEvent::ScaleChanged {
            window: WindowId::from_raw(2),
            width: 1920,
            height: 1080,
            fractional_scale: 1.5,
        };
        let dims = |e: &ShellEvent| match e {
            ShellEvent::Resized { width, height, .. } => (*width, *height),
            ShellEvent::ScaleChanged { width, height, .. } => (*width, *height),
            _ => panic!("not a geometry event"),
        };
        assert_eq!(dims(&resized), (1280, 720));
        assert_eq!(dims(&scaled), (1920, 1080));
        // Clone/equality plumbing used by consumers comparing events.
        assert_eq!(resized.clone(), resized);
        assert_ne!(resized, scaled);
    }

    #[test]
    fn set_size_bounds_normalizes_before_queuing() {
        // The handle boundary normalizes (and drops illegal) bounds before
        // the command reaches the pump thread, so the protocol layer never
        // sees a min > max pair.
        let handle = WindowHandle {
            id: WindowId::from_raw(9),
            surface_id: ObjectId::null(),
            queue: Arc::new(LatestFrameSlot::new()),
            logical: Arc::new(LogicalSizeCell::new((432, 768))),
            commands: Arc::new(Mutex::new(Vec::new())),
        };

        handle.set_size_bounds(Some(((800, 1400), (432, 768))));
        handle.set_size_bounds(Some(((0, 600), (1200, 1920))));
        handle.set_size_bounds(None);
        handle.set_size_bounds(Some(((432, 768), (432, 768))));

        let drained: Vec<Option<SizeBounds>> = {
            let mut cmds = handle
                .commands
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            cmds.drain(..)
                .map(|entry| match entry.cmd {
                    WindowCommand::SetSizeBounds(bounds) => bounds,
                    other => panic!("unexpected command: {other:?}"),
                })
                .collect()
        };
        assert_eq!(
            drained,
            vec![
                // min > max repaired: max raised to min per axis.
                Some(((800, 1400), (800, 1400))),
                // Any zero dimension drops the whole pair.
                None,
                // Explicit clear passes through as a clear command.
                None,
                // Legal min == max pair passes through.
                Some(((432, 768), (432, 768))),
            ]
        );
    }

    #[test]
    fn current_logical_size_reflects_shared_cell_writes() {
        // The handle reads through the shared cell, so a pump-side write
        // (apply_geometry) is visible on the next read without any handle
        // involvement.
        let cell = Arc::new(LogicalSizeCell::new((1920, 1080)));
        let handle = WindowHandle {
            id: WindowId::from_raw(11),
            surface_id: ObjectId::null(),
            queue: Arc::new(LatestFrameSlot::new()),
            logical: Arc::clone(&cell),
            commands: Arc::new(Mutex::new(Vec::new())),
        };
        assert_eq!(handle.current_logical_size(), (1920, 1080));
        cell.set((432, 768)); // simulated pump-side apply_geometry write
        assert_eq!(handle.current_logical_size(), (432, 768));
    }
}
