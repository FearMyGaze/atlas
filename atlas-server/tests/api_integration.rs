//! Black-box HTTP integration tests ported from the original Go test suite.
//!
//! Every test is a no-op unless `INTEGRATION` is set. Tests that depend on
//! external network access additionally require `TEST_DOWNLOAD_URL` and
//! `yt-dlp` (and optionally `ffmpeg` for video fixtures).

use aes::cipher::{generic_array::GenericArray, BlockEncrypt, KeyInit};
use aes::Aes256;
use argon2::{Algorithm, Argon2, Params, Version};
use chacha20poly1305::aead::{Aead, Payload};
use chacha20poly1305::{XChaCha20Poly1305, XNonce};
use hmac::{Hmac, Mac};
use rand::RngCore;
use reqwest::{Client, Method, Response};
use serde_json::{json, Value};
use sha2::Sha256;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

const PASSPHRASE: &str = "atlas-test-decrypt-passphrase";
const ENC_CHUNK_SIZE: usize = 1 << 20; // 1 MiB
const UPLOAD_CHUNK_SIZE: usize = 10 * 1024 * 1024;

static TEST_USER_COUNTER: AtomicU64 = AtomicU64::new(0);
static TEST_ID_COUNTER: AtomicU64 = AtomicU64::new(0);

/// Each `#[tokio::test]` creates its own runtime, so a shared static reqwest
/// client would have its connection tasks dropped when another test's runtime
/// shuts down. Create a fresh client per call instead.
fn client() -> Client {
    Client::new()
}

fn next_id() -> u64 {
    TEST_ID_COUNTER.fetch_add(1, Ordering::SeqCst)
}

fn integration_enabled() -> bool {
    std::env::var("INTEGRATION").is_ok_and(|v| !v.is_empty())
}

fn api_url() -> String {
    std::env::var("INTEGRATION_API_URL")
        .ok()
        .filter(|u| !u.is_empty())
        .unwrap_or_else(|| "http://localhost:8080".to_string())
}

fn pb_url() -> String {
    std::env::var("INTEGRATION_PB_URL")
        .ok()
        .filter(|u| !u.is_empty())
        .unwrap_or_else(|| "http://localhost:8090".to_string())
}

fn test_download_url() -> Option<String> {
    std::env::var("TEST_DOWNLOAD_URL")
        .ok()
        .filter(|u| !u.is_empty())
}

#[derive(Clone, Debug)]
struct TestUser {
    email: String,
    password: String,
    token: String,
    user_id: String,
    tier: String,
    session_id: String,
}

async fn register_user() -> TestUser {
    let uid = TEST_USER_COUNTER.fetch_add(1, Ordering::SeqCst);
    let mut buf = [0u8; 4];
    rand::thread_rng().fill_bytes(&mut buf);
    let suffix = hex::encode(buf);
    let mut u = TestUser {
        email: format!("test-{suffix}-{uid}@test.com"),
        password: "test123456".to_string(),
        token: String::new(),
        user_id: String::new(),
        tier: String::new(),
        session_id: String::new(),
    };
    let body = json!({
        "email": u.email,
        "password": u.password,
        "passwordConfirm": u.password,
        "device_name": "test",
    })
    .to_string();
    let resp = client()
        .post(format!("{}/auth/register", api_url()))
        .header("Content-Type", "application/json")
        .body(body)
        .send()
        .await
        .expect("register request failed");
    let status = resp.status().as_u16();
    if status != 201 {
        let text = resp.text().await.unwrap_or_default();
        panic!("register failed: {status} {text}");
    }
    let result: Value = resp.json().await.expect("decode register response");
    u.token = str_field(&result, "token");
    u.session_id = str_field(&result, "session_id");
    u.user_id = result
        .pointer("/user/id")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    u.tier = result
        .pointer("/user/tier")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    u
}

async fn login_user(email: &str, password: &str) -> TestUser {
    let body = json!({
        "email": email,
        "password": password,
        "device_name": "test",
    })
    .to_string();
    let resp = client()
        .post(format!("{}/auth/login", api_url()))
        .header("Content-Type", "application/json")
        .body(body)
        .send()
        .await
        .expect("login request failed");
    let status = resp.status().as_u16();
    if status != 200 {
        let text = resp.text().await.unwrap_or_default();
        panic!("login failed: {status} {text}");
    }
    let result: Value = resp.json().await.expect("decode login response");
    TestUser {
        email: email.to_string(),
        password: password.to_string(),
        token: str_field(&result, "token"),
        session_id: str_field(&result, "session_id"),
        user_id: result
            .pointer("/user/id")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string(),
        tier: result
            .pointer("/user/tier")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string(),
    }
}

fn str_field(data: &Value, key: &str) -> String {
    data.get(key)
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string()
}

async fn test_request(
    method: &str,
    url: &str,
    body: Option<String>,
    token: &str,
    session_id: &str,
) -> Response {
    let method = Method::from_bytes(method.as_bytes()).expect("valid HTTP method");
    let mut req = client().request(method, url);
    if !token.is_empty() {
        req = req.header("Authorization", format!("Bearer {token}"));
    }
    if !session_id.is_empty() {
        req = req.header("X-Session-ID", session_id);
    }
    if let Some(body) = body {
        req = req.header("Content-Type", "application/json").body(body);
    }
    req.send().await.expect("HTTP request failed")
}

async fn test_user_request(
    method: &str,
    url: &str,
    body: Option<String>,
    u: &TestUser,
) -> Response {
    test_request(method, url, body, &u.token, &u.session_id).await
}

async fn assert_status(resp: Response, want: u16) -> Response {
    let got = resp.status().as_u16();
    if got != want {
        let body = resp.text().await.unwrap_or_default();
        panic!("expected status {want}, got {got}: {body}");
    }
    resp
}

async fn assert_error_code(resp: Response, code: &str) {
    let data: Value = resp.json().await.expect("decode error response");
    let got = data
        .get("error_code")
        .and_then(Value::as_str)
        .unwrap_or_default();
    if got != code {
        let message = data
            .get("message")
            .and_then(Value::as_str)
            .unwrap_or_default();
        panic!("expected error_code {code:?}, got {got:?}: {message}");
    }
}

async fn read_body(resp: Response) -> Value {
    resp.json().await.unwrap_or(Value::Null)
}

fn assert_field(data: &Value, key: &str) -> String {
    let value = data
        .get(key)
        .unwrap_or_else(|| panic!("expected field {key:?} in response"));
    match value {
        Value::String(s) => s.clone(),
        other => other.to_string(),
    }
}

fn assert_field_eq(data: &Value, key: &str, want: &str) {
    let got = assert_field(data, key);
    assert_eq!(got, want, "field {key:?} mismatch");
}

async fn admin_token() -> String {
    let email =
        std::env::var("POCKETBASE_ADMIN_EMAIL").unwrap_or_else(|_| "admin@atlas.local".to_string());
    let password =
        std::env::var("POCKETBASE_ADMIN_PASSWORD").unwrap_or_else(|_| "changeme123".to_string());
    let body = json!({"identity": email, "password": password}).to_string();
    for endpoint in [
        "/api/admins/auth-with-password",
        "/api/superusers/auth-with-password",
    ] {
        let resp = client()
            .post(format!("{}{}", pb_url(), endpoint))
            .header("Content-Type", "application/json")
            .body(body.clone())
            .send()
            .await
            .expect("PocketBase admin auth request failed");
        if resp.status().is_success() {
            let result: Value = resp
                .json()
                .await
                .expect("decode PocketBase admin auth response");
            return str_field(&result, "token");
        }
    }
    panic!("PocketBase admin auth failed on all endpoints");
}

// --- Test fixture helpers ---

fn find_ffmpeg() -> Option<String> {
    for p in ["ffmpeg", "/usr/bin/ffmpeg", "/usr/local/bin/ffmpeg"] {
        if Command::new(p)
            .arg("-version")
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .is_ok_and(|s| s.success())
        {
            return Some(p.to_string());
        }
    }
    None
}

fn has_yt_dlp() -> bool {
    Command::new("yt-dlp")
        .arg("--version")
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .is_ok_and(|s| s.success())
}

