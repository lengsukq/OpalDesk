/**
 * Browser Mouse, Multi-Touch, Keyboard (DOM KeyboardEvent.code -> Android KeyEvent.KEYCODE_*),
 * Chinese/CJK IME bridge, Clipboard paste, and Drag-and-Drop File Transfer input controller.
 */

import {
  KEY_DOWN,
  KEY_UP,
  MOUSE_BUTTON_DOWN,
  MOUSE_BUTTON_UP,
  MOUSE_HOVER_EXIT,
  MOUSE_MOVE_ABS,
  MOUSE_SCROLL,
  TOUCH_CANCEL,
  TOUCH_DOWN,
  TOUCH_MOVE,
  TOUCH_POINTER_DOWN,
  TOUCH_POINTER_UP,
  TOUCH_UP,
} from './protocol.js';
import {
  clampImeBridgeCoords,
  detectBrowserVirtualKeyboardDevice,
  domButtonToAndroidMask,
  domButtonsToAndroidMask,
  isAltGraphKeyEvent,
  isImeCompositionOrNonAsciiKey,
  isImeToggleShortcut,
  isModifierDomCode,
  mapClientPointToRemote,
  mapDomKeyboardEvent,
  MAX_EXTENDED_MOUSE_BUTTON,
  resolveWebInputMode,
  shouldPreventDefaultForKeyEvent,
} from './input_keymap.js';

export {
  META_SHIFT_ON,
  META_ALT_ON,
  META_ALT_LEFT_ON,
  META_SHIFT_LEFT_ON,
  META_CTRL_ON,
  META_CTRL_LEFT_ON,
  META_META_ON,
  META_META_LEFT_ON,
  META_CAPS_LOCK_ON,
  DOM_CODE_TO_ANDROID_KEYCODE,
  domButtonToAndroidMask,
  domButtonsToAndroidMask,
  isAltGraphKeyEvent,
  isModifierDomCode,
  isImeToggleShortcut,
  isImeCompositionOrNonAsciiKey,
  shouldPreventDefaultForKeyEvent,
  isVirtualKeyboardDevice,
  resolveWebInputMode,
  clampImeBridgeCoords,
  mapDomKeyboardEvent,
} from './input_keymap.js';

const MOVE_COALESCE_INTERVAL_MS = 8; // ~120Hz ceiling; prevents 500-1000Hz gaming mice from flooding Wi-Fi/Binder
const ECHO_SUPPRESS_TTL_MS = 180;
const MAX_ECHO_QUEUE_LEN = 64;
const COMPOSITION_DEDUP_WINDOW_MS = 120;
const SAFARI_POST_COMP_ENTER_WINDOW_MS = 50;
const PASTE_MODIFIER_CODES = ['ControlLeft', 'ControlRight', 'MetaLeft', 'MetaRight'];

const BLOCKING_OVERLAY_IDS = [
  'tofuModalOverlay',
  'lobbyAppsModalOverlay',
  'reloadStandaloneModalOverlay',
  'feedbackModalOverlay',
  'fileManagerOverlay',
  'fmPreviewOverlay',
  'dialerModalOverlay',
  'approvalOverlay',
  'qualityPopover',
  'appsPopover',
];

export function hasBlockingModalOpen() {
  if (typeof document === 'undefined' || typeof document.getElementById !== 'function') {
    return false;
  }
  for (const id of BLOCKING_OVERLAY_IDS) {
    const el = document.getElementById(id);
    if (el && !el.hidden) {
      return true;
    }
  }
  return false;
}

async function convertImageFileToPngBytes(file) {
  if (!file) return null;
  if (file.type === 'image/png') {
    return new Uint8Array(await file.arrayBuffer());
  }
  if (typeof createImageBitmap !== 'function' || typeof document === 'undefined') {
    return null;
  }
  const bitmap = await createImageBitmap(file);
  try {
    const canvas = document.createElement('canvas');
    canvas.width = bitmap.width;
    canvas.height = bitmap.height;
    const ctx = canvas.getContext('2d');
    if (!ctx) return null;
    ctx.drawImage(bitmap, 0, 0);
    const pngBlob = await new Promise((resolve) => canvas.toBlob(resolve, 'image/png'));
    if (!pngBlob) return null;
    return new Uint8Array(await pngBlob.arrayBuffer());
  } finally {
    try { bitmap.close(); } catch {}
  }
}

function defaultScheduleMoveFlush(cb) {
  if (typeof requestAnimationFrame === 'function') {
    return { kind: 'raf', id: requestAnimationFrame(cb) };
  }
  return { kind: 'timeout', id: setTimeout(cb, MOVE_COALESCE_INTERVAL_MS) };
}

