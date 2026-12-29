package com.atlas.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class UrlListParserTest {
  @Test
  fun extractsUniqueUrlsFromLinesAndText() {
    val text = """
      https://example.com/a
      https://example.com/b,
      "https://example.com/a"
      www.example.com/c
      not-a-url
    """.trimIndent()
    assertEquals(
      listOf(
        "https://example.com/a",
        "https://example.com/b",
        "https://example.com/a",
        "https://www.example.com/c",
      ).distinct(),
      parseUrlList(text),
    )
  }

  @Test
  fun returnsEmptyWhenNoUrls() {
    assertEquals(emptyList<String>(), parseUrlList("hello world"))
  }
}
