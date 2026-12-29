use rand::{rngs::OsRng, RngCore};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;
use tokio::process::Command;

use crate::auth::AuthClient;
use crate::config::Config;
use crate::storage::Storage;
use crate::types::ProcessingJob;

/// Handles background file processing jobs (thumbnail generation) and
/// periodic integrity checks.
#[derive(Clone)]
pub struct Processor {
    cfg: Arc<Config>,
    store: Storage,
    auth: Arc<AuthClient>,
}

impl Processor {
    pub fn new(cfg: Arc<Config>, store: Storage, auth: Arc<AuthClient>) -> Self {
        Self { cfg, store, auth }
    }

    /// Creates a processing job record and starts processing asynchronously.
    pub async fn enqueue(
        self: Arc<Self>,
        user_id: String,
        file_id: String,
        mime: String,
        file_type: String,
    ) {
        let job = ProcessingJob {
            id: new_job_id(),
            user_id,
            file_id,
            job_type: "auto".to_string(),
            status: "pending".to_string(),
            error_log: String::new(),
            created_at: crate::types::PbTime::now(),
        };
        if let Err(err) = self.auth.create_processing_job(&job).await {
            tracing::error!(file_id = %job.file_id, error = %err, "failed to enqueue job");
            return;
        }
        tokio::spawn(async move {
            self.process_job(job, file_type, mime).await;
        });
    }

    async fn process_job(&self, mut job: ProcessingJob, file_type: String, mime: String) {
        job.status = "processing".to_string();
        let _ = self.auth.update_processing_job(&job).await;

        if is_video(&mime) {
            self.process_video(&job, &file_type).await;
        } else if is_audio(&mime) {
            self.process_audio(&job, &file_type).await;
        } else if is_image(&mime) {
            self.process_image(&job, &file_type).await;
        } else {
            tracing::info!(mime = %mime, file_id = %job.file_id, "no processing needed for file type");
        }

        job.status = "done".to_string();
        let _ = self.auth.update_processing_job(&job).await;
    }

    async fn stage_input(
        &self,
        job: &ProcessingJob,
        file_type: &str,
        tmp_dir: &Path,
        name: &str,
    ) -> Option<PathBuf> {
        let input_path = tmp_dir.join(name);
        if let Err(err) = self
            .store
            .copy_file_to_path(&job.user_id, &job.file_id, file_type, &input_path)
            .await
        {
            tracing::error!(file_id = %job.file_id, error = %err, "failed to stage stored file");
            let _ = tokio::fs::remove_dir_all(tmp_dir).await;
            return None;
        }
        Some(input_path)
    }

    async fn process_video(&self, job: &ProcessingJob, file_type: &str) {
        tracing::info!(file_id = %job.file_id, "processing video");
        let tmp_dir = Path::new(&self.cfg.tmp_path)
            .join("proc")
            .join(&job.file_id);
        let input_path = match self
            .stage_input(job, file_type, &tmp_dir, "input.mp4")
            .await
        {
            Some(path) => path,
            None => return,
        };

        self.generate_video_thumbnail(job, &input_path).await;
        let _ = tokio::fs::remove_dir_all(&tmp_dir).await;
    }

    async fn generate_video_thumbnail(&self, job: &ProcessingJob, input_path: &Path) {
        let tmp_dir = input_path.parent().unwrap_or_else(|| Path::new("."));
        let thumbnail_path = tmp_dir.join("thumbnail.jpg");

        if !extract_video_thumbnail(input_path, &thumbnail_path).await {
            tracing::warn!(file_id = %job.file_id, "video thumbnail failed");
            return;
        }

        let data = match tokio::fs::read(&thumbnail_path).await {
            Ok(data) if !data.is_empty() => data,
            _ => return,
        };
        if let Err(err) = self
            .store
            .save_thumbnail(&job.user_id, &job.file_id, &data)
            .await
        {
            tracing::error!(file_id = %job.file_id, error = %err, "failed to save video thumbnail");
            return;
        }
        self.mark_has_thumbnail(&job.user_id, &job.file_id).await;
    }

