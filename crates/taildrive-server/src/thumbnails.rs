use std::{
    io::Cursor,
    path::{Path, PathBuf},
    sync::Arc,
    time::{Duration, SystemTime},
};

use axum::{
    body::Body,
    http::{HeaderMap, StatusCode, header},
    response::Response,
};
use futures_util::TryStreamExt;
use image::{
    DynamicImage, GenericImageView, ImageDecoder, ImageFormat, ImageReader,
    codecs::jpeg::JpegEncoder, metadata::Orientation,
};
use taildrive_core::path::DrivePath;
use tokio::{fs, io::AsyncWriteExt, process::Command, sync::Semaphore};

use crate::{
    db::{self, Entry},
    drive::Drive,
    error::{ApiError, ApiResult},
};

const MAX_CACHE_BYTES: u64 = 512 * 1024 * 1024;
const MAX_IMAGE_SOURCE_BYTES: u64 = 128 * 1024 * 1024;
const MAX_VIDEO_SOURCE_BYTES: u64 = 512 * 1024 * 1024;
const MAX_CONCURRENT_JOBS: usize = 4;
const THUMB_JPEG_QUALITY: u8 = 78;
const PREVIEW_JPEG_QUALITY: u8 = 84;
const SUBPROCESS_TIMEOUT: Duration = Duration::from_secs(15);
/// Raise this when the rendered pixels change, so old cache entries and ETags stop matching.
const RENDER_REVISION: u32 = 2;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum MediaKind {
    RustImage,
    NativeImage,
    Video,
    Pdf,
}

pub(crate) struct ThumbnailService {
    cache_dir: PathBuf,
    semaphore: Arc<Semaphore>,
}

pub(crate) struct ThumbnailResult {
    pub(crate) bytes: Vec<u8>,
    pub(crate) etag: String,
}

impl ThumbnailService {
    pub(crate) fn new(data_dir: &Path) -> Self {
        Self {
            cache_dir: data_dir.join("thumbnails"),
            semaphore: Arc::new(Semaphore::new(MAX_CONCURRENT_JOBS)),
        }
    }

    pub(crate) fn clamp_size(requested: Option<u32>) -> u32 {
        match requested.unwrap_or(256) {
            0..=160 => 128,
            161..=384 => 256,
            385..=800 => 512,
            _ => 1600,
        }
    }

    pub(crate) fn classify(name: &str, mime: Option<&str>) -> Option<MediaKind> {
        let mime_lower = mime.unwrap_or("").to_ascii_lowercase();
        let ext = Path::new(name)
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.to_ascii_lowercase())
            .unwrap_or_default();

