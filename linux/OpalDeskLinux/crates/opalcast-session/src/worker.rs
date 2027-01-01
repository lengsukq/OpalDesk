//! Session worker: the per-session orchestration loop.
//!
//! One dedicated thread runs a current-thread tokio runtime and drives a
//! single `select!` state machine over:
//!
//! - the command pump ([`ControlCommand`] → `send_control`, RESIZE → IDR
//!   follow-up, `Disconnect` → graceful teardown),
//! - the event pump (`TransportEvent` → payload decode → [`SessionEvent`],
//!   video/audio frame routing into the shared slots),
//! - the PING loop (probe per interval, `ping_miss_limit` consecutive misses
//!   declare the connection dead),
//! - the AUTH wait / pairing-notice deadlines and the reconnect backoff.
//!
//! Nothing here is `tokio::spawn`ed: the frozen `FrameTransport` contract's
//! `async fn send_control` has no `Send` future guarantee for a generic
//! implementor, and `block_on` on the private thread needs none.

use std::pin::Pin;
use std::sync::Arc;
use std::time::Duration;

use bytes::Bytes;
use opal_contract::{
    frame_type, ControlCommand, FrameTransport, SessionEvent, TransportEvent, WireFrame,
};
use opalcast_protocol::binary_payloads::{
    decode_audio_config, decode_clipboard_push, decode_file_pull_chunk, decode_file_transfer_ack,
    decode_ping_pong, decode_video_config,
};
use opalcast_protocol::control::encode_control;
use opalcast_protocol::json_payloads::{
    decode_app_list, decode_auth_result, decode_device_state, decode_ime_request, encode_hello,
};
use tokio::sync::mpsc::UnboundedReceiver;
use tokio::time::{sleep, Sleep};

use crate::connector::TransportConnector;
use crate::handle::{HandleShared, SessionState};
use crate::manager::SessionEnvelope;
use crate::slots::{AudioConfigSlot, AudioSlot, DecodeSlot, LatencyBook, VideoConfigSlot};
use crate::{session_log, SessionParams, SessionTuning};

/// Everything the worker loop needs; owned by the worker thread.
pub(crate) struct WorkerCtx<T: FrameTransport> {
    /// Session id (also used for log lines and event envelopes).
    pub(crate) id: u64,
    /// HELLO parameters (role, identity, stream request).
    pub(crate) params: SessionParams,
    /// Timing and routing knobs.
    pub(crate) tuning: SessionTuning,
    /// Transport factory for the initial connect and every reconnect.
    pub(crate) connector: Arc<dyn TransportConnector<T>>,
    /// Front-end command stream (closed when the front-end drops the handle).
    pub(crate) cmd_rx: UnboundedReceiver<ControlCommand>,
    /// Per-session event stream (single consumer).
    pub(crate) events_tx: tokio::sync::mpsc::UnboundedSender<SessionEvent>,
    /// Optional manager-side merged event stream with session attribution.
    pub(crate) global_tx: Option<tokio::sync::mpsc::UnboundedSender<SessionEnvelope>>,
    /// State / auth-token / liveness shared with the front-end handle.
    pub(crate) shared: Arc<HandleShared>,
    /// Newest-frame slot feeding the video decode thread.
    pub(crate) decode_slot: Arc<DecodeSlot>,
    /// Video CONFIG mailbox watched by the decode thread.
    pub(crate) video_config: Arc<VideoConfigSlot>,
    /// Bounded AAC frame queue feeding the audio thread.
    pub(crate) audio_slot: Arc<AudioSlot>,
    /// Audio CONFIG mailbox watched by the audio thread.
    pub(crate) audio_config: Arc<AudioConfigSlot>,
    /// Latency accumulators (RTT, net age, decode/commit, fps).
    pub(crate) latency: Arc<LatencyBook>,
}

/// Worker phases inside one select loop.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Phase {
    /// Sleeping for the backoff, then a new connect attempt.
    Backoff,
    /// HELLO sent; waiting for AUTH_RESULT.
    AuthWait,
    /// Authenticated and streaming.
    Active,
}

