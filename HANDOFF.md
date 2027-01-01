# Atlas Session Handoff

_Last updated: 2026-12-31_

This file is the continuity document for starting a new coding session on Atlas. It summarizes the goal, architecture, decisions, current state, known issues, and next steps. Do not put secrets in this file. Keep it updated after every change.

## Current Goal

- Keep the Android client simple: **end users must NOT need to install a VPN app**.
- Current direction: **Cloudflare named tunnel** on the user's domain `teelaylay.party` (free tier, stable public HTTPS URL, no end-user app).
- **Working remote URL: `https://atlas.teelaylay.party`** (named tunnel `atlas`, ingress `http://app:8080`, proxied DNS CNAME). Verified unauthenticated `GET /auth/me` returns `401` with Cloudflare security headers.

## Hard Constraints

- Zero-knowledge storage: server must never see/log plaintext passphrases, vault keys, recovery keys, or file encryption keys.
- Account login password is separate from the client-side vault passphrase; changing login password must not affect file encryption keys.
- Preserve existing API/error/crypto behavior and legacy AES-256-CTR/HMAC compatibility.
- Android app: Kotlin + Jetpack Compose Material 3, package `com.atlas.app`, minSdk 26, HTTPS required for non-local servers. Server URL is static/bundled at build time via `atlas-android/local.properties` (`atlas.serverUrl=https://atlas.teelaylay.party`); the sign-in/sign-up screen has no editable Server URL field.
- Never print or commit `.env`, `CLOUDFLARE_TUNNEL_TOKEN`, PocketBase admin credentials, vault/passphrase data, or runtime `data/` / `pb_data/`.
- Remote mode must keep: `REQUIRE_APPROVED_SESSIONS=true`, `AUTO_APPROVE_SESSIONS=false`, `DISABLE_RATE_LIMIT=false`, `DISABLE_ENCRYPTION=false`, `ALLOW_REGISTRATION=false` by default, and strong non-default PocketBase admin password.
- App/PocketBase published host ports stay loopback-only (`127.0.0.1:8080` and `127.0.0.1:8090`). Only the ingress sidecar (`cloudflared`) is public-facing.
- Data/tmp/pb_data are gitignored runtime storage. External HDD paths are bind mounts; changing paths does not migrate data.

## Project Layout

- `atlas-server/` — Rust/Axum backend, PocketBase integration, migrations, Dockerfiles, tests.
- `atlas-android/` — Android app (static server URL configured in `local.properties` at build time).
- `deploy/` — Docker Compose files, Cloudflare tunnel override, PocketBase image.
- `docs/` — `API.md`, `SECURITY.md`, `RUST_MIGRATION_AGENT.md`, `endpoints.json`.
- `README.md`, `Agents.md` — setup/operations docs and agent guide.
- Runtime local dirs: `data/`, `pb_data/`, `tmp/`.
- Phone used previously via ADB: `192.168.1.66:40621` (may be disconnected/reconnect with `adb devices`).

## Remote Ingress Modes Implemented

Only local mode and the Cloudflare named tunnel are supported. Tailscale, ngrok, and Cloudflare quick tunnel support were removed.

| Mode | Compose file | Start command | Notes |
|------|--------------|---------------|-------|
| Local | `deploy/docker-compose.yml` | `make docker-up` (no token) | Loopback only; no remote ingress |
| Cloudflare named tunnel | `deploy/docker-compose.cloudflare.yml` | `make docker-up` (token set) or `make docker-up-cloudflare` | Requires Cloudflare account + domain on Cloudflare; set `CLOUDFLARE_TUNNEL_TOKEN` in `.env`; public hostname service must be `http://app:8080`. Runs `cloudflared tunnel --no-autoupdate run` with `TUNNEL_TOKEN`. |

`deploy/compose.sh` modes: `--cloudflare` and `--status`. `docker-down` uses base compose with `--remove-orphans`. `make docker-up` automatically uses the Cloudflare override when `CLOUDFLARE_TUNNEL_TOKEN` is present.

### Cloudflare / ingress files changed

