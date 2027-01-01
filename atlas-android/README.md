# Atlas Android

Kotlin + Jetpack Compose (Material 3) client for the Atlas zero-knowledge storage server.

## Features

- Register / sign in using the server URL bundled at build time (HTTPS for
  remote servers; cleartext HTTP allowed for localhost/`10.0.2.2`/private LAN
  addresses, with debug builds permitting cleartext traffic), JWT refresh, and
  session approval handling (polls `GET /auth/me` until an admin approves the
  device).
- Client-side encryption for uploads: Argon2id (32 MiB, t=2, p=4) +
  XChaCha20-Poly1305 chunked AEAD (Atlas v2) applied before any bytes leave the
  device. A random passphrase and salt are generated per file and kept in
  Keystore-encrypted local storage.
- Decryption for v2 files, streaming to disk without loading whole files into
  memory. Legacy AES-256-CTR + HMAC-SHA256 files are unsupported.
- In-app playback for videos and sounds (file posts, folder contents, and public
  share links). Playback uses Media3 ExoPlayer with a custom `DataSource` and a
  `TextureView`-backed `PlayerView` (reliable video rendering on devices where
  `SurfaceView` stays black), backed by HTTP `Range` requests against
  `GET /files/{id}` (or `GET /shares/{token}`): only the requested 1 MiB
  encrypted chunk is fetched and decrypted on demand, with an 8-chunk LRU cache
  and background prefetch of the next chunks so seeking and sequential playback
  stay smooth without downloading the whole file. Fragmented MP4 files without
  a `sidx` index (such as DASH/yt-dlp output) are seekable too: the player
  lazily discovers `moof` fragment boundaries from the encrypted stream, so
  seeking to an arbitrary time fetches only a few chunks near the target.
  Encrypted files prompt for a passphrase when it is not remembered locally.
  Playback position is remembered per file and the player offers to resume or
  start over when reopening a video or song.
- Light and dark Material 3 themes follow the system appearance (including
  system bar icon colors).
- File browser (root folders + files synced from `GET /files` across devices,
  preserving locally remembered passphrases), URL downloads via `POST /downloads`
  (single or bulk URLs pasted or imported from a text file), a dedicated
  Notifications tab backed by `GET /downloads/requests`, thumbnails,
  soft delete/restore, passphrase reveal, and "open by file ID". Files created on
  another device prompt for their passphrase when downloaded.
- Cross-device sync: `GET /files` lists all non-deleted files owned by the
  account, and the app merges them with local secrets/passphrases. URL download
  requests (successful and failed) are persisted server-side without passphrases
  and shown on the Notifications screen. The URL download dialog closes as soon
  as the requests are submitted; progress and results are tracked in the
  Notifications history.
- Client-side encrypted key vault: set up a vault passphrase (separate from the
  login password) to generate a random vault key, wrap it with Argon2id +
  XChaCha20-Poly1305, and optionally create a one-time recovery key. Per-file
  passphrases are wrapped with the vault key using AEAD associated data bound to
  the owner and file ID, then stored on the server as opaque ciphertext. On a
  new device the app prompts for the vault passphrase (or recovery key), unlocks
  the vault locally in memory, and loads the synced file passphrases. Existing
  local files are added to the vault when unlocked; the server never receives
  the vault passphrase, vault key, recovery key, or file passphrases.
- Folders (create/rename/move/delete, folder sharing with other users), share
  link creation/revocation, and public share viewing/downloading.
- Account view with quota, tier, active sessions (revoke other devices), sign
  out, account deletion, and optional biometric app lock (fingerprint/face)
  that gates the app on launch and after returning from the background.
- Application-scoped background work with a foreground service
  (`AtlasBackgroundService`) keeps uploads, URL imports, syncs and playback
  preparation running while the app is backgrounded or the file picker is
  open. Upload batches are queued sequentially so a second selection never
  cancels an upload already in progress.
- Multi-select file deletion is sent as one `DELETE /files/batch` request to
  avoid hitting API rate limits.
- Locally generated video/image/audio-cover thumbnails for client-encrypted
  uploads (in addition to server thumbnails for URL downloads), chosen from a
  non-black frame and preserved across syncs.
- No admin endpoints. Release builds are HTTPS-only (`usesCleartextTraffic=false`);
  debug builds allow cleartext HTTP for local testing.

## Build

Requirements: JDK 17+ (Gradle wrapper 9.8.2) and Android SDK with platform 36.
Create `local.properties` with `sdk.dir=/path/to/Android/sdk` if needed.
Set the static server URL (used for all sign-in/sign-up requests) in
`local.properties`; edit it there and rebuild if the URL changes:

```properties
atlas.serverUrl=https://atlas.teelaylay.party
```

```bash
./gradlew testDebugUnitTest assembleDebug
./gradlew lintDebug assembleRelease
```

The unit tests cross-check the crypto implementation against fixtures generated
by the Rust server (`v2_encrypted.*`) in `app/src/test/resources/`, including
random-access chunk reads and cross-chunk range reads through
`SeekableAtlasFile`, verify that the legacy Go fixture is rejected, plus
synthetic fragmented-MP4 tests for the seek index (`Mp4FragmentIndexTest`).

## Notes

- `GET /files` returns file metadata only; encryption keys/passphrases are
  never sent to the server in plaintext. Files from another device appear in the
  list without a remembered passphrase; unlocking the key vault supplies them
  automatically when present, otherwise the app prompts for the file passphrase
  on download/playback and (if the vault is unlocked) stores the wrapped key for
  future devices. Files in folders are also listed inside their folders.
- The unlocked vault key is kept in memory only and cleared on sign-out, account
  deletion, or explicit "Lock vault"; it is never written to disk in plaintext.
- Server thumbnails are stored as-is; the client decrypts v2-encrypted
  thumbnails when possible and otherwise displays raw image bytes. For
  client-encrypted uploads the server cannot see plaintext content, so the app
  generates and stores a local thumbnail when uploading.
- The server creates `{DATA_PATH}/{userID}/` with the standard subdirectories
  (`videos`, `sounds`, `images`, `docs`, `other`, `thumb`, `tmp`) on the first
  storage action such as upload init, URL download, folder creation, or
  thumbnail save.
- Public folder shares expose metadata/listing only; the server does not
  provide per-file public download endpoints.
