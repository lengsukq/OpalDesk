//! Transport construction abstraction (initial connect and reconnects).

use std::future::Future;
use std::pin::Pin;

use opal_contract::{TransportError, UdpOffer};
use opalcast_transport::{OpalcastTransport, TransportConfig};

/// Result of one successful connector round: a fresh transport plus the
/// local UDP media port bound at connect time (`0` when UDP is disabled),
/// which HELLO advertises as `udp_media_port`.
///
/// The port must be re-read on every attempt because each reconnect binds a
/// fresh socket.
#[derive(Debug)]
pub struct TransportStartup<T> {
    /// Newly connected transport (TLS handshake complete).
    pub transport: T,
    /// Local UDP media listen port for `HelloInfo::udp_media_port`
    /// (`0` = do not use UDP).
    pub udp_local_port: u16,
}

/// Builds connected transports for a session: once for the initial connect
/// and once per reconnect attempt.
///
/// The trait is object-safe on purpose — a session stores
/// `Arc<dyn TransportConnector<T>>`. The boxed future only needs to live
/// until it is awaited on the session's own worker thread, hence no `Send`
/// bound (the frozen [`FrameTransport`] contract makes generic
/// `send_control` futures non-`Send`; the session avoids `tokio::spawn`
/// entirely, see the crate docs).
pub trait TransportConnector<T>: Send + Sync + 'static {
    /// Build one connected transport. Called with the session worker's
    /// connect timeout wrapped around it by the worker itself.
    fn connect(
        &self,
    ) -> Pin<Box<dyn Future<Output = Result<TransportStartup<T>, TransportError>> + '_>>;

    /// Start the UDP media path with the offer decoded from AUTH_RESULT.
    /// Activation is asynchronous: the transport emits
    /// `TransportEvent::UdpActive` once punching completes (or falls back).
    fn enable_udp(&self, transport: &T, offer: &UdpOffer) -> Result<(), TransportError>;
}

/// [`TransportConnector`] for the real `rustls` TOFU transport
/// ([`OpalcastTransport`]).
#[derive(Debug, Clone)]
pub struct OpalcastConnector {
    /// Transport configuration (host, port, trust dir, UDP enable).
    pub config: TransportConfig,
}

impl TransportConnector<OpalcastTransport> for OpalcastConnector {
    fn connect(
        &self,
    ) -> Pin<
        Box<dyn Future<Output = Result<TransportStartup<OpalcastTransport>, TransportError>> + '_>,
    > {
        let config = self.config.clone();
        Box::pin(async move {
            let transport = OpalcastTransport::connect(config).await?;
            let udp_local_port = transport.udp_local_port();
            Ok(TransportStartup {
                transport,
                udp_local_port,
            })
        })
    }

    fn enable_udp(
        &self,
        transport: &OpalcastTransport,
        offer: &UdpOffer,
    ) -> Result<(), TransportError> {
        transport.enable_udp(offer)
    }
}
