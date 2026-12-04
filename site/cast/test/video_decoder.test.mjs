import test from 'node:test';
import assert from 'node:assert/strict';

import { OpalVideoDecoder, probeVideoCodecs } from '../js/video_decoder.js';
import { FLAG_VIDEO_KEYFRAME, VIDEO_CODEC_H264, VIDEO_CODEC_HEVC } from '../js/protocol.js';

const H264_CSD = new Uint8Array([
  0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x2a, 0xac, 0xd9,
  0x00, 0x00, 0x01, 0x68, 0xee, 0x3c, 0x80,
]);
const H264_CSD_ALT = new Uint8Array([
  0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x33, 0xac, 0xd9,
  0x00, 0x00, 0x01, 0x68, 0xee, 0x3c, 0x80,
]);
const H264_IDR = new Uint8Array([0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x21]);
const H264_P_FRAME = new Uint8Array([0x00, 0x00, 0x00, 0x01, 0x41, 0x9a, 0x22, 0x11]);

const HEVC_CSD = new Uint8Array([
  0, 0, 0, 1, 0x40, 0x01, 0x0c, 0x01,
  0, 0, 0, 1, 0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00, 0x00, 0x90, 0x00, 0x00, 0x00, 0x00, 0x00, 0x7b, 0xaa,
  0, 0, 0, 1, 0x44, 0x01, 0xc1, 0x72,
]);
const HEVC_IDR = new Uint8Array([0, 0, 0, 1, 0x26, 0x01, 0xaf, 0x09]);

class FakeEncodedVideoChunk {
  constructor(init) {
    this.type = init.type;
    this.timestamp = init.timestamp;
    this.data = new Uint8Array(init.data);
  }
}

function makeFakeDecoderClass({ failWhen, onConstruct } = {}) {
  const created = [];
  class FakeVideoDecoder {
    constructor({ output, error }) {
      this._output = output;
      this._error = error;
      this.state = 'unconfigured';
      this.decodeQueueSize = 0;
      this.configs = [];
      this.decodedChunks = [];
      created.push(this);
      onConstruct?.(this);
    }
    configure(cfg) {
      if (this.state === 'closed') throw new Error('closed');
      this.configs.push(cfg);
      this.state = 'configured';
      this._activeConfig = cfg;
    }
    decode(chunk) {
      if (this.state !== 'configured') throw new Error('not configured');
      this.decodedChunks.push(chunk);
      if (failWhen?.(this._activeConfig, chunk, this)) {
        this.state = 'closed';
        this._error(new Error('Decoding error.'));
        return;
      }
      this._output({
        displayWidth: this._activeConfig.codedWidth,
        displayHeight: this._activeConfig.codedHeight,
        close() {},
      });
    }
    close() {
      this.state = 'closed';
    }
    static async isConfigSupported(cfg) {
      return { supported: cfg.codec.startsWith('avc1') || cfg.codec.startsWith('hvc1') };
    }
  }
  return { FakeVideoDecoder, created };
}

test('OpalVideoDecoder rebuilds and cascades from hw-avcc-ll to auto-annexb-ll on Decoding error without locking black', () => {
  const { FakeVideoDecoder, created } = makeFakeDecoderClass({
    failWhen: (cfg) => cfg.hardwareAcceleration === 'prefer-hardware',
  });
  let idrRequests = 0;
  const decodedLogs = [];
  const errors = [];

  const dec = new OpalVideoDecoder(null, {
    VideoDecoderClass: FakeVideoDecoder,
    EncodedVideoChunkClass: FakeEncodedVideoChunk,
    onRequestIdr: () => { idrRequests++; },
    onLog: (lvl, msg) => decodedLogs.push({ lvl, msg }),
    onError: (msg) => errors.push(msg),
  });

  const ok = dec.configure({
    codec: VIDEO_CODEC_H264,
    width: 1920,
    height: 1080,
    dpi: 220,
    rotation: 0,
    fpsX100: 6000,
    displayMode: 0,
    csdAnnexB: H264_CSD,
  });
  assert.equal(ok, true);
  assert.equal(created.length, 1);
  assert.equal(created[0].configs[0].hardwareAcceleration, 'prefer-hardware');

  // First keyframe triggers hardware D3D11 Decoding error -> closes created[0], rebuilds created[1] in auto-annexb-ll tier
  dec.decodeFrame(H264_IDR, FLAG_VIDEO_KEYFRAME, 1000n);
  assert.equal(created.length, 2);
  assert.equal(created[0].state, 'closed');
  assert.equal(created[1].state, 'configured');
  assert.equal(dec.getActiveTier().label, 'auto-annexb-ll');
  assert.equal(idrRequests, 1);
  assert.equal(errors.length, 0);

  // Subsequent IDR frame arrives -> decodes cleanly with inline Annex-B CSD prepended
  dec.decodeFrame(H264_IDR, FLAG_VIDEO_KEYFRAME, 2000n);
  assert.equal(created[1].decodedChunks.length, 1);
  assert.equal(created[1].decodedChunks[0].type, 'key');
  assert.ok(created[1].decodedChunks[0].data.byteLength > H264_IDR.byteLength);

  // P-frame decodes cleanly afterward
  dec.decodeFrame(H264_P_FRAME, 0, 3000n);
  assert.equal(created[1].decodedChunks.length, 2);
  assert.equal(decodedLogs.some((l) => l.msg.includes('First frame decoded')), true);
});

