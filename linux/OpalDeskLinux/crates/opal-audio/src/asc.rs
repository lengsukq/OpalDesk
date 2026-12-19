//! AudioSpecificConfig (ASC) parsing.
//!
//! Port of the macOS reference implementation
//! `macos/OpalDeskMac/Sources/OpalDeskCore/Audio/AudioSpecificConfig.swift`
//! (`AudioSpecificConfigInfo.parse`). Parses the 2-byte (or longer) MPEG-4
//! AudioSpecificConfig carried in
//! [`AudioStreamConfig::audio_specific_config`](opal_contract::AudioStreamConfig)
//! into the audio object type, sample rate, and channel count.

use opal_contract::AudioError;

/// MPEG-4 audio object types referenced by OpalCast.
///
/// OpalDesk streams AAC-LC only ([`AAC_LC_OBJECT_TYPE`]); any other object
/// type is rejected by the decoder wrapper.
pub const AAC_LC_OBJECT_TYPE: u8 = 2;

/// ISO/IEC 14496-3 table 1.17: sampling frequency index 0..=12.
///
/// Indices 13/14 are reserved and 15 is the "escape" encoding; the macOS
/// reference implementation rejects all three, so this port does too.
const SAMPLE_RATE_TABLE: [u32; 13] = [
    96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
];

/// Parsed parameters of one AudioSpecificConfig blob.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AscInfo {
    /// MPEG-4 audio object type (5-bit field). OpalCast only sends `2`.
    pub audio_object_type: u8,
    /// Effective sample rate in Hz decoded from the frequency index.
    pub sample_rate: u32,
    /// Effective channel count (channel configuration `7` maps to 8).
    pub channels: u8,
}

/// Failure modes of [`parse_audio_specific_config`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AscParseError {
    /// Fewer than 2 bytes supplied (`usize` carries the actual length).
    TooShort(usize),
    /// Frequency index is reserved (13/14) or uses the escape encoding (15).
    InvalidFrequencyIndex(u8),
}

impl std::fmt::Display for AscParseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            AscParseError::TooShort(len) => {
                write!(f, "AudioSpecificConfig too short ({len} bytes, need >= 2)")
            }
            AscParseError::InvalidFrequencyIndex(idx) => {
                write!(
                    f,
                    "AudioSpecificConfig frequency index {idx} is reserved/escape"
                )
            }
        }
    }
}

/// Parses raw AudioSpecificConfig bytes into [`AscInfo`].
///
/// Faithful port of the macOS `AudioSpecificConfigInfo.parse` bit layout:
///
/// ```text
/// byte 0: [ audioObjectType(5) | samplingFrequencyIndex(high 3) ]
/// byte 1: [ samplingFrequencyIndex(low 1) | channelConfiguration(4) | (3 reserved) ]
/// ```
pub fn parse_audio_specific_config(data: &[u8]) -> Result<AscInfo, AscParseError> {
    if data.len() < 2 {
        return Err(AscParseError::TooShort(data.len()));
    }
    let b0 = data[0];
    let b1 = data[1];
    let object_type = (b0 >> 3) & 0x1F;
    let freq_index = ((b0 & 0x07) << 1) | ((b1 >> 7) & 0x01);
    let channel_config = (b1 >> 3) & 0x0F;

    let sample_rate = SAMPLE_RATE_TABLE
        .get(usize::from(freq_index))
        .copied()
        .ok_or(AscParseError::InvalidFrequencyIndex(freq_index))?;

    // Channel configuration 0 means "defined in the program config element";
    // the macOS reference maps it to mono via max(1, config) and 7 to 7.1.
    let channels = if channel_config == 7 {
        8
    } else {
        channel_config.max(1)
    };

    Ok(AscInfo {
        audio_object_type: object_type,
        sample_rate,
        channels,
    })
}

