package to.bitkit.repositories

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.synonym.bitkitcore.mnemonicToSeed
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchLinkStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.wearlink.AttestationPolicy
import to.bitkit.wearlink.AttestationStatusList
import to.bitkit.wearlink.AttestationVerifier
import to.bitkit.wearlink.HandoffInbox
import to.bitkit.wearlink.LinkCrypto
import to.bitkit.wearlink.LinkGuards
import to.bitkit.wearlink.LinkHandoff
import to.bitkit.wearlink.LinkKeyStore
import to.bitkit.wearlink.LinkNode
import to.bitkit.wearlink.LinkPacket
import to.bitkit.wearlink.LinkPaths
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.LinkTransport
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.PairingThrottle
import to.bitkit.wearlink.PayResult
import to.bitkit.wearlink.PeerInvoice
import to.bitkit.wearlink.PeerStateListener
import to.bitkit.wearlink.PhoneLink
import to.bitkit.wearlink.PhonePairing
import to.bitkit.wearlink.PhonePairingEnv
import to.bitkit.wearlink.QuickPayDoc
import to.bitkit.wearlink.SeedPayload
import to.bitkit.wearlink.SettingsDoc
import to.bitkit.wearlink.WalletLink
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * The phone's link to a Wear OS watch running Bitkit: the pairing ceremony's phone side, the settings it pushes to
 * the paired watch, and removing the watch. The protocol itself is in `:wearlink`; this class gives it the phone's
 * wallet, Keystore and stores. `docs/wear.md`, Pairing, describes the whole.
 *
 * A watch that already holds this wallet pairs by proving it. A watch without a wallet is sent the recovery phrase,
 * and only after every one of these: the app has a PIN, the watch's key attestation was verified and none of its
 * certificates is on Google's list of revoked ones (a debug build alone may skip those two, for the emulators), both
 * users confirmed the same code, and the phone's user passed the app's PIN or biometric check. The phrase is read
 * from the keychain at that point and not before. A phone without a PIN still pairs with a watch that holds its
 * wallet and pushes it the settings: nothing secret is sent then.
 *
 * The phone's settings are published to the paired watch when the pairing is made and whenever one of them changes,
 * the watch's own QuickPay limits with them,
 * and so are the shared guards' documents: the phone's own unexpired Spark invoices, its QuickPay count of its day,
 * and its open Spark sends. Each document has one publisher, which also publishes it again once the watch's first
 * status shows it noted the pairing, since the watch drops what arrives before that. What the watch publishes of its
 * own lands here too: its invoices, its count and its open sends go to [WatchLinkStore] as
 * [to.bitkit.data.WatchGuardState], which `QuickPayRepo` and `SparkRepo` read, and never into the phone's own state
 * in [CacheStore]. This is the one place that feeds the watch and is fed by it: a later source of the same state,
 * such as a backup both devices can read, would publish and store the same documents without the guards changing.
 *
 * The phone's open sends are the Spark sends it holds as of unknown outcome, noted before each goes out and kept
 * until Spark settles it. A hold an older build left without its key goes out with an empty key, which no failed
 * payment matches, so it holds the watch back only for [to.bitkit.wearlink.LinkGuards.OPEN_SEND_HOLD_SECS].
 */
