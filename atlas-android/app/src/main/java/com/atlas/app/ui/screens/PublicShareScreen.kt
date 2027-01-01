package com.atlas.app.ui.screens

import com.atlas.app.R

import com.atlas.app.tr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.FileDto
import com.atlas.app.data.FolderDto
import com.atlas.app.data.PublicShareProbe
import com.atlas.app.data.ShareAccessResponse
import com.atlas.app.data.formatBytes
import com.atlas.app.data.isPlayableMedia
import com.atlas.app.ui.components.AtlasTopBar
import com.atlas.app.ui.components.DownloadRequest
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.FileRow
import com.atlas.app.ui.components.PasswordField
import com.atlas.app.ui.components.compareFoldersFirst
import com.atlas.app.ui.components.rememberDownloadLauncher

sealed interface ShareEntry {
  val sortKey: String?
  data class Folder(val folder: FolderDto) : ShareEntry {
    override val sortKey: String? get() = folder.created_at
  }
  data class File(val file: FileDto) : ShareEntry {
    override val sortKey: String? get() = file.created_at
  }
}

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
  return "shared-file${ext}"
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

  fun LazyGridScope.fullItem(content: @Composable () -> Unit) {
    item(span = { GridItemSpan(maxLineSpan) }) { content() }
  }

  Scaffold(
    topBar = { AtlasTopBar(title = tr(R.string.atlas_shared_link_2865821a), onBack = onBack) },
  ) { padding ->
    LazyVerticalGrid(
      columns = GridCells.Fixed(2),
      modifier = Modifier
        .fillMaxSize()
        .padding(padding),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      fullItem {
        Text(
          tr(R.string.atlas_token_0_b1baa23d, token),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      when {
        loading && data == null -> fullItem {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        error != null -> fullItem {
          ErrorBanner(error, onRetry = { vm.loadPublicShare(token) })
        }
        data is PublicShareProbe.File -> fullItem {
          val file = data
          Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
          ) {
            Column(Modifier.padding(16.dp)) {
              Text(tr(R.string.atlas_shared_file_d3b624c2), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
              Spacer(Modifier.height(6.dp))
              Text(file.mimeType, style = MaterialTheme.typography.bodyMedium)
              file.size?.let {
                Text(formatBytes(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              }
              Spacer(Modifier.height(12.dp))
              PasswordField(
                value = passphrase,
                onValueChange = { passphrase = it },
                label = tr(R.string.atlas_passphrase_if_encrypted_2c5adb6e),
                supportingText = tr(R.string.atlas_required_for_atlas_v2_encrypted_files_29d51c47),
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
                ) { Text(tr(R.string.atlas_play_in_app_526dd693)) }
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
              ) { Text(tr(R.string.atlas_download_decrypt_19e767bb)) }
              Spacer(Modifier.height(8.dp))
              Text(
                tr(R.string.atlas_the_file_is_decrypted_locally_if_you_lea_7e32cc60),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
        data is PublicShareProbe.Folder -> {
          val response: ShareAccessResponse = data.data
          fullItem {
            Text(
              response.folder?.displayName() ?: tr(R.string.atlas_shared_folder_afaab5dd),
              style = MaterialTheme.typography.titleLarge,
              fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
              tr(R.string.atlas_folder_share_links_expose_the_folder_lis_b8d1e62c),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
          }
          val folders = response.folders.orEmpty()
          val files = response.files.orEmpty()
          val entries: List<ShareEntry> = buildList {
            folders.forEach { add(ShareEntry.Folder(it)) }
            files.forEach { add(ShareEntry.File(it)) }
          }.sortedWith { a, b ->
            compareFoldersFirst(
              aIsFolder = a is ShareEntry.Folder,
              aCreatedAt = a.sortKey,
              bIsFolder = b is ShareEntry.Folder,
              bCreatedAt = b.sortKey,
            )
          }
          if (entries.isEmpty()) {
            fullItem {
              Text(
                tr(R.string.atlas_this_shared_folder_is_empty_4b6387d7),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 16.dp),
              )
            }
          } else {
            items(
              entries,
              key = { entry ->
                when (entry) {
                  is ShareEntry.Folder -> "pub-folder-${entry.folder.id}"
                  is ShareEntry.File -> "pub-file-${entry.file.id}"
                }
              },
            ) { entry ->
              when (entry) {
                is ShareEntry.Folder -> FolderCard(folder = entry.folder, compact = true, onOpen = {})
                is ShareEntry.File -> FileRow(vm = vm, file = entry.file, compact = true)
              }
            }
          }
        }
        data is PublicShareProbe.Metadata -> fullItem {
          val response = data.data
          Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
          ) {
            Column(Modifier.padding(16.dp)) {
              Text(tr(R.string.atlas_share_details_981b8e15), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
              Spacer(Modifier.height(8.dp))
              Text(tr(R.string.atlas_type_0_5416139f, response.resource_type ?: response.share?.resource_type ?: tr(R.string.atlas_unknown_50d8b4a9)))
              Text(tr(R.string.atlas_permission_0_8d816e7c, response.permission ?: response.share?.permission ?: tr(R.string.atlas_unknown_50d8b4a9)))
              Text(tr(R.string.atlas_resource_id_0_b53cb279, response.resource_id ?: response.share?.resource_id ?: tr(R.string.atlas_unknown_50d8b4a9)))
              response.share?.expires_at?.takeIf { it.isNotBlank() }?.let {
                Text(tr(R.string.atlas_expires_0_6e7cb6e3, it))
              }
              Spacer(Modifier.height(8.dp))
              Text(
                tr(R.string.atlas_this_share_link_does_not_provide_a_direc_1db7195b),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      }
      fullItem { Spacer(Modifier.height(104.dp)) }
    }
  }
}
