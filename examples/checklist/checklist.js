const form = document.querySelector("form");
const input = document.querySelector("#item");
const add = document.querySelector("#add");
const list = document.querySelector("#items");
const status = document.querySelector("#status");
let items = [];
let saving = false;

function draw() {
    const completed = items.filter(item => item.done).length;
    document.querySelector("#progress").textContent = "已完成 " + completed + " / " + items.length;
    list.replaceChildren(...items.map((item, index) => {
        const row = document.createElement("li");
        const label = document.createElement("label");
        const check = document.createElement("input");
        check.type = "checkbox";
        check.checked = item.done;
        check.disabled = saving;
        const text = document.createElement("span");
        text.textContent = item.title;
        check.addEventListener("change", () => save(items.map((entry, pos) => pos === index ? {...entry, done: check.checked} : entry)));
        label.append(check, text);
        const remove = document.createElement("button");
        remove.textContent = "删除";
        remove.setAttribute("aria-label", "删除 " + item.title);
        remove.disabled = saving;
        remove.addEventListener("click", () => save(items.filter((_, pos) => pos !== index)));
        row.append(label, remove);
        return row;
    }));
    add.disabled = saving;
}

async function save(next) {
    if (saving) return false;
    saving = true;
    draw();
    try {
        await DotStorage.set("tasks", next);
        items = next;
        status.textContent = "已保存";
        return true;
    } catch (error) {
        status.textContent = "保存失败。 " + error.message;
        return false;
    } finally {
        saving = false;
        draw();
    }
}

try {
    items = await DotStorage.get("tasks") ?? [];
    draw();
    form.addEventListener("submit", async event => {
        event.preventDefault();
        const title = input.value.trim();
        if (title && await save([...items, {title, done: false}])) input.value = "";
    });
} catch (error) {
    status.textContent = "读取失败。 " + error.message;
}
