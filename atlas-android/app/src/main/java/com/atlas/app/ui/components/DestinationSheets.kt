package com.atlas.app.ui.components

import com.atlas.app.R

import com.atlas.app.tr

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.FolderDto
import com.atlas.app.data.parseUrlList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AtlasBottomSheet(
  onDismiss: () -> Unit,
  content: @Composable ColumnScope.() -> Unit,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(start = 16.dp, end = 16.dp, bottom = 28.dp),
      content = content,
    )
  }
}

data class FolderOption(val folder: FolderDto, val depth: Int)

fun flattenFolderOptions(folders: List<FolderDto>): List<FolderOption> {
  val byParent = folders.groupBy { it.parent_id?.takeIf { it.isNotBlank() } }
  val out = mutableListOf<FolderOption>()
  val visited = mutableSetOf<String>()
  fun visit(parentId: String?, depth: Int) {
    byParent[parentId].orEmpty()
      .sortedBy { it.displayName().lowercase() }
      .forEach { folder ->
        val id = folder.id?.takeIf { it.isNotBlank() } ?: return@forEach
        if (!visited.add(id)) return@forEach
        out += FolderOption(folder, depth)
        visit(id, depth + 1)
      }
  }
  visit(null, 0)
  folders
    .filter { folder -> folder.id?.let { it.isNotBlank() && it !in visited } == true }
    .sortedBy { it.displayName().lowercase() }
    .forEach { folder ->
      val id = folder.id ?: return@forEach
      visited.add(id)
      out += FolderOption(folder, 0)
      visit(id, 1)
    }
  return out
}

@Composable
fun FolderDestinationPicker(
  folders: List<FolderDto>,
  selectedFolderId: String?,
  onSelect: (String?) -> Unit,
  modifier: Modifier = Modifier,
) {
  val options = remember(folders) { flattenFolderOptions(folders) }
  val byId = remember(folders) { folders.associateBy { it.id.orEmpty() } }
  fun fullPath(folder: FolderDto): String {
    val parts = mutableListOf<String>()
    var current: FolderDto? = folder
    var guard = 0
    while (current != null && guard++ < 64) {
      val name = current.displayName()
      if (name.isNotBlank()) parts.add(name)
      current = current.parent_id?.takeIf { it.isNotBlank() }?.let { byId[it] }
    }
    return parts.asReversed().joinToString(" / ")
  }
  val selectedLabel = if (selectedFolderId == null) {
    tr(R.string.atlas_files_root_6d7fcd1a)
  } else {
    byId[selectedFolderId]?.let { fullPath(it) } ?: tr(R.string.atlas_files_root_6d7fcd1a)
  }
  var expanded by remember { mutableStateOf(false) }
  Column(modifier = modifier.fillMaxWidth()) {
    Text(
      tr(R.string.atlas_store_in_3fd9d841),
      style = MaterialTheme.typography.labelLarge,
      color = MaterialTheme.colorScheme.primary,
      fontWeight = FontWeight.Medium,
    )
    Spacer(Modifier.height(4.dp))
    Box(Modifier.fillMaxWidth()) {
      OutlinedButton(
        onClick = { expanded = true },
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text(
          selectedLabel,
          modifier = Modifier.weight(1f),
          maxLines = 2,
        )
        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
      }
      DropdownMenu(
        expanded = expanded,
        onDismissRequest = { expanded = false },
        modifier = Modifier.width(300.dp),
      ) {
        DropdownMenuItem(
          text = { Text(tr(R.string.atlas_files_root_6d7fcd1a)) },
          onClick = {
            expanded = false
            onSelect(null)
          },
        )
        options.forEach { option ->
          val folder = option.folder
          val path = fullPath(folder)
          DropdownMenuItem(
            text = {
              Text(
                text = if (option.depth > 0) "↳ ${path}" else path,
                style = MaterialTheme.typography.bodyMedium,
              )
            },
            onClick = {
              expanded = false
              onSelect(folder.id)
            },
          )
        }
      }
    }
  }
}

@Composable
fun UploadFilesSheet(
  folders: List<FolderDto>,
  initialFolderId: String?,
  onDismiss: () -> Unit,
  onPickFiles: (String?) -> Unit,
  onPickFolder: (String?) -> Unit,
) {
  val validInitial = initialFolderId?.takeIf { id -> folders.any { it.id == id } }
  var selectedFolderId by remember { mutableStateOf(validInitial) }

  AtlasBottomSheet(onDismiss = onDismiss) {
    Text(
      tr(R.string.atlas_upload_8bdf057f),
      style = MaterialTheme.typography.titleLarge,
      fontWeight = FontWeight.SemiBold,
      modifier = Modifier.padding(bottom = 4.dp),
    )
    Text(
      tr(R.string.atlas_choose_a_destination_folder_before_picki_eb6aa451),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(bottom = 12.dp),
    )
    FolderDestinationPicker(
      folders = folders,
      selectedFolderId = selectedFolderId,
      onSelect = { selectedFolderId = it },
    )
    Spacer(Modifier.height(16.dp))
    Button(
      onClick = { onPickFiles(selectedFolderId) },
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(tr(R.string.atlas_upload_files_41aca16f))
    }
    Spacer(Modifier.height(8.dp))
    OutlinedButton(
      onClick = { onPickFolder(selectedFolderId) },
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(tr(R.string.atlas_upload_folder_e77a1496))
    }
    Spacer(Modifier.height(4.dp))
    TextButton(
      onClick = onDismiss,
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(tr(R.string.atlas_cancel_77dfd213))
    }
  }
}

