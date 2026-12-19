//! Roundtrip coverage: every payload encodes and decodes back to the exact
//! contract model, plus the `ControlCommand` → frame mapping and the
//! streaming frame decoder behavior.

use bytes::Bytes;
use opal_contract::{
    file_flag, flag, frame_type, AppEntry, AudioCodec, AudioStreamConfig, AuthInfo,
    ClipboardPayload, ControlCommand, DeviceStateInfo, FileChunk, FileOpRequest, HelloInfo,
    KeyAction, KeyEvent, MouseAction, MouseEvent, TouchAction, TouchEvent, TouchPointer, UdpOffer,
    VideoCodec, VideoStreamConfig, WindowActionCmd, WireFrame,
};
use opalcast_protocol::binary_payloads::{
    decode_audio_config, decode_clipboard_push, decode_file_pull_chunk, decode_file_transfer_ack,
    decode_file_transfer_chunk, decode_image_clipboard_input, decode_key_event, decode_mouse_event,
    decode_ping_pong, decode_resize_config, decode_system_action, decode_text_input,
    decode_touch_event, decode_video_config, encode_audio_config, encode_clipboard_push_image,
    encode_clipboard_push_text, encode_file_pull_chunk, encode_file_transfer_ack,
    encode_file_transfer_chunk, encode_image_clipboard_input, encode_key_event, encode_mouse_event,
    encode_ping, encode_resize_config, encode_system_action, encode_text_input, encode_touch_event,
    encode_video_config,
};
use opalcast_protocol::control::{encode_control, FRAME_TYPE_FILE_OP_REQUEST};
use opalcast_protocol::frame::HEADER_SIZE;
use opalcast_protocol::json_payloads::{
    decode_app_list, decode_auth_result, decode_device_state, decode_file_op_request, decode_hello,
    decode_ime_request, decode_window_action, encode_app_list, encode_auth_result,
    encode_device_state, encode_file_op_request, encode_hello, encode_ime_request,
    encode_window_action,
};
use opalcast_protocol::FrameDecoder;

fn sample_hello() -> HelloInfo {
    HelloInfo {
        client_name: "OpalDesk Linux".to_owned(),
        client_id: "linux-001".to_owned(),
        preferred_codec: "h264".to_owned(),
        width: 2560,
        height: 1440,
        dpi: 160,
        fps: 120,
        bitrate_kbps: 20000,
        display_mode: 1,
        audio_enabled: true,
        auth_token: "tok-abc".to_owned(),
        pin_code: "1234".to_owned(),
        transport_hint: "wifi_tls".to_owned(),
        session_role: "standalone_app".to_owned(),
        app_package: "com.example.app".to_owned(),
        app_activity: "com.example.app.MainActivity".to_owned(),
        client_platform: "linux".to_owned(),
        app_user_id: 10,
        udp_media_port: 41000,
        udp_fec_pct: 20,
    }
}

#[test]
fn hello_roundtrip() {
    let decoded = decode_hello(&encode_hello(&sample_hello())).unwrap();
    assert_eq!(decoded, sample_hello());
    assert_eq!(decoded.client_platform, "linux");
}

#[test]
fn auth_result_roundtrip_without_udp() {
    let info = AuthInfo {
        ok: true,
        auth_token: "tok-123".to_owned(),
        message: "welcome".to_owned(),
        device_name: "Xiaomi 15 Ultra".to_owned(),
        cert_fingerprint: "aa:bb".to_owned(),
        permanent: true,
        udp: None,
    };
    assert_eq!(
        decode_auth_result(&encode_auth_result(&info)).unwrap(),
        info
    );
}

#[test]
fn auth_result_roundtrip_with_udp() {
    let info = AuthInfo {
        ok: true,
        auth_token: "tok-123".to_owned(),
        message: String::new(),
        device_name: "Pixel 9".to_owned(),
        cert_fingerprint: "cc:dd".to_owned(),
        permanent: false,
        udp: Some(UdpOffer {
            media_port: 41000,
            session_id: 0x1234_5678,
            key_base64: "a2V5".to_owned(),
            fec_pct: 20,
        }),
    };
    assert_eq!(
        decode_auth_result(&encode_auth_result(&info)).unwrap(),
        info
    );
}

