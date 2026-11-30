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

use std::path::{Path, PathBuf};
use std::sync::mpsc::Receiver;
use std::time::Instant;

use opal_deskextras::file_transfer::{AckOutcome, FileSender, SenderConfig, SenderPoll};
use opalcast_session::SessionHandle;

use crate::opal_log;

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
/// The sender uses a bounded acknowledgement window (`in_flight = 4`): the
/// session command channel is unbounded, so streaming the whole file at once
/// would let megabytes of `FILE_TRANSFER_CHUNK` frames queue up in memory.
/// The window keeps the outstanding payload bounded at a few chunks.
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
    let config = SenderConfig {
        chunk_size: SenderConfig::default().chunk_size,
        ack_timeout_ms: SenderConfig::default().ack_timeout_ms,
        in_flight: 4,
    };
    let mut sender: Option<FileSender> = None;

    loop {
        let msg = match rx.recv() {
            Ok(msg) => msg,
            Err(_) => return, // all senders dropped: front-end shut down
        };
        match msg {
            UploadMsg::Upload(request) => {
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
                    }
                }
            }
            UploadMsg::Ack {
                transfer_id,
                status,
            } => {
                let Some(active) = sender.as_mut() else {
                    continue;
                };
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
        // Drain the bounded window: emit chunks until the sender waits for
        // an ack or reaches a terminal state.
        while let Some(active) = sender.as_mut() {
            match active.poll_chunk(monotonic_ms()) {
                SenderPoll::Emit(command) => {
                    let _ = handle.command(command);
                }
                SenderPoll::WaitAck => break,
                SenderPoll::Completed => {
                    opal_log!(
                        "FILE",
                        "upload complete: {} (transfer {})",
                        active.file_name(),
                        active.transfer_id()
                    );
                    sender = None;
                }
                SenderPoll::Aborted { chunk, reason } => {
                    opal_log!("FILE", "WARN upload aborted: {reason}");
                    if let Some(chunk) = chunk {
                        let _ = handle.command(chunk);
                    }
                    sender = None;
                }
            }
        }
    }
}

/// Monotonic milliseconds for the sender's ack watchdog.
pub fn monotonic_ms() -> u64 {
    Instant::now().elapsed().as_millis() as u64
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
    let uri = format!("file://{}", absolute.display());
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
        // Strip the authority component ("file://localhost/tmp/x" and
        // "file:///tmp/x" both resolve to "/tmp/x").
        let raw_path = match rest.find('/') {
            Some(index) => &rest[index..],
            None => continue,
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

    /// Minimal percent encoder for the test above (space only is needed).
    fn percent_encode_path(path: &Path) -> String {
        path.to_string_lossy()
            .chars()
            .flat_map(|c| {
                if c == ' ' {
                    vec!['%', '2', '0']
                } else {
                    vec![c]
                }
            })
            .collect()
    }
}
