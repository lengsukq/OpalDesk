//! rustls TLS configuration for the OpalCast channel.
//!
//! The Android daemon presents a self-signed certificate over a plain
//! `SSLServerSocket` on `:19878` (no public CA chain, no ALPN), so the client
//! uses a custom verifier: signature and cipher security stay with the `ring`
//! provider, while chain-of-trust validation is replaced by the TOFU trust
//! store (see [`crate::trust`]).

use std::sync::Arc;

use opal_contract::TransportError;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::CryptoProvider;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, ServerConfig};

use crate::trust::{TrustDecision, TrustStore};

/// Danger-style verifier that delegates certificate identity to the TOFU
/// trust store while keeping the provider's signature verification.
struct TofuVerifier {
    provider: Arc<CryptoProvider>,
    store: Arc<TrustStore>,
    host: String,
}

impl std::fmt::Debug for TofuVerifier {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("TofuVerifier")
            .field("host", &self.host)
            .finish_non_exhaustive()
    }
}

impl ServerCertVerifier for TofuVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        match self.store.verify_or_record(&self.host, end_entity.as_ref()) {
            Ok(TrustDecision::FirstUseRecorded) => {
                eprintln!(
                    "OPALDESK_LINUX_TRANSPORT_TOFU_FIRST_USE host={} (trust-on-first-use accepted)",
                    self.host
                );
                Ok(ServerCertVerified::assertion())
            }
            Ok(TrustDecision::Trusted) => Ok(ServerCertVerified::assertion()),
            Err(e) => Err(rustls::Error::General(render_error(&e))),
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

/// Renders a transport error for embedding into `rustls::Error::General`
/// (the contract error type exposes `Debug` only).
fn render_error(e: &TransportError) -> String {
    format!("{e:?}")
}

/// Builds the client TLS configuration (ring provider + TOFU verifier).
pub(crate) fn build_client_config(
    store: Arc<TrustStore>,
    host: String,
) -> Result<ClientConfig, TransportError> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let verifier = TofuVerifier {
        provider: provider.clone(),
        store,
        host,
    };
    let config = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| TransportError::Tls(format!("tls protocol versions: {e}")))?
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(verifier))
        .with_no_client_auth();
    Ok(config)
}

/// Builds a server TLS configuration presenting one self-signed certificate.
///
/// Used by the in-process mock daemon in this crate's tests and by the
/// integration agent's mock-daemon E2E harness (`cert_der`/`key_der` are DER
/// encodings; the key must be PKCS#8).
pub fn daemon_server_config(
    cert_der: &[u8],
    key_pkcs8_der: &[u8],
) -> Result<ServerConfig, TransportError> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let cert = CertificateDer::from(cert_der.to_vec());
    let key = PrivateKeyDer::Pkcs8(rustls::pki_types::PrivatePkcs8KeyDer::from(
        key_pkcs8_der.to_vec(),
    ));
    ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| TransportError::Tls(format!("tls protocol versions: {e}")))?
        .with_no_client_auth()
        .with_single_cert(vec![cert], key)
        .map_err(|e| TransportError::Tls(format!("bad server certificate/key pair: {e}")))
}

/// Parses a host string (IP literal or DNS name) into a rustls `ServerName`.
pub(crate) fn parse_server_name(host: &str) -> Result<ServerName<'static>, TransportError> {
    ServerName::try_from(host.to_string())
        .map_err(|_| TransportError::Tls(format!("invalid server name: {host}")))
}
