//! Keyboard event routing: hardware key vs text commit (port of
//! `ImeKeyRoutingPolicy`) and the stateful [`KeyboardRouter`].
//!
//! Routing policy (Linux default, per task §5.6):
//!
//! 1. Modifier/lock keys update the tracked [`ModifierState`] and are
//!    forwarded as hardware `KEYCODE_*` events (port of
//!    `KeyCodeMapper.modifierKeyAction` / `shouldForwardFlagsChanged`);
//! 2. While an IME composition is active (`text-input-v3` preedit), **every**
//!    hardware key is suppressed — the IME owns the keyboard (port of
//!    `shouldForwardHardwareKeyAfterIme`);
//! 3. `Ctrl`/`Alt`/`Meta`-modified keys go the hardware path
//!    ([`ControlCommand::SendKey`]) so Android apps receive real shortcut
//!    chords (Ctrl+C, Alt+Tab, Ctrl+Space for IME switching, ...) — the only
//!    exception being non-ASCII characters composed under Alt (AltGr), which
//!    are text commits (see [`altgr_composed`]);
//! 4. Printable characters — plain, Shift-modified, AltGr-produced, or IME
//!    commits — go the text path ([`ControlCommand::SendText`], mode
//!    `COMMIT_PASTE`), which is layout-agnostic;
//! 5. Keys without a faithful Android mapping and without a printable
//!    character are safely skipped.
//!
//! Auto-repeat: Wayland delivers repeats as consecutive `Down` events without
//! an intervening `Up`; the router counts them into `KeyEvent.repeat_count`
//! and re-emits text commits per repeat.

use crate::coords::Rect;
use crate::keycode;
use crate::meta::{self, ModifierState};
use crate::text_mode;
use opal_contract::{ControlCommand, KeyAction, KeyEvent};

/// Decision produced by the pure routing classifier ([`classify`]).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RouteDecision {
    /// Forward as an Android hardware `KeyEvent` (`INPUT_KEY`).
    Key(KeyEvent),
    /// Commit as text (`INPUT_TEXT`, mode [`text_mode::COMMIT_PASTE`]).
    Text(String),
    /// The IME owns this event: swallow it and remember the press so the
    /// matching release is swallowed too.
    Suppress,
    /// No faithful mapping (unknown keycode, or nothing to send for this
    /// transition): drop the event.
    Skip,
}

/// Pure classifier input. All state is resolved by the caller (the
/// [`KeyboardRouter`]) so the decision is deterministic and table-testable.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RouteInput {
    /// Linux evdev keycode (`wl_keyboard.key` value).
    pub code: u16,
    /// Press or release.
    pub action: KeyAction,
    /// Unicode character produced by this key per the current xkb state
    /// (`xkb_state_key_get_utf32`), already including Shift/CapsLock/AltGr
    /// effects; `None` for non-text keys.
    pub unicode: Option<char>,
    /// Modifier state **after** applying this key's own transition.
    pub mods: ModifierState,
    /// Whether `code` is a modifier or lock key.
    pub is_modifier_key: bool,
    /// Whether a `text-input-v3` composition (preedit) is active.
    pub preedit_active: bool,
    /// Auto-repeat counter (0 on the initial press; repeats arrive as
    /// consecutive `Down` events).
    pub repeat_count: u32,
    /// Whether modifier transitions are forwarded as hardware key events.
    pub forward_modifier_transitions: bool,
    /// Whether Meta/Super promotes to Ctrl on standard shortcut keys.
    pub promote_meta_to_ctrl: bool,
    /// For `Up` events: whether the matching press was routed as text (text
    /// commits have no release half).
    pub down_route_was_text: bool,
}