#[test]
fn auth_result_udp_offer_with_zero_port_encodes_as_absent() {
    // Daemon parity: the UDP block is only emitted when mediaPort > 0.
    let info = AuthInfo {
        ok: true,
        udp: Some(UdpOffer {
            media_port: 0,
            session_id: 1,
            key_base64: "a2V5".to_owned(),
            fec_pct: 0,
        }),
        ..AuthInfo::default()
    };
    let decoded = decode_auth_result(&encode_auth_result(&info)).unwrap();
    assert_eq!(decoded.udp, None);
}

#[test]
fn device_state_roundtrip() {
    let state = DeviceStateInfo {
        device_name: "Xiaomi 15 Ultra".to_owned(),
        sink_type: 4,
        display_mode: 1,
        width: 2560,
        height: 1440,
        dpi: 240,
        fps: 120.5,
        rotation: 90,
        bitrate_kbps: 18000,
        battery_pct: 92,
        blackout: false,
        audio_enabled: true,
        active_layout_mode: "ADAPTIVE_SINGLE".to_owned(),
        top_app_package: "com.tencent.mm".to_owned(),
        top_app_label: "微信".to_owned(),
        fullscreen_window_title: "Chat — 微信".to_owned(),
    };
    assert_eq!(
        decode_device_state(&encode_device_state(&state)).unwrap(),
        state
    );
}

#[test]
fn app_list_roundtrip() {
    let entries = vec![
        AppEntry {
            pkg: "com.tencent.mm".to_owned(),
            cls: "com.tencent.mm.ui.LauncherUI".to_owned(),
            label: "微信".to_owned(),
            running_on_ext: true,
            task_id: 42,
            icon_png_base64: "iVBORw0KGgo=".to_owned(),
            open_count: 9,
            user_id: 10,
            profile_type: "DESKTOP".to_owned(),
        },
        AppEntry {
            pkg: "com.quark.browser".to_owned(),
            cls: "com.quark.browser.MainActivity".to_owned(),
            label: "Quark".to_owned(),
            running_on_ext: false,
            task_id: -1,
            icon_png_base64: String::new(),
            open_count: 0,
            user_id: 0,
            profile_type: String::new(),
        },
    ];
    assert_eq!(
        decode_app_list(&encode_app_list(&entries)).unwrap(),
        entries
    );
}

#[test]
fn app_list_profile_type_requires_nonzero_user_id() {
    // Daemon parity: profileType only travels with userId > 0.
    let entries = vec![AppEntry {
        pkg: "p".to_owned(),
        cls: "c".to_owned(),
        label: "l".to_owned(),
        running_on_ext: false,
        task_id: 1,
        icon_png_base64: String::new(),
        open_count: 0,
        user_id: 0,
        profile_type: "DESKTOP".to_owned(),
    }];
    let decoded = decode_app_list(&encode_app_list(&entries)).unwrap();
    assert_eq!(decoded[0].profile_type, "");
}

#[test]
fn ime_request_roundtrip() {
    for (show, input_type) in [(true, 1u32), (false, 0)] {
        let bytes = encode_ime_request(show, input_type);
        assert_eq!(decode_ime_request(&bytes).unwrap(), (show, input_type));
    }
}

#[test]
fn video_config_roundtrip() {
    for codec in [VideoCodec::H264, VideoCodec::Hevc] {
        let cfg = VideoStreamConfig {
            codec,
            width: 1920,
            height: 1080,
            dpi: 240,
            rotation: 90,
            fps_x100: 6000,
            display_mode: 1,
            csd_annexb: vec![0x67, 0x42, 0xC0, 0x1E, 0x68, 0x42, 0xE0, 0x1E],
        };
        assert_eq!(
            decode_video_config(&encode_video_config(&cfg).unwrap()).unwrap(),
            cfg
        );
    }
    let empty_csd = VideoStreamConfig {
        codec: VideoCodec::H264,
        width: 640,
        height: 480,
        dpi: 160,
        rotation: 0,
        fps_x100: 3000,
        display_mode: 0,
        csd_annexb: Vec::new(),
    };
    assert_eq!(
        decode_video_config(&encode_video_config(&empty_csd).unwrap()).unwrap(),
        empty_csd
    );
}

