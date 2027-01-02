package to.bitkit.usecases

import org.junit.Test
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.repositories.BackupRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UseThisPhoneUseCaseTest : BaseUnitTest() {
    private val backupRepo = mock<BackupRepo>()
    private val walletService = mock<PaykitWalletService>()
    private val sut = UseThisPhoneUseCase(backupRepo, walletService)

    @Test
    fun `the other phone's signer is known before its wallet is taken over`() = test {
        whenever(backupRepo.mergeOtherPhonesWallet()).thenReturn(Result.success(Unit))
        whenever(walletService.useThisPhone()).thenReturn(Result.success(Unit))

        assertTrue(sut().isSuccess)

        inOrder(backupRepo, walletService) {
            verifyBlocking(backupRepo) { mergeOtherPhonesWallet() }
            verifyBlocking(walletService) { useThisPhone() }
        }
    }

    @Test
    fun `while the other phone's backup can't be read the wallet stays as it is`() = test {
        val error = AppError("offline")
        whenever(backupRepo.mergeOtherPhonesWallet()).thenReturn(Result.failure(error))

        assertSame<Throwable?>(error, sut().exceptionOrNull())

        verifyBlocking(walletService, never()) { useThisPhone() }
    }
}
