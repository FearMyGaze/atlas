package com.atlas.app.ui.screens

import com.atlas.app.R

import com.atlas.app.tr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.StoredFile
import com.atlas.app.data.formatBytes
import com.atlas.app.ui.components.ConfirmDialog
import com.atlas.app.ui.components.FileRow
import com.atlas.app.ui.components.compareCreatedAtDesc

@Composable
fun DeletedFilesScreen(
  vm: AtlasViewModel,
) {
  val state by vm.state.collectAsState()
  var restoreTarget by remember { mutableStateOf<StoredFile?>(null) }

  LaunchedEffect(Unit) {
    vm.loadRemoteFiles()
  }

  val currentUserId = state.auth?.user?.id
  val deletedLocal = state.localFiles.filter { file ->
    val own = file.ownerId.isNullOrBlank() || currentUserId == null || file.ownerId == currentUserId
    file.status == "deleted" && own
  }.sortedWith { a, b -> compareCreatedAtDesc(a.createdAt, b.createdAt) }

  LazyVerticalGrid(
    columns = GridCells.Fixed(2),
    modifier = Modifier.fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    if (deletedLocal.isEmpty()) {
      item(span = { GridItemSpan(maxLineSpan) }) {
        Text(
          tr(R.string.atlas_no_recently_deleted_files_a3406f36),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(vertical = 24.dp),
        )
      }
    } else {
      items(deletedLocal, key = { "deleted-${it.fileId}" }) { stored ->
        FileRow(
          vm = vm,
          file = stored.toFileDto(),
          displayName = stored.name,
          subtitle = tr(R.string.atlas_tap_to_restore_0_b5ec129f, formatBytes(stored.plaintextSize)),
          deleted = true,
          compact = true,
          onClick = { restoreTarget = stored },
        )
      }
      item(span = { GridItemSpan(maxLineSpan) }) {
        Text(
          tr(R.string.atlas_soft_deleted_files_are_permanently_remov_f77f0fd1),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(vertical = 8.dp),
        )
      }
    }
  }

  restoreTarget?.let { stored ->
    ConfirmDialog(
      title = tr(R.string.atlas_restore_file_95966b69),
      message = tr(R.string.atlas_restore_0_back_to_your_files_a8acbf09, stored.name),
      confirmLabel = tr(R.string.atlas_restore_3cbe6d6b),
      onDismiss = { restoreTarget = null },
      onConfirm = {
        val target = stored
        restoreTarget = null
        vm.perform(tr(R.string.atlas_restoring_file_15822a85), { vm.repository.restoreFile(target.fileId) }) {
          vm.toast(tr(R.string.atlas_file_restored_fee81999))
          vm.loadRemoteFiles()
        }
      },
    )
  }
}
