import test from 'node:test';
import assert from 'node:assert/strict';

import {
  bindStageAndGlobalEvents,
  bumpToolbarVisibility,
  syncFullscreenUi,
  toggleFullscreen,
} from '../js/cast_toolbar_ui.js';

function makeFakeElement(id = '') {
  const listeners = new Map();
  const classes = new Set();
  const attrs = new Map();
  const childrenBySelector = new Map();
  return {
    id,
    hidden: false,
    title: '',
    value: '',
    textContent: '',
    dataset: {},
    classList: {
      add(c) { classes.add(c); },
      remove(c) { classes.delete(c); },
      toggle(c, force) {
        if (typeof force === 'boolean') {
          if (force) classes.add(c);
          else classes.delete(c);
          return force;
        }
        if (classes.has(c)) {
          classes.delete(c);
          return false;
        }
        classes.add(c);
        return true;
      },
      contains(c) { return classes.has(c); },
    },
    setAttribute(k, v) { attrs.set(k, String(v)); },
    getAttribute(k) { return attrs.get(k) || null; },
    addEventListener(type, fn, opts) {
      if (!listeners.has(type)) listeners.set(type, []);
      listeners.get(type).push({ fn, capture: Boolean(opts && (opts === true || opts.capture)) });
    },
    dispatch(type, event = {}, capture = false) {
      const ev = {
        type,
        defaultPrevented: false,
        propagationStopped: false,
        preventDefault() { this.defaultPrevented = true; },
        stopPropagation() { this.propagationStopped = true; },
        stopImmediatePropagation() { this.propagationStopped = true; },
        ...event,
      };
      for (const item of listeners.get(type) || []) {
        if (item.capture === capture) {
          item.fn(ev);
        }
      }
      return ev;
    },
    querySelector(sel) { return childrenBySelector.get(sel) || null; },
    querySelectorAll() { return []; },
    _registerChild(sel, child) { childrenBySelector.set(sel, child); },
    matches() { return false; },
  };
}

function withFakeStageDom(fn) {
  const ids = [
    'cancelConnectBtn', 'tbDisconnectBtn', 'tbBackBtn', 'tbHomeBtn', 'tbExitAppFsBtn',
    'tbBlackoutBtn', 'tbFilesBtn', 'tbDialerBtn', 'tbScreenshotBtn', 'tbRecordBtn',
    'tbInputModeBtn', 'tbKeyboardBtn', 'tbMicBtn', 'tbCameraBtn', 'tbAudioBtn',
    'tbFullscreenBtn', 'tbQualityBtn', 'closeQualityPopBtn', 'applyQualityBtn',
    'hideLocalCursorCheck', 'tbAppsBtn', 'closeAppsPopBtn', 'appSearchInput',
    'toastActionBtn', 'stageRevealHandle', 'stageToolbar', 'canvasWrap',
    'qualityPopover', 'appsPopover', 'stageView', 'dropOverlay',
  ];
  const elements = new Map();
  for (const id of ids) {
    elements.set(id, makeFakeElement(id));
  }
  elements.get('qualityPopover').hidden = true;
  elements.get('appsPopover').hidden = true;
  const enterIcon = makeFakeElement('fs-enter');
  const exitIcon = makeFakeElement('fs-exit');
  const exitLabel = makeFakeElement('fs-label');
  exitIcon.hidden = true;
  exitLabel.hidden = true;
  const fsBtn = elements.get('tbFullscreenBtn');
  fsBtn._registerChild('.tb-icon-fs-enter', enterIcon);
  fsBtn._registerChild('.tb-icon-fs-exit', exitIcon);
  fsBtn._registerChild('.tb-inline-label', exitLabel);

  const prevDoc = globalThis.document;
  const prevWin = globalThis.window;
  const fakeDoc = makeFakeElement('document');
  fakeDoc.fullscreenElement = null;
  fakeDoc.getElementById = (id) => elements.get(id) || null;
  const fakeWin = makeFakeElement('window');

  globalThis.document = fakeDoc;
  globalThis.window = fakeWin;
  return Promise.resolve()
    .then(() => fn({ elements, fakeDoc, fakeWin, fsBtn, enterIcon, exitIcon, exitLabel }))
    .finally(() => {
      globalThis.document = prevDoc;
      globalThis.window = prevWin;
    });
}

test('syncFullscreenUi toggles stage-fullscreen class, exit label pill, and icons', async () => {
  await withFakeStageDom(({ elements, fsBtn, enterIcon, exitIcon, exitLabel }) => {
    const app = { isNativeFullscreen: false };
    syncFullscreenUi(app);
    assert.equal(elements.get('stageView').classList.contains('stage-fullscreen'), false);
    assert.equal(fsBtn.classList.contains('active'), false);
    assert.equal(enterIcon.hidden, false);
    assert.equal(exitIcon.hidden, true);
    assert.equal(exitLabel.hidden, true);

    app.isNativeFullscreen = true;
    syncFullscreenUi(app);
    assert.equal(elements.get('stageView').classList.contains('stage-fullscreen'), true);
    assert.equal(fsBtn.classList.contains('active'), true);
    assert.equal(enterIcon.hidden, true);
    assert.equal(exitIcon.hidden, false);
    assert.equal(exitLabel.hidden, false);
  });
});

