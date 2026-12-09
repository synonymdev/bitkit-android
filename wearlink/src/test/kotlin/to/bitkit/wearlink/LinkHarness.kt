package to.bitkit.wearlink

import kotlinx.coroutines.CoroutineScope
import to.bitkit.wearlink.testing.FakeLinkNetwork
import to.bitkit.wearlink.testing.InMemoryLinkKeyStore
import to.bitkit.wearlink.testing.InMemoryRecordStore
import to.bitkit.wearlink.testing.InMemoryThrottleStore
import to.bitkit.wearlink.testing.SoftwareAgreementKey
import java.security.KeyPair

/** A phone and a watch app's link, wired to each other over [FakeLinkNetwork], with every seam a test may bend. */
class LinkHarness(scope: CoroutineScope) {
    companion object {
        const val NETWORK = "regtest"
        const val MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val PHONE_SEED = ByteArray(64) { 1 }
        val OTHER_SEED = ByteArray(64) { 2 }
    }

    val network = FakeLinkNetwork(scope)
    var now = TestAttestation.NOW_MS
    val attestation = TestAttestation()

    val phoneKeys = InMemoryLinkKeyStore()
    val watchKeys = InMemoryLinkKeyStore()
    val phoneStore = InMemoryRecordStore()
    val watchStore = InMemoryRecordStore()
    val throttleStore = InMemoryThrottleStore()

    /** The BIP39 seed of the wallet the watch holds, or null for a watch without one. */
    var watchSeed: ByteArray? = PHONE_SEED

    /** How the watch's key is attested; by default as a genuine hardware key of this app. */
    var attest: (KeyPair, ByteArray) -> List<ByteArray> =
        { pair, challenge -> attestation.chain(pair.public, challenge) }
    var isUnverifiedTransferAllowed = false

    /** Whether the phone app has a PIN. */
    var isPinSet = true

    /** What reading Google's status list gives; by default a list that names no certificate. */
    var attestationStatus: suspend () -> AttestationStatusList? = { statusList("""{"entries":{}}""") }
    var statusReads = 0

    /** What the watch does with a seed it receives; by default it stores it. */
    var storeSeed: (SeedPayload) -> SeedStoreResult = {
        storedSeeds += it
        SeedStoreResult.Stored(WalletLink.secret(PHONE_SEED, NETWORK))
    }
    val storedSeeds = mutableListOf<SeedPayload>()
    var seedReads = 0

    val agreementKey = SoftwareAgreementKey(attest = { pair, challenge -> attest(pair, challenge) })
    val phoneErrors = mutableListOf<Throwable>()
    val watchErrors = mutableListOf<Throwable>()

    val appliedSettings = mutableListOf<SettingsDoc>()
    var erases = 0
    var unpairs = 0
    var eraseFailure: Throwable? = null

    /** How often the watch noted an erase, and what makes the note fail. */
    var eraseNotes = 0
    var noteFailure: Throwable? = null

    /** Ends the watch's handling right after the note is written, as when the app dies there. */
    var crashAfterNote: Throwable? = null

    /** What the watch had sent when it noted an erase, to check nothing was acknowledged before the note. */
    var sentAtNote = emptyList<FakeLinkNetwork.Sent>()

    /** What the watch had sent when its wallet was erased, to check the acknowledgement went out first. */
    var sentAtErase = emptyList<FakeLinkNetwork.Sent>()

    var missedSettings = 0

    /** How often the watch heard that the phone noted the pairing. */
    var phonePaired = 0

    /** How often the phone heard, from a pairing's first status, that the watch noted it. */
    var watchPaired = 0

    /** The payment requests the watch was handed, and what it answers to them. */
    val payRequests = mutableListOf<PayRequestDoc>()
    var payAnswer: (PayRequestDoc) -> PayResult = { PayResult.Received }

    /** What each side holds of the other's guard documents. */
    val phonePeer = RecordingPeer()
    val watchPeer = RecordingPeer()

