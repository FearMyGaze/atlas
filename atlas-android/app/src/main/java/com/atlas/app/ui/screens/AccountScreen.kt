package com.atlas.app.ui.screens

import com.atlas.app.R

import com.atlas.app.tr

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.fragment.app.FragmentActivity
import com.atlas.app.AtlasViewModel
import com.atlas.app.BiometricAuth
import com.atlas.app.data.QuotaDto
import com.atlas.app.data.SessionDto
import com.atlas.app.ui.components.ChangePasswordDialog
import com.atlas.app.ui.components.ConfirmDialog
import com.atlas.app.ui.components.ErrorBanner
import com.atlas.app.ui.components.InitialsAvatar
import com.atlas.app.ui.components.QuotaCard
import com.atlas.app.ui.components.RecoveryKeyDialog
import com.atlas.app.ui.components.VaultChangePassphraseDialog
import com.atlas.app.ui.components.VaultSetupDialog
import com.atlas.app.ui.components.VaultUnlockDialog

@Composable
fun AccountScreen(
  vm: AtlasViewModel,
  onOpenShared: () -> Unit = {},
  onOpenLinks: () -> Unit = {},
  onOpenNotifications: () -> Unit = {},
  onOpenDeleted: () -> Unit = {},
) {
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
      val email = auth?.user?.email.orEmpty()
      val initials = email.substringBefore('@').take(2).ifBlank { "A" }
      Card(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 20.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          InitialsAvatar(initials, size = 72.dp)
          Spacer(Modifier.height(12.dp))
          Text(
            email.ifBlank { tr(R.string.atlas_unknown_email_8051a539) },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
          )
          Spacer(Modifier.height(2.dp))
          Text(
            tr(R.string.atlas_tier_0_08d7c12a, auth?.user?.tier ?: "free"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Spacer(Modifier.height(10.dp))
          val userId = auth?.user?.id.orEmpty()
          Row(
            modifier = Modifier
              .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
              .background(MaterialTheme.colorScheme.surfaceVariant)
              .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              tr(R.string.atlas_id_0_d441bed2, userId),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
            )
            if (userId.isNotBlank()) {
              TextButton(onClick = {
                clipboard.setText(AnnotatedString(userId))
                vm.toast(tr(R.string.atlas_user_id_copied_9cc7543e))
              }) { Text(tr(R.string.atlas_copy_af74f7c5)) }
            }
          }
          Spacer(Modifier.height(6.dp))
          Text(
            tr(R.string.atlas_server_0_8757a797, state.serverUrl),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
          )
        }
      }
      Spacer(Modifier.height(10.dp))
      QuotaCard(auth?.quota ?: QuotaDto())
      Spacer(Modifier.height(8.dp))
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(Modifier.fillMaxWidth()) {
          AccountNavRow(
            label = tr(R.string.atlas_shared_with_you_72f2b0df),
            icon = Icons.Default.Share,
            onClick = onOpenShared,
          )
          HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
          AccountNavRow(
            label = tr(R.string.atlas_share_links_efb6d401),
            icon = Icons.Default.Send,
            onClick = onOpenLinks,
          )
          HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
          AccountNavRow(
            label = tr(R.string.atlas_notifications_753a22b2),
            icon = Icons.Default.Notifications,
            onClick = onOpenNotifications,
          )
          HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
          AccountNavRow(
            label = tr(R.string.atlas_recently_deleted_c15ad198),
            icon = Icons.Default.Delete,
            onClick = onOpenDeleted,
          )
        }
      }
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
              tr(R.string.atlas_biometric_app_lock_692164c4),
              style = MaterialTheme.typography.titleSmall,
              fontWeight = FontWeight.SemiBold,
            )
            Text(
              if (state.biometricLockEnabled) {
                tr(R.string.atlas_atlas_asks_for_biometrics_when_opened_or_4fc48997)
              } else {
                tr(R.string.atlas_require_fingerprint_or_face_authenticati_b719cf5a)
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
                vm.toast(tr(R.string.atlas_biometric_prompt_is_unavailable_142d74aa))
              } else if (target && !BiometricAuth.isAvailable(act)) {
                vm.toast(tr(R.string.atlas_no_biometrics_enrolled_add_one_in_system_11621401))
              } else if (!target && !BiometricAuth.isAvailable(act)) {
                vm.setBiometricLockEnabled(false)
                vm.toast(tr(R.string.atlas_biometric_app_lock_disabled_2920be7b))
              } else {
                lockBusy = true
                BiometricAuth.authenticate(
                  activity = act,
                  title = if (target) tr(R.string.atlas_enable_app_lock_6472dbef) else tr(R.string.atlas_disable_app_lock_fd645dd9),
                  subtitle = tr(R.string.atlas_confirm_your_identity_to_continue_aadf140b),
                  onSuccess = {
                    lockBusy = false
                    vm.setBiometricLockEnabled(target)
                    vm.toast(if (target) tr(R.string.atlas_biometric_app_lock_enabled_348951fe) else tr(R.string.atlas_biometric_app_lock_disabled_2920be7b))
                  },
                  onError = { message ->
                    lockBusy = false
                    if (message != tr(R.string.atlas_authentication_cancelled_644f2461)) vm.toast(message)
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
            tr(R.string.atlas_encrypted_key_vault_23e2df09),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
          )
          Spacer(Modifier.height(4.dp))
          Text(
            when {
              state.vault == null ->
                tr(R.string.atlas_not_set_up_create_a_separate_vault_passp_fc9cd190)
              vaultUnlocked ->
                tr(R.string.atlas_unlocked_your_file_passphrases_are_wrapp_85016b6a)
              else ->
                tr(R.string.atlas_locked_enter_your_vault_passphrase_to_lo_20ec3d2c)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Spacer(Modifier.height(8.dp))
          if (state.vault == null) {
            Button(onClick = { showVaultSetup = true }) { Text(tr(R.string.atlas_set_up_vault_b3bff28e)) }
          } else if (vaultUnlocked) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              OutlinedButton(onClick = { vm.lockVault() }) { Text(tr(R.string.atlas_lock_vault_20e099ad)) }
              OutlinedButton(onClick = { showVaultChange = true }) { Text(tr(R.string.atlas_change_passphrase_dd00d696)) }
            }
          } else {
            Button(onClick = { showVaultUnlock = true }) { Text(tr(R.string.atlas_unlock_vault_081df625)) }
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
            tr(R.string.atlas_account_password_5d0f64e8),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
          )
          Spacer(Modifier.height(4.dp))
          Text(
            tr(R.string.atlas_used_to_sign_in_changing_it_signs_out_yo_4dfb3bf3),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Spacer(Modifier.height(8.dp))
          OutlinedButton(onClick = { showPasswordChange = true }) { Text(tr(R.string.atlas_change_password_8c684290)) }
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
        ) { Text(tr(R.string.atlas_refresh_56e3badc)) }
        OutlinedButton(
          onClick = { showSignOut = true },
          modifier = Modifier.weight(1f),
        ) { Text(tr(R.string.atlas_sign_out_dc1649a1)) }
      }
      Spacer(Modifier.height(16.dp))
      Text(tr(R.string.atlas_active_sessions_e58e7782), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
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
              tr(R.string.atlas_no_active_sessions_reported_by_the_serve_b84f87b5),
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
                    session.device_name?.takeIf { it.isNotBlank() } ?: tr(R.string.atlas_unknown_device_7af13b29),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                  )
                  Text(
                    if (session.id == currentSessionId) tr(R.string.atlas_this_device_fa5a6dd9) else if (session.approved == false) tr(R.string.atlas_pending_96f608c1) else tr(R.string.atlas_approved_41b81eb8),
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
                  tr(R.string.atlas_session_0_8090357e, session.id.orEmpty()),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  maxLines = 1,
                )
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                  session.id?.let { sid ->
                    TextButton(onClick = {
                      clipboard.setText(AnnotatedString(sid))
                      vm.toast(tr(R.string.atlas_session_id_copied_f022db9c))
                    }) { Text(tr(R.string.atlas_copy_id_c44623f3)) }
                  }
                  if (session.id != currentSessionId) {
                    TextButton(onClick = { revokeTarget = session }) {
                      Text(tr(R.string.atlas_revoke_0be72075), color = MaterialTheme.colorScheme.error)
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
      Text(tr(R.string.atlas_encryption_0af149c2), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
      Spacer(Modifier.height(4.dp))
      Text(
        tr(R.string.atlas_uploads_are_encrypted_on_this_device_wit_49f9ffbf),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(24.dp))
      OutlinedButton(
        onClick = { showDeleteAccount = true },
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text(tr(R.string.atlas_delete_account_1753c206), color = MaterialTheme.colorScheme.error)
      }
      Spacer(Modifier.height(16.dp))
    }
  }

  revokeTarget?.let { session ->
    ConfirmDialog(
      title = tr(R.string.atlas_revoke_session_3c0e5c6e),
      message = tr(R.string.atlas_revoke_0_that_device_will_be_signed_out_7490589e, session.device_name ?: session.id.orEmpty()),
      confirmLabel = tr(R.string.atlas_revoke_0be72075),
      destructive = true,
      onDismiss = { revokeTarget = null },
      onConfirm = {
        val sid = session.id.orEmpty()
        revokeTarget = null
        val wasCurrent = sid == currentSessionId
        vm.perform(
          label = tr(R.string.atlas_revoking_session_53384ac2),
          block = { vm.repository.revokeSession(sid) },
          onSuccess = {
            vm.toast(tr(R.string.atlas_session_revoked_ba10de22))
            if (!wasCurrent) vm.loadSessions()
          },
        )
      },
    )
  }
  if (showSignOut) {
    ConfirmDialog(
      title = tr(R.string.atlas_sign_out_b115557a),
      message = tr(R.string.atlas_sign_out_on_this_device_locally_remember_ca0bf7a3),
      confirmLabel = tr(R.string.atlas_sign_out_dc1649a1),
      onDismiss = { showSignOut = false },
      onConfirm = {
        showSignOut = false
        vm.logout()
      },
    )
  }
  if (showDeleteAccount) {
    ConfirmDialog(
      title = tr(R.string.atlas_delete_account_f5842316),
      message = tr(R.string.atlas_this_permanently_deletes_your_account_fi_9e06bd34),
      confirmLabel = tr(R.string.atlas_delete_account_1753c206),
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

@Composable
private fun AccountNavRow(
  label: String,
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  onClick: () -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable(onClick = onClick)
      .padding(horizontal = 14.dp, vertical = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(
      icon,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.primary,
      modifier = Modifier.size(22.dp),
    )
    Spacer(Modifier.size(12.dp))
    Text(
      label,
      style = MaterialTheme.typography.bodyLarge,
      fontWeight = FontWeight.Medium,
      modifier = Modifier.weight(1f),
    )
    Icon(
      Icons.Default.KeyboardArrowRight,
      contentDescription = null,
      tint = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.size(22.dp),
    )
  }
}
