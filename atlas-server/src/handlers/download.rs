use axum::body::Body;
use axum::extract::{Path, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::Response;
use chrono::{DateTime, NaiveDateTime, TimeZone, Utc};
use rand::{rngs::OsRng, RngCore};
use serde::Deserialize;
use serde_json::json;
use std::collections::HashMap;
use std::io::Write;
use std::path::{Path as FsPath, PathBuf};
use std::process::Stdio;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio::process::Command;
use tokio::sync::Notify;

use crate::extractors::{AuthUser, RequestBody};
use crate::http::{new_id, read_json, write_json_value};
use crate::i18n;
use crate::state::AppState;
use crate::types::{ApiError, DownloadRequest, File, PbTime};
use crate::validation::{
    content_disposition, validate_download_format, validate_download_url_syntax, validate_mime,
    validate_passphrase, validate_resolved_download_ip,
};

fn new_passphrase() -> String {
    let mut bytes = [0u8; 32];
    OsRng.fill_bytes(&mut bytes);
    hex::encode(bytes)
}

fn ext_to_mime(ext: &str) -> &'static str {
    match ext {
        ".mp4" => "video/mp4",
        ".webm" => "video/webm",
        ".mkv" => "video/x-matroska",
        ".avi" => "video/avi",
        ".mov" => "video/quicktime",
        ".ogg" => "video/ogg",
        ".ogv" => "video/ogg",
        ".mp3" => "audio/mpeg",
        ".wav" => "audio/wav",
        ".flac" => "audio/flac",
        ".aac" => "audio/aac",
        ".m4a" => "audio/m4a",
        ".wma" => "audio/wav",
        ".jpg" => "image/jpeg",
        ".jpeg" => "image/jpeg",
        ".png" => "image/png",
        ".webp" => "image/webp",
        ".gif" => "image/gif",
        ".bmp" => "image/bmp",
        ".tiff" => "image/tiff",
        ".tif" => "image/tiff",
        ".pdf" => "application/pdf",
        ".txt" => "text/plain",
        _ => "",
    }
}

fn mime_to_file_type(mime: &str) -> &'static str {
    if mime.starts_with("video/") {
        "video"
    } else if mime.starts_with("audio/") {
        "audio"
    } else if mime.starts_with("image/") {
        "image"
    } else {
        "document"
    }
}

