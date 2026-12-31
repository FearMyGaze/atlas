package com.atlas.app.data

import com.atlas.app.R
import com.atlas.app.tr

import com.atlas.app.BuildConfig
import java.util.Locale

data class UserDto(
  val id: String? = null,
  val email: String? = null,
  val tier: String? = null,
)

data class QuotaDto(
  val quota_bytes: Long? = null,
  val usage_bytes: Long? = null,
) {
  val quotaBytes: Long get() = quota_bytes ?: 0L
  val usageBytes: Long get() = usage_bytes ?: 0L
  val fraction: Float
    get() = if (quotaBytes <= 0L) 0f else (usageBytes.toDouble() / quotaBytes.toDouble()).toFloat().coerceIn(0f, 1f)
}

data class AuthResponse(
  val token: String? = null,
  val session_id: String? = null,
  val session_approved: Boolean? = null,
  val user: UserDto? = null,
  val quota: QuotaDto? = null,
)

data class RefreshResponse(
  val token: String? = null,
  val user: UserDto? = null,
  val quota: QuotaDto? = null,
)

data class MeResponse(
  val id: String? = null,
  val tier: String? = null,
  val quota: QuotaDto? = null,
)

data class SessionDto(
  val id: String? = null,
  val user_id: String? = null,
  val device_name: String? = null,
  val ip: String? = null,
  val user_agent: String? = null,
  val approved: Boolean? = null,
  val created_at: String? = null,
)

data class FileDto(
  val id: String? = null,
  val user_id: String? = null,
  val folder_id: String? = null,
  val size: Long? = null,
  val mime_type: String? = null,
  val file_type: String? = null,
  val status: String? = null,
  val chunk_count: Long? = null,
  val created_at: String? = null,
  val accessed_at: String? = null,
  val deleted_at: String? = null,
  val encrypted_name: String? = null,
  val encrypted_hash: String? = null,
  val encrypted_meta: String? = null,
  val has_thumbnail: Boolean? = null,
  val salt: String? = null,
) {
  fun displayName(): String {
    val name = encrypted_name?.takeIf { it.isNotBlank() } ?: id ?: "file"
    return name
  }
}

data class PlaybackRequest(
  val fileId: String = "",
  val publicToken: String? = null,
  val dto: FileDto? = null,
  val name: String,
  val mimeType: String = "application/octet-stream",
  val fileType: String = "other",
  val passphrase: String? = null,
  val sizeHint: Long? = null,
) {
  val isVideo: Boolean
    get() = fileType == "video" || mimeType.lowercase().startsWith("video/")

  val isAudio: Boolean
    get() = fileType == "audio" || mimeType.lowercase().startsWith("audio/")
}

fun isPlayableMedia(fileType: String?, mimeType: String?): Boolean {
  val mime = mimeType?.lowercase().orEmpty()
  return fileType == "video" ||
    fileType == "audio" ||
    mime.startsWith("video/") ||
    mime.startsWith("audio/")
}

data class PreparedPlayback(
  val request: PlaybackRequest,
  val dataSource: SeekableMediaDataSource,
  val size: Long,
  val isVideo: Boolean,
  val resumePositionMs: Long = 0L,
  val playbackKey: String = request.fileId,
)

data class FolderDto(
  val id: String? = null,
  val user_id: String? = null,
  val parent_id: String? = null,
  val name: String? = null,
  val created_at: String? = null,
) {
  fun displayName(): String = name?.takeIf { it.isNotBlank() } ?: id ?: "folder"
}

data class FolderContentsResponse(
  val folder: FolderDto? = null,
  val files: List<FileDto>? = null,
  val folders: List<FolderDto>? = null,
)

data class PermissionDto(
  val id: String? = null,
  val resource_type: String? = null,
  val resource_id: String? = null,
  val user_id: String? = null,
  val granted_by: String? = null,
  val permission: String? = null,
  val created_at: String? = null,
)

data class ShareDto(
  val id: String? = null,
  val user_id: String? = null,
  val resource_type: String? = null,
  val resource_id: String? = null,
  val permission: String? = null,
  val token: String? = null,
  val expires_at: String? = null,
  val created_at: String? = null,
)

data class ShareAccessResponse(
  val share: ShareDto? = null,
  val folder: FolderDto? = null,
  val files: List<FileDto>? = null,
  val folders: List<FolderDto>? = null,
  val resource_type: String? = null,
  val resource_id: String? = null,
  val permission: String? = null,
)

data class UploadInitResponse(
  val upload_id: String? = null,
  val chunk_size: Long? = null,
  val expires_at: String? = null,
)

data class UploadChunkResponse(
  val chunk_index: Int? = null,
  val received: Long? = null,
)

data class UploadCompleteResponse(
  val file_id: String? = null,
  val size: Long? = null,
  val filename: String? = null,
  val quota: QuotaDto? = null,
)

data class UrlDownloadResponse(
  val id: String? = null,
  val request_id: String? = null,
  val status: String? = null,
  val file_id: String? = null,
  val salt: String? = null,
  val passphrase: String? = null,
  val encryption: String? = null,
  val encryption_version: Int? = null,
  val file_name: String? = null,
  val mime_type: String? = null,
  val file_type: String? = null,
  val size: Long? = null,
  val quota: QuotaDto? = null,
)

