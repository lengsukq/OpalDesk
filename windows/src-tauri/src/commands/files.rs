use crate::file_io::{self, BeginDownloadResult, DownloadCheckpoint, FinishDownloadResult, SaveBinaryFileResult};
use crate::shortcuts::{self, AppShortcutRecord, CreateAppShortcutRequest};
use crate::DesktopState;
use std::path::PathBuf;
use std::sync::Arc;
use tauri::ipc::InvokeBody;
use tauri::Manager;

fn resolve_user_target_dir(app: &tauri::AppHandle, target_dir: &str) -> PathBuf {
    match target_dir.trim().to_ascii_lowercase().as_str() {
        "desktop" => app
            .path()
            .desktop_dir()
            .or_else(|_| app.path().download_dir())
            .unwrap_or_else(|_| std::env::temp_dir()),
        "temp" => file_io::preview_temp_dir(),
        _ => app
            .path()
            .download_dir()
            .or_else(|_| app.path().desktop_dir())
            .unwrap_or_else(|_| std::env::temp_dir()),
    }
}

#[tauri::command]
pub fn open_shared_web_link(url: String) -> Result<(), String> {
    file_io::open_shared_web_link(&url)
}

fn allowed_open_roots(app: &tauri::AppHandle) -> Vec<PathBuf> {
    let mut roots = vec![file_io::preview_temp_dir()];
    if let Ok(dl) = app.path().download_dir() {
        roots.push(dl);
    }
    if let Ok(desk) = app.path().desktop_dir() {
        roots.push(desk);
    }
    roots
}

