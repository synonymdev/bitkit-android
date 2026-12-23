package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.DeliveryEvent
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PubkyPublicKeyFormat
import kotlin.time.Duration.Companion.hours

/** The most code points that show of what a payee wrote, as many as a note has. */
private const val PAYEE_LINE_LENGTH = 256

/** A one-time request a contact sent this identity, as Paykit holds it. */
data class PaykitIncomingRequest(
    val id: RequestId,
    val payee: String,
    val amount: Amount,
    /** What the payee wrote it is for, empty when it says nothing. */
    val note: String,
    /** When the payee made it, by its own clock. */
    val createdAtMs: Long,
    /** By when it must be paid; null when it doesn't say. */
    val expiresAtMs: Long?,
    val status: Status,
    /** Paid only by hand, never automatically. */
    val manualOnly: Boolean,
    /**
     * What a restore left open about the request. The user is told where they pay it, and Paykit gets it back when they
     * do.
     */
    val held: PaymentRefusal? = null,
    /** From a shop, which asks through an app of its own that sells under a label; a contact's Bitkit has none. */
    val isMerchantRequest: Boolean = false,
    /** The balance this wallet paid it from, which can be spending also for an address; null while it didn't. */
    val paidWith: PaykitMethodAttempt.Rail? = null,
    /** What the payee said when it canceled the request: its own words, which are any text and tell no payment. */
    val stopReason: String? = null,
) {
    enum class Status {
        /** Nothing paid it yet: the user can pay it. */
        PAYABLE,
        BEING_PAID,
        HANDLED_ELSEWHERE,

        /** A payment may already have gone out, so it is never paid again. */
        MAY_BE_PAID,
        PAID,
        DECLINED,
        CANCELLED,
        EXPIRED,

        /** The payee may have canceled it since the backup this wallet was restored from. */
        HELD,
        UNAVAILABLE,
    }

    companion object {
        fun key(id: RequestId): String = "${id.payee.toHex()}:${id.requestHash.toHex()}"

        /**
         * The request as it is at [nowMs]: Paykit itself calls it expired only once it hears of a later time. One
         * [isBeingPaid] is shown so, whatever its expiry, while Paykit still reads it open.
         */
        fun from(
            request: OneTimeRequest,
            payee: String,
            nowMs: Long,
            isBeingPaid: Boolean = false,
        ): PaykitIncomingRequest {
            val listed = from(request, payee)
            return when {
                !listed.isPayable -> listed
                isBeingPaid -> listed.copy(status = Status.BEING_PAID)
                listed.expiresAtMs?.let { it <= nowMs } == true -> listed.copy(status = Status.EXPIRED)
                else -> listed
            }
        }

        private fun from(request: OneTimeRequest, payee: String) = PaykitIncomingRequest(
            id = request.id,
            payee = payee,
            amount = request.amount,
            note = request.note,
            createdAtMs = request.createdAtMs.toLong(),
            expiresAtMs = request.payableUntilMs,
            status = status(request.status, isReceipted = request.receipt != null),
            manualOnly = request.manualOnly,
            held = request.held,
            isMerchantRequest = request.label != null,
            stopReason = PaykitStopReason.of(request.stopReason),
        )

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
                OneTimeRequestStatus.HELD -> Status.HELD
                // Shown with no payment action, as Paykit's host guide says of one whose record is still owed.
                OneTimeRequestStatus.DIVERGENT, OneTimeRequestStatus.BLOCKED, OneTimeRequestStatus.UNRECORDED,
                OneTimeRequestStatus.OTHER,
                -> Status.UNAVAILABLE
            }
        }
    }

    /** The amount in whole sats, null for another asset or a fraction of a sat. */
    val sats: ULong? get() = PaykitBitcoin.sats(amount)

    /** The amount in USDT atomic units, null for another asset. */
    val usdtUnits: ULong? get() = PaykitUsdtProfile.units(amount)

    val isUsdt: Boolean get() = amount.asset == PaykitUsdtProfile.ASSET

    /** Whether it can't be paid any more, or not by this wallet. */
    val isOver: Boolean
        get() = when (status) {
            Status.PAYABLE, Status.HELD, Status.BEING_PAID, Status.MAY_BE_PAID -> false
            Status.HANDLED_ELSEWHERE, Status.PAID, Status.DECLINED, Status.CANCELLED, Status.EXPIRED,
            Status.UNAVAILABLE,
            -> true
        }

    /** Whether the user can pay or dismiss it. */
    val isPayable: Boolean get() = status == Status.PAYABLE || status == Status.HELD

    /** The request's identity, as both payee and request hash name it. */
    val key: String get() = key(id)
}

