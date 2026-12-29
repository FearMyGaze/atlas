package com.atlas.app

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.atlas.app.crypto.AtlasCryptoException
import com.atlas.app.crypto.PassphraseRequiredException
import com.atlas.app.data.AtlasApiException
import com.atlas.app.data.AtlasRepository
import com.atlas.app.data.DownloadRequestDto
import com.atlas.app.data.FileDto
import com.atlas.app.data.FolderContentsResponse
import com.atlas.app.data.FolderDto
import com.atlas.app.data.PlaybackRequest
import com.atlas.app.data.PreparedPlayback
import com.atlas.app.data.PublicShareProbe
import com.atlas.app.data.SessionDto
import com.atlas.app.data.ShareAccessResponse
import com.atlas.app.data.StoredAuth
import com.atlas.app.data.StoredState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class LoadState<T>(
  val data: T? = null,
  val loading: Boolean = false,
  val error: String? = null,
)

data class UploadProgress(
  val id: String,
  val name: String,
  val uploaded: Long,
  val total: Long,
  val phase: String,
  val failed: Boolean = false,
  val done: Boolean = false,
)

data class DownloadProgress(
  val label: String,
  val done: Long = 0L,
)

class AtlasViewModel(application: Application) : AndroidViewModel(application) {
  val repository = AtlasRepository(application)
  val state: StateFlow<StoredState> = repository.state
  val vaultUnlocked: StateFlow<Boolean> = repository.vaultUnlocked

  private val _authBusy = MutableStateFlow(false)
  val authBusy: StateFlow<Boolean> = _authBusy.asStateFlow()
  private val _authError = MutableStateFlow<String?>(null)
  val authError: StateFlow<String?> = _authError.asStateFlow()
  private val _authInfo = MutableStateFlow<String?>(null)
  val authInfo: StateFlow<String?> = _authInfo.asStateFlow()

  private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
  val messages: SharedFlow<String> = _messages.asSharedFlow()

  private val _operation = MutableStateFlow<String?>(null)
  val operation: StateFlow<String?> = _operation.asStateFlow()

  private val _uploads = MutableStateFlow<List<UploadProgress>>(emptyList())
  val uploads: StateFlow<List<UploadProgress>> = _uploads.asStateFlow()

  private val _downloadProgress = MutableStateFlow<DownloadProgress?>(null)
  val downloadProgress: StateFlow<DownloadProgress?> = _downloadProgress.asStateFlow()

  private val _folders = MutableStateFlow(LoadState<List<FolderDto>>())
  val folders: StateFlow<LoadState<List<FolderDto>>> = _folders.asStateFlow()

  private val _sharedFolders = MutableStateFlow(LoadState<List<FolderDto>>())
  val sharedFolders: StateFlow<LoadState<List<FolderDto>>> = _sharedFolders.asStateFlow()

  private val _folderContents = MutableStateFlow<LoadState<FolderContentsResponse>>(LoadState())
  val folderContents: StateFlow<LoadState<FolderContentsResponse>> = _folderContents.asStateFlow()
  private val _folderContentsId = MutableStateFlow<String?>(null)
  val folderContentsId: StateFlow<String?> = _folderContentsId.asStateFlow()

  private val _sessions = MutableStateFlow(LoadState<List<SessionDto>>())
  val sessions: StateFlow<LoadState<List<SessionDto>>> = _sessions.asStateFlow()

  private val _remoteFiles = MutableStateFlow(LoadState<Unit>())
  val remoteFiles: StateFlow<LoadState<Unit>> = _remoteFiles.asStateFlow()

  private val _downloadRequests = MutableStateFlow(LoadState<List<DownloadRequestDto>>())
  val downloadRequests: StateFlow<LoadState<List<DownloadRequestDto>>> = _downloadRequests.asStateFlow()

