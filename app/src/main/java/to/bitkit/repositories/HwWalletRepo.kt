package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.CoinSelection
import com.synonym.bitkitcore.ComposeOutput
import com.synonym.bitkitcore.ComposeResult
import com.synonym.bitkitcore.JadeException
import com.synonym.bitkitcore.JadeTransportKind
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.TransactionDetails
import com.synonym.bitkitcore.TrezorFeatures
import com.synonym.bitkitcore.WatcherEvent
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.async.appScope
import to.bitkit.data.HwWalletStore
import to.bitkit.data.PendingNameUpdate
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.isHwSessionFailure
import to.bitkit.ext.isJadeDeviceLocked
import to.bitkit.ext.ofWallet
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.scopedId
import to.bitkit.ext.timestamp
import to.bitkit.ext.walletId
import to.bitkit.models.HwConnectedDevice
import to.bitkit.models.HwDeviceState
import to.bitkit.models.HwFundingAccount
import to.bitkit.models.HwFundingAddressType
import to.bitkit.models.HwFundingBroadcastResult
import to.bitkit.models.HwFundingSignedTx
import to.bitkit.models.HwFundingTransaction
import to.bitkit.models.HwNearbyDevice
import to.bitkit.models.HwReceiveAddress
import to.bitkit.models.HwWallet
import to.bitkit.models.HwWalletReceivedTx
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.KnownDevice
import to.bitkit.models.TransportType
import to.bitkit.models.WalletScope
import to.bitkit.models.isBlePath
import to.bitkit.models.jadeFundingWalletId
import to.bitkit.models.safe
import to.bitkit.models.toAccountType
import to.bitkit.models.toAddressType
import to.bitkit.models.toCoreNetwork
import to.bitkit.models.toTrezorCoinType
import to.bitkit.models.vendorWalletKey
import to.bitkit.models.walletKey
import to.bitkit.services.TrezorWalletMode
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Production hardware-wallet business layer. Tracks paired devices of every vendor as
 * watch-only balances by running one on-chain xpub watcher per (wallet, address type)
 * and exposing the aggregated per-wallet balance and activity to the UI.
 *
 * Device sessions are owned per vendor by [TrezorRepo] and [JadeRepo]; every call that
 * touches a device is routed by the vendor of the wallet's stored entry. The watcher and
 * on-chain transport is vendor neutral and lives in [TrezorRepo].
 */
