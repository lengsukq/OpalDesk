//! Error type shared by every codec in this crate.

use std::fmt;

/// Codec failure raised by OPD1 framing or by payload encode/decode.
///
/// Every decode path returns [`ProtocolError`] instead of panicking, so
/// hostile or truncated network input can never abort the client.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ProtocolError {
    /// Stream magic did not match `OPD1`; the stream decoder buffer has been
    /// reset and the four observed bytes are carried for diagnostics.
    BadMagic([u8; 4]),
    /// A payload length exceeded [`crate::MAX_PAYLOAD_LEN`] (the 16 MiB OOM
    /// guard shared with the daemon).
    PayloadTooLarge(usize),
    /// A binary payload was shorter than its fixed minimum layout size.
    Truncated {
        /// Minimum byte count the payload layout requires.
        expected_min: usize,
        /// Actual byte count supplied.
        actual: usize,
    },
    /// Structurally invalid payload: unknown enum discriminant, malformed
    /// JSON, mid-record truncation, or a protocol invariant violation.
    Invalid(String),
}

impl fmt::Display for ProtocolError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::BadMagic(magic) => write!(f, "invalid OPD1 magic: {:02X?}", magic),
            Self::PayloadTooLarge(len) => write!(f, "payload exceeds 16 MiB limit: {len} bytes"),
            Self::Truncated {
                expected_min,
                actual,
            } => write!(
                f,
                "payload truncated: need at least {expected_min} bytes, got {actual}"
            ),
            Self::Invalid(message) => write!(f, "invalid payload: {message}"),
        }
    }
}

impl std::error::Error for ProtocolError {}