  private val _publicShare = MutableStateFlow(LoadState<PublicShareProbe>())
  val publicShare: StateFlow<LoadState<PublicShareProbe>> = _publicShare.asStateFlow()
  private val _publicShareToken = MutableStateFlow<String?>(null)
  val publicShareToken: StateFlow<String?> = _publicShareToken.asStateFlow()

  private val _pendingMessage = MutableStateFlow<String?>(null)
  val pendingMessage: StateFlow<String?> = _pendingMessage.asStateFlow()

  private val _playback = MutableStateFlow(LoadState<PreparedPlayback>())
  val playback: StateFlow<LoadState<PreparedPlayback>> = _playback.asStateFlow()

  private var folderRequestSeq = 0
  private var publicRequestSeq = 0
  private var playbackRequestSeq = 0

  fun toast(message: String) {
    _messages.tryEmit(message)
  }

  private suspend fun <T> backgroundWork(label: String, block: suspend () -> T): T =
    AtlasWork.run(getApplication(), label, block)

  fun hasLocalThumbnail(fileId: String): Boolean = repository.hasLocalThumbnail(fileId)

  fun savePlaybackPosition(key: String, positionMs: Long) {
    repository.savePlaybackPosition(key, positionMs)
  }

  fun clearPlaybackPosition(key: String) {
    repository.clearPlaybackPosition(key)
  }

  fun isBiometricLockEnabled(): Boolean = repository.isBiometricLockEnabled()

  fun setBiometricLockEnabled(enabled: Boolean) {
    repository.setBiometricLockEnabled(enabled)
  }

  fun lockVault() {
    repository.lockVault()
    toast("Key vault locked")
  }

  fun clearAuthError() {
    _authError.value = null
    _authInfo.value = null
  }

  fun setServerUrl(raw: String) {
    try {
      repository.setServerUrl(raw)
      _authError.value = null
    } catch (e: Throwable) {
      _authError.value = e.message ?: "Invalid server URL"
    }
  }

  private fun deviceName(): String = "Atlas Android (${Build.MODEL ?: "device"})"

  fun submitAuth(registering: Boolean, rawServerUrl: String, email: String, password: String) {
    try {
      repository.setServerUrl(rawServerUrl)
    } catch (e: Throwable) {
      _authError.value = e.message ?: "Invalid server URL"
      return
    }
    if (registering) register(email, password) else login(email, password)
  }

  fun login(email: String, password: String) {
    if (_authBusy.value) return
    _authBusy.value = true
    _authError.value = null
    _authInfo.value = null
    viewModelScope.launch {
      try {
        val auth = backgroundWork("Signing in") { repository.login(email, password, deviceName()) }
        if (!auth.sessionApproved) {
          _pendingMessage.value = null
        }
      } catch (e: Throwable) {
        _authError.value = friendlyError(e)
      } finally {
        _authBusy.value = false
      }
    }
  }

  fun register(email: String, password: String) {
    if (_authBusy.value) return
    _authBusy.value = true
    _authError.value = null
    _authInfo.value = null
    viewModelScope.launch {
      try {
        backgroundWork("Creating account") { repository.register(email, password, deviceName()) }
      } catch (e: Throwable) {
        _authError.value = friendlyError(e)
      } finally {
        _authBusy.value = false
      }
    }
  }

  fun logout() {
    clearPlayback()
    repository.logout()
    repository.clearThumbnailCache()
    _folders.value = LoadState()
    _sharedFolders.value = LoadState()
    _folderContents.value = LoadState()
    _folderContentsId.value = null
    _sessions.value = LoadState()
    _remoteFiles.value = LoadState()
    _downloadRequests.value = LoadState()
    _publicShare.value = LoadState()
    _publicShareToken.value = null
    _uploads.value = emptyList()
    _downloadProgress.value = null
    _pendingMessage.value = null
    _authError.value = null
    _authInfo.value = null
  }

