//! Regression guards for the memory bomb that OOM-killed two agent sessions
//! (2026-11-29, kernel log: `opal_deskextras` killed twice at ~14 GB anon
//! RSS, ~89 GB total_vm with ~60 GB swapped — the 64 GB swap nearly eaten
//! before the OOM kill).
//!
//! Root cause (X3 delivery report §3): `FileSender::poll_chunk` had no
//! terminal guard after the END chunk was emitted, so any caller polling
//! past END with an open window received a fresh END chunk on every poll —
//! an unbounded accumulation loop of many small, never-released
//! allocations, exactly matching the kernel OOM profile. (The
//! `vec![0u8; want]` at the old `file_transfer.rs:406` was bounded by the
//! clamped chunk size and was not the culprit.)
//!
//! This test binary pins the invariants that must never regress:
//!
//! 1. the sender state machine terminates after END (no runaway emission)
//!    and its whole allocation trail stays tiny;
//! 2. an absurd peer-claimed size is rejected WITHOUT any large allocation
//!    (the receiver never pre-allocates from `total_size`);
//! 3. an absurd config chunk size is clamped before any read buffer is
//!    allocated.
//!
//! The global allocator below is a per-thread watchdog: while armed, any
//! single allocation above [`SINGLE_ALLOC_LIMIT`] is REFUSED (turning a
//! would-be machine-killing allocation into a loud allocation failure
//! instead of a 14 GB mmap) and every allocation is counted, so the tests
//! can assert "no large allocation happened" — not merely "no crash".
//! Arming is thread-local, so parallel test threads are unaffected.

use std::alloc::{GlobalAlloc, Layout, System};
use std::cell::Cell;
use std::fs;

use opal_contract::file_flag::{ABORT, DATA, END, START};
use opal_contract::{ControlCommand, FileChunk};
use opal_deskextras::file_transfer::{
    AckOutcome, FileReceiver, FileReceiverConfig, FileSender, ReceiveOutcome, SenderConfig,
    SenderPoll, IN_FLIGHT_UNLIMITED,
};

/// Largest single allocation allowed while the watchdog is armed. Far above
/// any legitimate allocation in the guarded code paths (a few hundred
/// bytes), far below bomb scale.
const SINGLE_ALLOC_LIMIT: usize = 4 * 1024 * 1024;

/// Total allocation budget while armed. The guarded paths must allocate
/// kilobytes, never megabytes.
const TOTAL_ALLOC_BUDGET: u64 = 256 * 1024;

thread_local! {
    static ARMED: Cell<bool> = const { Cell::new(false) };
    static TOTAL: Cell<u64> = const { Cell::new(0) };
}

struct WatchdogAlloc;

impl WatchdogAlloc {
    /// Returns `true` when the allocation must be refused.
    fn account(size: usize) -> bool {
        // try_with: allocations during TLS destruction must pass through
        // untouched (the allocator also runs while tearing down TLS).
        let armed = ARMED.try_with(|a| a.get()).unwrap_or(false);
        if !armed {
            return false;
        }
        if size > SINGLE_ALLOC_LIMIT {
            return true;
        }
        let _ = TOTAL.try_with(|t| t.set(t.get() + size as u64));
        false
    }
}

// The refusal path returns null, which makes the caller abort with a loud
// "memory allocation of N bytes failed" — a deliberate tripwire: if any
// guarded path ever regresses into a huge allocation, the test binary dies
// immediately instead of ballooning the machine. The cgroup cap
// (`MemoryMax=2G`) from the gate command is the second line of defense.
unsafe impl GlobalAlloc for WatchdogAlloc {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        if Self::account(layout.size()) {
            return std::ptr::null_mut();
        }
        System.alloc(layout)
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        if Self::account(layout.size()) {
            return std::ptr::null_mut();
        }
        System.alloc_zeroed(layout)
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        System.dealloc(ptr, layout)
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        if Self::account(new_size) {
            return std::ptr::null_mut();
        }
        System.realloc(ptr, layout, new_size)
    }
}

#[global_allocator]
static WATCHDOG: WatchdogAlloc = WatchdogAlloc;

/// Arms the watchdog for the duration of `f`; returns `(result, total bytes
/// allocated on this thread while armed)`.
fn armed<R>(f: impl FnOnce() -> R) -> (R, u64) {
    ARMED.with(|a| a.set(true));
    TOTAL.with(|t| t.set(0));
    let result = f();
    ARMED.with(|a| a.set(false));
    let total = TOTAL.with(|t| t.get());
    (result, total)
}

fn chunk(tid: u32, flags: u8, name: &str, total: u64, data: &[u8]) -> FileChunk {
    FileChunk {
        transfer_id: tid,
        flags,
        file_name: name.to_owned(),
        total_size: total,
        data: data.to_vec(),
    }
}

