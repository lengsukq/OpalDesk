//! OPU1 UDP media channel codec: 20-byte headers, AES-128-GCM encryption,
//! Reed-Solomon FEC generations, and NAT punch packets.
//!
//! Ported byte-for-byte from the daemon's `OpalCastUdpMediaChannel.java`
//! static helpers (`buildPunchPacket`, `buildGcmIv`, `resolveParityCount`,
//! `buildFramePackets`, `decodeFramePackets`), extended with an incremental
//! [`MediaReassembler`] for the live receive path (datagrams arrive one shard
//! at a time, unlike the batch Java API).
//!
//! # Wire layouts
//!
//! ```text
//! OPU1 header (20 bytes, big endian):
//!   0..4   magic "OPU1"
//!   4..8   session id (u32)
//!   8..12  frame sequence (u32)
//!   12     media type (0x02 video / 0x04 audio / 0x7F punch)
//!   13     header flags (OPU1 flag bits, FLAG_PARITY set on parity shards)
//!   14     shard index (u8)
//!   15     data shard count (u8)
//!   16     parity shard count (u8)
//!   17..19 shard size (u16)
//!   19     reserved (0)
//!
//! Media plaintext before GCM:
//!   pts_us (u64 BE) | media flags (u8) | original frame payload
//! Framed before sharding:
//!   cipher length (u32 BE) | ciphertext+tag
//! ```
//!
//! The AES-128-GCM IV is 12 bytes: `[session_id u32][frame_seq u32][media_type
//! u8][0, 0, 0]`, and the plaintext carries `pts_us` + `media_flags` + payload
//! (matching the daemon exactly; see the GCM IV golden-vector test).

use std::collections::{HashMap, HashSet, VecDeque};

use aes_gcm::aead::Aead;
use aes_gcm::{Aes128Gcm, KeyInit, Nonce};
use bytes::Bytes;
use opal_contract::{flag, frame_type, TransportError};

use crate::fec;

/// OPU1 magic (`"OPU1"` as a big-endian u32).
pub const OPU1_MAGIC: u32 = 0x4F50_5531;
/// OPU1 header size in bytes.
pub const OPU1_HEADER_SIZE: usize = 20;
/// Media type for video frames.
pub const MEDIA_TYPE_VIDEO: u8 = 0x02;
/// Media type for audio frames.
pub const MEDIA_TYPE_AUDIO: u8 = 0x04;
/// Media type for NAT punch / punch-ack packets.
pub const MEDIA_TYPE_PUNCH: u8 = 0x7F;
/// OPU1 header flag: video keyframe (mirrors the OPD1 flag).
pub const FLAG_KEYFRAME: u8 = 0x01;
/// OPU1 header flag: this shard is a Reed-Solomon parity shard.
pub const FLAG_PARITY: u8 = 0x02;
/// OPU1 header flag: inline video config (mirrors the OPD1 flag).
pub const FLAG_CONFIG_INLINE: u8 = 0x04;
/// Maximum shard body size in bytes (kept below the IPv6 minimum MTU).
pub const MAX_SHARD_BYTES: usize = 1180;
/// Maximum data shards per FEC generation (larger frames fall back to TCP).
/// Upstream daemon v1.0.26 raised this cap 64 -> 192 (~226 KiB per UDP
/// frame).
///
/// This ceiling also gates the **receive** path (see
/// [`MediaReassembler::accept`]): a datagram declaring more shards than any
/// legitimate sender emits is dropped before a generation slot is allocated.
pub const MAX_DATA_SHARDS: usize = 192;
/// Maximum parity shards per FEC generation (upstream daemon v1.0.26 raised
/// this cap 16 -> 32). Also gates the receive path like
/// [`MAX_DATA_SHARDS`].
pub const MAX_PARITY_SHARDS: usize = 32;
/// Upper bound on the total payload bytes cached across all incomplete
/// generations (receive-path memory discipline). The OPU1 header is
/// untrusted and GCM verification only happens after a generation completes,
/// so without this cap a malicious LAN sender could fill `max_generations`
/// slots with shards faster than the stale-reaper expires them.
pub const MAX_PENDING_SHARD_BYTES: usize = 32 * 1024 * 1024;
/// Daemon default FEC redundancy percentage.
pub const DEFAULT_FEC_PCT: u8 = 20;
/// Punch handshake deadline (`DEFAULT_PUNCH_TIMEOUT_MS` in the daemon).
pub const DEFAULT_PUNCH_TIMEOUT_MS: u64 = 1_500;
/// AES-128 key length for the media channel.
pub const GCM_KEY_BYTES: usize = 16;
/// GCM IV length in bytes.
pub const GCM_IV_BYTES: usize = 12;
/// GCM authentication tag length in bytes.
pub const GCM_TAG_BYTES: usize = 16;
/// Minimum length of the encrypted+framed blob checked by the decoder
/// (`origTotalLen >= 16` sanity bound in the daemon decoder).
const MIN_ORIG_TOTAL_LEN: usize = 16;

/// One parsed OPU1 header.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Opu1Header {
    /// Session id the packet belongs to.
    pub session_id: u32,
    /// Frame sequence inside the session (monotonic per media socket).
    pub frame_seq: u32,
    /// Media type (`MEDIA_TYPE_VIDEO` / `MEDIA_TYPE_AUDIO` / `MEDIA_TYPE_PUNCH`).
    pub media_type: u8,
    /// Header flags with [`FLAG_PARITY`] masked off.
    pub header_flags: u8,
    /// Shard index of this packet.
    pub shard_idx: u8,
    /// Data shard count of the generation.
    pub data_shards: u8,
    /// Parity shard count of the generation.
    pub parity_shards: u8,
    /// Shard body size of the generation.
    pub shard_size: u16,
}

