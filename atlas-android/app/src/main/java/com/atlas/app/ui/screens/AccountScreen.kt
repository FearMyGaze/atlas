package com.atlas.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.atlas.app.AtlasViewModel
import com.atlas.app.BiometricAuth
import com.atlas.app.data.QuotaDto
import com.atlas.app.data.SessionDto
import com.atlas.app.ui.components.ChangePasswordDialog
import com.atlas.app.ui.components.ConfirmDialog
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.QuotaCard
import com.atlas.app.ui.components.RecoveryKeyDialog
import com.atlas.app.ui.components.VaultChangePassphraseDialog
import com.atlas.app.ui.components.VaultSetupDialog
import com.atlas.app.ui.components.VaultUnlockDialog

@Composable
fun AccountScreen(vm: AtlasViewModel) {
  val state by vm.state.collectAsState()
  val sessionsLoad by vm.sessions.collectAsState()
  val vaultUnlocked by vm.vaultUnlocked.collectAsState()
  val clipboard = LocalClipboardManager.current
  val activity = LocalActivity.current as? FragmentActivity

  var revokeTarget by remember { mutableStateOf<SessionDto?>(null) }
  var showSignOut by remember { mutableStateOf(false) }
  var showDeleteAccount by remember { mutableStateOf(false) }
  var lockBusy by remember { mutableStateOf(false) }
  var showVaultSetup by remember { mutableStateOf(false) }
  var showVaultUnlock by remember { mutableStateOf(false) }
  var showVaultChange by remember { mutableStateOf(false) }
  var showPasswordChange by remember { mutableStateOf(false) }
  var recoveryKeyToShow by remember { mutableStateOf<String?>(null) }

  LaunchedEffect(Unit) {
    vm.loadSessions()
    vm.refreshAccountQuietly()
  }

  val auth = state.auth
  val currentSessionId = auth?.sessionId

  LazyColumn(
    modifier = Modifier.fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
  ) {
    item {
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(Modifier.padding(14.dp)) {
          Text("Account", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
          Spacer(Modifier.height(8.dp))
          Text(
            auth?.user?.email ?: "unknown email",
            style = MaterialTheme.typography.bodyLarge,
          )
          val userId = auth?.user?.id.orEmpty()
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
              "User ID: $userId",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.weight(1f),
            )
            if (userId.isNotBlank()) {
              TextButton(onClick = {
                clipboard.setText(AnnotatedString(userId))
                vm.toast("User ID copied")
              }) { Text("Copy") }
            }
          }
          Text(
            "Tier: ${auth?.user?.tier ?: "free"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Spacer(Modifier.height(8.dp))
          Text(
            "Server: ${state.serverUrl}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      Spacer(Modifier.height(8.dp))
      QuotaCard(auth?.quota ?: QuotaDto())
      Spacer(Modifier.height(8.dp))
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(14.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(Modifier.weight(1f)) {
            Text(
              "Biometric app lock",
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
            )
            Text(
              if (state.biometricLockEnabled) {
                "Atlas asks for biometrics when opened or returned to."
              } else {
                "Require fingerprint or face authentication to view the app."
              },
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Switch(
            checked = state.biometricLockEnabled,
            enabled = !lockBusy,
            onCheckedChange = { target ->
              val act = activity
              if (act == null) {
                vm.toast("Biometric prompt is unavailable")
              } else if (target && !BiometricAuth.isAvailable(act)) {
                vm.toast("No biometrics enrolled. Add one in system settings first.")
              } else if (!target && !BiometricAuth.isAvailable(act)) {
                vm.setBiometricLockEnabled(false)
                vm.toast("Biometric app lock disabled")
              } else {
                lockBusy = true
                BiometricAuth.authenticate(
                  activity = act,
                  title = if (target) "Enable app lock" else "Disable app lock",
                  subtitle = "Confirm your identity to continue",
                  onSuccess = {
                    lockBusy = false
                    vm.setBiometricLockEnabled(target)
                    vm.toast(if (target) "Biometric app lock enabled" else "Biometric app lock disabled")
                  },
                  onError = { message ->
                    lockBusy = false
                    if (message != "Authentication cancelled") vm.toast(message)
                  },
                )
              }
            },
          )
        }
      }
      Spacer(Modifier.height(8.dp))
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(Modifier.padding(14.dp)) {
          Text(
            "Encrypted key vault",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
          )
          Spacer(Modifier.height(4.dp))
          Text(
            when {
              state.vault == null ->
                "Not set up. Create a separate vault passphrase to sync file passphrases across your devices without giving the server access to them."
              vaultUnlocked ->
                "Unlocked. Your file passphrases are wrapped with a device-independent vault key and synced across your devices."
              else ->
                "Locked. Enter your vault passphrase to load synced file passphrases on this device."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Spacer(Modifier.height(8.dp))
          if (state.vault == null) {
            Button(onClick = { showVaultSetup = true }) { Text("Set up vault") }
          } else if (vaultUnlocked) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              OutlinedButton(onClick = { vm.lockVault() }) { Text("Lock vault") }
              OutlinedButton(onClick = { showVaultChange = true }) { Text("Change passphrase") }
            }
          } else {
            Button(onClick = { showVaultUnlock = true }) { Text("Unlock vault") }
          }
        }
      }
      Spacer(Modifier.height(8.dp))
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(Modifier.padding(14.dp)) {
          Text(
            "Account password",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
          )
          Spacer(Modifier.height(4.dp))
          Text(
            "Used to sign in. Changing it signs out your other devices. It is separate from your vault passphrase.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Spacer(Modifier.height(8.dp))
          OutlinedButton(onClick = { showPasswordChange = true }) { Text("Change password") }
        }
      }
      Spacer(Modifier.height(8.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Button(
          onClick = {
            vm.refreshAccount()
            vm.loadSessions()
          },
          modifier = Modifier.weight(1f),
        ) { Text("Refresh") }
        OutlinedButton(
          onClick = { showSignOut = true },
          modifier = Modifier.weight(1f),
        ) { Text("Sign out") }
      }
      Spacer(Modifier.height(16.dp))
      Text("Active sessions", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
      Spacer(Modifier.height(4.dp))
    }

    val error = sessionsLoad.error
    when {
      sessionsLoad.loading && sessionsLoad.data == null -> item {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
      }
      error != null -> item {
        ErrorBanner(error, onRetry = { vm.loadSessions() })
      }
      else -> {
        val sessions = sessionsLoad.data.orEmpty()
        if (sessions.isEmpty()) {
          item {
            Text(
              "No active sessions reported by the server.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(vertical = 8.dp),
            )
          }
        } else {
          items(sessions, key = { "session-${it.id}" }) { session ->
            Card(
              modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
              colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
              Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                  Text(
                    session.device_name?.takeIf { it.isNotBlank() } ?: "Unknown device",
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                  )
                  Text(
                    if (session.id == currentSessionId) "This device" else if (session.approved == false) "Pending" else "Approved",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (session.approved == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                  )
                }
                val details = listOfNotNull(
                  session.ip?.takeIf { it.isNotBlank() },
                  session.created_at?.takeIf { it.isNotBlank() },
                  session.user_agent?.takeIf { it.isNotBlank() }?.take(80),
                ).joinToString(" • ")
                if (details.isNotBlank()) {
                  Text(
                    details,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
                Text(
                  "Session: ${session.id}",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  maxLines = 1,
                )
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                  session.id?.let { sid ->
                    TextButton(onClick = {
                      clipboard.setText(AnnotatedString(sid))
                      vm.toast("Session ID copied")
                    }) { Text("Copy ID") }
                  }
                  if (session.id != currentSessionId) {
                    TextButton(onClick = { revokeTarget = session }) {
                      Text("Revoke", color = MaterialTheme.colorScheme.error)
                    }
                  }
                }
              }
            }
          }
        }
      }
    }

    item {
      Spacer(Modifier.height(20.dp))
      Text("Encryption", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
      Spacer(Modifier.height(4.dp))
      Text(
        "Uploads are encrypted on this device with Argon2id + XChaCha20-Poly1305 (Atlas v2) before being sent to the server. Legacy AES-256-CTR + HMAC-SHA256 files remain decryptable. Per-file passphrases are protected by the Android Keystore; with the key vault unlocked they are also wrapped with your vault key and synced client-side across devices. The server never sees your vault passphrase, vault key, recovery key, or file passphrases.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(24.dp))
      OutlinedButton(
        onClick = { showDeleteAccount = true },
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text("Delete account", color = MaterialTheme.colorScheme.error)
      }
      Spacer(Modifier.height(16.dp))
    }
  }

  revokeTarget?.let { session ->
    ConfirmDialog(
      title = "Revoke session?",
      message = "Revoke \"${session.device_name ?: session.id}\"? That device will be signed out.",
      confirmLabel = "Revoke",
      destructive = true,
      onDismiss = { revokeTarget = null },
      onConfirm = {
        val sid = session.id.orEmpty()
        revokeTarget = null
        val wasCurrent = sid == currentSessionId
        vm.perform(
          label = "Revoking session",
          block = { vm.repository.revokeSession(sid) },
          onSuccess = {
            vm.toast("Session revoked")
            if (!wasCurrent) vm.loadSessions()
          },
        )
      },
    )
  }
  if (showSignOut) {
    ConfirmDialog(
      title = "Sign out?",
      message = "Sign out on this device? Locally remembered passphrases for uploaded files will be cleared.",
      confirmLabel = "Sign out",
      onDismiss = { showSignOut = false },
      onConfirm = {
        showSignOut = false
        vm.logout()
      },
    )
  }
  if (showDeleteAccount) {
    ConfirmDialog(
      title = "Delete account?",
      message = "This permanently deletes your account, files, folders, shares, and quota record on the server. This cannot be undone.",
      confirmLabel = "Delete account",
      destructive = true,
      onDismiss = { showDeleteAccount = false },
      onConfirm = {
        showDeleteAccount = false
        vm.deleteAccount()
      },
    )
  }
  if (showVaultSetup) {
    VaultSetupDialog(
      vm = vm,
      onDismiss = { showVaultSetup = false },
      onCreated = { recovery -> recoveryKeyToShow = recovery },
    )
  }
  if (showVaultUnlock) {
    VaultUnlockDialog(vm = vm, onDismiss = { showVaultUnlock = false })
  }
  if (showVaultChange) {
    VaultChangePassphraseDialog(vm = vm, onDismiss = { showVaultChange = false })
  }
  if (showPasswordChange) {
    ChangePasswordDialog(vm = vm, onDismiss = { showPasswordChange = false })
  }
  recoveryKeyToShow?.let { key ->
    RecoveryKeyDialog(recoveryKey = key, onDismiss = { recoveryKeyToShow = null })
  }
}
