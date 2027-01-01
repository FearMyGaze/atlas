package com.atlas.app.ui.screens

import com.atlas.app.tr

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.R
import com.atlas.app.data.FolderDto
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.QuotaDto
import com.atlas.app.data.StoredFile
import com.atlas.app.data.formatBytes
import com.atlas.app.data.isPlayableMedia
import com.atlas.app.ui.components.BottomSelectionState
import com.atlas.app.ui.components.ClickableCard
import com.atlas.app.ui.components.ConfirmDialog
import com.atlas.app.ui.components.CreateShareLinkDialog
import com.atlas.app.ui.components.DownloadRequest
import com.atlas.app.ui.components.EmptyState
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.flattenFolderOptions
import com.atlas.app.ui.components.FileAction
import com.atlas.app.ui.components.FileRow
import com.atlas.app.ui.components.FolderShareDialog
import com.atlas.app.ui.components.PassphraseDialog
import com.atlas.app.ui.components.QuotaCard
import com.atlas.app.ui.components.RenameFolderDialog
import com.atlas.app.ui.components.SelectionBottomBar
import com.atlas.app.ui.components.ShareCreatedDialog
import com.atlas.app.ui.components.compareFoldersFirst
import com.atlas.app.ui.components.rememberDownloadLauncher

data class ShareTarget(val resourceType: String, val resourceId: String, val label: String)

sealed interface RootEntry {
  val sortKey: String?
  data class FolderEntry(val folder: FolderDto) : RootEntry {
    override val sortKey: String? get() = folder.created_at
  }
  data class FileEntry(val stored: StoredFile) : RootEntry {
    override val sortKey: String? get() = stored.createdAt
  }
}

