//! Clipboard synchronization policy for the OpalDesk Linux client.
//!
//! Bidirectional clipboard bridge between the OpalDesk device and the local
//! Wayland seat. The actual `wlr-data-control` I/O (reading offers, writing
//! them, PNG ↔ image mime bridging) is performed by the integration binary;
//! this module is the pure policy and state layer:
//!
//! - Downlink (`SessionEvent::ClipboardPush` → [`ClipboardSync::on_remote_push`]):
//!   validates the payload (PNG magic / 8 MiB cap), remembers the most recent
//!   remote content, and returns the instruction for writing the local
//!   clipboard.
//! - Uplink (local clipboard change → [`ClipboardSync::on_local_change`]):
//!   validates and normalizes the locally observed content, stamps a
//!   monotonic sequence number, and returns the ready-to-forward
//!   `ControlCommand::ClipboardPush`.
//!
//! # Loop suppression
//!
//! Clipboard syncing loops forever unless echoes are broken on both sides:
//! after the client writes remote content into the local seat, the
//! subsequent local change event carries the very same content and MUST NOT
//! be pushed upstream again (the device deduplicates symmetrically, see the
//! daemon `ClipboardSyncService`). Suppression compares a content hash of
//! the payload's *primary form* — the PNG bytes when a valid image is
//! present, otherwise the UTF-8 text — against:
//!
//! 1. the hash of the content most recently applied from the device, and
//! 2. the hash of the content most recently pushed upstream.
//!
//! The hash is 64-bit FNV-1a with a form tag. It is deliberately
//! non-cryptographic: it guards against accidental echo loops, not
//! adversaries.
//!
//! # Primary-form convention
//!
//! A payload carrying both text and a valid image is treated as an image
//! payload (the text rides along as a hint). The integration binary should
//! mirror this when reading the local clipboard back: build the
//! [`ClipboardPayload`] for [`ClipboardSync::on_local_change`] with the same
//! primary form it last wrote, otherwise one redundant uplink may be
//! emitted (harmless — the device deduplicates — but avoidable).

use opal_contract::{ClipboardPayload, ControlCommand};

/// Maximum accepted PNG byte length for clipboard payloads (8 MiB, mirroring
/// the daemon `ClipboardSyncService.MAX_CLIPBOARD_IMAGE_BYTES`).
pub const MAX_CLIPBOARD_IMAGE_BYTES: usize = 8 * 1024 * 1024;

/// PNG file signature every image payload must start with
/// (`89 50 4E 47 0D 0A 1A 0A`, same check as the daemon `isValidPngHeader`).
pub const PNG_MAGIC: [u8; 8] = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];

/// Returns `true` when `bytes` starts with the [`PNG_MAGIC`] signature.
///
/// Images shorter than the signature or with a different header are rejected
/// in both directions, exactly like the daemon does.
pub fn is_valid_png_header(bytes: &[u8]) -> bool {
    bytes.len() >= PNG_MAGIC.len() && bytes.starts_with(&PNG_MAGIC)
}

/// Content destined for the local Wayland clipboard after a remote push.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct LocalClipboard {
    /// Plain text content (empty for image-only payloads).
    pub text: String,
    /// Raw PNG bytes when the payload carries a validated image.
    pub png: Option<Vec<u8>>,
}

/// Decision returned by [`ClipboardSync::on_remote_push`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RemoteApplyDecision {
    /// Write this content to the local clipboard (wlr-data-control offer).
    WriteLocal(LocalClipboard),
    /// The payload duplicates content already applied from the device (or
    /// echoes what we pushed upstream); nothing to do.
    SuppressLoop,
    /// The payload carried neither usable text nor a usable image.
    Empty,
    /// The PNG part failed validation (magic or size) and there was no text
    /// to fall back on.
    InvalidImage,
}

/// Decision returned by [`ClipboardSync::on_local_change`].
#[derive(Debug, Clone)]
pub enum UplinkDecision {
    /// Forward this command into the session command channel.
    Push(ControlCommand),
    /// Content is identical to the last remote-applied or last uplinked
    /// payload; suppressed to break echo loops.
    SuppressLoop,
    /// The local clipboard had nothing usable to push.
    Empty,
}

/// Clipboard synchronization policy and state (one instance per session).
///
/// Sequence numbering mirrors the daemon `ClipboardSyncService`: uplink
/// sequence numbers start at 1 and increment monotonically; an incoming
/// sequence higher than the local counter bumps the counter so the two
/// sides never collide.
#[derive(Debug, Clone, Default)]
pub struct ClipboardSync {
    /// Last issued uplink sequence number (first uplink gets `1`).
    seq: u64,
    /// Content hash of the most recent payload applied from the device.
    last_remote_hash: Option<u64>,
    /// Highest sequence number observed from the device.
    last_remote_seq: Option<u64>,
    /// Content hash of the most recent payload pushed upstream.
    last_uplink_hash: Option<u64>,
    /// Most recent remote content (kept so the UI can re-apply it after a
    /// reconnect without asking the device again).
    last_remote_content: Option<LocalClipboard>,
}

