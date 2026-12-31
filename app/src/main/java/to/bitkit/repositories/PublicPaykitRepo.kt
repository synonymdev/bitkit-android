package to.bitkit.repositories

import androidx.annotation.VisibleForTesting
import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.paykitRouteFilterEndpoints
import com.synonym.bitkitcore.validateBitcoinAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.Bolt11
import to.bitkit.models.Network
import to.bitkit.models.PaykitUsdt
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.toCoreNetwork
import to.bitkit.models.toNetwork
import to.bitkit.nfc.isAddresslessRequest
import to.bitkit.nfc.reachesLnurlFallback
import to.bitkit.onchain.isOnchainWalletWaiting
import to.bitkit.services.CoreService
import to.bitkit.services.PaykitSdkOperationLock.Priority
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.PublicEndpointSync
import to.bitkit.services.isWalletWipeInProgress
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.NetworkValidationHelper
import to.bitkit.utils.encodeToUrl
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

sealed class PublicPaykitError(message: String) : AppError(message) {
    data object InvalidPayload : PublicPaykitError("Invalid Paykit payment endpoint payload")
    data object NoSupportedEndpoint : PublicPaykitError("No supported public payment endpoint is available")
    data object RouteHintsUnavailable : PublicPaykitError("Reachable Lightning payment endpoint is not available yet")
    data object SessionNotActive : PublicPaykitError("No active Paykit session")
    data object WalletNotReady : PublicPaykitError("Wallet is not ready to publish Paykit endpoints")
    data object PublicationFailed : PublicPaykitError("Failed to publish Paykit payment endpoints")
    data object PaykitDisabled : PublicPaykitError("Paykit is disabled")
}

sealed interface PublicPaykitPaymentResult {
    data class Opened(
        val paymentRequest: String,
        val privatePaymentContext: PrivatePaykitPaymentContext? = null,
        val endpoints: List<Endpoint> = emptyList(),
    ) : PublicPaykitPaymentResult

    data object NoEndpoint : PublicPaykitPaymentResult
    data object NotOpened : PublicPaykitPaymentResult
    data object PrivateLinkPending : PublicPaykitPaymentResult
    data object WaitingForUpdatedPaymentList : PublicPaykitPaymentResult
}

internal enum class IncomingPaykitPaymentRequestFailureReason(
    val logValue: String,
) {
    NoSupportedEndpoint("no_supported_endpoint"),
    EndpointNotPayable("endpoint_not_payable"),
    PaymentDetailsPending("payment_details_pending"),
    InvalidPaymentTarget("invalid_payment_target"),
    PaymentTargetNotRoutable("payment_target_not_routable"),
    RequestExpired("request_expired"),
    ResolutionFailed("resolution_failed"),
    ;

    val category: String
        get() = when (this) {
            NoSupportedEndpoint, EndpointNotPayable, PaymentDetailsPending, ResolutionFailed -> "resolution"
            InvalidPaymentTarget, PaymentTargetNotRoutable, RequestExpired -> "presentation"
        }
}

internal val PublicPaykitPaymentResult.incomingPaymentRequestFailureReason:
    IncomingPaykitPaymentRequestFailureReason?
    get() = when (this) {
        is PublicPaykitPaymentResult.Opened -> null
        PublicPaykitPaymentResult.NoEndpoint -> IncomingPaykitPaymentRequestFailureReason.NoSupportedEndpoint
        PublicPaykitPaymentResult.NotOpened -> IncomingPaykitPaymentRequestFailureReason.EndpointNotPayable
        PublicPaykitPaymentResult.PrivateLinkPending,
        PublicPaykitPaymentResult.WaitingForUpdatedPaymentList ->
            IncomingPaykitPaymentRequestFailureReason.PaymentDetailsPending
    }

data class PrivatePaykitPaymentContext(
    val paymentAppsByEndpoint: Map<String, String>,
    val paymentListVersion: ULong?,
    val previousPaymentListVersion: ULong? = null,
)

/** The payee's current private endpoint for an automatic Allowance payment. */
data class PrivatePaykitAllowancePayment(
    val endpoint: Endpoint,
    /** The payee Paykit app that owns [endpoint]; the payment proof names it. */
    val appId: String,
    val context: PrivatePaykitPaymentContext,
    val lightningPaymentHash: String?,
    val lightningInvoiceHasAmount: Boolean,
)

