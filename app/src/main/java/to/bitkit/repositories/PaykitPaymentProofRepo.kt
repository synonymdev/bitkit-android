package to.bitkit.repositories

import com.synonym.bitkitcore.UsdtPaymentProof
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.PaymentProofRecord
import com.synonym.paykit.PaymentRequestLifecycleState
import com.synonym.paykit.PaymentRequestLocalRole
import com.synonym.paykit.PaymentRequestRecord
import com.synonym.paykit.PubkyIdentityCapability
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import to.bitkit.async.appScope
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.HwFundingSignedTx
import to.bitkit.models.PaykitPaymentStateBackup
import to.bitkit.models.PaykitRequestPayment
import to.bitkit.models.PaykitUsdt
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainBroadcastStatus
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainSendWallet
import to.bitkit.onchain.PreparedOnchainSend
import to.bitkit.onchain.PreparedOnchainSendRefused
import to.bitkit.onchain.sameOnchainAddress
import to.bitkit.services.PaykitSdkOperationLock
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.SparkError
import to.bitkit.usecases.OnchainSendAgain
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import to.bitkit.utils.SignedTransactionId
import to.bitkit.utils.asNodeException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

/** New proof kinds must be readable on both platforms before either platform writes them to a wallet backup. */
@Serializable
enum class PaykitPaymentProofKind(val type: String) {
    Lightning("bitcoin-bolt11-preimage"),
    Onchain("bitcoin-onchain-txid"),
    Usdt("erc20-transfer-eip712");

    companion object {
        fun fromPaymentEndpointIdentifier(identifier: String): PaykitPaymentProofKind? {
            val method = MethodId.fromRawValue(identifier) ?: return null
            return if (method == MethodId.UsdtArbitrum) Usdt else if (method.isOnchain) Onchain else Lightning
        }
    }
}

data class RetainedHardwareOnchainPayment(
    val signedTx: HwFundingSignedTx,
    val hasAttemptedBroadcast: Boolean,
    val isRefusedForNavigation: Boolean = false,
)

@Serializable
data class PendingPaykitPaymentProof(
    val identity: String,
    val requestId: PaykitPaymentRequestId,
    val paymentEndpointIdentifier: String,
    val paymentAppId: String = "",
    val kind: PaykitPaymentProofKind,
    val paymentStarted: Boolean = false,
    val paymentIdentifier: String? = null,
    val proofData: String? = null,
    val conversionQuoteId: String? = null,
    val billingPeriod: PaykitBillingPeriod? = null,
    val onchainAddress: String? = null,
    val onchainAmountSats: ULong? = null,
    val onchainWalletId: String = WalletScope.default,
    val onchainMatchingTransactionIdsBeforeAttempt: Set<String> = emptySet(),
    val onchainAcceptanceVerified: Boolean = false,
    val hardwareDispatchDenied: Boolean = false,
    val hardwareDispatchAttempted: Boolean? = null,
    // Local navigation hint only; wallet backup restore deliberately defaults to conservative navigation.
    val hardwareRefusedForNavigation: Boolean = false,
    val hardwareSignedTransaction: String? = null,
    val hardwareMiningFeeSats: ULong? = null,
    val hardwareFeeRate: ULong? = null,
    val hardwareTotalSpent: ULong? = null,
    val privatePaymentListVersion: ULong? = null,
    val previousPrivatePaymentListVersion: ULong? = null,
    /** Set only for an automatic Allowance payment, from its submitted attempt. Manual payments omit it. */
    val allowanceId: String? = null,
    /** An on-chain payment sent as a Spark withdrawal, settled from Spark's payment list instead of the node's. */
    val sparkWithdrawal: Boolean = false,
)

data class PaykitOnchainPaymentProofResolution(
    val identity: String,
    val requestId: PaykitPaymentRequestId,
    val transactionId: String,
    val walletId: String = WalletScope.default,
    val amountSats: ULong? = null,
)

/** A request whose uncertain Spark withdrawal Spark showed never sent, so its pending payment can fail. */
data class PaykitSparkWithdrawalRelease(
    val identity: String,
    val requestId: PaykitPaymentRequestId,
)

