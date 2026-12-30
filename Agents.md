# Atlas — Agent Guide

## Project Overview
Zero-knowledge encrypted file storage backend. Rust server (Axum + Tokio) + PocketBase (auth, metadata) + Tailscale/ngrok (networking). Server-side encrypted files use XChaCha20-Poly1305 chunked AEAD; legacy AES-256-CTR + HMAC-SHA256 files remain decryptable. Server never sees encryption keys.

## Stack
- **Language**: Rust (edition 2021) with Axum + Tokio in `atlas-server/src/`
- **Database**: PocketBase (separate Docker container, admin UI on :8090)
- **Auth**: PocketBase token-based auth
- **Storage**: Local encrypted filesystem
- **Networking**: Cloudflare Tunnel named (`deploy/docker-compose.cloudflare.yml`, `make docker-up-cloudflare`) or quick (`deploy/docker-compose.cloudflare-quick.yml`, `make docker-up-cloudflare-quick`, no account, random restart-changing `trycloudflare.com` URL), Tailscale Docker userspace override (`deploy/docker-compose.tailscale.yml`, `make docker-up-tailscale`), or ngrok remote override (`deploy/docker-compose.remote.yml`), all with database session approval

## Code Structure
```
atlas-server/
  Cargo.toml / Cargo.lock   — Rust crate manifest and locked dependencies
  src/
    main.rs                 — thin binary entry point, tracing logs, graceful shutdown
    lib.rs                  — library crate root (public module exports)
    access.rs               — durable per-request IP access log + admin report aggregation
    state.rs                — shared AppState (config, auth, storage, crypter, processor, limiter, access)
    routes.rs               — Axum router builder, route layers, router tests
    extractors.rs           — AuthUser/AdminAuth/RequestBody extractors + bearer helper
    http.rs                 — JSON helpers, response/error helpers, ID/IP/quota utilities
    validation.rs           — input length limits + MIME whitelist
    config.rs               — env-based config loader
    auth.rs                 — PocketBase admin client + token validation + CRUD helpers
    middleware.rs           — browser blocking, security headers, rate limit, access tracking
    handlers/
      mod.rs                — handler module exports
      auth.rs               — register/login/refresh/me/sessions/admin tier
      upload.rs             — chunked upload, delete/restore
      download.rs           — URL downloads via yt-dlp, file/thumbnail Range serving
      folders.rs            — folders and folder-sharing permissions
      shares.rs             — share links (public access + protected management)
      vault.rs              — client-encrypted key vault + wrapped per-file keys
      admin.rs              — quota, cleanup, stats, access summary
    crypto.rs               — Argon2id key derivation + XChaCha20-Poly1305 AEAD (v2) + legacy AES-256-CTR/HMAC decrypt
    storage.rs              — encrypted file I/O, chunked uploads, quota checks, file-type subdirs
    processor.rs            — async thumbnail jobs + integrity cron worker
    types.rs                — shared types + API error structures
    i18n.rs                 — localized error messages (en, gr)
    ratelimit.rs            — in-memory token bucket rate limiter
atlas-server/tests/
  api_integration.rs        — HTTP integration tests (skipped unless INTEGRATION=1)
  fixtures/                 — Go-generated encrypted fixture used by crypto unit tests
atlas-server/migrations/          — PocketBase collection schemas (JSON/JS)
deploy/
  docker-compose.yml        — base local stack (loopback-bound ports)
  docker-compose.remote.yml — ngrok + require approved sessions override
  docker-compose.cloudflare.yml — Cloudflare named tunnel (token) + require approved sessions override
  docker-compose.cloudflare-quick.yml — Cloudflare quick tunnel (random URL, no account) + require approved sessions override
  docker-compose.tailscale.yml — Tailscale userspace sidecar + require approved sessions override
  ngrok/traffic-policy.yml  — ngrok edge per-IP rate limit
  pocketbase/               — pinned PocketBase image + entrypoint
  tailscale/serve.json      — Tailscale Serve HTTPS -> app:8080 config (${TS_CERT_DOMAIN})
docs/
  API.md                    — HTTP API reference
  SECURITY.md               — access tracking, audit notes, operations checklist
  RUST_MIGRATION_AGENT.md   — Go → Rust migration guide and parity invariants
```

