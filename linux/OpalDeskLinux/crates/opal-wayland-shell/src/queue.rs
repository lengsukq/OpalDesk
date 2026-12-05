//! Single-slot "keep only the newest frame" queue shared between the decode
//! thread(s) and the Wayland commit thread.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

use opal_contract::DecodedFrame;

/// Statistics snapshot of a [`LatestFrameSlot`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct FrameQueueStats {
    /// Total number of frames pushed into the slot.
    pub pushes: u64,
    /// Total number of frames that were dropped because a newer frame was
    /// pushed before the shell presented the previous one.
    pub dropped: u64,
    /// Total number of frames handed to a Wayland surface commit.
    pub presented: u64,
    /// Sequence number of the most recent push (`0` when the slot is empty
    /// and nothing was pushed yet).
    pub last_seq: u64,
}

/// Result of [`LatestFrameSlot::push`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PushOutcome {
    /// The frame was stored in the (previously empty) slot.
    Queued {
        /// Sequence number assigned to the queued frame.
        seq: u64,
    },
    /// The frame replaced an older, not yet presented frame.
    Superseded {
        /// Sequence number of the frame that was dropped.
        dropped_seq: u64,
        /// Sequence number assigned to the newly queued frame.
        queued_seq: u64,
    },
}

#[derive(Debug)]
struct SlotItem {
    seq: u64,
    frame: DecodedFrame,
}

/// A mutex-guarded single slot that always keeps the newest decoded frame.
///
/// Semantics (mirrors the macOS client's backlog-drop policy):
///
/// - Producers (decode thread) call [`LatestFrameSlot::push`]; if a frame is
///   already queued, it is replaced and counted as dropped. Old frames are
///   never queued twice.
/// - The consumer (commit thread, driven by `wl_surface.frame` callbacks)
///   calls [`LatestFrameSlot::take`] once per vblank tick and presents
///   whatever is newest at that moment.
///
/// The type is `Send + Sync`: `push`/`present` may run on any thread while
/// the Wayland event loop runs on another.
#[derive(Debug)]
pub struct LatestFrameSlot {
    slot: Mutex<Option<SlotItem>>,
    pushes: AtomicU64,
    dropped: AtomicU64,
    presented: AtomicU64,
}

impl LatestFrameSlot {
    /// Create an empty slot.
    pub fn new() -> Self {
        LatestFrameSlot {
            slot: Mutex::new(None),
            pushes: AtomicU64::new(0),
            dropped: AtomicU64::new(0),
            presented: AtomicU64::new(0),
        }
    }

    /// Push the newest frame, superseding any queued-but-unpresented frame.
    ///
    /// Returns the outcome (and the sequence numbers involved) so callers can
    /// instrument backlog drops.
    pub fn push(&self, frame: DecodedFrame) -> PushOutcome {
        let seq = self.pushes.fetch_add(1, Ordering::Relaxed) + 1;
        let mut slot = self
            .slot
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        match slot.take() {
            Some(old) => {
                self.dropped.fetch_add(1, Ordering::Relaxed);
                *slot = Some(SlotItem { seq, frame });
                PushOutcome::Superseded {
                    dropped_seq: old.seq,
                    queued_seq: seq,
                }
            }
            None => {
                *slot = Some(SlotItem { seq, frame });
                PushOutcome::Queued { seq }
            }
        }
    }

    /// Take the queued frame (if any), leaving the slot empty.
    ///
    /// Called by the commit thread exactly once per `wl_surface.frame`
    /// callback; the newest frame wins.
    pub fn take(&self) -> Option<(u64, DecodedFrame)> {
        let mut slot = self
            .slot
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        slot.take().map(|item| (item.seq, item.frame))
    }

    /// Count one queued frame as handed to a Wayland commit.
    ///
    /// Called by the commit thread after a successful buffer attach.
    pub fn mark_presented(&self) {
        self.presented.fetch_add(1, Ordering::Relaxed);
    }

    /// Snapshot of the current counters.
    pub fn stats(&self) -> FrameQueueStats {
        let last_seq = match &*self
            .slot
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
        {
            Some(item) => item.seq,
            None => 0,
        };
        FrameQueueStats {
            pushes: self.pushes.load(Ordering::Relaxed),
            dropped: self.dropped.load(Ordering::Relaxed),
            presented: self.presented.load(Ordering::Relaxed),
            last_seq,
        }
    }
}

