import test from 'node:test';
import assert from 'node:assert/strict';
import { handleAutoCodecFallback, teardownCastSocket } from '../js/cast_session_transport.js';

test('socket teardown releases held inputs before clearing authentication and closing', () => {
  const events = [];
  const app = {
    authenticated: true, connected: true, pingSentMap: new Map(),
    input: { setEnabled(enabled) { events.push(['input', enabled, app.authenticated]); } },
    ws: { close() { events.push(['close', app.authenticated]); } },
  };
  teardownCastSocket(app);
  assert.deepEqual(events, [['input', false, true], ['close', false]]);
  assert.equal(app.ws, null);
});

test('AV1 downgrade sends a session control request without changing preferences or closing transport', async () => {
  const oldSetTimeout = globalThis.setTimeout;
  const scheduled = [];
  globalThis.setTimeout = fn => { scheduled.push(fn); return 1; };
  try {
    const sent = [];
    const app = {
      connected: true, ws: {}, remoteCodecId: 3, codecCaps: { hevc: true },
      showToast() {}, sendOpalFrame(type, flags) { sent.push([type, flags]); },
      persistCastPrefs() { assert.fail('AV1 preference must be preserved'); },
    };
    handleAutoCodecFallback(app, 'hevc');
    assert.deepEqual(sent, [[0x22, 1]]);
    scheduled.shift()(); // first request lost
    assert.equal(sent.length, 2);
    app.remoteCodecId = 2; // VIDEO_CONFIG acknowledged
    scheduled.shift()();
    assert.equal(sent.length, 2);
    assert.equal(app.hevcFallbackInProgress, false);
  } finally { globalThis.setTimeout = oldSetTimeout; }
});

test('automatic HEVC downgrade keeps current mute instead of lobby audio preference', { timeout: 2000 }, async () => {
  const oldDocument = globalThis.document;
  const oldWebSocket = globalThis.WebSocket;
  const elements = new Map();
  globalThis.document = { fullscreenElement: null, getElementById(id) {
    if (!elements.has(id)) elements.set(id, {});
    return elements.get(id);
  } };
  globalThis.WebSocket = { OPEN: 1 };
  try {
    for (const muted of [true, false]) {
      const events = [];
      let resume;
      const reconnected = new Promise(resolve => { resume = resolve; });
      const app = {
        connected: true, authenticated: true, pingSentMap: new Map(),
        ws: { readyState: 1, close() { events.push('close'); } },
        desktop: { enabled: false },
        input: { setEnabled() { if (app.authenticated) events.push('release'); } },
        audio: { muted, reset() { this.muted = false; } },
        video: { reset() {} }, mic: { stop() {} }, camera: { stop() {} },
        syncMicUi() {}, syncCameraUi() {}, syncBlackoutUi() {}, syncRemoteFullscreenUi() {},
        persistCastPrefs() { assert.fail('Automatic downgrade must not overwrite user settings'); }, showToast() {}, sendOpalFrame() { events.push('disconnect'); },
        startCastConnection(options) { resume(options); },
      };
      elements.set('castAudioCheck', { checked: muted });
      handleAutoCodecFallback(app, 'h264');
      assert.deepEqual(await reconnected, { audioOverride: !muted, codecOverride: 'h264' });
      assert.ok(events.indexOf('release') < events.indexOf('disconnect'));
    }
  } finally {
    globalThis.document = oldDocument;
    globalThis.WebSocket = oldWebSocket;
  }
});
