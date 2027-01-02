const $ = id => document.getElementById(id);
const invoke = (action, args = {}) => window.__TAURI__.core.invoke("console", {action, args});
const settingsId = "dot.builtin.settings";
const githubId = "dot.builtin.github";
const categories = [["", "全部"], ["package", "网页应用"], ["link", "网页链接"], ["pwa", "PWA"], ["builtIn", "内置应用"]];
const prefs = {order: [], tabs: [], routes: {}, left: null, right: null, focused: "left",
  home: true, ratio: .5, restoreTabs: true, theme: "system", palette: "violet"};
let catalog = [], version = "", webviewVersion = "", filter = "", busy = false, pendingEvents = true;
let layoutTask, layoutDirty = false, layoutPaused = false, saveTimer, noticeTimer;
let appliedMode;
let resolveDialog;
const icons = new Map();

function element(tag, text, className) {
  const item = document.createElement(tag);
  if (text != null) item.textContent = text;
  if (className) item.className = className;
  return item;
}

function button(label, run, className) {
  const item = element("button", label, className);
  item.type = "button";
  item.addEventListener("click", run);
  return item;
}

function tell(text) {
  const status = $("notice");
  status.textContent = text;
  status.title = text;
  clearTimeout(noticeTimer);
  noticeTimer = setTimeout(() => { status.textContent = ""; }, 8500);
}

function savePrefs() {
  clearTimeout(saveTimer);
  saveTimer = setTimeout(() => { invoke("preferences", prefs).catch(tell); }, 230);
}

function displayTheme() {
  document.documentElement.dataset.theme = prefs.theme;
  document.documentElement.dataset.palette = prefs.palette;
  if (appliedMode !== prefs.theme) {
    appliedMode = prefs.theme;
    invoke("appearance", {mode: prefs.theme}).catch(tell);
  }
  document.querySelectorAll(".setting-options button").forEach(button => {
    button.setAttribute("aria-pressed", String(prefs[button.dataset.key] === button.dataset.value));
  });
}

function receive(model) {
  catalog = model.apps;
  version = model.version;
  webviewVersion = model.webview;
  const ids = new Set(catalog.map(app => app.id));
  prefs.tabs = prefs.tabs.filter(id => ids.has(id));
  if (!ids.has(prefs.left)) prefs.left = ids.has(prefs.right) ? prefs.right : prefs.tabs[0] ?? null;
  if (!ids.has(prefs.right) || prefs.left === prefs.right) prefs.right = null;
  if (!prefs.right) prefs.focused = "left";
  if (!prefs.left) prefs.home = true;
  for (const id of model.changed ?? []) {
    icons.delete(id);
    delete prefs.routes[id];
  }
  apply();
}

function icon(id) {
  const image = document.createElement("img");
  image.alt = "";
  image.draggable = false;
  if (id === githubId) image.classList.add("github-integration-icon");
  if (!icons.has(id)) {
    icons.set(id, window.__TAURI__.core.invoke("read_icon", {id}).catch(() => icons.delete(id)));
  }
  icons.get(id)?.then(source => { if (typeof source === "string") image.src = source; });
  return image;
}

function sortedApps() {
  const rank = new Map(prefs.order.map((id, index) => [id, index]));
  return [...catalog].sort((a, b) => (rank.get(a.id) ?? 1e9) - (rank.get(b.id) ?? 1e9));
}

function drag(element, id, type, reorder) {
  element.draggable = true;
  element.addEventListener("dragstart", event => {
    event.dataTransfer.setData(type, id);
    event.dataTransfer.effectAllowed = "move";
  });
  element.addEventListener("dragover", event => {
    if (event.dataTransfer.types.includes(type)) {
      event.preventDefault();
      event.dataTransfer.dropEffect = "move";
      element.dataset.sortTarget = "true";
    }
  });
  element.addEventListener("dragleave", event => {
    if (!element.contains(event.relatedTarget)) delete element.dataset.sortTarget;
  });
  element.addEventListener("dragend", () => {
    for (const hovered of document.querySelectorAll("[data-sort-target]")) delete hovered.dataset.sortTarget;
  });
  element.addEventListener("drop", event => {
    delete element.dataset.sortTarget;
    const moving = event.dataTransfer.getData(type);
    if (!moving || moving === id) return;
    event.preventDefault();
    reorder(moving, id);
    apply();
  });
}

