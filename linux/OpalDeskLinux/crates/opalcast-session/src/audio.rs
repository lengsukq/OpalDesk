//! Audio thread: bounded AAC frame queue → AAC-LC decode → [`AudioSink`].
//!
//! Frames are consumed strictly in order (audio must not be reordered). A
//! corrupt frame is logged and skipped; `degrade_after` consecutive decode
//! errors, or a sink failure, degrade audio to *disabled* (sink flushed and
//! released, queue drained) until the next AUDIO_CONFIG rebuilds the
//! pipeline. This matches the task-book policy "连续错误降级为关音频" while
//! keeping the device stream untouched.

use std::sync::Arc;
use std::time::Duration;

use opal_audio::AacLcDecoder;
use opal_contract::{AudioError, AudioSink, AudioStreamConfig};

use crate::config::AudioSinkFactory;
use crate::handle::HandleShared;
use crate::session_log;
use crate::slots::{AudioConfigSlot, AudioSlot};

/// Idle poll timeout while the queue is empty (bounds shutdown latency).
const QUEUE_POLL: Duration = Duration::from_millis(100);
/// Decode-error log throttle (one line per N consecutive errors).
const ERROR_LOG_EVERY: u32 = 10;

/// Audio thread body; exits when the session shuts down.
pub(crate) fn run_audio_thread(
    shared: Arc<HandleShared>,
    slot: Arc<AudioSlot>,
    config_slot: Arc<AudioConfigSlot>,
    sink_factory: AudioSinkFactory,
    degrade_after: u32,
) {
    let mut generation = 0u64;
    let mut decoder: Option<AacLcDecoder> = None;
    let mut sink: Option<Box<dyn AudioSink>> = None;
    let mut active = false;
    let mut consecutive_errors = 0u32;
    let mut error_log_counter = 0u32;

    while shared.is_running() {
        // Rebuild the pipeline whenever the event pump published a new
        // AUDIO_CONFIG generation (also re-arms audio after a degrade).
        let current_gen = config_slot.generation();
        if current_gen != generation {
            generation = current_gen;
            active = false;
            decoder = None;
            sink = None;
            consecutive_errors = 0;
            if let Some(config) = config_slot.get() {
                match build_pipeline(&config, &sink_factory) {
                    Ok((dec, snk)) => {
                        session_log!(
                            "INFO audio pipeline ready rate={} channels={}",
                            dec.sample_rate(),
                            dec.channels()
                        );
                        decoder = Some(dec);
                        sink = Some(snk);
                        active = true;
                    }
                    Err(err) => {
                        session_log!(
                            "WARN audio pipeline init failed (disabled until next AUDIO_CONFIG): {err:?}"
                        );
                    }
                }
            }
        }
        if !active {
            // Not usable right now: still drain the queue so it cannot grow.
            let _ = slot.pop(QUEUE_POLL);
            continue;
        }
        let Some(frame) = slot.pop(QUEUE_POLL) else {
            continue;
        };
        let decode_result = decoder.as_mut().map(|dec| dec.decode(&frame));
        match decode_result {
            Some(Ok(pcm)) => {
                consecutive_errors = 0;
                error_log_counter = 0;
                if pcm.is_empty() {
                    continue;
                }
                let write_result = sink.as_mut().map(|sink| sink.write_pcm16(&pcm));
                if let Some(Err(err)) = write_result {
                    session_log!("WARN audio sink write failed — disabling audio: {err:?}");
                    if let Some(sink) = sink.as_mut() {
                        sink.flush();
                    }
                    sink = None;
                    active = false;
                }
            }
            Some(Err(err)) => {
                consecutive_errors += 1;
                error_log_counter += 1;
                if error_log_counter >= ERROR_LOG_EVERY {
                    error_log_counter = 0;
                    session_log!(
                        "WARN AAC decode errors ({consecutive_errors} consecutive): {err:?}"
                    );
                }
                if consecutive_errors >= degrade_after {
                    session_log!(
                        "WARN {consecutive_errors} consecutive AAC errors — audio disabled \
                         until next AUDIO_CONFIG"
                    );
                    if let Some(sink) = sink.as_mut() {
                        sink.flush();
                    }
                    sink = None;
                    active = false;
                    consecutive_errors = 0;
                }
            }
            None => {} // active without a decoder cannot happen
        }
    }
    session_log!("INFO audio thread stopped");
}

/// Builds one decode + playback pipeline for a stream configuration.
fn build_pipeline(
    config: &AudioStreamConfig,
    sink_factory: &AudioSinkFactory,
) -> Result<(AacLcDecoder, Box<dyn AudioSink>), AudioError> {
    let decoder = AacLcDecoder::from_stream_config(config)?;
    let mut sink = sink_factory()?;
    sink.configure(decoder.sample_rate(), decoder.channels())?;
    Ok((decoder, sink))
}