#[test]
fn audio_config_roundtrip() {
    let cfg = AudioStreamConfig {
        codec: AudioCodec::AacLc,
        sample_rate: 48_000,
        channels: 2,
        audio_specific_config: vec![0x12, 0x10],
    };
    assert_eq!(
        decode_audio_config(&encode_audio_config(&cfg)).unwrap(),
        cfg
    );
    let empty = AudioStreamConfig {
        codec: AudioCodec::AacLc,
        sample_rate: 44_100,
        channels: 1,
        audio_specific_config: Vec::new(),
    };
    assert_eq!(
        decode_audio_config(&encode_audio_config(&empty)).unwrap(),
        empty
    );
}

/// Asserts a decoded `ControlCommand::ResizeConfig` field by field (the
/// frozen contract gives the enum no `PartialEq`).
fn assert_resize_config(cmd: ControlCommand, expected: (u32, u32, u32, u32, u32, u8, u8)) {
    match cmd {
        ControlCommand::ResizeConfig {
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
            expected
        ),
        other => panic!("expected ResizeConfig, got {other:?}"),
    }
}

#[test]
fn resize_config_roundtrip() {
    let decoded =
        decode_resize_config(&encode_resize_config(2560, 1440, 160, 6000, 12000, 1, 0).unwrap())
            .unwrap();
    // The wire (and contract field `fps`) carries fps × 100.
    assert_resize_config(decoded, (2560, 1440, 160, 6000, 12000, 1, 0));
}

#[test]
fn mouse_event_roundtrip_all_actions() {
    let actions = [
        (MouseAction::MoveAbs, 1.5, 2.5, 0, 0, 0.0, 0.0),
        (MouseAction::ButtonDown, 10.0, 20.0, 1, 1, 0.0, 0.0),
        (MouseAction::ButtonUp, 10.0, 20.0, 0, 1, 0.0, 0.0),
        (MouseAction::Scroll, 30.0, 40.0, 0, 0, -1.5, 2.5),
        (MouseAction::HoverExit, 0.0, 0.0, 0, 0, 0.0, 0.0),
    ];
    for (action, x, y, buttons, action_button, h, v) in actions {
        let event = MouseEvent {
            action,
            x,
            y,
            buttons,
            action_button,
            h_scroll: h,
            v_scroll: v,
        };
        assert_eq!(
            decode_mouse_event(&encode_mouse_event(&event)).unwrap(),
            event
        );
    }
}

#[test]
fn touch_event_roundtrip() {
    let single = TouchEvent {
        action: TouchAction::Down,
        action_index: 0,
        pointers: vec![TouchPointer {
            pointer_id: 1,
            x: 12.5,
            y: 13.5,
            pressure: 1.0,
        }],
    };
    assert_eq!(
        decode_touch_event(&encode_touch_event(&single).unwrap()).unwrap(),
        single
    );

    let multi = TouchEvent {
        action: TouchAction::PointerUp,
        action_index: 1,
        pointers: vec![
            TouchPointer {
                pointer_id: 3,
                x: 0.25,
                y: 5000.75,
                pressure: 0.5,
            },
            TouchPointer {
                pointer_id: 7,
                x: 1023.5,
                y: 1.0,
                pressure: 0.0,
            },
        ],
    };
    assert_eq!(
        decode_touch_event(&encode_touch_event(&multi).unwrap()).unwrap(),
        multi
    );

    let no_pointers = TouchEvent {
        action: TouchAction::Cancel,
        action_index: 0,
        pointers: Vec::new(),
    };
    assert_eq!(
        decode_touch_event(&encode_touch_event(&no_pointers).unwrap()).unwrap(),
        no_pointers
    );
}

#[test]
fn key_event_roundtrip() {
    for action in [KeyAction::Down, KeyAction::Up] {
        let event = KeyEvent {
            action,
            android_key_code: 0x4000_0038,
            meta_state: 0x0001_0005,
            repeat_count: 3,
        };
        assert_eq!(decode_key_event(&encode_key_event(&event)).unwrap(), event);
    }
}

