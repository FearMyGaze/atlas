package com.atlas.app.ui.components

import com.atlas.app.R

import com.atlas.app.tr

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
    title = { Text(tr(R.string.atlas_set_up_key_vault_907fa994)) },
    text = {
      Column {
        Text(
          tr(R.string.atlas_choose_a_vault_passphrase_separate_from_d4bb0978),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        PasswordField(
          value = passphrase,
          onValueChange = { passphrase = it },
          label = tr(R.string.atlas_vault_passphrase_12_128_chars_d369955f),
          enabled = !busy,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        PasswordField(
          value = confirm,
          onValueChange = { confirm = it },
          label = tr(R.string.atlas_confirm_vault_passphrase_47a3624f),
          enabled = !busy,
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
            tr(R.string.atlas_generate_a_one_time_recovery_key_e1f88008),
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
              error = tr(R.string.atlas_vault_passphrase_must_be_12_128_characte_b95abf9a)
            }
            passphrase != confirm -> {
              error = tr(R.string.atlas_vault_passphrases_do_not_match_5a71d05a)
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
                  vm.toast(tr(R.string.atlas_key_vault_created_57f6e8c3))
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
      ) { Text(if (busy) tr(R.string.atlas_creating_94d7d8ee) else tr(R.string.atlas_create_vault_cd830346)) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !busy) { Text(tr(R.string.atlas_cancel_77dfd213)) }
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
    title = { Text(tr(R.string.atlas_unlock_key_vault_32eb63dd)) },
    text = {
      Column {
        Text(
          if (recoveryMode) {
            tr(R.string.atlas_enter_the_recovery_key_you_saved_when_th_e9518140)
          } else {
            tr(R.string.atlas_enter_your_vault_passphrase_to_load_your_11c76aa0)
          },
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        if (recoveryMode) {
          OutlinedTextField(
            value = value,
            onValueChange = { next ->
              applyInput(next, pasted = next.length > value.length + 8)
            },
            label = { Text(tr(R.string.atlas_recovery_key_2e524a4f)) },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            modifier = Modifier.fillMaxWidth(),
          )
        } else {
          PasswordField(
            value = value,
            onValueChange = { next ->
              applyInput(next, pasted = next.length > value.length + 8)
            },
            label = tr(R.string.atlas_vault_passphrase_00bc155a),
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
          )
        }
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
            Text(if (recoveryMode) tr(R.string.atlas_use_vault_passphrase_instead_995b5bd6) else tr(R.string.atlas_use_recovery_key_instead_47b5dcad))
          }
          TextButton(
            enabled = !busy,
            onClick = {
              val clip = clipboard.getText()?.text?.trim().orEmpty()
              if (clip.isEmpty()) {
                error = tr(R.string.atlas_clipboard_is_empty_576f7016)
              } else {
                applyInput(clip, pasted = true)
              }
            },
          ) {
            Text(tr(R.string.atlas_paste_db248300))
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
            error = tr(R.string.atlas_recovery_key_must_be_64_hexadecimal_char_e220db05)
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
              vm.toast(tr(R.string.atlas_key_vault_unlocked_ab5c997b))
              onDismiss()
            } catch (e: Throwable) {
              error = vm.friendlyError(e)
            } finally {
              busy = false
            }
          }
        },
      ) { Text(if (busy) tr(R.string.atlas_unlocking_df526fa3) else tr(R.string.atlas_unlock_1526a17e)) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !busy) { Text(tr(R.string.atlas_later_56e2f5d3)) }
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
    title = { Text(tr(R.string.atlas_change_vault_passphrase_70345b99)) },
    text = {
      Column {
        PasswordField(
          value = current,
          onValueChange = { current = it },
          label = tr(R.string.atlas_current_vault_passphrase_c5f4d0e9),
          enabled = !busy,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        PasswordField(
          value = next,
          onValueChange = { next = it },
          label = tr(R.string.atlas_new_vault_passphrase_12_128_chars_c513c9e1),
          enabled = !busy,
          modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        PasswordField(
          value = confirm,
          onValueChange = { confirm = it },
          label = tr(R.string.atlas_confirm_new_passphrase_0057bb5e),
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
          when {
            next.length < 12 || next.length > 128 -> error = tr(R.string.atlas_vault_passphrase_must_be_12_128_characte_b95abf9a)
            next != confirm -> error = tr(R.string.atlas_new_vault_passphrases_do_not_match_5299aadb)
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
                  vm.toast(tr(R.string.atlas_vault_passphrase_changed_3b00d496))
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
      ) { Text(if (busy) tr(R.string.atlas_saving_56a2285c) else tr(R.string.atlas_change_64fbd995)) }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !busy) { Text(tr(R.string.atlas_cancel_77dfd213)) }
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
    title = { Text(tr(R.string.atlas_vault_recovery_key_1c8f3ae8)) },
    text = {
      Column {
        Text(
          tr(R.string.atlas_save_this_key_somewhere_safe_and_separat_2f1a77aa),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        Text(tr(R.string.atlas_recovery_key_2e524a4f), style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(4.dp))
        Text(
          recoveryKey,
          style = MaterialTheme.typography.bodySmall,
          fontWeight = FontWeight.Medium,
        )
      }
    },
    confirmButton = {
      Button(onClick = onDismiss) { Text(tr(R.string.atlas_i_saved_it_3e225552)) }
    },
    dismissButton = {
      TextButton(onClick = {
        clipboard.setText(AnnotatedString(recoveryKey))
        onDismiss()
      }) { Text(tr(R.string.atlas_copy_key_dab7162a)) }
    },
  )
}