function defaultCancelMoveFlush(token) {
  if (!token) return;
  if (token.kind === 'raf' && typeof cancelAnimationFrame === 'function') {
    cancelAnimationFrame(token.id);
  } else if (token.kind === 'timeout') {
    clearTimeout(token.id);
  }
}

export class OpalInputController {
  constructor(canvas, imeInput, {
    getRemoteSize,
    onMouse,
    onTouch,
    onKey,
    onText,
    onImageClipboard,
    onFileDrop,
    onUserGesture,
    onSoftKeyboardStateChange,
    isInputBlocked,
    virtualKeyboardDevice,
    now,
    scheduleMoveFlush,
    cancelMoveFlush,
  }) {
    this.canvas = canvas;
    this.imeInput = imeInput;
    this.getRemoteSize = getRemoteSize;
    this.onMouse = onMouse;
    this.onTouch = onTouch;
    this.onKey = onKey;
    this.onText = onText;
    this.onImageClipboard = onImageClipboard;
    this.onFileDrop = onFileDrop;
    this.onUserGesture = onUserGesture || (() => {});
    this.onSoftKeyboardStateChange = onSoftKeyboardStateChange || (() => {});
    this.isInputBlocked = isInputBlocked || hasBlockingModalOpen;
    this.now = now || (() => (typeof performance !== 'undefined' ? performance.now() : Date.now()));
    this.scheduleMoveFlush = scheduleMoveFlush || defaultScheduleMoveFlush;
    this.cancelMoveFlush = cancelMoveFlush || defaultCancelMoveFlush;

    this.virtualKeyboardDevice = typeof virtualKeyboardDevice === 'boolean'
      ? virtualKeyboardDevice
      : detectBrowserVirtualKeyboardDevice();
    this.softKeyboardOpen = false;
    this.suppressedEchoQueue = [];

    this.enabled = false;
    this.composing = false;
    this.imeConsumedCodes = new Set();
    this.lastCompositionEndAt = 0;
    this.lastCompositionCommitText = '';
    this.lastCapsLockState = false;
    this.primaryLeftAsTouch = true; // Default: left-click & drag emits Android TOUCH for smooth scroll/swipe
    this.primaryTouchPointerId = null;
    this.lastTouchPt = null;
    this.pressedMouseButtons = 0;
    this.lastMousePt = null;
    this.pressedKeys = new Map();
    this.activeTouches = new Map();
    this.pendingMove = null;
    this.lastMoveSentAt = -MOVE_COALESCE_INTERVAL_MS;
    this.moveFlushHandle = null;
    this.isMac = /Mac|iPhone|iPad/.test(
      (typeof navigator !== 'undefined' && (navigator.platform || navigator.userAgent)) || ''
    );
    this.boundHandlers = [];
    this.applyImeInputMode(this.virtualKeyboardDevice ? 'none' : 'text');
  }

  queueCoalescedMove(move) {
    this.pendingMove = move;
    const elapsed = this.now() - this.lastMoveSentAt;
    if (elapsed >= MOVE_COALESCE_INTERVAL_MS && this.moveFlushHandle === null) {
      this.flushPendingMove();
      return;
    }
    if (this.moveFlushHandle === null) {
      this.moveFlushHandle = this.scheduleMoveFlush(() => {
        this.moveFlushHandle = null;
        this.flushPendingMove();
      });
    }
  }

  flushPendingMove() {
    if (this.moveFlushHandle !== null) {
      this.cancelMoveFlush(this.moveFlushHandle);
      this.moveFlushHandle = null;
    }
    const move = this.pendingMove;
    this.pendingMove = null;
    if (!move || !this.enabled) return;
    this.lastMoveSentAt = this.now();
    if (move.kind === 'mouse') {
      this.onMouse(MOUSE_MOVE_ABS, move.x, move.y, move.buttons, 0, 0, 0);
    } else if (move.kind === 'touch') {
      this.onTouch(TOUCH_MOVE, 0, move.pointers);
    }
  }

  cancelPendingMove() {
    if (this.moveFlushHandle !== null) {
      this.cancelMoveFlush(this.moveFlushHandle);
      this.moveFlushHandle = null;
    }
    this.pendingMove = null;
  }

  setPrimaryLeftAsTouch(useTouch) {
    this.flushPendingMove();
    if (this.primaryTouchPointerId !== null && this.lastTouchPt) {
      this.onTouch(TOUCH_CANCEL, 0, [{ pointerId: 0, x: this.lastTouchPt.x, y: this.lastTouchPt.y, pressure: 0 }]);
      this.primaryTouchPointerId = null;
    }
    this.primaryLeftAsTouch = Boolean(useTouch);
  }

