const apps = document.querySelector("#apps");
const status = document.querySelector("#status");
const search = document.querySelector("#search");
const controls = [...document.querySelectorAll("[data-action]")];
const dialog = document.querySelector("#console-dialog");
let appList = [];
let currentDialog = null;
let busy = false;

function command(method, fields) {
    window.DotNative?.postMessage(JSON.stringify({method, ...fields}));
}

function visibleApps() {
    const query = search.value.trim().normalize("NFKC").toLocaleLowerCase();
    return appList.filter(app => app.name.normalize("NFKC").toLocaleLowerCase().includes(query));
}

function reorder(source, target) {
    if (source === target) return;
    const matching = visibleApps();
    const ids = new Set(matching.map(app => app.id));
    const from = matching.findIndex(app => app.id === source);
    const to = matching.findIndex(app => app.id === target);
    if (from < 0 || to < 0) return;
    const [app] = matching.splice(from, 1);
    matching.splice(to, 0, app);
    let next = 0;
    appList = appList.map(item => ids.has(item.id) ? matching[next++] : item);
    renderApps();
    command("order", {ids: appList.map(item => item.id)});
}

function addDrag(handle, card, app) {
    let pointer = null;
    let target = null;
    handle.addEventListener("pointerdown", event => {
        if (busy || currentDialog || event.button !== 0) return;
        pointer = event.pointerId;
        handle.setPointerCapture(pointer);
        card.classList.add("dragging");
    });
    handle.addEventListener("pointermove", event => {
        if (pointer !== event.pointerId) return;
        const element = document.elementFromPoint(event.clientX, event.clientY)?.closest("[data-app-id]");
        const next = element !== card ? element : null;
        if (next === target) return;
        target?.classList.remove("drop-target");
        target = next;
        target?.classList.add("drop-target");
    });
    const finish = (event, commit) => {
        if (pointer !== event.pointerId) return;
        pointer = null;
        card.classList.remove("dragging");
        target?.classList.remove("drop-target");
        const targetId = target?.dataset.appId;
        target = null;
        if (commit && targetId) reorder(app.id, targetId);
    };
    handle.addEventListener("pointerup", event => finish(event, true));
    handle.addEventListener("pointercancel", event => finish(event, false));
    handle.addEventListener("lostpointercapture", event => finish(event, false));
    handle.addEventListener("keydown", event => {
        const direction = {ArrowLeft: -1, ArrowUp: -1, ArrowRight: 1, ArrowDown: 1}[event.key];
        if (!direction || busy || currentDialog) return;
        event.preventDefault();
        const items = visibleApps();
        const other = items[items.findIndex(item => item.id === app.id) + direction];
        if (other) {
            reorder(app.id, other.id);
            [...apps.children].find(item => item.dataset.appId === app.id)?.querySelector(".drag-handle")?.focus();
        }
    });
}

