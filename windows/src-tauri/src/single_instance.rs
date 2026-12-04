use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader as TokioBufReader};
use tokio::sync::watch;

const CONNECT_TIMEOUT: Duration = Duration::from_millis(450);
const IO_TIMEOUT: Duration = Duration::from_millis(600);
const MAX_FORWARD_MESSAGE_BYTES: usize = 16 * 1024;
const SECONDARY_RETRY_COUNT: usize = 8;
const SECONDARY_RETRY_DELAY: Duration = Duration::from_millis(80);
const ACK_LINE: &str = "OPALDESK_OK\n";

#[derive(Debug, Clone, Serialize, Deserialize)]
struct InstanceEndpoint {
    pid: u32,
    port: u16,
    token: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct ForwardRequest {
    token: String,
    args: Vec<String>,
}

#[cfg(target_os = "windows")]
struct OsInstanceMutex {
    handle: *mut std::ffi::c_void,
}

#[cfg(target_os = "windows")]
unsafe impl Send for OsInstanceMutex {}

#[cfg(target_os = "windows")]
unsafe impl Sync for OsInstanceMutex {}

#[cfg(target_os = "windows")]
impl Drop for OsInstanceMutex {
    fn drop(&mut self) {
        if !self.handle.is_null() {
            #[link(name = "kernel32")]
            extern "system" {
                fn CloseHandle(h_object: *mut std::ffi::c_void) -> i32;
            }
            unsafe {
                let _ = CloseHandle(self.handle);
            }
            self.handle = std::ptr::null_mut();
        }
    }
}

#[cfg(target_os = "windows")]
fn try_acquire_windows_mutex(name: &str) -> (Option<OsInstanceMutex>, bool) {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;

    #[link(name = "kernel32")]
    extern "system" {
        fn CreateMutexW(
            lp_mutex_attributes: *mut std::ffi::c_void,
            b_initial_owner: i32,
            lp_name: *const u16,
        ) -> *mut std::ffi::c_void;
        fn GetLastError() -> u32;
    }

    const ERROR_ALREADY_EXISTS: u32 = 183;
    let wide: Vec<u16> = OsStr::new(name)
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();
    let handle = unsafe { CreateMutexW(std::ptr::null_mut(), 0, wide.as_ptr()) };
    if handle.is_null() {
        return (None, false);
    }
    let already_exists = unsafe { GetLastError() } == ERROR_ALREADY_EXISTS;
    (Some(OsInstanceMutex { handle }), already_exists)
}

pub enum SingleInstanceAcquisition {
    Primary(PrimaryInstanceGuard),
    SecondaryForwarded,
}

pub struct PrimaryInstanceGuard {
    listener: Option<TcpListener>,
    state_path: PathBuf,
    pid: u32,
    token: String,
    #[cfg(target_os = "windows")]
    _os_mutex: Option<OsInstanceMutex>,
}

pub struct SingleInstanceHandle {
    shutdown_tx: watch::Sender<bool>,
    state_path: PathBuf,
    pid: u32,
    #[cfg(target_os = "windows")]
    _os_mutex: Option<OsInstanceMutex>,
}

impl SingleInstanceHandle {
    pub fn shutdown(&self) {
        let _ = self.shutdown_tx.send(true);
        cleanup_endpoint_file(&self.state_path, self.pid);
    }
}

impl Drop for SingleInstanceHandle {
    fn drop(&mut self) {
        let _ = self.shutdown_tx.send(true);
        cleanup_endpoint_file(&self.state_path, self.pid);
    }
}

impl Drop for PrimaryInstanceGuard {
    fn drop(&mut self) {
        if self.listener.is_some() {
            cleanup_endpoint_file(&self.state_path, self.pid);
        }
    }
}

pub fn default_instance_state_path() -> PathBuf {
    #[cfg(target_os = "windows")]
    {
        if let Ok(local_app_data) = std::env::var("LOCALAPPDATA") {
            let trimmed = local_app_data.trim();
            if !trimmed.is_empty() {
                return PathBuf::from(trimmed)
                    .join("OpalDesk")
                    .join("single-instance.json");
            }
        }
    }
    std::env::temp_dir().join("OpalDesk").join("single-instance.json")
}

/// Acquires primary instance ownership or forwards `cli_args` to the already-running primary.
pub fn acquire_or_forward(state_path: PathBuf, cli_args: &[String]) -> SingleInstanceAcquisition {
    #[cfg(target_os = "windows")]
    let (os_mutex, already_exists) = {
        let hash = short_path_hash(&state_path);
        try_acquire_windows_mutex(&format!("Local\\OpalDeskSingleInstance_{hash}"))
    };
    #[cfg(not(target_os = "windows"))]
    let already_exists = false;

    if try_forward_to_existing(&state_path, cli_args) {
        return SingleInstanceAcquisition::SecondaryForwarded;
    }

    if already_exists {
        for _ in 0..SECONDARY_RETRY_COUNT {
            std::thread::sleep(SECONDARY_RETRY_DELAY);
            if try_forward_to_existing(&state_path, cli_args) {
                return SingleInstanceAcquisition::SecondaryForwarded;
            }
        }
    }

    let listener = match TcpListener::bind(SocketAddr::from((Ipv4Addr::LOCALHOST, 0))) {
        Ok(l) => l,
        Err(_) => {
            return SingleInstanceAcquisition::Primary(PrimaryInstanceGuard {
                listener: None,
                state_path,
                pid: std::process::id(),
                token: String::new(),
                #[cfg(target_os = "windows")]
                _os_mutex: os_mutex,
            });
        }
    };
    let port = listener.local_addr().map(|a| a.port()).unwrap_or(0);
    let pid = std::process::id();
    let token = generate_instance_token(pid, port);

    if port > 0 {
        let _ = write_endpoint_file(
            &state_path,
            &InstanceEndpoint {
                pid,
                port,
                token: token.clone(),
            },
        );
    }

    SingleInstanceAcquisition::Primary(PrimaryInstanceGuard {
        listener: Some(listener),
        state_path,
        pid,
        token,
        #[cfg(target_os = "windows")]
        _os_mutex: os_mutex,
    })
}

impl PrimaryInstanceGuard {
    /// Starts the async loopback listener on the active Tokio runtime.
    pub fn start_listener<F>(mut self, on_secondary_args: F) -> SingleInstanceHandle
    where
        F: Fn(Vec<String>) + Send + Sync + 'static,
    {
        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let state_path = self.state_path.clone();
        let pid = self.pid;
        let token = self.token.clone();
        #[cfg(target_os = "windows")]
        let os_mutex = self._os_mutex.take();

        if let Some(std_listener) = self.listener.take() {
            if std_listener.set_nonblocking(true).is_ok() {
                if let Ok(listener) = tokio::net::TcpListener::from_std(std_listener) {
                    let callback = Arc::new(on_secondary_args);
                    tokio::spawn(async move {
                        loop {
                            tokio::select! {
                                changed = shutdown_rx.changed() => {
                                    if changed.is_err() || *shutdown_rx.borrow() {
                                        break;
                                    }
                                }
                                accepted = listener.accept() => {
                                    let Ok((stream, _peer)) = accepted else {
                                        tokio::select! {
                                            _ = shutdown_rx.changed() => break,
                                            _ = tokio::time::sleep(Duration::from_millis(100)) => continue,
                                        }
                                    };
                                    let expected_token = token.clone();
                                    let cb = Arc::clone(&callback);
                                    tokio::spawn(async move {
                                        let _ = handle_secondary_connection(stream, &expected_token, cb).await;
                                    });
                                }
                            }
                        }
                    });
                }
            }
        }

        SingleInstanceHandle {
            shutdown_tx,
            state_path,
            pid,
            #[cfg(target_os = "windows")]
            _os_mutex: os_mutex,
        }
    }
}

async fn handle_secondary_connection<F>(
    stream: tokio::net::TcpStream,
    expected_token: &str,
    callback: Arc<F>,
) -> Result<(), ()>
where
    F: Fn(Vec<String>) + Send + Sync + 'static,
{
    let (read_half, mut write_half) = stream.into_split();
    let mut reader = TokioBufReader::new(read_half);
    let mut line = String::new();
    let read_res = tokio::time::timeout(Duration::from_secs(2), reader.read_line(&mut line)).await;
    let Ok(Ok(n)) = read_res else {
        return Err(());
    };
    if n == 0 || line.len() > MAX_FORWARD_MESSAGE_BYTES {
        return Err(());
    }
    let req: ForwardRequest = serde_json::from_str(line.trim()).map_err(|_| ())?;
    if expected_token.is_empty() || !constant_time_eq(req.token.as_bytes(), expected_token.as_bytes())
    {
        return Err(());
    }

    let _ = tokio::time::timeout(Duration::from_secs(1), write_half.write_all(ACK_LINE.as_bytes()))
        .await;
    let _ = write_half.shutdown().await;
    callback(req.args);
    Ok(())
}

fn try_forward_to_existing(state_path: &Path, cli_args: &[String]) -> bool {
    let Ok(raw) = fs::read_to_string(state_path) else {
        return false;
    };
    let Ok(ep) = serde_json::from_str::<InstanceEndpoint>(&raw) else {
        return false;
    };
    if ep.port == 0 || ep.token.is_empty() {
        return false;
    }

    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, ep.port));
    let Ok(mut stream) = TcpStream::connect_timeout(&addr, CONNECT_TIMEOUT) else {
        return false;
    };
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));

    let payload = match serde_json::to_string(&ForwardRequest {
        token: ep.token,
        args: cli_args.to_vec(),
    }) {
        Ok(json) => format!("{json}\n"),
        Err(_) => return false,
    };
    if stream.write_all(payload.as_bytes()).is_err() || stream.flush().is_err() {
        return false;
    }

    let mut reader = BufReader::new(stream);
    let mut reply = String::new();
    match reader.read_line(&mut reply) {
        Ok(_) => reply == ACK_LINE,
        Err(_) => false,
    }
}

