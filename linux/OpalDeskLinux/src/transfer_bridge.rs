//! File transfer bridge: drag-in upload pump and drag-out clipboard offering.
//!
//! - Drag-in (`local file dropped on the OpalDesk window`): the input bridge
//!   resolves the dropped file to a local path and hands it to
//!   [`spawn_upload_pump`], which drives
//!   `opal_deskextras::file_transfer::FileSender` — the START → DATA* → END
//!   chunk state machine — and forwards each chunk as
//!   `ControlCommand::FileTransferChunk` through the session command channel.
//!   ACKs arrive back as `SessionEvent::FileAck` (wired through
//!   `session_runner::EventHooks::ack_tx`).
//! - Drag-out (`SessionEvent::FilePullChunk` aggregated by the events loop):
//!   the saved file is offered on the Wayland clipboard as a `text/uri-list`
//!   payload so it can be pasted into any file manager (see the delivery
//!   report for the drag-out deviation note).

use std::collections::VecDeque;
use std::path::{Path, PathBuf};
use std::sync::mpsc::{Receiver, RecvTimeoutError};
use std::time::{Duration, Instant};

use opal_contract::ControlCommand;
use opal_deskextras::file_transfer::{AckOutcome, FileSender, SenderConfig, SenderPoll};
use opalcast_session::SessionHandle;

use crate::opal_log;

/// Uploads remembered while one transfer is active (a multi-file drop is
/// delivered as a burst of `UploadMsg::Upload` messages; they queue here and
/// start one by one as the active transfer reaches a terminal state).
pub const MAX_QUEUED_UPLOADS: usize = 32;

/// One message for the upload pump: a drag-in upload request (from the
/// input bridge) or an upload acknowledgement (from the session events
/// loop). Both share one channel so the pump can block on a single receiver.
#[derive(Debug)]
pub enum UploadMsg {
    /// Start uploading a local file to the device.
    Upload(UploadRequest),
    /// `SessionEvent::FileAck` payload.
    Ack {
        /// Transfer the ack belongs to.
        transfer_id: u32,
        /// Device-side status (0 = ok).
        status: i32,
    },
}

/// One queued drag-in upload.
#[derive(Debug)]
pub struct UploadRequest {
    /// Local file to upload (must be a regular file).
    pub path: PathBuf,
    /// Remote name (empty = keep the local file name).
    pub remote_name: String,
}

/// Spawns the drag-in upload pump thread.
///
/// The daemon's `FileTransferReceiver` only ever acknowledges END (ok) and
/// failures — never individual START/DATA chunks — so the sender streams with
/// an **unlimited window** and waits only for the final END ack; a bounded
/// per-chunk ack window would deadlock any file larger than the window.
/// Flow control instead comes from the session handle's byte budget
/// ([`SessionHandle::reserve_file_budget`]): each chunk reserves its payload
/// bytes and the session worker releases them once the frame left the
/// command queue, so at most
/// [`DEFAULT_FILE_BUDGET_BYTES`](opalcast_session::DEFAULT_FILE_BUDGET_BYTES)
/// of upload payload may sit queued in memory no matter how large the file
/// or how slow the socket.
pub fn spawn_upload_pump(
    handle: SessionHandle,
    rx: Receiver<UploadMsg>,
) -> std::thread::JoinHandle<()> {
    std::thread::Builder::new()
        .name("opalcast-upload".to_string())
        .spawn(move || run_upload_pump(handle, rx))
        .expect("spawn upload pump thread")
}

