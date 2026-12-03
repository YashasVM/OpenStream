use std::path::PathBuf;
use std::thread;

use serde::Deserialize;
use tao::dpi::LogicalSize;
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoopBuilder};
use tao::platform::windows::WindowExtWindows;
use tao::window::WindowBuilder;
use windows_sys::Win32::Foundation::HWND;
use windows_sys::Win32::Graphics::Dwm::{
    DwmSetWindowAttribute, DWMWA_BORDER_COLOR, DWMWA_USE_IMMERSIVE_DARK_MODE,
    DWMWA_WINDOW_CORNER_PREFERENCE,
};
use wry::http::{header::CONTENT_TYPE, Response};
use wry::{WebContext, WebViewBuilder};

use crate::installer;
use crate::CliArgs;

const INDEX_HTML: &str = include_str!("../ui/index.html");
const FONT_PIXEL: &[u8] = include_bytes!("../assets/fonts/geist-pixel.woff2");
const FONT_SANS: &[u8] = include_bytes!("../assets/fonts/geist-latin-wght-normal.woff2");
const FONT_MONO: &[u8] = include_bytes!("../assets/fonts/geist-mono-latin-wght-normal.woff2");

#[derive(Debug)]
enum UserEvent {
    JsCallback { id: String, payload: String },
    DragWindow,
    Minimize,
    Close,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct IpcMessage {
    id: Option<String>,
    cmd: String,
    dir: Option<String>,
}

fn apply_windows_dwm_style(hwnd: HWND) {
    unsafe {
        // Dark mode
        let dark: i32 = 1;
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_USE_IMMERSIVE_DARK_MODE as u32,
            &dark as *const _ as *const _,
            std::mem::size_of::<i32>() as u32,
        );
        // Rounded corners (DWMWCP_ROUND = 2) on Windows 11
        let corner: i32 = 2;
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_WINDOW_CORNER_PREFERENCE as u32,
            &corner as *const _ as *const _,
            std::mem::size_of::<i32>() as u32,
        );
        // Subtle dark border (#28282b -> COLORREF 0x002B2828)
        let border_color: u32 = 0x002B_2828;
        let _ = DwmSetWindowAttribute(
            hwnd,
            DWMWA_BORDER_COLOR as u32,
            &border_color as *const _ as *const _,
            std::mem::size_of::<u32>() as u32,
        );
    }
}

