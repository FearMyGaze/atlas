package com.atlas.app.crypto

import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Collections

class SeekableAtlasFileTest {
  private fun resourceBytes(name: String): ByteArray {
    val stream = javaClass.classLoader!!.getResourceAsStream(name)
      ?: error("missing test resource $name")
    return stream.use { it.readBytes() }
  }

  private fun resourceJson(name: String) = JsonParser.parseString(
    resourceBytes(name).toString(Charsets.UTF_8),
  ).asJsonObject

  private fun bytesFetcher(
    data: ByteArray,
    requested: MutableList<Long>? = null,
  ): ByteRangeFetcher = ByteRangeFetcher { start, endInclusive ->
    if (requested != null) synchronized(requested) { requested.add(start) }
    require(start >= 0 && endInclusive >= start) { "invalid range $start-$endInclusive" }
    if (start >= data.size.toLong()) {
      throw IllegalArgumentException("range starts past EOF: $start")
    }
    val last = minOf(endInclusive, data.size - 1L).toInt()
    ByteRangeData(data.copyOfRange(start.toInt(), last + 1), data.size.toLong())
  }

  private fun expectedPlain(meta: com.google.gson.JsonObject): ByteArray {
    val size = meta.get("plaintext_size").asLong.toInt()
    return ByteArray(size) { i -> ((i * 31 + 7) % 251).toByte() }
  }

  private fun readAt(file: SeekableAtlasFile, position: Long, length: Int): ByteArray {
    val buf = ByteArray(length)
    var filled = 0
    while (filled < length) {
      val n = file.read(position + filled, buf, filled, length - filled)
      if (n < 0) break
      filled += n
    }
    return if (filled == length) buf else buf.copyOf(filled)
  }

  @Test
  fun randomAccessReadsV2FixtureAcrossChunks() {
    val meta = resourceJson("v2_encrypted.json")
    val encrypted = resourceBytes("v2_encrypted.bin")
    val expected = expectedPlain(meta)
    val passphrase = meta.get("passphrase").asString
    val salt = meta.get("salt").asString
    val requested = mutableListOf<Long>()
    val file = SeekableAtlasFile.open(
      fetcher = bytesFetcher(encrypted, requested),
      passphrase = passphrase,
      expectedSaltHex = salt,
    )
    try {
      assertEquals(meta.get("plaintext_size").asLong, file.plaintextSize)
      assertArrayEquals(expected.copyOfRange(0, 100), readAt(file, 0, 100))

      val crossStart = AtlasFileCrypto.CHUNK_SIZE - 32
      assertArrayEquals(
        expected.copyOfRange(crossStart, crossStart + 128),
        readAt(file, crossStart.toLong(), 128),
      )
      val chunk1Start = 64L + AtlasFileCrypto.CHUNK_SIZE + AtlasFileCrypto.TAG_LEN
      assertTrue(
        "expected a direct range request for chunk 1 at $chunk1Start, got $requested",
        requested.contains(chunk1Start),
      )
      val tailStart = expected.size - 250
      assertArrayEquals(expected.copyOfRange(tailStart, expected.size), readAt(file, tailStart.toLong(), 250))
      assertEquals(-1, file.read(expected.size.toLong(), ByteArray(16), 0, 16))
    } finally {
      file.close()
    }
  }

  @Test
  fun randomAccessReadsLegacyFixtureAcrossChunks() {
    val meta = resourceJson("go_encrypted.json")
    val encrypted = resourceBytes("go_encrypted.bin")
    val expected = expectedPlain(meta)
    val file = SeekableAtlasFile.open(
      fetcher = bytesFetcher(encrypted),
      passphrase = meta.get("passphrase").asString,
      expectedSaltHex = meta.get("salt").asString,
      legacyAllowed = true,
    )
    try {
      assertEquals(meta.get("plaintext_size").asLong, file.plaintextSize)
      val crossStart = AtlasFileCrypto.CHUNK_SIZE - 40
      assertArrayEquals(
        expected.copyOfRange(crossStart, crossStart + 200),
        readAt(file, crossStart.toLong(), 200),
      )
      assertArrayEquals(expected.copyOfRange(0, 64), readAt(file, 0, 64))
      val tailStart = expected.size - 333
      assertArrayEquals(expected.copyOfRange(tailStart, expected.size), readAt(file, tailStart.toLong(), 333))
    } finally {
      file.close()
    }
  }

