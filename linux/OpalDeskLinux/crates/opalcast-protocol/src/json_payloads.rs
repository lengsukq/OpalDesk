//! UTF-8 JSON payload codecs: HELLO, AUTH_RESULT, DEVICE_STATE, APP_LIST,
//! IME_REQUEST, WINDOW_ACTION, FILE_OP_REQUEST.
//!
//! Field names and missing-field defaults mirror the daemon's `SimpleJson`
//! codecs (`OpalCastSessionPayloads.decodeHello`,
//! `OpalCastClientTestCodec.decodeDeviceState`, …). Unknown JSON fields are
//! ignored for forward compatibility, so legacy v1.0 payloads that lack
//! v1.1+ fields decode safely to the daemon's documented defaults and never
//! panic. `serde` models below are private implementation details; the
//! public API only exchanges contract types.

use opal_contract::{
    AppEntry, AuthInfo, DeviceStateInfo, FileOpRequest, HelloInfo, UdpOffer, WindowActionCmd,
    OPALCAST_PROTOCOL_VERSION,
};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::error::ProtocolError;

// ------------------------------------------------------- default helpers
// Each mirrors the corresponding `SimpleJson` decode default on the daemon.

fn d_client_name() -> String {
    "Mac".to_owned()
}

fn d_hevc() -> String {
    "hevc".to_owned()
}

fn d_desktop() -> String {
    "desktop".to_owned()
}

fn d_android() -> String {
    "Android".to_owned()
}

fn d_fullscreen() -> String {
    "FULLSCREEN".to_owned()
}

fn d_w1920() -> u32 {
    1920
}

fn d_h1080() -> u32 {
    1080
}

fn d_dpi240() -> u32 {
    240
}

fn d_fps60() -> u32 {
    60
}

fn d_bitrate12000() -> u32 {
    12000
}

fn d_audio_enabled() -> bool {
    true
}

fn d_w1920i() -> i32 {
    1920
}

fn d_h1080i() -> i32 {
    1080
}

fn d_dpi240i() -> i32 {
    240
}

fn d_bitrate12000i() -> i32 {
    12000
}

fn d_battery_unknown() -> i32 {
    -1
}

fn d_task_unknown() -> i32 {
    -1
}

fn d_fps_f64() -> f64 {
    60.0
}

// --------------------------------------------------------- small helpers

fn utf8_error(context: &str, err: std::str::Utf8Error) -> ProtocolError {
    ProtocolError::Invalid(format!("{context}: {err}"))
}

fn json_error(context: &str, err: serde_json::Error) -> ProtocolError {
    ProtocolError::Invalid(format!("{context}: {err}"))
}

fn put_str(obj: &mut Map<String, Value>, key: &str, value: &str) {
    obj.insert(key.to_owned(), Value::String(value.to_owned()));
}

fn put_bool(obj: &mut Map<String, Value>, key: &str, value: bool) {
    obj.insert(key.to_owned(), Value::Bool(value));
}

fn put_i32(obj: &mut Map<String, Value>, key: &str, value: i32) {
    obj.insert(key.to_owned(), Value::from(value));
}

fn put_u32(obj: &mut Map<String, Value>, key: &str, value: u32) {
    obj.insert(key.to_owned(), Value::from(value));
}

/// Requires a UTF-8 JSON payload of at least `min` bytes (mirroring the
/// daemon's `payload.length < 2` style guards) and parses it.
fn parse_json(context: &str, payload: &[u8], min_len: usize) -> Result<Value, ProtocolError> {
    if payload.len() < min_len {
        return Err(ProtocolError::Truncated {
            expected_min: min_len,
            actual: payload.len(),
        });
    }
    let text = std::str::from_utf8(payload)
        .map_err(|err| utf8_error(&format!("{context} is not valid UTF-8"), err))?;
    serde_json::from_str(text).map_err(|err| json_error(&format!("invalid {context} JSON"), err))
}

