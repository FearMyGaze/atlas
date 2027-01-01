package com.atlas.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.atlas.app.data.AtlasApiException
import com.atlas.app.data.AtlasRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Application-scoped upload queue. Uploads keep running when the Activity or
 * ViewModel is destroyed (for example while the system file picker is open or
 * after leaving the app) and are processed sequentially so a second selection
 * never interferes with an upload that is already in progress.
 */
class AtlasUploadManager(
  context: Context,
  private val repository: AtlasRepository,
) {
  private val appContext = context.applicationContext
  private val scope = AtlasWork.appScope()
  private val uploadMutex = Mutex()
  private val mainHandler = Handler(Looper.getMainLooper())

  private val _uploads = MutableStateFlow<List<UploadProgress>>(emptyList())
  val uploads: StateFlow<List<UploadProgress>> = _uploads.asStateFlow()

  private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 32)
  val messages: SharedFlow<String> = _messages.asSharedFlow()

  fun enqueueFiles(
    uris: List<Uri>,
    folderId: String?,
    onFinished: () -> Unit = {},
  ) {
    if (uris.isEmpty()) return
    val persisted = persistReadPermissions(uris)
    AtlasWork.acquire(appContext, tr(R.string.atlas_uploading_files_bg))
    scope.launch {
      try {
        uploadMutex.withLock {
          for (uri in uris) {
            uploadOne(uri, folderId)
            if (authInvalidated()) break
          }
        }
      } finally {
        releaseReadPermissions(persisted)
        AtlasWork.release(appContext)
        runOnMain(onFinished)
      }
    }
  }

  fun enqueueFolderTree(
    treeUri: Uri,
    folderId: String?,
    onFinished: () -> Unit = {},
  ) {
    val persisted = persistReadPermissions(listOf(treeUri))
    AtlasWork.acquire(appContext, tr(R.string.atlas_reading_folder_794061b7))
    scope.launch {
      val folderProgressId = UUID.randomUUID().toString()
      var folderProgressVisible = false
      try {
        uploadMutex.withLock {
          val tree = repository.readUploadTree(treeUri)
          _uploads.update {
            it + UploadProgress(
              id = folderProgressId,
              name = tree.rootName,
              uploaded = 0,
              total = 0,
              phase = tr(R.string.atlas_creating_folders_d292ad91),
            )
          }
          folderProgressVisible = true
          val remoteFolderIds = mutableMapOf<String, String?>()
          tree.directories.forEachIndexed { index, dir ->
            val phase = tr(
              R.string.atlas_creating_folders_0_1_f115bbbf,
              index + 1,
              tree.directories.size,
            )
            _uploads.update { list ->
              list.map { if (it.id == folderProgressId) it.copy(phase = phase) else it }
            }
            val parentRemoteId = if (dir.parentKey == null) folderId else remoteFolderIds[dir.parentKey]
            val created = repository.createFolder(
              repository.sanitizeUploadFolderName(dir.name),
              parentRemoteId,
            )
            remoteFolderIds[dir.key] = created.id
          }
          _uploads.update { list -> list.filterNot { it.id == folderProgressId } }
          folderProgressVisible = false

          var uploadedCount = 0
          var failedCount = 0
          for (file in tree.files) {
            val succeeded = uploadOne(file.uri, remoteFolderIds[file.parentKey])
            if (succeeded) uploadedCount++ else failedCount++
            if (authInvalidated()) break
          }
          when {
            failedCount > 0 -> emitMessage(
              tr(R.string.atlas_uploaded_0_files_1_failed_ee5e9789, uploadedCount, failedCount),
            )
            tree.files.isEmpty() -> emitMessage(
              tr(R.string.atlas_created_folder_0_07c6a996, tree.rootName),
            )
            else -> emitMessage(
              tr(R.string.atlas_uploaded_folder_0_1_files_c0b72990, tree.rootName, uploadedCount),
            )
          }
        }
      } catch (e: Throwable) {
        if (e is CancellationException) throw e
        handleFailure(e, tr(R.string.atlas_folder_upload_failed_997a6e60))
        if (folderProgressVisible) {
          _uploads.update { list ->
            list.map {
              if (it.id == folderProgressId) {
                it.copy(phase = tr(R.string.atlas_failed_09fef5d8), failed = true, done = true)
              } else {
                it
              }
            }
          }
        }
      } finally {
        releaseReadPermissions(persisted)
        AtlasWork.release(appContext)
        runOnMain(onFinished)
      }
    }
  }

  fun dismissUpload(id: String) {
    _uploads.update { list -> list.filterNot { it.id == id } }
  }

  fun clearFinishedUploads() {
    _uploads.update { list -> list.filterNot { it.done } }
  }

  fun clearProgress() {
    _uploads.value = emptyList()
  }

  private suspend fun uploadOne(uri: Uri, folderId: String?): Boolean {
    val id = UUID.randomUUID().toString()
    val name = repository.queryDisplayName(uri)?.takeIf { it.isNotBlank() } ?: "file"
    _uploads.update {
      it + UploadProgress(
        id = id,
        name = name,
        uploaded = 0,
        total = 0,
        phase = tr(R.string.atlas_preparing_96a9b7cd),
      )
    }
    return try {
      repository.uploadUri(uri, folderId) { uploaded, total, phase ->
        _uploads.update { list ->
          list.map {
            if (it.id == id) it.copy(uploaded = uploaded, total = total, phase = phase) else it
          }
        }
      }
      _uploads.update { list -> list.filterNot { it.id == id } }
      emitMessage(tr(R.string.atlas_uploaded_0_08715588, name))
      true
    } catch (e: Throwable) {
      if (e is CancellationException) throw e
      handleFailure(e, tr(R.string.atlas_upload_failed_31c9493a))
      _uploads.update { list ->
        list.map {
          if (it.id == id) {
            it.copy(phase = tr(R.string.atlas_failed_09fef5d8), failed = true, done = true)
          } else {
            it
          }
        }
      }
      false
    }
  }

  private fun authInvalidated(): Boolean {
    val auth = repository.state.value.auth
    return auth == null || !auth.sessionApproved
  }

  private fun handleFailure(e: Throwable, prefix: String = "") {
    if (e is AtlasApiException) {
      when (e.errorCode) {
        "SESSION_REVOKED", "TOKEN_EXPIRED", "UNAUTHORIZED" -> {
          if (repository.state.value.auth != null) {
            repository.logout()
            repository.clearThumbnailCache()
          }
        }
      }
    }
    val msg = friendlyError(e)
    emitMessage(if (prefix.isNotEmpty() && !msg.startsWith(prefix)) prefix + msg else msg)
  }

  private fun emitMessage(message: String) {
    _messages.tryEmit(message)
  }

  private fun persistReadPermissions(uris: List<Uri>): List<Uri> {
    val persisted = mutableListOf<Uri>()
    val resolver = appContext.contentResolver
    for (uri in uris) {
      val ok = runCatching {
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }.isSuccess
      if (ok) persisted.add(uri)
    }
    return persisted
  }

  private fun releaseReadPermissions(uris: List<Uri>) {
    val resolver = appContext.contentResolver
    for (uri in uris) {
      runCatching {
        resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    }
  }

  private fun runOnMain(block: () -> Unit) {
    mainHandler.post { runCatching { block() } }
  }
}
