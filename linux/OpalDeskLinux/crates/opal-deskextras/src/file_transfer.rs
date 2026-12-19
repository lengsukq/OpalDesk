//! File transfer chunking and reassembly state machines.
//!
//! Three pieces live here; all of them are pure policy/state over
//! `opal_contract` types — the actual wire encoding, session command
//! channel, and Wayland data-device plumbing live in the protocol/session
//! crates and the integration binary:
//!
//! - [`FileSender`]: reads a local file and drives the
//!   START → DATA* → END chunk sequence (`ControlCommand::FileTransferChunk`)
//!   through an ACK-driven window (`SessionEvent::FileAck` releases the
//!   next chunk). Timeouts, device rejections, and local cancels abort the
//!   transfer with an ABORT chunk.
//! - [`FileReceiver`]: reassembles inbound `FileChunk` streams (from
//!   `SessionEvent::FilePullChunk`) into files under the download directory,
//!   sanitizing file names and finalizing atomically through a `.part` file.
//!   Protocol violations clean up the half-written file and return an ABORT
//!   chunk to send upstream.
//! - [`sanitize_file_name`]: path-traversal-hardened file naming shared by
//!   both directions.
//!
//! # Chunk layout (OpalCast v1.3)
//!
//! The START chunk carries the sanitized file name and total size; DATA
//! chunks carry payload bytes; END finalizes; ABORT cancels from either
//! side. Flag combinations in one chunk are processed START → DATA → END
//! (a small file may arrive as a single `START|DATA|END` chunk).

use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};

use opal_contract::file_flag::{ABORT, DATA, END, START};
use opal_contract::{ControlCommand, FileChunk};

/// Default upload chunk size (512 KiB, per the task book §5.7).
pub const DEFAULT_CHUNK_SIZE: usize = 512 * 1024;

/// Upper bound for a single DATA chunk: keeps the encoded frame safely below
/// the 16 MiB OPD1 payload limit even after framing overhead.
pub const MAX_CHUNK_SIZE_BYTES: usize = 8 * 1024 * 1024;

/// Default acknowledgement-progress timeout in milliseconds: once chunks
/// have been emitted, a transfer that receives no acknowledgement for this
/// long is aborted with an ABORT chunk. `0` disables the timeout entirely.
pub const DEFAULT_ACK_TIMEOUT_MS: u64 = 15_000;

/// Acknowledgement window depth for [`FileSender`]: with `1` the next chunk
/// is emitted only after the previous chunk's `FileAck` arrived (stop-and-
/// wait, the task book §5.7 flow-control model). Larger values let more
/// chunks be outstanding at once; [`IN_FLIGHT_UNLIMITED`] streams the whole
/// file and only waits for the final END acknowledgement.
///
/// The default is [`IN_FLIGHT_UNLIMITED`] because the daemon
/// `FileTransferReceiver` only ever acknowledges END (OK) and failure paths
/// (`FileTransferReceiver.java` L168–L354) — never individual START/DATA
/// chunks — so a stop-and-wait sender would stall until the ack timeout on
/// every upload. Stop-and-wait remains fully implemented and tested for
/// peers that do acknowledge every chunk; opt in with
/// `SenderConfig { in_flight: 1, .. }`.
pub const DEFAULT_IN_FLIGHT_CHUNKS: usize = IN_FLIGHT_UNLIMITED;

/// Window depth value that streams the entire file without waiting for
/// per-chunk acknowledgements (completion still requires the END ack).
pub const IN_FLIGHT_UNLIMITED: usize = usize::MAX;

/// Hard cap on the size of a single received file (mirrors the daemon
/// `FileTransferReceiver.MAX_TRANSFER_FILE_BYTES`).
pub const MAX_RECEIVE_FILE_BYTES: u64 = 4 * 1024 * 1024 * 1024;

/// Default cap on concurrent inbound transfers (mirrors the daemon
/// `FileTransferReceiver.MAX_CONCURRENT_TRANSFERS`).
pub const DEFAULT_MAX_CONCURRENT_TRANSFERS: usize = 4;

/// Fallback file name used when sanitization leaves nothing usable.
pub const FALLBACK_FILE_NAME: &str = "file";

/// Maximum byte length of a sanitized file name (classic filesystem limit).
const MAX_FILE_NAME_BYTES: usize = 255;

/// Returns the default download directory for received files:
/// `$HOME/Downloads/OpalDesk`, falling back to the system temp directory
/// when `HOME` is unset.
pub fn default_download_dir() -> PathBuf {
    match std::env::var_os("HOME") {
        Some(home) if !home.is_empty() => PathBuf::from(home).join("Downloads").join("OpalDesk"),
        _ => std::env::temp_dir().join("OpalDesk"),
    }
}

/// Sanitizes a device-supplied file name for safe local storage.
///
/// Rules (mirroring the intent of the daemon `FileTransferPathGuard`):
///
/// - only the final path component survives (`/` and `\` are both treated
///   as separators, so `../../etc/passwd` collapses to `passwd`);
/// - control characters (including NUL) are removed;
/// - leading/trailing whitespace, trailing dots and trailing spaces are
///   trimmed (so `..`, `.`, `...` degenerate to the fallback);
/// - the result is capped at 255 bytes, cut on a character boundary;
/// - an empty result falls back to [`FALLBACK_FILE_NAME`].
pub fn sanitize_file_name(raw: &str) -> String {
    let last_component = raw.rsplit(['/', '\\']).next().unwrap_or("");
    let without_controls: String = last_component.chars().filter(|c| !c.is_control()).collect();
    let trimmed = without_controls.trim();
    let trimmed = trimmed.trim_end_matches(['.', ' ']);
    let trimmed = trimmed.trim();
    if trimmed.is_empty() {
        return FALLBACK_FILE_NAME.to_owned();
    }
    cap_utf8_bytes(trimmed, MAX_FILE_NAME_BYTES).to_owned()
}

/// Truncates `s` to at most `max` bytes without splitting a character.
fn cap_utf8_bytes(s: &str, max: usize) -> &str {
    if s.len() <= max {
        return s;
    }
    let mut end = max;
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

/// Resolves a collision-free target path for `name` inside `dir`.
///
/// When `dir/name` exists, a numeric suffix is inserted before the
/// extension: `report.pdf` → `report (1).pdf` → `report (2).pdf`, and so on.
/// Extension-less names get `name (1)`, dotfiles like `.hidden` are treated
/// as extension-less.
pub fn resolve_unique_path(dir: &Path, name: &str) -> PathBuf {
    unique_path_under(dir, name, |candidate| dir.join(candidate).exists())
}

/// Chooses `dir/name`, or `dir/stem (N)ext` for the lowest free `N`, or a
/// process-unique fallback when every numbered candidate is taken. `taken`
/// receives candidate file names (relative to `dir`) that must be skipped.
fn unique_path_under<F>(dir: &Path, name: &str, mut taken: F) -> PathBuf
where
    F: FnMut(&str) -> bool,
{
    if !taken(name) {
        return dir.join(name);
    }
    let (stem, ext) = split_extension(name);
    for n in 1..=9999u32 {
        let candidate = format!("{stem} ({n}){ext}");
        if !taken(&candidate) {
            return dir.join(candidate);
        }
    }
    // Practically unreachable; a process-unique counter keeps it safe anyway.
    static OVERFLOW: AtomicU32 = AtomicU32::new(1);
    let n = OVERFLOW.fetch_add(1, Ordering::Relaxed);
    dir.join(format!("{stem}-opaldesk-{n}{ext}"))
}

/// Splits `name` into `(stem, extension-with-dot)`; a leading dot does not
/// start an extension (`.hidden` stays whole).
fn split_extension(name: &str) -> (&str, &str) {
    match name.rfind('.') {
        Some(idx) if idx > 0 => (&name[..idx], &name[idx..]),
        _ => (name, ""),
    }
}

/// Process-wide monotonic allocator for outbound transfer ids. Ids start at
/// 1 and wrap after `u32::MAX` — unreachable within one session lifetime.
#[derive(Debug, Default)]
pub struct TransferIdAllocator(AtomicU32);

impl TransferIdAllocator {
    /// Creates an allocator whose first id is `1`.
    pub fn new() -> Self {
        Self(AtomicU32::new(1))
    }

    /// Returns the next transfer id.
    pub fn next(&self) -> u32 {
        self.0.fetch_add(1, Ordering::Relaxed)
    }
}

/// Snapshot of transfer progress shared by sender and receiver.
///
/// `transferred_bytes` semantics differ by side: for [`FileSender`] it is
/// the number of payload bytes handed to the wire (emitted DATA chunks); for
/// [`FileReceiver`] it is the number of bytes appended to the temp file.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TransferProgress {
    /// Transfer this snapshot belongs to.
    pub transfer_id: u32,
    /// Sanitized file name.
    pub file_name: String,
    /// Bytes transferred so far.
    pub transferred_bytes: u64,
    /// Declared total size (0 = unknown / not yet announced).
    pub total_bytes: u64,
}

/// Configuration for [`FileSender`].
#[derive(Debug, Clone)]
pub struct SenderConfig {
    /// Payload bytes per DATA chunk; clamped to `1..=MAX_CHUNK_SIZE_BYTES`.
    pub chunk_size: usize,
    /// Acknowledgement timeout per outstanding chunk in milliseconds;
    /// `0` disables the timeout.
    pub ack_timeout_ms: u64,
    /// Acknowledgement window depth; `1` = stop-and-wait,
    /// [`IN_FLIGHT_UNLIMITED`] = stream everything.
    pub in_flight: usize,
}

