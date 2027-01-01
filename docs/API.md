# Atlas API

**Base URL**: `http://localhost:8080`

**Auth**: Most endpoints require `Authorization: Bearer <token>` header and `X-Session-ID` header (both obtained from login/register response).

**Session binding**: each `X-Session-ID` record stores the SHA-256 hash of its JWT; a token is rejected with `401 SESSION_REVOKED` if it does not match the session (including after refresh, which rebinds the session to the new JWT) or if the session was revoked. **Session approval (optional, enabled when `REQUIRE_APPROVED_SESSIONS=true`)**: new sessions are created in PocketBase with `approved=false` and must be approved by an admin before use. Until then, authenticated endpoints return `403 SESSION_NOT_APPROVED`. Approve via the PocketBase admin UI (`sessions` collection) or `POST /admin/sessions/{id}/approve`. Local mode defaults to `false`; `deploy/docker-compose.remote.yml` forces it `true`. Pending sessions per user are capped (10) and excess login attempts return `429 TOO_MANY_PENDING_SESSIONS`. For local testing, `AUTO_APPROVE_SESSIONS=true` creates new sessions with `approved=true`, returns `session_approved: true`, and treats existing pending sessions as approved; never enable it on a public deployment.

**Language**: Set `Accept-Language: en` or `Accept-Language: gr` for localized error messages. Defaults to English.

**Rate limit**: per-client-IP token bucket, 10 requests/sec with burst of 20 by default. `/auth/login`, `/auth/register`, and `/auth/password` use a stricter limiter (2 requests/sec, burst 5). Exceeded requests return `429 TOO_MANY_REQUESTS` with `Retry-After: 1`. `X-Forwarded-For` is honored only when the direct peer is loopback/private, and only its rightmost entry is used. Disable locally via `DISABLE_RATE_LIMIT=true` (forbidden in remote mode).

**Response caching**: JSON API responses and file/share responses include `Cache-Control: no-store` (file responses use `private, no-store`) to avoid caching sensitive data.

**Security headers**: HSTS, CSP, X-Content-Type-Options, X-Frame-Options, Referrer-Policy, Permissions-Policy are set on every response.

**Input limits**: email (254), password (8-72 chars, matching PocketBase), filenames (255), MIME types (must be in whitelist), download passphrases (12-128 chars), download format selectors (max 256 chars, restricted charset), download URLs (max 2048 chars, http/https only, no credentials/local/private targets). Body limit 10MB. `Content-Disposition` filenames are sanitized and RFC 5987 encoded.

---

## Auth

### POST /auth/register
Create a new account.

```
Body (JSON):
{
  "email":       string (required),
  "password":    string (required),
  "device_name": string (optional) — e.g. "iPhone 16"
}

Response 201:
{
  "token":      "jwt...",
  "session_id": "abc123",
  "session_approved": false,   // false when REQUIRE_APPROVED_SESSIONS=true until approved; true when approval enforcement is disabled
  "user":       { "id": "...", "email": "...", "tier": "free" },
  "quota":      { "quota_bytes": 53687091200, "usage_bytes": 0 }
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing/invalid email or password (length out of bounds) |
| 400 | REGISTRATION_FAILED | PocketBase rejected registration (e.g. duplicate email) |
| 403 | REGISTRATION_DISABLED | Public registration is disabled (`ALLOW_REGISTRATION=false`) |
| 429 | TOO_MANY_PENDING_SESSIONS | User already has the maximum number of unapproved sessions |
| 500 | INTERNAL_ERROR | Session creation failed |

### POST /auth/login
Log in with existing credentials.

```
Body (JSON):
{
  "email":       string (required),
  "password":    string (required),
  "device_name": string (optional)
}