- `deploy/docker-compose.cloudflare.yml` is the only remote override.
- Removed Tailscale, ngrok, and Cloudflare quick tunnel compose overrides, `deploy/tailscale/`, `deploy/ngrok/`, and related Makefile targets/variables.
- Updated `deploy/compose.sh`, `Makefile`, `.env.example`, `README.md`, `Agents.md`, `docs/SECURITY.md`.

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
  - Any orphaned old ingress containers removed by `--remove-orphans`.
- Public URL: `https://atlas.teelaylay.party` (Cloudflare named tunnel `atlas`, ingress `atlas.teelaylay.party` → `http://app:8080`, proxied DNS CNAME to `<tunnel-id>.cfargotunnel.com`).
- `atlas-android/local.properties` has `atlas.serverUrl=https://atlas.teelaylay.party`.
- Debug APK rebuilt at `atlas-android/app/build/outputs/apk/debug/app-debug.apk`; unsigned release APK at `atlas-android/app/build/outputs/apk/release/app-release-unsigned.apk`. Last ADB check showed no connected device, so install on phone is still pending.
- `.env` currently has these keys (names only): `DATA_HOST_PATH`, `TMP_HOST_PATH`, `PB_DATA_HOST_PATH`, `POCKETBASE_ADMIN_EMAIL`, `POCKETBASE_ADMIN_PASSWORD`, `DISABLE_RATE_LIMIT`, `SEGMENT_DURATION`, `YT_COOKIES_FILE`, `TEST_DOWNLOAD_URL`, `AUTO_APPROVE_SESSIONS`, `CLOUDFLARE_TUNNEL_TOKEN`. No `ALLOW_REGISTRATION` key currently present; defaults apply.
- External HDD is not currently mounted under `/Volumes`; local fallback storage (`./data`, `./pb_data`, `./tmp`) is active. `make storage-status` prints resolved paths.

## Latest Session Changes (2027-01-01)

- Restored app-scoped foreground background work (`AtlasBackgroundService` + application-lifetime `AtlasWork` scope) so uploads keep running after leaving the app / while the system file picker is open; added required `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_DATA_SYNC` manifest entries and kept the service notification separate from in-app encrypted notification history.
- Moved uploads into application-scoped `AtlasUploadManager` with a sequential queue and persisted SAF URI read permissions; opening the file picker for a second upload batch no longer cancels/fails the in-flight upload, and the repository is now an `AtlasApplication` singleton.
- Added batch soft-delete `DELETE /files/batch` accepting `{ "ids": [...] }`, returning `{ "status": "deleted", "deleted": [...], "count": N }`; Android multi-select delete now sends one request instead of one per file to avoid rate limits.
- Docs updated: `docs/API.md`, `docs/endpoints.json`, `Agents.md`, `atlas-android/README.md`.
- Verification: Rust `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test` pass; Android `:app:compileDebugKotlin`, `testDebugUnitTest` pass.
- File/folder grids (Files root, folder contents, public folder share) now always sort folders before files, keeping newest-first ordering within each group.

## Latest Session Changes (2026-12-31)

- URL downloads are now asynchronous per URL:
  - `POST /downloads` validates, persists the request + salt, and returns `202` with `request_id`/`id`, `salt`, and `passphrase` immediately.
  - Each URL runs in its own spawned background yt-dlp task; `GET /downloads/requests/{id}` polls status (`pending`/`processing`/`success`/`failed`/`cancelled`), and stale pending/processing requests are marked failed with `DOWNLOAD_FAILED`.
  - Android polls the request endpoint, surfaces failure details in snackbar/error UI and encrypted notification history, and cancel uses the known request id.
  - Server logs include Greece-local start/finish timestamps; response/list includes `salt`, `mime_type`, `file_type`, and `size` for polling clients.
- Notifications moved off-device-content:
  - Removed Android foreground service and system notification posting (`AtlasBackgroundService`, `AtlasNotifications`, `POST_NOTIFICATIONS`/foreground permissions, permission prompt).
  - Added server `notifications` collection/API (`GET/POST/DELETE /notifications`, `DELETE /notifications/{id}`), migration `005_notifications.json`, cleanup on account deletion, `NO_NOTIFICATIONS`/`NOTIFICATION_NOT_FOUND` i18n codes.
  - Android generates a per-account device notification key kept in Keystore-encrypted preferences, seals notification JSON with XChaCha20-Poly1305, uploads only ciphertext/nonce/key_id, and decrypts notification history only inside the Account → Notifications screen. Payloads never include passphrases.
