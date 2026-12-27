(() => {
    if (window.top !== window || globalThis.DotFiles) return;
    const transport = globalThis.DotFileNative;
    if (!transport) return;

    const pending = new Map();
    const blobs = new Map();
    const chunkSize = 256 * 1024;
    let serial = 0;
    transport.onmessage = ({data}) => {
        const result = JSON.parse(data);
        const request = pending.get(result.id);
        if (!request) return;
        pending.delete(result.id);
        clearTimeout(request.timeout);
        delete result.id;
        request.resolve(result);
    };

    function failure(error) {
        return {status: "failed", error: error instanceof Error ? error.message : String(error)};
    }

    function send(method, fields = {}) {
        return new Promise(resolve => {
            const id = ++serial;
            const timeout = method === "finish" ? null : setTimeout(() => {
                pending.delete(id);
                resolve(failure("等待控制台导出响应超时。"));
            }, 30000);
            pending.set(id, {resolve, timeout});
            try {
                transport.postMessage(JSON.stringify({id, method, ...fields}));
            } catch (error) {
                pending.delete(id);
                clearTimeout(timeout);
                resolve(failure(error));
            }
        });
    }

    async function save(data, options = {}, notify = false) {
        let session;
        try {
            const blob = data instanceof Blob ? data :
                data instanceof ArrayBuffer || ArrayBuffer.isView(data) ? new Blob([data]) : null;
            if (!blob) return failure("导出数据必须是 Blob、ArrayBuffer 或 TypedArray。");
            const opened = await send("begin", {
                name: options.name || (blob instanceof File ? blob.name : ""),
                mimeType: options.mimeType || blob.type,
                sourceMimeType: blob.type,
                size: blob.size,
                saveAs: options.saveAs === true,
                transcodeToMp4: options.transcodeToMp4 === true,
                notify
            });
            if (opened.status !== "ready") return opened;
            session = opened.session;
            for (let offset = 0; offset < blob.size; offset += chunkSize) {
                const bytes = new Uint8Array(await blob.slice(offset, offset + chunkSize).arrayBuffer());
                let binary = "";
                for (let index = 0; index < bytes.length; index += 8192) {
                    binary += String.fromCharCode(...bytes.subarray(index, index + 8192));
                }
                const written = await send("chunk", {session, offset, data: btoa(binary)});
                if (written.status !== "ready") {
                    await send("abort", {session});
                    return written;
                }
            }
            return await send("finish", {session});
        } catch (error) {
            if (session) await send("abort", {session});
            return failure(error);
        }
    }

    const createObjectURL = URL.createObjectURL;
    const revokeObjectURL = URL.revokeObjectURL;
    URL.createObjectURL = function (object) {
        const url = createObjectURL.call(this, object);
        if (object instanceof Blob) blobs.set(url, object);
        return url;
    };
    URL.revokeObjectURL = function (url) {
        blobs.delete(String(url));
        return revokeObjectURL.call(this, url);
    };

    async function download(url, name, mimeType, transcodeToMp4 = false) {
        let result;
        try {
            // Capture the Blob before click() returns and the application revokes its URL.
            let blob = blobs.get(url);
            if (!blob) {
                const response = await fetch(url);
                if (!response.ok) throw new Error("无法读取下载文件（HTTP " + response.status + "）。");
                blob = await response.blob();
            }
            result = await save(blob, {name, mimeType: blob.type || mimeType, transcodeToMp4}, true);
        } catch (error) {
            result = failure(error);
        }
        if (result.status === "failed") await send("reportFailure", {error: result.error});
        window.dispatchEvent(new CustomEvent("dotfiledownload", {detail: result}));
    }

    function intercept(event, anchor) {
        if (event.defaultPrevented || !anchor || !anchor.hasAttribute("download") || !anchor.hasAttribute("href")) return;
        const url = new URL(anchor.href, location.href);
        if (url.protocol !== "blob:" && url.protocol !== "data:" && url.origin !== location.origin) return;
        event.preventDefault();
        const pathName = url.origin === location.origin && url.protocol !== "blob:" ?
            url.pathname.split("/").pop() : "";
        let name = anchor.download;
        if (!name && pathName) {
            try {
                name = decodeURIComponent(pathName);
            } catch {
                name = pathName;
            }
        }
        void download(url.href, name, undefined, anchor.dataset.dotTranscode === "mp4");
    }

    window.addEventListener("click", event => {
        const anchor = event.composedPath().find(node => node instanceof HTMLAnchorElement);
        intercept(event, anchor);
    });

    const click = HTMLAnchorElement.prototype.click;
    HTMLAnchorElement.prototype.click = function () {
        if (this.isConnected) return click.call(this);
        const handle = event => intercept(event, this);
        this.addEventListener("click", handle, {once: true});
        try {
            return click.call(this);
        } finally {
            this.removeEventListener("click", handle);
        }
    };

    globalThis.DotFiles = Object.freeze({save: (data, options) => save(data, options)});
    globalThis.__dotDownload = download;
})();