/** By when it can be paid: the end of its proposal or its payment deadline, whichever comes first. */
val OneTimeRequest.payableUntilMs: Long?
    get() = listOfNotNull(proposalExpiresAtMs, paymentDeadlineMs).minOrNull()?.toLong()

/** What the payee wrote the request is for, empty when it says nothing. */
val OneTimeRequest.note: String get() = payeeNote(metadataJson, label, paymentReference)

/**
 * The note of a request: the one in its metadata, or else the one a contact's Bitkit carries as the payment reference.
 * The reference of a shop, which sells under a [label], is an ID that says nothing to the user, so it never shows.
 */
fun payeeNote(metadataJson: ByteArray?, label: String?, paymentReference: String): String {
    val metadata = runCatching { metadataJson?.let { Json.parseToJsonElement(it.decodeToString()) } }.getOrNull()
    val note = (metadata as? JsonObject)?.get("note") as? JsonPrimitive
    return note?.takeIf { it.isString }?.content?.payeeLine()
        ?: if (label != null) "" else PaykitPaymentReference.note(paymentReference)
}

/** What a payee wrote, on one line without control characters; null when it says nothing. */
private fun String.payeeLine(): String? {
    val end = offsetByCodePoints(0, minOf(codePointCount(0, length), PAYEE_LINE_LENGTH))
    return take(end).map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().ifEmpty { null }
}

/** What the payment method answers while Paykit only shows where a payment would go. */
data class PaykitPreview(
    /** False until the user entered the amount: then no endpoint is left out for the amount it takes. */
    val judgesAmount: Boolean = true,
    /** Whether it is of a request that agreed rates, by which Paykit works out what another asset's endpoint gets. */
    val hasRates: Boolean = false,
)

/** What paying a request came to. */
sealed interface PaykitPayResult {
    /** Paykit decided the payment: show the outcome. */
    data class Outcome(val outcome: PaymentOutcome) : PaykitPayResult

    /** An earlier payment may already have gone out, so Paykit refused this one. */
    data object MayBePaid : PaykitPayResult

    /** The payment may have gone out and its outcome is not known yet: it shows as pending, never as not sent. */
    data object Pending : PaykitPayResult

    /** Paykit refused: nothing was paid. */
    data class Refused(val code: String) : PaykitPayResult
}

/** What paying came to, with the attempt that paid: Paykit's own answer doesn't always name it. */
data class PaykitPayment(val result: PaykitPayResult, val attempt: PaykitMethodAttempt?)

/** Why the other side ended a request, in its own words. */
object PaykitStopReason {
    fun of(text: String?): String? = text?.payeeLine()
}

/** Where one read of the feed ended. */
enum class PaykitFeedReadEnd {
    /** At the end of the feed, with every record listed and everything this wallet kept sent. */
    COMPLETE,

    /** The next read goes on. */
    MORE,

    /** Something still waits, so what the wallet's records lack may yet come. */
    INCOMPLETE,
    ;

    companion object {
        fun of(report: WalletReceiveReport): PaykitFeedReadEnd {
            val keepsBatches = report.events.any {
                (it.data as? WalletEventData.Delivery)?.event is DeliveryEvent.KeptBatchesWaiting
            }
            return when {
                // Entries a refused certificate holds back aren't in the records either.
                report.stopped || report.certificateRefused != null -> INCOMPLETE
                report.more -> MORE
                report.recordsUnlisted != null || keepsBatches -> INCOMPLETE
                else -> COMPLETE
            }
        }
    }
}