@OptIn(ExperimentalTime::class)
@Singleton
class PublicPaykitRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val pubkyRepo: PubkyRepo,
    private val lightningRepo: LightningRepo,
    private val coreService: CoreService,
    private val paykitSdkService: PaykitSdkService,
    private val settingsStore: SettingsStore,
    private val clock: Clock,
    private val usdtRepo: UsdtRepo,
    private val addressReservationRepo: PrivatePaykitAddressReservationRepo,
) {
    companion object {
        private val methodIdPattern = Regex("^[a-z0-9]+-[a-z0-9]+-[a-z0-9]+$")

        internal val payablePreferenceOrder = listOf(
            MethodId.Bolt11,
            MethodId.Lnurl,
            MethodId.P2tr,
            MethodId.P2wpkh,
            MethodId.P2sh,
            MethodId.P2pkh,
            MethodId.UsdtArbitrum,
        )

        private val publicBolt11Expiry = 24.hours
        private val publicBolt11RefreshWindow = 30.minutes

        @VisibleForTesting
        internal var lightningRouteHintsValidator: ((String) -> Boolean)? = null

        fun isLightningPaymentOptionEnabled(settings: SettingsData): Boolean =
            settings.publicPaykitLightningEnabled

        fun isOnchainPaymentOptionEnabled(settings: SettingsData): Boolean =
            settings.publicPaykitOnchainEnabled

        fun isUsdtPaymentOptionEnabled(settings: SettingsData, wallet: UsdtWalletState): Boolean =
            settings.isUsdtEnabled(wallet) && settings.publicPaykitUsdtEnabled

        fun parseEndpoint(
            methodId: String,
            endpointData: String,
            network: Network = Env.network,
        ): Endpoint? {
            if (!methodIdPattern.matches(methodId)) return null

            val knownMethodId = MethodId.fromRawValue(methodId, network) ?: return null
            if (knownMethodId == MethodId.UsdtArbitrum) {
                return PaykitUsdt.address(endpointData)?.let {
                    Endpoint(methodId = knownMethodId, value = it, rawPayload = endpointData)
                }
            }
            val payload = PaykitIssuerInterop.parseEndpointPayload(endpointData) ?: return null

            return Endpoint(
                methodId = knownMethodId,
                value = payload.value,
                min = payload.min,
                max = payload.max,
                rawPayload = endpointData,
            )
        }

        /**
         * Parses an endpoint a contact published. One the app can't pay is logged with the reason bitkit-core's
         * shared endpoint filter gives, so an unknown identifier is never dropped silently.
         */
        fun parseContactEndpoint(
            methodId: String,
            endpointData: String,
            network: Network = Env.network,
        ): Endpoint? {
            parseEndpoint(methodId, endpointData, network)?.let { endpoint ->
                // Endpoints carry a bare invoice, LNURL or address. bitkit-core decodes a `bitcoin:` URI without an
                // address as the request inside it, which the send and allowance paths do not pay, so such a value is
                // skipped and the contact's other endpoints stay reachable, as is one it reads only through its LNURL
                // fallback.
                val skipReason = when {
                    isAddresslessRequest(endpoint.value) -> "AddresslessUri"
                    reachesLnurlFallback(endpoint.value) -> "LnurlFallback"
                    else -> return endpoint
                }
                Logger.info("Skipped contact endpoint '$methodId': '$skipReason'", context = "PublicPaykitRepo")
                return null
            }
            val reason = runCatching {
                val endpoint = PaykitEndpoint(methodId, PaykitIssuerInterop.endpointValue(endpointData))
                paykitRouteFilterEndpoints(listOf(endpoint), network.toCoreNetwork())
                    .skipped.firstOrNull()?.reason?.name
            }.getOrNull() ?: "UnreadablePayload"
            Logger.info("Skipped contact endpoint '$methodId': '$reason'", context = "PublicPaykitRepo")
            return null
        }

        fun serializePayload(value: String): String {
            return PaykitIssuerInterop.serializeEndpointPayload(value)
                ?: throw PublicPaykitError.InvalidPayload
        }

        fun hasLightningRouteHints(bolt11: String): Boolean =
            lightningRouteHintsValidator?.invoke(bolt11)
                ?: runCatching {
                    Bolt11.parse(bolt11).routeHintChannelIds.isNotEmpty()
                }.getOrDefault(false)

        fun paymentRequest(endpoints: List<Endpoint>): String {
            val sortedEndpoints = endpoints.sortedBy { payablePreferenceOrder.indexOf(it.methodId) }
            val lightning = sortedEndpoints.firstOrNull { it.methodId == MethodId.Bolt11 }
            val onchain = sortedEndpoints.firstOrNull { it.methodId.isOnchain }

            if (lightning != null && onchain != null) {
                return "bitcoin:${onchain.value}?lightning=${lightning.value.encodeToUrl()}"
            }

            return sortedEndpoints.firstOrNull()?.paymentRequest.orEmpty()
        }

        fun onchainMethodId(address: String): MethodId {
            val normalizedAddress = address.lowercase(Locale.US)
            return when {
                normalizedAddress.startsWith("bc1p") ||
                    normalizedAddress.startsWith("tb1p") ||
                    normalizedAddress.startsWith("bcrt1p") ->
                    MethodId.P2tr
                normalizedAddress.startsWith("bc1q") ||
                    normalizedAddress.startsWith("tb1q") ||
                    normalizedAddress.startsWith("bcrt1q") ->
                    MethodId.P2wpkh
                normalizedAddress.startsWith("3") || normalizedAddress.startsWith("2") -> MethodId.P2sh
                else -> MethodId.P2pkh
            }
        }
    }

    private val publishMutex = Mutex()
    private val lastAcknowledgedPublication = AtomicReference<EndpointPublication?>(null)
    private val invoiceMutex = Mutex()

    /** Set while the published invoice is a cached one whose Spark replacement failed, so publication retries. */
    @Volatile
    private var isSparkReplacementPending = false

    private class EndpointPublication(
        val signIn: PubkySignIn,
        val endpoints: List<Endpoint>,
        val result: PublicEndpointSync,
    )

    private class EndpointRefresh(
        val signIn: PubkySignIn,
        val publicationAtStart: EndpointPublication?,
        val reuseMatching: Boolean = true,
    ) {
        fun reusableResult(publication: EndpointPublication?, endpoints: List<Endpoint>): PublicEndpointSync? =
            publication?.takeIf {
                reuseMatching && it !== publicationAtStart && it.endpoints == endpoints &&
                    it.signIn.publicKey == signIn.publicKey && it.signIn.generation == signIn.generation
            }?.result
    }

    private class LightningRefresh(signIn: PubkySignIn?, val ownsIdentity: () -> Boolean) {
        val signIn = AtomicReference(signIn)
        var invalidateInvoice = true
    }

    private val pendingLightningRefresh = AtomicReference<LightningRefresh?>(null)

    internal fun requestLightningRefresh(signIn: PubkySignIn?, restorationGuard: (() -> Boolean)? = null) {
        val ownsIdentity = signIn?.let { { pubkyRepo.isCurrent(it) } } ?: restorationGuard ?: return
        if (ownsIdentity()) pendingLightningRefresh.set(LightningRefresh(signIn, ownsIdentity))
    }

    internal val hasPendingLightningRefresh: Boolean
        get() = currentLightningRefresh() != null

    private fun currentLightningRefresh(): LightningRefresh? = pendingLightningRefresh.get()?.takeIf { request ->
        pubkyRepo.currentSignIn()?.let { request.signIn.compareAndSet(null, it) }
        val current = request.ownsIdentity() && request.signIn.get()?.let { pubkyRepo.isCurrent(it) } != false
        if (!current) pendingLightningRefresh.compareAndSet(request, null)
        current
    }

    suspend fun beginPayment(publicKey: String): Result<PublicPaykitPaymentResult> = withContext(ioDispatcher) {
        runSuspendCatching {
            val endpoints = fetchPublicEndpoints(publicKey).getOrThrow()
            if (endpoints.isEmpty()) return@runSuspendCatching PublicPaykitPaymentResult.NoEndpoint

            val payable = endpoints.filter { isPayable(it) }
            if (payable.isEmpty()) return@runSuspendCatching PublicPaykitPaymentResult.NotOpened

            PublicPaykitPaymentResult.Opened(paymentRequest(payable), endpoints = payable)
        }
    }

    suspend fun hasPayablePublicEndpoint(publicKey: String): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            fetchPublicEndpoints(publicKey).getOrThrow().any { isPayable(it) }
        }
    }

    suspend fun payableEndpoints(endpoints: List<Endpoint>): List<Endpoint> = withContext(ioDispatcher) {
        endpoints.filter { isPayable(it) }
    }

    suspend fun syncPublishedEndpoints(publish: Boolean): Result<Unit> =
        syncPublishedEndpoints(publish, Priority.Ordered)

    internal suspend fun syncPublishedEndpoints(
        publish: Boolean,
        appSyncPriority: Priority,
        isStillCurrent: (() -> Boolean)? = null,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (!publish) {
                withdrawPublishedEndpoints(appSyncPriority, isStillCurrent)
                return@runSuspendCatching
            }

            val signIn = pubkyRepo.currentSignIn() ?: return@runSuspendCatching
            val canPublish = { pubkyRepo.isCurrent(signIn) && isStillCurrent?.invoke() != false }
            if (!isAutomaticPublicationAllowed(canPublish)) return@runSuspendCatching
            val refresh = EndpointRefresh(signIn, lastAcknowledgedPublication.get())
            val desired = buildWalletEndpoints(signIn.publicKey, canPublish, refresh = true)
            if (!isAutomaticPublicationAllowed(canPublish)) return@runSuspendCatching
            syncPaykitApp(priority = appSyncPriority) { isAutomaticPublicationAllowed(canPublish) }.getOrThrow()
            applyPublishedEndpoints(
                desired,
                beforePublish = { markPublicationPending(canPublish) },
                acknowledge = { current ->
                    acknowledgePublishedEndpoints(desired, signIn.publicKey) { current() && canPublish() }
                },
                canPublish = { isAutomaticPublicationAllowed(canPublish) },
                refresh = refresh,
            )
            Unit
        }
    }

    suspend fun syncCurrentPublishedEndpoints(
        forceRefreshLightning: Boolean = false,
        requireEndpoint: Boolean = false,
        canPublish: () -> Boolean = { true },
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            pubkyRepo.isRestoringSession.first { !it }
            val signIn = pubkyRepo.currentSignIn() ?: return@runSuspendCatching
            val ownsPublication = { pubkyRepo.isCurrent(signIn) && canPublish() }
            if (!isAutomaticPublicationAllowed(ownsPublication)) return@runSuspendCatching
            val requestedRefresh = currentLightningRefresh()
            val refresh = EndpointRefresh(
                signIn,
                lastAcknowledgedPublication.get(),
                reuseMatching = !forceRefreshLightning && requestedRefresh == null,
            )
            val desired = buildWalletEndpoints(
                publicKey = signIn.publicKey,
                canPublish = ownsPublication,
                refresh = false,
                forceRefreshLightning = forceRefreshLightning && requestedRefresh == null,
                requireEndpoint = requireEndpoint,
                lightningRefresh = requestedRefresh,
            )
            if (!isAutomaticPublicationAllowed(ownsPublication)) return@runSuspendCatching
            syncPaykitApp(priority = Priority.Background) {
                isAutomaticPublicationAllowed(ownsPublication)
            }.getOrThrow()
            val published = applyPublishedEndpoints(
                desired,
                beforePublish = { markPublicationPending(ownsPublication) },
                acknowledge = { current ->
                    acknowledgePublishedEndpoints(desired, signIn.publicKey) { current() && ownsPublication() }
                },
                canPublish = { isAutomaticPublicationAllowed(ownsPublication) },
                refresh = refresh,
            )
            if (published) {
                if (isAutomaticPublicationAllowed(ownsPublication) &&
                    requestedRefresh != null && currentLightningRefresh() === requestedRefresh
                ) {
                    pendingLightningRefresh.compareAndSet(requestedRefresh, null)
                }
            }
        }
    }

    suspend fun refreshPublishedBolt11ForPayment(
        paymentHash: String,
        canPublish: () -> Boolean = { true },
        isStillCurrent: () -> Boolean = { true },
        admitPublication: suspend (suspend () -> Unit) -> Unit,
    ): Result<Unit> {
        val signIn = pubkyRepo.currentSignIn() ?: return Result.success(Unit)
        return withContext(ioDispatcher) {
            runSuspendCatching {
                val ownsInvoice = { pubkyRepo.isCurrent(signIn) && isStillCurrent() }
                val ownsPublication = { ownsInvoice() && canPublish() }
                if (!ownsInvoice()) return@runSuspendCatching
                val settings = settingsStore.data.first()
                if (!settings.sharesPublicPaykitEndpoints) return@runSuspendCatching
                if (settings.publicPaykitBolt11PaymentHash != paymentHash) return@runSuspendCatching
                val refresh = EndpointRefresh(signIn, lastAcknowledgedPublication.get(), reuseMatching = false)

                // Keep the paid invoice invalidated even when preparation must wait for teardown or sharing.
                clearPublicBolt11Metadata(
                    publicationPending = true,
                    canClear = { ownsInvoice() && it.publicPaykitBolt11PaymentHash == paymentHash },
                )
                admitPublication {
                    if (isAutomaticPublicationAllowed(ownsPublication)) {
                        val desired = buildWalletEndpoints(signIn.publicKey, ownsPublication, refresh = true)
                        applyPublishedEndpoints(
                            desired,
                            beforePublish = { markPublicationPending(ownsPublication) },
                            acknowledge = { current ->
                                acknowledgePublishedEndpoints(desired, signIn.publicKey) {
                                    current() && ownsPublication()
                                }
                            },
                            canPublish = { isAutomaticPublicationAllowed(ownsPublication) },
                            refresh = refresh,
                        )
                    }
                }
            }
        }
    }

    private suspend fun fetchPublicEndpoints(publicKey: String): Result<List<Endpoint>> = withContext(ioDispatcher) {
        runSuspendCatching {
            val normalizedKey = PubkyPublicKeyFormat.normalized(publicKey) ?: publicKey
            paykitSdkService.resolvePublicContactPayment(
                counterparty = normalizedKey,
            ).payableEndpoints
                .mapNotNull { parseContactEndpoint(it.identifier, it.payload)?.copy(appId = it.appId) }
                .sortedBy { endpoint -> payablePreferenceOrder.indexOf(endpoint.methodId) }
        }
    }

    suspend fun syncPaykitApp(
        privateSharingEnabled: Boolean? = null,
        canSync: (suspend () -> Boolean)? = null,
    ): Result<Unit> = syncPaykitApp(privateSharingEnabled, Priority.Ordered, canSync)

    internal suspend fun syncPaykitApp(
        privateSharingEnabled: Boolean? = null,
        priority: Priority,
        canSync: (suspend () -> Boolean)? = null,
    ): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (canSync?.invoke() == false) return@runSuspendCatching
            if (canSync == null) {
                paykitSdkService.syncPaykitApp(privatePaymentsEnabled = privateSharingEnabled, priority = priority)
            } else {
                paykitSdkService.syncPaykitApp(privateSharingEnabled, priority, canSync)
            }
            Unit
        }
    }

    private suspend fun withdrawPublishedEndpoints(priority: Priority, isStillCurrent: (() -> Boolean)?) {
        val ownsSettings: (SettingsData) -> Boolean = {
            isStillCurrent == null || (!it.sharesPublicPaykitEndpoints && isStillCurrent())
        }
        val canWithdraw: suspend () -> Boolean = { ownsSettings(settingsStore.data.first()) }
        var removed = false
        val endpointError = runSuspendCatching {
            removed = applyPublishedEndpoints(emptyList(), canPublish = canWithdraw)
            if (removed) clearPublicBolt11Metadata(canClear = ownsSettings)
        }.exceptionOrNull()
        if (endpointError?.isWalletWipeInProgress() == true) throw endpointError
        val appResult = runSuspendCatching {
            if (!canWithdraw()) return@runSuspendCatching false
            if (isStillCurrent == null) {
                syncPaykitApp(priority = priority).getOrThrow()
                true
            } else {
                paykitSdkService.syncPaykitApp(
                    privatePaymentsEnabled = null,
                    priority = priority,
                    canSync = canWithdraw,
                )
            }
        }
        if (endpointError != null) {
            appResult.exceptionOrNull()?.let(endpointError::addSuppressed)
            throw endpointError
        }
        if (!appResult.getOrThrow() || !removed) return
        settingsStore.update { if (ownsSettings(it)) it.copy(publicPaykitCleanupPending = false) else it }
    }

    private suspend fun isAutomaticPublicationAllowed(canPublish: () -> Boolean): Boolean =
        settingsStore.data.first().sharesPublicPaykitEndpoints && canPublish()

    private suspend fun applyPublishedEndpoints(
        desiredEndpoints: List<Endpoint>,
        beforePublish: suspend () -> Unit = {},
        acknowledge: suspend (() -> Boolean) -> Unit = {},
        canPublish: suspend () -> Boolean = { true },
        refresh: EndpointRefresh? = null,
    ): Boolean =
        publishMutex.withLock {
            if (!canPublish()) return@withLock false
            requireCurrentPublicKey()
            beforePublish()
            if (!canPublish()) return@withLock false
            val previous = lastAcknowledgedPublication.get()
            val reusable = refresh?.reusableResult(previous, desiredEndpoints)
            val result = paykitSdkService.syncPublicEndpointsWithEpoch(desiredEndpoints, canPublish, reusable)
                ?: return@withLock false
            val report = result.report
            report.failed.forEach { failure ->
                Logger.warn(
                    "Failed to sync public Paykit endpoint '${failure.identifier}': ${failure.error}",
                    context = "PublicPaykitRepo",
                )
            }
            if (report.failed.isNotEmpty()) throw PublicPaykitError.PublicationFailed
            val stillCurrent = { paykitSdkService.publicEndpointSyncEpoch() == result.epoch }
            acknowledge(stillCurrent)
            // Only an acknowledged SDK write can satisfy overlapping refreshes. A later reconciliation
            // still checks remote state, and the SDK rejects results invalidated by a direct withdrawal.
            if (refresh != null && result !== reusable && canPublish() && stillCurrent()) {
                lastAcknowledgedPublication.set(EndpointPublication(refresh.signIn, desiredEndpoints, result))
            }
            stillCurrent()
        }

    private suspend fun requireCurrentPublicKey(): String {
        val currentPublicKey = pubkyRepo.publicKey.value
            ?: pubkyRepo.currentPublicKey().getOrThrow()
        if (currentPublicKey == null) throw PublicPaykitError.SessionNotActive

        return currentPublicKey
    }

    private suspend fun markPublicationPending(canPublish: () -> Boolean) {
        settingsStore.update {
            if (it.sharesPublicPaykitEndpoints && canPublish()) {
                it.copy(publicPaykitCleanupPending = true)
            } else {
                it
            }
        }
    }

    private suspend fun acknowledgePublishedEndpoints(
        endpoints: List<Endpoint>,
        publicKey: String,
        canPublish: () -> Boolean,
    ) {
        if (!canPublish()) return
        val publishedInvoice = endpoints.firstOrNull { it.methodId == MethodId.Bolt11 }?.value.orEmpty()
        val publishedOnchain = endpoints.firstOrNull { it.methodId.isOnchain }
        val acknowledge: suspend (Boolean) -> Unit = { addressMatches ->
            settingsStore.update {
                if (it.sharesPublicPaykitEndpoints && canPublish()) {
                    val usdtPending = isUsdtPaymentOptionEnabled(it, usdtRepo.state.value) &&
                        endpoints.none { endpoint -> endpoint.methodId == MethodId.UsdtArbitrum }
                    val onchainPending =
                        if (isOnchainPaymentOptionEnabled(it)) !addressMatches else publishedOnchain != null
                    it.copy(
                        publicPaykitCleanupPending = it.publicPaykitBolt11 != publishedInvoice ||
                            (publishedInvoice.isNotEmpty() && isSparkReplacementPending) ||
                            usdtPending || onchainPending,
                    )
                } else {
                    it
                }
            }
        }
        if (publishedOnchain == null) {
            acknowledge(false)
        } else {
            addressReservationRepo.withPublicAddressMatch(publicKey, publishedOnchain.value, acknowledge)
        }
    }

    private suspend fun buildWalletEndpoints(
        publicKey: String,
        canPublish: () -> Boolean,
        refresh: Boolean,
        forceRefreshLightning: Boolean = false,
        requireEndpoint: Boolean = true,
        lightningRefresh: LightningRefresh? = null,
    ): List<Endpoint> {
        val settings = settingsStore.data.first()
        val includeLightning = isLightningPaymentOptionEnabled(settings)
        val includeOnchain = isOnchainPaymentOptionEnabled(settings)

        // Only an invoice Spark can't make needs the node. Savings are published without it, and a later refresh adds
        // the invoice.
        val isNodeMissing = refresh && includeLightning && !lightningRepo.canReceiveWithSpark() &&
            lightningRepo.executeWhenNodeRunning(operationName = "sync public Paykit endpoints") {
                Result.success(Unit)
            }.onFailure { if (!includeOnchain) throw it }.isFailure
        val endpoints = mutableListOf<Endpoint>()
        if (includeLightning && !isNodeMissing) {
            buildPublicBolt11Endpoint(forceRefreshLightning, lightningRefresh)?.let { endpoints += it }
        } else if (!includeLightning) {
            clearPublicBolt11Metadata()
        }

        val onchainAddress = if (includeOnchain) {
            if (!isAutomaticPublicationAllowed(canPublish)) return emptyList()
            addressReservationRepo.currentOrRotatedPublicAddress(publicKey)
                // Lightning is published without savings that cannot give an address yet; a later refresh adds it
                .getOrElse { if (endpoints.isNotEmpty() && it.isOnchainWalletWaiting()) null else throw it }
        } else {
            null
        }
        if (onchainAddress != null) {
            // A prior acknowledgement may have cleared repair while this reservation was being delivered.
            withContext(NonCancellable) {
                markPublicationPending(canPublish)
            }
            currentCoroutineContext().ensureActive()
            if (!isAutomaticPublicationAllowed(canPublish)) return emptyList()
            val methodId = onchainMethodId(onchainAddress)
            endpoints += Endpoint(
                methodId = methodId,
                value = onchainAddress,
                rawPayload = serializePayload(onchainAddress),
            )
        }

        if (isUsdtPaymentOptionEnabled(settings, usdtRepo.state.value)) {
            usdtRepo.paymentEndpoint().onSuccess { endpoints += it }.onFailure {
                if (it is CancellationException) throw it
                currentCoroutineContext().ensureActive()
                Logger.warn("Deferred USDT endpoint preparation", context = "PublicPaykitRepo")
            }
        }

        if (endpoints.isEmpty() && requireEndpoint) throw PublicPaykitError.NoSupportedEndpoint

        return endpoints
    }

    private suspend fun buildPublicBolt11Endpoint(
        forceRefreshLightning: Boolean = false,
        lightningRefresh: LightningRefresh? = null,
    ): Endpoint? = invoiceMutex.withLock {
        if (lightningRefresh?.invalidateInvoice == true && currentLightningRefresh() === lightningRefresh) {
            clearPublicBolt11Metadata(publicationPending = true)
            lightningRefresh.invalidateInvoice = false
        }
        preparePublicBolt11Endpoint(forceRefreshLightning)
    }

    private suspend fun preparePublicBolt11Endpoint(forceRefreshLightning: Boolean): Endpoint? {
        if (!lightningRepo.canReceive()) {
            clearPublicBolt11Metadata()
            return null
        }

        val settings = settingsStore.data.first()
        val cachedBolt11 = settings.publicPaykitBolt11
        val shouldReuseCachedBolt11 = !forceRefreshLightning &&
            cachedBolt11.isNotBlank() &&
            !settings.shouldRefreshPublicBolt11(clock.now().toEpochMilliseconds())
        var cachedEndpoint: Endpoint? = null
        if (shouldReuseCachedBolt11) {
            if (!hasLightningRouteHints(cachedBolt11)) {
                clearPublicBolt11Metadata()
            } else {
                cachedEndpoint = Endpoint(
                    methodId = MethodId.Bolt11,
                    value = cachedBolt11,
                    rawPayload = serializePayload(cachedBolt11),
                )
                if (!lightningRepo.needsSparkInvoice(cachedBolt11, settings.publicPaykitBolt11PaymentHash)) {
                    isSparkReplacementPending = false
                    return cachedEndpoint
                }
            }
        }

        // A failed Spark replacement keeps the cached invoice, so the other endpoints still publish
        return runSuspendCatching { createPublicBolt11Endpoint() }.onSuccess {
            isSparkReplacementPending = false
        }.getOrElse {
            if (cachedEndpoint == null) throw it
            isSparkReplacementPending = true
            Logger.warn(
                "Kept the cached public invoice after its Spark replacement failed",
                it,
                context = "PublicPaykitRepo",
            )
            cachedEndpoint
        }
    }

    private suspend fun createPublicBolt11Endpoint(): Endpoint? {
        val bolt11 = lightningRepo.createInvoice(
            amountSats = null,
            description = "",
            expirySeconds = publicBolt11Expiry.inWholeSeconds.toUInt(),
            isContactEndpoint = true,
        ).getOrThrow()
        val invoice = (coreService.decode(bolt11) as? Scanner.Lightning)?.invoice
            ?: throw PublicPaykitError.InvalidPayload
        if (!hasLightningRouteHints(bolt11)) {
            clearPublicBolt11Metadata()
            return null
        }
        val expiresAtMillis = clock.now().plus(publicBolt11Expiry).toEpochMilliseconds()

        settingsStore.update {
            it.copy(
                publicPaykitCleanupPending = true,
                publicPaykitBolt11 = bolt11,
                publicPaykitBolt11PaymentHash = invoice.paymentHash.toHex(),
                publicPaykitBolt11ExpiresAtMillis = expiresAtMillis,
            )
        }

        return Endpoint(
            methodId = MethodId.Bolt11,
            value = bolt11,
            rawPayload = serializePayload(bolt11),
        )
    }

    private suspend fun clearPublicBolt11Metadata(
        publicationPending: Boolean = false,
        canClear: (SettingsData) -> Boolean = { true },
    ) {
        settingsStore.update {
            if (!canClear(it)) return@update it
            it.copy(
                publicPaykitBolt11 = "",
                publicPaykitBolt11PaymentHash = "",
                publicPaykitBolt11ExpiresAtMillis = 0,
                publicPaykitCleanupPending = it.publicPaykitCleanupPending || publicationPending,
            )
        }
    }

    private fun SettingsData.shouldRefreshPublicBolt11(nowMillis: Long): Boolean {
        if (publicPaykitBolt11PaymentHash.isBlank()) return true
        if (publicPaykitBolt11ExpiresAtMillis <= 0) return true

        val refreshAtMillis = publicPaykitBolt11ExpiresAtMillis - publicBolt11RefreshWindow.inWholeMilliseconds
        return nowMillis >= refreshAtMillis
    }

    private suspend fun isPayable(endpoint: Endpoint): Boolean = runSuspendCatching {
        when (endpoint.methodId) {
            MethodId.UsdtArbitrum -> Env.isUsdtEnabled && PaykitUsdt.address(endpoint.rawPayload) != null
            MethodId.Bolt11 -> {
                val scan = coreService.decode(endpoint.paymentRequest) as? Scanner.Lightning
                    ?: return@runSuspendCatching false
                !scan.invoice.isExpired &&
                    !NetworkValidationHelper.isNetworkMismatch(scan.invoice.networkType.toNetwork(), Env.network)
            }
            MethodId.Lnurl -> coreService.decode(endpoint.paymentRequest) is Scanner.LnurlPay
            MethodId.P2tr,
            MethodId.P2wpkh,
            MethodId.P2sh,
            MethodId.P2pkh,
            -> {
                val scan = coreService.decode(endpoint.paymentRequest) as? Scanner.OnChain
                    ?: return@runSuspendCatching false
                val address = validateBitcoinAddress(scan.invoice.address)
                !NetworkValidationHelper.isNetworkMismatch(address.network.toNetwork(), Env.network)
            }
        }
    }.getOrDefault(false)
}

