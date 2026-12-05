//! Wayland front-end for the `connect` subcommand: shell window wiring, the
//! shell event pump, coordinator-driven resize negotiation, bridge threads
//! and process shutdown.
//!
//! One `Shell` window hosts the decoded stream (test pattern until the first
//! decoded frame arrives). The main thread pumps shell events with
//! `dispatch_blocking` (frame callbacks keep it waking at vblank rate); the
//! session events, input, clipboard and upload threads run independently and
//! communicate through the shared [`UiShared`] geometry and the session
//! command channel. Shell `Resized` events and the `Connected` session
//! event are fed to the [`DisplayCoordinator`], which is the only component
//! that decides and emits `RESIZE_CONFIG` (invariant G4).

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use opal_wayland_shell::{Shell, ShellEvent, WindowConfig, WindowHandle};
use opalcast_session::{SessionDeps, SessionManager, SessionTuning};
use opalcast_transport::OpalcastTransport;

use crate::clipboard_bridge;
use crate::config::{ClientConfig, DataDirs};
use crate::display_coordinator::{
    initial_window_size, resize_sink_for, DisplayCoordinator, StreamRequest,
};
use crate::error::AppError;
use crate::input_bridge::InputShared;
use crate::opal_log;
use crate::session_runner::{spawn_event_loop, EventHooks, SessionStartOptions, UiShared};
use crate::transfer_bridge::{self, UploadMsg};

/// Front-end behavioural flags for `connect`.
#[derive(Debug, Clone, Copy, Default)]
pub struct ConnectFlags {
    /// Log every `SessionEvent::Latency` line (`--latency-log`).
    pub latency_log: bool,
    /// Fullscreen the window right after creation (`--fullscreen`).
    pub start_fullscreen: bool,
}

/// Result of a finished `connect` run.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConnectExit {
    /// Process exit code (0 = user-initiated close / Ctrl+C, 1 = the
    /// session died on its own).
    pub code: i32,
    /// Terminal session reason.
    pub reason: String,
}

