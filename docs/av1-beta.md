# AV1 experimental casting

AV1 is an explicit receiver preference. The default remains HEVC/H.264. It uses
the existing authenticated OpalCast media connection, frame pool, transport,
Surface and renderer lifecycle. No software codec library is packaged.

## Capability and negotiation

- Android sender: a hardware-accelerated, non-software MediaCodec for
  `video/av01`, Main 8-bit SDR, Surface input.
- Android receiver: shared hardware-only MediaCodec candidates filtered by
  actual stream dimensions, frame rate and Main8 profile at negotiation and
  reconfiguration, with low-latency candidates tried first.
- macOS: VideoToolbox hardware support; the AV1 sequence header builds an
  `av1C` format description for the existing sample renderer. Screenshot decoding
  requires hardware acceleration.
- Windows/Web: WebCodecs with `prefer-hardware` and latency optimization.
  Browser capability probes and preference hints cannot guarantee hardware
  acceleration; AV1 remains opt-in.

The receiver sends HELLO `preferredCodec: "av1"` and
`av1FallbackHevc: true` only when HEVC is an acceptable fallback.
The sender tries AV1, then permitted HEVC, then H.264. AV1 is never selected
for clients that did not request it.

VIDEO_CONFIG codec IDs: H.264=1, HEVC=2, AV1=3. The existing 11-byte header is
unchanged. For AV1 the trailing CSD and video frame bytes use low-overhead
OBUs, not H.264/HEVC Annex-B NAL units. The sender extracts and caches a valid
sequence-header OBU before forwarding AV1 video, including when the first
keyframe provides the only header. Existing keyframe and inline-config flags
are reused. A keyframe request triggers cached configuration replay.

On unrecoverable AV1 decode errors, all clients send REQUEST_IDR with flag
0x01, retry once per second for up to ten seconds and acknowledge a valid
non-AV1 VIDEO_CONFIG. Android bypasses its bounded input queue for this
control message. The sender ignores stale requests for non-AV1 sessions and
reuses the existing per-session media transition to swap the encoder.
On timeout native clients disconnect with recovery available; Web/Windows
reconnects with a session-only HEVC/H.264 override. User preferences are not
overwritten. Sender-side AV1 initialization fallback is latched for the
sink lifetime. Web/Windows monitors outstanding decode work and sustained
queue pressure; hardware preference remains a hint, not a guarantee.
Android records hardware codec names, bounded pending samples and
submit-to-output latency for AV1; Web records the same latency proxy.
These measurements include scheduling and buffering, not just hardware
decode time. macOS sample-buffer rendering does not expose per-frame
hardware decoder timing.
Both Bridge and Web ABR use the HEVC baseline until measured comparisons
justify a separate AV1 curve.

## Verification and rollout

Unit tests cover malformed OBU framing, preference negotiation, raw AV1 samples,
keyframe configuration and fallback. macOS tests use a real Main 8-bit AV1
sample and a hardware-only VideoToolbox screenshot decoder.

Before enabling AV1 automatically, validate 1080p60 and supported higher
resolutions on actual AV1 hardware encoders, Android and Windows receivers,
USB/network transports, display changes, latency and sustained streaming.
Moonlight AV1 and HDR/10-bit are separate follow-up work.