fn run_upload_pump(handle: SessionHandle, rx: Receiver<UploadMsg>) {
    let allocator = opal_deskextras::file_transfer::TransferIdAllocator::new();
    // Default config = unlimited ack window: compatible with the daemon's
    // END-only ACK contract (see `spawn_upload_pump`).
    let config = SenderConfig::default();
    let ack_timeout_ms = config.ack_timeout_ms;
    let mut sender: Option<FileSender> = None;
    let mut pending: VecDeque<UploadRequest> = VecDeque::new();
    // Watchdog bookkeeping: monotonic timestamp of the most recent chunk
    // emission and the resulting deadline for the next END ack (`None`
    // while nothing is outstanding).
    let mut last_emit_ms: u64 = 0;
    let mut ack_deadline_ms: Option<u64> = None;

    loop {
        // Wait for the next message. While a transfer awaits its END ack,
        // the wait is bounded by the ack deadline so a lost ack (or a dead
        // session that never answers) trips the sender's watchdog instead of
        // wedging the pump forever.
        let msg = match ack_deadline_ms {
            None => match rx.recv() {
                Ok(msg) => Some(msg),
                Err(_) => return, // all senders dropped: front-end shut down
            },
            Some(deadline) => {
                let wait = Duration::from_millis(deadline.saturating_sub(monotonic_ms()).max(1));
                match rx.recv_timeout(wait) {
                    Ok(msg) => Some(msg),
                    Err(RecvTimeoutError::Timeout) => None, // deadline tick
                    Err(RecvTimeoutError::Disconnected) => return,
                }
            }
        };

        if let Some(msg) = msg {
            match msg {
                UploadMsg::Upload(request) => {
                    if pending.len() >= MAX_QUEUED_UPLOADS {
                        opal_log!(
                            "FILE",
                            "WARN upload queue full ({}); dropped {}",
                            MAX_QUEUED_UPLOADS,
                            request.path.display()
                        );
                    } else {
                        pending.push_back(request);
                    }
                }
                UploadMsg::Ack {
                    transfer_id,
                    status,
                } => {
                    if let Some(active) = sender.as_mut() {
                        match active.on_ack(transfer_id, status) {
                            AckOutcome::Applied | AckOutcome::Ignored => {}
                            AckOutcome::DeviceRejected(reason) => {
                                opal_log!(
                                    "FILE",
                                    "WARN device rejected transfer {}: {reason}",
                                    active.file_name()
                                );
                                active.cancel("device rejected the transfer");
                            }
                        }
                    }
                }
            }
        }

        // Drive the active transfer to a wait/terminal state, then start the
        // next queued upload while the slot is free.
        loop {
            if sender.is_none() {
                let Some(request) = pending.pop_front() else {
                    break;
                };
                let transfer_id = allocator.next();
                match FileSender::open_with(
                    config.clone(),
                    transfer_id,
                    &request.path,
                    &request.remote_name,
                ) {
                    Ok(opened) => {
                        opal_log!(
                            "FILE",
                            "upload started: {} -> '{}' ({} bytes, transfer {transfer_id})",
                            request.path.display(),
                            opened.file_name(),
                            opened.total_size()
                        );
                        sender = Some(opened);
                    }
                    Err(err) => {
                        opal_log!(
                            "FILE",
                            "WARN upload open failed for {}: {err}",
                            request.path.display()
                        );
                        continue; // try the next queued upload, if any
                    }
                }
            }
            let Some(mut active) = sender.take() else {
                break;
            };
            match active.poll_chunk(monotonic_ms()) {
                SenderPoll::Emit(command) => {
                    let bytes = transfer_payload_bytes(&command);
                    if bytes > 0 && !handle.reserve_file_budget(bytes) {
                        // Session terminated or this chunk exceeds the
                        // configured capacity: do not wait indefinitely.
                        opal_log!(
                            "FILE",
                            "WARN upload aborted (session closed or file budget too small): {}",
                            active.file_name()
                        );
                        if handle.is_running() {
                            if let Some(abort) = active.cancel("file budget too small") {
                                let _ = handle.command(abort);
                            }
                        }
                        pending.clear();
                        break;
                    }
                    match handle.command(command) {
                        Ok(()) => {
                            last_emit_ms = monotonic_ms();
                            sender = Some(active);
                        }
                        Err(err) => {
                            // Command channel closed: the session is gone;
                            // drain the queue so it cannot shadow later runs.
                            opal_log!("FILE", "WARN upload dropped (session closed): {err}");
                            pending.clear();
                            break;
                        }
                    }
                }
                SenderPoll::WaitAck => {
                    sender = Some(active);
                    break;
                }
                SenderPoll::Completed => {
                    opal_log!(
                        "FILE",
                        "upload complete: {} (transfer {})",
                        active.file_name(),
                        active.transfer_id()
                    );
                    // Slot freed: the next loop iteration starts the next
                    // queued upload, if any.
                }
                SenderPoll::Aborted { chunk, reason } => {
                    opal_log!("FILE", "WARN upload aborted: {reason}");
                    if let Some(chunk) = chunk {
                        let _ = handle.command(chunk);
                    }
                }
            }
        }

        // Recompute the bounded-wait state: the pump only waits with a
        // deadline while a transfer is actually outstanding (WAIT_ACK);
        // terminal states must fall back to the blocking recv so a stale
        // deadline cannot spin the loop.
        ack_deadline_ms = if sender.is_some() && ack_timeout_ms > 0 {
            Some(last_emit_ms.saturating_add(ack_timeout_ms))
        } else {
            None
        };
    }
}

