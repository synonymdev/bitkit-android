package to.bitkit.services.paykit

import androidx.compose.runtime.Immutable
import com.synonym.paykit.AllowanceRole
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceTerms
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.DispatchRefusalKind
import com.synonym.paykit.LimitPeriod
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import dagger.Lazy
import kotlinx.serialization.Serializable
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAllowanceLimits
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * An Allowance between this wallet's identity and one contact identity, built from Paykit's record of it.
 * Eligibility always runs on real time.
 */
@Immutable
data class PaykitAllowance(
    /** Its record, as hex. */
    val id: String,
    val counterparty: String,
    val role: Role,
    val lifecycle: AllowanceStatus,
    val isProposedByMe: Boolean,
    /** When it was accepted, by the clock of who did, also while Paykit still checks for a conflict. */
    val acceptedAtMs: Long? = null,
    val perPaymentMaxSats: ULong?,
    val monthlyLimitSats: ULong?,
    val activeFrom: Instant? = null,
    val expiresAt: Instant? = null,
    /** The limits picked for it when this wallet set it. */
    val limits: PaykitAllowanceLimits? = null,
    /** This wallet pays under it again only once the user says so. */
    val isPaused: Boolean = false,
    /** What the payer's wallet paid under it, null while Paykit can't vouch for an amount. */
    val paidSats: ULong? = null,
    /** What its payments count for whose end Paykit doesn't know yet, also those the payment method never heard of. */
    val unfinishedSats: ULong = 0uL,
    /**
     * Whether Paykit pays under it now. It doesn't before this wallet's consent is written, nor while it can't tell
     * what was already paid.
     */
    val isReadyToPay: Boolean = false,
    /**
     * Whether this wallet can pay under it, now or later. It never can while another app of this identity pays under
     * it, or once Paykit said that its payments don't go on here.
     */
    val canPayHere: Boolean = true,
    /** Another app of this identity pays under it, as it can until an end reaches the server. */
    val isPaidByOtherApp: Boolean = false,
    /** The user blocked the counterparty, so Paykit accepts none from it. */
    val isBlocked: Boolean = false,
) {
    enum class Role { ALLOWER, ALLOWEE }

    enum class Status {
        /** Sent by this wallet; the other side has not answered yet. */
        AWAITING_ANSWER,

        /** Received; this wallet must accept or decline. */
        AWAITING_MY_ANSWER,
        ACTIVE,
        NOT_YET_ACTIVE,
        EXPIRED,
        DECLINED,
        ENDED,

        /** It pays nothing until the user ends it: both sides hold another one, or see [needsNewOne]. */
        CONFLICTED,
    }

    /** The payer side: this wallet pays the counterparty's requests automatically. */
    val isAllower: Boolean get() = role == Role.ALLOWER

    /** This wallet never pays under it again, as one restored from its recovery phrase: only a new one pays. */
    val needsNewOne: Boolean get() = isAllower && !canPayHere && !isPaused

    /** Whether this wallet pays under it, or may once it goes on. One that its contact still has to accept doesn't. */
    val mayPay: Boolean get() = isAllower && !needsNewOne && lifecycle !in UNPAID

    /** Whether the user pays under it, or may once it is accepted or goes on, also with another app of theirs. */
    val mayYetPay: Boolean get() = isAllower && (lifecycle == AllowanceStatus.PROPOSED || lifecycle !in UNPAID)

    val canEnd: Boolean
        get() = when (lifecycle) {
            AllowanceStatus.ACCEPTED -> true
            // The check may never settle, so what it holds up can still be ended.
            AllowanceStatus.PROPOSED, AllowanceStatus.AWAITING_CONFLICT_CHECK -> isProposedByMe || acceptedAtMs != null
            else -> false
        }

    val isAnswerable: Boolean get() = lifecycle == AllowanceStatus.PROPOSED && !isProposedByMe

    /** The counterparty offers to pay this wallet's requests, which costs it nothing: accepted without asking. */
    val isOfferFromAllower: Boolean get() = isAnswerable && !isAllower

    /** The counterparty asks this wallet to pay its requests, which the user has to answer. */
    val waitsForUser: Boolean get() = isAnswerable && isAllower && !isBlocked

    fun status(now: Instant): Status = when (lifecycle) {
        AllowanceStatus.PROPOSED -> if (isProposedByMe) Status.AWAITING_ANSWER else Status.AWAITING_MY_ANSWER
        AllowanceStatus.ACCEPTED -> when {
            expiresAt != null && now >= expiresAt -> Status.EXPIRED
            needsNewOne -> Status.CONFLICTED
            activeFrom != null && now < activeFrom -> Status.NOT_YET_ACTIVE
            else -> Status.ACTIVE
        }

        AllowanceStatus.REJECTED -> Status.DECLINED
        AllowanceStatus.ENDED -> Status.ENDED
        AllowanceStatus.CONFLICTED, AllowanceStatus.AWAITING_CONFLICT_CHECK, AllowanceStatus.OTHER -> Status.CONFLICTED
    }

    companion object {
        private const val MONTH = "month"

        /** How an Allowance stands that pays nothing, unless its contact still accepts it. */
        private val UNPAID = setOf(
            AllowanceStatus.PROPOSED,
            AllowanceStatus.REJECTED,
            AllowanceStatus.ENDED,
            AllowanceStatus.CONFLICTED,
        )

        /**
         * Null for one Bitkit can't show truly: without bitcoin terms, or where this wallet would pay within other
         * limits than Bitkit's own.
         */
        fun from(
            view: AllowanceView,
            limits: PaykitAllowanceLimits? = null,
            isPaused: Boolean = false,
            canPayHere: Boolean = true,
            isPaidByOtherApp: Boolean = false,
        ): PaykitAllowance? {
            val counterparty = PubkyPublicKeyFormat.fromBytes(view.counterparty) ?: return null
            val role = when (view.role) {
                AllowanceRole.ALLOWER -> Role.ALLOWER
                AllowanceRole.ALLOWEE -> Role.ALLOWEE
                else -> return null
            }
            val terms = view.terms ?: return null
            if (terms.asset != PaykitBitcoin.ASSET) return null
            val perPaymentMaxSats = terms.perPaymentAmount?.let { PaykitBitcoin.sats(it.maximum) }
            val monthlyLimitSats = terms.periodLimits.firstOrNull { isMonthly(it.period) }
                ?.amountLimit?.let(PaykitBitcoin::sats)
            val hasBothLimits = perPaymentMaxSats != null && monthlyLimitSats != null
            if (role == Role.ALLOWER && (!hasBothLimits || hasOtherLimits(terms))) return null
            // Paykit goes on recording the end, and the other app can pay until then.
            val isOpen = isPaidByOtherApp && view.endNotRecorded && view.status == AllowanceStatus.ENDED &&
                view.acceptanceCreatedAtMs != null
            return PaykitAllowance(
                id = view.record.toHex(),
                counterparty = counterparty,
                role = role,
                lifecycle = if (isOpen) AllowanceStatus.ACCEPTED else view.status,
                isProposedByMe = view.proposedHere,
                acceptedAtMs = view.acceptanceCreatedAtMs?.toLong(),
                perPaymentMaxSats = perPaymentMaxSats,
                monthlyLimitSats = monthlyLimitSats,
                activeFrom = terms.activeFrom?.let(::instant),
                expiresAt = terms.expiresAt?.let(::instant),
                limits = limits,
                isPaused = isPaused,
                paidSats = view.totals?.paid?.let(PaykitBitcoin::sats),
                unfinishedSats = view.totals?.reserved?.let(PaykitBitcoin::sats) ?: 0uL,
                isReadyToPay = view.consented && view.totals != null,
                canPayHere = canPayHere,
                isPaidByOtherApp = isPaidByOtherApp,
                isBlocked = view.blocked == true,
            )
        }

        /** Whether [terms] limit anything beside the most for each payment and for each calendar month. */
        private fun hasOtherLimits(terms: AllowanceTerms): Boolean {
            val minimum = terms.perPaymentAmount?.let { PaykitBitcoin.sats(it.minimum) }
            val others = listOfNotNull(
                terms.lifetimeAmountLimit,
                terms.activeFrom,
                terms.expiresAt,
                terms.allowedPaymentEndpointIdentifiers,
                terms.periodLimits.firstNotNullOfOrNull { it.paymentCountLimit },
            )
            return minimum != 0uL || terms.periodLimits.size != 1 || others.isNotEmpty()
        }

        private fun isMonthly(period: LimitPeriod): Boolean = period is LimitPeriod.Anchored &&
            period.every == 1uL && period.unit == MONTH && period.anchor == PaykitWalletAllowances.MONTH_ANCHOR

        private fun instant(value: String): Instant? = runCatching { Instant.parse(value) }.getOrNull()
    }
}