impl ClipboardSync {
    /// Creates an empty synchronization state.
    pub fn new() -> Self {
        Self::default()
    }

    /// Handles a clipboard push from the device
    /// (`SessionEvent::ClipboardPush(ClipboardPayload)`).
    ///
    /// Validation: the PNG part (if any) must start with [`PNG_MAGIC`] and be
    /// at most [`MAX_CLIPBOARD_IMAGE_BYTES`] long; an invalid image is
    /// dropped and the text part (if any) is applied alone. Empty payloads
    /// are ignored. Content identical to what was most recently applied from
    /// the device or pushed upstream is suppressed (echo loop guard).
    pub fn on_remote_push(&mut self, payload: &ClipboardPayload) -> RemoteApplyDecision {
        // Sequence bookkeeping mirrors the daemon: bump regardless of whether
        // the content itself ends up applied.
        if payload.seq > self.seq {
            self.seq = payload.seq;
        }
        if payload.seq > 0 {
            self.last_remote_seq = Some(
                self.last_remote_seq
                    .map_or(payload.seq, |s| s.max(payload.seq)),
            );
        }

        let content = match normalize(payload.text.as_str(), payload.png.as_deref()) {
            Normalized::ImageAndText(clip) => clip,
            Normalized::TextOnly(clip) => clip,
            Normalized::InvalidImageOnly => return RemoteApplyDecision::InvalidImage,
            Normalized::Empty => return RemoteApplyDecision::Empty,
        };

        let hash = primary_hash(&content);
        if self.last_remote_hash == Some(hash) || self.last_uplink_hash == Some(hash) {
            return RemoteApplyDecision::SuppressLoop;
        }

        self.last_remote_hash = Some(hash);
        self.last_remote_content = Some(content.clone());
        RemoteApplyDecision::WriteLocal(content)
    }

    /// Handles a local clipboard change observed through `wlr-data-control`.
    ///
    /// The integration binary reads the seat clipboard and wraps the observed
    /// content in a [`ClipboardPayload`] (the `seq` field of the input is
    /// ignored — this layer owns the uplink counter). Returns the
    /// `ControlCommand::ClipboardPush` to forward upstream, or a
    /// suppression/empty decision.
    pub fn on_local_change(&mut self, content: &ClipboardPayload) -> UplinkDecision {
        let clip = match normalize(content.text.as_str(), content.png.as_deref()) {
            Normalized::ImageAndText(clip) => clip,
            Normalized::TextOnly(clip) => clip,
            Normalized::InvalidImageOnly => return UplinkDecision::Empty,
            Normalized::Empty => return UplinkDecision::Empty,
        };

        let hash = primary_hash(&clip);
        if self.last_remote_hash == Some(hash) || self.last_uplink_hash == Some(hash) {
            return UplinkDecision::SuppressLoop;
        }

        self.seq += 1;
        self.last_uplink_hash = Some(hash);
        UplinkDecision::Push(ControlCommand::ClipboardPush(ClipboardPayload {
            seq: self.seq,
            text: clip.text,
            png: clip.png,
        }))
    }

    /// Most recent content applied from the device, if any.
    pub fn last_remote_content(&self) -> Option<&LocalClipboard> {
        self.last_remote_content.as_ref()
    }

    /// Highest sequence number observed from the device, if any.
    pub fn last_remote_seq(&self) -> Option<u64> {
        self.last_remote_seq
    }
}

/// Result of validating/normalizing a payload's text + PNG parts.
enum Normalized {
    /// Valid image present (primary form); text rides along (may be empty).
    ImageAndText(LocalClipboard),
    /// No usable image; non-empty text.
    TextOnly(LocalClipboard),
    /// There was an image part but it failed validation, and no text.
    InvalidImageOnly,
    /// Neither usable text nor an image part at all.
    Empty,
}

/// Shared validation for both directions: drops an image part that fails the
/// PNG magic / size check and classifies what remains.
fn normalize(text: &str, png: Option<&[u8]>) -> Normalized {
    let valid_image =
        png.filter(|p| is_valid_png_header(p) && p.len() <= MAX_CLIPBOARD_IMAGE_BYTES);
    match (valid_image, text.is_empty()) {
        (Some(png), _) => Normalized::ImageAndText(LocalClipboard {
            text: text.to_owned(),
            png: Some(png.to_vec()),
        }),
        (None, false) => Normalized::TextOnly(LocalClipboard {
            text: text.to_owned(),
            png: None,
        }),
        (None, true) if png.is_some() => Normalized::InvalidImageOnly,
        (None, true) => Normalized::Empty,
    }
}

