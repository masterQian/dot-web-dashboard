# 为 Dot控制台制作离线网页应用

你负责根据我提供的功能需求，制作一个可以直接安装到安卓平板 **Dot控制台** 的离线网页应用。把这份文件作为打包和验收标准。按我的需求决定应用功能、界面和内容。

## 交付指令

1. 完成可运行的静态网页项目，并实际生成、附上可下载的 `应用名-v版本号.destiny`。文件内部使用标准 ZIP 容器，交付给我的附件扩展名必须是 .destiny。容器根目录必须直接包含 `dot-app.json` 和项目文件。请勿多套一层项目文件夹。请以真实的二进制文件附件交付，发布时可用 application/octet-stream 或 application/vnd.dotconsole.destiny。最终文件名不得带 .zip、.destiny.zip 或 .zip.destiny。
2. 将 HTML、CSS、JavaScript、图片、图标、数据、字体和第三方库一并打包。用户拿到 .destiny 文件后可以在 Dot控制台点「导入 .destiny」，也可以从安卓「打开方式」或「分享」交给 Dot控制台，无需解压、构建、安装依赖或搭建服务器。
3. 回复中列出应用名称、应用 ID、版本号、附件文件名和最简操作。把实际完成的测试和仍需在平板验证的项目分别说明。无法生成文件时请直说。
4. 这是应用安装包。控制台导出的用户数据备份也使用 .destiny 扩展名，但清单和内部结构不同，由控制台生成。

## 应用包规范 v1

示例文件结构如下，目录和文件名可按项目需要调整。

```text
dot-app.json
index.html
css/app.css
js/app.js
assets/icon.webp
assets/fonts/ui.woff2
data/catalog.json
```

清单使用 UTF-8 和标准 JSON。

```json
{
    "manifestVersion": 1,
    "id": "personal.example.notes",
    "name": "随手记",
    "version": 1,
    "entry": "index.html",
    "icon": "assets/icon.webp"
}
```

| 字段 | 规则 |
| --- | --- |
| `manifestVersion` | 固定为数字 `1` |
| `id` | 稳定唯一的点分 ID，至少两段，每段以小写英文字母开头，其余字符可用小写字母、数字和连字符，总长不超过 120 字符。更新必须沿用旧 ID |
| `name` | 控制台显示名称，1–80 个字符 |
| `version` | 1 到 2147483647 的整数，同版本可覆盖，高版本可升级，低版本会被拒绝。首次发布通常用 `1` |
| `entry` | 指向真实存在的包内 HTML 文件的相对路径，可位于子目录。使用 `.html` 或 `.htm` |
| `icon` | 指向真实存在的包内 PNG、WebP、JPEG 或 SVG 文件的相对路径，最大 1 MiB，建议用正方形图标 |

- ZIP 使用常规格式，最大 128 MiB，解压后总量最大 512 MiB，最多 10,000 个条目，单文件最大 128 MiB。根目录清单最大 16 KiB。
- 文件路径使用 `/`，最多 24 层，最长 512 字符，每段最多 240 个 UTF-8 字节。禁止绝对路径、空路径段、`.`、`..`、反斜杠、控制字符及 `:`、`%`、`?`、`#`。引用的大小写必须与包内文件一致，禁止仅靠大小写区分的重复路径。根目录 `_dot/` 保留给宿主。
- 使用相对路径引用打包资源。所有清单路径均相对 ZIP 根目录。页面里的相对 URL 以当前 HTML、CSS 或 JS 模块自己的位置为准。HTML、CSS、JS 和 JSON 均使用 UTF-8。

## 运行环境与界面

