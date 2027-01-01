package to.bitkit.data.backup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.utils.AppError
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How long a restore waits for a server other than VSS. The first read of VSS waits as long. */
internal val RESTORE_CALL_LIMIT = 60.seconds

/** The longest a read of VSS waits, after a restore that timed out. */
internal val RESTORE_READ_LIMIT_MAX = 240.seconds

/** Limits each read of [VssBackupClient] made inside it. Without it a read waits for as long as the server takes. */
internal class VssReadLimit(val limit: Duration) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VssReadLimit>
}

/** VSS did not answer in time. It never means that no backup is stored. */
class VssReadTimedOut(limit: Duration) : AppError("The backup server did not answer within $limit")

class RestoreCallTimedOut(limit: Duration) : AppError("A server did not answer the restore within $limit")

/**
 * Runs [call] and waits for it no longer than [limit]. A native call may not end when it is cancelled, so it runs in a
 * job of its own: after a time-out it is left to end alone, and what it brings is dropped.
 */
internal suspend fun <T> awaitAtMost(limit: Duration = RESTORE_CALL_LIMIT, call: suspend () -> T): T {
    val running = CoroutineScope(currentCoroutineContext().minusKey(Job)).async { runCatching { call() } }
    try {
        val result = withTimeoutOrNull(limit) { running.await() } ?: throw RestoreCallTimedOut(limit)
        return result.getOrThrow()
    } finally {
        running.cancel()
    }
}
