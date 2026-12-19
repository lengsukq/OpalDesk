//! Linux evdev keycode → Android `KeyEvent` keycode mapping table.
//!
//! Wayland `wl_keyboard.key` values are raw Linux evdev keycodes from
//! `linux/input-event-codes.h`; xkbcommon adds a fixed `+8` offset on top of
//! them, so this module consumes **evdev** codes (`u16`) directly. Each code
//! maps onto the Android `android.view.KeyEvent.KEYCODE_*` number carried by
//! the OpalCast `INPUT_KEY` payload ([`opal_contract::KeyEvent`]).
//!
//! The table is ported from the macOS client's `KeyCodeMapper.swift` (which
//! maps Apple virtual keycodes onto the same Android constants) and
//! re-anchored to Linux evdev codes verified against
//! `/usr/include/linux/input-event-codes.h`.
//!
//! Codes without a faithful Android equivalent (JP IME conversion keys,
//! F13-F24, vendor launch keys, ...) resolve to [`evdev_to_android`] → `None`
//! and are safely skipped by the routing layer (`route::RouteDecision::Skip`).

/// Linux evdev key constants referenced by the mapping table and the
/// modifier-state tracker. Values are from `linux/input-event-codes.h`.
pub mod evdev {
    /// Escape.
    pub const KEY_ESC: u16 = 1;
    /// Digit row `1`.
    pub const KEY_1: u16 = 2;
    /// Digit row `2`.
    pub const KEY_2: u16 = 3;
    /// Digit row `3`.
    pub const KEY_3: u16 = 4;
    /// Digit row `4`.
    pub const KEY_4: u16 = 5;
    /// Digit row `5`.
    pub const KEY_5: u16 = 6;
    /// Digit row `6`.
    pub const KEY_6: u16 = 7;
    /// Digit row `7`.
    pub const KEY_7: u16 = 8;
    /// Digit row `8`.
    pub const KEY_8: u16 = 9;
    /// Digit row `9`.
    pub const KEY_9: u16 = 10;
    /// Digit row `0`.
    pub const KEY_0: u16 = 11;
    /// `-` / `_`.
    pub const KEY_MINUS: u16 = 12;
    /// `=` / `+`.
    pub const KEY_EQUAL: u16 = 13;
    /// Backspace (Android `KEYCODE_DEL`).
    pub const KEY_BACKSPACE: u16 = 14;
    /// Tab.
    pub const KEY_TAB: u16 = 15;
    /// Letter `Q`.
    pub const KEY_Q: u16 = 16;
    /// Letter `W`.
    pub const KEY_W: u16 = 17;
    /// Letter `E`.
    pub const KEY_E: u16 = 18;
    /// Letter `R`.
    pub const KEY_R: u16 = 19;
    /// Letter `T`.
    pub const KEY_T: u16 = 20;
    /// Letter `Y`.
    pub const KEY_Y: u16 = 21;
    /// Letter `U`.
    pub const KEY_U: u16 = 22;
    /// Letter `I`.
    pub const KEY_I: u16 = 23;
    /// Letter `O`.
    pub const KEY_O: u16 = 24;
    /// Letter `P`.
    pub const KEY_P: u16 = 25;
    /// `[` / `{`.
    pub const KEY_LEFTBRACE: u16 = 26;
    /// `]` / `}`.
    pub const KEY_RIGHTBRACE: u16 = 27;
    /// Enter (Android `KEYCODE_ENTER`).
    pub const KEY_ENTER: u16 = 28;
    /// Left Ctrl.
    pub const KEY_LEFTCTRL: u16 = 29;
    /// Letter `A`.
    pub const KEY_A: u16 = 30;
    /// Letter `S`.
    pub const KEY_S: u16 = 31;
    /// Letter `D`.
    pub const KEY_D: u16 = 32;
    /// Letter `F`.
    pub const KEY_F: u16 = 33;
    /// Letter `G`.
    pub const KEY_G: u16 = 34;
    /// Letter `H`.
    pub const KEY_H: u16 = 35;
    /// Letter `J`.
    pub const KEY_J: u16 = 36;
    /// Letter `K`.
    pub const KEY_K: u16 = 37;
    /// Letter `L`.
    pub const KEY_L: u16 = 38;
    /// `;` / `:`.
    pub const KEY_SEMICOLON: u16 = 39;
    /// `'` / `"`.
    pub const KEY_APOSTROPHE: u16 = 40;
    /// Backtick / tilde.
    pub const KEY_GRAVE: u16 = 41;
    /// Left Shift.
    pub const KEY_LEFTSHIFT: u16 = 42;
    /// `\` / `|`.
    pub const KEY_BACKSLASH: u16 = 43;
    /// Letter `Z`.
    pub const KEY_Z: u16 = 44;
    /// Letter `X`.
    pub const KEY_X: u16 = 45;
    /// Letter `C`.
    pub const KEY_C: u16 = 46;
    /// Letter `V`.
    pub const KEY_V: u16 = 47;
    /// Letter `B`.
    pub const KEY_B: u16 = 48;
    /// Letter `N`.
    pub const KEY_N: u16 = 49;
    /// Letter `M`.
    pub const KEY_M: u16 = 50;
    /// `,` / `<`.
    pub const KEY_COMMA: u16 = 51;
    /// `.` / `>`.
    pub const KEY_DOT: u16 = 52;
    /// `/` / `?`.
    pub const KEY_SLASH: u16 = 53;
    /// Right Shift.
    pub const KEY_RIGHTSHIFT: u16 = 54;
    /// Numpad `*`.
    pub const KEY_KPASTERISK: u16 = 55;
    /// Left Alt.
    pub const KEY_LEFTALT: u16 = 56;
    /// Space.
    pub const KEY_SPACE: u16 = 57;
    /// Caps Lock.
    pub const KEY_CAPSLOCK: u16 = 58;
    /// F1.
    pub const KEY_F1: u16 = 59;
    /// F2.
    pub const KEY_F2: u16 = 60;
    /// F3.
    pub const KEY_F3: u16 = 61;
    /// F4.
    pub const KEY_F4: u16 = 62;
    /// F5.
    pub const KEY_F5: u16 = 63;
    /// F6.
    pub const KEY_F6: u16 = 64;
    /// F7.
    pub const KEY_F7: u16 = 65;
    /// F8.
    pub const KEY_F8: u16 = 66;
    /// F9.
    pub const KEY_F9: u16 = 67;
    /// F10.
    pub const KEY_F10: u16 = 68;
    /// Num Lock.
    pub const KEY_NUMLOCK: u16 = 69;
    /// Scroll Lock.
    pub const KEY_SCROLLLOCK: u16 = 70;
    /// Numpad `7`.
    pub const KEY_KP7: u16 = 71;
    /// Numpad `8`.
    pub const KEY_KP8: u16 = 72;
    /// Numpad `9`.
    pub const KEY_KP9: u16 = 73;
    /// Numpad `-`.
    pub const KEY_KPMINUS: u16 = 74;
    /// Numpad `4`.
    pub const KEY_KP4: u16 = 75;
    /// Numpad `5`.
    pub const KEY_KP5: u16 = 76;
    /// Numpad `6`.
    pub const KEY_KP6: u16 = 77;
    /// Numpad `+`.
    pub const KEY_KPPLUS: u16 = 78;
    /// Numpad `1`.
    pub const KEY_KP1: u16 = 79;
    /// Numpad `2`.
    pub const KEY_KP2: u16 = 80;
    /// Numpad `3`.
    pub const KEY_KP3: u16 = 81;
    /// Numpad `0`.
    pub const KEY_KP0: u16 = 82;
    /// Numpad `.`.
    pub const KEY_KPDOT: u16 = 83;
    /// Zenkaku/Hankaku (JP); mapped to Android `KEYCODE_SWITCH_CHARSET`.
    pub const KEY_ZENKAKUHANKAKU: u16 = 85;
    /// ISO extra key next to Left Shift (`\` on 102-key layouts).
    pub const KEY_102ND: u16 = 86;
    /// F11.
    pub const KEY_F11: u16 = 87;
    /// F12.
    pub const KEY_F12: u16 = 88;
    /// `ろ` (JP); produces backslash on JIS layouts.
    pub const KEY_RO: u16 = 89;
    /// Numpad Enter.
    pub const KEY_KPENTER: u16 = 96;
    /// Right Ctrl.
    pub const KEY_RIGHTCTRL: u16 = 97;
    /// Numpad `/`.
    pub const KEY_KPSLASH: u16 = 98;
    /// Print Screen (SysRq).
    pub const KEY_SYSRQ: u16 = 99;
    /// Right Alt (also AltGr on many layouts).
    pub const KEY_RIGHTALT: u16 = 100;
    /// Linefeed key; mapped to Android `KEYCODE_ENTER`.
    pub const KEY_LINEFEED: u16 = 101;
    /// Home.
    pub const KEY_HOME: u16 = 102;
    /// Arrow Up.
    pub const KEY_UP: u16 = 103;
    /// Page Up.
    pub const KEY_PAGEUP: u16 = 104;
    /// Arrow Left.
    pub const KEY_LEFT: u16 = 105;
    /// Arrow Right.
    pub const KEY_RIGHT: u16 = 106;
    /// End.
    pub const KEY_END: u16 = 107;
    /// Arrow Down.
    pub const KEY_DOWN: u16 = 108;
    /// Page Down.
    pub const KEY_PAGEDOWN: u16 = 109;
    /// Insert.
    pub const KEY_INSERT: u16 = 110;
    /// Delete (Android `KEYCODE_FORWARD_DEL`).
    pub const KEY_DELETE: u16 = 111;
    /// Mute audio.
    pub const KEY_MUTE: u16 = 113;
    /// Volume down.
    pub const KEY_VOLUMEDOWN: u16 = 114;
    /// Volume up.
    pub const KEY_VOLUMEUP: u16 = 115;
    /// System power.
    pub const KEY_POWER: u16 = 116;
    /// Numpad `=`.
    pub const KEY_KPEQUAL: u16 = 117;
    /// Pause / Break.
    pub const KEY_PAUSE: u16 = 119;
    /// Numpad `,`.
    pub const KEY_KPCOMMA: u16 = 121;
    /// Left logo / Super key.
    pub const KEY_LEFTMETA: u16 = 125;
    /// Right logo / Super key.
    pub const KEY_RIGHTMETA: u16 = 126;
    /// Context-menu key.
    pub const KEY_MENU: u16 = 139;
    /// Mail launcher key; mapped to Android `KEYCODE_ENVELOPE`.
    pub const KEY_MAIL: u16 = 155;
    /// Browser back; mapped to Android `KEYCODE_BACK`.
    pub const KEY_BACK: u16 = 158;
    /// Browser forward; mapped to Android `KEYCODE_FORWARD`.
    pub const KEY_FORWARD: u16 = 159;
    /// Eject CD/DVD.
    pub const KEY_EJECTCD: u16 = 161;
    /// Next track.
    pub const KEY_NEXTSONG: u16 = 163;
    /// Play/pause toggle.
    pub const KEY_PLAYPAUSE: u16 = 164;
    /// Previous track.
    pub const KEY_PREVIOUSSONG: u16 = 165;
    /// Stop playback.
    pub const KEY_STOPCD: u16 = 166;
    /// Rewind.
    pub const KEY_REWIND: u16 = 168;
    /// Browser home; mapped to Android `KEYCODE_HOME`.
    pub const KEY_HOMEPAGE: u16 = 172;
    /// Numpad `(`.
    pub const KEY_KPLEFTPAREN: u16 = 179;
    /// Numpad `)`.
    pub const KEY_KPRIGHTPAREN: u16 = 180;
    /// Play CD button; mapped to Android `KEYCODE_MEDIA_PLAY`.
    pub const KEY_PLAYCD: u16 = 200;
    /// Pause CD button; mapped to Android `KEYCODE_MEDIA_PAUSE`.
    pub const KEY_PAUSECD: u16 = 201;
    /// Play; mapped to Android `KEYCODE_MEDIA_PLAY`.
    pub const KEY_PLAY: u16 = 207;
    /// Fast forward.
    pub const KEY_FASTFORWARD: u16 = 208;
    /// Browser search; mapped to Android `KEYCODE_SEARCH`.
    pub const KEY_SEARCH: u16 = 217;
}

