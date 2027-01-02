package to.bitkit.services

import android.os.Process
import androidx.annotation.VisibleForTesting
import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.lightningdevkit.ldknode.Address
import org.lightningdevkit.ldknode.AddressTypeBalance
import org.lightningdevkit.ldknode.AnchorChannelsConfig
import org.lightningdevkit.ldknode.BackgroundSyncConfig
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.Bolt11InvoiceDescription
import org.lightningdevkit.ldknode.BuildException
import org.lightningdevkit.ldknode.Builder
import org.lightningdevkit.ldknode.ChannelConfig
import org.lightningdevkit.ldknode.ChannelDataMigration
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.CoinSelectionAlgorithm
import org.lightningdevkit.ldknode.Config
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.ElectrumSyncConfig
import org.lightningdevkit.ldknode.EsploraSyncConfig
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.FeeRate
import org.lightningdevkit.ldknode.KeychainKind
import org.lightningdevkit.ldknode.LightningBalance
import org.lightningdevkit.ldknode.LogRecord
import org.lightningdevkit.ldknode.Node
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.NodeStatus
import org.lightningdevkit.ldknode.OnchainSendResult
import org.lightningdevkit.ldknode.OnchainWalletAccount
import org.lightningdevkit.ldknode.OnchainWalletAccountConfig
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentId
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.PeerDetails
import org.lightningdevkit.ldknode.PendingSweepBalance
import org.lightningdevkit.ldknode.PublicKey
import org.lightningdevkit.ldknode.RouteParametersConfig
import org.lightningdevkit.ldknode.ScoringFeeParameters
import org.lightningdevkit.ldknode.SpendableUtxo
import org.lightningdevkit.ldknode.TransactionDetails
import org.lightningdevkit.ldknode.Txid
import org.lightningdevkit.ldknode.defaultConfig
import to.bitkit.App
import to.bitkit.async.BaseCoroutineScope
import to.bitkit.async.ServiceQueue
import to.bitkit.data.LdkSendOutlook
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.backup.VssStoreIdProvider
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.requireWalletRestoreComplete
import to.bitkit.data.withRequiredNativeSegwitMonitoring
import to.bitkit.di.BgDispatcher
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Defaults
import to.bitkit.env.Env
import to.bitkit.ext.channelId
import to.bitkit.ext.counterpartyNodeId
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.uByteList
import to.bitkit.ext.uri
import to.bitkit.models.OpenChannelResult
import to.bitkit.models.WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.msatFloorOf
import to.bitkit.models.toAddressType
import to.bitkit.repositories.NodeStopWork
import to.bitkit.repositories.OnchainPreparedReceipt
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendInput
import to.bitkit.repositories.OnchainSendOutcome
import to.bitkit.repositories.PreparedOnchainSend
import to.bitkit.repositories.PreparedOnchainSendRefused
import to.bitkit.repositories.releaseInputSets
import to.bitkit.repositories.releaseOutbids
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.LdkLogWriter
import to.bitkit.utils.Logger
import to.bitkit.utils.LoggerLdk
import to.bitkit.utils.ServiceError
import to.bitkit.utils.jsonLogOf
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.Path
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource
import org.lightningdevkit.ldknode.AddressType as LdkAddressType
import org.lightningdevkit.ldknode.LogLevel as LdkLogLevel

typealias NodeEventHandler = suspend (Event) -> Unit

/** Tags the event-listener coroutine so a handler-triggered stop can skip joining its own job. */
private class EventListenerContext : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<EventListenerContext>
}

/**
 * Builds the node config. LSP peers are not trusted for zero-conf channels or to broadcast our force
 * closes: Blocktank no longer serves channels, so our node must broadcast and fee-bump its own closes.
 *
 * It loads no Paykit Server account: each adds about 2 s to the build, so `WatchOnlyAccountsWorker` loads them into
 * the running node instead.
 */
internal fun nodeConfig(
    base: Config,
    storageDirPath: String,
): Config = base.copy(
    storageDirPath = storageDirPath,
    network = Env.network,
    trustedPeers0conf = emptyList(),
    anchorChannelsConfig = AnchorChannelsConfig(
        trustedPeersNoReserve = emptyList(),
        perChannelReserveSats = 1u,
    ),
    probingLiquidityLimitMultiplier = 1uL,
    includeUntrustedPendingInSpendable = true,
    onchainWalletAccounts = emptyList(),
)

/** Returns the stored peers with no channel and no claimable balance, or none while any sweep is pending. */
internal fun idlePeerIds(
    peers: List<PeerDetails>,
    channels: List<ChannelDetails>,
    lightningBalances: List<LightningBalance>,
    pendingSweeps: List<PendingSweepBalance>,
): List<String> {
    if (pendingSweeps.isNotEmpty()) return emptyList()
    val busyPeerIds = channels.map { it.counterpartyNodeId }.toSet() +
        lightningBalances.map { it.counterpartyNodeId() }
    return peers.filter { it.isPersisted && it.nodeId !in busyPeerIds }.map { it.nodeId }
}

internal fun enabledOnchainWalletAccountConfigs(
    records: List<WatchOnlyAccountRecord>,
    walletIndex: Int,
): List<OnchainWalletAccountConfig> = records
    .filter { it.walletIndex == walletIndex }
    .filter {
        it.setupState == WatchOnlyAccountSetupState.Active ||
            it.setupState == WatchOnlyAccountSetupState.Authorizing
    }
    .filter { it.isTrackingEnabled }
    .map { record ->
        val addressType = when (record.addressType) {
            WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE -> LdkAddressType.NATIVE_SEGWIT
            else -> throw IllegalArgumentException("Unsupported watch-only account address type")
        }
        OnchainWalletAccountConfig(
            addressType = addressType,
            accountIndex = record.accountIndex.toUInt(),
            xpub = record.xpub,
        )
    }

/** Whether ldk-node rejected a Paykit Server account's xpub for this seed, which no retry can fix. */
internal fun Throwable.isRejectedPaykitServerAccount(): Boolean =
    generateSequence(this) { it.cause }.any { it is NodeException.InvalidSeedBytes }

internal fun LdkAddressType.toBitkitAddressType(): AddressType = when (this) {
    LdkAddressType.LEGACY -> AddressType.P2PKH
    LdkAddressType.NESTED_SEGWIT -> AddressType.P2SH
    LdkAddressType.NATIVE_SEGWIT -> AddressType.P2WPKH
    LdkAddressType.TAPROOT -> AddressType.P2TR
}

private fun accountKey(addressType: LdkAddressType, accountIndex: UInt): String =
    "${addressType.name}:$accountIndex"

data class AddressDerivationInfo(
    val address: String,
    val index: Int,
)