/// Outcome of inspecting one downlink frame during the AUTH wait phase.
enum AuthOutcome {
    /// AUTH ok; carries the decoded result for the caller to emit events
    /// AFTER the session state transition (keeps state/events ordering
    /// consistent for observers).
    Authenticated(opal_contract::AuthInfo),
    /// AUTH ok=false: pairing rejected (terminal).
    Rejected(String),
    /// Protocol-level failure (reconnectable).
    Failed(String),
    /// Not an AUTH_RESULT frame.
    Ignored,
}

/// Exponential backoff before reconnect attempt `failures + 1`.
fn backoff_delay(failures: u32, tuning: &SessionTuning) -> Duration {
    let multiplier = 2u32.saturating_pow(failures.min(30));
    tuning
        .reconnect_base_delay
        .saturating_mul(multiplier)
        .min(tuning.reconnect_max_delay)
}

/// Upper bound of events replayed from a dying transport's event channel.
const DEATH_DRAIN_LIMIT: usize = 64;
/// Grace window for events that are still in flight when the death is
/// observed (e.g. the UDP punch task's final `UdpActive` racing the TCP
/// reader's `Closed` into the same channel).
const DEATH_DRAIN_GRACE: Duration = Duration::from_millis(100);
/// Poll interval while waiting out the grace window.
const DEATH_DRAIN_POLL: Duration = Duration::from_millis(5);

/// Replays the tail of a dying transport's event channel before the session
/// drops the receiver with the transport (bounded).
///
/// Only `UdpActive` state flips are forwarded: they are the one piece of
/// state the front-end must not lose when a punch succeeds right before the
/// connection dies. Frames and configs are moot on a dead stream; on a
/// reconnect a fresh VIDEO_CONFIG arrives anyway.
async fn drain_transport_tail<T: FrameTransport>(
    ctx: &WorkerCtx<T>,
    events_rx: Option<&mut UnboundedReceiver<TransportEvent>>,
) {
    let Some(events_rx) = events_rx else {
        return;
    };
    let deadline = tokio::time::Instant::now() + DEATH_DRAIN_GRACE;
    let mut processed = 0usize;
    loop {
        match events_rx.try_recv() {
            Ok(event) => {
                processed += 1;
                if let TransportEvent::UdpActive(active) = event {
                    emit(ctx, SessionEvent::UdpActive(active));
                }
                if processed >= DEATH_DRAIN_LIMIT {
                    return;
                }
            }
            Err(tokio::sync::mpsc::error::TryRecvError::Disconnected) => return,
            Err(tokio::sync::mpsc::error::TryRecvError::Empty) => {
                if tokio::time::Instant::now() >= deadline {
                    return;
                }
                sleep(DEATH_DRAIN_POLL).await;
            }
        }
    }
}

/// Entry point executed on the dedicated worker thread.
pub(crate) fn run_worker_thread<T: FrameTransport>(ctx: WorkerCtx<T>) {
    let id = ctx.id;
    let shared = ctx.shared.clone();
    match tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
    {
        Ok(runtime) => runtime.block_on(run_worker(ctx)),
        Err(err) => {
            session_log!("ERR session {id} worker runtime build failed: {err}");
            shared.set_state(SessionState::Closed);
            shared.mark_finished();
        }
    }
}

/// Sends one uplink frame; a failure means the connection is unusable.
async fn send_frame<T: FrameTransport>(transport: &T, frame: WireFrame) -> Result<(), String> {
    transport
        .send_control(frame)
        .await
        .map_err(|err| format!("control send failed: {err:?}"))
}

/// Emits an event to the session receiver and (when attached) the manager's
/// merged global stream.
fn emit<T: FrameTransport>(ctx: &WorkerCtx<T>, event: SessionEvent) {
    if let Some(global) = &ctx.global_tx {
        let _ = global.send(SessionEnvelope {
            session_id: ctx.id,
            app_package: ctx.params.role.app_package().map(str::to_string),
            event: event.clone(),
        });
    }
    let _ = ctx.events_tx.send(event);
}

