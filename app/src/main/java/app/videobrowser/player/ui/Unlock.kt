package app.videobrowser.player.ui

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import app.videobrowser.player.data.Prefs
import app.videobrowser.player.data.Privacy

/** Opening the private area: fingerprint (or face, where the phone offers it), with the PIN as the fallback. */
object Unlock {
    private const val KINDS = BiometricManager.Authenticators.BIOMETRIC_WEAK

    /** Does this phone have a fingerprint (or face) set up? */
    fun fingerprintReady(context: Context): Boolean =
        BiometricManager.from(context).canAuthenticate(KINDS) == BiometricManager.BIOMETRIC_SUCCESS

    fun fingerprintOn(context: Context) = Prefs.fingerprint && Privacy.hasPin() && fingerprintReady(context)

    /** Asks for the fingerprint (if turned on), else the PIN; then unlocks and runs [onOpen]. */
    fun open(activity: FragmentActivity, onOpen: () -> Unit) {
        if (!fingerprintOn(activity)) { PinDialogs.askPin(activity, onOpen); return }
        fingerprint(activity, "Private area", onOk = { Privacy.unlock(); onOpen() }, onPin = { PinDialogs.askPin(activity, onOpen) })
    }

    /** Shows the system fingerprint prompt. [onPin] runs if the user taps "Use PIN". */
    fun fingerprint(activity: FragmentActivity, title: String, onOk: () -> Unit, onPin: () -> Unit = {}) {
        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onOk()
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON) onPin()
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
            .setSubtitle("Use your fingerprint or face")
            .setNegativeButtonText("Use PIN")
            .setAllowedAuthenticators(KINDS)
            .setConfirmationRequired(false)
            .build()
}
