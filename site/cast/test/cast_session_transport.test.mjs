import test from 'node:test';
import assert from 'node:assert/strict';
import { handleAutoCodecFallback, openCastWebSocket, startCastConnection, teardownCastSocket } from '../js/cast_session_transport.js';
import { TYPE_HELLO, SESSION_ROLE_DESKTOP } from '../js/protocol.js';

test('real socket open sends HELLO on all desktop and browser transport paths, preserves codec override, and handles errors', async () => {
  const originals = { document: globalThis.document, window: globalThis.window, WebSocket: globalThis.WebSocket, fetch: globalThis.fetch, VideoDecoder: globalThis.VideoDecoder };
  const elements = new Map();
  globalThis.document = { fullscreenElement: null, getElementById(id) { return elements.get(id) ?? null; } };
  globalThis.window = { devicePixelRatio: 1, innerWidth: 1280, innerHeight: 720 };
  globalThis.fetch = async () => ({ ok: true, json: async () => ({}) });
  class MockSocket {
    static OPEN = 1;
    constructor(url) { this.url = url; this.readyState = 0; }
    addEventListener(type, listener) { if (type === 'close') this.closeListener = listener; }
    close() { this.readyState = 3; this.closeListener?.(); }
    async open() { this.readyState = 1; await this.onopen(); }
  }
  globalThis.WebSocket = MockSocket;
  const setup = (desktop, usb, adbAvailable = true) => {
    elements.clear();
    for (const id of ['castTrustBox', 'connectCastBtn', 'stageView', 'lobbyView', 'approvalOverlay', 'qualityPopover', 'appsPopover']) elements.set(id, {});
    elements.set('castHostInput', { value: '192.168.1.10' });
    elements.set('castPortInput', { value: '19878' });
    elements.set('castFpsSelect', { value: '60' });
    elements.set('castCodecSelect', { value: 'av1' });
    elements.set('castAudioCheck', { checked: true });
    const frames = [], errors = [], logs = [];
    const fingerprint = 'a'.repeat(64);
    const app = {
      sessionRole: SESSION_ROLE_DESKTOP, transportMode: usb ? 'usb' : 'wifi', pingSentMap: new Map(),
      clientId: 'test', explicitCertPin: fingerprint, codecCaps: { hevc: true, av1: true },
      desktop: { enabled: desktop, refreshTrustedDevices: async () => {}, probeCertificate: async () => ({ fingerprint }),
        getTrustedToken: () => '', startTlsWsTunnel: async () => ({ localWsUrl: 'ws://127.0.0.1:23456/ws', verifiedFingerprint: fingerprint }),
        refreshAdbStatus: async () => ({ available: adbAvailable }), scanAdbDevices: async () => [{ serial: 'device-1', state: 'device' }],
        bootstrapAndForwardUsb: async () => ({ localPort: 23457, localWsUrl: 'ws://127.0.0.1:23457/ws' }) },
      input: { setEnabled() {} }, audio: { setMuted(muted) { this.muted = muted; }, reset() {} }, video: { reset() {} },
      mic: { stop() {} }, camera: { stop() {} }, syncMicUi() {}, syncCameraUi() {}, syncBlackoutUi() {}, syncRemoteFullscreenUi() {},
      resolveSelectedBitrateConfig: () => ({ mode: 'auto', bitrateKbps: 0 }), enterStageView() {},
      diagnostics: { log(...args) { logs.push(args); } }, setCastError(message) { errors.push(message); },
      sendOpalFrame(type, flags, payload) { frames.push({ type, flags, hello: JSON.parse(new TextDecoder().decode(payload)) }); return true; },
    };
    return { app, frames, errors, logs };
  };
  try {
    for (const [desktop, usb, adbAvailable] of [[true, false, true], [true, true, true], [true, true, false], [false, false, true], [false, true, true]]) {
      const { app, frames, errors } = setup(desktop, usb, adbAvailable);
      await startCastConnection(app, { codecOverride: 'h264', audioOverride: false });
      assert.ok(app.ws, `socket missing for desktop=${desktop} usb=${usb}: ${errors.join(' | ')}`);
      await app.ws.open();
      assert.equal(frames.length, 1);
      assert.equal(frames[0].type, TYPE_HELLO);
      assert.equal(frames[0].hello.preferredCodec, 'h264');
      assert.equal(frames[0].hello.audioEnabled, false);
      assert.equal(frames[0].hello.transportHint, usb ? 'usb' : 'wifi_tls');
      assert.equal(app.connected, true);
      assert.equal(elements.get('castCodecSelect').value, 'av1');
      teardownCastSocket(app);
      await new Promise(resolve => setImmediate(resolve));
    }
    for (const [supported, hevc, expected] of [[true, true, 'av1'], [false, true, 'hevc'], [false, false, 'h264']]) {
      const { app, frames } = setup(false, true);
      app.codecCaps.hevc = hevc;
      globalThis.VideoDecoder = { isConfigSupported: async () => ({ supported }) };
      await startCastConnection(app);
      await app.ws.open();
      assert.equal(frames[0].hello.preferredCodec, expected);
      teardownCastSocket(app);
      await new Promise(resolve => setImmediate(resolve));
    }
    const { app, errors, logs } = setup(false, true);
    app.sendOpalFrame = () => { throw new Error('test send failure'); };
    await openCastWebSocket(app, 'ws://127.0.0.1:19878/ws', '127.0.0.1', 19878, true, null, 'h264');
    await app.ws.open();
    assert.equal(app.connected, false);
    assert.equal(app.ws, null);
    assert.match(errors.at(-1), /test send failure/);
    assert.ok(logs.some(entry => entry[0] === 'E' && entry[2].includes('HELLO failed')));
  } finally { Object.assign(globalThis, originals); }
});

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