/// Maps a Linux evdev keycode to the Android `android.view.KeyEvent`
/// keycode number. Returns `None` for codes without a faithful Android
/// equivalent; callers must skip those keys instead of guessing.
pub fn evdev_to_android(code: u16) -> Option<u32> {
    use evdev::*;
    Some(match code {
        // --- Control & editing keys ---
        KEY_ESC => 111,        // KEYCODE_ESCAPE
        KEY_TAB => 61,         // KEYCODE_TAB
        KEY_BACKSPACE => 67,   // KEYCODE_DEL (backspace)
        KEY_ENTER => 66,       // KEYCODE_ENTER
        KEY_SPACE => 62,       // KEYCODE_SPACE
        KEY_DELETE => 112,     // KEYCODE_FORWARD_DEL
        KEY_INSERT => 124,     // KEYCODE_INSERT
        KEY_HOME => 122,       // KEYCODE_MOVE_HOME
        KEY_END => 123,        // KEYCODE_MOVE_END
        KEY_PAGEUP => 92,      // KEYCODE_PAGE_UP
        KEY_PAGEDOWN => 93,    // KEYCODE_PAGE_DOWN
        KEY_SCROLLLOCK => 116, // KEYCODE_SCROLL_LOCK
        KEY_NUMLOCK => 143,    // KEYCODE_NUM_LOCK
        KEY_CAPSLOCK => 115,   // KEYCODE_CAPS_LOCK
        KEY_PAUSE => 121,      // KEYCODE_BREAK
        KEY_SYSRQ => 120,      // KEYCODE_SYSRQ
        KEY_LINEFEED => 66,    // KEYCODE_ENTER

        // --- Digit row (KEYCODE_0 = 7 ... KEYCODE_9 = 16) ---
        KEY_1 => 8,
        KEY_2 => 9,
        KEY_3 => 10,
        KEY_4 => 11,
        KEY_5 => 12,
        KEY_6 => 13,
        KEY_7 => 14,
        KEY_8 => 15,
        KEY_9 => 16,
        KEY_0 => 7,

        // --- Letters (KEYCODE_A = 29 ... KEYCODE_Z = 54) ---
        KEY_Q => 45,
        KEY_W => 51,
        KEY_E => 33,
        KEY_R => 46,
        KEY_T => 48,
        KEY_Y => 53,
        KEY_U => 49,
        KEY_I => 37,
        KEY_O => 43,
        KEY_P => 44,
        KEY_A => 29,
        KEY_S => 47,
        KEY_D => 32,
        KEY_F => 34,
        KEY_G => 35,
        KEY_H => 36,
        KEY_J => 38,
        KEY_K => 39,
        KEY_L => 40,
        KEY_Z => 54,
        KEY_X => 52,
        KEY_C => 31,
        KEY_V => 50,
        KEY_B => 30,
        KEY_N => 42,
        KEY_M => 41,

        // --- Punctuation & symbols ---
        KEY_MINUS => 69,      // KEYCODE_MINUS
        KEY_EQUAL => 70,      // KEYCODE_EQUALS
        KEY_LEFTBRACE => 71,  // KEYCODE_LEFT_BRACKET
        KEY_RIGHTBRACE => 72, // KEYCODE_RIGHT_BRACKET
        KEY_BACKSLASH => 73,  // KEYCODE_BACKSLASH
        KEY_SEMICOLON => 74,  // KEYCODE_SEMICOLON
        KEY_APOSTROPHE => 75, // KEYCODE_APOSTROPHE
        KEY_GRAVE => 68,      // KEYCODE_GRAVE
        KEY_COMMA => 55,      // KEYCODE_COMMA
        KEY_DOT => 56,        // KEYCODE_PERIOD
        KEY_SLASH => 76,      // KEYCODE_SLASH
        KEY_102ND => 73,      // ISO extra key -> KEYCODE_BACKSLASH
        KEY_RO => 73,         // JIS `ろ` -> KEYCODE_BACKSLASH

        // --- Arrow / D-pad keys ---
        KEY_UP => 19,    // KEYCODE_DPAD_UP
        KEY_DOWN => 20,  // KEYCODE_DPAD_DOWN
        KEY_LEFT => 21,  // KEYCODE_DPAD_LEFT
        KEY_RIGHT => 22, // KEYCODE_DPAD_RIGHT

        // --- Function keys F1-F12 (KEYCODE_F1 = 131 ... F12 = 142) ---
        KEY_F1 => 131,
        KEY_F2 => 132,
        KEY_F3 => 133,
        KEY_F4 => 134,
        KEY_F5 => 135,
        KEY_F6 => 136,
        KEY_F7 => 137,
        KEY_F8 => 138,
        KEY_F9 => 139,
        KEY_F10 => 140,
        KEY_F11 => 141,
        KEY_F12 => 142,

        // --- Numpad (KEYCODE_NUMPAD_0 = 144 ... NUMPAD_9 = 153) ---
        KEY_KP0 => 144,
        KEY_KP1 => 145,
        KEY_KP2 => 146,
        KEY_KP3 => 147,
        KEY_KP4 => 148,
        KEY_KP5 => 149,
        KEY_KP6 => 150,
        KEY_KP7 => 151,
        KEY_KP8 => 152,
        KEY_KP9 => 153,
        KEY_KPDOT => 158,        // KEYCODE_NUMPAD_DOT
        KEY_KPCOMMA => 159,      // KEYCODE_NUMPAD_COMMA
        KEY_KPENTER => 160,      // KEYCODE_NUMPAD_ENTER
        KEY_KPEQUAL => 161,      // KEYCODE_NUMPAD_EQUALS
        KEY_KPSLASH => 154,      // KEYCODE_NUMPAD_DIVIDE
        KEY_KPASTERISK => 155,   // KEYCODE_NUMPAD_MULTIPLY
        KEY_KPMINUS => 156,      // KEYCODE_NUMPAD_SUBTRACT
        KEY_KPPLUS => 157,       // KEYCODE_NUMPAD_ADD
        KEY_KPLEFTPAREN => 162,  // KEYCODE_NUMPAD_LEFT_PAREN
        KEY_KPRIGHTPAREN => 163, // KEYCODE_NUMPAD_RIGHT_PAREN

        // --- Modifiers ---
        KEY_LEFTCTRL => 113,  // KEYCODE_CTRL_LEFT
        KEY_RIGHTCTRL => 114, // KEYCODE_CTRL_RIGHT
        KEY_LEFTSHIFT => 59,  // KEYCODE_SHIFT_LEFT
        KEY_RIGHTSHIFT => 60, // KEYCODE_SHIFT_RIGHT
        KEY_LEFTALT => 57,    // KEYCODE_ALT_LEFT
        KEY_RIGHTALT => 58,   // KEYCODE_ALT_RIGHT
        KEY_LEFTMETA => 117,  // KEYCODE_META_LEFT
        KEY_RIGHTMETA => 118, // KEYCODE_META_RIGHT

        // --- Media / volume ---
        KEY_VOLUMEUP => 24,     // KEYCODE_VOLUME_UP
        KEY_VOLUMEDOWN => 25,   // KEYCODE_VOLUME_DOWN
        KEY_MUTE => 164,        // KEYCODE_VOLUME_MUTE
        KEY_PLAYPAUSE => 85,    // KEYCODE_MEDIA_PLAY_PAUSE
        KEY_NEXTSONG => 87,     // KEYCODE_MEDIA_NEXT
        KEY_PREVIOUSSONG => 88, // KEYCODE_MEDIA_PREVIOUS
        KEY_STOPCD => 86,       // KEYCODE_MEDIA_STOP
        KEY_REWIND => 89,       // KEYCODE_MEDIA_REWIND
        KEY_PLAYCD => 126,      // KEYCODE_MEDIA_PLAY
        KEY_PAUSECD => 127,     // KEYCODE_MEDIA_PAUSE
        KEY_PLAY => 126,        // KEYCODE_MEDIA_PLAY
        KEY_FASTFORWARD => 90,  // KEYCODE_MEDIA_FAST_FORWARD
        KEY_EJECTCD => 129,     // KEYCODE_MEDIA_EJECT
        KEY_POWER => 26,        // KEYCODE_POWER

        // --- Launcher / browser keys ---
        KEY_MENU => 82,           // KEYCODE_MENU
        KEY_SEARCH => 84,         // KEYCODE_SEARCH
        KEY_MAIL => 65,           // KEYCODE_ENVELOPE
        KEY_HOMEPAGE => 3,        // KEYCODE_HOME
        KEY_BACK => 4,            // KEYCODE_BACK
        KEY_FORWARD => 125,       // KEYCODE_FORWARD
        KEY_ZENKAKUHANKAKU => 95, // KEYCODE_SWITCH_CHARSET

        // JP IME conversion keys, F13+, vendor launch keys and the like have
        // no faithful Android equivalent: fall through to `None`.
        _ => return None,
    })
}