/** What Bitkit keeps of the Allowances beside Paykit's own records. It never leaves this phone. */
@Serializable
data class PaykitAllowanceState(
    /** The offers this wallet accepts by itself that the user wasn't told about yet. */
    val unannouncedOffers: Set<String> = emptySet(),
    /**
     * Since when this wallet pays under each Allowance, by its ID: since it was accepted, or since it last went on
     * paying. Null while it pays nothing, as while it is paused or a new one waits for a message of its contact.
     */
    val startedAtMs: Map<String, Long?> = emptyMap(),
    /** The open requests no Allowance pays, or tries to pay again, although one is there, by key. */
    val manualRequests: Set<String> = emptySet(),
    /**
     * When a contact was last known to be deleted or blocked, by public key: each Allowance with them that began by
     * then starts anew, also one Paykit can't read until later.
     */
    val goneAtMs: Map<String, Long> = emptyMap(),
    /** The Allowances the user ended, or withdrew before they were accepted, until Paykit lists them as over. */
    val endingAllowances: Set<String> = emptySet(),
    /**
     * The user's last try to set an Allowance for a contact until they saw how that ended, also as the app ended: it
     * may have gone out, or there was one already. By the keys of the wallet's identity and of the contact, as the
     * file can stay for the next identity.
     */
    val openTries: Map<String, PaykitAllowanceTry> = emptyMap(),
    /**
     * Whether the last look before a read of the feed missed something, so a new Allowance starts as if it had stopped,
     * see [PaykitAutomaticPayments.onReading].
     */
    val hasMissedLook: Boolean = false,
    /**
     * The open requests that were there before a read of the feed, or as another Allowance with their contact started
     * anew, by key, each with the IDs of the Allowances that covered it by then: only these pay it.
     */
    val coveredBefore: Map<String, Set<String>> = emptyMap(),
    /**
     * The still-open covered requests whose confirmed insufficient-balance notice was already posted, by key, so
     * repeated passes, wakes and restarts do not post duplicates.
     */
    val insufficientBalanceNotified: Set<String> = emptySet(),
) {
    /**
     * Since when this wallet pays under [allowance], null for one that starts only now, as after a stop. So does a new
     * one the user accepted, as what its contact asked for before can still be on its way, by a clock ahead of this
     * phone's. One the contact accepted that needn't wait starts with that: what they asked for after it can come in
     * the same read. It counts as accepted after their removal only once their clock can't have been ahead, also where
     * it was kept as the start.
     */
    fun startOf(allowance: PaykitAllowance): Long? {
        val acceptedAtMs = allowance.acceptedAtMs.takeIf { allowance.isProposedByMe }
        val start = if (allowance.id in startedAtMs) startedAtMs[allowance.id] else acceptedAtMs
        val goneAt = goneAtMs[allowance.counterparty] ?: return start
        val isByTheirClock = allowance.isProposedByMe && start == allowance.acceptedAtMs
        val aheadMs = if (isByTheirClock) CLOCK_TOLERANCE.inWholeMilliseconds else 0L
        return start?.takeIf { it > goneAt + aheadMs }
    }

    /** Whether [allowance] started and goes on, see [startOf]. */
    fun isPaying(allowance: PaykitAllowance): Boolean =
        startedAtMs[allowance.id] != null && startOf(allowance) != null

    /**
     * Whether [allowance] pays [request], for any amount: its contact asked for it after that started, by the contact's
     * clock, and it wasn't there before without that, see [coveredBefore].
     */
    fun covers(allowance: PaykitAllowance, request: PaykitIncomingRequest): Boolean {
        val start = startOf(allowance) ?: return false
        return request.createdAtMs >= start && coveredBefore[request.key]?.contains(allowance.id) != false &&
            PubkyPublicKeyFormat.matches(allowance.counterparty, request.payee)
    }

    /** Whether one of the [allowances] covers [request], also one that pays only once it goes on. */
    fun isCovered(request: PaykitIncomingRequest, allowances: List<PaykitAllowance>): Boolean =
        allowances.any { it.mayPay && covers(it, request) }

    /**
     * Notes that [requests] are there: only those of the [allowances] that cover one by now pay it, see
     * [coveredBefore], and one without any is the user's. The Allowances [startingAnew] cover none of them.
     */
    fun withStored(
        requests: List<PaykitIncomingRequest>,
        allowances: List<PaykitAllowance>,
        startingAnew: Set<String> = emptySet(),
    ): PaykitAllowanceState {
        val payers = allowances.filter { it.mayPay && it.id !in startingAnew }
        val covering = requests.filter { it.key !in manualRequests }
            .associate { request -> request.key to payers.filter { covers(it, request) }.map { it.id }.toSet() }
        val (covered, uncovered) = covering.entries.partition { it.value.isNotEmpty() }
        return copy(
            manualRequests = manualRequests + uncovered.map { it.key },
            coveredBefore = coveredBefore + covered.associate { it.toPair() },
        )
    }

    /** Whether [allowance] neither started nor stopped yet, so it starts with its acceptance. */
    fun isNew(allowance: PaykitAllowance): Boolean = allowance.id !in startedAtMs && startOf(allowance) != null

    /**
     * [allowance] as the user left it: one they ended is over, also while Paykit still has it open. One that another
     * app pays under is only once Paykit says so.
     */
    fun asLeft(allowance: PaykitAllowance): PaykitAllowance =
        if (allowance.id in endingAllowances && allowance.canEnd && !allowance.isPaidByOtherApp) {
            allowance.copy(lifecycle = AllowanceStatus.ENDED)
        } else {
            allowance
        }

    /** The Allowances [ids] pay nothing now, and start anew once they pay again. */
    fun withStopped(ids: Set<String>) = copy(startedAtMs = startedAtMs + ids.associateWith { null })

    companion object {
        /** How far ahead of this phone's clock Paykit lets a contact's be. */
        private val CLOCK_TOLERANCE = 5.minutes
    }
}

