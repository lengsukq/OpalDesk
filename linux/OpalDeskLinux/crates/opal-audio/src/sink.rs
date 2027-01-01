//! cpal-backed [`AudioSink`] implementation (PipeWire/ALSA auto-selection).
//!
//! Playback policy (task split document §5.3, mirroring the macOS
//! `AudioStreamPlayer` behaviour where applicable):
//!
//! - **Zero jitter buffer**: `write_pcm16` pushes into a small bounded queue
//!   and blocks with a condvar while the device drains it. The queue only
//!   absorbs device scheduling jitter (2048 frames), it never *deliberately*
//!   accumulates audio.
//! - **Rate negotiation**: the exact stream rate is used when the device
//!   supports it (PipeWire's ALSA plugin accepts arbitrary rates); otherwise
//!   the closest supported rate is chosen and a linear-interpolation
//!   resampler converts (see [`crate::resample`]).
//! - **Channel negotiation**: mono/stereo streams are used as-is when the
//!   device agrees, duplicated (mono -> stereo) or averaged (stereo -> mono)
//!   otherwise; anything more exotic is a config error.
//! - **Underruns** render silence (live-stream semantics) and never stall
//!   the audio callback.
//!
//! Threading note: `cpal::Stream` is deliberately `!Send` on every platform
//! (`NotSendSyncAcrossAllPlatforms`), but the [`AudioSink`] contract
//! requires `Send`. The sink therefore quarantines the stream inside a
//! dedicated audio thread and drives it through a command channel;
//! `configure` sends a `Rebuild` command and blocks on a reply channel. No
//! `unsafe Send` wrappers are involved.

use std::collections::VecDeque;
use std::sync::{Arc, Condvar, Mutex};
use std::thread::JoinHandle;

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{
    BufferSize, FromSample, SampleFormat, SizedSample, Stream, StreamConfig,
    SupportedStreamConfigRange,
};
use opal_contract::{AudioError, AudioSink};

use crate::resample::LinearResampler;

/// Queue capacity in device frames (~42 ms at 48 kHz). Caps the worst-case
/// backpressure latency while giving the callback a multi-period cushion.
const QUEUE_FRAMES: usize = 2048;

/// Smallest stream rate accepted by [`AudioSink::configure`].
pub const MIN_STREAM_RATE: u32 = 8000;
/// Largest stream rate accepted by [`AudioSink::configure`].
pub const MAX_STREAM_RATE: u32 = 192_000;

/// Writer/callback shared queue state.
struct SharedQueue {
    /// Interleaved PCM16 samples pending playback (device channel layout).
    samples: VecDeque<i16>,
    /// Maximum number of interleaved samples the queue accepts.
    capacity: usize,
    /// First device error observed on the callback thread, if any.
    error: Option<String>,
}

/// Type alias for the writer/callback synchronization primitives.
type QueueShared = (Mutex<SharedQueue>, Condvar);

/// Optional channel count conversion applied before resampling.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ChannelConvert {
    /// Duplicate a mono stream to both stereo channels.
    DuplicateMonoToStereo,
    /// Average a stereo stream down to mono.
    AverageStereoToMono,
}

impl ChannelConvert {
    /// Applies the conversion, appending to `out`.
    fn apply(&self, input: &[i16], out: &mut Vec<i16>) {
        match self {
            ChannelConvert::DuplicateMonoToStereo => {
                for &s in input {
                    out.push(s);
                    out.push(s);
                }
            }
            ChannelConvert::AverageStereoToMono => {
                for frame in input.as_chunks::<2>().0 {
                    let avg = (i32::from(frame[0]) + i32::from(frame[1])) / 2;
                    out.push(i16::try_from(avg).unwrap_or(i16::MAX));
                }
            }
        }
    }
}

/// Returns the conversion between the stream layout and the device layout,
/// if one is needed. `plan_output` only ever produces device layouts equal
/// to the stream layout or mono/stereo, so only the 1<->2 cases are
/// reachable beyond the identity.
fn channel_convert(input_channels: u8, device_channels: u8) -> Option<ChannelConvert> {
    match (input_channels, device_channels) {
        (c, d) if c == d => None,
        (1, _) => Some(ChannelConvert::DuplicateMonoToStereo),
        (2, _) => Some(ChannelConvert::AverageStereoToMono),
        (input, device) => unreachable!("unconvertible channel layouts {input} -> {device}"),
    }
}

