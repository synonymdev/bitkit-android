package to.bitkit.repositories

import android.content.Context
import androidx.compose.runtime.Stable
import com.synonym.bitkitcore.AccountType
import com.synonym.bitkitcore.CompletedTransaction
import com.synonym.bitkitcore.JadeDeviceInfo
import com.synonym.bitkitcore.JadeException
import com.synonym.bitkitcore.JadeState
import com.synonym.bitkitcore.JadeTransportKind
import com.synonym.bitkitcore.JadeVersionInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.HwWalletStore
import to.bitkit.data.PendingNameUpdate
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.isJadeDeviceBusy
import to.bitkit.ext.isJadeDeviceLocked
import to.bitkit.ext.isJadeUserCancellation
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.HwConnectedDevice
import to.bitkit.models.HwDeviceState
import to.bitkit.models.HwFundingAddressType
import to.bitkit.models.HwNearbyDevice
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.KnownDevice
import to.bitkit.models.Network
import to.bitkit.models.TransportType
import to.bitkit.models.conflictingJade
import to.bitkit.models.findHardwareWalletId
import to.bitkit.models.isBlePath
import to.bitkit.models.isReplacedBy
import to.bitkit.models.jadeFundingWalletId
import to.bitkit.models.legacyJadeWalletIds
import to.bitkit.models.matches
import to.bitkit.models.toJadeNetwork
import to.bitkit.models.walletKey
import to.bitkit.models.withHardwareWalletIds
import to.bitkit.services.JadeService
import to.bitkit.services.JadeTransport
import to.bitkit.utils.AppError
import to.bitkit.utils.HwErrorPresenter
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * Device sessions for Blockstream Jade wallets. Owns discovery, connect and unlock, the persisted
 * entries of paired Jades, and the two device operations Bitkit needs (address verification and
 * PSBT signing). Watchers, compose and broadcast are vendor neutral and stay in [TrezorRepo].
 *
 * A Jade locks on every power cycle and unlocks with a PIN entered on the device, which needs the
 * pinserver round trip that bitkit-core performs. Silent reconnects never unlock: only the user's own
 * action (pairing, verifying an address, signing) puts the PIN screen on the device.
 */
