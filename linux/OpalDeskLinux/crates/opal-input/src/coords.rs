//! Surface → phone-stream coordinate mapping (port of `CoordinateMapper`).
//!
//! The remote Android canvas is presented inside the Wayland window with
//! **aspect-fit** semantics: when the stream aspect ratio differs from the
//! window's, symmetric letterbox (bars top/bottom) or pillarbox (bars
//! left/right) regions appear, and pointer coordinates inside those bars must
//! be mapped onto the nearest stream edge (clamped) so gestures started on a
//! bar still land inside the phone canvas.
//!
//! Wayland surface coordinates are already top-left origin (matching the
//! Android display), so the AppKit Y-flip branch of the macOS reference is
//! not needed. Coordinates exchanged with this module are **physical window
//! pixels** (logical surface coordinates multiplied by the compositor's
//! fractional scale) and **stream pixels** (the
//! [`VideoStreamConfig`](opal_contract::VideoStreamConfig) width/height).

/// A rectangle in window (surface) physical pixel coordinates.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Rect {
    /// Left edge.
    pub x: f32,
    /// Top edge.
    pub y: f32,
    /// Width.
    pub width: f32,
    /// Height.
    pub height: f32,
}

/// Current window/stream size pairing used by every coordinate consumer
/// (mouse mapping, touch tracking, candidate anchoring).
///
/// Update via [`CanvasGeometry::new`] whenever the window resizes or a
/// [`VideoStreamConfig`](opal_contract::VideoStreamConfig) changes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CanvasGeometry {
    /// Window surface width in physical pixels.
    pub window_width: u32,
    /// Window surface height in physical pixels.
    pub window_height: u32,
    /// Remote stream width in pixels.
    pub stream_width: u32,
    /// Remote stream height in pixels.
    pub stream_height: u32,
}

impl CanvasGeometry {
    /// Creates a geometry from window and stream pixel sizes.
    pub const fn new(
        window_width: u32,
        window_height: u32,
        stream_width: u32,
        stream_height: u32,
    ) -> Self {
        Self {
            window_width,
            window_height,
            stream_width,
            stream_height,
        }
    }

    /// `true` when every dimension is non-zero (mapping is possible).
    pub const fn is_valid(&self) -> bool {
        self.window_width > 0
            && self.window_height > 0
            && self.stream_width > 0
            && self.stream_height > 0
    }

    /// Aspect-fit rectangle of the stream inside the window
    /// ([`aspect_fit_rect`] with this geometry's stream dims), or `None`
    /// on invalid dims.
    pub fn content_rect(&self) -> Option<Rect> {
        aspect_fit_rect(
            self.stream_width,
            self.stream_height,
            self.window_width,
            self.window_height,
        )
    }

    /// Maps a window-physical-pixel point to stream pixels, clamping points
    /// that fall inside letterbox/pillarbox bars onto the nearest stream edge
    /// (port of `CoordinateMapper.mapViewPointToDisplay` with
    /// `clampToBounds = true`, the default used by the macOS client).
    pub fn map_to_stream(&self, x: f32, y: f32) -> Option<(f32, f32)> {
        self.map_with_policy(x, y, true)
    }

    /// Like [`CanvasGeometry::map_to_stream`] but returns `None` when the
    /// point falls outside the content rect (port of `clampToBounds = false`).
    pub fn map_to_stream_strict(&self, x: f32, y: f32) -> Option<(f32, f32)> {
        self.map_with_policy(x, y, false)
    }

    fn map_with_policy(&self, x: f32, y: f32, clamp: bool) -> Option<(f32, f32)> {
        if !self.is_valid() {
            return None;
        }
        let rect = self.content_rect()?;
        let norm_x = (x - rect.x) / rect.width;
        let norm_y = (y - rect.y) / rect.height;
        if !clamp && (!(0.0..=1.0).contains(&norm_x) || !(0.0..=1.0).contains(&norm_y)) {
            return None;
        }
        // Port detail: the macOS mapper scales to `videoWidth - 1` so the
        // rightmost window column lands on the last stream pixel.
        let max_x = (self.stream_width.max(1) - 1) as f32;
        let max_y = (self.stream_height.max(1) - 1) as f32;
        Some((
            norm_x.clamp(0.0, 1.0) * max_x,
            norm_y.clamp(0.0, 1.0) * max_y,
        ))
    }
}

