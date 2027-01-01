package com.atlas.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that keeps the process alive while Atlas performs
 * background server work (uploads, downloads, URL imports, syncs, playback
 * preparation and other API requests). It does not store notification history;
 * user-facing history remains encrypted server-side and is shown in-app.
 */
class AtlasBackgroundService : Service() {
  override fun onCreate() {
    super.onCreate()
    ensureChannel(this)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val label = intent?.getStringExtra(EXTRA_LABEL)?.takeIf { it.isNotBlank() }
      ?: tr(R.string.atlas_syncing_with_atlas_server)
    val notification = buildNotification(this, label)
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
          NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
    } catch (_: Throwable) {
      // If the system rejects a foreground start, let queued work fail/retry
      // instead of crashing the app process.
      stopSelf(startId)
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
      runCatching {
        context.applicationContext.stopService(
          Intent(context.applicationContext, AtlasBackgroundService::class.java),
        )
      }
    }

    private fun ensureChannel(context: Context) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
      val manager = context.getSystemService(NotificationManager::class.java) ?: return
      if (manager.getNotificationChannel(CHANNEL_ID) != null) return
      val channel = NotificationChannel(
        CHANNEL_ID,
        tr(R.string.atlas_background_activity_name),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = tr(R.string.atlas_background_activity_description)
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
