package to.bitkit.services.paykit

import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentStage
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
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
    /** The attempts of the calls that didn't end yet, by ID. */
    val underWay: Set<String> = emptySet(),
) {
    /** Whether Paykit makes a payment now. What news of that one can tell waits until its call ended. */
    val isPaying: Boolean get() = begun != ended

    /** The [results] that no call is still to tell of. */
    val lateResults: Map<String, PaykitMethodAttempt.State> get() = results - underWay

    /** What tells of the payments themselves. */
    val payments: PaykitPaymentNews get() = copy(returns = 0L)

    fun begun() = copy(begun = begun + 1)

    /** The payment method began the attempt [attemptId] for a call. */
    fun began(attemptId: String) = copy(underWay = underWay + attemptId)

    /**
     * [isDecided] says whether Paykit knows how the payment did, or made none. [attemptId] names the attempt if one
     * began.
     */
    fun ended(isDecided: Boolean, attemptId: String? = null) = copy(
        ended = ended + 1,
        undecided = if (isDecided) undecided else undecided + 1,
        underWay = underWay - setOfNotNull(attemptId),
    )

    /** The call that began last never reached Paykit. */
    fun notBegun() = copy(begun = begun - 1)
}

/** Whether Paykit doesn't know yet how the payment ended, or still has to tell the payee. */
internal val PaymentEntry.isOpen: Boolean
    get() = stage != PaymentStage.FINISHED && stage != PaymentStage.ABANDONED

/** Whether Paykit lacks the [result] the payment method knows, also of one paid after all that failed for Paykit. */
internal fun PaymentEntry.isBehind(result: PaykitMethodAttempt.State): Boolean =
    isOpen || result == PaykitMethodAttempt.State.PAID && !paidByMethod

/**
 * The payments Paykit couldn't tell of, also before. [wholeReads] are those of its feed the wallet had answered by
 * then, as what the next one brings can decide them.
 */
internal data class PaykitUncertainPayments(val attemptIds: Set<String>, val wholeReads: Long)

