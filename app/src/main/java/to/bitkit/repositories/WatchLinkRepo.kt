package to.bitkit.repositories

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.synonym.bitkitcore.mnemonicToSeed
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import to.bitkit.wearlink.AttestationVerifier
import to.bitkit.wearlink.LinkCrypto
import to.bitkit.wearlink.LinkKeyStore
import to.bitkit.wearlink.LinkNode
import to.bitkit.wearlink.LinkPacket
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.LinkTransport
import to.bitkit.wearlink.PairingState
import to.bitkit.wearlink.PairingThrottle
import to.bitkit.wearlink.PhoneLink
import to.bitkit.wearlink.PhonePairing
import to.bitkit.wearlink.PhonePairingEnv
import to.bitkit.wearlink.SeedPayload
import to.bitkit.wearlink.SettingsDoc
import to.bitkit.wearlink.WalletLink
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * The phone's link to a Wear OS watch running Bitkit: the pairing ceremony's phone side, the settings it pushes to
 * the paired watch, and removing the watch. The protocol itself is in `:wearlink`; this class gives it the phone's
 * wallet, Keystore and stores. `docs/wear.md`, Pairing, describes the whole.
 *
 * A watch that already holds this wallet pairs by proving it. A watch without a wallet is sent the recovery phrase,
 * and only after every one of these: its key's attestation was verified (a debug build alone may skip that, for the
 * emulators), both users confirmed the same code, and the phone's user passed the phone's own check. The phrase is
 * read from the keychain at that point and not before.
 *
 * The phone's settings are published to the paired watch when the pairing is made and whenever one of them changes.
 * This is the one place that feeds the watch: a later source of the same state, such as a backup both devices can
 * read, would publish the same documents without the watch's readers changing.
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
    private val clock: Clock,
    private val appId: String,
    private val signingDigests: () -> Set<String>,
    private val isUnverifiedTransferAllowed: Boolean,
    private val toSeed: (String, String?) -> ByteArray,
) {
    companion object {
        private const val TAG = "WatchLinkRepo"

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
        clock: Clock,
    ) : this(
        ioDispatcher = ioDispatcher,
        transport = transport,
        keys = keys,
        store = store,
        keychain = keychain,
        settingsStore = settingsStore,
        clock = clock,
        appId = context.packageName,
        signingDigests = { signingDigests(context) },
        isUnverifiedTransferAllowed = Env.isDebug,
        toSeed = ::mnemonicToSeed,
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val link = PhoneLink(
        transport = transport,
        keys = keys,
        store = store,
        onSettingsMissed = { scope.launch { publishSettings(settingsStore.data.first().toWatchSettings()) } },
        nowMs = { clock.nowMs() },
    )

    /** The paired watch, or null. */
    val record: Flow<LinkRecord?> = store.record

    private val _pairing = MutableStateFlow<WatchPairingStatus>(WatchPairingStatus.Idle)
    val pairing: StateFlow<WatchPairingStatus> = _pairing.asStateFlow()

    @Volatile
    private var session: PhonePairing? = null

    init {
        transport.attach(::onPacket)
        scope.launch { publishSettingsOnChange() }
    }

    /** The watches connected to this phone, with whether each has Bitkit and is reached directly. */
    suspend fun watches(): Result<List<LinkNode>> = withContext(ioDispatcher) {
        runSuspendCatching { transport.nodes() }
            .onFailure { Logger.warn("Failed to list the connected watches", it, context = TAG) }
    }

    /**
     * Starts a pairing with the connected watch that has Bitkit and is reached directly, never through the cloud.
     * One pairing runs at a time; its progress and its end show in [pairing].
     */
    fun startPairing() {
        if (session != null || _pairing.value is WatchPairingStatus.Running) return
        _pairing.update { WatchPairingStatus.Running(PairingState.Connecting) }
        scope.launch {
            val result = runSuspendCatching {
                val node = transport.nodes().firstOrNull { it.hasApp && it.isNearby } ?: throw WatchLinkError.NoWatch()
                val pairing = PhonePairing(transport, link.pairingPackets, node, PairingEnv())
                session = pairing
                val progress = launch {
                    pairing.state.collect { state -> _pairing.update { WatchPairingStatus.Running(state) } }
                }
                val paired = pairing.run()
                progress.cancel()
                link.onPaired(paired)
            }
            session = null
            result.onFailure { Logger.warn("Failed to pair with the watch", it, context = TAG) }
            _pairing.update {
                result.fold(onSuccess = { WatchPairingStatus.Paired }, onFailure = { WatchPairingStatus.Failed(it) })
            }
        }
    }

    /**
     * The user says the code matches the watch's. [isAuthenticated] is whether the user just passed the phone's own
     * PIN or biometric check; without it no wallet is sent.
     */
    fun confirmPairing(isAuthenticated: Boolean) {
        session?.confirm(isAuthenticated)
    }

    /** Ends the pairing that runs, as when its screen goes away, and forgets the last one's end. */
    fun cancelPairing() {
        session?.cancel() ?: _pairing.update { WatchPairingStatus.Idle }
    }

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

    private fun SettingsData.toWatchSettings() = SettingsDoc(
        primaryDisplay = primaryDisplay.name,
        displayUnit = displayUnit.name,
        selectedCurrency = selectedCurrency,
        isQuickPayEnabled = isQuickPayEnabled,
        quickPayAmount = quickPayAmount,
        quickPayDailyLimitMultiplier = quickPayDailyLimitMultiplier,
    )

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

/** Where the phone's side of a pairing stands. */
sealed interface WatchPairingStatus {
    data object Idle : WatchPairingStatus

    data class Running(val state: PairingState) : WatchPairingStatus

    data object Paired : WatchPairingStatus

    data class Failed(val error: Throwable) : WatchPairingStatus
}

sealed class WatchLinkError(message: String) : AppError(message) {
    /** No connected watch has Bitkit and is reached directly. */
    class NoWatch : WatchLinkError("No watch with Bitkit is connected nearby")

    class NoWallet : WatchLinkError("The phone holds no wallet")
}
