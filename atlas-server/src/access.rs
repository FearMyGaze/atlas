//! Durable access tracking for every IP that reaches the server.
//!
//! Events are appended as JSON lines to a log file under the data directory
//! (or `ACCESS_LOG_PATH`). The log rotates at a configurable size so inbound
//! traffic cannot fill the disk. An admin-only summary endpoint aggregates the
//! current and previous rotated logs into per-IP statistics.

use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::sync::mpsc;

const RECENT_DEFAULT_LIMIT: usize = 100;
const RECENT_MAX_LIMIT: usize = 1000;
const MAX_PATH_LEN: usize = 512;
const MAX_UA_LEN: usize = 256;
const EVENT_CHANNEL_CAPACITY: usize = 4096;

/// One observed HTTP request. Never includes headers such as Authorization,
/// request bodies, query strings, or share tokens.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AccessEvent {
    pub timestamp: String,
    pub ip: String,
    pub method: String,
    pub path: String,
    pub status: u16,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub user_agent: String,
}

/// Per-IP aggregate returned by the admin access summary endpoint.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AccessIpSummary {
    pub ip: String,
    pub requests: u64,
    pub first_seen: String,
    pub last_seen: String,
    pub last_method: String,
    pub last_path: String,
    pub last_status: u16,
    pub last_user_agent: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AccessReport {
    pub total_requests: u64,
    pub unique_ips: usize,
    pub ips: Vec<AccessIpSummary>,
    pub recent: Vec<AccessEvent>,
}

/// Redacts path segments that may contain secret credentials. Share tokens are
/// bearer credentials for public links, so they must not be persisted in logs.
pub fn redact_path(path: &str) -> String {
    let path = path.split('?').next().unwrap_or(path);
    let redacted = if let Some(rest) = path.strip_prefix("/shares/") {
        let trailing = rest.split('/').skip(1).collect::<Vec<_>>();
        let base = "/shares/{redacted}";
        if trailing.is_empty() {
            base.to_string()
        } else {
            format!("{}/{}", base, trailing.join("/"))
        }
    } else {
        path.to_string()
    };
    redacted.chars().take(MAX_PATH_LEN).collect()
}

pub fn truncate_user_agent(ua: &str) -> String {
    ua.chars().take(MAX_UA_LEN).collect()
}

/// Handle used by request middleware to enqueue access events without blocking
/// the request path.
#[derive(Clone)]
pub struct AccessLogger {
    tx: mpsc::Sender<AccessEvent>,
    path: PathBuf,
}

impl AccessLogger {
    pub fn new(path: PathBuf, max_bytes: u64) -> Self {
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let (tx, rx) = mpsc::channel(EVENT_CHANNEL_CAPACITY);
        let writer_path = path.clone();
        tokio::spawn(async move {
            writer_loop(rx, writer_path, max_bytes.max(1024)).await;
        });
        Self { tx, path }
    }

    pub fn log(&self, event: AccessEvent) {
        if let Err(err) = self.tx.try_send(event) {
            match err {
                mpsc::error::TrySendError::Full(_) => {
                    tracing::warn!("access log queue full; dropping event");
                }
                mpsc::error::TrySendError::Closed(_) => {
                    tracing::warn!("access log writer unavailable");
                }
            }
        }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }
}

async fn writer_loop(mut rx: mpsc::Receiver<AccessEvent>, path: PathBuf, max_bytes: u64) {
    let mut file: Option<tokio::fs::File> = None;
    let mut written: u64 = tokio::fs::metadata(&path)
        .await
        .map(|m| m.len())
        .unwrap_or(0);

    while let Some(event) = rx.recv().await {
        let mut line = match serde_json::to_vec(&event) {
            Ok(bytes) => bytes,
            Err(err) => {
                tracing::warn!(error = %err, "failed to encode access event");
                continue;
            }
        };
        line.push(b'\n');

        if written.saturating_add(line.len() as u64) > max_bytes {
            let rotated = rotated_path(&path);
            let _ = tokio::fs::rename(&path, &rotated).await;
            file = None;
            written = 0;
        }

        if file.is_none() {
            match tokio::fs::OpenOptions::new()
                .create(true)
                .append(true)
                .open(&path)
                .await
            {
                Ok(opened) => file = Some(opened),
                Err(err) => {
                    tracing::warn!(error = %err, path = %path.display(), "failed to open access log");
                    continue;
                }
            }
        }

        if let Some(handle) = file.as_mut() {
            if let Err(err) = handle.write_all(&line).await {
                tracing::warn!(error = %err, "failed to write access event");
                file = None;
                continue;
            }
            written = written.saturating_add(line.len() as u64);
        }
    }
}

fn rotated_path(path: &Path) -> PathBuf {
    let mut name = path
        .file_name()
        .map(|n| n.to_os_string())
        .unwrap_or_default();
    name.push(".1");
    path.with_file_name(name)
}

async fn read_events_from(path: &Path) -> Vec<AccessEvent> {
    let file = match tokio::fs::File::open(path).await {
        Ok(file) => file,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Vec::new(),
        Err(err) => {
            tracing::warn!(error = %err, path = %path.display(), "failed to read access log");
            return Vec::new();
        }
    };
    let mut lines = BufReader::new(file).lines();
    let mut events = Vec::new();
    while let Ok(Some(line)) = lines.next_line().await {
        if line.trim().is_empty() {
            continue;
        }
        if let Ok(event) = serde_json::from_str::<AccessEvent>(&line) {
            events.push(event);
        }
    }
    events
}