@Singleton
class PaykitPaymentProofRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val paykitSdkService: PaykitSdkService,
    private val lightningRepo: LightningRepo,
    private val store: PaykitPaymentProofStore,
    private val hwWalletRepo: HwWalletRepo,
    private val privatePaykitRepo: Lazy<PrivatePaykitRepo>,
    private val allowanceExecutor: Lazy<PaykitAllowanceExecutor>,
) {
    companion object {
        private const val TAG = "PaykitPaymentProofRepo"
        private const val HASH_BYTE_COUNT = 32
        private val HARDWARE_OBSERVATION_TIMEOUT = 15.seconds
    }

    /** The Spark exit a savings send may fund, read from its stores; null when it cannot be read. */
    internal var sparkExit: (OnchainSendAttempt) -> SparkExitFundingRelease.Exit? = SparkExitFundingRelease::storedExit

    private val operationMutex = Mutex()
    private val persistenceMutex = Mutex()
    private val deliveryScope = appScope(ioDispatcher, TAG)

    // Process-local activity handoffs only; restored proofs must reconstruct their activity.
    private val observedHardwareProofs = mutableSetOf<PendingPaykitPaymentProof>()

    fun paymentRequestStateChanges(identity: Flow<String?>): Flow<Unit> =
        combine(identity, store.backupStateVersion) { publicKey, _ ->
            runSuspendCatching {
                if (publicKey == null) return@runSuspendCatching null
                val proofs = store.load().filter { PubkyPublicKeyFormat.matches(it.identity, publicKey) }
                PaymentRequestProofState(
                    identity = publicKey,
                    completedProofKinds = proofs.filter { it.proofData != null }.associate { it.requestId to it.kind },
                    inFlightRequestIds = proofs.filter { it.paymentStarted }.mapTo(mutableSetOf()) { it.requestId },
                    reopenableHardwareRequestIds = proofs.filter { it.isReopenableHardwareReceipt(publicKey) }
                        .mapTo(mutableSetOf()) { it.requestId },
                )
            }
        }
            .distinctUntilChanged { old, new -> old.isSuccess && new.isSuccess && old == new }
            .drop(1)
            .map { Unit }
            .flowOn(ioDispatcher)

    private data class PaymentRequestProofState(
        val identity: String,
        val completedProofKinds: Map<PaykitPaymentRequestId, PaykitPaymentProofKind>,
        val inFlightRequestIds: Set<PaykitPaymentRequestId>,
        val reopenableHardwareRequestIds: Set<PaykitPaymentRequestId>,
    )

    suspend fun backupSnapshot(): List<PaykitPaymentStateBackup.Proof> = withContext(ioDispatcher) {
        persistenceMutex.withLock {
            val proofs = store.load()
            check(proofs.none { it.hardwareDispatchDenied }) { "Hardware dispatch denial cleanup is pending" }
            proofs.map { PaykitPaymentStateBackup.Proof(it) }
        }
    }

    /** The hardware wallet ids that pending on-chain proofs are kept under. */
    suspend fun hardwareWalletIds(): Set<String> = withContext(ioDispatcher) {
        operationMutex.withLock { loadProofs() }
            .map { it.onchainWalletId }
            .filter { it.isNotBlank() && it != WalletScope.default }
            .toSet()
    }

    /**
     * Moves the pending on-chain proofs of [fromWalletId] onto [toWalletId]: a hardware wallet re-paired under a
     * new id, whose payment would otherwise never be reconciled.
     */
    suspend fun moveHardwareProofs(fromWalletId: String, toWalletId: String) = withContext(ioDispatcher) {
        val isHardware = { id: String -> id.isNotBlank() && id != WalletScope.default }
        if (!isHardware(fromWalletId) || !isHardware(toWalletId)) return@withContext
        operationMutex.withLock {
            val proofs = loadProofs()
            if (proofs.none { it.onchainWalletId == fromWalletId }) return@withLock
            val moved = proofs.map {
                if (it.onchainWalletId == fromWalletId) it.copy(onchainWalletId = toWalletId) else it
            }
            persist(moved)
        }
    }

    suspend fun restoreBackup(proofs: List<PaykitPaymentStateBackup.Proof>) = withContext(ioDispatcher) {
        val restored = proofs.map { it.restored() }
        operationMutex.withLock {
            observedHardwareProofs.clear()
            persist(restored)
        }
    }
    private val _onchainPaymentResolutions = MutableStateFlow<List<PaykitOnchainPaymentProofResolution>>(emptyList())
    val onchainPaymentResolutions = _onchainPaymentResolutions.asStateFlow()
    private val _sparkWithdrawalReleases = MutableStateFlow<List<PaykitSparkWithdrawalRelease>>(emptyList())
    val sparkWithdrawalReleases = _sparkWithdrawalReleases.asStateFlow()

    suspend fun prepare(
        request: PaykitPaymentRequest,
        paymentEndpointIdentifier: String,
        paymentAppId: String,
        kind: PaykitPaymentProofKind,
        paymentTerms: PaykitRequestPayment? = null,
        allowanceId: String? = null,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            releaseInterruptedShopPreparation()
            val onchainAttempt = lightningRepo.currentOnchainSendAttempt()
            if (onchainAttempt?.requestId == request.id) throw PaykitPaymentRequestError.OperationInProgress
            operationMutex.withLock {
                if (
                    paymentAppId.isBlank() ||
                    paymentEndpointIdentifier !in request.acceptedPaymentEndpointIdentifiers ||
                    !endpointSupports(paymentEndpointIdentifier, kind)
                ) {
                    throw PaykitPaymentRequestError.RequestUnavailable
                }
                paykitSdkService.requirePaymentProofFits(
                    paymentReference = request.paymentReference,
                    paymentAppId = paymentAppId,
                    paymentEndpointIdentifier = paymentEndpointIdentifier,
                    kind = kind,
                    billingPeriod = request.billingPeriod,
                    conversionQuoteId = paymentTerms?.quoteId,
                    allowanceId = allowanceId,
                )
                val read = paykitSdkService.readPaymentRequests(request.counterparty)
                val identityStatus = read.identityStatus
                val identity = identityStatus?.publicKey?.let(PubkyPublicKeyFormat::normalized)
                if (identityStatus?.capability != PubkyIdentityCapability.PRIVATE_LINK_CAPABLE || identity == null) {
                    throw PaykitPaymentRequestError.RequestUnavailable
                }
                val proof = PendingPaykitPaymentProof(
                    identity = identity,
                    requestId = request.id,
                    paymentEndpointIdentifier = paymentEndpointIdentifier,
                    paymentAppId = paymentAppId,
                    kind = kind,
                    billingPeriod = request.billingPeriod,
                    conversionQuoteId = paymentTerms?.quoteId,
                    allowanceId = allowanceId,
                )
                val currentProofs = loadProofs()
                if (currentProofs.any {
                        it.isStartedFor(proof.identity, request.id) ||
                            (
                                PubkyPublicKeyFormat.matches(it.identity, proof.identity) &&
                                    PubkyPublicKeyFormat.matches(it.requestId.counterparty, request.counterparty) &&
                                    it.hardwareSignedTransaction != null && !it.onchainAcceptanceVerified
                                )
                    }
                ) {
                    throw PaykitPaymentRequestError.OperationInProgress
                }
                val alreadyPaid = read.paymentRequests.any { record ->
                    record.paymentRequestId == request.paymentRequestId &&
                        PubkyPublicKeyFormat.matches(record.counterparty, request.counterparty) &&
                        record.paymentProofs.any { it.billingPeriod.matches(request.billingPeriod) }
                }
                if (alreadyPaid) throw PaykitPaymentRequestError.OperationInProgress
                val proofs = currentProofs
                    .filterNot { it.isUnstartedFor(proof.identity, request.id) } +
                    proof
                persist(proofs)
            }
        }.onFailure { Logger.warn("Failed to prepare a Paykit payment proof", it, context = TAG) }
    }

    suspend fun associateLightningPayment(
        request: PaykitPaymentRequest,
        paymentHash: String,
        paymentEndpointIdentifier: String,
        paymentAppId: String,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (!paymentHash.isHex(HASH_BYTE_COUNT)) throw PaykitPaymentRequestError.RequestUnavailable
            val onchainAttempt = lightningRepo.currentOnchainSendAttempt()
            if (onchainAttempt?.requestId == request.id) throw PaykitPaymentRequestError.OperationInProgress
            val identity = currentIdentity() ?: throw PaykitPaymentRequestError.RequestUnavailable
            operationMutex.withLock {
                val proofs = loadProofs().toMutableList()
                if (proofs.any { it.isStartedFor(identity, request.id) }) {
                    throw PaykitPaymentRequestError.OperationInProgress
                }
                val index = proofs.indexOfLast {
                    PubkyPublicKeyFormat.matches(it.identity, identity) &&
                        it.requestId == request.id &&
                        it.kind == PaykitPaymentProofKind.Lightning &&
                        !it.paymentStarted &&
                        it.paymentIdentifier == null &&
                        it.proofData == null
                }
                val proof = if (index >= 0) {
                    proofs[index].copy(
                        paymentStarted = true,
                        paymentIdentifier = paymentHash.lowercase(),
                    )
                } else {
                    pendingProof(request, paymentEndpointIdentifier, paymentAppId, PaykitPaymentProofKind.Lightning)
                        .copy(
                            paymentStarted = true,
                            paymentIdentifier = paymentHash.lowercase(),
                        )
                }
                if (index >= 0) proofs[index] = proof else proofs += proof
                persist(proofs)
            }
        }.onFailure { Logger.warn("Failed to associate a Paykit Lightning payment proof", it, context = TAG) }
    }

    suspend fun markOnchainPaymentStarted(
        request: PaykitPaymentRequest,
        address: String,
        amountSats: ULong,
        walletId: String = WalletScope.default,
        privatePaymentListVersion: ULong? = null,
        signedTx: HwFundingSignedTx? = null,
        previousPrivatePaymentListVersion: ULong? = null,
    ): Result<Unit> = markOnchainStarted(
        request = request,
        address = address,
        amountSats = amountSats,
        walletId = walletId,
        privatePaymentListVersion = privatePaymentListVersion,
        signedTx = signedTx,
        previousPrivatePaymentListVersion = previousPrivatePaymentListVersion,
        sparkWithdrawal = false,
    )

    /** Marks the on-chain proof of [request] started for a Spark withdrawal of [amountSats] to [address]. */
    suspend fun markSparkOnchainPaymentStarted(
        request: PaykitPaymentRequest,
        address: String,
        amountSats: ULong,
        privatePaymentListVersion: ULong? = null,
        previousPrivatePaymentListVersion: ULong? = null,
        earlierWithdrawalTxids: Set<String> = emptySet(),
    ): Result<Unit> = markOnchainStarted(
        request = request,
        address = address,
        amountSats = amountSats,
        walletId = WalletScope.default,
        privatePaymentListVersion = privatePaymentListVersion,
        signedTx = null,
        previousPrivatePaymentListVersion = previousPrivatePaymentListVersion,
        sparkWithdrawal = true,
        earlierWithdrawalTxids = earlierWithdrawalTxids,
    )

    @Suppress("LongParameterList")
    private suspend fun markOnchainStarted(
        request: PaykitPaymentRequest,
        address: String,
        amountSats: ULong,
        walletId: String,
        privatePaymentListVersion: ULong?,
        signedTx: HwFundingSignedTx?,
        previousPrivatePaymentListVersion: ULong?,
        sparkWithdrawal: Boolean,
        earlierWithdrawalTxids: Set<String> = emptySet(),
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val identity = currentIdentity() ?: throw PaykitPaymentRequestError.RequestUnavailable
            val signedTxid = signedTx?.let {
                if (walletId == WalletScope.default) throw PaykitPaymentRequestError.RequestUnavailable
                SignedTransactionId.fromHex(it.serializedTx)
            }
            operationMutex.withLock {
                val proofs = loadProofs().toMutableList()
                if (proofs.any { it.isStartedFor(identity, request.id) }) {
                    throw PaykitPaymentRequestError.OperationInProgress
                }
                val index = proofs.indexOfLast {
                    PubkyPublicKeyFormat.matches(it.identity, identity) &&
                        it.requestId == request.id &&
                        it.kind == PaykitPaymentProofKind.Onchain &&
                        !it.paymentStarted &&
                        it.paymentIdentifier == null &&
                        it.proofData == null
                }
                if (index < 0) throw PaykitPaymentRequestError.RequestUnavailable
                if (!proofs[index].copy(onchainAmountSats = amountSats).matchesOnchainPaymentAmount(request)) {
                    throw PaykitPaymentRequestError.RequestUnavailable
                }
                proofs[index] = proofs[index].copy(
                    paymentStarted = true,
                    onchainAddress = address,
                    onchainAmountSats = amountSats,
                    onchainWalletId = walletId,
                    privatePaymentListVersion = privatePaymentListVersion,
                    previousPrivatePaymentListVersion = previousPrivatePaymentListVersion.takeIf {
                        privatePaymentListVersion != null
                    },
                    paymentIdentifier = signedTxid,
                    hardwareSignedTransaction = signedTx?.serializedTx,
                    hardwareMiningFeeSats = signedTx?.miningFeeSats,
                    hardwareFeeRate = signedTx?.feeRate,
                    hardwareTotalSpent = signedTx?.totalSpent,
                    hardwareDispatchAttempted = signedTx?.let { false },
                    sparkWithdrawal = sparkWithdrawal,
                    onchainMatchingTransactionIdsBeforeAttempt = if (sparkWithdrawal) {
                        earlierWithdrawalTxids
                    } else {
                        proofs[index].onchainMatchingTransactionIdsBeforeAttempt
                    },
                )
                persist(proofs)
            }
        }.onFailure { Logger.warn("Failed to mark a Paykit on-chain payment as started", it, context = TAG) }
    }

    /** Completes the started proof of [request] paid by the Spark withdrawal [txid] and delivers it. */
    suspend fun completeSparkOnchainPayment(request: PaykitPaymentRequest, txid: String): Boolean =
        withContext(ioDispatcher) {
            if (!txid.isHex(HASH_BYTE_COUNT)) return@withContext false
            val identity = currentIdentity() ?: return@withContext false
            runSuspendCatching {
                operationMutex.withLock {
                    val proof = loadProofs().lastOrNull {
                        PubkyPublicKeyFormat.matches(it.identity, identity) && it.requestId == request.id &&
                            it.sparkWithdrawal && it.paymentStarted && it.proofData == null
                    } ?: return@withLock false
                    completeSparkOnchainProofLocked(proof, txid)
                }
            }.onFailure {
                Logger.warn("Failed to complete a Paykit proof for a Spark withdrawal", it, context = TAG)
            }.getOrDefault(false)
        }

    /**
     * Releases the started Spark proof of [request] when Spark shows its withdrawal never sent, so the request can be
     * paid again; returns whether it did.
     */
    suspend fun releaseUnsentSparkOnchainProof(request: PaykitPaymentRequest): Boolean = withContext(ioDispatcher) {
        val identity = currentIdentity() ?: return@withContext false
        runSuspendCatching {
            operationMutex.withLock {
                val proof = loadProofs().lastOrNull {
                    PubkyPublicKeyFormat.matches(it.identity, identity) && it.requestId == request.id &&
                        it.sparkWithdrawal && it.paymentStarted && it.proofData == null
                } ?: return@withLock false
                reconcileSparkOnchainProof(proof)
                loadProofs().none { it == proof }
            }
        }.onFailure {
            Logger.warn("Failed to release an unsent Spark withdrawal proof", it, context = TAG)
        }.getOrDefault(false)
    }

    /**
     * Releases the started Spark proof of [request] for a withdrawal Spark refused before its journal was written, so
     * nothing left the wallet and no listing is needed; returns whether it did.
     */
    suspend fun releaseRefusedSparkOnchainProof(request: PaykitPaymentRequest): Boolean = withContext(ioDispatcher) {
        val identity = currentIdentity() ?: return@withContext false
        runSuspendCatching {
            operationMutex.withLock {
                val proof = loadProofs().lastOrNull {
                    PubkyPublicKeyFormat.matches(it.identity, identity) && it.requestId == request.id &&
                        it.sparkWithdrawal && it.paymentStarted && it.proofData == null
                } ?: return@withLock false
                releaseUnsentSparkOnchainProofLocked(proof)
                true
            }
        }.onFailure {
            Logger.warn("Failed to release a refused Spark withdrawal proof", it, context = TAG)
        }.getOrDefault(false)
    }

    /** Settles a started Spark proof from Spark's list: completed by its own withdrawal, removed when it never sent. */
    private suspend fun reconcileSparkOnchainProof(proof: PendingPaykitPaymentProof): Boolean {
        if (!proof.paymentStarted || proof.proofData != null) return false
        val address = proof.onchainAddress ?: return false
        val amount = proof.onchainAmountSats ?: return false
        val outcome = lightningRepo.sparkWithdrawalOutcome(
            address,
            amount,
            proof.onchainMatchingTransactionIdsBeforeAttempt,
        )
        // The request's allowance attempt is settled first: a failed ledger write keeps the proof for the next pass.
        return when (outcome) {
            is SparkWithdrawalOutcome.Sent -> {
                allowanceExecutor.get().onchainSendSettled(proof.identity, proof.requestId, outcome.txid)
                completeSparkOnchainProofLocked(proof, outcome.txid)
            }
            SparkWithdrawalOutcome.Unsent -> {
                releaseUnsentSparkOnchainProofLocked(proof)
                false
            }
            SparkWithdrawalOutcome.Unknown -> false
        }
    }

    private suspend fun releaseUnsentSparkOnchainProofLocked(proof: PendingPaykitPaymentProof) {
        allowanceExecutor.get().onchainSendReleased(proof.identity, proof.requestId)
        Logger.info("Released a Paykit proof whose Spark withdrawal never sent", context = TAG)
        releaseDeniedPrivateConsumption(proof)
        removeProofsLocked { it == proof }
        // The pending screen of an uncertain Spark send waits on this to fail it.
        val release = PaykitSparkWithdrawalRelease(proof.identity, proof.requestId)
        _sparkWithdrawalReleases.update { if (release in it) it else it + release }
    }

    private suspend fun completeSparkOnchainProofLocked(proof: PendingPaykitPaymentProof, txid: String): Boolean {
        val proofs = loadProofs().toMutableList()
        val index = proofs.indexOf(proof)
        if (index < 0) return false
        val completed = proof.copy(
            paymentIdentifier = txid.lowercase(),
            proofData = txid.lowercase(),
            onchainAcceptanceVerified = true,
        )
        proofs[index] = completed
        // The pending screen of an uncertain Spark send waits on this resolution.
        return persistAndSubmit(listOf(completed), proofs).also { publishOnchainResolution(completed, txid) }
    }

    suspend fun completeLightningPayment(paymentHash: String, preimage: String?) = withContext(ioDispatcher) {
        if (preimage == null) return@withContext
        if (!preimage.matchesPaymentHash(paymentHash)) {
            Logger.warn("Ignored a Paykit Lightning proof whose preimage did not match its payment hash", context = TAG)
            return@withContext
        }

        operationMutex.withLock {
            runSuspendCatching {
                val currentProofs = loadProofs()
                val matchingProofs = currentProofs.filter {
                    it.kind == PaykitPaymentProofKind.Lightning &&
                        it.paymentIdentifier.equals(paymentHash, ignoreCase = true)
                }
                if (matchingProofs.isEmpty()) return@runSuspendCatching
                val proofs = currentProofs.map {
                    if (
                        it.kind == PaykitPaymentProofKind.Lightning &&
                        it.paymentIdentifier.equals(paymentHash, ignoreCase = true)
                    ) {
                        it.copy(proofData = preimage.lowercase())
                    } else {
                        it
                    }
                }
                val completedProofs = proofs.filter {
                    it.kind == PaykitPaymentProofKind.Lightning &&
                        it.paymentIdentifier.equals(paymentHash, ignoreCase = true)
                }
                persistAndSubmit(completedProofs, proofs, awaitDelivery = false)
            }.onFailure { Logger.warn("Failed to complete a Paykit Lightning payment proof", it, context = TAG) }
        }
    }

    suspend fun captureOriginalOnchainPayer(request: PaykitPaymentRequest): Result<String> = withContext(ioDispatcher) {
        runSuspendCatching {
            val identity = currentIdentity() ?: throw PaykitPaymentRequestError.RequestUnavailable
            operationMutex.withLock {
                val proof = loadProofs().singleOrNull {
                    PubkyPublicKeyFormat.matches(it.identity, identity) && it.requestId == request.id &&
                        it.kind == PaykitPaymentProofKind.Onchain && !it.paymentStarted
                } ?: throw PaykitPaymentRequestError.RequestUnavailable
                requireNotNull(PubkyPublicKeyFormat.normalized(proof.identity))
            }
        }
    }

    suspend fun verifyOriginalOnchainPayer(request: PaykitPaymentRequest, payerIdentity: String): Result<Unit> =
        withContext(ioDispatcher) {
            runSuspendCatching {
                val identity = currentIdentity() ?: throw PaykitPaymentRequestError.RequestUnavailable
                if (!PubkyPublicKeyFormat.matches(identity, payerIdentity)) {
                    throw PaykitPaymentRequestError.RequestUnavailable
                }
                operationMutex.withLock {
                    check(
                        loadProofs().any {
                            it.isStartedFor(payerIdentity, request.id) && it.kind == PaykitPaymentProofKind.Onchain
                        }
                    )
                }
            }
        }

    /** Authorize a successor against the existing payer proof without preparing or consuming private context again. */
    suspend fun authorizeOnchainRecovery(
        request: PaykitPaymentRequest,
        attempt: OnchainSendAttempt
    ): Result<Instant?> = withContext(
        ioDispatcher
    ) {
        runSuspendCatching {
            val current = lightningRepo.currentOnchainSendAttempt()
            operationMutex.withLock {
                val identity = currentIdentity() ?: throw PaykitPaymentRequestError.RequestUnavailable
                if (current != attempt || !attempt.isUnresolved) {
                    throw PaykitPaymentRequestError.OperationInProgress
                }
                if (attempt.originalInputs.isNullOrEmpty() || attempt.candidateTxids.isEmpty()) {
                    throw PaykitPaymentRequestError.OperationInProgress
                }
                if (attempt.walletId != WalletScope.default || attempt.payerIdentity == null ||
                    !PubkyPublicKeyFormat.matches(identity, attempt.payerIdentity)
                ) {
                    throw PaykitPaymentRequestError.OperationInProgress
                }
                val proof = loadProofs().singleOrNull {
                    PubkyPublicKeyFormat.matches(it.identity, identity) && it.matchesOriginalShopAttempt(attempt)
                } ?: throw PaykitPaymentRequestError.RequestUnavailable
                if (proof.requestId != request.id) throw PaykitPaymentRequestError.RequestUnavailable
                val payment = proof.onchainPaymentTerms(request)
                if (proof.proofData != null || proof.onchainAcceptanceVerified) {
                    throw PaykitPaymentRequestError.OperationInProgress
                }
                request.submissionDeadline(payment)
            }
        }
    }

    /**
     * The request an on-chain payment with these [txids] was made for, and the identity that paid it. Null when it was
     * for none. A proof that waits for its delivery is stored here, a delivered one is in the SDK's records.
     */
    suspend fun requestOfOnchainPayment(txids: List<String>): Result<Pair<PaykitPaymentRequestId, String>?> =
        withContext(ioDispatcher) {
            runSuspendCatching {
                val stored = operationMutex.withLock { loadProofs() }
                    .firstOrNull { it.kind == PaykitPaymentProofKind.Onchain && it.namesOneOf(txids) }
                if (stored != null) return@runSuspendCatching stored.requestId to stored.identity
                val identity = currentIdentity() ?: return@runSuspendCatching null
                paykitSdkService.paymentRequests().filter { it.localRole == PaymentRequestLocalRole.PAYER }
                    .firstNotNullOfOrNull { record ->
                        record.paymentProofs.firstOrNull { it.names(txids) }?.let { proof ->
                            val period = proof.billingPeriod?.let { Instant.parse(it.startsAt).toString() }
                            PaykitPaymentRequestId(record.paymentRequestId, record.counterparty, period) to identity
                        }
                    }
            }
        }

    /**
     * Allows sending a closed [payment] of [request] again and returns until when. A proof has to name one of its
     * transactions, and none of the same request and billing period may name anything else. A proof that waits for
     * its delivery is stored here; once the SDK took it, only the SDK's record of the request has it.
     */
    suspend fun authorizeClosedOnchainPayment(
        request: PaykitPaymentRequest,
        payment: OnchainSendAgain,
    ): Result<Instant?> = withContext(ioDispatcher) {
        runSuspendCatching {
            val identity = currentIdentity()
            if (identity == null || !PubkyPublicKeyFormat.matches(identity, payment.payerIdentity)) {
                throw PaykitPaymentRequestError.RequestUnavailable
            }
            // The stored ones first: a proof is in the record before it leaves the store
            val stored = operationMutex.withLock { loadProofs() }.filter { it.requestId == request.id && it.isUsed }
            val record = paykitSdkService.paymentRequests().firstOrNull {
                it.localRole == PaymentRequestLocalRole.PAYER && it.paymentRequestId == request.paymentRequestId &&
                    PubkyPublicKeyFormat.matches(it.counterparty, request.counterparty)
            } ?: throw PaykitPaymentRequestError.RequestUnavailable
            val delivered = record.paymentProofs.filter { it.billingPeriod.matches(request.billingPeriod) }
            val isOfPayment = stored.all { it.isOf(payment, identity) } && delivered.all { it.names(payment.txids) }
            if (!isOfPayment) throw PaykitPaymentRequestError.RequestUnavailable
            // Another payment of the request is saved before its proof is started. Read last, to miss none
            val open = lightningRepo.currentOnchainSendAttempt()?.takeIf { it.requestId == request.id }
            if (open != null && payment.txids.none { it.equals(open.txid, ignoreCase = true) }) {
                throw PaykitPaymentRequestError.OperationInProgress
            }
            val terms = stored.map { it.paymentEndpointIdentifier to it.conversionQuoteId } +
                delivered.map { it.paymentEndpointIdentifier to it.conversionQuoteId }
            val (endpoint, quoteId) = terms.firstOrNull() ?: throw PaykitPaymentRequestError.RequestUnavailable
            request.submissionDeadline(onchainPaymentTerms(request, endpoint, quoteId, payment.amountSats))
        }
    }

    private val PendingPaykitPaymentProof.isUsed: Boolean
        get() = paymentStarted || paymentIdentifier != null || proofData != null

    private fun PendingPaykitPaymentProof.isOf(payment: OnchainSendAgain, payer: String): Boolean =
        kind == PaykitPaymentProofKind.Onchain && namesOneOf(payment.txids) &&
            PubkyPublicKeyFormat.matches(identity, payer) && onchainWalletId == WalletScope.default &&
            onchainAddress?.let { sameOnchainAddress(it, payment.address) } == true

    private fun PaymentProofRecord.names(txids: List<String>): Boolean {
        val values = proof.exportText().proofValues()
        return txids.any { values == proofJson(PaykitPaymentProofKind.Onchain, it.lowercase()).proofValues() }
    }

    /**
     * Whether the request behind an unresolved Shop payment can no longer be paid: the payee ended it, or its
     * deadline passed. A record that is gone counts as ended; one that carries a proof ends by its state or its
     * deadline; one that needs recovery, or a request without a payer, never counts as ended.
     */
    suspend fun onchainRequestHasEnded(attempt: OnchainSendAttempt): Boolean = withContext(ioDispatcher) {
        // Blocktank no longer sells channels, so its order has always ended.
        if (attempt.isBlocktankFunding) return@withContext attempt.canBeAbandoned
        if (attempt.mayFundSparkExit) return@withContext sparkExitFundingHasEnded(attempt)
        val identity = currentIdentity()?.takeIf { PubkyPublicKeyFormat.matches(it, attempt.payerIdentity) }
        val record = attempt.takeIf { it.canBeAbandoned && identity != null }?.let { payerRecord(it) }
        val periodStartsAt = attempt.requestId?.billingPeriodStartsAt
        when {
            identity != null && attempt.canBeAbandoned && attempt.releaseApproved -> true
            identity == null -> false
            // A request whose record is gone can no longer be paid. A cancel cannot lose or double money: it is
            // built only once no transaction of the attempt reached the network.
            record == null -> attempt.canBeAbandoned
            periodStartsAt != null -> recurringPeriodHasEnded(record, attempt, periodStartsAt)
            // A record that carries a proof ends like any other, by its state or its deadline.
            else -> oneTimeRequestHasEnded(record, identity)
        }
    }

    /**
     * Whether [attempt] pays a Spark exit's funding address, current or earlier, or the exit cannot be read: Payment
     * Pending pays it again only while the exit still asks for it, and offers its release once the exit no longer does.
     */
    suspend fun isSparkExitFunding(attempt: OnchainSendAttempt): Boolean = withContext(ioDispatcher) {
        if (!attempt.mayFundSparkExit) return@withContext false
        // An approved release is finished from here, even once the exit's record is gone.
        if (attempt.releaseApproved) return@withContext true
        val exit = sparkExit(attempt) ?: return@withContext true
        SparkExitFundingRelease.isExitFunding(attempt, exit)
    }

    private fun sparkExitFundingHasEnded(attempt: OnchainSendAttempt): Boolean {
        val exit = sparkExit(attempt)?.takeIf { attempt.canBeAbandoned } ?: return false
        if (attempt.releaseApproved) return !SparkExitFundingRelease.isAdopted(attempt, exit)
        return SparkExitFundingRelease.exitNoLongerNeeds(attempt, exit)
    }

    private suspend fun payerRecord(attempt: OnchainSendAttempt): PaymentRequestRecord? {
        val requestId = attempt.requestId ?: return null
        return paykitSdkService.paymentRequests().firstOrNull {
            it.localRole == PaymentRequestLocalRole.PAYER && it.paymentRequestId == requestId.paymentRequestId &&
                PubkyPublicKeyFormat.matches(it.counterparty, requestId.counterparty)
        }
    }

    private suspend fun oneTimeRequestHasEnded(record: PaymentRequestRecord, identity: String): Boolean =
        when (record.state) {
            PaymentRequestLifecycleState.PROPOSAL_EXPIRED,
            PaymentRequestLifecycleState.REJECTED,
            PaymentRequestLifecycleState.CANCELED -> true
            PaymentRequestLifecycleState.PROPOSED,
            PaymentRequestLifecycleState.ACCEPTED -> {
                val now = Clock.System.now()
                val request = runCatching { record.toPaykitPaymentRequestHistory(now) }.getOrNull()
                request != null && (request.isExpired(now) || quoteDeadlinePassed(request, identity, now))
            }
            else -> false
        }

    private suspend fun recurringPeriodHasEnded(
        record: PaymentRequestRecord,
        attempt: OnchainSendAttempt,
        periodStartsAt: String,
    ): Boolean {
        if (record.paymentProofs.any { it.billingPeriod?.startsAt == periodStartsAt }) return false
        return when (record.state) {
            PaymentRequestLifecycleState.CANCELED,
            PaymentRequestLifecycleState.REJECTED -> true
            PaymentRequestLifecycleState.ACTIVE_RECURRING -> activeRecurringPeriodPassed(record, attempt)
            else -> false
        }
    }

    private suspend fun activeRecurringPeriodPassed(
        record: PaymentRequestRecord,
        attempt: OnchainSendAttempt,
    ): Boolean {
        val now = Clock.System.now()
        val subscription = runCatching { record.toPaykitSubscription() }.getOrNull() ?: return false
        val period = operationMutex.withLock {
            loadProofs().lastOrNull {
                it.kind == PaykitPaymentProofKind.Onchain && it.requestId == attempt.requestId &&
                    PubkyPublicKeyFormat.matches(it.identity, attempt.payerIdentity)
            }?.billingPeriod
        }
        val deadline = period?.let { runCatching { subscription.pricing.paymentDeadline(it) }.getOrNull() }
        val request = period?.let {
            runCatching { subscription.requestsThrough(now, it.startsAt) }.getOrNull()
                ?.firstOrNull { request -> request.billingPeriod?.startsAt == it.startsAt }
        }
        val identity = requireNotNull(attempt.payerIdentity)
        return subscription.isExpired(now) || deadline?.let { now > it } == true ||
            (request != null && quoteDeadlinePassed(request, identity, now))
    }

    private suspend fun removeOriginalShopProofs(attempt: OnchainSendAttempt): Boolean = operationMutex.withLock {
        val proofs = loadProofs()
        val original = proofs.filter {
            it.kind == PaykitPaymentProofKind.Onchain && it.requestId == attempt.requestId &&
                PubkyPublicKeyFormat.matches(it.identity, requireNotNull(attempt.payerIdentity))
        }
        val safe = original.all { proof ->
            val identifier = proof.paymentIdentifier
            val isCandidate = identifier == null ||
                attempt.candidateTxids.any { it.equals(identifier, ignoreCase = true) }
            proof.onchainWalletId == attempt.walletId && proof.proofData == null &&
                !proof.onchainAcceptanceVerified && isCandidate
        }
        if (!safe) return@withLock false
        for (proof in original) releaseDeniedPrivateConsumption(proof)
        if (original.isNotEmpty()) persist(proofs - original.toSet())
        true
    }

    private suspend fun quoteDeadlinePassed(request: PaykitPaymentRequest, identity: String, now: Instant): Boolean {
        val proof = operationMutex.withLock {
            loadProofs().lastOrNull {
                it.kind == PaykitPaymentProofKind.Onchain && it.requestId == request.id &&
                    PubkyPublicKeyFormat.matches(it.identity, identity)
            }
        }
        val quoteId = proof?.conversionQuoteId ?: return false
        val method = MethodId.entries.firstOrNull { it.rawValue == proof.paymentEndpointIdentifier && it.isOnchain }
            ?: return false
        val payment = runCatching { request.payment(method, now, quoteId) }.getOrNull() ?: return false
        return request.submissionDeadline(payment)?.let { now > it } == true
    }

    /**
     * Whether a confirmed transaction that is none of [attempt]'s own spent one of its coins without paying its
     * address, or a coin all of them spend is gone for good, so that none of its transactions can confirm. For every
     * kind of send. False when nothing proves it: a coin that is only missing from the spendable coins does not.
     */
    suspend fun isSpentWithoutPayment(attempt: OnchainSendAttempt): Boolean = withContext(ioDispatcher) {
        if (!attempt.isUnresolved || attempt.originalInputs.isNullOrEmpty()) return@withContext false
        val spender = lightningRepo.confirmedOnchainSpender(attempt)
            ?: return@withContext lightningRepo.isOnchainCoinGone(attempt)
        spender.paidSats(attempt.address) == null
    }

    /**
     * Cancels an unresolved payment. A confirmed transaction that spent one of its coins decides first: one that
     * pays the address is the payment, which is settled and never cancelled; one that does not ends the attempt
     * without a transaction, for every kind of send, and so does a coin that is gone for good. Otherwise the request
     * must have ended and [wallet] must show that none of the attempt's transactions reached the mempool or the chain;
     * then its coins are sent back to the wallet. The original proof is removed so the request stays unpaid.
     *
     * When a coin is missing, the coins that are left are sent back, see [cancelWithRemainingCoins].
     */
    suspend fun abandonUnbroadcastOnchainPayment(
        attempt: OnchainSendAttempt,
        wallet: OnchainSendWallet,
        approveRelease: suspend (OnchainPreparedReceipt) -> Unit,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            val spender = lightningRepo.confirmedOnchainSpender(attempt)
            if (spender != null) {
                if (spender.paidSats(attempt.address) == null) return@runSuspendCatching finishSpentElsewhere(attempt)
                lightningRepo.settleOnchainSend()
                throw OnchainSendAbandonRefusedError(requestOpen = false)
            }
            if (attempt.isUnresolved && lightningRepo.isOnchainCoinGone(attempt)) {
                return@runSuspendCatching finishSpentElsewhere(attempt)
            }
            if (isCancelWaiting(attempt, wallet)) throw OnchainSendAbandonPendingError()
            if (canCancelWithRemainingCoins(attempt)) {
                return@runSuspendCatching OnchainSendWork.run {
                    cancelWithRemainingCoins(attempt, wallet, approveRelease)
                }
            }
            if (!onchainRequestHasEnded(attempt)) throw OnchainSendAbandonRefusedError(requestOpen = true)
            // The cancel is work on the attempt: until it ends, nothing the wallet tells is written, so the
            // transaction it replaces is never taken for the payment.
            OnchainSendWork.run { releaseCoins(attempt, wallet, approveRelease) }
        }.also { result ->
            // Once the work is over the wallet's events can be written. Null when the coins were spent elsewhere.
            if (result.isSuccess || result.exceptionOrNull() is OnchainSendAbandonPendingError) {
                lightningRepo.tellWalletOfCancel()
            }
        }
    }

    /** Whether the coins that are left can cancel [attempt], see [LightningRepo.canCancelWithRemainingCoins]. */
    suspend fun canCancelWithRemainingCoins(attempt: OnchainSendAttempt): Boolean = withContext(ioDispatcher) {
        attempt.canCancelWithRemainingCoins &&
            runSuspendCatching { lightningRepo.canCancelWithRemainingCoins(attempt) }.getOrDefault(false)
    }

    /** Whether a cancel with the coins that were left is out and not in a block yet, so either payment can win. */
    suspend fun isCancelWaiting(attempt: OnchainSendAttempt, wallet: OnchainSendWallet): Boolean =
        withContext(ioDispatcher) { wallet.isReleaseWaiting(attempt) }

    /**
     * Ends the open attempt once its cancel with the remaining coins is in a block, or another transaction that does
     * not pay its address is. Asked after each sync. Any other attempt is left to the user.
     */
    suspend fun endConfirmedCancel(): Boolean = withContext(ioDispatcher) {
        val attempt = lightningRepo.currentOnchainSendAttempt()?.takeIf { it.releaseWaitsForBlock }
        if (attempt == null || !isSpentWithoutPayment(attempt)) return@withContext false
        finishSpentElsewhere(attempt)
        true
    }

    /**
     * Sends the coins that are left back to the wallet, for a payment of any kind, also while its request is open. The
     * attempt and its proof stay until this cancel or the payment is in a block: a node that kept a version can still
     * mine it, and a request without its proof could be paid a second time before that.
     */
    private suspend fun cancelWithRemainingCoins(
        attempt: OnchainSendAttempt,
        wallet: OnchainSendWallet,
        approveRelease: suspend (OnchainPreparedReceipt) -> Unit,
    ) {
        if (!lightningRepo.canCancelWithRemainingCoins(attempt, syncsFirst = true)) {
            throw OnchainSendAbandonRefusedError(requestOpen = false)
        }
        val prepared = wallet.prepareCancelWithRemainingCoins(attempt)
        val outcome = try {
            check(releaseOutbids(prepared.receipt, attempt))
            approveRelease(prepared.receipt)
            val recorded = lightningRepo.recordOnchainRelease(attempt, prepared.receipt.txid, waitsForBlock = true)
                ?: throw OnchainSendBlockedError(attempt)
            broadcastRelease(prepared, recorded)
        } finally {
            prepared.release()
        }
        when (outcome) {
            is OnchainSendOutcome.Accepted -> Unit
            is OnchainSendOutcome.Rejected -> throw OnchainSendAbandonRefusedError(requestOpen = false)
            is OnchainSendOutcome.Unknown -> throw OnchainSendAbandonPendingError()
        }
    }

    /** Nothing waits for a cancel that was not sent, so its record goes. */
    private suspend fun broadcastRelease(
        prepared: PreparedOnchainSend,
        recorded: OnchainSendAttempt,
    ): OnchainSendOutcome = runSuspendCatching { prepared.broadcast() }
        .onSuccess { if (it is OnchainSendOutcome.Rejected) lightningRepo.forgetOnchainRelease(recorded) }
        .onFailure { if (it is PreparedOnchainSendRefused) lightningRepo.forgetOnchainRelease(recorded) }
        .getOrThrow()

    private suspend fun releaseCoins(
        attempt: OnchainSendAttempt,
        wallet: OnchainSendWallet,
        approveRelease: suspend (OnchainPreparedReceipt) -> Unit,
    ) {
        val pendingRelease = attempt.releaseTxid.takeUnless { attempt.releaseWaitsForBlock }
        if (pendingRelease != null &&
            wallet.broadcastStatus(listOf(pendingRelease)) is OnchainBroadcastStatus.Accepted
        ) {
            return finishRelease(attempt)
        }
        if (!wallet.candidatesNeverReachedNetwork(attempt)) {
            throw OnchainSendAbandonRefusedError(requestOpen = false)
        }
        // Approve before anything changes, so a cancel cut short after the proof is removed can still finish.
        val approved = if (attempt.releaseApproved) attempt else lightningRepo.approveOnchainRelease(attempt)
        approved ?: throw OnchainSendBlockedError(attempt)
        val prepared = wallet.prepareCancel(approved)
        val outcome = try {
            // Every original coin a cancel spends is one no candidate can spend; it must pay more than each.
            check(releaseOutbids(prepared.receipt, approved))
            approveRelease(prepared.receipt)
            val recorded = lightningRepo.recordOnchainRelease(approved, prepared.receipt.txid)
                ?: throw OnchainSendBlockedError(attempt)
            recorded to prepared.broadcast()
        } finally {
            // Frees the coins on every exit that sent nothing. It does nothing once the cancel was handed over.
            prepared.release()
        }
        when (outcome.second) {
            is OnchainSendOutcome.Accepted -> finishRelease(outcome.first)
            // A conflicting candidate may be in a mempool; keep the guard until a sync resolves it.
            is OnchainSendOutcome.Rejected -> throw OnchainSendAbandonRefusedError(requestOpen = false)
            is OnchainSendOutcome.Unknown -> throw OnchainSendAbandonPendingError()
        }
    }

    /**
     * Ends an attempt whose coin another confirmed transaction spent, without a transaction and without a fee. The
     * request's started proof is removed when there is one; an attempt without a payer has none to remove.
     */
    private suspend fun finishSpentElsewhere(attempt: OnchainSendAttempt) {
        val requestId = attempt.requestId
        val hasPayer = requestId != null && !attempt.payerIdentity.isNullOrBlank()
        if (requestId != null && hasPayer) {
            allowanceExecutor.get().onchainSendReleased(attempt.payerIdentity, requestId)
        }
        val removeOriginalProof: suspend (OnchainSendAttempt) -> Boolean =
            { if (hasPayer) removeOriginalShopProofs(it) else true }
        if (!lightningRepo.closeOnchainSendSpentElsewhere(attempt, removeOriginalProof)) {
            throw OnchainSendBlockedError(attempt)
        }
        Logger.info("Ended on-chain payment: another transaction spent its coins", context = TAG)
    }

    /** Removes the original proof, then the attempt, once its release reached the network. */
    private suspend fun finishRelease(attempt: OnchainSendAttempt) {
        // The release removes what allowance recovery reads, so the request's ledger attempt is failed first; a
        // failure leaves the release unfinished, to be finished again later.
        attempt.requestId?.let { allowanceExecutor.get().onchainSendReleased(attempt.payerIdentity, it) }
        val removeOriginalProof: suspend (OnchainSendAttempt) -> Boolean =
            { if (it.isBlocktankFunding || it.mayFundSparkExit) true else removeOriginalShopProofs(it) }
        if (!lightningRepo.abandonUnbroadcastOnchainSend(attempt, removeOriginalProof)) {
            throw OnchainSendBlockedError(attempt)
        }
        Logger.info(
            "Released on-chain payment after its request ended",
            context = TAG,
        )
    }

    suspend fun completeRecoveredOnchainPayment(request: PaykitPaymentRequest, attempt: OnchainSendAttempt): Boolean =
        withContext(ioDispatcher) {
            val proof = operationMutex.withLock {
                loadProofs().singleOrNull { it.matchesOriginalShopAttempt(attempt) }
            } ?: return@withContext false
            val txid = attempt.txid ?: return@withContext false
            completeOnchainPayment(request, txid, proof.paymentEndpointIdentifier, proof.paymentAppId)
        }

    /** Whether a verified on-chain proof of [txid] is held for [requestId], here or already queued in the SDK. */
    suspend fun hasVerifiedOnchainProof(requestId: PaykitPaymentRequestId, txid: String): Boolean =
        withContext(ioDispatcher) {
            val held = operationMutex.withLock {
                loadProofs().any {
                    it.requestId == requestId && it.kind == PaykitPaymentProofKind.Onchain &&
                        it.onchainAcceptanceVerified == true && it.proofData.equals(txid, ignoreCase = true)
                }
            }
            val expected = proofJson(PaykitPaymentProofKind.Onchain, txid.lowercase()).proofValues()
            held || paykitSdkService.paymentRequests().any { record ->
                record.paymentRequestId == requestId.paymentRequestId &&
                    PubkyPublicKeyFormat.matches(record.counterparty, requestId.counterparty) &&
                    record.paymentProofs.any { it.proof.exportText().proofValues() == expected }
            }
        }

    @Suppress("CyclomaticComplexMethod")
    suspend fun completeOnchainPayment(
        request: PaykitPaymentRequest,
        txid: String,
        paymentEndpointIdentifier: String,
        paymentAppId: String,
        acceptedOutcome: OnchainSendOutcome.Accepted? = null,
        conversionQuoteId: String? = null,
    ): Boolean = withContext(ioDispatcher) {
        if (!txid.isHex(HASH_BYTE_COUNT)) {
            Logger.warn("Ignored a Paykit on-chain proof with an invalid transaction id", context = TAG)
            return@withContext false
        }

        val identity = currentIdentity() ?: return@withContext false
        if (acceptedOutcome != null && !acceptedOutcome.txid.equals(txid, ignoreCase = true)) return@withContext false
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }
            .getOrElse { return@withContext false }
        val hasCandidateFamily = attempt?.candidateTxids?.isNotEmpty() == true
        fun hasPositiveEvidence(proof: PendingPaykitPaymentProof): Boolean =
            if (hasCandidateFamily) {
                attempt.matchesPositiveShopProof(proof) && attempt.txid.equals(txid, ignoreCase = true)
            } else {
                acceptedOutcome != null ||
                    (attempt.matchesPositiveShopProof(proof) && attempt?.txid.equals(txid, ignoreCase = true))
            }
        val fallbackProof = if (hasCandidateFamily) {
            null
        } else {
            runSuspendCatching {
                pendingProof(request, paymentEndpointIdentifier, paymentAppId, PaykitPaymentProofKind.Onchain)
            }.getOrNull()
        }
        // Admission acquires attempt-store then proof mutex; never acquire the store while holding this mutex.
        val original = runSuspendCatching {
            operationMutex.withLock {
                loadProofs().lastOrNull {
                    PubkyPublicKeyFormat.matches(it.identity, identity) && it.requestId == request.id &&
                        it.paymentAppId == paymentAppId &&
                        it.paymentEndpointIdentifier == paymentEndpointIdentifier &&
                        it.kind == PaykitPaymentProofKind.Onchain && it.paymentStarted && it.proofData == null &&
                        (
                            it.paymentIdentifier == null ||
                                (hasCandidateFamily && it.matchesOriginalShopAttempt(requireNotNull(attempt)))
                            )
                }
            }
        }.getOrNull()
        if (original == null && hasCandidateFamily) return@withContext false
        val evidenceProof = original ?: fallbackProof ?: return@withContext false
        if (!hasPositiveEvidence(evidenceProof)) return@withContext false
        if (runSuspendCatching { lightningRepo.finishAcceptedShopActivity(request.id, txid) }.isFailure) {
            return@withContext false
        }
        val completed = operationMutex.withLock {
            val completion = runSuspendCatching {
                val proofs = loadProofs().toMutableList()
                val index = proofs.indexOfLast {
                    PubkyPublicKeyFormat.matches(it.identity, identity) &&
                        it.requestId == request.id && it.paymentAppId == paymentAppId &&
                        it.paymentEndpointIdentifier == paymentEndpointIdentifier &&
                        it.kind == PaykitPaymentProofKind.Onchain &&
                        it.paymentStarted &&
                        (
                            it.paymentIdentifier == null ||
                                (hasCandidateFamily && it.matchesOriginalShopAttempt(requireNotNull(attempt)))
                            ) &&
                        it.proofData == null
                }
                if (hasCandidateFamily && index < 0) return@runSuspendCatching false
                if (original != null && (index < 0 || proofs[index] != original)) return@runSuspendCatching false
                val originalProof = if (index >= 0) proofs[index] else fallbackProof
                if (originalProof == null || !hasPositiveEvidence(originalProof)) return@runSuspendCatching false
                val proof = if (index >= 0) {
                    proofs[index].copy(
                        paymentIdentifier = txid.lowercase(),
                        proofData = txid.lowercase(),
                        onchainAcceptanceVerified = true,
                    )
                } else {
                    pendingOnchainProof(request, paymentEndpointIdentifier, paymentAppId, conversionQuoteId).copy(
                        paymentStarted = true,
                        paymentIdentifier = txid.lowercase(),
                        proofData = txid.lowercase(),
                        onchainAcceptanceVerified = true,
                    )
                }
                if (!hasPositiveEvidence(proof)) return@runSuspendCatching false
                if (index >= 0) proofs[index] = proof else proofs += proof
                val retained = persistAndSubmit(listOf(proof), proofs, awaitDelivery = false)
                if (retained) publishOnchainResolution(proof, txid)
                retained
            }
            completion.onFailure {
                Logger.warn(
                    "Failed to load a Paykit on-chain payment proof; attempting immediate delivery",
                    it,
                    context = TAG,
                )
            }
            val canAttemptFallback = completion.isFailure && !hasCandidateFamily
            if (canAttemptFallback && fallbackProof != null && hasPositiveEvidence(fallbackProof)) {
                val proof = fallbackProof.copy(
                    paymentStarted = true,
                    paymentIdentifier = txid.lowercase(),
                    proofData = txid.lowercase(),
                    onchainAcceptanceVerified = true,
                )
                val delivered = runSuspendCatching { submitReady(proof) }
                    .onFailure { Logger.warn("Failed to complete a Paykit on-chain payment proof", it, context = TAG) }
                    .getOrDefault(false)
                if (delivered) publishOnchainResolution(proof, txid)
                delivered
            } else {
                completion.getOrDefault(false)
            }
        }
        if (completed) {
            runSuspendCatching { lightningRepo.completeAcceptedShopFollowup(request.id, txid) }
                .onFailure { Logger.warn("Failed to finish accepted Shop send locally", it, context = TAG) }
        }
        completed
    }

    /**
     * Clears the Lightning proofs of [paymentHash], only those of [requestId] when given, so a request that sent
     * nothing leaves another request's proof of the same invoice.
     */
    suspend fun failLightningPayment(paymentHash: String, requestId: PaykitPaymentRequestId? = null) = removeProofs {
        it.kind == PaykitPaymentProofKind.Lightning &&
            it.paymentIdentifier.equals(paymentHash, ignoreCase = true) &&
            (requestId == null || it.requestId == requestId)
    }

    /** Clears the proofs as above when [submissionError] proves the payment never left; returns whether it did. */
    suspend fun failLightningPayment(
        paymentHash: String,
        submissionError: Throwable,
        requestId: PaykitPaymentRequestId? = null,
    ): Boolean {
        if (!submissionSentNothing(submissionError)) return false
        failLightningPayment(paymentHash, requestId)
        return true
    }

    /** Whether [submissionError] proves the payment never left. */
    fun submissionSentNothing(submissionError: Throwable): Boolean {
        val error = generateSequence(submissionError) { it.cause }
            .firstOrNull {
                it is ServiceError.PaymentDeadlineExpired || it is SparkError.SendRefused ||
                    it is ServiceError.PaymentStoppedAtSubmission || it is PaymentAbortedBeforeSend
            }
            ?: submissionError.asNodeException() ?: submissionError
        return when (error) {
            is SparkError.SendRefused,
            is ServiceError.PaymentStoppedAtSubmission,
            is PaymentAbortedBeforeSend,
            is NodeNotRunningError,
            is NodeRunTimeoutError,
            is ServiceError.NodeNotSetup,
            is ServiceError.NodeNotStarted,
            is ServiceError.PaymentDeadlineExpired,
            is NodeException.NotRunning,
            is NodeException.InvalidInvoice,
            is NodeException.InvalidAmount,
            is NodeException.PaymentSendingFailed -> true
            else -> false
        }
    }

    suspend fun retainHardwareOnchainCandidate(
        requestId: PaykitPaymentRequestId,
        walletId: String,
        txid: String,
        identity: String?,
        address: String,
        amountSats: ULong,
        signedTx: HwFundingSignedTx? = null,
    ): Boolean = withContext(ioDispatcher) {
        if (walletId == WalletScope.default || !txid.isHex(HASH_BYTE_COUNT)) return@withContext false
        if (signedTx != null &&
            runCatching { SignedTransactionId.fromHex(signedTx.serializedTx) }
                .getOrNull()?.equals(txid, true) != true
        ) {
            return@withContext false
        }
        val originalIdentity = identity?.let(PubkyPublicKeyFormat::normalized) ?: return@withContext false
        operationMutex.withLock {
            if (!PubkyPublicKeyFormat.matches(currentIdentity(), originalIdentity)) return@withLock false
            val proofs = loadProofs()
            val original = proofs.singleOrNull {
                PubkyPublicKeyFormat.matches(it.identity, originalIdentity) &&
                    it.requestId == requestId &&
                    it.onchainWalletId == walletId &&
                    it.kind == PaykitPaymentProofKind.Onchain &&
                    it.paymentStarted &&
                    !it.hardwareDispatchDenied &&
                    it.onchainAddress == address &&
                    it.onchainAmountSats == amountSats &&
                    it.proofData == null &&
                    !it.onchainAcceptanceVerified &&
                    (it.paymentIdentifier == null || it.paymentIdentifier.equals(txid, true)) &&
                    (it.hardwareSignedTransaction == null || it.hardwareSignedTransaction == signedTx?.serializedTx)
            } ?: return@withLock false
            // Lookup identity only: never acceptance, a Sent activity, or a delivered proof.
            persist(
                proofs.map {
                    if (it == original) {
                        it.copy(
                            paymentIdentifier = txid.lowercase(),
                            hardwareSignedTransaction = signedTx?.serializedTx ?: it.hardwareSignedTransaction,
                            hardwareMiningFeeSats = signedTx?.miningFeeSats ?: it.hardwareMiningFeeSats,
                            hardwareFeeRate = signedTx?.feeRate ?: it.hardwareFeeRate,
                            hardwareTotalSpent = signedTx?.totalSpent ?: it.hardwareTotalSpent
                        )
                    } else {
                        it
                    }
                }
            )
            true
        }
    }

    suspend fun markHardwareOnchainDispatch(
        requestId: PaykitPaymentRequestId,
        walletId: String,
        txid: String,
        identity: String?,
        address: String,
        amountSats: ULong,
    ): Boolean = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (!PubkyPublicKeyFormat.matches(currentIdentity(), identity)) return@withLock false
            val proofs = loadProofs()
            val original = proofs.singleOrNull {
                PubkyPublicKeyFormat.matches(it.identity, identity) && it.requestId == requestId &&
                    it.onchainWalletId == walletId && it.kind == PaykitPaymentProofKind.Onchain &&
                    it.paymentStarted && !it.hardwareDispatchDenied && !it.onchainAcceptanceVerified &&
                    it.proofData == null && it.paymentIdentifier.equals(txid, true) &&
                    it.onchainAddress == address && it.onchainAmountSats == amountSats &&
                    it.retainedSignedHardwareReceipt() != null
            } ?: return@withLock false
            persist(
                proofs.map {
                    if (it == original) {
                        it.copy(hardwareDispatchAttempted = true, hardwareRefusedForNavigation = false)
                    } else {
                        it
                    }
                }
            )
            true
        }
    }

    // All captured payment fields are required to keep this hint bound to the original signed receipt.
    suspend fun markHardwareRefusedForNavigation(
        requestId: PaykitPaymentRequestId,
        walletId: String,
        txid: String,
        identity: String?,
        address: String,
        amountSats: ULong,
    ): Boolean = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (!PubkyPublicKeyFormat.matches(currentIdentity(), identity)) return@withLock false
            val proofs = loadProofs()
            val original = proofs.singleOrNull {
                PubkyPublicKeyFormat.matches(it.identity, identity) && it.requestId == requestId &&
                    it.onchainWalletId == walletId && it.kind == PaykitPaymentProofKind.Onchain &&
                    it.paymentStarted && it.hardwareDispatchAttempted == true &&
                    !it.hardwareDispatchDenied && !it.onchainAcceptanceVerified && it.proofData == null &&
                    it.paymentIdentifier.equals(txid, true) && it.onchainAddress == address &&
                    it.onchainAmountSats == amountSats && it.retainedSignedHardwareReceipt() != null
            } ?: return@withLock false
            persist(proofs.map { if (it == original) it.copy(hardwareRefusedForNavigation = true) else it })
            true
        }
    }

    suspend fun hasRetainedHardwareOnchainPayment(walletId: String): Boolean = withContext(ioDispatcher) {
        operationMutex.withLock {
            loadProofs().any {
                it.onchainWalletId == walletId && walletId != WalletScope.default &&
                    it.kind == PaykitPaymentProofKind.Onchain && it.paymentStarted &&
                    !it.onchainAcceptanceVerified && it.proofData == null &&
                    it.retainedSignedHardwareReceipt() != null
            }
        }
    }

    suspend fun retainedHardwareOnchainRequest(request: PaykitPaymentRequest): PendingPaykitPaymentProof? =
        withContext(ioDispatcher) {
            operationMutex.withLock {
                if (loadProofs().none { it.requestId == request.id && it.hardwareSignedTransaction != null }) {
                    return@withLock null
                }
                val identity = currentIdentity() ?: return@withLock null
                loadProofs().singleOrNull {
                    it.isReopenableHardwareReceipt(identity) && it.matchesHardwareRetryRequest(request)
                }
            }
        }

    suspend fun retainedHardwareOnchainPayment(
        requestId: PaykitPaymentRequestId,
        walletId: String,
        identity: String?,
        address: String,
        amountSats: ULong,
    ): RetainedHardwareOnchainPayment? = withContext(ioDispatcher) {
        operationMutex.withLock {
            if (!PubkyPublicKeyFormat.matches(currentIdentity(), identity)) return@withLock null
            val proof = loadProofs().singleOrNull {
                PubkyPublicKeyFormat.matches(it.identity, identity) &&
                    it.requestId == requestId &&
                    it.onchainWalletId == walletId &&
                    walletId != WalletScope.default &&
                    it.kind == PaykitPaymentProofKind.Onchain &&
                    it.paymentStarted &&
                    !it.hardwareDispatchDenied &&
                    !it.onchainAcceptanceVerified &&
                    it.proofData == null &&
                    it.onchainAddress == address &&
                    it.onchainAmountSats == amountSats
            } ?: return@withLock null
            proof.retainedSignedHardwareReceipt()?.let {
                proof.privatePaymentListVersion?.let { version ->
                    val consumption = privatePaykitRepo.get().consumePrivatePaymentList(
                        proof.requestId.counterparty,
                        PrivatePaykitPaymentContext(
                            paymentAppsByEndpoint = mapOf(proof.paymentEndpointIdentifier to proof.paymentAppId),
                            paymentListVersion = version,
                        ),
                    )
                    val error = consumption.exceptionOrNull()
                    if (error != null && error !is PrivatePaykitError.PaymentListAlreadyConsumed) throw error
                }
                RetainedHardwareOnchainPayment(
                    it,
                    proof.hardwareDispatchAttempted != false,
                    proof.hardwareRefusedForNavigation,
                )
            }
        }
    }

    suspend fun clearHardwareOnchainCandidateBeforeDispatch(
        requestId: PaykitPaymentRequestId,
        walletId: String,
        txid: String,
        identity: String?,
        address: String,
        amountSats: ULong,
        hasAttemptedBroadcast: Boolean,
    ): Boolean = withContext(ioDispatcher) {
        if (hasAttemptedBroadcast || walletId == WalletScope.default || !txid.isHex(HASH_BYTE_COUNT)) {
            return@withContext false
        }
        val originalIdentity = identity?.let(PubkyPublicKeyFormat::normalized) ?: return@withContext false
        operationMutex.withLock {
            runSuspendCatching {
                if (!PubkyPublicKeyFormat.matches(currentIdentity(), originalIdentity)) return@runSuspendCatching false
                val proofs = loadProofs()
                val original = proofs.singleOrNull {
                    PubkyPublicKeyFormat.matches(it.identity, originalIdentity) && it.requestId == requestId &&
                        it.onchainWalletId == walletId && it.kind == PaykitPaymentProofKind.Onchain &&
                        it.paymentStarted && it.onchainAddress == address && it.onchainAmountSats == amountSats &&
                        it.paymentIdentifier.equals(txid, true) && it.proofData == null &&
                        !it.onchainAcceptanceVerified
                } ?: return@runSuspendCatching false
                // Only a definite first queued dispatch denial permits the existing preparation cleanup.
                // Keep exact identity and receipt until private cleanup and proof removal both finish.
                persist(proofs.map { if (it == original) it.copy(hardwareDispatchDenied = true) else it })
                true
            }.onFailure { Logger.warn("Failed to clear denied hardware candidate", it, context = TAG) }
                .getOrDefault(false)
        }
    }

    suspend fun completeHardwareOnchainPayment(
        requestId: PaykitPaymentRequestId,
        walletId: String,
        txid: String,
        identity: String? = null,
    ): Boolean = withContext(ioDispatcher) {
        if (walletId == WalletScope.default || !txid.isHex(HASH_BYTE_COUNT)) return@withContext false
        val originalIdentity = identity?.let(PubkyPublicKeyFormat::normalized) ?: return@withContext false
        operationMutex.withLock {
            runSuspendCatching {
                val proofs = loadProofs().toMutableList()
                val index = proofs.indices.singleOrNull { index ->
                    val proof = proofs[index]
                    PubkyPublicKeyFormat.matches(proof.identity, originalIdentity) &&
                        proof.requestId == requestId && proof.onchainWalletId == walletId &&
                        proof.kind == PaykitPaymentProofKind.Onchain && proof.paymentStarted &&
                        !proof.hardwareDispatchDenied
                } ?: return@runSuspendCatching false
                val original = proofs[index]
                if ((original.paymentIdentifier != null && !original.paymentIdentifier.equals(txid, true)) ||
                    (original.proofData != null && !original.proofData.equals(txid, true))
                ) {
                    return@runSuspendCatching false
                }
                // This id identifies the original lookup; it is not yet a payment proof or acceptance evidence.
                val pending = original.copy(paymentIdentifier = txid.lowercase())
                proofs[index] = pending
                persist(proofs)
                reconcileHardwareOnchainProof(pending, awaitDelivery = false)
            }.onFailure {
                Logger.warn(
                    "Failed to retain or observe the original hardware Shop payment",
                    it,
                    context = TAG
                )
            }
                .getOrDefault(false)
        }
    }

    suspend fun failHardwareOnchainPaymentBeforeDispatch(
        request: PaykitPaymentRequest,
        walletId: String,
        identity: String,
        hasAttemptedBroadcast: Boolean,
    ): Boolean = withContext(ioDispatcher) {
        if (hasAttemptedBroadcast || walletId == WalletScope.default) return@withContext false
        val originalIdentity = PubkyPublicKeyFormat.normalized(identity) ?: return@withContext false
        operationMutex.withLock {
            runSuspendCatching {
                if (currentIdentity() != originalIdentity) return@runSuspendCatching false
                val proofs = loadProofs()
                val original = proofs.singleOrNull {
                    val definitelyUnsent = it.paymentIdentifier == null || it.hardwareDispatchDenied ||
                        (it.hardwareDispatchAttempted == false && it.retainedSignedHardwareReceipt() != null)
                    PubkyPublicKeyFormat.matches(it.identity, originalIdentity) && it.requestId == request.id &&
                        it.onchainWalletId == walletId && it.kind == PaykitPaymentProofKind.Onchain &&
                        it.paymentStarted && definitelyUnsent && it.proofData == null && !it.onchainAcceptanceVerified
                } ?: return@runSuspendCatching false
                // Release the captured private version while its proof still makes cleanup retryable.
                releaseDeniedPrivateConsumption(original)
                // Only the caller's definite first-dispatch authorization denial permits this removal.
                persist(proofs - original)
                true
            }.onFailure { Logger.warn("Failed to clear denied hardware preparation", it, context = TAG) }
                .getOrDefault(false)
        }
    }

    suspend fun failOnchainPayment(request: PaykitPaymentRequest) {
        removeRequestProofs(request, releasePrivateBoundary = true) {
            it.kind == PaykitPaymentProofKind.Onchain &&
                it.onchainWalletId == WalletScope.default &&
                it.paymentStarted &&
                it.paymentIdentifier == null &&
                it.proofData == null
        }
    }

    suspend fun cancelPreparation(request: PaykitPaymentRequest) {
        removeRequestProofs(request) {
            !it.paymentStarted &&
                it.paymentIdentifier == null &&
                it.proofData == null
        }
    }

    suspend fun protectedRequestIdsForSubscriptionCancellation(
        identity: String,
        subscriptionId: PaykitSubscriptionId,
    ): Result<Set<PaykitPaymentRequestId>> = withContext(ioDispatcher) {
        runSuspendCatching {
            operationMutex.withLock {
                val proofs = loadProofs()
                val belongsToSubscription: (PendingPaykitPaymentProof) -> Boolean = {
                    PubkyPublicKeyFormat.matches(it.identity, identity) &&
                        it.requestId.billingPeriodStartsAt != null &&
                        it.requestId.paymentRequestId == subscriptionId.paymentRequestId &&
                        it.requestId.counterparty == subscriptionId.counterparty
                }
                val protectedRequestIds = proofs.filter(belongsToSubscription)
                    .filter { it.paymentStarted || it.paymentIdentifier != null || it.proofData != null }
                    .mapTo(mutableSetOf()) { it.requestId }
                val remainingProofs = proofs.filter {
                    !belongsToSubscription(it) ||
                        it.paymentStarted ||
                        it.paymentIdentifier != null ||
                        it.proofData != null
                }
                if (remainingProofs != proofs) persist(remainingProofs)
                protectedRequestIds
            }
        }.onFailure { Logger.warn("Failed to prepare Paykit subscription cancellation", it, context = TAG) }
    }

    private suspend fun releaseInterruptedShopPreparation() {
        runSuspendCatching {
            lightningRepo.releaseInterruptedShopPreparation { attempt ->
                operationMutex.withLock {
                    val proofs = loadProofs()
                    val original = proofs.filter {
                        it.requestId == attempt.requestId &&
                            PubkyPublicKeyFormat.matches(it.identity, requireNotNull(attempt.payerIdentity))
                    }
                    val safe = original.all {
                        it.kind == PaykitPaymentProofKind.Onchain && it.onchainWalletId == attempt.walletId &&
                            it.paymentIdentifier == null && it.proofData == null && !it.onchainAcceptanceVerified &&
                            (
                                !it.paymentStarted ||
                                    (it.onchainAddress == attempt.address && it.onchainAmountSats == attempt.amountSats)
                                )
                    }
                    if (!safe) return@withLock false
                    for (proof in original) releaseDeniedPrivateConsumption(proof)
                    if (original.isNotEmpty()) persist(proofs - original.toSet())
                    true
                }
            }
        }.onFailure { Logger.warn("Failed to clear interrupted Shop preparation", it, context = TAG) }
    }

    private suspend fun releaseDeniedPrivateConsumption(proof: PendingPaykitPaymentProof) {
        val version = proof.privatePaymentListVersion ?: return
        privatePaykitRepo.get().releasePrivatePaymentListVersion(
            proof.requestId.counterparty,
            version,
            proof.previousPrivatePaymentListVersion,
        ).getOrThrow()
    }

    private suspend fun finishDeniedHardwarePreparations(proofs: List<PendingPaykitPaymentProof>) {
        runSuspendCatching {
            operationMutex.withLock {
                if (proofs.none { it.hardwareDispatchDenied }) return@withLock
                val identity = currentIdentity() ?: return@withLock
                val denied = proofs.filter {
                    it.hardwareDispatchDenied && it.onchainWalletId != WalletScope.default &&
                        it.kind == PaykitPaymentProofKind.Onchain && it.paymentStarted &&
                        it.paymentIdentifier?.isHex(HASH_BYTE_COUNT) == true && it.proofData == null &&
                        !it.onchainAcceptanceVerified && PubkyPublicKeyFormat.matches(it.identity, identity)
                }
                for (proof in denied) {
                    if (proof !in loadProofs()) continue
                    releaseDeniedPrivateConsumption(proof)
                    // Removal follows idempotent exact-version release. A crash leaves the denial for retry.
                    persist(loadProofs() - proof)
                }
            }
        }.onFailure { Logger.warn("Denied hardware payment cleanup remains pending", it, context = TAG) }
    }

    suspend fun reconcile() = withContext(ioDispatcher) {
        releaseInterruptedShopPreparation()
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }
            .onFailure {
                Logger.warn("Failed to read on-chain send evidence during proof reconciliation", it, context = TAG)
            }
            .getOrNull()
        if (attempt != null && attempt.hasPositiveEvidence && attempt.requestId != null) {
            runSuspendCatching { finishAlreadyQueuedOnchainProof(attempt) }
                .onFailure { Logger.warn("Failed to check queued Shop proof", it, context = TAG) }
        }
        if (!hasPendingProofs()) return@withContext

        // Snapshot immutable proofs, finish their exact accepted activity without the proof lock,
        // then revalidate the same record under the lock before marking or delivering its proof.
        val activityReady = mutableSetOf<PendingPaykitPaymentProof>()
        val snapshot = runSuspendCatching {
            operationMutex.withLock { loadProofs().also { if (it.isEmpty()) persist(emptyList()) } }
        }.getOrElse { return@withContext }
        if (snapshot.isEmpty()) return@withContext
        finishDeniedHardwarePreparations(snapshot)
        snapshot.filter {
            it.kind == PaykitPaymentProofKind.Onchain && it.onchainWalletId == WalletScope.default &&
                !it.sparkWithdrawal
        }
            .forEach { proof ->
                val txid = proof.proofData ?: attempt?.txid
                val validCompletedProof = proof.paymentStarted && proof.proofData?.isHex(HASH_BYTE_COUNT) == true &&
                    proof.paymentIdentifier.equals(proof.proofData, ignoreCase = true)
                val positive = if (proof.proofData == null) {
                    attempt.matchesPositiveShopProof(proof)
                } else {
                    validCompletedProof && (proof.onchainAcceptanceVerified || attempt.matchesPositiveShopProof(proof))
                }
                if (positive && txid != null && runSuspendCatching {
                        lightningRepo.finishAcceptedShopActivity(proof.requestId, txid)
                    }.isSuccess
                ) {
                    activityReady += proof
                }
            }
        var completedShopTxid: String? = null
        operationMutex.withLock {
            runSuspendCatching {
                val storedProofs = loadProofs()
                if (storedProofs.isEmpty()) {
                    persist(emptyList())
                    return@runSuspendCatching
                }
                val identityStatus = paykitSdkService.identityStatus()
                if (identityStatus?.capability != PubkyIdentityCapability.PRIVATE_LINK_CAPABLE) {
                    return@runSuspendCatching
                }
                val publicKey = identityStatus.publicKey ?: return@runSuspendCatching
                val identity = PubkyPublicKeyFormat.normalized(publicKey) ?: return@runSuspendCatching
                val proofs = storedProofs.filter { PubkyPublicKeyFormat.matches(it.identity, identity) }
                val payments = if (proofs.any { it.kind == PaykitPaymentProofKind.Lightning && it.proofData == null }) {
                    lightningRepo.getPayments().getOrDefault(emptyList())
                } else {
                    emptyList()
                }

                proofs.forEach { proof ->
                    runSuspendCatching { reconcileProof(proof, payments, attempt, proof in activityReady) }
                        .onSuccess {
                            if (it && proof.onchainWalletId == WalletScope.default) completedShopTxid = attempt?.txid
                        }
                        .onFailure {
                            Logger.warn(
                                "Failed to reconcile a pending Paykit payment proof",
                                it,
                                context = TAG,
                            )
                        }
                }
            }.onFailure { Logger.error("Failed to reconcile pending Paykit payment proofs", it, context = TAG) }
        }
        val requestId = attempt?.requestId
        val txid = completedShopTxid
        if (requestId != null && txid != null) {
            runSuspendCatching { lightningRepo.completeAcceptedShopFollowup(requestId, txid) }
                .onFailure { Logger.warn("Failed to finish reconciled Shop send locally", it, context = TAG) }
        }
    }

    private suspend fun reconcileProof(
        proof: PendingPaykitPaymentProof,
        payments: List<PaymentDetails>,
        attempt: OnchainSendAttempt?,
        activityReady: Boolean,
    ): Boolean {
        if (proof.hardwareDispatchDenied) return false
        if (proof.sparkWithdrawal) {
            return if (proof.proofData != null) submitReady(proof) else reconcileSparkOnchainProof(proof)
        }
        if (proof.kind == PaykitPaymentProofKind.Onchain && proof.onchainWalletId == WalletScope.default &&
            !activityReady
        ) {
            return false
        }
        return when {
            proof.kind == PaykitPaymentProofKind.Onchain && proof.proofData != null -> {
                if (!proof.paymentStarted || !proof.proofData.isHex(HASH_BYTE_COUNT) ||
                    !proof.paymentIdentifier.equals(proof.proofData, ignoreCase = true)
                ) {
                    return false
                }
                if (proof.onchainWalletId != WalletScope.default) return reconcileCompletedHardwareProof(proof)
                if (proof.onchainAcceptanceVerified != true) {
                    if (!attempt.matchesPositiveShopProof(proof)) return false
                    val proofs = loadProofs().toMutableList()
                    val index = proofs.indexOf(proof)
                    if (index < 0) return false
                    val verified = proof.copy(onchainAcceptanceVerified = true)
                    proofs[index] = verified
                    return persistAndSubmit(listOf(verified), proofs)
                }
                submitReady(proof)
                attempt.matchesPositiveShopProof(proof)
            }
            proof.proofData != null -> {
                submitReady(proof)
                false
            }
            proof.kind == PaykitPaymentProofKind.Onchain && proof.paymentStarted ->
                reconcileOnchainProof(proof, attempt)
            proof.kind == PaykitPaymentProofKind.Lightning -> {
                reconcileLightningProof(proof, payments)
                false
            }
            else -> false
        }
    }

    private suspend fun reconcileLightningProof(
        proof: PendingPaykitPaymentProof,
        payments: List<PaymentDetails>,
    ) {
        val paymentHash = proof.paymentIdentifier
        if (paymentHash == null) return
        val payment = payments.firstOrNull {
            it.direction == PaymentDirection.OUTBOUND && it.id.equals(paymentHash, ignoreCase = true)
        }
        if (payment == null) {
            reconcileSparkLightningProof(proof, paymentHash)
            return
        }
        when (payment.status) {
            PaymentStatus.PENDING -> Unit
            // A Spark retry of an invoice the node failed shares its hash and decides the payment.
            PaymentStatus.FAILED -> when (val send = lightningRepo.sparkLightningSend(paymentHash)) {
                is SparkLightningSend.Found -> reconcileSparkLightningProof(proof, paymentHash, send)
                SparkLightningSend.Unavailable -> Unit
                SparkLightningSend.NotFound -> removeLightningProofsLocked(paymentHash)
            }
            PaymentStatus.SUCCEEDED -> completeLightningProofLocked(
                proof,
                paymentHash,
                (payment.kind as? PaymentKind.Bolt11)?.preimage,
            )
        }
    }

    private suspend fun reconcileSparkLightningProof(
        proof: PendingPaykitPaymentProof,
        paymentHash: String,
        read: SparkLightningSend.Found? = null,
    ) {
        val send = read ?: lightningRepo.sparkLightningSend(paymentHash) as? SparkLightningSend.Found ?: return
        when (send.status) {
            SparkPaymentStatus.PENDING -> Unit
            SparkPaymentStatus.FAILED -> removeLightningProofsLocked(paymentHash)
            SparkPaymentStatus.COMPLETED -> completeLightningProofLocked(proof, paymentHash, send.preimage)
        }
    }

    private suspend fun removeLightningProofsLocked(paymentHash: String) = removeProofsLocked {
        it.kind == PaykitPaymentProofKind.Lightning && it.paymentIdentifier.equals(paymentHash, ignoreCase = true)
    }

    private suspend fun completeLightningProofLocked(
        proof: PendingPaykitPaymentProof,
        paymentHash: String,
        preimage: String?,
    ) {
        if (preimage == null || !preimage.matchesPaymentHash(paymentHash)) return
        val completed = proof.copy(proofData = preimage.lowercase())
        val proofs = loadProofs().toMutableList()
        val index = proofs.indexOf(proof)
        if (index >= 0) {
            proofs[index] = completed
            persistAndSubmit(listOf(completed), proofs)
        }
    }

    private suspend fun reconcileOnchainProof(
        proof: PendingPaykitPaymentProof,
        attempt: OnchainSendAttempt?,
    ): Boolean {
        if (proof.onchainWalletId != WalletScope.default) return reconcileHardwareOnchainProof(proof)
        if (!attempt.matchesPositiveShopProof(proof)) return false
        val txid = attempt?.txid ?: return false

        val proofs = loadProofs().toMutableList()
        val index = proofs.indexOf(proof)
        if (index < 0) return false
        val completed = proof.copy(
            paymentIdentifier = txid.lowercase(),
            proofData = txid.lowercase(),
            onchainAcceptanceVerified = true,
        )
        proofs[index] = completed
        val retained = persistAndSubmit(listOf(completed), proofs)
        if (retained) publishOnchainResolution(proof, txid)
        return retained
    }

    private suspend fun reconcileCompletedHardwareProof(proof: PendingPaykitPaymentProof): Boolean =
        if (proof in observedHardwareProofs) submitReady(proof) else reconcileHardwareOnchainProof(proof)

    private suspend fun reconcileHardwareOnchainProof(
        proof: PendingPaykitPaymentProof,
        awaitDelivery: Boolean = true,
    ): Boolean {
        val txid = proof.paymentIdentifier?.takeIf { it.isHex(HASH_BYTE_COUNT) } ?: return false
        if (!proof.paymentStarted || proof.onchainWalletId == WalletScope.default ||
            (proof.proofData != null && !proof.proofData.equals(txid, true))
        ) {
            return false
        }
        // A restored accepted proof can be newer than the independently uploaded activity backup.
        val address = proof.onchainAddress?.takeIf { it.isNotBlank() } ?: return false
        val amount = proof.onchainAmountSats ?: return false
        val observed = withTimeoutOrNull(HARDWARE_OBSERVATION_TIMEOUT) {
            hwWalletRepo.observeExactTransaction(proof.onchainWalletId, txid, address, amount).getOrDefault(false)
        } == true
        if (!observed) return false
        val proofs = loadProofs().toMutableList()
        val index = proofs.indexOf(proof)
        if (index < 0) return false
        val completed = proof.copy(proofData = txid.lowercase(), onchainAcceptanceVerified = true)
        proofs[index] = completed
        val retained = persistAndSubmit(listOf(completed), proofs, awaitDelivery)
        if (retained) {
            observedHardwareProofs += completed
            publishOnchainResolution(completed, txid)
        }
        // Hardware completion never acknowledges an unrelated node-wallet guard.
        return retained
    }

    private fun PendingPaykitPaymentProof.matchesOriginalShopAttempt(attempt: OnchainSendAttempt): Boolean =
        paymentStarted && kind == PaykitPaymentProofKind.Onchain && requestId == attempt.requestId &&
            attempt.payerIdentity != null && PubkyPublicKeyFormat.matches(identity, attempt.payerIdentity) &&
            onchainWalletId == attempt.walletId && onchainAddress == attempt.address &&
            attempt.coversProofAmount(onchainAmountSats) &&
            (paymentIdentifier == null || attempt.candidateTxids.any { it.equals(paymentIdentifier, true) })

    /**
     * The proof was started for what the attempt was asked to pay, and the payment covers it. A payment found as a
     * transaction the journal did not build may pay more or less than asked: a proof is written only when it covers
     * the asked amount. One that pays less keeps its started proof and gets none.
     */
    private fun OnchainSendAttempt.coversProofAmount(proofAmountSats: ULong?): Boolean =
        proofAmountSats == amountSats && paidSats >= amountSats

    private fun OnchainSendAttempt?.matchesPositiveShopProof(proof: PendingPaykitPaymentProof): Boolean =
        this != null && hasPositiveEvidence && requestId == proof.requestId &&
            walletId == proof.onchainWalletId && txid?.isHex(HASH_BYTE_COUNT) == true &&
            (
                candidateTxids.isEmpty() ||
                    (candidateTxids.any { it.equals(txid, true) } && proof.matchesOriginalShopAttempt(this))
                ) &&
            (proof.proofData == null || proof.proofData.equals(txid, ignoreCase = true))

    private suspend fun finishAlreadyQueuedOnchainProof(attempt: OnchainSendAttempt) {
        val requestId = attempt.requestId ?: return
        val txid = attempt.txid?.takeIf { it.isHex(HASH_BYTE_COUNT) } ?: return
        val record = paykitSdkService.paymentRequests().firstOrNull {
            it.paymentRequestId == requestId.paymentRequestId &&
                PubkyPublicKeyFormat.matches(it.counterparty, requestId.counterparty)
        } ?: return
        val expected = proofJson(PaykitPaymentProofKind.Onchain, txid.lowercase()).proofValues()
        if (record.paymentProofs.any {
                it.billingPeriod?.startsAt == requestId.billingPeriodStartsAt &&
                    it.proof.exportText().proofValues() == expected
            }
        ) {
            lightningRepo.completeAcceptedShopFollowup(requestId, txid)
        }
    }

    private fun publishOnchainResolution(proof: PendingPaykitPaymentProof, txid: String) {
        val resolution = PaykitOnchainPaymentProofResolution(
            identity = proof.identity,
            requestId = proof.requestId,
            transactionId = txid.lowercase(),
            walletId = proof.onchainWalletId,
            amountSats = proof.onchainAmountSats,
        )
        _onchainPaymentResolutions.update { resolutions ->
            if (resolution in resolutions) resolutions else resolutions + resolution
        }
    }

    fun consumeSparkWithdrawalRelease(release: PaykitSparkWithdrawalRelease) {
        _sparkWithdrawalReleases.update { it - release }
    }

    fun consumeOnchainPaymentResolution(resolution: PaykitOnchainPaymentProofResolution) {
        _onchainPaymentResolutions.update { it - resolution }
    }

    fun clearOnchainPaymentResolutions() {
        _onchainPaymentResolutions.update { emptyList() }
    }

    private suspend fun currentIdentity(): String? = paykitSdkService.identityStatus()
        ?.publicKey
        ?.let(PubkyPublicKeyFormat::normalized)

    suspend fun submit(proof: PendingPaykitPaymentProof): Result<Boolean> = withContext(ioDispatcher) {
        operationMutex.withLock { runSuspendCatching { submitReady(proof) } }
    }

    private suspend fun submitReady(
        proof: PendingPaykitPaymentProof,
        priority: PaykitSdkOperationLock.Priority = PaykitSdkOperationLock.Priority.Ordered,
    ): Boolean {
        // Missing legacy app provenance must remain readable, never guessed for delivery.
        if (proof.paymentAppId.isBlank()) return false
        if (proof.kind == PaykitPaymentProofKind.Onchain && proof.onchainAcceptanceVerified != true) return false
        val proofData = proof.proofData ?: return false
        val read = paykitSdkService.readPaymentRequests(proof.requestId.counterparty, expectedIdentity = proof.identity)
        val identityStatus = read.identityStatus
        if (
            identityStatus?.capability != PubkyIdentityCapability.PRIVATE_LINK_CAPABLE ||
            !PubkyPublicKeyFormat.matches(identityStatus.publicKey, proof.identity)
        ) {
            return false
        }

        val record = read.paymentRequests.firstOrNull {
            it.paymentRequestId == proof.requestId.paymentRequestId &&
                PubkyPublicKeyFormat.matches(it.counterparty, proof.requestId.counterparty)
        } ?: return false
        val proofJson = proofJson(proof.kind, proofData)
        val alreadyQueued = record.paymentProofs.any { it.matchesSubmission(proof, proofJson) }
        if (!alreadyQueued) {
            paykitSdkService.submitPaymentProof(
                counterparty = proof.requestId.counterparty,
                paymentRequestId = proof.requestId.paymentRequestId,
                paymentEndpointIdentifier = proof.paymentEndpointIdentifier,
                paymentAppId = proof.paymentAppId,
                proofJson = proofJson,
                conversionQuoteId = proof.conversionQuoteId,
                billingPeriod = proof.billingPeriod,
                allowanceId = proof.allowanceId,
                priority = priority,
            )
            Logger.info("Queued a Paykit payment proof for private delivery", context = TAG)
        }
        // Submission has durably queued the proof; transport does not need the local proof-state lock.
        deliveryScope.launch {
            runSuspendCatching {
                paykitSdkService.processOutboundPrivateMessages(
                    proof.requestId.counterparty,
                    PaykitSdkOperationLock.Priority.Background,
                    expectedIdentity = proof.identity,
                )
            }.onFailure {
                Logger.warn("Retained Paykit payment proof for private delivery", it, context = TAG)
            }
        }
        if (proof.kind != PaykitPaymentProofKind.Usdt) {
            runSuspendCatching {
                removeProofsLocked {
                    PubkyPublicKeyFormat.matches(it.identity, proof.identity) && it.requestId == proof.requestId
                }
            }.onFailure { Logger.warn("Failed to clear a submitted Paykit payment proof", it, context = TAG) }
        }
        return true
    }

    private suspend fun removeProofs(predicate: (PendingPaykitPaymentProof) -> Boolean) = withContext(ioDispatcher) {
        operationMutex.withLock {
            runSuspendCatching { removeProofsLocked(predicate) }
                .onFailure { Logger.warn("Failed to clear a pending Paykit payment proof", it, context = TAG) }
        }
    }

    private suspend fun removeRequestProofs(
        request: PaykitPaymentRequest,
        releasePrivateBoundary: Boolean = false,
        predicate: (PendingPaykitPaymentProof) -> Boolean,
    ) = withContext(ioDispatcher) {
        runSuspendCatching {
            val identity = currentIdentity()
            operationMutex.withLock {
                val proofs = loadProofs()
                val candidateIdentities = proofs
                    .filter { it.requestId == request.id && predicate(it) }
                    .mapNotNull { PubkyPublicKeyFormat.normalized(it.identity) }
                    .distinct()
                val targetIdentity = identity ?: candidateIdentities.singleOrNull() ?: return@runSuspendCatching
                val remaining = proofs.filterNot {
                    it.requestId == request.id &&
                        PubkyPublicKeyFormat.matches(it.identity, targetIdentity) &&
                        predicate(it)
                }
                if (remaining != proofs) {
                    if (releasePrivateBoundary) {
                        for (proof in proofs - remaining.toSet()) releaseDeniedPrivateConsumption(proof)
                    }
                    persist(remaining)
                }
            }
        }.onFailure { Logger.warn("Failed to clear a pending Paykit payment proof", it, context = TAG) }
    }

    private suspend fun removeProofsLocked(predicate: (PendingPaykitPaymentProof) -> Boolean) {
        val current = loadProofs()
        val remaining = current.filterNot(predicate)
        if (remaining != current) persist(remaining)
    }

    private suspend fun persistAndSubmit(
        completedProofs: List<PendingPaykitPaymentProof>,
        allProofs: List<PendingPaykitPaymentProof>,
        awaitDelivery: Boolean = true,
    ): Boolean {
        val didPersist = runSuspendCatching { persist(allProofs) }
            .onFailure {
                Logger.warn(
                    "Failed to persist a completed Paykit payment proof; attempting immediate delivery",
                    it,
                    context = TAG,
                )
            }.isSuccess
        if (didPersist && !awaitDelivery) {
            deliveryScope.launch {
                operationMutex.withLock {
                    runSuspendCatching {
                        for (proof in completedProofs) {
                            if (proof in loadProofs()) {
                                val priority = if (
                                    proof.kind == PaykitPaymentProofKind.Lightning ||
                                    (
                                        proof.kind == PaykitPaymentProofKind.Onchain &&
                                            proof.onchainWalletId == WalletScope.default
                                        )
                                ) {
                                    PaykitSdkOperationLock.Priority.Interactive
                                } else {
                                    PaykitSdkOperationLock.Priority.Ordered
                                }
                                submitReady(proof, priority)
                            }
                        }
                    }.onFailure { Logger.warn("Failed to queue a Paykit payment proof", it, context = TAG) }
                }
            }
            return true
        }
        var hasUndeliveredProof = false
        completedProofs.forEach { proof ->
            val wasDelivered = runSuspendCatching { submitReady(proof) }
                .onFailure { Logger.warn("Failed to queue a Paykit payment proof", it, context = TAG) }
                .getOrDefault(false)
            hasUndeliveredProof = hasUndeliveredProof || !wasDelivered
        }
        if (!didPersist && hasUndeliveredProof) {
            return runSuspendCatching { persist(allProofs) }
                .onFailure {
                    Logger.warn(
                        "Failed to retain a completed Paykit payment proof for retry",
                        it,
                        context = TAG,
                    )
                }.isSuccess
        }
        return didPersist || !hasUndeliveredProof
    }

    private suspend fun pendingOnchainProof(
        request: PaykitPaymentRequest,
        endpoint: String,
        appId: String,
        quoteId: String?,
    ) = pendingProof(request, endpoint, appId, PaykitPaymentProofKind.Onchain).copy(conversionQuoteId = quoteId)

    private suspend fun pendingProof(
        request: PaykitPaymentRequest,
        paymentEndpointIdentifier: String,
        paymentAppId: String,
        kind: PaykitPaymentProofKind,
    ): PendingPaykitPaymentProof {
        if (
            paymentAppId.isBlank() ||
            paymentEndpointIdentifier !in request.acceptedPaymentEndpointIdentifiers ||
            !endpointSupports(paymentEndpointIdentifier, kind)
        ) {
            throw PaykitPaymentRequestError.RequestUnavailable
        }
        val identityStatus = paykitSdkService.identityStatus()
        val identity = identityStatus?.publicKey?.let { PubkyPublicKeyFormat.normalized(it) }
        if (identityStatus?.capability != PubkyIdentityCapability.PRIVATE_LINK_CAPABLE || identity == null) {
            throw PaykitPaymentRequestError.RequestUnavailable
        }
        return PendingPaykitPaymentProof(
            identity = identity,
            requestId = request.id,
            paymentEndpointIdentifier = paymentEndpointIdentifier,
            paymentAppId = paymentAppId,
            kind = kind,
            billingPeriod = request.billingPeriod,
        )
    }

    private suspend fun hasPendingProofs(): Boolean = operationMutex.withLock {
        store.hasPendingProofs().also { if (!it) observedHardwareProofs.clear() }
    }

    private fun loadProofs(): List<PendingPaykitPaymentProof> = store.load().also {
        observedHardwareProofs.retainAll(it.toSet())
    }

    private suspend fun persist(proofs: List<PendingPaykitPaymentProof>) {
        // Snapshots wait for durable local writes, not the operation's remote SDK calls.
        persistenceMutex.withLock { store.save(proofs) }
        observedHardwareProofs.retainAll(proofs.toSet())
    }
}

