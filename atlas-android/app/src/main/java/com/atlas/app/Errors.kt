package com.atlas.app

import com.atlas.app.crypto.AtlasCryptoException
import com.atlas.app.crypto.PassphraseRequiredException
import com.atlas.app.data.AtlasApiException

fun friendlyError(e: Throwable): String {
  return when (e) {
    is PassphraseRequiredException -> tr(R.string.atlas_this_file_is_encrypted_enter_its_passphr_8f732eeb)
    is AtlasCryptoException -> e.message ?: tr(R.string.atlas_could_not_decrypt_the_file_b045a262)
    is AtlasApiException -> when (e.errorCode) {
      "LOGIN_FAILED" -> tr(R.string.atlas_incorrect_email_or_password_788d3735)
      "INVALID_PASSWORD" -> tr(R.string.atlas_current_password_is_incorrect_3dd580e7)
      "REGISTRATION_FAILED" -> tr(R.string.atlas_registration_failed_the_email_may_alread_db3bb2f9)
      "REGISTRATION_DISABLED" -> tr(R.string.atlas_public_registration_is_disabled_on_this_fa5b8b08)
      "SESSION_NOT_APPROVED" -> tr(R.string.atlas_this_device_session_is_awaiting_administ_19c099c2)
      "SESSION_REVOKED" -> tr(R.string.atlas_this_session_has_been_revoked_please_sig_f12b5dad)
      "TOO_MANY_PENDING_SESSIONS" -> tr(R.string.atlas_too_many_pending_sessions_for_this_accou_39562cc9)
      "TOO_MANY_REQUESTS" -> tr(R.string.atlas_too_many_requests_please_wait_and_try_ag_5c2cf77d)
      "TOO_MANY_UPLOADS" -> tr(R.string.atlas_too_many_uploads_are_already_in_progress_180fe0df)
      "QUOTA_EXCEEDED_UPLOAD" -> tr(R.string.atlas_this_upload_would_exceed_your_storage_qu_d3022c20)
      "QUOTA_EXCEEDED_CHUNK" -> tr(R.string.atlas_upload_chunk_would_exceed_your_storage_q_0b3fcad3)
      "QUOTA_EXCEEDED_DOWNLOAD" -> tr(R.string.atlas_download_blocked_because_your_storage_qu_108f4f3b)
      "WEAK_PASSPHRASE" -> tr(R.string.atlas_passphrase_must_be_12_128_characters_2b5aee6b)
      "URL_NOT_ALLOWED" -> tr(R.string.atlas_that_url_is_not_allowed_by_the_server_5b3c9166)
      "URL_ALREADY_DOWNLOADED" -> tr(R.string.atlas_this_url_has_already_been_downloaded_to_c3623258)
      "URL_DOWNLOAD_IN_PROGRESS" -> tr(R.string.atlas_a_download_for_this_url_is_already_in_pr_8c7bf1aa)
      "DOWNLOAD_FAILED" -> e.message.takeIf { it.isNotBlank() } ?: tr(R.string.atlas_the_server_could_not_download_that_url_f1e04cd6)
      "DOWNLOAD_CANCELLED" -> tr(R.string.atlas_download_cancelled_c4aaa62e)
      "DOWNLOAD_NOT_ACTIVE" -> tr(R.string.atlas_that_download_request_is_no_longer_activ_e733058c)
      "DOWNLOAD_REQUEST_NOT_FOUND" -> tr(R.string.atlas_download_request_not_found_eeed6fb5)
      "UNSUPPORTED_FILE_TYPE" -> tr(R.string.atlas_this_file_type_is_not_supported_by_the_s_0332cc6a)
      "INVALID_FILE_TYPE" -> tr(R.string.atlas_the_file_type_does_not_match_its_mime_ty_3bfc3135)
      "FILE_NOT_FOUND" -> tr(R.string.atlas_file_not_found_5d24783b)
      "FILE_DELETED" -> tr(R.string.atlas_this_file_has_been_deleted_d46ed75b)
      "FILE_NOT_ON_DISK" -> tr(R.string.atlas_file_data_is_missing_on_the_server_f4ce5fca)
      "THUMBNAIL_NOT_FOUND" -> tr(R.string.atlas_no_thumbnail_available_9bd8a7f5)
      "FOLDER_NOT_FOUND" -> tr(R.string.atlas_folder_not_found_08f351d2)
      "SHARE_NOT_FOUND" -> tr(R.string.atlas_share_link_not_found_64138e13)
      "SHARE_EXPIRED" -> tr(R.string.atlas_this_share_link_has_expired_aa6e9a46)
      "RESTORE_FILE_NOT_FOUND" -> tr(R.string.atlas_deleted_file_not_found_334947bf)
      "NO_SESSIONS" -> tr(R.string.atlas_no_active_sessions_9d53beb7)
      "VAULT_NOT_FOUND" -> tr(R.string.atlas_key_vault_not_found_536a5c4d)
      "VAULT_EXISTS" -> tr(R.string.atlas_a_key_vault_already_exists_for_this_acco_023ba141)
      "NO_FILE_KEYS" -> tr(R.string.atlas_no_synced_file_keys_yet_d1bee3cc)
      "FILE_KEY_NOT_FOUND" -> tr(R.string.atlas_vault_file_key_not_found_1c95ecef)
      "INVALID_SERVER" -> tr(R.string.atlas_invalid_server_url_9f674023)
      "INSECURE_SERVER" -> tr(R.string.atlas_use_https_for_remote_servers_http_is_onl_3ad7ee44)
      "NO_SERVER" -> tr(R.string.atlas_configure_a_server_url_first_b4f53e2e)
      "NETWORK_ERROR" -> e.message.ifBlank { tr(R.string.atlas_network_error_check_the_server_url_and_c_e7965f71) }
      "INVALID_REQUEST" -> e.message.ifBlank { tr(R.string.atlas_invalid_request_c2ba81a4) }
      else -> e.message.ifBlank { tr(R.string.atlas_request_failed_0_59025e2d, e.errorCode) }
    }
    is IllegalArgumentException -> e.message ?: tr(R.string.atlas_invalid_input_eb4b7e32)
    else -> e.message?.takeIf { it.isNotBlank() } ?: tr(R.string.atlas_unexpected_error_831b9168)
  }
}