  fun checkApproval() {
    viewModelScope.launch {
      try {
        backgroundWork("Checking session approval") { repository.refreshAccount() }
        _pendingMessage.value = null
        toast("Session approved")
      } catch (e: AtlasApiException) {
        if (e.errorCode == "SESSION_NOT_APPROVED") {
          _pendingMessage.value = null
        } else {
          _pendingMessage.value = friendlyError(e)
          handleAuthInvalidation(e)
        }
      } catch (e: Throwable) {
        _pendingMessage.value = friendlyError(e)
      }
    }
  }

  fun refreshAccount() {
    perform(label = "Refreshing account", block = { repository.refreshAccount() })
  }

  fun refreshAccountQuietly() {
    viewModelScope.launch {
      try {
        backgroundWork("Refreshing account") { repository.refreshAccount() }
      } catch (_: Throwable) {
      }
    }
  }

  fun deleteAccount() {
    perform(
      label = "Deleting account",
      block = {
        repository.deleteAccount()
        repository.clearThumbnailCache()
      },
      onSuccess = {
        logoutLocalOnly()
        toast("Account deleted")
      },
    )
  }

  private fun logoutLocalOnly() {
    clearPlayback()
    _folders.value = LoadState()
    _sharedFolders.value = LoadState()
    _folderContents.value = LoadState()
    _folderContentsId.value = null
    _sessions.value = LoadState()
    _remoteFiles.value = LoadState()
    _downloadRequests.value = LoadState()
    _publicShare.value = LoadState()
    _publicShareToken.value = null
    _uploads.value = emptyList()
    _downloadProgress.value = null
    _authError.value = null
    _authInfo.value = null
  }

  // --- Loaders ---

  fun loadRemoteFiles() {
    _remoteFiles.update { it.copy(loading = true, error = null) }
    viewModelScope.launch {
      try {
        backgroundWork("Syncing files from server") {
          repository.syncRemoteFiles()
          repository.refreshVaultState()
        }
        _remoteFiles.value = LoadState(data = Unit, loading = false)
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        _remoteFiles.value = LoadState(
          data = _remoteFiles.value.data,
          loading = false,
          error = friendlyError(e),
        )
      }
    }
  }

  fun loadDownloadRequests() {
    _downloadRequests.update { it.copy(loading = true, error = null) }
    viewModelScope.launch {
      try {
        val data = backgroundWork("Loading download history") { repository.listDownloadRequests() }
        _downloadRequests.value = LoadState(data = data, loading = false)
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        _downloadRequests.value = LoadState(
          data = _downloadRequests.value.data,
          loading = false,
          error = friendlyError(e),
        )
      }
    }
  }

  fun loadFolders() {
    _folders.update { it.copy(loading = true, error = null) }
    viewModelScope.launch {
      try {
        val data = backgroundWork("Loading folders") { repository.listFolders() }
        _folders.value = LoadState(data = data, loading = false)
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        _folders.value = LoadState(data = _folders.value.data, loading = false, error = friendlyError(e))
      }
    }
  }

  fun loadSharedFolders() {
    _sharedFolders.update { it.copy(loading = true, error = null) }
    viewModelScope.launch {
      try {
        val data = backgroundWork("Loading shared folders") { repository.listSharedFolders() }
        _sharedFolders.value = LoadState(data = data, loading = false)
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        _sharedFolders.value = LoadState(data = _sharedFolders.value.data, loading = false, error = friendlyError(e))
      }
    }
  }

  fun loadFolder(folderId: String) {
    val seq = ++folderRequestSeq
    _folderContentsId.value = folderId
    _folderContents.value = LoadState(loading = true)
    viewModelScope.launch {
      try {
        val data = backgroundWork("Loading folder") { repository.getFolder(folderId) }
        if (seq == folderRequestSeq) {
          _folderContents.value = LoadState(data = data, loading = false)
        }
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        if (seq == folderRequestSeq) {
          _folderContents.value = LoadState(loading = false, error = friendlyError(e))
        }
      }
    }
  }

