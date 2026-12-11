/**
 * WebCodecs hardware-accelerated low-latency H.264 / HEVC video decoder & <canvas> renderer.
 *
 * Self-healing architecture:
 *  - Detects & applies inline SPS/PPS/VPS updates on IDR keyframes (matching macOS VideoDisplayRenderer).
 *  - Automatically rebuilds closed WebCodecs VideoDecoder instances on error instead of staying black.
 *  - Cascades cleanly through hardware/software & AVCC/Annex-B fallback tiers on Windows D3D11/MF errors.
 *  - Escalates unrecoverable HEVC streams to automatic session-level H.264 fallback.
 */

import {
  annexBToLengthPrefixed,
  buildAnnexBFromParameterSets,
  buildAvcDecoderConfig,
  buildHevcDecoderConfig,
  concatUint8Arrays,
  extractParameterSets,
  parameterSetsEqual,
  splitNalUnits,
} from './annexb.js';
import { FLAG_VIDEO_KEYFRAME, VIDEO_CODEC_H264, VIDEO_CODEC_HEVC, VIDEO_CODEC_AV1 } from './protocol.js';
import { parseAv1Config } from './av1.js';

const MAX_DECODE_QUEUE = 4;
const MAX_TRANSIENT_RETRIES = 2;

const H264_DECODE_TIERS = Object.freeze([
  Object.freeze({ format: 'avcc', hardwareAcceleration: 'prefer-hardware', optimizeForLatency: true, label: 'hw-avcc-ll' }),
  Object.freeze({ format: 'annexb', hardwareAcceleration: 'no-preference', optimizeForLatency: true, label: 'auto-annexb-ll' }),
  Object.freeze({ format: 'avcc', hardwareAcceleration: 'prefer-software', optimizeForLatency: false, label: 'sw-avcc' }),
  Object.freeze({ format: 'annexb', hardwareAcceleration: 'prefer-software', optimizeForLatency: false, label: 'sw-annexb' }),
]);

const HEVC_DECODE_TIERS = Object.freeze([
  Object.freeze({ format: 'avcc', hardwareAcceleration: 'prefer-hardware', optimizeForLatency: true, label: 'hw-hvcc-ll' }),
  Object.freeze({ format: 'annexb', hardwareAcceleration: 'no-preference', optimizeForLatency: true, label: 'auto-annexb-ll' }),
  Object.freeze({ format: 'annexb', hardwareAcceleration: 'no-preference', optimizeForLatency: false, label: 'auto-annexb' }),
]);

export function getDecoderTiers(codecId) {
  if (codecId === VIDEO_CODEC_AV1) return AV1_DECODE_TIERS;
  return codecId === VIDEO_CODEC_HEVC ? HEVC_DECODE_TIERS : H264_DECODE_TIERS;
}

function parameterBytesEqual(a, b) {
  return !!a && !!b && a.length === b.length && a.every((value, i) => value === b[i]);
}

const AV1_DECODE_TIERS = Object.freeze([
  Object.freeze({ format: 'obu', hardwareAcceleration: 'prefer-hardware', optimizeForLatency: true, label: 'av1-hw-obu-ll' }),
]);

export async function probeVideoCodecs(VideoDecoderClass = globalThis.VideoDecoder) {
  if (typeof VideoDecoderClass === 'undefined') {
    return { supported: false, h264: false, h264Hw: false, hevc: false, av1: false };
  }
  const check = async (codec, hardwareAcceleration = 'prefer-hardware') => {
    try {
      const res = await VideoDecoderClass.isConfigSupported({
        codec,
        codedWidth: 1920,
        codedHeight: 1080,
        optimizeForLatency: true,
        hardwareAcceleration,
      });
      return Boolean(res && res.supported);
    } catch {
      return false;
    }
    if (this.codecId === VIDEO_CODEC_AV1) {
      const start = this.av1Pending.get(frame.timestamp);
      if (start !== undefined) {
        // Low-latency stream: hidden/reference-only OBUs need not produce an output.
        for (const ts of this.av1Pending.keys()) {
          if (ts <= frame.timestamp) this.av1Pending.delete(ts);
        }
        const latency = performance.now() - start;
        this.av1DecodeMs = this.av1DecodeMs ? this.av1DecodeMs * 0.9 + latency * 0.1 : latency;
        if (this.av1DecodeMs > Math.max(100, 4000 / this.fps)) {
          if (this.av1SlowSince === null) this.av1SlowSince = performance.now();
          if (performance.now() - this.av1SlowSince >= 3000) {
            frame.close();
            this.handleAllTiersExhausted('Sustained AV1 decode latency');
            return;
          }
        } else if (this.decoder?.decodeQueueSize < MAX_DECODE_QUEUE) {
          this.av1SlowSince = null;
        }
      }
    }
  };
  const h264Hw = (await check('avc1.64002a', 'prefer-hardware')) || (await check('avc1.42e01f', 'prefer-hardware'));
  const h264 = h264Hw || (await check('avc1.64002a', 'no-preference')) || (await check('avc1.42e01f', 'no-preference'));
  const hevc = (await check('hvc1.1.6.L123.90', 'prefer-hardware')) || (await check('hvc1.1.6.L120.90', 'prefer-hardware'));
  const av1 = await check('av01.0.09M.08');
  return { supported: h264 || hevc || av1, h264, h264Hw, hevc, av1 };
}