/** A request this identity sent: the host's own order, kept before Paykit sends it. */
@Serializable
data class PaykitSentRequest(
    val id: String,
    val payer: String,
    /** The sats asked for, at the request's own rate when its amount is in dollars; 0 when it accepts no bitcoin. */
    val sats: ULong,
    val note: String,
    val createdAtMs: Long,
    val expiresAtMs: Long? = null,
    val invoice: String? = null,
    val address: String? = null,
    val requestHash: String? = null,
    val record: String? = null,
    val status: Status = Status.SENDING,
    /** The cents a request in dollars asks for, null for one in bitcoin. */
    val usdCents: ULong? = null,
    /** The message that carries the request, whose delivery moves it on from [Status.SENDING]. */
    val msgId: String? = null,
    /** Where its bitcoin payment arrived, null while none is known. */
    val paidWith: PaykitMethodAttempt.Rail? = null,
    /** When all of a bitcoin payment had arrived: its block's time, or when it settled over Lightning. */
    val paidAtMs: Long? = null,
    /** The USDT units asked for at the request's own rate, null when it accepts no USDT. */
    val usdtUnits: ULong? = null,
    /** The payer's attempt that the payment proof names, null while there is no proof. */
    val attemptId: String? = null,
    /**
     * The USDT transfer that Paykit credited to the request with [receiptMsgId]; until then the one its payment proof
     * names, also one that doesn't pay it.
     */
    val usdtReceived: PaykitUsdtReceived? = null,
    /** What the payer said when it rejected or canceled the request: its own words, as any text. */
    val stopReason: String? = null,
    /** The message that carries its receipt, once [PaykitReceipts] keeps it. */
    val receiptMsgId: String? = null,
) {
    companion object {
        /** How long after a dollar request expired a payment begun in time may still arrive at its fixed rate. */
        private val DOLLAR_PAYMENT_GRACE = 24.hours

        /**
         * What a request that a connected service sent for this identity, such as a shop's, asks for and where, as this
         * wallet keeps its own: [sats] is 0 when it takes no bitcoin. Null for one without its own endpoints.
         */
        fun ofService(record: PayeeRequest): PaykitSentRequest? {
            val requestHash = record.requestHash?.toHex() ?: return null
            val payer = PubkyPublicKeyFormat.fromBytes(record.payer) ?: return null
            val endpoints = (record.destination as? RequestDestination.Endpoints)?.endpoints ?: return null
            return PaykitSentRequest(
                id = requestHash,
                payer = payer,
                sats = serviceSats(record) ?: 0uL,
                note = "",
                createdAtMs = record.createdAtMs?.toLong() ?: 0,
                invoice = endpoints.firstOrNull { it.identifier == PaykitBitcoin.LIGHTNING_BOLT11 }?.payload,
                address = endpoints.firstOrNull { PaykitBitcoin.isOnchain(it.identifier) }?.payload,
                requestHash = requestHash,
            )
        }

        // Its bitcoin price, or its price at its own fixed rate, rounded up as the payer's wallet does.
        private fun serviceSats(record: PayeeRequest): ULong? {
            val amount = record.amount ?: return null
            if (amount.asset == PaykitBitcoin.ASSET) return PaykitBitcoin.satsRoundedUp(amount)
            val rate = (record.conversion as? RequestConversion.Fixed)?.rates
                ?.firstOrNull { it.asset == PaykitBitcoin.ASSET } ?: return null
            val asset = PaykitAsset.entries.firstOrNull { it.code == amount.asset } ?: return null
            return runCatching { PaykitAmount.parse(asset, amount.value).quotedTo(PaykitAsset.BTC, rate.value).atomic }
                .getOrNull()
        }
    }

    @Serializable
    enum class Status { SENDING, REQUESTED, ACCEPTED, DECLINED, CANCELLED, PROOF_RECEIVED, PAID, FAILED }

    /** What a USDT transfer for a request is to it: only a [VERIFIED] one pays it. */
    enum class UsdtResult { BEFORE_REQUEST, UNDERPAID, AFTER_EXPIRY, VERIFIED }

    /** Whether the payer neither accepted, declined nor paid it, so it can still expire. */
    val isUnanswered: Boolean get() = status == Status.SENDING || status == Status.REQUESTED

    /** Whether its send ended, or the app was closed, before anything said that the request went out. */
    val isSendUnclear: Boolean get() = requestHash == null && status != Status.FAILED

    /** The request as it went out, which [record] shows. */
    fun linkedTo(record: PayeeRequest) = copy(
        requestHash = record.requestHash?.toHex(),
        record = record.record.toHex(),
        status = if (status == Status.SENDING) Status.REQUESTED else status,
    )

    /** The request that never went out; one paid all the same, at an address it alone names, stays paid. */
    fun neverSent() = copy(status = if (status == Status.SENDING) Status.FAILED else status)

    /** The amount as it was asked for. */
    val amount: PaykitAmount
        get() = usdCents?.let { PaykitAmount(PaykitAsset.USD, it) } ?: PaykitAmount(PaykitAsset.BTC, sats)

    /**
     * By when a payment must have arrived. A request in bitcoin has no such time: Paykit credits no payment after it,
     * and an on-chain one is dated by its block.
     */
    val paymentDeadlineMs: Long?
        get() = expiresAtMs?.takeIf { usdCents != null }?.let { it + DOLLAR_PAYMENT_GRACE.inWholeMilliseconds }

    fun isPastDeadline(paidAtMs: Long): Boolean = paymentDeadlineMs?.let { paidAtMs > it } == true

    /** Whether Paykit credited [usdtReceived] to it: it is paid, its receipt is kept, and no bitcoin paid it. */
    val isPaidInUsdt: Boolean
        get() = status == Status.PAID && receiptMsgId != null && paidWith == null && usdtReceived != null

    /**
     * What [usdtReceived] is to this request, null when none arrived. One that Paykit didn't credit may have paid
     * another request, so until this one is paid it only tells why it can't pay it, or null when nothing speaks
     * against it.
     */
    val usdtResult: UsdtResult?
        get() {
            val received = usdtReceived ?: return null
            if (status == Status.PAID) return UsdtResult.VERIFIED.takeIf { isPaidInUsdt }
            val tolerance = PaykitWalletPaymentMethod.declaration.paymentTimeToleranceMs.toLong()
            return when {
                received.receivedAtMs < createdAtMs - tolerance -> UsdtResult.BEFORE_REQUEST
                usdtUnits != null && received.units < usdtUnits -> UsdtResult.UNDERPAID
                isPastDeadline(received.receivedAtMs) -> UsdtResult.AFTER_EXPIRY
                else -> null
            }
        }
}

