package com.atlas.app.data

import android.net.Uri
import android.util.Log
import androidx.media3.common.DataReader
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.BundledExtractorsAdapter
import androidx.media3.exoplayer.source.ProgressiveMediaExtractor
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import com.atlas.app.crypto.SeekableAtlasFile
import java.util.TreeMap
import kotlin.math.max
import kotlin.math.min

/**
 * Media3 progressive extractor wrapper that adds seeking support for
 * fragmented MP4 files without a `sidx` box (common for DASH/yt-dlp output).
 *
 * Media3's {@code FragmentedMp4Extractor} only emits a seekable map when it
 * finds an index box and otherwise reports the stream as unseekable, causing
 * ExoPlayer to clamp every seek to the beginning. The wrapper keeps the
 * extractor's normal parsing but replaces that unseekable map with one backed
 * by a lazily discovered fragment index.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class AtlasProgressiveMediaExtractorFactory(
  private val file: SeekableAtlasFile,
) : ProgressiveMediaExtractor.Factory {
  override fun createProgressiveMediaExtractor(playerId: PlayerId): ProgressiveMediaExtractor =
    AtlasProgressiveMediaExtractor(file)
}

@androidx.annotation.OptIn(UnstableApi::class)
private class AtlasProgressiveMediaExtractor(
  private val file: SeekableAtlasFile,
) : ProgressiveMediaExtractor {
  private val delegate = BundledExtractorsAdapter(DefaultExtractorsFactory())

  override fun init(
    dataReader: DataReader,
    uri: Uri,
    responseHeaders: Map<String, List<String>>,
    position: Long,
    length: Long,
    output: ExtractorOutput,
  ) {
    val wrappedOutput = object : ExtractorOutput {
      override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)

      override fun endTracks() = output.endTracks()

      override fun seekMap(seekMap: SeekMap) {
        var resolved: SeekMap = seekMap
        if (!seekMap.isSeekable() && seekMap.durationUs > 0L) {
          val startPosition = seekMap.getSeekPoints(0L).first.position
          val index = Mp4FragmentIndex.create(
            file = file,
            durationUs = seekMap.durationUs,
            fallbackStartPosition = startPosition,
          )
          if (index != null) {
            resolved = FragmentedMp4SeekMap(index, seekMap.durationUs)
          }
        }
        output.seekMap(resolved)
      }
    }
    delegate.init(dataReader, uri, responseHeaders, position, length, wrappedOutput)
  }

  override fun release() = delegate.release()

  override fun disableSeekingOnMp3Streams() = delegate.disableSeekingOnMp3Streams()

  override fun getCurrentInputPosition(): Long = delegate.currentInputPosition

  override fun seek(position: Long, seekTimeUs: Long) = delegate.seek(position, seekTimeUs)

  override fun read(positionHolder: PositionHolder): Int = delegate.read(positionHolder)
}

@androidx.annotation.OptIn(UnstableApi::class)
private class FragmentedMp4SeekMap(
  private val index: Mp4FragmentIndex,
  private val durationUs: Long,
) : SeekMap {
  override fun isSeekable(): Boolean = true

  override fun getDurationUs(): Long = durationUs

  override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
    val fragment = index.findFragment(timeUs)
      ?: return SeekMap.SeekPoints(SeekPoint(0L, index.firstPosition))
    return SeekMap.SeekPoints(SeekPoint(fragment.startUs, fragment.position))
  }
}

internal data class Mp4Fragment(
  val position: Long,
  val startUs: Long,
  val endUs: Long,
)

/**
 * Lazily discovers fragmented-MP4 `moof` boundaries on demand. The file has no
 * global index in this case, so a requested time is mapped to a byte offset by
 * interpolating between known fragments, reading a small window around the
 * estimate, parsing `moof`/`tfdt`/`trun` boxes, and refining. Only a few
 * encrypted chunks are fetched per seek instead of downloading the whole file.
 */