  releaseMouseButtons(ptOverride = null) {
    if (this.pressedMouseButtons === 0) return;
    const pt = ptOverride || this.lastMousePt || { x: 0, y: 0 };
    let remaining = this.pressedMouseButtons;
    this.pressedMouseButtons = 0;
    if (!this.enabled) return;
    for (let bit = 0; bit <= MAX_EXTENDED_MOUSE_BUTTON && remaining !== 0; bit++) {
      const mask = 1 << bit;
      if ((remaining & mask) === 0) continue;
      remaining &= ~mask;
      this.onMouse(MOUSE_BUTTON_UP, pt.x, pt.y, remaining, mask, 0, 0);
    }
  }

  releaseHeldModifiers(codes) {
    for (const code of codes) {
      const entry = this.pressedKeys.get(code);
      if (!entry) continue;
      this.pressedKeys.delete(code);
      this.imeConsumedCodes.add(code);
      if (this.enabled) {
        this.onKey(KEY_UP, entry.androidKeyCode, 0, 0);
      }
    }
  }

  releaseAllInputs() {
    this.cancelPendingMove();

    if (this.primaryTouchPointerId !== null) {
      this.primaryTouchPointerId = null;
      if (this.enabled && this.lastTouchPt) {
        this.onTouch(TOUCH_CANCEL, 0, [{ pointerId: 0, x: this.lastTouchPt.x, y: this.lastTouchPt.y, pressure: 0 }]);
      }
    }

    if (this.activeTouches.size > 0) {
      const cancelled = Array.from(this.activeTouches.values()).map((p) => ({ ...p, pressure: 0 }));
      this.activeTouches.clear();
      if (this.enabled && cancelled.length > 0) {
        this.onTouch(TOUCH_CANCEL, 0, cancelled);
      }
    }

    this.releaseMouseButtons();

    if (this.pressedKeys.size > 0) {
      const held = Array.from(this.pressedKeys.values());
      this.pressedKeys.clear();
      if (this.enabled) {
        // Release non-modifiers first, then modifiers last for clean Android key state transitions.
        for (const entry of held) {
          if (!entry.isModifier) this.onKey(KEY_UP, entry.androidKeyCode, 0, 0);
        }
        for (const entry of held) {
          if (entry.isModifier) this.onKey(KEY_UP, entry.androidKeyCode, 0, 0);
        }
      }
    }

    this._resetImeCompositionState(true);
  }

  _setComposingVisual(active) {
    this.imeInput?.classList?.toggle?.('ime-composing', Boolean(active));
  }

  _resetImeCompositionState(clearEchoes = false) {
    this.composing = false;
    this.imeConsumedCodes.clear();
    if (clearEchoes) {
      this.suppressedEchoQueue.length = 0;
      this.lastCompositionCommitText = '';
      this.lastCompositionEndAt = 0;
    }
    this._setComposingVisual(false);
    if (this.imeInput) {
      this.imeInput.value = '';
    }
  }

  _enqueueSuppressedEcho(char, nowMs) {
    this.suppressedEchoQueue.push({ char, at: nowMs });
    if (this.suppressedEchoQueue.length > MAX_ECHO_QUEUE_LEN) {
      this.suppressedEchoQueue.splice(0, this.suppressedEchoQueue.length - MAX_ECHO_QUEUE_LEN);
    }
  }

  _stripSuppressedEchoPrefix(val, nowMs) {
    while (
      this.suppressedEchoQueue.length > 0
      && (nowMs - this.suppressedEchoQueue[0].at) >= ECHO_SUPPRESS_TTL_MS
    ) {
      this.suppressedEchoQueue.shift();
    }
    let idx = 0;
    while (idx < val.length && this.suppressedEchoQueue.length > 0) {
      if (this.suppressedEchoQueue[0].char === val[idx]) {
        this.suppressedEchoQueue.shift();
        idx++;
      } else {
        break;
      }
    }
    return idx > 0 ? val.slice(idx) : val;
  }

