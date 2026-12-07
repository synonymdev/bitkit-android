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
}