impl Default for SenderConfig {
    fn default() -> Self {
        Self {
            chunk_size: DEFAULT_CHUNK_SIZE,
            ack_timeout_ms: DEFAULT_ACK_TIMEOUT_MS,
            in_flight: DEFAULT_IN_FLIGHT_CHUNKS,
        }
    }
}

/// Outcome of polling [`FileSender`] for the next action.
#[derive(Debug)]
pub enum SenderPoll {
    /// Send this command upstream, then poll again for the next chunk.
    Emit(ControlCommand),
    /// A chunk is outstanding; wait for the next `SessionEvent::FileAck`.
    WaitAck,
    /// The device acknowledged the END chunk; the upload is complete.
    Completed,
    /// The transfer aborted; forward the ABORT chunk upstream when the
    /// session is still alive (absent when the device already knows about
    /// the failure). Subsequent polls repeat the abort reason without a
    /// chunk.
    Aborted {
        /// ABORT chunk to forward upstream, if one still needs to be sent.
        chunk: Option<ControlCommand>,
        /// Human readable abort reason.
        reason: String,
    },
}

/// Outcome of feeding an acknowledgement into [`FileSender`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AckOutcome {
    /// The ack matched the active transfer; the window advanced (or the
    /// transfer completed when the ack arrived after END was emitted).
    Applied,
    /// The ack did not apply: different transfer id, or the sender is no
    /// longer active (stale / duplicate ack).
    Ignored,
    /// The device reported an error status; the upload is aborted. No ABORT
    /// chunk is needed — the device already knows the transfer failed.
    DeviceRejected(String),
}

/// Upload state machine for one file (Linux → device).
///
/// Drives the START → DATA* → END sequence with a lazily read local file
/// (no whole-file buffering) and an ACK-driven window. One instance per
/// transfer; the caller allocates ids (e.g. via [`TransferIdAllocator`]).
#[derive(Debug)]
pub struct FileSender {
    transfer_id: u32,
    file_name: String,
    total_size: u64,
    file: File,
    read_offset: u64,
    chunk_size: usize,
    ack_timeout_ms: u64,
    in_flight: usize,
    start_sent: bool,
    end_emitted: bool,
    outstanding: usize,
    /// Monotonic timestamp of the most recent emission with an unacknowledged
    /// chunk still outstanding (sliding watchdog deadline; `None` when
    /// nothing is outstanding).
    awaiting_ack_since_ms: Option<u64>,
    finished: bool,
    failure: Option<String>,
    pending_abort: Option<FileChunk>,
}

impl FileSender {
    /// Opens `local_path` for upload with the default [`SenderConfig`].
    ///
    /// `remote_name` is sanitized; when empty, the local file name is used.
    /// Returns an I/O error when the file cannot be opened or is not a
    /// regular file.
    pub fn open(
        transfer_id: u32,
        local_path: impl AsRef<Path>,
        remote_name: &str,
    ) -> std::io::Result<Self> {
        Self::open_with(
            SenderConfig::default(),
            transfer_id,
            local_path,
            remote_name,
        )
    }

    /// Like [`FileSender::open`] with an explicit configuration.
    pub fn open_with(
        config: SenderConfig,
        transfer_id: u32,
        local_path: impl AsRef<Path>,
        remote_name: &str,
    ) -> std::io::Result<Self> {
        let path = local_path.as_ref();
        let file = File::open(path)?;
        let metadata = file.metadata()?;
        if !metadata.is_file() {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                format!("{} is not a regular file", path.display()),
            ));
        }
        let total_size = metadata.len();
        let fallback_name = path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_default();
        let base = if remote_name.trim().is_empty() {
            fallback_name.as_str()
        } else {
            remote_name
        };
        let file_name = sanitize_file_name(base);
        Ok(Self {
            transfer_id,
            file_name,
            total_size,
            file,
            read_offset: 0,
            chunk_size: config.chunk_size.clamp(1, MAX_CHUNK_SIZE_BYTES),
            ack_timeout_ms: config.ack_timeout_ms,
            in_flight: config.in_flight.max(1),
            start_sent: false,
            end_emitted: false,
            outstanding: 0,
            awaiting_ack_since_ms: None,
            finished: false,
            failure: None,
            pending_abort: None,
        })
    }

    /// Outbound transfer id.
    pub fn transfer_id(&self) -> u32 {
        self.transfer_id
    }

    /// Sanitized remote file name.
    pub fn file_name(&self) -> &str {
        &self.file_name
    }

    /// Declared total size in bytes.
    pub fn total_size(&self) -> u64 {
        self.total_size
    }

    /// `true` once the transfer reached a terminal state (completed or
    /// aborted).
    pub fn is_done(&self) -> bool {
        self.finished || self.failure.is_some()
    }

    /// Abort reason when the transfer failed, if it did.
    pub fn failure_reason(&self) -> Option<&str> {
        self.failure.as_deref()
    }

    /// Current progress snapshot (bytes emitted / total).
    pub fn progress(&self) -> TransferProgress {
        TransferProgress {
            transfer_id: self.transfer_id,
            file_name: self.file_name.clone(),
            transferred_bytes: self.read_offset,
            total_bytes: self.total_size,
        }
    }

    /// Returns the next chunk to send, the wait/completion/abort state.
    ///
    /// `now_ms` is the caller's monotonic clock in milliseconds; it drives
    /// the acknowledgement timeout. Chunks are read from the file lazily, so
    /// repeated polls while the window is open each produce one chunk. Once
    /// END has been emitted every poll returns [`SenderPoll::WaitAck`] until
    /// the END acknowledgement (or the timeout) resolves the transfer —
    /// polling past END never re-emits chunks.
    pub fn poll_chunk(&mut self, now_ms: u64) -> SenderPoll {
        if self.finished {
            return SenderPoll::Completed;
        }
        if let Some(reason) = self.failure.clone() {
            let chunk = self.pending_abort.take();
            return SenderPoll::Aborted {
                chunk: chunk.map(ControlCommand::FileTransferChunk),
                reason,
            };
        }
        if self.outstanding > 0 && self.ack_timeout_ms > 0 {
            if let Some(since) = self.awaiting_ack_since_ms {
                if now_ms.saturating_sub(since) >= self.ack_timeout_ms {
                    let reason = format!("ack timeout after {} ms", self.ack_timeout_ms);
                    self.fail(reason.clone(), true);
                    let chunk = self.pending_abort.take();
                    return SenderPoll::Aborted {
                        chunk: chunk.map(ControlCommand::FileTransferChunk),
                        reason,
                    };
                }
            }
        }
        if self.end_emitted {
            // END has been sent; nothing further may be emitted until it is
            // acknowledged (or the timeout above aborts). Without this guard
            // a caller polling past END with an open window received a fresh
            // END chunk on every poll — the unbounded accumulation loop that
            // OOM-killed two agent sessions (see delivery report §3).
            return SenderPoll::WaitAck;
        }
        if self.outstanding >= self.in_flight {
            return SenderPoll::WaitAck;
        }
        if !self.start_sent {
            self.start_sent = true;
            self.note_emitted(now_ms);
            return SenderPoll::Emit(ControlCommand::FileTransferChunk(FileChunk {
                transfer_id: self.transfer_id,
                flags: START,
                file_name: self.file_name.clone(),
                total_size: self.total_size,
                data: Vec::new(),
            }));
        }
        if self.read_offset < self.total_size {
            let remaining = self.total_size - self.read_offset;
            let want = usize::try_from(remaining)
                .unwrap_or(usize::MAX)
                .min(self.chunk_size);
            let mut buf = vec![0u8; want];
            if let Err(err) = self.file.read_exact(&mut buf) {
                let reason = format!(
                    "local file read failed at offset {} (unexpected EOF or I/O error): {}",
                    self.read_offset, err
                );
                self.fail(reason.clone(), true);
                let chunk = self.pending_abort.take();
                return SenderPoll::Aborted {
                    chunk: chunk.map(ControlCommand::FileTransferChunk),
                    reason,
                };
            }
            self.read_offset += want as u64;
            self.note_emitted(now_ms);
            return SenderPoll::Emit(ControlCommand::FileTransferChunk(FileChunk {
                transfer_id: self.transfer_id,
                flags: DATA,
                file_name: self.file_name.clone(),
                total_size: self.total_size,
                data: buf,
            }));
        }
        // All payload bytes emitted: finalize.
        self.end_emitted = true;
        self.note_emitted(now_ms);
        SenderPoll::Emit(ControlCommand::FileTransferChunk(FileChunk {
            transfer_id: self.transfer_id,
            flags: END,
            file_name: self.file_name.clone(),
            total_size: self.total_size,
            data: Vec::new(),
        }))
    }

    /// Feeds a `SessionEvent::FileAck` into the state machine.
    ///
    /// Acks for other transfer ids and acks arriving after a terminal state
    /// are ignored. Status `0` advances the window and completes the
    /// transfer when it acknowledges the END chunk — the daemon acknowledges
    /// only END and failures (never individual chunks), so any OK ack
    /// arriving after END was emitted counts as the END acknowledgement.
    /// Any other status aborts. An OK ack with nothing outstanding is a
    /// stale duplicate and is ignored so it cannot release a phantom window
    /// slot.
    pub fn on_ack(&mut self, transfer_id: u32, status: i32) -> AckOutcome {
        if transfer_id != self.transfer_id || self.finished || self.failure.is_some() {
            return AckOutcome::Ignored;
        }
        if status == 0 {
            if self.outstanding == 0 && !self.end_emitted {
                return AckOutcome::Ignored; // stale duplicate
            }
            self.outstanding = self.outstanding.saturating_sub(1);
            if self.end_emitted {
                self.finished = true;
                self.outstanding = 0;
            }
            if self.outstanding == 0 {
                self.awaiting_ack_since_ms = None;
            }
            AckOutcome::Applied
        } else {
            let reason = format!("device acknowledged transfer with error status {status}");
            self.fail(reason.clone(), false);
            AckOutcome::DeviceRejected(reason)
        }
    }

    /// Locally cancels the transfer; returns the ABORT chunk to forward
    /// upstream, or `None` when the transfer already reached a terminal
    /// state.
    pub fn cancel(&mut self, reason: &str) -> Option<ControlCommand> {
        if self.is_done() {
            return None;
        }
        self.failure = Some(reason.to_owned());
        Some(ControlCommand::FileTransferChunk(self.make_abort_chunk()))
    }

    /// Marks the failure (first failure wins) and optionally stages an ABORT
    /// chunk for the next poll.
    fn fail(&mut self, reason: String, stage_abort: bool) {
        if self.failure.is_some() {
            return;
        }
        self.failure = Some(reason);
        if stage_abort {
            self.pending_abort = Some(self.make_abort_chunk());
        }
        self.outstanding = 0;
        self.awaiting_ack_since_ms = None;
    }

    fn note_emitted(&mut self, now_ms: u64) {
        self.outstanding += 1;
        // Sliding watchdog deadline: every emission refreshes it, so a long
        // healthy stream never trips the timeout mid-flight. The deadline
        // guards "no acknowledgement since the last thing we sent" — with
        // the real daemon the last thing sent is always the END chunk, so
        // this is exactly the END-ack watchdog.
        self.awaiting_ack_since_ms = Some(now_ms);
    }

    fn make_abort_chunk(&self) -> FileChunk {
        FileChunk {
            transfer_id: self.transfer_id,
            flags: ABORT,
            file_name: self.file_name.clone(),
            total_size: self.total_size,
            data: Vec::new(),
        }
    }
}