/// Runs the interactive `connect` front-end until the window closes, the
/// session terminates, or SIGINT arrives.
pub fn run_connect(
    opts: SessionStartOptions,
    tuning: SessionTuning,
    flags: ConnectFlags,
    dirs: &DataDirs,
    config: Arc<Mutex<ClientConfig>>,
) -> Result<ConnectExit, AppError> {
    let mut shell = Shell::new()?;
    let title = format!("OpalDesk — {}", opts.host);
    // G2: the initial window size comes from the coordinator's negotiation
    // rules — desktop opens at the HELLO stream size (identical to the
    // stream request, so no startup reconfiguration) — never from a
    // hardcoded shell default.
    let params = opts.build_params();
    let stream_default = StreamRequest::new(params.width, params.height, params.dpi);
    let initial_logical_size = initial_window_size(&stream_default);
    let window = shell.create_window(WindowConfig {
        title,
        initial_logical_size,
        // No test pattern: when the decode slot runs dry (a static, low-fps
        // phone screen), the pattern would alternate with the last real
        // frame and visibly flicker (observed on-device). With
        // `test_pattern: false` the shell paints its solid FALLBACK_COLOR
        // for the initial configure and, once frames have been presented,
        // keeps the last committed buffer on screen (empty commits only
        // sustain the frame-callback loop) — no flicker, by the shell's
        // own no-frame design. (WindowConfig.test_pattern is a build-time
        // flag; W exposes no runtime disable API, so a presenter-side
        // switch is not possible — gap noted in the delivery report.)
        test_pattern: false,
        ..WindowConfig::default()
    })?;
    if flags.start_fullscreen {
        window.set_fullscreen(true);
        opal_log!("SHELL", "starting fullscreen (--fullscreen)");
    }

    let deps = SessionDeps {
        presenter: {
            let window = window.clone();
            Arc::new(move |frame| {
                let _ = window.present(frame);
            })
        },
        // Default VAAPI-probing decoder (software fallback) and cpal sink.
        decoder_factory: None,
        audio_sink_factory: None,
    };

    let started = crate::session_runner::start_session(opts.clone(), tuning, deps)?;
    let primary_session = started.handle.id;
    let ui: Arc<UiShared> = started.ui.clone();

    // G4: the coordinator is the only RESIZE_CONFIG decision point. The
    // resize sink forwards decided intents to the session worker (the
    // fps×100 wire conversion stays inside `resize_sink_for`).
    let coordinator = Arc::new(DisplayCoordinator::new(
        stream_default,
        resize_sink_for(started.handle.clone(), params.clone()),
    ));

    let quit = Arc::new(AtomicBool::new(false));
    let exit_reason = Arc::new(Mutex::new(String::new()));
    let user_closed = Arc::new(AtomicBool::new(false));

    // Bridges.
    let (ime_tx, ime_rx) = mpsc::channel::<bool>();
    let (upload_tx, upload_rx) = mpsc::channel::<UploadMsg>();
    let (clipboard_tx, clipboard_rx) = mpsc::channel::<opal_contract::ClipboardPayload>();
    let sync = clipboard_bridge::new_shared_sync();

    let handle = started.handle.clone();
    let manager: Arc<SessionManager<OpalcastTransport>> = Arc::clone(&started.manager);
    transfer_bridge::spawn_upload_pump(handle.clone(), upload_rx);
    clipboard_bridge::spawn_remote_writer(handle.clone(), clipboard_rx, Arc::clone(&sync));
    clipboard_bridge::spawn_local_watcher(handle.clone(), sync);

    let input_shared = Arc::new(InputShared {
        primary: handle.clone(),
        primary_window: window.clone(),
        fullscreen: AtomicBool::new(flags.start_fullscreen),
        ui: Arc::clone(&ui),
        ime_rx: Mutex::new(ime_rx),
        upload_tx: upload_tx.clone(),
        quit: Arc::clone(&quit),
    });
    let input_connection = shell.connection().clone();
    crate::input_bridge::spawn(input_shared, &input_connection);

    let config_for_tokens = Arc::clone(&config);
    let dirs_for_tokens = dirs.clone();
    let host_for_tokens = opts.token_key.clone();
    let mut hooks = EventHooks {
        ui: None, // filled by spawn_event_loop from the StartedSession
        windows: Some(window.clone()),
        on_auth_token: Some(Arc::new(move |host, token| {
            let mut config = config_for_tokens
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            if let Err(err) = config.store_token(&dirs_for_tokens, host, token) {
                opal_log!("APP", "WARN token persistence failed: {err}");
            }
        })),
        clipboard_tx: Some(clipboard_tx),
        ack_tx: Some(upload_tx.clone()),
        ime_tx: Some(ime_tx),
        latency_tx: None,
        app_list_tx: None,
        latency_log: flags.latency_log,
        coordinator: Some(Arc::clone(&coordinator)),
        send_on_connected: Vec::new(),
        host: host_for_tokens.clone(),
        quit: Arc::clone(&quit),
        exit_reason: Arc::clone(&exit_reason),
    };
    hooks.host = host_for_tokens;
    spawn_event_loop(started, hooks);

    // Ctrl+C: graceful close of every session (tokio signal on a helper
    // thread; the rest of the process is thread-based).
    {
        let quit = Arc::clone(&quit);
        let manager = Arc::clone(&manager);
        std::thread::Builder::new()
            .name("opaldesk-sigint".to_string())
            .spawn(move || {
                let runtime = match tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                {
                    Ok(runtime) => runtime,
                    Err(_) => return,
                };
                runtime.block_on(async {
                    let _ = tokio::signal::ctrl_c().await;
                });
                opal_log!("APP", "SIGINT received: closing sessions");
                quit.store(true, Ordering::SeqCst);
                manager.close_all();
            })
            .ok();
    }

    // Shell pump: dispatch blocking (frame callbacks keep it waking), then
    // react to resize / close / diagnostics.
    let mut shell = shell;
    let result = run_shell_pump(
        &mut shell,
        &manager,
        &window,
        &ui,
        primary_session,
        &quit,
        &user_closed,
        &coordinator,
    );

    // Cleanup: close every session, wait briefly for the workers, flush.
    manager.close_all();
    let _ = handle.wait_closed(Duration::from_secs(2));
    let _ = shell.flush();
    let reason = exit_reason
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
        .clone();

    match result {
        Ok(()) => {
            let code = if user_closed.load(Ordering::SeqCst) || quit_was_sigint(&reason) {
                0
            } else {
                1
            };
            Ok(ConnectExit { code, reason })
        }
        Err(err) => Err(err),
    }
}

