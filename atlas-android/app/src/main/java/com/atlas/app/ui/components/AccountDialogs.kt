package com.atlas.app.ui.components

import com.atlas.app.R

import com.atlas.app.tr

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.PasswordPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ChangePasswordDialog(
  vm: AtlasViewModel,
  onDismiss: () -> Unit,
) {
  var current by remember { mutableStateOf("") }
  var next by remember { mutableStateOf("") }
  var confirm by remember { mutableStateOf("") }
  var error by remember { mutableStateOf<String?>(null) }
  var busy by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  AlertDialog(
    onDismissRequest = { if (!busy) onDismiss() },
    title = { Text(tr(R.string.atlas_change_password_8c684290)) },
    text = {
      Column {
        Text(
          tr(R.string.atlas_used_to_sign_in_to_atlas_changing_it_sig_e3fd2c4f),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        PasswordField(
          value = current,
          onValueChange = { current = it; error = null },
          label = tr(R.string.atlas_current_password_19dff4da),
          enabled = !busy,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        PasswordField(
          value = next,
          onValueChange = { next = it; error = null },
          label = tr(R.string.atlas_new_password_8_72_chars_90fc1a5e),
          enabled = !busy,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        PasswordField(
          value = confirm,
          onValueChange = { confirm = it; error = null },
          label = tr(R.string.atlas_confirm_new_password_f85039fd),
          enabled = !busy,
          modifier = Modifier.fillMaxWidth(),
        )
        error?.let {
          Spacer(Modifier.height(6.dp))
          Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
      }
    },
    confirmButton = {
      Button(
        enabled = !busy && current.isNotBlank() && next.isNotBlank() && confirm.isNotBlank(),
        onClick = {
          error = null
          val validationError = try {
            PasswordPolicy.validateChange(current, next)
            null
          } catch (e: IllegalArgumentException) {
            e.message ?: tr(R.string.atlas_invalid_password_97ff6884)
          }
          when {
            validationError != null -> {
              error = validationError
            }
            next != confirm -> {
              error = tr(R.string.atlas_new_passwords_do_not_match_e9808792)
            }
            else -> {
              busy = true
              scope.launch {
                try {
                  withContext(Dispatchers.IO) {
                    vm.repository.changePassword(current, next)
                  }
                  current = ""
                  next = ""
                  confirm = ""
                  vm.toast(tr(R.string.atlas_password_changed_other_devices_were_sign_ad0fbcd1))
                  vm.loadSessions()
                  onDismiss()
                } catch (e: Throwable) {
                  error = vm.friendlyError(e)
                } finally {
                  busy = false
                }
              }
            }
          }
        },
      ) { Text(if (busy) tr(R.string.atlas_changing_a6eb2aeb) else tr(R.string.atlas_change_password_8c684290)) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !busy) { Text(tr(R.string.atlas_cancel_77dfd213)) }
    },
  )
}
