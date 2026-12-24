package to.bitkit.usecases

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Public payments are always on while a Pubky profile exists, and Settings has no toggle for them, as in 3.2.0.
 * Run at each feed pass: it turns public payments on when they are off, and waits while a backup restore runs, which
 * turns them off until it ends. A failure is logged and tried again at the next pass. Private payments need no
 * setting on v0.2: the Dispatch allow list holds them.
 */
@Singleton
class KeepContactPaymentsOnUseCase @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val settingsStore: SettingsStore,
    private val publicPaykitRepo: PublicPaykitRepo,
    private val walletRepo: WalletRepo,
    private val backupRepo: BackupRepo,
) {
    companion object {
        private const val TAG = "KeepContactPaymentsOnUseCase"
    }

    suspend operator fun invoke(): Unit = withContext(ioDispatcher) {
        val state = ContactPaymentsState(
            walletExists = walletRepo.walletExists(),
            isWiping = backupRepo.isWiping.value,
            isRestoring = backupRepo.isRestoreInProgress(),
            isPaykitUiEnabled = PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitSwitchOn.first()),
            // A profile this wallet deleted is set up again before anything is shared, and one that isn't known to be
            // there yet is looked up first.
            isProfileSetupPending = settingsStore.isPubkyProfileSetupPending.first() ||
                settingsStore.isPubkyProfileUnread.first() || settingsStore.deletedPubkyProfile.first() != null,
            isPublicOn = settingsStore.data.first().sharesPublicPaykitEndpoints,
        )
        if (!decideContactPayments(state).enablePublic) return@withContext
        Logger.info("Turning public payments on for the current profile", context = TAG)
        publicPaykitRepo.setPublicEnabled(true)
            .onFailure { Logger.warn("Failed to turn public payments on", it, context = TAG) }
    }
}

internal data class ContactPaymentsState(
    val walletExists: Boolean,
    val isWiping: Boolean,
    val isRestoring: Boolean,
    val isPaykitUiEnabled: Boolean,
    val isProfileSetupPending: Boolean,
    val isPublicOn: Boolean,
)

internal data class ContactPaymentsDecision(val enablePublic: Boolean)

internal fun decideContactPayments(state: ContactPaymentsState): ContactPaymentsDecision {
    val canRun = state.walletExists && !state.isWiping && !state.isRestoring && state.isPaykitUiEnabled &&
        !state.isProfileSetupPending
    return ContactPaymentsDecision(enablePublic = canRun && !state.isPublicOn)
}
