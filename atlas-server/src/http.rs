use axum::body::Body;
use axum::http::{header, HeaderMap, StatusCode};
use axum::response::Response;
use rand::{rngs::OsRng, Rng};
use serde::de::DeserializeOwned;
use serde::Serialize;
use serde_json::{json, Value};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

use crate::i18n;
use crate::state::AppState;
use crate::types::ApiError;

pub fn write_json<T: Serialize>(status: StatusCode, value: &T) -> Response {
    let mut bytes = serde_json::to_vec(value).unwrap_or_else(|_| b"{}".to_vec());
    // Go's json.Encoder.Encode terminates each JSON document with a newline.
    bytes.push(b'\n');
    Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, "application/json")
        .header(header::CACHE_CONTROL, "no-store")
        .body(Body::from(bytes))
        .unwrap()
}

pub fn write_json_value(status: StatusCode, value: Value) -> Response {
    write_json(status, &value)
}

pub fn read_json<T: DeserializeOwned>(body: &[u8]) -> Option<T> {
    // Match Go's json.Decoder.Decode: parse the first JSON value and ignore
    // any trailing input instead of requiring the whole body to be one value.
    let mut deserializer = serde_json::Deserializer::from_slice(body);
    T::deserialize(&mut deserializer).ok()
}

pub fn new_id() -> String {
    const CHARSET: &[u8] = b"abcdefghijklmnopqrstuvwxyz0123456789";
    let mut rng = OsRng;
    let mut out = String::with_capacity(15);
    for _ in 0..15 {
        let idx = rng.gen_range(0..CHARSET.len());
        out.push(CHARSET[idx] as char);
    }
    out
}

fn parse_peer_ip(headers: &HeaderMap) -> Option<IpAddr> {
    let raw = headers
        .get(crate::middleware::REMOTE_ADDR_HEADER)
        .and_then(|v| v.to_str().ok())?
        .trim();
    if raw.is_empty() {
        return None;
    }
    if let Ok(addr) = raw.parse::<SocketAddr>() {
        return Some(addr.ip());
    }
    raw.parse::<IpAddr>().ok()
}

/// Only loopback and private-network peers are treated as trusted reverse
/// proxies (Cloudflare Tunnel sidecar, Docker network, localhost). Public peers cannot
/// spoof X-Forwarded-For.
fn is_trusted_proxy_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            v4.is_loopback() || v4.is_private() || v4.is_link_local() || v4 == Ipv4Addr::UNSPECIFIED
        }
        IpAddr::V6(v6) => {
            if let Some(mapped) = v6.to_ipv4_mapped() {
                return is_trusted_proxy_ip(IpAddr::V4(mapped));
            }
            v6.is_loopback()
                || v6.is_unspecified()
                || (v6.segments()[0] & 0xfe00) == 0xfc00
                || (v6.segments()[0] & 0xffc0) == 0xfe80
                || v6 == Ipv6Addr::LOCALHOST
        }
    }
}

fn rightmost_forwarded_ip(headers: &HeaderMap) -> Option<IpAddr> {
    let xff = headers
        .get("X-Forwarded-For")
        .and_then(|v| v.to_str().ok())?;
    // Proxies append the addresses they saw. Only trust the final entry; if a
    // trusted proxy emits something malformed, fall back to the peer IP rather
    // than trusting a client-supplied prefix.
    xff.rsplit(',').next()?.trim().parse::<IpAddr>().ok()
}

/// Returns the effective client IP. X-Forwarded-For is honored only when the
/// direct peer is a trusted loopback/private proxy, and the rightmost entry is
/// used.
pub fn client_ip(headers: &HeaderMap) -> String {
    client_ip_with_peer(headers, parse_peer_ip(headers))
}

/// Returns the effective client IP when the direct peer address is already
/// known from `ConnectInfo` (used by the outermost access-tracking middleware
/// before the internal remote-address header is attached).
pub fn client_ip_with_peer(headers: &HeaderMap, peer: Option<IpAddr>) -> String {
    if let Some(peer) = peer {
        if is_trusted_proxy_ip(peer) {
            if let Some(forwarded) = rightmost_forwarded_ip(headers) {
                return forwarded.to_string();
            }
        }
        return peer.to_string();
    }
    String::new()
}

/// Fetches or creates a user's quota and returns it as a JSON object.
pub async fn quota_info(state: &AppState, user_id: &str) -> Option<Value> {
    match state.auth.get_quota(user_id).await {
        Ok(q) => Some(json!({
            "quota_bytes": q.quota_bytes,
            "usage_bytes": q.usage_bytes,
        })),
        Err(_) => {
            if state
                .auth
                .create_quota(user_id, state.cfg.default_quota)
                .await
                .is_err()
            {
                return None;
            }
            match state.auth.get_quota(user_id).await {
                Ok(q) => Some(json!({
                    "quota_bytes": q.quota_bytes,
                    "usage_bytes": q.usage_bytes,
                })),
                Err(_) => None,
            }
        }
    }
}

pub fn api_error_response(headers: &HeaderMap, err: &anyhow::Error) -> Response {
    if let Some(api) = err.downcast_ref::<ApiError>() {
        let status = StatusCode::from_u16(api.code).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
        return i18n::write_raw_error(status, &api.err_code, &api.message);
    }
    i18n::write_error(headers, StatusCode::INTERNAL_SERVER_ERROR, "INTERNAL_ERROR")
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::http::HeaderValue;

    #[test]
    fn trusts_forwarded_for_only_from_internal_peers() {
        let mut headers = HeaderMap::new();
        headers.insert(
            crate::middleware::REMOTE_ADDR_HEADER,
            HeaderValue::from_static("172.18.0.5:44444"),
        );
        headers.insert(
            "X-Forwarded-For",
            HeaderValue::from_static("1.2.3.4, 203.0.113.9"),
        );
        assert_eq!(client_ip(&headers), "203.0.113.9");

        let mut malformed_forwarded = HeaderMap::new();
        malformed_forwarded.insert(
            crate::middleware::REMOTE_ADDR_HEADER,
            HeaderValue::from_static("172.18.0.5:44444"),
        );
        malformed_forwarded.insert(
            "X-Forwarded-For",
            HeaderValue::from_static("1.2.3.4, not-an-ip"),
        );
        assert_eq!(client_ip(&malformed_forwarded), "172.18.0.5");

        let mut public_peer = HeaderMap::new();
        public_peer.insert(
            crate::middleware::REMOTE_ADDR_HEADER,
            HeaderValue::from_static("198.51.100.7:1234"),
        );
        public_peer.insert("X-Forwarded-For", HeaderValue::from_static("1.2.3.4"));
        assert_eq!(client_ip(&public_peer), "198.51.100.7");

        let mut direct = HeaderMap::new();
        direct.insert(
            crate::middleware::REMOTE_ADDR_HEADER,
            HeaderValue::from_static("127.0.0.1:9999"),
        );
        assert_eq!(client_ip(&direct), "127.0.0.1");
    }
    #[test]
    fn writes_json_with_no_store() {
        let res = write_json(StatusCode::OK, &json!({"token": "secret"}));
        assert_eq!(res.headers()[header::CACHE_CONTROL], "no-store");
        assert_eq!(res.headers()[header::CONTENT_TYPE], "application/json");
    }
}
