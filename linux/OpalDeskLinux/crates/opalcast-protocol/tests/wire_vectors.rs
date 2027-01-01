//! Hand-constructed byte vectors pinning the daemon wire format.
//!
//! Every literal below was computed by hand from the Java codecs
//! (`OpalCastProtocol.java`, `OpalCastMediaPayloads.java`,
//! `OpalCastInputPayloads.java`, `OpalCastFilePayloads.java`,
//! `OpalCastSessionPayloads.java`) and cross-checked against
//! `OpalCastClientTestCodec.java`. Both directions are asserted: the encoder
//! must produce the literal bytes, and the decoder must parse them back.

use bytes::Bytes;
use opal_contract::{
    flag, frame_type, AudioCodec, KeyAction, MouseAction, TouchAction, TouchEvent, TouchPointer,
    VideoCodec, WireFrame,
};
use opalcast_protocol::binary_payloads::{
    decode_clipboard_push, decode_file_pull_chunk, decode_key_event, decode_mouse_event,
    decode_ping_pong, decode_resize_config, decode_touch_event, decode_video_config,
    encode_clipboard_push_text, encode_key_event, encode_mouse_event, encode_ping,
    encode_resize_config, encode_touch_event, encode_video_config,
};
use opalcast_protocol::json_payloads::decode_auth_result;
use opalcast_protocol::{encode_frame, FrameDecoder, HEADER_SIZE};

#[test]
fn frame_header_vector() {
    let frame = WireFrame {
        ty: frame_type::VIDEO_FRAME,
        flags: flag::VIDEO_KEYFRAME | flag::VIDEO_CONFIG_INLINE,
        timestamp_us: 123,
        payload: Bytes::from_static(b"0123456789"),
    };
    let expected: Vec<u8> = vec![
        0x4F, 0x50, 0x44, 0x31, // magic "OPD1"
        0x02, // type = VIDEO_FRAME
        0x03, // flags = KEYFRAME | CONFIG_INLINE
        0x00, 0x00, 0x00, 0x0A, // payload length = 10
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x7B, // timestamp = 123
        0x30, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, // "0123456789"
    ];
    assert_eq!(encode_frame(&frame).unwrap(), expected);

    let mut decoder = FrameDecoder::new();
    let decoded = decoder.feed(&expected).unwrap();
    assert_eq!(decoded.len(), 1);
    assert_eq!(decoded[0], frame);
}

#[test]
fn mouse_event_vector() {
    // action=MoveAbs(0), x=100.5, y=50.25, buttons=1, actionButton=0,
    // hScroll=0.0, vScroll=-2.5 — all big-endian.
    let expected: Vec<u8> = vec![
        0x00, 0x42, 0xC9, 0x00, 0x00, // 100.5f32
        0x42, 0x49, 0x00, 0x00, // 50.25f32
        0x00, 0x00, 0x00, 0x01, // buttons = 1
        0x00, 0x00, 0x00, 0x00, // actionButton = 0
        0x00, 0x00, 0x00, 0x00, // hScroll = 0.0
        0xC0, 0x20, 0x00, 0x00, // vScroll = -2.5f32
    ];
    // Guard the hand-computed float bit patterns themselves.
    assert_eq!(100.5f32.to_be_bytes(), [0x42, 0xC9, 0x00, 0x00]);
    assert_eq!(50.25f32.to_be_bytes(), [0x42, 0x49, 0x00, 0x00]);
    assert_eq!((-2.5f32).to_be_bytes(), [0xC0, 0x20, 0x00, 0x00]);

    let event = opal_contract::MouseEvent {
        action: MouseAction::MoveAbs,
        x: 100.5,
        y: 50.25,
        buttons: 1,
        action_button: 0,
        h_scroll: 0.0,
        v_scroll: -2.5,
    };
    assert_eq!(encode_mouse_event(&event), expected);
    assert_eq!(decode_mouse_event(&expected).unwrap(), event);
    assert_eq!(expected.len(), 25);
}

#[test]
fn video_config_vector() {
    // codec=1(H264), 1920x1080, dpi=240, rotation=0, fpsX100=6000,
    // displayMode=0, csd=[67 42 C0 1E].
    let expected: Vec<u8> = vec![
        0x01, // codec = H264
        0x07, 0x80, // width = 1920
        0x04, 0x38, // height = 1080
        0x00, 0xF0, // dpi = 240
        0x00, // rotation = 0
        0x17, 0x70, // fpsX100 = 6000
        0x00, // displayMode = 0 (DEX)
        0x67, 0x42, 0xC0, 0x1E, // csdAnnexB
    ];
    let cfg = opal_contract::VideoStreamConfig {
        codec: VideoCodec::H264,
        width: 1920,
        height: 1080,
        dpi: 240,
        rotation: 0,
        fps_x100: 6000,
        display_mode: 0,
        csd_annexb: vec![0x67, 0x42, 0xC0, 0x1E],
    };
    assert_eq!(encode_video_config(&cfg).unwrap(), expected);
    assert_eq!(decode_video_config(&expected).unwrap(), cfg);
}

