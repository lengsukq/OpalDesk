//! OpalCast session orchestration for the OpalDesk Linux client.
//!
//! Owner: Agent S (Wave 3) — `docs/LINUX_AGENT_TASK_SPLIT.md` §5.8.
//!
//! Responsibilities: connection lifecycle and the desktop session state
//! machine; tokio task wiring of the transport event pump, the command
//! pump, the PING loop and latency statistics; video frame routing into the
//! "newest frame wins" decode slot; audio frames into a bounded ordered queue
//! feeding the [`AudioSink`](opal_contract::AudioSink); RESIZE → IDR
//! self-healing; bounded exponential-backoff reconnection; and the
//! [`SessionManager`] holding the single desktop slot.
//!
//! # Architecture
//!
//! Each session owns **one dedicated worker thread** running a current-thread
//! tokio runtime. This is deliberate: the frozen
//! [`FrameTransport`](opal_contract::FrameTransport) contract declares
//! `async fn send_control`, so for a generic `T: FrameTransport` the compiler
//! cannot prove the returned future is `Send` and `tokio::spawn` is unusable
//! (see the delivery report for the suggested contract refinement). Running
//! the whole event pump / command pump / PING loop inside `block_on` on a
//! private thread needs no `Send` bound at all, keeps static dispatch
//! (generics, never `dyn` for the transport), and costs one thread per
//! session.
//!
//! - [`spawn_session`]: single session lifecycle (connector → HELLO →
//!   AUTH → streaming → reconnect/terminal).
//! - [`SessionHandle`]: command sender, take-once event receiver, state and
//!   auth-token sharing for the front-end.
//! - [`SessionManager`]: desktop slot, desktop replacement semantics and a
//!   merged global event stream with session attribution
//!   ([`SessionEnvelope`]).
//! - video: `TransportEvent::Frame(VIDEO_FRAME)` → single-slot latest-frame
//!   channel → decode thread ([`opal_contract::VideoDecoder`]) → injected
//!   presenter callback. Decode failures flush the decoder and send
//!   `ControlCommand::RequestIdr`.
//! - audio: `AUDIO_FRAME` → bounded ordered queue (drop-oldest) → audio
//!   thread (AAC-LC decode → [`opal_contract::AudioSink`]); consecutive
//!   errors degrade audio to disabled until the next AUDIO_CONFIG.
//! - PING loop: one probe per `SessionTuning::ping_interval`; the RTT is the
//!   round trip of the echoed ping id (same clock domain as
//!   `SessionTuning::now_us`). `ping_miss_limit` consecutive misses declare
//!   the connection dead and start the reconnect chain.
//!
//! # Clock-domain note (LatencyReport::net_age_ms)
//!
//! `WireFrame::timestamp_us` is stamped by the phone's monotonic clock which
//! shares no epoch with the client clock, so `now - timestamp_us` cannot be
//! reported in absolute terms (the daemon PONG handler echoes the id verbatim
//! and never reveals its own clock). The session therefore reports
//! `net_age_ms` as a **relative trend**: the per-frame arrival offset
//! (`now_us() - timestamp_us`) minus its running EMA (alpha 1/64, seeded with
//! the first sample of the connection). A growth trend therefore shows up as
//! increasing `net_age_ms`; the absolute value carries no meaning across
//! sessions.
//!
//! # Logging
//!
//! Diagnostics go to stderr with the `OPALDESK_LINUX_SESSION:` prefix,
//! matching the daemon's `OPALDESK_*` style for journalctl cross-checking.

#![deny(missing_docs)]
#![forbid(unsafe_code)]

pub mod audio;
mod budget;
pub mod config;
pub mod connector;
pub mod decode;
pub mod error;
pub mod handle;
pub mod manager;
pub mod slots;
pub mod spawn;
pub mod worker;

/// Emit one `OPALDESK_LINUX_SESSION: <message>` line on stderr.
macro_rules! session_log {
    ($($arg:tt)*) => {
        eprintln!("OPALDESK_LINUX_SESSION: {}", format!($($arg)*))
    };
}

pub(crate) use session_log;

pub use budget::DEFAULT_FILE_BUDGET_BYTES;
pub use config::{
    AudioSinkFactory, DecoderFactory, NowUs, PreferredCodec, PresenterFn, SessionDeps,
    SessionParams, SessionRole, SessionTuning,
};
pub use connector::{OpalcastConnector, TransportConnector, TransportStartup};
pub use error::SessionError;
pub use handle::{SessionHandle, SessionState};
pub use manager::{SessionEnvelope, SessionInfo, SessionManager};
pub use spawn::{default_audio_sink_factory, default_video_decoder_factory, spawn_session};

// Convenience re-exports of the contract types the front-end juggles together
// with this crate's API.
pub use opal_contract::{ControlCommand, DecodedFrame, LatencyReport, SessionEvent};

use std::sync::atomic::{AtomicU64, Ordering};

/// Process-wide session id source (unique across all [`SessionManager`]s).
static NEXT_SESSION_ID: AtomicU64 = AtomicU64::new(1);

pub(crate) fn next_session_id() -> u64 {
    NEXT_SESSION_ID.fetch_add(1, Ordering::Relaxed)
}