fn write_endpoint_file(path: &Path, ep: &InstanceEndpoint) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("create single-instance dir: {e}"))?;
    }
    let body = serde_json::to_string(ep).map_err(|e| format!("serialize endpoint: {e}"))?;
    let tmp = path.with_extension(format!("json.{}.tmp", ep.pid));
    fs::write(&tmp, body.as_bytes()).map_err(|e| format!("write endpoint tmp: {e}"))?;
    if fs::rename(&tmp, path).is_err() {
        let copy_res = fs::copy(&tmp, path);
        let _ = fs::remove_file(&tmp);
        copy_res.map_err(|e| format!("replace endpoint file: {e}"))?;
    }
    Ok(())
}

fn cleanup_endpoint_file(path: &Path, expected_pid: u32) {
    if let Ok(raw) = fs::read_to_string(path) {
        if let Ok(ep) = serde_json::from_str::<InstanceEndpoint>(&raw) {
            if ep.pid == expected_pid {
                let _ = fs::remove_file(path);
            }
        }
    }
}

#[cfg(target_os = "windows")]
fn short_path_hash(path: &Path) -> String {
    let digest = Sha256::digest(path.to_string_lossy().as_bytes());
    let mut hex = String::with_capacity(16);
    for b in &digest[..8] {
        hex.push_str(&format!("{b:02x}"));
    }
    hex
}

