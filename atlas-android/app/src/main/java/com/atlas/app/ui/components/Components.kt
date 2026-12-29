package com.atlas.app.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.FileDto
import com.atlas.app.data.QuotaDto
import com.atlas.app.data.formatBytes

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AtlasTopBar(
  title: String,
  onBack: (() -> Unit)? = null,
  actions: @Composable RowScope.() -> Unit = {},
) {
  TopAppBar(
    title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    navigationIcon = {
      if (onBack != null) {
        IconButton(onClick = onBack) {
          Icon(Icons.Default.ArrowBack, contentDescription = "Back")
        }
      }
    },
    actions = actions,
    colors = TopAppBarDefaults.topAppBarColors(
      containerColor = MaterialTheme.colorScheme.background,
      titleContentColor = MaterialTheme.colorScheme.onBackground,
    ),
  )
}

private fun fileTypeLabel(fileType: String?): String = when (fileType) {
  "video" -> "VID"
  "audio" -> "AUD"
  "image" -> "IMG"
  "document", "application" -> "DOC"
  else -> "FILE"
}

@Composable
fun FileTypeBadge(fileType: String?, modifier: Modifier = Modifier) {
  val label = fileTypeLabel(fileType)
  Box(
    modifier = modifier
      .size(52.dp)
      .clip(RoundedCornerShape(10.dp))
      .background(MaterialTheme.colorScheme.surfaceVariant),
    contentAlignment = Alignment.Center,
  ) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
  }
}

@Composable
fun FileThumbnail(
  vm: AtlasViewModel,
  fileId: String,
  fileType: String?,
  hasThumbnail: Boolean?,
  modifier: Modifier = Modifier,
) {
  val media = hasThumbnail == true || vm.hasLocalThumbnail(fileId)
  if (!media) {
    FileTypeBadge(fileType, modifier)
    return
  }
  val bytes by produceState<ByteArray?>(initialValue = vm.cachedThumbnail(fileId), key1 = fileId) {
    if (value == null) value = vm.fetchThumbnail(fileId)
  }
  val bitmap = remember(bytes) {
    bytes?.let {
      runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull()
    }
  }
  if (bitmap != null) {
    Image(
      bitmap = bitmap,
      contentDescription = null,
      contentScale = ContentScale.Crop,
      modifier = modifier.clip(RoundedCornerShape(10.dp)),
    )
  } else {
    FileTypeBadge(fileType, modifier)
  }
}

data class FileAction(val label: String, val onClick: () -> Unit)

private fun actionIcon(label: String): ImageVector {
  val l = label.lowercase()
  return when {
    l.contains("play") -> Icons.Default.PlayArrow
    l.contains("download") -> Icons.Default.KeyboardArrowDown
    l.contains("share") -> Icons.Default.Share
    l.contains("delete") -> Icons.Default.Delete
    l.contains("passphrase") -> Icons.Default.Lock
    l.contains("restore") -> Icons.Default.Refresh
    else -> Icons.Default.MoreVert
  }
}

@Composable
private fun FilePostMedia(vm: AtlasViewModel, file: FileDto, onPlay: (() -> Unit)? = null) {
  val fileId = file.id.orEmpty()
  val hasMedia = fileId.isNotBlank() && (file.has_thumbnail == true || vm.hasLocalThumbnail(fileId))
  val bytes by produceState<ByteArray?>(
    initialValue = if (hasMedia) vm.cachedThumbnail(fileId) else null,
    key1 = fileId,
    key2 = hasMedia,
  ) {
    if (hasMedia && value == null) value = vm.fetchThumbnail(fileId)
  }
  val bitmap = remember(bytes) {
    bytes?.let {
      runCatching { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull()
    }
  }
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .aspectRatio(4f / 3f)
      .then(if (onPlay != null) Modifier.clickable(onClick = onPlay) else Modifier),
    contentAlignment = Alignment.Center,
  ) {
    if (bitmap != null) {
      Image(
        bitmap = bitmap,
        contentDescription = file.displayName(),
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
    } else {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .background(
            Brush.linearGradient(
              listOf(
                MaterialTheme.colorScheme.surfaceVariant,
                MaterialTheme.colorScheme.surface,
              ),
            ),
          ),
        contentAlignment = Alignment.Center,
      ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Text(
            fileTypeLabel(file.file_type),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
          )
          Spacer(Modifier.height(4.dp))
          Text(
            file.mime_type ?: "file",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    }
    if (onPlay != null) {
      Box(
        modifier = Modifier
          .size(56.dp)
          .clip(CircleShape)
          .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.88f)),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          Icons.Default.PlayArrow,
          contentDescription = "Play",
          tint = MaterialTheme.colorScheme.onPrimary,
          modifier = Modifier.size(32.dp),
        )
      }
    }
  }
}
@Composable
fun FileRow(
  vm: AtlasViewModel,
  file: FileDto,
  displayName: String = file.displayName(),
  subtitle: String? = null,
  deleted: Boolean = false,
  actions: List<FileAction> = emptyList(),
  onPlay: (() -> Unit)? = null,
) {
  var menuOpen by remember { mutableStateOf(false) }
  val clipboard = LocalClipboardManager.current
  val name = displayName.ifBlank { file.id ?: "file" }
  val caption = listOfNotNull(
    subtitle?.takeIf { it.isNotBlank() },
    file.mime_type,
    file.size?.let { formatBytes(it) },
    if (deleted) "Deleted" else null,
  ).joinToString(" • ")

  Card(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 6.dp)
      .alpha(if (deleted) 0.6f else 1f),
    shape = RoundedCornerShape(18.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
  ) {
    Column(Modifier.fillMaxWidth()) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Box(
          modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            fileTypeLabel(file.file_type),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
          )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
          Text(
            name,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          if (deleted) {
            Text(
              "Deleted",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.error,
            )
          }
        }
        if (actions.isNotEmpty()) {
          Box {
            IconButton(onClick = { menuOpen = true }) {
              Icon(Icons.Default.MoreVert, contentDescription = "Actions")
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
              actions.forEach { action ->
                DropdownMenuItem(
                  text = { Text(action.label) },
                  onClick = {
                    menuOpen = false
                    action.onClick()
                  },
                )
              }
              DropdownMenuItem(
                text = { Text("Copy file ID") },
                onClick = {
                  menuOpen = false
                  clipboard.setText(AnnotatedString(file.id.orEmpty()))
                  vm.toast("File ID copied")
                },
              )
            }
          }
        }
      }

      FilePostMedia(vm = vm, file = file, onPlay = onPlay)

      if (caption.isNotBlank()) {
        Text(
          caption,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
      }

      Box(
        Modifier
          .fillMaxWidth()
          .height(1.dp)
          .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
      )
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState())
          .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        actions.forEach { action ->
          TextButton(
            onClick = action.onClick,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
          ) {
            Icon(
              actionIcon(action.label),
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(action.label, maxLines = 1)
          }
        }
        TextButton(
          onClick = {
            clipboard.setText(AnnotatedString(file.id.orEmpty()))
            vm.toast("File ID copied")
          },
          contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        ) { Text("Copy ID", maxLines = 1) }
      }
    }
  }
}