## Key Architecture Decisions
- **Chunked upload (Option A)**: chunks concatenated server-side → then processed
- **Chunk size**: 10MB
- **Streaming**: `Storage::open_file` / `Storage::open_thumbnail` return Tokio file handles; `handlers::download::serve_range` streams from disk with `Accept-Ranges`, 206 `Content-Range`, 416 handling, `Last-Modified`/`If-Modified-Since`, and HEAD support. Unencrypted files (no `salt`) get Range/206/`Content-Disposition: inline` for media playback. Encrypted files (has `salt`, including thumbnails) also served with Range support — chunked AEAD (v2) and legacy CTR files are seekable so the client can request byte ranges and decrypt only what it needs.
- **Disk layout**: All user data under `{DATA_PATH}/{userID}/` (`/data/{userID}/`) with file-type subdirs: `videos/`, `sounds/`, `images/`, `docs/`, `other/`, `thumb/`, `tmp/`. No more separate storage/segment/thumbnail roots.
- **Encryption**: Argon2id (mem=32MiB, time=2, threads=4) derives 64 bytes. v2 uses the first 32 bytes as an XChaCha20-Poly1305 key; legacy uses bytes 0..32 AES-CTR key + 32..64 HMAC key.
- **Download encryption**: `POST /downloads` accepts a URL + passphrase. Server downloads via yt-dlp, processes (thumbnail), then encrypts the main file with XChaCha20-Poly1305 chunked AEAD using a key derived from the passphrase + random salt via Argon2id. File format on disk: `magic "ATLAS2\0\0"(8) || version(1)=2 || flags(1)=0 || reserved(2) || salt(16) || nonce_prefix(16) || plaintext_size(8 BE) || chunk_count(4 BE) || reserved(8) || [1MiB chunk ciphertext+16 tag]...`. Chunk nonce = `nonce_prefix(16) || chunk_index(8 BE)`, AAD = `header(64) || chunk_index(8 BE)`. Salt stored hex in file record; client needs passphrase + salt to decrypt. No segmentation — each chunk is independently authenticated, so the single encrypted file supports Range requests for byte-range decryption. Legacy `salt(16)||counter_start(8)||meta_mac(32)||chunk_count(4)||chunk_macs||ciphertext` (AES-256-CTR + HMAC-SHA256) files remain decryptable by `Crypter::decrypt`; existing files are not rewritten.
- **Quota**: blocks uploads (413) and downloads (403) when exceeded
- **Video**: ffmpeg `-c copy` (no re-encode). ffmpeg commands use `-y -nostdin` to prevent hanging in background tasks. No server-side segmentation — single seekable encrypted file supports Range requests.
- **Thumbnails**: video=random frame, audio=cover art, image=100x100, docs=none — stored encrypted (client must decrypt locally)
- **Inactivity**: 90d soft delete → 90d hard delete
- **Integrity check**: weekly cron, only for recently active users
- **Folder sharing**: permissions granted per-folder per-user; owner-only grant/revoke; cascading delete on folder removal
- **Encrypted key vault**: client-side only. The client generates a random 32-byte vault key, wraps it with Argon2id (from a vault passphrase separate from the login password) + XChaCha20-Poly1305, and stores only the salt/KDF params/wrapped key (plus optional recovery-wrapped key) on the server. Per-file passphrases/AEAD keys are wrapped with the vault key and stored in `file_keys`; AAD binds `user_id` and `file_id`. The server only validates hex lengths/KDF ranges and never sees plaintext passphrases, vault keys, or recovery keys. The unlocked vault key stays in Android memory only and is cleared on logout/lock; existing files enter the vault only from a device that knows their passphrases.

