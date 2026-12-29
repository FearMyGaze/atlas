use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::Response;
use chrono::Utc;
use serde::Deserialize;
use serde_json::json;
use std::collections::HashMap;
use std::sync::Arc;

use crate::access::{build_report, default_recent_limit};
use crate::extractors::{AdminAuth, RequestBody};
use crate::http::{read_json, write_json_value};
use crate::i18n;
use crate::state::AppState;
use crate::types::{File, PbTime};
use crate::validation::is_safe_id;

pub async fn get_quota(
    State(state): State<Arc<AppState>>,
    _admin: AdminAuth,
    headers: HeaderMap,
    Path(user_id): Path<String>,
) -> Response {
    if !is_safe_id(&user_id) {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "QUOTA_NOT_FOUND");
    }
    match state.auth.get_quota(&user_id).await {
        Ok(quota) => write_json_value(StatusCode::OK, json!(quota)),
        Err(_) => i18n::write_error(&headers, StatusCode::NOT_FOUND, "QUOTA_NOT_FOUND"),
    }
}

pub async fn set_quota(
    State(state): State<Arc<AppState>>,
    _admin: AdminAuth,
    headers: HeaderMap,
    Path(user_id): Path<String>,
    body: RequestBody,
) -> Response {
    if !is_safe_id(&user_id) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Req {
        quota_bytes: i64,
    }
    let req: Req = match read_json::<Req>(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.quota_bytes < 0 {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    if state
        .auth
        .update_quota(&user_id, req.quota_bytes)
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
        json!({"user_id": user_id, "quota_bytes": req.quota_bytes}),
    )
}

pub async fn cleanup(
    State(state): State<Arc<AppState>>,
    _admin: AdminAuth,
    _headers: HeaderMap,
) -> Response {
    tokio::spawn(async move {
        run_soft_delete(&state).await;
        run_hard_delete(&state).await;
    });

    write_json_value(StatusCode::OK, json!({"status": "cleanup started"}))
}

async fn run_soft_delete(state: &AppState) {
    let records = match state.auth.list_all("files").await {
        Ok(records) => records,
        Err(_) => return,
    };

    for raw in records {
        let mut file: File = match serde_json::from_value(raw) {
            Ok(file) => file,
            Err(_) => continue,
        };
        if file.status == "deleted" || !file.deleted_at.is_zero() {
            continue;
        }
        let threshold = 24.0 * state.cfg.soft_delete_days as f64;
        let age_hours = match file.accessed_at.time() {
            Some(accessed) => {
                Utc::now().signed_duration_since(accessed).num_seconds() as f64 / 3600.0
            }
            None => f64::INFINITY,
        };
        if age_hours < threshold {
            continue;
        }

        file.status = "deleted".to_string();
        file.deleted_at = PbTime::now();
        let _ = state.auth.update_file(&file).await;
        let _ = state.auth.update_usage(&file.user_id, -file.size).await;
    }
}

async fn run_hard_delete(state: &AppState) {
    let records = match state.auth.list_all("files").await {
        Ok(records) => records,
        Err(_) => return,
    };

    for raw in records {
        let file: File = match serde_json::from_value(raw) {
            Ok(file) => file,
            Err(_) => continue,
        };
        let deleted_at = match file.deleted_at.time() {
            Some(dt) => dt,
            None => continue,
        };
        let age_hours = Utc::now().signed_duration_since(deleted_at).num_seconds() as f64 / 3600.0;
        if age_hours < 24.0 * state.cfg.hard_delete_days as f64 {
            continue;
        }

        let _ = state
            .store
            .delete_file(&file.user_id, &file.id, &file.file_type)
            .await;
        let _ = state.store.delete_thumbnail(&file.user_id, &file.id).await;
        let _ = state.auth.delete_file_keys_for_file(&file.id).await;
        let _ = state.auth.delete_file_record(&file.id).await;
    }
}

pub async fn stats(
    State(_state): State<Arc<AppState>>,
    _admin: AdminAuth,
    _headers: HeaderMap,
) -> Response {
    write_json_value(StatusCode::OK, json!({"status": "ok"}))
}

pub async fn access_summary(
    State(state): State<Arc<AppState>>,
    _admin: AdminAuth,
    _headers: HeaderMap,
    Query(params): Query<HashMap<String, String>>,
) -> Response {
    let limit = params
        .get("limit")
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or_else(default_recent_limit);
    let report = build_report(&state.cfg.access_log_file(), limit).await;
    write_json_value(StatusCode::OK, json!(report))
}
