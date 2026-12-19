//! clap CLI definitions and command dispatch (thin; the implementations
//! live in [`crate::commands`] and [`crate::frontend`]).

use std::sync::{Arc, Mutex};
use std::time::Duration;

use clap::{Args, Parser, Subcommand};

use crate::config::{ClientConfig, DataDirs};
use crate::error::AppError;
use crate::opal_log;
use crate::session_runner::SessionStartOptions;
use opalcast_session::{SessionRole, SessionTuning};

/// `opaldesk-linux` — OpalDesk Linux Wayland client.
#[derive(Debug, Parser)]
#[command(
    name = "opaldesk-linux",
    version,
    about = "OpalDesk Linux Wayland client: mirror your OpalDesk phone desktop into a native window",
    after_help = "Trust store: ~/.local/share/opaldesk/trust/ (delete a host file to forget the device)"
)]
pub struct Cli {
    /// Subcommand to run.
    #[command(subcommand)]
    pub command: Command,
}

/// Available subcommands.
#[derive(Debug, Subcommand)]
pub enum Command {
    /// Connect to an OpalDesk device and open a streaming window.
    Connect(ConnectArgs),
    /// List the launcher applications of a device and exit.
    ListApps(ListAppsArgs),
    /// Connect for N seconds and print a latency percentile report.
    LatencyReport(LatencyReportArgs),
}

/// Shared connection options.
#[derive(Debug, Args)]
pub struct ConnectCommon {
    /// Device host (IP literal or DNS name). Optional with `--usb`, where
    /// the adb forward always targets 127.0.0.1; when given there it only
    /// serves as the auth-token key.
    #[arg(required_unless_present = "usb")]
    pub host: Option<String>,
    /// OpalCast TLS port.
    #[arg(long, default_value_t = opal_contract::DEFAULT_CAST_PORT)]
    pub port: u16,
    /// Disable the UDP media path (TCP-only streaming).
    #[arg(long)]
    pub no_udp: bool,
    /// Pairing PIN (only needed when the device asks for one).
    #[arg(long)]
    pub pin: Option<String>,
    /// Override the XDG data dir holding the config and trust store.
    #[arg(long)]
    pub data_dir: Option<String>,
    /// USB wired mode: `adb forward tcp:<adb-port>
    /// localabstract:opaldesk_stream`, then connect **plain** (no TLS, no
    /// trust store) to 127.0.0.1:<adb-port>. UDP is disabled (adb forwards
    /// TCP only). Requires USB debugging authorized on the phone.
    #[arg(long)]
    pub usb: bool,
    /// Local TCP port for the adb forward (`--usb`).
    #[arg(long, default_value_t = opal_contract::DEFAULT_CAST_PORT)]
    pub adb_port: u16,
}

/// Arguments for `connect`.
#[derive(Debug, Args)]
pub struct ConnectArgs {
    /// Shared connection options.
    #[command(flatten)]
    pub common: ConnectCommon,
    /// Log every latency report line.
    #[arg(long)]
    pub latency_log: bool,
    /// Start with the window fullscreen (toggle later with F11).
    #[arg(long)]
    pub fullscreen: bool,
}

/// Arguments for `list-apps`.
#[derive(Debug, Args)]
pub struct ListAppsArgs {
    /// Shared connection options.
    #[command(flatten)]
    pub common: ConnectCommon,
    /// How long to wait for the catalog.
    #[arg(long, default_value_t = 15)]
    pub timeout_secs: u64,
}

/// Arguments for `latency-report`.
#[derive(Debug, Args)]
pub struct LatencyReportArgs {
    /// Shared connection options.
    #[command(flatten)]
    pub common: ConnectCommon,
    /// Sampling duration.
    #[arg(long, default_value_t = 60)]
    pub duration_secs: u64,
}

