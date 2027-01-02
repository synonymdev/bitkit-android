package to.bitkit.services.paykit

import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.di.IoDispatcher
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.security.WipeCoordinator
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Opens the Paykit wallet while the identity's session is active and the app is on screen or its node runs, and closes
 * it once neither is so, the sign-in ends or the user turns Paykit off. At launch a wallet set up before opens while
 * the session is still being restored. On screen the requests show before the node runs, and also if it never does; the
 * payment method pays nothing and judges no payment until then. Behind the wipe gate it stays closed. Each node start
 * also reveals the addresses contacts hold, as does a change of the watched address types. It follows all of this for
 * the whole process, so a node stop with no Activity left still closes the wallet. A wipe and turning Paykit off have
 * the store backed up once more before that. Its dependencies resolve on its own IO scope, so starting it from
 * `App.onCreate` builds no wallet graph there.
 */
@Singleton
class PaykitWalletStarter @Inject constructor(
    private val lightningRepo: Lazy<LightningRepo>,
    private val pubkyRepo: Lazy<PubkyRepo>,
    private val connectivityRepo: Lazy<ConnectivityRepo>,
    private val walletService: Lazy<PaykitWalletService>,
    private val addressReservationRepo: Lazy<PrivatePaykitAddressReservationRepo>,
    private val ringSignInRepo: Lazy<RingSignInRepo>,
    private val appsRepo: Lazy<PaykitAppsRepo>,
    private val wipeCoordinator: Lazy<WipeCoordinator>,
    private val settingsStore: Lazy<SettingsStore>,
    private val backedUpRecords: Lazy<PaykitBackedUpRecords>,
    private val backupRepo: Lazy<BackupRepo>,
    private val walletBackupStore: Lazy<PaykitWalletBackupStore>,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitWalletStarter"

        // The pauses between tries on screen double from the first to the longest.
        private val FIRST_RETRY_PAUSE = 1.seconds
        private val LONGEST_RETRY_PAUSE = 30.seconds

        /** How long the last backup of the store may keep the wallet open behind the wipe gate or with Paykit off. */
        private val LAST_BACKUP_TIMEOUT = 5.seconds
    }

    private val scope = appScope(ioDispatcher, TAG)
    private val foregrounds = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val screen = MutableStateFlow(Screen())
    private val started = AtomicBoolean()
    private val launched = AtomicBoolean()
    private var startBeforeSignIn: Job? = null

    fun start() = start(scope)

    /**
     * The user opened the app: a wallet that failed to open tries again, and app approvals and a sign-in with Pubky
     * Ring that were left open go on.
     */
    fun onForeground() {
        screen.update { it.copy(isShown = true) }
        foregrounds.tryEmit(Unit)
        scope.launch { appsRepo.get().resumeIfDue() }
        scope.launch { ringSignInRepo.get().onForeground() }
    }

    /** No screen of the app is left. */
    fun onBackground() = screen.update { Screen(isShown = false, timesLeft = it.timesLeft + 1) }

    internal fun start(scope: CoroutineScope) {
        if (!started.compareAndSet(false, true)) return
        scope.launch { followUse() }
        scope.launch { followWipeGate() }
        scope.launch { revealReservedAddresses() }
        scope.launch { ringSignInRepo.get().resume() }
        scope.launch { markRecordChanges() }
    }

    // For the whole process, as the wallet's records also change while no backup is being observed.
    private suspend fun markRecordChanges() {
        walletBackupStore.get().backupStateVersion.filter { it > 0 }
            .collect { backupRepo.get().markPaykitRecordsChanged() }
    }

    // The gate also closes the wallet for a state that couldn't be read, after which no wipe has to follow.
    private suspend fun followWipeGate() = wipeCoordinator.get().state.filter { !it.isGateUp }
        .collect { walletService.get().onWipeGateDown() }

    private suspend fun revealReservedAddresses() {
        // With or without an identity: an address given to a contact can be paid after a sign-out too.
        val lightningRepo = lightningRepo.get()
        combine(
            lightningRepo.lightningState.map { it.nodeLifecycleState.isRunning() }.distinctUntilChanged(),
            lightningRepo.monitoredTypesVersion,
        ) { isRunning, _ -> isRunning }
            .collectLatest { if (it) addressReservationRepo.get().reconcileReservedIndexesWithLdk() }
    }

    // A sign-in that ended has its payment lists and public endpoints taken back, also when this closes the wallet
    // before its teardown does, and so has a user who turns Paykit off or wipes the wallet. A node stop leaves them,
    // and may come with any of these, so what holds now decides. With a session that didn't come no sign-in ended.
    private suspend fun isLeavingPaykit(wasSignedIn: Boolean): Boolean {
        if (wasSignedIn && pubkyRepo.get().signIn.value == null) return true
        return wipeCoordinator.get().state.value.isGateUp || !settingsStore.get().isPaykitSwitchOn.first()
    }

    // Only an open wallet can back up its store. With Paykit off it stays closed, and the gate closes it as a wipe
    // begins, whose own last backup could come too late. A sign-out has the store backed up itself.
    private suspend fun finishStoreBackup() {
        if (!wipeCoordinator.get().state.value.isGateUp && settingsStore.get().isPaykitSwitchOn.first()) return
        withTimeoutOrNull(LAST_BACKUP_TIMEOUT) { backupRepo.get().finishPaykitStoreBackup() }
            ?.onFailure { Logger.warn("Failed to back up the Paykit store before it closed", it, context = TAG) }
    }

    // Not on screen is also how every launch begins, so leaving is counted apart from that.
    private data class Screen(val isShown: Boolean = false, val timesLeft: Int = 0)

    private suspend fun followUse() {
        // The wallet uses the identity's session, so it opens once the session is active and the wallet is in use, in
        // either order: an offline cold start, or an identity created or restored while the app is open. Each new
        // sign-in, of the same key too, starts it again; a start it overtakes is cancelled. Off screen or in recovery
        // the wallet shuts down once the node stops, and starts again with it or the app. At launch the wallet of an
        // identity set up here before doesn't wait for the session.
        var mayBeOpen = false
        // Also when none was seen here, as a sign-in starts the wallet itself.
        var wasSignedIn = true
        val paykitWalletService = walletService.get()
        val lightning = lightningRepo.get()
        val isNodeRunning = lightning.lightningState.map { it.nodeLifecycleState.isRunning() }.distinctUntilChanged()
        val isInUse = combine(
            isNodeRunning,
            screen,
            lightning.isRecoveryMode,
            wipeCoordinator.get().state,
            settingsStore.get().isPaykitSwitchOn,
        ) { isRunning, app, isRecovery, wipe, isSwitchOn ->
            val isUsed = isSwitchOn && !wipe.isGateUp && (isRunning || app.isShown && !isRecovery)
            isUsed to app.timesLeft
        }.onEach { (isUsed, timesLeft) ->
            // In this order: who waits for the use must not see the app left before it sees what that did to it.
            paykitWalletService.isInUse = isUsed
            paykitWalletService.timesAppWasLeft = timesLeft
        }.map { it.first }
        combine(isInUse, pubkyRepo.get().signIn, pubkyRepo.get().awaitsSession) { isUsed, signIn, isAwaited ->
            WalletUse(isUsed, signIn.takeIf { isUsed }, isAwaited = isUsed && signIn == null && isAwaited)
        }
            .distinctUntilChanged()
            .collectLatest { use ->
                if (use.signIn == null && !use.isAwaited) {
                    if (mayBeOpen) {
                        // A profile deletion needs the wallet open, and its sign-out closes it itself. Closed here
                        // before, its app couldn't leave the Dispatch any more.
                        pubkyRepo.get().awaitProfileDeletion()
                        if (isLeavingPaykit(wasSignedIn)) {
                            finishStoreBackup()
                            paykitWalletService.close(isForWipe = wipeCoordinator.get().state.value.isGateUp)
                        } else {
                            paykitWalletService.shutdown()
                        }
                    }
                    // A sign-in starts the wallet itself, and the app may be left before that sign-in is seen here.
                    mayBeOpen = use.isUsed
                    wasSignedIn = true
                    return@collectLatest
                }
                mayBeOpen = true
                wasSignedIn = !use.isAwaited
                val wasNodeRunning = isNodeRunning.first()
                val signerIdMerges = backedUpRecords.get().signerIdMerges
                val merged = signerIdMerges.value
                open(paykitWalletService, use)
                // An open that failed (offline, or Dispatch or the homeserver unreachable) is retried when the
                // network returns, the app comes back or the node starts; a newer sign-in takes over.
                // A second phone's first open lacks the signer ID until the backup with it is merged, maybe meanwhile.
                val reconnects = connectivityRepo.get().isOnline.drop(1)
                    .filter { it == ConnectivityState.CONNECTED }.map {}
                // Also a start during the open, which failed without the node.
                val nodeStarts = isNodeRunning.dropWhile { it == wasNodeRunning }.filter { it }
                val merges = signerIdMerges.filter { it != merged }
                coroutineScope {
                    if (!use.isAwaited) launch { appsRepo.get().followPendingApprovals() }
                    launch { merge(reconnects, foregrounds).collect { paykitWalletService.onReturn() } }
                    if (!use.isAwaited) launch { reconnects.collect { appsRepo.get().resumeIfDue() } }
                    val triggers = merge(reconnects, foregrounds, nodeStarts.map {}, merges.map {})
                    val failures = paykitWalletService.mayOpenLater.filter { it }
                    val wakes = merge(triggers.map { true }, failures.map { false })
                    openAgain(paykitWalletService, use, wakes.produceIn(this))
                }
            }
    }

    /**
     * Opens a wallet that stayed closed, or whose session wasn't checked yet, at each of the [wakes] that is true, and
     * on screen also by itself after longer and longer pauses while something can't be reached: Dispatch or the
     * homeserver may come back without any trigger. One that is false says that a start couldn't reach something, maybe
     * one made elsewhere, as after a restore, so the pauses begin.
     */
    private suspend fun openAgain(
        paykitWalletService: PaykitWalletService,
        use: WalletUse,
        wakes: ReceiveChannel<Boolean>,
    ) {
        var pause = FIRST_RETRY_PAUSE
        while (true) {
            val wake = if (paykitWalletService.mayOpenLater.value && screen.value.isShown) {
                withTimeoutOrNull(maxOf(pause, paykitWalletService.askedToWait)) { wakes.receive() }
            } else {
                wakes.receive()
            }
            if (wake == false) {
                pause = FIRST_RETRY_PAUSE
                continue
            }
            val isTriggered = wake != null
            pause = if (isTriggered) FIRST_RETRY_PAUSE else minOf(pause * 2, LONGEST_RETRY_PAUSE)
            // The app may have been left during the pause.
            val isNeeded = paykitWalletService.nativeWallet == null ||
                !use.isAwaited && paykitWalletService.awaitsSessionCheck
            if (isNeeded && (isTriggered || screen.value.isShown)) open(paykitWalletService, use)
        }
    }

    // Only the app's launch by the user may restore the signer.
    private suspend fun open(paykitWalletService: PaykitWalletService, use: WalletUse) {
        if (screen.value.isShown && launched.compareAndSet(false, true)) paykitWalletService.allowSignerRestore()
        if (use.isAwaited) {
            // The sign-in that ends this wait goes on with the wallet, so it must not cancel the start.
            startBeforeSignIn = paykitWalletService.launchStart()
            startBeforeSignIn?.join()
            return
        }
        // It opens the wallet whose session the next start checks.
        startBeforeSignIn?.join()
        paykitWalletService.start()
        appsRepo.get().resume()
    }

    /** Whether the wallet may be open, and for whom: a sign-in, or the identity whose session is still awaited. */
    private data class WalletUse(val isUsed: Boolean, val signIn: PubkySignIn?, val isAwaited: Boolean)
}
