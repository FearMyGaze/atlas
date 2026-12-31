package com.atlas.app.crypto

import com.atlas.app.tr

import com.atlas.app.R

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
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as ByteRangeData

        if (totalSize != other.totalSize) return false
        if (!bytes.contentEquals(other.bytes)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = totalSize.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

/** Fetches an inclusive byte range from a remote file. */
fun interface ByteRangeFetcher {
  fun fetch(start: Long, endInclusive: Long): ByteRangeData
}

/**
 * Random-access view of an Atlas v2 encrypted or plaintext file stored on the
 * server. Legacy encrypted files are no longer supported.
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
    if (closed) throw IOException(tr(R.string.atlas_playback_source_is_closed_d0ab0742))
    if (position < 0 || offset < 0 || size < 0 || offset > buffer.size - size) {
      throw IndexOutOfBoundsException(tr(R.string.atlas_invalid_read_position_0_offset_1_size_2_17a4e1d8, position, offset, size))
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
      throw CorruptEncryptedFileException(tr(R.string.atlas_chunk_0_is_out_of_range_c685d090, index))
    }
    var waitFor: CompletableFuture<ByteArray>? = null
    var mine: CompletableFuture<ByteArray>? = null
    synchronized(cacheLock) {
      if (closed) throw IOException(tr(R.string.atlas_playback_source_is_closed_d0ab0742))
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
      throw IOException(tr(R.string.atlas_interrupted_while_decrypting_media_5a1be634), e)
    } catch (e: ExecutionException) {
      val cause = e.cause ?: e
      when (cause) {
        is RuntimeException -> throw cause
        is Error -> throw cause
        is Exception -> throw cause
        else -> throw IOException(tr(R.string.atlas_could_not_decrypt_media_e7488930), cause)
      }
    }
  }

  private fun fetchAndDecryptChunk(index: Int): ByteArray {
    if (closed) throw IOException(tr(R.string.atlas_playback_source_is_closed_d0ab0742))
    val plain = when (val l = layout) {
      is Layout.Plain -> {
        val start = index.toLong() * chunkSize.toLong()
        val end = min(plaintextSize - 1L, start + chunkSize.toLong() - 1L)
        val wanted = (end - start + 1L).toInt()
        val fetched = fetcher.fetch(start, end)
        if (closed) throw IOException(tr(R.string.atlas_playback_source_is_closed_d0ab0742))
        if (fetched.bytes.size < wanted) {
          throw CorruptEncryptedFileException(tr(R.string.atlas_truncated_read_at_chunk_0_1c50de83, index))
        }
        if (fetched.bytes.size == wanted) fetched.bytes else fetched.bytes.copyOf(wanted)
      }

      is Layout.V2 -> {
        val start = AtlasFileCrypto.v2ChunkOffset(index)
        val length = AtlasFileCrypto.v2SealedLength(l.header, index)
        val fetched = fetcher.fetch(start, start + length.toLong() - 1L)
        if (closed) throw IOException(tr(R.string.atlas_playback_source_is_closed_d0ab0742))
        if (fetched.bytes.size != length) {
          throw CorruptEncryptedFileException(tr(R.string.atlas_truncated_encrypted_chunk_0_caa7bd3f, index))
        }
        AtlasFileCrypto.decryptV2Chunk(l.header, l.headerBytes, l.aeadKey, index, fetched.bytes)
      }
    }
    if (closed) throw IOException(tr(R.string.atlas_playback_source_is_closed_d0ab0742))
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
    }
  }

  companion object {
    private const val MAX_CACHED_CHUNKS = 8
    private const val PREFETCH_AHEAD = 3

    /**
     * Probes the remote file header, validates/derives keys, and returns a
     * seekable reader. Chunk 0 is decrypted eagerly so a wrong passphrase fails
     * before playback starts.
     */
    fun open(
      fetcher: ByteRangeFetcher,
      passphrase: String?,
      expectedSaltHex: String? = null,
      plaintextSizeHint: Long? = null,
    ): SeekableAtlasFile {
      val probeEnd = (AtlasFileCrypto.V2_HEADER_LEN - 1).toLong()
      val probe = fetcher.fetch(0, probeEnd)
      var bytes = probe.bytes
      if (bytes.isEmpty()) throw CorruptEncryptedFileException(tr(R.string.atlas_file_is_empty_cfacae74))
      val totalSize = probe.totalSize?.takeIf { it > 0L }

      if (bytes.size >= AtlasFileCrypto.V2_MAGIC.size &&
        AtlasFileCrypto.isV2Magic(bytes.copyOfRange(0, AtlasFileCrypto.V2_MAGIC.size))
      ) {
        if (bytes.size < AtlasFileCrypto.V2_HEADER_LEN) {
          bytes = fetcher.fetch(0, probeEnd).bytes
        }
        if (bytes.size < AtlasFileCrypto.V2_HEADER_LEN) {
          throw CorruptEncryptedFileException(tr(R.string.atlas_encrypted_file_header_is_too_short_a731ecb1))
        }
        val headerBytes = bytes.copyOfRange(0, AtlasFileCrypto.V2_HEADER_LEN)
        val header = AtlasFileCrypto.parseV2Header(headerBytes)
        AtlasFileCrypto.validateSalt(header.salt, expectedSaltHex)
        val pass = passphrase?.takeIf { it.isNotEmpty() } ?: throw PassphraseRequiredException()
        val expectedEncryptedSize = AtlasFileCrypto.encryptedV2Size(header.plaintextSize)
        if (totalSize != null && totalSize != expectedEncryptedSize) {
          throw CorruptEncryptedFileException(tr(R.string.atlas_encrypted_file_size_mismatch_fc9f11a8))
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

      if (!expectedSaltHex.isNullOrBlank()) {
        throw CorruptEncryptedFileException(tr(R.string.atlas_unsupported_encrypted_file_format_only_a_ffa49956))
      }

      val fileSize = totalSize
        ?: plaintextSizeHint?.takeIf { it > 0L }
        ?: throw CorruptEncryptedFileException(tr(R.string.atlas_could_not_determine_file_size_2d961246))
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
