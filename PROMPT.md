# Dot控制台APP制作教程

你负责根据我提供的需求制作离线网页应用，并交付可直接导入 Android 和 Windows **Dot 控制台** 的 `.destiny` 安装包。以本文件为实现、打包、数据兼容和验收标准。应用只负责自己的页面、业务逻辑和数据。

## 交付指令

1. 完成可运行的静态网页项目，实际生成并附上可下载的 `应用名-v版本号.destiny`。内部使用标准 ZIP 容器，根目录直接包含 `dot-app.json` 和项目文件。交付真实二进制附件，可用 `application/octet-stream` 或 `application/vnd.dotconsole.destiny`。最终文件名只有一个 `.destiny` 扩展名。
2. 将 HTML、CSS、JavaScript、图片、图标、初始数据、字体和第三方库一并打包。用户可在 Dot 控制台选择「导入文件」，也可在 Android 上通过「打开方式」或「分享」交给 Dot 控制台。控制台内接管附件下载时，会检查文件内容并在识别为有效应用包后显示安装或更新确认。
3. 回复中列出应用名称、应用 ID、版本号、可下载的附件和最简操作。分别说明实际完成的测试和仍需验证的平台或场景。无法生成文件时如实说明。
4. 默认交付仅包含应用本身的安装包。示例或初始数据可以随资源打包，用户自己的数据通过下文的本地或 GitHub 备份流程传递。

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

| 字段                | 规则                                                                                         |
| ----------------- | ------------------------------------------------------------------------------------------ |
| `manifestVersion` | 固定为数字 `1`                                                                                  |
| `id`              | 稳定唯一的点分 ID，至少两段，每段以小写英文字母开头，其余字符可用小写字母、数字和连字符，总长不超过 120 字符。更新必须沿用旧 ID。`dot.builtin.` 是保留前缀 |
| `name`            | 控制台显示名称，1–80 个字符                                                                           |
| `version`         | 1 到 2147483647 的整数。同版本可覆盖，高版本可升级，低版本会被拒绝。首次发布通常用 `1`                                       |
| `entry`           | 指向真实存在的包内 HTML 文件的相对路径，可位于子目录。使用 `.html` 或 `.htm`                                          |
| `icon`            | 指向真实存在的包内 PNG、WebP、JPEG 或 SVG 文件的相对路径，最大 1 MiB，建议用正方形图标                                    |

- ZIP 最大 128 MiB，解压后总量最大 512 MiB，最多 10,000 个条目，单文件最大 128 MiB。根目录清单最大 16 KiB。
- 文件路径使用 `/`，最多 24 层，最长 512 字符，每段最多 240 个 UTF-8 字节。禁止绝对路径、空路径段、`.`、`..`、反斜杠、控制字符及 `:`、`%`、`?`、`#`。引用的大小写必须与包内文件一致，禁止仅靠大小写区分的重复路径。根目录 `_dot/` 留给控制台提供的 SDK。
- 用相对路径引用打包资源。清单路径相对 ZIP 根目录，页面里的相对 URL 以相应的 HTML、CSS 或 JS 模块所在位置为准。HTML、CSS、JS 和 JSON 均使用 UTF-8。

## 运行环境与界面

- 目标环境为 Android 10 及以上的 Android System WebView，以及 Windows 11 的 WebView2。每个离线应用在设备上有独立、稳定的本地 HTTPS 来源。使用相对 URL 加载资源，避免写死主机名。可用本地静态文件、ES Modules 和同源 `fetch()`，例如 `fetch("./data/catalog.json")`。
- 访问网络遵循浏览器的跨域规则。核心离线功能所需的资源要随包分发。避免依赖 `eval`、Service Worker 或本地文件系统权限。需要 Worker 时可使用 `blob:` Worker。
- 兼顾平板触屏与 Windows 鼠标键盘。设置 viewport，例如 `width=device-width, initial-scale=1`，主要触控目标至少 44 CSS px。布局应适应横竖屏、窗口缩放和双栏中的窄视口。检查滚动、软键盘、明暗主题和键盘焦点。
- 单页应用优先使用 Hash 路由，例如 `index.html#/settings`。多页应用可导航到包内实际存在的 HTML。避免依赖服务器回退的 History 路由。
- 切换标签或回到控制台后，页面实例可能继续存在；关闭进程再启动时，控制台也可能恢复上次地址。启动逻辑应从持久存储重建业务状态。

