mod files;
mod sites;
mod web;

use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use dot_core::{LinkSite, Prepared, Store};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::{HashMap, VecDeque},
    fs,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex, MutexGuard,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
};
use tauri::{AppHandle, Emitter, LogicalPosition, LogicalSize, Manager, Webview, WebviewUrl};

const STORAGE: &str = include_str!("../../../android/app/src/main/assets/storage.js");
const FILE_EXPORT: &str = include_str!("../../../android/app/src/main/assets/file-export.js");
const CHAT_ICON: &[u8] = include_bytes!("../../../android/app/src/main/assets/chatgpt-icon.png");
const SETTINGS_ICON: &[u8] =
    include_bytes!("../../../android/app/src/main/assets/settings-icon.svg");
const LINK_ICON: &[u8] = include_bytes!("../../../android/app/src/main/assets/website-link.svg");
const CHAT: &str = "dot.builtin.chatgpt";
const SETTINGS: &str = "dot.builtin.settings";

struct ConsoleState {
    root: PathBuf,
    store: Mutex<Store>,
    pages: Mutex<HashMap<String, Webview>>,
    pending: Mutex<HashMap<u64, Prepared>>,
    ready: Mutex<VecDeque<u64>>,
    opened_files: Mutex<VecDeque<PathBuf>>,
    files: Mutex<Option<files::Transfer>>,
    file_work: AtomicBool,
    sequence: AtomicU64,
}

type State = Arc<ConsoleState>;

impl ConsoleState {
    fn next(&self) -> u64 {
        self.sequence.fetch_add(1, Ordering::Relaxed)
    }
    fn store(&self) -> Result<MutexGuard<'_, Store>> {
        lock(&self.store)
    }
    fn cache(&self) -> PathBuf {
        self.root.join("transfers")
    }
}

fn lock<T>(mutex: &Mutex<T>) -> Result<MutexGuard<'_, T>> {
    mutex
        .lock()
        .map_err(|_| anyhow::anyhow!("控制台状态不可用"))
}

fn catalog(store: &Store) -> Value {
    let mut apps = vec![
        builtin(CHAT, "ChatGPT", Some("https://chatgpt.com/")),
        builtin(SETTINGS, "设置", None),
    ];
    apps.extend(store.list().map(|item| {
        let mut app = serde_json::to_value(&item.manifest).unwrap_or_default();
        app["kind"] = json!(item.manifest.kind());
        app
    }));
    apps.sort_by(|a, b| a["name"].as_str().cmp(&b["name"].as_str()));
    static WEBVIEW_VERSION: std::sync::OnceLock<String> = std::sync::OnceLock::new();
    let webview = WEBVIEW_VERSION.get_or_init(|| tauri::webview_version().unwrap_or_default());
    json!({"apps":apps,"preferences":store.preferences(),"version":env!("CARGO_PKG_VERSION"),"webview":webview})
}

fn builtin(id: &str, name: &str, url: Option<&str>) -> Value {
    json!({"id":id,"name":name,"url":url,"version":7,"kind":"builtIn",
        "implementation":if url.is_some() {"在线网页"} else {"Windows 原生"}})
}

fn field<'a>(args: &'a Value, key: &str) -> Result<&'a str> {
    args[key]
        .as_str()
        .with_context(|| format!("缺少字段 {key}"))
}

fn trusted(webview: &Webview) -> Result<()> {
    ensure!(webview.label() == "console", "此操作只供本地控制台使用");
    Ok(())
}

#[tauri::command]
async fn console(
    webview: Webview,
    state: tauri::State<'_, State>,
    action: String,
    args: Value,
) -> Result<Value, String> {
    trusted(&webview).map_err(|error| error.to_string())?;
    if action == "appearance" {
        return field(&args, "mode")
            .and_then(|mode| web::set_appearance(&webview, mode))
            .map(|()| Value::Null)
            .map_err(|error| error.to_string());
    }
    let state = state.inner().clone();
    tauri::async_runtime::spawn_blocking(move || dispatch(&state, &action, args))
        .await
        .map_err(|error| error.to_string())?
        .map_err(|error| format!("{error:#}"))
}

