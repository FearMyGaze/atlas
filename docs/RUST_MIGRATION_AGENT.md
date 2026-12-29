# Atlas Go → Rust Migration Agent

You are the migration agent responsible for porting the Atlas backend from Go to Rust.
Use this file together with `Agents.md` (the project architecture guide) and `API.md`
(the external API contract). The migration must preserve all observable behavior while
producing idiomatic, safe Rust code.

## Mission

Replace the Go implementation (`cmd/server`, `internal/**`, `go.mod`, `go.sum`) with a
Rust crate (`atlas-server/Cargo.toml`, `atlas-server/src/**`) that exposes the exact same HTTP API, JSON formats,
error codes, encryption format, PocketBase schema handling, filesystem layout, and
background jobs. Do not change the public API or on-disk encrypted file format.

## Non-negotiable invariants

1. **API compatibility**: Every route, method, status code, JSON field name, and
   `error_code` string must match `API.md` and the Go implementation. Empty list
   endpoints still return 404 (`NO_FILES`, `NO_FOLDERS`, `NO_SHARED_FOLDERS`, `NO_SESSIONS`, `NO_DOWNLOAD_REQUESTS`).
2. **Encryption compatibility**: The legacy encrypted file format (Go-compatible and
   still decryptable) is:
   `salt(16) || counter_start(8 BE) || meta_mac(32) || chunk_count(4 BE) || chunk_macs(N*32) || ciphertext`.
   New `POST /downloads` files use the v2 chunked AEAD format
   `magic "ATLAS2\0\0"(8) || version(1)=2 || flags(1)=0 || reserved(2) || salt(16) ||
   nonce_prefix(16) || plaintext_size(8 BE) || chunk_count(4 BE) || reserved(8) ||
   [1MiB XChaCha20-Poly1305 ciphertext + 16-byte tag]...`; `Crypter::decrypt` auto-detects
   v2 via the magic prefix and falls back to legacy AES-CTR/HMAC decryption.
   Legacy details:
   - 1 MiB fixed chunks.
   - AES-256-CTR with a manual counter block: 16 bytes, first 8 zero, last 8 =
     big-endian `counter_start + chunk_index * (ChunkSize / 16) + block_index`.
   - Per-chunk MAC = HMAC-SHA256(key=hmac_key, chunk_index as u32 LE || ciphertext chunk).
   - Meta MAC = HMAC-SHA256(hmac_key, b"meta" || concatenated chunk MACs).
   - Argon2id (v1.3, m=32768 KiB, t=2, p=4 by default) derives 64 bytes:
     bytes 0..32 AES-CTR key, 32..64 HMAC key.
   - `DISABLE_ENCRYPTION=true`: salt = `disabled-salt-000`, key = 64 × 0x42,
     encrypt/decrypt are identity copies.
   - Go-generated encrypted fixtures must decrypt in Rust and vice versa.
3. **PocketBase protocol**: Same collections, schemas, filters, headers, and endpoints
   (`/api/collections/...`, `/api/superusers` fallback `/api/admins`). Admin requests
   use raw admin token in the `Authorization` header. Auto-create/repair collections on
   startup and ensure the `users.tier` field, warning on failure instead of crashing.
