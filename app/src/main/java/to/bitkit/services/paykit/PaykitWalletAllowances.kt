package to.bitkit.services.paykit

import android.content.Context
import com.synonym.paykit.AllowanceHold
import com.synonym.paykit.AllowanceRole
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceTerms
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.DispatchAlarm
import com.synonym.paykit.LimitPeriod
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PerPaymentRange
import com.synonym.paykit.PeriodLimit
import com.synonym.paykit.WalletException
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import to.bitkit.R
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/** An Allowance as the screens show it. Limits are in sats; the hold stays opaque until the user confirms under it. */
class PaykitAllowance(
    val record: ByteArray,
    val counterparty: String,
    val role: AllowanceRole,
    val status: Status,
    /** Bitkit's own terms (see [PaykitWalletAllowances.bitkitLimits]); null for any other terms. */
    val limits: Limits?,
    /** The user must confirm this Allowance's executor again before it pays. */
    val needsConfirmation: Boolean,
    val hold: AllowanceHold,
) {
    enum class Status { ACTIVE, AWAITING_ANSWER, AWAITING_MY_ANSWER, DECLINED, ENDED, CONFLICTED }

    data class Limits(val perPaymentSats: ULong, val monthlySats: ULong)

    val key: String get() = record.toHex()

    /** This identity pays under it. */
    val isAllower: Boolean get() = role == AllowanceRole.ALLOWER

    /** Others' terms can't be shown truly, so they can't be accepted here. */
    val hasBitkitTerms: Boolean get() = limits != null

    /** A running or proposed Allowance can be ended, one whose executor needs confirming too. */
    val canEnd: Boolean get() = status == Status.ACTIVE || status == Status.AWAITING_ANSWER

    val isInactive: Boolean get() = status == Status.DECLINED || status == Status.ENDED || status == Status.CONFLICTED

    companion object {
        fun from(view: AllowanceView): PaykitAllowance? {
            val counterparty = PubkyPublicKeyFormat.fromBytes(view.counterparty) ?: return null
            return PaykitAllowance(
                record = view.record,
                counterparty = counterparty,
                role = view.role ?: AllowanceRole.OTHER,
                status = status(view.status, view.proposedHere),
                limits = view.terms?.let(PaykitWalletAllowances::bitkitLimits),
                needsConfirmation = view.confirmationNeeded,
                hold = view.hold,
            )
        }

        fun status(status: AllowanceStatus, proposedHere: Boolean): Status = when (status) {
            AllowanceStatus.PROPOSED -> if (proposedHere) Status.AWAITING_ANSWER else Status.AWAITING_MY_ANSWER
            AllowanceStatus.ACCEPTED -> Status.ACTIVE
            AllowanceStatus.REJECTED -> Status.DECLINED
            AllowanceStatus.ENDED -> Status.ENDED
            AllowanceStatus.CONFLICTED, AllowanceStatus.AWAITING_CONFLICT_CHECK, AllowanceStatus.OTHER ->
                Status.CONFLICTED
        }
    }
}

/**
 * Allowances on the open Paykit wallet. Automatic payment under them is held: the payment method can't give the
 * account-wide history `allowanceHistory` asks for, so usage stays unknown and nothing pays by itself.
 */