private fun BillingPeriod?.matches(period: PaykitBillingPeriod?): Boolean = when {
    this == null && period == null -> true
    this == null || period == null -> false
    else -> runCatching {
        Instant.parse(startsAt) == period.startsAt && Instant.parse(endsAt) == period.endsAt
    }.getOrDefault(false)
}

private fun endpointSupports(identifier: String, kind: PaykitPaymentProofKind): Boolean {
    val method = MethodId.fromRawValue(identifier) ?: return false
    return when (kind) {
        PaykitPaymentProofKind.Lightning -> method == MethodId.Bolt11 || method == MethodId.Lnurl
        PaykitPaymentProofKind.Onchain -> method.isOnchain
        PaykitPaymentProofKind.Usdt -> method == MethodId.UsdtArbitrum
    }
}

private fun PendingPaykitPaymentProof.isStartedFor(
    identity: String,
    requestId: PaykitPaymentRequestId,
): Boolean = PubkyPublicKeyFormat.matches(this.identity, identity) &&
    this.requestId == requestId &&
    (paymentStarted || paymentIdentifier != null || proofData != null)

private fun PendingPaykitPaymentProof.isUnstartedFor(
    identity: String,
    requestId: PaykitPaymentRequestId,
): Boolean = PubkyPublicKeyFormat.matches(this.identity, identity) &&
    this.requestId == requestId &&
    !paymentStarted &&
    paymentIdentifier == null &&
    proofData == null

