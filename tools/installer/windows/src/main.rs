#![windows_subsystem = "windows"]

mod installer;
mod ui;

use std::env;
use std::fs;
use std::path::PathBuf;
use std::process;

#[derive(Debug, Default)]
pub struct CliArgs {
    pub silent: bool,
    pub current_user: bool,
    pub uninstall: bool,
    pub dir: Option<String>,
    pub log: Option<PathBuf>,
    pub worker_install: bool,
    pub worker_uninstall: bool,
    pub result_file: Option<PathBuf>,
}

fn parse_args() -> CliArgs {
    let mut cli = CliArgs::default();
    let args: Vec<String> = env::args().skip(1).collect();
    let mut i = 0;

    while i < args.len() {
        let arg = &args[i];
        let upper = arg.to_ascii_uppercase();

        if upper == "/VERYSILENT" || upper == "/SILENT" || upper == "--SILENT" {
            cli.silent = true;
        } else if upper == "/SUPPRESSMSGBOXES" {
            // Accepted for Inno Setup CLI compatibility
        } else if upper == "/CURRENTUSER" || upper == "--CURRENT-USER" {
            cli.current_user = true;
        } else if upper == "/UNINSTALL" || upper == "--UNINSTALL" {
            cli.uninstall = true;
        } else if upper == "--WORKER-INSTALL" {
            cli.worker_install = true;
        } else if upper == "--WORKER-UNINSTALL" {
            cli.worker_uninstall = true;
        } else if let Some(rest) = strip_prefix_ci(arg, "/DIR=") {
            cli.dir = Some(rest.trim_matches('"').to_string());
        } else if let Some(rest) = strip_prefix_ci(arg, "--DIR=") {
            cli.dir = Some(rest.trim_matches('"').to_string());
        } else if upper == "--DIR" && i + 1 < args.len() {
            i += 1;
            cli.dir = Some(args[i].trim_matches('"').to_string());
        } else if let Some(rest) = strip_prefix_ci(arg, "/LOG=") {
            cli.log = Some(PathBuf::from(rest.trim_matches('"')));
        } else if let Some(rest) = strip_prefix_ci(arg, "--LOG=") {
            cli.log = Some(PathBuf::from(rest.trim_matches('"')));
        } else if upper == "--LOG" && i + 1 < args.len() {
            i += 1;
            cli.log = Some(PathBuf::from(args[i].trim_matches('"')));
        } else if upper == "--RESULT" && i + 1 < args.len() {
            i += 1;
            cli.result_file = Some(PathBuf::from(args[i].trim_matches('"')));
        }

        i += 1;
    }

    cli
}

fn strip_prefix_ci<'a>(value: &'a str, prefix: &str) -> Option<&'a str> {
    if value.len() >= prefix.len()
        && value[..prefix.len()].eq_ignore_ascii_case(prefix)
    {
        Some(&value[prefix.len()..])
    } else {
        None
    }
}

fn main() {
    let cli = parse_args();
    let obs_dir = installer::detect_obs_dir(cli.dir.as_deref());

    // Elevated headless worker mode (invoked by unelevated GUI via UAC)
    if cli.worker_install || cli.worker_uninstall {
        let res = if cli.worker_uninstall {
            installer::perform_uninstall(&obs_dir, cli.log.as_deref())
        } else {
            installer::perform_install(&obs_dir, cli.current_user, cli.log.as_deref())
        };
        if let Some(ref out_path) = cli.result_file {
            if let Ok(json) = serde_json::to_string(&res) {
                let _ = fs::write(out_path, json);
            }
        }
        process::exit(if res.ok { 0 } else { 1 });
    }

    // Silent / CI headless mode (Inno Setup CLI compatible)
    if cli.silent {
        let res = if cli.uninstall {
            installer::perform_uninstall(&obs_dir, cli.log.as_deref())
        } else {
            installer::perform_install(&obs_dir, cli.current_user, cli.log.as_deref())
        };
        process::exit(if res.ok { 0 } else { 1 });
    }

    // Interactive dark WebView2 UI
    if let Err(err) = ui::run_gui(cli, obs_dir) {
        let _ = err;
        process::exit(1);
    }
}
