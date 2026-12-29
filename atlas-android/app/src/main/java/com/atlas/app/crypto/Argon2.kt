package com.atlas.app.crypto

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/**
 * Argon2id key derivation compatible with the Atlas server:
 * memory = 32 MiB, iterations = 2, parallelism = 4, version 0x13, 64-byte output.
 *
 * The v2 AEAD format uses the first 32 bytes as its XChaCha20-Poly1305 key.
 * The legacy format uses bytes 0..31 as AES-256-CTR key and bytes 32..63 as
 * the HMAC-SHA256 key.
 */
object Argon2 {
  const val SALT_LEN = 16
  const val MEMORY_KB = 32768
  const val ITERATIONS = 2
  const val PARALLELISM = 4
  const val KEY_LEN = 64

  fun deriveKey(passphrase: String, salt: ByteArray): ByteArray {
    require(salt.size == SALT_LEN) { "salt must be $SALT_LEN bytes" }
    val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
      .withVersion(Argon2Parameters.ARGON2_VERSION_13)
      .withSalt(salt)
      .withIterations(ITERATIONS)
      .withMemoryAsKB(MEMORY_KB)
      .withParallelism(PARALLELISM)
      .build()
    val generator = Argon2BytesGenerator()
    generator.init(params)
    val out = ByteArray(KEY_LEN)
    generator.generateBytes(passphrase.toByteArray(Charsets.UTF_8), out)
    return out
  }
}
