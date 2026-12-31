use anyhow::{anyhow, bail, Context, Result};
use chrono::Utc;
use reqwest::{Client, Method};
use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::time::Duration;

use crate::config::Config;
use crate::types::{
    DownloadRequest, File, FileKey, Folder, Notification, Permission, ProcessingJob, Quota,
    Session, Share, Vault,
};
use crate::validation::{is_safe_id, is_valid_share_token};

#[derive(Debug, Clone, Deserialize, Default)]
#[serde(default)]
struct PbRecord {
    id: String,
    email: String,
    tier: String,
}

#[derive(Debug, Clone, Deserialize, Default)]
#[serde(default)]
struct PbAuthResponse {
    token: String,
    record: PbRecord,
}

#[derive(Debug, Deserialize)]
#[serde(bound(deserialize = "T: Deserialize<'de>"))]
struct ItemsResponse<T> {
    #[serde(default)]
    items: Vec<T>,
}

/// Client wraps PocketBase admin API calls for auth, CRUD, and session management.
pub struct AuthClient {
    base_url: String,
    admin_token: String,
    http_client: Client,
}

#[cfg(test)]
impl AuthClient {
    pub fn dummy() -> Self {
        Self {
            base_url: "http://127.0.0.1:1".to_string(),
            admin_token: String::new(),
            http_client: Client::new(),
        }
    }
}

impl AuthClient {
    /// Creates an authenticated PocketBase admin client.
    /// Attempts admin login and falls back to first-admin creation if needed.
    pub async fn new(cfg: &Config) -> Result<Self> {
        let http_client = Client::builder()
            .timeout(Duration::from_secs(30))
            .danger_accept_invalid_certs(cfg.pocketbase_tls_insecure_skip_verify)
            .build()?;

        let mut client = Self {
            base_url: cfg.pocketbase_url.clone(),
            admin_token: String::new(),
            http_client,
        };

        let token = match client
            .authenticate_admin(&cfg.pocketbase_admin_email, &cfg.pocketbase_admin_password)
            .await
        {
            Ok(token) => token,
            Err(err) => {
                if let Err(create_err) = client
                    .create_first_admin(&cfg.pocketbase_admin_email, &cfg.pocketbase_admin_password)
                    .await
                {
                    return Err(anyhow!(
                        "pocketbase admin auth: {} (creation failed: {})",
                        err,
                        create_err
                    ));
                }
                client
                    .authenticate_admin(&cfg.pocketbase_admin_email, &cfg.pocketbase_admin_password)
                    .await
                    .context("pocketbase admin auth after creation")?
            }
        };
        client.admin_token = token;

        if let Err(err) = client.ensure_collections().await {
            tracing::warn!(error = %err, "failed to ensure collections");
        }

        Ok(client)
    }

    async fn create_first_admin(&self, email: &str, password: &str) -> Result<()> {
        let body = json!({
            "email": email,
            "password": password,
            "passwordConfirm": password,
        });
        for endpoint in ["/api/superusers", "/api/admins"] {
            let url = format!("{}{}", self.base_url, endpoint);
            match self.http_client.post(&url).json(&body).send().await {
                Ok(resp) => {
                    let status = resp.status().as_u16();
                    drop(resp);
                    if status == 200 || status == 201 || status == 409 {
                        return Ok(());
                    }
                }
                Err(_) => continue,
            }
        }
        bail!("failed to create admin")
    }

    async fn authenticate_admin(&self, email: &str, password: &str) -> Result<String> {
        let data = json!({"identity": email, "password": password}).to_string();
        let mut last_err: Option<anyhow::Error> = None;

        for endpoint in [
            "/api/superusers/auth-with-password",
            "/api/admins/auth-with-password",
        ] {
            let url = format!("{}{}", self.base_url, endpoint);
            match self
                .http_client
                .post(&url)
                .header("Content-Type", "application/json")
                .body(data.clone())
                .send()
                .await
            {
                Ok(resp) => {
                    let status = resp.status().as_u16();
                    if status == 200 {
                        let result: Value = resp.json().await?;
                        let token = result
                            .get("token")
                            .and_then(|v| v.as_str())
                            .unwrap_or("")
                            .to_string();
                        return Ok(token);
                    }
                    if status != 404 {
                        let resp_body = resp.text().await.unwrap_or_default();
                        last_err =
                            Some(anyhow!("admin auth failed on {}: {}", endpoint, resp_body));
                    }
                }
                Err(err) => last_err = Some(err.into()),
            }
        }

        if let Some(err) = last_err {
            Err(err)
        } else {
            bail!("admin auth failed: no compatible endpoint found")
        }
    }

    async fn request(
        &self,
        method: Method,
        path: &str,
        body: Option<Vec<u8>>,
    ) -> Result<reqwest::Response> {
        let url = format!("{}{}", self.base_url, path);
        let mut builder = self
            .http_client
            .request(method, url)
            .header("Authorization", &self.admin_token);
        if let Some(body) = body {
            builder = builder
                .header("Content-Type", "application/json")
                .body(body);
        }
        Ok(builder.send().await?)
    }

    async fn request_query(
        &self,
        method: Method,
        path: &str,
        query: &[(&str, &str)],
        body: Option<Vec<u8>>,
    ) -> Result<reqwest::Response> {
        let url = format!("{}{}", self.base_url, path);
        let mut builder = self
            .http_client
            .request(method, url)
            .header("Authorization", &self.admin_token)
            .query(query);
        if let Some(body) = body {
            builder = builder
                .header("Content-Type", "application/json")
                .body(body);
        }
        Ok(builder.send().await?)
    }

    // --- Collection schema management ---