Response 200:
{
  "token":      "jwt...",
  "session_id": "abc123",
  "session_approved": false,   // false when REQUIRE_APPROVED_SESSIONS=true until approved; true when approval enforcement is disabled
  "user":       { "id": "...", "email": "...", "tier": "free" },
  "quota":      { "quota_bytes": 53687091200, "usage_bytes": 0 }
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing email or password |
| 401 | LOGIN_FAILED | Wrong credentials |
| 429 | TOO_MANY_PENDING_SESSIONS | User already has the maximum number of unapproved sessions (`REQUIRE_APPROVED_SESSIONS=true`) |
| 500 | INTERNAL_ERROR | Session creation failed |

All subsequent requests must include both headers:
- `Authorization: Bearer <token>`
- `X-Session-ID: <session_id>`

### POST /auth/refresh
Refresh JWT (PB returns the same token; use to re-fetch user data).

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
{
  "token": "jwt...",
  "user":  { "id": "...", "email": "...", "tier": "free" },
  "quota": { "quota_bytes": ..., "usage_bytes": ... }
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header or invalid session |
| 401 | TOKEN_EXPIRED | Token is invalid/expired |

### PUT /auth/password
Change the account login password. The login password is only for authentication;
it is separate from the client-side vault passphrase and never affects file
encryption keys.

```
Body (JSON):
{
  "current_password": string (required),
  "new_password":     string (required, 8-72 chars, different from current)
}
Auth: Bearer token + X-Session-ID

Response 200:
{
  "token": "jwt...",
  "user":  { "id": "...", "email": "...", "tier": "free" },
  "quota": { "quota_bytes": ..., "usage_bytes": ... }
}
```

PocketBase stores only a salted hash of the password. On success the server
rotates the user's token key (invalidating all previously issued JWTs), returns
a fresh token for the calling session, and revokes every other session for the
account.

Clients must persist the returned `token` for the current `X-Session-ID`; the
old token is no longer accepted.

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing/out-of-range password, unchanged password, or malformed body |
| 401 | UNAUTHORIZED | No auth header or invalid session |
| 401 | TOKEN_EXPIRED | Token is invalid/expired |
| 401 | SESSION_REVOKED | Session ID does not match the token or was revoked |
| 401 | INVALID_PASSWORD | Current password is incorrect |
| 403 | SESSION_NOT_APPROVED | Session is pending admin approval (`REQUIRE_APPROVED_SESSIONS=true`) |
| 500 | INTERNAL_ERROR | Failed to update password, issue a new token, or rebind the session |

### GET /auth/me
Get current user info and quota.

```
No body required.
Auth: Bearer token

Response 200:
{
  "id":    "...",
  "tier":  "free",
  "quota": { "quota_bytes": ..., "usage_bytes": ... }
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |

### DELETE /auth/me
Delete account and all active sessions.

```
No body required.
Auth: Bearer token

Response 200:
{ "status": "deleted" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 500 | INTERNAL_ERROR | Failed to delete user |

### GET /auth/sessions
List all active sessions for the current user.

```
No body required.
Auth: Bearer token

Response 200:
[
  {
    "id":          "...",
    "user_id":     "...",
    "device_name": "iPhone 16",
    "ip":          "192.168.1.5",
    "user_agent":  "curl/8.7.1",
    "approved":    true,
    "created_at":  "2026-05-22 21:08:39.000Z"
  }
]
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | NO_SESSIONS | User has no active sessions |
| 500 | INTERNAL_ERROR | Failed to list sessions |

### DELETE /auth/sessions/{id}
Revoke a session (remote logout another device). The revoked device's token immediately stops working.

```
No body required.
Auth: Bearer token

Response 200:
{ "status": "revoked" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | SESSION_ID_REQUIRED | Missing session id in path |
| 401 | UNAUTHORIZED | No auth header |
| 403 | SESSION_NOT_OWNED | Session does not belong to user |
| 500 | INTERNAL_ERROR | Failed to revoke session |

---

## Upload

### POST /upload/init
Initiate a chunked upload. Creates an upload session that expires in 24h. Session metadata is persisted server-side and later chunks/completion must match the declared `total_size`, `chunk_count`, `mime_type`, and `file_name`. At most 16 active upload sessions per user are allowed.

```
Body (JSON):
{
  "total_size":     int (required),
  "chunk_count":    int (required),
  "mime_type":      string (required) — e.g. "video/mp4",
  "file_name":      string (required),
  "file_type":      string (required) — "video", "audio", "image", "application", "document", "other",
  "encrypted_name": string (optional) — client-side encrypted filename,
  "encrypted_hash": string (optional) — client-side encrypted file hash,
  "encrypted_meta": string (optional) — client-side encrypted metadata
}
Auth: Bearer token

Response 201:
{
  "upload_id":  "...",
  "chunk_size":  10485760,
  "expires_at":  "2026-05-23T..."
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing body, bad MIME type, filename invalid/too long, or `chunk_count` does not match `ceil(total_size / chunk_size)` |
| 400 | TOTAL_SIZE_REQUIRED | total_size < 1 or chunk_count < 1 |
| 401 | UNAUTHORIZED | No auth header |
| 413 | QUOTA_EXCEEDED_UPLOAD | Upload would exceed storage quota |
| 429 | TOO_MANY_UPLOADS | Too many in-progress upload sessions for this user |
| 500 | INTERNAL_ERROR | Failed to create upload session |

### PUT /upload/{id}/chunks/{index}
Upload a single chunk. Send the raw bytes as the request body (not JSON).

```
Body: raw bytes (max 10MB per chunk)
Auth: Bearer token
Path:  upload_id, chunk_index (0-based)

Response 200:
{
  "chunk_index": 0,
  "received":    10485760
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_CHUNK_INDEX | Chunk index is negative, not a number, or outside the declared `chunk_count` |
| 400 | INVALID_REQUEST | Failed to read body, or chunk data would exceed the declared `total_size` |
| 400 | CHUNK_TOO_LARGE | Chunk exceeds max allowed size |
| 401 | UNAUTHORIZED | No auth header |
| 404 | UPLOAD_SESSION_NOT_FOUND | Upload session expired or invalid |
| 413 | QUOTA_EXCEEDED_CHUNK | Chunk would exceed quota (including pending upload bytes) |
| 500 | INTERNAL_ERROR | Failed to save chunk |

### POST /upload/{id}/complete
Finalize the upload. Streams chunks in order into the stored file (without loading the whole upload into memory), verifies the declared size, computes the SHA-256 hash, updates quota, and enqueues processing. Completion fields must match the persisted upload session.

Auth: Bearer token
Path:  upload_id

```
Body (JSON):
{
  "total_size":  int (required),
  "chunk_count": int (required),
  "mime_type":   string (required),
  "file_name":   string (required),
  "file_type":   string (required) — "video", "audio", "image", "application", "document", "other"
}

Response 201:
{
  "file_id":  "...",
  "size":     12345,
  "filename": "encrypted_name_or_file_id",
  "quota":    { "quota_bytes": ..., "usage_bytes": ... }
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing body, bad MIME type, filename invalid/too long, or file_name mismatch |
| 400 | INVALID_FILE_TYPE | `file_type` is unknown or does not match `mime_type` |
| 400 | INCOMPLETE_UPLOAD | Some chunks are missing |
| 400 | INTEGRITY_CHECK_FAILED | Uploaded size does not match claimed total (session is cleaned up on metadata mismatch) |
| 401 | UNAUTHORIZED | No auth header |
| 404 | UPLOAD_SESSION_NOT_FOUND | Upload session expired or invalid |
| 500 | INTERNAL_ERROR | Failed to save file, update quota, or create record |

---

## Downloads

### POST /downloads
Queue a media download from a URL via yt-dlp. The server validates the request, creates the `download_requests` record and random salt, then returns `202` immediately. A per-URL background yt-dlp task downloads, processes (thumbnail), encrypts with XChaCha20-Poly1305 chunked AEAD using a key derived from the passphrase + random salt via Argon2id, stores the file, and updates the request status. Only the client can decrypt. Clients poll `GET /downloads/requests/{id}` until `status` is `success`, `failed`, or `cancelled`, then use the returned `salt`, `passphrase`, and file metadata.

File format on disk (v2):

```text
magic "ATLAS2\0\0"(8) || version(1)=2 || flags(1)=0 || reserved(2) ||
salt(16) || nonce_prefix(16) || plaintext_size(8 BE) || chunk_count(4 BE) ||
reserved(8) || [chunk ciphertext + 16-byte Poly1305 tag]...
```

Argon2id derives 64 bytes from passphrase + salt; the first 32 bytes are the AEAD key. Chunks are 1 MiB of plaintext; each chunk uses nonce `nonce_prefix(16) || chunk_index(8 BE)` and AAD `header(64) || chunk_index(8 BE)`. The salt is also stored hex-encoded in the file record for easy retrieval.

The client downloads via `GET /files/{id}` (returns the raw file with header), parses the header to locate chunks, requests byte ranges for only the needed chunks, verifies each chunk's Poly1305 tag (including header/index AAD), and decrypts with XChaCha20-Poly1305. Chunk sizes are fixed except the last, so any byte range can be addressed directly. No segmentation is needed — the single encrypted file supports Range requests for byte-range decryption.

Legacy compatibility: legacy AES-256-CTR + HMAC-SHA256 files are no longer supported by the server or Android client; only the `ATLAS2\0\0` v2 format is accepted. Unsalted files remain plaintext. Encrypted files without v2 metadata are treated as unsupported/corrupt.

Security restrictions:
- `url` must be `http` or `https`, contain no embedded credentials, and not target localhost, private/link-local/CGNAT/metadata/documentation/reserved IPs, or `.local`/`.internal`/`.home.arpa` hostnames. Resolved DNS addresses are checked against the same blocklist before yt-dlp runs. Rejected URLs return `400 URL_NOT_ALLOWED`.
- `passphrase`, if supplied, must be 12-128 characters; shorter or longer values return `400 WEAK_PASSPHRASE`.
- `format` is validated against a restricted allowlist charset (max 256 chars) and passed after yt-dlp safety flags (`--ignore-config`, `--no-playlist`, `--`, timeout, max-filesize). Invalid values return `400 INVALID_REQUEST`.
- The download is bounded by `MAX_DOWNLOAD_SIZE`, remaining quota, and `DOWNLOAD_TIMEOUT_SECONDS`; encryption streams to disk instead of buffering the file in memory.
- Each attempt is logged server-side (user id, URL, format, outcome) with Greece-local (`Europe/Athens`) start and finish timestamps and persisted in the `download_requests` collection with status `pending`, `processing`, `success`, `failed`, or `cancelled`, plus `error_code`/`error_message` on failure. The passphrase is never logged or stored in the request history; the salt and resulting file metadata are stored for polling clients. Stale pending/processing requests older than twice the download timeout are marked failed on read.
- Duplicate requests for the same URL are checked per user only. If the same user already has a fresh `pending` request for that URL, the server returns `409 URL_DOWNLOAD_IN_PROGRESS`; if the same user already has a `success` request whose file still exists and has not been deleted, it returns `409 URL_ALREADY_DOWNLOADED`. Failed attempts and URLs whose stored file was deleted can be requested again. Other users are unaffected.

```
Body (JSON):
{
  "url":        string (required) — YouTube, SoundCloud, or any yt-dlp-supported URL,
  "passphrase": string (optional) — if omitted, server generates a 64-char hex passphrase; if provided must be 12-128 chars,
  "format":     string (optional) — validated yt-dlp format selector (default "bv*+ba/b", use "bestaudio" for audio-only),
  "folder_id":  string (optional) — destination folder owned by the user; omit/empty for root
}

Auth: Bearer token + X-Session-ID

Response 202:
{
  "id":                   "...",
  "request_id":           "...",
  "status":               "pending",
  "salt":                 "ab12cd34...",   // hex-encoded 16-byte salt (client needs this + passphrase to decrypt)
  "passphrase":           "...",           // the passphrase used for encryption
  "encryption":           "xchacha20poly1305",
  "encryption_version":   2
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing URL, bad request body, or invalid `format` selector |
| 400 | URL_NOT_ALLOWED | URL scheme/host/target is not allowed (SSRF/local/private target) |
| 400 | WEAK_PASSPHRASE | Supplied passphrase is shorter than 12 or longer than 128 chars |
| 400 | DOWNLOAD_FAILED | yt-dlp failed to download from the provided URL or timed out |
| 400 | UNSUPPORTED_FILE_TYPE | Downloaded file extension is not in the MIME whitelist |
| 401 | UNAUTHORIZED | No auth header |
| 409 | URL_ALREADY_DOWNLOADED | This user already downloaded this URL and the file still exists |
| 409 | URL_DOWNLOAD_IN_PROGRESS | This user already has a pending download for this URL |
| 409 | DOWNLOAD_CANCELLED | Download was cancelled by the user |
| 404 | DOWNLOAD_REQUEST_NOT_FOUND | Download request not found or not owned |
| 409 | DOWNLOAD_NOT_ACTIVE | Download request already finished |
| 413 | QUOTA_EXCEEDED_UPLOAD | No remaining quota for the download or file exceeds `MAX_DOWNLOAD_SIZE` |
| 500 | INTERNAL_ERROR | Server-side processing error |

### GET /downloads/requests
List the authenticated user's URL download requests across all devices, newest first. Includes failed and completed attempts. Passphrases are never included.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
[
  {
    "id":            "...",
    "user_id":       "...",
    "url":           "https://example.com/video",
    "format":        "bv*+ba/b",
    "status":        "failed",        // "pending" | "success" | "failed" | "cancelled"
    "error_code":    "DOWNLOAD_FAILED",
    "error_message": "ERROR: ...",    // original yt-dlp failure detail when available
    "file_id":       "",
    "file_name":     "",
    "salt":          "ab12cd34...",
    "mime_type":     "video/mp4",
    "file_type":     "video",
    "size":          12345,
    "created_at":    "2026-05-22T21:08:39Z"
  }
]
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | NO_DOWNLOAD_REQUESTS | User has no URL download requests |
| 500 | INTERNAL_ERROR | Failed to list download requests |

### GET /downloads/requests/{id}
Read a single URL download request owned by the authenticated user. Used by clients to poll background downloads. Stale pending/processing requests are marked failed with `DOWNLOAD_FAILED`.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
{
  "id":            "...",
  "user_id":       "...",
  "url":           "https://example.com/video",
  "format":        "bv*+ba/b",
  "status":        "success",        // "pending" | "processing" | "success" | "failed" | "cancelled"
  "error_code":    "",
  "error_message": "",
  "file_id":       "...",
  "file_name":     "video.mp4",
  "salt":          "ab12cd34...",
  "mime_type":     "video/mp4",
  "file_type":     "video",
  "size":          12345,
  "created_at":    "2026-05-22T21:08:39Z"
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | DOWNLOAD_REQUEST_NOT_FOUND | Request not found or not owned by user |
| 500 | INTERNAL_ERROR | Failed to load download request |

### DELETE /downloads/requests/{id}
Cancel an active (pending or processing) URL download owned by the authenticated user. Terminates the running yt-dlp process and marks the request `cancelled`. Cancelling an already-cancelled request returns it unchanged.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
{ "id": "...", "status": "cancelled", "error_code": "DOWNLOAD_CANCELLED", "error_message": "Cancelled by user", ... }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | DOWNLOAD_REQUEST_NOT_FOUND | Request not found or not owned by user |
| 409 | DOWNLOAD_NOT_ACTIVE | Request already finished (success or failed) |
| 500 | INTERNAL_ERROR | Failed to update download request |

---

## Notifications

Notification history is stored server-side as opaque client-encrypted payloads. The server only stores `ciphertext`, `nonce`, and `key_id`; it never receives the notification encryption key or plaintext title/body/URL. Clients encrypt locally and decrypt only inside the app. No system notifications are posted by the Android client.

### GET /notifications
List the current user's encrypted notification records, newest first.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
[
  {
    "id":         "...",
    "user_id":    "...",
    "ciphertext": "hex...",
    "nonce":      "hex (24 bytes)...",
    "key_id":     "device-key-id",
    "created_at": "2026-05-22T21:08:39Z"
  }
]
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | NO_NOTIFICATIONS | User has no notification records |
| 500 | INTERNAL_ERROR | Failed to list notifications |

### POST /notifications
Store an encrypted notification payload.

```
Body (JSON):
{
  "ciphertext": "hex...",   // XChaCha20-Poly1305 sealed UTF-8 JSON payload (max 64 KiB hex)
  "nonce":      "hex...",   // 24-byte nonce (48 hex chars)
  "key_id":     "key-id"    // alphanumeric/underscore/hyphen device key identifier (max 128)
}

Auth: Bearer token + X-Session-ID

Response 201:
{
  "id":         "...",
  "user_id":    "...",
  "ciphertext": "hex...",
  "nonce":      "hex...",
  "key_id":     "key-id",
  "created_at": "2026-05-22T21:08:39Z"
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing/invalid ciphertext, nonce, or key_id |
| 401 | UNAUTHORIZED | No auth header |
| 500 | INTERNAL_ERROR | Failed to store notification |

### DELETE /notifications/{id}
Delete one notification record owned by the current user.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
{ "deleted": "..." }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | NOTIFICATION_NOT_FOUND | Notification not found or not owned by user |
| 500 | INTERNAL_ERROR | Failed to delete notification |

### DELETE /notifications
Clear all notification records for the current user.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
{ "cleared": true }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 500 | INTERNAL_ERROR | Failed to clear notifications |

---

## Files

### GET /files
List all non-deleted files owned by the authenticated user across all devices, newest first. Soft-deleted files are excluded.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
[ { "id": "...", "user_id": "...", "folder_id": "", "size": 12345, "mime_type": "...", ... } ]
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | NO_FILES | User has no non-deleted files |
| 500 | INTERNAL_ERROR | Failed to list files |

### GET /files/{id}
Download a file. Supports HTTP Range requests (206 Partial Content) for all files — enables seeking and scrubbing in media players. Unencrypted files are served with proper MIME type and inline disposition. Encrypted files are served as raw v2 AEAD data (`ATLAS2\0\0...`) with Range support so the client can request byte ranges and decrypt only what it needs. Legacy AES-CTR/HMAC files are unsupported.

```
No body required.
Auth: Bearer token

Response 200 (unencrypted):
  Served with streaming Range support — Accept-Ranges: bytes, 206 Partial Content,
  Cache-Control: private, no-store,
  Content-Disposition: inline; filename="..."; filename*=UTF-8''... (sanitized/RFC 5987 encoded).

Response 200 (encrypted):
  Raw v2 header + AEAD chunks with Accept-Ranges: bytes,
  206 Partial Content, Cache-Control: private, no-store.
  Content-Type: application/octet-stream
  Content-Disposition: attachment; filename="..."; filename*=UTF-8''... (client must decrypt locally)
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 403 | SESSION_NOT_APPROVED | Session is pending admin approval (when session approval enforcement is enabled) |
| 403 | QUOTA_EXCEEDED_DOWNLOAD | Storage quota exceeded; downloads blocked |
| 404 | FILE_NOT_FOUND | File record missing |
| 404 | FILE_DELETED | File has been soft-deleted |
| 404 | FILE_NOT_ON_DISK | File data missing on disk |
| 409 | INTEGRITY_CHECK_FAILED | File is marked as corrupted |
| 500 | INTERNAL_ERROR | File lookup or open failed |

### PUT /files/{id}
Move a file to a folder, or to the root by passing `folder_id: null` (or omitting it).

```
Body: { "folder_id": "folder_id" | null }
Auth: Bearer token + X-Session-ID

Response 200: updated file record
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Malformed body or invalid folder id |
| 401 | UNAUTHORIZED | No auth header |
| 404 | FILE_NOT_FOUND | File record missing or not owned by user |
| 404 | FOLDER_NOT_FOUND | Target folder missing or not owned by user |
| 500 | INTERNAL_ERROR | Failed to update file |

### DELETE /files/batch
Soft-delete multiple files in a single request and reclaim quota immediately. Prefer this over repeated `DELETE /files/{id}` calls for multi-select deletion to avoid client rate limits.

```
Body: { "ids": ["file_id_1", "file_id_2", ...] }
Auth: Bearer token + X-Session-ID

Response 200:
{
  "status": "deleted",
  "deleted": ["file_id_1", "file_id_2"],
  "count": 2
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Malformed/empty body, too many IDs (>1000), or invalid ID |
| 401 | UNAUTHORIZED | No auth header |
| 404 | FILE_NOT_FOUND | Any requested file is missing or not owned by the user |
| 500 | INTERNAL_ERROR | Failed to update file or quota |

### DELETE /files/{id}
Soft-delete a file. Reclaims quota immediately. File can be restored within 90d.

```
No body required.
Auth: Bearer token

Response 200:
{ "status": "deleted" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | FILE_NOT_FOUND | File record missing |
| 500 | INTERNAL_ERROR | Failed to update file or quota |

### POST /files/{id}/restore
Restore a soft-deleted file.

```
No body required.
Auth: Bearer token

Response 200:
{ "status": "restored" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | RESTORE_FILE_NOT_FOUND | File is not deleted or does not exist |
| 413 | QUOTA_EXCEEDED_UPLOAD | Restoring would exceed quota |
| 500 | INTERNAL_ERROR | Failed to update file or quota |

### GET /thumbnails/{id}
Download thumbnail for a file. Encrypted with the same key as the parent file — client must decrypt locally. Streamed with Range support (206 Partial Content).

```
No body required.
Auth: Bearer token

Response 200:
  Encrypted thumbnail bytes with streaming Range support — Accept-Ranges: bytes, 206 Partial Content.
  Content-Type: application/octet-stream
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 403 | QUOTA_EXCEEDED_DOWNLOAD | Storage quota exceeded; downloads blocked |
| 404 | FILE_NOT_FOUND | Parent file record missing |
| 404 | THUMBNAIL_NOT_FOUND | No thumbnail available for this file |
| 500 | INTERNAL_ERROR | Failed to open thumbnail |

---

## Folders

### POST /folders
Create a new folder.

```
Body (JSON):
{
  "name":      string (required),
  "parent_id": string (optional) — omit for root folder
}
Auth: Bearer token

Response 201:
{
  "id":        "...",
  "user_id":   "...",
  "parent_id": null | "...",
  "name":      "My Folder",
  "created_at": "..."
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing body |
| 400 | FOLDER_NAME_REQUIRED | Folder name is empty |
| 401 | UNAUTHORIZED | No auth header |
| 500 | INTERNAL_ERROR | Failed to create folder |

### GET /folders
List all folders owned by the current user.

```
No body required.
Auth: Bearer token

Response 200:
[ { "id": "...", "name": "...", ... } ]
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | NO_FOLDERS | User has no folders |
| 500 | INTERNAL_ERROR | Failed to list folders |

### GET /folders/shared
List folders shared with the current user by other users.

```
No body required.
Auth: Bearer token

Response 200:
[ { "id": "...", "name": "...", ... } ]
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | NO_SHARED_FOLDERS | No folders shared with user |
| 500 | INTERNAL_ERROR | Failed to list permissions or folders |

### GET /folders/{id}
Get folder contents (files + sub-folders). Accessible by the owner or any user the folder is shared with.

```
No body required.
Auth: Bearer token

Response 200:
{
  "folder":  { ... },
  "files":   [ { ... } ],
  "folders": [ { ... } ]
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | FOLDER_NOT_FOUND | Folder does not exist or user has no access |
| 500 | INTERNAL_ERROR | Failed to retrieve folder or contents |

### POST /folders/{id}/share
Share a folder with another user. Only the folder owner can share.

```
Body (JSON):
{
  "user_id":    string (required),
  "permission": string (required) — "view" or "write"
}
Auth: Bearer token

Response 201:
{
  "id":            "...",
  "resource_type": "folder",
  "resource_id":   "...",
  "user_id":       "...",
  "granted_by":    "...",
  "permission":    "view",
  "created_at":    "..."
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing user_id or self-sharing |
| 400 | INVALID_PERMISSION | permission must be "view" or "write" |
| 401 | UNAUTHORIZED | No auth header |
| 404 | FOLDER_NOT_FOUND | Folder does not exist or user is not owner |
| 500 | INTERNAL_ERROR | Failed to create permission |

### DELETE /folders/{id}/share
Revoke a user's access to a shared folder. Only the folder owner can revoke.

```
Query: ?user_id=... (required)
No body required.
Auth: Bearer token

Response 200:
{ "status": "revoked" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing user_id query param |
| 401 | UNAUTHORIZED | No auth header |
| 404 | FOLDER_NOT_FOUND | Folder does not exist or user is not owner |
| 500 | INTERNAL_ERROR | Failed to revoke permission |

### PUT /folders/{id}
Rename or move a folder.

```
Body (JSON):
{
  "name":      string (optional) — omit to keep current name,
  "parent_id": string | null (optional) — set to null to move to root
}
Auth: Bearer token

Response 200:
{ ...updated folder... }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing body |
| 401 | UNAUTHORIZED | No auth header |
| 404 | FOLDER_NOT_FOUND | Folder does not exist or user is not owner |
| 500 | INTERNAL_ERROR | Failed to update folder |

### DELETE /folders/{id}
Delete a folder and all its contents (files + sub-folders) recursively. Also removes all sharing permissions for that folder. Reclaims quota.

```
No body required.
Auth: Bearer token

Response 200:
{ "status": "deleted" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | FOLDER_NOT_FOUND | Folder does not exist or user is not owner |
| 500 | INTERNAL_ERROR | Failed to delete folder or its contents |

---

## Shares

### POST /shares
Create a share link for a file or folder. Only the owner of the resource may create a share. Expiry is required server-side: default is 7 days (168 hours); explicit `expires_in_hours` must be between 1 and 720 (30 days). Invalid/zero/negative/too-large values return `400 INVALID_REQUEST`.

```
Body (JSON):
{
  "resource_type":    string (required) — "file" or "folder",
  "resource_id":      string (required),
  "permission":       string (required) — "view" or "write",
  "expires_in_hours": int (optional) — 1..720 hours; defaults to 168 (7 days)
}
Auth: Bearer token

Response 201:
{
  "id":            "...",
  "user_id":       "...",
  "resource_type": "file",
  "resource_id":   "...",
  "permission":    "view",
  "token":         "...",
  "expires_at":    "2027-01-02T...",
  "created_at":    "..."
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing body, invalid ID, or invalid/out-of-range expiry |
| 400 | INVALID_RESOURCE_TYPE | resource_type must be "file" or "folder" |
| 400 | INVALID_PERMISSION | permission must be "view" or "write" |
| 401 | UNAUTHORIZED | No auth header |
| 404 | FILE_NOT_FOUND | File does not exist, is deleted, or is not owned by caller |
| 404 | FOLDER_NOT_FOUND | Folder does not exist or is not owned by caller |
| 500 | INTERNAL_ERROR | Failed to create share link |

### GET /shares/{token}
Access a shared resource using its token. If permission is "view" and type is "file", streams the raw file bytes from disk with Range support (no whole-file buffering). Tokens are validated before lookup; invalid tokens return `404 SHARE_NOT_FOUND`. Shares with no valid future expiry are treated as expired (fail closed).

```
No body required.
No auth required (share token is the access key).

Response 200 (file, view):
  Raw file bytes streamed with Accept-Ranges: bytes, Content-Type: application/octet-stream,
  Cache-Control: private, no-store. Includes X-File-MIME header.

Response 200 (folder or write):
{
  "share":         { ... },
  "resource_type": "file",
  "resource_id":   "...",
  "permission":    "view"
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 403 | QUOTA_EXCEEDED_DOWNLOAD | Owner's storage quota exceeded |
| 404 | SHARE_NOT_FOUND | Share link does not exist or token is malformed |
| 404 | FILE_NOT_FOUND | Shared file record not found |
| 404 | FILE_NOT_ON_DISK | Shared file data missing on disk |
| 404 | FOLDER_NOT_FOUND | Shared folder not found |
| 410 | SHARE_EXPIRED | Share link has expired or has no valid expiry |
| 500 | INTERNAL_ERROR | Failed to retrieve share or resource |

### DELETE /shares/{id}
Revoke a share link. Only the owner may revoke it; missing IDs or shares owned by another user return `404 SHARE_NOT_FOUND`.

```
No body required.
Auth: Bearer token

Response 200:
{ "status": "revoked" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | SHARE_NOT_FOUND | Share does not exist or is not owned by caller |
| 500 | INTERNAL_ERROR | Failed to delete share link |

---

## Encrypted Key Vault

The server stores a client-side encrypted key vault so per-file passphrases can be synced across a user's devices without the server ever seeing them. The vault passphrase is separate from the account password and is never sent to the server. Clients derive a wrapping key from the vault passphrase with Argon2id, use it with XChaCha20-Poly1305 to wrap a random 32-byte vault key, and wrap each file's passphrase (or AEAD key) with that vault key. AEAD associated data binds each wrapper to the owning user and, for file keys, the file ID.

### GET /vault
Fetch the authenticated user's encrypted vault metadata.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
{
  "id":                  "...",
  "user_id":             "...",
  "kdf":                 "argon2id",
  "kdf_salt":            "…32 hex chars…",
  "kdf_memory_kb":       32768,
  "kdf_iterations":      2,
  "kdf_parallelism":     4,
  "wrapped_vault_key":   "…96 hex chars (32-byte key + 16-byte tag)…",
  "wrap_nonce":          "…48 hex chars…",
  "recovery_wrapped_key": "",
  "recovery_nonce":       "",
  "created_at":          "2026-05-22T21:08:39Z",
  "updated_at":          "2026-05-22T21:08:39Z"
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | VAULT_NOT_FOUND | User has not set up a vault |
| 500 | INTERNAL_ERROR | Failed to load vault |

### POST /vault
Create the authenticated user's vault. Validates KDF parameters and hex field lengths; never receives plaintext keys or passphrases.

```
Body (JSON):
{
  "kdf":                 "argon2id",
  "kdf_salt":            string (16-byte salt, hex),
  "kdf_memory_kb":       int (8192-262144),
  "kdf_iterations":      int (1-10),
  "kdf_parallelism":     int (1-16),
  "wrapped_vault_key":   string (48 bytes, hex),
  "wrap_nonce":          string (24 bytes, hex),
  "recovery_wrapped_key": string (optional, 48 bytes hex; requires recovery_nonce),
  "recovery_nonce":       string (optional, 24 bytes hex)
}
Auth: Bearer token + X-Session-ID

Response 201: the stored vault object (same shape as GET /vault).
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Malformed body or invalid KDF/hex fields |
| 401 | UNAUTHORIZED | No auth header |
| 409 | VAULT_EXISTS | Vault already exists for this user |
| 500 | INTERNAL_ERROR | Failed to create vault |

### PUT /vault
Replace the encrypted vault payload (for example after changing the vault passphrase). Recovery fields are optional and must be supplied together.

```
Body (JSON): same as POST /vault
Auth: Bearer token + X-Session-ID

Response 200: the updated vault object.
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Malformed body or invalid KDF/hex fields |
| 401 | UNAUTHORIZED | No auth header |
| 404 | VAULT_NOT_FOUND | Vault does not exist |
| 500 | INTERNAL_ERROR | Failed to update vault |

### GET /vault/keys
List all wrapped per-file keys for the authenticated user.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
[
  {
    "id":          "...",
    "user_id":     "...",
    "file_id":     "...",
    "key_type":    "passphrase",     // "passphrase" | "aead_key"
    "wrapped_key": "…hex…",
    "nonce":       "…48 hex chars…",
    "created_at":  "...",
    "updated_at":  "..."
  }
]
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | NO_FILE_KEYS | User has no wrapped file keys |
| 500 | INTERNAL_ERROR | Failed to list file keys |

### PUT /vault/keys/{file_id}
Create or replace the wrapped key for a file owned by the authenticated user.

```
Body (JSON):
{
  "key_type":    string ("passphrase" | "aead_key"),
  "wrapped_key": string (hex, 17-512 bytes ciphertext including tag),
  "nonce":       string (24 bytes, hex)
}
Auth: Bearer token + X-Session-ID

Response 201 (created) or 200 (updated): the stored file key object.
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Malformed body, invalid key type, or invalid hex lengths |
| 401 | UNAUTHORIZED | No auth header |
| 404 | FILE_NOT_FOUND | File does not exist or is not owned by the user |
| 500 | INTERNAL_ERROR | Failed to store file key |

### DELETE /vault/keys/{file_id}
Delete the authenticated user's wrapped key for a file.

```
No body required.
Auth: Bearer token + X-Session-ID

Response 200:
{ "status": "deleted" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | No auth header |
| 404 | FILE_KEY_NOT_FOUND | Wrapped key does not exist for this file |
| 500 | INTERNAL_ERROR | Failed to delete file key |

## Admin

All admin endpoints require `Authorization: Bearer <admin_token>`. The admin token is obtained from PocketBase directly — not through the app's auth endpoints.

### GET /admin/sessions
List all sessions across all users, including their `approved` flag.

```
No body required.
Auth: Bearer (admin token)

Response 200:
[
  {
    "id": "...",
    "user_id": "...",
    "device_name": "iPhone 16",
    "ip": "...",
    "user_agent": "...",
    "approved": false,
    "created_at": "..."
  }
]
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | Missing or invalid admin token |
| 404 | NO_SESSIONS | No sessions found |
| 500 | INTERNAL_ERROR | Failed to list sessions |

### POST /admin/sessions/{id}/approve
Approve a pending session in the PocketBase `sessions` collection.

```
No body required.
Auth: Bearer (admin token)

Response 200:
{
  "session_id": "...",
  "approved": true
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | SESSION_ID_REQUIRED | Missing session id in path |
| 401 | UNAUTHORIZED | Missing or invalid admin token |
| 404 | SESSION_NOT_FOUND | Session does not exist |
| 500 | INTERNAL_ERROR | Failed to update session |

### DELETE /admin/sessions/{id}
Revoke any user's session.

```
No body required.
Auth: Bearer (admin token)

Response 200:
{ "status": "revoked" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | SESSION_ID_REQUIRED | Missing session id in path |
| 401 | UNAUTHORIZED | Missing or invalid admin token |
| 404 | SESSION_NOT_FOUND | Session does not exist |
| 500 | INTERNAL_ERROR | Failed to revoke session |

### GET /admin/users/{id}/quota
Get a user's storage quota.

```
No body required.
Auth: Bearer (admin token)

Response 200:
{
  "id":          "...",
  "user_id":     "...",
  "quota_bytes": 53687091200,
  "usage_bytes": 123456
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | Missing or invalid admin token |
| 404 | QUOTA_NOT_FOUND | Quota record not found for user |

### PUT /admin/users/{id}/quota
Set a user's storage quota. Replaces the quota_bytes value.

```
Body (JSON):
{
  "quota_bytes": int (required, >= 0)
}
Auth: Bearer (admin token)

Response 200:
{
  "user_id":     "...",
  "quota_bytes": 107374182400
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing or negative quota_bytes |
| 401 | UNAUTHORIZED | Missing or invalid admin token |
| 500 | INTERNAL_ERROR | Failed to update quota |

### PUT /admin/users/{id}/tier
Change a user's tier (e.g. "free", "pro").

```
Body (JSON):
{
  "tier": string (required)
}
Auth: Bearer (admin token)

Response 200:
{
  "user_id": "...",
  "tier":     "pro"
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 400 | INVALID_REQUEST | Missing tier value |
| 401 | UNAUTHORIZED | Missing or invalid admin token |
| 500 | INTERNAL_ERROR | Failed to update tier |

### POST /admin/cleanup
Trigger soft-delete and hard-delete cleanup jobs asynchronously.

```
No body required.
Auth: Bearer (admin token)

Response 200:
{ "status": "cleanup started" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | Missing or invalid admin token |

### GET /admin/stats
Server health check.

```
No body required.
Auth: Bearer (admin token)

Response 200:
{ "status": "ok" }
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | Missing or invalid admin token |

### GET /admin/access
Returns aggregated per-IP access statistics from the durable access log plus
recent request events. Share tokens and query strings are redacted before
logging.

```
Query:
  limit int (optional, default 100, max 1000, recent event count)
Auth: Bearer (admin token)

Response 200:
{
  "total_requests": 12,
  "unique_ips": 2,
  "ips": [
    {
      "ip": "203.0.113.7",
      "requests": 9,
      "first_seen": "2026-12-29T12:00:00Z",
      "last_seen": "2026-12-29T12:05:00Z",
      "last_method": "GET",
      "last_path": "/files",
      "last_status": 200,
      "last_user_agent": "curl/8.0"
    }
  ],
  "recent": [ ...AccessEvent... ]
}
```

Errors:
| Status | Code | Scenario |
|--------|------|----------|
| 401 | UNAUTHORIZED | Missing or invalid admin token |