/// Classifies one keyboard event (pure, table-driven testable).
///
/// See the [module docs](self) for the decision order.
#[must_use]
pub fn classify(input: RouteInput) -> RouteDecision {
    // 1. Modifier/lock transitions.
    if input.is_modifier_key {
        if !input.forward_modifier_transitions {
            return RouteDecision::Skip;
        }
        // Port of `shouldForwardFlagsChanged`: never leak modifier events
        // while an IME composition is active.
        if input.preedit_active {
            return RouteDecision::Suppress;
        }
        return key_decision(&input);
    }

    // 2. Active IME composition owns the keyboard
    // (port of `shouldForwardHardwareKeyAfterIme`).
    if input.preedit_active {
        return RouteDecision::Suppress;
    }

    let combo = input.mods.is_ctrl_held() || input.mods.is_alt_held() || input.mods.is_meta_held();
    let printable = matches!(input.unicode, Some(c) if !c.is_control());

    // 3. Releases: text commits have no release half; hardware keys do.
    if input.action == KeyAction::Up {
        if input.down_route_was_text {
            return RouteDecision::Skip;
        }
        return key_decision(&input);
    }

    // 4. Presses / repeats.
    if combo && !altgr_composed(&input) {
        // Ctrl/Alt/Meta-modified: hardware shortcut chord. The sole
        // exception is a non-ASCII character produced under Alt only —
        // AltGr (ISO_Level3_Shift, reported as right-alt on the raw evdev
        // path) composing chars like `é`; those are text commits, not
        // shortcut intents. ASCII results under Alt (Alt+F, ...) stay
        // hardware chords; AltGr-produced ASCII punctuation is resolved
        // correctly when the bin derives modifiers from xkb's standard
        // mapping (AltGr is not reported as Alt there).
        return key_decision(&input);
    }
    if printable {
        // Printable character without shortcut modifiers: layout-agnostic
        // text commit (covers plain ASCII, Shifted chars, AltGr chars).
        return RouteDecision::Text(input.unicode.unwrap_or_default().to_string());
    }
    // Control key without unicode: hardware path (unknown codes skipped).
    key_decision(&input)
}

/// `true` when the event is an Alt-only composition (AltGr): a non-ASCII
/// printable character was produced while Alt (no Ctrl/Meta) is held.
fn altgr_composed(input: &RouteInput) -> bool {
    matches!(input.unicode, Some(c) if !c.is_control() && !c.is_ascii())
        && input.mods.is_alt_held()
        && !input.mods.is_ctrl_held()
        && !input.mods.is_meta_held()
}

/// Builds the hardware-key decision for the current input, or [`RouteDecision::Skip`]
/// when the keycode has no Android mapping.
fn key_decision(input: &RouteInput) -> RouteDecision {
    match keycode::evdev_to_android(input.code) {
        Some(android_key_code) => RouteDecision::Key(KeyEvent {
            action: input.action,
            android_key_code,
            meta_state: meta::key_meta_state(&input.mods, input.code, input.promote_meta_to_ctrl),
            repeat_count: if input.action == KeyAction::Up {
                0
            } else {
                input.repeat_count
            },
        }),
        None => RouteDecision::Skip,
    }
}

/// Stateful keyboard router: tracks held modifiers, IME composition state,
/// auto-repeat counting and suppression pairing, and emits ready-to-send
/// [`ControlCommand`]s.
///
/// The integration layer drives it from `wl_keyboard` events and
/// `text-input-v3` events:
///
/// ```ignore
/// let mut router = KeyboardRouter::new();
/// // wl_keyboard.key:
/// let cmds = router.on_key(code, KeyAction::Down, unicode);
/// // zwp_text_input_v3.commit_string:
/// if let Some(cmd) = router.on_ime_commit("committed text") { send(cmd); }
/// ```
#[derive(Debug, Clone)]
pub struct KeyboardRouter {
    mods: ModifierState,
    preedit_active: bool,
    /// Codes whose press was swallowed by the IME; their release is
    /// swallowed too.
    suppressed_downs: Vec<u16>,
    /// Codes whose press was routed as text; their release is dropped.
    text_routed_downs: Vec<u16>,
    /// Last pressed code and its repeat counter (only one key repeats at a
    /// time in practice).
    last_down: Option<(u16, u32)>,
    forward_modifier_transitions: bool,
    promote_meta_to_ctrl: bool,
}

impl Default for KeyboardRouter {
    fn default() -> Self {
        Self::new()
    }
}

impl KeyboardRouter {
    /// Creates a router with the default Linux policy: modifier transitions
    /// forwarded, Meta→Ctrl promotion disabled (Linux desktop apps already
    /// use Ctrl natively; Super is reserved by the window manager).
    pub fn new() -> Self {
        Self {
            mods: ModifierState::default(),
            preedit_active: false,
            suppressed_downs: Vec::new(),
            text_routed_downs: Vec::new(),
            last_down: None,
            forward_modifier_transitions: true,
            promote_meta_to_ctrl: false,
        }
    }

    /// Current tracked modifier state.
    pub fn modifiers(&self) -> &ModifierState {
        &self.mods
    }

    /// Mutable access to the modifier state, so the integration layer can
    /// sync lock bits from the authoritative `wl_keyboard.modifiers` event.
    pub fn modifiers_mut(&mut self) -> &mut ModifierState {
        &mut self.mods
    }

    /// Sets whether an IME composition (preedit) is currently active.
    pub fn set_preedit_active(&mut self, active: bool) {
        self.preedit_active = active;
    }

    /// Whether an IME composition is currently active.
    pub fn is_preedit_active(&self) -> bool {
        self.preedit_active
    }