/// Payload bytes a command occupies in the file-transfer budget (0 for
/// anything that is not a file chunk).
fn transfer_payload_bytes(command: &ControlCommand) -> usize {
    match command {
        ControlCommand::FileTransferChunk(chunk) => chunk.data.len(),
        _ => 0,
    }
}

/// Monotonic milliseconds on a process-wide base.
///
/// The base `Instant` is captured once and every call measures against it:
/// `Instant::now().elapsed()` (the previous implementation) always measures
/// a freshly created instant and returns ~0, so the sender watchdog never
/// fired.
pub fn monotonic_ms() -> u64 {
    static BASE: std::sync::OnceLock<Instant> = std::sync::OnceLock::new();
    BASE.get_or_init(Instant::now).elapsed().as_millis() as u64
}

/// Offers `path` on the Wayland clipboard as a `file://` URI
/// (`text/uri-list` + `text/plain`) so a received file can be pasted into a
/// file manager (drag-out v1; see the delivery report for the interactive
/// `start_drag` deviation).
pub fn offer_file_via_clipboard(path: &Path) {
    let absolute = match std::fs::canonicalize(path) {
        Ok(absolute) => absolute,
        Err(err) => {
            opal_log!("FILE", "WARN cannot canonicalize {}: {err}", path.display());
            return;
        }
    };
    let uri = format!("file://{}", percent_encode_path(&absolute));
    let uri_list = format!("{uri}\r\n");
    let text = format!("{}\n", absolute.display());

    let sources = vec![
        wl_clipboard_rs::copy::MimeSource {
            source: wl_clipboard_rs::copy::Source::Bytes(uri_list.into_bytes().into()),
            mime_type: wl_clipboard_rs::copy::MimeType::Specific("text/uri-list".to_string()),
        },
        wl_clipboard_rs::copy::MimeSource {
            source: wl_clipboard_rs::copy::Source::Bytes(text.into_bytes().into()),
            mime_type: wl_clipboard_rs::copy::MimeType::Text,
        },
    ];
    let mut options = wl_clipboard_rs::copy::Options::new();
    options.clipboard(wl_clipboard_rs::copy::ClipboardType::Regular);
    match options.copy_multi(sources) {
        Ok(()) => opal_log!("CLIPBOARD", "offered file on clipboard: {uri}"),
        Err(err) => opal_log!("CLIPBOARD", "WARN clipboard offer failed: {err}"),
    }
}

/// Reads the contents of a dropped URI list and resolves local file paths.
///
/// Returns one path per `file://` line that exists locally; bounded input
/// (see [`MAX_URI_LIST_BYTES`]) per the memory discipline.
pub const MAX_URI_LIST_BYTES: usize = 64 * 1024;

/// Parses a `text/uri-list` body into existing local file paths.
pub fn parse_uri_list(body: &str) -> Vec<PathBuf> {
    let mut paths = Vec::new();
    for line in body.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let Some(rest) = line.strip_prefix("file://") else {
            continue;
        };
        // Remote authorities are not local paths, even if the same path
        // happens to exist on this machine.
        let raw_path = match rest.find('/') {
            Some(index)
                if rest[..index].is_empty() || rest[..index].eq_ignore_ascii_case("localhost") =>
            {
                &rest[index..]
            }
            None => continue,
            Some(_) => continue,
        };
        let path = percent_decode_path(raw_path);
        let candidate = PathBuf::from(&path);
        if candidate.is_file() {
            paths.push(candidate);
        }
    }
    paths
}

