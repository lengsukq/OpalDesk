//! Android `KeyEvent.metaState` synthesis from Linux keyboard modifier state.
//!
//! [`crate::route::KeyboardRouter`] keeps a [`ModifierState`] updated from
//! evdev modifier key transitions and uses it to stamp the Android meta-state
//! bitmask onto every [`KeyEvent`](opal_contract::KeyEvent) it emits. The bit
//! values in [`kmeta`] mirror `android.view.KeyEvent.META_*` exactly; the
//! macOS port (`KeyCodeMapper.mapModifiers`) sets both the generic `*_ON` bit
//! and the side-specific `*_LEFT_ON`/`*_RIGHT_ON` bit, which this module does
//! as well — Linux evdev additionally distinguishes left/right, so both sides
//! can be tracked independently.

/// Android `android.view.KeyEvent.META_*` bitmask values.
///
/// Bit values are frozen by the Android public API; the macOS reference
/// (`KeyCodeMapper.AndroidMetaState`) confirms the shift/alt/ctrl/meta/caps
/// constants, and `META_NUM_LOCK_ON` / `META_SCROLL_LOCK_ON` follow the same
/// frozen numbering.
pub mod kmeta {
    /// `META_SHIFT_ON`.
    pub const SHIFT_ON: u32 = 0x0000_0001;
    /// `META_ALT_ON`.
    pub const ALT_ON: u32 = 0x0000_0002;
    /// `META_SYM_ON`.
    pub const SYM_ON: u32 = 0x0000_0004;
    /// `META_FUNCTION_ON`.
    pub const FUNCTION_ON: u32 = 0x0000_0008;
    /// `META_ALT_LEFT_ON`.
    pub const ALT_LEFT_ON: u32 = 0x0000_0010;
    /// `META_ALT_RIGHT_ON`.
    pub const ALT_RIGHT_ON: u32 = 0x0000_0020;
    /// `META_SHIFT_LEFT_ON`.
    pub const SHIFT_LEFT_ON: u32 = 0x0000_0040;
    /// `META_SHIFT_RIGHT_ON`.
    pub const SHIFT_RIGHT_ON: u32 = 0x0000_0080;
    /// `META_CTRL_ON`.
    pub const CTRL_ON: u32 = 0x0000_1000;
    /// `META_CTRL_LEFT_ON`.
    pub const CTRL_LEFT_ON: u32 = 0x0000_2000;
    /// `META_CTRL_RIGHT_ON`.
    pub const CTRL_RIGHT_ON: u32 = 0x0000_4000;
    /// `META_META_ON`.
    pub const META_ON: u32 = 0x0001_0000;
    /// `META_META_LEFT_ON`.
    pub const META_LEFT_ON: u32 = 0x0002_0000;
    /// `META_META_RIGHT_ON`.
    pub const META_RIGHT_ON: u32 = 0x0004_0000;
    /// `META_CAPS_LOCK_ON`.
    pub const CAPS_LOCK_ON: u32 = 0x0010_0000;
    /// `META_NUM_LOCK_ON`.
    pub const NUM_LOCK_ON: u32 = 0x0020_0000;
    /// `META_SCROLL_LOCK_ON`.
    pub const SCROLL_LOCK_ON: u32 = 0x0040_0000;
}

/// Held state of every keyboard modifier, tracked per side for the momentary
/// modifiers (Shift/Ctrl/Alt/Meta) and as lock bits for Caps/Num/Scroll Lock.
///
/// The integration layer (bin) may either let
/// [`KeyboardRouter`](crate::route::KeyboardRouter) maintain the state from
/// evdev transitions via [`ModifierState::apply_key`], or write the fields
/// directly from the authoritative `wl_keyboard.modifiers` event (fields are
/// public on purpose; `Locked`/`Depressed` maps to the lock and side bits).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct ModifierState {
    /// Left Shift held.
    pub shift_left: bool,
    /// Right Shift held.
    pub shift_right: bool,
    /// Left Ctrl held.
    pub ctrl_left: bool,
    /// Right Ctrl held.
    pub ctrl_right: bool,
    /// Left Alt held.
    pub alt_left: bool,
    /// Right Alt held.
    pub alt_right: bool,
    /// Left Meta (Super) held.
    pub meta_left: bool,
    /// Right Meta (Super) held.
    pub meta_right: bool,
    /// Caps Lock active.
    pub caps_lock: bool,
    /// Num Lock active.
    pub num_lock: bool,
    /// Scroll Lock active.
    pub scroll_lock: bool,
}

