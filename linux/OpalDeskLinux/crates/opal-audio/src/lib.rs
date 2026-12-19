//! AAC-LC audio decoding and playback for the OpalDesk Linux client.
//!
//! Owner: Agent A (Wave 1) — `docs/LINUX_AGENT_TASK_SPLIT.md` §5.3.
//!
//! Responsibilities:
//!
//! - AudioSpecificConfig parsing (port of the macOS
//!   `AudioSpecificConfig.swift` reference), including the AAC-LC-only
//!   validation that reports `AudioError::Config` for non-LC object types.
//! - [`AacLcDecoder`], a symphonia wrapper turning raw AAC-LC frames (the
//!   payload of OpalCast `AUDIO_FRAME`) into interleaved PCM16.
//! - [`CpalAudioSink`], the cpal-backed
//!   [`AudioSink`](opal_contract::AudioSink) implementation with blocking
//!   backpressure writes (zero jitter buffer), device rate/channel
//!   negotiation, and linear-interpolation resampling when required.
//!
//! Typical session-layer usage:
//!
//! ```no_run
//! use opal_audio::{AacLcDecoder, CpalAudioSink};
//! use opal_contract::{AudioSink, AudioStreamConfig};
//!
//! # fn run(config: AudioStreamConfig, frames: Vec<Vec<u8>>) -> Result<(), opal_contract::AudioError> {
//! let mut decoder = AacLcDecoder::from_stream_config(&config)?;
//! let mut sink = CpalAudioSink::new()?;
//! sink.configure(decoder.sample_rate(), decoder.channels())?;
//! for aac_frame in frames {
//!     let pcm = decoder.decode(&aac_frame)?;
//!     sink.write_pcm16(&pcm)?;
//! }
//! sink.flush();
//! # Ok(())
//! # }
//! ```
//!
//! Backend notes: the default cpal host on Linux is ALSA; PipeWire exposes
//! itself through `pipewire-alsa`, so the default output device routes into
//! the user's real audio stack with no vendor-specific code.

#![forbid(unsafe_code)]
#![deny(missing_docs)]

mod asc;
mod decoder;
mod resample;
mod sink;

pub use asc::{parse_audio_specific_config, AscInfo, AscParseError, AAC_LC_OBJECT_TYPE};
pub use decoder::{AacLcDecoder, AAC_SAMPLES_PER_FRAME};
pub use sink::{CpalAudioSink, MAX_STREAM_RATE, MIN_STREAM_RATE};