/// Returns `true` when `code` is one of the momentary modifier keys
/// (Shift/Ctrl/Alt/Meta, either side). Lock keys are covered by
/// [`is_lock_code`].
pub fn is_modifier_code(code: u16) -> bool {
    use evdev::*;
    matches!(
        code,
        KEY_LEFTSHIFT
            | KEY_RIGHTSHIFT
            | KEY_LEFTCTRL
            | KEY_RIGHTCTRL
            | KEY_LEFTALT
            | KEY_RIGHTALT
            | KEY_LEFTMETA
            | KEY_RIGHTMETA
    )
}

/// Returns `true` when `code` is a lock key (Caps/Num/Scroll Lock). Lock keys
/// behave as toggles: [`crate::meta::ModifierState::apply_key`] flips the
/// corresponding lock bit on key-down only.
pub fn is_lock_code(code: u16) -> bool {
    use evdev::*;
    matches!(code, KEY_CAPSLOCK | KEY_NUMLOCK | KEY_SCROLLLOCK)
}

/// Returns `true` for keys that participate in standard desktop shortcuts
/// (letters used by Ctrl+C/V/X/A/Z/..., digits 0-9, `-`/`=` for zoom).
///
/// Port of `KeyCodeMapper.commandToCtrlKeyCodes` from the macOS client; used
/// by [`crate::meta::key_meta_state`] to optionally promote Meta/Super
/// modifiers onto Ctrl for those shortcut keys.
pub fn is_standard_shortcut_code(code: u16) -> bool {
    use evdev::*;
    matches!(
        code,
        KEY_A
            | KEY_B
            | KEY_C
            | KEY_F
            | KEY_I
            | KEY_K
            | KEY_L
            | KEY_N
            | KEY_O
            | KEY_P
            | KEY_R
            | KEY_S
            | KEY_T
            | KEY_U
            | KEY_V
            | KEY_W
            | KEY_X
            | KEY_Y
            | KEY_Z
            | KEY_MINUS
            | KEY_EQUAL
            | KEY_1
            | KEY_2
            | KEY_3
            | KEY_4
            | KEY_5
            | KEY_6
            | KEY_7
            | KEY_8
            | KEY_9
            | KEY_0
    )
}