/// Runs `adb forward tcp:<port> localabstract:opaldesk_stream` so the USB
/// plain mode can reach the daemon's `LocalServerSocket`.
///
/// Tries `adb` from `PATH`. On failure prints the manual command so the
/// user can forward themselves (e.g. when adb lives outside PATH) and
/// returns `Ok(())` — an existing forward still serves the connection.
fn prepare_usb_forward(port: u16) -> Result<(), AppError> {
    let adb = std::process::Command::new("adb")
        .args([
            "forward",
            &format!("tcp:{port}"),
            "localabstract:opaldesk_stream",
        ])
        .output();
    match adb {
        Ok(output) if output.status.success() => {
            crate::opal_log!(
                "APP",
                "adb forward ready: tcp:{port} -> localabstract:opaldesk_stream"
            );
            Ok(())
        }
        Ok(output) => {
            eprintln!(
                "opaldesk-linux: adb forward failed ({}). Run manually:\n  adb forward tcp:{port} localabstract:opaldesk_stream",
                String::from_utf8_lossy(&output.stderr).trim()
            );
            Ok(())
        }
        Err(err) => {
            eprintln!(
                "opaldesk-linux: adb not found in PATH ({err}). Run manually:\n  adb forward tcp:{port} localabstract:opaldesk_stream\n(then this client connects plain to 127.0.0.1:{port})"
            );
            Ok(())
        }
    }
}

/// Validates the common options into a [`SessionStartOptions`] pair plus the
/// resolved data dirs and config.
pub fn prepare(args: &ConnectCommon) -> Result<(DataDirs, Arc<Mutex<ClientConfig>>), AppError> {
    let dirs = match &args.data_dir {
        Some(path) => {
            let root = std::path::PathBuf::from(path);
            DataDirs {
                trust: root.join("trust"),
                config_file: root.join("linux-client.json"),
                root,
            }
        }
        None => DataDirs::default_layout(),
    };
    let config = Arc::new(Mutex::new(ClientConfig::load_or_create(&dirs)?));
    Ok((dirs, config))
}

/// Builds the session start options for one connect run.
///
/// `--usb` rewrites the target to `127.0.0.1:<adb-port>` (the adb forward)
/// and disables the UDP media path: adb forwards TCP only, so the daemon's
/// punch would target the phone's own loopback and never reach the host;
/// frames simply stay on the (forwarded) TCP channel.
///
/// The auth-token key is the explicit host when one was given (so Wi-Fi and
/// `--usb` pairs to the same device share their token) and otherwise the adb
/// device serial (`usb:<serial>`): `127.0.0.1` — the session's connect host
/// in USB mode — cannot serve because every forwarded device would share
/// one slot.
pub fn session_options(
    args: &ConnectCommon,
    config: &ClientConfig,
    trust_dir: std::path::PathBuf,
) -> SessionStartOptions {
    let usb = args.usb;
    let token_key = match &args.host {
        Some(explicit) => explicit.clone(),
        // Unreachable without --usb: clap requires the host positional.
        None if !usb => "127.0.0.1".to_string(),
        None => usb_token_key(),
    };
    let host = if usb {
        "127.0.0.1".to_string()
    } else {
        // Unreachable without --usb: clap requires the host positional.
        args.host.clone().unwrap_or_else(|| "127.0.0.1".to_string())
    };
    let port = if usb { args.adb_port } else { args.port };
    SessionStartOptions {
        host,
        port,
        token_key: token_key.clone(),
        role: SessionRole::Desktop,
        client_id: config.client_id.clone(),
        auth_token: config.token_for(&token_key).unwrap_or_default().to_string(),
        pin_code: args.pin.clone().unwrap_or_default(),
        // adb forwards TCP only: the daemon would punch UDP at the
        // phone's own loopback, so the USB path stays TCP.
        enable_udp: !usb && !args.no_udp,
        trust_dir,
        plain: usb,
    }
}

/// Auth-token key for `--usb` connects without an explicit host: the adb
/// device serial keeps tokens of different plugged-in phones apart; a
/// missing adb or an unlocked/absent device (`unknown`) falls back to one
/// shared `usb` slot (a wrong token merely re-triggers pairing).
fn usb_token_key() -> String {
    match std::process::Command::new("adb")
        .arg("get-serialno")
        .output()
    {
        Ok(output) if output.status.success() => {
            let serial = String::from_utf8_lossy(&output.stdout).trim().to_string();
            if serial.is_empty() || serial == "unknown" {
                "usb".to_string()
            } else {
                format!("usb:{serial}")
            }
        }
        _ => "usb".to_string(),
    }
}

