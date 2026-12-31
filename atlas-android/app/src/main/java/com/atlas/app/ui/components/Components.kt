package com.atlas.app.ui.components

import com.atlas.app.R

import com.atlas.app.tr

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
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
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
          Icon(Icons.Default.ArrowBack, contentDescription = tr(R.string.atlas_back_b52b36b7))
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

private fun fileTypeLabel(fileType: String?): String = when (fileType?.lowercase()) {
  "video" -> tr(R.string.atlas_vid_3b1cff0a)
  "audio" -> tr(R.string.atlas_aud_60f722de)
  "image" -> tr(R.string.atlas_img_78c66aed)
  "document", "application" -> tr(R.string.atlas_doc_92ed52da)
  "archive" -> tr(R.string.atlas_zip_d9d220ab)
  "folder" -> tr(R.string.atlas_dir_a5b9d804)
  else -> tr(R.string.atlas_file_b4915d3a)
}

private data class FileTypeStyle(val label: String, val tint: Color, val background: Color)

@Composable
private fun fileTypeStyle(fileType: String?): FileTypeStyle {
  val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
  val (label, tint, lightBackground) = when (fileType?.lowercase()) {
    "folder" -> Triple(tr(R.string.atlas_dir_a5b9d804), Color(0xFF00697A), Color(0xFFD7EEF2))
    "video" -> Triple(tr(R.string.atlas_vid_3b1cff0a), Color(0xFF6A4FB3), Color(0xFFEDE7F6))
    "audio" -> Triple(tr(R.string.atlas_aud_60f722de), Color(0xFFC27A1A), Color(0xFFFFF3E0))
    "image" -> Triple(tr(R.string.atlas_img_78c66aed), Color(0xFF2E7D6B), Color(0xFFDDF1EC))
    "archive" -> Triple(tr(R.string.atlas_zip_d9d220ab), Color(0xFF607D8B), Color(0xFFECEFF1))
    "document", "application" -> Triple(tr(R.string.atlas_doc_92ed52da), Color(0xFF2F5FA8), Color(0xFFE3ECF7))
    else -> Triple(tr(R.string.atlas_file_b4915d3a), Color(0xFF00697A), Color(0xFFD7EEF2))
  }
  return if (dark) {
    FileTypeStyle(label, tint, tint.copy(alpha = 0.22f))
  } else {
    FileTypeStyle(label, tint, lightBackground)
  }
}

@Composable
fun FileTypeBadge(fileType: String?, modifier: Modifier = Modifier, size: Dp = 52.dp) {
  val style = fileTypeStyle(fileType)
  Box(
    modifier = modifier
      .size(size)
      .clip(RoundedCornerShape(if (size >= 64.dp) 16.dp else 12.dp))
      .background(style.background),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      style.label,
      style = if (size >= 64.dp) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelMedium,
      fontWeight = FontWeight.Bold,
      color = style.tint,
    )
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
  val bitmap by produceState<Bitmap?>(initialValue = vm.cachedThumbnailBitmap(fileId), key1 = fileId) {
    if (value == null) value = vm.fetchThumbnailBitmap(fileId)
  }
  val bmp = bitmap
  if (bmp != null) {
    Image(
      bitmap = bmp.asImageBitmap(),
      contentDescription = null,
      contentScale = ContentScale.Crop,
      modifier = modifier.clip(RoundedCornerShape(10.dp)),
    )
  } else {
    FileTypeBadge(fileType, modifier)
  }
}

val CompactCardHeight = 220.dp

data class FileAction(val label: String, val onClick: () -> Unit)

data class BottomSelectionState(
  val count: Int,
  val actions: List<FileAction>,
  val onClear: () -> Unit,
)

fun actionIcon(label: String): ImageVector {
  val l = label.lowercase()
  return when {
    l.contains("play") || l.contains("αναπαραγ") -> Icons.Default.PlayArrow
    l.contains("download") || l.contains("λήψη") || l.contains("ληψη") -> Icons.Default.KeyboardArrowDown
    l.contains("share") || l.contains("κοινοπ") -> Icons.Default.Share
    l.contains("delete") || l.contains("διαγρ") -> Icons.Default.Delete
    l.contains("passphrase") || l.contains("φράση") -> Icons.Default.Lock
    l.contains("restore") || l.contains("επαναφ") || l.contains("επανορ") -> Icons.Default.Refresh
    else -> Icons.Default.MoreVert
  }
}

