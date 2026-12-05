//! Error type for the Wayland shell.

use std::fmt;

/// Error returned by [`Shell`](crate::Shell) operations.
#[derive(Debug)]
pub enum ShellError {
    /// Connecting to the Wayland compositor failed (no compositor, no
    /// `WAYLAND_DISPLAY`, broken `WAYLAND_SOCKET`, ...).
    Connect(String),
    /// A global required by the requested operation is not advertised by the
    /// compositor (e.g. `xdg_wm_base`).
    MissingGlobal {
        /// Interface name of the missing global.
        name: &'static str,
    },
    /// Binding a global failed (absent global or unsupported version).
    Bind(String),
    /// A Wayland protocol error was reported by the compositor.
    Protocol(String),
    /// Underlying I/O error on the Wayland socket or a shared-memory pool.
    Io(String),
}

impl fmt::Display for ShellError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            ShellError::Connect(m) => write!(f, "wayland connect failed: {m}"),
            ShellError::MissingGlobal { name } => write!(f, "missing wayland global: {name}"),
            ShellError::Bind(m) => write!(f, "wayland global bind failed: {m}"),
            ShellError::Protocol(m) => write!(f, "wayland protocol error: {m}"),
            ShellError::Io(m) => write!(f, "wayland shell i/o error: {m}"),
        }
    }
}

impl std::error::Error for ShellError {}
