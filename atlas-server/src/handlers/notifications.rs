use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::Response;
use serde::Deserialize;
use serde_json::json;
use std::sync::Arc;

use crate::extractors::{AuthUser, RequestBody};
use crate::http::{new_id, read_json, write_json_value};
use crate::i18n;
use crate::state::AppState;
use crate::types::{Notification, PbTime};
use crate::validation::is_safe_id;

const MAX_CIPHERTEXT_HEX: usize = 64 * 1024;
const MAX_KEY_ID: usize = 128;

fn is_hex(value: &str) -> bool {
    !value.is_empty() && value.bytes().all(|b| b.is_ascii_hexdigit())
}

fn validate_encrypted_payload(ciphertext: &str, nonce: &str, key_id: &str) -> bool {
    if ciphertext.is_empty()
        || ciphertext.len() > MAX_CIPHERTEXT_HEX
        || ciphertext.len() % 2 != 0
        || !is_hex(ciphertext)
    {
        return false;
    }
    if nonce.len() != 48 || !is_hex(nonce) {
        return false;
    }
    if key_id.is_empty()
        || key_id.len() > MAX_KEY_ID
        || !key_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
    {
        return false;
    }
    true
}

pub async fn list_notifications(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    match state.auth.list_notifications(&user_id).await {
        Ok(notifications) if notifications.is_empty() => {
            i18n::write_error(&headers, StatusCode::NOT_FOUND, "NO_NOTIFICATIONS")
        }
        Ok(notifications) => write_json_value(StatusCode::OK, json!(notifications)),
        Err(_) => i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        ),
    }
}

pub async fn create_notification(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        ciphertext: String,
        nonce: String,
        key_id: String,
    }

    let req: Req = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if !validate_encrypted_payload(&req.ciphertext, &req.nonce, &req.key_id) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    let notification = Notification {
        id: new_id(),
        user_id,
        ciphertext: req.ciphertext,
        nonce: req.nonce,
        key_id: req.key_id,
        created_at: PbTime::now(),
    };
    match state.auth.create_notification(&notification).await {
        Ok(()) => write_json_value(StatusCode::CREATED, json!(notification)),
        Err(err) => {
            tracing::warn!(error = %err, "failed to create encrypted notification");
            i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    }
}

pub async fn delete_notification(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(notification_id): Path<String>,
) -> Response {
    if !is_safe_id(&notification_id) {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "NOTIFICATION_NOT_FOUND");
    }
    match state
        .auth
        .get_notification(&user_id, &notification_id)
        .await
    {
        Ok(Some(notification)) => {
            if state
                .auth
                .delete_notification_record(&notification.id)
                .await
                .is_err()
            {
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                );
            }
            write_json_value(StatusCode::OK, json!({"deleted": notification.id}))
        }
        Ok(None) => i18n::write_error(&headers, StatusCode::NOT_FOUND, "NOTIFICATION_NOT_FOUND"),
        Err(_) => i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        ),
    }
}

pub async fn clear_notifications(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    let notifications = match state.auth.list_notifications(&user_id).await {
        Ok(notifications) => notifications,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    for notification in notifications {
        if let Err(err) = state
            .auth
            .delete_notification_record(&notification.id)
            .await
        {
            tracing::warn!(notification_id = %notification.id, error = %err, "failed to delete notification");
        }
    }
    write_json_value(StatusCode::OK, json!({"cleared": true}))
}
