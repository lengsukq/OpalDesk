//! Wayland pointer events → OpalCast mouse commands.
//!
//! Pure functions only: the bin calls these from its `wl_pointer` handler,
//! passing surface coordinates in **physical pixels** and the current
//! [`CanvasGeometry`](crate::CanvasGeometry). Coordinates are mapped through
//! the aspect-fit mapping ([`crate::coords`]) with clamping, mirroring the
//! macOS client's `CoordinateMapper` defaults.
//!
//! Button codes on the wire are the Android `MotionEvent.BUTTON_*` bits
//! (`action_button` for the triggering button, `buttons` for the full pressed
//! snapshot); Wayland delivers Linux evdev `BTN_*` codes, which
//! [`map_button`] converts.

use crate::coords::CanvasGeometry;
use opal_contract::{ControlCommand, MouseAction, MouseEvent};

/// Android `android.view.MotionEvent.BUTTON_*` button bitmask values.
pub mod button {
    /// Primary (left) button.
    pub const PRIMARY: u32 = 1;
    /// Secondary (right) button.
    pub const SECONDARY: u32 = 2;
    /// Tertiary (middle) button.
    pub const TERTIARY: u32 = 4;
    /// Back side button.
    pub const BACK: u32 = 8;
    /// Forward side button.
    pub const FORWARD: u32 = 16;
}

/// Linux evdev mouse button codes (`linux/input-event-codes.h`).
pub mod evdev_button {
    /// Left button.
    pub const BTN_LEFT: u16 = 0x110;
    /// Right button.
    pub const BTN_RIGHT: u16 = 0x111;
    /// Middle button.
    pub const BTN_MIDDLE: u16 = 0x112;
    /// Side button (back).
    pub const BTN_SIDE: u16 = 0x113;
    /// Extra button (forward).
    pub const BTN_EXTRA: u16 = 0x114;
    /// Forward button.
    pub const BTN_FORWARD: u16 = 0x115;
    /// Back button.
    pub const BTN_BACK: u16 = 0x116;
    /// Task button.
    pub const BTN_TASK: u16 = 0x117;
}

/// Maps a Linux evdev mouse button code onto the Android
/// `MotionEvent.BUTTON_*` bitmask value; `None` for unmapped buttons.
#[must_use]
pub fn map_button(evdev_button: u16) -> Option<u32> {
    use evdev_button::*;
    match evdev_button {
        BTN_LEFT => Some(button::PRIMARY),
        BTN_RIGHT => Some(button::SECONDARY),
        BTN_MIDDLE => Some(button::TERTIARY),
        BTN_SIDE | BTN_BACK => Some(button::BACK),
        BTN_EXTRA | BTN_FORWARD => Some(button::FORWARD),
        _ => None,
    }
}

fn mapped(x: f32, y: f32, geo: &CanvasGeometry) -> Option<(f32, f32)> {
    geo.map_to_stream(x, y)
}

fn command(
    action: MouseAction,
    x: f32,
    y: f32,
    buttons: u32,
    action_button: u32,
    h_scroll: f32,
    v_scroll: f32,
) -> ControlCommand {
    ControlCommand::SendMouse(MouseEvent {
        action,
        x,
        y,
        buttons,
        action_button,
        h_scroll,
        v_scroll,
    })
}

/// Builds an absolute-move command for a `wl_pointer.motion` event.
///
/// Returns `None` when the geometry is invalid (nothing to map onto).
pub fn mouse_move(x: f32, y: f32, geo: &CanvasGeometry) -> Option<ControlCommand> {
    let (x, y) = mapped(x, y, geo)?;
    Some(command(MouseAction::MoveAbs, x, y, 0, 0, 0.0, 0.0))
}

/// Builds a button-press command for a `wl_pointer.button(PRESSED)` event.
///
/// `pressed_buttons` is the Android-button bitmask snapshot of the pressed
/// set **including** the button being pressed (the compositor's state at
/// event time). Returns `None` for unknown buttons or invalid geometry.
pub fn mouse_button_down(
    evdev_button: u16,
    pressed_buttons: u32,
    x: f32,
    y: f32,
    geo: &CanvasGeometry,
) -> Option<ControlCommand> {
    let action_button = map_button(evdev_button)?;
    let (x, y) = mapped(x, y, geo)?;
    Some(command(
        MouseAction::ButtonDown,
        x,
        y,
        pressed_buttons,
        action_button,
        0.0,
        0.0,
    ))
}

/// Builds a button-release command for a `wl_pointer.button(RELEASED)` event.
///
/// `pressed_buttons` is the Android-button bitmask snapshot at event time
/// (**still including** the button being released). Returns `None` for
/// unknown buttons or invalid geometry.
pub fn mouse_button_up(
    evdev_button: u16,
    pressed_buttons: u32,
    x: f32,
    y: f32,
    geo: &CanvasGeometry,
) -> Option<ControlCommand> {
    let action_button = map_button(evdev_button)?;
    let (x, y) = mapped(x, y, geo)?;
    Some(command(
        MouseAction::ButtonUp,
        x,
        y,
        pressed_buttons,
        action_button,
        0.0,
        0.0,
    ))
}