    /// Toggles forwarding of modifier/lock key transitions as hardware key
    /// events (default `true`, port parity with the macOS client).
    pub fn set_forward_modifier_transitions(&mut self, forward: bool) {
        self.forward_modifier_transitions = forward;
    }

    /// Toggles Meta/Super → Ctrl promotion on standard shortcut keys
    /// (default `false` on Linux; see [`KeyboardRouter::new`]).
    pub fn set_promote_meta_to_ctrl(&mut self, promote: bool) {
        self.promote_meta_to_ctrl = promote;
    }

    /// Routes one `wl_keyboard` key event.
    ///
    /// `code` is the raw evdev keycode, `unicode` the xkb-derived character
    /// for the key under the current xkb state (see
    /// [`RouteInput::unicode`]). Returns zero or more commands to send.
    pub fn on_key(
        &mut self,
        code: u16,
        action: KeyAction,
        unicode: Option<char>,
    ) -> Vec<ControlCommand> {
        // Modifier/lock bookkeeping happens even for suppressed events so
        // the meta-state synthesis stays correct across compositions.
        let is_modifier_key = keycode::is_modifier_code(code) || keycode::is_lock_code(code);
        if is_modifier_key {
            self.mods.apply_key(code, action == KeyAction::Down);
        }

        // Auto-repeat: consecutive Downs without an intervening Up.
        let repeat_count = match (action, self.last_down) {
            (KeyAction::Down, Some((c, n))) if c == code => n + 1,
            (KeyAction::Down, _) => 0,
            (KeyAction::Up, _) => 0,
        };
        match action {
            KeyAction::Down => self.last_down = Some((code, repeat_count)),
            KeyAction::Up => {
                if self.last_down.is_some_and(|(c, _)| c == code) {
                    self.last_down = None;
                }
            }
        }

        match action {
            KeyAction::Down => {
                let input = RouteInput {
                    code,
                    action,
                    unicode,
                    mods: self.mods,
                    is_modifier_key,
                    preedit_active: self.preedit_active,
                    repeat_count,
                    forward_modifier_transitions: self.forward_modifier_transitions,
                    promote_meta_to_ctrl: self.promote_meta_to_ctrl,
                    down_route_was_text: false,
                };
                match classify(input) {
                    RouteDecision::Key(event) => vec![ControlCommand::SendKey(event)],
                    RouteDecision::Text(text) => {
                        if !self.text_routed_downs.contains(&code) {
                            self.text_routed_downs.push(code);
                        }
                        vec![ControlCommand::SendText {
                            text,
                            mode: text_mode::COMMIT_PASTE,
                        }]
                    }
                    RouteDecision::Suppress => {
                        if !self.suppressed_downs.contains(&code) {
                            self.suppressed_downs.push(code);
                        }
                        Vec::new()
                    }
                    RouteDecision::Skip => Vec::new(),
                }
            }
            KeyAction::Up => {
                let was_suppressed = self.suppressed_downs.contains(&code);
                self.suppressed_downs.retain(|&c| c != code);
                let was_text = self.text_routed_downs.contains(&code);
                self.text_routed_downs.retain(|&c| c != code);
                if was_suppressed {
                    return Vec::new();
                }
                let input = RouteInput {
                    code,
                    action,
                    unicode,
                    mods: self.mods,
                    is_modifier_key,
                    preedit_active: self.preedit_active,
                    repeat_count: 0,
                    forward_modifier_transitions: self.forward_modifier_transitions,
                    promote_meta_to_ctrl: self.promote_meta_to_ctrl,
                    down_route_was_text: was_text,
                };
                match classify(input) {
                    RouteDecision::Key(event) => vec![ControlCommand::SendKey(event)],
                    _ => Vec::new(),
                }
            }
        }
    }

    /// Routes a `zwp_text_input_v3.commit_string` event; ends the active
    /// composition and emits one [`ControlCommand::SendText`] with mode
    /// [`text_mode::COMMIT_PASTE`].
    ///
    /// Returns `None` for empty commits (nothing to send).
    pub fn on_ime_commit(&mut self, text: &str) -> Option<ControlCommand> {
        // A commit terminates the composition; the next plain keypress is no
        // longer owned by the IME.
        self.preedit_active = false;
        if text.is_empty() {
            return None;
        }
        // Port of `ImeKeyRoutingPolicy.shouldCommitViaInputText`: committed
        // composition strings always go through INPUT_TEXT.
        debug_assert!(should_commit_via_input_text(text, true));
        Some(ControlCommand::SendText {
            text: text.to_string(),
            mode: text_mode::COMMIT_PASTE,
        })
    }