function renderApp(app) {
    const card = document.createElement("div");
    card.className = "app-card";
    card.dataset.appId = app.id;
    const button = document.createElement("button");
    button.className = "app";
    button.setAttribute("aria-label", app.name + "，版本 " + app.version + (app.running ? "，正在运行" : ""));
    const icon = document.createElement("span");
    icon.className = "app-icon";
    const image = document.createElement("img");
    image.alt = "";
    image.draggable = false;
    image.addEventListener("error", () => {
        image.replaceWith(document.createTextNode([...app.name][0]));
    }, {once: true});
    image.src = app.icon;
    icon.append(image);
    if (app.running) {
        const indicator = document.createElement("span");
        indicator.className = "app-running";
        indicator.setAttribute("aria-hidden", "true");
        icon.append(indicator);
    }
    const name = document.createElement("span");
    name.className = "app-name";
    name.textContent = app.name;
    const version = document.createElement("span");
    version.className = "app-version";
    version.textContent = app.running ? "运行中" : "v" + app.version;
    version.classList.toggle("running", app.running);
    button.append(icon, name, version);

    let timer;
    let start;
    let longPressed = false;
    const stop = () => clearTimeout(timer);
    const menu = () => {
        stop();
        if (longPressed || busy || currentDialog) return;
        longPressed = true;
        command("menu", {id: app.id});
    };
    button.addEventListener("pointerdown", event => {
        if (event.button !== 0 || busy || currentDialog) return;
        longPressed = false;
        start = [event.clientX, event.clientY];
        timer = setTimeout(menu, 500);
    });
    button.addEventListener("pointermove", event => {
        if (start && Math.hypot(event.clientX - start[0], event.clientY - start[1]) > 12) stop();
    });
    for (const event of ["pointerup", "pointercancel", "pointerleave"]) button.addEventListener(event, stop);
    button.addEventListener("contextmenu", event => {
        event.preventDefault();
        menu();
    });
    button.addEventListener("click", event => {
        if (longPressed && event.detail !== 0) return;
        command("open", {id: app.id});
    });
    const handle = document.createElement("button");
    handle.className = "drag-handle";
    handle.textContent = "⠿";
    handle.title = "拖动调整顺序";
    handle.setAttribute("aria-label", "调整 " + app.name + " 的顺序");
    button.disabled = handle.disabled = busy;
    card.append(button, handle);
    addDrag(handle, card, app);
    return card;
}

function renderApps() {
    const matching = visibleApps();
    apps.replaceChildren(...matching.map(renderApp));
    document.querySelector("#count").textContent =
        search.value.trim() ? matching.length + " / " + appList.length + " 个" : appList.length + " 个";
}

function renderDialog(model) {
    if (currentDialog?.token === model?.token) return;
    currentDialog = model;
    if (!model) {
        if (dialog.open) dialog.close();
        return;
    }
    dialog.querySelector("h2").textContent = model.heading;
    dialog.querySelector("p").textContent = model.detail ?? "";
    const checkbox = dialog.querySelector(".dialog-option");
    checkbox.hidden = !model.checkbox;
    checkbox.querySelector("input").checked = true;
    dialog.querySelector(".dialog-progress").hidden = !model.progress;
    for (const button of dialog.querySelectorAll("[data-dialog-action]")) {
        const action = button.dataset.dialogAction;
        button.textContent = model[action] ?? "";
        button.hidden = model.progress || !model[action];
        button.disabled = false;
        button.classList.toggle("danger", action === "extra" || (action === "accept" && model.destructive));
    }
    if (!dialog.open) dialog.showModal();
    dialog.querySelector('[data-dialog-action="cancel"]:not([hidden])')?.focus();
}

function dialogAction(action) {
    if (!currentDialog || currentDialog.progress) return;
    for (const button of dialog.querySelectorAll("button")) button.disabled = true;
    command("dialog", {token: currentDialog.token, action, checked: dialog.querySelector("input").checked});
}

dialog.addEventListener("cancel", event => {
    event.preventDefault();
    dialogAction("cancel");
});
for (const button of dialog.querySelectorAll("[data-dialog-action]")) {
    button.addEventListener("click", () => dialogAction(button.dataset.dialogAction));
}

window.dotHomeStatus = (message, error, working) => {
    status.textContent = message;
    status.hidden = !message;
    status.classList.toggle("error", error);
    if (busy !== working) {
        busy = working;
        renderApps();
    }
    for (const control of controls) control.disabled = busy;
};

window.dotHomeRender = model => {
    const changed = JSON.stringify(appList) !== JSON.stringify(model.apps);
    appList = model.apps;
    document.querySelector("#version").textContent = "v" + model.version;
    dotHomeStatus(model.status, model.error, model.busy);
    if (changed || !document.querySelector("#count").textContent) renderApps();
    renderDialog(model.modal);
};

search.addEventListener("input", renderApps);
if (!window.DotNative) {
    dotHomeStatus("请更新 Android System WebView 后重试。", true, true);
} else {
    DotNative.onmessage = ({data}) => dotHomeRender(JSON.parse(data));
    for (const control of controls) {
        control.addEventListener("click", () => command(control.dataset.action));
    }
    command("catalog");
}
