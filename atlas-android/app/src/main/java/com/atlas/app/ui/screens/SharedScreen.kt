package com.atlas.app.ui.screens

import com.atlas.app.R

import com.atlas.app.tr

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.FolderDto
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.compareCreatedAtDesc

@Composable
fun SharedScreen(
  vm: AtlasViewModel,
  onOpenFolder: (FolderDto) -> Unit,
) {
  val load by vm.sharedFolders.collectAsState()

  LaunchedEffect(Unit) {
    vm.loadSharedFolders()
  }

  fun LazyGridScope.fullItem(content: @Composable () -> Unit) {
    item(span = { GridItemSpan(maxLineSpan) }) { content() }
  }
  LazyVerticalGrid(
    columns = GridCells.Fixed(2),
    modifier = Modifier.fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    fullItem {
      Text(
        tr(R.string.atlas_folders_that_other_atlas_users_have_shar_66c5d1a2),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(8.dp))
      TextButton(onClick = { vm.loadSharedFolders() }) { Text(tr(R.string.atlas_refresh_56e3badc)) }
    }
    val error = load.error
    when {
      load.loading && load.data == null -> fullItem {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
      }
      error != null -> fullItem {
        ErrorBanner(error, onRetry = { vm.loadSharedFolders() })
      }
      else -> {
        val folders = load.data.orEmpty().sortedWith { a, b ->
          compareCreatedAtDesc(a.created_at, b.created_at)
        }
        if (folders.isEmpty()) {
          fullItem {
            Text(
              tr(R.string.atlas_no_folders_have_been_shared_with_you_6dfb6262),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(vertical = 24.dp),
            )
          }
        } else {
          items(folders, key = { "shared-${it.id}" }) { folder ->
            FolderCard(folder = folder, compact = true, onOpen = { onOpenFolder(folder) })
          }
        }
      }
    }
    fullItem { Spacer(Modifier.height(104.dp)) }
  }
}