@Singleton
class HwWalletRepo @Inject constructor(
    private val trezorRepo: TrezorRepo,
    private val jadeRepo: JadeRepo,
    private val activityRepo: ActivityRepo,
    private val preActivityMetadataRepo: PreActivityMetadataRepo,
    private val hwWalletStore: HwWalletStore,
    private val settingsStore: SettingsStore,
    private val hwRetainedSendRepo: HwRetainedSendRepo,
    private val hwQrSigner: HwQrSigner,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "HwWalletRepo"
        private const val WATCHER_ID_SEPARATOR = "|"
        private val WATCHER_START_RETRY_DELAY = 30.seconds
        const val DEVICE_LABEL_MAX_LENGTH = 50
        private const val MAX_FEE_ESTIMATES = 32

        /** How Bitkit Core begins the error of a payment whose amount and fee the wallet's coins don't cover. */
        private const val INSUFFICIENT_FUNDS = "Insufficient funds"

        /** Trezor v1 (2.4.0) tracks native SegWit accounts. */
        private val SUPPORTED_WATCHER_ADDRESS_TYPES = setOf(HwFundingAddressType.NATIVE_SEGWIT.settingsKey)

        /** A Trezor reconnect is a session handshake; a Jade one may include entering the PIN on the device. */
        private val TREZOR_RECONNECT_TIMEOUT = 30.seconds
        private val JADE_RECONNECT_TIMEOUT = 5.minutes
    }

    /** Alternates which vendor gets the Bluetooth part of a scan, to stay under Android's scan-rate limit. */
    private var scanBluetoothVendor = HwWalletVendor.TREZOR

    private val scope = appScope(ioDispatcher, TAG)

    /**
     * Exact-amount fee composes, shared by every caller asking for the same payment. A compose runs
     * on the single core queue and takes seconds, so choosing a funding source, the confirm screen
     * and a refresh that replaces a cancelled one all reuse one result. Keyed by the funding
     * account's state (balance and transactions), so any change to its coins composes again; a
     * failed compose is not kept.
     */
    private val feeEstimates = mutableMapOf<FeeEstimateKey, Deferred<Result<ULong>>>()
    private val feeEstimatesLock = Any()

    private data class FeeEstimateKey(
        val walletId: String,
        val address: String,
        val sats: ULong,
        val satsPerVByte: ULong,
        val fundingState: Int,
    )
    private val watcherMutex = Mutex()
    private val sessionMutex = Mutex()

    private val activeWatchers = mutableSetOf<String>()
    private val activeWatcherElectrumUrls = mutableMapOf<String, String>()
    private val activeWatcherWalletIds = mutableMapOf<String, String>()
    private val activeWatcherXpubs = mutableMapOf<String, String>()
    private val retryingWatcherStarts = mutableSetOf<String>()
    private val watcherSyncRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val _watcherData = MutableStateFlow<Map<String, HwWatcherData>>(emptyMap())
    private val trackedWalletIds = mutableSetOf<String>()
    private val lastPersistedHwSnapshots = mutableMapOf<String, PersistedHwSnapshot>()
    private val persistedActivityIds = mutableMapOf<String, Set<String>>()
    private val emittedReceivedTxIds = mutableSetOf<String>()

    private val _receivedTxs = MutableSharedFlow<HwWalletReceivedTx>(extraBufferCapacity = 8)

    /** Inbound transactions detected by a running watcher after its initial history sync. */
    val receivedTxs: SharedFlow<HwWalletReceivedTx> = _receivedTxs.asSharedFlow()

    /**
     * Forwards UI-delivered transport events, e.g. the USB attach intent from the OS app picker. A vendor
     * with nothing paired has nothing to reconnect, and the Jade USB ids are generic serial bridges, so
     * such an event must not tear down the session of the other vendor.
     */
    fun onTransportRestored(transportType: TransportType, vendor: HwWalletVendor? = null) {
        scope.launch {
            sessionMutex.withLock {
                val target = vendor ?: preferredReconnectVendor(transportType)
                val reconnectable = hwWalletStore.loadKnownDevices()
                    .filter { it.transportType != TransportType.QR }
                if (reconnectable.none { it.vendor == target }) return@withLock
                disconnectOtherVendor(target).onFailure {
                    Logger.warn("Failed to prepare '$target' transport restore", it, context = TAG)
                    return@withLock
                }
                when (target) {
                    HwWalletVendor.TREZOR -> trezorRepo.onTransportRestored(transportType)
                    HwWalletVendor.BLOCKSTREAM -> jadeRepo.onTransportRestored(transportType)
                }
            }
        }
    }

    fun onAppForegrounded() {
        scope.launch {
            sessionMutex.withLock {
                val target = preferredReconnectVendor(TransportType.BLUETOOTH)
                disconnectOtherVendor(target).onFailure {
                    Logger.warn("Failed to prepare '$target' foreground reconnect", it, context = TAG)
                    return@withLock
                }
                when (target) {
                    HwWalletVendor.TREZOR -> trezorRepo.onAppForegrounded()
                    HwWalletVendor.BLOCKSTREAM -> jadeRepo.onAppForegrounded()
                }
            }
        }
    }

    private suspend fun preferredReconnectVendor(transportType: TransportType): HwWalletVendor {
        trezorRepo.state.value.connected?.let { return HwWalletVendor.TREZOR }
        jadeRepo.state.value.connected?.let { return HwWalletVendor.BLOCKSTREAM }
        return hwWalletStore.loadKnownDevices()
            .filter { it.transportType == transportType }
            .maxByOrNull { it.lastConnectedAt }
            ?.vendor
            ?: HwWalletVendor.TREZOR
    }

    private fun isOtherVendorActive(vendor: HwWalletVendor): Boolean = when (vendor) {
        HwWalletVendor.TREZOR -> jadeRepo.state.value.let {
            it.connected != null || it.isConnecting || it.isAutoReconnecting
        }
        HwWalletVendor.BLOCKSTREAM -> trezorRepo.state.value.let {
            it.connected != null || it.isConnecting || it.isAutoReconnecting
        }
    }

    private suspend fun disconnectOtherVendor(vendor: HwWalletVendor): Result<Unit> = when (vendor) {
        HwWalletVendor.TREZOR -> {
            val jadeState = jadeRepo.state.value
            when {
                jadeState.connected != null -> jadeRepo.disconnect()
                jadeState.isConnecting || jadeState.isAutoReconnecting -> jadeRepo.cancelPendingConnection("")
                else -> Result.success(Unit)
            }
        }
        HwWalletVendor.BLOCKSTREAM -> {
            val trezorState = trezorRepo.state.value
            if (trezorState.connected != null || trezorState.isConnecting || trezorState.isAutoReconnecting) {
                trezorRepo.cancelPairingCode()
                trezorRepo.disconnect()
            } else {
                Result.success(Unit)
            }
        }
    }

    /** The whole app left the foreground; a Jade releases its Bluetooth link after a grace period. */
    fun onAppBackgrounded() = jadeRepo.onAppBackgrounded()

    /** The app's last activity is finishing; every Jade link, core session and cached connection is released. */
    fun onActivityFinishing() = jadeRepo.releaseAllConnections()

    fun warmUpKnownDevice(walletId: String) {
        scope.launch {
            if (isQrWallet(walletId)) return@launch
            sessionMutex.withLock {
                val deviceId = transportDeviceIdOrNull(walletId) ?: return@withLock
                val vendor = vendorOf(walletId)
                if (isOtherVendorActive(vendor)) return@withLock
                when (vendor) {
                    HwWalletVendor.TREZOR -> trezorRepo.warmUpKnownDevice(deviceId)
                    HwWalletVendor.BLOCKSTREAM -> jadeRepo.warmUpKnownDevice(deviceId, walletId)
                }
            }
        }
    }

    /**
     * Whether [walletId] was added by QR code only. Such a wallet never connects: its device steps are QR
     * codes the user scans with the device. A wallet also paired over Bluetooth or USB uses that link.
     */
    suspend fun isQrWallet(walletId: String): Boolean = withContext(ioDispatcher) {
        val devices = devicesForWallet(walletId)
        devices.isNotEmpty() && devices.all { it.transportType == TransportType.QR }
    }

    /** Answers a Jade's QR unlock request; see [JadeRepo.qrPinReply]. */
    suspend fun jadeQrPinReply(request: ByteArray): Result<ImmutableList<String>> = jadeRepo.qrPinReply(request)

    /** Adds a Jade from the account QR code it showed; see [JadeRepo.addQrDevice]. */
    suspend fun addJadeQrDevice(cbor: ByteArray): Result<HwConnectedDevice> =
        jadeRepo.addQrDevice(cbor).map {
            HwConnectedDevice(vendor = HwWalletVendor.BLOCKSTREAM, id = it.id, walletId = it.walletId)
        }

    /** The vendor of the device tracking [walletId]; entries stored before Jade existed are Trezor ones. */
    private suspend fun vendorOf(walletId: String): HwWalletVendor =
        devicesForWallet(walletId).firstOrNull()?.vendor ?: HwWalletVendor.TREZOR

    /** How long a reconnect may take before the UI gives up; a Jade may be waiting for its PIN. */
    suspend fun reconnectTimeout(walletId: String): Duration = when (vendorOf(walletId)) {
        HwWalletVendor.TREZOR -> TREZOR_RECONNECT_TIMEOUT
        HwWalletVendor.BLOCKSTREAM -> JADE_RECONNECT_TIMEOUT
    }

    /**
     * Entries tracking one wallet identity. A physical device holds the standard wallet plus one
     * entry per passphrase wallet, and each of those is stored once per transport it paired over.
     */
    private suspend fun devicesForWallet(walletId: String): List<KnownDevice> =
        hwWalletStore.loadKnownDevices().filter { it.resolvedWalletId() == walletId }

    /** Transport-level id to reach [walletId] with: the connected entry, else the most recent one. */
    private suspend fun transportDeviceIdOrNull(walletId: String): String? {
        // A QR entry has no link, so a wallet also paired over Bluetooth or USB is reached there.
        val devices = devicesForWallet(walletId).let { all ->
            all.filterNot { it.transportType == TransportType.QR }.ifEmpty { all }
        }
        val connectedId = deviceState.value.connectedDeviceId()
        return devices.find { it.id == connectedId }?.id ?: devices.maxByOrNull { it.lastConnectedAt }?.id
    }

    private suspend fun transportDeviceId(walletId: String): String =
        requireNotNull(transportDeviceIdOrNull(walletId)) { "Unknown hardware wallet '$walletId'" }

    /** Answers every hardware wallet prompt at once from the start of a wipe until its end, as nobody can enter one. */
    fun setWiping(enabled: Boolean) = trezorRepo.setWiping(enabled)

    /** Resets every vendor's state, failing when a hardware wallet credential is left behind. */
    suspend fun resetState(): Result<Unit> = withContext(ioDispatcher) {
        watcherMutex.withLock {
            activeWatchers.toList().forEach { watcherId ->
                trezorRepo.stopWatcher(watcherId)
                    .onFailure { Logger.warn("Failed to stop watcher '$watcherId' while resetting", it, context = TAG) }
            }
            activeWatchers.clear()
            activeWatcherElectrumUrls.clear()
            activeWatcherWalletIds.clear()
            activeWatcherXpubs.clear()
            retryingWatcherStarts.clear()
            trackedWalletIds.clear()
            lastPersistedHwSnapshots.clear()
            persistedActivityIds.clear()
            emittedReceivedTxIds.clear()
            _watcherData.update { emptyMap() }
        }
        val trezorReset = trezorRepo.resetState()
        jadeRepo.resetState()
        trezorReset
    }

    /** Pairing-code request raised by the device during connect; the UI shows the Pair Device sheet. */
    val needsPairingCode = trezorRepo.needsPairingCode

    /** Identity of the active request, incremented for each pairing-code callback. */
    val pairingCodeRequestId = trezorRepo.pairingCodeRequestId

    fun submitPairingCode(code: String) = trezorRepo.submitPairingCode(code)

    fun cancelPairingCode() = trezorRepo.cancelPairingCode()

    fun cancelPendingConnection(deviceId: String, vendor: HwWalletVendor) {
        if (vendor == HwWalletVendor.TREZOR) trezorRepo.cancelPairingCode()
        scope.launch {
            val result = when (vendor) {
                HwWalletVendor.TREZOR -> trezorRepo.disconnectStaleSession(deviceId)
                HwWalletVendor.BLOCKSTREAM -> jadeRepo.cancelPendingConnection(deviceId)
            }
            result.onFailure {
                Logger.warn("Failed to cancel pending hardware connection for '$deviceId'", it, context = TAG)
            }
        }
    }

    /** Device discovery and connection state of every vendor, merged for the Connect Hardware flow. */
    val deviceState: StateFlow<HwDeviceState> = combine(trezorRepo.state, jadeRepo.state) { trezor, jade ->
        val trezorState = trezor.toHwDeviceState()
        val jadeState = jade.toHwDeviceState()
        HwDeviceState(
            isScanning = trezorState.isScanning || jadeState.isScanning,
            isConnecting = trezorState.isConnecting || jadeState.isConnecting,
            isAutoReconnecting = trezorState.isAutoReconnecting || jadeState.isAutoReconnecting,
            isUnlocking = jadeState.isUnlocking,
            knownDevices = (trezorState.knownDevices + jadeState.knownDevices).toImmutableList(),
            nearbyDevices = (trezorState.nearbyDevices + jadeState.nearbyDevices).toImmutableList(),
            connected = trezorState.connected ?: jadeState.connected,
            error = trezorState.error ?: jadeState.error,
        )
    }.stateIn(scope, SharingStarted.Eagerly, HwDeviceState())

    /**
     * Scans every vendor for nearby unpaired devices; results land in [deviceState]'s nearbyDevices.
     * USB is enumerated for both vendors every time, while the Bluetooth part alternates between
     * them: Android throttles apps that start scans too often, and a scan drops any open Bluetooth
     * link, so none runs while either vendor holds one. Succeeds when either vendor's scan does.
     */
    suspend fun scan(
        includeBluetooth: Boolean = true,
    ): Result<List<HwNearbyDevice>> = withContext(ioDispatcher) {
        val bluetoothVendor = scanBluetoothVendor
        scanBluetoothVendor = when (bluetoothVendor) {
            HwWalletVendor.TREZOR -> HwWalletVendor.BLOCKSTREAM
            HwWalletVendor.BLOCKSTREAM -> HwWalletVendor.TREZOR
        }
        val bluetoothFree = includeBluetooth && !hasOpenBluetoothSession()
        val trezor = trezorRepo.scan(includeBluetooth = bluetoothFree && bluetoothVendor == HwWalletVendor.TREZOR)
        val jade = jadeRepo.scan(includeBluetooth = bluetoothFree && bluetoothVendor == HwWalletVendor.BLOCKSTREAM)
        if (trezor.isFailure && jade.isFailure) {
            return@withContext Result.failure(checkNotNull(trezor.exceptionOrNull()))
        }
        val found = trezor.getOrDefault(emptyList()).map { it.toHwNearbyDevice() } +
            jade.getOrDefault(emptyList()).map { it.toHwNearbyDevice() }
        Result.success(found)
    }

    private suspend fun hasOpenBluetoothSession(): Boolean {
        if (jadeRepo.state.value.connected?.transport == JadeTransportKind.BLUETOOTH) return true
        val trezorId = trezorRepo.state.value.connected?.id ?: return false
        return devicesForDeviceId(trezorId).any { it.transportType == TransportType.BLUETOOTH } ||
            trezorId.isBlePath()
    }

    private suspend fun devicesForDeviceId(deviceId: String): List<KnownDevice> =
        hwWalletStore.loadKnownDevices().filter { it.id == deviceId || it.path == deviceId }

    /** [advertisedName] is what a Bluetooth scan reported, which is how a rebooted Jade is recognised. */
    suspend fun hasKnownDevice(
        deviceId: String,
        vendor: HwWalletVendor? = null,
        advertisedName: String? = null,
    ): Boolean = when (vendor) {
        HwWalletVendor.TREZOR -> trezorRepo.hasKnownDevice(deviceId)
        // A USB path is renumbered on every plug, so any paired USB Jade claims a plugged-in one.
        HwWalletVendor.BLOCKSTREAM -> jadeRepo.hasKnownUsbDevice(deviceId)
        null -> trezorRepo.hasKnownDevice(deviceId) || jadeRepo.hasKnownDevice(deviceId, advertisedName)
    }

    /** Connects and pairs a discovered device, persisting it as a watch-only known device. */
    suspend fun connect(
        deviceId: String,
        vendor: HwWalletVendor = HwWalletVendor.TREZOR,
    ): Result<HwConnectedDevice> = withContext(ioDispatcher) {
        sessionMutex.withLock {
            runSuspendCatching {
                disconnectOtherVendor(vendor).getOrThrow()
                when (vendor) {
                    HwWalletVendor.TREZOR -> {
                        trezorRepo.resetWalletSelection()
                        val features = trezorRepo.connect(deviceId).getOrThrow()
                        trezorRepo.state.value.connected?.toHwConnectedDevice()
                            ?: features.toHwConnectedDevice(deviceId)
                    }
                    HwWalletVendor.BLOCKSTREAM -> jadeRepo.connect(deviceId).getOrThrow().toHwConnectedDevice()
                }
            }
        }
    }

    /**
     * Opens the passphrase (hidden) wallet of an already paired device and watches it as its own
     * identity, returning its wallet id. The passphrase is bound to a fresh Trezor session and is
     * never persisted; re-entering it is what makes the wallet reachable again.
     *
     * Re-entering a passphrase that is already watched updates that entry rather than adding a
     * second one, and reports [HwPassphraseAlreadyAddedError] so the UI can say so.
     */
    suspend fun connectWithPassphrase(deviceId: String, passphrase: String): Result<String> =
        withContext(ioDispatcher) {
            sessionMutex.withLock {
                runSuspendCatching {
                    disconnectOtherVendor(HwWalletVendor.TREZOR).getOrThrow()
                    // A device with passphrase protection turned off ignores the passphrase and simply
                    // reopens the standard wallet, which would surface as "already added" and leave the
                    // user retyping a passphrase that can never take effect. Only the device can say
                    // that though: with no session there is nothing to ask, and sending the user to
                    // enable a setting they already have on helps nobody.
                    if (jadeRepo.state.value.connected?.matches(deviceId) == true) throw HwPassphraseDisabledError()
                    val features = trezorRepo.state.value.connectedDevice()
                        ?: throw AppError("Lost the session with device '$deviceId' before reading its wallet")
                    if (features.passphraseProtection != true) throw HwPassphraseDisabledError()
                    val watchedWalletIds = hwWalletStore.loadKnownDevices().mapNotNull { it.resolvedWalletId() }.toSet()
                    trezorRepo.setWalletMode(TrezorWalletMode.PASSPHRASE_HOST, passphrase).getOrThrow()
                    val walletId = requireNotNull(trezorRepo.state.value.connectedWalletId()) {
                        "Could not read the accounts of the passphrase wallet from device '$deviceId'"
                    }
                    if (walletId in watchedWalletIds) throw HwPassphraseAlreadyAddedError()
                    walletId
                }
            }
        }

    /** Reconnects a known paired wallet so its session is live for on-device signing. */
    suspend fun reconnect(
        walletId: String,
        forceSession: Boolean = false,
    ): Result<HwConnectedDevice> = withContext(ioDispatcher) {
        sessionMutex.withLock {
            runSuspendCatching {
                val deviceId = transportDeviceId(walletId)
                val vendor = vendorOf(walletId)
                disconnectOtherVendor(vendor).getOrThrow()
                when (vendor) {
                    HwWalletVendor.TREZOR -> trezorRepo.connectKnownDevice(deviceId, forceSession = forceSession)
                        .getOrThrow()
                        .toHwConnectedDevice(deviceId)
                    HwWalletVendor.BLOCKSTREAM -> jadeRepo.connectKnownDevice(deviceId, walletId, forceSession)
                        .getOrThrow()
                        .requireWallet(walletId)
                        .toHwConnectedDevice()
                }
            }
        }
    }

    /**
     * Makes the device session belong to [walletId], not merely to its transport. A device holds
     * one identity open at a time, so a session opened for another wallet on the same device would
     * otherwise be accepted and sign with the wrong seed. The standard wallet needs no secret to
     * reopen; a passphrase wallet does, which the caller has to collect.
     */
    suspend fun ensureConnected(walletId: String): Result<HwConnectedDevice> = withContext(ioDispatcher) {
        if (isQrWallet(walletId)) {
            // Nothing to connect: every device step of a QR wallet is a QR code the user scans.
            return@withContext runSuspendCatching {
                HwConnectedDevice(vendor = vendorOf(walletId), id = transportDeviceId(walletId), walletId = walletId)
            }
        }
        sessionMutex.withLock {
            runSuspendCatching {
                val deviceId = transportDeviceId(walletId)
                val vendor = vendorOf(walletId)
                disconnectOtherVendor(vendor).getOrThrow()
                if (vendor == HwWalletVendor.BLOCKSTREAM) {
                    return@runSuspendCatching jadeRepo.ensureConnected(deviceId, walletId)
                        .getOrThrow()
                        .requireWallet(walletId)
                        .toHwConnectedDevice()
                }
                val features = trezorRepo.ensureConnected(deviceId).getOrThrow().toHwConnectedDevice(deviceId)
                if (trezorRepo.state.value.connectedWalletId().isIdentityOf(walletId)) {
                    return@runSuspendCatching features
                }

                Logger.info("Reopening '$walletId': session belongs to another identity", context = TAG)
                if (devicesForWallet(walletId).any { it.passphraseProtected }) throw HwPassphraseRequiredError()

                val reopened = trezorRepo.setWalletMode(TrezorWalletMode.STANDARD).getOrThrow()
                if (!trezorRepo.state.value.connectedWalletId().isIdentityOf(walletId)) {
                    // Passphrase wallets already returned above, so this one has none to ask for: the
                    // device simply is not holding it, which is a reconnect failure.
                    throw AppError("Device '$deviceId' is not holding wallet '$walletId'")
                }
                reopened.toHwConnectedDevice(deviceId)
            }
        }
    }

    private suspend fun String?.isIdentityOf(walletId: String): Boolean = when {
        this == walletId -> true
        this != null -> false
        // A session whose accounts could not be read reports no identity. The standard wallet
        // tolerates that, since reopening it proves nothing either; a hidden wallet is only ever
        // opened by proving its identity, so an unresolved session is never one of them.
        else -> devicesForWallet(walletId).none { it.passphraseProtected }
    }

    /**
     * Whether reaching [walletId] needs the passphrase again. The device only holds one hidden
     * wallet open at a time and forgets the passphrase with the session, so a passphrase wallet
     * that is not the live session cannot be reconnected — or signed with — without it.
     */
    suspend fun needsPassphrase(walletId: String): Boolean = withContext(ioDispatcher) {
        val devices = devicesForWallet(walletId)
        devices.any { it.passphraseProtected } && trezorRepo.state.value.connectedWalletId() != walletId
    }

    private fun HwWalletVendor.requirePassphraseSupport() {
        if (this == HwWalletVendor.BLOCKSTREAM) throw HwPassphraseDisabledError()
    }

    /**
     * Reopens a watched passphrase wallet for signing. A wrong passphrase is not rejected by the
     * device — it silently derives a different wallet — so the reopened session is only accepted
     * when its accounts resolve back to [walletId]; anything else is torn down again and reported
     * as [HwPassphraseMismatchError] rather than signing from the wrong wallet.
     */
    suspend fun reconnectWithPassphrase(walletId: String, passphrase: String): Result<Unit> =
        withContext(ioDispatcher) {
            sessionMutex.withLock {
                runSuspendCatching {
                    vendorOf(walletId).requirePassphraseSupport()
                    disconnectOtherVendor(HwWalletVendor.TREZOR).getOrThrow()
                    val deviceId = transportDeviceId(walletId)
                    val watchedBefore = hwWalletStore.loadKnownDevices().mapNotNull { it.resolvedWalletId() }.toSet()
                    // Not setWalletMode: the session this reopens is usually already gone, either
                    // because the app restarted or because a wrong passphrase closed it.
                    trezorRepo.connectWithWalletMode(
                        deviceId,
                        TrezorWalletMode.PASSPHRASE_HOST,
                        passphrase,
                    ).getOrThrow()
                    val opened = trezorRepo.state.value.connectedWalletId()
                    if (opened == walletId) return@runSuspendCatching

                    if (opened == null) {
                        // The session opened but its accounts could not be read, so nothing says the
                        // passphrase was wrong. Tear it down: an unresolved session is refused by every
                        // later hidden-wallet call anyway.
                        trezorRepo.disconnectStaleSession(deviceId)
                        throw AppError("Could not read the accounts of the reopened wallet on '$deviceId'")
                    }

                    Logger.warn("Rejected hardware session for '$walletId': opened wallet '$opened'", context = TAG)
                    // Reading the accounts of the wrong wallet already stored it; a mistyped passphrase
                    // must not leave a stray watch-only wallet behind. Its backup data is kept: the wallet
                    // is a real one the user owns, and storing it has already consumed any name restored
                    // for it into the entry about to be forgotten.
                    if (opened !in watchedBefore) {
                        removeDevice(opened, keepBackupData = true)
                            .onFailure { Logger.warn("Failed to drop unwatched wallet '$opened'", it, context = TAG) }
                    }
                    trezorRepo.disconnectStaleSession(deviceId)
                    throw HwPassphraseMismatchError()
                }
            }
        }

    suspend fun isKnownBluetoothDevice(walletId: String): Boolean = withContext(ioDispatcher) {
        val deviceId = transportDeviceIdOrNull(walletId) ?: return@withContext false
        when (vendorOf(walletId)) {
            HwWalletVendor.TREZOR -> trezorRepo.isKnownBluetoothDevice(deviceId)
            HwWalletVendor.BLOCKSTREAM -> jadeRepo.isKnownBluetoothDevice(deviceId)
        }
    }

    suspend fun getFundingAccount(
        walletId: String,
        addressType: HwFundingAddressType = HwFundingAddressType.DEFAULT,
    ): Result<HwFundingAccount> = withContext(ioDispatcher) {
        runSuspendCatching {
            val devices = devicesForWallet(walletId)
            // The key the device reported over its link wins over one read from a QR code.
            val target = requireNotNull(
                devices.sortedBy { it.transportType == TransportType.QR }
                    .firstOrNull { it.xpubs.containsKey(addressType.settingsKey) },
            ) {
                "Hardware wallet '$walletId' has no '${addressType.settingsKey}' account"
            }
            val xpub = requireNotNull(target.xpubs[addressType.settingsKey]) {
                "Hardware wallet '$walletId' has no '${addressType.settingsKey}' account"
            }
            val balanceSats = _watcherData.value
                .values
                .filter { it.addressType == addressType && it.walletId == walletId }
                .fold(0uL) { acc, watcher -> acc + watcher.balanceSats }
            when (target.vendor) {
                HwWalletVendor.TREZOR -> HwFundingAccount.Trezor(
                    xpub = xpub,
                    addressType = addressType,
                    balanceSats = balanceSats,
                )
                HwWalletVendor.BLOCKSTREAM -> HwFundingAccount.Jade(
                    xpub = xpub,
                    addressType = addressType,
                    balanceSats = balanceSats,
                )
            }
        }
    }

    /** Resolves the next unused external address from watcher state, falling back to an account scan. */
    suspend fun getReceiveAddress(
        walletId: String,
        addressType: HwFundingAddressType = HwFundingAddressType.DEFAULT,
    ): Result<HwReceiveAddress> = withContext(ioDispatcher) {
        runSuspendCatching {
            watcherReceiveAddress(walletId, addressType)?.let { return@runSuspendCatching it }
            val account = getFundingAccount(walletId, addressType).getOrThrow()
            val accountInfo = trezorRepo.getAccountInfo(
                extendedKey = account.xpub,
                network = Env.network.toCoreNetwork(),
                scriptType = account.accountType,
            ).getOrThrow()
            val unused = requireNotNull(accountInfo.account.addresses.unused.firstOrNull()) {
                "No unused external address returned for hardware wallet '$walletId'"
            }
            val scannedAddress = HwReceiveAddress(
                address = unused.address,
                path = unused.path,
                addressType = addressType,
            )
            watcherReceiveAddress(walletId, addressType) ?: scannedAddress
        }
    }

    fun observeReceiveAddress(
        walletId: String,
        addressType: HwFundingAddressType = HwFundingAddressType.DEFAULT,
    ): Flow<HwReceiveAddress?> = _watcherData
        .map { watcherData -> watcherData.receiveAddress(walletId, addressType) }
        .distinctUntilChanged()

    private fun watcherReceiveAddress(
        walletId: String,
        addressType: HwFundingAddressType,
    ): HwReceiveAddress? = _watcherData.value.receiveAddress(walletId, addressType)

    /** Displays the exact address currently shown by Bitkit on the device and rejects a mismatch. */
    suspend fun verifyReceiveAddress(
        walletId: String,
        receiveAddress: HwReceiveAddress,
    ): Result<Unit> = withContext(ioDispatcher) {
        if (isQrWallet(walletId)) {
            // The device searches its own accounts for a scanned address and confirms on its screen.
            return@withContext runSuspendCatching { hwQrSigner.showAddress(receiveAddress.address) }
        }
        if (vendorOf(walletId) == HwWalletVendor.BLOCKSTREAM) {
            return@withContext verifyJadeReceiveAddress(walletId, receiveAddress)
        }
        runSuspendCatching {
            suspend fun readOnDevice() = trezorRepo.getAddress(
                path = receiveAddress.path,
                showOnTrezor = true,
                scriptType = receiveAddress.addressType.trezorScriptType,
                coin = Env.network.toTrezorCoinType(),
            ).getOrThrow()

            ensureConnected(walletId).getOrThrow()
            val firstAttempt = runSuspendCatching { readOnDevice() }
            val firstError = firstAttempt.exceptionOrNull()
            val response = if (firstError == null) {
                firstAttempt.getOrThrow()
            } else {
                if (!firstError.isHwSessionFailure()) throw firstError
                disconnectStaleSession(walletId).getOrThrow()
                ensureConnected(walletId).getOrThrow()
                runSuspendCatching { readOnDevice() }
                    .onFailure {
                        if (it.isHwSessionFailure()) {
                            disconnectStaleSession(walletId).getOrThrow()
                        }
                    }
                    .getOrThrow()
            }
            if (response.address != receiveAddress.address) {
                throw HwReceiveAddressMismatchError(
                    "Address verification failed: Trezor returned '${response.address}' for " +
                        "'${receiveAddress.path}', expected '${receiveAddress.address}'"
                )
            }
        }
    }

    /** Jade compares on the device itself: it shows the address and answers with a mismatch error. */
    private suspend fun verifyJadeReceiveAddress(
        walletId: String,
        receiveAddress: HwReceiveAddress,
    ): Result<Unit> = runSuspendCatching {
        suspend fun verifyOnDevice() = jadeRepo.verifyAddress(
            addressType = receiveAddress.addressType,
            derivationPath = receiveAddress.path,
            expectedAddress = receiveAddress.address,
        ).getOrThrow()

        ensureConnected(walletId).getOrThrow()
        runSuspendCatching { verifyOnDevice() }
            .recoverCatching { error ->
                // A Jade logged out on the device asks for its PIN on reconnect, which also checks its wallet.
                if (!error.isJadeDeviceLocked()) throw error
                ensureConnected(walletId).getOrThrow()
                verifyOnDevice()
            }
            .recoverCatching { error ->
                if (!error.isHwSessionFailure()) throw error
                disconnectStaleSession(walletId).getOrThrow()
                ensureConnected(walletId).getOrThrow()
                runSuspendCatching { verifyOnDevice() }
                    .onFailure { if (it.isHwSessionFailure()) disconnectStaleSession(walletId).getOrThrow() }
                    .getOrThrow()
            }
            .recoverCatching { error ->
                if (error !is JadeException.AddressMismatch) throw error
                throw HwReceiveAddressMismatchError(
                    "Address verification failed: Jade returned '${error.returned}' for " +
                        "'${receiveAddress.path}', expected '${receiveAddress.address}'"
                )
            }
            .getOrThrow()
    }

    /** Composes the exact on-chain funding payment before prompting for the Trezor signature. */
    suspend fun composeFundingTransaction(
        walletId: String,
        address: String,
        sats: ULong,
        satsPerVByte: ULong,
    ): Result<HwFundingTransaction> = withContext(ioDispatcher) {
        runSuspendCatching {
            val account = getFundingAccount(walletId).getOrThrow()
            val network = Env.network.toCoreNetwork()
            val outputs = listOf(ComposeOutput.Payment(address = address, amountSats = sats))
            val composed = when (account) {
                is HwFundingAccount.Trezor -> trezorRepo.composeTransaction(
                    extendedKey = account.xpub,
                    outputs = outputs,
                    feeRates = listOf(satsPerVByte.toFloat()),
                    network = network,
                    accountType = account.accountType,
                    coinSelection = CoinSelection.BRANCH_AND_BOUND,
                ).getOrThrow()
                // The PSBT must carry the Jade's key origins, or the device signs nothing.
                is HwFundingAccount.Jade -> {
                    val fingerprint = qrMasterFingerprint(walletId) ?: run {
                        ensureConnected(walletId).getOrThrow()
                        jadeRepo.getMasterFingerprint().getOrThrow()
                    }
                    trezorRepo.composeTransactionOffline(
                        extendedKey = account.xpub,
                        outputs = outputs,
                        feeRates = listOf(satsPerVByte.toFloat()),
                        network = network,
                        accountType = account.accountType,
                        coinSelection = CoinSelection.BRANCH_AND_BOUND,
                        fingerprint = fingerprint,
                    ).getOrThrow()
                }
            }
            val success = composed.filterIsInstance<ComposeResult.Success>().firstOrNull()
                ?: throw AppError(
                    composed.filterIsInstance<ComposeResult.Error>().firstOrNull()?.error
                        ?: "Failed to compose hardware transfer"
                )
            HwFundingTransaction(
                psbt = success.psbt,
                miningFeeSats = success.fee,
                feeRate = success.feeRate,
                totalSpent = success.totalSpent,
                satsPerVByte = satsPerVByte,
            )
        }
    }

    /** Estimates the exact funding fee from the public account key without opening the device. */
    suspend fun estimateFundingMiningFee(
        walletId: String,
        address: String,
        sats: ULong,
        satsPerVByte: ULong,
    ): Result<ULong> {
        val key = FeeEstimateKey(
            walletId = walletId,
            address = address,
            sats = sats,
            satsPerVByte = satsPerVByte,
            fundingState = fundingState(walletId),
        )
        val estimate = synchronized(feeEstimatesLock) {
            feeEstimates.keys.removeAll { it.walletId == walletId && it.fundingState != key.fundingState }
            if (feeEstimates.size >= MAX_FEE_ESTIMATES && key !in feeEstimates) feeEstimates.clear()
            feeEstimates[key] ?: run {
                // Owned by the repository scope, so a caller that is cancelled mid-compose leaves
                // the result for the next caller instead of discarding it.
                // Started only once stored, so a compose that ends at once can still drop itself.
                val created = scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
                    runSuspendCatching {
                        composeFundingOffline(
                            walletId = walletId,
                            output = ComposeOutput.Payment(address = address, amountSats = sats),
                            satsPerVByte = satsPerVByte,
                        ).fee
                    }.also { result ->
                        // Dropped by the compose itself, not by a waiting caller, which may be gone.
                        if (result.isFailure) forgetFeeEstimate(key, coroutineContext.job)
                    }
                }
                feeEstimates[key] = created
                created.invokeOnCompletion { cause -> if (cause != null) forgetFeeEstimate(key, created) }
                created.start()
                created
            }
        }
        return estimate.await()
    }

    private fun forgetFeeEstimate(key: FeeEstimateKey, estimate: Job) = synchronized(feeEstimatesLock) {
        if (feeEstimates[key] === estimate) feeEstimates.remove(key)
    }

    /**
     * Changes whenever the funding account's coins can have changed: any transaction added, replaced
     * or dropped, or a balance change. The balance alone can return to the same total over other coins.
     */
    private fun fundingState(walletId: String): Int {
        val funding = _watcherData.value.values.filter {
            it.walletId == walletId && it.addressType == HwFundingAddressType.DEFAULT
        }
        val balance = funding.fold(0uL) { acc, watcher -> acc + watcher.balanceSats }
        val txIds = funding.flatMap { watcher ->
            watcher.activities.filterIsInstance<Activity.Onchain>().map { it.v1.txId }
        }.sorted()
        return (listOf(balance.toString()) + txIds).hashCode()
    }

    /** Exact amount available after the coin-selection fee, computed offline from the account xpub. */
    suspend fun maxSpendableFunding(
        walletId: String,
        address: String,
        satsPerVByte: ULong,
    ): Result<ULong> = withContext(ioDispatcher) {
        runSuspendCatching {
            val success = composeFundingOffline(
                walletId = walletId,
                output = ComposeOutput.SendMax(address = address),
                satsPerVByte = satsPerVByte,
            )
            success.totalSpent.safe() - success.fee.safe()
        }
    }

    private suspend fun composeFundingOffline(
        walletId: String,
        output: ComposeOutput,
        satsPerVByte: ULong,
    ): ComposeResult.Success {
        val account = getFundingAccount(walletId).getOrThrow()
        val composed = trezorRepo.composeTransactionOffline(
            extendedKey = account.xpub,
            outputs = listOf(output),
            feeRates = listOf(satsPerVByte.toFloat()),
            network = Env.network.toCoreNetwork(),
            accountType = account.accountType,
            coinSelection = CoinSelection.BRANCH_AND_BOUND,
        ).getOrThrow()
        composed.filterIsInstance<ComposeResult.Success>().firstOrNull()?.let { return it }
        val error = composed.filterIsInstance<ComposeResult.Error>().firstOrNull()?.error
            ?: "Failed to compose hardware wallet payment"
        throw if (error.startsWith(INSUFFICIENT_FUNDS)) HwInsufficientFundsError(error) else AppError(error)
    }

    /** Signs a composed funding payment on the device. */
    suspend fun signFunding(
        walletId: String,
        funding: HwFundingTransaction,
    ): Result<HwFundingSignedTx> = withContext(ioDispatcher) {
        runSuspendCatching {
            val serializedTx = when (vendorOf(walletId)) {
                HwWalletVendor.TREZOR -> signTrezorFunding(walletId, funding)
                HwWalletVendor.BLOCKSTREAM -> signJadeFunding(walletId, funding)
            }
            HwFundingSignedTx(
                serializedTx = serializedTx,
                miningFeeSats = funding.miningFeeSats,
                feeRate = ceil(funding.feeRate.toDouble()).toULong(),
                totalSpent = funding.totalSpent,
            )
        }
    }

    private suspend fun signTrezorFunding(walletId: String, funding: HwFundingTransaction): String {
        // The session can change between connecting and signing, and signing the wrong seed
        // would produce signatures that do not match the inputs being spent.
        if (!trezorRepo.state.value.connectedWalletId().isIdentityOf(walletId)) {
            throw HwPassphraseRequiredError()
        }
        return trezorRepo.signTxFromPsbt(
            psbtBase64 = funding.psbt,
            network = Env.network.toTrezorCoinType(),
        ).getOrElse {
            if (it.isHwSessionFailure()) {
                transportDeviceIdOrNull(walletId)?.let { deviceId -> trezorRepo.disconnectStaleSession(deviceId) }
            }
            throw it
        }.serializedTx
    }

    private fun ConnectedJadeDevice.requireWallet(walletId: String) = apply {
        if (this.walletId != null && this.walletId != walletId) throw HwWalletMismatchError()
    }

    /** The root fingerprint a QR wallet's export carried; null for a wallet that connects. */
    private suspend fun qrMasterFingerprint(walletId: String): String? {
        if (!isQrWallet(walletId)) return null
        return requireNotNull(devicesForWallet(walletId).firstNotNullOfOrNull { it.masterFingerprint }) {
            "QR wallet '$walletId' has no master fingerprint"
        }
    }

    private suspend fun signJadeFunding(walletId: String, funding: HwFundingTransaction): String {
        if (isQrWallet(walletId)) {
            val signed = hwQrSigner.signPsbt(funding.psbt)
            // Rejects a PSBT for any other transaction, such as one signed for an earlier quote.
            return jadeRepo.finalizePsbt(originalPsbt = funding.psbt, signedPsbt = signed)
                .getOrElse { throw HwQrSignError(it) }
                .serializedTx
        }
        // A foreground reconnect or transport restore can replace the session between composing and
        // signing, and a different Jade would be asked to sign inputs it holds no keys for.
        if (!jadeRepo.state.value.connected.isSessionOf(walletId)) {
            throw HwWalletMismatchError()
        }
        return jadeRepo.signPsbt(funding.psbt).getOrElse {
            if (it.isHwSessionFailure()) disconnectStaleSession(walletId)
            throw it
        }.serializedTx
    }

    /**
     * Whether a Jade session may sign for [walletId]. No session passes, since core then reports it as
     * not connected and the caller reconnects. A session whose accounts could not be read reports no
     * identity, so its entry id has to belong to [walletId] instead.
     */
    private suspend fun ConnectedJadeDevice?.isSessionOf(walletId: String): Boolean = when {
        this == null -> true
        this.walletId != null -> this.walletId == walletId
        else -> devicesForWallet(walletId).any { it.id == id }
    }

    /** Broadcasts a signed funding payment without requiring the hardware device. */
    suspend fun broadcastFunding(
        signedTx: HwFundingSignedTx,
        paymentDeadlineAt: Instant? = null,
    ): Result<HwFundingBroadcastResult> = withContext(ioDispatcher) {
        runSuspendCatching {
            val txId = trezorRepo.broadcastRawTx(
                serializedTx = signedTx.serializedTx,
                paymentDeadlineAt = paymentDeadlineAt,
            ).getOrThrow()
            HwFundingBroadcastResult(
                txId = txId,
                miningFeeSats = signedTx.miningFeeSats,
                feeRate = signedTx.feeRate,
                totalSpent = signedTx.totalSpent,
            )
        }
    }

    suspend fun broadcastFundingAtBoundary(
        signedTx: HwFundingSignedTx,
        paymentDeadlineAt: Instant?,
        beforeNativeBroadcast: suspend () -> Unit,
    ): Result<HwFundingBroadcastResult> = withContext(ioDispatcher) {
        runSuspendCatching {
            val txId = trezorRepo.broadcastRawTxAtBoundary(
                signedTx.serializedTx,
                paymentDeadlineAt,
                beforeNativeBroadcast
            ).getOrThrow()
            HwFundingBroadcastResult(txId, signedTx.miningFeeSats, signedTx.feeRate, signedTx.totalSpent)
        }
    }

    /** Fresh backend observation of this exact transaction in the original hardware wallet. */
    suspend fun observeExactTransaction(
        walletId: String,
        txid: String,
        originalAddress: String? = null,
        originalAmountSats: ULong? = null,
    ): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            require(walletId != WalletScope.default && txid.matches(Regex("[0-9a-fA-F]{64}")))
            val account = getFundingAccount(walletId).getOrThrow()
            val detail = trezorRepo.getTransactionDetail(
                extendedKey = account.xpub,
                txid = txid,
                network = Env.network.toCoreNetwork(),
                scriptType = account.accountType,
            ).getOrThrow()
            if (!detail.txid.equals(txid, ignoreCase = true) || detail.sent == 0uL) {
                return@runSuspendCatching false
            }
            if (originalAddress != null || originalAmountSats != null) {
                val address = requireNotNull(originalAddress).also { require(it.isNotBlank()) }
                val amount = requireNotNull(originalAmountSats).also { require(it > 0uL) }
                val recipientOutputs = detail.outputs.filter { it.address == address }
                if (recipientOutputs.isEmpty()) return@runSuspendCatching false
                val recipientAmount = recipientOutputs.fold(0uL) { total, output ->
                    require(output.value <= ULong.MAX_VALUE - total) { "Observed recipient amount overflow" }
                    total + output.value
                }
                if (recipientAmount != amount) return@runSuspendCatching false
                val fee = requireNotNull(detail.fee)
                val rate = requireNotNull(detail.feeRate).also { require(it.isFinite() && it >= 0.0) }
                activityRepo.completeObservedHardwarePayment(walletId, txid, address, amount, fee, ceil(rate).toULong())
                    .getOrThrow()
            }
            true
        }
    }

    suspend fun disconnectStaleSession(walletId: String): Result<Unit> = withContext(NonCancellable) {
        withContext(ioDispatcher) {
            runSuspendCatching {
                if (isQrWallet(walletId)) return@runSuspendCatching
                val deviceId = transportDeviceIdOrNull(walletId) ?: return@runSuspendCatching
                when (vendorOf(walletId)) {
                    HwWalletVendor.TREZOR -> trezorRepo.disconnectStaleSession(deviceId).getOrThrow()
                    HwWalletVendor.BLOCKSTREAM -> jadeRepo.disconnectStaleSession(deviceId).getOrThrow()
                }
            }
        }
    }

    /**
     * Persists the Bitkit-side funds label for a paired wallet. Applied to every entry sharing the
     * same wallet identity so the same device paired over both transports renames consistently.
     */
    suspend fun setDeviceLabel(walletId: String, label: String): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val devices = hwWalletStore.loadKnownDevices()
            val target = requireNotNull(devices.find { it.resolvedWalletId() == walletId }) {
                "Unknown hardware wallet '$walletId'"
            }
            val customLabel = label.trim().take(DEVICE_LABEL_MAX_LENGTH).ifEmpty { null }
            // Renamed on the stored list in the same write, so a merge landing meanwhile keeps its names.
            hwWalletStore.saveRename(walletId, customLabel) { stored ->
                stored.map {
                    // A Jade added by QR code and over a link shares the wallet id, not the key set.
                    val sameWallet = it.resolvedWalletId() == walletId || it.vendorWalletKey == target.vendorWalletKey
                    if (sameWallet) it.copy(customLabel = customLabel) else it
                }
            }
        }
    }

    /**
     * Removes a paired hardware wallet: stops its watchers and forgets every device entry that
     * tracks the same wallet identity. The same physical device paired over both bluetooth and usb
     * is stored once per transport but shares an xpub-derived identity, so forgetting a single id
     * would leave the tile reappearing through the other transport. Other identities on the same
     * device — the standard wallet, or another passphrase wallet — are left paired.
     *
     * @param keepBackupData whether to carry the wallet's name, tags and contacts in the backup, so re-pairing
     * the device restores them. Off by default: only a user removing a wallet is asked, and internal
     * cleanup of a wallet the user never meant to watch must not leave its data behind.
     */
    suspend fun removeDevice(
        walletId: String,
        keepBackupData: Boolean = false,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            watcherMutex.withLock {
                val knownDevices = hwWalletStore.loadKnownDevices()
                val targets = knownDevices.filter { it.resolvedWalletId() == walletId }
                // Without an entry there is nothing to forget, and the check below would pass on an
                // empty set: report the failure instead of telling the user the wallet was removed.
                require(targets.isNotEmpty()) { "Unknown hardware wallet '$walletId'" }
                // Read before the deletion below, which takes the tags with the activities they are on.
                val keptName = targets.firstNotNullOfOrNull { it.customLabel?.takeIf(String::isNotBlank) }
                    .takeIf { keepBackupData }
                // Nothing has been deleted yet, so failing here costs nothing and keeps the choice with
                // the user: retry, or remove the wallet without keeping its data.
                // A Jade paired before its id came from its native segwit account alone is kept under that
                // id instead, the one a QR export can reach: it holds no other account to rebuild this id.
                val keptWalletId = targets.firstNotNullOfOrNull {
                    runCatching { jadeFundingWalletId(it.xpubs, it.vendor) }.getOrNull()
                } ?: walletId
                var keptTagMetadata: List<PreActivityMetadata>
                var keptContacts: Map<String, String>
                do {
                    // A tag move a wired connect queued for this wallet lands first, so its tags follow the
                    // keep-or-drop choice: read into the kept rows, or taken by the delete. Run after the delete
                    // instead, it would be wiped with the wallet or write dropped tags back. A move queued while
                    // the rows are read reads them again.
                    jadeRepo.awaitTagMoves(walletId)
                    val queuedMoves = jadeRepo.queuedTagMoves(walletId)
                    keptTagMetadata = when {
                        keepBackupData -> activityRepo.getTagMetadataForWallet(walletId)
                            .getOrElse { throw HwBackupDataUnreadableError(it) }
                            .map { it.copy(walletId = keptWalletId) }
                        else -> emptyList()
                    }
                    keptContacts = when {
                        keepBackupData -> activityRepo.getHardwareContacts()
                            .getOrElse { throw HwBackupDataUnreadableError(it) }
                            .ofWallet(walletId, newWalletId = keptWalletId)
                        else -> emptyMap()
                    }
                } while (jadeRepo.queuedTagMoves(walletId) != queuedMoves)
                activeWatchers.toList()
                    .filter { it.toWalletId() == walletId }
                    .forEach {
                        if (!stopActiveWatcherLocked(it)) {
                            throw AppError("Failed to stop hardware wallet watcher '$it'")
                        }
                    }
                // A Jade added by QR code leaves a name and tags an older version kept under its all-accounts id
                // there: that id is reached only by a wired connect. Keeping nothing drops them too, or they would
                // stay in backups and come back on the next wired pairing. The same goes for its native segwit id when
                // it was paired under another. Deleted before the wallet's own data, so a failure stops the removal
                // with the wallet and its pairing untouched, ready to retry.
                val olderJadeIds = if (keepBackupData) {
                    emptyList()
                } else {
                    olderJadeWalletIds(targets, walletId, knownDevices)
                }
                olderJadeIds.forEach {
                    activityRepo.replaceHardwareContacts(it, emptyMap()).getOrThrow()
                    activityRepo.deleteForWallet(it).getOrThrow()
                }
                // Written before the payments go, so an app that ends in between loses none.
                activityRepo.replaceHardwareContacts(walletId, keptContacts).getOrThrow()
                activityRepo.deleteForWallet(walletId).getOrThrow()
                // The wallet's activities are gone: a restarted watcher's same snapshot is stored again.
                lastPersistedHwSnapshots -= walletId
                // Written back only now: the deletion above drops the wallet's stored tag metadata
                // along with its activities. Core re-attaches these once the watcher recreates them,
                // so re-pairing the device brings the tags back.
                if (keptTagMetadata.isNotEmpty()) {
                    // Nothing to roll back to at this point, and the wallet is already half removed,
                    // so a failure here loses the tags rather than failing the removal.
                    preActivityMetadataRepo.upsertPreActivityMetadata(keptTagMetadata)
                }
                trackedWalletIds -= walletId
                // The name is stored in the same write that forgets the entries carrying it, so the
                // store never publishes a device list still holding this wallet. A separate write would,
                // and a reconcile reading it restarts the watcher of the wallet being removed.
                val results = targets.map { device ->
                    val pendingName = PendingNameUpdate(keptWalletId, keptName)
                    device to when (device.vendor) {
                        HwWalletVendor.TREZOR -> trezorRepo.forgetDevice(
                            device.id,
                            walletKey = device.walletKey,
                            pendingName = pendingName,
                        )
                        // A Jade added by QR code could not name every older id: its next wired connect drops what
                        // is left. Marked in this same write, so losing the mark fails the removal.
                        HwWalletVendor.BLOCKSTREAM -> jadeRepo.forgetDevice(
                            device.id,
                            walletKey = device.walletKey,
                            pendingName = pendingName,
                            droppedJadeWalletId = keptWalletId.takeUnless { keepBackupData },
                            // Names kept under its older ids go in the same write, so a failed one leaves the removal
                            // to retry: a name still pending there would come back on a wired re-add, or stay in
                            // backups, after the user chose what to keep.
                            droppedNameIds = olderJadeIds.toSet() +
                                setOfNotNull(walletId.takeIf { it != keptWalletId }),
                        )
                    }
                }
                // A Jade's forget fails only on its store write, which drops every entry under its wallet key with
                // the same name and mark: a Jade paired over both USB and Bluetooth is removed once one of them lands.
                val removedJadeKeys = results
                    .filter { (device, result) -> device.vendor == HwWalletVendor.BLOCKSTREAM && result.isSuccess }
                    .map { (device, _) -> device.walletKey }
                    .toSet()
                val failures = results.mapNotNull { (device, result) ->
                    result.exceptionOrNull()?.takeUnless {
                        device.vendor == HwWalletVendor.BLOCKSTREAM && device.walletKey in removedJadeKeys
                    }
                }
                val remaining = hwWalletStore.loadKnownDevices()
                failures.firstOrNull()?.let { throw it }
                check(remaining.none { it.resolvedWalletId() == walletId }) {
                    "Hardware wallet '$walletId' still present after removal"
                }
            }
        }.onSuccess {
            hwRetainedSendRepo.abandon(walletId)
                .onFailure { Logger.warn("Failed to release retained send of '$walletId'", it, context = TAG) }
        }.onFailure {
            watcherSyncRequests.tryEmit(Unit)
        }
    }

    /**
     * The other ids of the Jade wallet [walletId] that no paired wallet holds: the all-accounts ones, where an older
     * version kept its data, and the native segwit one, for a wallet paired before that was its id.
     */
    private fun olderJadeWalletIds(
        targets: List<KnownDevice>,
        walletId: String,
        knownDevices: List<KnownDevice>,
    ): List<String> {
        val held = knownDevices.mapNotNull { it.resolvedWalletId() }.toSet()
        return targets
            .filter { it.vendor == HwWalletVendor.BLOCKSTREAM }
            .flatMap { jadeRepo.olderWalletIds(it.xpubs, walletId) }
            .filterNot { it in held }
            .distinct()
    }

    val wallets: StateFlow<ImmutableList<HwWallet>> = combine(
        hwWalletStore.data,
        deviceState,
        _watcherData,
    ) { data, hwState, watcherData ->
        // The same physical device paired over both bluetooth and usb is stored as two
        // entries with different transport-level ids; its xpubs are the cross-transport
        // identity, so group by them to show one wallet and count its balance once. A
        // passphrase wallet derives different xpubs, so it groups into its own wallet. A QR export
        // holds one account where a connect reads all four, so entries group by the wallet id they
        // were saved under first.
        data.knownDevices
            .filter { it.xpubs.isNotEmpty() }
            .groupBy { it.resolvedWalletId() ?: it.vendorWalletKey }
            .mapNotNull { (_, devices) ->
                val walletId = devices.firstNotNullOfOrNull { it.resolvedWalletId() } ?: return@mapNotNull null
                val connectedDevice = devices.find { it.id == hwState.connectedDeviceId() }
                // A QR entry has no link to show, so a wallet also paired over Bluetooth or USB shows that one.
                val device = connectedDevice
                    ?: devices.filterNot { it.transportType == TransportType.QR }.maxByOrNull { it.lastConnectedAt }
                    ?: devices.maxBy { it.lastConnectedAt }
                val ids = devices.map { it.id }.toSet()
                val walletWatchers = watcherData.values.filter { it.walletId == walletId }
                val fundingBalanceSats = walletWatchers
                    .filter { it.addressType == HwFundingAddressType.DEFAULT }
                    .fold(0uL) { acc, watcher -> acc + watcher.balanceSats }
                HwWallet(
                    id = walletId,
                    name = device.displayName,
                    model = device.model,
                    transportType = device.transportType,
                    // A device holding several passphrase wallets only has a session for one of
                    // them, and only that identity can sign; mark the others disconnected. Sessions
                    // opened before an identity was resolved report no wallet and stay inclusive.
                    isConnected = connectedDevice != null &&
                        hwState.connectedWalletId().let { it == null || it == walletId },
                    balanceSats = walletWatchers.fold(0uL) { acc, watcher -> acc + watcher.balanceSats },
                    activities = walletWatchers
                        .toMergedActivities()
                        .toImmutableList(),
                    fundingBalanceSats = fundingBalanceSats,
                    deviceIds = ids.toImmutableSet(),
                    passphraseProtected = devices.any { it.passphraseProtected },
                    vendor = device.vendor,
                    isBalanceLoaded = walletWatchers.isNotEmpty(),
                )
            }
            .toImmutableList()
    }.stateIn(scope, SharingStarted.Eagerly, persistentListOf())

    val walletsLoaded: StateFlow<Boolean> = hwWalletStore.data
        .map { true }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val totalSats: StateFlow<ULong> = wallets
        .map { wallets -> wallets.fold(0uL) { acc, wallet -> acc + wallet.balanceSats } }
        .stateIn(scope, SharingStarted.Eagerly, 0uL)

    val activities: StateFlow<ImmutableList<Activity>> = combine(
        hwWalletStore.data,
        _watcherData,
    ) { data, watcherData ->
        val knownWalletIds = data.knownDevices
            .filter { it.xpubs.isNotEmpty() }
            .mapNotNull { it.resolvedWalletId() }
            .toSet()
        watcherData.values
            .filter { it.walletId in knownWalletIds }
            .toMergedActivities()
            .toImmutableList()
    }
        .stateIn(scope, SharingStarted.Eagerly, persistentListOf())

    init {
        observeWatcherEvents()
        observePaymentContacts()
        syncWatchers()
    }

    private suspend fun markObservedRetainedSend(walletId: String, txIds: List<String>) {
        if (txIds.isEmpty()) return
        hwRetainedSendRepo.markObserved(walletId, txIds)
            .onFailure { Logger.warn("Failed to mark observed send of '$walletId'", it, context = TAG) }
    }

    private fun observeWatcherEvents() {
        scope.launch {
            trezorRepo.sourcedWatcherEvents.collect { sourced ->
                val watcherId = sourced.watcherId
                val event = sourced.event
                if (event !is WatcherEvent.TransactionsChanged) return@collect
                val outcome = watcherMutex.withLock {
                    // Checked under the lock that replaces watchers: an event the old one sent may be read before a
                    // key change restarts its watcher under the same id, and handled only after.
                    if (!trezorRepo.isCurrent(sourced)) return@withLock null
                    val walletId = activeWatcherWalletIds[watcherId] ?: return@withLock null
                    val activities = event.activities
                        .filter { it.walletId() == walletId }
                        .toImmutableList()
                    val observedTxIds = activities.mapNotNull { activity ->
                        (activity as? Activity.Onchain)?.v1?.takeIf { it.doesExist }?.txId
                    }
                    val transactionDetails = event.transactionDetails
                        .filter { it.walletId == walletId }
                        .toImmutableList()
                    val addressType = watcherId.toFundingAddressType()
                        ?: return@withLock HwWatcherEventOutcome(walletId, observedTxIds)
                    val watcher = HwWatcherData(
                        walletId = walletId,
                        addressType = addressType,
                        balanceSats = event.balance.total,
                        activities = activities,
                        receiveAddress = event.toReceiveAddress(addressType),
                    )
                    _watcherData.update { it + (watcherId to watcher) }
                    val previousIds = persistedActivityIds.getOrPut(watcherId) {
                        activities.map { it.scopedId() }.toSet()
                    }
                    val snapshot = HwSnapshot(
                        activities = activities,
                        transactionDetails = transactionDetails,
                    )
                    val snapshotCacheKey = snapshot.toCacheKey()
                    lastPersistedHwSnapshots[walletId]
                        ?.takeIf { it.source == snapshotCacheKey && !it.hasRetainedPendingSend() }
                        ?.let {
                            _watcherData.update { data ->
                                data + (watcherId to watcher.copy(activities = it.activities))
                            }
                            return@withLock HwWatcherEventOutcome(walletId, observedTxIds)
                        }

                    val persistedActivities = activityRepo.persistHwSnapshot(
                        walletId = walletId,
                        activities = activities,
                        transactionDetails = transactionDetails,
                    ).getOrElse { return@withLock HwWatcherEventOutcome(walletId, observedTxIds) }
                    val immutablePersistedActivities = persistedActivities.toImmutableList()
                    lastPersistedHwSnapshots[walletId] = PersistedHwSnapshot(
                        source = snapshotCacheKey,
                        activities = immutablePersistedActivities,
                    )
                    val persistedWatcher = watcher.copy(activities = immutablePersistedActivities)
                    val updatedWatcherData = _watcherData.value + (watcherId to persistedWatcher)
                    _watcherData.update { updatedWatcherData }
                    persistedActivityIds[watcherId] = persistedActivities.map { it.scopedId() }.toSet()
                    HwWatcherEventOutcome(
                        walletId = walletId,
                        observedTxIds = observedTxIds,
                        receivedTxs = buildReceivedTxs(previousIds, persistedActivities, updatedWatcherData),
                    )
                } ?: return@collect
                markObservedRetainedSend(outcome.walletId, outcome.observedTxIds)
                outcome.receivedTxs.forEach { _receivedTxs.emit(it) }
            }
        }
    }

    /** Shows a contact set, removed or taken over on a payment at once: its watcher tells nothing of it. */
    private fun observePaymentContacts() {
        scope.launch {
            activityRepo.activityTagsChanged.drop(1).collect {
                watcherMutex.withLock {
                    if (_watcherData.value.isEmpty()) return@withLock
                    val contacts = activityRepo.getHardwareContacts().getOrElse { return@withLock }
                    _watcherData.update { data ->
                        data.mapValues { (_, watcher) ->
                            watcher.copy(activities = watcher.activities.withContacts(contacts))
                        }
                    }
                    lastPersistedHwSnapshots.replaceAll { _, snapshot ->
                        snapshot.copy(activities = snapshot.activities.withContacts(contacts))
                    }
                }
            }
        }
    }

    /**
     * The first event after a watcher starts delivers the full transaction history;
     * treat it as the baseline so only transactions arriving while watching are emitted.
     */
    private fun buildReceivedTxs(
        previousActivityIds: Set<String>,
        activities: List<Activity>,
        watcherData: Map<String, HwWatcherData>,
    ): List<HwWalletReceivedTx> {
        val mergedActivities = watcherData.values.toList().toMergedActivities()
        return activities.filterIsInstance<Activity.Onchain>()
            .filter { it.v1.txType == PaymentType.RECEIVED }
            .mapNotNull { onchain ->
                val scopedId = onchain.scopedId()
                if (scopedId in previousActivityIds || !emittedReceivedTxIds.add(scopedId)) return@mapNotNull null
                val sats = mergedActivities.findOnchain(onchain.v1.txId, onchain.v1.walletId)?.v1?.value
                    ?: onchain.v1.value
                HwWalletReceivedTx(
                    txid = onchain.v1.txId,
                    sats = sats,
                    walletId = onchain.v1.walletId,
                )
            }
    }

    private fun syncWatchers() {
        scope.launch {
            val desiredWatchers = combine(
                hwWalletStore.data,
                settingsStore.data
                    .map { WatcherSettings(it.addressTypesToMonitor.toSet(), it.electrumServer) }
                    .distinctUntilChanged(),
            ) { data, settings ->
                data.knownDevices to settings
            }

            combine(
                desiredWatchers,
                watcherSyncRequests.onStart { emit(Unit) },
            ) { desired, _ ->
                desired
            }.collect { (knownDevices, watcherSettings) ->
                reconcileWatchers(knownDevices, watcherSettings)
            }
        }
    }

    private suspend fun reconcileWatchers(
        knownDevices: List<KnownDevice>,
        watcherSettings: WatcherSettings,
    ) {
        watcherMutex.withLock {
            // Read under the lock: a removal deletes a wallet's activities while holding it, and this
            // set decides what to delete. Reading it first would let a removal complete in between and
            // then be undone here, taking the tag metadata it deliberately kept with it.
            val persistedWalletIds = activityRepo.getWalletIds().getOrDefault(emptySet())
                .filterNot { it == WalletScope.default }
                .toSet()
            val specs = knownDevices.toWatcherSpecs(watcherSettings.electrumUrl)
            val desiredIds = specs.map { it.watcherId }.toSet()
            val knownWalletIds = knownDevices.mapNotNull { it.resolvedWalletId() }.toSet()
            trackedWalletIds += persistedWalletIds
            // Only wallets that still have activities to clear. Core drops a wallet's tag metadata
            // along with its activities whether or not any matched, so cleaning up a wallet that has
            // none is not a no-op: it takes the metadata a removal deliberately kept.
            val removedWalletIds = (trackedWalletIds - knownWalletIds).intersect(persistedWalletIds)
            trackedWalletIds += knownWalletIds

            specs.forEach { spec ->
                val isActive = spec.watcherId in activeWatchers
                if (
                    isActive &&
                    activeWatcherElectrumUrls[spec.watcherId] == spec.electrumUrl &&
                    activeWatcherWalletIds[spec.watcherId] == spec.walletId &&
                    activeWatcherXpubs[spec.watcherId] == spec.xpub
                ) {
                    return@forEach
                }
                if (isActive && !stopActiveWatcherLocked(spec.watcherId)) return@forEach

                trezorRepo.startWatcher(
                    watcherId = spec.watcherId,
                    extendedKey = spec.xpub,
                    network = Env.network.toCoreNetwork(),
                    accountType = spec.addressType.toAddressType()?.toAccountType(),
                    electrumUrl = spec.electrumUrl,
                    walletId = spec.walletId,
                ).onSuccess {
                    activeWatchers += spec.watcherId
                    activeWatcherElectrumUrls[spec.watcherId] = spec.electrumUrl
                    activeWatcherWalletIds[spec.watcherId] = spec.walletId
                    activeWatcherXpubs[spec.watcherId] = spec.xpub
                    retryingWatcherStarts -= spec.watcherId
                }.onFailure {
                    Logger.warn("Retrying watcher '${spec.watcherId}' after start failure", it, context = TAG)
                    scheduleWatcherStartRetry(spec.watcherId)
                }
            }

            // A failed stop stays active so the next sync retries it; dropping it here
            // would leave the orphaned watcher feeding _watcherData as a ghost balance.
            (activeWatchers - desiredIds).forEach { stopActiveWatcherLocked(it) }

            removedWalletIds
                .filterNot { it in activeWatcherWalletIds.values }
                .forEach { walletId ->
                    activityRepo.deleteForWallet(walletId).onSuccess {
                        trackedWalletIds -= walletId
                        lastPersistedHwSnapshots -= walletId
                    }
                }
        }
    }

    // A wallet's watcher takes its key from the first entry holding that address type. Entries the device itself
    // reported come first, so a key read from a QR code never stands in for the one it gave.
    private fun List<KnownDevice>.toWatcherSpecs(electrumUrl: String): List<WatcherSpec> = sortedBy {
        it.transportType == TransportType.QR
    }.flatMap { device ->
        val walletId = device.resolvedWalletId() ?: return@flatMap emptyList()
        device.xpubs
            .filterKeys { it in SUPPORTED_WATCHER_ADDRESS_TYPES }
            .map { (addressType, xpub) ->
                WatcherSpec(
                    addressType = addressType,
                    xpub = xpub,
                    electrumUrl = electrumUrl,
                    walletId = walletId,
                )
            }
    }.distinctBy { it.watcherId }

    private suspend fun stopActiveWatcherLocked(watcherId: String): Boolean =
        trezorRepo.stopWatcher(watcherId).onSuccess {
            activeWatchers -= watcherId
            activeWatcherElectrumUrls -= watcherId
            activeWatcherWalletIds -= watcherId
            activeWatcherXpubs -= watcherId
            persistedActivityIds -= watcherId
            _watcherData.update { it - watcherId }
        }.isSuccess

    private fun scheduleWatcherStartRetry(watcherId: String) {
        if (!retryingWatcherStarts.add(watcherId)) return

        scope.launch {
            delay(WATCHER_START_RETRY_DELAY)
            watcherMutex.withLock {
                retryingWatcherStarts -= watcherId
            }
            watcherSyncRequests.emit(Unit)
        }
    }

    private fun KnownDevice.resolvedWalletId(): String? = walletId.takeIf { it.isNotBlank() } ?: when (vendor) {
        HwWalletVendor.TREZOR -> trezorRepo.deriveWalletId(xpubs)
        HwWalletVendor.BLOCKSTREAM -> jadeRepo.deriveWalletId(xpubs)
    }

    private fun List<HwWatcherData>.toMergedActivities(): List<Activity> =
        flatMap { it.activities }
            .groupBy { it.scopedId() }
            .values
            .map { it.mergedActivity() }
            .sortedByDescending { it.timestamp() }

    private fun List<Activity>.mergedActivity(): Activity {
        if (size == 1) return first()

        val onchainActivities = filterIsInstance<Activity.Onchain>()
        if (onchainActivities.size != size) return first()

        val base = onchainActivities.minBy { it.v1.timestamp }
        val received = onchainActivities.filter { it.v1.txType == PaymentType.RECEIVED }
            .fold(0uL) { acc, activity -> acc.safe() + activity.v1.value.safe() }
        val sent = onchainActivities.filter { it.v1.txType == PaymentType.SENT }
            .fold(0uL) { acc, activity -> acc.safe() + activity.v1.value.safe() }
        val fee = onchainActivities.maxOf { it.v1.fee }
        val feeRate = onchainActivities.maxOf { it.v1.feeRate }
        val txType = when {
            received > sent -> PaymentType.RECEIVED
            sent > received -> PaymentType.SENT
            else -> base.v1.txType
        }
        val value = when (txType) {
            PaymentType.RECEIVED -> received.safe() - sent.safe()
            PaymentType.SENT -> sent.safe() - received.safe()
        }

        return Activity.Onchain(
            base.v1.copy(
                txType = txType,
                value = value,
                fee = fee,
                feeRate = feeRate,
                address = onchainActivities.firstOrNull { it.v1.address.isNotBlank() }?.v1?.address.orEmpty(),
                confirmed = onchainActivities.any { it.v1.confirmed },
                isBoosted = onchainActivities.any { it.v1.isBoosted },
                boostTxIds = onchainActivities.flatMap { it.v1.boostTxIds }.distinct(),
                isTransfer = onchainActivities.any { it.v1.isTransfer },
                doesExist = onchainActivities.any { it.v1.doesExist },
                confirmTimestamp = onchainActivities.mapNotNull { it.v1.confirmTimestamp }.maxOrNull(),
                channelId = onchainActivities.firstNotNullOfOrNull { it.v1.channelId },
                transferTxId = onchainActivities.firstNotNullOfOrNull { it.v1.transferTxId },
                contact = onchainActivities.firstNotNullOfOrNull { it.v1.contact },
                createdAt = onchainActivities.mapNotNull { it.v1.createdAt }.minOrNull(),
                updatedAt = onchainActivities.mapNotNull { it.v1.updatedAt }.maxOrNull(),
                seenAt = onchainActivities.mapNotNull { it.v1.seenAt }.minOrNull(),
            )
        )
    }

    private fun List<Activity>.findOnchain(txid: String, walletId: String) = filterIsInstance<Activity.Onchain>()
        .firstOrNull { it.v1.txId == txid && it.v1.walletId == walletId }

    private data class WatcherSpec(
        val addressType: String,
        val xpub: String,
        val electrumUrl: String,
        val walletId: String,
    ) {
        // Keyed by wallet, not by device: a device holding several passphrase wallets would
        // otherwise collide on one watcher id per address type.
        val watcherId: String get() = "$walletId$WATCHER_ID_SEPARATOR$addressType"
    }

    private fun String.toWalletId(): String = substringBefore(WATCHER_ID_SEPARATOR)

    private fun String.toAddressTypeKey(): String = substringAfter(WATCHER_ID_SEPARATOR)

    private fun String.toFundingAddressType(): HwFundingAddressType? =
        HwFundingAddressType.entries.firstOrNull { it.settingsKey == toAddressTypeKey() }
}