@OptIn(ExperimentalTime::class)
@Singleton
class WatchLinkRepo internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val transport: LinkTransport,
    private val keys: LinkKeyStore,
    private val store: WatchLinkStore,
    private val keychain: Keychain,
    private val settingsStore: SettingsStore,
    private val cacheStore: CacheStore,
    private val clock: Clock,
    private val appId: String,
    private val signingDigests: () -> Set<String>,
    private val isUnverifiedTransferAllowed: Boolean,
    private val toSeed: (String, String?) -> ByteArray,
    private val fetchStatusList: suspend () -> ByteArray,
) {
    companion object {
        private const val TAG = "WatchLinkRepo"

        /** How long reading Google's attestation status list may take. */
        private val STATUS_TIMEOUT = 10.seconds

        private const val READ_BUFFER_BYTES = 8 * 1024

        /** The Play listing of an app, completed with its application id. */
        private const val MARKET_URI = "market://details?id="

        /** How long the phone waits for the watch to answer a handed-off request before it calls it unreachable. */
        private val HANDOFF_ANSWER_TIMEOUT = 10.seconds

        /**
         * Reads Google's attestation status list: one GET of a public file that is the same for everyone. The
         * request names no user, wallet or watch. A response longer than the list may be is refused by its
         * declared length, and otherwise as soon as that much of it was read.
         */
        private suspend fun fetchStatusList(httpClient: HttpClient): ByteArray {
            val request = httpClient.prepareGet(AttestationStatusList.URL) {
                timeout { requestTimeoutMillis = STATUS_TIMEOUT.inWholeMilliseconds }
            }
            return request.execute { response ->
                if (!response.status.isSuccess()) {
                    throw WatchLinkError.StatusList("Server returned '${response.status}'")
                }
                val maxBytes = AttestationStatusList.MAX_BYTES
                if ((response.contentLength() ?: 0) > maxBytes) throw WatchLinkError.StatusList("Response too long")
                val channel = response.bodyAsChannel()
                val body = ByteArrayOutputStream()
                val buffer = ByteArray(READ_BUFFER_BYTES)
                while (true) {
                    val read = channel.readAvailable(buffer)
                    if (read < 0) break
                    body.write(buffer, 0, read)
                    if (body.size() > maxBytes) throw WatchLinkError.StatusList("Response too long")
                }
                body.toByteArray()
            }
        }

        /** The SHA-256 digests of the certificates that signed this app, which also sign the watch app. */
        @OptIn(ExperimentalStdlibApi::class)
        private fun signingDigests(context: Context): Set<String> {
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            val signers = context.packageManager.getPackageInfo(context.packageName, flags)
                .signingInfo?.apkContentsSigners.orEmpty()
            return signers.map { LinkCrypto.sha256(it.toByteArray()).toHexString() }.toSet()
        }
    }

    @Inject
    constructor(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        transport: LinkTransport,
        keys: LinkKeyStore,
        store: WatchLinkStore,
        keychain: Keychain,
        settingsStore: SettingsStore,
        cacheStore: CacheStore,
        clock: Clock,
        httpClient: HttpClient,
    ) : this(
        ioDispatcher = ioDispatcher,
        transport = transport,
        keys = keys,
        store = store,
        keychain = keychain,
        settingsStore = settingsStore,
        cacheStore = cacheStore,
        clock = clock,
        appId = context.packageName,
        signingDigests = { signingDigests(context) },
        isUnverifiedTransferAllowed = Env.isDebug && Env.isWatchLinkEnabled,
        toSeed = ::mnemonicToSeed,
        fetchStatusList = { fetchStatusList(httpClient) },
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val republish = MutableStateFlow(0)

    private val watchGuards = object : PeerStateListener {
        override suspend fun applyInvoices(invoices: List<PeerInvoice>) {
            store.setWatchInvoices(invoices, clock.now().epochSeconds)
            Logger.debug("Applied '${invoices.size}' invoices of the watch", context = TAG)
        }

        override suspend fun applyQuickPay(quickPay: QuickPayDoc) = store.setWatchQuickPay(quickPay)

        override suspend fun applySends(sends: List<OpenSend>) {
            store.setWatchSends(sends)
            Logger.debug("Applied '${sends.size}' open sends of the watch", context = TAG)
        }

        override suspend fun clearPeerState() = runSuspendCatching { store.clearWatchGuards() }
            .onFailure { Logger.warn("Failed to clear the watch's guard state", it, context = TAG) }
            .getOrThrow()
    }

    private val link = PhoneLink(
        transport = transport,
        keys = keys,
        store = store,
        peer = watchGuards,
        onSettingsMissed = { scope.launch { publishSettings(settingsStore.data.first().toWatchSettings()) } },
        onWatchPaired = { republish.update { it + 1 } },
        nowMs = { clock.nowMs() },
    )

    /** The paired watch, or null. */
    val record: Flow<LinkRecord?> = store.record

    /**
     * What the paired watch spent under QuickPay on this phone's day, in US cents, as it last said: 0 before its first
     * count or for a count of another day, and null without a paired watch.
     */
    val watchSpentTodayCents: Flow<Long?> = combine(store.record, store.watchQuickPayUpdates) { record, quickPay ->
        record?.let { LinkGuards.peerCents(quickPay, todayKey()) }
    }.distinctUntilChanged()

    private val _pairing = MutableStateFlow<WatchPairingStatus>(WatchPairingStatus.Idle)
    val pairing: StateFlow<WatchPairingStatus> = _pairing.asStateFlow()

    private val lock = Any()
    private var job: Job? = null
    private var session: PhonePairing? = null
    private var isEnding = false
    private var isRestartPending = false
    private var restartNodeId: String? = null

    init {
        transport.attach(::onPacket)
        scope.launch { publishSettingsOnChange() }
        scope.launch { publishOnChange({ it.ownInvoices(clock.now().epochSeconds) }) { link.publishInvoices(it) } }
        scope.launch { publishOnChange({ it.quickPaySpend() }) { link.publishQuickPay(it) } }
        scope.launch { publishOnChange({ it.openSparkSends() }) { link.publishSends(it) } }
    }

    /** Emits when a watch may have connected, left or got Bitkit; ends quietly without the wearable service. */
    val watchChanges: Flow<Unit> = transport.nodeChanges
        .catch { Logger.warn("Failed to follow the connected watches", it, context = TAG) }

    /** The watches connected to this phone, with whether each has Bitkit and is reached directly. */
    suspend fun watches(): Result<List<LinkNode>> = withContext(ioDispatcher) {
        runSuspendCatching { transport.nodes() }
            .onFailure { Logger.warn("Failed to list the connected watches", it, context = TAG) }
    }

    /**
     * Starts a pairing with the connected watch that has Bitkit and is reached directly, never through the cloud:
     * the watch [nodeId] when given, as the one the prompt to pair offered, otherwise the first such watch. One
     * pairing runs at a time; its progress and its end show in [pairing]. While a cancelled one is still ending,
     * the new one starts as soon as it has, and the cancelled one's end is not shown.
     */
    fun startPairing(nodeId: String? = null): Unit = synchronized(lock) {
        if (job != null && !isEnding) return
        _pairing.update { WatchPairingStatus.Running(PairingState.Connecting) }
        if (job != null) {
            isRestartPending = true
            restartNodeId = nodeId
            return
        }
        var status: WatchPairingStatus = WatchPairingStatus.Idle
        // Started only once it is noted, so a cancel always finds it, also before it found the watch.
        val pairing = scope.launch(start = CoroutineStart.LAZY) {
            val result = runSuspendCatching { pair(nodeId) }
            result.onFailure { Logger.warn("Failed to pair with the watch", it, context = TAG) }
            status = result.fold(
                onSuccess = { WatchPairingStatus.Paired },
                onFailure = { WatchPairingStatus.Failed(it) },
            )
        }
        job = pairing
        // Runs however the job ends, also when a cancel overtakes its start and its body never runs.
        pairing.invokeOnCompletion { onPairingEnd(status) }
        pairing.start()
    }

    private suspend fun pair(nodeId: String?) = coroutineScope {
        val node = transport.nodes().firstOrNull { it.hasApp && it.isNearby && (nodeId == null || it.id == nodeId) }
            ?: throw WatchLinkError.NoWatch()
        val pairing = synchronized(lock) {
            ensureActive()
            PhonePairing(transport, link.pairingPackets, node, PairingEnv()).also { session = it }
        }
        val progress = launch {
            pairing.state.collect { state -> showProgress(pairing, state) }
        }
        try {
            link.onPaired(pairing.run())
        } finally {
            progress.cancel()
        }
        // A watch once paired is not offered to pair again, also after it was unpaired.
        runSuspendCatching { store.notePairPrompt(node.id) }
            .onFailure { Logger.warn("Failed to note the paired watch as offered", it, context = TAG) }
    }

    private fun showProgress(pairing: PhonePairing, state: PairingState) = synchronized(lock) {
        if (session === pairing && !isEnding) _pairing.update { WatchPairingStatus.Running(state) }
    }

    private fun onPairingEnd(status: WatchPairingStatus) = synchronized(lock) {
        job = null
        session = null
        isEnding = false
        if (!isRestartPending) {
            _pairing.update { status }
            return@synchronized
        }
        isRestartPending = false
        startPairing(restartNodeId)
    }

    /**
     * The user says [code], the one the sheet showed, matches the watch's. It confirms only the pairing that shows
     * that code now, so never one the user has not seen. [isAuthenticated] is whether the user just passed the
     * app's PIN or biometric check; without it no wallet is sent. It only counts on a phone that has a PIN, which
     * is the one check there is to pass.
     */
    suspend fun confirmPairing(code: String, isAuthenticated: Boolean) {
        val isChecked = isAuthenticated && isPinSet()
        synchronized(lock) { if (!isEnding) session?.confirm(code, isChecked) }
    }

    /**
     * The connected watch to offer to pair: one with Bitkit, reached directly, while no watch is paired or being
     * removed, that was neither offered before ([notePairPrompt]) nor paired with this phone. Null otherwise, also
     * when the watches cannot be listed.
     */
    suspend fun watchToOfferPairing(): LinkNode? = withContext(ioDispatcher) {
        runSuspendCatching {
            if (store.load() != null) return@runSuspendCatching null
            val offered = store.pairPromptNodeIds()
            transport.nodes().firstOrNull { it.hasApp && it.isNearby && it.id !in offered }
        }.onFailure { Logger.warn("Failed to look for a watch to pair", it, context = TAG) }.getOrNull()
    }

    /** Notes that the watch [nodeId] was offered to pair, so [watchToOfferPairing] never offers it again. */
    suspend fun notePairPrompt(nodeId: String) = withContext(ioDispatcher) { store.notePairPrompt(nodeId) }

    /** Forgets the watches offered to pair, so a wiped phone offers them again with its next wallet. */
    suspend fun clearPairPrompts(): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching { store.clearPairPrompts() }
    }

    /** The first connected watch that has no Bitkit, or null, also when the watches cannot be listed. */
    suspend fun watchWithoutApp(): LinkNode? = watches().getOrNull()?.firstOrNull { !it.hasApp }

    /**
     * Opens Bitkit's Play listing on the watch [nodeId] (`market://details?id=<application id>`), which the watch
     * build shares with the phone's.
     */
    suspend fun installOnWatch(nodeId: String): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching { transport.open(nodeId, "$MARKET_URI$appId") }
            .onFailure { Logger.warn("Failed to open the Play listing on the watch", it, context = TAG) }
    }

    /** Whether the paired watch, with Bitkit, is connected to this phone now. */
    suspend fun isWatchReachable(): Boolean = withContext(ioDispatcher) {
        runSuspendCatching {
            val record = store.load()?.takeIf { it.removal == null } ?: return@runSuspendCatching false
            transport.nodes().any { it.id == record.peerNodeId && it.hasApp }
        }.onFailure { Logger.warn("Failed to look for the paired watch", it, context = TAG) }.getOrDefault(false)
    }

    /**
     * Hands the payment request [input] to the paired watch, to be reviewed and held to pay there, never under
     * QuickPay (`docs/wear.md`, Pairing › Payment handoff). The request goes over the link as a one-shot message;
     * once the watch kept it, the phone opens its link on the watch, which names only the request's id. Emits what
     * became of it: [PayOnWatchResult.Sent], [PayOnWatchResult.Busy], [PayOnWatchResult.Refused] when the watch
     * answered that it does not take it, or [PayOnWatchResult.Unreachable] when it could not be reached or did not
     * answer; and after a [PayOnWatchResult.Sent] a later [PayOnWatchResult.Busy] or [PayOnWatchResult.Refused] when
     * the watch dropped it, for a send under way or because it could not show it. Neither the request nor its input
     * is logged.
     */
    @OptIn(ExperimentalStdlibApi::class)
    fun payOnWatch(input: String): Flow<PayOnWatchResult> = channelFlow {
        val id = ByteArray(LinkHandoff.ID_CHARS / 2).also(SecureRandom()::nextBytes).toHexString()
        val answers = link.payResults.filter { it.id == id }
        val answer = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(HANDOFF_ANSWER_TIMEOUT) { answers.first() }
        }
        val sent = runSuspendCatching { link.requestPay(id, input) }
            .onFailure { Logger.warn("Failed to hand a payment request to the watch", it, context = TAG) }
        if (sent.isFailure) {
            answer.cancel()
            send(PayOnWatchResult.Unreachable)
            return@channelFlow
        }
        val result = answer.await()?.result
        Logger.info("Handed a payment request to the watch, which answered '$result'", context = TAG)
        when (result) {
            PayResult.Busy -> send(PayOnWatchResult.Busy)
            PayResult.Received -> {
                val opened = runSuspendCatching { link.openOnWatch(LinkPaths.payUri(id)) }
                    .onFailure { Logger.warn("Failed to open the handed-off request on the watch", it, context = TAG) }
                if (opened.isFailure) {
                    send(PayOnWatchResult.Unreachable)
                    return@channelFlow
                }
                send(PayOnWatchResult.Sent)
                val dropped = withTimeoutOrNull(HandoffInbox.WINDOW_MS.milliseconds) {
                    answers.first { it.result != PayResult.Received }
                } ?: return@channelFlow
                Logger.info("Heard the watch dropped the handed-off request as '${dropped.result}'", context = TAG)
                send(if (dropped.result == PayResult.Busy) PayOnWatchResult.Busy else PayOnWatchResult.Refused)
            }
            PayResult.Refused -> send(PayOnWatchResult.Refused)
            null -> send(PayOnWatchResult.Unreachable)
        }
    }.flowOn(ioDispatcher)

    /**
     * Ends the pairing that runs, as when its screen goes away, and forgets the last one's end. A pairing that has
     * not found the watch yet ends without opening anything on it.
     */
    fun cancelPairing(): Unit = synchronized(lock) {
        isRestartPending = false
        val running = job
        if (running == null) {
            _pairing.update { WatchPairingStatus.Idle }
            return
        }
        isEnding = true
        session?.cancel() ?: running.cancel()
    }

    private suspend fun isPinSet(): Boolean = settingsStore.data.first().isPinEnabled

    /**
     * Asks the watch to forget this phone, and with [isErase] to delete its wallet. The watch stays listed, marked,
     * until it acknowledges: an erase is best effort, since a watch that never reconnects never reads it.
     */
    suspend fun remove(isErase: Boolean): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching { link.remove(isErase) }
            .onFailure { Logger.warn("Failed to remove the watch", it, context = TAG) }
    }

    /**
     * Drops the pairing on the phone without waiting for the watch: a removal the user stopped waiting for, or this
     * phone's wallet being wiped or replaced. The watch is told to unpair; it is never erased by this.
     */
    suspend fun forget(): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching { link.forget() }
            .onFailure { Logger.warn("Failed to forget the watch", it, context = TAG) }
    }

    private suspend fun onPacket(packet: LinkPacket) {
        if (!Env.isWatchLinkEnabled) return
        runSuspendCatching { link.onPacket(packet) }
            .onFailure { Logger.debug("Dropped a packet at '${packet.path}': '${it.message}'", context = TAG) }
    }

    private suspend fun publishSettingsOnChange() {
        val pairing = store.record.map { record -> record?.pairingId?.takeIf { record.removal == null } }
        val settings = settingsStore.data.map { it.toWatchSettings() }
        combine(pairing.distinctUntilChanged(), settings.distinctUntilChanged()) { pairingId, current ->
            current.takeIf { pairingId != null }
        }.collectLatest { settings -> settings?.let { publishSettings(it) } }
    }

    private suspend fun publishSettings(settings: SettingsDoc) {
        runSuspendCatching { link.publishSettings(settings.copy(changedAtMs = clock.nowMs())) }
            .onSuccess { Logger.info("Published the settings to the watch", context = TAG) }
            .onFailure { Logger.warn("Failed to publish the settings to the watch", it, context = TAG) }
    }

    private suspend fun <T> publishOnChange(read: (AppCacheData) -> T, publish: suspend (T) -> Unit) {
        val pairing = store.record.map { record -> record?.pairingId?.takeIf { record.removal == null } }
        val value = cacheStore.data.map(read).distinctUntilChanged()
        combine(pairing.distinctUntilChanged(), value, republish) { pairingId, current, _ -> pairingId to current }
            .collectLatest { (pairingId, current) ->
                if (pairingId == null) return@collectLatest
                runSuspendCatching { publish(current) }
                    .onFailure { Logger.warn("Failed to publish a guard document to the watch", it, context = TAG) }
            }
    }

    private fun SettingsData.toWatchSettings() = SettingsDoc(
        primaryDisplay = primaryDisplay.name,
        displayUnit = displayUnit.name,
        selectedCurrency = selectedCurrency,
        isQuickPayEnabled = isQuickPayEnabled,
        quickPayAmount = quickPayAmount,
        quickPayDailyLimitMultiplier = quickPayDailyLimitMultiplier,
        isWatchQuickPayEnabled = isWatchQuickPayEnabled,
        watchQuickPayAmount = watchQuickPayAmount,
        watchQuickPayDailyLimitMultiplier = watchQuickPayDailyLimitMultiplier,
    )

    /** The phone's day as its QuickPay count names it: the ISO date of the device's own time zone. */
    private fun todayKey(): String = clock.now().toLocalDateTime(TimeZone.currentSystemDefault()).date.toString()

    private inner class PairingEnv : PhonePairingEnv {
        override val appId: String = this@WatchLinkRepo.appId
        override val name: String = Build.MODEL.orEmpty()
        override val verifier = AttestationVerifier(
            AttestationPolicy(packageName = appId, signingDigests = signingDigests(), nowMs = { clock.nowMs() }),
        )
        override val isUnverifiedTransferAllowed: Boolean = this@WatchLinkRepo.isUnverifiedTransferAllowed
        override val throttle = PairingThrottle(store.throttle) { clock.nowMs() }
        override val keys: LinkKeyStore = this@WatchLinkRepo.keys

        override suspend fun phoneId(): ByteArray = store.installId()

        override suspend fun isPinSet(): Boolean = this@WatchLinkRepo.isPinSet()

        override suspend fun attestationStatus(): AttestationStatusList? = withContext(ioDispatcher) {
            runSuspendCatching { AttestationStatusList.parse(fetchStatusList()) }
                .onFailure { Logger.warn("Failed to read the attestation status list", it, context = TAG) }
                .getOrNull()
        }

        override suspend fun walletSecret(): ByteArray = withContext(ioDispatcher) {
            val seed = toSeed(mnemonic(), passphrase())
            WalletLink.secret(seed, Env.network.name).also { seed.fill(0) }
        }

        override suspend fun seed(): SeedPayload = withContext(ioDispatcher) {
            SeedPayload(Env.network.name, mnemonic(), passphrase())
        }

        private fun mnemonic(): String =
            keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name) ?: throw WatchLinkError.NoWallet()

        private fun passphrase(): String? = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
    }
}