/**
 * What the user picked at a try to set an Allowance, and the IDs of those they had [seen] listed then, as they may not
 * have looked at what the list shows since. [allowanceId] is the one it set, once that is known. Without [limits]
 * nothing went out, and it is the one there was already.
 */
@Serializable
data class PaykitAllowanceTry(
    val seen: List<String>,
    val perPaymentSats: ULong?,
    val monthlySats: ULong?,
    val limits: PaykitAllowanceLimits?,
    val allowanceId: String? = null,
) {
    /** Whether [allowance] is the one of this try: while its ID isn't known, one proposed here with these limits. */
    fun isOf(allowance: PaykitAllowance): Boolean = if (allowanceId != null) {
        allowance.id == allowanceId
    } else {
        allowance.isProposedByMe && allowance.perPaymentMaxSats == perPaymentSats &&
            allowance.monthlyLimitSats == monthlySats
    }

    /** What is left of this try once the user saw the Allowance with [id]: nothing after its own. */
    fun afterShown(id: String): PaykitAllowanceTry? = when (id) {
        allowanceId -> null
        in seen -> this
        else -> copy(seen = seen + id)
    }

    companion object {
        fun of(seen: List<String>, terms: AllowanceTerms, limits: PaykitAllowanceLimits) = PaykitAllowanceTry(
            seen = seen,
            perPaymentSats = terms.perPaymentAmount?.let { PaykitBitcoin.sats(it.maximum) },
            monthlySats = terms.periodLimits.singleOrNull()?.amountLimit?.let(PaykitBitcoin::sats),
            limits = limits,
        )
    }
}