test('toggleFullscreen reconciles OS fullscreen state, coalesces live resize, and refocuses IME', async () => {
  await withFakeStageDom(async ({ elements }) => {
    let actualFullscreen = false;
    const setCalls = [];
    let resizeCalls = 0;
    let imeFocusCalls = 0;
    const toasts = [];

    const app = {
      authenticated: true,
      sessionRole: 'desktop',
      isNativeFullscreen: true, // Stale cached value after OS un-fullscreen
      toolbarFadeTimer: null,
      resizeDebounceTimer: null,
      isStageFullscreen() { return Boolean(this.isNativeFullscreen); },
      showToast(msg) { toasts.push(msg); },
      applyLiveResizeConfig() { resizeCalls++; },
      input: {
        isInputBlocked: () => false,
        focusIme() { imeFocusCalls++; },
      },
      desktop: {
        enabled: true,
        async getCurrentWindowFullscreen() { return actualFullscreen; },
        async setCurrentWindowFullscreen(next) {
          setCalls.push(next);
          actualFullscreen = next;
          return actualFullscreen;
        },
      },
    };

    // Because actualFullscreen is false, toggling should enter fullscreen (next=true) even though cached flag was stale
    await toggleFullscreen(app);
    assert.deepEqual(setCalls, [true]);
    assert.equal(app.isNativeFullscreen, true);
    assert.equal(elements.get('stageView').classList.contains('stage-fullscreen'), true);
    assert.equal(toasts.length, 1);
    assert.equal(imeFocusCalls, 1);
    assert.equal(resizeCalls, 0);

    // Wait for single debounced resize
    await new Promise((r) => setTimeout(r, 290));
    assert.equal(resizeCalls, 1);
    clearTimeout(app.toolbarFadeTimer);
  });
});

test('touch swipe on stageRevealHandle reveals toolbar with click guard and canvas tap dismisses popovers safely', async () => {
  await withFakeStageDom(({ elements }) => {
    let focusImeCalls = 0;
    const app = {
      authenticated: true,
      sessionRole: 'desktop',
      toolbarFadeTimer: null,
      revealHoverTimer: null,
      resizeDebounceTimer: null,
      toolbarTouchGuardUntil: 0,
      isStageFullscreen: () => true,
      showToast() {},
      input: {
        virtualKeyboardDevice: false,
        isInputBlocked: () => false,
        focusIme() { focusImeCalls++; },
      },
      desktop: { enabled: true },
      sendOpalFrame() {},
      renderAppList() {},
    };

    bindStageAndGlobalEvents(app);

    const tb = elements.get('stageToolbar');
    const handle = elements.get('stageRevealHandle');
    tb.classList.add('dimmed');

    // Touch swipe down on reveal handle opens toolbar and guards against immediate center-button click
    handle.dispatch('pointerdown', { pointerType: 'touch', pointerId: 7, clientY: 2 });
    assert.equal(tb.classList.contains('dimmed'), true);
    handle.dispatch('pointermove', { pointerType: 'touch', pointerId: 7, clientY: 16 });
    assert.equal(tb.classList.contains('dimmed'), false);
    const guardEv = tb.dispatch('click', {}, true);
    assert.equal(guardEv.defaultPrevented, true);
    assert.equal(guardEv.propagationStopped, true);
    handle.dispatch('pointerup', { pointerType: 'touch', pointerId: 7, clientY: 18 });

    // Opening quality popover, then tapping canvasWrap dismisses popover & consumes full touch sequence
    const qPop = elements.get('qualityPopover');
    const canvasWrap = elements.get('canvasWrap');
    qPop.hidden = false;

    const pDown = canvasWrap.dispatch('pointerdown', { pointerType: 'touch', pointerId: 9 }, true);
    assert.equal(qPop.hidden, true);
    assert.equal(pDown.defaultPrevented, true);
    assert.equal(pDown.propagationStopped, true);

    const tStart = canvasWrap.dispatch('touchstart', { touches: [{ identifier: 9 }] }, true);
    assert.equal(tStart.defaultPrevented, true);
    assert.equal(tStart.propagationStopped, true);

    const tEnd = canvasWrap.dispatch('touchend', { touches: [] }, true);
    assert.equal(tEnd.defaultPrevented, true);
    assert.equal(tEnd.propagationStopped, true);

    // Subsequent touchstart with popovers closed passes through untouched
    const normalTouch = canvasWrap.dispatch('touchstart', { touches: [{ identifier: 10 }] }, true);
    assert.equal(normalTouch.defaultPrevented, false);
    assert.equal(normalTouch.propagationStopped, false);
    assert.equal(focusImeCalls >= 1, true);

    clearTimeout(app.toolbarFadeTimer);
  });
});

test('bumpToolbarVisibility clears dimmed state cleanly even without CSS matches()', async () => {
  await withFakeStageDom(({ elements }) => {
    const tb = elements.get('stageToolbar');
    delete tb.matches;
    tb.classList.add('dimmed');
    const app = { toolbarFadeTimer: null, isStageFullscreen: () => false };
    bumpToolbarVisibility(app);
    assert.equal(tb.classList.contains('dimmed'), false);
    clearTimeout(app.toolbarFadeTimer);
  });
});
