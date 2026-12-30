package to.bitkit.ui.shared.toast

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.models.Toast

private const val MAX_QUEUE_SIZE = 5

/**
 * Manages a queue of toasts to display sequentially.
 *
 * This ensures that toasts are shown one at a time without premature cancellation.
 * When a toast is displayed, it waits for its full visibility duration before
 * showing the next toast in the queue.
 *
 * Features:
 * - Thread-safe queue using StateFlow
 * - Sequential display (one toast at a time)
 * - Pause/resume timer on drag interactions
 * - Auto-advance to next toast on completion
 * - Max queue size with FIFO overflow handling
 * - Toasts that wait for the unlock stay queued while the app is locked, and the others go ahead of them
 */
class ToastQueueManager(private val scope: CoroutineScope) {
    // Public state exposed to UI
    private val _currentToast = MutableStateFlow<Toast?>(null)
    val currentToast: StateFlow<Toast?> = _currentToast.asStateFlow()

    // Internal queue state
    private val _queue = MutableStateFlow<List<Toast>>(emptyList())
    private var timerJob: Job? = null
    private var isPaused = false
    private var isLocked = false

    /**
     * Add toast to queue. If queue is full, drops the oldest that is interruptible. A shown or queued loading toast
     * returns after the new one, and a shown toast that is not interruptible stays until it hides. A queued toast is
     * replaced by a new one with the same key, as it would have been on screen. A toast that is not interruptible and
     * already shown or queued is not added again.
     */
    fun enqueue(toast: Toast) {
        if (!toast.interruptible && (toast == _currentToast.value || toast in _queue.value)) return
        val isCurrentInterruptible = _currentToast.value?.interruptible != false
        val interruptedLoading = _currentToast.value?.takeIf { it.isLoading && isCurrentInterruptible }
        _queue.update { current ->
            val (loading, others) = current.partition { it.isLoading }
            val waiting = others.filterNot { it.replaceKey != null && it.replaceKey == toast.replaceKey }
            val queue = waiting + toast + loading + listOfNotNull(interruptedLoading)
            var excess = queue.size - MAX_QUEUE_SIZE
            queue.filterNot { it.interruptible && excess-- > 0 }
        }
        if (isCurrentInterruptible) dismissCurrentToast()
    }

    /**
     * Dismiss current toast and advance to next in queue.
     */
    fun dismissCurrentToast() {
        cancelTimer()
        _currentToast.value = null
        isPaused = false
        // Check if there are more toasts waiting and show next one
        showNextToastIfAvailable()
    }

    /**
     * Hide the given toast, if shown or still queued, and leave any other toast in place.
     */
    fun dismiss(toast: Toast) {
        if (_currentToast.value === toast) return dismissCurrentToast()
        _queue.update { queue -> queue.filterNot { it === toast } }
    }

    /**
     * Hide the toasts with one of the given test tags, shown or still queued, and leave any other toast in place.
     */
    fun dismissTagged(vararg testTags: String) {
        // The queued ones first, so that none of them shows for a moment.
        _queue.update { queue -> queue.filterNot { it.testTag in testTags } }
        if (_currentToast.value?.testTag in testTags) dismissCurrentToast()
    }

    /**
     * Pause current toast timer (called on drag start).
     */
    fun pauseCurrentToast() {
        if (_currentToast.value?.autoHide == true) {
            isPaused = true
            cancelTimer()
        }
    }

    /**
     * Resume current toast timer with FULL duration (called on drag end).
     */
    fun resumeCurrentToast() {
        val toast = _currentToast.value
        if (isPaused && toast != null) {
            isPaused = false
            if (toast.autoHide) {
                startTimer(toast.visibilityTime)
            }
        }
    }

    /**
     * Follow whether the app is locked. A shown toast that waits for the unlock goes back to the front of the queue, as
     * nobody sees the rest of its time.
     */
    fun setLocked(isLocked: Boolean) {
        this.isLocked = isLocked
        val current = _currentToast.value
        if (isLocked && current?.waitsForUnlock == true) {
            _queue.update { listOf(current) + it }
            return dismissCurrentToast()
        }
        showNextToastIfAvailable()
    }

    /**
     * Clear all queued toasts and hide current toast.
     */
    fun clear() {
        cancelTimer()
        _queue.value = emptyList()
        _currentToast.value = null
        isPaused = false
    }

    private fun showNextToast() {
        val nextToast = _queue.value.firstOrNull { !isLocked || !it.waitsForUnlock } ?: return

        // Remove from queue
        _queue.update { it - nextToast }

        // Display toast
        _currentToast.value = nextToast
        isPaused = false

        // Start auto-hide timer if enabled
        if (nextToast.autoHide) {
            startTimer(nextToast.visibilityTime)
        }
    }

    private fun startTimer(duration: Long) {
        cancelTimer()
        timerJob = scope.launch {
            delay(duration)
            if (!isPaused) {
                _currentToast.value = null
                // Show next toast if available
                showNextToastIfAvailable()
            }
        }
    }

    private fun showNextToastIfAvailable() {
        if (_currentToast.value == null && _queue.value.isNotEmpty()) {
            showNextToast()
        }
    }

    private fun cancelTimer() {
        timerJob?.cancel()
        timerJob = null
    }
}