function isParameterSetComplete(ps, codecId) {
  if (!ps || !ps.sps?.length || !ps.pps?.length) return false;
  return codecId === VIDEO_CODEC_HEVC ? Boolean(ps.vps?.length) : true;
}

function buildConfigForCodec(ps, codecId) {
  return codecId === VIDEO_CODEC_HEVC
    ? buildHevcDecoderConfig(ps.vps, ps.sps, ps.pps)
    : buildAvcDecoderConfig(ps.sps, ps.pps);
}

export class OpalVideoDecoder {
  constructor(
    canvas,
    {
      onResize,
      onRequestIdr,
      onStats,
      onError,
      onLog,
      onCodecFallback,
      VideoDecoderClass,
      EncodedVideoChunkClass,
    } = {}
  ) {
    this.canvas = canvas;
    this.ctx = canvas ? canvas.getContext('2d', { alpha: false, desynchronized: true }) : null;
    this.onResize = onResize || (() => {});
    this.onRequestIdr = onRequestIdr || (() => {});
    this.onStats = onStats || (() => {});
    this.onError = onError || (() => {});
    this.onLog = onLog || (() => {});
    this.onCodecFallback = onCodecFallback || null;
    this.VideoDecoderClass = VideoDecoderClass || globalThis.VideoDecoder;
    this.EncodedVideoChunkClass = EncodedVideoChunkClass || globalThis.EncodedVideoChunk;

    this.decoder = null;
    this.decoderGen = 0;
    this.codecId = VIDEO_CODEC_H264;
    this.width = 0;
    this.height = 0;
    this.fps = 60;
    this.awaitingKeyFrame = true;
    this.pendingFrame = null;
    this.rafId = 0;

    this.lastVideoConfig = null;
    this.currentPs = null;
    this.cachedCsdAnnexB = null;
    this.cfgInfo = null;
    this.tierIndex = 0;
    this.framesDecodedInTier = 0;
    this.transientRetriesInTier = 0;
    this.firstFrameLoggedInTier = false;
    this.hasRenderedFrame = false;
    this.exhausted = false;
    this.hevcFallbackTriggered = false;

    this.framesInWindow = 0;
    this.fpsWindowStart = performance.now();
    this.currentFps = 0;
    this.droppedFrames = 0;
    this.lastIdrReqMs = 0;
    this.av1Pending = new Map();
    this.av1SlowSince = null;
    this.av1DecodeMs = 0;
  }

  getActiveTier() {
    const tiers = getDecoderTiers(this.codecId);
    return tiers[Math.min(this.tierIndex, tiers.length - 1)];
  }