/// Closes the transport and detaches the media threads from the connection.
fn teardown<T: FrameTransport>(
    ctx: &WorkerCtx<T>,
    transport: &mut Option<T>,
    events_rx: &mut Option<UnboundedReceiver<TransportEvent>>,
    next_ping: &mut Option<Pin<Box<Sleep>>>,
    outstanding_ping: &mut Option<u64>,
) {
    if let Some(transport) = transport.take() {
        transport.close();
    }
    *events_rx = None;
    *next_ping = None;
    *outstanding_ping = None;
    // Flush the media pipelines so a reconnect starts clean.
    ctx.decode_slot.clear();
    ctx.audio_slot.clear();
}

/// Queues one [`ControlCommand`] onto the transport. Commands are dropped
/// while disconnected (the front-end re-issues RESIZE_CONFIG after the next
/// shell resize event).
///
/// `FILE_TRANSFER_CHUNK` payload bytes release their file-transfer budget
/// credit on every exit path of this function (sent, dropped while
/// disconnected, or failed to encode) — the upload pump blocks on those
/// credits, so a release may never be skipped or a large upload would wedge
/// once the budget drains.
///
/// With `OPALDESK_LINUX_INPUT_DEBUG=1`, every input-family command is logged
/// after its wire frame is handed to the transport (type, payload bytes) so
/// field diagnostics can separate "input never generated" from "input sent"
/// on the USB/plain path.
async fn dispatch_command<T: FrameTransport>(
    ctx: &WorkerCtx<T>,
    transport: Option<&T>,
    cmd: ControlCommand,
) -> Result<(), String> {
    let file_bytes = match &cmd {
        ControlCommand::FileTransferChunk(chunk) => chunk.data.len(),
        _ => 0,
    };
    let result = dispatch_command_uncounted(ctx, transport, cmd).await;
    if file_bytes > 0 {
        ctx.shared.release_file_budget(file_bytes);
    }
    result
}

/// [`dispatch_command`] without the file-budget release wrapper.
async fn dispatch_command_uncounted<T: FrameTransport>(
    ctx: &WorkerCtx<T>,
    transport: Option<&T>,
    cmd: ControlCommand,
) -> Result<(), String> {
    let Some(transport) = transport else {
        session_log!(
            "WARN session {} command dropped (not connected): {cmd:?}",
            ctx.id
        );
        return Ok(());
    };
    let timestamp_us = (ctx.tuning.now_us)();
    match encode_control(&cmd, timestamp_us) {
        Ok(Some(frame)) => {
            if is_input_debug_enabled() && is_input_command(&cmd) {
                session_log!(
                    "INFO session {} INPUT-SEND {} -> type=0x{:02X} payload={}B",
                    ctx.id,
                    input_command_summary(&cmd),
                    frame.ty,
                    frame.payload.len()
                );
            }
            send_frame(transport, frame).await
        }
        // Disconnect maps to no wire frame; the caller closes the transport.
        Ok(None) => Ok(()),
        Err(err) => {
            session_log!("WARN session {} command encode failed: {err}", ctx.id);
            Ok(())
        }
    }
}

/// Input send diagnostics gate: `OPALDESK_LINUX_INPUT_DEBUG=1` (or
/// `true`/`yes`) — the same env the bin-side input bridge uses.
fn is_input_debug_enabled() -> bool {
    static ENABLED: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *ENABLED.get_or_init(|| {
        std::env::var("OPALDESK_LINUX_INPUT_DEBUG")
            .map(|v| {
                let v = v.to_ascii_lowercase();
                v == "1" || v == "true" || v == "yes"
            })
            .unwrap_or(false)
    })
}

/// True for the input-family commands the diagnostics above care about.
fn is_input_command(cmd: &ControlCommand) -> bool {
    matches!(
        cmd,
        ControlCommand::SendMouse(_)
            | ControlCommand::SendTouch(_)
            | ControlCommand::SendKey(_)
            | ControlCommand::SendText { .. }
    )
}

