use std::env;
use std::ffi::OsStr;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::os::windows::ffi::OsStrExt;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use flate2::read::ZlibDecoder;
use serde::{Deserialize, Serialize};
use windows_sys::Win32::Foundation::{CloseHandle, HANDLE, HWND, INVALID_HANDLE_VALUE, LPARAM};
use windows_sys::Win32::Security::{
    GetTokenInformation, TokenElevation, TOKEN_ELEVATION, TOKEN_QUERY,
};
use windows_sys::Win32::System::Diagnostics::ToolHelp::{
    CreateToolhelp32Snapshot, Process32FirstW, Process32NextW, PROCESSENTRY32W, TH32CS_SNAPPROCESS,
};
use windows_sys::Win32::System::Threading::{
    GetCurrentProcess, GetExitCodeProcess, OpenProcessToken, WaitForSingleObject, INFINITE,
};
use windows_sys::Win32::UI::Shell::{ShellExecuteExW, SEE_MASK_NOCLOSEPROCESS, SHELLEXECUTEINFOW};
use windows_sys::Win32::UI::WindowsAndMessaging::{
    EnumWindows, GetWindowThreadProcessId, PostMessageW, SW_HIDE, WM_CLOSE,
};
use winreg::enums::{HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE, KEY_READ, KEY_WRITE};
use winreg::RegKey;

