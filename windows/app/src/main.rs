#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
// Creating a window inside an event handler deadlocks WebView2, so windows are always opened from a separate thread.

mod clipboard;

use clipboard::{Board, Content};
use serde::Serialize;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{image::Image, AppHandle, DragDropEvent, Emitter, Manager, PhysicalPosition, PhysicalSize, RunEvent, State, WebviewUrl, WebviewWindowBuilder, WindowEvent};
use tauri_plugin_autostart::ManagerExt;
use twining_core::{Event, Hub, Link, Snapshot, LIFETIME};

const AUTO_LIMIT: u64 = 25_000_000;
const WIDTH: f64 = 320.0;
/// The first part is what Tauri passes by default. Every window must use the same arguments.
#[cfg(windows)]
const BROWSER: &str = "--disable-features=msWebOOUI,msPdfOOUI,msSmartScreenProtection --autoplay-policy=no-user-gesture-required";

struct Twining {
    hub: Arc<Hub>,
    board: Box<dyn Board>,
    dir: PathBuf,
    s: Mutex<Local>,
}

#[derive(Default)]
struct Local {
    handled: u32,
    unsent: Option<Instant>,
    flushing: bool,
    large: Vec<PathBuf>,
    code: Option<(Code, Instant)>,
    anchor: Option<PhysicalPosition<f64>>,
    closed: Option<Instant>,
    dropped: Option<Instant>,
}

#[derive(Serialize, Clone)]
struct Code {
    n: usize,
    bits: String,
}

#[derive(Serialize, Clone)]
struct View {
    #[serde(flatten)]
    hub: Snapshot,
    code: Option<Code>,
    large: Vec<String>,
    login: bool,
}

type App<'a> = State<'a, Arc<Twining>>;

impl Twining {
    fn local(&self) -> MutexGuard<'_, Local> {
        self.s.lock().unwrap()
    }

    fn welcomed(&self) -> bool {
        self.dir.join("welcomed").exists()
    }

    fn view(&self, app: &AppHandle) -> View {
        let s = self.local();
        View {
            hub: self.hub.snapshot(),
            code: s.code.as_ref().map(|c| c.0.clone()),
            large: s.large.iter().map(|p| p.file_name().unwrap_or_default().to_string_lossy().into_owned()).collect(),
            login: app.autolaunch().is_enabled().unwrap_or(false),
        }
    }

    fn publish(&self, app: &AppHandle) {
        let v = self.view(app);
        let dim = v.hub.link == Link::Searching || v.hub.paused;
        if let Some(t) = app.tray_by_id("twining") {
            let _ = t.set_icon(icon(dim));
            let _ = t.set_tooltip(Some(match v.hub.link {
                _ if v.hub.paused => "Twining: paused",
                Link::Unpaired => "Twining",
                Link::Searching => "Twining: can't find your phone",
                Link::Connected => "Twining: connected",
            }));
        }
        let _ = app.emit("state", v);
    }

    /// A code is only live while a window that shows it is open.
    fn refresh_code(&self, app: &AppHandle) {
        let open = app.get_webview_window("panel").is_some() || app.get_webview_window("welcome").is_some();
        let wanted = open && self.hub.snapshot().link == Link::Unpaired;
        let mut s = self.local();
        if !wanted {
            if s.code.take().is_some() {
                self.hub.close_pairing();
            }
        } else if s.code.as_ref().is_none_or(|c| c.1.elapsed() > LIFETIME - Duration::from_secs(5)) {
            s.code = self.hub.open_pairing().and_then(|link| {
                let q = qrcode::QrCode::with_error_correction_level(link, qrcode::EcLevel::L).ok()?;
                let bits = q.to_colors().iter().map(|c| if *c == qrcode::Color::Dark { '1' } else { '0' }).collect();
                Some((Code { n: q.width(), bits }, Instant::now()))
            });
        }
    }

    // Clipboard

    fn tick(self: &Arc<Self>) -> bool {
        let snap = self.hub.snapshot();
        let mut s = self.local();
        let count = self.board.count();
        let mut changed = false;
        if count != s.handled {
            s.handled = count;
            changed = !std::mem::take(&mut s.large).is_empty();
            s.unsent = (snap.link != Link::Unpaired && !snap.paused).then(Instant::now);
        }
        let Some(since) = s.unsent else { return changed };
        if since.elapsed() > Duration::from_secs(600) {
            s.unsent = None;
        }
        if snap.link != Link::Connected || snap.paused || s.flushing || s.unsent.is_none() {
            return changed;
        }
        match self.board.read() {
            Content::Busy => return changed,
            Content::Nothing => s.unsent = None,
            Content::Files(files) => {
                s.unsent = None;
                let total: u64 = files.iter().filter_map(|f| f.metadata().ok()).map(|m| m.len()).sum();
                if total > AUTO_LIMIT {
                    s.large = files;
                    return true;
                }
                drop(s);
                self.hub.send_files(&files);
            }
            Content::Clip(c) => {
                s.flushing = true;
                let me = self.clone();
                tauri::async_runtime::spawn(async move {
                    let ok = me.hub.send(&c).await;
                    let mut s = me.local();
                    s.flushing = false;
                    if ok && s.handled == count {
                        s.unsent = None;
                    }
                });
            }
        }
        changed
    }

    /// Held under the lock, so the clipboard watcher never mistakes our own write for a copy.
    fn write(&self, f: impl FnOnce(&dyn Board) -> bool) {
        let mut s = self.local();
        f(&*self.board);
        s.handled = self.board.count();
        s.unsent = None;
    }

    fn skip_current(&self) {
        self.write(|_| true);
    }
}

