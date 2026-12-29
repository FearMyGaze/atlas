use std::env;
use std::path::PathBuf;
use std::time::Duration;

use anyhow::{bail, Result};

/// Application configuration loaded from environment variables.
#[derive(Debug, Clone)]
pub struct Config {
    pub port: String,
    pub pocketbase_url: String,
    pub pocketbase_admin_email: String,
    pub pocketbase_admin_password: String,
    pub data_path: String,
    pub tmp_path: String,
    pub max_chunk_size: i64,
    pub default_quota: i64,
    pub soft_delete_days: i64,
    pub hard_delete_days: i64,
    pub argon2_memory: u32,
    pub argon2_time: u32,
    pub argon2_threads: u32,
    pub yt_cookies_file: String,
    pub yt_extractor_args: String,
    pub integrity_cron_interval: Duration,
    pub download_timeout: Duration,
    pub max_download_size: i64,
    pub disable_encryption: bool,
    pub require_approved_sessions: bool,
    pub auto_approve_sessions: bool,
    pub allow_registration: bool,
    pub disable_rate_limit: bool,
    pub disable_browser_block: bool,
    pub pocketbase_tls_insecure_skip_verify: bool,
    pub rate_limit_rps: f64,
    pub rate_limit_burst: i64,
    pub auth_rate_limit_rps: f64,
    pub auth_rate_limit_burst: i64,
    pub max_body_size: i64,
    pub access_log_path: String,
    pub access_log_max_bytes: u64,
    #[allow(dead_code)]
    pub read_timeout: Duration,
    #[allow(dead_code)]
    pub write_timeout: Duration,
    #[allow(dead_code)]
    pub idle_timeout: Duration,
    #[allow(dead_code)]
    pub read_header_timeout: Duration,
}

impl Config {
    /// Reads configuration from environment variables, applying defaults where missing.
    pub fn load() -> Self {
        Self {
            port: get_env("PORT", "8080"),
            pocketbase_url: get_env("POCKETBASE_URL", "http://pocketbase:8090"),
            disable_encryption: get_env("DISABLE_ENCRYPTION", "") == "true",
            require_approved_sessions: get_env("REQUIRE_APPROVED_SESSIONS", "") == "true",
            auto_approve_sessions: get_env("AUTO_APPROVE_SESSIONS", "") == "true",
            allow_registration: get_env("ALLOW_REGISTRATION", "true") != "false",
            disable_rate_limit: get_env("DISABLE_RATE_LIMIT", "") == "true",
            disable_browser_block: get_env("DISABLE_BROWSER_BLOCK", "") == "true",
            pocketbase_tls_insecure_skip_verify: get_env("POCKETBASE_TLS_INSECURE_SKIP_VERIFY", "")
                == "true",
            pocketbase_admin_email: get_env("POCKETBASE_ADMIN_EMAIL", "admin@atlas.local"),
            pocketbase_admin_password: get_env("POCKETBASE_ADMIN_PASSWORD", "changeme123"),
            data_path: get_env("DATA_PATH", "/data"),
            tmp_path: get_env("TMP_PATH", "/data/tmp"),
            max_chunk_size: get_env_i64("MAX_CHUNK_SIZE", 10 * 1024 * 1024),
            default_quota: get_env_i64("DEFAULT_QUOTA", 50 * 1024 * 1024 * 1024),
            soft_delete_days: get_env_i64("SOFT_DELETE_DAYS", 90),
            hard_delete_days: get_env_i64("HARD_DELETE_DAYS", 90),
            argon2_memory: get_env_i64("ARGON2_MEMORY", 32768) as u32,
            argon2_time: get_env_i64("ARGON2_TIME", 2) as u32,
            argon2_threads: get_env_i64("ARGON2_THREADS", 4) as u32,
            yt_cookies_file: get_env("YT_COOKIES_FILE", ""),
            yt_extractor_args: get_env("YT_EXTRACTOR_ARGS", ""),
            integrity_cron_interval: Duration::from_secs(7 * 24 * 60 * 60),
            download_timeout: Duration::from_secs(
                get_env_i64("DOWNLOAD_TIMEOUT_SECONDS", 600).max(1) as u64,
            ),
            max_download_size: get_env_i64("MAX_DOWNLOAD_SIZE", 2 * 1024 * 1024 * 1024).max(1),
            rate_limit_rps: get_env_i64("RATE_LIMIT_RPS", 10) as f64,
            rate_limit_burst: get_env_i64("RATE_LIMIT_BURST", 20),
            auth_rate_limit_rps: get_env_i64("AUTH_RATE_LIMIT_RPS", 2) as f64,
            auth_rate_limit_burst: get_env_i64("AUTH_RATE_LIMIT_BURST", 5),
            max_body_size: get_env_i64("MAX_BODY_SIZE", 10 * 1024 * 1024),
            access_log_path: get_env("ACCESS_LOG_PATH", ""),
            access_log_max_bytes: get_env_i64("ACCESS_LOG_MAX_BYTES", 50 * 1024 * 1024).max(1)
                as u64,
            read_timeout: Duration::from_secs(get_env_i64("READ_TIMEOUT", 30).max(0) as u64),
            write_timeout: Duration::from_secs(get_env_i64("WRITE_TIMEOUT", 30).max(0) as u64),
            idle_timeout: Duration::from_secs(get_env_i64("IDLE_TIMEOUT", 120).max(0) as u64),
            read_header_timeout: Duration::from_secs(
                get_env_i64("READ_HEADER_TIMEOUT", 10).max(0) as u64
            ),
        }
    }