pub const APP_VERSION: &str = env!("OPENSTREAM_INSTALLER_VERSION");
const EXPECTED_DLL_BYTES: &str = env!("OPENSTREAM_DLL_BYTES");
const COMPRESSED_DLL: &[u8] = include_bytes!(concat!(env!("OUT_DIR"), "/openstream-obs.dll.zlib"));
const UNINSTALL_REG_SUBKEY: &str =
    r"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\OpenStreamOBSPlugin";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EnvStatus {
    pub version: String,
    pub dll_size_kb: u64,
    pub obs_dir: String,
    pub obs_valid: bool,
    pub obs_running: bool,
    pub already_installed: bool,
    pub stale_count: usize,
    pub needs_elevation: bool,
    pub is_elevated: bool,
    pub mode: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActionResult {
    pub ok: bool,
    pub message: String,
    pub installed_path: Option<String>,
    pub removed_stale: usize,
    pub obs_dir: String,
    pub steps: Vec<StepOutcome>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StepOutcome {
    pub id: String,
    pub label: String,
    pub status: String,
    pub detail: String,
}

pub struct Logger {
    file: Option<fs::File>,
}

impl Logger {
    pub fn new(path: Option<&Path>) -> Self {
        let file = path.and_then(|p| {
            if let Some(parent) = p.parent() {
                let _ = fs::create_dir_all(parent);
            }
            OpenOptions::new().create(true).write(true).truncate(true).open(p).ok()
        });
        Self { file }
    }

    pub fn log(&mut self, msg: &str) {
        if let Some(f) = self.file.as_mut() {
            let _ = writeln!(f, "{}", msg);
            let _ = f.flush();
        }
    }
}

pub fn expected_dll_size() -> usize {
    EXPECTED_DLL_BYTES.parse::<usize>().unwrap_or(0)
}

pub fn is_valid_obs_dir(path: &Path) -> bool {
    path.join(r"bin\64bit\obs64.exe").is_file() || path.join(r"bin\64bit\obs.exe").is_file()
}

pub fn obs_exe_path(obs_dir: &Path) -> Option<PathBuf> {
    let p64 = obs_dir.join(r"bin\64bit\obs64.exe");
    if p64.is_file() {
        return Some(p64);
    }
    let p = obs_dir.join(r"bin\64bit\obs.exe");
    if p.is_file() {
        return Some(p);
    }
    None
}

pub fn detect_obs_dir(explicit: Option<&str>) -> PathBuf {
    let mut candidates: Vec<PathBuf> = Vec::new();

    if let Some(dir) = explicit.filter(|s| !s.trim().is_empty()) {
        candidates.push(PathBuf::from(dir.trim().trim_matches('"')));
    }

    if let Ok(env_dir) = env::var("OPENSTREAM_OBS_INSTALL") {
        if !env_dir.trim().is_empty() {
            candidates.push(PathBuf::from(env_dir.trim()));
        }
    }

    // Check HKLM\SOFTWARE\OBS Studio (default value)
    for root in [HKEY_LOCAL_MACHINE, HKEY_CURRENT_USER] {
        if let Ok(key) = RegKey::predef(root).open_subkey_with_flags(r"SOFTWARE\OBS Studio", KEY_READ)
        {
            if let Ok(val) = key.get_value::<String, _>("") {
                if !val.trim().is_empty() {
                    candidates.push(PathBuf::from(val.trim()));
                }
            }
        }
    }

    // Check Windows Uninstall registry keys
    let uninstall_paths = [
        (HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall"),
        (HKEY_LOCAL_MACHINE, r"SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall"),
        (HKEY_CURRENT_USER, r"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall"),
    ];

    for (hive, subkey) in uninstall_paths {
        if let Ok(key) = RegKey::predef(hive).open_subkey_with_flags(subkey, KEY_READ) {
            for name in key.enum_keys().flatten() {
                if let Ok(app) = key.open_subkey_with_flags(&name, KEY_READ) {
                    let display: String = app.get_value("DisplayName").unwrap_or_default();
                    if display.starts_with("OBS Studio") {
                        if let Ok(loc) = app.get_value::<String, _>("InstallLocation") {
                            if !loc.trim().is_empty() {
                                candidates.push(PathBuf::from(loc.trim()));
                            }
                        }
                    }
                }
            }
        }
    }

    // Standard Program Files locations
    if let Ok(pf) = env::var("ProgramFiles") {
        candidates.push(PathBuf::from(pf).join("obs-studio"));
    }
    if let Ok(pf86) = env::var("ProgramFiles(x86)") {
        candidates.push(PathBuf::from(pf86).join("obs-studio"));
    }

    for candidate in &candidates {
        if is_valid_obs_dir(candidate) {
            return candidate.clone();
        }
    }

    // Default fallback
    candidates
        .into_iter()
        .next()
        .unwrap_or_else(|| PathBuf::from(r"C:\Program Files\obs-studio"))
}

pub fn canonical_target_dll(obs_root: &Path) -> PathBuf {
    obs_root.join(r"obs-plugins\64bit\openstream-obs.dll")
}

/// CANONICAL Windows stale-copy list (.dll names only).
/// Mirrors Get-OpenStreamPluginCopies in tools/installer/Install-OpenStreamPlugin.ps1
/// and [InstallDelete] in tools/installer/openstream-obs-plugin.iss.
pub fn stale_plugin_copies(obs_root: &Path) -> Vec<PathBuf> {
    let program_data = env::var("ProgramData").ok().map(PathBuf::from);
    let app_data = env::var("APPDATA").ok().map(PathBuf::from);

    let mut roots: Vec<PathBuf> = vec![obs_root.join(r"obs-plugins\64bit")];

    if let Some(pd) = &program_data {
        roots.push(pd.join(r"obs-studio\plugins\openstream-beta-obs\bin\64bit"));
        roots.push(pd.join(r"obs-studio\plugins\openstream-obs\bin\64bit"));
    }
    if let Some(ad) = &app_data {
        roots.push(ad.join(r"obs-studio\plugins\openstream-beta-obs\bin\64bit"));
        roots.push(ad.join(r"obs-studio\plugins\openstream-obs\bin\64bit"));
    }

    let mut out = Vec::new();
    for root in roots {
        out.push(root.join("openstream-beta-obs.dll"));
        out.push(root.join("openstream-obs.dll"));
    }

    for name in ["openstream-obs.dll", "openstream-beta-obs.dll"] {
        if let Some(ad) = &app_data {
            out.push(ad.join(r"obs-studio\plugins").join(name));
        }
        if let Some(pd) = &program_data {
            out.push(pd.join(r"obs-studio\plugins").join(name));
        }
    }

    out
}

pub fn stale_beta_data_dir(obs_root: &Path) -> PathBuf {
    obs_root.join(r"data\obs-plugins\openstream-beta-obs")
}

pub fn count_stale_copies(obs_root: &Path) -> usize {
    let target = canonical_target_dll(obs_root);
    let mut count = stale_plugin_copies(obs_root)
        .into_iter()
        .filter(|p| p != &target && p.exists())
        .count();
    if stale_beta_data_dir(obs_root).exists() {
        count += 1;
    }
    count
}

pub fn find_obs_pids() -> Vec<u32> {
    let mut pids = Vec::new();
    unsafe {
        let snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
        if snap == INVALID_HANDLE_VALUE {
            return pids;
        }
        let mut entry: PROCESSENTRY32W = std::mem::zeroed();
        entry.dwSize = std::mem::size_of::<PROCESSENTRY32W>() as u32;
        if Process32FirstW(snap, &mut entry) != 0 {
            loop {
                let len = entry
                    .szExeFile
                    .iter()
                    .position(|&c| c == 0)
                    .unwrap_or(entry.szExeFile.len());
                let name = String::from_utf16_lossy(&entry.szExeFile[..len]).to_ascii_lowercase();
                if name == "obs64.exe" || name == "obs.exe" {
                    pids.push(entry.th32ProcessID);
                }
                if Process32NextW(snap, &mut entry) == 0 {
                    break;
                }
            }
        }
        CloseHandle(snap);
    }
    pids
}

pub fn is_obs_running() -> bool {
    !find_obs_pids().is_empty()
}

pub fn close_obs_gracefully() -> bool {
    let pids = find_obs_pids();
    if pids.is_empty() {
        return true;
    }

    unsafe extern "system" fn enum_cb(hwnd: HWND, lparam: LPARAM) -> i32 {
        let target_pids = &*(lparam as *const Vec<u32>);
        let mut pid: u32 = 0;
        GetWindowThreadProcessId(hwnd, &mut pid);
        if target_pids.contains(&pid) {
            PostMessageW(hwnd, WM_CLOSE, 0, 0);
        }
        1
    }

    unsafe {
        EnumWindows(Some(enum_cb), &pids as *const Vec<u32> as LPARAM);
    }

    for _ in 0..25 {
        thread::sleep(Duration::from_millis(160));
        if !is_obs_running() {
            return true;
        }
    }

    // Gentle taskkill fallback if window close didn't finish
    let _ = Command::new("taskkill").args(["/IM", "obs64.exe", "/T"]).output();
    let _ = Command::new("taskkill").args(["/IM", "obs.exe", "/T"]).output();
    thread::sleep(Duration::from_millis(500));
    !is_obs_running()
}

pub fn is_elevated() -> bool {
    unsafe {
        let mut token: HANDLE = std::ptr::null_mut();
        if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut token) == 0 {
            return false;
        }
        let mut elevation = TOKEN_ELEVATION { TokenIsElevated: 0 };
        let mut ret_len: u32 = 0;
        let ok = GetTokenInformation(
            token,
            TokenElevation,
            &mut elevation as *mut _ as *mut _,
            std::mem::size_of::<TOKEN_ELEVATION>() as u32,
            &mut ret_len,
        );
        CloseHandle(token);
        ok != 0 && elevation.TokenIsElevated != 0
    }
}

pub fn needs_elevation_for_dir(obs_dir: &Path) -> bool {
    if is_elevated() {
        return false;
    }
    let test_dir = if obs_dir.join(r"obs-plugins\64bit").is_dir() {
        obs_dir.join(r"obs-plugins\64bit")
    } else if obs_dir.is_dir() {
        obs_dir.to_path_buf()
    } else if let Some(parent) = obs_dir.parent() {
        parent.to_path_buf()
    } else {
        return true;
    };

    let probe = test_dir.join(format!(".openstream-probe-{}", std::process::id()));
    match OpenOptions::new().create_new(true).write(true).open(&probe) {
        Ok(_) => {
            let _ = fs::remove_file(&probe);
            false
        }
        Err(_) => true,
    }
}

pub fn inspect_env(obs_dir: &Path, mode: &str) -> EnvStatus {
    let valid = is_valid_obs_dir(obs_dir);
    let already_installed = canonical_target_dll(obs_dir).is_file();
    EnvStatus {
        version: APP_VERSION.to_string(),
        dll_size_kb: ((expected_dll_size() as u64) + 1023) / 1024,
        obs_dir: obs_dir.to_string_lossy().to_string(),
        obs_valid: valid,
        obs_running: is_obs_running(),
        already_installed,
        stale_count: count_stale_copies(obs_dir),
        needs_elevation: needs_elevation_for_dir(obs_dir),
        is_elevated: is_elevated(),
        mode: mode.to_string(),
    }
}

fn decompress_plugin_dll() -> Result<Vec<u8>, String> {
    let mut decoder = ZlibDecoder::new(COMPRESSED_DLL);
    let mut bytes = Vec::with_capacity(expected_dll_size());
    decoder
        .read_to_end(&mut bytes)
        .map_err(|e| format!("Failed to decompress embedded plugin payload: {}", e))?;
    if bytes.is_empty() {
        return Err("Embedded plugin payload is empty.".to_string());
    }
    let expected = expected_dll_size();
    if expected > 0 && bytes.len() != expected {
        return Err(format!(
            "Plugin payload size mismatch (got {} bytes, expected {}).",
            bytes.len(),
            expected
        ));
    }
    Ok(bytes)
}

fn uninstaller_dest_path(obs_root: &Path, current_user: bool) -> Option<PathBuf> {
    if !current_user && is_elevated() {
        return Some(obs_root.join(r"obs-plugins\64bit\openstream-obs-uninstaller.exe"));
    }
    env::var("LOCALAPPDATA")
        .ok()
        .map(|d| PathBuf::from(d).join(r"OpenStream\openstream-obs-uninstaller.exe"))
}

fn register_uninstaller(obs_root: &Path, current_user: bool, logger: &mut Logger) -> Result<String, String> {
    let exe_src = env::current_exe().map_err(|e| format!("current_exe failed: {}", e))?;
    let dest = uninstaller_dest_path(obs_root, current_user)
        .ok_or_else(|| "Could not determine uninstaller destination".to_string())?;

    if let Some(parent) = dest.parent() {
        fs::create_dir_all(parent)
            .map_err(|e| format!("Failed to create uninstaller directory: {}", e))?;
    }

    if exe_src != dest {
        let _ = fs::copy(&exe_src, &dest);
    }

    let hive = if !current_user && is_elevated() {
        HKEY_LOCAL_MACHINE
    } else {
        HKEY_CURRENT_USER
    };

    let (key, _) = RegKey::predef(hive)
        .create_subkey_with_flags(UNINSTALL_REG_SUBKEY, KEY_WRITE)
        .map_err(|e| format!("Failed to write Uninstall registry entry: {}", e))?;

    let obs_str = obs_root.to_string_lossy().to_string();
    let dest_str = dest.to_string_lossy().to_string();
    let _ = key.set_value("DisplayName", &"OpenStream OBS Plugin");
    let _ = key.set_value("DisplayVersion", &APP_VERSION);
    let _ = key.set_value("Publisher", &"OpenStream");
    let _ = key.set_value("URLInfoAbout", &"https://openstream.pages.dev");
    let _ = key.set_value("URLUpdateInfo", &"https://github.com/YashasVM/OpenStream/releases");
    let _ = key.set_value("HelpLink", &"https://github.com/YashasVM/OpenStream/issues");
    let _ = key.set_value("InstallLocation", &obs_str);
    let _ = key.set_value("DisplayIcon", &format!("{},0", dest_str));
    let _ = key.set_value(
        "UninstallString",
        &format!("\"{}\" --uninstall --dir \"{}\"", dest_str, obs_str),
    );
    let _ = key.set_value(
        "QuietUninstallString",
        &format!("\"{}\" /VERYSILENT /UNINSTALL \"/DIR={}\"", dest_str, obs_str),
    );
    let _ = key.set_value("NoModify", &1u32);
    let _ = key.set_value("NoRepair", &1u32);
    let size_kb = ((expected_dll_size() as u32) + 1023) / 1024;
    let _ = key.set_value("EstimatedSize", &size_kb.max(1));

    logger.log(&format!("Registered uninstaller at {}", dest_str));
    Ok(dest_str)
}

fn unregister_uninstaller(obs_root: &Path, logger: &mut Logger) {
    for hive in [HKEY_LOCAL_MACHINE, HKEY_CURRENT_USER] {
        let _ = RegKey::predef(hive).delete_subkey_all(UNINSTALL_REG_SUBKEY);
    }
    let candidates = [
        Some(obs_root.join(r"obs-plugins\64bit\openstream-obs-uninstaller.exe")),
        env::var("LOCALAPPDATA")
            .ok()
            .map(|d| PathBuf::from(d).join(r"OpenStream\openstream-obs-uninstaller.exe")),
    ];
    let current = env::current_exe().ok();
    for path in candidates.into_iter().flatten() {
        if current.as_ref() != Some(&path) && path.exists() {
            let _ = fs::remove_file(&path);
        }
    }
    logger.log("Removed Windows Uninstall registration");
}

pub fn perform_install(
    obs_root: &Path,
    current_user: bool,
    log_path: Option<&Path>,
) -> ActionResult {
    let mut logger = Logger::new(log_path);
    logger.log(&format!(
        "OpenStream OBS Plugin Installer v{} starting (dir={}, current_user={})",
        APP_VERSION,
        obs_root.display(),
        current_user
    ));

    let mut steps = Vec::new();

    // Step 1: Verify target & OBS process
    if is_obs_running() {
        let msg = "OBS Studio is currently running. Close OBS Studio before installing.";
        logger.log(msg);
        return ActionResult {
            ok: false,
            message: msg.to_string(),
            installed_path: None,
            removed_stale: 0,
            obs_dir: obs_root.to_string_lossy().to_string(),
            steps: vec![StepOutcome {
                id: "verify".into(),
                label: "Verify OBS Studio target".into(),
                status: "error".into(),
                detail: msg.into(),
            }],
        };
    }

    let target_dll = canonical_target_dll(obs_root);
    let target_dir = match target_dll.parent() {
        Some(p) => p.to_path_buf(),
        None => {
            return ActionResult {
                ok: false,
                message: "Invalid OBS installation directory.".into(),
                installed_path: None,
                removed_stale: 0,
                obs_dir: obs_root.to_string_lossy().to_string(),
                steps,
            };
        }
    };

    if let Err(e) = fs::create_dir_all(&target_dir) {
        let msg = format!("Cannot create plugin folder ({}): {}", target_dir.display(), e);
        logger.log(&msg);
        return ActionResult {
            ok: false,
            message: msg,
            installed_path: None,
            removed_stale: 0,
            obs_dir: obs_root.to_string_lossy().to_string(),
            steps,
        };
    }

    steps.push(StepOutcome {
        id: "verify".into(),
        label: "Verify OBS Studio target".into(),
        status: "ok".into(),
        detail: obs_root.to_string_lossy().to_string(),
    });

    // Step 2: Atomic stage + verify + replace DLL
    let dll_bytes = match decompress_plugin_dll() {
        Ok(b) => b,
        Err(e) => {
            logger.log(&e);
            return ActionResult {
                ok: false,
                message: e,
                installed_path: None,
                removed_stale: 0,
                obs_dir: obs_root.to_string_lossy().to_string(),
                steps,
            };
        }
    };

    let nonce = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let stage_path = target_dir.join(format!("openstream-obs.dll.new-{}-{}", std::process::id(), nonce));

    if let Err(e) = fs::write(&stage_path, &dll_bytes) {
        let msg = format!("Failed to stage plugin DLL: {}", e);
        logger.log(&msg);
        return ActionResult {
            ok: false,
            message: msg,
            installed_path: None,
            removed_stale: 0,
            obs_dir: obs_root.to_string_lossy().to_string(),
            steps,
        };
    }

    let staged_len = fs::metadata(&stage_path).map(|m| m.len() as usize).unwrap_or(0);
    if staged_len != dll_bytes.len() {
        let _ = fs::remove_file(&stage_path);
        let msg = "Staged plugin DLL failed size verification.".to_string();
        logger.log(&msg);
        return ActionResult {
            ok: false,
            message: msg,
            installed_path: None,
            removed_stale: 0,
            obs_dir: obs_root.to_string_lossy().to_string(),
            steps,
        };
    }

    if let Err(e) = fs::rename(&stage_path, &target_dll) {
        // Fallback: remove old DLL and rename
        let _ = fs::remove_file(&target_dll);
        if let Err(e2) = fs::rename(&stage_path, &target_dll) {
            let _ = fs::remove_file(&stage_path);
            let msg = format!(
                "Failed to install openstream-obs.dll (is OBS still holding it?): {} / {}",
                e, e2
            );
            logger.log(&msg);
            return ActionResult {
                ok: false,
                message: msg,
                installed_path: None,
                removed_stale: 0,
                obs_dir: obs_root.to_string_lossy().to_string(),
                steps,
            };
        }
    }

    logger.log(&format!("Installed plugin to {}", target_dll.display()));
    steps.push(StepOutcome {
        id: "install".into(),
        label: "Install openstream-obs.dll".into(),
        status: "ok".into(),
        detail: format!("{} KB verified", (dll_bytes.len() + 1023) / 1024),
    });

    // Step 3: Remove stale / legacy plugin copies (only after canonical DLL is verified)
    let mut removed_stale = 0usize;
    for copy in stale_plugin_copies(obs_root) {
        if copy != target_dll && copy.exists() {
            if fs::remove_file(&copy).is_ok() {
                removed_stale += 1;
                logger.log(&format!("Removed stale plugin copy: {}", copy.display()));
            }
        }
    }
    let stale_data = stale_beta_data_dir(obs_root);
    if stale_data.exists() && fs::remove_dir_all(&stale_data).is_ok() {
        removed_stale += 1;
        logger.log(&format!("Removed stale beta data dir: {}", stale_data.display()));
    }

    steps.push(StepOutcome {
        id: "cleanup".into(),
        label: "Clean stale & legacy copies".into(),
        status: "ok".into(),
        detail: if removed_stale > 0 {
            format!("Removed {} legacy item(s)", removed_stale)
        } else {
            "No legacy copies found".into()
        },
    });

    // Step 4: Register Windows uninstaller
    let reg_detail = match register_uninstaller(obs_root, current_user, &mut logger) {
        Ok(_) => "Added to Windows Apps".to_string(),
        Err(e) => {
            logger.log(&format!("Uninstaller registration skipped: {}", e));
            "Skipped (portable)".to_string()
        }
    };

    steps.push(StepOutcome {
        id: "register".into(),
        label: "Register Windows uninstaller".into(),
        status: "ok".into(),
        detail: reg_detail,
    });

    logger.log("Installation completed successfully.");
    ActionResult {
        ok: true,
        message: "OpenStream OBS plugin installed successfully.".into(),
        installed_path: Some(target_dll.to_string_lossy().to_string()),
        removed_stale,
        obs_dir: obs_root.to_string_lossy().to_string(),
        steps,
    }
}

pub fn perform_uninstall(obs_root: &Path, log_path: Option<&Path>) -> ActionResult {
    let mut logger = Logger::new(log_path);
    logger.log(&format!("Uninstalling OpenStream OBS Plugin from {}", obs_root.display()));

    if is_obs_running() {
        let msg = "OBS Studio is currently running. Close OBS Studio before uninstalling.";
        logger.log(msg);
        return ActionResult {
            ok: false,
            message: msg.to_string(),
            installed_path: None,
            removed_stale: 0,
            obs_dir: obs_root.to_string_lossy().to_string(),
            steps: vec![],
        };
    }

    let mut removed = 0usize;
    for copy in stale_plugin_copies(obs_root) {
        if copy.exists() && fs::remove_file(&copy).is_ok() {
            removed += 1;
            logger.log(&format!("Removed {}", copy.display()));
        }
    }
    let stale_data = stale_beta_data_dir(obs_root);
    if stale_data.exists() && fs::remove_dir_all(&stale_data).is_ok() {
        removed += 1;
    }

    unregister_uninstaller(obs_root, &mut logger);

    ActionResult {
        ok: true,
        message: "OpenStream OBS plugin removed cleanly.".into(),
        installed_path: None,
        removed_stale: removed,
        obs_dir: obs_root.to_string_lossy().to_string(),
        steps: vec![
            StepOutcome {
                id: "remove".into(),
                label: "Remove plugin files".into(),
                status: "ok".into(),
                detail: format!("Removed {} file(s)", removed),
            },
            StepOutcome {
                id: "unregister".into(),
                label: "Remove Windows registration".into(),
                status: "ok".into(),
                detail: "Cleaned up registry".into(),
            },
        ],
    }
}

fn to_wide_null(s: &OsStr) -> Vec<u16> {
    s.encode_wide().chain(std::iter::once(0)).collect()
}

pub fn run_elevated_worker(
    action: &str,
    obs_root: &Path,
    current_user: bool,
) -> Result<ActionResult, String> {
    let exe = env::current_exe().map_err(|e| format!("current_exe failed: {}", e))?;
    let nonce = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let result_file = env::temp_dir().join(format!(
        "openstream-installer-result-{}-{}.json",
        std::process::id(),
        nonce
    ));

    let worker_flag = if action == "uninstall" {
        "--worker-uninstall"
    } else {
        "--worker-install"
    };

    let mut params = format!(
        "{} --dir \"{}\" --result \"{}\"",
        worker_flag,
        obs_root.to_string_lossy(),
        result_file.to_string_lossy()
    );
    if current_user {
        params.push_str(" /CURRENTUSER");
    }

    let verb = to_wide_null(OsStr::new("runas"));
    let file = to_wide_null(exe.as_os_str());
    let param_w = to_wide_null(OsStr::new(&params));

    let mut sei: SHELLEXECUTEINFOW = unsafe { std::mem::zeroed() };
    sei.cbSize = std::mem::size_of::<SHELLEXECUTEINFOW>() as u32;
    sei.fMask = SEE_MASK_NOCLOSEPROCESS;
    sei.lpVerb = verb.as_ptr();
    sei.lpFile = file.as_ptr();
    sei.lpParameters = param_w.as_ptr();
    sei.nShow = SW_HIDE;

    let launched = unsafe { ShellExecuteExW(&mut sei) };
    if launched == 0 {
        return Err("Administrator permission was declined (UAC cancelled).".to_string());
    }

    if !sei.hProcess.is_null() {
        unsafe {
            WaitForSingleObject(sei.hProcess, INFINITE);
            let mut code: u32 = 0;
            GetExitCodeProcess(sei.hProcess, &mut code);
            CloseHandle(sei.hProcess);
        }
    }

    let raw = fs::read_to_string(&result_file)
        .map_err(|_| "Elevated installer worker exited without reporting a result.".to_string())?;
    let _ = fs::remove_file(&result_file);
    serde_json::from_str::<ActionResult>(&raw)
        .map_err(|e| format!("Failed to parse worker result: {}", e))
}

pub fn launch_obs(obs_root: &Path) -> Result<(), String> {
    let exe = obs_exe_path(obs_root)
        .ok_or_else(|| "Could not locate obs64.exe in the selected folder.".to_string())?;
    let work_dir = exe.parent().unwrap_or(obs_root);
    Command::new(&exe)
        .current_dir(work_dir)
        .spawn()
        .map_err(|e| format!("Failed to launch OBS Studio: {}", e))?;
    Ok(())
}
