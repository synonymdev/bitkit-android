package to.bitkit.services.paykit

import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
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
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.RingSignInRepo
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Opens the Paykit wallet while the node runs and the identity's session is active, and shuts it down when the node
 * stops. It follows the node for the whole process, so a stop with no Activity left still closes the wallet. Its
 * dependencies resolve on its own IO scope, so starting it from `App.onCreate` builds no wallet graph there.
 */
@Singleton
class PaykitWalletStarter @Inject constructor(
    private val lightningRepo: Lazy<LightningRepo>,
    private val pubkyRepo: Lazy<PubkyRepo>,
    private val connectivityRepo: Lazy<ConnectivityRepo>,
    private val walletService: Lazy<PaykitWalletService>,
    private val ringSignInRepo: Lazy<RingSignInRepo>,
    private val appsRepo: Lazy<PaykitAppsRepo>,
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

    /**
     * The user opened the app: a wallet that failed to open tries again, and app approvals left open go on. Only the
     * launch may restore the signer.
     */
    fun onForeground() {
        scope.launch {
            if (launched.compareAndSet(false, true)) walletService.get().allowSignerRestore()
            foregrounds.emit(Unit)
            appsRepo.get().resumeApprovalsIfDue()
        }
    }

    internal fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch { followNode() }
        scope.launch { ringSignInRepo.get().resume() }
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
                    if (wasReady) paykitWalletService.shutdown()
                    wasReady = false
                    return@collectLatest
                }
                wasReady = true
                open(paykitWalletService)
                // An open that failed (offline, or Dispatch or the homeserver unreachable) is retried when the
                // network returns or the app comes back, a few times; a newer sign-in or node start takes over.
                val reconnects = connectivityRepo.get().isOnline.drop(1).filter { it == ConnectivityState.CONNECTED }
                coroutineScope {
                    launch { appsRepo.get().followPendingApprovals() }
                    merge(reconnects.map {}, foregrounds)
                        .filter { paykitWalletService.nativeWallet == null }
                        .take(START_RETRIES)
                        .collect { open(paykitWalletService) }
                }
            }
    }

    private suspend fun open(paykitWalletService: PaykitWalletService) {
        paykitWalletService.start()
        appsRepo.get().resumeApprovals()
    }
}