function move(items, from, to) {
  if (!items.includes(from) || !items.includes(to)) return items;
  const next = items.filter(id => id !== from);
  next.splice(items.indexOf(to), 0, from);
  return next;
}

function drawLibrary() {
  const controls = categories.map(([key, label]) => {
    const item = button(label, () => { filter = key; drawLibrary(); });
    item.setAttribute("aria-pressed", String(key === filter));
    return item;
  });
  $("filters").replaceChildren(...controls);
  const query = $("search").value.trim().normalize("NFKC").toLowerCase();
  const sorted = sortedApps();
  const shown = sorted.filter(item => (!filter || item.kind === filter) &&
    [item.name, item.url ?? ""].some(value => value.normalize("NFKC").toLowerCase().includes(query)));
  $("count").textContent = `${shown.length} 个`;
  $("empty").hidden = shown.length !== 0;
  $("cards").replaceChildren(...shown.map(app => {
    const card = element("article", null, "card");
    card.dataset.running = String(prefs.tabs.includes(app.id));
    const launch = button(app.name, () => open(app.id), "launch");
    launch.prepend(icon(app.id));
    const actions = element("div", null, "card-actions");
    for (const [glyph, label, handler] of [
      ["ⓘ", "详情", appInfo], ["⚙︎", "管理", manageApp], ["🗑︎", "删除", deleteApp]
    ]) {
      const control = button(glyph, () => operation(() => handler(app)), label === "删除" ? "quiet danger" : "quiet");
      control.setAttribute("aria-label", `${app.name} ${label}`);
      control.title = label;
      control.disabled = app.kind === "builtIn" && label !== "详情";
      actions.append(control);
    }
    card.append(launch, actions);
    drag(card, app.id, "application/x-dot-app", (from, to) => {
      prefs.order = move(sorted.map(item => item.id), from, to);
    });
    return card;
  }));
}

function open(id) {
  if (busy) return;
  if (!prefs.tabs.includes(id)) prefs.tabs.push(id);
  if (id === prefs.left) prefs.focused = "left";
  else if (id === prefs.right) prefs.focused = "right";
  else if (prefs.focused === "right") prefs.right = id;
  else prefs.left = id;
  prefs.home = false;
  apply();
}

function activeId() { return prefs.focused === "right" ? prefs.right : prefs.left; }

function drawTabs() {
  const apps = new Map(catalog.map(app => [app.id, app]));
  $("tabs").replaceChildren(...prefs.tabs.map(id => {
    const app = apps.get(id);
    if (!app) return element("span");
    const tab = element("div", null, "tab");
    tab.dataset.id = id;
    tab.dataset.selected = String(!prefs.home && activeId() === id);
    const prefix = prefs.right && id === prefs.left ? "左 · " : id === prefs.right ? "右 · " : "";
    const close = button("×", () => operation(async () => {
      await invoke("close", {id});
      const index = prefs.tabs.indexOf(id);
      prefs.tabs = prefs.tabs.filter(tab => tab !== id);
      delete prefs.routes[id];
      if (prefs.left === id) {
        prefs.left = prefs.right ?? prefs.tabs[index] ?? prefs.tabs.at(-1) ?? null;
        prefs.right = null;
      } else if (prefs.right === id) prefs.right = null;
      if (!prefs.right) prefs.focused = "left";
      if (!prefs.left) prefs.home = true;
      apply();
    }), "quiet close-tab");
    close.setAttribute("aria-label", `关闭 ${app.name}`);
    tab.append(icon(id), button(prefix + app.name, () => open(id), "title"), close);
    tab.addEventListener("pointerdown", event => beginTabDrag(event, id));
    return tab;
  }));
}

