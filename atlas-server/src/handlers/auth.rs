use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::Response;
use serde::Deserialize;
use serde_json::json;
use std::sync::Arc;

use crate::extractors::{AdminAuth, AuthUser, RequestBody};
use crate::http::{client_ip, quota_info, read_json, write_json_value};
use crate::i18n;
use crate::state::AppState;
use crate::validation::{
    is_safe_id, MAX_EMAIL_LEN, MAX_PASSWORD_LEN, MAX_PENDING_SESSIONS_PER_USER, MIN_PASSWORD_LEN,
};

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
struct AuthRequest {
    email: String,
    password: String,
    device_name: String,
}

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
struct ChangePasswordRequest {
    current_password: String,
    new_password: String,
}

fn validate_change_password_request(req: &ChangePasswordRequest) -> bool {
    !req.current_password.is_empty()
        && req.current_password.len() <= MAX_PASSWORD_LEN
        && req.new_password.len() >= MIN_PASSWORD_LEN
        && req.new_password.len() <= MAX_PASSWORD_LEN
        && req.current_password != req.new_password
}

fn user_agent(headers: &HeaderMap) -> String {
    headers
        .get(axum::http::header::USER_AGENT)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string()
}

async fn check_pending_session_limit(
    state: &AppState,
    user_id: &str,
    headers: &HeaderMap,
) -> Result<(), Response> {
    if !state.cfg.require_approved_sessions || state.cfg.auto_approve_sessions {
        return Ok(());
    }
    let sessions = match state.auth.list_sessions(user_id).await {
        Ok(sessions) => sessions,
        Err(_) => {
            return Err(i18n::write_error(
                headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            ))
        }
    };
    let pending = sessions.iter().filter(|s| !s.approved).count();
    if pending >= MAX_PENDING_SESSIONS_PER_USER {
        return Err(i18n::write_error(
            headers,
            StatusCode::TOO_MANY_REQUESTS,
            "TOO_MANY_PENDING_SESSIONS",
        ));
    }
    Ok(())
}

