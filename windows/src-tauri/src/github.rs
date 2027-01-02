use anyhow::{Context, Result, bail, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    io::{self, Write},
    ptr, slice,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use ureq::Agent;
use url::Url;
use uuid::Uuid;
use windows::{
    Win32::{
        Foundation::ERROR_NOT_FOUND,
        Security::Credentials::{
            CRED_PERSIST_LOCAL_MACHINE, CRED_TYPE_GENERIC, CREDENTIALW, CredDeleteW, CredFree,
            CredReadW, CredWriteW,
        },
    },
    core::{HSTRING, PCWSTR, PWSTR},
};

const CREDENTIAL: PCWSTR = windows::core::w!("personal.dot.dashboard/GitHubBackup");
const API: &str = "https://api.github.com";
const API_VERSION: &str = "2026-03-10";
const DATA_MAX: u64 = 4 * 1024 * 1024 + 4096;
pub const PACKAGE_MAX: u64 = 100_000_000;
const ROOT: [&str; 3] = ["dot-console", "v1", "apps"];

#[derive(Deserialize, Serialize)]
struct Credentials {
    repository: String,
    token: String,
}

pub fn settings() -> Result<Value> {
    let saved = read_credentials()?;
    Ok(
        json!({"repository":saved.as_ref().map(|item| item.repository.as_str()),"configured":saved.is_some()}),
    )
}

pub fn configure(repository: &str, token: &str) -> Result<Value> {
    let repository = repository.trim().to_owned();
    let token = if token.trim().is_empty() {
        read_credentials()?
            .context("请输入 Fine-grained PAT")?
            .token
    } else {
        token.trim().to_owned()
    };
    let credentials = Credentials { repository, token };
    Client::connect_to(&credentials)?;
    let mut bytes = serde_json::to_vec(&credentials)?;
    ensure!(bytes.len() <= 2560, "GitHub 凭据超过 Windows 限制");
    let target = HSTRING::from("personal.dot.dashboard/GitHubBackup");
    let item = CREDENTIALW {
        Type: CRED_TYPE_GENERIC,
        TargetName: PWSTR(target.as_ptr() as *mut u16),
        CredentialBlobSize: bytes.len() as u32,
        CredentialBlob: bytes.as_mut_ptr(),
        Persist: CRED_PERSIST_LOCAL_MACHINE,
        ..Default::default()
    };
    unsafe { CredWriteW(&item, 0) }.context("无法保存 Windows 凭据")?;
    settings()
}

pub fn disconnect() -> Result<Value> {
    match unsafe { CredDeleteW(CREDENTIAL, CRED_TYPE_GENERIC, None) } {
        Ok(()) => {}
        Err(error) if error.code() == ERROR_NOT_FOUND.to_hresult() => {}
        Err(error) => return Err(error).context("无法删除 Windows 凭据"),
    }
    Ok(json!({"repository":null,"configured":false}))
}

fn read_credentials() -> Result<Option<Credentials>> {
    let mut item = ptr::null_mut();
    match unsafe { CredReadW(CREDENTIAL, CRED_TYPE_GENERIC, None, &mut item) } {
        Ok(()) => {}
        Err(error) if error.code() == ERROR_NOT_FOUND.to_hresult() => return Ok(None),
        Err(error) => return Err(error).context("无法读取 Windows 凭据"),
    }
    let parsed = unsafe {
        let value = &*item;
        let result = if value.CredentialBlobSize == 0 || value.CredentialBlob.is_null() {
            Err(anyhow::anyhow!("GitHub 凭据为空"))
        } else {
            serde_json::from_slice(slice::from_raw_parts(
                value.CredentialBlob,
                value.CredentialBlobSize as usize,
            ))
            .map_err(|_| anyhow::anyhow!("GitHub 凭据无法读取"))
        };
        CredFree(item.cast());
        result
    };
    Ok(Some(parsed?))
}

pub struct Client {
    http: Agent,
    base: Url,
    authorization: String,
    branch: String,
}

#[derive(Serialize)]
pub struct Backup {
    pub name: String,
    pub timestamp: u64,
}

impl Client {
    pub fn connect() -> Result<Self> {
        let credentials =
            read_credentials()?.context("请在内置「GitHub」配置私有仓库和 Fine-grained PAT")?;
        Self::connect_to(&credentials)
    }

    fn connect_to(credentials: &Credentials) -> Result<Self> {
        let (owner, repo) = credentials
            .repository
            .split_once('/')
            .context("请填写 所有者/仓库名")?;
        ensure!(
            valid_repo_part(owner) && valid_repo_part(repo),
            "请填写 所有者/仓库名"
        );
        ensure!(
            credentials.token.starts_with("github_pat_")
                && credentials.token.len() <= 2048
                && credentials
                    .token
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || c == b'_'),
            "请输入 GitHub Fine-grained PAT"
        );
        let http = Agent::config_builder()
            .http_status_as_error(false)
            .max_redirects(0)
            .timeout_global(Some(Duration::from_secs(90)))
            .build()
            .into();
        let mut base = Url::parse(API)?;
        base.path_segments_mut()
            .map_err(|_| anyhow::anyhow!("GitHub API 地址无效"))?
            .extend(["repos", owner, repo]);
        let mut client = Self {
            http,
            base,
            authorization: format!("Bearer {}", credentials.token),
            branch: String::new(),
        };
        let info = client.json(
            client.get(&client.base, "application/vnd.github+json")?,
            1024 * 1024,
        )?;
        ensure!(
            info["private"].as_bool() == Some(true)
                && info["visibility"]
                    .as_str()
                    .is_none_or(|value| value == "private"),
            "云备份只能写入 GitHub 私有仓库"
        );
        client.branch = info["default_branch"]
            .as_str()
            .context("无法确定 GitHub 仓库的默认分支")?
            .to_owned();
        Ok(client)
    }

    pub fn apps(&self) -> Result<Vec<String>> {
        let mut apps = self.children(&ROOT, true)?;
        apps.retain(|id| !id.starts_with("dot.builtin.") && dot_core::validate_id(id).is_ok());
        apps.sort_unstable();
        Ok(apps)
    }

    pub fn versions(&self, app: &str) -> Result<Vec<u32>> {
        dot_core::validate_id(app)?;
        let prefix = format!("{app}-v");
        let mut versions: Vec<_> = self
            .children(&[ROOT[0], ROOT[1], ROOT[2], app, "packages"], false)?
            .iter()
            .filter_map(|name| {
                name.strip_prefix(&prefix)?
                    .strip_suffix(".destiny")?
                    .parse::<u32>()
                    .ok()
            })
            .filter(|version| *version > 0)
            .collect();
        versions.sort_unstable_by(|a, b| b.cmp(a));
        versions.dedup();
        Ok(versions)
    }

    pub fn download_package(&self, app: &str, version: u32, output: &mut impl Write) -> Result<()> {
        dot_core::validate_id(app)?;
        ensure!(version > 0, "应用版本无效");
        let mut response = self.get(
            &self.package_url(app, version)?,
            "application/vnd.github.raw+json",
        )?;
        check_status(response.status().as_u16())?;
        io::copy(
            &mut response
                .body_mut()
                .with_config()
                .limit(PACKAGE_MAX)
                .reader(),
            output,
        )?;
        Ok(())
    }

    pub fn backups(&self, app: &str) -> Result<Vec<Backup>> {
        dot_core::validate_id(app)?;
        let names = self.children(&[ROOT[0], ROOT[1], ROOT[2], app, "backups"], false)?;
        Ok(recent(names.iter().map(String::as_str)))
    }

    fn children(&self, folder: &[&str], directories: bool) -> Result<Vec<String>> {
        let url = self.endpoint(std::iter::once("contents").chain(folder.iter().copied()))?;
        let response = self.get(&url, "application/vnd.github+json")?;
        if response.status().as_u16() == 404 {
            return Ok(vec![]);
        }
        let value = self.json(response, 8 * 1024 * 1024)?;
        let entries = value.as_array().context("GitHub 备份目录格式无效")?;
        if entries.len() >= 1000 {
            // The Contents directory endpoint stops at 1,000 entries. Read this folder's Git tree.
            return Ok(child_names(
                &self.walk_tree(folder.iter().copied())?,
                if directories { "tree" } else { "blob" },
                "path",
            ));
        }
        Ok(child_names(
            entries,
            if directories { "dir" } else { "file" },
            "name",
        ))
    }

    pub fn package_exists(&self, app: &str, version: u32) -> Result<bool> {
        self.exists(&self.package_url(app, version)?)
    }

    pub fn ensure_package(&self, app: &str, version: u32, bytes: &[u8]) -> Result<()> {
        ensure!(
            bytes.len() as u64 <= PACKAGE_MAX,
            "应用包超过 GitHub 单文件上传限制"
        );
        self.put_new(
            &self.package_url(app, version)?,
            &format!("Dot package {app} v{version}"),
            bytes,
            true,
        )
    }

    pub fn backup(&self, app: &str, bytes: &[u8]) -> Result<String> {
        ensure!(
            bytes.len() as u64 <= DATA_MAX,
            "应用用户数据超过云备份大小限制"
        );
        let millis = SystemTime::now().duration_since(UNIX_EPOCH)?.as_millis();
        let name = format!("{millis:013}-{}.json", Uuid::new_v4());
        let url = self.backup_url(app, &name)?;
        self.put_new(&url, &format!("Dot backup {app}"), bytes, false)?;
        Ok(name)
    }

    pub fn restore(&self, app: &str, name: &str) -> Result<Vec<u8>> {
        dot_core::validate_id(app)?;
        let url = self.backup_url(app, name)?;
        let mut response = self.get(&url, "application/vnd.github.raw+json")?;
        check_status(response.status().as_u16())?;
        Ok(response
            .body_mut()
            .with_config()
            .limit(DATA_MAX)
            .read_to_vec()?)
    }

    fn endpoint<'a>(&self, parts: impl IntoIterator<Item = &'a str>) -> Result<Url> {
        let mut url = self.base.clone();
        url.path_segments_mut()
            .map_err(|_| anyhow::anyhow!("GitHub API 地址无效"))?
            .extend(parts);
        Ok(url)
    }

    fn package_url(&self, app: &str, version: u32) -> Result<Url> {
        let name = format!("{app}-v{version}.destiny");
        self.endpoint([
            "contents", ROOT[0], ROOT[1], ROOT[2], app, "packages", &name,
        ])
    }

    fn backup_url(&self, app: &str, name: &str) -> Result<Url> {
        ensure!(backup_timestamp(name).is_some(), "备份文件名无效");
        self.endpoint(["contents", ROOT[0], ROOT[1], ROOT[2], app, "backups", name])
    }

    fn get(&self, url: &Url, media: &str) -> Result<ureq::http::Response<ureq::Body>> {
        self.http
            .get(url.as_str())
            .header("Authorization", &self.authorization)
            .header("Accept", media)
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", "Dot-Console")
            .call()
            .context("无法连接 GitHub API")
    }

    fn json(&self, mut response: ureq::http::Response<ureq::Body>, limit: u64) -> Result<Value> {
        check_status(response.status().as_u16())?;
        let bytes = response
            .body_mut()
            .with_config()
            .limit(limit)
            .read_to_vec()?;
        serde_json::from_slice(&bytes).context("GitHub API 响应无法读取")
    }

    fn exists(&self, url: &Url) -> Result<bool> {
        let response = self.get(url, "application/vnd.github.object+json")?;
        if response.status().as_u16() == 404 {
            return Ok(false);
        }
        let item = self.json(response, 2 * 1024 * 1024)?;
        ensure!(item["type"] == "file", "云端同名路径不是应用包文件");
        Ok(true)
    }

    fn put_new(&self, url: &Url, message: &str, bytes: &[u8], allow_existing: bool) -> Result<()> {
        let body =
            serde_json::to_vec(&json!({"message":message,"content":STANDARD.encode(bytes)}))?;
        for attempt in 0..3 {
            let response = self
                .http
                .put(url.as_str())
                .header("Authorization", &self.authorization)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", API_VERSION)
                .header("User-Agent", "Dot-Console")
                .header("Content-Type", "application/json")
                .send(body.as_slice())
                .context("上传 GitHub 文件失败")?;
            let status = response.status().as_u16();
            if matches!(status, 409 | 422) {
                if allow_existing && self.exists(url)? {
                    return Ok(());
                }
                if status == 409 && attempt < 2 {
                    std::thread::sleep(Duration::from_millis(300 * (attempt + 1)));
                    continue;
                }
            }
            return check_status(status);
        }
        unreachable!("bounded GitHub upload retries")
    }

    fn walk_tree<'a>(&self, folder: impl IntoIterator<Item = &'a str>) -> Result<Vec<Value>> {
        let mut sha = self.branch.clone();
        for component in folder {
            let entries = self.tree(&sha)?;
            let item = entries
                .iter()
                .find(|item| item["type"] == "tree" && item["path"] == component)
                .context("GitHub 备份目录已变化，请重试")?;
            sha = item["sha"]
                .as_str()
                .filter(|sha| sha.len() == 40 && sha.bytes().all(|c| c.is_ascii_hexdigit()))
                .context("GitHub 目录标识无效")?
                .to_owned();
        }
        self.tree(&sha)
    }

    fn tree(&self, reference: &str) -> Result<Vec<Value>> {
        let url = self.endpoint(["git", "trees", reference])?;
        let mut value = self.json(
            self.get(&url, "application/vnd.github+json")?,
            32 * 1024 * 1024,
        )?;
        ensure!(
            value["truncated"] != true,
            "GitHub 备份目录过大，无法完整读取"
        );
        serde_json::from_value(value["tree"].take()).context("GitHub 目录响应无效")
    }
}

