package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import to.bitkit.async.appScope
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WalletGate
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.redacted
import to.bitkit.services.AppForeground
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Starts the wallet: opens Savings and connects Spark, each on its own, so neither waits for the other. Both work
 * without the network, and no screen waits for either.
 *
 * It runs while the app is on screen: once there is a wallet that [WalletGate] lets open, at each return to the app and
 * when the network returns. A start that was refused or failed is tried again the same way. What runs already is left
 * as it is.
 */
@Singleton
class WalletStart @Inject constructor(
    @BgDispatcher bgDispatcher: CoroutineDispatcher,
    private val walletGate: WalletGate,
    private val appForeground: AppForeground,
    private val connectivityRepo: ConnectivityRepo,
    private val connectionRecovery: WalletConnectionRecovery,
    private val onchainStarter: OnchainWalletStarter,
    private val walletRepo: Provider<WalletRepo>,
    private val lightningRepo: Provider<LightningRepo>,
    private val sparkRepo: Provider<SparkRepo>,
    private val pubkySwapsRouteRepo: Provider<PubkySwapsRouteRepo>,
) {
    private companion object {
        const val TAG = "WalletStart"
    }

    private val scope = appScope(bgDispatcher, TAG)
    private val isBegun = AtomicBoolean(false)

    /** One side of the wallet. A request that comes while it starts makes it start once more. */
    private inner class Side(val name: String, private val open: suspend (WalletConnectionRecovery.Session) -> Unit) {
        val requests = Channel<Unit>(Channel.CONFLATED)

        suspend fun start() {
            runSuspendCatching {
                // The wallet shows before the create or the restore that made it let go of it
                connectionRecovery.awaitIdentityChange()
                val refusal = walletGate.refusal()
                if (refusal != null) {
                    Logger.info("Refused to start $name: '${redacted(refusal)}'", context = TAG)
                    return@runSuspendCatching
                }
                // A wipe cancels what runs in here and waits for its end before it deletes anything
                connectionRecovery.withStartup(connectionRecovery.captureRuntimeOwner()) { open(it) }
            }.onFailure { Logger.error("Failed to start $name: ${redacted(it)}", context = TAG) }
        }
    }

    private val sides = listOf(Side("Savings", ::openSavings), Side("Spark", ::startSpark))

    /** To be called once, after a wipe that is owed raised its gate. */
    fun begin() {
        if (!isBegun.compareAndSet(false, true)) return
        scope.launch { observe() }
        sides.forEach { side ->
            scope.launch {
                // In a job of its own: a wipe cancels the start that runs, and not the later ones
                for (request in side.requests) scope.launch { side.start() }.join()
            }
        }
    }

    private suspend fun observe() {
        appForeground.isInFront.collectLatest { isInFront ->
            if (!isInFront) return@collectLatest
            val exists = walletRepo.get().walletState.map { it.walletExists }
            val isOpen = walletGate.state.map { it.isOpen }
            combine(exists, isOpen) { walletExists, mayOpen -> walletExists && mayOpen }
                .distinctUntilChanged()
                .collectLatest { if (it) requestOnEachConnection() }
        }
    }

    private suspend fun requestOnEachConnection() {
        request()
        connectivityRepo.isOnline.map { it == ConnectivityState.CONNECTED }
            .distinctUntilChanged()
            .drop(1)
            .filter { it }
            .collect { request() }
    }

    private fun request() = sides.forEach { it.requests.trySend(Unit) }

    // Without it the wallet starts with the server the settings name
    private suspend fun applySavedConnection(session: WalletConnectionRecovery.Session) {
        runSuspendCatching {
            session.replay()
            session.complete()
        }.onFailure { Logger.error("Failed to apply the saved connection: ${redacted(it)}", context = TAG) }
        onchainStarter.compareServer()
    }

    private suspend fun openSavings(session: WalletConnectionRecovery.Session) {
        applySavedConnection(session)
        onchainStarter.ensureOpen(session.walletIndex)
        // An accepted send without its activity blocks the next one, and to write it takes no server
        lightningRepo.get().retryOrdinaryFollowup()
        walletRepo.get().syncBalances()
        walletRepo.get().refreshBip21IfShown()
    }

    private suspend fun startSpark(session: WalletConnectionRecovery.Session) {
        sparkRepo.get().start(session.walletIndex).getOrThrow()
        walletRepo.get().syncBalances()
        val swaps = pubkySwapsRouteRepo.get()
        if (swaps.isEnabled) swaps.resumeUnfinishedSwaps()
    }
}
