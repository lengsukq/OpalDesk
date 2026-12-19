//! Device-dependent integration assertions.
//!
//! Every test self-skips when no audio output device is reachable (headless
//! CI, containers, WSL without pulse/pipewire bridges), as permitted by task
//! split document §5.3 ("无声卡环境 skip 集成断言"). Skip notices use the
//! `OPALDESK_LINUX_AUDIO_TEST_SKIP` marker so CI logs are greppable.

use opal_audio::{AacLcDecoder, CpalAudioSink};
use opal_contract::{AudioCodec, AudioSink, AudioStreamConfig};

/// Marker emitted when the machine has no usable output device.
const SKIP: &str = "OPALDESK_LINUX_AUDIO_TEST_SKIP:";

/// Returns a freshly probed sink, or `None` when the environment has no
/// audio output device (the caller skips the test).
fn sink_or_skip() -> Option<CpalAudioSink> {
    match CpalAudioSink::new() {
        Ok(sink) => Some(sink),
        Err(err) => {
            println!("{SKIP} no output device: {err:?}");
            None
        }
    }
}

/// Plays synthesized tones through the real device: 48 kHz stereo, then a
/// reconfigure to 44.1 kHz mono (exercising channel duplication plus, on
/// fixed-rate hardware, resampling). Blocking writes pace to real-time, so
/// the test takes ~300 ms on machines with a device.
#[test]
fn sink_plays_tone_when_device_present() {
    let Some(mut sink) = sink_or_skip() else {
        return;
    };

    let rate = 48000u32;
    let channels = 2u8;
    let frames = (rate * 150 / 1000) as usize;
    let mut pcm = Vec::with_capacity(frames * usize::from(channels));
    for i in 0..frames {
        let t = f64::from(i as u32) / f64::from(rate);
        let s = (8000.0 * (2.0 * std::f64::consts::PI * 440.0 * t).sin()) as i16;
        pcm.push(s);
        pcm.push(s);
    }

    sink.configure(rate, channels)
        .expect("configure 48 kHz stereo");
    sink.write_pcm16(&pcm).expect("write tone");
    sink.flush();

    // Reconfigure to a different rate/channels to cover renegotiation; a
    // mono 44.1 kHz block must be accepted (duplicated and, on fixed-rate
    // hardware, resampled as the device requires).
    let mut mono_44100 = Vec::with_capacity(4410);
    for i in 0..4410 {
        let t = f64::from(i as u32) / 44100.0;
        mono_44100.push((6000.0 * (2.0 * std::f64::consts::PI * 440.0 * t).sin()) as i16);
    }
    sink.configure(44100, 1).expect("reconfigure 44.1 kHz mono");
    sink.write_pcm16(&mono_44100).expect("write mono tone");
    sink.flush();
}

/// Invalid configure parameters must be rejected with `AudioError::Config`
/// even on a working device; writes before configure must not panic.
#[test]
fn sink_rejects_invalid_parameters() {
    let Some(mut sink) = sink_or_skip() else {
        return;
    };
    assert!(matches!(
        sink.configure(0, 2),
        Err(opal_contract::AudioError::Config(_))
    ));
    assert!(matches!(
        sink.configure(48000, 0),
        Err(opal_contract::AudioError::Config(_))
    ));
    assert!(matches!(
        sink.configure(192_001, 2),
        Err(opal_contract::AudioError::Config(_))
    ));
    assert!(matches!(
        sink.write_pcm16(&[0, 0]),
        Err(opal_contract::AudioError::Config(_))
    ));
    // Odd sample count for a stereo stream.
    sink.configure(48000, 2).expect("configure");
    assert!(matches!(
        sink.write_pcm16(&[0, 0, 0]),
        Err(opal_contract::AudioError::Config(_))
    ));
}

/// End-to-end session-layer rehearsal: decode one raw AAC frame from the
/// deterministic ffmpeg fixture (see `src/decoder.rs`) and hand the PCM16
/// block to the sink. Skips only the sink half when no device exists.
#[test]
fn decoder_output_feeds_sink() {
    let cfg = AudioStreamConfig {
        codec: AudioCodec::AacLc,
        sample_rate: 48000,
        channels: 2,
        audio_specific_config: vec![0x11, 0x90],
    };
    let mut decoder = AacLcDecoder::from_stream_config(&cfg).expect("decoder");
    let pcm = decoder
        .decode(&fixture_first_frame())
        .expect("decode fixture frame");
    assert_eq!(pcm.len() % 2, 0, "stereo interleaved output");
    assert!(!pcm.is_empty(), "decoded samples for one AAC frame");

    let Some(mut sink) = sink_or_skip() else {
        return;
    };
    sink.configure(decoder.sample_rate(), decoder.channels())
        .expect("configure");
    sink.write_pcm16(&pcm).expect("write decoded pcm");
    sink.flush();
}

/// First raw AAC frame of the deterministic ffmpeg fixture (generated and
/// documented in `src/decoder.rs`); duplicated here so the integration test
/// is standalone.
fn fixture_first_frame() -> Vec<u8> {
    vec![
        0xde, 0x02, 0x00, 0x4c, 0x61, 0x76, 0x63, 0x36, 0x32, 0x2e, 0x32, 0x38, 0x2e, 0x31, 0x30,
        0x32, 0x00, 0x42, 0x50, 0x1f, 0xff, 0xff, 0xe0, 0x0a, 0x86, 0x8a, 0x1b, 0x4c, 0xc1, 0xd1,
        0x2b, 0xae, 0xeb, 0x8a, 0xad, 0xf8, 0xf7, 0xfb, 0xfb, 0x75, 0x77, 0x32, 0x49, 0x23, 0xb6,
        0x2d, 0x3f, 0x7b, 0x81, 0x9d, 0x9f, 0x1c, 0x19, 0xd9, 0xe9, 0x92, 0x99, 0x29, 0x91, 0xab,
        0x6a, 0xd3, 0x31, 0x0a, 0x8c, 0x4e, 0xa6, 0x76, 0x79, 0x9d, 0x9e, 0x67, 0x69, 0x1a, 0x46,
        0x91, 0x9d, 0x81, 0x81, 0x81, 0x81, 0x81, 0x91, 0x03, 0x03, 0x1b, 0x36, 0x6c, 0xd8, 0x32,
        0x24, 0x52, 0x9b, 0x37, 0x2c, 0xb2, 0x4d, 0x24, 0xd2, 0x4d, 0x24, 0xd2, 0x4d, 0x54, 0xd5,
        0x4d, 0x55, 0x15, 0x03, 0x7d, 0x37, 0x87, 0x44, 0xae, 0xbb, 0xae, 0x2a, 0xb7, 0xe3, 0xdf,
        0xef, 0xed, 0xd5, 0xdc, 0xc9, 0x24, 0x8e, 0xd8, 0xb4, 0x5c, 0x00, 0x00, 0x00, 0x00, 0x00,
        0x01, 0xc0,
    ]
}
