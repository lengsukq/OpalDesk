//! Persisted client configuration: stable client id and per-host auth
//! tokens.
//!
//! Stored as JSON at `<data-dir>/opaldesk/linux-client.json` where
//! `<data-dir>` follows the XDG base-dir spec (`$XDG_DATA_HOME` or
//! `~/.local/share`). The TOFU trust store lives next to it at
//! `<data-dir>/opaldesk/trust/` (owned by `opalcast-transport`).
//!
//! The `client_id` is generated once (16 random hex bytes from
//! `/dev/urandom`, falling back to a time/pid hash) and must never change:
//! the daemon's trust store and pairing records key on it.

use std::collections::BTreeMap;
use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};

#[cfg(unix)]
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};

use crate::error::AppError;
use crate::opal_log;

/// Owner-only mode for the config file: it carries bearer tokens the daemon
/// accepts directly, so no other local user may read it.
#[cfg(unix)]
pub const CONFIG_FILE_MODE: u32 = 0o600;
/// Owner-only mode for the `opaldesk` data directory (it contains the config
/// file and the TOFU trust store).
#[cfg(unix)]
pub const DATA_DIR_MODE: u32 = 0o700;

/// Directory layout for one client installation.
#[derive(Debug, Clone)]
pub struct DataDirs {
    /// `<data-dir>/opaldesk` (config lives here).
    pub root: PathBuf,
    /// `<data-dir>/opaldesk/trust` (TOFU trust store).
    pub trust: PathBuf,
    /// `<data-dir>/opaldesk/linux-client.json`.
    pub config_file: PathBuf,
}

impl DataDirs {
    /// Resolves the default XDG data-dir layout (`$XDG_DATA_HOME/opaldesk`
    /// or `$HOME/.local/share/opaldesk`). Falls back to the system temp
    /// directory when neither variable is set.
    pub fn default_layout() -> DataDirs {
        let base = std::env::var_os("XDG_DATA_HOME")
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
            .or_else(|| {
                std::env::var_os("HOME")
                    .map(|home| PathBuf::from(home).join(".local").join("share"))
            })
            .unwrap_or_else(std::env::temp_dir);
        let root = base.join("opaldesk");
        DataDirs {
            trust: root.join("trust"),
            config_file: root.join("linux-client.json"),
            root,
        }
    }
}

/// Persisted client state.
#[derive(Debug, Clone, Default)]
pub struct ClientConfig {
    /// Stable client identity (`HelloInfo::client_id`).
    pub client_id: String,
    /// Last accepted auth token per host (upper-cased host key as typed by
    /// the user).
    pub auth_tokens: BTreeMap<String, String>,
}

impl ClientConfig {
    /// Loads the config from `dirs`, creating it (with a fresh client id)
    /// when missing. Never fails on malformed content: a corrupt file is
    /// replaced with a fresh config (the trust store, not this file, carries
    /// security state).
    pub fn load_or_create(dirs: &DataDirs) -> Result<ClientConfig, AppError> {
        fs::create_dir_all(&dirs.root)
            .map_err(|e| AppError::Config(format!("create {}: {e}", dirs.root.display())))?;
        // The root dir holds the bearer tokens and the trust store: tighten a
        // possibly pre-existing (too permissive) directory as well.
        restrict_dir_permissions(&dirs.root);
        match fs::read(&dirs.config_file) {
            Ok(bytes) => match serde_json::from_slice::<serde_json::Value>(&bytes) {
                Ok(value) => Ok(ClientConfig::from_json(&value)),
                Err(err) => {
                    opal_log!("APP", "WARN config parse failed ({}); regenerating", err);
                    Self::write_fresh(dirs)
                }
            },
            Err(_) => Self::write_fresh(dirs),
        }
    }

    fn from_json(value: &serde_json::Value) -> ClientConfig {
        let client_id = value
            .get("client_id")
            .and_then(|v| v.as_str())
            .unwrap_or_default()
            .to_string();
        let mut auth_tokens = BTreeMap::new();
        if let Some(tokens) = value.get("auth_tokens").and_then(|v| v.as_object()) {
            for (host, token) in tokens {
                if let Some(token) = token.as_str() {
                    auth_tokens.insert(host.clone(), token.to_string());
                }
            }
        }
        ClientConfig {
            client_id,
            auth_tokens,
        }
    }

