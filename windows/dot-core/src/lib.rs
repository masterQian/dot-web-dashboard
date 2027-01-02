use anyhow::{Context, Result, bail, ensure};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    fs::{self, File},
    io::{self, Read, Seek, Write},
    path::{Path, PathBuf},
};
use tempfile::{NamedTempFile, TempDir};
use url::Url;
use zip::{ZipArchive, ZipWriter, write::SimpleFileOptions};

const MIB: u64 = 1024 * 1024;
const MAX_ARCHIVE: u64 = 128 * MIB;
const MAX_BACKUP: u64 = 8 * 1024 * MIB;
const MANIFEST: &str = "dot-app.json";
const BACKUP: &str = "dot-backup.json";
const DATA: &str = "data.json";
const BUILTIN: &str = "dot.builtin.";
const LINK: &str = "dot.link.";

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Manifest {
    pub manifest_version: u32,
    pub id: String,
    pub name: String,
    pub version: u32,
    pub entry: String,
    pub icon: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pwa_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pwa_scope: Option<String>,
}

impl Manifest {
    pub fn kind(&self) -> &'static str {
        if self.id.starts_with(BUILTIN) {
            "builtIn"
        } else if self.pwa_id.is_some() {
            "pwa"
        } else if self.url.is_some() {
            "link"
        } else {
            "package"
        }
    }

    pub fn title(&self, name: &str) -> Self {
        Self {
            name: name.to_owned(),
            ..self.clone()
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Installed {
    pub manifest: Manifest,
    object: String,
}

type Records = BTreeMap<String, BTreeMap<String, Value>>;

#[derive(Clone, Default, Serialize, Deserialize)]
#[serde(default)]
struct Database {
    installed: BTreeMap<String, Installed>,
    records: Records,
    preferences: Value,
}

pub struct Store {
    root: PathBuf,
    db: Database,
}

pub struct Prepared {
    items: Vec<Staged>,
    records: Option<Records>,
}

impl Prepared {
    pub fn with_cloud_backup(
        mut self,
        id: &str,
        version: u32,
        data: Option<&[u8]>,
    ) -> Result<Self> {
        self.require_local_package(id, false)?;
        ensure!(
            self.items[0].manifest.version == version,
            "云端文件的应用版本与文件名不一致"
        );
        if let Some(data) = data {
            self.records = Some(single_app_records(id, data)?);
        }
        Ok(self)
    }

    pub fn require_local_package(&self, id: &str, include_data: bool) -> Result<()> {
        ensure!(self.items.len() == 1, "请选择包含一个应用包的文件");
        self.require_single_app(Some(id))?;
        if include_data {
            ensure!(
                self.records
                    .as_ref()
                    .is_some_and(|records| records.contains_key(id)),
                "请选择包含应用包和用户数据的 .destiny 文件"
            );
        } else {
            ensure!(self.records.is_none(), "请选择仅包含应用包的 .destiny 文件");
        }
        Ok(())
    }

    pub fn require_single_app(&self, expected: Option<&str>) -> Result<()> {
        let mut ids = self
            .items
            .iter()
            .map(|item| item.manifest.id.as_str())
            .chain(
                self.records
                    .iter()
                    .flat_map(|records| records.keys().map(String::as_str)),
            );
        let first = ids.next().context("此文件不含应用或用户数据")?;
        ensure!(ids.all(|id| id == first), "请选择单个应用的 .destiny 文件");
        ensure!(
            expected.is_none_or(|id| id == first),
            "这个文件属于其他应用，无法覆盖当前应用"
        );
        Ok(())
    }
}

struct Staged {
    manifest: Manifest,
    directory: TempDir,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportPreview {
    apps: Vec<Manifest>,
    versions: BTreeMap<String, u32>,
    restore: bool,
    records: usize,
}

impl Store {
    pub fn open(root: PathBuf) -> Result<Self> {
        fs::create_dir_all(root.join("objects"))?;
        let db: Database = match File::open(root.join("catalog.json")) {
            Ok(file) => serde_json::from_reader(file).context("控制台数据无法读取")?,
            Err(error) if error.kind() == io::ErrorKind::NotFound => Database::default(),
            Err(error) => return Err(error.into()),
        };
        let used: HashSet<_> = db
            .installed
            .values()
            .map(|app| app.object.as_str())
            .collect();
        for entry in fs::read_dir(root.join("objects"))?.flatten() {
            let name = entry.file_name();
            if name.to_string_lossy().starts_with("package-")
                && !used.contains(name.to_string_lossy().as_ref())
            {
                let _ = fs::remove_dir_all(entry.path());
            }
        }
        Ok(Self { root, db })
    }

    pub fn list(&self) -> impl Iterator<Item = &Installed> {
        self.db.installed.values()
    }

    pub fn get(&self, id: &str) -> Option<&Installed> {
        self.db.installed.get(id)
    }

    pub fn directory(&self, installed: &Installed) -> PathBuf {
        self.root.join("objects").join(&installed.object)
    }

    pub fn preferences(&self) -> &Value {
        &self.db.preferences
    }

    pub fn set_preferences(&mut self, preferences: Value) -> Result<()> {
        ensure!(
            serde_json::to_vec(&preferences)?.len() <= 256 * 1024,
            "控制台设置超过大小限制"
        );
        let mut next = self.db.clone();
        next.preferences = preferences;
        self.commit(next)
    }

    pub fn prepare(&self, path: &Path, allow_legacy: bool) -> Result<Prepared> {
        let file = File::open(path)?;
        let size = file.metadata()?.len();
        ensure!((1..=MAX_BACKUP).contains(&size), "文件大小无效");
        if allow_legacy && size <= 40 * MIB {
            let mut reader = io::BufReader::new(File::open(path)?);
            if io::BufRead::fill_buf(&mut reader)?.first() == Some(&b'{') {
                return Ok(Prepared {
                    items: vec![],
                    records: Some(read_records(reader)?),
                });
            }
        }
        let archive = ZipArchive::new(file).context("文件不是有效的 Dot 网页应用包或备份")?;
        if archive.index_for_name(MANIFEST).is_none() && archive.index_for_name(BACKUP).is_some() {
            return self.prepare_backup(archive);
        }
        ensure!(size <= MAX_ARCHIVE, "网页应用包超过 128 MiB");
        Ok(Prepared {
            items: vec![self.extract(archive)?],
            records: None,
        })
    }

    pub fn probe_download(&self, path: &Path) -> Result<Option<Prepared>> {
        let file = File::open(path)?;
        if file.metadata()?.len() > MAX_ARCHIVE {
            return Ok(None);
        }
        let Ok(archive) = ZipArchive::new(file) else {
            return Ok(None);
        };
        if archive.index_for_name(MANIFEST).is_none() {
            return Ok(None);
        }
        Ok(self.extract(archive).ok().map(|item| Prepared {
            items: vec![item],
            records: None,
        }))
    }

    fn prepare_backup(&self, mut archive: ZipArchive<File>) -> Result<Prepared> {
        ensure!(archive.len() <= 10002, "备份条目过多");
        let header: Value = serde_json::from_reader(archive.by_name(BACKUP)?.take(4097))?;
        ensure!(
            header == json!({"format": "dot-dashboard-backup", "version": 1}),
            "备份格式或版本无效"
        );
        let records = read_records(archive.by_name(DATA)?)?;
        let mut items = Vec::new();
        let mut seen = HashSet::new();
        let mut total = 0;
        for index in 0..archive.len() {
            let mut entry = archive.by_index(index)?;
            let name = entry.name().to_owned();
            ensure!(seen.insert(name.clone()), "备份有重复条目");
            if name == BACKUP || name == DATA {
                continue;
            }
            let id = name
                .strip_prefix("apps/")
                .and_then(|name| name.strip_suffix(".zip"))
                .context("备份中存在无效条目")?;
            validate_id(id)?;
            let size = entry.size();
            total += size.min(MAX_BACKUP);
            ensure!(
                (1..=MAX_ARCHIVE).contains(&size) && total <= MAX_BACKUP,
                "备份超过大小限制"
            );
            let mut package = NamedTempFile::new_in(self.root.join("objects"))?;
            copy_exact(&mut entry, package.as_file_mut(), size)?;
            let item = self.extract(ZipArchive::new(package.reopen()?)?)?;
            ensure!(item.manifest.id == id, "备份内的应用 ID 不一致");
            items.push(item);
        }
        Ok(Prepared {
            items,
            records: Some(records),
        })
    }

    fn extract<R: Read + Seek>(&self, mut archive: ZipArchive<R>) -> Result<Staged> {
        ensure!((1..=10000).contains(&archive.len()), "ZIP 条目数量无效");
        let directory = tempfile::Builder::new()
            .prefix("package-")
            .tempdir_in(self.root.join("objects"))?;
        let mut entries = HashSet::new();
        let mut spelling = HashMap::new();
        let mut remaining = 512 * MIB;
        for index in 0..archive.len() {
            let mut entry = archive.by_index(index)?;
            let is_dir = entry.is_dir();
            let name = entry.name().trim_end_matches('/').to_owned();
            validate_path(&name)?;
            let lower = name.to_lowercase();
            ensure!(
                lower != "_dot" && !lower.starts_with("_dot/") && entries.insert(lower),
                "ZIP 中有重复或保留路径"
            );
            ensure!(!entry.is_symlink(), "ZIP 中存在符号链接");
            for end in name
                .match_indices('/')
                .map(|(index, _)| index)
                .chain(std::iter::once(name.len()))
            {
                let prefix = &name[..end];
                let existing = spelling
                    .entry(prefix.to_lowercase())
                    .or_insert_with(|| prefix.to_owned());
                ensure!(existing == prefix, "ZIP 路径大小写不一致");
            }
            let output = directory.path().join(&name);
            let size = entry.size();
            if is_dir {
                ensure!(size == 0, "ZIP 目录含有数据");
                fs::create_dir_all(output)?;
            } else {
                let limit = if name == MANIFEST {
                    16 * 1024
                } else {
                    MAX_ARCHIVE
                };
                ensure!(size <= limit.min(remaining), "ZIP 解压体积超过限制");
                remaining -= size;
                fs::create_dir_all(output.parent().context("包内路径无效")?)?;
                let mut writer = File::options().write(true).create_new(true).open(output)?;
                copy_exact(&mut entry, &mut writer, size)?;
            }
        }
        ensure!(
            entries.contains(MANIFEST)
                && spelling.get(MANIFEST).is_some_and(|name| name == MANIFEST),
            "ZIP 根目录缺少 dot-app.json"
        );
        let manifest: Manifest =
            serde_json::from_reader(File::open(directory.path().join(MANIFEST))?)?;
        validate_manifest(&manifest, directory.path(), &spelling)?;
        Ok(Staged {
            manifest,
            directory,
        })
    }

    pub fn preview(&self, prepared: &Prepared) -> ImportPreview {
        ImportPreview {
            apps: prepared
                .items
                .iter()
                .map(|item| item.manifest.clone())
                .collect(),
            versions: prepared
                .items
                .iter()
                .filter_map(|item| {
                    let id = &item.manifest.id;
                    self.get(id)
                        .map(|installed| (id.clone(), installed.manifest.version))
                })
                .collect(),
            restore: prepared.records.is_some(),
            records: prepared.records.as_ref().map(BTreeMap::len).unwrap_or(0),
        }
    }

    pub fn install(&mut self, prepared: Prepared, sdk: &str) -> Result<Vec<String>> {
        let mut next = self.db.clone();
        let mut changed = HashSet::new();
        for item in &prepared.items {
            let id = &item.manifest.id;
            if let Some(current) = self.get(id) {
                ensure!(
                    item.manifest.version >= current.manifest.version,
                    "导入版本不得低于已安装版本"
                );
            }
            let object = item
                .directory
                .path()
                .file_name()
                .and_then(|part| part.to_str())
                .context("暂存路径无效")?;
            if item.manifest.kind() == "package" {
                fs::create_dir(item.directory.path().join("_dot"))?;
                fs::write(item.directory.path().join("_dot/storage.js"), sdk)?;
            }
            next.installed.insert(
                id.clone(),
                Installed {
                    manifest: item.manifest.clone(),
                    object: object.to_owned(),
                },
            );
            changed.insert(id.clone());
        }
        if let Some(records) = prepared.records {
            changed.extend(records.keys().cloned());
            next.records.extend(records);
            validate_records(&next.records)?;
        }
        self.commit(next)?;
        for item in prepared.items {
            let _ = item.directory.keep();
        }
        Ok(changed.into_iter().collect())
    }

    pub fn save_link(
        &mut self,
        site: LinkSite,
        icon: &[u8],
        icon_extension: &str,
    ) -> Result<String> {
        let url = website(&site.url)?;
        let current_id = link_id(&url);
        let legacy_id = format!("{LINK}site-{}", digest(&site.url));
        let (id, pwa_id, pwa_scope) = if let Some(pwa) = site.pwa {
            let identity = website(&pwa.id)?;
            let scope = website(&pwa.scope)?;
            ensure!(
                same_origin(&url, &identity) && same_origin(&url, &scope),
                "PWA 应用信息无效"
            );
            (
                format!("{LINK}pwa-{}", digest(&pwa.id)),
                Some(pwa.id),
                Some(pwa.scope),
            )
        } else {
            (
                if self.get(&current_id).is_some() || self.get(&legacy_id).is_none() {
                    current_id
                } else {
                    legacy_id
                },
                None,
                None,
            )
        };
        ensure!(
            matches!(icon_extension, "svg" | "png" | "jpg" | "jpeg" | "webp")
                && icon.len() as u64 <= MIB,
            "网站图标无效"
        );
        let name = self
            .get(&id)
            .filter(|_| pwa_id.is_none())
            .map(|app| app.manifest.name.as_str())
            .unwrap_or(&site.name);
        let manifest = Manifest {
            manifest_version: 1,
            id: id.clone(),
            name: validate_name(name)?,
            version: 1,
            entry: "index.html".into(),
            icon: format!("icon.{icon_extension}"),
            url: Some(site.url),
            pwa_id,
            pwa_scope,
        };
        let directory = tempfile::Builder::new()
            .prefix("package-")
            .tempdir_in(self.root.join("objects"))?;
        fs::write(
            directory.path().join(MANIFEST),
            serde_json::to_vec(&manifest)?,
        )?;
        fs::write(
            directory.path().join(&manifest.entry),
            "<!doctype html><meta charset=utf-8><title>网页链接</title>",
        )?;
        fs::write(directory.path().join(&manifest.icon), icon)?;
        self.install(
            Prepared {
                items: vec![Staged {
                    manifest,
                    directory,
                }],
                records: None,
            },
            "",
        )?;
        Ok(id)
    }

    pub fn rename(&mut self, id: &str, name: &str) -> Result<()> {
        let mut next = self.db.clone();
        let item = next.installed.get_mut(id).context("应用未安装")?;
        ensure!(item.manifest.kind() == "link", "只有网页链接可以改名");
        item.manifest = item.manifest.title(&validate_name(name)?);
        self.commit(next)
    }

    pub fn delete(&mut self, id: &str) -> Result<()> {
        let mut next = self.db.clone();
        let removed = next.installed.remove(id).context("应用无法删除")?;
        next.records.remove(id);
        self.commit(next)?;
        if removed.object.starts_with("package-")
            && removed.object.len() <= 128
            && removed
                .object
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
        {
            let _ = fs::remove_dir_all(self.directory(&removed));
        }
        Ok(())
    }

    pub fn storage(&mut self, id: &str, request: &Value) -> Result<Value> {
        ensure!(
            self.get(id)
                .is_some_and(|app| app.manifest.kind() == "package"),
            "本地应用未安装"
        );
        let method = request["method"].as_str().context("未知存储操作")?;
        let existing = self.db.records.get(id);
        if method == "keys" {
            return Ok(json!(
                existing
                    .into_iter()
                    .flat_map(|values| values.keys())
                    .collect::<Vec<_>>()
            ));
        }
        let key = request["key"].as_str().context("数据键无效")?;
        validate_key(key)?;
        if method == "get" {
            return Ok(existing
                .and_then(|values| values.get(key))
                .cloned()
                .unwrap_or(Value::Null));
        }
        let mut next = self.db.clone();
        let values = next.records.entry(id.to_owned()).or_default();
        match method {
            "set" => {
                let value = request.get("value").context("缺少要保存的 JSON 值")?;
                validate_depth(value, 0)?;
                values.insert(key.to_owned(), value.clone());
            }
            "remove" => {
                values.remove(key);
            }
            _ => bail!("未知存储操作"),
        }
        ensure!(
            serde_json::to_vec(values)?.len() as u64 <= 4 * MIB,
            "应用数据超过 4 MiB"
        );
        if values.is_empty() {
            next.records.remove(id);
        }
        ensure!(
            serde_json::to_vec(&next.records)?.len() as u64 <= 32 * MIB,
            "应用数据总量超过 32 MiB"
        );
        self.commit(next)?;
        Ok(Value::Null)
    }

    pub fn export_user_data(&self, id: &str) -> Result<Vec<u8>> {
        ensure!(self.get(id).is_some(), "应用未安装");
        let data = self.db.records.get(id).cloned().unwrap_or_default();
        Ok(serde_json::to_vec(&json!({
            "format": "dot-dashboard-data",
            "version": 1,
            "apps": {(id): data}
        }))?)
    }

    pub fn prepare_user_data(&self, id: &str, payload: &[u8]) -> Result<Prepared> {
        ensure!(self.get(id).is_some(), "应用未安装");
        Ok(Prepared {
            items: vec![],
            records: Some(single_app_records(id, payload)?),
        })
    }

    pub fn export(&self, path: &Path, id: Option<&str>, include_data: bool) -> Result<()> {
        let parent = path.parent().context("导出路径无效")?;
        let mut output = NamedTempFile::new_in(parent)?;
        if let Some(id) = id.filter(|_| !include_data) {
            self.export_package(output.as_file_mut(), self.get(id).context("应用未安装")?)?;
        } else {
            let mut zip = ZipWriter::new(output.as_file_mut());
            let stored = SimpleFileOptions::default();
            zip.start_file(BACKUP, stored)?;
            serde_json::to_writer(
                &mut zip,
                &json!({"format": "dot-dashboard-backup", "version": 1}),
            )?;
            zip.start_file(DATA, stored)?;
            let mut records = if id.is_none() {
                self.db.records.clone()
            } else {
                BTreeMap::new()
            };
            for app in self
                .list()
                .filter(|app| id.is_none_or(|id| id == app.manifest.id))
            {
                let id = &app.manifest.id;
                records.insert(
                    id.clone(),
                    self.db.records.get(id).cloned().unwrap_or_default(),
                );
            }
            serde_json::to_writer(
                &mut zip,
                &json!({"format": "dot-dashboard-data", "version": 1, "apps": records}),
            )?;
            for app in self
                .list()
                .filter(|app| id.is_none_or(|id| id == app.manifest.id))
            {
                let mut package = tempfile::tempfile_in(&self.root)?;
                self.export_package(&mut package, app)?;
                package.rewind()?;
                zip.start_file(format!("apps/{}.zip", app.manifest.id), stored)?;
                io::copy(&mut package, &mut zip)?;
            }
            zip.finish()?;
        }
        output.as_file().sync_all()?;
        output.persist(path)?;
        Ok(())
    }

    pub fn export_data_file(&self, path: &Path, id: &str) -> Result<()> {
        let payload = self.export_user_data(id)?;
        let mut output = NamedTempFile::new_in(path.parent().context("导出路径无效")?)?;
        output.write_all(&payload)?;
        output.as_file().sync_all()?;
        output.persist(path)?;
        Ok(())
    }

    fn export_package(&self, output: &mut File, app: &Installed) -> Result<()> {
        let mut zip = ZipWriter::new(output);
        let options =
            SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
        zip.start_file(MANIFEST, options)?;
        serde_json::to_writer(&mut zip, &app.manifest)?;
        let root = self.directory(app);
        write_assets(&mut zip, &root, &root, options)?;
        zip.finish()?;
        Ok(())
    }

    fn commit(&mut self, db: Database) -> Result<()> {
        let mut file = NamedTempFile::new_in(&self.root)?;
        serde_json::to_writer(file.as_file_mut(), &db)?;
        file.as_file().sync_all()?;
        file.persist(self.root.join("catalog.json"))?;
        self.db = db;
        Ok(())
    }
}

#[derive(Clone, Deserialize, Serialize)]
pub struct LinkSite {
    pub url: String,
    pub name: String,
    pub pwa: Option<Pwa>,
}

#[derive(Clone, Deserialize, Serialize)]
pub struct Pwa {
    pub id: String,
    pub scope: String,
}

pub fn website(value: &str) -> Result<Url> {
    let url = Url::parse(value.trim()).context("请输入有效的 HTTP 或 HTTPS 网页链接")?;
    ensure!(
        value.len() <= 4096
            && matches!(url.scheme(), "http" | "https")
            && url.username().is_empty()
            && url.password().is_none()
            && url.port() != Some(0)
            && url
                .host_str()
                .is_some_and(|host| !host.ends_with(".invalid")),
        "请输入有效的 HTTP 或 HTTPS 网页链接"
    );
    Ok(url)
}

pub fn app_origin(id: &str) -> String {
    format!("https://dot-app-{}.invalid", &digest(id)[..48])
}

fn digest(value: &str) -> String {
    format!("{:x}", Sha256::digest(value))
}

fn link_id(url: &Url) -> String {
    let host = url.host_str().unwrap_or_default().trim_end_matches('.');
    let mut reverse = host
        .split('.')
        .rev()
        .map(|part| {
            let clean: String = part
                .chars()
                .map(|c| {
                    if c.is_ascii_alphanumeric() || c == '-' {
                        c
                    } else {
                        '-'
                    }
                })
                .collect();
            let clean = clean.trim_matches('-');
            if clean.starts_with(|c: char| c.is_ascii_lowercase()) {
                clean.to_owned()
            } else {
                format!("h-{clean}")
            }
        })
        .collect::<Vec<_>>()
        .join(".");
    reverse.truncate(reverse.len().min(72));
    let location = format!(
        "{host}\n{}\n{}\n{}\n{}\n{}",
        url.scheme(),
        url.port().map(i32::from).unwrap_or(-1),
        url.path(),
        url.query().unwrap_or("null"),
        url.fragment().unwrap_or("null")
    );
    format!(
        "{LINK}{}.page-{}",
        reverse.trim_end_matches(['.', '-']),
        &digest(&location)[..24]
    )
}

fn same_origin(a: &Url, b: &Url) -> bool {
    a.origin() == b.origin()
}

pub fn validate_id(id: &str) -> Result<()> {
    ensure!(
        id.len() <= 120
            && id.contains('.')
            && id.split('.').all(|part| {
                part.starts_with(|c: char| c.is_ascii_lowercase())
                    && part
                        .bytes()
                        .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
            }),
        "应用 ID 无效"
    );
    Ok(())
}

fn validate_name(name: &str) -> Result<String> {
    let name = name.trim();
    ensure!(
        (1..=80).contains(&name.encode_utf16().count()) && !name.chars().any(char::is_control),
        "请输入 1 至 80 个字符的名称"
    );
    Ok(name.to_owned())
}

fn validate_path(path: &str) -> Result<()> {
    ensure!(
        path.encode_utf16().count() <= 512
            && !path
                .chars()
                .any(|c| c.is_control() || "\\:%?#<>\"|*".contains(c)),
        "包内文件路径无效"
    );
    let parts: Vec<_> = path.split('/').collect();
    ensure!(
        parts.len() <= 24
            && parts.iter().all(|part| {
                let stem = part
                    .split('.')
                    .next()
                    .unwrap_or_default()
                    .to_ascii_uppercase();
                !part.trim().is_empty()
                    && part.len() <= 240
                    && !part.ends_with(['.', ' '])
                    && !matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL")
                    && !["COM", "LPT"].iter().any(|prefix| {
                        stem.strip_prefix(prefix).is_some_and(|number| {
                            matches!(
                                number,
                                "1" | "2"
                                    | "3"
                                    | "4"
                                    | "5"
                                    | "6"
                                    | "7"
                                    | "8"
                                    | "9"
                                    | "¹"
                                    | "²"
                                    | "³"
                            )
                        })
                    })
            }),
        "包内文件路径无效"
    );
    Ok(())
}

fn validate_manifest(
    manifest: &Manifest,
    root: &Path,
    spelling: &HashMap<String, String>,
) -> Result<()> {
    validate_id(&manifest.id)?;
    validate_name(&manifest.name)?;
    ensure!(
        manifest.manifest_version == 1 && (1..=i32::MAX as u32).contains(&manifest.version),
        "应用清单版本无效"
    );
    ensure!(!manifest.id.starts_with(BUILTIN), "内置应用由控制台提供");
    for path in [&manifest.entry, &manifest.icon] {
        validate_path(path)?;
        ensure!(
            spelling.get(&path.to_lowercase()) == Some(path) && root.join(path).is_file(),
            "清单指定的入口或图标不存在"
        );
    }
    let entry = manifest.entry.to_ascii_lowercase();
    let icon = manifest.icon.to_ascii_lowercase();
    ensure!(
        entry.ends_with(".html") || entry.ends_with(".htm"),
        "入口必须是 HTML 文件"
    );
    ensure!(
        [".svg", ".png", ".webp", ".jpeg", ".jpg"]
            .iter()
            .any(|ext| icon.ends_with(ext))
            && root.join(&manifest.icon).metadata()?.len() <= MIB,
        "应用图标无效"
    );
    if let Some(id) = manifest.id.strip_prefix(LINK) {
        let raw = manifest.url.as_deref().context("网页链接缺少 URL")?;
        let url = website(raw)?;
        if id.starts_with("pwa-") {
            let pwa = manifest.pwa_id.as_deref().context("缺少 PWA 标识")?;
            let scope = manifest.pwa_scope.as_deref().context("缺少 PWA 作用域")?;
            ensure!(
                id == format!("pwa-{}", digest(pwa))
                    && same_origin(&url, &website(pwa)?)
                    && same_origin(&url, &website(scope)?),
                "PWA 应用信息无效"
            );
        } else {
            ensure!(
                valid_link_id(&manifest.id, raw, &url) && manifest.pwa_id.is_none(),
                "网页链接应用 ID 无效"
            );
        }
    } else {
        ensure!(
            manifest.url.is_none() && manifest.pwa_id.is_none(),
            "本地应用清单含在线入口"
        );
    }
    Ok(())
}

fn valid_link_id(id: &str, raw: &str, url: &Url) -> bool {
    if id == link_id(url) || id == format!("{LINK}site-{}", digest(raw)) {
        return true;
    }
    // URL canonicalization removes explicit default ports. Android includes them in the ID.
    let default_port = if url.scheme() == "https" { "443" } else { "80" };
    let host = url.host_str().unwrap_or_default().trim_end_matches('.');
    let authority = raw
        .split_once("://")
        .map(|(_, rest)| rest.split(['/', '?', '#']).next().unwrap_or_default());
    let port = format!(":{default_port}");
    if !authority.is_some_and(|value| value.ends_with(&port)) {
        return false;
    }
    let location = format!(
        "{host}\n{}\n{default_port}\n{}\n{}\n{}",
        url.scheme(),
        url.path(),
        url.query().unwrap_or("null"),
        url.fragment().unwrap_or("null")
    );
    let canonical = link_id(url);
    canonical
        .rsplit_once(".page-")
        .is_some_and(|(prefix, _)| id == format!("{prefix}.page-{}", &digest(&location)[..24]))
}

fn copy_exact(input: &mut impl Read, output: &mut impl Write, expected: u64) -> Result<()> {
    let bytes = io::copy(&mut input.take(expected + 1), output)?;
    ensure!(bytes == expected, "ZIP 条目长度无效");
    Ok(())
}

fn validate_key(key: &str) -> Result<()> {
    ensure!(
        (1..=240).contains(&key.encode_utf16().count()) && !key.chars().any(char::is_control),
        "数据键无效"
    );
    Ok(())
}

fn validate_depth(value: &Value, depth: usize) -> Result<()> {
    ensure!(depth <= 32, "JSON 嵌套超过限制");
    match value {
        Value::Array(values) => {
            for value in values {
                validate_depth(value, depth + 1)?;
            }
        }
        Value::Object(values) => {
            for value in values.values() {
                validate_depth(value, depth + 1)?;
            }
        }
        _ => {}
    }
    Ok(())
}

fn validate_records(records: &Records) -> Result<()> {
    for (id, values) in records {
        validate_id(id)?;
        for (key, value) in values {
            validate_key(key)?;
            validate_depth(value, 0)?;
        }
        ensure!(
            serde_json::to_vec(values)?.len() as u64 <= 4 * MIB,
            "应用数据超过 4 MiB"
        );
    }
    ensure!(
        serde_json::to_vec(records)?.len() as u64 <= 32 * MIB,
        "应用数据总量超过 32 MiB"
    );
    Ok(())
}

pub fn preview_user_data(id: &str, payload: &[u8]) -> Result<Value> {
    let records = single_app_records(id, payload)?;
    Ok(serde_json::to_value(&records[id])?)
}

fn single_app_records(id: &str, payload: &[u8]) -> Result<Records> {
    ensure!(payload.len() as u64 <= 40 * MIB, "数据文件超过大小限制");
    let records = read_records(payload)?;
    ensure!(
        records.len() == 1 && records.contains_key(id),
        "备份必须只包含当前应用的数据"
    );
    Ok(records)
}

fn read_records(mut source: impl Read) -> Result<Records> {
    #[derive(Deserialize)]
    struct BackupData {
        format: String,
        version: u32,
        apps: Records,
    }
    let backup: BackupData = serde_json::from_reader((&mut source).take(40 * MIB + 1))?;
    ensure!(
        backup.format == "dot-dashboard-data" && backup.version == 1,
        "备份格式或版本无效"
    );
    validate_records(&backup.apps)?;
    Ok(backup.apps)
}

fn write_assets(
    zip: &mut ZipWriter<&mut File>,
    root: &Path,
    directory: &Path,
    options: SimpleFileOptions,
) -> Result<()> {
    for entry in fs::read_dir(directory)? {
        let entry = entry?;
        let path = entry.path();
        let name = path
            .strip_prefix(root)?
            .to_str()
            .context("包内路径无效")?
            .replace('\\', "/");
        if name == MANIFEST || name == "_dot" {
            continue;
        }
        if entry.file_type()?.is_dir() {
            zip.add_directory(format!("{name}/"), options)?;
            write_assets(zip, root, &path, options)?;
        } else {
            zip.start_file(name, options)?;
            io::copy(&mut File::open(path)?, zip)?;
        }
    }
    Ok(())
}
