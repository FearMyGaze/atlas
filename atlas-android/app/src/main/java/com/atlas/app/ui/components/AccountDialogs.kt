package com.atlas.app.ui.components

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
    title = { Text("Change password") },
    text = {
      Column {
        Text(
          "Used to sign in to Atlas. Changing it signs out your other devices. Your vault passphrase and file encryption keys are not affected.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
          value = current,
          onValueChange = { current = it; error = null },
          label = { Text("Current password") },
          singleLine = true,
          enabled = !busy,
          visualTransformation = PasswordVisualTransformation(),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
          value = next,
          onValueChange = { next = it; error = null },
          label = { Text("New password (8-72 chars)") },
          singleLine = true,
          enabled = !busy,
          visualTransformation = PasswordVisualTransformation(),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
          value = confirm,
          onValueChange = { confirm = it; error = null },
          label = { Text("Confirm new password") },
          singleLine = true,
          enabled = !busy,
          visualTransformation = PasswordVisualTransformation(),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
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
            e.message ?: "Invalid password"
          }
          when {
            validationError != null -> {
              error = validationError
            }
            next != confirm -> {
              error = "New passwords do not match"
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
                  vm.toast("Password changed. Other devices were signed out.")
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
      ) { Text(if (busy) "Changing…" else "Change password") }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
    },
  )
}
