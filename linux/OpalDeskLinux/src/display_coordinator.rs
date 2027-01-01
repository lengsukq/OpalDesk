//! DisplayCoordinator — the single geometry-negotiation decision point of
//! the Linux client (`docs/LINUX_DISPLAY_FIT_ROTATION_DDD.md` §4.1; the
//! desktop rows of the decision table; invariants G2/G3/G4).
//!
//! # Why this module exists
//!
//! Historically three disconnected sites sent `RESIZE_CONFIG` (session
//! runner on `Connected`, the shell pump on `Resized`, and a dormant
//! coalescer) while the initial window size came from three contradictory
//! sources (shell default 1280×720, HELLO 1920×1080, `UiShared` seed) —
//! double reconfiguration, black flashes and letterboxing on cold start.
//! This module is now the ONLY component allowed to decide and emit a
//! `ResizeConfig` command (G4); the front-end and session runner call into
//! it and never build the command themselves.
//!
//! # Layering
//!
//! - **Pure decision core** (this file, no threads/no Wayland/no session
//!   crate types in the signatures): [`StreamRequest`], [`ResizeIntent`],
//!   [`FitDecision`], [`initial_window_size`] and the `decide_*`
//!   functions. Fully table-driven testable.
//! - **Stateful coordinator** ([`DisplayCoordinator`]): the negotiation
//!   state + the resize command sink. Shared between the session event-loop
//!   thread and the shell pump thread through an internal mutex; the sink
//!   is invoked with the lock held but must only enqueue (the provided sink
//!   is a non-blocking channel push).
//!
//! # Fit decision table (desktop)
//!
//! | entry | decision |
//! |---|---|
//! | [`DisplayCoordinator::on_connected`] | 1 RESIZE with the REAL shell window size (G3), HELLO dpi |
//! | [`DisplayCoordinator::on_shell_resized`] | 1 RESIZE with the new window logical size (rate-limited) |
//! | [`DisplayCoordinator::on_window_close`] | state reset, no commands |

use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use opal_contract::ControlCommand;
use opalcast_session::{SessionHandle, SessionParams};

// ===== Value objects (pure core) =====

/// Stream geometry request sent to the daemon via `RESIZE_CONFIG`
/// (`width`, `height`, `dpi`; fps/bitrate/display_mode ride along from the
/// session params at the sink, unchanged semantics).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct StreamRequest {
    /// Stream width in pixels.
    pub width: u32,
    /// Stream height in pixels.
    pub height: u32,
    /// Density in dpi.
    pub dpi: u32,
}

impl StreamRequest {
    /// Builds a request from HELLO-shaped values.
    pub const fn new(width: u32, height: u32, dpi: u32) -> Self {
        StreamRequest { width, height, dpi }
    }
}

/// One `RESIZE_CONFIG` emission decided by the coordinator. The sink turns
/// this into the wire command (fps×100 conversion stays at the sink —
/// unchanged semantics, contract §B-2).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ResizeIntent {
    /// Stream width in pixels.
    pub width: u32,
    /// Stream height in pixels.
    pub height: u32,
    /// Density in dpi.
    pub dpi: u32,
}

/// Outcome of one coordinator decision (pure decision-table row).
///
/// Invariants asserted by tests: `resize` is `Some` at most once per
/// decision (G4: exactly one RESIZE per action), and every RESIZE-carrying
/// decision documents its IDR semantics in `idr` + `reason` — the worker
/// auto-requests an IDR right after each `RESIZE_CONFIG` (existing
/// mechanism, e2e `resize_config_followed_by_idr`), so no separate
/// `RequestIdr` command is emitted.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FitDecision {
    /// The single RESIZE to send, if any.
    pub resize: Option<ResizeIntent>,
    /// Whether this decision carries an IDR implication (true whenever a
    /// resize is emitted; informational — the worker's auto-IDR covers it).
    pub idr: bool,
    /// Stable decision id for logs and regression assertions.
    pub reason: &'static str,
}

// ===== Pure helpers =====

/// Initial window size at creation time (G2: the window must never be born
/// from a hardcoded shell default).
///
/// The desktop window opens at the HELLO stream size itself (1920×1080 —
/// identical to the HELLO request, so the first configure matches the
/// stream and no startup reconfiguration happens); a hypothetical larger
/// stream clamps to the desktop long-edge budget with the aspect preserved.
pub fn initial_window_size(stream: &StreamRequest) -> (u32, u32) {
    let budget = 1920u32;
    if stream.width.max(stream.height) <= budget {
        (stream.width.max(1), stream.height.max(1))
    } else {
        let (w, h) = (stream.width.max(1), stream.height.max(1));
        let (long, short) = if w >= h { (w, h) } else { (h, w) };
        let short_scaled = ((u64::from(short) * u64::from(budget)) / u64::from(long)).max(1) as u32;
        if w >= h {
            (budget.max(1), short_scaled)
        } else {
            (short_scaled, budget.max(1))
        }
    }
}

