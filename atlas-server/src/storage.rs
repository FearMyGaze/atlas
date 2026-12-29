use anyhow::{anyhow, Context, Result};
use chrono::Utc;
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};

use crate::auth::AuthClient;
use crate::config::Config;
use crate::types::{ApiError, File as FileRecord, Quota, UploadSession};
use crate::validation::{is_safe_id, MAX_ACTIVE_UPLOADS_PER_USER};

fn file_type_to_dir(file_type: &str) -> Option<&'static str> {
    match file_type {
        "video" => Some("videos"),
        "audio" => Some("sounds"),
        "image" => Some("images"),
        "application" => Some("docs"),
        "document" => Some("docs"),
        "other" => Some("other"),
        _ => None,
    }
}

/// Removes path separators and "../" sequences to prevent traversal attacks.
pub fn sanitize_path_component(name: &str) -> String {
    name.trim().replace(['/', '\\'], "").replace("..", "")
}

/// Manager handles all filesystem operations for encrypted storage.
#[derive(Clone)]
pub struct Storage {
    cfg: Arc<Config>,
    auth: Arc<AuthClient>,
}

impl Storage {
    /// Creates a Storage manager and ensures the data directory exists.
    pub async fn new(cfg: Arc<Config>, auth: Arc<AuthClient>) -> Result<Self> {
        tokio::fs::create_dir_all(&cfg.data_path)
            .await
            .context("create data dir")?;
        Ok(Self { cfg, auth })
    }

    fn user_dir(&self, user_id: &str) -> PathBuf {
        Path::new(&self.cfg.data_path).join(sanitize_path_component(user_id))
    }

    fn file_path(&self, user_id: &str, file_id: &str, file_type: &str) -> PathBuf {
        let dir = file_type_to_dir(file_type).unwrap_or("other");
        self.user_dir(user_id)
            .join(dir)
            .join(format!("{}.enc", sanitize_path_component(file_id)))
    }

    fn thumbnail_path(&self, user_id: &str, file_id: &str) -> PathBuf {
        self.user_dir(user_id)
            .join("thumb")
            .join(format!("{}.enc", sanitize_path_component(file_id)))
    }

    fn upload_dir(&self, user_id: &str, upload_id: &str) -> PathBuf {
        self.user_dir(user_id)
            .join("tmp")
            .join(sanitize_path_component(upload_id))
    }

    fn upload_session_path(&self, user_id: &str, upload_id: &str) -> PathBuf {
        self.upload_dir(user_id, upload_id).join("session.json")
    }

    /// Ensures the per-user root folder (named after the user ID) and every
    /// standard storage subdirectory exist before any storage action.
    pub async fn ensure_user_dirs(&self, user_id: &str) -> Result<()> {
        let root = self.user_dir(user_id);
        tokio::fs::create_dir_all(&root)
            .await
            .with_context(|| format!("create user dir {}", root.display()))?;
        for sub in [
            "videos", "sounds", "images", "docs", "other", "thumb", "tmp",
        ] {
            let dir = root.join(sub);
            tokio::fs::create_dir_all(&dir)
                .await
                .with_context(|| format!("create user subdir {}", dir.display()))?;
        }
        Ok(())
    }

    // --- Quota ---

    async fn ensure_quota(&self, user_id: &str) -> Result<Quota> {
        match self.auth.get_quota(user_id).await {
            Ok(quota) => Ok(quota),
            Err(_) => {
                if let Err(err) = self
                    .auth
                    .create_quota(user_id, self.cfg.default_quota)
                    .await
                {
                    return Err(anyhow!("create quota: {}", err));
                }
                self.auth
                    .get_quota(user_id)
                    .await
                    .context("quota after create")
            }
        }
    }

    /// Returns an error if the user's storage quota is exceeded (blocks downloads at 100%+).
    pub async fn check_download_quota(&self, user_id: &str) -> Result<()> {
        let quota = self.ensure_quota(user_id).await.context("quota check")?;
        if quota.usage_bytes >= quota.quota_bytes {
            return Err(ApiError::new(
                403,
                "QUOTA_EXCEEDED_DOWNLOAD",
                "storage quota exceeded; downloads blocked",
            )
            .into());
        }
        Ok(())
    }

