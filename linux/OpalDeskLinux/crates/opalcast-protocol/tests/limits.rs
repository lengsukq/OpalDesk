//! Resource limits and error-path coverage: the 16 MiB payload cap, the
//! 8 MiB clipboard PNG cap, the 16-pointer touch cap, and truncated binary
//! payload rejection.

use bytes::Bytes;
use opal_contract::{file_flag, frame_type, TouchAction, TouchEvent, TouchPointer, WireFrame};
use opalcast_protocol::binary_payloads::{
    decode_clipboard_push, decode_file_pull_chunk, decode_file_transfer_ack,
    decode_file_transfer_chunk, decode_image_clipboard_input, decode_mouse_event, decode_ping_pong,
    decode_system_action, decode_text_input, decode_touch_event, encode_image_clipboard_input,
    encode_touch_event, MAX_CLIPBOARD_IMAGE_BYTES, MAX_TOUCH_POINTERS,
};
use opalcast_protocol::{encode_frame, FrameDecoder, ProtocolError, MAX_PAYLOAD_LEN};

fn oversized_header(len: u32) -> Vec<u8> {
    let mut bytes = Vec::with_capacity(18);
    bytes.extend_from_slice(b"OPD1");
    bytes.push(frame_type::VIDEO_FRAME);
    bytes.push(0);
    bytes.extend_from_slice(&len.to_be_bytes());
    bytes.extend_from_slice(&0u64.to_be_bytes());
    bytes
}

#[test]
fn encode_frame_rejects_payloads_above_16mib() {
    let frame = WireFrame {
        ty: frame_type::VIDEO_FRAME,
        flags: 0,
        timestamp_us: 0,
        payload: Bytes::from(vec![0u8; MAX_PAYLOAD_LEN + 1]),
    };
    assert_eq!(
        encode_frame(&frame).unwrap_err(),
        ProtocolError::PayloadTooLarge(MAX_PAYLOAD_LEN + 1)
    );
}

#[test]
fn decoder_rejects_16mib_plus_one_header_immediately() {
    let mut decoder = FrameDecoder::new();
    let err = decoder
        .feed(&oversized_header(MAX_PAYLOAD_LEN as u32 + 1))
        .unwrap_err();
    assert_eq!(err, ProtocolError::PayloadTooLarge(MAX_PAYLOAD_LEN + 1));
    assert_eq!(decoder.buffered_len(), 0);
}

#[test]
fn decoder_rejects_uint32_max_length_like_the_daemon() {
    // Java test twin: testRejectNegativeSignedUint32PayloadLen (0xFFFFFFFF).
    let mut decoder = FrameDecoder::new();
    let err = decoder.feed(&oversized_header(0xFFFF_FFFF)).unwrap_err();
    assert_eq!(err, ProtocolError::PayloadTooLarge(u32::MAX as usize));
}

#[test]
fn decoder_accepts_exactly_16mib_length_without_allocating() {
    // Daemon parity: the limit comparison is `>`, so exactly 16 MiB is
    // legal on the wire. Only the header is fed here (no 16 MiB payload
    // allocation); the decoder must stay in its waiting state.
    let mut decoder = FrameDecoder::new();
    let frames = decoder
        .feed(&oversized_header(MAX_PAYLOAD_LEN as u32))
        .unwrap();
    assert!(frames.is_empty());
    assert_eq!(decoder.buffered_len(), 18);
    // One payload byte is still not a complete frame.
    assert!(decoder.feed(&[0x00]).unwrap().is_empty());
    assert_eq!(decoder.buffered_len(), 19);
}

#[test]
fn image_clipboard_caps_png_at_8mib() {
    let png = vec![0u8; MAX_CLIPBOARD_IMAGE_BYTES + 1];
    assert_eq!(
        encode_image_clipboard_input(1, 0, &png).unwrap_err(),
        ProtocolError::PayloadTooLarge(MAX_CLIPBOARD_IMAGE_BYTES + 1)
    );
    assert!(encode_image_clipboard_input(1, 0, &vec![0u8; MAX_CLIPBOARD_IMAGE_BYTES]).is_ok());

    let decode_payload = vec![0u8; 9 + MAX_CLIPBOARD_IMAGE_BYTES + 1];
    assert!(decode_image_clipboard_input(&decode_payload).is_err());
    assert!(decode_clipboard_push(
        opalcast_protocol::flag::CLIPBOARD_IMAGE_PNG,
        &vec![0u8; 8 + MAX_CLIPBOARD_IMAGE_BYTES + 1]
    )
    .is_err());
}

#[test]
fn touch_pointer_count_is_capped_at_16() {
    let pointers: Vec<TouchPointer> = (0..=MAX_TOUCH_POINTERS)
        .map(|i| TouchPointer {
            pointer_id: i as u32,
            x: 0.0,
            y: 0.0,
            pressure: 1.0,
        })
        .collect();
    let event = TouchEvent {
        action: TouchAction::Move,
        action_index: 0,
        pointers,
    };
    assert!(encode_touch_event(&event).is_err());
    assert!(encode_touch_event(&TouchEvent {
        action: TouchAction::Move,
        action_index: 0,
        pointers: event.pointers[..MAX_TOUCH_POINTERS].to_vec(),
    })
    .is_ok());

    // A hand-crafted count byte of 17 is rejected by the decoder too.
    let mut evil = vec![0x02, 0x00, 17];
    evil.extend(std::iter::repeat_n(0u8, 17 * 16));
    let err = decode_touch_event(&evil).unwrap_err();
    assert!(matches!(err, ProtocolError::Invalid(_)));
}