@Singleton
class LightningService internal constructor(
    private val bgDispatcher: CoroutineDispatcher,
    private val ioDispatcher: CoroutineDispatcher,
    private val keychain: Keychain,
    private val vssStoreIdProvider: VssStoreIdProvider,
    private val settingsStore: SettingsStore,
    private val watchOnlyAccountStore: WatchOnlyAccountStore,
    private val loggerLdk: LoggerLdk,
    private val watchOnlyAccountLifecycleCoordinator: WatchOnlyAccountLifecycleCoordinator,
    private val ldkQueue: CoroutineContext,
    private val onchainFeeRateFactory: (ULong) -> FeeRate = { FeeRate.fromSatPerVbUnchecked(it) },
    private val clock: Clock = Clock.System,
    private val isAppInBackground: () -> Boolean = ::isProcessInBackground,
    private val exitProcess: () -> Unit = { Process.killProcess(Process.myPid()) },
    private val cancelNodeStopWork: () -> Unit = {},
) : BaseCoroutineScope(bgDispatcher, TAG) {

    companion object {
        private const val TAG = "LightningService"
        private const val RELEASE_FEE_ATTEMPTS = 4

        /** A small fixed payment to a new wallet address; the rest returns as change, which pays the fee. */
        private const val RELEASE_AMOUNT_SATS = 1_000uL
        private const val NODE_ID_PREVIEW_LEN = 20

        /** Paykit Server accounts and other extra wallets sync on their own, less often than the wallet. */
        private const val ADDITIONAL_WALLET_SYNC_INTERVAL_SECS = 60uL

        /** LDK's defaults for route parameters, kept when only the routing fee is capped. */
        private const val DEFAULT_MAX_TOTAL_CLTV_EXPIRY_DELTA = 1008u
        private const val DEFAULT_MAX_PATH_COUNT: UByte = 10u
        private const val DEFAULT_MAX_CHANNEL_SATURATION_POWER_OF_HALF: UByte = 2u

        private const val SCORING_BASE_PENALTY_MSAT = 40_000uL
        private const val SCORING_LIQUIDITY_PENALTY_MULTIPLIER_MSAT = 10_000uL
        private const val SCORING_LIQUIDITY_PENALTY_AMOUNT_MULTIPLIER_MSAT = 10_000uL
        private const val SCORING_HISTORICAL_LIQUIDITY_PENALTY_AMOUNT_MULTIPLIER_MSAT = 20_000uL
        private const val SCORING_CONSIDERED_IMPOSSIBLE_PENALTY_MSAT = 1_000_000_000_000uL

        /** How long a node stop waits for the rust handle to be released before moving on. */
        private val NODE_RELEASE_TIMEOUT = 1.seconds

        /**
         * Upper bound for the release gate. Longer than an observed wedged free_node (~40s) so a real
         * drain still gates, but bounded so a stuck free_node cannot permanently block rebuilds.
         */
        private val NODE_RELEASE_GATE_TIMEOUT = 90.seconds

        /** Time given to the async log writer to persist the exit reason before the process is killed. */
        private val EXIT_LOG_FLUSH_DELAY = 500.milliseconds

        private val DEFAULT_SCORING_FEE_PARAMETERS = ScoringFeeParameters(
            basePenaltyMsat = 1_024uL,
            basePenaltyAmountMultiplierMsat = 131_072uL,
            liquidityPenaltyMultiplierMsat = 0uL,
            liquidityPenaltyAmountMultiplierMsat = 0uL,
            historicalLiquidityPenaltyMultiplierMsat = 10_000uL,
            historicalLiquidityPenaltyAmountMultiplierMsat = 1_250uL,
            antiProbingPenaltyMsat = 250uL,
            consideredImpossiblePenaltyMsat = 100_000_000_000uL,
            linearSuccessProbability = false,
            probingDiversityPenaltyMsat = 0uL,
        )
    }

    @Inject
    constructor(
        @BgDispatcher bgDispatcher: CoroutineDispatcher,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        keychain: Keychain,
        vssStoreIdProvider: VssStoreIdProvider,
        settingsStore: SettingsStore,
        watchOnlyAccountStore: WatchOnlyAccountStore,
        loggerLdk: LoggerLdk,
        watchOnlyAccountLifecycleCoordinator: WatchOnlyAccountLifecycleCoordinator,
        nodeStopWork: NodeStopWork,
        clock: Clock = Clock.System,
    ) : this(
        bgDispatcher = bgDispatcher,
        ioDispatcher = ioDispatcher,
        keychain = keychain,
        vssStoreIdProvider = vssStoreIdProvider,
        settingsStore = settingsStore,
        watchOnlyAccountStore = watchOnlyAccountStore,
        loggerLdk = loggerLdk,
        watchOnlyAccountLifecycleCoordinator = watchOnlyAccountLifecycleCoordinator,
        ldkQueue = ServiceQueue.LDK.queueContext,
        clock = clock,
        cancelNodeStopWork = nodeStopWork::cancel,
    )

    @Volatile
    var node: Node? = null

    /** Whether a start was tried on [node], which one that is only built has not had. */
    @Volatile
    private var isStartTried = false

    /** When the node last synced its Lightning wallet before its latest start, as it tells that from before too. */
    private var lightningSyncBeforeStart: ULong? = null

    @Volatile
    var currentWalletIndex: Int = 0
        private set

    private val _syncStatusChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val syncStatusChanged: SharedFlow<Unit> = _syncStatusChanged.asSharedFlow()

    private var listenerJob: Job? = null

    // Wallet syncs run off the LDK queue, so fee and coin-selection calls need not wait behind their Electrum round
    // trips. ldk-node's stop does not wait for them, so a stop takes this lock too.
    private val offLdkQueueLock = Mutex()

    // Held by the look-up of a payment, which waits for no wallet sync and so not on offLdkQueueLock. The release of a
    // stopped node takes it too, as destroying a node returns while a call still uses it.
    private val paymentLookUpLock = Mutex()

    // The address balance lookups under way. They don't touch the wallet state, so they run beside each other, and only
    // a stop waits for them.
    private val balanceLookups = ConcurrentHashMap.newKeySet<Job>()

    // The node a stop is about to stop: calls queued on offLdkQueueLock and new lookups skip it instead of delaying it.
    @Volatile
    private var stoppingNode: Node? = null

    @VisibleForTesting
    internal val isStopping: Boolean get() = stoppingNode != null

    // The Electrum server the node being built syncs from; published to Env once that node starts.
    @Volatile
    @VisibleForTesting
    internal var chainElectrumUrl: String? = null

    // Release of the previous node's rust handle (free_node). Rebuild and destructive storage work
    // wait on this so a new node never touches storage the old one is still draining.
    @Volatile
    private var releaseJob: Job? = null

    // Watches the current node's ldk-node logs for tracked tasks left detached by a timed-out stop.
    @Volatile
    internal var runtimeMonitor = NodeRuntimeMonitor()

    suspend fun setup(
        walletIndex: Int,
        customServerUrl: String? = null,
        customRgsServerUrl: String? = null,
        channelMigration: ChannelDataMigration? = null,
    ) {
        awaitNodeRelease()
        Logger.debug("Building node…", context = TAG)

        val config = config(walletIndex)
        val monitor = NodeRuntimeMonitor()
        val builtNode = build(
            walletIndex,
            customServerUrl,
            customRgsServerUrl,
            config,
            monitor,
            channelMigration,
        )
        currentWalletIndex = walletIndex
        runtimeMonitor = monitor
        isStartTried = false
        node = builtNode

        Logger.info("LDK node setup", context = TAG)
    }

    private suspend fun config(walletIndex: Int): Config {
        val dirPath = Env.ldkStoragePath(walletIndex)

        return nodeConfig(base = defaultConfig(), storageDirPath = dirPath)
    }

    @Suppress("ForbiddenComment")
    private suspend fun build(
        walletIndex: Int,
        customServerUrl: String?,
        customRgsServerUrl: String?,
        config: Config,
        runtimeMonitor: NodeRuntimeMonitor,
        channelMigration: ChannelDataMigration? = null,
    ): Node = ServiceQueue.LDK.background(ldkQueue) {
        try {
            buildNode(walletIndex, customServerUrl, customRgsServerUrl, config, runtimeMonitor, channelMigration)
        } catch (e: BuildException) {
            throw LdkError(e)
        }
    }

    @Suppress("ForbiddenComment")
    private suspend fun buildNode(
        walletIndex: Int,
        customServerUrl: String?,
        customRgsServerUrl: String?,
        config: Config,
        runtimeMonitor: NodeRuntimeMonitor,
        channelMigration: ChannelDataMigration?,
    ): Node {
        val storedSettings = settingsStore.data.first()
        val settings = storedSettings.withRequiredNativeSegwitMonitoring()
        if (settings != storedSettings) {
            settingsStore.update { it.withRequiredNativeSegwitMonitoring() }
        }
        val selectedType = settings.selectedAddressType.toAddressType()?.toLdkAddressType()
            ?: LdkAddressType.NATIVE_SEGWIT
        val monitoredTypes = settings.addressTypesToMonitor
            .mapNotNull { it.toAddressType() }
            .filter { it.toLdkAddressType() != selectedType }
            .map { it.toLdkAddressType() }

        val builder = Builder.fromConfig(config).apply {
            setCustomLogger(LdkLogWriter(onRecord = runtimeMonitor::onLog))
            configureChainSource(customServerUrl)
            configureGossipSource(customRgsServerUrl)
            configureScorerSource()
            setScoringFeeParams(scorerFeeParameters())
            setAddressType(selectedType)
            setAddressTypesToMonitor(monitoredTypes)

            if (channelMigration != null) {
                setChannelDataMigration(channelMigration)
                Logger.info(
                    "Applied channel migration: ${channelMigration.channelMonitors.size} monitors",
                    context = "Migration"
                )
            }
        }
        val vssStoreId = applyWalletSecrets(builder, walletIndex)
        try {
            val vssUrl = Env.vssServerUrl
            val lnurlAuthServerUrl = Env.lnurlAuthServerUrl
            val lnurlAuthKeyDomain = Env.lnurlAuthKeyDomain
            val fixedHeaders = emptyMap<String, String>()
            Logger.verbose(
                "Building node with \n\t vssUrl: '$vssUrl'\n\t lnurlAuthServerUrl: '$lnurlAuthServerUrl'" +
                    "\n\t keyDomain: '${lnurlAuthKeyDomain.orEmpty()}'",
                context = TAG,
            )

            if (lnurlAuthServerUrl.isBlank()) {
                throw ServiceError.VssAuthRequired()
            }

            if (lnurlAuthKeyDomain != null) {
                return builder.buildWithVssStoreAndLnurlAuthKeyDomain(
                    vssUrl,
                    vssStoreId,
                    lnurlAuthServerUrl,
                    lnurlAuthKeyDomain,
                    fixedHeaders,
                )
            }
            return builder.buildWithVssStore(vssUrl, vssStoreId, lnurlAuthServerUrl, fixedHeaders)
        } finally {
            // TODO: cleanup sensitive data after implementing a `SecureString` value holder for Keychain return values
        }
    }

    /**
     * Reads the wallet secrets once and gives them to both the node and its VSS store id, so the store always
     * belongs to the wallet the node is built with.
     */
    internal fun applyWalletSecrets(builder: Builder, walletIndex: Int): String {
        val start = TimeSource.Monotonic.markNow()
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)
            ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
        Logger.debug("Read wallet secrets in '${start.elapsedNow().inWholeMilliseconds}ms'", context = TAG)
        builder.setEntropyBip39Mnemonic(mnemonic = mnemonic, passphrase = passphrase)
        return vssStoreIdProvider.getVssStoreId(walletIndex, mnemonic, passphrase)
    }

    private suspend fun Builder.configureGossipSource(customRgsServerUrl: String?) {
        val rgsServerUrl = customRgsServerUrl ?: settingsStore.data.first().rgsServerUrl
        if (rgsServerUrl != null) {
            Logger.info("Using gossip source: RGS server '$rgsServerUrl'", context = TAG)
            setGossipSourceRgs(rgsServerUrl)
        } else {
            Logger.info("Using gossip source: P2P", context = TAG)
            setGossipSourceP2p()
        }
    }

    private fun Builder.configureScorerSource() {
        val scorerUrl = Env.ldkScorerUrl ?: return
        Logger.info("Using pathfinding scores source: '$scorerUrl'", context = TAG)
        setPathfindingScoresSource(scorerUrl)
    }

    private suspend fun Builder.configureChainSource(customServerUrl: String? = null) {
        Env.regtestEsploraUrl?.let { esploraUrl ->
            Logger.info("Using onchain source Esplora url: '$esploraUrl'", context = TAG)
            chainElectrumUrl = null
            setChainSourceEsplora(
                serverUrl = esploraUrl,
                config = EsploraSyncConfig(
                    BackgroundSyncConfig(
                        onchainWalletSyncIntervalSecs = Env.walletSyncIntervalSecs,
                        lightningWalletSyncIntervalSecs = Env.walletSyncIntervalSecs,
                        feeRateCacheUpdateIntervalSecs = Env.walletSyncIntervalSecs,
                        additionalWalletSyncIntervalSecs = ADDITIONAL_WALLET_SYNC_INTERVAL_SECS,
                    ),
                ),
            )
            return
        }
        val serverUrl = customServerUrl ?: settingsStore.data.first().electrumServer
        Logger.info("Using onchain source Electrum Sever url: $serverUrl", context = TAG)
        chainElectrumUrl = serverUrl
        setChainSourceElectrum(
            serverUrl = serverUrl,
            config = ElectrumSyncConfig(
                BackgroundSyncConfig(
                    onchainWalletSyncIntervalSecs = Env.walletSyncIntervalSecs,
                    lightningWalletSyncIntervalSecs = Env.walletSyncIntervalSecs,
                    feeRateCacheUpdateIntervalSecs = Env.walletSyncIntervalSecs,
                    additionalWalletSyncIntervalSecs = ADDITIONAL_WALLET_SYNC_INTERVAL_SECS,
                ),
                connectionTimeoutSecs = Env.walletSyncTimeoutSecs,
                additionalWalletFullScanBatchSize = 100u,
                additionalWalletFullScanStopGap = 1000u,
            ),
        )
    }

    suspend fun start(timeout: Duration? = null, onEvent: NodeEventHandler? = null) {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        Logger.debug("Starting node…", context = TAG)

        ServiceQueue.LDK.background(ldkQueue) {
            try {
                runCatching { node.status() }.getOrNull()?.takeUnless { it.isRunning }?.let {
                    lightningSyncBeforeStart = it.latestLightningWalletSyncTimestamp
                }
                node.start()
                // Published before the queue returns, so a start whose caller was cancelled still shows it.
                Env.activeElectrumServerUrl.update { chainElectrumUrl }
            } catch (e: NodeException) {
                throw LdkError(e)
            } finally {
                isStartTried = true
            }
        }

        // start event listener after node started
        onEvent?.let { eventHandler ->
            shouldListenForEvents = true
            listenerJob = launch(EventListenerContext()) {
                runCatching {
                    Logger.debug("LDK event listener started", context = TAG)
                    if (timeout != null) {
                        withTimeout(timeout) { listenForEvents(node, eventHandler) }
                    } else {
                        listenForEvents(node, eventHandler)
                    }
                }.onFailure {
                    if (it !is CancellationException) {
                        Logger.error("LDK event listener error", it, context = TAG)
                    }
                }
            }
        }

        Logger.info("Node started", context = TAG)
    }

    /**
     * Loads the current wallet's Paykit Server accounts into the running node and unloads the ones it no longer wants.
     * Each account loads in its own LDK queue hop and lock hold: one takes about 2 s, and sends and Pubky auth
     * approvals must not wait behind all of them. Returns false when no node ran or it stopped before the accounts
     * loaded.
     */
    suspend fun reconcileWatchOnlyAccounts(syncAfterReconcile: Boolean = true): Boolean {
        val node = node ?: return false
        val configs = runSuspendCatching {
            watchOnlyAccountLifecycleCoordinator.withLock { unloadUnwantedWatchOnlyAccounts(node) }
        }.onFailure {
            Logger.error("Failed to unload Paykit Server accounts", it, context = TAG)
        }.getOrThrow() ?: return false

        // One account the node rejects must not keep the others from loading. A transient failure is rethrown ahead of
        // a rejected xpub so the caller retries it.
        val failures = mutableListOf<Throwable>()
        for (config in configs) {
            val isLoaded = runSuspendCatching { loadWatchOnlyAccount(node, config) }
                .onFailure {
                    Logger.error("Failed to load Paykit Server account '${config.accountIndex}'", it, context = TAG)
                    failures += it
                }
                .getOrDefault(true)
            // The node was stopped or replaced; nothing more loads into it.
            if (!isLoaded) return false
        }
        val retryable = failures.firstOrNull { !it.isRejectedPaykitServerAccount() }
        (retryable ?: failures.firstOrNull())?.let { throw it }

        if (syncAfterReconcile && configs.isNotEmpty()) {
            offLdkQueue(node) { if (node.status().isRunning) node.syncWallets() }
        }
        return true
    }

    /**
     * Whether the current wallet tracks any Paykit Server account or has one pending removal, which the node loads or
     * unloads after start. Reads under the
     * lifecycle lock so an approval that began before the node ran has saved its tracking first.
     */
    suspend fun hasTrackedWatchOnlyAccounts(): Boolean = watchOnlyAccountLifecycleCoordinator.withLock {
        val walletIndex = currentWalletIndex
        val state = watchOnlyAccountStore.loadReconciliationState()
        // A restore can leave removals pending that only the worker completes.
        state.accountsPendingRemoval.any { it.walletIndex == walletIndex } ||
            enabledOnchainWalletAccountConfigs(state.accounts, walletIndex).isNotEmpty()
    }

    /**
     * Unloads the accounts the store no longer wants and completes their pending removal in the same lock hold, so a
     * restore that queues new removals while accounts load is not cleared. Returns the accounts to load.
     */
    private suspend fun unloadUnwantedWatchOnlyAccounts(node: Node): List<OnchainWalletAccountConfig>? {
        val walletIndex = currentWalletIndex
        val reconciliationState = watchOnlyAccountStore.loadReconciliationState()
        val walletRecords = reconciliationState.accounts.filter { it.walletIndex == walletIndex }
        val accountsPendingRemoval = reconciliationState.accountsPendingRemoval.filter { it.walletIndex == walletIndex }
        val desiredConfigs = enabledOnchainWalletAccountConfigs(walletRecords, walletIndex)

        val unloaded = ServiceQueue.LDK.background(ldkQueue) {
            // The node may have been stopped and released while this waited for the queue.
            if (this@LightningService.node !== node) return@background false
            val managedKeys = (walletRecords + accountsPendingRemoval).mapNotNull { record ->
                when (record.addressType) {
                    WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE ->
                        accountKey(LdkAddressType.NATIVE_SEGWIT, record.accountIndex.toUInt())
                    else -> null
                }
            }.toSet()
            val desiredKeys = desiredConfigs.map { accountKey(it.addressType, it.accountIndex) }.toSet()
            node.listOnchainWalletAccounts().forEach { trackedAccount ->
                val key = accountKey(trackedAccount.addressType, trackedAccount.accountIndex)
                if (key in managedKeys && key !in desiredKeys) {
                    node.removeOnchainWalletAccount(trackedAccount.addressType, trackedAccount.accountIndex)
                }
            }
            true
        }
        if (!unloaded) return null
        if (accountsPendingRemoval.isNotEmpty()) watchOnlyAccountStore.completeReconciliation(walletIndex)
        return desiredConfigs
    }

    /** Returns false when `node` was stopped or replaced before the account loaded. */
    private suspend fun loadWatchOnlyAccount(node: Node, config: OnchainWalletAccountConfig): Boolean =
        watchOnlyAccountLifecycleCoordinator.withLock {
            // Tracking may have been turned off while the accounts before this one loaded.
            val records = watchOnlyAccountStore.loadReconciliationState().accounts
            if (config !in enabledOnchainWalletAccountConfigs(records, currentWalletIndex)) return@withLock true
            ServiceQueue.LDK.background(ldkQueue) {
                if (this@LightningService.node !== node) return@background false
                val isTracked = node.listOnchainWalletAccounts().any {
                    it.addressType == config.addressType && it.accountIndex == config.accountIndex
                }
                if (!isTracked) {
                    node.addOnchainWalletAccount(config.addressType, config.accountIndex, config.xpub)
                }
                node.onchainPayment().revealReceiveAddressesToAccount(
                    config.addressType,
                    config.accountIndex,
                    WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
                )
                true
            }
        }

    // Teardown must not be abandoned midway: a cancelled caller would leave the rust node alive and
    // let the GC free it later on the finalizer thread, racing the next node. This covers the whole
    // body, including the listener join, so cancellation during listener cleanup cannot skip it.
    suspend fun stop() = withContext(NonCancellable) {
        Env.activeElectrumServerUrl.update { null }
        shouldListenForEvents = false
        // A stop requested from inside an event handler runs on the listener job itself; joining it
        // here would deadlock, so let the loop exit on shouldListenForEvents instead.
        if (currentCoroutineContext()[EventListenerContext.Key] == null) {
            listenerJob?.cancelAndJoin()
        }
        listenerJob = null

        val node = this@LightningService.node ?: run {
            Logger.debug("Node already stopped", context = TAG)
            return@withContext
        }
        val monitor = runtimeMonitor

        Logger.debug("Stopping node…", context = TAG)
        // A node the app stops is not one that stopped itself.
        isStartTried = false
        stoppingNode = node
        try {
            for (lookup in balanceLookups) lookup.join()
            offLdkQueueLock.withLock {
                ServiceQueue.LDK.background(ldkQueue) {
                    runSuspendCatching { node.stop() }
                        .onFailure {
                            if (it !is NodeException.NotRunning) Logger.warn("Node stop error", it, context = TAG)
                        }
                    this@LightningService.node = null
                }
            }
        } finally {
            stoppingNode = null
        }
        // A stop can leave tasks detached, e.g. a VSS write that keeps retrying. ldk-node keeps their runtime
        // alive until they end, but the release returns before that, so a rebuilt node could run while the old
        // node's work still runs. Building the next node waits up to 60 s for the old node's VSS writes in
        // flight and drops any it starts later. In the background, kill the process instead; a cold start
        // restores everything. In the foreground, release as before.
        if (monitor.hasDetachedWork && isAppInBackground() && exitBeforeDetachedWorkOverlaps()) return@withContext
        releaseHandle(node)
        Logger.info("Node stopped", context = TAG)
    }

    private suspend fun exitBeforeDetachedWorkOverlaps(): Boolean {
        Logger.warn("Exiting process: node stop left ldk_node tasks detached while in background", context = TAG)
        // Cancelled before the wait, so WorkManager does not run the killed job again and start the app for it.
        cancelNodeStopWork()
        delay(EXIT_LOG_FLUSH_DELAY)
        if (!isAppInBackground()) {
            Logger.warn("Cancelled process exit: app returned to foreground", context = TAG)
            return false
        }
        exitProcess()
        return true
    }

    /**
     * Releases the rust handle instead of leaving it to the GC finalizer, keeping it off the
     * single-threaded LDK queue and off the lifecycle critical path.
     *
     * `free_node` waits a bounded time for the node's background tasks to drain, which can take tens
     * of seconds when a failed start left them wedged, so the wait here is bounded too and the release
     * is joined rather than run inline: cancelling a blocking FFI call does nothing, but abandoning the
     * join lets the caller continue while the release finishes on its own. [awaitNodeRelease] gates
     * the next rebuild or destructive storage work on the same job. After a timed-out stop, `free_node`
     * can return while detached work of the old node still runs.
     */
    private suspend fun releaseHandle(node: Node) {
        val release = launch(ioDispatcher) {
            paymentLookUpLock.withLock {
                runSuspendCatching { node.destroy() }
                    .onFailure { Logger.warn("Node handle release error", it, context = TAG) }
            }
        }
        releaseJob = release
        // Clear once done so a later gate check no-ops instead of joining a stale completed job.
        release.invokeOnCompletion { if (releaseJob === release) releaseJob = null }
        withTimeoutOrNull(NODE_RELEASE_TIMEOUT) { release.join() }
            ?: Logger.warn("Node handle release still pending after $NODE_RELEASE_TIMEOUT", context = TAG)
    }

    /** Whether the previous node's release has not returned yet. */
    val isNodeReleasePending: Boolean get() = releaseJob?.isActive == true

    /**
     * Blocks until the previous node's release ([releaseHandle] / `free_node`) has returned. It does
     * not wait for the old node's detached work, which can still run after a timed-out stop. The wait
     * is bounded: a stuck free_node throws rather than proceeding or blocking forever (which would
     * brick every future rebuild).
     */
    suspend fun awaitNodeRelease(timeout: Duration = NODE_RELEASE_GATE_TIMEOUT) {
        val release = releaseJob ?: return
        if (release.isActive) Logger.debug("Waiting for previous node release to finish…", context = TAG)
        withTimeoutOrNull(timeout) { release.join() }
            ?: run {
                Logger.error("Previous node release did not finish within $timeout", context = TAG)
                throw ServiceError.NodeReleaseTimeout()
            }
    }

    suspend fun wipeStorage(walletIndex: Int) {
        if (node != null) throw ServiceError.NodeStillRunning()
        awaitNodeRelease()
        Logger.warn("Wiping LDK storage…", context = TAG)
        if (!Path(Env.ldkStoragePath(walletIndex)).toFile().deleteRecursively()) {
            throw WalletStorageDeleteError()
        }
        Logger.info("LDK storage wiped", context = TAG)
    }

    suspend fun resetNetworkGraph(walletIndex: Int) {
        if (node != null) throw ServiceError.NodeStillRunning()
        awaitNodeRelease()
        Logger.warn("Resetting network graph cache…", context = TAG)
        val graphFile = networkGraphCacheFile(walletIndex)
        if (graphFile.exists()) {
            if (!graphFile.delete()) throw NetworkGraphCacheDeleteError()
            Logger.info("Network graph cache deleted", context = TAG)
        } else {
            Logger.info("No network graph cache found", context = TAG)
        }
    }

    fun networkGraphCacheModificationDate(walletIndex: Int): Long? {
        val graphFile = networkGraphCacheFile(walletIndex)
        return graphFile.takeIf { it.exists() }?.lastModified()
    }

    private fun networkGraphCacheFile(walletIndex: Int): File {
        return Path(Env.ldkStoragePath(walletIndex)).toFile().resolve("network_graph_cache")
    }

    /** Whether the routing data earlier versions stored was already deleted for the wallet in this storage. */
    fun isLegacyRoutingDataCleared(walletIndex: Int): Boolean = legacyRoutingDataClearedMarker(walletIndex).exists()

    /** Holds no data: without it the deletion is simply repeated. Wiping the storage removes it with the wallet. */
    fun markLegacyRoutingDataCleared(walletIndex: Int) {
        val marker = legacyRoutingDataClearedMarker(walletIndex)
        marker.parentFile?.mkdirs()
        marker.createNewFile()
    }

    /** Counts a cleanup attempt that failed or timed out and returns the count. A wipe removes it with the storage. */
    fun recordLegacyRoutingDataAttempt(walletIndex: Int): Int {
        val file = Path(Env.ldkStoragePath(walletIndex)).toFile().resolve("legacy_routing_data_attempts")
        val attempts = (runCatching { file.readText().trim().toInt() }.getOrDefault(0)) + 1
        file.parentFile?.mkdirs()
        file.writeText(attempts.toString())
        return attempts
    }

    private fun legacyRoutingDataClearedMarker(walletIndex: Int): File {
        return Path(Env.ldkStoragePath(walletIndex)).toFile().resolve("legacy_routing_data_cleared")
    }

    fun aresRequiredPeersInNetworkGraph(): Boolean {
        val node = this.node ?: return true
        // Without a channel the node routes nothing, and an empty graph is expected.
        if (node.listChannels().isEmpty()) return true
        val graph = node.networkGraph()

        val nodes = graph.listNodes().toSet()
        if (nodes.isEmpty()) {
            val rgsTimestamp = node.status().latestRgsSnapshotTimestamp
            if (rgsTimestamp != null) {
                Logger.warn("Network graph is empty despite RGS timestamp $rgsTimestamp", context = TAG)
                return false
            }
            Logger.debug("Network graph is empty, skipping validation", context = TAG)
            return true
        }

        // reset graph if missing channel counterparty
        val channels = node.listChannels().filter { it.isUsable }
        val missingCounterparties = channels.filter { it.counterpartyNodeId !in nodes }
        if (missingCounterparties.isNotEmpty()) {
            val ids = missingCounterparties.joinToString { it.counterpartyNodeId.take(NODE_ID_PREVIEW_LEN) }
            Logger.warn(
                "Network graph missing ${missingCounterparties.size} active channel counterparties: [$ids] " +
                    "(graphNodes=${nodes.size}, channels=${graph.listChannels().size})",
                context = TAG,
            )
            return false
        }

        Logger.debug("Network graph validated: '${channels.size}' channel counterparties present", context = TAG)
        return true
    }

    fun hasPublicChannels(nodeId: String): Boolean {
        val node = this.node ?: throw ServiceError.NodeNotSetup()
        return node.networkGraph().node(nodeId)?.channels?.isNotEmpty() == true
    }

    suspend fun sync() {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        Logger.verbose("Syncing LDK…", context = TAG)
        offLdkQueue(node) { node.syncWallets() } ?: throw ServiceError.NodeNotSetup()

        _syncStatusChanged.tryEmit(Unit)

        Logger.debug("LDK synced", context = TAG)
    }

    private suspend fun <T> offLdkQueue(node: Node, call: () -> T): T? = offLdkQueueLock.withLock {
        if (this.node !== node || stoppingNode === node) return@withLock null
        withContext(ioDispatcher) {
            runSuspendCatching { call() }.getOrElse { throw AppError(it) }
        }
    }

    /** Runs [block] on the LDK queue once any wallet sync in progress has ended, for calls using the wallet state. */
    private suspend fun <T> onLdkQueueAfterWalletSync(node: Node, block: suspend CoroutineScope.() -> T): T =
        offLdkQueueLock.withLock {
            if (this.node !== node || stoppingNode === node) throw ServiceError.NodeNotSetup()
            ServiceQueue.LDK.background(ldkQueue, block)
        }

    suspend fun sign(message: String): String {
        val node = this.node ?: throw ServiceError.NodeNotSetup()
        val msg = runCatching { message.uByteList }.getOrNull() ?: throw ServiceError.InvalidNodeSigningMessage()

        return ServiceQueue.LDK.background(ldkQueue) {
            node.signMessage(msg)
        }
    }

    suspend fun newAddress(): String {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return ServiceQueue.LDK.background(ldkQueue) {
            keychain.requireWalletRestoreComplete()
            node.onchainPayment().newAddress()
        }
    }

    suspend fun newAddressForType(addressType: AddressType): String {
        val addressInfo = newAddressInfoForType(addressType)
        return addressInfo.address
    }

    suspend fun newAddressInfoForType(addressType: AddressType): AddressDerivationInfo {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return ServiceQueue.LDK.background(ldkQueue) {
            keychain.requireWalletRestoreComplete()
            val addressInfo = node.onchainPayment().newAddressInfoForType(addressType.toLdkAddressType())
            AddressDerivationInfo(address = addressInfo.address, index = addressInfo.index.toInt())
        }
    }

    suspend fun addressInfoForType(addressType: AddressType, receiveIndex: Int): AddressDerivationInfo {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return ServiceQueue.LDK.background(ldkQueue) {
            val addressInfo = node.onchainPayment().addressInfoForTypeAtIndex(
                addressType.toLdkAddressType(),
                KeychainKind.EXTERNAL,
                receiveIndex.toUInt(),
            )
            AddressDerivationInfo(address = addressInfo.address, index = addressInfo.index.toInt())
        }
    }

    suspend fun addressInfosForType(
        addressType: AddressType,
        isChange: Boolean,
        startIndex: Int,
        count: Int,
        accountIndex: UInt = 0u,
    ): List<AddressDerivationInfo> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()
        val keychain = if (isChange) KeychainKind.INTERNAL else KeychainKind.EXTERNAL

        return ServiceQueue.LDK.background(ldkQueue) {
            node.onchainPayment()
                .addressInfosForAccount(
                    addressType.toLdkAddressType(),
                    accountIndex,
                    keychain,
                    startIndex.toUInt(),
                    count.toUInt(),
                )
                .map { AddressDerivationInfo(address = it.address, index = it.index.toInt()) }
        }
    }

    suspend fun listOnchainWalletAccounts(): List<OnchainWalletAccount> = ServiceQueue.LDK.background(ldkQueue) {
        val n = node ?: throw ServiceError.NodeNotSetup()
        n.listOnchainWalletAccounts()
    }

    suspend fun revealReceiveAddresses(toReceiveIndex: Int, forType: AddressType) {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        ServiceQueue.LDK.background(ldkQueue) {
            node.onchainPayment().revealReceiveAddressesTo(forType.toLdkAddressType(), toReceiveIndex.toUInt())
        }
    }

    // region peers
    /**
     * Disconnects stored peers we have nothing pending with, which also drops them from the peer store.
     * Skips the run while any closed channel still awaits its sweep, as a sweep does not name its peer.
     */
    suspend fun disconnectIdlePeers() {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        ServiceQueue.LDK.background(ldkQueue) {
            val balances = node.listBalances()
            val idlePeerIds = idlePeerIds(
                peers = node.listPeers(),
                channels = node.listChannels(),
                lightningBalances = balances.lightningBalances,
                pendingSweeps = balances.pendingBalancesFromChannelClosures,
            )
            for (nodeId in idlePeerIds) {
                runCatching { node.disconnect(nodeId) }
                    .onSuccess { Logger.info("Disconnected idle peer '$nodeId'", context = TAG) }
                    .onFailure { Logger.warn("Failed to disconnect idle peer '$nodeId'", it, context = TAG) }
            }
        }
    }

    suspend fun connectPeer(peer: PeerDetails): Result<Unit> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()
        val uri = peer.uri

        return ServiceQueue.LDK.background(ldkQueue) {
            try {
                Logger.debug("Connecting peer: $uri", context = TAG)
                node.connect(peer.nodeId, peer.address, persist = true)
                Logger.info("Peer connected: $uri", context = TAG)
                Result.success(Unit)
            } catch (e: NodeException) {
                val error = LdkError(e)
                Logger.error("Peer connect error: $uri", error, context = TAG)
                Result.failure(error)
            }
        }
    }

    suspend fun disconnectPeer(peer: PeerDetails): Result<Unit> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()
        val uri = peer.uri

        return ServiceQueue.LDK.background(ldkQueue) {
            try {
                Logger.debug("Disconnecting peer: $uri", context = TAG)
                node.disconnect(peer.nodeId)
                Logger.info("Peer disconnected: $uri", context = TAG)
                Result.success(Unit)
            } catch (e: NodeException) {
                Logger.warn("Peer disconnect error: $uri", LdkError(e), context = TAG)
                Result.failure(e)
            }
        }
    }

    // endregion

    // region channels
    suspend fun openChannel(
        peer: PeerDetails,
        channelAmountSats: ULong,
        pushToCounterpartySats: ULong? = null,
        channelConfig: ChannelConfig? = null,
    ): Result<OpenChannelResult> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return onLdkQueueAfterWalletSync(node) {
            keychain.requireWalletRestoreComplete()
            try {
                val pushToCounterpartyMsat = pushToCounterpartySats?.let { it * 1000u }
                Logger.debug("Initiating channel open (sats: '$channelAmountSats') with: '${peer.uri}'", context = TAG)

                val userChannelId = node.openChannel(
                    peer.nodeId,
                    peer.address,
                    channelAmountSats,
                    pushToCounterpartyMsat,
                    channelConfig,
                )

                val result = OpenChannelResult(
                    userChannelId,
                    peer,
                    channelAmountSats,
                    pushToCounterpartySats,
                    channelConfig,
                )

                Logger.info("Channel open initiated, result: $result", context = TAG)

                Result.success(result)
            } catch (e: NodeException) {
                val error = LdkError(e)
                Logger.error("Error initiating channel open", error, context = TAG)
                Result.failure(error)
            }
        }
    }

    suspend fun closeChannel(
        channel: ChannelDetails,
        force: Boolean = false,
        forceCloseReason: String? = null,
    ) {
        val node = this.node ?: throw ServiceError.NodeNotStarted()
        val channelId = channel.channelId
        val userChannelId = channel.userChannelId
        val counterpartyNodeId = channel.counterpartyNodeId

        try {
            ServiceQueue.LDK.background(ldkQueue) {
                keychain.requireWalletRestoreComplete()
                Logger.debug("Initiating channel close (force=$force): '$channelId'", context = TAG)
                if (force) {
                    node.forceCloseChannel(userChannelId, counterpartyNodeId, forceCloseReason.orEmpty())
                } else {
                    node.closeChannel(userChannelId, counterpartyNodeId)
                }
            }
            Logger.info("Channel close initiated (force=$force): '$channelId'", context = TAG)
        } catch (e: NodeException) {
            val error = LdkError(e)
            Logger.error("Failed to initiate channel close for '$channelId' with force '$force'", error, context = TAG)
            logCloseChannelPeerState(node, channel)
            throw LdkError(e)
        }
    }

    private fun logCloseChannelPeerState(node: Node, channel: ChannelDetails) {
        runCatching {
            val peer = node.listPeers().firstOrNull { it.nodeId == channel.counterpartyNodeId }
            Logger.info(
                "Collected close peer state for channel '${channel.channelId}': " +
                    "counterparty='${channel.counterpartyNodeId}', " +
                    "peerFound='${peer != null}', " +
                    "peerAddress='${peer?.address}', " +
                    "peerConnected='${peer?.isConnected}', " +
                    "peerPersisted='${peer?.isPersisted}'",
                context = TAG,
            )
        }.onFailure {
            Logger.warn("Failed to collect close peer state for channel '${channel.channelId}'", it, context = TAG)
        }
    }
    // endregion

    // region payments
    fun canReceive(): Boolean {
        val channels = this.channels
        if (channels == null) {
            Logger.warn("canReceive = false: Channels not available", context = TAG)
            return false
        }

        if (channels.none { it.isUsable }) {
            Logger.warn("canReceive = false: Found no LN channel usable to enable receive: '$channels'", context = TAG)
            return false
        }

        return true
    }

    suspend fun receive(
        sat: ULong? = null,
        description: String,
        expirySecs: UInt = Defaults.bolt11ExpirySec,
    ): String {
        return receiveMsats(amountMsat = sat?.let { it * 1000u }, description = description, expirySecs = expirySecs)
    }

    suspend fun receiveMsats(
        amountMsat: ULong? = null,
        description: String,
        expirySecs: UInt = Defaults.bolt11ExpirySec,
    ): String {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        val message = description

        return ServiceQueue.LDK.background(ldkQueue) {
            keychain.requireWalletRestoreComplete()
            val bolt11Invoice: Bolt11Invoice = if (amountMsat != null) {
                node.bolt11Payment()
                    .receive(
                        amountMsat = amountMsat,
                        description = Bolt11InvoiceDescription.Direct(description = message),
                        expirySecs = expirySecs,
                    )
            } else {
                node.bolt11Payment()
                    .receiveVariableAmount(
                        description = Bolt11InvoiceDescription.Direct(description = message),
                        expirySecs = expirySecs,
                    )
            }

            return@background bolt11Invoice.toString()
        }
    }

    /** Prepare without dispatch; the caller must durably retain the receipt before calling broadcast. */
    suspend fun prepareOnchainSend(
        address: Address,
        sats: ULong,
        satsPerVByte: ULong,
        utxosToSpend: List<SpendableUtxo>? = null,
        isMaxAmount: Boolean = false,
        walletIndex: Int = currentWalletIndex,
        paymentDeadlineAt: Instant? = null,
    ): PreparedOnchainSend = callOnchainSendAfterWalletSync {
        keychain.requireWalletRestoreComplete()
        ensurePaymentDeadline(paymentDeadlineAt)
        require(satsPerVByte > 0uL && satsPerVByte <= UInt.MAX_VALUE.toULong())
        if (currentWalletIndex != walletIndex) throw ServiceError.NodeNotSetup()
        val originalNode = node ?: throw ServiceError.NodeNotSetup()
        val prepared = if (isMaxAmount) {
            originalNode.onchainPayment().prepareSendAllToAddress(
                address,
                true,
                onchainFeeRateFactory(satsPerVByte),
            )
        } else {
            originalNode.onchainPayment().prepareSendToAddress(
                address,
                sats,
                onchainFeeRateFactory(satsPerVByte),
                utxosToSpend,
            )
        }
        val receipt = OnchainPreparedReceipt(
            prepared.txid(),
            prepared.inputs().map { OnchainSendInput(it.txid, it.vout) },
            address,
            prepared.recipientAmountSats(),
            miningFeeSats = prepared.miningFeeSats(),
        )
        PreparedOnchainSend(
            receipt,
            isCurrent = { currentWalletIndex == walletIndex && node === originalNode },
            discard = prepared::destroy,
        ) { beforeDispatch ->
            callOnchainSend {
                // Dispatch only through the handle that signed the original receipt.
                if (currentWalletIndex != walletIndex || node !== originalNode) throw ServiceError.NodeNotSetup()
                keychain.requireWalletRestoreComplete()
                ensurePaymentDeadline(paymentDeadlineAt)
                runSuspendCatching {
                    beforeDispatch()
                    keychain.requireWalletRestoreComplete()
                    if (currentWalletIndex != walletIndex || node !== originalNode) throw ServiceError.NodeNotSetup()
                }.getOrElse { throw PreparedOnchainSendRefused(it) }
                when (val result = prepared.broadcast()) {
                    is OnchainSendResult.Accepted -> OnchainSendOutcome.Accepted(result.txid)
                    is OnchainSendResult.Rejected -> OnchainSendOutcome.Rejected(result.txid, result.reason)
                    is OnchainSendResult.Unknown -> OnchainSendOutcome.Unknown(result.txid)
                }
            }
        }
    }

    suspend fun observedOriginalSendFee(attempt: OnchainSendAttempt): ULong? {
        check(attempt.hasPositiveEvidence && attempt.walletIndex == currentWalletIndex)
        val originalNode = node ?: throw ServiceError.NodeNotSetup()
        val txid = requireNotNull(attempt.txid)
        check(txid.lowercase() in attempt.candidateTxids)
        return callOnchainSend {
            check(currentWalletIndex == attempt.walletIndex && node === originalNode)
            val details = originalNode.getTransactionDetails(txid) ?: return@callOnchainSend null
            val fee = exactOriginalSendFee(details, requireNotNull(attempt.originalInputs)) {
                originalNode.getTransactionDetails(it)
            }
            check(currentWalletIndex == attempt.walletIndex && node === originalNode)
            fee
        }
    }

    /**
     * Whether the wallet knows none of the attempt's candidates while it still knows the transactions its coins
     * came from. A candidate that reached the mempool or the chain spends wallet coins, so a sync adds it.
     */
    suspend fun walletKnowsNoCandidate(attempt: OnchainSendAttempt): Boolean {
        val originalNode = node ?: throw ServiceError.NodeNotSetup()
        val inputs = attempt.originalInputs.orEmpty()
        if (inputs.isEmpty() || attempt.walletIndex != currentWalletIndex) return false
        return callOnchainSend {
            if (currentWalletIndex != attempt.walletIndex || node !== originalNode) throw ServiceError.NodeNotSetup()
            attempt.candidateTxids.none { originalNode.getTransactionDetails(it) != null } &&
                inputs.all { originalNode.getTransactionDetails(it.txid) != null }
        }
    }

    /** Whether one of the original's coins is no longer spendable, so a transaction the wallet knows spent it. */
    suspend fun originalCoinSpentElsewhere(attempt: OnchainSendAttempt): Boolean {
        val original = attempt.originalInputs.orEmpty()
        if (original.isEmpty()) return false
        val spendable = listSpendableOutputs().getOrThrow()
            .map { OnchainSendInput(it.outpoint.txid, it.outpoint.vout) }
            .toSet()
        return original.any { it !in spendable }
    }

    suspend fun getTransactionDetails(txid: String, walletIndex: Int): TransactionDetails? {
        val originalNode = node ?: return null
        if (currentWalletIndex != walletIndex) return null
        val details = callOnchainSend {
            if (currentWalletIndex != walletIndex || node !== originalNode) return@callOnchainSend null
            originalNode.getTransactionDetails(txid)
        }
        if (currentWalletIndex != walletIndex || node !== originalNode) return null
        return details
    }

    suspend fun walletKnowsTransaction(txid: String): Boolean {
        val originalNode = node ?: return false
        return callOnchainSend { originalNode.getTransactionDetails(txid) != null }
    }

    /**
     * Spends the original's coins back to the wallet at a fee above every candidate's, so the release replaces any
     * copy of the original a node still holds, and no candidate can confirm once it does.
     */
    suspend fun prepareRelease(attempt: OnchainSendAttempt, address: String): PreparedOnchainSend {
        val original = attempt.originalInputs.orEmpty().toSet()
        // Only confirmed coins join the original's: nodes holding a candidate refuse a replacement that adds an
        // unconfirmed input (BIP125 rule 2), and an unconfirmed parent can still be replaced or evicted.
        val confirmedTxids = listPayments().orEmpty().mapNotNull { payment ->
            (payment.kind as? PaymentKind.Onchain)?.takeIf { it.status is ConfirmationStatus.Confirmed }?.txid
        }.toSet()
        val spendable = listSpendableOutputs().getOrThrow().filter {
            OnchainSendInput(it.outpoint.txid, it.outpoint.vout) in original || it.outpoint.txid in confirmedTxids
        }
        val inputSets = releaseInputSets(spendable, original)
        if (inputSets.isEmpty() || attempt.walletIndex != currentWalletIndex) throw ServiceError.NodeNotSetup()
        val originalCoins = inputSets.first().map { OnchainSendInput(it.outpoint.txid, it.outpoint.vout) }.toSet()
        var lastError: Throwable = ServiceError.NodeNotSetup()
        for (utxos in inputSets) {
            var feeRate = maxOf(attempt.feeRateSatsPerVByte, attempt.candidateFeeRates.values.maxOrNull() ?: 0uL) + 2uL
            var feeAttemptsLeft = RELEASE_FEE_ATTEMPTS
            while (feeAttemptsLeft-- > 0) {
                val prepared = runSuspendCatching {
                    prepareOnchainSend(
                        address = address,
                        sats = RELEASE_AMOUNT_SATS,
                        satsPerVByte = feeRate,
                        utxosToSpend = utxos,
                        walletIndex = attempt.walletIndex,
                    )
                }.getOrElse {
                    // These coins cannot fund the release at this fee; try the next, larger set.
                    lastError = it
                    null
                } ?: break
                // Every spendable original coin must go, so no candidate can still confirm.
                val spendsOriginal = prepared.receipt.inputs.containsAll(originalCoins)
                if (spendsOriginal && releaseOutbids(prepared.receipt, attempt)) return prepared
                prepared.release()
                check(spendsOriginal)
                feeRate *= 2uL
            }
        }
        throw lastError
    }

    internal suspend fun <T> callOnchainSend(block: suspend () -> T): T =
        ServiceQueue.LDK.background(ldkQueue) { runSuspendCatching { block() } }.getOrThrow()

    /** A send is built from the wallet state, so it waits for a sync in progress, which holds the lock. */
    private suspend fun <T> callOnchainSendAfterWalletSync(block: suspend () -> T): T =
        offLdkQueueLock.withLock {
            if (stoppingNode != null && stoppingNode === node) throw ServiceError.NodeNotSetup()
            callOnchainSend(block)
        }

    /**
     * Pays [bolt11], checking [isAuthorizedAtSubmission] on the node's queue right before the payment is submitted,
     * after any wait behind other node work such as a node build. Throws
     * [ServiceError.PaymentStoppedAtSubmission] when false.
     */
    suspend fun send(
        bolt11: String,
        sats: ULong?,
        paymentDeadlineAt: Instant?,
        maxTotalRoutingFeeMsat: ULong?,
        isAuthorizedAtSubmission: suspend () -> Boolean,
    ): PaymentId {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        Logger.debug("Paying bolt11: $bolt11", context = TAG)

        val bolt11Invoice = runCatching { Bolt11Invoice.fromStr(bolt11) }
            .getOrElse { throw LdkError(it as NodeException) }

        return ServiceQueue.LDK.background(ldkQueue) {
            keychain.requireWalletRestoreComplete()
            ensurePaymentDeadline(paymentDeadlineAt)
            if (!isAuthorizedAtSubmission()) throw ServiceError.PaymentStoppedAtSubmission()
            runCatching {
                val routeParameters = maxTotalRoutingFeeMsat?.let(::routeParametersWithFeeCap)
                when (sats != null) {
                    true -> node.bolt11Payment().sendUsingAmount(bolt11Invoice, sats * 1000u, routeParameters)
                    else -> node.bolt11Payment().send(bolt11Invoice, routeParameters)
                }
            }
        }.onFailure {
            loggerLdk.dumpNetworkGraphInfo(node, bolt11)
        }.getOrThrow()
    }

    /** LDK's default route parameters with the total routing fee capped at [maxTotalRoutingFeeMsat]. */
    private fun routeParametersWithFeeCap(maxTotalRoutingFeeMsat: ULong) = RouteParametersConfig(
        maxTotalRoutingFeeMsat = maxTotalRoutingFeeMsat,
        maxTotalCltvExpiryDelta = DEFAULT_MAX_TOTAL_CLTV_EXPIRY_DELTA,
        maxPathCount = DEFAULT_MAX_PATH_COUNT,
        maxChannelSaturationPowerOfHalf = DEFAULT_MAX_CHANNEL_SATURATION_POWER_OF_HALF,
    )

    private fun ensurePaymentDeadline(paymentDeadlineAt: Instant?) {
        if (paymentDeadlineAt != null && clock.now() > paymentDeadlineAt) {
            throw ServiceError.PaymentDeadlineExpired()
        }
    }

    suspend fun estimateRoutingFees(bolt11: String): Result<ULong> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return ServiceQueue.LDK.background(ldkQueue) {
            return@background runCatching {
                val invoice = Bolt11Invoice.fromStr(bolt11)
                val feesMsat = node.bolt11Payment().estimateRoutingFees(invoice)
                val feeSat = msatFloorOf(feesMsat)
                Result.success(feeSat)
            }.getOrElse {
                Result.failure(if (it is NodeException) LdkError(it) else it)
            }
        }
    }

    suspend fun estimateRoutingFeesForAmount(bolt11: String, amountSats: ULong): Result<ULong> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return ServiceQueue.LDK.background(ldkQueue) {
            return@background runCatching {
                val invoice = Bolt11Invoice.fromStr(bolt11)
                val amountMsat = amountSats * 1000u
                val feesMsat = node.bolt11Payment().estimateRoutingFeesUsingAmount(invoice, amountMsat)
                val feeSat = msatFloorOf(feesMsat)
                Result.success(feeSat)
            }.getOrElse {
                Result.failure(if (it is NodeException) LdkError(it) else it)
            }
        }
    }
    // endregion

    // region probing
    suspend fun sendProbes(bolt11: String): Result<Set<PaymentId>> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        val bolt11Invoice = runCatching { Bolt11Invoice.fromStr(bolt11) }
            .getOrElse { throw LdkError(it as NodeException) }

        val invoiceAmountMsat = bolt11Invoice.amountMilliSatoshis()
        Logger.debug(
            "sendProbes: invoiceAmountMsat=$invoiceAmountMsat (${invoiceAmountMsat?.let { msatFloorOf(it) }} sats)",
            context = TAG
        )

        return ServiceQueue.LDK.background(ldkQueue) {
            runCatching {
                val handles = node.bolt11Payment().sendProbes(bolt11Invoice, null)
                Result.success(handles.map { it.paymentId }.toSet())
            }.getOrElse {
                dumpNetworkGraphInfo(bolt11)
                Result.failure(if (it is NodeException) LdkError(it) else it)
            }
        }
    }

    suspend fun sendProbesUsingAmount(bolt11: String, amountMsat: ULong): Result<Set<PaymentId>> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        val bolt11Invoice = runCatching { Bolt11Invoice.fromStr(bolt11) }
            .getOrElse { throw LdkError(it as NodeException) }

        val invoiceAmountMsat = bolt11Invoice.amountMilliSatoshis()
        Logger.debug(
            "sendProbesUsingAmount: customAmountMsat=$amountMsat (${msatFloorOf(amountMsat)} sats), " +
                "invoiceAmountMsat=$invoiceAmountMsat (${invoiceAmountMsat?.let { msatFloorOf(it) }} sats)",
            context = TAG
        )

        return ServiceQueue.LDK.background(ldkQueue) {
            runCatching {
                val handles = node.bolt11Payment().sendProbesUsingAmount(bolt11Invoice, amountMsat, null)
                Result.success(handles.map { it.paymentId }.toSet())
            }.getOrElse {
                dumpNetworkGraphInfo(bolt11)
                Result.failure(if (it is NodeException) LdkError(it) else it)
            }
        }
    }

    suspend fun sendKeysendProbe(nodeId: PublicKey, amountMsat: ULong): Result<Set<PaymentId>> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        Logger.debug(
            "Sending keysend probe to nodeId='$nodeId' amountMsat='$amountMsat' (${msatFloorOf(amountMsat)} sats)",
            context = TAG,
        )

        return ServiceQueue.LDK.background(ldkQueue) {
            runCatching {
                val handles = node.spontaneousPayment().sendProbes(amountMsat, nodeId)
                Result.success(handles.map { it.paymentId }.toSet())
            }.getOrElse {
                Result.failure(if (it is NodeException) LdkError(it) else it)
            }
        }
    }
    // endregion

    private fun scorerFeeParameters(): ScoringFeeParameters = DEFAULT_SCORING_FEE_PARAMETERS.copy(
        basePenaltyMsat = SCORING_BASE_PENALTY_MSAT,
        liquidityPenaltyMultiplierMsat = SCORING_LIQUIDITY_PENALTY_MULTIPLIER_MSAT,
        liquidityPenaltyAmountMultiplierMsat = SCORING_LIQUIDITY_PENALTY_AMOUNT_MULTIPLIER_MSAT,
        historicalLiquidityPenaltyAmountMultiplierMsat =
        SCORING_HISTORICAL_LIQUIDITY_PENALTY_AMOUNT_MULTIPLIER_MSAT,
        consideredImpossiblePenaltyMsat = SCORING_CONSIDERED_IMPOSSIBLE_PENALTY_MSAT,
    )

    // region utxo selection
    suspend fun listSpendableOutputs(): Result<List<SpendableUtxo>> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return ServiceQueue.LDK.background(ldkQueue) {
            return@background runCatching {
                val result = node.onchainPayment().listSpendableOutputs()
                Result.success(result)
            }.getOrElse {
                Result.failure(if (it is NodeException) LdkError(it) else it)
            }
        }
    }

    suspend fun selectUtxosWithAlgorithm(
        targetAmountSats: ULong,
        satsPerVByte: ULong,
        algorithm: CoinSelectionAlgorithm,
        utxos: List<SpendableUtxo>?,
    ): Result<List<SpendableUtxo>> {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return ServiceQueue.LDK.background(ldkQueue) {
            runCatching {
                val result = node.onchainPayment().selectUtxosWithAlgorithm(
                    targetAmountSats = targetAmountSats,
                    feeRate = FeeRate.fromSatPerVbUnchecked(satsPerVByte),
                    algorithm = algorithm,
                    utxos = utxos,
                )
                Result.success(result)
            }.getOrElse {
                Result.failure(if (it is NodeException) LdkError(it) else it)
            }
        }
    }
    // endregion

    // region boost
    suspend fun bumpFeeByRbf(txid: Txid, satsPerVByte: ULong): Txid {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        Logger.info("RBF for txid='$txid' using satsPerVByte='$satsPerVByte'", context = TAG)

        return onLdkQueueAfterWalletSync(node) {
            keychain.requireWalletRestoreComplete()
            return@onLdkQueueAfterWalletSync try {
                node.onchainPayment().bumpFeeByRbf(
                    txid = txid,
                    feeRate = FeeRate.fromSatPerVbUnchecked(satsPerVByte),
                )
            } catch (e: NodeException) {
                throw LdkError(e)
            }
        }
    }

    /** Boosts a payment this wallet received by spending it to the wallet's own change address, given to nobody. */
    suspend fun accelerateByCpfp(txid: Txid, satsPerVByte: ULong): Txid {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        Logger.info("CPFP for txid='$txid' using satsPerVByte='$satsPerVByte'", context = TAG)

        return onLdkQueueAfterWalletSync(node) {
            keychain.requireWalletRestoreComplete()
            return@onLdkQueueAfterWalletSync try {
                node.onchainPayment().accelerateByCpfp(
                    txid = txid,
                    feeRate = onchainFeeRateFactory(satsPerVByte),
                    destinationAddress = null,
                )
            } catch (e: NodeException) {
                throw LdkError(e)
            }
        }
    }
    // endregion

    // region fee
    suspend fun calculateCpfpFeeRate(parentTxid: Txid): FeeRate {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        Logger.debug("Calculating CPFP fee for parentTxid $parentTxid", context = TAG)

        return ServiceQueue.LDK.background(ldkQueue) {
            return@background try {
                node.onchainPayment().calculateCpfpFeeRate(
                    parentTxid = parentTxid,
                    urgent = true
                )
            } catch (e: NodeException) {
                throw LdkError(e)
            }
        }
    }

    suspend fun calculateTotalFee(
        address: Address,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxosToSpend: List<SpendableUtxo>? = null,
    ): ULong {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return ServiceQueue.LDK.background(ldkQueue) {
            return@background runCatching {
                node.onchainPayment().calculateTotalFee(
                    address = address,
                    amountSats = amountSats,
                    feeRate = FeeRate.fromSatPerVbUnchecked(satsPerVByte),
                    utxosToSpend = utxosToSpend,
                ).also {
                    Logger.debug(
                        "Calculated fee='$it' for $amountSats sats to $address, satsPerVByte=$satsPerVByte",
                        context = TAG,
                    )
                }
            }.getOrElse {
                Logger.warn(
                    "Error calculating fee for $amountSats sats to $address, " +
                        "${utxosToSpend?.size} UTXOs, satsPerVByte=$satsPerVByte",
                    context = TAG,
                    e = it,
                )

                throw if (it is NodeException) LdkError(it) else it
            }
        }
    }

    /** Estimates the fee for a send-all (drain) transaction */
    suspend fun estimateSendAllFee(
        address: Address,
        satsPerVByte: ULong,
    ): ULong {
        val node = this.node ?: throw ServiceError.NodeNotSetup()

        return ServiceQueue.LDK.background(ldkQueue) {
            node.onchainPayment().calculateSendAllFee(
                address = address,
                retainReserves = true,
                feeRate = FeeRate.fromSatPerVbUnchecked(satsPerVByte),
            )
        }
    }
    // endregion

    // region events
    // Volatile: written by stop()/startEventListener() and read by the listener loop on another thread.
    @Volatile
    private var shouldListenForEvents = true

    suspend fun startEventListener(onEvent: NodeEventHandler? = null): Result<Unit> = runSuspendCatching {
        val node = this.node ?: throw ServiceError.NodeNotSetup()
        // A re-arm requested from inside an event handler runs on the listener job itself: joining it
        // would deadlock and relaunching would double-poll the node. Skip re-arming and keep the
        // running listener. This drops the passed onEvent, which is safe only because the callers
        // (LightningRepo.start) always re-arm with the same dispatch handler the listener already runs.
        if (currentCoroutineContext()[EventListenerContext.Key] != null) return@runSuspendCatching
        listenerJob?.cancelAndJoin()
        shouldListenForEvents = true
        listenerJob = launch(EventListenerContext()) {
            runCatching {
                Logger.debug("LDK event listener started", context = TAG)
                listenForEvents(node, onEvent)
            }.onFailure {
                if (it !is CancellationException) {
                    Logger.error("LDK event listener error", it, context = TAG)
                }
            }
        }
    }

    private suspend fun listenForEvents(node: Node, onEvent: NodeEventHandler? = null) = withContext(bgDispatcher) {
        // Key the loop on node identity, not just the shared flag: a handler-triggered stop nulls
        // and frees this node, and a racing start() could flip shouldListenForEvents back on. Without
        // the identity check the loop would call nextEventAsync() on the freed node.
        while (shouldListenForEvents && node === this@LightningService.node) {
            ensureActive()

            val event = runCatching { node.nextEventAsync() }.getOrElse {
                Logger.warn("Event listener stopping: node stopped", it, context = TAG)
                return@withContext
            }

            Logger.debug("LDK event fired: ${jsonLogOf(event)}", context = TAG)
            runCatching { node.eventHandled() }
                .onSuccess { Logger.verbose("LDK eventHandled: '$event'", context = TAG) }
                .onFailure {
                    Logger.verbose("LDK eventHandled error: '$event'", it, context = TAG)
                    // A node that panicked refuses the event, which stays first in the queue and would come back at
                    // once, so leave it for the next node. A running node whose write failed has removed it, and an
                    // equal event may follow.
                    if (node.nextEvent() == event && !node.status().isRunning) {
                        Logger.warn("Event listener stopping: node refused a handled event", it, context = TAG)
                        return@withContext
                    }
                }
            onEvent?.invoke(event)
        }
    }
    // endregion

    /** Runs off the LDK queue: each lookup is an Electrum round trip, and Paykit checks many addresses at once. */
    suspend fun getAddressBalance(address: String): ULong = coroutineScope {
        val node = this@LightningService.node ?: throw ServiceError.NodeNotSetup()
        val lookup = coroutineContext.job
        // Before the check, so that a stop either is seen by it or waits for this lookup.
        balanceLookups += lookup
        try {
            withContext(ioDispatcher) {
                // In this order, as a stop clears the node first.
                if (stoppingNode === node || this@LightningService.node !== node) throw ServiceError.NodeNotSetup()
                runCatching {
                    node.getAddressBalance(addressStr = address)
                }.onFailure {
                    Logger.error("Error getting address balance for address: '$address'", it, context = TAG)
                }.getOrElse { throw AppError(it) }
            }
        } finally {
            balanceLookups -= lookup
        }
    }

    // A sync in flight would apply its result to the wallet these change, or move the balance they read
    suspend fun getBalanceForAddressType(addressType: AddressType): AddressTypeBalance {
        val n = node ?: throw ServiceError.NodeNotSetup()
        return onLdkQueueAfterWalletSync(n) { n.getBalanceForAddressType(addressType.toLdkAddressType()) }
    }

    suspend fun setPrimaryAddressType(addressType: AddressType) = onLdkQueueAfterWalletSync(
        node ?: throw ServiceError.NodeNotSetup(),
    ) {
        val n = node ?: throw ServiceError.NodeNotSetup()
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name) ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
        n.setPrimaryAddressTypeWithMnemonic(addressType.toLdkAddressType(), mnemonic, passphrase)
    }

    suspend fun addAddressTypeToMonitor(addressType: AddressType) = onLdkQueueAfterWalletSync(
        node ?: throw ServiceError.NodeNotSetup(),
    ) {
        val n = node ?: throw ServiceError.NodeNotSetup()
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name) ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
        n.addAddressTypeToMonitorWithMnemonic(addressType.toLdkAddressType(), mnemonic, passphrase)
    }

    suspend fun removeAddressTypeFromMonitor(addressType: AddressType) = onLdkQueueAfterWalletSync(
        node ?: throw ServiceError.NodeNotSetup(),
    ) {
        val n = node ?: throw ServiceError.NodeNotSetup()
        n.removeAddressTypeFromMonitor(addressType.toLdkAddressType())
    }

    suspend fun listMonitoredAddressTypes(): List<AddressType> = ServiceQueue.LDK.background(ldkQueue) {
        val n = node ?: throw ServiceError.NodeNotSetup()
        n.listMonitoredAddressTypes().map { it.toBitkitAddressType() }
    }

    private fun AddressType.toLdkAddressType(): LdkAddressType = when (this) {
        AddressType.P2PKH -> LdkAddressType.LEGACY
        AddressType.P2SH -> LdkAddressType.NESTED_SEGWIT
        AddressType.P2WPKH -> LdkAddressType.NATIVE_SEGWIT
        AddressType.P2TR -> LdkAddressType.TAPROOT
        else -> LdkAddressType.NATIVE_SEGWIT
    }

    // region state
    val nodeId: String? get() = node?.nodeId()
    val balances: BalanceDetails? get() = node?.listBalances()
    val status: NodeStatus? get() = node?.status()

    /** A node a start was tried on that is not running: ldk-node stops one after a panic, and it cannot start again. */
    val hasStoppedNode: Boolean get() = isStartTried && status?.isRunning == false
    val config: Config? get() = node?.config()
    val peers: List<PeerDetails>? get() = node?.listPeers()
    val channels: List<ChannelDetails>? get() = node?.listChannels()

    /** The node's record of [paymentId] now, without waiting for its other work, for a check on the LDK queue. */
    fun payment(paymentId: PaymentId): PaymentDetails? = node?.payment(paymentId)

    /** The node's own Lightning payment of [paymentHash] if it went through, see [sentPayment]. */
    suspend fun paidSend(paymentHash: String): PaymentDetails? =
        sentPayment(paymentHash)?.takeIf { it.status == PaymentStatus.SUCCEEDED }

    /**
     * The node's own Lightning payment of [paymentHash] as it stands. The node records how it ended before it tells of
     * it, and a retry replaces the record. Unlike [listPayments] it waits for no wallet sync. Null says nothing of the
     * payment: only the list does then.
     */
    suspend fun sentPayment(paymentHash: String): PaymentDetails? {
        val node = this.node ?: return null
        val payment = paymentLookUpLock.withLock {
            if (this.node !== node || stoppingNode === node) return null
            withContext(ioDispatcher) { runSuspendCatching { node.payment(paymentHash) }.getOrNull() }
        }
        return payment?.takeIf {
            it.direction == PaymentDirection.OUTBOUND &&
                (it.kind as? PaymentKind.Bolt11)?.hash.equals(paymentHash, ignoreCase = true)
        }
    }

    /**
     * Whether the node's record of [paymentHash] is of a payment to this wallet, whose own invoice it refuses to pay.
     * It records that as it makes the invoice, so it never sent a payment of one.
     */
    suspend fun isOwnInvoice(paymentHash: String): Boolean {
        val node = this.node ?: return false
        return paymentLookUpLock.withLock {
            if (this.node !== node || stoppingNode === node) return false
            withContext(ioDispatcher) {
                runSuspendCatching { node.payment(paymentHash)?.direction }.getOrNull() == PaymentDirection.INBOUND
            }
        }
    }

    /**
     * When the node's record of its failed Lightning payment of [paymentHash] last changed, in epoch seconds, or 0 when
     * it has no record of one. Null when the node can't tell, or has the payment as pending or paid.
     */
    suspend fun failedSendAt(paymentHash: String): Long? {
        val node = this.node ?: return null
        return paymentLookUpLock.withLock {
            if (this.node !== node || stoppingNode === node) return null
            withContext(ioDispatcher) {
                runSuspendCatching {
                    val payment = node.payment(paymentHash) ?: return@runSuspendCatching 0L
                    val isFailed = payment.direction == PaymentDirection.OUTBOUND &&
                        payment.status == PaymentStatus.FAILED
                    payment.latestUpdateTimestamp.toLong().takeIf { isFailed }
                }.getOrNull()
            }
        }
    }

    /** Lists the payments once any wallet sync in progress has ended, as a sync updates the payments last. */
    suspend fun listPayments(): List<PaymentDetails>? {
        val node = this.node ?: return null
        return offLdkQueue(node) { node.listPayments() }
    }

    /** What can still move the node's sends, or null unless it runs and has synced since it started. */
    suspend fun sendOutlook(): LdkSendOutlook? {
        val node = this.node ?: return null
        return offLdkQueue(node) {
            val status = node.status()
            val syncedAt = status.latestLightningWalletSyncTimestamp
            if (!status.isRunning || syncedAt == null || syncedAt == lightningSyncBeforeStart) return@offLdkQueue null
            sendOutlookOf(
                height = status.currentBestBlock.height,
                balances = node.listBalances().lightningBalances,
                openChannelIds = node.listChannels().mapTo(mutableSetOf()) { it.channelId },
            )
        }
    }
    // endregion

    // region debug

    fun getNetworkGraphInfo(): NetworkGraphInfo? {
        val node = this.node ?: return null

        return runCatching {
            val graph = node.networkGraph()
            NetworkGraphInfo(
                nodeCount = graph.listNodes().size,
                channelCount = graph.listChannels().size,
                latestRgsSyncTimestamp = node.status().latestRgsSnapshotTimestamp,
            )
        }.onFailure {
            Logger.error("Failed to get network graph info", it, context = TAG)
        }.getOrNull()
    }

    private fun dumpNetworkGraphInfo(bolt11: String) {
        val node = this.node ?: return
        loggerLdk.dumpNetworkGraphInfo(node, bolt11)
    }

    suspend fun exportNetworkGraphToFile(
        outputDir: String,
        fileName: String = "network_graph_nodes.txt",
    ): Result<File> {
        val node = this.node ?: return Result.failure(ServiceError.NodeNotSetup())
        return loggerLdk.exportNetworkGraphToFile(node, outputDir, fileName)
    }

    // endregion
}

