package com.atlas.app.data

import com.atlas.app.tr

import com.atlas.app.R

import com.atlas.app.acceptLanguage
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

class AtlasApiException(
  val status: Int,
  val errorCode: String,
  override val message: String,
) : Exception(message)

sealed interface ShareAccessResult {
  data class Json(val data: ShareAccessResponse) : ShareAccessResult
  data class FileStream(val response: Response) : ShareAccessResult
}

/**
 * HTTP client for all non-admin Atlas endpoints. Calls are blocking and must be
 * invoked from an IO dispatcher.
 */
class AtlasApi(
  private val baseUrlProvider: () -> String?,
  private val authProvider: () -> StoredAuth?,
  private val onRefreshed: (RefreshResponse) -> Unit,
) {
  private val gson = Gson()
  private val client = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.SECONDS)
    .writeTimeout(90, TimeUnit.SECONDS)
    .retryOnConnectionFailure(true)
    .build()

  private val jsonMedia = "application/json; charset=utf-8".toMediaType()
  private val binaryMedia = "application/octet-stream".toMediaType()
  private val refreshLock = Any()

  // --- Auth ---

  fun register(email: String, password: String, deviceName: String): AuthResponse {
    val body = JsonObject().apply {
      addProperty("email", email)
      addProperty("password", password)
      addProperty("device_name", deviceName)
    }
    return gson.fromJson(executeJson("POST", "/auth/register", body = body, auth = false), AuthResponse::class.java)
  }

  fun login(email: String, password: String, deviceName: String): AuthResponse {
    val body = JsonObject().apply {
      addProperty("email", email)
      addProperty("password", password)
      addProperty("device_name", deviceName)
    }
    return gson.fromJson(executeJson("POST", "/auth/login", body = body, auth = false), AuthResponse::class.java)
  }

  fun refresh(): RefreshResponse = gson.fromJson(refreshRaw(), RefreshResponse::class.java)

  fun changePassword(currentPassword: String, newPassword: String): RefreshResponse {
    val body = JsonObject().apply {
      addProperty("current_password", currentPassword)
      addProperty("new_password", newPassword)
    }
    return gson.fromJson(
      executeJson("PUT", "/auth/password", body = body),
      RefreshResponse::class.java,
    )
  }

  fun me(): MeResponse = gson.fromJson(executeJson("GET", "/auth/me"), MeResponse::class.java)

  fun deleteAccount() {
    executeJson("DELETE", "/auth/me")
  }

  fun listSessions(): List<SessionDto> {
    return try {
      val text = executeJson("GET", "/auth/sessions")
      gson.fromJson(text, Array<SessionDto>::class.java)?.toList() ?: emptyList()
    } catch (e: AtlasApiException) {
      if (e.errorCode == "NO_SESSIONS") emptyList() else throw e
    }
  }

  fun revokeSession(sessionId: String) {
    executeJson("DELETE", "/auth/sessions/$sessionId")
  }

  // --- Folders ---

  fun listFolders(): List<FolderDto> {
    return try {
      val text = executeJson("GET", "/folders")
      gson.fromJson(text, Array<FolderDto>::class.java)?.toList() ?: emptyList()
    } catch (e: AtlasApiException) {
      if (e.errorCode == "NO_FOLDERS") emptyList() else throw e
    }
  }

  fun listSharedFolders(): List<FolderDto> {
    return try {
      val text = executeJson("GET", "/folders/shared")
      gson.fromJson(text, Array<FolderDto>::class.java)?.toList() ?: emptyList()
    } catch (e: AtlasApiException) {
      if (e.errorCode == "NO_SHARED_FOLDERS") emptyList() else throw e
    }
  }

  fun createFolder(name: String, parentId: String?): FolderDto {
    val body = JsonObject().apply {
      addProperty("name", name)
      if (!parentId.isNullOrBlank()) addProperty("parent_id", parentId)
    }
    return gson.fromJson(executeJson("POST", "/folders", body = body), FolderDto::class.java)
  }

  fun getFolder(folderId: String): FolderContentsResponse {
    return gson.fromJson(executeJson("GET", "/folders/$folderId"), FolderContentsResponse::class.java)
  }

  fun updateFolder(folderId: String, name: String?, parentId: String?) {
    val body = JsonObject().apply {
      if (!name.isNullOrEmpty()) addProperty("name", name)
      // Always include parent_id explicitly: an omitted parent_id in the
      // server's request struct deserializes as null and moves the folder.
      if (parentId == null) add("parent_id", JsonNull.INSTANCE) else addProperty("parent_id", parentId)
    }
    executeJson("PUT", "/folders/$folderId", body = body)
  }

  fun deleteFolder(folderId: String) {
    executeJson("DELETE", "/folders/$folderId")
  }

  fun shareFolder(folderId: String, userId: String, permission: String): PermissionDto {
    val body = JsonObject().apply {
      addProperty("user_id", userId)
      addProperty("permission", permission)
    }
    return gson.fromJson(executeJson("POST", "/folders/$folderId/share", body = body), PermissionDto::class.java)
  }

  fun revokeFolderShare(folderId: String, userId: String) {
    executeJson("DELETE", "/folders/$folderId/share", query = mapOf("user_id" to userId))
  }

  // --- Encrypted key vault ---

  fun getVault(): VaultDto? {
    return try {
      gson.fromJson(executeJson("GET", "/vault"), VaultDto::class.java)
    } catch (e: AtlasApiException) {
      if (e.errorCode == "VAULT_NOT_FOUND") null else throw e
    }
  }

  fun createVault(vault: VaultDto): VaultDto {
    return gson.fromJson(executeJson("POST", "/vault", body = vaultBody(vault)), VaultDto::class.java)
  }

  fun updateVault(vault: VaultDto): VaultDto {
    return gson.fromJson(executeJson("PUT", "/vault", body = vaultBody(vault)), VaultDto::class.java)
  }

  fun listFileKeys(): List<FileKeyDto> {
    return try {
      val text = executeJson("GET", "/vault/keys")
      gson.fromJson(text, Array<FileKeyDto>::class.java)?.toList() ?: emptyList()
    } catch (e: AtlasApiException) {
      if (e.errorCode == "NO_FILE_KEYS") emptyList() else throw e
    }
  }

  fun putFileKey(fileId: String, keyType: String, wrappedKey: String, nonce: String): FileKeyDto {
    val body = JsonObject().apply {
      addProperty("key_type", keyType)
      addProperty("wrapped_key", wrappedKey)
      addProperty("nonce", nonce)
    }
    return gson.fromJson(executeJson("PUT", "/vault/keys/$fileId", body = body), FileKeyDto::class.java)
  }

  fun deleteFileKey(fileId: String) {
    executeJson("DELETE", "/vault/keys/$fileId")
  }

  private fun vaultBody(vault: VaultDto): JsonObject {
    return JsonObject().apply {
      addProperty("kdf", vault.kdf ?: "argon2id")
      addProperty("kdf_salt", vault.kdf_salt.orEmpty())
      addProperty("kdf_memory_kb", vault.kdf_memory_kb ?: 0)
      addProperty("kdf_iterations", vault.kdf_iterations ?: 0)
      addProperty("kdf_parallelism", vault.kdf_parallelism ?: 0)
      addProperty("wrapped_vault_key", vault.wrapped_vault_key.orEmpty())
      addProperty("wrap_nonce", vault.wrap_nonce.orEmpty())
      if (!vault.recovery_wrapped_key.isNullOrBlank()) {
        addProperty("recovery_wrapped_key", vault.recovery_wrapped_key)
        addProperty("recovery_nonce", vault.recovery_nonce.orEmpty())
      }
    }
  }

  // --- Shares ---

  fun createShare(
    resourceType: String,
    resourceId: String,
    permission: String,
    expiresInHours: Int?,
  ): ShareDto {
    val body = JsonObject().apply {
      addProperty("resource_type", resourceType)
      addProperty("resource_id", resourceId)
      addProperty("permission", permission)
      if (expiresInHours != null) addProperty("expires_in_hours", expiresInHours)
    }
    return gson.fromJson(executeJson("POST", "/shares", body = body), ShareDto::class.java)
  }

  fun revokeShare(shareId: String) {
    executeJson("DELETE", "/shares/$shareId")
  }

  fun accessShare(token: String): ShareAccessResult {
    val request = Request.Builder()
      .url(buildUrl("/shares/$token"))
      .header("User-Agent", USER_AGENT)
      .header("Accept", "application/json, application/octet-stream;q=0.9, */*;q=0.5")
      .header("Accept-Language", acceptLanguage())
      .get()
      .build()
    val response = executeCall(request)
    if (!response.isSuccessful) throw parseErrorAndClose(response)
    val contentType = response.header("Content-Type")?.lowercase().orEmpty()
    if (contentType.contains("application/json")) {
      val text = response.use { it.body.string() }
      return ShareAccessResult.Json(gson.fromJson(text, ShareAccessResponse::class.java))
    }
    return ShareAccessResult.FileStream(response)
  }

  /** Opens a public share response, optionally with a Range header for seeking. */
  fun openShareFile(token: String, range: String? = null): Response {
    val builder = Request.Builder()
      .url(buildUrl("/shares/$token"))
      .header("User-Agent", USER_AGENT)
      .header("Accept", "application/octet-stream, */*")
      .header("Accept-Language", acceptLanguage())
      .get()
    if (!range.isNullOrBlank()) builder.header("Range", range)
    val response = executeCall(builder.build())
    if (!response.isSuccessful) throw parseErrorAndClose(response)
    return response
  }

  // --- Upload ---

  fun initUpload(
    totalSize: Long,
    chunkCount: Long,
    mimeType: String,
    fileName: String,
    encryptedName: String = "",
    encryptedHash: String = "",
    encryptedMeta: String = "",
    folderId: String? = null,
  ): UploadInitResponse {
    val body = JsonObject().apply {
      addProperty("total_size", totalSize)
      addProperty("chunk_count", chunkCount)
      addProperty("mime_type", mimeType)
      addProperty("file_name", fileName)
      if (encryptedName.isNotEmpty()) addProperty("encrypted_name", encryptedName)
      if (encryptedHash.isNotEmpty()) addProperty("encrypted_hash", encryptedHash)
      if (encryptedMeta.isNotEmpty()) addProperty("encrypted_meta", encryptedMeta)
      if (!folderId.isNullOrBlank()) addProperty("folder_id", folderId)
    }
    return gson.fromJson(executeJson("POST", "/upload/init", body = body), UploadInitResponse::class.java)
  }

  fun uploadChunk(uploadId: String, index: Int, data: ByteArray): UploadChunkResponse {
    val requestBuilder = { auth: StoredAuth ->
      Request.Builder()
        .url(buildUrl("/upload/$uploadId/chunks/$index"))
        .header("User-Agent", USER_AGENT)
        .header("Authorization", "Bearer ${auth.token}")
        .header("X-Session-ID", auth.sessionId)
        .header("Accept", "application/json")
        .header("Accept-Language", acceptLanguage())
        .put(data.toRequestBody(binaryMedia))
        .build()
    }
    val response = executeAuthenticated(requestBuilder)
    return response.use { resp ->
      if (!resp.isSuccessful) throw parseError(resp)
      gson.fromJson(resp.body.string(), UploadChunkResponse::class.java)
    }
  }

  fun completeUpload(
    uploadId: String,
    totalSize: Long,
    chunkCount: Long,
    mimeType: String,
    fileName: String,
    fileType: String,
  ): UploadCompleteResponse {
    val body = JsonObject().apply {
      addProperty("total_size", totalSize)
      addProperty("chunk_count", chunkCount)
      addProperty("mime_type", mimeType)
      addProperty("file_name", fileName)
      addProperty("file_type", fileType)
    }
    return gson.fromJson(
      executeJson("POST", "/upload/$uploadId/complete", body = body),
      UploadCompleteResponse::class.java,
    )
  }

  // --- URL downloads ---

  fun downloadFromUrl(
    url: String,
    passphrase: String,
    format: String,
    folderId: String? = null,
  ): UrlDownloadResponse {
    val body = JsonObject().apply {
      addProperty("url", url)
      if (passphrase.isNotEmpty()) addProperty("passphrase", passphrase)
      if (format.isNotEmpty()) addProperty("format", format)
      if (!folderId.isNullOrBlank()) addProperty("folder_id", folderId)
    }
    return gson.fromJson(executeJson("POST", "/downloads", body = body), UrlDownloadResponse::class.java)
  }

  // --- Files ---

  fun listFiles(): List<FileDto> {
    return try {
      val text = executeJson("GET", "/files")
      gson.fromJson(text, Array<FileDto>::class.java)?.toList() ?: emptyList()
    } catch (e: AtlasApiException) {
      if (e.errorCode == "NO_FILES") emptyList() else throw e
    }
  }

  fun listDownloadRequests(): List<DownloadRequestDto> {
    return try {
      val text = executeJson("GET", "/downloads/requests")
      gson.fromJson(text, Array<DownloadRequestDto>::class.java)?.toList() ?: emptyList()
    } catch (e: AtlasApiException) {
      if (e.errorCode == "NO_DOWNLOAD_REQUESTS") emptyList() else throw e
    }
  }

  fun getDownloadRequest(requestId: String): DownloadRequestDto {
    return gson.fromJson(
      executeJson("GET", "/downloads/requests/$requestId"),
      DownloadRequestDto::class.java,
    )
  }

  fun cancelDownloadRequest(requestId: String) {
    executeJson("DELETE", "/downloads/requests/$requestId")
  }

  fun listEncryptedNotifications(): List<EncryptedNotificationDto> {
    return try {
      val text = executeJson("GET", "/notifications")
      gson.fromJson(text, Array<EncryptedNotificationDto>::class.java)?.toList() ?: emptyList()
    } catch (e: AtlasApiException) {
      if (e.errorCode == "NO_NOTIFICATIONS") emptyList() else throw e
    }
  }

  fun createEncryptedNotification(ciphertext: String, nonce: String, keyId: String): EncryptedNotificationDto {
    val body = JsonObject().apply {
      addProperty("ciphertext", ciphertext)
      addProperty("nonce", nonce)
      addProperty("key_id", keyId)
    }
    return gson.fromJson(
      executeJson("POST", "/notifications", body = body),
      EncryptedNotificationDto::class.java,
    )
  }

  fun deleteEncryptedNotification(notificationId: String) {
    executeJson("DELETE", "/notifications/$notificationId")
  }

  fun clearEncryptedNotifications() {
    executeJson("DELETE", "/notifications")
  }

  fun deleteFile(fileId: String) {
    executeJson("DELETE", "/files/$fileId")
  }

  /** Soft-deletes all [fileIds] in one request so bulk deletions do not hit rate limits. */
  fun deleteFiles(fileIds: List<String>) {
    if (fileIds.isEmpty()) return
    val body = JsonObject().apply {
      add("ids", JsonArray().apply { fileIds.forEach { add(it) } })
    }
    executeJson("DELETE", "/files/batch", body = body)
  }

  fun moveFile(fileId: String, folderId: String?) {
    val body = JsonObject().apply {
      if (folderId.isNullOrBlank()) add("folder_id", JsonNull.INSTANCE) else addProperty("folder_id", folderId)
    }
    executeJson("PUT", "/files/$fileId", body = body)
  }

  fun restoreFile(fileId: String) {
    executeJson("POST", "/files/$fileId/restore", body = JsonObject())
  }

  /** Opens a streaming download response for a file (optionally a byte range). */
  fun openFile(fileId: String, range: String? = null): Response {
    return openBinary("/files/$fileId", range)
  }

  fun getThumbnail(fileId: String): ByteArray {
    val response = openBinary("/thumbnails/$fileId", null)
    return response.use { resp ->
      if (!resp.isSuccessful) throw parseError(resp)
      resp.body.bytes()
    }
  }

  private fun openBinary(path: String, range: String?): Response {
    val requestBuilder = { auth: StoredAuth ->
      val b = Request.Builder()
        .url(buildUrl(path))
        .header("User-Agent", USER_AGENT)
        .header("Authorization", "Bearer ${auth.token}")
        .header("X-Session-ID", auth.sessionId)
        .header("Accept", "*/*")
        .header("Accept-Language", acceptLanguage())
        .get()
      if (!range.isNullOrBlank()) b.header("Range", range)
      b.build()
    }
    val response = executeAuthenticated(requestBuilder)
    if (!response.isSuccessful) throw parseErrorAndClose(response)
    return response
  }

  // --- Low-level HTTP ---

  private fun executeJson(
    method: String,
    path: String,
    query: Map<String, String> = emptyMap(),
    body: JsonObject? = null,
    auth: Boolean = true,
    allowRefresh: Boolean = true,
  ): String {
    val requestBuilder = { a: StoredAuth ->
      val builder = Request.Builder()
        .url(buildUrl(path, query))
        .header("User-Agent", USER_AGENT)
        .header("Accept", "application/json")
        .header("Accept-Language", acceptLanguage())
        .header("Authorization", "Bearer ${a.token}")
        .header("X-Session-ID", a.sessionId)
      when (method.uppercase()) {
        "GET" -> builder.get()
        "DELETE" -> if (body == null) builder.delete() else builder.delete(jsonBody(body))
        "PUT" -> builder.put(jsonBody(body ?: JsonObject()))
        "POST" -> builder.post(jsonBody(body ?: JsonObject()))
        else -> throw IllegalArgumentException(tr(R.string.atlas_unsupported_method_0_4d66c8b2, method))
      }
      builder.build()
    }

    val response = if (auth) {
      executeAuthenticated(requestBuilder, allowRefresh)
    } else {
      val builder = Request.Builder()
        .url(buildUrl(path, query))
        .header("User-Agent", USER_AGENT)
        .header("Accept", "application/json")
        .header("Accept-Language", acceptLanguage())
      when (method.uppercase()) {
        "GET" -> builder.get()
        "DELETE" -> if (body == null) builder.delete() else builder.delete(jsonBody(body))
        "PUT" -> builder.put(jsonBody(body ?: JsonObject()))
        "POST" -> builder.post(jsonBody(body ?: JsonObject()))
        else -> throw IllegalArgumentException(tr(R.string.atlas_unsupported_method_0_4d66c8b2, method))
      }
      executeCall(builder.build())
    }

    return response.use { resp ->
      if (!resp.isSuccessful) throw parseError(resp)
      resp.body.string()
    }
  }

  private fun executeAuthenticated(
    requestBuilder: (StoredAuth) -> Request,
    allowRefresh: Boolean = true,
  ): Response {
    var auth = requireAuth()
    var response = executeCall(requestBuilder(auth))
    if (response.code == 401 && allowRefresh) {
      val error = parseErrorAndClose(response)
      if (error.errorCode == "TOKEN_EXPIRED" || error.errorCode == "UNAUTHORIZED") {
        refreshSynchronized()
        auth = requireAuth()
        response = executeCall(requestBuilder(auth))
      } else {
        throw error
      }
    }
    return response
  }

  private fun refreshSynchronized(): RefreshResponse {
    synchronized(refreshLock) {
      val text = refreshRawLocked()
      return gson.fromJson(text, RefreshResponse::class.java)
    }
  }

  private fun refreshRaw(): String = synchronized(refreshLock) { refreshRawLocked() }

  private fun refreshRawLocked(): String {
    val auth = requireAuth()
    val request = Request.Builder()
      .url(buildUrl("/auth/refresh"))
      .header("User-Agent", USER_AGENT)
      .header("Accept", "application/json")
      .header("Accept-Language", acceptLanguage())
      .header("Authorization", "Bearer ${auth.token}")
      .header("X-Session-ID", auth.sessionId)
      .post(jsonBody(JsonObject()))
      .build()
    val response = executeCall(request)
    if (!response.isSuccessful) throw parseErrorAndClose(response)
    val text = response.use { it.body.string() }
    val parsed = gson.fromJson(text, RefreshResponse::class.java)
    if (parsed.token.isNullOrBlank()) {
      throw AtlasApiException(401, "TOKEN_EXPIRED", tr(R.string.atlas_server_did_not_return_a_refreshed_token_88b027f9))
    }
    onRefreshed(parsed)
    return text
  }

  private fun requireAuth(): StoredAuth {
    val auth = authProvider() ?: throw AtlasApiException(401, "UNAUTHORIZED", tr(R.string.atlas_not_signed_in_848d80ca))
    if (auth.token.isBlank() || auth.sessionId.isBlank()) {
      throw AtlasApiException(401, "UNAUTHORIZED", tr(R.string.atlas_not_signed_in_848d80ca))
    }
    return auth
  }

  private fun jsonBody(obj: JsonObject): RequestBody = gson.toJson(obj).toRequestBody(jsonMedia)

  private fun executeCall(request: Request): Response {
    return try {
      client.newCall(request).execute()
    } catch (e: IOException) {
      throw AtlasApiException(0, "NETWORK_ERROR", e.message ?: tr(R.string.atlas_network_error_6cc153f0))
    } catch (e: IllegalArgumentException) {
      throw AtlasApiException(0, "INVALID_SERVER", e.message ?: tr(R.string.atlas_invalid_server_url_2d8ed86e))
    }
  }

  private fun parseErrorAndClose(response: Response): AtlasApiException {
    return response.use { parseError(it) }
  }

  private fun parseError(response: Response): AtlasApiException {
    val raw = try {
      response.body.string()
    } catch (_: Exception) {
      ""
    }
    val parsed = try {
      gson.fromJson(raw, ErrorDto::class.java)
    } catch (_: Exception) {
      null
    }
    val code = parsed?.error_code?.takeIf { it.isNotBlank() }
      ?: if (response.code == 401) "UNAUTHORIZED" else "HTTP_${response.code}"
    val message = parsed?.message?.takeIf { it.isNotBlank() }
      ?: tr(R.string.atlas_request_failed_0_59025e2d, response.code)
    return AtlasApiException(response.code, code, message)
  }

  internal fun buildUrl(path: String, query: Map<String, String> = emptyMap()): HttpUrl {
    val baseStr = baseUrlProvider()?.trim()?.trimEnd('/')
    if (baseStr.isNullOrBlank()) throw AtlasApiException(0, "NO_SERVER", tr(R.string.atlas_server_url_is_not_configured_2b743b0d))
    val base = try {
      baseStr.toHttpUrlOrNull()
    } catch (_: Exception) {
      null
    } ?: throw AtlasApiException(0, "INVALID_SERVER", tr(R.string.atlas_invalid_server_url_2d8ed86e))
    if (!base.isHttps && !(base.scheme == "http" && isLocalOrPrivateHost(base.host))) {
      throw AtlasApiException(
        0,
        "INSECURE_SERVER",
        tr(R.string.atlas_use_https_for_remote_servers_http_is_onl_d76ed94c),
      )
    }
    val builder = base.newBuilder()
    path.trim('/').split('/').filter { it.isNotEmpty() }.forEach { builder.addPathSegment(it) }
    query.forEach { (k, v) -> builder.addQueryParameter(k, v) }
    return builder.build() ?: throw AtlasApiException(0, "INVALID_SERVER", tr(R.string.atlas_invalid_server_url_2d8ed86e))
  }

  companion object {
    const val USER_AGENT = "AtlasAndroid/1.0"
    const val CHUNK_SIZE = 10L * 1024L * 1024L
    const val MAX_UPLOAD_CHUNK = 10 * 1024 * 1024

    val KNOWN_MIMES = setOf(
      "text/plain",
      "application/octet-stream",
      "application/pdf",
      "image/jpeg",
      "image/png",
      "image/webp",
      "image/gif",
      "image/bmp",
      "image/tiff",
      "video/mp4",
      "video/webm",
      "video/ogg",
      "video/quicktime",
      "video/x-matroska",
      "video/avi",
      "audio/mpeg",
      "audio/mp3",
      "audio/wav",
      "audio/ogg",
      "audio/flac",
      "audio/aac",
      "audio/m4a",
    )

    /**
     * Validates and normalizes a user-entered server URL. HTTPS is required for
     * remote hosts; cleartext HTTP is accepted only for localhost, the Android
     * emulator host aliases, `.local` names, and private/loopback IP literals
     * so the app can be tested against a local server.
     */
    fun normalizeServerUrl(raw: String): String {
      val trimmed = raw.trim().trimEnd('/')
      if (trimmed.isEmpty()) throw IllegalArgumentException(tr(R.string.atlas_enter_a_server_url_fbd951f7))
      val parsed = trimmed.toHttpUrlOrNull()
        ?: throw IllegalArgumentException(tr(R.string.atlas_invalid_url_bed22f60))
      if (!parsed.isHttps && !(parsed.scheme == "http" && isLocalOrPrivateHost(parsed.host))) {
        throw IllegalArgumentException(
          tr(R.string.atlas_use_https_for_remote_servers_http_is_onl_d76ed94c),
        )
      }
      if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
        throw IllegalArgumentException(tr(R.string.atlas_urls_with_embedded_credentials_are_not_a_9defc41f))
      }
      if (parsed.query != null || parsed.fragment != null) {
        throw IllegalArgumentException(tr(R.string.atlas_server_url_must_not_contain_a_query_or_f_2e5ed030))
      }
      val host = parsed.host
      if (host.isBlank()) throw IllegalArgumentException(tr(R.string.atlas_invalid_server_host_c4fd6759))
      return trimmed
    }

    internal fun isLocalOrPrivateHost(host: String): Boolean {
      val h = host.lowercase().trimEnd('.')
      if (h.isEmpty()) return false
      if (h == "localhost" || h.endsWith(".localhost")) return true
      if (h == "::1" || h == "[::1]" || h == "0:0:0:0:0:0:0:1") return true
      if (h == "10.0.2.2" || h == "10.0.3.2") return true
      if (h.endsWith(".local")) return true
      val parts = h.split('.')
      if (parts.size != 4) return false
      val octets = parts.map { part -> part.toIntOrNull()?.takeIf { it in 0..255 } ?: return false }
      return octets[0] == 10 ||
        (octets[0] == 172 && octets[1] in 16..31) ||
        (octets[0] == 192 && octets[1] == 168) ||
        octets[0] == 127 ||
        (octets[0] == 169 && octets[1] == 254)
    }

    fun expectedFileType(mime: String): String {
      if (mime == "application/octet-stream") return "other"
      return when {
        mime.startsWith("video/") -> "video"
        mime.startsWith("audio/") -> "audio"
        mime.startsWith("image/") -> "image"
        else -> "document"
      }
    }

    fun normalizeMime(mime: String?, fileName: String): String {
      val candidate = mime?.lowercase()?.substringBefore(';')?.trim().orEmpty()
      val mapped = when (candidate) {
        "image/jpg" -> "image/jpeg"
        "audio/mp4" -> "audio/m4a"
        "audio/x-m4a" -> "audio/m4a"
        "audio/x-wav" -> "audio/wav"
        "video/x-msvideo" -> "video/avi"
        "image/x-ms-bmp" -> "image/bmp"
        "image/x-tiff" -> "image/tiff"
        else -> candidate
      }
      if (mapped in KNOWN_MIMES && mapped != "application/octet-stream") return mapped
      val ext = fileName.substringAfterLast('.', "").lowercase()
      val fromExt = when (ext) {
        "txt", "log", "md", "csv" -> "text/plain"
        "pdf" -> "application/pdf"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "tif", "tiff" -> "image/tiff"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "ogv" -> "video/ogg"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "avi" -> "video/avi"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        "m4a" -> "audio/m4a"
        else -> null
      }
      return fromExt ?: mapped.takeIf { it in KNOWN_MIMES } ?: "application/octet-stream"
    }
  }
}
