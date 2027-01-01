use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::Response;
use chrono::{Duration, Utc};
use serde::Deserialize;
use serde_json::json;
use std::sync::Arc;

use crate::extractors::{AuthUser, RequestBody};
use crate::http::{api_error_response, new_id, quota_info, read_json, write_json_value};
use crate::i18n;
use crate::state::AppState;
use crate::types::{File, PbTime, UploadSession};
use crate::validation::{
    validate_file_name, validate_file_type, validate_mime, MAX_MIME_LEN, MAX_NAME_LEN,
};

pub async fn upload_init(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        total_size: i64,
        chunk_count: i64,
        mime_type: String,
        file_name: String,
        encrypted_name: String,
        encrypted_hash: String,
        encrypted_meta: String,
        folder_id: Option<String>,
    }

    let req: Req = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.chunk_count < 1 || req.total_size < 1 {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "TOTAL_SIZE_REQUIRED");
    }
    if req.mime_type.len() > MAX_MIME_LEN || !validate_mime(&req.mime_type) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    if req.file_name.len() > MAX_NAME_LEN || !validate_file_name(&req.file_name) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    if req.encrypted_name.len() > 4096
        || req.encrypted_hash.len() > 512
        || req.encrypted_meta.len() > 64 * 1024
    {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    if state.cfg.max_chunk_size <= 0 {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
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
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                );
            }
            match state.auth.get_quota(&user_id).await {
                Ok(q) => q,
                Err(_) => {
                    return i18n::write_error(
                        &headers,
                        StatusCode::INTERNAL_SERVER_ERROR,
                        "INTERNAL_ERROR",
                    )
                }
            }
        }
    };
    if q.usage_bytes.saturating_add(req.total_size) > q.quota_bytes {
        return i18n::write_error(
            &headers,
            StatusCode::PAYLOAD_TOO_LARGE,
            "QUOTA_EXCEEDED_UPLOAD",
        );
    }
    let expected_chunks =
        req.total_size.saturating_add(state.cfg.max_chunk_size - 1) / state.cfg.max_chunk_size;
    if req.chunk_count != expected_chunks {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    let folder_id = req.folder_id.filter(|id| !id.trim().is_empty());
    if let Some(folder_id) = folder_id.as_deref() {
        if !crate::validation::is_safe_id(folder_id) {
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
        match state.auth.get_folder(folder_id).await {
            Ok(Some(folder)) if folder.user_id == user_id => {}
            Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        }
    }

    let upload_id = new_id();
    let now = Utc::now();
    let session = UploadSession {
        id: upload_id.clone(),
        user_id: user_id.clone(),
        total_size: req.total_size,
        chunk_count: req.chunk_count,
        mime_type: req.mime_type,
        file_name: req.file_name,
        encrypted_name: req.encrypted_name,
        encrypted_hash: req.encrypted_hash,
        encrypted_meta: req.encrypted_meta,
        folder_id,
        created_at: now,
        expires_at: now + Duration::hours(24),
    };

    if let Err(err) = state.store.create_upload_session(&user_id, &session).await {
        return api_error_response(&headers, &err);
    }

    write_json_value(
        StatusCode::CREATED,
        json!({
            "upload_id": upload_id,
            "chunk_size": state.cfg.max_chunk_size,
            "expires_at": session.expires_at,
        }),
    )
}

pub async fn upload_chunk(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path((upload_id, index_str)): Path<(String, String)>,
    body: RequestBody,
) -> Response {
    let chunk_index = match index_str.parse::<i64>() {
        Ok(idx) if idx >= 0 => idx,
        _ => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_CHUNK_INDEX"),
    };

    if body.len() as i64 > state.cfg.max_chunk_size {
        return i18n::write_errorf(
            &headers,
            StatusCode::BAD_REQUEST,
            "CHUNK_TOO_LARGE",
            &[state.cfg.max_chunk_size.to_string()],
        );
    }

    if let Err(err) = state
        .store
        .save_chunk(&user_id, &upload_id, chunk_index, &body)
        .await
    {
        return api_error_response(&headers, &err);
    }

    write_json_value(
        StatusCode::OK,
        json!({"chunk_index": chunk_index, "received": body.len()}),
    )
}

pub async fn upload_complete(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(upload_id): Path<String>,
    body: RequestBody,
) -> Response {
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        total_size: i64,
        chunk_count: i64,
        mime_type: String,
        file_name: String,
        file_type: String,
    }

    let req: Req = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.mime_type.len() > MAX_MIME_LEN || !validate_mime(&req.mime_type) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    if req.file_name.len() > MAX_NAME_LEN || !validate_file_name(&req.file_name) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    if !validate_file_type(&req.mime_type, &req.file_type) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_FILE_TYPE");
    }

    let session = match state.store.get_upload_session(&user_id, &upload_id).await {
        Ok(session) => session,
        Err(err) => return api_error_response(&headers, &err),
    };
    if req.total_size != session.total_size
        || req.chunk_count != session.chunk_count
        || req.mime_type != session.mime_type
    {
        let _ = state
            .store
            .cleanup_upload_session(&user_id, &upload_id)
            .await;
        return i18n::write_raw_error(
            StatusCode::BAD_REQUEST,
            "INTEGRITY_CHECK_FAILED",
            &format!(
                "size mismatch: expected {}, got {}",
                session.total_size, req.total_size
            ),
        );
    }
    if req.file_name != session.file_name {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    let file_id = new_id();
    let (stored_size, encrypted_hash, _session) = match state
        .store
        .finalize_upload(&user_id, &upload_id, &file_id, &req.file_type)
        .await
    {
        Ok(result) => result,
        Err(err) => return api_error_response(&headers, &err),
    };
    if state
        .auth
        .update_usage(&user_id, stored_size)
        .await
        .is_err()
    {
        let _ = state
            .store
            .delete_file(&user_id, &file_id, &req.file_type)
            .await;
        let _ = state
            .store
            .cleanup_upload_session(&user_id, &upload_id)
            .await;
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    let encrypted_name = if req.file_name.is_empty() {
        file_id.clone()
    } else {
        req.file_name.clone()
    };

    let file = File {
        id: file_id.clone(),
        user_id: user_id.clone(),
        folder_id: session.folder_id.clone(),
        size: req.total_size,
        mime_type: req.mime_type.clone(),
        file_type: req.file_type.clone(),
        status: "ready".to_string(),
        chunk_count: req.chunk_count,
        created_at: PbTime::now(),
        accessed_at: PbTime::now(),
        deleted_at: PbTime(None),
        encrypted_name: encrypted_name.clone(),
        encrypted_hash,
        encrypted_meta: String::new(),
        has_thumbnail: false,
        salt: String::new(),
    };
    if let Err(err) = state.auth.create_file(&file).await {
        tracing::error!(error = %err, file_id = %file_id, "create file record");
        let _ = state
            .store
            .delete_file(&user_id, &file_id, &req.file_type)
            .await;
        let _ = state.auth.update_usage(&user_id, -stored_size).await;
        let _ = state
            .store
            .cleanup_upload_session(&user_id, &upload_id)
            .await;
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    let _ = state
        .store
        .cleanup_upload_session(&user_id, &upload_id)
        .await;
    let proc = state.proc.clone();
    let mime = req.mime_type.clone();
    let uid = user_id.clone();
    let fid = file_id.clone();
    let ftype = req.file_type.clone();
    tokio::spawn(async move {
        proc.enqueue(uid, fid, mime, ftype).await;
    });

    let quota = quota_info(&state, &user_id).await;
    write_json_value(
        StatusCode::CREATED,
        json!({
            "file_id": file_id,
            "size": req.total_size,
            "filename": encrypted_name,
            "quota": quota,
        }),
    )
}

pub async fn list_files(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    let files = match state.auth.list_file_records(&user_id, None, false).await {
        Ok(files) => files,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    if files.is_empty() {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "NO_FILES");
    }
    write_json_value(StatusCode::OK, json!(files))
}

pub async fn file_move(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(file_id): Path<String>,
    body: RequestBody,
) -> Response {
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        folder_id: Option<String>,
    }
    let req: Req = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    let mut file = match state.auth.get_file(&user_id, &file_id).await {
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
    let folder_id = req.folder_id.filter(|id| !id.trim().is_empty());
    if let Some(folder_id) = folder_id.as_deref() {
        if !crate::validation::is_safe_id(folder_id) {
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
        match state.auth.get_folder(folder_id).await {
            Ok(Some(folder)) if folder.user_id == user_id => {}
            Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        }
    }
    file.folder_id = folder_id;
    if state.auth.update_file(&file).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::OK, json!(file))
}

pub async fn file_delete(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(file_id): Path<String>,
) -> Response {
    let mut file = match state.auth.get_file(&user_id, &file_id).await {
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

    if file.status == "deleted" {
        return write_json_value(StatusCode::OK, json!({"status": "deleted"}));
    }

    file.status = "deleted".to_string();
    file.deleted_at = PbTime::now();

    if state.auth.update_file(&file).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    if state.auth.update_usage(&user_id, -file.size).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    write_json_value(StatusCode::OK, json!({"status": "deleted"}))
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct BatchDeleteReq {
    ids: Vec<String>,
}

pub async fn files_batch_delete(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    const MAX_BATCH_DELETE: usize = 1000;

    let req: BatchDeleteReq = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.ids.is_empty() || req.ids.len() > MAX_BATCH_DELETE {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    let mut seen = std::collections::HashSet::new();
    let mut ids = Vec::with_capacity(req.ids.len());
    for id in req.ids {
        if !crate::validation::is_safe_id(&id) {
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
        if seen.insert(id.clone()) {
            ids.push(id);
        }
    }

    let mut files = Vec::with_capacity(ids.len());
    for id in &ids {
        match state.auth.get_file(&user_id, id).await {
            Ok(Some(file)) => files.push(file),
            Ok(None) => {
                return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_NOT_FOUND")
            }
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        }
    }

    let mut deleted_ids = Vec::with_capacity(files.len());
    let mut total_size = 0i64;
    for mut file in files {
        if file.status == "deleted" {
            continue;
        }
        file.status = "deleted".to_string();
        file.deleted_at = PbTime::now();
        if state.auth.update_file(&file).await.is_err() {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            );
        }
        total_size = total_size.saturating_add(file.size);
        deleted_ids.push(file.id);
    }
    if !deleted_ids.is_empty()
        && state
            .auth
            .update_usage(&user_id, -total_size)
            .await
            .is_err()
    {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    write_json_value(
        StatusCode::OK,
        json!({
            "status": "deleted",
            "deleted": deleted_ids,
            "count": deleted_ids.len(),
        }),
    )
}

pub async fn file_restore(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(file_id): Path<String>,
) -> Response {
    let mut file = match state.auth.get_file(&user_id, &file_id).await {
        Ok(Some(file)) if file.status == "deleted" => file,
        Ok(_) => {
            return i18n::write_error(&headers, StatusCode::NOT_FOUND, "RESTORE_FILE_NOT_FOUND")
        }
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    let quota = match state.auth.get_quota(&user_id).await {
        Ok(quota) => quota,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    if quota.usage_bytes.saturating_add(file.size) > quota.quota_bytes {
        return i18n::write_error(
            &headers,
            StatusCode::PAYLOAD_TOO_LARGE,
            "QUOTA_EXCEEDED_UPLOAD",
        );
    }

    file.status = "ready".to_string();
    file.deleted_at = PbTime(None);
    if state.auth.update_file(&file).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    if state.auth.update_usage(&user_id, file.size).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    write_json_value(StatusCode::OK, json!({"status": "restored"}))
}