/// Minimal `%XX` decoding for file URIs (no external dependency).
fn percent_decode_path(raw: &str) -> String {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        if bytes[index] == b'%' && index + 2 < bytes.len() {
            let hex = &raw[index + 1..index + 3];
            if let Ok(byte) = u8::from_str_radix(hex, 16) {
                out.push(byte);
                index += 3;
                continue;
            }
        }
        out.push(bytes[index]);
        index += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Percent-encodes a filesystem path for a `file://` URI (RFC 3986 / RFC
/// 8089): unreserved characters and `/` pass through, every other byte
/// (space, `#`, `%`, `?`, non-ASCII, ...) becomes a `%XX` UTF-8 triplet.
///
/// The inverse of [`percent_decode_path`]: file names with spaces, `#`, `%`
/// or non-ASCII characters must never be concatenated into the URI verbatim
/// — a file manager receiving such an ambiguous list may fail the paste.
pub fn percent_encode_path(path: &Path) -> String {
    let bytes = path_bytes(path);
    let mut out = String::with_capacity(bytes.len());
    for &byte in bytes.as_ref() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'.' | b'_' | b'~' | b'/' => {
                out.push(byte as char);
            }
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

/// Raw path bytes: byte-accurate on unix (paths need not be valid UTF-8);
/// lossy elsewhere.
#[cfg(unix)]
fn path_bytes(path: &Path) -> std::borrow::Cow<'_, [u8]> {
    use std::os::unix::ffi::OsStrExt;
    std::borrow::Cow::Borrowed(path.as_os_str().as_bytes())
}

#[cfg(not(unix))]
fn path_bytes(path: &Path) -> std::borrow::Cow<'_, [u8]> {
    std::borrow::Cow::Owned(path.as_os_str().to_string_lossy().into_owned().into_bytes())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uri_list_parsing_and_decoding() {
        let body = "# comment\nfile:///tmp/a%20b.txt\r\nfile://localhost/tmp/c.txt\nhttps://example.com/x\n";
        let paths = parse_uri_list(body);
        // Only existing files resolve.
        assert!(paths.iter().all(|p| p.is_file()));
        // The decoding itself is exercised via percent_decode_path.
        assert_eq!(percent_decode_path("/tmp/a%20b.txt"), "/tmp/a b.txt");
        assert_eq!(percent_decode_path("/tmp/plain.txt"), "/tmp/plain.txt");
        assert_eq!(percent_decode_path("/tmp/bad%zz.txt"), "/tmp/bad%zz.txt");
    }

    #[test]
    fn uri_list_decode_matches_files() {
        let dir = tempfile::tempdir().expect("tempdir");
        let file = dir.path().join("with space.txt");
        std::fs::write(&file, b"x").expect("write");
        let body = format!("file://{}\r\n", percent_encode_path(&file));
        let paths = parse_uri_list(&body);
        assert_eq!(paths.len(), 1);
        assert_eq!(paths[0], file);
    }

    #[test]
    fn uri_list_rejects_remote_authorities() {
        let dir = tempfile::tempdir().expect("tempdir");
        let file = dir.path().join("local.txt");
        std::fs::write(&file, b"local").expect("write");
        let path = percent_encode_path(&file);
        let body = format!("file://server{path}\nfile://evil%2ehost{path}\nfile://localhost{path}\nfile://LOCALHOST{path}\nfile://{path}\n");
        assert_eq!(
            parse_uri_list(&body),
            vec![file.clone(), file.clone(), file]
        );
    }

    /// Encoding must survive every character a file name may legally carry:
    /// spaces, `#`, `%`, `?`, quotes and non-ASCII, and must round-trip
    /// through [`parse_uri_list`]'s decoder.
    #[test]
    fn percent_encoding_covers_ambiguous_characters() {
        assert_eq!(
            percent_encode_path(Path::new("/tmp/plain.txt")),
            "/tmp/plain.txt"
        );
        assert_eq!(
            percent_encode_path(Path::new("/tmp/a b.txt")),
            "/tmp/a%20b.txt"
        );
        assert_eq!(
            percent_encode_path(Path::new("/tmp/a#b.txt")),
            "/tmp/a%23b.txt"
        );
        assert_eq!(
            percent_encode_path(Path::new("/tmp/a%b.txt")),
            "/tmp/a%25b.txt"
        );
        assert_eq!(
            percent_encode_path(Path::new("/tmp/a?b.txt")),
            "/tmp/a%3Fb.txt"
        );
        assert_eq!(
            percent_encode_path(Path::new("/tmp/正常.png")),
            "/tmp/%E6%AD%A3%E5%B8%B8.png"
        );
        assert_eq!(percent_encode_path(Path::new("/tmp/~._-")), "/tmp/~._-");

        // Round-trip: an encoded existing file parses back to itself.
        let dir = tempfile::tempdir().expect("tempdir");
        let file = dir.path().join("100% #progress 報告.txt");
        std::fs::write(&file, b"x").expect("write");
        let encoded = percent_encode_path(&file);
        assert!(!encoded.contains(' '), "no raw spaces on the wire");
        assert!(!encoded.contains('#'), "no raw fragments on the wire");
        let body = format!("file://{encoded}\r\n");
        let paths = parse_uri_list(&body);
        assert_eq!(paths, vec![file]);
    }
}