/**
 * The Allowances a wallet has at one moment. With [hasAll] only those can be missing from [entries] that Paykit can't
 * use before their record is written again: they pay nothing until then. With [isWhole] none is missing.
 */
data class PaykitListedAllowances(
    val entries: List<PaykitAllowance>,
    val hasAll: Boolean,
    val isWhole: Boolean = hasAll,
) {
    companion object {
        /** What [read] lists, null while Allowances are off, also once that comes during the read. */
        suspend fun whileOn(
            areOn: suspend () -> Boolean,
            read: suspend () -> PaykitListedAllowances,
        ): PaykitListedAllowances? {
            val listed = if (areOn()) read() else null
            return listed?.takeIf { areOn() }
        }
    }
}

/** Keeps [PaykitAllowanceState] in a file beside the Paykit store, so it goes when the store does. */
@Singleton
class PaykitAllowanceJournal internal constructor(private val file: PaykitJsonFile<PaykitAllowanceState>) {
    companion object {
        private const val TAG = "PaykitAllowanceJournal"
        const val ALLOWANCES_FILE = "allowances.json"
    }

    @Inject
    constructor(store: PaykitWalletStore, walletService: Lazy<PaykitWalletService>) : this(
        PaykitJsonFile(
            store.file(ALLOWANCES_FILE),
            PaykitAllowanceState.serializer(),
            store = store,
            canWrite = { walletService.get().nativeWallet != null },
        ) { PaykitAllowanceState() },
    )

