use crate::{CHAT, FILE_EXPORT, Pane, State, files, lock};
use anyhow::{Context, Result, ensure};
use serde_json::{Value, json};
use std::{
    path::PathBuf,
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
        mpsc,
    },
    time::Duration,
};
use tauri::{
    AppHandle, Emitter, Manager, Webview, WebviewUrl, Window,
    webview::{DownloadEvent, NewWindowResponse, PageLoadEvent, WebviewBuilder},
};
use url::Url;
use webview2_com::{
    CoTaskMemPWSTR, FocusChangedEventHandler,
    Microsoft::Web::WebView2::Win32::{
        COREWEBVIEW2_HOST_RESOURCE_ACCESS_KIND_DENY, COREWEBVIEW2_PREFERRED_COLOR_SCHEME_AUTO,
        COREWEBVIEW2_PREFERRED_COLOR_SCHEME_DARK, COREWEBVIEW2_PREFERRED_COLOR_SCHEME_LIGHT,
        ICoreWebView2_3, ICoreWebView2_13,
    },
    WebMessageReceivedEventHandler,
};
use windows::core::{HSTRING, Interface, PCWSTR, PWSTR};

pub fn set_appearance(page: &Webview, mode: &str) -> Result<()> {
    let (window, scheme) = match mode {
        "light" => (
            Some(tauri::Theme::Light),
            COREWEBVIEW2_PREFERRED_COLOR_SCHEME_LIGHT,
        ),
        "dark" => (
            Some(tauri::Theme::Dark),
            COREWEBVIEW2_PREFERRED_COLOR_SCHEME_DARK,
        ),
        "system" => (None, COREWEBVIEW2_PREFERRED_COLOR_SCHEME_AUTO),
        _ => anyhow::bail!("显示模式无效"),
    };
    page.window().set_theme(window)?;
    // The console and its panes share the same WebView2 profile.
    page.with_webview(move |platform| unsafe {
        if let Ok(core) = platform.controller().CoreWebView2() {
            if let Ok(version) = core.cast::<ICoreWebView2_13>() {
                if let Ok(profile) = version.Profile() {
                    let _ = profile.SetPreferredColorScheme(scheme);
                }
            }
        }
    })?;
    Ok(())
}

pub fn create(window: &Window, state: &State, pane: &Pane) -> Result<Webview> {
    let id = pane.id.clone();
    let (url, directory) = if id == CHAT {
        (Url::parse("https://chatgpt.com/")?, None)
    } else {
        let store = state.store()?;
        let app = store.get(&id).context("应用未安装")?;
        if let Some(url) = &app.manifest.url {
            (dot_core::website(url)?, None)
        } else {
            let mut entry = Url::parse(&dot_core::app_origin(&id))?;
            entry
                .path_segments_mut()
                .map_err(|_| anyhow::anyhow!("应用地址无效"))?
                .clear()
                .extend(app.manifest.entry.split('/'));
            let root = store.directory(app);
            let url = pane
                .route
                .as_deref()
                .and_then(|route| Url::parse(route).ok())
                .filter(|route| route.origin() == entry.origin() && valid_route(route, &root))
                .unwrap_or(entry);
            (url, Some(root))
        }
    };
    let label = format!("page-{}", state.next());
    let origin = dot_core::app_origin(&id);
    let mut builder = WebviewBuilder::new(&label, WebviewUrl::External(Url::parse("about:blank")?))
        .data_directory(state.root.join("webview"))
        .on_navigation({
            let origin = origin.clone();
            let local = directory.is_some();
            move |url| allowed(url, local.then_some(origin.as_str()))
        })
        .on_new_window(|url, _features| {
            if matches!(url.scheme(), "http" | "https")
                && url
                    .host_str()
                    .is_some_and(|host| !host.ends_with(".invalid"))
            {
                NewWindowResponse::Allow
            } else {
                NewWindowResponse::Deny
            }
        })
        .on_download(download_handler(state.clone()));
    let generation = Arc::new(AtomicU64::new(0));
    if directory.is_some() {
        let preload = include_str!("sdk.js").replace("__DOT_ORIGIN__", &origin);
        let script = format!(
            "{preload}\nif (window.top === window && location.origin === {origin_json}) {{\n{FILE_EXPORT}\n}}",
            origin_json = serde_json::to_string(&origin)?
        );
        builder = builder.initialization_script(script).on_page_load({
            let generation = generation.clone();
            let state = state.clone();
            move |view, payload| {
                if payload.event() == PageLoadEvent::Started {
                    generation.fetch_add(1, Ordering::Relaxed);
                    release_transfer(&state, view.label());
                }
                if payload.event() == PageLoadEvent::Finished {
                    let _ = view.app_handle().emit("dot-route", ());
                }
            }
        });
    }
    let bounds = pane.bounds();
    let page = window.add_child(builder, bounds.position, bounds.size)?;
    let focus_app = page.app_handle().clone();
    let focus_id = id.clone();
    page.with_webview(move |platform| {
        let mut token = 0;
        let handler = FocusChangedEventHandler::create(Box::new(move |_, _| {
            let _ = focus_app.emit("dot-focus", &focus_id);
            Ok(())
        }));
        unsafe {
            let _ = platform.controller().add_GotFocus(&handler, &mut token);
        }
    })?;
    if let Some(directory) = directory {
        if let Err(error) = configure(&page, state, &id, &origin, directory, generation) {
            let _ = page.close();
            return Err(error);
        }
    }
    page.navigate(url)?;
    Ok(page)
}