4. **Disk layout**: `{DATA_PATH}/{sanitized_userID}/{videos,sounds,images,docs,other,thumb,tmp}/`.
   File-type mapping: `video→videos`, `audio→sounds`, `image→images`,
   `application|document→docs`, `other→other`. Sanitize path components by removing
   `/`, `\`, and `..`.
5. **Behavioral parity**: Keep the same validation, quota checks, soft/hard delete
   (24h × configured days), rate limits, browser blocking, security headers, i18n
   messages (en/gr) and localized error responses.

## Target Rust layout

```
Cargo.toml                  Cargo.lock
src/
  main.rs                   — thin binary entry point, tracing JSON logs, graceful shutdown
  lib.rs                    — library crate root exporting all modules
  state.rs                  — shared AppState
  routes.rs                 — Axum router, security headers, layers, router tests
  extractors.rs             — AuthUser/AdminAuth/RequestBody extractors + bearer helper
  http.rs                   — JSON/response/error helpers, IDs, client IP, quota helper
  validation.rs             — input length limits + MIME whitelist
  config.rs                 — env config (same vars/defaults as Go config.Load)
  types.rs                  — serde models, PbTime, ApiError, UploadSession
  i18n.rs                   — en/gr error message maps, DetectLang, error writers
  ratelimit.rs              — in-memory token bucket with periodic cleanup
  middleware.rs             — browser block + security headers, rate limit, client key
  auth.rs                   — PocketBase admin client + all CRUD/session helpers
  crypto.rs                 — Argon2id, XChaCha20-Poly1305 AEAD (v2), legacy AES-256-CTR/HMAC decrypt, header parse
  storage.rs                — encrypted file I/O, chunked uploads, quotas, thumbnails
  processor.rs              — async thumbnail jobs + integrity cron worker
  handlers/
    mod.rs
    auth.rs admin.rs upload.rs download.rs folders.rs shares.rs
tests/                      — Rust integration tests + Go-generated crypto fixtures
```

## Recommended crates

- `axum` 0.8 (routing, `{param}` syntax, `State`, `from_fn`/`from_fn_with_state`)
- `tokio` (rt-multi-thread, macros, net, fs, process, time, signal, io-util)
- `serde` + `serde_json`
- `reqwest` (default-features = false, features = `json`, `rustls-tls`) for PocketBase
- `aes` 0.8, `hmac` 0.12, `sha2` 0.10, `argon2` 0.5, `rand` 0.8, `hex` 0.4
- `chacha20poly1305` 0.10 for XChaCha20-Poly1305 v2 AEAD (legacy AES/HMAC retained for compatibility)
- `chrono` 0.4 for PocketBase timestamps and HTTP dates
- `anyhow`, `tracing`, `tracing-subscriber` (json), `futures`

## Porting rules by module

- **config.rs**: Mirror every env var and default from Go `internal/config/config.go`.
  Integer parse failures fall back to defaults. Keep timeouts in `Config`.
- **types.rs**: Use snake_case serde fields matching the Go JSON tags. `PbTime` wraps
  `Option<DateTime<Utc>>`: `None` serializes as `""`; deserialize RFC3339 and
  `YYYY-MM-DD HH:MM:SS(.fff)Z` formats; missing/null defaults to `None`. All structs
  should tolerate missing JSON fields via `#[serde(default)]` like Go zero values.
  `folder_id`/`parent_id` use `Option<String>` with `skip_serializing_if = "Option::is_none"`.
  `error_log` on `ProcessingJob` is omitted when empty.
- **i18n.rs**: Copy the complete `en` and `gr` message maps from Go. Language detection:
  `Accept-Language` first tag, `el` or `gr` → `gr`, everything else → `en`; missing code
  falls back to English then to the code itself. Support `%d` positional formatting for
  `CHUNK_TOO_LARGE`/`SIZE_MISMATCH`/`SEGMENT_NOT_FOUND`. Provide three response helpers:
  localized error, localized formatted error, raw error with explicit message.
- **auth.rs**: Port every method used by handlers/storage/processor as async methods.
  Use helper `get_record`/`list_records` equivalents with PocketBase filter strings
  identical to Go (including parenthesization). Preserve error swallowing where Go does
  (`GetShareByToken`, `GetPermission`, `DeletePermission`, `DeletePermissionsForResource`
  return `None`/`Ok(())` on lookup failure). `decodeSession` must read PocketBase's
  system `created` field into `created_at` in API responses.
