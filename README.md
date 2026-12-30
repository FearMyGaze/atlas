# Atlas

Zero-knowledge encrypted file storage backend. Server-side URL downloads are encrypted at rest with XChaCha20-Poly1305 chunked AEAD, and client uploads remain end-to-end encrypted. The server never sees encryption keys — keys are derived from a passphrase + random salt via Argon2id.

## Stack

- **Language**: Rust (edition 2021) with Axum + Tokio in `atlas-server/src/`
- **Database**: [PocketBase](https://pocketbase.io) (auth, metadata, admin UI on `:8090`)
- **Storage**: Local encrypted filesystem under `{DATA_PATH}/{userId}/{videos,sounds,images,docs,other,thumb,tmp}/` (mounted to `/data` in Docker)
- **Networking**: [Cloudflare Tunnel](https://developers.cloudflare.com/cloudflare-one/connections/connect-apps/) named (`deploy/docker-compose.cloudflare.yml`, deployed at `https://atlas.teelaylay.party`) or quick (`deploy/docker-compose.cloudflare-quick.yml`), [Tailscale](https://tailscale.com) (`deploy/docker-compose.tailscale.yml`), or [ngrok](https://ngrok.com) (`deploy/docker-compose.remote.yml`), all with database session approval

## Key Features

- **Chunked upload**: 10MB chunks, concatenated server-side
- **Authenticated encryption**: XChaCha20-Poly1305 chunked AEAD (1 MiB chunks, header+chunk AAD), key derived via Argon2id (mem=32MiB, time=2, threads=4). Legacy AES-256-CTR + HMAC-SHA256 files remain decryptable.
- **Seekable encrypted streaming**: each AEAD chunk is independently authenticated, enabling Range requests and client-side byte-range decryption
- **Database session approval**: optional `REQUIRE_APPROVED_SESSIONS=true` gate requiring each session to be approved in PocketBase (`403 SESSION_NOT_APPROVED` until approved)
- **URL downloads**: `POST /downloads` downloads via yt-dlp, encrypts, and stores; each request is logged and recorded (without the passphrase) and can be listed per user via `GET /downloads/requests`
- **Cross-device file listing**: `GET /files` lists all non-deleted files for the authenticated user
- **Thumbnails**: video (random frame), audio (cover art), image (100x100) — encrypted, client decrypts
- **Quota**: per-user storage limits, blocks uploads (413) and downloads (403)
- **Inactivity cleanup**: 90d soft delete → 90d hard delete
- **Folder sharing**: per-folder per-user permissions (view/write), owner-only grant/revoke
- **Session management**: multi-device sessions, remote logout, account password change (`PUT /auth/password`) that rotates the current token and revokes other sessions
- **Rate limiting**: per-client-IP in-memory token bucket (10 rps, burst 20) with a stricter limiter on `/auth/login`, `/auth/register`, and `/auth/password` (2 rps, burst 5); trusted-proxy aware `X-Forwarded-For` handling and a capped bucket table
- **Upload/download hardening**: 24h upload sessions with metadata/bounds/quota enforcement, active-upload and pending-session caps, SSRF-checked URL downloads, streaming encryption, safe RFC 5987 `Content-Disposition`
- **i18n**: localized error messages (en, gr)
- **Integrity checks**: weekly cron verifies file hashes

## Project Layout

```text
atlas-server/              Rust backend crate, tests, PocketBase migrations, Dockerfiles
deploy/              Compose files, ngrok policy, Tailscale config, PocketBase image
docs/                API reference, migration guide, security/operations notes
atlas-android/       Android client (Kotlin + Jetpack Compose, static server URL at build time)
data/                Runtime encrypted file storage (gitignored contents)
tmp/                 Runtime temp storage (gitignored contents)
HANDOFF.md           Session continuity notes (current state, decisions, next steps)
```

See `docs/SECURITY.md` for the security audit, per-IP access tracking, and remote-access checklist.

## Quick Start

```bash
cp .env.example .env   # adjust credentials / storage paths
# Optional: an empty cookies.txt is fine if you don't download from YouTube
touch cookies.txt
make docker-up
```

Or directly:

```bash
docker compose --project-directory . --env-file .env -f deploy/docker-compose.yml up -d
```

Runs PocketBase + app server. API at `http://127.0.0.1:8080`, PocketBase admin UI
at `http://127.0.0.1:8090/_/`. Published ports bind to loopback only.

### Remote Access with Cloudflare Tunnel (No App Required)

Cloudflare Tunnel gives users a normal public HTTPS URL without installing
Tailscale or exposing router ports. End users only install the Atlas app; app
authentication, session approval, rate limiting, and encryption remain
unchanged. Cloudflare's Free plan does not charge per GB, though heavy media
traffic remains subject to Cloudflare's plan limits/terms and proxied
streaming behavior.

**Quick tunnel (no Cloudflare account or domain needed):**

```bash
make docker-up-cloudflare-quick
make cloudflare-url   # prints the current https://<random>.trycloudflare.com URL
```

The quick tunnel uses `deploy/docker-compose.cloudflare-quick.yml`. The URL is
random and changes whenever the `cloudflared` container restarts, so it is best
for testing/MVP. It still removes orphaned ingress containers (ngrok, Tailscale)
and applies the remote hardening. For temporary testing, set
`atlas.serverUrl` in `atlas-android/local.properties` to the URL printed by
`make cloudflare-url` and rebuild the app, then login and approve the session.
Note: quick-tunnel DNS was previously returning NXDOMAIN/Error 1016 in this
environment; the named tunnel below is the active working deployment.

**Named tunnel (stable custom domain, still free; currently deployed):**

The active deployment uses domain `teelaylay.party` with public URL
`https://atlas.teelaylay.party`:

1. Put a domain on Cloudflare nameservers (Free plan). Here: `teelaylay.party`
   (active in Cloudflare).
2. Create a remotely managed **cloudflared** tunnel (here named `atlas`) and
   point its ingress at `http://app:8080` (the app container name on the Compose
   network). This can be done in Cloudflare Zero Trust → Networks → Tunnels, or
   with the `cf` CLI:

   ```bash
   cf tunnels create --config-source cloudflare --name atlas
   cf tunnels config update <tunnel-id> --tunnel-config-ingress \
     '[{"hostname":"atlas.teelaylay.party","service":"http://app:8080"},{"service":"http_status:404"}]'
   cf dns records create --zone teelaylay.party --body \
     '{"type":"CNAME","name":"atlas","content":"<tunnel-id>.cfargotunnel.com","proxied":true,"ttl":1}'
   ```

3. Add the tunnel token to `.env` (never commit it):

   ```text
   CLOUDFLARE_TUNNEL_TOKEN=<token from the Cloudflare dashboard or `cf tunnels token get <tunnel-id>`>
   ```

4. Set a strong unique `POCKETBASE_ADMIN_PASSWORD` (at least 12 characters, not
   `changeme123`), then start Atlas:

   ```bash
   make docker-up-cloudflare
   ```

   Or directly:

   ```bash
   docker compose --project-directory . --env-file .env \
     -f deploy/docker-compose.yml \
     -f deploy/docker-compose.cloudflare.yml up -d
   ```

5. Configure the Android app's static server URL in
   `atlas-android/local.properties` (no server URL field is shown on the
   sign-in/sign-up screen) and rebuild:

   ```properties
   atlas.serverUrl=https://atlas.teelaylay.party
   ```

   Then login and approve the session. `curl -sS -o /dev/null -w '%{http_code}\n'
   https://atlas.teelaylay.party/auth/me` should return `401` unauthenticated.
   `make docker-logs` shows `app`/`pocketbase` logs; use
   `docker logs atlas-cloudflared-1` for connector status.

The Cloudflare overrides force `REQUIRE_APPROVED_SESSIONS=true`,
`AUTO_APPROVE_SESSIONS=false`, `DISABLE_RATE_LIMIT=false`,
`DISABLE_ENCRYPTION=false`, and default `ALLOW_REGISTRATION=false`. Published
app and PocketBase ports stay bound to `127.0.0.1` only. `make docker-down`
(and all remote `up` targets) use `--remove-orphans`, so only one ingress runs at
a time. Never commit `CLOUDFLARE_TUNNEL_TOKEN` or `.env`.

### Remote Access with Tailscale in Docker (Private, No Traffic Fees)

Tailscale is the recommended remote option for large file transfers: it has no
per-GB traffic charges on the free personal plan, requires no public port or
port forwarding, and only devices in your tailnet can reach the server. The
`tailscale` sidecar runs in **userspace networking mode** (`TS_USERSPACE=true`),
so it works inside Docker on macOS/OrbStack without `/dev/net/tun` or extra
capabilities. Tailscale Serve terminates HTTPS for
`https://${TS_HOSTNAME}.<tailnet>.ts.net` and proxies to `app:8080`.

Before starting Tailscale mode:

1. In the Tailscale admin console, enable **MagicDNS** and **HTTPS
   Certificates** (DNS settings).
2. Add a Tailscale auth key to `.env` (Settings → Keys → Generate auth key;
   reusable recommended), or leave `TS_AUTH_KEY` empty for the first start and
   authenticate interactively using the URL printed in the container logs.
   Optionally set `TS_HOSTNAME=atlas` (default) to choose the machine name.
   Never commit `TS_AUTH_KEY` or `.env`.
3. Set a strong unique `POCKETBASE_ADMIN_PASSWORD` (at least 12 characters, not
   `changeme123`) in `.env`, as required in remote mode.
4. Start Atlas with the Tailscale override (this also removes an orphaned ngrok
   container if one was running):

   ```bash
   make docker-up-tailscale
   ```

   Or directly:

   ```bash
   docker compose --project-directory . --env-file .env \
     -f deploy/docker-compose.yml \
     -f deploy/docker-compose.tailscale.yml up -d
   ```

5. Install the Tailscale app on the phone, sign in to the same tailnet, and
   connect. Set `atlas.serverUrl` in `atlas-android/local.properties` to
   `https://atlas.<your-tailnet>.ts.net` (find the MagicDNS name with
   `make docker-logs` or the Tailscale admin console) and rebuild the app, then
   login as usual. New sessions still require approval in PocketBase
   (`sessions.approved = true`) or via `POST /admin/sessions/{id}/approve`.

The Tailscale override keeps `REQUIRE_APPROVED_SESSIONS=true`,
`AUTO_APPROVE_SESSIONS=false`, `DISABLE_RATE_LIMIT=false`,
`DISABLE_ENCRYPTION=false`, and defaults `ALLOW_REGISTRATION=false`. State is
stored in the `ts_data` Compose volume, so the node stays logged in across
restarts. To switch back to ngrok or local mode, run `make docker-down` first;
`make docker-up-tailscale`, `make docker-up-cloudflare`, and
`make docker-up-remote` use `--remove-orphans` so only one ingress runs at a
time. All Tailscale clients must have the Tailscale app connected to the
tailnet.

### Remote Access with ngrok (Database-Approved Sessions)

Remote access through ngrok requires an ngrok account and authtoken. The remote
Compose override adds an `ngrok` agent service (HTTPS endpoint managed by ngrok),
enables database session approval (`REQUIRE_APPROVED_SESSIONS=true`), forces rate
limiting on, disables public registration by default, and applies an ngrok edge
traffic policy (`deploy/ngrok/traffic-policy.yml`).

Before starting remote mode, set a strong unique `POCKETBASE_ADMIN_PASSWORD`
(at least 12 characters, not `changeme123`) in `.env`. In remote mode the app
refuses to start with default/weak admin credentials or with
`DISABLE_RATE_LIMIT=true`.

1. Add `NGROK_AUTHTOKEN=<your token>` and a strong `POCKETBASE_ADMIN_PASSWORD` to `.env`.
2. Start Atlas with the remote override:

   ```bash
   make docker-up-remote
   ```

   Or directly:

   ```bash
   docker compose --project-directory . --env-file .env \
     -f deploy/docker-compose.yml -f deploy/docker-compose.remote.yml up -d
   ```

3. The ngrok URL is shown in `make docker-logs` / `docker compose ... logs ngrok`
   and in the ngrok dashboard (`https://dashboard.ngrok.com/endpoints`). Set
   `atlas.serverUrl` in `atlas-android/local.properties` to that HTTPS URL,
   rebuild the app, and login normally
   (registration is disabled unless you set `ALLOW_REGISTRATION=true`; otherwise create users
   in the PocketBase admin UI). New sessions are created with `approved=false` in the
   PocketBase `sessions` collection. Until approved, protected endpoints return
   `403 SESSION_NOT_APPROVED`. Pending sessions are capped per user (10).
   New Android builds use the static bundled URL from `local.properties`
   (`https://atlas.teelaylay.party` currently); there is no editable Server URL
   field on the sign-in/sign-up screen.
4. Approve the new session. Either use the PocketBase admin UI
   (`http://localhost:8090/_/` → `sessions` collection → set `approved` to `true`),
   or call the admin endpoint with a PocketBase admin token:

   ```bash
   curl -X POST http://localhost:8080/admin/sessions/<session_id>/approve \
     -H "Authorization: Bearer <admin_token>"
   ```

   `GET http://localhost:8080/admin/sessions` lists sessions (including `approved`)
   and `DELETE http://localhost:8080/admin/sessions/<session_id>` revokes one.
5. Revoke a device by deleting/revoking its session (user endpoint
   `DELETE /auth/sessions/{id}`, admin endpoint `DELETE /admin/sessions/{id}`,
   or delete the record in PocketBase).

With `REQUIRE_APPROVED_SESSIONS=true`, every authenticated request validates the
session record in PocketBase and checks its `approved` flag before reaching the
handler. Login/register themselves are allowed so clients can obtain the pending
session id. Without a remote override (`REQUIRE_APPROVED_SESSIONS=false`),
local development works as before. The base Compose file does not run ngrok or
Tailscale unless you use the corresponding override.

In base and remote Compose files, published ports bind to
`127.0.0.1` only (`127.0.0.1:8080` for the API, `127.0.0.1:8090` for the
PocketBase admin UI). Remote traffic must go through the ngrok or Tailscale
ingress container, not a direct public port. The app container runs as a non-root user with a
read-only root filesystem, `no-new-privileges`, and all Linux capabilities
dropped. The PocketBase service is built from the official PocketBase 0.22.57
release binary with checksum verification (`deploy/pocketbase/Dockerfile`); its
entrypoint uses only `CHOWN`/`SETUID`/`SETGID` to repair pre-existing volume
ownership and then runs the PocketBase server as non-root uid 1000.

### External HDD / Separate Storage Path (OrbStack)

The app container stores files under `/data` and temporary processing files under
`/tmp`; PocketBase stores its database and metadata under `/pb_data`. All three are
bind-mounted from host paths configured in `.env`. OrbStack mounts host paths
(including `/Volumes/...` external disks) directly without Docker Desktop-style
file-sharing settings.

**Before the external disk is connected**, keep the defaults (`DATA_HOST_PATH=./data`,
`PB_DATA_HOST_PATH=./pb_data`, `TMP_HOST_PATH=./tmp`) or leave the variables unset.
`deploy/compose.sh` creates these local directories automatically, and `.gitignore`
excludes all runtime data under `data/`, `tmp/`, and `pb_data/` from git.

**After connecting the external HDD:**

```bash
# 1. Confirm the mount name
ls /Volumes

# 2. Optional: copy existing data to the external disk
rsync -a ./data/ "/Volumes/ExternalHDD/atlas/data/"
rsync -a ./pb_data/ "/Volumes/ExternalHDD/atlas/pb_data/"

# 3. Set in .env (create the folders first, or let deploy/compose.sh do it)
# DATA_HOST_PATH=/Volumes/ExternalHDD/atlas/data
# PB_DATA_HOST_PATH=/Volumes/ExternalHDD/atlas/pb_data
# TMP_HOST_PATH=./tmp

# 4. Check resolved paths and recreate the containers
make storage-status
make docker-up  # or: make docker-up-cloudflare / make docker-up-tailscale / make docker-up-remote
```

The host paths are mounted as:

- `${DATA_HOST_PATH:-./data}` → `/data` (encrypted user files, thumbnails, uploads)
- `${PB_DATA_HOST_PATH:-./pb_data}` → `/pb_data` (PocketBase database/metadata)
- `${TMP_HOST_PATH:-./tmp}` → `/tmp` (yt-dlp / ffmpeg temporary files; kept on local disk by default)

All bind mounts use `create_host_path: false`. Use `make` targets (or
`./deploy/compose.sh` directly) so storage paths are resolved first:

- If a configured `/Volumes/...` external disk is not mounted (or the configured
  directory is unavailable), Atlas prints a warning and falls back to the local
  `./data`, `./pb_data`, and `./tmp` directories on the Mac.
- A mounted external disk is used even if its target folder is still empty; the
  folder is created automatically if the mounted disk/parent exists.
- If `DATA_HOST_PATH`, `PB_DATA_HOST_PATH`, or `TMP_HOST_PATH` is blank, the local
  default is used.
- Raw `docker compose` commands bypass the fallback check and will fail closed if the
  configured bind source is missing.

`make storage-status` prints the resolved host paths. Make sure OrbStack is up to date
so containers mounting external volumes start reliably after login/reboot.

If you switch `DATA_HOST_PATH` or `PB_DATA_HOST_PATH` while data already exists at the
old path, move that data to the new path first so existing PocketBase file records
still resolve to the same files. The old `atlas_pb_data` Docker volume (if upgrading
from an earlier setup) can be copied into `./pb_data` with:

```bash
make docker-down
docker run --rm -v atlas_pb_data:/from:ro -v "$PWD/pb_data:/to" alpine:3.21 \
  sh -c 'cp -a /from/. /to/'
make docker-up
```

To run without Compose, pass the mounts explicitly:

```bash
docker run -v "/Volumes/ExternalHDD/atlas/data:/data" -e DATA_PATH=/data \
  -v "$PWD/pb_data:/pb_data" \
  -v "$PWD/tmp:/tmp" -e TMP_PATH=/tmp -p 8080:8080 atlas
```

### Local Development

Requires Rust (stable), PocketBase, and ffmpeg. The server reads env vars directly
(it does not auto-load `.env`):

```bash
cargo build --release
POCKETBASE_URL=http://localhost:8090 \
  DATA_PATH=./data TMP_PATH=./tmp \
  DISABLE_RATE_LIMIT=true cargo run
```

Or run all checks locally:

```bash
cargo fmt --check
cargo clippy --all-targets -- -D warnings
cargo test
```

## Android Client

The Android client lives in `atlas-android/` (Kotlin + Jetpack Compose Material
3, package `com.atlas.app`, minSdk 26). The server URL is static and configured
at build time in `atlas-android/local.properties`:

```properties
atlas.serverUrl=https://atlas.teelaylay.party
```

The sign-in/sign-up screen has no editable Server URL field; it always uses the
bundled URL, and existing stored/manually-entered server URLs are replaced with
the bundled value on load. Remote URLs require HTTPS (release builds are
HTTPS-only; debug builds allow cleartext HTTP for localhost/LAN testing).

```bash
cd atlas-android
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

On a connected phone:

```bash
adb devices
adb -s <device> install -r app/build/outputs/apk/debug/app-debug.apk
```

See [atlas-android/README.md](atlas-android/README.md) for client features and
build details. Account login password change, client-side encrypted key vault
with recovery key, biometric lock, streaming Range playback, URL downloads,
folder sharing, and public share links are implemented in the client.

## Configuration

| Env Var | Default | Description |
|---------|---------|-------------|
| `DATA_HOST_PATH` | `./data` | Host directory bind-mounted to `/data` (Docker Compose only) |
| `PB_DATA_HOST_PATH` | `./pb_data` | Host directory bind-mounted to `/pb_data` for PocketBase (Docker Compose only) |
| `TMP_HOST_PATH` | `./tmp` | Host directory bind-mounted to `/tmp` (Docker Compose only) |
| `PORT` | `8080` | HTTP listen port |
| `DATA_PATH` | `/data` | Root directory for user files (Compose uses `/data`) |
| `TMP_PATH` | `/data/tmp` | Temp directory for yt-dlp/ffmpeg processing (Compose sets `/tmp`) |
| `POCKETBASE_URL` | `http://pocketbase:8090` | PocketBase server URL |
| `POCKETBASE_ADMIN_EMAIL` | `admin@atlas.local` | PocketBase admin email (must not be empty in remote mode) |
| `POCKETBASE_ADMIN_PASSWORD` | `changeme123` | PocketBase admin password; remote mode refuses default/weak (min 12 chars) values |
| `REQUIRE_APPROVED_SESSIONS` | `false` | Require sessions to have `approved=true` in PocketBase before authenticated requests are allowed; remote override forces `true` |
| `AUTO_APPROVE_SESSIONS` | `false` | Testing only: auto-approve newly created sessions and treat existing pending sessions as approved even when `REQUIRE_APPROVED_SESSIONS=true` |
| `ALLOW_REGISTRATION` | `true` | Allow public `POST /auth/register`; remote override defaults to `false` |
| `CLOUDFLARE_TUNNEL_TOKEN` | — | Cloudflare named-tunnel token (used by `deploy/docker-compose.cloudflare.yml`; not needed for quick tunnels) |
| `TS_AUTH_KEY` | — | Tailscale auth key (used by `deploy/docker-compose.tailscale.yml`; leave empty for interactive login via container logs) |
| `TS_HOSTNAME` | `atlas` | Tailscale machine name, resulting in `https://atlas.<tailnet>.ts.net` |
| `NGROK_AUTHTOKEN` | — | ngrok agent authtoken (used by `deploy/docker-compose.remote.yml`) |
| `ACCESS_LOG_PATH` | `/data/.atlas/access.jsonl` | Durable per-request IP access log (share tokens/query strings redacted) |
| `ACCESS_LOG_MAX_BYTES` | `52428800` | Access log rotation threshold before rotating to `.1` |
| `DEFAULT_QUOTA` | `53687091200` | Default per-user quota (50GB) |
| `DISABLE_RATE_LIMIT` | `false` | Disable rate limiting (local dev/tests only; forbidden in remote mode) |
| `RATE_LIMIT_RPS` / `RATE_LIMIT_BURST` | `10` / `20` | Per-client-IP token bucket for normal routes |
| `AUTH_RATE_LIMIT_RPS` / `AUTH_RATE_LIMIT_BURST` | `2` / `5` | Stricter per-client-IP token bucket for `/auth/login`, `/auth/register`, and `/auth/password` |
| `MAX_DOWNLOAD_SIZE` | `2147483648` | Maximum plaintext size (bytes) for `POST /downloads` (capped by remaining quota) |
| `DOWNLOAD_TIMEOUT_SECONDS` | `600` | yt-dlp timeout for `POST /downloads` |
| `MAX_CHUNK_SIZE` | `10485760` | Upload chunk size limit (bytes) |
| `MAX_BODY_SIZE` | `10485760` | Request body limit (bytes) |
| `YT_COOKIES_FILE` | — | Path to cookies.txt for YouTube auth |
| `ARGON2_MEMORY` | `32768` | Argon2id memory (KB) |
| `ARGON2_TIME` | `2` | Argon2id iterations |
| `ARGON2_THREADS` | `4` | Argon2id parallelism |
| `POCKETBASE_VERSION` | `0.22.57` | Official PocketBase version built by `deploy/pocketbase/Dockerfile` |

## Running Tests

```bash
cargo test   # unit tests (crypto, middleware/routing, range serving)
make tests   # full Docker integration suite against PocketBase + app
```

Unit tests run locally without Docker. The integration suite runs inside the
Rust test container defined in `atlas-server/Dockerfile.test`.

## File Format (Encrypted)

New server-side encrypted downloads use version 2 (XChaCha20-Poly1305 AEAD):

```text
magic "ATLAS2\0\0"(8) || version(1)=2 || flags(1)=0 || reserved(2) ||
salt(16) || nonce_prefix(16) || plaintext_size(8 BE) || chunk_count(4 BE) ||
reserved(8) || [1MiB chunk ciphertext + 16-byte Poly1305 tag]...
```

- Argon2id derives 64 bytes from passphrase + salt; the first 32 bytes are the AEAD key
- Each 1 MiB chunk uses nonce `nonce_prefix(16) || chunk_index(8 BE)` and AAD
  `header(64) || chunk_index(8 BE)`
- Chunk ciphertexts have a fixed size (plaintext + 16-byte tag), so a client can
  parse the header and fetch only the byte ranges it needs
- `POST /downloads` returns `encryption: "xchacha20poly1305"` and `encryption_version: 2`
- Clients should detect the `ATLAS2\0\0` magic; older files use the legacy
  `salt(16) || counter_start(8) || meta_mac(32) || chunk_count(4) || chunk_macs(N*32) || CTR_ciphertext`
  (AES-256-CTR + per-chunk HMAC-SHA256) format, which the server can still decrypt/verify.
  Existing files on disk are not rewritten automatically.

## API

See [API.md](API.md) for full endpoint documentation.
