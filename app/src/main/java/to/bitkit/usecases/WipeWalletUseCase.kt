package to.bitkit.usecases

import android.content.Context
import androidx.datastore.dataStoreFile
import com.google.firebase.messaging.FirebaseMessaging
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import to.bitkit.data.AppDb
import to.bitkit.data.CacheStore
import to.bitkit.data.PubkyStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.WidgetsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WakeRepo
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.CoreService
import to.bitkit.services.MigrationService
import to.bitkit.services.paykit.PaykitV01SubscriptionsNotice
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class WipeWalletUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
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
    private val pubkySwapsRouteRepo: PubkySwapsRouteRepo,
    private val privatePaykitAddressReservationRepo: PrivatePaykitAddressReservationRepo,
    private val paykitWalletService: PaykitWalletService,
    private val paykitV01Notice: PaykitV01SubscriptionsNotice,
    private val firebaseMessaging: FirebaseMessaging,
    private val migrationService: MigrationService,
    private val usdtRepo: UsdtRepo,
    private val connectionRecovery: WalletConnectionRecovery,
    private val wakeRepo: WakeRepo,
    private val watchLinkRepo: Provider<WatchLinkRepo>,
    private val paymentRequestPresenter: Provider<PaymentRequestPresenter>,
) {
    private val wipeMutex = Mutex()

    suspend operator fun invoke(
        walletIndex: Int = 0,
        resetWalletState: () -> Unit,
        onSuccess: () -> Unit,
    ): Result<Unit> {
        if (!wipeMutex.tryLock()) return Result.failure(WipeAlreadyInProgress())
        backupRepo.setWiping(true)
        lightningRepo.setWiping(true)
        val result = try {
            runSuspendCatching {
                connectionRecovery.withIdentityChange {
                    // While the wallet is open: the node stop closes it and leaves the public endpoints up.
                    step("withdraw public endpoints") { paykitWalletService.close() }
                    stopNode().getOrThrow()
                    cleanupRemote()
                    // Until the keychain wipe, a Paykit start could still sign in and open on the old identity.
                    paykitWalletService.tearingDown { wipeLocal(walletIndex, resetWalletState) }.getOrThrow()
                    onSuccess()
                }
            }
        } finally {
            lightningRepo.setWiping(false)
            backupRepo.setWiping(false)
            wipeMutex.unlock()
        }
        return result.onFailure {
            Logger.error("Failed to wipe wallet", it, context = TAG)
            if (lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) {
                backupRepo.startObservingBackups()
            }
        }
    }

    private suspend fun stopNode(): Result<Unit> {
        backupRepo.reset()
        return lightningRepo.stop()
    }

    private suspend fun cleanupRemote() {
        // While the Pubky session can still delete them: a contact still on Paykit v0.1 would pay them after the wipe.
        step("remove Paykit v0.1 payment endpoints") { pubkyRepo.removeLegacyPaymentEndpoints() }
        step("unregister wake device") { wakeRepo.unregister() }
        // The paired watch is told to unpair while the link keys exist. It keeps its own wallet: it is never erased
        // because the phone's wallet went.
        step("unpair watch") { watchLinkRepo.get().forget() }
    }

    private suspend fun wipeLocal(walletIndex: Int, resetWalletState: () -> Unit): Result<Unit> {
        lightningRepo.wipeStorage(walletIndex).onFailure { return Result.failure(it) }
        step("clear post-migration sync flag") { migrationService.setNeedsPostMigrationSync(false) }
        step("clear migration data") { migrationService.cleanupAfterMigration() }
        step("clear Paykit address reservations") { privatePaykitAddressReservationRepo.clear() }
        // The Pubky sign-in ends first, so a contact write the closing wallet fails reports the wipe, not an error.
        step("wipe Pubky local state") { pubkyRepo.wipeLocalState() }
        // The sign-out above keeps the Ring identities' contacts; the wipe takes the whole store.
        step("clear Pubky store") { pubkyStore.clear() }
        step("wipe Paykit wallet") { paykitWalletService.wipe() }
        step("delete Paykit v0.1 files") { PAYKIT_LEGACY_FILES.forEach { context.dataStoreFile(it).delete() } }
        // After the Paykit wallet stops, so no send starts a swap claim, and before the keychain and cache go.
        pubkySwapsRouteRepo.resetForWipe()
        // Before the keychain goes, so no request check under way saves the shown requests back after it.
        paymentRequestPresenter.get().resetForWipe()
        step("reset Paykit v0.1 notice") { paykitV01Notice.reset() }
        val keychainWiped = step("wipe USDT and keychain") { usdtRepo.wipe { keychain.wipe() } }
        backupRepo.reset()
        step("delete FCM token") { firebaseMessaging.deleteToken() }
        step("wipe core data") { coreService.wipeData() }
        step("clear database") { db.clearAllTables() }
        step("reset settings") { settingsStore.reset() }
        step("reset cache") { cacheStore.reset() }
        step("clear watch-only accounts") { watchOnlyAccountRepo.clear() }
        step("reset widgets") { widgetsStore.reset() }
        step("clear watch pair prompts") { watchLinkRepo.get().clearPairPrompts() }
        blocktankRepo.resetState()
        activityRepo.resetState()
        hwWalletRepo.resetState()
        resetWalletState()
        step("mark migration checked") { migrationService.markMigrationChecked() }
        return if (keychainWiped) Result.success(Unit) else Result.failure(WipeIncomplete())
    }

    private suspend fun step(name: String, block: suspend () -> Any?): Boolean =
        runSuspendCatching { block() }
            .mapCatching { if (it is Result<*>) it.getOrThrow() }
            .onFailure { Logger.warn("Failed wipe step '$name'", it, context = TAG) }
            .isSuccess

    companion object {
        private const val TAG = "WipeWalletUseCase"

        /** Paykit v0.1 stores nothing reads any more, kept for the history until a wipe, as master's wipe cleared. */
        internal val PAYKIT_LEGACY_FILES = listOf("private_paykit_cache.json", "paykit_outbound_delivery.json")
    }
}

class WipeAlreadyInProgress : AppError("Wallet wipe already in progress")

class WipeIncomplete : AppError("Wallet wipe did not complete, please reset again")
