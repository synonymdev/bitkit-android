package to.bitkit.services.paykit

import com.synonym.paykit.ReceiptDetails
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import to.bitkit.ext.toHex
import javax.inject.Inject
import javax.inject.Singleton

/** A credit `confirmPayment` refused until the user accepts the double-credit risk its refusal names (spec 8.1). */
data class PaykitCreditQuestion(val record: String, val risk: Risk) {
    enum class Risk {
        /** `maybe_credited`: another occurrence may already hold an unseen credit. */
        MAYBE_CREDITED,

        /** `settlement_bucket_full`: the settlement mark can't be written, so a second credit stays possible. */
        UNMARKED_CREDIT;

        companion object {
            fun from(code: String): Risk? = when (code) {
                "maybe_credited" -> MAYBE_CREDITED
                "settlement_bucket_full" -> UNMARKED_CREDIT
                else -> null
            }
        }
    }
}

/**
 * The credits waiting for the user's yes, and the risks already accepted per record: one credit can need both, and a
 * later call keeps every flag confirmed for its record. Each record is asked once per launch.
 */
@Singleton
class PaykitCreditQuestions @Inject constructor() {
    private val lock = Any()
    private val accepted = mutableMapOf<String, Set<PaykitCreditQuestion.Risk>>()
    private val dismissed = mutableSetOf<String>()

    /** Moved on by each [reset]: a credit begun before it asks nothing after it. */
    @Volatile
    var generation = 0L
        private set

    // The credits asked about after the one shown, in order: each shows once the one before is answered.
    private val waiting = ArrayDeque<PaykitCreditQuestion>()
    private val _question = MutableStateFlow<PaykitCreditQuestion?>(null)

    /** The credit asked about now, or null. */
    val question: StateFlow<PaykitCreditQuestion?> = _question.asStateFlow()

    /** The details a credit of [record] passes, with every risk the user accepted for it. */
    fun details(record: ByteArray): ReceiptDetails? = synchronized(lock) {
        val risks = accepted[record.toHex()] ?: return null
        ReceiptDetails(
            unmarkedCreditConfirmed = PaykitCreditQuestion.Risk.UNMARKED_CREDIT in risks,
            maybeCreditedConfirmed = PaykitCreditQuestion.Risk.MAYBE_CREDITED in risks,
        )
    }

    /**
     * Asks about [record] after the questions before it, unless the user put it off; a no leaves the credit open. A
     * credit begun in [askedIn], before a reset, or one that ran before the user accepted this risk, asks nothing.
     */
    fun ask(record: ByteArray, risk: PaykitCreditQuestion.Risk, askedIn: Long = generation) = synchronized(lock) {
        val asked = PaykitCreditQuestion(record.toHex(), risk)
        if (askedIn != generation || risk in accepted[asked.record].orEmpty()) return@synchronized
        if (asked.record in dismissed || asked == _question.value || asked in waiting) return@synchronized
        if (_question.value == null) _question.update { asked } else waiting.addLast(asked)
    }

    /** The user accepted the risk: returns the record to credit again. */
    fun accept(): String? = synchronized(lock) {
        val asked = _question.value ?: return null
        accepted[asked.record] = accepted[asked.record].orEmpty() + asked.risk
        showNext()
        asked.record
    }

    fun dismiss() = synchronized(lock) {
        val asked = _question.value ?: return@synchronized
        dismissed += asked.record
        waiting.removeAll { it.record == asked.record }
        showNext()
    }

    private fun showNext() = _question.update { waiting.removeFirstOrNull() }

    /** The identity's questions and answers go with it. */
    fun reset() = synchronized(lock) {
        generation++
        accepted.clear()
        dismissed.clear()
        waiting.clear()
        _question.update { null }
    }
}
