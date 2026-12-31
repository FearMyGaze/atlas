package com.atlas.app

import com.atlas.app.R

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

object BiometricAuth {
  fun isAvailable(activity: FragmentActivity): Boolean {
    val manager = BiometricManager.from(activity)
    return manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
      BiometricManager.BIOMETRIC_SUCCESS
  }

  fun authenticate(
    activity: FragmentActivity,
    title: String,
    subtitle: String,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
  ) {
    if (activity.isFinishing || activity.isDestroyed || activity.supportFragmentManager.isStateSaved) {
      onError(tr(R.string.atlas_unable_to_start_biometric_authentication_e38f048e))
      return
    }
    val executor = ContextCompat.getMainExecutor(activity)
    val prompt = BiometricPrompt(
      activity,
      executor,
      object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
          onSuccess()
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
          if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
            errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
            errorCode == BiometricPrompt.ERROR_CANCELED
          ) {
            onError(tr(R.string.atlas_authentication_cancelled_644f2461))
          } else {
            onError(errString.toString().ifBlank { tr(R.string.atlas_biometric_authentication_failed_b49d798f) })
          }
        }

        override fun onAuthenticationFailed() {
          // A single bad scan; the system prompt remains open for another try.
        }
      },
    )
    val info = BiometricPrompt.PromptInfo.Builder()
      .setTitle(title)
      .setSubtitle(subtitle)
      .setNegativeButtonText(tr(R.string.atlas_cancel_77dfd213))
      .build()
    try {
      prompt.authenticate(info)
    } catch (e: Exception) {
      onError(e.message?.takeIf { it.isNotBlank() } ?: tr(R.string.atlas_unable_to_start_biometric_authentication_ceb1b300))
    }
  }
}