/// Content hash of a clipboard payload's primary form (FNV-1a 64 with a
/// form tag so text and image bytes cannot collide across forms).
fn primary_hash(content: &LocalClipboard) -> u64 {
    match &content.png {
        Some(png) => fnv1a64_tagged(0x02, png),
        None => fnv1a64_tagged(0x01, content.text.as_bytes()),
    }
}

/// 64-bit FNV-1a over `tag || bytes`.
fn fnv1a64_tagged(tag: u8, bytes: &[u8]) -> u64 {
    const FNV_OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
    const FNV_PRIME: u64 = 0x0000_0100_0000_01b3;
    let mut hash = FNV_OFFSET;
    hash ^= u64::from(tag);
    hash = hash.wrapping_mul(FNV_PRIME);
    for &byte in bytes {
        hash ^= u64::from(byte);
        hash = hash.wrapping_mul(FNV_PRIME);
    }
    hash
}

#[cfg(test)]
mod tests {
    use super::*;

    fn payload(seq: u64, text: &str) -> ClipboardPayload {
        ClipboardPayload {
            seq,
            text: text.to_owned(),
            png: None,
        }
    }

    fn png_payload(seq: u64, bytes: &[u8]) -> ClipboardPayload {
        ClipboardPayload {
            seq,
            text: String::new(),
            png: Some(bytes.to_vec()),
        }
    }

    fn minimal_png() -> Vec<u8> {
        let mut bytes = PNG_MAGIC.to_vec();
        bytes.extend_from_slice(b"rest-of-image");
        bytes
    }

    fn expect_push_text(decision: UplinkDecision, seq: u64, text: &str) {
        match decision {
            UplinkDecision::Push(ControlCommand::ClipboardPush(p)) => {
                assert_eq!(p.seq, seq);
                assert_eq!(p.text, text);
                assert!(p.png.is_none());
            }
            other => panic!("expected Push({seq}, {text:?}), got {other:?}"),
        }
    }

    #[test]
    fn png_header_validation() {
        assert!(is_valid_png_header(&minimal_png()));
        assert!(is_valid_png_header(&PNG_MAGIC)); // exactly the signature passes, like the daemon
        assert!(!is_valid_png_header(&[]));
        assert!(!is_valid_png_header(&PNG_MAGIC[..4]));
        let mut jpeg_like = vec![0xFF, 0xD8, 0xFF, 0xE0];
        jpeg_like.extend_from_slice(b"junk");
        assert!(!is_valid_png_header(&jpeg_like));
    }

    #[test]
    fn remote_text_push_then_local_echo_is_suppressed() {
        let mut sync = ClipboardSync::new();

        // Device pushes "hello".
        match sync.on_remote_push(&payload(5, "hello")) {
            RemoteApplyDecision::WriteLocal(clip) => {
                assert_eq!(clip.text, "hello");
                assert!(clip.png.is_none());
            }
            other => panic!("expected WriteLocal, got {other:?}"),
        }
        assert_eq!(sync.last_remote_seq(), Some(5));

        // The wlr write surfaces as a local change with identical content.
        match sync.on_local_change(&payload(0, "hello")) {
            UplinkDecision::SuppressLoop => {}
            other => panic!("expected SuppressLoop, got {other:?}"),
        }

        // User copies something new: pushed up with a monotonic seq.
        expect_push_text(sync.on_local_change(&payload(0, "world")), 6, "world");

        // The device echoes "world" back: suppressed too.
        match sync.on_remote_push(&payload(6, "world")) {
            RemoteApplyDecision::SuppressLoop => {}
            other => panic!("expected SuppressLoop, got {other:?}"),
        }
        // Re-applying identical device content is also a no-op.
        match sync.on_remote_push(&payload(7, "hello")) {
            RemoteApplyDecision::SuppressLoop => {}
            other => panic!("expected SuppressLoop, got {other:?}"),
        }
    }

    #[test]
    fn remote_seq_bumps_uplink_counter_daemon_style() {
        let mut sync = ClipboardSync::new();
        let _ = sync.on_remote_push(&payload(100, "a"));
        expect_push_text(sync.on_local_change(&payload(0, "b")), 101, "b");
        // A lower remote seq does not move the counter.
        let _ = sync.on_remote_push(&payload(3, "c"));
        expect_push_text(sync.on_local_change(&payload(0, "d")), 102, "d");
    }