fn dispatch(state: &State, action: &str, args: Value) -> Result<Value> {
    match action {
        "catalog" => Ok(catalog(&*state.store()?)),
        "preferences" => {
            state.store()?.set_preferences(args)?;
            Ok(Value::Null)
        }
        "import" => {
            let restore = args["restore"].as_bool().unwrap_or(false);
            let Some(path) = rfd::FileDialog::new()
                .set_title(if restore {
                    "恢复 Dot 备份"
                } else {
                    "导入文件"
                })
                .pick_file()
            else {
                return Ok(Value::Null);
            };
            prepare_file(state, &path, restore)
        }
        "incoming" => {
            let file = lock(&state.opened_files)?.pop_front();
            Ok(file
                .map(|path| prepare_file(state, &path, false))
                .transpose()?
                .unwrap_or_default())
        }
        "download" => {
            let token = lock(&state.ready)?.pop_front();
            Ok(token
                .map(|token| preview(state, token))
                .transpose()?
                .unwrap_or_default())
        }
        "cancel" | "install" => {
            let token = args["token"].as_u64().context("导入已失效")?;
            let prepared = lock(&state.pending)?.remove(&token).context("导入已失效")?;
            if action == "cancel" {
                return Ok(Value::Null);
            }
            let changed = state.store()?.install(prepared, STORAGE)?;
            for id in &changed {
                close_page(state, id)?;
            }
            let mut result = catalog(&*state.store()?);
            result["changed"] = json!(changed);
            Ok(result)
        }
        "export" => {
            let id = args["id"].as_str();
            let name = format!("{}.destiny", id.unwrap_or("dot-backup"));
            let Some(path) = rfd::FileDialog::new()
                .set_title("导出 Dot 应用或备份")
                .add_filter("Dot 应用包与备份", &["destiny"])
                .set_file_name(name)
                .save_file()
            else {
                return Ok(Value::Null);
            };
            state
                .store()?
                .export(&path, id, args["data"].as_bool().unwrap_or(true))?;
            Ok(json!(path))
        }
        "remove" => {
            let id = field(&args, "id")?;
            state.store()?.delete(id)?;
            close_page(state, id)?;
            Ok(catalog(&*state.store()?))
        }
        "rename" => {
            state
                .store()?
                .rename(field(&args, "id")?, field(&args, "name")?)?;
            Ok(catalog(&*state.store()?))
        }
        "probe" => Ok(serde_json::to_value(sites::probe(field(&args, "url")?)?)?),
        "link" => {
            let site: LinkSite = serde_json::from_value(args["site"].clone())?;
            let icon = sites::decode_icon(args["icon"].as_str().unwrap_or_default());
            let (data, extension) = icon
                .as_ref()
                .map(|(bytes, format)| (bytes.as_slice(), *format))
                .unwrap_or((LINK_ICON, "svg"));
            let id = state.store()?.save_link(site, data, extension)?;
            close_page(state, &id)?;
            Ok(catalog(&*state.store()?))
        }
        "close" => {
            close_page(state, field(&args, "id")?)?;
            Ok(Value::Null)
        }
        "back" => {
            if let Some(page) = lock(&state.pages)?.get(field(&args, "id")?) {
                page.eval("history.back()")?;
            }
            Ok(Value::Null)
        }
        "refresh" => {
            if let Some(page) = lock(&state.pages)?.get(field(&args, "id")?) {
                page.reload()?;
            }
            Ok(Value::Null)
        }
        _ => anyhow::bail!("未知控制台操作"),
    }
}

fn prepare_file(state: &State, path: &Path, restore: bool) -> Result<Value> {
    let prepared = state.store()?.prepare(path, restore)?;
    let token = state.next();
    lock(&state.pending)?.insert(token, prepared);
    preview(state, token)
}

fn preview(state: &State, token: u64) -> Result<Value> {
    let pending = lock(&state.pending)?;
    let item = pending.get(&token).context("导入已失效")?;
    Ok(json!({"token":token,"preview":state.store()?.preview(item)}))
}

fn close_page(state: &State, id: &str) -> Result<()> {
    if let Some(page) = lock(&state.pages)?.remove(id) {
        web::release_transfer(state, page.label());
        page.close()?;
    }
    Ok(())
}

#[derive(Deserialize)]
struct Pane {
    id: String,
    x: f64,
    y: f64,
    width: f64,
    height: f64,
    route: Option<String>,
}

impl Pane {
    fn valid(&self) -> bool {
        [self.x, self.y, self.width, self.height]
            .iter()
            .all(|value| value.is_finite() && (0.0..=16384.0).contains(value))
            && self.width > 0.0
            && self.height > 0.0
    }
    fn bounds(&self) -> tauri::Rect {
        tauri::Rect {
            position: LogicalPosition::new(self.x, self.y).into(),
            size: LogicalSize::new(self.width, self.height).into(),
        }
    }
}

