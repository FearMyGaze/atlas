package com.atlas.app.data

import org.junit.Assert.assertThrows
import org.junit.Test

class PasswordPolicyTest {
  @Test
  fun acceptsValidPasswordChange() {
    PasswordPolicy.validateChange("oldpass123", "newpass123")
    PasswordPolicy.validateChange("oldpass123", "12345678")
    PasswordPolicy.validateChange("oldpass123", "a".repeat(72))
  }

  @Test
  fun rejectsBlankCurrentPassword() {
    assertThrows(IllegalArgumentException::class.java) {
      PasswordPolicy.validateChange("", "newpass123")
    }
  }

  @Test
  fun rejectsNewPasswordOutsidePocketBaseLimits() {
    assertThrows(IllegalArgumentException::class.java) {
      PasswordPolicy.validateChange("oldpass123", "short")
    }
    assertThrows(IllegalArgumentException::class.java) {
      PasswordPolicy.validateChange("oldpass123", "a".repeat(73))
    }
    assertThrows(IllegalArgumentException::class.java) {
      PasswordPolicy.validateChange("oldpass123", "a".repeat(7))
    }
    assertThrows(IllegalArgumentException::class.java) {
      PasswordPolicy.validateChange("oldpass123", "é".repeat(40))
    }
  }

  @Test
  fun rejectsUnchangedPassword() {
    assertThrows(IllegalArgumentException::class.java) {
      PasswordPolicy.validateChange("samepass1", "samepass1")
    }
  }
}