    /// Path to the durable JSONL access log. Defaults to a hidden system
    /// directory under DATA_PATH so it never collides with per-user folders.
    pub fn access_log_file(&self) -> PathBuf {
        if !self.access_log_path.trim().is_empty() {
            return PathBuf::from(self.access_log_path.trim());
        }
        PathBuf::from(&self.data_path)
            .join(".atlas")
            .join("access.jsonl")
    }

    /// Fails closed when remote-access/session-approval mode is combined with
    /// default credentials or disabled rate limiting.
    pub fn validate(&self) -> Result<()> {
        if self.require_approved_sessions {
            if is_weak_admin_password(&self.pocketbase_admin_password) {
                bail!(
                    "POCKETBASE_ADMIN_PASSWORD must be set to a strong non-default value when REQUIRE_APPROVED_SESSIONS=true"
                );
            }
            if self.pocketbase_admin_email.trim().is_empty() {
                bail!("POCKETBASE_ADMIN_EMAIL must not be empty");
            }
            if self.disable_rate_limit {
                bail!("DISABLE_RATE_LIMIT must not be true when REQUIRE_APPROVED_SESSIONS=true");
            }
            if self.auto_approve_sessions {
                bail!("AUTO_APPROVE_SESSIONS must not be true when REQUIRE_APPROVED_SESSIONS=true");
            }
            if self.disable_encryption {
                bail!("DISABLE_ENCRYPTION must not be true when REQUIRE_APPROVED_SESSIONS=true");
            }
        }
        Ok(())
    }
}

fn is_weak_admin_password(password: &str) -> bool {
    let trimmed = password.trim();
    trimmed.is_empty()
        || trimmed == "changeme123"
        || trimmed.len() < 12
        || trimmed.eq_ignore_ascii_case("password")
        || trimmed.eq_ignore_ascii_case("sh")
}

fn get_env(key: &str, fallback: &str) -> String {
    match env::var(key) {
        Ok(v) => v,
        Err(_) => fallback.to_string(),
    }
}

fn get_env_i64(key: &str, fallback: i64) -> i64 {
    match env::var(key) {
        Ok(v) => v.parse::<i64>().unwrap_or(fallback),
        Err(_) => fallback,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_weak_admin_passwords() {
        assert!(is_weak_admin_password(""));
        assert!(is_weak_admin_password("changeme123"));
        assert!(is_weak_admin_password("short"));
        assert!(is_weak_admin_password("password"));
        assert!(!is_weak_admin_password("a-strong-admin-password"));
    }

    fn remote_cfg() -> Config {
        let mut cfg = Config::load();
        cfg.require_approved_sessions = true;
        cfg.disable_rate_limit = false;
        cfg.pocketbase_admin_email = "admin@atlas.local".to_string();
        cfg.pocketbase_admin_password = "a-strong-admin-password".to_string();
        cfg
    }

    #[test]
    fn validates_remote_mode_requirements() {
        assert!(remote_cfg().validate().is_ok());

        let mut cfg = remote_cfg();
        cfg.auto_approve_sessions = true;
        assert!(cfg.validate().is_err());

        let mut cfg = remote_cfg();
        cfg.disable_encryption = true;
        assert!(cfg.validate().is_err());

        let mut cfg = remote_cfg();
        cfg.pocketbase_admin_password = "changeme123".to_string();
        assert!(cfg.validate().is_err());

        let mut cfg = remote_cfg();
        cfg.disable_rate_limit = true;
        assert!(cfg.validate().is_err());
    }
}
