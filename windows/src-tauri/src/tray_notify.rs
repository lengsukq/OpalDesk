use crate::i18n::Locale;
use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};
use tauri::WebviewWindow;
use tokio::sync::Semaphore;

const MAX_CONCURRENT_TOAST_WORKERS: usize = 2;
const NOTIF_DEDUP_WINDOW: Duration = Duration::from_millis(1200);
#[cfg(target_os = "windows")]
const TOAST_PROCESS_TIMEOUT: Duration = Duration::from_secs(8);
#[cfg(target_os = "windows")]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

struct ToastRateLimiter {
    semaphore: Arc<Semaphore>,
    recent_tags: Mutex<HashMap<String, Instant>>,
}

impl ToastRateLimiter {
    fn global() -> &'static Self {
        static INSTANCE: OnceLock<ToastRateLimiter> = OnceLock::new();
        INSTANCE.get_or_init(|| ToastRateLimiter {
            semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_TOAST_WORKERS)),
            recent_tags: Mutex::new(HashMap::new()),
        })
    }

    fn should_emit(&self, dedup_key: &str) -> bool {
        let now = Instant::now();
        let Ok(mut map) = self.recent_tags.lock() else {
            return true;
        };
        map.retain(|_, ts| now.saturating_duration_since(*ts) < NOTIF_DEDUP_WINDOW);
        if map.contains_key(dedup_key) {
            return false;
        }
        map.insert(dedup_key.to_string(), now);
        true
    }
}

/// Escapes XML special characters before embedding notification text into a WinRT Toast XML payload.
pub fn xml_escape(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len() + 16);
    for ch in raw.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            c if c.is_control() && c != '\n' && c != '\t' => {}
            c => out.push(c),
        }
    }
    out
}

/// Applies native Windows 11 Mica backdrop to the main window (gracefully returns false on Win10 / non-Windows).
pub fn apply_window_mica_effect(win: &WebviewWindow) -> bool {
    #[cfg(target_os = "windows")]
    {
        use tauri::window::{Effect, EffectsBuilder};
        let effects = EffectsBuilder::new().effect(Effect::Mica).build();
        win.set_effects(Some(effects)).is_ok()
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = win;
        false
    }
}

/// Sends a native Windows 10/11 Toast notification asynchronously via WinRT ToastNotificationManager
/// with concurrency cap, duplicate burst coalescing, `kill_on_drop`, and strict process timeout.
pub async fn send_native_notification(
    title: &str,
    body: &str,
    app_label: &str,
    tag: &str,
) -> Result<bool, String> {
    let clean_title = title.trim();
    let clean_body = body.trim();
    if clean_title.is_empty() && clean_body.is_empty() {
        return Ok(false);
    }

    let dedup_key = if !tag.trim().is_empty() {
        tag.trim().to_string()
    } else {
        format!("{clean_title}|{clean_body}")
    };
    let limiter = ToastRateLimiter::global();
    if !limiter.should_emit(&dedup_key) {
        return Ok(false);
    }

    // Drop burst overflow instead of spawning unbounded powershell.exe processes.
    let Ok(permit) = limiter.semaphore.clone().try_acquire_owned() else {
        return Ok(false);
    };

    #[cfg(target_os = "windows")]
    {
        use std::os::windows::process::CommandExt;
        use std::process::Stdio;

        let header = if app_label.trim().is_empty() {
            clean_title.to_string()
        } else if clean_title.is_empty() {
            app_label.trim().to_string()
        } else {
            format!("{} · {}", app_label.trim(), clean_title)
        };
        let esc_title = xml_escape(&header.chars().take(120).collect::<String>());
        let esc_body = xml_escape(&clean_body.chars().take(240).collect::<String>());
        let xml = format!(
            "<toast><visual><binding template=\"ToastText02\"><text id=\"1\">{esc_title}</text><text id=\"2\">{esc_body}</text></binding></visual></toast>"
        );

        let script = r#"
$ErrorActionPreference = 'Stop'
try {
  $null = [Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType=WindowsRuntime]
  $null = [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType=WindowsRuntime]
  $doc = New-Object Windows.Data.Xml.Dom.XmlDocument
  $doc.LoadXml($env:OPAL_TOAST_XML)
  $toast = [Windows.UI.Notifications.ToastNotification]::new($doc)
  $aumid = '{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\WindowsPowerShell\v1.0\powershell.exe'
  try {
    $notifier = [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('io.github.lengsukq.opaldesk.desktop')
    $notifier.Show($toast)
  } catch {
    $notifier = [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier($aumid)
    $notifier.Show($toast)
  }
} catch {}
"#;
        let mut std_cmd = std::process::Command::new("powershell.exe");
        std_cmd
            .args([
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-Command",
                script,
            ])
            .env("OPAL_TOAST_XML", xml)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .creation_flags(CREATE_NO_WINDOW);

        let mut cmd = tokio::process::Command::from(std_cmd);
        cmd.kill_on_drop(true);

        tokio::spawn(async move {
            let _permit = permit;
            let _ = tokio::time::timeout(TOAST_PROCESS_TIMEOUT, cmd.status()).await;
        });
        return Ok(true);
    }

    #[cfg(not(target_os = "windows"))]
    {
        drop(permit);
        let _ = app_label;
        Ok(false)
    }
}

pub fn format_tray_tooltip(
    locale: Locale,
    connected: bool,
    device_name: &str,
    unread_count: usize,
    call_active: bool,
) -> String {
    let peer = if device_name.trim().is_empty() {
        "Android"
    } else {
        device_name.trim()
    };
    match locale {
        Locale::ZhCn => {
            if !connected {
                return "OpalDesk · 待机".to_string();
            }
            let mut parts = vec![format!("OpalDesk · 已连 {peer}")];
            if call_active {
                parts.push("通话中".to_string());
            }
            if unread_count > 0 {
                parts.push(format!("{unread_count} 条未读通知"));
            }
            parts.join(" | ")
        }
        Locale::En => {
            if !connected {
                return "OpalDesk · Idle".to_string();
            }
            let mut parts = vec![format!("OpalDesk · Connected {peer}")];
            if call_active {
                parts.push("In Call".to_string());
            }
            if unread_count > 0 {
                parts.push(format!("{unread_count} unread"));
            }
            parts.join(" | ")
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn escapes_toast_xml_safely_and_formats_localized_tray_tooltips() {
        assert_eq!(
            xml_escape("A <B> & \"C\" 'D'"),
            "A &lt;B&gt; &amp; &quot;C&quot; &apos;D&apos;"
        );
        assert_eq!(
            format_tray_tooltip(Locale::ZhCn, false, "", 0, false),
            "OpalDesk · 待机"
        );
        assert_eq!(
            format_tray_tooltip(Locale::ZhCn, true, "Xiaomi 15", 3, true),
            "OpalDesk · 已连 Xiaomi 15 | 通话中 | 3 条未读通知"
        );
        assert_eq!(
            format_tray_tooltip(Locale::En, false, "", 0, false),
            "OpalDesk · Idle"
        );
        assert_eq!(
            format_tray_tooltip(Locale::En, true, "Xiaomi 15", 3, true),
            "OpalDesk · Connected Xiaomi 15 | In Call | 3 unread"
        );
    }
}
