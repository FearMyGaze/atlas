use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::Response;
use serde::Deserialize;
use serde_json::json;
use std::sync::Arc;

use crate::extractors::{AuthUser, RequestBody};
use crate::http::{new_id, read_json, write_json_value};
use crate::i18n;
use crate::state::AppState;
use crate::types::{FileKey, PbTime, Vault};
use crate::validation::is_safe_id;

const KDF_ARGON2ID: &str = "argon2id";
const VAULT_SALT_BYTES: usize = 16;
const VAULT_KEY_BYTES: usize = 32;
const AEAD_NONCE_BYTES: usize = 24;
const AEAD_TAG_BYTES: usize = 16;
const WRAPPED_VAULT_KEY_BYTES: usize = VAULT_KEY_BYTES + AEAD_TAG_BYTES;
const MIN_KDF_MEMORY_KB: i64 = 8 * 1024;
const MAX_KDF_MEMORY_KB: i64 = 256 * 1024;
const MIN_KDF_ITERATIONS: i64 = 1;
const MAX_KDF_ITERATIONS: i64 = 10;
const MIN_KDF_PARALLELISM: i64 = 1;
const MAX_KDF_PARALLELISM: i64 = 16;
const MAX_WRAPPED_FILE_SECRET_BYTES: usize = 512;

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
struct VaultRequest {
    kdf: String,
    kdf_salt: String,
    kdf_memory_kb: i64,
    kdf_iterations: i64,
    kdf_parallelism: i64,
    wrapped_vault_key: String,
    wrap_nonce: String,
    recovery_wrapped_key: String,
    recovery_nonce: String,
}

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
struct FileKeyRequest {
    key_type: String,
    wrapped_key: String,
    nonce: String,
}

fn is_hex_of_len(value: &str, bytes: usize) -> bool {
    value.len() == bytes * 2 && value.bytes().all(|b| b.is_ascii_hexdigit())
}

fn is_hex_in_byte_range(value: &str, min_bytes: usize, max_bytes: usize) -> bool {
    value.len().is_multiple_of(2)
        && value.len() / 2 >= min_bytes
        && value.len() / 2 <= max_bytes
        && value.bytes().all(|b| b.is_ascii_hexdigit())
}

fn validate_vault_request(req: &VaultRequest) -> bool {
    if req.kdf != KDF_ARGON2ID {
        return false;
    }
    if !is_hex_of_len(&req.kdf_salt, VAULT_SALT_BYTES) {
        return false;
    }
    if !(MIN_KDF_MEMORY_KB..=MAX_KDF_MEMORY_KB).contains(&req.kdf_memory_kb)
        || !(MIN_KDF_ITERATIONS..=MAX_KDF_ITERATIONS).contains(&req.kdf_iterations)
        || !(MIN_KDF_PARALLELISM..=MAX_KDF_PARALLELISM).contains(&req.kdf_parallelism)
    {
        return false;
    }
    if !is_hex_of_len(&req.wrapped_vault_key, WRAPPED_VAULT_KEY_BYTES)
        || !is_hex_of_len(&req.wrap_nonce, AEAD_NONCE_BYTES)
    {
        return false;
    }
    let has_recovery_wrapped = !req.recovery_wrapped_key.is_empty();
    let has_recovery_nonce = !req.recovery_nonce.is_empty();
    if has_recovery_wrapped != has_recovery_nonce {
        return false;
    }
    if has_recovery_wrapped
        && (!is_hex_of_len(&req.recovery_wrapped_key, WRAPPED_VAULT_KEY_BYTES)
            || !is_hex_of_len(&req.recovery_nonce, AEAD_NONCE_BYTES))
    {
        return false;
    }
    true
}

