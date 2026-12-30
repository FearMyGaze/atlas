# Atlas Session Handoff

_Last updated: 2026-12-30_

This file is the continuity document for starting a new coding session on Atlas. It summarizes the goal, architecture, decisions, current state, known issues, and next steps. Do not put secrets in this file. Keep it updated after every change.

## Current Goal

- Keep the Android client simple: **end users must NOT need to install Tailscale or any VPN app**.
- Avoid paid tunnel traffic costs (ngrok traffic limits) while allowing an MVP with many GB of files.
- Current direction: **Cloudflare named tunnel** on the user's domain `teelaylay.party` (free tier, stable public HTTPS URL, no end-user app).
- **Working remote URL: `https://atlas.teelaylay.party`** (named tunnel `atlas`, ingress `http://app:8080`, proxied DNS CNAME). Verified unauthenticated `GET /auth/me` returns `401` with Cloudflare security headers.

## Hard Constraints

- Zero-knowledge storage: server must never see/log plaintext passphrases, vault keys, recovery keys, or file encryption keys.
- Account login password is separate from the client-side vault passphrase; changing login password must not affect file encryption keys.
- Preserve existing API/error/crypto behavior and legacy AES-256-CTR/HMAC compatibility.
- Android app: Kotlin + Jetpack Compose Material 3, package `com.atlas.app`, minSdk 26, HTTPS required for non-local servers. Server URL is static/bundled at build time via `atlas-android/local.properties` (`atlas.serverUrl=https://atlas.teelaylay.party`); the sign-in/sign-up screen has no editable Server URL field.
- Never print or commit `.env`, `NGROK_AUTHTOKEN`, `TS_AUTH_KEY`, `CLOUDFLARE_TUNNEL_TOKEN`, PocketBase admin credentials, vault/passphrase data, or runtime `data/` / `pb_data/`.
- Remote mode must keep: `REQUIRE_APPROVED_SESSIONS=true`, `AUTO_APPROVE_SESSIONS=false`, `DISABLE_RATE_LIMIT=false`, `DISABLE_ENCRYPTION=false`, `ALLOW_REGISTRATION=false` by default, and strong non-default PocketBase admin password.
- App/PocketBase published host ports stay loopback-only (`127.0.0.1:8080` and `127.0.0.1:8090`). Only the ingress sidecar (`ngrok`, `cloudflared`, or `tailscale`) is public/tailnet-facing.
- Data/tmp/pb_data are gitignored runtime storage. External HDD paths are bind mounts; changing paths does not migrate data.

## Project Layout

- `atlas-server/` — Rust/Axum backend, PocketBase integration, migrations, Dockerfiles, tests.
- `atlas-android/` — Android app (static server URL configured in `local.properties` at build time).
- `deploy/` — Docker Compose files, ingress configs, PocketBase image, ngrok policy, Tailscale serve config.
- `docs/` — `API.md`, `SECURITY.md`, `RUST_MIGRATION_AGENT.md`, `endpoints.json`.
- `README.md`, `Agents.md` — setup/operations docs and agent guide.
- Runtime local dirs: `data/`, `pb_data/`, `tmp/`.
- Phone used previously via ADB: `192.168.1.66:40621` (may be disconnected/reconnect with `adb devices`).

## Remote Ingress Modes Implemented

All remote overrides apply the same hardened app env and remove orphan containers with `--remove-orphans`, so only one ingress runs at a time.

| Mode | Compose file | Start command | Notes |
|------|--------------|---------------|-------|
| Local | `deploy/docker-compose.yml` | `make docker-up` | Loopback only; no remote ingress |
| Cloudflare quick tunnel | `deploy/docker-compose.cloudflare-quick.yml` | `make docker-up-cloudflare-quick` | No account/token/domain; runs `cloudflared tunnel --no-autoupdate --url http://app:8080`; random `https://<random>.trycloudflare.com` URL changes on restart. Get URL with `make cloudflare-url` (reads `atlas-cloudflared-1` logs). |
| Cloudflare named tunnel | `deploy/docker-compose.cloudflare.yml` | `make docker-up-cloudflare` | Requires Cloudflare account + domain on Cloudflare; set `CLOUDFLARE_TUNNEL_TOKEN` in `.env`; public hostname service must be `http://app:8080`. Runs `cloudflared tunnel --no-autoupdate run` with `TUNNEL_TOKEN`. |
| Tailscale in Docker | `deploy/docker-compose.tailscale.yml` | `make docker-up-tailscale` | Userspace networking (`TS_USERSPACE=true`, no `/dev/net/tun`), works on macOS/OrbStack, `TS_AUTH_ONCE=true`, `ts_data` volume, `deploy/tailscale/serve.json` uses `${TS_CERT_DOMAIN}` -> `http://app:8080`. **End users would need Tailscale app — currently rejected by user.** Needs MagicDNS + HTTPS Certificates enabled in Tailscale admin console. |
| ngrok | `deploy/docker-compose.remote.yml` | `make docker-up-remote` | Existing fallback; requires `NGROK_AUTHTOKEN`; traffic cost is the original problem. |

