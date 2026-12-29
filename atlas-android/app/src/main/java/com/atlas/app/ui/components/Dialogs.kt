package com.atlas.app.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.FolderDto
import com.atlas.app.data.formatBytes
import com.atlas.app.data.parseUrlList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun PermissionSelector(permission: String, onChange: (String) -> Unit) {
  Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    listOf("view", "write").forEach { p ->
      val label = if (p == "view") "View" else "Write"
      if (permission == p) {
        Button(onClick = { onChange(p) }, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
          Text(label)
        }
      } else {
        OutlinedButton(onClick = { onChange(p) }, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
          Text(label)
        }
      }
    }
  }
}

@Composable
fun UrlDownloadDialog(vm: AtlasViewModel, onDismiss: () -> Unit) {
  var urlText by remember { mutableStateOf("") }
  var importedUrls by remember { mutableStateOf<List<String>>(emptyList()) }
  var importedFileName by remember { mutableStateOf<String?>(null) }
  var passphrase by remember { mutableStateOf("") }
  var format by remember { mutableStateOf("bv*+ba/b") }
  var localError by remember { mutableStateOf<String?>(null) }
  val scope = rememberCoroutineScope()

  val urlListLauncher = rememberLauncherForActivityResult(
    ActivityResultContracts.OpenDocument(),
  ) { uri ->
    if (uri != null) {
      scope.launch {
        try {
          val urls = withContext(Dispatchers.IO) { vm.repository.readUrlList(uri) }
          if (urls.isEmpty()) {
            localError = "No valid http(s) URLs found in that file"
          } else {
            importedUrls = urls
            importedFileName = vm.repository.queryDisplayName(uri) ?: "URL list"
            localError = null
          }
        } catch (e: Throwable) {
          localError = e.message ?: "Could not read the selected URL list"
        }
      }
    }
  }

  FormDialog(
    title = "Download from URL",
    confirmLabel = "Download",
    confirmEnabled = urlText.isNotBlank() || importedUrls.isNotEmpty(),
    onDismiss = onDismiss,
    onConfirm = {
      localError = null
      val typed = parseUrlList(urlText)
      val combined = (importedUrls + typed).distinct()
      when {
        combined.isEmpty() -> {
          localError = "Enter at least one valid http(s) URL or pick a file with URLs"
        }
        passphrase.isNotEmpty() && (passphrase.length < 12 || passphrase.length > 128) -> {
          localError = "Passphrase must be 12-128 characters (leave blank to auto-generate)"
        }
        else -> {
          // Close immediately once the request is handed to the server; progress
          // and results appear in the top bar and Notifications screen.
          onDismiss()
          vm.downloadUrls(combined, passphrase, format)
        }
      }
    },
  ) {
    OutlinedTextField(
      value = urlText,
      onValueChange = { urlText = it },
      label = { Text("URLs (one or more)") },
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
      Text(if (importedFileName == null) "Pick file with URLs" else "Pick another URL file")
    }
    if (importedUrls.isNotEmpty()) {
      Spacer(Modifier.height(4.dp))
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
      ) {
        Text(
          "${importedUrls.size} URLs loaded${importedFileName?.let { " from $it" } ?: ""}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.weight(1f),
        )
        TextButton(onClick = {
          importedUrls = emptyList()
          importedFileName = null
        }) { Text("Clear") }
      }
    }
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
      value = passphrase,
      onValueChange = { passphrase = it },
      label = { Text("Passphrase (optional)") },
      supportingText = { Text("12-128 chars; blank = server generates one per file") },
      singleLine = true,
      modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
      value = format,
      onValueChange = { format = it },
      label = { Text("yt-dlp format") },
      singleLine = true,
      modifier = Modifier.fillMaxWidth(),
    )
    if (!localError.isNullOrBlank()) {
      Spacer(Modifier.height(8.dp))
      Text(localError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(4.dp))
    Text(
      "The server downloads, thumbnails, and v2-encrypts each file. Passphrases are stored on this device and never in the notification history.",
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
fun NewFolderDialog(
  vm: AtlasViewModel,
  parentId: String?,
  onDismiss: () -> Unit,
  onDone: () -> Unit,
) {
  var name by remember { mutableStateOf("") }
  FormDialog(
    title = if (parentId == null) "New folder" else "New subfolder",
    confirmLabel = "Create",
    confirmEnabled = name.isNotBlank(),
    onDismiss = onDismiss,
    onConfirm = {
      if (name.isBlank()) return@FormDialog
      vm.perform(
        label = "Creating folder",
        block = { vm.repository.createFolder(name, parentId) },
        onSuccess = {
          vm.toast("Folder created")
          onDone()
          onDismiss()
        },
      )
    },
  ) {
    OutlinedTextField(
      value = name,
      onValueChange = { name = it },
      label = { Text("Folder name") },
      singleLine = true,
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
fun RenameFolderDialog(
  vm: AtlasViewModel,
  folder: FolderDto,
  onDismiss: () -> Unit,
  onDone: () -> Unit,
) {
  var name by remember { mutableStateOf(folder.name.orEmpty()) }
  FormDialog(
    title = "Rename folder",
    confirmLabel = "Save",
    confirmEnabled = name.isNotBlank(),
    onDismiss = onDismiss,
    onConfirm = {
      if (name.isBlank()) return@FormDialog
      vm.perform(
        label = "Renaming folder",
        block = { vm.repository.updateFolder(folder.id.orEmpty(), name, folder.parent_id) },
        onSuccess = {
          vm.toast("Folder renamed")
          onDone()
          onDismiss()
        },
      )
    },
  ) {
    OutlinedTextField(
      value = name,
      onValueChange = { name = it },
      label = { Text("Folder name") },
      singleLine = true,
      modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
fun FolderShareDialog(
  vm: AtlasViewModel,
  folderId: String,
  onDismiss: () -> Unit,
) {
  var userId by remember { mutableStateOf("") }
  var permission by remember { mutableStateOf("view") }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Share folder with user") },
    text = {
      Column {
        Text(
          "Enter the Atlas user ID to grant or revoke access.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
          value = userId,
          onValueChange = { userId = it },
          label = { Text("User ID") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        Text("Permission", style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(6.dp))
        PermissionSelector(permission = permission, onChange = { permission = it })
      }
    },
    confirmButton = {
      TextButton(
        enabled = userId.isNotBlank(),
        onClick = {
          vm.perform(
            label = "Sharing folder",
            block = { vm.repository.shareFolder(folderId, userId, permission) },
            onSuccess = {
              vm.toast("Folder shared")
              onDismiss()
            },
          )
        },
      ) { Text("Share") }
    },
    dismissButton = {
      Row {
        TextButton(
          enabled = userId.isNotBlank(),
          onClick = {
            vm.perform(
              label = "Revoking folder access",
              block = { vm.repository.revokeFolderShare(folderId, userId) },
              onSuccess = {
                vm.toast("Folder access revoked")
                onDismiss()
              },
            )
          },
        ) { Text("Revoke", color = MaterialTheme.colorScheme.error) }
        TextButton(onClick = onDismiss) { Text("Close") }
      }
    },
  )
}

@Composable
fun CreateShareLinkDialog(
  vm: AtlasViewModel,
  resourceType: String,
  resourceId: String,
  label: String,
  onDismiss: () -> Unit,
  onCreated: (String) -> Unit,
) {
  var permission by remember { mutableStateOf("view") }
  var expiryHours by remember { mutableStateOf("168") }
  var localError by remember { mutableStateOf<String?>(null) }
  var createdToken by remember { mutableStateOf("") }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Create share link") },
    text = {
      Column {
        Text("Resource: $label", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(10.dp))
        Text("Permission", style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(6.dp))
        PermissionSelector(permission = permission, onChange = { permission = it })
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
          value = expiryHours,
          onValueChange = { expiryHours = it.filter { ch -> ch.isDigit() } },
          label = { Text("Expires in hours (1-720)") },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          modifier = Modifier.fillMaxWidth(),
        )
        if (!localError.isNullOrBlank()) {
          Spacer(Modifier.height(8.dp))
          Text(localError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = {
          localError = null
          val hours = expiryHours.toIntOrNull()
          if (hours == null || hours < 1 || hours > 720) {
            localError = "Enter between 1 and 720 hours"
          } else {
            vm.perform(
              label = "Creating share link",
              block = {
                createdToken = vm.repository.createShare(
                  resourceType = resourceType,
                  resourceId = resourceId,
                  permission = permission,
                  expiresInHours = hours,
                  label = label,
                ).token.orEmpty()
              },
              onSuccess = {
                vm.toast("Share link created")
                onCreated(createdToken)
                onDismiss()
              },
            )
          }
        },
      ) { Text("Create") }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text("Cancel") }
    },
  )
}

@Composable
fun ShareCreatedDialog(
  token: String,
  onDismiss: () -> Unit,
  onOpen: () -> Unit,
) {
  val clipboard = LocalClipboardManager.current
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Share link created") },
    text = {
      Column {
        Text("Share token", style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(4.dp))
        Text(token, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        Text(
          "Anyone with this token can access the share until it expires.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    },
    confirmButton = {
      TextButton(onClick = onOpen) { Text("Open") }
    },
    dismissButton = {
      Row {
        TextButton(onClick = {
          clipboard.setText(AnnotatedString(token))
          onDismiss()
        }) { Text("Copy token") }
        TextButton(onClick = onDismiss) { Text("Close") }
      }
    },
  )
}