function showSettings(pane) {
  const area = element("div", null, "settings");
  area.append(element("h2", "设置"), element("p", `Dot 控制台 v${version} · Windows`));
  if (webviewVersion) area.append(element("p", `系统 WebView2 ${webviewVersion}`));
  const labels = [["theme", "显示模式", [["system","跟随系统"],["light","浅色"],["dark","深色"]]],
    ["palette", "主题配色", [["violet","紫罗兰"],["blue","湖蓝"],["green","青绿"],["rose","玫瑰"]]]];
  for (const [key, label, options] of labels) {
    const line = element("fieldset", null, "setting-options");
    const choices = element("div");
    line.append(element("legend", label), choices);
    for (const [value, text] of options) {
      const option = button(text, () => { prefs[key] = value; displayTheme(); savePrefs(); });
      option.dataset.key = key;
      option.dataset.value = value;
      option.setAttribute("aria-pressed", String(prefs[key] === value));
      choices.append(option);
    }
    area.append(line);
  }
  const line = element("label", "启动时恢复上次标签页");
  const toggle = element("input");
  toggle.type = "checkbox";
  toggle.checked = prefs.restoreTabs;
  toggle.addEventListener("change", () => { prefs.restoreTabs = toggle.checked; savePrefs(); });
  line.append(toggle);
  area.append(line);
  pane.replaceChildren(area);
}

let githubCatalog;
function showGithub(pane, reload = false) {
  if (!reload && pane.firstElementChild?.classList.contains("github-browser")) return;
  const area = element("section", null, "settings github-browser");
  const controls = element("div", null, "tools");
  const status = element("p", "正在读取仓库…", "muted");
  status.setAttribute("role", "status");
  const list = element("div", null, "dialog-list");
  controls.append(button("配置私有仓库", () => operation(configureGitHub)),
    button("刷新", () => refreshGithub()));
  area.append(element("h2", "GitHub"), controls, status, list);
  pane.replaceChildren(area);
  githubCatalog ??= (async () => {
    const configuration = await invoke("cloud-settings");
    const ids = configuration.configured ? await invoke("cloud-apps") : [];
    return {configuration, ids};
  })();
  githubCatalog.then(({configuration, ids}) => {
    if (!area.isConnected) return;
    status.textContent = !configuration.configured ? "配置私有仓库后可浏览云端应用和备份。"
      : configuration.repository + (ids.length ? "" : " · 暂无应用记录");
    list.replaceChildren(...ids.map(id => button(id, () => operation(() => browseGithubApp(id)), "backup-row")));
  }, error => { status.textContent = String(error); });
}

function refreshGithub() {
  githubCatalog = null;
  for (const side of ["left", "right"]) if (prefs[side] === githubId && !prefs.home) showGithub($(side), true);
}

async function browseGithubApp(id) {
  tell("正在读取云端应用…");
  const {versions, backups} = await invoke("cloud-app", {id});
  tell("");
  const installed = catalog.find(app => app.id === id)?.version;
  const version = element("select");
  for (const number of versions) {
    const option = element("option", "v" + number + (installed === number ? "（本机已安装）" : ""));
    option.value = number;
    option.disabled = number < installed;
    version.append(option);
  }
  const backup = element("select");
  const empty = element("option", "不携带用户数据");
  empty.value = "";
  backup.append(empty);
  for (const row of backups) {
    const option = element("option", cloudBackupDate(row.timestamp));
    option.value = row.name;
    backup.append(option);
  }
  const preview = element("textarea", null, "github-data-preview");
  preview.readOnly = true;
  preview.hidden = true;
  preview.setAttribute("aria-label", "用户数据 JSON");
  const previewButton = button("查看所选备份", async () => {
    const requested = backup.value;
    if (!requested) return;
    preview.hidden = false;
    preview.value = "正在读取…";
    try {
      const data = await invoke("cloud-preview-data", {id, name:requested});
      if (backup.value === requested) preview.value = JSON.stringify(data, null, 2);
    } catch (error) { if (backup.value === requested) preview.value = String(error); }
  });
  previewButton.disabled = true;
  backup.onchange = () => { previewButton.disabled = !backup.value; preview.hidden = true; preview.value = ""; };
  const form = element("div", null, "cloud-form");
  if (versions.length) {
    const label = element("label", "应用包版本");
    label.append(version);
    form.append(label);
  }
  const label = element("label", "用户数据备份（最近 10 条）");
  label.append(backup);
  form.append(label, previewButton, preview);
  const actions = [["关闭", null]];
  if (versions.some(number => installed == null || number >= installed)) {
    actions.push(["下载并导入", () => ({version:Number(version.value), backup:backup.value || null}), "primary"]);
  } else {
    form.prepend(element("p", versions.length ? "云端应用包版本低于本机。" : "云端暂无应用包。", "muted"));
  }
  const choice = await dialog(id, [form], actions);
  if (choice) {
    tell("正在下载应用包…");
    await acceptImport(await invoke("cloud-download", {id, ...choice}));
  }
}

