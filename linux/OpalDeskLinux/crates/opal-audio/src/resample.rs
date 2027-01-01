//! Minimal streaming linear-interpolation resampler.
//!
//! Used by [`crate::sink::CpalAudioSink`] when the negotiated output device
//! cannot natively run at the stream's sample rate (e.g. a hardware ALSA
//! sink locked to 48 kHz receiving a 44.1 kHz OpalCast stream). This is the
//! declared resampling strategy of task split document §5.3.
//!
//! Algorithm: output sample `k` is taken at global input position
//! `p(k) = k * step` with `step = stream_rate / device_rate`, linearly
//! interpolated between the surrounding input frames. The resampler is
//! stateful across calls: the final input frame of one block is carried over
//! and the (possibly negative) fractional position is remapped, so
//! interpolation stays continuous at block boundaries. It operates on
//! interleaved PCM16 frames.

/// Streaming linear-interpolation resampler for interleaved PCM16 audio.
#[derive(Debug)]
pub(crate) struct LinearResampler {
    /// Input frames consumed per output frame (`stream_rate / device_rate`).
    step: f64,
    /// Number of interleaved channels (1..=8).
    channels: usize,
    /// Read position in input frames relative to the current block; in
    /// `[-1.0, step)` between blocks (negative = before the first frame,
    /// i.e. interpolating from the previous block's last frame).
    phase: f64,
    /// Last input frame of the previous block (per-channel interpolation
    /// history), or `None` at stream start.
    prev: Option<Vec<f64>>,
}

impl LinearResampler {
    /// Creates a resampler converting `stream_rate` -> `device_rate`.
    ///
    /// Returns `None` when no conversion is needed (equal rates) or the
    /// channel count is invalid; callers treat that as "pass through".
    pub(crate) fn new(stream_rate: u32, device_rate: u32, channels: u8) -> Option<Self> {
        if device_rate == 0 || stream_rate == 0 || device_rate == stream_rate {
            return None;
        }
        if channels == 0 || channels > 8 {
            return None;
        }
        Some(Self {
            step: f64::from(stream_rate) / f64::from(device_rate),
            channels: usize::from(channels),
            phase: 0.0,
            prev: None,
        })
    }

    /// Resets interpolation history after a discontinuity (e.g. `flush`).
    pub(crate) fn reset(&mut self) {
        self.phase = 0.0;
        self.prev = None;
    }

    /// Resamples `input` (interleaved PCM16) and appends the converted
    /// interleaved samples to `out`.
    ///
    /// Output count is approximately `input_frames * ratio` with ±1 frame
    /// slack; any unprocessed input tail is carried into the next call.
    pub(crate) fn process(&mut self, input: &[i16], out: &mut Vec<i16>) {
        let ch = self.channels;
        if ch == 0 || !input.len().is_multiple_of(ch) {
            return;
        }
        let in_frames = input.len() / ch;
        if in_frames == 0 {
            return;
        }

        let mut pos = self.phase;
        loop {
            // Interpolate between input frames `i0` and `i0 + 1`, where
            // `i0 == -1` means the left sample comes from the previous
            // block's last frame (`prev`).
            let i0 = pos.floor() as isize;
            let right_idx = (i0 + 1) as usize;
            if right_idx >= in_frames {
                break;
            }
            let frac = pos - i0 as f64;
            for c in 0..ch {
                let right = f64::from(input[right_idx * ch + c]);
                let left = if i0 < 0 {
                    match &self.prev {
                        Some(prev) => prev[c],
                        // Stream start without history: hold the first frame.
                        None => right,
                    }
                } else {
                    f64::from(input[i0 as usize * ch + c])
                };
                let mixed = left + (right - left) * frac;
                out.push(clamp_i16(mixed));
            }
            pos += self.step;
        }

        // Carry the pending position into the next block's coordinate space
        // (subtract the full block length) and remember the last frame as
        // interpolation history.
        self.phase = pos - in_frames as f64;
        self.prev = Some(
            input[(in_frames - 1) * ch..]
                .iter()
                .map(|s| f64::from(*s))
                .collect(),
        );
    }
}