    val phoneLink = PhoneLink(
        transport = network.phone,
        keys = phoneKeys,
        store = phoneStore,
        peer = phonePeer,
        onSettingsMissed = { missedSettings++ },
        onWatchPaired = { watchPaired++ },
        nowMs = { now },
    )
    val watchLink = WatchLink(
        transport = network.watch,
        keys = watchKeys,
        store = watchStore,
        listener = object : WatchLinkListener {
            override suspend fun applySettings(settings: SettingsDoc) {
                appliedSettings += settings
            }

            override suspend fun prepareErase() {
                sentAtNote = network.sent.toList()
                noteFailure?.let { throw it }
                eraseNotes++
                crashAfterNote?.let { throw it }
            }

            override suspend fun erase() {
                sentAtErase = network.sent.toList()
                eraseFailure?.let { throw it }
                erases++
            }

            override suspend fun onUnpaired() {
                unpairs++
            }

            override suspend fun applyInvoices(invoices: List<PeerInvoice>) = watchPeer.applyInvoices(invoices)

            override suspend fun applyQuickPay(quickPay: QuickPayDoc) = watchPeer.applyQuickPay(quickPay)

            override suspend fun applySends(sends: List<OpenSend>) = watchPeer.applySends(sends)

            override suspend fun clearPeerState() = watchPeer.clearPeerState()

            override fun onPhonePaired() {
                phonePaired++
            }

            override suspend fun onPayRequest(request: PayRequestDoc): PayResult {
                payRequests += request
                return payAnswer(request)
            }
        },
        info = { WatchInfo("1.0 (1)", isLockSet = true) },
        nowMs = { now },
    )

    init {
        network.phone.attach { packet -> runCatching { phoneLink.onPacket(packet) }.onFailure { phoneErrors += it } }
        network.watch.attach { packet -> runCatching { watchLink.onPacket(packet) }.onFailure { watchErrors += it } }
    }

    val phoneEnv = object : PhonePairingEnv {
        override val appId = TestAttestation.PACKAGE
        override val name = "Pixel 9"
        override val verifier = AttestationVerifier(attestation.policy)
        override val isUnverifiedTransferAllowed get() = this@LinkHarness.isUnverifiedTransferAllowed
        override val throttle = PairingThrottle(throttleStore) { now }
        override val keys = phoneKeys

        override suspend fun phoneId() = ByteArray(Handshake.ID_BYTES) { 0x11 }

        override suspend fun isPinSet() = this@LinkHarness.isPinSet

        override suspend fun attestationStatus(): AttestationStatusList? {
            statusReads++
            return this@LinkHarness.attestationStatus()
        }

        override suspend fun walletSecret() = WalletLink.secret(PHONE_SEED, NETWORK)

        override suspend fun seed(): SeedPayload {
            seedReads++
            return SeedPayload(NETWORK, MNEMONIC, "passphrase")
        }
    }

    val watchEnv = object : WatchPairingEnv {
        override val appId = TestAttestation.PACKAGE
        override val name = "Pixel Watch"
        override val agreementKey = this@LinkHarness.agreementKey
        override val keys = watchKeys

        override suspend fun watchId() = ByteArray(Handshake.ID_BYTES) { 0x22 }

        override suspend fun isLockSet() = true

        override suspend fun walletSecret() = watchSeed?.let { WalletLink.secret(it, NETWORK) }

        override suspend fun storeSeed(seed: SeedPayload) = this@LinkHarness.storeSeed(seed)
    }

    suspend fun watchNode(): LinkNode = network.phone.nodes().single()

    suspend fun phonePairing() = PhonePairing(network.phone, phoneLink.pairingPackets, watchNode(), phoneEnv)

    fun watchPairing() = WatchPairing(network.watch, watchLink.pairingPackets, watchEnv)

    fun sentPaths(): List<String> = network.sent.map { it.path }
}

/** The user confirms the code this session shows, as after comparing it with the other screen's. */
fun PairingSession.confirmShown(isAuthenticated: Boolean = false) =
    confirm((state.value as PairingState.Code).code, isAuthenticated)

fun statusList(json: String): AttestationStatusList = AttestationStatusList.parse(json.encodeToByteArray())

/** A [PeerStateListener] that keeps the last of each guard document, as an app's store does. */
class RecordingPeer : PeerStateListener {
    var invoices: List<PeerInvoice>? = null
    var quickPay: QuickPayDoc? = null
    var sends: List<OpenSend>? = null
    var clears = 0

    /** Makes [clearPeerState] fail, as a store that cannot be written does. */
    var clearFailure: Throwable? = null

    override suspend fun applyInvoices(invoices: List<PeerInvoice>) = run { this.invoices = invoices }

    override suspend fun applyQuickPay(quickPay: QuickPayDoc) = run { this.quickPay = quickPay }

    override suspend fun applySends(sends: List<OpenSend>) = run { this.sends = sends }

    override suspend fun clearPeerState() {
        clearFailure?.let { throw it }
        invoices = null
        quickPay = null
        sends = null
        clears++
    }
}
