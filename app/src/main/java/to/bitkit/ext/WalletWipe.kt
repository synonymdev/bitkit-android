package to.bitkit.ext

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.utils.AppError
import kotlin.time.Duration.Companion.seconds

/** Bound waits for operations that can outlive cancellation in a native SDK. */
private val WIPE_DRAIN_TIMEOUT = 15.seconds

internal class WipeDrainTimeout : AppError("Timed out waiting for wallet operations to finish")

internal suspend fun awaitWipeDrain(wait: suspend () -> Unit) {
    withTimeoutOrNull(WIPE_DRAIN_TIMEOUT) { wait() } ?: throw WipeDrainTimeout()
}

/** Only acquisition is timed. Never interrupt the admitted local cleanup with this timeout. */
internal suspend fun <T> Mutex.withWipeLock(operation: suspend () -> T): T {
    var acquired = false
    try {
        awaitWipeDrain {
            lock()
            acquired = true
        }
        return operation()
    } finally {
        if (acquired) unlock()
    }
}