    fn write_fresh(dirs: &DataDirs) -> Result<ClientConfig, AppError> {
        let config = ClientConfig {
            client_id: generate_client_id(),
            auth_tokens: BTreeMap::new(),
        };
        config.save(dirs)?;
        Ok(config)
    }

    /// Persists the config atomically (temp file + rename in the same dir).
    ///
    /// The file carries bearer tokens the daemon accepts directly, so it is
    /// created owner-only (0600) — `fs::write`'s umask-derived default would
    /// produce a world-readable 0644 file under the common umask 022, letting
    /// any other local user steal tokens and impersonate a trusted client.
    pub fn save(&self, dirs: &DataDirs) -> Result<(), AppError> {
        let value = serde_json::json!({
            "client_id": self.client_id,
            "auth_tokens": self.auth_tokens,
        });
        let bytes = serde_json::to_vec_pretty(&value)
            .map_err(|e| AppError::Config(format!("serialize config: {e}")))?;
        let tmp = dirs.config_file.with_extension("json.tmp");
        write_private(&tmp, &bytes)
            .map_err(|e| AppError::Config(format!("write {}: {e}", tmp.display())))?;
        fs::rename(&tmp, &dirs.config_file)
            .map_err(|e| AppError::Config(format!("rename {}: {e}", dirs.config_file.display())))?;
        Ok(())
    }

    /// Auth token recorded for `host`, if any.
    pub fn token_for(&self, host: &str) -> Option<&str> {
        self.auth_tokens.get(host).map(String::as_str)
    }

    /// Records the token for `host` and persists the file.
    pub fn store_token(
        &mut self,
        dirs: &DataDirs,
        host: &str,
        token: &str,
    ) -> Result<(), AppError> {
        if token.is_empty() {
            return Ok(());
        }
        self.auth_tokens.insert(host.to_string(), token.to_string());
        self.save(dirs)
    }
}

/// Forces owner-only permissions on the data root directory (bearer tokens
/// and the trust store live inside). Best-effort; non-unix platforms are a
/// no-op.
fn restrict_dir_permissions(dir: &Path) {
    #[cfg(unix)]
    {
        let _ = fs::set_permissions(dir, fs::Permissions::from_mode(DATA_DIR_MODE));
    }
    #[cfg(not(unix))]
    {
        let _ = dir;
    }
}

/// Creates (or truncates) `path` with owner-only permissions (0600) and
/// writes `bytes`, so a umask like 022 can never produce a group/world
/// readable token file. On non-unix platforms falls back to `fs::write`.
fn write_private(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    use std::io::Write;
    #[cfg(unix)]
    {
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .mode(CONFIG_FILE_MODE)
            .open(path)?;
        // Re-assert: `mode()` only applies at creation, and a stale tmp file
        // left by an interrupted save could still carry looser permissions.
        file.set_permissions(fs::Permissions::from_mode(CONFIG_FILE_MODE))?;
        file.write_all(bytes)?;
    }
    #[cfg(not(unix))]
    {
        fs::write(path, bytes)?;
    }
    Ok(())
}