    // --- Upload sessions ---

    async fn load_upload_session(&self, user_id: &str, upload_id: &str) -> Result<UploadSession> {
        if !is_safe_id(upload_id) {
            return Err(
                ApiError::new(404, "UPLOAD_SESSION_NOT_FOUND", "upload session not found").into(),
            );
        }
        let data = match tokio::fs::read(self.upload_session_path(user_id, upload_id)).await {
            Ok(data) => data,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                return Err(ApiError::new(
                    404,
                    "UPLOAD_SESSION_NOT_FOUND",
                    "upload session not found",
                )
                .into())
            }
            Err(e) => return Err(anyhow!("read upload session: {}", e)),
        };
        let session: UploadSession = serde_json::from_slice(&data).map_err(|_| {
            ApiError::new(404, "UPLOAD_SESSION_NOT_FOUND", "upload session not found")
        })?;
        if session.user_id != user_id || session.id != upload_id {
            return Err(
                ApiError::new(404, "UPLOAD_SESSION_NOT_FOUND", "upload session not found").into(),
            );
        }
        if Utc::now() >= session.expires_at {
            let _ = tokio::fs::remove_dir_all(self.upload_dir(user_id, upload_id)).await;
            return Err(
                ApiError::new(404, "UPLOAD_SESSION_NOT_FOUND", "upload session expired").into(),
            );
        }
        Ok(session)
    }

    /// Returns metadata for an existing, unexpired upload session.
    pub async fn get_upload_session(
        &self,
        user_id: &str,
        upload_id: &str,
    ) -> Result<UploadSession> {
        self.load_upload_session(user_id, upload_id).await
    }

    async fn chunk_bytes_in_dir(dir: &Path) -> Result<i64> {
        let mut entries = match tokio::fs::read_dir(dir).await {
            Ok(entries) => entries,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(0),
            Err(e) => return Err(anyhow!("read upload dir: {}", e)),
        };
        let mut total: i64 = 0;
        while let Ok(Some(entry)) = entries.next_entry().await {
            let name = entry.file_name();
            if !name.to_string_lossy().starts_with("chunk-") {
                continue;
            }
            if let Ok(meta) = entry.metadata().await {
                if meta.is_file() {
                    total = total.saturating_add(meta.len() as i64);
                }
            }
        }
        Ok(total)
    }

    async fn pending_bytes_for_user(&self, user_id: &str) -> Result<i64> {
        let tmp_root = self.user_dir(user_id).join("tmp");
        let mut entries = match tokio::fs::read_dir(&tmp_root).await {
            Ok(entries) => entries,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(0),
            Err(e) => return Err(anyhow!("read user tmp dir: {}", e)),
        };
        let mut total: i64 = 0;
        while let Ok(Some(entry)) = entries.next_entry().await {
            if let Ok(meta) = entry.metadata().await {
                if meta.is_dir() {
                    total = total
                        .saturating_add(Self::chunk_bytes_in_dir(&entry.path()).await.unwrap_or(0));
                }
            }
        }
        Ok(total)
    }

    /// Creates a temporary directory and stores metadata for chunked uploads.
    pub async fn create_upload_session(
        &self,
        user_id: &str,
        session: &UploadSession,
    ) -> Result<()> {
        if !is_safe_id(user_id)
            || !is_safe_id(&session.id)
            || session.chunk_count < 1
            || session.total_size < 1
        {
            return Err(ApiError::new(400, "INVALID_REQUEST", "invalid upload session").into());
        }
        self.ensure_user_dirs(user_id).await?;
        self.cleanup_stale_uploads(user_id).await?;

        let tmp_root = self.user_dir(user_id).join("tmp");
        tokio::fs::create_dir_all(&tmp_root)
            .await
            .context("create user tmp dir")?;

        let mut active: usize = 0;
        if let Ok(mut entries) = tokio::fs::read_dir(&tmp_root).await {
            while let Ok(Some(entry)) = entries.next_entry().await {
                if let Ok(meta) = entry.metadata().await {
                    if meta.is_dir() {
                        active += 1;
                    }
                }
            }
        }
        if active >= MAX_ACTIVE_UPLOADS_PER_USER {
            return Err(
                ApiError::new(429, "TOO_MANY_UPLOADS", "too many in-progress uploads").into(),
            );
        }

        let dir = self.upload_dir(user_id, &session.id);
        tokio::fs::create_dir_all(&dir)
            .await
            .context("create upload dir")?;
        let meta = serde_json::to_vec(session).context("encode upload session")?;
        tokio::fs::write(self.upload_session_path(user_id, &session.id), meta)
            .await
            .context("write upload session metadata")
    }

    /// Writes a single chunk to disk, validating session state and quota.
    pub async fn save_chunk(
        &self,
        user_id: &str,
        upload_id: &str,
        chunk_index: i64,
        data: &[u8],
    ) -> Result<()> {
        let session = self.load_upload_session(user_id, upload_id).await?;
        self.ensure_user_dirs(user_id).await?;
        if chunk_index < 0 || chunk_index >= session.chunk_count {
            return Err(
                ApiError::new(400, "INVALID_CHUNK_INDEX", "chunk index out of range").into(),
            );
        }
        if data.len() as i64 > self.cfg.max_chunk_size {
            return Err(ApiError::new(
                400,
                "CHUNK_TOO_LARGE",
                "chunk exceeds maximum allowed size",
            )
            .into());
        }

        let dir = self.upload_dir(user_id, upload_id);
        let path = dir.join(format!("chunk-{:05}", chunk_index));
        let existing_index_size = match tokio::fs::metadata(&path).await {
            Ok(meta) => meta.len() as i64,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => 0,
            Err(e) => return Err(anyhow!("stat chunk: {}", e)),
        };

        let session_pending = Self::chunk_bytes_in_dir(&dir).await?;
        let new_session_total = session_pending
            .saturating_sub(existing_index_size)
            .saturating_add(data.len() as i64);
        if new_session_total > session.total_size {
            return Err(ApiError::new(
                400,
                "INVALID_REQUEST",
                "chunk data exceeds declared upload size",
            )
            .into());
        }

        let quota = self.ensure_quota(user_id).await.context("quota check")?;
        let all_pending = self.pending_bytes_for_user(user_id).await?;
        let delta = data.len() as i64 - existing_index_size;
        if quota
            .usage_bytes
            .saturating_add(all_pending)
            .saturating_add(delta)
            > quota.quota_bytes
        {
            return Err(ApiError::new(
                413,
                "QUOTA_EXCEEDED_CHUNK",
                "upload would exceed storage quota",
            )
            .into());
        }

        tokio::fs::write(&path, data)
            .await
            .with_context(|| format!("write chunk {}", path.display()))
    }

    /// Reads a single chunk from disk. Returns None if the chunk does not exist.
    pub async fn get_chunk(
        &self,
        user_id: &str,
        upload_id: &str,
        chunk_index: i64,
    ) -> Result<Option<Vec<u8>>> {
        if !is_safe_id(upload_id) || chunk_index < 0 {
            return Ok(None);
        }
        let path = self
            .upload_dir(user_id, upload_id)
            .join(format!("chunk-{:05}", chunk_index));
        match tokio::fs::read(&path).await {
            Ok(data) => Ok(Some(data)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(anyhow!("read chunk: {}", e)),
        }
    }

    /// Reads all chunks according to the stored upload metadata.
    pub async fn concatenate_chunks(
        &self,
        user_id: &str,
        upload_id: &str,
    ) -> Result<(Vec<u8>, UploadSession)> {
        let session = self.load_upload_session(user_id, upload_id).await?;
        let mut buf = Vec::with_capacity(session.total_size as usize);
        for i in 0..session.chunk_count {
            match self.get_chunk(user_id, upload_id, i).await? {
                Some(chunk) => buf.extend_from_slice(&chunk),
                None => {
                    return Err(ApiError::new(
                        400,
                        "INCOMPLETE_UPLOAD",
                        &format!("missing chunk {}/{}", i, session.chunk_count - 1),
                    )
                    .into());
                }
            }
        }
        Ok((buf, session))
    }

    /// Streams all chunks in order into the final encrypted file, verifying the
    /// declared size and computing its SHA-256 hash without loading the upload
    /// into memory.
    pub async fn finalize_upload(
        &self,
        user_id: &str,
        upload_id: &str,
        file_id: &str,
        file_type: &str,
    ) -> Result<(i64, String, UploadSession)> {
        let session = self.load_upload_session(user_id, upload_id).await?;
        if !is_safe_id(file_id) {
            return Err(ApiError::new(400, "INVALID_REQUEST", "invalid file id").into());
        }
        self.ensure_user_dirs(user_id).await?;
        let dir = self.upload_dir(user_id, upload_id);
        let assembled_path = dir.join("assembled.enc");
        let mut out = tokio::fs::File::create(&assembled_path)
            .await
            .with_context(|| format!("create assembled upload {}", assembled_path.display()))?;
        let mut hasher = Sha256::new();
        let mut total: i64 = 0;
        let mut buf = vec![0u8; 64 * 1024];

        for i in 0..session.chunk_count {
            let chunk_path = dir.join(format!("chunk-{:05}", i));
            let mut chunk = match tokio::fs::File::open(&chunk_path).await {
                Ok(file) => file,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                    let _ = tokio::fs::remove_file(&assembled_path).await;
                    return Err(ApiError::new(
                        400,
                        "INCOMPLETE_UPLOAD",
                        &format!("missing chunk {}/{}", i, session.chunk_count - 1),
                    )
                    .into());
                }
                Err(e) => {
                    let _ = tokio::fs::remove_file(&assembled_path).await;
                    return Err(anyhow!("open chunk {}: {}", i, e));
                }
            };
            loop {
                let n = chunk.read(&mut buf).await.context("read chunk")?;
                if n == 0 {
                    break;
                }
                total = total.saturating_add(n as i64);
                if total > session.total_size {
                    let _ = tokio::fs::remove_file(&assembled_path).await;
                    return Err(ApiError::new(
                        400,
                        "INTEGRITY_CHECK_FAILED",
                        &format!("size mismatch: expected {}, got more", session.total_size),
                    )
                    .into());
                }
                hasher.update(&buf[..n]);
                out.write_all(&buf[..n])
                    .await
                    .context("write assembled upload")?;
            }
        }
        out.flush().await.context("flush assembled upload")?;
        drop(out);

        if total != session.total_size {
            let _ = tokio::fs::remove_file(&assembled_path).await;
            return Err(ApiError::new(
                400,
                "INTEGRITY_CHECK_FAILED",
                &format!(
                    "size mismatch: expected {}, got {}",
                    session.total_size, total
                ),
            )
            .into());
        }

        let target_dir = self
            .user_dir(user_id)
            .join(file_type_to_dir(file_type).unwrap_or("other"));
        tokio::fs::create_dir_all(&target_dir)
            .await
            .context("create file dir")?;
        let dest_path = self.file_path(user_id, file_id, file_type);
        tokio::fs::rename(&assembled_path, &dest_path)
            .await
            .context("move assembled upload into storage")?;
        Ok((total, hex::encode(hasher.finalize()), session))
    }

    /// Copies a stored file into a caller-provided path using streaming I/O.
    pub async fn copy_file_to_path(
        &self,
        user_id: &str,
        file_id: &str,
        file_type: &str,
        dest: &Path,
    ) -> Result<()> {
        let source_path = self.file_path(user_id, file_id, file_type);
        let mut src = tokio::fs::File::open(&source_path)
            .await
            .with_context(|| format!("open stored file {}", source_path.display()))?;
        if let Some(parent) = dest.parent() {
            tokio::fs::create_dir_all(parent)
                .await
                .context("create copy destination dir")?;
        }
        let mut dst = tokio::fs::File::create(dest)
            .await
            .with_context(|| format!("create copy destination {}", dest.display()))?;
        tokio::io::copy(&mut src, &mut dst)
            .await
            .context("stream stored file")?;
        Ok(())
    }

    /// Returns the SHA-256 hash of a stored file, streaming from disk.
    pub async fn hash_file(
        &self,
        user_id: &str,
        file_id: &str,
        file_type: &str,
    ) -> Result<Option<String>> {
        let path = self.file_path(user_id, file_id, file_type);
        let mut file = match tokio::fs::File::open(&path).await {
            Ok(file) => file,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(anyhow!("open file for hashing: {}", e)),
        };
        let mut hasher = Sha256::new();
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            let n = file.read(&mut buf).await.context("read file for hashing")?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
        }
        Ok(Some(hex::encode(hasher.finalize())))
    }

    /// Removes stale temporary download/processing directories.
    pub async fn cleanup_stale_tmp(&self) -> Result<()> {
        let root = Path::new(&self.cfg.tmp_path);
        for sub in ["dl", "proc"] {
            let dir = root.join(sub);
            let mut entries = match tokio::fs::read_dir(&dir).await {
                Ok(entries) => entries,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                Err(e) => return Err(anyhow!("read tmp dir {}: {}", dir.display(), e)),
            };
            while let Ok(Some(entry)) = entries.next_entry().await {
                let path = entry.path();
                if !entry.metadata().await.map(|m| m.is_dir()).unwrap_or(false) {
                    continue;
                }
                let stale = entry
                    .metadata()
                    .await
                    .and_then(|m| m.modified())
                    .ok()
                    .and_then(|modified| modified.elapsed().ok())
                    .map(|age| age > Duration::from_secs(24 * 60 * 60))
                    .unwrap_or(false);
                if stale {
                    let _ = tokio::fs::remove_dir_all(&path).await;
                }
            }
        }
        Ok(())
    }

    /// Removes the temporary upload directory.
    pub async fn cleanup_upload_session(&self, user_id: &str, upload_id: &str) -> Result<()> {
        if !is_safe_id(upload_id) {
            return Ok(());
        }
        match tokio::fs::remove_dir_all(self.upload_dir(user_id, upload_id)).await {
            Ok(_) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(anyhow!("cleanup upload session: {}", e)),
        }
    }

    /// Removes expired or malformed temporary upload directories for a user.
    pub async fn cleanup_stale_uploads(&self, user_id: &str) -> Result<()> {
        let tmp_root = self.user_dir(user_id).join("tmp");
        let mut entries = match tokio::fs::read_dir(&tmp_root).await {
            Ok(entries) => entries,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
            Err(e) => return Err(anyhow!("read user tmp dir: {}", e)),
        };
        while let Ok(Some(entry)) = entries.next_entry().await {
            let path = entry.path();
            if !entry.metadata().await.map(|m| m.is_dir()).unwrap_or(false) {
                continue;
            }
            let remove = match tokio::fs::read(path.join("session.json")).await {
                Ok(data) => match serde_json::from_slice::<UploadSession>(&data) {
                    Ok(session) => Utc::now() >= session.expires_at,
                    Err(_) => true,
                },
                Err(_) => {
                    // Legacy/orphan directory: remove only when it is old.
                    match entry.metadata().await.and_then(|m| m.modified()) {
                        Ok(modified) => modified
                            .elapsed()
                            .map(|age| age > Duration::from_secs(24 * 60 * 60))
                            .unwrap_or(false),
                        Err(_) => false,
                    }
                }
            };
            if remove {
                let _ = tokio::fs::remove_dir_all(&path).await;
            }
        }
        Ok(())
    }

    /// Scans all user directories and removes stale upload directories.
    pub async fn cleanup_all_stale_uploads(&self) -> Result<()> {
        let mut entries = match tokio::fs::read_dir(&self.cfg.data_path).await {
            Ok(entries) => entries,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(()),
            Err(e) => return Err(anyhow!("read data dir: {}", e)),
        };
        while let Ok(Some(entry)) = entries.next_entry().await {
            if !entry.metadata().await.map(|m| m.is_dir()).unwrap_or(false) {
                continue;
            }
            let name = entry.file_name().to_string_lossy().into_owned();
            if !is_safe_id(&name) {
                continue;
            }
            if let Err(err) = self.cleanup_stale_uploads(&name).await {
                tracing::warn!(user_id = %name, error = %err, "cleanup stale uploads failed");
            }
        }
        Ok(())
    }

    // --- Encrypted file storage ---

    /// Writes encrypted data to the user's file path.
    pub async fn save_encrypted(
        &self,
        user_id: &str,
        file_id: &str,
        file_type: &str,
        data: &[u8],
    ) -> Result<()> {
        // Mirror Go: the directory is derived directly from the file-type map
        // (empty string for unknown types) while the final path falls back to
        // "other". Known types therefore work, and unknown types only succeed
        // when "other/" already exists.
        self.ensure_user_dirs(user_id).await?;
        let dir = self
            .user_dir(user_id)
            .join(file_type_to_dir(file_type).unwrap_or(""));
        tokio::fs::create_dir_all(&dir)
            .await
            .context("create file dir")?;
        let file_path = self.file_path(user_id, file_id, file_type);
        tokio::fs::write(&file_path, data)
            .await
            .with_context(|| format!("write encrypted file {}", file_path.display()))
    }

    /// Streams an already-encrypted file into storage and returns its size and SHA-256 hash.
    pub async fn save_encrypted_from_file(
        &self,
        user_id: &str,
        file_id: &str,
        file_type: &str,
        source: &Path,
    ) -> Result<(i64, String)> {
        self.ensure_user_dirs(user_id).await?;
        let dir = self
            .user_dir(user_id)
            .join(file_type_to_dir(file_type).unwrap_or("other"));
        tokio::fs::create_dir_all(&dir)
            .await
            .context("create file dir")?;
        let dest_path = self.file_path(user_id, file_id, file_type);
        let mut src = tokio::fs::File::open(source)
            .await
            .with_context(|| format!("open encrypted source {}", source.display()))?;
        let mut dst = tokio::fs::File::create(&dest_path)
            .await
            .with_context(|| format!("create encrypted file {}", dest_path.display()))?;
        let mut hasher = Sha256::new();
        let mut buf = vec![0u8; 64 * 1024];
        let mut total: i64 = 0;
        loop {
            let n = src.read(&mut buf).await.context("read encrypted source")?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
            dst.write_all(&buf[..n])
                .await
                .context("write encrypted destination")?;
            total = total.saturating_add(n as i64);
        }
        dst.flush().await.context("flush encrypted destination")?;
        Ok((total, hex::encode(hasher.finalize())))
    }

    /// Reads encrypted data from the user's file path.
    pub async fn read_encrypted(
        &self,
        user_id: &str,
        file_id: &str,
        file_type: &str,
    ) -> Result<Option<Vec<u8>>> {
        let path = self.file_path(user_id, file_id, file_type);
        match tokio::fs::read(&path).await {
            Ok(data) => Ok(Some(data)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(anyhow!("read encrypted file: {}", e)),
        }
    }

    /// Opens the file at the user's file path for streaming reads.
    pub async fn open_file(
        &self,
        user_id: &str,
        file_id: &str,
        file_type: &str,
    ) -> Result<Option<(tokio::fs::File, u64)>> {
        let path = self.file_path(user_id, file_id, file_type);
        let file = match tokio::fs::File::open(&path).await {
            Ok(file) => file,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(anyhow!("open file: {}", e)),
        };
        let metadata = file.metadata().await.context("stat file")?;
        Ok(Some((file, metadata.len())))
    }

    /// Removes the encrypted file from disk.
    pub async fn delete_file(&self, user_id: &str, file_id: &str, file_type: &str) -> Result<()> {
        let path = self.file_path(user_id, file_id, file_type);
        match tokio::fs::remove_file(&path).await {
            Ok(_) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(anyhow!("delete file: {}", e)),
        }
    }

    // --- Thumbnails ---

    /// Writes a thumbnail to disk.
    pub async fn save_thumbnail(&self, user_id: &str, file_id: &str, data: &[u8]) -> Result<()> {
        self.ensure_user_dirs(user_id).await?;
        let path = self.thumbnail_path(user_id, file_id);
        if let Some(dir) = path.parent() {
            tokio::fs::create_dir_all(dir)
                .await
                .context("create thumbnail dir")?;
        }
        tokio::fs::write(&path, data)
            .await
            .with_context(|| format!("write thumbnail {}", path.display()))
    }

    /// Reads a thumbnail from disk.
    #[allow(dead_code)]
    pub async fn read_thumbnail(&self, user_id: &str, file_id: &str) -> Result<Option<Vec<u8>>> {
        let path = self.thumbnail_path(user_id, file_id);
        match tokio::fs::read(&path).await {
            Ok(data) => Ok(Some(data)),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(anyhow!("read thumbnail: {}", e)),
        }
    }

    /// Opens the thumbnail file for streaming reads.
    pub async fn open_thumbnail(
        &self,
        user_id: &str,
        file_id: &str,
    ) -> Result<Option<(tokio::fs::File, u64)>> {
        let path = self.thumbnail_path(user_id, file_id);
        let file = match tokio::fs::File::open(&path).await {
            Ok(file) => file,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(anyhow!("open thumbnail: {}", e)),
        };
        let metadata = file.metadata().await.context("stat thumbnail")?;
        Ok(Some((file, metadata.len())))
    }

    /// Removes a thumbnail from disk.
    pub async fn delete_thumbnail(&self, user_id: &str, file_id: &str) -> Result<()> {
        let path = self.thumbnail_path(user_id, file_id);
        match tokio::fs::remove_file(&path).await {
            Ok(_) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(anyhow!("delete thumbnail: {}", e)),
        }
    }

    /// Returns the SHA-256 hex digest of data.
    pub fn compute_hash(&self, data: &[u8]) -> String {
        let mut hasher = Sha256::new();
        hasher.update(data);
        hex::encode(hasher.finalize())
    }

    /// Verifies a file's hash matches the expected value.
    pub async fn integrity_check(
        &self,
        user_id: &str,
        file_id: &str,
        file_type: &str,
        expected_hash: &str,
    ) -> Result<bool> {
        match self.hash_file(user_id, file_id, file_type).await? {
            None => Ok(false),
            Some(hash) => Ok(hash == expected_hash),
        }
    }

    /// Scans recently active files and marks corrupted ones.
    pub async fn run_integrity_check(&self) -> Result<()> {
        let records = self
            .auth
            .list_all("files")
            .await
            .context("list files for integrity check")?;

        for raw in records {
            let mut f: FileRecord = match serde_json::from_value(raw) {
                Ok(file) => file,
                Err(_) => continue,
            };
            if f.status != "ready" {
                continue;
            }
            match f.accessed_at.time() {
                Some(accessed) => {
                    let elapsed = Utc::now()
                        .signed_duration_since(accessed)
                        .to_std()
                        .unwrap_or(Duration::ZERO);
                    if elapsed > self.cfg.integrity_cron_interval {
                        continue;
                    }
                }
                None => continue,
            }
            let ok = match self
                .integrity_check(&f.user_id, &f.id, &f.file_type, &f.encrypted_hash)
                .await
            {
                Ok(ok) => ok,
                Err(_) => continue,
            };
            if !ok {
                f.status = "corrupted".to_string();
                let _ = self.auth.update_file(&f).await;
            }
        }
        Ok(())
    }

    /// Returns the number of active files for a user.
    #[allow(dead_code)]
    pub async fn count_files(&self, user_id: &str) -> Result<usize> {
        let files = self.auth.list_file_records(user_id, None, false).await?;
        Ok(files.len())
    }
}

// Re-export FileRecord for type clarity in callers that need the record type alongside storage.
#[allow(dead_code)]
pub type StoredFileRecord = FileRecord;
