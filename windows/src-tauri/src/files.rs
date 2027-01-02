use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use serde_json::{Value, json};
use std::{
    fs::{self, File},
    io::{self, Write},
    path::{Path, PathBuf},
    process::Command,
};
use tempfile::{Builder, NamedTempFile};

pub const MAX_FILE: u64 = 2 * 1024 * 1024 * 1024;

pub struct Transfer {
    pub owner: String,
    token: String,
    file: NamedTempFile,
    name: String,
    size: u64,
    written: u64,
    save_as: bool,
    transcode: bool,
}

pub fn safe_name(value: &str) -> String {
    let result: String = value
        .chars()
        .take(150)
        .map(|c| {
            if c.is_control() || "\\/:*?\"<>|".contains(c) {
                '_'
            } else {
                c
            }
        })
        .collect();
    let result = result.trim_matches([' ', '.']);
    if result.is_empty() {
        "download".into()
    } else {
        result.into()
    }
}

pub fn downloads() -> PathBuf {
    dirs::download_dir().unwrap_or_else(|| dirs::home_dir().unwrap_or_default().join("Downloads"))
}

impl Transfer {
    pub fn begin(cache: &Path, owner: String, request: &Value) -> Result<(Self, Value)> {
        let size = request["size"].as_u64().context("文件大小无效")?;
        ensure!(size <= MAX_FILE, "导出文件超过 2 GiB");
        let mut name = safe_name(request["name"].as_str().unwrap_or_default());
        let mime = request["mimeType"].as_str().unwrap_or_default();
        let source = request["sourceMimeType"].as_str().unwrap_or(mime);
        let transcode = request["transcodeToMp4"].as_bool().unwrap_or(false)
            || (source.starts_with("video/webm") && name.to_ascii_lowercase().ends_with(".mp4"));
        if transcode {
            ensure!(size > 0, "转码需要有效的 WebM 视频");
            name = format!(
                "{}.mp4",
                name.rsplit_once('.').map(|(stem, _)| stem).unwrap_or(&name)
            );
        } else if !name.contains('.') {
            let extension = match mime.split(';').next().unwrap_or("") {
                "image/png" => "png",
                "image/jpeg" => "jpg",
                "image/webp" => "webp",
                "video/mp4" => "mp4",
                "video/webm" => "webm",
                "application/json" => "json",
                "text/plain" => "txt",
                "application/pdf" => "pdf",
                _ => "",
            };
            if !extension.is_empty() {
                name.push('.');
                name.push_str(extension);
            }
        }
        let file = Builder::new()
            .prefix("export-")
            .suffix(if transcode { ".webm" } else { ".part" })
            .tempfile_in(cache)?;
        let token = file
            .path()
            .file_name()
            .context("文件路径无效")?
            .to_string_lossy()
            .into_owned();
        let reply = json!({"status":"ready","session":token});
        Ok((
            Self {
                owner,
                token,
                file,
                name,
                size,
                written: 0,
                save_as: request["saveAs"].as_bool().unwrap_or(false),
                transcode,
            },
            reply,
        ))
    }

    pub fn verify(&self, owner: &str, request: &Value) -> Result<()> {
        ensure!(
            owner == self.owner && request["session"].as_str() == Some(&self.token),
            "文件导出会话已失效"
        );
        Ok(())
    }

    pub fn chunk(&mut self, request: &Value) -> Result<Value> {
        ensure!(
            request["offset"].as_u64() == Some(self.written),
            "导出文件分片位置无效"
        );
        let encoded = request["data"].as_str().context("导出文件分片无效")?;
        ensure!(encoded.len() <= 350_000, "分片超过大小限制");
        let bytes = STANDARD.decode(encoded)?;
        ensure!(
            !bytes.is_empty() && self.written + bytes.len() as u64 <= self.size,
            "分片长度无效"
        );
        self.file.write_all(&bytes)?;
        self.written += bytes.len() as u64;
        Ok(json!({"status":"ready"}))
    }

