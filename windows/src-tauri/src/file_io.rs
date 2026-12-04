use serde::Serialize;
use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

#[cfg(target_os = "windows")]
use std::os::windows::process::CommandExt;

#[cfg(target_os = "windows")]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub const PREVIEW_TEMP_DIR_NAME: &str = "OpalDeskPreview";
const PART_EXTENSION_SUFFIX: &str = "opalpart";

/// Executable, script, shortcut, archive-disk-image, and system extensions that must NEVER be
/// directly launched via OS shell associations from remote Android files.
const BLOCKED_DIRECT_OPEN_EXTS: &[&str] = &[
    "exe",
    "bat",
    "cmd",
    "com",
    "msi",
    "msp",
    "mst",
    "ps1",
    "psm1",
    "psd1",
    "vbs",
    "vbe",
    "vb",
    "js",
    "jse",
    "wsf",
    "wsh",
    "scr",
    "pif",
    "hta",
    "reg",
    "cpl",
    "lnk",
    "url",
    "inf",
    "msc",
    "jar",
    "jnlp",
    "appref-ms",
    "gadget",
    "chm",
    "scf",
    "settingcontent-ms",
    "library-ms",
    "diagcab",
    "iso",
    "img",
    "vhd",
    "vhdx",
    "dll",
    "ocx",
    "sys",
    "drv",
    "sh",
    "bash",
    "zsh",
    "csh",
    "ksh",
    "command",
    "tool",
    "app",
    "dmg",
    "pkg",
    "apk",
    "apks",
    "apkm",
    "xapk",
];