- 宿主为 Android 10 及以上的 Dot控制台，使用 Android System WebView。每个应用有独立、稳定的本地 HTTPS 来源，用于加载本包资源。可使用本地静态文件、ES Modules 和同源 `fetch()`，例如 `fetch("./data/catalog.json")`。
- 网页应用可以访问 HTTP 和 HTTPS，跨域请求遵循浏览器的 CORS 规则。需要离线运行时，把用到的资源随包分发。不要依赖 `eval`、Service Worker 或本地文件系统权限。需要 Worker 时可使用 `blob:` Worker。
- 主要面向安卓平板横屏和触屏，也要能在竖屏工作。设置 viewport，例如 `width=device-width, initial-scale=1`。主要触控目标至少 44 CSS px，兼顾滚动、键盘弹出及明暗主题。
- 单页应用优先使用 Hash 路由，例如 `index.html#/settings`。多页应用可导航到包内实际存在的 HTML。不要使用依赖服务器回退的 History 路由。
- 网页应用可同时在多个标签中打开。切换到别的应用或回到控制台后，原页面实例可以继续存在。关闭进程再启动时，控制台可能重开上次地址；应用仍须自行恢复业务数据，不能把关键状态只留在 JavaScript 内存。
- 控制台内的「导入文件」按内容检查 ZIP 和应用清单，接受文件选择器提供的任意后缀。从外部打开或分享仍使用 \`.destiny\`。网页链接通过「导入网页」添加，在原网站来源下联网打开。设置属于随 APK 提供的原生内置应用，和已导入的应用共用标签栏。

## 在线网页和 PWA

- 有效的同源 Web App Manifest 可以在「导入网页」的预览中选择「添加为 PWA」。设置站点的 `name`、`icons`、稳定的 `id`、`start_url`、`scope` 及 `display`，用 HTTPS 提供页面。Dot 在原网站的来源下按 `start_url` 启动，并按 manifest 标识区分 PWA 条目。也可选择保存为普通网页链接。
- PWA 是 Dot 内部条目，使用 Android WebView 的站点存储和 Service Worker。站点应自行实现和验证离线缓存；添加到 Dot 不代表整个网站可离线。网页链接和 PWA 没有宿主 `DotStorage` 或 `DotFiles` 桥接权限。同源条目可能共享登录态和缓存，Dot 备份保存条目及启动信息，站点自身的 Cookie、IndexedDB 和 Cache Storage 由 WebView 管理。
- 对已有网页提供链接时，可以交付网站 URL 和 manifest，无需另外生成 APK；交付有宿主 SDK 能力的离线网页应用时仍按本提示的 `.destiny` 包规范。
- 首页可按网页应用、网页链接、PWA 和内置应用筛选。所有类型共享可横向滚动的标签栏。卡片长按排序，信息按钮可查看包名、版本和图标。原生控制台提供 Material 3 Expressive 主题切换和沉浸式界面，业务页面自行适配明暗主题与可用视口。

## 数据保存与升级

需要长期保存、导出或恢复的业务数据必须使用宿主的异步 `DotStorage` 接口。先加载宿主 SDK，再加载应用脚本。

```html
<script src="/_dot/storage.js"></script>
<script type="module" src="./js/app.js"></script>
```

```javascript
const saved = await DotStorage.get("records");
const records = saved ?? { schema: 1, items: [] };
await DotStorage.set("records", records);
```

| API | 用途 |
| --- | --- |
| `get(key)` | 读取 JSON 值，键缺失时返回 `null` |
| `set(key, value)` | 写入 JSON 值。等待 Promise 完成后再提示用户保存成功 |
| `remove(key)` | 删除一个键；键已缺失时也可成功 |
| `keys()` | 列出本应用存储的键 |

- 只从主页面调用这套接口。键为 1–240 字符的字符串，不含控制字符。值必须为标准 JSON，嵌套最多 32 层。单应用上限 4 MiB，所有应用合计 32 MiB，按 UTF-8 序列化体积计。
- 要处理读写失败并显示可理解的提示。重要修改应及时保存，避免依赖关闭页面时的异步写入。IndexedDB 和 localStorage 只适合可重建的缓存或临时状态，控制台备份不会导出这些存储。大体积附件不属于当前统一数据接口。
- 更新现有应用时，沿用原 ID 和现有业务数据键。常规更新递增清单版本。只有我明确要求同版本重新打包时才沿用版本号。先从我提供的旧安装包或清单确认 ID 和版本；缺少关键信息时先向我确认。
- 业务数据结构用独立的版本字段记录。升级时读取旧格式并按需迁移，验证结果后再保存，避免用默认值静默覆盖旧数据。迁移应可重复执行并能处理空数据。新版本安装后，正在运行的旧页面会停止，原标签从新版本的清单入口重新启动。
- 完整或单应用备份由控制台生成。备份包含所选应用的资源文件，以及用户选择包含的 DotStorage 数据。恢复后应用要能够读取对应备份版本的数据。

## 文件导出

- 应用主页面可以用 `<a download>` 保存 Blob URL，例如 Canvas PNG 或录制好的视频。普通保存写入平板的下载目录，页面可监听 `dotfiledownload` 事件处理结果。
- 主页面也可以调用 `DotFiles.save(data, {name, mimeType, saveAs})`。数据支持 `Blob`、`File`、`ArrayBuffer` 和 TypedArray。默认写入下载目录，`saveAs: true` 打开系统保存对话框。
- PNG、WebM、已有 MP4 以及其他文档和文本可按原始字节保存。将文件扩展名与内容及 MIME 对应。普通 HTTP/HTTPS 下载由 APK 处理。
- 录制时可用 `MediaRecorder` 输出 WebM。将 WebM Blob 交给 `DotFiles.save(blob, {name: "recording.mp4", transcodeToMp4: true})`，宿主会用 Media3 在后台生成 H.264 MP4，原录制有音轨时输出 AAC。Blob 下载链接可以使用 `download="recording.mp4"` 或 `data-dot-transcode="mp4"` 请求转码。
- Promise 和事件的 `detail` 使用同一结果结构。成功时返回 `{status: "saved", name, size}`，取消时返回 `{status: "cancelled"}`，失败时返回 `{status: "failed", error}`。单个文件上限 2 GiB，同一时间处理一次导出或网络下载。使用与文件内容匹配的扩展名和 MIME 类型。

## 交付前检查

- 解压后根目录直接出现 `dot-app.json`，名称、ID、版本、入口、图标和路径均有效。打开入口后，脚本、样式和资源能正确加载。
- 关闭网络后，核心功能仍可使用。横屏和竖屏下主要控件都可见、可操作，输入和滚动正常。
- 如果应用保存数据，验证关闭并重新打开后数据可读，并处理模拟的存储错误。如果是更新包，用旧版本保存的数据验证新版的读取或迁移。
- 若没有 Dot控制台或平板可供测试，可以验证 .destiny 容器、静态页面和本地逻辑，并明确标出尚未做过的 WebView、安装和升级验证。

## 我的需求

功能、数据、操作流程和样式以我随这份提示词提供的描述为准。如果是已有应用的更新，我会同时提供旧安装包或清单。
