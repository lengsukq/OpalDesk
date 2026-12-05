//! Thin binary wrapper: parse the CLI and run it. All logic lives in the
//! `opaldesk_linux` library so the E2E tests can exercise it.

use clap::Parser as _;

fn main() {
    let cli = opaldesk_linux::cli::Cli::parse();
    match opaldesk_linux::cli::run(cli) {
        Ok(code) => std::process::exit(code),
        Err(err) => {
            eprintln!("OPALDESK_LINUX_APP: error: {err}");
            std::process::exit(2);
        }
    }
}
