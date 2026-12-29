package com.atlas.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.FolderDto
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.QuotaDto
import com.atlas.app.data.StoredFile
import com.atlas.app.data.formatBytes
import com.atlas.app.data.isPlayableMedia
import com.atlas.app.ui.components.ClickableCard
import com.atlas.app.ui.components.ConfirmDialog
import com.atlas.app.ui.components.CreateShareLinkDialog
import com.atlas.app.ui.components.DownloadRequest
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.FileAction
import com.atlas.app.ui.components.FileRow
import com.atlas.app.ui.components.FolderShareDialog
import com.atlas.app.ui.components.FormDialog
import com.atlas.app.ui.components.LabelBadge
import com.atlas.app.ui.components.NewFolderDialog
import com.atlas.app.ui.components.PassphraseDialog
import com.atlas.app.ui.components.QuotaCard
import com.atlas.app.ui.components.RenameFolderDialog
import com.atlas.app.ui.components.ShareCreatedDialog
import com.atlas.app.ui.components.UrlDownloadDialog
import com.atlas.app.ui.components.rememberDownloadLauncher

data class ShareTarget(val resourceType: String, val resourceId: String, val label: String)

@Composable
fun FilesScreen(
  vm: AtlasViewModel,
  onOpenFolder: (FolderDto) -> Unit,
  onOpenPublic: (String) -> Unit,
  onPlay: (PlaybackRequest) -> Unit,
) {
  val state by vm.state.collectAsState()
  val foldersLoad by vm.folders.collectAsState()
  val remoteFilesLoad by vm.remoteFiles.collectAsState()
  val uploads by vm.uploads.collectAsState()

  var showUrlDialog by remember { mutableStateOf(false) }
  var showNewFolderDialog by remember { mutableStateOf(false) }
  var renameTarget by remember { mutableStateOf<FolderDto?>(null) }
  var deleteFolderTarget by remember { mutableStateOf<FolderDto?>(null) }
  var folderShareTarget by remember { mutableStateOf<FolderDto?>(null) }
  var shareTarget by remember { mutableStateOf<ShareTarget?>(null) }
  var createdToken by remember { mutableStateOf<String?>(null) }
  var deleteFileTarget by remember { mutableStateOf<Pair<StoredFile, com.atlas.app.data.FileDto>?>(null) }
  var passphraseRequest by remember { mutableStateOf<DownloadRequest?>(null) }
  var playPassphraseRequest by remember { mutableStateOf<PlaybackRequest?>(null) }
  var revealFile by remember { mutableStateOf<StoredFile?>(null) }
  var showOpenById by remember { mutableStateOf(false) }
  val clipboard = LocalClipboardManager.current

  val downloadLauncher = rememberDownloadLauncher(vm)
  val uploadLauncher = rememberLauncherForActivityResult(
    ActivityResultContracts.OpenMultipleDocuments(),
  ) { uris ->
    if (uris.isNotEmpty()) vm.uploadUris(uris)
  }

  LaunchedEffect(Unit) {
    vm.loadFolders()
    vm.loadRemoteFiles()
    vm.refreshAccountQuietly()
  }

  fun startDownload(fileId: String, dto: com.atlas.app.data.FileDto?, name: String, passphrase: String?) {
    val request = DownloadRequest(
      fileId = fileId,
      dto = dto,
      label = name,
      suggestedName = vm.repository.sanitizeSuggestedName(name),
      passphrase = passphrase,
    )
    if (passphrase == null && vm.repository.needsPassphraseBeforeDownload(fileId, dto)) {
      passphraseRequest = request
    } else {
      downloadLauncher(request)
    }
  }

  fun startPlayback(stored: StoredFile, dto: com.atlas.app.data.FileDto, passphrase: String? = null) {
    val request = PlaybackRequest(
      fileId = stored.fileId,
      dto = dto,
      name = stored.name,
      mimeType = stored.mimeType,
      fileType = stored.fileType,
      passphrase = passphrase,
      sizeHint = stored.plaintextSize,
    )
    if (passphrase == null && vm.repository.needsPassphraseBeforeDownload(stored.fileId, dto)) {
      playPassphraseRequest = request
    } else {
      onPlay(request)
    }
  }

  val currentUserId = state.auth?.user?.id
  fun isOwnFile(file: StoredFile): Boolean =
    file.ownerId.isNullOrBlank() || currentUserId == null || file.ownerId == currentUserId
  val readyLocal = state.localFiles.filter {
    it.status != "deleted" && isOwnFile(it) && it.folderId.isNullOrBlank()
  }
  val deletedLocal = state.localFiles.filter { it.status == "deleted" && isOwnFile(it) }

  LazyColumn(
    modifier = Modifier.fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
  ) {
    item {
      QuotaCard(state.auth?.quota ?: QuotaDto())
      Spacer(Modifier.height(10.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Button(
          onClick = { uploadLauncher.launch(arrayOf("*/*")) },
          modifier = Modifier.weight(1f),
          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
        ) { Text("Upload") }
        OutlinedButton(
          onClick = { showUrlDialog = true },
          modifier = Modifier.weight(1f),
          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
        ) { Text("From URL") }
        OutlinedButton(
          onClick = { showNewFolderDialog = true },
          modifier = Modifier.weight(1f),
          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
        ) { Text("New folder") }
      }
      Spacer(Modifier.height(8.dp))
    }

    if (uploads.isNotEmpty()) {
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text("Transfers", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
          TextButton(onClick = { vm.clearFinishedUploads() }) { Text("Clear finished") }
        }
      }
      items(uploads, key = { "upload-${it.id}" }) { item ->
        UploadRow(item, onDismiss = { vm.dismissUpload(item.id) })
      }
    }

    item {
      Spacer(Modifier.height(8.dp))
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text("Folders", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        TextButton(onClick = { vm.loadFolders() }) { Text("Refresh") }
      }
    }

    val folderError = foldersLoad.error
    when {
      foldersLoad.loading && foldersLoad.data == null -> item {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
      }
      folderError != null -> item {
        ErrorBanner(folderError, onRetry = { vm.loadFolders() })
      }
      else -> {
        val folders = foldersLoad.data.orEmpty()
        if (folders.isEmpty()) {
          item {
            Text(
              "No folders yet. Create one to organize your files.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(vertical = 8.dp),
            )
          }
        } else {
          items(folders, key = { "folder-${it.id}" }) { folder ->
            FolderCard(
              folder = folder,
              onOpen = { onOpenFolder(folder) },
              onShareLink = { shareTarget = ShareTarget("folder", folder.id.orEmpty(), folder.displayName()) },
              onRename = { renameTarget = folder },
              onDelete = { deleteFolderTarget = folder },
              onShareUser = { folderShareTarget = folder },
            )
          }
        }
      }
    }

    item {
      Spacer(Modifier.height(12.dp))
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text("My Files", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        TextButton(onClick = {
          vm.loadFolders()
          vm.loadRemoteFiles()
        }) { Text("Refresh") }
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        TextButton(onClick = { showOpenById = true }) { Text("Open by ID") }
      }
      Spacer(Modifier.height(4.dp))
    }
    if (remoteFilesLoad.loading) {
      item {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(4.dp))
      }
    }
    remoteFilesLoad.error?.let { error ->
      item { ErrorBanner(error, onRetry = { vm.loadRemoteFiles() }) }
    }
    if (readyLocal.isEmpty()) {
      item {
        Text(
          if (remoteFilesLoad.loading) {
            "Syncing your files from the server…"
          } else {
            "Files uploaded, downloaded, or synced from your account appear here. They are encrypted with a per-file passphrase; files from another device prompt for their passphrase when downloaded."
          },
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(vertical = 8.dp),
        )
      }
    } else {
      items(readyLocal, key = { "local-${it.fileId}" }) { stored ->
        val dto = stored.toFileDto()
        val subtitle = when (stored.source) {
          "url" -> "URL download • ${formatBytes(stored.plaintextSize)}"
          "server" -> "Synced from account • ${formatBytes(stored.plaintextSize)}"
          else -> "Encrypted upload • ${formatBytes(stored.plaintextSize)}"
        }
        val playable = isPlayableMedia(stored.fileType, stored.mimeType)
        FileRow(
          vm = vm,
          file = dto,
          displayName = stored.name,
          subtitle = subtitle,
          onPlay = if (playable) ({ startPlayback(stored, dto) }) else null,
          actions = buildList {
            if (playable) {
              add(FileAction("Play") { startPlayback(stored, dto) })
            }
            add(FileAction("Download") { startDownload(stored.fileId, dto, stored.name, null) })
            if (stored.passphrase.isNotBlank()) {
              add(FileAction("Show passphrase") { revealFile = stored })
            }
            add(FileAction("Share link") { shareTarget = ShareTarget("file", stored.fileId, stored.name) })
            add(FileAction("Delete") { deleteFileTarget = stored to dto })
          },
        )
      }
    }

    if (deletedLocal.isNotEmpty()) {
      item {
        Spacer(Modifier.height(12.dp))
        Text("Recently deleted", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
      }
      items(deletedLocal, key = { "deleted-${it.fileId}" }) { stored ->
        val dto = stored.toFileDto()
        FileRow(
          vm = vm,
          file = dto,
          displayName = stored.name,
          subtitle = formatBytes(stored.plaintextSize),
          deleted = true,
          actions = listOf(
            FileAction("Restore") {
              vm.perform("Restoring file", { vm.repository.restoreFile(stored.fileId) }) {
                vm.toast("File restored")
              }
            },
          ),
        )
      }
    }

    item { Spacer(Modifier.height(24.dp)) }
  }

  if (showUrlDialog) {
    UrlDownloadDialog(vm = vm, onDismiss = { showUrlDialog = false })
  }
  if (showNewFolderDialog) {
    NewFolderDialog(
      vm = vm,
      parentId = null,
      onDismiss = { showNewFolderDialog = false },
      onDone = { vm.loadFolders() },
    )
  }
  renameTarget?.let { folder ->
    RenameFolderDialog(
      vm = vm,
      folder = folder,
      onDismiss = { renameTarget = null },
      onDone = { vm.loadFolders() },
    )
  }
  deleteFolderTarget?.let { folder ->
    ConfirmDialog(
      title = "Delete folder?",
      message = "Delete \"${folder.displayName()}\" and all its contents? This cannot be undone from this screen.",
      confirmLabel = "Delete",
      destructive = true,
      onDismiss = { deleteFolderTarget = null },
      onConfirm = {
        deleteFolderTarget = null
        vm.perform("Deleting folder", { vm.repository.deleteFolder(folder.id.orEmpty()) }) {
          vm.toast("Folder deleted")
          vm.loadFolders()
        }
      },
    )
  }
  folderShareTarget?.let { folder ->
    FolderShareDialog(vm = vm, folderId = folder.id.orEmpty(), onDismiss = { folderShareTarget = null })
  }
  shareTarget?.let { target ->
    CreateShareLinkDialog(
      vm = vm,
      resourceType = target.resourceType,
      resourceId = target.resourceId,
      label = target.label,
      onDismiss = { shareTarget = null },
      onCreated = { token -> createdToken = token },
    )
  }
  createdToken?.let { token ->
    ShareCreatedDialog(
      token = token,
      onDismiss = { createdToken = null },
      onOpen = {
        createdToken = null
        onOpenPublic(token)
      },
    )
  }
  deleteFileTarget?.let { (stored, dto) ->
    ConfirmDialog(
      title = "Delete file?",
      message = "Move \"${stored.name}\" to deleted files? You can restore it later.",
      confirmLabel = "Delete",
      destructive = true,
      onDismiss = { deleteFileTarget = null },
      onConfirm = {
        deleteFileTarget = null
        vm.perform("Deleting file", { vm.repository.deleteFile(stored.fileId, dto) }) {
          vm.toast("File deleted")
        }
      },
    )
  }
  passphraseRequest?.let { request ->
    PassphraseDialog(
      title = "Enter passphrase",
      message = "This file is encrypted. Enter its passphrase to decrypt it on this device.",
      onDismiss = { passphraseRequest = null },
      onConfirm = { passphrase ->
        val req = request.copy(passphrase = passphrase)
        passphraseRequest = null
        downloadLauncher(req)
      },
    )
  }
  playPassphraseRequest?.let { request ->
    PassphraseDialog(
      title = "Enter passphrase",
      message = "This file is encrypted. Enter its passphrase to decrypt and play it on this device.",
      onDismiss = { playPassphraseRequest = null },
      onConfirm = { passphrase ->
        val req = request.copy(passphrase = passphrase)
        playPassphraseRequest = null
        onPlay(req)
      },
    )
  }
  if (showOpenById) {
    OpenFileByIdDialog(
      vm = vm,
      onDismiss = { showOpenById = false },
      onOpen = { fileId, passphrase ->
        showOpenById = false
        downloadLauncher(
          DownloadRequest(
            fileId = fileId,
            dto = null,
            label = "file-$fileId",
            suggestedName = "file-$fileId.bin",
            passphrase = passphrase,
          ),
        )
      },
    )
  }
  revealFile?.let { stored ->
    AlertDialog(
      onDismissRequest = { revealFile = null },
      title = { Text("File passphrase") },
      text = {
        Column {
          Text(stored.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
          Spacer(Modifier.height(8.dp))
          Text("Passphrase", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
          Text(stored.passphrase, style = MaterialTheme.typography.bodyMedium)
          Spacer(Modifier.height(8.dp))
          Text("Salt (hex)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
          Text(stored.saltHex, style = MaterialTheme.typography.bodySmall)
          Spacer(Modifier.height(8.dp))
          Text(
            "Keep this passphrase safe. Without it the file cannot be decrypted.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      },
      confirmButton = {
        TextButton(onClick = { revealFile = null }) { Text("Close") }
      },
      dismissButton = {
        Row {
          TextButton(onClick = {
            clipboard.setText(AnnotatedString(stored.passphrase))
            vm.toast("Passphrase copied")
          }) { Text("Copy passphrase") }
          TextButton(onClick = {
            clipboard.setText(AnnotatedString(stored.saltHex))
            vm.toast("Salt copied")
          }) { Text("Copy salt") }
        }
      },
    )
  }
}

@Composable
private fun OpenFileByIdDialog(
  vm: AtlasViewModel,
  onDismiss: () -> Unit,
  onOpen: (String, String?) -> Unit,
) {
  var fileId by remember { mutableStateOf("") }
  var passphrase by remember { mutableStateOf("") }
  FormDialog(
    title = "Open file by ID",
    confirmLabel = "Download",
    confirmEnabled = fileId.isNotBlank(),
    onDismiss = onDismiss,
    onConfirm = {
      val id = fileId.trim()
      if (id.isNotEmpty()) onOpen(id, passphrase.takeIf { it.isNotBlank() })
    },
  ) {
    OutlinedTextField(
      value = fileId,
      onValueChange = { fileId = it },
      label = { Text("File ID") },
      singleLine = true,
      modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
      value = passphrase,
      onValueChange = { passphrase = it },
      label = { Text("Passphrase (optional)") },
      supportingText = { Text("Leave blank for unencrypted files") },
      singleLine = true,
      modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(4.dp))
    Text(
      "Downloads the file directly by ID, decrypting locally when a passphrase is supplied or remembered on this device.",
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun UploadRow(item: com.atlas.app.UploadProgress, onDismiss: () -> Unit) {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Text(item.name, maxLines = 1, style = MaterialTheme.typography.bodyMedium)
        val detail = if (item.total > 0) {
          "${item.phase} • ${formatBytes(item.uploaded)} / ${formatBytes(item.total)}"
        } else item.phase
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      if (item.done) {
        TextButton(onClick = onDismiss) { Text("Dismiss") }
      }
    }
    if (!item.done) {
      Spacer(Modifier.height(4.dp))
      if (item.total > 0) {
        LinearProgressIndicator(
          progress = { (item.uploaded.toFloat() / item.total.toFloat()).coerceIn(0f, 1f) },
          modifier = Modifier.fillMaxWidth(),
        )
      } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
      }
    }
  }
}

@Composable
fun FolderCard(
  folder: FolderDto,
  onOpen: () -> Unit,
  onShareLink: (() -> Unit)? = null,
  onRename: (() -> Unit)? = null,
  onDelete: (() -> Unit)? = null,
  onShareUser: (() -> Unit)? = null,
) {
  var menuOpen by remember { mutableStateOf(false) }
  ClickableCard(onClick = onOpen) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      LabelBadge("DIR")
      Spacer(Modifier.width(12.dp))
      Column(Modifier.weight(1f)) {
        Text(folder.displayName(), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        Text("Folder", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      if (onShareLink != null || onRename != null || onDelete != null || onShareUser != null) {
        Box {
          IconButton(onClick = { menuOpen = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = "Folder actions")
          }
          DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (onShareLink != null) {
              DropdownMenuItem(
                text = { Text("Create share link") },
                onClick = { menuOpen = false; onShareLink() },
              )
            }
            if (onShareUser != null) {
              DropdownMenuItem(
                text = { Text("Share with user") },
                onClick = { menuOpen = false; onShareUser() },
              )
            }
            if (onRename != null) {
              DropdownMenuItem(
                text = { Text("Rename") },
                onClick = { menuOpen = false; onRename() },
              )
            }
            if (onDelete != null) {
              DropdownMenuItem(
                text = { Text("Delete") },
                onClick = { menuOpen = false; onDelete() },
              )
            }
          }
        }
      }
    }
  }
}