  fun loadSessions() {
    _sessions.update { it.copy(loading = true, error = null) }
    viewModelScope.launch {
      try {
        val data = backgroundWork("Loading sessions") { repository.listSessions() }
        _sessions.value = LoadState(data = data, loading = false)
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        _sessions.value = LoadState(data = _sessions.value.data, loading = false, error = friendlyError(e))
      }
    }
  }

  fun loadPublicShare(token: String) {
    val clean = token.trim()
    val seq = ++publicRequestSeq
    _publicShareToken.value = clean
    _publicShare.value = LoadState(loading = true)
    viewModelScope.launch {
      try {
        val data = backgroundWork("Opening share link") { repository.probePublicShare(clean) }
        if (seq == publicRequestSeq) {
          _publicShare.value = LoadState(data = data, loading = false)
        }
      } catch (e: Throwable) {
        if (seq == publicRequestSeq) {
          _publicShare.value = LoadState(loading = false, error = friendlyError(e))
        }
      }
    }
  }

  // --- Generic operation runner ---

  fun perform(label: String? = null, block: suspend () -> Unit, onSuccess: () -> Unit = {}) {
    viewModelScope.launch {
      if (label != null) _operation.value = label
      try {
        backgroundWork(label ?: "Sending request to server") { block() }
        onSuccess()
      } catch (e: Throwable) {
        handleFailure(e)
      } finally {
        if (label != null) _operation.value = null
      }
    }
  }

  private fun handleFailure(e: Throwable, prefix: String = "") {
    handleAuthInvalidation(e)
    val msg = friendlyError(e)
    toast(if (prefix.isNotEmpty() && !msg.startsWith(prefix)) "$prefix$msg" else msg)
  }

  private fun handleAuthInvalidation(e: Throwable) {
    if (e !is AtlasApiException) return
    when (e.errorCode) {
      "SESSION_NOT_APPROVED" -> {
        // Repository has already marked the session pending; the root UI
        // switches to the pending-approval screen.
      }
      "SESSION_REVOKED", "TOKEN_EXPIRED", "UNAUTHORIZED" -> {
        if (state.value.auth != null) {
          repository.logout()
          repository.clearThumbnailCache()
          _authError.value = "Your session has expired. Please sign in again."
        }
      }
    }
  }

  // --- Uploads ---

  fun uploadUris(uris: List<Uri>) {
    if (uris.isEmpty()) return
    viewModelScope.launch {
      for (uri in uris) {
        val id = UUID.randomUUID().toString()
        val name = repository.queryDisplayName(uri)?.takeIf { it.isNotBlank() } ?: "file"
        _uploads.update {
          it + UploadProgress(id = id, name = name, uploaded = 0, total = 0, phase = "Preparing")
        }
        try {
          backgroundWork("Uploading $name") {
            repository.uploadUri(uri) { uploaded, total, phase ->
              _uploads.update { list ->
                list.map {
                  if (it.id == id) it.copy(uploaded = uploaded, total = total, phase = phase) else it
                }
              }
            }
          }
          _uploads.update { list ->
            list.map { if (it.id == id) it.copy(phase = "Uploaded", done = true) else it }
          }
          toast("Uploaded $name")
        } catch (e: Throwable) {
          if (e !is AtlasApiException || (e.errorCode != "SESSION_NOT_APPROVED" && e.errorCode != "SESSION_REVOKED" && e.errorCode != "TOKEN_EXPIRED" && e.errorCode != "UNAUTHORIZED")) {
            // keep progress row marked failed
          }
          handleFailure(e, prefix = "Upload failed: ")
          _uploads.update { list ->
            list.map { if (it.id == id) it.copy(phase = "Failed", failed = true, done = true) else it }
          }
          if (state.value.auth == null || state.value.auth?.sessionApproved == false) break
        }
      }
    }
  }

  fun dismissUpload(id: String) {
    _uploads.update { list -> list.filterNot { it.id == id } }
  }

  fun clearFinishedUploads() {
    _uploads.update { list -> list.filterNot { it.done } }
  }

