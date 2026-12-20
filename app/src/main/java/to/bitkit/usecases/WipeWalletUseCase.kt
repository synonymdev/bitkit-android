package to.bitkit.usecases

import com.google.android.gms.tasks.Task
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.data.AppDb
import to.bitkit.data.CacheStore
import to.bitkit.data.ProfileRemovalScope
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WidgetsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.runSuspendCatching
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
import kotlin.time.Duration.Companion.seconds

@Singleton
class WipeWalletUseCase @Inject constructor(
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
) {
    private val wipeMutex = Mutex()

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
                wipeAdmitted = true
                // Drain profile removal first: backup reset must follow it and still precede VSS client suspension.
                contactPaymentSettingsRepo.get().withWalletWipe(pubkyRepo::withWalletWipeAdmission) {
                    connectionRecovery.withIdentityChange(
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
                                    lightningRepo.stop().getOrThrow()
                                    profileRemovalStore.begin(attemptId)
                                    // A reset stopped before its local wipe withdraws the endpoints again: only
                                    // the local wipe erases what that needs.
                                    val isLocalWipeResumed =
                                        pending.scope == ProfileRemovalScope.WALLET_WIPE && pending.localCleanupStarted
                                    if (!isLocalWipeResumed) cleanupRemote()
                                    profileRemovalStore.beginLocalCleanup()
                                    wipeLocal(walletIndex, pause) { credentialsMayBeErased = true }.getOrThrow()
                                    profileRemovalStore.complete(attemptId)
                                    resetWalletState()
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
                lightningRepo.setWiping(false)
                backupRepo.setWiping(false)
                if (lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) {
                    backupRepo.startObservingBackups()
                }
            }
            wipeMutex.unlock()
        }
        return result.onFailure {
            Logger.error("Failed to wipe wallet", it, context = TAG)
        }
    }

    private suspend fun cleanupRemote() {
        step("remove Paykit published endpoints") { privatePaykitRepo.get().removePublishedEndpointsForCleanup(TAG) }
        step("remove Bitkit payment endpoints") { pubkyRepo.removeBitkitPaymentEndpoints() }
        step("unregister wake device") { wakeRepo.unregister() }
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
        lightningRepo.wipeStorage(walletIndex).onFailure { return Result.failure(it) }
        pubkySwapsRouteRepo.resetForWipe()
        migrationService.setNeedsPostMigrationSync(false)
        migrationService.cleanupAfterMigration()
        // The paired watch is told to unpair while the link keys exist, on a resumed wipe too, which skips the remote
        // cleanup. It keeps its own wallet: it is never erased because the phone's wallet went.
        step("unpair watch") { watchLinkRepo.get().forget() }
        onCredentialWipe()
        usdtRepo.wipe { keychain.wipe() }.getOrThrow()
        paykitUsdtPaymentRepo.resetForWipe()
        step("reset Paykit receipts") { paykitReceiptRepo.resetForWipe() }
        // Consumption watermarks survive until the keychain wipe is acknowledged. Pending remains on any failure.
        privatePaykitAddressReservationRepo.clear()
        privatePaykitRepo.get().finishProfileRemoval(pause).getOrElse { return Result.failure(it) }
        pubkyRepo.finishProfileWipeLocally()
        coreService.wipeData().getOrThrow()
        db.clearAllTables()
        settingsStore.reset()
        cacheStore.reset()
        watchOnlyAccountRepo.clear()
        widgetsStore.reset()
        step("clear watch pair prompts") { watchLinkRepo.get().clearPairPrompts() }
        blocktankRepo.resetState()
        activityRepo.resetState()
        hwWalletRepo.resetState()
        migrationService.markMigrationChecked()
        return Result.success(Unit)
    }

    private suspend fun step(name: String, block: suspend () -> Any?): Boolean =
        runSuspendCatching { block() }
            .mapCatching { if (it is Result<*>) it.getOrThrow() }
            .onFailure { Logger.warn("Failed wipe step '$name'", it, context = TAG) }
            .isSuccess

    companion object {
        private const val TAG = "WipeWalletUseCase"

        /** How long the wipe waits for each Firebase call before it moves on. */
        private val FIREBASE_TIMEOUT = 10.seconds
    }
}

class WipeAlreadyInProgress : AppError("Wallet wipe already in progress")

class WipeIncomplete(cause: Throwable? = null) : AppError("Wallet wipe did not complete, please reset again", cause)
