package to.bitkit.ui.screens.paymentrequests

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Opens the sheet for each new payable request once in this process, when nothing else is on screen. The app asks as it
 * comes to the foreground or is unlocked, and once as the wallet first opens after launch; a request that arrives
 * while it is in use only updates the count.
 */
@Singleton
class PaymentRequestPresenter @Inject constructor(
    private val requests: PaykitWalletRequests,
) {
    companion object {
        private const val TAG = "PaymentRequestPresenter"

        /**
         * The first request nothing has paid yet that wasn't shown before. A request that may already be paid waits in
         * the list, where the user opens it on purpose.
         */
        fun next(requests: List<PaykitIncomingRequest>, presented: Set<String>): PaykitIncomingRequest? =
            requests.firstOrNull { it.status == PaykitIncomingRequest.Status.PAYABLE && it.key !in presented }
    }

    private val presented = mutableSetOf<String>()

    // A check asked while one runs waits for it and reads again, so a change seen during the first is never lost.
    private val checkMutex = Mutex()
    private var generation = 0
    private var hasReadOpenWallet = false

    private val _payableCount = MutableStateFlow(0)

    /** How many incoming requests the user can pay now, as of the last check. */
    val payableCount: StateFlow<Int> = _payableCount.asStateFlow()

    val changes = requests.changes

    /** Reads the requests and, when [canPresent] still holds, presents the next one not shown before. */
    suspend fun presentNext(canPresent: suspend () -> Boolean, present: (PaykitIncomingRequest) -> Unit) =
        check(canPresent, present)

    /**
     * On a requests change: the first read in this process that finds the wallet open presents, since on a cold start
     * the foreground and unlock came before the wallet opened. Every later one, after a sign-out too, only updates
     * [payableCount].
     */
    suspend fun onChange(canPresent: suspend () -> Boolean, present: (PaykitIncomingRequest) -> Unit) =
        check(canPresent, present, onFirstOpenOnly = true)

    private suspend fun check(
        canPresent: suspend () -> Boolean,
        present: (PaykitIncomingRequest) -> Unit,
        onFirstOpenOnly: Boolean = false,
    ) {
        checkMutex.withLock {
            // A reset while this check waits ends it: what it read belongs to the wallet before the reset.
            val started = synchronized(presented) { generation }
            val incoming = runSuspendCatching { requests.incomingRequests() }.getOrElse {
                // The wallet opens after the node; the next change notification checks again.
                if (it !is PaykitWalletClosedError) Logger.warn("Failed to load payment requests", it, context = TAG)
                return
            }
            val request = synchronized(presented) {
                if (generation != started) return
                _payableCount.update { incoming.count { it.isPayable } }
                val isFirstOpen = !hasReadOpenWallet
                hasReadOpenWallet = true
                if (onFirstOpenOnly && !isFirstOpen) return
                next(incoming, presented)
            } ?: return
            if (!canPresent()) return
            val isCurrent = synchronized(presented) {
                (generation == started).also { if (it) presented += request.key }
            }
            if (isCurrent) present(request)
        }
    }

    fun reset() = synchronized(presented) {
        generation++
        presented.clear()
        _payableCount.update { 0 }
    }
}