  // --- URL downloads ---

  fun downloadUrls(urls: List<String>, passphrase: String, format: String) {
    val cleaned = urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (cleaned.isEmpty()) {
      toast("Enter at least one valid http(s) URL")
      return
    }
    if (passphrase.isNotEmpty() && (passphrase.length < 12 || passphrase.length > 128)) {
      toast("Passphrase must be 12-128 characters")
      return
    }
    viewModelScope.launch {
      val total = cleaned.size
      var succeeded = 0
      var failed = 0
      var lastName: String? = null
      _operation.value = if (total == 1) "Starting URL download" else "Starting $total URL downloads"
      try {
        for ((index, url) in cleaned.withIndex()) {
          _operation.value = if (total == 1) {
            "Downloading from URL"
          } else {
            "Downloading URL ${index + 1}/$total"
          }
          try {
            val stored = backgroundWork(if (total == 1) "Downloading from URL" else "Downloading URL ${index + 1}/$total") {
              repository.downloadFromUrl(url, passphrase, format)
            }
            succeeded++
            lastName = stored.name
            loadDownloadRequests()
            loadRemoteFiles()
          } catch (e: Throwable) {
            failed++
            handleFailure(e, prefix = if (total > 1) "URL ${index + 1} failed: " else "")
            loadDownloadRequests()
            if (state.value.auth == null || state.value.auth?.sessionApproved == false) break
          }
        }
        if (total == 1 && succeeded == 1) {
          toast("Added ${lastName.orEmpty()} to My Files (passphrase stored on this device)")
        } else if (total > 1) {
          toast("URL downloads finished: $succeeded completed, $failed failed")
        }
        loadRemoteFiles()
        loadDownloadRequests()
      } finally {
        _operation.value = null
      }
    }
  }

  // --- File downloads ---

  fun downloadToUri(
    fileId: String,
    destinationUri: Uri,
    passphrase: String?,
    dto: FileDto?,
    label: String,
  ) {
    viewModelScope.launch {
      _downloadProgress.value = DownloadProgress(label = label)
      try {
        backgroundWork("Downloading $label") {
          repository.downloadFileTo(fileId, destinationUri, passphrase, dto) { done ->
            _downloadProgress.update { it?.copy(done = done) }
          }
        }
        toast("Saved $label")
      } catch (e: Throwable) {
        handleFailure(e, prefix = "Download failed: ")
      } finally {
        _downloadProgress.value = null
      }
    }
  }

  fun downloadPublicToUri(token: String, destinationUri: Uri, passphrase: String?, label: String) {
    viewModelScope.launch {
      _downloadProgress.value = DownloadProgress(label = label)
      try {
        backgroundWork("Downloading $label") {
          repository.downloadPublicFileTo(token, destinationUri, passphrase) { done ->
            _downloadProgress.update { it?.copy(done = done) }
          }
        }
        toast("Saved $label")
      } catch (e: Throwable) {
        handleFailure(e, prefix = "Download failed: ")
      } finally {
        _downloadProgress.value = null
      }
    }
  }

  // --- Streaming playback ---

  fun preparePlayback(request: PlaybackRequest) {
    val seq = ++playbackRequestSeq
    _playback.value.data?.dataSource?.let { runCatching { it.close() } }
    _playback.value = LoadState(loading = true)
    viewModelScope.launch {
      try {
        val prepared = backgroundWork("Preparing playback") {
          if (request.publicToken != null) {
            repository.preparePublicPlayback(request)
          } else {
            repository.prepareAccountPlayback(request)
          }
        }
        if (seq == playbackRequestSeq) {
          _playback.value = LoadState(data = prepared, loading = false)
        } else {
          runCatching { prepared.dataSource.close() }
        }
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        if (seq == playbackRequestSeq) {
          _playback.value = LoadState(loading = false, error = friendlyError(e))
        }
      }
    }
  }

