//! Bounded cross-thread slots connecting the session worker (event pump)
//! with the video decode and audio playback threads.
//!
//! Memory discipline: every buffer here is hard-capped — the video slot holds
//! at most [`DECODE_SLOT_CAPACITY`] encoded frames (Web-parity burst
//! absorber, drop-non-key overflow), the audio queue holds at most
//! `SessionTuning::audio_queue_frames` small AAC frames (drop-oldest), and
//! the latency book holds scalar accumulators only.

use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Condvar, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use opal_contract::{AudioStreamConfig, LatencyReport, VideoStreamConfig, WireFrame};

/// Lock a std mutex, recovering from poisoning (a panicked peer must not
/// wedge the media threads).
fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Bounded queue depth of the video decode slot (Web production parity:
/// `site/cast/js/video_decoder.js MAX_DECODE_QUEUE = 4`). Five-frame total
/// absorption capacity (1 decoding + 4 queued) empirically covers the
/// daemon's worst observed drag burst (4 same-instant frames).
const DECODE_SLOT_CAPACITY: usize = 4;

/// Bounded FIFO mailbox between the event pump and the decode thread.
///
/// Web-parity burst absorber (port of `video_decoder.js` decodeQueue):
/// overflow drops the **newest non-key** frame (a key frame is always
/// admitted and evicts the queued delta frames instead — a key restarts the
/// reference chain so the older deltas are worthless). Every dropped frame
/// sets `awaiting_key` (the "drop = broken reference chain" latch the decode
/// thread honors) and bumps the `dropped` diagnostic counter.
#[derive(Debug)]
pub(crate) struct DecodeSlot {
    state: Mutex<DecodeQueueState>,
    signal: Condvar,
    /// Latch observed by the decode thread: set as soon as any frame is
    /// dropped from a full queue and cleared when the decode thread admits
    /// a key frame (web `awaitingKeyFrame` semantics).
    awaiting_key: AtomicBool,
    /// Total dropped-frame count (diagnostics; monotonically increasing).
    dropped: Mutex<u64>,
}

#[derive(Debug, Default)]
struct DecodeQueueState {
    queue: VecDeque<(WireFrame, bool)>,
}

impl Default for DecodeSlot {
    fn default() -> Self {
        Self {
            state: Mutex::new(DecodeQueueState::default()),
            signal: Condvar::new(),
            awaiting_key: AtomicBool::new(false),
            dropped: Mutex::new(0),
        }
    }
}

impl DecodeSlot {
    /// Pushes one encoded frame; when the queue is full a non-key frame is
    /// dropped (the incoming delta itself) and the awaiting-key latch
    /// latches. A key frame is always admitted: it evicts the queued delta
    /// frames (a key restarts the reference chain, so older deltas are
    /// worthless — per the fix plan §4.4 item 1), and when it overflows the
    /// hard cap the oldest queued entry is evicted to bound memory.
    pub(crate) fn push(&self, frame: WireFrame, is_key: bool) {
        {
            let mut state = lock(&self.state);
            if is_key {
                // Evict queued deltas (keys restart the reference chain);
                // queued keys are kept — a newer key never supersedes an
                // older one's decode path here.
                let evicted_deltas = state.queue.iter().filter(|(_, key)| !*key).count();
                state.queue.retain(|(_, key)| *key);
                if evicted_deltas > 0 {
                    *lock(&self.dropped) += evicted_deltas as u64;
                    self.awaiting_key.store(true, Ordering::SeqCst);
                }
            } else if state.queue.len() >= DECODE_SLOT_CAPACITY {
                // Overflow: drop the incoming delta and latch the broken
                // reference chain (web `decodeQueueSize >= MAX` path).
                *lock(&self.dropped) += 1;
                self.awaiting_key.store(true, Ordering::SeqCst);
                drop(state);
                self.signal.notify_one();
                return;
            }
            if state.queue.len() >= DECODE_SLOT_CAPACITY {
                // A key overflowed the cap (all entries are keys): drop the
                // oldest to keep the queue bounded.
                state.queue.pop_front();
                *lock(&self.dropped) += 1;
            }
            state.queue.push_back((frame, is_key));
        }
        self.signal.notify_one();
    }

    /// Pops one frame (payload + key flag), waiting up to `timeout`.
    pub(crate) fn take(&self, timeout: Duration) -> Option<(WireFrame, bool)> {
        let deadline = Instant::now() + timeout;
        let mut state = lock(&self.state);
        loop {
            if let Some(entry) = state.queue.pop_front() {
                return Some(entry);
            }
            let now = Instant::now();
            if now >= deadline {
                return None;
            }
            let (next, _) = self
                .signal
                .wait_timeout(state, deadline - now)
                .unwrap_or_else(PoisonError::into_inner);
            state = next;
        }
    }

    /// Drops every queued frame and latches `awaiting_key` (a reset/flush
    /// breaks the reference chain just like a drop; matches the web
    /// `reset()` which sets `awaitingKeyFrame = true` unconditionally).
    pub(crate) fn clear(&self) {
        let mut state = lock(&self.state);
        let evicted = state.queue.len();
        state.queue.clear();
        if evicted > 0 {
            *lock(&self.dropped) += evicted as u64;
        }
        self.awaiting_key.store(true, Ordering::SeqCst);
    }

    /// Latch state: `true` while the decode thread must gate delta frames on
    /// the next key frame.
    pub(crate) fn is_awaiting_key(&self) -> bool {
        self.awaiting_key.load(Ordering::SeqCst)
    }

    /// Engages the awaiting-key latch (also used by the decode-error path —
    /// a failed decode leaves the reference chain suspect).
    pub(crate) fn latch(&self) {
        self.awaiting_key.store(true, Ordering::SeqCst);
    }

    /// Clears the latch (called by the decode thread when a key frame is
    /// admitted past the gate).
    pub(crate) fn clear_awaiting_key(&self) {
        self.awaiting_key.store(false, Ordering::SeqCst);
    }

    /// Total dropped-frame count so far (diagnostics; consumed by the slot
    /// tests and intended for the future latency-report hook).
    #[cfg(test)]
    pub(crate) fn dropped_count(&self) -> u64 {
        *lock(&self.dropped)
    }
}

/// Bounded ordered FIFO of raw AAC frames feeding the audio thread.
/// Overflow drops the oldest frame (audio must stay ordered but never grows
/// unbounded when the sink blocks).
#[derive(Debug)]
pub(crate) struct AudioSlot {
    state: Mutex<AudioQueueState>,
    signal: Condvar,
}

#[derive(Debug, Default)]
struct AudioQueueState {
    queue: VecDeque<Vec<u8>>,
    capacity: usize,
    dropped: u64,
}

impl AudioSlot {
    /// Creates the slot with a hard capacity.
    pub(crate) fn new(capacity: usize) -> Self {
        Self {
            state: Mutex::new(AudioQueueState {
                capacity: capacity.max(1),
                ..AudioQueueState::default()
            }),
            signal: Condvar::new(),
        }
    }

    /// Enqueues one AAC frame; when full the oldest frame is dropped.
    pub(crate) fn push(&self, frame: Vec<u8>) {
        {
            let mut state = lock(&self.state);
            if state.queue.len() >= state.capacity {
                state.queue.pop_front();
                state.dropped += 1;
            }
            state.queue.push_back(frame);
        }
        self.signal.notify_one();
    }

    /// Pops the oldest frame, waiting up to `timeout`.
    pub(crate) fn pop(&self, timeout: Duration) -> Option<Vec<u8>> {
        let deadline = Instant::now() + timeout;
        let mut state = lock(&self.state);
        loop {
            if let Some(frame) = state.queue.pop_front() {
                return Some(frame);
            }
            let now = Instant::now();
            if now >= deadline {
                return None;
            }
            let (next, _) = self
                .signal
                .wait_timeout(state, deadline - now)
                .unwrap_or_else(PoisonError::into_inner);
            state = next;
        }
    }

    /// Drops every queued frame (used on degrade and reconnect).
    pub(crate) fn clear(&self) {
        lock(&self.state).queue.clear();
    }
}

/// Generation-tagged configuration mailbox (video or audio).
///
/// The event pump stores each decoded CONFIG payload together with an
/// increasing generation; the consumer thread reconfigures when it observes
/// a new generation.
#[derive(Debug)]
pub(crate) struct ConfigSlot<T> {
    state: Mutex<(u64, Option<T>)>,
}

impl<T: Clone> ConfigSlot<T> {
    /// Creates an empty slot (generation 0).
    pub(crate) fn new() -> Self {
        Self {
            state: Mutex::new((0, None)),
        }
    }

    /// Stores a new configuration and bumps the generation.
    pub(crate) fn set(&self, config: T) -> u64 {
        let mut state = lock(&self.state);
        state.0 += 1;
        state.1 = Some(config);
        state.0
    }

    /// Current generation counter.
    pub(crate) fn generation(&self) -> u64 {
        lock(&self.state).0
    }

    /// Latest configuration (if any).
    pub(crate) fn get(&self) -> Option<T> {
        lock(&self.state).1.clone()
    }
}

/// Video stream configuration mailbox shared with the decode thread.
pub(crate) type VideoConfigSlot = ConfigSlot<VideoStreamConfig>;

/// Audio stream configuration mailbox shared with the audio thread.
pub(crate) type AudioConfigSlot = ConfigSlot<AudioStreamConfig>;

/// Latency accumulators shared by the event pump (RTT, arrival offsets), the
/// decode thread (decode/commit durations, presentation fps) and the
/// [`SessionHandle`](crate::SessionHandle) (last report snapshot).
#[derive(Debug)]
pub(crate) struct LatencyBook {
    inner: Mutex<LatencyInner>,
}

#[derive(Debug, Default)]
struct LatencyInner {
    rtt_ms: f64,
    net_age_ms: f64,
    decode_ms: f64,
    commit_ms: f64,
    fps: f64,
    /// EMA of the per-frame arrival offset in microseconds (clock-domain
    /// normalizer, see the crate docs).
    offset_ema_us: Option<f64>,
    last_present: Option<Instant>,
    last_report: Option<LatencyReport>,
}

/// EMA alpha for the arrival-offset normalizer (1 new sample per 64 frames).
const OFFSET_EMA_ALPHA: f64 = 1.0 / 64.0;
/// EMA alpha for the presentation fps estimate.
const FPS_EMA_ALPHA: f64 = 0.2;

impl LatencyBook {
    /// Creates an empty book.
    pub(crate) fn new() -> Self {
        Self {
            inner: Mutex::new(LatencyInner::default()),
        }
    }

    /// Stores the latest PING round-trip time in milliseconds.
    pub(crate) fn set_rtt_ms(&self, rtt_ms: f64) {
        lock(&self.inner).rtt_ms = rtt_ms;
    }

    /// Records one video-frame arrival (`now_us` and `timestamp_us` share the
    /// session clock domain) and returns the normalized net age in
    /// milliseconds (relative trend, see the crate docs).
    pub(crate) fn note_video_arrival(&self, timestamp_us: u64, now_us: u64) -> f64 {
        let sample_us = now_us as f64 - timestamp_us as f64;
        let mut inner = lock(&self.inner);
        let ema = match inner.offset_ema_us {
            None => sample_us,
            Some(previous) => previous + (sample_us - previous) * OFFSET_EMA_ALPHA,
        };
        inner.offset_ema_us = Some(ema);
        inner.net_age_ms = (sample_us - ema) / 1000.0;
        inner.net_age_ms
    }

    /// Stores the latest decode duration in milliseconds.
    pub(crate) fn set_decode_ms(&self, decode_ms: f64) {
        lock(&self.inner).decode_ms = decode_ms;
    }

    /// Stores the latest presenter-handoff duration in milliseconds.
    pub(crate) fn set_commit_ms(&self, commit_ms: f64) {
        lock(&self.inner).commit_ms = commit_ms;
    }

    /// Records one presentation instant and updates the fps EMA.
    pub(crate) fn note_present(&self, at: Instant) {
        let mut inner = lock(&self.inner);
        if let Some(last) = inner.last_present {
            let interval_s = (at - last).as_secs_f64();
            if interval_s > f64::EPSILON {
                let instant_fps = 1.0 / interval_s;
                inner.fps = if inner.fps <= f64::EPSILON {
                    instant_fps
                } else {
                    inner.fps * (1.0 - FPS_EMA_ALPHA) + instant_fps * FPS_EMA_ALPHA
                };
            }
        }
        inner.last_present = Some(at);
    }

    /// Builds (and snapshots) the latency report for the current PING tick.
    pub(crate) fn build_report(&self) -> LatencyReport {
        let mut inner = lock(&self.inner);
        let report = LatencyReport {
            rtt_ms: inner.rtt_ms,
            net_age_ms: inner.net_age_ms,
            decode_ms: inner.decode_ms,
            commit_ms: inner.commit_ms,
            fps: inner.fps,
        };
        inner.last_report = Some(report.clone());
        report
    }

    /// Last report built by [`Self::build_report`].
    pub(crate) fn last_report(&self) -> Option<LatencyReport> {
        lock(&self.inner).last_report.clone()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use opal_contract::frame_type;

    /// Builds a minimal valid-ish video frame for slot tests (the slot never
    /// inspects the payload).
    fn test_frame(seq: u8) -> WireFrame {
        WireFrame {
            ty: frame_type::VIDEO_FRAME,
            flags: 0,
            timestamp_us: 1000 + u64::from(seq),
            payload: Vec::new().into(),
        }
    }

    /// Pushes `count` non-key frames into a fresh slot; returns the slot.
    fn burst(count: usize) -> DecodeSlot {
        let slot = DecodeSlot::default();
        for seq in 0..count as u8 {
            slot.push(test_frame(seq), false);
        }
        slot
    }

    #[test]
    fn burst_within_capacity_drops_nothing() {
        // 4 same-instant frames (the worst observed daemon drag burst) must
        // all survive the cap-4 queue: 0 dropped, FIFO order preserved.
        let slot = burst(4);
        assert_eq!(slot.dropped_count(), 0, "cap=4 absorbs a 4-burst");
        assert!(!slot.is_awaiting_key(), "no drop must not latch");
        for seq in 0..4u8 {
            let (frame, key) = slot.take(Duration::from_millis(10)).expect("queued");
            assert!(!key);
            assert_eq!(frame.timestamp_us, 1000 + u64::from(seq), "FIFO order");
        }
    }

    #[test]
    fn burst_overflow_drops_non_key_and_latches() {
        // 5-burst: the 5th (a delta) is dropped, the latch engages.
        let slot = burst(5);
        assert_eq!(slot.dropped_count(), 1);
        assert!(slot.is_awaiting_key(), "drop must latch awaiting_key");
        for _ in 0..4 {
            slot.take(Duration::from_millis(10)).expect("queued");
        }
        assert!(slot.take(Duration::from_millis(5)).is_none());
    }

    #[test]
    fn key_frame_admitted_when_full_and_clears_stale_deltas() {
        // Fill with deltas, then deliver a key: the key must NOT be dropped —
        // it evicts the (now worthless) queued deltas instead.
        let slot = burst(4);
        let key = WireFrame {
            ty: frame_type::VIDEO_FRAME,
            flags: opal_contract::flag::VIDEO_KEYFRAME,
            timestamp_us: 9000,
            payload: Vec::new().into(),
        };
        slot.push(key, true);
        assert_eq!(slot.dropped_count(), 4, "4 queued deltas evicted by key");
        assert!(slot.is_awaiting_key(), "queue drops latch the gate");
        let (frame, is_key) = slot.take(Duration::from_millis(10)).expect("key kept");
        assert!(is_key);
        assert_eq!(frame.timestamp_us, 9000);
        assert!(
            slot.take(Duration::from_millis(5)).is_none(),
            "only key left"
        );
    }

    #[test]
    fn key_admission_does_not_latch_when_queue_idle() {
        // A key arriving with an empty queue must not latch (it is the frame
        // that *clears* the gate downstream).
        let slot = DecodeSlot::default();
        let key = WireFrame {
            ty: frame_type::VIDEO_FRAME,
            flags: opal_contract::flag::VIDEO_KEYFRAME,
            timestamp_us: 42,
            payload: Vec::new().into(),
        };
        slot.push(key, true);
        assert_eq!(slot.dropped_count(), 0);
        assert!(
            !slot.is_awaiting_key(),
            "clean key admission latches nothing"
        );
    }

    #[test]
    fn clear_latches_and_counts_pending_frames() {
        let slot = burst(3);
        slot.clear();
        assert_eq!(slot.dropped_count(), 3);
        assert!(slot.is_awaiting_key(), "reset must require a fresh key");
        assert!(slot.take(Duration::from_millis(5)).is_none(), "queue empty");
    }

    #[test]
    fn latch_clear_round_trip() {
        let slot = burst(5);
        assert!(slot.is_awaiting_key());
        assert_eq!(slot.dropped_count(), 1);
        slot.clear_awaiting_key();
        assert!(!slot.is_awaiting_key());
        // Drain, then admit a new frame: the counter keeps its history but
        // a successful admission is not a new drop.
        for _ in 0..4 {
            slot.take(Duration::from_millis(10)).expect("queued");
        }
        slot.push(test_frame(9), false);
        assert_eq!(slot.dropped_count(), 1, "admission is not a drop");
        assert!(slot.take(Duration::from_millis(10)).is_some());
    }
}
