package com.atlas.app.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.atlas.app.AtlasViewModel
import com.atlas.app.data.FileDto

data class DownloadRequest(
  val fileId: String,
  val dto: FileDto?,
  val label: String,
  val suggestedName: String,
  val passphrase: String?,
)

/**
 * Creates the system "save as" launcher for downloads. The returned function
 * starts the create-document flow and streams/decrypts into the chosen Uri.
 */
@Composable
fun rememberDownloadLauncher(vm: AtlasViewModel, publicToken: String? = null): (DownloadRequest) -> Unit {
  val pending = remember { mutableStateOf<DownloadRequest?>(null) }
  val launcher = rememberLauncherForActivityResult(
    ActivityResultContracts.CreateDocument("application/octet-stream"),
  ) { uri ->
    val request = pending.value
    pending.value = null
    if (uri != null && request != null) {
      if (publicToken != null) {
        vm.downloadPublicToUri(publicToken, uri, request.passphrase, request.label)
      } else {
        vm.downloadToUri(request.fileId, uri, request.passphrase, request.dto, request.label)
      }
    }
  }
  return remember(vm, launcher, publicToken) {
    { request ->
      pending.value = request
      launcher.launch(request.suggestedName)
    }
  }
}
