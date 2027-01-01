package to.bitkit.services.paykit

import androidx.compose.runtime.Immutable
import com.synonym.paykit.AllowanceList
import com.synonym.paykit.AllowanceResume
import com.synonym.paykit.AllowanceRole
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceTerms
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.LimitPeriod
import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PerPaymentRange
import com.synonym.paykit.PeriodLimit
import com.synonym.paykit.ResumeOutcome
import com.synonym.paykit.ResumeUnavailable
import com.synonym.paykit.SentAllowance
import com.synonym.paykit.WalletException
import dagger.Lazy
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAllowanceLimits
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** Why automatic payments wait for the user, the reason to show first when Allowances have several. */
enum class PaykitAllowancePause {
    /** This wallet was restored from a backup that may be older than the end of an Allowance. */
    RESTORED_MAYBE_ENDED,

    /** This wallet was restored from a backup, or its account started again after the server lost it. */
    RESTORED,

    /** This wallet's records of what it paid under an Allowance are behind what it already used. */
    LEDGER_BEHIND,

    /** There is nothing the user can resume: Paykit offers no way to, or holds every payment. */
    UNAVAILABLE,
}

/** A paused Allowance as the screens show it, which is what the user says yes to by resuming it. */
class PaykitPausedAllowance internal constructor(
    internal val wallet: NativeWallet,
    internal val view: AllowanceView,
    /** What Paykit offered to go on with it; null when that couldn't be read. */
    internal val resume: AllowanceResume?,
) {
    val id: String get() = view.record.toHex()
}

/** The Allowances that pay again only once the user says so, and why, as one: the yes is for those shown with it. */
@Immutable
data class PaykitPausedAllowances(
    val reason: PaykitAllowancePause,
    val allowances: ImmutableList<PaykitPausedAllowance>,
)

/** The contacts noted as gone as a read of the feed began, see [PaykitWalletAllowances.onReading]. */
data class PaykitGoneContacts(
    /** Since when, by public key. */
    val atMs: Map<String, Long> = emptyMap(),
    /** How many Allowances this wallet had begun to propose by then. */
    val proposals: Long = 0L,
)