test('OpalVideoDecoder automatically downgrades HEVC session to H.264 when all HEVC tiers fail', () => {
  const { FakeVideoDecoder } = makeFakeDecoderClass({
    failWhen: () => true,
  });
  const fallbacks = [];
  const errors = [];

  const dec = new OpalVideoDecoder(null, {
    VideoDecoderClass: FakeVideoDecoder,
    EncodedVideoChunkClass: FakeEncodedVideoChunk,
    onCodecFallback: (nextCodec, detail) => fallbacks.push({ nextCodec, detail }),
    onError: (msg) => errors.push(msg),
  });

  dec.configure({
    codec: VIDEO_CODEC_HEVC,
    width: 1920,
    height: 1080,
    dpi: 220,
    rotation: 0,
    fpsX100: 6000,
    displayMode: 0,
    csdAnnexB: HEVC_CSD,
  });

  // 3 HEVC tiers fail sequentially on keyframe delivery
  dec.decodeFrame(HEVC_IDR, FLAG_VIDEO_KEYFRAME, 1000n);
  dec.decodeFrame(HEVC_IDR, FLAG_VIDEO_KEYFRAME, 2000n);
  dec.decodeFrame(HEVC_IDR, FLAG_VIDEO_KEYFRAME, 3000n);

  assert.equal(fallbacks.length, 1);
  assert.equal(fallbacks[0].nextCodec, 'h264');
  assert.equal(errors.length, 0);
});

test('OpalVideoDecoder applies inline SPS/PPS updates inside keyframes before decoding', () => {
  const { FakeVideoDecoder, created } = makeFakeDecoderClass();
  const decodedLogs = [];
  const drawn = [];
  const fakeCanvas = {
    width: 300,
    height: 150,
    getContext() {
      return {
        drawImage(frame, x, y, w, h) {
          drawn.push({ frame, x, y, w, h });
        },
      };
    },
  };
  const dec = new OpalVideoDecoder(fakeCanvas, {
    VideoDecoderClass: FakeVideoDecoder,
    EncodedVideoChunkClass: FakeEncodedVideoChunk,
    onLog: (lvl, msg) => decodedLogs.push({ lvl, msg }),
  });

  dec.configure({
    codec: VIDEO_CODEC_H264,
    width: 1920,
    height: 1080,
    dpi: 220,
    rotation: 0,
    fpsX100: 6000,
    displayMode: 0,
    csdAnnexB: H264_CSD,
  });
  assert.equal(created[0].configs.length, 1);
  assert.equal(created[0].configs[0].codec, 'avc1.64002a');
  assert.equal(fakeCanvas.width, 1920);
  assert.equal(fakeCanvas.height, 1080);

  const inlineIdr = new Uint8Array([...H264_CSD_ALT, ...H264_IDR]);
  dec.decodeFrame(inlineIdr, FLAG_VIDEO_KEYFRAME, 4000n);
  assert.equal(created[0].configs.length, 2);
  assert.equal(created[0].configs[1].codec, 'avc1.640033');
  assert.equal(created[0].decodedChunks.length, 1);
  assert.equal(drawn.length, 1);
  assert.equal(decodedLogs.some((l) => l.msg.includes('First frame decoded')), true);
});