  @Test
  fun seeksDirectlyToThirdChunkWithoutFetchingMiddleChunk() {
    val size = 2 * AtlasFileCrypto.CHUNK_SIZE + 500
    val plain = ByteArray(size) { i -> ((i * 17 + 3) % 251).toByte() }
    val salt = ByteArray(AtlasFileCrypto.SALT_LEN) { (it + 1).toByte() }
    val noncePrefix = ByteArray(AtlasFileCrypto.NONCE_PREFIX_LEN) { (it * 3 + 2).toByte() }
    val passphrase = "seekable-test-passphrase"
    val encryptedOut = ByteArrayOutputStream()
    AtlasFileCrypto.encryptV2Stream(
      source = plain.inputStream(),
      dest = encryptedOut,
      plaintextSize = plain.size.toLong(),
      passphrase = passphrase,
      salt = salt,
      noncePrefix = noncePrefix,
    )
    val encrypted = encryptedOut.toByteArray()
    val requested = Collections.synchronizedList(mutableListOf<Long>())
    val file = SeekableAtlasFile.open(
      fetcher = bytesFetcher(encrypted, requested),
      passphrase = passphrase,
      expectedSaltHex = AtlasFileCrypto.toHex(salt),
    )
    try {
      assertEquals(plain.size.toLong(), file.plaintextSize)
      val thirdStart = 2L * AtlasFileCrypto.CHUNK_SIZE + 10
      val third = readAt(file, thirdStart, 64)
      assertArrayEquals(plain.copyOfRange(thirdStart.toInt(), thirdStart.toInt() + 64), third)
      val chunk1Offset = AtlasFileCrypto.v2ChunkOffset(1)
      val chunk2Offset = AtlasFileCrypto.v2ChunkOffset(2)
      val snapshot = synchronized(requested) { requested.toList() }
      assertTrue("expected a direct range fetch for chunk 2 at $chunk2Offset, got $snapshot", snapshot.contains(chunk2Offset))
      assertTrue("middle chunk should not be fetched for a direct seek, got $snapshot", !snapshot.contains(chunk1Offset))

      val again = readAt(file, thirdStart + 100, 64)
      assertArrayEquals(plain.copyOfRange(thirdStart.toInt() + 100, thirdStart.toInt() + 164), again)
      val chunk2Fetches = synchronized(requested) { requested.count { it == chunk2Offset } }
      assertEquals("chunk 2 should be cached after first fetch", 1, chunk2Fetches)
    } finally {
      file.close()
    }
  }

  @Test
  fun randomAccessReadsPlainFile() {
    val data = ByteArray(2 * AtlasFileCrypto.CHUNK_SIZE + 123) { i -> ((i * 13 + 5) % 251).toByte() }
    val requested = mutableListOf<Long>()
    val file = SeekableAtlasFile.open(
      fetcher = bytesFetcher(data, requested),
      passphrase = null,
      legacyAllowed = false,
      plaintextSizeHint = data.size.toLong(),
    )
    try {
      assertEquals(data.size.toLong(), file.plaintextSize)
      // Seek straight into the second chunk before touching chunk 0 so the read
      // must fetch the requested range rather than relying on prefetch.
      val second = AtlasFileCrypto.CHUNK_SIZE + 50
      assertArrayEquals(data.copyOfRange(second, second + 100), readAt(file, second.toLong(), 100))
      assertTrue(
        "expected direct request for chunk 1 at ${AtlasFileCrypto.CHUNK_SIZE}",
        synchronized(requested) { requested.contains(AtlasFileCrypto.CHUNK_SIZE.toLong()) },
      )
      assertArrayEquals(data.copyOfRange(0, 32), readAt(file, 0, 32))
      val last = data.copyOfRange(data.size - 77, data.size)
      assertArrayEquals(last, readAt(file, (data.size - 77).toLong(), 77))
    } finally {
      file.close()
    }
  }

  @Test
  fun cachedChunkIsReusedForRepeatedReads() {
    val meta = resourceJson("v2_encrypted.json")
    val encrypted = resourceBytes("v2_encrypted.bin")
    val requested = Collections.synchronizedList(mutableListOf<Long>())
    val file = SeekableAtlasFile.open(
      fetcher = bytesFetcher(encrypted, requested),
      passphrase = meta.get("passphrase").asString,
      expectedSaltHex = meta.get("salt").asString,
    )
    try {
      val first = readAt(file, 100, 50)
      val second = readAt(file, 500_000, 50)
      assertEquals(50, first.size)
      assertEquals(50, second.size)
      val chunk0Fetches = synchronized(requested) {
        requested.count { it == AtlasFileCrypto.V2_HEADER_LEN.toLong() }
      }
      assertEquals("chunk 0 should be fetched once and then served from cache", 1, chunk0Fetches)
    } finally {
      file.close()
    }
  }

  @Test
  fun wrongPassphraseFailsBeforePlayback() {
    val encrypted = resourceBytes("v2_encrypted.bin")
    val meta = resourceJson("v2_encrypted.json")
    assertThrows(CorruptEncryptedFileException::class.java) {
      SeekableAtlasFile.open(
        fetcher = bytesFetcher(encrypted),
        passphrase = "wrong-passphrase-for-test",
        expectedSaltHex = meta.get("salt").asString,
      )
    }
  }
}