fn icon(dim: bool) -> Option<Image<'static>> {
    Image::from_bytes(if dim { include_bytes!("../icons/tray-dim.png") } else { include_bytes!("../icons/tray.png") }).ok()
}

// Windows

fn builder<'a>(app: &'a AppHandle, label: &str, page: &str) -> WebviewWindowBuilder<'a, tauri::Wry, AppHandle> {
    let b = WebviewWindowBuilder::new(app, label, WebviewUrl::App(page.into())).title("Twining").resizable(false).visible(false);
    #[cfg(windows)]
    let b = b.additional_browser_args(BROWSER);
    b
}

fn open(app: &AppHandle) {
    let app = app.clone();
    thread::spawn(move || {
        let t = app.state::<Arc<Twining>>().inner().clone();
        let welcome = !t.welcomed() && t.hub.snapshot().link == Link::Unpaired;
        let label = if welcome { "welcome" } else { "panel" };
        if let Some(w) = app.get_webview_window(label) {
            let _ = w.set_focus();
            return;
        }
        let made = if welcome {
            builder(&app, label, "welcome.html").inner_size(960.0, 600.0).maximizable(false).center().build()
        } else {
            let b = builder(&app, label, "panel.html").inner_size(WIDTH, 420.0).decorations(false).skip_taskbar(true).always_on_top(true).shadow(true);
            #[cfg(windows)]
            let b = b.transparent(true).effects(tauri::window::EffectsBuilder::new().effect(tauri::window::Effect::Acrylic).build());
            b.build()
        };
        if made.is_ok() {
            t.refresh_code(&app);
            t.publish(&app);
        }
        if let (true, Ok(w)) = (welcome, made) {
            let _ = w.show();
            let _ = w.set_focus();
        }
    });
}

/// Above the tray icon, inside the work area of the screen the taskbar is on.
fn place(app: &AppHandle, height: f64) {
    let Some(w) = app.get_webview_window("panel") else { return };
    let anchor = app.state::<Arc<Twining>>().local().anchor;
    let at = anchor.and_then(|a| app.monitor_from_point(a.x, a.y).ok().flatten()).or_else(|| app.primary_monitor().ok().flatten());
    let Some(m) = at else { return };
    let (area, k) = (m.work_area(), m.scale_factor());
    let size = PhysicalSize::new((WIDTH * k).round() as i32, (height * k).round() as i32);
    let gap = (12.0 * k) as i32;
    let (left, top) = (area.position.x + gap, area.position.y + gap);
    let (right, bottom) = (area.position.x + area.size.width as i32 - gap - size.width, area.position.y + area.size.height as i32 - gap - size.height);
    let x = anchor.map_or(right, |a| a.x as i32 - size.width / 2).min(right).max(left);
    let y = if anchor.is_some_and(|a| a.y < (top + bottom) as f64 / 2.0) { top } else { bottom };
    let _ = w.set_size(PhysicalSize::new(size.width as u32, size.height as u32));
    let _ = w.set_position(PhysicalPosition::new(x, y));
    if !w.is_visible().unwrap_or(true) {
        let _ = w.show();
        let _ = w.set_focus();
    }
}