/// REGRESSION (the bomb, receiver side): a peer-claimed `total_size` of
/// `u64::MAX` (and of any value above the configured cap) must be rejected
/// before any file is created and without any large allocation. The
/// pre-fix suspicion was a `vec![0u8; claimed]` style pre-allocation.
#[test]
fn receiver_rejects_absurd_claimed_size_without_large_allocation() {
    let dir = tempfile::tempdir().unwrap();
    let mut rx = FileReceiver::with_config(dir.path().to_path_buf(), FileReceiverConfig::default());

    // The absurd claim, via a normal START chunk.
    let (outcome, allocated) = armed(|| rx.on_chunk(chunk(1, START, "bomb.bin", u64::MAX, b"")));
    match outcome {
        ReceiveOutcome::Rejected { abort, reason } => {
            let ControlCommand::FileTransferChunk(c) = abort else {
                panic!("expected a FileTransferChunk ABORT command");
            };
            assert_eq!(c.transfer_id, 1);
            assert_eq!(c.flags, ABORT);
            assert!(reason.contains("cap"), "reason: {reason}");
        }
        other => panic!("expected Rejected, got {other:?}"),
    }
    assert!(
        allocated < TOTAL_ALLOC_BUDGET,
        "rejection allocated {allocated} bytes"
    );
    assert_eq!(rx.active_transfers(), 0);
    // Nothing was created on disk either: no temp file, no final file.
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 0);

    // Same rejection through the pull-stream shape: DATA-only (implicit
    // START) with an absurd claim.
    let mut rx = FileReceiver::with_config(
        dir.path().to_path_buf(),
        FileReceiverConfig {
            max_concurrent: 2,
            max_file_bytes: 1024,
        },
    );
    let (outcome, allocated) = armed(|| rx.on_chunk(chunk(2, DATA, "bomb2.bin", u64::MAX, b"xx")));
    assert!(matches!(outcome, ReceiveOutcome::Rejected { .. }));
    assert!(allocated < TOTAL_ALLOC_BUDGET, "allocated {allocated}");

    // And a claim that is plausible-looking but above the custom cap.
    let (outcome, allocated) = armed(|| rx.on_chunk(chunk(3, START, "bomb3.bin", 4096, b"")));
    assert!(matches!(outcome, ReceiveOutcome::Rejected { .. }));
    assert!(allocated < TOTAL_ALLOC_BUDGET, "allocated {allocated}");
    assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 0);
}

/// REGRESSION (the bomb, sender side): polling past END with an unlimited
/// window and no per-chunk acks — the exact scenario that accumulated ~14 GB
/// of END chunks pre-fix — must terminate after START + DATA* + END with a
/// bounded allocation trail, and one OK ack must complete the transfer.
#[test]
fn sender_unlimited_window_terminates_and_accumulates_nothing() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("stream.bin");
    fs::write(&path, [0u8; 5]).unwrap();
    let mut sender = FileSender::open_with(
        SenderConfig {
            chunk_size: 1,
            ack_timeout_ms: 0,
            in_flight: IN_FLIGHT_UNLIMITED,
        },
        4,
        &path,
        "stream.bin",
    )
    .unwrap();

    let (chunks, allocated) = armed(|| {
        let mut emitted: Vec<ControlCommand> = Vec::new();
        loop {
            match sender.poll_chunk(0) {
                SenderPoll::Emit(cmd) => emitted.push(cmd),
                SenderPoll::WaitAck => break emitted,
                SenderPoll::Completed => break emitted,
                SenderPoll::Aborted { reason, .. } => panic!("unexpected abort: {reason}"),
            }
        }
    });

    assert_eq!(chunks.len(), 7, "START + 5 DATA + END, exactly once each");
    let last = match chunks.last() {
        Some(ControlCommand::FileTransferChunk(c)) => c,
        other => panic!("expected END chunk last, got {other:?}"),
    };
    assert_eq!(last.flags, END);
    assert!(
        allocated < TOTAL_ALLOC_BUDGET,
        "accumulated {allocated} bytes"
    );

    // The single END acknowledgement completes the transfer.
    assert_eq!(sender.on_ack(4, 0), AckOutcome::Applied);
    assert!(matches!(sender.poll_chunk(0), SenderPoll::Completed));
}

/// The sender must clamp an absurd `SenderConfig::chunk_size` before
/// deriving the read buffer (`vec![0u8; want]`), so even a hostile config
/// cannot allocate more than the 8 MiB wire cap — here proven with a 10
/// byte file and a `usize::MAX` request, with the watchdog armed.
#[test]
fn sender_clamps_absurd_config_chunk_size_without_large_allocation() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().join("small.bin");
    fs::write(&path, [0u8; 10]).unwrap();
    let mut sender = FileSender::open_with(
        SenderConfig {
            chunk_size: usize::MAX,
            ack_timeout_ms: 0,
            in_flight: IN_FLIGHT_UNLIMITED,
        },
        1,
        &path,
        "small.bin",
    )
    .unwrap();

    let (emitted, allocated) = armed(|| {
        let mut count = 0usize;
        loop {
            match sender.poll_chunk(0) {
                SenderPoll::Emit(ControlCommand::FileTransferChunk(c)) => {
                    assert!(c.data.len() <= 10, "chunk oversized: {}", c.data.len());
                    count += 1;
                    sender.on_ack(1, 0);
                }
                SenderPoll::Completed => break count,
                other => panic!("unexpected poll state {other:?}"),
            }
        }
    });

    assert_eq!(emitted, 3, "START + DATA + END");
    assert!(
        allocated < TOTAL_ALLOC_BUDGET,
        "allocated {allocated} bytes"
    );
    assert!(sender.is_done());
}
