//! Session construction: threads, shared slots and the public spawn API.

use std::sync::Arc;

use opal_contract::{AudioSink, FrameTransport};
use tokio::sync::mpsc::{unbounded_channel, UnboundedSender};

use crate::audio::run_audio_thread;
use crate::config::{AudioSinkFactory, DecoderFactory, SessionDeps, SessionParams, SessionTuning};
use crate::connector::TransportConnector;
use crate::decode::run_decode_thread;
use crate::error::SessionError;
use crate::handle::{HandleShared, SessionHandle};
use crate::manager::SessionEnvelope;
use crate::slots::{AudioConfigSlot, AudioSlot, DecodeSlot, LatencyBook, VideoConfigSlot};
use crate::worker::{run_worker_thread, WorkerCtx};

/// Spawns a full session lifecycle (worker thread + decode thread + audio
/// thread) without attaching it to a manager's global event stream.
///
/// The session starts in [`SessionState::Connecting`]; the connector is
/// invoked on the worker thread for the initial HELLO and for every
/// reconnect attempt.
///
/// # Errors
///
/// [`SessionError::InvalidParams`] when one of the session threads cannot
/// be spawned.
pub fn spawn_session<T: FrameTransport>(
    params: SessionParams,
    connector: Arc<dyn TransportConnector<T>>,
    deps: SessionDeps,
    tuning: SessionTuning,
) -> Result<SessionHandle, SessionError> {
    spawn_session_with_global(params, connector, deps, tuning, None)
}

/// [`spawn_session`] with a merged global event stream attachment (used by
/// [`SessionManager`](crate::SessionManager)).
pub(crate) fn spawn_session_with_global<T: FrameTransport>(
    params: SessionParams,
    connector: Arc<dyn TransportConnector<T>>,
    deps: SessionDeps,
    tuning: SessionTuning,
    global_tx: Option<UnboundedSender<SessionEnvelope>>,
) -> Result<SessionHandle, SessionError> {
    let id = crate::next_session_id();
    let (events_tx, events_rx) = unbounded_channel();
    let (cmd_tx, cmd_rx) = unbounded_channel();
    let latency = Arc::new(LatencyBook::new());
    let shared = Arc::new(HandleShared::new(
        params.auth_token.clone(),
        latency.clone(),
        tuning.file_budget_bytes,
    ));
    let decode_slot = Arc::new(DecodeSlot::default());
    let video_config = Arc::new(VideoConfigSlot::new());
    let audio_slot = Arc::new(AudioSlot::new(tuning.audio_queue_frames));
    let audio_config = Arc::new(AudioConfigSlot::new());

    // Video decode thread (owns the decoder; VAAPI probe happens inside).
    let decoder_factory = deps
        .decoder_factory
        .unwrap_or_else(default_video_decoder_factory);
    {
        let shared = shared.clone();
        let slot = decode_slot.clone();
        let config_slot = video_config.clone();
        let latency = latency.clone();
        let presenter = deps.presenter.clone();
        let cmd_tx = cmd_tx.clone();
        let spawn_result = std::thread::Builder::new()
            .name(format!("opalcast-decode-{id}"))
            .spawn(move || {
                let decoder = decoder_factory();
                run_decode_thread(
                    shared,
                    slot,
                    config_slot,
                    decoder,
                    presenter,
                    latency,
                    cmd_tx,
                );
            });
        if let Err(err) = spawn_result {
            return Err(SessionError::InvalidParams(format!(
                "decode thread spawn failed: {err}"
            )));
        }
    }

    // Audio thread (rebuilds its pipeline on every AUDIO_CONFIG generation).
    let sink_factory = deps
        .audio_sink_factory
        .unwrap_or_else(default_audio_sink_factory);
    let degrade_after = tuning.audio_error_degrade_after;
    {
        let shared = shared.clone();
        let slot = audio_slot.clone();
        let config_slot = audio_config.clone();
        let spawn_result = std::thread::Builder::new()
            .name(format!("opalcast-audio-{id}"))
            .spawn(move || {
                run_audio_thread(shared, slot, config_slot, sink_factory, degrade_after)
            });
        if let Err(err) = spawn_result {
            return Err(SessionError::InvalidParams(format!(
                "audio thread spawn failed: {err}"
            )));
        }
    }

    // Worker thread with its private current-thread runtime.
    let role = params.role.clone();
    let ctx = WorkerCtx {
        id,
        params,
        tuning,
        connector,
        cmd_rx,
        events_tx,
        global_tx,
        shared: shared.clone(),
        decode_slot,
        video_config,
        audio_slot,
        audio_config,
        latency,
    };
    let spawn_result = std::thread::Builder::new()
        .name(format!("opalcast-session-{id}"))
        .spawn(move || run_worker_thread(ctx));
    if let Err(err) = spawn_result {
        shared.set_state(crate::handle::SessionState::Closed);
        shared.mark_finished();
        return Err(SessionError::InvalidParams(format!(
            "worker thread spawn failed: {err}"
        )));
    }

    Ok(SessionHandle::new(id, role, cmd_tx, events_rx, shared))
}

/// Default [`DecoderFactory`]: the VAAPI-probing decoder that silently falls
/// back to software decoding (`opal-video`).
pub fn default_video_decoder_factory() -> DecoderFactory {
    Arc::new(|| Box::new(opal_video::OpalVideoDecoder::new()))
}

/// Default [`AudioSinkFactory`]: the cpal sink (PipeWire/ALSA auto backend).
pub fn default_audio_sink_factory() -> AudioSinkFactory {
    Arc::new(|| {
        let sink = opal_audio::CpalAudioSink::new()?;
        Ok(Box::new(sink) as Box<dyn AudioSink>)
    })
}