data class DownloadRequestDto(
  val id: String? = null,
  val user_id: String? = null,
  val url: String? = null,
  val format: String? = null,
  val status: String? = null,
  val error_code: String? = null,
  val error_message: String? = null,
  val file_id: String? = null,
  val file_name: String? = null,
  val salt: String? = null,
  val mime_type: String? = null,
  val file_type: String? = null,
  val size: Long? = null,
  val created_at: String? = null,
)

data class EncryptedNotificationDto(
  val id: String? = null,
  val user_id: String? = null,
  val ciphertext: String? = null,
  val nonce: String? = null,
  val key_id: String? = null,
  val created_at: String? = null,
)

data class AppNotification(
  val id: String = "",
  val title: String = "",
  val body: String = "",
  val status: String = "",
  val url: String = "",
  val fileName: String = "",
  val fileId: String = "",
  val requestId: String = "",
  val createdAt: String = "",
)

data class NotificationPayload(
  val title: String = "",
  val body: String = "",
  val status: String = "",
  val url: String = "",
  val fileName: String = "",
  val fileId: String = "",
  val requestId: String = "",
  val createdAt: String = "",
)

data class VaultDto(
  val id: String? = null,
  val user_id: String? = null,
  val kdf: String? = null,
  val kdf_salt: String? = null,
  val kdf_memory_kb: Int? = null,
  val kdf_iterations: Int? = null,
  val kdf_parallelism: Int? = null,
  val wrapped_vault_key: String? = null,
  val wrap_nonce: String? = null,
  val recovery_wrapped_key: String? = null,
  val recovery_nonce: String? = null,
  val created_at: String? = null,
  val updated_at: String? = null,
)

data class FileKeyDto(
  val id: String? = null,
  val user_id: String? = null,
  val file_id: String? = null,
  val key_type: String? = null,
  val wrapped_key: String? = null,
  val nonce: String? = null,
  val created_at: String? = null,
  val updated_at: String? = null,
)

data class ErrorDto(
  val error_code: String? = null,
  val message: String? = null,
)

data class StoredAuth(
  val token: String = "",
  val sessionId: String = "",
  val sessionApproved: Boolean = false,
  val user: UserDto = UserDto(),
  val quota: QuotaDto = QuotaDto(),
)

data class StoredSecret(
  val fileId: String = "",
  val passphrase: String = "",
  val saltHex: String = "",
  val encrypted: Boolean = true,
  val keyType: String = "passphrase",
  val aeadKeyHex: String = "",
  val ownerId: String? = null,
)

data class StoredFile(
  val fileId: String = "",
  val name: String = "",
  val mimeType: String = "application/octet-stream",
  val fileType: String = "other",
  val plaintextSize: Long = 0L,
  val serverSize: Long = 0L,
  val createdAt: String = "",
  val source: String = "upload",
  val status: String = "ready",
  val saltHex: String = "",
  val passphrase: String = "",
  val encrypted: Boolean = true,
  val ownerId: String? = null,
  val folderId: String? = null,
  val hasThumbnail: Boolean = false,
) {
  fun toFileDto(): FileDto = FileDto(
    id = fileId,
    folder_id = folderId,
    size = plaintextSize,
    mime_type = mimeType,
    file_type = fileType,
    status = status,
    created_at = createdAt,
    encrypted_name = name,
    // Client-encrypted uploads cannot be thumbnailed by the server;
    // server-side URL downloads can.
    has_thumbnail = hasThumbnail || (source == "url" && (fileType == "video" || fileType == "audio" || fileType == "image")),
    salt = saltHex,
  )
}

data class StoredShare(
  val id: String = "",
  val token: String = "",
  val resourceType: String = "",
  val resourceId: String = "",
  val permission: String = "",
  val expiresAt: String = "",
  val createdAt: String = "",
  val label: String = "",
  val ownerId: String? = null,
)

data class StoredState(
  val serverUrl: String = BuildConfig.DEFAULT_SERVER_URL,
  val bundledServerUrl: String = "",
  val auth: StoredAuth? = null,
  val vault: VaultDto? = null,
  val secrets: Map<String, StoredSecret> = emptyMap(),
  val localFiles: List<StoredFile> = emptyList(),
  val createdShares: List<StoredShare> = emptyList(),
  val playbackPositions: Map<String, Long> = emptyMap(),
  val notificationKeys: Map<String, String> = emptyMap(),
  val pendingUrlPassphrases: Map<String, String> = emptyMap(),
  val biometricLockEnabled: Boolean = false,
)

fun formatBytes(bytes: Long): String {
  if (bytes < 0) return tr(R.string.atlas_0_b_3dd9896c)
  if (bytes < 1024) return "$bytes " + tr(R.string.atlas_b_ae4f281d)
  val units = arrayOf(tr(R.string.atlas_kib_ca54b094), tr(R.string.atlas_mib_0531de27), tr(R.string.atlas_gib_3b181930), tr(R.string.atlas_tib_f36083fe))
  var value = bytes.toDouble()
  var idx = -1
  while (value >= 1024.0 && idx < units.lastIndex) {
    value /= 1024.0
    idx++
  }
  return String.format(Locale.US, "%.1f %s", value, units[idx])
}

fun formatPercent(fraction: Float): String = String.format(Locale.US, "%.1f%%", fraction * 100f)
