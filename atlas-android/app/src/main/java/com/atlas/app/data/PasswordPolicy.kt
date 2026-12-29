package com.atlas.app.data

/**
 * Login-password validation matching the server and PocketBase limits
 * (8-72 bytes). This is the account password only; the vault passphrase is
 * separate and validated by VaultCrypto.
 */
object PasswordPolicy {
  const val MIN_LENGTH = 8
  const val MAX_LENGTH = 72
  private const val MESSAGE = "New password must be 8-72 characters"

  fun validateChange(currentPassword: String, newPassword: String) {
    if (currentPassword.isEmpty()) {
      throw IllegalArgumentException("Enter your current password")
    }
    if (currentPassword.toByteArray(Charsets.UTF_8).size > MAX_LENGTH) {
      throw IllegalArgumentException("Current password is too long")
    }
    val newLength = newPassword.toByteArray(Charsets.UTF_8).size
    if (newLength < MIN_LENGTH || newLength > MAX_LENGTH) {
      throw IllegalArgumentException(MESSAGE)
    }
    if (newPassword == currentPassword) {
      throw IllegalArgumentException("New password must be different from your current password")
    }
  }
}