function apply() {
  drawTabs();
  if (prefs.home) drawLibrary();
  $("library").hidden = !prefs.home;
  $("work").hidden = prefs.home;
  $("reload").disabled = prefs.home || [settingsId, githubId].includes(activeId());
  const split = Boolean(prefs.right);
  $("right").hidden = !split;
  $("divider").hidden = !split;
  applyPaneWidths();
  for (const side of ["left", "right"]) {
    if (prefs[side] === settingsId) showSettings($(side));
    else if (prefs[side] === githubId) showGithub($(side));
    else $(side).replaceChildren();
  }
  savePrefs();
  requestLayout();
}

function applyPaneWidths() {
  $("work").style.gridTemplateColumns = prefs.right
    ? `minmax(0, ${prefs.ratio}fr) 12px minmax(0, ${1-prefs.ratio}fr)`
    : "minmax(0, 1fr)";
}

function pane(side) {
  const id = prefs[side];
  if (!id || id === settingsId || id === githubId || $(side).hidden) return null;
  const {x,y,width,height} = $(side).getBoundingClientRect();
  return {id,x,y,width,height,route:prefs.routes[id] ?? null};
}

function syncLayout() {
  layoutDirty = true;
  if (layoutTask) return layoutTask;
  layoutTask = (async () => {
    while (layoutDirty) {
      layoutDirty = false;
      const panes = (prefs.home || layoutPaused || $("dialog").open) ? [] :
        [pane("left"), pane("right")].filter(item => item?.width > 0 && item?.height > 0);
      const routes = await window.__TAURI__.core.invoke("layout", {panes});
      if (Object.entries(routes).some(([id, route]) => prefs.routes[id] !== route)) {
        Object.assign(prefs.routes, routes);
        savePrefs();
      }
    }
  })().finally(() => { layoutTask = null; });
  return layoutTask;
}

let frame;
function requestLayout() {
  cancelAnimationFrame(frame);
  frame = requestAnimationFrame(() => syncLayout().catch(tell));
}

async function dialog(title, contents, actions, wide = false) {
  layoutPaused = true;
  await syncLayout();
  $("dialog-title").textContent = title;
  $("dialog").classList.toggle("wide", wide);
  $("dialog-body").replaceChildren(...contents);
  return new Promise(resolve => {
    resolveDialog = value => {
      resolveDialog = null;
      $("dialog").close();
      layoutPaused = false;
      requestLayout();
      resolve(value);
    };
    $("dialog-actions").replaceChildren(...actions.map(([label, value, style]) =>
      button(label, () => resolveDialog?.(typeof value === "function" ? value() : value), style)));
    $("dialog").showModal();
  });
}

async function operation(task) {
  if (busy) return;
  busy = true;
  try { await task(); }
  catch (error) { await dialog("无法完成操作", [element("p", String(error), "error")], [["关闭", null, "primary"]]); }
  finally { busy = false; drain(); }
}

function details(rows) {
  const list = element("dl");
  for (const [key, value] of rows) {
    if (value != null) list.append(element("dt", key), element("dd", String(value)));
  }
  return list;
}

async function appInfo(app) {
  await dialog(app.name, [details([
    ["应用 ID", app.id], ["版本", app.version], ["网页链接", app.url], ["入口", app.url ? null : app.entry],
    ["清单版本", app.manifestVersion], ["PWA 标识", app.pwaId], ["作用域", app.pwaScope],
    ["图标", app.icon], ["实现方式", app.implementation]
  ])], []);
}

async function deleteApp(app) {
  if (!await dialog(`删除「${app.name}」`,
    [element("p", "将删除这台设备上的应用包和用户数据。GitHub 云端备份会保留。")],
    [["取消", false], ["确认删除", true, "danger"]])) return;
  icons.delete(app.id);
  delete prefs.routes[app.id];
  receive(await invoke("remove", {id:app.id}));
  tell(`已删除 ${app.name}`);
}

