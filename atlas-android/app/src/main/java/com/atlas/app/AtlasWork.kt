package com.atlas.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs blocking network/filesystem work off the main thread while keeping a
 * foreground service active so transfers survive leaving the app. Work runs in
 * an application-lifetime scope rather than the caller's scope, so destroying
 * an Activity or ViewModel does not cancel an in-flight request.
 */
object AtlasWork {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val lock = Any()
  private val active = AtomicInteger(0)
  private val mainHandler = Handler(Looper.getMainLooper())
  private var pendingStop: Runnable? = null

  fun appScope(): CoroutineScope = scope

  fun acquire(context: Context, label: String) {
    val app = context.applicationContext
    synchronized(lock) {
      pendingStop?.let { mainHandler.removeCallbacks(it) }
      pendingStop = null
      val now = active.incrementAndGet()
      if (now == 1) {
        AtlasBackgroundService.start(app, label)
      }
    }
  }

  fun release(context: Context) {
    val app = context.applicationContext
    synchronized(lock) {
      val left = active.decrementAndGet().coerceAtLeast(0)
      if (left > 0 || pendingStop != null) return
      val runnable = Runnable {
        synchronized(lock) {
          if (active.get() <= 0) {
            pendingStop = null
            AtlasBackgroundService.stop(app)
          }
        }
      }
      pendingStop = runnable
      mainHandler.postDelayed(runnable, 2_500L)
    }
  }

  suspend fun <T> run(context: Context, label: String, block: suspend () -> T): T {
    val app = context.applicationContext
    acquire(app, label)
    val deferred = scope.async {
      try {
        block()
      } finally {
        release(app)
      }
    }
    return deferred.await()
  }
}
