# Atlas Security & Operations Notes

## Per-IP Access Tracking

Every HTTP request that reaches the server is appended as a JSON line to the
durable access log:

- Default path: `/data/.atlas/access.jsonl` (host: `data/.atlas/access.jsonl`)
- Override with `ACCESS_LOG_PATH`
- Rotation threshold: `ACCESS_LOG_MAX_BYTES` (default 50 MiB); the current log
  rotates to `access.jsonl.1`
- Recorded fields: RFC 3339 timestamp, effective client IP, HTTP method, path,
  response status, and truncated user agent
- Never recorded: Authorization headers, request bodies, query strings, or
  share tokens (`/shares/<token>` is stored as `/shares/{redacted}`)

The effective IP honors `X-Forwarded-For` only when the direct peer is a
loopback/private-network reverse proxy (for example the Cloudflare Tunnel sidecar), using
the rightmost forwarded entry. Public peers cannot spoof their IP.

Admins can inspect aggregated stats through:

```bash
curl -H "Authorization: Bearer <admin_token>" \
  "http://127.0.0.1:8080/admin/access?limit=200"
```

## Hardening Applied During Audit

- Remote mode now fails closed if combined with `AUTO_APPROVE_SESSIONS=true` or
  `DISABLE_ENCRYPTION=true`; the remote Compose override explicitly forces both
  off.
- App host port now binds to `127.0.0.1:8080` only (not `0.0.0.0`); remote
  access must go through the Cloudflare Tunnel ingress container.
- Admin credentials in `.env` rotated to a strong non-default password (the
  PocketBase entrypoint updates the admin on restart).
- Sessions bind the presented JWT to the stored `token_hash`; `POST /auth/refresh` rebinds the hash so revoked sessions cannot be reused with another session ID. Session metadata (device name / user agent) is capped before storage.
- Account password changes (`PUT /auth/password`) verify the current password, update only the PocketBase login credential, rotate the JWT token key, rebind the calling session, and revoke all other sessions. Login passwords are separate from the client-side vault passphrase and file encryption keys; the server never sees the vault passphrase or plaintext file keys.
- Folder create/rename validates names, parent ownership, and cycle prevention;
  recursive folder deletion removes file records, wrapped file keys, and
  thumbnails; repeated file delete no longer double-decrements quota.
- Account deletion removes user files from disk, thumbnails, file/vault/folder/
  share/quota/session metadata.
- PocketBase filter literals are escaped and external IDs validated.
- Weekly integrity checks now scan all file records (previously the listing filter matched no user) and mark hash mismatches as `corrupted`.
- Request body limits, SSRF URL checks, path-safe IDs, per-IP rate limiting,
  browser blocking, security headers, and no-store caching remain enabled.

## Residual Risks / Operational Checklist

- Keep `.env` private; never commit `CLOUDFLARE_TUNNEL_TOKEN`, `.env`,
  `cookies.txt`, or runtime `data/`.
- Use `REQUIRE_APPROVED_SESSIONS=true` in remote mode and approve device
  sessions explicitly in PocketBase (`sessions.approved = true`) or via
  `POST /admin/sessions/{id}/approve`.
- Server-side URL downloads invoke `yt-dlp`/`ffmpeg`; keep the container image
  rebuilt regularly to pick up upstream security fixes.
- The Cloudflare Tunnel connector (`cloudflared`) is the only intended remote
  ingress. Cloudflare Tunnel is public (HTTPS terminated at Cloudflare edge);
  keep session approval and rate limiting enabled, and use Cloudflare Access
  if an extra auth layer is desired. The named tunnel needs
  `CLOUDFLARE_TUNNEL_TOKEN`. Do not publish PocketBase port 8090 or app port
  8080 to the internet.
- Server-side URL downloads invoke `yt-dlp` after DNS preflight, but third-party
  extractors follow redirects and may re-resolve hosts. Keep the app container
  network-isolated from sensitive infrastructure and avoid relying on URL
  download SSRF checks as a complete network boundary.
- No security audit can prove the absence of unknown vulnerabilities or
  upstream zero-days. Keep Docker images, Rust dependencies, PocketBase, ffmpeg,
  deno, and yt-dlp updated, and run `cargo audit` / image scans regularly.

## Encrypted notification history

- Android does not post system/foreground notifications for transfer progress or URL download results. Users see notification history inside the app.
- The server stores only opaque client-encrypted notification records (`notifications` collection: `ciphertext`, `nonce`, `key_id`). The per-device notification key is generated on-device and stored in the Keystore-encrypted local preferences; the server never receives the key or plaintext content.
- Notification payloads exclude passphrases and other secrets. URL download passphrases remain device-local.
- Notification records are removed when the account is deleted (user metadata cleanup).