#[test]
fn text_input_roundtrip() {
    let decoded = decode_text_input(&encode_text_input(0, 42, "héllo 中文\n")).unwrap();
    assert_eq!(decoded, (0, 42, "héllo 中文\n".to_owned()));
    let empty = decode_text_input(&encode_text_input(1, 7, "")).unwrap();
    assert_eq!(empty, (1, 7, String::new()));
}

#[test]
fn image_clipboard_input_roundtrip() {
    let png = vec![0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0xFF, 0x00];
    let decoded =
        decode_image_clipboard_input(&encode_image_clipboard_input(1, 99, &png).unwrap()).unwrap();
    assert_eq!(decoded, (1, 99, png));
}

#[test]
fn clipboard_push_text_roundtrip() {
    let payload = decode_clipboard_push(
        0,
        &encode_clipboard_push_text(0x0102_0304_0506_0708, "héllo 中文"),
    )
    .unwrap();
    assert_eq!(
        payload,
        ClipboardPayload {
            seq: 0x0102_0304_0506_0708,
            text: "héllo 中文".to_owned(),
            png: None,
        }
    );
}

#[test]
fn clipboard_push_image_roundtrip() {
    let png = vec![0x89, 0x50, 0x4E, 0x47, 0x01, 0x02, 0x03];
    let payload = decode_clipboard_push(
        flag::CLIPBOARD_IMAGE_PNG,
        &encode_clipboard_push_image(5, &png).unwrap(),
    )
    .unwrap();
    assert_eq!(
        payload,
        ClipboardPayload {
            seq: 5,
            text: String::new(),
            png: Some(png),
        }
    );
}

#[test]
fn file_transfer_chunk_roundtrip() {
    // START carries name + total size.
    let start = FileChunk {
        transfer_id: 7,
        flags: file_flag::START,
        file_name: "报告.pdf".to_owned(),
        total_size: 12_345,
        data: Vec::new(),
    };
    assert_eq!(
        decode_file_transfer_chunk(&encode_file_transfer_chunk(&start).unwrap()).unwrap(),
        start
    );
    // DATA|END carries payload bytes only.
    let data = FileChunk {
        transfer_id: 7,
        flags: file_flag::DATA | file_flag::END,
        file_name: String::new(),
        total_size: 0,
        data: vec![0xDE, 0xAD, 0xBE, 0xEF],
    };
    assert_eq!(
        decode_file_transfer_chunk(&encode_file_transfer_chunk(&data).unwrap()).unwrap(),
        data
    );
    // START|DATA|END combined chunk.
    let combined = FileChunk {
        transfer_id: 9,
        flags: file_flag::START | file_flag::DATA | file_flag::END,
        file_name: "a.txt".to_owned(),
        total_size: 2,
        data: vec![1, 2],
    };
    assert_eq!(
        decode_file_transfer_chunk(&encode_file_transfer_chunk(&combined).unwrap()).unwrap(),
        combined
    );
    // ABORT has neither name nor data.
    let abort = FileChunk {
        transfer_id: 3,
        flags: file_flag::ABORT,
        file_name: String::new(),
        total_size: 0,
        data: Vec::new(),
    };
    assert_eq!(
        decode_file_transfer_chunk(&encode_file_transfer_chunk(&abort).unwrap()).unwrap(),
        abort
    );
}

#[test]
fn file_pull_chunk_roundtrip() {
    let chunk = FileChunk {
        transfer_id: 11,
        flags: file_flag::START | file_flag::DATA,
        file_name: "/storage/emulated/0/Download/报 告.txt".to_owned(),
        total_size: 6,
        data: vec![0x01, 0x02, 0x03, 0x04, 0x05, 0x06],
    };
    assert_eq!(
        decode_file_pull_chunk(&encode_file_pull_chunk(&chunk).unwrap()).unwrap(),
        chunk
    );
    let empty = FileChunk {
        transfer_id: 1,
        flags: file_flag::END,
        file_name: String::new(),
        total_size: 0,
        data: Vec::new(),
    };
    assert_eq!(
        decode_file_pull_chunk(&encode_file_pull_chunk(&empty).unwrap()).unwrap(),
        empty
    );
}

