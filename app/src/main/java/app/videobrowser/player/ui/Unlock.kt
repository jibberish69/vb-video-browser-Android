package app.videobrowser.player.ui

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy

/**
 * Opening the private area: your face first (or a fingerprint; on phones with both, Android's one
 * prompt takes either), and the PIN only if that fails or you ask for it.
 */
object Unlock {
    private const val KINDS = BiometricManager.Authenticators.BIOMETRIC_WEAK

    /** Does this phone have a fingerprint (or face) set up? */
    fun fingerprintReady(context: Context): Boolean =
        BiometricManager.from(context).canAuthenticate(KINDS) == BiometricManager.BIOMETRIC_SUCCESS

    fun fingerprintOn(context: Context) = Prefs.fingerprint && Privacy.hasPin() && fingerprintReady(context)

    /** Asks for your face (or fingerprint) if it's on, else the PIN; then unlocks and runs [onOpen]. */
    fun open(activity: FragmentActivity, onOpen: () -> Unit) {
        if (!fingerprintOn(activity)) { PinDialogs.askPin(activity, onOpen); return }
        fingerprint(activity, "🔒 Private area", onOk = { Privacy.unlock(); app.videobrowser.player.data.PinAttempts.succeeded(); onOpen() }, onPin = { PinDialogs.askPin(activity, onOpen) })
    }

    /**
     * Whether a prompt error means the face (or fingerprint) didn't work, so the PIN should come
     * next by itself: anything but backing out of the prompt.
     */
    fun pinAfter(errorCode: Int): Boolean = errorCode != BiometricPrompt.ERROR_USER_CANCELED && errorCode != BiometricPrompt.ERROR_CANCELED

    /**
     * Shows the system face (or fingerprint) prompt. [onPin] runs when "Use PIN" is tapped, and
     * when it fails: not recognised too often, locked out, timed out, or not available now.
     */
    fun fingerprint(activity: FragmentActivity, title: String, onOk: () -> Unit, onPin: () -> Unit = {}) {
        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onOk()
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (activity.isFinishing || activity.isDestroyed) return
                if (pinAfter(errorCode)) onPin()
            }
        })
        prompt.authenticate(promptInfo(title))
    }

    /**
     * The system prompt: fingerprint or face. A recognised face opens it at once, without a
     * Confirm tap (Android otherwise asks for one after face unlock).
     */
    fun promptInfo(title: String): BiometricPrompt.PromptInfo =
        BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle("Look at your phone to unlock with your face (a fingerprint works too)")
            .setNegativeButtonText("Use PIN")
            .setAllowedAuthenticators(KINDS)
            .setConfirmationRequired(false)
            .build()
}
