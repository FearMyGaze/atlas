package com.atlas.app.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VaultCryptoTest {
  @Test
  fun wrappingKeyDerivationIsDeterministicAndParameterSensitive() {
    val salt = ByteArray(16) { it.toByte() }
    val a = VaultCrypto.deriveWrappingKey("correct horse battery staple", salt)
    val b = VaultCrypto.deriveWrappingKey("correct horse battery staple", salt)
    assertEquals(32, a.size)
    assertArrayEquals(a, b)

    val differentPassphrase = VaultCrypto.deriveWrappingKey("correct horse battery staple!", salt)
    assertFalse(a.contentEquals(differentPassphrase))

    val differentSalt = VaultCrypto.deriveWrappingKey("correct horse battery staple", ByteArray(16) { (it + 1).toByte() })
    assertFalse(a.contentEquals(differentSalt))

    val differentIterations = VaultCrypto.deriveWrappingKey(
      "correct horse battery staple",
      salt,
      iterations = VaultCrypto.DEFAULT_ITERATIONS + 1,
    )
    assertFalse(a.contentEquals(differentIterations))
  }

  @Test
  fun wrappingKeyDerivationValidatesParameters() {
    val salt = ByteArray(16)
    assertThrows(IllegalArgumentException::class.java) { VaultCrypto.deriveWrappingKey("passphrase", ByteArray(15)) }
    assertThrows(IllegalArgumentException::class.java) { VaultCrypto.deriveWrappingKey("passphrase", salt, memoryKb = 1024) }
    assertThrows(IllegalArgumentException::class.java) { VaultCrypto.deriveWrappingKey("passphrase", salt, iterations = 0) }
    assertThrows(IllegalArgumentException::class.java) { VaultCrypto.deriveWrappingKey("passphrase", salt, parallelism = 0) }
  }

  @Test
  fun wrapAndUnwrapVaultKeyRoundTrips() {
    val passphrase = "a-very-long-vault-passphrase"
    val salt = VaultCrypto.randomSalt()
    val wrappingKey = VaultCrypto.deriveWrappingKey(passphrase, salt)
    val vaultKey = VaultCrypto.generateVaultKey()
    val aad = VaultCrypto.vaultAad("user-123")

    val wrapped = VaultCrypto.wrapKey(wrappingKey, vaultKey, aad)
    assertEquals(VaultCrypto.WRAPPED_KEY_LEN * 2, wrapped.wrappedHex.length)
    assertEquals(VaultCrypto.NONCE_LEN * 2, wrapped.nonceHex.length)

    val opened = VaultCrypto.unwrapKey(wrappingKey, wrapped.wrappedHex, wrapped.nonceHex, aad)
    assertArrayEquals(vaultKey, opened)

    val wrongWrappingKey = VaultCrypto.deriveWrappingKey("other-vault-passphrase", salt)
    assertThrows(CorruptEncryptedFileException::class.java) {
      VaultCrypto.unwrapKey(wrongWrappingKey, wrapped.wrappedHex, wrapped.nonceHex, aad)
    }

    val otherUserAad = VaultCrypto.vaultAad("user-456")
    assertThrows(CorruptEncryptedFileException::class.java) {
      VaultCrypto.unwrapKey(wrappingKey, wrapped.wrappedHex, wrapped.nonceHex, otherUserAad)
    }
  }

  @Test
  fun recoveryKeyWrapsVaultKeyWithDistinctAad() {
    val recoveryKey = VaultCrypto.generateRecoveryKey()
    val vaultKey = VaultCrypto.generateVaultKey()
    val aad = VaultCrypto.recoveryAad("user-123")
    val wrapped = VaultCrypto.wrapKey(recoveryKey, vaultKey, aad)

    assertArrayEquals(vaultKey, VaultCrypto.unwrapKey(recoveryKey, wrapped.wrappedHex, wrapped.nonceHex, aad))
    assertThrows(CorruptEncryptedFileException::class.java) {
      VaultCrypto.unwrapKey(recoveryKey, wrapped.wrappedHex, wrapped.nonceHex, VaultCrypto.vaultAad("user-123"))
    }
  }

  @Test
  fun fileKeyWrappingBindsUserAndFileIds() {
    val vaultKey = VaultCrypto.generateVaultKey()
    val passphrase = "file-level-passphrase-1234"
    val secret = passphrase.toByteArray(Charsets.UTF_8)
    val wrapped = VaultCrypto.wrapKey(vaultKey, secret, VaultCrypto.fileKeyAad("user-a", "file-1"))

    val opened = VaultCrypto.unwrapKey(
      vaultKey,
      wrapped.wrappedHex,
      wrapped.nonceHex,
      VaultCrypto.fileKeyAad("user-a", "file-1"),
    )
    assertEquals(passphrase, opened.toString(Charsets.UTF_8))

    assertThrows(CorruptEncryptedFileException::class.java) {
      VaultCrypto.unwrapKey(vaultKey, wrapped.wrappedHex, wrapped.nonceHex, VaultCrypto.fileKeyAad("user-b", "file-1"))
    }
    assertThrows(CorruptEncryptedFileException::class.java) {
      VaultCrypto.unwrapKey(vaultKey, wrapped.wrappedHex, wrapped.nonceHex, VaultCrypto.fileKeyAad("user-a", "file-2"))
    }
  }

  @Test
  fun fileKeyWrappingSupportsRawAeadKeys() {
    val vaultKey = VaultCrypto.generateVaultKey()
    val aeadKey = AtlasFileCrypto.randomBytes(32)
    val wrapped = VaultCrypto.wrapKey(vaultKey, aeadKey, VaultCrypto.fileKeyAad("user-a", "file-1"))
    val opened = VaultCrypto.unwrapKey(
      vaultKey,
      wrapped.wrappedHex,
      wrapped.nonceHex,
      VaultCrypto.fileKeyAad("user-a", "file-1"),
    )
    assertArrayEquals(aeadKey, opened)
    assertNotEquals(AtlasFileCrypto.toHex(aeadKey), wrapped.wrappedHex)
  }

  @Test
  fun malformedWrappedValuesFailCleanly() {
    val vaultKey = VaultCrypto.generateVaultKey()
    val aad = VaultCrypto.vaultAad("user-a")
    assertThrows(CorruptEncryptedFileException::class.java) {
      VaultCrypto.unwrapKey(vaultKey, "zz", "00".repeat(24), aad)
    }
    assertThrows(CorruptEncryptedFileException::class.java) {
      VaultCrypto.unwrapKey(vaultKey, "00".repeat(48), "00".repeat(23), aad)
    }
    assertThrows(CorruptEncryptedFileException::class.java) {
      VaultCrypto.unwrapKey(vaultKey, "00".repeat(15), "00".repeat(24), aad)
    }
  }

  @Test
  fun recoveryKeyInputNormalizesWhitespaceAndPrefix() {
    val key = "0123456789abcdef".repeat(4)
    assertEquals(key, VaultCrypto.normalizeRecoveryKeyHex("  $key\n"))
    assertEquals(key, VaultCrypto.normalizeRecoveryKeyHex("0x$key"))
    assertEquals(key, VaultCrypto.normalizeRecoveryKeyHex("0X ${key.chunked(8).joinToString(" \n ")}"))
    assertEquals(true, VaultCrypto.looksLikeRecoveryKey("$key\n"))
    assertEquals(true, VaultCrypto.looksLikeRecoveryKey("0x${key.uppercase()}"))
    assertEquals(false, VaultCrypto.looksLikeRecoveryKey(key.dropLast(1)))
    assertEquals(false, VaultCrypto.looksLikeRecoveryKey("${key.dropLast(1)}z"))
    assertEquals(false, VaultCrypto.looksLikeRecoveryKey("a-very-long-vault-passphrase"))
  }
}
