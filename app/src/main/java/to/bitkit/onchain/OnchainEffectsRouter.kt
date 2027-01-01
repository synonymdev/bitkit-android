package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.di.BgDispatcher
import to.bitkit.domain.commands.NotifyPaymentReceived
import to.bitkit.domain.commands.NotifyPaymentReceivedHandler
import to.bitkit.domain.commands.ReceivedNotifier
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PaykitReceiptRepo
import to.bitkit.repositories.PrivatePaykitRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.AppForeground
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Takes what the on-chain wallet's events mean for the rest of the app out of the pump's turn, and does it.
 *
 * Each effect only puts a value into a queue without a limit. One consumer reads it in order. What many events of a
 * drain need once is asked for once, when the queue was quiet for [QUIET] or [LONGEST_WAIT] after the first event, and
 * runs in a task of its own. So the consumer waits for no send: a broadcast holds the send attempts for as long as the
 * server takes, and the settle waits for that. The router holds no lock when it calls anything.
 */
@Singleton
@Suppress("LongParameterList")
class OnchainEffectsRouter @Inject constructor(
    @BgDispatcher bgDispatcher: CoroutineDispatcher,
    private val lightningRepo: Provider<LightningRepo>,
    private val walletRepo: Provider<WalletRepo>,
    private val activityRepo: Provider<ActivityRepo>,
    private val privatePaykitRepo: Provider<PrivatePaykitRepo>,
    private val paykitReceiptRepo: Provider<PaykitReceiptRepo>,
    private val paykitPaymentProofRepo: Provider<PaykitPaymentProofRepo>,
    private val receivedHandler: Provider<NotifyPaymentReceivedHandler>,
    private val receivedNotifier: ReceivedNotifier,
    private val cacheStore: CacheStore,
    private val settingsStore: SettingsStore,
    private val appForeground: AppForeground,
    private val starter: OnchainWalletStarter,
) {
    companion object {
        private const val TAG = "OnchainEffectsRouter"

        val QUIET = 250.milliseconds
        val LONGEST_WAIT = 2.seconds
        private const val LISTED_BUFFER = 64
    }

    private sealed interface Effect {
        data class Listed(val transactions: List<OnchainListedTransaction>) : Effect
        data object Unlisted : Effect
        data class Changed(val tagsChanged: Boolean) : Effect
        data object IncomingApplied : Effect
        data object RoundEnded : Effect
    }

    private val scope = appScope(bgDispatcher, TAG)
    private val queue = Channel<Effect>(Channel.UNLIMITED)
    private val received = Channel<OnchainEventNotice.Received>(Channel.UNLIMITED)

    private val _notices = Channel<OnchainEventNotice>(Channel.UNLIMITED)

    /**
     * What the user is told on screen, for the one collector that shows it. A received payment and an address type that
     * was turned on wait here for it; the other notices are only given while the app is in front.
     */
    val notices: Flow<OnchainEventNotice> = _notices.receiveAsFlow()

    private val _listed = MutableSharedFlow<List<OnchainListedTransaction>>(
        extraBufferCapacity = LISTED_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** The transactions as they are listed, for a screen that shows an address one of them pays. */
    val listed: SharedFlow<List<OnchainListedTransaction>> = _listed.asSharedFlow()

    private val settle = Work(scope) { lightningRepo.get().settleAfterWalletChange() }
    private val balances = Work(scope) { walletRepo.get().syncBalances() }

    /** What waits for the screen or was shown there, until it is written that the user was told. */
    private var typesSaid = emptySet<AddressType>()
    private val returnedCoins = Work(scope) {
        runSuspendCatching { lightningRepo.get().monitorTypesOfReturnedCoins() }
            .onFailure { Logger.warn("Failed to look at the coins of dropped payments", it, context = TAG) }
            .getOrDefault(emptyMap())
            .forEach { (type, txid) ->
                // Said once, so it waits for the screen when the app is not in front
                _notices.trySend(OnchainEventNotice.AddressTypeOn(txid, type))
            }
        // After it: a type that was turned on for a dropped payment is told once
        lightningRepo.get().endTypeLook()
        val found = lightningRepo.get().typesToTell()
        if (found.isNotEmpty() && found != typesSaid) _notices.trySend(OnchainEventNotice.AddressTypesFound(found))
        typesSaid = found
    }
    private val cancels = Work(scope) { paykitPaymentProofRepo.get().endConfirmedCancel() }
    private val usedReservations = Work(scope) { privatePaykitRepo.get().handleOnchainActivity().getOrThrow() }
    private val contacts = Work(scope) { activityRepo.get().backfillPaykitContacts() }
    private val reconcile = Work(scope) {
        if (!settingsStore.isPaykitEnabled.first().let(PaykitFeatureFlags::isUiEnabled)) return@Work
        runSuspendCatching { paykitReceiptRepo.get().reconcile() }
            .onFailure { Logger.warn("Failed to reconcile Paykit receipts", it, context = TAG) }
        paykitPaymentProofRepo.get().reconcile()
    }

    /** Set once, before the wallet's first open, see [OnchainWalletStarter.start]. */
    val effects = OnchainEventEffects(
        listed = { queue.trySend(Effect.Listed(it)) },
        unlisted = { queue.trySend(Effect.Unlisted) },
        notice = {
            when (it) {
                is OnchainEventNotice.Received -> received.trySend(it)
                else -> if (appForeground.isInFront.value) _notices.trySend(it)
            }
        },
        activitiesChanged = { queue.trySend(Effect.Changed(it)) },
        incomingApplied = { queue.trySend(Effect.IncomingApplied) },
    )

    init {
        scope.launch { consume() }
        scope.launch { for (notice in received) present(notice) }
        scope.launch { starter.rounds.collect { queue.trySend(Effect.RoundEnded) } }
    }

    private suspend fun consume() {
        while (true) {
            val due = Due()
            handle(queue.receive(), due)
            withTimeoutOrNull(LONGEST_WAIT) {
                while (true) handle(withTimeoutOrNull(QUIET) { queue.receive() } ?: break, due)
            }
            due.works.forEach { it.request() }
        }
    }

    /** What the events since the last pause need once. */
    private class Due {
        val works = linkedSetOf<Work>()
    }

    private fun handle(effect: Effect, due: Due) {
        when (effect) {
            is Effect.Listed -> {
                _listed.tryEmit(effect.transactions)
                due.works += settle
                due.works += balances
                followAddresses(effect.transactions)
                // A contact pays an address again that was used and not replaced. One look finds all of them.
                if (effect.transactions.any { it.isHistory }) due.works += usedReservations
            }

            Effect.Unlisted -> {
                due.works += settle
                due.works += balances
                due.works += usedReservations
            }

            is Effect.Changed -> {
                activityRepo.get().onOnchainActivitiesWritten(effect.tagsChanged)
                due.works += reconcile
            }

            Effect.IncomingApplied -> due.works += contacts

            // Also without an event: what a send waits for can be known now, and a confirmation moves the balance
            Effect.RoundEnded -> {
                due.works += settle
                due.works += balances
                due.works += returnedCoins
                due.works += cancels
                due.works += usedReservations
            }
        }
    }

    private fun followAddresses(transactions: List<OnchainListedTransaction>) {
        scope.launch {
            val addresses = transactions.flatMap { it.outputAddresses }.distinct()
            runSuspendCatching {
                val settled = lightningRepo.get().invalidatePaidReceiveAddress(addresses)
                if (settled != null) walletRepo.get().replacePaidReceiveAddress(settled)
            }.onFailure { Logger.warn("Failed to replace the paid receive address", it, context = TAG) }
            val new = transactions.filter { !it.isHistory }.flatMap { it.outputAddresses }.distinct()
            // Without addresses this call would look at all reserved ones
            if (new.isEmpty()) return@launch
            runSuspendCatching { privatePaykitRepo.get().handleOnchainActivity(new).getOrThrow() }
                .onFailure { Logger.warn("Failed to replace a contact's paid address", it, context = TAG) }
        }
    }

    // One after the other, and beside the queue: it waits for the contact's name. The wallet marked the payment as
    // announced before it said so, so whatever fails here must not lose it.
    private suspend fun present(notice: OnchainEventNotice.Received) {
        val command = NotifyPaymentReceived.Command.OnchainReceived(
            txid = notice.txid,
            sats = notice.sats,
            includeNotification = true,
        )
        val handler = receivedHandler.get()
        val result = handler.invoke(command).getOrNull()
        if (result == NotifyPaymentReceived.Result.Skip || !handler.claimPresentation(command)) return
        val notification = result as? NotifyPaymentReceived.Result.ShowNotification
        if (appForeground.isInFront.value || notification == null) {
            _notices.trySend(notice)
            return
        }
        runSuspendCatching {
            cacheStore.setBackgroundReceive(notification.sheet)
            receivedNotifier.show(notification.notification)
        }.onFailure { Logger.error("Failed to show the received payment", it, context = TAG) }
    }

    /** One thing to do, in a task of its own. A request while it runs makes it run once more, however many come. */
    private class Work(scope: CoroutineScope, private val action: suspend () -> Unit) {
        private val requests = Channel<Unit>(Channel.CONFLATED)

        init {
            scope.launch {
                for (request in requests) {
                    runSuspendCatching { action() }
                        .onFailure { Logger.warn("Failed to follow the on-chain wallet", it, context = TAG) }
                }
            }
        }

        fun request() {
            requests.trySend(Unit)
        }
    }
}