  attach() {
    const add = (el, type, fn, opts) => {
      if (!el || typeof el.addEventListener !== 'function') return;
      el.addEventListener(type, fn, opts);
      this.boundHandlers.push([el, type, fn, opts]);
    };

    add(this.canvas, 'contextmenu', (e) => {
      if (this.enabled) e.preventDefault();
    });

    const preventAuxMouseDefault = (e) => {
      if (!this.enabled) return;
      if (e.button === 1 || e.button >= 3) {
        e.preventDefault();
      }
    };
    add(this.canvas, 'auxclick', preventAuxMouseDefault);
    add(this.canvas, 'mousedown', preventAuxMouseDefault);
    add(this.canvas, 'mouseup', preventAuxMouseDefault);

    add(this.canvas, 'pointerdown', (e) => {
      if (!this.enabled || e.pointerType === 'touch') return;
      this.onUserGesture();
      e.preventDefault();
      this.flushPendingMove();
      try { this.canvas.setPointerCapture(e.pointerId); } catch {}
      const pt = this.mapClientPoint(e.clientX, e.clientY);
      if (!pt) return;

      if (this.primaryLeftAsTouch && e.button === 0) {
        this.primaryTouchPointerId = e.pointerId;
        this.lastTouchPt = pt;
        this.onTouch(TOUCH_DOWN, 0, [{ pointerId: 0, x: pt.x, y: pt.y, pressure: 1.0 }]);
      } else {
        const actionButton = domButtonToAndroidMask(e.button);
        this.lastMousePt = pt;
        this.pressedMouseButtons |= actionButton;
        this.onMouse(
          MOUSE_BUTTON_DOWN,
          pt.x,
          pt.y,
          domButtonsToAndroidMask(e.buttons) | this.pressedMouseButtons,
          actionButton,
          0,
          0
        );
      }
      if (this.composing) {
        this._resetImeCompositionState(false);
      }
      if (e.pointerType === 'mouse' && this.virtualKeyboardDevice && !this.softKeyboardOpen) {
        this.applyImeInputMode('text');
      }
      this.positionImeBridge(e.clientX, e.clientY);
      this.focusIme();
    });

    add(this.canvas, 'pointermove', (e) => {
      if (!this.enabled || e.pointerType === 'touch') return;
      const pt = this.mapClientPoint(e.clientX, e.clientY);
      if (!pt) return;
      if (this.primaryTouchPointerId === e.pointerId) {
        if ((e.buttons & 1) === 0) {
          this.flushPendingMove();
          this.primaryTouchPointerId = null;
          this.lastTouchPt = pt;
          this.onTouch(TOUCH_UP, 0, [{ pointerId: 0, x: pt.x, y: pt.y, pressure: 0 }]);
          return;
        }
        this.lastTouchPt = pt;
        this.queueCoalescedMove({
          kind: 'touch',
          pointers: [{ pointerId: 0, x: pt.x, y: pt.y, pressure: 1.0 }],
        });
        return;
      }
      this.lastMousePt = pt;
      this.queueCoalescedMove({
        kind: 'mouse',
        x: pt.x,
        y: pt.y,
        buttons: domButtonsToAndroidMask(e.buttons),
      });
    });

    const endPrimaryTouch = (e, cancelled) => {
      if (this.primaryTouchPointerId !== e.pointerId) return false;
      this.flushPendingMove();
      this.primaryTouchPointerId = null;
      const pt = this.mapClientPoint(e.clientX, e.clientY) || this.lastTouchPt;
      if (pt) {
        this.lastTouchPt = pt;
        this.onTouch(cancelled ? TOUCH_CANCEL : TOUCH_UP, 0, [{ pointerId: 0, x: pt.x, y: pt.y, pressure: 0 }]);
      }
      return true;
    };

    add(this.canvas, 'pointerup', (e) => {
      if (!this.enabled || e.pointerType === 'touch') return;
      e.preventDefault();
      if (endPrimaryTouch(e, false)) return;
      this.flushPendingMove();
      const pt = this.mapClientPoint(e.clientX, e.clientY) || this.lastMousePt;
      if (!pt) return;
      const actionButton = domButtonToAndroidMask(e.button);
      this.lastMousePt = pt;
      this.pressedMouseButtons &= ~actionButton;
      this.onMouse(
        MOUSE_BUTTON_UP,
        pt.x,
        pt.y,
        domButtonsToAndroidMask(e.buttons),
        actionButton,
        0,
        0
      );
    });

    add(this.canvas, 'pointercancel', (e) => {
      if (e.pointerType === 'touch') return;
      if (!endPrimaryTouch(e, true)) {
        this.flushPendingMove();
        this.releaseMouseButtons(this.mapClientPoint(e.clientX, e.clientY));
      }
    });

    add(this.canvas, 'lostpointercapture', (e) => {
      if (e.pointerType === 'touch') return;
      if (!endPrimaryTouch(e, false)) {
        this.flushPendingMove();
        this.releaseMouseButtons(this.mapClientPoint(e.clientX, e.clientY));
      }
    });

    add(this.canvas, 'pointerleave', (e) => {
      if (!this.enabled || e.pointerType === 'touch' || e.buttons !== 0 || this.primaryTouchPointerId !== null) return;
      this.flushPendingMove();
      const pt = this.mapClientPoint(e.clientX, e.clientY);
      if (pt) this.onMouse(MOUSE_HOVER_EXIT, pt.x, pt.y, 0, 0, 0, 0);
    });

    add(
      this.canvas,
      'wheel',
      (e) => {
        if (!this.enabled) return;
        e.preventDefault();
        this.flushPendingMove();
        const pt = this.mapClientPoint(e.clientX, e.clientY);
        if (!pt) return;
        // Android AXIS_VSCROLL positive scrolls up; invert DOM deltaY and normalize tick size
        const scale = e.deltaMode === 1 ? 1.0 : 1 / 48;
        const hScroll = Math.max(-8, Math.min(8, -e.deltaX * scale));
        const vScroll = Math.max(-8, Math.min(8, -e.deltaY * scale));
        this.onMouse(MOUSE_SCROLL, pt.x, pt.y, 0, 0, hScroll, vScroll);
      },
      { passive: false }
    );

    // Multi-touch support for touchscreens / tablets (incremental Android MotionEvent sequencing)
    const emitTouch = (ev, type) => {
      if (!this.enabled) return;
      this.onUserGesture();
      ev.preventDefault();

      if (type === 'start') {
        this.flushPendingMove();
        const changedIds = new Set();
        for (let i = 0; i < ev.changedTouches.length; i++) {
          changedIds.add(ev.changedTouches[i].identifier);
        }
        // Sync coordinates of already-down fingers before adding new fingers one-by-one.
        const nextExisting = new Map();
        for (let i = 0; i < ev.touches.length; i++) {
          const t = ev.touches[i];
          if (changedIds.has(t.identifier)) continue;
          const pt = this.mapClientPoint(t.clientX, t.clientY);
          if (pt) nextExisting.set(t.identifier, { pointerId: t.identifier, x: pt.x, y: pt.y, pressure: t.force || 1.0 });
        }
        this.activeTouches = nextExisting;

        if (ev.changedTouches.length > 0) {
          this.positionImeBridge(ev.changedTouches[0].clientX, ev.changedTouches[0].clientY);
        }
        for (let i = 0; i < ev.changedTouches.length; i++) {
          const ct = ev.changedTouches[i];
          const pt = this.mapClientPoint(ct.clientX, ct.clientY);
          if (!pt) continue;
          this.activeTouches.set(ct.identifier, { pointerId: ct.identifier, x: pt.x, y: pt.y, pressure: ct.force || 1.0 });
          const pointers = Array.from(this.activeTouches.values());
          const idx = pointers.findIndex((p) => p.pointerId === ct.identifier);
          if (idx < 0) continue;
          const action = pointers.length === 1 ? TOUCH_DOWN : TOUCH_POINTER_DOWN;
          this.onTouch(action, idx, pointers);
        }
      } else if (type === 'move') {
        const nextActive = new Map();
        for (let i = 0; i < ev.touches.length; i++) {
          const t = ev.touches[i];
          const pt = this.mapClientPoint(t.clientX, t.clientY);
          if (pt) nextActive.set(t.identifier, { pointerId: t.identifier, x: pt.x, y: pt.y, pressure: t.force || 1.0 });
        }
        this.activeTouches = nextActive;
        const activeList = Array.from(this.activeTouches.values());
        if (activeList.length > 0) {
          this.queueCoalescedMove({ kind: 'touch', pointers: activeList });
        }
      } else {
        this.flushPendingMove();
        // Rebuild full active snapshot including still-down touches + all lifting/cancelling touches.
        const working = new Map();
        for (let i = 0; i < ev.touches.length; i++) {
          const t = ev.touches[i];
          const pt = this.mapClientPoint(t.clientX, t.clientY);
          if (pt) working.set(t.identifier, { pointerId: t.identifier, x: pt.x, y: pt.y, pressure: t.force || 1.0 });
        }
        for (let i = 0; i < ev.changedTouches.length; i++) {
          const ct = ev.changedTouches[i];
          const pt = this.mapClientPoint(ct.clientX, ct.clientY);
          if (pt) working.set(ct.identifier, { pointerId: ct.identifier, x: pt.x, y: pt.y, pressure: 0 });
        }

        if (type === 'cancel') {
          const all = Array.from(working.values()).map((p) => ({ ...p, pressure: 0 }));
          if (all.length > 0) {
            this.onTouch(TOUCH_CANCEL, 0, all);
          }
          for (let i = 0; i < ev.changedTouches.length; i++) {
            working.delete(ev.changedTouches[i].identifier);
          }
          this.activeTouches = working;
          return;
        }

        // Lift fingers incrementally so only the final finger emits TOUCH_UP.
        for (let i = 0; i < ev.changedTouches.length; i++) {
          const ct = ev.changedTouches[i];
          const pointers = Array.from(working.values());
          const idx = pointers.findIndex((p) => p.pointerId === ct.identifier);
          if (idx < 0) continue;
          const action = pointers.length === 1 ? TOUCH_UP : TOUCH_POINTER_UP;
          this.onTouch(action, idx, pointers);
          working.delete(ct.identifier);
        }
        this.activeTouches = working;
      }
    };
    add(this.canvas, 'touchstart', (e) => emitTouch(e, 'start'), { passive: false });
    add(this.canvas, 'touchmove', (e) => emitTouch(e, 'move'), { passive: false });
    add(this.canvas, 'touchend', (e) => emitTouch(e, 'end'), { passive: false });
    add(this.canvas, 'touchcancel', (e) => emitTouch(e, 'cancel'), { passive: false });

    // Keyboard & CJK IME bridge
    add(this.imeInput, 'compositionstart', () => {
      this.composing = true;
      this._setComposingVisual(Boolean(this.imeInput?.value));
    });
    add(this.imeInput, 'compositionupdate', (e) => {
      if (!this.enabled) return;
      this.composing = true;
      const preview = (e && typeof e.data === 'string' && e.data.length > 0) ? e.data : (this.imeInput?.value || '');
      this._setComposingVisual(Boolean(preview));
    });
    add(this.imeInput, 'compositionend', (e) => {
      this.composing = false;
      this.imeConsumedCodes.clear();
      this._setComposingVisual(false);
      this.lastCompositionEndAt = this.now();
      const text = e.data || this.imeInput.value;
      this.imeInput.value = '';
      this.lastCompositionCommitText = text || '';
      if (this.enabled && text) {
        this.onText(text, true);
      }
    });
    add(this.imeInput, 'compositioncancel', () => {
      this._resetImeCompositionState(false);
    });
    add(this.imeInput, 'input', (e) => {
      if (this.composing || e?.isComposing || e?.inputType === 'insertCompositionText' || !this.enabled) {
        return;
      }
      const val = this.imeInput.value;
      if (!val) return;
      this.imeInput.value = '';
      const nowMs = this.now();
      if (
        this.lastCompositionCommitText
        && val === this.lastCompositionCommitText
        && (nowMs - this.lastCompositionEndAt) < COMPOSITION_DEDUP_WINDOW_MS
      ) {
        this.lastCompositionCommitText = '';
        return;
      }
      const remainder = this._stripSuppressedEchoPrefix(val, nowMs);
      if (!remainder) return;
      // Commit CJK/non-ASCII punctuation, AltGr characters, and mobile/tablet soft-keyboard text.
      this.onText(remainder, true);
    });
    add(this.imeInput, 'blur', () => {
      this._resetImeCompositionState(true);
      if (this.virtualKeyboardDevice && this.softKeyboardOpen) {
        this.softKeyboardOpen = false;
        this.applyImeInputMode('none');
        this.onSoftKeyboardStateChange(false);
      }
    });
    add(this.imeInput, 'paste', async (e) => {
      if (!this.enabled) return;
      const dt = e.clipboardData;
      if (!dt) return;
      this.releaseHeldModifiers(PASTE_MODIFIER_CODES);
      const imgItem = Array.from(dt.items || []).find((it) => it.type && it.type.startsWith('image/'));
      if (imgItem && this.onImageClipboard) {
        e.preventDefault();
        const file = imgItem.getAsFile();
        if (file) {
          try {
            const buf = await convertImageFileToPngBytes(file);
            if (buf && buf.byteLength > 0) {
              this.onImageClipboard(buf);
            }
          } catch {
            // Fall through silently if browser refuses clipboard image decode
          }
        }
        return;
      }
      const text = dt.getData('text/plain');
      if (text) {
        e.preventDefault();
        this.onText(text, true);
      }
    });

    const handleKey = (ev, action) => {
      if (!this.enabled || ev.defaultPrevented) return;
      const code = ev.code || '';

      // Do not steal keystrokes while typing in modal search/input fields or when a modal/popover is open
      const active = typeof document !== 'undefined' ? document.activeElement : null;
      const inOtherInput = Boolean(
        active
        && active !== this.imeInput
        && active !== document.body
        && ['INPUT', 'TEXTAREA', 'SELECT'].includes(active.tagName)
      );
      if (inOtherInput || (action === KEY_DOWN && this.isInputBlocked())) {
        if (!(action === KEY_UP && code && this.pressedKeys.has(code))) {
          return;
        }
      }
      if (
        action === KEY_DOWN
        && !inOtherInput
        && !this.isInputBlocked()
        && !this.virtualKeyboardDevice
        && active !== this.imeInput
      ) {
        this.focusIme();
      }

      if (isImeToggleShortcut(ev)) {
        if (action === KEY_DOWN && code) {
          this.imeConsumedCodes.add(code);
        } else if (action === KEY_UP && code) {
          this.imeConsumedCodes.delete(code);
        }
        return;
      }

      // Always remove IME-consumed key codes on KEY_UP even while `this.composing` is still true.
      if (action === KEY_UP && code && this.imeConsumedCodes.delete(code)) {
        return;
      }

      if (
        this.composing
        || isImeCompositionOrNonAsciiKey(ev)
        || ev.key === 'AltGraph'
        || (isAltGraphKeyEvent(ev) && !isModifierDomCode(code))
      ) {
        if (action === KEY_DOWN && code) {
          this.imeConsumedCodes.add(code);
          return;
        }
        if (!(action === KEY_UP && code && this.pressedKeys.has(code))) {
          return;
        }
      }

      // Guard Safari's duplicate Enter keydown fired right after compositionend commits CJK text
      const nowMs = this.now();
      if (
        action === KEY_DOWN
        && (code === 'Enter' || code === 'NumpadEnter')
        && (nowMs - this.lastCompositionEndAt) < SAFARI_POST_COMP_ENTER_WINDOW_MS
      ) {
        this.imeConsumedCodes.add(code);
        return;
      }

      // Let browser handle paste event cleanly when Ctrl/Cmd+V is pressed inside imeInput
      if (
        action === KEY_DOWN
        && (ev.ctrlKey || ev.metaKey)
        && !ev.altKey
        && code === 'KeyV'
        && active === this.imeInput
      ) {
        this.imeConsumedCodes.add('KeyV');
        this.releaseHeldModifiers(PASTE_MODIFIER_CODES);
        return;
      }

      // On macOS, short-pressing CapsLock switches ABC <-> Chinese IME without toggling CapsLock state.
      if (code === 'CapsLock') {
        const capsNow = Boolean(ev.getModifierState && ev.getModifierState('CapsLock'));
        const capsUnchanged = capsNow === this.lastCapsLockState;
        this.lastCapsLockState = capsNow;
        if (this.isMac && capsUnchanged) {
          return;
        }
      }

      const mapped = mapDomKeyboardEvent(ev, this.isMac);
      if (!mapped) return;
      const keyId = code || `kc:${mapped.androidKeyCode}`;

      // Suppress orphaned KEY_UP when KEY_DOWN was consumed locally (shortcut, IME commit, modal).
      if (action === KEY_UP && !this.pressedKeys.has(keyId)) {
        return;
      }

      const prevent = shouldPreventDefaultForKeyEvent(ev, {
        imeFocused: active === this.imeInput,
        isModifier: isModifierDomCode(code),
      });
      if (prevent) {
        ev.preventDefault();
      } else if (
        action === KEY_DOWN
        && active === this.imeInput
        && typeof ev.key === 'string'
        && ev.key.length === 1
        && /[\x20-\x7e]/.test(ev.key)
      ) {
        this._enqueueSuppressedEcho(ev.key, nowMs);
      }

      if (action === KEY_DOWN) {
        if (code) this.imeConsumedCodes.delete(code);
        this.pressedKeys.set(keyId, {
          androidKeyCode: mapped.androidKeyCode,
          metaState: mapped.metaState,
          isModifier: isModifierDomCode(code),
        });
      } else if (action === KEY_UP) {
        this.pressedKeys.delete(keyId);
      }
      this.onKey(action, mapped.androidKeyCode, mapped.metaState, ev.repeat ? 1 : 0);
    };

    if (typeof window !== 'undefined') {
      add(window, 'keydown', (e) => handleKey(e, KEY_DOWN));
      add(window, 'keyup', (e) => handleKey(e, KEY_UP));
      add(window, 'blur', () => this.releaseAllInputs());
      add(window, 'focus', () => {
        if (!this.enabled || this.isInputBlocked()) return;
        const active = typeof document !== 'undefined' ? document.activeElement : null;
        if (!active || active === document.body || !['INPUT', 'TEXTAREA', 'SELECT'].includes(active.tagName)) {
          this.focusIme();
        }
      });
    }
    if (typeof document !== 'undefined') {
      add(document, 'visibilitychange', () => {
        if (document.hidden) {
          this.releaseAllInputs();
        }
      });
    }

    // Drag & Drop File Upload onto Canvas
    add(this.canvas, 'dragover', (e) => {
      if (!this.enabled) return;
      e.preventDefault();
      e.dataTransfer.dropEffect = 'copy';
    });
    add(this.canvas, 'drop', (e) => {
      if (!this.enabled) return;
      e.preventDefault();
      const files = Array.from(e.dataTransfer?.files || []);
      if (files.length > 0 && this.onFileDrop) {
        this.onFileDrop(files);
      }
    });
  }