    async fn ensure_collections(&self) -> Result<()> {
        for (name, schema) in required_collections() {
            let resp = self
                .request(Method::GET, &format!("/api/collections/{}", name), None)
                .await
                .with_context(|| format!("check collection {}", name))?;

            if resp.status().as_u16() == 200 {
                let raw: Value = resp.json().await?;
                self.ensure_collection_fields(name, &schema, raw)
                    .await
                    .with_context(|| format!("ensure fields for {}", name))?;
                continue;
            }
            drop(resp);

            tracing::info!(name = name, "creating collection");
            let body = json!({
                "name": name,
                "type": "base",
                "schema": schema,
            });
            let create_resp = self
                .request(
                    Method::POST,
                    "/api/collections",
                    Some(serde_json::to_vec(&body)?),
                )
                .await
                .with_context(|| format!("create collection {}", name))?;
            let status = create_resp.status().as_u16();
            drop(create_resp);
            if status != 200 && status != 201 {
                bail!("create collection {}: status {}", name, status);
            }
        }

        self.ensure_user_tier_field()
            .await
            .context("ensure user tier")?;
        Ok(())
    }

    async fn ensure_collection_fields(
        &self,
        name: &str,
        desired_schema: &Value,
        existing_raw: Value,
    ) -> Result<()> {
        let mut updated = existing_raw;
        let existing_schema = updated
            .get("schema")
            .and_then(|s| s.as_array())
            .cloned()
            .unwrap_or_default();
        let existing_names: HashSet<String> = existing_schema
            .iter()
            .filter_map(|f| {
                f.get("name")
                    .and_then(|n| n.as_str())
                    .filter(|n| !n.is_empty())
                    .map(String::from)
            })
            .collect();
        let desired = desired_schema.as_array().cloned().unwrap_or_default();
        let missing: Vec<Value> = desired
            .into_iter()
            .filter(|f| match f.get("name").and_then(|n| n.as_str()) {
                Some(n) if !n.is_empty() => !existing_names.contains(n),
                _ => false,
            })
            .collect();

        if missing.is_empty() {
            return Ok(());
        }

        tracing::info!(
            name = name,
            fields = missing.len(),
            "adding missing fields to collection"
        );
        let mut new_schema = existing_schema;
        new_schema.extend(missing);
        if !updated.is_object() {
            bail!("existing collection is not an object");
        }
        updated["schema"] = Value::Array(new_schema);

        let body = serde_json::to_vec(&updated)?;
        let upd_resp = self
            .request(
                Method::PATCH,
                &format!("/api/collections/{}", name),
                Some(body),
            )
            .await?;
        let status = upd_resp.status().as_u16();
        drop(upd_resp);
        if status != 200 {
            bail!("update collection {}: status {}", name, status);
        }
        Ok(())
    }

    async fn ensure_user_tier_field(&self) -> Result<()> {
        let resp = self
            .request(Method::GET, "/api/collections/users", None)
            .await?;
        let status = resp.status().as_u16();
        if status != 200 {
            bail!("get users collection: status {}", status);
        }
        let mut updated: Value = resp.json().await?;
        let schema = updated
            .get("schema")
            .and_then(|s| s.as_array())
            .cloned()
            .unwrap_or_default();
        if schema
            .iter()
            .any(|f| f.get("name").and_then(|n| n.as_str()) == Some("tier"))
        {
            return Ok(());
        }

        tracing::info!("adding tier field to users collection");
        let mut new_schema = schema;
        new_schema.push(json!({
            "name": "tier",
            "type": "text",
            "required": false,
        }));
        if !updated.is_object() {
            bail!("users collection is not an object");
        }
        updated["schema"] = Value::Array(new_schema);
        let body = serde_json::to_vec(&updated)?;
        let patch_resp = self
            .request(Method::PATCH, "/api/collections/users", Some(body))
            .await?;
        let status = patch_resp.status().as_u16();
        if status != 200 {
            let patch_body = patch_resp.text().await.unwrap_or_default();
            tracing::error!(
                status = status,
                body = %patch_body,
                "patch users collection failed"
            );
            bail!("patch users collection: status {}", status);
        }
        Ok(())
    }

    // --- User auth ---