/// The fully resolved output plan for one `configure` call.
#[derive(Debug, Clone, PartialEq, Eq)]
struct OutputPlan {
    /// Stream configuration handed to `build_output_stream`.
    stream_config: StreamConfig,
    /// Device sample format the stream is built with (`I16` or `F32`).
    sample_format: SampleFormat,
    /// Resampling request (stream rate -> device rate), if any.
    resample: Option<(u32, u32)>,
}

/// Scores one supported device range against the desired stream parameters.
/// Higher is better; `None` means the range cannot serve the request at all.
///
/// Note: cpal models each range with a *fixed* channel count and a rate
/// range, so channel negotiation happens by conversion, not by clamping.
fn score_range(range: &SupportedStreamConfigRange, rate: u32, channels: u8) -> Option<i32> {
    let format_score = match range.sample_format() {
        SampleFormat::I16 => 2,
        SampleFormat::F32 => 1,
        _ => return None,
    };

    let channel_score = match (u16::from(channels), range.channels()) {
        (c, dc) if c == dc => 2,
        (1, 2) | (2, 1) => 1,
        _ => return None,
    };

    let min_rate = range.min_sample_rate().0;
    let max_rate = range.max_sample_rate().0;
    let rate_score = if (min_rate..=max_rate).contains(&rate) {
        2
    } else {
        1
    };

    Some(format_score * 100 + channel_score * 10 + rate_score)
}

/// Picks the best output configuration from the device's supported ranges.
///
/// Deterministic: highest score wins; ties keep the device-reported order.
fn plan_output(
    ranges: &[SupportedStreamConfigRange],
    stream_rate: u32,
    stream_channels: u8,
) -> Result<OutputPlan, AudioError> {
    let mut best: Option<(i32, &SupportedStreamConfigRange)> = None;
    for range in ranges {
        if let Some(score) = score_range(range, stream_rate, stream_channels) {
            if best.is_none_or(|(b, _)| score > b) {
                best = Some((score, range));
            }
        }
    }
    let (_, range) = best.ok_or_else(|| {
        AudioError::Config(format!(
            "no output configuration supports {stream_channels} channel(s) at {stream_rate} Hz (I16/F32)"
        ))
    })?;

    // Rate: use the stream rate when in range, otherwise clamp to the
    // closest supported bound and resample.
    let device_rate = stream_rate
        .clamp(range.min_sample_rate().0, range.max_sample_rate().0)
        .max(1);
    let resample = (device_rate != stream_rate).then_some((stream_rate, device_rate));

    Ok(OutputPlan {
        stream_config: StreamConfig {
            channels: range.channels(),
            sample_rate: cpal::SampleRate(device_rate),
            buffer_size: BufferSize::Default,
        },
        sample_format: range.sample_format(),
        resample,
    })
}

/// Commands accepted by the dedicated audio thread.
enum AudioCommand {
    /// Tear down any current stream and build a new one from `plan`.
    Rebuild {
        /// Output device to open the stream on.
        device: cpal::Device,
        /// Negotiated output plan.
        plan: OutputPlan,
        /// Writer/callback queue the new stream's callback drains.
        shared: Arc<QueueShared>,
        /// Channel the build result is reported on.
        reply: std::sync::mpsc::Sender<Result<(), AudioError>>,
    },
}

/// Handle to the dedicated audio thread owning the cpal stream.
struct AudioThread {
    /// Command channel; dropping it disconnects the thread's receiver and
    /// ends the loop, which drops the owned stream and stops playback.
    commands: Option<std::sync::mpsc::Sender<AudioCommand>>,
    /// Join handle for deterministic teardown.
    join: Option<JoinHandle<()>>,
}