private fun proofJson(kind: PaykitPaymentProofKind, data: String): String {
    if (kind == PaykitPaymentProofKind.Usdt) return data
    return buildJsonObject {
        put("data", JsonPrimitive(data))
        put("type", JsonPrimitive(kind.type))
    }.toString()
}

/** Hex length of the 32-byte preimage or transaction id a Bitcoin proof carries. */
private const val BITCOIN_PROOF_DATA_LENGTH = 64

/** Hex digits of a 32-byte ERC-20 transaction hash after its `0x` prefix. */
private const val USDT_TRANSACTION_HASH_DIGITS = 64

/** Hex digits of a 65-byte EIP-712 signature after its `0x` prefix. */
private const val USDT_SIGNATURE_DIGITS = 130

/** The largest uint256 receipt log index, the longest one the SDK accepts in an ERC-20 proof. */
internal const val USDT_MAX_RECEIPT_LOG_INDEX =
    "115792089237316195423570985008687907853269984665640564039457584007913129639935"

/** The longest proof Bitkit submits for this kind, so a measured proof is never shorter than the one sent. */
internal fun PaykitPaymentProofKind.longestProofJson(): String = when (this) {
    PaykitPaymentProofKind.Usdt -> Json.encodeToString(
        PaykitUsdtProof.serializer(),
        PaykitUsdtProof(
            UsdtPaymentProof(
                chainId = PaykitUsdt.CHAIN_ID,
                transactionHash = "0x" + "0".repeat(USDT_TRANSACTION_HASH_DIGITS),
                receiptLogIndex = USDT_MAX_RECEIPT_LOG_INDEX,
                signature = "0x" + "0".repeat(USDT_SIGNATURE_DIGITS),
            ),
        ),
    )
    PaykitPaymentProofKind.Lightning, PaykitPaymentProofKind.Onchain ->
        proofJson(this, "0".repeat(BITCOIN_PROOF_DATA_LENGTH))
}