fn is_video_for_download(mime: &str) -> bool {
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

fn is_audio_for_download(mime: &str) -> bool {
    matches!(
        mime,
        "audio/mpeg" | "audio/wav" | "audio/ogg" | "audio/flac" | "audio/aac" | "audio/m4a"
    )
}

fn is_image_for_download(mime: &str) -> bool {
    matches!(
        mime,
        "image/jpeg" | "image/png" | "image/webp" | "image/gif" | "image/bmp" | "image/tiff"
    )
}

async fn validate_download_host(url: &reqwest::Url) -> Result<(), ()> {
    let host = url.host_str().ok_or(())?;
    // `host_str` includes brackets for IPv6 literals.
    let host = host
        .strip_prefix('[')
        .and_then(|h| h.strip_suffix(']'))
        .unwrap_or(host);
    if let Ok(ip) = host.parse::<std::net::IpAddr>() {
        return if validate_resolved_download_ip(ip) {
            Ok(())
        } else {
            Err(())
        };
    }
    let port = url.port_or_known_default().unwrap_or(443);
    match tokio::time::timeout(
        Duration::from_secs(3),
        tokio::net::lookup_host((host, port)),
    )
    .await
    {
        Ok(Ok(addrs)) => {
            for addr in addrs {
                if !validate_resolved_download_ip(addr.ip()) {
                    return Err(());
                }
            }
            Ok(())
        }
        // Let yt-dlp report resolution failures as DOWNLOAD_FAILED.
        _ => Ok(()),
    }
}

async fn encrypt_file_to_path(
    crypter: Arc<crate::crypto::Crypter>,
    source: PathBuf,
    dest: PathBuf,
    plaintext_size: u64,
    key: Vec<u8>,
    salt: Vec<u8>,
) -> anyhow::Result<()> {
    tokio::task::spawn_blocking(move || -> anyhow::Result<()> {
        let mut reader = std::io::BufReader::new(std::fs::File::open(&source)?);
        let mut writer = std::io::BufWriter::new(std::fs::File::create(&dest)?);
        crypter.encrypt_stream(&mut reader, &mut writer, plaintext_size, &key, &salt)?;
        writer.flush()?;
        Ok(())
    })
    .await
    .map_err(|e| anyhow::anyhow!("encryption task failed: {e}"))??;
    Ok(())
}

struct DownloadSuccess {
    file_id: String,
    file_name: String,
    mime_type: String,
    file_type: String,
    size: u64,
}

enum DownloadOutcome {
    Success(DownloadSuccess),
    Failure {
        status: StatusCode,
        error_code: &'static str,
        error_message: String,
    },
    Cancelled,
}

impl DownloadOutcome {
    fn failure(status: StatusCode, error_code: &'static str) -> Self {
        Self::Failure {
            status,
            error_code,
            error_message: String::new(),
        }
    }

    fn failure_with_message(
        status: StatusCode,
        error_code: &'static str,
        message: impl Into<String>,
    ) -> Self {
        Self::Failure {
            status,
            error_code,
            error_message: message.into(),
        }
    }
}

static DOWNLOAD_CANCELS: OnceLock<Mutex<HashMap<String, Arc<Notify>>>> = OnceLock::new();

fn download_cancels() -> &'static Mutex<HashMap<String, Arc<Notify>>> {
    DOWNLOAD_CANCELS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn register_download_cancel(request_id: &str) -> Arc<Notify> {
    let notify = Arc::new(Notify::new());
    if let Ok(mut map) = download_cancels().lock() {
        map.insert(request_id.to_string(), notify.clone());
    }
    notify
}

fn unregister_download_cancel(request_id: &str) {
    if let Ok(mut map) = download_cancels().lock() {
        map.remove(request_id);
    }
}

fn signal_download_cancel(request_id: &str) {
    if let Ok(map) = download_cancels().lock() {
        if let Some(notify) = map.get(request_id) {
            notify.notify_one();
        }
    }
}

struct CancelGuard {
    request_id: String,
}

impl Drop for CancelGuard {
    fn drop(&mut self) {
        unregister_download_cancel(&self.request_id);
    }
}

fn truncate_chars(value: &str, max_chars: usize) -> String {
    value.chars().take(max_chars).collect()
}

async fn finish_download_request(
    state: &AppState,
    request: &mut Option<DownloadRequest>,
    status: &str,
    error_code: &str,
    error_message: &str,
    file_id: &str,
    file_name: &str,
) {
    let Some(record) = request.as_mut() else {
        return;
    };
    let finished_utc = Utc::now();
    let started_utc = record.created_at.time();
    let started_at = started_utc
        .map(crate::time::format_greece)
        .unwrap_or_default();
    let finished_at = crate::time::format_greece(finished_utc);
    let duration_ms = started_utc
        .map(|started| {
            finished_utc
                .signed_duration_since(started)
                .num_milliseconds()
        })
        .unwrap_or(0);
    tracing::info!(
        request_id = %record.id,
        user_id = %record.user_id,
        url = %record.url,
        status = status,
        error_code = error_code,
        started_at = %started_at,
        finished_at = %finished_at,
        duration_ms = duration_ms,
        "url download finished"
    );
    record.status = status.to_string();
    record.error_code = error_code.to_string();
    record.error_message = truncate_chars(error_message, 512);
    record.file_id = file_id.to_string();
    record.file_name = truncate_chars(file_name, 255);
    if let Err(err) = state.auth.update_download_request(record).await {
        tracing::warn!(
            request_id = %record.id,
            error = %err,
            "failed to update url download request record"
        );
    }
}

pub async fn list_download_requests(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    let mut requests = match state.auth.list_download_requests(&user_id).await {
        Ok(requests) => requests,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    let stale_after = chrono::Duration::seconds(
        (state
            .cfg
            .download_timeout
            .as_secs()
            .saturating_mul(2)
            .max(60)) as i64,
    );
    for request in requests.iter_mut() {
        if request.status != "pending" && request.status != "processing" {
            continue;
        }
        let stale = request
            .created_at
            .time()
            .map(|created| Utc::now().signed_duration_since(created) > stale_after)
            .unwrap_or(true);
        if stale {
            request.status = "failed".to_string();
            request.error_code = "DOWNLOAD_FAILED".to_string();
            request.error_message =
                "Download timed out or was interrupted by the server.".to_string();
            if let Err(err) = state.auth.update_download_request(request).await {
                tracing::warn!(
                    request_id = %request.id,
                    error = %err,
                    "failed to mark stale download request as failed"
                );
            }
        }
    }
    if requests.is_empty() {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "NO_DOWNLOAD_REQUESTS");
    }
    write_json_value(StatusCode::OK, json!(requests))
}

pub async fn get_download_request(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(request_id): Path<String>,
) -> Response {
    let mut request = match state.auth.get_download_request(&request_id).await {
        Ok(Some(request)) if request.user_id == user_id => request,
        Ok(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::NOT_FOUND,
                "DOWNLOAD_REQUEST_NOT_FOUND",
            )
        }
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    if request.status == "pending" || request.status == "processing" {
        let stale_after = chrono::Duration::seconds(
            (state
                .cfg
                .download_timeout
                .as_secs()
                .saturating_mul(2)
                .max(60)) as i64,
        );
        let stale = request
            .created_at
            .time()
            .map(|created| Utc::now().signed_duration_since(created) > stale_after)
            .unwrap_or(true);
        if stale {
            request.status = "failed".to_string();
            request.error_code = "DOWNLOAD_FAILED".to_string();
            request.error_message =
                "Download timed out or was interrupted by the server.".to_string();
            if let Err(err) = state.auth.update_download_request(&request).await {
                tracing::warn!(
                    request_id = %request.id,
                    error = %err,
                    "failed to mark stale download request as failed"
                );
            }
        }
    }
    write_json_value(StatusCode::OK, json!(request))
}

pub async fn cancel_download_request(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(request_id): Path<String>,
) -> Response {
    let mut request = match state.auth.get_download_request(&request_id).await {
        Ok(Some(request)) if request.user_id == user_id => request,
        Ok(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::NOT_FOUND,
                "DOWNLOAD_REQUEST_NOT_FOUND",
            )
        }
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    if request.status != "pending" && request.status != "processing" {
        if request.status == "cancelled" {
            return write_json_value(StatusCode::OK, json!(request));
        }
        return i18n::write_error(&headers, StatusCode::CONFLICT, "DOWNLOAD_NOT_ACTIVE");
    }
    request.status = "cancelled".to_string();
    request.error_code = "DOWNLOAD_CANCELLED".to_string();
    request.error_message = "Cancelled by user".to_string();
    if state.auth.update_download_request(&request).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    signal_download_cancel(&request.id);
    tracing::info!(request_id = %request.id, user_id = %user_id, "url download cancelled");
    write_json_value(StatusCode::OK, json!(request))
}

pub async fn download_from_url(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        url: String,
        passphrase: String,
        format: String,
        folder_id: Option<String>,
    }

    let mut req: Req = match read_json(&body) {
        Some(req) => req,
        None => {
            tracing::warn!(user_id = %user_id, "url download request with invalid body");
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
    };
    if req.url.is_empty() {
        tracing::warn!(user_id = %user_id, "url download request with empty url");
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    if req.format.is_empty() {
        req.format = "bv*+ba/b".to_string();
    }
    if state.store.ensure_user_dirs(&user_id).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    let log_url = truncate_chars(&req.url, 2048);

    tracing::info!(
        user_id = %user_id,
        url = %log_url,
        format = %req.format,
        started_at = %crate::time::now_greece_string(),
        "url download requested"
    );

    // Prevent duplicate downloads of the same URL for the same user. Failed
    // attempts do not block retries, and requests whose stored file was deleted
    // can be downloaded again.
    match state
        .auth
        .find_download_requests_for_url(&user_id, &log_url)
        .await
    {
        Ok(requests) => {
            let stale_after = chrono::Duration::seconds(
                (state
                    .cfg
                    .download_timeout
                    .as_secs()
                    .saturating_mul(2)
                    .max(60)) as i64,
            );
            let pending_fresh = requests.iter().any(|request| {
                (request.status == "pending" || request.status == "processing")
                    && request
                        .created_at
                        .time()
                        .map(|created| Utc::now().signed_duration_since(created) <= stale_after)
                        .unwrap_or(false)
            });
            if pending_fresh {
                tracing::info!(
                    user_id = %user_id,
                    url = %log_url,
                    "duplicate url download request still in progress"
                );
                return i18n::write_error(
                    &headers,
                    StatusCode::CONFLICT,
                    "URL_DOWNLOAD_IN_PROGRESS",
                );
            }

            let mut already_downloaded = false;
            for request in requests
                .iter()
                .filter(|request| request.status == "success")
            {
                if request.file_id.is_empty() {
                    continue;
                }
                if let Ok(Some(file)) = state.auth.get_file(&user_id, &request.file_id).await {
                    if file.deleted_at.is_zero() {
                        already_downloaded = true;
                        break;
                    }
                }
            }
            if already_downloaded {
                tracing::info!(
                    user_id = %user_id,
                    url = %log_url,
                    "duplicate url download request already completed"
                );
                return i18n::write_error(&headers, StatusCode::CONFLICT, "URL_ALREADY_DOWNLOADED");
            }
        }
        Err(err) => {
            tracing::warn!(
                user_id = %user_id,
                error = %err,
                "failed to check duplicate url download requests"
            );
        }
    }

    let request_id = new_id();
    let cancel = register_download_cancel(&request_id);
    let cancel_guard = CancelGuard {
        request_id: request_id.clone(),
    };
    let mut request_record = Some(DownloadRequest {
        id: request_id.clone(),
        user_id: user_id.clone(),
        url: log_url.clone(),
        format: truncate_chars(&req.format, 256),
        status: "pending".to_string(),
        error_code: String::new(),
        error_message: String::new(),
        file_id: String::new(),
        file_name: String::new(),
        salt: String::new(),
        mime_type: String::new(),
        file_type: String::new(),
        size: 0,
        created_at: PbTime::now(),
    });
    tracing::info!(
        request_id = %request_record.as_ref().map(|record| record.id.as_str()).unwrap_or(""),
        user_id = %user_id,
        url = %log_url,
        started_at = %crate::time::now_greece_string(),
        "url download started"
    );
    if let Some(record) = request_record.take() {
        match state.auth.create_download_request(&record).await {
            Ok(()) => request_record = Some(record),
            Err(err) => {
                tracing::warn!(
                    request_id = %record.id,
                    error = %err,
                    "failed to create url download request record"
                );
            }
        }
    }

    let parsed_url = match validate_download_url_syntax(&req.url) {
        Ok(url) => url,
        Err(_) => {
            finish_download_request(
                &state,
                &mut request_record,
                "failed",
                "URL_NOT_ALLOWED",
                "URL is invalid or uses a disallowed scheme",
                "",
                "",
            )
            .await;
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "URL_NOT_ALLOWED");
        }
    };
    if validate_download_host(&parsed_url).await.is_err() {
        finish_download_request(
            &state,
            &mut request_record,
            "failed",
            "URL_NOT_ALLOWED",
            "URL host resolves to a disallowed or private address",
            "",
            "",
        )
        .await;
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "URL_NOT_ALLOWED");
    }
    if req.passphrase.is_empty() {
        req.passphrase = new_passphrase();
    } else if !validate_passphrase(&req.passphrase) {
        finish_download_request(
            &state,
            &mut request_record,
            "failed",
            "WEAK_PASSPHRASE",
            "Passphrase must be 12-128 characters",
            "",
            "",
        )
        .await;
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "WEAK_PASSPHRASE");
    }
    if !validate_download_format(&req.format) {
        finish_download_request(
            &state,
            &mut request_record,
            "failed",
            "INVALID_REQUEST",
            "Invalid yt-dlp format selector",
            "",
            "",
        )
        .await;
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    let folder_id = req.folder_id.filter(|id| !id.trim().is_empty());
    if let Some(folder_id) = folder_id.as_deref() {
        if !crate::validation::is_safe_id(folder_id) {
            finish_download_request(
                &state,
                &mut request_record,
                "failed",
                "INVALID_REQUEST",
                "Invalid destination folder",
                "",
                "",
            )
            .await;
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
        match state.auth.get_folder(folder_id).await {
            Ok(Some(folder)) if folder.user_id == user_id => {}
            Ok(_) => {
                finish_download_request(
                    &state,
                    &mut request_record,
                    "failed",
                    "FOLDER_NOT_FOUND",
                    "Destination folder not found",
                    "",
                    "",
                )
                .await;
                return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND");
            }
            Err(_) => {
                finish_download_request(
                    &state,
                    &mut request_record,
                    "failed",
                    "INTERNAL_ERROR",
                    "",
                    "",
                    "",
                )
                .await;
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                );
            }
        }
    }

    let q = match state.auth.get_quota(&user_id).await {
        Ok(q) => q,
        Err(_) => {
            if state
                .auth
                .create_quota(&user_id, state.cfg.default_quota)
                .await
                .is_err()
            {
                finish_download_request(
                    &state,
                    &mut request_record,
                    "failed",
                    "INTERNAL_ERROR",
                    "",
                    "",
                    "",
                )
                .await;
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                );
            }
            match state.auth.get_quota(&user_id).await {
                Ok(q) => q,
                Err(_) => {
                    finish_download_request(
                        &state,
                        &mut request_record,
                        "failed",
                        "INTERNAL_ERROR",
                        "",
                        "",
                        "",
                    )
                    .await;
                    return i18n::write_error(
                        &headers,
                        StatusCode::INTERNAL_SERVER_ERROR,
                        "INTERNAL_ERROR",
                    );
                }
            }
        }
    };
    let max_size = q
        .quota_bytes
        .saturating_sub(q.usage_bytes)
        .min(state.cfg.max_download_size);
    if max_size <= 0 {
        finish_download_request(
            &state,
            &mut request_record,
            "failed",
            "QUOTA_EXCEEDED_UPLOAD",
            "Storage quota exceeded",
            "",
            "",
        )
        .await;
        return i18n::write_error(
            &headers,
            StatusCode::PAYLOAD_TOO_LARGE,
            "QUOTA_EXCEEDED_UPLOAD",
        );
    }

    let salt = match state.crypter.generate_salt() {
        Ok(salt) => salt,
        Err(_) => {
            finish_download_request(
                &state,
                &mut request_record,
                "failed",
                "INTERNAL_ERROR",
                "",
                "",
                "",
            )
            .await;
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            );
        }
    };

    let dl_id = new_id();
    let tmp_dir = FsPath::new(&state.cfg.tmp_path).join("dl").join(&dl_id);
    if tokio::fs::create_dir_all(&tmp_dir).await.is_err() {
        finish_download_request(
            &state,
            &mut request_record,
            "failed",
            "INTERNAL_ERROR",
            "",
            "",
            "",
        )
        .await;
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    let salt_hex = hex::encode(&salt);
    if let Some(record) = request_record.as_mut() {
        record.salt = salt_hex.clone();
        if state.auth.update_download_request(record).await.is_err() {
            tracing::warn!(
                request_id = %record.id,
                "failed to persist salt on url download request"
            );
        }
    }
    let initial_request_id = request_record
        .as_ref()
        .map(|record| record.id.clone())
        .unwrap_or_else(|| request_id.clone());
    let response_payload = json!({
        "id": initial_request_id,
        "request_id": initial_request_id,
        "status": "pending",
        "salt": salt_hex,
        "passphrase": req.passphrase.clone(),
        "encryption": "xchacha20poly1305",
        "encryption_version": 2,
    });

    let task_state = state.clone();
    let task_user_id = user_id.clone();
    let task_url = req.url.clone();
    let task_passphrase = req.passphrase.clone();
    let task_format = req.format.clone();
    let task_folder_id = folder_id.clone();
    let task_log_url = log_url.clone();
    let mut task_record = request_record.take();
    tokio::spawn(async move {
        let _cancel_guard = cancel_guard;
        let outcome = run_download(
            &task_state,
            &task_user_id,
            task_url,
            task_passphrase,
            task_format,
            salt,
            max_size,
            &tmp_dir,
            cancel,
            task_folder_id.as_deref(),
        )
        .await;
        let _ = tokio::fs::remove_dir_all(&tmp_dir).await;

        match outcome {
            DownloadOutcome::Success(success) => {
                if let Some(record) = task_record.as_mut() {
                    record.mime_type = success.mime_type.clone();
                    record.file_type = success.file_type.clone();
                    record.size = success.size as i64;
                }
                finish_download_request(
                    &task_state,
                    &mut task_record,
                    "success",
                    "",
                    "",
                    &success.file_id,
                    &success.file_name,
                )
                .await;
                tracing::info!(
                    request_id = %initial_request_id,
                    user_id = %task_user_id,
                    url = %task_log_url,
                    file_id = %success.file_id,
                    file_name = %success.file_name,
                    size_bytes = success.size,
                    finished_at = %crate::time::now_greece_string(),
                    "url download completed"
                );
            }
            DownloadOutcome::Failure {
                status,
                error_code,
                error_message,
            } => {
                finish_download_request(
                    &task_state,
                    &mut task_record,
                    "failed",
                    error_code,
                    &error_message,
                    "",
                    "",
                )
                .await;
                tracing::warn!(
                    request_id = %initial_request_id,
                    user_id = %task_user_id,
                    url = %task_log_url,
                    status = status.as_u16(),
                    error_code = error_code,
                    error_message = %error_message,
                    finished_at = %crate::time::now_greece_string(),
                    "url download failed"
                );
            }
            DownloadOutcome::Cancelled => {
                finish_download_request(
                    &task_state,
                    &mut task_record,
                    "cancelled",
                    "DOWNLOAD_CANCELLED",
                    "Cancelled by user",
                    "",
                    "",
                )
                .await;
                tracing::info!(
                    request_id = %initial_request_id,
                    user_id = %task_user_id,
                    url = %task_log_url,
                    finished_at = %crate::time::now_greece_string(),
                    "url download cancelled"
                );
            }
        }
    });

    write_json_value(StatusCode::ACCEPTED, response_payload)
}