impl ModifierState {
    /// Synthesizes the Android `metaState` bitmask for the current state.
    ///
    /// Mirrors `KeyCodeMapper.mapModifiers`: a held momentary modifier sets
    /// both the generic `*_ON` bit and its side-specific bit; lock bits set
    /// their `META_*_LOCK_ON` bit.
    pub fn meta_state(self) -> u32 {
        use kmeta::*;
        let mut m = 0;
        if self.shift_left || self.shift_right {
            m |= SHIFT_ON;
        }
        if self.shift_left {
            m |= SHIFT_LEFT_ON;
        }
        if self.shift_right {
            m |= SHIFT_RIGHT_ON;
        }
        if self.ctrl_left || self.ctrl_right {
            m |= CTRL_ON;
        }
        if self.ctrl_left {
            m |= CTRL_LEFT_ON;
        }
        if self.ctrl_right {
            m |= CTRL_RIGHT_ON;
        }
        if self.alt_left || self.alt_right {
            m |= ALT_ON;
        }
        if self.alt_left {
            m |= ALT_LEFT_ON;
        }
        if self.alt_right {
            m |= ALT_RIGHT_ON;
        }
        if self.meta_left || self.meta_right {
            m |= META_ON;
        }
        if self.meta_left {
            m |= META_LEFT_ON;
        }
        if self.meta_right {
            m |= META_RIGHT_ON;
        }
        if self.caps_lock {
            m |= CAPS_LOCK_ON;
        }
        if self.num_lock {
            m |= NUM_LOCK_ON;
        }
        if self.scroll_lock {
            m |= SCROLL_LOCK_ON;
        }
        m
    }

    /// `true` when either Shift side is held.
    pub fn is_shift_held(self) -> bool {
        self.shift_left || self.shift_right
    }

    /// `true` when either Ctrl side is held.
    pub fn is_ctrl_held(self) -> bool {
        self.ctrl_left || self.ctrl_right
    }

    /// `true` when either Alt side is held.
    pub fn is_alt_held(self) -> bool {
        self.alt_left || self.alt_right
    }

    /// `true` when either Meta (Super) side is held.
    pub fn is_meta_held(self) -> bool {
        self.meta_left || self.meta_right
    }

    /// Applies an evdev modifier/lock key transition.
    ///
    /// Momentary modifiers follow the press state; lock keys toggle on
    /// key-down only (a lock release must not undo the lock). Returns `true`
    /// when `evdev_code` was recognized as a modifier or lock key — mirroring
    /// `KeyCodeMapper.isModifierKeyCode` — so callers know whether the event
    /// should also be forwarded as a modifier `KeyEvent`.
    pub fn apply_key(&mut self, evdev_code: u16, down: bool) -> bool {
        use crate::keycode::evdev::*;
        match evdev_code {
            KEY_LEFTSHIFT => self.shift_left = down,
            KEY_RIGHTSHIFT => self.shift_right = down,
            KEY_LEFTCTRL => self.ctrl_left = down,
            KEY_RIGHTCTRL => self.ctrl_right = down,
            KEY_LEFTALT => self.alt_left = down,
            KEY_RIGHTALT => self.alt_right = down,
            KEY_LEFTMETA => self.meta_left = down,
            KEY_RIGHTMETA => self.meta_right = down,
            KEY_CAPSLOCK => {
                if down {
                    self.caps_lock = !self.caps_lock;
                }
            }
            KEY_NUMLOCK => {
                if down {
                    self.num_lock = !self.num_lock;
                }
            }
            KEY_SCROLLLOCK => {
                if down {
                    self.scroll_lock = !self.scroll_lock;
                }
            }
            _ => return false,
        }
        true
    }

    /// Clears all held modifiers and locks (call on keyboard focus loss).
    pub fn reset(&mut self) {
        *self = Self::default();
    }
}

/// Synthesizes the Android meta state for a non-modifier key press, with the
/// optional Meta→Ctrl promotion ported from `KeyCodeMapper.map`.
///
/// When `promote_meta_to_ctrl` is set, a Meta/Super-modified press of a
/// [`standard shortcut key`](crate::keycode::is_standard_shortcut_code) (e.g.
/// Super+C) is reported with `META_CTRL_*` bits instead of `META_META_*` bits
/// so Android apps receive the desktop-shortcut chord they expect.
#[must_use]
pub fn key_meta_state(mods: &ModifierState, evdev_code: u16, promote_meta_to_ctrl: bool) -> u32 {
    use kmeta::*;
    let mut meta = mods.meta_state();
    if promote_meta_to_ctrl
        && mods.is_meta_held()
        && !mods.is_ctrl_held()
        && crate::keycode::is_standard_shortcut_code(evdev_code)
    {
        meta &= !(META_ON | META_LEFT_ON | META_RIGHT_ON);
        meta |= CTRL_ON;
        if mods.meta_left {
            meta |= CTRL_LEFT_ON;
        }
        if mods.meta_right {
            meta |= CTRL_RIGHT_ON;
        }
    }
    meta
}

#[cfg(test)]
mod tests {
    use super::kmeta::*;
    use super::*;

