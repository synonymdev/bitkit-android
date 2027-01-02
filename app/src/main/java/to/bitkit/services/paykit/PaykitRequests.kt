package to.bitkit.services.paykit

import androidx.annotation.VisibleForTesting
import com.synonym.paykit.AccountEvent
import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.DeliveryEvent
import com.synonym.paykit.InboxEvent
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitBillingPeriod
import to.bitkit.models.PaykitRequestPrice
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.safe
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** The most code points that show of what a payee wrote, as many as a note has. */
private const val PAYEE_LINE_LENGTH = 256

/** A request a contact sent this identity, as Paykit holds it: one-time, or recurring with [recurrence]. */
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
    /** This wallet paid it under an Allowance, without asking. */
    val isAutoPaid: Boolean = false,
    /** An Allowance pays it by itself, now or once it can, so it never opens on its own. */
    val awaitsAutomaticPayment: Boolean = false,
    /** The user declined it, which Paykit kept to send it later: it is open again if that is refused for good. */
    val isEndKept: Boolean = false,
    /** It expired only by this phone's clock, which can be ahead: Paykit still has it open. */
    val isExpiredHere: Boolean = false,
    /** A recurring request's periods; null for a one-time request. */
    val recurrence: Recurrence? = null,
    /** The Billing Period a payment now pays: a proposal's first, or the due one a [duePayments] entry is for. */
    val period: BillingPeriod? = null,
    /** How long after its start each period can be paid; null when the request doesn't say. */
    val periodDeadlineS: ULong? = null,
    /** The user accepted the recurring request; each period is still paid by hand. */
    val isSubscribed: Boolean = false,
    /** A recurring request's Billing Periods already paid. */
    val paidPeriods: List<BillingPeriod> = emptyList(),
    /** How this wallet paid each of [paidPeriods], where it knows. */
    val periodsPaidWith: Map<BillingPeriod, PaykitMethodAttempt.Rail> = emptyMap(),
    /** When the user subscribed, also after the subscription ended; null for one never accepted. */
    val acceptedAtMs: Long? = null,
    /**
     * The user canceled the subscription and Paykit's server hasn't recorded that yet: Paykit names who canceled only
     * then, and until then another wallet of the user can still pay it.
     */
    val isCancelUnrecorded: Boolean = false,
    /** The periods that started since the user subscribed and are neither paid nor dismissed, oldest first. */
    val duePeriods: List<BillingPeriod> = emptyList(),
    /** The due periods an attempt may already have paid, never offered again. */
    val unclearPeriods: Set<BillingPeriod> = emptySet(),
    /** Those of [unclearPeriods] this wallet is paying now. */
    val attemptedPeriods: Set<BillingPeriod> = emptySet(),
    /** Those of [attemptedPeriods] that Paykit still lists as open, or that are among [periodsBeforeLoss]. */
    val openAttemptedPeriods: Set<BillingPeriod> = emptySet(),
    /** Those of [unclearPeriods] in doubt only since the server lost the account, which the user can pay. */
    val periodsBeforeLoss: Set<BillingPeriod> = emptySet(),
    /** How the payee presents a subscription. */
    val metadata: PaykitSubscriptionMetadata = PaykitSubscriptionMetadata(),
    /** The ways to pay a request the payee accepts; empty when it takes any unless [hasExplicitAcceptedEndpoints]. */
    val acceptedEndpointIdentifiers: List<String> = emptyList(),
    /** Whether the request explicitly constrained [acceptedEndpointIdentifiers] (including an empty list). */
    val hasExplicitAcceptedEndpoints: Boolean = false,
    /** How a subscription's amount is paid in another asset; null when the payee gives no rate for one. */
    val conversion: RequestConversion? = null,
    /**
     * Paykit can't open it right now, or another phone goes on with the wallet: it is as last read, and only shown
     * until that changes.
     */
    val isUnread: Boolean = false,
    /** The last list wasn't complete or lacked it: a record still to come may say that it was paid or ended. */
    val mayBeBehind: Boolean = false,
    /** The endpoints all periods of a subscription are paid to; null when the payee names none for all. */
    val sharedEndpoints: List<String>? = null,
    /** Paykit pays nothing of it, as its record contradicts itself. A subscription's counts once the user accepted. */
    val isContradictory: Boolean = false,
    /**
     * What a request being paid was until then, which it is again when Paykit was never told to pay it. Declined once
     * the user dismissed it meanwhile.
     */
    val statusBeforePayment: Status? = null,
    /** Its payment reference as Paykit has it, which [note] doesn't always say; null where that isn't known. */
    val paymentReference: String? = null,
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

        /**
         * The payee may have canceled it since the backup this wallet was restored from, or it may have been paid or
         * canceled before the server lost the account. The user can pay it, and the review says so.
         */
        HELD,
        UNAVAILABLE,
    }

    companion object {
        private val ENDED = setOf(Status.CANCELLED, Status.EXPIRED, Status.DECLINED)

        fun key(id: RequestId): String = "${id.payee.toHex()}:${id.requestHash.toHex()}"

        /** The identity of a subscription's payment for [period]: several can be due at once. */
        fun key(id: RequestId, period: BillingPeriod): String = "${key(id)}$PERIOD_SEPARATOR${period.startsAt}"

        /** Whether [key] names the request [requestKey], or a Billing Period of it. */
        fun isOf(key: String, requestKey: String): Boolean =
            key == requestKey || key.startsWith("$requestKey$PERIOD_SEPARATOR")

        fun isPeriod(key: String): Boolean = PERIOD_SEPARATOR in key

        /** The Billing Period of [request] that [key] names, null for any other key. */
        fun period(key: String, request: RecurringRequest): BillingPeriod? {
            if (!isPeriod(key) || !isOf(key, key(request.id))) return null
            return periodStartsAt(key)?.let { PaykitBillingPeriods.at(request.recurrence, it) }
        }

        /** The key of the request that [key] names, or names a Billing Period of. */
        fun requestKey(key: String): String = key.substringBefore(PERIOD_SEPARATOR)

        /** When the Billing Period that [key] names starts, null for a request's key. */
        fun periodStartsAt(key: String): ULong? = key.substringAfter(PERIOD_SEPARATOR, "").toULongOrNull()

        /** Who made the request that [key] names. */
        fun payee(key: String): String? = PubkyPublicKeyFormat.fromBytes(key.substringBefore(':').fromHex())

        /** The hash of the request that [key] names. */
        fun requestHash(key: String): ByteArray = key.substringAfter(':').substringBefore(PERIOD_SEPARATOR).fromHex()

        private const val PERIOD_SEPARATOR = '@'

        /**
         * The request as it is at [nowMs]: Paykit itself calls it expired only once it hears of a later time. One
         * [isBeingPaid] is shown so, whatever its expiry, while Paykit still reads it open.
         */
        fun from(
            request: OneTimeRequest,
            payee: String,
            nowMs: Long,
            isBeingPaid: Boolean = false,
        ): PaykitIncomingRequest = from(request, payee).shown(nowMs, isBeingPaid)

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
            isAutoPaid = request.allowance != null,
            isContradictory = isContradictory(request),
            acceptedEndpointIdentifiers = request.acceptedEndpointIdentifiers.orEmpty(),
            hasExplicitAcceptedEndpoints = request.acceptedEndpointIdentifiers != null,
            paymentReference = request.paymentReference,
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

        /**
         * A recurring request. A proposal is payable for the Billing Period containing [nowMs], or its first before
         * that starts. Subscribing schedules nothing: each period since the acceptance that the user neither paid nor
         * dismissed is due while it can be paid, and the user pays it. This wallet is paying those of [attempted] too,
         * though Paykit may not know it yet. Unless the list [isWhole], a record still to come may say that a period
         * was paid, so only one that money may have gone out for is told. A proposal expired only if it had by
         * [readAtMs], when its record was last read, as that may have been accepted since.
         */
        fun from(
            request: RecurringRequest,
            payee: String,
            nowMs: Long,
            dismissedPeriods: Set<ULong> = emptySet(),
            attempted: Set<BillingPeriod> = emptySet(),
            paidWith: Map<BillingPeriod, PaykitMethodAttempt.Rail> = emptyMap(),
            isWhole: Boolean = true,
            readAtMs: Long = nowMs,
        ): PaykitIncomingRequest {
            val paidPeriods = request.periods.filter { it.paid }.map { it.billingPeriod }
            val isSubscribed = isSubscribed(request)
            val acceptedAtMs = (request.acceptanceCreatedAtMs ?: paidPeriods.minOfOrNull { it.startsAt })?.toLong()
            val beingPaidHere = request.periods.filter { it.beingPaidHere }.map { it.billingPeriod }
            val mayBePaid = request.periods.filter { it.mayBePaid }.map { it.billingPeriod }
            val beingPaid = attempted + beingPaidHere
            val unclear = beingPaid + mayBePaid
            val isCanceled = request.status == RecurringRequestStatus.CANCELLED
            val isOver = isCanceled || request.status == RecurringRequestStatus.ENDED && isContradictory(request)
            val started = when {
                // It asks for nothing, or for what isn't known yet, but money may have gone out for these.
                isOver || !isWhole -> unclear.sortedBy { it.startsAt }
                isSubscribed -> PaykitBillingPeriods.through(request.recurrence, acceptedAtMs ?: nowMs, nowMs)
                else -> emptyList()
            }
            val due = started.filter { it !in paidPeriods && it.startsAt !in dismissedPeriods }
            // One past its deadline is no longer paid by anyone.
            val open = due.filter { period ->
                period in unclear || payableUntilMs(period, request.periodDeadlineS)?.let { it > nowMs } != false
            }
            val expiresAtMs = request.proposalExpiresAtMs?.toLong()?.takeUnless { isSubscribed }
            val atMs = maxOf(nowMs.coerceAtLeast(0).toULong(), request.recurrence.startsAt)
            val first = if (isSubscribed) null else PaykitBillingPeriods.at(request.recurrence, atMs)
            val status = if (isUnavailable(request)) {
                Status.UNAVAILABLE
            } else {
                status(
                    status = request.status,
                    hasPayablePeriod = first != null && expiresAtMs?.let { it <= readAtMs } != true ||
                        open.any { it !in unclear },
                    hasUnclearPeriod = open.any { it in unclear },
                )
            }
            return PaykitIncomingRequest(
                id = request.id,
                payee = payee,
                amount = request.amount,
                note = payeeNote(request.metadataJson, request.label, request.paymentReference),
                createdAtMs = request.createdAtMs.toLong(),
                // A proposal's expiry ends with its acceptance: a renewal period has none.
                expiresAtMs = expiresAtMs,
                status = status,
                manualOnly = request.manualOnly,
                held = request.held,
                isMerchantRequest = request.label != null,
                stopReason = PaykitStopReason.of(request.stopReason),
                recurrence = request.recurrence,
                period = first,
                periodDeadlineS = request.periodDeadlineS,
                isSubscribed = isSubscribed,
                paidPeriods = paidPeriods,
                periodsPaidWith = paidWith,
                acceptedAtMs = acceptedAtMs,
                isCancelUnrecorded = isCanceled && request.stoppedBy == null && acceptedAtMs != null,
                duePeriods = open,
                unclearPeriods = open.filterTo(mutableSetOf()) { it in unclear },
                attemptedPeriods = open.filterTo(mutableSetOf()) { it in beingPaid },
                openAttemptedPeriods = open.filterTo(mutableSetOf()) {
                    !isOver && it in attempted && it !in beingPaidHere && it !in mayBePaid
                },
                metadata = PaykitSubscriptionMetadata.parse(request.metadataJson?.decodeToString()),
                acceptedEndpointIdentifiers = request.acceptedEndpointIdentifiers.orEmpty(),
                conversion = request.conversion,
                sharedEndpoints = (request.destination as? RequestDestination.Endpoints)
                    ?.takeUnless { request.perPeriodEndpoints }?.endpoints?.map { it.identifier },
                isContradictory = isContradictory(request),
                paymentReference = request.paymentReference,
            )
        }

        /** By when [period] can be paid, [deadlineS] after its start; null when the request doesn't say. */
        fun payableUntilMs(period: BillingPeriod, deadlineS: ULong?): Long? = deadlineS?.let {
            val afterStartMs = it.safe() * 1.seconds.inWholeMilliseconds.toULong().safe()
            val untilMs = period.startsAt.safe() + afterStartMs.safe()
            untilMs.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
        }

        /**
         * Paykit pays a period only once the subscription is accepted, so a period being paid or paid shows acceptance,
         * as an end does: an expired proposal never ends. A held, blocked or divergent request says when it was
         * accepted, or counts as accepted when it has a period record.
         */
        fun isSubscribed(request: RecurringRequest): Boolean = when (request.status) {
            RecurringRequestStatus.SUBSCRIBED, RecurringRequestStatus.BEING_PAID_HERE,
            RecurringRequestStatus.BEING_HANDLED_BY_OTHER_WALLET, RecurringRequestStatus.MAY_BE_PAID,
            RecurringRequestStatus.PAID, RecurringRequestStatus.ENDED,
            -> true

            RecurringRequestStatus.HELD, RecurringRequestStatus.BLOCKED, RecurringRequestStatus.DIVERGENT ->
                request.acceptanceCreatedAtMs != null || request.periods.isNotEmpty()

            RecurringRequestStatus.OPEN, RecurringRequestStatus.REJECTED, RecurringRequestStatus.CANCELLED,
            RecurringRequestStatus.EXPIRED, RecurringRequestStatus.UNRECORDED, RecurringRequestStatus.OTHER,
            -> false
        }

        /** [request] as it is once the user ended it, unless it says already how it ended. */
        fun ended(request: RecurringRequest): RecurringRequest = when {
            isSubscribed(request) -> request.copy(status = RecurringRequestStatus.CANCELLED)
            request.status == RecurringRequestStatus.OPEN || request.status == RecurringRequestStatus.HELD ->
                request.copy(status = RecurringRequestStatus.REJECTED)

            else -> request
        }

        /** Whether Paykit pays nothing of it, as its record contradicts itself. */
        fun isContradictory(request: OneTimeRequest): Boolean =
            request.divergent || request.status == OneTimeRequestStatus.DIVERGENT

        /**
         * Whether the user subscribed but Paykit pays nothing of it, as its record contradicts itself: the status says
         * so only of a proposal.
         */
        fun isContradictory(request: RecurringRequest): Boolean =
            isSubscribed(request) && (request.divergent || request.status == RecurringRequestStatus.DIVERGENT)

        /** Whether it still runs but [isContradictory]: one that ended is over all the same. */
        private fun isUnavailable(request: RecurringRequest): Boolean =
            request.status != RecurringRequestStatus.ENDED && isContradictory(request)

        /** A subscription with nothing due is paid up to now, and one whose due periods all wait is being paid. */
        @Suppress("CyclomaticComplexMethod")
        fun status(status: RecurringRequestStatus, hasPayablePeriod: Boolean, hasUnclearPeriod: Boolean): Status =
            when (status) {
                RecurringRequestStatus.OPEN -> if (hasPayablePeriod) Status.PAYABLE else Status.EXPIRED
                RecurringRequestStatus.SUBSCRIBED -> when {
                    hasPayablePeriod -> Status.PAYABLE
                    hasUnclearPeriod -> Status.BEING_PAID
                    else -> Status.PAID
                }

                RecurringRequestStatus.BEING_PAID_HERE -> Status.BEING_PAID
                RecurringRequestStatus.BEING_HANDLED_BY_OTHER_WALLET -> Status.HANDLED_ELSEWHERE
                RecurringRequestStatus.MAY_BE_PAID -> Status.MAY_BE_PAID
                RecurringRequestStatus.PAID -> Status.PAID
                RecurringRequestStatus.ENDED, RecurringRequestStatus.CANCELLED -> Status.CANCELLED
                RecurringRequestStatus.REJECTED -> Status.DECLINED
                RecurringRequestStatus.EXPIRED -> Status.EXPIRED
                RecurringRequestStatus.HELD -> Status.HELD
                RecurringRequestStatus.DIVERGENT, RecurringRequestStatus.BLOCKED, RecurringRequestStatus.UNRECORDED,
                RecurringRequestStatus.OTHER,
                -> Status.UNAVAILABLE
            }
    }

    /** The amount in whole sats, null for another asset or a fraction of a sat. */
    val sats: ULong? get() = PaykitBitcoin.sats(amount)

    /** The amount in USDT atomic units, null for another asset. */
    val usdtUnits: ULong? get() = PaykitUsdtProfile.units(amount)

    val isUsdt: Boolean get() = amount.asset == PaykitUsdtProfile.ASSET

    /** A one-time request that only the account's loss leaves in doubt, as it is at [nowMs]: the user can pay it. */
    fun beforeLoss(nowMs: Long, isBeingPaid: Boolean): PaykitIncomingRequest =
        copy(status = Status.HELD).shown(nowMs, isBeingPaid)

    /**
     * As it is at [nowMs]: one that can be paid is over once it expired, unless it [isBeingPaid] or [mayBeBehind].
     */
    fun shown(nowMs: Long, isBeingPaid: Boolean): PaykitIncomingRequest = when {
        !isPayable -> this
        isBeingPaid -> copy(status = Status.BEING_PAID, statusBeforePayment = status)
        !mayBeBehind && expiresAtMs?.let { it <= nowMs } == true ->
            copy(status = Status.EXPIRED, awaitsAutomaticPayment = false, isExpiredHere = true)

        else -> this
    }

    /**
     * As it is while its record may say more than was read, last in a whole list at [readAtMs]: it expired only if its
     * deadline had passed by then. What Paykit says of one in a list that isn't whole may be out of date as well.
     */
    fun behind(readAtMs: Long, isListWhole: Boolean): PaykitIncomingRequest {
        val hadExpired = expiresAtMs?.let { it <= readAtMs } == true
        val isOutOfDate = status == Status.EXPIRED && !hadExpired && !isListWhole
        return copy(status = if (isOutOfDate) Status.PAYABLE else status, mayBeBehind = !hadExpired)
    }

    /**
     * A one-time request as it is while Paykit keeps its decline, unless it is over or a payment may have gone out. One
     * being paid is declined when that payment is never made.
     */
    fun declined(): PaykitIncomingRequest =
        if (isOpen) {
            copy(status = Status.DECLINED, isEndKept = true)
        } else {
            copy(statusBeforePayment = statusBeforePayment?.let { Status.DECLINED })
        }

    /** Whether it can't be paid any more, or not by this wallet. */
    val isOver: Boolean
        get() = when (status) {
            Status.PAYABLE, Status.HELD, Status.BEING_PAID, Status.MAY_BE_PAID -> false
            Status.HANDLED_ELSEWHERE, Status.PAID, Status.DECLINED, Status.CANCELLED, Status.EXPIRED,
            Status.UNAVAILABLE,
            -> true
        }

    /** Whether it waits for the user. */
    val isOpen: Boolean get() = status == Status.PAYABLE || status == Status.HELD

    /** Whether the user can pay or dismiss it. */
    val isPayable: Boolean get() = isOpen && !isUnread

    val isRecurring: Boolean get() = recurrence != null

    /** Whether it is one Billing Period of a subscription the user pays. */
    val isDuePeriod: Boolean get() = isSubscribed && period != null

    /** A subscription the user pays that still runs: accepted, and neither ended nor refused. */
    val isRunning: Boolean get() = isSubscribed && status !in ENDED

    /** Whether its next periods will be the user's to pay: not while Paykit pays nothing of it. */
    val isRenewing: Boolean get() = isRunning && status != Status.UNAVAILABLE

    /**
     * The request's identity, as both payee and request hash name it, and for a subscription's due payment its period.
     */
    val key: String get() = if (isSubscribed && period != null) key(id, period) else key(id)

    /**
     * One payment per due period, as each is paid on its own. An ended subscription's stay due; of a canceled one, and
     * of an ended one whose record contradicts itself, only those that may have been paid are left.
     */
    fun duePayments(): List<PaykitIncomingRequest> = duePeriods.map {
        val open = if (status == Status.HELD || status == Status.UNAVAILABLE) status else Status.PAYABLE
        payment(
            of = it,
            status = when {
                it in attemptedPeriods -> Status.BEING_PAID
                it in periodsBeforeLoss -> Status.HELD
                it in unclearPeriods -> Status.MAY_BE_PAID
                else -> open
            },
        ).copy(
            isSubscribed = true,
            statusBeforePayment = when {
                it !in openAttemptedPeriods -> null
                it in periodsBeforeLoss -> Status.HELD
                else -> open
            },
        )
    }

    /** One payment per period paid already, also of a subscription that was canceled since. */
    fun paidPayments(): List<PaykitIncomingRequest> =
        paidPeriods.map { payment(of = it, status = Status.PAID).copy(isSubscribed = true) }

    /** This subscription's payment that [key] names, also one that is neither due nor paid any more. */
    fun payment(key: String): PaykitIncomingRequest? {
        val known = (duePayments() + paidPayments()).firstOrNull { it.key == key }
        if (known != null || recurrence == null || !isOf(key, key(id))) return known
        val period = periodStartsAt(key)?.let { PaykitBillingPeriods.at(recurrence, it) } ?: return null
        return payment(of = period, status = Status.UNAVAILABLE).copy(isSubscribed = true)
    }

    private fun payment(of: BillingPeriod, status: Status) = copy(
        createdAtMs = of.startsAt.toLong(),
        period = of,
        expiresAtMs = payableUntilMs(of, periodDeadlineS),
        paidWith = periodsPaidWith[of],
        duePeriods = emptyList(),
        unclearPeriods = emptySet(),
        attemptedPeriods = emptySet(),
        openAttemptedPeriods = emptySet(),
        periodsBeforeLoss = emptySet(),
        status = status,
    )
}

