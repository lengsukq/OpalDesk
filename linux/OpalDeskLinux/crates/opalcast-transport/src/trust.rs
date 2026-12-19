//! Trust-On-First-Use (TOFU) certificate trust store.
//!
//! Mirrors the macOS client behaviour: the SHA-256 fingerprint of the
//! device's self-signed TLS certificate is recorded on the very first
//! connection and every later connection must present the same certificate.
//! Records live in one file per host inside the trust directory (by default
//! `~/.local/share/opaldesk/trust/`, supplied by the caller via
//! [`TransportConfig`][crate::TransportConfig]).

use std::fs;
use std::path::{Path, PathBuf};

use opal_contract::TransportError;

/// Result of [`TrustStore::verify_or_record`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TrustDecision {
    /// First connection to this host: the fingerprint was recorded.
    FirstUseRecorded,
    /// The presented fingerprint matches the stored record.
    Trusted,
}

/// File-backed TOFU trust store (one `<host>.fp` fingerprint file per host).
#[derive(Debug, Clone)]
pub struct TrustStore {
    dir: PathBuf,
}

impl TrustStore {
    /// Opens (and creates, if missing) the trust directory.
    pub fn open(dir: impl Into<PathBuf>) -> Result<Self, TransportError> {
        let dir = dir.into();
        fs::create_dir_all(&dir).map_err(|e| {
            TransportError::Tls(format!("cannot create trust dir {}: {e}", dir.display()))
        })?;
        Ok(Self { dir })
    }

    /// The trust directory backing this store.
    pub fn dir(&self) -> &Path {
        &self.dir
    }

    /// Lowercase hex SHA-256 fingerprint of a DER-encoded certificate.
    pub fn fingerprint_hex(cert_der: &[u8]) -> String {
        let digest = ring::digest::digest(&ring::digest::SHA256, cert_der);
        let mut hex = String::with_capacity(digest.as_ref().len() * 2);
        for byte in digest.as_ref() {
            hex.push(HEX[(byte >> 4) as usize] as char);
            hex.push(HEX[(byte & 0x0F) as usize] as char);
        }
        hex
    }

    /// Sanitizes a host string into a safe file-system key.
    ///
    /// Only `[A-Za-z0-9._-]` survive; every other character (including IPv6
    /// colons) is replaced with `_`. The store is keyed by host only: one
    /// device = one daemon = one certificate, independent of the port.
    pub fn sanitize_host(host: &str) -> String {
        let sanitized: String = host
            .chars()
            .map(|c| {
                if c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-') {
                    c
                } else {
                    '_'
                }
            })
            .collect();
        if sanitized.is_empty() {
            "unknown".to_string()
        } else {
            sanitized
        }
    }

    fn record_path(&self, host: &str) -> PathBuf {
        self.dir.join(format!("{}.fp", Self::sanitize_host(host)))
    }

    /// Reads the stored fingerprint for `host`, if any.
    pub fn stored_fingerprint(&self, host: &str) -> Option<String> {
        fs::read_to_string(self.record_path(host))
            .ok()
            .map(|s| s.trim().to_ascii_lowercase())
            .filter(|s| !s.is_empty())
    }

    /// TOFU check used by the TLS verifier during the handshake.
    ///
    /// - No record yet: record `fingerprint(cert_der)` and allow.
    /// - Record matches: allow.
    /// - Record differs: reject (MITM / reinstall daemon) with a
    ///   [`TransportError::Tls`] naming both fingerprints.
    pub fn verify_or_record(
        &self,
        host: &str,
        cert_der: &[u8],
    ) -> Result<TrustDecision, TransportError> {
        let presented = Self::fingerprint_hex(cert_der);
        match self.stored_fingerprint(host) {
            None => {
                let path = self.record_path(host);
                // Write through a temp file + rename so a crash cannot leave
                // a half-written fingerprint behind.
                let tmp = self.dir.join(format!(
                    ".{}.tmp-{}",
                    Self::sanitize_host(host),
                    std::process::id()
                ));
                fs::write(&tmp, format!("{presented}\n")).map_err(|e| {
                    TransportError::Tls(format!("cannot write TOFU record {}: {e}", tmp.display()))
                })?;
                fs::rename(&tmp, &path).map_err(|e| {
                    TransportError::Tls(format!(
                        "cannot install TOFU record {}: {e}",
                        path.display()
                    ))
                })?;
                eprintln!("OPALDESK_LINUX_TRANSPORT_TOFU_RECORDED host={host} fp={presented}");
                Ok(TrustDecision::FirstUseRecorded)
            }
            Some(stored) if stored == presented => Ok(TrustDecision::Trusted),
            Some(stored) => {
                eprintln!(
                    "OPALDESK_LINUX_TRANSPORT_TOFU_MISMATCH host={host} stored={stored} presented={presented}"
                );
                Err(TransportError::Tls(format!(
                    "TOFU fingerprint mismatch for {host}: stored {stored}, presented {presented}"
                )))
            }
        }
    }

    /// Removes the stored fingerprint for `host`. Returns whether a record
    /// existed. Useful for an explicit "forget this device" UI action.
    pub fn forget(&self, host: &str) -> Result<bool, TransportError> {
        match fs::remove_file(self.record_path(host)) {
            Ok(()) => Ok(true),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(false),
            Err(e) => Err(TransportError::Io(format!(
                "cannot remove TOFU record for {host}: {e}"
            ))),
        }
    }
}