    private val lock = Any()

    /** Whether any wallet is open, which is enough for what ends with its wallet. */
    val canWrite: () -> Boolean = file.canWrite

    /** What is kept, or nothing when the file can't be read: for what is shown, never for what is paid. */
    fun load(): PaykitAllowanceState = runCatching { read() }.getOrElse {
        Logger.warn("Failed to read what is kept of the allowances", it, context = TAG)
        PaykitAllowanceState()
    }

    /** What is kept. Throws when the file can't be read. */
    fun read(): PaykitAllowanceState = synchronized(lock) { file.load() }

    /** Writes only a change, and only while [canWrite] says so. Returns what is kept after it. */
    fun update(
        canWrite: () -> Boolean = this.canWrite,
        change: (PaykitAllowanceState) -> PaykitAllowanceState,
    ): PaykitAllowanceState = synchronized(lock) { file.update(canWrite, change) }
}

sealed class PaykitAllowanceError(message: String) : AppError(message) {
    data object ContactNotLinked : PaykitAllowanceError("The contact can't be sent an allowance yet")
    data object Unavailable : PaykitAllowanceError("The allowance is not available")

    /** The wallet has the one with [id] for the contact, which the user didn't see, so no new one is set beside it. */
    data class AlreadySet(val id: String) : PaykitAllowanceError("The contact has an allowance already")
}

/** What Paykit says of a call it refused or failed; null for any other error. */
internal fun Throwable.walletFailure(): WalletFailure? = when (this) {
    is WalletException.NeedsUser -> failure
    is WalletException.RetryLater -> failure
    is WalletException.OutcomeUnknown -> failure
    is WalletException.NotSent -> failure
    is WalletException.Permanent -> failure
    is WalletException.Recovery -> failure
    else -> null
}

/** How long the server that refused the call asked to wait before another one. */
internal fun Throwable.retryAfter(): Duration? = walletFailure()?.retryAfterMs()?.toLong()?.milliseconds

/** Whether Paykit kept what the call that failed was to do, and does it at its next read of the feed. */
internal fun Throwable.isKept(): Boolean = walletFailure()?.keptBatch() != null

/**
 * Whether Paykit sent and kept nothing of the call that failed, as what it kept earlier has to go first. The failure's
 * own code is mostly that of sending the earlier one again.
 */
internal fun Throwable.isBehindKept(): Boolean = this is WalletException.NotSent && !isKept() &&
    walletFailure()?.dispatchRefusal()?.kind() is DispatchRefusalKind.KeptBatchesAhead

/** Whether the call that failed can have left a message for a contact, or a change of the contacts, all the same. */
internal fun Throwable.leavesMessage(): Boolean = this is WalletException.OutcomeUnknown || isKept()

/**
 * Whether the call for a contact that failed can have changed the wallet's contacts all the same, or still does with a
 * later call. Only the failures named here surely changed nothing. Any other can hide the change, also one not known
 * yet: as a store that failed, an answer that stops the wallet, or closing it on the way.
 */
internal fun Throwable.mayHaveApplied(): Boolean = when (this) {
    is WalletException.RetryLater, is WalletException.NeedsUser -> isKept()

    is WalletException.NotSent, is WalletException.Permanent, is WalletException.InvalidInput,
    is WalletException.NotJoined, is WalletException.Reentrant, is WalletException.RuntimeUnavailable,
    -> false

    is PaykitWalletClosedError -> staying.isEmpty()
    else -> true
}

/**
 * Whether the call for a contact that failed was refused for good because of that contact, so the same call can still
 * go through for others. [WalletException.InvalidInput] is for one that names no identity.
 */
internal fun Throwable.isRefusedForGood(): Boolean =
    this is WalletException.Permanent || this is WalletException.InvalidInput