/**
 * What Paykit last listed, by [key]. A record it can't open right now is left out of its list, and one that isn't
 * complete can lack some: one listed before then stays as last read, as it would look lost otherwise. That holds until
 * the list has all of them again, or the wallet closes.
 */
internal class PaykitLastListed<T>(
    private val nowMs: () -> Long,
    /** Whether nothing has answered an entry, so that its deadline ends it. */
    private val isUnanswered: (T) -> Boolean,
    private val key: (T) -> String,
) {
    /**
     * The [entries], with when each was last in a complete list, and the [unread] ones that the list lacks. The time is
     * 0 for one that wasn't in any, that was answered by then and isn't in a later one that is behind, or whose list
     * has a later time than now, as the clock was set back since.
     */
    data class Read<T>(val entries: List<T>, val readAtMs: Map<String, Long>, val unread: Set<String>)

    private class Kept<T>(val entry: T, val readAtMs: Long)

    private var from: NativeWallet? = null
    private var kept = emptyMap<String, Kept<T>>()

    @Synchronized
    fun complete(
        listed: List<T>,
        isComplete: Boolean,
        leftOut: ULong,
        wallet: NativeWallet,
        atMs: Long,
    ): Read<T> {
        // A read later than now was by a clock that was ahead, so nothing tells whether a deadline had passed by then.
        val endMs = nowMs()
        val before = (if (from === wallet) kept else emptyMap())
            .mapValues { (_, it) -> if (it.readAtMs > endMs) Kept(it.entry, readAtMs = 0L) else it }
        val read = listed.associate {
            val key = key(it)
            val readBeforeMs = before[key]?.takeIf { last -> isUnanswered(last.entry) }?.readAtMs
            key to Kept(it, readAtMs = if (isComplete) atMs else readBeforeMs ?: 0L)
        }
        val unread = if (isComplete && leftOut == 0uL) emptyMap() else before - read.keys
        from = wallet
        kept = read + unread
        return Read(listed + unread.values.map { it.entry }, kept.mapValues { it.value.readAtMs }, unread.keys)
    }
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
    /** The key of the request or Billing Period the payment is for, null for a contact paid without one. */
    val paysFor: String? = null,
) {
    /**
     * The invoices of just this request or Billing Period, also those that expired, each with why a payment of it made
     * otherwise leaves no way to pay; null without one. The payment method fills this as soon as it has them, so it
     * looks while Paykit still works on its answer.
     */
    val requestInvoices = ConcurrentHashMap<String, Deferred<PaykitPaymentFailure?>>()
}

