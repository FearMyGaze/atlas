package com.atlas.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import com.atlas.app.BuildConfig
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persists the server URL, auth token/session, locally remembered file
 * passphrases, and locally-created share links.
 *
 * Secrets are encrypted with an AES-256-GCM key held by Android Keystore, so
 * the SharedPreferences file never contains plaintext tokens or passphrases.
 * Non-secret data (such as the server URL) lives in the same encrypted blob for
 * simplicity.
 */
class AtlasPreferences(context: Context) {
  private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val gson: Gson = GsonBuilder().create()

  @Synchronized
  fun load(): StoredState {
    val blob = prefs.getString(KEY_BLOB, null) ?: return StoredState()
    return try {
      val plain = decrypt(blob)
      gson.fromJson(plain, StoredState::class.java)?.let { normalize(it) } ?: StoredState()
    } catch (_: Exception) {
      // Keystore entries can be invalidated after a device restore or lock
      // change. Fail closed to a fresh state rather than crashing.
      StoredState()
    }
  }

  @Synchronized
  fun save(state: StoredState) {
    try {
      val json = gson.toJson(state)
      prefs.edit { putString(KEY_BLOB, encrypt(json)) }
    } catch (_: Exception) {
      // Keep the app usable even if keystore is temporarily unavailable.
    }
  }

  private fun normalize(state: StoredState): StoredState {
    val auth = state.auth?.takeIf { it.token.isNotBlank() && it.sessionId.isNotBlank() }
    val bundledServerUrl = BuildConfig.DEFAULT_SERVER_URL.trim()
    val previousBundled = state.bundledServerUrl.trim()
    val currentServerUrl = state.serverUrl.trim()
    // Follow local.properties when it changes (or when upgrading from a
    // version that did not record the bundled default), while preserving a URL
    // the user manually entered in the app.
    val resolvedServerUrl = when {
      bundledServerUrl.isEmpty() -> currentServerUrl
      currentServerUrl.isEmpty() -> bundledServerUrl
      bundledServerUrl != previousBundled &&
        (previousBundled.isEmpty() || currentServerUrl == previousBundled) -> bundledServerUrl
      else -> currentServerUrl
    }
    return state.copy(
      serverUrl = resolvedServerUrl,
      bundledServerUrl = bundledServerUrl,
      auth = auth,
      vault = state.vault,
      secrets = state.secrets ?: emptyMap(),
      localFiles = state.localFiles ?: emptyList(),
      createdShares = state.createdShares ?: emptyList(),
      playbackPositions = state.playbackPositions ?: emptyMap(),
      biometricLockEnabled = state.biometricLockEnabled,
    )
  }

  private fun getOrCreateKey(): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
    if (existing != null) return existing.secretKey

    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
    val spec = KeyGenParameterSpec.Builder(
      KEY_ALIAS,
      KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
      .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
      .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
      .setKeySize(256)
      .setRandomizedEncryptionRequired(true)
      .build()
    generator.init(spec)
    return generator.generateKey()
  }

  private fun encrypt(plaintext: String): String {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
    val iv = cipher.iv
    val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
    return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ciphertext, Base64.NO_WRAP)
  }

  private fun decrypt(blob: String): String {
    val parts = blob.split(":", limit = 2)
    require(parts.size == 2) { "invalid encrypted storage blob" }
    val iv = Base64.decode(parts[0], Base64.NO_WRAP)
    val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
    return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
  }

  companion object {
    private const val PREFS_NAME = "atlas_secure_prefs"
    private const val KEY_BLOB = "encrypted_state_v1"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "atlas_master_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
  }
}
