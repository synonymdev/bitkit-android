package to.bitkit.services.paykit

import com.synonym.paykit.AllowanceResume
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceTerms
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.LimitPeriod
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PerPaymentRange
import com.synonym.paykit.PeriodLimit
import com.synonym.paykit.ResumeOutcome
import com.synonym.paykit.ResumeUnavailable
import com.synonym.paykit.WalletException
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAllowanceLimits
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/** Why automatic payments wait for the user, the reason to show first when Allowances have several. */
enum class PaykitAllowancePause {
    /** This wallet was restored from a backup that may be older than the end of an Allowance. */
    RESTORED_MAYBE_ENDED,

    /** This wallet was restored from a backup. */
    RESTORED,

    /** This wallet's records of what it paid under an Allowance are behind what it already used. */
    LEDGER_BEHIND,

    /** There is nothing the user can resume: Paykit offers no way to, or holds every payment. */
    UNAVAILABLE,
}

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
    private val receive: suspend (NativeWallet) -> Unit = { it.receive() },
    /** This wallet changed an Allowance itself, which Paykit's own store holds: its feed doesn't always tell. */
    private val onStoreChanged: () -> Unit = {},
) {
    companion object {
        private const val TAG = "PaykitWalletAllowances"

        /** Bitkit's monthly limits count per UTC calendar month, from this anchor. */
        const val MONTH_ANCHOR = "2025-01-01T00:00:00Z"
        private const val MONTH = "month"
        private val NOT_RESUMED = setOf("allowance_not_resumed", "allowance_not_resumed_after_restore")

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

        /** Whether no wait lets this wallet pay under an Allowance whose executor answered [error]. */
        fun isNotResumed(error: Throwable): Boolean =
            error is WalletException.Permanent || error.walletFailure()?.code() in NOT_RESUMED
    }

    @Inject
    constructor(
        walletService: Lazy<PaykitWalletService>,
        journal: PaykitAllowanceJournal,
        requests: Lazy<PaykitWalletRequests>,
        walletBackup: PaykitWalletBackupStore,
        storeBackups: PaykitStoreBackups,
        settingsStore: SettingsStore,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        wallet = { walletService.get().nativeWallet },
        journal = journal,
        walletBackup = walletBackup,
        ioDispatcher = ioDispatcher,
        isEnabled = settingsStore.areAllowancesEnabled,
        receive = { requests.get().readFeed(it) },
        onStoreChanged = storeBackups::onChanged,
    )

    private val lock = Any()

    /** The Allowances whose executor doesn't resume, see [isNotResumed]: it isn't asked again. */
    private val notResumed = mutableSetOf<String>()

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val _reloads = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits when an Allowance changed, so screens that show them reload. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    /** [changes], and the wallet opening or closing, which changes no data: screens reload on either. */
    val updates: Flow<Unit> = merge(_changes, _reloads)

    private val _entries = MutableStateFlow<List<PaykitAllowance>?>(null)

    /** The Allowances as last read, null until the first read; none while the wallet is closed. */
    val entries: StateFlow<List<PaykitAllowance>?> = _entries.asStateFlow()

    // The wallet [entries] were read from. A closed wallet or a failed read leaves a list that no wallet gave.
    private var readFrom: NativeWallet? = null

    private val _automaticPaymentPause = MutableStateFlow<PaykitAllowancePause?>(null)

    /** Why automatic payments wait for the user, null when they don't. */
    val automaticPaymentPause: StateFlow<PaykitAllowancePause?> = _automaticPaymentPause.asStateFlow()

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

    // One read at a time, so one that read earlier never shows over one that read later.
    private val readMutex = Mutex()

    // Held while the limits of a proposal are kept, which a closing wallet waits for.
    private val limitsMutex = Mutex()

    /** Reads the Allowances, which [entries] then shows. */
    suspend fun allowances(): List<PaykitAllowance> = withContext(ioDispatcher) { read(openWallet()) }

    /** The Allowances as last read from the open wallet, read now when none were yet. */
    suspend fun current(): List<PaykitAllowance> = synchronized(lock) {
        _entries.value.takeIf { readFrom != null && readFrom === wallet() }
    } ?: allowances()

    /** Reads the Allowances again for the screens. */
    suspend fun refresh(): Result<Unit> = runSuspendCatching { allowances() }.map {}.onFailure {
        if (it !is PaykitWalletClosedError) {
            Logger.warn("Failed to read allowances: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
        // A read that fails leaves what the screens show, or nothing when they show nothing yet.
        _entries.update { entries -> entries.orEmpty() }
    }

    private suspend fun read(
        wallet: NativeWallet,
        onViews: (List<AllowanceView>) -> Unit = {},
    ): List<PaykitAllowance> = readMutex.withLock {
        val views = wallet.allowances().also(onViews)
        val appId = if (views.any { it.executorAppId != null }) wallet.appId() else null
        publish(wallet, views, pause(views, wallet), appId, pickedLimits(views, wallet))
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
        views: List<AllowanceView>,
        pause: PaykitAllowancePause?,
        appId: ByteArray?,
        limits: Map<String, PaykitAllowanceLimits>,
    ): List<PaykitAllowance> = synchronized(lock) {
        val kept = journal.load()
        val allowances = views.mapNotNull {
            val id = it.record.toHex()
            val isExecutor = it.executorAppId == null || it.executorAppId.contentEquals(appId)
            PaykitAllowance.from(it, limits[id], isPaused(it), canPayHere = isExecutor && id !in notResumed)
        }
        // A wallet closed or replaced during the read shows nothing of the identity before.
        if (wallet() !== from) return allowances
        _entries.update { allowances }
        readFrom = from
        val unannounced = kept.unannouncedOffers - announcedOffers
        _offersToAnnounce.update {
            allowances.filter { it.id in unannounced && it.lifecycle == AllowanceStatus.ACCEPTED }
        }
        _automaticPaymentPause.update { pause }
        allowances
    }

    /** Whether this wallet pays under [view] only once the user says so again. */
    private fun isPaused(view: AllowanceView): Boolean =
        isPayable(view) && (view.confirmationNeeded || view.resumeNeeded)

    /** The user resumes all of them at once, so one that can be resumed decides what shows. */
    private suspend fun pause(views: List<AllowanceView>, wallet: NativeWallet): PaykitAllowancePause? =
        views.filter(::isPaused).map { view ->
            // One that can't be checked now may still be resumed.
            val resume = runSuspendCatching { wallet.allowanceResume(view.record) }.getOrNull()
            when {
                resume is AllowanceResume.NotOffered && !resume.isHeldByAllowance(view) ->
                    PaykitAllowancePause.UNAVAILABLE

                resume?.confirmsAllowance() == true -> PaykitAllowancePause.RESTORED_MAYBE_ENDED
                view.resumeNeeded -> PaykitAllowancePause.RESTORED
                else -> PaykitAllowancePause.LEDGER_BEHIND
            }
        }.minOrNull()

    /** Whether resuming could bring back an Allowance that was ended after the backup. */
    private fun AllowanceResume.confirmsAllowance(): Boolean =
        this is AllowanceResume.Offered && offer.confirmsAllowance

    private fun AllowanceResume.isHeldByAllowance(view: AllowanceView): Boolean =
        this is AllowanceResume.NotOffered && reason == ResumeUnavailable.NOT_HELD && view.confirmationNeeded

    /** The other side of each Allowance that runs or that this identity still offers. */
    suspend fun activeCounterparties(): Set<String> = allowances().filter { it.canEnd }.map { it.counterparty }.toSet()

    /** The user confirmed the counterparty, the limits and that this wallet pays under them. */
    suspend fun propose(
        publicKey: String,
        terms: AllowanceTerms,
        limits: PaykitAllowanceLimits,
    ): Result<Unit> = act { wallet ->
        val peer = PubkyPublicKeyFormat.toBytes(publicKey) ?: throw PaykitAllowanceError.Unavailable
        try {
            val sent = retrying(wallet) { wallet.proposeExecutableAllowance(peer, terms, true) }
            // The proposal went out, so a failure to keep its limits never fails it.
            runSuspendCatching {
                limitsMutex.withLock {
                    // A closed wallet names no identity, so its limits never reach the next wallet's backup.
                    val identity = wallet.identity()
                    walletBackup.update { it.withAllowanceLimits(identity, sent.record.toHex(), limits) }
                }
            }.onFailure {
                val description = PaykitWalletService.describe(it)
                Logger.warn("Failed to keep the limits of an allowance: '$description'", context = TAG)
            }
        } catch (error: WalletException.OutcomeUnknown) {
            // It may have gone out, or goes out with this read. Asking for it again could make a second one, so this
            // ends as a sent one does, and the list shows whether it is there.
            val description = PaykitWalletService.describe(error)
            Logger.warn("Failed to tell whether an allowance went out: '$description'", context = TAG)
            runSuspendCatching { receive(wallet) }.onFailure {
                Logger.warn("Failed to read Paykit: '${PaykitWalletService.describe(it)}'", context = TAG)
            }
        }
    }

    /** Waits until the limits of a proposal under way are kept; a closed wallet has none kept after that. */
    suspend fun awaitLimits() = limitsMutex.withLock {}

    /** Accepting as the payer lets this wallet pay under it, on the user's yes. */
    suspend fun accept(id: String): Result<Unit> = act { wallet ->
        val allowance = entry(id) { it.isAnswerable }
        retrying(wallet) {
            if (allowance.isAllower) {
                wallet.acceptExecutableAllowance(id.fromHex(), true)
            } else {
                wallet.acceptAllowance(id.fromHex())
            }
        }
    }

    suspend fun reject(id: String): Result<Unit> = act { wallet ->
        entry(id) { it.isAnswerable }
        retrying(wallet) { wallet.rejectAllowance(id.fromHex()) }
    }

    suspend fun end(id: String): Result<Unit> = act { wallet ->
        entry(id) { it.canEnd }
        retrying(wallet) { wallet.endAllowance(id.fromHex()) }
    }

    /**
     * The user's yes to pay automatically again under every Allowance that waits for it. One that can't go on never
     * keeps the others from it.
     */
    suspend fun resumeAutomaticPayments(): Result<Unit> = act { wallet ->
        val failures = wallet.allowances().filter(::isPaused).mapNotNull { view ->
            runSuspendCatching {
                resume(view, wallet)
                // A confirmed executor may resume again.
                synchronized(lock) { notResumed.remove(view.record.toHex()) }
            }.exceptionOrNull()
        }
        failures.firstOrNull()?.let {
            // The others were resumed.
            onStoreChanged()
            throw it
        }
    }

    private suspend fun resume(view: AllowanceView, wallet: NativeWallet) {
        val resume = wallet.allowanceResume(view.record)
        val isEndShown = _automaticPaymentPause.value == PaykitAllowancePause.RESTORED_MAYBE_ENDED
        when {
            // The user wasn't told yet that it may have ended, which shows with the read after this.
            resume.confirmsAllowance() && !isEndShown ->
                Logger.info("Didn't resume an allowance that may have ended", context = TAG)

            // One that changed stays paused, so the user can resume it as it is now.
            resume is AllowanceResume.Offered -> when (wallet.confirmAllowanceResume(resume.offer.token, true)) {
                is ResumeOutcome.Resumed -> Logger.info("Resumed an allowance", context = TAG)
                is ResumeOutcome.Changed -> Logger.info("Didn't resume an allowance that changed", context = TAG)
            }

            resume.isHeldByAllowance(view) -> wallet.confirmAllowanceExecutor(view.hold, true)
            resume is AllowanceResume.NotOffered ->
                Logger.info("Can't resume an allowance: '${resume.reason}'", context = TAG)
        }
    }

    private fun entry(id: String, isAllowed: (PaykitAllowance) -> Boolean): PaykitAllowance =
        _entries.value?.firstOrNull { it.id == id && isAllowed(it) } ?: throw PaykitAllowanceError.Unavailable

    /** A sign-out or wipe ends this identity's Allowances on the device: what was held for them goes. */
    fun reset() {
        synchronized(lock) { notResumed.clear() }
        reload()
    }

    /**
     * After each `receive`: accepts the offers of contacts that want to pay this wallet, and resumes the executor of
     * each accepted Allowance this wallet can pay under, until it answers. One that doesn't resume, see
     * [isNotResumed], stops; any other failure goes again after the next `receive`.
     */
    suspend fun afterReceive(wallet: NativeWallet) {
        var views = emptyList<AllowanceView>()
        val allowances = runSuspendCatching { read(wallet) { views = it } }.getOrElse {
            Logger.warn("Failed to read allowances: '${PaykitWalletService.describe(it)}'", context = TAG)
            return
        }
        val payable = allowances.filter { it.canPayHere }.map { it.id }.toSet()
        val waiting = views.filter { needsResume(it) && !it.resumeNeeded && it.record.toHex() in payable }
        var hasAnswered = false
        waiting.forEach { view ->
            runSuspendCatching {
                wallet.resumeAllowanceExecutor(view.record)
                hasAnswered = true
                onStoreChanged()
            }.onFailure {
                if (isNotResumed(it)) {
                    synchronized(lock) { notResumed.add(view.record.toHex()) }
                    hasAnswered = true
                }
                Logger.warn("Failed to resume allowance executor: '${PaykitWalletService.describe(it)}'", context = TAG)
            }
        }
        val offers = if (isEnabled.first()) allowances.filter { it.isOfferFromAllower } else emptyList()
        offers.forEach { acceptOffer(it, wallet) }
        if (hasAnswered || offers.isNotEmpty()) refresh()
        notifyChanged()
    }

    /** One that fails stays unanswered and goes again after the next `receive`. */
    private suspend fun acceptOffer(offer: PaykitAllowance, wallet: NativeWallet) {
        // Marked before the accept, or one that goes through as the app stops would never be announced.
        runSuspendCatching {
            journal.update { it.copy(unannouncedOffers = it.unannouncedOffers + offer.id) }
            retrying(wallet) { wallet.acceptAllowance(offer.id.fromHex()) }
        }.onSuccess { onStoreChanged() }.onFailure {
            Logger.warn("Failed to accept an allowance offer: '${PaykitWalletService.describe(it)}'", context = TAG)
        }
    }

    /** The user was told about [offers], so they are never announced again. */
    fun markOffersAnnounced(offers: List<PaykitAllowance>) = synchronized(lock) {
        val ids = offers.map { it.id }.toSet()
        announcedOffers += ids
        _offersToAnnounce.update { pending -> pending.filterNot { it.id in ids } }
        runCatching { journal.update { it.copy(unannouncedOffers = it.unannouncedOffers - ids) } }
            .onFailure { Logger.warn("Failed to keep that an allowance offer was announced", it, context = TAG) }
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

    // Whatever the call did, the screens show the Allowances as they are after it.
    private suspend fun act(call: suspend (NativeWallet) -> Unit): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching { call(openWallet()) }
            .onSuccess { onStoreChanged() }
            .recoverCatching {
                val isRecipientRefused = it.walletFailure()?.code() in RECIPIENT_REFUSALS
                throw if (isRecipientRefused) PaykitAllowanceError.ContactNotLinked else it
            }
            .onFailure {
                Logger.warn("Failed to change an allowance: '${PaykitWalletService.describe(it)}'", context = TAG)
            }
            .also {
                refresh()
                notifyChanged()
            }
    }

    private suspend fun <T> retrying(wallet: NativeWallet, call: suspend () -> T): T =
        PaykitRecordReadOwed.retrying(receive = { receive(wallet) }, call = call)

    private fun openWallet(): NativeWallet = wallet() ?: throw PaykitWalletClosedError()

    /** The wallet opened or closed: a closed one shows none, and an open one is read again. */
    fun reload() {
        synchronized(lock) {
            if (wallet() == null) {
                _entries.update { emptyList() }
                readFrom = null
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
