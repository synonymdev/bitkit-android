package to.bitkit.services

import breez_sdk_spark.Bolt11InvoiceDetails
import breez_sdk_spark.BreezSdk
import breez_sdk_spark.ChainApiType
import breez_sdk_spark.CheckRecoverFundsRequest
import breez_sdk_spark.CheckRecoverFundsResponse
import breez_sdk_spark.ClaimDepositOutcome
import breez_sdk_spark.ClaimDepositRequest
import breez_sdk_spark.Config
import breez_sdk_spark.CpfpSigner
import breez_sdk_spark.CrossChainAddressDetails
import breez_sdk_spark.CrossChainConfig
import breez_sdk_spark.CrossChainRouteFilter
import breez_sdk_spark.CrossChainRoutePair
import breez_sdk_spark.DepositInfo
import breez_sdk_spark.EventListener
import breez_sdk_spark.FeePolicy
import breez_sdk_spark.FetchClaimDepositQuoteRequest
import breez_sdk_spark.FetchClaimDepositQuoteResponse
import breez_sdk_spark.FetchLightningSendStatusRequest
import breez_sdk_spark.GetInfoRequest
import breez_sdk_spark.GetInfoResponse
import breez_sdk_spark.GetPaymentRequest
import breez_sdk_spark.ImportUnilateralExitStateRequest
import breez_sdk_spark.ImportUnilateralExitStateResponse
import breez_sdk_spark.InputType
import breez_sdk_spark.ListPaymentsRequest
import breez_sdk_spark.ListUnclaimedDepositsRequest
import breez_sdk_spark.MaxFee
import breez_sdk_spark.MaxOnchainFee
import breez_sdk_spark.OnchainConfirmationSpeed
import breez_sdk_spark.Payment
import breez_sdk_spark.PaymentRequest
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.PrepareRecoverFundsRequest
import breez_sdk_spark.PrepareRecoverFundsResponse
import breez_sdk_spark.PrepareSendPaymentRequest
import breez_sdk_spark.PrepareSendPaymentResponse
import breez_sdk_spark.ReceivePaymentMethod
import breez_sdk_spark.ReceivePaymentRequest
import breez_sdk_spark.RecoverFundsRequest
import breez_sdk_spark.RecoverFundsResponse
import breez_sdk_spark.SdkEvent
import breez_sdk_spark.SendPaymentMethod
import breez_sdk_spark.SendPaymentOptions
import breez_sdk_spark.SendPaymentRequest
import breez_sdk_spark.SyncWalletRequest
import breez_sdk_spark.parseSparkConfig
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.Network
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.WalletSession
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.isWipePendingOrUnreadable
import to.bitkit.env.Env
import to.bitkit.env.LocalSparkSettings
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.safe
import to.bitkit.repositories.SparkExitRecovering
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import java.io.File
import java.math.BigInteger
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import breez_sdk_spark.Network as SparkNetwork

/**
 * Wraps the Breez SDK on Spark, which keeps Lightning available without channels after Blocktank stopped
 * selling them. The Spark wallet derives its keys from the Bitkit seed on its own path (`m/8797555'`).
 */