fn child_names(entries: &[Value], kind: &str, field: &str) -> Vec<String> {
    entries
        .iter()
        .filter(|entry| entry["type"] == kind)
        .filter_map(|entry| entry[field].as_str().map(str::to_owned))
        .collect()
}

fn valid_repo_part(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 100
        && !matches!(value, "." | "..")
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_' | b'.'))
}

fn backup_timestamp(name: &str) -> Option<u64> {
    let (date, suffix) = name.strip_suffix(".json")?.split_once('-')?;
    if date.len() != 13 || !date.bytes().all(|c| c.is_ascii_digit()) || suffix.len() != 36 {
        return None;
    }
    Uuid::parse_str(suffix).ok()?;
    date.parse().ok()
}

fn recent<'a>(names: impl IntoIterator<Item = &'a str>) -> Vec<Backup> {
    let mut files: Vec<_> = names
        .into_iter()
        .filter_map(|name| {
            Some(Backup {
                name: name.to_owned(),
                timestamp: backup_timestamp(name)?,
            })
        })
        .collect();
    files.sort_unstable_by(|a, b| b.name.cmp(&a.name));
    files.truncate(10);
    files
}

fn check_status(status: u16) -> Result<()> {
    match status {
        200..=299 => Ok(()),
        401 => bail!("GitHub 令牌无效或已过期"),
        403 | 429 => bail!("GitHub 拒绝请求。请检查仓库权限或稍后重试"),
        404 => bail!("找不到 GitHub 仓库或文件。请检查令牌是否授权该仓库"),
        409 => bail!("GitHub 仓库有并发写入，请重试"),
        413 => bail!("GitHub 拒绝超出大小限制的文件"),
        422 => bail!("GitHub 无法提交文件。请检查默认分支的写入规则"),
        _ => bail!("GitHub API 返回 HTTP {status}"),
    }
}