    fn left_mods(ctrl: bool, shift: bool, alt: bool, meta: bool) -> ModifierState {
        ModifierState {
            ctrl_left: ctrl,
            shift_left: shift,
            alt_left: alt,
            meta_left: meta,
            ..ModifierState::default()
        }
    }

    #[test]
    fn empty_state_yields_zero_meta() {
        assert_eq!(ModifierState::default().meta_state(), 0);
    }

    #[test]
    fn left_shift_sets_generic_and_left_bits() {
        let m = left_mods(false, true, false, false);
        assert_eq!(m.meta_state(), SHIFT_ON | SHIFT_LEFT_ON);
    }

    #[test]
    fn right_shift_sets_generic_and_right_bits() {
        let m = ModifierState {
            shift_right: true,
            ..ModifierState::default()
        };
        assert_eq!(m.meta_state(), SHIFT_ON | SHIFT_RIGHT_ON);
    }

    #[test]
    fn ctrl_shift_t_combo() {
        let m = left_mods(true, true, false, false);
        assert_eq!(
            m.meta_state(),
            CTRL_ON | CTRL_LEFT_ON | SHIFT_ON | SHIFT_LEFT_ON
        );
    }

    #[test]
    fn alt_tab_combo() {
        let m = left_mods(false, false, true, false);
        assert_eq!(m.meta_state(), ALT_ON | ALT_LEFT_ON);
    }

    #[test]
    fn both_sides_of_alt() {
        let m = ModifierState {
            alt_left: true,
            alt_right: true,
            ..ModifierState::default()
        };
        assert_eq!(m.meta_state(), ALT_ON | ALT_LEFT_ON | ALT_RIGHT_ON);
    }

    #[test]
    fn lock_bits() {
        let m = ModifierState {
            caps_lock: true,
            num_lock: true,
            ..ModifierState::default()
        };
        assert_eq!(m.meta_state(), CAPS_LOCK_ON | NUM_LOCK_ON);
    }

    #[test]
    fn held_predicates() {
        let m = left_mods(true, false, false, false);
        assert!(m.is_ctrl_held());
        assert!(!m.is_shift_held());
        assert!(!m.is_alt_held());
        assert!(!m.is_meta_held());
    }

    #[test]
    fn apply_key_tracks_transitions() {
        use crate::keycode::evdev::*;
        let mut m = ModifierState::default();
        assert!(m.apply_key(KEY_LEFTSHIFT, true));
        assert_eq!(m.meta_state(), SHIFT_ON | SHIFT_LEFT_ON);
        assert!(m.apply_key(KEY_LEFTSHIFT, false));
        assert_eq!(m.meta_state(), 0);
        // Right Ctrl is tracked independently.
        assert!(m.apply_key(KEY_RIGHTCTRL, true));
        assert_eq!(m.meta_state(), CTRL_ON | CTRL_RIGHT_ON);
    }

    #[test]
    fn apply_key_toggles_locks_on_down_only() {
        use crate::keycode::evdev::*;
        let mut m = ModifierState::default();
        assert!(m.apply_key(KEY_CAPSLOCK, true));
        assert!(m.caps_lock);
        // Release of the lock key must not undo the lock.
        assert!(m.apply_key(KEY_CAPSLOCK, false));
        assert!(m.caps_lock);
        assert!(m.apply_key(KEY_CAPSLOCK, true));
        assert!(!m.caps_lock);
        assert!(m.apply_key(KEY_NUMLOCK, true));
        assert!(m.num_lock);
        // Non-modifier codes are not recognized.
        assert!(!m.apply_key(KEY_A, true));
    }

    #[test]
    fn reset_clears_everything() {
        let mut m = left_mods(true, true, true, true);
        m.num_lock = true;
        m.reset();
        assert_eq!(m, ModifierState::default());
    }

    #[test]
    fn promotion_replaces_meta_with_ctrl() {
        use crate::keycode::evdev::*;
        let m = left_mods(false, false, false, true); // Super held
                                                      // Super+C promotes to Ctrl+C.
        let promoted = key_meta_state(&m, KEY_C, true);
        assert_eq!(promoted, CTRL_ON | CTRL_LEFT_ON);
        // Without the promotion flag the Meta bits stay.
        assert_eq!(key_meta_state(&m, KEY_C, false), META_ON | META_LEFT_ON);
        // Keys outside the standard shortcut set keep the Meta bits.
        assert_eq!(key_meta_state(&m, KEY_D, true), META_ON | META_LEFT_ON);
    }

    #[test]
    fn promotion_skipped_when_ctrl_already_held() {
        use crate::keycode::evdev::*;
        let m = left_mods(true, false, false, true); // Ctrl + Super
        assert_eq!(
            key_meta_state(&m, KEY_C, true),
            CTRL_ON | CTRL_LEFT_ON | META_ON | META_LEFT_ON
        );
    }
}