        if mime_lower == "image/svg+xml" || ext == "svg" {
            return None;
        }
        if matches!(
            mime_lower.as_str(),
            "image/jpeg" | "image/png" | "image/webp" | "image/gif" | "image/bmp" | "image/tiff"
        ) || matches!(
            ext.as_str(),
            "jpg" | "jpeg" | "png" | "webp" | "gif" | "bmp" | "tif" | "tiff"
        ) {
            return Some(MediaKind::RustImage);
        }
        if matches!(
            mime_lower.as_str(),
            "image/heic" | "image/heif" | "image/avif"
        ) || matches!(
            ext.as_str(),
            "heic" | "heif" | "avif" | "dng" | "cr2" | "nef" | "arw"
        ) {
            return Some(MediaKind::NativeImage);
        }
        if mime_lower.starts_with("video/")
            || matches!(
                ext.as_str(),
                "mp4" | "mov" | "m4v" | "webm" | "mkv" | "avi" | "3gp" | "mts"
            )
        {
            return Some(MediaKind::Video);
        }
        if mime_lower == "application/pdf" || ext == "pdf" {
            return Some(MediaKind::Pdf);
        }
        None
    }

    pub(crate) async fn get_or_generate(
        &self,
        drive: &Arc<Drive>,
        path: DrivePath,
        requested_size: Option<u32>,
    ) -> ApiResult<ThumbnailResult> {
        let bucket = Self::clamp_size(requested_size);
        let entry: Entry = drive
            .db
            .run(move |conn| db::require(conn, &path)?.require_file())
            .await?;

        let kind =
            Self::classify(&entry.item.name, entry.item.mime.as_deref()).ok_or_else(|| {
                ApiError::new(
                    StatusCode::UNSUPPORTED_MEDIA_TYPE,
                    "ERR_UNSUPPORTED_MEDIA",
                    "thumbnails are only supported for image, video, and PDF files",
                )
            })?;

        let max_bytes = match kind {
            MediaKind::Video => MAX_VIDEO_SOURCE_BYTES,
            MediaKind::RustImage | MediaKind::NativeImage | MediaKind::Pdf => {
                MAX_IMAGE_SOURCE_BYTES
            }
        };
        if entry.item.size_bytes == 0 || entry.item.size_bytes > max_bytes {
            return Err(ApiError::new(
                StatusCode::UNSUPPORTED_MEDIA_TYPE,
                "ERR_UNSUPPORTED_MEDIA",
                "file size is outside thumbnail limits",
            ));
        }

        let sha = entry
            .item
            .sha256
            .clone()
            .filter(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()))
            .ok_or_else(|| ApiError::internal("file entry missing valid sha256"))?;
        let object_key = entry
            .key
            .clone()
            .ok_or_else(|| ApiError::internal("file entry missing object key"))?;

        let etag = format!("\"{sha}-{bucket}-r{RENDER_REVISION}\"");
        let cache_path = self.cache_dir.join(format!("{sha}_{bucket}_r{RENDER_REVISION}.jpg"));
        if let Ok(cached) = fs::read(&cache_path).await
            && !cached.is_empty()
        {
            return Ok(ThumbnailResult {
                bytes: cached,
                etag,
            });
        }

        let _permit = self
            .semaphore
            .acquire()
            .await
            .map_err(|err| ApiError::internal(err.to_string()))?;

        // Re-check cache after acquiring semaphore in case another request just populated it.
        if let Ok(cached) = fs::read(&cache_path).await
            && !cached.is_empty()
        {
            return Ok(ThumbnailResult {
                bytes: cached,
                etag,
            });
        }

        let generated = match kind {
            MediaKind::RustImage => {
                let raw = read_object_bytes(drive, &object_key, entry.item.size_bytes).await?;
                let name = entry.item.name.clone();
                let mime = entry.item.mime.clone();
                tokio::task::spawn_blocking(move || {
                    render_rust_image(&raw, &name, mime.as_deref(), bucket)
                })
                .await
                .map_err(|err| ApiError::internal(err.to_string()))??
            }
            MediaKind::NativeImage | MediaKind::Video | MediaKind::Pdf => {
                let staged =
                    stage_object_temp(drive, &object_key, entry.item.size_bytes, &entry.item.name)
                        .await?;
                let result = render_external_media(staged.path(), kind, bucket).await;
                drop(staged);
                result?
            }
        };

        if let Err(err) = self.write_cache(&cache_path, &generated).await {
            tracing::warn!(%err, "failed to write thumbnail cache entry");
        }

        Ok(ThumbnailResult {
            bytes: generated,
            etag,
        })
    }

    pub(crate) async fn serve_response(
        &self,
        drive: &Arc<Drive>,
        path: DrivePath,
        requested_size: Option<u32>,
        headers: &HeaderMap,
    ) -> ApiResult<Response> {
        let thumb = self.get_or_generate(drive, path, requested_size).await?;
        let matches_etag = headers
            .get(header::IF_NONE_MATCH)
            .and_then(|v| v.to_str().ok())
            .is_some_and(|raw| raw.trim() == thumb.etag || raw.trim() == "*");
        if matches_etag {
            return Response::builder()
                .status(StatusCode::NOT_MODIFIED)
                .header(header::ETAG, thumb.etag)
                .header(header::CACHE_CONTROL, "public, max-age=31536000, immutable")
                .body(Body::empty())
                .map_err(|err| ApiError::internal(err.to_string()));
        }
        Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, "image/jpeg")
            .header(header::CONTENT_LENGTH, thumb.bytes.len().to_string())
            .header(header::ETAG, thumb.etag)
            .header(header::CACHE_CONTROL, "public, max-age=31536000, immutable")
            .body(Body::from(thumb.bytes))
            .map_err(|err| ApiError::internal(err.to_string()))
    }

    async fn write_cache(&self, cache_path: &Path, bytes: &[u8]) -> std::io::Result<()> {
        fs::create_dir_all(&self.cache_dir).await?;
        let tmp_name = format!(".tmp-{}-{}.jpg", std::process::id(), uuid::Uuid::now_v7());
        let tmp_path = self.cache_dir.join(tmp_name);
        fs::write(&tmp_path, bytes).await?;
        fs::rename(&tmp_path, cache_path).await?;
        let cache_dir = self.cache_dir.clone();
        tokio::spawn(async move {
            let _ = prune_cache_if_needed(&cache_dir).await;
        });
        Ok(())
    }
}

