package to.bitkit.usecases

import android.content.Context
import androidx.datastore.dataStoreFile
import com.google.android.gms.tasks.Task
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.AppDb
import to.bitkit.data.CacheStore
import to.bitkit.data.ContactPhotos
import to.bitkit.data.ProfileRemovalScope
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.PubkyStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WidgetsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PaykitLegacyImport
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WakeRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.CoreService
import to.bitkit.services.MigrationService
import to.bitkit.services.paykit.PaykitRequestCheck
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.UUID
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Singleton
class WipeWalletUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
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
    private val pubkyStore: PubkyStore,
    private val contactPhotos: ContactPhotos,
    private val pubkySwapsRouteRepo: PubkySwapsRouteRepo,
    private val privatePaykitAddressReservationRepo: PrivatePaykitAddressReservationRepo,
    private val paykitWalletService: PaykitWalletService,
    private val firebaseMessaging: FirebaseMessaging,
    private val firebaseInstallations: FirebaseInstallations,
    private val migrationService: MigrationService,
    private val usdtRepo: UsdtRepo,
    private val profileRemovalStore: ProfileRemovalStore,
    private val connectionRecovery: WalletConnectionRecovery,
    private val wakeRepo: WakeRepo,
    private val watchLinkRepo: Provider<WatchLinkRepo>,
    private val paymentRequestPresenter: Provider<PaymentRequestPresenter>,
    private val paykitRequestCheck: Provider<PaykitRequestCheck>,
    private val paykitLegacyImport: Provider<PaykitLegacyImport>,
    private val quickPayRepo: QuickPayRepo,
) {
    private val wipeMutex = Mutex()
    private val remoteScope = appScope(bgDispatcher, TAG)

    /**
     * The PIN, its attempt counter and the wipe-pending flag outlive every other local step, so a wipe interrupted
     * at any point relaunches locked and can be run again from the start. The flag is deleted last.
     *
     * Only the [isFirstTry] of a wipe withdraws what the identity shares: a later one opens no Paykit wallet for it.
     */
    suspend operator fun invoke(
        walletIndex: Int = 0,
        resetWalletState: () -> Unit,
        onSuccess: () -> Unit,
        expectedPendingAttemptId: String? = null,
        isFirstTry: Boolean = true,
    ): Result<Unit> {
        if (!wipeMutex.tryLock()) return Result.failure(WipeAlreadyInProgress())
        var wipeAdmitted = false
        var credentialsMayBeErased = false
        val result = try {
            runSuspendCatching {
                expectedPendingAttemptId?.let { profileRemovalStore.requirePendingWalletReset(it) }
                backupRepo.setWiping(true)
                lightningRepo.setWiping(true)
                hwWalletRepo.setWiping(true)
                wipeAdmitted = true
                // While the Paykit wallet is open and the backup's client there. Its entry stays, for a later restore.
                remoteStep("back up the Paykit store", PAYKIT_BACKUP_TIMEOUT) {
                    backupRepo.finishPaykitStoreBackup().getOrThrow()
                }
                // Before the admission below, which ends a session restore this still needs. A contact still on Paykit
                // v0.1 would pay these after the wipe.
                remoteStep("remove Paykit v0.1 payment endpoints") { pubkyRepo.removeLegacyPaymentEndpoints() }
                // Before the node's stop closes it, which leaves the payment lists and the public endpoints payable,
                // and before any lock of the identity, as a silent server can hold the wallet for long.
                paykitWalletService.closeForWipe(withdraws = isFirstTry)
                // Drain identity work first: backup reset must follow it and still precede VSS client suspension.
                pubkyRepo.withWalletWipeAdmission {
                    connectionRecovery.withIdentityChange(
                        isStillNeeded = {
                            expectedPendingAttemptId?.let { profileRemovalStore.requirePendingWalletReset(it) }
                            true
                        },
                        beforeClientsSuspend = { backupRepo.reset() },
                    ) {
                        // Until the keychain wipe, a Paykit start could still sign in and open on the old identity.
                        paykitWalletService.tearingDown {
                            expectedPendingAttemptId?.let { profileRemovalStore.requirePendingWalletReset(it) }
                            val pending = profileRemovalStore.pendingState()
                            val attemptId = pending.attemptId ?: UUID.randomUUID().toString()
                            profileRemovalStore.withAccess(attemptId, ProfileRemovalScope.WALLET_WIPE) {
                                requiredStep(WipeStep.STOP_NODE) { lightningRepo.stop().getOrThrow() }
                                profileRemovalStore.begin(attemptId)
                                // Only the local wipe erases what the remote cleanup needs, so a reset stopped before
                                // it runs that cleanup again.
                                val isLocalWipeResumed =
                                    pending.scope == ProfileRemovalScope.WALLET_WIPE && pending.localCleanupStarted
                                if (!isLocalWipeResumed) cleanupRemote()
                                profileRemovalStore.beginLocalCleanup()
                                wipeLocal(walletIndex) { credentialsMayBeErased = true }
                                profileRemovalStore.complete(attemptId)
                                resetWalletState()
                                requiredStep(WipeStep.COMMIT) { keychain.deleteWipePending() }
                                onSuccess()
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
                backupRepo.setWiping(false)
                if (lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) {
                    backupRepo.startObservingBackups()
                    // A wipe that stopped before it erased anything leaves the profile, which shares them again.
                    paykitWalletService.resumePublicEndpoints()
                }
            }
            wipeMutex.unlock()
        }
        return result.onFailure {
            Logger.error("Failed to wipe wallet", it, context = TAG)
        }
    }

    private suspend fun cleanupRemote() {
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

    private suspend fun wipeLocal(walletIndex: Int, onCredentialWipe: () -> Unit) {
        requiredStep(WipeStep.LDK_STORAGE) { lightningRepo.wipeStorage(walletIndex).getOrThrow() }
        migrationService.setNeedsPostMigrationSync(false)
        migrationService.cleanupAfterMigration()
        // The paired watch is told to unpair while the link keys exist, on a resumed wipe too, which skips the remote
        // cleanup. It keeps its own wallet: it is never erased because the phone's wallet went.
        step("unpair watch") { watchLinkRepo.get().forget() }
        // Before the keychain goes: with the Paykit wallet stopped no send starts a swap claim, and no request check
        // under way saves the shown or notified requests back after it.
        paykitWalletService.shutdown()
        // Read from the keychain too, to end its wait and revoke what Ring granted.
        step("end Ring sign-in") { paykitWalletService.ringSignIn.cancel() }
        step("end Ring session") { paykitWalletService.ringSignIn.endSession() }
        pubkySwapsRouteRepo.resetForWipe()
        pubkySwapsRouteRepo.awaitStoppedWork()
        // The check first, so none notifies after the presenter took the notifications away.
        paykitRequestCheck.get().resetForWipe()
        paymentRequestPresenter.get().resetForWipe()
        paykitLegacyImport.get().resetForWipe()
        onCredentialWipe()
        requiredStep(WipeStep.KEYCHAIN) {
            usdtRepo.wipe { keychain.wipe(retaining = RETAINED_KEYS) }
        }.getOrThrow()
        // Consumption watermarks survive until the keychain wipe is acknowledged. Pending remains on any failure.
        privatePaykitAddressReservationRepo.clear()
        // The Pubky sign-in ends first, so a contact write the closing wallet fails reports the wipe, not an error.
        pubkyRepo.wipeLocalState()
        // The sign-out above keeps the Ring identities' contacts; the wipe takes the whole store.
        pubkyStore.clear()
        contactPhotos.clear()
        paykitWalletService.wipe()
        step("delete Paykit v0.1 files") { PAYKIT_LEGACY_FILES.forEach { context.dataStoreFile(it).delete() } }
        coreService.wipeData().getOrThrow()
        db.clearAllTables()
        requiredStep(WipeStep.SETTINGS) { settingsStore.reset() }
        quickPayRepo.resetForWipe()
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

    private suspend fun remoteStep(
        name: String,
        timeout: Duration = REMOTE_STEP_TIMEOUT,
        block: suspend () -> Any?,
    ): Boolean = step(name) {
        // Detached, as an SDK call in flight does not end on cancellation, so the bound ends the wait instead. It keeps
        // the caller's context, as Paykit admits only the wipe's own operations while the wipe runs.
        val call = remoteScope.async(currentCoroutineContext().minusKey(Job)) { block() ?: Unit }
        try {
            val result = runCatching { withTimeoutOrNull(timeout) { call.await() } }.getOrElse {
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

        /** Paykit v0.1 stores nothing reads any more, kept for the history until a wipe. */
        internal val PAYKIT_LEGACY_FILES = listOf("private_paykit_cache.json", "paykit_outbound_delivery.json")

        /** Bounds each network cleanup step, so an unreachable server cannot hold up the wipe. */
        private val REMOTE_STEP_TIMEOUT = 15.seconds

        /** How long the last backup of the Paykit store may hold up the wipe. */
        private val PAYKIT_BACKUP_TIMEOUT = 5.seconds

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
    STOP_NODE,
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