/// A fully reassembled and decrypted media frame.
#[derive(Debug, Clone, PartialEq)]
pub struct ReassembledFrame {
    /// OPD1 frame ready for the session layer (`VIDEO_FRAME` / `AUDIO_FRAME`).
    pub frame: opal_contract::WireFrame,
    /// `true` when at least one data shard had to be recovered via FEC parity.
    pub fec_recovered: bool,
    /// OPU1 media type the frame was received as.
    pub media_type: u8,
    /// OPU1 frame sequence of the generation.
    pub frame_seq: u32,
    /// OPU1 header flags with [`FLAG_PARITY`] masked off (parity bit omitted).
    pub header_flags: u8,
}

/// Parses an OPU1 header from the start of a datagram.
pub fn parse_opu1_header(datagram: &[u8]) -> Option<Opu1Header> {
    if datagram.len() < OPU1_HEADER_SIZE {
        return None;
    }
    let magic = u32::from_be_bytes([datagram[0], datagram[1], datagram[2], datagram[3]]);
    if magic != OPU1_MAGIC {
        return None;
    }
    Some(Opu1Header {
        session_id: u32::from_be_bytes([datagram[4], datagram[5], datagram[6], datagram[7]]),
        frame_seq: u32::from_be_bytes([datagram[8], datagram[9], datagram[10], datagram[11]]),
        media_type: datagram[12],
        header_flags: datagram[13] & !FLAG_PARITY,
        shard_idx: datagram[14],
        data_shards: datagram[15],
        parity_shards: datagram[16],
        shard_size: u16::from_be_bytes([datagram[17], datagram[18]]),
    })
}

/// Builds the 12-byte AES-128-GCM IV (port of `OpalCastUdpMediaChannel.buildGcmIv`).
pub fn build_gcm_iv(session_id: u32, frame_seq: u32, media_type: u8) -> [u8; GCM_IV_BYTES] {
    let mut iv = [0u8; GCM_IV_BYTES];
    iv[0..4].copy_from_slice(&session_id.to_be_bytes());
    iv[4..8].copy_from_slice(&frame_seq.to_be_bytes());
    iv[8] = media_type;
    iv[9..12].copy_from_slice(&[0, 0, 0]);
    iv
}

/// Builds a 20-byte unencrypted punch packet
/// (port of `OpalCastUdpMediaChannel.buildPunchPacket`):
/// magic + session id + seq + mediaType 0x7F + flags 0 + shardIdx 0 +
/// dataShards 1 + parityShards 0 + shardSize 0 + reserved 0.
pub fn build_punch_packet(session_id: u32, seq: u32) -> [u8; OPU1_HEADER_SIZE] {
    let mut pkt = [0u8; OPU1_HEADER_SIZE];
    pkt[0..4].copy_from_slice(&OPU1_MAGIC.to_be_bytes());
    pkt[4..8].copy_from_slice(&session_id.to_be_bytes());
    pkt[8..12].copy_from_slice(&seq.to_be_bytes());
    pkt[12] = MEDIA_TYPE_PUNCH;
    pkt[13] = 0; // flags
    pkt[14] = 0; // shard idx
    pkt[15] = 1; // data shards
    pkt[16] = 0; // parity shards
    pkt[17..19].copy_from_slice(&0u16.to_be_bytes()); // shard size
    pkt[19] = 0; // reserved
    pkt
}

/// Whether `datagram` is a valid punch packet for `expected_session_id`
/// (port of `OpalCastUdpMediaChannel.isValidPunchPacket`).
pub fn is_valid_punch_packet(datagram: &[u8], expected_session_id: u32) -> bool {
    match parse_opu1_header(datagram) {
        Some(h) => h.session_id == expected_session_id && h.media_type == MEDIA_TYPE_PUNCH,
        None => false,
    }
}

/// Resolves the parity shard count (port of
/// `OpalCastUdpMediaChannel.resolveParityCount`, including the exact
/// special-case order: `fec_pct == 0` yields zero parity even for audio).
///
/// Mirrors the v1.0.26 daemon (`upstream commit 3c17d26`): the clamp is the
/// [`MAX_PARITY_SHARDS`] send-path ceiling of 32; the golden interop vectors
/// were migrated accordingly (`PARITY 2 64 100 32`). The ceiling constrains
/// only the send path — the receive path sizes generations dynamically from
/// the OPU1 header geometry (total shards <= 255).
pub fn resolve_parity_count(media_type: u8, data_shards: usize, fec_pct: u8) -> usize {
    let clamped = usize::from(fec_pct).min(100);
    if clamped == 0 {
        return 0;
    }
    if media_type == MEDIA_TYPE_AUDIO {
        return 1;
    }
    if data_shards >= 2 {
        // Kept in the daemon's `(n + 99) / 100` form (integer ceil division)
        // so the golden parity vectors stay obviously comparable.
        #[allow(clippy::manual_div_ceil)]
        let raw = (data_shards * clamped + 99) / 100;
        return MAX_PARITY_SHARDS.min(raw.max(1));
    }
    0
}

