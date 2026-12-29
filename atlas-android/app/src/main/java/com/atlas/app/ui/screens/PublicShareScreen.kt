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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.FileDto
import com.atlas.app.data.FolderDto
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.PublicShareProbe
import com.atlas.app.data.ShareAccessResponse
import com.atlas.app.data.formatBytes
import com.atlas.app.data.isPlayableMedia
import com.atlas.app.ui.components.AtlasTopBar
import com.atlas.app.ui.components.DownloadRequest
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.FileRow
import com.atlas.app.ui.components.LabelBadge
import com.atlas.app.ui.components.rememberDownloadLauncher

private fun suggestedFileName(mime: String): String {
  val ext = when (mime.lowercase()) {
    "image/jpeg" -> ".jpg"
    "image/png" -> ".png"
    "image/webp" -> ".webp"
    "image/gif" -> ".gif"
    "video/mp4" -> ".mp4"
    "video/webm" -> ".webm"
    "audio/mpeg", "audio/mp3" -> ".mp3"
    "audio/wav" -> ".wav"
    "audio/ogg" -> ".ogg"
    "application/pdf" -> ".pdf"
    "text/plain" -> ".txt"
    else -> ".bin"
  }
  return "shared-file$ext"
}

@Composable
fun PublicShareScreen(
  vm: AtlasViewModel,
  token: String,
  onBack: () -> Unit,
  onPlay: (PlaybackRequest) -> Unit,
) {
  val load by vm.publicShare.collectAsState()
  val loadedToken by vm.publicShareToken.collectAsState()
  var passphrase by remember { mutableStateOf("") }
  val downloadLauncher = rememberDownloadLauncher(vm, publicToken = token)

  LaunchedEffect(token) {
    vm.loadPublicShare(token)
  }

  val data = if (loadedToken == token) load.data else null
  val error = if (loadedToken == token) load.error else null
  val loading = loadedToken != token || load.loading

  Scaffold(
    topBar = { AtlasTopBar(title = "Shared link", onBack = onBack) },
  ) { padding ->
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
      item {
        Text(
          "Token: $token",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
      }
      when {
        loading && data == null -> item {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        error != null -> item {
          ErrorBanner(error, onRetry = { vm.loadPublicShare(token) })
        }
        data is PublicShareProbe.File -> item {
          val file = data
          Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
          ) {
            Column(Modifier.padding(16.dp)) {
              Text("Shared file", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
              Spacer(Modifier.height(6.dp))
              Text(file.mimeType, style = MaterialTheme.typography.bodyMedium)
              file.size?.let {
                Text(formatBytes(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              }
              Spacer(Modifier.height(12.dp))
              OutlinedTextField(
                value = passphrase,
                onValueChange = { passphrase = it },
                label = { Text("Passphrase (if encrypted)") },
                supportingText = { Text("Required for Atlas v2 / legacy encrypted files") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
              )
              Spacer(Modifier.height(12.dp))
              val playable = isPlayableMedia(null, file.mimeType)
              if (playable) {
                val playNow = {
                  val mime = file.mimeType
                  val type = if (mime.lowercase().startsWith("video/")) "video" else "audio"
                  val name = suggestedFileName(mime)
                  onPlay(
                    PlaybackRequest(
                      fileId = "",
                      publicToken = token,
                      name = name,
                      mimeType = mime,
                      fileType = type,
                      passphrase = passphrase.takeIf { it.isNotBlank() },
                      sizeHint = file.size,
                    ),
                  )
                }
                Button(
                  onClick = playNow,
                  modifier = Modifier.fillMaxWidth(),
                ) { Text("Play in app") }
                Spacer(Modifier.height(8.dp))
              }
              Button(
                onClick = {
                  val name = suggestedFileName(file.mimeType)
                  downloadLauncher(
                    DownloadRequest(
                      fileId = "",
                      dto = null,
                      label = name,
                      suggestedName = name,
                      passphrase = passphrase.takeIf { it.isNotBlank() },
                    ),
                  )
                },
                modifier = Modifier.fillMaxWidth(),
              ) { Text("Download & decrypt") }
              Spacer(Modifier.height(8.dp))
              Text(
                "The file is decrypted locally. If you leave the passphrase blank, unencrypted shares are saved as-is and encrypted shares will ask for a passphrase.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
        data is PublicShareProbe.Folder -> {
          val response: ShareAccessResponse = data.data
          item {
            Text(
              response.folder?.displayName() ?: "Shared folder",
              style = MaterialTheme.typography.titleLarge,
              fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
              "Folder share links expose the folder listing. Downloading individual files inside a shared folder is not available through the public share endpoint.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
          }
          val folders = response.folders.orEmpty()
          val files = response.files.orEmpty()
          if (folders.isNotEmpty()) {
            item {
              Text("Folders", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            items(folders, key = { "pub-folder-${it.id}" }) { folder ->
              Card(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
              ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                  LabelBadge("DIR")
                  Spacer(Modifier.width(12.dp))
                  Text(folder.displayName(), style = MaterialTheme.typography.bodyLarge)
                }
              }
            }
          }
          if (files.isNotEmpty()) {
            item {
              Spacer(Modifier.height(8.dp))
              Text("Files", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            items(files, key = { "pub-file-${it.id}" }) { file ->
              FileRow(vm = vm, file = file, actions = emptyList())
            }
          }
          if (folders.isEmpty() && files.isEmpty()) {
            item {
              Text(
                "This shared folder is empty.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp),
              )
            }
          }
        }
        data is PublicShareProbe.Metadata -> item {
          val response = data.data
          Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
          ) {
            Column(Modifier.padding(16.dp)) {
              Text("Share details", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
              Spacer(Modifier.height(8.dp))
              Text("Type: ${response.resource_type ?: response.share?.resource_type ?: "unknown"}")
              Text("Permission: ${response.permission ?: response.share?.permission ?: "unknown"}")
              Text("Resource ID: ${response.resource_id ?: response.share?.resource_id ?: "unknown"}")
              response.share?.expires_at?.takeIf { it.isNotBlank() }?.let {
                Text("Expires: $it")
              }
              Spacer(Modifier.height(8.dp))
              Text(
                "This share link does not provide a direct file stream.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      }
      item { Spacer(Modifier.height(24.dp)) }
    }
  }
}