@OptIn(ExperimentalTime::class)
@Singleton
class JadeRepo @Inject constructor(
    @ApplicationContext private val context: Context,
    private val jadeService: JadeService,
    private val jadeTransport: JadeTransport,
    private val hwWalletStore: HwWalletStore,
    private val preActivityMetadataRepo: PreActivityMetadataRepo,
    private val activityRepo: Provider<ActivityRepo>,
    private val paykitPaymentProofRepo: Provider<PaykitPaymentProofRepo>,
    private val clock: Clock,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val DROP_ATTEMPTS = 3
        private val DROP_RETRY_DELAY = 2.seconds
        private const val TAG = "JadeRepo"
        private const val TRANSPORT_RESTORED_MAX_ATTEMPTS = 4
        private val TRANSPORT_RESTORED_RECONNECT_DELAY = 2.seconds
        private val CONNECT_ATTEMPT_POLL_INTERVAL = 250.milliseconds
        private val CONNECT_ATTEMPT_MAX_WAIT = 28.seconds
        private val DISCONNECT_MAX_WAIT = 10.seconds

        /**
         * How long the app may sit in the background before an open Bluetooth link is released. A
         * process killed with the link open leaves the Jade holding a dead connection and, as seen on
         * hardware, drops the bond; closing the link cleanly first avoids that. The delay keeps a
         * brief switch to another app during a PIN or signing prompt from cancelling it.
         */
        private val BACKGROUND_RELEASE_DELAY = 30.seconds
        private val ALL_ACCOUNT_TYPES = listOf(
            AccountType.LEGACY,
            AccountType.WRAPPED_SEGWIT,
            AccountType.NATIVE_SEGWIT,
            AccountType.TAPROOT,
        )
    }

    private val _state = MutableStateFlow(JadeRepoState())
    val state = _state.asStateFlow()

    private val scope = appScope(ioDispatcher, TAG)
    private var isSetup = CompletableDeferred<Unit>()

    /** The last kept-tag move queued per wallet id, which removing that wallet waits for ([awaitTagMoves]). */
    private val tagMoves = mutableMapOf<String, Job>()
    private val tagMoveCounts = mutableMapOf<String, Int>()
    private val tagMovesLock = Any()
    private val setupMutex = Mutex()

    /**
     * Orders an external disconnect notification against the next connect.
     *
     * bitkit-core requires `jade_notify_disconnected` to finish before a reconnect for the same
     * path. A notification still pending when the reconnect completes matches the new session's
     * path and tears it down. Held only for the notification itself, so a long connect or unlock
     * never delays one.
     */
    private val disconnectNoticeMutex = Mutex()
    private val disconnectsInFlight = MutableStateFlow(0)

    /** Orders the reads and saves of the stored Jade list, so one writer never saves over another's change. */
    private val knownDevicesMutex = Mutex()

    @Volatile
    private var transportReconnectJob: Job? = null

    @Volatile
    private var backgroundReleaseJob: Job? = null

    @Volatile
    private var connectingPath: String? = null

    init {
        observeExternalDisconnects()
        observeTransportRestored()
    }

    suspend fun initialize(): Result<Unit> = withContext(ioDispatcher) {
        setupMutex.withLock {
            if (isSetup.isCancelled) {
                isSetup = CompletableDeferred()
            }
            if (isSetup.isCompleted) {
                isSetup.await()
                return@withLock Result.success(Unit)
            }
            val setup = isSetup
            runSuspendCatching {
                jadeService.initialize()
                val known = loadKnownDevices()
                _state.update { it.copy(knownDevices = known.toImmutableList(), error = null) }
                setup.complete(Unit)
                Unit
            }.onFailure {
                setup.completeExceptionally(it)
                if (isSetup === setup) {
                    isSetup = CompletableDeferred()
                }
                Logger.error("Jade init failed", it, context = TAG)
                _state.update { s -> s.copy(error = errorMessage(it)) }
            }
        }
    }

    suspend fun resetState() = withContext(ioDispatcher) {
        setupMutex.withLock {
            isSetup.cancel()
            isSetup = CompletableDeferred()
        }
        transportReconnectJob?.cancel()
        transportReconnectJob = null
        if (_state.value.connected != null) {
            runSuspendCatching { disconnect().getOrThrow() }
        }
        _state.update { JadeRepoState() }
    }

    /**
     * Discovers nearby Jades. Core refuses to scan while a session is open, since a Bluetooth scan
     * drops the open link, so the devices of the last scan are reused instead of failing the search.
     */
    suspend fun scan(includeBluetooth: Boolean = true): Result<List<JadeDeviceInfo>> = withContext(ioDispatcher) {
        runSuspendCatching {
            awaitSetup()
            _state.update { it.copy(isScanning = true, error = null) }
            val devices = if (jadeService.isConnected()) {
                jadeService.listDevices()
            } else {
                jadeService.scan(includeBluetooth = includeBluetooth)
            }
            val known = _state.value.knownDevices
            val nearby = devices.filterNot { known.any { entry -> entry.isSameDevice(it) } }
            _state.update { it.copy(isScanning = false, nearbyDevices = nearby.toImmutableList()) }
            devices
        }.onFailure {
            Logger.error("Jade scan failed", it, context = TAG)
            _state.update { s -> s.copy(isScanning = false, error = errorMessage(it)) }
        }
    }

    /** Pairs a discovered device: connects, unlocks with the on-device PIN, reads its accounts and stores it. */
    suspend fun connect(
        path: String,
        requestUsbPermission: Boolean = true,
    ): Result<ConnectedJadeDevice> = withContext(ioDispatcher) {
        var startedConnecting = false
        try {
            runSuspendCatching {
                awaitSetup()
                startedConnecting = true
                _state.update { it.copy(isConnecting = true, error = null) }
                val device = resolveDevice(path)
                val connected = connectDevice(device, requestUsbPermission = requestUsbPermission, unlock = true)
                _state.update {
                    it.copy(nearbyDevices = it.nearbyDevices.filter { d -> d.path != path }.toImmutableList())
                }
                connected
            }.onFailure {
                Logger.error("Jade connect failed", it, context = TAG)
                _state.update { s -> s.copy(error = errorMessage(it)) }
            }
        } finally {
            if (startedConnecting) {
                _state.update { it.copy(isConnecting = false) }
            }
        }
    }

    /**
     * Reconnects a paired Jade. Bluetooth entries reconnect by their stored address; a USB entry is
     * found among the plugged-in Jades and confirmed by its hardware id, since its path changes on
     * every replug. With [unlock] off the session stays locked, which is what silent reconnects want.
     * Several paired wallets can share one Jade, so [walletId] names the one the caller wants.
     */
    suspend fun connectKnownDevice(
        deviceId: String,
        walletId: String? = null,
        forceSession: Boolean = false,
        unlock: Boolean = true,
        requestUsbPermission: Boolean = true,
    ): Result<ConnectedJadeDevice> = withContext(ioDispatcher) {
        if (isConnectInProgress()) {
            return@withContext Result.failure(AppError("Connection already in progress"))
        }
        connectKnownDeviceUnguarded(deviceId, walletId, forceSession, unlock, requestUsbPermission)
    }

    private suspend fun connectKnownDeviceUnguarded(
        deviceId: String,
        walletId: String?,
        forceSession: Boolean,
        unlock: Boolean,
        requestUsbPermission: Boolean,
    ): Result<ConnectedJadeDevice> {
        var startedConnecting = false
        return try {
            runSuspendCatching {
                startedConnecting = true
                _state.update { it.copy(isConnecting = true, error = null) }
                awaitSetup()
                if (forceSession) {
                    // Not while bitkit-core still disconnects, which could end this connect late
                    disconnectStaleSession(deviceId).onFailure { if (it is JadeDisconnectHangs) throw it }
                }
                val entry = knownDevice(deviceId, walletId) ?: throw AppError("Unknown Jade '$deviceId'")
                val devices = findKnownDeviceCandidates(entry, requestUsbPermission = requestUsbPermission)
                val connected = connectExpectedDevice(
                    devices = devices,
                    requestUsbPermission = requestUsbPermission,
                    unlock = unlock,
                    expected = entry,
                )
                Logger.info("Reconnected known Jade '${entry.id}'", context = TAG)
                connected
            }.onFailure {
                Logger.error("Jade reconnect failed", it, context = TAG)
                _state.update { s -> s.copy(error = errorMessage(it)) }
                // Not after a disconnect that hangs: one more would wait for its limit too
                if (it !is JadeDisconnectHangs) disconnectStaleSession(deviceId)
            }
        } finally {
            if (startedConnecting) {
                _state.update { it.copy(isConnecting = false) }
            }
        }
    }

    /**
     * A live, unlocked session for [deviceId]: reuses the current one, else reconnects and unlocks.
     * The session reports the paired wallet the Jade opened, which may not be [walletId].
     */
    suspend fun ensureConnected(
        deviceId: String,
        walletId: String? = null,
    ): Result<ConnectedJadeDevice> = withContext(ioDispatcher) {
        runSuspendCatching {
            awaitSetup()
            val current = awaitConnectedOrNull(deviceId)
                ?: return@runSuspendCatching connectKnownDevice(deviceId, walletId, forceSession = true).getOrThrow()
            if (!current.isLocked) return@runSuspendCatching current
            val version = unlockConnected()
            // A locked reconnect trusted the stored entry without reading keys, so the unlocked seed is
            // checked now: a Jade restored with another seed must not pass as the paired wallet.
            val entry = knownDevice(deviceId, current.walletId)
            val opened = runSuspendCatching { openedWallet(exportAccounts(), entry) }
                .onFailure { cleanupFailedConnection(current.path) }
                .getOrThrow()
            val openedWalletId = opened?.walletId?.takeIf { it.isNotBlank() } ?: current.walletId
            current.copy(versionInfo = version, walletId = openedWalletId).also { unlocked ->
                _state.update { it.copy(connected = unlocked) }
            }
        }
    }

    /** Silent reconnect after a transport came back; never asks for the PIN. */
    suspend fun autoReconnect(preferredTransport: TransportType? = null): Result<ConnectedJadeDevice> =
        withContext(ioDispatcher) {
            if (isConnectInProgress()) {
                return@withContext Result.failure(AppError("Connect already in progress"))
            }
            // A wallet added by QR code has no link to reconnect.
            val knownDevices = _state.value.knownDevices.ifEmpty { loadKnownDevices() }
                .filterNot { it.transportType == TransportType.QR }
            if (knownDevices.isEmpty()) {
                return@withContext Result.failure(AppError("No known devices"))
            }
            _state.update { it.copy(isAutoReconnecting = true, error = null) }
            try {
                runSuspendCatching {
                    awaitSetup()
                    _state.value.connected?.takeIf { jadeService.isConnected() }?.let { return@runSuspendCatching it }
                    if (jadeService.isConnected()) {
                        // Not while bitkit-core still disconnects, which could end this connect late
                        runSuspendCatching { countingDisconnect { disconnectCore() } }
                            .onFailure { if (it is JadeDisconnectHangs) throw it }
                    }
                    val ordered = knownDevices.sortedByDescending { it.transportType == preferredTransport }
                    val entry = ordered.firstOrNull { it.transportType != TransportType.USB || hasPluggedInJade() }
                        ?: throw AppError("No known device found nearby")
                    connectKnownDeviceUnguarded(
                        deviceId = entry.id,
                        walletId = entry.walletId,
                        forceSession = false,
                        unlock = false,
                        requestUsbPermission = false,
                    ).getOrThrow()
                }.onFailure {
                    Logger.error("Jade auto-reconnect failed", it, context = TAG)
                    _state.update { s -> s.copy(error = errorMessage(it)) }
                }
            } finally {
                _state.update { it.copy(isAutoReconnecting = false) }
            }
        }

    suspend fun verifyAddress(
        addressType: HwFundingAddressType,
        derivationPath: String,
        expectedAddress: String,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            jadeService.verifyAddress(
                network = Env.network.toJadeNetwork(),
                variant = addressType.jadeVariant,
                derivationPath = derivationPath,
                expectedAddress = expectedAddress,
            )
        }.onFailure {
            markLockedIfLoggedOut(it)
            Logger.error("Jade verifyAddress failed", it, context = TAG)
            _state.update { s -> s.copy(error = errorMessage(it)) }
        }
    }

    /** Signs on the device and completes the PSBT into a broadcastable transaction. */
    suspend fun signPsbt(psbtBase64: String): Result<CompletedTransaction> = withContext(ioDispatcher) {
        runSuspendCatching {
            val signed = jadeService.signPsbt(network = Env.network.toJadeNetwork(), psbtBase64 = psbtBase64)
            jadeService.finalizePsbt(originalPsbt = psbtBase64, signedPsbt = signed)
        }.onFailure {
            markLockedIfLoggedOut(it)
            Logger.error("Jade signPsbt failed", it, context = TAG)
            _state.update { s -> s.copy(error = errorMessage(it)) }
        }
    }

    /**
     * Adds the account a Jade showed as its xpub QR code. The wallet never connects: it is watched from the
     * key, and signs by QR codes. Sharing the key with a Jade paired over Bluetooth or USB makes it that
     * wallet, so the same Jade is never listed twice.
     */
    suspend fun addQrDevice(cbor: ByteArray): Result<KnownDevice> = withContext(ioDispatcher) {
        runSuspendCatching {
            val export = jadeService.parseAccountExport(cbor)
            // Sending composes for the first account only, so the Jade could not sign for another one.
            require(export.accountIndex == 0u) { "Not the first Jade account" }
            val xpubs = export.accounts.associate {
                HwFundingAddressType.fromJadeVariant(it.variant).settingsKey to it.xpub
            }
            require(xpubs.containsKey(HwFundingAddressType.DEFAULT.settingsKey)) { "Not a native segwit account" }
            val expectedPrefix = if (Env.network == Network.BITCOIN) "xpub" else "tpub"
            if (!xpubs.values.all { it.startsWith(expectedPrefix) }) {
                throw JadeException.NetworkMismatch("The QR export is for another network")
            }
            // One writer at a time: a reconnect saving a list it read before this save would drop the new wallet.
            knownDevicesMutex.withLock {
                // Read here and not through loadKnownDevices, which turns a failed read into no entries: the
                // save below writes the whole list, and would drop the stored ones.
                val stored = runSuspendCatching {
                    hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM).withHardwareWalletIds()
                }.getOrElse { throw HwWalletSaveException(it) }
                val storedEntries = stored.map { it.id to it.walletKey }.toSet()
                val knownDevices = stored +
                    _state.value.knownDevices.filter { (it.id to it.walletKey) !in storedEntries }
                // Checked before any id is carried over: an export that moves a paired Jade's keys to other address
                // types, or pairs its account with other keys, would otherwise take that wallet's id and name.
                knownDevices.conflictingJade(xpubs, export.masterFingerprint)?.let {
                    throw IllegalArgumentException("The QR export disagrees with the keys of wallet '${it.walletId}'")
                }
                val id = "jade:qr:${export.masterFingerprint}"
                // An export that carries more accounts could pick the older id for its kept data, which the user
                // dropped. A paired entry sharing a key still wins.
                val walletId = knownDevices.findHardwareWalletId(
                    xpubs,
                    fallback = id,
                    vendor = HwWalletVendor.BLOCKSTREAM,
                    keptWalletIds = if (droppedWalletId(xpubs) != null) emptySet() else keptWalletIds(),
                    derive = jadeService::deriveWalletId,
                )
                val previous = knownDevices.firstOrNull { it.id == id && it.walletKey == walletKey(xpubs, id) }
                val pendingName = pendingNameFor(walletId)
                val known = KnownDevice(
                    id = id,
                    name = null,
                    path = id,
                    transportType = TransportType.QR,
                    label = null,
                    model = null,
                    lastConnectedAt = clock.nowMs(),
                    xpubs = xpubs,
                    customLabel = previous?.customLabel
                        ?: knownDevices.firstNotNullOfOrNull { device ->
                            device.customLabel.takeIf { device.walletId == walletId }
                        }
                        ?: pendingName,
                    walletId = walletId,
                    vendor = HwWalletVendor.BLOCKSTREAM,
                    masterFingerprint = export.masterFingerprint,
                )
                val updated = knownDevices.filterNot { it.id == id && it.walletKey == known.walletKey } + known
                // Saved here and not through saveKnownDevices, which only logs a failure: an unsaved wallet
                // must not reach Paired, where Finish would leave nothing behind.
                runSuspendCatching {
                    hwWalletStore.saveKnownDevices(
                        updated,
                        pendingName?.let { PendingNameUpdate(walletId, name = null) },
                        vendor = HwWalletVendor.BLOCKSTREAM,
                    )
                }.getOrElse { throw HwWalletSaveException(it) }
                _state.update { it.copy(knownDevices = updated.toImmutableList()) }
                known
            }
        }.onFailure { Logger.error("Adding a Jade by QR code failed", it, context = TAG) }
    }

    /** Answers a Jade's QR unlock request; returns the QR frames for the Jade to scan. */
    suspend fun qrPinReply(request: ByteArray): Result<ImmutableList<String>> = withContext(ioDispatcher) {
        runSuspendCatching { jadeService.qrPinReply(request).toImmutableList() }
    }

    /** Completes a PSBT the device signed out of band, such as by QR codes, against the one it was shown. */
    suspend fun finalizePsbt(originalPsbt: String, signedPsbt: String): Result<CompletedTransaction> =
        withContext(ioDispatcher) {
            runSuspendCatching { jadeService.finalizePsbt(originalPsbt = originalPsbt, signedPsbt = signedPsbt) }
        }

    suspend fun getMasterFingerprint(): Result<String> = withContext(ioDispatcher) {
        runSuspendCatching { jadeService.getMasterFingerprint(Env.network.toJadeNetwork()) }
            .onFailure {
                markLockedIfLoggedOut(it)
                Logger.error("Jade getMasterFingerprint failed", it, context = TAG)
            }
    }

    // A call to bitkit-core can hang behind the device's running call, and a link can hang while it closes. Some
    // callers cannot be cancelled meanwhile, so the caller waits for a limited time only. What hangs goes on in the
    // repo's scope.
    private suspend fun <T> limited(call: suspend () -> T): T {
        val running = scope.async { runCatching { call() } }
        val result = withTimeoutOrNull(DISCONNECT_MAX_WAIT) { running.await() } ?: throw JadeDisconnectHangs()
        return result.getOrThrow()
    }

    private suspend fun disconnectCore() = limited { jadeService.disconnect() }

    // A disconnect is counted until the state is reset, and a connect starts when none is counted, see
    // awaitDisconnectNotice. Every call that can wait inside a counted part goes through limited, so the count
    // always goes back.
    private suspend fun <T> countingDisconnect(disconnect: suspend () -> T): T {
        disconnectsInFlight.update { it + 1 }
        try {
            return disconnect()
        } finally {
            disconnectsInFlight.update { it - 1 }
        }
    }

    suspend fun disconnect(): Result<Unit> = withContext(ioDispatcher) {
        val connected = _state.value.connected
        countingDisconnect {
            runSuspendCatching {
                try {
                    disconnectCore()
                } finally {
                    connected?.let { limited { jadeTransport.disconnectDevice(it.path) } }
                }
                Unit
            }.also {
                _state.update { it.copy(connected = null) }
            }
        }.onFailure {
            Logger.error("Jade disconnect failed", it, context = TAG)
            _state.update { s -> s.copy(error = errorMessage(it)) }
        }
    }

    suspend fun disconnectStaleSession(deviceId: String): Result<Unit> = withContext(NonCancellable) {
        withContext(ioDispatcher) {
            val connected = _state.value.connected
            if (connected != null && !connected.matches(deviceId)) {
                return@withContext Result.success(Unit)
            }
            // The link is closed first: a PIN entry or device call still waiting on it holds the core
            // queue, and core would only process the disconnect once that call gave up.
            countingDisconnect {
                val result = runSuspendCatching {
                    val path = connected?.path ?: connectingPath ?: limited { knownDevice(deviceId) }?.path ?: deviceId
                    try {
                        limited { jadeTransport.disconnectDevice(path) }
                    } finally {
                        disconnectCore()
                    }
                    Unit
                }.onFailure {
                    Logger.warn("Failed to disconnect stale Jade session for '$deviceId'", it, context = TAG)
                }
                _state.update { it.copy(connected = null) }
                result
            }
        }
    }

    suspend fun cancelPendingConnection(deviceId: String): Result<Unit> = withContext(NonCancellable) {
        withContext(ioDispatcher) {
            val fallbackPath = deviceId.takeIf { it.isNotBlank() }
            val path = connectingPath ?: _state.value.connected?.path ?: fallbackPath?.let {
                knownDevice(it)?.path ?: it
            }
            countingDisconnect {
                val result = runSuspendCatching {
                    path?.let { limited { jadeTransport.disconnectDevice(it) } }
                    runSuspendCatching { limited { jadeService.cancel() } }
                    disconnectCore()
                }.onFailure {
                    Logger.warn("Failed to cancel pending Jade connection for '$deviceId'", it, context = TAG)
                }
                _state.update { it.copy(isConnecting = false, isUnlocking = false, connected = null) }
                result
            }
        }
    }

    /**
     * Forgets a paired entry. [walletKey] scopes the removal to one wallet identity; the same Jade
     * paired over both transports is stored once per transport and both entries go together.
     */
    suspend fun forgetDevice(
        deviceId: String,
        walletKey: String? = null,
        pendingName: PendingNameUpdate? = null,
        droppedJadeWalletId: String? = null,
        droppedNameIds: Set<String> = emptySet(),
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            // Saved under the lock and disconnected after it, so the device I/O never holds up another writer.
            val forgetsSession = knownDevicesMutex.withLock {
                val stored = loadKnownDevices()
                val storedEntries = stored.map { it.id to it.walletKey }.toSet()
                val knownDevices = stored +
                    _state.value.knownDevices.filter { (it.id to it.walletKey) !in storedEntries }
                val isForgotten: (KnownDevice) -> Boolean = when (walletKey) {
                    null -> { entry -> entry.id == deviceId }
                    else -> { entry -> entry.walletKey == walletKey }
                }
                val updated = knownDevices.filterNot(isForgotten)
                val connected = _state.value.connected
                // A removal whose entries or dropped mark were not stored must fail, so the user can retry it.
                val saved = saveKnownDevices(updated, pendingName, droppedJadeWalletId, droppedNameIds)
                check(saved) { "Failed to forget Jade '$deviceId'" }
                _state.update { it.copy(knownDevices = updated.toImmutableList()) }
                connected != null && knownDevices.filter(isForgotten).any { it.id == connected.id }
            }
            val disconnectResult = if (forgetsSession) {
                disconnect()
            } else {
                Result.success(Unit)
            }
            disconnectResult.onFailure {
                Logger.warn("Ignored disconnect failure while forgetting Jade '$deviceId'", it, context = TAG)
            }
            Logger.info("Forgot Jade '$deviceId'", context = TAG)
        }.onFailure {
            Logger.error("Forget Jade failed", it, context = TAG)
            _state.update { s -> s.copy(error = errorMessage(it)) }
        }
    }

    /**
     * Whether [deviceId] names a paired Jade. [advertisedName] is the name a Bluetooth scan reported
     * for it: a rebooted Jade advertises under a fresh address, so matching on the id alone would
     * treat a device that is already paired as a stranger.
     */
    suspend fun hasKnownDevice(deviceId: String, advertisedName: String? = null): Boolean =
        withContext(ioDispatcher) {
            knownDevices().any { it.matches(deviceId) || it.advertisesAs(advertisedName) }
        }

    /**
     * Whether [deviceId] names a known USB entry or any USB Jade is paired: USB paths change on replug,
     * so an exact match would offer the paired Jade for pairing again every time it is plugged in. A
     * second USB Jade is paired from Connect Hardware instead, whose scan offers it.
     */
    suspend fun hasKnownUsbDevice(deviceId: String): Boolean = withContext(ioDispatcher) {
        val known = knownDevices()
        known.any { it.matches(deviceId) } || known.any { it.transportType == TransportType.USB }
    }

    suspend fun isKnownBluetoothDevice(deviceId: String): Boolean = withContext(ioDispatcher) {
        knownDevice(deviceId)?.transportType == TransportType.BLUETOOTH
    }

    fun deriveWalletId(xpubs: Map<String, String>): String? =
        jadeService.deriveWalletId(xpubs)?.takeIf { it.isNotBlank() }

    fun onTransportRestored(transportType: TransportType) = launchTransportReconnect(transportType)

    /** Releases an open Bluetooth link after [BACKGROUND_RELEASE_DELAY] unless the app comes back first. */
    fun onAppBackgrounded() {
        if (backgroundReleaseJob?.isActive == true) return
        backgroundReleaseJob = scope.launch {
            delay(BACKGROUND_RELEASE_DELAY)
            val connected = _state.value.connected ?: return@launch
            if (connected.transport != JadeTransportKind.BLUETOOTH) return@launch
            Logger.info("Releasing the Jade bluetooth link while the app is in the background", context = TAG)
            disconnect()
        }
    }

    /**
     * Releases every Jade link when the app's last activity finishes. A Jade left with an open Bluetooth
     * link when the process dies can refuse connections until it is power-cycled. The transport is
     * closed before core is told, since a device call still waiting on the link holds the core queue.
     * Runs on the repository scope so the teardown outlives the activity and stays off the main thread.
     */
    fun releaseAllConnections() {
        backgroundReleaseJob?.cancel()
        backgroundReleaseJob = null
        transportReconnectJob?.cancel()
        transportReconnectJob = null
        scope.launch {
            runCatching { jadeTransport.closeAllConnections() }
                .onFailure { Logger.warn("Failed to close Jade transport links", it, context = TAG) }
            countingDisconnect {
                runSuspendCatching { disconnectCore() }
                    .onFailure { Logger.warn("Failed to close Jade core session", it, context = TAG) }
                _state.update { it.copy(connected = null) }
            }
        }
    }

    fun onAppForegrounded() {
        backgroundReleaseJob?.cancel()
        backgroundReleaseJob = null
        scope.launch {
            if (_state.value.connected != null || isConnectInProgress()) return@launch
            val knownDevices = _state.value.knownDevices.ifEmpty { loadKnownDevices() }
            if (knownDevices.none { it.transportType == TransportType.BLUETOOTH }) return@launch
            Logger.info("Attempting Jade bluetooth auto-reconnect after app foregrounded", context = TAG)
            launchTransportReconnect(TransportType.BLUETOOTH)
        }
    }

    /** Pre-connects a known Bluetooth Jade before a sign screen asks for it, without unlocking. */
    fun warmUpKnownDevice(deviceId: String, walletId: String? = null) {
        scope.launch {
            if (awaitConnectedOrNull(deviceId) != null) return@launch
            if (isConnectInProgress()) return@launch
            if (!isKnownBluetoothDevice(deviceId)) return@launch
            Logger.info("Warming up known Jade '$deviceId'", context = TAG)
            connectKnownDevice(deviceId, walletId, unlock = false).onFailure {
                Logger.debug("Warm up connect failed for '$deviceId'", context = TAG)
            }
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    // ------------------------------------------------------------------
    // Connect internals
    // ------------------------------------------------------------------

    private suspend fun resolveDevice(path: String): JadeDeviceInfo {
        _state.value.nearbyDevices.firstOrNull { it.path == path }?.let { return it }
        jadeService.listDevices().firstOrNull { it.path == path }?.let { return it }
        // Core only connects to a device of its last scan, so refresh it for a path handed in by
        // the OS attach intent.
        val includeBluetooth = path.isBlePath()
        val scanned = if (jadeService.isConnected()) jadeService.listDevices() else jadeService.scan(includeBluetooth)
        scanned.firstOrNull { it.path == path }?.let { return it }
        // A Jade advertises under a fresh random address after a reboot or a pairing reset, so a
        // stored address stops resolving. Its name carries the tail of the efuse MAC, which makes
        // the same device recognisable in the scan. Dialling the stored address instead would hand
        // the transport one nothing answers on, and that only fails once the connection times out.
        if (includeBluetooth) {
            knownDevice(path)?.let { entry ->
                scanned.firstOrNull { it.transport == JadeTransportKind.BLUETOOTH && entry.advertisesAs(it.name) }
                    ?.let {
                        Logger.info("Resolved Jade '$path' to its new address '${it.path}'", context = TAG)
                        return it
                    }
            }
        }
        return JadeDeviceInfo(
            path = path,
            transport = if (includeBluetooth) JadeTransportKind.BLUETOOTH else JadeTransportKind.SERIAL,
            name = null,
            serialNumber = null,
        )
    }

    private suspend fun findKnownDeviceCandidates(
        entry: KnownDevice,
        requestUsbPermission: Boolean,
    ): List<JadeDeviceInfo> {
        val transport = entry.transportType.toJadeTransportKind()
        val includeBluetooth = transport == JadeTransportKind.BLUETOOTH
        val scanned = runSuspendCatching {
            if (jadeService.isConnected()) jadeService.listDevices() else jadeService.scan(includeBluetooth)
        }.getOrElse {
            Logger.warn("Scan before Jade reconnect failed", it, context = TAG)
            emptyList()
        }
        if (includeBluetooth) {
            scanned.firstOrNull { it.path == entry.path && it.transport == transport }?.let { return listOf(it) }
            // A Jade advertises under a fresh random address after a reboot, but its name carries
            // the tail of the efuse MAC, so a renamed entry is still recognisable in the scan.
            scanned.firstOrNull { it.transport == transport && entry.advertisesAs(it.name) }
                ?.let { return listOf(it) }
            // Otherwise the stored address is tried directly: the transport resolves it without a scan hit.
            return listOf(
                JadeDeviceInfo(path = entry.path, transport = transport, name = entry.name, serialNumber = null)
            )
        }
        val candidates = scanned.filter { it.transport == JadeTransportKind.SERIAL }
            .filter { requestUsbPermission || jadeTransport.hasUsbPermission(it.path) }
            .sortedByDescending { it.path == entry.path }
        return candidates.ifEmpty { throw AppError("Jade not found nearby: is it plugged in?") }
    }

    private suspend fun connectExpectedDevice(
        devices: List<JadeDeviceInfo>,
        requestUsbPermission: Boolean,
        unlock: Boolean,
        expected: KnownDevice,
    ): ConnectedJadeDevice {
        var lastError: Throwable? = null
        for (device in devices) {
            val result = runSuspendCatching {
                connectDevice(device, requestUsbPermission, unlock, expected)
            }
            if (result.isSuccess) return result.getOrThrow()
            val error = result.exceptionOrNull() ?: error("Jade connection failed without an error")
            if (error !is JadeIdentityMismatchError && error !is HwWalletMismatchError) throw error
            lastError = error
        }
        throw checkNotNull(lastError) { "No Jade connection was attempted" }
    }

    private suspend fun connectDevice(
        device: JadeDeviceInfo,
        requestUsbPermission: Boolean,
        unlock: Boolean,
        expected: KnownDevice? = null,
    ): ConnectedJadeDevice {
        connectingPath = device.path
        var succeeded = false
        try {
            awaitDisconnectNotice()
            var version = jadeService.connect(
                device.transport,
                device.path,
                requestUsbPermission = requestUsbPermission
            )
            Logger.info(
                "Connected Jade '${device.path}' firmware '${version.jadeVersion}' state '${version.jadeState}'",
                context = TAG,
            )
            rejectUnusableDevice(version, expected)
            if (unlock && version.jadeState == JadeState.LOCKED) {
                version = unlockConnected()
            }
            val known = if (version.jadeState.isUnlocked()) {
                val xpubs = exportAccounts()
                openedWallet(xpubs, expected)
                addOrUpdateKnownDevice(device, version, xpubs)
            } else {
                // Still locked, so its keys cannot be read: only an entry already holding them is usable.
                val entry = expected ?: knownDevice(deviceIdFor(device.transport, version.efuseMac) ?: device.path)
                entry?.let { refreshKnownDevice(it, device) } ?: rejectDevice(JadeException.DeviceLocked())
            }
            val connected = ConnectedJadeDevice(
                id = known.id,
                path = device.path,
                transport = device.transport,
                versionInfo = version,
                walletId = known.walletId.takeIf { it.isNotBlank() },
            )
            _state.update { it.copy(connected = connected) }
            succeeded = true
            return connected
        } finally {
            if (!succeeded) cleanupFailedConnection(device.path)
            if (connectingPath == device.path) connectingPath = null
        }
    }

    private fun rejectUnusableDevice(version: JadeVersionInfo, expected: KnownDevice?) {
        if (version.jadeState == JadeState.UNINIT) rejectDevice(JadeException.DeviceUninitialized())
        // A device that reports no efuse MAC cannot prove it is the paired one, so it fails closed.
        val expectedHardwareId = expected?.jadeDeviceId?.takeIf { it.isNotBlank() }
        if (expectedHardwareId != null && expectedHardwareId != version.efuseMac) {
            rejectDevice(JadeIdentityMismatchError())
        }
    }

    private suspend fun openedWallet(fetchedXpubs: Map<String, String>, expected: KnownDevice?): KnownDevice? {
        // The efuse MAC survives a wipe, so a re-seeded Jade passes the hardware check. A reconnect must
        // not quietly add its new seed as another wallet: pairing that stays an explicit Add. A passphrase
        // typed on the device opens another paired wallet on the same Jade, and the session follows it.
        if (expected == null || expected.xpubs.isEmpty()) return null
        val fetched = fetchedXpubs.values.toSet()
        val sameDevice = listOf(expected) + knownDevices().filter { it.id == expected.id }
        return sameDevice.firstOrNull { it.xpubs.values.any { xpub -> xpub in fetched } }
            ?: rejectDevice(HwWalletMismatchError())
    }

    private fun rejectDevice(error: Throwable): Nothing = throw error

    private suspend fun cleanupFailedConnection(path: String) = withContext(NonCancellable) {
        withContext(ioDispatcher) {
            jadeTransport.disconnectDevice(path)
            countingDisconnect {
                runSuspendCatching { disconnectCore() }
                _state.update { it.copy(connected = null) }
            }
        }
    }

    private fun markLockedIfLoggedOut(error: Throwable) {
        if (!error.isJadeDeviceLocked()) return
        val current = _state.value.connected ?: return
        Logger.info("Marked Jade '${current.id}' locked after it logged out on the device", context = TAG)
        val locked = current.copy(versionInfo = current.versionInfo.copy(jadeState = JadeState.LOCKED))
        _state.update { it.copy(connected = locked) }
    }

    private suspend fun unlockConnected(): JadeVersionInfo {
        _state.update { it.copy(isUnlocking = true) }
        try {
            // Core enforces the five minute unlock deadline; the PIN is typed on the device.
            jadeService.unlock(Env.network.toJadeNetwork())
            return jadeService.refreshVersionInfo()
        } finally {
            _state.update { it.copy(isUnlocking = false) }
        }
    }

    private suspend fun exportAccounts(): Map<String, String> {
        val network = Env.network.toJadeNetwork()
        val export = runSuspendCatching { jadeService.getAccountExport(network, ALL_ACCOUNT_TYPES) }
            .getOrElse {
                if (it !is JadeException.UnsupportedFirmware) throw it
                Logger.warn("Retrying Jade account export without taproot", it, context = TAG)
                jadeService.getAccountExport(network, ALL_ACCOUNT_TYPES - AccountType.TAPROOT)
            }
        val xpubs = export.accounts.associate {
            HwFundingAddressType.fromJadeVariant(it.variant).settingsKey to it.xpub
        }
        if (xpubs.isEmpty()) throw AppError("Could not read any account keys from your Jade. Reconnect and try again.")
        return xpubs
    }

    private suspend fun addOrUpdateKnownDevice(
        device: JadeDeviceInfo,
        version: JadeVersionInfo,
        fetchedXpubs: Map<String, String>,
    ): KnownDevice = knownDevicesMutex.withLock {
        val stored = loadKnownDevices()
        val storedEntries = stored.map { it.id to it.walletKey }.toSet()
        val knownDevices = stored + _state.value.knownDevices.filter { (it.id to it.walletKey) !in storedEntries }
        val id = deviceIdFor(device.transport, version.efuseMac) ?: device.path
        // The hardware id, not the path, identifies an entry: a USB path is renumbered on every plug.
        val candidates = knownDevices.filter { it.id == id }
        val previous = candidates.firstOrNull {
            it.xpubs.values.intersect(fetchedXpubs.values.toSet()).isNotEmpty()
        } ?: candidates.singleOrNull()?.takeIf { it.xpubs.isEmpty() }
        val xpubs = previous?.xpubs.orEmpty() + fetchedXpubs
        val identityKey = walletKey(xpubs, id)
        val named = previous ?: knownDevices.firstOrNull { it.walletKey == identityKey }
        // The user removed this wallet without keeping its data while it was added by QR code, which could not name
        // the older id: that data is dropped here, not adopted, so the older id is never picked for having it. A paired
        // entry sharing a key still wins, and then nothing is dropped: that wallet still holds its data.
        val droppedWalletId = droppedWalletId(xpubs)
        val resolvedWalletId = previous?.walletId?.takeIf { it.isNotBlank() }
            ?: knownDevices.findHardwareWalletId(
                xpubs,
                fallback = id,
                vendor = HwWalletVendor.BLOCKSTREAM,
                keptWalletIds = if (droppedWalletId != null) emptySet() else keptWalletIds(),
                derive = jadeService::deriveWalletId,
            )
        val isDropped = droppedWalletId != null && droppedWalletId == resolvedWalletId
        // Checked on every wired connect, so a move that failed runs again. Only names are read here, so a reconnect
        // never waits on Core for tag rows; a first add reads them above, to find a derived id's kept tags.
        val pendingNames = runSuspendCatching { hwWalletStore.loadPendingNames() }.getOrDefault(emptyMap())
        // An older id another pairing still holds keeps its name: it belongs to that pairing.
        val heldIds = knownDevices.map { it.walletId }.toSet()
        val legacyNameIds = legacyJadeWalletIds(
            xpubs,
            walletId = resolvedWalletId,
            keptWalletIds = pendingNames.keys - heldIds,
            derive = jadeService::deriveWalletId,
        )
        val pendingName = pendingNames[resolvedWalletId]?.takeIf(String::isNotBlank)
            ?: legacyNameIds.takeUnless { isDropped }
                ?.firstNotNullOfOrNull { pendingNames[it]?.takeIf(String::isNotBlank) }
        val known = KnownDevice(
            id = id,
            name = device.name,
            path = device.path,
            transportType = device.transport.toTransportType(),
            label = null,
            model = version.boardType.toJadeModel(),
            lastConnectedAt = clock.nowMs(),
            xpubs = xpubs,
            // A name given to the same wallet added by QR code carries over.
            customLabel = named?.customLabel
                ?: knownDevices.firstNotNullOfOrNull { device ->
                    device.customLabel.takeIf { device.walletId == resolvedWalletId }
                }
                ?: pendingName,
            walletId = resolvedWalletId,
            vendor = HwWalletVendor.BLOCKSTREAM,
            jadeDeviceId = version.efuseMac,
        )
        // Another seed on the same Jade is kept: an on-device passphrase looks exactly like a wipe, and its
        // wallet is still signable. A stale one is removed from Settings, where its data can be kept.
        val updated = knownDevices.filterNot { it.isReplacedBy(known, refreshed = previous) } + known
        val saved = saveKnownDevices(
            updated,
            pendingName = pendingName?.let { PendingNameUpdate(resolvedWalletId, name = null) },
        )
        _state.update { it.copy(knownDevices = updated.toImmutableList()) }
        // Only once the entry carrying the adopted name is stored: until then the kept copy is the only one.
        if (saved) {
            legacyNameIds.forEach { runSuspendCatching { hwWalletStore.setPendingName(it, name = null) } }
            // Off the connect path, which must not wait on Core or outlive a disconnect. Queued per wallet, so a
            // removal of this wallet waits for it instead of racing it.
            queueTagMove(
                resolvedWalletId
            ) { moveLegacyTags(xpubs, toWalletId = resolvedWalletId, dropTags = isDropped) }
        }
        known
    }

    private suspend fun refreshKnownDevice(entry: KnownDevice, device: JadeDeviceInfo): KnownDevice =
        knownDevicesMutex.withLock {
            // Stored entries first: a name a backup merge applied while the device answered is only there.
            val devices = (loadKnownDevices() + _state.value.knownDevices).distinctBy { it.id to it.walletKey }
            val current = devices.firstOrNull { it.id == entry.id && it.walletKey == entry.walletKey } ?: entry
            val refreshed = current.copy(path = device.path, lastConnectedAt = clock.nowMs())
            val updated = devices.map {
                if (it.id == entry.id && it.walletKey == entry.walletKey) refreshed else it
            }
            saveKnownDevices(updated)
            _state.update { it.copy(knownDevices = updated.toImmutableList()) }
            refreshed
        }

    private fun queueTagMove(walletId: String, move: suspend () -> Unit) = synchronized(tagMovesLock) {
        val previous = tagMoves[walletId]
        tagMoveCounts[walletId] = (tagMoveCounts[walletId] ?: 0) + 1
        tagMoves[walletId] = scope.launch {
            previous?.join()
            move()
        }
    }

    /** How many kept-tag moves were ever queued for [walletId], so a caller can tell whether another arrived. */
    fun queuedTagMoves(walletId: String): Int = synchronized(tagMovesLock) { tagMoveCounts[walletId] ?: 0 }

    /** Waits for the kept-tag moves queued for [walletId], including any queued while waiting. */
    suspend fun awaitTagMoves(walletId: String) {
        while (true) {
            val tail = synchronized(tagMovesLock) { tagMoves[walletId] } ?: return
            tail.join()
            if (synchronized(tagMovesLock) { tagMoves[walletId] } === tail) return
        }
    }

    /**
     * Drops the tags and names kept under the older ids of [walletId], removed without keeping its data. The mark stays
     * until all of it is gone: what still fails after a few tries runs again on the next wired connect. Once done, a
     * later choice to keep that data is honoured.
     */
    private suspend fun dropLegacyData(
        xpubs: Map<String, String>,
        walletId: String,
        taggedIds: List<String>,
        held: Set<String>,
    ) {
        var tagsLeft = taggedIds
        repeat(DROP_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(DROP_RETRY_DELAY * attempt)
            // A wipe or an earlier connect meanwhile settled this wallet's mark: nothing is left to drop.
            val marked = runSuspendCatching { hwWalletStore.loadDroppedJadeWalletIds() }.getOrNull()
            if (marked != null && walletId !in marked) return
            tagsLeft = tagsLeft.filterNot { activityRepo.get().deleteForWallet(it).isSuccess }
            val namesLeft = runSuspendCatching {
                val named = hwWalletStore.loadPendingNames().keys - held
                legacyJadeWalletIds(
                    xpubs,
                    walletId = walletId,
                    keptWalletIds = named,
                    derive = jadeService::deriveWalletId,
                ).filterNot { runSuspendCatching { hwWalletStore.setPendingName(it, name = null) }.isSuccess }
            }.getOrElse { listOf(walletId) }
            if (tagsLeft.isEmpty() && namesLeft.isEmpty()) {
                // An export without taproot cannot rebuild the id an older taproot pairing kept its data under: the
                // mark stays for a connect that reads every account.
                if (HwFundingAddressType.TAPROOT.settingsKey !in xpubs) return
                runSuspendCatching { hwWalletStore.clearDroppedJadeWalletId(walletId) }
                    .onFailure { Logger.warn("Failed to clear the dropped mark of '$walletId'", it, context = TAG) }
                return
            }
        }
        Logger.warn("Failed to drop the data kept under the older ids of '$walletId'", context = TAG)
    }

    /** The native segwit id of [xpubs] when the user removed that wallet without keeping its data. */
    private suspend fun droppedWalletId(xpubs: Map<String, String>): String? =
        jadeFundingWalletId(xpubs, HwWalletVendor.BLOCKSTREAM, jadeService::deriveWalletId)
            ?.takeIf { it in runSuspendCatching { hwWalletStore.loadDroppedJadeWalletIds() }.getOrDefault(emptySet()) }

    /** Moves tags kept under the older ids onto [toWalletId], or deletes them when [dropTags]. */
    private suspend fun moveLegacyTags(xpubs: Map<String, String>, toWalletId: String, dropTags: Boolean = false) {
        val tagRows = preActivityMetadataRepo.getAllPreActivityMetadata()
        val tagged = tagRows.getOrDefault(emptyList())
            .map { it.walletId }
            .toSet()
        // An id another pairing still holds keeps its tags, activities and proofs: they belong to that pairing.
        val held = runSuspendCatching { hwWalletStore.loadKnownDevices().map { it.walletId }.toSet() }
            .getOrElse { return }
        val legacyIds = legacyJadeWalletIds(
            xpubs,
            walletId = toWalletId,
            keptWalletIds = tagged,
            derive = jadeService::deriveWalletId,
        ).filterNot { it in held }
        if (dropTags) {
            // Unread tags drop on the next wired connect: an empty read would clear the mark while they are kept.
            if (tagRows.isSuccess) dropLegacyData(xpubs, toWalletId, legacyIds, held)
        } else {
            val tagsApplied = legacyIds.map {
                preActivityMetadataRepo.moveWalletMetadata(
                    fromWalletId = it,
                    toWalletId = toWalletId
                ).getOrDefault(false)
            }.any { it }
            if (tagsApplied) activityRepo.get().notifyPaymentActivityChanged()
        }
        // A payment sent from this Jade under its older id is reconciled only under the id it holds now.
        val proofs = paykitPaymentProofRepo.get()
        val paying = runSuspendCatching { proofs.hardwareWalletIds() }.getOrDefault(emptySet())
        val payingIds = legacyJadeWalletIds(
            xpubs,
            walletId = toWalletId,
            keptWalletIds = paying,
            derive = jadeService::deriveWalletId,
        )
        payingIds.filterNot { it in held }.forEach { legacyId ->
            runSuspendCatching { proofs.moveHardwareProofs(fromWalletId = legacyId, toWalletId = toWalletId) }
                .onFailure { Logger.warn("Failed to move pending payments to the Jade's wallet id", it, context = TAG) }
        }
    }

    /** The all-accounts ids an older version gave the Jade wallet of [xpubs], other than [walletId]. */
    fun olderWalletIds(xpubs: Map<String, String>, walletId: String): List<String> =
        legacyJadeWalletIds(xpubs, walletId = walletId, keptWalletIds = null, derive = jadeService::deriveWalletId)

    /** Ids still carrying a wallet's name or tags with no entry left: a removed or restored wallet. */
    private suspend fun keptWalletIds(): Set<String> {
        val names = runSuspendCatching { hwWalletStore.loadPendingNames().keys }.getOrDefault(emptySet())
        val tags = preActivityMetadataRepo.getAllPreActivityMetadata().getOrDefault(emptyList())
            .map { it.walletId }
            .filter { it.isNotBlank() }
        // A wallet still paired holds its own name and tags: they are kept for nobody else.
        val held = runSuspendCatching { hwWalletStore.loadKnownDevices().map { it.walletId }.toSet() }
            .getOrDefault(emptySet())
        return names + tags - held
    }

    private suspend fun pendingNameFor(walletId: String): String? = walletId
        .takeIf { it.isNotBlank() }
        ?.let { runSuspendCatching { hwWalletStore.loadPendingNames()[it] }.getOrNull() }
        ?.takeIf { it.isNotBlank() }

    private suspend fun hasPluggedInJade(): Boolean = runSuspendCatching {
        jadeService.scan(includeBluetooth = false).any { it.transport == JadeTransportKind.SERIAL }
    }.getOrDefault(false)

    private suspend fun knownDevices(): List<KnownDevice> =
        (_state.value.knownDevices + loadKnownDevices()).distinctBy { it.id to it.walletKey }

    private suspend fun knownDevice(deviceId: String, walletId: String? = null): KnownDevice? {
        val matching = knownDevices().filter { it.matches(deviceId) }
        return matching.firstOrNull { walletId != null && it.walletId == walletId } ?: matching.firstOrNull()
    }

    private suspend fun awaitConnectedOrNull(deviceId: String): ConnectedJadeDevice? {
        connectedDevice(deviceId)?.let { return it }
        if (isConnectInProgress()) {
            transportReconnectJob?.takeIf { it.isActive }?.join()
            waitForConnectAttempt(deviceId)
            connectedDevice(deviceId)?.let { return it }
        }
        return null
    }

    private suspend fun connectedDevice(deviceId: String): ConnectedJadeDevice? {
        val current = _state.value.connected ?: return null
        return if (current.matches(deviceId) && jadeService.isConnected()) current else null
    }

    private suspend fun waitForConnectAttempt(deviceId: String) {
        runCatching {
            withTimeout(CONNECT_ATTEMPT_MAX_WAIT) {
                while (true) {
                    if (connectedDevice(deviceId) != null) return@withTimeout
                    if (!isConnectInProgress()) return@withTimeout
                    delay(CONNECT_ATTEMPT_POLL_INTERVAL)
                }
            }
        }.onFailure {
            if (it is CancellationException && it !is TimeoutCancellationException) throw it
        }
    }

    /**
     * Waits out an external disconnect notification, per [disconnectNoticeMutex], and the disconnects asked of
     * bitkit-core that have not ended, each of which has a limit.
     */
    private suspend fun awaitDisconnectNotice() {
        disconnectNoticeMutex.withLock { }
        disconnectsInFlight.first { it == 0 }
    }

    private fun isConnectInProgress(): Boolean = _state.value.let { it.isConnecting || it.isAutoReconnecting }

    private fun launchTransportReconnect(transportType: TransportType) {
        if (transportReconnectJob?.isActive == true) return
        transportReconnectJob = scope.launch { retryAutoReconnect(transportType) }
    }

    private suspend fun retryAutoReconnect(transportType: TransportType) {
        repeat(TRANSPORT_RESTORED_MAX_ATTEMPTS) { attempt ->
            if (_state.value.connected != null || isConnectInProgress()) return
            delay(TRANSPORT_RESTORED_RECONNECT_DELAY * (attempt + 1))
            if (_state.value.connected != null || isConnectInProgress()) return
            Logger.info(
                "Attempting Jade auto-reconnect after transport restored, attempt '${attempt + 1}'",
                context = TAG
            )
            val result = autoReconnect(preferredTransport = transportType)
            if (result.isSuccess) return
            if (result.exceptionOrNull()?.isJadeDeviceBusy() == true) return
        }
    }

    private fun observeExternalDisconnects() {
        jadeTransport.externalDisconnect.onEach { path ->
            val connected = _state.value.connected ?: return@onEach
            if (connected.path != path) return@onEach
            Logger.warn("External disconnect detected for Jade '${connected.id}'", context = TAG)
            _state.update { it.copy(connected = null, error = "Device disconnected") }
            disconnectNoticeMutex.withLock {
                runSuspendCatching { jadeService.notifyDisconnected(path) }
                    .onFailure { Logger.warn("Failed to report Jade disconnect", it, context = TAG) }
            }
        }.launchIn(scope)
    }

    private fun observeTransportRestored() {
        jadeTransport.transportRestored.onEach { launchTransportReconnect(it) }.launchIn(scope)
    }

    private suspend fun awaitSetup() {
        initialize().getOrThrow()
        isSetup.await()
    }

    private suspend fun loadKnownDevices(): List<KnownDevice> = runSuspendCatching {
        val devices = hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM)
        val migrated = devices.withHardwareWalletIds()
        if (migrated != devices) {
            hwWalletStore.saveKnownDevices(migrated, vendor = HwWalletVendor.BLOCKSTREAM)
        }
        migrated
    }.onFailure {
        Logger.error("Failed to load known Jade devices", it, context = TAG)
    }.getOrDefault(emptyList())

    /** Returns whether the list was saved. */
    private suspend fun saveKnownDevices(
        devices: List<KnownDevice>,
        pendingName: PendingNameUpdate? = null,
        droppedJadeWalletId: String? = null,
        droppedNameIds: Set<String> = emptySet(),
    ): Boolean =
        runSuspendCatching {
            if (droppedJadeWalletId == null && droppedNameIds.isEmpty()) {
                hwWalletStore.saveKnownDevices(devices, pendingName, vendor = HwWalletVendor.BLOCKSTREAM)
            } else {
                hwWalletStore.saveKnownDevicesMarkingDropped(
                    devices,
                    pendingName,
                    HwWalletVendor.BLOCKSTREAM,
                    droppedJadeWalletId,
                    droppedNameIds,
                )
            }
        }.onFailure { Logger.error("Failed to save known Jade devices", it, context = TAG) }.isSuccess

    private fun errorMessage(error: Throwable): String? = when {
        error.isJadeUserCancellation() -> null
        else -> HwErrorPresenter.userMessage(context, error, fallback = error.message.orEmpty()).ifBlank { null }
    }

    private fun KnownDevice.advertisesAs(name: String?): Boolean {
        val suffix = jadeDeviceId?.takeLast(BLE_NAME_SUFFIX_LENGTH)?.takeIf { it.isNotBlank() } ?: return false
        return name?.endsWith(suffix, ignoreCase = true) == true
    }

    private fun KnownDevice.isSameDevice(device: JadeDeviceInfo): Boolean = when (device.transport) {
        JadeTransportKind.BLUETOOTH -> path == device.path || advertisesAs(device.name)
        // A plugged-in Jade cannot be told from a paired one before connecting, so a paired USB entry
        // claims only the path it was last connected at. Any other serial device is offered, which is
        // how a second USB Jade gets paired; pairing a replugged known one again refreshes its entry.
        JadeTransportKind.SERIAL -> transportType == TransportType.USB && path == device.path
    }
}

