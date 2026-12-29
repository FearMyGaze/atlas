use axum::body::Bytes;
use axum::extract::{FromRequest, FromRequestParts, Request};
use axum::http::request::Parts;
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::Response;
use std::ops::Deref;
use std::sync::Arc;

use crate::i18n;
use crate::state::AppState;

/// Request body limited to `MAX_BODY_SIZE`. Unlike Axum's default `Bytes`
/// rejection, oversized bodies return the API's localized
/// `400 INVALID_REQUEST`, matching Go's `http.MaxBytesReader` handling.
pub struct RequestBody(pub Bytes);

impl Deref for RequestBody {
    type Target = Bytes;

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl FromRequest<Arc<AppState>> for RequestBody {
    type Rejection = Response;

    async fn from_request(req: Request, state: &Arc<AppState>) -> Result<Self, Self::Rejection> {
        let limit = state.cfg.max_body_size.max(0) as usize;
        let (parts, body) = req.into_parts();
        match axum::body::to_bytes(body, limit).await {
            Ok(bytes) => Ok(RequestBody(bytes)),
            Err(_) => Err(i18n::write_error(
                &parts.headers,
                StatusCode::BAD_REQUEST,
                "INVALID_REQUEST",
            )),
        }
    }
}

/// Extractor that validates the Bearer JWT and X-Session-ID headers.
#[derive(Clone, Debug)]
pub struct AuthUser(pub String);

impl FromRequestParts<Arc<AppState>> for AuthUser {
    type Rejection = Response;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &Arc<AppState>,
    ) -> Result<Self, Self::Rejection> {
        let header = parts
            .headers
            .get(header::AUTHORIZATION)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("");
        if header.is_empty() || !header.starts_with("Bearer ") {
            return Err(i18n::write_error(
                &parts.headers,
                StatusCode::UNAUTHORIZED,
                "UNAUTHORIZED",
            ));
        }

        let session_id = parts
            .headers
            .get("X-Session-ID")
            .and_then(|v| v.to_str().ok())
            .unwrap_or("");
        if session_id.is_empty() {
            return Err(i18n::write_error(
                &parts.headers,
                StatusCode::UNAUTHORIZED,
                "UNAUTHORIZED",
            ));
        }

        let token = header.strip_prefix("Bearer ").unwrap_or("");
        let user_id = match state.auth.validate_token(token).await {
            Ok(uid) => uid,
            Err(_) => {
                return Err(i18n::write_error(
                    &parts.headers,
                    StatusCode::UNAUTHORIZED,
                    "TOKEN_EXPIRED",
                ))
            }
        };

        let session = match state.auth.get_session(session_id).await {
            Ok(session) => session,
            Err(_) => {
                return Err(i18n::write_error(
                    &parts.headers,
                    StatusCode::UNAUTHORIZED,
                    "SESSION_REVOKED",
                ))
            }
        };
        if session.user_id != user_id
            || session.token_hash.is_empty()
            || session.token_hash != crate::auth::AuthClient::hash_token(token)
        {
            return Err(i18n::write_error(
                &parts.headers,
                StatusCode::UNAUTHORIZED,
                "SESSION_REVOKED",
            ));
        }
        if state.cfg.require_approved_sessions
            && !state.cfg.auto_approve_sessions
            && !session.approved
        {
            return Err(i18n::write_error(
                &parts.headers,
                StatusCode::FORBIDDEN,
                "SESSION_NOT_APPROVED",
            ));
        }

        Ok(AuthUser(user_id))
    }
}

pub fn bearer_token(headers: &HeaderMap) -> String {
    let header = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("");
    if header.len() < 7 || &header[..7] != "Bearer " {
        return String::new();
    }
    header[7..].to_string()
}

/// Extractor that validates the admin Bearer token before any body extractor
/// runs, matching Go's `requireAdmin` ordering in admin handlers.
pub struct AdminAuth;

impl FromRequestParts<Arc<AppState>> for AdminAuth {
    type Rejection = Response;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &Arc<AppState>,
    ) -> Result<Self, Self::Rejection> {
        let token = bearer_token(&parts.headers);
        if token.is_empty() {
            return Err(i18n::write_error(
                &parts.headers,
                StatusCode::UNAUTHORIZED,
                "UNAUTHORIZED",
            ));
        }
        if state.auth.validate_admin_token(&token).await.is_err() {
            return Err(i18n::write_error(
                &parts.headers,
                StatusCode::UNAUTHORIZED,
                "UNAUTHORIZED",
            ));
        }
        Ok(AdminAuth)
    }
}