fn close_panel(app: &AppHandle) {
    if let Some(w) = app.get_webview_window("panel") {
        app.state::<Arc<Twining>>().local().closed = Some(Instant::now());
        let _ = w.destroy();
    }
}

#[cfg(windows)]
fn mouse_down() -> bool {
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::{GetAsyncKeyState, VK_LBUTTON};
    unsafe { GetAsyncKeyState(VK_LBUTTON as i32) < 0 }
}
#[cfg(not(windows))]
fn mouse_down() -> bool {
    false
}

/// Clicking elsewhere closes the panel, but pressing on a file to drag it here must not.
fn blurred(app: &AppHandle) {
    let app = app.clone();
    thread::spawn(move || {
        while mouse_down() {
            thread::sleep(Duration::from_millis(30));
        }
        thread::sleep(Duration::from_millis(200));
        let dropped = app.state::<Arc<Twining>>().local().dropped.is_some_and(|t| t.elapsed() < Duration::from_secs(1));
        if !dropped && app.get_webview_window("panel").is_some_and(|w| !w.is_focused().unwrap_or(false)) {
            close_panel(&app);
        }
    });
}

// Called from the pages

#[tauri::command]
fn view(app: AppHandle, t: App) -> View {
    t.view(&app)
}
#[tauri::command]
fn pause(t: App, on: bool) {
    t.hub.set_paused(on);
}
#[tauri::command]
fn cancel(t: App) {
    t.hub.cancel_transfer();
}
#[tauri::command]
fn unpair(t: App) {
    t.hub.unpair();
}
#[tauri::command]
fn send_large(t: App) {
    let files = std::mem::take(&mut t.local().large);
    t.hub.send_files(&files);
}
#[tauri::command]
fn login(app: AppHandle, t: App, on: bool) {
    let a = app.autolaunch();
    let _ = if on { a.enable() } else { a.disable() };
    t.publish(&app);
}
#[tauri::command]
fn fit(app: AppHandle, height: f64) {
    place(&app, height.clamp(100.0, 900.0));
}
#[tauri::command]
fn hide(app: AppHandle) {
    close_panel(&app);
}
#[tauri::command]
fn quit(app: AppHandle) {
    app.exit(0);
}
#[tauri::command]
fn finish_welcome(app: AppHandle) {
    if let Some(w) = app.get_webview_window("welcome") {
        let _ = w.close();
    }
}

fn files_in(args: &[String]) -> Vec<PathBuf> {
    args.iter().skip(1).filter(|a| !a.starts_with("--")).map(PathBuf::from).filter(|p| p.exists()).collect()
}