  applyImeInputMode(mode) {
    if (!this.imeInput) return;
    if (typeof this.imeInput.setAttribute === 'function') {
      this.imeInput.setAttribute('inputmode', mode);
    }
    try {
      this.imeInput.inputMode = mode;
    } catch {
      // Ignore read-only stub in tests
    }
  }

  setEnabled(enabled) {
    const nextEnabled = Boolean(enabled);
    if (!nextEnabled) {
      this.releaseAllInputs();
      this.enabled = false;
      this.dismissSoftKeyboard();
      return;
    }
    this.enabled = true;
    if (this.virtualKeyboardDevice) {
      this.applyImeInputMode('none');
    } else {
      this.applyImeInputMode('text');
      this.focusIme();
    }
  }

  /**
   * Passive background focus for desktop hardware CJK IME.
   * On tablets / touch devices (`virtualKeyboardDevice === true`), this intentionally avoids
   * focusing `#imeBridge` unless the user or remote app explicitly requested the soft keyboard,
   * preventing the virtual keyboard from popping up on every tap or toolbar button click.
   */
  focusIme() {
    if (!this.enabled || !this.imeInput) return;
    if (this.virtualKeyboardDevice && !this.softKeyboardOpen) return;
    if (typeof document !== 'undefined' && document.activeElement !== this.imeInput) {
      this.imeInput.focus({ preventScroll: true });
    }
  }

