import test from 'node:test';
import assert from 'node:assert/strict';

import {
  clampImeBridgeCoords,
  domButtonToAndroidMask,
  domButtonsToAndroidMask,
  isAltGraphKeyEvent,
  isImeCompositionOrNonAsciiKey,
  isImeToggleShortcut,
  isModifierDomCode,
  isVirtualKeyboardDevice,
  OpalInputController,
  resolveWebInputMode,
  shouldPreventDefaultForKeyEvent,
} from '../js/input_mapper.js';
import {
  KEY_DOWN,
  KEY_UP,
  MOUSE_BUTTON_DOWN,
  MOUSE_BUTTON_UP,
  TOUCH_CANCEL,
  TOUCH_DOWN,
  TOUCH_POINTER_DOWN,
  TOUCH_POINTER_UP,
  TOUCH_UP,
} from '../js/protocol.js';

test('Modifier codes are recognized so Shift/CapsLock/Ctrl/Alt are never blocked by preventDefault()', () => {
  for (const code of [
    'ShiftLeft', 'ShiftRight', 'ControlLeft', 'ControlRight',
    'AltLeft', 'AltRight', 'MetaLeft', 'MetaRight', 'CapsLock',
  ]) {
    assert.equal(isModifierDomCode(code), true, `expected ${code} to be a modifier`);
    assert.equal(
      shouldPreventDefaultForKeyEvent({ code, key: 'Shift' }, { imeFocused: true, isModifier: true }),
      false
    );
  }
  assert.equal(isModifierDomCode('KeyA'), false);
  assert.equal(isModifierDomCode('Space'), false);
});

test('IME mode-toggle shortcuts are recognized and never swallowed or prevented', () => {
  // Ctrl+Space (macOS/Linux/Windows input source switch)
  const ctrlSpace = { code: 'Space', key: ' ', ctrlKey: true, metaKey: false, altKey: false, shiftKey: false };
  assert.equal(isImeToggleShortcut(ctrlSpace), true);
  assert.equal(shouldPreventDefaultForKeyEvent(ctrlSpace, { imeFocused: true, isModifier: false }), false);

  // Ctrl+Option+Space (macOS next input source)
  const ctrlAltSpace = { code: 'Space', key: ' ', ctrlKey: true, metaKey: false, altKey: true, shiftKey: false };
  assert.equal(isImeToggleShortcut(ctrlAltSpace), true);

  // Win+Space / Cmd+Space
  const metaSpace = { code: 'Space', key: ' ', ctrlKey: false, metaKey: true, altKey: false, shiftKey: false };
  assert.equal(isImeToggleShortcut(metaSpace), true);

  // Ctrl+. (Chinese / English punctuation toggle)
  const ctrlDot = { code: 'Period', key: '.', ctrlKey: true, metaKey: false, altKey: false, shiftKey: false };
  assert.equal(isImeToggleShortcut(ctrlDot), true);
  assert.equal(shouldPreventDefaultForKeyEvent(ctrlDot, { imeFocused: true, isModifier: false }), false);

  // Plain Space and Ctrl+C are NOT IME toggles
  assert.equal(isImeToggleShortcut({ code: 'Space', key: ' ', ctrlKey: false, metaKey: false, altKey: false }), false);
  assert.equal(isImeToggleShortcut({ code: 'KeyC', key: 'c', ctrlKey: true, metaKey: false, altKey: false }), false);
});

test('Composition, Process/229, dead keys, and full-width Chinese punctuation route through IME bridge', () => {
  assert.equal(isImeCompositionOrNonAsciiKey({ isComposing: true, key: 'n', keyCode: 78 }), true);
  assert.equal(isImeCompositionOrNonAsciiKey({ isComposing: false, key: 'Process', keyCode: 229 }), true);
  assert.equal(isImeCompositionOrNonAsciiKey({ isComposing: false, key: 'Dead', keyCode: 229 }), true);
  assert.equal(isImeCompositionOrNonAsciiKey({ isComposing: false, key: '，', code: 'Comma', keyCode: 188 }), true);
  assert.equal(isImeCompositionOrNonAsciiKey({ isComposing: false, key: '。', code: 'Period', keyCode: 190 }), true);
  assert.equal(isImeCompositionOrNonAsciiKey({ isComposing: false, key: '？', code: 'Slash', keyCode: 191 }), true);

  // Plain ASCII is not treated as CJK composition
  assert.equal(isImeCompositionOrNonAsciiKey({ isComposing: false, key: 'a', code: 'KeyA', keyCode: 65 }), false);
  assert.equal(isImeCompositionOrNonAsciiKey({ isComposing: false, key: ',', code: 'Comma', keyCode: 188 }), false);
  assert.equal(isImeCompositionOrNonAsciiKey({ isComposing: false, key: 'Enter', code: 'Enter', keyCode: 13 }), false);
});