#[cfg(test)]
mod tests {
    use super::evdev::*;
    use super::*;

    #[test]
    fn maps_letters() {
        assert_eq!(evdev_to_android(KEY_A), Some(29)); // KEYCODE_A
        assert_eq!(evdev_to_android(KEY_Z), Some(54)); // KEYCODE_Z
        assert_eq!(evdev_to_android(KEY_M), Some(41));
    }

    #[test]
    fn maps_digit_row() {
        assert_eq!(evdev_to_android(KEY_1), Some(8)); // KEYCODE_1
        assert_eq!(evdev_to_android(KEY_0), Some(7)); // KEYCODE_0
        assert_eq!(evdev_to_android(KEY_9), Some(16));
    }

    #[test]
    fn maps_arrows() {
        assert_eq!(evdev_to_android(KEY_UP), Some(19));
        assert_eq!(evdev_to_android(KEY_DOWN), Some(20));
        assert_eq!(evdev_to_android(KEY_LEFT), Some(21));
        assert_eq!(evdev_to_android(KEY_RIGHT), Some(22));
    }

    #[test]
    fn maps_function_keys_f1_to_f12() {
        assert_eq!(evdev_to_android(KEY_F1), Some(131));
        assert_eq!(evdev_to_android(KEY_F5), Some(135));
        assert_eq!(evdev_to_android(KEY_F10), Some(140));
        assert_eq!(evdev_to_android(KEY_F11), Some(141));
        assert_eq!(evdev_to_android(KEY_F12), Some(142));
        // Android has no F13+ public keycodes: safely skipped.
        assert_eq!(evdev_to_android(183), None);
    }

