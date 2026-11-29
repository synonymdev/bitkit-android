package to.bitkit.wear.repositories

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.wear.data.HandoffStore
import to.bitkit.wear.data.OwnInvoiceStore
import to.bitkit.wear.data.PhoneStateSink
import to.bitkit.wear.data.PhoneStateSource
import to.bitkit.wear.data.QuickPaySpendStore
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.UncertainSendStore
import to.bitkit.wear.di.IoDispatcher
import to.bitkit.wear.env.Env
import to.bitkit.wear.ext.runSuspendCatching
import to.bitkit.wear.link.WatchLinkStore
import to.bitkit.wear.models.PhoneSettingsParser
import to.bitkit.wear.security.Bip39
import to.bitkit.wear.security.Bip39Validation
import to.bitkit.wear.security.DeviceLock
import to.bitkit.wear.security.SeedStore
import to.bitkit.wear.security.SeedStoreError
import to.bitkit.wear.security.WalletSeed
import to.bitkit.wear.utils.Logger
import to.bitkit.wearlink.LinkKeyStore
import to.bitkit.wearlink.LinkPacket
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.LinkTransport
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.PairingMode
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.PayRequestDoc
import to.bitkit.wearlink.PayResult
import to.bitkit.wearlink.PeerInvoice
import to.bitkit.wearlink.QuickPayDoc
import to.bitkit.wearlink.SeedPayload
import to.bitkit.wearlink.SeedStoreResult
import to.bitkit.wearlink.SettingsDoc
import to.bitkit.wearlink.StoreFailure
import to.bitkit.wearlink.WalletLink
import to.bitkit.wearlink.WatchAgreementKey
import to.bitkit.wearlink.WatchInfo
import to.bitkit.wearlink.WatchLink
import to.bitkit.wearlink.WatchLinkListener
import to.bitkit.wearlink.WatchPairing
import to.bitkit.wearlink.WatchPairingEnv
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The watch's link to the phone: the pairing ceremony's watch side, and what the paired phone sends afterwards.
 * The protocol itself is in `:wearlink`; this class gives it the watch's wallet, Keystore and stores.
 *
 * A pairing runs only while the Pair screen asks for it, in this repo's own scope: once a seed has arrived it is
 * stored and answered even if the screen went away meanwhile. The phone's settings go to the [PhoneStateSink], as
 * the backup import's do, and so do its guard documents: its invoices, its QuickPay count and its open sends. The
 * watch publishes its own three to the phone when the pairing is made, whenever they change, and again once the
 * phone says it noted the pairing, each from its one publisher. The phone's erase command runs the wallet's own
 * wipe, noted on disk before the phone is told, so an erase the phone was told about is always finished. A payment
 * request the phone hands over, a BOLT11 invoice that carries its amount, is kept in [HandoffStore] for the link that
 * opens it on the review, or answered busy while a send is under way, and anything else is refused; one the app
 * drops later is answered then, busy for a send under way and refused where it cannot be shown.
 */