  fun clearPlayback() {
    playbackRequestSeq++
    val data = _playback.value.data
    _playback.value = LoadState()
    runCatching { data?.dataSource?.close() }
  }

  // --- Thumbnails ---

  fun cachedThumbnail(fileId: String): ByteArray? = repository.cachedThumbnail(fileId)

  suspend fun fetchThumbnail(fileId: String): ByteArray? {
    return try {
      backgroundWork("Loading thumbnail") { repository.loadThumbnail(fileId) }
    } catch (e: Throwable) {
      handleAuthInvalidation(e)
      null
    }
  }

  fun friendlyError(e: Throwable): String {
    return when (e) {
      is PassphraseRequiredException -> "This file is encrypted. Enter its passphrase to continue."
      is AtlasCryptoException -> e.message ?: "Could not decrypt the file"
      is AtlasApiException -> when (e.errorCode) {
        "LOGIN_FAILED" -> "Incorrect email or password"
        "INVALID_PASSWORD" -> "Current password is incorrect"
        "REGISTRATION_FAILED" -> "Registration failed. The email may already be in use."
        "REGISTRATION_DISABLED" -> "Public registration is disabled on this server."
        "SESSION_NOT_APPROVED" -> "This device session is awaiting administrator approval."
        "SESSION_REVOKED" -> "This session has been revoked. Please sign in again."
        "TOO_MANY_PENDING_SESSIONS" -> "Too many pending sessions for this account."
        "TOO_MANY_REQUESTS" -> "Too many requests. Please wait and try again."
        "TOO_MANY_UPLOADS" -> "Too many uploads are already in progress."
        "QUOTA_EXCEEDED_UPLOAD" -> "This upload would exceed your storage quota."
        "QUOTA_EXCEEDED_CHUNK" -> "Upload chunk would exceed your storage quota."
        "QUOTA_EXCEEDED_DOWNLOAD" -> "Download blocked because your storage quota is exceeded."
        "WEAK_PASSPHRASE" -> "Passphrase must be 12-128 characters."
        "URL_NOT_ALLOWED" -> "That URL is not allowed by the server."
        "DOWNLOAD_FAILED" -> "The server could not download that URL."
        "UNSUPPORTED_FILE_TYPE" -> "This file type is not supported by the server."
        "INVALID_FILE_TYPE" -> "The file type does not match its MIME type."
        "FILE_NOT_FOUND" -> "File not found."
        "FILE_DELETED" -> "This file has been deleted."
        "FILE_NOT_ON_DISK" -> "File data is missing on the server."
        "THUMBNAIL_NOT_FOUND" -> "No thumbnail available."
        "FOLDER_NOT_FOUND" -> "Folder not found."
        "SHARE_NOT_FOUND" -> "Share link not found."
        "SHARE_EXPIRED" -> "This share link has expired."
        "RESTORE_FILE_NOT_FOUND" -> "Deleted file not found."
        "NO_SESSIONS" -> "No active sessions."
        "VAULT_NOT_FOUND" -> "Key vault not found."
        "VAULT_EXISTS" -> "A key vault already exists for this account."
        "NO_FILE_KEYS" -> "No synced file keys yet."
        "FILE_KEY_NOT_FOUND" -> "Vault file key not found."
        "INVALID_SERVER" -> "Invalid server URL."
        "INSECURE_SERVER" -> "Use https:// for remote servers (HTTP is only allowed for localhost or private LAN addresses)."
        "NO_SERVER" -> "Configure a server URL first."
        "NETWORK_ERROR" -> e.message.ifBlank { "Network error. Check the server URL and connection." }
        "INVALID_REQUEST" -> e.message.ifBlank { "Invalid request" }
        else -> e.message.ifBlank { "Request failed (${e.errorCode})" }
      }
      is IllegalArgumentException -> e.message ?: "Invalid input"
      else -> e.message?.takeIf { it.isNotBlank() } ?: "Unexpected error"
    }
  }
}
