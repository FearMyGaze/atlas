package com.atlas.app

import android.content.Context
import androidx.annotation.StringRes
import java.util.Locale

/** Holds the application context so resources can be resolved outside Compose. */
object AtlasAppContext {
  @Volatile
  private var appContext: Context? = null

  fun init(context: Context) {
    appContext = context.applicationContext
  }

  fun get(): Context? = appContext
}

/** True when the phone's system language is Greek. */
fun isGreekLocale(): Boolean = Locale.getDefault().language == "el"

/** Language header sent on every request so server errors match the UI language. */
fun acceptLanguage(): String = if (isGreekLocale()) "gr" else "en"

/** Resolves a localized string resource from strings.xml. */
fun tr(@StringRes id: Int, vararg args: Any): String {
  val context = AtlasAppContext.get() ?: return id.toString()
  return if (args.isEmpty()) context.getString(id) else context.getString(id, *args)
}
