(() => {
    let serial = 0;
    const pending = new Map();
    const transport = globalThis.DotNative;
    if (transport) {
        transport.onmessage = ({data}) => {
            const reply = JSON.parse(data);
            const request = pending.get(reply.id);
            if (!request) return;
            clearTimeout(request.timer);
            pending.delete(reply.id);
            if (reply.ok) request.resolve(reply.value);
            else request.reject(new Error(reply.error));
        };
    }

    function send(method, key, value) {
        return new Promise((resolve, reject) => {
            if (!transport || window.top !== window) throw new Error("控制台存储接口不可用");
            if (pending.size >= 32) throw new Error("存储操作过多，请等待已有操作完成");
            if (method !== "keys" && typeof key !== "string") throw new TypeError("数据键必须是字符串");
            if (method === "set" && value === undefined) throw new TypeError("数据必须是 JSON 值");

            const id = ++serial;
            const message = JSON.stringify({id, method, key, value});
            if (message.length > 4 * 1024 * 1024 + 1024) throw new Error("请求超过大小限制");

            const timer = setTimeout(() => {
                pending.delete(id);
                reject(new Error("等待控制台存储超时"));
            }, 30000);
            pending.set(id, {resolve, reject, timer});
            try {
                transport.postMessage(message);
            } catch (error) {
                clearTimeout(timer);
                pending.delete(id);
                reject(error);
            }
        });
    }

    globalThis.DotStorage = Object.freeze({
        get: key => send("get", key),
        set: (key, value) => send("set", key, value),
        remove: key => send("remove", key),
        keys: () => send("keys")
    });
})();