`deploy/compose.sh` modes: `--remote`, `--tailscale`, `--cloudflare`, `--cloudflare-quick`, plus `--status`. Modes are mutually exclusive; invalid combo exits 2. `Makefile` has corresponding `docker-up-*` targets. `docker-down` uses base compose with `--remove-orphans`.

### Cloudflare / ingress files changed

- Added `deploy/docker-compose.cloudflare.yml`.
- Added `deploy/docker-compose.cloudflare-quick.yml`.
- Added `deploy/docker-compose.tailscale.yml`.
- Removed Tailscale service from base `deploy/docker-compose.yml` (and removed base `ts_data` volume) so local mode never starts it; Tailscale service now lives in its override and no longer needs `/dev/net/tun`, `NET_ADMIN`, or `NET_RAW`.
- Updated `deploy/tailscale/serve.json` hostname from placeholder `atlas.tailnet-name.ts.net:443` to `${TS_CERT_DOMAIN}:443`.
- Updated `deploy/compose.sh`, `Makefile`, `.env.example`, `README.md`, `Agents.md`, `docs/SECURITY.md`.
- `.env.example` documents `CLOUDFLARE_TUNNEL_TOKEN`, `TS_AUTH_KEY`, `TS_HOSTNAME`, and the existing ngrok/PocketBase/rate-limit/storage vars. Actual `.env` already contains strong rotated PocketBase admin password and previous ngrok token; do not print it.

## Features Already Completed in Previous Sessions

- Cloudflare named tunnel on `teelaylay.party`:
  - Created Cloudflare tunnel `atlas` (remotely managed) via `cf tunnels create --config-source cloudflare --name atlas`.
  - Configured ingress: `atlas.teelaylay.party` → `http://app:8080`, catch-all `http_status:404`.
  - Added proxied DNS CNAME `atlas.teelaylay.party` → tunnel `cfargotunnel.com`.
  - Added `CLOUDFLARE_TUNNEL_TOKEN` to `.env` (secret; never print/commit) and started with `make docker-up-cloudflare`.
  - Verified tunnel healthy and `https://atlas.teelaylay.party/auth/me` returns `401` unauthenticated.
- Android auth screen simplified for static server URL:
  - Removed editable Server URL field from `AuthScreen` (sign-in/sign-up now only Email + Password + mode toggle).
  - `submitAuth` now takes `(registering, email, password)`; removed unused `setServerUrl` from `AtlasViewModel`/`AtlasRepository`.
  - `AtlasPreferences.normalize` always resolves `serverUrl` to the bundled `BuildConfig.DEFAULT_SERVER_URL` so old manually-entered/ngrok URLs do not linger after upgrade.
  - `atlas-android/local.properties` set to `atlas.serverUrl=https://atlas.teelaylay.party`; `atlas-android/README.md` updated.
  - Debug + release APK rebuilt successfully (`./gradlew testDebugUnitTest assembleDebug assembleRelease`). No ADB device connected at last check, so not installed on phone.
- Root `README.md` updated with the active Cloudflare named tunnel deployment (`https://atlas.teelaylay.party`), `cf` CLI setup commands, static Android server URL configuration (`local.properties`), removal of the auth-screen Server URL field, and a new Android Client section (also updated quick/Tailscale/ngrok URL instructions to use build-time `local.properties`).