async function configureGitHub() {
  const current = await invoke("cloud-settings");
  const repo = element("input");
  repo.value = current.repository ?? "";
  repo.placeholder = "owner/private-repo";
  repo.autocapitalize = "off";
  repo.spellcheck = false;
  const token = element("input");
  token.type = "password";
  token.autocomplete = "off";
  token.placeholder = current.configured ? "留空保留已有令牌" : "github_pat_…";
  const form = element("div", null, "cloud-form");
  for (const [title, input] of [["私有仓库（所有者/仓库名）",repo],["Fine-grained personal access token",token]]) {
    const label = element("label", title);
    label.append(input);
    form.append(label);
  }
  const proceed = [["取消", null]];
  if (current.configured) proceed.push(["清除配置", "disconnect", "danger"]);
  proceed.push(["验证并保存", () => ({repository:repo.value, token:token.value}), "primary"]);
  const choice = await dialog("GitHub 云备份设置", [
    form, element("p","浏览和下载需要 Contents 读取权限，上传云备份需要 Contents 读写权限。", "muted")
  ], proceed);
  token.value = "";
  if (choice === "disconnect") {
    if (await dialog("清除本机 GitHub 配置", [element("p","云端已有备份会保留。")],
      [["取消",false],["清除",true,"danger"]])) {
      await invoke("cloud-disconnect");
      tell("已清除本机 GitHub 凭据");
      refreshGithub();
    }
  } else if (choice) {
    await invoke("cloud-configure", choice);
    tell("GitHub 私有仓库已验证并保存");
    refreshGithub();
  }
}

function cloudBackupDate(timestamp) {
  return new Intl.DateTimeFormat(undefined, {dateStyle:"medium",timeStyle:"medium"}).format(timestamp);
}

async function manageApp(app) {
  const id = app.id;
  const configuration = await invoke("cloud-settings");
  const sections = element("div", null, "management");
  const controls = element("div", null, "manage-controls");
  const local = element("section");
  local.append(element("h3", "本地"),
    element("p", "导入会覆盖该行所列的本机内容。请选择属于当前应用的文件。", "muted"));
  const transfers = [
    ["package", "应用包", ".destiny"],
    ["data", "用户数据", ".json"],
    ["both", "应用包＋用户数据", ".destiny"]
  ];
  for (const [mode,label,extension] of transfers) {
    const row = element("div", null, "local-transfer");
    const name = element("div", label);
    name.append(element("small", extension, "muted"));
    row.append(name, ...["导入","导出"].map(action => {
      const item = button(action, () => resolveDialog?.({mode, action}));
      item.setAttribute("aria-label", action + label);
      return item;
    }));
    local.append(row);
  }
  if (app.kind === "link") local.append(button("修改名称", () => resolveDialog?.("rename")));
  const cloud = element("section");
  cloud.append(element("h3", "GitHub 云端"));
  const backups = element("section", null, "cloud-backups");
  backups.append(element("h3", "选择云端备份恢复"));
  const status = element("p", "", "muted");
  status.setAttribute("role","status");
  const list = element("div", null, "dialog-list");
  backups.append(status,list);
  if (configuration.configured) {
    cloud.append(element("p", configuration.repository, "muted"),
      button("备份当前数据", () => resolveDialog?.("cloud-upload"), "primary"));
    const refresh = button("刷新备份", () => refreshBackups());
    async function refreshBackups() {
      status.className = "muted";
      status.textContent = "正在读取最近备份…";
      refresh.disabled = true;
      try {
        const rows = await invoke("cloud-list", {id});
        list.replaceChildren(...rows.map(row => button(cloudBackupDate(row.timestamp),
          () => resolveDialog?.({backup:row}), "backup-row")));
        status.textContent = rows.length ? `最近 ${rows.length} 条` : "这个应用还没有云备份";
      } catch (error) {
        list.replaceChildren();
        status.className = "error";
        status.textContent = String(error);
      } finally { refresh.disabled = false; }
    }
    cloud.append(refresh);
    refreshBackups();
  } else {
    status.textContent = "在内置「GitHub」配置私有仓库后即可使用。";
    cloud.append(button("打开 GitHub", () => resolveDialog?.("settings")));
  }
  controls.append(local, cloud);
  sections.append(controls,backups);
  const choice = await dialog(`管理「${app.name}」`, [sections], [], true);
  if (choice === "settings") { busy = false; open(githubId); return; }
  if (choice?.action === "导入") {
    const result = await invoke("local-import", {id, mode:choice.mode});
    if (result) { receive(result); tell("已导入并更新「" + app.name + "」"); }
  } else if (choice?.action === "导出") {
    await exportFile({id, mode:choice.mode});
  } else if (choice === "rename") {
    const input = element("input"); input.value = app.name; input.setAttribute("aria-label", "应用名称");
    const name = await dialog("修改网页链接名称", [input], [["取消", null], ["保存", () => input.value, "primary"]]);
    if (name !== null) receive(await invoke("rename", {id,name}));
  } else if (choice === "cloud-upload" && await dialog("备份当前用户数据", [
    element("p", `将「${app.name}」的当前数据备份到 ${configuration.repository}。仓库缺少 v${app.version} 的应用包时，也会上传该版本的 .destiny。`)
  ], [["取消", false], ["备份", true, "primary"]])) {
    tell("正在上传 GitHub 云备份…");
    await invoke("cloud-upload", {id});
    tell("已备份到 GitHub");
    await manageApp(app);
  } else if (choice?.backup && await dialog("覆盖本机用户数据", [
    element("p", `将「${app.name}」在 ${cloudBackupDate(choice.backup.timestamp)} 的云端数据覆盖到本机。应用版本保持不变。`)
  ], [["取消",false],["确认覆盖",true,"danger"]])) {
    tell("正在从 GitHub 恢复…");
    receive(await invoke("cloud-restore", {id, name:choice.backup.name}));
    tell("已恢复云端数据");
  }
}

