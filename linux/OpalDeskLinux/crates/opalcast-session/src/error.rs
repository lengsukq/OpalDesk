//! Session-layer error type.

use std::fmt;

/// Errors surfaced by session creation and handle operations.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionError {
    /// The [`SessionParams`] are invalid (e.g. an internal thread spawn
    /// failure while constructing the session).
    InvalidParams(String),
    /// The target session is already closed, so the operation has no effect.
    SessionClosed,
}

impl fmt::Display for SessionError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            SessionError::InvalidParams(msg) => write!(f, "invalid session params: {msg}"),
            SessionError::SessionClosed => write!(f, "session is closed"),
        }
    }
}

impl std::error::Error for SessionError {}