/** The user's choice for the next payment, read by the method while Paykit pays. One payment runs at a time. */
class PaykitPaymentPlans {
    private val mutex = Mutex()

    @Volatile
    var current: PaykitPaymentPlan? = null
        private set

    /** The attempt that pays [current], null before the payment method began one. */
    @Volatile
    var attemptId: String? = null
        private set

    fun began(attemptId: String) {
        this.attemptId = attemptId
    }

    /** Set while Paykit only asks where a payment would go: no plan is staged then, and nothing is paid. */
    @Volatile
    var preview: PaykitPreview? = null
        private set

    /** Runs [body], which previews a payment as [preview] says, while no other payment or preview runs. */
    suspend fun <T> previewing(preview: PaykitPreview, body: suspend () -> T): T = mutex.withLock {
        withContext(NonCancellable) {
            this@PaykitPaymentPlans.preview = preview
            try {
                body()
            } finally {
                this@PaykitPaymentPlans.preview = null
            }
        }
    }

    /**
     * Stages [plan] while [body] pays; a second payment waits for the first, so neither reads the other's plan. A
     * caller that ends meanwhile, as when its sheet closes, ends neither: Paykit pays on, and asks the method later.
     */
    suspend fun <T> during(plan: PaykitPaymentPlan, body: suspend () -> T): T = mutex.withLock {
        withContext(NonCancellable) {
            attemptId = null
            current = plan
            try {
                body()
            } finally {
                current = null
                attemptId = null
            }
        }
    }
}

/**
 * The note travels as Paykit's payment reference, which must be 1 to 256 characters. A request with no note carries a
 * short generated reference instead, which reads back as no note. A typed note that looks like one gets a space at its
 * end, so it still reads back as the note.
 */
object PaykitPaymentReference {
    private const val GENERATED_PREFIX = "bitkit-"
    private const val GENERATED_LENGTH = 8
    private val generated = Regex("${GENERATED_PREFIX}[0-9a-f]{$GENERATED_LENGTH}")

    fun of(note: String, orderId: String): String = when {
        note.isEmpty() -> GENERATED_PREFIX + orderId.filter { it.isLetterOrDigit() }.take(GENERATED_LENGTH).lowercase()
        generated.matches(note) -> "$note "
        else -> note
    }

    fun note(reference: String): String = if (generated.matches(reference)) "" else reference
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
            is PaymentOutcome.Paid, is PaymentOutcome.PaidUnreported, is PaymentOutcome.RecordHeld -> PAID

            // An unwritten outcome is reported again once a later resume wrote it.
            is PaymentOutcome.Uncertain, is PaymentOutcome.RecordDivergent, is PaymentOutcome.PaidOutcomeUnwritten,
            -> NEEDS_CHECK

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
            acknowledge(outcome)
        }
    }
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
