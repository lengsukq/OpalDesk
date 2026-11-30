//! OpalCast media transport for the OpalDesk Linux client.
//!
//! Owner: Agent T (Wave 2) — `docs/LINUX_AGENT_TASK_SPLIT.md` §5.5.
//!
//! Responsibilities: rustls TLS handshake with TOFU trust store
//! (`~/.local/share/opaldesk/trust/`); raw OPD1 frames inside TLS; UDP OPU1
//! media channel with AES-128-GCM and Reed-Solomon FEC (ported byte-for-byte
//! from the daemon, no third-party FEC crate); UDP NAT punch and TCP
//! fallback; the [`FrameTransport`](opal_contract::FrameTransport)
//! implementation and transport statistics.
//!
//! # Module map
//!
//! - [`fec`]: GF(2^8) Reed-Solomon erasure codec (port of `ReedSolomonFec.java`).
//! - [`media`]: OPU1 headers, AES-128-GCM framing, punch packets, incremental
//!   reassembler (port of the `OpalCastUdpMediaChannel.java` static helpers).
//! - [`trust`]: TOFU fingerprint trust store (one file per host).
//! - [`tls`]: rustls client configuration with the TOFU verifier, plus the
//!   server configuration helper for in-process mock daemons.
//! - [`transport`]: [`OpalcastTransport`] — the [`FrameTransport`] implementation.
//!
//! # Typical session-layer flow
//!
//! ```no_run
//! # async fn demo() -> Result<(), opal_contract::TransportError> {
//! use opal_contract::FrameTransport;
//! use opalcast_transport::{OpalcastTransport, TransportConfig};
//!
//! let config = TransportConfig::new("192.168.1.10", 19878, "/home/me/.local/share/opaldesk/trust");
//! let transport = OpalcastTransport::connect(config).await?;
//! let mut events = transport.events();
//! // ... session layer sends frame_type::HELLO via transport.send_control(...)
//! //     and reads the AUTH_RESULT TransportEvent::Frame from `events`;
//! //     when it carries a UdpOffer:
//! // transport.enable_udp(&offer)?;
//! // ... await TransportEvent::UdpActive(true) before expecting UDP frames.
//! transport.close();
//! # Ok(())
//! # }
//! ```

#![deny(missing_docs)]

pub mod fec;
pub mod media;
pub mod tls;
pub mod transport;
pub mod trust;

pub use opal_contract::{
    FrameTransport, TransportError, TransportEvent, TransportStats, UdpOffer, WireFrame,
};

pub use tls::daemon_server_config;
pub use transport::{OpalcastTransport, TransportConfig};
pub use trust::{TrustDecision, TrustStore};

// Convenience re-exports of the OPU1 codec surface (used by this crate's
// tests, by the session layer and by the integration agent's mock daemon).
pub use media::{
    base64_decode_key, base64_encode, build_frame_packets, build_gcm_iv, build_punch_packet,
    is_valid_punch_packet, parse_opu1_header, resolve_parity_count, MediaReassembler, Opu1Header,
    ReassembledFrame, DEFAULT_FEC_PCT, DEFAULT_PUNCH_TIMEOUT_MS, FLAG_CONFIG_INLINE, FLAG_KEYFRAME,
    FLAG_PARITY, GCM_IV_BYTES, GCM_KEY_BYTES, MAX_DATA_SHARDS, MAX_PARITY_SHARDS, MAX_SHARD_BYTES,
    MEDIA_TYPE_AUDIO, MEDIA_TYPE_PUNCH, MEDIA_TYPE_VIDEO, OPU1_HEADER_SIZE, OPU1_MAGIC,
};