test('OpalVideoDecoder continues decoding and rendering across fullscreen/resize VIDEO_CONFIG reconfigurations', () => {
  const { FakeVideoDecoder, created } = makeFakeDecoderClass();
  const drawn = [];
  const resizeEvents = [];
  const decodedLogs = [];
  const fakeCanvas = {
    width: 300,
    height: 150,
    getContext() {
      return {
        drawImage(frame, x, y, w, h) {
          drawn.push({ w, h, frameW: frame.displayWidth, frameH: frame.displayHeight });
        },
      };
    },
  };

  const dec = new OpalVideoDecoder(fakeCanvas, {
    VideoDecoderClass: FakeVideoDecoder,
    EncodedVideoChunkClass: FakeEncodedVideoChunk,
    onResize: (w, h) => resizeEvents.push({ w, h }),
    onLog: (lvl, msg) => decodedLogs.push({ lvl, msg }),
  });

  // 1. Standard window session
  dec.configure({
    codec: VIDEO_CODEC_HEVC,
    width: 2480,
    height: 1640,
    dpi: 320,
    rotation: 0,
    fpsX100: 12000,
    displayMode: 0,
    csdAnnexB: HEVC_CSD,
  });
  dec.decodeFrame(HEVC_IDR, FLAG_VIDEO_KEYFRAME, 1000n);
  assert.equal(created.length, 1);
  assert.equal(drawn.length, 1);
  assert.deepEqual(drawn[0], { w: 2480, h: 1640, frameW: 2480, frameH: 1640 });

  // 2. Enter fullscreen -> VIDEO_CONFIG changes resolution (existing VideoDecoder reused)
  dec.configure({
    codec: VIDEO_CODEC_HEVC,
    width: 3120,
    height: 2080,
    dpi: 320,
    rotation: 0,
    fpsX100: 12000,
    displayMode: 0,
    csdAnnexB: HEVC_CSD,
  });
  // Existing canvas dimensions stay intact until the first frame of the new size arrives (no black flash)
  assert.equal(fakeCanvas.width, 2480);
  assert.equal(fakeCanvas.height, 1640);

  dec.decodeFrame(HEVC_IDR, FLAG_VIDEO_KEYFRAME, 2000n);
  assert.equal(created.length, 1);
  assert.equal(drawn.length, 2);
  assert.deepEqual(drawn[1], { w: 3120, h: 2080, frameW: 3120, frameH: 2080 });
  assert.equal(fakeCanvas.width, 3120);
  assert.equal(fakeCanvas.height, 2080);

  // 3. Exit fullscreen back to standard window -> frames still decode and render
  dec.configure({
    codec: VIDEO_CODEC_HEVC,
    width: 2480,
    height: 1640,
    dpi: 320,
    rotation: 0,
    fpsX100: 12000,
    displayMode: 0,
    csdAnnexB: HEVC_CSD,
  });
  dec.decodeFrame(HEVC_IDR, FLAG_VIDEO_KEYFRAME, 3000n);
  assert.equal(drawn.length, 3);
  assert.deepEqual(drawn[2], { w: 2480, h: 1640, frameW: 2480, frameH: 1640 });
  assert.equal(decodedLogs.filter((l) => l.msg.includes('First frame decoded')).length, 3);
  assert.equal(resizeEvents.length >= 3, true);
});

test('OpalVideoDecoder still recovers on decode errors after resize and ignores stale closed instance callbacks', () => {
  let shouldFail = false;
  const { FakeVideoDecoder, created } = makeFakeDecoderClass({
    failWhen: (cfg) => shouldFail && cfg.hardwareAcceleration === 'prefer-hardware',
  });
  const drawn = [];
  const fakeCanvas = {
    width: 300,
    height: 150,
    getContext() {
      return {
        drawImage(frame, x, y, w, h) {
          drawn.push({ w, h });
        },
      };
    },
  };

  const dec = new OpalVideoDecoder(fakeCanvas, {
    VideoDecoderClass: FakeVideoDecoder,
    EncodedVideoChunkClass: FakeEncodedVideoChunk,
  });

  dec.configure({
    codec: VIDEO_CODEC_H264,
    width: 2416,
    height: 1600,
    dpi: 320,
    rotation: 0,
    fpsX100: 6000,
    displayMode: 0,
    csdAnnexB: H264_CSD,
  });
  dec.decodeFrame(H264_IDR, FLAG_VIDEO_KEYFRAME, 1000n);
  assert.equal(drawn.length, 1);

  // Resize in-place, then simulate D3D11 error -> must still trigger recovery because gen stayed valid
  dec.configure({
    codec: VIDEO_CODEC_H264,
    width: 2400,
    height: 1600,
    dpi: 320,
    rotation: 0,
    fpsX100: 6000,
    displayMode: 0,
    csdAnnexB: H264_CSD_ALT,
  });
  shouldFail = true;
  dec.decodeFrame(H264_IDR, FLAG_VIDEO_KEYFRAME, 2000n);
  assert.equal(created.length, 2);
  assert.equal(created[0].state, 'closed');
  assert.equal(created[1].state, 'configured');

  // Stale callback from closed created[0] must still be discarded
  let staleClosed = false;
  created[0]._output({
    displayWidth: 2416,
    displayHeight: 1600,
    close() { staleClosed = true; },
  });
  assert.equal(staleClosed, true);
  assert.equal(drawn.length, 1);

  // Active created[1] recovers cleanly
  shouldFail = false;
  dec.decodeFrame(H264_IDR, FLAG_VIDEO_KEYFRAME, 3000n);
  assert.equal(drawn.length, 2);
  assert.deepEqual(drawn[1], { w: 2400, h: 1600 });
});

test('probeVideoCodecs returns capabilities via injected VideoDecoderClass', async () => {
  const { FakeVideoDecoder } = makeFakeDecoderClass();
  const caps = await probeVideoCodecs(FakeVideoDecoder);
  assert.deepEqual(caps, { supported: true, h264: true, h264Hw: true, hevc: true });
});