private class JadeIdentityMismatchError : AppError("A different Jade is connected")

private class JadeDisconnectHangs : AppError("Reconnect Hardware Device")

/** A paired hardware wallet whose store could not be read or written, so it was not added. */
class HwWalletSaveException(cause: Throwable) : AppError("Could not save the hardware wallet", cause)

@Stable
data class JadeRepoState(
    val isScanning: Boolean = false,
    val isConnecting: Boolean = false,
    val isAutoReconnecting: Boolean = false,
    val isUnlocking: Boolean = false,
    val knownDevices: ImmutableList<KnownDevice> = persistentListOf(),
    val nearbyDevices: ImmutableList<JadeDeviceInfo> = persistentListOf(),
    val connected: ConnectedJadeDevice? = null,
    val error: String? = null,
) {
    fun connectedDeviceId(): String? = connected?.id

    fun connectedWalletId(): String? = connected?.walletId
}

@Stable
data class ConnectedJadeDevice(
    val id: String,
    val path: String,
    val transport: JadeTransportKind,
    val versionInfo: JadeVersionInfo,
    val walletId: String? = null,
) {
    val isLocked: Boolean
        get() = versionInfo.jadeState == JadeState.LOCKED

    fun matches(deviceId: String): Boolean = id == deviceId || path == deviceId
}

