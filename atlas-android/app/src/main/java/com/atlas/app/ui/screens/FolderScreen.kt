package com.atlas.app.ui.screens

import com.atlas.app.R

import com.atlas.app.tr

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.DisposableEffect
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
import com.atlas.app.data.FileDto
import com.atlas.app.data.FolderDto
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.formatBytes
import com.atlas.app.data.isPlayableMedia
import com.atlas.app.ui.components.AtlasTopBar
import com.atlas.app.ui.components.BottomSelectionState
import com.atlas.app.ui.components.ConfirmDialog
import com.atlas.app.ui.components.CreateShareLinkDialog
import com.atlas.app.ui.components.DownloadRequest
import com.atlas.app.ui.components.EmptyState
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.flattenFolderOptions
import com.atlas.app.ui.components.FileAction
import com.atlas.app.ui.components.FileRow
import com.atlas.app.ui.components.FolderShareDialog
import com.atlas.app.ui.components.NewFolderDialog
import com.atlas.app.ui.components.PassphraseDialog
import com.atlas.app.ui.components.RenameFolderDialog
import com.atlas.app.ui.components.SelectionBottomBar
import com.atlas.app.ui.components.ShareCreatedDialog
import com.atlas.app.ui.components.compareFoldersFirst
import com.atlas.app.ui.components.rememberDownloadLauncher

