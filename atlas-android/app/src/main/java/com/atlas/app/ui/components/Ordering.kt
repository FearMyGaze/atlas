package com.atlas.app.ui.components

import com.atlas.app.tr

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Parses PocketBase/ISO timestamps into epoch milliseconds. Unknown values sort last. */
fun createdAtMillis(raw: String?): Long {
  val value = raw?.trim().orEmpty()
  if (value.isEmpty()) return Long.MIN_VALUE
  val iso = value.replace(' ', 'T')
  runCatching { return Instant.parse(iso).toEpochMilli() }
  runCatching { return OffsetDateTime.parse(iso).toInstant().toEpochMilli() }
  runCatching {
    return LocalDateTime.parse(iso, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
      .toInstant(ZoneOffset.UTC)
      .toEpochMilli()
  }
  return Long.MIN_VALUE
}

/** Newest-added items first; items without a timestamp keep their relative order at the end. */
fun compareCreatedAtDesc(a: String?, b: String?): Int {
  val ta = createdAtMillis(a)
  val tb = createdAtMillis(b)
  return when {
    ta == tb -> 0
    ta == Long.MIN_VALUE -> 1
    tb == Long.MIN_VALUE -> -1
    else -> tb.compareTo(ta)
  }
}
/** Folders always come before files; each group keeps newest-added-first ordering. */
fun compareFoldersFirst(
  aIsFolder: Boolean,
  aCreatedAt: String?,
  bIsFolder: Boolean,
  bCreatedAt: String?,
): Int {
  if (aIsFolder != bIsFolder) return if (aIsFolder) -1 else 1
  return compareCreatedAtDesc(aCreatedAt, bCreatedAt)
}