test('shouldPreventDefaultForKeyEvent preserves browser IME on printable chars while preventing navigation keys', () => {
  // Single printable char inside focused imeInput -> do NOT preventDefault
  assert.equal(
    shouldPreventDefaultForKeyEvent(
      { code: 'KeyN', key: 'n', ctrlKey: false, metaKey: false, altKey: false },
      { imeFocused: true, isModifier: false }
    ),
    false
  );

  // Navigation / editing / shortcut keys -> DO preventDefault so Tab/Arrows/Backspace/Ctrl+A stay in canvas
  for (const ev of [
    { code: 'Tab', key: 'Tab', ctrlKey: false, metaKey: false, altKey: false },
    { code: 'Backspace', key: 'Backspace', ctrlKey: false, metaKey: false, altKey: false },
    { code: 'ArrowDown', key: 'ArrowDown', ctrlKey: false, metaKey: false, altKey: false },
    { code: 'KeyA', key: 'a', ctrlKey: true, metaKey: false, altKey: false },
  ]) {
    assert.equal(shouldPreventDefaultForKeyEvent(ev, { imeFocused: true, isModifier: false }), true);
  }
});

test('clampImeBridgeCoords keeps IME candidate anchor inside visible viewport bounds', () => {
  assert.deepEqual(clampImeBridgeCoords(450, 320, 1280, 720), { left: 450, top: 320 });
  assert.deepEqual(clampImeBridgeCoords(-20, 5, 1280, 720), { left: 16, top: 16 });
  assert.deepEqual(clampImeBridgeCoords(1400, 900, 1280, 720), { left: 1264, top: 704 });
  assert.deepEqual(clampImeBridgeCoords(1200, 710, 1280, 720, 16, 220, 32), { left: 1044, top: 672 });
});

test('isVirtualKeyboardDevice distinguishes Android/iPadOS tablets from desktop PC browsers', () => {
  // Android tablet Chrome
  assert.equal(
    isVirtualKeyboardDevice({
      userAgent: 'Mozilla/5.0 (Linux; Android 15; Xiaomi Pad 6S Pro) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36',
      platform: 'Linux armv81',
      maxTouchPoints: 10,
      coarsePointer: true,
    }),
    true
  );

  // iPadOS 17+ desktop-class Safari (reports MacIntel + maxTouchPoints=5)
  assert.equal(
    isVirtualKeyboardDevice({
      userAgent: 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 Version/17.4 Safari/605.1.15',
      platform: 'MacIntel',
      maxTouchPoints: 5,
      coarsePointer: true,
    }),
    true
  );

  // Real macOS desktop browser
  assert.equal(
    isVirtualKeyboardDevice({
      userAgent: 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36',
      platform: 'MacIntel',
      maxTouchPoints: 0,
      coarsePointer: false,
    }),
    false
  );

  // Windows touchscreen laptop using fine trackpad/mouse (coarsePointer=false)
  assert.equal(
    isVirtualKeyboardDevice({
      userAgent: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36',
      platform: 'Win32',
      maxTouchPoints: 10,
      coarsePointer: false,
    }),
    false
  );

  // Windows 2-in-1 / tablet-mode PC even with coarsePointer=true must still allow hardware IME
  assert.equal(
    isVirtualKeyboardDevice({
      userAgent: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36',
      platform: 'Win32',
      maxTouchPoints: 10,
      coarsePointer: true,
      anyCoarsePointer: true,
    }),
    false
  );

  // Android / HarmonyOS 10"+ tablet in Chrome "Request Desktop Site" mode (spoofs X11 Linux x86_64
  // even with external mouse/trackpad attached where coarsePointer=false, while maxTouchPoints=5..10)
  assert.equal(
    isVirtualKeyboardDevice({
      userAgent: 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36',
      platform: 'Linux x86_64',
      maxTouchPoints: 10,
      coarsePointer: false,
      anyCoarsePointer: true,
    }),
    true
  );
  assert.equal(
    isVirtualKeyboardDevice({
      userAgent: 'Mozilla/5.0 (Phone; OpenHarmony 5.0) AppleWebKit/537.36 ArkWeb/4.1.6.1',
      platform: 'Linux aarch64',
      maxTouchPoints: 5,
      coarsePointer: true,
    }),
    true
  );
});

