const $ = id => document.getElementById(id);
const invoke = (action, args = {}) => window.__TAURI__.core.invoke("console", {action, args});
const settingsId = "dot.builtin.settings";
const categories = [["", "全部"], ["package", "网页应用"], ["link", "网页链接"], ["pwa", "PWA"], ["builtIn", "内置应用"]];
const prefs = {order: [], tabs: [], routes: {}, left: null, right: null, focused: "left",
  home: true, ratio: .5, restoreTabs: true, theme: "system", palette: "violet"};
let catalog = [], version = "", webviewVersion = "", filter = "", chooseRight = false, busy = false, pendingEvents = true;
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
    if (event.dataTransfer.types.includes(type)) event.preventDefault();
  });
  element.addEventListener("drop", event => {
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
    const info = button("ⓘ", () => operation(() => appInfo(app)), "quiet info");
    info.setAttribute("aria-label", `${app.name} 信息`);
    card.append(launch, info);
    drag(card, app.id, "application/x-dot-app", (from, to) => {
      prefs.order = move(sorted.map(item => item.id), from, to);
    });
    return card;
  }));
}

function open(id) {
  if (busy) return;
  if (!prefs.tabs.includes(id)) prefs.tabs.push(id);
  if (chooseRight && id !== prefs.left) {
    prefs.right = id;
    prefs.focused = "right";
  } else if (id === prefs.left) prefs.focused = "left";
  else if (id === prefs.right) prefs.focused = "right";
  else if (prefs.focused === "right") prefs.right = id;
  else prefs.left = id;
  chooseRight = false;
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
    }), "quiet");
    close.setAttribute("aria-label", `关闭 ${app.name}`);
    tab.append(icon(id), button(prefix + app.name, () => open(id), "title"), close);
    drag(tab, id, "application/x-dot-tab", (from, to) => { prefs.tabs = move(prefs.tabs, from, to); });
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

function apply() {
  drawTabs();
  if (prefs.home) drawLibrary();
  $("library").hidden = !prefs.home;
  $("work").hidden = prefs.home;
  $("split").disabled = !prefs.left || prefs.home;
  $("reload").disabled = prefs.home || activeId() === settingsId;
  $("back").disabled = $("reload").disabled;
  const split = Boolean(prefs.right);
  $("right").hidden = !split;
  $("divider").hidden = !split;
  $("work").style.gridTemplateColumns = split ? `minmax(0, ${prefs.ratio}fr) 12px minmax(0, ${1-prefs.ratio}fr)` : "minmax(0, 1fr)";
  for (const side of ["left", "right"]) {
    if (prefs[side] === settingsId) showSettings($(side));
    else $(side).replaceChildren();
  }
  savePrefs();
  requestLayout();
}

function pane(side) {
  const id = prefs[side];
  if (!id || id === settingsId || $(side).hidden) return null;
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

async function dialog(title, contents, actions) {
  layoutPaused = true;
  await syncLayout();
  $("dialog-title").textContent = title;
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
  const actions = app.kind === "builtIn" ? [] : [["导出", "export"], ["删除", "remove", "danger"]];
  if (app.kind === "link") actions.unshift(["改名", "rename", "primary"]);
  const choice = await dialog(app.name, [details([
    ["应用 ID", app.id], ["版本", app.version], ["网页链接", app.url], ["入口", app.url ? null : app.entry],
    ["PWA 标识", app.pwaId], ["作用域", app.pwaScope], ["图标", app.icon], ["实现方式", app.implementation]
  ])], [...actions, ["关闭", null]]);
  if (choice === "export") {
    const toggle = element("input"); toggle.type = "checkbox"; toggle.checked = true;
    const label = element("label", "包含用户数据 "); label.append(toggle);
    const result = await dialog(`导出 ${app.name}`, [label], [["取消", null], ["导出", () => ({data:toggle.checked}), "primary"]]);
    if (result) await exportFile({id:app.id, ...result});
  } else if (choice === "rename") {
    const input = element("input"); input.value = app.name; input.setAttribute("aria-label", "应用名称");
    const name = await dialog("修改网页链接名称", [input], [["取消", null], ["保存", () => input.value, "primary"]]);
    if (name !== null) receive(await invoke("rename", {id:app.id,name}));
  } else if (choice === "remove" && await dialog(`删除「${app.name}」`,
    [element("p","该应用的文件和通过 DotStorage 保存的数据将被删除。")],
    [["取消", false], ["删除", true, "danger"]])) {
    icons.delete(app.id); delete prefs.routes[app.id];
    receive(await invoke("remove", {id:app.id}));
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
  const label = preview.restore ? "恢复备份" : preview.versions[preview.apps[0]?.id] === preview.apps[0]?.version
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

async function chooseSplit() {
  const candidates = prefs.tabs.filter(id => id !== prefs.left && id !== prefs.right);
  const actions = [["关闭", null]];
  if (prefs.right) actions.push(["交换左右栏", "swap"], ["退出双栏", "single"]);
  const list = element("div", null, "dialog-list");
  list.append(...candidates.map(id => button(`右栏打开 ${catalog.find(app => app.id === id)?.name ?? id}`,
    () => resolveDialog?.({id}))));
  list.append(button("从控制台选择右栏应用", () => resolveDialog?.("library"), "primary"));
  const selected = await dialog("双栏选项", [list], actions);
  if (!selected) return;
  if (selected === "library") { chooseRight = true; prefs.home = true; }
  else if (selected === "swap") {
    [prefs.left, prefs.right] = [prefs.right, prefs.left];
    prefs.focused = prefs.focused === "left" ? "right" : "left";
  } else if (selected === "single") {
    prefs.left = activeId(); prefs.right = null; prefs.focused = "left";
  } else {
    prefs.right = selected.id; prefs.focused = "right";
  }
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

$("home").onclick = () => { chooseRight = false; prefs.home = true; apply(); };
$("search").oninput = drawLibrary;
$("import").onclick = () => operation(async () => acceptImport(await invoke("import")));
$("restore").onclick = () => operation(async () => acceptImport(await invoke("import", {restore:true})));
$("export").onclick = () => operation(() => exportFile({data:true}));
$("link").onclick = () => operation(addWebsite);
$("back").onclick = () => invoke("back", {id:activeId()}).catch(tell);
$("reload").onclick = () => invoke("refresh", {id:activeId()}).catch(tell);
$("split").onclick = () => operation(chooseSplit);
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
  const ratio = clampRatio(dragStart.ratio + (event.clientX-dragStart.x)/width);
  divider.style.transform = `translateX(${(ratio-dragStart.ratio)*width}px)`;
});
function finishDrag(event) {
  if (!dragStart) return;
  if (event.type === "pointerup") prefs.ratio = clampRatio(dragStart.ratio + (event.clientX-dragStart.x)/$("work").clientWidth);
  dragStart = null;
  divider.style.transform = "";
  document.body.classList.remove("resizing");
  apply();
}
divider.addEventListener("pointerup", finishDrag);
divider.addEventListener("pointercancel", finishDrag);
divider.addEventListener("keydown", event => {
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