## API Endpoints (all require Bearer token + X-Session-ID header; session must be approved when `REQUIRE_APPROVED_SESSIONS=true`)
| Method | Path | Description |
|--------|------|-------------|
| POST | /upload/init | Initiate chunked upload |
| PUT | /upload/{id}/chunks/{index} | Upload a chunk (raw body) |
| POST | /upload/{id}/complete | Finalize upload, process file |
| GET | /files | List all non-deleted files for current user (404 NO_FILES if empty) |
| GET | /files/{id} | Download file (streaming with Range support) |
| GET | /thumbnails/{id} | Download thumbnail (streamed with Range support) |
| DELETE | /files/{id} | Soft delete |
| POST | /files/{id}/restore | Restore from soft delete |
| POST | /folders | Create folder |
| GET | /folders | List own folders |
| GET | /folders/shared | List folders shared with current user |
| GET | /folders/{id} | Get folder contents (owner or shared user) |
| PUT | /folders/{id} | Rename/move folder |
| DELETE | /folders/{id} | Delete folder (recursive, cleans up permissions) |
| POST | /folders/{id}/share | Share folder with another user |
| DELETE | /folders/{id}/share?user_id=... | Revoke folder share |
| POST | /downloads | Download URL via yt-dlp, process, encrypt, store (logs request; persisted without passphrase) |
| GET | /downloads/requests | List current user's URL download request history across devices (404 NO_DOWNLOAD_REQUESTS if empty) |
| POST | /shares | Create share link |
| GET | /shares/{token} | Access shared resource |
| DELETE | /shares/{id} | Revoke share |
| GET | /vault | Get encrypted vault metadata |
| POST | /vault | Create encrypted vault |
| PUT | /vault | Update encrypted vault (e.g. rewrap after passphrase change) |
| GET | /vault/keys | List wrapped per-file keys (404 NO_FILE_KEYS if empty) |
| PUT | /vault/keys/{file_id} | Create/replace wrapped key for an owned file |
| DELETE | /vault/keys/{file_id} | Delete wrapped key for a file |
| GET | /admin/users/{id}/quota | Get user quota |
| PUT | /admin/users/{id}/quota | Set user quota |
| PUT | /admin/users/{id}/tier | Set user tier |
| POST | /admin/cleanup | Trigger soft/hard delete |
| GET | /admin/stats | Server status |
| GET | /admin/access | Per-IP access log summary (admin only) |
| POST | /auth/register | Register account, returns JWT + session_id + tier |
| POST | /auth/login | Login, returns JWT + session_id + tier |
| POST | /auth/refresh | Refresh JWT + session + tier |
| PUT | /auth/password | Change login password (8-72 chars); returns new JWT for current session and revokes other sessions |
| GET | /auth/me | Get current user ID + tier |
| DELETE | /auth/me | Delete account + all sessions |
| GET | /auth/sessions | List active sessions for user (404 NO_SESSIONS if empty) |
| DELETE | /auth/sessions/{id} | Revoke specific session (remote logout) |