### 在线网页和 PWA

- 已有在线站点可按需求交付 HTTPS URL 和同源 Web App Manifest。提供稳定的 `id`、`name`、`icons`、`start_url`、`scope` 和 `display`。网页链接和 PWA 在原网站来源下运行，网站自行实现并验证离线缓存。
- 网页链接和 PWA 无法调用 `DotStorage` 或 `DotFiles`。备份可以带走条目和启动信息，站点登录态、Cookie、IndexedDB 和 Cache Storage 仍由站点及 WebView 管理。需要下文的 DotStorage 数据流转时，按本规范交付离线 `.destiny`。

## 数据保存与应用更新

需要持久保存、备份和恢复的业务数据统一存入异步 `DotStorage`。先加载控制台提供的 SDK，再加载应用脚本。

```html
<script src="/_dot/storage.js"></script>
<script type="module" src="./js/app.js"></script>
```

```javascript
const saved = await DotStorage.get("records");
const records = saved ?? { schema: 1, items: [] };

async function saveItems(items) {
    await DotStorage.set("records", { ...records, items });
    // 在 Promise 成功后显示已保存。
}
```

| API               | 用途                              |
| ----------------- | ------------------------------- |
| `get(key)`        | 读取 JSON 值，键缺失时返回 `null`         |
| `set(key, value)` | 写入 JSON 值，等待 Promise 完成后再提示保存成功 |
| `remove(key)`     | 删除一个键；键已缺失时也可成功                 |
| `keys()`          | 列出本应用存储的键                       |

- 只在应用主页面调用 SDK。键为 1–240 字符的字符串，不含控制字符。值必须是标准 JSON，嵌套最多 32 层。单应用上限 4 MiB，所有应用合计 32 MiB，按 UTF-8 序列化体积计。
- 启动时先等待读取，再初始化数据或启用自动保存。区分键缺失和读取失败。读取失败时提示或允许重试，避免将默认值写回覆盖原数据。重要修改及时保存，处理写入失败，避免依赖关页时的异步写入。
- 跨设备备份只携带 DotStorage 中的数据。IndexedDB、localStorage 和 Cache Storage 适合可重建的缓存。设备绝对路径、Blob URL 和临时文件在另一台设备上可能无效；引用随包文件时保存包内相对路径。大体积附件通过业务文件流程单独传递。
- 更新应用前，从旧安装包或清单确认 ID 和版本。沿用原 ID 和现有业务数据键，每次正式更新递增清单版本。云端应用包按应用 ID 和版本保存，已有版本会保留原包；要分发修改后的应用就发布新版本。缺少原 ID 或版本时先向用户确认。
- 用独立的 `schema` 等字段记录业务数据结构版本。应用升级和从备份恢复后都可能读到旧数据。启动时校验并按需迁移，迁移应可重复执行、兼容空数据，成功后再写回。遇到未来版本或无法识别的数据时提示用户并保留原记录。安装、更新或数据恢复后页面可能重新加载，应从 DotStorage 重建状态。

## 本地导入导出与跨设备流转

用户可在应用卡片的「管理 → 本地」选择三种导入或导出。导入时用与选项和当前应用 ID 相符的文件。

| 类型       | 文件                                                                       | 适用场景与导入效果                                        |
| -------- | ------------------------------------------------------------------------ | ------------------------------------------------ |
| 应用包      | `.destiny`，ZIP 根目录有 `dot-app.json`                                       | 开发智能体的默认交付物。安装或更新应用，保留该 ID 已有的 DotStorage 数据     |
| 用户数据     | `.json`，`format: "dot-dashboard-data"`、`version: 1`，`apps` 对象按应用 ID 保存数据 | 离线转移单个已安装应用的数据。恢复时整体覆盖该 ID 的 DotStorage，应用版本保持原样 |
| 应用包＋用户数据 | `.destiny`，`dot-dashboard-backup` v1 容器                                  | 完整迁移单个应用。恢复时覆盖包和数据，仍遵守禁止降级的规则                    |

