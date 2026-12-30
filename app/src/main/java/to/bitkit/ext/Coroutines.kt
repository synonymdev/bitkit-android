package to.bitkit.ext

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import to.bitkit.data.WalletSession
import to.bitkit.data.WalletSessionEnded
import to.bitkit.utils.Logger

/** Like [runCatching] for suspending work: a cancellation, also one from the wipe of the caller's wallet, goes on. */
suspend inline fun <T> runSuspendCatching(crossinline block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (c: CancellationException) {
        throw c
    } catch (e: WalletSessionEnded) {
        currentCoroutineContext().ensureActive()
        // Also where a cancellation can't reach, such as in a block that always runs to its end.
        WalletSession.requireCallerActive()
        Result.failure(e)
    } catch (e: Throwable) {
        Result.failure(e)
    }

fun Job.logCompletion(name: String = "") = invokeOnCompletion { err ->
    if (err != null) {
        Logger.verbose("Coroutine '$name' error: ${err.message}")
    } else {
        Logger.verbose("Coroutine '$name' completed successfully")
    }
}