/** What paying a request came to. */
sealed interface PaykitPayResult {
    /** Paykit decided the payment: show the outcome. */
    data class Outcome(val outcome: PaymentOutcome) : PaykitPayResult

    /** An earlier payment may already have gone out, so Paykit refused this one. */
    data object MayBePaid : PaykitPayResult

    /** The payment may have gone out and its outcome is not known yet: it shows as pending, never as not sent. */
    data object Pending : PaykitPayResult

    /**
     * Paykit refused: nothing was paid. [isPassing] where the [code] only names a failed attempt, and what it failed
     * for passes by itself.
     */
    data class Refused(val code: String, val isPassing: Boolean = false) : PaykitPayResult
}

/** What paying a request under an Allowance came to. */
enum class PaykitAutomaticPayResult {
    /** The payment is on its way, went through or may have gone out. */
    STARTED,

    /**
     * Nothing was paid: the payee's payment details, a record or more of the feed haven't arrived yet, a server didn't
     * answer, or the payee was deleted and a contact's removal is still to arrive.
     */
    WAITING,

    /**
     * Nothing was paid: Paykit held it back. It no longer pays under the Allowance here, or only couldn't read a record
     * now, which another try after the next read tells apart.
     */
    HELD,

    /** Nothing was paid: the payment method can't make it now. */
    NOT_SUBMITTED,