/// Compact one-line summary of an input command for the diagnostics above
/// (avoids dumping the full Debug payload on every motion event).
fn input_command_summary(cmd: &ControlCommand) -> String {
    match cmd {
        ControlCommand::SendMouse(m) => format!(
            "SendMouse action={:?} pos=({:.1},{:.1}) buttons={:#x} action_button={:#x} scroll=({:.2},{:.2})",
            m.action, m.x, m.y, m.buttons, m.action_button, m.h_scroll, m.v_scroll
        ),
        ControlCommand::SendTouch(t) => format!(
            "SendTouch action={:?} index={} pointers={}",
            t.action,
            t.action_index,
            t.pointers.len()
        ),
        ControlCommand::SendKey(k) => format!(
            "SendKey action={:?} code={} meta={:#x} repeat={}",
            k.action, k.android_key_code, k.meta_state, k.repeat_count
        ),
        ControlCommand::SendText { text, mode } => format!(
            "SendText mode={mode} chars={}",
            text.chars().count()
        ),
        other => format!("{other:?}"),
    }
}

/// One resolved select outcome; every state mutation happens after the
/// select expression completes (its futures keep their borrows until then).
enum Action {
    ClientDisconnect,
    CommandChannelClosed,
    ConnectionLost(String),
    Frame(WireFrame),
    UdpActive(bool),
    AuthTimeout,
    PairingNoticeDue,
    ConnectDue,
    PingTick,
}