**使用 GitHub 在设备之间传递。** 用户在各设备的内置「GitHub」配置同一个私有仓库，源设备在该应用的「管理」中备份当前数据，云端缺少当前版本时会同时保存应用包。目标设备有两种用法。

- 应用已安装时，在该应用的「管理」中从最近十条云备份中选一条恢复。适合只传数据。
- 应用尚未安装或需要更新时，在内置「GitHub」按应用 ID 查看包版本、只读查看用户数据备份，选择只下载应用包，或携带指定备份一起下载。下载后确认安装、更新或恢复。

云端流程由用户主动触发。恢复会用所选快照整体覆盖该应用的数据。应用内无需实现 GitHub 自动同步、冲突合并或重复的备份上传功能。GitHub 令牌由内置「GitHub」保管；应用不得收集令牌、把凭据打入安装包、直接读写备份仓库，或将密钥、登录态和其他不应随业务数据备份的信息写入 DotStorage。

## 应用内业务文件

仅当需求需要导入或导出 CSV、JSON、图片或视频等业务文件时，才在网页中提供相应功能。业务文件应有明确的格式和标签。Dot 应用安装包及 DotStorage 备份使用前文的控制台流程。

- 用户主动导入时可用 `<input type="file">` 读取其选中的 `File`。`accept` 用来提示格式，代码仍须验证文件内容、大小和结构。取消选择或解析失败时保留现有数据。
- 主页面可以用 `<a download>` 保存 Blob URL，普通保存写入设备的下载目录，页面可监听 `dotfiledownload` 事件处理结果。
- 主页面也可以调用 `DotFiles.save(data, {name, mimeType, saveAs})`。数据支持 `Blob`、`File`、`ArrayBuffer` 和 TypedArray。默认写入下载目录，`saveAs: true` 打开系统保存对话框。使扩展名、文件内容和 MIME 类型匹配。
- 录制时可用 `MediaRecorder` 输出 WebM。需要 MP4 时，用 `DotFiles.save(blob, {name: "recording.mp4", transcodeToMp4: true})` 请求转码。Blob 下载链接也可使用 `download="recording.mp4"` 或 `data-dot-transcode="mp4"`。转码取决于设备编解码能力，处理失败结果，并保留导出原始 WebM 的选项。
- Promise 和事件的 `detail` 使用同一结果结构。成功为 `{status: "saved", name, size}`，取消为 `{status: "cancelled"}`，失败为 `{status: "failed", error}`。单文件上限 2 GiB，应用端应等待当前导出完成后再开始下一次。

## 交付前检查

- 解压后根目录直接出现 `dot-app.json`。名称、ID、版本、入口、图标和路径均有效。打开入口后，打包资源可以正常加载。
- 关闭网络后，核心功能仍可用。在横屏、竖屏和窄视口验证主要控件、输入和滚动，检查桌面键盘操作。
- 应用保存数据时，验证关闭重开后仍可读取，模拟读写失败并确认原数据不会被清空。更新应用时，用旧版本的数据测试升级，再用一份旧备份测试恢复后的读取或迁移。仅更新应用包要保留原数据；恢复备份后要显示所选备份中的数据。
- 实际验证过 GitHub 跨设备恢复时，说明源设备、目标设备和所选应用包与数据。没有目标 WebView 或其他设备时，可验证 `.destiny` 容器、静态页面和业务逻辑，并如实列出仍需测试的安装、恢复或平台行为。

## 我的需求

功能、数据、操作流程和样式以我随这份提示词提供的描述为准。如果是已有应用的更新，我会同时提供旧安装包或清单。