async function exportFile(args) {
  const path = await invoke("export", args);
  if (path) tell(`已导出 ${path.split(/[\\/]/).at(-1)}`);
}

async function acceptImport(item) {
  if (!item) return;
  const {token, preview} = item;
  const old = preview.apps.find(app => (preview.versions[app.id] ?? 0) > app.version);
  const label = preview.restore ? "恢复单应用备份" : preview.versions[preview.apps[0]?.id] === preview.apps[0]?.version
    ? "覆盖网页应用" : preview.versions[preview.apps[0]?.id] ? "更新网页应用" : "安装网页应用";
  const entries = preview.apps.map(app => [app.name, `${preview.versions[app.id] ? preview.versions[app.id] + " → " : ""}${app.version} · ${app.id}`]);
  if (preview.restore) entries.push(["数据记录", `${preview.records} 个应用`]);
  const accepted = await dialog(old ? "无法导入低版本" : `确认${label}`, [details(entries)],
    old ? [["关闭", false]] : [["取消", false], [label, true, "primary"]]);
  if (!accepted) { await invoke("cancel", {token}); return; }
  receive(await invoke("install", {token}));
  tell(`已${label}`);
}

async function addWebsite() {
  const input = element("input");
  input.type = "url"; input.placeholder = "https://example.com/"; input.setAttribute("aria-label", "网页链接");
  const url = await dialog("导入网页", [input], [["取消", null], ["检测网页", () => input.value, "primary"]]);
  if (!url) return;
  tell("正在检测网页…");
  const result = await invoke("probe", {url});
  const actions = [["取消", null], ["作为网页链接", "link", result.pwa ? "" : "primary"]];
  if (result.pwa) actions.push(["添加为 PWA", "pwa", "primary"]);
  const selected = await dialog(result.link.name, [details([["网页链接", result.link.url],
    ["PWA 启动地址", result.pwa?.url]])], actions);
  if (selected) receive(await invoke("link", {
    site: result[selected],
    icon: (selected === "pwa" ? result.pwa_icon ?? result.icon : result.icon) ?? ""
  }));
}