/// Configuration for [`FileReceiver`].
#[derive(Debug, Clone)]
pub struct FileReceiverConfig {
    /// Maximum number of concurrent inbound transfers; further STARTs are
    /// rejected until slots free up.
    pub max_concurrent: usize,
    /// Maximum accepted file size in bytes.
    pub max_file_bytes: u64,
}

impl Default for FileReceiverConfig {
    fn default() -> Self {
        Self {
            max_concurrent: DEFAULT_MAX_CONCURRENT_TRANSFERS,
            max_file_bytes: MAX_RECEIVE_FILE_BYTES,
        }
    }
}

/// Outcome of feeding one chunk into [`FileReceiver`].
#[derive(Debug)]
pub enum ReceiveOutcome {
    /// The chunk was consumed (control chunk, data appended, or a no-op).
    Accepted,
    /// The END chunk finalized a transfer; the file is at this path.
    Saved {
        /// Transfer that completed.
        transfer_id: u32,
        /// Final file path (already unique within the download directory).
        path: PathBuf,
    },
    /// Protocol violation or I/O failure: forward the ABORT chunk upstream
    /// and drop the transfer; the half-written temp file was removed.
    Rejected {
        /// ABORT chunk to forward upstream.
        abort: ControlCommand,
        /// Human readable failure reason.
        reason: String,
    },
    /// A remote ABORT was received; the transfer was cleaned up.
    Aborted {
        /// Transfer that was aborted.
        transfer_id: u32,
    },
}

/// One in-progress inbound transfer.
#[derive(Debug)]
struct ActiveReceive {
    file_name: String,
    final_path: PathBuf,
    temp_path: PathBuf,
    file: File,
    /// Declared size; `0` = unknown (only enforced when announced).
    expected_size: u64,
    written_bytes: u64,
}

/// Download reassembly state machine (device → Linux).
///
/// Chunks arrive through `SessionEvent::FilePullChunk`. Files are written to
/// sibling `.part` temp files, fsynced and renamed into place on END, so a
/// crash or abort never leaves a half-written final file. Each transfer may
/// carry its own download directory instance — drag-out flows can point a
/// second receiver at a temp directory and offer the saved file through
/// `wl_data_device`.
///
/// Final file names of in-flight transfers are kept in an in-process
/// reservation set until the rename lands, so two concurrent transfers with
/// the same name pick distinct numbered suffixes instead of renaming onto
/// each other's output (the rename itself stays atomic either way).
///
/// Memory discipline: neither the claimed `total_size` nor any peer-supplied
/// number ever drives an allocation — payload bytes are streamed to disk as
/// they arrive, and the cumulative written size is capped by
/// [`FileReceiverConfig::max_file_bytes`] even when the sender never
/// declared a size.
#[derive(Debug)]
pub struct FileReceiver {
    download_dir: PathBuf,
    max_concurrent: usize,
    max_file_bytes: u64,
    next_temp_index: u64,
    transfers: HashMap<u32, ActiveReceive>,
    reserved_names: HashSet<String>,
}

impl FileReceiver {
    /// Creates a receiver writing to [`default_download_dir`].
    pub fn new() -> Self {
        Self::with_download_dir(default_download_dir())
    }

    /// Creates a receiver with the default [`FileReceiverConfig`] but a
    /// custom download directory.
    pub fn with_download_dir(download_dir: PathBuf) -> Self {
        Self::with_config(download_dir, FileReceiverConfig::default())
    }

    /// Creates a receiver with an explicit directory and configuration.
    pub fn with_config(download_dir: PathBuf, config: FileReceiverConfig) -> Self {
        Self {
            download_dir,
            max_concurrent: config.max_concurrent.max(1),
            max_file_bytes: config.max_file_bytes,
            next_temp_index: 0,
            transfers: HashMap::new(),
            reserved_names: HashSet::new(),
        }
    }

    /// Directory received files are written to.
    pub fn download_dir(&self) -> &Path {
        &self.download_dir
    }

    /// Number of transfers currently in progress.
    pub fn active_transfers(&self) -> usize {
        self.transfers.len()
    }

    /// Handles one inbound chunk (flags may combine START|DATA|END).
    ///
    /// Chunks are processed ABORT → START → DATA → END, matching the daemon
    /// `FileTransferReceiver`. A DATA/END chunk for an unknown transfer id
    /// with a non-empty file name implicitly opens a transfer: pull streams
    /// carry name and size on every chunk and may not send START at all.
    pub fn on_chunk(&mut self, chunk: FileChunk) -> ReceiveOutcome {
        let tid = chunk.transfer_id;

        if chunk.flags & ABORT != 0 {
            return if self.drop_transfer(tid) {
                ReceiveOutcome::Aborted { transfer_id: tid }
            } else {
                ReceiveOutcome::Accepted
            };
        }

        if chunk.flags & START != 0 {
            if let Err(reason) = self.handle_start(tid, &chunk) {
                return self.reject_transfer(tid, &chunk.file_name, reason);
            }
        }

        if chunk.flags & DATA != 0 {
            if !self.transfers.contains_key(&tid) {
                if chunk.file_name.is_empty() {
                    return self.reject_transfer(
                        tid,
                        &chunk.file_name,
                        "DATA chunk for unknown transfer id".to_owned(),
                    );
                }
                // Tolerate pull streams that skip START (every chunk carries
                // name + size on the FILE_PULL_CHUNK wire format).
                if let Err(reason) = self.handle_start(tid, &chunk) {
                    return self.reject_transfer(tid, &chunk.file_name, reason);
                }
            }
            if let Err(reason) = self.handle_data(tid, &chunk.data) {
                return self.reject_transfer(tid, &chunk.file_name, reason);
            }
        }

        if chunk.flags & END != 0 {
            if !self.transfers.contains_key(&tid) {
                if chunk.file_name.is_empty() {
                    return self.reject_transfer(
                        tid,
                        &chunk.file_name,
                        "END chunk for unknown transfer id".to_owned(),
                    );
                }
                if let Err(reason) = self.handle_start(tid, &chunk) {
                    return self.reject_transfer(tid, &chunk.file_name, reason);
                }
            }
            return self.handle_end(tid);
        }

        ReceiveOutcome::Accepted
    }

    /// Aborts one transfer, removing the half-written temp file. Returns
    /// `true` when a transfer was actually removed.
    pub fn abort(&mut self, transfer_id: u32) -> bool {
        self.drop_transfer(transfer_id)
    }

    /// Aborts every in-progress transfer (session teardown). Returns the
    /// number of transfers cleaned up.
    pub fn abort_all(&mut self) -> usize {
        let ids: Vec<u32> = self.transfers.keys().copied().collect();
        let count = ids.len();
        for id in ids {
            self.drop_transfer(id);
        }
        count
    }

    /// Progress snapshot for one transfer, if active.
    pub fn progress(&self, transfer_id: u32) -> Option<TransferProgress> {
        self.transfers.get(&transfer_id).map(|tr| TransferProgress {
            transfer_id,
            file_name: tr.file_name.clone(),
            transferred_bytes: tr.written_bytes,
            total_bytes: tr.expected_size,
        })
    }