/// Rounds and clamps a fractional sample into the PCM16 range.
fn clamp_i16(value: f64) -> i16 {
    let rounded = value.round();
    if rounded < f64::from(i16::MIN) {
        i16::MIN
    } else if rounded > f64::from(i16::MAX) {
        i16::MAX
    } else {
        rounded as i16
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Builds an interleaved block from per-channel frames.
    fn interleaved(frames: &[&[i32]]) -> Vec<i16> {
        frames
            .iter()
            .flat_map(|f| f.iter().map(|v| i16::try_from(*v).unwrap()))
            .collect()
    }

    #[test]
    fn no_resampler_for_matching_rates() {
        assert!(LinearResampler::new(48000, 48000, 2).is_none());
        assert!(LinearResampler::new(44100, 44100, 1).is_none());
        assert!(LinearResampler::new(48000, 0, 2).is_none());
        assert!(LinearResampler::new(0, 48000, 2).is_none());
    }

    #[test]
    fn upsample_two_x_preserves_ramp() {
        let mut r = LinearResampler::new(24000, 48000, 1).expect("2x resampler");

        // Ramp 0, 1000, 2000, 3000: 2x output contains the midpoints.
        let input = interleaved(&[&[0], &[1000], &[2000], &[3000]]);
        let mut out = Vec::new();
        r.process(&input, &mut out);

        assert!(
            out.len() >= 6 && out.len() <= 8,
            "unexpected length {}",
            out.len()
        );
        for w in out.windows(2) {
            assert!(w[1] >= w[0], "ramp not monotonic: {out:?}");
        }
        assert_eq!(out[0], 0, "first output equals the first input frame");
        assert!(out.contains(&500), "expected midpoint 500 in {out:?}");
        assert!(out.contains(&1500), "expected midpoint 1500 in {out:?}");
        assert!(out.contains(&2500), "expected midpoint 2500 in {out:?}");
        let duplicates = out.windows(2).filter(|w| w[0] == w[1]).count();
        assert!(duplicates <= 1, "unexpected duplicate samples in {out:?}");
    }

    #[test]
    fn continuity_across_block_boundaries() {
        let mut r = LinearResampler::new(24000, 48000, 1).expect("2x resampler");
        let mut out = Vec::new();
        // Feed a long ramp in awkward chunk sizes (including 1-frame blocks).
        for v in 0..97i32 {
            let block = interleaved(&[&[v * 137]]);
            r.process(&block, &mut out);
        }
        // The resampled ramp must stay strictly monotonic across every block
        // boundary — this is what the carry-over logic guarantees.
        for w in out.windows(2) {
            assert!(w[1] >= w[0], "discontinuity at {w:?}");
        }
        // Step between consecutive outputs must approximate 137 / 2.
        for w in out.windows(2) {
            let delta = i32::from(w[1]) - i32::from(w[0]);
            assert!((50..=69).contains(&delta), "bad step {delta} in ramp");
        }
        let duplicates = out.windows(2).filter(|w| w[0] == w[1]).count();
        assert_eq!(duplicates, 0, "no duplicates expected for 2x upsampling");
    }

    #[test]
    fn downsample_48k_to_44p1k_keeps_sine() {
        let mut r = LinearResampler::new(48000, 44100, 1).expect("downsample resampler");

        // 1 kHz sine at 48 kHz, 4800 samples (100 ms).
        let input: Vec<i16> = (0..4800)
            .map(|i| {
                let t = f64::from(i) / 48000.0;
                (30000.0 * (2.0 * std::f64::consts::PI * 1000.0 * t).sin()) as i16
            })
            .collect();
        let mut out = Vec::new();
        r.process(&input, &mut out);

        // Output length ~= 4800 * 44100/48000 = 4410 ± 2.
        assert!(
            (4400..=4420).contains(&out.len()),
            "unexpected output length {}",
            out.len()
        );
        // Rising zero crossings of 1 kHz over 100 ms ~= 100 ± 5.
        let rising = out.windows(2).filter(|w| w[0] < 0 && w[1] >= 0).count();
        assert!(
            (95..=105).contains(&rising),
            "unexpected crossings {rising}"
        );
        // Peak survives downsampling (1 kHz is far below the interpolation
        // low-pass corner).
        let peak = out.iter().map(|s| s.unsigned_abs()).max().unwrap();
        assert!(peak > 29000, "peak {peak} lost too much amplitude");
    }

    #[test]
    fn stereo_channels_resample_independently() {
        let mut r = LinearResampler::new(24000, 48000, 2).expect("2x stereo resampler");
        // L = sawtooth ramp, R = constant 1000.
        let mut input = Vec::new();
        for i in 0..8i32 {
            input.push(i16::try_from(i * 500).unwrap());
            input.push(1000i16);
        }
        let mut out = Vec::new();
        r.process(&input, &mut out);

        assert_eq!(out.len() % 2, 0, "interleaved output must stay aligned");
        // `chunks_exact_to_as_chunks` suppressed: the tuple-mapping form
        // keeps this test's frame destructure literal (behavior identical).
        #[allow(clippy::chunks_exact_to_as_chunks)]
        let frames: Vec<(i16, i16)> = out.chunks_exact(2).map(|f| (f[0], f[1])).collect();
        for (_, right) in &frames {
            assert_eq!(*right, 1000, "right channel must be preserved exactly");
        }
        // Left channel non-decreasing across the whole resampled ramp.
        for w in frames.windows(2) {
            assert!(
                w[1].0 >= w[0].0,
                "left ramp not monotonic at {:?}",
                (w[0].0, w[1].0)
            );
        }
    }

    #[test]
    fn reset_clears_interpolation_history() {
        let mut r = LinearResampler::new(24000, 48000, 1).expect("2x resampler");
        let mut out = Vec::new();
        r.process(&interleaved(&[&[100], &[200]]), &mut out);
        assert!(!out.is_empty());
        r.reset();
        let mut out2 = Vec::new();
        r.process(&interleaved(&[&[500], &[600]]), &mut out2);
        assert_eq!(
            out2[0], 500,
            "after reset the stream restarts at the first frame"
        );
    }
}
