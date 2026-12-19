//! Wayland touch sequences -> OpalCast multi-touch events.
//!
//! [`TouchTracker`] maintains the currently active pointers of one
//! `wl_touch` slot and assembles Android `MotionEvent` semantics
//! (`ACTION_DOWN` / `ACTION_POINTER_DOWN` / `ACTION_MOVE` /
//! `ACTION_POINTER_UP` / `ACTION_UP` / `ACTION_CANCEL` with a correct
//! `action_index`), which the OpalCast daemon encodes into `INPUT_TOUCH`
//! frames.
//!
//! Pure bookkeeping only: the bin calls these methods from its `wl_touch`
//! handler; coordinates are mapped through the aspect-fit mapping
//! ([`crate::coords`]) with clamping, and pointer pressure is reported as
//! `1.0` because the Wayland touch protocol carries no pressure information.

use crate::coords::CanvasGeometry;
use opal_contract::{ControlCommand, TouchAction, TouchEvent, TouchPointer};

/// Tracks the active pointers of one Wayland touch seat and produces
/// Android-semantic touch events.
#[derive(Debug, Clone)]
pub struct TouchTracker {
    geometry: CanvasGeometry,
    /// Active pointers paired with their Wayland touch id, in the order the
    /// fingers went down (Android requires stable ordering per gesture).
    pointers: Vec<(u32, TouchPointer)>,
}

impl TouchTracker {
    /// Creates a tracker for the given window/stream geometry.
    pub fn new(geometry: CanvasGeometry) -> Self {
        Self {
            geometry,
            pointers: Vec::new(),
        }
    }

    /// Replaces the geometry (window resize / stream reconfiguration).
    pub fn set_geometry(&mut self, geometry: CanvasGeometry) {
        self.geometry = geometry;
    }

    /// Current geometry.
    pub fn geometry(&self) -> CanvasGeometry {
        self.geometry
    }

    /// Number of currently active pointers.
    pub fn pointer_count(&self) -> usize {
        self.pointers.len()
    }

    /// Snapshot of the currently active pointers (stream coordinates).
    pub fn active_pointers(&self) -> Vec<TouchPointer> {
        self.pointers.iter().map(|(_, p)| p.clone()).collect()
    }

    fn snapshot(&self) -> Vec<TouchPointer> {
        self.pointers.iter().map(|(_, p)| p.clone()).collect()
    }

    fn event(&self, action: TouchAction, action_index: usize) -> TouchEvent {
        TouchEvent {
            action,
            action_index: action_index as u32,
            pointers: self.snapshot(),
        }
    }

    fn map(&self, x: f32, y: f32) -> Option<(f32, f32)> {
        self.geometry.map_to_stream(x, y)
    }

    /// A new finger touched down (`wl_touch.down`).
    ///
    /// Returns the assembled `ACTION_DOWN` (first finger) or
    /// `ACTION_POINTER_DOWN` (subsequent fingers) command, or `None` when the
    /// id is already active or the geometry is invalid.
    pub fn down(&mut self, wl_id: u32, x: f32, y: f32) -> Option<ControlCommand> {
        if self.pointers.iter().any(|(id, _)| *id == wl_id) {
            return None;
        }
        let (x, y) = self.map(x, y)?;
        self.pointers.push((
            wl_id,
            TouchPointer {
                pointer_id: wl_id,
                x,
                y,
                pressure: 1.0,
            },
        ));
        let index = self.pointers.len() - 1;
        let action = if index == 0 {
            TouchAction::Down
        } else {
            TouchAction::PointerDown
        };
        Some(ControlCommand::SendTouch(self.event(action, index)))
    }

    /// An active finger moved (`wl_touch.motion`).
    ///
    /// Returns the assembled `ACTION_MOVE` command, or `None` when the id is
    /// not active or the geometry is invalid.
    pub fn motion(&mut self, wl_id: u32, x: f32, y: f32) -> Option<ControlCommand> {
        let (mx, my) = self.map(x, y)?;
        let index = self.pointers.iter().position(|(id, _)| *id == wl_id)?;
        self.pointers[index].1.x = mx;
        self.pointers[index].1.y = my;
        Some(ControlCommand::SendTouch(
            self.event(TouchAction::Move, index),
        ))
    }

    /// A finger lifted (`wl_touch.up`).
    ///
    /// The event still contains the lifted pointer (Android convention), with
    /// `action_index` pointing at it: `ACTION_UP` for the last finger,
    /// `ACTION_POINTER_UP` otherwise. Returns `None` when the id is not
    /// active.
    pub fn up(&mut self, wl_id: u32) -> Option<ControlCommand> {
        let index = self.pointers.iter().position(|(id, _)| *id == wl_id)?;
        let action = if self.pointers.len() == 1 {
            TouchAction::Up
        } else {
            TouchAction::PointerUp
        };
        let event = self.event(action, index);
        self.pointers.remove(index);
        Some(ControlCommand::SendTouch(event))
    }

    /// The gesture was cancelled (`wl_touch.cancel`); all pointers are
    /// dropped and one `ACTION_CANCEL` event is emitted.
    pub fn cancel(&mut self) -> Option<ControlCommand> {
        if self.pointers.is_empty() {
            return None;
        }
        let event = self.event(TouchAction::Cancel, 0);
        self.pointers.clear();
        Some(ControlCommand::SendTouch(event))
    }