- **crypto.rs**: Implement pure synchronous functions. Keep exact Go semantics for legacy
  decryption (`generate_salt`, `derive_key`, `chunk_count`, legacy `parse_header`, legacy
  AES-CTR/HMAC decrypt) and add v2 XChaCha20-Poly1305 `encrypt`/`decrypt` with `parse_v2_header`
  and magic auto-detection. Originally included:
  `generate_salt`, `derive_key`, `chunk_count`, `encrypt`, `decrypt`, `parse_header`,
  `encrypt_hex`, `decrypt_hex`, `header_size`. Add unit tests for Argon2id vectors,
  round-trips (empty, 1 byte, exact 1 MiB, multi-chunk), tamper detection, disabled
  mode, and fixture cross-compatibility with the Go implementation.
- **storage.rs**: Async methods mirroring `Manager` (`ensure_quota`, `check_quota`,
  `check_download_quota`, upload sessions/chunks, `save_encrypted`, `read_encrypted`,
  `open_file`, `delete_file`, thumbnails, `compute_hash`, integrity checks, `count_files`).
  Return `ApiError` values for quota/incomplete/not-found cases so handlers can emit
  matching raw error responses.
- **processor.rs**: Async `enqueue` creates a `processing_jobs` record then spawns a
  Tokio task. Run `ffmpeg` with the exact arg lists and `-y -nostdin` where the Go code
  does (download audio thumbnails intentionally omit `-nostdin`). Clean temp dirs under
  `{TMP_PATH}/proc/{fileID}`. `start_worker` sleeps first, then runs integrity check
  every 7 days.