private data class WatcherSettings(
    val monitoredTypes: Set<String>,
    val electrumUrl: String,
)

/**
 * Resolves the name shown for a hardware wallet: the Bitkit-side custom label if the user set one,
 * otherwise the device's own label; without one (or with the factory default that just mirrors the
 * model) it falls back to the vendor-prefixed model (e.g. "Safe 7" reads as "Trezor Safe 7"). Jade
 * models already carry their name ("Jade", "Jade Plus") and a Jade has no label of its own.
 */
fun resolveHwWalletName(
    label: String?,
    model: String?,
    customLabel: String? = null,
    vendor: HwWalletVendor = HwWalletVendor.TREZOR,
): String {
    customLabel?.takeIf { it.isNotBlank() }?.let { return it }
    if (vendor == HwWalletVendor.BLOCKSTREAM) return model?.takeIf { it.isNotBlank() } ?: "Jade"
    label?.takeIf { it != model }?.let { return it }
    val resolvedModel = model ?: return "Trezor"
    return if (resolvedModel.startsWith("Trezor")) resolvedModel else "Trezor $resolvedModel"
}

private val KnownDevice.displayName: String
    get() = resolveHwWalletName(label = label, model = model, customLabel = customLabel, vendor = vendor)

private fun TrezorFeatures.toHwConnectedDevice(deviceId: String) = HwConnectedDevice(
    vendor = HwWalletVendor.TREZOR,
    id = deviceId,
    label = label,
    model = model,
    walletId = null,
    passphraseProtection = passphraseProtection == true,
    isLocked = pinProtection == true && unlocked == false,
)

