use axum::middleware;
use axum::routing::{delete, get, post, put};
use axum::Router;
use std::sync::Arc;

use crate::handlers;
use crate::middleware as mw;
use crate::state::AppState;

/// Builds the Axum router with all API routes and middleware layers.
pub fn build_router(state: Arc<AppState>) -> Router {
    let public_routes = Router::new()
        .route("/auth/register", post(handlers::auth::register))
        .route("/auth/login", post(handlers::auth::login))
        .route("/shares/{id}", get(handlers::shares::access_share));

    // Admin routes validate their bearer token inside the handler, matching Go.
    let admin_routes = Router::new()
        .route(
            "/admin/users/{id}/quota",
            get(handlers::admin::get_quota).put(handlers::admin::set_quota),
        )
        .route("/admin/users/{id}/tier", put(handlers::auth::set_user_tier))
        .route("/admin/sessions", get(handlers::auth::admin_list_sessions))
        .route(
            "/admin/sessions/{id}",
            delete(handlers::auth::admin_revoke_session),
        )
        .route(
            "/admin/sessions/{id}/approve",
            post(handlers::auth::admin_approve_session),
        )
        .route("/admin/cleanup", post(handlers::admin::cleanup))
        .route("/admin/stats", get(handlers::admin::stats))
        .route("/admin/access", get(handlers::admin::access_summary));

    // Authenticated user routes (handlers use the AuthUser extractor). Go wraps
    // these with `authMw(rateLimitMw(userMux))` inside the global rate limiter,
    // so authenticated requests consume two rate-limit tokens.
    let user_routes = Router::new()
        .route("/upload/init", post(handlers::upload::upload_init))
        .route(
            "/upload/{id}/chunks/{index}",
            put(handlers::upload::upload_chunk),
        )
        .route(
            "/upload/{id}/complete",
            post(handlers::upload::upload_complete),
        )
        .route("/files", get(handlers::upload::list_files))
        .route("/files/batch", delete(handlers::upload::files_batch_delete))
        .route(
            "/files/{id}",
            get(handlers::download::file_download)
                .put(handlers::upload::file_move)
                .delete(handlers::upload::file_delete),
        )
        .route("/files/{id}/restore", post(handlers::upload::file_restore))
        .route("/thumbnails/{id}", get(handlers::download::thumbnail))
        .route(
            "/folders",
            post(handlers::folders::create_folder).get(handlers::folders::list_folders),
        )
        .route(
            "/folders/shared",
            get(handlers::folders::list_shared_folders),
        )
        .route(
            "/folders/{id}",
            get(handlers::folders::get_folder)
                .put(handlers::folders::update_folder)
                .delete(handlers::folders::delete_folder),
        )
        .route(
            "/folders/{id}/share",
            post(handlers::folders::share_folder).delete(handlers::folders::revoke_share_folder),
        )
        .route("/downloads", post(handlers::download::download_from_url))
        .route(
            "/downloads/requests",
            get(handlers::download::list_download_requests),
        )
        .route(
            "/downloads/requests/{id}",
            get(handlers::download::get_download_request)
                .delete(handlers::download::cancel_download_request),
        )
        .route(
            "/notifications",
            get(handlers::notifications::list_notifications)
                .post(handlers::notifications::create_notification)
                .delete(handlers::notifications::clear_notifications),
        )
        .route(
            "/notifications/{id}",
            delete(handlers::notifications::delete_notification),
        )
        .route("/shares", post(handlers::shares::create_share))
        .route("/shares/{id}", delete(handlers::shares::revoke_share))
        .route(
            "/vault",
            get(handlers::vault::get_vault)
                .post(handlers::vault::create_vault)
                .put(handlers::vault::update_vault),
        )
        .route("/vault/keys", get(handlers::vault::list_file_keys))
        .route(
            "/vault/keys/{file_id}",
            put(handlers::vault::put_file_key).delete(handlers::vault::delete_file_key),
        )
        .route("/auth/refresh", post(handlers::auth::refresh_token))
        .route("/auth/password", put(handlers::auth::change_password))
        .route(
            "/auth/me",
            get(handlers::auth::get_me).delete(handlers::auth::delete_me),
        )
        .route("/auth/sessions", get(handlers::auth::list_sessions))
        .route(
            "/auth/sessions/{id}",
            delete(handlers::auth::revoke_session),
        )
        .layer(middleware::from_fn_with_state(
            state.clone(),
            mw::rate_limit,
        ));

    let router = public_routes.merge(admin_routes).merge(user_routes);

    // Layers are applied inner-to-outer in the same order as Go:
    // browser block + security headers -> rate limit -> handler.
    // Body size limits are enforced lazily by the `RequestBody` extractor.
    router
        .layer(middleware::from_fn_with_state(
            state.clone(),
            mw::rate_limit,
        ))
        .layer(middleware::from_fn_with_state(
            state.clone(),
            mw::browser_and_security,
        ))
        .layer(middleware::from_fn_with_state(
            state.clone(),
            mw::track_access,
        ))
        .with_state(state)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::auth::AuthClient;
    use crate::config::Config;
    use crate::crypto::Crypter;
    use crate::processor::Processor;
    use crate::ratelimit::Limiter;
    use crate::storage::Storage;
    use axum::body::Body;
    use axum::http::{header, Request, StatusCode};
    use axum::response::Response;
    use chrono::Utc;
    use tower::ServiceExt;

    async fn test_app() -> Router {
        test_app_with(|_| {}).await
    }

    async fn test_app_with(configure: impl FnOnce(&mut Config)) -> Router {
        let mut cfg = Config::load();
        let unique = format!(
            "atlas-router-test-{}-{}",
            std::process::id(),
            Utc::now().timestamp_nanos_opt().unwrap_or(0)
        );
        let base = std::env::temp_dir().join(unique);
        cfg.data_path = base.join("data").to_string_lossy().into_owned();
        cfg.tmp_path = base.join("tmp").to_string_lossy().into_owned();
        cfg.disable_rate_limit = true;
        cfg.disable_browser_block = false;
        cfg.max_body_size = 1024;
        configure(&mut cfg);
        test_app_with_cfg(cfg).await
    }

    async fn test_app_with_cfg(cfg: Config) -> Router {
        let cfg = Arc::new(cfg);
        let auth = Arc::new(AuthClient::dummy());
        let store = Storage::new(cfg.clone(), auth.clone()).await.unwrap();
        let proc = Arc::new(Processor::new(cfg.clone(), store.clone(), auth.clone()));
        let state = Arc::new(AppState {
            cfg: cfg.clone(),
            auth,
            store,
            crypter: Arc::new(Crypter::new(&cfg).unwrap()),
            proc,
            limiter: Limiter::new(10.0, 20),
            auth_limiter: Limiter::new(2.0, 5),
            access: crate::access::AccessLogger::new(cfg.access_log_file(), 1024 * 1024),
        });
        build_router(state)
    }

    async fn body_json(resp: Response) -> serde_json::Value {
        let bytes = axum::body::to_bytes(resp.into_body(), 1024 * 1024)
            .await
            .unwrap();
        serde_json::from_slice(&bytes).unwrap()
    }

    #[tokio::test]
    async fn tracks_access_events_with_forwarded_ip_and_path_redaction() {
        let peer: std::net::SocketAddr = "172.18.0.5:44444".parse().unwrap();
        // Construct a separate app with a known access log path so the
        // aggregated report can be inspected directly.
        let mut known_cfg = Config::load();
        let unique = format!(
            "atlas-router-access-test-{}-{}",
            std::process::id(),
            Utc::now().timestamp_nanos_opt().unwrap_or(0)
        );
        let base = std::env::temp_dir().join(unique);
        let log_path = base.join("access.jsonl");
        known_cfg.data_path = base.join("data").to_string_lossy().into_owned();
        known_cfg.tmp_path = base.join("tmp").to_string_lossy().into_owned();
        known_cfg.access_log_path = log_path.to_string_lossy().into_owned();
        known_cfg.disable_rate_limit = true;
        known_cfg.disable_browser_block = false;
        let known = test_app_with_cfg(known_cfg).await;
        let mut req = Request::builder()
            .uri("/shares/0123456789abcdef0123456789abcdef?secret=1")
            .header(header::USER_AGENT, "Mozilla/5.0 Chrome/120.0")
            .header("X-Forwarded-For", "1.2.3.4, 203.0.113.9")
            .body(Body::empty())
            .unwrap();
        req.extensions_mut()
            .insert(axum::extract::ConnectInfo(peer));
        let _ = known.clone().oneshot(req).await.unwrap();
        let mut req = Request::builder()
            .uri("/does-not-exist?token=abc")
            .header(header::USER_AGENT, "curl/8.0")
            .header("X-Forwarded-For", "1.2.3.4, 203.0.113.9")
            .body(Body::empty())
            .unwrap();
        req.extensions_mut()
            .insert(axum::extract::ConnectInfo(peer));
        let _ = known.clone().oneshot(req).await.unwrap();

        let mut report = crate::access::build_report(&log_path, 100).await;
        for _ in 0..50 {
            if report.total_requests == 2 {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
            report = crate::access::build_report(&log_path, 100).await;
        }
        assert_eq!(report.total_requests, 2);
        assert_eq!(report.unique_ips, 1);
        assert_eq!(report.ips[0].ip, "203.0.113.9");
        let paths: Vec<&str> = report.recent.iter().map(|e| e.path.as_str()).collect();
        assert!(paths.contains(&"/shares/{redacted}"));
        assert!(paths.contains(&"/does-not-exist"));
        assert!(!paths
            .iter()
            .any(|p| p.contains("0123456789abcdef") || p.contains("token=abc")));
        let _ = tokio::fs::remove_dir_all(&base).await;
    }

    #[tokio::test]
    async fn blocks_browser_user_agents() {
        let app = test_app().await;
        let req = Request::builder()
            .uri("/folders")
            .header(header::USER_AGENT, "Mozilla/5.0 Chrome/120.0")
            .body(Body::empty())
            .unwrap();
        let res = app.oneshot(req).await.unwrap();
        assert_eq!(res.status(), StatusCode::FORBIDDEN);
        let j = body_json(res).await;
        assert_eq!(j["error_code"], "BROWSER_ACCESS_DENIED");
    }

    #[tokio::test]
    async fn protected_route_requires_auth_with_security_headers_and_i18n() {
        let app = test_app().await;
        let req = Request::builder()
            .uri("/folders")
            .header(header::USER_AGENT, "curl/8.0")
            .header(header::ACCEPT_LANGUAGE, "el")
            .body(Body::empty())
            .unwrap();
        let res = app.oneshot(req).await.unwrap();
        assert_eq!(res.status(), StatusCode::UNAUTHORIZED);
        assert_eq!(res.headers()["x-content-type-options"], "nosniff");
        assert_eq!(res.headers()["x-frame-options"], "DENY");
        assert_eq!(
            res.headers()["strict-transport-security"],
            "max-age=63072000; includeSubDomains"
        );
        let j = body_json(res).await;
        assert_eq!(j["error_code"], "UNAUTHORIZED");
        assert_eq!(j["message"], "απαιτείται αυθεντικοποίηση");
    }

    #[tokio::test]
    async fn public_share_route_does_not_require_auth() {
        let app = test_app().await;
        let req = Request::builder()
            .uri("/shares/doesnotexist")
            .header(header::USER_AGENT, "curl/8.0")
            .body(Body::empty())
            .unwrap();
        let res = app.oneshot(req).await.unwrap();
        assert_eq!(res.status(), StatusCode::NOT_FOUND);
        let j = body_json(res).await;
        assert_eq!(j["error_code"], "SHARE_NOT_FOUND");
    }

    #[tokio::test]
    async fn invalid_register_json_returns_invalid_request() {
        let app = test_app().await;
        let req = Request::builder()
            .method("POST")
            .uri("/auth/register")
            .header(header::USER_AGENT, "curl/8.0")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from("not-json"))
            .unwrap();
        let res = app.oneshot(req).await.unwrap();
        assert_eq!(res.status(), StatusCode::BAD_REQUEST);
        let j = body_json(res).await;
        assert_eq!(j["error_code"], "INVALID_REQUEST");
    }

    #[tokio::test]
    async fn oversized_body_matches_go_behavior() {
        let app = test_app().await;
        let big = vec![b'a'; 2048];

        // Public route reads the body and reports INVALID_REQUEST.
        let req = Request::builder()
            .method("POST")
            .uri("/auth/register")
            .header(header::USER_AGENT, "curl/8.0")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(big.clone()))
            .unwrap();
        let res = app.clone().oneshot(req).await.unwrap();
        assert_eq!(res.status(), StatusCode::BAD_REQUEST);
        let j = body_json(res).await;
        assert_eq!(j["error_code"], "INVALID_REQUEST");

        // Protected route authenticates before reading the body, so missing
        // credentials still yield UNAUTHORIZED (Go's lazy MaxBytesReader).
        let req = Request::builder()
            .method("POST")
            .uri("/upload/init")
            .header(header::USER_AGENT, "curl/8.0")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(big.clone()))
            .unwrap();
        let res = app.clone().oneshot(req).await.unwrap();
        assert_eq!(res.status(), StatusCode::UNAUTHORIZED);
        let j = body_json(res).await;
        assert_eq!(j["error_code"], "UNAUTHORIZED");

        // Admin routes check the admin token before reading the body too.
        let req = Request::builder()
            .method("PUT")
            .uri("/admin/users/someone/quota")
            .header(header::USER_AGENT, "curl/8.0")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(big))
            .unwrap();
        let res = app.oneshot(req).await.unwrap();
        assert_eq!(res.status(), StatusCode::UNAUTHORIZED);
        let j = body_json(res).await;
        assert_eq!(j["error_code"], "UNAUTHORIZED");
    }

    #[tokio::test]
    async fn routes_are_registered_and_protected() {
        let app = test_app().await;
        for (method, uri, expected_code) in [
            ("DELETE", "/shares/abc", "UNAUTHORIZED"),
            ("GET", "/folders/shared", "UNAUTHORIZED"),
            ("POST", "/admin/cleanup", "UNAUTHORIZED"),
            ("GET", "/admin/stats", "UNAUTHORIZED"),
            ("GET", "/admin/access", "UNAUTHORIZED"),
            ("GET", "/auth/me", "UNAUTHORIZED"),
            ("PUT", "/auth/password", "UNAUTHORIZED"),
            ("GET", "/vault", "UNAUTHORIZED"),
            ("POST", "/vault", "UNAUTHORIZED"),
            ("PUT", "/vault", "UNAUTHORIZED"),
            ("GET", "/vault/keys", "UNAUTHORIZED"),
            ("PUT", "/vault/keys/qp97evujauyrpvy", "UNAUTHORIZED"),
            ("DELETE", "/vault/keys/qp97evujauyrpvy", "UNAUTHORIZED"),
        ] {
            let req = Request::builder()
                .method(method)
                .uri(uri)
                .header(header::USER_AGENT, "curl/8.0")
                .body(Body::empty())
                .unwrap();
            let res = app.clone().oneshot(req).await.unwrap();
            assert_eq!(res.status(), StatusCode::UNAUTHORIZED, "{} {}", method, uri);
            let j = body_json(res).await;
            assert_eq!(j["error_code"], expected_code, "{} {}", method, uri);
        }
    }
    #[tokio::test]
    async fn registration_can_be_disabled() {
        let app = test_app_with(|cfg| cfg.allow_registration = false).await;
        let req = Request::builder()
            .method("POST")
            .uri("/auth/register")
            .header(header::USER_AGENT, "curl/8.0")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(
                r#"{"email":"test@example.com","password":"secret123"}"#,
            ))
            .unwrap();
        let res = app.oneshot(req).await.unwrap();
        assert_eq!(res.status(), StatusCode::FORBIDDEN);
        let j = body_json(res).await;
        assert_eq!(j["error_code"], "REGISTRATION_DISABLED");
    }
}