  configure(videoConfig) {
    if (typeof this.VideoDecoderClass === 'undefined') {
      this.onError('当前浏览器不支持 WebCodecs VideoDecoder，请使用最新版 Chrome / Edge / Firefox');
      return false;
    }
    const prevCodecId = this.codecId;
    if (![VIDEO_CODEC_H264, VIDEO_CODEC_HEVC, VIDEO_CODEC_AV1].includes(videoConfig.codec)) {
      this.reset();
      this.onError('Unsupported video codec: ' + videoConfig.codec);
      return false;
    }
    this.codecId = videoConfig.codec;
    this.width = videoConfig.width;
    this.height = videoConfig.height;
    this.fps = videoConfig.fpsX100 > 0 ? videoConfig.fpsX100 / 100 : 60;

    const csdCopy = videoConfig.csdAnnexB instanceof Uint8Array
      ? new Uint8Array(videoConfig.csdAnnexB)
      : new Uint8Array(videoConfig.csdAnnexB || 0);
    if (this.codecId === VIDEO_CODEC_AV1) {
      if (prevCodecId === VIDEO_CODEC_AV1 && this.hevcFallbackTriggered) return false;
      const prior = this.lastVideoConfig;
      if (prevCodecId === VIDEO_CODEC_AV1 && prior &&
          prior.width === videoConfig.width && prior.height === videoConfig.height &&
          prior.fpsX100 === videoConfig.fpsX100 &&
          parameterBytesEqual(csdCopy, prior.csdAnnexB) &&
          this.decoder?.state === 'configured') return true;
      this.closeDecoderQuietly();
      this.lastVideoConfig = { ...videoConfig, csdAnnexB: csdCopy };
      this.currentPs = null;
      this.cfgInfo = parseAv1Config(csdCopy);
      this.cachedCsdAnnexB = this.cfgInfo?.sequence || null;
      this.tierIndex = 0;
      this.exhausted = false;
      this.hevcFallbackTriggered = false;
      this.transientRetriesInTier = 0;
      this.awaitingKeyFrame = true;
      this.onResize(this.width, this.height, this.fps);
      if (!this.cfgInfo) {
        this.requestIdrThrottled(true);
        return true; // sequence header may arrive in-band on the first keyframe
      }
      return this.configureAtCurrentTier('av1_config', true);
    }
    const units = splitNalUnits(csdCopy, this.codecId);
    const ps = extractParameterSets(units, this.codecId);
    const cfgInfo = buildConfigForCodec(ps, this.codecId);

    if (!cfgInfo) {
      this.onLog('W', `Incomplete CSD codec=${this.codecId} ${this.width}x${this.height} csdBytes=${csdCopy.byteLength}`);
      this.onError('收到的视频参数集 (CSD) 不完整，正在请求关键帧重试…');
      this.requestIdrThrottled(true);
      return false;
    }

    if (prevCodecId !== this.codecId) {
      this.tierIndex = 0;
      this.hevcFallbackTriggered = false;
    }
    this.exhausted = false;
    this.transientRetriesInTier = 0;
    this.lastVideoConfig = { ...videoConfig, csdAnnexB: csdCopy };
    this.currentPs = ps;
    this.cachedCsdAnnexB = buildAnnexBFromParameterSets(ps, this.codecId);
    this.cfgInfo = cfgInfo;

    if (!this.hasRenderedFrame && this.canvas && (this.canvas.width !== this.width || this.canvas.height !== this.height)) {
      this.canvas.width = this.width;
      this.canvas.height = this.height;
    }
    this.onResize(this.width, this.height, this.fps);

    return this.configureAtCurrentTier('video_config', false);
  }

  configureAtCurrentTier(reason, forceRecreate) {
    if (!this.cfgInfo || typeof this.VideoDecoderClass === 'undefined') return false;
    const tiers = getDecoderTiers(this.codecId);
    while (this.tierIndex < tiers.length) {
      const tier = tiers[this.tierIndex];
      if (forceRecreate || !this.decoder || this.decoder.state === 'closed') {
        this.closeDecoderQuietly();
        const gen = ++this.decoderGen;
        try {
          this.decoder = new this.VideoDecoderClass({
            output: (frame) => this.handleDecodedFrame(frame, gen),
            error: (err) => this.handleDecoderError(gen, err),
          });
        } catch (err) {
          this.onLog('W', `VideoDecoder ctor failed tier=${tier.label}: ${err?.message || err}`);
          this.tierIndex++;
          forceRecreate = true;
          continue;
        }
      }

      const decoderConfig = {
        codec: this.cfgInfo.codecString,
        codedWidth: this.width,
        codedHeight: this.height,
        optimizeForLatency: tier.optimizeForLatency,
        hardwareAcceleration: tier.hardwareAcceleration,
      };
      if (tier.format === 'avcc') {
        decoderConfig.description = this.cfgInfo.description;
      }

      try {
        this.decoder.configure(decoderConfig);
        this.awaitingKeyFrame = true;
        this.framesDecodedInTier = 0;
        this.firstFrameLoggedInTier = false;
        this.onLog(
          'I',
          `Configured decoder reason=${reason} codec=${this.cfgInfo.codecString} ${this.width}x${this.height}@${Math.round(this.fps)} tier=${tier.label} csd=${this.cachedCsdAnnexB?.byteLength || 0}B`
        );
        return true;
      } catch (err) {
        this.onLog(
          'W',
          `Configure failed codec=${this.cfgInfo.codecString} tier=${tier.label}: ${err?.message || err}`
        );
        this.closeDecoderQuietly();
        this.tierIndex++;
        forceRecreate = true;
      }
    }

    this.handleAllTiersExhausted('配置视频解码器失败');
    return false;
  }