data class Endpoint(
    val methodId: MethodId,
    val value: String,
    val min: String? = null,
    val max: String? = null,
    val rawPayload: String,
    val appId: String? = null,
) {
    val paymentRequest: String
        get() = if (methodId == MethodId.UsdtArbitrum) PaykitUsdt.paymentUri(value) else value
}

enum class MethodId(
    private val fixedRawValue: String? = null,
    private val onchainEndpoint: String? = null,
    val isOnchain: Boolean = false,
    val isBitkitManaged: Boolean = false,
) {
    UsdtArbitrum(fixedRawValue = "usdt-arbitrum-address", isBitkitManaged = true),
    Bolt11(fixedRawValue = "btc-lightning-bolt11", isBitkitManaged = true),
    Lnurl(fixedRawValue = "btc-lightning-lnurl"),
    P2tr(onchainEndpoint = "p2tr", isOnchain = true, isBitkitManaged = true),
    P2wpkh(onchainEndpoint = "p2wpkh", isOnchain = true, isBitkitManaged = true),
    P2sh(onchainEndpoint = "p2sh", isOnchain = true, isBitkitManaged = true),
    P2pkh(onchainEndpoint = "p2pkh", isOnchain = true, isBitkitManaged = true),
    ;

    val rawValue: String
        get() = rawValueForNetwork(Env.network)

    fun rawValueForNetwork(network: Network): String {
        fixedRawValue?.let { return it }
        val endpoint = checkNotNull(onchainEndpoint)
        val rail = when (network) {
            Network.BITCOIN -> "bitcoin"
            Network.REGTEST -> "regtest"
            Network.TESTNET -> "testnet"
            Network.SIGNET -> "signet"
        }
        return "btc-$rail-$endpoint"
    }

    companion object {
        fun fromRawValue(
            value: String,
            network: Network = Env.network,
        ): MethodId? = entries.firstOrNull { it.rawValueForNetwork(network) == value }
    }
}