#[tauri::command]
async fn layout(
    webview: Webview,
    state: tauri::State<'_, State>,
    panes: Vec<Pane>,
) -> Result<Value, String> {
    trusted(&webview).map_err(|error| error.to_string())?;
    let state = state.inner().clone();
    let window = webview.window();
    tauri::async_runtime::spawn_blocking(move || -> Result<Value> {
        ensure!(
            panes.len() <= 2 && panes.iter().all(Pane::valid),
            "双栏尺寸无效"
        );
        let mut pages = lock(&state.pages)?;
        for (id, page) in pages.iter() {
            if !panes.iter().any(|pane| &pane.id == id) {
                page.hide()?;
            }
        }
        for pane in &panes {
            if pane.id == SETTINGS {
                continue;
            }
            if !pages.contains_key(&pane.id) {
                let created = web::create(&window, &state, pane)?;
                pages.insert(pane.id.clone(), created);
            }
            if let Some(page) = pages.get(&pane.id) {
                page.set_bounds(pane.bounds())?;
                page.show()?;
            }
        }
        let mut routes = HashMap::new();
        for (id, page) in pages.iter().filter(|(id, _)| id.as_str() != CHAT) {
            if let Ok(url) = page.url() {
                if url.origin().ascii_serialization() == dot_core::app_origin(id) {
                    routes.insert(id, url.to_string());
                }
            }
        }
        Ok(json!(routes))
    })
    .await
    .map_err(|error| error.to_string())?
    .map_err(|error| format!("{error:#}"))
}

#[tauri::command]
fn read_icon(
    webview: Webview,
    state: tauri::State<'_, State>,
    id: String,
) -> Result<String, String> {
    fn encode(state: &State, id: &str) -> Result<String> {
        let (mime, bytes) = match id {
            CHAT => ("image/png", CHAT_ICON.to_vec()),
            SETTINGS => ("image/svg+xml", SETTINGS_ICON.to_vec()),
            _ => {
                let store = state.store()?;
                let app = store.get(id).context("应用未安装")?;
                let mime = match app
                    .manifest
                    .icon
                    .rsplit('.')
                    .next()
                    .map(str::to_ascii_lowercase)
                    .as_deref()
                {
                    Some("png") => "image/png",
                    Some("svg") => "image/svg+xml",
                    Some("webp") => "image/webp",
                    _ => "image/jpeg",
                };
                (
                    mime,
                    fs::read(store.directory(app).join(&app.manifest.icon))?,
                )
            }
        };
        Ok(format!("data:{mime};base64,{}", STANDARD.encode(bytes)))
    }
    trusted(&webview)
        .and_then(|_| encode(state.inner(), &id))
        .map_err(|error| error.to_string())
}

fn accept_files(app: &AppHandle, args: impl IntoIterator<Item = PathBuf>) {
    let Some(state) = app.try_state::<State>() else {
        return;
    };
    if let Ok(mut files) = state.opened_files.lock() {
        files.extend(args.into_iter().filter(|path| {
            path.is_file()
                && path
                    .extension()
                    .is_some_and(|ext| ext.eq_ignore_ascii_case("destiny"))
        }));
        let _ = app.emit("dot-incoming", ());
    }
}

pub fn run() {
    let result = tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, args, cwd| {
            accept_files(
                app,
                args.into_iter()
                    .skip(1)
                    .map(|path| Path::new(&cwd).join(path)),
            );
            if let Some(window) = app.get_window("dot") {
                let _ = window.set_focus();
            }
        }))
        .setup(|app| {
            let root = app.path().app_local_data_dir()?;
            fs::create_dir_all(root.join("transfers"))?;
            let state = Arc::new(ConsoleState {
                store: Mutex::new(Store::open(root.clone())?),
                root,
                pages: Mutex::default(),
                pending: Mutex::default(),
                ready: Mutex::default(),
                opened_files: Mutex::default(),
                files: Mutex::default(),
                file_work: Default::default(),
                sequence: AtomicU64::new(1),
            });
            app.manage(state.clone());
            accept_files(app.handle(), std::env::args_os().skip(1).map(PathBuf::from));
            let window = tauri::window::WindowBuilder::new(app, "dot")
                .title("Dot 控制台")
                .inner_size(1120.0, 760.0)
                .min_inner_size(640.0, 440.0)
                .build()?;
            let size = window.inner_size()?;
            window.add_child(
                tauri::webview::WebviewBuilder::new(
                    "console",
                    WebviewUrl::App("index.html".into()),
                )
                .data_directory(state.root.join("webview"))
                .auto_resize(),
                LogicalPosition::new(0, 0),
                size,
            )?;
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![console, layout, read_icon])
        .run(tauri::generate_context!());
    if let Err(error) = result {
        eprintln!("无法启动 Dot 控制台：{error}");
        rfd::MessageDialog::new()
            .set_title("无法启动 Dot 控制台")
            .set_description(error.to_string())
            .show();
    }
}