/** Log context for measuring a Payment Proof before payment. */
private const val PROOF_SIZE_TAG = "PaykitProofSize"

/**
 * Fails with [PaykitPaymentRequestError.RequestUnavailable] when the longest proof of [kind] for these values would
 * not fit one Private Application Message, or cannot be measured, so nothing is paid for a proof that could never be
 * delivered.
 */
internal fun PaykitSdkService.requirePaymentProofFits(
    paymentReference: String,
    paymentAppId: String,
    paymentEndpointIdentifier: String,
    kind: PaykitPaymentProofKind,
    billingPeriod: PaykitBillingPeriod?,
    conversionQuoteId: String?,
    allowanceId: String?,
) {
    val length = runCatching {
        paymentProofEventLength(
            paymentReference = paymentReference,
            paymentAppId = paymentAppId,
            paymentEndpointIdentifier = paymentEndpointIdentifier,
            proofJson = kind.longestProofJson(),
            billingPeriod = billingPeriod,
            conversionQuoteId = conversionQuoteId,
            allowanceId = allowanceId,
        )
    }.getOrElse {
        Logger.warn("Failed to measure a Paykit payment proof", it, context = PROOF_SIZE_TAG)
        throw PaykitPaymentRequestError.RequestUnavailable
    }
    if (length > PaykitSdkService.MAX_MESSAGE_BYTES.toUInt()) throw PaykitPaymentRequestError.RequestUnavailable
}