    #[test]
    fn maps_editing_keys() {
        assert_eq!(evdev_to_android(KEY_BACKSPACE), Some(67)); // KEYCODE_DEL
        assert_eq!(evdev_to_android(KEY_ENTER), Some(66));
        assert_eq!(evdev_to_android(KEY_ESC), Some(111));
        assert_eq!(evdev_to_android(KEY_TAB), Some(61));
        assert_eq!(evdev_to_android(KEY_SPACE), Some(62));
        assert_eq!(evdev_to_android(KEY_DELETE), Some(112)); // FORWARD_DEL
        assert_eq!(evdev_to_android(KEY_HOME), Some(122));
        assert_eq!(evdev_to_android(KEY_END), Some(123));
        assert_eq!(evdev_to_android(KEY_PAGEUP), Some(92));
        assert_eq!(evdev_to_android(KEY_PAGEDOWN), Some(93));
    }

    #[test]
    fn maps_punctuation() {
        assert_eq!(evdev_to_android(KEY_GRAVE), Some(68));
        assert_eq!(evdev_to_android(KEY_MINUS), Some(69));
        assert_eq!(evdev_to_android(KEY_EQUAL), Some(70));
        assert_eq!(evdev_to_android(KEY_LEFTBRACE), Some(71));
        assert_eq!(evdev_to_android(KEY_RIGHTBRACE), Some(72));
        assert_eq!(evdev_to_android(KEY_BACKSLASH), Some(73));
        assert_eq!(evdev_to_android(KEY_SEMICOLON), Some(74));
        assert_eq!(evdev_to_android(KEY_APOSTROPHE), Some(75));
        assert_eq!(evdev_to_android(KEY_COMMA), Some(55));
        assert_eq!(evdev_to_android(KEY_DOT), Some(56));
        assert_eq!(evdev_to_android(KEY_SLASH), Some(76));
    }

