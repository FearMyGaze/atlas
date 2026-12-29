package com.atlas.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service that keeps the process alive while the app performs
 * background server work (uploads, downloads, URL imports, syncs, playback
 * preparation and other API requests).
 */
class AtlasBackgroundService : Service() {
  override fun onCreate() {
    super.onCreate()
    ensureChannel(this)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val label = intent?.getStringExtra(EXTRA_LABEL)?.takeIf { it.isNotBlank() }
      ?: "Syncing with Atlas server"
    val notification = buildNotification(this, label)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
    return START_NOT_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } else {
      @Suppress("DEPRECATION")
      stopForeground(true)
    }
    super.onDestroy()
  }

  companion object {
    const val EXTRA_LABEL = "label"
    private const val CHANNEL_ID = "atlas_background_work"
    private const val NOTIFICATION_ID = 4101

    fun start(context: Context, label: String) {
      val intent = Intent(context.applicationContext, AtlasBackgroundService::class.java)
        .putExtra(EXTRA_LABEL, label)
      runCatching { ContextCompat.startForegroundService(context.applicationContext, intent) }
    }

    fun stop(context: Context) {
      runCatching { context.applicationContext.stopService(Intent(context.applicationContext, AtlasBackgroundService::class.java)) }
    }

    private fun ensureChannel(context: Context) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
      val manager = context.getSystemService(NotificationManager::class.java) ?: return
      if (manager.getNotificationChannel(CHANNEL_ID) != null) return
      val channel = NotificationChannel(
        CHANNEL_ID,
        "Atlas background activity",
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = "Shows while Atlas is syncing files with the server"
        setShowBadge(false)
      }
      manager.createNotificationChannel(channel)
    }

    private fun buildNotification(context: Context, label: String): Notification {
      ensureChannel(context)
      return NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("Atlas")
        .setContentText(label)
        .setSilent(true)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .build()
    }
  }
}

/**
 * Runs suspending server operations while a foreground service is active, so
 * uploads/downloads/syncs keep progressing when the app leaves the foreground.
 */
object AtlasWork {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val lock = Any()
  private val active = AtomicInteger(0)
  private val mainHandler = Handler(Looper.getMainLooper())
  private var pendingStop: Runnable? = null

  suspend fun <T> run(context: Context, label: String, block: suspend () -> T): T {
    val app = context.applicationContext
    begin(app, label)
    return try {
      scope.async { block() }.await()
    } finally {
      end(app)
    }
  }

  private fun begin(context: Context, label: String) {
    synchronized(lock) {
      pendingStop?.let { mainHandler.removeCallbacks(it) }
      pendingStop = null
      val now = active.incrementAndGet()
      if (now == 1) {
        AtlasBackgroundService.start(context, label)
      }
    }
  }

  private fun end(context: Context) {
    synchronized(lock) {
      val left = active.decrementAndGet().coerceAtLeast(0)
      if (left > 0 || pendingStop != null) return
      val runnable = Runnable {
        synchronized(lock) {
          if (active.get() <= 0) {
            pendingStop = null
            AtlasBackgroundService.stop(context)
          }
        }
      }
      pendingStop = runnable
      mainHandler.postDelayed(runnable, 2_500L)
    }
  }
}
