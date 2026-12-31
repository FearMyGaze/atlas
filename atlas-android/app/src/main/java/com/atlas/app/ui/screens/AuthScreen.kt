package com.atlas.app.ui.screens

import com.atlas.app.R

import com.atlas.app.tr

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.PasswordPolicy
import com.atlas.app.ui.components.PasswordField

@Composable
fun AuthScreen(vm: AtlasViewModel) {
  val busy by vm.authBusy.collectAsState()
  val error by vm.authError.collectAsState()

  var registering by remember { mutableStateOf(false) }
  var email by remember { mutableStateOf("") }
  var password by remember { mutableStateOf("") }
  var localError by remember { mutableStateOf<String?>(null) }

  fun submit() {
    localError = null
    if (email.isBlank() || !email.contains('@')) {
      localError = tr(R.string.atlas_enter_a_valid_email_address_1577ead3)
    } else if (password.isEmpty()) {
      localError = tr(R.string.atlas_enter_your_password_1378167d)
    } else if (
      registering &&
      password.toByteArray(Charsets.UTF_8).size.let {
        it < PasswordPolicy.MIN_LENGTH || it > PasswordPolicy.MAX_LENGTH
      }
    ) {
      localError = tr(R.string.atlas_password_must_be_0_1_characters_4e4d52c4, PasswordPolicy.MIN_LENGTH, PasswordPolicy.MAX_LENGTH)
    } else {
      vm.submitAuth(registering, email, password)
    }
  }

  Scaffold { padding ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding)
        .imePadding()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 40.dp),
    ) {
      Box(
        modifier = Modifier
          .size(56.dp)
          .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp)),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          Icons.Default.Lock,
          contentDescription = null,
          tint = Color.White,
          modifier = Modifier.size(26.dp),
        )
      }
      Spacer(Modifier.height(22.dp))
      Text(
        tr(R.string.atlas_atlas_8bd28d90),
        style = MaterialTheme.typography.displaySmall,
        fontWeight = FontWeight.Bold,
      )
      Spacer(Modifier.height(4.dp))
      Text(
        if (registering) {
          tr(R.string.atlas_create_your_private_encrypted_storage_eae3ba47)
        } else {
          tr(R.string.atlas_your_files_encrypted_before_they_leave_y_419f6f15)
        },
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(30.dp))

      Text(tr(R.string.atlas_email_84add5b2), style = MaterialTheme.typography.labelLarge)
      OutlinedTextField(
        value = email,
        onValueChange = { email = it; localError = null },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = 6.dp, bottom = 16.dp),
      )
      PasswordField(
        value = password,
        onValueChange = { password = it; localError = null },
        label = tr(R.string.atlas_password_8be3c943),
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = 6.dp),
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

      Spacer(Modifier.height(24.dp))
      Button(
        onClick = { submit() },
        enabled = !busy,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
          .fillMaxWidth()
          .height(52.dp),
      ) {
        if (busy) {
          CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onPrimary,
          )
        } else {
          Text(
            if (registering) tr(R.string.atlas_create_an_account_3f4f547d) else tr(R.string.atlas_sign_in_ada2e9e9),
            style = MaterialTheme.typography.titleMedium,
          )
        }
      }
      Spacer(Modifier.height(12.dp))
      FilledTonalButton(
        onClick = {
          registering = !registering
          localError = null
          vm.clearAuthError()
        },
        enabled = !busy,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
          .fillMaxWidth()
          .height(52.dp),
      ) {
        Text(if (registering) tr(R.string.atlas_i_already_have_an_account_4377f512) else tr(R.string.atlas_create_an_account_3f4f547d))
      }
      Spacer(Modifier.height(16.dp))
      Text(
        tr(R.string.atlas_your_files_are_encrypted_on_this_device_d41a1478),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}
