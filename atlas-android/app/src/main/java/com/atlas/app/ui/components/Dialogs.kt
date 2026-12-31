package com.atlas.app.ui.components

import com.atlas.app.R

import com.atlas.app.tr

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
      val label = if (p == "view") tr(R.string.atlas_view_69bd4ef9) else tr(R.string.atlas_write_4a489327)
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
fun NewFolderDialog(
  vm: AtlasViewModel,
  parentId: String?,
  onDismiss: () -> Unit,
  onDone: () -> Unit,
) {
  var name by remember { mutableStateOf("") }
  AtlasBottomSheet(onDismiss = onDismiss) {
    Text(
      if (parentId == null) tr(R.string.atlas_new_folder_a711999b) else tr(R.string.atlas_new_subfolder_d3135a97),
      style = MaterialTheme.typography.titleLarge,
      fontWeight = FontWeight.SemiBold,
      modifier = Modifier.padding(bottom = 8.dp),
    )
    OutlinedTextField(
      value = name,
      onValueChange = { name = it },
      label = { Text(tr(R.string.atlas_folder_name_b2ce023b)) },
      singleLine = true,
      modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(12.dp))
    Button(
      onClick = {
        if (name.isBlank()) return@Button
        vm.perform(
          label = tr(R.string.atlas_creating_folder_ad45fea4),
          block = { vm.repository.createFolder(name, parentId) },
          onSuccess = {
            vm.toast(tr(R.string.atlas_folder_created_d757fede))
            onDone()
            onDismiss()
          },
        )
      },
      enabled = name.isNotBlank(),
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(tr(R.string.atlas_create_6e157c5d))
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
fun RenameFolderDialog(
  vm: AtlasViewModel,
  folder: FolderDto,
  onDismiss: () -> Unit,
  onDone: () -> Unit,
) {
  var name by remember { mutableStateOf(folder.name.orEmpty()) }
  FormDialog(
    title = tr(R.string.atlas_rename_folder_ebe08b9e),
    confirmLabel = tr(R.string.atlas_save_efc007a3),
    confirmEnabled = name.isNotBlank(),
    onDismiss = onDismiss,
    onConfirm = {
      if (name.isBlank()) return@FormDialog
      vm.perform(
        label = tr(R.string.atlas_renaming_folder_8f0d2369),
        block = { vm.repository.updateFolder(folder.id.orEmpty(), name, folder.parent_id) },
        onSuccess = {
          vm.toast(tr(R.string.atlas_folder_renamed_dad1b056))
          onDone()
          onDismiss()
        },
      )
    },
  ) {
    OutlinedTextField(
      value = name,
      onValueChange = { name = it },
      label = { Text(tr(R.string.atlas_folder_name_b2ce023b)) },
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
    title = { Text(tr(R.string.atlas_share_folder_with_user_07453b2e)) },
    text = {
      Column {
        Text(
          tr(R.string.atlas_enter_the_atlas_user_id_to_grant_or_revo_6ec3d0bb),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
          value = userId,
          onValueChange = { userId = it },
          label = { Text(tr(R.string.atlas_user_id_23bf49da)) },
          singleLine = true,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        Text(tr(R.string.atlas_permission_17857134), style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(6.dp))
        PermissionSelector(permission = permission, onChange = { permission = it })
      }
    },
    confirmButton = {
      TextButton(
        enabled = userId.isNotBlank(),
        onClick = {
          vm.perform(
            label = tr(R.string.atlas_sharing_folder_c7fbb3e0),
            block = { vm.repository.shareFolder(folderId, userId, permission) },
            onSuccess = {
              vm.toast(tr(R.string.atlas_folder_shared_1e46f067))
              onDismiss()
            },
          )
        },
      ) { Text(tr(R.string.atlas_share_09ca55ca)) }
    },
    dismissButton = {
      Row {
        TextButton(
          enabled = userId.isNotBlank(),
          onClick = {
            vm.perform(
              label = tr(R.string.atlas_revoking_folder_access_4fd12221),
              block = { vm.repository.revokeFolderShare(folderId, userId) },
              onSuccess = {
                vm.toast(tr(R.string.atlas_folder_access_revoked_b846ddab))
                onDismiss()
              },
            )
          },
        ) { Text(tr(R.string.atlas_revoke_0be72075), color = MaterialTheme.colorScheme.error) }
        TextButton(onClick = onDismiss) { Text(tr(R.string.atlas_close_bbfa773e)) }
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
    title = { Text(tr(R.string.atlas_create_share_link_3f366945)) },
    text = {
      Column {
        Text(tr(R.string.atlas_resource_0_39b4fac0, label), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(10.dp))
        Text(tr(R.string.atlas_permission_17857134), style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(6.dp))
        PermissionSelector(permission = permission, onChange = { permission = it })
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
          value = expiryHours,
          onValueChange = { expiryHours = it.filter { ch -> ch.isDigit() } },
          label = { Text(tr(R.string.atlas_expires_in_hours_1_720_4905b27d)) },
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
            localError = tr(R.string.atlas_enter_between_1_and_720_hours_6523af32)
          } else {
            vm.perform(
              label = tr(R.string.atlas_creating_share_link_dd01b2e5),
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
                vm.toast(tr(R.string.atlas_share_link_created_31d61337))
                onCreated(createdToken)
                onDismiss()
              },
            )
          }
        },
      ) { Text(tr(R.string.atlas_create_6e157c5d)) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text(tr(R.string.atlas_cancel_77dfd213)) }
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
    title = { Text(tr(R.string.atlas_share_link_created_31d61337)) },
    text = {
      Column {
        Text(tr(R.string.atlas_share_token_d4afb3fc), style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(4.dp))
        Text(token, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        Text(
          tr(R.string.atlas_anyone_with_this_token_can_access_the_sh_7190125a),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    },
    confirmButton = {
      TextButton(onClick = onOpen) { Text(tr(R.string.atlas_open_cf9b7706)) }
    },
    dismissButton = {
      Row {
        TextButton(onClick = {
          clipboard.setText(AnnotatedString(token))
          onDismiss()
        }) { Text(tr(R.string.atlas_copy_token_b3db22fa)) }
        TextButton(onClick = onDismiss) { Text(tr(R.string.atlas_close_bbfa773e)) }
      }
    },
  )
}