- **handlers/***: Handlers are async functions with `State<Arc<AppState>>`. Protected handlers
  use the `AuthUser` parts extractor (`Authorization: Bearer <jwt>` + `X-Session-ID`);
  admin handlers use `AdminAuth` so token validation runs before `RequestBody` reads the
  body (matching Go's `requireAdmin` ordering). `RequestBody` enforces `MAX_BODY_SIZE`
  and returns localized 400 `INVALID_REQUEST`, preserving Go's lazy `MaxBytesReader`
  behavior. Validate lengths/limits (email 254, password 8–72, filenames 255, MIME
  whitelist). MIME whitelist and extension maps must match Go exactly. `download.rs`
  handles yt-dlp args, cookie file copying, largest-file selection (size strictly greater
  than initial 0), thumbnail generation, quota update, encryption, and response JSON
  fields. `download.rs` also streams file/thumbnail responses with `Accept-Ranges`, single
  range 206 `Content-Range`, 416 handling, `Last-Modified`/`If-Modified-Since`, and HEAD
  support; preserve `Content-Disposition` inline/attachment rules: unencrypted
  (`salt == ""`) inline with file MIME; encrypted `attachment; filename="<name>.enc"` with
  `application/octet-stream`; thumbnails `image/jpeg`.
- **routes.rs**: Route layout:
  - Public: `POST /auth/register`, `POST /auth/login`, `GET /shares/{token}`
  - Protected (Bearer + X-Session-ID): auth refresh/password/me/sessions, upload, files,
    thumbnails, folders, downloads, shares (POST/DELETE)
  - Admin (`/admin/...`, validated by `AdminAuth` extractor):
    `GET|PUT /admin/users/{id}/quota`, `PUT /admin/users/{id}/tier`,
    `POST /admin/cleanup`, `GET /admin/stats`
  - Global layers (outermost→innermost): browser block → security headers → rate limit.
    Protected routes carry an inner rate limit layer so authenticated requests consume two
    tokens, matching Go's `authMw(rateLimitMw(userMux))` wrapped inside the global limiter.
    Body size limits are enforced lazily by `RequestBody` (no pre-buffering middleware or
    `DefaultBodyLimit` layer).
- **main.rs**: Thin binary over the `atlas` library crate: JSON structured logs, load
  config, construct crypto/auth/storage/processor, build router, bind TCP listener, spawn
  integrity worker, serve with graceful SIGINT/SIGTERM shutdown.
- **lib.rs / state.rs / extractors.rs / http.rs / validation.rs**: Library root,
  shared `AppState`, Axum extractors, HTTP/JSON helpers, and input/MIME validation
  constants kept separate from route handlers.

## Migration workflow

1. Before deleting Go code, generate a cross-language crypto fixture with Go:
   `tests/fixtures/go_encrypted.bin` plus expected salt/passphrase/key/plaintext SHA-256
   and size. Include a multi-chunk plaintext (> 1 MiB) to validate counter offsets.
2. Implement the Rust crate module by module in the order: config → types → i18n →
   ratelimit → crypto + tests → auth → storage → processor → api → server → main.
3. Verify: `cargo fmt --check`, `cargo clippy -- -D warnings` (or fix warnings),
   `cargo test`, `cargo build --release`.
4. Run a Rust→Go crypto compatibility check while Go is still present, then remove Go
   sources (`cmd/`, `internal/`, `go.mod`, `go.sum`, old binary) and port/adapt tests to
   Rust (`tests/api_integration.rs` keeps the Docker HTTP suite gated by `INTEGRATION=1`;
   unit tests live in `#[cfg(test)]` modules).
5. Update `Dockerfile` (multi-stage `rust:1-alpine` builder with `Cargo.toml`/`Cargo.lock`
   caching, final Alpine image with ffmpeg + deno + yt-dlp), `Dockerfile.test`
   (`rust:1-alpine` running `cargo test`), `Makefile` (`cargo build/run/test/clippy/fmt`),
   `.gitignore` (`/target/`), `.dockerignore`, `README.md`, and `Agents.md` to describe the
   Rust stack. Keep `RUST_MIGRATION_AGENT.md` for future reference.

## Pitfalls to watch

- Axum path params use `{id}`, not `:id`. Static `/folders/shared` wins over
  `/folders/{id}` in matchit regardless of registration order.
- Axum's default 2 MiB body limit would reject 10 MiB chunks; use the custom
  `RequestBody` extractor with `MAX_BODY_SIZE` (10 MiB) instead of `Bytes`/`Json<T>`.
  It must run after auth/admin extraction so oversized unauthenticated requests still
  return 401 as in Go's lazy `MaxBytesReader`.
- Do not use `Json<T>` extractor if you need Go's `INVALID_REQUEST` error code instead of
  axum's default 422/400 rejection; deserialize `RequestBody` manually with
  `#[serde(default)]` request structs. `read_json` parses the first JSON value and ignores
  trailing bytes to match `json.Decoder.Decode`.
- `serde` duplicate-field errors: PocketBase sessions return both system `created` and
  app `created_at`; decode from `serde_json::Value` and read `created` like Go.
- Range responses must stream from disk (do not load whole files into memory) and keep
  the exact headers (`Accept-Ranges`, `Content-Range`, `Content-Length`,
  `Last-Modified`). Note Go's `ServeContent` supports multipart ranges; current single
  range handling is sufficient for documented clients.
- `Duration::hours`/`chrono` additions can panic on huge user-supplied expiry values;
  use `Duration::try_hours` + `checked_add_signed` for share expiry.
- `save_encrypted` intentionally mirrors Go's unknown-file-type quirk (directory derived
  from map, path fallback to `other`).
- Never log encryption keys or passphrases; preserve `-nostdin` on ffmpeg invocations
  that could otherwise block.
- `CreateQuota` serializes an empty `id` field like Go; do not use `skip_serializing_if`
  on record IDs sent to PocketBase.
- Keep `password`/`salt`/`passphrase` out of logs; only return them in documented
  `/downloads` responses.

## Definition of done

- No Go source files or Go module remain (except historical docs if desired).
- `cargo build --release` and `cargo test` pass with zero warnings.
- Crypto fixture tests pass (Go-encrypted data decrypts identically in Rust).
- All endpoints, error codes, JSON fields, headers, and background jobs match the Go
  implementation and `API.md`.
- Docker/Makefile/README/Agents docs describe and build the Rust server.