#[test]
fn file_transfer_ack_roundtrip() {
    let bytes = encode_file_transfer_ack(42, 0, "/sdcard/Download/a.txt");
    assert_eq!(
        decode_file_transfer_ack(&bytes).unwrap(),
        (42, 0, "/sdcard/Download/a.txt".to_owned())
    );
    let bytes = encode_file_transfer_ack(7, 1, "permission denied");
    assert_eq!(
        decode_file_transfer_ack(&bytes).unwrap(),
        (7, 1, "permission denied".to_owned())
    );
}

#[test]
fn ping_pong_roundtrip_with_timestamp_ids() {
    for ping_id in [0u64, 1, 123, 0x7FFF_FFFF_FFFF_FFFF, u64::MAX] {
        assert_eq!(decode_ping_pong(&encode_ping(ping_id)).unwrap(), ping_id);
        assert_eq!(
            decode_ping_pong(&opalcast_protocol::binary_payloads::encode_pong(ping_id)).unwrap(),
            ping_id
        );
    }
}

#[test]
fn system_action_roundtrip() {
    assert_eq!(
        decode_system_action(&encode_system_action(7, 1)).unwrap(),
        (7, 1)
    );
    assert_eq!(
        decode_system_action(&encode_system_action(2, -1)).unwrap(),
        (2, -1)
    );
}

#[test]
fn file_op_request_roundtrip() {
    let request = FileOpRequest {
        request_id: 5,
        op: "rename".to_owned(),
        path: "/sdcard/a.txt".to_owned(),
        new_path: "/sdcard/b.txt".to_owned(),
        transfer_id: 8,
        max_depth: 2,
    };
    assert_eq!(
        decode_file_op_request(&encode_file_op_request(&request)).unwrap(),
        request
    );
}

#[test]
fn window_action_roundtrip() {
    let full = WindowActionCmd {
        action: "launch".to_owned(),
        pkg: "com.tencent.mm".to_owned(),
        cls: "com.tencent.mm.ui.LauncherUI".to_owned(),
        task_id: 12,
        left: 100,
        top: 50,
        right: 900,
        bottom: 700,
        has_bounds: true,
        user_id: 10,
    };
    assert_eq!(
        decode_window_action(&encode_window_action(&full).unwrap()).unwrap(),
        full
    );
    let minimal = WindowActionCmd {
        action: "close".to_owned(),
        pkg: String::new(),
        cls: String::new(),
        task_id: -1,
        left: 0,
        top: 0,
        right: 0,
        bottom: 0,
        has_bounds: false,
        user_id: 0,
    };
    assert_eq!(
        decode_window_action(&encode_window_action(&minimal).unwrap()).unwrap(),
        minimal
    );
}

// --------------------------------------------------- frame & decoder

fn frame(ty: u8, flags: u8, ts: u64, payload: &[u8]) -> WireFrame {
    WireFrame {
        ty,
        flags,
        timestamp_us: ts,
        payload: Bytes::copy_from_slice(payload),
    }
}

#[test]
fn frame_roundtrip_empty_payload_is_header_only() {
    let f = frame(frame_type::REQUEST_IDR, 0, 0x0000_0000_0000_0001, b"");
    let bytes = opalcast_protocol::encode_frame(&f).unwrap();
    assert_eq!(bytes.len(), HEADER_SIZE);
    let mut decoder = FrameDecoder::new();
    assert_eq!(decoder.feed(&bytes).unwrap(), vec![f]);
}

#[test]
fn frame_roundtrip_with_payload_and_extreme_timestamp() {
    let payload: &[u8] = b"\x00\x01\x02\xfd\xfe\xff";
    let f = frame(
        frame_type::VIDEO_FRAME,
        flag::VIDEO_KEYFRAME,
        u64::MAX,
        payload,
    );
    let mut decoder = FrameDecoder::new();
    assert_eq!(
        decoder
            .feed(&opalcast_protocol::encode_frame(&f).unwrap())
            .unwrap(),
        vec![f]
    );

    let f = frame(frame_type::AUDIO_FRAME, 0, 0, b"aac-payload");
    assert_eq!(
        decoder
            .feed(&opalcast_protocol::encode_frame(&f).unwrap())
            .unwrap(),
        vec![f]
    );
}