/// `Connected` decision (first RESIZE of a session).
///
/// G3: carries the REAL shell window size handed in by the caller — never a
/// seeded value. dpi stays the HELLO default.
pub fn decide_connected(default_dpi: u32, real_window_size: (u32, u32)) -> FitDecision {
    let (w, h) = (real_window_size.0.max(1), real_window_size.1.max(1));
    FitDecision {
        resize: Some(ResizeIntent {
            width: w,
            height: h,
            dpi: default_dpi,
        }),
        idr: true,
        reason: "connected_match_window",
    }
}

/// Window-resize decision (`ShellEvent::Resized` after debounce).
///
/// The desktop stream follows the window: one RESIZE with the new logical
/// size, density unchanged (HELLO default).
pub fn decide_shell_resized(default_dpi: u32, window_logical: (u32, u32)) -> FitDecision {
    FitDecision {
        resize: Some(ResizeIntent {
            width: window_logical.0.max(1),
            height: window_logical.1.max(1),
            dpi: default_dpi,
        }),
        idr: true,
        reason: "window_resized_match_window",
    }
}

// ===== Stateful coordinator =====

/// Sink receiving every decided `RESIZE_CONFIG` emission. The ONLY supported
/// construction is [`resize_sink_for`] (which preserves the fps×100 wire
/// semantics); tests inject recording sinks.
pub type ResizeSink = Arc<dyn Fn(ResizeIntent) + Send + Sync>;

/// Injectable monotonic clock (tests advance it to exercise the rate
/// limiter deterministically).
type NowFn = Arc<dyn Fn() -> Instant + Send + Sync>;

/// Minimum interval between window-follow RESIZE emissions (device encoder
/// reconfiguration is expensive; coalesce interactive-drag bursts). The
/// Connected emission bypasses this limit.
const RESIZE_MIN_INTERVAL: Duration = Duration::from_millis(250);

/// Internal negotiation state.
struct CoordinatorState {
    /// HELLO dpi (window-follow resizes keep it).
    default_dpi: u32,
    closed: bool,
    last_resize_sent: Option<Instant>,
    pending_resize: Option<ResizeIntent>,
}

impl CoordinatorState {
    fn new(initial_stream: StreamRequest) -> Self {
        CoordinatorState {
            default_dpi: initial_stream.dpi,
            closed: false,
            last_resize_sent: None,
            pending_resize: None,
        }
    }
}

/// Per-session geometry negotiation coordinator (G4: the sole
/// `RESIZE_CONFIG` decision point).
///
/// Shared between the session event-loop thread (`on_connected`) and the
/// shell pump thread (`on_shell_resized`, `pump_due_resizes`,
/// `on_window_close`) through an internal mutex.
pub struct DisplayCoordinator {
    state: Mutex<CoordinatorState>,
    now: NowFn,
    resize_sink: ResizeSink,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

impl DisplayCoordinator {
    /// Creates a coordinator with an explicit resize sink.
    pub fn new(initial_stream: StreamRequest, resize_sink: ResizeSink) -> Self {
        DisplayCoordinator {
            state: Mutex::new(CoordinatorState::new(initial_stream)),
            now: Arc::new(Instant::now),
            resize_sink,
        }
    }

    /// Headless coordinator (no-op sink): used by the headless subcommands
    /// (`list-apps`, `latency-report`) and as the event-loop fallback so the
    /// G4 invariant ("every RESIZE goes through the coordinator") holds
    /// even without a shell.
    pub fn headless(initial_stream: StreamRequest) -> Self {
        DisplayCoordinator::new(initial_stream, Arc::new(|_| {}))
    }

    /// Overrides the clock (tests only).
    #[cfg(test)]
    fn with_now(mut self, now: NowFn) -> Self {
        self.now = now;
        self
    }

    /// `Connected` entry: sends the first RESIZE carrying the REAL window
    /// size (G3). Never rate-limited.
    pub fn on_connected(&self, real_window_size: (u32, u32)) {
        let mut state = lock(&self.state);
        if state.closed {
            return;
        }
        let now = (self.now)();
        let decision = decide_connected(state.default_dpi, real_window_size);
        Self::apply(&mut state, &decision, now, &self.resize_sink);
    }

