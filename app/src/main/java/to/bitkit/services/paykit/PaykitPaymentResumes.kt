package to.bitkit.services.paykit

import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentStage
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** What happened around the payments since the app started, as far as it can make Paykit ask how one ended. */
data class PaykitPaymentNews(
    /** How often the user came back to the app, or the app got back online. */
    val returns: Long = 0L,
    /** How many payments Paykit was told to make, and how many of those calls ended. */
    val begun: Long = 0L,
    val ended: Long = 0L,
    /** Those that ended without Paykit knowing how the payment did. */
    val undecided: Long = 0L,
    /** How the payment method's attempts turned out, by ID. */
    val results: Map<String, PaykitMethodAttempt.State> = emptyMap(),
) {
    /** Whether Paykit makes a payment now. It takes no other call meanwhile. */
    val isPaying: Boolean get() = begun != ended

    /** What tells of the payments themselves. */
    val payments: PaykitPaymentNews get() = copy(returns = 0L)

    fun begun() = copy(begun = begun + 1)

    /** [isDecided] says whether Paykit knows how the payment did, or made none. */
    fun ended(isDecided: Boolean) = copy(ended = ended + 1, undecided = if (isDecided) undecided else undecided + 1)

    /** The call that began last never reached Paykit. */
    fun notBegun() = copy(begun = begun - 1)
}

/** Whether Paykit doesn't know yet how the payment ended, or still has to tell the payee. */
internal val PaymentEntry.isOpen: Boolean
    get() = stage != PaymentStage.FINISHED && stage != PaymentStage.ABANDONED

/**
 * Tells when Paykit is asked how its payments ended. It asks the payment method only when told to, and goes through
 * every payment the wallet keeps for that, which takes seconds. So that happens once for a wallet just opened and when
 * the user or the network comes back, at once when a payment may have ended without Paykit, and else only while one is
 * open, after growing pauses.
 */
internal class PaykitPaymentResumes(private val news: StateFlow<PaykitPaymentNews>) {
    companion object {
        private val FIRST_PAUSE = 1.minutes
        private val LONGEST_PAUSE = 5.minutes
    }

    private data class Settled(val wallet: Any, val payments: PaykitPaymentNews)

    // The wallet whose payments had all ended when Paykit was last asked, and what was known of them then.
    @Volatile
    private var settled: Settled? = null

    /** The next return asks again, as when another phone may have paid with the wallet. */
    fun forget() {
        settled = null
    }

    /**
     * Has Paykit ask by [resume], one call at a time, which tells whether it could. [wallet] names the wallet, also
     * when it is closed and opened again, and [payments] reads what it keeps, null when that fails.
     */
    suspend fun run(wallet: Any, payments: suspend () -> List<PaymentEntry>?, resume: suspend () -> Boolean) {
        val seen = news.first { !it.isPaying }
        Watch(wallet, payments, resume, seen).run()
    }

    private inner class Watch(
        private val wallet: Any,
        private val payments: suspend () -> List<PaymentEntry>?,
        private val resume: suspend () -> Boolean,
        private var seen: PaykitPaymentNews,
    ) {
        // The payments still open, null while they aren't known, which counts as open.
        private var open: Set<String>? = emptySet()
        private val hasOpen: Boolean get() = open?.isEmpty() != true

        suspend fun run() {
            var pause = FIRST_PAUSE
            if (!isSettled(seen)) ask()
            while (true) {
                val next = withTimeoutOrNull(if (hasOpen) pause else Duration.INFINITE) {
                    news.first { it != seen && !it.isPaying }
                }
                if (next == null) {
                    pause = (pause * 2).coerceAtMost(LONGEST_PAUSE)
                    ask()
                } else if (isDue(next).also { seen = next }) {
                    pause = FIRST_PAUSE
                    ask()
                }
            }
        }

        private suspend fun ask() {
            val entries = if (resume()) payments() else null
            open = entries?.open()
            val now = news.value
            // A payment that began meanwhile may be missing in what was read, and Paykit may lack a result that came
            // after it asked.
            if (hasOpen || now.begun != seen.begun || entries.orEmpty().any { it.isBehind(now.results) }) return
            settled = Settled(wallet, now.payments)
        }

        private suspend fun isDue(next: PaykitPaymentNews): Boolean {
            if (next.undecided != seen.undecided) return true
            if (next.returns != seen.returns && !isSettled(next)) return true
            if (next.payments == seen.payments) return false
            val results = next.results.filter { seen.results[it.key] != it.value }
            val known = open.orEmpty()
            val entries = payments()
            // After a question that failed it stays unknown, or nothing would ask that again.
            if (open != null) open = entries?.open()
            // A payment Paykit began without asking the payment method is open too, and refused until it is asked.
            return entries.orEmpty().any { it.isOpen && it.attemptId !in known || it.isBehind(results) }
        }

        private fun isSettled(news: PaykitPaymentNews) = settled == Settled(wallet, news.payments)
    }

    private fun List<PaymentEntry>.open(): Set<String> = filter { it.isOpen }.map { it.attemptId }.toSet()

    // Whether the payment method knows a result that Paykit doesn't: also of one paid after all that failed there.
    private fun PaymentEntry.isBehind(results: Map<String, PaykitMethodAttempt.State>): Boolean {
        val result = results[attemptId] ?: return false
        return isOpen || result == PaykitMethodAttempt.State.PAID && !paidByMethod
    }
}
