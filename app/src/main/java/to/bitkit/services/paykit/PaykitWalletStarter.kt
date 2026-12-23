package to.bitkit.services.paykit

import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import to.bitkit.async.appScope
import to.bitkit.di.IoDispatcher
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.RingSignInRepo
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Opens the Paykit wallet while the node runs and the identity's session is active, and closes it when either ends.
 * Each node start also reveals the addresses contacts hold, as does a change of the watched address types. It follows
 * the node for the whole process, so a stop with no Activity left still closes the wallet. Its dependencies resolve on
 * its own IO scope, so starting it from `App.onCreate` builds no wallet graph there.
 */
@Singleton
class PaykitWalletStarter @Inject constructor(
    private val lightningRepo: Lazy<LightningRepo>,
    private val pubkyRepo: Lazy<PubkyRepo>,
    private val connectivityRepo: Lazy<ConnectivityRepo>,
    private val walletService: Lazy<PaykitWalletService>,
    private val addressReservationRepo: Lazy<PrivatePaykitAddressReservationRepo>,
    private val ringSignInRepo: Lazy<RingSignInRepo>,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitWalletStarter"
        private const val START_RETRIES = 5
    }

    private val scope = appScope(ioDispatcher, TAG)
    private val foregrounds = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val started = AtomicBoolean()
    private val launched = AtomicBoolean()

    fun start() = start(scope)

    /** The user opened the app: a wallet that failed to open tries again. Only the launch may restore the signer. */
    fun onForeground() {
        scope.launch {
            if (launched.compareAndSet(false, true)) walletService.get().allowSignerRestore()
            foregrounds.emit(Unit)
        }
    }

    internal fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch { followNode() }
        scope.launch { revealReservedAddresses() }
        scope.launch { ringSignInRepo.get().resume() }
    }

    private suspend fun revealReservedAddresses() {
        // With or without an identity: an address given to a contact can be paid after a sign-out too.
        val lightningRepo = lightningRepo.get()
        combine(
            lightningRepo.lightningState.map { it.nodeLifecycleState.isRunning() }.distinctUntilChanged(),
            lightningRepo.monitoredTypesVersion,
        ) { isRunning, _ -> isRunning }
            .collectLatest { if (it) addressReservationRepo.get().reconcileReservedIndexesWithLdk() }
    }

    private suspend fun followNode() {
        // The wallet uses the identity's session, so it opens once both the node runs and the session is active,
        // in either order: an offline cold start, or an identity created or restored while the node runs. Each new
        // sign-in, of the same key too, and each node start starts it again; a start they overtake is cancelled.
        // When the node stops, as in the background or recovery, the wallet shuts down and starts again with it.
        var wasReady = false
        val paykitWalletService = walletService.get()
        combine(
            lightningRepo.get().lightningState.map { it.nodeLifecycleState.isRunning() }.distinctUntilChanged(),
            pubkyRepo.get().signIn,
        ) { isRunning, signIn -> signIn.takeIf { isRunning } }
            .distinctUntilChanged()
            .collectLatest { signIn ->
                if (signIn == null) {
                    if (wasReady) {
                        // A sign-in that ended has its payment lists taken back, also when this closes the wallet
                        // before its teardown does. A node stop leaves them, and may come with the sign-in's end.
                        if (pubkyRepo.get().signIn.value == null) {
                            paykitWalletService.close()
                        } else {
                            paykitWalletService.shutdown()
                        }
                    }
                    wasReady = false
                    return@collectLatest
                }
                wasReady = true
                paykitWalletService.start()
                // An open that failed (offline, or Dispatch or the homeserver unreachable) is retried when the
                // network returns or the app comes back, a few times; a newer sign-in or node start takes over.
                val reconnects = connectivityRepo.get().isOnline.drop(1).filter { it == ConnectivityState.CONNECTED }
                merge(reconnects.map {}, foregrounds)
                    .filter { paykitWalletService.nativeWallet == null }
                    .take(START_RETRIES)
                    .collect { paykitWalletService.start() }
            }
    }
}