/// Full worker lifecycle: connect → HELLO → AUTH → streaming → (reconnect)*.
async fn run_worker<T: FrameTransport>(mut ctx: WorkerCtx<T>) {
    let tuning = ctx.tuning.clone();
    let mut failures: u32 = 0;
    let mut phase = Phase::Backoff;
    let mut next_attempt: Option<Pin<Box<Sleep>>> = Some(Box::pin(sleep(Duration::ZERO)));
    let mut auth_deadline: Option<Pin<Box<Sleep>>> = None;
    let mut pairing_notice: Option<Pin<Box<Sleep>>> = None;
    let mut pairing_notice_sent = false;
    let mut transport: Option<T> = None;
    let mut events_rx: Option<UnboundedReceiver<TransportEvent>> = None;
    let mut next_ping: Option<Pin<Box<Sleep>>> = None;
    let mut outstanding_ping: Option<u64> = None;
    let mut pong_seen = false;
    let mut ping_misses: u32 = 0;
    let mut unknown_seen = [false; 256];
    let mut result: Option<String> = None;

    session_log!(
        "INFO session {} starting role={}",
        ctx.id,
        ctx.params.role.wire_role()
    );

    // One connection failure: tear down, then either schedule the next
    // reconnect (backoff) or finish the session when the budget is spent.
    // Expands to plain statements (no loop labels inside macro bodies).
    macro_rules! connection_lost {
        ($reason:expr) => {{
            let reason: String = $reason;
            session_log!("WARN session {} connection lost: {reason}", ctx.id);
            teardown(
                &ctx,
                &mut transport,
                &mut events_rx,
                &mut next_ping,
                &mut outstanding_ping,
            );
            failures += 1;
            if failures >= tuning.max_reconnects {
                result = Some(format!("{reason} (gave up after {failures} attempts)"));
                true
            } else {
                phase = Phase::Backoff;
                next_attempt = Some(Box::pin(sleep(backoff_delay(failures, &tuning))));
                ctx.shared
                    .set_state(SessionState::Reconnecting { attempt: failures });
                false
            }
        }};
    }

    'outer: loop {
        // The select bodies below only produce owned values: the polled
        // futures keep borrowing transport/events_rx/timers until the whole
        // select expression ends, so state mutation happens in the match
        // afterwards.
        let action = tokio::select! {
            cmd = ctx.cmd_rx.recv() => match cmd {
                Some(ControlCommand::Disconnect) => Some(Action::ClientDisconnect),
                None => Some(Action::CommandChannelClosed),
                Some(cmd) => {
                    // Command pump: encode + send inline. A send failure
                    // means the connection is unusable.
                    let is_resize = matches!(cmd, ControlCommand::ResizeConfig { .. });
                    match dispatch_command(&ctx, transport.as_ref(), cmd).await {
                        Err(reason) => Some(Action::ConnectionLost(reason)),
                        // §5.8: a RESIZE_CONFIG is always followed by an
                        // immediate IDR request so the device encoder restarts
                        // the stream with a keyframe at the new size.
                        Ok(()) if is_resize => {
                            match dispatch_command(
                                &ctx,
                                transport.as_ref(),
                                ControlCommand::RequestIdr,
                            )
                            .await
                            {
                                Ok(()) => None,
                                Err(reason) => Some(Action::ConnectionLost(reason)),
                            }
                        }
                        Ok(()) => None,
                    }
                }
            },
            event = async {
                events_rx.as_mut().expect("events armed").recv().await
            }, if events_rx.is_some() => match event {
                Some(TransportEvent::Frame(frame)) => Some(Action::Frame(frame)),
                Some(TransportEvent::UdpActive(active)) => Some(Action::UdpActive(active)),
                Some(TransportEvent::Closed(reason)) => {
                    Some(Action::ConnectionLost(format!("transport closed: {reason}")))
                }
                None => Some(Action::ConnectionLost("transport event channel closed".to_string())),
            },
            _ = async { auth_deadline.as_mut().expect("auth deadline armed").await },
                if auth_deadline.is_some() => Some(Action::AuthTimeout),
            _ = async { pairing_notice.as_mut().expect("pairing notice armed").await },
                if pairing_notice.is_some() => Some(Action::PairingNoticeDue),
            _ = async { next_attempt.as_mut().expect("backoff armed").await },
                if next_attempt.is_some() => Some(Action::ConnectDue),
            _ = async { next_ping.as_mut().expect("ping armed").await },
                if next_ping.is_some() => Some(Action::PingTick),
        };

        let action = match action {
            Some(action) => action,
            None => continue 'outer,
        };

        match action {
            Action::ClientDisconnect => {
                result = Some("closed by client request".to_string());
                break 'outer;
            }
            Action::CommandChannelClosed => {
                result = Some("command channel closed".to_string());
                break 'outer;
            }
            Action::ConnectionLost(reason) => {
                // The transport died with events still queued (or still in
                // flight) behind the Closed signal — replay the tail so the
                // front-end's last observed UDP state matches reality.
                drain_transport_tail(&ctx, events_rx.as_mut()).await;
                if connection_lost!(reason) {
                    break 'outer;
                }
            }
            Action::UdpActive(active) => {
                emit(&ctx, SessionEvent::UdpActive(active));
                if active {
                    // Fresh UDP media path: ask the encoder for a clean IDR so
                    // decoding restarts from a known reference (macOS-style
                    // path switch resync).
                    if let Err(reason) =
                        dispatch_command(&ctx, transport.as_ref(), ControlCommand::RequestIdr).await
                    {
                        session_log!(
                            "WARN session {} post-UDP IDR request failed: {reason}",
                            ctx.id
                        );
                    }
                }
            }
            Action::AuthTimeout => {
                auth_deadline = None;
                if connection_lost!("AUTH_RESULT wait timed out".to_string()) {
                    break 'outer;
                }
            }
            Action::PairingNoticeDue => {
                pairing_notice = None;
                if !pairing_notice_sent && phase == Phase::AuthWait {
                    pairing_notice_sent = true;
                    ctx.shared.set_state(SessionState::PairingRequired);
                    emit(
                        &ctx,
                        SessionEvent::PairingRequired {
                            message: "device has not replied yet — approve the pairing prompt on \
                                  the phone screen (or reconnect with a PIN); the connection \
                                  is still open"
                                .to_string(),
                        },
                    );
                }
            }
            Action::ConnectDue => {
                next_attempt = None;
                ctx.shared.set_state(SessionState::Connecting);
                let connect =
                    tokio::time::timeout(tuning.connect_timeout, ctx.connector.connect()).await;
                let startup = match connect {
                    Err(_) => {
                        if connection_lost!("connect attempt timed out".to_string()) {
                            break 'outer;
                        }
                        continue 'outer;
                    }
                    Ok(Err(err)) => {
                        if connection_lost!(format!("connect failed: {err:?}")) {
                            break 'outer;
                        }
                        continue 'outer;
                    }
                    Ok(Ok(startup)) => startup,
                };
                let udp_local_port = startup.udp_local_port;
                events_rx = Some(startup.transport.events());
                transport = Some(startup.transport);
                let hello = ctx
                    .params
                    .build_hello(udp_local_port, &ctx.shared.auth_token());
                let frame = WireFrame {
                    ty: frame_type::HELLO,
                    flags: 0,
                    timestamp_us: (tuning.now_us)(),
                    payload: Bytes::from(encode_hello(&hello)),
                };
                let transport_ref = transport.as_ref().expect("transport just armed");
                if let Err(reason) = send_frame(transport_ref, frame).await {
                    if connection_lost!(reason) {
                        break 'outer;
                    }
                    continue 'outer;
                }
                phase = Phase::AuthWait;
                auth_deadline = Some(Box::pin(sleep(tuning.auth_wait_timeout)));
                pairing_notice = tuning
                    .pairing_notice_after
                    .map(|delay| Box::pin(sleep(delay)));
                pairing_notice_sent = false;
                session_log!(
                    "INFO session {} HELLO sent udp_port={udp_local_port}",
                    ctx.id
                );
            }
            Action::PingTick => {
                // Miss accounting: was the previous probe answered?
                if outstanding_ping.is_some() {
                    if pong_seen {
                        ping_misses = 0;
                    } else {
                        ping_misses += 1;
                        if ping_misses >= tuning.ping_miss_limit {
                            let reason = format!(
                                "ping timeout: {ping_misses} consecutive PINGs without PONG"
                            );
                            if connection_lost!(reason) {
                                break 'outer;
                            }
                            continue 'outer;
                        }
                    }
                }
                emit(&ctx, SessionEvent::Latency(ctx.latency.build_report()));
                // Re-arm the probe before sending so a slow TCP write cannot
                // skew the period.
                next_ping = Some(Box::pin(sleep(tuning.ping_interval)));
                // New probe; the ping id doubles as the send timestamp.
                let ping_id = (tuning.now_us)();
                outstanding_ping = Some(ping_id);
                pong_seen = false;
                match encode_control(&ControlCommand::Ping, ping_id) {
                    Ok(Some(frame)) => {
                        let transport_ref = transport.as_ref().expect("ping requires transport");
                        if let Err(reason) = send_frame(transport_ref, frame).await {
                            if connection_lost!(reason) {
                                break 'outer;
                            }
                            continue 'outer;
                        }
                    }
                    Ok(None) => {} // unreachable for Ping
                    Err(err) => session_log!("WARN session {} ping encode failed: {err}", ctx.id),
                }
            }
            Action::Frame(frame) => match phase {
                Phase::Active => handle_active_frame(
                    &ctx,
                    &frame,
                    &mut unknown_seen,
                    &mut pong_seen,
                    &mut outstanding_ping,
                ),
                Phase::AuthWait => {
                    let transport_ref = transport.as_ref().expect("transport armed");
                    match classify_auth_frame(&ctx, &frame) {
                        AuthOutcome::Authenticated(auth) => {
                            failures = 0;
                            phase = Phase::Active;
                            auth_deadline = None;
                            pairing_notice = None;
                            ping_misses = 0;
                            pong_seen = false;
                            outstanding_ping = None;
                            // First probe fires immediately.
                            next_ping = Some(Box::pin(sleep(Duration::ZERO)));
                            ctx.decode_slot.clear();
                            ctx.shared.set_state(SessionState::Active);
                            session_log!(
                                "INFO session {} authenticated role={}",
                                ctx.id,
                                ctx.params.role.wire_role()
                            );
                            emit(&ctx, SessionEvent::Connected(auth.clone()));
                            emit(
                                &ctx,
                                SessionEvent::SessionRole(ctx.params.role.wire_role().to_string()),
                            );
                            // A fresh transport always starts on the TCP path:
                            // reset the front-end's UDP view (the previous
                            // connection may have died while "active") before
                            // a new punch can flip it back to true.
                            emit(&ctx, SessionEvent::UdpActive(false));
                            if let Some(offer) = &auth.udp {
                                if let Err(err) = ctx.connector.enable_udp(transport_ref, offer) {
                                    session_log!(
                                        "WARN session {} UDP enable failed (media stays on TCP): {err:?}",
                                        ctx.id
                                    );
                                }
                            }
                            // Fresh connection: the encoder restarts with a
                            // clean IDR so the decoder never sits on missing
                            // references from the previous connection.
                            if let Err(reason) = dispatch_command(
                                &ctx,
                                transport.as_ref(),
                                ControlCommand::RequestIdr,
                            )
                            .await
                            {
                                session_log!(
                                    "WARN session {} post-connect IDR request failed: {reason}",
                                    ctx.id
                                );
                            }
                        }
                        AuthOutcome::Rejected(message) => {
                            emit(
                                &ctx,
                                SessionEvent::PairingRequired {
                                    message: message.clone(),
                                },
                            );
                            result = Some(format!("pairing rejected: {message}"));
                            break 'outer;
                        }
                        AuthOutcome::Failed(reason) => {
                            if connection_lost!(reason) {
                                break 'outer;
                            }
                        }
                        AuthOutcome::Ignored => {}
                    }
                }
                Phase::Backoff => {}
            },
        }
    }

    teardown(
        &ctx,
        &mut transport,
        &mut events_rx,
        &mut next_ping,
        &mut outstanding_ping,
    );
    ctx.shared.set_state(SessionState::Closed);
    let reason = result.unwrap_or_else(|| "session ended".to_string());
    session_log!("INFO session {} terminated: {reason}", ctx.id);
    emit(&ctx, SessionEvent::Disconnected(reason));
    ctx.shared.mark_finished();
}

