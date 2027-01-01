//! Session registry: a single desktop slot.
//!
//! Mirrors the daemon's `RemoteSessionRegistry` client-side semantics for
//! the desktop role: a single slot; creating a new desktop session
//! disconnects (replaces) the previous one (`registerSession`).

use std::marker::PhantomData;
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use opal_contract::{ControlCommand, FrameTransport, SessionEvent};
use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver, UnboundedSender};

use crate::config::{SessionDeps, SessionParams, SessionRole, SessionTuning};
use crate::connector::TransportConnector;
use crate::error::SessionError;
use crate::handle::{SessionHandle, SessionState};
use crate::session_log;
use crate::spawn::spawn_session_with_global;

/// Lock a std mutex, recovering from poisoning.
fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// One event from the managed session, tagged with the session it came from.
///
/// The frozen [`SessionEvent`] carries no session identifier; the manager
/// wraps every event in this envelope so the merged stream stays
/// attributable.
#[derive(Debug, Clone)]
pub struct SessionEnvelope {
    /// Id of the session that emitted [`SessionEnvelope::event`].
    pub session_id: u64,
    /// App package (always `None` for the desktop-only client).
    pub app_package: Option<String>,
    /// The session event.
    pub event: SessionEvent,
}

/// Snapshot of one managed session.
#[derive(Debug, Clone)]
pub struct SessionInfo {
    /// Session id.
    pub id: u64,
    /// Requested role.
    pub role: SessionRole,
    /// Current lifecycle state.
    pub state: SessionState,
}

/// Desktop session multiplexer for one transport type.
///
/// The session uses the same `FrameTransport` implementation (in practice
/// `OpalcastTransport`; tests inject mocks). Not `Clone`.
pub struct SessionManager<T: FrameTransport> {
    tuning: SessionTuning,
    global_tx: UnboundedSender<SessionEnvelope>,
    global_rx: Mutex<Option<UnboundedReceiver<SessionEnvelope>>>,
    desktop: Mutex<Option<SessionHandle>>,
    _transport: PhantomData<fn() -> T>,
}

impl<T: FrameTransport> Default for SessionManager<T> {
    fn default() -> Self {
        Self::new()
    }
}

impl<T: FrameTransport> SessionManager<T> {
    /// Creates a manager with the default [`SessionTuning`].
    pub fn new() -> Self {
        Self::with_tuning(SessionTuning::default())
    }

    /// Creates a manager with custom tuning applied to every session.
    pub fn with_tuning(tuning: SessionTuning) -> Self {
        let (global_tx, global_rx) = unbounded_channel();
        Self {
            tuning,
            global_tx,
            global_rx: Mutex::new(Some(global_rx)),
            desktop: Mutex::new(None),
            _transport: PhantomData,
        }
    }

    /// Tuning applied to sessions created after this call is ignored; the
    /// manager's tuning snapshot at creation time is used.
    pub fn tuning(&self) -> &SessionTuning {
        &self.tuning
    }

    /// Starts the desktop session. Replaces (disconnects) any previous
    /// desktop session, mirroring the daemon's single desktop slot.
    pub fn create_desktop(
        &self,
        params: SessionParams,
        connector: Arc<dyn TransportConnector<T>>,
        deps: SessionDeps,
    ) -> Result<SessionHandle, SessionError> {
        let mut slot = lock(&self.desktop);
        if let Some(existing) = slot.as_ref() {
            session_log!("INFO manager replacing desktop session {}", existing.id);
            let _ = existing.command(ControlCommand::Disconnect);
        }
        let handle = spawn_session_with_global(
            params,
            connector,
            deps,
            self.tuning.clone(),
            Some(self.global_tx.clone()),
        )?;
        *slot = Some(handle.clone());
        Ok(handle)
    }

    /// The live desktop session (closed entries pruned).
    pub fn list(&self) -> Vec<SessionInfo> {
        let mut infos = Vec::new();
        {
            let mut slot = lock(&self.desktop);
            if let Some(handle) = slot.as_ref() {
                if handle.state() == SessionState::Closed && !handle.is_running() {
                    *slot = None;
                }
            }
        }
        if let Some(handle) = lock(&self.desktop).as_ref() {
            infos.push(SessionInfo {
                id: handle.id,
                role: handle.role.clone(),
                state: handle.state(),
            });
        }
        infos
    }

    /// Handle for the session id (the desktop slot).
    pub fn get(&self, id: u64) -> Option<SessionHandle> {
        let slot = lock(&self.desktop);
        if let Some(handle) = slot.as_ref() {
            if handle.id == id {
                return Some(handle.clone());
            }
        }
        None
    }

    /// Current desktop session (if any).
    pub fn desktop_session(&self) -> Option<SessionHandle> {
        lock(&self.desktop).clone()
    }

    /// Disconnects the session with `id`; returns whether it was found.
    pub fn close(&self, id: u64) -> bool {
        let mut slot = lock(&self.desktop);
        if let Some(handle) = slot.as_ref() {
            if handle.id == id {
                let _ = handle.command(ControlCommand::Disconnect);
                *slot = None;
                return true;
            }
        }
        false
    }

    /// Disconnects every managed session (leaves the manager reusable).
    pub fn close_all(&self) {
        if let Some(handle) = lock(&self.desktop).take() {
            let _ = handle.command(ControlCommand::Disconnect);
        }
    }

    /// Takes the merged global event stream (single consumer; returns `None`
    /// when already taken).
    pub fn take_global_events(&self) -> Option<UnboundedReceiver<SessionEnvelope>> {
        lock(&self.global_rx).take()
    }
}