fn generate_test_video(ffmpeg: &str) -> Vec<u8> {
    let dir = std::env::temp_dir().join(format!(
        "atlas-test-video-{}-{}",
        std::process::id(),
        next_id()
    ));
    fs::create_dir_all(&dir).expect("create temp video dir");
    let out_path = dir.join("test.mp4");
    let output = Command::new(ffmpeg)
        .args([
            "-f",
            "lavfi",
            "-i",
            "color=c=blue:s=320x240:d=6",
            "-f",
            "lavfi",
            "-i",
            "anullsrc=r=44100:cl=mono",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-c:a",
            "aac",
            "-shortest",
            "-y",
        ])
        .arg(&out_path)
        .output()
        .expect("run ffmpeg");
    if !output.status.success() {
        panic!(
            "ffmpeg gen failed: {}\n{}{}",
            output.status,
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
    }
    let data = fs::read(&out_path).expect("read generated video");
    let _ = fs::remove_dir_all(&dir);
    if data.is_empty() {
        panic!("generated video is empty");
    }
    data
}

fn generate_test_video_file(tmp_dir: &Path, ffmpeg: &str) -> PathBuf {
    let output_path = tmp_dir.join("test-video.mp4");
    let output = Command::new(ffmpeg)
        .args([
            "-f",
            "lavfi",
            "-i",
            "testsrc=duration=6:size=320x240:rate=15",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=6",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-c:a",
            "aac",
            "-shortest",
            "-y",
        ])
        .arg(&output_path)
        .output()
        .expect("run ffmpeg");
    if !output.status.success() {
        panic!(
            "generate test video: {}\n{}{}",
            output.status,
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
    }
    output_path
}

fn is_mp4(data: &[u8]) -> bool {
    data.len() >= 8 && (&data[4..8] == b"ftyp" || &data[4..8] == b"moov")
}

fn has_mp4_header(data: &[u8]) -> bool {
    data.len() >= 8 && &data[4..8] == b"ftyp"
}

async fn put_chunk(u: &TestUser, upload_id: &str, index: usize, data: Vec<u8>) -> Response {
    client()
        .put(format!("{}/upload/{upload_id}/chunks/{index}", api_url()))
        .header("Authorization", format!("Bearer {}", u.token))
        .header("X-Session-ID", u.session_id.as_str())
        .header("Content-Type", "application/octet-stream")
        .body(data)
        .send()
        .await
        .expect("chunk upload request failed")
}

async fn upload_data(
    u: &TestUser,
    data: &[u8],
    mime: &str,
    file_name: &str,
    file_type: &str,
) -> String {
    let chunk_count = data.len().div_ceil(UPLOAD_CHUNK_SIZE);
    let init_body = json!({
        "total_size": data.len(),
        "chunk_count": chunk_count,
        "mime_type": mime,
        "file_name": file_name,
        "file_type": file_type,
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/init", api_url()),
        Some(init_body),
        u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let init_resp = read_body(resp).await;
    let upload_id = assert_field(&init_resp, "upload_id");

    for i in 0..chunk_count {
        let start = i * UPLOAD_CHUNK_SIZE;
        let end = (start + UPLOAD_CHUNK_SIZE).min(data.len());
        let resp = put_chunk(u, &upload_id, i, data[start..end].to_vec()).await;
        let status = resp.status().as_u16();
        if status != 200 {
            let text = resp.text().await.unwrap_or_default();
            panic!("chunk {i} status {status}: {text}");
        }
    }

    let complete_body = json!({
        "total_size": data.len(),
        "chunk_count": chunk_count,
        "mime_type": mime,
        "file_name": file_name,
        "file_type": file_type,
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/{upload_id}/complete", api_url()),
        Some(complete_body),
        u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let complete_resp = read_body(resp).await;
    assert_field(&complete_resp, "file_id")
}

async fn upload_test_file(
    u: &TestUser,
    data: &[u8],
    mime_type: &str,
    file_type: &str,
    file_name: &str,
) -> String {
    let init_body = json!({
        "total_size": data.len(),
        "chunk_count": 1,
        "mime_type": mime_type,
        "file_name": file_name,
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/init", api_url()),
        Some(init_body),
        u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let init_result = read_body(resp).await;
    let upload_id = assert_field(&init_result, "upload_id");

    let resp = put_chunk(u, &upload_id, 0, data.to_vec()).await;
    let resp = assert_status(resp, 200).await;
    let _ = resp.bytes().await;

    let complete_body = json!({
        "total_size": data.len(),
        "chunk_count": 1,
        "mime_type": mime_type,
        "file_name": file_name,
        "file_type": file_type,
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/{upload_id}/complete", api_url()),
        Some(complete_body),
        u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let complete_result = read_body(resp).await;
    let file_id = assert_field(&complete_result, "file_id");
    println!("uploaded file_id={file_id} size={}", data.len());
    file_id
}

fn derive_key_64(passphrase: &str, salt: &[u8]) -> [u8; 64] {
    let params = Params::new(32768, 2, 4, Some(64)).expect("valid Argon2id params");
    let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
    let mut key = [0u8; 64];
    argon2
        .hash_password_into(passphrase.as_bytes(), salt, &mut key)
        .expect("derive Argon2id key");
    key
}

const V2_MAGIC: &[u8; 8] = b"ATLAS2\0\0";
const V2_HEADER_LEN: usize = 64;
const V2_TAG_LEN: usize = 16;
const V2_NONCE_PREFIX_LEN: usize = 16;

fn decrypt_v2_data(encrypted: &[u8], passphrase: &str) -> Result<Vec<u8>, String> {
    if encrypted.len() < V2_HEADER_LEN {
        return Err(format!(
            "encrypted v2 data too short: {} bytes",
            encrypted.len()
        ));
    }
    if &encrypted[..V2_MAGIC.len()] != V2_MAGIC {
        return Err("invalid v2 magic".to_string());
    }
    if encrypted[V2_MAGIC.len()] != 2 {
        return Err(format!(
            "unsupported encryption version: {}",
            encrypted[V2_MAGIC.len()]
        ));
    }
    if encrypted[V2_MAGIC.len() + 1] != 0 {
        return Err("unsupported v2 flags".to_string());
    }
    let salt = &encrypted[12..28];
    let mut nonce_prefix = [0u8; V2_NONCE_PREFIX_LEN];
    nonce_prefix.copy_from_slice(&encrypted[28..44]);
    let plaintext_size = u64::from_be_bytes(encrypted[44..52].try_into().unwrap());
    let chunk_count = u32::from_be_bytes(encrypted[52..56].try_into().unwrap()) as usize;
    if chunk_count < 1 {
        return Err(format!("invalid chunk count: {chunk_count}"));
    }
    let expected_chunks = if plaintext_size == 0 {
        1
    } else {
        plaintext_size.div_ceil(ENC_CHUNK_SIZE as u64) as usize
    };
    if chunk_count != expected_chunks {
        return Err(format!(
            "chunk count {chunk_count} does not match plaintext size {plaintext_size}"
        ));
    }
    let expected_len =
        V2_HEADER_LEN as u64 + plaintext_size + (chunk_count as u64) * V2_TAG_LEN as u64;
    if encrypted.len() as u64 != expected_len {
        return Err(format!(
            "encrypted size mismatch: got {}, expected {expected_len}",
            encrypted.len()
        ));
    }

    let full_key = derive_key_64(passphrase, salt);
    let cipher = <XChaCha20Poly1305 as chacha20poly1305::KeyInit>::new_from_slice(&full_key[..32])
        .map_err(|_| "invalid XChaCha20-Poly1305 key".to_string())?;
    let header = &encrypted[..V2_HEADER_LEN];

    let mut plaintext = Vec::with_capacity(plaintext_size as usize);
    let mut offset = V2_HEADER_LEN;
    for i in 0..chunk_count {
        let chunk_plain_len = if i + 1 == chunk_count {
            (plaintext_size - (i as u64) * (ENC_CHUNK_SIZE as u64)) as usize
        } else {
            ENC_CHUNK_SIZE
        };
        let ct_len = chunk_plain_len + V2_TAG_LEN;
        if offset + ct_len > encrypted.len() {
            return Err(format!("chunk {i}: encrypted data truncated"));
        }
        let chunk_ct = &encrypted[offset..offset + ct_len];
        let mut nonce = [0u8; 24];
        nonce[..V2_NONCE_PREFIX_LEN].copy_from_slice(&nonce_prefix);
        nonce[V2_NONCE_PREFIX_LEN..].copy_from_slice(&(i as u64).to_be_bytes());
        let mut aad = Vec::with_capacity(V2_HEADER_LEN + 8);
        aad.extend_from_slice(header);
        aad.extend_from_slice(&(i as u64).to_be_bytes());
        let chunk_plain = cipher
            .decrypt(
                XNonce::from_slice(&nonce),
                Payload {
                    msg: chunk_ct,
                    aad: &aad,
                },
            )
            .map_err(|_| format!("chunk {i}: AEAD authentication failed"))?;
        if chunk_plain.len() != chunk_plain_len {
            return Err(format!("chunk {i}: unexpected plaintext size"));
        }
        plaintext.extend_from_slice(&chunk_plain);
        offset += ct_len;
    }
    if plaintext.len() as u64 != plaintext_size {
        return Err("plaintext size mismatch".to_string());
    }
    Ok(plaintext)
}

fn decrypt_data(encrypted: &[u8], passphrase: &str) -> Result<Vec<u8>, String> {
    if encrypted.len() >= V2_MAGIC.len() && &encrypted[..V2_MAGIC.len()] == V2_MAGIC {
        return decrypt_v2_data(encrypted, passphrase);
    }
    if encrypted.len() < 60 {
        return Err(format!(
            "encrypted data too short: {} bytes",
            encrypted.len()
        ));
    }
    let salt = &encrypted[..16];
    let counter_start = u64::from_be_bytes(encrypted[16..24].try_into().unwrap());
    let meta_mac = &encrypted[24..56];
    let chunk_count = u32::from_be_bytes(encrypted[56..60].try_into().unwrap()) as usize;

    let mac_offset = 60;
    let mac_total = chunk_count * 32;
    if encrypted.len() < mac_offset + mac_total {
        return Err(format!(
            "data too short for chunk MACs: {} < {}",
            encrypted.len(),
            mac_offset + mac_total
        ));
    }

    let chunk_macs: Vec<&[u8]> = (0..chunk_count)
        .map(|i| {
            let start = mac_offset + i * 32;
            &encrypted[start..start + 32]
        })
        .collect();

    let ciphertext = &encrypted[mac_offset + mac_total..];

    // Derive key (64 bytes: 32 AES + 32 HMAC).
    let full_key = derive_key_64(passphrase, salt);
    let ct_key = &full_key[..32];
    let hmac_key = &full_key[32..64];

    // Verify meta MAC.
    let mut meta = <Hmac<Sha256> as Mac>::new_from_slice(hmac_key)
        .map_err(|_| "invalid HMAC key".to_string())?;
    meta.update(b"meta");
    for cm in &chunk_macs {
        meta.update(cm);
    }
    meta.verify_slice(meta_mac)
        .map_err(|_| "meta MAC mismatch".to_string())?;

    // Verify each chunk's MAC and decrypt.
    let mut plaintext = vec![0u8; ciphertext.len()];
    let cipher = Aes256::new_from_slice(ct_key).map_err(|_| "invalid AES key".to_string())?;
    let mut offset = 0usize;
    for (i, chunk_mac) in chunk_macs.iter().enumerate() {
        let remaining = ciphertext.len().saturating_sub(offset);
        let sz = remaining.min(ENC_CHUNK_SIZE);
        let chunk_ct = &ciphertext[offset..offset + sz];

        let mut ch = <Hmac<Sha256> as Mac>::new_from_slice(hmac_key)
            .map_err(|_| "invalid HMAC key".to_string())?;
        ch.update(&(i as u32).to_le_bytes());
        ch.update(chunk_ct);
        ch.verify_slice(chunk_mac)
            .map_err(|_| format!("chunk {i}: integrity check failed"))?;

        let global_block_offset = (i as u64) * ((ENC_CHUNK_SIZE / 16) as u64);
        let mut j = 0usize;
        while j < sz {
            let end = (j + 16).min(sz);
            let block_count = counter_start + global_block_offset + (j / 16) as u64;
            let mut counter = [0u8; 16];
            counter[8..].copy_from_slice(&block_count.to_be_bytes());
            cipher.encrypt_block(GenericArray::from_mut_slice(&mut counter));
            for k in j..end {
                plaintext[offset + k] = chunk_ct[k] ^ counter[k - j];
            }
            j += 16;
        }
        offset += sz;
    }

    Ok(plaintext)
}

fn verify_crypto_round_trip(data: &[u8]) {
    let out_dir = Path::new("/tmp/atlas-test-output/TestCryptoRoundTrip");
    fs::create_dir_all(out_dir).expect("create crypto output dir");

    let mut salt = [0u8; 16];
    for (i, b) in salt.iter_mut().enumerate() {
        *b = i as u8;
    }

    let full_key = derive_key_64(PASSPHRASE, &salt);

    let chunk_count = if data.is_empty() {
        1
    } else {
        data.len().div_ceil(ENC_CHUNK_SIZE)
    };
    let nonce_prefix = [0x5au8; V2_NONCE_PREFIX_LEN];

    let mut header = vec![0u8; V2_HEADER_LEN];
    header[..V2_MAGIC.len()].copy_from_slice(V2_MAGIC);
    header[V2_MAGIC.len()] = 2;
    header[12..28].copy_from_slice(&salt);
    header[28..44].copy_from_slice(&nonce_prefix);
    header[44..52].copy_from_slice(&(data.len() as u64).to_be_bytes());
    header[52..56].copy_from_slice(&(chunk_count as u32).to_be_bytes());

    let cipher = <XChaCha20Poly1305 as chacha20poly1305::KeyInit>::new_from_slice(&full_key[..32])
        .expect("create XChaCha20-Poly1305 cipher");
    let mut encrypted = Vec::with_capacity(V2_HEADER_LEN + data.len() + chunk_count * V2_TAG_LEN);
    encrypted.extend_from_slice(&header);
    let mut offset = 0usize;
    for i in 0..chunk_count {
        let chunk_plain_size = (data.len() - offset).min(ENC_CHUNK_SIZE);
        let chunk_plain = &data[offset..offset + chunk_plain_size];
        let mut nonce = [0u8; 24];
        nonce[..V2_NONCE_PREFIX_LEN].copy_from_slice(&nonce_prefix);
        nonce[V2_NONCE_PREFIX_LEN..].copy_from_slice(&(i as u64).to_be_bytes());
        let mut aad = Vec::with_capacity(V2_HEADER_LEN + 8);
        aad.extend_from_slice(&header);
        aad.extend_from_slice(&(i as u64).to_be_bytes());
        let ct = cipher
            .encrypt(
                XNonce::from_slice(&nonce),
                Payload {
                    msg: chunk_plain,
                    aad: &aad,
                },
            )
            .expect("encrypt chunk");
        encrypted.extend_from_slice(&ct);
        offset += chunk_plain_size;
    }

    let enc_path = out_dir.join("test.enc");
    fs::write(&enc_path, &encrypted).expect("write encrypted fixture");
    let enc_read = fs::read(&enc_path).expect("read encrypted fixture");
    let plain = decrypt_data(&enc_read, PASSPHRASE).expect("decrypt round-trip failed");

    if plain.len() != data.len() {
        panic!(
            "round-trip size mismatch: {} vs {}",
            plain.len(),
            data.len()
        );
    }
    assert_eq!(plain, data, "round-trip byte mismatch");

    let out_path = out_dir.join("decrypted.mp4");
    fs::write(&out_path, &plain).expect("write decrypted output");

    if has_mp4_header(&plain) {
        println!("decrypted data has valid mp4 header (ftyp)");
    }

    println!(
        "encrypt/decrypt round-trip verified: {} bytes -> {} bytes on disk -> {} bytes decrypted",
        data.len(),
        encrypted.len(),
        plain.len()
    );
    println!("  salt: {}", hex::encode(salt));
}

// --- Auth Tests ---

#[tokio::test]
async fn test_register_and_login() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    assert!(!u.token.is_empty(), "expected token");
    assert!(!u.user_id.is_empty(), "expected user id");
    assert_eq!(u.tier, "free", "expected tier free");

    let u2 = login_user(&u.email, &u.password).await;
    assert!(!u2.token.is_empty(), "expected token from login");
    assert_eq!(u2.user_id, u.user_id, "user id mismatch");
}

#[tokio::test]
async fn test_register_duplicate_fails() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let body = json!({
        "email": u.email,
        "password": u.password,
        "passwordConfirm": u.password,
    })
    .to_string();
    let resp = client()
        .post(format!("{}/auth/register", api_url()))
        .header("Content-Type", "application/json")
        .body(body)
        .send()
        .await
        .expect("duplicate register request failed");
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "REGISTRATION_FAILED").await;
}

#[tokio::test]
async fn test_login_wrong_password() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let body = json!({"email": u.email, "password": "wrongpass"}).to_string();
    let resp = client()
        .post(format!("{}/auth/login", api_url()))
        .header("Content-Type", "application/json")
        .body(body)
        .send()
        .await
        .expect("login request failed");
    let resp = assert_status(resp, 401).await;
    assert_error_code(resp, "LOGIN_FAILED").await;
}

#[tokio::test]
async fn test_auth_missing_fields() {
    if !integration_enabled() {
        return;
    }
    let cases = [
        (r#"{"password":"pass123"}"#, "/auth/register"),
        (r#"{"email":"x@y.com"}"#, "/auth/register"),
        (r#"{"password":"pass123"}"#, "/auth/login"),
        (r#"{"email":"x@y.com"}"#, "/auth/login"),
    ];
    for (body, path) in cases {
        let resp = client()
            .post(format!("{}{}", api_url(), path))
            .header("Content-Type", "application/json")
            .body(body)
            .send()
            .await
            .expect("auth request failed");
        let resp = assert_status(resp, 400).await;
        assert_error_code(resp, "INVALID_REQUEST").await;
    }
}

#[tokio::test]
async fn test_refresh_token() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request("POST", &format!("{}/auth/refresh", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let data = read_body(resp).await;
    let _ = assert_field(&data, "token");
    if data["user"].is_null() {
        panic!("expected user in refresh response");
    }
    if data["quota"].is_null() {
        panic!("expected quota in refresh response");
    }
}

#[tokio::test]
async fn test_change_password() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let other = login_user(&u.email, &u.password).await;
    let new_password = "newtestpassword";

    let body = json!({
        "current_password": u.password,
        "new_password": new_password,
    })
    .to_string();
    let resp = test_user_request(
        "PUT",
        &format!("{}/auth/password", api_url()),
        Some(body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let data = read_body(resp).await;
    let new_token = assert_field(&data, "token");
    assert_ne!(new_token, u.token, "password change should rotate token");
    assert_eq!(
        data.pointer("/user/id").and_then(Value::as_str),
        Some(u.user_id.as_str())
    );
    assert_eq!(
        data.pointer("/user/tier").and_then(Value::as_str),
        Some(u.tier.as_str())
    );
    assert!(!data["quota"].is_null(), "expected quota");

    // Current session keeps working with the rotated token.
    let mut updated = u.clone();
    updated.token = new_token;
    updated.password = new_password.to_string();
    let resp = test_user_request("GET", &format!("{}/auth/me", api_url()), None, &updated).await;
    let resp = assert_status(resp, 200).await;
    let me = read_body(resp).await;
    assert_field_eq(&me, "id", &u.user_id);

    // Old token is rejected.
    let resp = test_user_request("GET", &format!("{}/auth/me", api_url()), None, &u).await;
    let resp = assert_status(resp, 401).await;
    let _ = read_body(resp).await;

    // Other sessions are revoked.
    let resp = test_user_request("GET", &format!("{}/auth/me", api_url()), None, &other).await;
    let resp = assert_status(resp, 401).await;
    let _ = read_body(resp).await;
    let resp = test_user_request(
        "GET",
        &format!("{}/auth/sessions", api_url()),
        None,
        &updated,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let sessions: Vec<Value> = resp.json().await.expect("decode sessions");
    assert_eq!(sessions.len(), 1, "only current session should remain");
    assert_eq!(
        sessions[0]["id"].as_str(),
        Some(updated.session_id.as_str())
    );

    // Old password no longer logs in; new password does.
    let old_login = client()
        .post(format!("{}/auth/login", api_url()))
        .header("Content-Type", "application/json")
        .body(json!({"email": u.email, "password": u.password}).to_string())
        .send()
        .await
        .expect("old password login request failed");
    let old_login = assert_status(old_login, 401).await;
    assert_error_code(old_login, "LOGIN_FAILED").await;

    let relogged = login_user(&u.email, new_password).await;
    assert_eq!(relogged.user_id, u.user_id);
}

#[tokio::test]
async fn test_change_password_rejects_wrong_current_password() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let body = json!({
        "current_password": "wrongpassword",
        "new_password": "newtestpassword",
    })
    .to_string();
    let resp = test_user_request(
        "PUT",
        &format!("{}/auth/password", api_url()),
        Some(body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 401).await;
    assert_error_code(resp, "INVALID_PASSWORD").await;

    // Existing password still works and session remains valid.
    let _ = login_user(&u.email, &u.password).await;
    let resp = test_user_request("GET", &format!("{}/auth/me", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let _ = read_body(resp).await;
}

#[tokio::test]
async fn test_change_password_validation() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let cases = [
        json!({"current_password": "", "new_password": "newtestpassword"}),
        json!({"current_password": u.password, "new_password": ""}),
        json!({"current_password": u.password, "new_password": "short"}),
        json!({"current_password": u.password, "new_password": "a".repeat(73)}),
        json!({"current_password": u.password, "new_password": u.password}),
        json!({"current_password": "a".repeat(73), "new_password": "newtestpassword"}),
    ];
    for case in cases {
        let resp = test_user_request(
            "PUT",
            &format!("{}/auth/password", api_url()),
            Some(case.to_string()),
            &u,
        )
        .await;
        let resp = assert_status(resp, 400).await;
        assert_error_code(resp, "INVALID_REQUEST").await;
    }

    // Malformed body is rejected without changing the password.
    let resp = test_user_request(
        "PUT",
        &format!("{}/auth/password", api_url()),
        Some("not-json".to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_REQUEST").await;

    let _ = login_user(&u.email, &u.password).await;
}

#[tokio::test]
async fn test_get_me() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request("GET", &format!("{}/auth/me", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let data = read_body(resp).await;
    assert_field_eq(&data, "id", &u.user_id);
    assert_field_eq(&data, "tier", &u.tier);
}

#[tokio::test]
async fn test_get_me_no_auth() {
    if !integration_enabled() {
        return;
    }
    let resp = client()
        .get(format!("{}/auth/me", api_url()))
        .send()
        .await
        .expect("request failed");
    let _ = assert_status(resp, 401).await;
}

#[tokio::test]
async fn test_list_and_revoke_sessions() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request("GET", &format!("{}/auth/sessions", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let sessions: Vec<Value> = resp.json().await.expect("decode sessions");
    if sessions.is_empty() {
        panic!("expected at least 1 session");
    }
    let session_id = sessions[0]["id"]
        .as_str()
        .expect("session id string")
        .to_string();
    let resp = test_user_request(
        "DELETE",
        &format!("{}/auth/sessions/{session_id}", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let data = read_body(resp).await;
    assert_field_eq(&data, "status", "revoked");
}

#[tokio::test]
async fn test_revoke_nonexistent_session() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "DELETE",
        &format!("{}/auth/sessions/nonexistent", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 403).await;
    assert_error_code(resp, "SESSION_NOT_OWNED").await;
}

#[tokio::test]
async fn test_admin_session_approval() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let admin_tok = admin_token().await;

    let resp = test_request(
        "GET",
        &format!("{}/admin/sessions", api_url()),
        None,
        &admin_tok,
        "",
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let sessions: Vec<Value> = resp.json().await.expect("decode admin sessions");
    let pending = sessions
        .iter()
        .find(|s| s["id"].as_str() == Some(u.session_id.as_str()))
        .expect("registered session should be listed");
    assert_eq!(pending["approved"], false, "new session starts unapproved");

    let resp = test_request(
        "POST",
        &format!("{}/admin/sessions/{}/approve", api_url(), u.session_id),
        None,
        &admin_tok,
        "",
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let data = read_body(resp).await;
    assert_eq!(data["approved"], true);

    let resp = test_user_request("GET", &format!("{}/auth/sessions", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let sessions: Vec<Value> = resp.json().await.expect("decode sessions");
    let session = sessions
        .iter()
        .find(|s| s["id"].as_str() == Some(u.session_id.as_str()))
        .expect("session should be listed");
    assert_eq!(session["approved"], true);

    let resp = test_request(
        "DELETE",
        &format!("{}/admin/sessions/{}", api_url(), u.session_id),
        None,
        &admin_tok,
        "",
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let data = read_body(resp).await;
    assert_field_eq(&data, "status", "revoked");
}

#[tokio::test]
async fn test_delete_me() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request("DELETE", &format!("{}/auth/me", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let data = read_body(resp).await;
    assert_field_eq(&data, "status", "deleted");

    let resp = test_user_request("GET", &format!("{}/auth/me", api_url()), None, &u).await;
    let _ = assert_status(resp, 401).await;
}

// --- Upload & Download Tests ---

#[tokio::test]
async fn test_upload_download_round_trip() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let data = b"hello world integration test data".to_vec();
    let total_size = data.len();

    let init_body = json!({
        "total_size": total_size,
        "chunk_count": 1,
        "mime_type": "text/plain",
        "file_name": "test.txt",
        "file_type": "document",
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/init", api_url()),
        Some(init_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let init_resp = read_body(resp).await;
    let upload_id = assert_field(&init_resp, "upload_id");
    assert!(!upload_id.is_empty(), "expected upload_id");

    let resp = put_chunk(&u, &upload_id, 0, data.clone()).await;
    let _ = resp.bytes().await;

    let complete_body = json!({
        "total_size": total_size,
        "chunk_count": 1,
        "mime_type": "text/plain",
        "file_name": "test.txt",
        "file_type": "document",
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/{upload_id}/complete", api_url()),
        Some(complete_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let comp_resp = read_body(resp).await;
    let file_id = assert_field(&comp_resp, "file_id");
    assert!(!file_id.is_empty(), "expected file_id");
    assert_field_eq(&comp_resp, "filename", "test.txt");
    assert_eq!(
        assert_field(&comp_resp, "size"),
        total_size.to_string(),
        "unexpected size"
    );
    if comp_resp["quota"].is_null() {
        panic!("expected quota in response");
    }

    let resp = test_user_request("GET", &format!("{}/files/{file_id}", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let ct = resp
        .headers()
        .get("content-type")
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
        .to_string();
    assert_eq!(ct, "text/plain", "expected Content-Type text/plain");
    let disp = resp
        .headers()
        .get("content-disposition")
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
        .to_string();
    assert!(
        disp.contains("test.txt"),
        "Content-Disposition missing filename: {disp}"
    );
    let downloaded = resp.bytes().await.expect("read downloaded data");
    assert_eq!(
        downloaded.as_ref(),
        data.as_slice(),
        "downloaded data mismatch"
    );
    assert_eq!(downloaded.len(), total_size, "downloaded size mismatch");
}

#[tokio::test]
async fn test_upload_missing_auth() {
    if !integration_enabled() {
        return;
    }
    let resp = client()
        .post(format!("{}/upload/init", api_url()))
        .header("Content-Type", "application/json")
        .body(r#"{"total_size":1,"chunk_count":1}"#)
        .send()
        .await
        .expect("request failed");
    let _ = assert_status(resp, 401).await;
}

#[tokio::test]
async fn test_download_nonexistent_file() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp =
        test_user_request("GET", &format!("{}/files/nonexistent", api_url()), None, &u).await;
    let _ = assert_status(resp, 404).await;
}

#[tokio::test]
async fn test_thumbnail_not_found() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "GET",
        &format!("{}/thumbnails/nonexistent", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "FILE_NOT_FOUND").await;
}

#[tokio::test]
async fn test_upload_quota_exceeded() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let init_body = r#"{"total_size":99999999999,"chunk_count":1,"mime_type":"text/plain","file_name":"big.txt","file_type":"document"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/init", api_url()),
        Some(init_body.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 413).await;
    assert_error_code(resp, "QUOTA_EXCEEDED_UPLOAD").await;
}

// --- Folder Tests ---

#[tokio::test]
async fn test_create_and_list_folders() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;

    let create_body = r#"{"name":"test-root-folder"}"#.to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(create_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let folder = read_body(resp).await;
    let folder_id = assert_field(&folder, "id");
    assert!(!folder_id.is_empty(), "expected folder id");
    assert_field_eq(&folder, "name", "test-root-folder");

    let resp = test_user_request("GET", &format!("{}/folders", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let folders: Vec<Value> = resp.json().await.expect("decode folders");
    let found = folders
        .iter()
        .any(|f| f["id"].as_str() == Some(folder_id.as_str()));
    assert!(found, "created folder not found in list");

    let sub_body = json!({"name": "sub-folder", "parent_id": folder_id}).to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(sub_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let sub_folder = read_body(resp).await;
    assert_field_eq(&sub_folder, "parent_id", &folder_id);

    let resp = test_user_request(
        "GET",
        &format!("{}/folders/{folder_id}", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let contents = read_body(resp).await;
    let sub_count = contents["folders"].as_array().map_or(0, Vec::len);
    assert_eq!(sub_count, 1, "expected 1 sub-folder");
}

#[tokio::test]
async fn test_folder_empty_name_fails() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(r#"{"name":""}"#.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "FOLDER_NAME_REQUIRED").await;
}

#[tokio::test]
async fn test_update_folder_rename() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(r#"{"name":"old-name"}"#.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let folder = read_body(resp).await;
    let folder_id = assert_field(&folder, "id");

    let resp = test_user_request(
        "PUT",
        &format!("{}/folders/{folder_id}", api_url()),
        Some(r#"{"name":"new-name"}"#.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let updated = read_body(resp).await;
    assert_field_eq(&updated, "name", "new-name");
}

#[tokio::test]
async fn test_delete_folder_recursive() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(r#"{"name":"parent"}"#.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let parent = read_body(resp).await;
    let parent_id = assert_field(&parent, "id");

    let sub_body = json!({"name": "child", "parent_id": parent_id}).to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(sub_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let _ = resp.bytes().await;

    let resp = test_user_request(
        "DELETE",
        &format!("{}/folders/{parent_id}", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let _ = resp.bytes().await;

    let resp = test_user_request("GET", &format!("{}/folders", api_url()), None, &u).await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "NO_FOLDERS").await;
}

#[tokio::test]
async fn test_get_nonexistent_folder() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "GET",
        &format!("{}/folders/nonexistent", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "FOLDER_NOT_FOUND").await;
}

// --- Share Tests ---

#[tokio::test]
async fn test_create_and_access_share() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(r#"{"name":"shared-folder"}"#.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let folder = read_body(resp).await;
    let folder_id = assert_field(&folder, "id");

    let share_body = json!({
        "resource_type": "folder",
        "resource_id": folder_id,
        "permission": "view",
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/shares", api_url()),
        Some(share_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let share = read_body(resp).await;
    let share_id = assert_field(&share, "id");
    let share_token = assert_field(&share, "token");
    assert!(!share_id.is_empty(), "expected share id");
    assert!(!share_token.is_empty(), "expected share token");
    assert_field_eq(&share, "resource_type", "folder");
    assert_field_eq(&share, "permission", "view");

    let resp = test_request(
        "GET",
        &format!("{}/shares/{share_token}", api_url()),
        None,
        "",
        "",
    )
    .await;
    let _ = assert_status(resp, 200).await;
}

#[tokio::test]
async fn test_access_nonexistent_share() {
    if !integration_enabled() {
        return;
    }
    let resp = client()
        .get(format!("{}/shares/nonexistent-token", api_url()))
        .send()
        .await
        .expect("request failed");
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "SHARE_NOT_FOUND").await;
}

#[tokio::test]
async fn test_create_share_invalid_resource_type() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let share_body = r#"{"resource_type":"invalid","resource_id":"xxx","permission":"view"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/shares", api_url()),
        Some(share_body.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_RESOURCE_TYPE").await;
}

#[tokio::test]
async fn test_create_share_invalid_permission() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let share_body = r#"{"resource_type":"file","resource_id":"xxx","permission":"admin"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/shares", api_url()),
        Some(share_body.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_PERMISSION").await;
}

#[tokio::test]
async fn test_revoke_share() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(r#"{"name":"revoke-test"}"#.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let folder = read_body(resp).await;
    let folder_id = assert_field(&folder, "id");

    let share_body = json!({
        "resource_type": "folder",
        "resource_id": folder_id,
        "permission": "view",
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/shares", api_url()),
        Some(share_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let share = read_body(resp).await;
    let share_id = assert_field(&share, "id");

    let resp = test_user_request(
        "DELETE",
        &format!("{}/shares/{share_id}", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let result = read_body(resp).await;
    assert_field_eq(&result, "status", "revoked");
}

// --- Admin Endpoints ---

#[tokio::test]
async fn test_admin_stats() {
    if !integration_enabled() {
        return;
    }
    let token = admin_token().await;
    let resp = test_request(
        "GET",
        &format!("{}/admin/stats", api_url()),
        None,
        &token,
        "",
    )
    .await;
    let _ = assert_status(resp, 200).await;
}

#[tokio::test]
async fn test_admin_stats_no_auth() {
    if !integration_enabled() {
        return;
    }
    let resp = client()
        .get(format!("{}/admin/stats", api_url()))
        .send()
        .await
        .expect("request failed");
    let _ = assert_status(resp, 401).await;
}

#[tokio::test]
async fn test_admin_get_and_set_quota() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let admin_tok = admin_token().await;

    let resp = test_request(
        "GET",
        &format!("{}/admin/users/{}/quota", api_url(), u.user_id),
        None,
        &admin_tok,
        "",
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let quota = read_body(resp).await;
    assert_field_eq(&quota, "user_id", &u.user_id);

    let resp = test_request(
        "PUT",
        &format!("{}/admin/users/{}/quota", api_url(), u.user_id),
        Some(r#"{"quota_bytes":999999999}"#.to_string()),
        &admin_tok,
        "",
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let _ = resp.bytes().await;

    let resp = test_request(
        "GET",
        &format!("{}/admin/users/{}/quota", api_url(), u.user_id),
        None,
        &admin_tok,
        "",
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let updated = read_body(resp).await;
    assert_field_eq(&updated, "quota_bytes", "999999999");
}

#[tokio::test]
async fn test_admin_set_quota_negative_fails() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let admin_tok = admin_token().await;
    let resp = test_request(
        "PUT",
        &format!("{}/admin/users/{}/quota", api_url(), u.user_id),
        Some(r#"{"quota_bytes":-1}"#.to_string()),
        &admin_tok,
        "",
    )
    .await;
    let _ = assert_status(resp, 400).await;
}

#[tokio::test]
async fn test_admin_set_tier() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let admin_tok = admin_token().await;

    let resp = test_request(
        "PUT",
        &format!("{}/admin/users/{}/tier", api_url(), u.user_id),
        Some(r#"{"tier":"pro"}"#.to_string()),
        &admin_tok,
        "",
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let result = read_body(resp).await;
    assert_field_eq(&result, "tier", "pro");

    let u2 = login_user(&u.email, &u.password).await;
    assert_eq!(u2.tier, "pro", "expected tier pro on login");
}

#[tokio::test]
async fn test_admin_cleanup() {
    if !integration_enabled() {
        return;
    }
    let admin_tok = admin_token().await;
    let resp = test_request(
        "POST",
        &format!("{}/admin/cleanup", api_url()),
        None,
        &admin_tok,
        "",
    )
    .await;
    let _ = assert_status(resp, 200).await;
}

// --- File Delete / Restore Tests ---

#[tokio::test]
async fn test_upload_and_delete_file() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let init_body = r#"{"total_size":5,"chunk_count":1,"mime_type":"text/plain","file_name":"delete-me.txt","file_type":"document"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/init", api_url()),
        Some(init_body.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let init_resp = read_body(resp).await;
    let upload_id = assert_field(&init_resp, "upload_id");

    let resp = put_chunk(&u, &upload_id, 0, b"hello".to_vec()).await;
    let resp = assert_status(resp, 200).await;
    let _ = resp.bytes().await;

    let complete_body = r#"{"total_size":5,"chunk_count":1,"mime_type":"text/plain","file_name":"delete-me.txt","file_type":"document"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/{upload_id}/complete", api_url()),
        Some(complete_body.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let comp_resp = read_body(resp).await;
    let file_id = assert_field(&comp_resp, "file_id");

    let resp = test_user_request(
        "DELETE",
        &format!("{}/files/{file_id}", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let del_result = read_body(resp).await;
    assert_field_eq(&del_result, "status", "deleted");

    let resp = test_user_request("GET", &format!("{}/files/{file_id}", api_url()), None, &u).await;
    let _ = assert_status(resp, 404).await;
}

#[tokio::test]
async fn test_upload_restore_file() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let init_body = r#"{"total_size":5,"chunk_count":1,"mime_type":"text/plain","file_name":"restore-me.txt","file_type":"document"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/init", api_url()),
        Some(init_body.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let init_resp = read_body(resp).await;
    let upload_id = assert_field(&init_resp, "upload_id");

    let resp = put_chunk(&u, &upload_id, 0, b"hello".to_vec()).await;
    let resp = assert_status(resp, 200).await;
    let _ = resp.bytes().await;

    let complete_body = r#"{"total_size":5,"chunk_count":1,"mime_type":"text/plain","file_name":"restore-me.txt","file_type":"document"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/{upload_id}/complete", api_url()),
        Some(complete_body.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let comp_resp = read_body(resp).await;
    let file_id = assert_field(&comp_resp, "file_id");

    let _ = test_user_request(
        "DELETE",
        &format!("{}/files/{file_id}", api_url()),
        None,
        &u,
    )
    .await;

    let resp = test_user_request(
        "POST",
        &format!("{}/files/{file_id}/restore", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let restore_result = read_body(resp).await;
    assert_field_eq(&restore_result, "status", "restored");

    let resp = test_user_request("GET", &format!("{}/files/{file_id}", api_url()), None, &u).await;
    let _ = assert_status(resp, 200).await;
}

#[tokio::test]
async fn test_restore_nonexistent_file() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "POST",
        &format!("{}/files/nonexistent/restore", api_url()),
        None,
        &u,
    )
    .await;
    let _ = assert_status(resp, 404).await;
}

#[tokio::test]
async fn test_list_files_requires_auth() {
    if !integration_enabled() {
        return;
    }
    let resp = client()
        .get(format!("{}/files", api_url()))
        .send()
        .await
        .expect("request failed");
    let _ = assert_status(resp, 401).await;
}

#[tokio::test]
async fn test_list_files_empty() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request("GET", &format!("{}/files", api_url()), None, &u).await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "NO_FILES").await;
}

#[tokio::test]
async fn test_list_files_returns_all_user_files_and_excludes_deleted() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let other = register_user().await;
    let file_a = upload_data(&u, b"hello", "text/plain", "a.txt", "document").await;
    let file_b = upload_data(&u, b"world", "text/plain", "b.txt", "document").await;
    let other_file = upload_data(&other, b"secret", "text/plain", "c.txt", "document").await;

    let resp = test_user_request("GET", &format!("{}/files", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let files = read_body(resp).await;
    let ids: Vec<String> = files
        .as_array()
        .expect("expected files array")
        .iter()
        .filter_map(|f| f.get("id").and_then(Value::as_str).map(str::to_string))
        .collect();
    assert!(ids.contains(&file_a), "expected file_a in listing: {ids:?}");
    assert!(ids.contains(&file_b), "expected file_b in listing: {ids:?}");
    assert!(
        !ids.contains(&other_file),
        "other user's file must not be listed"
    );

    let resp =
        test_user_request("DELETE", &format!("{}/files/{file_a}", api_url()), None, &u).await;
    let _ = assert_status(resp, 200).await;

    let resp = test_user_request("GET", &format!("{}/files", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let files = read_body(resp).await;
    let ids: Vec<String> = files
        .as_array()
        .expect("expected files array")
        .iter()
        .filter_map(|f| f.get("id").and_then(Value::as_str).map(str::to_string))
        .collect();
    assert!(
        !ids.contains(&file_a),
        "deleted file must be excluded: {ids:?}"
    );
    assert!(ids.contains(&file_b), "expected file_b in listing: {ids:?}");
}

#[tokio::test]
async fn test_download_requests_requires_auth() {
    if !integration_enabled() {
        return;
    }
    let resp = client()
        .get(format!("{}/downloads/requests", api_url()))
        .send()
        .await
        .expect("request failed");
    let _ = assert_status(resp, 401).await;
}

#[tokio::test]
async fn test_download_requests_empty() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "GET",
        &format!("{}/downloads/requests", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "NO_DOWNLOAD_REQUESTS").await;
}

#[tokio::test]
async fn test_download_requests_records_outcome_without_passphrase() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let passphrase = "secret-passphrase-for-history-test";
    let body = json!({
        "url": "http://127.0.0.1/private.mp4",
        "passphrase": passphrase,
    })
    .to_string();
    let resp = test_user_request("POST", &format!("{}/downloads", api_url()), Some(body), &u).await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "URL_NOT_ALLOWED").await;

    let resp = test_user_request(
        "GET",
        &format!("{}/downloads/requests", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let raw = resp.text().await.expect("read requests body");
    assert!(
        !raw.contains(passphrase),
        "passphrase must never be stored in request history"
    );
    let requests: Value = serde_json::from_str(&raw).expect("decode requests array");
    let arr = requests.as_array().expect("expected requests array");
    let record = arr
        .iter()
        .find(|r| r.get("url").and_then(Value::as_str) == Some("http://127.0.0.1/private.mp4"))
        .expect("expected failed request record");
    assert_field_eq(record, "status", "failed");
    assert_field_eq(record, "error_code", "URL_NOT_ALLOWED");
    assert_field_eq(record, "format", "bv*+ba/b");
}

#[tokio::test]
async fn test_vault_requires_auth() {
    if !integration_enabled() {
        return;
    }
    for (method, path) in [
        ("GET", "/vault"),
        ("POST", "/vault"),
        ("PUT", "/vault"),
        ("GET", "/vault/keys"),
        ("PUT", "/vault/keys/qp97evujauyrpvy"),
        ("DELETE", "/vault/keys/qp97evujauyrpvy"),
    ] {
        let resp = test_request(method, &format!("{}{}", api_url(), path), None, "", "").await;
        let _ = assert_status(resp, 401).await;
    }
}

#[tokio::test]
async fn test_vault_create_update_and_get() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request("GET", &format!("{}/vault", api_url()), None, &u).await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "VAULT_NOT_FOUND").await;

    let body = json!({
        "kdf": "argon2id",
        "kdf_salt": "11".repeat(16),
        "kdf_memory_kb": 32768,
        "kdf_iterations": 2,
        "kdf_parallelism": 4,
        "wrapped_vault_key": "22".repeat(48),
        "wrap_nonce": "33".repeat(24),
    })
    .to_string();
    let resp = test_user_request("POST", &format!("{}/vault", api_url()), Some(body), &u).await;
    let resp = assert_status(resp, 201).await;
    let created = read_body(resp).await;
    assert_field_eq(&created, "user_id", &u.user_id);
    assert_field_eq(&created, "wrapped_vault_key", &"22".repeat(48));

    let again = json!({
        "kdf": "argon2id",
        "kdf_salt": "11".repeat(16),
        "kdf_memory_kb": 32768,
        "kdf_iterations": 2,
        "kdf_parallelism": 4,
        "wrapped_vault_key": "22".repeat(48),
        "wrap_nonce": "33".repeat(24),
    })
    .to_string();
    let resp = test_user_request("POST", &format!("{}/vault", api_url()), Some(again), &u).await;
    let resp = assert_status(resp, 409).await;
    assert_error_code(resp, "VAULT_EXISTS").await;

    let malformed = json!({
        "kdf": "argon2id",
        "kdf_salt": "not-hex",
        "kdf_memory_kb": 32768,
        "kdf_iterations": 2,
        "kdf_parallelism": 4,
        "wrapped_vault_key": "22".repeat(48),
        "wrap_nonce": "33".repeat(24),
    })
    .to_string();
    let resp = test_user_request("PUT", &format!("{}/vault", api_url()), Some(malformed), &u).await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_REQUEST").await;

    let update = json!({
        "kdf": "argon2id",
        "kdf_salt": "44".repeat(16),
        "kdf_memory_kb": 65536,
        "kdf_iterations": 3,
        "kdf_parallelism": 1,
        "wrapped_vault_key": "55".repeat(48),
        "wrap_nonce": "66".repeat(24),
        "recovery_wrapped_key": "77".repeat(48),
        "recovery_nonce": "88".repeat(24),
    })
    .to_string();
    let resp = test_user_request("PUT", &format!("{}/vault", api_url()), Some(update), &u).await;
    let resp = assert_status(resp, 200).await;
    let updated = read_body(resp).await;
    assert_field_eq(&updated, "wrapped_vault_key", &"55".repeat(48));
    assert_field_eq(&updated, "recovery_wrapped_key", &"77".repeat(48));

    let resp = test_user_request("GET", &format!("{}/vault", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let fetched = read_body(resp).await;
    assert_field_eq(&fetched, "kdf_salt", &"44".repeat(16));
    assert_eq!(
        fetched.get("kdf_memory_kb").and_then(Value::as_i64),
        Some(65536)
    );
}

#[tokio::test]
async fn test_vault_file_keys_roundtrip_and_isolation() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let other = register_user().await;
    let file_id = upload_data(&u, b"vault key test", "text/plain", "vault.txt", "document").await;

    let resp = test_user_request("GET", &format!("{}/vault/keys", api_url()), None, &u).await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "NO_FILE_KEYS").await;

    let key_body = json!({
        "key_type": "passphrase",
        "wrapped_key": "ab".repeat(48),
        "nonce": "cd".repeat(24),
    })
    .to_string();
    let resp = test_user_request(
        "PUT",
        &format!("{}/vault/keys/{}", api_url(), file_id),
        Some(key_body.clone()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let created = read_body(resp).await;
    assert_field_eq(&created, "file_id", &file_id);
    assert_field_eq(&created, "key_type", "passphrase");

    let updated_body = json!({
        "key_type": "passphrase",
        "wrapped_key": "ef".repeat(48),
        "nonce": "12".repeat(24),
    })
    .to_string();
    let resp = test_user_request(
        "PUT",
        &format!("{}/vault/keys/{}", api_url(), file_id),
        Some(updated_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let updated = read_body(resp).await;
    assert_field_eq(&updated, "wrapped_key", &"ef".repeat(48));

    // Another user cannot attach a key to a file they do not own.
    let resp = test_user_request(
        "PUT",
        &format!("{}/vault/keys/{}", api_url(), file_id),
        Some(key_body),
        &other,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "FILE_NOT_FOUND").await;

    let resp = test_user_request("GET", &format!("{}/vault/keys", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let keys = read_body(resp).await;
    let arr = keys.as_array().expect("expected keys array");
    assert_eq!(arr.len(), 1);
    assert_field_eq(&arr[0], "file_id", &file_id);

    let resp = test_user_request(
        "DELETE",
        &format!("{}/vault/keys/{}", api_url(), file_id),
        None,
        &u,
    )
    .await;
    let _ = assert_status(resp, 200).await;
    let resp = test_user_request(
        "DELETE",
        &format!("{}/vault/keys/{}", api_url(), file_id),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "FILE_KEY_NOT_FOUND").await;
}

#[tokio::test]
async fn test_rate_limit_exceeded() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let mut limited = false;
    for _ in 0..100 {
        let resp = test_user_request("GET", &format!("{}/auth/me", api_url()), None, &u).await;
        if resp.status().as_u16() == 429 {
            limited = true;
            let _ = resp.bytes().await;
            break;
        }
        let _ = resp.bytes().await;
    }
    println!("rate limit hit: {limited}");
}

#[tokio::test]
async fn test_mime_validation() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let body = r#"{"total_size":10,"chunk_count":1,"mime_type":"application/x-unknown","file_name":"bad.txt","file_type":"document"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/init", api_url()),
        Some(body.to_string()),
        &u,
    )
    .await;
    let _ = assert_status(resp, 400).await;
}

#[tokio::test]
async fn test_input_length_validation() {
    if !integration_enabled() {
        return;
    }
    let long_email = format!("{}@test.com", "a".repeat(255));
    let body = json!({
        "email": long_email,
        "password": "test123456",
        "passwordConfirm": "test123456",
    })
    .to_string();
    let resp = client()
        .post(format!("{}/auth/register", api_url()))
        .header("Content-Type", "application/json")
        .body(body)
        .send()
        .await
        .expect("register request failed");
    let _ = assert_status(resp, 400).await;
}

#[tokio::test]
async fn test_security_headers() {
    if !integration_enabled() {
        return;
    }
    let resp = client()
        .get(format!("{}/auth/me", api_url()))
        .send()
        .await
        .expect("request failed");
    let headers = resp.headers().clone();
    let expected = [
        "strict-transport-security",
        "content-security-policy",
        "x-content-type-options",
        "x-frame-options",
        "x-xss-protection",
        "referrer-policy",
        "permissions-policy",
    ];
    for header in expected {
        let present = headers
            .get(header)
            .and_then(|v| v.to_str().ok())
            .is_some_and(|v| !v.is_empty());
        if !present {
            panic!("missing security header: {header}");
        }
    }
}

// --- Folder Share Tests ---

#[tokio::test]
async fn test_folder_share_and_list_shared() {
    if !integration_enabled() {
        return;
    }
    let owner = register_user().await;
    let guest = register_user().await;

    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(r#"{"name":"shared"}"#.to_string()),
        &owner,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let folder = read_body(resp).await;
    let folder_id = assert_field(&folder, "id");

    let resp = test_user_request("GET", &format!("{}/folders", api_url()), None, &owner).await;
    let resp = assert_status(resp, 200).await;
    let owner_folders: Vec<Value> = resp.json().await.expect("decode owner folders");
    if owner_folders.len() != 1 {
        panic!("owner expected 1 folder, got {}", owner_folders.len());
    }

    let resp = test_user_request("GET", &format!("{}/folders", api_url()), None, &guest).await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "NO_FOLDERS").await;

    let resp = test_user_request(
        "GET",
        &format!("{}/folders/shared", api_url()),
        None,
        &guest,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "NO_SHARED_FOLDERS").await;

    let share_body = json!({
        "user_id": guest.user_id,
        "permission": "view",
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/folders/{folder_id}/share", api_url()),
        Some(share_body),
        &owner,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let perm = read_body(resp).await;
    let perm_id = assert_field(&perm, "id");
    assert!(!perm_id.is_empty(), "expected permission id");

    let resp = test_user_request(
        "GET",
        &format!("{}/folders/shared", api_url()),
        None,
        &guest,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let shared_after: Vec<Value> = resp.json().await.expect("decode shared folders");
    if shared_after.len() != 1 {
        panic!("guest expected 1 shared folder, got {}", shared_after.len());
    }
    assert_eq!(shared_after[0]["id"].as_str(), Some(folder_id.as_str()));

    let resp = test_user_request("GET", &format!("{}/folders", api_url()), None, &guest).await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "NO_FOLDERS").await;

    let resp = test_user_request("GET", &format!("{}/folders", api_url()), None, &owner).await;
    let resp = assert_status(resp, 200).await;
    let owner_folders: Vec<Value> = resp.json().await.expect("decode owner folders");
    if owner_folders.len() != 1 {
        panic!("owner expected 1 folder, got {}", owner_folders.len());
    }
}

#[tokio::test]
async fn test_get_shared_folder() {
    if !integration_enabled() {
        return;
    }
    let owner = register_user().await;
    let guest = register_user().await;

    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(r#"{"name":"accessible"}"#.to_string()),
        &owner,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let folder = read_body(resp).await;
    let folder_id = assert_field(&folder, "id");

    let resp = test_user_request(
        "GET",
        &format!("{}/folders/{folder_id}", api_url()),
        None,
        &guest,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    let _ = resp.bytes().await;

    let share_body = json!({
        "user_id": guest.user_id,
        "permission": "view",
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/folders/{folder_id}/share", api_url()),
        Some(share_body),
        &owner,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let _ = resp.bytes().await;

    let resp = test_user_request(
        "GET",
        &format!("{}/folders/{folder_id}", api_url()),
        None,
        &guest,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let result = read_body(resp).await;
    if result["folder"].is_null() {
        panic!("expected folder object");
    }
}

#[tokio::test]
async fn test_revoke_folder_share() {
    if !integration_enabled() {
        return;
    }
    let owner = register_user().await;
    let guest = register_user().await;

    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(r#"{"name":"revokable"}"#.to_string()),
        &owner,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let folder = read_body(resp).await;
    let folder_id = assert_field(&folder, "id");

    let share_body = json!({
        "user_id": guest.user_id,
        "permission": "view",
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/folders/{folder_id}/share", api_url()),
        Some(share_body),
        &owner,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let _ = resp.bytes().await;

    let resp = test_user_request(
        "GET",
        &format!("{}/folders/{folder_id}", api_url()),
        None,
        &guest,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let _ = resp.bytes().await;

    let resp = test_user_request(
        "DELETE",
        &format!(
            "{}/folders/{folder_id}/share?user_id={}",
            api_url(),
            guest.user_id
        ),
        None,
        &owner,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let _ = resp.bytes().await;

    let resp = test_user_request(
        "GET",
        &format!("{}/folders/{folder_id}", api_url()),
        None,
        &guest,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    let _ = resp.bytes().await;

    let resp = test_user_request(
        "GET",
        &format!("{}/folders/shared", api_url()),
        None,
        &guest,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "NO_SHARED_FOLDERS").await;
}

// --- Download URL Tests ---

#[tokio::test]
async fn test_download_url_requires_auth() {
    if !integration_enabled() {
        return;
    }
    let resp = client()
        .post(format!("{}/downloads", api_url()))
        .header("Content-Type", "application/json")
        .body(r#"{"url":"https://example.com/video.mp4"}"#)
        .send()
        .await
        .expect("request failed");
    let _ = assert_status(resp, 401).await;
}

#[tokio::test]
async fn test_download_url_empty_body() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "POST",
        &format!("{}/downloads", api_url()),
        Some("{}".to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_REQUEST").await;
}

#[tokio::test]
async fn test_download_url_missing_url() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "POST",
        &format!("{}/downloads", api_url()),
        Some(r#"{"url":""}"#.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_REQUEST").await;
}

#[tokio::test]
async fn test_download_url_invalid_url() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let body =
        r#"{"url":"https://invalid.example.com/nonexistent","passphrase":"test-passphrase-123"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/downloads", api_url()),
        Some(body.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "DOWNLOAD_FAILED").await;
}

#[tokio::test]
async fn test_download_url_generated_passphrase() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let body = r#"{"url":"https://invalid.example.com/nonexistent"}"#;
    let resp = test_user_request(
        "POST",
        &format!("{}/downloads", api_url()),
        Some(body.to_string()),
        &u,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "DOWNLOAD_FAILED").await;
}

#[tokio::test]
async fn test_download_url_real_url() {
    if !integration_enabled() {
        return;
    }
    let Some(download_url) = test_download_url() else {
        return;
    };
    if !has_yt_dlp() {
        return;
    }
    let u = register_user().await;
    let passphrase = "my-test-passphrase";
    let body = json!({
        "url": download_url,
        "passphrase": passphrase,
    })
    .to_string();
    let resp = test_user_request("POST", &format!("{}/downloads", api_url()), Some(body), &u).await;
    let status = resp.status().as_u16();
    if status != 201 {
        let text = resp.text().await.unwrap_or_default();
        panic!("expected 201, got {status}: {text}");
    }
    let result = read_body(resp).await;
    let file_id = assert_field(&result, "file_id");
    let salt = assert_field(&result, "salt");
    let got_passphrase = assert_field(&result, "passphrase");
    let mime_type = assert_field(&result, "mime_type");
    let size = result
        .get("size")
        .and_then(Value::as_i64)
        .unwrap_or_default();
    assert!(!file_id.is_empty(), "expected non-empty file_id");
    assert!(!salt.is_empty(), "expected non-empty salt");
    assert_eq!(got_passphrase, passphrase, "expected passphrase");
    assert!(!mime_type.is_empty(), "expected non-empty mime_type");
    assert!(size > 0, "expected positive size");

    let resp2 = test_user_request("GET", &format!("{}/files/{file_id}", api_url()), None, &u).await;
    let resp2 = assert_status(resp2, 200).await;
    let content_type = resp2
        .headers()
        .get("content-type")
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
        .to_string();
    assert!(!content_type.is_empty(), "expected Content-Type header");
    let _ = resp2.bytes().await;

    // Verify thumbnail was generated internally (optional).
    let resp3 = test_user_request(
        "GET",
        &format!("{}/thumbnails/{file_id}", api_url()),
        None,
        &u,
    )
    .await;
    if resp3.status().as_u16() == 200 {
        let thumb_data = resp3.bytes().await.unwrap_or_default();
        println!("video thumbnail: {} bytes", thumb_data.len());
    } else {
        println!(
            "note: video thumbnail not available (status={})",
            resp3.status().as_u16()
        );
    }
}

#[tokio::test]
async fn test_download_song() {
    if !integration_enabled() {
        return;
    }
    let Some(download_url) = test_download_url() else {
        return;
    };
    if !has_yt_dlp() {
        return;
    }
    let u = register_user().await;
    let passphrase = "atlas-test-song-passphrase";
    let body = json!({
        "url": download_url,
        "passphrase": passphrase,
        "format": "bestaudio",
    })
    .to_string();
    let resp = test_user_request("POST", &format!("{}/downloads", api_url()), Some(body), &u).await;
    let status = resp.status().as_u16();
    if status != 201 {
        let text = resp.text().await.unwrap_or_default();
        panic!("expected 201, got {status}: {text}");
    }
    let result = read_body(resp).await;
    let file_id = assert_field(&result, "file_id");
    let salt = assert_field(&result, "salt");
    let got_passphrase = assert_field(&result, "passphrase");
    let file_name = assert_field(&result, "file_name");
    let mime_type = assert_field(&result, "mime_type");
    let file_type = assert_field(&result, "file_type");
    let size = result
        .get("size")
        .and_then(Value::as_i64)
        .unwrap_or_default();

    assert!(!file_id.is_empty(), "expected non-empty file_id");
    assert!(!salt.is_empty(), "expected non-empty salt");
    assert_eq!(got_passphrase, passphrase, "expected passphrase");
    assert!(!file_name.is_empty(), "expected non-empty file_name");
    assert_eq!(mime_type, "audio/mpeg", "expected audio/mpeg");
    assert_eq!(file_type, "audio", "expected file_type audio");
    assert!(
        file_name.ends_with(".mp3"),
        "expected .mp3 file_name, got {file_name:?}"
    );
    assert!(size > 0, "expected positive size");

    println!("song: file_id={file_id} file_name={file_name} mime={mime_type} size={size}");

    let resp2 = test_user_request("GET", &format!("{}/files/{file_id}", api_url()), None, &u).await;
    let resp2 = assert_status(resp2, 200).await;
    let content_type = resp2
        .headers()
        .get("content-type")
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
        .to_string();
    assert!(!content_type.is_empty(), "expected Content-Type header");
    let enc_data = resp2.bytes().await.expect("read encrypted song");

    let plain = decrypt_data(&enc_data, passphrase).expect("decrypt song");
    assert!(!plain.is_empty(), "decrypted song is empty");

    let output_dir = Path::new("/tmp/atlas-test-output/TestDownloadSong");
    fs::create_dir_all(output_dir).expect("create song output dir");
    let out_path = output_dir.join(&file_name);
    fs::write(&out_path, &plain).expect("write decrypted song");
    println!(
        "decrypted song written to {} ({} bytes)",
        out_path.display(),
        plain.len()
    );

    if plain.len() < 3 || &plain[..3] != b"ID3" {
        println!("note: decrypted mp3 does not start with ID3 header (still may be valid mp3)");
    }

    // Verify thumbnail was generated internally (optional).
    let resp3 = test_user_request(
        "GET",
        &format!("{}/thumbnails/{file_id}", api_url()),
        None,
        &u,
    )
    .await;
    if resp3.status().as_u16() == 200 {
        let thumb_data = resp3.bytes().await.unwrap_or_default();
        if !thumb_data.is_empty() {
            println!("thumbnail: {} bytes", thumb_data.len());
            let thumb_path = output_dir.join("thumbnail.jpg");
            let _ = fs::write(&thumb_path, &thumb_data);
        }
    } else {
        println!(
            "note: thumbnail not available (status={})",
            resp3.status().as_u16()
        );
    }
}

// --- Video Tests ---

#[tokio::test]
async fn test_video_upload_and_thumbnail() {
    if !integration_enabled() {
        return;
    }
    let Some(ffmpeg) = find_ffmpeg() else {
        return;
    };
    let video_data = generate_test_video(&ffmpeg);
    let u = register_user().await;
    let file_id = upload_data(&u, &video_data, "video/mp4", "test-video.mp4", "video").await;
    assert!(!file_id.is_empty(), "expected file_id");

    let resp = test_user_request(
        "GET",
        &format!("{}/thumbnails/{file_id}", api_url()),
        None,
        &u,
    )
    .await;
    let status = resp.status().as_u16();
    if status == 200 {
        let thumb_data = resp.bytes().await.unwrap_or_default();
        println!("video upload thumbnail: {} bytes", thumb_data.len());
    } else if status != 404 {
        panic!("unexpected thumbnail status: {status}");
    }
}

#[tokio::test]
async fn test_download_and_verify_file() {
    if !integration_enabled() {
        return;
    }
    let Some(ffmpeg) = find_ffmpeg() else {
        return;
    };
    let video_data = generate_test_video(&ffmpeg);
    let u = register_user().await;
    let file_id = upload_data(&u, &video_data, "video/mp4", "test-video.mp4", "video").await;

    let resp = test_user_request("GET", &format!("{}/files/{file_id}", api_url()), None, &u).await;
    let resp = assert_status(resp, 200).await;
    let file_data = resp.bytes().await.expect("read downloaded file");
    if !is_mp4(&file_data) {
        panic!("downloaded data does not look like mp4 (missing ftyp box)");
    }
    println!("file size: {}", file_data.len());
}

#[tokio::test]
async fn test_video_segment_not_found() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let resp = test_user_request(
        "GET",
        &format!("{}/files/nonexistent?segment=0", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "FILE_NOT_FOUND").await;
}

#[tokio::test]
async fn test_segment_query_is_ignored_for_seekable_files() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let Some(ffmpeg) = find_ffmpeg() else {
        return;
    };
    let video_data = generate_test_video(&ffmpeg);
    let file_id = upload_data(&u, &video_data, "video/mp4", "test-video.mp4", "video").await;
    let resp = test_user_request(
        "GET",
        &format!("{}/files/{file_id}?segment=-1", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let data = resp.bytes().await.expect("read downloaded video");
    assert!(is_mp4(&data), "expected full mp4 data");
}

#[tokio::test]
async fn test_audio_segment_query_returns_full_file() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let payload = b"fake mp3 data here";
    let file_id = upload_data(&u, payload, "audio/mpeg", "test.mp3", "audio").await;
    let resp = test_user_request(
        "GET",
        &format!("{}/files/{file_id}?segment=0", api_url()),
        None,
        &u,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let data = resp.bytes().await.expect("read downloaded audio");
    assert_eq!(data.as_ref(), payload.as_slice());
}

// --- Encryption Tests ---

#[tokio::test]
async fn test_encryption_round_trip() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;

    let tmp_dir = std::env::temp_dir().join(format!(
        "atlas-test-encryption-{}-{}",
        std::process::id(),
        next_id()
    ));
    fs::create_dir_all(&tmp_dir).expect("create encryption tmp dir");
    let Some(ffmpeg) = find_ffmpeg() else {
        let _ = fs::remove_dir_all(&tmp_dir);
        return;
    };
    let video_path = generate_test_video_file(&tmp_dir, &ffmpeg);
    let video_data = fs::read(&video_path).expect("read generated video");
    let _ = fs::remove_dir_all(&tmp_dir);

    let video_url = test_download_url().unwrap_or_default();
    let song_url = video_url.clone();

    if video_url.is_empty() && song_url.is_empty() {
        println!("TEST_DOWNLOAD_URL / TEST_SONG_URL not set — testing full encrypt/decrypt cycle via upload + manual encrypt");
        println!("Set TEST_DOWNLOAD_URL to a yt-dlp-compatible URL to test the real download flow");

        let video_file_id =
            upload_test_file(&u, &video_data, "video/mp4", "video", "test-video.mp4").await;

        let resp = test_user_request(
            "GET",
            &format!("{}/files/{video_file_id}", api_url()),
            None,
            &u,
        )
        .await;
        let status = resp.status().as_u16();
        if status != 200 {
            panic!("download: expected 200 got {status}");
        }
        let downloaded_data = resp.bytes().await.expect("read downloaded data");
        if downloaded_data.len() != video_data.len() {
            panic!(
                "size mismatch: {} vs {}",
                downloaded_data.len(),
                video_data.len()
            );
        }
        println!(
            "upload + download round-trip verified: {} bytes, status=ready",
            downloaded_data.len()
        );

        verify_crypto_round_trip(&video_data);
        return;
    }

    if !video_url.is_empty() {
        println!("downloading video from {video_url}");
        let body = json!({"url": video_url, "passphrase": PASSPHRASE}).to_string();
        let resp =
            test_user_request("POST", &format!("{}/downloads", api_url()), Some(body), &u).await;
        let status = resp.status().as_u16();
        if status != 201 {
            let text = resp.text().await.unwrap_or_default();
            panic!("video download failed: {status} {text}");
        }
        let video_result = read_body(resp).await;
        let video_file_id = assert_field(&video_result, "file_id");
        let video_mime = assert_field(&video_result, "mime_type");
        let video_type = assert_field(&video_result, "file_type");
        let video_size = assert_field(&video_result, "size");
        println!(
            "video file_id={video_file_id} mime={video_mime} type={video_type} size={video_size}"
        );
        if video_type != "video" {
            println!("warning: expected file_type 'video', got '{video_type}'");
        }

        let output_dir = Path::new("/tmp/atlas-test-output/TestEncryptionRoundTrip/video");
        fs::create_dir_all(output_dir).expect("create video output dir");

        let resp = test_user_request(
            "GET",
            &format!("{}/files/{video_file_id}", api_url()),
            None,
            &u,
        )
        .await;
        let status = resp.status().as_u16();
        if status != 200 {
            panic!("video download: expected 200 got {status}");
        }
        let downloaded_video = resp.bytes().await.expect("read video data");

        let plain_video = decrypt_data(&downloaded_video, PASSPHRASE).expect("decrypt video");
        let file_name = assert_field(&video_result, "file_name");
        let video_out_name = if file_name.is_empty() {
            "full-video.mp4".to_string()
        } else {
            file_name
        };
        fs::write(output_dir.join(&video_out_name), &plain_video).expect("write decrypted video");
        println!(
            "  full video: {} bytes decrypted -> {video_out_name}",
            plain_video.len()
        );
        println!("video output: {}/", output_dir.display());
    }

    if !song_url.is_empty() {
        println!("downloading song from {song_url}");
        let body = json!({
            "url": song_url,
            "passphrase": PASSPHRASE,
            "format": "bestaudio",
        })
        .to_string();
        let resp =
            test_user_request("POST", &format!("{}/downloads", api_url()), Some(body), &u).await;
        let status = resp.status().as_u16();
        if status != 201 {
            let text = resp.text().await.unwrap_or_default();
            panic!("song download failed: {status} {text}");
        }
        let song_result = read_body(resp).await;
        let song_file_id = assert_field(&song_result, "file_id");
        let song_mime = assert_field(&song_result, "mime_type");
        let song_size = assert_field(&song_result, "size");
        println!("song file_id={song_file_id} mime={song_mime} size={song_size}");

        let output_dir = Path::new("/tmp/atlas-test-output/TestEncryptionRoundTrip/song");
        fs::create_dir_all(output_dir).expect("create song output dir");

        let resp = test_user_request(
            "GET",
            &format!("{}/files/{song_file_id}", api_url()),
            None,
            &u,
        )
        .await;
        let status = resp.status().as_u16();
        if status != 200 {
            panic!("song download: expected 200 got {status}");
        }
        let song_data = resp.bytes().await.expect("read song data");

        let plain_song = decrypt_data(&song_data, PASSPHRASE).expect("decrypt song");
        let file_name = assert_field(&song_result, "file_name");
        let song_out_name = if file_name.is_empty() {
            "song.mp4".to_string()
        } else {
            file_name
        };
        fs::write(output_dir.join(&song_out_name), &plain_song).expect("write decrypted song");
        println!(
            "  song: {} bytes decrypted -> {song_out_name}",
            plain_song.len()
        );

        // Legacy `?segment=` query parameters are ignored; files are always
        // served as a single seekable stream.
        let resp = test_user_request(
            "GET",
            &format!("{}/files/{song_file_id}?segment=0", api_url()),
            None,
            &u,
        )
        .await;
        let resp = assert_status(resp, 200).await;
        let _ = resp.bytes().await;

        println!("song output: {}/", output_dir.display());
    }

    tokio::time::sleep(Duration::from_millis(100)).await;
}

// --- Hardening Tests ---

#[tokio::test]
async fn test_upload_chunk_bounds_and_file_type_validation() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    let init_body = json!({
        "total_size": 5,
        "chunk_count": 1,
        "mime_type": "text/plain",
        "file_name": "tiny.txt",
        "file_type": "document",
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/init", api_url()),
        Some(init_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let init = read_body(resp).await;
    let upload_id = assert_field(&init, "upload_id");

    // Index outside declared chunk_count.
    let resp = put_chunk(&u, &upload_id, 1, b"hello".to_vec()).await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_CHUNK_INDEX").await;

    // Chunk data larger than declared total_size.
    let resp = put_chunk(&u, &upload_id, 0, b"too many bytes".to_vec()).await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_REQUEST").await;

    // Valid chunk, then mismatched file_type on complete.
    let resp = put_chunk(&u, &upload_id, 0, b"hello".to_vec()).await;
    let _ = assert_status(resp, 200).await;
    let complete_body = json!({
        "total_size": 5,
        "chunk_count": 1,
        "mime_type": "video/mp4",
        "file_name": "tiny.txt",
        "file_type": "document",
    })
    .to_string();
    let resp = test_user_request(
        "POST",
        &format!("{}/upload/{upload_id}/complete", api_url()),
        Some(complete_body),
        &u,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_FILE_TYPE").await;
}

#[tokio::test]
async fn test_share_ownership_and_expiry_bounds() {
    if !integration_enabled() {
        return;
    }
    let owner = register_user().await;
    let other = register_user().await;

    let resp = test_user_request(
        "POST",
        &format!("{}/folders", api_url()),
        Some(r#"{"name":"private-folder"}"#.to_string()),
        &owner,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let folder = read_body(resp).await;
    let folder_id = assert_field(&folder, "id");

    // Another user cannot create a share for someone else's folder.
    let body = json!({
        "resource_type": "folder",
        "resource_id": folder_id,
        "permission": "view",
    })
    .to_string();
    let resp =
        test_user_request("POST", &format!("{}/shares", api_url()), Some(body), &other).await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "FOLDER_NOT_FOUND").await;

    // Owner can create a share; default expiry is populated and capped.
    let resp = test_user_request(
        "POST",
        &format!("{}/shares", api_url()),
        Some(
            json!({
                "resource_type": "folder",
                "resource_id": folder_id,
                "permission": "view",
            })
            .to_string(),
        ),
        &owner,
    )
    .await;
    let resp = assert_status(resp, 201).await;
    let share = read_body(resp).await;
    let share_id = assert_field(&share, "id");
    let expires_at = assert_field(&share, "expires_at");
    assert!(!expires_at.is_empty(), "expected default share expiry");

    // Another user cannot revoke the owner's share.
    let resp = test_user_request(
        "DELETE",
        &format!("{}/shares/{share_id}", api_url()),
        None,
        &other,
    )
    .await;
    let resp = assert_status(resp, 404).await;
    assert_error_code(resp, "SHARE_NOT_FOUND").await;

    // Absurd expiry values are rejected.
    let resp = test_user_request(
        "POST",
        &format!("{}/shares", api_url()),
        Some(
            json!({
                "resource_type": "folder",
                "resource_id": folder_id,
                "permission": "view",
                "expires_in_hours": 100000,
            })
            .to_string(),
        ),
        &owner,
    )
    .await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_REQUEST").await;
}

#[tokio::test]
async fn test_download_url_rejects_local_targets_and_weak_inputs() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;

    for url in [
        "http://127.0.0.1:8090/",
        "http://localhost:8090/",
        "file:///etc/passwd",
        "http://169.254.169.254/latest/meta-data/",
    ] {
        let body = json!({"url": url}).to_string();
        let resp =
            test_user_request("POST", &format!("{}/downloads", api_url()), Some(body), &u).await;
        let resp = assert_status(resp, 400).await;
        assert_error_code(resp, "URL_NOT_ALLOWED").await;
    }

    let body = json!({
        "url": "https://93.184.216.34/video.mp4",
        "passphrase": "short",
    })
    .to_string();
    let resp = test_user_request("POST", &format!("{}/downloads", api_url()), Some(body), &u).await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "WEAK_PASSPHRASE").await;

    let body = json!({
        "url": "https://93.184.216.34/video.mp4",
        "passphrase": "a-long-enough-passphrase",
        "format": "--exec=touch /tmp/pwned",
    })
    .to_string();
    let resp = test_user_request("POST", &format!("{}/downloads", api_url()), Some(body), &u).await;
    let resp = assert_status(resp, 400).await;
    assert_error_code(resp, "INVALID_REQUEST").await;
}

#[tokio::test]
async fn test_session_token_binding_and_refresh() {
    if !integration_enabled() {
        return;
    }
    let u = register_user().await;
    // PocketBase JWT issuance is deterministic within one second; wait so the
    // second login has a distinct token bound to its own session.
    tokio::time::sleep(Duration::from_millis(1100)).await;
    let second = login_user(&u.email, &u.password).await;
    assert_ne!(u.token, second.token);

    let resp = test_user_request(
        "DELETE",
        &format!("{}/auth/sessions/{}", api_url(), u.session_id),
        None,
        &u,
    )
    .await;
    let _ = assert_status(resp, 200).await;

    // A revoked session's token must not work when paired with another
    // valid session ID belonging to the same user.
    let resp = test_request(
        "GET",
        &format!("{}/auth/me", api_url()),
        None,
        &u.token,
        &second.session_id,
    )
    .await;
    let resp = assert_status(resp, 401).await;
    assert_error_code(resp, "SESSION_REVOKED").await;

    // Refresh rebinds the session to the new JWT; old token stops working.
    // PocketBase JWT issuance is deterministic within one second, so wait to
    // ensure the refreshed token differs from the original.
    tokio::time::sleep(Duration::from_millis(1100)).await;
    let resp = test_user_request(
        "POST",
        &format!("{}/auth/refresh", api_url()),
        None,
        &second,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let data = read_body(resp).await;
    let new_token = str_field(&data, "token");
    assert_ne!(new_token, second.token);

    let resp = test_request(
        "GET",
        &format!("{}/auth/me", api_url()),
        None,
        &second.token,
        &second.session_id,
    )
    .await;
    let _ = assert_status(resp, 401).await;

    let resp = test_request(
        "GET",
        &format!("{}/auth/me", api_url()),
        None,
        &new_token,
        &second.session_id,
    )
    .await;
    let resp = assert_status(resp, 200).await;
    let data = read_body(resp).await;
    assert_field_eq(&data, "id", &second.user_id);
}

#[tokio::test]
async fn test_admin_access_summary_tracks_and_redacts_requests() {
    if !integration_enabled() {
        return;
    }
    let admin_tok = admin_token().await;
    let token = format!("{:064x}", next_id() + 0xabcdef);
    // Trigger a public share lookup; the raw share token must never appear in
    // the durable access log returned by the admin endpoint.
    let resp = client()
        .get(format!("{}/shares/{}", api_url(), token))
        .header("X-Forwarded-For", "203.0.113.77")
        .send()
        .await
        .expect("share request failed");
    let _ = assert_status(resp, 404).await;

    let mut report = Value::Null;
    for _ in 0..50 {
        let resp = test_request(
            "GET",
            &format!("{}/admin/access?limit=100", api_url()),
            None,
            &admin_tok,
            "",
        )
        .await;
        let resp = assert_status(resp, 200).await;
        report = resp.json().await.expect("decode access report");
        let has_redacted = report["recent"]
            .as_array()
            .map(|events| {
                events
                    .iter()
                    .any(|e| e["path"].as_str() == Some("/shares/{redacted}"))
            })
            .unwrap_or(false);
        if has_redacted {
            break;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    assert!(report["total_requests"].as_u64().unwrap_or(0) >= 1);
    assert!(report["unique_ips"].as_u64().unwrap_or(0) >= 1);
    let ips = report["ips"].as_array().expect("ips array");
    assert!(!ips.is_empty());
    let recent = report["recent"].as_array().expect("recent array");
    assert!(recent
        .iter()
        .any(|e| e["path"].as_str() == Some("/shares/{redacted}")));
    let serialized = report.to_string();
    assert!(!serialized.contains(&token));
    assert!(!serialized.contains("query"));
}
