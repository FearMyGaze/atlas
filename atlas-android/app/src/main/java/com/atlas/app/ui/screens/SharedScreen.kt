package com.atlas.app.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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

@Composable
fun SharedScreen(
  vm: AtlasViewModel,
  onOpenFolder: (FolderDto) -> Unit,
) {
  val load by vm.sharedFolders.collectAsState()

  LaunchedEffect(Unit) {
    vm.loadSharedFolders()
  }

  LazyColumn(
    modifier = Modifier.fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
  ) {
    item {
      Text(
        "Folders that other Atlas users have shared with your account.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(8.dp))
      TextButton(onClick = { vm.loadSharedFolders() }) { Text("Refresh") }
    }
    val error = load.error
    when {
      load.loading && load.data == null -> item {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
      }
      error != null -> item {
        ErrorBanner(error, onRetry = { vm.loadSharedFolders() })
      }
      else -> {
        val folders = load.data.orEmpty()
        if (folders.isEmpty()) {
          item {
            Text(
              "No folders have been shared with you.",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(vertical = 24.dp),
            )
          }
        } else {
          items(folders, key = { "shared-${it.id}" }) { folder ->
            FolderCard(folder = folder, onOpen = { onOpenFolder(folder) })
          }
        }
      }
    }
    item { Spacer(Modifier.height(24.dp)) }
  }
}
