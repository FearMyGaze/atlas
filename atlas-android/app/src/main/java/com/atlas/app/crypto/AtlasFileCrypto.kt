package com.atlas.app.crypto

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Atlas encrypted file formats.
 *
 * v2 (current):
 *   "ATLAS2\0\0" || version(2) || flags(0) || reserved(2) || salt(16) ||
 *   nonce_prefix(16) || plaintext_size(8 BE) || chunk_count(4 BE) ||
 *   reserved(8) || [1 MiB chunk ciphertext + 16-byte tag]...
 *
 * legacy:
 *   salt(16) || counter_start(8 BE) || meta_mac(32) || chunk_count(4 BE) ||
 *   chunk_macs(chunk_count * 32) || AES-256-CTR ciphertext
 */
object AtlasFileCrypto {
  val V2_MAGIC: ByteArray = byteArrayOf('A'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), 'S'.code.toByte(), '2'.code.toByte(), 0, 0)
  const val V2_VERSION = 2
  const val V2_HEADER_LEN = 64
  const val CHUNK_SIZE = 1 shl 20 // 1 MiB plaintext chunk
  const val TAG_LEN = 16
  const val SALT_LEN = 16
  const val NONCE_PREFIX_LEN = 16
  const val LEGACY_CIPHER_CHUNK = 1 shl 20
  const val LEGACY_HEADER_BASE = 60
  const val LEGACY_MAC_LEN = 32

  private const val V2_SALT_START = 12
  private const val V2_NONCE_PREFIX_START = 28
  private const val V2_PLAINTEXT_SIZE_START = 44
  private const val V2_CHUNK_COUNT_START = 52
  private const val MAX_LEGACY_CHUNKS = 1_000_000
  private val random = SecureRandom()

  data class V2Header(
    val salt: ByteArray,
    val noncePrefix: ByteArray,
    val plaintextSize: Long,
    val chunkCount: Int,
    val headerBytes: ByteArray,
  )

  data class V2Info(
    val header: V2Header,
    val encryptedSize: Long,
    val ciphertextOffset: Int = V2_HEADER_LEN,
  )

  fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

  fun randomSalt(): ByteArray = randomBytes(SALT_LEN)

  fun randomNoncePrefix(): ByteArray = randomBytes(NONCE_PREFIX_LEN)

  fun randomHex(bytes: Int): String = toHex(randomBytes(bytes))

  fun isV2Magic(prefix: ByteArray): Boolean {
    if (prefix.size < V2_MAGIC.size) return false
    for (i in V2_MAGIC.indices) if (prefix[i] != V2_MAGIC[i]) return false
    return true
  }

  fun chunkCountForPlaintext(size: Long): Int {
    if (size <= 0) return 1
    return ((size + CHUNK_SIZE - 1) / CHUNK_SIZE).toInt()
  }

  fun encryptedV2Size(plaintextSize: Long): Long {
    val chunks = chunkCountForPlaintext(plaintextSize)
    return V2_HEADER_LEN.toLong() + plaintextSize + chunks.toLong() * TAG_LEN
  }

  fun toHex(bytes: ByteArray): String {
    val chars = CharArray(bytes.size * 2)
    val digits = "0123456789abcdef"
    for (i in bytes.indices) {
      val b = bytes[i].toInt() and 0xff
      chars[i * 2] = digits[b ushr 4]
      chars[i * 2 + 1] = digits[b and 0x0f]
    }
    return String(chars)
  }

  fun fromHex(hex: String): ByteArray {
    val clean = hex.trim()
    require(clean.length % 2 == 0) { "invalid hex length" }
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
      val hi = Character.digit(clean[i * 2], 16)
      val lo = Character.digit(clean[i * 2 + 1], 16)
      require(hi >= 0 && lo >= 0) { "invalid hex character" }
      out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
  }

  fun parseV2Header(header: ByteArray): V2Header {
    if (header.size < V2_HEADER_LEN) {
      throw CorruptEncryptedFileException("Encrypted file header is too short")
    }
    if (!isV2Magic(header)) throw CorruptEncryptedFileException("Invalid Atlas v2 magic")
    if ((header[8].toInt() and 0xff) != V2_VERSION) {
      throw CorruptEncryptedFileException("Unsupported encryption version")
    }
    if (header[9].toInt() != 0) throw CorruptEncryptedFileException("Unsupported v2 flags")
    val salt = header.copyOfRange(V2_SALT_START, V2_SALT_START + SALT_LEN)
    val noncePrefix = header.copyOfRange(V2_NONCE_PREFIX_START, V2_NONCE_PREFIX_START + NONCE_PREFIX_LEN)
    val plaintextSize = ByteBuffer.wrap(header, V2_PLAINTEXT_SIZE_START, 8).long
    val chunkCountU = ByteBuffer.wrap(header, V2_CHUNK_COUNT_START, 4).int.toLong() and 0xffffffffL
    if (plaintextSize < 0) throw CorruptEncryptedFileException("Invalid plaintext size")
    val expectedChunks = chunkCountForPlaintext(plaintextSize).toLong()
    if (chunkCountU < 1 || chunkCountU != expectedChunks || chunkCountU > Int.MAX_VALUE) {
      throw CorruptEncryptedFileException("Chunk count does not match plaintext size")
    }
    return V2Header(salt, noncePrefix, plaintextSize, chunkCountU.toInt(), header.copyOf(V2_HEADER_LEN))
  }

  /**
   * Reads and validates just the v2 header, returning the 64-byte header or null
   * when the stream does not begin with the v2 magic.
   */
  fun readV2HeaderIfPresent(input: InputStream): V2Header? {
    val prefix = ByteArray(V2_MAGIC.size)
    var n = 0
    while (n < prefix.size) {
      val read = input.read(prefix, n, prefix.size - n)
      if (read < 0) break
      n += read
    }
    if (n < V2_MAGIC.size || !isV2Magic(prefix)) return null
    val rest = ByteArray(V2_HEADER_LEN - V2_MAGIC.size)
    readFully(input, rest)
    val header = ByteArray(V2_HEADER_LEN)
    System.arraycopy(prefix, 0, header, 0, prefix.size)
    System.arraycopy(rest, 0, header, prefix.size, rest.size)
    return parseV2Header(header)
  }

  internal fun v2Nonce(prefix: ByteArray, chunkIndex: Int): ByteArray {
    val nonce = ByteArray(24)
    System.arraycopy(prefix, 0, nonce, 0, 16)
    ByteBuffer.wrap(nonce, 16, 8).putLong(chunkIndex.toLong())
    return nonce
  }

  internal fun v2Aad(header: ByteArray, chunkIndex: Int): ByteArray {
    val aad = ByteArray(V2_HEADER_LEN + 8)
    System.arraycopy(header, 0, aad, 0, V2_HEADER_LEN)
    ByteBuffer.wrap(aad, V2_HEADER_LEN, 8).putLong(chunkIndex.toLong())
    return aad
  }

  internal fun chunkPlainLen(plaintextSize: Long, chunkCount: Int, chunkIndex: Int): Int {
    if (chunkCount <= 0 || chunkIndex !in 0 until chunkCount) {
      throw CorruptEncryptedFileException("Invalid chunk index $chunkIndex")
    }
    if (chunkIndex == chunkCount - 1) {
      val prefix = (chunkCount - 1).toLong() * CHUNK_SIZE.toLong()
      if (prefix > plaintextSize) throw CorruptEncryptedFileException("Invalid plaintext size for chunk count")
      val len = plaintextSize - prefix
      if (len > CHUNK_SIZE) throw CorruptEncryptedFileException("Invalid final chunk size")
      return len.toInt()
    }
    return CHUNK_SIZE
  }

  /**
   * Encrypts [plaintextSize] bytes from [source] using Atlas v2 AEAD and writes
   * the complete encrypted file to [dest]. The source must contain exactly
   * [plaintextSize] bytes.
   */
  fun encryptV2Stream(
    source: InputStream,
    dest: OutputStream,
    plaintextSize: Long,
    passphrase: String,
    salt: ByteArray = randomSalt(),
    noncePrefix: ByteArray = randomNoncePrefix(),
  ): V2Header {
    require(salt.size == SALT_LEN) { "salt must be $SALT_LEN bytes" }
    require(noncePrefix.size == NONCE_PREFIX_LEN) { "nonce prefix must be $NONCE_PREFIX_LEN bytes" }
    if (plaintextSize < 0) throw AtlasCryptoException("Invalid plaintext size")

    val chunkCount = chunkCountForPlaintext(plaintextSize)
    val header = ByteArray(V2_HEADER_LEN)
    System.arraycopy(V2_MAGIC, 0, header, 0, V2_MAGIC.size)
    header[8] = V2_VERSION.toByte()
    header[9] = 0
    System.arraycopy(salt, 0, header, V2_SALT_START, SALT_LEN)
    System.arraycopy(noncePrefix, 0, header, V2_NONCE_PREFIX_START, NONCE_PREFIX_LEN)
    ByteBuffer.wrap(header, V2_PLAINTEXT_SIZE_START, 8).putLong(plaintextSize)
    ByteBuffer.wrap(header, V2_CHUNK_COUNT_START, 4).putInt(chunkCount)
    // bytes 56..63 remain reserved zero
    dest.write(header)

    val fullKey = Argon2.deriveKey(passphrase, salt)
    val aeadKey = fullKey.copyOfRange(0, 32)
    try {
      for (i in 0 until chunkCount) {
        val len = chunkPlainLen(plaintextSize, chunkCount, i)
        val plain = ByteArray(len)
        readFully(source, plain)
        val sealed = XChaCha20Poly1305.seal(
          aeadKey,
          v2Nonce(noncePrefix, i),
          plain,
          v2Aad(header, i),
        )
        dest.write(sealed)
      }
      if (source.read() != -1) {
        throw AtlasCryptoException("Source data is larger than declared plaintext size")
      }
      dest.flush()
    } finally {
      fullKey.fill(0)
      aeadKey.fill(0)
    }
    return V2Header(salt, noncePrefix, plaintextSize, chunkCount, header)
  }

  /**
   * Streams a complete v2 encrypted file from [source] and writes plaintext to
   * [dest]. Memory usage is bounded to one 1 MiB chunk plus its tag.
   */
  fun decryptV2Stream(
    source: InputStream,
    dest: OutputStream,
    passphrase: String,
    expectedSaltHex: String? = null,
    onProgress: ((Long) -> Unit)? = null,
  ): Long {
    val headerBytes = ByteArray(V2_HEADER_LEN)
    readFully(source, headerBytes)
    val header = parseV2Header(headerBytes)
    validateSalt(header.salt, expectedSaltHex)

    val fullKey = Argon2.deriveKey(passphrase, header.salt)
    val aeadKey = fullKey.copyOfRange(0, 32)
    var written = 0L
    try {
      for (i in 0 until header.chunkCount) {
        val plainLen = chunkPlainLen(header.plaintextSize, header.chunkCount, i)
        val sealed = ByteArray(plainLen + TAG_LEN)
        readFully(source, sealed)
        val plain = XChaCha20Poly1305.open(
          aeadKey,
          v2Nonce(header.noncePrefix, i),
          sealed,
          v2Aad(headerBytes, i),
        )
        if (plain.size != plainLen) {
          throw CorruptEncryptedFileException("Chunk $i: unexpected plaintext size")
        }
        dest.write(plain)
        written += plain.size
        onProgress?.invoke(written)
      }
      if (source.read() != -1) {
        throw CorruptEncryptedFileException("Trailing encrypted data")
      }
      dest.flush()
    } finally {
      fullKey.fill(0)
      aeadKey.fill(0)
    }
    if (written != header.plaintextSize) {
      throw CorruptEncryptedFileException("Plaintext size mismatch")
    }
    return written
  }

  /**
   * Decrypts a complete legacy AES-256-CTR + HMAC-SHA256 stream. The ciphertext
   * header carries the chunk count and per-chunk MACs. Each chunk is verified
   * before decryption; the meta MAC is verified before returning successfully.
   */
  fun decryptLegacyStream(
    source: InputStream,
    dest: OutputStream,
    passphrase: String,
    expectedSaltHex: String? = null,
    onProgress: ((Long) -> Unit)? = null,
  ): Long {
    val base = ByteArray(LEGACY_HEADER_BASE)
    readFully(source, base)
    val salt = base.copyOfRange(0, 16)
    validateSalt(salt, expectedSaltHex)
    val counterStart = ByteBuffer.wrap(base, 16, 8).long
    val metaMac = base.copyOfRange(24, 56)
    val chunkCountU = ByteBuffer.wrap(base, 56, 4).int.toLong() and 0xffffffffL
    if (chunkCountU < 1 || chunkCountU > MAX_LEGACY_CHUNKS) {
      throw CorruptEncryptedFileException("Invalid legacy chunk count")
    }
    val chunkCount = chunkCountU.toInt()
    val chunkMacs = Array(chunkCount) { ByteArray(LEGACY_MAC_LEN) }
    for (i in 0 until chunkCount) readFully(source, chunkMacs[i])

    val fullKey = Argon2.deriveKey(passphrase, salt)
    val ctKey = fullKey.copyOfRange(0, 32)
    val hmacKey = fullKey.copyOfRange(32, 64)
    var total = 0L
    try {
      for (i in 0 until chunkCount) {
        val maxLen = LEGACY_CIPHER_CHUNK
        val chunkBuf = ByteArray(maxLen)
        val n = if (i < chunkCount - 1) {
          readFully(source, chunkBuf)
          maxLen
        } else {
          val read = readUpTo(source, chunkBuf)
          if (source.read() != -1) throw CorruptEncryptedFileException("Trailing legacy ciphertext data")
          read
        }
        if (i < chunkCount - 1 && n != maxLen) {
          throw CorruptEncryptedFileException("Chunk $i: truncated legacy ciphertext")
        }
        val chunkCt = if (n == maxLen) chunkBuf else chunkBuf.copyOf(n)
        verifyChunkMac(hmacKey, i, chunkCt, chunkMacs[i])
        val plain = decryptLegacyChunk(chunkCt, ctKey, counterStart, i)
        dest.write(plain)
        total += plain.size
        onProgress?.invoke(total)
      }
      verifyMetaMac(hmacKey, chunkMacs, metaMac)
      dest.flush()
    } finally {
      fullKey.fill(0)
      ctKey.fill(0)
      hmacKey.fill(0)
    }
    return total
  }

  internal fun v2ChunkOffset(chunkIndex: Int): Long =
    V2_HEADER_LEN.toLong() + chunkIndex.toLong() * (CHUNK_SIZE.toLong() + TAG_LEN.toLong())

  internal fun v2SealedLength(header: V2Header, chunkIndex: Int): Int =
    chunkPlainLen(header.plaintextSize, header.chunkCount, chunkIndex) + TAG_LEN

  internal fun deriveV2AeadKey(passphrase: String, salt: ByteArray): ByteArray {
    val fullKey = Argon2.deriveKey(passphrase, salt)
    val aeadKey = fullKey.copyOfRange(0, 32)
    fullKey.fill(0)
    return aeadKey
  }

  internal fun decryptV2Chunk(
    header: V2Header,
    headerBytes: ByteArray,
    aeadKey: ByteArray,
    chunkIndex: Int,
    sealed: ByteArray,
  ): ByteArray {
    val plainLen = chunkPlainLen(header.plaintextSize, header.chunkCount, chunkIndex)
    if (sealed.size != plainLen + TAG_LEN) {
      throw CorruptEncryptedFileException("Chunk $chunkIndex: unexpected ciphertext size")
    }
    val plain = XChaCha20Poly1305.open(
      aeadKey,
      v2Nonce(header.noncePrefix, chunkIndex),
      sealed,
      v2Aad(headerBytes, chunkIndex),
    )
    if (plain.size != plainLen) {
      throw CorruptEncryptedFileException("Chunk $chunkIndex: unexpected plaintext size")
    }
    return plain
  }

  internal fun verifyLegacyChunkMac(
    hmacKey: ByteArray,
    chunkIndex: Int,
    ciphertext: ByteArray,
    expected: ByteArray,
  ) {
    verifyChunkMac(hmacKey, chunkIndex, ciphertext, expected)
  }

  internal fun validateSalt(actual: ByteArray, expectedSaltHex: String?) {
    if (expectedSaltHex.isNullOrBlank()) return
    val expected = try {
      fromHex(expectedSaltHex)
    } catch (_: Exception) {
      throw CorruptEncryptedFileException("Invalid salt metadata")
    }
    if (!MessageDigest.isEqual(actual, expected)) {
      throw CorruptEncryptedFileException("Salt mismatch: file metadata does not match encrypted header")
    }
  }

  private fun computeChunkMac(hmacKey: ByteArray, index: Int, ciphertext: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
    // Legacy chunk index is a 4-byte little-endian integer.
    mac.update(
      byteArrayOf(
        (index and 0xff).toByte(),
        ((index ushr 8) and 0xff).toByte(),
        ((index ushr 16) and 0xff).toByte(),
        ((index ushr 24) and 0xff).toByte(),
      ),
    )
    mac.update(ciphertext)
    return mac.doFinal()
  }

  private fun verifyChunkMac(hmacKey: ByteArray, index: Int, ciphertext: ByteArray, expected: ByteArray) {
    val actual = computeChunkMac(hmacKey, index, ciphertext)
    if (!MessageDigest.isEqual(actual, expected)) {
      throw CorruptEncryptedFileException("Chunk $index: integrity check failed")
    }
  }

  private fun verifyMetaMac(hmacKey: ByteArray, chunkMacs: Array<ByteArray>, expected: ByteArray) {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(hmacKey, "HmacSHA256"))
    mac.update("meta".toByteArray(Charsets.US_ASCII))
    for (cm in chunkMacs) mac.update(cm)
    val actual = mac.doFinal()
    if (!MessageDigest.isEqual(actual, expected)) {
      throw CorruptEncryptedFileException("Meta MAC: integrity check failed")
    }
  }

  internal fun decryptLegacyChunk(ciphertext: ByteArray, ctKey: ByteArray, counterStart: Long, chunkIndex: Int): ByteArray {
    if (ciphertext.isEmpty()) return ByteArray(0)
    val blockOffset = chunkIndex.toLong() * (LEGACY_CIPHER_CHUNK / 16).toLong()
    val blockStart = counterStart + blockOffset
    val iv = ByteArray(16)
    ByteBuffer.wrap(iv, 8, 8).putLong(blockStart)
    val cipher = Cipher.getInstance("AES/CTR/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(ctKey, "AES"), IvParameterSpec(iv))
    return cipher.doFinal(ciphertext)
  }

  /**
   * Inspects a stream and decrypts v2 or legacy encrypted data, or copies it
   * unchanged when it is not encrypted. When [legacyAllowed] is false, a
   * non-v2 stream is treated as plaintext (used for public share streams where
   * the server does not expose a salt metadata record).
   */
  fun decryptOrCopyStream(
    source: InputStream,
    dest: OutputStream,
    passphrase: String?,
    expectedSaltHex: String? = null,
    legacyAllowed: Boolean = !expectedSaltHex.isNullOrBlank(),
    onProgress: ((Long) -> Unit)? = null,
  ): Long {
    val buffered = BufferedInputStream(source, 64 * 1024)
    buffered.mark(16)
    val prefix = ByteArray(8)
    var n = 0
    while (n < prefix.size) {
      val r = buffered.read(prefix, n, prefix.size - n)
      if (r < 0) break
      n += r
    }
    buffered.reset()
    if (isV2Magic(prefix)) {
      val pass = requirePassphrase(passphrase)
      return decryptV2Stream(buffered, dest, pass, expectedSaltHex, onProgress)
    }
    if (legacyAllowed) {
      val pass = requirePassphrase(passphrase)
      return decryptLegacyStream(buffered, dest, pass, expectedSaltHex, onProgress)
    }
    return copyPlain(buffered, dest, onProgress)
  }

  private fun requirePassphrase(passphrase: String?): String {
    if (passphrase.isNullOrEmpty()) throw PassphraseRequiredException()
    return passphrase
  }

  private fun copyPlain(source: InputStream, dest: OutputStream, onProgress: ((Long) -> Unit)?): Long {
    val buf = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
      val n = source.read(buf)
      if (n < 0) break
      if (n > 0) {
        dest.write(buf, 0, n)
        total += n
        onProgress?.invoke(total)
      }
    }
    dest.flush()
    return total
  }

  /** Decrypts a byte array that may contain v2, legacy, or plaintext bytes. */
  fun decryptOrCopyBytes(
    data: ByteArray,
    passphrase: String?,
    expectedSaltHex: String? = null,
    legacyAllowed: Boolean = !expectedSaltHex.isNullOrBlank(),
  ): ByteArray {
    val out = ByteArrayOutputStream()
    decryptOrCopyStream(ByteArrayInputStream(data), out, passphrase, expectedSaltHex, legacyAllowed)
    return out.toByteArray()
  }

  fun decryptV2Bytes(data: ByteArray, passphrase: String, expectedSaltHex: String? = null): ByteArray {
    val out = ByteArrayOutputStream()
    decryptV2Stream(ByteArrayInputStream(data), out, passphrase, expectedSaltHex)
    return out.toByteArray()
  }

  fun decryptLegacyBytes(data: ByteArray, passphrase: String, expectedSaltHex: String? = null): ByteArray {
    val out = ByteArrayOutputStream()
    decryptLegacyStream(ByteArrayInputStream(data), out, passphrase, expectedSaltHex)
    return out.toByteArray()
  }

  private fun readFully(input: InputStream, buf: ByteArray) {
    var offset = 0
    while (offset < buf.size) {
      val n = input.read(buf, offset, buf.size - offset)
      if (n < 0) throw CorruptEncryptedFileException("Unexpected end of encrypted file")
      offset += n
    }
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
}