fn validate_file_key_request(file_id: &str, req: &FileKeyRequest) -> bool {
    if !is_safe_id(file_id) {
        return false;
    }
    if req.key_type != "passphrase" && req.key_type != "aead_key" {
        return false;
    }
    let min_wrapped = AEAD_TAG_BYTES + 1;
    if !is_hex_in_byte_range(&req.wrapped_key, min_wrapped, MAX_WRAPPED_FILE_SECRET_BYTES) {
        return false;
    }
    is_hex_of_len(&req.nonce, AEAD_NONCE_BYTES)
}

fn apply_vault_fields(vault: &mut Vault, req: VaultRequest) {
    vault.kdf = req.kdf;
    vault.kdf_salt = req.kdf_salt;
    vault.kdf_memory_kb = req.kdf_memory_kb;
    vault.kdf_iterations = req.kdf_iterations;
    vault.kdf_parallelism = req.kdf_parallelism;
    vault.wrapped_vault_key = req.wrapped_vault_key;
    vault.wrap_nonce = req.wrap_nonce;
    vault.recovery_wrapped_key = req.recovery_wrapped_key;
    vault.recovery_nonce = req.recovery_nonce;
}

pub async fn get_vault(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    match state.auth.get_vault(&user_id).await {
        Ok(Some(vault)) => write_json_value(StatusCode::OK, json!(vault)),
        Ok(None) => i18n::write_error(&headers, StatusCode::NOT_FOUND, "VAULT_NOT_FOUND"),
        Err(err) => {
            tracing::error!(error = %err, "failed to get vault");
            i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    }
}

pub async fn create_vault(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    let req: VaultRequest = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if !validate_vault_request(&req) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    match state.auth.get_vault(&user_id).await {
        Ok(Some(_)) => return i18n::write_error(&headers, StatusCode::CONFLICT, "VAULT_EXISTS"),
        Ok(None) => {}
        Err(err) => {
            tracing::error!(error = %err, "failed to check existing vault");
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            );
        }
    }

    let now = PbTime::now();
    let mut vault = Vault {
        id: new_id(),
        user_id: user_id.clone(),
        kdf: String::new(),
        kdf_salt: String::new(),
        kdf_memory_kb: 0,
        kdf_iterations: 0,
        kdf_parallelism: 0,
        wrapped_vault_key: String::new(),
        wrap_nonce: String::new(),
        recovery_wrapped_key: String::new(),
        recovery_nonce: String::new(),
        created_at: now.clone(),
        updated_at: now,
    };
    apply_vault_fields(&mut vault, req);
    if let Err(err) = state.auth.create_vault(&vault).await {
        tracing::error!(error = %err, "failed to create vault");
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::CREATED, json!(vault))
}

pub async fn update_vault(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    body: RequestBody,
) -> Response {
    let req: VaultRequest = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if !validate_vault_request(&req) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    let existing = match state.auth.get_vault(&user_id).await {
        Ok(Some(vault)) => vault,
        Ok(None) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "VAULT_NOT_FOUND"),
        Err(err) => {
            tracing::error!(error = %err, "failed to get vault for update");
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            );
        }
    };

    let mut vault = existing;
    apply_vault_fields(&mut vault, req);
    vault.updated_at = PbTime::now();
    if let Err(err) = state.auth.update_vault(&vault).await {
        tracing::error!(error = %err, "failed to update vault");
        return i18n::write_error(
            &headers,
            StatusCode::INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
        );
    }
    write_json_value(StatusCode::OK, json!(vault))
}