async fn read_object_bytes(drive: &Arc<Drive>, key: &str, size: u64) -> ApiResult<Vec<u8>> {
    let mut stream = drive
        .storage
        .open(key, 0..size)
        .await
        .map_err(|err| ApiError::internal(err.to_string()))?;
    let mut out = Vec::with_capacity(usize::try_from(size).unwrap_or(0));
    while let Some(chunk) = stream
        .try_next()
        .await
        .map_err(|err| ApiError::internal(err.to_string()))?
    {
        out.extend_from_slice(&chunk);
    }
    Ok(out)
}

async fn stage_object_temp(
    drive: &Arc<Drive>,
    key: &str,
    size: u64,
    name: &str,
) -> ApiResult<tempfile::NamedTempFile> {
    let ext = Path::new(name)
        .extension()
        .and_then(|e| e.to_str())
        .filter(|e| e.len() <= 10 && e.chars().all(|c| c.is_ascii_alphanumeric()))
        .unwrap_or("bin");
    let temp = tempfile::Builder::new()
        .prefix("td-thumb-")
        .suffix(&format!(".{ext}"))
        .tempfile()
        .map_err(|err| ApiError::internal(err.to_string()))?;
    let path = temp.path().to_path_buf();
    let mut file = fs::File::create(&path)
        .await
        .map_err(|err| ApiError::internal(err.to_string()))?;
    let mut stream = drive
        .storage
        .open(key, 0..size)
        .await
        .map_err(|err| ApiError::internal(err.to_string()))?;
    while let Some(chunk) = stream
        .try_next()
        .await
        .map_err(|err| ApiError::internal(err.to_string()))?
    {
        file.write_all(&chunk)
            .await
            .map_err(|err| ApiError::internal(err.to_string()))?;
    }
    file.flush()
        .await
        .map_err(|err| ApiError::internal(err.to_string()))?;
    Ok(temp)
}

fn render_rust_image(
    raw: &[u8],
    name: &str,
    mime: Option<&str>,
    max_px: u32,
) -> ApiResult<Vec<u8>> {
    let format = guess_image_format(raw, name, mime);
    let img = match format {
        Some(fmt) => {
            image::load_from_memory_with_format(raw, fmt).or_else(|_| image::load_from_memory(raw))
        }
        None => image::load_from_memory(raw),
    }
    .map_err(|_| {
        ApiError::new(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "ERR_UNSUPPORTED_MEDIA",
            "could not decode image for thumbnail",
        )
    })?;
    let mut resized = resize_preserving_aspect(img, max_px);
    resized.apply_orientation(orientation(raw));
    let quality = if max_px >= 1000 {
        PREVIEW_JPEG_QUALITY
    } else {
        THUMB_JPEG_QUALITY
    };
    encode_jpeg(&resized, quality)
}

/// Cameras store the sensor's pixels and describe the rotation in the metadata.
fn orientation(raw: &[u8]) -> Orientation {
    ImageReader::new(Cursor::new(raw))
        .with_guessed_format()
        .ok()
        .and_then(|reader| reader.into_decoder().ok()?.orientation().ok())
        .unwrap_or(Orientation::NoTransforms)
}

fn guess_image_format(raw: &[u8], name: &str, mime: Option<&str>) -> Option<ImageFormat> {
    if let Ok(fmt) = image::guess_format(raw) {
        return Some(fmt);
    }
    if let Some(m) = mime
        && let Some(fmt) = ImageFormat::from_mime_type(m)
    {
        return Some(fmt);
    }
    ImageFormat::from_path(name).ok()
}