- Android UI refreshed toward `atlas-android-comps/` design:
  - Teal/light-surface color system with matching dark scheme, rounded cards, pill search field, type-colored file badges, storage progress card, section headers, initials avatar account header, chevron nav rows, redesigned sign-in screen, Add sheet destination subtitle, and improved folder/empty states.
  - Existing functional requirements retained: floating rounded bottom bar with Files/Add/Account, icon-only selection bar, two-column file/folder grid, folder drill-down + scroll preservation, destination picker sheets, soft-delete separation.
- Docs updated: `docs/API.md`, `docs/endpoints.json`, `docs/SECURITY.md`.
- Verification passed: server `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test` (43 unit + 72 integration); Android `:app:compileDebugKotlin`, `testDebugUnitTest`, `assembleDebug` offline.
- Server changes require rebuilding/restarting the Docker app container (`make docker-rebuild` or equivalent) before live testing. Android debug APK rebuilt at `atlas-android/app/build/outputs/apk/debug/app-debug.apk`.

### Cloudflare connector in base Compose (2026-12-31)
- `deploy/docker-compose.yml` now includes a `cloudflared` service built from `deploy/cloudflared/Dockerfile` (official cloudflared binary copied into a small Alpine wrapper). `deploy/cloudflared/entrypoint.sh` starts the tunnel when `CLOUDFLARE_TUNNEL_TOKEN` is set and exits 0 when empty, with `restart: on-failure` so there is no no-token restart loop.
- Base Compose defaults to remote-safe settings (`REQUIRE_APPROVED_SESSIONS=true`, `AUTO_APPROVE_SESSIONS=false`, `DISABLE_RATE_LIMIT=false`, `DISABLE_ENCRYPTION=false`, `ALLOW_REGISTRATION=false`); `deploy/docker-compose.cloudflare.yml` remains as the explicit hardening override, and `make tests` sets local test env overrides.
- Verified `./deploy/compose.sh config --services` shows `pocketbase`, `app`, `cloudflared`; `./deploy/compose.sh --cloudflare config` valid; `./deploy/compose.sh build cloudflared` succeeded; wrapper exits 0 with a clear disabled message when token is unset.

### Nested folder root display fix (2026-12-31)
- Files root now filters `GET /folders` results to `parent_id == null/blank`, so subfolders created inside another folder no longer appear at the root level; nested folders remain inside their parent folder via `GET /folders/{id}`.
- New-subfolder/rename in `FolderScreen` now refreshes both folder contents and the global folder list.
- Move-file dialogs in `FilesScreen`/`FolderScreen` now list folders as an indented hierarchy using `flattenFolderOptions` instead of a flat list.
- Verified Android `:app:compileDebugKotlin`, `testDebugUnitTest`, and `assembleDebug` offline.

### Folder upload with preserved structure (2026-12-31)
- Add → Upload now offers both `Upload files` and `Upload folder` after choosing a destination folder.
- `Upload folder` uses `ActivityResultContracts.OpenDocumentTree` and walks the SAF tree recursively (`AtlasRepository.readUploadTree`), collecting all folders (parent-first) and files with their parent folder key.
- `AtlasViewModel.uploadFolderTree` creates the missing remote folder hierarchy under the selected destination via `POST /folders`, then uploads every file with its corresponding `folder_id` using the existing client-side encryption upload path. Empty folders are still created; existing files and per-file passphrase/vault behavior are unchanged.
- Folder names from the tree are sanitized/truncated locally; failures keep the failed progress row and successful file rows are removed.
- Verified Android `:app:compileDebugKotlin`, `testDebugUnitTest`, and `assembleDebug` offline.

### Unified file/folder cards across screens (2026-12-31)
- Folder contents (`FolderScreen`) now use the same two-column `LazyVerticalGrid` + compact `FileRow`/`FolderCard` cards as the Files root, with per-folder `LazyGridState` scroll preservation.
- Shared folders (`SharedScreen`) and public share listings (`PublicShareScreen`) now use the same two-column compact folder/file cards.
- `FileRow` caption no longer duplicates size when a custom subtitle is supplied; cards remain consistent between Files, Folder, Deleted, and Public Share screens.
- Verified Android `:app:compileDebugKotlin`, `testDebugUnitTest`, and `assembleDebug` offline.

