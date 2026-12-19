package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PaymentOptions
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletException
import com.synonym.paykit.billingPeriodAt
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import to.bitkit.ext.toHex

/** A request a contact sent this identity, as Paykit holds it: one-time, or recurring with [recurrence]. */
data class PaykitIncomingRequest(
    val id: RequestId,
    val payee: String,
    val amount: Amount,
    /** The payee's note, carried as the request's payment reference. */
    val note: String,
    val expiresAtMs: Long?,
    val status: Status,
    /** Paid only by hand, never automatically. */
    val manualOnly: Boolean,
    /** A recurring request's periods; null for a one-time request. */
    val recurrence: Recurrence? = null,
    /** The Billing Period a payment now pays, for a recurring request with a current unpaid period. */
    val period: BillingPeriod? = null,
    /** The user accepted the recurring request; each period is still paid by hand. */
    val isSubscribed: Boolean = false,
    /** A recurring request's Billing Periods already paid. */
    val paidPeriods: List<BillingPeriod> = emptyList(),
    /** The Billing Period a running subscription renews at, read when the request was. */
    val nextPeriod: BillingPeriod? = null,
) {
    enum class Status {
        /** Nothing paid it yet: the user can pay it. */
        PAYABLE,
        BEING_PAID,
        HANDLED_ELSEWHERE,

        /** A payment may already have gone out; paying again needs the user's yes. */
        MAY_BE_PAID,
        PAID,
        DECLINED,
        CANCELLED,
        EXPIRED,
        HELD,
        BLOCKED,
        UNAVAILABLE,
    }

    companion object {
        private val ENDED = setOf(Status.CANCELLED, Status.EXPIRED, Status.DECLINED)

        fun from(request: OneTimeRequest, payee: String) = PaykitIncomingRequest(
            id = request.id,
            payee = payee,
            amount = request.amount,
            note = PaykitPaymentReference.note(request.paymentReference),
            expiresAtMs = request.proposalExpiresAtMs?.toLong(),
            status = status(request.status, isReceipted = request.receipt != null),
            manualOnly = request.manualOnly,
        )

        /**
         * A recurring request, payable for the Billing Period containing [nowMs] while that period isn't paid. Before
         * the first period starts, it is that period. Subscribing schedules nothing: the user pays each period.
         */
        fun from(request: RecurringRequest, payee: String, nowMs: Long): PaykitIncomingRequest {
            val atMs = maxOf(nowMs.coerceAtLeast(0).toULong(), request.recurrence.startsAt)
            val current = runCatching { billingPeriodAt(request.recurrence, atMs) }.getOrNull()
            val isCurrentPaid = current != null && request.periods.any { it.billingPeriod == current && it.paid }
            val period = current.takeUnless { isCurrentPaid }
            val paidPeriods = request.periods.filter { it.paid }.map { it.billingPeriod }
            val isSubscribed = isSubscribed(request)
            val status = status(request.status, hasPayablePeriod = period != null, isCurrentPaid = isCurrentPaid)
            val isRunning = isSubscribed && status !in ENDED
            return PaykitIncomingRequest(
                id = request.id,
                payee = payee,
                amount = request.amount,
                note = request.label ?: PaykitPaymentReference.note(request.paymentReference),
                // A proposal's expiry ends with its acceptance: a renewal period has none.
                expiresAtMs = request.proposalExpiresAtMs?.toLong()?.takeUnless { isSubscribed },
                status = status,
                manualOnly = request.manualOnly,
                recurrence = request.recurrence,
                period = period,
                isSubscribed = isSubscribed,
                paidPeriods = paidPeriods,
                nextPeriod = if (isRunning) PaykitBillingPeriods.next(request.recurrence, paidPeriods, nowMs) else null,
            )
        }

        /**
         * Paykit pays a period only once the subscription is accepted, so a period being paid or paid shows acceptance;
         * a held, blocked or divergent request counts as accepted when it has a period record.
         */
        fun isSubscribed(request: RecurringRequest): Boolean = when (request.status) {
            RecurringRequestStatus.SUBSCRIBED, RecurringRequestStatus.BEING_PAID_HERE,
            RecurringRequestStatus.BEING_HANDLED_BY_OTHER_WALLET, RecurringRequestStatus.MAY_BE_PAID,
            RecurringRequestStatus.PAID,
            -> true

            RecurringRequestStatus.HELD, RecurringRequestStatus.BLOCKED, RecurringRequestStatus.DIVERGENT ->
                request.periods.isNotEmpty()

            RecurringRequestStatus.OPEN, RecurringRequestStatus.ENDED, RecurringRequestStatus.REJECTED,
            RecurringRequestStatus.CANCELLED, RecurringRequestStatus.EXPIRED, RecurringRequestStatus.UNRECORDED,
            RecurringRequestStatus.OTHER,
            -> false
        }

        /**
         * Only a current, unpaid period is payable: without one, a doubtful attempt counts as that period's payment.
         */
        @Suppress("CyclomaticComplexMethod")
        fun status(status: RecurringRequestStatus, hasPayablePeriod: Boolean, isCurrentPaid: Boolean): Status {
            val withoutPeriod = if (isCurrentPaid) Status.PAID else Status.EXPIRED
            return when (status) {
                RecurringRequestStatus.OPEN, RecurringRequestStatus.SUBSCRIBED ->
                    if (hasPayablePeriod) Status.PAYABLE else withoutPeriod

                RecurringRequestStatus.BEING_PAID_HERE -> Status.BEING_PAID
                RecurringRequestStatus.BEING_HANDLED_BY_OTHER_WALLET -> Status.HANDLED_ELSEWHERE
                RecurringRequestStatus.MAY_BE_PAID -> if (hasPayablePeriod) Status.MAY_BE_PAID else withoutPeriod
                RecurringRequestStatus.PAID -> Status.PAID
                RecurringRequestStatus.ENDED, RecurringRequestStatus.CANCELLED -> Status.CANCELLED
                RecurringRequestStatus.REJECTED -> Status.DECLINED
                RecurringRequestStatus.EXPIRED -> Status.EXPIRED
                RecurringRequestStatus.HELD, RecurringRequestStatus.DIVERGENT -> Status.HELD
                RecurringRequestStatus.BLOCKED -> Status.BLOCKED
                RecurringRequestStatus.UNRECORDED, RecurringRequestStatus.OTHER -> Status.UNAVAILABLE
            }
        }

        @Suppress("CyclomaticComplexMethod")
        fun status(status: OneTimeRequestStatus, isReceipted: Boolean): Status = when {
            isReceipted -> Status.PAID
            else -> when (status) {
                OneTimeRequestStatus.OPEN -> Status.PAYABLE
                OneTimeRequestStatus.BEING_PAID_HERE -> Status.BEING_PAID
                OneTimeRequestStatus.BEING_HANDLED_BY_OTHER_WALLET -> Status.HANDLED_ELSEWHERE
                OneTimeRequestStatus.MAY_BE_PAID -> Status.MAY_BE_PAID
                OneTimeRequestStatus.PAID -> Status.PAID
                OneTimeRequestStatus.REJECTED -> Status.DECLINED
                OneTimeRequestStatus.CANCELLED -> Status.CANCELLED
                OneTimeRequestStatus.EXPIRED -> Status.EXPIRED
                OneTimeRequestStatus.HELD, OneTimeRequestStatus.DIVERGENT -> Status.HELD
                OneTimeRequestStatus.BLOCKED -> Status.BLOCKED
                // Shown while its record is still owed, with no payment action, as Paykit's host guide says.
                OneTimeRequestStatus.UNRECORDED, OneTimeRequestStatus.OTHER -> Status.UNAVAILABLE
            }
        }
    }

    /** The amount in whole sats, null for another asset or a fraction of a sat. */
    val sats: ULong? get() = PaykitBitcoin.sats(amount)

    /** The amount in USDT atomic units, null for another asset. */
    val usdtUnits: ULong? get() = PaykitUsdtProfile.units(amount)

    val isUsdt: Boolean get() = amount.asset == PaykitUsdtProfile.ASSET

    val isPayable: Boolean get() = status == Status.PAYABLE || status == Status.MAY_BE_PAID

    /** Whether the user can pay or dismiss it: Paykit asks before it pays a held or blocked one. */
    val canAct: Boolean get() = isPayable || status == Status.HELD || status == Status.BLOCKED
    val isRecurring: Boolean get() = recurrence != null

    /** A subscription the user pays that still runs: accepted, and neither ended nor refused. */
    val isRunning: Boolean
        get() = isSubscribed && status !in ENDED

    /** The request's identity, as both payee and request hash name it. */
    val key: String get() = id.key
}