    /** Nothing was paid: it is above what the Allowance still pays. */
    LIMIT_REACHED,

    /** Nothing was paid, for a reason that may pass. */
    REFUSED,

    /**
     * Only the user can pay it: the payment failed, the payee's details changed since they were looked up, or an
     * earlier payment may have gone out.
     */
    LEFT_TO_USER,

    /**
     * Same as [LEFT_TO_USER], after the payment rail authoritatively refused submission due to confirmed insufficient
     * balance ([PaykitPaymentFailure.BALANCE_TOO_LOW]).
     */
    INSUFFICIENT_BALANCE,

    /** Nothing was paid: right before it, the user, the Allowance or the app no longer let it go out. */
    STOPPED,
}

/** What paying came to, with the attempt that paid: Paykit's own answer doesn't always name it. */
data class PaykitPayment(val result: PaykitPayResult, val attempt: PaykitMethodAttempt?)

/** Why the other side ended a request, in its own words. */
object PaykitStopReason {
    fun of(text: String?): String? = text?.payeeLine()
}

/** Whether something Paykit had kept to send it later was refused for good, so that it never goes out. */
internal fun WalletReceiveReport.hasRefusedKept(): Boolean =
    events.any { (it.data as? WalletEventData.Delivery)?.event is DeliveryEvent.BatchRefused }