fn header_string(request: &tauri::ipc::Request<'_>, name: &str) -> Option<String> {
    request
        .headers()
        .get(name)
        .and_then(|v| v.to_str().ok())
        .map(file_io::percent_decode)
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

pub(crate) fn extract_ipc_bytes(request: &tauri::ipc::Request<'_>) -> Result<Vec<u8>, String> {
    match request.body() {
        InvokeBody::Raw(bytes) => Ok(bytes.clone()),
        InvokeBody::Json(val) => {
            if let Some(arr) = val.as_array() {
                return json_array_to_bytes(arr);
            }
            if let Some(arr) = val.get("data").and_then(|v| v.as_array()) {
                return json_array_to_bytes(arr);
            }
            Err("缺少二进制文件数据".to_string())
        }
    }
}

fn json_array_to_bytes(arr: &[serde_json::Value]) -> Result<Vec<u8>, String> {
    let mut out = Vec::with_capacity(arr.len());
    for v in arr {
        let b = v
            .as_u64()
            .and_then(|n| u8::try_from(n).ok())
            .ok_or_else(|| "无效的二进制字节数组".to_string())?;
        out.push(b);
    }
    Ok(out)
}

#[tauri::command(async)]
pub fn save_binary_file(
    app: tauri::AppHandle,
    request: tauri::ipc::Request<'_>,
) -> Result<SaveBinaryFileResult, String> {
    let file_name = header_string(&request, "x-opal-file-name")
        .or_else(|| match request.body() {
            InvokeBody::Json(val) => val
                .get("fileName")
                .and_then(|v| v.as_str())
                .map(ToString::to_string),
            InvokeBody::Raw(_) => None,
        })
        .unwrap_or_else(|| "opaldesk_file.bin".to_string());
    let target_dir = header_string(&request, "x-opal-target-dir")
        .or_else(|| match request.body() {
            InvokeBody::Json(val) => val
                .get("targetDir")
                .and_then(|v| v.as_str())
                .map(ToString::to_string),
            InvokeBody::Raw(_) => None,
        })
        .unwrap_or_else(|| "desktop".to_string());
    let data = extract_ipc_bytes(&request)?;
    let dir = resolve_user_target_dir(&app, &target_dir);
    file_io::save_binary_file_to_dir(&dir, &file_name, &data)
}

#[tauri::command(async)]
pub fn begin_file_download(
    app: tauri::AppHandle,
    state: tauri::State<'_, DesktopState>,
    file_name: String,
    subdir: Option<String>,
    checkpoint_key: Option<String>,
    expected_total: Option<u64>,
) -> Result<BeginDownloadResult, String> {
    let dir = resolve_user_target_dir(&app, subdir.as_deref().unwrap_or("downloads"));
    match (checkpoint_key, expected_total) {
        (Some(key), Some(total)) if subdir.as_deref().unwrap_or("downloads") == "downloads" =>
            state.file_downloads.begin_resumable_download(&dir, &file_name, &key, total),
        (None, None) => state.file_downloads.begin_download(&dir, &file_name),
        _ => Err("Invalid download checkpoint arguments".into()),
    }
}

#[tauri::command(async)]
pub fn suspend_file_download(state: tauri::State<'_, DesktopState>, session_id: String) -> Result<(), String> {
    state.file_downloads.suspend_download(&session_id)
}

#[tauri::command(async)]
pub fn write_file_download_chunk(
    state: tauri::State<'_, DesktopState>,
    request: tauri::ipc::Request<'_>,
) -> Result<u64, String> {
    let session_id = header_string(&request, "x-opal-session-id")
        .or_else(|| match request.body() {
            InvokeBody::Json(val) => val
                .get("sessionId")
                .and_then(|v| v.as_str())
                .map(ToString::to_string),
            InvokeBody::Raw(_) => None,
        })
        .ok_or_else(|| "缺少下载会话 ID".to_string())?;
    let data = extract_ipc_bytes(&request)?;
    state.file_downloads.write_chunk(&session_id, &data)
}

#[tauri::command(async)]
pub fn file_download_checkpoint(state: tauri::State<'_, DesktopState>, session_id: String) -> Result<DownloadCheckpoint, String> {
    state.file_downloads.checkpoint(&session_id)
}

#[tauri::command(async)]
pub fn finish_file_download(
    state: tauri::State<'_, DesktopState>,
    session_id: String,
) -> Result<FinishDownloadResult, String> {
    state.file_downloads.finish_download(&session_id)
}

#[tauri::command(async)]
pub fn abort_file_download(state: tauri::State<'_, DesktopState>, session_id: String) {
    state.file_downloads.abort_download(&session_id);
}

#[tauri::command(async)]
pub fn remove_temp_preview_file(path: String) -> Result<bool, String> {
    file_io::remove_temp_preview_file(&path)
}

#[tauri::command]
pub fn reveal_in_explorer(path: String) -> Result<(), String> {
    file_io::reveal_in_explorer(&path)
}

#[tauri::command]
pub fn open_file_in_os(app: tauri::AppHandle, path: String) -> Result<(), String> {
    let roots = allowed_open_roots(&app);
    file_io::open_file_in_os_checked(&path, &roots)
}

#[tauri::command]
pub async fn create_app_shortcut(
    app: tauri::AppHandle,
    state: tauri::State<'_, DesktopState>,
    req: CreateAppShortcutRequest,
) -> Result<AppShortcutRecord, String> {
    let desktop_dir = resolve_user_target_dir(&app, "desktop");
    let store = Arc::clone(&state.shortcut_store);
    tokio::task::spawn_blocking(move || shortcuts::create_desktop_shortcut(&desktop_dir, &req, &store))
        .await
        .map_err(|e| format!("创建快捷方式任务异常: {e}"))?
}

#[tauri::command]
pub fn list_app_shortcuts(state: tauri::State<'_, DesktopState>) -> Vec<AppShortcutRecord> {
    state.shortcut_store.list()
}

#[tauri::command]
pub fn remove_app_shortcut(
    state: tauri::State<'_, DesktopState>,
    pkg: String,
) -> Result<bool, String> {
    state.shortcut_store.remove(&pkg)
}

#[tauri::command]
pub async fn register_url_protocol() -> Result<bool, String> {
    tokio::task::spawn_blocking(shortcuts::register_url_protocol)
        .await
        .map_err(|e| format!("注册协议任务异常: {e}"))?
}