pub async fn register(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    if !state.cfg.allow_registration {
        return i18n::write_error(&headers, StatusCode::FORBIDDEN, "REGISTRATION_DISABLED");
    }
    let req: AuthRequest = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.email.is_empty() || req.password.is_empty() {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    if req.email.len() > MAX_EMAIL_LEN
        || req.email.chars().any(|c| c.is_control())
        || req.password.len() < MIN_PASSWORD_LEN
        || req.password.len() > MAX_PASSWORD_LEN
    {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    let (token, user_id, user_email, user_tier) =
        match state.auth.register_user(&req.email, &req.password).await {
            Ok(res) => res,
            Err(err) => {
                tracing::error!(error = %err, email = %req.email, "register failed");
                return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "REGISTRATION_FAILED");
            }
        };

    if let Err(resp) = check_pending_session_limit(&state, &user_id, &headers).await {
        return resp;
    }
    let session_id = match state
        .auth
        .create_session(
            &user_id,
            &token,
            &req.device_name.chars().take(200).collect::<String>(),
            &client_ip(&headers),
            &user_agent(&headers).chars().take(512).collect::<String>(),
            state.cfg.auto_approve_sessions,
        )
        .await
    {
        Ok(id) => id,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    let quota = quota_info(&state, &user_id).await;
    write_json_value(
        StatusCode::CREATED,
        json!({
            "token": token,
            "session_id": session_id,
            "session_approved": !state.cfg.require_approved_sessions
                || state.cfg.auto_approve_sessions,
            "user": {"id": user_id, "email": user_email, "tier": user_tier},
            "quota": quota,
        }),
    )
}

pub async fn login(
    State(state): State<Arc<AppState>>,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    let req: AuthRequest = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.email.is_empty() || req.password.is_empty() {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    if req.email.len() > MAX_EMAIL_LEN
        || req.email.chars().any(|c| c.is_control())
        || req.password.len() > MAX_PASSWORD_LEN
    {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    let (token, user_id, user_email, user_tier) =
        match state.auth.login_user(&req.email, &req.password).await {
            Ok(res) => res,
            Err(_) => return i18n::write_error(&headers, StatusCode::UNAUTHORIZED, "LOGIN_FAILED"),
        };

    if let Err(resp) = check_pending_session_limit(&state, &user_id, &headers).await {
        return resp;
    }
    let session_id = match state
        .auth
        .create_session(
            &user_id,
            &token,
            &req.device_name.chars().take(200).collect::<String>(),
            &client_ip(&headers),
            &user_agent(&headers).chars().take(512).collect::<String>(),
            state.cfg.auto_approve_sessions,
        )
        .await
    {
        Ok(id) => id,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    let quota = quota_info(&state, &user_id).await;
    write_json_value(
        StatusCode::OK,
        json!({
            "token": token,
            "session_id": session_id,
            "session_approved": !state.cfg.require_approved_sessions
                || state.cfg.auto_approve_sessions,
            "user": {"id": user_id, "email": user_email, "tier": user_tier},
            "quota": quota,
        }),
    )
}

pub async fn change_password(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    let req: ChangePasswordRequest = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if !validate_change_password_request(&req) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    let email = match state.auth.get_user_email(&user_id).await {
        Ok(email) => email,
        Err(err) => {
            tracing::error!(user_id = %user_id, error = %err, "failed to load user for password change");
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            );
        }
    };

    if state
        .auth
        .verify_user_password(&email, &req.current_password)
        .await
        .is_err()
    {
        return i18n::write_error(&headers, StatusCode::UNAUTHORIZED, "INVALID_PASSWORD");
    }

    if let Err(err) = state
        .auth
        .update_user_password(&user_id, &req.new_password)
        .await
    {
        tracing::error!(user_id = %user_id, error = %err, "failed to update user password");
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    // PocketBase rotates the user's token key on password change, so the
    // current device needs a fresh token. Rebind only the current session and
    // revoke every other session for the account.
    let (new_token, _uid, user_email, user_tier) = match state
        .auth
        .login_user(&email, &req.new_password)
        .await
    {
        Ok(res) => res,
        Err(err) => {
            tracing::error!(user_id = %user_id, error = %err, "failed to issue token after password change");
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            );
        }
    };
    let session_id = headers
        .get("X-Session-ID")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if let Err(err) = state
        .auth
        .update_session_token_hash(session_id, &new_token)
        .await
    {
        tracing::error!(
            error = %err,
            session_id = %session_id,
            "failed to bind token after password change"
        );
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    let sessions = state.auth.list_sessions(&user_id).await.unwrap_or_default();
    for session in sessions {
        if session.id != session_id {
            if let Err(err) = state.auth.revoke_session(&session.id).await {
                tracing::warn!(
                    session_id = %session.id,
                    error = %err,
                    "failed to revoke session after password change"
                );
            }
        }
    }

    let quota = quota_info(&state, &user_id).await;
    write_json_value(
        StatusCode::OK,
        json!({
            "token": new_token,
            "user": {"id": user_id, "email": user_email, "tier": user_tier},
            "quota": quota,
        }),
    )
}

pub async fn refresh_token(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    let token = crate::extractors::bearer_token(&headers);
    if token.is_empty() {
        return i18n::write_error(&headers, StatusCode::UNAUTHORIZED, "UNAUTHORIZED");
    }

    let (new_token, _uid, user_email, user_tier) = match state.auth.refresh_user_token(&token).await
    {
        Ok(res) => res,
        Err(err) => {
            tracing::error!(error = %err, "refresh token failed");
            return i18n::write_error(&headers, StatusCode::UNAUTHORIZED, "TOKEN_EXPIRED");
        }
    };
    let session_id = headers
        .get("X-Session-ID")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if let Err(err) = state
        .auth
        .update_session_token_hash(session_id, &new_token)
        .await
    {
        tracing::error!(
            error = %err,
            session_id = %session_id,
            "failed to bind refreshed token to session"
        );
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }

    let quota = quota_info(&state, &user_id).await;
    write_json_value(
        StatusCode::OK,
        json!({
            "token": new_token,
            "user": {"id": user_id, "email": user_email, "tier": user_tier},
            "quota": quota,
        }),
    )
}

pub async fn get_me(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    let _ = &headers;
    let tier = match state.auth.get_user_tier(&user_id).await {
        Ok(tier) => tier,
        Err(err) => {
            tracing::warn!(user_id = %user_id, error = %err, "failed to get user tier");
            "free".to_string()
        }
    };

    let quota = quota_info(&state, &user_id).await;
    write_json_value(
        StatusCode::OK,
        json!({
            "id": user_id,
            "tier": tier,
            "quota": quota,
        }),
    )
}

pub async fn delete_me(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    let files = state
        .auth
        .list_file_records(&user_id, None, true)
        .await
        .unwrap_or_default();
    if state.auth.delete_user(&user_id).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    for file in files {
        if let Err(err) = state
            .store
            .delete_file(&user_id, &file.id, &file.file_type)
            .await
        {
            tracing::warn!(user_id = %user_id, file_id = %file.id, error = %err, "failed to delete account file");
        }
        let _ = state.store.delete_thumbnail(&user_id, &file.id).await;
    }
    if let Err(err) = state.auth.cleanup_user_metadata(&user_id).await {
        tracing::warn!(user_id = %user_id, error = %err, "failed to cleanup user metadata");
    }
    let _ =
        tokio::fs::remove_dir_all(std::path::Path::new(&state.cfg.data_path).join(&user_id)).await;
    write_json_value(StatusCode::OK, json!({"status": "deleted"}))
}

pub async fn list_sessions(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    let sessions = match state.auth.list_sessions(&user_id).await {
        Ok(sessions) => sessions,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    if sessions.is_empty() {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "NO_SESSIONS");
    }
    write_json_value(StatusCode::OK, json!(sessions))
}

pub async fn revoke_session(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(session_id): Path<String>,
) -> Response {
    if session_id.is_empty() {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "SESSION_ID_REQUIRED");
    }

    let sessions = match state.auth.list_sessions(&user_id).await {
        Ok(sessions) => sessions,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };

    let owns = sessions.iter().any(|s| s.id == session_id);
    if !owns {
        return i18n::write_error(&headers, StatusCode::FORBIDDEN, "SESSION_NOT_OWNED");
    }

    if state.auth.revoke_session(&session_id).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::OK, json!({"status": "revoked"}))
}

pub async fn set_user_tier(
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
        tier: String,
    }
    let req: Req = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if req.tier.is_empty() {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }

    if state
        .auth
        .update_user_tier(&user_id, &req.tier)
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
        json!({"user_id": user_id, "tier": req.tier}),
    )
}

pub async fn admin_list_sessions(
    State(state): State<Arc<AppState>>,
    _admin: AdminAuth,
    headers: HeaderMap,
) -> Response {
    let sessions = match state.auth.list_all_sessions().await {
        Ok(sessions) => sessions,
        Err(_) => {
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    };
    if sessions.is_empty() {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "NO_SESSIONS");
    }
    write_json_value(StatusCode::OK, json!(sessions))
}

pub async fn admin_approve_session(
    State(state): State<Arc<AppState>>,
    _admin: AdminAuth,
    headers: HeaderMap,
    Path(session_id): Path<String>,
) -> Response {
    if session_id.is_empty() {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "SESSION_ID_REQUIRED");
    }
    if state.auth.get_session(&session_id).await.is_err() {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "SESSION_NOT_FOUND");
    }
    if state
        .auth
        .set_session_approved(&session_id, true)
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
        json!({"session_id": session_id, "approved": true}),
    )
}

