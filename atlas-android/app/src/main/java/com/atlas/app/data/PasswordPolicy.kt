package com.atlas.app.data

import com.atlas.app.tr

import com.atlas.app.R

/**
 * Login-password validation matching the server and PocketBase limits
 * (8-72 bytes). This is the account password only; the vault passphrase is
 * separate and validated by VaultCrypto.
 */
object PasswordPolicy {
  const val MIN_LENGTH = 8
  const val MAX_LENGTH = 72
  private val MESSAGE_ID = R.string.atlas_new_password_must_be_8_72_characters_d7e35305

  fun validateChange(currentPassword: String, newPassword: String) {
    if (currentPassword.isEmpty()) {
      throw IllegalArgumentException(tr(R.string.atlas_enter_your_current_password_9149cfc2))
    }
    if (currentPassword.toByteArray(Charsets.UTF_8).size > MAX_LENGTH) {
      throw IllegalArgumentException(tr(R.string.atlas_current_password_is_too_long_851055c4))
    }
    val newLength = newPassword.toByteArray(Charsets.UTF_8).size
    if (newLength < MIN_LENGTH || newLength > MAX_LENGTH) {
      throw IllegalArgumentException(tr(MESSAGE_ID))
    }
    if (newPassword == currentPassword) {
      throw IllegalArgumentException(tr(R.string.atlas_new_password_must_be_different_from_your_defa2048))
    }
  }
}