  handleDecoderError(gen, err) {
    if (gen !== this.decoderGen) return;
    const tier = this.getActiveTier();
    const detail = err?.message || String(err || 'Decoding error.');
    const codecLabel = this.cfgInfo?.codecString || String(this.codecId);
    this.onLog(
      'W',
      `Decode error codec=${codecLabel} ${this.width}x${this.height} tier=${tier.label} decoded=${this.framesDecodedInTier}: ${detail}`
    );
    this.awaitingKeyFrame = true;
    this.closeDecoderQuietly();

    if (!this.lastVideoConfig || !this.cfgInfo) {
      this.onError(`视频解码异常: ${detail}`);
      this.requestIdrThrottled(true);
      return;
    }

    if (this.framesDecodedInTier > 0 && this.transientRetriesInTier < MAX_TRANSIENT_RETRIES) {
      this.transientRetriesInTier++;
      this.onLog('I', `Recovering decoder at same tier=${tier.label} retry=${this.transientRetriesInTier}/${MAX_TRANSIENT_RETRIES}`);
      if (this.configureAtCurrentTier('recover', true)) {
        this.requestIdrThrottled(true);
      }
      return;
    }

    const tiers = getDecoderTiers(this.codecId);
    if (this.tierIndex + 1 < tiers.length) {
      const prevLabel = tier.label;
      this.tierIndex++;
      this.transientRetriesInTier = 0;
      const nextLabel = this.getActiveTier().label;
      this.onLog('I', `Fallback decoder tier ${prevLabel} -> ${nextLabel} codec=${codecLabel}`);
      if (this.configureAtCurrentTier('fallback', true)) {
        this.requestIdrThrottled(true);
      }
      return;
    }

    this.handleAllTiersExhausted(detail);
  }

  handleAllTiersExhausted(detail) {
    this.exhausted = true;
    this.closeDecoderQuietly();
    const codecLabel = this.cfgInfo?.codecString || String(this.codecId);
    if ((this.codecId === VIDEO_CODEC_HEVC || this.codecId === VIDEO_CODEC_AV1) && !this.hevcFallbackTriggered && typeof this.onCodecFallback === 'function') {
      this.hevcFallbackTriggered = true;
      this.onLog('W', `${codecLabel} exhausted all decoder tiers: ${detail}; triggering codec fallback`);
      this.onCodecFallback(this.codecId === VIDEO_CODEC_AV1 ? 'hevc' : 'h264', `${codecLabel}: ${detail}`);
      return;
    }
    this.onError(`视频解码异常 (${codecLabel}): ${detail}`);
    this.requestIdrThrottled(true);
  }

  maybeApplyInlineParameterSets(units) {
    const incoming = extractParameterSets(units, this.codecId);
    if (!incoming.vps.length && !incoming.sps.length && !incoming.pps.length) {
      return false;
    }
    const merged = {
      vps: incoming.vps.length ? incoming.vps : (this.currentPs?.vps || []),
      sps: incoming.sps.length ? incoming.sps : (this.currentPs?.sps || []),
      pps: incoming.pps.length ? incoming.pps : (this.currentPs?.pps || []),
    };
    if (!isParameterSetComplete(merged, this.codecId) || parameterSetsEqual(merged, this.currentPs)) {
      return false;
    }
    const nextCfg = buildConfigForCodec(merged, this.codecId);
    if (!nextCfg) return false;

    const copiedPs = {
      vps: merged.vps.map((u) => new Uint8Array(u)),
      sps: merged.sps.map((u) => new Uint8Array(u)),
      pps: merged.pps.map((u) => new Uint8Array(u)),
    };
    this.currentPs = copiedPs;
    this.cachedCsdAnnexB = buildAnnexBFromParameterSets(copiedPs, this.codecId);
    this.cfgInfo = nextCfg;
    if (this.lastVideoConfig) {
      this.lastVideoConfig = { ...this.lastVideoConfig, csdAnnexB: this.cachedCsdAnnexB };
    }
    this.onLog('I', `Updated inline parameter sets codec=${nextCfg.codecString} csd=${this.cachedCsdAnnexB.byteLength}B`);
    return this.configureAtCurrentTier('inline_csd', false);
  }