@Composable
fun UrlDownloadSheet(
  vm: AtlasViewModel,
  folders: List<FolderDto>,
  initialFolderId: String?,
  onDismiss: () -> Unit,
  onFinished: () -> Unit = {},
) {
  var urlText by remember { mutableStateOf("") }
  var importedUrls by remember { mutableStateOf<List<String>>(emptyList()) }
  var importedFileName by remember { mutableStateOf<String?>(null) }
  var passphrase by remember { mutableStateOf("") }
  var format by remember { mutableStateOf("bv*+ba/b") }
  var localError by remember { mutableStateOf<String?>(null) }
  val validInitial = initialFolderId?.takeIf { id -> folders.any { it.id == id } }
  var selectedFolderId by remember { mutableStateOf(validInitial) }
  val scope = rememberCoroutineScope()

  val urlListLauncher = rememberLauncherForActivityResult(
    ActivityResultContracts.OpenDocument(),
  ) { uri ->
    if (uri != null) {
      scope.launch {
        try {
          val urls = withContext(Dispatchers.IO) { vm.repository.readUrlList(uri) }
          if (urls.isEmpty()) {
            localError = tr(R.string.atlas_no_valid_http_s_urls_found_in_that_file_c55941d0)
          } else {
            importedUrls = urls
            importedFileName = vm.repository.queryDisplayName(uri) ?: tr(R.string.atlas_url_list_6d5ddf6c)
            localError = null
          }
        } catch (e: Throwable) {
          localError = e.message ?: tr(R.string.atlas_could_not_read_the_selected_url_list_49fb55d6)
        }
      }
    }
  }

  fun submit() {
    localError = null
    val typed = parseUrlList(urlText)
    val combined = (importedUrls + typed).distinct()
    when {
      combined.isEmpty() -> {
        localError = tr(R.string.atlas_enter_at_least_one_valid_http_s_url_or_p_b377faf3)
      }
      passphrase.isNotEmpty() && (passphrase.length < 12 || passphrase.length > 128) -> {
        localError = tr(R.string.atlas_passphrase_must_be_12_128_characters_lea_412a9f43)
      }
      else -> {
        onDismiss()
        vm.downloadUrls(combined, passphrase, format, selectedFolderId, onFinished)
      }
    }
  }

  AtlasBottomSheet(onDismiss = onDismiss) {
    Text(
      tr(R.string.atlas_download_from_url_279875ba),
      style = MaterialTheme.typography.titleLarge,
      fontWeight = FontWeight.SemiBold,
      modifier = Modifier.padding(bottom = 8.dp),
    )
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(max = 520.dp)
        .verticalScroll(rememberScrollState()),
    ) {
      OutlinedTextField(
        value = urlText,
        onValueChange = { urlText = it },
        label = { Text(tr(R.string.atlas_urls_one_or_more_f0adb875)) },
        placeholder = { Text("https://example.com/video\nhttps://...") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        minLines = 2,
        maxLines = 4,
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(Modifier.height(8.dp))
      OutlinedButton(
        onClick = { urlListLauncher.launch(arrayOf("text/*", "application/octet-stream")) },
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text(if (importedFileName == null) tr(R.string.atlas_pick_file_with_urls_d4bf1fd9) else tr(R.string.atlas_pick_another_url_file_724c0f63))
      }
      if (importedUrls.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            "${importedUrls.size} URLs loaded${importedFileName?.let { " from ${it}" } ?: ""}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
          )
          TextButton(onClick = {
            importedUrls = emptyList()
            importedFileName = null
          }) { Text(tr(R.string.atlas_clear_719ea396)) }
        }
      }
      Spacer(Modifier.height(8.dp))
      PasswordField(
        value = passphrase,
        onValueChange = { passphrase = it },
        label = tr(R.string.atlas_passphrase_optional_4f24ee68),
        supportingText = tr(R.string.atlas_12_128_chars_blank_generated_on_this_dev_c068dd37),
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(Modifier.height(8.dp))
      OutlinedTextField(
        value = format,
        onValueChange = { format = it },
        label = { Text(tr(R.string.atlas_yt_dlp_format_2de02aae)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(Modifier.height(12.dp))
      FolderDestinationPicker(
        folders = folders,
        selectedFolderId = selectedFolderId,
        onSelect = { selectedFolderId = it },
      )
      if (!localError.isNullOrBlank()) {
        Spacer(Modifier.height(8.dp))
        Text(localError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
      }
      Spacer(Modifier.height(4.dp))
      Text(
        tr(R.string.atlas_the_server_downloads_thumbnails_and_v2_e_3310683d),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    Spacer(Modifier.height(12.dp))
    Button(
      onClick = { submit() },
      enabled = urlText.isNotBlank() || importedUrls.isNotEmpty(),
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(tr(R.string.atlas_download_a479c9c3))
    }
    Spacer(Modifier.height(4.dp))
    TextButton(
      onClick = onDismiss,
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(tr(R.string.atlas_cancel_77dfd213))
    }
  }
}