/** Allowances on the open Paykit wallet, and what this wallet keeps of them. */
@Suppress("TooManyFunctions")
@Singleton
class PaykitWalletAllowances internal constructor(
    private val wallet: () -> NativeWallet?,
    private val journal: PaykitAllowanceJournal,
    private val walletBackup: PaykitWalletBackupStore,
    private val ioDispatcher: CoroutineDispatcher,
    /** Whether Allowances are on, see `SettingsStore.areAllowancesEnabled`. */
    private val isEnabled: Flow<Boolean>,
    /** Reads the feed, also on while it has more. */
    private val receive: suspend (NativeWallet) -> Unit = { it.receive() },
    /** Whether a read of the feed since the wallet opened, and since [onUnlisted], brought all it did itself. */
    private val wasReadWhole: (NativeWallet) -> Boolean = { true },
    /** A proposal ended that may be on its way without Paykit listing it. */
    private val onUnlisted: () -> Unit = {},
    /** The one-time requests a contact made so far. */
    private val requestsOf: suspend (String) -> List<PaykitIncomingRequest> = { emptyList() },
    /** This wallet changed an Allowance, which Paykit's own store holds. */
    private val onStoreChanged: () -> Unit = {},
    /** The user changed an Allowance, so what goes out for that waits for no payment under one. */
    private val onChangedByUser: () -> Unit = {},
    /**
     * A call failed that can have left a message for a contact all the same. The feed is read again now, unless the
     * call is one that it makes again itself.
     */
    private val onMessageLeft: (readsNow: Boolean) -> Unit = {},
    /** Whether a wallet that is closed now still opens for the signed-in identity. */
    private val isWalletExpected: suspend () -> Boolean = { false },
    /** The user ends the Allowance with this ID, so a payment under it that is being prepared stops. */
    private val onEnding: (String) -> Unit = {},
    /** Paykit answered what the user did about the Allowance with this ID. */
    private val onAnswered: suspend (String) -> Unit = {},
    /**
     * Counts what Paykit writes to its store. Without a count each ask is new. The list can also change without a
     * write, but only in what Bitkit doesn't go by in a shared one: `blocked`, `resumeNeeded` for a payment method
     * whose history survives a restore, and whether an Allowance with an end date still has to be confirmed.
     */
    private val storeWrites: () -> Long = AtomicLong()::incrementAndGet,
) {
    companion object {
        private const val TAG = "PaykitWalletAllowances"

        /** Bitkit's monthly limits count per UTC calendar month, from this anchor. */
        const val MONTH_ANCHOR = "2025-01-01T00:00:00Z"
        private const val MONTH = "month"
        private const val NOT_RESUMED = "allowance_not_resumed_after_restore"
        private const val HELD = "allowance_execution_held"
        private const val ALREADY_ACCEPTED = "already_accepted"

        /** Why Paykit offers no resume where only a new Allowance pays again, see [canGoOn]. */
        private val NEEDS_NEW_ONE = setOf(
            ResumeUnavailable.NO_EXECUTOR_STATE,
            ResumeUnavailable.PROVIDER_LOSS,
            ResumeUnavailable.GRANT_CHANGED,
            ResumeUnavailable.LEDGER_NOT_ACCEPTED,
        )

        /** Nothing is left to end of an Allowance Paykit lists as one of these. */
        private val OVER = setOf(AllowanceStatus.ENDED, AllowanceStatus.REJECTED, AllowanceStatus.CONFLICTED)

        /** Refusals of a proposal that say the contact takes no message from this identity; nothing went out. */
        private val RECIPIENT_REFUSALS =
            setOf("dispatch_not_admitted", "dispatch_quota_connect_requests", "counterparty_blocked")

        fun terms(perPaymentSats: ULong, monthlySats: ULong): AllowanceTerms {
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
        fun needsResume(view: AllowanceView): Boolean =
            isPayable(view) && !view.consented && !view.confirmationNeeded

        /** Accepted, and this wallet pays under it. One that isn't listed is never confirmed, resumed or paid under. */
        private fun isPayable(view: AllowanceView): Boolean =
            view.status == AllowanceStatus.ACCEPTED && PaykitAllowance.from(view)?.isAllower == true

        /**
         * Whether no wait lets this wallet pay under an Allowance whose executor answered [error]. An account that the
         * server lost can start again.
         */
        fun isNotResumed(error: Throwable): Boolean =
            error is WalletException.Permanent && !PaykitWalletService.isAccountUnknown(error) ||
                error.walletFailure()?.code() == NOT_RESUMED
    }

    @Inject
    constructor(
        walletService: Lazy<PaykitWalletService>,
        journal: PaykitAllowanceJournal,
        requests: Lazy<PaykitWalletRequests>,
        walletBackup: PaykitWalletBackupStore,
        settingsStore: SettingsStore,
        underWay: PaykitActionsUnderWay,
        store: PaykitWalletStore,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        wallet = { walletService.get().listedWallet },
        journal = journal,
        walletBackup = walletBackup,
        ioDispatcher = ioDispatcher,
        isEnabled = settingsStore.areAllowancesEnabled,
        receive = { requests.get().catchUp(it) },
        wasReadWhole = { requests.get().wasReadWhole(it) },
        onUnlisted = { requests.get().onProposalUnlisted() },
        requestsOf = { requests.get().requestsOf(it) },
        onStoreChanged = { walletService.get().onStoreChanged() },
        onChangedByUser = { requests.get().endAutomaticPayment() },
        onMessageLeft = { walletService.get().onMessageLeft(it) },
        isWalletExpected = { walletService.get().isWalletExpected() },
        onEnding = { requests.get().closeAllowance(it) },
        onAnswered = { underWay.onAnswered(PaykitActionsUnderWay.Subject.Allowance(it)) },
        storeWrites = store.writes::value,
    )

    private val scope = CoroutineScope(ioDispatcher + SupervisorJob())

    private val lock = Any()

    /** The Allowances whose executor doesn't resume, see [isNotResumed] and [canGoOn]: it isn't asked again. */
    private val notResumed = mutableSetOf<String>()

    /** For each Allowance the generation of the account in which its executor resumed, see [mayHaveStopped]. */
    private val resumedIn = mutableMapOf<String, ULong>()

    // How many proposals began so far, and how many are under way, which Paykit may not list yet. Under [lock].
    private var proposalsBegun = 0L
    private var proposalsUnderWay = 0

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val _reloads = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits when an Allowance changed, so screens that show them reload. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    /** [changes], and the wallet opening or closing, which changes no data: screens reload on either. */
    val updates: Flow<Unit> = merge(_changes, _reloads)

    private val _entries = MutableStateFlow<List<PaykitAllowance>?>(null)

    /** The Allowances as last read, null until the wallet that is open or still opens gave them; none without one. */
    val entries: StateFlow<List<PaykitAllowance>?> = _entries.asStateFlow()

    // The wallet [entries] were read from. A closed wallet or a failed read leaves a list that no wallet gave.
    private var readFrom: NativeWallet? = null

    // Whether the list read last wasn't complete, so that [entries] only show what there is.
    private var isIncomplete = false

    // Whether [entries] are those of a wallet that closed and opens again, which stay until it gives them anew.
    private var isKept = false

    private val _automaticPaymentPause = MutableStateFlow<PaykitPausedAllowances?>(null)

    /** The Allowances whose automatic payments wait for the user, as they were last read, null when none do. */
    val automaticPaymentPause: StateFlow<PaykitPausedAllowances?> = _automaticPaymentPause.asStateFlow()

    private val _hasLedgerAlarm = MutableStateFlow(false)

    /**
     * Whether the user's Pubky server returned records that contradict what this wallet wrote. Every new payment is
     * refused then, manual ones too, until support helps (host guide, "Allowances").
     */
    val hasLedgerAlarm: StateFlow<Boolean> = _hasLedgerAlarm.asStateFlow()

    // The offers announced since the app started: one whose mark couldn't be cleared is still announced once.
    private val announcedOffers = mutableSetOf<String>()

    private val _offersToAnnounce = MutableStateFlow<List<PaykitAllowance>>(emptyList())

    /** Offers accepted without asking that the user wasn't told about yet, until [markOffersAnnounced]. */
    val offersToAnnounce: StateFlow<List<PaykitAllowance>> = _offersToAnnounce.asStateFlow()

    // The last list with all this wallet can open, for who may get it again, see [list].
    @Volatile
    private var lastListed: Listed? = null

    // One read at a time, so one that read earlier never shows over one that read later.
    private val readMutex = Mutex()

    // Held while the limits of a proposal are kept, which a closing wallet waits for.
    private val limitsMutex = Mutex()

    // Held while what the user got to see is noted, which the next try goes by.
    private val shownMutex = Mutex()

    /** Reads the Allowances, which [entries] then shows. With [isShared] it can go by the last list, see [list]. */
    suspend fun allowances(isShared: Boolean = false): List<PaykitAllowance> =
        withContext(ioDispatcher) { read(openWallet(), isShared = isShared) }

    /** The Allowances as last read from the open wallet, read now when none were yet. */
    suspend fun current(): List<PaykitAllowance> = synchronized(lock) {
        _entries.value.takeIf { readFrom != null && readFrom === wallet() && !isIncomplete }
    } ?: allowances()

    /**
     * The Allowances [wallet] has right now. It is for a look that shows nothing: the last read can lack a new one.
     * With [isShared] it can go by the last list, see [list].
     */
    suspend fun listed(wallet: NativeWallet, isShared: Boolean = false): PaykitListedAllowances {
        val list = list(wallet, isShared).whole(wallet)
        val appId = ownAppId(list.entries, wallet)
        val kept = journal.load()
        val listed = list.entries.mapNotNull {
            PaykitAllowance.from(
                view = it,
                isPaused = isPaused(it),
                canPayHere = it.canPayHere(appId),
                isPaidByOtherApp = it.isPaidByOtherApp(appId),
            )?.let(kept::asLeft)
        }
        return PaykitListedAllowances(
            entries = listed,
            hasAll = list.leftOut == list.neverOpen,
            isWhole = list.leftOut == 0uL,
        )
    }

    /** The Allowances the open wallet has right now, also for a look that shows nothing. */
    suspend fun listed(): PaykitListedAllowances = withContext(ioDispatcher) { listed(openWallet()) }

    /** The ID of this wallet's app, null while no app pays under one of [views]. */
    private suspend fun ownAppId(views: List<AllowanceView>, wallet: NativeWallet): ByteArray? =
        if (views.any { it.executorAppId != null }) wallet.appId() else null

    private fun AllowanceView.isExecutor(appId: ByteArray?): Boolean =
        executorAppId == null || executorAppId.contentEquals(appId)

    private fun AllowanceView.canPayHere(appId: ByteArray?): Boolean =
        isExecutor(appId) && synchronized(lock) { record.toHex() !in notResumed }

    // With the contact as the payer, it is the contact's app.
    private fun AllowanceView.isPaidByOtherApp(appId: ByteArray?): Boolean =
        role == AllowanceRole.ALLOWER && !isExecutor(appId)

    private fun logReadFailure(error: Throwable) = error.logListRead(TAG) {
        Logger.warn("Failed to read allowances: '${PaykitWalletService.describe(error)}'", context = TAG)
    }

    /** Reads the Allowances again for the screens. */
    suspend fun refresh(): Result<Unit> = runSuspendCatching { allowances() }.map {}.onFailure {
        if (it !is PaykitWalletClosedError) logReadFailure(it)
        // A read that fails leaves what the wallet gave.
        val isExpected = it !is PaykitWalletClosedError || isWalletExpected()
        // They are still to come only while the wallet opens or reads its records; any other failure ends the loading.
        val isLoading = if (it is PaykitWalletClosedError) isExpected else it.isRecordsNotListed()
        synchronized(lock) {
            isKept = isKept && isExpected
            if (readFrom == null && !isKept) _entries.update { if (isLoading) null else emptyList() }
        }
    }

    /** What [wallet] listed once its store had [writes]. */
    private class Listed(val wallet: NativeWallet, val writes: Long, val list: AllowanceList)

    /**
     * What Paykit lists. With [isShared] it is the last list again while nothing was written to its store since, see
     * [storeWrites]. A look that decides about a payment for good, or goes by requests read just before, always asks
     * for a new one, which others then get again.
     */
    private suspend fun list(wallet: NativeWallet, isShared: Boolean): AllowanceList {
        if (isShared && stillListed(wallet) != null) {
            // The wallet makes one call at a time: once it answers this short one, none from before can still write.
            wallet.ledgerAlarm()
            stillListed(wallet)?.let { return it }
        }
        // Counted before the read, so what is written during it makes the list out of date.
        val writes = storeWrites()
        return wallet.allowances().also {
            if (it.complete && it.leftOut == it.neverOpen) lastListed = Listed(wallet, writes, it)
        }
    }

    private fun stillListed(wallet: NativeWallet): AllowanceList? =
        lastListed?.takeIf { it.wallet === wallet && it.writes == storeWrites() }?.list

    private suspend fun read(
        wallet: NativeWallet,
        gone: PaykitGoneContacts = PaykitGoneContacts(),
        isShared: Boolean = false,
        onViews: (List<AllowanceView>) -> Unit = {},
    ): List<PaykitAllowance> = readMutex.withLock {
        val list = list(wallet, isShared).also { onViews(it.entries) }
        val appId = ownAppId(list.entries, wallet)
        val paused = if (list.complete) paused(list.entries, wallet) else emptyList()
        publish(wallet, list, paused, appId, pickedLimits(list.entries, wallet), gone).also { list.whole(wallet) }
    }

    /** The dollar limits the user picked, by Allowance. Without them the screens show the sats at today's rate. */
    private suspend fun pickedLimits(
        views: List<AllowanceView>,
        wallet: NativeWallet,
    ): Map<String, PaykitAllowanceLimits> {
        if (views.isEmpty()) return emptyMap()
        return runSuspendCatching { walletBackup.load().allowanceLimits(wallet.identity()) }.getOrElse {
            Logger.warn("Failed to read the picked limits: '${PaykitWalletService.describe(it)}'", context = TAG)
            emptyMap()
        }
    }

    private fun publish(
        from: NativeWallet,
        list: AllowanceList,
        paused: List<PaykitPausedAllowance>,
        appId: ByteArray?,
        limits: Map<String, PaykitAllowanceLimits>,
        gone: PaykitGoneContacts,
    ): List<PaykitAllowance> = synchronized(lock) {
        val kept = journal.load()
        val listed = list.entries.mapNotNull {
            val id = it.record.toHex()
            PaykitAllowance.from(
                view = it,
                limits = limits[id],
                isPaused = isPaused(it),
                canPayHere = it.canPayHere(appId),
                isPaidByOtherApp = it.isPaidByOtherApp(appId),
            )
        }
        // A wallet closed or replaced during the read shows nothing of the identity before.
        if (wallet() !== from) return listed
        if (list.complete && list.leftOut == 0uL) forgetGone(from, gone, except = list.entries)
        // One left out, or missing from a list that isn't complete, hasn't ended: it stays as last read, and pays
        // nothing until Paykit lists it again.
        val ids = list.entries.map { it.record.toHex() }.toSet()
        val canLackSome = list.leftOut > 0uL && readFrom === from || !list.complete && (readFrom === from || isKept)
        val unread = _entries.value.orEmpty().takeIf { canLackSome }.orEmpty()
            .filter { it.id !in ids }.map { it.copy(isReadyToPay = false) }
        val allowances = (listed + unread).map(kept::asLeft)
        // They are still to come.
        if (!list.complete && allowances.isEmpty()) return allowances
        _entries.update { allowances }
        readFrom = from
        isIncomplete = !list.complete
        // Neither what waits for the user nor what they are told is decided by it.
        if (isIncomplete) return allowances
        val unannounced = kept.unannouncedOffers - announcedOffers
        _offersToAnnounce.update {
            allowances.filter { it.id in unannounced && it.lifecycle == AllowanceStatus.ACCEPTED }
        }
        // One Paykit can't open right now stays paused as it was read last.
        val unreadIds = unread.map { it.id }.toSet()
        _automaticPaymentPause.update { last ->
            val all = paused + last?.allowances.orEmpty()
                .filter { it.wallet === from && it.view.record.toHex() in unreadIds }
            // There is nothing to resume of one the user ended.
            val open = all.filter { it.id !in kept.endingAllowances }
            // The user resumes all of them at once, so one that can be resumed decides what shows.
            open.minOfOrNull(::reason)?.let { PaykitPausedAllowances(it, open.toImmutableList()) }
        }
        allowances
    }

    /**
     * A read of the feed begins: the contacts noted as gone by now, for [afterReceive]. None while a proposal is under
     * way, as this read may not bring it.
     */
    fun onReading(): PaykitGoneContacts = synchronized(lock) {
        PaykitGoneContacts(if (proposalsUnderWay > 0) emptyMap() else journal.load().goneAtMs, proposalsBegun)
    }

    /**
     * Without an Allowance, nothing starts anew once a contact who was [gone] is back. One gone again since stays, and
     * so do all once one was proposed since the read began: the list may lack it, also after a later read began.
     */
    private fun forgetGone(from: NativeWallet, gone: PaykitGoneContacts, except: List<AllowanceView>) {
        if (gone.atMs.isEmpty() || gone.proposals != proposalsBegun) return
        val contacts = except.mapNotNull { PubkyPublicKeyFormat.fromBytes(it.counterparty) }.toSet()
        runCatching {
            journal.update({ wallet() === from }) { kept ->
                kept.copy(goneAtMs = kept.goneAtMs.filter { (key, atMs) -> key in contacts || gone.atMs[key] != atMs })
            }
        }.onFailure { Logger.warn("Failed to forget contacts who were gone", it, context = TAG) }
    }

    /** Whether this wallet pays under [view] only once the user says so again. */
    private fun isPaused(view: AllowanceView): Boolean =
        isPayable(view) && (view.confirmationNeeded || view.resumeNeeded)

    private suspend fun paused(views: List<AllowanceView>, wallet: NativeWallet): List<PaykitPausedAllowance> =
        views.filter(::isPaused).map { view ->
            // One that can't be checked now may still be resumed.
            PaykitPausedAllowance(wallet, view, runSuspendCatching { wallet.allowanceResume(view.record) }.getOrNull())
        }

    private fun reason(paused: PaykitPausedAllowance): PaykitAllowancePause = when {
        paused.resume is AllowanceResume.NotOffered && !paused.resume.isHeldByAllowance(paused.view) ->
            PaykitAllowancePause.UNAVAILABLE

        mayHaveEndedSinceBackup(paused) -> PaykitAllowancePause.RESTORED_MAYBE_ENDED
        paused.view.resumeNeeded -> PaykitAllowancePause.RESTORED
        else -> PaykitAllowancePause.LEDGER_BEHIND
    }

    /**
     * Whether resuming could bring back an Allowance that was ended after the backup. Resuming one from before a loss
     * of the account can confirm it too, but only after a restore does its view ask for that by itself.
     */
    private fun mayHaveEndedSinceBackup(paused: PaykitPausedAllowance): Boolean =
        paused.view.confirmationNeeded && (paused.resume as? AllowanceResume.Offered)?.offer?.confirmsAllowance == true

    private fun AllowanceResume.isHeldByAllowance(view: AllowanceView): Boolean =
        this is AllowanceResume.NotOffered && reason == ResumeUnavailable.NOT_HELD && view.confirmationNeeded

    /**
     * The user confirmed the counterparty, the limits and that this wallet pays under them, having [seen] the
     * Allowances with these IDs. None goes out while the wallet has another one for the contact, so the user can try
     * again after an error that leaves open whether this one did: it fails with [PaykitAllowanceError.AlreadySet] then.
     * Returns the ID of the new Allowance. Either one is found again by the next try until [onShown].
     */
    suspend fun propose(
        publicKey: String,
        terms: AllowanceTerms,
        limits: PaykitAllowanceLimits,
        seen: List<String> = emptyList(),
    ): Result<String> = act { wallet ->
        val peer = PubkyPublicKeyFormat.toBytes(publicKey) ?: throw PaykitAllowanceError.Unavailable
        val key = tryKey(wallet, peer)
        val open = shownMutex.withLock { journal.read().openTries[key] }
        val current = PaykitAllowanceTry.of(open?.seen ?: seen, terms, limits)
        findEarlierProposal(publicKey, wallet, open ?: current, isRepeated = open != null)?.let {
            val id = it.allowance.id
            val attempt = when {
                // One that didn't come of a try before was set elsewhere, so what is picked now isn't for it.
                open == null -> current.copy(limits = null, allowanceId = id)
                it.isOfTry -> open.copy(allowanceId = id)
                else -> open
            }
            changeTry(key, wallet) { attempt }
            if (it.isOfTry) attempt.limits?.let { limits -> keepLimits(id, limits, wallet) }
            // Its details show what is listed.
            refresh()
            throw PaykitAllowanceError.AlreadySet(id)
        }
        // First, as the app can end before the answer. What fails here fails the proposal, so none goes out that the
        // next try wouldn't look for.
        changeTry(key, wallet) { current }
        val sent = runSuspendCatching {
            proposing {
                sendingForUser(wallet, isRepeated = { PaykitWalletService.hadNoAnswer(it) }) {
                    wallet.proposeExecutableAllowance(peer, terms, true)
                }
            }
        }.getOrElse {
            if (!mayGoOut(it)) {
                noteTry(key, wallet) { open }
                throw it
            }
            // After no answer a read would wait as long for the server again, and a closed wallet reads nothing, so the
            // next try makes it.
            if (PaykitWalletService.hadNoAnswer(it) || it is WalletException.Closed) throw it
            val description = PaykitWalletService.describe(it)
            Logger.warn("Failed to tell whether an allowance went out: '$description'", context = TAG)
            // Any other one leaves open whether this one went out.
            val listed = runSuspendCatching { findEarlierProposal(publicKey, wallet, current, isRepeated = true) }
                .getOrNull()?.takeIf { earlier -> earlier.isOfTry }?.allowance ?: throw it
            noteTry(key, wallet) { current.copy(allowanceId = listed.id) }
            keepLimits(listed.id, limits, wallet)
            return@act listed.id
        }
        val id = sent.record.toHex()
        noteTry(key, wallet) { current.copy(allowanceId = id) }
        // One Paykit keeps is sent by the next read of the feed, and by no pass before that.
        if (sent.delivery is MessageDelivery.Kept) onMessageLeft(true)
        keepLimits(id, limits, wallet)
        id
    }

    private suspend fun tryKey(wallet: NativeWallet, peer: ByteArray): String =
        "${wallet.identity().toHex()}/${peer.toHex()}"

    // Only while [wallet] is open.
    private fun changeTry(
        key: String,
        wallet: NativeWallet,
        change: (PaykitAllowanceTry?) -> PaykitAllowanceTry?,
    ) {
        journal.update({ this.wallet() === wallet }) {
            val attempt = change(it.openTries[key])
            it.copy(openTries = if (attempt == null) it.openTries - key else it.openTries + (key to attempt))
        }
    }

    // As [changeTry], where a failure only has the next try look for more than it needs to.
    private fun noteTry(
        key: String,
        wallet: NativeWallet,
        change: (PaykitAllowanceTry?) -> PaykitAllowanceTry?,
    ) {
        runCatching { changeTry(key, wallet, change) }.onFailure {
            Logger.warn("Failed to keep how a try to set an allowance ended", it, context = TAG)
        }
    }

    // Returns whether the Allowance has limits now, those it had before these. The proposal went out, so a failure to
    // keep them never fails it.
    private suspend fun keepLimits(id: String, limits: PaykitAllowanceLimits, wallet: NativeWallet): Boolean =
        runSuspendCatching {
            limitsMutex.withLock {
                // A closed wallet names no identity, so its limits never reach the next wallet's backup.
                val identity = wallet.identity()
                walletBackup.update {
                    if (id in it.allowanceLimits(identity)) it else it.withAllowanceLimits(identity, id, limits)
                }
            }
        }.onFailure {
            val description = PaykitWalletService.describe(it)
            Logger.warn("Failed to keep the limits of an allowance: '$description'", context = TAG)
        }.isSuccess

    /**
     * The user got to see the Allowance with [id] for the contact with [publicKey], a new one or one there was already,
     * so from now on they can set another one beside it. While nothing else has the limits of its try, that one stays.
     * So does one that doesn't know its Allowance, unless this is another one: the next try finds what came of it.
     */
    fun onShown(publicKey: String, id: String) {
        val peer = PubkyPublicKeyFormat.toBytes(publicKey) ?: return
        val wallet = wallet() ?: return
        // Its turn comes before that of a try made from now on.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            shownMutex.withLock { withContext(ioDispatcher) { noteShown(peer, id, wallet) } }
        }
    }

    private suspend fun noteShown(peer: ByteArray, id: String, wallet: NativeWallet) {
        val key = runSuspendCatching { tryKey(wallet, peer) }.getOrNull() ?: return
        val attempt = runCatching { journal.read().openTries[key] }.onFailure {
            Logger.warn("Failed to read the try of an allowance that was shown", it, context = TAG)
        }.getOrNull() ?: return
        val isAnother = _entries.value?.firstOrNull { it.id == id }?.let { !attempt.isOf(it) } == true
        if (attempt.allowanceId == null && !isAnother) return
        val limits = attempt.limits?.takeIf { attempt.allowanceId == id }
        if (limits != null && !keepLimits(id, limits, wallet)) return
        noteTry(key, wallet) { it?.afterShown(id) }
    }

    /**
     * Whether a call that failed can go out all the same. Paykit can't tell of a store that failed whether it kept the
     * call there, nor how far one got that its closing wallet cut off.
     */
    private fun mayGoOut(error: Throwable): Boolean =
        error.leavesMessage() || error is WalletException.Storage || error is WalletException.Closed

    /**
     * An Allowance for the contact with [publicKey] that this wallet proposed before and that isn't among those the
     * user had seen at the [attempt], the one of that try first: Paykit can have kept it when the app ended or its call
     * failed, and lists it once a read of the feed sent it. A second one would let the contact take up to twice the
     * limits. Fails without one while the feed wasn't read whole since then, or the list lacks some that Paykit may
     * still read, as there can still be one. Where the try [isRepeated], the one it set can also be among those that
     * Paykit can't use before their record is written again, so the list may lack none then, unless it has that one.
     */
    private suspend fun findEarlierProposal(
        publicKey: String,
        wallet: NativeWallet,
        attempt: PaykitAllowanceTry,
        isRepeated: Boolean,
    ): EarlierProposal? {
        val failure = if (wasReadWhole(wallet)) null else runSuspendCatching { receive(wallet) }.exceptionOrNull()
        val isWhole = wasReadWhole(wallet)
        // Also after a read that failed, which can have brought it.
        val listed = listed(wallet)
        val unseen = listed.entries.filter {
            it.isAllower && it.canEnd && it.id !in attempt.seen &&
                PubkyPublicKeyFormat.matches(it.counterparty, publicKey)
        }
        // Without its ID it is told by its limits, which an older one that the list lacked before can have too.
        val ofTry = unseen.firstOrNull(attempt::isOf)
            ?.takeIf { attempt.allowanceId != null || isWhole && listed.isWhole }
        val earlier = ofTry ?: unseen.firstOrNull()
        val hasTry = listed.entries.any { it.id == attempt.allowanceId }
        val hasAll = if (isRepeated && !hasTry) listed.isWhole else listed.hasAll
        if (earlier == null && !(isWhole && hasAll)) throw failure ?: PaykitAllowanceError.Unavailable
        return earlier?.let { EarlierProposal(it, isOfTry = ofTry != null) }
    }

    /** An open Allowance that the user hadn't seen at a try to set one, and whether it is known to be that try's. */
    private class EarlierProposal(val allowance: PaykitAllowance, val isOfTry: Boolean)

    private suspend fun proposing(propose: suspend () -> SentAllowance): SentAllowance {
        synchronized(lock) {
            proposalsBegun++
            proposalsUnderWay++
        }
        var isUnlisted = true
        return try {
            propose().also { isUnlisted = it.delivery is MessageDelivery.Kept }
        } catch (error: WalletException) {
            isUnlisted = mayGoOut(error)
            throw error
        } finally {
            // Until a read of the feed from now on tells, one that Paykit kept, or may have, can be on its way.
            if (isUnlisted) onUnlisted()
            synchronized(lock) { proposalsUnderWay-- }
        }
    }

    /** Waits until the limits of a proposal under way are kept; a closed wallet has none kept after that. */
    suspend fun awaitLimits() = limitsMutex.withLock {}

    /** Accepting as the payer lets this wallet pay under it, on the user's yes. */
    suspend fun accept(id: String): Result<Unit> = act { wallet ->
        val allowance = entry(id, wallet) { it.isAnswerable }
        if (allowance.isAllower) {
            // What is open stays the user's or another Allowance's, also what Paykit can't list as this one starts. The
            // Allowances are read after it, as one can have come with what it covers since they were last read.
            val earlier = requestsOf(allowance.counterparty)
            val listed = read(wallet)
            journal.update({ this.wallet() === wallet }) { it.withStored(earlier, listed) }
            accepting(wallet) { wallet.acceptExecutableAllowance(id.fromHex(), true) }
        } else {
            accepting(wallet) { wallet.acceptAllowance(id.fromHex()) }
        }
        onAnswered(id)
    }

    // The answer to an earlier yes can be lost, or come long after its sheet closed. The row still asks until the feed
    // is read, so a second yes is one to what is accepted by then.
    private suspend fun accepting(wallet: NativeWallet, call: suspend () -> Unit) = sendingForUser(wallet) {
        runSuspendCatching { call() }.onFailure { if (it.walletFailure()?.code() != ALREADY_ACCEPTED) throw it }
    }

    suspend fun reject(id: String): Result<Unit> = act { wallet ->
        entry(id, wallet) { it.isAnswerable }
        sendingForUser(wallet) { wallet.rejectAllowance(id.fromHex()) }
        onAnswered(id)
    }

    /**
     * Ends the Allowance, or withdraws it before the contact answered. It pays nothing from now on, whenever that goes
     * out: it is kept first, and [afterReceive] ends it again for as long as Paykit lists it as open. So a call without
     * an answer, or that was cut off, is no failure, unless another app of the identity pays: that one still can until
     * the end reaches the server, so the user can end it again meanwhile. After one that failed for good the Allowance
     * stands, unless an earlier one may have gone out, but starts anew.
     */
    suspend fun end(id: String): Result<Unit> = act { wallet ->
        val allowance = entry(id, wallet) { it.canEnd }
        // An earlier end that may have gone out stays noted, also while it can't be read whether there is one.
        var isEnding = true
        val isKept = keepEnding(wallet) {
            isEnding = id in it.endingAllowances
            it.copy(endingAllowances = it.endingAllowances + id)
        }
        onEnding(id)
        runSuspendCatching {
            sendingForUser(wallet) { wallet.endAllowance(id.fromHex()) }
        }.onFailure { error ->
            if (!mayGoOut(error)) {
                keepEnding(wallet) {
                    val ending = if (isEnding) it.endingAllowances else it.endingAllowances - id
                    it.copy(endingAllowances = ending).withStopped(setOf(id))
                }
            } else if (isKept && !allowance.isPaidByOtherApp) {
                Logger.warn("Failed to end an allowance: '${PaykitWalletService.describe(error)}'", context = TAG)
                if (isEndRecorded(id, wallet)) onAnswered(id)
                return@act
            }
        }.getOrThrow()
        val isOwnOffer = allowance.isProposedByMe && allowance.acceptedAtMs == null
        if (isEndRecorded(id, wallet, goesOnceOver = isOwnOffer)) onAnswered(id)
        // Paykit can have kept it, and sends it with the next read of the feed.
        onMessageLeft(true)
    }

    // Only the list says so: Paykit also answers once it kept an end, and one it gave no answer to can be recorded. An
    // Allowance that [goesOnceOver], as an own offer that was taken back, isn't listed any more then.
    private suspend fun isEndRecorded(
        id: String,
        wallet: NativeWallet,
        goesOnceOver: Boolean = false,
    ): Boolean = runSuspendCatching {
        val list = wallet.allowances()
        val view = list.entries.firstOrNull { it.record.toHex() == id }
        if (view != null) return@runSuspendCatching view.status == AllowanceStatus.ENDED && !view.endNotRecorded
        goesOnceOver && list.complete && list.leftOut == 0uL
    }.getOrElse {
        Logger.warn("Failed to look up an end: '${PaykitWalletService.describe(it)}'", context = TAG)
        false
    }

    /** Whether it is kept. */
    private fun keepEnding(wallet: NativeWallet, change: (PaykitAllowanceState) -> PaykitAllowanceState): Boolean =
        runCatching { journal.update({ this.wallet() === wallet }, change) }.onFailure {
            Logger.warn("Failed to keep which allowances the user ended", it, context = TAG)
        }.isSuccess

    /**
     * Ends the Allowances again that the user ended and [views] still list as open, as after a call that never went
     * out. One that isn't listed can still come. Returns all the user ended, none of which is resumed: while that can't
     * be read, all of [views].
     */
    private suspend fun endAgain(views: List<AllowanceView>, wallet: NativeWallet): Set<String> {
        val ending = runCatching { journal.read().endingAllowances }.getOrElse { error ->
            Logger.warn("Failed to read which allowances the user ended", error, context = TAG)
            return views.map { it.record.toHex() }.toSet()
        }
        if (ending.isEmpty()) return emptySet()
        val listed = views.filter { it.record.toHex() in ending }
        val over = listed.filter { it.status in OVER }.map { it.record.toHex() }.toSet()
        if (over.isNotEmpty()) keepEnding(wallet) { it.copy(endingAllowances = it.endingAllowances - over) }
        listed.filter { PaykitAllowance.from(it)?.canEnd == true }.forEach { view ->
            runSuspendCatching { sending(isRepeated = { true }) { wallet.endAllowance(view.record) } }.onFailure {
                Logger.warn("Failed to end an allowance again: '${PaykitWalletService.describe(it)}'", context = TAG)
            }
        }
        return ending
    }

    /**
     * The user's yes to pay automatically again under every one of the [paused] Allowances they saw, as it was then.
     * One that can't go on never keeps the others from it.
     */
    suspend fun resumeAutomaticPayments(paused: List<PaykitPausedAllowance>): Result<Unit> = act { wallet ->
        if (paused.any { it.wallet !== wallet }) throw PaykitWalletClosedError()
        // Each of them starts to pay anew, so the requests that came until now stay the user's.
        val ids = paused.map { it.view.record.toHex() }.toSet()
        runCatching { journal.update({ this.wallet() === wallet }) { it.withStopped(ids) } }.onFailure {
            Logger.warn("Failed to keep that allowances start to pay anew", it, context = TAG)
            throw PaykitAllowanceError.Unavailable
        }
        val failures = paused.mapNotNull { allowance ->
            runSuspendCatching {
                // The user can have signed out, or ended it since they saw it, also while another one resumed.
                if (this.wallet() !== wallet) throw PaykitWalletClosedError()
                if (isEnding(allowance.view.record.toHex())) return@runSuspendCatching
                // A confirmed executor may resume again.
                if (resume(allowance)) synchronized(lock) { notResumed.remove(allowance.view.record.toHex()) }
            }.exceptionOrNull()
        }
        failures.firstOrNull()?.let { throw it }
    }

    private fun isEnding(id: String): Boolean =
        runCatching { id in journal.read().endingAllowances }.getOrElse {
            Logger.warn("Failed to read which allowances the user ended", it, context = TAG)
            throw PaykitAllowanceError.Unavailable
        }

    /** Whether it resumed. One that changed or can't resume stays paused, and shows as it is now after this. */
    private suspend fun resume(paused: PaykitPausedAllowance): Boolean {
        val wallet = paused.wallet
        val resume = paused.resume
        // The user saw nothing of it to say yes to. It is checked again, which throws what keeps it from that.
        if (resume == null) wallet.allowanceResume(paused.view.record)
        val isResumed = when {
            resume is AllowanceResume.Offered ->
                sendingForUser(wallet) {
                    wallet.confirmAllowanceResume(resume.offer.token, true)
                } is ResumeOutcome.Resumed

            // Paykit doesn't end this one.
            resume?.isHeldByAllowance(paused.view) == true -> {
                sending { wallet.confirmAllowanceExecutor(paused.view.hold, true) }
                onChangedByUser()
                true
            }

            else -> false
        }
        Logger.info(
            if (isResumed) "Resumed an allowance" else "Didn't resume an allowance that changed or can't resume",
            context = TAG,
        )
        return isResumed
    }

    // As [wallet] has it right now, as the screen can show one it lacks since. Fails while the list isn't complete:
    // Paykit changes none then, so nothing here is to change for it either.
    private suspend fun entry(
        id: String,
        wallet: NativeWallet,
        isAllowed: (PaykitAllowance) -> Boolean,
    ): PaykitAllowance = listed(wallet).entries.firstOrNull { it.id == id && isAllowed(it) }
        ?: throw PaykitAllowanceError.Unavailable

    /** A sign-out or wipe ends this identity's Allowances on the device: what was held for them goes. */
    fun reset() {
        synchronized(lock) {
            notResumed.clear()
            resumedIn.clear()
        }
        reload(isExpected = false, keepsEntries = false)
    }

    /**
     * After each `receive`: ends again what the user ended, see [end], accepts the offers of contacts that want to pay
     * this wallet, and resumes the executor of each accepted Allowance this wallet can pay under, until it answers. One
     * that doesn't resume, see [isNotResumed] and [canGoOn], stops; any other failure goes again after the next
     * `receive`. [generation] is the account's, and null until the wallet accounted for the payments from before it.
     * [isAtEnd] tells whether that `receive` left nothing to read. [gone] are the contacts noted as gone before it, see
     * [onReading], and none unless it brought all there is. The list can lack an Allowance until then, as one whose
     * proposal got no answer.
     */
    suspend fun afterReceive(
        wallet: NativeWallet,
        generation: ULong? = null,
        isAtEnd: Boolean = true,
        gone: PaykitGoneContacts = PaykitGoneContacts(),
    ) {
        var views = emptyList<AllowanceView>()
        val allowances = runSuspendCatching { read(wallet, gone, isShared = true) { views = it } }.getOrElse {
            logReadFailure(it)
            return
        }
        val payable = allowances.filter { it.canPayHere }.map { it.id }.toSet() - endAgain(views, wallet)
        val waiting = views.filter {
            it.record.toHex() in payable && !it.resumeNeeded && (needsResume(it) || mayHaveStopped(it, generation))
        }
        var hasAnswered = false
        waiting.forEach { view ->
            val id = view.record.toHex()
            runSuspendCatching {
                // As for a yes of the user's, see [resumeAutomaticPayments].
                if (this.wallet() !== wallet || isEnding(id)) return@runSuspendCatching
                sending(isRepeated = { true }) { wallet.resumeAllowanceExecutor(view.record) }
                if (generation != null) synchronized(lock) { resumedIn[id] = generation }
                hasAnswered = true
            }.onFailure {
                if (isNotResumed(it) || (isAtEnd && !canGoOn(view, it, wallet))) {
                    synchronized(lock) { notResumed.add(id) }
                    hasAnswered = true
                }
                Logger.warn("Failed to resume allowance executor: '${PaykitWalletService.describe(it)}'", context = TAG)
            }
        }
        // A setting that can't be read now leaves the offers to the next `receive`, and the rest of this one goes on.
        val acceptsOffers = runSuspendCatching { isEnabled.first() }.getOrElse {
            Logger.warn("Failed to read whether allowances are on", it, context = TAG)
            false
        }
        val offers = if (acceptsOffers) allowances.filter { it.isOfferFromAllower } else emptyList()
        offers.forEach { acceptOffer(it, wallet) }
        if (hasAnswered || offers.isNotEmpty()) refresh()
        notifyChanged()
    }

    /**
     * Whether a later read may still let this wallet pay under [view], whose executor answered [error]. Something
     * passing can hold it, as right after its acceptance. But only a restore from a backup made before this app became
     * its executor leaves a record that names the app beside a store that knows nothing of it, which stays so.
     */
    private suspend fun canGoOn(view: AllowanceView, error: Throwable, wallet: NativeWallet): Boolean {
        if (view.executorAppId == null || error.walletFailure()?.code() != HELD) return true
        val resume = runSuspendCatching { wallet.allowanceResume(view.record) }.getOrNull()
        return resume !is AllowanceResume.NotOffered || resume.reason !in NEEDS_NEW_ONE
    }

    /**
     * Whether [view] may pay nothing any more since the account started again. Where the user can resume it the view
     * says so, but where Paykit offers no resume only its executor's answer does.
     */
    private fun mayHaveStopped(view: AllowanceView, generation: ULong?): Boolean =
        generation != null && generation > PaykitAccountLoss.FIRST_GENERATION &&
            isPayable(view) && view.consented && !view.confirmationNeeded &&
            synchronized(lock) { resumedIn[view.record.toHex()] != generation }

    /** One that fails stays unanswered and goes again after the next `receive`. */
    private suspend fun acceptOffer(offer: PaykitAllowance, wallet: NativeWallet) {
        // Marked before the accept, or one that goes through as the app stops would never be announced.
        runSuspendCatching {
            journal.update({ this.wallet() === wallet }) {
                it.copy(unannouncedOffers = it.unannouncedOffers + offer.id)
            }
            sending(isRepeated = { true }) { wallet.acceptAllowance(offer.id.fromHex()) }
        }.onFailure {
            Logger.warn("Failed to accept an allowance offer: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
    }

    /** The user was told about [offers], so they are never announced again. */
    fun markOffersAnnounced(offers: List<PaykitAllowance>) = synchronized(lock) {
        val ids = offers.map { it.id }.toSet()
        announcedOffers += ids
        _offersToAnnounce.update { pending -> pending.filterNot { it.id in ids } }
        val from = readFrom
        runCatching {
            journal.update({ from != null && wallet() === from }) {
                it.copy(unannouncedOffers = it.unannouncedOffers - ids)
            }
        }.onFailure { Logger.warn("Failed to keep that an allowance offer was announced", it, context = TAG) }
        Unit
    }

    /** Reads whether a ledger alarm stands. One that can't be read now leaves what is known. */
    suspend fun refreshLedgerAlarm(wallet: NativeWallet) {
        val alarm = runSuspendCatching { wallet.ledgerAlarm() }.getOrElse {
            Logger.warn("Failed to read the Paykit ledger alarm: '${PaykitWalletService.describe(it)}'", context = TAG)
            return
        }
        synchronized(lock) {
            if (this.wallet() !== wallet) return
            if (alarm != null && !_hasLedgerAlarm.value) {
                Logger.error("Received Paykit ledger alarm '$alarm'", context = TAG)
            }
            _hasLedgerAlarm.update { alarm != null }
        }
    }

    /**
     * Makes a [call] that can leave a message for a contact, and has that sent. After a failure the next read of the
     * feed has to finish it first. That read comes at once unless the call [isRepeated], by the feed or by the user.
     */
    private suspend fun <T> sending(isRepeated: (Throwable) -> Boolean = { false }, call: suspend () -> T): T =
        runSuspendCatching { call() }
            .onSuccess { onStoreChanged() }
            .onFailure { if (it.leavesMessage()) onMessageLeft(!isRepeated(it)) }
            .getOrThrow()

    /**
     * As [sending], for a call that the user made. It ends soon where the server gives no answer, see
     * [stopDispatchWaits], also once their sheet closed: they get to read sooner that nothing changed. Never for a call
     * that the wallet makes by itself.
     */
    private suspend fun <T> sendingForUser(
        wallet: NativeWallet,
        isRepeated: (Throwable) -> Boolean = { false },
        call: suspend () -> T,
    ): T = sending(isRepeated) {
        coroutineScope {
            val stops = launch { stopDispatchWaits { wallet.stopWaitingForDispatch() } }
            try {
                call()
            } finally {
                stops.cancel()
            }
        }.also { onChangedByUser() }
    }

    // Whatever the call did, the screens show the Allowances as they are after it. The user reads an error first, as
    // the list can wait for another call.
    private suspend fun <T> act(call: suspend (NativeWallet) -> T): Result<T> = withContext(ioDispatcher) {
        runSuspendCatching { call(openWallet()) }
            .recoverCatching {
                val isRecipientRefused = it.walletFailure()?.code() in RECIPIENT_REFUSALS
                throw if (isRecipientRefused) PaykitAllowanceError.ContactNotLinked else it
            }
            .onSuccess { showChange() }
            .onFailure {
                Logger.warn("Failed to change an allowance: '${PaykitWalletService.describe(it)}'", context = TAG)
                scope.launch { showChange() }
            }
    }

    private suspend fun showChange() {
        refresh()
        notifyChanged()
    }

    private fun openWallet(): NativeWallet = wallet() ?: throw PaykitWalletClosedError()

    /**
     * The wallet opened or closed: an open one is read again. What a closed one gave goes, though its Allowances stay
     * listed with [keepsEntries], as the same store opens again.
     */
    fun reload(keepsEntries: Boolean = false) = reload(isExpected = true, keepsEntries)

    private fun reload(isExpected: Boolean, keepsEntries: Boolean) {
        synchronized(lock) {
            if (wallet() == null) {
                isKept = keepsEntries && (isKept || readFrom != null)
                if (!isKept) _entries.update { if (isExpected) null else emptyList() }
                readFrom = null
                lastListed = null
                _offersToAnnounce.update { emptyList() }
                _automaticPaymentPause.update { null }
                _hasLedgerAlarm.update { false }
            }
        }
        _reloads.tryEmit(Unit)
    }

    private fun notifyChanged() {
        _changes.tryEmit(Unit)
    }
}
