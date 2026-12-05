//! Legacy (v1.0) JSON compatibility and exact daemon key-casing coverage.
//!
//! The legacy HELLO/DEVICE_STATE fixtures reproduce
//! `OpalCastProtocolTest.testV11HelloAndDeviceStateExtensionsAndBackwardCompat`
//! (L360 region); the defaults asserted here mirror the daemon's
//! `SimpleJson` decode defaults and must never panic.

use opalcast_protocol::json_payloads::{
    decode_app_list, decode_auth_result, decode_device_state, decode_file_op_request, decode_hello,
    decode_ime_request, decode_window_action, encode_app_list, encode_device_state, encode_hello,
};

#[test]
fn legacy_v10_hello_defaults_safely() {
    // From the daemon test suite: legacy v1.0 HELLO JSON lacking v1.1 fields.
    let legacy = br#"{"protocolVersion":1,"clientName":"OldMac","clientId":"old1"}"#;
    let hello = decode_hello(legacy).unwrap();
    assert_eq!(hello.client_name, "OldMac");
    assert_eq!(hello.client_id, "old1");
    // Daemon decodeHello defaults for everything the legacy client omitted:
    assert_eq!(hello.transport_hint, "");
    assert_eq!(hello.session_role, "desktop");
    assert_eq!(hello.app_package, "");
    assert_eq!(hello.app_activity, "");
    assert_eq!(hello.client_platform, "");
    assert_eq!(hello.preferred_codec, "hevc");
    assert_eq!(hello.width, 1920);
    assert_eq!(hello.height, 1080);
    assert_eq!(hello.dpi, 240);
    assert_eq!(hello.fps, 60);
    assert_eq!(hello.bitrate_kbps, 12000);
    assert_eq!(hello.display_mode, 0);
    assert!(hello.audio_enabled);
    assert_eq!(hello.auth_token, "");
    assert_eq!(hello.pin_code, "");
    assert_eq!(hello.app_user_id, 0);
    assert_eq!(hello.udp_media_port, 0);
    assert_eq!(hello.udp_fec_pct, 0);
}

#[test]
fn legacy_v10_device_state_defaults_safely() {
    // From the daemon test suite: legacy v1.0 DEVICE_STATE JSON.
    let legacy = br#"{"deviceName":"Legacy","sinkType":2}"#;
    let state = decode_device_state(legacy).unwrap();
    assert_eq!(state.device_name, "Legacy");
    assert_eq!(state.sink_type, 2);
    assert_eq!(state.width, 1920);
    assert_eq!(state.height, 1080);
    assert_eq!(state.dpi, 240);
    assert_eq!(state.fps, 60.0);
    assert_eq!(state.bitrate_kbps, 12000);
    assert_eq!(state.battery_pct, -1);
    assert!(!state.blackout);
    assert!(!state.audio_enabled);
    assert_eq!(state.active_layout_mode, "FULLSCREEN");
    assert_eq!(state.top_app_package, "");
    assert_eq!(state.top_app_label, "");
    assert_eq!(state.fullscreen_window_title, "");
}

#[test]
fn v13_device_state_json_is_accepted() {
    // A v1.3 daemon DEVICE_STATE (encodeDeviceState field set) decodes into
    // the contract superset; unmodeled fields are ignored.
    let payload: &str = r#"{"deviceName":"Xiaomi 15 Ultra","sinkType":4,"displayMode":0,"width":2560,"height":1440,"dpi":240,"fps":120.0,"rotation":0,"bitrateKbps":18000,"batteryPct":92,"blackout":false,"audioEnabled":true,"injectStatus":2,"adaptiveSingleEnabled":true,"defaultSingleWidthDp":460,"activeLayoutMode":"ADAPTIVE_SINGLE","topAppPackage":"com.tencent.mm","topAppLabel":"微信","fullscreenWindowTitle":"Chat","hostTopAppPackage":"","hostTopAppLabel":"","tilingSlots":[],"tilingRatios":[]}"#;
    let state = decode_device_state(payload.as_bytes()).unwrap();
    assert_eq!(state.device_name, "Xiaomi 15 Ultra");
    assert_eq!(state.width, 2560);
    assert_eq!(state.fps, 120.0);
    assert_eq!(state.battery_pct, 92);
    assert!(state.audio_enabled);
    assert_eq!(state.active_layout_mode, "ADAPTIVE_SINGLE");
    assert_eq!(state.top_app_label, "微信");
    assert_eq!(state.fullscreen_window_title, "Chat");
}