@Singleton
class SparkService @Inject constructor(
    private val keychain: Keychain,
    private val profileRemovalStore: ProfileRemovalStore,
    private val sdkOpener: SparkSdkOpener,
) {
    companion object {
        /** When an invoice made at [timestamp] with [expiry] seconds to live expires, in epoch seconds. */
        internal fun invoiceExpiresAt(timestamp: ULong, expiry: ULong): ULong = timestamp.safe() + expiry.safe()

        private const val TAG = "SparkService"

        /**
         * Bitkit's settings over the SDK's [defaults]. Breez's real-time data sync server, its Lightning address
         * (LNURL) server and its default external input parsers stay off on every network.
         */
        internal fun configure(defaults: Config, apiKey: String?, isExiting: Boolean): Config = defaults.apply {
            this.apiKey = apiKey
            realTimeSyncServerUrl = null
            lnurlDomain = null
            // Bitkit parses what the user scans itself, so the SDK never sends it to third-party parsers.
            useDefaultExternalInputParsers = false
            // Lowering it below the spread keeps the deposit from being claimed early, and does not hold back its
            // claim at maturity.
            maxDepositClaimFee = MaxFee(
                onchain = MaxOnchainFee.NetworkRecommended(DEPOSIT_CLAIM_FEE_LEEWAY_SAT_PER_VB),
                proportionalPpm = null,
            )
            leafOptimizationConfig = leafOptimizationConfig.copy(autoEnabled = !isExiting)
            // Registers Flashnet Orchestra as a cross-chain provider, which pays USDT addresses from Spending. Its
            // service runs only on mainnet; the SDK fetches its API key on first use and idles while no order is open.
            crossChainConfig = if (network == SparkNetwork.MAINNET) CrossChainConfig() else null
        }

        /** Applies the pinned operator settings and selects the fixture's mempool.space REST API. */
        internal fun configureLocalSpark(config: Config, settings: LocalSparkSettings?): ChainApiType {
            if (settings == null) return ChainApiType.ESPLORA
            require(settings.isComplete) { "Local Spark requires SPARK_LOCAL_CONFIG_B64 and SPARK_LOCAL_CHAIN_URL" }
            config.sparkConfig = parseSparkConfig(Base64.getDecoder().decode(settings.configBase64).decodeToString())
            // The pinned regtest operators require anchored refunds.
            config.watchtowerFeeLadderEnabled = false
            return ChainApiType.MEMPOOL_SPACE
        }

        /** Leeway in sat/vB over the recommended fee that an automatic deposit claim may pay. */
        private const val DEPOSIT_CLAIM_FEE_LEEWAY_SAT_PER_VB = 2uL

        /** Share of a deposit, in parts per million, that an Instant claim may pay on top of its on-chain fee. */
        private const val DEPOSIT_CLAIM_FEE_PPM = 2_000u

        private const val PPM_DIVISOR = 1_000_000uL

        /** Size of the transaction that claims a deposit, which prices the on-chain part of its fee. */
        private const val CLAIM_TX_SIZE_VBYTES = 99uL

        /**
         * The most an Instant claim of a deposit of [amountSats] may cost, at the fastest recommended fee rate
         * [fastestFeeRate]: the ceiling the user accepts. The provider quotes the real fee only once the deposit
         * exists.
         */
        fun maxDepositClaimFeeSats(fastestFeeRate: ULong, amountSats: ULong): ULong {
            val rate = fastestFeeRate.safe() + DEPOSIT_CLAIM_FEE_LEEWAY_SAT_PER_VB.safe()
            val onchain = rate.safe() * CLAIM_TX_SIZE_VBYTES.safe()
            val proportional = amountSats.safe() * DEPOSIT_CLAIM_FEE_PPM.toULong().safe() / PPM_DIVISOR
            return onchain.safe() + proportional.safe()
        }

        /** What Spark keeps to claim a deposit at 3 confirmations, at the half-hour fee rate [halfHourFeeRate]. */
        fun matureDepositClaimFeeSats(halfHourFeeRate: ULong): ULong =
            halfHourFeeRate.safe() * CLAIM_TX_SIZE_VBYTES.safe()

        /**
         * Returns as soon as the payment starts, like ldk-node, so its completion reaches callers as an event they
         * are already watching for; waiting for completion here fired that event before they watched.
         */
        fun bolt11SendOptions(prefersSpark: Boolean): SendPaymentOptions =
            SendPaymentOptions.Bolt11Invoice(preferSpark = prefersSpark, completionTimeoutSecs = null)

        /** The route hint short channel id under which an invoice carries its Spark address, as spark-sdk sets it. */
        private const val SPARK_ADDRESS_HINT_SCID = 17_592_187_092_992_000_001uL

        /** Whether [shortChannelIds], an invoice's route hint hops, carry a Spark address. */
        internal fun hasSparkAddressHint(shortChannelIds: List<ULong>): Boolean =
            SPARK_ADDRESS_HINT_SCID in shortChannelIds

        private const val SCID_BLOCK_SHIFT = 40
        private const val SCID_TX_SHIFT = 16
        private const val SCID_TX_MASK = 0xFFFFFFuL
        private const val SCID_OUTPUT_MASK = 0xFFFFuL

        /** [SPARK_ADDRESS_HINT_SCID] as the SDK's parser prints a hop's: block x transaction x output. */
        internal val sparkAddressHintScid: String = SPARK_ADDRESS_HINT_SCID.let {
            "${it shr SCID_BLOCK_SHIFT}x${(it shr SCID_TX_SHIFT) and SCID_TX_MASK}x${it and SCID_OUTPUT_MASK}"
        }

        /**
         * Whether [invoice] carries the Spark address of the wallet with [identityPubkey], its Spark identity in hex:
         * the node of the Spark address hint is the identity of the wallet that asked for the invoice. Bitkit's own
         * invoices carry no such hint, so this only recognises invoices made with the SDK's
         * `preferSparkOverLightning` on.
         */
        internal fun namesSparkIdentity(invoice: Bolt11InvoiceDetails, identityPubkey: String): Boolean =
            invoice.routingHints.any { hint ->
                hint.hops.any {
                    it.shortChannelId == sparkAddressHintScid && it.srcNodeId.equals(identityPubkey, ignoreCase = true)
                }
            }
    }

    private val mutex = Mutex()

    @Volatile
    private var sdk: BreezSdk? = null
    private var listenerId: String? = null

    /** The connected wallet's [SparkSendKey.secret], derived once at connect. */
    @Volatile
    private var sendKeySecret: ByteArray? = null

    /** The session of the wallet [sdk] was connected for. */
    @Volatile
    private var sdkSession: WalletSession? = null

    private val _events = MutableSharedFlow<SparkEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<SparkEvent> = _events.asSharedFlow()

    /** Spark runs on mainnet with a Breez API key, and on Lightspark's hosted regtest, which needs none. */
    val isSupported: Boolean
        get() = when (Env.network) {
            Network.BITCOIN -> Env.breezApiKey != null
            Network.REGTEST -> true
            else -> false
        }

    /** Whether a wallet is connected whose session goes on; after a failed wipe the next connect binds it again. */
    val isConnected: Boolean get() = sdk != null && sdkSession?.isEnded == false

    /** Cross-chain sends run where [configure] registers their provider: on mainnet. */
    val isCrossChainEnabled: Boolean get() = sparkNetwork() == SparkNetwork.MAINNET

    /** Set for the whole wallet wipe, so a start that races it cannot connect and recreate the deleted storage. */
    @Volatile
    var isWiping: Boolean = false

    /**
     * On regtest, an invoice that carries a Spark address is paid as a Spark transfer. Bitkit's own invoices carry
     * none, so two dev builds pay each other over Lightning through Spark's provider, as on mainnet.
     */
    val prefersSpark: Boolean get() = Env.network == Network.REGTEST

    /**
     * Connects the Spark wallet. While [isExiting], leaf optimization stays off: it swaps leaves with the operators,
     * which would hand the leaves an emergency exit is spending to someone else, whose refunds then confirm first.
     * Returns true, or false when it was already connected. The wallet stays bound to the caller's [WalletSession].
     */
    suspend fun connect(walletIndex: Int, isExiting: Boolean = false): Boolean = mutex.withLock {
        val session = checkNotNull(WalletSession.ofCaller) { "Spark must be connected by work bound to its wallet" }
        session.requireActive()
        if (sdk != null && sdkSession === session) return@withLock false
        if (isWiping) throw SparkError.WipeInProgress()
        // A pending wallet reset outlives the wipe flag after a failed wipe or a restart, and keeps the wallet out.
        profileRemovalStore.requireWalletAvailable()
        if (keychain.isWipePendingOrUnreadable()) throw SparkError.WipeInProgress()
        sdk?.let {
            handOver(it, session)
            return@withLock false
        }
        val network = sparkNetwork() ?: throw SparkError.Unsupported()
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name) ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
        val opened = sdkOpener.open(mnemonic, passphrase, network, walletIndex, isExiting)
        val connected = opened.sdk
        listenerId = try {
            session.requireActive()
            connected.addEventListener(listener(session)).also { session.requireActive() }
        } catch (e: Throwable) {
            // A wipe cancels this caller too, and the SDK must still close before its storage is deleted.
            withContext(NonCancellable) { runSuspendCatching { connected.disconnect() } }
                .onFailure { Logger.warn("Failed to disconnect an unused Spark wallet", it, context = TAG) }
            throw e
        }
        // The secret comes first, so a send that sees the wallet connected can derive its key.
        sendKeySecret = opened.sendKeySecret
        sdkSession = session
        sdk = connected
        Logger.info("Connected Spark wallet", context = TAG)
        true
    }

    /**
     * Binds the wallet still connected as [connected] to [session]. Deleting its storage always disconnects it, so only
     * a wipe that failed before then leaves it connected under its ended session, and it is still the same wallet.
     */
    private suspend fun handOver(connected: BreezSdk, session: WalletSession) {
        val previousListenerId = listenerId
        listenerId = connected.addEventListener(listener(session))
        sdkSession = session
        previousListenerId?.let { connected.removeEventListener(it) }
        Logger.info("Kept Spark wallet connected after a failed wipe", context = TAG)
    }

    private fun listener(session: WalletSession) = object : EventListener {
        override suspend fun onEvent(event: SdkEvent) {
            _events.emit(SparkEvent(event, session))
        }
    }

    suspend fun disconnect() = mutex.withLock { closeSdk() }

    private suspend fun closeSdk() {
        val current = sdk ?: return
        try {
            listenerId?.let { current.removeEventListener(it) }
            current.disconnect()
            Logger.info("Disconnected Spark wallet", context = TAG)
        } finally {
            sdk = null
            sdkSession = null
            listenerId = null
            sendKeySecret = null
        }
    }

    /** Deletes Spark's storage and any staged exit data restore, even when disconnecting failed. */
    suspend fun wipeStorage(walletIndex: Int) {
        val disconnected = runSuspendCatching { disconnect() }
        listOf(Env.sparkStoragePath(walletIndex), File(Env.sparkExitRestorePath(walletIndex)).parent)
            .filterNotNull()
            .forEach { path ->
                val dir = File(path)
                if (!dir.deleteRecursively() && dir.exists()) throw SparkError.WipeFailed(path)
            }
        disconnected.getOrThrow()
    }

    /** Syncs with Spark now instead of waiting for the SDK's next background sync. */
    suspend fun syncWallet() {
        requireSdk().syncWallet(SyncWalletRequest)
    }

    suspend fun getInfo(): GetInfoResponse = requireSdk().getInfo(GetInfoRequest(ensureSynced = false))

    suspend fun receiveBolt11(amountSats: ULong?, description: String, expirySecs: UInt): String {
        val method = ReceivePaymentMethod.Bolt11Invoice(
            description = description,
            amountSats = amountSats,
            expirySecs = expirySecs,
            paymentHash = null,
            receiverIdentityPublicKey = null,
            preimage = null,
        )
        return requireSdk().receivePayment(ReceivePaymentRequest(method)).paymentRequest
    }

    /** Returns the static on-chain address that funds the Spark wallet, claimed automatically once confirmed. */
    suspend fun depositAddress(): String {
        val method = ReceivePaymentMethod.BitcoinAddress(newAddress = null)
        return requireSdk().receivePayment(ReceivePaymentRequest(method)).paymentRequest
    }

    suspend fun prepareSend(
        paymentRequest: String,
        amountSats: ULong?,
        feePolicy: FeePolicy? = null,
    ): PrepareSendPaymentResponse =
        requireSdk().prepareSendPayment(
            PrepareSendPaymentRequest(
                paymentRequest = PaymentRequest.Input(input = paymentRequest),
                amount = amountSats?.let { BigInteger.valueOf(it.toLong()) },
                tokenIdentifier = null,
                conversionOptions = null,
                feePolicy = feePolicy,
            ),
        )

    /** The idempotency key of attempt [attempt] at paying the invoice with [paymentHash], see [SparkSendKey]. */
    fun sendKey(paymentHash: String, attempt: Int): String {
        requireSession()
        val secret = checkNotNull(sendKeySecret) { "Spark is not connected" }
        return SparkSendKey.key(secret, paymentHash, attempt)
    }

    /**
     * Sends [prepared]; Spark makes one payment per [idempotencyKey], a UUID that becomes the payment's id. Only work
     * bound to the connected wallet's [WalletSession] can send, so a payment never leaves another wallet than its own.
     */
    suspend fun send(prepared: PrepareSendPaymentResponse, idempotencyKey: String? = null): Payment {
        checkNotNull(WalletSession.ofCaller) { "A Spark send must be bound to its wallet" }
        val options = when (prepared.paymentMethod) {
            is SendPaymentMethod.Bolt11Invoice -> bolt11SendOptions(prefersSpark)
            is SendPaymentMethod.BitcoinAddress -> SendPaymentOptions.BitcoinAddress(OnchainConfirmationSpeed.MEDIUM)
            else -> null
        }
        return requireSdk().sendPayment(SendPaymentRequest(prepared, options, idempotencyKey)).payment
    }

    /** What the SDK's parser reads [input] as. */
    suspend fun parse(input: String): InputType = requireSdk().parse(input)

    /** The cross-chain routes that can pay the address in [details]. */
    suspend fun crossChainRoutes(details: CrossChainAddressDetails): List<CrossChainRoutePair> =
        requireSdk().getCrossChainRoutes(CrossChainRouteFilter.Send(details, deliveryMethod = null))

    /** Quotes paying [amountSats] to [address] on another chain over [route]. */
    suspend fun prepareCrossChain(
        address: String,
        route: CrossChainRoutePair,
        amountSats: ULong,
        feePolicy: FeePolicy? = null,
    ): PrepareSendPaymentResponse =
        requireSdk().prepareSendPayment(
            PrepareSendPaymentRequest(
                paymentRequest = PaymentRequest.CrossChain(
                    address = address,
                    route = route,
                    maxSlippageBps = null,
                    targetOverpayBps = null,
                ),
                amount = BigInteger.valueOf(amountSats.toLong()),
                tokenIdentifier = null,
                conversionOptions = null,
                feePolicy = feePolicy,
            ),
        )

    suspend fun getPayment(id: String): Payment = requireSdk().getPayment(GetPaymentRequest(id)).payment

    /** The fastest recommended fee rate, in sat/vB, from the SDK's own fee source. */
    suspend fun fastestFeeRate(): ULong = requireSdk().recommendedFees().fastestFee

    /** The half-hour recommended fee rate, in sat/vB, from the SDK's own fee source. */
    suspend fun halfHourFeeRate(): ULong = requireSdk().recommendedFees().halfHourFee

    suspend fun listUnclaimedDeposits(): List<DepositInfo> =
        requireSdk().listUnclaimedDeposits(ListUnclaimedDepositsRequest).deposits

    /** Quotes the early and the standard claim of a deposit; the early quote asks the provider on every call. */
    suspend fun fetchClaimQuote(txid: String, vout: UInt): FetchClaimDepositQuoteResponse =
        requireSdk().fetchClaimDepositQuote(FetchClaimDepositQuoteRequest(txid, vout))

    /**
     * Claims a deposit with its own fee ceiling of [maxFeeSats], which the SDK keeps on the deposit, so an early
     * claim not offered at this depth is still made once the provider offers it.
     */
    suspend fun claimDeposit(txid: String, vout: UInt, maxFeeSats: ULong): ClaimDepositOutcome =
        requireSdk().claimDeposit(
            ClaimDepositRequest(txid, vout, MaxFee(MaxOnchainFee.Fixed(maxFeeSats), proportionalPpm = null)),
        ).outcome

    /** Clears the fee ceiling an early claim left on a deposit, back to the configured one that never claims early. */
    suspend fun releaseDepositClaimFee(txid: String, vout: UInt) {
        requireSdk().claimDeposit(ClaimDepositRequest(txid, vout, maxFee = null))
    }

    suspend fun listPayments(): List<Payment> = requireSdk().listPayments(ListPaymentsRequest()).payments

    /** When [bolt11] expires, in epoch seconds, read by the SDK's own parser; null when it isn't a BOLT11 invoice. */
    suspend fun invoiceExpiresAt(bolt11: String): ULong? =
        invoiceDetails(bolt11)?.let { invoiceExpiresAt(it.timestamp, it.expiry) }

    /** [bolt11] as the SDK's own parser reads it; null when it isn't a BOLT11 invoice. */
    suspend fun invoiceDetails(bolt11: String): Bolt11InvoiceDetails? =
        (requireSdk().parse(bolt11) as? InputType.Bolt11Invoice)?.v1

    /** Whether [bolt11] carries this wallet's own Spark address, see [namesSparkIdentity]. */
    suspend fun carriesOwnSparkAddress(bolt11: String): Boolean =
        invoiceDetails(bolt11)?.let { namesSparkIdentity(it, getInfo().identityPubkey) } == true

    /**
     * This wallet's Lightning send of [bolt11] as the Spark operators record it, without the local history: null when
     * they know none. A direct Spark transfer to the invoice's Spark address is not covered.
     */
    suspend fun lightningSendStatus(bolt11: String): PaymentStatus? =
        requireSdk().fetchLightningSendStatus(FetchLightningSendStatusRequest(bolt11)).status

    /** Whether [bolt11] carries a Spark address, so a send preferring Spark pays it as a direct transfer. */
    fun carriesSparkAddress(bolt11: String): Boolean =
        hasSparkAddressHint(Bolt11Invoice.fromStr(bolt11).routeHints().flatten().map { it.shortChannelId })

    /** Exports what a unilateral exit needs if the Spark operators stop cooperating; it can reach several MB. */
    suspend fun exportExitState(): String = requireSdk().exportUnilateralExitState().exitState

    /** Merges an exported exit state back in, without contacting the Spark operators. */
    suspend fun importExitState(exitState: String): ImportUnilateralExitStateResponse =
        requireSdk().importUnilateralExitState(ImportUnilateralExitStateRequest(exitState))

    /** The SDK calls of an emergency exit, or null while Spark is not connected. */
    fun exitRecovering(): SparkExitRecovering? = runCatching {
        val session = requireSession()
        BreezSparkExitRecovering(requireSdk(), session)
    }.getOrNull()

    /** The Spark network this build runs on, as exit data backups record it. */
    val networkName: String? get() = sparkNetwork()?.name?.lowercase()

    /** The connected wallet, which work bound to another wallet's session never gets, and none once it is wiped. */
    private fun requireSdk(): BreezSdk {
        requireSession()
        return sdk ?: throw SparkError.NotConnected()
    }

    /** The connected wallet's session, for work bound to it or to no wallet. */
    private fun requireSession(): WalletSession {
        val caller = WalletSession.ofCaller
        caller?.requireActive()
        val connected = sdkSession?.takeUnless { it.isEnded } ?: throw SparkError.NotConnected()
        if (caller != null && caller !== connected) throw SparkError.NotConnected()
        return connected
    }

    private fun sparkNetwork(): SparkNetwork? = when (Env.network) {
        Network.BITCOIN if Env.breezApiKey != null -> SparkNetwork.MAINNET
        Network.REGTEST -> SparkNetwork.REGTEST
        else -> null
    }
}