/** The request's identity, as both payee and request hash name it. */
val RequestId.key: String get() = "${payee.toHex()}:${requestHash.toHex()}"

/** What paying a request came to. */
sealed interface PaykitPayResult {
    /** Paykit decided the payment: show the outcome. */
    data class Outcome(val outcome: PaymentOutcome) : PaykitPayResult

    /** Paying needs the user's yes first: ask, and on a yes pay again with the refusal confirmed. */
    data class NeedsConfirmation(val confirmation: PaykitPaymentConfirmation) : PaykitPayResult

    /** The payment may have gone out and its outcome is not known yet: it shows as pending, never as not sent. */
    data object Pending : PaykitPayResult

    /** Paykit refused: nothing was paid. */
    data class Refused(val code: String) : PaykitPayResult
}

/** A question Paykit asks before it pays. */
class PaykitPaymentConfirmation private constructor(val reason: Reason, val refusal: PaymentRefusal) {
    sealed interface Reason {
        /**
         * An earlier attempt may have paid it. [otherAppFailed] counts attempts another wallet of the identity reported
         * failed, [pendingAtMethod] attempts this wallet's method still reports pending. [unverifiedHistory] is set
         * when the wallet can't verify its earlier history, as after a restore.
         */
        data class MayBePaid(
            val otherAppFailed: Int,
            val pendingAtMethod: Int,
            val unknown: Int,
            val unverifiedHistory: Boolean = false,
        ) : Reason
        data object Blocked : Reason
        data object HeldAfterRestore : Reason
        data object Transfer : Reason
        data object PricedByRate : Reason
    }