- Full server hardening, vault/key wrapping, session approval, per-IP access logging, rate limiting, upload/download security, folder sharing, thumbnails, URL downloads, etc.
- Account password change end-to-end:
  - Server `PUT /auth/password` with `{current_password, new_password}` (8–72 UTF-8 bytes, different from current), verifies current password via PocketBase, updates only login hash, rotates JWT token key, returns fresh JWT for current session, rebinds current session token hash, revokes all other sessions.
  - Error `401 INVALID_PASSWORD` localized en/gr; stricter auth rate limiter covers `/auth/password`.
  - Android: `PasswordPolicy`, `AtlasApi.changePassword`, repository persists rotated token, Account screen card + change-password dialog, validation/error mapping, `PasswordPolicyTest`; AuthScreen registration password hint/validation aligned to 8–72 bytes.
  - Docs updated: `docs/API.md`, `docs/endpoints.json`, `docs/SECURITY.md`, `README.md`, `Agents.md`.
  - Server unit tests + integration tests added.
- Android vault recovery-key paste normalization and biometric lock lifecycle fixes retained.
- Deployment paths fixed from `server/` to `atlas-server/` in Makefile/deploy/docker-compose/docs.
- Earlier server checks passed: `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test`.
- Earlier Android checks passed: `./gradlew testDebugUnitTest assembleDebug assembleRelease` (pre-existing deprecation warnings only).
- Earlier live password-change E2E test passed against remote stack with temporary PocketBase user (two devices, approvals, password change, token rotation, current session continuity, other session revoked, old password rejected, new password login, wrong/short password validation, cleanup). That test ran when ngrok remote stack was active, before switching ingress modes.

## Current Runtime State (as of last update)

- OrbStack/Docker daemon may stop between sessions/turns. Start it with:
  ```bash
  open -a OrbStack
  ```
  Wait until `docker ps` works, then `make docker-up-cloudflare` if containers are not running.
- Last known good stack (Cloudflare named tunnel mode):
  - `atlas-app-1` up, loopback `127.0.0.1:8080`
  - `atlas-pocketbase-1` up/healthy, loopback `127.0.0.1:8090`
  - `atlas-cloudflared-1` up, running `cloudflared tunnel --no-autoupdate run` with `TUNNEL_TOKEN` from `.env`; tunnel `atlas` status healthy.
  - Orphaned `atlas-tailscale-1` / `atlas-ngrok-1` removed by `--remove-orphans`.
- Public URL: `https://atlas.teelaylay.party` (Cloudflare named tunnel `atlas`, ingress `atlas.teelaylay.party` → `http://app:8080`, proxied DNS CNAME to `<tunnel-id>.cfargotunnel.com`).
- `atlas-android/local.properties` has `atlas.serverUrl=https://atlas.teelaylay.party`.
- Debug APK rebuilt at `atlas-android/app/build/outputs/apk/debug/app-debug.apk`; unsigned release APK at `atlas-android/app/build/outputs/apk/release/app-release-unsigned.apk`. Last ADB check showed no connected device, so install on phone is still pending.
- `.env` currently has these keys (names only): `DATA_HOST_PATH`, `TMP_HOST_PATH`, `PB_DATA_HOST_PATH`, `POCKETBASE_ADMIN_EMAIL`, `POCKETBASE_ADMIN_PASSWORD`, `DISABLE_RATE_LIMIT`, `SEGMENT_DURATION`, `YT_COOKIES_FILE`, `TEST_DOWNLOAD_URL`, `AUTO_APPROVE_SESSIONS`, `NGROK_AUTHTOKEN`, `CLOUDFLARE_TUNNEL_TOKEN`. No `TS_AUTH_KEY` or `ALLOW_REGISTRATION` key currently present; defaults apply.
- External HDD is not currently mounted under `/Volumes`; local fallback storage (`./data`, `./pb_data`, `./tmp`) is active. `make storage-status` prints resolved paths.

## Resolved: Cloudflare Quick Tunnel DNS

- Quick tunnels previously returned NXDOMAIN / Cloudflare Error 1016 for assigned `trycloudflare.com` hostnames (Cloudflare-side provisioning issue). Quick-tunnel mode remains available for temporary testing only (random URL changing on restart, no uptime guarantee).
- Current deployment uses the named tunnel on `teelaylay.party` instead, which resolves and serves correctly.
- `cf` CLI is installed at `/opt/homebrew/bin/cf` (v1.4.0), OAuth-authenticated to the user's Cloudflare account; zone `teelaylay.party` is active.