impl AudioThread {
    /// Spawns the audio thread.
    fn spawn() -> Result<Self, AudioError> {
        let (tx, rx) = std::sync::mpsc::channel::<AudioCommand>();
        let join = std::thread::Builder::new()
            .name("opaldesk-audio".into())
            .spawn(move || audio_thread_loop(rx))
            .map_err(|err| AudioError::Backend(format!("failed to spawn audio thread: {err}")))?;
        Ok(Self {
            commands: Some(tx),
            join: Some(join),
        })
    }

    /// Sends a command; fails when the thread has already exited.
    fn send(&self, command: AudioCommand) -> Result<(), AudioError> {
        let tx = self
            .commands
            .as_ref()
            .ok_or_else(|| AudioError::Backend("audio thread is no longer running".into()))?;
        tx.send(command)
            .map_err(|_| AudioError::Backend("audio thread is no longer running".into()))
    }
}

impl Drop for AudioThread {
    fn drop(&mut self) {
        // Dropping the command sender first disconnects the thread's
        // receiver (ending the loop and dropping the owned stream); only
        // then is joining guaranteed to make progress.
        self.commands = None;
        if let Some(join) = self.join.take() {
            let _ = join.join();
        }
    }
}

/// Audio thread main loop: owns the cpal stream for its whole lifetime.
fn audio_thread_loop(rx: std::sync::mpsc::Receiver<AudioCommand>) {
    let mut current: Option<Stream> = None;
    while let Ok(command) = rx.recv() {
        match command {
            AudioCommand::Rebuild {
                device,
                plan,
                shared,
                reply,
            } => {
                // Stop the previous stream before renegotiating; `take()`
                // both reads and clears the slot.
                drop(current.take());
                match build_and_play(&device, &plan, &shared) {
                    Ok(stream) => {
                        current = Some(stream);
                        let _ = reply.send(Ok(()));
                    }
                    Err(err) => {
                        let _ = reply.send(Err(err));
                    }
                }
            }
        }
    }
    // `rx` disconnected (sink dropped): `current` is dropped here, which
    // stops playback.
}

/// Builds and starts an output stream of the plan's sample format.
fn build_and_play(
    device: &cpal::Device,
    plan: &OutputPlan,
    shared: &Arc<QueueShared>,
) -> Result<Stream, AudioError> {
    let stream = match plan.sample_format {
        SampleFormat::I16 => build_stream::<i16>(device, plan, Arc::clone(shared)),
        SampleFormat::F32 => build_stream::<f32>(device, plan, Arc::clone(shared)),
        other => Err(AudioError::Backend(format!(
            "unsupported device sample format {other:?}"
        ))),
    }?;
    stream
        .play()
        .map_err(|err| AudioError::Backend(format!("failed to start output stream: {err}")))?;
    Ok(stream)
}

/// cpal-backed audio output device implementing
/// [`opal_contract::AudioSink`].
///
/// The default cpal host on Linux is ALSA; PipeWire exposes itself through
/// `pipewire-alsa`, so the default device routes into the user's actual
/// audio stack without any vendor-specific code paths.
pub struct CpalAudioSink {
    /// Default output device probed at construction time.
    device: Option<cpal::Device>,
    /// Dedicated thread owning the cpal stream (cpal streams are `!Send`).
    audio: Option<AudioThread>,
    /// Writer/callback shared queue, present once configured.
    shared: Option<Arc<QueueShared>>,
    /// Channel count of the configured *stream* (input side of the
    /// conversion pipeline), i.e. what `configure` was told.
    input_channels: u8,
    /// Channel count of the *device* stream (post-conversion layout).
    device_channels: u8,
    /// Resampler when the device rate differs from the stream rate.
    resampler: Option<LinearResampler>,
    /// Scratch buffer for channel conversion output.
    converted: Vec<i16>,
    /// Scratch buffer for resampler output.
    resampled: Vec<i16>,
}

impl CpalAudioSink {
    /// Probes the default output device.
    ///
    /// Fails eagerly with [`AudioError::Backend`] when the machine has no
    /// output device (headless CI, containers) so callers can disable the
    /// audio path early.
    pub fn new() -> Result<Self, AudioError> {
        let device = default_output_device()?;
        let audio = AudioThread::spawn()?;
        Ok(Self {
            device: Some(device),
            audio: Some(audio),
            shared: None,
            input_channels: 0,
            device_channels: 0,
            resampler: None,
            converted: Vec::new(),
            resampled: Vec::new(),
        })
    }
}