/// Builds an aggregated report from the previous rotated log (if any) and the
/// current log. `recent_limit` is clamped to a safe maximum.
pub async fn build_report(path: &Path, recent_limit: usize) -> AccessReport {
    let limit = recent_limit.clamp(1, RECENT_MAX_LIMIT);
    let mut events = read_events_from(&rotated_path(path)).await;
    events.extend(read_events_from(path).await);

    let mut summaries: HashMap<String, AccessIpSummary> = HashMap::new();
    let mut recent: VecDeque<AccessEvent> = VecDeque::with_capacity(limit);
    let total_requests = events.len() as u64;

    for event in events {
        if recent.len() == limit {
            recent.pop_front();
        }
        recent.push_back(event.clone());

        let ip = if event.ip.is_empty() {
            "unknown".to_string()
        } else {
            event.ip.clone()
        };
        match summaries.get_mut(&ip) {
            Some(summary) => {
                summary.requests = summary.requests.saturating_add(1);
                summary.last_seen = event.timestamp.clone();
                summary.last_method = event.method.clone();
                summary.last_path = event.path.clone();
                summary.last_status = event.status;
                summary.last_user_agent = event.user_agent.clone();
            }
            None => {
                summaries.insert(
                    ip.clone(),
                    AccessIpSummary {
                        ip,
                        requests: 1,
                        first_seen: event.timestamp.clone(),
                        last_seen: event.timestamp.clone(),
                        last_method: event.method.clone(),
                        last_path: event.path.clone(),
                        last_status: event.status,
                        last_user_agent: event.user_agent.clone(),
                    },
                );
            }
        }
    }

    let mut ips: Vec<AccessIpSummary> = summaries.into_values().collect();
    ips.sort_by(|a, b| b.last_seen.cmp(&a.last_seen).then(a.ip.cmp(&b.ip)));

    AccessReport {
        total_requests,
        unique_ips: ips.len(),
        ips,
        recent: recent.into_iter().collect(),
    }
}

/// Creates an access event from request metadata. Timestamp is generated here.
#[allow(clippy::too_many_arguments)]
pub fn make_event(
    ip: String,
    method: &str,
    path: &str,
    status: u16,
    user_agent: &str,
) -> AccessEvent {
    AccessEvent {
        timestamp: crate::time::now_greece_string(),
        ip: if ip.is_empty() {
            "unknown".to_string()
        } else {
            ip
        },
        method: method.chars().take(16).collect(),
        path: redact_path(path),
        status,
        user_agent: truncate_user_agent(user_agent),
    }
}

pub fn default_recent_limit() -> usize {
    RECENT_DEFAULT_LIMIT
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Utc;

    #[tokio::test]
    async fn aggregates_events_and_redacts_share_tokens() {
        let unique = format!(
            "atlas-access-test-{}-{}",
            std::process::id(),
            Utc::now().timestamp_nanos_opt().unwrap_or(0)
        );
        let base = std::env::temp_dir().join(unique);
        let path = base.join("access.jsonl");
        let logger = AccessLogger::new(path.clone(), 1024 * 1024);

        logger.log(make_event(
            "203.0.113.7".to_string(),
            "GET",
            "/shares/0123456789abcdef0123456789abcdef",
            200,
            "curl/8.0",
        ));
        logger.log(make_event(
            "203.0.113.7".to_string(),
            "GET",
            "/files/abc",
            401,
            "curl/8.0",
        ));
        logger.log(make_event(
            "198.51.100.2".to_string(),
            "POST",
            "/auth/login?foo=bar",
            401,
            "Mozilla/5.0",
        ));

        let mut report = AccessReport {
            total_requests: 0,
            unique_ips: 0,
            ips: Vec::new(),
            recent: Vec::new(),
        };
        for _ in 0..50 {
            report = build_report(&path, default_recent_limit()).await;
            if report.total_requests == 3 {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        }

        assert_eq!(report.total_requests, 3);
        assert_eq!(report.unique_ips, 2);
        let first = report
            .ips
            .iter()
            .find(|i| i.ip == "203.0.113.7")
            .expect("primary ip");
        assert_eq!(first.requests, 2);
        let all_paths: Vec<String> = report.recent.iter().map(|e| e.path.clone()).collect();
        assert!(all_paths.contains(&"/shares/{redacted}".to_string()));
        assert!(all_paths.contains(&"/auth/login".to_string()));
        assert!(!all_paths.iter().any(|p| p.contains("0123456789abcdef")));
        assert!(!all_paths.iter().any(|p| p.contains("foo=bar")));

        let _ = tokio::fs::remove_dir_all(&base).await;
    }

    #[test]
    fn redacts_share_paths_and_queries() {
        assert_eq!(
            redact_path("/shares/abcdef0123456789?x=1"),
            "/shares/{redacted}"
        );
        assert_eq!(
            redact_path("/shares/abcdef0123456789/extra"),
            "/shares/{redacted}/extra"
        );
        assert_eq!(redact_path("/files/abc?token=secret"), "/files/abc");
    }
}