fn resize_preserving_aspect(img: DynamicImage, max_px: u32) -> DynamicImage {
    let (w, h) = img.dimensions();
    if w <= max_px && h <= max_px {
        img
    } else {
        img.thumbnail(max_px, max_px)
    }
}

fn encode_jpeg(img: &DynamicImage, quality: u8) -> ApiResult<Vec<u8>> {
    let rgb = img.to_rgb8();
    let mut out = Cursor::new(Vec::with_capacity(16 * 1024));
    let mut encoder = JpegEncoder::new_with_quality(&mut out, quality);
    encoder
        .encode_image(&rgb)
        .map_err(|err| ApiError::internal(err.to_string()))?;
    Ok(out.into_inner())
}

async fn render_external_media(input: &Path, kind: MediaKind, max_px: u32) -> ApiResult<Vec<u8>> {
    let out_file = tempfile::Builder::new()
        .prefix("td-thumb-out-")
        .suffix(".jpg")
        .tempfile()
        .map_err(|err| ApiError::internal(err.to_string()))?;
    let out_path = out_file.path().to_path_buf();

    // 1. Prefer bundled macOS native helper (AVAssetImageGenerator / CGPDFDocument / CGImageSource).
    if let Some(helper) = find_media_thumb_helper()
        && run_with_timeout(
            Command::new(&helper)
                .arg(input)
                .arg(&out_path)
                .arg(max_px.to_string()),
        )
        .await
        && let Ok(bytes) = fs::read(&out_path).await
        && !bytes.is_empty()
    {
        return Ok(bytes);
    }

    // 2. Fallback: ffmpeg for videos.
    if kind == MediaKind::Video {
        let vf = format!(
            "scale='min({max_px},iw)':'min({max_px},ih)':force_original_aspect_ratio=decrease"
        );
        if run_with_timeout(
            Command::new("ffmpeg")
                .args([
                    "-hide_banner",
                    "-loglevel",
                    "error",
                    "-y",
                    "-ss",
                    "00:00:00.500",
                    "-i",
                ])
                .arg(input)
                .args(["-frames:v", "1", "-vf", &vf, "-q:v", "5"])
                .arg(&out_path),
        )
        .await
            && let Ok(bytes) = fs::read(&out_path).await
            && !bytes.is_empty()
        {
            return Ok(bytes);
        }
    }

    // 3. Fallback on macOS: /usr/bin/sips for HEIC/HEIF/PDF.
    #[cfg(target_os = "macos")]
    if matches!(kind, MediaKind::NativeImage | MediaKind::Pdf)
        && run_with_timeout(
            Command::new("/usr/bin/sips")
                .args(["-s", "format", "jpeg", "-s", "formatOptions", "78", "-Z"])
                .arg(max_px.to_string())
                .arg(input)
                .arg("--out")
                .arg(&out_path),
        )
        .await
        && let Ok(bytes) = fs::read(&out_path).await
        && !bytes.is_empty()
    {
        return Ok(bytes);
    }

    Err(ApiError::new(
        StatusCode::UNSUPPORTED_MEDIA_TYPE,
        "ERR_UNSUPPORTED_MEDIA",
        "unable to generate thumbnail for this media format",
    ))
}

fn find_media_thumb_helper() -> Option<PathBuf> {
    if let Ok(exe) = std::env::current_exe()
        && let Some(dir) = exe.parent()
    {
        let sibling = dir.join("taildrive-media-thumb");
        if sibling.is_file() {
            return Some(sibling);
        }
    }
    None
}

async fn run_with_timeout(cmd: &mut Command) -> bool {
    cmd.kill_on_drop(true)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    match tokio::time::timeout(SUBPROCESS_TIMEOUT, cmd.status()).await {
        Ok(Ok(status)) => status.success(),
        _ => false,
    }
}