    #[test]
    fn maps_modifiers_and_numpad() {
        assert_eq!(evdev_to_android(KEY_LEFTCTRL), Some(113));
        assert_eq!(evdev_to_android(KEY_RIGHTCTRL), Some(114));
        assert_eq!(evdev_to_android(KEY_LEFTSHIFT), Some(59));
        assert_eq!(evdev_to_android(KEY_RIGHTSHIFT), Some(60));
        assert_eq!(evdev_to_android(KEY_LEFTALT), Some(57));
        assert_eq!(evdev_to_android(KEY_RIGHTALT), Some(58));
        assert_eq!(evdev_to_android(KEY_LEFTMETA), Some(117));
        assert_eq!(evdev_to_android(KEY_RIGHTMETA), Some(118));
        assert_eq!(evdev_to_android(KEY_NUMLOCK), Some(143));
        assert_eq!(evdev_to_android(KEY_KP0), Some(144));
        assert_eq!(evdev_to_android(KEY_KP9), Some(153));
        assert_eq!(evdev_to_android(KEY_KPENTER), Some(160));
        assert_eq!(evdev_to_android(KEY_KPSLASH), Some(154));
    }

    #[test]
    fn maps_media_keys() {
        assert_eq!(evdev_to_android(KEY_VOLUMEUP), Some(24));
        assert_eq!(evdev_to_android(KEY_VOLUMEDOWN), Some(25));
        assert_eq!(evdev_to_android(KEY_MUTE), Some(164));
        assert_eq!(evdev_to_android(KEY_PLAYPAUSE), Some(85));
        assert_eq!(evdev_to_android(KEY_NEXTSONG), Some(87));
        assert_eq!(evdev_to_android(KEY_PREVIOUSSONG), Some(88));
        assert_eq!(evdev_to_android(KEY_STOPCD), Some(86));
        assert_eq!(evdev_to_android(KEY_REWIND), Some(89));
        assert_eq!(evdev_to_android(KEY_PLAY), Some(126)); // KEY_PLAY = 207
        assert_eq!(evdev_to_android(KEY_FASTFORWARD), Some(90));
    }