function dropPlan(id, x) {
  if (prefs.home || !prefs.left) return {side:"left", label:"打开标签页"};
  if (!prefs.right) return id === prefs.left ? null : {side:"right", label:"在右栏打开"};
  const split = $("divider").getBoundingClientRect();
  const side = x < split.left + split.width / 2 ? "left" : "right";
  if (prefs[side] === id) return null;
  const swap = id === prefs.left || id === prefs.right;
  return {side, swap, label: swap ? "交换左右栏" : (side === "left" ? "替换左栏" : "替换右栏")};
}

let dropHintUpdate = Promise.resolve();
let dropHintRevision = 0;
function showDropHint(plan) {
  let hint = null;
  if (plan) {
    const selected = prefs.home ? $("library") : prefs.right ? $(plan.side) : $("work");
    let {x,y,width,height} = selected.getBoundingClientRect();
    if (!prefs.home && !prefs.right) {
      width /= 2;
      x += width;
    }
    hint = {x,y,width,height,label:plan.label};
  }
  const revision = ++dropHintRevision;
  dropHintUpdate = dropHintUpdate.then(() => {
    if (revision === dropHintRevision) return window.__TAURI__.core.invoke("tab_drop_hint", {hint});
  }).catch(tell);
}

function dropTab(id, plan) {
  if (!plan || !prefs.tabs.includes(id)) return;
  if (prefs.home || !prefs.left) { prefs.right = null; prefs.left = id; }
  else if (plan.swap) [prefs.left, prefs.right] = [prefs.right, prefs.left];
  else prefs[plan.side] = id;
  prefs.focused = plan.side;
  prefs.home = false;
  apply();
}

let suppressTabClick = false;
$("tabs").addEventListener("click", event => {
  if (!suppressTabClick) return;
  suppressTabClick = false;
  event.preventDefault();
  event.stopImmediatePropagation();
}, true);

function beginTabDrag(event, id) {
  if (busy || !event.isPrimary || event.button !== 0 || event.target.closest(".close-tab")) return;
  const source = event.target.closest("button") ?? event.currentTarget;
  const card = event.currentTarget;
  const bounds = card.getBoundingClientRect();
  const handlers = new AbortController();
  const {pointerId, clientX:startX, clientY:startY} = event;
  let ghost = null, hint = null, sortTarget = null;
  source.setPointerCapture(pointerId);
  function locate(e) {
    const bar = $("toolbar").getBoundingClientRect();
    const strip = $("tabs").getBoundingClientRect();
    sortTarget = null;
    let plan = null;
    if (e.clientY >= bar.top && e.clientY < bar.bottom && e.clientX >= strip.left && e.clientX <= strip.right) {
      if (e.clientX < strip.left + 28) $("tabs").scrollLeft -= 15;
      if (e.clientX > strip.right - 28) $("tabs").scrollLeft += 15;
      let distance = Infinity;
      for (const tab of $("tabs").children) {
        const box = tab.getBoundingClientRect();
        const delta = Math.abs(e.clientX - (box.left + box.width / 2));
        if (delta < distance) { distance = delta; sortTarget = tab; }
      }
    } else if (e.clientY >= bar.bottom && e.clientY < window.innerHeight && e.clientX >= 0 && e.clientX < window.innerWidth) {
      plan = dropPlan(id, e.clientX);
    }
    for (const tab of $("tabs").children) {
      tab.dataset.sortTarget = String(tab === sortTarget && tab.dataset.id !== id);
    }
    ghost.hidden = !sortTarget;
    ghost.style.left = `${Math.min(Math.max(e.clientX - startX + bounds.left, strip.left), Math.max(strip.left, strip.right - bounds.width))}px`;
    if (hint?.side !== plan?.side || hint?.label !== plan?.label) showDropHint(plan);
    hint = plan;
  }
  source.addEventListener("pointermove", e => {
    if (e.pointerId !== pointerId) return;
    if (!ghost) {
      if (Math.hypot(e.clientX-startX,e.clientY-startY) < 6) return;
      ghost = card.cloneNode(true);
      ghost.classList.add("drag-preview");
      ghost.inert = true;
      ghost.style.width = `${bounds.width}px`;
      ghost.style.top = `${bounds.top}px`;
      document.body.append(ghost);
      card.dataset.dragging = "true";
    }
    locate(e);
  }, {signal:handlers.signal});
  const finish = e => {
    if (e.pointerId !== pointerId) return;
    handlers.abort();
    if (!ghost) return;
    if (e.type === "pointerup") locate(e);
    suppressTabClick = true;
    setTimeout(() => { suppressTabClick = false; }, 0);
    for (const tab of $("tabs").children) delete tab.dataset.sortTarget;
    delete card.dataset.dragging;
    ghost.remove();
    if (hint) showDropHint(null);
    if (e.type !== "pointerup") return;
    if (hint) dropTab(id, hint);
    else if (sortTarget?.dataset.id && sortTarget.dataset.id !== id) {
      prefs.tabs = move(prefs.tabs, id, sortTarget.dataset.id);
      apply();
    }
  };
  for (const type of ["pointerup","pointercancel","lostpointercapture"]) source.addEventListener(type, finish, {signal:handlers.signal});
}