/** The device has passphrase protection turned off, so it cannot open a hidden wallet at all. */
class HwPassphraseDisabledError : AppError("Passphrase protection is off on this device")

/** The entered passphrase resolves to a wallet Bitkit already watches. */
class HwPassphraseAlreadyAddedError : AppError("Passphrase wallet already added")

/** The device session belongs to another identity, and only its passphrase can reopen this one. */
class HwPassphraseRequiredError : AppError("Passphrase needed to reopen this wallet")

/** The entered passphrase opened a different wallet than the one being signed from. */
class HwPassphraseMismatchError : AppError("Passphrase opened a different wallet")

/** The wallet's coins don't cover the payment together with its fee at the asked rate. */
class HwInsufficientFundsError(message: String) : AppError(message)

class HwReceiveAddressMismatchError(message: String) : AppError(message)

/** The connected device holds another wallet than the one being signed from. */
class HwWalletMismatchError : AppError("A different hardware wallet is connected")

/** The QR code scanned back from the device does not hold this transaction, signed. */
class HwQrSignError(cause: Throwable) : AppError("The scanned QR code is not the signed transaction", cause)

/**
 * A removal asked to keep the wallet's backup data, but its tags could not be read. Raised before
 * anything is deleted, so the wallet is untouched and the removal can be retried or repeated without
 * keeping the data.
 */
