package com.atlas.app.crypto

import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class AtlasFileCryptoTest {
  private fun resourceBytes(name: String): ByteArray {
    val stream = javaClass.classLoader!!.getResourceAsStream(name)
      ?: error("missing test resource $name")
    return stream.use { it.readBytes() }
  }

  private fun resourceJson(name: String) = JsonParser.parseString(
    resourceBytes(name).toString(Charsets.UTF_8),
  ).asJsonObject

  private fun sha256(data: ByteArray): String =
    AtlasFileCrypto.toHex(MessageDigest.getInstance("SHA-256").digest(data))

  @Test
  fun hChaCha20MatchesDraftTestVector() {
    val key = ByteArray(32) { it.toByte() }
    val nonce = AtlasFileCrypto.fromHex("000000090000004a0000000031415927")
    val expected = AtlasFileCrypto.fromHex(
      "82413b4227b27bfed30e42508a877d73a0f9e4d58a74a853c12ec41326d3ecdc",
    )
    assertArrayEquals(expected, XChaCha20Poly1305.hChaCha20(key, nonce))
  }

  @Test
  fun argon2KeyMatchesRustFixture() {
    val meta = resourceJson("v2_encrypted.json")
    val passphrase = meta.get("passphrase").asString
    val salt = AtlasFileCrypto.fromHex(meta.get("salt").asString)
    val expectedKey = AtlasFileCrypto.fromHex(meta.get("key").asString)
    val derived = Argon2.deriveKey(passphrase, salt)
    assertEquals(64, derived.size)
    assertArrayEquals(expectedKey, derived)
  }

  @Test
  fun decryptsRustV2Fixture() {
    val meta = resourceJson("v2_encrypted.json")
    val encrypted = resourceBytes("v2_encrypted.bin")
    val passphrase = meta.get("passphrase").asString
    val saltHex = meta.get("salt").asString
    val plain = AtlasFileCrypto.decryptV2Bytes(encrypted, passphrase, saltHex)
    assertEquals(meta.get("plaintext_size").asLong, plain.size.toLong())
    assertEquals(meta.get("plaintext_sha256").asString, sha256(plain))
    for (i in plain.indices) {
      val expected = ((i * 31 + 7) % 251).toByte()
      if (plain[i] != expected) error("plaintext mismatch at $i")
    }
  }

  @Test
  fun decryptsLegacyGoFixture() {
    val meta = resourceJson("go_encrypted.json")
    val encrypted = resourceBytes("go_encrypted.bin")
    val passphrase = meta.get("passphrase").asString
    val saltHex = meta.get("salt").asString
    val plain = AtlasFileCrypto.decryptLegacyBytes(encrypted, passphrase, saltHex)
    assertEquals(meta.get("plaintext_size").asLong, plain.size.toLong())
    assertEquals(meta.get("plaintext_sha256").asString, sha256(plain))
    for (i in plain.indices) {
      val expected = ((i * 31 + 7) % 251).toByte()
      if (plain[i] != expected) error("plaintext mismatch at $i")
    }
  }

  @Test
  fun decryptOrCopyDetectsV2AndLegacy() {
    val v2Meta = resourceJson("v2_encrypted.json")
    val v2Plain = AtlasFileCrypto.decryptOrCopyBytes(
      resourceBytes("v2_encrypted.bin"),
      v2Meta.get("passphrase").asString,
      v2Meta.get("salt").asString,
    )
    assertEquals(v2Meta.get("plaintext_sha256").asString, sha256(v2Plain))

    val legacyMeta = resourceJson("go_encrypted.json")
    val legacyPlain = AtlasFileCrypto.decryptOrCopyBytes(
      resourceBytes("go_encrypted.bin"),
      legacyMeta.get("passphrase").asString,
      legacyMeta.get("salt").asString,
    )
    assertEquals(legacyMeta.get("plaintext_sha256").asString, sha256(legacyPlain))

    val plaintext = "not encrypted at all".toByteArray()
    val copied = AtlasFileCrypto.decryptOrCopyBytes(plaintext, null, null, legacyAllowed = false)
    assertArrayEquals(plaintext, copied)
    assertThrows(PassphraseRequiredException::class.java) {
      AtlasFileCrypto.decryptOrCopyBytes(resourceBytes("v2_encrypted.bin"), null, null)
    }
  }

  @Test
  fun wrongPassphraseAndTamperingAreRejected() {
    val meta = resourceJson("v2_encrypted.json")
    val encrypted = resourceBytes("v2_encrypted.bin")
    assertThrows(CorruptEncryptedFileException::class.java) {
      AtlasFileCrypto.decryptV2Bytes(encrypted, "definitely-the-wrong-passphrase", meta.get("salt").asString)
    }
    val tampered = encrypted.copyOf()
    tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
    assertThrows(CorruptEncryptedFileException::class.java) {
      AtlasFileCrypto.decryptV2Bytes(tampered, meta.get("passphrase").asString, meta.get("salt").asString)
    }
    assertThrows(CorruptEncryptedFileException::class.java) {
      AtlasFileCrypto.decryptV2Bytes(encrypted, meta.get("passphrase").asString, "ffffffffffffffffffffffffffffffff")
    }

    val legacyMeta = resourceJson("go_encrypted.json")
    val legacy = resourceBytes("go_encrypted.bin")
    val legacyTampered = legacy.copyOf()
    legacyTampered[legacyTampered.lastIndex] = (legacyTampered[legacyTampered.lastIndex].toInt() xor 0x01).toByte()
    assertThrows(CorruptEncryptedFileException::class.java) {
      AtlasFileCrypto.decryptLegacyBytes(
        legacyTampered,
        legacyMeta.get("passphrase").asString,
        legacyMeta.get("salt").asString,
      )
    }
  }

  @Test
  fun v2EncryptDecryptRoundTripAllChunkBoundaries() {
    val sizes = listOf(0, 1, 4096, AtlasFileCrypto.CHUNK_SIZE.toLong() - 1, AtlasFileCrypto.CHUNK_SIZE.toLong() + 17)
    val passphrase = "round-trip-passphrase-123"
    for (size in sizes) {
      val plain = ByteArray(size.toInt()) { i -> ((i * 17 + 3) % 253).toByte() }
      val salt = AtlasFileCrypto.randomSalt()
      val noncePrefix = AtlasFileCrypto.randomNoncePrefix()
      val out = ByteArrayOutputStream()
      val header = AtlasFileCrypto.encryptV2Stream(
        ByteArrayInputStream(plain),
        out,
        size,
        passphrase,
        salt,
        noncePrefix,
      )
      val encrypted = out.toByteArray()
      assertEquals(AtlasFileCrypto.encryptedV2Size(size), encrypted.size.toLong())
      assertEquals(AtlasFileCrypto.chunkCountForPlaintext(size), header.chunkCount)
      assertTrue(AtlasFileCrypto.isV2Magic(encrypted.copyOfRange(0, 8)))
      val decrypted = AtlasFileCrypto.decryptV2Bytes(encrypted, passphrase, AtlasFileCrypto.toHex(salt))
      assertArrayEquals(plain, decrypted)
    }
  }

  @Test
  fun v2ApproximationOfEncryptedSizeMatchesFixture() {
    val meta = resourceJson("v2_encrypted.json")
    val plainSize = meta.get("plaintext_size").asLong
    assertEquals(meta.get("encrypted_size").asLong, AtlasFileCrypto.encryptedV2Size(plainSize))
  }
}
