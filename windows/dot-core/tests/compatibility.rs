use dot_core::{LinkSite, Store};
use serde_json::json;
use std::{fs::File, io::Write, path::Path};
use zip::{ZipWriter, write::SimpleFileOptions};

const ID: &str = "personal.dot.sample-notes";

fn write_package(path: &Path, version: u32) {
    let mut manifest: serde_json::Value =
        serde_json::from_str(include_str!("../../../examples/notes/dot-app.json")).unwrap();
    manifest["version"] = json!(version);
    let mut archive = ZipWriter::new(File::create(path).unwrap());
    for (name, data) in [
        ("dot-app.json", manifest.to_string().into_bytes()),
        (
            "index.html",
            include_bytes!("../../../examples/notes/index.html").to_vec(),
        ),
        (
            "icon.svg",
            include_bytes!("../../../examples/notes/icon.svg").to_vec(),
        ),
        (
            "notes.js",
            include_bytes!("../../../examples/notes/notes.js").to_vec(),
        ),
        (
            "style.css",
            include_bytes!("../../../examples/notes/style.css").to_vec(),
        ),
    ] {
        archive
            .start_file(name, SimpleFileOptions::default())
            .unwrap();
        archive.write_all(&data).unwrap();
    }
    archive.finish().unwrap();
}

#[test]
fn install_update_and_exchange_android_backup() {
    let temp = tempfile::tempdir().unwrap();
    let input = temp.path().join("attachment.bin");
    let old = temp.path().join("old.destiny");
    let backup = temp.path().join("backup.destiny");
    let root = temp.path().join("first");
    let mut store = Store::open(root.clone()).unwrap();
    write_package(&input, 1);
    write_package(&old, 1);
    let preview = store.probe_download(&input).unwrap().unwrap();
    store.install(preview, "/* sdk */").unwrap();
    store
        .storage(
            ID,
            &json!({"method":"set","key":"note","value":{"text":"保留"}}),
        )
        .unwrap();
    write_package(&input, 2);
    store
        .install(store.prepare(&input, false).unwrap(), "/* sdk */")
        .unwrap();
    assert!(
        store
            .install(store.prepare(&old, false).unwrap(), "")
            .is_err()
    );
    assert_eq!(store.get(ID).unwrap().manifest.version, 2);
    store.export(&backup, None, true).unwrap();
    assert!(store.probe_download(&backup).unwrap().is_none());
    drop(store);
    let mut reopened = Store::open(root).unwrap();
    assert_eq!(
        reopened
            .storage(ID, &json!({"method":"get","key":"note"}))
            .unwrap()["text"],
        "保留"
    );
    let mut target = Store::open(temp.path().join("second")).unwrap();
    target
        .install(target.prepare(&backup, true).unwrap(), "/* sdk */")
        .unwrap();
    assert_eq!(
        target
            .storage(ID, &json!({"method":"get","key":"note"}))
            .unwrap()["text"],
        "保留"
    );
    assert!(
        target
            .directory(target.get(ID).unwrap())
            .join("_dot/storage.js")
            .exists()
    );
}

#[test]
fn link_rename_is_backed_up_and_reimport_retains_name() {
    let temp = tempfile::tempdir().unwrap();
    let site = LinkSite {
        url: "https://example.com/notes?q=test".into(),
        name: "网页".into(),
        pwa: None,
    };
    let icon = include_bytes!("../../../android/app/src/main/assets/website-link.svg");
    let mut store = Store::open(temp.path().join("first")).unwrap();
    let id = store.save_link(site.clone(), icon, "svg").unwrap();
    store.rename(&id, "我的网页").unwrap();
    assert_eq!(store.save_link(site, icon, "svg").unwrap(), id);
    let output = temp.path().join("link.destiny");
    store.export(&output, Some(&id), false).unwrap();
    let mut target = Store::open(temp.path().join("other")).unwrap();
    target
        .install(target.prepare(&output, false).unwrap(), "")
        .unwrap();
    assert_eq!(target.get(&id).unwrap().manifest.name, "我的网页");
}