## Error Codes
| HTTP | error_code | Scenario |
|------|-----------|----------|
| 400 | INVALID_REQUEST | Malformed body or validation failure |
| 400 | TOTAL_SIZE_REQUIRED | total_size and chunk_count required |
| 400 | CHUNK_TOO_LARGE | Chunk exceeds max allowed size |
| 400 | INVALID_CHUNK_INDEX | Chunk index out of range |
| 400 | INCOMPLETE_UPLOAD | Missing chunks on complete |
| 400 | UNSUPPORTED_FILE_TYPE | MIME type not in whitelist |
| 400 | INVALID_FILE_TYPE | `file_type` unknown or inconsistent with `mime_type` |
| 400 | URL_NOT_ALLOWED | Download URL scheme/host/target is disallowed |
| 400 | WEAK_PASSPHRASE | Download passphrase shorter than 12 or longer than 128 chars |
| 400 | DOWNLOAD_FAILED | yt-dlp download from URL failed or timed out |
| 400 | REGISTRATION_FAILED | PocketBase rejected registration (e.g. duplicate email) |
| 400 | FOLDER_NAME_REQUIRED | Folder name is required |
| 400 | SESSION_ID_REQUIRED | Session id path param is required |
| 400 | INVALID_RESOURCE_TYPE | resource_type must be 'file' or 'folder' |
| 400 | INVALID_PERMISSION | permission must be 'view' or 'write' |
| 401 | UNAUTHORIZED | No auth header |
| 401 | TOKEN_EXPIRED | Invalid/expired token |
| 401 | LOGIN_FAILED | Wrong email or password |
| 401 | INVALID_PASSWORD | Wrong current password on `PUT /auth/password` |
| 401 | SESSION_REVOKED | Session has been revoked |
| 403 | FORBIDDEN | Insufficient permissions |
| 403 | REGISTRATION_DISABLED | Public registration disabled (`ALLOW_REGISTRATION=false`) |
| 403 | SESSION_NOT_APPROVED | Session is pending admin approval |
| 403 | QUOTA_EXCEEDED_DOWNLOAD | Download blocked by quota |
| 403 | SESSION_NOT_OWNED | Session does not belong to user |
| 404 | NO_FILES | User has no non-deleted files |
| 404 | NO_DOWNLOAD_REQUESTS | User has no URL download requests |
| 404 | VAULT_NOT_FOUND | User has no encrypted key vault |
| 409 | VAULT_EXISTS | Encrypted key vault already exists |
| 404 | NO_FILE_KEYS | User has no wrapped vault file keys |
| 404 | FILE_KEY_NOT_FOUND | Wrapped vault key not found for file |
| 404 | FILE_NOT_FOUND | File record missing |
| 404 | FILE_DELETED | File has been soft-deleted |
| 404 | FILE_NOT_ON_DISK | File data missing on disk |
| 404 | UPLOAD_SESSION_NOT_FOUND | Upload session expired/gone |
| 404 | THUMBNAIL_NOT_FOUND | No thumbnail available |
| 404 | FOLDER_NOT_FOUND | Folder not found |
| 404 | NO_FOLDERS | User has no folders |
| 404 | NO_SHARED_FOLDERS | No folders shared with user |
| 404 | SHARE_NOT_FOUND | Share link invalid |
| 404 | RESTORE_FILE_NOT_FOUND | Deleted file not found for restore |
| 404 | QUOTA_NOT_FOUND | Quota record not found for user |
| 404 | NO_SESSIONS | User has no active sessions |
| 409 | INTEGRITY_CHECK_FAILED | Hash/size mismatch |
| 410 | SHARE_EXPIRED | Share link expired |
| 413 | QUOTA_EXCEEDED_UPLOAD | Upload init exceeds quota |
| 413 | QUOTA_EXCEEDED_CHUNK | Chunk would exceed quota (including pending upload bytes) |
| 429 | TOO_MANY_REQUESTS | Rate limit exceeded |
| 429 | TOO_MANY_UPLOADS | Too many in-progress uploads for the user |
| 429 | TOO_MANY_PENDING_SESSIONS | Too many unapproved sessions for the user |
| 500 | INTERNAL_ERROR | Unexpected server error |

## Data Flow
1. **Upload**: Client POSTs `/upload/init` → server checks quota, creates temp dir → client PUTs chunks as raw bytes → client POSTs `/upload/{id}/complete` → server concatenates, encrypts, stores, updates quota, enqueues processing job
2. **Download**: GET `/files/{id}` → quota check → unencrypted files served via streaming Range handler (Range/206/inline); encrypted files served with Range support — chunked AEAD (v2) / legacy CTR are seekable so client can request byte ranges and decrypt only what it needs
3. **Download-Encrypt**: POST `/downloads` → {url, passphrase, format} → generate random salt → yt-dlp download with `--remote-components ejs:github` (needs deno for JS challenge solving) → ffmpeg thumbnail → derive key from passphrase+salt via Argon2id → XChaCha20-Poly1305 chunked AEAD encrypt → store v2 `ATLAS2` header + sealed chunks → return file_id + salt + passphrase + file_name + encryption metadata (`encryption`, `encryption_version`)
4. **Processing**: async Tokio task per file — thumbnails (all media)
5. **Integrity**: weekly cron checks recently-active files' hashes
6. **Folder sharing**: Owner POSTs `/folders/{id}/share` → creates `permissions` record → guest can now GET folder contents via `/folders/{id}` or list via `/folders/shared` → owner revokes via `DELETE /folders/{id}/share?user_id=...`
7. **No server-side segmentation**: chunked AEAD/CTR modes are seekable — single encrypted file supports Range requests directly. No segments are created for new files.

## Running Locally
```bash
# Start PocketBase + Rust app
make docker-up

# Start with Cloudflare quick tunnel (no account, random URL) + database session approval
make docker-up-cloudflare-quick
make cloudflare-url

# Or start with Cloudflare named tunnel (CLOUDFLARE_TUNNEL_TOKEN in .env) + database session approval
make docker-up-cloudflare

# Or start with Tailscale in Docker + database session approval
make docker-up-tailscale

# Or start with ngrok + database session approval
make docker-up-remote

# Or run directly (needs PocketBase running, ffmpeg installed)
cargo run

# Disable rate limiting for local dev / tests
DISABLE_RATE_LIMIT=true cargo run

# Unit tests (crypto, routing, middleware, Range serving)
cargo test

# Full integration tests inside Docker
make tests

# Release build
cargo build --release
```

