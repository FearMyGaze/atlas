package com.atlas.app.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.PasswordPolicy
import com.atlas.app.data.StoredState

@Composable
fun AuthScreen(vm: AtlasViewModel, state: StoredState) {
  val busy by vm.authBusy.collectAsState()
  val error by vm.authError.collectAsState()

  var registering by remember { mutableStateOf(false) }
  var serverUrl by remember(state.serverUrl) { mutableStateOf(state.serverUrl) }
  var email by remember { mutableStateOf("") }
  var password by remember { mutableStateOf("") }
  var localError by remember { mutableStateOf<String?>(null) }

  Scaffold { padding ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding)
        .imePadding()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Spacer(Modifier.height(24.dp))
      Text(
        "Atlas",
        style = MaterialTheme.typography.headlineLarge,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
      )
      Spacer(Modifier.height(4.dp))
      Text(
        "Zero-knowledge encrypted storage",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(28.dp))

      OutlinedTextField(
        value = serverUrl,
        onValueChange = { serverUrl = it; localError = null },
        label = { Text("Server URL") },
        placeholder = { Text("https://atlas.example.com") },
        supportingText = {
          Text("HTTPS required for remote servers; HTTP allowed for localhost/LAN (e.g. http://10.0.2.2:8080 on an emulator)")
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(Modifier.height(8.dp))
      OutlinedTextField(
        value = email,
        onValueChange = { email = it; localError = null },
        label = { Text("Email") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        modifier = Modifier.fillMaxWidth(),
      )
      Spacer(Modifier.height(8.dp))
      OutlinedTextField(
        value = password,
        onValueChange = { password = it; localError = null },
        label = { Text("Password") },
        supportingText = if (registering) {
          { Text("${PasswordPolicy.MIN_LENGTH}-${PasswordPolicy.MAX_LENGTH} characters") }
        } else null,
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
      )

      val shownError = localError ?: error
      if (!shownError.isNullOrBlank()) {
        Spacer(Modifier.height(12.dp))
        Text(
          shownError,
          color = MaterialTheme.colorScheme.error,
          style = MaterialTheme.typography.bodyMedium,
        )
      }

      Spacer(Modifier.height(20.dp))
      Button(
        onClick = {
          localError = null
          if (serverUrl.isBlank()) {
            localError = "Enter the server URL"
          } else if (email.isBlank() || !email.contains('@')) {
            localError = "Enter a valid email address"
          } else if (password.isEmpty()) {
            localError = "Enter your password"
          } else if (
            registering &&
            password.toByteArray(Charsets.UTF_8).size.let {
              it < PasswordPolicy.MIN_LENGTH || it > PasswordPolicy.MAX_LENGTH
            }
          ) {
            localError = "Password must be ${PasswordPolicy.MIN_LENGTH}-${PasswordPolicy.MAX_LENGTH} characters"
          } else {
            vm.submitAuth(registering, serverUrl, email, password)
          }
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
      ) {
        if (busy) {
          CircularProgressIndicator(
            modifier = Modifier.height(20.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onPrimary,
          )
        } else {
          Text(if (registering) "Create account" else "Sign in")
        }
      }
      Spacer(Modifier.height(8.dp))
      TextButton(
        onClick = {
          registering = !registering
          localError = null
          vm.clearAuthError()
        },
        enabled = !busy,
      ) {
        Text(if (registering) "Already have an account? Sign in" else "Need an account? Register")
      }
      Spacer(Modifier.height(16.dp))
      Text(
        "Your files are encrypted on this device before upload. The server never receives your passphrases.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}
