package to.bitkit.services

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.Logger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps an identity's record findable: [publish] rebroadcasts it and returns false when the network holds none. One
 * publication runs at a time, in [scope], so it outlives a caller that stops waiting.
 */
internal class PubkyIdentityRepublisher(
    private val scope: CoroutineScope,
    private val publish: suspend (String) -> Boolean,
) {
    companion object {
        private const val TAG = "PubkyIdentityRepublisher"

        /** Minimum delay between successful identity republications. */
        private val INTERVAL = 30.minutes

        /** Minimum delay before retrying missing records or failed publication. */
        private val RETRY_INTERVAL = 1.minutes

        /** Maximum duration of an identity publication attempt. */
        private val TIMEOUT = 30.seconds

        /** Maximum time identity maintenance may delay its caller. */
        private val WAIT_TIMEOUT = 5.seconds
    }

    private val mutex = Mutex()

    @Volatile
    private var running: Job? = null
    private var publishedKey: String? = null
    private var nextAt = 0L
    private var lastAt = 0L

    suspend fun republishIfNeeded(publicKey: String, now: Long = nowMillis()) {
        currentCoroutineContext().ensureActive()
        val identity = PubkyPublicKeyFormat.normalizedStored(publicKey) ?: return
        val publication = scope.launch { publishOnce(identity, now) }
        withTimeoutOrNull(WAIT_TIMEOUT) {
            publication.join()
            running?.join()
            true
        } ?: Logger.debug("Continuing while Pubky identity publication is pending", context = TAG)
    }

    private suspend fun publishOnce(identity: String, now: Long) {
        if (!mutex.tryLock()) return
        running = currentCoroutineContext().job
        try {
            if (identity == publishedKey && now in lastAt..<nextAt) return
            publishedKey = identity
            lastAt = now
            nextAt = now + RETRY_INTERVAL.inWholeMilliseconds
            withTimeoutOrNull(TIMEOUT) {
                runSuspendCatching { publish(identity) }
                    .onSuccess {
                        if (it) nextAt = now + INTERVAL.inWholeMilliseconds
                        Logger.debug("Republished Pubky identity with record found: '$it'", context = TAG)
                    }
                    .onFailure { Logger.warn("Failed to republish Pubky identity", it, context = TAG) }
            } ?: Logger.warn("Timed out republishing Pubky identity", context = TAG)
        } finally {
            mutex.unlock()
        }
    }
}