## Docker Build
- **`atlas-server/Dockerfile`**: multi-stage. Builder stage uses `rust:1-alpine` (with build-base for native deps) and builds `/build/target/release/atlas`; final stage has Alpine + ffmpeg + deno (for yt-dlp JS challenges) + yt-dlp (pip-installed for latest version), copied as `/app/server`
- **`atlas-server/Dockerfile.test`**: `rust:1-alpine`-based with build-base + yt-dlp. Runs `cargo test` via `make tests`
- **`deploy/pocketbase/Dockerfile`**: builds PocketBase `0.22.57` from the official GitHub release zip with `checksums.txt` verification; `deploy/pocketbase/entrypoint.sh` repairs existing volume ownership (using only `CHOWN`/`SETUID`/`SETGID` capabilities), drops to non-root uid 1000 via `su-exec`, and creates/updates the admin from `PB_ADMIN_*`.
- **`deploy/docker-compose.remote.yml`**: adds the `ngrok/ngrok:latest` agent forwarding to `app:8080` with `deploy/ngrok/traffic-policy.yml` and sets `REQUIRE_APPROVED_SESSIONS=true`, `DISABLE_RATE_LIMIT=false`, and `ALLOW_REGISTRATION` default `false`. Base compose remains local-oriented.
- **`deploy/docker-compose.cloudflare.yml`**: adds a `cloudflare/cloudflared:latest` connector running the token-based named tunnel (`TUNNEL_TOKEN=${CLOUDFLARE_TUNNEL_TOKEN}`) and applies the same remote hardening without starting ngrok/Tailscale. Users need no extra app; public hostname is configured in Cloudflare Zero Trust and points at `http://app:8080`.
- **`deploy/docker-compose.cloudflare-quick.yml`**: same hardening, but runs `cloudflared tunnel --no-autoupdate --url http://app:8080` for a no-account quick tunnel. URL is random and changes on container restart; `make cloudflare-url` greps it from `atlas-cloudflared-1` logs.
- **`deploy/docker-compose.tailscale.yml`**: adds a `tailscale/tailscale:latest` sidecar using userspace networking (`TS_USERSPACE=true`, no `/dev/net/tun`, `cap_drop: ALL`), persistent `ts_data` volume, `TS_AUTH_ONCE=true`, and `TS_SERVE_CONFIG=/config/serve.json` (HTTPS for `${TS_CERT_DOMAIN}` -> `http://app:8080`). Applies the same remote hardening as the ngrok override without starting ngrok.
- **PocketBase pin**: why 0.22.57: it backports GHSA-84vh-m24q-wjjx (fixed upstream in 0.22.48) and other DoS/security fixes while staying on the 0.22 schema/API line the app targets. The muchobien Docker image stops at 0.22.32, so the project builds the official binary itself.

## PocketBase Setup
Admin UI at `http://localhost:8090/_/`. Use `atlas-server/migrations/001_collections.json` to create collections, or create manually:
- `files`, `folders`, `shares`, `quotas`, `processing_jobs`, `sessions`, `permissions`, `download_requests`
- Add `tier` (text, required) field to the built-in `users` collection (auto-ensured on startup)
- Set API rules to "no auth required" (server uses admin token internally)
- Create admin user matching `POCKETBASE_ADMIN_EMAIL` / `POCKETBASE_ADMIN_PASSWORD`

## Tiers
- **free** (default): all new accounts start here
- **pro** (or future tiers): set via `PUT /admin/users/{id}/tier`
- `tier` is returned in register, login, refresh, and get-me responses
- Quota limits are independent of tier (managed separately via admin quota endpoints)

## Folder Sharing
- Owner-only: share folder, revoke share, delete folder (cascading permission cleanup)
- `permissions` collection: resource_type, resource_id, user_id, granted_by, permission (view/write)
- `GET /folders/{id}` checks both ownership and permission records
- Self-sharing is rejected (400 INVALID_REQUEST)
- `DeletePermission` is idempotent: returns nil if permission doesn't exist
- Folder delete cascades: deletes all permissions for that folder