/// Dispatches a parsed CLI. Returns the process exit code.
pub fn run(cli: Cli) -> Result<i32, AppError> {
    match cli.command {
        Command::Connect(args) => {
            let (dirs, config) = prepare(&args.common)?;
            if args.common.usb {
                prepare_usb_forward(args.common.adb_port)?;
            }
            let opts = {
                let config = config
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    .clone();
                session_options(&args.common, &config, dirs.trust.clone())
            };
            crate::commands::log_session_start(&opts);
            let tuning = SessionTuning::default();
            let flags = crate::frontend::ConnectFlags {
                latency_log: args.latency_log,
                start_fullscreen: args.fullscreen,
            };
            let exit = crate::frontend::run_connect(opts, tuning, flags, &dirs, config)?;
            opal_log!("APP", "session ended: {}", exit.reason);
            Ok(exit.code)
        }
        Command::ListApps(args) => {
            let (dirs, config) = prepare(&args.common)?;
            let opts = {
                let config = config
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    .clone();
                session_options(&args.common, &config, dirs.trust.clone())
            };
            crate::commands::log_session_start(&opts);
            let entries = crate::commands::run_list_apps(
                opts,
                SessionTuning::default(),
                Duration::from_secs(args.timeout_secs),
            )?;
            crate::commands::print_app_list(&entries);
            Ok(0)
        }
        Command::LatencyReport(args) => {
            let (dirs, config) = prepare(&args.common)?;
            let opts = {
                let config = config
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    .clone();
                session_options(&args.common, &config, dirs.trust.clone())
            };
            crate::commands::log_session_start(&opts);
            let summary = crate::commands::run_latency_report(
                opts,
                SessionTuning::default(),
                Duration::from_secs(args.duration_secs),
            )?;
            crate::commands::print_latency_summary(&summary);
            Ok(0)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn connect_requires_host_unless_usb() {
        use clap::Parser;
        // No host, no --usb: rejected by clap.
        assert!(Cli::try_parse_from(["opaldesk-linux", "connect", "--no-udp"]).is_err());
        // Host present: fine.
        assert!(Cli::try_parse_from(["opaldesk-linux", "connect", "192.168.1.23"]).is_ok());
        // README USB example (no host positional) must parse.
        let cli = Cli::parse_from(["opaldesk-linux", "connect", "--usb", "--adb-port", "20400"]);
        let Command::Connect(args) = cli.command else {
            panic!("expected connect");
        };
        assert!(args.common.usb);
        assert!(args.common.host.is_none());
        assert_eq!(args.common.adb_port, 20400);
    }

    #[test]
    fn session_options_usb_targets_loopback_with_stable_token_key() {
        let mut config = ClientConfig::default();
        config
            .auth_tokens
            .insert("192.168.1.23".to_string(), "tok-1".to_string());
        let trust = std::path::PathBuf::from("trust");

        // Wi-Fi: host is both the connect target and the token key.
        let wifi = ConnectCommon {
            host: Some("192.168.1.23".to_string()),
            port: 19878,
            no_udp: false,
            pin: None,
            data_dir: None,
            usb: false,
            adb_port: 19878,
        };
        let opts = session_options(&wifi, &config, trust.clone());
        assert_eq!(opts.host, "192.168.1.23");
        assert_eq!(opts.token_key, "192.168.1.23");
        assert_eq!(opts.auth_token, "tok-1");
        assert!(!opts.plain);
        assert!(opts.enable_udp);

        // USB with an explicit host: connect target is the adb forward
        // (127.0.0.1), while the token key stays the host identity so the
        // token found here is the one the events loop stores under the same
        // key.
        let usb = ConnectCommon {
            host: Some("192.168.1.23".to_string()),
            usb: true,
            ..wifi
        };
        let opts = session_options(&usb, &config, trust);
        assert_eq!(opts.host, "127.0.0.1");
        assert_eq!(opts.token_key, "192.168.1.23");
        assert_eq!(opts.auth_token, "tok-1");
        assert!(opts.plain);
        assert!(!opts.enable_udp);
    }
}
