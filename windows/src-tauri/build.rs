fn main() {
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(
        tauri_build::AppManifest::new().commands(&["console", "layout", "read_icon"]),
    ))
    .expect("build Tauri resources");
}
