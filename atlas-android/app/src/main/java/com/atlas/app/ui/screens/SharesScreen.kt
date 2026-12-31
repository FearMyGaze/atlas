package com.atlas.app.ui.screens

import com.atlas.app.R

import com.atlas.app.tr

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.StoredShare
import com.atlas.app.ui.components.ConfirmDialog

@Composable
fun SharesScreen(
  vm: AtlasViewModel,
  onOpenPublic: (String) -> Unit,
) {
  val state by vm.state.collectAsState()
  val clipboard = LocalClipboardManager.current

  var tokenInput by remember { mutableStateOf("") }
  var revokeTarget by remember { mutableStateOf<StoredShare?>(null) }
  val currentUserId = state.auth?.user?.id
  val myShares = state.createdShares.filter {
    it.ownerId.isNullOrBlank() || currentUserId == null || it.ownerId == currentUserId
  }

  LazyColumn(
    modifier = Modifier.fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
  ) {
    item {
      Text(tr(R.string.atlas_open_a_share_link_bf2f9952), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
      Spacer(Modifier.height(6.dp))
      OutlinedTextField(
        value = tokenInput,
        onValueChange = { tokenInput = it },
        label = { Text(tr(R.string.atlas_share_token_or_url_674c2053)) },
        placeholder = { Text(tr(R.string.atlas_paste_the_share_token_f04418a4)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(Modifier.height(6.dp))
      Button(
        enabled = tokenInput.isNotBlank(),
        onClick = {
          val raw = tokenInput.trim().trimEnd('/')
          val token = raw.substringAfter("/shares/", raw).substringAfterLast('/').trim()
          onOpenPublic(token)
        },
      ) { Text(tr(R.string.atlas_open_shared_link_8d1dae5c)) }
      Spacer(Modifier.height(16.dp))
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(tr(R.string.atlas_my_share_links_b247de99), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
          "${myShares.size}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Spacer(Modifier.height(4.dp))
      Text(
        tr(R.string.atlas_links_created_on_this_device_are_remembe_5cb6e977),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(8.dp))
    }

    if (myShares.isEmpty()) {
      item {
        Text(
          tr(R.string.atlas_no_share_links_created_on_this_device_ye_548e4655),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(vertical = 16.dp),
        )
      }
    } else {
      items(myShares, key = { "share-${it.id}" }) { share ->
        Card(
          modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
          colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
          Column(Modifier.padding(14.dp)) {
            Text(share.label.ifBlank { share.resourceId }, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
              tr(R.string.atlas_0_1_expires_2_cc887a6c, share.resourceType, share.permission, share.expiresAt.ifBlank { tr(R.string.atlas_unknown_50d8b4a9) }),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text(share.token, style = MaterialTheme.typography.bodySmall, maxLines = 2)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
              TextButton(onClick = {
                clipboard.setText(AnnotatedString(share.token))
                vm.toast(tr(R.string.atlas_share_token_copied_95af2d17))
              }) { Text(tr(R.string.atlas_copy_af74f7c5)) }
              TextButton(onClick = { onOpenPublic(share.token) }) { Text(tr(R.string.atlas_open_cf9b7706)) }
              TextButton(onClick = { revokeTarget = share }) {
                Text(tr(R.string.atlas_revoke_0be72075), color = MaterialTheme.colorScheme.error)
              }
            }
          }
        }
      }
    }
    item { Spacer(Modifier.height(24.dp)) }
  }

  revokeTarget?.let { share ->
    ConfirmDialog(
      title = tr(R.string.atlas_revoke_share_link_318d2456),
      message = tr(R.string.atlas_the_link_for_0_will_stop_working_immedia_432d249e, share.label.ifBlank { share.resourceId }),
      confirmLabel = tr(R.string.atlas_revoke_0be72075),
      destructive = true,
      onDismiss = { revokeTarget = null },
      onConfirm = {
        val target = share
        revokeTarget = null
        vm.perform(tr(R.string.atlas_revoking_share_link_1240b79d), { vm.repository.revokeShare(target.id) }) {
          vm.toast(tr(R.string.atlas_share_link_revoked_1a676893))
        }
      },
    )
  }
}