    companion object {
        /** The question for a refusal the user can confirm, null for one they can't. */
        fun from(refusal: PaymentRefusal): PaykitPaymentConfirmation? {
            val asked = if (refusal.kind() is RefusalKind.AttemptFailed) refusal.attemptedFailure() else refusal
            asked ?: return null
            val reason = when (val kind = asked.kind()) {
                is RefusalKind.MayBePaid -> kind.doubt?.let {
                    Reason.MayBePaid(
                        otherAppFailed = it.otherAppFailed.size,
                        pendingAtMethod = it.pendingAtMethod.size,
                        unknown = it.unknown.size + it.orphaned.size + it.restored.size,
                        unverifiedHistory = it.unverifiedHistory,
                    )
                }

                is RefusalKind.Blocked -> Reason.Blocked
                is RefusalKind.HeldAfterRestore -> Reason.HeldAfterRestore
                is RefusalKind.Transfer -> Reason.Transfer
                is RefusalKind.PricedByRate -> Reason.PricedByRate
                else -> null
            } ?: return null
            return PaykitPaymentConfirmation(reason, asked)
        }
    }
}

/** A public endpoint a payee's app publishes, as the payer reads it. */
class PaykitPublicEndpoint(val appId: ByteArray, val identifier: String, val payload: String) {
    override fun equals(other: Any?): Boolean = other is PaykitPublicEndpoint &&
        appId.contentEquals(other.appId) && identifier == other.identifier && payload == other.payload

    override fun hashCode(): Int = (appId.contentHashCode() * 31 + identifier.hashCode()) * 31 + payload.hashCode()

    /** The endpoint's identity as a list key: the same endpoint from two of the payee's apps are two endpoints. */
    val key: String get() = "${appId.toHex()}:$identifier:$payload"
}

/**
 * The wallet calls for paying without a request (pubky/paykit-rs#956). `NativeWallet` takes them on in the Paykit
 * release that has them; until then nothing provides them.
 */
interface PaykitContactPayWallet {
    suspend fun payWithoutRequest(payee: ByteArray, amount: Amount, options: PaymentOptions): PaymentResult
    suspend fun payeePublicEndpoints(
        payee: ByteArray,
        unconfirmedIdentityConfirmed: Boolean,
    ): List<PaykitPublicEndpoint>
}

/** A request this identity sent: the host's own order, kept before Paykit sends it. */
@Serializable
data class PaykitSentRequest(
    val id: String,
    val payer: String,
    val sats: ULong,
    val note: String,
    val createdAtMs: Long,
    val expiresAtMs: Long? = null,
    val invoice: String? = null,
    val address: String? = null,
    val requestHash: String? = null,
    val record: String? = null,
    val status: Status = Status.SENDING,
    /** A USDT request's amount in atomic units; [sats] is then 0. */
    val usdtUnits: ULong? = null,
    /** A subscription's frequency; null for a one-time request. */
    val frequency: SubscriptionFrequency? = null,
) {
    @Serializable
    enum class Status { SENDING, REQUESTED, ACCEPTED, DECLINED, CANCELLED, PROOF_RECEIVED, PAID, FAILED }
}

/** The user's choice for the next payment, read by the method while Paykit pays. One payment runs at a time. */
class PaykitPaymentPlans {
    private val mutex = Mutex()

    @Volatile
    var current: PaykitPaymentPlan? = null
        private set

    /** Stages [plan] while [body] pays; a second payment waits for the first, so neither reads the other's plan. */
    suspend fun <T> during(plan: PaykitPaymentPlan, body: suspend () -> T): T = mutex.withLock {
        current = plan
        try {
            body()
        } finally {
            current = null
        }
    }
}