/**
 * Tells when Paykit is asked how its payments ended. It asks the payment method only when told to, and goes through
 * every payment the wallet keeps for that, which takes seconds. So that happens once for a wallet just opened and when
 * the user or the network comes back, at once when a payment may have ended without Paykit, once more after the next
 * read of the whole feed when it called one uncertain, and else only while one is open, after growing pauses.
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
     * Has Paykit ask by [resume], one call at a time, which names the payments it couldn't tell of, null when it
     * couldn't ask. It gets those named last, for when it can't look up the ones from before. [wallet] names the
     * wallet, also when it is closed and opened again, and [payments] reads what it keeps, null when that fails.
     * [wholeReads] has the number of the last read that got to the end of its feed with no message left waiting, once
     * what that brought is handled.
     */
    suspend fun run(
        wallet: Any,
        payments: suspend () -> List<PaymentEntry>?,
        wholeReads: StateFlow<Long>,
        resume: suspend (named: Set<String>) -> PaykitUncertainPayments?,
    ) {
        val seen = news.first { !it.isPaying }
        Watch(wallet, payments, wholeReads, resume, seen).run()
    }

    private inner class Watch(
        private val wallet: Any,
        private val payments: suspend () -> List<PaymentEntry>?,
        private val wholeReads: StateFlow<Long>,
        private val resume: suspend (named: Set<String>) -> PaykitUncertainPayments?,
        private var seen: PaykitPaymentNews,
    ) {
        // The payments still open, null while they aren't known, which counts as open.
        private var open: Set<String>? = emptySet()
        private val hasOpen: Boolean get() = open?.isEmpty() != true

        // The whole reads there were when Paykit couldn't tell of a payment, until it is asked after the next one: it
        // repeats no payment while a message of the payee waits to be read.
        private var uncertainSince: Long? = null

        // The open ones it couldn't tell of when it was asked last.
        private var uncertain: Set<String> = emptySet()

        suspend fun run() {
            var pause = FIRST_PAUSE
            if (!isSettled(seen)) ask(awaitsRead = true)
            while (true) {
                val next = withTimeoutOrNull(if (hasOpen) pause else Duration.INFINITE) { nextNews() }
                if (next == null) {
                    pause = (pause * 2).coerceAtMost(LONGEST_PAUSE)
                    ask(awaitsRead = false)
                } else if (isDue(next).also { seen = next.copy(results = next.lateResults) }) {
                    pause = FIRST_PAUSE
                    ask(awaitsRead = true)
                } else if (isReadSince(wholeReads.value)) {
                    ask(awaitsRead = false)
                }
            }
        }

        // What is known once there is news, or the read an uncertain payment waits for.
        private suspend fun nextNews(): PaykitPaymentNews = combine(news, wholeReads) { next, reads ->
            next.takeIf { if (it.isPaying) isOfAnother(it) else it != seen || isReadSince(reads) }
        }.filterNotNull().first()

        // While Paykit makes a payment, which can take long, only what tells how another one ended.
        private fun isOfAnother(next: PaykitPaymentNews): Boolean = next.undecided != seen.undecided ||
            next.lateResults.any { seen.results[it.key] != it.value }

        private fun isReadSince(reads: Long): Boolean = uncertainSince.let { it != null && reads > it }

        // Only with [awaitsRead], or for one that is new among them, the next whole read asks again. A payment can stay
        // uncertain for another reason, and that must not have Paykit go through all of them after every read.
        private suspend fun ask(awaitsRead: Boolean) {
            val readsBefore = wholeReads.value
            val named = resume(uncertain)
            val entries = if (named != null) payments() else null
            open = entries?.open()
            if (named == null) {
                // A question that failed after a read is made up for after the next one.
                uncertainSince = uncertainSince?.coerceAtLeast(readsBefore)
                return
            }
            val reads = named.wholeReads
            val before = uncertain
            // Each one named counts as open while the payments aren't known, so that it isn't new again after that.
            uncertain = if (entries == null) named.attemptIds else named.attemptIds intersect open.orEmpty()
            uncertainSince = when {
                uncertain.isEmpty() -> null
                awaitsRead || !before.containsAll(uncertain) -> reads
                else -> uncertainSince?.takeIf { it == reads }
            }
            if (entries == null) return
            val now = news.value
            // A payment that began meanwhile may be missing in what was read, and Paykit may lack a result that came
            // after it asked.
            if (hasOpen || now.begun != seen.begun || entries.any { it.isBehind(now.results) }) return
            settled = Settled(wallet, now.payments)
        }

        private suspend fun isDue(next: PaykitPaymentNews): Boolean {
            if (next.undecided != seen.undecided) return true
            if (next.returns != seen.returns && !isSettled(next)) return true
            if (next.payments == seen.payments) return false
            val results = next.lateResults.filter { seen.results[it.key] != it.value }
            val known = open.orEmpty()
            // Which ones are open can't be told then, so any of them may be.
            val entries = payments() ?: return true
            // The one Paykit makes is open too, and isn't asked for before its call ended.
            if (next.isPaying) return entries.any { it.isBehind(results) }
            // After a question that failed it stays unknown, or nothing would ask that again.
            if (open != null) open = entries.open()
            // A payment Paykit began without asking the payment method is open too, and refused until it is asked.
            return entries.any { it.isOpen && it.attemptId !in known || it.isBehind(results) }
        }

        private fun isSettled(news: PaykitPaymentNews) = settled == Settled(wallet, news.payments)
    }

    private fun List<PaymentEntry>.open(): Set<String> = filter { it.isOpen }.map { it.attemptId }.toSet()

    private fun PaymentEntry.isBehind(results: Map<String, PaykitMethodAttempt.State>): Boolean =
        results[attemptId]?.let { isBehind(it) } ?: false
}