    async fn process_audio(&self, job: &ProcessingJob, file_type: &str) {
        tracing::info!(file_id = %job.file_id, "processing audio");
        self.generate_thumbnail(job, file_type, "audio").await;
    }

    async fn process_image(&self, job: &ProcessingJob, file_type: &str) {
        tracing::info!(file_id = %job.file_id, "processing image");
        self.generate_thumbnail(job, file_type, "image").await;
    }

    async fn generate_thumbnail(&self, job: &ProcessingJob, file_type: &str, media_type: &str) {
        let tmp_dir = Path::new(&self.cfg.tmp_path)
            .join("proc")
            .join(&job.file_id);
        let input_path = match self.stage_input(job, file_type, &tmp_dir, "input").await {
            Some(path) => path,
            None => return,
        };

        let thumbnail_path = tmp_dir.join("thumbnail.jpg");
        let input_str = input_path.to_string_lossy().into_owned();
        let thumb_str = thumbnail_path.to_string_lossy().into_owned();

        let mut thumb_data: Option<Vec<u8>> = None;
        if media_type == "image" {
            let run = Command::new("ffmpeg")
                .args([
                    "-y",
                    "-nostdin",
                    "-i",
                    &input_str,
                    "-vf",
                    "scale=100:100",
                    "-q:v",
                    "2",
                    &thumb_str,
                ])
                .output()
                .await;
            match run {
                Ok(out) if out.status.success() => {}
                Ok(out) => {
                    tracing::error!(
                        file_id = %job.file_id,
                        error = %String::from_utf8_lossy(&out.stderr),
                        "image thumbnail failed"
                    );
                    let _ = tokio::fs::remove_dir_all(&tmp_dir).await;
                    return;
                }
                Err(err) => {
                    tracing::error!(file_id = %job.file_id, error = %err, "image thumbnail failed");
                    let _ = tokio::fs::remove_dir_all(&tmp_dir).await;
                    return;
                }
            }
            if let Ok(d) = tokio::fs::read(&thumbnail_path).await {
                if !d.is_empty() {
                    thumb_data = Some(d);
                }
            }
        } else {
            // Try extracting embedded cover art first.
            let cover = Command::new("ffmpeg")
                .args([
                    "-y", "-nostdin", "-i", &input_str, "-map", "0:v", "-c:v", "mjpeg", "-s",
                    "100x100", "-f", "image2", &thumb_str,
                ])
                .output()
                .await;
            if matches!(cover, Ok(o) if o.status.success()) {
                if let Ok(d) = tokio::fs::read(&thumbnail_path).await {
                    if !d.is_empty() {
                        thumb_data = Some(d);
                    }
                }
            }
            if thumb_data.is_none() {
                // Fallback: generate a waveform thumbnail.
                let run = Command::new("ffmpeg")
                    .args([
                        "-y",
                        "-nostdin",
                        "-i",
                        &input_str,
                        "-filter_complex",
                        "showwavespic=s=100x100",
                        "-frames:v",
                        "1",
                        &thumb_str,
                    ])
                    .output()
                    .await;
                match run {
                    Ok(out) if out.status.success() => {}
                    Ok(out) => {
                        tracing::error!(
                            file_id = %job.file_id,
                            error = %String::from_utf8_lossy(&out.stderr),
                            "audio thumbnail failed"
                        );
                        let _ = tokio::fs::remove_dir_all(&tmp_dir).await;
                        return;
                    }
                    Err(err) => {
                        tracing::error!(file_id = %job.file_id, error = %err, "audio thumbnail failed");
                        let _ = tokio::fs::remove_dir_all(&tmp_dir).await;
                        return;
                    }
                }
                if let Ok(d) = tokio::fs::read(&thumbnail_path).await {
                    if !d.is_empty() {
                        thumb_data = Some(d);
                    }
                }
            }
        }

        let thumb_data = match thumb_data {
            Some(data) => data,
            None => {
                let _ = tokio::fs::remove_dir_all(&tmp_dir).await;
                return;
            }
        };
        if let Err(err) = self
            .store
            .save_thumbnail(&job.user_id, &job.file_id, &thumb_data)
            .await
        {
            tracing::error!(file_id = %job.file_id, error = %err, "failed to save thumbnail");
            let _ = tokio::fs::remove_dir_all(&tmp_dir).await;
            return;
        }
        self.mark_has_thumbnail(&job.user_id, &job.file_id).await;
        let _ = tokio::fs::remove_dir_all(&tmp_dir).await;
    }