impl Default for LatestFrameSlot {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use opal_contract::ShmFormat;
    use opal_contract::ShmFrame;

    fn shm_frame(seed: u8) -> DecodedFrame {
        DecodedFrame::Shm(ShmFrame {
            data: vec![seed; 64],
            width: 4,
            height: 4,
            stride: 16,
            format: ShmFormat::Argb8888,
        })
    }

    #[test]
    fn empty_take_returns_none() {
        let slot = LatestFrameSlot::new();
        assert!(slot.take().is_none());
        assert_eq!(slot.stats(), FrameQueueStats::default());
    }

    #[test]
    fn push_then_take_preserves_frame() {
        let slot = LatestFrameSlot::new();
        let outcome = slot.push(shm_frame(1));
        assert_eq!(outcome, PushOutcome::Queued { seq: 1 });

        let (seq, frame) = slot.take().expect("frame queued");
        assert_eq!(seq, 1);
        match frame {
            DecodedFrame::Shm(f) => assert_eq!(f.data, vec![1; 64]),
            other => panic!("unexpected frame variant: {other:?}"),
        }
        // Slot drained.
        assert!(slot.take().is_none());
    }

    #[test]
    fn push_supersedes_unpresented_frame() {
        let slot = LatestFrameSlot::new();
        assert_eq!(slot.push(shm_frame(1)), PushOutcome::Queued { seq: 1 });
        assert_eq!(
            slot.push(shm_frame(2)),
            PushOutcome::Superseded {
                dropped_seq: 1,
                queued_seq: 2
            }
        );
        assert_eq!(
            slot.push(shm_frame(3)),
            PushOutcome::Superseded {
                dropped_seq: 2,
                queued_seq: 3
            }
        );

        let (seq, frame) = slot.take().expect("newest frame present");
        assert_eq!(seq, 3);
        match frame {
            DecodedFrame::Shm(f) => assert_eq!(f.data, vec![3; 64]),
            other => panic!("unexpected frame variant: {other:?}"),
        }

        let stats = slot.stats();
        assert_eq!(stats.pushes, 3);
        assert_eq!(stats.dropped, 2);
        assert_eq!(stats.presented, 0);
        // last_seq falls back to 0 once drained.
        assert_eq!(stats.last_seq, 0);
    }

    #[test]
    fn mark_presented_accumulates() {
        let slot = LatestFrameSlot::new();
        slot.push(shm_frame(1));
        slot.take();
        slot.mark_presented();
        slot.take(); // empty
        slot.mark_presented();
        let stats = slot.stats();
        assert_eq!(stats.presented, 2);
    }

    #[test]
    fn concurrent_producers_keep_newest_only() {
        let slot = std::sync::Arc::new(LatestFrameSlot::new());
        std::thread::scope(|scope| {
            for t in 0..8u8 {
                let slot = std::sync::Arc::clone(&slot);
                scope.spawn(move || {
                    for i in 0..100u8 {
                        let _ = slot.push(shm_frame(t.wrapping_mul(100).wrapping_add(i)));
                    }
                });
            }
        });

        let stats = slot.stats();
        assert_eq!(stats.pushes, 800);
        // Every push beyond the first one that survived replaced something:
        // dropped == pushes - (frames still queued, 0 or 1) - (nothing taken).
        assert!(
            stats.dropped == 799 || stats.dropped == 800,
            "dropped={}",
            stats.dropped
        );
        assert!(slot.take().is_some());
        assert!(slot.take().is_none());
    }

    #[test]
    fn take_runs_on_consumer_thread_while_producer_pushes() {
        let slot = std::sync::Arc::new(LatestFrameSlot::new());
        let producer = std::sync::Arc::clone(&slot);
        let handle = std::thread::spawn(move || {
            for _ in 0..50 {
                let _ = producer.push(shm_frame(7));
            }
        });
        // Consumer thread races with the producer.
        let mut taken = 0;
        while !handle.is_finished() {
            if slot.take().is_some() {
                taken += 1;
            }
        }
        handle.join().unwrap();
        while slot.take().is_some() {
            taken += 1;
        }
        assert!((1..=50).contains(&taken), "taken={taken}");
        assert_eq!(slot.stats().pushes, 50);
    }
}
