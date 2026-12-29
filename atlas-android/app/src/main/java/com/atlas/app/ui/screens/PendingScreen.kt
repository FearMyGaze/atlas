package com.atlas.app.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.StoredAuth
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun PendingScreen(vm: AtlasViewModel, auth: StoredAuth) {
  val message by vm.pendingMessage.collectAsState()
  val clipboard = LocalClipboardManager.current
  val scope = rememberCoroutineScope()

  LaunchedEffect(Unit) {
    while (isActive) {
      delay(4000)
      vm.checkApproval()
    }
  }

  Scaffold { padding ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding)
        .padding(24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Spacer(Modifier.height(36.dp))
      CircularProgressIndicator()
      Spacer(Modifier.height(24.dp))
      Text(
        "Session approval pending",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold,
      )
      Spacer(Modifier.height(12.dp))
      Text(
        "This server requires an administrator to approve new devices. Keep this screen open; approval is checked automatically.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(20.dp))
      Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(Modifier.padding(14.dp)) {
          Text("Account", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
          Text(auth.user.email ?: "unknown", style = MaterialTheme.typography.bodyLarge)
          Spacer(Modifier.height(10.dp))
          Text("Session ID", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(auth.sessionId, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = {
              clipboard.setText(AnnotatedString(auth.sessionId))
              vm.toast("Session ID copied")
            }) { Text("Copy") }
          }
        }
      }
      if (!message.isNullOrBlank()) {
        Spacer(Modifier.height(12.dp))
        Text(message!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
      }
      Spacer(Modifier.height(20.dp))
      Button(
        onClick = { vm.checkApproval() },
        modifier = Modifier.fillMaxWidth(),
      ) { Text("Check approval now") }
      Spacer(Modifier.height(8.dp))
      OutlinedButton(
        onClick = { vm.logout() },
        modifier = Modifier.fillMaxWidth(),
      ) { Text("Sign out") }
    }
  }
}