fun JadeRepoState.toHwDeviceState() = HwDeviceState(
    isScanning = isScanning,
    isConnecting = isConnecting,
    isAutoReconnecting = isAutoReconnecting,
    isUnlocking = isUnlocking,
    knownDevices = knownDevices,
    nearbyDevices = nearbyDevices.map { it.toHwNearbyDevice() }.toImmutableList(),
    connected = connected?.toHwConnectedDevice(),
    error = error,
)

fun JadeDeviceInfo.toHwNearbyDevice() = HwNearbyDevice(
    vendor = HwWalletVendor.BLOCKSTREAM,
    id = path,
    path = path,
    transportType = transport.toTransportType(),
    name = name,
    model = "Jade",
)

fun ConnectedJadeDevice.toHwConnectedDevice() = HwConnectedDevice(
    vendor = HwWalletVendor.BLOCKSTREAM,
    id = id,
    label = null,
    model = versionInfo.boardType.toJadeModel(),
    walletId = walletId,
    passphraseProtection = false,
    isLocked = isLocked,
)

/** A Jade advertises as "Jade" followed by the last six hex digits of its efuse MAC. */
private const val BLE_NAME_SUFFIX_LENGTH = 6

/** Stable entry id from the hardware id, so a USB replug refreshes the entry instead of adding one. */
private fun deviceIdFor(transport: JadeTransportKind, efuseMac: String?): String? =
    efuseMac?.takeIf { it.isNotBlank() }?.let { "jade:${transport.name.lowercase()}:$it" }

private fun JadeState.isUnlocked(): Boolean = this == JadeState.READY || this == JadeState.TEMP

/** Jade Plus reports a v2 board; every other board is the original Jade. */
private fun String?.toJadeModel(): String =
    if (this?.uppercase()?.contains("V2") == true) "Jade Plus" else "Jade"

fun JadeTransportKind.toTransportType(): TransportType = when (this) {
    JadeTransportKind.BLUETOOTH -> TransportType.BLUETOOTH
    JadeTransportKind.SERIAL -> TransportType.USB
}

fun TransportType.toJadeTransportKind(): JadeTransportKind = when (this) {
    TransportType.BLUETOOTH -> JadeTransportKind.BLUETOOTH
    TransportType.USB -> JadeTransportKind.SERIAL
    TransportType.QR -> throw AppError("A Jade added by QR code has no link to connect over")
}