  decodeFrame(annexB, flags, timestampUs) {
    if (this.codecId === VIDEO_CODEC_AV1) {
      this.decodeAv1Frame(annexB, flags, timestampUs);
      return;
    }
    if (!this.lastVideoConfig || !this.cfgInfo) return;
    if ((!this.decoder || this.decoder.state === 'closed') && !this.exhausted) {
      this.configureAtCurrentTier('lazy_recreate', true);
    }
    if (!this.decoder || this.decoder.state !== 'configured') return;

    const bytes = annexB instanceof Uint8Array ? annexB : new Uint8Array(annexB);
    const units = splitNalUnits(bytes, this.codecId);
    if (!units.length) return;

    const { sample, hasKeySlice, hasInlineParamSets } = annexBToLengthPrefixed(bytes, this.codecId, units);
    if (hasInlineParamSets) {
      this.maybeApplyInlineParameterSets(units);
      if (!this.decoder || this.decoder.state !== 'configured') return;
    }
    if (sample.byteLength === 0) return;

    const isKey = (flags & FLAG_VIDEO_KEYFRAME) !== 0 || hasKeySlice;
    if (this.awaitingKeyFrame && !isKey) {
      this.requestIdrThrottled(false);
      return;
    }

    if (this.decoder.decodeQueueSize >= MAX_DECODE_QUEUE) {
      if (this.av1SlowSince === null) this.av1SlowSince = now;
      if (now - this.av1SlowSince >= 3000) {
        this.handleAllTiersExhausted('Sustained AV1 decoder queue pressure');
        return;
      }
      this.droppedFrames++;
      this.awaitingKeyFrame = true;
      this.requestIdrThrottled(false);
      return;
    }

    const tier = this.getActiveTier();
    let payloadData = sample;
    if (tier.format === 'annexb') {
      payloadData = isKey && !hasInlineParamSets && this.cachedCsdAnnexB?.byteLength
        ? concatUint8Arrays(this.cachedCsdAnnexB, bytes)
        : bytes;
    }

    try {
      const chunk = new this.EncodedVideoChunkClass({
        type: isKey ? 'key' : 'delta',
        timestamp: Number(timestampUs),
        data: payloadData,
      });
      this.decoder.decode(chunk);
      if (isKey) this.awaitingKeyFrame = false;
    } catch (err) {
      this.handleDecoderError(this.decoderGen, err);
    }
  }

  decodeAv1Frame(payload, flags, timestampUs) {
    if (!this.lastVideoConfig || this.exhausted) return;
    const isKey = Boolean(flags & FLAG_VIDEO_KEYFRAME);
    const bytes = payload instanceof Uint8Array ? payload : new Uint8Array(payload);
    if (!bytes.length) return;
    const now = performance.now();
    const oldest = this.av1Pending.values().next().value;
    // Measure submit-to-output latency only while actual frames are outstanding.
    // A static desktop or network idle must not be interpreted as a slow decoder.
    if (oldest !== undefined && now - oldest > 3000) {
      this.handleAllTiersExhausted('AV1 decoder output stalled');
      return;
    }
    let inlineConfig = null;
    if (isKey) {
      const cfg = inlineConfig = parseAv1Config(bytes);
      if (cfg && (!this.cfgInfo || !parameterBytesEqual(cfg.sequence, this.cachedCsdAnnexB))) {
        this.cfgInfo = cfg;
        this.cachedCsdAnnexB = cfg.sequence;
        if (!this.configureAtCurrentTier('av1_inline_config', true)) return;
      }
    }
    if (!this.cfgInfo) {
      if (isKey) this.handleAllTiersExhausted('Missing AV1 sequence header');
      else this.requestIdrThrottled(false);
      return;
    }
    if ((!this.decoder || this.decoder.state === 'closed') && !this.configureAtCurrentTier('av1_recreate', true)) return;
    if (this.awaitingKeyFrame && !isKey) { this.requestIdrThrottled(false); return; }
    if (!isKey && this.decoder.decodeQueueSize >= MAX_DECODE_QUEUE) {
      this.droppedFrames++;
      this.awaitingKeyFrame = true;
      this.requestIdrThrottled(false);
      return;
    }
    const data = isKey && !inlineConfig ? concatUint8Arrays(this.cachedCsdAnnexB, bytes) : bytes;
    try {
      // Bounded diagnostics only for AV1, no per-frame allocation on the existing codecs.
      if (this.av1Pending.size >= 64) {
        this.handleAllTiersExhausted('AV1 decoder output backlog exceeded');
        return;
      }
      this.av1Pending.set(Number(timestampUs), now);
      this.decoder.decode(new this.EncodedVideoChunkClass({ type: isKey ? 'key' : 'delta', timestamp: Number(timestampUs), data }));
      if (isKey) this.awaitingKeyFrame = false;
    } catch (err) { this.handleDecoderError(this.decoderGen, err); }
  }