    /// Shell `Resized` entry (logical size after the shell's own debounce).
    /// Window-follow emissions are rate-limited to one per
    /// [`RESIZE_MIN_INTERVAL`] (newest size wins); call
    /// [`DisplayCoordinator::pump_due_resizes`] from the pump loop to flush.
    pub fn on_shell_resized(&self, logical: (u32, u32)) {
        let mut state = lock(&self.state);
        if state.closed {
            return;
        }
        let decision = decide_shell_resized(state.default_dpi, logical);
        if let Some(intent) = decision.resize {
            let now = (self.now)();
            if Self::resize_is_due(&state, now) {
                state.last_resize_sent = Some(now);
                (self.resize_sink)(intent);
            } else {
                state.pending_resize = Some(intent);
            }
        }
    }

    /// Flushes a rate-limited pending RESIZE once the interval elapsed
    /// (called every shell-pump loop iteration, mirroring the previous
    /// pending-resize machinery of the front-end).
    pub fn pump_due_resizes(&self) {
        let mut state = lock(&self.state);
        if state.closed {
            return;
        }
        let Some(intent) = state.pending_resize.take() else {
            return;
        };
        let now = (self.now)();
        if Self::resize_is_due(&state, now) {
            state.last_resize_sent = Some(now);
            (self.resize_sink)(intent);
        } else {
            state.pending_resize = Some(intent);
        }
    }

    /// Window closed: resets negotiation state so a later reuse cannot
    /// inherit stale state. No commands are emitted.
    pub fn on_window_close(&self) {
        let mut state = lock(&self.state);
        if state.closed {
            return;
        }
        state.closed = true;
        state.pending_resize = None;
    }

    /// Whether a rate-limited emission may go out at `now`.
    fn resize_is_due(state: &CoordinatorState, now: Instant) -> bool {
        match state.last_resize_sent {
            None => true,
            Some(last) => now.saturating_duration_since(last) >= RESIZE_MIN_INTERVAL,
        }
    }

    /// Applies a decision: emits the resize. Called with the state lock
    /// held; the sink must be non-blocking. The deliberate Connected
    /// emission bypasses the rate limit and refreshes its anchor at `now`.
    fn apply(
        state: &mut CoordinatorState,
        decision: &FitDecision,
        now: Instant,
        resize_sink: &ResizeSink,
    ) {
        if let Some(intent) = decision.resize {
            state.last_resize_sent = Some(now);
            resize_sink(intent);
        }
    }
}

/// Builds the standard resize sink: forwards every decided intent as a
/// `RESIZE_CONFIG` on the given session handle. The fps×100 wire conversion
/// (contract §B-2) and the bitrate/display_mode pass-through stay here so
/// no other component constructs the command (G4).
pub fn resize_sink_for(handle: SessionHandle, params: SessionParams) -> ResizeSink {
    Arc::new(move |intent: ResizeIntent| {
        let _ = handle.command(ControlCommand::ResizeConfig {
            width: intent.width,
            height: intent.height,
            dpi: intent.dpi,
            // fps×100 on the wire: 60 fps -> 6000 (unchanged semantics).
            fps: params.fps.saturating_mul(100),
            bitrate_kbps: params.bitrate_kbps,
            display_mode: params.display_mode,
            rotation: 0,
        });
    })
}

// ===== Tests =====

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    const HELLO: StreamRequest = StreamRequest::new(1920, 1080, 240);

    /// Recording sink: counts calls, records (w, h, dpi).
    struct Recorder {
        calls: Mutex<Vec<ResizeIntent>>,
        count: AtomicU64,
    }

    impl Recorder {
        fn new() -> Arc<Self> {
            Arc::new(Recorder {
                calls: Mutex::new(Vec::new()),
                count: AtomicU64::new(0),
            })
        }

        fn sink(self: &Arc<Self>) -> ResizeSink {
            let rec = Arc::clone(self);
            Arc::new(move |intent| {
                rec.count.fetch_add(1, Ordering::SeqCst);
                rec.calls
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    .push(intent);
            })
        }

        fn intents(&self) -> Vec<ResizeIntent> {
            self.calls
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                .clone()
        }

        fn len(&self) -> u64 {
            self.count.load(Ordering::SeqCst)
        }
    }

    /// Deterministic clock for rate-limit tests.
    #[derive(Clone)]
    struct FakeClock {
        current: Arc<Mutex<Instant>>,
    }

