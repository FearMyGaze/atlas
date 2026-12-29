package com.atlas.app.ui.screens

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.atlas.app.data.FileDto
import com.atlas.app.data.FolderDto
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.formatBytes
import com.atlas.app.data.isPlayableMedia
import com.atlas.app.ui.components.AtlasTopBar
import com.atlas.app.ui.components.ConfirmDialog
import com.atlas.app.ui.components.CreateShareLinkDialog
import com.atlas.app.ui.components.DownloadRequest
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.FileAction
import com.atlas.app.ui.components.FileRow
import com.atlas.app.ui.components.FolderShareDialog
import com.atlas.app.ui.components.NewFolderDialog
import com.atlas.app.ui.components.PassphraseDialog
import com.atlas.app.ui.components.RenameFolderDialog
import com.atlas.app.ui.components.ShareCreatedDialog
import com.atlas.app.ui.components.rememberDownloadLauncher

@Composable
fun FolderScreen(
  vm: AtlasViewModel,
  folderId: String,
  folderName: String,
  shared: Boolean,
  onBack: () -> Unit,
  onOpenFolder: (FolderDto, Boolean) -> Unit,
  onOpenPublic: (String) -> Unit,
  onPlay: (PlaybackRequest) -> Unit,
) {
  val contentsLoad by vm.folderContents.collectAsState()
  val loadedId by vm.folderContentsId.collectAsState()

  var showNewSubfolder by remember { mutableStateOf(false) }
  var showRename by remember { mutableStateOf(false) }
  var showShareUser by remember { mutableStateOf(false) }
  var showDelete by remember { mutableStateOf(false) }
  var menuOpen by remember { mutableStateOf(false) }
  var shareTarget by remember { mutableStateOf<ShareTarget?>(null) }
  var createdToken by remember { mutableStateOf<String?>(null) }
  var deleteFileTarget by remember { mutableStateOf<FileDto?>(null) }
  var passphraseRequest by remember { mutableStateOf<DownloadRequest?>(null) }
  var playPassphraseRequest by remember { mutableStateOf<PlaybackRequest?>(null) }

  val downloadLauncher = rememberDownloadLauncher(vm)

  LaunchedEffect(folderId) {
    vm.loadFolder(folderId)
  }

  val data = if (loadedId == folderId) contentsLoad.data else null
  val loading = loadedId != folderId || contentsLoad.loading
  val error = if (loadedId == folderId) contentsLoad.error else null
  val currentFolder: FolderDto = data?.folder ?: FolderDto(id = folderId, name = folderName)
  val ownerActions = !shared

  fun startDownload(dto: FileDto, name: String) {
    val request = DownloadRequest(
      fileId = dto.id.orEmpty(),
      dto = dto,
      label = name,
      suggestedName = vm.repository.sanitizeSuggestedName(name),
      passphrase = null,
    )
    if (vm.repository.needsPassphraseBeforeDownload(request.fileId, dto)) {
      passphraseRequest = request
    } else {
      downloadLauncher(request)
    }
  }

  fun startPlayback(dto: FileDto, name: String, passphrase: String? = null) {
    val request = PlaybackRequest(
      fileId = dto.id.orEmpty(),
      dto = dto,
      name = name,
      mimeType = dto.mime_type ?: "application/octet-stream",
      fileType = dto.file_type ?: "other",
      passphrase = passphrase,
      sizeHint = dto.size,
    )
    if (passphrase == null && vm.repository.needsPassphraseBeforeDownload(request.fileId, dto)) {
      playPassphraseRequest = request
    } else {
      onPlay(request)
    }
  }

  Scaffold(
    topBar = {
      AtlasTopBar(
        title = currentFolder.displayName(),
        onBack = onBack,
        actions = {
          if (ownerActions) {
            Box {
              IconButton(onClick = { menuOpen = true }) {
                Icon(Icons.Default.MoreVert, contentDescription = "Folder actions")
              }
              DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                  text = { Text("Rename") },
                  onClick = { menuOpen = false; showRename = true },
                )
                DropdownMenuItem(
                  text = { Text("Share with user") },
                  onClick = { menuOpen = false; showShareUser = true },
                )
                DropdownMenuItem(
                  text = { Text("Create share link") },
                  onClick = {
                    menuOpen = false
                    shareTarget = ShareTarget("folder", folderId, currentFolder.displayName())
                  },
                )
                DropdownMenuItem(
                  text = { Text("Delete folder") },
                  onClick = { menuOpen = false; showDelete = true },
                )
              }
            }
          }
        },
      )
    },
  ) { padding ->
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
      if (shared) {
        item {
          Text(
            "Shared folder (view-only metadata). File downloads inside folders shared by another user are not exposed by the server API.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp),
          )
        }
      }
      if (ownerActions) {
        item {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedButton(
              onClick = { showNewSubfolder = true },
              modifier = Modifier.weight(1f),
            ) { Text("New subfolder") }
            OutlinedButton(
              onClick = {
                shareTarget = ShareTarget("folder", folderId, currentFolder.displayName())
              },
              modifier = Modifier.weight(1f),
            ) { Text("Share link") }
          }
          Spacer(Modifier.height(8.dp))
        }
      }

      when {
        loading && data == null -> item {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        error != null -> item {
          ErrorBanner(error, onRetry = { vm.loadFolder(folderId) })
        }
        else -> {
          val folders = data?.folders.orEmpty()
          val files = data?.files.orEmpty()
          if (folders.isNotEmpty()) {
            item {
              Text("Folders", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            items(folders, key = { "subfolder-${it.id}" }) { folder ->
              FolderCard(
                folder = folder,
                onOpen = { onOpenFolder(folder, shared) },
              )
            }
            item { Spacer(Modifier.height(8.dp)) }
          }
          if (files.isNotEmpty()) {
            item {
              Text("Files", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            items(files, key = { "file-${it.id}" }) { file ->
              val name = file.displayName()
              val playable = ownerActions && isPlayableMedia(file.file_type, file.mime_type)
              val actions = buildList {
                if (ownerActions) {
                  if (playable) {
                    add(FileAction("Play") { startPlayback(file, name) })
                  }
                  add(FileAction("Download") { startDownload(file, name) })
                  add(FileAction("Share link") {
                    shareTarget = ShareTarget("file", file.id.orEmpty(), name)
                  })
                  add(FileAction("Delete") { deleteFileTarget = file })
                }
              }
              FileRow(
                vm = vm,
                file = file,
                actions = actions,
                onPlay = if (playable) ({ startPlayback(file, name) }) else null,
              )
            }
          }
          if (folders.isEmpty() && files.isEmpty()) {
            item {
              Text(
                "This folder is empty.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 24.dp),
              )
            }
          }
        }
      }
      item { Spacer(Modifier.height(24.dp)) }
    }
  }

  if (showNewSubfolder) {
    NewFolderDialog(
      vm = vm,
      parentId = folderId,
      onDismiss = { showNewSubfolder = false },
      onDone = { vm.loadFolder(folderId) },
    )
  }
  if (showRename) {
    RenameFolderDialog(
      vm = vm,
      folder = currentFolder,
      onDismiss = { showRename = false },
      onDone = { vm.loadFolder(folderId) },
    )
  }
  if (showShareUser) {
    FolderShareDialog(vm = vm, folderId = folderId, onDismiss = { showShareUser = false })
  }
  if (showDelete) {
    ConfirmDialog(
      title = "Delete folder?",
      message = "Delete \"${currentFolder.displayName()}\" and all its contents?",
      confirmLabel = "Delete",
      destructive = true,
      onDismiss = { showDelete = false },
      onConfirm = {
        showDelete = false
        vm.perform("Deleting folder", { vm.repository.deleteFolder(folderId) }) {
          vm.toast("Folder deleted")
          onBack()
        }
      },
    )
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
  deleteFileTarget?.let { file ->
    ConfirmDialog(
      title = "Delete file?",
      message = "Delete \"${file.displayName()}\"? The file moves to recently deleted.",
      confirmLabel = "Delete",
      destructive = true,
      onDismiss = { deleteFileTarget = null },
      onConfirm = {
        val target = file
        deleteFileTarget = null
        vm.perform("Deleting file", { vm.repository.deleteFile(target.id.orEmpty(), target) }) {
          vm.toast("File deleted")
          vm.loadFolder(folderId)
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
}