fn main() {
    let var = |k: &str| std::env::var(k).ok();
    let test_dir = var("TWINING_DIR").map(PathBuf::from);
    let mut b = tauri::Builder::default();
    if test_dir.is_none() {
        b = b.plugin(tauri_plugin_single_instance::init(|app, args, _| {
            let files = files_in(&args);
            if files.is_empty() {
                open(app);
            } else {
                app.state::<Arc<Twining>>().hub.send_files(&files);
            }
        }));
    }
    let app = b
        .plugin(tauri_plugin_autostart::init(tauri_plugin_autostart::MacosLauncher::LaunchAgent, Some(vec!["--hidden"])))
        .invoke_handler(tauri::generate_handler![view, pause, cancel, unpair, send_large, login, fit, hide, quit, finish_welcome])
        .setup(move |app| {
            let dir = match &test_dir {
                Some(d) => d.clone(),
                None => app.path().local_data_dir()?.join("Twining"),
            };
            let downloads = test_dir.clone().map_or_else(|| app.path().download_dir(), Ok)?.join("Twining");
            let name = var("TWINING_NAME").or(var("COMPUTERNAME")).unwrap_or("PC".into());
            let rt = tauri::async_runtime::block_on(async { tokio::runtime::Handle::current() });
            let (hub, mut events) = Hub::new(&dir, &downloads, &name, rt)?;
            let board = clipboard::system();
            let s = Mutex::new(Local { handled: board.count(), ..Default::default() });
            let t = Arc::new(Twining { hub, board, dir, s });
            app.manage(t.clone());

            let h = app.handle();
            let menu = Menu::with_items(h, &[&MenuItem::with_id(h, "open", "Open Twining", true, None::<&str>)?, &MenuItem::with_id(h, "intro", "Watch intro", true, None::<&str>)?, &MenuItem::with_id(h, "quit", "Quit Twining", true, None::<&str>)?])?;
            TrayIconBuilder::with_id("twining")
                .icon(icon(false).ok_or("no icon")?)
                .tooltip("Twining")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(|app, e| match e.id().as_ref() {
                    "open" => open(app),
                    "intro" => {
                        let t = app.state::<Arc<Twining>>();
                        if t.hub.snapshot().link == Link::Unpaired {
                            let _ = std::fs::remove_file(t.dir.join("welcomed"));
                        }
                        open(app);
                    }
                    "quit" => app.exit(0),
                    _ => {}
                })
                .on_tray_icon_event(|tray, e| {
                    if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, rect, .. } = e {
                        let app = tray.app_handle();
                        let (p, z) = (rect.position.to_physical::<f64>(1.0), rect.size.to_physical::<f64>(1.0));
                        let t = app.state::<Arc<Twining>>();
                        let just_closed = {
                            let mut s = t.local();
                            s.anchor = Some(PhysicalPosition::new(p.x + z.width / 2.0, p.y + z.height / 2.0));
                            s.closed.is_some_and(|c| c.elapsed() < Duration::from_millis(400))
                        };
                        if app.get_webview_window("panel").is_some() {
                            close_panel(app);
                        } else if !just_closed {
                            open(app);
                        }
                    }
                })
                .build(app)?;

            let (app2, t2) = (h.clone(), t.clone());
            tauri::async_runtime::spawn(async move {
                while let Some(e) = events.recv().await {
                    match e {
                        Event::Clip(c) => t2.write(|b| b.write(&c)),
                        Event::Files(f) => t2.write(|b| b.write_files(&f)),
                        Event::Resumed => t2.skip_current(),
                        Event::Connected | Event::Changed => {}
                    }
                    t2.refresh_code(&app2);
                    t2.publish(&app2);
                }
            });
            let (app3, t3) = (h.clone(), t.clone());
            thread::spawn(move || loop {
                thread::sleep(Duration::from_millis(400));
                let had = t3.local().code.as_ref().map(|c| c.1);
                t3.refresh_code(&app3);
                let renewed = t3.local().code.as_ref().map(|c| c.1) != had;
                if t3.tick() || renewed {
                    t3.publish(&app3);
                }
            });
            t.hub.start(None, true);
            let files = files_in(&std::env::args().collect::<Vec<_>>());
            if !files.is_empty() {
                t.hub.send_files(&files);
            }
            if !std::env::args().any(|a| a == "--hidden") {
                open(h);
            }
            Ok(())
        })
        .on_window_event(|w, e| {
            let app = w.app_handle();
            let t = app.state::<Arc<Twining>>();
            match (w.label(), e) {
                ("panel", WindowEvent::Focused(false)) => blurred(app),
                ("panel", WindowEvent::DragDrop(d)) => {
                    let over = matches!(d, DragDropEvent::Enter { .. } | DragDropEvent::Over { .. });
                    if !matches!(d, DragDropEvent::Over { .. }) {
                        let _ = app.emit("over", over);
                    }
                    if let DragDropEvent::Drop { paths, .. } = d {
                        t.local().dropped = Some(Instant::now());
                        let s = t.hub.snapshot();
                        if s.link == Link::Connected && !s.paused {
                            t.hub.send_files(paths);
                        }
                        let _ = w.set_focus();
                    }
                }
                ("welcome", WindowEvent::Destroyed) => {
                    let _ = std::fs::write(t.dir.join("welcomed"), "");
                    open(app);
                }
                _ => {}
            }
        })
        .build(tauri::generate_context!())
        .expect("Twining could not start");
    app.run(|_, e| {
        // No code means the last window closed. Quit always carries one.
        if let RunEvent::ExitRequested { code: None, api, .. } = e {
            api.prevent_exit();
        }
    });
}