private fun AppCacheData.ownInvoices(nowSecs: Long): List<PeerInvoice> =
    sparkOwnInvoices.filterValues { it > nowSecs }.map { PeerInvoice(it.key, it.value) }

private fun AppCacheData.quickPaySpend(): QuickPayDoc? =
    quickPayLedger?.takeIf { it.dayKey.isNotEmpty() }?.let { QuickPayDoc(it.dayKey, it.spentCents) }

private fun AppCacheData.openSparkSends(): List<OpenSend> = sparkUncertainSends.map { (hash, startedAt) ->
    OpenSend(
        key = sparkSendAttemptIds[hash].orEmpty(),
        paymentHash = hash,
        expiresAtSecs = sparkSendAttempts[hash]?.expiresAt ?: sparkSendExpiries[hash],
        startedAtSecs = startedAt,
    )
}

/** Where the phone's side of a pairing stands. */
sealed interface WatchPairingStatus {
    data object Idle : WatchPairingStatus

    data class Running(val state: PairingState) : WatchPairingStatus

    data object Paired : WatchPairingStatus

    data class Failed(val error: Throwable) : WatchPairingStatus
}

/**
 * What became of a payment request handed to the watch: the one line the send review shows. [Refused] when the watch
 * was reached and answered that it does not take the request, or dropped it where it could not show it;
 * [Unreachable] when it was not reached or did not answer.
 */
enum class PayOnWatchResult { Sent, Busy, Refused, Unreachable }

sealed class WatchLinkError(message: String) : AppError(message) {
    /** No connected watch has Bitkit and is reached directly. */
    class NoWatch : WatchLinkError("No watch with Bitkit is connected nearby")

    class NoWallet : WatchLinkError("The phone holds no wallet")

    /** Google's attestation status list was not served. */
    class StatusList(message: String) : WatchLinkError(message)
}