/// Downlink frame dispatch for the streaming phase.
fn handle_active_frame<T: FrameTransport>(
    ctx: &WorkerCtx<T>,
    frame: &WireFrame,
    unknown_seen: &mut [bool; 256],
    pong_seen: &mut bool,
    outstanding_ping: &mut Option<u64>,
) {
    match frame.ty {
        frame_type::VIDEO_CONFIG => match decode_video_config(&frame.payload) {
            Ok(config) => {
                // The daemon re-sends the same stream config periodically. A
                // decoder reset drops the H.264 reference chain, and the
                // encoder only emits an IDR at stream start — an unnecessary
                // reset therefore blacks out every following P frame. Only a
                // real change (codec/size/csd/... differ) may Reset.
                if ctx.video_config.get().as_ref() == Some(&config) {
                    session_log!(
                        "INFO session {} VIDEO_CONFIG unchanged ({}x{}) — decoder reset skipped",
                        ctx.id,
                        config.width,
                        config.height
                    );
                } else {
                    ctx.video_config.set(config.clone());
                    ctx.decode_slot.clear();
                    emit(ctx, SessionEvent::VideoConfigChanged(config));
                }
            }
            Err(err) => session_log!("WARN session {} VIDEO_CONFIG decode failed: {err}", ctx.id),
        },
        frame_type::VIDEO_FRAME => {
            let now_us = (ctx.tuning.now_us)();
            ctx.latency.note_video_arrival(frame.timestamp_us, now_us);
            // Carry the wire keyframe flag into the slot so the decode
            // thread can enforce the awaiting-key gate without parsing
            // AnnexB (`flag::VIDEO_KEYFRAME` = 0x01, set by the daemon on
            // both the TCP and UDP media paths).
            let is_key = frame.flags & opal_contract::flag::VIDEO_KEYFRAME != 0;
            ctx.decode_slot.push(frame.clone(), is_key);
            if ctx.tuning.forward_raw_video {
                emit(ctx, SessionEvent::VideoFrame(frame.clone()));
            }
        }
        frame_type::AUDIO_CONFIG => match decode_audio_config(&frame.payload) {
            Ok(config) => {
                // The audio thread rebuilds its pipeline from the slot; the
                // event reaches the front-end regardless of audio availability.
                ctx.audio_config.set(config.clone());
                emit(ctx, SessionEvent::AudioConfigChanged(config));
            }
            Err(err) => session_log!("WARN session {} AUDIO_CONFIG decode failed: {err}", ctx.id),
        },
        frame_type::AUDIO_FRAME => {
            let payload = frame.payload.to_vec();
            if ctx.tuning.forward_raw_audio {
                emit(ctx, SessionEvent::AudioFrame(payload.clone()));
            }
            ctx.audio_slot.push(payload);
        }
        frame_type::DEVICE_STATE => match decode_device_state(&frame.payload) {
            Ok(state) => emit(ctx, SessionEvent::DeviceStateChanged(Box::new(state))),
            Err(err) => session_log!("WARN session {} DEVICE_STATE decode failed: {err}", ctx.id),
        },
        frame_type::PONG => match decode_ping_pong(&frame.payload) {
            Ok(ping_id) => {
                if Some(ping_id) == *outstanding_ping {
                    let now_us = (ctx.tuning.now_us)();
                    let rtt_ms = now_us.saturating_sub(ping_id) as f64 / 1000.0;
                    ctx.latency.set_rtt_ms(rtt_ms);
                    *pong_seen = true;
                }
                // Stale pong (answered after the miss already counted): ignore.
            }
            Err(err) => session_log!("WARN session {} PONG decode failed: {err}", ctx.id),
        },
        frame_type::APP_LIST => match decode_app_list(&frame.payload) {
            Ok(entries) => emit(ctx, SessionEvent::AppList(entries)),
            Err(err) => session_log!("WARN session {} APP_LIST decode failed: {err}", ctx.id),
        },
        frame_type::IME_REQUEST => match decode_ime_request(&frame.payload) {
            Ok((show, input_type)) => emit(ctx, SessionEvent::ImeRequest { show, input_type }),
            Err(err) => session_log!("WARN session {} IME_REQUEST decode failed: {err}", ctx.id),
        },
        frame_type::CLIPBOARD_PUSH => match decode_clipboard_push(frame.flags, &frame.payload) {
            Ok(payload) => emit(ctx, SessionEvent::ClipboardPush(payload)),
            Err(err) => session_log!(
                "WARN session {} CLIPBOARD_PUSH decode failed: {err}",
                ctx.id
            ),
        },
        frame_type::FILE_PULL_CHUNK => match decode_file_pull_chunk(&frame.payload) {
            Ok(chunk) => emit(ctx, SessionEvent::FilePullChunk(chunk)),
            Err(err) => session_log!(
                "WARN session {} FILE_PULL_CHUNK decode failed: {err}",
                ctx.id
            ),
        },
        frame_type::FILE_TRANSFER_ACK => match decode_file_transfer_ack(&frame.payload) {
            Ok((transfer_id, status, _path_or_error)) => {
                emit(
                    ctx,
                    SessionEvent::FileAck {
                        transfer_id,
                        status,
                    },
                );
            }
            Err(err) => {
                session_log!(
                    "WARN session {} FILE_TRANSFER_ACK decode failed: {err}",
                    ctx.id
                );
            }
        },
        _ => {
            if !unknown_seen[frame.ty as usize] {
                unknown_seen[frame.ty as usize] = true;
                session_log!(
                    "INFO session {} ignoring unsupported frame type 0x{:02X}",
                    ctx.id,
                    frame.ty
                );
            }
        }
    }
}

/// Downlink frame inspection during the AUTH wait phase.
fn classify_auth_frame<T: FrameTransport>(ctx: &WorkerCtx<T>, frame: &WireFrame) -> AuthOutcome {
    if frame.ty != frame_type::AUTH_RESULT {
        return AuthOutcome::Ignored;
    }
    match decode_auth_result(&frame.payload) {
        Ok(auth) if auth.ok => {
            // Persist the (possibly rotated) token for reconnects and for the
            // front-end's pairing persistence. Events are emitted by the
            // caller once the state is Active.
            ctx.shared.set_auth_token(auth.auth_token.clone());
            AuthOutcome::Authenticated(auth)
        }
        Ok(auth) => AuthOutcome::Rejected(auth.message),
        Err(err) => AuthOutcome::Failed(format!("AUTH_RESULT decode failed: {err}")),
    }
}