impl AudioSink for CpalAudioSink {
    fn configure(&mut self, sample_rate: u32, channels: u8) -> Result<(), AudioError> {
        // Parameter validation.
        if !(MIN_STREAM_RATE..=MAX_STREAM_RATE).contains(&sample_rate) {
            return Err(AudioError::Config(format!(
                "sample rate {sample_rate} outside supported range {MIN_STREAM_RATE}..{MAX_STREAM_RATE}"
            )));
        }
        if channels == 0 || channels > 8 {
            return Err(AudioError::Config(format!(
                "channel count {channels} outside supported range 1..8"
            )));
        }

        let device = match &self.device {
            Some(device) => device.clone(),
            None => default_output_device()?,
        };

        let ranges: Vec<SupportedStreamConfigRange> = device
            .supported_output_configs()
            .map_err(|err| {
                AudioError::Backend(format!("failed to enumerate output configs: {err}"))
            })?
            .collect();
        let plan = plan_output(&ranges, sample_rate, channels)?;

        // Detach the previous configuration eagerly: the Rebuild command
        // drops the old stream on the audio thread, so the old queue must
        // not accept writes afterwards.
        self.shared = None;
        self.resampler = None;
        self.converted.clear();
        self.resampled.clear();

        // Queue capacity follows the *device* channel count: the queue holds
        // post-conversion/post-resample samples.
        let capacity = QUEUE_FRAMES * usize::from(plan.stream_config.channels);
        let shared = Arc::new((
            Mutex::new(SharedQueue {
                samples: VecDeque::with_capacity(capacity),
                capacity,
                error: None,
            }),
            Condvar::new(),
        ));

        // The cpal stream lives on the dedicated audio thread; wait for the
        // build result before exposing the new configuration.
        let audio = match self.audio.take() {
            Some(audio) => audio,
            None => AudioThread::spawn()?,
        };
        let (reply_tx, reply_rx) = std::sync::mpsc::channel();
        let result = audio
            .send(AudioCommand::Rebuild {
                device,
                plan: plan.clone(),
                shared: Arc::clone(&shared),
                reply: reply_tx,
            })
            .and_then(|_| {
                reply_rx
                    .recv()
                    .map_err(|_| AudioError::Backend("audio thread died while configuring".into()))
                    .and_then(|inner| inner)
            });
        match result {
            Ok(()) => self.audio = Some(audio),
            Err(err) => {
                // The old stream is already torn down; keep the sink in the
                // unconfigured state.
                self.audio = Some(audio);
                self.shared = None;
                return Err(err);
            }
        }

        // The plan only carries a resample request when the device rate
        // differs from the stream rate. The resampler sees the *device*
        // channel layout because conversion runs before resampling.
        let device_channels = u8::try_from(plan.stream_config.channels)
            .map_err(|_| AudioError::Config("device channel count exceeds u8".into()))?;
        self.resampler = match plan.resample {
            Some((from, to)) => Some(LinearResampler::new(from, to, device_channels).ok_or_else(
                || AudioError::Config(format!("cannot resample {from} Hz -> {to} Hz")),
            )?),
            None => None,
        };

        self.input_channels = channels;
        self.device_channels = device_channels;
        self.shared = Some(shared);
        Ok(())
    }