/** An [event] of the Spark wallet connected in [session]. */
data class SparkEvent(val event: SdkEvent, val session: WalletSession)

/** The exit calls of the wallet connected as [sdk], refused once its [session] ends. */
class BreezSparkExitRecovering(private val sdk: BreezSdk, private val session: WalletSession) : SparkExitRecovering {
    override suspend fun prepare(request: PrepareRecoverFundsRequest): PrepareRecoverFundsResponse =
        activeSdk().prepareRecoverFunds(request)

    override suspend fun recover(request: RecoverFundsRequest, signer: CpfpSigner?): RecoverFundsResponse =
        activeSdk().recoverFunds(request, signer)

    override suspend fun check(recovery: RecoverFundsResponse): CheckRecoverFundsResponse =
        activeSdk().checkRecoverFunds(CheckRecoverFundsRequest(recovery))

    override suspend fun exportExitState(): String = activeSdk().exportUnilateralExitState().exitState

    override suspend fun importExitState(exitState: String): ImportUnilateralExitStateResponse =
        activeSdk().importUnilateralExitState(ImportUnilateralExitStateRequest(exitState))

    private fun activeSdk(): BreezSdk {
        session.requireActive()
        return sdk
    }
}

sealed class SparkError(message: String, cause: Throwable? = null) : AppError(message, cause) {
    class Unsupported : SparkError("Spark is not available on this network or build")
    class NotConnected : SparkError("Spark wallet is not connected")
    class WipeInProgress : SparkError("Spark wallet cannot connect while the wallet is wiped")
    class WipeFailed(path: String) : SparkError("Failed to delete Spark storage at '$path'")

