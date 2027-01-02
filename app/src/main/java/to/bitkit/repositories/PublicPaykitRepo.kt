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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import to.bitkit.services.paykit.PaykitUsdtLiveRail
import to.bitkit.services.paykit.PaykitUsdtProfile
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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
    private val pubkyRepo: Lazy<PubkyRepo>,
    private val backupRepo: Lazy<BackupRepo>,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "PublicPaykitRepo"
        private const val CHANGE_PENDING_CODE = "public_endpoint_change_pending"

        /** Invoices made for one offer when a clear overtakes the first. */
        private const val BOLT11_ATTEMPTS = 2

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
            is WalletException.RetryLater -> error.failure.code() == CHANGE_PENDING_CODE
            is WalletException.Recovery -> error.failure.code() == CHANGE_PENDING_CODE
            else -> false
        }
    }

    private val nodeScope = CoroutineScope(ioDispatcher + SupervisorJob())

    private val mutex = Mutex()

    private val isSyncOwed = AtomicBoolean(true)

    // An offer Paykit holds unsigned: sending it again changes nothing, so it waits for the signing.
    @Volatile
    private var pendingOffer: Set<PublicEndpoint>? = null

    // The USDT setting the last published offer followed; a change to it publishes again.
    @Volatile
    private var publishedUsdt: Boolean? = null

    // The address types monitored when the last offer was published: an address of a type no longer monitored is
    // replaced, so a change to them publishes again.
    @Volatile
    private var publishedAddressTypes: Set<String>? = null

    // Whether the wallet could receive over Lightning when the last offer was published: Spark connects after the
    // node starts, so the invoice joins the offer once it can.
    @Volatile
    private var publishedCanReceive: Boolean? = null

    // Whether the node ran when the last offer was published: without it the address can't be checked, so its start
    // publishes again.
    @Volatile
    private var publishedNodeRunning: Boolean? = null

    // Whether Spark was exiting when the last offer was published: it takes no payment then, so its invoice goes down.
    @Volatile
    private var publishedSparkExiting: Boolean? = null

    // Whether the last offer was made with sharing on and the profile set up: a remote profile deletion sets the
    // profile back to setup, so a change to either publishes again and withdraws.
    @Volatile
    private var publishedShares: Boolean? = null

    // Moved on by every clear of the invoice, so an invoice made before a clear is never saved after it.
    private val bolt11Generation = AtomicLong(0L)

    // Withdrawn for a teardown: no pass publishes again until the wallet opens next.
    @Volatile
    private var isWithdrawn = false

    // Set until the empty offer is really published, so a withdrawal that failed or gave up is tried again.
    @Volatile
    private var isWithdrawalOwed = false

    // The pass under way, which a withdrawal ends: making its invoice or reading its address would take up the time a
    // teardown has.
    @Volatile
    private var pass: Job? = null

    /** Whether the homeserver took the public endpoints down and nothing was published since. */
    val isTakenDown: Boolean get() = isWithdrawn && !isWithdrawalOwed

    // A profile deletion halts by itself: a wallet that opens during one ends the withdrawal it began with.
    private fun isHalted() = isWithdrawn || backupRepo.get().isWiping.value ||
        backupRepo.get().isRestoreInProgress() || pubkyRepo.get().isDeletingProfile()

    /** Asks the next pass after a receive to bring the offer in line with the settings. */
    fun requestSync() = isSyncOwed.set(true)

    /** Lets an opening wallet publish again after a withdrawal, and asks its first pass to sync. */
    fun resume() {
        isWithdrawn = false
        isWithdrawalOwed = false
        // A change held unsigned before the close is Paykit's to report again; this open offers afresh.
        pendingOffer = null
        requestSync()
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
    internal suspend fun watchReceipts(onStarted: () -> Unit = {}) {
        // A receipt or channel change before this watch began went unseen: the invoice is made afresh. A failed clear
        // still leaves the watch on.
        runSuspendCatching { clearPublicBolt11() }
            .onFailure { Logger.warn("Failed to drop the public invoice as the watch began", it, context = TAG) }
        requestSync()
        onStarted()
        lightningRepo.nodeEvents.collect { event ->
            // One event that fails to read the settings leaves the watch on for the next.
            runSuspendCatching { onNodeEvent(event) }
                .onFailure { Logger.warn("Failed to follow a node event for public endpoints", it, context = TAG) }
        }
    }

    private suspend fun onNodeEvent(event: Event) {
        when (event) {
            is Event.PaymentReceived -> {
                val settings = settingsStore.data.first()
                if (!event.paymentHash.equals(settings.publicPaykitBolt11PaymentHash, ignoreCase = true)) return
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

    /**
     * Publishes or withdraws the offer at once when sharing starts or ends, as when a profile is saved, and not only
     * with the next receive. What fails stays owed, so that one tries it again.
     */
    internal suspend fun followSharing(wallet: NativeWallet) {
        combine(settingsStore.data, settingsStore.isPubkyProfileMissing) { settings, isProfileMissing ->
            settings.sharesPublicPaykitEndpoints && !isProfileMissing
        }.distinctUntilChanged().drop(1).collect {
            runSuspendCatching { syncIfOwed(wallet) }.onFailure {
                Logger.warn(
                    "Failed to publish endpoints at once: '${PaykitWalletService.describe(it)}'",
                    context = TAG,
                )
            }
        }
    }

    /** Runs after each receive: publishes the offer the settings ask for when it is owed or its invoice is due. */
    internal suspend fun syncIfOwed(wallet: NativeWallet) = withContext(ioDispatcher) {
        mutex.withLock {
            // Its own scope, so the lock is held until the pass has ended, also when the feed running it is cancelled.
            coroutineScope {
                val job = launch(start = CoroutineStart.LAZY) {
                    // Whatever fails, the next pass tries it again.
                    runSuspendCatching { syncLocked(wallet) }.onFailure { isSyncOwed.set(true) }.getOrThrow()
                }
                pass = job
                job.join()
            }
        }
    }

    private suspend fun syncLocked(wallet: NativeWallet) {
        // A sync that waited on the lock for a teardown's withdrawal publishes nothing back. A backup restore brings
        // the address reservations back late: nothing is offered from them before. A wipe under way withdraws what is
        // published, so nothing new goes out beside it.
        if (isWithdrawn && isWithdrawalOwed) {
            runSuspendCatching { withdrawLocked(wallet) }.onFailure {
                Logger.warn(
                    "Failed to withdraw public endpoints again: '${PaykitWalletService.describe(it)}'",
                    context = TAG,
                )
            }
            return
        }
        if (isHalted()) return
        // Cleared before the settings are read, so a change asked for while this pass runs gets its own pass.
        val wasOwed = isSyncOwed.getAndSet(false)
        val settings = settingsStore.data.first()
        val addressTypes = settings.addressTypesToMonitor.toSet() + settings.selectedAddressType
        val inputs = readInputs(settings)
        // A profile still being set up shares nothing yet: its owner hasn't chosen to. Nor does one this wallet
        // deleted, or one not known to be there yet.
        val shares = settings.sharesPublicPaykitEndpoints && !settingsStore.isPubkyProfileMissing.first()
        // An invoice comes due only while it is shared: a withdrawn offer leaves its stale one alone.
        val isDue = wasOwed || shares != publishedShares ||
            (shares && isPublicBolt11Due(settings, clock.nowMs())) ||
            inputs.sharesUsdt != publishedUsdt || addressTypes != publishedAddressTypes ||
            inputs.canReceive != publishedCanReceive || inputs.isNodeRunning != publishedNodeRunning ||
            inputs.isSparkExiting != publishedSparkExiting || (shares && isPublicBolt11OnOtherRail(settings))
        if (!isDue) return
        // A withdrawal goes out whether the v0.1 endpoints are gone or not.
        if ((shares && !hasRemovedLegacyEndpoints(wallet)) || isHalted()) {
            isSyncOwed.set(true)
            return
        }
        runSuspendCatching { sync(wallet, settings, inputs, shares) }
            .onSuccess {
                if (it == null) {
                    isSyncOwed.set(true)
                    return@onSuccess
                }
                // What the offer was made from, so a change since is a change from what was published.
                publishedUsdt = it.sharesUsdt
                publishedAddressTypes = addressTypes
                publishedCanReceive = it.canReceive
                publishedNodeRunning = it.isNodeRunning
                publishedSparkExiting = it.isSparkExiting
                publishedShares = shares
            }
            .onFailure {
                isSyncOwed.set(true)
                Logger.warn("Failed to sync public endpoints: '${PaykitWalletService.describe(it)}'", context = TAG)
            }
    }

    /** Withdraws every public endpoint and drops the invoice, as every profile teardown and the wipe do. */
    internal suspend fun withdraw(wallet: NativeWallet) {
        // Marked before the pass ends, so none publishes anything back even when this gives up waiting.
        isWithdrawn = true
        isWithdrawalOwed = true
        pass?.cancel()
        try {
            withContext(ioDispatcher) {
                mutex.withLock {
                    // An empty offer Paykit held unsigned before goes to it again: this is the last chance to sign it.
                    pendingOffer = null
                    withdrawLocked(wallet)
                }
            }
        } finally {
            // Dropped even when the withdrawal fails or its time runs out, also before it began, so no invoice outlives
            // the profile.
            forgetOffer()
        }
    }

    private suspend fun withdrawLocked(wallet: NativeWallet) {
        if (publish(wallet, emptyList())) isWithdrawalOwed = false
    }

    /** A teardown with no wallet to withdraw through still drops the stored invoice. */
    internal suspend fun forgetOffer() {
        // Reset first: a cancelled caller's clear throws as it returns, and the state still goes.
        pendingOffer = null
        publishedUsdt = null
        publishedAddressTypes = null
        publishedCanReceive = null
        publishedNodeRunning = null
        publishedSparkExiting = null
        publishedShares = null
        isSyncOwed.set(true)
        withContext(NonCancellable) { clearPublicBolt11() }
    }

    /**
     * A change of the public endpoints saved unsigned before a restart wasn't published (host guide, "Publish a
     * public endpoint"): each withdrawn endpoint is withdrawn again, the next pass offers what the settings share,
     * and the notice is acknowledged. One that fails leaves the notice for the next read. Returns false for another
     * notice.
     */
    internal suspend fun handleNotice(wallet: NativeWallet, notice: WalletNotice): Boolean {
        if (notice.kind != WalletNoticeKind.PUBLIC_ENDPOINT_CHANGE_NOT_PUBLISHED) return false
        withContext(ioDispatcher) {
            mutex.withLock {
                // The change held unsigned is the one not published: the next pass offers it again.
                pendingOffer = null
                notice.endpointsWithdrawn.forEach { wallet.removePublicEndpoint(it) }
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

    // The v0.1 endpoint files are removed once per identity; until they are, a 3.2.0 payer could read them beside the
    // new ones, so the offer waits. A launch removes them as it restores the session; those of a profile created,
    // signed up or restored from a backup since, or left by a failed removal, go here, tried again each pass.
    private suspend fun hasRemovedLegacyEndpoints(wallet: NativeWallet): Boolean {
        val identity = PubkyPublicKeyFormat.fromBytes(wallet.identity()) ?: return false
        if (pubkyStore.data.first().hasRemovedLegacyPaykitEndpoints(identity)) return true
        return runSuspendCatching { pubkyRepo.get().removeLegacyPaymentEndpointsFor(identity) }
            .onFailure { Logger.warn("Failed to remove Paykit v0.1 payment endpoints", it, context = TAG) }
            .getOrDefault(false)
    }

    private suspend fun readInputs(settings: SettingsData) = OfferInputs(
        sharesUsdt = isUsdtPaymentOptionEnabled(settings, usdtRepo.state.value),
        canReceive = lightningRepo.canReceive(),
        isNodeRunning = lightningRepo.lightningState.value.nodeLifecycleState.isRunning(),
        isSparkExiting = lightningRepo.isSparkExiting(),
    )

    // The inputs the published offer was made from, or null when nothing was published.
    private suspend fun sync(
        wallet: NativeWallet,
        settings: SettingsData,
        inputs: OfferInputs,
        shares: Boolean,
    ): OfferInputs? {
        var used = inputs
        val desired = if (shares && isPaykitUiEnabled()) {
            used = readInputs(settings)
            stillShared(offer(wallet, settings, used) ?: return null)
        } else {
            emptyList()
        }
        // A withdrawal that gave up waiting for this pass still wins over it, as a wipe or restore begun since does.
        if (isHalted()) return null
        return used.takeIf { publish(wallet, desired) }
    }

    // An option switched off or an invoice paid while the offer was made isn't published once more, nor is anything
    // for a profile found missing meanwhile.
    private suspend fun stillShared(offer: List<PublicEndpoint>): List<PublicEndpoint> {
        val settings = settingsStore.data.first()
        if (!settings.sharesPublicPaykitEndpoints || settingsStore.isPubkyProfileMissing.first()) return emptyList()
        if (!isPaykitUiEnabled()) return emptyList()
        return offer.filter {
            when (it.identifier) {
                PaykitBitcoin.LIGHTNING_BOLT11 ->
                    isLightningPaymentOptionEnabled(settings) && it.payload == settings.publicPaykitBolt11
                PaykitUsdtProfile.IDENTIFIER -> isUsdtPaymentOptionEnabled(settings, usdtRepo.state.value)
                else -> isOnchainPaymentOptionEnabled(settings)
            }
        }
    }

    /**
     * Whether the homeserver holds [desired], which goes out if it doesn't. An unchanged offer goes to Paykit as well:
     * it signs an edit before the homeserver takes it, and only Paykit knows, also after a restart, whether it did. One
     * it refuses, as while it hasn't read the feed to its end, stays owed until after a later receive.
     */
    private suspend fun publish(wallet: NativeWallet, desired: List<PublicEndpoint>): Boolean {
        val wanted = desired.toSet()
        if (wanted == pendingOffer && wallet.ownPublicEndpoints().toSet() != wanted) return false
        val state = runSuspendCatching {
            // No deadline: a cutoff would withdraw the on-chain and USDT endpoints with the invoice.
            wallet.setPublicEndpoints(desired, null)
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

    // Each payment option fails on its own, so a paid invoice or an option switched off goes down whatever the others
    // do; the next pass tries a failed one again.
    private suspend fun offer(
        wallet: NativeWallet,
        settings: SettingsData,
        inputs: OfferInputs,
    ): List<PublicEndpoint>? {
        val endpoints = mutableListOf<PublicEndpoint>()
        if (isLightningPaymentOptionEnabled(settings)) {
            publicBolt11(inputs)?.let { endpoints += PublicEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, it) }
        } else {
            leaveOutPublicBolt11()
        }
        // A withdrawal, wipe or restore while the invoice was made reserves no address for an offer it drops.
        if (isHalted()) return null
        if (isOnchainPaymentOptionEnabled(settings)) endpoints += publicAddress(wallet, inputs.isNodeRunning)
        if (inputs.sharesUsdt) {
            // The published address stays until its own reads again.
            endpoints += runSuspendCatching {
                listOf(PublicEndpoint(PaykitUsdtProfile.IDENTIFIER, usdtRail.get().ownAddress()))
            }.getOrElse {
                Logger.warn("Deferred USDT endpoint preparation", it, context = TAG)
                requestSync()
                wallet.ownPublicEndpoints().filter { held -> held.identifier == PaykitUsdtProfile.IDENTIFIER }
            }
        }
        return endpoints
    }

    // The node's calls run one after another, and a sync can hold them up. A pass that a withdrawal ends leaves its
    // call to finish by itself, so the withdrawal has its time.
    private suspend fun <T> onNode(call: suspend () -> T): T = nodeScope.async { call() }.await()

    // The published address stays until the node can check it.
    private suspend fun publicAddress(wallet: NativeWallet, isNodeRunning: Boolean): List<PublicEndpoint> {
        val published = wallet.ownPublicEndpoints().filter { PaykitBitcoin.isOnchain(it.identifier) }
        if (!isNodeRunning) return published
        return runSuspendCatching {
            val identity = requireNotNull(PubkyPublicKeyFormat.fromBytes(wallet.identity())) { "Invalid identity" }
            val address = onNode { addressReservationRepo.currentOrRotatedPublicAddress(identity) }.getOrThrow()
            listOfNotNull(PaykitBitcoin.onchainIdentifier(address)?.let { PublicEndpoint(it, address) })
        }.getOrElse {
            Logger.warn("Kept the public address, which could not be checked", it, context = TAG)
            requestSync()
            published
        }
    }

    // The published invoice stays while no new one can be made, until it is paid, its channel changes or it expires.
    private suspend fun publicBolt11(inputs: OfferInputs): String? {
        val generation = bolt11Generation.get()
        val settings = settingsStore.data.first()
        val stored = settings.publicPaykitBolt11.takeIf {
            it.isNotBlank() && settings.publicPaykitBolt11PaymentHash.isNotBlank() &&
                clock.nowMs() < settings.publicPaykitBolt11ExpiresAtMillis &&
                canBePaid(it, settings.publicPaykitBolt11PaymentHash) &&
                !(inputs.isSparkExiting && lightningRepo.isSparkInvoice(it, settings.publicPaykitBolt11PaymentHash))
        }
        if (!inputs.canReceive) {
            if (!inputs.isNodeRunning) return stored
            leaveOutPublicBolt11()
            return null
        }
        return runSuspendCatching {
            val isCurrent = stored != null && !isPublicBolt11Due(settings, clock.nowMs()) &&
                !isOnOtherRail(stored, settings.publicPaykitBolt11PaymentHash)
            if (isCurrent) stored else createPublicBolt11()
        }.getOrElse {
            Logger.warn("Failed to make a new public invoice", it, context = TAG)
            requestSync()
            stored.takeIf { bolt11Generation.get() == generation }
        }
    }

    // Before the node runs Spark takes the invoice, also when the channels would. It stays while that can't be told.
    private suspend fun isOnOtherRail(bolt11: String, paymentHash: String): Boolean =
        lightningRepo.needsSparkInvoice(bolt11, paymentHash) ||
            lightningRepo.contactEndpointGoesToSpark() == false && lightningRepo.isSparkInvoice(bolt11, paymentHash)

    // The channels' inbound can grow enough to take the invoice from Spark without any other change.
    private suspend fun isPublicBolt11OnOtherRail(settings: SettingsData): Boolean =
        isLightningPaymentOptionEnabled(settings) && settings.publicPaykitBolt11.isNotBlank() &&
            isOnOtherRail(settings.publicPaykitBolt11, settings.publicPaykitBolt11PaymentHash)

    private suspend fun createPublicBolt11(): String? {
        // A clear while the invoice was made (paid, or a channel change) makes it again, so Lightning stays offered.
        repeat(BOLT11_ATTEMPTS) {
            if (isHalted()) return null
            val (bolt11, isCurrent) = makePublicBolt11()
            if (isCurrent) return bolt11
        }
        requestSync()
        return null
    }

    // The node's private channels can't be found without a route hint. Spark's invoice needs none.
    private suspend fun canBePaid(bolt11: String, paymentHash: String): Boolean =
        hasLightningRouteHints(bolt11) || lightningRepo.isSparkInvoice(bolt11, paymentHash)

    private suspend fun makePublicBolt11(): Pair<String?, Boolean> {
        val generation = bolt11Generation.get()
        val bolt11 = onNode {
            lightningRepo.createInvoice(
                amountSats = null,
                description = "",
                expirySeconds = PUBLIC_BOLT11_EXPIRY.inWholeSeconds.toUInt(),
                isContactEndpoint = true,
            )
        }.getOrThrow()
        val invoice = requireNotNull((coreService.decode(bolt11) as? Scanner.Lightning)?.invoice) {
            "Invalid public invoice"
        }
        val paymentHash = invoice.paymentHash.toHex()
        // Right after a channel opens its route hints may not be known yet, so a later pass tries again.
        if (!canBePaid(bolt11, paymentHash)) throw PublicPaykitError.NoRouteHints()
        val expiresAtMillis = clock.nowMs() + PUBLIC_BOLT11_EXPIRY.inWholeMilliseconds
        var isCurrent = true
        settingsStore.update {
            // A clear since the invoice was made wins over it, as a withdrawal does.
            isCurrent = bolt11Generation.get() == generation && !isHalted()
            if (!isCurrent) return@update it
            it.copy(
                publicPaykitBolt11 = bolt11,
                publicPaykitBolt11PaymentHash = paymentHash,
                publicPaykitBolt11ExpiresAtMillis = expiresAtMillis,
            )
        }
        return bolt11.takeIf { isCurrent } to isCurrent
    }

    // A store that fails to write holds back no other option: the next pass drops the invoice.
    private suspend fun leaveOutPublicBolt11() {
        runSuspendCatching { clearPublicBolt11() }.onFailure {
            Logger.warn("Failed to drop the public invoice", it, context = TAG)
            requestSync()
        }
    }

    private suspend fun clearPublicBolt11() {
        bolt11Generation.incrementAndGet()
        settingsStore.update {
            it.copy(publicPaykitBolt11 = "", publicPaykitBolt11PaymentHash = "", publicPaykitBolt11ExpiresAtMillis = 0)
        }
    }

    private suspend fun isPaykitUiEnabled(): Boolean =
        PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitSwitchOn.first())
}

private data class OfferInputs(
    val sharesUsdt: Boolean,
    val canReceive: Boolean,
    val isNodeRunning: Boolean,
    val isSparkExiting: Boolean,
)

sealed class PublicPaykitError(message: String) : AppError(message) {
    class PaykitDisabled : PublicPaykitError("Paykit is disabled")
    class NoRouteHints : PublicPaykitError("Public invoice has no route hints yet")
}
