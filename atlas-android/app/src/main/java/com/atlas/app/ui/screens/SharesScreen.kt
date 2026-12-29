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
      Text("Open a share link", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
      Spacer(Modifier.height(6.dp))
      OutlinedTextField(
        value = tokenInput,
        onValueChange = { tokenInput = it },
        label = { Text("Share token or URL") },
        placeholder = { Text("Paste the share token") },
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
      ) { Text("Open shared link") }
      Spacer(Modifier.height(16.dp))
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text("My share links", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
          "${myShares.size}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Spacer(Modifier.height(4.dp))
      Text(
        "Links created on this device are remembered here. Create new links from a file or folder's menu.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(8.dp))
    }

    if (myShares.isEmpty()) {
      item {
        Text(
          "No share links created on this device yet.",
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
              "${share.resourceType} • ${share.permission} • expires ${share.expiresAt.ifBlank { "unknown" }}",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            Text(share.token, style = MaterialTheme.typography.bodySmall, maxLines = 2)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
              TextButton(onClick = {
                clipboard.setText(AnnotatedString(share.token))
                vm.toast("Share token copied")
              }) { Text("Copy") }
              TextButton(onClick = { onOpenPublic(share.token) }) { Text("Open") }
              TextButton(onClick = { revokeTarget = share }) {
                Text("Revoke", color = MaterialTheme.colorScheme.error)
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
      title = "Revoke share link?",
      message = "The link for \"${share.label.ifBlank { share.resourceId }}\" will stop working immediately.",
      confirmLabel = "Revoke",
      destructive = true,
      onDismiss = { revokeTarget = null },
      onConfirm = {
        val target = share
        revokeTarget = null
        vm.perform("Revoking share link", { vm.repository.revokeShare(target.id) }) {
          vm.toast("Share link revoked")
        }
      },
    )
  }
}
