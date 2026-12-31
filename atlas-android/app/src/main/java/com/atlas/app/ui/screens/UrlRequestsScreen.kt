package com.atlas.app.ui.screens

import com.atlas.app.R

import com.atlas.app.tr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.AppNotification
import com.atlas.app.data.DownloadRequestDto
import com.atlas.app.ui.components.AtlasTopBar
import com.atlas.app.ui.components.ErrorBanner
import kotlinx.coroutines.delay

private fun prettyTime(raw: String?): String {
  val value = raw?.takeIf { it.isNotBlank() } ?: return tr(R.string.atlas_unknown_time_760f772d)
  return value.replace("T", " ").removeSuffix("Z")
}

@Composable
fun UrlRequestsScreen(
  vm: AtlasViewModel,
  onBack: (() -> Unit)? = null,
) {
  val notificationsLoad by vm.notifications.collectAsState()
  val requestsLoad by vm.downloadRequests.collectAsState()
  val clipboard = LocalClipboardManager.current

  LaunchedEffect(Unit) {
    while (true) {
      vm.loadNotifications()
      vm.loadDownloadRequests()
      delay(5000)
    }
  }

  Scaffold(
    topBar = {
      if (onBack != null) {
        AtlasTopBar(title = tr(R.string.atlas_notifications_753a22b2), onBack = onBack)
      }
    },
  ) { padding ->
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Column(Modifier.weight(1f)) {
            Text(
              tr(R.string.atlas_encrypted_notification_history_93c8c176),
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
            )
            Text(
              tr(R.string.atlas_stored_encrypted_on_the_server_decrypted_9669e69f),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          TextButton(onClick = {
            vm.loadNotifications()
            vm.loadDownloadRequests()
          }) { Text(tr(R.string.atlas_refresh_56e3badc)) }
        }
        Spacer(Modifier.height(8.dp))
      }

      val activeRequests = requestsLoad.data.orEmpty().filter {
        val status = it.status?.lowercase().orEmpty()
        status == "pending" || status == "processing"
      }
      if (activeRequests.isNotEmpty()) {
        item {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              "${activeRequests.size} active download${if (activeRequests.size == 1) "" else "s"}",
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
              modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { vm.stopAllActiveDownloads() }) { Text(tr(R.string.atlas_stop_all_a3a30f09)) }
          }
        }
        items(activeRequests, key = { "active-${it.id ?: it.url}" }) { request ->
          ActiveRequestCard(request = request)
        }
        item { Spacer(Modifier.height(8.dp)) }
      }

      if (notificationsLoad.loading && notificationsLoad.data == null) {
        item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
      }
      notificationsLoad.error?.let { error ->
        item { ErrorBanner(error, onRetry = { vm.loadNotifications() }) }
      }

      val notifications = notificationsLoad.data.orEmpty()
      if (notifications.isNotEmpty()) {
        item {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
          ) {
            TextButton(onClick = { vm.clearNotifications() }) { Text(tr(R.string.atlas_clear_all_c043160a)) }
          }
        }
      }
      if (notifications.isEmpty() && !notificationsLoad.loading && notificationsLoad.error == null) {
        item {
          Text(
            tr(R.string.atlas_no_notifications_yet_url_download_errors_00c861c6),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 24.dp),
          )
        }
      } else {
        items(notifications, key = { "notification-${it.id}" }) { item ->
          NotificationCard(
            notification = item,
            onCopyUrl = {
              clipboard.setText(AnnotatedString(item.url))
              vm.toast(tr(R.string.atlas_url_copied_73a9becc))
            },
            onCopyFileId = {
              clipboard.setText(AnnotatedString(item.fileId))
              vm.toast(tr(R.string.atlas_file_id_copied_018ef8dd))
            },
            onDelete = { vm.deleteNotification(item.id) },
          )
        }
      }

      item { Spacer(Modifier.height(24.dp)) }
    }
  }
}

@Composable
private fun ActiveRequestCard(request: DownloadRequestDto) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
  ) {
    Column(Modifier.padding(14.dp)) {
      Text(
        request.url?.takeIf { it.isNotBlank() } ?: tr(R.string.atlas_url_download_0edd81d2),
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(Modifier.height(4.dp))
      Text(
        tr(R.string.atlas_processing_on_server_started_0_0df9522d, prettyTime(request.created_at)),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun NotificationCard(
  notification: AppNotification,
  onCopyUrl: () -> Unit,
  onCopyFileId: () -> Unit,
  onDelete: () -> Unit,
) {
  val status = notification.status.lowercase()
  val statusLabel = when (status) {
    "success" -> tr(R.string.atlas_completed_1798b3ba)
    "failed", "error" -> tr(R.string.atlas_failed_09fef5d8)
    "cancelled", "canceled" -> tr(R.string.atlas_stopped_51e9111b)
    "pending", "processing" -> tr(R.string.atlas_processing_e63451d3)
    else -> status.ifBlank { tr(R.string.atlas_notice_5256ffff) }
  }
  val statusColor = when (status) {
    "success" -> MaterialTheme.colorScheme.primary
    "failed", "error" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
  }
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
  ) {
    Column(Modifier.padding(14.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          notification.title.ifBlank { tr(R.string.atlas_notification_c18f8f25) },
          style = MaterialTheme.typography.bodyLarge,
          fontWeight = FontWeight.Medium,
          modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.padding(horizontal = 4.dp))
        Text(
          statusLabel,
          style = MaterialTheme.typography.labelMedium,
          color = statusColor,
          fontWeight = FontWeight.SemiBold,
        )
      }
      if (notification.body.isNotBlank()) {
        Spacer(Modifier.height(4.dp))
        Text(
          notification.body,
          style = MaterialTheme.typography.bodySmall,
          color = if (status == "failed" || status == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      if (notification.url.isNotBlank()) {
        Spacer(Modifier.height(6.dp))
        Text(
          notification.url,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 3,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Spacer(Modifier.height(4.dp))
      Text(
        prettyTime(notification.createdAt),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (notification.url.isNotBlank()) {
          TextButton(onClick = onCopyUrl) { Text(tr(R.string.atlas_copy_url_1ad646dc)) }
        }
        if (notification.fileId.isNotBlank()) {
          TextButton(onClick = onCopyFileId) { Text(tr(R.string.atlas_copy_file_id_34b846c7)) }
        }
        TextButton(onClick = onDelete) { Text(tr(R.string.atlas_delete_f6fdbe48)) }
      }
    }
  }
}