/// Builds a scroll command from `wl_pointer.axis` deltas.
///
/// Deltas are passed through with the signs the compositor delivers
/// (`wl_pointer.axis` value: positive = scroll down / towards the user);
/// sign calibration against the daemon's `MotionEvent.AXIS_*` expectations is
/// a Wave 5 on-device validation item. The hover position travels with the
/// event so the device can scroll under the cursor.
pub fn mouse_scroll(
    h_scroll: f32,
    v_scroll: f32,
    x: f32,
    y: f32,
    geo: &CanvasGeometry,
) -> Option<ControlCommand> {
    let (x, y) = mapped(x, y, geo)?;
    Some(command(MouseAction::Scroll, x, y, 0, 0, h_scroll, v_scroll))
}

/// Builds a hover-exit command for a `wl_pointer.leave` event.
pub fn mouse_hover_exit() -> ControlCommand {
    command(MouseAction::HoverExit, 0.0, 0.0, 0, 0, 0.0, 0.0)
}

#[cfg(test)]
mod tests {
    use super::button;
    use super::evdev_button::*;
    use super::*;
    use crate::coords::CanvasGeometry;
    use opal_contract::{MouseAction, MouseEvent};

    fn geo() -> CanvasGeometry {
        CanvasGeometry::new(800, 600, 1920, 1080)
    }

    fn parts(cmd: ControlCommand) -> MouseEvent {
        match cmd {
            ControlCommand::SendMouse(m) => m,
            other => panic!("expected SendMouse, got {other:?}"),
        }
    }

    #[test]
    fn maps_buttons_to_android_bits() {
        assert_eq!(map_button(BTN_LEFT), Some(button::PRIMARY));
        assert_eq!(map_button(BTN_RIGHT), Some(button::SECONDARY));
        assert_eq!(map_button(BTN_MIDDLE), Some(button::TERTIARY));
        assert_eq!(map_button(BTN_SIDE), Some(button::BACK));
        assert_eq!(map_button(BTN_BACK), Some(button::BACK));
        assert_eq!(map_button(BTN_EXTRA), Some(button::FORWARD));
        assert_eq!(map_button(BTN_FORWARD), Some(button::FORWARD));
        assert_eq!(map_button(BTN_TASK), None);
        assert_eq!(map_button(0x200), None); // BTN_JOYSTICK range
    }

    #[test]
    fn move_maps_through_geometry() {
        let m = parts(mouse_move(400.0, 300.0, &geo()).unwrap());
        assert_eq!(m.action, MouseAction::MoveAbs);
        assert!((m.x - 959.5).abs() < 1e-3);
        assert!((m.y - 539.5).abs() < 1e-3);
        assert_eq!(m.buttons, 0);
        assert_eq!(m.action_button, 0);
    }

    #[test]
    fn move_is_none_on_invalid_geometry() {
        let bad = CanvasGeometry::new(0, 0, 1920, 1080);
        assert!(mouse_move(10.0, 10.0, &bad).is_none());
    }

    #[test]
    fn button_down_carries_action_and_pressed_bits() {
        let m = parts(mouse_button_down(BTN_LEFT, button::PRIMARY, 400.0, 300.0, &geo()).unwrap());
        assert_eq!(m.action, MouseAction::ButtonDown);
        assert_eq!(m.action_button, button::PRIMARY);
        assert_eq!(m.buttons, button::PRIMARY);
        // Right button pressed while left already held.
        let m = parts(
            mouse_button_down(
                BTN_RIGHT,
                button::PRIMARY | button::SECONDARY,
                400.0,
                300.0,
                &geo(),
            )
            .unwrap(),
        );
        assert_eq!(m.action_button, button::SECONDARY);
        assert_eq!(m.buttons, button::PRIMARY | button::SECONDARY);
    }

    #[test]
    fn button_up_keeps_snapshot_with_released_button() {
        let m = parts(mouse_button_up(BTN_LEFT, button::PRIMARY, 400.0, 300.0, &geo()).unwrap());
        assert_eq!(m.action, MouseAction::ButtonUp);
        assert_eq!(m.action_button, button::PRIMARY);
        assert_eq!(m.buttons, button::PRIMARY);
    }

    #[test]
    fn unknown_button_is_none() {
        assert!(mouse_button_down(0x117, 0, 0.0, 0.0, &geo()).is_none());
        assert!(mouse_button_up(0x117, 0, 0.0, 0.0, &geo()).is_none());
    }

    #[test]
    fn scroll_passes_deltas_and_position() {
        let m = parts(mouse_scroll(2.0, -3.0, 400.0, 300.0, &geo()).unwrap());
        assert_eq!(m.action, MouseAction::Scroll);
        assert!((m.h_scroll - 2.0).abs() < 1e-6);
        assert!((m.v_scroll + 3.0).abs() < 1e-6);
        assert!((m.x - 959.5).abs() < 1e-3);
    }

    #[test]
    fn hover_exit_has_zero_fields() {
        let m = parts(mouse_hover_exit());
        assert_eq!(m.action, MouseAction::HoverExit);
        assert_eq!(m.buttons, 0);
        assert_eq!(m.action_button, 0);
    }
}
