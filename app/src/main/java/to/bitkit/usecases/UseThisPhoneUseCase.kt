package to.bitkit.usecases

import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.BackupRepo
import to.bitkit.services.paykit.PaykitWalletService
import javax.inject.Inject
import javax.inject.Singleton

/** Goes on with the payments on this phone, which pauses them on the one the wallet was restored on. */
@Singleton
class UseThisPhoneUseCase @Inject constructor(
    private val backupRepo: BackupRepo,
    private val paykitWalletService: PaykitWalletService,
) {
    suspend operator fun invoke(): Result<Unit> = runSuspendCatching {
        // First, as it names the signer of the other phone, which this one takes over with the wallet.
        backupRepo.mergeOtherPhonesWallet().getOrThrow()
        paykitWalletService.useThisPhone().getOrThrow()
    }
}