// ============================================================== HELLO

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct HelloJson {
    protocol_version: i32,
    #[serde(default = "d_client_name")]
    client_name: String,
    #[serde(default)]
    client_id: String,
    #[serde(default = "d_hevc")]
    preferred_codec: String,
    #[serde(default = "d_w1920")]
    width: u32,
    #[serde(default = "d_h1080")]
    height: u32,
    #[serde(default = "d_dpi240")]
    dpi: u32,
    #[serde(default = "d_fps60")]
    fps: u32,
    #[serde(default = "d_bitrate12000")]
    bitrate_kbps: u32,
    #[serde(default)]
    display_mode: u8,
    #[serde(default = "d_audio_enabled")]
    audio_enabled: bool,
    #[serde(default)]
    auth_token: String,
    #[serde(default)]
    pin_code: String,
    #[serde(default)]
    transport_hint: String,
    #[serde(default = "d_desktop")]
    session_role: String,
    #[serde(default)]
    app_package: String,
    #[serde(default)]
    app_activity: String,
    #[serde(default)]
    client_platform: String,
    #[serde(default)]
    app_user_id: u32,
    #[serde(default)]
    udp_media_port: u16,
    #[serde(default)]
    udp_fec_pct: u8,
}

/// Encodes a HELLO payload (UTF-8 JSON, [`frame_type::HELLO`]).
///
/// `protocolVersion` is pinned to [`OPALCAST_PROTOCOL_VERSION`] (the daemon
/// requires exactly 1). Every contract field is emitted; the daemon applies
/// safe defaults for anything it does not recognize. The daemon has no
/// branch for `clientPlatform = "linux"`.
pub fn encode_hello(info: &HelloInfo) -> Vec<u8> {
    let json = HelloJson {
        protocol_version: OPALCAST_PROTOCOL_VERSION,
        client_name: info.client_name.clone(),
        client_id: info.client_id.clone(),
        preferred_codec: info.preferred_codec.clone(),
        width: info.width,
        height: info.height,
        dpi: info.dpi,
        fps: info.fps,
        bitrate_kbps: info.bitrate_kbps,
        display_mode: info.display_mode,
        audio_enabled: info.audio_enabled,
        auth_token: info.auth_token.clone(),
        pin_code: info.pin_code.clone(),
        transport_hint: info.transport_hint.clone(),
        session_role: info.session_role.clone(),
        app_package: info.app_package.clone(),
        app_activity: info.app_activity.clone(),
        client_platform: info.client_platform.clone(),
        app_user_id: info.app_user_id,
        udp_media_port: info.udp_media_port,
        udp_fec_pct: info.udp_fec_pct,
    };
    serde_json::to_vec(&json).expect("HELLO JSON serialization is infallible")
}

/// Decodes a HELLO payload (UTF-8 JSON) into [`HelloInfo`].
///
/// Missing fields fall back to the daemon's `decodeHello` defaults
/// (`clientName="Mac"`, `preferredCodec="hevc"`, 1920×1080@240dpi,
/// `fps=60`, `bitrateKbps=12000`, `audioEnabled=true`,
/// `sessionRole="desktop"`, …). `protocolVersion` must be exactly
/// [`OPALCAST_PROTOCOL_VERSION`], matching the daemon handshake handler.
pub fn decode_hello(payload: &[u8]) -> Result<HelloInfo, ProtocolError> {
    let value = parse_json("HELLO", payload, 2)?;
    let json: HelloJson =
        serde_json::from_value(value).map_err(|err| json_error("invalid HELLO JSON", err))?;
    if json.protocol_version != OPALCAST_PROTOCOL_VERSION {
        return Err(ProtocolError::Invalid(format!(
            "protocolVersion must be {OPALCAST_PROTOCOL_VERSION}, got {}",
            json.protocol_version
        )));
    }
    Ok(HelloInfo {
        client_name: json.client_name,
        client_id: json.client_id,
        preferred_codec: json.preferred_codec,
        width: json.width,
        height: json.height,
        dpi: json.dpi,
        fps: json.fps,
        bitrate_kbps: json.bitrate_kbps,
        display_mode: json.display_mode,
        audio_enabled: json.audio_enabled,
        auth_token: json.auth_token,
        pin_code: json.pin_code,
        transport_hint: json.transport_hint,
        session_role: json.session_role,
        app_package: json.app_package,
        app_activity: json.app_activity,
        client_platform: json.client_platform,
        app_user_id: json.app_user_id,
        udp_media_port: json.udp_media_port,
        udp_fec_pct: json.udp_fec_pct,
    })
}