## i18n (Internationalization)
- Error messages are translated by `error_code`, not by string literal.
- Language detected from `Accept-Language` header (`el`, `gr` → Greek, everything else → English).
- Built-in languages: `en`, `gr`.
- New languages need a detection case in `i18n::detect_lang` (`atlas-server/src/i18n.rs`) and all translations registered in the `en`/`gr` lookup functions there.
- Helper functions available: `i18n::write_error(&headers, status, code)`, `i18n::write_errorf(...)`, `i18n::write_raw_error(...)`, `i18n::detect_lang(&headers)`.

## Security Hardening
- Per-IP access tracking: every request is appended as JSONL to `ACCESS_LOG_PATH` (default `{DATA_PATH}/.atlas/access.jsonl`) with timestamp, effective client IP, method, redacted path (share tokens/query strings omitted), status, and truncated user agent. Logs rotate at `ACCESS_LOG_MAX_BYTES`; admins can query aggregated per-IP stats via `GET /admin/access`.
- Rate limiting: per-client-IP token bucket (configurable via `RATE_LIMIT_RPS`/`RATE_LIMIT_BURST`, default 10/20) plus a stricter auth limiter for `/auth/login`, `/auth/register`, and `/auth/password` (`AUTH_RATE_LIMIT_RPS`/`AUTH_RATE_LIMIT_BURST`, default 2/5). Bucket table is capped/evicted. `X-Forwarded-For` is trusted only when the direct peer is loopback/private, and only its rightmost entry is used. Disable locally with `DISABLE_RATE_LIMIT=true` (rejected at startup in remote mode).
- Security headers: HSTS, CSP, X-Content-Type-Options, X-Frame-Options, Referrer-Policy, Permissions-Policy.
- Response caching: JSON API responses and file/share responses include `Cache-Control: no-store` (file/share responses use `private, no-store`).
- Body size limit: 10MB via the `RequestBody` extractor (`MAX_BODY_SIZE`), returning localized 400 `INVALID_REQUEST` after auth checks.
- Rate/browser/auth ordering parity: global rate limit + route-level rate limit, browser block before security headers, `AdminAuth`/`AuthUser` extractors before body reads.
- Upload hardening: 24h upload session metadata persisted in the temp dir; chunks/completion must match declared size/count/mime/name; missing/expired sessions and stale uploads are cleaned up; active uploads capped (16/user) and pending bytes count against quota; finalization streams chunks from disk rather than buffering in memory. `file_type` must match `mime_type`.
- Download hardening: `POST /downloads` validates URL scheme/credentials/local/private/resolved-IP targets, uses `--ignore-config --no-playlist --` plus timeout/size limits, validates passphrase (12-128 chars) and format selector, and streams encryption to disk (`Crypter::encrypt_stream`) rather than loading the whole file into RAM.
- Share hardening: only owners can create/revoke shares; token format is validated before PocketBase filter lookups; expiry defaults to 7 days, max 30 days, invalid expiry fails closed; folder shares verify the folder owner matches the share owner.
- `Content-Disposition` filenames are sanitized and RFC 5987 encoded.
- Session approval: when `REQUIRE_APPROVED_SESSIONS=true`, `AuthUser` checks the PocketBase `sessions` record `approved` flag after token/session ownership validation and verifies the session token hash matches the presented JWT (token refresh rebinds the hash) and rejects unapproved sessions with `403 SESSION_NOT_APPROVED`. New sessions are created with `approved=false`; pending sessions per user are capped at 10. For local testing, `AUTO_APPROVE_SESSIONS=true` creates sessions with `approved=true` and treats existing pending sessions as approved (never enable in remote/production). Admins approve via PocketBase UI or `POST /admin/sessions/{id}/approve` (admin token); `GET /admin/sessions` lists sessions and `DELETE /admin/sessions/{id}` revokes. The `approved` bool field is auto-added to the `sessions` collection on startup and in `atlas-server/migrations/002_sessions.json`.
- Remote access: Cloudflare overrides terminate TLS at Cloudflare and tunnel to `app:8080` (named requires `CLOUDFLARE_TUNNEL_TOKEN`, public hostname service `http://app:8080`; quick uses no token and gives a random restart-changing `trycloudflare.com` URL); ngrok override terminates TLS and forwards to `app:8080`; Tailscale override terminates HTTPS via Tailscale Serve (MagicDNS + HTTPS Certificates required) and proxies to `app:8080`. Do not expose PocketBase (`8090`) or bypass session approval, and do not combine Tailscale Serve with Funnel. `NGROK_AUTHTOKEN`, `CLOUDFLARE_TUNNEL_TOKEN`, and `TS_AUTH_KEY` must be set in `.env` as needed and never committed. All remote overrides force `REQUIRE_APPROVED_SESSIONS=true`, `AUTO_APPROVE_SESSIONS=false`, `DISABLE_RATE_LIMIT=false`, `DISABLE_ENCRYPTION=false`, and default `ALLOW_REGISTRATION=false`; ngrok also applies `deploy/ngrok/traffic-policy.yml`. Startup refuses default/weak/empty PocketBase admin credentials when `REQUIRE_APPROVED_SESSIONS=true`.
- Container/deployment hardening: published Compose ports bind to `127.0.0.1` only; app runs as non-root uid 1000 with read-only rootfs, `no-new-privileges`, and `cap_drop: ALL`; PocketBase image is built from the official 0.22.57 release with checksum verification (`deploy/pocketbase/Dockerfile`) and its server runs as non-root uid 1000 after volume ownership repair (minimum `CHOWN`/`SETUID`/`SETGID` entrypoint capabilities).
- Timeout settings: values loaded into `Config` from `READ_TIMEOUT`, `WRITE_TIMEOUT`, `IDLE_TIMEOUT`, `READ_HEADER_TIMEOUT`, `DOWNLOAD_TIMEOUT_SECONDS`.
- Path traversal: all userID/fileID/share token values validated before filesystem/PocketBase use.
- Input limits: email (254), password (8-72, matching PocketBase), filenames (255, no control chars), MIME whitelist, download passphrase 12-128, download format allowlist charset.
- Account password change: `PUT /auth/password` verifies `current_password` via PocketBase auth, updates only the login password hash, rotates the token key, rebinds the current session with a fresh token, and revokes all other sessions. Login passwords stay separate from client-side vault passphrases and file encryption keys; the server never sees plaintext passphrases, vault keys, or file keys.
- No encryption keys logged or committed.