#[test]
fn touch_truncated_pointer_array_is_rejected() {
    // Header claims 2 pointers but only 1.5 arrive.
    let mut evil = vec![0x02, 0x00, 2];
    evil.extend(std::iter::repeat_n(0u8, 16 + 8));
    assert!(decode_touch_event(&evil).is_err());
}

#[test]
fn truncated_binary_payloads_error_instead_of_panicking() {
    assert!(decode_mouse_event(&[0u8; 24]).is_err());
    assert!(decode_mouse_event(&Vec::new()).is_err());
    assert!(decode_touch_event(&[0u8; 2]).is_err());
    assert!(decode_text_input(&[0u8; 8]).is_err());
    assert!(decode_image_clipboard_input(&[0u8; 8]).is_err());
    assert!(decode_clipboard_push(0, &[0u8; 7]).is_err());
    assert!(decode_file_transfer_chunk(&[0u8; 4]).is_err());
    assert!(decode_file_pull_chunk(&[0u8; 14]).is_err());
    assert!(decode_file_transfer_ack(&[0u8; 4]).is_err());
    assert!(decode_ping_pong(&[0u8; 7]).is_err());
    assert!(decode_ping_pong(&Vec::new()).is_err());
    assert!(decode_system_action(&[0u8; 4]).is_err());
    assert!(opalcast_protocol::binary_payloads::decode_video_config(&[0u8; 10]).is_err());
    assert!(opalcast_protocol::binary_payloads::decode_audio_config(&[0u8; 5]).is_err());
    assert!(opalcast_protocol::binary_payloads::decode_resize_config(&[0u8; 13]).is_err());

    // Structured truncation inside START chunks.
    let start_without_name_len = {
        let mut bytes = Vec::new();
        bytes.extend_from_slice(&7u32.to_be_bytes());
        bytes.push(file_flag::START);
        bytes
    };
    assert!(decode_file_transfer_chunk(&start_without_name_len).is_err());
    let start_truncated = {
        let mut bytes = Vec::new();
        bytes.extend_from_slice(&7u32.to_be_bytes());
        bytes.push(file_flag::START);
        bytes.extend_from_slice(&5u16.to_be_bytes());
        bytes.extend_from_slice(b"ab");
        bytes.extend_from_slice(&0u64.to_be_bytes());
        bytes
    };
    assert!(decode_file_transfer_chunk(&start_truncated).is_err());
    let pull_truncated_name = {
        let mut bytes = Vec::new();
        bytes.extend_from_slice(&7u32.to_be_bytes());
        bytes.push(file_flag::DATA);
        bytes.extend_from_slice(&0u64.to_be_bytes());
        bytes.extend_from_slice(&9u16.to_be_bytes());
        bytes.extend_from_slice(b"abc");
        bytes
    };
    assert!(decode_file_pull_chunk(&pull_truncated_name).is_err());
}

#[test]
fn unknown_video_and_audio_codec_ids_are_rejected() {
    let mut video = vec![
        3u8, 0x07, 0x80, 0x04, 0x38, 0x00, 0xF0, 0x00, 0x17, 0x70, 0x00,
    ];
    video.push(0x00);
    assert!(opalcast_protocol::binary_payloads::decode_video_config(&video).is_err());
    let mut audio = vec![9u8];
    audio.extend_from_slice(&48000u32.to_be_bytes());
    audio.push(2);
    assert!(opalcast_protocol::binary_payloads::decode_audio_config(&audio).is_err());
}

#[test]
fn file_name_longer_than_uint16_is_rejected() {
    let chunk = opal_contract::FileChunk {
        transfer_id: 1,
        flags: file_flag::START,
        file_name: "x".repeat(0x1_0000),
        total_size: 0,
        data: Vec::new(),
    };
    assert!(opalcast_protocol::binary_payloads::encode_file_transfer_chunk(&chunk).is_err());
    assert!(opalcast_protocol::binary_payloads::encode_file_pull_chunk(&chunk).is_err());
}

#[test]
fn error_display_is_human_readable() {
    assert_eq!(
        ProtocolError::BadMagic([0x42, 0x41, 0x44, 0x21]).to_string(),
        "invalid OPD1 magic: [42, 41, 44, 21]"
    );
    assert_eq!(
        ProtocolError::PayloadTooLarge(17_000_000).to_string(),
        "payload exceeds 16 MiB limit: 17000000 bytes"
    );
    assert_eq!(
        ProtocolError::Truncated {
            expected_min: 25,
            actual: 3
        }
        .to_string(),
        "payload truncated: need at least 25 bytes, got 3"
    );
    assert_eq!(
        ProtocolError::Invalid("boom".to_owned()).to_string(),
        "invalid payload: boom"
    );
}