// ========================================================= AUTH_RESULT

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AuthResultJson {
    #[serde(default)]
    ok: Option<bool>,
    #[serde(default)]
    auth_token: String,
    #[serde(default)]
    message: String,
    #[serde(default)]
    device_name: String,
    #[serde(default)]
    cert_fingerprint: String,
    #[serde(default)]
    permanent: bool,
    #[serde(default)]
    udp_media_port: u16,
    #[serde(default)]
    udp_session_id: u32,
    #[serde(default)]
    udp_key_base64: String,
    #[serde(default)]
    udp_fec_pct: u8,
}

/// Encodes an AUTH_RESULT payload: **one leading ok byte** (`0x01`/`0x00`,
/// mirroring `OpalCastSessionPayloads.encodeAuthResult`) followed by the
/// UTF-8 JSON object `ok/authToken/permanent/message/deviceName/
/// certFingerprint` plus `udpMediaPort/udpSessionId/udpKeyBase64/udpFecPct`
/// only when a UDP offer with a non-zero port is present.
pub fn encode_auth_result(info: &AuthInfo) -> Vec<u8> {
    let mut obj = Map::new();
    put_bool(&mut obj, "ok", info.ok);
    put_str(&mut obj, "authToken", &info.auth_token);
    put_bool(&mut obj, "permanent", info.permanent);
    put_str(&mut obj, "message", &info.message);
    put_str(&mut obj, "deviceName", &info.device_name);
    put_str(&mut obj, "certFingerprint", &info.cert_fingerprint);
    if let Some(udp) = info.udp.as_ref().filter(|offer| offer.media_port > 0) {
        put_u32(&mut obj, "udpMediaPort", u32::from(udp.media_port));
        put_u32(&mut obj, "udpSessionId", udp.session_id);
        put_str(&mut obj, "udpKeyBase64", &udp.key_base64);
        put_u32(&mut obj, "udpFecPct", u32::from(udp.fec_pct));
    }
    let mut out = Vec::with_capacity(obj.len() * 16 + 1);
    out.push(u8::from(info.ok));
    out.extend_from_slice(
        &serde_json::to_vec(&obj).expect("AUTH_RESULT JSON serialization is infallible"),
    );
    out
}

/// Decodes an AUTH_RESULT payload (1-byte ok flag + UTF-8 JSON).
///
/// The final `ok` is `(leading byte != 0) && json.ok` where a missing JSON
/// `ok` falls back to the leading byte — identical to
/// `OpalCastClientTestCodec.decodeAuthResult`. The UDP offer is present
/// only when `udpMediaPort > 0`.
pub fn decode_auth_result(payload: &[u8]) -> Result<AuthInfo, ProtocolError> {
    if payload.len() < 3 {
        return Err(ProtocolError::Truncated {
            expected_min: 3,
            actual: payload.len(),
        });
    }
    let ok_byte = payload[0] != 0;
    let text = std::str::from_utf8(&payload[1..])
        .map_err(|err| utf8_error("AUTH_RESULT is not valid UTF-8", err))?;
    let json: AuthResultJson =
        serde_json::from_str(text).map_err(|err| json_error("invalid AUTH_RESULT JSON", err))?;
    let ok = ok_byte && json.ok.unwrap_or(ok_byte);
    let udp = if json.udp_media_port > 0 {
        Some(UdpOffer {
            media_port: json.udp_media_port,
            session_id: json.udp_session_id,
            key_base64: json.udp_key_base64,
            fec_pct: json.udp_fec_pct,
        })
    } else {
        None
    };
    Ok(AuthInfo {
        ok,
        auth_token: json.auth_token,
        message: json.message,
        device_name: json.device_name,
        cert_fingerprint: json.cert_fingerprint,
        permanent: json.permanent,
        udp,
    })
}

// ======================================================== DEVICE_STATE

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct DeviceStateJson {
    #[serde(default = "d_android")]
    device_name: String,
    #[serde(default)]
    sink_type: i32,
    #[serde(default)]
    display_mode: i32,
    #[serde(default = "d_w1920i")]
    width: i32,
    #[serde(default = "d_h1080i")]
    height: i32,
    #[serde(default = "d_dpi240i")]
    dpi: i32,
    #[serde(default = "d_fps_f64")]
    fps: f64,
    #[serde(default)]
    rotation: i32,
    #[serde(default = "d_bitrate12000i")]
    bitrate_kbps: i32,
    #[serde(default = "d_battery_unknown")]
    battery_pct: i32,
    #[serde(default)]
    blackout: bool,
    #[serde(default)]
    audio_enabled: bool,
    #[serde(default = "d_fullscreen")]
    active_layout_mode: String,
    #[serde(default)]
    top_app_package: String,
    #[serde(default)]
    top_app_label: String,
    #[serde(default)]
    fullscreen_window_title: String,
}