class HwBackupDataUnreadableError(cause: Throwable) : AppError("Could not read the backup data", cause)

private data class HwWatcherData(
    val walletId: String,
    val addressType: HwFundingAddressType,
    val balanceSats: ULong,
    val activities: ImmutableList<Activity>,
    val receiveAddress: HwReceiveAddress,
)

private fun Map<String, HwWatcherData>.receiveAddress(
    walletId: String,
    addressType: HwFundingAddressType,
): HwReceiveAddress? = values.firstOrNull {
    it.walletId == walletId && it.addressType == addressType
}?.receiveAddress

private fun WatcherEvent.TransactionsChanged.toReceiveAddress(
    addressType: HwFundingAddressType,
) = HwReceiveAddress(
    address = nextUnusedExternalAddress.address,
    path = nextUnusedExternalAddress.path,
    addressType = addressType,
)

private data class HwWatcherEventOutcome(
    val walletId: String,
    val observedTxIds: List<String>,
    val receivedTxs: List<HwWalletReceivedTx> = emptyList(),
)

private data class HwSnapshot(
    val activities: ImmutableList<Activity>,
    val transactionDetails: ImmutableList<TransactionDetails>,
)

private fun HwSnapshot.toCacheKey() = copy(
    activities = activities.map {
        when (it) {
            is Activity.Onchain if !it.v1.confirmed -> Activity.Onchain(it.v1.copy(timestamp = 0uL))
            else -> it
        }
    }.toImmutableList(),
)

private data class PersistedHwSnapshot(
    val source: HwSnapshot,
    val activities: ImmutableList<Activity>,
)

private fun List<Activity>.withContacts(contacts: Map<String, String>): ImmutableList<Activity> = map {
    if (it is Activity.Onchain) Activity.Onchain(it.v1.copy(contact = contacts[it.scopedId()])) else it
}.toImmutableList()

private fun PersistedHwSnapshot.hasRetainedPendingSend(): Boolean {
    val sourceIds = source.activities.map { it.scopedId() }.toSet()
    return activities.any {
        val activity = (it as? Activity.Onchain)?.v1 ?: return@any false
        it.scopedId() !in sourceIds &&
            activity.txType == PaymentType.SENT &&
            !activity.confirmed &&
            !activity.isTransfer &&
            activity.doesExist
    }
}
