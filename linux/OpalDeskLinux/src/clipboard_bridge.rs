//! Clipboard sync threads built on `wl-clipboard-rs` (wlr-data-control /
//! ext-data-control) and the `opal_deskextras::ClipboardSync` policy.
//!
//! Two threads per running front-end, sharing one policy instance:
//!
//! - [`spawn_remote_writer`]: receives `SessionEvent::ClipboardPush`
//!   payloads from the session events loop, runs
//!   [`ClipboardSync::on_remote_push`] and writes the accepted content into
//!   the local Wayland clipboard (text and/or PNG).
//! - [`spawn_local_watcher`]: watches the local clipboard for selection
//!   changes, reads the offered text/PNG back (bounded reads), and pushes
//!   local changes upstream through [`ClipboardSync::on_local_change`].
//!
//! Echo-loop suppression is the policy layer's job: after a remote push is
//! written locally, the watcher observes our own write and the shared
//! `ClipboardSync` suppresses the redundant uplink — provided the read-back
//! keeps the same *primary form* as the write (image payload → PNG bytes,
//! otherwise text), per the crate's primary-form convention.

use std::io::Read;
use std::sync::mpsc::Receiver;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use opal_contract::ClipboardPayload;
use opal_deskextras::clipboard::{
    ClipboardSync, LocalClipboard, RemoteApplyDecision, UplinkDecision, MAX_CLIPBOARD_IMAGE_BYTES,
};
use opalcast_session::SessionHandle;

use crate::opal_log;

/// Shared clipboard policy state.
pub type SharedSync = Arc<Mutex<ClipboardSync>>;

/// Creates the shared policy instance.
pub fn new_shared_sync() -> SharedSync {
    Arc::new(Mutex::new(ClipboardSync::new()))
}

/// Spawns the remote-push → local-write thread.
pub fn spawn_remote_writer(
    _handle: SessionHandle,
    rx: Receiver<ClipboardPayload>,
    sync: SharedSync,
) -> std::thread::JoinHandle<()> {
    std::thread::Builder::new()
        .name("opaldesk-clip-remote".to_string())
        .spawn(move || {
            while let Ok(payload) = rx.recv() {
                let decision = sync
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    .on_remote_push(&payload);
                match decision {
                    RemoteApplyDecision::WriteLocal(clip) => write_local(&clip),
                    RemoteApplyDecision::SuppressLoop => {}
                    RemoteApplyDecision::Empty | RemoteApplyDecision::InvalidImage => {
                        opal_log!(
                            "CLIPBOARD",
                            "remote push dropped ({})",
                            match decision {
                                RemoteApplyDecision::Empty => "empty",
                                RemoteApplyDecision::InvalidImage => "invalid image",
                                _ => "unreachable",
                            }
                        );
                    }
                }
            }
        })
        .expect("spawn clipboard remote writer")
}

/// Writes one clipboard snapshot into the local Wayland clipboard.
fn write_local(clip: &LocalClipboard) {
    use wl_clipboard_rs::copy::{ClipboardType, MimeSource, MimeType, Options, Source};

    let mut sources = Vec::new();
    if let Some(png) = &clip.png {
        sources.push(MimeSource {
            source: Source::Bytes(png.clone().into_boxed_slice()),
            mime_type: MimeType::Specific("image/png".to_string()),
        });
    }
    if !clip.text.is_empty() {
        sources.push(MimeSource {
            source: Source::Bytes(clip.text.clone().into_bytes().into_boxed_slice()),
            mime_type: MimeType::Text,
        });
    }
    if sources.is_empty() {
        return;
    }
    let mut options = Options::new();
    options.clipboard(ClipboardType::Regular);
    let result = options.copy_multi(sources);
    match result {
        Ok(()) => opal_log!(
            "CLIPBOARD",
            "applied remote content locally ({} bytes text, {} bytes png)",
            clip.text.len(),
            clip.png.as_ref().map_or(0, Vec::len)
        ),
        Err(err) => opal_log!("CLIPBOARD", "WARN local clipboard write failed: {err}"),
    }
}

/// Spawns the local-change watcher thread (regular clipboard only; primary
/// selection sync is a Wave 5 follow-up).
///
/// Exits (logging once) when the compositor offers no data-control protocol
/// or no seat — headless environments and the CI simply run without
/// clipboard uplink.
pub fn spawn_local_watcher(handle: SessionHandle, sync: SharedSync) -> std::thread::JoinHandle<()> {
    std::thread::Builder::new()
        .name("opaldesk-clip-watch".to_string())
        .spawn(move || run_local_watcher(handle, sync))
        .expect("spawn clipboard watcher")
}