async fn prune_cache_if_needed(cache_dir: &Path) -> std::io::Result<()> {
    let mut entries: Vec<(PathBuf, u64, SystemTime)> = Vec::new();
    let mut total: u64 = 0;
    let mut rd = fs::read_dir(cache_dir).await?;
    while let Some(entry) = rd.next_entry().await? {
        let meta = match entry.metadata().await {
            Ok(m) if m.is_file() => m,
            _ => continue,
        };
        let len = meta.len();
        total = total.saturating_add(len);
        let modified = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
        entries.push((entry.path(), len, modified));
    }
    if total <= MAX_CACHE_BYTES {
        return Ok(());
    }
    entries.sort_by_key(|(_, _, modified)| *modified);
    let target = MAX_CACHE_BYTES * 3 / 4;
    for (path, len, _) in entries {
        if total <= target {
            break;
        }
        if fs::remove_file(&path).await.is_ok() {
            total = total.saturating_sub(len);
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{Rgb, RgbImage};

    #[test]
    fn size_clamps_to_bounded_buckets() {
        assert_eq!(ThumbnailService::clamp_size(None), 256);
        assert_eq!(ThumbnailService::clamp_size(Some(64)), 128);
        assert_eq!(ThumbnailService::clamp_size(Some(200)), 256);
        assert_eq!(ThumbnailService::clamp_size(Some(512)), 512);
        assert_eq!(ThumbnailService::clamp_size(Some(4096)), 1600);
    }

    #[test]
    fn classifies_supported_media_formats() {
        assert_eq!(
            ThumbnailService::classify("photo.jpg", Some("image/jpeg")),
            Some(MediaKind::RustImage)
        );
        assert_eq!(
            ThumbnailService::classify("photo.HEIC", None),
            Some(MediaKind::NativeImage)
        );
        assert_eq!(
            ThumbnailService::classify("clip.mp4", Some("video/mp4")),
            Some(MediaKind::Video)
        );
        assert_eq!(
            ThumbnailService::classify("doc.pdf", Some("application/pdf")),
            Some(MediaKind::Pdf)
        );
        assert_eq!(
            ThumbnailService::classify("icon.svg", Some("image/svg+xml")),
            None
        );
        assert_eq!(
            ThumbnailService::classify("notes.md", Some("text/markdown")),
            None
        );
    }

    #[test]
    fn renders_jpeg_thumbnail_preserving_aspect_ratio() {
        let src = DynamicImage::ImageRgb8(RgbImage::from_pixel(800, 400, Rgb([24, 120, 210])));
        let mut png_bytes = Cursor::new(Vec::new());
        src.write_to(&mut png_bytes, ImageFormat::Png).unwrap();

        let thumb =
            render_rust_image(&png_bytes.into_inner(), "wide.png", Some("image/png"), 256).unwrap();
        let decoded = image::load_from_memory_with_format(&thumb, ImageFormat::Jpeg).unwrap();
        assert_eq!(decoded.dimensions(), (256, 128));
    }

    #[test]
    fn jpeg_thumbnail_follows_the_exif_orientation() {
        // Red left half, blue right half. Orientation 6 means "rotate 90 degrees clockwise".
        let src = RgbImage::from_fn(640, 320, |x, _| {
            if x < 320 { Rgb([220, 20, 20]) } else { Rgb([20, 20, 220]) }
        });
        let mut jpeg = Cursor::new(Vec::new());
        src.write_to(&mut jpeg, ImageFormat::Jpeg).unwrap();
        let mut exif = b"Exif\0\0MM\0\x2a\0\0\0\x08\0\x01".to_vec();
        exif.extend_from_slice(&[0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0]);
        let mut photo = vec![0xff, 0xd8, 0xff, 0xe1, 0, exif.len() as u8 + 2];
        photo.extend(exif);
        photo.extend_from_slice(&jpeg.into_inner()[2..]);

        let thumb = render_rust_image(&photo, "portrait.jpg", Some("image/jpeg"), 256).unwrap();
        let thumb = image::load_from_memory_with_format(&thumb, ImageFormat::Jpeg).unwrap();
        assert_eq!(thumb.dimensions(), (128, 256));
        let pixel = |y| thumb.get_pixel(64, y).0;
        assert!(pixel(40)[0] > 150 && pixel(40)[2] < 100, "red belongs at the top");
        assert!(pixel(216)[2] > 150 && pixel(216)[0] < 100, "blue belongs at the bottom");
    }
}
