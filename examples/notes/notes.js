const note = document.querySelector("#note");
const save = document.querySelector("#save");
const status = document.querySelector("#status");
try {
    const manifest = await (await fetch("./dot-app.json")).json();
    document.querySelector("#version").textContent = "应用版本 " + manifest.version;
    const stored = await DotStorage.get("note");
    note.value = stored?.text ?? "";
    note.disabled = false;
    save.disabled = false;
} catch (error) {
    status.textContent = "读取失败。 " + error.message;
}
save.addEventListener("click", async () => {
    save.disabled = true;
    try {
        await DotStorage.set("note", {schema: 1, text: note.value});
        status.textContent = "已保存";
    } catch (error) {
        status.textContent = "保存失败。 " + error.message;
    } finally {
        save.disabled = false;
    }
});
