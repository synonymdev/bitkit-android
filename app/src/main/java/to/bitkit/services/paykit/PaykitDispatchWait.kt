package to.bitkit.services.paykit

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import to.bitkit.utils.Logger
import kotlin.time.Duration.Companion.seconds

private const val TAG = "PaykitDispatchWait"

/** How many seconds the user waits for their own Dispatch before the first stop. */
private const val PATIENCE_SECONDS = 5

/**
 * Has Paykit [stop] waiting for the user's own Dispatch on a payment or a change of an Allowance that the user made:
 * each second from the fifth on, until cancelled or [isShown] says that nobody waits any more. One stop can end another
 * call's wait, and the call's own answer says how it ended. Paykit drops a stop while the app itself [isPaying], so the
 * seconds count anew after that. A stop that fails ends the stops and never the call.
 */
internal suspend fun stopDispatchWaits(
    isShown: () -> Boolean = { true },
    isPaying: suspend () -> Boolean = { false },
    stop: () -> Unit,
) {
    var waited = 0
    while (true) {
        delay(1.seconds)
        if (!isShown()) return
        waited = if (isPaying()) 0 else waited + 1
        // The wait can have ended while that was asked, and one more stop would end another call's.
        currentCoroutineContext().ensureActive()
        if (!isShown()) return
        if (waited < PATIENCE_SECONDS) continue
        Logger.info("Stopping what waits for Dispatch after '$waited' seconds", context = TAG)
        runCatching(stop).onFailure {
            Logger.warn("Failed to stop waiting for Dispatch: '${PaykitWalletService.describe(it)}'", context = TAG)
            return
        }
    }
}
