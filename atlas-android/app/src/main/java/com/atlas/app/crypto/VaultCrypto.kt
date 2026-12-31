package com.atlas.app.crypto

import com.atlas.app.tr

import com.atlas.app.R

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/** A wrapped secret exactly as stored on the server (hex encoded). */
data class WrappedSecret(
  val wrappedHex: String,
  val nonceHex: String,
)

/**
 * Client-side key vault cryptography.
 *
 * The vault key is a random 32-byte value that never leaves the device in
 * plaintext. It is wrapped with a key derived from the user's separate vault
 * passphrase using Argon2id, then XChaCha20-Poly1305. Per-file secrets
 * (passphrases or raw AEAD keys) are wrapped directly with the vault key.
 *
 * Every wrapped value is bound to its owner with AEAD associated data so a
 * ciphertext cannot be moved between users or files by the server.
 */
object VaultCrypto {
  const val KEY_LEN = 32
  const val SALT_LEN = 16
  const val NONCE_LEN = 24
  const val TAG_LEN = 16
  const val WRAPPED_KEY_LEN = KEY_LEN + TAG_LEN
  const val RECOVERY_KEY_LEN = 32

  const val DEFAULT_MEMORY_KB = 32768
  const val DEFAULT_ITERATIONS = 2
  const val DEFAULT_PARALLELISM = 4

  const val MIN_MEMORY_KB = 8 * 1024
  const val MAX_MEMORY_KB = 256 * 1024
  const val MIN_ITERATIONS = 1
  const val MAX_ITERATIONS = 10
  const val MIN_PARALLELISM = 1
  const val MAX_PARALLELISM = 16

  fun generateVaultKey(): ByteArray = AtlasFileCrypto.randomBytes(KEY_LEN)

  fun randomSalt(): ByteArray = AtlasFileCrypto.randomBytes(SALT_LEN)

  fun generateRecoveryKey(): ByteArray = AtlasFileCrypto.randomBytes(RECOVERY_KEY_LEN)

  /** Normalizes a pasted recovery key (whitespace/newlines and optional 0x prefix). */
  fun normalizeRecoveryKeyHex(raw: String): String {
    val cleaned = raw.filterNot { it.isWhitespace() }
    return if (cleaned.startsWith("0x", ignoreCase = true)) cleaned.substring(2) else cleaned
  }

  /** True when [raw] looks like a complete 32-byte hex recovery key. */
  fun looksLikeRecoveryKey(raw: String): Boolean {
    val cleaned = normalizeRecoveryKeyHex(raw)
    return cleaned.length == RECOVERY_KEY_LEN * 2 &&
      cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
  }

  fun deriveWrappingKey(
    passphrase: String,
    salt: ByteArray,
    memoryKb: Int = DEFAULT_MEMORY_KB,
    iterations: Int = DEFAULT_ITERATIONS,
    parallelism: Int = DEFAULT_PARALLELISM,
  ): ByteArray {
    require(salt.size == SALT_LEN) { tr(R.string.atlas_vault_salt_must_be_0_bytes_7193795d, SALT_LEN) }
    require(memoryKb in MIN_MEMORY_KB..MAX_MEMORY_KB) { tr(R.string.atlas_invalid_vault_kdf_memory_parameter_2e9e6069) }
    require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { tr(R.string.atlas_invalid_vault_kdf_iteration_parameter_04599623) }
    require(parallelism in MIN_PARALLELISM..MAX_PARALLELISM) { tr(R.string.atlas_invalid_vault_kdf_parallelism_parameter_5ce92ff9) }
    val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
      .withVersion(Argon2Parameters.ARGON2_VERSION_13)
      .withSalt(salt)
      .withIterations(iterations)
      .withMemoryAsKB(memoryKb)
      .withParallelism(parallelism)
      .build()
    val generator = Argon2BytesGenerator()
    generator.init(params)
    val out = ByteArray(KEY_LEN)
    generator.generateBytes(passphrase.toByteArray(Charsets.UTF_8), out)
    return out
  }

  fun wrapKey(wrappingKey: ByteArray, secret: ByteArray, aad: ByteArray): WrappedSecret {
    require(wrappingKey.size == KEY_LEN) { "wrapping key must be $KEY_LEN bytes" }
    val nonce = AtlasFileCrypto.randomBytes(NONCE_LEN)
    val sealed = XChaCha20Poly1305.seal(wrappingKey, nonce, secret, aad)
    return WrappedSecret(
      wrappedHex = AtlasFileCrypto.toHex(sealed),
      nonceHex = AtlasFileCrypto.toHex(nonce),
    )
  }

  fun unwrapKey(wrappingKey: ByteArray, wrappedHex: String, nonceHex: String, aad: ByteArray): ByteArray {
    require(wrappingKey.size == KEY_LEN) { "wrapping key must be $KEY_LEN bytes" }
    val nonce = try {
      AtlasFileCrypto.fromHex(nonceHex)
    } catch (_: IllegalArgumentException) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_vault_nonce_3ee3e1a3))
    }
    val wrapped = try {
      AtlasFileCrypto.fromHex(wrappedHex)
    } catch (_: IllegalArgumentException) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_vault_ciphertext_c6efc1b8))
    }
    if (nonce.size != NONCE_LEN) throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_vault_nonce_3ee3e1a3))
    if (wrapped.size < TAG_LEN) throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_vault_ciphertext_c6efc1b8))
    return XChaCha20Poly1305.open(wrappingKey, nonce, wrapped, aad)
  }

  fun vaultAad(userId: String): ByteArray =
    "atlas:vault:v1:".toByteArray(Charsets.UTF_8) + userId.toByteArray(Charsets.UTF_8)

  fun recoveryAad(userId: String): ByteArray =
    "atlas:vault-recovery:v1:".toByteArray(Charsets.UTF_8) + userId.toByteArray(Charsets.UTF_8)

  fun fileKeyAad(userId: String, fileId: String): ByteArray =
    "atlas:file-key:v1:".toByteArray(Charsets.UTF_8) +
      userId.toByteArray(Charsets.UTF_8) +
      byteArrayOf(0) +
      fileId.toByteArray(Charsets.UTF_8)

  fun wipe(bytes: ByteArray?) {
    bytes?.fill(0)
  }
}