    #[test]
    fn remote_image_push_validation_and_fallback() {
        let mut sync = ClipboardSync::new();
        let png = minimal_png();

        // Valid image applied (with its text hint).
        match sync.on_remote_push(&ClipboardPayload {
            seq: 1,
            text: "screenshot".to_owned(),
            png: Some(png.clone()),
        }) {
            RemoteApplyDecision::WriteLocal(clip) => {
                assert_eq!(clip.png.as_deref(), Some(png.as_slice()));
                assert_eq!(clip.text, "screenshot");
            }
            other => panic!("expected WriteLocal, got {other:?}"),
        }
        // Echo of the same image locally is suppressed (image-primary hash).
        match sync.on_local_change(&png_payload(0, &png)) {
            UplinkDecision::SuppressLoop => {}
            other => panic!("expected SuppressLoop, got {other:?}"),
        }

        // Invalid magic, no text: rejected outright.
        match sync.on_remote_push(&png_payload(2, b"not a png")) {
            RemoteApplyDecision::InvalidImage => {}
            other => panic!("expected InvalidImage, got {other:?}"),
        }
        // Invalid magic with text: falls back to the text part.
        match sync.on_remote_push(&ClipboardPayload {
            seq: 3,
            text: "fallback".to_owned(),
            png: Some(vec![0x12, 0x34]),
        }) {
            RemoteApplyDecision::WriteLocal(clip) => {
                assert_eq!(clip.text, "fallback");
                assert!(clip.png.is_none());
            }
            other => panic!("expected WriteLocal fallback, got {other:?}"),
        }
        // Oversized image (8 MiB + 1), no text: rejected.
        let oversized = vec![0u8; MAX_CLIPBOARD_IMAGE_BYTES + 1];
        let mut oversized = PNG_MAGIC
            .to_vec()
            .into_iter()
            .chain(oversized)
            .collect::<Vec<u8>>();
        oversized.truncate(MAX_CLIPBOARD_IMAGE_BYTES + 1);
        assert!(oversized.len() > MAX_CLIPBOARD_IMAGE_BYTES);
        match sync.on_remote_push(&png_payload(4, &oversized)) {
            RemoteApplyDecision::InvalidImage => {}
            other => panic!("expected InvalidImage, got {other:?}"),
        }
    }

    #[test]
    fn empty_and_invalid_local_changes_yield_no_uplink() {
        let mut sync = ClipboardSync::new();
        match sync.on_local_change(&payload(0, "")) {
            UplinkDecision::Empty => {}
            other => panic!("expected Empty, got {other:?}"),
        }
        match sync.on_local_change(&png_payload(0, b"\x00garbage")) {
            UplinkDecision::Empty => {}
            other => panic!("expected Empty, got {other:?}"),
        }
        // First real local content starts the seq counter at 1.
        expect_push_text(sync.on_local_change(&payload(0, "first")), 1, "first");
        // Re-observing what we just pushed is suppressed (duplicate uplink).
        match sync.on_local_change(&payload(0, "first")) {
            UplinkDecision::SuppressLoop => {}
            other => panic!("expected SuppressLoop, got {other:?}"),
        }
    }

    #[test]
    fn form_tag_separates_text_and_image_hashes() {
        // The form tag makes cross-form echo suppression impossible by
        // construction: the same byte string hashed as text and as image
        // must differ (a text payload is never "the same content" as an
        // image payload), while identical form+bytes must hash identically
        // (that is what the echo detection relies on).
        assert_ne!(fnv1a64_tagged(0x01, b"abc"), fnv1a64_tagged(0x02, b"abc"));
        assert_eq!(fnv1a64_tagged(0x01, b"abc"), fnv1a64_tagged(0x01, b"abc"));
        assert_ne!(fnv1a64_tagged(0x02, b"abc"), fnv1a64_tagged(0x02, b"abd"));

        // Behaviorally: after applying an image from the device, a local
        // text change is still pushed (the image hash must not shadow text
        // content even when the underlying bytes overlap).
        let mut sync = ClipboardSync::new();
        let bytes = minimal_png();
        let _ = sync.on_remote_push(&png_payload(1, &bytes));
        match sync.on_local_change(&payload(0, "plain text note")) {
            UplinkDecision::Push(_) => {}
            other => panic!("expected Push after image application, got {other:?}"),
        }
    }

    #[test]
    fn last_remote_content_is_kept_for_reapplication() {
        let mut sync = ClipboardSync::new();
        assert!(sync.last_remote_content().is_none());
        let _ = sync.on_remote_push(&payload(1, "kept"));
        assert_eq!(
            sync.last_remote_content(),
            Some(&LocalClipboard {
                text: "kept".to_owned(),
                png: None,
            })
        );
    }
}