    /// Runs integrity checks periodically. Sleeps first, then checks every interval.
    pub async fn start_worker(self: Arc<Self>, interval: Duration) {
        loop {
            tokio::time::sleep(interval).await;
            tracing::info!("running integrity check");
            if let Err(err) = self.store.run_integrity_check().await {
                tracing::error!(error = %err, "integrity check failed");
            }
        }
    }

    async fn mark_has_thumbnail(&self, user_id: &str, file_id: &str) {
        match self.auth.get_file(user_id, file_id).await {
            Ok(Some(mut file)) => {
                file.has_thumbnail = true;
                if let Err(err) = self.auth.update_file(&file).await {
                    tracing::error!(file_id = %file_id, error = %err, "markHasThumbnail: update file");
                }
            }
            Ok(None) => {}
            Err(err) => {
                tracing::error!(file_id = %file_id, error = %err, "markHasThumbnail: get file");
            }
        }
    }
}

/// Extracts a representative frame from a video into a JPEG thumbnail. It
/// seeks a couple of seconds in first so the opening black frame is skipped,
/// then falls back to earlier timestamps for very short clips. Returns true
/// when a non-empty thumbnail was written.
pub(crate) async fn extract_video_thumbnail(input_path: &Path, thumbnail_path: &Path) -> bool {
    for seek in ["2", "1", "0"] {
        let _ = tokio::fs::remove_file(thumbnail_path).await;
        let mut cmd = Command::new("ffmpeg");
        cmd.arg("-y").arg("-nostdin");
        if seek != "0" {
            cmd.arg("-ss").arg(seek);
        }
        cmd.arg("-i")
            .arg(input_path)
            .arg("-frames:v")
            .arg("1")
            .arg("-vf")
            .arg("scale=320:240:force_original_aspect_ratio=increase,crop=320:240")
            .arg("-q:v")
            .arg("2")
            .arg(thumbnail_path);
        match cmd.output().await {
            Ok(out) if out.status.success() => {
                let non_empty = tokio::fs::metadata(thumbnail_path)
                    .await
                    .map(|m| m.len() > 0)
                    .unwrap_or(false);
                if non_empty {
                    return true;
                }
            }
            Ok(_) => {}
            Err(_) => return false,
        }
    }
    false
}

fn is_video(mime: &str) -> bool {
    matches!(
        mime,
        "video/mp4"
            | "video/webm"
            | "video/ogg"
            | "video/quicktime"
            | "video/x-matroska"
            | "video/avi"
    )
}

fn is_audio(mime: &str) -> bool {
    matches!(
        mime,
        "audio/mpeg"
            | "audio/mp3"
            | "audio/wav"
            | "audio/ogg"
            | "audio/flac"
            | "audio/aac"
            | "audio/m4a"
    )
}

fn is_image(mime: &str) -> bool {
    matches!(
        mime,
        "image/jpeg" | "image/png" | "image/webp" | "image/gif" | "image/bmp" | "image/tiff"
    )
}

fn new_job_id() -> String {
    const CHARSET: &[u8] = b"abcdefghijklmnopqrstuvwxyz0123456789";
    let mut b = [0u8; 15];
    OsRng.fill_bytes(&mut b);
    for v in &mut b {
        *v = CHARSET[(*v as usize) % CHARSET.len()];
    }
    String::from_utf8_lossy(&b).into_owned()
}
