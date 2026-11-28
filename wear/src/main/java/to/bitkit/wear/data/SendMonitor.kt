package to.bitkit.wear.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether a send is under way anywhere in the process. A send outlives the screen that started it, so what must not
 * interrupt one, such as a payment link or a tapped tag, asks here and not the screen.
 */
@Singleton
class SendMonitor @Inject constructor() {
    private var sends = 0
    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)

    /** Whether the running send waits for the sync with Spark that comes before it goes out. */
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private var settling = 0
    private val _isSettling = MutableStateFlow(false)

    /**
     * Whether a payment sent from this watch is still settling and within the time the connection is held for it:
     * while it is, the app leaving the screen does not disconnect Spark.
     */
    val isSettling: StateFlow<Boolean> = _isSettling.asStateFlow()

    /** Counts a send that starts now; [end] takes it out again. */
    @Synchronized
    fun begin() {
        sends++
        _isSending.value = true
    }

    @Synchronized
    fun end() {
        sends = (sends - 1).coerceAtLeast(0)
        _isSending.value = sends > 0
    }

    /** Says whether the running send is still syncing with Spark before anything goes out: the wait on the network. */
    fun setSyncing(isSyncing: Boolean) {
        _isSyncing.value = isSyncing
    }

    /** Counts a payment Spark took from this watch that has not settled; [releaseSettling] takes it out again. */
    @Synchronized
    fun holdSettling() {
        settling++
        _isSettling.value = true
    }

    @Synchronized
    fun releaseSettling() {
        settling = (settling - 1).coerceAtLeast(0)
        _isSettling.value = settling > 0
    }
}
