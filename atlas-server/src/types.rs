use chrono::{DateTime, NaiveDateTime, TimeZone, Utc};
use serde::{Deserialize, Deserializer, Serialize, Serializer};
use std::fmt;

/// PbTime handles PocketBase's multiple datetime formats.
/// Serializes as RFC3339, or an empty string when unset (like Go's PBTime).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct PbTime(pub Option<DateTime<Utc>>);

impl PbTime {
    pub fn now() -> Self {
        Self(Some(Utc::now()))
    }

    pub fn is_zero(&self) -> bool {
        self.0.is_none()
    }

    pub fn time(&self) -> Option<DateTime<Utc>> {
        self.0
    }
}

impl Serialize for PbTime {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        match &self.0 {
            None => serializer.serialize_str(""),
            Some(dt) => serializer.serialize_str(
                &dt.with_timezone(&Utc)
                    .format("%Y-%m-%dT%H:%M:%SZ")
                    .to_string(),
            ),
        }
    }
}

impl<'de> Deserialize<'de> for PbTime {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> Result<Self, D::Error> {
        let value = Option::<serde_json::Value>::deserialize(deserializer)?;
        let Some(value) = value else {
            return Ok(PbTime(None));
        };
        match value {
            serde_json::Value::Null => Ok(PbTime(None)),
            serde_json::Value::String(s) => {
                if s.is_empty() {
                    return Ok(PbTime(None));
                }
                if let Ok(dt) = DateTime::parse_from_rfc3339(&s) {
                    return Ok(PbTime(Some(dt.with_timezone(&Utc))));
                }
                for fmt in ["%Y-%m-%d %H:%M:%S%.fZ", "%Y-%m-%d %H:%M:%SZ"] {
                    if let Ok(ndt) = NaiveDateTime::parse_from_str(&s, fmt) {
                        return Ok(PbTime(Some(Utc.from_utc_datetime(&ndt))));
                    }
                }
                Err(serde::de::Error::custom(format!(
                    "cannot parse time: {}",
                    s
                )))
            }
            _ => Err(serde::de::Error::custom(
                "cannot parse time: expected string",
            )),
        }
    }
}

/// File represents a stored file record in PocketBase.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct File {
    pub id: String,
    pub user_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub folder_id: Option<String>,
    pub size: i64,
    pub mime_type: String,
    pub file_type: String,
    pub status: String,
    pub chunk_count: i64,
    pub created_at: PbTime,
    pub accessed_at: PbTime,
    pub deleted_at: PbTime,
    pub encrypted_name: String,
    pub encrypted_hash: String,
    pub encrypted_meta: String,
    pub has_thumbnail: bool,
    pub salt: String,
}

/// Folder represents a user folder.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Folder {
    pub id: String,
    pub user_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub parent_id: Option<String>,
    pub name: String,
    pub created_at: PbTime,
}

/// Share represents a share link for a file or folder.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Share {
    pub id: String,
    pub user_id: String,
    pub resource_type: String,
    pub resource_id: String,
    pub permission: String,
    pub token: String,
    pub expires_at: PbTime,
    pub created_at: PbTime,
}

/// DownloadRequest records a user's URL download request and its outcome.
/// It never contains the file passphrase.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct DownloadRequest {
    pub id: String,
    pub user_id: String,
    pub url: String,
    pub format: String,
    pub status: String,
    pub error_code: String,
    pub error_message: String,
    pub file_id: String,
    pub file_name: String,
    pub salt: String,
    pub mime_type: String,
    pub file_type: String,
    pub size: i64,
    pub created_at: PbTime,
}

/// Notification stores a client-encrypted notification payload. The server
/// never receives the notification encryption key or plaintext content.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Notification {
    pub id: String,
    pub user_id: String,
    pub ciphertext: String,
    pub nonce: String,
    pub key_id: String,
    pub created_at: PbTime,
}

/// Vault stores a user's client-side encrypted key vault metadata.
/// The server only ever sees the Argon2id salt/KDF parameters and the
/// XChaCha20-Poly1305 wrapped vault key; it never receives the vault
/// passphrase, unwrapped vault key, or recovery key.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Vault {
    pub id: String,
    pub user_id: String,
    pub kdf: String,
    pub kdf_salt: String,
    pub kdf_memory_kb: i64,
    pub kdf_iterations: i64,
    pub kdf_parallelism: i64,
    pub wrapped_vault_key: String,
    pub wrap_nonce: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub recovery_wrapped_key: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub recovery_nonce: String,
    pub created_at: PbTime,
    pub updated_at: PbTime,
}

/// FileKey stores a per-file secret (passphrase or AEAD key) wrapped with the
/// user's vault key. The AEAD AAD binds the user id and file id; the server
/// cannot decrypt it.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct FileKey {
    pub id: String,
    pub user_id: String,
    pub file_id: String,
    pub key_type: String,
    pub wrapped_key: String,
    pub nonce: String,
    pub created_at: PbTime,
    pub updated_at: PbTime,
}

/// Quota represents a user's storage quota and current usage.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Quota {
    pub id: String,
    pub user_id: String,
    pub quota_bytes: i64,
    pub usage_bytes: i64,
}

/// User represents basic user info returned to clients.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
#[allow(dead_code)]
pub struct User {
    pub id: String,
    pub email: String,
    pub tier: String,
}

/// Session represents an active user session.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Session {
    pub id: String,
    pub user_id: String,
    pub device_name: String,
    /// SHA-256 hash of the JWT bound to this session. Never serialized in
    /// API responses; used to prevent pairing a token with another session.
    #[serde(skip_serializing)]
    pub token_hash: String,
    pub ip: String,
    pub user_agent: String,
    pub approved: bool,
    #[serde(alias = "created")]
    pub created_at: String,
}

/// ProcessingJob represents a background processing task (thumbnails, segments).
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct ProcessingJob {
    pub id: String,
    pub user_id: String,
    pub file_id: String,
    pub job_type: String,
    pub status: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub error_log: String,
    pub created_at: PbTime,
}

/// APIError is the standard error response sent to clients.
/// It can also be carried through internal `anyhow` errors for API-level failures.
#[derive(Debug, Clone)]
pub struct ApiError {
    pub code: u16,
    pub err_code: String,
    pub message: String,
}

impl ApiError {
    pub fn new(code: u16, err_code: &str, message: &str) -> Self {
        Self {
            code,
            err_code: err_code.to_string(),
            message: message.to_string(),
        }
    }
}

impl fmt::Display for ApiError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}: {}", self.err_code, self.message)
    }
}

impl std::error::Error for ApiError {}

/// Permission grants a user access to a resource (folder or file).
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(default)]
pub struct Permission {
    pub id: String,
    pub resource_type: String,
    pub resource_id: String,
    pub user_id: String,
    pub granted_by: String,
    pub permission: String,
    pub created_at: PbTime,
}

/// UploadSession tracks an in-progress chunked upload.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UploadSession {
    pub id: String,
    pub user_id: String,
    pub total_size: i64,
    pub chunk_count: i64,
    pub mime_type: String,
    pub file_name: String,
    pub encrypted_name: String,
    pub encrypted_hash: String,
    pub encrypted_meta: String,
    #[serde(default)]
    pub folder_id: Option<String>,
    pub created_at: DateTime<Utc>,
    pub expires_at: DateTime<Utc>,
}