#[test]
fn legacy_app_list_entry_defaults_safely() {
    // v1.0-style entry without openCount/userId/profileType/icon.
    let legacy = br#"{"apps":[{"pkg":"p","cls":"c","label":"L","runningOnExt":false,"taskId":5}]}"#;
    let apps = decode_app_list(legacy).unwrap();
    assert_eq!(apps.len(), 1);
    assert_eq!(apps[0].pkg, "p");
    assert_eq!(apps[0].cls, "c");
    assert_eq!(apps[0].label, "L");
    assert!(!apps[0].running_on_ext);
    assert_eq!(apps[0].task_id, 5);
    assert_eq!(apps[0].open_count, 0);
    assert_eq!(apps[0].user_id, 0);
    assert_eq!(apps[0].profile_type, "");
    assert_eq!(apps[0].icon_png_base64, "");

    // Missing "apps" key → empty list (SimpleJson parity).
    assert!(decode_app_list(br#"{}"#).unwrap().is_empty());
}

#[test]
fn app_list_decodes_daemon_icon_key() {
    // The daemon puts the base64 PNG under the key "icon" (not "iconPng").
    let payload = br#"{"apps":[{"pkg":"com.a","cls":"com.a.Main","label":"App","runningOnExt":true,"taskId":3,"openCount":9,"userId":10,"profileType":"DESKTOP","icon":"iVBORw0KGgo="}]}"#;
    let apps = decode_app_list(payload).unwrap();
    assert_eq!(apps.len(), 1);
    assert_eq!(apps[0].icon_png_base64, "iVBORw0KGgo=");
    assert_eq!(apps[0].open_count, 9);
    assert_eq!(apps[0].user_id, 10);
    assert_eq!(apps[0].profile_type, "DESKTOP");

    // Roundtrip through our encoder keeps the "icon" key.
    let encoded = String::from_utf8(encode_app_list(&apps)).unwrap();
    assert!(encoded.contains("\"icon\""));
    assert!(encoded.contains("\"userId\":10"));
    assert!(encoded.contains("\"profileType\":\"DESKTOP\""));
}

#[test]
fn auth_result_without_json_ok_falls_back_to_leading_byte() {
    // TestCodec parity: ok = (leading byte != 0) && json.ok(default = byte).
    let payload = br#"{"message":"denied"}"#;
    let mut denied = Vec::with_capacity(1 + payload.len());
    denied.push(0x00);
    denied.extend_from_slice(payload);
    let info = decode_auth_result(&denied).unwrap();
    assert!(!info.ok);
    assert_eq!(info.auth_token, "");
    assert!(!info.permanent);
    assert_eq!(info.udp, None);

    let mut accepted = Vec::with_capacity(1 + payload.len());
    accepted.push(0x01);
    accepted.extend_from_slice(payload);
    assert!(decode_auth_result(&accepted).unwrap().ok);

    // JSON ok=false cannot be overridden by the leading byte.
    let json = br#"{"ok":false}"#;
    let mut conflicting = Vec::with_capacity(1 + json.len());
    conflicting.push(0x01);
    conflicting.extend_from_slice(json);
    assert!(!decode_auth_result(&conflicting).unwrap().ok);
}

#[test]
fn legacy_ime_and_window_and_file_op_defaults() {
    // IME_REQUEST missing both fields → daemon defaults (false, 0).
    assert_eq!(decode_ime_request(br#"{}"#).unwrap(), (false, 0));

    // Minimal WINDOW_ACTION: taskId defaults to -1, no bounds.
    let action = decode_window_action(br#"{"action":"launch"}"#).unwrap();
    assert_eq!(action.action, "launch");
    assert_eq!(action.task_id, -1);
    assert!(!action.has_bounds);
    assert_eq!(action.user_id, 0);

    // WINDOW_ACTION without any key fails like decodeWindowAction.
    assert!(decode_window_action(br#"{}"#).is_err());

    // Minimal FILE_OP_REQUEST: only op is required.
    let op = decode_file_op_request(br#"{"op":"list"}"#).unwrap();
    assert_eq!(op.op, "list");
    assert_eq!(op.request_id, 0);
    assert_eq!(op.path, "");
    assert_eq!(op.new_path, "");
    assert_eq!(op.transfer_id, 0);
    assert_eq!(op.max_depth, 0);
    assert!(decode_file_op_request(br#"{}"#).is_err());
}

#[test]
fn unknown_and_malformed_json_never_panic() {
    // Wrong types / garbage all produce errors, not panics.
    assert!(decode_hello(br#"{"width":"not-a-number"}"#).is_err());
    assert!(decode_hello(b"not json at all").is_err());
    assert!(decode_hello(b"").is_err());
    assert!(decode_hello(br#"[1,2,3]"#).is_err());
    assert!(decode_device_state(b"{").is_err());
    assert!(decode_device_state(b"\xff\xfe garbage").is_err());
    assert!(decode_app_list(br#"{"apps":["not-an-object"]}"#).is_err());
    assert!(decode_auth_result(&[0x01, b'{', b'}']).is_ok()); // "{}" is valid JSON
    assert!(decode_auth_result(&[0x01, b'x']).is_err());
}

#[test]
fn hello_version_is_validated() {
    assert!(decode_hello(br#"{"protocolVersion":2}"#).is_err());
    // Missing protocolVersion decodes to the daemon's 0 default and is
    // rejected exactly like the handshake handler rejects it.
    assert!(decode_hello(br#"{"clientName":"no-version"}"#).is_err());
}

#[test]
fn encoded_json_uses_exact_daemon_key_casing() {
    // SimpleJson keys are case-sensitive; our encoder must emit the exact
    // camelCase spellings the daemon's decode paths look up.
    let hello = String::from_utf8(encode_hello(&opalcast_protocol::HelloInfo {
        client_platform: "linux".to_owned(),
        udp_media_port: 40000,
        udp_fec_pct: 15,
        app_user_id: 10,
        ..Default::default()
    }))
    .unwrap();
    for key in [
        "\"protocolVersion\":1",
        "\"clientName\"",
        "\"clientId\"",
        "\"preferredCodec\"",
        "\"bitrateKbps\"",
        "\"displayMode\"",
        "\"audioEnabled\"",
        "\"authToken\"",
        "\"pinCode\"",
        "\"transportHint\"",
        "\"sessionRole\"",
        "\"appPackage\"",
        "\"appActivity\"",
        "\"clientPlatform\":\"linux\"",
        "\"appUserId\":10",
        "\"udpMediaPort\":40000",
        "\"udpFecPct\":15",
    ] {
        assert!(hello.contains(key), "HELLO JSON missing {key}: {hello}");
    }

    let state = String::from_utf8(encode_device_state(&opalcast_protocol::DeviceStateInfo {
        battery_pct: -1,
        active_layout_mode: "FULLSCREEN".to_owned(),
        fullscreen_window_title: "w".to_owned(),
        ..Default::default()
    }))
    .unwrap();
    for key in [
        "\"deviceName\"",
        "\"sinkType\"",
        "\"displayMode\"",
        "\"bitrateKbps\"",
        "\"batteryPct\":-1",
        "\"blackout\":false",
        "\"audioEnabled\":false",
        "\"activeLayoutMode\":\"FULLSCREEN\"",
        "\"topAppPackage\"",
        "\"topAppLabel\"",
        "\"fullscreenWindowTitle\":\"w\"",
    ] {
        assert!(
            state.contains(key),
            "DEVICE_STATE JSON missing {key}: {state}"
        );
    }
}

#[test]
fn hello_decode_is_key_case_sensitive_like_simple_json() {
    // Wrong-cased keys are treated as absent → daemon defaults apply.
    let wrong_case = br#"{"protocolVersion":1,"CLIENTNAME":"Shouting","CLIENTID":"x"}"#;
    let hello = decode_hello(wrong_case).unwrap();
    assert_eq!(
        hello.client_name, "Mac",
        "wrong-case key must fall back to the daemon default"
    );
    assert_eq!(hello.client_id, "");

    // A missing (or wrong-cased) protocolVersion is rejected, matching the
    // daemon's getInt("protocolVersion", 0) → version != 1 rejection.
    assert!(decode_hello(br#"{"PROTOCOLVERSION":1}"#).is_err());
}
