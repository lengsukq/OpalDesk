//! Pure latency-report aggregation: percentile statistics over the
//! [`SessionEvent::Latency`] stream collected by `latency-report`.
//!
//! The sample vectors are capped ([`MAX_SAMPLES`]) so a long-running capture
//! can never grow without bound (memory discipline, task §6.0). When the cap
//! is hit, the oldest samples are dropped (keep-newest ring semantics) — the
//! report then describes the most recent window.

use opal_contract::LatencyReport;

/// Maximum collected `LatencyReport` samples (2 s PING interval → ~8 h).
pub const MAX_SAMPLES: usize = 16_000;

/// Percentile summary of one `LatencyReport` field.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Percentiles {
    /// 50th percentile.
    pub p50: f64,
    /// 90th percentile.
    pub p90: f64,
    /// 99th percentile.
    pub p99: f64,
    /// Arithmetic mean.
    pub mean: f64,
    /// Minimum.
    pub min: f64,
    /// Maximum.
    pub max: f64,
}

impl Percentiles {
    /// Computes percentiles over an ascending-sorted sample list.
    ///
    /// Linear interpolation between the closest ranks; empty input yields
    /// all zeros.
    pub fn from_sorted(samples: &[f64]) -> Percentiles {
        if samples.is_empty() {
            return Percentiles {
                p50: 0.0,
                p90: 0.0,
                p99: 0.0,
                mean: 0.0,
                min: 0.0,
                max: 0.0,
            };
        }
        let pick = |pct: f64| -> f64 {
            let index = pct * (samples.len() - 1) as f64;
            let lo = index.floor() as usize;
            let hi = index.ceil() as usize;
            let frac = index - lo as f64;
            samples[lo] + (samples[hi] - samples[lo]) * frac
        };
        let mean = samples.iter().sum::<f64>() / samples.len() as f64;
        Percentiles {
            p50: pick(0.50),
            p90: pick(0.90),
            p99: pick(0.99),
            mean,
            min: samples[0],
            max: samples[samples.len() - 1],
        }
    }
}

/// Rolling collection of latency samples.
#[derive(Debug, Default)]
pub struct LatencyCollector {
    rtt_ms: Vec<f64>,
    net_age_ms: Vec<f64>,
    decode_ms: Vec<f64>,
    commit_ms: Vec<f64>,
    fps: Vec<f64>,
}

impl LatencyCollector {
    /// Records one report.
    pub fn push(&mut self, report: &LatencyReport) {
        for (vec, value) in [
            (&mut self.rtt_ms, report.rtt_ms),
            (&mut self.net_age_ms, report.net_age_ms),
            (&mut self.decode_ms, report.decode_ms),
            (&mut self.commit_ms, report.commit_ms),
            (&mut self.fps, report.fps),
        ] {
            if vec.len() >= MAX_SAMPLES {
                vec.remove(0);
            }
            vec.push(value);
        }
    }

    /// Number of collected samples.
    pub fn len(&self) -> usize {
        self.rtt_ms.len()
    }

    /// Whether nothing has been collected yet.
    pub fn is_empty(&self) -> bool {
        self.rtt_ms.is_empty()
    }

    /// Computes the full percentile summary (sorts internal copies).
    pub fn summarize(&self) -> LatencySummary {
        let sorted = |vec: &[f64]| -> Vec<f64> {
            let mut copy = vec.to_vec();
            copy.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
            copy
        };
        LatencySummary {
            samples: self.rtt_ms.len(),
            rtt: Percentiles::from_sorted(&sorted(&self.rtt_ms)),
            net_age: Percentiles::from_sorted(&sorted(&self.net_age_ms)),
            decode: Percentiles::from_sorted(&sorted(&self.decode_ms)),
            commit: Percentiles::from_sorted(&sorted(&self.commit_ms)),
            fps: Percentiles::from_sorted(&sorted(&self.fps)),
        }
    }
}

/// Full percentile summary of a `latency-report` run.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LatencySummary {
    /// Number of samples.
    pub samples: usize,
    /// PING round-trip time.
    pub rtt: Percentiles,
    /// Frame arrival-offset trend (see the session crate's clock note).
    pub net_age: Percentiles,
    /// Decode duration.
    pub decode: Percentiles,
    /// Commit duration.
    pub commit: Percentiles,
    /// Presentation frame rate.
    pub fps: Percentiles,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn percentiles_interpolate() {
        let mut samples: Vec<f64> = (1..=100).map(|v| v as f64).collect();
        samples.sort_by(|a, b| a.partial_cmp(b).unwrap());
        let p = Percentiles::from_sorted(&samples);
        assert!((p.p50 - 50.5).abs() < 1e-9);
        assert!((p.p90 - 90.1).abs() < 1e-9);
        // 0.99 * 99 = 98.01 -> interpolated between 99.0 and 100.0.
        assert!((p.p99 - 99.01).abs() < 1e-9);
        assert!((p.mean - 50.5).abs() < 1e-9);
        assert_eq!(p.min, 1.0);
        assert_eq!(p.max, 100.0);
    }

    #[test]
    fn percentiles_empty_is_zero() {
        let p = Percentiles::from_sorted(&[]);
        assert_eq!(p.p50, 0.0);
        assert_eq!(p.mean, 0.0);
    }

    #[test]
    fn collector_caps_samples() {
        let mut collector = LatencyCollector::default();
        for _ in 0..(MAX_SAMPLES + 10) {
            collector.push(&LatencyReport {
                rtt_ms: 1.0,
                net_age_ms: 0.0,
                decode_ms: 0.0,
                commit_ms: 0.0,
                fps: 60.0,
            });
        }
        assert_eq!(collector.len(), MAX_SAMPLES);
        let summary = collector.summarize();
        assert!((summary.rtt.mean - 1.0).abs() < 1e-9);
    }

    #[test]
    fn collector_empty_summary() {
        let collector = LatencyCollector::default();
        let summary = collector.summarize();
        assert_eq!(summary.samples, 0);
        assert_eq!(summary.fps.p50, 0.0);
    }
}
