package com.atlas.app.crypto

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.LinkedHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.min

/** A byte range fetched from the remote encrypted file. */
data class ByteRangeData(
  val bytes: ByteArray,
  val totalSize: Long?,
)

/** Fetches an inclusive byte range from a remote file. */
fun interface ByteRangeFetcher {
  fun fetch(start: Long, endInclusive: Long): ByteRangeData
}

/**
 * Random-access view of an Atlas encrypted (v2 or legacy) or plaintext file
 * stored on the server.
 *
 * Only the requested 1 MiB chunk (plus its authentication tag) is downloaded
 * and decrypted. Plaintext chunks are kept in a small LRU cache and the next
 * few chunks are prefetched in the background so sequential playback stays
 * smooth while seeks jump directly to the target chunk.
 */
class SeekableAtlasFile private constructor(
  private val fetcher: ByteRangeFetcher,
  private val layout: Layout,
  val plaintextSize: Long,
) : Closeable {
  private sealed interface Layout {
    data class Plain(val totalSize: Long) : Layout

    data class V2(
      val header: AtlasFileCrypto.V2Header,
      val headerBytes: ByteArray,
      val aeadKey: ByteArray,
    ) : Layout

    data class Legacy(
      val counterStart: Long,
      val chunkCount: Int,
      val ctKey: ByteArray,
      val hmacKey: ByteArray,
      val ciphertextOffset: Long,
      val totalEncryptedSize: Long,
    ) : Layout
  }

  private val chunkSize: Int = AtlasFileCrypto.CHUNK_SIZE
  private val plaintextChunkCount: Int =
    if (plaintextSize <= 0L) 0 else ((plaintextSize + chunkSize - 1L) / chunkSize.toLong()).toInt()

  private val cacheLock = Any()
  private val chunkCache = object : LinkedHashMap<Int, ByteArray>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?): Boolean =
      size > MAX_CACHED_CHUNKS
  }
  private val inFlight = HashMap<Int, CompletableFuture<ByteArray>>()
  private val lastReadChunk = AtomicInteger(-1)
  private val prefetchExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "atlas-media-prefetch").apply { isDaemon = true }
  }

  @Volatile
  private var closed = false

  fun read(
    position: Long,
    buffer: ByteArray,
    offset: Int,
    size: Int,
    prefetch: Boolean = true,
  ): Int {
    if (closed) throw IOException("Playback source is closed")
    if (position < 0 || offset < 0 || size < 0 || offset > buffer.size - size) {
      throw IndexOutOfBoundsException("Invalid read position=$position offset=$offset size=$size")
    }
    if (size == 0) return 0
    if (position >= plaintextSize) return -1
    val want = min(size.toLong(), plaintextSize - position).toInt()
    var copied = 0
    while (copied < want) {
      val absolute = position + copied
      val chunkIndex = (absolute / chunkSize.toLong()).toInt()
      val within = (absolute % chunkSize.toLong()).toInt()
      val chunk = loadChunk(chunkIndex)
      if (within >= chunk.size) {
        if (copied == 0) return -1
        break
      }
      val n = min(want - copied, chunk.size - within)
      System.arraycopy(chunk, within, buffer, offset + copied, n)
      copied += n
      val previous = lastReadChunk.getAndSet(chunkIndex)
      if (prefetch && previous != chunkIndex) schedulePrefetch(chunkIndex)
    }
    return if (copied > 0) copied else -1
  }

  private fun loadChunk(index: Int): ByteArray {
    if (index !in 0 until plaintextChunkCount) {
      throw CorruptEncryptedFileException("Chunk $index is out of range")
    }
    var waitFor: CompletableFuture<ByteArray>? = null
    var mine: CompletableFuture<ByteArray>? = null
    synchronized(cacheLock) {
      if (closed) throw IOException("Playback source is closed")
      chunkCache[index]?.let { return it }
      val existing = inFlight[index]
      if (existing != null) {
        waitFor = existing
      } else {
        val future = CompletableFuture<ByteArray>()
        inFlight[index] = future
        mine = future
      }
    }
    waitFor?.let { future -> return awaitFuture(future) }
    val future = mine!!
    try {
      val plain = fetchAndDecryptChunk(index)
      synchronized(cacheLock) {
        if (!closed) chunkCache[index] = plain
        if (inFlight[index] === future) inFlight.remove(index)
      }
      future.complete(plain)
      return plain
    } catch (e: Throwable) {
      synchronized(cacheLock) {
        if (inFlight[index] === future) inFlight.remove(index)
      }
      future.completeExceptionally(e)
      throw e
    }
  }

  private fun awaitFuture(future: CompletableFuture<ByteArray>): ByteArray {
    return try {
      future.get()
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
      throw IOException("Interrupted while decrypting media", e)
    } catch (e: ExecutionException) {
      val cause = e.cause ?: e
      when (cause) {
        is RuntimeException -> throw cause
        is Error -> throw cause
        is Exception -> throw cause
        else -> throw IOException("Could not decrypt media", cause)
      }
    }
  }

  private fun fetchAndDecryptChunk(index: Int): ByteArray {
    if (closed) throw IOException("Playback source is closed")
    val plain = when (val l = layout) {
      is Layout.Plain -> {
        val start = index.toLong() * chunkSize.toLong()
        val end = min(plaintextSize - 1L, start + chunkSize.toLong() - 1L)
        val wanted = (end - start + 1L).toInt()
        val fetched = fetcher.fetch(start, end)
        if (closed) throw IOException("Playback source is closed")
        if (fetched.bytes.size < wanted) {
          throw CorruptEncryptedFileException("Truncated read at chunk $index")
        }
        if (fetched.bytes.size == wanted) fetched.bytes else fetched.bytes.copyOf(wanted)
      }

      is Layout.V2 -> {
        val start = AtlasFileCrypto.v2ChunkOffset(index)
        val length = AtlasFileCrypto.v2SealedLength(l.header, index)
        val fetched = fetcher.fetch(start, start + length.toLong() - 1L)
        if (closed) throw IOException("Playback source is closed")
        if (fetched.bytes.size != length) {
          throw CorruptEncryptedFileException("Truncated encrypted chunk $index")
        }
        AtlasFileCrypto.decryptV2Chunk(l.header, l.headerBytes, l.aeadKey, index, fetched.bytes)
      }

      is Layout.Legacy -> {
        val ciphertextTotal = l.totalEncryptedSize - l.ciphertextOffset
        val chunkStart = index.toLong() * AtlasFileCrypto.LEGACY_CIPHER_CHUNK.toLong()
        val remaining = ciphertextTotal - chunkStart
        if (remaining <= 0L) return ByteArray(0)
        val chunkLength = min(AtlasFileCrypto.LEGACY_CIPHER_CHUNK.toLong(), remaining).toInt()
        val macStart =
          AtlasFileCrypto.LEGACY_HEADER_BASE.toLong() +
            index.toLong() * AtlasFileCrypto.LEGACY_MAC_LEN.toLong()
        val mac = fetcher.fetch(macStart, macStart + AtlasFileCrypto.LEGACY_MAC_LEN.toLong() - 1L)
        if (closed) throw IOException("Playback source is closed")
        if (mac.bytes.size != AtlasFileCrypto.LEGACY_MAC_LEN) {
          throw CorruptEncryptedFileException("Truncated chunk MAC for chunk $index")
        }
        val ctStart = l.ciphertextOffset + chunkStart
        val ciphertext = fetcher.fetch(ctStart, ctStart + chunkLength.toLong() - 1L)
        if (closed) throw IOException("Playback source is closed")
        if (ciphertext.bytes.size != chunkLength) {
          throw CorruptEncryptedFileException("Truncated encrypted chunk $index")
        }
        AtlasFileCrypto.verifyLegacyChunkMac(l.hmacKey, index, ciphertext.bytes, mac.bytes)
        AtlasFileCrypto.decryptLegacyChunk(ciphertext.bytes, l.ctKey, l.counterStart, index)
      }
    }
    if (closed) throw IOException("Playback source is closed")
    return plain
  }

  private fun schedulePrefetch(fromIndex: Int) {
    if (closed) return
    val first = fromIndex + 1
    val last = min(plaintextChunkCount - 1, fromIndex + PREFETCH_AHEAD)
    if (first > last) return
    try {
      prefetchExecutor.execute {
        for (index in first..last) {
          if (closed) return@execute
          val readChunk = lastReadChunk.get()
          if (readChunk < 0 || abs(readChunk - index) > PREFETCH_AHEAD + 2) return@execute
          val alreadyReady = synchronized(cacheLock) {
            chunkCache.containsKey(index) || inFlight.containsKey(index)
          }
          if (alreadyReady) continue
          try {
            loadChunk(index)
          } catch (_: Throwable) {
            if (closed) return@execute
          }
        }
      }
    } catch (_: java.util.concurrent.RejectedExecutionException) {
    }
  }

  override fun close() {
    if (closed) return
    closed = true
    prefetchExecutor.shutdownNow()
    try {
      prefetchExecutor.awaitTermination(200, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
    }
    synchronized(cacheLock) {
      chunkCache.clear()
      inFlight.clear()
    }
    when (val l = layout) {
      is Layout.Plain -> Unit
      is Layout.V2 -> l.aeadKey.fill(0)
      is Layout.Legacy -> {
        l.ctKey.fill(0)
        l.hmacKey.fill(0)
      }
    }
  }

  companion object {
    private const val MAX_CACHED_CHUNKS = 8
    private const val PREFETCH_AHEAD = 3
    private const val MAX_LEGACY_CHUNKS = 1_000_000

    /**
     * Probes the remote file header, validates/derives keys, and returns a
     * seekable reader. Chunk 0 is decrypted eagerly so a wrong passphrase fails
     * before playback starts.
     */
    fun open(
      fetcher: ByteRangeFetcher,
      passphrase: String?,
      expectedSaltHex: String? = null,
      legacyAllowed: Boolean = false,
      plaintextSizeHint: Long? = null,
    ): SeekableAtlasFile {
      val probeEnd = (AtlasFileCrypto.V2_HEADER_LEN - 1).toLong()
      val probe = fetcher.fetch(0, probeEnd)
      var bytes = probe.bytes
      if (bytes.isEmpty()) throw CorruptEncryptedFileException("File is empty")
      val totalSize = probe.totalSize?.takeIf { it > 0L }

      if (bytes.size >= AtlasFileCrypto.V2_MAGIC.size &&
        AtlasFileCrypto.isV2Magic(bytes.copyOfRange(0, AtlasFileCrypto.V2_MAGIC.size))
      ) {
        if (bytes.size < AtlasFileCrypto.V2_HEADER_LEN) {
          bytes = fetcher.fetch(0, probeEnd).bytes
        }
        if (bytes.size < AtlasFileCrypto.V2_HEADER_LEN) {
          throw CorruptEncryptedFileException("Encrypted file header is too short")
        }
        val headerBytes = bytes.copyOfRange(0, AtlasFileCrypto.V2_HEADER_LEN)
        val header = AtlasFileCrypto.parseV2Header(headerBytes)
        AtlasFileCrypto.validateSalt(header.salt, expectedSaltHex)
        val pass = passphrase?.takeIf { it.isNotEmpty() } ?: throw PassphraseRequiredException()
        val expectedEncryptedSize = AtlasFileCrypto.encryptedV2Size(header.plaintextSize)
        if (totalSize != null && totalSize != expectedEncryptedSize) {
          throw CorruptEncryptedFileException("Encrypted file size mismatch")
        }
        val key = AtlasFileCrypto.deriveV2AeadKey(pass, header.salt)
        val layout = Layout.V2(header, headerBytes, key)
        val file = SeekableAtlasFile(fetcher, layout, header.plaintextSize)
        try {
          if (file.plaintextSize > 0L) file.loadChunk(0)
        } catch (e: Throwable) {
          file.close()
          throw e
        }
        return file
      }

      if (legacyAllowed) {
        if (bytes.size < AtlasFileCrypto.LEGACY_HEADER_BASE) {
          bytes = fetcher.fetch(0, (AtlasFileCrypto.LEGACY_HEADER_BASE - 1).toLong()).bytes
        }
        if (bytes.size < AtlasFileCrypto.LEGACY_HEADER_BASE) {
          throw CorruptEncryptedFileException("Legacy encrypted header is too short")
        }
        val base = bytes.copyOfRange(0, AtlasFileCrypto.LEGACY_HEADER_BASE)
        val salt = base.copyOfRange(0, AtlasFileCrypto.SALT_LEN)
        AtlasFileCrypto.validateSalt(salt, expectedSaltHex)
        val counterStart = ByteBuffer.wrap(base, 16, 8).long
        val chunkCountU = ByteBuffer.wrap(base, 56, 4).int.toLong() and 0xffffffffL
        if (chunkCountU < 1L || chunkCountU > MAX_LEGACY_CHUNKS.toLong()) {
          throw CorruptEncryptedFileException("Invalid legacy chunk count")
        }
        val chunkCount = chunkCountU.toInt()
        val ciphertextOffset =
          AtlasFileCrypto.LEGACY_HEADER_BASE.toLong() +
            chunkCount.toLong() * AtlasFileCrypto.LEGACY_MAC_LEN.toLong()
        val encryptedTotal = totalSize
          ?: throw CorruptEncryptedFileException("Could not determine encrypted file size")
        if (encryptedTotal < ciphertextOffset) {
          throw CorruptEncryptedFileException("Invalid legacy encrypted size")
        }
        val plainSize = encryptedTotal - ciphertextOffset
        val expectedChunks = if (plainSize <= 0L) 0 else ((plainSize + AtlasFileCrypto.LEGACY_CIPHER_CHUNK - 1L) / AtlasFileCrypto.LEGACY_CIPHER_CHUNK.toLong()).toInt()
        if (chunkCount < expectedChunks || chunkCount > expectedChunks + 1) {
          throw CorruptEncryptedFileException("Legacy chunk count does not match file size")
        }
        val pass = passphrase?.takeIf { it.isNotEmpty() } ?: throw PassphraseRequiredException()
        val fullKey = Argon2.deriveKey(pass, salt)
        val ctKey = fullKey.copyOfRange(0, 32)
        val hmacKey = fullKey.copyOfRange(32, 64)
        fullKey.fill(0)
        val layout = Layout.Legacy(
          counterStart = counterStart,
          chunkCount = chunkCount,
          ctKey = ctKey,
          hmacKey = hmacKey,
          ciphertextOffset = ciphertextOffset,
          totalEncryptedSize = encryptedTotal,
        )
        val file = SeekableAtlasFile(fetcher, layout, plainSize)
        try {
          if (file.plaintextSize > 0L) file.loadChunk(0)
        } catch (e: Throwable) {
          file.close()
          throw e
        }
        return file
      }

      val fileSize = totalSize
        ?: plaintextSizeHint?.takeIf { it > 0L }
        ?: throw CorruptEncryptedFileException("Could not determine file size")
      val file = SeekableAtlasFile(fetcher, Layout.Plain(fileSize), fileSize)
      try {
        if (file.plaintextSize > 0L) file.loadChunk(0)
      } catch (e: Throwable) {
        file.close()
        throw e
      }
      return file
    }
  }
}
