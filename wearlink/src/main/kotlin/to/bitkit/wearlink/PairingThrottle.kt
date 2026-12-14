package to.bitkit.wearlink

import kotlin.time.Duration.Companion.minutes

/** [attempts] seed transfers were started and not finished; none starts before [lockedUntilMs]. */
data class ThrottleState(val attempts: Int = 0, val lockedUntilMs: Long = 0)

interface ThrottleStore {
    suspend fun load(): ThrottleState

    suspend fun save(state: ThrottleState)
}

/**
 * Limits how often a seed transfer can be tried. The confirmation code is all that tells the watch from a relay, and
 * a relay's code matches by chance once in a million tries, so each try is counted when it starts, before the phone
 * reveals its key, and only a finished transfer clears the count. After [MAX_ATTEMPTS] unfinished tries nothing
 * starts for [LOCK].
 */
class PairingThrottle(
    private val store: ThrottleStore,
    private val nowMs: () -> Long,
) {
    companion object {
        const val MAX_ATTEMPTS = 3
        val LOCK = 10.minutes
    }

    /** Counts one more try, or fails with [LinkError.Throttled]. The count is stored before this returns. */
    suspend fun begin() {
        val now = nowMs()
        val state = store.load()
        if (now < state.lockedUntilMs) throw LinkError.Throttled(state.lockedUntilMs)
        val attempts = (if (state.lockedUntilMs > 0) 0 else state.attempts) + 1
        val lockedUntilMs = if (attempts >= MAX_ATTEMPTS) now + LOCK.inWholeMilliseconds else 0
        store.save(ThrottleState(attempts, lockedUntilMs))
    }

    /** Forgets the count, after a transfer that finished. */
    suspend fun reset() = store.save(ThrottleState())
}
