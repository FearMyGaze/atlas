package com.atlas.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.atlas.app.crypto.AtlasFileCrypto
import com.atlas.app.crypto.ByteRangeData
import com.atlas.app.crypto.ByteRangeFetcher
import com.atlas.app.crypto.CorruptEncryptedFileException
import com.atlas.app.crypto.PassphraseRequiredException
import com.atlas.app.crypto.SeekableAtlasFile
import com.atlas.app.crypto.VaultCrypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt
import okhttp3.Response
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

sealed interface PublicShareProbe {
  data class Folder(val data: ShareAccessResponse) : PublicShareProbe
  data class Metadata(val data: ShareAccessResponse) : PublicShareProbe
  data class File(val mimeType: String, val size: Long?) : PublicShareProbe
}

/**
 * Application state and operations on top of [AtlasApi].
 *
 * All methods that touch the network or the filesystem are marked as
 * suspending and are expected to be called from an IO dispatcher.
 */
class AtlasRepository(private val context: Context) {
  private val prefs = AtlasPreferences(context)
  private val stateLock = Any()
  private val _state = MutableStateFlow(prefs.load())
  val state: StateFlow<StoredState> = _state.asStateFlow()
  private val _vaultUnlocked = MutableStateFlow(false)
  val vaultUnlocked: StateFlow<Boolean> = _vaultUnlocked.asStateFlow()
  @Volatile
  private var unlockedVaultKey: ByteArray? = null
  private val thumbnailCache = ConcurrentHashMap<String, ByteArray>()
  private val thumbnailMisses = ConcurrentHashMap.newKeySet<String>()

  private val api = AtlasApi(
    baseUrlProvider = { _state.value.serverUrl },
    authProvider = { _state.value.auth },
    onRefreshed = { refreshed ->
      update { s ->
        val auth = s.auth ?: return@update s
        s.copy(
          auth = auth.copy(
            token = refreshed.token?.takeIf { it.isNotBlank() } ?: auth.token,
            user = refreshed.user ?: auth.user,
            quota = refreshed.quota ?: auth.quota,
          ),
        )
      }
    },
  )

  private fun update(transform: (StoredState) -> StoredState) {
    synchronized(stateLock) {
      val next = transform(_state.value)
      prefs.save(next)
      _state.value = next
    }
  }

  private fun nowIso(): String {
    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
    fmt.timeZone = TimeZone.getTimeZone("UTC")
    return fmt.format(Date())
  }

  private fun handlePendingError(e: Throwable) {
    if (e is AtlasApiException && e.errorCode == "SESSION_NOT_APPROVED") {
      update { s -> s.copy(auth = s.auth?.copy(sessionApproved = false)) }
    }
  }

  fun setServerUrl(rawUrl: String) {
    val normalized = AtlasApi.normalizeServerUrl(rawUrl)
    update { it.copy(serverUrl = normalized) }
  }

  // --- Auth ---