/// Encodes a DEVICE_STATE payload (UTF-8 JSON). Every contract field is
/// emitted (used by mock daemons and roundtrip tests).
///
/// Note: the daemon JSON also carries v1.1 fields without contract slots
/// (`injectStatus`, `adaptiveSingleEnabled`, `defaultSingleWidthDp`,
/// `tilingSlots`, `tilingRatios`, `hostTopAppPackage/Label`); the daemon
/// applies safe defaults for those when absent.
pub fn encode_device_state(state: &DeviceStateInfo) -> Vec<u8> {
    let json = DeviceStateJson {
        device_name: state.device_name.clone(),
        sink_type: state.sink_type,
        display_mode: state.display_mode,
        width: state.width,
        height: state.height,
        dpi: state.dpi,
        fps: state.fps,
        rotation: state.rotation,
        bitrate_kbps: state.bitrate_kbps,
        battery_pct: state.battery_pct,
        blackout: state.blackout,
        audio_enabled: state.audio_enabled,
        active_layout_mode: state.active_layout_mode.clone(),
        top_app_package: state.top_app_package.clone(),
        top_app_label: state.top_app_label.clone(),
        fullscreen_window_title: state.fullscreen_window_title.clone(),
    };
    serde_json::to_vec(&json).expect("DEVICE_STATE JSON serialization is infallible")
}

/// Decodes a DEVICE_STATE payload (UTF-8 JSON) into [`DeviceStateInfo`].
///
/// Defaults mirror `OpalCastClientTestCodec.decodeDeviceState`:
/// `deviceName="Android"`, 1920×1080@240dpi, `fps=60.0`,
/// `bitrateKbps=12000`, `batteryPct=-1` (unknown), `audioEnabled=false`,
/// `activeLayoutMode="FULLSCREEN"`, empty app/window strings.
pub fn decode_device_state(payload: &[u8]) -> Result<DeviceStateInfo, ProtocolError> {
    let value = parse_json("DEVICE_STATE", payload, 2)?;
    let json: DeviceStateJson = serde_json::from_value(value)
        .map_err(|err| json_error("invalid DEVICE_STATE JSON", err))?;
    Ok(DeviceStateInfo {
        device_name: json.device_name,
        sink_type: json.sink_type,
        display_mode: json.display_mode,
        width: json.width,
        height: json.height,
        dpi: json.dpi,
        fps: json.fps,
        rotation: json.rotation,
        bitrate_kbps: json.bitrate_kbps,
        battery_pct: json.battery_pct,
        blackout: json.blackout,
        audio_enabled: json.audio_enabled,
        active_layout_mode: json.active_layout_mode,
        top_app_package: json.top_app_package,
        top_app_label: json.top_app_label,
        fullscreen_window_title: json.fullscreen_window_title,
    })
}

// ============================================================ APP_LIST

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AppEntryJson {
    #[serde(default)]
    pkg: String,
    #[serde(default)]
    cls: String,
    #[serde(default)]
    label: String,
    #[serde(default)]
    running_on_ext: bool,
    #[serde(default = "d_task_unknown")]
    task_id: i32,
    #[serde(default)]
    icon: String,
    #[serde(default)]
    open_count: u32,
    #[serde(default)]
    user_id: u32,
    #[serde(default)]
    profile_type: String,
}

#[derive(Deserialize)]
struct AppListJson {
    #[serde(default)]
    apps: Vec<AppEntryJson>,
}

