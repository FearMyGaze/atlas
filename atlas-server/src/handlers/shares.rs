use axum::extract::{Path, State};
use axum::http::{HeaderMap, HeaderValue, StatusCode};
use axum::response::Response;
use chrono::{Duration, Utc};
use rand::{rngs::OsRng, RngCore};
use serde::Deserialize;
use serde_json::json;
use std::sync::Arc;

use crate::extractors::{AuthUser, RequestBody};
use crate::handlers::download::serve_range;
use crate::http::{new_id, read_json, write_json_value};
use crate::i18n;
use crate::state::AppState;
use crate::types::{PbTime, Share};
use crate::validation::{is_safe_id, is_valid_share_token};

const DEFAULT_SHARE_TTL_HOURS: i64 = 24 * 7;
const MAX_SHARE_TTL_HOURS: i64 = 24 * 30;

fn new_share_token() -> String {
    let mut bytes = [0u8; 32];
    OsRng.fill_bytes(&mut bytes);
    hex::encode(bytes)
}

pub async fn create_share(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        resource_type: String,
        resource_id: String,
        permission: String,
        expires_in_hours: Option<i64>,
    }
    let req: Req = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.resource_type != "file" && req.resource_type != "folder" {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_RESOURCE_TYPE");
    }
    if req.permission != "view" && req.permission != "write" {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_PERMISSION");
    }
    if !is_safe_id(&req.resource_id) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    if req.resource_type == "file" {
        match state.auth.get_file(&user_id, &req.resource_id).await {
            Ok(Some(file)) if file.status != "deleted" => {}
            Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_NOT_FOUND"),
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        }
    } else {
        match state.auth.get_folder(&req.resource_id).await {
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

    let ttl_hours = match req.expires_in_hours {
        None => DEFAULT_SHARE_TTL_HOURS,
        Some(hours) if hours > 0 && hours <= MAX_SHARE_TTL_HOURS => hours,
        Some(_) => {
            return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
        }
    };
    let expires = match Duration::try_hours(ttl_hours)
        .and_then(|duration| Utc::now().checked_add_signed(duration))
    {
        Some(expires) => expires,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };

    let share = Share {
        id: new_id(),
        user_id,
        resource_type: req.resource_type,
        resource_id: req.resource_id,
        permission: req.permission,
        token: new_share_token(),
        expires_at: PbTime(Some(expires)),
        created_at: PbTime::now(),
    };

    if state.auth.create_share(&share).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::CREATED, json!(share))
}

pub async fn access_share(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    Path(token): Path<String>,
) -> Response {
    if !is_valid_share_token(&token) {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "SHARE_NOT_FOUND");
    }
    let share = match state.auth.get_share_by_token(&token).await {
        Ok(Some(share)) => share,
        Ok(None) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "SHARE_NOT_FOUND"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    // Fail closed: shares without a valid future expiry are treated as expired.
    match share.expires_at.time() {
        Some(expires) if Utc::now() <= expires => {}
        _ => return i18n::write_error(&headers, StatusCode::GONE, "SHARE_EXPIRED"),
    }

    if share.resource_type == "file" && share.permission == "view" {
        let file = match state
            .auth
            .get_file(&share.user_id, &share.resource_id)
            .await
        {
            Ok(Some(file)) if file.status != "deleted" => file,
            Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_NOT_FOUND"),
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        };

        if let Err(err) = state.store.check_download_quota(&share.user_id).await {
            if let Some(api) = err.downcast_ref::<crate::types::ApiError>() {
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

        let (file_handle, len) = match state
            .store
            .open_file(&share.user_id, &file.id, &file.file_type)
            .await
        {
            Ok(Some(opened)) => opened,
            Ok(None) => {
                return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_NOT_ON_DISK")
            }
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        };

        // Stream from disk (with Range support) instead of buffering the whole
        // shared file in memory on this unauthenticated endpoint.
        let mut response = serve_range(
            &headers,
            file_handle,
            len,
            "application/octet-stream",
            None,
            None,
        )
        .await;
        if let Ok(value) = HeaderValue::from_str(&file.mime_type) {
            response.headers_mut().insert("x-file-mime", value);
        }
        return response;
    }

    if share.resource_type == "folder" {
        let folder = match state.auth.get_folder(&share.resource_id).await {
            Ok(Some(folder)) if folder.user_id == share.user_id => folder,
            Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FOLDER_NOT_FOUND"),
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        };

        let files = match state
            .auth
            .list_file_records(&share.user_id, Some(&share.resource_id), false)
            .await
        {
            Ok(files) => files,
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        };
        let sub_folders = match state
            .auth
            .list_sub_folder_records(&share.user_id, &share.resource_id)
            .await
        {
            Ok(folders) => folders,
            Err(_) => {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                )
            }
        };

        return write_json_value(
            StatusCode::OK,
            json!({
                "share": share,
                "folder": folder,
                "files": files,
                "folders": sub_folders,
            }),
        );
    }

    write_json_value(
        StatusCode::OK,
        json!({
            "share": share,
            "resource_type": share.resource_type,
            "resource_id": share.resource_id,
            "permission": share.permission,
        }),
    )
}

pub async fn revoke_share(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(share_id): Path<String>,
) -> Response {
    if !is_safe_id(&share_id) {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "SHARE_NOT_FOUND");
    }
    match state.auth.get_share_by_id(&share_id).await {
        Ok(Some(share)) if share.user_id == user_id => {}
        Ok(_) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "SHARE_NOT_FOUND"),
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    }
    if state.auth.delete_share_record(&share_id).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::OK, json!({"status": "revoked"}))
}