/**
 * Whether the registration for pushes went, as after a move to another server, and none was made since. An account that
 * is back after it was gone has none either.
 */
internal fun WalletReceiveReport.hasLostPush(): Boolean = events.mapNotNull {
    when (val data = it.data) {
        is WalletEventData.Account -> true.takeIf { data.event is AccountEvent.AccountBack }
        is WalletEventData.Delivery -> when (data.event) {
            is DeliveryEvent.PushRemoved -> true
            is DeliveryEvent.PushRegistered -> false
            else -> null
        }

        else -> null
    }
}.lastOrNull() == true

/** Whether a message in the feed waits for another record. */
internal fun WalletReceiveReport.hasDeferred(): Boolean =
    events.any { (it.data as? WalletEventData.Inbox)?.event is InboxEvent.ProtocolDeferred }

/** The contacts whose messages it brought, only those [that] says yes to. */
internal fun WalletReceiveReport.senders(that: (InboxEvent.MessageReceived) -> Boolean = { true }): Set<String> =
    events.mapNotNull { (it.data as? WalletEventData.Inbox)?.event as? InboxEvent.MessageReceived }
        .filter(that)
        .mapNotNull { PubkyPublicKeyFormat.fromBytes(it.sender) }
        .toSet()

/** Whether it got to the end of the feed, with the records listed and no message left waiting. */
internal fun WalletReceiveReport.isWhole(): Boolean = recordsUnlisted == null && !more && !stopped && !hasDeferred()