fn valid_route(url: &Url, root: &std::path::Path) -> bool {
    let Some(segments) = url.path_segments() else {
        return false;
    };
    let mut path = root.to_owned();
    for segment in segments {
        if segment.is_empty() || matches!(segment, "." | "..") || segment.contains(['%', '\\', ':'])
        {
            return false;
        }
        path.push(segment);
    }
    path.is_file()
}

fn allowed(url: &Url, local: Option<&str>) -> bool {
    if url.as_str() == "about:blank" {
        return true;
    }
    if local.is_some_and(|origin| url.origin().ascii_serialization() == origin) {
        return true;
    }
    dot_core::website(url.as_str()).is_ok()
}

fn configure(
    page: &Webview,
    state: &State,
    id: &str,
    origin: &str,
    directory: PathBuf,
    generation: Arc<AtomicU64>,
) -> Result<()> {
    let (sender, receiver) = mpsc::sync_channel(1);
    let page_for_reply = page.clone();
    let id = id.to_owned();
    let state = state.clone();
    let origin = origin.to_owned();
    let host = Url::parse(&origin)?
        .host_str()
        .context("应用来源无效")?
        .to_owned();
    page.with_webview(move |platform| {
        let setup = (|| -> Result<()> {
            // The controller and WebView2 event handler are both invoked on its STA.
            let core = unsafe { platform.controller().CoreWebView2()? };
            let mapping: ICoreWebView2_3 = core.cast()?;
            let host = HSTRING::from(host.as_str());
            let path = HSTRING::from(directory.as_os_str());
            unsafe {
                mapping.SetVirtualHostNameToFolderMapping(
                    PCWSTR(host.as_ptr()),
                    PCWSTR(path.as_ptr()),
                    COREWEBVIEW2_HOST_RESOURCE_ACCESS_KIND_DENY,
                )?;
            }
            let mut token = 0;
            let handler = WebMessageReceivedEventHandler::create(Box::new(move |_, args| {
                let Some(args) = args else { return Ok(()) };
                let mut source = PWSTR::null();
                let mut raw = PWSTR::null();
                unsafe {
                    if args.Source(&mut source).is_err() {
                        return Ok(());
                    }
                    let source = CoTaskMemPWSTR::from(source).to_string();
                    if Url::parse(&source)
                        .ok()
                        .is_none_or(|url| url.origin().ascii_serialization() != origin)
                    {
                        return Ok(());
                    }
                    if args.TryGetWebMessageAsString(&mut raw).is_err() {
                        return Ok(());
                    }
                }
                let raw = CoTaskMemPWSTR::from(raw).to_string();
                if raw.len() > 4 * 1024 * 1024 + 2048 {
                    return Ok(());
                }
                let Ok(value) = serde_json::from_str::<Value>(&raw) else {
                    return Ok(());
                };
                let Some(channel @ ("storage" | "files")) = value["dotSdk"].as_str() else {
                    return Ok(());
                };
                let Some(sequence) = value["request"]["id"].as_u64() else {
                    return Ok(());
                };
                let request = value["request"].clone();
                let channel = channel.to_owned();
                let state = state.clone();
                let id = id.clone();
                let page = page_for_reply.clone();
                let owner = page.label().to_owned();
                let generation = generation.clone();
                let document = generation.load(Ordering::Relaxed);
                tauri::async_runtime::spawn_blocking(move || {
                    if generation.load(Ordering::Relaxed) != document {
                        return;
                    }
                    let result = if channel == "storage" {
                        state
                            .store()
                            .and_then(|mut store| store.storage(&id, &request))
                            .map(|value| json!({"ok":true,"value":value}))
                    } else {
                        transfer(&state, &owner, &request, &page)
                    };
                    let mut reply = result.unwrap_or_else(
                        |error| json!({"ok":false,"status":"failed","error":format!("{error:#}")}),
                    );
                    reply["id"] = json!(sequence);
                    let message = json!({"dotSdk":channel,"reply":reply}).to_string();
                    let _ = page.with_webview(move |platform| {
                        if generation.load(Ordering::Relaxed) == document {
                            let message = HSTRING::from(message.as_str());
                            unsafe {
                                if let Ok(core) = platform.controller().CoreWebView2() {
                                    let _ = core.PostWebMessageAsJson(PCWSTR(message.as_ptr()));
                                }
                            }
                        }
                    });
                });
                Ok(())
            }));
            unsafe {
                core.add_WebMessageReceived(&handler, &mut token)?;
            }
            Ok(())
        })();
        let _ = sender.send(setup);
    })?;
    receiver
        .recv_timeout(Duration::from_secs(10))
        .context("WebView2 初始化超时")?
}

