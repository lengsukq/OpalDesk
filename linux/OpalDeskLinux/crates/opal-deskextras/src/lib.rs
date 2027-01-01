//! Clipboard sync and file transfer extras for the OpalDesk Linux client.
//!
//! Owner: Agent X (Wave 2) — `docs/LINUX_AGENT_TASK_SPLIT.md` §5.7.
//!
//! Two policy modules, both pure state machines over `opal-contract` types
//! (the actual wlr-data-control / wl_data_device / session-channel I/O is
//! wired up by the integration binary):
//!
//! - [`clipboard`]: bidirectional clipboard synchronization policy
//!   (remote push handling, local change uplink with monotonic sequence
//!   numbers, echo-loop suppression by content hash, PNG/text format
//!   validation).
//! - [`file_transfer`]: file upload chunking state machine (START → DATA* →
//!   END, ACK-driven window, timeout/cancel/abort) and download reassembly
//!   (atomic `.part` finalization into the download directory, filename
//!   sanitization, concurrency and size caps).

#![forbid(unsafe_code)]
#![deny(missing_docs)]

pub mod clipboard;
pub mod file_transfer;