/** Where one read of the feed ended. */
enum class PaykitFeedReadEnd {
    /** At the end of the feed, with every record listed and everything this wallet kept sent. */
    COMPLETE,

    /** The next read goes on. */
    MORE,

    /** At the end of the feed, but a message in it waits for another record, so what it brings isn't there yet. */
    DEFERRED,

    /**
     * Something else still waits, so what the wallet's records lack may yet come. Also while this wallet keeps a batch
     * its own Dispatch hasn't taken yet, as the record of a message it just received can be in it.
     */
    INCOMPLETE,
    ;

    companion object {
        fun of(report: WalletReceiveReport): PaykitFeedReadEnd {
            return when {
                report.stopped -> INCOMPLETE
                report.more -> MORE
                // Entries a missing key holds back aren't in the records either.
                report.recordsUnlisted != null || report.scopeKeysAwaited || keepsBatches(report) -> INCOMPLETE
                report.hasDeferred() -> DEFERRED
                else -> COMPLETE
            }
        }

        /**
         * Whether a read got to the end of the feed with all this wallet did itself sent, or refused for good, and
         * listed. That needs none of the keys it may still wait for, which can take until the identity's signer is
         * online, weeks later.
         */
        fun hasAllOwn(report: WalletReceiveReport): Boolean {
            val isAtEnd = !report.stopped && !report.more && !report.accountGone
            return isAtEnd && report.recordsUnlisted == null && !keepsBatches(report)
        }

        private fun keepsBatches(report: WalletReceiveReport): Boolean = report.events.map { it.data }
            .any { it is WalletEventData.Delivery && it.event is DeliveryEvent.KeptBatchesWaiting }
    }
}

/** The sent [requests] as read from [atMs] on: only what expired before then can count as expired. */
class PaykitSentRead(val requests: List<PaykitSentRequest>, val atMs: Long)

/**
 * One-time [requests] as one read told them. With [hasAll] it left out none that Paykit couldn't open then. [listed]
 * are the keys of all it could, also of those left out of the [requests], as of a blocked contact.
 */
class PaykitReceivedRead(
    val requests: List<PaykitIncomingRequest>,
    val hasAll: Boolean,
    val listed: Set<String> = requests.readKeys(),
    /** Explicit blocks from this read. An absent or unread request alone proves nothing. */
    val blocked: Set<String> = emptySet(),
)

/** Keep this evidence before mapping BLOCKED to UNAVAILABLE or excluding the request from the list. */
internal inline fun List<OneTimeRequest>.blockedKeys(isBlocked: (ByteArray) -> Boolean): Set<String> =
    mapNotNullTo(mutableSetOf()) {
        if (it.status == OneTimeRequestStatus.BLOCKED || isBlocked(it.id.payee)) {
            PaykitIncomingRequest.key(it.id)
        } else {
            null
        }
    }

/**
 * Recurring [requests] as read at [atMs], which says the proposals that count as expired. With [hasAll] none is
 * missing because Paykit couldn't open it then. [listed] is as in [PaykitReceivedRead].
 */
class PaykitRecurringRead(
    val requests: List<PaykitIncomingRequest>,
    val atMs: Long,
    val hasAll: Boolean = false,
    val listed: Set<String> = requests.readKeys(),
) {
    /** Whether the subscription whose payment [key] names was read, see [listed]. */
    fun hasRead(key: String): Boolean = listed.any { PaykitIncomingRequest.isOf(key, it) }
}

