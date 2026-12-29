package com.atlas.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.crypto.VaultCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun VaultSetupDialog(
  vm: AtlasViewModel,
  onDismiss: () -> Unit,
  onCreated: (String?) -> Unit,
) {
  var passphrase by remember { mutableStateOf("") }
  var confirm by remember { mutableStateOf("") }
  var recoveryEnabled by remember { mutableStateOf(true) }
  var error by remember { mutableStateOf<String?>(null) }
  var busy by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  AlertDialog(
    onDismissRequest = { if (!busy) onDismiss() },
    title = { Text("Set up key vault") },
    text = {
      Column {
        Text(
          "Choose a vault passphrase separate from your account password. It never leaves this device and encrypts the key that protects your synced file passphrases.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
          value = passphrase,
          onValueChange = { passphrase = it },
          label = { Text("Vault passphrase (12-128 chars)") },
          singleLine = true,
          enabled = !busy,
          visualTransformation = PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
          value = confirm,
          onValueChange = { confirm = it },
          label = { Text("Confirm vault passphrase") },
          singleLine = true,
          enabled = !busy,
          visualTransformation = PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          Checkbox(
            checked = recoveryEnabled,
            onCheckedChange = { recoveryEnabled = it },
            enabled = !busy,
          )
          Text(
            "Generate a one-time recovery key",
            style = MaterialTheme.typography.bodyMedium,
          )
        }
        error?.let {
          Spacer(Modifier.height(6.dp))
          Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
      }
    },
    confirmButton = {
      Button(
        enabled = !busy && passphrase.isNotBlank() && confirm.isNotBlank(),
        onClick = {
          error = null
          when {
            passphrase.length < 12 || passphrase.length > 128 -> {
              error = "Vault passphrase must be 12-128 characters"
            }
            passphrase != confirm -> {
              error = "Vault passphrases do not match"
            }
            else -> {
              busy = true
              scope.launch {
                try {
                  val recovery = withContext(Dispatchers.IO) {
                    vm.repository.createVault(passphrase, recoveryEnabled)
                  }
                  passphrase = ""
                  confirm = ""
                  vm.toast("Key vault created")
                  onCreated(recovery)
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
      ) { Text(if (busy) "Creating…" else "Create vault") }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
    },
  )
}

@Composable
fun VaultUnlockDialog(
  vm: AtlasViewModel,
  onDismiss: () -> Unit,
) {
  var recoveryMode by remember { mutableStateOf(false) }
  var value by remember { mutableStateOf("") }
  var error by remember { mutableStateOf<String?>(null) }
  var busy by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  val clipboard = LocalClipboardManager.current

  fun applyInput(raw: String, pasted: Boolean = false) {
    error = null
    val useRecovery = recoveryMode || VaultCrypto.looksLikeRecoveryKey(raw)
    val normalized = if (useRecovery) VaultCrypto.normalizeRecoveryKeyHex(raw) else raw
    if (useRecovery && !recoveryMode) {
      recoveryMode = true
    }
    // When switching modes from a paste, strip stray whitespace/newlines.
    value = if (pasted && useRecovery) normalized else if (recoveryMode) normalized else raw
  }

  AlertDialog(
    onDismissRequest = { if (!busy) onDismiss() },
    title = { Text("Unlock key vault") },
    text = {
      Column {
        Text(
          if (recoveryMode) {
            "Enter the recovery key you saved when the vault was created."
          } else {
            "Enter your vault passphrase to load your synced file passphrases on this device."
          },
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
          value = value,
          onValueChange = { next ->
            // Auto-switch when a full recovery key is pasted into the
            // passphrase field, and normalize whitespace/newlines.
            applyInput(next, pasted = next.length > value.length + 8)
          },
          label = { Text(if (recoveryMode) "Recovery key" else "Vault passphrase") },
          singleLine = true,
          enabled = !busy,
          keyboardOptions = KeyboardOptions(
            keyboardType = if (recoveryMode) KeyboardType.Ascii else KeyboardType.Password,
          ),
          visualTransformation = if (recoveryMode) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
          TextButton(
            enabled = !busy,
            onClick = {
              recoveryMode = !recoveryMode
              value = ""
              error = null
            },
          ) {
            Text(if (recoveryMode) "Use vault passphrase instead" else "Use recovery key instead")
          }
          TextButton(
            enabled = !busy,
            onClick = {
              val clip = clipboard.getText()?.text?.trim().orEmpty()
              if (clip.isEmpty()) {
                error = "Clipboard is empty"
              } else {
                applyInput(clip, pasted = true)
              }
            },
          ) {
            Text("Paste")
          }
        }
        error?.let {
          Spacer(Modifier.height(6.dp))
          Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
      }
    },
    confirmButton = {
      Button(
        enabled = !busy && value.isNotBlank(),
        onClick = {
          error = null
          val isRecovery = recoveryMode || VaultCrypto.looksLikeRecoveryKey(value)
          if (isRecovery && !VaultCrypto.looksLikeRecoveryKey(value)) {
            error = "Recovery key must be 64 hexadecimal characters"
            return@Button
          }
          busy = true
          scope.launch {
            try {
              withContext(Dispatchers.IO) {
                if (isRecovery) {
                  vm.repository.unlockVault(
                    recoveryKeyHex = VaultCrypto.normalizeRecoveryKeyHex(value),
                  )
                } else {
                  vm.repository.unlockVault(passphrase = value)
                }
              }
              value = ""
              vm.toast("Key vault unlocked")
              onDismiss()
            } catch (e: Throwable) {
              error = vm.friendlyError(e)
            } finally {
              busy = false
            }
          }
        },
      ) { Text(if (busy) "Unlocking…" else "Unlock") }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !busy) { Text("Later") }
    },
  )
}

@Composable
fun VaultChangePassphraseDialog(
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
    title = { Text("Change vault passphrase") },
    text = {
      Column {
        OutlinedTextField(
          value = current,
          onValueChange = { current = it },
          label = { Text("Current vault passphrase") },
          singleLine = true,
          enabled = !busy,
          visualTransformation = PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
          value = next,
          onValueChange = { next = it },
          label = { Text("New vault passphrase (12-128 chars)") },
          singleLine = true,
          enabled = !busy,
          visualTransformation = PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
          value = confirm,
          onValueChange = { confirm = it },
          label = { Text("Confirm new passphrase") },
          singleLine = true,
          enabled = !busy,
          visualTransformation = PasswordVisualTransformation(),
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
          when {
            next.length < 12 || next.length > 128 -> error = "Vault passphrase must be 12-128 characters"
            next != confirm -> error = "New vault passphrases do not match"
            else -> {
              busy = true
              scope.launch {
                try {
                  withContext(Dispatchers.IO) {
                    vm.repository.changeVaultPassphrase(current, next)
                  }
                  current = ""
                  next = ""
                  confirm = ""
                  vm.toast("Vault passphrase changed")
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
      ) { Text(if (busy) "Saving…" else "Change") }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
    },
  )
}

@Composable
fun RecoveryKeyDialog(
  recoveryKey: String,
  onDismiss: () -> Unit,
) {
  val clipboard = LocalClipboardManager.current
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Vault recovery key") },
    text = {
      Column {
        Text(
          "Save this key somewhere safe and separate from your vault passphrase. It is shown only once and can unlock your vault if you forget the passphrase.",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        Text("Recovery key", style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(4.dp))
        Text(
          recoveryKey,
          style = MaterialTheme.typography.bodySmall,
          fontWeight = FontWeight.Medium,
        )
      }
    },
    confirmButton = {
      Button(onClick = onDismiss) { Text("I saved it") }
    },
    dismissButton = {
      TextButton(onClick = {
        clipboard.setText(AnnotatedString(recoveryKey))
        onDismiss()
      }) { Text("Copy key") }
    },
  )
}