/// Encrypts, frames, shards, and FEC-encodes one media frame into OPU1
/// datagrams (port of `OpalCastUdpMediaChannel.buildFramePackets`).
///
/// Returns `None` when the frame exceeds a single FEC generation
/// (`data_shards > MAX_DATA_SHARDS`) or on an internal crypto failure — the
/// caller must fall back to the TCP path in that case, exactly like the
/// daemon's `trySendMediaFrame` returning `false`.
#[allow(clippy::too_many_arguments)]
pub fn build_frame_packets(
    session_id: u32,
    frame_seq: u32,
    media_type: u8,
    media_flags: u8,
    pts_us: u64,
    payload: &[u8],
    aes_key: &[u8; GCM_KEY_BYTES],
    fec_pct: u8,
) -> Option<Vec<Vec<u8>>> {
    // Plaintext: pts (u64 BE) + media flags (u8) + payload.
    let mut plain = Vec::with_capacity(9 + payload.len());
    plain.extend_from_slice(&pts_us.to_be_bytes());
    plain.push(media_flags);
    plain.extend_from_slice(payload);

    let cipher = Aes128Gcm::new_from_slice(aes_key).ok()?;
    let iv = build_gcm_iv(session_id, frame_seq, media_type);
    let cipher_and_tag = cipher
        .encrypt(Nonce::from_slice(&iv), plain.as_ref())
        .ok()?;

    // Framed: 4-byte BE length prefix + ciphertext+tag.
    let framed_len = 4 + cipher_and_tag.len();
    let mut framed = Vec::with_capacity(framed_len);
    framed.extend_from_slice(&(cipher_and_tag.len() as u32).to_be_bytes());
    framed.extend_from_slice(&cipher_and_tag);

    let data_shards = if framed_len <= MAX_SHARD_BYTES {
        1
    } else {
        framed_len.div_ceil(MAX_SHARD_BYTES)
    };
    if data_shards > MAX_DATA_SHARDS {
        return None;
    }
    let shard_size = framed_len.div_ceil(data_shards);
    let mut data: Vec<Vec<u8>> = Vec::with_capacity(data_shards);
    for i in 0..data_shards {
        let off = i * shard_size;
        let copy_len = shard_size.min(framed_len - off);
        let mut shard = vec![0u8; shard_size];
        shard[..copy_len].copy_from_slice(&framed[off..off + copy_len]);
        data.push(shard);
    }

    let parity_shards = resolve_parity_count(media_type, data_shards, fec_pct);
    let parity = if parity_shards > 0 {
        fec::encode_parity(&data, parity_shards).ok()?
    } else {
        Vec::new()
    };

    // OPU1 header flags mirror the OPD1 video flags.
    let mut base_flags = 0u8;
    if media_type == MEDIA_TYPE_VIDEO {
        if media_flags & flag::VIDEO_KEYFRAME != 0 {
            base_flags |= FLAG_KEYFRAME;
        }
        if media_flags & flag::VIDEO_CONFIG_INLINE != 0 {
            base_flags |= FLAG_CONFIG_INLINE;
        }
    }

    let total = data_shards + parity_shards;
    let mut packets = Vec::with_capacity(total);
    for i in 0..total {
        let is_parity = i >= data_shards;
        let shard = if is_parity {
            &parity[i - data_shards]
        } else {
            &data[i]
        };
        let mut pkt = Vec::with_capacity(OPU1_HEADER_SIZE + shard.len());
        pkt.extend_from_slice(&OPU1_MAGIC.to_be_bytes());
        pkt.extend_from_slice(&session_id.to_be_bytes());
        pkt.extend_from_slice(&frame_seq.to_be_bytes());
        pkt.push(media_type);
        pkt.push(if is_parity {
            base_flags | FLAG_PARITY
        } else {
            base_flags
        });
        pkt.push(i as u8);
        pkt.push(data_shards as u8);
        pkt.push(parity_shards as u8);
        pkt.extend_from_slice(&(shard.len() as u16).to_be_bytes());
        pkt.push(0); // reserved
        pkt.extend_from_slice(shard);
        packets.push(pkt);
    }
    Some(packets)
}

/// Decodes a complete generation collected as a batch of datagrams
/// (port of `OpalCastUdpMediaChannel.decodeFramePackets`). The live receive
/// path uses [`MediaReassembler`] instead.
pub fn decode_frame_packets(
    packets: &[Vec<u8>],
    aes_key: &[u8; GCM_KEY_BYTES],
) -> Result<ReassembledFrame, TransportError> {
    let first = packets
        .first()
        .ok_or_else(|| TransportError::Protocol("No packets supplied".to_string()))?;
    let header = parse_opu1_header(first)
        .ok_or_else(|| TransportError::Protocol("Invalid OPU1 magic".to_string()))?;
    let session_id = header.session_id;
    let frame_seq = header.frame_seq;
    let media_type = header.media_type;
    if media_type == MEDIA_TYPE_PUNCH {
        return Err(TransportError::Protocol(
            "Punch packets carry no media".to_string(),
        ));
    }
    let data_shards = usize::from(header.data_shards);
    let parity_shards = usize::from(header.parity_shards);
    let shard_size = usize::from(header.shard_size);
    let total = data_shards + parity_shards;

    let mut shards: Vec<Option<Vec<u8>>> = vec![None; total];
    for pkt in packets {
        let Some(h) = parse_opu1_header(pkt) else {
            continue;
        };
        if h.session_id != session_id
            || h.frame_seq != frame_seq
            || h.media_type != media_type
            || h.data_shards != header.data_shards
            || h.parity_shards != header.parity_shards
            || h.shard_size != header.shard_size
        {
            continue;
        }
        if pkt.len() < OPU1_HEADER_SIZE + shard_size {
            continue;
        }
        let idx = usize::from(h.shard_idx);
        if idx >= total {
            continue;
        }
        shards[idx] = Some(pkt[OPU1_HEADER_SIZE..OPU1_HEADER_SIZE + shard_size].to_vec());
    }
    decode_generation(
        &shards,
        session_id,
        frame_seq,
        media_type,
        header.header_flags,
        data_shards,
        parity_shards,
        shard_size,
        aes_key,
    )
}

