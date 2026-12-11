//! Bounded byte budget for outbound `FILE_TRANSFER_CHUNK` frames.
//!
//! The daemon's `FileTransferReceiver` only ever acknowledges END (ok) and
//! failure paths — never individual START/DATA chunks — so a per-chunk ack
//! window would stall forever on any file larger than the window: the sender
//! must be able to stream the whole file without intermediate ACKs. That
//! leaves the *unbounded* session command channel as the only place flow
//! control could live, and an unbounded queue plus a lazily read file means a
//! multi-gigabyte upload would balloon process memory.
//!
//! This budget closes the gap: the upload pump reserves a chunk's payload
//! bytes before queuing it and the session worker releases them once the
//! command left the queue (written to the socket, or dropped because the
//! session is not connected). Outstanding unacknowledged-but-unsent bytes are
//! therefore bounded at the budget capacity, while the sender itself never
//! waits for a per-chunk ACK the daemon will not send.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Condvar, Mutex, MutexGuard, PoisonError};

/// Default budget capacity: 32 MiB of outstanding upload payload. Generous
/// for a healthy stream (the worker releases bytes as fast as the socket
/// drains), while keeping a stalled TCP from accumulating more than this.
pub const DEFAULT_FILE_BUDGET_BYTES: usize = 32 * 1024 * 1024;

/// Shared byte-credit pool (capacity + free credits + waiters).
#[derive(Debug)]
pub(crate) struct FileBudget {
    capacity: usize,
    remaining: Mutex<usize>,
    cond: Condvar,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

impl FileBudget {
    pub(crate) fn new(capacity: usize) -> Self {
        Self {
            capacity,
            remaining: Mutex::new(capacity),
            cond: Condvar::new(),
        }
    }

    /// Budget capacity in bytes.
    /// Reserves `bytes` credits, blocking until they are free or `running`
    /// turns `false`. Returns `false` when the session terminated while
    /// waiting (the caller must abort the transfer instead of queueing the
    /// chunk).
    pub(crate) fn acquire(&self, bytes: usize, running: &AtomicBool) -> bool {
        if bytes == 0 {
            return running.load(Ordering::SeqCst);
        }
        // This request can never fit, even if every other command drains.
        if bytes > self.capacity {
            return false;
        }
        let mut remaining = lock(&self.remaining);
        loop {
            if !running.load(Ordering::SeqCst) {
                return false;
            }
            if *remaining >= bytes {
                *remaining -= bytes;
                return true;
            }
            remaining = self
                .cond
                .wait(remaining)
                .unwrap_or_else(PoisonError::into_inner);
        }
    }

    /// Returns `bytes` credits to the pool and wakes one blocked acquirer.
    pub(crate) fn release(&self, bytes: usize) {
        if bytes == 0 {
            return;
        }
        let mut remaining = lock(&self.remaining);
        // Clamp at the capacity so a double-release cannot grow the budget
        // beyond what a caller may have observed as `acquire`-able.
        *remaining = (*remaining + bytes).min(self.capacity);
        drop(remaining);
        self.cond.notify_all();
    }

    /// Wakes every blocked acquirer without returning credits (used when the
    /// session terminates: they re-check `running` and abort).
    pub(crate) fn wake_all(&self) {
        self.cond.notify_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn acquire_then_release_recycles_credits() {
        let budget = FileBudget::new(100);
        let running = AtomicBool::new(true);
        assert!(budget.acquire(60, &running));
        assert!(budget.acquire(40, &running));
        // Pool drained: a further acquire would block.
        {
            let remaining = lock(&budget.remaining);
            assert_eq!(*remaining, 0);
        }
        budget.release(60);
        {
            let remaining = lock(&budget.remaining);
            assert_eq!(*remaining, 60);
        }
        assert!(budget.acquire(60, &running));
    }

    #[test]
    fn acquire_returns_false_when_running_stops() {
        let budget = FileBudget::new(10);
        let running = AtomicBool::new(true);
        assert!(budget.acquire(10, &running));
        running.store(false, Ordering::SeqCst);
        // Drained pool + stopped session: unblock instead of hanging.
        assert!(!budget.acquire(1, &running));
        // Zero-byte acquires just probe liveness.
        assert!(!budget.acquire(0, &running));
    }

    #[test]
    fn zero_byte_acquire_is_free() {
        let budget = FileBudget::new(0);
        let running = AtomicBool::new(true);
        assert!(budget.acquire(0, &running));
    }

    #[test]
    fn request_larger_than_capacity_fails_without_waiting() {
        let budget = FileBudget::new(1024);
        let running = AtomicBool::new(true);
        assert!(!budget.acquire(1025, &running));
        assert!(budget.acquire(1024, &running));
        assert!(!FileBudget::new(0).acquire(1, &running));
    }

    #[test]
    fn release_clamps_at_capacity() {
        let budget = FileBudget::new(50);
        let running = AtomicBool::new(true);
        budget.release(1000);
        assert!(budget.acquire(50, &running));
        {
            let remaining = lock(&budget.remaining);
            assert_eq!(*remaining, 0);
        }
    }

    /// A blocked acquirer is released by `wake_all` once `running` flips:
    /// mirrors the worker-termination path (`mark_finished`).
    #[test]
    fn blocked_acquire_unblocks_on_session_end() {
        let running = std::sync::Arc::new(AtomicBool::new(true));
        let budget = std::sync::Arc::new(FileBudget::new(10));
        budget.acquire(10, &running); // drain the pool

        let flag = std::sync::Arc::new(AtomicBool::new(true));
        let flag_clone = std::sync::Arc::clone(&flag);
        let running_thread = std::sync::Arc::clone(&running);
        let budget_thread = std::sync::Arc::clone(&budget);
        let handle = std::thread::spawn(move || {
            let got = budget_thread.acquire(5, &running_thread);
            flag_clone.store(got, Ordering::SeqCst);
        });
        // Simulate worker shutdown: stop the session, then wake all waiters.
        running.store(false, Ordering::SeqCst);
        budget.wake_all();
        handle.join().expect("join");
        assert!(
            !flag.load(Ordering::SeqCst),
            "acquire must fail after shutdown"
        );
    }
}