private fun String.proofValues(): JsonObject? = runCatching { Json.parseToJsonElement(this).jsonObject }.getOrNull()

private fun String.matchesPaymentHash(paymentHash: String): Boolean {
    val preimage = hexBytes() ?: return false
    if (preimage.size != 32) return false
    val hash = MessageDigest.getInstance("SHA-256").digest(preimage).toHex()
    return hash.equals(paymentHash, ignoreCase = true)
}

private fun String.isHex(byteCount: Int): Boolean = hexBytes()?.size == byteCount

private fun String.hexBytes(): ByteArray? = runCatching { fromHex() }.getOrNull()

internal fun PendingPaykitPaymentProof.retainedSignedHardwareReceipt(): HwFundingSignedTx? {
    val raw = hardwareSignedTransaction ?: return null
    val txid = runCatching { SignedTransactionId.fromHex(raw) }.getOrNull() ?: return null
    if (!txid.equals(paymentIdentifier, true)) return null
    if (hardwareMiningFeeSats == null || hardwareFeeRate == null || hardwareTotalSpent == null) return null
    return HwFundingSignedTx(raw, hardwareMiningFeeSats, hardwareFeeRate, hardwareTotalSpent)
}

internal fun PendingPaykitPaymentProof.isReopenableHardwareReceipt(identity: String): Boolean =
    PubkyPublicKeyFormat.matches(this.identity, identity) && kind == PaykitPaymentProofKind.Onchain &&
        paymentStarted && onchainWalletId != WalletScope.default && hardwareDispatchAttempted == true &&
        hardwareRefusedForNavigation && !hardwareDispatchDenied && !onchainAcceptanceVerified && proofData == null &&
        billingPeriod == null && !onchainAddress.isNullOrBlank() && onchainAmountSats != null &&
        hardwareFeeRate != null && hardwareFeeRate in 1uL..UInt.MAX_VALUE.toULong() &&
        hardwareMiningFeeSats != null && hardwareMiningFeeSats <= Long.MAX_VALUE.toULong() &&
        retainedSignedHardwareReceipt() != null