/// Decrypts and reassembles one generation from its shard slots.
///
/// `shards[i] == None` marks a missing (lost) shard; at least `data_count`
/// slots must be present. Returns the recovered data shards alongside the
/// decoded frame so callers can tell FEC recovery from clean delivery.
#[allow(clippy::too_many_arguments)]
pub(crate) fn decode_generation(
    shards: &[Option<Vec<u8>>],
    session_id: u32,
    frame_seq: u32,
    media_type: u8,
    header_flags: u8,
    data_count: usize,
    parity_count: usize,
    shard_size: usize,
    aes_key: &[u8; GCM_KEY_BYTES],
) -> Result<ReassembledFrame, TransportError> {
    let recovered = fec::decode_shards(shards, data_count, parity_count)?;
    let fec_recovered = shards[..data_count].iter().any(Option::is_none);

    // Concatenate the data shards into the framed blob.
    let framed_len = data_count * shard_size;
    if framed_len < 5 {
        return Err(TransportError::Protocol(format!(
            "Framed media blob too small: {framed_len} bytes"
        )));
    }
    let mut framed = vec![0u8; framed_len];
    for (i, shard) in recovered.iter().enumerate() {
        framed[i * shard_size..(i + 1) * shard_size].copy_from_slice(shard);
    }

    let orig_total_len = u32::from_be_bytes([framed[0], framed[1], framed[2], framed[3]]) as usize;
    if orig_total_len < MIN_ORIG_TOTAL_LEN || 4 + orig_total_len > framed.len() {
        return Err(TransportError::Protocol(format!(
            "Corrupt origTotalLen: {orig_total_len}"
        )));
    }
    let cipher_and_tag = &framed[4..4 + orig_total_len];

    let cipher = Aes128Gcm::new_from_slice(aes_key)
        .map_err(|e| TransportError::Protocol(format!("invalid AES key: {e}")))?;
    let iv = build_gcm_iv(session_id, frame_seq, media_type);
    let plain = cipher
        .decrypt(Nonce::from_slice(&iv), cipher_and_tag)
        .map_err(|_| TransportError::Protocol("media GCM authentication failed".to_string()))?;
    if plain.len() < 9 {
        return Err(TransportError::Protocol(
            "Decrypted media payload too short".to_string(),
        ));
    }
    let pts_us = u64::from_be_bytes([
        plain[0], plain[1], plain[2], plain[3], plain[4], plain[5], plain[6], plain[7],
    ]);
    let media_flags = plain[8];
    let ty = match media_type {
        MEDIA_TYPE_VIDEO => frame_type::VIDEO_FRAME,
        MEDIA_TYPE_AUDIO => frame_type::AUDIO_FRAME,
        other => {
            return Err(TransportError::Protocol(format!(
                "unsupported OPU1 media type 0x{other:02X}"
            )));
        }
    };
    Ok(ReassembledFrame {
        frame: opal_contract::WireFrame {
            ty,
            flags: media_flags,
            timestamp_us: pts_us,
            payload: Bytes::copy_from_slice(&plain[9..]),
        },
        fec_recovered,
        media_type,
        frame_seq,
        header_flags,
    })
}

struct Generation {
    data_shards: usize,
    parity_shards: usize,
    shard_size: usize,
    shards: Vec<Option<Vec<u8>>>,
    present: usize,
    last_activity_ms: u64,
    header_flags: u8,
}

/// Incremental OPU1 reassembler for the live UDP receive path.
///
/// Datagrams are fed one at a time via [`MediaReassembler::accept`]; each
/// generation (keyed by `(media_type, frame_seq)`) is decoded as soon as
/// `data_shards` shards are present, FEC-recovering missing data shards from
/// parity. Completed and expired generations are retired per
/// `(media_type, frame_seq)` so late/duplicate shards cannot resurrect an
/// already-delivered sequence number of that media type. The composite key
/// matters since upstream daemon v1.0.26 (commit `3c17d26`) keeps
/// independent video/audio seq counters: retiring video seq N must never
/// reject audio seq N.
pub struct MediaReassembler {
    session_id: u32,
    aes_key: [u8; GCM_KEY_BYTES],
    generations: HashMap<(u8, u32), Generation>,
    /// Sequence numbers already delivered or reaped, keyed by
    /// `(media_type, frame_seq)`. Uniqueness is scoped to the media type
    /// (upstream v1.0.26 per-type seq counters); bounded by `retired_order`.
    retired: HashSet<(u8, u32)>,
    /// FIFO eviction order for `retired` (bounded at 1024 entries).
    retired_order: VecDeque<(u8, u32)>,
    max_generations: usize,
    /// Upper bound on payload bytes cached across all incomplete
    /// generations ([`MAX_PENDING_SHARD_BYTES`]; overridable for tests via
    /// [`MediaReassembler::with_shard_byte_budget`]).
    max_pending_shard_bytes: usize,
    /// Payload bytes currently cached across all incomplete generations.
    pending_shard_bytes: usize,
    skipped_retired: u64,
    skipped_geometry: u64,
    skipped_overload: u64,
    skipped_bad_index: u64,
}

impl MediaReassembler {
    /// Creates a reassembler bound to one UDP session.
    pub fn new(session_id: u32, aes_key: [u8; GCM_KEY_BYTES]) -> Self {
        Self::with_shard_byte_budget(session_id, aes_key, MAX_PENDING_SHARD_BYTES)
    }

    /// Like [`MediaReassembler::new`] with an explicit cap on the payload
    /// bytes cached across incomplete generations.
    pub fn with_shard_byte_budget(
        session_id: u32,
        aes_key: [u8; GCM_KEY_BYTES],
        max_pending_shard_bytes: usize,
    ) -> Self {
        Self {
            session_id,
            aes_key,
            generations: HashMap::new(),
            retired: HashSet::new(),
            retired_order: VecDeque::new(),
            max_generations: 512,
            max_pending_shard_bytes,
            pending_shard_bytes: 0,
            skipped_retired: 0,
            skipped_geometry: 0,
            skipped_overload: 0,
            skipped_bad_index: 0,
        }
    }

    /// Session id the reassembler filters datagrams by.
    pub fn session_id(&self) -> u32 {
        self.session_id
    }

    /// Number of generations currently pending completion.
    pub fn pending_generations(&self) -> usize {
        self.generations.len()
    }

    /// Payload bytes currently cached across incomplete generations.
    pub fn pending_shard_bytes(&self) -> usize {
        self.pending_shard_bytes
    }

    /// Diagnostic counters for `accept`'s internal (signature-invisible)
    /// rejection paths, in this order:
    /// `[retired_(type, seq), geometry_mismatch, overload_guard,
    /// shard_index_out_of_range]`.
    /// All other `Ok(None)` exits (short/garbage/punch/foreign-session/unknown
    /// type/truncated/no-data datagrams) are visible to callers via the wire
    /// bytes themselves.
    pub fn internal_rejection_counts(&self) -> [u64; 4] {
        [
            self.skipped_retired,
            self.skipped_geometry,
            self.skipped_overload,
            self.skipped_bad_index,
        ]
    }