test('OpalInputController suppresses passive soft-keyboard popups on tablets until IME_REQUEST or explicit toggle', () => {
  let focusCalls = 0;
  let blurCalls = 0;
  let currentAttrMode = '';
  const kbStates = [];
  const imeStub = {
    value: '',
    inputMode: '',
    style: {},
    setAttribute(k, v) {
      if (k === 'inputmode') currentAttrMode = v;
    },
    focus() {
      focusCalls++;
      globalThis.document = { activeElement: imeStub };
    },
    blur() {
      blurCalls++;
      globalThis.document = { activeElement: null };
    },
    addEventListener() {},
    removeEventListener() {},
  };
  const canvasStub = {
    addEventListener() {},
    removeEventListener() {},
    getBoundingClientRect: () => ({ left: 0, top: 0, width: 1280, height: 800 }),
  };

  globalThis.document = { activeElement: null };
  try {
    const ctrl = new OpalInputController(canvasStub, imeStub, {
      getRemoteSize: () => ({ width: 1920, height: 1080 }),
      onMouse: () => {},
      onTouch: () => {},
      onKey: () => {},
      onText: () => {},
      onSoftKeyboardStateChange: (open) => kbStates.push(open),
      virtualKeyboardDevice: true,
    });

    assert.equal(currentAttrMode, 'none');

    // Enabling session and passive focusIme() calls (canvas taps / toolbar clicks) MUST NOT focus or pop keyboard!
    ctrl.setEnabled(true);
    ctrl.focusIme();
    assert.equal(focusCalls, 0);
    assert.equal(currentAttrMode, 'none');

    // Remote Android EditText sends TYPE_IME_REQUEST(show=true, TYPE_CLASS_NUMBER=2) -> opens numeric keyboard!
    ctrl.handleRemoteImeRequest(true, 0x02);
    assert.equal(focusCalls, 1);
    assert.equal(currentAttrMode, 'numeric');
    assert.equal(ctrl.softKeyboardOpen, true);

    // Remote Android hides IME -> resets inputmode='none' and blurs
    ctrl.handleRemoteImeRequest(false, 0);
    assert.equal(blurCalls, 1);
    assert.equal(currentAttrMode, 'none');
    assert.equal(ctrl.softKeyboardOpen, false);

    // Manual toolbar "键盘" button toggles open and closed cleanly
    assert.equal(ctrl.toggleSoftKeyboard(), true);
    assert.equal(currentAttrMode, 'text');
    assert.equal(focusCalls, 2);
    assert.equal(ctrl.toggleSoftKeyboard(), false);
    assert.equal(currentAttrMode, 'none');
    assert.equal(blurCalls, 2);
    assert.deepEqual(kbStates, [true, false, true, false]);

    // Input type mapping sanity checks
    assert.equal(resolveWebInputMode(0x2002), 'decimal');
    assert.equal(resolveWebInputMode(0x03), 'tel');
    assert.equal(resolveWebInputMode(0x21), 'email');
    assert.equal(resolveWebInputMode(0x11), 'url');
  } finally {
    delete globalThis.document;
  }
});