@Suppress("TooManyFunctions")
@Singleton
class PaykitWalletAllowances internal constructor(
    private val wallet: () -> NativeWallet?,
    private val ioDispatcher: CoroutineDispatcher,
    private val alarmText: () -> Pair<String, String>,
) {
    companion object {
        private const val TAG = "PaykitWalletAllowances"

        /** Bitkit's monthly limits count per UTC calendar month, from this anchor. */
        const val MONTH_ANCHOR = "2025-01-01T00:00:00Z"
        private const val MONTH = "month"
        private val NOT_RESUMED = setOf("allowance_not_resumed", "allowance_not_resumed_after_restore")

        /**
         * Bitkit's own terms: bitcoin, a whole-sat per-payment maximum from zero and one 1-month limit from
         * [MONTH_ANCHOR], with no count, lifetime cap, start, expiry or endpoint list. Read from the terms, never
         * assumed; null for any other terms.
         */
        fun bitkitLimits(terms: AllowanceTerms): PaykitAllowance.Limits? {
            if (terms.asset != PaykitBitcoin.ASSET || terms.lifetimeAmountLimit != null) return null
            if (terms.activeFrom != null || terms.expiresAt != null) return null
            if (terms.allowedPaymentEndpointIdentifiers != null) return null
            val limit = terms.periodLimits.singleOrNull()?.takeIf { it.paymentCountLimit == null } ?: return null
            val period = limit.period as? LimitPeriod.Anchored ?: return null
            if (period.every != 1uL || period.unit != MONTH || period.anchor != MONTH_ANCHOR) return null
            val monthly = limit.amountLimit?.let(PaykitBitcoin::sats) ?: return null
            val range = terms.perPaymentAmount?.takeIf { PaykitBitcoin.sats(it.minimum) == 0uL } ?: return null
            val perPayment = PaykitBitcoin.sats(range.maximum) ?: return null
            return PaykitAllowance.Limits(perPayment, monthly)
        }

        /** Bitkit's terms; a single payment never exceeds the month. */
        fun terms(perPaymentSats: ULong, monthlySats: ULong): AllowanceTerms {
            require(perPaymentSats <= monthlySats) { "Per-payment limit exceeds the monthly limit" }
            val month = LimitPeriod.Anchored(1uL, MONTH, MONTH_ANCHOR)
            val limit = PeriodLimit(PaykitBitcoin.amount(monthlySats), null, month)
            val perPayment = PerPaymentRange(PaykitBitcoin.amount(0uL), PaykitBitcoin.amount(perPaymentSats))
            // No lifetime cap, start, expiry or endpoint list: Bitkit's terms are the two limits alone.
            return AllowanceTerms(PaykitBitcoin.ASSET, perPayment, listOf(limit), null, null, null, null)
        }

        /**
         * An accepted Allowance this wallet pays under whose consent isn't held yet: resuming completes its first
         * executor grant and records the consent (host guide, "Allowances"). One that is consented has nothing to
         * resume, and one to confirm waits for the user.
         */
        fun needsResume(view: AllowanceView): Boolean = view.status == AllowanceStatus.ACCEPTED &&
            view.role == AllowanceRole.ALLOWER && !view.consented && !view.confirmationNeeded

        fun isNotResumed(error: Throwable): Boolean {
            val failure = when (error) {
                is WalletException.NeedsUser -> error.failure
                is WalletException.Permanent -> error.failure
                is WalletException.RetryLater -> error.failure
                is WalletException.NotSent -> error.failure
                is WalletException.OutcomeUnknown -> error.failure
                is WalletException.Recovery -> error.failure
                else -> null
            }
            return failure?.code() in NOT_RESUMED
        }
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        walletService: Lazy<PaykitWalletService>,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        wallet = { walletService.get().nativeWallet },
        ioDispatcher = ioDispatcher,
        alarmText = {
            context.getString(R.string.paykit__ledger_alarm_title) to
                context.getString(R.string.paykit__ledger_alarm_description)
        },
    )

    private val lock = Any()

    /** Executors that answered `allowance_not_resumed`: no wait clears that, so they aren't retried. */
    private val notResumed = mutableSetOf<String>()

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val _reloads = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits when an Allowance changed, so screens that show them reload. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    /** [changes], and the wallet opening or closing, which changes no data: screens reload on either. */
    val updates: Flow<Unit> = merge(_changes, _reloads)

    suspend fun allowances(): List<PaykitAllowance> = withContext(ioDispatcher) {
        openWallet().allowances().mapNotNull(PaykitAllowance::from)
    }

    /** The user confirmed the counterparty, the limits and that this wallet pays under them. */
    suspend fun propose(publicKey: String, perPaymentSats: ULong, monthlySats: ULong) = act {
        val peer = PubkyPublicKeyFormat.toBytes(publicKey) ?: throw PaykitRequestsError.InvalidPublicKey()
        val terms = terms(perPaymentSats, monthlySats)
        it.proposeExecutableAllowance(peer, terms, true)
    }

    /** Accepting as the payer grants this wallet's executor, on the user's yes. */
    suspend fun accept(allowance: PaykitAllowance) = act {
        if (!allowance.hasBitkitTerms) throw PaykitAllowanceError.UnsupportedTerms()
        if (allowance.isAllower) {
            it.acceptExecutableAllowance(allowance.record, true)
        } else {
            it.acceptAllowance(allowance.record)
        }
    }

    suspend fun reject(allowance: PaykitAllowance) = act { it.rejectAllowance(allowance.record) }

    suspend fun end(allowance: PaykitAllowance) = act { it.endAllowance(allowance.record) }

    /** Called only after the screen showed the counterparty, the terms and this executor, on the user's yes. */
    suspend fun confirmExecutor(allowance: PaykitAllowance) = withContext(ioDispatcher) {
        if (!allowance.hasBitkitTerms) throw PaykitAllowanceError.UnsupportedTerms()
        openWallet().confirmAllowanceExecutor(allowance.hold, true)
        // A confirmed executor may resume again.
        synchronized(lock) { notResumed.remove(allowance.key) }
        notifyChanged()
    }

    /** A sign-out or wipe ends this identity's Allowances on the device: what was held for them goes. */
    fun reset() {
        synchronized(lock) { notResumed.clear() }
        shownAlarm = null
        reload()
    }

    /**
     * After each `receive`: resumes the executor of each accepted Allowance this wallet pays under, until it answers.
     * One that answers `allowance_not_resumed` stops; any other failure goes again after the next `receive`.
     */
    suspend fun afterReceive(wallet: NativeWallet) {
        val views = runSuspendCatching { wallet.allowances() }.getOrElse {
            Logger.warn("Failed to read allowances: '${PaykitWalletService.describe(it)}'", context = TAG)
            return
        }
        var isResumed = false
        views.filter { needsResume(it) && synchronized(lock) { it.record.toHex() !in notResumed } }.forEach { view ->
            runSuspendCatching { wallet.resumeAllowanceExecutor(view.record) }.onSuccess {
                isResumed = true
            }.onFailure {
                if (isNotResumed(it)) synchronized(lock) { notResumed.add(view.record.toHex()) }
                Logger.warn("Failed to resume allowance executor: '${PaykitWalletService.describe(it)}'", context = TAG)
            }
        }
        // A resume changed the wallet, even on a quiet pass; else the receive's events counted for the backup already.
        if (isResumed) notifyChanged() else reload()
    }

    // The alarm last shown, so one checked after each receive is shown once until it changes or clears.
    @Volatile
    private var shownAlarm: DispatchAlarm? = null

    /**
     * A ledger alarm stops every new payment, manual ones too, so the user hears of it when the wallet opens, and
     * when one appears after a receive, and is sent to move their Pubky server (host guide, "Allowances").
     * [isOpen] shows a standing alarm again.
     */
    suspend fun showLedgerAlarm(wallet: NativeWallet, isOpen: Boolean = false) {
        val alarm = runSuspendCatching { wallet.ledgerAlarm() }.getOrElse {
            Logger.warn("Failed to read the Paykit ledger alarm: '${PaykitWalletService.describe(it)}'", context = TAG)
            return
        }
        val isShown = alarm == shownAlarm
        shownAlarm = alarm
        if (alarm == null || isShown && !isOpen) return
        Logger.error("Received Paykit ledger alarm '$alarm'", context = TAG)
        val (title, description) = alarmText()
        ToastEventBus.send(type = Toast.ToastType.ERROR, title = title, description = description)
    }

    private suspend fun act(call: suspend (NativeWallet) -> Any) = withContext(ioDispatcher) {
        val wallet = openWallet()
        PaykitRecordReadOwed.retrying(receive = { wallet.receive() }) { call(wallet) }
        notifyChanged()
    }

    private fun openWallet(): NativeWallet = wallet() ?: throw PaykitWalletClosedError()

    /** The wallet opened or closed: screens that show Allowances reload. */
    fun reload() {
        _reloads.tryEmit(Unit)
    }

    private fun notifyChanged() {
        _changes.tryEmit(Unit)
    }
}

sealed class PaykitAllowanceError(message: String) : AppError(message) {
    class UnsupportedTerms : PaykitAllowanceError("Allowance terms Bitkit can't show")
}