#[allow(clippy::too_many_arguments)]
async fn run_download(
    state: &AppState,
    user_id: &str,
    url: String,
    passphrase: String,
    format: String,
    salt: Vec<u8>,
    max_size: i64,
    tmp_dir: &FsPath,
    cancel: Arc<Notify>,
    folder_id: Option<&str>,
) -> DownloadOutcome {
    let output_pattern = tmp_dir.join("%(title)s.%(ext)s");
    let mut yt_args: Vec<String> = vec![
        "-o".to_string(),
        output_pattern.to_string_lossy().into_owned(),
        "--ignore-config".to_string(),
        "--no-playlist".to_string(),
        "--restrict-filenames".to_string(),
        "--socket-timeout".to_string(),
        "30".to_string(),
        "--retries".to_string(),
        "2".to_string(),
        "--max-filesize".to_string(),
        max_size.to_string(),
    ];
    yt_args.push("--remote-components".to_string());
    yt_args.push("ejs:github".to_string());
    yt_args.push("--format".to_string());
    yt_args.push(format.clone());
    if format.contains("bestaudio") {
        for arg in [
            "-x",
            "--audio-format",
            "mp3",
            "--audio-quality",
            "0",
            "--embed-thumbnail",
        ] {
            yt_args.push(arg.to_string());
        }
    }
    if !state.cfg.yt_cookies_file.is_empty() {
        if let Ok(in_data) = tokio::fs::read(&state.cfg.yt_cookies_file).await {
            let cookie_tmp = tmp_dir.join("cookies.txt");
            let _ = tokio::fs::write(&cookie_tmp, in_data).await;
            yt_args.push("--cookies".to_string());
            yt_args.push(cookie_tmp.to_string_lossy().into_owned());
        }
    }
    if !state.cfg.yt_extractor_args.is_empty() {
        yt_args.push("--extractor-args".to_string());
        yt_args.push(state.cfg.yt_extractor_args.clone());
    }
    yt_args.push("--".to_string());
    yt_args.push(url.clone());

    let stdout_path = tmp_dir.join("yt-dlp.stdout.log");
    let stderr_path = tmp_dir.join("yt-dlp.stderr.log");
    let stdout_file = match std::fs::File::create(&stdout_path) {
        Ok(file) => file,
        Err(err) => {
            return DownloadOutcome::failure_with_message(
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                format!("could not create yt-dlp log: {err}"),
            )
        }
    };
    let stderr_file = match std::fs::File::create(&stderr_path) {
        Ok(file) => file,
        Err(err) => {
            return DownloadOutcome::failure_with_message(
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                format!("could not create yt-dlp log: {err}"),
            )
        }
    };
    let mut command = Command::new("yt-dlp");
    command
        .args(&yt_args)
        .stdin(Stdio::null())
        .stdout(Stdio::from(stdout_file))
        .stderr(Stdio::from(stderr_file))
        .kill_on_drop(true);
    let mut child = match command.spawn() {
        Ok(child) => child,
        Err(err) => {
            tracing::error!(user_id = %user_id, url = %url, error = %err, "failed to start yt-dlp");
            return DownloadOutcome::failure_with_message(
                StatusCode::BAD_REQUEST,
                "DOWNLOAD_FAILED",
                format!("failed to start yt-dlp: {err}"),
            );
        }
    };
    let wait_result = tokio::select! {
        _ = cancel.notified() => {
            let _ = child.kill().await;
            let _ = child.wait().await;
            return DownloadOutcome::Cancelled;
        }
        _ = tokio::time::sleep(state.cfg.download_timeout) => {
            let _ = child.kill().await;
            let _ = child.wait().await;
            tracing::error!(user_id = %user_id, url = %url, "yt-dlp download timed out");
            return DownloadOutcome::failure_with_message(
                StatusCode::BAD_REQUEST,
                "DOWNLOAD_FAILED",
                format!("yt-dlp timed out after {} seconds", state.cfg.download_timeout.as_secs()),
            );
        }
        result = child.wait() => result,
    };
    let stderr_raw = tokio::fs::read_to_string(&stderr_path)
        .await
        .unwrap_or_default();
    let status = match wait_result {
        Ok(status) => status,
        Err(err) => {
            tracing::error!(user_id = %user_id, url = %url, error = %err, "yt-dlp wait failed");
            return DownloadOutcome::failure_with_message(
                StatusCode::BAD_REQUEST,
                "DOWNLOAD_FAILED",
                format!("failed while waiting for yt-dlp: {err}"),
            );
        }
    };
    if !status.success() {
        let detail = summarize_process_error(&stderr_raw);
        tracing::error!(
            user_id = %user_id,
            url = %url,
            error = ?status,
            stderr = %truncate_chars(&stderr_raw, 4000),
            "yt-dlp download failed"
        );
        let message = if detail.is_empty() {
            format!("yt-dlp exited with {status}")
        } else {
            detail
        };
        return DownloadOutcome::failure_with_message(
            StatusCode::BAD_REQUEST,
            "DOWNLOAD_FAILED",
            message,
        );
    }

    let mut entries = match tokio::fs::read_dir(tmp_dir).await {
        Ok(entries) => entries,
        Err(_) => {
            return DownloadOutcome::failure(StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
        }
    };
    let mut entry_paths: Vec<PathBuf> = Vec::new();
    let mut has_any = false;
    while let Ok(Some(entry)) = entries.next_entry().await {
        has_any = true;
        let name = entry.file_name();
        let name = name.to_string_lossy();
        if name == "cookies.txt"
            || name.starts_with(".")
            || name.starts_with("yt-dlp.")
            || name == "thumbnail.jpg"
            || name.ends_with(".part")
        {
            continue;
        }
        if let Ok(meta) = entry.metadata().await {
            if !meta.is_dir() {
                entry_paths.push(entry.path());
            }
        }
    }
    if !has_any {
        return DownloadOutcome::failure(StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
    }

    let mut downloaded_file: Option<(PathBuf, u64)> = None;
    let mut max_file_size: u64 = 0;
    for path in entry_paths {
        if let Ok(meta) = tokio::fs::metadata(&path).await {
            let size = meta.len();
            if size > max_file_size {
                max_file_size = size;
                downloaded_file = Some((path, size));
            }
        }
    }
    let (downloaded_file, plain_size) = match downloaded_file {
        Some(found) => found,
        None => {
            return DownloadOutcome::failure(StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
        }
    };
    if plain_size > max_size as u64 {
        return DownloadOutcome::failure(StatusCode::PAYLOAD_TOO_LARGE, "QUOTA_EXCEEDED_UPLOAD");
    }

    let ext = downloaded_file
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| format!(".{}", e.to_lowercase()))
        .unwrap_or_default();
    let mime_type = ext_to_mime(&ext);
    if mime_type.is_empty() || !validate_mime(mime_type) {
        return DownloadOutcome::failure(StatusCode::BAD_REQUEST, "UNSUPPORTED_FILE_TYPE");
    }

    if plain_size == 0 {
        return DownloadOutcome::failure(StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
    }

    let file_type = mime_to_file_type(mime_type);

    let mut has_thumbnail = false;
    let thumb_path = tmp_dir.join("thumbnail.jpg");
    let downloaded_str = downloaded_file.to_string_lossy().into_owned();
    let thumb_str = thumb_path.to_string_lossy().into_owned();

    if is_video_for_download(mime_type) {
        if crate::processor::extract_video_thumbnail(&downloaded_file, &thumb_path).await {
            has_thumbnail = true;
        }
    } else if is_audio_for_download(mime_type) || is_image_for_download(mime_type) {
        if is_image_for_download(mime_type) {
            let out = Command::new("ffmpeg")
                .args([
                    "-y",
                    "-nostdin",
                    "-i",
                    &downloaded_str,
                    "-vf",
                    "scale=100:100",
                    "-q:v",
                    "2",
                    &thumb_str,
                ])
                .output()
                .await;
            if matches!(out, Ok(o) if o.status.success()) && file_non_empty(&thumb_path).await {
                has_thumbnail = true;
            }
        } else {
            // NOTE: matches Go behavior — audio download thumbnails omit -nostdin.
            let out = Command::new("ffmpeg")
                .args([
                    "-y",
                    "-i",
                    &downloaded_str,
                    "-map",
                    "0:v",
                    "-c:v",
                    "mjpeg",
                    "-s",
                    "100x100",
                    "-f",
                    "image2",
                    &thumb_str,
                ])
                .output()
                .await;
            if matches!(out, Ok(o) if o.status.success()) && file_non_empty(&thumb_path).await {
                has_thumbnail = true;
            }
            if !has_thumbnail {
                let out = Command::new("ffmpeg")
                    .args([
                        "-y",
                        "-i",
                        &downloaded_str,
                        "-filter_complex",
                        "showwavespic=s=100x100",
                        "-frames:v",
                        "1",
                        &thumb_str,
                    ])
                    .output()
                    .await;
                if matches!(out, Ok(o) if o.status.success()) && file_non_empty(&thumb_path).await {
                    has_thumbnail = true;
                }
            }
        }
    }

    let key = match state.crypter.derive_key(&passphrase, &salt) {
        Ok(key) => key,
        Err(_) => {
            return DownloadOutcome::failure(StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
        }
    };
    let encrypted_path = tmp_dir.join("encrypted.bin");
    if encrypt_file_to_path(
        state.crypter.clone(),
        downloaded_file.clone(),
        encrypted_path.clone(),
        plain_size,
        key,
        salt.clone(),
    )
    .await
    .is_err()
    {
        return DownloadOutcome::failure(StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
    }

    let file_id = new_id();
    let (_, encrypted_hash) = match state
        .store
        .save_encrypted_from_file(user_id, &file_id, file_type, &encrypted_path)
        .await
    {
        Ok(result) => result,
        Err(_) => {
            let _ = state.store.delete_file(user_id, &file_id, file_type).await;
            return DownloadOutcome::failure(StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
        }
    };

    if has_thumbnail {
        if let Ok(thumb_data) = tokio::fs::read(&thumb_path).await {
            if !thumb_data.is_empty() {
                let _ = state
                    .store
                    .save_thumbnail(user_id, &file_id, &thumb_data)
                    .await;
            }
        }
    }

    if let Err(err) = state.auth.update_usage(user_id, plain_size as i64).await {
        tracing::error!(file_id = %file_id, error = %err, "failed to update quota");
    }

    let file_name = downloaded_file
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    let file = File {
        id: file_id.clone(),
        user_id: user_id.to_string(),
        folder_id: folder_id.map(str::to_string),
        size: plain_size as i64,
        mime_type: mime_type.to_string(),
        file_type: file_type.to_string(),
        status: "ready".to_string(),
        chunk_count: 1,
        created_at: PbTime::now(),
        accessed_at: PbTime::now(),
        deleted_at: PbTime(None),
        encrypted_name: file_name.clone(),
        encrypted_hash,
        encrypted_meta: String::new(),
        has_thumbnail,
        salt: hex::encode(&salt),
    };
    if let Err(err) = state.auth.create_file(&file).await {
        tracing::error!(error = %err, file_id = %file_id, "create file record for download");
        let _ = state.store.delete_file(user_id, &file_id, file_type).await;
        let _ = state.store.delete_thumbnail(user_id, &file_id).await;
        if state
            .auth
            .update_usage(user_id, -(plain_size as i64))
            .await
            .is_err()
        {
            tracing::error!(file_id = %file_id, "failed to roll back quota after download record failure");
        }
        return DownloadOutcome::failure(StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");
    }

    DownloadOutcome::Success(DownloadSuccess {
        file_id,
        file_name,
        mime_type: mime_type.to_string(),
        file_type: file_type.to_string(),
        size: plain_size,
    })
}

fn summarize_process_error(raw: &str) -> String {
    let lines: Vec<&str> = raw
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty())
        .collect();
    if let Some(error_line) = lines
        .iter()
        .rev()
        .find(|line| line.starts_with("ERROR") || line.contains("ERROR:"))
    {
        return truncate_chars(error_line, 500);
    }
    lines
        .last()
        .map(|line| truncate_chars(line, 500))
        .unwrap_or_default()
}

async fn file_non_empty(path: &FsPath) -> bool {
    match tokio::fs::metadata(path).await {
        Ok(meta) => meta.is_file() && meta.len() > 0,
        Err(_) => false,
    }
}

pub async fn file_download(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(file_id): Path<String>,
) -> Response {
    if let Err(err) = state.store.check_download_quota(&user_id).await {
        if let Some(api) = err.downcast_ref::<ApiError>() {
            let status =
                StatusCode::from_u16(api.code).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
            return i18n::write_raw_error(status, &api.err_code, &api.message);
        }
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    let file = match state.auth.get_file(&user_id, &file_id).await {
        Ok(Some(file)) => file,
        Ok(None) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_NOT_FOUND"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    match file.status.as_str() {
        "deleted" => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_DELETED"),
        "corrupted" => {
            return i18n::write_error(&headers, StatusCode::CONFLICT, "INTEGRITY_CHECK_FAILED")
        }
        _ => {}
    }

    let (file_handle, len) = match state
        .store
        .open_file(&user_id, &file_id, &file.file_type)
        .await
    {
        Ok(Some(opened)) => opened,
        Ok(None) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_NOT_ON_DISK"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    let (content_type, disposition) = if file.salt.is_empty() {
        (
            file.mime_type.clone(),
            content_disposition("inline", &file.encrypted_name),
        )
    } else {
        (
            "application/octet-stream".to_string(),
            content_disposition("attachment", &format!("{}.enc", file.encrypted_name)),
        )
    };

    serve_range(
        &headers,
        file_handle,
        len,
        &content_type,
        Some(disposition),
        file.created_at.time(),
    )
    .await
}

pub async fn thumbnail(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(file_id): Path<String>,
) -> Response {
    if let Err(err) = state.store.check_download_quota(&user_id).await {
        if let Some(api) = err.downcast_ref::<ApiError>() {
            let status =
                StatusCode::from_u16(api.code).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
            return i18n::write_raw_error(status, &api.err_code, &api.message);
        }
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    let _file = match state.auth.get_file(&user_id, &file_id).await {
        Ok(Some(file)) => file,
        Ok(None) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_NOT_FOUND"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    let (thumb_handle, len) = match state.store.open_thumbnail(&user_id, &file_id).await {
        Ok(Some(opened)) => opened,
        Ok(None) => {
            return i18n::write_error(&headers, StatusCode::NOT_FOUND, "THUMBNAIL_NOT_FOUND")
        }
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    serve_range(&headers, thumb_handle, len, "image/jpeg", None, None).await
}

fn http_date(dt: DateTime<Utc>) -> String {
    dt.with_timezone(&Utc)
        .format("%a, %d %b %Y %H:%M:%S GMT")
        .to_string()
}

fn parse_http_date(value: &str) -> Option<DateTime<Utc>> {
    if let Ok(dt) = DateTime::parse_from_rfc2822(value) {
        return Some(dt.with_timezone(&Utc));
    }
    NaiveDateTime::parse_from_str(value, "%a, %d %b %Y %H:%M:%S GMT")
        .ok()
        .map(|ndt| Utc.from_utc_datetime(&ndt))
}

pub(crate) async fn serve_range(
    request_headers: &HeaderMap,
    mut file_handle: tokio::fs::File,
    len: u64,
    content_type: &str,
    disposition: Option<String>,
    modtime: Option<DateTime<Utc>>,
) -> Response {
    let last_modified = modtime.map(|dt| {
        let truncated =
            DateTime::from_timestamp(dt.timestamp(), 0).unwrap_or_else(|| dt.with_timezone(&Utc));
        (truncated, http_date(truncated))
    });

    if let Some((modtime_sec, last_modified_value)) = &last_modified {
        if let Some(ims) = request_headers
            .get(header::IF_MODIFIED_SINCE)
            .and_then(|v| v.to_str().ok())
            .and_then(parse_http_date)
        {
            if *modtime_sec <= ims {
                return Response::builder()
                    .status(StatusCode::NOT_MODIFIED)
                    .header(header::LAST_MODIFIED, last_modified_value)
                    .header(header::CACHE_CONTROL, "private, no-store")
                    .header(header::ACCEPT_RANGES, "bytes")
                    .body(Body::empty())
                    .unwrap();
            }
        }
    }

    let range_header = request_headers
        .get(header::RANGE)
        .and_then(|v| v.to_str().ok());

    let mut status = StatusCode::OK;
    let mut start: u64 = 0;
    let mut content_range: Option<String> = None;
    let mut total_len = len;

    if let Some(range_value) = range_header {
        match parse_single_range(range_value, len) {
            Some((s, e)) => {
                status = StatusCode::PARTIAL_CONTENT;
                start = s;
                total_len = e - s + 1;
                content_range = Some(format!("bytes {}-{}/{}", s, e, len));
            }
            None => {
                return Response::builder()
                    .status(StatusCode::RANGE_NOT_SATISFIABLE)
                    .header(header::ACCEPT_RANGES, "bytes")
                    .header(header::CONTENT_RANGE, format!("bytes */{}", len))
                    .header(header::CACHE_CONTROL, "private, no-store")
                    .body(Body::empty())
                    .unwrap();
            }
        }
    }

    if len > 0
        && start > 0
        && file_handle
            .seek(std::io::SeekFrom::Start(start))
            .await
            .is_err()
    {
        return i18n::write_raw_error(
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
            "failed to seek file",
        );
    }

    let stream = futures::stream::unfold(
        (file_handle, total_len),
        |(mut file, remaining)| async move {
            if remaining == 0 {
                return None;
            }
            let mut buf = vec![0u8; 64 * 1024];
            let to_read = (buf.len() as u64).min(remaining) as usize;
            match file.read(&mut buf[..to_read]).await {
                Ok(0) => None,
                Ok(n) => {
                    buf.truncate(n);
                    let rem = remaining - n as u64;
                    Some((Ok::<Vec<u8>, std::io::Error>(buf), (file, rem)))
                }
                Err(err) => Some((Err(err), (file, remaining))),
            }
        },
    );

    let mut builder = Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, content_type)
        .header(header::CACHE_CONTROL, "private, no-store")
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_LENGTH, total_len.to_string());
    if let Some((_, last_modified_value)) = &last_modified {
        builder = builder.header(header::LAST_MODIFIED, last_modified_value);
    }
    if let Some(cr) = content_range {
        builder = builder.header(header::CONTENT_RANGE, cr);
    }
    if let Some(disposition) = disposition {
        builder = builder.header(header::CONTENT_DISPOSITION, disposition);
    }
    builder.body(Body::from_stream(stream)).unwrap()
}

fn parse_single_range(value: &str, len: u64) -> Option<(u64, u64)> {
    let spec = value.strip_prefix("bytes=")?;
    if spec.contains(',') {
        return None;
    }
    let (start_part, end_part) = spec.split_once('-')?;
    let start_part = start_part.trim();
    let end_part = end_part.trim();
    if len == 0 {
        return None;
    }
    if start_part.is_empty() {
        let suffix: u64 = end_part.parse().ok()?;
        if suffix == 0 {
            return None;
        }
        let s = len.saturating_sub(suffix);
        return Some((s, len - 1));
    }
    let start: u64 = start_part.parse().ok()?;
    if start >= len {
        return None;
    }
    let end: u64 = if end_part.is_empty() {
        len - 1
    } else {
        end_part.parse().ok()?
    };
    if end < start {
        return None;
    }
    Some((start, end.min(len - 1)))
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::body::to_bytes;
    use chrono::TimeZone;

    #[test]
    fn parses_single_ranges() {
        assert_eq!(parse_single_range("bytes=0-0", 10), Some((0, 0)));
        assert_eq!(parse_single_range("bytes=2-4", 10), Some((2, 4)));
        assert_eq!(parse_single_range("bytes=2-", 10), Some((2, 9)));
        assert_eq!(parse_single_range("bytes=-3", 10), Some((7, 9)));
        assert_eq!(parse_single_range("bytes=-99", 10), Some((0, 9)));
        assert_eq!(parse_single_range("bytes=5-99", 10), Some((5, 9)));
        assert_eq!(parse_single_range("bytes=10-", 10), None);
        assert_eq!(parse_single_range("bytes=5-2", 10), None);
        assert_eq!(parse_single_range("bytes=0-1,3-4", 10), None);
        assert_eq!(parse_single_range("bytes=-0", 10), None);
        assert_eq!(parse_single_range("bytes=0-", 0), None);
        assert_eq!(parse_single_range("items=0-1", 10), None);
    }

    #[test]
    fn formats_and_parses_http_dates() {
        let dt = Utc.with_ymd_and_hms(2026, 12, 24, 19, 54, 1).unwrap();
        let formatted = http_date(dt);
        assert_eq!(formatted, "Thu, 24 Dec 2026 19:54:01 GMT");
        assert_eq!(parse_http_date(&formatted), Some(dt));
    }

    #[tokio::test]
    async fn serve_range_headers_and_preconditions() {
        let unique = format!(
            "atlas-range-test-{}-{}",
            std::process::id(),
            Utc::now().timestamp_nanos_opt().unwrap_or(0)
        );
        let path = std::env::temp_dir().join(unique);
        tokio::fs::write(&path, b"abcdef").await.unwrap();
        let modtime = Utc.with_ymd_and_hms(2026, 12, 24, 19, 54, 1).unwrap();

        let headers = HeaderMap::new();
        let file = tokio::fs::File::open(&path).await.unwrap();
        let resp = serve_range(
            &headers,
            file,
            6,
            "text/plain",
            Some("inline; filename=\"a.txt\"".to_string()),
            Some(modtime),
        )
        .await;
        assert_eq!(resp.status(), StatusCode::OK);
        assert_eq!(resp.headers()[header::ACCEPT_RANGES], "bytes");
        assert_eq!(resp.headers()[header::CONTENT_LENGTH], "6");
        assert_eq!(
            resp.headers()[header::LAST_MODIFIED],
            "Thu, 24 Dec 2026 19:54:01 GMT"
        );
        assert_eq!(
            resp.headers()[header::CONTENT_DISPOSITION],
            "inline; filename=\"a.txt\""
        );
        let body = to_bytes(resp.into_body(), 1024).await.unwrap();
        assert_eq!(&body[..], b"abcdef");

        let mut headers = HeaderMap::new();
        headers.insert(header::RANGE, "bytes=2-4".parse().unwrap());
        let file = tokio::fs::File::open(&path).await.unwrap();
        let resp = serve_range(&headers, file, 6, "text/plain", None, Some(modtime)).await;
        assert_eq!(resp.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(resp.headers()[header::CONTENT_RANGE], "bytes 2-4/6");
        assert_eq!(resp.headers()[header::CONTENT_LENGTH], "3");
        let body = to_bytes(resp.into_body(), 1024).await.unwrap();
        assert_eq!(&body[..], b"cde");

        let mut headers = HeaderMap::new();
        headers.insert(header::RANGE, "bytes=99-".parse().unwrap());
        let file = tokio::fs::File::open(&path).await.unwrap();
        let resp = serve_range(&headers, file, 6, "text/plain", None, None).await;
        assert_eq!(resp.status(), StatusCode::RANGE_NOT_SATISFIABLE);
        assert_eq!(resp.headers()[header::CONTENT_RANGE], "bytes */6");

        let mut headers = HeaderMap::new();
        headers.insert(
            header::IF_MODIFIED_SINCE,
            "Thu, 24 Dec 2026 19:54:01 GMT".parse().unwrap(),
        );
        let file = tokio::fs::File::open(&path).await.unwrap();
        let resp = serve_range(&headers, file, 6, "text/plain", None, Some(modtime)).await;
        assert_eq!(resp.status(), StatusCode::NOT_MODIFIED);

        let _ = tokio::fs::remove_file(&path).await;
    }
}
