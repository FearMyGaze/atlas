package com.atlas.app.ui.screens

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
import com.atlas.app.data.DownloadRequestDto
import com.atlas.app.ui.components.AtlasTopBar
import com.atlas.app.ui.components.ErrorBanner
import kotlinx.coroutines.delay

private fun prettyTime(raw: String?): String {
  val value = raw?.takeIf { it.isNotBlank() } ?: return "unknown time"
  return value.replace("T", " ").removeSuffix("Z")
}

@Composable
fun UrlRequestsScreen(
  vm: AtlasViewModel,
  onBack: (() -> Unit)? = null,
) {
  val load by vm.downloadRequests.collectAsState()
  val clipboard = LocalClipboardManager.current

  LaunchedEffect(Unit) {
    while (true) {
      vm.loadDownloadRequests()
      delay(3000)
    }
  }

  Scaffold(
    topBar = { AtlasTopBar(title = "Notifications", onBack = onBack) },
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
              "Download notifications",
              style = MaterialTheme.typography.titleMedium,
              fontWeight = FontWeight.SemiBold,
            )
            Text(
              "URL download requests made by your account on any device, including failed attempts. Passphrases are never stored here.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          TextButton(onClick = { vm.loadDownloadRequests() }) { Text("Refresh") }
        }
        Spacer(Modifier.height(8.dp))
      }

      if (load.loading && load.data == null) {
        item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
      }
      load.error?.let { error ->
        item { ErrorBanner(error, onRetry = { vm.loadDownloadRequests() }) }
      }

      val requests = load.data.orEmpty()
      if (requests.isEmpty() && !load.loading && load.error == null) {
        item {
          Text(
            "No URL download requests yet. Use \"From URL\" on the Files screen to request a download.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 24.dp),
          )
        }
      } else {
        items(requests, key = { "url-request-${it.id ?: it.created_at ?: it.url}" }) { request ->
          UrlRequestCard(
            request = request,
            onCopyUrl = {
              clipboard.setText(AnnotatedString(request.url.orEmpty()))
              vm.toast("URL copied")
            },
            onCopyFileId = {
              clipboard.setText(AnnotatedString(request.file_id.orEmpty()))
              vm.toast("File ID copied")
            },
          )
        }
      }

      item { Spacer(Modifier.height(24.dp)) }
    }
  }
}

@Composable
private fun UrlRequestCard(
  request: DownloadRequestDto,
  onCopyUrl: () -> Unit,
  onCopyFileId: () -> Unit,
) {
  val status = request.status?.lowercase().orEmpty()
  val statusLabel = when (status) {
    "success" -> "Completed"
    "failed" -> "Failed"
    "pending" -> "Pending"
    else -> status.ifBlank { "Unknown" }
  }
  val statusColor = when (status) {
    "success" -> MaterialTheme.colorScheme.primary
    "failed" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
  }
  val url = request.url.orEmpty()
  val fileName = request.file_name?.takeIf { it.isNotBlank() }
  val title = fileName ?: url.ifBlank { "URL request" }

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
          title,
          style = MaterialTheme.typography.bodyLarge,
          fontWeight = FontWeight.Medium,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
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
      if (fileName != null && url.isNotBlank()) {
        Spacer(Modifier.height(4.dp))
        Text(
          url,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 3,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Spacer(Modifier.height(6.dp))
      Text(
        "Requested ${prettyTime(request.created_at)}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      val format = request.format?.takeIf { it.isNotBlank() }
      if (format != null) {
        Text(
          "Format: $format",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      val fileId = request.file_id?.takeIf { it.isNotBlank() }
      if (fileId != null) {
        Text(
          "File ID: $fileId",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      val errorCode = request.error_code?.takeIf { it.isNotBlank() }
      val errorMessage = request.error_message?.takeIf { it.isNotBlank() }
      if (errorCode != null || errorMessage != null) {
        Spacer(Modifier.height(6.dp))
        Text(
          listOfNotNull(errorCode, errorMessage).joinToString(": "),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.error,
        )
      }
      Spacer(Modifier.height(4.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (url.isNotBlank()) {
          TextButton(onClick = onCopyUrl) { Text("Copy URL") }
        }
        if (fileId != null) {
          TextButton(onClick = onCopyFileId) { Text("Copy file ID") }
        }
      }
    }
  }
}
