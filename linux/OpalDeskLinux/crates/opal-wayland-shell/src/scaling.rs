//! Scaling math: fractional-scale buffer sizing and per-commit scaling plan.

/// Denominator used by `wp_fractional_scale_v1.preferred_scale` (120 = 1.0).
pub const FRACTIONAL_SCALE_DENOMINATOR: u32 = 120;

/// Wayland `app_id` used for every shell window.
pub const OPALDESK_APP_ID: &str = "io.github.lengsukq.opaldesk.linux";

/// Solid ARGB8888 color painted into the initial / no-frame buffer when the
/// compositor does not draw server-side decorations (plain-color fallback).
/// Stored as little-endian BGRA bytes for direct wl_shm writes.
pub const FALLBACK_COLOR: [u8; 4] = [0x2A, 0x1C, 0x1E, 0xFF];

/// Convert `wp_fractional_scale_v1` units (1/120) into a scale factor.
pub fn fractional_scale_from_units(units: u32) -> f64 {
    f64::from(units) / f64::from(FRACTIONAL_SCALE_DENOMINATOR)
}

/// Buffer (physical pixel) dimensions for a logical size at a fractional
/// scale.
///
/// Per the fractional-scale-v1 protocol, toplevel buffer sizes are rounded
/// **halfway away from zero**.
pub fn buffer_dimensions(logical_width: u32, logical_height: u32, scale: f64) -> (u32, u32) {
    fn round_scaled(value: u32, scale: f64) -> u32 {
        let scaled = f64::from(value) * scale;
        let rounded = if scaled.fract().abs() >= 0.5 {
            if scaled >= 0.0 {
                scaled.floor() + 1.0
            } else {
                scaled.ceil() - 1.0
            }
        } else {
            scaled.trunc()
        };
        rounded.max(0.0) as u32
    }
    (
        round_scaled(logical_width, scale),
        round_scaled(logical_height, scale),
    )
}

/// Aspect-fit (letterbox) presentation plan for one video frame inside the
/// window, in logical (surface-local) pixels.
///
/// The Wayland viewporter has no destination *offset* — the destination size
/// becomes the committed surface size — so centering is expressed through
/// `xdg_surface.set_window_geometry`, whose rectangle (per xdg-shell) may
/// extend outside the surface. The origin is the surface-local position of
/// the window geometry's top-left: the compositor anchors that point at the
/// toplevel position, which centers the smaller video surface inside the
/// configured window.
///
/// The math mirrors `opal_input::aspect_fit_rect` (the input mapper's
/// content rectangle) so what is rendered and what is hit-tested always
/// agree: symmetric letterbox/pillarbox bars, stream never cropped.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VideoFitPlan {
    /// `wp_viewport.set_destination` size == committed surface logical size.
    pub destination: (u32, u32),
    /// `xdg_surface.set_window_geometry` top-left origin (logical px).
    pub geometry_origin: (i32, i32),
}

/// Computes the aspect-fit destination of a `stream` frame inside a
/// `window` (logical pixels), with the fitted rectangle centered.
///
/// Degenerate stream dimensions (zero) fall back to filling the window so a
/// malformed VIDEO_CONFIG can never shrink the surface below visibility.
/// When the aspect ratios match, the plan degenerates to
/// `destination == window` / `origin == (0, 0)` (the pre-fit behavior).
pub fn video_fit_plan(window: (u32, u32), stream: (u32, u32)) -> VideoFitPlan {
    if stream.0 == 0 || stream.1 == 0 || window.0 == 0 || window.1 == 0 {
        return VideoFitPlan {
            destination: (window.0.max(1), window.1.max(1)),
            geometry_origin: (0, 0),
        };
    }
    let stream_aspect = f64::from(stream.0) / f64::from(stream.1);
    let window_aspect = f64::from(window.0) / f64::from(window.1);
    let (fit_w, fit_h) = if stream_aspect > window_aspect {
        // Stream relatively wider: pillarbox (bars left/right).
        let h = (f64::from(window.0) / stream_aspect).round().max(1.0) as u32;
        (window.0, h.min(window.1))
    } else {
        // Stream relatively taller or equal: letterbox (bars top/bottom).
        let w = (f64::from(window.1) * stream_aspect).round().max(1.0) as u32;
        (w.min(window.0), window.1)
    };
    VideoFitPlan {
        destination: (fit_w, fit_h),
        geometry_origin: (
            ((window.0 - fit_w) / 2) as i32,
            ((window.1 - fit_h) / 2) as i32,
        ),
    }
}