    #[test]
    fn skips_unknown_keys_safely() {
        // JP IME conversion keys have no Android equivalent.
        assert_eq!(evdev_to_android(92), None); // KEY_HENKAN
        assert_eq!(evdev_to_android(94), None); // KEY_MUHENKAN
        assert_eq!(evdev_to_android(124), None); // KEY_YEN
        assert_eq!(evdev_to_android(0), None); // reserved
        assert_eq!(evdev_to_android(700), None); // out of range
    }

    #[test]
    fn classifies_modifiers_and_locks() {
        for code in [
            KEY_LEFTSHIFT,
            KEY_RIGHTSHIFT,
            KEY_LEFTCTRL,
            KEY_RIGHTCTRL,
            KEY_LEFTALT,
            KEY_RIGHTALT,
            KEY_LEFTMETA,
            KEY_RIGHTMETA,
        ] {
            assert!(is_modifier_code(code), "code {code}");
            assert!(!is_lock_code(code), "code {code}");
        }
        for code in [KEY_CAPSLOCK, KEY_NUMLOCK, KEY_SCROLLLOCK] {
            assert!(is_lock_code(code), "code {code}");
            assert!(!is_modifier_code(code), "code {code}");
        }
        assert!(!is_modifier_code(KEY_A));
        assert!(!is_lock_code(KEY_ENTER));
    }

    #[test]
    fn standard_shortcut_set_matches_port() {
        // Present in the macOS `commandToCtrlKeyCodes` set.
        for code in [
            KEY_A, KEY_C, KEY_V, KEY_X, KEY_Z, KEY_W, KEY_T, KEY_MINUS, KEY_EQUAL, KEY_5,
        ] {
            assert!(is_standard_shortcut_code(code), "code {code}");
        }
        // Deliberately absent from the macOS set.
        for code in [KEY_D, KEY_E, KEY_G, KEY_H, KEY_J, KEY_M, KEY_Q, KEY_GRAVE] {
            assert!(!is_standard_shortcut_code(code), "code {code}");
        }
    }
}