#[test]
fn frame_decoder_handles_fragmentation_byte_by_byte() {
    let frames = vec![
        frame(frame_type::VIDEO_FRAME, 1, 100, b"frame-one-payload"),
        frame(frame_type::DEVICE_STATE, 0, 101, b"{\"deviceName\":\"d\"}"),
        frame(
            frame_type::PING,
            0,
            102,
            &encode_ping(0x1122_3344_5566_7788),
        ),
    ];
    let mut bytes = Vec::new();
    for f in &frames {
        bytes.extend(opalcast_protocol::encode_frame(f).unwrap());
    }
    let mut decoder = FrameDecoder::new();
    let mut decoded = Vec::new();
    for chunk in bytes.chunks(3) {
        decoded.extend(decoder.feed(chunk).unwrap());
    }
    assert_eq!(decoded, frames);
    assert_eq!(decoder.buffered_len(), 0);
}

#[test]
fn frame_decoder_handles_coalesced_frames() {
    let mut bytes = Vec::new();
    for f in [
        frame(
            frame_type::INPUT_MOUSE,
            0,
            1,
            &encode_mouse_event(&MouseEvent {
                action: MouseAction::MoveAbs,
                x: 1.0,
                y: 2.0,
                buttons: 0,
                action_button: 0,
                h_scroll: 0.0,
                v_scroll: 0.0,
            }),
        ),
        frame(frame_type::PONG, 0, 2, &encode_ping(42)),
        frame(frame_type::APP_LIST, 0, 3, b"{\"apps\":[]}"),
    ] {
        bytes.extend(opalcast_protocol::encode_frame(&f).unwrap());
    }
    let mut decoder = FrameDecoder::new();
    let decoded = decoder.feed(&bytes).unwrap();
    assert_eq!(decoded.len(), 3);
    assert_eq!(decoded[1].payload.as_ref(), &42u64.to_be_bytes());
}

#[test]
fn frame_decoder_skips_unknown_frame_types() {
    let mut bytes = Vec::new();
    bytes.extend(
        opalcast_protocol::encode_frame(&frame(frame_type::PONG, 0, 1, &encode_ping(1))).unwrap(),
    );
    // 0x30 (CAMERA_FRAME on the daemon) is not part of the contract.
    bytes.extend(opalcast_protocol::encode_frame(&frame(0x30, 0, 2, b"camera-junk")).unwrap());
    bytes.extend(
        opalcast_protocol::encode_frame(&frame(frame_type::PING, 0, 3, &encode_ping(3))).unwrap(),
    );

    let mut skipping = FrameDecoder::new();
    assert!(skipping.skip_unknown_frame_types());
    let decoded = skipping.feed(&bytes).unwrap();
    assert_eq!(decoded.len(), 2);
    assert_eq!(decoded[0].timestamp_us, 1);
    assert_eq!(decoded[1].timestamp_us, 3);

    let mut strict = FrameDecoder::with_skip_unknown_frame_types(false);
    let err = strict.feed(&bytes).unwrap_err();
    assert!(matches!(err, opalcast_protocol::ProtocolError::Invalid(_)));
    assert_eq!(strict.buffered_len(), 0, "buffer is reset on error");
}

// -------------------------------------------------- control mapping

#[test]
fn control_ping_uses_timestamp_as_ping_id() {
    let ts = 0xAABB_CCDD_1122_3344;
    let f = encode_control(&ControlCommand::Ping, ts).unwrap().unwrap();
    assert_eq!(f.ty, frame_type::PING);
    assert_eq!(f.timestamp_us, ts);
    assert_eq!(f.payload.as_ref(), &ts.to_be_bytes());
}

#[test]
fn control_disconnect_has_no_wire_frame() {
    assert!(encode_control(&ControlCommand::Disconnect, 0)
        .unwrap()
        .is_none());
}

