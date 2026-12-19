//! Resize debounce: only report a configure size after it stopped changing.

/// Debounce state machine for `xdg_toplevel.configure` sizes.
///
/// Interactive resizes deliver a burst of configure events with constantly
/// changing sizes; the session layer must not send a `RESIZE_CONFIG` per
/// event. This debouncer accepts proposals (with a monotonic millisecond
/// clock injected by the caller, so it is fully testable) and reports a size
/// only once it has stayed unchanged for `stable_ms`.
///
/// Rule details:
///
/// - The stability deadline is anchored at the **first** arrival of a given
///   size; re-proposing the same size does not reset the deadline.
/// - A different size resets the anchor.
/// - A stable size is reported exactly once (`ready` consumes it).
#[derive(Debug)]
pub struct ResizeDebouncer {
    stable_ms: u64,
    pending: Option<PendingProposal>,
}

#[derive(Debug)]
struct PendingProposal {
    size: (u32, u32),
    first_seen_ms: u64,
}

impl ResizeDebouncer {
    /// Create a debouncer that reports a size after it stayed unchanged for
    /// `stable_ms` milliseconds. `stable_ms == 0` reports immediately.
    pub fn new(stable_ms: u64) -> Self {
        ResizeDebouncer {
            stable_ms,
            pending: None,
        }
    }

    /// Feed one configure proposal. Sizes of `(0, 0)` (the compositor's
    /// "no opinion" marker) must not be passed here.
    pub fn push(&mut self, width: u32, height: u32, now_ms: u64) {
        let size = (width, height);
        match &mut self.pending {
            Some(p) if p.size == size => {
                // Same size still proposed: keep the original anchor.
            }
            _ => {
                self.pending = Some(PendingProposal {
                    size,
                    first_seen_ms: now_ms,
                });
            }
        }
    }

    /// Poll whether a stable size is ready; the reported proposal is
    /// consumed.
    pub fn ready(&mut self, now_ms: u64) -> Option<(u32, u32)> {
        let stable_ms = self.stable_ms;
        let pending = self.pending.as_ref()?;
        if now_ms.saturating_sub(pending.first_seen_ms) >= stable_ms {
            let size = pending.size;
            self.pending = None;
            Some(size)
        } else {
            None
        }
    }

    /// Takes the pending proposal immediately, ignoring the stability
    /// window (used when a configure handshake is open: the next commit
    /// must match the configured size — see the shell's
    /// `take_geometry_update`).
    pub fn flush(&mut self) -> Option<(u32, u32)> {
        self.pending.take().map(|p| p.size)
    }

    /// Peek the currently pending proposal without consuming it.
    pub fn pending(&self) -> Option<(u32, u32)> {
        self.pending.as_ref().map(|p| p.size)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reports_after_stable_period() {
        let mut d = ResizeDebouncer::new(120);
        d.push(1024, 768, 0);
        assert_eq!(d.pending(), Some((1024, 768)));
        assert_eq!(d.ready(0), None);
        assert_eq!(d.ready(50), None);
        assert_eq!(d.ready(119), None);
        assert_eq!(d.ready(120), Some((1024, 768)));
        // Consumed.
        assert_eq!(d.pending(), None);
        assert_eq!(d.ready(200), None);
    }

    #[test]
    fn identical_proposals_do_not_reset_deadline() {
        let mut d = ResizeDebouncer::new(100);
        d.push(800, 600, 10);
        d.push(800, 600, 60);
        d.push(800, 600, 90);
        assert_eq!(d.ready(109), None);
        assert_eq!(d.ready(110), Some((800, 600)));
    }

    #[test]
    fn size_change_resets_deadline() {
        let mut d = ResizeDebouncer::new(100);
        d.push(800, 600, 0);
        d.push(810, 600, 50);
        d.push(820, 600, 120);
        assert_eq!(d.ready(150), None, "reset at 120 -> ready at 220");
        assert_eq!(d.ready(219), None);
        assert_eq!(d.ready(220), Some((820, 600)));
    }

    #[test]
    fn zero_stable_period_reports_immediately() {
        let mut d = ResizeDebouncer::new(0);
        d.push(100, 200, 1234);
        assert_eq!(d.ready(1234), Some((100, 200)));
    }

    #[test]
    fn reports_each_pending_size_once() {
        let mut d = ResizeDebouncer::new(50);
        d.push(100, 100, 0);
        assert_eq!(d.ready(50), Some((100, 100)));
        d.push(200, 150, 60);
        assert_eq!(d.ready(80), None);
        assert_eq!(d.ready(110), Some((200, 150)));
    }
}