pub fn release_transfer(state: &State, owner: &str) {
    if let Ok(mut current) = state.files.lock() {
        if current.as_ref().is_some_and(|file| file.owner == owner) {
            *current = None;
            state.file_work.store(false, Ordering::Release);
        }
    }
}

fn transfer(state: &State, owner: &str, request: &Value, page: &Webview) -> Result<Value> {
    let method = request["method"].as_str().context("导出请求无效")?;
    match method {
        "reportFailure" => {
            let error: String = request["error"]
                .as_str()
                .unwrap_or_default()
                .chars()
                .take(240)
                .collect();
            let _ = page.app_handle().emit("dot-message", error);
            Ok(json!({"status":"ready"}))
        }
        "begin" => {
            let mut current = lock(&state.files)?;
            ensure!(
                !state.file_work.swap(true, Ordering::AcqRel),
                "当前有文件操作正在进行"
            );
            match files::Transfer::begin(&state.cache(), owner.to_owned(), request) {
                Ok((file, reply)) => {
                    *current = Some(file);
                    Ok(reply)
                }
                Err(error) => {
                    state.file_work.store(false, Ordering::Release);
                    Err(error)
                }
            }
        }
        "chunk" | "abort" | "finish" => {
            let mut current = lock(&state.files)?;
            let file = current.as_mut().context("没有进行中的文件导出")?;
            file.verify(owner, request)?;
            if method == "chunk" {
                return file.chunk(request);
            }
            let file = current.take().context("文件未暂存")?;
            drop(current);
            let result = if method == "abort" {
                Ok(json!({"status":"cancelled"}))
            } else {
                file.finish()
            };
            state.file_work.store(false, Ordering::Release);
            result
        }
        _ => anyhow::bail!("未知文件操作"),
    }
}

fn download_handler(
    state: State,
) -> impl Fn(Webview, DownloadEvent<'_>) -> bool + Send + Sync + 'static {
    struct Staging(State, Mutex<Option<tempfile::TempDir>>);
    impl Drop for Staging {
        fn drop(&mut self) {
            if self.1.get_mut().is_ok_and(|pending| pending.is_some()) {
                self.0.file_work.store(false, Ordering::Release);
            }
        }
    }
    let staging = Staging(state.clone(), Mutex::new(None));
    move |view, event| {
        let app = view.app_handle().clone();
        match event {
            DownloadEvent::Requested { destination, .. } => {
                if state.file_work.swap(true, Ordering::AcqRel) {
                    let _ = app.emit("dot-message", "当前有文件操作正在进行");
                    return false;
                }
                let work = tempfile::Builder::new()
                    .prefix("download-")
                    .tempdir_in(state.cache());
                match (work, staging.1.lock()) {
                    (Ok(work), Ok(mut pending)) => {
                        let name = destination
                            .file_name()
                            .unwrap_or_default()
                            .to_string_lossy();
                        *destination = work.path().join(files::safe_name(&name));
                        *pending = Some(work);
                    }
                    _ => {
                        state.file_work.store(false, Ordering::Release);
                        let _ = app.emit("dot-message", "无法暂存下载");
                        return false;
                    }
                }
            }
            DownloadEvent::Finished { path, success, .. } => {
                let Some(work) = staging.1.lock().ok().and_then(|mut pending| pending.take())
                else {
                    return true;
                };
                let state = state.clone();
                tauri::async_runtime::spawn_blocking(move || {
                    let result = (|| -> Result<()> {
                        let path = path
                            .filter(|path| success && path.parent() == Some(work.path()))
                            .context("下载未完成")?;
                        finish_download(&app, &state, &path)
                    })();
                    state.file_work.store(false, Ordering::Release);
                    if let Err(error) = result {
                        let _ = app.emit("dot-message", format!("{error:#}"));
                    }
                });
            }
            _ => {}
        }
        true
    }
}

fn finish_download(app: &AppHandle, state: &State, path: &std::path::Path) -> Result<()> {
    ensure!(path.metadata()?.len() <= files::MAX_FILE, "文件超过 2 GiB");
    let prepared = state.store()?.probe_download(path)?;
    if let Some(prepared) = prepared {
        let token = state.next();
        lock(&state.pending)?.insert(token, prepared);
        lock(&state.ready)?.push_back(token);
        app.emit("dot-download", ())?;
    } else {
        let name = path
            .file_name()
            .context("下载文件名无效")?
            .to_string_lossy();
        let saved = files::save(path, &name, None)?;
        app.emit(
            "dot-message",
            format!(
                "已保存 {}",
                saved.file_name().unwrap_or_default().to_string_lossy()
            ),
        )?;
    }
    Ok(())
}