/// Encodes an APP_LIST payload (UTF-8 JSON) following
/// `OpalCastSessionPayloads.encodeAppList`: `pkg/cls/label/runningOnExt/
/// taskId/openCount` always; `userId` only when `> 0` (and `profileType`
/// only alongside a non-zero `userId` and non-empty value); the base64 PNG
/// under key `"icon"` only when non-empty.
pub fn encode_app_list(entries: &[AppEntry]) -> Vec<u8> {
    let mut apps = Vec::with_capacity(entries.len());
    for entry in entries {
        let mut obj = Map::new();
        put_str(&mut obj, "pkg", &entry.pkg);
        put_str(&mut obj, "cls", &entry.cls);
        put_str(&mut obj, "label", &entry.label);
        put_bool(&mut obj, "runningOnExt", entry.running_on_ext);
        put_i32(&mut obj, "taskId", entry.task_id);
        put_u32(&mut obj, "openCount", entry.open_count);
        if entry.user_id > 0 {
            put_u32(&mut obj, "userId", entry.user_id);
            if !entry.profile_type.is_empty() {
                put_str(&mut obj, "profileType", &entry.profile_type);
            }
        }
        if !entry.icon_png_base64.is_empty() {
            put_str(&mut obj, "icon", &entry.icon_png_base64);
        }
        apps.push(Value::Object(obj));
    }
    let mut root = Map::new();
    root.insert("apps".to_owned(), Value::Array(apps));
    serde_json::to_vec(&root).expect("APP_LIST JSON serialization is infallible")
}

/// Decodes an APP_LIST payload (UTF-8 JSON) into [`AppEntry`] items.
///
/// Missing per-app fields default like
/// `OpalCastClientTestCodec.decodeAppList` (`taskId=-1`, `openCount=0`,
/// `userId=0`, `icon=""`); a missing `apps` array yields an empty list.
pub fn decode_app_list(payload: &[u8]) -> Result<Vec<AppEntry>, ProtocolError> {
    let value = parse_json("APP_LIST", payload, 2)?;
    let json: AppListJson =
        serde_json::from_value(value).map_err(|err| json_error("invalid APP_LIST JSON", err))?;
    Ok(json
        .apps
        .into_iter()
        .map(|app| AppEntry {
            pkg: app.pkg,
            cls: app.cls,
            label: app.label,
            running_on_ext: app.running_on_ext,
            task_id: app.task_id,
            icon_png_base64: app.icon,
            open_count: app.open_count,
            user_id: app.user_id,
            profile_type: app.profile_type,
        })
        .collect())
}

// ========================================================= IME_REQUEST

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ImeRequestJson {
    #[serde(default)]
    show: bool,
    #[serde(default)]
    input_type: u32,
}

/// Encodes an IME_REQUEST payload (UTF-8 JSON `{show, inputType}`),
/// mirroring `OpalCastSessionPayloads.encodeImeRequest`.
pub fn encode_ime_request(show: bool, input_type: u32) -> Vec<u8> {
    let json = ImeRequestJson { show, input_type };
    serde_json::to_vec(&json).expect("IME_REQUEST JSON serialization is infallible")
}

/// Decodes an IME_REQUEST payload into `(show, input_type)`.
pub fn decode_ime_request(payload: &[u8]) -> Result<(bool, u32), ProtocolError> {
    let value = parse_json("IME_REQUEST", payload, 2)?;
    let json: ImeRequestJson =
        serde_json::from_value(value).map_err(|err| json_error("invalid IME_REQUEST JSON", err))?;
    Ok((json.show, json.input_type))
}

// ======================================================= WINDOW_ACTION

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct WindowActionJson {
    #[serde(default)]
    action: String,
    #[serde(default)]
    pkg: String,
    #[serde(default)]
    cls: String,
    #[serde(default = "d_task_unknown")]
    task_id: i32,
    #[serde(default)]
    left: Option<i32>,
    #[serde(default)]
    top: Option<i32>,
    #[serde(default)]
    right: Option<i32>,
    #[serde(default)]
    bottom: Option<i32>,
    #[serde(default)]
    user_id: i32,
}