@Serializable
data class NetworkGraphInfo(
    val nodeCount: Int,
    val channelCount: Int,
    val latestRgsSyncTimestamp: ULong?,
)

class NetworkGraphCacheDeleteError : AppError("Failed to delete network graph cache")

class WalletStorageDeleteError : AppError("Failed to delete wallet node storage")

/** Exact signed transaction inputs/prevouts, never an estimate or a backend-absence inference. */
internal fun exactOriginalSendFee(
    details: TransactionDetails,
    originalInputs: List<OnchainSendInput>,
    previous: (String) -> TransactionDetails?,
): ULong? {
    val inputs = details.inputs.map { OnchainSendInput(it.txid, it.vout) }
    check(inputs.isNotEmpty() && inputs.distinct().size == inputs.size && inputs.toSet() == originalInputs.toSet())
    fun checkedSum(values: List<Long>): ULong = values.fold(0uL) { sum, value ->
        check(value >= 0 && ULong.MAX_VALUE - sum >= value.toULong())
        sum + value.toULong()
    }
    val inputValues = inputs.map { input ->
        val parent = previous(input.txid) ?: return null
        parent.outputs.single { it.n == input.vout }.value
    }
    val inputTotal = checkedSum(inputValues)
    val outputTotal = checkedSum(details.outputs.map { it.value })
    check(inputTotal >= outputTotal)
    return inputTotal - outputTotal
}