#[test]
fn control_request_idr_and_list_apps_are_empty_frames() {
    let f = encode_control(&ControlCommand::RequestIdr, 5)
        .unwrap()
        .unwrap();
    assert_eq!(f.ty, frame_type::REQUEST_IDR);
    assert_eq!(f.payload.len(), 0);
    let f = encode_control(&ControlCommand::ListApps, 6)
        .unwrap()
        .unwrap();
    assert_eq!(f.ty, frame_type::LIST_APPS);
    assert_eq!(f.payload.len(), 0);
}

#[test]
fn control_input_commands_carry_payload_codecs() {
    let ts = 99;
    let mouse = MouseEvent {
        action: MouseAction::Scroll,
        x: 1.0,
        y: 2.0,
        buttons: 0,
        action_button: 0,
        h_scroll: -1.0,
        v_scroll: 3.0,
    };
    let f = encode_control(&ControlCommand::SendMouse(mouse.clone()), ts)
        .unwrap()
        .unwrap();
    assert_eq!(f.ty, frame_type::INPUT_MOUSE);
    assert_eq!(f.payload.as_ref(), encode_mouse_event(&mouse).as_slice());

    let key = KeyEvent {
        action: KeyAction::Up,
        android_key_code: 4,
        meta_state: 0,
        repeat_count: 0,
    };
    let f = encode_control(&ControlCommand::SendKey(key.clone()), ts)
        .unwrap()
        .unwrap();
    assert_eq!(f.ty, frame_type::INPUT_KEY);
    assert_eq!(f.payload.as_ref(), encode_key_event(&key).as_slice());

    let touch = TouchEvent {
        action: TouchAction::Move,
        action_index: 0,
        pointers: vec![TouchPointer {
            pointer_id: 0,
            x: 5.0,
            y: 6.0,
            pressure: 1.0,
        }],
    };
    let f = encode_control(&ControlCommand::SendTouch(touch.clone()), ts)
        .unwrap()
        .unwrap();
    assert_eq!(f.ty, frame_type::INPUT_TOUCH);
    assert_eq!(
        f.payload.as_ref(),
        encode_touch_event(&touch).unwrap().as_slice()
    );
}

#[test]
fn control_send_text_passes_mode_and_uses_seq_zero() {
    let cmd = ControlCommand::SendText {
        text: "committed".to_owned(),
        mode: 0,
    };
    let f = encode_control(&cmd, 1).unwrap().unwrap();
    assert_eq!(f.ty, frame_type::INPUT_TEXT);
    assert_eq!(f.flags, 0);
    assert_eq!(
        decode_text_input(&f.payload).unwrap(),
        (0, 0, "committed".to_owned())
    );
}

#[test]
fn control_clipboard_push_maps_to_input_text() {
    // Text clipboard → INPUT_TEXT with clipboard-only mode.
    let cmd = ControlCommand::ClipboardPush(ClipboardPayload {
        seq: 77,
        text: "copied".to_owned(),
        png: None,
    });
    let f = encode_control(&cmd, 1).unwrap().unwrap();
    assert_eq!(f.ty, frame_type::INPUT_TEXT);
    assert_eq!(f.flags, 0);
    assert_eq!(
        decode_text_input(&f.payload).unwrap(),
        (
            opalcast_protocol::binary_payloads::TEXT_MODE_SET_CLIPBOARD_ONLY,
            77,
            "copied".to_owned()
        )
    );

    // Image clipboard → INPUT_TEXT with the PNG flag.
    let png = vec![0x89, 0x50, 0x4E, 0x47];
    let cmd = ControlCommand::ClipboardPush(ClipboardPayload {
        seq: 78,
        text: String::new(),
        png: Some(png.clone()),
    });
    let f = encode_control(&cmd, 1).unwrap().unwrap();
    assert_eq!(f.ty, frame_type::INPUT_TEXT);
    assert_eq!(f.flags, flag::CLIPBOARD_IMAGE_PNG);
    assert_eq!(
        decode_image_clipboard_input(&f.payload).unwrap(),
        (1, 78, png)
    );
}