    /// Forgets every active pointer without emitting an event (call when the
    /// seat or the surface is destroyed).
    pub fn reset(&mut self) {
        self.pointers.clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::coords::CanvasGeometry;

    fn geo() -> CanvasGeometry {
        CanvasGeometry::new(800, 600, 1920, 1080)
    }

    fn event_of(cmd: ControlCommand) -> TouchEvent {
        match cmd {
            ControlCommand::SendTouch(e) => e,
            other => panic!("expected SendTouch, got {other:?}"),
        }
    }

    #[test]
    fn first_down_is_action_down() {
        let mut t = TouchTracker::new(geo());
        let e = event_of(t.down(7, 400.0, 300.0).unwrap());
        assert_eq!(e.action, TouchAction::Down);
        assert_eq!(e.action_index, 0);
        assert_eq!(e.pointers.len(), 1);
        assert_eq!(e.pointers[0].pointer_id, 7);
        // 400x300 in a 4:3 window with a 16:9 stream -> center of stream.
        assert!((e.pointers[0].x - 959.5).abs() < 1e-3);
        assert!((e.pointers[0].y - 539.5).abs() < 1e-3);
        assert!((e.pointers[0].pressure - 1.0).abs() < 1e-6);
    }

    #[test]
    fn second_pointer_is_pointer_down_with_index() {
        let mut t = TouchTracker::new(geo());
        t.down(7, 400.0, 300.0);
        let e = event_of(t.down(8, 100.0, 100.0).unwrap());
        assert_eq!(e.action, TouchAction::PointerDown);
        assert_eq!(e.action_index, 1);
        assert_eq!(e.pointers.len(), 2);
        assert_eq!(e.pointers[1].pointer_id, 8);
    }

    #[test]
    fn motion_updates_coordinates() {
        let mut t = TouchTracker::new(geo());
        t.down(7, 400.0, 300.0);
        t.down(8, 100.0, 100.0);
        let e = event_of(t.motion(8, 800.0, 600.0).unwrap());
        assert_eq!(e.action, TouchAction::Move);
        assert_eq!(e.action_index, 1);
        // Clamped corner mapping (bottom-right of window).
        assert!((e.pointers[1].x - 1919.0).abs() < 1e-3);
        assert!((e.pointers[1].y - 1079.0).abs() < 1e-3);
        assert!((e.pointers[0].x - 959.5).abs() < 1e-3);
    }

    #[test]
    fn pointer_up_includes_lifted_pointer_then_up_drops_last() {
        let mut t = TouchTracker::new(geo());
        t.down(7, 400.0, 300.0);
        t.down(8, 100.0, 100.0);
        // Lifting finger 0 of 2 -> ACTION_POINTER_UP pointing at index 0,
        // and the event still contains both pointers.
        let e = event_of(t.up(7).unwrap());
        assert_eq!(e.action, TouchAction::PointerUp);
        assert_eq!(e.action_index, 0);
        assert_eq!(e.pointers.len(), 2);
        assert_eq!(t.pointer_count(), 1);
        // Lifting the last finger -> ACTION_UP with only that pointer.
        let e = event_of(t.up(8).unwrap());
        assert_eq!(e.action, TouchAction::Up);
        assert_eq!(e.action_index, 0);
        assert_eq!(e.pointers.len(), 1);
        assert_eq!(e.pointers[0].pointer_id, 8);
        assert_eq!(t.pointer_count(), 0);
    }

    #[test]
    fn cancel_flushes_all_pointers() {
        let mut t = TouchTracker::new(geo());
        t.down(7, 400.0, 300.0);
        t.down(8, 100.0, 100.0);
        let e = event_of(t.cancel().unwrap());
        assert_eq!(e.action, TouchAction::Cancel);
        assert_eq!(e.pointers.len(), 2);
        assert_eq!(t.pointer_count(), 0);
        // Cancelling with no active pointers yields nothing.
        assert!(t.cancel().is_none());
    }

    #[test]
    fn duplicate_and_unknown_ids_are_rejected() {
        let mut t = TouchTracker::new(geo());
        t.down(7, 400.0, 300.0);
        assert!(t.down(7, 0.0, 0.0).is_none());
        assert!(t.motion(9, 0.0, 0.0).is_none());
        assert!(t.up(9).is_none());
    }

    #[test]
    fn invalid_geometry_rejects_events() {
        let mut t = TouchTracker::new(CanvasGeometry::new(0, 0, 0, 0));
        assert!(t.down(7, 10.0, 10.0).is_none());
    }

    #[test]
    fn set_geometry_switches_mapping() {
        let mut t = TouchTracker::new(CanvasGeometry::new(800, 600, 1920, 1080));
        t.set_geometry(CanvasGeometry::new(1920, 1080, 1920, 1080));
        assert_eq!(t.geometry(), CanvasGeometry::new(1920, 1080, 1920, 1080));
        let e = event_of(t.down(3, 1920.0, 1080.0).unwrap());
        assert!((e.pointers[0].x - 1919.0).abs() < 1e-3);
        assert!((e.pointers[0].y - 1079.0).abs() < 1e-3);
    }
}
