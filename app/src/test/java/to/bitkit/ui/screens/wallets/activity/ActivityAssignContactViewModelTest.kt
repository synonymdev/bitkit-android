package to.bitkit.ui.screens.wallets.activity

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ActivityAssignContactViewModelTest : BaseUnitTest() {
    companion object {
        private const val ACTIVITY_ID = "activity"
        private const val ALICE = "pubkyalice"
        private const val BOB = "pubkybob"
    }

    private val activityRepo = mock<ActivityRepo>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val paykitWalletService = mock<PaykitWalletService>()
    private val walletStarts = MutableStateFlow(0)
    private val signerTakeoverNeeded = MutableStateFlow(false)

    @Before
    fun setUp() {
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.isLoadingContacts).thenReturn(MutableStateFlow(false))
        whenever(paykitWalletService.startsInProgress).thenReturn(walletStarts)
        whenever(paykitWalletService.signerTakeoverNeeded).thenReturn(signerTakeoverNeeded)
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(false)
    }

    @Test
    fun `a pubky ring identity loads the contacts bitkit keeps and asks no signer takeover`() = test {
        whenever { pubkyRepo.isRingAdoptedIdentity() }.thenReturn(true)
        signerTakeoverNeeded.value = true
        val sut = createSut()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isIdentityChecked)
        assertFalse(sut.uiState.value.showSignerTakeover)
        verify(pubkyRepo).loadContacts()
    }

    @Test
    fun `signer takeover asks here too and passes the answer on`() = test {
        val sut = createSut()
        advanceUntilIdle()
        signerTakeoverNeeded.value = true
        advanceUntilIdle()

        assertTrue(sut.uiState.value.showSignerTakeover)
        sut.answerSignerTakeover(true)
        verify(paykitWalletService).answerSignerTakeover(true)
    }

    @Test
    fun `the list loads while the wallet opens, and opening it loads contacts`() = test {
        walletStarts.value = 1
        val sut = createSut()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isLoading)
        verifyBlocking(pubkyRepo) { loadContacts() }

        walletStarts.value = 0
        advanceUntilIdle()

        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `shows loading, never the empty state, from the identity check until contacts load`() = test {
        val load = CompletableDeferred<Unit>()
        whenever { pubkyRepo.loadContacts() }.doSuspendableAnswer { load.await() }
        val sut = createSut()
        advanceUntilIdle()

        assertTrue(sut.uiState.value.isIdentityChecked)
        assertTrue(sut.uiState.value.isLoading)
        load.complete(Unit)
        advanceUntilIdle()
        assertFalse(sut.uiState.value.isLoading)
    }

    @Test
    fun `a tap on a second contact while the first is assigning assigns only the first`() = test {
        val write = CompletableDeferred<Result<Unit>>()
        whenever { activityRepo.setContact(any(), any(), any(), any()) }.doSuspendableAnswer { write.await() }
        val sut = createSut()

        sut.assignContact(ACTIVITY_ID, ALICE)
        sut.assignContact(ACTIVITY_ID, BOB)
        write.complete(Result.success(Unit))
        advanceUntilIdle()

        assertEquals(ALICE, sut.uiState.value.selectedContactKey)
        verify(activityRepo, times(1)).setContact(ALICE, ACTIVITY_ID, false)
        verify(activityRepo, never()).setContact(BOB, ACTIVITY_ID, false)
    }

    private fun createSut() =
        ActivityAssignContactViewModel(mock<Context>(), testDispatcher, activityRepo, pubkyRepo, paykitWalletService)
}
