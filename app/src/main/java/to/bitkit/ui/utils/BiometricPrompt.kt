package to.bitkit.ui.utils

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import to.bitkit.R
import to.bitkit.utils.BiometricCrypto
import to.bitkit.utils.Logger

@Composable
fun BiometricPrompt(
    onSuccess: () -> Unit,
    onFailed: (() -> Unit)? = null,
    onError: (() -> Unit)? = null,
    onUnsupported: (() -> Unit)? = null,
    cancelButtonText: String = stringResource(R.string.security__use_pin),
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val isPreview = LocalInspectionMode.current
    if (isPreview) return // no UI to preview here, it's all system UI

    val title = run {
        val name = stringResource(R.string.security__bio)
        stringResource(R.string.security__bio_confirm).replace("{biometricsName}", name)
    }

    LaunchedEffect(Unit) {
        // authenticate() is dropped silently after onSaveInstanceState, e.g. when composed while stopped
        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        val prompt = verifyBiometric(
            activity = context,
            title = title,
            cancelButtonText = cancelButtonText,
            onAuthSucceeded = {
                Logger.debug("Biometric auth succeeded")
                if (isActive) onSuccess()
            },
            onAuthFailed = {
                Logger.debug("Biometric auth failed")
                if (isActive) onFailed?.invoke()
            },
            onAuthError = { errorCode, errorMessage ->
                Logger.debug("Biometric auth error: code = '$errorCode', message = '$errorMessage'")
                if (isActive) onError?.invoke()
            },
            onUnsupported = {
                Logger.debug("Biometric auth unsupported")
                if (isActive) onUnsupported?.invoke()
            },
        )
        try {
            awaitCancellation()
        } finally {
            prompt?.cancelAuthentication()
        }
    }
}

fun verifyBiometric(
    activity: Context,
    title: String,
    cancelButtonText: String,
    onAuthSucceeded: () -> Unit,
    onAuthFailed: (() -> Unit),
    onAuthError: ((errorCode: Int, errString: CharSequence) -> Unit),
    onUnsupported: () -> Unit,
): BiometricPrompt? {
    if (isBiometricAuthSupported(activity)) {
        return launchBiometricPrompt(
            activity = activity,
            title = title,
            cancelButtonText = cancelButtonText,
            onAuthSucceed = onAuthSucceeded,
            onAuthFailed = onAuthFailed,
            onAuthError = onAuthError,
        )
    } else {
        onUnsupported()
        return null
    }
}

fun isBiometricAuthSupported(context: Context): Boolean {
    val biometricManager = BiometricManager.from(context)
    return when (biometricManager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)) {
        BiometricManager.BIOMETRIC_SUCCESS -> true
        else -> false
    }
}

@Composable
fun rememberBiometricAuthSupported(context: Context = LocalContext.current): Boolean {
    return remember(context) { isBiometricAuthSupported(context) }
}

private fun launchBiometricPrompt(
    activity: Context,
    title: String,
    cancelButtonText: String,
    onAuthSucceed: () -> Unit,
    onAuthFailed: (() -> Unit),
    onAuthError: ((errorCode: Int, errString: CharSequence) -> Unit),
): BiometricPrompt {
    val biometricCrypto = BiometricCrypto()
    val executor = ContextCompat.getMainExecutor(activity)

    val promptInfo = BiometricPrompt.PromptInfo.Builder()
        .setTitle(title)
        .setDescription(null)
        .setConfirmationRequired(true)
        .setNegativeButtonText(cancelButtonText)
        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        .build()

    val biometricPrompt = BiometricPrompt(
        activity as FragmentActivity,
        executor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                super.onAuthenticationSucceeded(result)
                if (biometricCrypto.validateCipher(result.cryptoObject)) {
                    onAuthSucceed()
                } else {
                    onAuthFailed()
                }
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                onAuthError(errorCode, errString)
            }

            override fun onAuthenticationFailed() {
                onAuthFailed()
            }
        },
    )

    try {
        val cryptoObject = biometricCrypto.getCryptoObject()
        biometricPrompt.authenticate(promptInfo, cryptoObject)
    } catch (e: Exception) {
        Logger.error("Failed to create crypto object", e)
        onAuthError(-1, "Failed to initialize secure biometric prompt")
    }
    return biometricPrompt
}