    async fn auth_refresh(&self, token: &str) -> Result<PbAuthResponse> {
        let resp = self
            .http_client
            .post(format!(
                "{}/api/collections/users/auth-refresh",
                self.base_url
            ))
            .header("Authorization", token)
            .send()
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("invalid token");
        }
        Ok(resp.json::<PbAuthResponse>().await?)
    }

    /// Checks if a user JWT is valid and returns the user ID.
    pub async fn validate_token(&self, token: &str) -> Result<String> {
        Ok(self.auth_refresh(token).await?.record.id)
    }

    /// Checks if a PocketBase admin token is valid.
    pub async fn validate_admin_token(&self, token: &str) -> Result<()> {
        for endpoint in ["/api/superusers/auth-refresh", "/api/admins/auth-refresh"] {
            let url = format!("{}{}", self.base_url, endpoint);
            match self
                .http_client
                .post(&url)
                .header("Authorization", token)
                .send()
                .await
            {
                Ok(resp) => {
                    if resp.status().as_u16() == 200 {
                        return Ok(());
                    }
                }
                Err(_) => continue,
            }
        }
        bail!("invalid admin token")
    }

    /// Creates a new user in PocketBase with tier="free", then logs them in.
    pub async fn register_user(
        &self,
        email: &str,
        password: &str,
    ) -> Result<(String, String, String, String)> {
        let body = json!({
            "email": email,
            "password": password,
            "passwordConfirm": password,
            "tier": "free",
        });
        let resp = self
            .request(
                Method::POST,
                "/api/collections/users/records",
                Some(serde_json::to_vec(&body)?),
            )
            .await?;
        let status = resp.status().as_u16();
        if status != 200 && status != 201 {
            let resp_body = resp.text().await.unwrap_or_default();
            tracing::error!(
                status = status,
                body = %resp_body,
                "pocketbase register failed"
            );
            bail!("register failed: {}", resp_body);
        }
        drop(resp);
        self.login_user(email, password).await
    }

    /// Authenticates a user with PocketBase and returns (token, id, email, tier).
    pub async fn login_user(
        &self,
        email: &str,
        password: &str,
    ) -> Result<(String, String, String, String)> {
        let body = json!({"identity": email, "password": password});
        let resp = self
            .http_client
            .post(format!(
                "{}/api/collections/users/auth-with-password",
                self.base_url
            ))
            .header("Content-Type", "application/json")
            .body(serde_json::to_vec(&body)?)
            .send()
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("login failed");
        }
        let result: PbAuthResponse = resp.json().await?;
        Ok((
            result.token,
            result.record.id,
            result.record.email,
            result.record.tier,
        ))
    }

    /// Refreshes a user's JWT without creating a new session.
    pub async fn refresh_user_token(
        &self,
        token: &str,
    ) -> Result<(String, String, String, String)> {
        let result = self.auth_refresh(token).await?;
        Ok((
            result.token,
            result.record.id,
            result.record.email,
            result.record.tier,
        ))
    }

    /// Fetches a user's email address from PocketBase.
    pub async fn get_user_email(&self, user_id: &str) -> Result<String> {
        if !is_safe_id(user_id) {
            bail!("invalid user id");
        }
        let resp = self
            .request(
                Method::GET,
                &format!("/api/collections/users/records/{}", user_id),
                None,
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("get user failed");
        }
        let record: Value = resp.json().await?;
        record
            .get("email")
            .and_then(|v| v.as_str())
            .map(String::from)
            .filter(|email| !email.is_empty())
            .ok_or_else(|| anyhow!("user email missing"))
    }

    /// Checks a user's current password by authenticating with PocketBase.
    pub async fn verify_user_password(&self, email: &str, password: &str) -> Result<()> {
        self.login_user(email, password).await.map(|_| ())
    }

    /// Updates a user's password in PocketBase. Admin requests may omit the
    /// old password; callers must verify it separately first.
    pub async fn update_user_password(&self, user_id: &str, new_password: &str) -> Result<()> {
        if !is_safe_id(user_id) {
            bail!("invalid user id");
        }
        let body = serde_json::to_vec(&json!({
            "password": new_password,
            "passwordConfirm": new_password,
        }))?;
        let resp = self
            .request(
                Method::PATCH,
                &format!("/api/collections/users/records/{}", user_id),
                Some(body),
            )
            .await?;
        let status = resp.status().as_u16();
        drop(resp);
        if status != 200 {
            bail!("update password failed: status {}", status);
        }
        Ok(())
    }

    /// Removes a user and all their sessions from PocketBase.
    pub async fn delete_user(&self, user_id: &str) -> Result<()> {
        self.delete_user_sessions(user_id).await?;
        let resp = self
            .request(
                Method::DELETE,
                &format!("/api/collections/users/records/{}", user_id),
                None,
            )
            .await?;
        let status = resp.status().as_u16();
        if status != 200 && status != 204 {
            bail!("delete user failed");
        }
        Ok(())
    }

    /// Changes a user's plan tier (e.g. "free", "pro").
    pub async fn update_user_tier(&self, user_id: &str, tier: &str) -> Result<()> {
        let body = serde_json::to_vec(&json!({"tier": tier}))?;
        let resp = self
            .request(
                Method::PATCH,
                &format!("/api/collections/users/records/{}", user_id),
                Some(body),
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("update tier failed");
        }
        Ok(())
    }

    /// Fetches the current tier for a user.
    pub async fn get_user_tier(&self, user_id: &str) -> Result<String> {
        let resp = self
            .request(
                Method::GET,
                &format!("/api/collections/users/records/{}", user_id),
                None,
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("get user failed");
        }
        let record: Value = resp.json().await?;
        Ok(record
            .get("tier")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string())
    }

    // --- Sessions ---

    /// Creates a SHA-256 hex hash of a JWT for session storage.
    pub fn hash_token(token: &str) -> String {
        let mut hasher = Sha256::new();
        hasher.update(token.as_bytes());
        hex::encode(hasher.finalize())
    }

    /// Stores a new session record in PocketBase.
    pub async fn create_session(
        &self,
        user_id: &str,
        token: &str,
        device_name: &str,
        ip: &str,
        user_agent: &str,
        approved: bool,
    ) -> Result<String> {
        let hash = Self::hash_token(token);
        let now = Utc::now().format("%Y-%m-%dT%H:%M:%SZ").to_string();
        let body = json!({
            "user_id": user_id,
            "device_name": device_name,
            "token_hash": hash,
            "ip": ip,
            "user_agent": user_agent,
            "approved": approved,
            "created_at": now,
        });
        let resp = self
            .request(
                Method::POST,
                "/api/collections/sessions/records",
                Some(serde_json::to_vec(&body)?),
            )
            .await?;
        let status = resp.status().as_u16();
        if status != 200 && status != 201 {
            let resp_body = resp.text().await.unwrap_or_default();
            tracing::error!(status = status, body = %resp_body, "create session failed");
            bail!("create session failed: {}", resp_body);
        }
        let result: Value = resp.json().await?;
        Ok(result
            .get("id")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string())
    }

    /// Lists all sessions for a user, newest first.
    pub async fn list_sessions(&self, user_id: &str) -> Result<Vec<Session>> {
        let filter = format!("user_id='{}'", escape_filter(user_id));
        let resp = self
            .request_query(
                Method::GET,
                "/api/collections/sessions/records",
                &[("filter", filter.as_str()), ("sort", "-created")],
                None,
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("list sessions failed");
        }
        let result: ItemsResponse<Value> = resp.json().await?;
        Ok(result.items.iter().map(decode_session).collect())
    }

    /// Lists all sessions across all users, newest first.
    pub async fn list_all_sessions(&self) -> Result<Vec<Session>> {
        let records = self.list_all("sessions").await?;
        Ok(records.iter().map(decode_session).collect())
    }

    /// Sets the `approved` flag for a session in PocketBase.
    pub async fn set_session_approved(&self, session_id: &str, approved: bool) -> Result<()> {
        if !is_safe_id(session_id) {
            bail!("invalid session id");
        }
        let body = serde_json::to_vec(&json!({"approved": approved}))?;
        let resp = self
            .request(
                Method::PATCH,
                &format!("/api/collections/sessions/records/{}", session_id),
                Some(body),
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("update session approval failed");
        }
        Ok(())
    }

    /// Fetches a session by its ID.
    pub async fn get_session(&self, session_id: &str) -> Result<Session> {
        if !is_safe_id(session_id) {
            bail!("invalid session id");
        }
        let resp = self
            .request(
                Method::GET,
                &format!("/api/collections/sessions/records/{}", session_id),
                None,
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("get session failed");
        }
        let raw: Value = resp.json().await?;
        Ok(decode_session(&raw))
    }

    /// Rebinds a session to the new JWT hash issued by token refresh.
    pub async fn update_session_token_hash(&self, session_id: &str, token: &str) -> Result<()> {
        if !is_safe_id(session_id) {
            bail!("invalid session id");
        }
        let body = serde_json::to_vec(&json!({
            "token_hash": Self::hash_token(token)
        }))?;
        let resp = self
            .request(
                Method::PATCH,
                &format!("/api/collections/sessions/records/{}", session_id),
                Some(body),
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("update session token hash failed");
        }
        Ok(())
    }

    /// Deletes a session by its ID.
    pub async fn revoke_session(&self, session_id: &str) -> Result<()> {
        if !is_safe_id(session_id) {
            bail!("invalid session id");
        }
        let resp = self
            .request(
                Method::DELETE,
                &format!("/api/collections/sessions/records/{}", session_id),
                None,
            )
            .await?;
        let status = resp.status().as_u16();
        if status != 200 && status != 204 {
            bail!("revoke session failed");
        }
        Ok(())
    }

    /// Removes all sessions for a given user.
    pub async fn delete_user_sessions(&self, user_id: &str) -> Result<()> {
        let filter = format!("user_id='{}'", escape_filter(user_id));
        let resp = self
            .request_query(
                Method::GET,
                "/api/collections/sessions/records",
                &[("filter", filter.as_str())],
                None,
            )
            .await?;
        if resp.status().as_u16() != 200 {
            return Ok(());
        }
        let result: ItemsResponse<Value> = resp.json().await?;
        for item in result.items {
            let session_id = item
                .get("id")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            if let Err(err) = self.revoke_session(&session_id).await {
                tracing::warn!(session_id = %session_id, error = %err, "failed to delete session");
            }
        }
        Ok(())
    }

    // --- Quotas and usage ---

    /// Returns the storage quota for a user.
    pub async fn get_quota(&self, user_id: &str) -> Result<Quota> {
        self.get_record::<Quota>("quotas", &format!("(user_id='{}')", escape_filter(user_id)))
            .await
    }

    /// Adjusts a user's storage usage by delta (positive or negative).
    pub async fn update_usage(&self, user_id: &str, delta: i64) -> Result<()> {
        let quota = self.get_quota(user_id).await?;
        let mut new_usage = quota.usage_bytes.saturating_add(delta);
        if new_usage < 0 {
            new_usage = 0;
        }
        let body = serde_json::to_vec(&json!({"usage_bytes": new_usage}))?;
        let resp = self
            .request(
                Method::PATCH,
                &format!("/api/collections/quotas/records/{}", quota.id),
                Some(body),
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("failed to update usage");
        }
        Ok(())
    }

    /// Creates a new quota record for a user.
    pub async fn create_quota(&self, user_id: &str, quota_bytes: i64) -> Result<()> {
        let quota = Quota {
            id: String::new(),
            user_id: user_id.to_string(),
            quota_bytes,
            usage_bytes: 0,
        };
        self.create_record("quotas", &quota).await
    }

    /// Sets the quota_bytes for a user.
    pub async fn update_quota(&self, user_id: &str, quota_bytes: i64) -> Result<()> {
        let quota = self.get_quota(user_id).await?;
        let body = serde_json::to_vec(&json!({"quota_bytes": quota_bytes}))?;
        let resp = self
            .request(
                Method::PATCH,
                &format!("/api/collections/quotas/records/{}", quota.id),
                Some(body),
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("update quota failed");
        }
        Ok(())
    }

    // --- Generic CRUD helpers ---

    async fn get_record<T: DeserializeOwned>(&self, collection: &str, filter: &str) -> Result<T> {
        let resp = self
            .request_query(
                Method::GET,
                &format!("/api/collections/{}/records", collection),
                &[("filter", filter)],
                None,
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("failed to get record");
        }
        let result: ItemsResponse<T> = resp.json().await?;
        result
            .items
            .into_iter()
            .next()
            .ok_or_else(|| anyhow!("record not found"))
    }

    async fn list_records<T: DeserializeOwned>(
        &self,
        collection: &str,
        filter: &str,
        sort: &str,
    ) -> Result<Vec<T>> {
        let resp = self
            .request_query(
                Method::GET,
                &format!("/api/collections/{}/records", collection),
                &[("filter", filter), ("sort", sort)],
                None,
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("list {} failed", collection);
        }
        let result: ItemsResponse<T> = resp.json().await?;
        Ok(result.items)
    }

    async fn create_record<T: Serialize + ?Sized>(
        &self,
        collection: &str,
        value: &T,
    ) -> Result<()> {
        let body = serde_json::to_vec(value)?;
        let resp = self
            .request(
                Method::POST,
                &format!("/api/collections/{}/records", collection),
                Some(body),
            )
            .await?;
        let status = resp.status().as_u16();
        if status != 200 && status != 201 {
            let resp_body = resp.text().await.unwrap_or_default();
            tracing::error!(
                collection = collection,
                status = status,
                body = %resp_body,
                "create record failed"
            );
            bail!("create {} failed", collection);
        }
        Ok(())
    }

    async fn update_record<T: Serialize + ?Sized>(
        &self,
        collection: &str,
        id: &str,
        value: &T,
    ) -> Result<()> {
        let body = serde_json::to_vec(value)?;
        let resp = self
            .request(
                Method::PATCH,
                &format!("/api/collections/{}/records/{}", collection, id),
                Some(body),
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("update {} failed", collection);
        }
        Ok(())
    }

    async fn delete_record(&self, collection: &str, id: &str) -> Result<()> {
        let resp = self
            .request(
                Method::DELETE,
                &format!("/api/collections/{}/records/{}", collection, id),
                None,
            )
            .await?;
        let status = resp.status().as_u16();
        if status != 200 && status != 204 {
            bail!("delete {} failed", collection);
        }
        Ok(())
    }

    // --- Files ---

    pub async fn get_file(&self, user_id: &str, file_id: &str) -> Result<Option<File>> {
        if !is_safe_id(file_id) {
            return Ok(None);
        }
        let resp = self
            .request(
                Method::GET,
                &format!("/api/collections/files/records/{}", file_id),
                None,
            )
            .await?;
        let status = resp.status().as_u16();
        if status == 404 {
            return Ok(None);
        }
        if status != 200 {
            bail!("failed to get file");
        }
        let file: File = resp.json().await?;
        if file.user_id != user_id {
            return Ok(None);
        }
        Ok(Some(file))
    }

    pub async fn create_file(&self, file: &File) -> Result<()> {
        self.create_record("files", file).await
    }

    pub async fn update_file(&self, file: &File) -> Result<()> {
        self.update_record("files", &file.id, file).await
    }

    pub async fn delete_file_record(&self, file_id: &str) -> Result<()> {
        self.delete_record("files", file_id).await
    }

    pub async fn list_file_records(
        &self,
        user_id: &str,
        folder_id: Option<&str>,
        include_deleted: bool,
    ) -> Result<Vec<File>> {
        let mut filter = format!("(user_id='{}')", escape_filter(user_id));
        if let Some(folder_id) = folder_id {
            filter.push_str(&format!(" && (folder_id='{}')", escape_filter(folder_id)));
        }
        if !include_deleted {
            filter.push_str(" && (deleted_at=null)");
        }
        self.list_records("files", &filter, "-created_at").await
    }

    // --- URL download requests ---

    pub async fn create_download_request(&self, request: &DownloadRequest) -> Result<()> {
        self.create_record("download_requests", request).await
    }

    pub async fn update_download_request(&self, request: &DownloadRequest) -> Result<()> {
        self.update_record("download_requests", &request.id, request)
            .await
    }

    pub async fn get_download_request(&self, request_id: &str) -> Result<Option<DownloadRequest>> {
        if !is_safe_id(request_id) {
            return Ok(None);
        }
        let resp = self
            .request(
                Method::GET,
                &format!("/api/collections/download_requests/records/{}", request_id),
                None,
            )
            .await?;
        let status = resp.status().as_u16();
        if status == 404 {
            return Ok(None);
        }
        if status != 200 {
            bail!("get download request failed");
        }
        Ok(Some(resp.json::<DownloadRequest>().await?))
    }

    pub async fn list_download_requests(&self, user_id: &str) -> Result<Vec<DownloadRequest>> {
        let filter = format!("(user_id='{}')", escape_filter(user_id));
        self.list_records("download_requests", &filter, "-created_at")
            .await
    }

    /// Lists URL download requests for a specific user matching an exact URL.
    pub async fn find_download_requests_for_url(
        &self,
        user_id: &str,
        url: &str,
    ) -> Result<Vec<DownloadRequest>> {
        let filter = format!(
            "(user_id='{}' && url='{}')",
            escape_filter(user_id),
            escape_filter(url)
        );
        let resp = self
            .request_query(
                Method::GET,
                "/api/collections/download_requests/records",
                &[
                    ("filter", filter.as_str()),
                    ("sort", "-created_at"),
                    ("perPage", "500"),
                ],
                None,
            )
            .await?;
        if resp.status().as_u16() != 200 {
            bail!("list download requests failed");
        }
        let result: ItemsResponse<DownloadRequest> = resp.json().await?;
        Ok(result.items)
    }

    // --- Encrypted notification history ---

    pub async fn create_notification(&self, notification: &Notification) -> Result<()> {
        self.create_record("notifications", notification).await
    }

    pub async fn list_notifications(&self, user_id: &str) -> Result<Vec<Notification>> {
        let filter = format!("(user_id='{}')", escape_filter(user_id));
        self.list_records("notifications", &filter, "-created_at")
            .await
    }

    pub async fn get_notification(
        &self,
        user_id: &str,
        notification_id: &str,
    ) -> Result<Option<Notification>> {
        if !is_safe_id(notification_id) {
            return Ok(None);
        }
        let resp = self
            .request(
                Method::GET,
                &format!("/api/collections/notifications/records/{notification_id}"),
                None,
            )
            .await?;
        let status = resp.status().as_u16();
        if status == 404 {
            return Ok(None);
        }
        if status != 200 {
            bail!("get notification failed");
        }
        let notification: Notification = resp.json().await?;
        if notification.user_id != user_id {
            return Ok(None);
        }
        Ok(Some(notification))
    }

    pub async fn delete_notification_record(&self, notification_id: &str) -> Result<()> {
        self.delete_record("notifications", notification_id).await
    }

    // --- Encrypted key vault ---

    pub async fn get_vault(&self, user_id: &str) -> Result<Option<Vault>> {
        let filter = format!("(user_id='{}')", escape_filter(user_id));
        let items = self.list_records::<Vault>("vaults", &filter, "").await?;
        Ok(items.into_iter().find(|vault| vault.user_id == user_id))
    }

    pub async fn create_vault(&self, vault: &Vault) -> Result<()> {
        self.create_record("vaults", vault).await
    }

    pub async fn update_vault(&self, vault: &Vault) -> Result<()> {
        self.update_record("vaults", &vault.id, vault).await
    }

    pub async fn list_file_keys(&self, user_id: &str) -> Result<Vec<FileKey>> {
        let filter = format!("(user_id='{}')", escape_filter(user_id));
        self.list_records("file_keys", &filter, "-created_at").await
    }

    pub async fn get_file_key(&self, user_id: &str, file_id: &str) -> Result<Option<FileKey>> {
        if !is_safe_id(file_id) {
            return Ok(None);
        }
        let filter = format!(
            "(user_id='{}' && file_id='{}')",
            escape_filter(user_id),
            escape_filter(file_id)
        );
        let items = self
            .list_records::<FileKey>("file_keys", &filter, "")
            .await?;
        Ok(items
            .into_iter()
            .find(|key| key.user_id == user_id && key.file_id == file_id))
    }

    pub async fn create_file_key(&self, key: &FileKey) -> Result<()> {
        self.create_record("file_keys", key).await
    }

    pub async fn update_file_key(&self, key: &FileKey) -> Result<()> {
        self.update_record("file_keys", &key.id, key).await
    }

    pub async fn delete_file_key_record(&self, id: &str) -> Result<()> {
        self.delete_record("file_keys", id).await
    }

    pub async fn delete_file_keys_for_file(&self, file_id: &str) -> Result<()> {
        if !is_safe_id(file_id) {
            return Ok(());
        }
        let filter = format!("(file_id='{}')", escape_filter(file_id));
        let keys = match self.list_records::<FileKey>("file_keys", &filter, "").await {
            Ok(keys) => keys,
            Err(_) => return Ok(()),
        };
        for key in keys {
            let _ = self.delete_record("file_keys", &key.id).await;
        }
        Ok(())
    }

    pub async fn cleanup_user_vault_data(&self, user_id: &str) -> Result<()> {
        if let Ok(Some(vault)) = self.get_vault(user_id).await {
            let _ = self.delete_record("vaults", &vault.id).await;
        }
        let filter = format!("(user_id='{}')", escape_filter(user_id));
        if let Ok(keys) = self.list_records::<FileKey>("file_keys", &filter, "").await {
            for key in keys {
                let _ = self.delete_record("file_keys", &key.id).await;
            }
        }
        Ok(())
    }

    /// Deletes all metadata records owned by a user across collections. Called
    /// after the user record is removed during account deletion.
    pub async fn cleanup_user_metadata(&self, user_id: &str) -> Result<()> {
        let user = escape_filter(user_id);
        let filters = [
            ("files", format!("user_id='{}'", user)),
            ("folders", format!("user_id='{}'", user)),
            ("shares", format!("user_id='{}'", user)),
            ("quotas", format!("user_id='{}'", user)),
            ("processing_jobs", format!("user_id='{}'", user)),
            ("download_requests", format!("user_id='{}'", user)),
            ("notifications", format!("user_id='{}'", user)),
            (
                "permissions",
                format!("user_id='{}' || granted_by='{}'", user, user),
            ),
            ("vaults", format!("user_id='{}'", user)),
            ("file_keys", format!("user_id='{}'", user)),
        ];
        for (collection, filter) in filters {
            let records = match self.list_records::<Value>(collection, &filter, "").await {
                Ok(records) => records,
                Err(err) => {
                    tracing::warn!(collection = collection, error = %err, "cleanup list failed");
                    continue;
                }
            };
            for record in records {
                if let Some(id) = record.get("id").and_then(|v| v.as_str()) {
                    if let Err(err) = self.delete_record(collection, id).await {
                        tracing::warn!(collection = collection, id = %id, error = %err, "cleanup delete failed");
                    }
                }
            }
        }
        Ok(())
    }

    /// Fetches all records from a collection (up to 500 per page, auto-paginates).
    pub async fn list_all(&self, collection: &str) -> Result<Vec<Value>> {
        let mut page: i64 = 1;
        let mut all = Vec::new();
        loop {
            let page_str = page.to_string();
            let resp = self
                .request_query(
                    Method::GET,
                    &format!("/api/collections/{}/records", collection),
                    &[("page", page_str.as_str()), ("perPage", "500")],
                    None,
                )
                .await?;
            let result: ItemsResponse<Value> = resp.json().await?;
            let count = result.items.len();
            all.extend(result.items);
            if count < 500 {
                break;
            }
            page += 1;
        }
        Ok(all)
    }

    // --- Folders ---

    pub async fn create_folder(&self, folder: &Folder) -> Result<()> {
        self.create_record("folders", folder).await
    }

    pub async fn get_folder(&self, folder_id: &str) -> Result<Option<Folder>> {
        if !is_safe_id(folder_id) {
            return Ok(None);
        }
        let resp = self
            .request(
                Method::GET,
                &format!("/api/collections/folders/records/{}", folder_id),
                None,
            )
            .await?;
        let status = resp.status().as_u16();
        if status == 404 {
            return Ok(None);
        }
        if status != 200 {
            bail!("get folder failed");
        }
        Ok(Some(resp.json::<Folder>().await?))
    }

    pub async fn update_folder(&self, folder: &Folder) -> Result<()> {
        self.update_record("folders", &folder.id, folder).await
    }

    pub async fn delete_folder_record(&self, folder_id: &str) -> Result<()> {
        self.delete_record("folders", folder_id).await
    }

    pub async fn list_folder_records(&self, user_id: &str) -> Result<Vec<Folder>> {
        self.list_records(
            "folders",
            &format!("(user_id='{}')", escape_filter(user_id)),
            "name",
        )
        .await
    }

    pub async fn list_sub_folder_records(
        &self,
        user_id: &str,
        parent_id: &str,
    ) -> Result<Vec<Folder>> {
        let filter = format!(
            "(user_id='{}' && parent_id='{}')",
            escape_filter(user_id),
            escape_filter(parent_id)
        );
        self.list_records("folders", &filter, "name").await
    }

    pub async fn list_folders_by_ids(&self, ids: &[String]) -> Result<Vec<Folder>> {
        if ids.is_empty() {
            return Ok(vec![]);
        }
        let parts: Vec<String> = ids
            .iter()
            .map(|id| format!("id='{}'", escape_filter(id)))
            .collect();
        let filter = parts.join(" || ");
        self.list_records("folders", &filter, "name").await
    }

    // --- Shares ---

    pub async fn create_share(&self, share: &Share) -> Result<()> {
        self.create_record("shares", share).await
    }

    pub async fn get_share_by_token(&self, token: &str) -> Result<Option<Share>> {
        if !is_valid_share_token(token) {
            return Ok(None);
        }
        match self
            .get_record::<Share>("shares", &format!("token='{}'", escape_filter(token)))
            .await
        {
            Ok(share) => Ok(Some(share)),
            Err(_) => Ok(None),
        }
    }

    pub async fn get_share_by_id(&self, share_id: &str) -> Result<Option<Share>> {
        if !is_safe_id(share_id) {
            return Ok(None);
        }
        let resp = self
            .request(
                Method::GET,
                &format!("/api/collections/shares/records/{}", share_id),
                None,
            )
            .await?;
        let status = resp.status().as_u16();
        if status == 404 {
            return Ok(None);
        }
        if status != 200 {
            bail!("get share failed");
        }
        Ok(Some(resp.json::<Share>().await?))
    }

    pub async fn delete_share_record(&self, share_id: &str) -> Result<()> {
        self.delete_record("shares", share_id).await
    }

    #[allow(dead_code)]
    pub async fn list_share_records(&self, user_id: &str) -> Result<Vec<Share>> {
        self.list_records(
            "shares",
            &format!("(user_id='{}')", escape_filter(user_id)),
            "-created_at",
        )
        .await
    }

    // --- Processing jobs ---

    pub async fn create_processing_job(&self, job: &ProcessingJob) -> Result<()> {
        self.create_record("processing_jobs", job).await
    }

    pub async fn update_processing_job(&self, job: &ProcessingJob) -> Result<()> {
        self.update_record("processing_jobs", &job.id, job).await
    }

    #[allow(dead_code)]
    pub async fn get_pending_jobs(&self) -> Result<Vec<ProcessingJob>> {
        self.list_records("processing_jobs", "(status='pending')", "created_at")
            .await
    }

    // --- Permissions ---

    pub async fn create_permission(&self, permission: &Permission) -> Result<()> {
        self.create_record("permissions", permission).await
    }

    /// Removes a permission for a specific user and resource.
    /// Returns Ok(()) if no matching permission exists (idempotent).
    pub async fn delete_permission(
        &self,
        resource_type: &str,
        resource_id: &str,
        user_id: &str,
    ) -> Result<()> {
        let filter = format!(
            "resource_type='{}' && resource_id='{}' && user_id='{}'",
            escape_filter(resource_type),
            escape_filter(resource_id),
            escape_filter(user_id)
        );
        let perm = match self.get_record::<Permission>("permissions", &filter).await {
            Ok(perm) => perm,
            Err(_) => return Ok(()),
        };
        self.delete_record("permissions", &perm.id).await
    }

    /// Removes all permissions for a given resource (e.g. when deleting a folder).
    pub async fn delete_permissions_for_resource(
        &self,
        resource_type: &str,
        resource_id: &str,
    ) -> Result<()> {
        let filter = format!(
            "resource_type='{}' && resource_id='{}'",
            escape_filter(resource_type),
            escape_filter(resource_id)
        );
        let perms = match self
            .list_records::<Permission>("permissions", &filter, "")
            .await
        {
            Ok(perms) => perms,
            Err(_) => return Ok(()),
        };
        for perm in perms {
            let _ = self.delete_record("permissions", &perm.id).await;
        }
        Ok(())
    }

    /// Returns all permissions for a user for a given resource type.
    pub async fn list_permissions_for_user(
        &self,
        user_id: &str,
        resource_type: &str,
    ) -> Result<Vec<Permission>> {
        let filter = format!(
            "user_id='{}' && resource_type='{}'",
            escape_filter(user_id),
            escape_filter(resource_type)
        );
        self.list_records("permissions", &filter, "-created_at")
            .await
    }

    /// Looks up a single permission by resource and user.
    /// Returns Ok(None) if no matching permission exists.
    pub async fn get_permission(
        &self,
        resource_type: &str,
        resource_id: &str,
        user_id: &str,
    ) -> Result<Option<Permission>> {
        let filter = format!(
            "resource_type='{}' && resource_id='{}' && user_id='{}'",
            escape_filter(resource_type),
            escape_filter(resource_id),
            escape_filter(user_id)
        );
        match self.get_record::<Permission>("permissions", &filter).await {
            Ok(perm) => Ok(Some(perm)),
            Err(_) => Ok(None),
        }
    }
}