test('OpalInputController coalesces high-frequency pointermove bursts and flushes before clicks', () => {
  const listeners = new Map();
  const canvasStub = {
    addEventListener(type, fn) { listeners.set(type, fn); },
    removeEventListener(type) { listeners.delete(type); },
    setPointerCapture() {},
    getBoundingClientRect: () => ({ left: 0, top: 0, width: 1920, height: 1080 }),
  };
  const imeStub = {
    value: '',
    inputMode: '',
    style: {},
    setAttribute() {},
    focus() {},
    blur() {},
    addEventListener() {},
    removeEventListener() {},
  };

  let fakeNow = 100;
  let scheduledCb = null;
  let cancelCount = 0;
  const mouseEvents = [];

  globalThis.window = {
    innerWidth: 1920,
    innerHeight: 1080,
    addEventListener() {},
    removeEventListener() {},
  };
  try {
    const ctrl = new OpalInputController(canvasStub, imeStub, {
      getRemoteSize: () => ({ width: 1920, height: 1080 }),
      onMouse: (action, x, y, buttons, actionButton) => {
        mouseEvents.push({ action, x: Math.round(x), y: Math.round(y), buttons, actionButton });
      },
      onTouch: () => {},
      onKey: () => {},
      onText: () => {},
      virtualKeyboardDevice: true,
      now: () => fakeNow,
      scheduleMoveFlush: (cb) => {
        scheduledCb = cb;
        return { id: 1 };
      },
      cancelMoveFlush: () => {
        scheduledCb = null;
        cancelCount += 1;
      },
    });
    ctrl.setPrimaryLeftAsTouch(false);
    ctrl.attach();
    ctrl.setEnabled(true);

    const fire = (type, ev) => listeners.get(type)({ preventDefault() {}, ...ev });

    // First move after idle sends immediately with zero added latency.
    fire('pointermove', { pointerType: 'mouse', pointerId: 1, clientX: 100, clientY: 100, buttons: 0 });
    assert.equal(mouseEvents.length, 1);
    assert.equal(mouseEvents[0].x, 100);

    // Rapid 1000Hz burst within 8ms window coalesces into one scheduled flush carrying the latest coordinate.
    for (let i = 1; i <= 5; i += 1) {
      fakeNow += 1;
      fire('pointermove', { pointerType: 'mouse', pointerId: 1, clientX: 100 + i * 10, clientY: 100, buttons: 0 });
    }
    assert.equal(mouseEvents.length, 1);
    assert.equal(typeof scheduledCb, 'function');

    // Scheduled rAF/timer tick flushes only the latest position (150, 100).
    fakeNow += 8;
    const cb = scheduledCb;
    scheduledCb = null;
    cb();
    assert.equal(mouseEvents.length, 2);
    assert.equal(mouseEvents[1].x, 150);

    // A pointermove followed 1ms later by pointerdown flushes the move BEFORE the click!
    fakeNow += 1;
    fire('pointermove', { pointerType: 'mouse', pointerId: 1, clientX: 300, clientY: 200, buttons: 0 });
    assert.equal(mouseEvents.length, 2);
    fakeNow += 1;
    fire('pointerdown', { pointerType: 'mouse', pointerId: 1, clientX: 300, clientY: 200, button: 0, buttons: 1 });
    assert.equal(mouseEvents.length, 4);
    assert.equal(mouseEvents[2].action, 0); // MOUSE_MOVE_ABS
    assert.equal(mouseEvents[2].x, 300);
    assert.equal(mouseEvents[3].action, 1); // MOUSE_BUTTON_DOWN
    assert.equal(mouseEvents[3].x, 300);
    assert.ok(cancelCount >= 1);

    ctrl.detach();
  } finally {
    delete globalThis.window;
  }
});

test('domButtonToAndroidMask and domButtonsToAndroidMask preserve middle, side, and extended side buttons (5..15)', () => {
  assert.equal(domButtonToAndroidMask(0), 1);
  assert.equal(domButtonToAndroidMask(1), 4);
  assert.equal(domButtonToAndroidMask(2), 2);
  assert.equal(domButtonToAndroidMask(3), 8);
  assert.equal(domButtonToAndroidMask(4), 16);
  assert.equal(domButtonToAndroidMask(5), 32);
  assert.equal(domButtonToAndroidMask(6), 64);
  assert.equal(domButtonToAndroidMask(7), 128);
  assert.equal(domButtonToAndroidMask(15), 1 << 15);
  assert.equal(domButtonToAndroidMask(16), 1);
  assert.equal(domButtonToAndroidMask(-1), 1);

  assert.equal(domButtonsToAndroidMask(1 | 8 | 32), 1 | 8 | 32);
  assert.equal(domButtonsToAndroidMask(4 | 16 | 64), 4 | 16 | 64);
  assert.equal(domButtonsToAndroidMask((1 << 15) | (1 << 16)), 1 << 15);
});

