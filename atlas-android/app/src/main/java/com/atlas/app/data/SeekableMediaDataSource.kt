package com.atlas.app.data

import android.media.MediaDataSource
import com.atlas.app.crypto.SeekableAtlasFile
import java.io.IOException

/**
 * Bridges [SeekableAtlasFile] to Android's [MediaDataSource] so MediaPlayer can
 * read decrypted bytes at arbitrary offsets (for seeking) without downloading
 * or decrypting the entire file.
 */
class SeekableMediaDataSource(val file: SeekableAtlasFile) : MediaDataSource() {
  override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
    return try {
      file.read(position, buffer, offset, size)
    } catch (e: IOException) {
      throw e
    } catch (e: Throwable) {
      throw IOException(e.message ?: "Could not read media data", e)
    }
  }

  override fun getSize(): Long = file.plaintextSize

  override fun close() {
    file.close()
  }
}