/// The scaling plan for one surface commit.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CommitScaling {
    /// Buffer dimensions (physical pixels) to allocate / report as source.
    pub buffer: (u32, u32),
    /// Viewport destination (logical surface-local size). Unused when
    /// `use_viewport == false`.
    pub destination: (u32, u32),
    /// `wl_surface.set_buffer_scale` value (only meaningful when
    /// `use_viewport == false`).
    pub buffer_scale: i32,
    /// Whether a `wp_viewport` should be used for this commit.
    pub use_viewport: bool,
}

/// Decide how a commit must be scaled.
///
/// - With `wp_viewporter` + fractional scale: buffer =
///   `logical * fractional_scale`, `set_buffer_scale` stays 1 (protocol
///   requirement), viewport destination = logical size.
/// - With `wp_viewporter` but no fractional protocol: integer scaling is
///   still expressed through the viewport (destination = logical, buffer =
///   logical * integer_scale), keeping `set_buffer_scale` at 1.
/// - Without `wp_viewporter`: classic integer `set_buffer_scale` path.
///
/// `preferred_integer_scale` is the `wl_surface.preferred_buffer_scale`
/// value; non-positive values fall back to 1.
pub fn commit_scaling(
    has_viewporter: bool,
    fractional_scale: Option<f64>,
    preferred_integer_scale: i32,
    logical: (u32, u32),
) -> CommitScaling {
    let integer = preferred_integer_scale.max(1);
    if has_viewporter {
        match fractional_scale {
            Some(scale) if scale > 0.0 => CommitScaling {
                buffer: buffer_dimensions(logical.0, logical.1, scale),
                destination: logical,
                buffer_scale: 1,
                use_viewport: true,
            },
            _ => CommitScaling {
                buffer: (
                    logical.0.saturating_mul(integer as u32),
                    logical.1.saturating_mul(integer as u32),
                ),
                destination: logical,
                buffer_scale: 1,
                use_viewport: true,
            },
        }
    } else {
        CommitScaling {
            buffer: (
                logical.0.saturating_mul(integer as u32),
                logical.1.saturating_mul(integer as u32),
            ),
            destination: logical,
            buffer_scale: integer,
            use_viewport: false,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn close(a: f64, b: f64) -> bool {
        (a - b).abs() < 1e-9
    }

    #[test]
    fn fractional_units_conversion() {
        assert!(close(fractional_scale_from_units(120), 1.0));
        assert!(close(fractional_scale_from_units(180), 1.5));
        assert!(close(fractional_scale_from_units(240), 2.0));
        assert!(close(fractional_scale_from_units(150), 1.25));
    }

    #[test]
    fn buffer_dimensions_round_half_away_from_zero() {
        assert_eq!(buffer_dimensions(100, 50, 1.0), (100, 50));
        // 100 * 1.25 = 125, 50 * 1.25 = 62.5 -> 63 (half away from zero).
        assert_eq!(buffer_dimensions(100, 50, 1.25), (125, 63));
        assert_eq!(buffer_dimensions(1280, 720, 1.5), (1920, 1080));
        assert_eq!(buffer_dimensions(1280, 720, 2.0), (2560, 1440));
        // 10 * 1.1 = 11 exactly.
        assert_eq!(buffer_dimensions(10, 10, 1.1), (11, 11));
    }

    #[test]
    fn fractional_path_uses_viewport_and_scale_one() {
        let plan = commit_scaling(true, Some(1.25), 2, (800, 600));
        assert_eq!(plan.buffer, (1000, 750));
        assert_eq!(plan.destination, (800, 600));
        assert_eq!(
            plan.buffer_scale, 1,
            "buffer_scale must stay 1 with fractional-scale-v1"
        );
        assert!(plan.use_viewport);
    }

    #[test]
    fn viewporter_without_fractional_uses_integer_in_viewport() {
        let plan = commit_scaling(true, None, 2, (800, 600));
        assert_eq!(plan.buffer, (1600, 1200));
        assert_eq!(plan.destination, (800, 600));
        assert_eq!(plan.buffer_scale, 1);
        assert!(plan.use_viewport);
    }

    #[test]
    fn no_viewporter_falls_back_to_set_buffer_scale() {
        let plan = commit_scaling(false, Some(1.5), 2, (800, 600));
        assert_eq!(plan.buffer, (1600, 1200));
        assert_eq!(plan.buffer_scale, 2);
        assert!(!plan.use_viewport);
    }

    #[test]
    fn non_positive_integer_scale_clamps_to_one() {
        let plan = commit_scaling(false, None, 0, (800, 600));
        assert_eq!(plan.buffer, (800, 600));
        assert_eq!(plan.buffer_scale, 1);
        let plan = commit_scaling(false, None, -3, (800, 600));
        assert_eq!(plan.buffer_scale, 1);
    }

    #[test]
    fn non_positive_fractional_scale_falls_back_to_integer() {
        let plan = commit_scaling(true, Some(0.0), 3, (100, 100));
        assert_eq!(plan.buffer, (300, 300));
        assert!(plan.use_viewport);
    }

    #[test]
    fn fit_equal_aspects_fill_window_without_offset() {
        // The reported on-device geometry: 16:9 stream, 16:9 window — the
        // video must fill the window exactly (no bars, no shift).
        let plan = video_fit_plan((1280, 720), (1920, 1080));
        assert_eq!(plan.destination, (1280, 720));
        assert_eq!(plan.geometry_origin, (0, 0));
        let plan = video_fit_plan((1920, 1080), (1920, 1080));
        assert_eq!(plan.destination, (1920, 1080));
        assert_eq!(plan.geometry_origin, (0, 0));
    }

    #[test]
    fn fit_letterbox_bars_top_bottom() {
        // 16:9 stream in a 4:3 window: short-edge fit, centered vertically.
        // Mirrors opal_input::aspect_fit_rect(1920, 1080, 800, 600).
        let plan = video_fit_plan((800, 600), (1920, 1080));
        assert_eq!(plan.destination, (800, 450));
        assert_eq!(plan.geometry_origin, (0, 75));
    }

    #[test]
    fn fit_pillarbox_bars_left_right() {
        // 16:9 stream in a 2:1 window: centered horizontally.
        // Mirrors opal_input::aspect_fit_rect(1920, 1080, 1000, 500).
        let plan = video_fit_plan((1000, 500), (1920, 1080));
        assert_eq!(plan.destination, (889, 500));
        assert_eq!(plan.geometry_origin, (55, 0));
    }

    #[test]
    fn fit_odd_window_rounds_and_centers() {
        // Rounding must never exceed the window nor produce a zero edge, and
        // the odd remainder goes half to each bar (floor split).
        let plan = video_fit_plan((801, 601), (1920, 1080));
        assert_eq!(plan.destination.0, 801);
        assert!(plan.destination.1 < 601);
        assert_eq!(
            plan.geometry_origin.1,
            ((601 - plan.destination.1) / 2) as i32
        );
        let plan = video_fit_plan((799, 599), (1920, 1080));
        assert_eq!(plan.destination.0, 799);
        assert!(plan.destination.1 >= 1);
        assert_eq!(
            plan.geometry_origin.1,
            ((599 - plan.destination.1) / 2) as i32
        );
    }

    #[test]
    fn fit_degenerate_stream_fills_window() {
        let plan = video_fit_plan((1280, 720), (0, 0));
        assert_eq!(plan.destination, (1280, 720));
        assert_eq!(plan.geometry_origin, (0, 0));
        let plan = video_fit_plan((1280, 720), (1920, 0));
        assert_eq!(plan.destination, (1280, 720));
        // Degenerate window clamps to a 1px-visible surface, never a protocol
        // error (viewport destination must be positive).
        let plan = video_fit_plan((0, 0), (1920, 1080));
        assert_eq!(plan.destination, (1, 1));
        assert_eq!(plan.geometry_origin, (0, 0));
    }

    #[test]
    fn fit_portrait_stream_in_landscape_window() {
        // A portrait phone canvas in a landscape window pillarboxes hard; the
        // destination must stay within the window on both axes.
        let plan = video_fit_plan((1280, 720), (720, 1600));
        assert_eq!(plan.destination, (324, 720));
        assert_eq!(plan.geometry_origin, (478, 0));
    }
}