    fn write_pcm16(&mut self, interleaved: &[i16]) -> Result<(), AudioError> {
        let shared = self
            .shared
            .as_ref()
            .ok_or_else(|| AudioError::Config("sink is not configured".into()))?
            .clone();
        let channels = usize::from(self.input_channels);
        if channels == 0 {
            return Err(AudioError::Config("sink is not configured".into()));
        }
        if interleaved.is_empty() {
            return Ok(());
        }
        if !interleaved.len().is_multiple_of(channels) {
            return Err(AudioError::Config(format!(
                "PCM16 block of {} samples is not a multiple of {channels} channel(s)",
                interleaved.len()
            )));
        }

        // Stage 1: channel conversion (writes into device channel layout).
        let converted: &[i16] = match channel_convert(self.input_channels, self.device_channels) {
            None => interleaved,
            Some(convert) => {
                self.converted.clear();
                convert.apply(interleaved, &mut self.converted);
                &self.converted
            }
        };

        // Stage 2: resample to the device rate when needed.
        let device_layout: &[i16] = match &mut self.resampler {
            None => converted,
            Some(resampler) => {
                self.resampled.clear();
                resampler.process(converted, &mut self.resampled);
                &self.resampled
            }
        };

        // Stage 3: push into the device queue with blocking backpressure.
        let (lock, condvar) = &*shared;
        let mut src = device_layout;
        let mut guard = lock
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        while !src.is_empty() {
            if let Some(err) = &guard.error {
                return Err(AudioError::Backend(err.clone()));
            }
            if guard.samples.len() >= guard.capacity {
                guard = condvar
                    .wait(guard)
                    .unwrap_or_else(std::sync::PoisonError::into_inner);
                continue;
            }
            let free = guard.capacity - guard.samples.len();
            let take = free.min(src.len());
            guard.samples.extend(src[..take].iter().copied());
            src = &src[take..];
        }
        Ok(())
    }

    fn flush(&mut self) {
        if let Some(shared) = &self.shared {
            let (lock, condvar) = &**shared;
            let mut guard = lock
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            guard.samples.clear();
            condvar.notify_all();
        }
        if let Some(resampler) = &mut self.resampler {
            resampler.reset();
        }
    }
}

impl Drop for CpalAudioSink {
    fn drop(&mut self) {
        // Wake any writer still blocked on the queue so it never hangs on a
        // sink that is being torn down.
        if let Some(shared) = &self.shared {
            let (lock, condvar) = &**shared;
            if let Ok(mut guard) = lock.lock() {
                guard.error = Some("sink dropped".into());
                condvar.notify_all();
            }
        }
        // Dropping the audio handle ends the thread and stops playback.
        self.audio = None;
    }
}

/// Resolves the platform default output device.
fn default_output_device() -> Result<cpal::Device, AudioError> {
    cpal::default_host()
        .default_output_device()
        .ok_or_else(|| AudioError::Backend("no default audio output device available".into()))
}