/**
 * The note travels as Paykit's payment reference, which must be 1 to 256 characters. A request with no note carries a
 * short generated reference instead, which reads back as no note.
 */
object PaykitPaymentReference {
    private const val GENERATED_PREFIX = "bitkit-"
    private const val GENERATED_LENGTH = 8
    private val generated = Regex("${GENERATED_PREFIX}[0-9a-f]{$GENERATED_LENGTH}")

    fun of(note: String, orderId: String): String =
        note.ifEmpty { GENERATED_PREFIX + orderId.filter { it.isLetterOrDigit() }.take(GENERATED_LENGTH).lowercase() }

    fun note(reference: String): String = if (generated.matches(reference)) "" else reference
}

/** Retries a record edit Paykit refuses with `record_read_owed` after a `receive` (host guide, wallet errors). */
object PaykitRecordReadOwed {
    const val ATTEMPTS = 3
    private const val CODE = "record_read_owed"

    suspend fun <T> retrying(receive: suspend () -> Unit, call: suspend () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return call()
            } catch (error: WalletException) {
                if (attempt >= ATTEMPTS || !isRecordReadOwed(error)) throw error
                attempt++
                receive()
            }
        }
    }

    fun isRecordReadOwed(error: Throwable): Boolean = when (error) {
        is WalletException.RetryLater -> error.failure.code() == CODE
        is WalletException.NeedsUser -> error.failure.code() == CODE
        is WalletException.NotSent -> error.failure.code() == CODE
        else -> false
    }
}

/**
 * How sure an outcome is that money moved, so a weaker one Paykit reports again for an attempt (a restored backup
 * brings old outcomes back) changes nothing, and a stronger one (paid after failed or pending) does. Ranks are saved
 * by name and compared in declaration order.
 */
@Serializable
enum class PaykitOutcomeRank {
    OPEN,

    /** The payment may already have paid, or paid with its record still awaiting confirmation (spec 7.2, 8.3). */
    NEEDS_CHECK,
    FAILED,
    PAID,
    ;

    companion object {
        fun of(outcome: PaymentOutcome): PaykitOutcomeRank = when (outcome) {
            is PaymentOutcome.Paid, is PaymentOutcome.PaidUnreported, is PaymentOutcome.PaidOutcomeUnwritten,
            is PaymentOutcome.RecordHeld,
            -> PAID

            is PaymentOutcome.Uncertain, is PaymentOutcome.RecordDivergent -> NEEDS_CHECK
            is PaymentOutcome.Failed -> FAILED
            is PaymentOutcome.Pending, is PaymentOutcome.Resolved, is PaymentOutcome.Other -> OPEN
        }

        fun attemptId(outcome: PaymentOutcome): String = when (outcome) {
            is PaymentOutcome.Paid -> outcome.attemptId
            is PaymentOutcome.PaidUnreported -> outcome.attemptId
            is PaymentOutcome.PaidOutcomeUnwritten -> outcome.attemptId
            is PaymentOutcome.RecordHeld -> outcome.attemptId
            is PaymentOutcome.RecordDivergent -> outcome.attemptId
            is PaymentOutcome.Failed -> outcome.attemptId
            is PaymentOutcome.Pending -> outcome.attemptId
            is PaymentOutcome.Uncertain -> outcome.attemptId
            is PaymentOutcome.Resolved -> outcome.attemptId
            is PaymentOutcome.Other -> outcome.attemptId
        }
    }
}

/**
 * Acts on each payment outcome once and acknowledges it after: an outcome the host already acted on at the same or a
 * stronger rank is only acknowledged, a stronger one is acted on again and acknowledged again (Paykit spec 7.2).
 */
class PaykitPaymentOutcomes(
    private val ledger: PaykitJsonFile<Map<String, PaykitOutcomeRank>>,
    /** Makes the outcome's effect durable (activity, request state) before it is acknowledged. */
    private val apply: suspend (PaymentOutcome) -> Unit,
    private val acknowledge: suspend (PaymentOutcome) -> Unit,
    /** The ledger took a new rank: the only change an outcome makes to back up. */
    private val onRanked: () -> Unit = {},
) {
    suspend fun handle(outcomes: List<PaymentOutcome>) {
        val ranks = ledger.load().toMutableMap()
        for (outcome in outcomes) {
            val attemptId = PaykitOutcomeRank.attemptId(outcome)
            val rank = PaykitOutcomeRank.of(outcome)
            val seen = ranks[attemptId]
            if (seen != null && seen >= rank) {
                acknowledge(outcome)
                continue
            }
            apply(outcome)
            ranks[attemptId] = maxOf(rank, seen ?: PaykitOutcomeRank.OPEN)
            ledger.save(ranks)
            onRanked()
            acknowledge(outcome)
        }
    }
}
