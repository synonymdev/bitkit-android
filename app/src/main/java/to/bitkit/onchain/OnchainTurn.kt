package to.bitkit.onchain

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.data.WalletChangeStillRunning
import kotlin.time.Duration

/**
 * Runs [block] to its end with this turn held. The turn is waited for no longer than [limit], without one for as long
 * as it takes. After the limit the place in the queue is given up and [WalletChangeStillRunning] is thrown, so [block]
 * cannot run behind the error. A caller that is cancelled while it waits with a limit ends there too.
 */
internal suspend fun <T> Mutex.withTurn(limit: Duration?, block: suspend () -> T): T {
    if (limit == null) return withContext(NonCancellable) { withLock { block() } }
    var hasTurn = false
    try {
        withTimeoutOrNull(limit) {
            lock()
            hasTurn = true
        }
        if (!hasTurn) throw WalletChangeStillRunning()
        return withContext(NonCancellable) { block() }
    } finally {
        if (hasTurn) unlock()
    }
}