internal fun PendingPaykitPaymentProof.matchesHardwareRetryRequest(request: PaykitPaymentRequest): Boolean =
    requestId == request.id && billingPeriod == request.billingPeriod && matchesOnchainPaymentAmount(request) &&
        paymentEndpointIdentifier in request.acceptedPaymentEndpointIdentifiers

private fun PendingPaykitPaymentProof.matchesOnchainPaymentAmount(request: PaykitPaymentRequest): Boolean =
    runCatching { onchainPaymentTerms(request) }.isSuccess

internal fun PendingPaykitPaymentProof.onchainPaymentTerms(request: PaykitPaymentRequest): PaykitRequestPayment =
    onchainPaymentTerms(request, paymentEndpointIdentifier, conversionQuoteId, onchainAmountSats)

private fun onchainPaymentTerms(
    request: PaykitPaymentRequest,
    endpointIdentifier: String,
    quoteId: String?,
    amountSats: ULong?,
): PaykitRequestPayment {
    val method = MethodId.entries.firstOrNull { it.rawValue == endpointIdentifier && it.isOnchain }
        ?: throw PaykitPaymentRequestError.RequestUnavailable
    val now = Clock.System.now()
    val payment = request.payment(method, now, quoteId)
    if (!payment.isValid(now) || payment.amount.atomic != amountSats) {
        throw PaykitPaymentRequestError.RequestUnavailable
    }
    return payment
}

private fun PaymentProofRecord.matchesSubmission(proof: PendingPaykitPaymentProof, proofJson: String): Boolean =
    billingPeriod.matches(proof.billingPeriod) &&
        paymentEndpointIdentifier == proof.paymentEndpointIdentifier && paymentAppId == proof.paymentAppId &&
        conversionQuoteId == proof.conversionQuoteId && this.proof.exportText().proofValues() == proofJson.proofValues()
