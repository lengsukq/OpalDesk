//! Video decode thread: bounded-frame slot → [`VideoDecoder`] → presenter.
//!
//! The thread owns the decoder. Reconfiguration happens whenever the event
//! pump publishes a new VIDEO_CONFIG generation; decode failures flush the
//! decoder and push a `ControlCommand::RequestIdr` through the command pump
//! (the encoder restarts the stream with a keyframe).
//!
//! Reference-chain protection (port of the web client's
//! `video_decoder.js:118-148` pipeline): while the slot's awaiting-key latch
//! is set — after any dropped frame, decoder reset or decode error — every
//! delta frame is discarded *before* reaching FFmpeg, and a fresh IDR request
//! goes out with a 1000 ms cooldown. Broken-reference frames therefore never
//! reach FFmpeg (which silently renders frame-num gaps as corrupted output
//! instead of erroring).

use std::sync::Arc;
use std::time::{Duration, Instant};

use opal_contract::{ControlCommand, VideoDecoder, WireFrame};
use tokio::sync::mpsc::UnboundedSender;

use crate::config::PresenterFn;
use crate::handle::HandleShared;
use crate::session_log;
use crate::slots::{DecodeSlot, LatencyBook, VideoConfigSlot};

/// Idle poll timeout while the slot is empty (bounds shutdown latency).
const SLOT_POLL: Duration = Duration::from_millis(100);

/// Cooldown between `RequestIdr` requests issued for dropped/awaited frames.
/// 1000 ms is the web client's production value (`requestIdrThrottled`) —
/// shorter cooldowns risk IDR storms under sustained loss.
const IDR_REQUEST_COOLDOWN: Duration = Duration::from_millis(1000);

/// Applies a pending VIDEO_CONFIG generation to the decoder (flush +
/// reconfigure). Runs eagerly at the top of every loop iteration so a config
/// change takes effect immediately — a config change is *not* gated by the
/// awaiting-key latch, because the decoder needs the new parameter set no
/// matter which frames arrive next.
///
/// After a successful configure an immediate `RequestIdr` goes out: a flush
/// wipes the H.264 reference chain, and the daemon's encoder only emits an
/// IDR at stream start — without the request every following P frame would
/// decode without references (gray/black output or errors).
fn sync_config(
    decoder: &mut Box<dyn VideoDecoder>,
    configured_gen: &mut u64,
    config_slot: &VideoConfigSlot,
    cmd_tx: &UnboundedSender<ControlCommand>,
) {
    let generation = config_slot.generation();
    if generation == *configured_gen {
        return;
    }
    if let Some(config) = config_slot.get() {
        decoder.flush();
        match decoder.configure(&config) {
            Ok(()) => {
                *configured_gen = generation;
                session_log!(
                    "INFO decoder configured {}x{} (dpi {}) backend={}",
                    config.width,
                    config.height,
                    config.dpi,
                    decoder.backend_name()
                );
                // Reference chain is empty after the flush — request a clean
                // IDR (first configure and real reconfigures both land here;
                // duplicate configs are filtered out upstream in the worker).
                let _ = cmd_tx.send(ControlCommand::RequestIdr);
            }
            Err(err) => {
                // Mark the generation consumed so a poison config does not
                // loop the reconfigure path.
                *configured_gen = generation;
                session_log!("WARN decoder configure failed: {err:?}");
            }
        }
    }
}

/// Decoder thread body; exits when the session shuts down.
pub(crate) fn run_decode_thread(
    shared: Arc<HandleShared>,
    slot: Arc<DecodeSlot>,
    config_slot: Arc<VideoConfigSlot>,
    mut decoder: Box<dyn VideoDecoder>,
    presenter: PresenterFn,
    latency: Arc<LatencyBook>,
    cmd_tx: UnboundedSender<ControlCommand>,
) {
    let mut configured_gen = 0u64;
    // Cooldown bookkeeping for latch-driven IDR requests (the decode-error
    // path below requests unconditionally, matching the web error callback).
    let mut last_idr_request: Option<Instant> = None;
    session_log!(
        "INFO decode thread started backend={}",
        decoder.backend_name()
    );
    while shared.is_running() {
        // Apply pending reconfigurations eagerly (a new parameter set is
        // needed whether or not the latch is engaged).
        sync_config(&mut decoder, &mut configured_gen, &config_slot, &cmd_tx);

        // Await-key gate (web `decodeFrame` first check): while latched,
        // delta frames are discarded *before* FFmpeg — FFmpeg silently
        // renders frame-num gaps as corrupted output, so broken-reference
        // frames must never reach it.
        if slot.is_awaiting_key() {
            let Some((frame, is_key)) = slot.take(SLOT_POLL) else {
                request_idr_throttled(&cmd_tx, &mut last_idr_request);
                continue;
            };
            if !is_key {
                request_idr_throttled(&cmd_tx, &mut last_idr_request);
                continue;
            }
            // Key frame past the gate: flush the decoder's stale DPB before
            // resuming (web marks the chunk `type: 'key'`; FFmpeg's
            // equivalent cleanup is a flush), then unlatch.
            decoder.flush();
            slot.clear_awaiting_key();
            decode_one(&mut decoder, frame, &slot, &presenter, &latency, &cmd_tx);
            continue;
        }

        let Some((frame, _is_key)) = slot.take(SLOT_POLL) else {
            continue;
        };
        decode_one(&mut decoder, frame, &slot, &presenter, &latency, &cmd_tx);
    }
    session_log!("INFO decode thread stopped");
}

/// Feeds one frame to the decoder and presents its output. Decoding failures
/// flush the decoder, latch the awaiting-key gate and request a fresh IDR
/// (web error-callback semantics: `awaitingKeyFrame = true` + `requestIdr`).
fn decode_one(
    decoder: &mut Box<dyn VideoDecoder>,
    frame: WireFrame,
    slot: &DecodeSlot,
    presenter: &PresenterFn,
    latency: &LatencyBook,
    cmd_tx: &UnboundedSender<ControlCommand>,
) {
    let started = Instant::now();
    match decoder.decode(&frame.payload, frame.timestamp_us) {
        Ok(Some(decoded)) => {
            latency.set_decode_ms(started.elapsed().as_secs_f64() * 1000.0);
            let present_started = Instant::now();
            presenter(decoded);
            latency.set_commit_ms(present_started.elapsed().as_secs_f64() * 1000.0);
            latency.note_present(present_started);
        }
        Ok(None) => {}
        Err(err) => {
            session_log!(
                "WARN decode failed ({}): {err:?} — flush + RequestIdr",
                decoder.backend_name()
            );
            decoder.flush();
            slot.latch();
            // Ask the device for a fresh keyframe to resync.
            let _ = cmd_tx.send(ControlCommand::RequestIdr);
        }
    }
}

/// Sends one `RequestIdr` through the command pump, throttled to one request
/// per [`IDR_REQUEST_COOLDOWN`] (web `requestIdrThrottled` semantics —
/// 1000 ms, not the originally proposed 500 ms; shorter cooldowns risk IDR
/// storms under sustained loss).
fn request_idr_throttled(
    cmd_tx: &UnboundedSender<ControlCommand>,
    last_request: &mut Option<Instant>,
) {
    let now = Instant::now();
    if last_request.is_some_and(|last| now.duration_since(last) < IDR_REQUEST_COOLDOWN) {
        return;
    }
    *last_request = Some(now);
    session_log!(
        "WARN decode slot dropped/latched — RequestIdr (cooldown {}ms)",
        IDR_REQUEST_COOLDOWN.as_millis()
    );
    let _ = cmd_tx.send(ControlCommand::RequestIdr);
}