pub async fn admin_revoke_session(
    State(state): State<Arc<AppState>>,
    _admin: AdminAuth,
    headers: HeaderMap,
    Path(session_id): Path<String>,
) -> Response {
    if session_id.is_empty() {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "SESSION_ID_REQUIRED");
    }
    if state.auth.get_session(&session_id).await.is_err() {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "SESSION_NOT_FOUND");
    }
    if state.auth.revoke_session(&session_id).await.is_err() {
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::OK, json!({"status": "revoked"}))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn req(current: &str, new: &str) -> ChangePasswordRequest {
        ChangePasswordRequest {
            current_password: current.to_string(),
            new_password: new.to_string(),
        }
    }

    #[test]
    fn validates_change_password_requests() {
        assert!(validate_change_password_request(&req(
            "oldpass123",
            "newpass123"
        )));
        assert!(!validate_change_password_request(&req("", "newpass123")));
        assert!(!validate_change_password_request(&req(
            "oldpass123",
            "short"
        )));
        assert!(!validate_change_password_request(&req(
            "oldpass123",
            &"a".repeat(MAX_PASSWORD_LEN + 1)
        )));
        assert!(!validate_change_password_request(&req(
            &"a".repeat(MAX_PASSWORD_LEN + 1),
            "newpass123"
        )));
        assert!(!validate_change_password_request(&req(
            "samepass1",
            "samepass1"
        )));
    }
}
