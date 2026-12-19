//! OpalDesk Linux Wayland client — integration layer (owner: agent E,
//! Wave 4, `docs/LINUX_AGENT_TASK_SPLIT.md` §5.9).
//!
//! This crate assembles the nine delivered workspace crates into a usable
//! CLI (`opaldesk-linux`). `src/main.rs` is a thin wrapper; all logic lives
//! here so `tests/e2e.rs` can exercise it against an in-process mock daemon.
//!
//! # Module map
//!
//! - [`cli`]: clap argument definitions and command dispatch (thin).
//! - [`config`]: persisted client config — a stable `client_id` (the daemon
//!   trust store keys on it) and per-host auth tokens, stored at
//!   `<data>/opaldesk/linux-client.json`.
//! - [`error`]: the top-level [`AppError`] aggregating every workspace error
//!   type surfaced by the CLI.
//! - [`session_runner`]: headless session bootstrap (params + connector +
//!   `SessionManager`) and the shared UI state (window/stream geometry) plus
//!   the global `SessionEvent` pump loop; used by every subcommand and by
//!   the E2E tests.
//! - [`display_coordinator`]: the geometry-negotiation decision point
//!   (DisplayCoordinator) — the ONLY component that decides and emits
//!   `RESIZE_CONFIG` for the desktop session (invariant G4).
//! - [`commands`]: the three subcommand implementations (`connect`,
//!   `list-apps`, `latency-report`) and their printing helpers.
//! - [`frontend`]: the Wayland front-end for `connect` — `Shell` window
//!   wiring, the shell event pump, coordinator-driven resize forwarding,
//!   and process shutdown.
//! - [`input_bridge`]: bin-side `wl_seat`/`wl_pointer`/`wl_keyboard`/
//!   `wl_touch`/`zwp_text_input_v3`/`wl_data_device` bindings feeding
//!   `opal_input`'s pure mappers and `opal-deskextras`' file sender.
//! - [`clipboard_bridge`]: wlr-data-control clipboard sync threads built on
//!   `wl-clipboard-rs` and the `opal_deskextras::ClipboardSync` policy.
//! - [`transfer_bridge`]: the `FileSender` chunk pump (drag-in uploads) and
//!   drag-out file offering.
//! - [`latency`]: pure quantile aggregation for `latency-report`.
//!
//! # Threading model (one `connect` run)
//!
//! ```text
//! main thread            shell event pump (dispatch_blocking) + shutdown
//! session worker threads 1 per session (spawned by opalcast-session)
//! decode/audio threads   1 + 1 per session (spawned by opalcast-session)
//! session-events thread  drains merged SessionEnvelope stream → UI/bridges
//! input thread           wl_seat queue → opal-input mappers → commands
//! clipboard threads      remote-push writer + local-change watcher
//! transfer thread        FileSender chunk pump for drag-in uploads
//! ctrl-c thread          tokio signal → quit flag + close_all
//! ```
//!
//! # Logging
//!
//! All diagnostics go to stderr with the `OPALDESK_LINUX_*` uppercase tag
//! style (e.g. `OPALDESK_LINUX_APP:`, `OPALDESK_LINUX_INPUT:`) so
//! `journalctl -t` / grep cross-checking stays consistent with the daemon.

#![deny(missing_docs)]
#![forbid(unsafe_code)]

pub mod cli;
pub mod clipboard_bridge;
pub mod commands;
pub mod config;
pub mod display_coordinator;
pub mod error;
pub mod frontend;
pub mod input_bridge;
pub mod latency;
pub mod session_runner;
pub mod transfer_bridge;

/// Emits one `OPALDESK_LINUX_<TAG>: <message>` line on stderr. Supports
/// inline format captures (`{name}`) because the format string stays a
/// literal inside `format!`.
macro_rules! opal_log {
    ($tag:literal, $fmt:literal $(, $arg:expr)* $(,)?) => {{
        eprintln!("OPALDESK_LINUX_{}: {}", $tag, format!($fmt $(, $arg)*));
    }};
}

pub(crate) use opal_log;