fn decode_session(raw: &Value) -> Session {
    let field = |key: &str| {
        raw.get(key)
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string()
    };
    Session {
        id: field("id"),
        user_id: field("user_id"),
        device_name: field("device_name"),
        token_hash: field("token_hash"),
        ip: field("ip"),
        user_agent: field("user_agent"),
        approved: raw
            .get("approved")
            .and_then(|v| v.as_bool())
            .unwrap_or(false),
        created_at: field("created"),
    }
}

/// Escapes a value for use inside a single-quoted PocketBase filter literal.
fn escape_filter(value: &str) -> String {
    value.replace('\\', "\\\\").replace('\'', "\\'")
}

fn required_collections() -> Vec<(&'static str, Value)> {
    vec![
        (
            "files",
            json!([
                {"name": "user_id", "type": "text", "required": true},
                {"name": "folder_id", "type": "text", "required": false},
                {"name": "size", "type": "number", "required": true},
                {"name": "mime_type", "type": "text", "required": true},
                {"name": "status", "type": "text", "required": true},
                {"name": "chunk_count", "type": "number", "required": true},
                {"name": "encrypted_name", "type": "text", "required": false},
                {"name": "encrypted_hash", "type": "text", "required": false},
                {"name": "encrypted_meta", "type": "text", "required": false},
                {"name": "created_at", "type": "date", "required": true},
                {"name": "accessed_at", "type": "date", "required": true},
                {"name": "deleted_at", "type": "date", "required": false},
                {"name": "file_type", "type": "text", "required": false},
                {"name": "has_thumbnail", "type": "bool", "required": false},
                {"name": "salt", "type": "text", "required": false}
            ]),
        ),
        (
            "folders",
            json!([
                {"name": "user_id", "type": "text", "required": true},
                {"name": "parent_id", "type": "text", "required": false},
                {"name": "name", "type": "text", "required": true},
                {"name": "created_at", "type": "date", "required": true}
            ]),
        ),
        (
            "shares",
            json!([
                {"name": "user_id", "type": "text", "required": true},
                {"name": "resource_type", "type": "text", "required": true},
                {"name": "resource_id", "type": "text", "required": true},
                {"name": "permission", "type": "text", "required": true},
                {"name": "token", "type": "text", "required": true},
                {"name": "expires_at", "type": "date", "required": false},
                {"name": "created_at", "type": "date", "required": true}
            ]),
        ),
        (
            "quotas",
            json!([
                {"name": "user_id", "type": "text", "required": true, "unique": true},
                {"name": "quota_bytes", "type": "number", "required": true},
                {"name": "usage_bytes", "type": "number", "required": false}
            ]),
        ),
        (
            "processing_jobs",
            json!([
                {"name": "user_id", "type": "text", "required": true},
                {"name": "file_id", "type": "text", "required": true},
                {"name": "job_type", "type": "text", "required": true},
                {"name": "status", "type": "text", "required": true},
                {"name": "error_log", "type": "text", "required": false},
                {"name": "created_at", "type": "date", "required": true}
            ]),
        ),
        (
            "sessions",
            json!([
                {"name": "user_id", "type": "text", "required": true},
                {"name": "device_name", "type": "text", "required": false},
                {"name": "token_hash", "type": "text", "required": true},
                {"name": "ip", "type": "text", "required": false},
                {"name": "user_agent", "type": "text", "required": false},
                {"name": "approved", "type": "bool", "required": false},
                {"name": "created_at", "type": "date", "required": true}
            ]),
        ),
        (
            "permissions",
            json!([
                {"name": "resource_type", "type": "text", "required": true},
                {"name": "resource_id", "type": "text", "required": true},
                {"name": "user_id", "type": "text", "required": true},
                {"name": "granted_by", "type": "text", "required": true},
                {"name": "permission", "type": "text", "required": true},
                {"name": "created_at", "type": "date", "required": true}
            ]),
        ),
        (
            "download_requests",
            json!([
                {"name": "user_id", "type": "text", "required": true},
                {"name": "url", "type": "text", "required": true},
                {"name": "format", "type": "text", "required": false},
                {"name": "status", "type": "text", "required": true},
                {"name": "error_code", "type": "text", "required": false},
                {"name": "error_message", "type": "text", "required": false},
                {"name": "file_id", "type": "text", "required": false},
                {"name": "file_name", "type": "text", "required": false},
                {"name": "salt", "type": "text", "required": false},
                {"name": "mime_type", "type": "text", "required": false},
                {"name": "file_type", "type": "text", "required": false},
                {"name": "size", "type": "number", "required": false},
                {"name": "created_at", "type": "date", "required": true}
            ]),
        ),
        (
            "notifications",
            json!([
                {"name": "user_id", "type": "text", "required": true},
                {"name": "ciphertext", "type": "text", "required": true},
                {"name": "nonce", "type": "text", "required": true},
                {"name": "key_id", "type": "text", "required": true},
                {"name": "created_at", "type": "date", "required": true}
            ]),
        ),
        (
            "vaults",
            json!([
                {"name": "user_id", "type": "text", "required": true, "unique": true},
                {"name": "kdf", "type": "text", "required": true},
                {"name": "kdf_salt", "type": "text", "required": true},
                {"name": "kdf_memory_kb", "type": "number", "required": true},
                {"name": "kdf_iterations", "type": "number", "required": true},
                {"name": "kdf_parallelism", "type": "number", "required": true},
                {"name": "wrapped_vault_key", "type": "text", "required": true},
                {"name": "wrap_nonce", "type": "text", "required": true},
                {"name": "recovery_wrapped_key", "type": "text", "required": false},
                {"name": "recovery_nonce", "type": "text", "required": false},
                {"name": "created_at", "type": "date", "required": true},
                {"name": "updated_at", "type": "date", "required": true}
            ]),
        ),
        (
            "file_keys",
            json!([
                {"name": "user_id", "type": "text", "required": true},
                {"name": "file_id", "type": "text", "required": true},
                {"name": "key_type", "type": "text", "required": true},
                {"name": "wrapped_key", "type": "text", "required": true},
                {"name": "nonce", "type": "text", "required": true},
                {"name": "created_at", "type": "date", "required": true},
                {"name": "updated_at", "type": "date", "required": true}
            ]),
        ),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decode_session_reads_approved_flag() {
        let raw = json!({
            "id": "s1",
            "user_id": "u1",
            "device_name": "phone",
            "ip": "1.2.3.4",
            "user_agent": "curl/8",
            "approved": true,
            "created": "2026-05-22 21:08:39.000Z"
        });
        let session = decode_session(&raw);
        assert!(session.approved);
        assert_eq!(session.id, "s1");
        assert_eq!(session.created_at, "2026-05-22 21:08:39.000Z");
    }

    #[test]
    fn decode_session_defaults_approved_false_when_missing() {
        let raw = json!({"id": "s1", "user_id": "u1"});
        assert!(!decode_session(&raw).approved);
    }
}