    impl FakeClock {
        fn new() -> (Self, NowFn) {
            let current = Arc::new(Mutex::new(Instant::now()));
            let now: NowFn = {
                let current = Arc::clone(&current);
                Arc::new(move || {
                    *current
                        .lock()
                        .unwrap_or_else(std::sync::PoisonError::into_inner)
                })
            };
            (FakeClock { current }, now)
        }

        fn advance(&self, by: Duration) {
            *self
                .current
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner) += by;
        }
    }

    // --- G2: initial window size ---

    #[test]
    fn initial_window_size_matches_stream_or_clamps() {
        // Desktop: HELLO size verbatim (G2: no shell default).
        assert_eq!(initial_window_size(&HELLO), (1920, 1080));
        // Oversized hypothetical stream clamps to the desktop budget.
        let big = StreamRequest::new(3840, 2160, 240);
        assert_eq!(
            initial_window_size(&big),
            (1920, 1080),
            "long edge clamped, aspect preserved"
        );
    }

    // --- G3: connected carries the REAL window size ---

    #[test]
    fn connected_uses_passed_real_size_not_seed() {
        // The HELLO seed is 1920x1080; a real 1440x900 window must win.
        let decision = decide_connected(HELLO.dpi, (1440, 900));
        assert_eq!(
            decision.resize,
            Some(ResizeIntent {
                width: 1440,
                height: 900,
                dpi: 240
            })
        );
        assert!(decision.idr, "the resize documents its IDR implication");
        assert_eq!(decision.reason, "connected_match_window");
    }

    // --- G4: exactly one RESIZE per decision, coordinator is sole emitter ---

    #[test]
    fn coordinator_emits_exactly_one_resize_per_event() {
        let rec = Recorder::new();
        let (clock, now) = FakeClock::new();
        let coord = DisplayCoordinator::new(HELLO, rec.sink()).with_now(now);
        coord.on_connected((1440, 900));
        assert_eq!(rec.len(), 1, "connected -> exactly one RESIZE");
        assert_eq!(
            rec.intents()[0],
            ResizeIntent {
                width: 1440,
                height: 900,
                dpi: 240
            }
        );
        clock.advance(Duration::from_millis(300));
        coord.on_shell_resized((1600, 900));
        assert_eq!(rec.len(), 2, "one RESIZE per (rate-limited) window event");
        assert_eq!(rec.intents()[1].width, 1600);
    }

    #[test]
    fn window_resizes_are_rate_limited_with_newest_size_wins() {
        let rec = Recorder::new();
        let (clock, now) = FakeClock::new();
        let coord = DisplayCoordinator::new(HELLO, rec.sink()).with_now(now);
        coord.on_connected((1280, 720)); // anchors the rate limit
        coord.on_shell_resized((1300, 730)); // inside the interval -> pending
        assert_eq!(rec.len(), 1, "burst coalesced");
        coord.pump_due_resizes();
        assert_eq!(rec.len(), 1, "flush before the interval keeps pending");
        clock.advance(Duration::from_millis(300));
        coord.pump_due_resizes();
        assert_eq!(rec.len(), 2);
        assert_eq!(
            rec.intents()[1],
            ResizeIntent {
                width: 1300,
                height: 730,
                dpi: 240
            },
            "the newest pending size is flushed"
        );
        // A later burst after the interval goes out immediately.
        clock.advance(Duration::from_millis(300));
        coord.on_shell_resized((1400, 800));
        assert_eq!(rec.len(), 3);
    }

    #[test]
    fn close_resets_and_blocks_further_emissions() {
        let rec = Recorder::new();
        let coord = DisplayCoordinator::new(HELLO, rec.sink());
        coord.on_window_close();
        coord.on_connected((1440, 900));
        coord.on_shell_resized((1600, 900));
        assert_eq!(rec.len(), 0, "closed coordinator must not emit");
    }

    #[test]
    fn shell_resized_decision_reason_and_dpi() {
        let decision = decide_shell_resized(240, (1600, 900));
        assert_eq!(decision.reason, "window_resized_match_window");
        assert_eq!(
            decision.resize,
            Some(ResizeIntent {
                width: 1600,
                height: 900,
                dpi: 240
            }),
            "density stays at the HELLO default"
        );
    }

    // The fps×100 wire conversion of `resize_sink_for` is exercised on the
    // real chain by the e2e tests (daemon-side RESIZE_CONFIG decode), which
    // is where the contract §B-2 semantics were pinned originally.
}