/// Generates a fresh `opaldesk-linux-<16 hex>` client id from
/// `/dev/urandom`, falling back to a time/pid hash when unavailable.
pub fn generate_client_id() -> String {
    let mut bytes = [0u8; 8];
    if std::fs::File::open("/dev/urandom")
        .and_then(|mut f| f.read_exact(&mut bytes))
        .is_err()
    {
        // Deterministic-enough fallback (same approach as the session crate).
        use std::collections::hash_map::DefaultHasher;
        use std::hash::{Hash, Hasher};
        let mut hasher = DefaultHasher::new();
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos()
            .hash(&mut hasher);
        std::process::id().hash(&mut hasher);
        bytes = hasher.finish().to_le_bytes();
    }
    let hex: String = bytes.iter().map(|b| format!("{b:02x}")).collect();
    format!("opaldesk-linux-{hex}")
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Unique per-test data root (kept alive by the returned TempDir guard).
    fn temp_dirs(tag: &str) -> (DataDirs, tempfile::TempDir) {
        let dir = tempfile::tempdir().expect("tempdir");
        let root = dir.path().join(tag);
        std::fs::create_dir_all(&root).expect("create root");
        DataDirs {
            trust: root.join("trust"),
            config_file: root.join("linux-client.json"),
            root,
        }
        .pipe(|d| (d, dir))
    }

    trait Pipe: Sized {
        fn pipe<T>(self, f: impl FnOnce(Self) -> T) -> T {
            f(self)
        }
    }
    impl<T> Pipe for T {}

    #[test]
    fn client_id_is_stable_across_loads() {
        let (dirs, _guard) = temp_dirs("stable-id");
        let first = ClientConfig::load_or_create(&dirs).expect("create");
        assert!(!first.client_id.is_empty());
        assert!(first.client_id.starts_with("opaldesk-linux-"));

        let second = ClientConfig::load_or_create(&dirs).expect("reload");
        assert_eq!(first.client_id, second.client_id);
    }

    #[test]
    fn tokens_persist_and_survive_reload() {
        let (dirs, _guard) = temp_dirs("tokens");
        let mut config = ClientConfig::load_or_create(&dirs).expect("create");
        config
            .store_token(&dirs, "192.168.1.42", "tok-abc")
            .expect("store");

        let reloaded = ClientConfig::load_or_create(&dirs).expect("reload");
        assert_eq!(reloaded.token_for("192.168.1.42"), Some("tok-abc"));
        assert_eq!(reloaded.token_for("other-host"), None);
    }

    #[test]
    fn corrupt_config_regenerates_with_fresh_id() {
        let (dirs, _guard) = temp_dirs("corrupt");
        std::fs::write(&dirs.config_file, b"not json at all{").expect("write junk");
        let config = ClientConfig::load_or_create(&dirs).expect("regenerate");
        assert!(config.client_id.starts_with("opaldesk-linux-"));
    }

    #[test]
    fn generated_ids_are_unique() {
        let a = generate_client_id();
        let b = generate_client_id();
        assert_ne!(a, b);
    }

    /// The token file and its directory must be owner-private: the saved
    /// `auth_tokens` are bearer credentials the daemon accepts directly.
    #[cfg(unix)]
    #[test]
    fn config_file_and_root_dir_are_owner_private() {
        use std::os::unix::fs::PermissionsExt;
        let (dirs, _guard) = temp_dirs("perms");
        let mut config = ClientConfig::load_or_create(&dirs).expect("create");
        config
            .store_token(&dirs, "192.168.1.42", "tok-abc")
            .expect("store");

        let dir_mode = fs::metadata(&dirs.root)
            .expect("dir metadata")
            .permissions()
            .mode();
        assert_eq!(dir_mode & 0o777, 0o700, "data dir must be 0700");

        let file_mode = fs::metadata(&dirs.config_file)
            .expect("file metadata")
            .permissions()
            .mode();
        assert_eq!(file_mode & 0o777, 0o600, "token file must be 0600");

        // Re-saving over an existing file keeps the private mode.
        config
            .store_token(&dirs, "192.168.1.42", "tok-rotated")
            .expect("store again");
        let file_mode = fs::metadata(&dirs.config_file)
            .expect("file metadata")
            .permissions()
            .mode();
        assert_eq!(file_mode & 0o777, 0o600);
    }

    /// A pre-existing too-permissive directory is tightened on load.
    #[cfg(unix)]
    #[test]
    fn load_tightens_preexisting_loose_dir() {
        use std::os::unix::fs::PermissionsExt;
        let (dirs, _guard) = temp_dirs("tighten");
        std::fs::set_permissions(&dirs.root, fs::Permissions::from_mode(0o755)).expect("loosen");
        ClientConfig::load_or_create(&dirs).expect("load");
        let dir_mode = fs::metadata(&dirs.root)
            .expect("dir metadata")
            .permissions()
            .mode();
        assert_eq!(dir_mode & 0o777, 0o700);
    }
}
