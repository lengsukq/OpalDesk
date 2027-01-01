//! Subcommand implementations: `list-apps` and `latency-report` (headless),
//! plus the printing helpers they share with the CLI layer. The interactive
//! `connect` lives in [`crate::frontend`].

use std::sync::atomic::AtomicBool;
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use opal_contract::{AppEntry, ControlCommand, LatencyReport};
use opalcast_session::SessionDeps;
use opalcast_session::SessionTuning;

use crate::error::AppError;
use crate::latency::{LatencyCollector, LatencySummary};
use crate::opal_log;
use crate::session_runner::{spawn_event_loop, EventHooks, SessionStartOptions};

/// No-op presenter for headless commands (frames decode, then drop).
fn headless_deps() -> SessionDeps {
    SessionDeps {
        presenter: Arc::new(|_| {}),
        decoder_factory: None,
        audio_sink_factory: None,
    }
}

/// Runs `list-apps`: connects, requests the launcher catalog on the first
/// `Connected` event, waits for `SessionEvent::AppList` and returns it.
pub fn run_list_apps(
    opts: SessionStartOptions,
    tuning: SessionTuning,
    timeout: Duration,
) -> Result<Vec<AppEntry>, AppError> {
    let started = crate::session_runner::start_session(opts.clone(), tuning, headless_deps())?;
    let manager = Arc::clone(&started.manager);

    let (app_tx, app_rx) = mpsc::channel::<Vec<AppEntry>>();
    let hooks = EventHooks {
        host: opts.token_key.clone(),
        quit: Arc::new(AtomicBool::new(false)),
        exit_reason: Arc::new(Mutex::new(String::new())),
        app_list_tx: Some(app_tx),
        // The catalog request rides the first (re)connect.
        send_on_connected: vec![ControlCommand::ListApps],
        ..EventHooks::default()
    };
    spawn_event_loop(started, hooks);

    let deadline = Instant::now() + timeout;
    let entries = loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            break Err(AppError::Timeout(format!(
                "no APP_LIST within {}s (is the device unlocked and casting enabled?)",
                timeout.as_secs()
            )));
        }
        match app_rx.recv_timeout(remaining) {
            Ok(entries) => break Ok(entries),
            Err(mpsc::RecvTimeoutError::Timeout) => continue,
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                break Err(AppError::Timeout(
                    "session ended before APP_LIST arrived".into(),
                ));
            }
        }
    };

    manager.close_all();
    entries
}

/// Runs `latency-report`: connects for `duration`, collects
/// `SessionEvent::Latency` reports and returns the percentile summary.
pub fn run_latency_report(
    opts: SessionStartOptions,
    tuning: SessionTuning,
    duration: Duration,
) -> Result<LatencySummary, AppError> {
    let started = crate::session_runner::start_session(opts.clone(), tuning, headless_deps())?;
    let manager = Arc::clone(&started.manager);
    let handle = started.handle.clone();

    let (latency_tx, latency_rx) = mpsc::channel::<LatencyReport>();
    let exit_reason = Arc::new(Mutex::new(String::new()));
    let quit = Arc::new(AtomicBool::new(false));
    let hooks = EventHooks {
        host: opts.token_key.clone(),
        latency_tx: Some(latency_tx),
        quit: Arc::clone(&quit),
        exit_reason: Arc::clone(&exit_reason),
        ..EventHooks::default()
    };
    spawn_event_loop(started, hooks);

    let mut collector = LatencyCollector::default();
    let deadline = Instant::now() + duration;
    while !quit.load(std::sync::atomic::Ordering::SeqCst) {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            break;
        }
        match latency_rx.recv_timeout(remaining) {
            Ok(report) => collector.push(&report),
            Err(mpsc::RecvTimeoutError::Timeout) => break,
            Err(mpsc::RecvTimeoutError::Disconnected) => break,
        }
    }
    manager.close_all();
    let _ = handle.wait_closed(Duration::from_secs(2));

    if collector.is_empty() {
        let reason = exit_reason
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .clone();
        return Err(AppError::Timeout(format!(
            "no latency samples collected: {reason}"
        )));
    }
    Ok(collector.summarize())
}

/// Prints the launcher catalog as an aligned table.
pub fn print_app_list(entries: &[AppEntry]) {
    let header = format!(
        "{:<40} {:<24} {:<8} {:<6} {}",
        "PACKAGE", "LABEL", "RUNNING", "USER", "PROFILE"
    );
    println!("{header}");
    for entry in entries {
        println!(
            "{:<40} {:<24} {:<8} {:<6} {}",
            truncate(&entry.pkg, 40),
            truncate(&entry.label, 24),
            if entry.running_on_ext { "yes" } else { "no" },
            entry.user_id,
            entry.profile_type
        );
    }
    println!("{} application(s)", entries.len());
}

/// Prints the latency percentile summary.
pub fn print_latency_summary(summary: &LatencySummary) {
    println!("OpalDesk latency report ({} samples)", summary.samples);
    println!(
        "{:<12} {:>10} {:>10} {:>10} {:>10} {:>10} {:>10}",
        "metric", "p50", "p90", "p99", "mean", "min", "max"
    );
    let row = |name: &str, p: &crate::latency::Percentiles| {
        println!(
            "{:<12} {:>10.1} {:>10.1} {:>10.1} {:>10.1} {:>10.1} {:>10.1}",
            name, p.p50, p.p90, p.p99, p.mean, p.min, p.max
        );
    };
    row("rtt_ms", &summary.rtt);
    row("net_age_ms", &summary.net_age);
    row("decode_ms", &summary.decode);
    row("commit_ms", &summary.commit);
    row("fps", &summary.fps);
}

fn truncate(value: &str, max: usize) -> String {
    if value.chars().count() <= max {
        value.to_string()
    } else {
        let mut out: String = value.chars().take(max.saturating_sub(1)).collect();
        out.push('…');
        out
    }
}

/// Logs the effective session bootstrap for diagnostics.
pub fn log_session_start(opts: &SessionStartOptions) {
    opal_log!(
        "APP",
        "connecting to {}:{} role={} udp={} client_id={}",
        opts.host,
        opts.port,
        opts.role.wire_role(),
        opts.enable_udp,
        opts.client_id
    );
}