pub async fn list_file_keys(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
) -> Response {
    match state.auth.list_file_keys(&user_id).await {
        Ok(keys) if keys.is_empty() => {
            i18n::write_error(&headers, StatusCode::NOT_FOUND, "NO_FILE_KEYS")
        }
        Ok(keys) => write_json_value(StatusCode::OK, json!(keys)),
        Err(err) => {
            tracing::error!(error = %err, "failed to list file keys");
            i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    }
}

pub async fn put_file_key(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(file_id): Path<String>,
    body: RequestBody,
) -> Response {
    let req: FileKeyRequest = match read_json(&body) {
        Some(req) => req,
        None => return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST"),
    };
    if !validate_file_key_request(&file_id, &req) {
        return i18n::write_error(&headers, StatusCode::BAD_REQUEST, "INVALID_REQUEST");
    }
    match state.auth.get_file(&user_id, &file_id).await {
        Ok(Some(_)) => {}
        Ok(None) => return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_NOT_FOUND"),
        Err(err) => {
            tracing::error!(error = %err, "failed to check file for key");
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            );
        }
    }

    let existing = match state.auth.get_file_key(&user_id, &file_id).await {
        Ok(existing) => existing,
        Err(err) => {
            tracing::error!(error = %err, "failed to check existing file key");
            return i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            );
        }
    };
    let now = PbTime::now();
    let (key, status) = match existing {
        Some(existing) => {
            let key = FileKey {
                id: existing.id,
                user_id: user_id.clone(),
                file_id: file_id.clone(),
                key_type: req.key_type,
                wrapped_key: req.wrapped_key,
                nonce: req.nonce,
                created_at: existing.created_at,
                updated_at: now,
            };
            if let Err(err) = state.auth.update_file_key(&key).await {
                tracing::error!(error = %err, "failed to update file key");
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                );
            }
            (key, StatusCode::OK)
        }
        None => {
            let key = FileKey {
                id: new_id(),
                user_id: user_id.clone(),
                file_id: file_id.clone(),
                key_type: req.key_type,
                wrapped_key: req.wrapped_key,
                nonce: req.nonce,
                created_at: now.clone(),
                updated_at: now,
            };
            if let Err(err) = state.auth.create_file_key(&key).await {
                tracing::error!(error = %err, "failed to create file key");
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                );
            }
            (key, StatusCode::CREATED)
        }
    };
    write_json_value(status, json!(key))
}