    /** An invoice Spark created that its own parser cannot read, so it cannot be remembered as the wallet's own. */
    class InvoiceUnreadable : SparkError("Spark invoice cannot be read")

    /** Stored exit data Spark can never import: an exit state version it doesn't support, or one it can't read. */
    class ExitStateUnimportable(cause: Throwable? = null) : SparkError("Spark can't import the exit data", cause)

    /** What the withdrawal leaves after its fee is below the on-chain dust limit. */
    class WithdrawalTooSmall : SparkError("Spark balance is too small to withdraw after its fee")

    /** The withdrawal fee rose above the fee the user confirmed. */
    class WithdrawalFeeChanged : SparkError("Spark withdrawal fee changed since it was confirmed")

    /** An earlier contact withdrawal, to [address] for [contact] where its journal records them, is still settling. */
    class WithdrawalPending(
        val address: String? = null,
        val contact: String? = null,
    ) : SparkError("An earlier Spark withdrawal is still settling")

    /** Spark could withdraw to the contact, but its balance can't cover the amount plus the withdrawal fee. */
    class WithdrawalOverBalance : SparkError("Spark balance can't cover the withdrawal and its fee")

    /** Spark's list shows the withdrawal never went out. */
    class WithdrawalNotSent : SparkError("Spark never sent the withdrawal")

    /** Spark returned the withdrawal as pending, which it can still fail, so its outcome is not known yet. */
    class WithdrawalNotCompleted : SparkError("Spark has not completed the withdrawal yet")

    /**
     * Spark refused a Lightning payment before anything left the wallet: it was not connected, could not prepare the
     * payment, or its fee was over the caller's limit; or the node refused one because Spark hadn't listed its earlier
     * sends yet. A Paykit request or allowance attempt can then end as failed.
     */
    open class SendRefused(message: String, cause: Throwable? = null) : SparkError(message, cause)

    /** Spark refused to pay an expired Lightning invoice, before anything left the wallet. */
    class InvoiceExpired(cause: Throwable? = null) : SendRefused("The Lightning invoice has expired", cause)

    /** Refused a still-valid invoice created before the restore, as Spark can't show it didn't pay it then. */
    class RestoredInvoiceUnverified : SendRefused("Spark can't show it didn't pay this invoice before the restore")
}