    /// Progress snapshots of all active transfers, ordered by transfer id.
    pub fn progress_all(&self) -> Vec<TransferProgress> {
        let mut list: Vec<TransferProgress> = self
            .transfers
            .iter()
            .map(|(&tid, tr)| TransferProgress {
                transfer_id: tid,
                file_name: tr.file_name.clone(),
                transferred_bytes: tr.written_bytes,
                total_bytes: tr.expected_size,
            })
            .collect();
        list.sort_unstable_by_key(|p| p.transfer_id);
        list
    }

    /// Opens (or re-opens) the temp file for `tid` from a START-bearing
    /// chunk. A repeated START for the same id replaces the previous
    /// attempt, like the daemon receiver.
    ///
    /// The claimed `total_size` is checked against the cap before anything
    /// is created — no file, no reservation, no allocation proportional to
    /// the claim.
    fn handle_start(&mut self, tid: u32, chunk: &FileChunk) -> Result<(), String> {
        if let Some(prev) = self.transfers.remove(&tid) {
            self.release_active(prev);
        }
        if chunk.total_size > self.max_file_bytes {
            return Err(format!(
                "file size {} exceeds the {} byte cap",
                chunk.total_size, self.max_file_bytes
            ));
        }
        if self.transfers.len() >= self.max_concurrent {
            return Err(format!(
                "too many concurrent transfers (limit {})",
                self.max_concurrent
            ));
        }
        let name = sanitize_file_name(&chunk.file_name);
        std::fs::create_dir_all(&self.download_dir)
            .map_err(|err| format!("cannot create download dir: {err}"))?;
        let temp_path = self
            .download_dir
            .join(format!(".opaldesk-{}-{}.part", tid, self.next_temp_index));
        self.next_temp_index += 1;
        let file = File::create(&temp_path)
            .map_err(|err| format!("cannot create temp file {}: {err}", temp_path.display()))?;
        let final_path = self.pick_final_path(&name);
        if let Some(final_name) = final_path.file_name() {
            self.reserved_names
                .insert(final_name.to_string_lossy().into_owned());
        }
        self.transfers.insert(
            tid,
            ActiveReceive {
                file_name: name,
                final_path,
                temp_path,
                file,
                expected_size: chunk.total_size,
                written_bytes: 0,
            },
        );
        Ok(())
    }

    /// Picks the final path for `name`, skipping both existing files and
    /// names reserved by in-flight transfers.
    fn pick_final_path(&self, name: &str) -> PathBuf {
        unique_path_under(&self.download_dir, name, |candidate| {
            self.download_dir.join(candidate).exists() || self.reserved_names.contains(candidate)
        })
    }

    /// Appends one DATA payload with cumulative-size enforcement.
    fn handle_data(&mut self, tid: u32, data: &[u8]) -> Result<(), String> {
        let Some(tr) = self.transfers.get_mut(&tid) else {
            return Err("DATA chunk for unknown transfer id".to_owned());
        };
        if data.is_empty() {
            return Ok(());
        }
        let next = tr.written_bytes + data.len() as u64;
        if next > self.max_file_bytes {
            return Err(format!(
                "transfer exceeds the receiver file size cap ({})",
                self.max_file_bytes
            ));
        }
        if tr.expected_size > 0 && next > tr.expected_size {
            return Err("chunk exceeds the declared file size".to_owned());
        }
        tr.file
            .write_all(data)
            .map_err(|err| format!("write error: {err}"))?;
        tr.written_bytes = next;
        Ok(())
    }

    /// Finalizes a transfer: fsync, rename into place, size check. The
    /// reserved final name is released on every terminal path.
    fn handle_end(&mut self, tid: u32) -> ReceiveOutcome {
        let Some(tr) = self.transfers.remove(&tid) else {
            return ReceiveOutcome::Rejected {
                abort: make_abort_command(tid, ""),
                reason: "END chunk for unknown transfer id".to_owned(),
            };
        };
        let final_name = tr
            .final_path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_default();
        if tr.expected_size > 0 && tr.written_bytes != tr.expected_size {
            drop(tr.file);
            let _ = std::fs::remove_file(&tr.temp_path);
            self.reserved_names.remove(final_name.as_str());
            return ReceiveOutcome::Rejected {
                abort: make_abort_command(tid, &tr.file_name),
                reason: format!(
                    "size mismatch: expected {} bytes, got {}",
                    tr.expected_size, tr.written_bytes
                ),
            };
        }
        let _ = tr.file.sync_all();
        drop(tr.file);
        match std::fs::rename(&tr.temp_path, &tr.final_path) {
            Ok(()) => {
                self.reserved_names.remove(final_name.as_str());
                ReceiveOutcome::Saved {
                    transfer_id: tid,
                    path: tr.final_path,
                }
            }
            Err(err) => {
                let _ = std::fs::remove_file(&tr.temp_path);
                self.reserved_names.remove(final_name.as_str());
                ReceiveOutcome::Rejected {
                    abort: make_abort_command(tid, &tr.file_name),
                    reason: format!("failed to finalize file: {err}"),
                }
            }
        }
    }

    /// Builds a rejection outcome: drops the transfer (if any) and returns
    /// the ABORT chunk to send upstream.
    fn reject_transfer(&mut self, tid: u32, incoming_name: &str, reason: String) -> ReceiveOutcome {
        let name = self
            .transfers
            .get(&tid)
            .map(|tr| tr.file_name.clone())
            .unwrap_or_else(|| incoming_name.to_owned());
        self.drop_transfer(tid);
        ReceiveOutcome::Rejected {
            abort: make_abort_command(tid, &name),
            reason,
        }
    }

    /// Frees a removed transfer's resources: name reservation, file handle,
    /// temp file.
    fn release_active(&mut self, tr: ActiveReceive) {
        if let Some(name) = tr.final_path.file_name() {
            self.reserved_names.remove(name.to_string_lossy().as_ref());
        }
        drop(tr.file);
        let _ = std::fs::remove_file(&tr.temp_path);
    }

    /// Removes a transfer, its temp file and its name reservation; returns
    /// `true` if one existed.
    fn drop_transfer(&mut self, tid: u32) -> bool {
        match self.transfers.remove(&tid) {
            Some(tr) => {
                self.release_active(tr);
                true
            }
            None => false,
        }
    }
}

impl Default for FileReceiver {
    fn default() -> Self {
        Self::new()
    }
}