// Without what only an earlier read brought, which says nothing of now.
private fun List<PaykitIncomingRequest>.readKeys(): Set<String> =
    filterNot { it.isUnread }.map { PaykitIncomingRequest.key(it.id) }.toSet()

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
    /**
     * The app that sent a one-time request, whose payer's wallet pays only while the identity still lists that app.
     * Null when not known here, as after a restore, and for a subscription, which is paid to what any app of the
     * identity shares.
     */
    val appId: String? = null,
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
    /**
     * Whether Paykit kept the cancel that ended it, to send it later. It can still be refused for good, so its record
     * decides once nothing waits any more.
     */
    val isCancelKept: Boolean = false,
    /** The message that tells the payer of this wallet's cancel; null for one that Paykit kept or that never was. */
    val cancelMsgId: String? = null,
    /** When that message was sent; null for one from before this was saved. */
    val cancelSentAtMs: Long? = null,
    /** The message that carries its receipt, once [PaykitReceipts] keeps it. */
    val receiptMsgId: String? = null,
    /** A subscription's frequency; null for a one-time request. */
    val frequency: SubscriptionFrequency? = null,
    /** A subscription's description and icon. */
    val description: String? = null,
    val iconUri: String? = null,
    /** The ways to pay a subscription its payee chose. */
    val acceptedEndpointIdentifiers: List<String> = emptyList(),
    /** A subscription's periods the payer says are paid. */
    val submittedPeriods: List<PaykitBillingPeriod> = emptyList(),
    /** Those of [submittedPeriods] this wallet confirmed. */
    val paidPeriods: List<PaykitBillingPeriod> = emptyList(),
    /**
     * Whether its record may say more than [status] though it expired: Paykit can't open it right now, it still has to
     * be loaded from the user's homeserver, or it wasn't read since.
     */
    @Transient
    val isRecordUnloaded: Boolean = false,
) {
    companion object {
        /** What Paykit's record of a request doesn't tell: the payer never got it, or its app was removed. */
        private val UNPAYABLE = setOf(Status.FAILED, Status.CANCELLED)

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

        /**
         * The one-time request this wallet sent as Paykit's [record] has it, for a wallet that lost its own order of
         * it, as at a restore. Null for one Bitkit doesn't make: without its own endpoints, for a price it can't show,
         * or with a payment deadline that Bitkit wouldn't give it, by which Paykit then judges its payments.
         */
        fun ofOwn(record: PayeeRequest): PaykitSentRequest? {
            val order = ofService(record)?.takeIf { !record.recurring && record.label == null } ?: return null
            val amount = record.amount?.let(::paykitAmount)?.takeIf { it.asset != PaykitAsset.USDT } ?: return null
            val rates = (record.conversion as? RequestConversion.Fixed)?.rates.orEmpty()
            // Without a price in bitcoin any payment to its address or invoice would count as all of it.
            if (order.sats == 0uL && (order.address ?: order.invoice) != null) return null
            if ((record.destination as? RequestDestination.Endpoints)?.endpoints.isNullOrEmpty()) return null
            return order.copy(
                id = UUID.randomUUID().toString(),
                note = payeeNote(record.metadataJson, record.label, record.paymentReference.orEmpty()),
                expiresAtMs = record.proposalExpiresAtMs?.toLong(),
                status = Status.REQUESTED,
                usdCents = amount.atomic.takeIf { amount.asset == PaykitAsset.USD },
                usdtUnits = runCatching { PaykitRequestPrice(amount, rates).usdtUnits }.getOrNull(),
            ).takeIf { it.paymentDeadlineMs == record.paymentDeadlineMs?.toLong() }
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

    /**
     * Whether the payer may still have accepted it, so that past its deadline only its record tells whether it
     * expired: unanswered, or a subscription whose delivery failed.
     */
    val mayBeAccepted: Boolean get() = isUnanswered || status == Status.FAILED && frequency != null && !wasNeverSent

    fun isPastExpiry(nowMs: Long): Boolean = expiresAtMs != null && expiresAtMs <= nowMs

    /** A subscription's periods, the first starting as it was made; null for a one-time request. */
    val recurrence: Recurrence? get() = frequency?.recurrence(createdAtMs)

    /** Whether Paykit answered that it has the request, which then goes out by itself, also after a restart. */
    val isWithPaykit: Boolean get() = msgId != null || requestHash != null

    /** Whether its send ended, or the app was closed, before anything said that the request went out. */
    val isSendUnclear: Boolean get() = requestHash == null && status != Status.FAILED

    /** Whether it never went out. One Paykit has a record of may have reached the payer though its delivery failed. */
    val wasNeverSent: Boolean get() = requestHash == null && status == Status.FAILED

    /** The request as it went out, which [record] shows. */
    fun linkedTo(record: PayeeRequest) = copy(
        requestHash = record.requestHash?.toHex(),
        record = record.record.toHex(),
        status = if (status == Status.SENDING) Status.REQUESTED else status,
    )

    /** The request as it goes on once its kept cancel was sent or refused, for its record to say how it stands. */
    fun reopened() = copy(status = Status.REQUESTED, isCancelKept = false)

    /**
     * The request that never went out, also when it was canceled meanwhile with its app; one paid all the same, at an
     * address it alone names, stays paid.
     */
    fun neverSent() = copy(
        status = when (status) {
            Status.SENDING, Status.CANCELLED -> Status.FAILED
            else -> status
        },
    )

    /** With what [other], the same request from a wallet backup, knows and this one lacks. */
    fun filledFrom(other: PaykitSentRequest): PaykitSentRequest {
        val isUnclear = isSendUnclear && other.requestHash != null
        val isPaidUnknown = paidAtMs == null && status != Status.PAID && other.status == Status.PAID
        // The one that says what paid the request, a receipt first. Paykit's record may not be on this phone to say so,
        // nor that it is paid.
        val paid = if (receiptMsgId == null && (isPaidUnknown || other.receiptMsgId != null)) other else this
        // A restored one has no message on this phone that says how its send ended.
        val isOpen = status == Status.REQUESTED || status == Status.SENDING && msgId == null
        return copy(
            requestHash = if (isUnclear) other.requestHash else requestHash,
            status = when {
                isPaidUnknown || paid.receiptMsgId != null -> Status.PAID
                isUnclear && status == Status.SENDING -> other.status
                isOpen && other.status in UNPAYABLE -> other.status
                else -> status
            },
            paidWith = if (isPaidUnknown) other.paidWith else paidWith,
            paidAtMs = if (isPaidUnknown) other.paidAtMs else paidAtMs,
            receiptMsgId = paid.receiptMsgId,
        )
    }

    /** The amount as it was asked for. */
    val amount: PaykitAmount
        get() = usdCents?.let { PaykitAmount(PaykitAsset.USD, it) } ?: PaykitAmount(PaykitAsset.BTC, sats)

    /**
     * By when a payment must have arrived. A request in bitcoin has no such time: Paykit credits no payment after it,
     * and an on-chain one is dated by its block. Nor has a subscription: its periods are paid long after its proposal.
     */
    val paymentDeadlineMs: Long?
        get() = expiresAtMs?.takeIf { usdCents != null && frequency == null }
            ?.let { it + DOLLAR_PAYMENT_GRACE.inWholeMilliseconds }

    fun isPastDeadline(paidAtMs: Long): Boolean = paymentDeadlineMs?.let { paidAtMs > it } == true

    /** Whether Paykit credited [usdtReceived] to it, which its receipt says also when bitcoin arrived for it too. */
    val isPaidInUsdt: Boolean get() = status == Status.PAID && receiptMsgId != null && usdtReceived != null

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

/**
 * The user's choice for the next payment, which the method reads as it begins to pay. One is staged at a time, and each
 * contact has one payment at a time.
 */
class PaykitPaymentPlans {
    private class Staged(val plan: PaykitPaymentPlan, val onBegan: (attemptId: String) -> Unit)

    /** Held until Paykit answered the payment. [payments] counts those that hold it or wait for it. */
    private class Turn(val mutex: Mutex = Mutex(), var payments: Int = 0)

    // Held while a payment is staged or previewed.
    private val mutex = Mutex()

    // By payee, and only while a payment to them is under way.
    private val turns = mutableMapOf<String, Turn>()
    private val stagedLock = Any()

    @Volatile
    private var staged: Staged? = null

    val current: PaykitPaymentPlan? get() = staged?.plan

    @VisibleForTesting
    val payees: Set<String> get() = synchronized(turns) { turns.keys.toSet() }

    /**
     * The method saved the attempt [attemptId], which pays [plan]. The plan pays no other one, so the next payment can
     * be staged while Paykit still waits for this one or writes how it ended. False when [plan] is no longer staged,
     * as another attempt pays it or its call ended.
     */
    fun began(plan: PaykitPaymentPlan, attemptId: String): Boolean {
        val payment = staged?.takeIf { it.plan === plan } ?: return false
        return end(payment) { payment.onBegan(attemptId) }
    }

    // Once for each payment, before the next one is staged. Its call goes on only after [atEnd].
    private fun end(payment: Staged, atEnd: () -> Unit = {}): Boolean {
        synchronized(stagedLock) {
            if (staged !== payment) return false
            atEnd()
            staged = null
        }
        mutex.unlock()
        return true
    }

    /** Set while Paykit only asks where a payment would go: no plan is staged then, and nothing is paid. */
    @Volatile
    var preview: PaykitPreview? = null
        private set

    /** Runs [body], which previews a payment as [preview] says, while no payment is staged or previewed. */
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
     * Stages [plan] until [body], which pays, began the attempt that [onBegan] gets, so no payment reads another one's
     * plan. A second payment to the same contact waits until [body] ends. A caller that ends meanwhile, as when its
     * sheet closes, ends neither: Paykit pays on, and asks the method later.
     */
    suspend fun <T> during(
        plan: PaykitPaymentPlan,
        onBegan: (attemptId: String) -> Unit = {},
        body: suspend () -> T,
    ): T = inTurn(plan.payee.orEmpty()) {
        mutex.lock()
        withContext(NonCancellable) {
            val payment = Staged(plan, onBegan).also { staged = it }
            try {
                body()
            } finally {
                end(payment)
            }
        }
    }

    private suspend fun <T> inTurn(payee: String, pay: suspend () -> T): T {
        val turn = synchronized(turns) { turns.getOrPut(payee) { Turn() }.also { it.payments++ } }
        try {
            return turn.mutex.withLock { pay() }
        } finally {
            synchronized(turns) { if (--turn.payments == 0) turns -= payee }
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

    fun of(note: String, orderId: String): String = carried(note).ifEmpty {
        GENERATED_PREFIX + orderId.filter { it.isLetterOrDigit() }.take(GENERATED_LENGTH).lowercase()
    }

    /** [note] as the reference carries it, and so as Paykit's record gives it back. */
    fun carried(note: String): String = if (generated.matches(note)) "$note " else note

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
            // The method paid, also where Paykit still has to write that down.
            is PaymentOutcome.Paid, is PaymentOutcome.PaidUnreported, is PaymentOutcome.RecordHeld,
            is PaymentOutcome.PaidOutcomeUnwritten,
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
) {
    /**
     * One that can't be handled keeps none of the others back. Paykit names it again, as it isn't acknowledged, and the
     * first error is thrown in the end.
     */
    suspend fun handle(outcomes: List<PaymentOutcome>) {
        val ranks = ledger.load().toMutableMap()
        val errors = outcomes.mapNotNull { runSuspendCatching { handle(it, ranks) }.exceptionOrNull() }
        errors.firstOrNull()?.let { throw it }
    }

    private suspend fun handle(outcome: PaymentOutcome, ranks: MutableMap<String, PaykitOutcomeRank>) {
        val attemptId = PaykitOutcomeRank.attemptId(outcome)
        val rank = PaykitOutcomeRank.of(outcome)
        val seen = ranks[attemptId]
        if (seen == null || seen < rank) {
            apply(outcome)
            // Only once it is saved, as the next one's save would otherwise keep it too.
            ledger.save(ranks + (attemptId to rank))
            ranks[attemptId] = rank
        }
        acknowledge(outcome)
    }
}