    pub fn finish(mut self) -> Result<Value> {
        ensure!(self.written == self.size, "导出文件尚未完整接收");
        self.file.flush()?;
        let destination = if self.save_as {
            let Some(path) = rfd::FileDialog::new()
                .set_file_name(&self.name)
                .set_directory(downloads())
                .save_file()
            else {
                return Ok(json!({"status":"cancelled"}));
            };
            Some(path)
        } else {
            None
        };
        let transcoded = if self.transcode {
            let path = self.file.path().parent().context("转码路径无效")?;
            let output = Builder::new()
                .prefix("converted-")
                .suffix(".mp4")
                .tempfile_in(path)?;
            transcode_mp4(self.file.path(), output.path())?;
            Some(output)
        } else {
            None
        };
        let source = transcoded.as_ref().unwrap_or(&self.file).path();
        let target = save(source, &self.name, destination.as_deref())?;
        Ok(
            json!({"status":"saved","name":target.file_name().unwrap_or_default().to_string_lossy(),
            "size":target.metadata()?.len()}),
        )
    }
}

pub fn save(source: &Path, name: &str, destination: Option<&Path>) -> Result<PathBuf> {
    let folder = destination
        .and_then(Path::parent)
        .map(Path::to_owned)
        .unwrap_or_else(downloads);
    fs::create_dir_all(&folder)?;
    let mut staged = NamedTempFile::new_in(&folder)?;
    let length = io::copy(
        &mut File::open(source)?.take_limited(),
        staged.as_file_mut(),
    )?;
    ensure!(length <= MAX_FILE, "文件超过 2 GiB");
    staged.as_file().sync_all()?;
    if let Some(path) = destination {
        staged.persist(path)?;
        return Ok(path.to_owned());
    }
    let (stem, suffix) = name
        .rsplit_once('.')
        .map(|(stem, ext)| (stem, format!(".{ext}")))
        .unwrap_or((name, String::new()));
    for index in 0..10000 {
        let target = folder.join(if index == 0 {
            name.to_owned()
        } else {
            format!("{stem} ({index}){suffix}")
        });
        match staged.persist_noclobber(&target) {
            Ok(_) => return Ok(target),
            Err(error) if error.error.kind() == io::ErrorKind::AlreadyExists => staged = error.file,
            Err(error) => return Err(error.into()),
        }
    }
    anyhow::bail!("无法确定下载文件名")
}

trait LimitedFile {
    fn take_limited(self) -> io::Take<File>;
}

impl LimitedFile for File {
    fn take_limited(self) -> io::Take<File> {
        io::Read::take(self, MAX_FILE + 1)
    }
}

fn transcode_mp4(source: &Path, destination: &Path) -> Result<()> {
    use windows::{
        Media::{
            MediaProperties::{MediaEncodingProfile, VideoEncodingQuality},
            Transcoding::MediaTranscoder,
        },
        Storage::StorageFile,
        Win32::System::WinRT::{RO_INIT_MULTITHREADED, RoInitialize, RoUninitialize},
        core::HSTRING,
    };
    let native = (|| -> Result<()> {
        unsafe {
            RoInitialize(RO_INIT_MULTITHREADED)?;
        }
        struct Apartment;
        impl Drop for Apartment {
            fn drop(&mut self) {
                unsafe { RoUninitialize() }
            }
        }
        let _apartment = Apartment;
        let source =
            StorageFile::GetFileFromPathAsync(&HSTRING::from(source.as_os_str()))?.join()?;
        let destination =
            StorageFile::GetFileFromPathAsync(&HSTRING::from(destination.as_os_str()))?.join()?;
        let profile = MediaEncodingProfile::CreateMp4(VideoEncodingQuality::Auto)?;
        let prepared = MediaTranscoder::new()?
            .PrepareFileTranscodeAsync(&source, &destination, &profile)?
            .join()?;
        ensure!(
            prepared.CanTranscode()?,
            "Windows 缺少读取该 WebM 的媒体编解码器"
        );
        prepared.TranscodeAsync()?.join()?;
        Ok(())
    })();
    if native.is_ok() {
        return native;
    }
    // A user-installed FFmpeg can decode inputs unsupported by the system codecs.
    use std::os::windows::process::CommandExt;
    let fallback = Command::new("ffmpeg.exe")
        .creation_flags(0x08000000)
        .args(["-nostdin", "-y", "-i"])
        .arg(source)
        .args(["-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac"])
        .arg(destination)
        .output();
    if fallback.is_ok_and(|output| output.status.success()) {
        Ok(())
    } else {
        native
    }
}