@Composable
fun QuotaCard(quota: QuotaDto) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
  ) {
    Column(Modifier.padding(14.dp)) {
      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Storage", style = MaterialTheme.typography.titleSmall)
        Text(
          "${formatBytes(quota.usageBytes)} of ${formatBytes(quota.quotaBytes)}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Spacer(Modifier.height(8.dp))
      LinearProgressIndicator(
        progress = { quota.fraction },
        modifier = Modifier
          .fillMaxWidth()
          .height(8.dp)
          .clip(RoundedCornerShape(4.dp)),
      )
    }
  }
}

@Composable
fun PassphraseDialog(
  title: String,
  message: String,
  initial: String = "",
  confirmLabel: String = "Continue",
  required: Boolean = true,
  onDismiss: () -> Unit,
  onConfirm: (String) -> Unit,
) {
  var value by remember { mutableStateOf(initial) }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = {
      Column {
        Text(message, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
          value = value,
          onValueChange = { value = it },
          label = { Text(if (required) "Passphrase" else "Passphrase (optional)") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
      }
    },
    confirmButton = {
      TextButton(
        enabled = !required || value.isNotBlank(),
        onClick = { onConfirm(value) },
      ) { Text(confirmLabel) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text("Cancel") }
    },
  )
}

@Composable
fun ConfirmDialog(
  title: String,
  message: String,
  confirmLabel: String = "Confirm",
  destructive: Boolean = false,
  onDismiss: () -> Unit,
  onConfirm: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = { Text(message) },
    confirmButton = {
      TextButton(onClick = onConfirm) {
        Text(
          confirmLabel,
          color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text("Cancel") }
    },
  )
}

@Composable
fun FormDialog(
  title: String,
  confirmLabel: String,
  confirmEnabled: Boolean = true,
  onDismiss: () -> Unit,
  onConfirm: () -> Unit,
  content: @Composable () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = { Column { content() } },
    confirmButton = {
      TextButton(enabled = confirmEnabled, onClick = onConfirm) { Text(confirmLabel) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text("Cancel") }
    },
  )
}

@Composable
fun LabelBadge(label: String, modifier: Modifier = Modifier) {
  Box(
    modifier = modifier
      .size(52.dp)
      .clip(RoundedCornerShape(10.dp))
      .background(MaterialTheme.colorScheme.primaryContainer),
    contentAlignment = Alignment.Center,
  ) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
  }
}

@Composable
fun ErrorBanner(message: String, onRetry: (() -> Unit)? = null) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 12.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        message,
        color = MaterialTheme.colorScheme.onErrorContainer,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.weight(1f),
      )
      if (onRetry != null) {
        TextButton(onClick = onRetry) { Text("Retry") }
      }
    }
  }
}

@Composable
fun ClickableCard(
  onClick: () -> Unit,
  content: @Composable () -> Unit,
) {
  Card(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 4.dp)
      .clickable(onClick = onClick),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
  ) {
    Box(Modifier.padding(14.dp)) { content() }
  }
}
