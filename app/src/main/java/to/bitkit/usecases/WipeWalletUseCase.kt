package to.bitkit.usecases

import com.google.android.gms.tasks.Task
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.AppDb
import to.bitkit.data.CacheStore
import to.bitkit.data.ProfileRemovalScope
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WidgetsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.awaitWipeDrain
import to.bitkit.ext.runSuspendCatching
import to.bitkit.onchain.OnchainLdkIndexReader
import to.bitkit.onchain.OnchainWalletService
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.ContactPaymentSettingsRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PaykitReceiptRepo
import to.bitkit.repositories.PaykitUsdtPaymentRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PrivatePaykitRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WakeRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.CoreService
import to.bitkit.services.MigrationService
import to.bitkit.services.PaykitSdkService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

@Singleton
class WipeWalletUseCase @Inject constructor(
    @BgDispatcher bgDispatcher: CoroutineDispatcher,
    private val backupRepo: BackupRepo,
    private val keychain: Keychain,
    private val coreService: CoreService,
    private val db: AppDb,
    private val settingsStore: SettingsStore,
    private val cacheStore: CacheStore,
    private val watchOnlyAccountRepo: WatchOnlyAccountRepo,
    private val widgetsStore: WidgetsStore,
    private val blocktankRepo: BlocktankRepo,
    private val activityRepo: ActivityRepo,
    private val hwWalletRepo: HwWalletRepo,
    private val lightningRepo: LightningRepo,
    private val pubkyRepo: PubkyRepo,
    private val pubkySwapsRouteRepo: PubkySwapsRouteRepo,
    private val privatePaykitRepo: Provider<PrivatePaykitRepo>,
    private val privatePaykitAddressReservationRepo: PrivatePaykitAddressReservationRepo,
    private val firebaseMessaging: FirebaseMessaging,
    private val firebaseInstallations: FirebaseInstallations,
    private val migrationService: MigrationService,
    private val paykitSdkService: PaykitSdkService,
    private val usdtRepo: UsdtRepo,
    private val paykitUsdtPaymentRepo: PaykitUsdtPaymentRepo,
    private val profileRemovalStore: ProfileRemovalStore,
    private val contactPaymentSettingsRepo: Provider<ContactPaymentSettingsRepo>,
    private val paykitReceiptRepo: PaykitReceiptRepo,
    private val connectionRecovery: WalletConnectionRecovery,
    private val wakeRepo: WakeRepo,
    private val watchLinkRepo: Provider<WatchLinkRepo>,
    private val onchainWallet: OnchainWalletService,
    private val ldkIndexReader: OnchainLdkIndexReader,
    private val onchainStarter: OnchainWalletStarter,
) {
    private val wipeMutex = Mutex()
    private val remoteScope = appScope(bgDispatcher, TAG)

    /**
     * The PIN, its attempt counter and the wipe-pending flag outlive every other local step, so a wipe interrupted
     * at any point relaunches locked and can be run again from the start. The flag is deleted last.
     */
    suspend operator fun invoke(
        walletIndex: Int = 0,
        resetWalletState: () -> Unit,
        onSuccess: () -> Unit,
        expectedPendingAttemptId: String? = null,
    ): Result<Unit> {
        if (!wipeMutex.tryLock()) return Result.failure(WipeAlreadyInProgress())
        var wipeAdmitted = false
        var credentialsMayBeErased = false
        val result = try {
            runSuspendCatching {
                expectedPendingAttemptId?.let { profileRemovalStore.requirePendingWalletReset(it) }
                backupRepo.setWiping(true)
                lightningRepo.setWiping(true)
                onchainStarter.setWiping(true)
                hwWalletRepo.setWiping(true)
                wipeAdmitted = true
                // Drain profile removal first: backup reset must follow it and still precede VSS client suspension.
                contactPaymentSettingsRepo.get().withWalletWipe(pubkyRepo::withWalletWipeAdmission) {
                    connectionRecovery.takeOverIdentity(
                        limit = IDENTITY_CHANGE_TIMEOUT,
                        isStillNeeded = {
                            expectedPendingAttemptId?.let { profileRemovalStore.requirePendingWalletReset(it) }
                            true
                        },
                        beforeClientsSuspend = { backupRepo.reset() },
                    ) {
                        paykitSdkService.withWalletWipe {
                            expectedPendingAttemptId?.let { profileRemovalStore.requirePendingWalletReset(it) }
                            val pending = profileRemovalStore.pendingState()
                            val attemptId = pending.attemptId ?: UUID.randomUUID().toString()
                            profileRemovalStore.withAccess(attemptId, ProfileRemovalScope.WALLET_WIPE) {
                                privatePaykitRepo.get().withProfileDeletionPaused { pause ->
                                    profileRemovalStore.begin(attemptId)
                                    // A reset stopped before its local wipe withdraws the endpoints again: only
                                    // the local wipe erases what that needs.
                                    val isLocalWipeResumed =
                                        pending.scope == ProfileRemovalScope.WALLET_WIPE && pending.localCleanupStarted
                                    if (!isLocalWipeResumed) cleanupRemote()
                                    awaitWipeDrain { privatePaykitRepo.get().awaitPublicationIdle() }
                                    profileRemovalStore.beginLocalCleanup()
                                    wipeLocal(walletIndex, pause) { credentialsMayBeErased = true }.getOrThrow()
                                    profileRemovalStore.complete(attemptId)
                                    resetWalletState()
                                    requiredStep(WipeStep.COMMIT) { keychain.deleteWipePending() }
                                    onSuccess()
                                }
                            }
                        }
                    }
                }
            }.let { outcome ->
                val error = outcome.exceptionOrNull()
                if (error != null && credentialsMayBeErased) Result.failure(WipeIncomplete(error)) else outcome
            }
        } finally {
            if (wipeAdmitted) {
                hwWalletRepo.setWiping(false)
                lightningRepo.setWiping(false)
                onchainStarter.setWiping(false)
                backupRepo.setWiping(false)
                if (!credentialsMayBeErased && !isLocalCleanupBegun()) backupRepo.startObservingBackups()
            }
            wipeMutex.unlock()
        }
        return result.onFailure {
            Logger.error("Failed to wipe wallet", it, context = TAG)
        }
    }

    /** Whether this or an earlier run may have erased local data. A backup taken then would replace a whole one. */
    private suspend fun isLocalCleanupBegun(): Boolean = withContext(NonCancellable) {
        runSuspendCatching { profileRemovalStore.pendingState() }
            .map { it.scope != ProfileRemovalScope.PROFILE && it.localCleanupStarted }
            .getOrDefault(true)
    }

    private suspend fun cleanupRemote() {
        remoteStep("remove Paykit published endpoints") {
            privatePaykitRepo.get().removePublishedEndpointsForCleanup(TAG)
        }
        remoteStep("remove Bitkit payment endpoints") { pubkyRepo.removeBitkitPaymentEndpoints() }
        remoteStep("unregister wake device") { wakeRepo.unregister() }
        step("unregister from FCM") { firebaseMessaging.unregister().awaitWithinTimeout() }
        step("delete Firebase installation") { firebaseInstallations.delete().awaitWithinTimeout() }
    }

    private suspend fun Task<Void>.awaitWithinTimeout() {
        val finished = withTimeoutOrNull(FIREBASE_TIMEOUT) {
            await()
            true
        }
        checkNotNull(finished) { "Timed out waiting for Firebase" }
    }

    private suspend fun wipeLocal(
        walletIndex: Int,
        pause: PrivatePaykitRepo.ProfileDeletionPause,
        onCredentialWipe: () -> Unit,
    ): Result<Unit> {
        // Before the activities, into which a drain that still ran would write
        requiredStep(WipeStep.ONCHAIN_WALLET) { onchainWallet.wipe(walletIndex) }
        requiredStep(WipeStep.SPARK) { lightningRepo.wipeStorage(walletIndex).getOrThrow() }
        // Before the keychain: a new wallet beside the files of ldk-node would take their indexes for its own
        requiredStep(WipeStep.LDK_STORAGE) { ldkIndexReader.deleteLdkFiles(walletIndex) }
        pubkySwapsRouteRepo.resetForWipe()
        migrationService.clearObsoleteMigrationData()
        // The paired watch is told to unpair while the link keys exist, on a resumed wipe too, which skips the remote
        // cleanup. It keeps its own wallet: it is never erased because the phone's wallet went.
        step("unpair watch") { watchLinkRepo.get().forget() }
        onCredentialWipe()
        requiredStep(WipeStep.KEYCHAIN) {
            usdtRepo.wipe { keychain.wipe(retaining = RETAINED_KEYS) }
        }.getOrThrow()
        paykitUsdtPaymentRepo.resetForWipe()
        step("reset Paykit receipts") { paykitReceiptRepo.resetForWipe() }
        // Consumption watermarks survive until the keychain wipe is acknowledged. Pending remains on any failure.
        privatePaykitAddressReservationRepo.clear()
        privatePaykitRepo.get().finishProfileRemoval(pause).getOrElse { return Result.failure(it) }
        pubkyRepo.finishProfileWipeLocally()
        coreService.wipeData().getOrThrow()
        db.clearAllTables()
        requiredStep(WipeStep.SETTINGS) { settingsStore.reset() }
        cacheStore.reset()
        watchOnlyAccountRepo.clear()
        widgetsStore.reset()
        step("clear watch pair prompts") { watchLinkRepo.get().clearPairPrompts() }
        blocktankRepo.resetState()
        activityRepo.resetState()
        requiredStep(WipeStep.HARDWARE_WALLET) { hwWalletRepo.resetState().getOrThrow() }
        requiredStep(WipeStep.LEGACY_DATA) { migrationService.removeLegacyAppData().getOrThrow() }
        requiredStep(WipeStep.MIGRATION) { migrationService.markMigrationChecked() }
        requiredStep(WipeStep.PIN) { deletePin() }
        return Result.success(Unit)
    }

    private suspend fun deletePin() {
        keychain.delete(Keychain.Key.PIN.name)
        keychain.delete(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)
        // Only now, so the retained PIN stays readable until it is deleted
        keychain.resetEncryptionKey()
    }

    private suspend fun <T> requiredStep(step: WipeStep, block: suspend () -> T): T =
        runSuspendCatching { block() }.getOrElse { throw WipeStepFailed(step, it) }

    private suspend fun step(name: String, block: suspend () -> Any?): Boolean =
        runSuspendCatching { block() }
            .mapCatching { if (it is Result<*>) it.getOrThrow() }
            .onFailure { Logger.warn("Failed wipe step '$name'", it, context = TAG) }
            .isSuccess

    private suspend fun remoteStep(name: String, block: suspend () -> Any?): Boolean = step(name) {
        // Detached, as an SDK call in flight does not end on cancellation, so the bound ends the wait instead. It keeps
        // the caller's context, as Paykit admits only the wipe's own operations while the wipe runs.
        val call = remoteScope.async(currentCoroutineContext().minusKey(Job)) { block() ?: Unit }
        try {
            val result = runCatching { withTimeoutOrNull(REMOTE_STEP_TIMEOUT) { call.await() } }.getOrElse {
                // A call cancelled on its own while the wipe goes on is a failed step like any other
                if (it is CancellationException) currentCoroutineContext().ensureActive()
                throw RemoteStepFailed(it)
            }
            result ?: throw RemoteStepTimeout()
        } finally {
            if (!call.isCompleted) call.cancel()
        }
    }

    companion object {
        private const val TAG = "WipeWalletUseCase"

        /** Bounds each network cleanup step, so an unreachable server cannot hold up the wipe. */
        private val REMOTE_STEP_TIMEOUT = 15.seconds

        /** How long the wipe waits for a create, a restore or an import to stop before it gives up for now. */
        private val IDENTITY_CHANGE_TIMEOUT = 30.seconds

        /** Kept through the bulk keychain wipe and deleted only once everything else is gone. */
        private val RETAINED_KEYS = setOf(Keychain.Key.PIN, Keychain.Key.PIN_ATTEMPTS_REMAINING)

        /** How long the wipe waits for each Firebase call before it moves on. */
        private val FIREBASE_TIMEOUT = 10.seconds
    }
}

class WipeAlreadyInProgress : AppError("Wallet wipe already in progress")

class WipeIncomplete(cause: Throwable? = null) : AppError("Wallet wipe did not complete, please reset again", cause)

/** The wipe steps that must succeed; [BEGIN] is establishing the durable wipe intent. */
enum class WipeStep {
    BEGIN,
    ONCHAIN_WALLET,
    SPARK,
    LDK_STORAGE,
    KEYCHAIN,
    SETTINGS,
    HARDWARE_WALLET,
    LEGACY_DATA,
    MIGRATION,
    PIN,
    COMMIT,
}

class WipeStepFailed(val step: WipeStep, cause: Throwable) : AppError("Failed wipe step '$step'", cause)

private class RemoteStepTimeout : AppError("Remote cleanup timed out")

private class RemoteStepFailed(cause: Throwable) : AppError("Remote cleanup failed", cause)
