package to.bitkit.services

import android.content.Context
import to.bitkit.utils.Logger

/**
 * Gives bitkit-core's TLS stack (rustls platform verifier) the app context on Android.
 * Must run once before any Pubky call in bitkit-core.
 */
object RustlsInit {
    private const val TAG = "RustlsInit"
    private var initialized = false

    /** Implemented in bitkit-core as `Java_to_bitkit_services_RustlsInit_nativeInit`. */
    @JvmStatic
    private external fun nativeInit(context: Context): Boolean

    @Synchronized
    fun ensureInitialized(context: Context) {
        if (initialized) return
        // UniFFI loads the library lazily; the JNI call below needs it now.
        initialized = runCatching {
            System.loadLibrary("bitkitcore")
            nativeInit(context.applicationContext)
        }
            .onFailure { Logger.error("Failed to initialize the platform TLS verifier", it, context = TAG) }
            .getOrDefault(false)
        if (!initialized) Logger.error("Platform TLS verifier initialization returned false", context = TAG)
    }
}