test('OpalInputController prevents browser default for middle/side buttons and forwards extended actionButton masks', () => {
  const listeners = new Map();
  const canvasStub = {
    addEventListener(type, fn) { listeners.set(type, fn); },
    removeEventListener(type) { listeners.delete(type); },
    setPointerCapture() {},
    getBoundingClientRect: () => ({ left: 0, top: 0, width: 1920, height: 1080 }),
  };
  const imeStub = {
    value: '',
    inputMode: '',
    style: {},
    setAttribute() {},
    focus() {},
    blur() {},
    addEventListener() {},
    removeEventListener() {},
  };
  const mouseEvents = [];

  globalThis.window = {
    innerWidth: 1920,
    innerHeight: 1080,
    addEventListener() {},
    removeEventListener() {},
  };
  try {
    const ctrl = new OpalInputController(canvasStub, imeStub, {
      getRemoteSize: () => ({ width: 1920, height: 1080 }),
      onMouse: (action, x, y, buttons, actionButton) => {
        mouseEvents.push({ action, buttons, actionButton });
      },
      onTouch: () => {},
      onKey: () => {},
      onText: () => {},
      virtualKeyboardDevice: true,
    });
    ctrl.attach();
    ctrl.setEnabled(true);

    const dispatch = (type, ev) => {
      let prevented = false;
      const fn = listeners.get(type);
      assert.equal(typeof fn, 'function', `expected listener for ${type}`);
      fn({
        preventDefault() { prevented = true; },
        ...ev,
      });
      return prevented;
    };

    const cases = [
      { button: 1, buttons: 4, expectedMask: 4 },
      { button: 3, buttons: 8, expectedMask: 8 },
      { button: 4, buttons: 16, expectedMask: 16 },
      { button: 5, buttons: 32, expectedMask: 32 },
      { button: 6, buttons: 64, expectedMask: 64 },
    ];

    for (const c of cases) {
      assert.equal(dispatch('mousedown', { button: c.button }), true);
      assert.equal(dispatch('mouseup', { button: c.button }), true);
      assert.equal(dispatch('auxclick', { button: c.button }), true);
      assert.equal(
        dispatch('pointerdown', {
          pointerType: 'mouse', pointerId: 1, clientX: 500, clientY: 400, button: c.button, buttons: c.buttons,
        }),
        true
      );
      assert.equal(
        dispatch('pointerup', {
          pointerType: 'mouse', pointerId: 1, clientX: 500, clientY: 400, button: c.button, buttons: 0,
        }),
        true
      );
    }

    // Left click on mousedown/mouseup should not be intercepted by aux button guard
    assert.equal(dispatch('mousedown', { button: 0 }), false);
    assert.equal(dispatch('mouseup', { button: 0 }), false);

    assert.equal(mouseEvents.length, cases.length * 2);
    cases.forEach((c, idx) => {
      assert.deepEqual(mouseEvents[idx * 2], { action: 1, buttons: c.expectedMask, actionButton: c.expectedMask });
      assert.deepEqual(mouseEvents[idx * 2 + 1], { action: 2, buttons: 0, actionButton: c.expectedMask });
    });

    ctrl.detach();
  } finally {
    delete globalThis.window;
  }
});