@Singleton
class PhoneLinkRepo internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val transport: LinkTransport,
    private val keys: LinkKeyStore,
    private val agreementKey: WatchAgreementKey,
    private val store: WatchLinkStore,
    private val walletRepo: WalletRepo,
    private val seedStore: SeedStore,
    private val bip39: Bip39,
    private val sink: PhoneStateSink,
    private val deviceLock: DeviceLock,
    private val ownInvoiceStore: OwnInvoiceStore,
    private val spendStore: QuickPaySpendStore,
    private val uncertainSendStore: UncertainSendStore,
    private val appId: String,
    private val nowMs: () -> Long,
    private val handoffs: HandoffStore = HandoffStore(),
    private val sendMonitor: SendMonitor = SendMonitor(),
) {
    companion object {
        private const val TAG = "PhoneLinkRepo"
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        transport: LinkTransport,
        keys: LinkKeyStore,
        agreementKey: WatchAgreementKey,
        store: WatchLinkStore,
        walletRepo: WalletRepo,
        seedStore: SeedStore,
        bip39: Bip39,
        sink: PhoneStateSink,
        deviceLock: DeviceLock,
        ownInvoiceStore: OwnInvoiceStore,
        spendStore: QuickPaySpendStore,
        uncertainSendStore: UncertainSendStore,
        handoffs: HandoffStore,
        sendMonitor: SendMonitor,
    ) : this(
        ioDispatcher = ioDispatcher,
        transport = transport,
        keys = keys,
        agreementKey = agreementKey,
        store = store,
        walletRepo = walletRepo,
        seedStore = seedStore,
        bip39 = bip39,
        sink = sink,
        deviceLock = deviceLock,
        ownInvoiceStore = ownInvoiceStore,
        spendStore = spendStore,
        uncertainSendStore = uncertainSendStore,
        appId = context.packageName,
        nowMs = System::currentTimeMillis,
        handoffs = handoffs,
        sendMonitor = sendMonitor,
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val republish = MutableStateFlow(0)

    private val listener = object : WatchLinkListener {
        override suspend fun applySettings(settings: SettingsDoc) {
            val parsed = PhoneSettingsParser.fromPush(
                primaryDisplay = settings.primaryDisplay,
                displayUnit = settings.displayUnit,
                selectedCurrency = settings.selectedCurrency,
                isQuickPayEnabled = settings.isQuickPayEnabled,
                quickPayAmount = settings.quickPayAmount,
                quickPayDailyLimitMultiplier = settings.quickPayDailyLimitMultiplier,
                isWatchQuickPayEnabled = settings.isWatchQuickPayEnabled,
                watchQuickPayAmount = settings.watchQuickPayAmount,
                watchQuickPayDailyLimitMultiplier = settings.watchQuickPayDailyLimitMultiplier,
            )
            sink.applySettings(parsed, PhoneStateSource.Push(settings.changedAtMs), nowMs())
            Logger.info("Applied the settings the phone pushed", context = TAG)
        }

        override suspend fun prepareErase() {
            Logger.warn("Noting the wallet erase the paired phone asked for", context = TAG)
            walletRepo.noteEraseByPhone().getOrThrow()
        }

        override suspend fun erase() {
            Logger.warn("Erasing the wallet as the paired phone asked", context = TAG)
            walletRepo.eraseByPhone().getOrThrow()
        }

        override suspend fun onUnpaired() {
            sink.onPushSourceGone()
            Logger.info("Ended the pairing with the phone", context = TAG)
        }

        override suspend fun applyInvoices(invoices: List<PeerInvoice>) {
            sink.applyPeerInvoices(invoices)
            Logger.debug("Applied '${invoices.size}' invoices of the phone", context = TAG)
        }

        override suspend fun applyQuickPay(quickPay: QuickPayDoc) = sink.applyPeerQuickPay(quickPay)

        override suspend fun applySends(sends: List<OpenSend>) {
            sink.applyPeerSends(sends)
            Logger.debug("Applied '${sends.size}' open sends of the phone", context = TAG)
        }

        override suspend fun clearPeerState() = runSuspendCatching { sink.clearPeerState() }
            .onFailure { Logger.warn("Failed to clear the phone's guard state", it, context = TAG) }
            .getOrThrow()

        override fun onPhonePaired() = republish.update { it + 1 }

        override suspend fun onPayRequest(request: PayRequestDoc): PayResult {
            val result = when {
                HandoffStore.lightningLink(request.input) == null -> PayResult.Refused
                !seedStore.exists() -> PayResult.Refused
                sendMonitor.isSending.value -> PayResult.Busy
                !handoffs.put(request) -> PayResult.Refused
                else -> PayResult.Received
            }
            Logger.info("Answered a payment request the phone handed over with '$result'", context = TAG)
            return result
        }
    }

    private val link = WatchLink(
        transport = transport,
        keys = keys,
        store = store,
        listener = listener,
        info = { WatchInfo(Env.version, deviceLock.isSecure) },
        nowMs = nowMs,
    )

    /** The paired phone, or null. */
    val record: Flow<LinkRecord?> = store.record

    private val _pairing = MutableStateFlow<WatchPairingStatus>(WatchPairingStatus.Idle)
    val pairing: StateFlow<WatchPairingStatus> = _pairing.asStateFlow()

    private val lock = Any()

    @Volatile
    private var session: WatchPairing? = null
    private var isEnding = false
    private var isRestartPending = false

    init {
        transport.attach(::onPacket)
        scope.launch {
            // An erase the phone was told about is finished when the process starts, whatever started it.
            if (walletRepo.isWipePending()) walletRepo.recover()
            // Keys that no record owns belong to a pairing that a wallet wipe took with the settings.
            runSuspendCatching { if (store.load() == null) keys.clear() }
                .onFailure { Logger.warn("Failed to delete link keys without a pairing", it, context = TAG) }
        }
        scope.launch { publishOnChange(ownInvoiceStore.remembered) { link.publishInvoices(it) } }
        scope.launch {
            val spent = spendStore.spent.map { spend -> spend?.let { QuickPayDoc(it.dayKey, it.cents) } }
            publishOnChange(spent) { link.publishQuickPay(it) }
        }
        scope.launch { publishOnChange(uncertainSendStore.open) { link.publishSends(it) } }
        scope.launch { handoffs.dropped.collect { link.answerPay(it.id, it.result) } }
    }

    private suspend fun <T> publishOnChange(state: Flow<T>, publish: suspend (T) -> Unit) {
        val pairing = store.record.map { it?.pairingId }.distinctUntilChanged()
        combine(pairing, state.distinctUntilChanged(), republish) { pairingId, current, _ -> pairingId to current }
            .collectLatest { (pairingId, current) ->
                if (pairingId == null) return@collectLatest
                runSuspendCatching { publish(current) }
                    .onFailure { Logger.warn("Failed to publish a guard document to the phone", it, context = TAG) }
            }
    }

    /**
     * Starts waiting for the phone's hello, as the Pair screen comes up. One pairing runs at a time; its progress and
     * its end show in [pairing]. While a cancelled one is still ending, the new one starts as soon as it has.
     */
    fun startPairing(): Unit = synchronized(lock) {
        if (session != null) {
            if (!isEnding) return
            // The screen that asks is a new one: it must not show, or confirm, the code of the session that ends.
            isRestartPending = true
            _pairing.update { WatchPairingStatus.Running(PairingState.Connecting) }
            return
        }
        val pairing = WatchPairing(transport, link.pairingPackets, PairingEnv())
        session = pairing
        _pairing.update { WatchPairingStatus.Running(PairingState.Connecting) }
        val progress = scope.launch {
            pairing.state.collect { state -> showProgress(pairing, state) }
        }
        scope.launch {
            val result = runSuspendCatching { pairing.run().also { link.onPaired(it) } }
            progress.cancel()
            result.onFailure { Logger.warn("Failed to pair with the phone", it, context = TAG) }
            val status = result.fold(
                onSuccess = { WatchPairingStatus.Paired(isWalletReceived = it.mode == PairingMode.Transfer) },
                onFailure = { WatchPairingStatus.Failed(it) },
            )
            onPairingEnd(status)
        }
    }

    private fun showProgress(pairing: WatchPairing, state: PairingState) = synchronized(lock) {
        if (session === pairing && !isEnding) _pairing.update { WatchPairingStatus.Running(state) }
    }

    /**
     * The wearer says [code], the one the screen showed, matches the phone's. Only the session that shows that code
     * now is confirmed, and never one that was cancelled.
     */
    fun confirmPairing(code: String): Unit = synchronized(lock) {
        if (!isEnding) session?.confirm(code)
    }

    /** Ends the pairing that runs, as when the Pair screen goes away, and forgets the last one's end. */
    fun cancelPairing(): Unit = synchronized(lock) {
        isRestartPending = false
        val running = session
        if (running == null) {
            _pairing.update { WatchPairingStatus.Idle }
            return
        }
        isEnding = true
        running.cancel()
    }

    private fun onPairingEnd(status: WatchPairingStatus) = synchronized(lock) {
        session = null
        isEnding = false
        if (!isRestartPending) {
            _pairing.update { status }
            return@synchronized
        }
        isRestartPending = false
        startPairing()
    }

    /** Tells the phone and forgets it. The wallet stays; also run before the wallet is removed from the watch. */
    suspend fun unpair(): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching { link.unpair() }
            .onFailure { Logger.warn("Failed to unpair from the phone", it, context = TAG) }
    }

    private suspend fun onPacket(packet: LinkPacket) {
        runSuspendCatching { link.onPacket(packet) }
            .onFailure { Logger.debug("Dropped a packet at '${packet.path}': '${it.message}'", context = TAG) }
    }

    private suspend fun walletSecret(): ByteArray? = withContext(ioDispatcher) {
        if (!seedStore.exists()) return@withContext null
        linkSecret(seedStore.load().getOrThrow())
    }

    private fun linkSecret(seed: WalletSeed): ByteArray {
        val bytes = bip39.toSeed(seed.mnemonic, seed.passphrase)
        return WalletLink.secret(bytes, Env.network.name).also { bytes.fill(0) }
    }

    /**
     * Stores a wallet the phone sent, through the same door as a typed recovery phrase: the phrase must pass the
     * BIP39 checksum, be for this build's network, and find no wallet on the watch; the seed store then refuses a
     * key outside secure hardware in a release build.
     */
    private suspend fun storeSeed(payload: SeedPayload): SeedStoreResult = withContext(ioDispatcher) {
        if (!payload.network.equals(Env.network.name, ignoreCase = true)) {
            return@withContext SeedStoreResult.Refused(StoreFailure.WrongNetwork)
        }
        if (bip39.validate(payload.mnemonic.split(" ")) != Bip39Validation.Valid) {
            return@withContext SeedStoreResult.Refused(StoreFailure.InvalidPhrase)
        }
        if (seedStore.exists()) return@withContext SeedStoreResult.Refused(StoreFailure.HasWallet)
        val seed = WalletSeed(payload.mnemonic, payload.passphrase)
        walletRepo.restore(seed).fold(
            onSuccess = {
                Logger.info("Stored the wallet the phone sent", context = TAG)
                SeedStoreResult.Stored(linkSecret(seed))
            },
            onFailure = {
                val failure = when (it) {
                    is SeedStoreError.InsecureKey -> StoreFailure.InsecureKey
                    is SeedStoreError.AlreadyExists -> StoreFailure.HasWallet
                    else -> StoreFailure.Failed
                }
                SeedStoreResult.Refused(failure)
            },
        )
    }

    private inner class PairingEnv : WatchPairingEnv {
        override val appId: String = this@PhoneLinkRepo.appId
        override val name: String = Build.MODEL.orEmpty()
        override val agreementKey: WatchAgreementKey = this@PhoneLinkRepo.agreementKey
        override val keys: LinkKeyStore = this@PhoneLinkRepo.keys

        override suspend fun watchId(): ByteArray = store.installId()

        override suspend fun isLockSet(): Boolean = deviceLock.isSecure

        override suspend fun walletSecret(): ByteArray? = this@PhoneLinkRepo.walletSecret()

        override suspend fun storeSeed(seed: SeedPayload): SeedStoreResult = this@PhoneLinkRepo.storeSeed(seed)
    }
}

/** Where the watch's side of a pairing stands. */
sealed interface WatchPairingStatus {
    data object Idle : WatchPairingStatus

    data class Running(val state: PairingState) : WatchPairingStatus

    /** Paired; [isWalletReceived] when the phone sent this watch its wallet. */
    data class Paired(val isWalletReceived: Boolean) : WatchPairingStatus

    data class Failed(val error: Throwable) : WatchPairingStatus
}
