use crate::fingerprint;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{verify_tls12_signature, verify_tls13_signature, CryptoProvider};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, Error as RustlsError, SignatureScheme};
use serde::Serialize;
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::watch;
use tokio_rustls::TlsConnector;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(8);
const ACCEPT_ERROR_BACKOFF: Duration = Duration::from_millis(100);
const MAX_ACTIVE_TUNNELS: usize = 16;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProbedCertInfo {
    pub host: String,
    pub port: u16,
    pub fingerprint: String,
    pub short_fingerprint: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProbedCastHealth {
    pub host: String,
    pub port: u16,
    pub device_name: String,
    pub fingerprint: String,
    pub short_fingerprint: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalWsTunnelInfo {
    pub local_port: u16,
    pub local_ws_url: String,
    pub verified_fingerprint: String,
    pub short_fingerprint: String,
}

fn ring_provider() -> Arc<CryptoProvider> {
    Arc::new(rustls::crypto::ring::default_provider())
}

fn format_host_port(host: &str, port: u16) -> String {
    let trimmed = host.trim();
    if trimmed.contains(':') && !trimmed.starts_with('[') {
        format!("[{trimmed}]:{port}")
    } else {
        format!("{trimmed}:{port}")
    }
}

fn parse_server_name(host: &str) -> Result<ServerName<'static>, String> {
    let clean = host.trim().trim_matches(|c| c == '[' || c == ']').to_string();
    ServerName::try_from(clean).map_err(|e| format!("无效的目标主机地址 ({host}): {e}"))
}

#[derive(Debug)]
enum CertVerifyPolicy {
    /// Captures the peer leaf SHA-256 fingerprint and aborts the handshake immediately.
    CaptureAndAbort,
    /// Captures the leaf SHA-256 fingerprint for read-only `/health` discovery probes ONLY
    /// (never used for actual OpalCast stream tunnels, which strictly use `RequirePin`).
    CaptureAndAllowHealth,
    /// Strictly enforces a SHA-256 leaf fingerprint pin before completing the TLS handshake.
    RequirePin(String),
}

#[derive(Debug)]
struct OpalCertVerifier {
    policy: CertVerifyPolicy,
    captured_hex: Arc<Mutex<Option<String>>>,
    provider: Arc<CryptoProvider>,
}

impl OpalCertVerifier {
    fn new(policy: CertVerifyPolicy, captured_hex: Arc<Mutex<Option<String>>>) -> Self {
        Self {
            policy,
            captured_hex,
            provider: ring_provider(),
        }
    }
}

impl ServerCertVerifier for OpalCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, RustlsError> {
        let actual_hex = fingerprint::sha256_hex(end_entity.as_ref());
        match &self.policy {
            CertVerifyPolicy::CaptureAndAbort => {
                if let Ok(mut slot) = self.captured_hex.lock() {
                    *slot = Some(actual_hex);
                }
                Err(RustlsError::General("opaldesk_probe_captured".into()))
            }
            CertVerifyPolicy::CaptureAndAllowHealth => {
                if let Ok(mut slot) = self.captured_hex.lock() {
                    *slot = Some(actual_hex);
                }
                Ok(ServerCertVerified::assertion())
            }
            CertVerifyPolicy::RequirePin(expected_pin) => {
                if !fingerprint::matches(&actual_hex, expected_pin) {
                    return Err(RustlsError::General(format!(
                        "TLS 证书指纹不匹配（预期 {}，实际 {}）",
                        fingerprint::format_short(expected_pin),
                        fingerprint::format_short(&actual_hex)
                    )));
                }
                if let Ok(mut slot) = self.captured_hex.lock() {
                    *slot = Some(actual_hex);
                }
                Ok(ServerCertVerified::assertion())
            }
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        verify_tls12_signature(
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
    ) -> Result<HandshakeSignatureValid, RustlsError> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

fn build_client_config(verifier: Arc<dyn ServerCertVerifier>) -> Result<Arc<ClientConfig>, String> {
    let provider = ring_provider();
    let cfg = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| format!("初始化 TLS 配置失败: {e}"))?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_no_client_auth();
    Ok(Arc::new(cfg))
}

pub async fn probe_certificate_fingerprint(
    host: &str,
    port: u16,
    timeout_ms: u64,
) -> Result<ProbedCertInfo, String> {
    let addr = format_host_port(host, port);
    let server_name = parse_server_name(host)?;
    let captured = Arc::new(Mutex::new(None));
    let verifier = Arc::new(OpalCertVerifier::new(
        CertVerifyPolicy::CaptureAndAbort,
        captured.clone(),
    ));
    let tls_cfg = build_client_config(verifier)?;
    let timeout_dur = Duration::from_millis(timeout_ms.clamp(800, 15_000));

    let tcp = tokio::time::timeout(timeout_dur, TcpStream::connect(&addr))
        .await
        .map_err(|_| format!("连接设备 {addr} 超时，请确认手机与电脑处于同一局域网且已开启共享"))?
        .map_err(|e| format!("无法连接设备 {addr}: {e}"))?;
    let _ = tcp.set_nodelay(true);

    let connector = TlsConnector::from(tls_cfg);
    let _ = tokio::time::timeout(timeout_dur, connector.connect(server_name, tcp)).await;

    let fp = captured
        .lock()
        .ok()
        .and_then(|mut g| g.take())
        .ok_or_else(|| format!("未能从 {addr} 读取有效的 TLS 证书，请检查端口是否正确"))?;

    Ok(ProbedCertInfo {
        host: host.trim().to_string(),
        port,
        short_fingerprint: fingerprint::format_short(&fp),
        fingerprint: fp,
    })
}

pub fn parse_cast_health_http_response(raw_http: &str) -> Option<String> {
    let (head, body) = raw_http
        .split_once("\r\n\r\n")
        .or_else(|| raw_http.split_once("\n\n"))?;
    let status_line = head.lines().next()?;
    if !status_line.contains(" 200") {
        return None;
    }
    let val: serde_json::Value = serde_json::from_str(body.trim()).ok()?;
    if val.get("ok").and_then(|v| v.as_bool()) != Some(true) {
        return None;
    }
    if val.get("role").and_then(|v| v.as_str()) != Some("cast") {
        return None;
    }
    let name = val
        .get("deviceName")
        .and_then(|v| v.as_str())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("Android 设备");
    Some(name.to_string())
}

/// Probes an OpalDesk TLS endpoint's `GET /health` metadata and captures its real leaf X.509
/// SHA-256 fingerprint in a single short-timeout roundtrip.
pub async fn probe_cast_health(
    host: &str,
    port: u16,
    timeout_ms: u64,
) -> Result<ProbedCastHealth, String> {
    let clean_host = host.trim();
    let addr = format_host_port(clean_host, port);
    let server_name = parse_server_name(clean_host)?;
    let captured = Arc::new(Mutex::new(None));
    let verifier = Arc::new(OpalCertVerifier::new(
        CertVerifyPolicy::CaptureAndAllowHealth,
        captured.clone(),
    ));
    let tls_cfg = build_client_config(verifier)?;
    let timeout_dur = Duration::from_millis(timeout_ms.clamp(400, 5_000));

    let tcp = tokio::time::timeout(timeout_dur, TcpStream::connect(&addr))
        .await
        .map_err(|_| format!("探测 {addr} 超时"))?
        .map_err(|e| format!("无法连接 {addr}: {e}"))?;
    let _ = tcp.set_nodelay(true);

    let mut tls = tokio::time::timeout(
        timeout_dur,
        TlsConnector::from(tls_cfg).connect(server_name, tcp),
    )
    .await
    .map_err(|_| format!("TLS 探测 {addr} 超时"))?
    .map_err(|e| format!("TLS 探测 {addr} 失败: {e}"))?;

    let req = format!("GET /health HTTP/1.1\r\nHost: {addr}\r\nConnection: close\r\n\r\n");
    tokio::time::timeout(timeout_dur, tls.write_all(req.as_bytes()))
        .await
        .map_err(|_| "写入 /health 请求超时".to_string())?
        .map_err(|e| format!("写入 /health 请求失败: {e}"))?;
    let _ = tls.flush().await;

    let mut buf = Vec::with_capacity(1024);
    let mut chunk = [0u8; 1024];
    let _ = tokio::time::timeout(timeout_dur, async {
        while buf.len() < 4096 {
            let n = tls.read(&mut chunk).await?;
            if n == 0 {
                break;
            }
            buf.extend_from_slice(&chunk[..n]);
        }
        Ok::<(), std::io::Error>(())
    })
    .await;

    let raw_http = String::from_utf8_lossy(&buf);
    let device_name = parse_cast_health_http_response(&raw_http)
        .ok_or_else(|| format!("{addr} 未返回有效的 OpalDesk 投屏健康响应"))?;

    let fp = captured
        .lock()
        .ok()
        .and_then(|mut g| g.take())
        .ok_or_else(|| format!("未能读取 {addr} 的叶证书指纹"))?;

    Ok(ProbedCastHealth {
        host: clean_host.to_string(),
        port,
        device_name,
        short_fingerprint: fingerprint::format_short(&fp),
        fingerprint: fp,
    })
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
struct TunnelKey {
    host: String,
    port: u16,
    path: String,
    expected_pin: String,
}

struct ActiveTunnel {
    local_port: u16,
    verified_fingerprint: String,
    shutdown_tx: watch::Sender<bool>,
    last_used_seq: u64,
}

pub struct TlsBridgeRegistry {
    tunnels: Mutex<HashMap<TunnelKey, ActiveTunnel>>,
    ensure_lock: tokio::sync::Mutex<()>,
    use_seq: AtomicU64,
    max_tunnels: usize,
}

impl Default for TlsBridgeRegistry {
    fn default() -> Self {
        Self::new()
    }
}

impl TlsBridgeRegistry {
    pub fn new() -> Self {
        Self::with_capacity(MAX_ACTIVE_TUNNELS)
    }

    pub fn with_capacity(max_tunnels: usize) -> Self {
        Self {
            tunnels: Mutex::new(HashMap::new()),
            ensure_lock: tokio::sync::Mutex::new(()),
            use_seq: AtomicU64::new(1),
            max_tunnels: max_tunnels.max(1),
        }
    }

    pub async fn ensure_tunnel(
        &self,
        host: &str,
        port: u16,
        path: &str,
        expected_pin: &str,
    ) -> Result<LocalWsTunnelInfo, String> {
        let norm_pin = fingerprint::normalize(expected_pin);
        if norm_pin.len() < fingerprint::MIN_PREFIX_HEX_LENGTH {
            return Err("缺少有效的设备证书指纹，请先核验设备指纹".into());
        }
        let clean_host = host.trim().to_string();
        let clean_path = normalize_ws_path(path);

        let probed = probe_certificate_fingerprint(&clean_host, port, 5_000).await?;
        if !fingerprint::matches(&probed.fingerprint, &norm_pin) {
            return Err(format!(
                "TLS 证书指纹不匹配（预期 {}，实际 {}），已阻断连接",
                fingerprint::format_short(&norm_pin),
                probed.short_fingerprint
            ));
        }
        self.ensure_verified_tunnel(&clean_host, port, &clean_path, &probed.fingerprint)
            .await
    }

    async fn ensure_verified_tunnel(
        &self,
        clean_host: &str,
        port: u16,
        clean_path: &str,
        full_verified_fp: &str,
    ) -> Result<LocalWsTunnelInfo, String> {
        let _ensure_guard = self.ensure_lock.lock().await;

        let key = TunnelKey {
            host: clean_host.to_string(),
            port,
            path: clean_path.to_string(),
            expected_pin: full_verified_fp.to_string(),
        };

        let next_seq = self.use_seq.fetch_add(1, Ordering::Relaxed);
        if let Ok(mut guard) = self.tunnels.lock() {
            if let Some(existing) = guard.get_mut(&key) {
                existing.last_used_seq = next_seq;
                return Ok(LocalWsTunnelInfo {
                    local_port: existing.local_port,
                    local_ws_url: format!("ws://127.0.0.1:{}{}", existing.local_port, clean_path),
                    short_fingerprint: fingerprint::format_short(&existing.verified_fingerprint),
                    verified_fingerprint: existing.verified_fingerprint.clone(),
                });
            }
        }

        let listener = TcpListener::bind(("127.0.0.1", 0))
            .await
            .map_err(|e| format!("绑定本地回环桥接端口失败: {e}"))?;
        let local_port = listener
            .local_addr()
            .map_err(|e| format!("读取本地桥接端口失败: {e}"))?
            .port();

        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let target_host = clean_host.to_string();
        let pin_for_task = full_verified_fp.to_string();

        tokio::spawn(async move {
            loop {
                tokio::select! {
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    accepted = listener.accept() => {
                        let Ok((local_tcp, _peer)) = accepted else {
                            tokio::select! {
                                _ = shutdown_rx.changed() => break,
                                _ = tokio::time::sleep(ACCEPT_ERROR_BACKOFF) => continue,
                            }
                        };
                        let _ = local_tcp.set_nodelay(true);
                        let h = target_host.clone();
                        let pin = pin_for_task.clone();
                        let mut relay_shutdown = shutdown_rx.clone();
                        tokio::spawn(async move {
                            tokio::select! {
                                _ = wait_for_shutdown(&mut relay_shutdown) => {}
                                _ = relay_single_ws_connection(local_tcp, &h, port, &pin) => {}
                            }
                        });
                    }
                }
            }
        });

        if let Ok(mut guard) = self.tunnels.lock() {
            // Evict any superseded tunnel for the same host:port:path with an older cert pin.
            let superseded_keys: Vec<TunnelKey> = guard
                .keys()
                .filter(|k| {
                    k.host == key.host
                        && k.port == key.port
                        && k.path == key.path
                        && k.expected_pin != key.expected_pin
                })
                .cloned()
                .collect();
            for stale_key in superseded_keys {
                if let Some(old) = guard.remove(&stale_key) {
                    let _ = old.shutdown_tx.send(true);
                }
            }

            // Enforce bounded LRU tunnel cap so long tray lifetimes never leak listeners/tasks.
            while guard.len() >= self.max_tunnels {
                let oldest_key = guard
                    .iter()
                    .min_by_key(|(_, v)| v.last_used_seq)
                    .map(|(k, _)| k.clone());
                let Some(evict_key) = oldest_key else {
                    break;
                };
                if let Some(evicted) = guard.remove(&evict_key) {
                    let _ = evicted.shutdown_tx.send(true);
                }
            }

            guard.insert(
                key,
                ActiveTunnel {
                    local_port,
                    verified_fingerprint: full_verified_fp.to_string(),
                    shutdown_tx,
                    last_used_seq: next_seq,
                },
            );
        }

        Ok(LocalWsTunnelInfo {
            local_port,
            local_ws_url: format!("ws://127.0.0.1:{}{}", local_port, clean_path),
            short_fingerprint: fingerprint::format_short(full_verified_fp),
            verified_fingerprint: full_verified_fp.to_string(),
        })
    }

    pub fn close_tunnel(&self, host: &str, port: u16) -> usize {
        let clean_host = host.trim();
        let Ok(mut guard) = self.tunnels.lock() else {
            return 0;
        };
        let to_remove: Vec<TunnelKey> = guard
            .keys()
            .filter(|k| k.host == clean_host && k.port == port)
            .cloned()
            .collect();
        let count = to_remove.len();
        for k in to_remove {
            if let Some(tunnel) = guard.remove(&k) {
                let _ = tunnel.shutdown_tx.send(true);
            }
        }
        count
    }

    pub fn close_identity(&self, verified_fingerprint: &str) -> usize {
        let fp = fingerprint::normalize(verified_fingerprint);
        if fp.len() != fingerprint::FULL_SHA256_HEX_LENGTH { return 0; }
        let Ok(mut guard) = self.tunnels.lock() else { return 0; };
        let keys: Vec<TunnelKey> = guard.iter()
            .filter(|(_, tunnel)| tunnel.verified_fingerprint == fp)
            .map(|(key, _)| key.clone()).collect();
        let count = keys.len();
        for key in keys {
            if let Some(tunnel) = guard.remove(&key) {
                let _ = tunnel.shutdown_tx.send(true);
            }
        }
        count
    }

    pub fn active_tunnel_count(&self) -> usize {
        self.tunnels.lock().map(|g| g.len()).unwrap_or(0)
    }

    pub fn shutdown_all(&self) {
        if let Ok(mut guard) = self.tunnels.lock() {
            for (_, tunnel) in guard.drain() {
                let _ = tunnel.shutdown_tx.send(true);
            }
        }
    }
}

fn normalize_ws_path(path: &str) -> String {
    let trimmed = path.trim();
    if trimmed.starts_with('/') {
        trimmed.to_string()
    } else {
        format!("/{trimmed}")
    }
}

async fn wait_for_shutdown(rx: &mut watch::Receiver<bool>) {
    if *rx.borrow() {
        return;
    }
    while rx.changed().await.is_ok() {
        if *rx.borrow() {
            return;
        }
    }
}

async fn relay_single_ws_connection(
    mut local_tcp: TcpStream,
    host: &str,
    port: u16,
    expected_pin: &str,
) -> Result<(), String> {
    let _ = local_tcp.set_nodelay(true);
    let addr = format_host_port(host, port);
    let server_name = parse_server_name(host)?;
    let verified_slot = Arc::new(Mutex::new(None));
    let verifier = Arc::new(OpalCertVerifier::new(
        CertVerifyPolicy::RequirePin(expected_pin.to_string()),
        verified_slot,
    ));
    let tls_cfg = build_client_config(verifier)?;

    let remote_tcp = tokio::time::timeout(CONNECT_TIMEOUT, TcpStream::connect(&addr))
        .await
        .map_err(|_| format!("连接远端 {addr} 超时"))?
        .map_err(|e| format!("连接远端 {addr} 失败: {e}"))?;
    let _ = remote_tcp.set_nodelay(true);

    let mut tls_stream = tokio::time::timeout(
        CONNECT_TIMEOUT,
        TlsConnector::from(tls_cfg).connect(server_name, remote_tcp),
    )
    .await
    .map_err(|_| "远端 TLS 握手超时".to_string())?
    .map_err(|e| format!("远端 TLS 握手失败: {e}"))?;

    // Zero-parse byte-stream splice: Android WebSocketHttpHandler directly serves WebView2's
    // HTTP/1.1 Upgrade and RFC 6455 frames inside the pinned TLS tunnel.
    let _ = tokio::io::copy_bidirectional(&mut local_tcp, &mut tls_stream).await;
    let _ = tls_stream.shutdown().await;
    let _ = local_tcp.shutdown().await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn deduplicates_concurrent_tunnels_evicts_lru_and_closes_listeners_on_shutdown() {
        let reg = Arc::new(TlsBridgeRegistry::with_capacity(2));
        let pin_a = "a".repeat(64);
        let pin_b = "b".repeat(64);
        let pin_c = "c".repeat(64);

        // Concurrent ensure calls for the same key must deduplicate to the exact same port.
        let (r1, r2) = tokio::join!(
            reg.ensure_verified_tunnel("192.168.1.10", 19878, "/ws", &pin_a),
            reg.ensure_verified_tunnel("192.168.1.10", 19878, "/ws", &pin_a)
        );
        let t1 = r1.expect("tunnel 1");
        let t2 = r2.expect("tunnel 2");
        assert_eq!(t1.local_port, t2.local_port);
        assert_eq!(reg.active_tunnel_count(), 1);

        // Changing cert pin on same host:port evicts old listener rather than leaking.
        let t_replaced = reg
            .ensure_verified_tunnel("192.168.1.10", 19878, "/ws", &pin_b)
            .await
            .expect("replaced tunnel");
        assert_ne!(t_replaced.local_port, t1.local_port);
        assert_eq!(reg.active_tunnel_count(), 1);

        // LRU cap (2) evicts oldest tunnel when adding a 3rd distinct host.
        let t_host2 = reg
            .ensure_verified_tunnel("192.168.1.11", 19878, "/ws", &pin_a)
            .await
            .expect("host 2");
        let _t_host3 = reg
            .ensure_verified_tunnel("192.168.1.12", 19878, "/ws", &pin_c)
            .await
            .expect("host 3");
        assert_eq!(reg.active_tunnel_count(), 2);

        // Explicit close_tunnel removes matching host:port.
        assert_eq!(reg.close_tunnel("192.168.1.11", 19878), 1);
        assert_eq!(reg.active_tunnel_count(), 1);
        let _ = t_host2;

        // Shutdown clears all listeners cleanly.
        reg.shutdown_all();
        assert_eq!(reg.active_tunnel_count(), 0);
    }
}