const WINDOWS_RESERVED_DEVICE_NAMES: &[&str] = &[
    "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$", "COM1", "COM2", "COM3", "COM4", "COM5",
    "COM6", "COM7", "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7",
    "LPT8", "LPT9",
];

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SaveBinaryFileResult {
    pub saved_path: String,
    pub bytes_written: u64,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BeginDownloadResult {
    pub session_id: String,
    pub saved_path: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FinishDownloadResult {
    pub saved_path: String,
    pub bytes_written: u64,
}

struct ActiveDownload {
    base_dir: PathBuf,
    clean_name: String,
    part_path: PathBuf,
    file: Option<File>,
    bytes_written: u64,
}

pub struct FileDownloadManager {
    seq: AtomicU64,
    active: Mutex<HashMap<String, Arc<Mutex<ActiveDownload>>>>,
}

impl Default for FileDownloadManager {
    fn default() -> Self {
        Self::new()
    }
}

impl FileDownloadManager {
    pub fn new() -> Self {
        Self {
            seq: AtomicU64::new(1),
            active: Mutex::new(HashMap::new()),
        }
    }

    pub fn begin_download(
        &self,
        base_dir: &Path,
        raw_name: &str,
    ) -> Result<BeginDownloadResult, String> {
        fs::create_dir_all(base_dir).map_err(|e| format!("无法创建下载目录: {e}"))?;
        let clean_name = sanitize_filename(raw_name);
        let id_num = self.seq.fetch_add(1, Ordering::Relaxed);
        let id = format!("dl-{id_num}");
        let (part_path, file) = create_exclusive_part_file(base_dir, &id, &clean_name)?;
        let planned_path = base_dir.join(&clean_name);

        let session = Arc::new(Mutex::new(ActiveDownload {
            base_dir: base_dir.to_path_buf(),
            clean_name,
            part_path,
            file: Some(file),
            bytes_written: 0,
        }));

        let mut guard = self.active.lock().map_err(|_| "下载会话锁异常".to_string())?;
        guard.insert(id.clone(), session);
        Ok(BeginDownloadResult {
            session_id: id,
            saved_path: planned_path.to_string_lossy().into_owned(),
        })
    }

    pub fn write_chunk(&self, session_id: &str, data: &[u8]) -> Result<u64, String> {
        // Clone per-session Arc under global lock so blocking disk I/O never stalls other sessions.
        let session = {
            let guard = self.active.lock().map_err(|_| "下载会话锁异常".to_string())?;
            guard
                .get(session_id)
                .cloned()
                .ok_or_else(|| format!("下载会话不存在: {session_id}"))?
        };
        let mut entry = session.lock().map_err(|_| "下载写入锁异常".to_string())?;
        if !data.is_empty() {
            let file = entry
                .file
                .as_mut()
                .ok_or_else(|| format!("下载会话已关闭: {session_id}"))?;
            file.write_all(data)
                .map_err(|e| format!("写入下载分块失败: {e}"))?;
            entry.bytes_written = entry.bytes_written.saturating_add(data.len() as u64);
        }
        Ok(entry.bytes_written)
    }

    pub fn finish_download(&self, session_id: &str) -> Result<FinishDownloadResult, String> {
        let session = {
            let mut guard = self.active.lock().map_err(|_| "下载会话锁异常".to_string())?;
            guard
                .remove(session_id)
                .ok_or_else(|| format!("下载会话不存在: {session_id}"))?
        };
        let mut entry = session.lock().map_err(|_| "下载完成锁异常".to_string())?;
        if let Some(mut file) = entry.file.take() {
            file.flush().map_err(|e| format!("刷新文件缓冲失败: {e}"))?;
            // Dropping `file` closes the OS handle before atomic rename (required on Windows).
        }
        let final_path =
            finalize_staged_file(&entry.part_path, &entry.base_dir, &entry.clean_name)?;
        Ok(FinishDownloadResult {
            saved_path: final_path.to_string_lossy().into_owned(),
            bytes_written: entry.bytes_written,
        })
    }

    pub fn abort_download(&self, session_id: &str) {
        let removed = self
            .active
            .lock()
            .ok()
            .and_then(|mut guard| guard.remove(session_id));
        if let Some(session) = removed {
            cleanup_active_session(&session);
        }
    }

    /// Aborts and removes all in-flight `.opalpart` staging files (called on app exit).
    pub fn abort_all(&self) {
        let sessions: Vec<Arc<Mutex<ActiveDownload>>> = self
            .active
            .lock()
            .ok()
            .map(|mut guard| guard.drain().map(|(_, v)| v).collect())
            .unwrap_or_default();
        for session in sessions {
            cleanup_active_session(&session);
        }
    }
}

fn cleanup_active_session(session: &Arc<Mutex<ActiveDownload>>) {
    if let Ok(mut entry) = session.lock() {
        entry.file.take();
        let _ = fs::remove_file(&entry.part_path);
    }
}

fn create_exclusive_part_file(
    base_dir: &Path,
    tag: &str,
    clean_name: &str,
) -> Result<(PathBuf, File), String> {
    let pid = std::process::id();
    let short_name: String = clean_name.chars().take(64).collect();
    for attempt in 0..100u32 {
        let part_name = if attempt == 0 {
            format!(".{short_name}.{pid}.{tag}.{PART_EXTENSION_SUFFIX}")
        } else {
            format!(".{short_name}.{pid}.{tag}_{attempt}.{PART_EXTENSION_SUFFIX}")
        };
        let part_path = base_dir.join(part_name);
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&part_path)
        {
            Ok(file) => return Ok((part_path, file)),
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(err) => return Err(format!("无法创建临时下载文件: {err}")),
        }
    }
    Err("无法分配唯一临时下载文件".to_string())
}

/// Atomically moves a completed `.opalpart` file to a collision-free final filename inside `dir`
/// (`name.ext` -> `name (1).ext`) without TOCTOU races.
fn finalize_staged_file(part_path: &Path, dir: &Path, clean_name: &str) -> Result<PathBuf, String> {
    let candidates = build_unique_name_candidates(dir, clean_name);
    for candidate in candidates {
        match fs::hard_link(part_path, &candidate) {
            Ok(()) => {
                let _ = fs::remove_file(part_path);
                return Ok(candidate);
            }
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => {
                // Fallback for filesystems without hard-link support (e.g. FAT32/exFAT):
                // claim destination exclusively or rename when absent.
                if !candidate.exists() && fs::rename(part_path, &candidate).is_ok() {
                    return Ok(candidate);
                }
            }
        }
    }
    let fallback = resolve_unique_path(dir, clean_name);
    fs::rename(part_path, &fallback).map_err(|e| {
        let _ = fs::remove_file(part_path);
        format!("保存最终文件失败: {e}")
    })?;
    Ok(fallback)
}

fn build_unique_name_candidates(dir: &Path, clean_name: &str) -> Vec<PathBuf> {
    let mut out = Vec::with_capacity(64);
    out.push(dir.join(clean_name));
    let stem = Path::new(clean_name)
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or(clean_name);
    let ext = Path::new(clean_name)
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or("");
    for idx in 1..=999 {
        let candidate_name = if ext.is_empty() {
            format!("{stem} ({idx})")
        } else {
            format!("{stem} ({idx}).{ext}")
        };
        out.push(dir.join(candidate_name));
    }
    out
}

pub fn preview_temp_dir() -> PathBuf {
    std::env::temp_dir().join(PREVIEW_TEMP_DIR_NAME)
}

/// Removes stale files inside `%TEMP%\OpalDeskPreview` on startup and app exit.
pub fn cleanup_preview_temp_dir() {
    let dir = preview_temp_dir();
    if !dir.is_dir() {
        return;
    }
    if let Ok(entries) = fs::read_dir(&dir) {
        for entry in entries.flatten() {
            let p = entry.path();
            if p.is_file() {
                let _ = fs::remove_file(p);
            } else if p.is_dir() {
                let _ = fs::remove_dir_all(p);
            }
        }
    }
}

/// Deletes a single cached preview file strictly constrained inside `%TEMP%\OpalDeskPreview`.
pub fn remove_temp_preview_file(raw_path: &str) -> Result<bool, String> {
    let preview_root = preview_temp_dir();
    let Ok(canon_root) = fs::canonicalize(&preview_root) else {
        return Ok(false);
    };
    let path = PathBuf::from(raw_path.trim());
    let Ok(canon_target) = fs::canonicalize(&path) else {
        return Ok(false);
    };
    if !canon_target.starts_with(&canon_root) || !canon_target.is_file() {
        return Err("拒绝删除预览目录之外的路径".to_string());
    }
    fs::remove_file(&canon_target).map_err(|e| format!("清理临时预览文件失败: {e}"))?;
    Ok(true)
}

pub fn is_windows_reserved_device_name(filename: &str) -> bool {
    let base_stem = filename
        .split('.')
        .next()
        .unwrap_or(filename)
        .trim_end_matches([' ', '.']);
    WINDOWS_RESERVED_DEVICE_NAMES
        .iter()
        .any(|reserved| base_stem.eq_ignore_ascii_case(reserved))
}

/// Strips directory separators, traversal segments, Windows-illegal characters, shell
/// metacharacters (`&`, `^`, `%`, `!`), and neutralizes Windows reserved DOS device names.
pub fn sanitize_filename(raw: &str) -> String {
    let base = raw
        .trim()
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or("opaldesk_file.bin");
    let cleaned: String = base
        .chars()
        .filter(|&c| {
            !matches!(
                c,
                '<' | '>'
                    | ':'
                    | '"'
                    | '/'
                    | '\\'
                    | '|'
                    | '?'
                    | '*'
                    | '&'
                    | '^'
                    | '%'
                    | '!'
                    | '\0'..='\x1f'
            )
        })
        .collect();
    let trimmed = cleaned.trim().trim_matches('.').trim();
    if trimmed.is_empty() {
        return "opaldesk_file.bin".to_string();
    }
    let truncated: String = trimmed.chars().take(180).collect();
    if is_windows_reserved_device_name(&truncated) {
        format!("_{truncated}")
    } else {
        truncated
    }
}

/// Resolves a collision-free file path inside `dir` (`name.ext` -> `name (1).ext`).
pub fn resolve_unique_path(dir: &Path, clean_name: &str) -> PathBuf {
    let initial = dir.join(clean_name);
    if !initial.exists() {
        return initial;
    }
    let stem = Path::new(clean_name)
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or(clean_name);
    let ext = Path::new(clean_name)
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or("");
    for idx in 1..=999 {
        let candidate_name = if ext.is_empty() {
            format!("{stem} ({idx})")
        } else {
            format!("{stem} ({idx}).{ext}")
        };
        let cand = dir.join(candidate_name);
        if !cand.exists() {
            return cand;
        }
    }
    dir.join(format!(
        "{stem}_{}.{}",
        std::process::id(),
        if ext.is_empty() { "bin" } else { ext }
    ))
}

pub fn save_binary_file_to_dir(
    dir: &Path,
    raw_name: &str,
    data: &[u8],
) -> Result<SaveBinaryFileResult, String> {
    fs::create_dir_all(dir).map_err(|e| format!("无法创建目标目录: {e}"))?;
    let clean = sanitize_filename(raw_name);
    let tag = format!(
        "save-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
    );
    let (part_path, mut file) = create_exclusive_part_file(dir, &tag, &clean)?;
    if let Err(err) = file.write_all(data).and_then(|_| file.flush()) {
        drop(file);
        let _ = fs::remove_file(&part_path);
        return Err(format!("写入文件失败: {err}"));
    }
    drop(file);
    let target = finalize_staged_file(&part_path, dir, &clean)?;
    Ok(SaveBinaryFileResult {
        saved_path: target.to_string_lossy().into_owned(),
        bytes_written: data.len() as u64,
    })
}

pub fn is_blocked_open_extension(path: &Path) -> bool {
    let Some(file_name) = path.file_name().and_then(|s| s.to_str()) else {
        return true;
    };
    // Reject NTFS Alternate Data Streams (`file.txt:evil.exe`) and trailing-dot spoofing.
    if file_name.contains(':') {
        return true;
    }
    let normalized = file_name.trim_end_matches([' ', '.']);
    let Some(ext) = Path::new(normalized).extension().and_then(|s| s.to_str()) else {
        return false;
    };
    let lower = ext.to_ascii_lowercase();
    BLOCKED_DIRECT_OPEN_EXTS.contains(&lower.as_str())
}

pub fn validate_open_file_target(
    raw_path: &str,
    allowed_roots: &[PathBuf],
) -> Result<PathBuf, String> {
    let trimmed = raw_path.trim();
    if trimmed.is_empty() {
        return Err("文件路径不能为空".to_string());
    }
    let path = PathBuf::from(trimmed);
    let canonical = fs::canonicalize(&path).map_err(|_| "文件不存在或已被移动".to_string())?;
    if !canonical.is_file() {
        return Err("仅允许直接打开本地普通文件".to_string());
    }
    if is_blocked_open_extension(&canonical) {
        return Err("出于安全策略，已禁止直接打开可执行文件、脚本或快捷方式".to_string());
    }
    if !allowed_roots.is_empty() {
        let within_allowed = allowed_roots.iter().any(|root| {
            fs::canonicalize(root)
                .map(|canon_root| canonical.starts_with(&canon_root))
                .unwrap_or(false)
        });
        if !within_allowed {
            return Err("出于安全策略，仅允许打开下载、桌面或预览目录中的文件".to_string());
        }
    }
    Ok(canonical)
}

pub fn reveal_in_explorer(raw_path: &str) -> Result<(), String> {
    let path = PathBuf::from(raw_path.trim());
    if !path.exists() {
        return Err("文件不存在或已被移动".to_string());
    }
    #[cfg(target_os = "windows")]
    {
        let display = strip_win_verbatim_prefix(&path);
        let arg = format!("/select,{display}");
        let mut cmd = Command::new("explorer.exe");
        cmd.arg(arg).creation_flags(CREATE_NO_WINDOW);
        cmd.spawn()
            .map_err(|e| format!("无法打开资源管理器: {e}"))?;
        return Ok(());
    }
    #[cfg(target_os = "macos")]
    {
        Command::new("open")
            .arg("-R")
            .arg(&path)
            .spawn()
            .map_err(|e| format!("无法打开 Finder: {e}"))?;
        return Ok(());
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        let dir = path.parent().unwrap_or(&path);
        Command::new("xdg-open")
            .arg(dir)
            .spawn()
            .map_err(|e| format!("无法打开文件管理器: {e}"))?;
        Ok(())
    }
}

pub fn open_file_in_os_checked(raw_path: &str, allowed_roots: &[PathBuf]) -> Result<(), String> {
    let canonical = validate_open_file_target(raw_path, allowed_roots)?;
    #[cfg(target_os = "windows")]
    {
        return shell_execute_open_windows(&canonical);
    }
    #[cfg(target_os = "macos")]
    {
        Command::new("open")
            .arg(&canonical)
            .spawn()
            .map_err(|e| format!("无法打开文件: {e}"))?;
        return Ok(());
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        Command::new("xdg-open")
            .arg(&canonical)
            .spawn()
            .map_err(|e| format!("无法打开文件: {e}"))?;
        Ok(())
    }
}

#[cfg(target_os = "windows")]
fn strip_win_verbatim_prefix(path: &Path) -> String {
    let raw = path.to_string_lossy();
    if let Some(unc) = raw.strip_prefix(r"\\?\UNC\") {
        return format!(r"\\{unc}");
    }
    raw.strip_prefix(r"\\?\").unwrap_or(&raw).to_string()
}

/// Launches a validated non-executable document via direct Win32 `ShellExecuteW` (zero `cmd.exe`
/// shell invocation, zero metacharacter parsing).
#[cfg(target_os = "windows")]
fn shell_execute_open_windows(path: &Path) -> Result<(), String> {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;

    #[link(name = "shell32")]
    extern "system" {
        fn ShellExecuteW(
            hwnd: *mut std::ffi::c_void,
            lp_operation: *const u16,
            lp_file: *const u16,
            lp_parameters: *const u16,
            lp_directory: *const u16,
            n_show_cmd: i32,
        ) -> isize;
    }

    const SW_SHOWNORMAL: i32 = 1;
    let verb: Vec<u16> = OsStr::new("open")
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();
    let display_path = strip_win_verbatim_prefix(path);
    let file_wide: Vec<u16> = OsStr::new(&display_path)
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();

    let res = unsafe {
        ShellExecuteW(
            std::ptr::null_mut(),
            verb.as_ptr(),
            file_wide.as_ptr(),
            std::ptr::null(),
            std::ptr::null(),
            SW_SHOWNORMAL,
        )
    };
    if res <= 32 {
        return Err(format!("无法调用系统应用打开文件 (ShellExecuteW={res})"));
    }
    Ok(())
}

/// Minimal RFC 3986 percent-decoder for ASCII Tauri IPC request headers (zero extra crates).
pub fn percent_decode(raw: &str) -> String {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn temp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        std::env::temp_dir().join(format!("opaldesk_file_io_{tag}_{nanos}"))
    }

    #[test]
    fn sanitizes_traversal_illegal_chars_metachars_and_reserved_device_names() {
        assert_eq!(sanitize_filename("../../evil:file?.png"), "evilfile.png");
        assert_eq!(sanitize_filename(r"C:\Temp\my<doc>.pdf"), "mydoc.pdf");
        assert_eq!(sanitize_filename("..."), "opaldesk_file.bin");
        assert_eq!(sanitize_filename("foo&calc^%PATH%!bar.txt"), "foocalcPATHbar.txt");
        assert_eq!(sanitize_filename("CON"), "_CON");
        assert_eq!(sanitize_filename("nul.txt"), "_nul.txt");
        assert_eq!(sanitize_filename("LPT1.pdf"), "_LPT1.pdf");
        assert_eq!(sanitize_filename("COM9"), "_COM9");
        assert_eq!(percent_decode("%E5%BE%AE%E4%BF%A1%201.png"), "微信 1.png");
    }

    #[test]
    fn blocks_dangerous_extensions_and_paths_outside_allowed_roots() {
        let allowed = temp_dir("allowed_root");
        let outside = temp_dir("outside_root");
        fs::create_dir_all(&allowed).unwrap();
        fs::create_dir_all(&outside).unwrap();

        let safe_pdf = allowed.join("report.pdf");
        let bad_lnk = allowed.join("shortcut.lnk");
        let bad_ps1 = allowed.join("script.PS1");
        let bad_jar = allowed.join("app.jar");
        let outside_txt = outside.join("secret.txt");

        fs::write(&safe_pdf, b"%PDF-1.4").unwrap();
        fs::write(&bad_lnk, b"lnk").unwrap();
        fs::write(&bad_ps1, b"ps1").unwrap();
        fs::write(&bad_jar, b"jar").unwrap();
        fs::write(&outside_txt, b"secret").unwrap();

        assert!(validate_open_file_target(&safe_pdf.to_string_lossy(), &[allowed.clone()]).is_ok());
        assert!(validate_open_file_target(&bad_lnk.to_string_lossy(), &[allowed.clone()]).is_err());
        assert!(validate_open_file_target(&bad_ps1.to_string_lossy(), &[allowed.clone()]).is_err());
        assert!(validate_open_file_target(&bad_jar.to_string_lossy(), &[allowed.clone()]).is_err());
        assert!(validate_open_file_target(&outside_txt.to_string_lossy(), &[allowed.clone()]).is_err());
        assert!(validate_open_file_target(&allowed.to_string_lossy(), &[allowed.clone()]).is_err());

        let _ = fs::remove_dir_all(&allowed);
        let _ = fs::remove_dir_all(&outside);
    }

    #[test]
    fn deduplicates_colliding_filenames_stages_part_files_and_cleans_on_abort_all() {
        let dir = temp_dir("stream");
        let first = save_binary_file_to_dir(&dir, "shot.png", b"abc").expect("save first");
        let second = save_binary_file_to_dir(&dir, "shot.png", b"defg").expect("save second");
        assert_ne!(first.saved_path, second.saved_path);
        assert!(second.saved_path.ends_with("shot (1).png"));

        let mgr = FileDownloadManager::new();
        let begun = mgr.begin_download(&dir, "report.txt").expect("begin");
        // While in progress, final filename must NOT exist yet (crash-safe .opalpart staging).
        assert!(!dir.join("report.txt").exists());
        assert_eq!(mgr.write_chunk(&begun.session_id, b"hello ").expect("w1"), 6);
        assert_eq!(mgr.write_chunk(&begun.session_id, b"world").expect("w2"), 11);
        let done = mgr.finish_download(&begun.session_id).expect("finish");
        assert_eq!(done.bytes_written, 11);
        assert_eq!(fs::read_to_string(&done.saved_path).expect("read"), "hello world");

        let aborted = mgr.begin_download(&dir, "partial.bin").expect("begin abort");
        let _ = mgr.write_chunk(&aborted.session_id, b"123");
        mgr.abort_all();
        assert!(!Path::new(&aborted.saved_path).exists());
        // Verify no .opalpart files remain in directory after abort_all
        let leftover_parts: Vec<_> = fs::read_dir(&dir)
            .unwrap()
            .flatten()
            .filter(|e| e.file_name().to_string_lossy().ends_with(PART_EXTENSION_SUFFIX))
            .collect();
        assert!(leftover_parts.is_empty());

        let _ = fs::remove_dir_all(&dir);
    }
}