/// Computes the aspect-fit display rectangle (in window pixels) where the
/// stream renders inside the window.
///
/// Port of `CoordinateMapper.aspectFitRect`; returns `None` when any
/// dimension is zero (the macOS degenerate "whole container" fallback is
/// unreachable from the mapping entry points, which validate dimensions
/// first).
pub fn aspect_fit_rect(
    stream_width: u32,
    stream_height: u32,
    window_width: u32,
    window_height: u32,
) -> Option<Rect> {
    if stream_width == 0 || stream_height == 0 || window_width == 0 || window_height == 0 {
        return None;
    }
    let video_aspect = stream_width as f32 / stream_height as f32;
    let container_aspect = window_width as f32 / window_height as f32;
    let (render_w, render_h) = if video_aspect > container_aspect {
        // Stream relatively wider: pillarbox (bars left/right).
        (window_width as f32, window_width as f32 / video_aspect)
    } else {
        // Stream relatively taller: letterbox (bars top/bottom).
        (window_height as f32 * video_aspect, window_height as f32)
    };
    Some(Rect {
        x: (window_width as f32 - render_w) * 0.5,
        y: (window_height as f32 - render_h) * 0.5,
        width: render_w,
        height: render_h,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{mouse, touch};

    fn close(a: f32, b: f32) -> bool {
        (a - b).abs() < 1e-3
    }

    #[test]
    fn letterbox_bars_top_bottom() {
        // 16:9 stream in a 4:3 window: bars above and below.
        let rect = aspect_fit_rect(1920, 1080, 800, 600).unwrap();
        assert!(close(rect.x, 0.0));
        assert!(close(rect.y, 75.0));
        assert!(close(rect.width, 800.0));
        assert!(close(rect.height, 450.0));
    }

    #[test]
    fn pillarbox_bars_left_right() {
        // 16:9 stream in a 2:1 window: bars left and right.
        let rect = aspect_fit_rect(1920, 1080, 1000, 500).unwrap();
        assert!(close(rect.x, (1000.0 - 888.889) / 2.0));
        assert!(close(rect.y, 0.0));
        assert!(close(rect.width, 888.889));
        assert!(close(rect.height, 500.0));
    }

    #[test]
    fn matching_aspect_fills_window() {
        let rect = aspect_fit_rect(1920, 1080, 1920, 1080).unwrap();
        assert!(close(rect.x, 0.0));
        assert!(close(rect.y, 0.0));
        assert!(close(rect.width, 1920.0));
        assert!(close(rect.height, 1080.0));
    }

    #[test]
    fn aspect_fit_rejects_invalid_dims() {
        assert!(aspect_fit_rect(0, 1080, 800, 600).is_none());
        assert!(aspect_fit_rect(1920, 1080, 0, 600).is_none());
    }

    #[test]
    fn map_boundaries_zero_and_max() {
        let geo = CanvasGeometry::new(800, 600, 1920, 1080);
        // Top-left inside content.
        let (x, y) = geo.map_to_stream(0.0, 75.0).unwrap();
        assert!(close(x, 0.0));
        assert!(close(y, 0.0));
        // Center.
        let (x, y) = geo.map_to_stream(400.0, 300.0).unwrap();
        assert!(close(x, 959.5));
        assert!(close(y, 539.5));
        // Bottom-right corner of the window clamps to the last stream pixel
        // (the port maps onto `stream - 1`, not `stream`).
        let (x, y) = geo.map_to_stream(800.0, 600.0).unwrap();
        assert!(close(x, 1919.0));
        assert!(close(y, 1079.0));
    }

    #[test]
    fn map_clamps_letterbox_bars_onto_nearest_edge() {
        let geo = CanvasGeometry::new(800, 600, 1920, 1080);
        // Above the content rect (inside the top bar).
        let (x, y) = geo.map_to_stream(400.0, 40.0).unwrap();
        assert!(close(x, 959.5));
        assert!(close(y, 0.0));
        // Below the content rect (inside the bottom bar).
        let (x, y) = geo.map_to_stream(400.0, 590.0).unwrap();
        assert!(close(x, 959.5));
        assert!(close(y, 1079.0));
    }

    #[test]
    fn map_clamps_pillarbox_bars_onto_nearest_edge() {
        let geo = CanvasGeometry::new(1000, 500, 1920, 1080);
        // Left bar.
        let (x, _) = geo.map_to_stream(10.0, 250.0).unwrap();
        assert!(close(x, 0.0));
        // Right bar.
        let (x, _) = geo.map_to_stream(990.0, 250.0).unwrap();
        assert!(close(x, 1919.0));
    }

    #[test]
    fn strict_mapping_rejects_bars() {
        let geo = CanvasGeometry::new(800, 600, 1920, 1080);
        assert!(geo.map_to_stream_strict(400.0, 40.0).is_none());
        assert!(geo.map_to_stream_strict(400.0, 590.0).is_none());
        let (x, y) = geo.map_to_stream_strict(400.0, 300.0).unwrap();
        assert!(close(x, 959.5));
        assert!(close(y, 539.5));
    }

    #[test]
    fn invalid_geometry_maps_to_none() {
        let geo = CanvasGeometry::new(0, 600, 1920, 1080);
        assert!(geo.map_to_stream(1.0, 1.0).is_none());
        let geo = CanvasGeometry::new(800, 600, 0, 0);
        assert!(geo.map_to_stream_strict(1.0, 1.0).is_none());
    }

    #[test]
    fn single_pixel_stream_maps_to_origin() {
        let geo = CanvasGeometry::new(800, 600, 1, 1);
        assert_eq!(geo.map_to_stream(400.0, 300.0), Some((0.0, 0.0)));
    }

    #[test]
    fn mouse_and_touch_modules_share_the_geometry() {
        // Sanity: the geometry type is re-used by both pointer modules so the
        // mapping stays consistent across input channels.
        let geo = CanvasGeometry::new(800, 600, 1920, 1080);
        assert!(mouse::mouse_move(400.0, 300.0, &geo).is_some());
        let mut tracker = touch::TouchTracker::new(geo);
        assert!(tracker.down(1, 400.0, 300.0).is_some());
    }
}