@Composable
private fun ColumnScope.FilePostMedia(
  vm: AtlasViewModel,
  file: FileDto,
  onPlay: (() -> Unit)? = null,
  compact: Boolean = false,
) {
  val fileId = file.id.orEmpty()
  val hasMedia = fileId.isNotBlank() && (file.has_thumbnail == true || vm.hasLocalThumbnail(fileId))
  val bitmap by produceState<Bitmap?>(
    initialValue = if (hasMedia) vm.cachedThumbnailBitmap(fileId) else null,
    key1 = fileId,
    key2 = hasMedia,
  ) {
    if (hasMedia && value == null) value = vm.fetchThumbnailBitmap(fileId)
  }
  Box(
    modifier = (if (compact) {
      Modifier.fillMaxWidth().weight(1f)
    } else {
      Modifier.fillMaxWidth().aspectRatio(4f / 3f)
    }).then(if (onPlay != null) Modifier.clickable(onClick = onPlay) else Modifier),
    contentAlignment = Alignment.Center,
  ) {
    val bmp = bitmap
    if (bmp != null) {
      Image(
        bitmap = bmp.asImageBitmap(),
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
        FileTypeBadge(
          fileType = file.file_type,
          size = if (compact) 64.dp else 84.dp,
        )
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
          contentDescription = tr(R.string.atlas_play_5d12bd53),
          tint = MaterialTheme.colorScheme.onPrimary,
          modifier = Modifier.size(32.dp),
        )
      }
    }
  }
}
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileRow(
  vm: AtlasViewModel,
  file: FileDto,
  displayName: String = file.displayName(),
  subtitle: String? = null,
  deleted: Boolean = false,
  onPlay: (() -> Unit)? = null,
  compact: Boolean = false,
  selected: Boolean = false,
  onClick: (() -> Unit)? = null,
  onLongClick: (() -> Unit)? = null,
) {
  val name = displayName.ifBlank { file.id ?: "file" }
  val caption = if (!subtitle.isNullOrBlank()) {
    listOfNotNull(subtitle, if (deleted) tr(R.string.atlas_deleted_441bda6c) else null).joinToString(" • ")
  } else {
    listOfNotNull(
      file.mime_type,
      file.size?.let { formatBytes(it) },
      if (deleted) tr(R.string.atlas_deleted_441bda6c) else null,
    ).joinToString(" • ")
  }
  val interactionModifier = if (onClick != null || onLongClick != null) {
    Modifier.combinedClickable(
      onClick = { onClick?.invoke() },
      onLongClick = { onLongClick?.invoke() },
    )
  } else Modifier

  Card(
    modifier = Modifier
      .fillMaxWidth()
      .then(if (compact) Modifier.height(CompactCardHeight) else Modifier)
      .padding(vertical = if (compact) 0.dp else 6.dp)
      .alpha(if (deleted) 0.6f else 1f)
      .then(interactionModifier),
    shape = RoundedCornerShape(if (compact) 14.dp else 18.dp),
    colors = CardDefaults.cardColors(
      containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
    ),
  ) {
    Column(Modifier.fillMaxWidth()) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .padding(
            start = if (compact) 10.dp else 12.dp,
            end = if (compact) 10.dp else 12.dp,
            top = if (compact) 8.dp else 10.dp,
            bottom = if (compact) 4.dp else 6.dp,
          ),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          name,
          style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
          fontWeight = FontWeight.SemiBold,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        if (selected) {
          Spacer(Modifier.width(6.dp))
          Icon(
            Icons.Default.Check,
            contentDescription = tr(R.string.atlas_selected_9a976fc2),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(if (compact) 18.dp else 22.dp),
          )
        }
      }

      FilePostMedia(vm = vm, file = file, onPlay = onPlay, compact = compact)

      if (caption.isNotBlank()) {
        Text(
          caption,
          style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(
            horizontal = if (compact) 10.dp else 12.dp,
            vertical = if (compact) 6.dp else 10.dp,
          ),
          maxLines = if (compact) 1 else Int.MAX_VALUE,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
fun SelectionBottomBar(
  count: Int,
  actions: List<FileAction>,
  onClear: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier = modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState())
      .padding(horizontal = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceEvenly,
  ) {
    IconButton(onClick = onClear, modifier = Modifier.size(40.dp)) {
      Icon(Icons.Default.Close, contentDescription = tr(R.string.atlas_close_selection_b559e0ee), modifier = Modifier.size(22.dp))
    }
    actions.forEach { action ->
      IconButton(onClick = action.onClick, modifier = Modifier.size(40.dp)) {
        Icon(actionIcon(action.label), contentDescription = action.label, modifier = Modifier.size(22.dp))
      }
    }
  }
}

@Composable
fun QuotaCard(quota: QuotaDto) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(18.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
  ) {
    Column(Modifier.padding(16.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(tr(R.string.atlas_storage_9e092dda), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(
          tr(R.string.atlas_0_of_1_used_3b4502b5, formatBytes(quota.usageBytes), formatBytes(quota.quotaBytes)),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Spacer(Modifier.height(10.dp))
      LinearProgressIndicator(
        progress = { quota.fraction },
        modifier = Modifier
          .fillMaxWidth()
          .height(8.dp)
          .clip(RoundedCornerShape(4.dp)),
        color = MaterialTheme.colorScheme.primary,
        trackColor = MaterialTheme.colorScheme.surfaceVariant,
      )
    }
  }
}

@Composable
fun SectionHeader(
  title: String,
  modifier: Modifier = Modifier,
  action: String? = null,
  onAction: () -> Unit = {},
) {
  Row(
    modifier = modifier
      .fillMaxWidth()
      .padding(top = 10.dp, bottom = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      title,
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.SemiBold,
      modifier = Modifier.weight(1f),
    )
    if (action != null) {
      TextButton(onClick = onAction) { Text(action) }
    }
  }
}

@Composable
fun InitialsAvatar(initials: String, modifier: Modifier = Modifier, size: Dp = 40.dp) {
  Box(
    modifier = modifier
      .size(size)
      .clip(CircleShape)
      .background(MaterialTheme.colorScheme.primaryContainer),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      initials.take(2).uppercase(),
      style = if (size >= 64.dp) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.labelLarge,
      fontWeight = FontWeight.Bold,
      color = MaterialTheme.colorScheme.onPrimaryContainer,
    )
  }
}

@Composable
fun EmptyState(text: String, modifier: Modifier = Modifier) {
  Box(
    modifier = modifier
      .fillMaxWidth()
      .padding(32.dp),
    contentAlignment = Alignment.Center,
  ) {
    Text(
      text,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
  }
}

@Composable
fun PassphraseDialog(
  title: String,
  message: String,
  initial: String = "",
  confirmLabel: String = tr(R.string.atlas_continue_2e026239),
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
        PasswordField(
          value = value,
          onValueChange = { value = it },
          label = if (required) tr(R.string.atlas_passphrase_89950c9c) else tr(R.string.atlas_passphrase_optional_4f24ee68),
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
      TextButton(onClick = onDismiss) { Text(tr(R.string.atlas_cancel_77dfd213)) }
    },
  )
}

@Composable
fun ConfirmDialog(
  title: String,
  message: String,
  confirmLabel: String = tr(R.string.atlas_confirm_04a21221),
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
      TextButton(onClick = onDismiss) { Text(tr(R.string.atlas_cancel_77dfd213)) }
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
      TextButton(onClick = onDismiss) { Text(tr(R.string.atlas_cancel_77dfd213)) }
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
    shape = RoundedCornerShape(14.dp),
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
        TextButton(onClick = onRetry) { Text(tr(R.string.atlas_retry_9f5cd8a2)) }
      }
    }
  }
}

@Composable
fun ClickableCard(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  verticalPadding: Dp = 4.dp,
  contentPadding: Dp = 14.dp,
  content: @Composable () -> Unit,
) {
  Card(
    modifier = modifier
      .fillMaxWidth()
      .padding(vertical = verticalPadding)
      .clickable(onClick = onClick),
    shape = RoundedCornerShape(18.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
  ) {
    Box(Modifier.padding(contentPadding)) { content() }
  }
}