pub async fn delete_file_key(
    State(state): State<Arc<AppState>>,
    AuthUser(user_id): AuthUser,
    headers: HeaderMap,
    Path(file_id): Path<String>,
) -> Response {
    if !is_safe_id(&file_id) {
        return i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_KEY_NOT_FOUND");
    }
    match state.auth.get_file_key(&user_id, &file_id).await {
        Ok(Some(key)) => {
            if let Err(err) = state.auth.delete_file_key_record(&key.id).await {
                tracing::error!(error = %err, "failed to delete file key");
                return i18n::write_error(
                    &headers,
                    StatusCode::INTERNAL_SERVER_ERROR,
                    "INTERNAL_ERROR",
                );
            }
            write_json_value(StatusCode::OK, json!({"status": "deleted"}))
        }
        Ok(None) => i18n::write_error(&headers, StatusCode::NOT_FOUND, "FILE_KEY_NOT_FOUND"),
        Err(err) => {
            tracing::error!(error = %err, "failed to get file key for delete");
            i18n::write_error(
                &headers,
                StatusCode::INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
            )
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn hex_len(bytes: usize) -> String {
        "ab".repeat(bytes)
    }

    fn valid_vault_request() -> VaultRequest {
        VaultRequest {
            kdf: "argon2id".to_string(),
            kdf_salt: hex_len(VAULT_SALT_BYTES),
            kdf_memory_kb: 32768,
            kdf_iterations: 2,
            kdf_parallelism: 4,
            wrapped_vault_key: hex_len(WRAPPED_VAULT_KEY_BYTES),
            wrap_nonce: hex_len(AEAD_NONCE_BYTES),
            recovery_wrapped_key: String::new(),
            recovery_nonce: String::new(),
        }
    }

    #[test]
    fn vault_request_accepts_valid_payload_without_recovery() {
        assert!(validate_vault_request(&valid_vault_request()));
    }

    #[test]
    fn vault_request_accepts_valid_recovery_payload() {
        let mut req = valid_vault_request();
        req.recovery_wrapped_key = hex_len(WRAPPED_VAULT_KEY_BYTES);
        req.recovery_nonce = hex_len(AEAD_NONCE_BYTES);
        assert!(validate_vault_request(&req));
    }

    #[test]
    fn vault_request_rejects_invalid_kdf_and_hex_fields() {
        let mut req = valid_vault_request();
        req.kdf = "scrypt".to_string();
        assert!(!validate_vault_request(&req));

        let mut req = valid_vault_request();
        req.kdf_salt = hex_len(VAULT_SALT_BYTES - 1);
        assert!(!validate_vault_request(&req));

        let mut req = valid_vault_request();
        req.wrapped_vault_key = "zz".repeat(WRAPPED_VAULT_KEY_BYTES);
        assert!(!validate_vault_request(&req));

        let mut req = valid_vault_request();
        req.wrap_nonce = hex_len(AEAD_NONCE_BYTES + 1);
        assert!(!validate_vault_request(&req));

        let mut req = valid_vault_request();
        req.recovery_wrapped_key = hex_len(WRAPPED_VAULT_KEY_BYTES);
        assert!(!validate_vault_request(&req));
        req.recovery_wrapped_key.clear();
        req.recovery_nonce = hex_len(AEAD_NONCE_BYTES);
        assert!(!validate_vault_request(&req));
    }

    #[test]
    fn vault_request_rejects_out_of_range_kdf_parameters() {
        for (memory, iterations, parallelism) in [
            (0, 2, 4),
            (MIN_KDF_MEMORY_KB - 1, 2, 4),
            (MAX_KDF_MEMORY_KB + 1, 2, 4),
            (32768, 0, 4),
            (32768, MAX_KDF_ITERATIONS + 1, 4),
            (32768, 2, 0),
            (32768, 2, MAX_KDF_PARALLELISM + 1),
        ] {
            let mut req = valid_vault_request();
            req.kdf_memory_kb = memory;
            req.kdf_iterations = iterations;
            req.kdf_parallelism = parallelism;
            assert!(
                !validate_vault_request(&req),
                "expected rejection for memory={memory} iterations={iterations} parallelism={parallelism}"
            );
        }
    }

    #[test]
    fn file_key_request_validation_enforces_type_and_lengths() {
        let req = FileKeyRequest {
            key_type: "passphrase".to_string(),
            wrapped_key: hex_len(48),
            nonce: hex_len(AEAD_NONCE_BYTES),
        };
        assert!(validate_file_key_request("qp97evujauyrpvy", &req));

        let mut bad_type = FileKeyRequest {
            key_type: "raw".to_string(),
            ..FileKeyRequest {
                key_type: "passphrase".to_string(),
                wrapped_key: hex_len(48),
                nonce: hex_len(AEAD_NONCE_BYTES),
            }
        };
        bad_type.wrapped_key = hex_len(48);
        assert!(!validate_file_key_request("qp97evujauyrpvy", &bad_type));

        let too_short = FileKeyRequest {
            key_type: "passphrase".to_string(),
            wrapped_key: hex_len(AEAD_TAG_BYTES),
            nonce: hex_len(AEAD_NONCE_BYTES),
        };
        assert!(!validate_file_key_request("qp97evujauyrpvy", &too_short));

        let bad_file = FileKeyRequest {
            key_type: "passphrase".to_string(),
            wrapped_key: hex_len(48),
            nonce: hex_len(AEAD_NONCE_BYTES),
        };
        assert!(!validate_file_key_request("../escape", &bad_file));

        let bad_nonce = FileKeyRequest {
            key_type: "passphrase".to_string(),
            wrapped_key: hex_len(48),
            nonce: hex_len(AEAD_NONCE_BYTES - 1),
        };
        assert!(!validate_file_key_request("qp97evujauyrpvy", &bad_nonce));
    }
}
