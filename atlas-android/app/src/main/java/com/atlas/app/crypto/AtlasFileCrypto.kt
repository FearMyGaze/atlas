package com.atlas.app.crypto

import com.atlas.app.tr

import com.atlas.app.R

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Atlas encrypted file format (v2 only):
 *   "ATLAS2\0\0" || version(2) || flags(0) || reserved(2) || salt(16) ||
 *   nonce_prefix(16) || plaintext_size(8 BE) || chunk_count(4 BE) ||
 *   reserved(8) || [1 MiB chunk ciphertext + 16-byte tag]...
 *
 * Legacy AES-256-CTR + HMAC-SHA256 files are no longer supported.
 */
object AtlasFileCrypto {
  val V2_MAGIC: ByteArray = byteArrayOf('A'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte(), 'A'.code.toByte(), 'S'.code.toByte(), '2'.code.toByte(), 0, 0)
  const val V2_VERSION = 2
  const val V2_HEADER_LEN = 64
  const val CHUNK_SIZE = 1 shl 20 // 1 MiB plaintext chunk
  const val TAG_LEN = 16
  const val SALT_LEN = 16
  const val NONCE_PREFIX_LEN = 16

  private const val V2_SALT_START = 12
  private const val V2_NONCE_PREFIX_START = 28
  private const val V2_PLAINTEXT_SIZE_START = 44
  private const val V2_CHUNK_COUNT_START = 52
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
    require(clean.length % 2 == 0) { tr(R.string.atlas_invalid_hex_length_89e76796) }
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
      val hi = Character.digit(clean[i * 2], 16)
      val lo = Character.digit(clean[i * 2 + 1], 16)
      require(hi >= 0 && lo >= 0) { tr(R.string.atlas_invalid_hex_character_da311a38) }
      out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
  }

  fun parseV2Header(header: ByteArray): V2Header {
    if (header.size < V2_HEADER_LEN) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_encrypted_file_header_is_too_short_a731ecb1))
    }
    if (!isV2Magic(header)) throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_atlas_v2_magic_fd6e1682))
    if ((header[8].toInt() and 0xff) != V2_VERSION) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_unsupported_encryption_version_f629b33e))
    }
    if (header[9].toInt() != 0) throw CorruptEncryptedFileException(tr(R.string.atlas_unsupported_v2_flags_1b324781))
    val salt = header.copyOfRange(V2_SALT_START, V2_SALT_START + SALT_LEN)
    val noncePrefix = header.copyOfRange(V2_NONCE_PREFIX_START, V2_NONCE_PREFIX_START + NONCE_PREFIX_LEN)
    val plaintextSize = ByteBuffer.wrap(header, V2_PLAINTEXT_SIZE_START, 8).long
    val chunkCountU = ByteBuffer.wrap(header, V2_CHUNK_COUNT_START, 4).int.toLong() and 0xffffffffL
    if (plaintextSize < 0) throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_plaintext_size_09b11b2c))
    val expectedChunks = chunkCountForPlaintext(plaintextSize).toLong()
    if (chunkCountU < 1 || chunkCountU != expectedChunks || chunkCountU > Int.MAX_VALUE) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_chunk_count_does_not_match_plaintext_siz_93073722))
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
      throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_chunk_index_0_890b4b42, chunkIndex))
    }
    if (chunkIndex == chunkCount - 1) {
      val prefix = (chunkCount - 1).toLong() * CHUNK_SIZE.toLong()
      if (prefix > plaintextSize) throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_plaintext_size_for_chunk_count_4c95c624))
      val len = plaintextSize - prefix
      if (len > CHUNK_SIZE) throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_final_chunk_size_0237e1aa))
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
    if (plaintextSize < 0) throw AtlasCryptoException(tr(R.string.atlas_invalid_plaintext_size_09b11b2c))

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
        throw AtlasCryptoException(tr(R.string.atlas_source_data_is_larger_than_declared_plai_09455824))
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
          throw CorruptEncryptedFileException(tr(R.string.atlas_chunk_0_unexpected_plaintext_size_8f85fbe6, i))
        }
        dest.write(plain)
        written += plain.size
        onProgress?.invoke(written)
      }
      if (source.read() != -1) {
        throw CorruptEncryptedFileException(tr(R.string.atlas_trailing_encrypted_data_b17b3ec0))
      }
      dest.flush()
    } finally {
      fullKey.fill(0)
      aeadKey.fill(0)
    }
    if (written != header.plaintextSize) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_plaintext_size_mismatch_55b7453a))
    }
    return written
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
      throw CorruptEncryptedFileException(tr(R.string.atlas_chunk_0_unexpected_ciphertext_size_933a25a7, chunkIndex))
    }
    val plain = XChaCha20Poly1305.open(
      aeadKey,
      v2Nonce(header.noncePrefix, chunkIndex),
      sealed,
      v2Aad(headerBytes, chunkIndex),
    )
    if (plain.size != plainLen) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_chunk_0_unexpected_plaintext_size_8f85fbe6, chunkIndex))
    }
    return plain
  }

  internal fun validateSalt(actual: ByteArray, expectedSaltHex: String?) {
    if (expectedSaltHex.isNullOrBlank()) return
    val expected = try {
      fromHex(expectedSaltHex)
    } catch (_: Exception) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_invalid_salt_metadata_f5769882))
    }
    if (!MessageDigest.isEqual(actual, expected)) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_salt_mismatch_file_metadata_does_not_mat_2d9c6d8c))
    }
  }

  /**
   * Inspects a stream and decrypts Atlas v2 encrypted data, or copies it
   * unchanged when it is plaintext. When [expectedSaltHex] is present, a
   * non-v2 stream is rejected because legacy encrypted files are no longer
   * supported; public shares without salt metadata treat non-v2 streams as
   * ordinary unencrypted files.
   */
  fun decryptOrCopyStream(
    source: InputStream,
    dest: OutputStream,
    passphrase: String?,
    expectedSaltHex: String? = null,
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
    if (!expectedSaltHex.isNullOrBlank()) {
      throw CorruptEncryptedFileException(tr(R.string.atlas_unsupported_encrypted_file_format_only_a_ffa49956))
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

  /** Decrypts a byte array that may contain Atlas v2 or plaintext bytes. */
  fun decryptOrCopyBytes(
    data: ByteArray,
    passphrase: String?,
    expectedSaltHex: String? = null,
  ): ByteArray {
    val out = ByteArrayOutputStream()
    decryptOrCopyStream(ByteArrayInputStream(data), out, passphrase, expectedSaltHex)
    return out.toByteArray()
  }

  fun decryptV2Bytes(data: ByteArray, passphrase: String, expectedSaltHex: String? = null): ByteArray {
    val out = ByteArrayOutputStream()
    decryptV2Stream(ByteArrayInputStream(data), out, passphrase, expectedSaltHex)
    return out.toByteArray()
  }

  private fun readFully(input: InputStream, buf: ByteArray) {
    var offset = 0
    while (offset < buf.size) {
      val n = input.read(buf, offset, buf.size - offset)
      if (n < 0) throw CorruptEncryptedFileException(tr(R.string.atlas_unexpected_end_of_encrypted_file_ec9a1af4))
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