fn run_local_watcher(handle: SessionHandle, sync: SharedSync) {
    use wl_clipboard_rs::paste::Seat;
    use wl_clipboard_rs::watch::{ClipboardEvent, ClipboardType, Watcher};

    let mut watcher = match Watcher::new(ClipboardType::Regular, Seat::Unspecified) {
        Ok(watcher) => watcher,
        Err(err) => {
            opal_log!(
                "CLIPBOARD",
                "INFO local clipboard watcher unavailable ({err}); uplink disabled"
            );
            return;
        }
    };
    opal_log!("CLIPBOARD", "local clipboard watcher active");
    loop {
        match watcher.next_event() {
            Ok(Some(ClipboardEvent::Changed {
                mime_types, offer, ..
            })) => {
                let mut offer = offer;
                let payload = read_offer(&mime_types, &mut offer);
                if let Some(payload) = payload {
                    let decision = sync
                        .lock()
                        .unwrap_or_else(std::sync::PoisonError::into_inner)
                        .on_local_change(&payload);
                    if let UplinkDecision::Push(command) = decision {
                        let _ = handle.command(command);
                        opal_log!(
                            "CLIPBOARD",
                            "pushed local content upstream ({} bytes text, {} bytes png)",
                            payload.text.len(),
                            payload.png.as_ref().map_or(0, Vec::len)
                        );
                    }
                }
            }
            Ok(Some(ClipboardEvent::Cleared { .. })) => {}
            Ok(None) => return, // cancelled
            Err(err) => {
                opal_log!("CLIPBOARD", "WARN clipboard watcher error: {err}; retrying");
                std::thread::sleep(Duration::from_millis(500));
            }
        }
    }
}

/// Read-back bound for clipboard text (memory discipline).
const MAX_TEXT_BYTES: usize = 4 * 1024 * 1024;

/// Reads text and PNG parts from one selection offer, building the payload
/// in the same primary form the writer uses (image wins when a valid PNG is
/// offered).
fn read_offer(
    mime_types: &[String],
    offer: &mut wl_clipboard_rs::watch::Offer<'_>,
) -> Option<ClipboardPayload> {
    let png = if mime_types.iter().any(|mime| mime == "image/png") {
        read_mime_bounded(offer, "image/png", MAX_CLIPBOARD_IMAGE_BYTES)
            .filter(|bytes| opal_deskextras::clipboard::is_valid_png_header(bytes))
    } else {
        None
    };
    let text_mime = mime_types.iter().find(|mime| {
        mime.as_str() == "text/plain;charset=utf-8"
            || mime.as_str() == "text/plain"
            || mime.as_str() == "UTF8_STRING"
            || mime.as_str().starts_with("text/")
    });
    let text = match text_mime {
        Some(mime) => read_mime_bounded(offer, mime.as_str(), MAX_TEXT_BYTES)
            .and_then(|bytes| String::from_utf8(bytes).ok())
            .unwrap_or_default(),
        None => String::new(),
    };
    if text.is_empty() && png.is_none() {
        return None;
    }
    Some(ClipboardPayload {
        seq: 0, // the policy layer owns the uplink sequence counter
        text,
        png,
    })
}

/// Receives one MIME type from the offer with a hard byte cap.
fn read_mime_bounded(
    offer: &mut wl_clipboard_rs::watch::Offer<'_>,
    mime: &str,
    cap: usize,
) -> Option<Vec<u8>> {
    let mut reader = match offer.receive(mime) {
        Ok(reader) => reader,
        Err(err) => {
            opal_log!("CLIPBOARD", "INFO offer receive '{mime}' failed: {err}");
            return None;
        }
    };
    let mut out = Vec::new();
    let mut chunk = [0u8; 16 * 1024];
    loop {
        match reader.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => {
                if out.len() + n > cap {
                    opal_log!(
                        "CLIPBOARD",
                        "WARN clipboard content exceeds {cap} byte cap; dropping '{mime}'"
                    );
                    return None;
                }
                out.extend_from_slice(&chunk[..n]);
            }
            Err(err) => {
                opal_log!("CLIPBOARD", "WARN clipboard read '{mime}' failed: {err}");
                return None;
            }
        }
    }
    if out.is_empty() {
        None
    } else {
        Some(out)
    }
}