## Conventions for Contributors
- Keep functions small, testable, single-responsibility
- Use `tracing` for structured logging
- All errors returned to client must use `types::ApiError` or `i18n::write_error` with an `error_code` string
- New modules go under `atlas-server/src/` and are declared in `atlas-server/src/lib.rs`; HTTP handlers go under `atlas-server/src/handlers/`
- Never log or commit encryption keys or passphrases
- Run `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, and `cargo test` before committing
- Write unit tests in `#[cfg(test)]` modules alongside implementation files; black-box HTTP tests go in `tests/`
- Empty list responses return 404 with a specific error code (NO_FILES, NO_FOLDERS, NO_SHARED_FOLDERS, NO_SESSIONS, NO_DOWNLOAD_REQUESTS) rather than 200 with `[]`
- Preserve API/error/crypto parity with `API.md` and see `RUST_MIGRATION_AGENT.md` for migration invariants

## Tailscale Notes
- Remote override: `make docker-up-tailscale` (Tailscale runs as a Docker sidecar in userspace networking mode, usable on macOS/OrbStack without `/dev/net/tun`)
- Enable MagicDNS and HTTPS Certificates in the Tailscale admin console; clients use `https://atlas.<tailnet>.ts.net` (configurable via `TS_HOSTNAME`)
- App-level users authenticate via PocketBase (unlimited); approve sessions in PocketBase as in ngrok remote mode
- Tailscale serves as a tailnet-private tunnel; no public port exposure needed and no per-GB traffic fees on the free personal plan

## ngrok / Session Approval Notes
- Remote overrides: `make docker-up-cloudflare-quick`, `make docker-up-cloudflare`, `make docker-up-tailscale`, or `make docker-up-remote` (ngrok); all use `--remove-orphans` so only one ingress runs at a time
- New sessions are stored in PocketBase `sessions` with `approved=false`; protected routes return `403 SESSION_NOT_APPROVED` until an admin approves via PocketBase UI or `POST /admin/sessions/{id}/approve`
- `REQUIRE_APPROVED_SESSIONS=false` (default local mode) disables the approval check; true in the remote override