function createInputTestHarness({ isInputBlocked = () => false } = {}) {
  const canvasListeners = new Map();
  const imeListeners = new Map();
  const winListeners = new Map();
  const docListeners = new Map();
  const canvasStub = {
    addEventListener(type, fn) { canvasListeners.set(type, fn); },
    removeEventListener(type) { canvasListeners.delete(type); },
    setPointerCapture() {},
    getBoundingClientRect: () => ({ left: 0, top: 0, width: 1920, height: 1080 }),
  };
  const imeStub = {
    id: 'imeBridge',
    tagName: 'TEXTAREA',
    value: '',
    inputMode: '',
    style: {},
    setAttribute() {},
    focus() { globalThis.document.activeElement = imeStub; },
    blur() { globalThis.document.activeElement = null; },
    addEventListener(type, fn) { imeListeners.set(type, fn); },
    removeEventListener(type) { imeListeners.delete(type); },
  };
  globalThis.window = {
    innerWidth: 1920,
    innerHeight: 1080,
    addEventListener(type, fn) { winListeners.set(type, fn); },
    removeEventListener(type) { winListeners.delete(type); },
  };
  globalThis.document = {
    activeElement: imeStub,
    body: { tagName: 'BODY' },
    hidden: false,
    addEventListener(type, fn) { docListeners.set(type, fn); },
    removeEventListener(type) { docListeners.delete(type); },
  };

  let fakeNow = 1000;
  const keys = [];
  const texts = [];
  const mice = [];
  const touches = [];

  const ctrl = new OpalInputController(canvasStub, imeStub, {
    getRemoteSize: () => ({ width: 1920, height: 1080 }),
    onMouse: (action, x, y, buttons, actionButton) => mice.push({ action, x, y, buttons, actionButton }),
    onTouch: (action, idx, pointers) => touches.push({ action, idx, pointers }),
    onKey: (action, code, meta, repeat) => keys.push({ action, code, meta, repeat }),
    onText: (text, commit) => texts.push({ text, commit }),
    isInputBlocked,
    virtualKeyboardDevice: false,
    now: () => fakeNow,
  });
  ctrl.attach();
  ctrl.setEnabled(true);

  return {
    ctrl,
    imeStub,
    keys,
    texts,
    mice,
    touches,
    advanceTime: (ms) => { fakeNow += ms; },
    fireCanvas: (type, ev) => canvasListeners.get(type)({ preventDefault() {}, ...ev }),
    fireIme: (type, ev = {}) => imeListeners.get(type)({ preventDefault() {}, ...ev }),
    fireWin: (type, ev = {}) => winListeners.get(type)({ preventDefault() {}, ...ev }),
    fireDoc: (type, ev = {}) => docListeners.get(type)(ev),
    cleanup() {
      ctrl.detach();
      delete globalThis.window;
      delete globalThis.document;
    },
  };
}

test('CJK composition removes consumed KEY_UP while composing and never swallows subsequent English KEY_UP', () => {
  const h = createInputTestHarness();
  try {
    h.fireIme('compositionstart');
    h.fireWin('keydown', { code: 'KeyN', key: 'Process', keyCode: 229, isComposing: true });
    h.fireWin('keyup', { code: 'KeyN', key: 'n', isComposing: true });
    assert.equal(h.ctrl.imeConsumedCodes.has('KeyN'), false);

    // Even if a Windows IME drops keyup during composition, compositionend clears stale codes
    h.fireWin('keydown', { code: 'KeyI', key: 'Process', keyCode: 229, isComposing: true });
    h.fireIme('compositionend', { data: '你' });
    assert.equal(h.ctrl.imeConsumedCodes.size, 0);
    assert.deepEqual(h.texts, [{ text: '你', commit: true }]);

    // Trailing duplicate input event right after compositionend must NOT double-commit
    h.imeStub.value = '你';
    h.advanceTime(10);
    h.fireIme('input', { inputType: 'insertFromComposition' });
    assert.equal(h.texts.length, 1);

    // Subsequent English KeyN and KeyI send both KEY_DOWN and KEY_UP cleanly
    h.fireWin('keydown', { code: 'KeyN', key: 'n' });
    h.fireWin('keyup', { code: 'KeyN', key: 'n' });
    h.fireWin('keydown', { code: 'KeyI', key: 'i' });
    h.fireWin('keyup', { code: 'KeyI', key: 'i' });
    assert.deepEqual(
      h.keys.map((k) => [k.action, k.code]),
      [[KEY_DOWN, 42], [KEY_UP, 42], [KEY_DOWN, 37], [KEY_UP, 37]]
    );
  } finally {
    h.cleanup();
  }
});

