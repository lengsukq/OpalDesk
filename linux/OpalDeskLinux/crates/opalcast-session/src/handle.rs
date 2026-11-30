//! Public session handle shared between the front-end and the worker thread.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::{Duration, Instant};

use opal_contract::{ControlCommand, LatencyReport, SessionEvent};
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender};

use crate::config::SessionRole;
use crate::error::SessionError;
use crate::slots::LatencyBook;

/// Lock a std mutex, recovering from poisoning.
fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Session lifecycle state as observed by the front-end.
#[derive(Debug, Clone, PartialEq)]
pub enum SessionState {
    /// Connecting or waiting for AUTH_RESULT (also covers reconnect
    /// handshake attempts after the backoff sleep elapsed).
    Connecting,
    /// Authenticated and streaming.
    Active,
    /// AUTH has been silent past `pairing_notice_after`: the phone is very
    /// likely showing its approval dialog; the connection stays open and
    /// keeps waiting until `auth_wait_timeout`.
    PairingRequired,
    /// The connection was lost; sleeping for the exponential backoff before
    /// reconnect attempt `attempt` (1-based).
    Reconnecting {
        /// 1-based number of the upcoming reconnect attempt.
        attempt: u32,
    },
    /// Terminal: closed by the client, rejected by the daemon, or the
    /// reconnect budget (`max_reconnects`) was exhausted.
    Closed,
}

/// State, auth-token and liveness bits shared between the worker thread and
/// every [`SessionHandle`] clone.
#[derive(Debug)]
pub(crate) struct HandleShared {
    state: Mutex<SessionState>,
    auth_token: Mutex<String>,
    running: AtomicBool,
    latency: Arc<LatencyBook>,
}

impl HandleShared {
    pub(crate) fn new(auth_token: String, latency: Arc<LatencyBook>) -> Self {
        Self {
            state: Mutex::new(SessionState::Connecting),
            auth_token: Mutex::new(auth_token),
            running: AtomicBool::new(true),
            latency,
        }
    }

    pub(crate) fn set_state(&self, state: SessionState) {
        *lock(&self.state) = state;
    }

    pub(crate) fn state(&self) -> SessionState {
        lock(&self.state).clone()
    }

    pub(crate) fn auth_token(&self) -> String {
        lock(&self.auth_token).clone()
    }

    pub(crate) fn set_auth_token(&self, token: String) {
        *lock(&self.auth_token) = token;
    }

    pub(crate) fn is_running(&self) -> bool {
        self.running.load(Ordering::SeqCst)
    }

    pub(crate) fn mark_finished(&self) {
        self.running.store(false, Ordering::SeqCst);
    }
}

/// Everything a [`SessionHandle`] clone shares.
struct HandleInner {
    cmd_tx: UnboundedSender<ControlCommand>,
    events_rx: Mutex<Option<UnboundedReceiver<SessionEvent>>>,
    shared: Arc<HandleShared>,
}

/// Front-end handle to one running session.
///
/// Cheap to clone ([`SessionHandle::command`] and the state/auth accessors
/// work from any clone); [`SessionHandle::events`] hands out the single
/// event receiver exactly once.
#[derive(Clone)]
pub struct SessionHandle {
    /// Session id (unique per process).
    pub id: u64,
    /// Role requested at creation time.
    pub role: SessionRole,
    inner: Arc<HandleInner>,
}

impl std::fmt::Debug for SessionHandle {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionHandle")
            .field("id", &self.id)
            .field("role", &self.role)
            .field("state", &self.state())
            .field("running", &self.is_running())
            .finish()
    }
}

impl SessionHandle {
    pub(crate) fn new(
        id: u64,
        role: SessionRole,
        cmd_tx: UnboundedSender<ControlCommand>,
        events_rx: UnboundedReceiver<SessionEvent>,
        shared: Arc<HandleShared>,
    ) -> Self {
        Self {
            id,
            role,
            inner: Arc::new(HandleInner {
                cmd_tx,
                events_rx: Mutex::new(Some(events_rx)),
                shared,
            }),
        }
    }

    /// Takes the session event receiver. Returns `None` when it was already
    /// taken (the stream is single-consumer; use the manager's global event
    /// stream for a merged view of several sessions).
    pub fn events(&self) -> Option<UnboundedReceiver<SessionEvent>> {
        lock(&self.inner.events_rx).take()
    }

    /// Queues one [`ControlCommand`] for the worker's command pump.
    ///
    /// Commands issued while the session is not connected are dropped by the
    /// worker with a log line (the front-end re-issues RESIZE_CONFIG on the
    /// next shell resize event anyway). Fails after the session terminated.
    pub fn command(&self, cmd: ControlCommand) -> Result<(), SessionError> {
        self.inner
            .cmd_tx
            .send(cmd)
            .map_err(|_| SessionError::SessionClosed)
    }

    /// Current lifecycle state snapshot.
    pub fn state(&self) -> SessionState {
        self.inner.shared.state()
    }

    /// Latest auth token received from the device (refreshed after every
    /// successful AUTH; empty before the first pairing). Persist it to skip
    /// future pairing prompts.
    pub fn auth_token(&self) -> String {
        self.inner.shared.auth_token()
    }

    /// Overrides the auth token used by the next HELLO (e.g. after loading a
    /// persisted token).
    pub fn set_auth_token(&self, token: impl Into<String>) {
        self.inner.shared.set_auth_token(token.into());
    }

    /// Last [`SessionEvent::Latency`] payload built by the PING loop.
    pub fn last_latency(&self) -> Option<LatencyReport> {
        self.inner.shared.latency.last_report()
    }

    /// Whether the worker thread is still alive.
    pub fn is_running(&self) -> bool {
        self.inner.shared.is_running()
    }

    /// Polls until the worker finished or `timeout` elapsed.
    pub fn wait_closed(&self, timeout: Duration) -> bool {
        let deadline = Instant::now() + timeout;
        while self.is_running() {
            if Instant::now() >= deadline {
                return false;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        true
    }
}
