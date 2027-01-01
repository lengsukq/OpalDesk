//! Top-level error type for the CLI.

use std::fmt;

/// Errors surfaced by the `opaldesk-linux` CLI.
#[derive(Debug)]
pub enum AppError {
    /// `SessionManager` rejected a spawn request (invalid params / capacity).
    Session(opalcast_session::SessionError),
    /// The Wayland shell failed to start (no compositor, missing globals).
    Shell(opal_wayland_shell::ShellError),
    /// Transport-level failure (I/O, TLS/TOFU, protocol violation).
    Transport(String),
    /// Configuration store failure.
    Config(String),
    /// Generic I/O failure.
    Io(String),
    /// The requested operation timed out (list-apps / latency-report).
    Timeout(String),
}

impl fmt::Display for AppError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            AppError::Session(e) => write!(f, "session error: {e}"),
            AppError::Shell(e) => write!(f, "wayland shell error: {e}"),
            AppError::Transport(e) => write!(f, "transport error: {e}"),
            AppError::Config(e) => write!(f, "config error: {e}"),
            AppError::Io(e) => write!(f, "io error: {e}"),
            AppError::Timeout(e) => write!(f, "timeout: {e}"),
        }
    }
}

impl std::error::Error for AppError {}

impl From<opalcast_session::SessionError> for AppError {
    fn from(e: opalcast_session::SessionError) -> Self {
        AppError::Session(e)
    }
}

impl From<opal_wayland_shell::ShellError> for AppError {
    fn from(e: opal_wayland_shell::ShellError) -> Self {
        AppError::Shell(e)
    }
}

impl From<opal_contract::TransportError> for AppError {
    fn from(e: opal_contract::TransportError) -> Self {
        AppError::Transport(format!("{e:?}"))
    }
}

impl From<std::io::Error> for AppError {
    fn from(e: std::io::Error) -> Self {
        AppError::Io(e.to_string())
    }
}