#[test]
fn key_event_vector() {
    // action=Down(0), keyCode=AKEYCODE_BACK(4), metaState=SHIFT|CTRL(5), repeat=0.
    let expected: Vec<u8> = vec![
        0x00, 0x00, 0x00, 0x00, 0x04, // androidKeyCode = 4
        0x00, 0x00, 0x00, 0x05, // metaState = 5
        0x00, 0x00, 0x00, 0x00, // repeatCount = 0
    ];
    let event = opal_contract::KeyEvent {
        action: KeyAction::Down,
        android_key_code: 4,
        meta_state: 5,
        repeat_count: 0,
    };
    assert_eq!(encode_key_event(&event), expected);
    assert_eq!(decode_key_event(&expected).unwrap(), event);
    assert_eq!(expected.len(), 13);
}

#[test]
fn resize_config_vector() {
    // w=2560, h=1440, dpi=160, fpsX100=6000, bitrate=12000, mode=1, rot=0.
    let expected: Vec<u8> = vec![
        0x0A, 0x00, // width = 2560
        0x05, 0xA0, // height = 1440
        0x00, 0xA0, // dpi = 160
        0x17, 0x70, // fpsX100 = 6000
        0x00, 0x00, 0x2E, 0xE0, // bitrateKbps = 12000
        0x01, // displayMode = 1 (mirror)
        0x00, // rotation = 0
    ];
    assert_eq!(
        encode_resize_config(2560, 1440, 160, 6000, 12000, 1, 0).unwrap(),
        expected
    );
    let decoded = decode_resize_config(&expected).unwrap();
    // ControlCommand carries no PartialEq in the frozen contract, so the
    // comparison is done field by field.
    match decoded {
        opal_contract::ControlCommand::ResizeConfig {
            width,
            height,
            dpi,
            fps,
            bitrate_kbps,
            display_mode,
            rotation,
        } => assert_eq!(
            (
                width,
                height,
                dpi,
                fps,
                bitrate_kbps,
                display_mode,
                rotation
            ),
            (2560, 1440, 160, 6000, 12000, 1, 0)
        ),
        other => panic!("expected ResizeConfig, got {other:?}"),
    }
    assert_eq!(expected.len(), 14);
}

#[test]
fn ping_vector() {
    let expected: Vec<u8> = vec![0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88];
    assert_eq!(encode_ping(0x1122_3344_5566_7788), expected);
    assert_eq!(decode_ping_pong(&expected).unwrap(), 0x1122_3344_5566_7788);
}

#[test]
fn file_pull_chunk_vector() {
    // transferId=7, flags=START|END(0x05), totalSize=256, name="a.txt",
    // data=[DE AD]. Note: unlike FILE_TRANSFER_CHUNK, name and total size
    // are present on every chunk.
    let expected: Vec<u8> = vec![
        0x00, 0x00, 0x00, 0x07, // transferId = 7
        0x05, // flags = START | END
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, // totalSize = 256
        0x00, 0x05, // nameLen = 5
        0x61, 0x2E, 0x74, 0x78, 0x74, // "a.txt"
        0xDE, 0xAD, // data
    ];
    let chunk = opal_contract::FileChunk {
        transfer_id: 7,
        flags: opalcast_protocol::file_flag::START | opalcast_protocol::file_flag::END,
        file_name: "a.txt".to_owned(),
        total_size: 256,
        data: vec![0xDE, 0xAD],
    };
    assert_eq!(
        opalcast_protocol::binary_payloads::encode_file_pull_chunk(&chunk).unwrap(),
        expected
    );
    assert_eq!(decode_file_pull_chunk(&expected).unwrap(), chunk);
}

