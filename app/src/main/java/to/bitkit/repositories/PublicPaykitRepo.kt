package to.bitkit.repositories

import androidx.annotation.VisibleForTesting
import com.synonym.bitkitcore.Scanner
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PublicEndpoint
import com.synonym.paykit.PublicationState
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletNotice
import com.synonym.paykit.WalletNoticeKind
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.Event
import to.bitkit.data.PubkyStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.CoreService
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitRecordReadOwed
import to.bitkit.services.paykit.PaykitUsdtLiveRail
import to.bitkit.services.paykit.PaykitUsdtProfile
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The wallet's public payment endpoints on Paykit v0.2: the Lightning invoice, the on-chain address and the USDT
 * address the user's settings share, offered to anyone through the signed app record. Kept current from the feed,
 * after each receive.
 */
@Singleton
class PublicPaykitRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val settingsStore: SettingsStore,
    private val lightningRepo: LightningRepo,
    private val coreService: CoreService,
    private val usdtRepo: UsdtRepo,
    private val usdtRail: Lazy<PaykitUsdtLiveRail>,
    private val addressReservationRepo: PrivatePaykitAddressReservationRepo,
    private val pubkyStore: PubkyStore,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "PublicPaykitRepo"
        private const val CHANGE_PENDING_CODE = "public_endpoint_change_pending"

        /** How long a published invoice is valid. */
        private val PUBLIC_BOLT11_EXPIRY = 24.hours

        /** How long before its expiry a published invoice is replaced. */
        private val PUBLIC_BOLT11_REFRESH_WINDOW = 30.minutes

        @VisibleForTesting
        internal var lightningRouteHintsValidator: ((String) -> Boolean)? = null

        fun isLightningPaymentOptionEnabled(settings: SettingsData): Boolean = settings.publicPaykitLightningEnabled

        fun isOnchainPaymentOptionEnabled(settings: SettingsData): Boolean = settings.publicPaykitOnchainEnabled

        fun isUsdtPaymentOptionEnabled(settings: SettingsData, wallet: UsdtWalletState): Boolean =
            settings.isUsdtEnabled(wallet) && settings.publicPaykitUsdtEnabled

        fun hasLightningRouteHints(bolt11: String): Boolean = lightningRouteHintsValidator?.invoke(bolt11)
            ?: runCatching { Bolt11Invoice.fromStr(bolt11).routeHints().any { it.isNotEmpty() } }.getOrDefault(false)

        /** Whether the published invoice is due to be replaced before it expires. */
        fun isPublicBolt11Due(settings: SettingsData, nowMs: Long): Boolean =
            settings.sharesPublicPaykitEndpoints && isLightningPaymentOptionEnabled(settings) &&
                settings.publicPaykitBolt11.isNotBlank() &&
                nowMs >= settings.publicPaykitBolt11ExpiresAtMillis - PUBLIC_BOLT11_REFRESH_WINDOW.inWholeMilliseconds

        fun publicationName(state: PublicationState): String = when (state) {
            PublicationState.Published -> "published"
            is PublicationState.Owed -> "owed"
            PublicationState.AwaitingRead -> "awaiting_read"
            PublicationState.AwaitingRecord -> "awaiting_record"
            PublicationState.NotPublishing -> "not_publishing"
            PublicationState.NothingAccepted -> "nothing_accepted"
            PublicationState.Superseded -> "superseded"
            is PublicationState.Unchecked -> "unchecked"
            PublicationState.Other -> "other"
        }

        /** Paykit kept the edit and signs it once what stopped its signing clears (host guide, wallet errors). */
        fun isChangePending(error: Throwable): Boolean = when (error) {
            is WalletException.NeedsUser -> error.failure.code() == CHANGE_PENDING_CODE
            is WalletException.Recovery -> error.failure.code() == CHANGE_PENDING_CODE
            else -> false
        }
    }

    private val mutex = Mutex()

    @Volatile
    private var isSyncOwed = true

    // An offer Paykit holds unsigned: sending it again changes nothing, so it waits for the signing.
    @Volatile
    private var pendingOffer: Set<PublicEndpoint>? = null

    // The USDT setting the last published offer followed; a change to it publishes again.
    @Volatile
    private var publishedUsdt: Boolean? = null

    /** Asks the next pass after a receive to bring the offer in line with the settings. */
    fun requestSync() {
        isSyncOwed = true
    }

    /** Public payments are always on for a profile set up in this app, as in 3.2.0. */
    suspend fun enableForNewProfile(): Result<Unit> = setPublicEnabled(true)

    suspend fun setPublicEnabled(isEnabled: Boolean): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (isEnabled && !isPaykitUiEnabled()) throw PublicPaykitError.PaykitDisabled()
            settingsStore.update {
                it.copy(hasConfirmedPublicPaykitEndpoints = isEnabled, sharesPublicPaykitEndpoints = isEnabled)
            }
            requestSync()
        }
    }

    /** Replaces the published invoice once it is paid, and checks the address after an on-chain receive. */
    internal suspend fun watchReceipts() {
        lightningRepo.nodeEvents.collect { event ->
            when (event) {
                is Event.PaymentReceived -> {
                    val settings = settingsStore.data.first()
                    if (event.paymentHash != settings.publicPaykitBolt11PaymentHash) return@collect
                    clearPublicBolt11()
                    requestSync()
                }

                // The invoice's route hints changed with the channel.
                is Event.ChannelReady, is Event.ChannelClosed -> {
                    clearPublicBolt11()
                    requestSync()
                }

                is Event.OnchainTransactionReceived, is Event.OnchainTransactionConfirmed -> requestSync()
                else -> Unit
            }
        }
    }

    /** Runs after each receive: publishes the offer the settings ask for when it is owed or its invoice is due. */
    internal suspend fun syncIfOwed(wallet: NativeWallet) = withContext(ioDispatcher) {
        mutex.withLock {
            val settings = settingsStore.data.first()
            val sharesUsdt = isUsdtPaymentOptionEnabled(settings, usdtRepo.state.value)
            val isDue = isSyncOwed || isPublicBolt11Due(settings, clock.nowMs()) || sharesUsdt != publishedUsdt
            if (!isDue) return@withLock
            if (!hasRemovedLegacyEndpoints(wallet)) return@withLock
            isSyncOwed = false
            runSuspendCatching { sync(wallet, settings) }
                .onSuccess { if (it) publishedUsdt = sharesUsdt else isSyncOwed = true }
                .onFailure {
                    isSyncOwed = true
                    Logger.warn("Failed to sync public endpoints: '${PaykitWalletService.describe(it)}'", context = TAG)
                }
        }
    }

    /** Withdraws every public endpoint and drops the invoice, as every profile teardown and the wipe do. */
    internal suspend fun withdraw(wallet: NativeWallet) = withContext(ioDispatcher) {
        mutex.withLock {
            if (wallet.ownPublicEndpoints().isNotEmpty()) publish(wallet, emptyList())
            clearPublicBolt11()
            publishedUsdt = null
            isSyncOwed = true
        }
    }

    /**
     * A change of the public endpoints saved unsigned before a restart wasn't published (host guide, "Publish a
     * public endpoint"): each withdrawn endpoint is withdrawn again, the next pass offers what the settings share,
     * and the notice is acknowledged. Returns false for another notice.
     */
    internal suspend fun handleNotice(wallet: NativeWallet, notice: WalletNotice): Boolean {
        if (notice.kind != WalletNoticeKind.PUBLIC_ENDPOINT_CHANGE_NOT_PUBLISHED) return false
        withContext(ioDispatcher) {
            mutex.withLock {
                notice.endpointsWithdrawn.forEach { identifier ->
                    PaykitRecordReadOwed.retrying(receive = { wallet.receive() }) {
                        wallet.removePublicEndpoint(identifier)
                    }
                }
            }
            Logger.info(
                "Handled an unpublished public endpoint change: withdrawn '${notice.endpointsWithdrawn}', " +
                    "offered '${notice.endpointsOffered}', changed '${notice.endpointsChanged}'",
                context = TAG,
            )
            requestSync()
            wallet.acknowledgeNotice(notice.id)
        }
        return true
    }

    // Foundation removes the v0.1 endpoint files once per identity; until it has, a 3.2.0 payer could read them beside
    // the new ones, so the offer waits.
    private suspend fun hasRemovedLegacyEndpoints(wallet: NativeWallet): Boolean {
        val identity = PubkyPublicKeyFormat.fromBytes(wallet.identity()) ?: return false
        return pubkyStore.data.first().hasRemovedLegacyPaykitEndpoints(identity)
    }

    private suspend fun sync(wallet: NativeWallet, settings: SettingsData): Boolean {
        val held = wallet.ownPublicEndpoints()
        val desired = if (settings.sharesPublicPaykitEndpoints && isPaykitUiEnabled()) {
            offer(wallet, settings) ?: return false
        } else {
            emptyList()
        }
        return publish(wallet, desired, held)
    }

    private suspend fun publish(
        wallet: NativeWallet,
        desired: List<PublicEndpoint>,
        held: List<PublicEndpoint>? = null,
    ): Boolean {
        val wanted = desired.toSet()
        if ((held ?: wallet.ownPublicEndpoints()).toSet() == wanted) {
            pendingOffer = null
            return true
        }
        if (wanted == pendingOffer) return false
        val state = runSuspendCatching {
            // No deadline: a cutoff would withdraw the on-chain and USDT endpoints with the invoice.
            PaykitRecordReadOwed.retrying(receive = { wallet.receive() }) { wallet.setPublicEndpoints(desired, null) }
        }.getOrElse {
            if (!isChangePending(it)) throw it
            pendingOffer = wanted
            Logger.info("Kept a public endpoint change pending until Paykit signs it", context = TAG)
            return false
        }
        pendingOffer = null
        Logger.info("Set '${desired.size}' public endpoints: '${publicationName(state)}'", context = TAG)
        return state == PublicationState.Published
    }

    private suspend fun offer(wallet: NativeWallet, settings: SettingsData): List<PublicEndpoint>? {
        // The invoice and the address need the node; the feed goes on and the next pass tries again.
        if (!lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) return null
        val endpoints = mutableListOf<PublicEndpoint>()
        if (isLightningPaymentOptionEnabled(settings)) {
            publicBolt11()?.let { endpoints += PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, it) }
        } else {
            clearPublicBolt11()
        }
        if (isOnchainPaymentOptionEnabled(settings)) {
            val identity = PubkyPublicKeyFormat.fromBytes(wallet.identity()) ?: return null
            val address = addressReservationRepo.currentOrRotatedPublicAddress(identity).getOrThrow()
            PaykitBitcoin.onchainIdentifier(address)?.let { endpoints += PublicEndpoint(it, address) }
        }
        if (isUsdtPaymentOptionEnabled(settings, usdtRepo.state.value)) {
            runSuspendCatching { usdtRail.get().ownAddress() }
                .onSuccess { endpoints += PublicEndpoint(PaykitUsdtProfile.IDENTIFIER, it) }
                // Left out until the address reads again, without holding back the others, as in 3.2.0.
                .onFailure { Logger.warn("Deferred USDT endpoint preparation", it, context = TAG) }
        }
        return endpoints
    }

    private suspend fun publicBolt11(): String? {
        if (!lightningRepo.canReceive()) {
            clearPublicBolt11()
            return null
        }
        val settings = settingsStore.data.first()
        val cached = settings.publicPaykitBolt11.takeIf {
            it.isNotBlank() && settings.publicPaykitBolt11PaymentHash.isNotBlank() &&
                !isPublicBolt11Due(settings, clock.nowMs()) && hasLightningRouteHints(it)
        }
        if (cached != null && !lightningRepo.needsSparkInvoice(cached, settings.publicPaykitBolt11PaymentHash)) {
            return cached
        }
        // A failed Spark replacement keeps the cached invoice, so the other endpoints still publish.
        return runSuspendCatching { createPublicBolt11() }.getOrElse {
            if (cached == null) throw it
            Logger.warn("Kept the cached public invoice after its Spark replacement failed", it, context = TAG)
            requestSync()
            cached
        }
    }

    private suspend fun createPublicBolt11(): String? {
        val bolt11 = lightningRepo.createInvoice(
            amountSats = null,
            description = "",
            expirySeconds = PUBLIC_BOLT11_EXPIRY.inWholeSeconds.toUInt(),
            isContactEndpoint = true,
        ).getOrThrow()
        val invoice = requireNotNull((coreService.decode(bolt11) as? Scanner.Lightning)?.invoice) {
            "Invalid public invoice"
        }
        if (!hasLightningRouteHints(bolt11)) {
            clearPublicBolt11()
            return null
        }
        val expiresAtMillis = clock.nowMs() + PUBLIC_BOLT11_EXPIRY.inWholeMilliseconds
        settingsStore.update {
            it.copy(
                publicPaykitBolt11 = bolt11,
                publicPaykitBolt11PaymentHash = invoice.paymentHash.toHex(),
                publicPaykitBolt11ExpiresAtMillis = expiresAtMillis,
            )
        }
        return bolt11
    }

    private suspend fun clearPublicBolt11() {
        settingsStore.update {
            it.copy(publicPaykitBolt11 = "", publicPaykitBolt11PaymentHash = "", publicPaykitBolt11ExpiresAtMillis = 0)
        }
    }

    private suspend fun isPaykitUiEnabled(): Boolean =
        PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitEnabled.first())
}

sealed class PublicPaykitError(message: String) : AppError(message) {
    class PaykitDisabled : PublicPaykitError("Paykit is disabled")
}
