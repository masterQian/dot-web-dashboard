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

#[test]
fn local_transfer_keeps_package_and_user_data_independent() {
    let temp = tempfile::tempdir().unwrap();
    let initial = temp.path().join("v1.destiny");
    let package = temp.path().join("package.destiny");
    let data = temp.path().join("data.json");
    let both = temp.path().join("backup.destiny");
    write_package(&initial, 1);
    write_package(&package, 2);
    let mut store = Store::open(temp.path().join("store")).unwrap();
    store
        .install(store.prepare(&initial, false).unwrap(), "")
        .unwrap();
    store
        .storage(ID, &json!({"method":"set","key":"note","value":"备份数据"}))
        .unwrap();
    store.export_data_file(&data, ID).unwrap();
    store.export(&both, Some(ID), true).unwrap();
    let combined = store.prepare(&both, false).unwrap();
    assert!(combined.require_local_package(ID, true).is_ok());
    assert!(combined.require_local_package(ID, false).is_err());
    assert!(combined.require_local_package("other.app", true).is_err());

    store
        .storage(ID, &json!({"method":"set","key":"note","value":"本机数据"}))
        .unwrap();
    let pending = store.prepare(&package, false).unwrap();
    assert!(pending.require_local_package(ID, true).is_err());
    pending.require_local_package(ID, false).unwrap();
    store.install(pending, "").unwrap();
    let read = json!({"method":"get","key":"note"});
    assert_eq!(store.storage(ID, &read).unwrap(), "本机数据");

    let bytes = std::fs::read(data).unwrap();
    let restore = store.prepare_user_data(ID, &bytes).unwrap();
    assert!(restore.require_local_package(ID, true).is_err());
    store.install(restore, "").unwrap();
    assert_eq!(store.get(ID).unwrap().manifest.version, 2);
    assert_eq!(store.storage(ID, &read).unwrap(), "备份数据");
}

#[test]
fn cloud_package_checks_identity_and_can_install_with_selected_data() {
    let temp = tempfile::tempdir().unwrap();
    let package = temp.path().join("cloud.destiny");
    write_package(&package, 2);
    let mut target = Store::open(temp.path().join("new-device")).unwrap();
    let other = serde_json::to_vec(&json!({
        "format":"dot-dashboard-data", "version":1, "apps":{"other.app":{"note":"wrong"}}
    }))
    .unwrap();
    let data = serde_json::to_vec(&json!({
        "format":"dot-dashboard-data", "version":1, "apps":{(ID):{"note":"selected"}}
    }))
    .unwrap();
    let prepare = || target.prepare(&package, false).unwrap();
    assert!(prepare().with_cloud_backup("other.app", 2, None).is_err());
    assert!(prepare().with_cloud_backup(ID, 3, None).is_err());
    assert!(prepare().with_cloud_backup(ID, 2, Some(&other)).is_err());
    let combined = prepare().with_cloud_backup(ID, 2, Some(&data)).unwrap();
    target.install(combined, "").unwrap();
    assert_eq!(target.get(ID).unwrap().manifest.version, 2);
    assert_eq!(
        target
            .storage(ID, &json!({"method":"get","key":"note"}))
            .unwrap(),
        "selected"
    );
}