    /// Clears held modifiers, IME state and press bookkeeping (call on
    /// keyboard focus loss so no key stays logically stuck).
    pub fn reset(&mut self) {
        self.mods.reset();
        self.preedit_active = false;
        self.suppressed_downs.clear();
        self.text_routed_downs.clear();
        self.last_down = None;
    }
}

/// Port of `ImeKeyRoutingPolicy.shouldCommitViaInputText`: text delivered by
/// an IME commit always goes through `INPUT_TEXT`; non-IME text goes through
/// `INPUT_TEXT` unless it is a single pure ASCII character (which the macOS
/// client forwarded as a hardware key). Kept for policy parity — the Linux
/// default routes all printables through `INPUT_TEXT` regardless.
#[must_use]
pub fn should_commit_via_input_text(text: &str, was_ime_commit: bool) -> bool {
    if text.is_empty() {
        return false;
    }
    let mut chars = text.chars();
    let single_ascii = matches!((chars.next(), chars.next()), (Some(c), None) if c.is_ascii());
    was_ime_commit || !single_ascii
}

/// Port of `ImeKeyRoutingPolicy.shouldClaimCanvasFirstResponder` (adapted to
/// Wayland): the client should `enable()` its `zwp_text_input_v3` object when
/// the canvas is interactive and activated, no modal is attached, and no
/// local text entry widget owns text input.
#[must_use]
pub fn should_claim_text_input(
    is_canvas_interactive: bool,
    is_surface_activated: bool,
    has_modal: bool,
    local_text_entry_focused: bool,
) -> bool {
    is_canvas_interactive && is_surface_activated && !has_modal && !local_text_entry_focused
}

/// Port of `ImeKeyRoutingPolicy.shouldRelinquishCanvasFirstResponder`: the
/// client should `disable()` its `zwp_text_input_v3` object when the canvas
/// stopped being interactive or a modal was attached.
#[must_use]
pub fn should_relinquish_text_input(
    was_canvas_interactive: bool,
    is_canvas_interactive: bool,
    has_modal: bool,
) -> bool {
    (was_canvas_interactive && !is_canvas_interactive) || has_modal
}

/// Anchor rectangle metrics for IME candidate windows (port of
/// `ImeKeyRoutingPolicy.AnchorMetrics`).
mod anchor_metrics {
    /// Square anchor size around the last click (pixels).
    pub const CLICK_ANCHOR: f32 = 24.0;
    /// Minimum distance between the anchor and the surface edge.
    pub const EDGE_MARGIN: f32 = 24.0;
    /// Fallback anchor width (no click recorded yet).
    pub const FALLBACK_WIDTH: f32 = 120.0;
    /// Fallback anchor height (no click recorded yet).
    pub const FALLBACK_HEIGHT: f32 = 24.0;
    /// Fallback anchor distance above the bottom edge.
    pub const FALLBACK_BOTTOM_OFFSET: f32 = 64.0;
}