    fn retire(&mut self, media_type: u8, frame_seq: u32) {
        let key = (media_type, frame_seq);
        if self.retired.insert(key) {
            self.retired_order.push_back(key);
            while self.retired_order.len() > 1024 {
                if let Some(old) = self.retired_order.pop_front() {
                    self.retired.remove(&old);
                }
            }
        }
    }

    /// Feeds one datagram. Returns `Ok(Some(_))` when this datagram completed
    /// a generation (decoded + GCM-verified). `Ok(None)` means the datagram
    /// was not applicable (wrong session, punch packet, duplicate shard,
    /// still incomplete generation, ...). Only true corruption of a completed
    /// generation yields `Err`.
    pub fn accept(
        &mut self,
        datagram: &[u8],
        now_ms: u64,
    ) -> Result<Option<ReassembledFrame>, TransportError> {
        let Some(header) = parse_opu1_header(datagram) else {
            return Ok(None);
        };
        if header.session_id != self.session_id || header.media_type == MEDIA_TYPE_PUNCH {
            return Ok(None);
        }
        if header.media_type != MEDIA_TYPE_VIDEO && header.media_type != MEDIA_TYPE_AUDIO {
            return Ok(None);
        }
        if self
            .retired
            .contains(&(header.media_type, header.frame_seq))
        {
            self.skipped_retired += 1;
            return Ok(None);
        }
        let shard_size = usize::from(header.shard_size);
        if shard_size == 0 || shard_size > MAX_SHARD_BYTES {
            self.skipped_geometry += 1;
            return Ok(None);
        }
        if datagram.len() < OPU1_HEADER_SIZE + shard_size {
            return Ok(None);
        }
        let key = (header.media_type, header.frame_seq);
        let data_shards = usize::from(header.data_shards);
        let parity_shards = usize::from(header.parity_shards);
        if data_shards == 0 {
            return Ok(None);
        }
        // Untrusted-geometry gate: reject shard counts no legitimate sender
        // emits BEFORE any slot allocation or copy. The declared counts come
        // straight off the wire; a datagram claiming `data_shards=254` could
        // otherwise allocate a 255-slot generation and, repeated across many
        // sequence numbers, pin hundreds of MiB inside the 1 s stale-expiry
        // window (GCM verification only happens after a generation completes
        // — far too late to protect the allocation).
        if data_shards > MAX_DATA_SHARDS || parity_shards > MAX_PARITY_SHARDS {
            self.skipped_geometry += 1;
            return Ok(None);
        }
        if !self.generations.contains_key(&key) {
            if self.generations.len() >= self.max_generations {
                self.skipped_overload += 1;
                return Ok(None); // overload guard: refuse new generations
            }
            // Budget pre-check before the slot allocation: a flooding
            // sender must not burn the generation quota with empty slots
            // either.
            if self.pending_shard_bytes + shard_size > self.max_pending_shard_bytes {
                self.skipped_overload += 1;
                return Ok(None);
            }
            self.generations.insert(
                key,
                Generation {
                    data_shards,
                    parity_shards,
                    shard_size,
                    shards: vec![None; data_shards + parity_shards],
                    present: 0,
                    last_activity_ms: now_ms,
                    header_flags: header.header_flags,
                },
            );
        }
        let gen = self
            .generations
            .get_mut(&key)
            .expect("just inserted or checked");
        if gen.data_shards != data_shards
            || gen.parity_shards != parity_shards
            || gen.shard_size != shard_size
        {
            self.skipped_geometry += 1;
            return Ok(None); // inconsistent generation geometry
        }
        let idx = usize::from(header.shard_idx);
        if idx >= data_shards + parity_shards {
            self.skipped_bad_index += 1;
            return Ok(None);
        }
        if gen.shards[idx].is_none() {
            // Pending-byte budget: bound the total payload cached across
            // incomplete generations so a flooding sender cannot outpace the
            // stale-reaper.
            if self.pending_shard_bytes + shard_size > self.max_pending_shard_bytes {
                self.skipped_overload += 1;
                return Ok(None);
            }
            gen.shards[idx] =
                Some(datagram[OPU1_HEADER_SIZE..OPU1_HEADER_SIZE + shard_size].to_vec());
            gen.present += 1;
            self.pending_shard_bytes += shard_size;
        }
        gen.last_activity_ms = now_ms;

        if gen.present < data_shards {
            return Ok(None);
        }
        let gen = self.generations.remove(&key).expect("checked above");
        self.pending_shard_bytes = self
            .pending_shard_bytes
            .saturating_sub(generation_stored_bytes(&gen));
        let result = decode_generation(
            &gen.shards,
            self.session_id,
            header.frame_seq,
            header.media_type,
            gen.header_flags,
            gen.data_shards,
            gen.parity_shards,
            gen.shard_size,
            &self.aes_key,
        );
        self.retire(header.media_type, header.frame_seq);
        match result {
            Ok(frame) => Ok(Some(frame)),
            Err(e) => Err(e),
        }
    }

    /// Drops generations whose newest shard is older than `stale_ms`; every
    /// dropped generation is an unrecoverable frame (caller maps each to
    /// `fec_failed`). Returns the number of dropped generations.
    pub fn expire_before(&mut self, now_ms: u64, stale_ms: u64) -> usize {
        let cutoff = now_ms.saturating_sub(stale_ms);
        let expired: Vec<(u8, u32)> = self
            .generations
            .iter()
            .filter(|(_, g)| g.last_activity_ms < cutoff)
            .map(|(k, _)| *k)
            .collect();
        for key in &expired {
            if let Some(gen) = self.generations.remove(key) {
                self.pending_shard_bytes = self
                    .pending_shard_bytes
                    .saturating_sub(generation_stored_bytes(&gen));
            }
            self.retire(key.0, key.1);
        }
        expired.len()
    }
}