@Composable
fun FilesScreen(
  vm: AtlasViewModel,
  onOpenFolder: (FolderDto) -> Unit,
  onOpenPublic: (String) -> Unit,
  onPlay: (PlaybackRequest) -> Unit,
  gridState: LazyGridState = rememberLazyGridState(),
  onSelectionBarChange: (BottomSelectionState?) -> Unit = {},
) {
  val state by vm.state.collectAsState()
  val foldersLoad by vm.folders.collectAsState()
  val remoteFilesLoad by vm.remoteFiles.collectAsState()
  val uploads by vm.uploads.collectAsState()

  var renameTarget by remember { mutableStateOf<FolderDto?>(null) }
  var deleteFolderTarget by remember { mutableStateOf<FolderDto?>(null) }
  var folderShareTarget by remember { mutableStateOf<FolderDto?>(null) }
  var shareTarget by remember { mutableStateOf<ShareTarget?>(null) }
  var createdToken by remember { mutableStateOf<String?>(null) }
  var deleteFileTarget by remember { mutableStateOf<Pair<StoredFile, com.atlas.app.data.FileDto>?>(null) }
  var passphraseRequest by remember { mutableStateOf<DownloadRequest?>(null) }
  var playPassphraseRequest by remember { mutableStateOf<PlaybackRequest?>(null) }
  var revealFile by remember { mutableStateOf<StoredFile?>(null) }
  var selectedFileIds by remember { mutableStateOf(setOf<String>()) }
  var moveTargetIds by remember { mutableStateOf<Set<String>?>(null) }
  var deleteSelectionConfirm by remember { mutableStateOf(false) }
  var query by remember { mutableStateOf("") }
  val clipboard = LocalClipboardManager.current

  val downloadLauncher = rememberDownloadLauncher(vm)

  LaunchedEffect(Unit) {
    vm.loadFolders()
    vm.loadRemoteFiles()
    vm.refreshAccountQuietly()
  }

  DisposableEffect(Unit) {
    onDispose { onSelectionBarChange(null) }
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
  val allFolders = foldersLoad.data.orEmpty()
  // GET /folders returns every folder for the account (needed by the
  // destination picker and move dialogs). The Files root should only show
  // top-level folders; nested folders belong inside their parent folder.
  val folders = allFolders.filter { it.parent_id.isNullOrBlank() }
  val filterText = query.trim()
  val visibleFolders = if (filterText.isBlank()) folders else folders.filter {
    it.displayName().contains(filterText, ignoreCase = true)
  }
  val visibleLocal = if (filterText.isBlank()) readyLocal else readyLocal.filter {
    it.name.contains(filterText, ignoreCase = true)
  }

  fun LazyGridScope.fullItem(content: @Composable () -> Unit) {
    item(span = { GridItemSpan(maxLineSpan) }) { content() }
  }

  val entries: List<RootEntry> = buildList {
    visibleFolders.forEach { add(RootEntry.FolderEntry(it)) }
    visibleLocal.forEach { add(RootEntry.FileEntry(it)) }
  }.sortedWith { a, b ->
    compareFoldersFirst(
      aIsFolder = a is RootEntry.FolderEntry,
      aCreatedAt = a.sortKey,
      bIsFolder = b is RootEntry.FolderEntry,
      bCreatedAt = b.sortKey,
    )
  }

  val selectionMode = selectedFileIds.isNotEmpty()
  val selectedStored = readyLocal.filter { it.fileId in selectedFileIds }
  val selectionKey = selectedStored.map {
    listOf(it.fileId, it.name, it.fileType, it.mimeType, it.passphrase.isNotBlank().toString())
  }

  Box(Modifier.fillMaxSize()) {
    LazyVerticalGrid(
      columns = GridCells.Fixed(2),
      state = gridState,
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
    fullItem {
      OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        placeholder = { Text(tr(R.string.atlas_search_files_and_folders_61fe0d3d)) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        singleLine = true,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth(),
      )
    }
    fullItem {
      QuotaCard(state.auth?.quota ?: QuotaDto())
    }

    if (uploads.isNotEmpty()) {
      fullItem {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(tr(R.string.atlas_transfers_812412a0), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
          TextButton(onClick = { vm.clearFinishedUploads() }) { Text(tr(R.string.atlas_clear_finished_f2630670)) }
        }
      }
      items(uploads, key = { "upload-${it.id}" }, span = { GridItemSpan(maxLineSpan) }) { item ->
        UploadRow(item, onDismiss = { vm.dismissUpload(item.id) })
      }
    }

    val folderError = foldersLoad.error
    if (foldersLoad.loading && foldersLoad.data == null) {
      fullItem { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
    }
    if (folderError != null) {
      fullItem { ErrorBanner(folderError, onRetry = { vm.loadFolders() }) }
    }
    remoteFilesLoad.error?.let { error ->
      fullItem { ErrorBanner(error, onRetry = { vm.loadRemoteFiles() }) }
    }
    if (remoteFilesLoad.loading && entries.isEmpty()) {
      fullItem { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
    }
    if (entries.isEmpty()) {
      if (!(foldersLoad.loading && foldersLoad.data == null) &&
        !(remoteFilesLoad.loading && folders.isEmpty() && readyLocal.isEmpty())
      ) {
        fullItem {
          EmptyState(
            if (filterText.isNotBlank()) {
              tr(R.string.atlas_nothing_matches_0_f8d32902, filterText)
            } else {
              tr(R.string.atlas_no_files_yet_use_add_to_upload_files_dow_68ac7fdb)
            },
          )
        }
      }
    } else {
      items(
        entries,
        key = { entry ->
          when (entry) {
            is RootEntry.FolderEntry -> "folder-${entry.folder.id}"
            is RootEntry.FileEntry -> "local-${entry.stored.fileId}"
          }
        },
      ) { entry ->
        when (entry) {
          is RootEntry.FolderEntry -> {
            val folder = entry.folder
            FolderCard(
              folder = folder,
              compact = true,
              onOpen = { onOpenFolder(folder) },
              onShareLink = { shareTarget = ShareTarget("folder", folder.id.orEmpty(), folder.displayName()) },
              onRename = { renameTarget = folder },
              onDelete = { deleteFolderTarget = folder },
              onShareUser = { folderShareTarget = folder },
            )
          }

          is RootEntry.FileEntry -> {
            val stored = entry.stored
            val dto = stored.toFileDto()
            val subtitle = when (stored.source) {
              "url" -> tr(R.string.atlas_url_download_0_c5e419b7, formatBytes(stored.plaintextSize))
              "server" -> tr(R.string.atlas_synced_from_account_0_223484b7, formatBytes(stored.plaintextSize))
              else -> tr(R.string.atlas_encrypted_upload_0_239c36ef, formatBytes(stored.plaintextSize))
            }
            val playable = isPlayableMedia(stored.fileType, stored.mimeType)
            val isSelected = stored.fileId in selectedFileIds
            FileRow(
              vm = vm,
              file = dto,
              displayName = stored.name,
              subtitle = subtitle,
              compact = true,
              selected = isSelected,
              onClick = if (selectionMode) {
                {
                  selectedFileIds = if (isSelected) selectedFileIds - stored.fileId else selectedFileIds + stored.fileId
                }
              } else null,
              onLongClick = {
                selectedFileIds = if (isSelected) selectedFileIds - stored.fileId else selectedFileIds + stored.fileId
              },
              onPlay = if (playable && !selectionMode) ({ startPlayback(stored, dto) }) else null,
            )
          }
        }
      }
    }

    }

    if (selectionMode) {
      val single = selectedStored.singleOrNull()
      val selectionActions = buildList {
        if (single != null && isPlayableMedia(single.fileType, single.mimeType)) {
          add(FileAction(tr(R.string.atlas_play_5d12bd53)) { startPlayback(single, single.toFileDto()) })
        }
        add(FileAction(tr(R.string.atlas_download_a479c9c3)) {
          selectedStored.forEach { stored ->
            startDownload(stored.fileId, stored.toFileDto(), stored.name, null)
          }
        })
        if (single != null) {
          add(FileAction(tr(R.string.atlas_share_09ca55ca)) {
            shareTarget = ShareTarget("file", single.fileId, single.name)
          })
        }
        add(FileAction(tr(R.string.atlas_move_76cdb950)) { moveTargetIds = selectedFileIds })
        if (single != null && single.passphrase.isNotBlank()) {
          add(FileAction(tr(R.string.atlas_passphrase_89950c9c)) { revealFile = single })
        }
        add(FileAction(tr(R.string.atlas_copy_id_c44623f3)) {
          clipboard.setText(AnnotatedString(selectedStored.joinToString("\n") { it.fileId }))
          vm.toast(if (selectedStored.size == 1) tr(R.string.atlas_file_id_copied_018ef8dd) else tr(R.string.atlas_0_file_ids_copied_ae4ef219, selectedStored.size))
        })
        add(FileAction(tr(R.string.atlas_delete_f6fdbe48)) { deleteSelectionConfirm = true })
      }
      LaunchedEffect(selectionKey) {
        onSelectionBarChange(
          BottomSelectionState(
            count = selectedFileIds.size,
            actions = selectionActions,
            onClear = { selectedFileIds = emptySet() },
          ),
        )
      }
    } else {
      LaunchedEffect(selectionKey) { onSelectionBarChange(null) }
    }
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
      title = tr(R.string.atlas_delete_folder_e556e7c2),
      message = tr(R.string.atlas_delete_0_and_all_its_contents_this_canno_8de36df6, folder.displayName()),
      confirmLabel = tr(R.string.atlas_delete_f6fdbe48),
      destructive = true,
      onDismiss = { deleteFolderTarget = null },
      onConfirm = {
        deleteFolderTarget = null
        vm.perform(tr(R.string.atlas_deleting_folder_42827b94), { vm.repository.deleteFolder(folder.id.orEmpty()) }) {
          vm.toast(tr(R.string.atlas_folder_deleted_80fa7315))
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
      title = tr(R.string.atlas_delete_file_1b77f53b),
      message = tr(R.string.atlas_move_0_to_deleted_files_you_can_restore_5742444c, stored.name),
      confirmLabel = tr(R.string.atlas_delete_f6fdbe48),
      destructive = true,
      onDismiss = { deleteFileTarget = null },
      onConfirm = {
        deleteFileTarget = null
        vm.perform(tr(R.string.atlas_deleting_file_e32d1e7c), { vm.repository.deleteFile(stored.fileId, dto) }) {
          vm.toast(tr(R.string.atlas_file_deleted_80bb638b))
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
  moveTargetIds?.let { ids ->
    val targets = flattenFolderOptions(allFolders)
    AlertDialog(
      onDismissRequest = { moveTargetIds = null },
      title = { Text(if (ids.size == 1) tr(R.string.atlas_move_file_c4e3994b) else tr(R.string.atlas_move_0_files_c052792d, ids.size)) },
      text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
          TextButton(onClick = {
            moveTargetIds = null
            vm.moveFiles(ids.toList(), null) {
              selectedFileIds = emptySet()
              vm.loadFolders()
              vm.loadRemoteFiles()
            }
          }) { Text(tr(R.string.atlas_no_folder_root_4cb3d4a7)) }
          targets.forEach { option ->
            val folder = option.folder
            TextButton(onClick = {
              moveTargetIds = null
              vm.moveFiles(ids.toList(), folder.id) {
                selectedFileIds = emptySet()
                vm.loadFolders()
                vm.loadRemoteFiles()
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
    val targets = readyLocal.filter { it.fileId in selectedFileIds }
    ConfirmDialog(
      title = if (targets.size == 1) tr(R.string.atlas_delete_file_1b77f53b) else tr(R.string.atlas_delete_0_files_b49b0873, targets.size),
      message = if (targets.size == 1) {
        tr(R.string.atlas_move_0_to_deleted_files_you_can_restore_5742444c, targets.firstOrNull()?.name.orEmpty())
      } else {
        tr(R.string.atlas_move_0_files_to_deleted_files_you_can_re_6460b78d, targets.size)
      },
      confirmLabel = tr(R.string.atlas_delete_f6fdbe48),
      destructive = true,
      onDismiss = { deleteSelectionConfirm = false },
      onConfirm = {
        deleteSelectionConfirm = false
        vm.deleteFiles(targets.map { it.fileId to it.toFileDto() }) {
          selectedFileIds = emptySet()
          vm.loadFolders()
          vm.loadRemoteFiles()
        }
      },
    )
  }
  revealFile?.let { stored ->
    AlertDialog(
      onDismissRequest = { revealFile = null },
      title = { Text(tr(R.string.atlas_file_passphrase_8b0b8ed4)) },
      text = {
        Column {
          Text(stored.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
          Spacer(Modifier.height(8.dp))
          Text(tr(R.string.atlas_passphrase_89950c9c), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
          Text(stored.passphrase, style = MaterialTheme.typography.bodyMedium)
          Spacer(Modifier.height(8.dp))
          Text(tr(R.string.atlas_salt_hex_9292ed0e), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
          Text(stored.saltHex, style = MaterialTheme.typography.bodySmall)
          Spacer(Modifier.height(8.dp))
          Text(
            tr(R.string.atlas_keep_this_passphrase_safe_without_it_the_e2516258),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      },
      confirmButton = {
        TextButton(onClick = { revealFile = null }) { Text(tr(R.string.atlas_close_bbfa773e)) }
      },
      dismissButton = {
        Row {
          TextButton(onClick = {
            clipboard.setText(AnnotatedString(stored.passphrase))
            vm.toast(tr(R.string.atlas_passphrase_copied_89c7c438))
          }) { Text(tr(R.string.atlas_copy_passphrase_e13b948b)) }
          TextButton(onClick = {
            clipboard.setText(AnnotatedString(stored.saltHex))
            vm.toast(tr(R.string.atlas_salt_copied_a567827b))
          }) { Text(tr(R.string.atlas_copy_salt_59ae5334)) }
        }
      },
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
        TextButton(onClick = onDismiss) { Text(tr(R.string.atlas_dismiss_70afe9ef)) }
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
  compact: Boolean = false,
) {
  var menuOpen by remember { mutableStateOf(false) }
  val hasMenu = onShareLink != null || onRename != null || onDelete != null || onShareUser != null
  ClickableCard(
    onClick = onOpen,
    modifier = if (compact) Modifier.height(com.atlas.app.ui.components.CompactCardHeight) else Modifier,
    verticalPadding = if (compact) 0.dp else 4.dp,
    contentPadding = if (compact) 0.dp else 14.dp,
  ) {
    if (compact) {
      Column(Modifier.fillMaxSize()) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(start = 10.dp, end = 4.dp, top = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            folder.displayName(),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )
          if (hasMenu) {
            Box {
              IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(32.dp)) {
                Icon(
                  Icons.Default.MoreVert,
                  contentDescription = tr(R.string.atlas_folder_actions_a2bd9131),
                  modifier = Modifier.size(18.dp),
                )
              }
              FolderActionsMenu(
                menuOpen = menuOpen,
                onDismiss = { menuOpen = false },
                onShareLink = onShareLink,
                onShareUser = onShareUser,
                onRename = onRename,
                onDelete = onDelete,
              )
            }
          }
        }
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
            .padding(horizontal = 12.dp, vertical = 4.dp),
          contentAlignment = Alignment.Center,
        ) {
          Box(
            modifier = Modifier
              .size(72.dp)
              .clip(RoundedCornerShape(18.dp))
              .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              painter = painterResource(R.drawable.ic_folder),
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(40.dp),
            )
          }
        }
        Text(
          tr(R.string.atlas_folder_30baa249),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
      }
    } else {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
          modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.primaryContainer),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            painter = painterResource(R.drawable.ic_folder),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp),
          )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
          Text(folder.displayName(), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
          Text(tr(R.string.atlas_folder_30baa249), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (hasMenu) {
          Box {
            IconButton(onClick = { menuOpen = true }) {
              Icon(Icons.Default.MoreVert, contentDescription = tr(R.string.atlas_folder_actions_a2bd9131))
            }
            FolderActionsMenu(
              menuOpen = menuOpen,
              onDismiss = { menuOpen = false },
              onShareLink = onShareLink,
              onShareUser = onShareUser,
              onRename = onRename,
              onDelete = onDelete,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun FolderActionsMenu(
  menuOpen: Boolean,
  onDismiss: () -> Unit,
  onShareLink: (() -> Unit)?,
  onShareUser: (() -> Unit)?,
  onRename: (() -> Unit)?,
  onDelete: (() -> Unit)?,
) {
  DropdownMenu(expanded = menuOpen, onDismissRequest = onDismiss) {
    if (onShareLink != null) {
      DropdownMenuItem(
        text = { Text(tr(R.string.atlas_create_share_link_3f366945)) },
        onClick = { onDismiss(); onShareLink() },
      )
    }
    if (onShareUser != null) {
      DropdownMenuItem(
        text = { Text(tr(R.string.atlas_share_with_user_20b60f82)) },
        onClick = { onDismiss(); onShareUser() },
      )
    }
    if (onRename != null) {
      DropdownMenuItem(
        text = { Text(tr(R.string.atlas_rename_d3f4cb89)) },
        onClick = { onDismiss(); onRename() },
      )
    }
    if (onDelete != null) {
      DropdownMenuItem(
        text = { Text(tr(R.string.atlas_delete_f6fdbe48)) },
        onClick = { onDismiss(); onDelete() },
      )
    }
  }
}