fn generate_instance_token(pid: u32, port: u16) -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let mut hasher = Sha256::new();
    hasher.update(pid.to_le_bytes());
    hasher.update(port.to_le_bytes());
    hasher.update(nanos.to_le_bytes());
    let stack_marker = &nanos as *const u128 as usize;
    hasher.update(stack_marker.to_le_bytes());
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(64);
    for b in digest {
        hex.push_str(&format!("{b:02x}"));
    }
    hex
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    fn temp_endpoint_path(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        std::env::temp_dir().join(format!("opaldesk_single_inst_{tag}_{nanos}.json"))
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn forwards_deep_link_from_secondary_to_primary_and_rejects_wrong_token() {
        let state_path = temp_endpoint_path("forward");
        let primary = match acquire_or_forward(state_path.clone(), &["OpalDesk.exe".into()]) {
            SingleInstanceAcquisition::Primary(guard) => guard,
            SingleInstanceAcquisition::SecondaryForwarded => panic!("expected primary acquisition"),
        };

        let received: Arc<Mutex<Vec<Vec<String>>>> = Arc::new(Mutex::new(Vec::new()));
        let recv_clone = Arc::clone(&received);
        let handle = primary.start_listener(move |args| {
            recv_clone.lock().unwrap().push(args);
        });

        // Secondary instance forwards opaldesk:// deep link and exits cleanly
        let deep_link = "opaldesk://popout?pkg=com.tencent.mm&host=192.168.1.10&port=19878";
        let second = acquire_or_forward(
            state_path.clone(),
            &["OpalDesk.exe".into(), deep_link.into()],
        );
        assert!(matches!(second, SingleInstanceAcquisition::SecondaryForwarded));

        // Give spawned listener task a brief moment to invoke callback
        tokio::time::sleep(Duration::from_millis(60)).await;
        {
            let list = received.lock().unwrap();
            assert_eq!(list.len(), 1);
            assert_eq!(list[0], vec!["OpalDesk.exe".to_string(), deep_link.to_string()]);
        }

        // Spoofed connection with wrong auth token must be rejected
        let ep: InstanceEndpoint =
            serde_json::from_str(&fs::read_to_string(&state_path).unwrap()).unwrap();
        let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, ep.port));
        let mut spoof = TcpStream::connect_timeout(&addr, CONNECT_TIMEOUT).unwrap();
        let bad = serde_json::to_string(&ForwardRequest {
            token: "0".repeat(64),
            args: vec!["opaldesk://popout?pkg=evil".into()],
        })
        .unwrap();
        let _ = spoof.write_all(format!("{bad}\n").as_bytes());
        let mut reply = String::new();
        let _ = BufReader::new(spoof).read_line(&mut reply);
        assert_ne!(reply, ACK_LINE);
        tokio::time::sleep(Duration::from_millis(40)).await;
        assert_eq!(received.lock().unwrap().len(), 1);

        handle.shutdown();
        assert!(!state_path.exists());
    }

    #[test]
    fn recovers_cleanly_from_stale_endpoint_file() {
        let state_path = temp_endpoint_path("stale");
        write_endpoint_file(
            &state_path,
            &InstanceEndpoint {
                pid: 999_999,
                port: 1, // unreachable port
                token: "deadbeef".into(),
            },
        )
        .unwrap();

        let acquired = acquire_or_forward(state_path.clone(), &["OpalDesk.exe".into()]);
        assert!(matches!(acquired, SingleInstanceAcquisition::Primary(_)));
        drop(acquired);
        assert!(!state_path.exists());
    }
}