/// Builds the cpal output stream for one concrete sample type.
fn build_stream<T>(
    device: &cpal::Device,
    plan: &OutputPlan,
    shared: Arc<QueueShared>,
) -> Result<Stream, AudioError>
where
    T: SizedSample + FromSample<i16>,
{
    let data_shared = Arc::clone(&shared);
    let data_callback = move |data: &mut [T], _info: &cpal::OutputCallbackInfo| {
        let (lock, condvar) = &*data_shared;
        let mut guard = match lock.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        };
        for slot in data.iter_mut() {
            let value = guard.samples.pop_front().unwrap_or(0);
            *slot = T::from_sample(value);
        }
        drop(guard);
        condvar.notify_all();
    };

    let error_shared = Arc::clone(&shared);
    let error_callback = move |err: cpal::StreamError| {
        eprintln!("OPALDESK_LINUX_AUDIO_ERROR: output stream error: {err}");
        let (lock, condvar) = &*error_shared;
        if let Ok(mut guard) = lock.lock() {
            guard.error = Some(format!("output stream error: {err}"));
            condvar.notify_all();
        }
    };

    device
        .build_output_stream::<T, _, _>(&plan.stream_config, data_callback, error_callback, None)
        .map_err(|err| AudioError::Backend(format!("failed to open output stream: {err}")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use cpal::SupportedBufferSize;

    fn range(
        channels: u16,
        min_rate: u32,
        max_rate: u32,
        format: SampleFormat,
    ) -> SupportedStreamConfigRange {
        SupportedStreamConfigRange::new(
            channels,
            cpal::SampleRate(min_rate),
            cpal::SampleRate(max_rate),
            SupportedBufferSize::Range { min: 64, max: 8192 },
            format,
        )
    }

    #[test]
    fn prefers_i16_exact_match() {
        let ranges = vec![
            range(2, 44100, 192000, SampleFormat::F32),
            range(2, 44100, 192000, SampleFormat::I16),
        ];
        let plan = plan_output(&ranges, 48000, 2).expect("plan");
        assert_eq!(plan.sample_format, SampleFormat::I16);
        assert_eq!(plan.stream_config.sample_rate.0, 48000);
        assert_eq!(plan.stream_config.channels, 2);
        assert_eq!(plan.resample, None);
    }

    #[test]
    fn wide_range_pipewire_takes_stream_rate_directly() {
        // pipewire-alsa exposes an arbitrary-rate range.
        let ranges = vec![range(2, 1, 384000, SampleFormat::F32)];
        let plan = plan_output(&ranges, 44100, 2).expect("plan");
        assert_eq!(plan.stream_config.sample_rate.0, 44100);
        assert_eq!(plan.resample, None);
    }

    #[test]
    fn fixed_rate_hw_device_gets_resampled() {
        // Hardware ALSA sink locked to 48 kHz, stereo only.
        let ranges = vec![range(2, 48000, 48000, SampleFormat::I16)];
        let plan = plan_output(&ranges, 44100, 2).expect("plan");
        assert_eq!(plan.stream_config.sample_rate.0, 48000);
        assert_eq!(plan.resample, Some((44100, 48000)));
    }

    #[test]
    fn mono_stream_duplicated_on_stereo_device() {
        let ranges = vec![range(2, 44100, 192000, SampleFormat::I16)];
        let plan = plan_output(&ranges, 48000, 1).expect("plan");
        assert_eq!(plan.stream_config.channels, 2);
        assert_eq!(
            channel_convert(1, 2),
            Some(ChannelConvert::DuplicateMonoToStereo)
        );
    }

    #[test]
    fn stereo_stream_averaged_on_mono_device() {
        let ranges = vec![range(1, 44100, 192000, SampleFormat::I16)];
        let plan = plan_output(&ranges, 48000, 2).expect("plan");
        assert_eq!(plan.stream_config.channels, 1);
        assert_eq!(
            channel_convert(2, 1),
            Some(ChannelConvert::AverageStereoToMono)
        );
    }

    #[test]
    fn matching_layouts_skip_conversion() {
        assert_eq!(channel_convert(2, 2), None);
        assert_eq!(channel_convert(1, 1), None);
    }

    #[test]
    fn exotic_channel_counts_are_rejected() {
        let ranges = vec![range(2, 44100, 192000, SampleFormat::I16)];
        let err = plan_output(&ranges, 48000, 6).expect_err("6-channel must fail");
        assert!(matches!(err, AudioError::Config(_)));
    }

    #[test]
    fn unsupported_formats_are_rejected() {
        let ranges = vec![range(2, 44100, 192000, SampleFormat::U8)];
        assert!(plan_output(&ranges, 48000, 2).is_err());
    }

    #[test]
    fn rate_clamped_when_stream_below_device_minimum() {
        // A device whose minimum rate is 16 kHz gets an 8 kHz stream clamped.
        let ranges = vec![range(2, 16000, 192000, SampleFormat::I16)];
        let plan = plan_output(&ranges, 8000, 2).expect("plan");
        assert_eq!(plan.stream_config.sample_rate.0, 16000);
        assert_eq!(plan.resample, Some((8000, 16000)));
    }

    #[test]
    fn channel_convert_semantics() {
        let mut out = Vec::new();
        ChannelConvert::DuplicateMonoToStereo.apply(&[1, -2, 3], &mut out);
        assert_eq!(out, vec![1, 1, -2, -2, 3, 3]);

        out.clear();
        ChannelConvert::AverageStereoToMono.apply(&[10, 20, -30, -40], &mut out);
        assert_eq!(out, vec![15, -35]);
    }

    #[test]
    fn sink_is_send_per_contract() {
        // The `AudioSink` contract requires `Send`; with the cpal stream
        // quarantined on the audio thread this must hold without unsafe.
        fn assert_send<T: Send>() {}
        assert_send::<CpalAudioSink>();
    }
}