const HEX: &[u8; 16] = b"0123456789abcdef";

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fingerprint_is_sha256_hex() {
        // ring SHA-256 of the empty string.
        assert_eq!(
            TrustStore::fingerprint_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        // abcdef
        assert_eq!(
            TrustStore::fingerprint_hex(b"abcdef"),
            "bef57ec7f53a6d40beb640a780a639c83bc29ac8a9816f1fc6c5c6dcd93c4721"
        );
    }

    #[test]
    fn host_sanitization_is_filesystem_safe() {
        assert_eq!(TrustStore::sanitize_host("192.168.1.10"), "192.168.1.10");
        assert_eq!(TrustStore::sanitize_host("fe80::1234"), "fe80__1234");
        // Dots survive, slashes do not: no path traversal is possible because
        // the record file is always "<sanitized>.fp" inside the trust dir.
        assert_eq!(TrustStore::sanitize_host("../../etc"), ".._.._etc");
        assert_eq!(TrustStore::sanitize_host(""), "unknown");
    }

    #[test]
    fn tofu_record_verify_reject_forget_cycle() {
        let dir = std::env::temp_dir().join(format!(
            "opaldesk-trust-test-{}-{}",
            std::process::id(),
            line!()
        ));
        let store = TrustStore::open(&dir).unwrap();
        let host = "10.1.2.3";

        assert_eq!(store.stored_fingerprint(host), None);
        let d1 = store.verify_or_record(host, b"cert-v1").unwrap();
        assert_eq!(d1, TrustDecision::FirstUseRecorded);
        assert_eq!(
            store.stored_fingerprint(host).unwrap(),
            TrustStore::fingerprint_hex(b"cert-v1")
        );
        assert_eq!(
            store.verify_or_record(host, b"cert-v1").unwrap(),
            TrustDecision::Trusted
        );

        let err = store.verify_or_record(host, b"cert-v2").unwrap_err();
        assert!(matches!(err, TransportError::Tls(_)), "{err:?}");
        let rendered = format!("{err:?}");
        assert!(rendered.contains("mismatch"), "{rendered}");

        assert!(store.forget(host).unwrap());
        assert!(!store.forget(host).unwrap());
        assert_eq!(store.stored_fingerprint(host), None);
        // After forgetting, a new certificate is recorded again.
        assert_eq!(
            store.verify_or_record(host, b"cert-v2").unwrap(),
            TrustDecision::FirstUseRecorded
        );

        let _ = fs::remove_dir_all(&dir);
    }
}
