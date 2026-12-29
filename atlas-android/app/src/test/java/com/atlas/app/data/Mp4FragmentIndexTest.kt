package com.atlas.app.data

import com.atlas.app.crypto.ByteRangeData
import com.atlas.app.crypto.ByteRangeFetcher
import com.atlas.app.crypto.SeekableAtlasFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class Mp4FragmentIndexTest {
  private fun box(type: String, body: ByteArray): ByteArray {
    val out = ByteArray(8 + body.size)
    writeU32(out, 0, (8 + body.size).toLong())
    type.toByteArray(Charsets.US_ASCII).copyInto(out, 4)
    body.copyInto(out, 8)
    return out
  }

  private fun u32(vararg values: Int): ByteArray {
    val out = ByteArray(values.size * 4)
    values.forEachIndexed { index, value -> writeU32(out, index * 4, value.toLong() and 0xFFFFFFFFL) }
    return out
  }

  private fun writeU32(target: ByteArray, offset: Int, value: Long) {
    target[offset] = ((value ushr 24) and 0xFF).toByte()
    target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
    target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
    target[offset + 3] = (value and 0xFF).toByte()
  }

  private fun concat(parts: List<ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    parts.forEach { out.write(it) }
    return out.toByteArray()
  }

  private fun fullBox(type: String, versionAndFlags: Int, body: ByteArray): ByteArray =
    box(type, concat(listOf(u32(versionAndFlags), body)))

  private fun fragmentFile(
    fragmentCount: Int = 20,
    durationTicks: Int = 2_000,
    sampleDuration: Int = 1_000,
    mdatBytes: Int = 140_000,
    includeSampleDurations: Boolean = true,
    trexDefaultDuration: Int = 0,
  ): Triple<ByteArray, List<Long>, Long> {
    val ftyp = box("ftyp", "isom".toByteArray() + u32(0) + "isom".toByteArray())
    val tkhd = fullBox("tkhd", 0, u32(0, 0, 1, 0))
    val mdhd = fullBox("mdhd", 0, u32(0, 0, 1000, 0, 0))
    val hdlr = fullBox("hdlr", 0, concat(listOf(u32(0), "vide".toByteArray(), ByteArray(12))))
    val mdia = box("mdia", concat(listOf(mdhd, hdlr)))
    val trak = box("trak", concat(listOf(tkhd, mdia)))
    val trex = fullBox("trex", 0, u32(1, 1, trexDefaultDuration, 0, 0))
    val mvex = box("mvex", trex)
    val moov = box("moov", concat(listOf(mvex, trak)))

    val out = ByteArrayOutputStream()
    out.write(ftyp)
    out.write(moov)
    val positions = ArrayList<Long>()
    val payload = ByteArray(mdatBytes) { 0x11 }
    val trunFlags = if (includeSampleDurations) 0x000101 else 0x000001
    for (i in 0 until fragmentCount) {
      val tfhd = fullBox("tfhd", 0x020000, u32(1))
      val tfdt = fullBox("tfdt", 0, u32(i * durationTicks))
      val trunBody = if (includeSampleDurations) {
        val samples = 2
        concat(listOf(u32(samples, 0), u32(sampleDuration, sampleDuration)))
      } else {
        val samples = 2
        concat(listOf(u32(samples), u32(0)))
      }
      val trun = fullBox("trun", trunFlags, trunBody)
      val traf = box("traf", concat(listOf(tfhd, tfdt, trun)))
      val moof = box("moof", traf)
      positions.add(out.size().toLong())
      out.write(moof)
      out.write(box("mdat", payload))
    }
    val bytes = out.toByteArray()
    val durationUs = fragmentCount.toLong() * durationTicks * 1_000_000L / 1000L
    return Triple(bytes, positions, durationUs)
  }

  private fun openPlain(data: ByteArray): SeekableAtlasFile {
    val fetcher = ByteRangeFetcher { start, endInclusive ->
      require(start >= 0 && endInclusive >= start) { "invalid range $start-$endInclusive" }
      val last = minOf(endInclusive, data.size - 1L).toInt()
      ByteRangeData(data.copyOfRange(start.toInt(), last + 1), data.size.toLong())
    }
    return SeekableAtlasFile.open(
      fetcher = fetcher,
      passphrase = null,
      legacyAllowed = false,
      plaintextSizeHint = data.size.toLong(),
    )
  }

  @Test
  fun mapsArbitrarySeekTimesToFragmentHeaders() {
    val (data, positions, durationUs) = fragmentFile()
    val file = openPlain(data)
    try {
      val index = Mp4FragmentIndex.create(file, durationUs, fallbackStartPosition = 0L)
      assertNotNull(index)
      index!!
      assertEquals(positions.first(), index.firstPosition)

      // Arbitrary times map to the containing 2-second fragment.
      val targetUs = 15_000_000L
      val fragment = index.findFragment(targetUs)
      assertNotNull(fragment)
      assertEquals(14_000_000L, fragment!!.startUs)
      assertEquals(16_000_000L, fragment.endUs)
      assertEquals(positions[7], fragment.position)

      val nearEnd = index.findFragment(39_500_000L)
      assertNotNull(nearEnd)
      assertEquals(positions[19], nearEnd!!.position)
      assertEquals(38_000_000L, nearEnd.startUs)

      // Cached fragment is returned without another search.
      assertEquals(fragment, index.findFragment(15_100_000L))
      assertEquals(positions.first(), index.findFragment(0L)!!.position)
      assertTrue(index.findFragment(durationUs)!!.endUs <= durationUs)
    } finally {
      file.close()
    }
  }

  @Test
  fun usesTrexDefaultSampleDurationWhenTrunOmitsDurations() {
    val (data, positions, durationUs) = fragmentFile(
      includeSampleDurations = false,
      trexDefaultDuration = 1_000,
    )
    val file = openPlain(data)
    try {
      val index = Mp4FragmentIndex.create(file, durationUs, fallbackStartPosition = 0L)
      assertNotNull(index)
      val fragment = index!!.findFragment(11_000_000L)
      assertNotNull(fragment)
      assertEquals(positions[5], fragment!!.position)
      assertEquals(10_000_000L, fragment.startUs)
      assertEquals(12_000_000L, fragment.endUs)
    } finally {
      file.close()
    }
  }
}