#[test]
fn touch_event_vector() {
    // action=PointerDown(5), actionIndex=1, count=2, then two 16-byte pointers.
    let expected: Vec<u8> = vec![
        0x05, // action = POINTER_DOWN
        0x01, // actionIndex = 1
        0x02, // pointerCount = 2
        0x00, 0x00, 0x00, 0x03, // pointerId = 3
        0x3F, 0x00, 0x00, 0x00, // x = 0.5
        0x40, 0x40, 0x00, 0x00, // y = 3.0
        0x3F, 0x80, 0x00, 0x00, // pressure = 1.0
        0x00, 0x00, 0x00, 0x09, // pointerId = 9
        0xBF, 0x00, 0x00, 0x00, // x = -0.5
        0x00, 0x00, 0x00, 0x00, // y = 0.0
        0x3E, 0x80, 0x00, 0x00, // pressure = 0.25
    ];
    assert_eq!(0.5f32.to_be_bytes(), [0x3F, 0x00, 0x00, 0x00]);
    assert_eq!(3.0f32.to_be_bytes(), [0x40, 0x40, 0x00, 0x00]);
    assert_eq!(1.0f32.to_be_bytes(), [0x3F, 0x80, 0x00, 0x00]);
    assert_eq!((-0.5f32).to_be_bytes(), [0xBF, 0x00, 0x00, 0x00]);
    assert_eq!(0.25f32.to_be_bytes(), [0x3E, 0x80, 0x00, 0x00]);

    let event = TouchEvent {
        action: TouchAction::PointerDown,
        action_index: 1,
        pointers: vec![
            TouchPointer {
                pointer_id: 3,
                x: 0.5,
                y: 3.0,
                pressure: 1.0,
            },
            TouchPointer {
                pointer_id: 9,
                x: -0.5,
                y: 0.0,
                pressure: 0.25,
            },
        ],
    };
    assert_eq!(encode_touch_event(&event).unwrap(), expected);
    assert_eq!(decode_touch_event(&expected).unwrap(), event);
    assert_eq!(expected.len(), 3 + 2 * 16);
}

#[test]
fn clipboard_push_text_vector() {
    // seq=0x0102030405060708 + UTF-8 "héllo" (é = C3 A9).
    let expected: Vec<u8> = vec![
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x68, 0xC3, 0xA9, 0x6C, 0x6C,
        0x6F, // "héllo"
    ];
    assert_eq!(
        encode_clipboard_push_text(0x0102_0304_0506_0708, "héllo"),
        expected
    );
    let decoded = decode_clipboard_push(0, &expected).unwrap();
    assert_eq!(decoded.seq, 0x0102_0304_0506_0708);
    assert_eq!(decoded.text, "héllo");
    assert_eq!(decoded.png, None);
}

#[test]
fn auth_result_prefix_json_vector() {
    // Leading ok byte 0x01 followed by the JSON the daemon's
    // encodeAuthResult emits (field set verified by the TestCodec decoder).
    let json = br#"{"ok":true,"authToken":"tok123","permanent":true,"message":"ok","deviceName":"Pixel 9","certFingerprint":"ab12","udpMediaPort":41000,"udpSessionId":777,"udpKeyBase64":"a2V5","udpFecPct":20}"#;
    let mut payload = Vec::with_capacity(1 + json.len());
    payload.push(0x01);
    payload.extend_from_slice(json);
    let decoded = decode_auth_result(&payload).unwrap();
    assert!(decoded.ok);
    assert_eq!(decoded.auth_token, "tok123");
    assert!(decoded.permanent);
    assert_eq!(decoded.message, "ok");
    assert_eq!(decoded.device_name, "Pixel 9");
    assert_eq!(decoded.cert_fingerprint, "ab12");
    let udp = decoded.udp.unwrap();
    assert_eq!(udp.media_port, 41000);
    assert_eq!(udp.session_id, 777);
    assert_eq!(udp.key_base64, "a2V5");
    assert_eq!(udp.fec_pct, 20);
}

#[test]
fn audio_config_vector() {
    // codec=1(AAC-LC), sampleRate=48000, channels=2, asc=[12 10].
    let expected: Vec<u8> = vec![
        0x01, 0x00, 0x00, 0xBB, 0x80, // sampleRate = 48000
        0x02, // channels = 2
        0x12, 0x10, // audioSpecificConfig
    ];
    let cfg = opal_contract::AudioStreamConfig {
        codec: AudioCodec::AacLc,
        sample_rate: 48_000,
        channels: 2,
        audio_specific_config: vec![0x12, 0x10],
    };
    assert_eq!(
        opalcast_protocol::binary_payloads::encode_audio_config(&cfg),
        expected
    );
    assert_eq!(
        opalcast_protocol::binary_payloads::decode_audio_config(&expected).unwrap(),
        cfg
    );
}

#[test]
fn frame_decoder_rejects_bad_magic_with_the_observed_bytes() {
    let mut header = vec![b'B', b'A', b'D', b'!'];
    header.extend_from_slice(&[0u8; HEADER_SIZE - 4]);
    let mut decoder = FrameDecoder::new();
    let err = decoder.feed(&header).unwrap_err();
    assert_eq!(err, opalcast_protocol::ProtocolError::BadMagic(*b"BAD!"));
    assert_eq!(decoder.buffered_len(), 0);
    // The decoder recovered: a good frame after the reset decodes fine.
    let good = encode_frame(&WireFrame {
        ty: frame_type::PING,
        flags: 0,
        timestamp_us: 1,
        payload: Bytes::from(encode_ping(2)),
    })
    .unwrap();
    assert_eq!(decoder.feed(&good).unwrap().len(), 1);
}