function collapseSplit() {
  if (!prefs.right) return;
  prefs.left = activeId();
  prefs.right = null;
  prefs.focused = "left";
  apply();
}

async function drain() {
  if (busy || !pendingEvents) return;
  pendingEvents = false;
  busy = true;
  try {
    for (const action of ["incoming", "download"]) {
      let item;
      while ((item = await invoke(action))) await acceptImport(item);
    }
  } catch (error) { tell(String(error)); }
  finally { busy = false; if (pendingEvents) drain(); }
}

$("home").onclick = () => { prefs.home = true; apply(); };
$("search").oninput = drawLibrary;
$("import").onclick = () => operation(async () => acceptImport(await invoke("import")));
$("link").onclick = () => operation(addWebsite);
$("reload").onclick = () => invoke("refresh", {id:activeId()}).catch(tell);
$("dialog-close").onclick = () => resolveDialog?.(null);
$("dialog").addEventListener("cancel", event => { event.preventDefault(); resolveDialog?.(null); });

const divider = $("divider");
let dragStart;
const clampRatio = value => Math.max(.2, Math.min(.8, value));
divider.addEventListener("pointerdown", event => {
  dragStart = {x:event.clientX, ratio:prefs.ratio};
  divider.setPointerCapture(event.pointerId);
  document.body.classList.add("resizing");
});
divider.addEventListener("pointermove", event => {
  if (!dragStart) return;
  const width = $("work").clientWidth;
  prefs.ratio = clampRatio(dragStart.ratio + (event.clientX-dragStart.x)/width);
  applyPaneWidths();
  requestLayout();
});
function finishDrag(event) {
  if (!dragStart) return;
  prefs.ratio = event.type === "pointerup"
    ? clampRatio(dragStart.ratio + (event.clientX-dragStart.x)/$("work").clientWidth)
    : dragStart.ratio;
  dragStart = null;
  document.body.classList.remove("resizing");
  apply();
}
divider.addEventListener("pointerup", finishDrag);
divider.addEventListener("pointercancel", finishDrag);
divider.addEventListener("dblclick", collapseSplit);
divider.addEventListener("keydown", event => {
  if (event.key === "Enter") { event.preventDefault(); collapseSplit(); return; }
  if (!["ArrowLeft","ArrowRight"].includes(event.key)) return;
  event.preventDefault();
  prefs.ratio = clampRatio(prefs.ratio + (event.key === "ArrowLeft" ? -.05 : .05));
  apply();
});
window.addEventListener("resize", requestLayout);

async function start() {
  const state = await invoke("catalog");
  Object.assign(prefs, state.preferences ?? {});
  if (!prefs.restoreTabs) Object.assign(prefs, {tabs:[],left:null,right:null,focused:"left",home:true});
  displayTheme();
  receive(state);
  const listen = window.__TAURI__.event.listen;
  for (const name of ["dot-download", "dot-incoming"]) {
    await listen(name, () => { pendingEvents = true; drain(); });
  }
  await listen("dot-message", event => tell(event.payload));
  await listen("dot-focus", ({payload:id}) => {
    if (prefs.home || layoutPaused || $("dialog").open || ![prefs.left, prefs.right].includes(id)) return;
    const side = prefs.right === id ? "right" : "left";
    if (side !== prefs.focused) { prefs.focused = side; drawTabs(); savePrefs(); }
  });
  await listen("dot-route", requestLayout);
  drain();
}
start().catch(tell);