### Unified grids, dropdown destination, eye toggles, transparent bar, v2-only, Greek localization (2026-12-31)
- Files root, folder contents, shared folders, and public share listings now render folders and files interleaved in one grid sorted newest-added first by `created_at` (fallback preserves order for missing timestamps); section headers separating folders/files were removed.
- Destination picker in upload/URL bottom sheets is now a Material3 dropdown listing `Files (root)` plus full nested folder paths with depth markers.
- Added `PasswordField` with an eye toggle and applied it to every password/passphrase field (sign-in, account password, vault setup/unlock/change, upload/URL passphrase, file/share/playback passphrases).
- Main bottom bar floats over the content (no full-width Scaffold `bottomBar` background); the bar itself is a rounded `Surface` with the theme surface color, while the margins around it stay transparent so content shows around/behind it. Grids add bottom padding so the last row clears the bar; the selection bar uses the same surface.
- Removed legacy file encryption/decryption: server `crypto.rs` is v2-only (`aes`/`hmac` removed from `Cargo.toml`, legacy fixture test asserts rejection), Android `AtlasFileCrypto`/`SeekableAtlasFile` are plain/v2-only and all `legacyAllowed` call sites/legacy tests were removed; docs/AGENTS/README updated. Vault key-wrapping crypto remains.
- Full Greek localization via Android string resources: all user-facing text lives in `res/values/strings.xml` (English) and `res/values-el/strings.xml` (Greek), resolved through `tr(R.string...)` (backed by `AtlasApplication`/`AtlasAppContext` so Compose, ViewModel, repository, API, and crypto code share the same Android resource lookup). No hardcoded translation map remains; `acceptLanguage()` sends `Accept-Language: gr` on every API request header when the phone locale is Greek. User-facing security text no longer mentions legacy format support.
- Verified server `cargo fmt --check`, `cargo clippy --all-targets -- -D warnings`, `cargo test` (all suites pass); Android `:app:compileDebugKotlin testDebugUnitTest assembleDebug` offline with new `LocalizationTest`.

## Known Working / Verification Commands

```bash
# Start Docker/OrbStack if stopped
open -a OrbStack
sleep 5
docker ps

# View resolved storage paths
make storage-status

# Start/stop stack (make docker-up auto-includes cloudflared when token is set)
make docker-up                     # local, or Cloudflare named tunnel when CLOUDFLARE_TUNNEL_TOKEN is in .env
make docker-up-cloudflare          # force Cloudflare named tunnel
make docker-down

# Check named tunnel and app
docker logs --tail 80 atlas-cloudflared-1
curl -sS -o /dev/null -w '%{http_code}\n' -A 'curl/8.0' https://atlas.teelaylay.party/auth/me
# Expected: 401 (no auth header) with Cloudflare security headers.

# Compose config validation
./deploy/compose.sh --cloudflare config --services
./deploy/compose.sh config --services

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
  - `.env.example`, `Agents.md`, `Makefile`, `README.md`, `atlas-android/app/build.gradle.kts`, `atlas-android/README.md`, Android UI/data files (`AtlasApp.kt`, `AtlasViewModel.kt`, `AuthScreen.kt`, `AtlasPreferences.kt`, `AtlasRepository.kt`), `deploy/compose.sh`, `deploy/docker-compose.yml`, `docs/SECURITY.md`
  - plus untracked `HANDOFF.md`, new deploy override files, and an untracked `package-lock.json` (empty lockfile likely generated by cf/npm tooling; verify before deleting/committing).
- Cloudflare named tunnel resources created in the user's account: tunnel `atlas` (remotely managed) and proxied DNS CNAME `atlas.teelaylay.party`; token stored only in `.env`.
- Do not commit `.env`, `cookies.txt`, or runtime `data/`, `pb_data/`, `tmp/`.
- Last Android build/test passed after the auth-screen change: `./gradlew testDebugUnitTest assembleDebug assembleRelease` (pre-existing deprecation warnings only). Server code unchanged in this session; earlier Rust checks passed before these changes.