  openSoftKeyboard(androidInputType = 0) {
    if (!this.enabled || !this.imeInput) return false;
    const mode = resolveWebInputMode(androidInputType);
    this.applyImeInputMode(mode);
    this.softKeyboardOpen = true;
    this.imeInput.focus({ preventScroll: true });
    this.onSoftKeyboardStateChange(true);
    return true;
  }

  dismissSoftKeyboard() {
    const wasOpen = this.softKeyboardOpen;
    this.softKeyboardOpen = false;
    if (this.imeInput && this.virtualKeyboardDevice) {
      this.applyImeInputMode('none');
      if (typeof document !== 'undefined' && document.activeElement === this.imeInput) {
        this.imeInput.blur();
      }
    }
    if (wasOpen) {
      this.onSoftKeyboardStateChange(false);
    }
  }

  toggleSoftKeyboard() {
    if (this.softKeyboardOpen) {
      this.dismissSoftKeyboard();
      return false;
    }
    return this.openSoftKeyboard(0);
  }

  positionImeBridge(clientX, clientY) {
    if (!this.imeInput || !this.imeInput.style || typeof window === 'undefined') return;
    const boxW = Number(this.imeInput.offsetWidth) || 220;
    const boxH = Number(this.imeInput.offsetHeight) || 32;
    const { left, top } = clampImeBridgeCoords(
      clientX,
      clientY + 6,
      window.innerWidth,
      window.innerHeight,
      16,
      boxW,
      boxH
    );
    this.imeInput.style.left = `${left}px`;
    this.imeInput.style.top = `${top}px`;
  }

  handleRemoteImeRequest(show, inputType = 0) {
    if (!this.enabled) return;
    if (show) {
      if (this.virtualKeyboardDevice) {
        this.openSoftKeyboard(inputType);
      } else {
        this.focusIme();
      }
    } else if (this.virtualKeyboardDevice) {
      this.dismissSoftKeyboard();
    }
  }

  mapClientPoint(clientX, clientY) {
    const rect = this.canvas.getBoundingClientRect();
    const { width: rw, height: rh } = this.getRemoteSize();
    return mapClientPointToRemote(rect, rw, rh, clientX, clientY);
  }

  detach() {
    this.releaseAllInputs();
    for (const [el, type, fn, opts] of this.boundHandlers) {
      el.removeEventListener(type, fn, opts);
    }
    this.boundHandlers.length = 0;
  }
}
