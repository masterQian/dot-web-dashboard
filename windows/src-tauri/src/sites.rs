use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use dot_core::{LinkSite, Pwa, website};
use scraper::{Html, Selector};
use serde::Serialize;
use serde_json::Value;
use std::time::Duration;
use ureq::{Agent, ResponseExt};
use url::Url;

#[derive(Serialize)]
pub struct WebsitePreview {
    link: LinkSite,
    pwa: Option<LinkSite>,
    icon: Option<String>,
    pwa_icon: Option<String>,
}

pub fn probe(input: &str) -> Result<WebsitePreview> {
    let address = website(input)?;
    let client: Agent = Agent::config_builder()
        .timeout_global(Some(Duration::from_secs(15)))
        .build()
        .into();
    let mut response = client
        .get(address.as_str())
        .call()
        .context("无法读取网页")?;
    let page = website(&response.get_uri().to_string())?;
    let html = response
        .body_mut()
        .with_config()
        .limit(2 * 1024 * 1024)
        .read_to_string()?;
    let document = Html::parse_document(&html);
    let title = selector("title")?;
    let base = selector("base[href]")?;
    let links = selector("link[href]")?;
    let base_url = document
        .select(&base)
        .next()
        .and_then(|node| node.attr("href"))
        .and_then(|href| page.join(href).ok())
        .unwrap_or_else(|| page.clone());
    let name = document
        .select(&title)
        .next()
        .map(|node| clean_name(&node.text().collect::<String>()))
        .filter(|name| !name.is_empty())
        .unwrap_or_else(|| page.host_str().unwrap_or("网页").to_owned());
    let link = LinkSite {
        url: input.trim().to_owned(),
        name,
        pwa: None,
    };
    let icon_url = document
        .select(&links)
        .find(|node| {
            node.attr("rel").is_some_and(|rel| {
                rel.split_ascii_whitespace()
                    .any(|word| word.eq_ignore_ascii_case("icon"))
            })
        })
        .and_then(|node| node.attr("href"))
        .and_then(|href| base_url.join(href).ok())
        .or_else(|| page.join("/favicon.ico").ok());
    let icon = icon_url.and_then(|url| fetch_icon(&client, &url));
    let manifest = document
        .select(&links)
        .find(|node| {
            node.attr("rel")
                .is_some_and(|rel| rel.eq_ignore_ascii_case("manifest"))
        })
        .and_then(|node| node.attr("href"))
        .and_then(|href| base_url.join(href).ok());
    let (pwa, pwa_icon) = manifest
        .and_then(|url| load_manifest(&client, &page, url, &link.name).ok())
        .map(|(site, icon)| (Some(site), icon))
        .unwrap_or_default();
    Ok(WebsitePreview {
        link,
        pwa,
        icon,
        pwa_icon,
    })
}

fn load_manifest(
    client: &Agent,
    page: &Url,
    url: Url,
    title: &str,
) -> Result<(LinkSite, Option<String>)> {
    ensure!(
        url.scheme() == "https" && url.origin() == page.origin(),
        "PWA 清单必须同源"
    );
    let mut response = client.get(url.as_str()).call()?;
    let base = website(&response.get_uri().to_string())?;
    ensure!(base.origin() == page.origin(), "PWA 清单必须同源");
    let bytes = response
        .body_mut()
        .with_config()
        .limit(128 * 1024)
        .read_to_vec()?;
    let manifest: Value = serde_json::from_slice(&bytes)?;
    let start = base.join(
        manifest["start_url"]
            .as_str()
            .context("缺少 PWA 启动地址")?,
    )?;
    let mut id = start.join(manifest["id"].as_str().unwrap_or(start.as_str()))?;
    id.set_fragment(None);
    let mut scope = if let Some(scope) = manifest["scope"].as_str() {
        base.join(scope)?
    } else {
        start.join(".")?
    };
    scope.set_query(None);
    scope.set_fragment(None);
    ensure!(
        [&start, &id, &scope]
            .into_iter()
            .all(|url| url.origin() == page.origin())
            && start.path().starts_with(scope.path()),
        "PWA 作用域无效"
    );
    let display = manifest["display"].as_str().unwrap_or("browser");
    ensure!(
        matches!(display, "standalone" | "minimal-ui" | "fullscreen"),
        "PWA 显示方式无效"
    );
    let name = clean_name(
        manifest["name"]
            .as_str()
            .or_else(|| manifest["short_name"].as_str())
            .unwrap_or(title),
    );
    let icon = manifest["icons"].as_array().and_then(|icons| {
        icons
            .iter()
            .filter_map(|item| base.join(item["src"].as_str()?).ok())
            .find_map(|url| fetch_icon(client, &url))
    });
    Ok((
        LinkSite {
            url: start.to_string(),
            name,
            pwa: Some(Pwa {
                id: id.to_string(),
                scope: scope.to_string(),
            }),
        },
        icon,
    ))
}

fn selector(value: &str) -> Result<Selector> {
    Selector::parse(value).map_err(|error| anyhow::anyhow!("{error}"))
}

fn clean_name(name: &str) -> String {
    name.split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .chars()
        .filter(|c| !c.is_control())
        .take(40)
        .collect()
}

fn fetch_icon(client: &Agent, url: &Url) -> Option<String> {
    let url = website(url.as_str()).ok()?;
    let mut response = client.get(url.as_str()).call().ok()?;
    let data = response
        .body_mut()
        .with_config()
        .limit(1024 * 1024)
        .read_to_vec()
        .ok()?;
    let (_, mime) = icon_type(&data)?;
    Some(format!("data:{mime};base64,{}", STANDARD.encode(data)))
}

pub fn decode_icon(data: &str) -> Option<(Vec<u8>, &'static str)> {
    if data.len() > 1_400_000 {
        return None;
    }
    let (_, data) = data.split_once(";base64,")?;
    let data = STANDARD.decode(data).ok()?;
    let (ext, _) = icon_type(&data)?;
    Some((data, ext))
}

fn icon_type(data: &[u8]) -> Option<(&'static str, &'static str)> {
    if data.starts_with(b"\x89PNG\r\n\x1a\n") {
        return Some(("png", "image/png"));
    }
    if data.starts_with(&[0xff, 0xd8, 0xff]) {
        return Some(("jpg", "image/jpeg"));
    }
    if data.starts_with(b"RIFF") && data.get(8..12) == Some(b"WEBP") {
        return Some(("webp", "image/webp"));
    }
    let text = std::str::from_utf8(data).ok()?.trim();
    if text.starts_with("<svg") || (text.starts_with("<?xml") && text.contains("<svg")) {
        return Some(("svg", "image/svg+xml"));
    }
    None
}
