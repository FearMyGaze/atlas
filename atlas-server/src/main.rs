use anyhow::Result;
use std::net::SocketAddr;
use std::sync::Arc;
use tracing::Level;
use tracing_subscriber::fmt::format::Writer;
use tracing_subscriber::fmt::time::FormatTime;

use atlas::access::AccessLogger;
use atlas::auth::AuthClient;
use atlas::config::Config;
use atlas::crypto::Crypter;
use atlas::processor::Processor;
use atlas::ratelimit::Limiter;
use atlas::routes;
use atlas::state::AppState;
use atlas::storage::Storage;

struct GreeceTimer;

impl FormatTime for GreeceTimer {
    fn format_time(&self, w: &mut Writer<'_>) -> std::fmt::Result {
        write!(w, "{}", atlas::time::now_greece_string())
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .json()
        .with_timer(GreeceTimer)
        .with_max_level(Level::INFO)
        .init();

    let cfg = Arc::new(Config::load());
    cfg.validate()?;

    let crypter = Arc::new(Crypter::new(&cfg)?);
    let auth = Arc::new(AuthClient::new(&cfg).await?);
    let store = Storage::new(cfg.clone(), auth.clone()).await?;
    let proc = Arc::new(Processor::new(cfg.clone(), store.clone(), auth.clone()));
    let limiter = Limiter::new(cfg.rate_limit_rps, cfg.rate_limit_burst);
    let auth_limiter = Limiter::new(cfg.auth_rate_limit_rps, cfg.auth_rate_limit_burst);
    let access = AccessLogger::new(cfg.access_log_file(), cfg.access_log_max_bytes);
    if cfg.require_approved_sessions {
        tracing::info!("database session approval enforcement enabled");
    }
    if cfg.auto_approve_sessions {
        tracing::warn!(
            "AUTO_APPROVE_SESSIONS=true: new sessions are approved automatically (testing only)"
        );
    }
    if !cfg.allow_registration {
        tracing::info!("public registration disabled");
    }

    let state = Arc::new(AppState {
        cfg: cfg.clone(),
        auth,
        store: store.clone(),
        crypter,
        proc: proc.clone(),
        limiter,
        auth_limiter,
        access,
    });

    // Periodically remove expired/stale temporary upload directories.
    let cleanup_store = store;
    tokio::spawn(async move {
        loop {
            if let Err(err) = cleanup_store.cleanup_all_stale_uploads().await {
                tracing::warn!(error = %err, "stale upload cleanup failed");
            }
            if let Err(err) = cleanup_store.cleanup_stale_tmp().await {
                tracing::warn!(error = %err, "stale temp cleanup failed");
            }
            tokio::time::sleep(std::time::Duration::from_secs(60 * 60)).await;
        }
    });

    let router = routes::build_router(state.clone());
    let addr: SocketAddr = format!("0.0.0.0:{}", cfg.port).parse()?;
    let listener = tokio::net::TcpListener::bind(addr).await?;

    let worker_proc = proc.clone();
    let integrity_interval = cfg.integrity_cron_interval;
    tokio::spawn(async move {
        worker_proc.start_worker(integrity_interval).await;
    });

    tracing::info!(port = %cfg.port, "server starting");

    axum::serve(
        listener,
        router.into_make_service_with_connect_info::<SocketAddr>(),
    )
    .with_graceful_shutdown(shutdown_signal())
    .await?;

    Ok(())
}

async fn shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        if let Ok(mut sig) =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        {
            sig.recv().await;
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => {},
        _ = terminate => {},
    }

    tracing::info!("shutting down server");
}
