package com.atlas.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs blocking network/filesystem work off the main thread. Atlas does not
 * post system notifications: notification history is stored as client-side
 * encrypted payloads on the server and shown only inside the app.
 */
object AtlasWork {
  @Suppress("UNUSED_PARAMETER")
  suspend fun <T> run(context: Context, label: String, block: suspend () -> T): T =
    withContext(Dispatchers.IO) { block() }
}
