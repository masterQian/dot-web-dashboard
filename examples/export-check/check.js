const canvas = document.querySelector("#canvas");
const context = canvas.getContext("2d");
const preview = document.querySelector("#preview");
const support = document.querySelector("#support");
const results = document.querySelector("#results");
const recordButton = document.querySelector('[data-action="record"]');
const playbackButtons = document.querySelectorAll('[data-action="webm"], [data-action="convert"]');
const webmType = "video/webm;codecs=vp8,opus";
const canRecord = typeof MediaRecorder !== "undefined" && MediaRecorder.isTypeSupported(webmType);
const canRecordMp4 = typeof MediaRecorder !== "undefined" && MediaRecorder.isTypeSupported("video/mp4");
support.textContent = [
    globalThis.DotFiles ? "宿主导出可用" : "宿主导出不可用",
    canRecord ? "支持 WebM 录制" : "未报告 VP8/Opus 录制支持",
    canRecordMp4 ? "支持直接录制 MP4" : "未报告直接录制 MP4 支持"
].join(" · ");
recordButton.disabled = !canRecord;

let recording;
let recorded;
let previewUrl;

function log(text) {
    const entry = document.createElement("li");
    entry.textContent = text;
    results.prepend(entry);
}

function showResult(result) {
    if (result.status === "saved") log("已保存 " + result.name + "（" + result.size + " 字节）");
    else if (result.status === "cancelled") log("已取消保存");
    else log("失败：" + result.error);
}

function draw(elapsed = 0) {
    context.fillStyle = "#214c60";
    context.fillRect(0, 0, canvas.width, canvas.height);
    context.fillStyle = "#8de3d4";
    context.fillRect((elapsed / 8) % (canvas.width - 54), 90, 54, 54);
    context.fillStyle = "#fff";
    context.font = "24px system-ui";
    context.fillText("Canvas  " + (elapsed / 1000).toFixed(1) + " s", 16, 45);
}
draw();

function saveAnchor(blob, name) {
    const link = document.createElement("a");
    const url = URL.createObjectURL(blob);
    link.href = url;
    link.download = name;
    link.click();
    URL.revokeObjectURL(url);
}

function png() {
    canvas.toBlob(blob => {
        if (!blob) log("失败：Canvas 未生成 PNG");
        else saveAnchor(blob, "dot-canvas.png");
    });
}

async function toggleRecording() {
    if (recording) {
        recording.recorder.stop();
        recordButton.disabled = true;
        return;
    }
    recordButton.disabled = true;
    const videoStream = canvas.captureStream(24);
    const audio = new AudioContext();
    const oscillator = audio.createOscillator();
    const volume = audio.createGain();
    const destination = audio.createMediaStreamDestination();
    volume.gain.value = 0.06;
    oscillator.connect(volume).connect(destination);
    videoStream.addTrack(destination.stream.getAudioTracks()[0]);
    try {
        const recorder = new MediaRecorder(videoStream, {mimeType: webmType});
        const started = performance.now();
        const parts = [];
        function animate(now) {
            if (recording?.recorder !== recorder) return;
            draw(now - started);
            requestAnimationFrame(animate);
        }
        recorder.ondataavailable = ({data}) => { if (data.size > 0) parts.push(data); };
        recorder.onerror = event => log("录制失败：" + event.error.message);
        recorder.onstop = () => {
            recording = null;
            videoStream.getTracks().forEach(track => track.stop());
            void audio.close();
            recordButton.textContent = "开始录制 WebM";
            recordButton.disabled = false;
            if (!parts.length) return;
            recorded = new Blob(parts, {type: recorder.mimeType});
            if (previewUrl) URL.revokeObjectURL(previewUrl);
            previewUrl = URL.createObjectURL(recorded);
            preview.src = previewUrl;
            preview.hidden = false;
            playbackButtons.forEach(button => { button.disabled = false; });
            log("录制已完成（" + recorded.size + " 字节），可预览或导出。");
        };
        oscillator.start();
        await audio.resume();
        recorder.start();
        recording = {recorder};
        recordButton.textContent = "停止录制";
        recordButton.disabled = false;
        requestAnimationFrame(animate);
        log("正在录制 Canvas 和测试音。");
    } catch (error) {
        videoStream.getTracks().forEach(track => track.stop());
        await audio.close();
        recordButton.disabled = false;
        throw error;
    }
}

function pdf() {
    const content = "BT /F1 24 Tf 36 140 Td (Dot file export check) Tj ET";
    const objects = [
        "<< /Type /Catalog /Pages 2 0 R >>",
        "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 320 200] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
        "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        "<< /Length " + content.length + " >>\nstream\n" + content + "\nendstream"
    ];
    let file = "%PDF-1.4\n";
    const positions = objects.map((object, index) => {
        const position = file.length;
        file += (index + 1) + " 0 obj\n" + object + "\nendobj\n";
        return String(position).padStart(10, "0") + " 00000 n \n";
    });
    const xref = file.length;
    file += "xref\n0 6\n0000000000 65535 f \n" + positions.join("") +
        "trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n" + xref + "\n%%EOF\n";
    return new Blob([file], {type: "application/pdf"});
}

async function save(data, options) {
    if (!globalThis.DotFiles) throw new Error("请在新版 Dot 控制台中打开该应用。");
    showResult(await DotFiles.save(data, options));
}

async function testHttp() {
    const response = await fetch(new URL("check", document.querySelector("#http").value),
        {signal: AbortSignal.timeout(12000)});
    if (!response.ok) throw new Error("HTTP " + response.status);
    log("HTTP 已响应（" + response.status + "）：" + (await response.text()).slice(0, 120));
}

async function testHttps() {
    const address = new URL(document.querySelector("#https").value);
    if (address.protocol !== "https:") throw new Error("请输入 HTTPS 地址。");
    const response = await fetch(address, {mode: "no-cors", signal: AbortSignal.timeout(12000)});
    log(response.type === "opaque" ? "HTTPS 请求已完成，跨域响应内容不可读取。" : "HTTPS 已响应（" + response.status + "）。");
}

async function existingMp4() {
    const response = await fetch("sample.mp4");
    if (!response.ok) throw new Error("样例 MP4 无法读取。");
    await save(await response.blob(), {name: "dot-existing.mp4", mimeType: "video/mp4"});
}

const actions = {
    png,
    record: toggleRecording,
    webm: () => saveAnchor(recorded, "dot-recording.webm"),
    convert: async () => {
        log("正在转码为 MP4…");
        await save(recorded, {name: "dot-recording.mp4", transcodeToMp4: true});
    },
    existing: existingMp4,
    pdf: () => save(pdf(), {name: "dot-test.pdf", saveAs: true}),
    csv: () => save(new Blob(["name,value\nCanvas,1\n"], {type: "text/csv"}), {name: "dot-test.csv"}),
    binary: () => {
        const data = new Uint8Array(600000);
        for (let i = 0; i < data.length; i++) data[i] = i % 251;
        return save(data, {name: "dot-chunks.bin", mimeType: "application/octet-stream"});
    },
    failure: () => save(new Blob(["invalid WebM"], {type: "video/webm"}),
        {name: "dot-invalid.mp4", transcodeToMp4: true}),
    http: testHttp,
    https: testHttps,
    download: () => {
        location.href = new URL("download", document.querySelector("#http").value).href;
    }
};

document.addEventListener("click", async event => {
    const button = event.target.closest("button[data-action]");
    if (!button) return;
    try {
        await actions[button.dataset.action]();
    } catch (error) {
        log("失败：" + error.message);
    }
});
window.addEventListener("dotfiledownload", event => showResult(event.detail));