test('releaseAllInputs clears held keys/mouse/touches on blur, visibilitychange, pointercancel & #imeBridge blur', () => {
  const h = createInputTestHarness();
  try {
    // Hold modifier + letter + right mouse button + primary touch, and simulate stuck composition
    h.fireWin('keydown', { code: 'ControlLeft', key: 'Control', ctrlKey: true });
    h.fireWin('keydown', { code: 'KeyW', key: 'w', ctrlKey: true });
    h.fireCanvas('pointerdown', { pointerType: 'mouse', pointerId: 1, clientX: 200, clientY: 200, button: 2, buttons: 2 });
    h.fireCanvas('pointerdown', { pointerType: 'mouse', pointerId: 2, clientX: 300, clientY: 300, button: 0, buttons: 1 });
    h.fireIme('compositionstart');
    assert.equal(h.ctrl.composing, true);

    // Window blur releases everything: non-modifier key before modifier, mouse button, touch cancel, composing reset
    h.fireWin('blur');
    assert.equal(h.ctrl.composing, false);
    assert.deepEqual(
      h.keys.map((k) => [k.action, k.code]),
      [[KEY_DOWN, 113], [KEY_DOWN, 51], [KEY_UP, 51], [KEY_UP, 113]]
    );
    assert.equal(h.mice.some((m) => m.action === MOUSE_BUTTON_UP && m.actionButton === 2), true);
    assert.equal(h.touches.some((t) => t.action === TOUCH_CANCEL), true);

    // pointercancel releases held right mouse button
    h.mice.length = 0;
    h.fireCanvas('pointerdown', { pointerType: 'mouse', pointerId: 1, clientX: 100, clientY: 100, button: 2, buttons: 2 });
    h.fireCanvas('pointercancel', { pointerType: 'mouse', pointerId: 1, clientX: 100, clientY: 100 });
    assert.deepEqual(h.mice.map((m) => m.action), [MOUSE_BUTTON_DOWN, MOUSE_BUTTON_UP]);

    // #imeBridge blur resets stuck composition so keyboard does not deadlock
    h.fireIme('compositionstart');
    assert.equal(h.ctrl.composing, true);
    h.fireIme('blur');
    assert.equal(h.ctrl.composing, false);
  } finally {
    h.cleanup();
  }
});

test('FIFO echo suppression, Ctrl+V modifier release, AltGraph routing, defaultPrevented & modal blocking', () => {
  let modalOpen = false;
  const h = createInputTestHarness({ isInputBlocked: () => modalOpen });
  try {
    // Batched ASCII echoes ("ab") inside #imeBridge are suppressed without duplicating via onText
    h.fireWin('keydown', { code: 'KeyA', key: 'a' });
    h.fireWin('keydown', { code: 'KeyB', key: 'b' });
    h.imeStub.value = 'ab';
    h.fireIme('input');
    assert.equal(h.texts.length, 0);

    // Batched ASCII + CJK punctuation commits only the non-echo punctuation
    h.fireWin('keydown', { code: 'KeyA', key: 'a' });
    h.imeStub.value = 'a，';
    h.fireIme('input');
    assert.deepEqual(h.texts, [{ text: '，', commit: true }]);

    // Ctrl+V inside #imeBridge releases held Ctrl and drops orphaned KeyV KEY_UP
    h.keys.length = 0;
    h.fireWin('keydown', { code: 'ControlLeft', key: 'Control', ctrlKey: true });
    h.fireWin('keydown', { code: 'KeyV', key: 'v', ctrlKey: true });
    h.fireWin('keyup', { code: 'KeyV', key: 'v', ctrlKey: true });
    h.fireWin('keyup', { code: 'ControlLeft', key: 'Control', ctrlKey: false });
    assert.deepEqual(h.keys.map((k) => [k.action, k.code]), [[KEY_DOWN, 113], [KEY_UP, 113]]);

    // Windows AltGraph (@ on European layout) routes through #imeBridge instead of Ctrl+Alt+KeyQ
    h.keys.length = 0;
    h.texts.length = 0;
    const altGrEv = {
      code: 'KeyQ',
      key: '@',
      ctrlKey: true,
      altKey: true,
      getModifierState: (m) => m === 'AltGraph',
    };
    assert.equal(isAltGraphKeyEvent(altGrEv), true);
    assert.equal(shouldPreventDefaultForKeyEvent(altGrEv, { imeFocused: true, isModifier: false }), false);
    h.fireWin('keydown', altGrEv);
    h.imeStub.value = '@';
    h.fireIme('input');
    h.fireWin('keyup', altGrEv);
    assert.equal(h.keys.length, 0);
    assert.deepEqual(h.texts, [{ text: '@', commit: true }]);

    // Local shortcut setting defaultPrevented does NOT leak to Android
    h.fireWin('keydown', { code: 'Escape', key: 'Escape', defaultPrevented: true });
    h.fireWin('keyup', { code: 'Escape', key: 'Escape' });
    assert.equal(h.keys.length, 0);

    // Open modal blocks new keydowns while allowing held key release
    h.fireWin('keydown', { code: 'KeyA', key: 'a' });
    modalOpen = true;
    h.fireWin('keydown', { code: 'KeyB', key: 'b' });
    h.fireWin('keyup', { code: 'KeyA', key: 'a' });
    assert.deepEqual(h.keys.map((k) => [k.action, k.code]), [[KEY_DOWN, 29], [KEY_UP, 29]]);
  } finally {
    h.cleanup();
  }
});