/// Computes the candidate-window anchor rect for
/// `zwp_text_input_v3.set_cursor_rectangle`, in window pixel coordinates.
///
/// Port of `ImeKeyRoutingPolicy.candidateAnchorRect`: anchors near the last
/// click inside the surface, clamped away from the edges; falls back to a
/// bottom-centered rect when nothing was clicked yet.
#[must_use]
pub fn candidate_anchor_rect(last_click: Option<(f32, f32)>, bounds: (f32, f32)) -> Rect {
    use anchor_metrics::*;
    if !(bounds.0 > 0.0 && bounds.1 > 0.0) {
        return Rect {
            x: 0.0,
            y: 0.0,
            width: 0.0,
            height: 0.0,
        };
    }
    match last_click {
        Some((click_x, click_y)) => {
            let max_x = (bounds.0 - EDGE_MARGIN - CLICK_ANCHOR).max(EDGE_MARGIN);
            let max_y = (bounds.1 - EDGE_MARGIN - CLICK_ANCHOR).max(EDGE_MARGIN);
            Rect {
                x: (click_x - CLICK_ANCHOR * 0.5).clamp(EDGE_MARGIN, max_x),
                y: click_y.clamp(EDGE_MARGIN, max_y),
                width: CLICK_ANCHOR,
                height: CLICK_ANCHOR,
            }
        }
        None => Rect {
            x: (bounds.0 * 0.5 - FALLBACK_WIDTH * 0.5).max(0.0),
            y: (bounds.1 - FALLBACK_BOTTOM_OFFSET).max(0.0),
            width: FALLBACK_WIDTH,
            height: FALLBACK_HEIGHT,
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::keycode::evdev;
    use opal_contract::KeyAction::{Down, Up};

    fn plain_mods() -> ModifierState {
        ModifierState::default()
    }

    fn ctrl_mods() -> ModifierState {
        ModifierState {
            ctrl_left: true,
            ..ModifierState::default()
        }
    }

    fn ctrl_shift_mods() -> ModifierState {
        ModifierState {
            ctrl_left: true,
            shift_left: true,
            ..ModifierState::default()
        }
    }

    fn alt_mods() -> ModifierState {
        ModifierState {
            alt_left: true,
            ..ModifierState::default()
        }
    }

    fn meta_mods() -> ModifierState {
        ModifierState {
            meta_left: true,
            ..ModifierState::default()
        }
    }

    fn input(
        code: u16,
        action: KeyAction,
        unicode: Option<char>,
        mods: ModifierState,
    ) -> RouteInput {
        RouteInput {
            code,
            action,
            unicode,
            mods,
            is_modifier_key: keycode::is_modifier_code(code) || keycode::is_lock_code(code),
            preedit_active: false,
            repeat_count: 0,
            forward_modifier_transitions: true,
            promote_meta_to_ctrl: false,
            down_route_was_text: false,
        }
    }

    fn key_of(decision: RouteDecision) -> KeyEvent {
        match decision {
            RouteDecision::Key(k) => k,
            other => panic!("expected Key, got {other:?}"),
        }
    }

    /// `ControlCommand` carries no `PartialEq` (frozen contract), so text
    /// commits are compared structurally.
    fn assert_send_text(cmds: &[ControlCommand], text: &str) {
        assert_eq!(cmds.len(), 1, "expected exactly one command: {cmds:?}");
        match &cmds[0] {
            ControlCommand::SendText {
                text: t,
                mode: text_mode::COMMIT_PASTE,
            } => assert_eq!(t, text),
            other => panic!("expected SendText, got {other:?}"),
        }
    }

    #[test]
    fn table_driven_classify() {
        use crate::meta::kmeta::*;
        let cases: Vec<(&str, RouteInput, RouteDecision)> = vec![
            // Printable -> Text (layout-agnostic commit path).
            (
                "plain a",
                input(evdev::KEY_A, Down, Some('a'), plain_mods()),
                RouteDecision::Text("a".into()),
            ),
            (
                "shift A",
                input(
                    evdev::KEY_A,
                    Down,
                    Some('A'),
                    ModifierState {
                        shift_left: true,
                        ..ModifierState::default()
                    },
                ),
                RouteDecision::Text("A".into()),
            ),
            (
                "altgr e-acute",
                input(
                    evdev::KEY_E,
                    Down,
                    Some('é'),
                    ModifierState {
                        alt_right: true,
                        ..ModifierState::default()
                    },
                ),
                RouteDecision::Text("é".into()),
            ),
            (
                "space",
                input(evdev::KEY_SPACE, Down, Some(' '), plain_mods()),
                RouteDecision::Text(" ".into()),
            ),
            // Ctrl/Alt/Meta combos -> hardware key.
            (
                "ctrl c",
                input(evdev::KEY_C, Down, Some('c'), ctrl_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 31,
                    meta_state: CTRL_ON | CTRL_LEFT_ON,
                    repeat_count: 0,
                }),
            ),
            (
                "ctrl shift t",
                input(evdev::KEY_T, Down, Some('T'), ctrl_shift_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 48,
                    meta_state: CTRL_ON | CTRL_LEFT_ON | SHIFT_ON | SHIFT_LEFT_ON,
                    repeat_count: 0,
                }),
            ),
            (
                "alt tab",
                input(evdev::KEY_TAB, Down, None, alt_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 61,
                    meta_state: ALT_ON | ALT_LEFT_ON,
                    repeat_count: 0,
                }),
            ),
            (
                "alt f shortcut stays hardware",
                input(evdev::KEY_F, Down, Some('f'), alt_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 34,
                    meta_state: ALT_ON | ALT_LEFT_ON,
                    repeat_count: 0,
                }),
            ),
            // Chinese IME toggle combo (Ctrl+Space) -> hardware key.
            (
                "ctrl space",
                input(evdev::KEY_SPACE, Down, Some(' '), ctrl_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 62,
                    meta_state: CTRL_ON | CTRL_LEFT_ON,
                    repeat_count: 0,
                }),
            ),
            (
                "ctrl grave",
                input(evdev::KEY_GRAVE, Down, Some('`'), ctrl_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 68,
                    meta_state: CTRL_ON | CTRL_LEFT_ON,
                    repeat_count: 0,
                }),
            ),
            // Control keys -> hardware key.
            (
                "enter",
                input(evdev::KEY_ENTER, Down, Some('\n'), plain_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 66,
                    meta_state: 0,
                    repeat_count: 0,
                }),
            ),
            (
                "backspace",
                input(evdev::KEY_BACKSPACE, Down, None, plain_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 67,
                    meta_state: 0,
                    repeat_count: 0,
                }),
            ),
            (
                "escape",
                input(evdev::KEY_ESC, Down, None, plain_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 111,
                    meta_state: 0,
                    repeat_count: 0,
                }),
            ),
            (
                "f5",
                input(evdev::KEY_F5, Down, None, plain_mods()),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 135,
                    meta_state: 0,
                    repeat_count: 0,
                }),
            ),
            // Modifier keys themselves -> hardware key with updated meta.
            (
                "shift key down",
                input(
                    evdev::KEY_LEFTSHIFT,
                    Down,
                    None,
                    ModifierState {
                        shift_left: true,
                        ..ModifierState::default()
                    },
                ),
                RouteDecision::Key(KeyEvent {
                    action: Down,
                    android_key_code: 59,
                    meta_state: SHIFT_ON | SHIFT_LEFT_ON,
                    repeat_count: 0,
                }),
            ),
            // Unknown keycode without unicode -> Skip.
            (
                "henkan unknown",
                input(92, Down, None, plain_mods()),
                RouteDecision::Skip,
            ),
        ];
        for (name, case, expected) in cases {
            assert_eq!(classify(case), expected, "case: {name}");
        }
    }

    #[test]
    fn preedit_suppresses_everything() {
        let mut i = input(evdev::KEY_A, Down, Some('a'), plain_mods());
        i.preedit_active = true;
        assert_eq!(classify(i), RouteDecision::Suppress);
        // Modifier transitions during composition are suppressed too, but the
        // router still applies them to the tracked state.
        let mut m = input(
            evdev::KEY_LEFTSHIFT,
            Down,
            None,
            ModifierState {
                shift_left: true,
                ..ModifierState::default()
            },
        );
        m.preedit_active = true;
        assert_eq!(classify(m), RouteDecision::Suppress);
        // Releases during composition are suppressed (no stuck keys).
        let mut u = input(evdev::KEY_A, Up, Some('a'), plain_mods());
        u.preedit_active = true;
        assert_eq!(classify(u), RouteDecision::Suppress);
    }

    #[test]
    fn releases_of_text_routed_presses_are_dropped() {
        let mut i = input(evdev::KEY_A, Up, Some('a'), plain_mods());
        i.down_route_was_text = true;
        assert_eq!(classify(i), RouteDecision::Skip);
        // Hardware-routed presses keep their release.
        let k = input(evdev::KEY_C, Up, Some('c'), ctrl_mods());
        assert!(matches!(classify(k), RouteDecision::Key(_)));
    }

    #[test]
    fn meta_promotion_applies_in_classify() {
        use crate::meta::kmeta::*;
        let mut i = input(evdev::KEY_C, Down, Some('c'), meta_mods());
        i.promote_meta_to_ctrl = true;
        let k = key_of(classify(i));
        assert_eq!(k.android_key_code, 31);
        assert_eq!(k.meta_state, CTRL_ON | CTRL_LEFT_ON);
    }

    #[test]
    fn router_emits_modifier_transitions_around_text() {
        let mut router = KeyboardRouter::new();
        // Shift down -> hardware modifier event with updated meta.
        let cmds = router.on_key(evdev::KEY_LEFTSHIFT, Down, None);
        assert_eq!(cmds.len(), 1);
        match &cmds[0] {
            ControlCommand::SendKey(k) => {
                assert_eq!(k.android_key_code, 59);
                assert_eq!(k.action, Down);
            }
            other => panic!("expected SendKey, got {other:?}"),
        }
        // 'a' under shift -> text commit with the shifted char.
        let cmds = router.on_key(evdev::KEY_A, Down, Some('A'));
        assert_send_text(&cmds, "A");
        // Shift up -> hardware modifier release.
        let cmds = router.on_key(evdev::KEY_LEFTSHIFT, Up, None);
        assert_eq!(cmds.len(), 1);
        match &cmds[0] {
            ControlCommand::SendKey(k) => {
                assert_eq!(k.android_key_code, 59);
                assert_eq!(k.action, Up);
            }
            other => panic!("expected SendKey, got {other:?}"),
        }
    }

    #[test]
    fn router_ctrl_c_chord_full_sequence() {
        use crate::meta::kmeta::*;
        let mut router = KeyboardRouter::new();
        let cmds = router.on_key(evdev::KEY_LEFTCTRL, Down, None);
        assert!(matches!(&cmds[0], ControlCommand::SendKey(k) if k.android_key_code == 113));
        let cmds = router.on_key(evdev::KEY_C, Down, Some('c'));
        match &cmds[0] {
            ControlCommand::SendKey(k) => {
                assert_eq!(k.android_key_code, 31);
                assert_eq!(k.meta_state, CTRL_ON | CTRL_LEFT_ON);
                assert_eq!(k.repeat_count, 0);
            }
            other => panic!("expected SendKey, got {other:?}"),
        }
        // Release while Ctrl still held.
        let cmds = router.on_key(evdev::KEY_C, Up, Some('c'));
        match &cmds[0] {
            ControlCommand::SendKey(k) => {
                assert_eq!(k.action, Up);
                assert_eq!(k.meta_state, CTRL_ON | CTRL_LEFT_ON);
                assert_eq!(k.repeat_count, 0);
            }
            other => panic!("expected SendKey, got {other:?}"),
        }
        let cmds = router.on_key(evdev::KEY_LEFTCTRL, Up, None);
        match &cmds[0] {
            ControlCommand::SendKey(k) => {
                assert_eq!(k.android_key_code, 113);
                assert_eq!(k.meta_state, 0);
            }
            other => panic!("expected SendKey, got {other:?}"),
        }
    }

    #[test]
    fn router_ime_flow_commit_and_suppressed_pair() {
        let mut router = KeyboardRouter::new();
        router.set_preedit_active(true);
        // Composition keypresses are swallowed.
        assert!(router.on_key(evdev::KEY_N, Down, Some('n')).is_empty());
        assert!(router.on_key(evdev::KEY_I, Down, Some('i')).is_empty());
        // ...and their releases too (pairing).
        assert!(router.on_key(evdev::KEY_N, Up, Some('n')).is_empty());
        // Commit ends the composition and emits one text command.
        let cmd = router.on_ime_commit("你好").unwrap();
        assert_send_text(std::slice::from_ref(&cmd), "你好");
        assert!(!router.is_preedit_active());
        // The 'i' release arrives after the commit: swallowed via pairing.
        assert!(router.on_key(evdev::KEY_I, Up, Some('i')).is_empty());
        // Normal typing resumes.
        let cmds = router.on_key(evdev::KEY_H, Down, Some('h'));
        assert_send_text(&cmds, "h");
    }

    #[test]
    fn router_ime_commit_empty_is_none() {
        let mut router = KeyboardRouter::new();
        assert!(router.on_ime_commit("").is_none());
        assert!(router.on_ime_commit("hello").is_some());
    }

    #[test]
    fn router_counts_repeats() {
        let mut router = KeyboardRouter::new();
        router.on_key(evdev::KEY_LEFTCTRL, Down, None);
        let cmds = router.on_key(evdev::KEY_C, Down, Some('c'));
        match &cmds[0] {
            ControlCommand::SendKey(k) => assert_eq!(k.repeat_count, 0),
            other => panic!("expected SendKey, got {other:?}"),
        }
        // Wayland auto-repeat: same Down again without Up.
        let cmds = router.on_key(evdev::KEY_C, Down, Some('c'));
        match &cmds[0] {
            ControlCommand::SendKey(k) => assert_eq!(k.repeat_count, 1),
            other => panic!("expected SendKey, got {other:?}"),
        }
        // Up resets the counter.
        router.on_key(evdev::KEY_C, Up, Some('c'));
        let cmds = router.on_key(evdev::KEY_C, Down, Some('c'));
        match &cmds[0] {
            ControlCommand::SendKey(k) => assert_eq!(k.repeat_count, 0),
            other => panic!("expected SendKey, got {other:?}"),
        }
        // Text route repeats commit the char again each time.
        let mut router = KeyboardRouter::new();
        assert_eq!(router.on_key(evdev::KEY_A, Down, Some('a')).len(), 1);
        assert_eq!(router.on_key(evdev::KEY_A, Down, Some('a')).len(), 1);
    }

    #[test]
    fn router_meta_promotion_toggle() {
        use crate::meta::kmeta::*;
        let mut router = KeyboardRouter::new();
        router.set_promote_meta_to_ctrl(true);
        let cmds = router.on_key(evdev::KEY_LEFTMETA, Down, None);
        match &cmds[0] {
            ControlCommand::SendKey(k) => {
                assert_eq!(k.android_key_code, 117);
                assert_eq!(k.meta_state, META_ON | META_LEFT_ON);
            }
            other => panic!("expected SendKey, got {other:?}"),
        }
        // Super+C -> Ctrl+C (standard shortcut promotion).
        let cmds = router.on_key(evdev::KEY_C, Down, Some('c'));
        match &cmds[0] {
            ControlCommand::SendKey(k) => {
                assert_eq!(k.android_key_code, 31);
                assert_eq!(k.meta_state, CTRL_ON | CTRL_LEFT_ON);
            }
            other => panic!("expected SendKey, got {other:?}"),
        }
        // Super+D -> no promotion (D not a standard shortcut key).
        let cmds = router.on_key(evdev::KEY_D, Down, Some('d'));
        match &cmds[0] {
            ControlCommand::SendKey(k) => {
                assert_eq!(k.meta_state, META_ON | META_LEFT_ON);
            }
            other => panic!("expected SendKey, got {other:?}"),
        }
    }

    #[test]
    fn router_can_stop_forwarding_modifier_transitions() {
        let mut router = KeyboardRouter::new();
        router.set_forward_modifier_transitions(false);
        assert!(router.on_key(evdev::KEY_LEFTSHIFT, Down, None).is_empty());
        // Modifier state is still tracked for meta synthesis.
        let cmds = router.on_key(evdev::KEY_A, Down, Some('A'));
        assert_send_text(&cmds, "A");
        assert!(router.modifiers().is_shift_held());
        assert!(router.on_key(evdev::KEY_LEFTSHIFT, Up, None).is_empty());
        assert!(!router.modifiers().is_shift_held());
    }

    #[test]
    fn router_unknown_keys_are_skipped() {
        let mut router = KeyboardRouter::new();
        assert!(router.on_key(92, Down, None).is_empty()); // KEY_HENKAN
        assert!(router.on_key(700, Down, None).is_empty()); // out of range
    }

    #[test]
    fn router_reset_clears_state() {
        let mut router = KeyboardRouter::new();
        router.on_key(evdev::KEY_LEFTCTRL, Down, None);
        router.set_preedit_active(true);
        router.reset();
        assert_eq!(router.modifiers().meta_state(), 0);
        assert!(!router.is_preedit_active());
        // After reset the Ctrl release is a plain event (no pairing data).
        let cmds = router.on_key(evdev::KEY_LEFTCTRL, Up, None);
        match &cmds[0] {
            ControlCommand::SendKey(k) => assert_eq!(k.meta_state, 0),
            other => panic!("expected SendKey, got {other:?}"),
        }
    }

    #[test]
    fn ime_commit_policy_port() {
        // Committed composition strings always commit.
        assert!(should_commit_via_input_text("你", true));
        assert!(should_commit_via_input_text("a", true));
        // Non-IME text: multi-char or non-ASCII commits; single ASCII would
        // take the hardware path on the macOS client.
        assert!(should_commit_via_input_text("hello", false));
        assert!(should_commit_via_input_text("é", false));
        assert!(!should_commit_via_input_text("a", false));
        assert!(!should_commit_via_input_text("", true));
    }

    #[test]
    fn text_input_focus_policy_port() {
        // Claim: interactive + activated surface, no modal, no local entry.
        assert!(should_claim_text_input(true, true, false, false));
        assert!(!should_claim_text_input(true, true, false, true));
        assert!(!should_claim_text_input(true, true, true, false));
        assert!(!should_claim_text_input(true, false, false, false));
        assert!(!should_claim_text_input(false, true, false, false));
        // Relinquish: canvas became non-interactive or a modal appeared.
        assert!(should_relinquish_text_input(true, false, false));
        assert!(should_relinquish_text_input(true, true, true));
        assert!(!should_relinquish_text_input(false, true, false));
        assert!(!should_relinquish_text_input(true, true, false));
    }

    #[test]
    fn candidate_anchor_rect_port() {
        let close = |a: f32, b: f32| (a - b).abs() < 1e-3;
        // Anchored at the last click, clamped to the edge margin.
        let r = candidate_anchor_rect(Some((10.0, 10.0)), (800.0, 600.0));
        assert!(close(r.x, 24.0) && close(r.y, 24.0));
        assert!(close(r.width, 24.0) && close(r.height, 24.0));
        // Near the right edge clamps to (800 - 24 - 24).
        let r = candidate_anchor_rect(Some((790.0, 10.0)), (800.0, 600.0));
        assert!(close(r.x, 752.0));
        // Fallback: bottom-centered.
        let r = candidate_anchor_rect(None, (800.0, 600.0));
        assert!(close(r.x, 340.0));
        assert!(close(r.y, 536.0));
        assert!(close(r.width, 120.0) && close(r.height, 24.0));
        // Degenerate bounds.
        let r = candidate_anchor_rect(None, (0.0, 0.0));
        assert_eq!(r.width, 0.0);
    }
}