fn quit_was_sigint(reason: &str) -> bool {
    reason.contains("closed by client request") || reason.is_empty()
}

#[allow(clippy::too_many_arguments)]
fn run_shell_pump(
    shell: &mut Shell,
    manager: &Arc<SessionManager<OpalcastTransport>>,
    window: &WindowHandle,
    ui: &Arc<UiShared>,
    primary_session: u64,
    quit: &Arc<AtomicBool>,
    user_closed: &Arc<AtomicBool>,
    coordinator: &Arc<DisplayCoordinator>,
) -> Result<(), AppError> {
    loop {
        if quit.load(Ordering::SeqCst) {
            return Ok(());
        }
        // Flush a rate-limited resize once the interval elapsed, even when
        // no new event arrives (the pump is otherwise idle). The rate
        // limiter itself lives in the coordinator (G4).
        coordinator.pump_due_resizes();
        for event in shell.dispatch_blocking()? {
            match event {
                ShellEvent::Resized {
                    width,
                    height,
                    fractional_scale,
                    ..
                } => {
                    // W reports buffer (physical) pixels; the input canvas
                    // and RESIZE_CONFIG both live in logical (surface-local)
                    // space — the space wl_pointer/wl_touch coordinates use.
                    let (logical_w, logical_h) = crate::session_runner::logical_size_from_buffer(
                        width,
                        height,
                        fractional_scale,
                    );
                    opal_log!(
                        "SHELL",
                        "window resized: buffer {width}x{height} (scale {fractional_scale:.2}) -> logical {logical_w}x{logical_h}"
                    );
                    *ui.window_size
                        .lock()
                        .unwrap_or_else(std::sync::PoisonError::into_inner) =
                        (logical_w, logical_h);
                    // The coordinator decides (window-follow) and emits at
                    // most one rate-limited RESIZE_CONFIG; the worker
                    // auto-requests an IDR after every RESIZE_CONFIG.
                    coordinator.on_shell_resized((logical_w, logical_h));
                }
                ShellEvent::ScaleChanged {
                    width,
                    height,
                    fractional_scale,
                    ..
                } => {
                    // W's contract: ScaleChanged carries the new buffer
                    // (physical pixel) dimensions when only the preferred
                    // scale changed. Convert to logical like Resized so the
                    // canvas geometry keeps one consistent space (no
                    // RESIZE_CONFIG: the device stream size is unaffected by
                    // a client-side scale change).
                    let (logical_w, logical_h) = crate::session_runner::logical_size_from_buffer(
                        width,
                        height,
                        fractional_scale,
                    );
                    opal_log!(
                        "SHELL",
                        "window scaled: buffer {width}x{height} (scale {fractional_scale:.2}) -> logical {logical_w}x{logical_h}"
                    );
                    *ui.window_size
                        .lock()
                        .unwrap_or_else(std::sync::PoisonError::into_inner) =
                        (logical_w, logical_h);
                }
                ShellEvent::DecorationMode { server_side, .. } => {
                    opal_log!(
                        "SHELL",
                        "decoration mode: {}",
                        if server_side {
                            "server-side"
                        } else {
                            "client fallback"
                        }
                    );
                }
                ShellEvent::Error { message, .. } => {
                    opal_log!("SHELL", "WARN {message}");
                }
                ShellEvent::CloseRequested { .. } => {
                    user_closed.store(true, Ordering::SeqCst);
                    window.request_close();
                    coordinator.on_window_close();
                    let _ = manager.close(primary_session);
                    // The resulting Disconnected event flips `quit`.
                }
            }
        }
    }
}
