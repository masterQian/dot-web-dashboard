# Dot 控制台

Dot 控制台用平台 WebView 运行离线网页应用和在线站点。两个平台使用同一份 [.destiny 应用包和网页接口规范](PROMPT.md)，根目录的 [示例](examples) 可用于验证打包兼容性。

| 目录 | 宿主 | 运行环境 |
| --- | --- | --- |
| `android/` | Kotlin 和 Android System WebView | Android 10 及以上 |
| `windows/` | Rust、Tauri 2 和 WebView2 | Windows 11，已安装 WebView2 Runtime |

## Windows 构建

在 PowerShell 中执行以下命令。开发机需要 Rust MSVC 工具链和 Tauri 2 CLI。

```powershell
Set-Location windows
cargo test -p dot-core
cargo tauri build --no-bundle
```

生成的 EXE 在 `windows/target/release/`。应用包、业务数据、设置和 WebView2 登录资料保存在 `%LOCALAPPDATA%\personal.dot.dashboard`。交付文件为 `output/dot-web-dashboard-windows.exe` 和 `output/dot-web-dashboard-android.apk`。

## GitHub 云备份

在内置「GitHub → 配置私有仓库」中填写 `所有者/仓库名` 和 Fine-grained PAT。浏览和下载需要 **Contents → Read** 权限。通过应用管理上传备份还需要 **Contents → Read and write** 权限。Windows 使用本机凭据管理器，Android 使用 Android Keystore 保护本机凭据。

内置「GitHub」按包名浏览云端应用，可以查看应用包版本、读取最近十条用户数据备份，也可以下载应用包并选择其中一条备份随包导入。下载后会显示本地安装或恢复确认。

应用卡片底部的「管理」可导入和导出单应用 `.destiny`，也可选择最近十条云备份中的任意一条来覆盖该应用的本机数据。不同设备填写同一个仓库即可手动传递备份。

- `dot-console/v1/apps/<应用ID>/backups/` 保存每次备份的用户数据 JSON。
- `dot-console/v1/apps/<应用ID>/packages/` 保存按应用 ID 和版本命名的 `.destiny` 包。同版本的云端包保留原文件。

## Android 工程

用 Android Studio 打开 `android/`。Gradle Wrapper、应用模块及本机 `local.properties` 都位于该目录下。

## 标签页

在标签栏拖动可以排序，拖入内容区可以开启双栏、交换两栏或替换落点所在的标签页。触屏上长按标签后再拖动。拖动中间分割线调整宽度，双击分割线返回单栏。