sealed interface Entry {
  val sortKey: String?
  data class SubFolder(val folder: FolderDto) : Entry {
    override val sortKey: String? get() = folder.created_at
  }
  data class ChildFile(val file: FileDto) : Entry {
    override val sortKey: String? get() = file.created_at
  }
}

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
  listState: LazyGridState = rememberLazyGridState(),
  onSelectionBarChange: (BottomSelectionState?) -> Unit = {},
) {
  val contentsLoad by vm.folderContents.collectAsState()
  val loadedId by vm.folderContentsId.collectAsState()
  val foldersLoad by vm.folders.collectAsState()
  val clipboard = LocalClipboardManager.current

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
  var selectedFileIds by remember { mutableStateOf(setOf<String>()) }
  var moveTargetIds by remember { mutableStateOf<Set<String>?>(null) }
  var deleteSelectionConfirm by remember { mutableStateOf(false) }

  val downloadLauncher = rememberDownloadLauncher(vm)

  LaunchedEffect(folderId) {
    selectedFileIds = emptySet()
    vm.loadFolder(folderId)
    vm.loadFolders()
  }

  DisposableEffect(Unit) {
    onDispose { onSelectionBarChange(null) }
  }

  val data = if (loadedId == folderId) contentsLoad.data else null
  val loading = loadedId != folderId || contentsLoad.loading
  val error = if (loadedId == folderId) contentsLoad.error else null
  val currentFolder: FolderDto = data?.folder ?: FolderDto(id = folderId, name = folderName)
  val ownerActions = !shared
  val selectedFiles = data?.files.orEmpty().filter { it.id != null && it.id in selectedFileIds }
  val selectionKey = selectedFiles.map {
    listOf(it.id.orEmpty(), it.displayName(), it.file_type.orEmpty(), it.mime_type.orEmpty())
  }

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
    modifier = Modifier.fillMaxSize(),
    contentWindowInsets = WindowInsets(0, 0, 0, 0),
    topBar = {
      AtlasTopBar(
        title = currentFolder.displayName(),
        onBack = onBack,
        actions = {
          if (ownerActions) {
            Box {
              IconButton(onClick = { menuOpen = true }) {
                Icon(Icons.Default.MoreVert, contentDescription = tr(R.string.atlas_folder_actions_a2bd9131))
              }
              DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                  text = { Text(tr(R.string.atlas_rename_d3f4cb89)) },
                  onClick = { menuOpen = false; showRename = true },
                )
                DropdownMenuItem(
                  text = { Text(tr(R.string.atlas_share_with_user_20b60f82)) },
                  onClick = { menuOpen = false; showShareUser = true },
                )
                DropdownMenuItem(
                  text = { Text(tr(R.string.atlas_create_share_link_3f366945)) },
                  onClick = {
                    menuOpen = false
                    shareTarget = ShareTarget("folder", folderId, currentFolder.displayName())
                  },
                )
                DropdownMenuItem(
                  text = { Text(tr(R.string.atlas_delete_folder_5ee46641)) },
                  onClick = { menuOpen = false; showDelete = true },
                )
              }
            }
          }
        },
      )
    },
  ) { padding ->
    val files = data?.files.orEmpty()
    val selectionMode = selectedFileIds.isNotEmpty()
    fun LazyGridScope.fullItem(content: @Composable () -> Unit) {
      item(span = { GridItemSpan(maxLineSpan) }) { content() }
    }
    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding),
    ) {
    LazyVerticalGrid(
      columns = GridCells.Fixed(2),
      state = listState,
      modifier = Modifier.fillMaxSize(),
      contentPadding = PaddingValues(
        start = 16.dp,
        end = 16.dp,
        top = 8.dp,
        bottom = 104.dp,
      ),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      if (shared) {
        fullItem {
          Text(
            tr(R.string.atlas_shared_folder_view_only_metadata_file_do_39a8dc7e),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp),
          )
        }
      }
      if (ownerActions) {
        fullItem {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedButton(
              onClick = { showNewSubfolder = true },
              modifier = Modifier.weight(1f),
            ) { Text(tr(R.string.atlas_new_subfolder_d3135a97)) }
            OutlinedButton(
              onClick = {
                shareTarget = ShareTarget("folder", folderId, currentFolder.displayName())
              },
              modifier = Modifier.weight(1f),
            ) { Text(tr(R.string.atlas_share_link_3c136226)) }
          }
          Spacer(Modifier.height(8.dp))
        }
      }

      when {
        loading && data == null -> fullItem {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        error != null -> fullItem {
          ErrorBanner(error, onRetry = { vm.loadFolder(folderId) })
        }
        else -> {
          val folders = data?.folders.orEmpty()
          val files = data?.files.orEmpty()
          val entries: List<Entry> = buildList {
            folders.forEach { add(Entry.SubFolder(it)) }
            files.forEach { add(Entry.ChildFile(it)) }
          }.sortedWith { a, b ->
            compareFoldersFirst(
              aIsFolder = a is Entry.SubFolder,
              aCreatedAt = a.sortKey,
              bIsFolder = b is Entry.SubFolder,
              bCreatedAt = b.sortKey,
            )
          }
          if (entries.isEmpty()) {
            fullItem { EmptyState(tr(R.string.atlas_this_folder_is_empty_60db81ce)) }
          } else {
            items(
              entries,
              key = { entry ->
                when (entry) {
                  is Entry.SubFolder -> "subfolder-${entry.folder.id}"
                  is Entry.ChildFile -> "file-${entry.file.id}"
                }
              },
            ) { entry ->
              when (entry) {
                is Entry.SubFolder -> {
                  val folder = entry.folder
                  FolderCard(
                    folder = folder,
                    compact = true,
                    onOpen = { onOpenFolder(folder, shared) },
                  )
                }

                is Entry.ChildFile -> {
                  val file = entry.file
                  val name = file.displayName()
                  val fileId = file.id.orEmpty()
                  val playable = ownerActions && isPlayableMedia(file.file_type, file.mime_type)
                  val isSelected = fileId in selectedFileIds
                  FileRow(
                    vm = vm,
                    file = file,
                    compact = true,
                    selected = isSelected,
                    onClick = if (selectionMode && ownerActions) {
                      {
                        selectedFileIds = if (isSelected) selectedFileIds - fileId else selectedFileIds + fileId
                      }
                    } else null,
                    onLongClick = if (ownerActions) {
                      {
                        selectedFileIds = if (isSelected) selectedFileIds - fileId else selectedFileIds + fileId
                      }
                    } else null,
                    onPlay = if (playable && !selectionMode) ({ startPlayback(file, name) }) else null,
                  )
                }
              }
            }
          }
        }
      }
    }

    if (selectionMode && ownerActions) {
      val single = selectedFiles.singleOrNull()
      val actions = buildList {
        if (single != null && isPlayableMedia(single.file_type, single.mime_type)) {
          add(FileAction(tr(R.string.atlas_play_5d12bd53)) { startPlayback(single, single.displayName()) })
        }
        add(FileAction(tr(R.string.atlas_download_a479c9c3)) {
          selectedFiles.forEach { file -> startDownload(file, file.displayName()) }
        })
        if (single != null) {
          add(FileAction(tr(R.string.atlas_share_09ca55ca)) {
            shareTarget = ShareTarget("file", single.id.orEmpty(), single.displayName())
          })
        }
        add(FileAction(tr(R.string.atlas_move_76cdb950)) { moveTargetIds = selectedFileIds })
        add(FileAction(tr(R.string.atlas_copy_id_c44623f3)) {
          clipboard.setText(AnnotatedString(selectedFiles.joinToString("\n") { it.id.orEmpty() }))
          vm.toast(if (selectedFiles.size == 1) tr(R.string.atlas_file_id_copied_018ef8dd) else tr(R.string.atlas_0_file_ids_copied_ae4ef219, selectedFiles.size))
        })
        add(FileAction(tr(R.string.atlas_delete_f6fdbe48)) { deleteSelectionConfirm = true })
      }
      LaunchedEffect(selectionKey) {
        onSelectionBarChange(
          BottomSelectionState(
            count = selectedFileIds.size,
            actions = actions,
            onClear = { selectedFileIds = emptySet() },
          ),
        )
      }
    } else {
      LaunchedEffect(selectionKey) { onSelectionBarChange(null) }
    }
    }
  }

  if (showNewSubfolder) {
    NewFolderDialog(
      vm = vm,
      parentId = folderId,
      onDismiss = { showNewSubfolder = false },
      onDone = {
        vm.loadFolder(folderId)
        vm.loadFolders()
      },
    )
  }
  if (showRename) {
    RenameFolderDialog(
      vm = vm,
      folder = currentFolder,
      onDismiss = { showRename = false },
      onDone = {
        vm.loadFolder(folderId)
        vm.loadFolders()
      },
    )
  }
  if (showShareUser) {
    FolderShareDialog(vm = vm, folderId = folderId, onDismiss = { showShareUser = false })
  }
  if (showDelete) {
    ConfirmDialog(
      title = tr(R.string.atlas_delete_folder_e556e7c2),
      message = tr(R.string.atlas_delete_0_and_all_its_contents_4bacd4f6, currentFolder.displayName()),
      confirmLabel = tr(R.string.atlas_delete_f6fdbe48),
      destructive = true,
      onDismiss = { showDelete = false },
      onConfirm = {
        showDelete = false
        vm.perform(tr(R.string.atlas_deleting_folder_42827b94), { vm.repository.deleteFolder(folderId) }) {
          vm.toast(tr(R.string.atlas_folder_deleted_80fa7315))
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
  moveTargetIds?.let { ids ->
    val targets = flattenFolderOptions(foldersLoad.data.orEmpty())
    AlertDialog(
      onDismissRequest = { moveTargetIds = null },
      title = { Text(if (ids.size == 1) tr(R.string.atlas_move_file_c4e3994b) else tr(R.string.atlas_move_0_files_c052792d, ids.size)) },
      text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
          TextButton(onClick = {
            moveTargetIds = null
            vm.moveFiles(ids.toList(), null) {
              selectedFileIds = emptySet()
              vm.loadFolder(folderId)
              vm.loadFolders()
            }
          }) { Text(tr(R.string.atlas_no_folder_root_4cb3d4a7)) }
          targets.filter { it.folder.id != folderId }.forEach { option ->
            val folder = option.folder
            TextButton(onClick = {
              moveTargetIds = null
              vm.moveFiles(ids.toList(), folder.id) {
                selectedFileIds = emptySet()
                vm.loadFolder(folderId)
                vm.loadFolders()
              }
            }) {
              Text(
                text = "${"  ".repeat(option.depth)}${option.depth.takeIf { it > 0 }?.let { "↳ " } ?: ""}${folder.displayName()}",
                modifier = Modifier.fillMaxWidth(),
              )
            }
          }
        }
      },
      confirmButton = {
        TextButton(onClick = { moveTargetIds = null }) { Text(tr(R.string.atlas_cancel_77dfd213)) }
      },
    )
  }
  if (deleteSelectionConfirm) {
    val targets = selectedFiles
    ConfirmDialog(
      title = if (targets.size == 1) tr(R.string.atlas_delete_file_1b77f53b) else tr(R.string.atlas_delete_0_files_b49b0873, targets.size),
      message = if (targets.size == 1) {
        tr(R.string.atlas_delete_0_the_file_moves_to_recently_dele_1552b333, targets.firstOrNull()?.displayName().orEmpty())
      } else {
        tr(R.string.atlas_delete_0_files_they_move_to_recently_del_81ff57f5, targets.size)
      },
      confirmLabel = tr(R.string.atlas_delete_f6fdbe48),
      destructive = true,
      onDismiss = { deleteSelectionConfirm = false },
      onConfirm = {
        deleteSelectionConfirm = false
        val pairs = targets.map { it.id.orEmpty() to it }
        vm.deleteFiles(pairs) {
          selectedFileIds = emptySet()
          vm.loadFolder(folderId)
          vm.loadFolders()
        }
      },
    )
  }
  deleteFileTarget?.let { file ->
    ConfirmDialog(
      title = tr(R.string.atlas_delete_file_1b77f53b),
      message = tr(R.string.atlas_delete_0_the_file_moves_to_recently_dele_1552b333, file.displayName()),
      confirmLabel = tr(R.string.atlas_delete_f6fdbe48),
      destructive = true,
      onDismiss = { deleteFileTarget = null },
      onConfirm = {
        val target = file
        deleteFileTarget = null
        vm.perform(tr(R.string.atlas_deleting_file_e32d1e7c), { vm.repository.deleteFile(target.id.orEmpty(), target) }) {
          vm.toast(tr(R.string.atlas_file_deleted_80bb638b))
          vm.loadFolder(folderId)
        }
      },
    )
  }
  passphraseRequest?.let { request ->
    PassphraseDialog(
      title = tr(R.string.atlas_enter_passphrase_383189b3),
      message = tr(R.string.atlas_this_file_is_encrypted_enter_its_passphr_fa57dc6f),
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
      title = tr(R.string.atlas_enter_passphrase_383189b3),
      message = tr(R.string.atlas_this_file_is_encrypted_enter_its_passphr_0c94a879),
      onDismiss = { playPassphraseRequest = null },
      onConfirm = { passphrase ->
        val req = request.copy(passphrase = passphrase)
        playPassphraseRequest = null
        onPlay(req)
      },
    )
  }
}
