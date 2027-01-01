package com.atlas.app

import com.atlas.app.R


import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.atlas.app.crypto.AtlasCryptoException
import com.atlas.app.crypto.PassphraseRequiredException
import com.atlas.app.data.AppNotification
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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

  private val app = application as AtlasApplication
  val repository: AtlasRepository = app.repository
  private val uploadManager: AtlasUploadManager = app.uploadManager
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

  val uploads: StateFlow<List<UploadProgress>> = uploadManager.uploads

  private val _downloadProgress = MutableStateFlow<DownloadProgress?>(null)
  val downloadProgress: StateFlow<DownloadProgress?> = _downloadProgress.asStateFlow()

  private val _urlDownloadActive = MutableStateFlow(false)
  val urlDownloadActive: StateFlow<Boolean> = _urlDownloadActive.asStateFlow()
  private var urlDownloadJob: Job? = null
  @Volatile
  private var stopUrlDownloadsRequested = false
  @Volatile
  private var activeUrlDownloadUrl: String? = null
  @Volatile
  private var activeUrlDownloadRequestId: String? = null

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

  private val _notifications = MutableStateFlow(LoadState<List<AppNotification>>())
  val notifications: StateFlow<LoadState<List<AppNotification>>> = _notifications.asStateFlow()

  private val _publicShare = MutableStateFlow(LoadState<PublicShareProbe>())
  val publicShare: StateFlow<LoadState<PublicShareProbe>> = _publicShare.asStateFlow()
  private val _publicShareToken = MutableStateFlow<String?>(null)
  val publicShareToken: StateFlow<String?> = _publicShareToken.asStateFlow()

  private val _pendingMessage = MutableStateFlow<String?>(null)
  val pendingMessage: StateFlow<String?> = _pendingMessage.asStateFlow()

  private val _playback = MutableStateFlow(LoadState<PreparedPlayback>())
  val playback: StateFlow<LoadState<PreparedPlayback>> = _playback.asStateFlow()

  init {
    viewModelScope.launch {
      uploadManager.messages.collect { _messages.tryEmit(it) }
    }
  }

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
    toast(tr(R.string.atlas_key_vault_locked_4a206956))
  }

  fun clearAuthError() {
    _authError.value = null
    _authInfo.value = null
  }

  private fun deviceName(): String = tr(R.string.atlas_atlas_android_0_755535fd, Build.MODEL ?: tr(R.string.atlas_device_f3a929b3))

  fun submitAuth(registering: Boolean, email: String, password: String) {
    if (registering) register(email, password) else login(email, password)
  }

  fun login(email: String, password: String) {
    if (_authBusy.value) return
    _authBusy.value = true
    _authError.value = null
    _authInfo.value = null
    viewModelScope.launch {
      try {
        val auth = backgroundWork(tr(R.string.atlas_signing_in_3819f5fe)) { repository.login(email, password, deviceName()) }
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
        backgroundWork(tr(R.string.atlas_creating_account_78a17107)) { repository.register(email, password, deviceName()) }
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
    uploadManager.clearProgress()
    _downloadProgress.value = null
    _pendingMessage.value = null
    _authError.value = null
    _authInfo.value = null
    _notifications.value = LoadState()
  }

  fun checkApproval() {
    viewModelScope.launch {
      try {
        backgroundWork(tr(R.string.atlas_checking_session_approval_33edc144)) { repository.refreshAccount() }
        _pendingMessage.value = null
        toast(tr(R.string.atlas_session_approved_77e2b4f0))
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
    perform(label = tr(R.string.atlas_refreshing_account_91cc06f9), block = { repository.refreshAccount() })
  }

  fun refreshAccountQuietly() {
    viewModelScope.launch {
      try {
        backgroundWork(tr(R.string.atlas_refreshing_account_91cc06f9)) { repository.refreshAccount() }
      } catch (_: Throwable) {
      }
    }
  }

  fun deleteAccount() {
    perform(
      label = tr(R.string.atlas_deleting_account_8ace9735),
      block = {
        repository.deleteAccount()
        repository.clearThumbnailCache()
      },
      onSuccess = {
        logoutLocalOnly()
        toast(tr(R.string.atlas_account_deleted_98f1df63))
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
    uploadManager.clearProgress()
    _downloadProgress.value = null
    _authError.value = null
    _authInfo.value = null
    _notifications.value = LoadState()
  }

  // --- Loaders ---

  fun loadRemoteFiles() {
    _remoteFiles.update { it.copy(loading = true, error = null) }
    viewModelScope.launch {
      try {
        backgroundWork(tr(R.string.atlas_syncing_files_from_server_483b191a)) {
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
        val data = withContext(Dispatchers.IO) { repository.listDownloadRequests() }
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

  fun loadNotifications() {
    _notifications.update { it.copy(loading = true, error = null) }
    viewModelScope.launch {
      try {
        val data = withContext(Dispatchers.IO) { repository.listNotifications() }
        _notifications.value = LoadState(data = data, loading = false)
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        _notifications.value = LoadState(
          data = _notifications.value.data,
          loading = false,
          error = friendlyError(e),
        )
      }
    }
  }

  fun deleteNotification(notificationId: String) {
    viewModelScope.launch {
      try {
        withContext(Dispatchers.IO) { repository.deleteNotification(notificationId) }
        loadNotifications()
      } catch (e: Throwable) {
        handleFailure(e, prefix = tr(R.string.atlas_could_not_delete_notification_1edef259))
      }
    }
  }

  fun clearNotifications() {
    viewModelScope.launch {
      try {
        withContext(Dispatchers.IO) { repository.clearNotifications() }
        loadNotifications()
      } catch (e: Throwable) {
        handleFailure(e, prefix = tr(R.string.atlas_could_not_clear_notifications_f7666b16))
      }
    }
  }

  fun loadFolders() {
    _folders.update { it.copy(loading = true, error = null) }
    viewModelScope.launch {
      try {
        val data = backgroundWork(tr(R.string.atlas_loading_folders_04184be1)) { repository.listFolders() }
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
        val data = backgroundWork(tr(R.string.atlas_loading_shared_folders_df54abc9)) { repository.listSharedFolders() }
        _sharedFolders.value = LoadState(data = data, loading = false)
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        _sharedFolders.value = LoadState(data = _sharedFolders.value.data, loading = false, error = friendlyError(e))
      }
    }
  }

  fun loadFolder(folderId: String) {
    val seq = ++folderRequestSeq
    val sameFolder = _folderContentsId.value == folderId
    val previousData = if (sameFolder) _folderContents.value.data else null
    _folderContentsId.value = folderId
    // Keep showing the current folder contents while refreshing the same
    // folder; only clear when navigating to a different folder.
    _folderContents.value = LoadState(data = previousData, loading = true, error = null)
    viewModelScope.launch {
      try {
        val data = backgroundWork(tr(R.string.atlas_loading_folder_8c47b7f0)) { repository.getFolder(folderId) }
        if (seq == folderRequestSeq) {
          _folderContents.value = LoadState(data = data, loading = false)
        }
      } catch (e: Throwable) {
        handleAuthInvalidation(e)
        if (seq == folderRequestSeq) {
          _folderContents.value = LoadState(
            data = _folderContents.value.data,
            loading = false,
            error = friendlyError(e),
          )
        }
      }
    }
  }

  fun loadSessions() {
    _sessions.update { it.copy(loading = true, error = null) }
    viewModelScope.launch {
      try {
        val data = backgroundWork(tr(R.string.atlas_loading_sessions_6ffd1b80)) { repository.listSessions() }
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
        val data = backgroundWork(tr(R.string.atlas_opening_share_link_3960bd5d)) { repository.probePublicShare(clean) }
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
        backgroundWork(label ?: tr(R.string.atlas_sending_request_to_server_c1e7a379)) { block() }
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
    toast(if (prefix.isNotEmpty() && !msg.startsWith(prefix)) prefix + msg else msg)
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
          _authError.value = tr(R.string.atlas_your_session_has_expired_please_sign_in_fd2ad681)
        }
      }
    }
  }

  // --- Uploads ---

  fun uploadUris(
    uris: List<Uri>,
    folderId: String? = null,
    onFinished: () -> Unit = {},
  ) {
    uploadManager.enqueueFiles(uris, folderId, onFinished)
  }

  fun uploadFolderTree(
    treeUri: Uri,
    folderId: String? = null,
    onFinished: () -> Unit = {},
  ) {
    uploadManager.enqueueFolderTree(treeUri, folderId, onFinished)
  }

  fun dismissUpload(id: String) {
    uploadManager.dismissUpload(id)
  }

  fun clearFinishedUploads() {
    uploadManager.clearFinishedUploads()
  }

  // --- URL downloads ---

  fun downloadUrls(
    urls: List<String>,
    passphrase: String,
    format: String,
    folderId: String? = null,
    onFinished: () -> Unit = {},
  ) {
    val cleaned = urls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (cleaned.isEmpty()) {
      toast(tr(R.string.atlas_enter_at_least_one_valid_http_s_url_0f6a767c))
      return
    }
    if (passphrase.isNotEmpty() && (passphrase.length < 12 || passphrase.length > 128)) {
      toast(tr(R.string.atlas_passphrase_must_be_12_128_characters_85cd4abb))
      return
    }
    if (urlDownloadJob?.isActive == true) {
      toast(tr(R.string.atlas_url_downloads_are_already_running_stop_t_053eede6))
      return
    }
    stopUrlDownloadsRequested = false
    activeUrlDownloadRequestId = null
    _urlDownloadActive.value = true
    urlDownloadJob = viewModelScope.launch {
      val total = cleaned.size
      var succeeded = 0
      var failed = 0
      var stopped = false
      var lastName: String? = null
      _operation.value = if (total == 1) tr(R.string.atlas_starting_url_download_475ff957) else tr(R.string.atlas_starting_0_url_downloads_20ec23e6, total)
      try {
        for ((index, url) in cleaned.withIndex()) {
          if (stopUrlDownloadsRequested) {
            stopped = true
            break
          }
          activeUrlDownloadUrl = url
          activeUrlDownloadRequestId = null
          _operation.value = if (total == 1) {
            tr(R.string.atlas_downloading_from_url_a68161d8)
          } else {
            tr(R.string.atlas_downloading_url_0_1_a4963cdc, index + 1, total)
          }
          try {
            val stored = backgroundWork(if (total == 1) tr(R.string.atlas_downloading_from_url_a68161d8) else tr(R.string.atlas_downloading_url_0_1_a4963cdc, index + 1, total)) {
              repository.downloadFromUrl(url, passphrase, format, folderId) { requestId ->
                activeUrlDownloadRequestId = requestId
              }
            }
            succeeded++
            lastName = stored.name
            runCatching {
              withContext(Dispatchers.IO) {
                repository.recordEncryptedNotification(
                  title = tr(R.string.atlas_download_completed_7bd46ffa),
                  body = tr(R.string.atlas_0_was_added_to_your_files_4c4ee0d1, stored.name),
                  status = "success",
                  url = url,
                  fileName = stored.name,
                  fileId = stored.fileId,
                )
              }
            }
            loadDownloadRequests()
            loadRemoteFiles()
            loadNotifications()
          } catch (e: Throwable) {
            if (e is AtlasApiException && e.errorCode == "DOWNLOAD_CANCELLED") {
              stopped = true
              runCatching {
                withContext(Dispatchers.IO) {
                  repository.recordEncryptedNotification(
                    title = tr(R.string.atlas_download_stopped_b475c29a),
                    body = url,
                    status = "cancelled",
                    url = url,
                  )
                }
              }
              loadDownloadRequests()
              loadNotifications()
              break
            }
            if (stopUrlDownloadsRequested) {
              stopped = true
              runCatching {
                withContext(Dispatchers.IO) {
                  repository.recordEncryptedNotification(
                    title = tr(R.string.atlas_download_stopped_b475c29a),
                    body = url,
                    status = "cancelled",
                    url = url,
                  )
                }
              }
              loadDownloadRequests()
              loadNotifications()
              break
            }
            failed++
            val errorText = friendlyError(e)
            handleFailure(e, prefix = if (total > 1) tr(R.string.atlas_url_0_failed_9664b6e9, index + 1) else "")
            runCatching {
              withContext(Dispatchers.IO) {
                repository.recordEncryptedNotification(
                  title = tr(R.string.atlas_download_failed_01125e1b),
                  body = errorText,
                  status = "failed",
                  url = url,
                )
              }
            }
            loadDownloadRequests()
            loadNotifications()
            if (state.value.auth == null || state.value.auth?.sessionApproved == false) break
          } finally {
            activeUrlDownloadUrl = null
            activeUrlDownloadRequestId = null
          }
        }
        if (stopped) {
          toast(tr(R.string.atlas_url_downloads_stopped_2bb0a214))
        } else if (total == 1 && succeeded == 1) {
          toast(tr(R.string.atlas_added_0_to_my_files_passphrase_stored_on_95eb7021, lastName.orEmpty()))
        } else if (total > 1) {
          toast(tr(R.string.atlas_url_downloads_finished_0_completed_1_fai_028d163e, succeeded, failed))
        }
        loadRemoteFiles()
        loadDownloadRequests()
      } finally {
        activeUrlDownloadUrl = null
        activeUrlDownloadRequestId = null
        _urlDownloadActive.value = false
        urlDownloadJob = null
        _operation.value = null
        runCatching { onFinished() }
      }
    }
  }

  fun stopUrlDownloads() {
    if (!_urlDownloadActive.value) return
    stopUrlDownloadsRequested = true
    _operation.value = tr(R.string.atlas_stopping_url_downloads_e2e9a397)
    val activeUrl = activeUrlDownloadUrl
    viewModelScope.launch {
      try {
        val knownId = activeUrlDownloadRequestId
        if (!knownId.isNullOrBlank()) {
          runCatching { withContext(Dispatchers.IO) { repository.cancelDownloadRequest(knownId) } }
        } else if (!activeUrl.isNullOrBlank()) {
          var cancelled = false
          repeat(12) {
            if (cancelled) return@repeat
            val requests = runCatching { withContext(Dispatchers.IO) { repository.listDownloadRequests() } }.getOrDefault(emptyList())
            val pending = requests.firstOrNull {
              it.url == activeUrl && it.id != null &&
                (it.status.equals("pending", true) || it.status.equals("processing", true))
            }
            if (pending?.id != null) {
              withContext(Dispatchers.IO) { repository.cancelDownloadRequest(pending.id) }
              cancelled = true
            } else if (_urlDownloadActive.value) {
              delay(250)
            }
          }
        }
      } catch (_: Throwable) {
      }
      loadDownloadRequests()
    }
  }

  fun cancelDownloadRequest(requestId: String) {
    viewModelScope.launch {
      try {
        backgroundWork(tr(R.string.atlas_stopping_url_download_a93de218)) {
          repository.cancelDownloadRequest(requestId)
        }
        toast(tr(R.string.atlas_download_stopped_b475c29a))
        loadDownloadRequests()
      } catch (e: Throwable) {
        handleFailure(e, prefix = tr(R.string.atlas_could_not_stop_download_538236fc))
      }
    }
  }

  fun stopAllActiveDownloads() {
    viewModelScope.launch {
      try {
        val requests = withContext(Dispatchers.IO) { repository.listDownloadRequests() }
        val pending = requests.filter {
          it.id != null && (it.status.equals("pending", true) || it.status.equals("processing", true))
        }
        if (pending.isEmpty()) {
          toast(tr(R.string.atlas_no_active_downloads_to_stop_e0488b78))
          return@launch
        }
        pending.forEach { request ->
          val id = request.id ?: return@forEach
          withContext(Dispatchers.IO) { repository.cancelDownloadRequest(id) }
        }
        toast(if (pending.size == 1) tr(R.string.atlas_download_stopped_b475c29a) else tr(R.string.atlas_0_downloads_stopped_9def9298, pending.size))
        loadDownloadRequests()
      } catch (e: Throwable) {
        handleFailure(e, prefix = tr(R.string.atlas_could_not_stop_downloads_ddd9f76d))
      }
    }
  }

  fun moveFiles(fileIds: List<String>, folderId: String?, onSuccess: () -> Unit = {}) {
    if (fileIds.isEmpty()) return
    perform(label = if (fileIds.size == 1) tr(R.string.atlas_moving_file_feb63249) else tr(R.string.atlas_moving_0_files_10f9a3f8, fileIds.size), block = {
      fileIds.forEach { id -> repository.moveFile(id, folderId) }
    }) {
      toast(if (fileIds.size == 1) tr(R.string.atlas_file_moved_4e4b376c) else tr(R.string.atlas_0_files_moved_3b4a7d60, fileIds.size))
      onSuccess()
    }
  }

  fun deleteFiles(files: List<Pair<String, FileDto?>>, onSuccess: () -> Unit = {}) {
    if (files.isEmpty()) return
    perform(label = if (files.size == 1) tr(R.string.atlas_deleting_file_e32d1e7c) else tr(R.string.atlas_deleting_0_files_22c5db40, files.size), block = {
      repository.deleteFiles(
        fileIds = files.map { it.first },
        dtos = files.associate { it.first to it.second },
      )
    }) {
      toast(if (files.size == 1) tr(R.string.atlas_file_deleted_80bb638b) else tr(R.string.atlas_0_files_deleted_70efb192, files.size))
      onSuccess()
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
        backgroundWork(tr(R.string.atlas_downloading_0_741c8364, label)) {
          repository.downloadFileTo(fileId, destinationUri, passphrase, dto) { done ->
            _downloadProgress.update { it?.copy(done = done) }
          }
        }
        toast(tr(R.string.atlas_saved_0_6d7ea191, label))
      } catch (e: Throwable) {
        handleFailure(e, prefix = tr(R.string.atlas_download_failed_7698303b))
      } finally {
        _downloadProgress.value = null
      }
    }
  }

  fun downloadPublicToUri(token: String, destinationUri: Uri, passphrase: String?, label: String) {
    viewModelScope.launch {
      _downloadProgress.value = DownloadProgress(label = label)
      try {
        backgroundWork(tr(R.string.atlas_downloading_0_741c8364, label)) {
          repository.downloadPublicFileTo(token, destinationUri, passphrase) { done ->
            _downloadProgress.update { it?.copy(done = done) }
          }
        }
        toast(tr(R.string.atlas_saved_0_6d7ea191, label))
      } catch (e: Throwable) {
        handleFailure(e, prefix = tr(R.string.atlas_download_failed_7698303b))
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
        val prepared = backgroundWork(tr(R.string.atlas_preparing_playback_76dadba7)) {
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

  fun cachedThumbnailBitmap(fileId: String): Bitmap? = repository.cachedThumbnailBitmap(fileId)

  suspend fun fetchThumbnailBitmap(fileId: String): Bitmap? {
    return try {
      // Thumbnail loads must not touch the foreground service / notification
      // (that would flash the status bar and trigger extra recompositions).
      withContext(Dispatchers.IO) { repository.loadThumbnailBitmap(fileId) }
    } catch (e: Throwable) {
      handleAuthInvalidation(e)
      null
    }
  }

  fun friendlyError(e: Throwable): String = com.atlas.app.friendlyError(e)

}