  handleDecodedFrame(frame, gen) {
    if (gen !== this.decoderGen) {
      frame.close();
      return;
    }
    this.framesDecodedInTier++;
    if (!this.firstFrameLoggedInTier) {
      this.firstFrameLoggedInTier = true;
      const fw = frame.displayWidth || frame.codedWidth || this.width;
      const fh = frame.displayHeight || frame.codedHeight || this.height;
      this.onLog('I', `First frame decoded codec=${this.cfgInfo?.codecString || this.codecId} ${fw}x${fh} tier=${this.getActiveTier().label}`);
    }
    if (this.pendingFrame) {
      this.pendingFrame.close();
    }
    this.pendingFrame = frame;
    if (!this.rafId) {
      if (typeof requestAnimationFrame === 'function') {
        this.rafId = requestAnimationFrame(() => this.renderPending());
      } else {
        this.renderPending();
      }
    }
  }

  renderPending() {
    this.rafId = 0;
    const frame = this.pendingFrame;
    this.pendingFrame = null;
    if (!frame) return;

    try {
      const fw = frame.displayWidth || frame.codedWidth;
      const fh = frame.displayHeight || frame.codedHeight;
      if (this.canvas && fw > 0 && fh > 0 && (this.canvas.width !== fw || this.canvas.height !== fh)) {
        this.canvas.width = fw;
        this.canvas.height = fh;
        this.width = fw;
        this.height = fh;
        this.onResize(fw, fh, this.currentFps);
      }
      if (this.ctx && this.canvas) {
        this.ctx.drawImage(frame, 0, 0, this.canvas.width, this.canvas.height);
        this.hasRenderedFrame = true;
      }
    } finally {
      frame.close();
    }

    this.framesInWindow++;
    const now = performance.now();
    const elapsed = now - this.fpsWindowStart;
    if (elapsed >= 1000) {
      this.currentFps = Math.round((this.framesInWindow * 1000) / elapsed);
      this.framesInWindow = 0;
      this.fpsWindowStart = now;
      this.onStats({
        fps: this.currentFps,
        width: this.width,
        height: this.height,
        queueSize: this.decoder ? this.decoder.decodeQueueSize : 0,
        dropped: this.droppedFrames,
        av1DecodeMs: this.codecId === VIDEO_CODEC_AV1 ? Math.round(this.av1DecodeMs) : null,
      });
    }
  }

  requestIdrThrottled(bypassThrottle = false) {
    const now = performance.now();
    if (bypassThrottle || now - this.lastIdrReqMs >= 1000) {
      this.lastIdrReqMs = now;
      this.onRequestIdr();
    }
  }

  closeDecoderQuietly() {
    this.decoderGen++;
    this.av1Pending.clear();
    this.av1SlowSince = null;
    this.av1DecodeMs = 0;
    if (!this.decoder) return;
    try {
      if (this.decoder.state !== 'closed') this.decoder.close();
    } catch {
      // Ignore teardown errors
    }
    this.decoder = null;
  }

  reset() {
    if (this.rafId && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(this.rafId);
      this.rafId = 0;
    }
    if (this.pendingFrame) {
      this.pendingFrame.close();
      this.pendingFrame = null;
    }
    this.closeDecoderQuietly();
    this.lastVideoConfig = null;
    this.currentPs = null;
    this.cachedCsdAnnexB = null;
    this.cfgInfo = null;
    this.tierIndex = 0;
    this.framesDecodedInTier = 0;
    this.transientRetriesInTier = 0;
    this.firstFrameLoggedInTier = false;
    this.hasRenderedFrame = false;
    this.exhausted = false;
    this.hevcFallbackTriggered = false;
    this.awaitingKeyFrame = true;
    this.framesInWindow = 0;
    this.currentFps = 0;
  }
}
