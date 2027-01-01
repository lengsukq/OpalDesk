//! Frame pacing: vblank tick measurement and optional commit-rate cap.

use std::collections::VecDeque;

/// Number of `wl_surface.frame` callback intervals kept for the fps estimate.
const TICK_HISTORY: usize = 16;

/// Frame pacing gate used by the commit loop.
///
/// The commit loop is locked to the compositor's vblank by
/// `wl_surface.frame` callbacks (each tick corresponds to one display
/// refresh). This type does two things:
///
/// 1. measures the observed refresh rate from consecutive tick timestamps,
/// 2. optionally caps the commit rate below the refresh rate (e.g. cap a
///    120 Hz compositor at the stream's 60 fps, or pace the built-in test
///    pattern).
///
/// All timestamps are monotonic milliseconds supplied by the caller so the
/// logic is deterministic and unit-testable.
#[derive(Debug)]
pub struct FramePacer {
    min_interval_ms: Option<f64>,
    last_commit_ms: Option<u64>,
    ticks: VecDeque<u64>,
}

impl FramePacer {
    /// Create a pacer; `max_fps == None` commits on every vblank tick.
    ///
    /// A `max_fps` of `0` is treated as unlimited.
    pub fn new(max_fps: Option<u32>) -> Self {
        let min_interval_ms = max_fps
            .filter(|fps| *fps > 0)
            .map(|fps| 1000.0 / f64::from(fps));
        FramePacer {
            min_interval_ms,
            last_commit_ms: None,
            ticks: VecDeque::with_capacity(TICK_HISTORY),
        }
    }

    /// Record one vblank tick (frame callback arrival) and return the fps
    /// estimate derived from the recent tick history.
    pub fn record_tick(&mut self, now_ms: u64) -> f64 {
        self.ticks.push_back(now_ms);
        while self.ticks.len() > TICK_HISTORY {
            self.ticks.pop_front();
        }
        self.observed_fps()
    }

    /// Whether a commit is allowed at `now_ms` under the configured cap.
    pub fn should_commit(&self, now_ms: u64) -> bool {
        match (self.min_interval_ms, self.last_commit_ms) {
            (None, _) | (_, None) => true,
            (Some(min_interval), Some(last)) => {
                let elapsed = f64::from((now_ms.saturating_sub(last)) as u32);
                elapsed + 0.5 >= min_interval
            }
        }
    }

    /// Record that a commit happened at `now_ms` (call only when committing).
    pub fn record_commit(&mut self, now_ms: u64) {
        self.last_commit_ms = Some(now_ms);
    }

    /// Observed refresh rate estimate (0.0 before two ticks were seen).
    pub fn observed_fps(&self) -> f64 {
        if self.ticks.len() < 2 {
            return 0.0;
        }
        let span = *self.ticks.back().expect("non-empty") - *self.ticks.front().expect("non-empty");
        if span == 0 {
            return 0.0;
        }
        let intervals = (self.ticks.len() - 1) as f64;
        (intervals * 1000.0) / span as f64
    }

    /// Configured commit cap, if any.
    pub fn target_fps(&self) -> Option<u32> {
        self.min_interval_ms
            .map(|interval| (1000.0 / interval).round() as u32)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uncapped_pacer_commits_every_tick() {
        let mut p = FramePacer::new(None);
        assert!(p.should_commit(0));
        p.record_commit(0);
        assert!(p.should_commit(8));
        assert!(p.should_commit(1000));
    }

    #[test]
    fn zero_max_fps_is_unlimited() {
        let mut p = FramePacer::new(Some(0));
        p.record_commit(100);
        assert!(p.should_commit(105));
    }

    #[test]
    fn first_commit_is_immediate_then_capped() {
        let mut p = FramePacer::new(Some(60));
        assert!(p.should_commit(7));
        p.record_commit(7);
        // 16.67 ms minimum interval.
        assert!(!p.should_commit(8));
        assert!(!p.should_commit(23), "23-7=16 < 16.17 threshold");
        assert!(p.should_commit(24), "24-7=17 crosses the 16.67 threshold");
        p.record_commit(24);
        assert!(!p.should_commit(33));
    }

    #[test]
    fn sixty_fps_cap_on_120hz_ticks_alternates() {
        let mut p = FramePacer::new(Some(60));
        let mut commits = 0;
        // 120 Hz ticks: 0, 8, 17, 25, 33, 42, 50, 58, 67...
        let ticks = [0u64, 8, 17, 25, 33, 42, 50, 58, 67, 75, 83, 92, 100];
        for &t in &ticks {
            p.record_tick(t);
            if p.should_commit(t) {
                p.record_commit(t);
                commits += 1;
            }
        }
        assert_eq!(commits, 5, "commits at 0, 17, 42, 67, 100");
    }

    #[test]
    fn observed_fps_matches_tick_rate() {
        let mut p = FramePacer::new(None);
        assert_eq!(p.observed_fps(), 0.0);
        p.record_tick(0);
        assert_eq!(p.observed_fps(), 0.0);
        for t in [10u64, 20, 30, 40] {
            let fps = p.record_tick(t);
            if t == 40 {
                assert!((fps - 100.0).abs() < 0.01, "fps={fps}");
            }
        }
        // History capped at 16 entries keeps the estimate stable.
        for i in 50..200u64 {
            let _ = p.record_tick(i * 10);
        }
        assert!((p.observed_fps() - 100.0).abs() < 0.01);
    }

    #[test]
    fn target_fps_roundtrip() {
        assert_eq!(FramePacer::new(Some(90)).target_fps(), Some(90));
        assert_eq!(FramePacer::new(None).target_fps(), None);
        assert_eq!(FramePacer::new(Some(0)).target_fps(), None);
    }
}
