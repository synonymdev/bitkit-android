package to.bitkit.services.paykit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Runs [block], a call Paykit makes into the app, in [scope], one of the app's own.
 *
 * Paykit gives a slow call up by cancelling it on a thread that is still running its native code. A native call made
 * by [block] would then be freed on that thread too, calls back there at once, and Android aborts the app when JNA
 * detaches the thread. So a cancel ends only the wait here, and one of [scope]'s threads cancels the call itself.
 *
 * Every suspending callback handed to Paykit goes through this.
 */
suspend fun <T> runPaykitCall(scope: CoroutineScope, block: suspend () -> T): T {
    val caller = currentCoroutineContext()
    val call = scope.async {
        // Given up while it waited for a thread: a late write could replace something newer.
        caller.ensureActive()
        block()
    }
    return try {
        call.await()
    } catch (error: CancellationException) {
        scope.launch { call.cancel(error) }
        throw error
    }
}