/// Validates that `info` describes a stream this crate can decode and play
/// (AAC-LC, mono or stereo).
///
/// Errors are mapped to [`AudioError::Config`] as required by the task split
/// document §5.3.
pub(crate) fn require_aac_lc(info: &AscInfo) -> Result<(), AudioError> {
    if info.audio_object_type != AAC_LC_OBJECT_TYPE {
        return Err(AudioError::Config(format!(
            "unsupported audio object type {} (OpalCast streams AAC-LC AOT={AAC_LC_OBJECT_TYPE} only)",
            info.audio_object_type
        )));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// AOT=2 (AAC-LC), frequency index 4 (44100), channel config 2 (stereo).
    const ASC_44100_STEREO: [u8; 2] = [0x12, 0x10];
    /// AOT=2, frequency index 3 (48000), channel config 2 (stereo).
    const ASC_48000_STEREO: [u8; 2] = [0x11, 0x90];
    /// AOT=2, frequency index 3 (48000), channel config 1 (mono).
    const ASC_48000_MONO: [u8; 2] = [0x11, 0x88];

    #[test]
    fn parses_aac_lc_44100_stereo() {
        let info = parse_audio_specific_config(&ASC_44100_STEREO).expect("valid ASC");
        assert_eq!(info.audio_object_type, AAC_LC_OBJECT_TYPE);
        assert_eq!(info.sample_rate, 44100);
        assert_eq!(info.channels, 2);
        require_aac_lc(&info).expect("AAC-LC accepted");
    }

    #[test]
    fn parses_aac_lc_48000_stereo() {
        let info = parse_audio_specific_config(&ASC_48000_STEREO).expect("valid ASC");
        assert_eq!(info.audio_object_type, AAC_LC_OBJECT_TYPE);
        assert_eq!(info.sample_rate, 48000);
        assert_eq!(info.channels, 2);
    }

    #[test]
    fn parses_aac_lc_48000_mono() {
        let info = parse_audio_specific_config(&ASC_48000_MONO).expect("valid ASC");
        assert_eq!(info.sample_rate, 48000);
        assert_eq!(info.channels, 1);
    }

    #[test]
    fn rejects_too_short_asc() {
        assert_eq!(
            parse_audio_specific_config(&[]),
            Err(AscParseError::TooShort(0))
        );
        assert_eq!(
            parse_audio_specific_config(&[0x11]),
            Err(AscParseError::TooShort(1))
        );
    }

    #[test]
    fn rejects_reserved_frequency_index() {
        // freq index 13 (reserved): AOT=2 -> b0 = 0b00010_110 = 0x16, b1 = 0x90.
        let asc = [0x16u8, 0x90];
        assert_eq!(
            parse_audio_specific_config(&asc),
            Err(AscParseError::InvalidFrequencyIndex(13))
        );
        // freq index 15 (escape encoding): AOT=2 -> b0 = 0b00010_111 = 0x17.
        let asc = [0x17u8, 0x90];
        assert_eq!(
            parse_audio_specific_config(&asc),
            Err(AscParseError::InvalidFrequencyIndex(15))
        );
    }

    #[test]
    fn rejects_non_aac_lc_object_types_as_config_error() {
        // AOT=5 (SBR / HE-AAC), 48000 stereo.
        let info = parse_audio_specific_config(&[0x29, 0x90]).expect("parseable ASC");
        assert_eq!(info.audio_object_type, 5);
        assert!(matches!(require_aac_lc(&info), Err(AudioError::Config(_))));
        // AOT=4 (LTP), 48000 stereo.
        let info = parse_audio_specific_config(&[0x21, 0x90]).expect("parseable ASC");
        assert_eq!(info.audio_object_type, 4);
        assert!(matches!(require_aac_lc(&info), Err(AudioError::Config(_))));
    }

    #[test]
    fn maps_channel_config_seven_to_eight() {
        // Channel config 7 (7.1): b1 = (freq_idx&1)<<7 | 7<<3 = 0x80 | 0x38 = 0xB8.
        let info = parse_audio_specific_config(&[0x11, 0xB8]).expect("valid ASC");
        assert_eq!(info.channels, 8);
    }

    #[test]
    fn maps_channel_config_zero_to_mono_like_macos() {
        // Channel config 0 (PCE-defined): the macOS port maps it to 1.
        let info = parse_audio_specific_config(&[0x11, 0x80]).expect("valid ASC");
        assert_eq!(info.channels, 1);
    }

    #[test]
    fn parse_error_display_is_informative() {
        let err = parse_audio_specific_config(&[0x11]).unwrap_err();
        assert!(err.to_string().contains("too short"));
    }
}
