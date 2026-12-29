package com.atlas.app.data

private val URL_PATTERN = Regex("""(?i)(?:https?://|www\.)[^\s<>"']+""")

/** Extracts unique http(s) URLs from free-form text or a URL-list file. */
fun parseUrlList(text: String): List<String> {
  return URL_PATTERN.findAll(text)
    .map { match ->
      var raw = match.value.trim().trimEnd(',', ';', ']', '}')
      if (raw.startsWith("www.", ignoreCase = true)) raw = "https://$raw"
      raw
    }
    .filter { it.length > 8 && (it.startsWith("http://") || it.startsWith("https://")) }
    .distinct()
    .toList()
}