/// Payload bytes actually cached inside one generation (budget accounting).
fn generation_stored_bytes(gen: &Generation) -> usize {
    gen.shards
        .iter()
        .map(|slot| slot.as_ref().map_or(0, Vec::len))
        .sum()
}

/// Standard base64 with padding (the daemon uses `java.util.Base64`).
pub fn base64_encode(data: &[u8]) -> String {
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b0 = usize::from(chunk[0]);
        let b1 = chunk.get(1).map_or(0, |&b| usize::from(b));
        let b2 = chunk.get(2).map_or(0, |&b| usize::from(b));
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(ALPHABET[(n >> 18) & 63] as char);
        out.push(ALPHABET[(n >> 12) & 63] as char);
        out.push(if chunk.len() > 1 {
            ALPHABET[(n >> 6) & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            ALPHABET[n & 63] as char
        } else {
            '='
        });
    }
    out
}

/// Decodes a standard base64 string into exactly [`GCM_KEY_BYTES`] bytes
/// (the media channel AES key from [`UdpOffer::key_base64`]).
///
/// [`UdpOffer::key_base64`]: opal_contract::UdpOffer::key_base64
pub fn base64_decode_key(text: &str) -> Option<[u8; GCM_KEY_BYTES]> {
    fn value(c: u8) -> Option<u8> {
        match c {
            b'A'..=b'Z' => Some(c - b'A'),
            b'a'..=b'z' => Some(c - b'a' + 26),
            b'0'..=b'9' => Some(c - b'0' + 52),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let mut out = [0u8; GCM_KEY_BYTES];
    let mut acc: u32 = 0;
    let mut bits = 0u32;
    let mut out_len = 0usize;
    for &c in text.as_bytes() {
        if c == b'=' || c == b'\n' || c == b'\r' {
            continue;
        }
        let v = value(c)? as u32;
        acc = (acc << 6) | v;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            if out_len >= GCM_KEY_BYTES {
                return None;
            }
            out[out_len] = ((acc >> bits) & 0xFF) as u8;
            out_len += 1;
        }
    }
    if out_len == GCM_KEY_BYTES {
        Some(out)
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key() -> [u8; GCM_KEY_BYTES] {
        [
            0x2b, 0x7e, 0x15, 0x16, 0x28, 0xae, 0xd2, 0xa6, 0xab, 0xf7, 0x15, 0x88, 0x09, 0xcf,
            0x4f, 0x3c,
        ]
    }

    #[test]
    fn punch_packet_layout_matches_daemon() {
        let pkt = build_punch_packet(0xDEAD_BEEF, 7);
        assert_eq!(pkt.len(), 20);
        assert_eq!(&pkt[0..4], b"OPU1");
        assert_eq!(
            u32::from_be_bytes([pkt[4], pkt[5], pkt[6], pkt[7]]),
            0xDEAD_BEEF
        );
        assert_eq!(u32::from_be_bytes([pkt[8], pkt[9], pkt[10], pkt[11]]), 7);
        assert_eq!(pkt[12], MEDIA_TYPE_PUNCH);
        assert_eq!(pkt[13], 0);
        assert_eq!(pkt[14], 0);
        assert_eq!(pkt[15], 1);
        assert_eq!(pkt[16], 0);
        assert_eq!(u16::from_be_bytes([pkt[17], pkt[18]]), 0);
        assert_eq!(pkt[19], 0);
        assert!(is_valid_punch_packet(&pkt, 0xDEAD_BEEF));
        assert!(!is_valid_punch_packet(&pkt, 1));
        assert!(!is_valid_punch_packet(&pkt[..19], 0xDEAD_BEEF));
    }

    #[test]
    fn base64_matches_java_vector() {
        // Java: Base64.getEncoder().encodeToString(new byte[16]) -> "AAAAAAAAAAAAAAAAAAAAAA=="
        assert_eq!(base64_encode(&[0u8; 16]), "AAAAAAAAAAAAAAAAAAAAAA==");
        assert_eq!(
            base64_decode_key("AAAAAAAAAAAAAAAAAAAAAA==").unwrap(),
            [0u8; 16]
        );
        // Java: bytes 0..16 -> "AAECAwQFBgcICQoLDA0ODw=="
        let seq: Vec<u8> = (0..16u8).collect();
        assert_eq!(base64_encode(&seq), "AAECAwQFBgcICQoLDA0ODw==");
        let expected: [u8; 16] = seq[..].try_into().unwrap();
        assert_eq!(
            base64_decode_key("AAECAwQFBgcICQoLDA0ODw==").unwrap(),
            expected
        );
        assert!(base64_decode_key("short").is_none());
    }

    #[test]
    fn single_shard_roundtrip() {
        let payload = b"hello media channel".to_vec();
        let pkts = build_frame_packets(
            42,
            1,
            MEDIA_TYPE_VIDEO,
            flag::VIDEO_KEYFRAME,
            123_456,
            &payload,
            &key(),
            20,
        )
        .expect("fits one shard");
        // Single data shard: the daemon resolves zero parity for
        // dataShards < 2 even when fec_pct > 0.
        assert_eq!(pkts.len(), 1, "1 data shard, no parity");
        let frame = decode_frame_packets(&pkts, &key()).unwrap();
        assert_eq!(frame.frame.payload.as_ref(), payload.as_slice());
        assert_eq!(frame.frame.flags, flag::VIDEO_KEYFRAME);
        assert_eq!(frame.frame.timestamp_us, 123_456);
        assert_eq!(frame.frame.ty, frame_type::VIDEO_FRAME);
        assert!(!frame.fec_recovered);
    }

    #[test]
    fn oversized_frame_yields_none() {
        // Upstream v1.0.26 raised the generation cap to 192 data shards
        // (~226 KiB), so an 80 KiB payload (~70 shards) now fits the UDP
        // path, while 245 KiB (~208 shards) exceeds it -> None (TCP
        // fallback), mirroring the daemon's send-side guard.
        let payload = vec![7u8; 80 * 1024];
        assert!(build_frame_packets(1, 1, MEDIA_TYPE_VIDEO, 0, 0, &payload, &key(), 20).is_some());
        let payload = vec![7u8; 245 * 1024];
        assert!(build_frame_packets(1, 1, MEDIA_TYPE_VIDEO, 0, 0, &payload, &key(), 20).is_none());
    }

    #[test]
    fn reassembler_rejects_foreign_and_malformed_datagrams() {
        let mut rs = MediaReassembler::new(9, key());
        let now = 0u64;
        // Not applicable datagrams never error.
        assert!(rs.accept(b"", now).unwrap().is_none());
        assert!(rs
            .accept(b"garbage-not-opu1-packet!!", now)
            .unwrap()
            .is_none());
        let foreign = build_punch_packet(1234, 0);
        assert!(rs.accept(&foreign, now).unwrap().is_none());
        let wrong_session =
            build_frame_packets(555, 1, MEDIA_TYPE_AUDIO, 0, 0, b"xx", &key(), 0).unwrap();
        assert!(rs.accept(&wrong_session[0], now).unwrap().is_none());
    }

    #[test]
    fn reassembler_expired_generation_counts_and_retires() {
        let payload = vec![1u8; 3000];
        let pkts = build_frame_packets(3, 11, MEDIA_TYPE_VIDEO, 0, 5, &payload, &key(), 50)
            .expect("small frame");
        let mut rs = MediaReassembler::new(3, key());
        // Feed only one shard, then let the generation go stale.
        assert!(rs.accept(&pkts[0], 100).unwrap().is_none());
        assert_eq!(rs.pending_generations(), 1);
        assert_eq!(rs.expire_before(100, 1000), 0);
        assert_eq!(rs.expire_before(1500, 1000), 1);
        assert_eq!(rs.pending_generations(), 0);
        // Late shard of the expired generation must not resurrect it.
        assert!(rs.accept(&pkts[1], 1600).unwrap().is_none());
        assert_eq!(rs.pending_generations(), 0);
    }

    #[test]
    fn reassembler_duplicate_shard_does_not_double_count() {
        let payload = vec![2u8; 40];
        let pkts = build_frame_packets(4, 1, MEDIA_TYPE_AUDIO, 0, 9, &payload, &key(), 0).unwrap();
        assert_eq!(pkts.len(), 1);
        let mut rs = MediaReassembler::new(4, key());
        assert!(rs.accept(&pkts[0], 0).unwrap().is_some());
        // Duplicate of a retired sequence is ignored.
        assert!(rs.accept(&pkts[0], 1).unwrap().is_none());
    }

    /// Forges one OPU1 datagram with arbitrary header fields (the
    /// untrusted-input simulation the legitimate builder cannot express).
    fn forge_opu1(
        session_id: u32,
        seq: u32,
        shard_idx: u8,
        data: u8,
        parity: u8,
        shard_size: u16,
    ) -> Vec<u8> {
        let mut pkt = vec![0u8; OPU1_HEADER_SIZE + usize::from(shard_size)];
        pkt[0..4].copy_from_slice(&OPU1_MAGIC.to_be_bytes());
        pkt[4..8].copy_from_slice(&session_id.to_be_bytes());
        pkt[8..12].copy_from_slice(&seq.to_be_bytes());
        pkt[12] = MEDIA_TYPE_VIDEO;
        pkt[13] = 0; // flags
        pkt[14] = shard_idx;
        pkt[15] = data;
        pkt[16] = parity;
        pkt[17..19].copy_from_slice(&shard_size.to_be_bytes());
        pkt
    }

    /// A datagram declaring shard counts no legitimate sender emits (the
    /// send path caps data at 192 / parity at 32) must be dropped before a
    /// generation slot is allocated: a `data_shards=254, parity_shards=1`
    /// geometry would otherwise create a 255-slot generation per sequence
    /// number and pin hundreds of MiB inside the 1 s stale-expiry window,
    /// long before GCM verification could reject anything.
    #[test]
    fn reassembler_rejects_untrusted_shard_geometry_before_allocation() {
        let mut rs = MediaReassembler::new(9, key());
        let geometry_before = rs.internal_rejection_counts()[1];

        let bomb = forge_opu1(9, 1, 0, 254, 1, 100);
        assert!(rs.accept(&bomb, 0).unwrap().is_none());
        assert_eq!(rs.pending_generations(), 0, "no slot may be allocated");

        let bomb = forge_opu1(9, 1, 0, 2, 33, 100);
        assert!(rs.accept(&bomb, 0).unwrap().is_none());
        assert_eq!(rs.pending_generations(), 0, "no slot may be allocated");

        // Zero-byte shards can otherwise reach expensive FEC recovery for
        // free; oversized shards must also be rejected before caching.
        let bomb = forge_opu1(9, 1, 0, 191, 1, 0);
        assert!(rs.accept(&bomb, 0).unwrap().is_none());
        let bomb = forge_opu1(9, 1, 0, 2, 1, (MAX_SHARD_BYTES + 1) as u16);
        assert!(rs.accept(&bomb, 0).unwrap().is_none());
        assert_eq!(rs.pending_generations(), 0);
        assert_eq!(rs.pending_shard_bytes(), 0);

        assert_eq!(rs.internal_rejection_counts()[1], geometry_before + 4);
    }

    /// The pending-byte budget bounds the payload cached across incomplete
    /// generations: once full, further shards are refused (overload
    /// counter) instead of accumulating until the stale-reaper runs, and
    /// expiring a generation returns its bytes.
    #[test]
    fn reassembler_pending_byte_budget_bounds_cached_payload() {
        // Two 100-byte shards per generation; a 150-byte budget fits exactly
        // one shard.
        let mut rs = MediaReassembler::with_shard_byte_budget(9, key(), 150);
        let shard = forge_opu1(9, 1, 0, 2, 0, 100);
        assert!(rs.accept(&shard, 0).unwrap().is_none());
        assert_eq!(rs.pending_shard_bytes(), 100);

        // A shard of a second generation would cross the budget: refused.
        let shard = forge_opu1(9, 2, 0, 2, 0, 100);
        let overload_before = rs.internal_rejection_counts()[2];
        assert!(rs.accept(&shard, 0).unwrap().is_none());
        assert_eq!(rs.pending_shard_bytes(), 100);
        assert_eq!(rs.pending_generations(), 1);
        assert_eq!(rs.internal_rejection_counts()[2], overload_before + 1);

        // Expiring the generation returns the bytes to the budget.
        assert_eq!(rs.expire_before(2000, 1000), 1);
        assert_eq!(rs.pending_shard_bytes(), 0);
    }

    /// Replays the exact header shapes captured from a real device
    /// (192.168.0.106, H264 1080p, session 0fbb7381) through the live
    /// receive path, locking the real daemon's OPU1 semantics:
    /// single-shard keyframes (d=1 p=0), two-shard frames with one parity
    /// shard arriving LAST, inline-config flag on the final shard, and the
    /// parity-after-completion retirement pattern (every delivered frame
    /// gets a few late parity shards in the wild).
    #[test]
    fn real_device_header_shapes_reassemble() {
        const SESSION: u32 = 0x0FBB_7381;
        let aes_key: [u8; 16] = core::array::from_fn(|i| (i as u32 * 37 + 11) as u8);
        let mut rs = MediaReassembler::new(SESSION, aes_key);

        // Frame seq=1: 541-byte keyframe, 1 data shard, 0 parity (real
        // device: len=561 hdr(...flags=0x01 idx=0 d=1 p=0 size=541)).
        let pkt1 = build_frame_packets(
            SESSION,
            1,
            MEDIA_TYPE_VIDEO,
            flag::VIDEO_KEYFRAME,
            9100,
            &[0x67u8; 541],
            &aes_key,
            20,
        )
        .unwrap();
        assert_eq!(pkt1.len(), 1);
        assert_eq!(
            pkt1[0][13], FLAG_KEYFRAME,
            "OPU1 keyframe flag on data shard"
        );
        let f1 = rs.accept(&pkt1[0], 10).unwrap().expect("seq 1 completes");
        assert_eq!(f1.frame.flags, flag::VIDEO_KEYFRAME);
        assert_eq!(f1.frame.payload.len(), 541);

        // Frame seq=2: 2097-byte payload -> framed 2126 -> 2 data shards of
        // 1063 + 1 parity (real device: d=2 p=1 size=1063, datagram 1083;
        // parity idx=2 carries flags=0x02 = FLAG_PARITY bit only).
        let pkt2 = build_frame_packets(
            SESSION,
            2,
            MEDIA_TYPE_VIDEO,
            0,
            9200,
            &[0x41u8; 2097],
            &aes_key,
            30,
        )
        .unwrap();
        assert_eq!(pkt2.len(), 3);
        assert_eq!(pkt2[0].len(), 20 + 1063);
        assert_eq!(pkt2[2][13] & FLAG_PARITY, FLAG_PARITY);
        // Parity shard arrives before the data shards (real reorder): with
        // d=2, parity + one data shard already satisfy the generation, so
        // the missing data shard is FEC-recovered immediately and the last
        // data shard is retired as late.
        assert!(rs.accept(&pkt2[2], 20).unwrap().is_none());
        let f2 = rs
            .accept(&pkt2[1], 21)
            .unwrap()
            .expect("parity + 1 data shard");
        assert!(f2.fec_recovered);
        assert_eq!(f2.frame.payload.len(), 2097);
        assert!(
            rs.accept(&pkt2[0], 22).unwrap().is_none(),
            "late data shard retired"
        );

        // Late parity shards of delivered frames are retired, not decoded:
        // seq=3 (3029 framed bytes -> 3 data + 1 parity) completes with the
        // data shards, then its parity shard arrives — the `retired=N`
        // counter observed on the real device.
        let pkt3 = build_frame_packets(
            SESSION,
            3,
            MEDIA_TYPE_VIDEO,
            0,
            9300,
            &[0x42u8; 3000],
            &aes_key,
            30,
        )
        .unwrap();
        assert_eq!(pkt3.len(), 4);
        assert!(rs.accept(&pkt3[0], 30).unwrap().is_none());
        assert!(rs.accept(&pkt3[1], 30).unwrap().is_none());
        let f3 = rs
            .accept(&pkt3[2], 31)
            .unwrap()
            .expect("data shards complete seq 3");
        assert_eq!(f3.frame.payload.len(), 3000);
        assert!(
            rs.accept(&pkt3[3], 32).unwrap().is_none(),
            "late parity retired"
        );
        // Two retired skips so far: seq 2's late data shard + seq 3's late
        // parity shard (matches the `retired=N` growth seen on device).
        assert_eq!(rs.internal_rejection_counts()[0], 2, "two retired skips");

        // Inline-config frame: OPD1 VIDEO_CONFIG_INLINE (0x02) rides the
        // OPU1 header as FLAG_CONFIG_INLINE (0x04) on data shards.
        let pkt4 = build_frame_packets(
            SESSION,
            4,
            MEDIA_TYPE_VIDEO,
            flag::VIDEO_CONFIG_INLINE,
            9400,
            &[0x42u8; 40],
            &aes_key,
            0,
        )
        .unwrap();
        assert_eq!(pkt4[0][13], FLAG_CONFIG_INLINE);
        let f4 = rs.accept(&pkt4[0], 40).unwrap().expect("seq 4 completes");
        assert_eq!(f4.frame.flags, flag::VIDEO_CONFIG_INLINE);
        assert_eq!(f4.frame.payload.len(), 40);
    }
}