## Known Working / Verification Commands

```bash
# Start Docker/OrbStack if stopped
open -a OrbStack
sleep 5
docker ps

# View resolved storage paths
make storage-status

# Start/switch ingress modes (all remove orphans)
make docker-up-cloudflare-quick
make cloudflare-url
make docker-up-cloudflare          # needs CLOUDFLARE_TUNNEL_TOKEN in .env
make docker-up-tailscale           # requires Tailscale auth
make docker-up-remote              # ngrok fallback
make docker-down

# Check named tunnel and app
docker logs --tail 80 atlas-cloudflared-1
curl -sS -o /dev/null -w '%{http_code}\n' -A 'curl/8.0' https://atlas.teelaylay.party/auth/me
# Expected: 401 (no auth header) with Cloudflare security headers.

# Quick-tunnel fallback URL (testing only; changes on restart)
make cloudflare-url

# Compose config validation
./deploy/compose.sh --cloudflare-quick config --services
./deploy/compose.sh --cloudflare config --services
./deploy/compose.sh --tailscale config --services
./deploy/compose.sh --remote config --services

# Server checks
cargo fmt --manifest-path atlas-server/Cargo.toml -- --check
cargo clippy --manifest-path atlas-server/Cargo.toml --all-targets -- -D warnings
cargo test --manifest-path atlas-server/Cargo.toml

# Android checks/builds
cd atlas-android
./gradlew testDebugUnitTest assembleDebug assembleRelease --console=plain
# Install debug APK after rebuilding server URL:
adb devices
adb -s 192.168.1.66:40621 install -r app/build/outputs/apk/debug/app-debug.apk
```

## Next Steps

1. **Live account/login verification on `https://atlas.teelaylay.party`**:
   - Login/register flow uses approved sessions; approve new session in PocketBase (`sessions.approved=true`) or `POST /admin/sessions/{id}/approve` with admin token.
   - Test password change, upload chunk flow, download Range, quota behavior if needed.
2. **Install rebuilt Android debug APK on phone** once a device is connected:
   - `adb devices`, then `adb -s <device> install -r atlas-android/app/build/outputs/apk/debug/app-debug.apk`.
   - Verify sign-in screen no longer shows Server URL and connects to `https://atlas.teelaylay.party`.
3. **Retain hardening**: do not expose PB port 8090; leave session approval and rate limits on; never disable encryption/rate limit in remote mode; never log/commit secrets or `CLOUDFLARE_TUNNEL_TOKEN`.
4. **External HDD migration** (when disk is mounted): stop stack, copy `./data/` and `./pb_data/` to external disk (do not forget DB metadata), update `DATA_HOST_PATH`/`PB_DATA_HOST_PATH` in `.env`, `make storage-status`, restart; if disk unmounted `compose.sh` falls back to local dirs.
5. **Maintenance rule**: update this `HANDOFF.md` after every change.

## Uncommitted Tree / Housekeeping Notes

- Working tree is uncommitted; last `git status --short` showed modified:
  - `.env.example`, `Agents.md`, `Makefile`, `README.md`, `atlas-android/app/build.gradle.kts`, `atlas-android/README.md`, Android UI/data files (`AtlasApp.kt`, `AtlasViewModel.kt`, `AuthScreen.kt`, `AtlasPreferences.kt`, `AtlasRepository.kt`), `deploy/compose.sh`, `deploy/docker-compose.yml`, `deploy/tailscale/serve.json`, `docs/SECURITY.md`
  - plus untracked `HANDOFF.md`, new deploy override files, and an untracked `package-lock.json` (empty lockfile likely generated by cf/npm tooling; verify before deleting/committing).
- Cloudflare named tunnel resources created in the user's account: tunnel `atlas` (remotely managed) and proxied DNS CNAME `atlas.teelaylay.party`; token stored only in `.env`.
- Do not commit `.env`, `cookies.txt`, or runtime `data/`, `pb_data/`, `tmp/`.
- Last Android build/test passed after the auth-screen change: `./gradlew testDebugUnitTest assembleDebug assembleRelease` (pre-existing deprecation warnings only). Server code unchanged in this session; earlier Rust checks passed before these changes.
