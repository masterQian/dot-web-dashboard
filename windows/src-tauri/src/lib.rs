mod files;
mod github;
mod sites;
mod tab_overlay;
mod web;

use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use dot_core::{LinkSite, Prepared, Store};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::{HashMap, VecDeque},
    fs,
    io::Read,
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
const GITHUB_ICON: &[u8] = include_bytes!("../../../android/app/src/main/assets/github-icon.png");
const LINK_ICON: &[u8] = include_bytes!("../../../android/app/src/main/assets/website-link.svg");
const CHAT: &str = "dot.builtin.chatgpt";
const SETTINGS: &str = "dot.builtin.settings";
const GITHUB: &str = "dot.builtin.github";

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
        builtin(GITHUB, "GitHub", None),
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
    json!({"id":id,"name":name,"url":url,"version":8,"kind":"builtIn",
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
            let Some(path) = rfd::FileDialog::new()
                .set_title("导入单个 Dot 应用")
                .pick_file()
            else {
                return Ok(Value::Null);
            };
            prepare_file(state, &path)
        }
        "local-import" => local_import(state, field(&args, "id")?, local_transfer(&args)?),
        "incoming" => {
            let file = lock(&state.opened_files)?.pop_front();
            Ok(file
                .map(|path| prepare_file(state, &path))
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
            let id = field(&args, "id")?;
            let mode = local_transfer(&args)?;
            let version = state
                .store()?
                .get(id)
                .context("应用未安装")?
                .manifest
                .version;
            let name = match mode {
                LocalTransfer::Package => format!("{id}-v{version}.destiny"),
                LocalTransfer::Data => format!("{id}-data.json"),
                LocalTransfer::Both => format!("{id}-v{version}-with-data.destiny"),
            };
            let (label, extension) = mode.file_type();
            let Some(path) = rfd::FileDialog::new()
                .set_title(format!("导出{label}"))
                .add_filter(label, &[extension])
                .set_file_name(name)
                .save_file()
            else {
                return Ok(Value::Null);
            };
            let store = state.store()?;
            match mode {
                LocalTransfer::Data => store.export_data_file(&path, id)?,
                _ => store.export(&path, Some(id), mode == LocalTransfer::Both)?,
            }
            Ok(json!(path))
        }
        "cloud-settings" => github::settings(),
        "cloud-configure" => github::configure(field(&args, "repository")?, field(&args, "token")?),
        "cloud-disconnect" => github::disconnect(),
        "cloud-apps" => Ok(json!(github::Client::connect()?.apps()?)),
        "cloud-app" => {
            let id = field(&args, "id")?;
            let client = github::Client::connect()?;
            Ok(json!({"versions":client.versions(id)?,"backups":client.backups(id)?}))
        }
        "cloud-preview-data" => {
            let id = field(&args, "id")?;
            let bytes = github::Client::connect()?.restore(id, field(&args, "name")?)?;
            dot_core::preview_user_data(id, &bytes)
        }
        "cloud-download" => {
            let id = field(&args, "id")?;
            let version = args["version"]
                .as_u64()
                .and_then(|v| u32::try_from(v).ok())
                .context("应用版本无效")?;
            let client = github::Client::connect()?;
            let mut file = tempfile::NamedTempFile::new_in(state.cache())?;
            client.download_package(id, version, file.as_file_mut())?;
            let data = args["backup"]
                .as_str()
                .map(|name| client.restore(id, name))
                .transpose()?;
            let prepared = state
                .store()?
                .prepare(file.path(), false)?
                .with_cloud_backup(id, version, data.as_deref())?;
            queue_prepared(state, prepared)
        }
        "cloud-list" => {
            let id = field(&args, "id")?;
            ensure!(state.store()?.get(id).is_some(), "应用未安装");
            Ok(json!(github::Client::connect()?.backups(id)?))
        }
        "cloud-upload" => upload_to_github(state, field(&args, "id")?),
        "cloud-restore" => {
            let id = field(&args, "id")?;
            ensure!(state.store()?.get(id).is_some(), "应用未安装");
            let bytes = github::Client::connect()?.restore(id, field(&args, "name")?)?;
            let prepared = state.store()?.prepare_user_data(id, &bytes)?;
            close_page(state, id)?;
            state.store()?.install(prepared, STORAGE)?;
            let mut result = catalog(&*state.store()?);
            result["changed"] = json!([id]);
            Ok(result)
        }
        "remove" => {
            let id = field(&args, "id")?;
            close_page(state, id)?;
            state.store()?.delete(id)?;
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

#[derive(Clone, Copy, PartialEq, Eq)]
enum LocalTransfer {
    Package,
    Data,
    Both,
}

impl LocalTransfer {
    fn file_type(self) -> (&'static str, &'static str) {
        match self {
            Self::Package => ("应用包", "destiny"),
            Self::Data => ("用户数据", "json"),
            Self::Both => ("应用包和用户数据", "destiny"),
        }
    }
}

fn local_transfer(args: &Value) -> Result<LocalTransfer> {
    match field(args, "mode")? {
        "package" => Ok(LocalTransfer::Package),
        "data" => Ok(LocalTransfer::Data),
        "both" => Ok(LocalTransfer::Both),
        _ => anyhow::bail!("无效的本地导入导出类型"),
    }
}

fn local_import(state: &State, id: &str, mode: LocalTransfer) -> Result<Value> {
    let (label, extension) = mode.file_type();
    let Some(path) = rfd::FileDialog::new()
        .set_title(format!("选择{label}并覆盖本机内容"))
        .add_filter(label, &[extension])
        .pick_file()
    else {
        return Ok(Value::Null);
    };
    let prepared = {
        let store = state.store()?;
        ensure!(store.get(id).is_some(), "应用未安装");
        if mode == LocalTransfer::Data {
            let mut payload = Vec::new();
            fs::File::open(&path)?
                .take(40 * 1024 * 1024 + 1)
                .read_to_end(&mut payload)?;
            store.prepare_user_data(id, &payload)?
        } else {
            let prepared = store.prepare(&path, false)?;
            prepared.require_local_package(id, mode == LocalTransfer::Both)?;
            prepared
        }
    };
    if mode == LocalTransfer::Data {
        close_page(state, id)?;
    }
    let changed = state.store()?.install(prepared, STORAGE)?;
    if mode != LocalTransfer::Data {
        close_page(state, id)?;
    }
    let mut result = catalog(&*state.store()?);
    result["changed"] = json!(changed);
    Ok(result)
}

fn prepare_file(state: &State, path: &Path) -> Result<Value> {
    let prepared = state.store()?.prepare(path, false)?;
    prepared.require_single_app(None)?;
    queue_prepared(state, prepared)
}

fn queue_prepared(state: &State, prepared: Prepared) -> Result<Value> {
    let token = state.next();
    lock(&state.pending)?.insert(token, prepared);
    preview(state, token)
}

fn upload_to_github(state: &State, id: &str) -> Result<Value> {
    let version = state
        .store()?
        .get(id)
        .context("应用未安装")?
        .manifest
        .version;
    let client = github::Client::connect()?;
    let exists = client.package_exists(id, version)?;
    let package = if exists {
        None
    } else {
        Some(tempfile::tempdir_in(state.cache())?)
    };
    let archive = package.as_ref().map(|dir| dir.path().join("app.destiny"));
    let records = {
        let store = state.store()?;
        ensure!(
            store
                .get(id)
                .is_some_and(|item| item.manifest.version == version),
            "应用版本已变化，请重试"
        );
        if let Some(path) = &archive {
            store.export(path, Some(id), false)?;
        }
        store.export_user_data(id)?
    };
    if let Some(path) = archive {
        ensure!(
            path.metadata()?.len() <= github::PACKAGE_MAX,
            "应用包超过 GitHub 单文件上传限制"
        );
        client.ensure_package(id, version, &fs::read(path)?)?;
    }
    let name = client.backup(id, &records)?;
    Ok(json!({"name":name}))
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
            if matches!(pane.id.as_str(), SETTINGS | GITHUB) {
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
            GITHUB => ("image/png", GITHUB_ICON.to_vec()),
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
                .disable_drag_drop_handler()
                .data_directory(state.root.join("webview"))
                .auto_resize(),
                LogicalPosition::new(0, 0),
                size,
            )?;
            Ok(())
        })
        .on_window_event(|window, event| {
            if window.label() == "dot"
                && matches!(
                    event,
                    tauri::WindowEvent::Focused(false)
                        | tauri::WindowEvent::Moved(_)
                        | tauri::WindowEvent::Resized(_)
                )
            {
                tab_overlay::hide();
            }
        })
        .invoke_handler(tauri::generate_handler![
            console,
            layout,
            read_icon,
            tab_overlay::tab_drop_hint
        ])
        .run(tauri::generate_context!());
    if let Err(error) = result {
        eprintln!("无法启动 Dot 控制台：{error}");
        rfd::MessageDialog::new()
            .set_title("无法启动 Dot 控制台")
            .set_description(error.to_string())
            .show();
    }
}
