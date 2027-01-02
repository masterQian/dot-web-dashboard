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
cargo tauri build --bundles nsis
```

生成的 EXE 在 `windows/target/release/`，NSIS 安装器在 `windows/target/release/bundle/nsis/`。应用包、业务数据、设置和 WebView2 登录资料保存在 `%LOCALAPPDATA%\personal.dot.dashboard`。

## Android 工程

用 Android Studio 打开 `android/`。Gradle Wrapper、应用模块及本机 `local.properties` 都位于该目录下。
