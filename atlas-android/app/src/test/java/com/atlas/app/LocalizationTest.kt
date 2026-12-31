package com.atlas.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class LocalizationTest {
  @Test
  fun sendsGreekLanguageHeaderForGreekLocale() {
    val previous = Locale.getDefault()
    try {
      Locale.setDefault(Locale.forLanguageTag("el-GR"))
      assertEquals("gr", acceptLanguage())
    } finally {
      Locale.setDefault(previous)
    }
  }

  @Test
  fun sendsEnglishLanguageHeaderForOtherLocales() {
    val previous = Locale.getDefault()
    try {
      Locale.setDefault(Locale.US)
      assertEquals("en", acceptLanguage())
    } finally {
      Locale.setDefault(previous)
    }
  }
}