test('Simultaneous multi-touch down and up follow Android MotionEvent action sequencing', () => {
  const h = createInputTestHarness();
  try {
    const f0 = { identifier: 10, clientX: 200, clientY: 200, force: 1 };
    const f1 = { identifier: 11, clientX: 400, clientY: 400, force: 1 };
    h.fireCanvas('touchstart', { touches: [f0, f1], changedTouches: [f0, f1] });
    assert.equal(h.touches.length, 2);
    assert.equal(h.touches[0].action, TOUCH_DOWN);
    assert.equal(h.touches[0].idx, 0);
    assert.equal(h.touches[0].pointers.length, 1);
    assert.equal(h.touches[1].action, TOUCH_POINTER_DOWN);
    assert.equal(h.touches[1].idx, 1);
    assert.equal(h.touches[1].pointers.length, 2);

    h.touches.length = 0;
    h.fireCanvas('touchend', { touches: [], changedTouches: [f0, f1] });
    assert.equal(h.touches.length, 2);
    assert.equal(h.touches[0].action, TOUCH_POINTER_UP);
    assert.equal(h.touches[0].idx, 0);
    assert.equal(h.touches[0].pointers.length, 2);
    assert.equal(h.touches[1].action, TOUCH_UP);
    assert.equal(h.touches[1].idx, 0);
    assert.equal(h.touches[1].pointers.length, 1);
  } finally {
    h.cleanup();
  }
});

test('compositioncancel and pointerdown reset stuck Windows IME composition and keep pill positioned inside viewport', () => {
  const classes = new Set();
  const h = createInputTestHarness();
  try {
    h.imeStub.classList = {
      toggle(name, force) {
        if (force) classes.add(name);
        else classes.delete(name);
      },
    };
    h.imeStub.offsetWidth = 220;
    h.imeStub.offsetHeight = 32;

    h.fireIme('compositionstart');
    h.fireIme('compositionupdate', { data: "ni'hao" });
    assert.equal(h.ctrl.composing, true);
    assert.equal(classes.has('ime-composing'), true);

    h.fireIme('compositioncancel');
    assert.equal(h.ctrl.composing, false);
    assert.equal(classes.has('ime-composing'), false);
    assert.equal(h.imeStub.value, '');

    // Clicking elsewhere during an orphaned composition clears it before re-anchoring
    h.fireIme('compositionstart');
    h.fireIme('compositionupdate', { data: 'ceshi' });
    h.fireCanvas('pointerdown', { pointerType: 'mouse', pointerId: 1, clientX: 1900, clientY: 1070, button: 0, buttons: 1 });
    assert.equal(h.ctrl.composing, false);
    assert.equal(classes.has('ime-composing'), false);
    assert.equal(h.imeStub.style.left, '1684px');
    assert.equal(h.imeStub.style.top, '1032px');
  } finally {
    h.cleanup();
  }
});
