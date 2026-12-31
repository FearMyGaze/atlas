package com.atlas.app.data

import com.atlas.app.tr

import com.atlas.app.R

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.atlas.app.crypto.SeekableAtlasFile
import java.io.IOException

/**
 * Media3 DataSource backed by [SeekableAtlasFile], so ExoPlayer reads and
 * decrypts only the encrypted chunks it needs and can seek anywhere in the
 * remote file.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class AtlasDataSource(private val file: SeekableAtlasFile) : BaseDataSource(false) {
  private var uri: Uri? = null
  private var readPosition: Long = 0L
  private var bytesRemaining: Long = 0L

  override fun open(dataSpec: DataSpec): Long {
    uri = dataSpec.uri
    readPosition = dataSpec.position
    val total = file.plaintextSize
    if (readPosition < 0L || readPosition > total) {
      throw IOException(tr(R.string.atlas_requested_position_is_outside_the_media_b83c346d))
    }
    val available = total - readPosition
    bytesRemaining = if (dataSpec.length >= 0L) minOf(dataSpec.length, available) else available
    transferStarted(dataSpec)
    return bytesRemaining
  }

  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length == 0) return 0
    if (bytesRemaining == 0L) return androidx.media3.common.C.RESULT_END_OF_INPUT
    val toRead = minOf(length.toLong(), bytesRemaining).toInt()
    val read = try {
      file.read(readPosition, buffer, offset, toRead)
    } catch (e: IOException) {
      throw e
    } catch (e: Throwable) {
      throw IOException(e.message ?: tr(R.string.atlas_could_not_read_media_data_62ab32bc), e)
    }
    if (read < 0) return androidx.media3.common.C.RESULT_END_OF_INPUT
    if (read == 0) return 0
    readPosition += read
    bytesRemaining -= read
    bytesTransferred(read)
    return read
  }

  override fun getUri(): Uri? = uri

  override fun close() {
    transferEnded()
  }

  override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
}

@androidx.annotation.OptIn(UnstableApi::class)
class AtlasDataSourceFactory(private val file: SeekableAtlasFile) : DataSource.Factory {
  override fun createDataSource(): DataSource = AtlasDataSource(file)
}