/// Encodes a WINDOW_ACTION payload (UTF-8 JSON) following
/// `OpalCastClientTestCodec.encodeWindowAction`: `action` always;
/// `pkg`/`cls` when non-empty; `taskId` only when `> 0` (the daemon default
/// is `-1`); `left/top/right/bottom` only when `has_bounds`; `userId` only
/// when `> 0`. Unmodeled optional daemon fields (mode/widthPct/topology/…)
/// are omitted and safely defaulted by the daemon.
pub fn encode_window_action(cmd: &WindowActionCmd) -> Result<Vec<u8>, ProtocolError> {
    if cmd.action.trim().is_empty() {
        return Err(ProtocolError::Invalid(
            "WINDOW_ACTION requires a non-empty action".to_owned(),
        ));
    }
    let mut obj = Map::new();
    put_str(&mut obj, "action", &cmd.action);
    if !cmd.pkg.is_empty() {
        put_str(&mut obj, "pkg", &cmd.pkg);
    }
    if !cmd.cls.is_empty() {
        put_str(&mut obj, "cls", &cmd.cls);
    }
    if cmd.task_id > 0 {
        put_i32(&mut obj, "taskId", cmd.task_id);
    }
    if cmd.has_bounds {
        put_i32(&mut obj, "left", cmd.left);
        put_i32(&mut obj, "top", cmd.top);
        put_i32(&mut obj, "right", cmd.right);
        put_i32(&mut obj, "bottom", cmd.bottom);
    }
    if cmd.user_id > 0 {
        put_i32(&mut obj, "userId", cmd.user_id);
    }
    Ok(serde_json::to_vec(&obj).expect("WINDOW_ACTION JSON serialization is infallible"))
}

/// Decodes a WINDOW_ACTION payload (UTF-8 JSON) into [`WindowActionCmd`].
///
/// `has_bounds` is true only when all four bound keys are present (daemon
/// semantics); `taskId` defaults to `-1`; a missing/blank `action` fails
/// like `OpalCastInputPayloads.decodeWindowAction`.
pub fn decode_window_action(payload: &[u8]) -> Result<WindowActionCmd, ProtocolError> {
    let value = parse_json("WINDOW_ACTION", payload, 2)?;
    let json: WindowActionJson = serde_json::from_value(value)
        .map_err(|err| json_error("invalid WINDOW_ACTION JSON", err))?;
    if json.action.trim().is_empty() {
        return Err(ProtocolError::Invalid(
            "WINDOW_ACTION missing action".to_owned(),
        ));
    }
    let has_bounds =
        json.left.is_some() && json.top.is_some() && json.right.is_some() && json.bottom.is_some();
    Ok(WindowActionCmd {
        action: json.action,
        pkg: json.pkg,
        cls: json.cls,
        task_id: json.task_id,
        left: json.left.unwrap_or(0),
        top: json.top.unwrap_or(0),
        right: json.right.unwrap_or(0),
        bottom: json.bottom.unwrap_or(0),
        has_bounds,
        user_id: json.user_id,
    })
}

// ===================================================== FILE_OP_REQUEST

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct FileOpRequestJson {
    #[serde(default)]
    request_id: u32,
    #[serde(default)]
    op: String,
    #[serde(default)]
    path: String,
    #[serde(default)]
    new_path: String,
    #[serde(default)]
    transfer_id: u32,
    #[serde(default)]
    max_depth: u32,
}

/// Encodes a FILE_OP_REQUEST payload (UTF-8 JSON, **not binary**) with all
/// six keys, mirroring `OpalCastFilePayloads.encodeFileOpRequest`.
pub fn encode_file_op_request(request: &FileOpRequest) -> Vec<u8> {
    let json = FileOpRequestJson {
        request_id: request.request_id,
        op: request.op.clone(),
        path: request.path.clone(),
        new_path: request.new_path.clone(),
        transfer_id: request.transfer_id,
        max_depth: request.max_depth,
    };
    serde_json::to_vec(&json).expect("FILE_OP_REQUEST JSON serialization is infallible")
}

/// Decodes a FILE_OP_REQUEST payload; a missing/blank `op` fails like
/// `OpalCastFilePayloads.decodeFileOpRequest`.
pub fn decode_file_op_request(payload: &[u8]) -> Result<FileOpRequest, ProtocolError> {
    let value = parse_json("FILE_OP_REQUEST", payload, 2)?;
    let json: FileOpRequestJson = serde_json::from_value(value)
        .map_err(|err| json_error("invalid FILE_OP_REQUEST JSON", err))?;
    if json.op.trim().is_empty() {
        return Err(ProtocolError::Invalid(
            "FILE_OP_REQUEST missing op".to_owned(),
        ));
    }
    Ok(FileOpRequest {
        request_id: json.request_id,
        op: json.op,
        path: json.path,
        new_path: json.new_path,
        transfer_id: json.transfer_id,
        max_depth: json.max_depth,
    })
}