/// Builds the ABORT chunk command returned to the caller on abort/reject.
fn make_abort_command(transfer_id: u32, file_name: &str) -> ControlCommand {
    ControlCommand::FileTransferChunk(FileChunk {
        transfer_id,
        flags: ABORT,
        file_name: file_name.to_owned(),
        total_size: 0,
        data: Vec::new(),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    // ----- sanitize_file_name (table-driven) -----

    #[test]
    fn sanitize_file_name_table() {
        let cases: Vec<(&str, &str)> = vec![
            ("report.pdf", "report.pdf"),
            ("../../../etc/passwd", "passwd"),
            ("..\\..\\win_secret", "win_secret"),
            ("a/b\\c.txt", "c.txt"),
            ("..", FALLBACK_FILE_NAME),
            (".", FALLBACK_FILE_NAME),
            ("...", FALLBACK_FILE_NAME),
            ("", FALLBACK_FILE_NAME),
            ("   ", FALLBACK_FILE_NAME),
            ("/", FALLBACK_FILE_NAME),
            ("\\", FALLBACK_FILE_NAME),
            ("bad\u{0001}\u{0002}name.txt", "badname.txt"),
            ("nul\u{0000}byte.png", "nulbyte.png"),
            ("  spaced  ", "spaced"),
            ("trailing....", "trailing"),
            (".hidden", ".hidden"),
            ("正常名字.png", "正常名字.png"),
            ("dir/", FALLBACK_FILE_NAME),
            ("trailing_slash/", FALLBACK_FILE_NAME),
        ];
        for (input, expected) in cases {
            assert_eq!(sanitize_file_name(input), expected, "input {input:?}");
        }
    }

    #[test]
    fn sanitize_file_name_caps_at_255_bytes_on_char_boundary() {
        let long = "报".repeat(200); // 600 bytes
        let sanitized = sanitize_file_name(&long);
        assert!(sanitized.len() <= 255);
        assert!(sanitized.is_char_boundary(sanitized.len()));
        assert!(!sanitized.is_empty());
        assert_eq!(sanitized.chars().count(), 255 / 3); // 85 whole characters
    }

    #[test]
    fn resolve_unique_path_adds_numbered_suffix() {
        let dir = tempfile::tempdir().unwrap();
        let first = resolve_unique_path(dir.path(), "report.pdf");
        assert_eq!(first, dir.path().join("report.pdf"));
        fs::write(&first, b"x").unwrap();
        assert_eq!(
            resolve_unique_path(dir.path(), "report.pdf"),
            dir.path().join("report (1).pdf")
        );
        fs::write(dir.path().join("report (1).pdf"), b"x").unwrap();
        assert_eq!(
            resolve_unique_path(dir.path(), "report.pdf"),
            dir.path().join("report (2).pdf")
        );
        // Extension-less and dotfile names behave as extension-less.
        fs::write(dir.path().join("archive"), b"x").unwrap();
        assert_eq!(
            resolve_unique_path(dir.path(), "archive"),
            dir.path().join("archive (1)")
        );
        fs::write(dir.path().join(".hidden"), b"x").unwrap();
        assert_eq!(
            resolve_unique_path(dir.path(), ".hidden"),
            dir.path().join(".hidden (1)")
        );
    }

    // ----- FileSender -----

    /// Hard step cap so any future state-machine runaway fails fast as a
    /// test failure instead of accumulating unbounded memory (the OOM that
    /// killed two agent sessions came from an END re-emission loop).
    const MAX_PUMP_STEPS: usize = 10_000;

    /// Drives the sender, optionally auto-acking every emitted chunk.
    /// Returns the emitted chunks and a marker for the terminal poll result.
    fn pump(sender: &mut FileSender, now_ms: u64, auto_ack: bool) -> (Vec<FileChunk>, String) {
        let mut chunks = Vec::new();
        let terminal;
        let mut steps = 0usize;
        loop {
            steps += 1;
            assert!(
                steps <= MAX_PUMP_STEPS,
                "sender state machine failed to terminate (runaway emission)"
            );
            match sender.poll_chunk(now_ms) {
                SenderPoll::Emit(cmd) => {
                    let ControlCommand::FileTransferChunk(chunk) = cmd else {
                        panic!("expected FileTransferChunk");
                    };
                    let tid = chunk.transfer_id;
                    let status = 0;
                    chunks.push(chunk);
                    if auto_ack {
                        sender.on_ack(tid, status);
                    }
                }
                SenderPoll::WaitAck => {
                    terminal = "WaitAck".to_owned();
                    break;
                }
                SenderPoll::Completed => {
                    terminal = "Completed".to_owned();
                    break;
                }
                SenderPoll::Aborted { chunk, reason } => {
                    if let Some(ControlCommand::FileTransferChunk(c)) = chunk {
                        chunks.push(c);
                    }
                    terminal = format!("Aborted: {reason}");
                    break;
                }
            }
        }
        (chunks, terminal)
    }

    fn write_temp_file(dir: &tempfile::TempDir, content: &[u8]) -> PathBuf {
        let path = dir.path().join("upload.bin");
        fs::write(&path, content).unwrap();
        path
    }

    #[test]
    fn sender_happy_path_stop_and_wait() {
        let dir = tempfile::tempdir().unwrap();
        let path = write_temp_file(&dir, b"hello world");
        let mut sender = FileSender::open_with(
            SenderConfig {
                chunk_size: 4,
                ack_timeout_ms: 0, // disable; auto-acked pump never times out
                in_flight: 1,
            },
            7,
            &path,
            "greeting.txt",
        )
        .unwrap();
        assert_eq!(sender.transfer_id(), 7);
        assert_eq!(sender.file_name(), "greeting.txt");
        assert_eq!(sender.total_size(), 11);

        let (chunks, terminal) = pump(&mut sender, 0, true);
        assert_eq!(terminal, "Completed");
        assert_eq!(chunks.len(), 1 + 3 + 1); // START + 3 DATA + END
        assert!(chunks[0].flags & START != 0);
        assert_eq!(chunks[0].file_name, "greeting.txt");
        assert_eq!(chunks[0].total_size, 11);
        assert!(chunks[0].data.is_empty());
        let data: Vec<&[u8]> = chunks[1..4].iter().map(|c| c.data.as_slice()).collect();
        assert_eq!(
            data,
            vec![b"hell".as_slice(), b"o wo".as_slice(), b"rld".as_slice()]
        );
        for c in &chunks[1..4] {
            assert!(c.flags & DATA != 0 && c.flags & START == 0 && c.flags & END == 0);
            assert_eq!(c.transfer_id, 7);
        }
        assert!(chunks[4].flags & END != 0);
        assert!(chunks[4].data.is_empty());
        assert!(sender.is_done());
        assert!(sender.failure_reason().is_none());
        assert_eq!(
            sender.progress(),
            TransferProgress {
                transfer_id: 7,
                file_name: "greeting.txt".to_owned(),
                transferred_bytes: 11,
                total_bytes: 11,
            }
        );
        // Polling after completion stays Completed.
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Completed));
    }

    #[test]
    fn sender_empty_file_sends_start_then_end() {
        let dir = tempfile::tempdir().unwrap();
        let path = write_temp_file(&dir, b"");
        let mut sender = FileSender::open_with(
            SenderConfig {
                chunk_size: 512,
                ack_timeout_ms: 0,
                in_flight: 1,
            },
            1,
            &path,
            "empty.dat",
        )
        .unwrap();
        let (chunks, terminal) = pump(&mut sender, 0, true);
        assert_eq!(terminal, "Completed");
        assert_eq!(chunks.len(), 2);
        assert!(chunks[0].flags & START != 0);
        assert_eq!(chunks[0].total_size, 0);
        assert!(chunks[1].flags & END != 0);
    }

    #[test]
    fn sender_stale_and_duplicate_acks_are_ignored() {
        let dir = tempfile::tempdir().unwrap();
        let path = write_temp_file(&dir, b"abc");
        // Explicit stop-and-wait: this test pins the window/ack semantics.
        let mut sender = FileSender::open_with(
            SenderConfig {
                chunk_size: 512,
                ack_timeout_ms: 0,
                in_flight: 1,
            },
            9,
            &path,
            "abc.bin",
        )
        .unwrap();

        // START emitted; wait for its ack.
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_)));
        assert!(matches!(sender.poll_chunk(0), SenderPoll::WaitAck));

        // Wrong transfer id: ignored, still waiting.
        assert_eq!(sender.on_ack(8, 0), AckOutcome::Ignored);
        assert!(matches!(sender.poll_chunk(0), SenderPoll::WaitAck));

        // Duplicate OK acks for the right id with nothing outstanding are
        // stale: ignored, so they cannot release phantom window slots.
        assert_eq!(sender.on_ack(9, 0), AckOutcome::Applied);
        assert_eq!(sender.on_ack(9, 0), AckOutcome::Ignored);
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_))); // DATA proceeds
    }

    #[test]
    fn sender_error_ack_rejects_transfer() {
        let dir = tempfile::tempdir().unwrap();
        let path = write_temp_file(&dir, b"abc");
        let mut sender = FileSender::open(3, &path, "abc.bin").unwrap();
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_)));
        let reason = match sender.on_ack(3, 1) {
            AckOutcome::DeviceRejected(reason) => reason,
            other => panic!("expected DeviceRejected, got {other:?}"),
        };
        assert!(reason.contains("error status 1"));
        assert!(sender.is_done());
        // No ABORT chunk: the device already reported the failure.
        match sender.poll_chunk(0) {
            SenderPoll::Aborted { chunk, reason } => {
                assert!(chunk.is_none());
                assert!(reason.contains("error status 1"));
            }
            other => panic!("expected Aborted, got {other:?}"),
        }
    }

    #[test]
    fn sender_ack_timeout_aborts_with_abort_chunk() {
        let dir = tempfile::tempdir().unwrap();
        let path = write_temp_file(&dir, b"abc");
        let mut sender = FileSender::open_with(
            SenderConfig {
                chunk_size: 512,
                ack_timeout_ms: 1000,
                in_flight: 1,
            },
            5,
            &path,
            "slow.bin",
        )
        .unwrap();
        assert!(matches!(sender.poll_chunk(100), SenderPoll::Emit(_))); // START at t=100
        assert!(matches!(sender.poll_chunk(100 + 999), SenderPoll::WaitAck));
        match sender.poll_chunk(100 + 1000) {
            SenderPoll::Aborted { chunk, reason } => {
                assert!(reason.contains("ack timeout"));
                let Some(ControlCommand::FileTransferChunk(c)) = chunk else {
                    panic!("expected ABORT chunk");
                };
                assert_eq!(c.transfer_id, 5);
                assert_eq!(c.flags, ABORT);
            }
            other => panic!("expected Aborted, got {other:?}"),
        }
        assert!(sender.is_done());
        // Subsequent polls repeat the abort without another chunk.
        match sender.poll_chunk(2000) {
            SenderPoll::Aborted { chunk, .. } => assert!(chunk.is_none()),
            other => panic!("expected Aborted, got {other:?}"),
        }
    }

    #[test]
    fn sender_cancel_mid_transfer() {
        let dir = tempfile::tempdir().unwrap();
        let path = write_temp_file(&dir, b"abcdef");
        let mut sender = FileSender::open_with(
            SenderConfig {
                chunk_size: 2,
                ack_timeout_ms: 0,
                in_flight: 1,
            },
            11,
            &path,
            "f.bin",
        )
        .unwrap();
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_))); // START
        sender.on_ack(11, 0);
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_))); // DATA "ab"

        let chunk = sender.cancel("user cancelled").unwrap();
        let ControlCommand::FileTransferChunk(c) = chunk else {
            panic!("expected FileTransferChunk");
        };
        assert_eq!(c.transfer_id, 11);
        assert_eq!(c.flags, ABORT);
        assert_eq!(c.file_name, "f.bin");
        assert!(sender.is_done());
        assert_eq!(sender.failure_reason(), Some("user cancelled"));
        // Second cancel is a no-op.
        assert!(sender.cancel("again").is_none());
    }

    #[test]
    fn sender_unexpected_eof_mid_transfer_aborts() {
        let dir = tempfile::tempdir().unwrap();
        let path = write_temp_file(&dir, &[0xAA; 100]);
        let mut sender = FileSender::open_with(
            SenderConfig {
                chunk_size: 64,
                ack_timeout_ms: 0,
                in_flight: 1,
            },
            21,
            &path,
            "shrinking.bin",
        )
        .unwrap();
        // START, ack, first DATA (64 bytes), ack.
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_)));
        sender.on_ack(21, 0);
        match sender.poll_chunk(0) {
            SenderPoll::Emit(ControlCommand::FileTransferChunk(c)) => {
                assert_eq!(c.data.len(), 64);
            }
            other => panic!("expected DATA emit, got {other:?}"),
        }
        sender.on_ack(21, 0);
        // The file shrinks underneath us: the remaining 36 bytes are gone.
        fs::write(&path, [0xBB; 10]).unwrap();
        match sender.poll_chunk(0) {
            SenderPoll::Aborted { chunk, reason } => {
                assert!(reason.contains("EOF") || reason.contains("read failed"));
                let Some(ControlCommand::FileTransferChunk(c)) = chunk else {
                    panic!("expected ABORT chunk");
                };
                assert_eq!(c.flags, ABORT);
            }
            other => panic!("expected Aborted, got {other:?}"),
        }
        assert_eq!(sender.progress().transferred_bytes, 64);
    }

    #[test]
    fn sender_window_depth_three_pipelines() {
        let dir = tempfile::tempdir().unwrap();
        let path = write_temp_file(&dir, &[0u8; 10]);
        let mut sender = FileSender::open_with(
            SenderConfig {
                chunk_size: 1,
                ack_timeout_ms: 0,
                in_flight: 3,
            },
            2,
            &path,
            "pipe.bin",
        )
        .unwrap();
        // Window open: START + DATA0 + DATA1 emitted, then the window fills.
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_)));
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_)));
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_)));
        assert!(matches!(sender.poll_chunk(0), SenderPoll::WaitAck));
        // Each ack releases exactly one slot.
        sender.on_ack(2, 0);
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Emit(_)));
        assert!(matches!(sender.poll_chunk(0), SenderPoll::WaitAck));
        // Drain the remaining chunks and acks: ack first (the window is
        // full here), then poll for exactly one more chunk. Completion only
        // on the ack following the emitted END chunk.
        for _ in 0..20 {
            sender.on_ack(2, 0);
            match sender.poll_chunk(0) {
                SenderPoll::Emit(_) => {}
                SenderPoll::Completed => break,
                other => panic!("unexpected poll state {other:?}"),
            }
        }
        assert!(sender.is_done());
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Completed));
    }

    /// REGRESSION GUARD for the memory bomb that OOM-killed two agent
    /// sessions (2026-11-29, ~14 GB anon RSS each): with the pre-fix state
    /// machine this exact scenario re-emitted a fresh END chunk on every
    /// poll forever, accumulating chunks without bound. The pump step cap
    /// and the `tests/no_bomb_allocations.rs` watchdog now also guard this.
    #[test]
    fn sender_unlimited_window_streams_then_waits_for_end_ack() {
        let dir = tempfile::tempdir().unwrap();
        let path = write_temp_file(&dir, &[0u8; 5]);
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
        let (chunks, terminal) = pump(&mut sender, 0, false);
        assert_eq!(terminal, "WaitAck");
        assert_eq!(chunks.len(), 7); // START + 5 DATA + END, all without acks
        assert!(chunks.iter().all(|c| c.flags & ABORT == 0));
        // One final OK ack (the END ack) completes the transfer even though
        // no per-chunk acks were ever delivered.
        assert_eq!(sender.on_ack(4, 0), AckOutcome::Applied);
        assert!(matches!(sender.poll_chunk(0), SenderPoll::Completed));
    }

    // ----- table-driven sender scenarios -----

    /// One scripted action fed into the sender under test.
    #[derive(Debug, Clone, Copy)]
    enum Act {
        /// Poll for the next chunk at the given monotonic time.
        Poll(u64),
        /// Deliver a `FileAck` for the given transfer id and status.
        Ack(u32, i32),
        /// Locally cancel with the given reason.
        Cancel(&'static str),
    }

    /// Canonical expected outcome, compared against the actual one.
    #[derive(Debug, PartialEq, Eq)]
    enum Exp {
        /// Emitted a chunk with the given phase tag (`start`/`data`/`end`).
        Emit(&'static str),
        WaitAck,
        Completed,
        /// Aborted; bool = an ABORT chunk was offered for forwarding.
        Aborted(bool),
        /// Ack outcome tag (`applied`/`ignored`/`rejected`).
        Ack(&'static str),
        /// Cancel outcome: bool = an ABORT chunk was returned.
        Cancel(bool),
    }

    /// Runs one scripted scenario against a fresh sender over a fresh temp
    /// file. Scenarios that reach a successful completion also verify that
    /// the payload was delivered exactly once.
    fn run_table_scenario(
        name: &str,
        cfg: (usize, u64, usize),
        tid: u32,
        file: &[u8],
        steps: &[(Act, Exp)],
    ) {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("in.bin");
        fs::write(&path, file).unwrap();
        let mut sender = FileSender::open_with(
            SenderConfig {
                chunk_size: cfg.0,
                ack_timeout_ms: cfg.1,
                in_flight: cfg.2,
            },
            tid,
            &path,
            "table.bin",
        )
        .unwrap();
        let mut payload = 0usize;
        for (i, (act, expected)) in steps.iter().enumerate() {
            let got = match *act {
                Act::Poll(now) => match sender.poll_chunk(now) {
                    SenderPoll::Emit(ControlCommand::FileTransferChunk(c)) => {
                        let tag = if c.flags & START != 0 {
                            "start"
                        } else if c.flags & END != 0 {
                            "end"
                        } else {
                            payload += c.data.len();
                            "data"
                        };
                        Exp::Emit(tag)
                    }
                    SenderPoll::Emit(other) => panic!("unexpected emit {other:?}"),
                    SenderPoll::WaitAck => Exp::WaitAck,
                    SenderPoll::Completed => Exp::Completed,
                    SenderPoll::Aborted { chunk, .. } => Exp::Aborted(chunk.is_some()),
                },
                Act::Ack(id, status) => match sender.on_ack(id, status) {
                    AckOutcome::Applied => Exp::Ack("applied"),
                    AckOutcome::Ignored => Exp::Ack("ignored"),
                    AckOutcome::DeviceRejected(_) => Exp::Ack("rejected"),
                },
                Act::Cancel(reason) => Exp::Cancel(sender.cancel(reason).is_some()),
            };
            assert_eq!(got, *expected, "scenario {name:?} step {i} act {act:?}");
        }
        if sender.is_done() && sender.failure_reason().is_none() {
            assert_eq!(
                payload,
                file.len(),
                "scenario {name:?}: completed transfer delivered the wrong payload"
            );
        }
    }

    /// One table scenario: (name, (chunk_size, ack_timeout_ms, in_flight),
    /// transfer id, file bytes, expected steps).
    type ScenarioCase = (
        &'static str,
        (usize, u64, usize),
        u32,
        Vec<u8>,
        Vec<(Act, Exp)>,
    );

    #[test]
    fn sender_state_machine_scenarios_table() {
        // (chunk_size, ack_timeout_ms, in_flight)
        let sw = (4usize, 0u64, 1usize); // stop-and-wait, timeout disabled

        let mut cases: Vec<ScenarioCase> = vec![
            (
                "stop_and_wait_full_cycle",
                sw,
                7,
                b"hello world".to_vec(),
                vec![
                    (Act::Poll(0), Exp::Emit("start")),
                    (Act::Ack(7, 0), Exp::Ack("applied")),
                    (Act::Poll(0), Exp::Emit("data")),
                    (Act::Ack(7, 0), Exp::Ack("applied")),
                    (Act::Poll(0), Exp::Emit("data")),
                    (Act::Ack(7, 0), Exp::Ack("applied")),
                    (Act::Poll(0), Exp::Emit("data")),
                    (Act::Ack(7, 0), Exp::Ack("applied")),
                    (Act::Poll(0), Exp::Emit("end")),
                    (Act::Ack(7, 0), Exp::Ack("applied")),
                    (Act::Poll(0), Exp::Completed),
                    (Act::Ack(7, 0), Exp::Ack("ignored")), // post-completion ack
                ],
            ),
            (
                "premature_and_foreign_acks_ignored",
                sw,
                9,
                b"abc".to_vec(),
                vec![
                    (Act::Ack(9, 0), Exp::Ack("ignored")), // nothing emitted yet
                    (Act::Poll(0), Exp::Emit("start")),
                    (Act::Ack(8, 0), Exp::Ack("ignored")), // wrong transfer id
                    (Act::Ack(9, 0), Exp::Ack("applied")),
                    (Act::Ack(9, 0), Exp::Ack("ignored")), // stale duplicate
                    (Act::Poll(0), Exp::Emit("data")),
                ],
            ),
            (
                "ack_timeout_aborts_with_abort_chunk",
                (512, 1000, 1),
                5,
                b"abc".to_vec(),
                vec![
                    (Act::Poll(100), Exp::Emit("start")),
                    (Act::Poll(100 + 999), Exp::WaitAck),
                    (Act::Poll(100 + 1000), Exp::Aborted(true)),
                    (Act::Poll(2000), Exp::Aborted(false)), // reason repeats, no new chunk
                ],
            ),
            (
                "error_ack_rejects_without_abort_chunk",
                sw,
                3,
                b"abc".to_vec(),
                vec![
                    (Act::Poll(0), Exp::Emit("start")),
                    (Act::Ack(3, 7), Exp::Ack("rejected")),
                    (Act::Poll(0), Exp::Aborted(false)),
                    (Act::Ack(3, 0), Exp::Ack("ignored")), // terminal state
                ],
            ),
            (
                "cancel_mid_transfer_then_second_cancel_none",
                (2, 0, 1),
                11,
                b"abcdef".to_vec(),
                vec![
                    (Act::Poll(0), Exp::Emit("start")),
                    (Act::Ack(11, 0), Exp::Ack("applied")),
                    (Act::Poll(0), Exp::Emit("data")),
                    (Act::Cancel("user cancelled"), Exp::Cancel(true)),
                    (Act::Cancel("again"), Exp::Cancel(false)),
                    (Act::Poll(0), Exp::Aborted(false)),
                ],
            ),
            // THE BOMB REGRESSION, as a table row: unlimited window, no
            // per-chunk acks. Pre-fix, everything after the first
            // `Exp::WaitAck` below emitted a fresh END chunk per poll and
            // grew the harness without bound.
            (
                "unlimited_window_no_end_runaway",
                (1, 0, IN_FLIGHT_UNLIMITED),
                4,
                b"abcde".to_vec(),
                vec![
                    (Act::Poll(0), Exp::Emit("start")),
                    (Act::Poll(0), Exp::Emit("data")),
                    (Act::Poll(0), Exp::Emit("data")),
                    (Act::Poll(0), Exp::Emit("data")),
                    (Act::Poll(0), Exp::Emit("data")),
                    (Act::Poll(0), Exp::Emit("data")),
                    (Act::Poll(0), Exp::Emit("end")),
                    (Act::Poll(0), Exp::WaitAck), // no second END, ever
                    (Act::Poll(0), Exp::WaitAck),
                    (Act::Ack(4, 0), Exp::Ack("applied")), // the single END ack
                    (Act::Poll(0), Exp::Completed),
                ],
            ),
        ];

        // Pipelined window-3 drain, generated to keep the table readable:
        // 10 one-byte DATA chunks + START + END through a 3-deep window.
        let mut pipeline = vec![
            (Act::Poll(0), Exp::Emit("start")),
            (Act::Poll(0), Exp::Emit("data")),
            (Act::Poll(0), Exp::Emit("data")),
            (Act::Poll(0), Exp::WaitAck),
        ];
        for _ in 0..8 {
            pipeline.push((Act::Ack(2, 0), Exp::Ack("applied")));
            pipeline.push((Act::Poll(0), Exp::Emit("data")));
            pipeline.push((Act::Poll(0), Exp::WaitAck));
        }
        pipeline.push((Act::Ack(2, 0), Exp::Ack("applied")));
        pipeline.push((Act::Poll(0), Exp::Emit("end")));
        pipeline.push((Act::Ack(2, 0), Exp::Ack("applied")));
        pipeline.push((Act::Poll(0), Exp::Completed));
        cases.push((
            "pipelined_window3_completes",
            (1, 0, 3),
            2,
            vec![0u8; 10],
            pipeline,
        ));

        for (name, cfg, tid, file, steps) in &cases {
            run_table_scenario(name, *cfg, *tid, file, steps);
        }
    }

    #[test]
    fn sender_rejects_directories_and_derives_name_from_path() {
        let dir = tempfile::tempdir().unwrap();
        let sub = dir.path().join("subdir");
        std::fs::create_dir(&sub).unwrap();
        assert!(FileSender::open(1, &sub, "x").is_err());
        // Empty remote name falls back to the local file name.
        let path = write_temp_file(&dir, b"x");
        let sender = FileSender::open(1, &path, "").unwrap();
        assert_eq!(sender.file_name(), "upload.bin");
    }

    // ----- FileReceiver -----

    fn chunk(tid: u32, flags: u8, name: &str, total: u64, data: &[u8]) -> FileChunk {
        FileChunk {
            transfer_id: tid,
            flags,
            file_name: name.to_owned(),
            total_size: total,
            data: data.to_vec(),
        }
    }

    fn part_file_count(dir: &Path) -> usize {
        fs::read_dir(dir)
            .unwrap()
            .filter_map(|entry| entry.ok())
            .filter(|entry| {
                entry
                    .file_name()
                    .to_string_lossy()
                    .starts_with(".opaldesk-")
            })
            .count()
    }

    #[test]
    fn receiver_normal_reassembly_saves_file() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());

        assert!(matches!(
            rx.on_chunk(chunk(1, START, "notes.txt", 11, b"")),
            ReceiveOutcome::Accepted
        ));
        assert_eq!(
            rx.progress(1),
            Some(TransferProgress {
                transfer_id: 1,
                file_name: "notes.txt".to_owned(),
                transferred_bytes: 0,
                total_bytes: 11,
            })
        );
        assert!(matches!(
            rx.on_chunk(chunk(1, DATA, "notes.txt", 11, b"hello ")),
            ReceiveOutcome::Accepted
        ));
        assert_eq!(rx.progress(1).unwrap().transferred_bytes, 6);
        match rx.on_chunk(chunk(1, DATA | END, "notes.txt", 11, b"world")) {
            ReceiveOutcome::Saved { transfer_id, path } => {
                assert_eq!(transfer_id, 1);
                assert_eq!(path, dir.path().join("notes.txt"));
            }
            other => panic!("expected Saved, got {other:?}"),
        }
        assert_eq!(
            fs::read(dir.path().join("notes.txt")).unwrap(),
            b"hello world"
        );
        assert_eq!(rx.active_transfers(), 0);
        assert_eq!(part_file_count(dir.path()), 0);
    }

    #[test]
    fn receiver_single_chunk_transfer_and_empty_file() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        // START|DATA|END in one chunk.
        match rx.on_chunk(chunk(2, START | DATA | END, "one.bin", 3, b"abc")) {
            ReceiveOutcome::Saved { path, .. } => {
                assert_eq!(fs::read(path).unwrap(), b"abc");
            }
            other => panic!("expected Saved, got {other:?}"),
        }
        // Empty file: START|END with no data.
        match rx.on_chunk(chunk(3, START | END, "empty.bin", 0, b"")) {
            ReceiveOutcome::Saved { path, .. } => {
                assert_eq!(fs::read(path).unwrap(), b"");
            }
            other => panic!("expected Saved, got {other:?}"),
        }
    }

    #[test]
    fn receiver_name_collision_gets_numbered_suffix() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        let run = |rx: &mut FileReceiver, tid: u32| {
            let _ = rx.on_chunk(chunk(tid, START, "a.txt", 2, b""));
            let _ = rx.on_chunk(chunk(tid, DATA, "a.txt", 2, b"hi"));
            rx.on_chunk(chunk(tid, END, "a.txt", 2, b""))
        };
        for (tid, expected) in [(1, "a.txt"), (2, "a (1).txt"), (3, "a (2).txt")] {
            match run(&mut rx, tid) {
                ReceiveOutcome::Saved { path, .. } => {
                    assert_eq!(path.file_name().unwrap().to_string_lossy(), expected);
                }
                other => panic!("expected Saved for {expected}, got {other:?}"),
            }
        }
    }

    #[test]
    fn receiver_sanitizes_traversal_names() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        let _ = rx.on_chunk(chunk(1, START | DATA, "../../../etc/evil.txt", 4, b"data"));
        match rx.on_chunk(chunk(1, END, "../../../etc/evil.txt", 4, b"")) {
            ReceiveOutcome::Saved { path, .. } => {
                assert_eq!(path, dir.path().join("evil.txt"));
            }
            other => panic!("expected Saved, got {other:?}"),
        }
        assert!(dir.path().join("evil.txt").exists());
        assert!(!dir.path().join("etc").exists());
    }

    #[test]
    fn receiver_bad_order_is_rejected_with_abort() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());

        // DATA for an unknown id without a name: rejected with ABORT.
        match rx.on_chunk(chunk(9, DATA, "", 0, b"zz")) {
            ReceiveOutcome::Rejected { abort, reason } => {
                let ControlCommand::FileTransferChunk(c) = abort else {
                    panic!("expected FileTransferChunk abort");
                };
                assert_eq!(c.transfer_id, 9);
                assert_eq!(c.flags, ABORT);
                assert!(reason.contains("unknown transfer id"));
            }
            other => panic!("expected Rejected, got {other:?}"),
        }
        // END for an unknown id without a name: rejected too.
        match rx.on_chunk(chunk(9, END, "", 0, b"")) {
            ReceiveOutcome::Rejected { abort, .. } => {
                let ControlCommand::FileTransferChunk(c) = abort else {
                    panic!("expected FileTransferChunk abort");
                };
                assert_eq!(c.flags, ABORT);
            }
            other => panic!("expected Rejected, got {other:?}"),
        }
        assert_eq!(part_file_count(dir.path()), 0);
    }

    #[test]
    fn receiver_pull_stream_without_start_is_tolerated() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        // Every pull chunk carries name + size, so a START-less stream works.
        let _ = rx.on_chunk(chunk(5, DATA, "pull.bin", 4, b"ab"));
        match rx.on_chunk(chunk(5, DATA | END, "pull.bin", 4, b"cd")) {
            ReceiveOutcome::Saved { path, .. } => assert_eq!(fs::read(path).unwrap(), b"abcd"),
            other => panic!("expected Saved, got {other:?}"),
        }
        // Unknown size (total 0) is accepted and only bounded by the cap.
        let _ = rx.on_chunk(chunk(6, DATA, "unknown.bin", 0, b"xyz"));
        match rx.on_chunk(chunk(6, END, "unknown.bin", 0, b"")) {
            ReceiveOutcome::Saved { path, .. } => assert_eq!(fs::read(path).unwrap(), b"xyz"),
            other => panic!("expected Saved, got {other:?}"),
        }
    }

    #[test]
    fn receiver_size_overflow_and_mismatch_clean_up_temp_files() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());

        // DATA overflow beyond the declared size.
        let _ = rx.on_chunk(chunk(1, START, "big.bin", 2, b""));
        match rx.on_chunk(chunk(1, DATA, "big.bin", 2, b"abc")) {
            ReceiveOutcome::Rejected { abort, reason } => {
                let ControlCommand::FileTransferChunk(c) = abort else {
                    panic!("expected FileTransferChunk abort");
                };
                assert_eq!(c.transfer_id, 1);
                assert_eq!(c.file_name, "big.bin");
                assert!(reason.contains("declared"));
            }
            other => panic!("expected Rejected, got {other:?}"),
        }

        // Size mismatch at END.
        let _ = rx.on_chunk(chunk(2, START, "short.bin", 5, b""));
        let _ = rx.on_chunk(chunk(2, DATA, "short.bin", 5, b"abc"));
        match rx.on_chunk(chunk(2, END, "short.bin", 5, b"")) {
            ReceiveOutcome::Rejected { reason, .. } => assert!(reason.contains("mismatch")),
            other => panic!("expected Rejected, got {other:?}"),
        }

        assert_eq!(rx.active_transfers(), 0);
        assert_eq!(part_file_count(dir.path()), 0);
        assert!(!dir.path().join("big.bin").exists());
    }

    #[test]
    fn receiver_remote_abort_cleans_up() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        let _ = rx.on_chunk(chunk(7, START, "gone.bin", 100, b""));
        let _ = rx.on_chunk(chunk(7, DATA, "gone.bin", 100, b"partial"));
        assert_eq!(part_file_count(dir.path()), 1);
        match rx.on_chunk(chunk(7, ABORT, "gone.bin", 0, b"")) {
            ReceiveOutcome::Aborted { transfer_id } => assert_eq!(transfer_id, 7),
            other => panic!("expected Aborted, got {other:?}"),
        }
        assert_eq!(rx.active_transfers(), 0);
        assert_eq!(part_file_count(dir.path()), 0);
        // ABORT for an unknown id is an accepted no-op.
        assert!(matches!(
            rx.on_chunk(chunk(99, ABORT, "", 0, b"")),
            ReceiveOutcome::Accepted
        ));
    }

    #[test]
    fn receiver_local_abort_all_on_session_end() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        let _ = rx.on_chunk(chunk(1, START | DATA, "one.bin", 5, b"aa"));
        let _ = rx.on_chunk(chunk(2, START | DATA, "two.bin", 5, b"bb"));
        assert_eq!(rx.active_transfers(), 2);
        assert_eq!(rx.abort_all(), 2);
        assert_eq!(rx.abort_all(), 0);
        assert_eq!(part_file_count(dir.path()), 0);
        assert!(!rx.abort(1));
    }

    #[test]
    fn receiver_concurrent_interleaved_transfers() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        let _ = rx.on_chunk(chunk(1, START, "one.txt", 3, b""));
        let _ = rx.on_chunk(chunk(2, START, "two.txt", 3, b""));
        let _ = rx.on_chunk(chunk(1, DATA, "one.txt", 3, b"aaa"));
        let _ = rx.on_chunk(chunk(2, DATA, "two.txt", 3, b"bbb"));
        match rx.on_chunk(chunk(2, END, "two.txt", 3, b"")) {
            ReceiveOutcome::Saved { path, .. } => assert_eq!(path, dir.path().join("two.txt")),
            other => panic!("expected Saved, got {other:?}"),
        }
        match rx.on_chunk(chunk(1, END, "one.txt", 3, b"")) {
            ReceiveOutcome::Saved { path, .. } => assert_eq!(path, dir.path().join("one.txt")),
            other => panic!("expected Saved, got {other:?}"),
        }
        assert_eq!(fs::read(dir.path().join("one.txt")).unwrap(), b"aaa");
        assert_eq!(fs::read(dir.path().join("two.txt")).unwrap(), b"bbb");
        let all = rx.progress_all();
        assert!(all.is_empty());
    }

    #[test]
    fn receiver_repeated_start_replaces_previous_transfer() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        let _ = rx.on_chunk(chunk(1, START | DATA, "doc.bin", 10, b"stale"));
        assert_eq!(rx.progress(1).unwrap().transferred_bytes, 5);
        // Same id restarts: previous temp file cleaned, progress reset.
        let _ = rx.on_chunk(chunk(1, START, "doc.bin", 3, b""));
        assert_eq!(rx.progress(1).unwrap().transferred_bytes, 0);
        let _ = rx.on_chunk(chunk(1, DATA | END, "doc.bin", 3, b"new"));
        // The stale partial never leaks into the final file.
        match rx.progress(1) {
            None => {}
            other => panic!("expected completed transfer, got {other:?}"),
        }
        assert_eq!(fs::read(dir.path().join("doc.bin")).unwrap(), b"new");
        assert_eq!(part_file_count(dir.path()), 0);
    }

    /// Two concurrent transfers with the same name must land on distinct
    /// numbered paths: the in-flight reservation set prevents the second
    /// START from picking a name the first transfer will rename onto.
    #[test]
    fn receiver_concurrent_same_name_transfers_do_not_clobber() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        let _ = rx.on_chunk(chunk(1, START, "same.txt", 4, b""));
        let _ = rx.on_chunk(chunk(2, START, "same.txt", 4, b""));
        let _ = rx.on_chunk(chunk(1, DATA, "same.txt", 4, b"aaaa"));
        let _ = rx.on_chunk(chunk(2, DATA, "same.txt", 4, b"bbbb"));
        match rx.on_chunk(chunk(1, END, "same.txt", 4, b"")) {
            ReceiveOutcome::Saved { path, .. } => assert_eq!(path, dir.path().join("same.txt")),
            other => panic!("expected Saved for tid 1, got {other:?}"),
        }
        match rx.on_chunk(chunk(2, END, "same.txt", 4, b"")) {
            ReceiveOutcome::Saved { path, .. } => {
                assert_eq!(path, dir.path().join("same (1).txt"));
            }
            other => panic!("expected Saved for tid 2, got {other:?}"),
        }
        assert_eq!(fs::read(dir.path().join("same.txt")).unwrap(), b"aaaa");
        assert_eq!(fs::read(dir.path().join("same (1).txt")).unwrap(), b"bbbb");
        assert_eq!(rx.active_transfers(), 0);
    }

    /// END for an unknown id with a name implicitly opens a transfer with
    /// the END-declared size; zero written bytes then mismatch and the
    /// implicitly created temp file is cleaned up.
    #[test]
    fn receiver_end_only_named_transfer_size_mismatch_is_rejected() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        match rx.on_chunk(chunk(12, END, "ghost.bin", 5, b"")) {
            ReceiveOutcome::Rejected { reason, .. } => assert!(reason.contains("mismatch")),
            other => panic!("expected Rejected, got {other:?}"),
        }
        assert_eq!(rx.active_transfers(), 0);
        assert_eq!(part_file_count(dir.path()), 0);
        assert!(!dir.path().join("ghost.bin").exists());
    }

    #[test]
    fn receiver_enforces_concurrency_and_size_caps() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_config(
            dir.path().to_path_buf(),
            FileReceiverConfig {
                max_concurrent: 2,
                max_file_bytes: 10,
            },
        );
        let _ = rx.on_chunk(chunk(1, START, "a.bin", 1, b""));
        let _ = rx.on_chunk(chunk(2, START, "b.bin", 1, b""));
        match rx.on_chunk(chunk(3, START, "c.bin", 1, b"")) {
            ReceiveOutcome::Rejected { reason, .. } => assert!(reason.contains("concurrent")),
            other => panic!("expected Rejected, got {other:?}"),
        }
        // A re-START of an active id still works (replaces itself first).
        assert!(matches!(
            rx.on_chunk(chunk(1, START, "a.bin", 1, b"")),
            ReceiveOutcome::Accepted
        ));
        // Oversized declaration is rejected before any file is opened.
        match rx.on_chunk(chunk(4, START, "huge.bin", 11, b"")) {
            ReceiveOutcome::Rejected { reason, .. } => assert!(reason.contains("cap")),
            other => panic!("expected Rejected, got {other:?}"),
        }
    }

    #[test]
    fn receiver_progress_snapshots_are_stable() {
        let dir = tempfile::tempdir().unwrap();
        let mut rx = FileReceiver::with_download_dir(dir.path().to_path_buf());
        let _ = rx.on_chunk(chunk(30, START, "x.bin", 9, b""));
        let _ = rx.on_chunk(chunk(10, START, "y.bin", 9, b""));
        let _ = rx.on_chunk(chunk(30, DATA, "x.bin", 9, b"123"));
        let all = rx.progress_all();
        assert_eq!(all.len(), 2);
        assert_eq!(all[0].transfer_id, 10); // sorted by id
        assert_eq!(all[1].transfer_id, 30);
        assert_eq!(all[1].transferred_bytes, 3);
        assert!(rx.progress(40).is_none());
    }

    #[test]
    fn transfer_id_allocator_is_monotonic() {
        let alloc = TransferIdAllocator::new();
        assert_eq!(alloc.next(), 1);
        assert_eq!(alloc.next(), 2);
        assert_eq!(alloc.next(), 3);
    }

    #[test]
    fn default_download_dir_uses_home() {
        // Only asserts shape: the function must never panic and must end
        // with the OpalDesk folder.
        let dir = default_download_dir();
        assert_eq!(dir.file_name().unwrap().to_string_lossy(), "OpalDesk");
    }
}
