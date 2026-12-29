use axum::extract::{ConnectInfo, Request, State};
use axum::http::{header, HeaderMap, HeaderName, HeaderValue, StatusCode};
use axum::middleware::Next;
use axum::response::Response;
use std::net::SocketAddr;
use std::sync::Arc;

use crate::access::make_event;
use crate::i18n;
use crate::state::AppState;

pub const REMOTE_ADDR_HEADER: &str = "x-atlas-remote-addr";

const BROWSER_UA: &[&str] = &["Chrome/", "Firefox/", "Safari/", "Edg/", "Trident/", "OPR/"];

fn is_browser(ua: &str) -> bool {
    BROWSER_UA.iter().any(|p| ua.contains(p))
}

/// Combined browser-blocking and security-header middleware.
/// Browser requests are rejected before security headers are attached,
/// matching the Go middleware ordering.
pub async fn browser_and_security(
    State(state): State<Arc<AppState>>,
    mut req: Request,
    next: Next,
) -> Response {
    // Record the peer address for handlers that need a fallback when
    // X-Forwarded-For is absent (matching Go's r.RemoteAddr).
    let remote_header = HeaderName::from_static(REMOTE_ADDR_HEADER);
    let remote_addr = req
        .extensions()
        .get::<ConnectInfo<SocketAddr>>()
        .map(|ConnectInfo(addr)| addr.to_string());
    req.headers_mut().remove(&remote_header);
    if let Some(addr) = remote_addr {
        if let Ok(value) = HeaderValue::from_str(&addr) {
            req.headers_mut().insert(remote_header, value);
        }
    }

    if !state.cfg.disable_browser_block {
        let ua = req
            .headers()
            .get(header::USER_AGENT)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("");
        if is_browser(ua) {
            return i18n::write_error(
                req.headers(),
                StatusCode::FORBIDDEN,
                "BROWSER_ACCESS_DENIED",
            );
        }
    }

    let mut res = next.run(req).await;
    let headers = res.headers_mut();
    let values = [
        ("x-content-type-options", "nosniff"),
        ("x-frame-options", "DENY"),
        ("x-xss-protection", "0"),
        ("referrer-policy", "strict-origin-when-cross-origin"),
        (
            "permissions-policy",
            "geolocation=(), microphone=(), camera=()",
        ),
        (
            "strict-transport-security",
            "max-age=63072000; includeSubDomains",
        ),
        (
            "content-security-policy",
            "default-src 'none'; frame-ancestors 'none'",
        ),
    ];
    for (name, value) in values {
        if let (Ok(name), Ok(value)) = (
            HeaderName::from_bytes(name.as_bytes()),
            HeaderValue::from_str(value),
        ) {
            headers.insert(name, value);
        }
    }
    headers.remove(header::SERVER);
    res
}

/// Outermost middleware that records every incoming request and its effective
/// client IP, including browser-blocked and rate-limited requests. Logging is
/// asynchronous and fail-open so it never blocks a request.
pub async fn track_access(
    State(state): State<Arc<AppState>>,
    req: Request,
    next: Next,
) -> Response {
    let peer = req
        .extensions()
        .get::<ConnectInfo<SocketAddr>>()
        .map(|ConnectInfo(addr)| addr.ip());
    let ip = crate::http::client_ip_with_peer(req.headers(), peer);
    let method = req.method().as_str().to_string();
    let path = req.uri().path().to_string();
    let user_agent = req
        .headers()
        .get(header::USER_AGENT)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string();

    let res = next.run(req).await;
    state.access.log(make_event(
        ip,
        &method,
        &path,
        res.status().as_u16(),
        &user_agent,
    ));
    res
}

fn is_auth_endpoint(path: &str) -> bool {
    matches!(path, "/auth/login" | "/auth/register" | "/auth/password")
}

/// Token-bucket rate limiting keyed by the effective client IP. Login and
/// registration use a separate, stricter limiter.
pub async fn rate_limit(State(state): State<Arc<AppState>>, req: Request, next: Next) -> Response {
    if state.cfg.disable_rate_limit {
        return next.run(req).await;
    }
    let limiter = if is_auth_endpoint(req.uri().path()) {
        &state.auth_limiter
    } else {
        &state.limiter
    };
    let key = client_key(req.headers(), &req);
    if !limiter.allow(&key) {
        let mut resp = i18n::write_error(
            req.headers(),
            StatusCode::TOO_MANY_REQUESTS,
            "TOO_MANY_REQUESTS",
        );
        resp.headers_mut()
            .insert(header::RETRY_AFTER, HeaderValue::from_static("1"));
        return resp;
    }
    next.run(req).await
}

fn client_key(headers: &HeaderMap, req: &Request) -> String {
    let ip = crate::http::client_ip(headers);
    if !ip.is_empty() {
        return format!("ip:{}", ip);
    }
    if let Some(ConnectInfo(addr)) = req.extensions().get::<ConnectInfo<SocketAddr>>() {
        return format!("ip:{}", addr.ip());
    }
    "ip:unknown".to_string()
}