pub fn run_gui(cli: CliArgs, initial_obs_dir: PathBuf) -> Result<(), Box<dyn std::error::Error>> {
    let event_loop = EventLoopBuilder::<UserEvent>::with_user_event().build();
    let proxy = event_loop.create_proxy();

    let window = WindowBuilder::new()
        .with_title("OpenStream OBS Plugin")
        .with_inner_size(LogicalSize::new(480.0, 320.0))
        .with_min_inner_size(LogicalSize::new(420.0, 290.0))
        .with_resizable(true)
        .with_decorations(false)
        .with_visible(false)
        .build(&event_loop)?;

    // Center window on primary monitor
    if let Some(monitor) = window.current_monitor() {
        let m_size = monitor.size();
        let m_pos = monitor.position();
        let w_size = window.outer_size();
        let x = m_pos.x + (m_size.width as i32 - w_size.width as i32) / 2;
        let y = m_pos.y + (m_size.height as i32 - w_size.height as i32) / 2;
        window.set_outer_position(tao::dpi::PhysicalPosition::new(x, y));
    }

    apply_windows_dwm_style(window.hwnd() as HWND);

    // Put WebView2 user data in temp dir so we never pollute the installer's folder
    let webview_data = std::env::temp_dir().join("openstream-installer-webview");
    let mut web_context = WebContext::new(Some(webview_data));

    let current_user = cli.current_user;
    let initial_mode = if cli.uninstall { "uninstall" } else { "install" }.to_string();
    let default_dir = initial_obs_dir.clone();

    let ipc_proxy = proxy.clone();
    let webview = WebViewBuilder::with_web_context(&mut web_context)
        .with_background_color((11, 11, 12, 255))
        .with_custom_protocol("openstream".into(), move |_webview_id, request| {
            let path = request.uri().path();
            let (mime, body): (&str, Vec<u8>) = match path {
                "/fonts/geist-pixel.woff2" => ("font/woff2", FONT_PIXEL.to_vec()),
                "/fonts/geist.woff2" => ("font/woff2", FONT_SANS.to_vec()),
                "/fonts/geist-mono.woff2" => ("font/woff2", FONT_MONO.to_vec()),
                _ => ("text/html; charset=utf-8", INDEX_HTML.as_bytes().to_vec()),
            };
            Response::builder()
                .header(CONTENT_TYPE, mime)
                .body(body.into())
                .unwrap()
        })
        .with_ipc_handler(move |req| {
            let body = req.body();
            let msg: IpcMessage = match serde_json::from_str(body) {
                Ok(m) => m,
                Err(_) => return,
            };
            let id = msg.id.unwrap_or_default();

            match msg.cmd.as_str() {
                "drag" => {
                    let _ = ipc_proxy.send_event(UserEvent::DragWindow);
                }
                "minimize" => {
                    let _ = ipc_proxy.send_event(UserEvent::Minimize);
                }
                "close" => {
                    let _ = ipc_proxy.send_event(UserEvent::Close);
                }
                "init" => {
                    let dir = default_dir.clone();
                    let mode = initial_mode.clone();
                    let p = ipc_proxy.clone();
                    thread::spawn(move || {
                        let status = installer::inspect_env(&dir, &mode);
                        let payload = serde_json::to_string(&status).unwrap_or_else(|_| "{}".into());
                        let _ = p.send_event(UserEvent::JsCallback { id, payload });
                    });
                }
                "check_dir" => {
                    let dir = msg
                        .dir
                        .map(PathBuf::from)
                        .unwrap_or_else(|| default_dir.clone());
                    let mode = initial_mode.clone();
                    let p = ipc_proxy.clone();
                    thread::spawn(move || {
                        let status = installer::inspect_env(&dir, &mode);
                        let payload = serde_json::to_string(&status).unwrap_or_else(|_| "{}".into());
                        let _ = p.send_event(UserEvent::JsCallback { id, payload });
                    });
                }
                "browse" => {
                    let start = msg
                        .dir
                        .map(PathBuf::from)
                        .unwrap_or_else(|| default_dir.clone());
                    let mode = initial_mode.clone();
                    let p = ipc_proxy.clone();
                    thread::spawn(move || {
                        let mut dialog = rfd::FileDialog::new()
                            .set_title("Select OBS Studio installation folder");
                        if start.is_dir() {
                            dialog = dialog.set_directory(&start);
                        }
                        let picked = dialog.pick_folder();
                        let target = picked.unwrap_or(start);
                        let status = installer::inspect_env(&target, &mode);
                        let payload = serde_json::to_string(&status).unwrap_or_else(|_| "{}".into());
                        let _ = p.send_event(UserEvent::JsCallback { id, payload });
                    });
                }
                "close_obs" => {
                    let dir = msg
                        .dir
                        .map(PathBuf::from)
                        .unwrap_or_else(|| default_dir.clone());
                    let mode = initial_mode.clone();
                    let p = ipc_proxy.clone();
                    thread::spawn(move || {
                        let _ = installer::close_obs_gracefully();
                        let status = installer::inspect_env(&dir, &mode);
                        let payload = serde_json::to_string(&status).unwrap_or_else(|_| "{}".into());
                        let _ = p.send_event(UserEvent::JsCallback { id, payload });
                    });
                }
                "install" => {
                    let dir = msg
                        .dir
                        .map(PathBuf::from)
                        .unwrap_or_else(|| default_dir.clone());
                    let p = ipc_proxy.clone();
                    thread::spawn(move || {
                        let res = if !current_user && installer::needs_elevation_for_dir(&dir) {
                            match installer::run_elevated_worker("install", &dir, current_user) {
                                Ok(r) => r,
                                Err(e) => installer::ActionResult {
                                    ok: false,
                                    message: e,
                                    installed_path: None,
                                    removed_stale: 0,
                                    obs_dir: dir.to_string_lossy().to_string(),
                                    steps: vec![],
                                },
                            }
                        } else {
                            installer::perform_install(&dir, current_user, None)
                        };
                        let payload = serde_json::to_string(&res).unwrap_or_else(|_| "{}".into());
                        let _ = p.send_event(UserEvent::JsCallback { id, payload });
                    });
                }
                "uninstall" => {
                    let dir = msg
                        .dir
                        .map(PathBuf::from)
                        .unwrap_or_else(|| default_dir.clone());
                    let p = ipc_proxy.clone();
                    thread::spawn(move || {
                        let res = if !current_user && installer::needs_elevation_for_dir(&dir) {
                            match installer::run_elevated_worker("uninstall", &dir, current_user) {
                                Ok(r) => r,
                                Err(e) => installer::ActionResult {
                                    ok: false,
                                    message: e,
                                    installed_path: None,
                                    removed_stale: 0,
                                    obs_dir: dir.to_string_lossy().to_string(),
                                    steps: vec![],
                                },
                            }
                        } else {
                            installer::perform_uninstall(&dir, None)
                        };
                        let payload = serde_json::to_string(&res).unwrap_or_else(|_| "{}".into());
                        let _ = p.send_event(UserEvent::JsCallback { id, payload });
                    });
                }
                "launch_obs" => {
                    let dir = msg
                        .dir
                        .map(PathBuf::from)
                        .unwrap_or_else(|| default_dir.clone());
                    let _ = installer::launch_obs(&dir);
                    let _ = ipc_proxy.send_event(UserEvent::Close);
                }
                "open_author" => {
                    let _ = std::process::Command::new("rundll32")
                        .args(["url.dll,FileProtocolHandler", "https://yash0.in"])
                        .spawn();
                }
                _ => {}
            }
        })
        .with_url("http://openstream.localhost/")
        .with_devtools(cfg!(debug_assertions))
        .build(&window)?;

    window.set_visible(true);

    event_loop.run(move |event, _, control_flow| {
        *control_flow = ControlFlow::Wait;
        match event {
            Event::WindowEvent {
                event: WindowEvent::CloseRequested,
                ..
            } => *control_flow = ControlFlow::Exit,
            Event::UserEvent(user_event) => match user_event {
                UserEvent::DragWindow => {
                    let _ = window.drag_window();
                }
                UserEvent::Minimize => {
                    window.set_minimized(true);
                }
                UserEvent::Close => {
                    *control_flow = ControlFlow::Exit;
                }
                UserEvent::JsCallback { id, payload } => {
                    let script = format!(
                        "window.__osResolve && window.__osResolve({}, {});",
                        serde_json::to_string(&id).unwrap_or_else(|_| "\"\"".into()),
                        payload
                    );
                    let _ = webview.evaluate_script(&script);
                }
            },
            _ => {}
        }
    });
}