private fun isProcessInBackground(): Boolean = App.currentActivity?.hasStartedActivity != true

/**
 * Flags a node whose stop timed out and left tracked tasks detached on its tokio runtime.
 *
 * ldk-node reports this only through its log, as an `ERROR` from `ldk_node::runtime` starting with
 * "Detaching" (background tasks, cancellable background tasks, or the event processor).
 */
internal class NodeRuntimeMonitor {
    companion object {
        private const val RUNTIME_MODULE = "ldk_node::runtime"
        private const val DETACHING_PREFIX = "Detaching "
    }

    private val detached = AtomicBoolean(false)

    val hasDetachedWork: Boolean get() = detached.get()

    fun onLog(record: LogRecord) {
        if (record.level != LdkLogLevel.ERROR) return
        if (!record.modulePath.startsWith(RUNTIME_MODULE)) return
        if (!record.args.startsWith(DETACHING_PREFIX)) return
        detached.set(true)
    }
}

/**
 * What can still move the node's sends by its [balances]. They don't name an HTLC too small for an output of its own,
 * which shows only in what the channel rounds off, and not each one of a channel whose close isn't settled on chain.
 */
internal fun sendOutlookOf(
    height: UInt,
    balances: List<LightningBalance>,
    openChannelIds: Set<String>,
) = LdkSendOutlook(
    height = height.toLong(),
    openHashes = balances.mapNotNullTo(mutableSetOf()) {
        when (it) {
            is LightningBalance.ContentiousClaimable -> it.paymentHash.lowercase()
            is LightningBalance.MaybeTimeoutClaimableHtlc -> it.paymentHash.lowercase()
            is LightningBalance.MaybePreimageClaimableHtlc -> it.paymentHash.lowercase()
            else -> null
        }
    },
    hasUnnamed = balances.any {
        it.channelId() !in openChannelIds ||
            it is LightningBalance.ClaimableOnChannelClose && it.outboundPaymentHtlcRoundedMsat > 0uL
    },
)
