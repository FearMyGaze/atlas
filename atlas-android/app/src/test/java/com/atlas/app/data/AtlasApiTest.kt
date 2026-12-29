package com.atlas.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AtlasApiTest {
  @Test
  fun normalizeServerUrlAcceptsHttpsAndTrimsTrailingSlash() {
    assertEquals("https://atlas.example.com", AtlasApi.normalizeServerUrl("  https://atlas.example.com/  "))
    assertEquals("https://atlas.example.com:8443", AtlasApi.normalizeServerUrl("https://atlas.example.com:8443/"))
    assertEquals("https://atlas.example.com/prefix", AtlasApi.normalizeServerUrl("https://atlas.example.com/prefix"))
  }

  @Test
  fun normalizeServerUrlAcceptsCleartextForLocalhostAndPrivateHosts() {
    assertEquals("http://localhost:8080", AtlasApi.normalizeServerUrl(" http://localhost:8080/ "))
    assertEquals("http://127.0.0.1:8080", AtlasApi.normalizeServerUrl("http://127.0.0.1:8080"))
    assertEquals("http://[::1]:8080", AtlasApi.normalizeServerUrl("http://[::1]:8080"))
    assertEquals("http://10.0.2.2:8080", AtlasApi.normalizeServerUrl("http://10.0.2.2:8080"))
    assertEquals("http://192.168.1.50:8080", AtlasApi.normalizeServerUrl("http://192.168.1.50:8080"))
    assertEquals("http://172.16.0.10:8080", AtlasApi.normalizeServerUrl("http://172.16.0.10:8080"))
    assertEquals("http://atlas.local:8080", AtlasApi.normalizeServerUrl("http://atlas.local:8080"))
  }

  @Test
  fun buildUrlAllowsCleartextLocalServerButNotPublicHttp() {
    val localApi = AtlasApi({ "http://10.0.2.2:8080" }, { null }, {})
    assertEquals("http://10.0.2.2:8080/auth/login", localApi.buildUrl("/auth/login").toString())

    val publicApi = AtlasApi({ "http://atlas.example.com" }, { null }, {})
    val error = assertThrows(AtlasApiException::class.java) { publicApi.buildUrl("/auth/login") }
    assertEquals("INSECURE_SERVER", error.errorCode)
  }

  @Test
  fun normalizeServerUrlRejectsInsecureAndMalformedUrls() {
    assertThrows(IllegalArgumentException::class.java) { AtlasApi.normalizeServerUrl("http://atlas.example.com") }
    assertThrows(IllegalArgumentException::class.java) { AtlasApi.normalizeServerUrl("http://8.8.8.8") }
    assertThrows(IllegalArgumentException::class.java) { AtlasApi.normalizeServerUrl("http://172.32.0.1") }
    assertThrows(IllegalArgumentException::class.java) { AtlasApi.normalizeServerUrl("atlas.example.com") }
    assertThrows(IllegalArgumentException::class.java) { AtlasApi.normalizeServerUrl("") }
    assertThrows(IllegalArgumentException::class.java) { AtlasApi.normalizeServerUrl("https://user:pass@atlas.example.com") }
    assertThrows(IllegalArgumentException::class.java) { AtlasApi.normalizeServerUrl("https://atlas.example.com?x=1") }
    assertThrows(IllegalArgumentException::class.java) { AtlasApi.normalizeServerUrl("https://atlas.example.com#frag") }
    assertThrows(IllegalArgumentException::class.java) { AtlasApi.normalizeServerUrl("ftp://atlas.example.com") }
  }

  @Test
  fun expectedFileTypeMatchesServerValidation() {
    assertEquals("image", AtlasApi.expectedFileType("image/png"))
    assertEquals("video", AtlasApi.expectedFileType("video/mp4"))
    assertEquals("audio", AtlasApi.expectedFileType("audio/mpeg"))
    assertEquals("document", AtlasApi.expectedFileType("application/pdf"))
    assertEquals("document", AtlasApi.expectedFileType("text/plain"))
    assertEquals("other", AtlasApi.expectedFileType("application/octet-stream"))
  }

  @Test
  fun normalizeMimeMapsAliasesAndFallsBackToExtension() {
    assertEquals("image/jpeg", AtlasApi.normalizeMime("image/jpg", "photo"))
    assertEquals("audio/m4a", AtlasApi.normalizeMime("audio/x-m4a", "audio"))
    assertEquals("video/avi", AtlasApi.normalizeMime("video/x-msvideo", "clip"))
    assertEquals("image/png", AtlasApi.normalizeMime("application/octet-stream", "Screenshot.PNG"))
    assertEquals("video/x-matroska", AtlasApi.normalizeMime(null, "movie.mkv"))
    assertEquals("text/plain", AtlasApi.normalizeMime("text/plain; charset=utf-8", "notes.txt"))
    assertEquals("application/octet-stream", AtlasApi.normalizeMime("application/zip", "archive.zip"))
  }

  @Test
  fun knownMimesCoverServerWhitelist() {
    val serverWhitelist = setOf(
      "text/plain", "application/octet-stream", "application/pdf",
      "image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp", "image/tiff",
      "video/mp4", "video/webm", "video/ogg", "video/quicktime", "video/x-matroska", "video/avi",
      "audio/mpeg", "audio/mp3", "audio/wav", "audio/ogg", "audio/flac", "audio/aac", "audio/m4a",
    )
    assertTrue(AtlasApi.KNOWN_MIMES.containsAll(serverWhitelist))
    assertEquals(serverWhitelist.size, AtlasApi.KNOWN_MIMES.size)
  }
}