#[test]
fn control_set_audio_enabled_maps_to_system_action() {
    let f = encode_control(&ControlCommand::SetAudioEnabled(true), 1)
        .unwrap()
        .unwrap();
    assert_eq!(f.ty, frame_type::SYSTEM_ACTION);
    assert_eq!(
        decode_system_action(&f.payload).unwrap(),
        (opalcast_protocol::control::SYS_SET_AUDIO_ENABLED, 1)
    );
    let f = encode_control(&ControlCommand::SetAudioEnabled(false), 1)
        .unwrap()
        .unwrap();
    assert_eq!(decode_system_action(&f.payload).unwrap(), (7, 0));
}

#[test]
fn control_resize_config_is_14_byte_binary() {
    let cmd = ControlCommand::ResizeConfig {
        width: 1920,
        height: 1080,
        dpi: 240,
        fps: 6000,
        bitrate_kbps: 12000,
        display_mode: 0,
        rotation: 0,
    };
    let f = encode_control(&cmd, 7).unwrap().unwrap();
    assert_eq!(f.ty, frame_type::RESIZE_CONFIG);
    assert_eq!(f.payload.len(), 14);
    assert_resize_config(
        decode_resize_config(&f.payload).unwrap(),
        (1920, 1080, 240, 6000, 12000, 0, 0),
    );
}

#[test]
fn control_file_op_request_uses_0x33_and_json() {
    let request = FileOpRequest {
        request_id: 3,
        op: "list".to_owned(),
        path: "/".to_owned(),
        new_path: String::new(),
        transfer_id: 0,
        max_depth: 1,
    };
    let f = encode_control(&ControlCommand::FileOpRequest(request.clone()), 7)
        .unwrap()
        .unwrap();
    assert_eq!(f.ty, FRAME_TYPE_FILE_OP_REQUEST);
    assert_eq!(f.ty, 0x33);
    assert_eq!(decode_file_op_request(&f.payload).unwrap(), request);
}

#[test]
fn control_file_transfer_chunk_and_window_action() {
    let chunk = FileChunk {
        transfer_id: 1,
        flags: file_flag::START,
        file_name: "x.bin".to_owned(),
        total_size: 4,
        data: Vec::new(),
    };
    let f = encode_control(&ControlCommand::FileTransferChunk(chunk.clone()), 1)
        .unwrap()
        .unwrap();
    assert_eq!(f.ty, frame_type::FILE_TRANSFER_CHUNK);
    assert_eq!(decode_file_transfer_chunk(&f.payload).unwrap(), chunk);

    let action = WindowActionCmd {
        action: "resize".to_owned(),
        pkg: "p".to_owned(),
        cls: String::new(),
        task_id: 3,
        left: 0,
        top: 0,
        right: 100,
        bottom: 100,
        has_bounds: true,
        user_id: 0,
    };
    let f = encode_control(&ControlCommand::WindowAction(action.clone()), 1)
        .unwrap()
        .unwrap();
    assert_eq!(f.ty, frame_type::WINDOW_ACTION);
    assert_eq!(decode_window_action(&f.payload).unwrap(), action);
}

#[test]
fn control_mapped_frames_roundtrip_through_the_decoder() {
    // Every mapped frame survives encode_frame → FrameDecoder.
    let cmds = [
        ControlCommand::RequestIdr,
        ControlCommand::Ping,
        ControlCommand::ListApps,
        ControlCommand::SendText {
            text: "abc".to_owned(),
            mode: 1,
        },
    ];
    let mut bytes = Vec::new();
    for cmd in &cmds {
        let f = encode_control(cmd, 0x1234).unwrap().unwrap();
        bytes.extend(opalcast_protocol::encode_frame(&f).unwrap());
    }
    let mut decoder = FrameDecoder::new();
    let decoded = decoder.feed(&bytes).unwrap();
    assert_eq!(decoded.len(), cmds.len());
    for (decoded, _) in decoded.iter().zip(cmds.iter()) {
        assert_eq!(decoded.timestamp_us, 0x1234);
    }
    assert_eq!(decoded[3].ty, frame_type::INPUT_TEXT);
}
