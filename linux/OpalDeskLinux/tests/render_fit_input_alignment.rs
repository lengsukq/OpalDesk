//! Render/input alignment regression: the shell's aspect-fit viewport plan
//! (what is drawn) must agree with `opal_input::CanvasGeometry::content_rect`
//! (what is hit-tested) for every window/stream pairing used on device.
//!
//! Regression context: the shell committed video frames with `set_source`
//! but no `set_destination`, which per the viewporter protocol makes the
//! surface size become the *source* rectangle size — a 1920x1080 stream on a
//! 1280x720-logical window at fractional scale 1.5 committed a 1.5x
//! oversized surface, and the streamed desktop dock fell below the visible
//! screen area. `video_fit_plan` fixes the presentation; these tests pin the
//! plan to the input mapper's fitted rectangle.

use opal_input::CanvasGeometry;
use opal_wayland_shell::scaling::video_fit_plan;

/// The plan's destination rectangle (in window-logical pixels) must equal
/// the input mapper's content rectangle for the same pairing, up to the
/// mapper's f32 vs the plan's integer rounding (sub-pixel).
fn assert_plan_matches_mapper(window: (u32, u32), stream: (u32, u32)) {
    let plan = video_fit_plan(window, stream);
    let geo = CanvasGeometry::new(window.0, window.1, stream.0, stream.1);
    let rect = geo
        .content_rect()
        .expect("non-degenerate pairing has a content rect");
    let dest = plan.destination;
    assert!(
        (f64::from(rect.width) - f64::from(dest.0)).abs() <= 1.0,
        "window {window:?} stream {stream:?}: rendered width {} vs mapper width {}",
        dest.0,
        rect.width
    );
    assert!(
        (f64::from(rect.height) - f64::from(dest.1)).abs() <= 1.0,
        "window {window:?} stream {stream:?}: rendered height {} vs mapper height {}",
        dest.1,
        rect.height
    );
    let (ox, oy) = plan.geometry_origin;
    assert!(
        (f64::from(rect.x) - f64::from(ox)).abs() <= 1.0
            && (f64::from(rect.y) - f64::from(oy)).abs() <= 1.0,
        "window {window:?} stream {stream:?}: rendered origin ({ox},{oy}) vs mapper origin ({},{})",
        rect.x,
        rect.y
    );
    // Centering invariant: bars are split evenly (within the integer floor).
    assert_eq!(
        (window.0 - dest.0) as i32 - 2 * ox,
        (window.0 - dest.0) as i32 % 2,
        "horizontal bar split must be symmetric"
    );
    assert_eq!(
        (window.1 - dest.1) as i32 - 2 * oy,
        (window.1 - dest.1) as i32 % 2,
        "vertical bar split must be symmetric"
    );
    // Never exceed the window (would crop) nor collapse to zero.
    assert!(dest.0 <= window.0 && dest.1 <= window.1);
    assert!(dest.0 >= 1 && dest.1 >= 1);
}

#[test]
fn equal_aspects_fill_exactly_no_bars() {
    // The reported device geometry: 1280x720-logical window @1.5 with a
    // 1920x1080 stream — must map 1:1 onto the window.
    assert_plan_matches_mapper((1280, 720), (1920, 1080));
    assert_plan_matches_mapper((1920, 1080), (1920, 1080));
}

#[test]
fn letterbox_and_pillarbox_align_with_mapper() {
    // 16:9 stream in taller/shorter windows (interactive drags + fullscreen).
    assert_plan_matches_mapper((800, 600), (1920, 1080));
    assert_plan_matches_mapper((1000, 500), (1920, 1080));
    assert_plan_matches_mapper((1280, 1024), (1920, 1080));
    assert_plan_matches_mapper((720, 1600), (1280, 720));
}

#[test]
fn transient_mismatched_stream_before_device_rerender() {
    // Window already resized but the device still sends the old canvas:
    // the plan letterboxes instead of cropping the dock off-screen.
    assert_plan_matches_mapper((1280, 800), (1920, 1080));
    assert_plan_matches_mapper((1600, 720), (1920, 1080));
}

#[test]
fn fit_point_maps_like_input_mapper() {
    // End-to-end: a click at the rendered top-left of the video (surface
    // coords shifted by the window-geometry origin) must land on stream
    // pixel (0, 0), exactly as the mapper's content rect predicts.
    let window = (800, 600);
    let stream = (1920, 1080);
    let plan = video_fit_plan(window, stream);
    let geo = CanvasGeometry::new(window.0, window.1, stream.0, stream.1);
    let (x, y) = geo
        .map_to_stream(
            f64::from(plan.geometry_origin.0) as f32,
            f64::from(plan.geometry_origin.1) as f32,
        )
        .expect("content-rect origin maps inside the stream");
    assert!(
        x.abs() < 2.0 && y.abs() < 2.0,
        "mapped ({x},{y}) not near origin"
    );
}