  suspend fun login(email: String, password: String, deviceName: String): StoredAuth {
    validateCredentials(email, password, registering = false)
    return try {
      val response = api.login(email.trim(), password, deviceName)
      storeAuthResponse(response, fallbackEmail = email.trim())
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun register(email: String, password: String, deviceName: String): StoredAuth {
    validateCredentials(email, password, registering = true)
    return try {
      val response = api.register(email.trim(), password, deviceName)
      storeAuthResponse(response, fallbackEmail = email.trim())
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  private fun validateCredentials(email: String, password: String, registering: Boolean) {
    val trimmed = email.trim()
    if (trimmed.isEmpty() || trimmed.length > 254 || !trimmed.contains('@')) {
      throw IllegalArgumentException("Enter a valid email address")
    }
    if (registering) {
      val length = password.toByteArray(Charsets.UTF_8).size
      if (length < PasswordPolicy.MIN_LENGTH || length > PasswordPolicy.MAX_LENGTH) {
        throw IllegalArgumentException("Password must be $PasswordPolicy.MIN_LENGTH-$PasswordPolicy.MAX_LENGTH characters")
      }
    }
    if (!registering && password.isEmpty()) {
      throw IllegalArgumentException("Enter your password")
    }
  }

  private fun storeAuthResponse(response: AuthResponse, fallbackEmail: String): StoredAuth {
    val token = response.token?.takeIf { it.isNotBlank() }
      ?: throw AtlasApiException(500, "INVALID_RESPONSE", "Server did not return a token")
    val sessionId = response.session_id?.takeIf { it.isNotBlank() }
      ?: throw AtlasApiException(500, "INVALID_RESPONSE", "Server did not return a session id")
    val user = (response.user ?: UserDto()).let {
      if (it.email.isNullOrBlank()) it.copy(email = fallbackEmail) else it
    }
    val auth = StoredAuth(
      token = token,
      sessionId = sessionId,
      sessionApproved = response.session_approved ?: true,
      user = user,
      quota = response.quota ?: QuotaDto(),
    )
    update { it.copy(auth = auth) }
    return auth
  }

  suspend fun refreshAccount(): MeResponse {
    return try {
      val me = api.me()
      update { s ->
        val auth = s.auth ?: return@update s
        val user = auth.user.copy(
          id = me.id ?: auth.user.id,
          tier = me.tier ?: auth.user.tier,
        )
        s.copy(
          auth = auth.copy(
            sessionApproved = true,
            user = user,
            quota = me.quota ?: auth.quota,
          ),
        )
      }
      me
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun changePassword(currentPassword: String, newPassword: String): RefreshResponse {
    PasswordPolicy.validateChange(currentPassword, newPassword)
    return try {
      val response = api.changePassword(currentPassword, newPassword)
      val newToken = response.token?.takeIf { it.isNotBlank() }
        ?: throw AtlasApiException(500, "INVALID_RESPONSE", "Server did not return a new token")
      update { s ->
        val auth = s.auth ?: return@update s
        s.copy(
          auth = auth.copy(
            token = newToken,
            user = response.user ?: auth.user,
            quota = response.quota ?: auth.quota,
          ),
        )
      }
      response
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun refreshToken(): RefreshResponse {
    return try {
      val response = api.refresh()
      update { s ->
        val auth = s.auth ?: return@update s
        s.copy(
          auth = auth.copy(
            token = response.token?.takeIf { it.isNotBlank() } ?: auth.token,
            user = response.user ?: auth.user,
            quota = response.quota ?: auth.quota,
          ),
        )
      }
      response
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  private suspend fun refreshQuotaQuietly() {
    try {
      val me = api.me()
      update { s ->
        val auth = s.auth ?: return@update s
        s.copy(auth = auth.copy(quota = me.quota ?: auth.quota, user = auth.user.copy(tier = me.tier ?: auth.user.tier)))
      }
    } catch (e: AtlasApiException) {
      handlePendingError(e)
    } catch (_: Exception) {
    }
  }

  fun logout() {
    // Preserve locally remembered files, passphrases, and share links so the
    // same account can decrypt its files after signing back in. UI lists are
    // scoped by ownerId, so another account on the same device will not see
    // them.
    lockVault()
    update { it.copy(auth = null, vault = null) }
  }

  private fun currentOwnerId(): String? = _state.value.auth?.user?.id?.takeIf { it.isNotBlank() }

  suspend fun deleteAccount() {
    val ownerId = currentOwnerId()
    try {
      api.deleteAccount()
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    lockVault()
    update { s ->
      val removedIds = s.localFiles.filter { file ->
        ownerId == null || file.ownerId.isNullOrBlank() || file.ownerId == ownerId
      }.map { it.fileId }.toSet()
      s.copy(
        auth = null,
        vault = null,
        localFiles = s.localFiles.filterNot { it.fileId in removedIds },
        secrets = s.secrets.filterKeys { it !in removedIds },
        createdShares = s.createdShares.filterNot {
          ownerId == null || it.ownerId.isNullOrBlank() || it.ownerId == ownerId
        },
      )
    }
  }

  // --- Client-side encrypted key vault ---

  fun isVaultUnlocked(): Boolean = unlockedVaultKey != null

  fun lockVault() {
    VaultCrypto.wipe(unlockedVaultKey)
    unlockedVaultKey = null
    _vaultUnlocked.value = false
  }

  private fun setUnlockedVaultKey(key: ByteArray) {
    require(key.size == VaultCrypto.KEY_LEN) { "invalid vault key" }
    VaultCrypto.wipe(unlockedVaultKey)
    unlockedVaultKey = key.copyOf()
    _vaultUnlocked.value = true
  }

  private fun validateVaultPassphrase(passphrase: String) {
    if (passphrase.length < 12 || passphrase.length > 128) {
      throw IllegalArgumentException("Vault passphrase must be 12-128 characters")
    }
  }

  private fun requireOwnerId(): String =
    currentOwnerId() ?: throw AtlasApiException(401, "UNAUTHORIZED", "Not signed in")

  private fun isAuthError(e: AtlasApiException): Boolean =
    e.errorCode == "SESSION_NOT_APPROVED" ||
      e.errorCode == "SESSION_REVOKED" ||
      e.errorCode == "TOKEN_EXPIRED" ||
      e.errorCode == "UNAUTHORIZED"

  /** Refreshes vault metadata and, when unlocked, syncs wrapped file keys. */
  suspend fun refreshVaultState() {
    val vault = try {
      api.getVault()
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    update { it.copy(vault = vault) }
    if (vault == null) {
      lockVault()
      return
    }
    if (isVaultUnlocked()) {
      try {
        syncVaultFileKeys()
      } catch (e: AtlasApiException) {
        handlePendingError(e)
        if (isAuthError(e)) throw e
      }
    }
  }

  /**
   * Creates a new encrypted key vault with a separate vault passphrase. Returns
   * the one-time recovery key (hex) when recovery is enabled, otherwise null.
   */
  suspend fun createVault(passphrase: String, recoveryEnabled: Boolean): String? {
    validateVaultPassphrase(passphrase)
    val userId = requireOwnerId()
    val salt = VaultCrypto.randomSalt()
    val vaultKey = VaultCrypto.generateVaultKey()
    val wrappingKey = VaultCrypto.deriveWrappingKey(passphrase, salt)
    val recoveryKey = if (recoveryEnabled) VaultCrypto.generateRecoveryKey() else null
    try {
      val wrapped = VaultCrypto.wrapKey(wrappingKey, vaultKey, VaultCrypto.vaultAad(userId))
      val recoveryWrapped = recoveryKey?.let {
        VaultCrypto.wrapKey(it, vaultKey, VaultCrypto.recoveryAad(userId))
      }
      val request = VaultDto(
        kdf = "argon2id",
        kdf_salt = AtlasFileCrypto.toHex(salt),
        kdf_memory_kb = VaultCrypto.DEFAULT_MEMORY_KB,
        kdf_iterations = VaultCrypto.DEFAULT_ITERATIONS,
        kdf_parallelism = VaultCrypto.DEFAULT_PARALLELISM,
        wrapped_vault_key = wrapped.wrappedHex,
        wrap_nonce = wrapped.nonceHex,
        recovery_wrapped_key = recoveryWrapped?.wrappedHex.orEmpty(),
        recovery_nonce = recoveryWrapped?.nonceHex.orEmpty(),
      )
      val created = try {
        api.createVault(request)
      } catch (e: AtlasApiException) {
        handlePendingError(e)
        throw e
      }
      setUnlockedVaultKey(vaultKey)
      update { it.copy(vault = created) }
      try {
        syncVaultFileKeys()
      } catch (e: AtlasApiException) {
        handlePendingError(e)
      }
      return recoveryKey?.let { AtlasFileCrypto.toHex(it) }
    } finally {
      VaultCrypto.wipe(wrappingKey)
      VaultCrypto.wipe(vaultKey)
      VaultCrypto.wipe(recoveryKey)
    }
  }

  private fun unwrapVaultKey(
    vault: VaultDto,
    userId: String,
    passphrase: String?,
    recoveryKeyHex: String?,
  ): ByteArray {
    val wrappedKey = vault.wrapped_vault_key?.takeIf { it.isNotBlank() }
      ?: throw IllegalArgumentException("Vault metadata is corrupted")
    val wrapNonce = vault.wrap_nonce?.takeIf { it.isNotBlank() }
      ?: throw IllegalArgumentException("Vault metadata is corrupted")
    if (!recoveryKeyHex.isNullOrBlank()) {
      val recoveryWrapped = vault.recovery_wrapped_key?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("This vault has no recovery key configured")
      val recoveryNonce = vault.recovery_nonce?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("This vault has no recovery key configured")
      val recoveryKey = try {
        AtlasFileCrypto.fromHex(VaultCrypto.normalizeRecoveryKeyHex(recoveryKeyHex))
      } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("Invalid recovery key")
      }
      try {
        if (recoveryKey.size != VaultCrypto.RECOVERY_KEY_LEN) {
          throw IllegalArgumentException("Invalid recovery key")
        }
        return try {
          VaultCrypto.unwrapKey(recoveryKey, recoveryWrapped, recoveryNonce, VaultCrypto.recoveryAad(userId))
        } catch (_: CorruptEncryptedFileException) {
          throw IllegalArgumentException("Invalid recovery key")
        }
      } finally {
        VaultCrypto.wipe(recoveryKey)
      }
    }

    val pass = passphrase?.takeIf { it.isNotEmpty() }
      ?: throw IllegalArgumentException("Enter your vault passphrase")
    val salt = try {
      AtlasFileCrypto.fromHex(vault.kdf_salt.orEmpty())
    } catch (_: IllegalArgumentException) {
      throw IllegalArgumentException("Vault metadata is corrupted")
    }
    val wrappingKey = try {
      VaultCrypto.deriveWrappingKey(
        passphrase = pass,
        salt = salt,
        memoryKb = vault.kdf_memory_kb ?: VaultCrypto.DEFAULT_MEMORY_KB,
        iterations = vault.kdf_iterations ?: VaultCrypto.DEFAULT_ITERATIONS,
        parallelism = vault.kdf_parallelism ?: VaultCrypto.DEFAULT_PARALLELISM,
      )
    } catch (_: IllegalArgumentException) {
      throw IllegalArgumentException("Vault metadata is corrupted")
    }
    try {
      return try {
        VaultCrypto.unwrapKey(wrappingKey, wrappedKey, wrapNonce, VaultCrypto.vaultAad(userId))
      } catch (_: CorruptEncryptedFileException) {
        throw IllegalArgumentException("Incorrect vault passphrase")
      }
    } finally {
      VaultCrypto.wipe(wrappingKey)
    }
  }

  /**
   * Unlocks the vault in memory with the vault passphrase (or recovery key) and
   * loads/merges wrapped file keys. The passphrase and vault key never leave
   * this device.
   */
  suspend fun unlockVault(passphrase: String? = null, recoveryKeyHex: String? = null) {
    val userId = requireOwnerId()
    val vault = _state.value.vault ?: run {
      val fetched = try {
        api.getVault()
      } catch (e: AtlasApiException) {
        handlePendingError(e)
        throw e
      }
      update { it.copy(vault = fetched) }
      fetched
    } ?: throw IllegalArgumentException("Set up a key vault first")

    val vaultKey = unwrapVaultKey(vault, userId, passphrase, recoveryKeyHex)
    try {
      if (vaultKey.size != VaultCrypto.KEY_LEN) {
        throw IllegalArgumentException("Vault metadata is corrupted")
      }
      setUnlockedVaultKey(vaultKey)
    } finally {
      VaultCrypto.wipe(vaultKey)
    }
    try {
      syncVaultFileKeys()
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      if (isAuthError(e)) throw e
    }
  }

  /** Re-wraps the current vault key with a new vault passphrase. */
  suspend fun changeVaultPassphrase(currentPassphrase: String, newPassphrase: String) {
    validateVaultPassphrase(newPassphrase)
    val userId = requireOwnerId()
    val vault = _state.value.vault
      ?: throw IllegalArgumentException("Set up a key vault first")
    val vaultKey = unwrapVaultKey(vault, userId, currentPassphrase, null)
    val salt = VaultCrypto.randomSalt()
    val wrappingKey = VaultCrypto.deriveWrappingKey(newPassphrase, salt)
    try {
      val wrapped = VaultCrypto.wrapKey(wrappingKey, vaultKey, VaultCrypto.vaultAad(userId))
      val updatedRequest = vault.copy(
        kdf = "argon2id",
        kdf_salt = AtlasFileCrypto.toHex(salt),
        kdf_memory_kb = VaultCrypto.DEFAULT_MEMORY_KB,
        kdf_iterations = VaultCrypto.DEFAULT_ITERATIONS,
        kdf_parallelism = VaultCrypto.DEFAULT_PARALLELISM,
        wrapped_vault_key = wrapped.wrappedHex,
        wrap_nonce = wrapped.nonceHex,
      )
      val saved = try {
        api.updateVault(updatedRequest)
      } catch (e: AtlasApiException) {
        handlePendingError(e)
        throw e
      }
      update { it.copy(vault = saved) }
      setUnlockedVaultKey(vaultKey)
    } finally {
      VaultCrypto.wipe(wrappingKey)
      VaultCrypto.wipe(vaultKey)
    }
  }

  private suspend fun pushSecretToVaultIfUnlocked(fileId: String, keyType: String, secret: ByteArray) {
    val vaultKey = unlockedVaultKey ?: return
    val userId = currentOwnerId() ?: return
    try {
      val wrapped = VaultCrypto.wrapKey(vaultKey, secret, VaultCrypto.fileKeyAad(userId, fileId))
      api.putFileKey(fileId, keyType, wrapped.wrappedHex, wrapped.nonceHex)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
    } catch (_: Exception) {
    }
  }

  private suspend fun pushPassphraseToVaultIfUnlocked(fileId: String, passphrase: String) {
    if (fileId.isBlank() || passphrase.isBlank()) return
    val bytes = passphrase.toByteArray(Charsets.UTF_8)
    try {
      pushSecretToVaultIfUnlocked(fileId, "passphrase", bytes)
    } finally {
      VaultCrypto.wipe(bytes)
    }
  }

  private suspend fun syncVaultFileKeys() {
    val vaultKey = unlockedVaultKey ?: return
    val userId = currentOwnerId() ?: return
    val serverKeys = try {
      api.listFileKeys()
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      if (isAuthError(e)) throw e else emptyList()
    }
    val serverFileIds = mutableSetOf<String>()
    val pulled = mutableMapOf<String, StoredSecret>()
    for (key in serverKeys) {
      val fileId = key.file_id?.takeIf { it.isNotBlank() } ?: continue
      if (!key.user_id.isNullOrBlank() && key.user_id != userId) continue
      val wrapped = key.wrapped_key?.takeIf { it.isNotBlank() } ?: continue
      val nonce = key.nonce?.takeIf { it.isNotBlank() } ?: continue
      val keyType = key.key_type?.takeIf { it.isNotBlank() } ?: "passphrase"
      try {
        val secretBytes = VaultCrypto.unwrapKey(
          vaultKey,
          wrapped,
          nonce,
          VaultCrypto.fileKeyAad(userId, fileId),
        )
        try {
          val existing = _state.value.secrets[fileId]
          if (keyType == "passphrase") {
            val pass = String(secretBytes, Charsets.UTF_8)
            if (pass.isNotEmpty()) {
              pulled[fileId] = StoredSecret(
                fileId = fileId,
                passphrase = pass,
                saltHex = existing?.saltHex.orEmpty(),
                encrypted = true,
                keyType = "passphrase",
                ownerId = userId,
              )
            }
          } else if (keyType == "aead_key") {
            pulled[fileId] = StoredSecret(
              fileId = fileId,
              passphrase = "",
              saltHex = existing?.saltHex.orEmpty(),
              encrypted = true,
              keyType = "aead_key",
              aeadKeyHex = AtlasFileCrypto.toHex(secretBytes),
              ownerId = userId,
            )
          }
        } finally {
          VaultCrypto.wipe(secretBytes)
        }
        serverFileIds.add(fileId)
      } catch (_: Exception) {
        // Ignore keys that cannot be unwrapped (e.g. stale ciphertext bound to
        // another user); the rest of the vault still unlocks.
      }
    }

    val snapshot = _state.value
    val ownLocalFileIds = snapshot.localFiles.filter { file ->
      file.ownerId.isNullOrBlank() || file.ownerId == userId
    }.map { it.fileId }.toSet()
    for ((fileId, secret) in snapshot.secrets) {
      if (fileId in serverFileIds) continue
      val belongsToUser = secret.ownerId?.let { it == userId } ?: (fileId in ownLocalFileIds)
      if (!belongsToUser) continue
      val keyType = secret.keyType.ifBlank { "passphrase" }
      val secretBytes = (when {
        keyType == "aead_key" && secret.aeadKeyHex.isNotBlank() -> try {
          AtlasFileCrypto.fromHex(secret.aeadKeyHex)
        } catch (_: IllegalArgumentException) {
          null
        }
        secret.passphrase.isNotBlank() -> secret.passphrase.toByteArray(Charsets.UTF_8)
        else -> null
      }) ?: continue
      try {
        pushSecretToVaultIfUnlocked(fileId, keyType, secretBytes)
      } finally {
        VaultCrypto.wipe(secretBytes)
      }
    }

    if (pulled.isNotEmpty()) {
      update { s ->
        val merged = s.secrets.toMutableMap()
        for ((fileId, secret) in pulled) {
          val prev = merged[fileId]
          merged[fileId] = secret.copy(
            saltHex = prev?.saltHex?.takeIf { it.isNotBlank() } ?: secret.saltHex,
          )
        }
        val files = s.localFiles.map { file ->
          val sec = merged[file.fileId]
          if (
            sec != null &&
            sec.keyType == "passphrase" &&
            sec.passphrase.isNotBlank() &&
            (file.ownerId.isNullOrBlank() || file.ownerId == userId)
          ) {
            file.copy(
              passphrase = sec.passphrase,
              encrypted = true,
              saltHex = file.saltHex.ifBlank { sec.saltHex },
            )
          } else {
            file
          }
        }
        s.copy(secrets = merged, localFiles = files)
      }
    }
  }

  private suspend fun rememberFilePassphrase(fileId: String, passphrase: String, saltHex: String) {
    if (fileId.isBlank() || passphrase.isBlank()) return
    val ownerId = currentOwnerId()
    update { s ->
      val existingSecret = s.secrets[fileId]
      val finalSalt = existingSecret?.saltHex?.takeIf { it.isNotBlank() } ?: saltHex
      val updatedSecrets = s.secrets + (
        fileId to StoredSecret(
          fileId = fileId,
          passphrase = passphrase,
          saltHex = finalSalt,
          encrypted = true,
          keyType = "passphrase",
          ownerId = ownerId,
        )
        )
      val updatedFiles = s.localFiles.map { file ->
        if (file.fileId == fileId) {
          file.copy(
            passphrase = passphrase,
            saltHex = file.saltHex.ifBlank { finalSalt },
            encrypted = true,
          )
        } else {
          file
        }
      }
      s.copy(secrets = updatedSecrets, localFiles = updatedFiles)
    }
    pushPassphraseToVaultIfUnlocked(fileId, passphrase)
  }

  suspend fun listSessions(): List<SessionDto> {
    return try {
      api.listSessions()
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun revokeSession(sessionId: String) {
    val currentId = _state.value.auth?.sessionId
    try {
      api.revokeSession(sessionId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    if (sessionId == currentId) logout()
  }

  // --- Local playback positions & app lock ---

  fun playbackPosition(key: String): Long = _state.value.playbackPositions[key] ?: 0L

  fun savePlaybackPosition(key: String, positionMs: Long) {
    if (key.isBlank()) return
    val clean = positionMs.coerceAtLeast(0L)
    update { s ->
      val existing = s.playbackPositions[key]
      if (existing != null && existing == clean) return@update s
      val next = s.playbackPositions.toMutableMap()
      if (clean <= 0L) next.remove(key) else next[key] = clean
      if (next.size > 500) {
        val trimmed = next.entries.sortedByDescending { it.value }.take(400).associate { it.key to it.value }
        s.copy(playbackPositions = trimmed)
      } else {
        s.copy(playbackPositions = next)
      }
    }
  }

  fun clearPlaybackPosition(key: String) = savePlaybackPosition(key, 0L)

  fun isBiometricLockEnabled(): Boolean = _state.value.biometricLockEnabled

  fun setBiometricLockEnabled(enabled: Boolean) {
    update { it.copy(biometricLockEnabled = enabled) }
  }

  // --- Folders ---

  suspend fun listFolders(): List<FolderDto> {
    return try {
      api.listFolders()
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun listSharedFolders(): List<FolderDto> {
    return try {
      api.listSharedFolders()
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun getFolder(folderId: String): FolderContentsResponse {
    return try {
      api.getFolder(folderId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun createFolder(name: String, parentId: String?): FolderDto {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) throw IllegalArgumentException("Folder name is required")
    if (trimmed.length > 255) throw IllegalArgumentException("Folder name is too long")
    return try {
      api.createFolder(trimmed, parentId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun updateFolder(folderId: String, name: String, parentId: String?) {
    val trimmed = name.trim()
    if (trimmed.length > 255) throw IllegalArgumentException("Folder name is too long")
    try {
      api.updateFolder(folderId, trimmed, parentId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun deleteFolder(folderId: String) {
    try {
      api.deleteFolder(folderId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun shareFolder(folderId: String, userId: String, permission: String): PermissionDto {
    if (userId.isBlank()) throw IllegalArgumentException("User ID is required")
    try {
      return api.shareFolder(folderId, userId.trim(), permission)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun revokeFolderShare(folderId: String, userId: String) {
    if (userId.isBlank()) throw IllegalArgumentException("User ID is required")
    try {
      api.revokeFolderShare(folderId, userId.trim())
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  // --- Shares ---

  suspend fun createShare(
    resourceType: String,
    resourceId: String,
    permission: String,
    expiresInHours: Int?,
    label: String,
  ): ShareDto {
    val share = try {
      api.createShare(resourceType, resourceId, permission, expiresInHours)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    val stored = StoredShare(
      id = share.id ?: "",
      token = share.token ?: "",
      resourceType = share.resource_type ?: resourceType,
      resourceId = share.resource_id ?: resourceId,
      permission = share.permission ?: permission,
      expiresAt = share.expires_at ?: "",
      createdAt = share.created_at ?: nowIso(),
      label = label,
      ownerId = currentOwnerId(),
    )
    update { s ->
      s.copy(createdShares = listOf(stored) + s.createdShares.filterNot { it.id == stored.id })
    }
    return share
  }

  suspend fun revokeShare(shareId: String) {
    try {
      api.revokeShare(shareId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    update { s -> s.copy(createdShares = s.createdShares.filterNot { it.id == shareId }) }
  }

  suspend fun probePublicShare(token: String): PublicShareProbe {
    val clean = token.trim()
    if (clean.isEmpty()) throw IllegalArgumentException("Share token is required")
    val result = try {
      api.accessShare(clean)
    } catch (e: AtlasApiException) {
      throw e
    }
    return when (result) {
      is ShareAccessResult.Json -> {
        val data = result.data
        if (data.folder != null || data.folders != null || data.files != null) {
          PublicShareProbe.Folder(data)
        } else {
          PublicShareProbe.Metadata(data)
        }
      }
      is ShareAccessResult.FileStream -> {
        result.response.use { resp ->
          val mime = resp.header("X-File-MIME")
            ?: resp.header("Content-Type")?.substringBefore(';')?.trim()
            ?: "application/octet-stream"
          val length = resp.header("Content-Length")?.toLongOrNull()
          PublicShareProbe.File(mime, length)
        }
      }
    }
  }

  suspend fun downloadPublicFileTo(
    token: String,
    destinationUri: Uri,
    passphrase: String?,
    onProgress: (Long) -> Unit,
  ) {
    val result = try {
      api.accessShare(token.trim())
    } catch (e: AtlasApiException) {
      throw e
    }
    when (result) {
      is ShareAccessResult.Json -> throw IllegalArgumentException("This share link does not point to a downloadable file")
      is ShareAccessResult.FileStream -> {
        result.response.use { resp ->
          val out = context.contentResolver.openOutputStream(destinationUri, "wt")
            ?: throw IOException("Cannot open destination file")
          try {
            out.buffered().use { dest ->
              val pass = passphrase?.takeIf { it.isNotEmpty() }
              val bytes = AtlasFileCrypto.decryptOrCopyStream(
                source = resp.body.byteStream(),
                dest = dest,
                passphrase = pass,
                expectedSaltHex = null,
                legacyAllowed = !pass.isNullOrBlank(),
                onProgress = onProgress,
              )
              if (bytes < 0) throw IOException("Download failed")
            }
          } catch (e: Throwable) {
            try {
              context.contentResolver.delete(destinationUri, null, null)
            } catch (_: Exception) {
            }
            throw e
          }
        }
      }
    }
  }

  // --- Uploads ---

  fun queryDisplayName(uri: Uri): String? {
    return try {
      context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
          val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (idx >= 0) cursor.getString(idx) else null
        } else null
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun querySize(uri: Uri): Long? {
    return try {
      context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
          val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
          if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else null
        } else null
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun generatePassphrase(): String {
    val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    val random = SecureRandom()
    val sb = StringBuilder(32)
    repeat(32) { sb.append(alphabet[random.nextInt(alphabet.length)]) }
    return sb.toString()
  }

  private fun readUpTo(input: InputStream, buf: ByteArray): Int {
    var offset = 0
    while (offset < buf.size) {
      val n = input.read(buf, offset, buf.size - offset)
      if (n < 0) break
      offset += n
    }
    return offset
  }

  private fun sanitizeFileName(name: String): String {
    val cleaned = name.map { ch -> if (ch.code < 0x20 || ch.code == 0x7f || ch in "/\\") '_' else ch }.joinToString("").trim()
    val base = cleaned.ifEmpty { "file" }
    // The server validates UTF-8 byte length (max 255 bytes).
    val out = StringBuilder()
    var bytes = 0
    for (ch in base) {
      val b = ch.toString().toByteArray(Charsets.UTF_8).size
      if (bytes + b > 240) break
      out.append(ch)
      bytes += b
    }
    return out.toString().trim().ifEmpty { "file" }
  }

  /**
   * Copy, client-side v2-encrypt, and upload the content behind [uri]. The
   * passphrase and salt are remembered locally keyed by the resulting file id.
   */
  suspend fun uploadUri(
    uri: Uri,
    onProgress: (uploaded: Long, total: Long, phase: String) -> Unit,
  ): StoredFile {
    val resolver = context.contentResolver
    val providedName = queryDisplayName(uri)?.takeIf { it.isNotBlank() } ?: "file-${System.currentTimeMillis()}"
    val fileName = sanitizeFileName(providedName)
    val rawMime = resolver.getType(uri)
    val mime = AtlasApi.normalizeMime(rawMime, fileName)
    val fileType = AtlasApi.expectedFileType(mime)

    onProgress(0, 0, "Reading file")
    val tempPlain = File(context.cacheDir, "atlas_plain_${UUID.randomUUID()}")
    val tempEncrypted = File(context.cacheDir, "atlas_enc_${UUID.randomUUID()}")
    try {
      var plainSize = 0L
      val input = resolver.openInputStream(uri) ?: throw IOException("Cannot open selected file")
      input.use { src ->
        tempPlain.outputStream().buffered().use { dst ->
          val buf = ByteArray(64 * 1024)
          while (true) {
            val n = src.read(buf)
            if (n < 0) break
            if (n > 0) {
              dst.write(buf, 0, n)
              plainSize += n
            }
          }
        }
      }
      if (plainSize <= 0L) throw IllegalArgumentException("The selected file is empty")
      // Prefer the measured size; querySize is only a fallback hint.
      querySize(uri)?.let { if (it > 0 && it != plainSize) { /* provider mismatch: keep measured size */ } }

      onProgress(0, plainSize, "Encrypting")
      val passphrase = generatePassphrase()
      val salt = AtlasFileCrypto.randomSalt()
      val saltHex = AtlasFileCrypto.toHex(salt)
      tempEncrypted.outputStream().buffered().use { out ->
        FileInputStream(tempPlain).buffered().use { src ->
          AtlasFileCrypto.encryptV2Stream(src, out, plainSize, passphrase, salt)
        }
      }
      val encryptedSize = tempEncrypted.length()
      val chunkCount = ((encryptedSize + AtlasApi.CHUNK_SIZE - 1) / AtlasApi.CHUNK_SIZE).coerceAtLeast(1)
      val encryptedSizeForChunks = encryptedSize

      val init = try {
        api.initUpload(
          totalSize = encryptedSize,
          chunkCount = chunkCount,
          mimeType = mime,
          fileName = fileName,
          encryptedName = fileName,
        )
      } catch (e: AtlasApiException) {
        handlePendingError(e)
        throw e
      }
      val uploadId = init.upload_id?.takeIf { it.isNotBlank() }
        ?: throw AtlasApiException(500, "INVALID_RESPONSE", "Server did not return an upload id")
      val serverChunkSize = init.chunk_size?.takeIf { it > 0 } ?: AtlasApi.CHUNK_SIZE

      var uploaded = 0L
      var index = 0
      FileInputStream(tempEncrypted).buffered().use { src ->
        val buf = ByteArray(serverChunkSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        while (true) {
          val n = readUpTo(src, buf)
          if (n <= 0) break
          val data = if (n == buf.size) buf else buf.copyOf(n)
          onProgress(uploaded, encryptedSizeForChunks, "Uploading chunk ${index + 1}/$chunkCount")
          try {
            api.uploadChunk(uploadId, index, data)
          } catch (e: AtlasApiException) {
            handlePendingError(e)
            throw e
          }
          uploaded += n
          index++
          onProgress(uploaded, encryptedSizeForChunks, "Uploaded chunk $index/$chunkCount")
        }
      }
      if (index.toLong() != chunkCount) {
        throw AtlasApiException(400, "INCOMPLETE_UPLOAD", "Upload chunk count mismatch")
      }

      onProgress(encryptedSize, encryptedSize, "Finalizing")
      val complete = try {
        api.completeUpload(
          uploadId = uploadId,
          totalSize = encryptedSize,
          chunkCount = chunkCount,
          mimeType = mime,
          fileName = fileName,
          fileType = fileType,
        )
      } catch (e: AtlasApiException) {
        handlePendingError(e)
        throw e
      }
      val fileId = complete.file_id?.takeIf { it.isNotBlank() }
        ?: throw AtlasApiException(500, "INVALID_RESPONSE", "Server did not return a file id")

      val localThumbnail = generateLocalThumbnail(fileId, tempPlain, fileType, mime)
      if (localThumbnail) thumbnailMisses.remove(fileId)

      val stored = StoredFile(
        fileId = fileId,
        name = fileName,
        mimeType = mime,
        fileType = fileType,
        plaintextSize = plainSize,
        serverSize = encryptedSize,
        createdAt = nowIso(),
        source = "upload",
        status = "ready",
        saltHex = saltHex,
        passphrase = passphrase,
        encrypted = true,
        ownerId = currentOwnerId(),
        hasThumbnail = localThumbnail,
      )
      update { s ->
        val updatedFiles = listOf(stored) + s.localFiles.filterNot { it.fileId == fileId }
        val updatedSecrets = s.secrets + (
          fileId to StoredSecret(
            fileId = fileId,
            passphrase = passphrase,
            saltHex = saltHex,
            encrypted = true,
            ownerId = currentOwnerId(),
          )
          )
        val updatedAuth = s.auth?.let { auth ->
          complete.quota?.let { auth.copy(quota = it) } ?: auth
        }
        s.copy(localFiles = updatedFiles, secrets = updatedSecrets, auth = updatedAuth)
      }
      pushPassphraseToVaultIfUnlocked(fileId, passphrase)
      return stored
    } finally {
      tempPlain.delete()
      tempEncrypted.delete()
    }
  }

  /** Retries completeUpload if needed (not used by normal flow). */
  suspend fun downloadFromUrl(
    url: String,
    passphrase: String,
    format: String,
  ): StoredFile {
    val trimmedUrl = url.trim()
    if (trimmedUrl.isEmpty()) throw IllegalArgumentException("URL is required")
    if (passphrase.isNotEmpty() && (passphrase.length < 12 || passphrase.length > 128)) {
      throw IllegalArgumentException("Passphrase must be 12-128 characters")
    }
    val formatTrimmed = format.trim().ifEmpty { "bv*+ba/b" }
    val response = try {
      api.downloadFromUrl(trimmedUrl, passphrase, formatTrimmed)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    val fileId = response.file_id?.takeIf { it.isNotBlank() }
      ?: throw AtlasApiException(500, "INVALID_RESPONSE", "Server did not return a file id")
    val returnedPassphrase = response.passphrase?.takeIf { it.isNotBlank() } ?: passphrase
    val saltHex = response.salt.orEmpty()
    val mime = AtlasApi.normalizeMime(response.mime_type, response.file_name ?: "download")
    val fileType = response.file_type ?: AtlasApi.expectedFileType(mime)
    val plainSize = response.size ?: 0L
    val encrypted = saltHex.isNotBlank()
    val serverSize = if (encrypted) AtlasFileCrypto.encryptedV2Size(plainSize) else plainSize
    val stored = StoredFile(
      fileId = fileId,
      name = response.file_name?.takeIf { it.isNotBlank() } ?: fileId,
      mimeType = mime,
      fileType = fileType,
      plaintextSize = plainSize,
      serverSize = serverSize,
      createdAt = nowIso(),
      source = "url",
      status = "ready",
      saltHex = saltHex,
      passphrase = returnedPassphrase,
      encrypted = encrypted && returnedPassphrase.isNotBlank(),
      ownerId = currentOwnerId(),
    )
    update { s ->
      val updatedFiles = listOf(stored) + s.localFiles.filterNot { it.fileId == fileId }
      val updatedSecrets = if (stored.encrypted) {
        s.secrets + (
          fileId to StoredSecret(
            fileId = fileId,
            passphrase = returnedPassphrase,
            saltHex = saltHex,
            encrypted = true,
            ownerId = currentOwnerId(),
          )
          )
      } else s.secrets
      val updatedAuth = s.auth?.let { auth ->
        response.quota?.let { auth.copy(quota = it) } ?: auth
      }
      s.copy(localFiles = updatedFiles, secrets = updatedSecrets, auth = updatedAuth)
    }
    if (stored.encrypted) {
      pushPassphraseToVaultIfUnlocked(fileId, returnedPassphrase)
    }
    return stored
  }

  // --- Files ---

  /**
   * Fetches all non-deleted files owned by the current user from the server and
   * merges them into local state. Local passphrases/secrets are preserved; files
   * created on another device are listed with empty local secrets so the user is
   * prompted for their passphrase when downloading.
   */
  suspend fun syncRemoteFiles(): List<FileDto> {
    val files = try {
      api.listFiles()
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    val ownerId = currentOwnerId()
    update { s ->
      val existingById = s.localFiles.associateBy { it.fileId }
      val remoteIds = files.mapNotNull { it.id }.toSet()
      val merged = files.mapNotNull { dto ->
        val id = dto.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val existing = existingById[id]
        val secret = s.secrets[id]
        val mime = dto.mime_type?.takeIf { it.isNotBlank() } ?: existing?.mimeType ?: "application/octet-stream"
        val fileType = dto.file_type?.takeIf { it.isNotBlank() } ?: existing?.fileType ?: AtlasApi.expectedFileType(mime)
        val salt = dto.salt?.takeIf { it.isNotBlank() }
          ?: existing?.saltHex?.takeIf { it.isNotBlank() }
          ?: secret?.saltHex.orEmpty()
        val status = dto.status?.takeIf { it.isNotBlank() } ?: "ready"
        val folderId = dto.folder_id?.takeIf { it.isNotBlank() }
        val hasThumb = dto.has_thumbnail == true || existing?.hasThumbnail == true || hasLocalThumbnail(id)
        if (hasThumb) thumbnailMisses.remove(id)
        if (existing != null) {
          existing.copy(
            name = dto.encrypted_name?.takeIf { it.isNotBlank() } ?: existing.name.ifBlank { id },
            mimeType = mime,
            fileType = fileType,
            plaintextSize = if (existing.source == "server") (dto.size ?: existing.plaintextSize) else existing.plaintextSize,
            serverSize = dto.size ?: existing.serverSize,
            createdAt = dto.created_at?.takeIf { it.isNotBlank() } ?: existing.createdAt,
            status = status,
            saltHex = salt,
            passphrase = existing.passphrase.ifBlank { secret?.passphrase.orEmpty() },
            encrypted = existing.encrypted || salt.isNotBlank() || secret != null,
            ownerId = existing.ownerId ?: ownerId,
            folderId = folderId,
            hasThumbnail = hasThumb,
          )
        } else {
          StoredFile(
            fileId = id,
            name = dto.displayName(),
            mimeType = mime,
            fileType = fileType,
            plaintextSize = dto.size ?: 0L,
            serverSize = dto.size ?: 0L,
            createdAt = dto.created_at.orEmpty(),
            source = "server",
            status = status,
            saltHex = salt,
            passphrase = secret?.passphrase.orEmpty(),
            encrypted = salt.isNotBlank() || secret != null,
            ownerId = ownerId,
            folderId = folderId,
            hasThumbnail = hasThumb,
          )
        }
      }
      val localOnly = s.localFiles.filter { it.fileId !in remoteIds }.map { file ->
        val isOwn = ownerId == null || file.ownerId.isNullOrBlank() || file.ownerId == ownerId
        if (isOwn && file.status != "deleted") file.copy(status = "deleted") else file
      }
      s.copy(localFiles = merged + localOnly)
    }
    return files
  }

  suspend fun listDownloadRequests(): List<DownloadRequestDto> {
    return try {
      api.listDownloadRequests()
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
  }

  suspend fun deleteFile(fileId: String, dto: FileDto? = null) {
    try {
      api.deleteFile(fileId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    update { s ->
      val existing = s.localFiles.firstOrNull { it.fileId == fileId }
      val updated = if (existing != null) {
        existing.copy(status = "deleted")
      } else {
        val mime = dto?.mime_type ?: "application/octet-stream"
        StoredFile(
          fileId = fileId,
          name = dto?.displayName() ?: fileId,
          mimeType = mime,
          fileType = dto?.file_type ?: AtlasApi.expectedFileType(mime),
          plaintextSize = dto?.size ?: 0L,
          serverSize = dto?.size ?: 0L,
          createdAt = dto?.created_at ?: nowIso(),
          source = "server",
          status = "deleted",
          saltHex = dto?.salt.orEmpty(),
          passphrase = "",
          encrypted = !dto?.salt.isNullOrBlank(),
          ownerId = currentOwnerId(),
          folderId = dto?.folder_id?.takeIf { it.isNotBlank() },
          hasThumbnail = dto?.has_thumbnail == true,
        )
      }
      s.copy(localFiles = listOf(updated) + s.localFiles.filterNot { it.fileId == fileId })
    }
    refreshQuotaQuietly()
  }

  suspend fun restoreFile(fileId: String) {
    try {
      api.restoreFile(fileId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    update { s ->
      s.copy(localFiles = s.localFiles.map { if (it.fileId == fileId) it.copy(status = "ready") else it })
    }
    refreshQuotaQuietly()
  }

  suspend fun readUrlList(uri: Uri): List<String> {
    val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
      val builder = StringBuilder()
      val buf = CharArray(8192)
      while (true) {
        val n = reader.read(buf)
        if (n < 0) break
        if (builder.length + n > 2_000_000) {
          throw IllegalArgumentException("URL list file is too large")
        }
        builder.append(buf, 0, n)
      }
      builder.toString()
    } ?: throw IOException("Could not open the selected URL list file")
    return parseUrlList(text)
  }

  fun localFile(fileId: String): StoredFile? = _state.value.localFiles.firstOrNull { it.fileId == fileId }

  fun storedSecret(fileId: String): StoredSecret? = _state.value.secrets[fileId]

  fun hasStoredPassphrase(fileId: String): Boolean {
    val st = _state.value
    val pass = st.secrets[fileId]?.passphrase?.takeIf { it.isNotBlank() }
      ?: st.localFiles.firstOrNull { it.fileId == fileId }?.passphrase?.takeIf { it.isNotBlank() }
    return pass != null
  }

  /**
   * Returns true when the app should ask for a passphrase before downloading.
   * This includes definitely-encrypted files without a remembered passphrase
   * and remote files whose encryption metadata is unknown because they were
   * uploaded from another device (client-side v2 uploads carry no server salt).
   */
  fun needsPassphraseBeforeDownload(fileId: String, dto: FileDto?): Boolean {
    val st = _state.value
    val local = st.localFiles.firstOrNull { it.fileId == fileId }
    val secret = st.secrets[fileId]
    val saltHex = secret?.saltHex?.takeIf { it.isNotBlank() }
      ?: dto?.salt?.takeIf { it.isNotBlank() }
      ?: local?.saltHex.orEmpty()
    val encryptedByMeta = saltHex.isNotBlank() || secret?.encrypted == true || local?.encrypted == true
    val hasPass = !secret?.passphrase.isNullOrBlank() || !local?.passphrase.isNullOrBlank()
    if (encryptedByMeta) return !hasPass
    return dto != null && secret == null && (local == null || local.source == "server")
  }

  /**
   * Returns true when the file is definitely encrypted and no passphrase is
   * remembered, so the prompt cannot be skipped.
   */
  fun isPassphraseRequiredBeforeDownload(fileId: String, dto: FileDto?): Boolean {
    val st = _state.value
    val local = st.localFiles.firstOrNull { it.fileId == fileId }
    val secret = st.secrets[fileId]
    val saltHex = secret?.saltHex?.takeIf { it.isNotBlank() }
      ?: dto?.salt?.takeIf { it.isNotBlank() }
      ?: local?.saltHex.orEmpty()
    val encryptedByMeta = saltHex.isNotBlank() || secret?.encrypted == true || local?.encrypted == true
    val hasPass = !secret?.passphrase.isNullOrBlank() || !local?.passphrase.isNullOrBlank()
    return encryptedByMeta && !hasPass
  }

  suspend fun downloadFileTo(
    fileId: String,
    destinationUri: Uri,
    passphraseOverride: String? = null,
    dto: FileDto? = null,
    onProgress: (Long) -> Unit = {},
  ) {
    val st = _state.value
    val local = st.localFiles.firstOrNull { it.fileId == fileId }
    val secret = st.secrets[fileId]
    val saltHex = secret?.saltHex?.takeIf { it.isNotBlank() }
      ?: dto?.salt?.takeIf { it.isNotBlank() }
      ?: local?.saltHex.orEmpty()
    val encryptedByMeta = saltHex.isNotBlank() || secret?.encrypted == true || local?.encrypted == true
    val storedPass = secret?.passphrase?.takeIf { it.isNotBlank() }
      ?: local?.passphrase?.takeIf { it.isNotBlank() }
    val pass = passphraseOverride?.takeIf { it.isNotBlank() } ?: storedPass

    if (encryptedByMeta && pass.isNullOrBlank()) throw PassphraseRequiredException()

    val response = try {
      api.openFile(fileId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    response.use { resp ->
      val out = context.contentResolver.openOutputStream(destinationUri, "wt")
        ?: throw IOException("Cannot open destination file")
      try {
        out.buffered().use { dest ->
          AtlasFileCrypto.decryptOrCopyStream(
            source = resp.body.byteStream(),
            dest = dest,
            passphrase = pass,
            expectedSaltHex = saltHex.takeIf { it.isNotBlank() },
            legacyAllowed = encryptedByMeta || !pass.isNullOrBlank(),
            onProgress = onProgress,
          )
        }
      } catch (e: Throwable) {
        try {
          context.contentResolver.delete(destinationUri, null, null)
        } catch (_: Exception) {
        }
        throw e
      }
    }
    if (!passphraseOverride.isNullOrBlank() && !pass.isNullOrBlank()) {
      rememberFilePassphrase(fileId, pass, saltHex)
    }
  }

  // --- Streaming playback ---

  private fun parseContentRangeTotal(value: String?): Long? {
    if (value.isNullOrBlank()) return null
    val slash = value.lastIndexOf('/')
    if (slash < 0 || slash == value.lastIndex) return null
    return value.substring(slash + 1).trim().toLongOrNull()
  }

  private fun skipFully(input: InputStream, count: Long) {
    var remaining = count
    val buf = ByteArray(8192)
    while (remaining > 0) {
      val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
      if (n < 0) throw IOException("Unexpected end of response while skipping")
      remaining -= n
    }
  }

  private fun fetchRangeFromResponse(
    response: Response,
    start: Long,
    endInclusive: Long,
  ): ByteRangeData {
    response.use { resp ->
      val total = parseContentRangeTotal(resp.header("Content-Range"))
        ?: if (resp.code == 200) resp.body.contentLength().takeIf { it >= 0 } else null
      val input = resp.body.byteStream()
      if (resp.code == 200 && start > 0) skipFully(input, start)
      val wantedLong = endInclusive - start + 1L
      if (wantedLong <= 0L) return ByteRangeData(ByteArray(0), total)
      val wanted = wantedLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
      val buf = ByteArray(wanted)
      val n = readUpTo(input, buf)
      val data = if (n == buf.size) buf else buf.copyOf(n)
      return ByteRangeData(data, total)
    }
  }

  private fun fetchAccountRange(fileId: String, start: Long, endInclusive: Long): ByteRangeData {
    val response = try {
      api.openFile(fileId, "bytes=$start-$endInclusive")
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      throw e
    }
    return fetchRangeFromResponse(response, start, endInclusive)
  }

  private fun fetchPublicRange(token: String, start: Long, endInclusive: Long): ByteRangeData {
    val response = api.openShareFile(token, "bytes=$start-$endInclusive")
    return fetchRangeFromResponse(response, start, endInclusive)
  }

  suspend fun prepareAccountPlayback(request: PlaybackRequest): PreparedPlayback {
    val st = _state.value
    val fileId = request.fileId
    if (fileId.isBlank()) throw IllegalArgumentException("File ID is required")
    val local = st.localFiles.firstOrNull { it.fileId == fileId }
    val secret = st.secrets[fileId]
    val dto = request.dto
    val saltHex = secret?.saltHex?.takeIf { it.isNotBlank() }
      ?: dto?.salt?.takeIf { it.isNotBlank() }
      ?: local?.saltHex.orEmpty()
    val encryptedByMeta = saltHex.isNotBlank() || secret?.encrypted == true || local?.encrypted == true
    val storedPass = secret?.passphrase?.takeIf { it.isNotBlank() }
      ?: local?.passphrase?.takeIf { it.isNotBlank() }
    val pass = request.passphrase?.takeIf { it.isNotBlank() } ?: storedPass
    val legacyAllowed = encryptedByMeta || !pass.isNullOrBlank()
    val mime = request.mimeType.takeIf { it.isNotBlank() && it != "application/octet-stream" }
      ?: dto?.mime_type?.takeIf { it.isNotBlank() }
      ?: local?.mimeType?.takeIf { it.isNotBlank() }
      ?: "application/octet-stream"
    val fileType = request.fileType.takeIf { it.isNotBlank() && it != "other" }
      ?: dto?.file_type?.takeIf { it.isNotBlank() }
      ?: local?.fileType?.takeIf { it.isNotBlank() }
      ?: AtlasApi.expectedFileType(mime)
    val hint = local?.plaintextSize?.takeIf { it > 0L }
      ?: dto?.size?.takeIf { it > 0L }
      ?: request.sizeHint?.takeIf { it > 0L }
    val fetcher = ByteRangeFetcher { start, endInclusive ->
      fetchAccountRange(fileId, start, endInclusive)
    }
    val seekable = SeekableAtlasFile.open(
      fetcher = fetcher,
      passphrase = pass,
      expectedSaltHex = saltHex.takeIf { it.isNotBlank() },
      legacyAllowed = legacyAllowed,
      plaintextSizeHint = hint,
    )
    val isVideo = fileType == "video" || mime.lowercase().startsWith("video/")
    val key = fileId
    return PreparedPlayback(
      request = request,
      dataSource = SeekableMediaDataSource(seekable),
      size = seekable.plaintextSize,
      isVideo = isVideo,
      resumePositionMs = playbackPosition(key),
      playbackKey = key,
    )
  }

  suspend fun preparePublicPlayback(request: PlaybackRequest): PreparedPlayback {
    val token = request.publicToken?.trim().orEmpty()
    if (token.isEmpty()) throw IllegalArgumentException("Share token is required")
    val pass = request.passphrase?.takeIf { it.isNotBlank() }
    val fetcher = ByteRangeFetcher { start, endInclusive ->
      fetchPublicRange(token, start, endInclusive)
    }
    val seekable = SeekableAtlasFile.open(
      fetcher = fetcher,
      passphrase = pass,
      expectedSaltHex = null,
      legacyAllowed = !pass.isNullOrBlank(),
      plaintextSizeHint = request.sizeHint,
    )
    val mime = request.mimeType.takeIf { it.isNotBlank() } ?: "application/octet-stream"
    val fileType = request.fileType.takeIf { it.isNotBlank() && it != "other" }
      ?: AtlasApi.expectedFileType(mime)
    val isVideo = fileType == "video" || mime.lowercase().startsWith("video/")
    val key = "share:$token"
    return PreparedPlayback(
      request = request,
      dataSource = SeekableMediaDataSource(seekable),
      size = seekable.plaintextSize,
      isVideo = isVideo,
      resumePositionMs = playbackPosition(key),
      playbackKey = key,
    )
  }

  // --- Thumbnails ---

  private fun thumbnailFile(fileId: String): File {
    val dir = File(context.filesDir, "thumbs")
    if (!dir.exists()) dir.mkdirs()
    val safe = fileId.replace(Regex("[^A-Za-z0-9_-]"), "_")
    return File(dir, "$safe.jpg")
  }

  fun hasLocalThumbnail(fileId: String): Boolean {
    if (fileId.isBlank()) return false
    val file = thumbnailFile(fileId)
    return file.exists() && file.length() > 0L
  }

  private fun decodeSampledImage(source: File): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(source.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > 720 || bounds.outHeight / sample > 720) {
      sample *= 2
    }
    val opts = BitmapFactory.Options().apply {
      inSampleSize = sample
      inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return BitmapFactory.decodeFile(source.absolutePath, opts)
  }

  private fun extractMediaFrame(source: File, video: Boolean): Bitmap? {
    val retriever = MediaMetadataRetriever()
    return try {
      retriever.setDataSource(source.absolutePath)
      if (!video) {
        val embedded = retriever.embeddedPicture
        if (embedded != null && embedded.isNotEmpty()) {
          val decoded = BitmapFactory.decodeByteArray(embedded, 0, embedded.size)
          if (decoded != null) return decoded
        }
      }
      val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
        ?.toLongOrNull()
        ?: 0L
      val timestampUs = if (durationMs > 0L) {
        minOf(2_000_000L, (durationMs / 3L).coerceAtLeast(250L) * 1000L)
      } else {
        1_000_000L
      }
      retriever.getFrameAtTime(timestampUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
    } catch (_: Throwable) {
      null
    } finally {
      runCatching { retriever.release() }
    }
  }

  private fun centerCrop(src: Bitmap, width: Int, height: Int): Bitmap {
    val scale = max(width.toFloat() / src.width.toFloat(), height.toFloat() / src.height.toFloat())
    val scaledW = (src.width * scale).roundToInt().coerceAtLeast(1)
    val scaledH = (src.height * scale).roundToInt().coerceAtLeast(1)
    val left = (width - scaledW) / 2f
    val top = (height - scaledH) / 2f
    val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    canvas.drawBitmap(src, null, RectF(left, top, left + scaledW, top + scaledH), paint)
    return out
  }

  private fun generateLocalThumbnail(
    fileId: String,
    source: File,
    fileType: String,
    mime: String,
  ): Boolean {
    if (!source.exists() || source.length() <= 0L) return false
    val lowerMime = mime.lowercase()
    val bitmap = try {
      when {
        fileType == "image" || lowerMime.startsWith("image/") -> decodeSampledImage(source)
        fileType == "video" || lowerMime.startsWith("video/") -> extractMediaFrame(source, video = true)
        fileType == "audio" || lowerMime.startsWith("audio/") -> extractMediaFrame(source, video = false)
        else -> null
      }
    } catch (_: Throwable) {
      null
    } ?: return false
    return try {
      val cropped = centerCrop(bitmap, 320, 240)
      val dest = thumbnailFile(fileId)
      FileOutputStream(dest).use { out ->
        cropped.compress(Bitmap.CompressFormat.JPEG, 82, out)
      }
      if (cropped !== bitmap) cropped.recycle()
      bitmap.recycle()
      dest.length() > 0L
    } catch (_: Throwable) {
      runCatching { bitmap.recycle() }
      false
    }
  }

  suspend fun loadThumbnail(fileId: String): ByteArray? {
    thumbnailCache[fileId]?.let { return it }
    if (fileId.isNotBlank() && hasLocalThumbnail(fileId)) {
      val localBytes = try { thumbnailFile(fileId).readBytes() } catch (_: Throwable) { null }
      if (localBytes != null && localBytes.isNotEmpty()) {
        if (thumbnailCache.size > 64) thumbnailCache.clear()
        thumbnailCache[fileId] = localBytes
        thumbnailMisses.remove(fileId)
        return localBytes
      }
    }
    if (thumbnailMisses.contains(fileId)) return null
    val bytes = try {
      api.getThumbnail(fileId)
    } catch (e: AtlasApiException) {
      handlePendingError(e)
      if (e.errorCode == "THUMBNAIL_NOT_FOUND") {
        thumbnailMisses.add(fileId)
        return null
      }
      throw e
    } catch (_: Exception) {
      return null
    }
    val decrypted: ByteArray? = if (bytes.size >= 8 && AtlasFileCrypto.isV2Magic(bytes.copyOfRange(0, 8))) {
      val st = _state.value
      val secret = st.secrets[fileId]
      val local = st.localFiles.firstOrNull { it.fileId == fileId }
      val pass = secret?.passphrase?.takeIf { it.isNotBlank() } ?: local?.passphrase?.takeIf { it.isNotBlank() }
      val saltHex = secret?.saltHex?.takeIf { it.isNotBlank() } ?: local?.saltHex?.takeIf { it.isNotBlank() }
      if (pass.isNullOrBlank()) {
        null
      } else {
        try {
          AtlasFileCrypto.decryptOrCopyBytes(bytes, pass, saltHex, legacyAllowed = !saltHex.isNullOrBlank())
        } catch (_: CorruptEncryptedFileException) {
          null
        } catch (_: PassphraseRequiredException) {
          null
        }
      }
    } else {
      bytes
    }
    if (decrypted != null) {
      if (thumbnailCache.size > 64) thumbnailCache.clear()
      thumbnailCache[fileId] = decrypted
    }
    return decrypted
  }

  fun cachedThumbnail(fileId: String): ByteArray? = thumbnailCache[fileId]

  fun clearThumbnailCache() {
    thumbnailCache.clear()
    thumbnailMisses.clear()
  }

  fun sanitizeSuggestedName(name: String): String = sanitizeFileName(name)
}