internal class Mp4FragmentIndex private constructor(
  private val file: SeekableAtlasFile,
  private val durationUs: Long,
  private val trackId: Int,
  private val timescale: Long,
  private val trexDefaults: Map<Int, TrexDefaults>,
  val firstPosition: Long,
  private val firstFragment: Mp4Fragment,
) {
  private data class TrexDefaults(
    val duration: Long,
    val size: Long,
    val flags: Long,
  )

  private data class TrackInfo(
    val id: Int,
    val timescale: Long,
    val handler: String,
  )

  private val fragmentsByStart = TreeMap<Long, Mp4Fragment>()

  init {
    addFragment(firstFragment)
  }

  @Synchronized
  fun findFragment(timeUs: Long): Mp4Fragment? {
    if (durationUs <= 0L) return firstFragment
    val target = timeUs.coerceIn(0L, max(0L, durationUs - 1L))
    if (target <= firstFragment.startUs) return firstFragment

    containingCached(target)?.let { return it }

    var low: Mp4Fragment? = fragmentsByStart.floorEntry(target)?.value
    var high: Mp4Fragment? = fragmentsByStart.ceilingEntry(target)?.value
    var radius = initialSearchRadius()
    val maxRadius = min(
      MAX_SEARCH_RADIUS_BYTES,
      max(INITIAL_SEARCH_RADIUS_BYTES, file.plaintextSize),
    )
    var attempts = 0
    var center = estimatePosition(target, low, high)

    while (attempts < MAX_SEARCH_ATTEMPTS) {
      val found = locateFragmentsNear(center, radius)
      attempts++
      if (found.isEmpty()) {
        if (radius >= maxRadius) break
        radius = min(maxRadius, radius * 2L)
        continue
      }

      val containing = found.firstOrNull { target >= it.startUs && target < it.endUs }
      if (containing != null) return containing

      val oldLow = low
      val oldHigh = high
      val newLow = found.filter { it.startUs <= target }.maxByOrNull { it.startUs }
      val newHigh = found.filter { it.startUs > target }.minByOrNull { it.startUs }
      if (newLow != null && (low == null || newLow.startUs > low!!.startUs)) low = newLow
      if (newHigh != null && (high == null || newHigh.startUs < high!!.startUs)) high = newHigh

      if (low == oldLow && high == oldHigh) {
        if (radius >= maxRadius) break
        radius = min(maxRadius, radius * 2L)
      } else {
        radius = initialSearchRadius()
      }
      center = estimatePosition(target, low, high)
    }

    val cached = containingCached(target)
    if (cached != null) return cached
    val fallback = fragmentsByStart.floorEntry(target)?.value ?: firstFragment
    Log.w("AtlasSeek", "fallback target=$target -> ${fallback.startUs}-${fallback.endUs}@${fallback.position}")
    return fallback
  }

  private fun containingCached(target: Long): Mp4Fragment? {
    val floor = fragmentsByStart.floorEntry(target)?.value ?: return null
    if (target < floor.endUs) return floor
    val next = fragmentsByStart.higherEntry(target)?.value
    if (next != null && target >= next.startUs && target < next.endUs) return next
    return null
  }

  private fun estimatePosition(
    targetUs: Long,
    low: Mp4Fragment?,
    high: Mp4Fragment?,
  ): Long {
    val slope = bracketSlope(low, high) ?: localSlope(low ?: high) ?: globalSlope()
    if (low != null && high != null) {
      val highDuration = high.endUs - high.startUs
      if (highDuration > 0L &&
        targetUs < high.startUs &&
        high.startUs - targetUs <= highDuration
      ) {
        // The target is probably in the fragment immediately before high.
        // Aim at that fragment's start rather than at the target byte offset
        // inside its mdat, where there is no box header to discover.
        val estimate = high.position - (highDuration.toDouble() * slope).toLong()
        return estimate.coerceIn(0L, max(0L, file.plaintextSize - 1L))
      }
      val lowDuration = low.endUs - low.startUs
      if (lowDuration > 0L &&
        targetUs >= low.endUs &&
        targetUs - low.endUs < lowDuration
      ) {
        val estimate = low.position + (lowDuration.toDouble() * slope).toLong()
        return estimate.coerceIn(0L, max(0L, file.plaintextSize - 1L))
      }
      if (high.startUs > low.startUs) {
        val ratio = (targetUs - low.startUs).toDouble() / (high.startUs - low.startUs).toDouble()
        val pos = low.position + ((high.position - low.position) * ratio).toLong()
        return pos.coerceIn(0L, max(0L, file.plaintextSize - 1L))
      }
    }
    val base = low ?: high ?: firstFragment
    val pos = if (low != null) {
      base.position + ((targetUs - base.startUs).toDouble() * slope).toLong()
    } else {
      base.position - ((base.startUs - targetUs).toDouble() * slope).toLong()
    }
    return pos.coerceIn(0L, max(0L, file.plaintextSize - 1L))
  }

  private fun bracketSlope(low: Mp4Fragment?, high: Mp4Fragment?): Double? {
    if (low == null || high == null) return null
    val dt = high.startUs - low.startUs
    val dp = high.position - low.position
    if (dt <= 0L || dp <= 0L) return null
    return dp.toDouble() / dt.toDouble()
  }

  private fun localSlope(anchor: Mp4Fragment?): Double? {
    val ref = anchor ?: return null
    val lower = fragmentsByStart.lowerEntry(ref.startUs)?.value
    val higher = fragmentsByStart.higherEntry(ref.startUs)?.value
    val other = when {
      lower != null && higher != null -> {
        if (ref.startUs - lower.startUs <= higher.startUs - ref.startUs) lower else higher
      }
      lower != null -> lower
      higher != null -> higher
      else -> null
    } ?: return null
    val dt = other.startUs - ref.startUs
    if (dt == 0L) return null
    val dp = other.position - ref.position
    val slope = dp.toDouble() / dt.toDouble()
    return slope.takeIf { it > 0.0 }
  }

  private fun globalSlope(): Double {
    val span = max(1L, durationUs - firstFragment.startUs)
    val bytes = max(1L, file.plaintextSize - firstFragment.position)
    return bytes.toDouble() / span.toDouble()
  }

  private fun initialSearchRadius(): Long {
    val approxFragments = max(1L, durationUs / 2_000_000L)
    val avgBytes = file.plaintextSize / approxFragments
    return avgBytes.coerceIn(INITIAL_SEARCH_RADIUS_BYTES, 2L * 1024L * 1024L)
  }

  private fun locateFragmentsNear(center: Long, radius: Long): List<Mp4Fragment> {
    val fileSize = file.plaintextSize
    if (fileSize <= 0L) return emptyList()
    val start = max(0L, center - radius - 8L)
    val end = min(fileSize, center + radius)
    val length = (end - start).coerceAtMost(MAX_WINDOW_BYTES).toInt()
    if (length < 16) return emptyList()
    val data = readBytes(start, length) ?: return emptyList()
    val discovered = LinkedHashMap<Long, Mp4Fragment>()
    var i = 4
    val limit = data.size - 4
    while (i <= limit) {
      if (data[i] == 'm'.code.toByte() &&
        data[i + 1] == 'o'.code.toByte() &&
        data[i + 2] == 'o'.code.toByte() &&
        data[i + 3] == 'f'.code.toByte()
      ) {
        val headerPosInData = i - 4
        val boxStart = start + headerPosInData
        val size32 = readU32(data, headerPosInData)
        var headerSize = 8
        val boxSize = when {
          size32 == 0L -> fileSize - boxStart
          size32 == 1L -> {
            if (i + 4 + 8 > data.size) {
              i += 4
              continue
            }
            headerSize = 16
            readU64(data, i + 4)
          }
          else -> size32
        }
        if (boxSize >= headerSize + 8L && boxStart + boxSize <= fileSize) {
          val boxEndInData = headerPosInData.toLong() + boxSize
          val boxBytes = if (boxEndInData <= data.size) {
            data.copyOfRange(headerPosInData, boxEndInData.toInt())
          } else if (boxSize <= MAX_MOOF_BYTES) {
            readBytes(boxStart, boxSize.toInt())
          } else {
            null
          }
          if (boxBytes != null) {
            val fragment = parseMoof(boxStart, boxBytes, headerSize)
            if (fragment != null) {
              addFragment(fragment)
              discovered[fragment.position] = fragment
            }
          }
        }
      }
      i += 1
    }
    return discovered.values.sortedBy { it.position }
  }

  private fun addFragment(fragment: Mp4Fragment) {
    fragmentsByStart[fragment.startUs] = fragment
  }

  private fun parseMoof(boxStart: Long, data: ByteArray, headerSize: Int): Mp4Fragment? {
    val children = parseBoxList(data, headerSize, data.size) ?: return null
    for (child in children) {
      if (child.type != TYPE_TRAF) continue
      val trafChildren = parseBoxList(data, child.bodyStart, child.end) ?: continue
      var track = -1
      var defaultDuration = 0L
      var decodeTime = -1L
      for (node in trafChildren) {
        when (node.type) {
          TYPE_TFHD -> {
            if (node.bodyStart + 8 > node.end) continue
            val flags = readU32(data, node.bodyStart) and 0xFFFFFFL
            track = readU32(data, node.bodyStart + 4).toInt()
            var p = node.bodyStart + 8
            if ((flags and 0x01L) != 0L) p += 8
            if ((flags and 0x02L) != 0L) p += 4
            defaultDuration = trexDefaults[track]?.duration ?: 0L
            if ((flags and 0x08L) != 0L) {
              if (p + 4 > node.end) return null
              defaultDuration = readU32(data, p)
              p += 4
            }
            if ((flags and 0x10L) != 0L) p += 4
            if ((flags and 0x20L) != 0L) p += 4
          }

          TYPE_TFDT -> {
            if (node.bodyStart + 4 > node.end) continue
            val version = data[node.bodyStart].toInt() and 0xFF
            decodeTime = if (version == 1) {
              if (node.bodyStart + 12 > node.end) return null
              readU64(data, node.bodyStart + 4)
            } else {
              if (node.bodyStart + 8 > node.end) return null
              readU32(data, node.bodyStart + 4)
            }
          }
        }
      }
      if (track != trackId || decodeTime < 0L) continue

      var totalDuration = 0L
      var sawRun = false
      for (node in trafChildren) {
        if (node.type != TYPE_TRUN) continue
        val parsed = parseTrunDuration(data, node.bodyStart, node.end, defaultDuration) ?: return null
        totalDuration += parsed
        sawRun = true
      }
      if (!sawRun || totalDuration <= 0L) continue
      val startUs = scaleToMicros(decodeTime, timescale)
      val endUs = scaleToMicros(decodeTime + totalDuration, timescale)
      if (endUs <= startUs) continue
      return Mp4Fragment(position = boxStart, startUs = startUs, endUs = endUs)
    }
    return null
  }

  private fun parseTrunDuration(
    data: ByteArray,
    bodyStart: Int,
    end: Int,
    defaultDuration: Long,
  ): Long? {
    if (bodyStart + 8 > end) return null
    val versionAndFlags = readU32(data, bodyStart)
    val flags = versionAndFlags and 0xFFFFFFL
    val sampleCount = readU32(data, bodyStart + 4)
    if (sampleCount < 0L || sampleCount > 2_000_000L) return null
    var p = bodyStart + 8
    if ((flags and 0x01L) != 0L) p += 4
    if ((flags and 0x04L) != 0L) p += 4
    val perSampleBytes = buildList {
      if ((flags and 0x100L) != 0L) add(4)
      if ((flags and 0x200L) != 0L) add(4)
      if ((flags and 0x400L) != 0L) add(4)
      if ((flags and 0x800L) != 0L) add(4)
    }.sum()
    if (p + sampleCount * perSampleBytes > end) return null
    var total = 0L
    if ((flags and 0x100L) != 0L) {
      var cursor = p
      for (i in 0 until sampleCount.toInt()) {
        total += readU32(data, cursor)
        cursor += perSampleBytes
      }
    } else {
      total = sampleCount * defaultDuration
    }
    return total
  }

  private fun readBytes(position: Long, length: Int): ByteArray? {
    if (position < 0L || length < 0 || position + length > file.plaintextSize) return null
    val out = ByteArray(length)
    var filled = 0
    while (filled < length) {
      val n = try {
        file.read(position + filled, out, filled, length - filled, prefetch = false)
      } catch (e: Throwable) {
        Log.w("AtlasSeek", "Could not read MP4 bytes at $position: ${e.message}")
        return null
      }
      if (n <= 0) return null
      filled += n
    }
    return out
  }

  companion object {
    private const val MAX_SEARCH_ATTEMPTS = 14
    private const val INITIAL_SEARCH_RADIUS_BYTES = 512L * 1024L
    private const val MAX_SEARCH_RADIUS_BYTES = 16L * 1024L * 1024L
    private const val MAX_WINDOW_BYTES = 32L * 1024L * 1024L
    private const val MAX_MOOF_BYTES = 4L * 1024L * 1024L

    private val TYPE_MOOV = tag("moov")
    private val TYPE_TRAK = tag("trak")
    private val TYPE_MVEX = tag("mvex")
    private val TYPE_MOOF = tag("moof")
    private val TYPE_MDAT = tag("mdat")
    private val TYPE_TRAF = tag("traf")
    private val TYPE_TKHD = tag("tkhd")
    private val TYPE_MDIA = tag("mdia")
    private val TYPE_MDHD = tag("mdhd")
    private val TYPE_HDLR = tag("hdlr")
    private val TYPE_TREX = tag("trex")
    private val TYPE_TFHD = tag("tfhd")
    private val TYPE_TFDT = tag("tfdt")
    private val TYPE_TRUN = tag("trun")

    fun create(
      file: SeekableAtlasFile,
      durationUs: Long,
      fallbackStartPosition: Long,
    ): Mp4FragmentIndex? {
      return try {
        build(file, durationUs, fallbackStartPosition)
      } catch (e: Throwable) {
        Log.w("AtlasSeek", "MP4 fragment index unavailable: ${e.message}")
        null
      }
    }

    private fun build(
      file: SeekableAtlasFile,
      durationUs: Long,
      fallbackStartPosition: Long,
    ): Mp4FragmentIndex? {
      if (file.plaintextSize < 32L) return null
      val meta = parseMoovMetadata(file) ?: return null
      val firstPos = findFirstMoof(file, meta.moovEnd) ?: fallbackStartPosition
      if (firstPos < 0L || firstPos >= file.plaintextSize) return null
      val header = readBoxHeaderAtStatic(file, firstPos) ?: return null
      if (header.type != TYPE_MOOF || header.size > MAX_MOOF_BYTES) return null
      val moofBytes = readBytesStatic(file, firstPos, header.size.toInt()) ?: return null
      val temp = Mp4FragmentIndex(
        file = file,
        durationUs = durationUs,
        trackId = meta.track.id,
        timescale = meta.track.timescale,
        trexDefaults = meta.trex,
        firstPosition = firstPos,
        firstFragment = Mp4Fragment(firstPos, 0L, 0L),
      )
      val firstFragment = temp.parseMoof(firstPos, moofBytes, header.headerSize) ?: return null
      return Mp4FragmentIndex(
        file = file,
        durationUs = durationUs,
        trackId = meta.track.id,
        timescale = meta.track.timescale,
        trexDefaults = meta.trex,
        firstPosition = firstPos,
        firstFragment = firstFragment,
      )
    }

    private data class MoovMetadata(
      val track: TrackInfo,
      val trex: Map<Int, TrexDefaults>,
      val moovEnd: Long,
    )

    private fun parseMoovMetadata(file: SeekableAtlasFile): MoovMetadata? {
      val fileSize = file.plaintextSize
      var pos = 0L
      while (pos + 8 <= fileSize) {
        val header = readBoxHeaderAtStatic(file, pos) ?: return null
        if (header.type == TYPE_MOOV) {
          if (header.size > 32L * 1024L * 1024L) return null
          val bytes = readBytesStatic(file, header.start, header.size.toInt()) ?: return null
          val meta = parseMoov(bytes, header)
          return meta?.copy(moovEnd = header.end)
        }
        if (header.type == TYPE_MOOF || header.type == TYPE_MDAT) return null
        pos = header.end
      }
      return null
    }

    private fun parseMoov(bytes: ByteArray, header: BoxHeader): MoovMetadata? {
      val children = parseBoxList(bytes, header.headerSize, bytes.size) ?: return null
      val mvex = children.firstOrNull { it.type == TYPE_MVEX } ?: return null
      val mvexChildren = parseBoxList(bytes, mvex.bodyStart, mvex.end) ?: return null
      val trex = HashMap<Int, TrexDefaults>()
      for (node in mvexChildren) {
        if (node.type != TYPE_TREX || node.bodyStart + 24 > node.end) continue
        val trackId = readU32(bytes, node.bodyStart + 4).toInt()
        trex[trackId] = TrexDefaults(
          duration = readU32(bytes, node.bodyStart + 12),
          size = readU32(bytes, node.bodyStart + 16),
          flags = readU32(bytes, node.bodyStart + 20),
        )
      }
      val tracks = ArrayList<TrackInfo>()
      for (trak in children) {
        if (trak.type != TYPE_TRAK) continue
        val trakChildren = parseBoxList(bytes, trak.bodyStart, trak.end) ?: continue
        var id: Int? = null
        var timescale = 0L
        var handler = ""
        for (node in trakChildren) {
          when (node.type) {
            TYPE_TKHD -> {
              if (node.bodyStart + 4 > node.end) continue
              val version = bytes[node.bodyStart].toInt() and 0xFF
              val offset = node.bodyStart + if (version == 1) 20 else 12
              if (offset + 4 <= node.end) id = readU32(bytes, offset).toInt()
            }

            TYPE_MDIA -> {
              val mdiaChildren = parseBoxList(bytes, node.bodyStart, node.end) ?: continue
              for (mdiaChild in mdiaChildren) {
                when (mdiaChild.type) {
                  TYPE_MDHD -> {
                    if (mdiaChild.bodyStart + 4 > mdiaChild.end) continue
                    val version = bytes[mdiaChild.bodyStart].toInt() and 0xFF
                    val offset = mdiaChild.bodyStart + if (version == 1) 20 else 12
                    if (offset + 4 <= mdiaChild.end) {
                      timescale = readU32(bytes, offset)
                    }
                  }

                  TYPE_HDLR -> {
                    val offset = mdiaChild.bodyStart + 8
                    if (offset + 4 <= mdiaChild.end) {
                      handler = String(bytes, offset, 4, Charsets.US_ASCII)
                    }
                  }
                }
              }
            }
          }
        }
        if (id != null && id > 0 && timescale > 0L) {
          tracks.add(TrackInfo(id, timescale, handler))
        }
      }
      if (tracks.isEmpty()) return null
      val chosen = tracks.firstOrNull { it.handler == "vide" }
        ?: tracks.firstOrNull { it.handler == "soun" }
        ?: tracks.first()
      return MoovMetadata(
        track = chosen,
        trex = trex,
        moovEnd = header.end,
      )
    }

    private fun findFirstMoof(file: SeekableAtlasFile, after: Long): Long? {
      var pos = after
      val fileSize = file.plaintextSize
      while (pos + 8 <= fileSize) {
        val header = readBoxHeaderAtStatic(file, pos) ?: return null
        if (header.type == TYPE_MOOF) return pos
        if (header.type == TYPE_MDAT) return null
        pos = header.end
      }
      return null
    }

    private data class BoxHeader(
      val start: Long,
      val end: Long,
      val type: Int,
      val headerSize: Int,
    ) {
      val size: Long get() = end - start
    }

    private data class MemBox(
      val type: Int,
      val bodyStart: Int,
      val end: Int,
    )

    private fun readBoxHeaderAtStatic(file: SeekableAtlasFile, position: Long): BoxHeader? {
      val available = file.plaintextSize - position
      if (available < 8L) return null
      val bytes = readBytesStatic(file, position, min(16L, available).toInt()) ?: return null
      if (bytes.size < 8) return null
      val size32 = readU32(bytes, 0)
      val type = readI32(bytes, 4)
      var headerSize = 8
      val size = when (size32) {
        0L -> available
        1L -> {
          if (bytes.size < 16) return null
          headerSize = 16
          readU64(bytes, 8)
        }
        else -> size32
      }
      if (size < headerSize || size > available) return null
      return BoxHeader(position, position + size, type, headerSize)
    }

    private fun parseBoxList(data: ByteArray, start: Int, end: Int): List<MemBox>? {
      if (start < 0 || end > data.size || start > end) return null
      val boxes = ArrayList<MemBox>()
      var pos = start
      while (pos < end) {
        if (pos + 8 > end) return null
        val size32 = readU32(data, pos)
        val type = readI32(data, pos + 4)
        var headerSize = 8
        val size = when (size32) {
          0L -> (end - pos).toLong()
          1L -> {
            if (pos + 16 > end) return null
            headerSize = 16
            readU64(data, pos + 8)
          }
          else -> size32
        }
        if (size < headerSize || size > (end - pos).toLong()) return null
        val boxEnd = pos + size.toInt()
        boxes.add(MemBox(type, pos + headerSize, boxEnd))
        pos = boxEnd
      }
      return boxes
    }

    private fun readBytesStatic(file: SeekableAtlasFile, position: Long, length: Int): ByteArray? {
      if (position < 0L || length < 0 || position + length > file.plaintextSize) return null
      val out = ByteArray(length)
      var filled = 0
      while (filled < length) {
        val n = try {
          file.read(position + filled, out, filled, length - filled, prefetch = false)
        } catch (e: Throwable) {
          Log.w("AtlasSeek", "Could not read MP4 bytes at ${position + filled}: ${e.message}")
          return null
        }
        if (n <= 0) return null
        filled += n
      }
      return out
    }

    private fun scaleToMicros(ticks: Long, timescale: Long): Long {
      if (timescale <= 0L) return 0L
      if (ticks <= Long.MAX_VALUE / 1_000_000L) {
        return (ticks * 1_000_000L + timescale / 2L) / timescale
      }
      val whole = ticks / timescale
      val rem = ticks % timescale
      return whole * 1_000_000L + (rem * 1_000_000L + timescale / 2L) / timescale
    }

    private fun tag(value: String): Int {
      require(value.length == 4)
      return (value[0].code shl 24) or
        (value[1].code shl 16) or
        (value[2].code shl 8) or
        value[3].code
    }

    private fun readI32(data: ByteArray, offset: Int): Int = readU32(data, offset).toInt()

    private fun readU32(data: ByteArray, offset: Int): Long {
      if (offset < 0 || offset + 4 > data.size) return 0L
      return ((data[offset].toLong() and 0xFF) shl 24) or
        ((data[offset + 1].toLong() and 0xFF) shl 16) or
        ((data[offset + 2].toLong() and 0xFF) shl 8) or
        (data[offset + 3].toLong() and 0xFF)
    }

    private fun readU64(data: ByteArray, offset: Int): Long {
      if (offset < 0 || offset + 8 > data.size) return 0L
      return (readU32(data, offset) shl 32) or readU32(data, offset + 4)
    }
  }
}
