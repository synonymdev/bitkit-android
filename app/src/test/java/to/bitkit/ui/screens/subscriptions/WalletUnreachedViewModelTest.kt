package to.bitkit.ui.screens.subscriptions

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.repositories.PubkyIdentityReadiness
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WalletUnreachedViewModelTest : BaseUnitTest() {
    private val mayOpenLater = MutableStateFlow(false)
    private val openToken = MutableStateFlow(0L)
    private val startsInProgress = MutableStateFlow(0)
    private val isFirstReadUnreached = MutableStateFlow(false)
    private val walletService = mock<PaykitWalletService> {
        on { mayOpenLater } doReturn mayOpenLater
        on { openToken } doReturn openToken
        on { startsInProgress } doReturn startsInProgress
        on { isFirstReadUnreached } doReturn isFirstReadUnreached
    }
    private val awaitsSession = MutableStateFlow(false)
    private val isRestoringSession = MutableStateFlow(false)
    private val areLegacyPaymentsUnreached = MutableStateFlow(false)
    private val pubkyRepo = mock<PubkyRepo> {
        on { areLegacyPaymentsUnreached } doReturn areLegacyPaymentsUnreached
        on { awaitsSession } doReturn awaitsSession
        on { isRestoringSession } doReturn isRestoringSession
    }

    @Test
    fun `a wallet is unreached from its first failed start until it is open, also while it tries again`() = test {
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)
        startsInProgress.value = 1
        assertFalse(sut.isUnreached.value, "Still opening for the first time")

        startsInProgress.value = 0
        assertFalse(sut.isUnreached.value, "Closed, though nothing kept it from opening")

        mayOpenLater.value = true
        assertTrue(sut.isUnreached.value)

        startsInProgress.value = 1
        assertTrue(sut.isUnreached.value, "Trying again")

        mayOpenLater.value = false
        openToken.value = 1L
        assertFalse(sut.isUnreached.value, "Open")

        mayOpenLater.value = true
        assertFalse(sut.isUnreached.value, "Open, with a session that couldn't be checked")
    }

    // As at a start of the app without a connection, before any wallet was set up here.
    @Test
    fun `a wallet is unreached, too, while the session it needs can't be restored`() = test {
        awaitsSession.value = true
        isRestoringSession.value = true
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)
        assertFalse(sut.isUnreached.value, "Restoring the session for the first time")

        isRestoringSession.value = false
        assertTrue(sut.isUnreached.value)

        isRestoringSession.value = true
        assertTrue(sut.isUnreached.value, "Trying again")

        awaitsSession.value = false
        isRestoringSession.value = false
        startsInProgress.value = 1
        assertFalse(sut.isUnreached.value, "The homeserver answered, and the wallet opens")
    }

    @Test
    fun `a wallet that opens before its session is there is not unreached`() = test {
        awaitsSession.value = true
        isRestoringSession.value = true
        startsInProgress.value = 1
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)

        isRestoringSession.value = false
        assertFalse(sut.isUnreached.value, "Opening from this phone")

        openToken.value = 1L
        startsInProgress.value = 0
        assertFalse(sut.isUnreached.value, "Open")
    }

    @Test
    fun `an open wallet is unreached while its first read is, which try again makes`() = test {
        openToken.value = 1L
        // Its contacts can't be read either.
        startsInProgress.value = 1
        val read = CompletableDeferred<Unit>()
        whenever(walletService.readAgain()).doSuspendableAnswer { read.await() }
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)
        assertFalse(sut.isUnreached.value)

        isFirstReadUnreached.value = true
        assertTrue(sut.isUnreached.value)

        repeat(2) { sut.onClickTryAgain() }
        verifyBlocking(walletService) { readAgain() }
        assertTrue(sut.isWorking.value)
        assertTrue(sut.isUnreached.value, "Trying again")

        isFirstReadUnreached.value = false
        read.complete(Unit)
        assertFalse(sut.isWorking.value)
        assertFalse(sut.isUnreached.value)
        verify(walletService, never()).launchStart()
    }

    @Test
    fun `an open wallet is unreached while its payments of Bitkit 3_2 are, which try again imports`() = test {
        openToken.value = 1L
        val imported = CompletableDeferred<Boolean>()
        whenever(pubkyRepo.importLegacyContacts()).doSuspendableAnswer { imported.await() }
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)
        assertFalse(sut.isUnreached.value)

        areLegacyPaymentsUnreached.value = true
        assertTrue(sut.isUnreached.value)

        repeat(2) { sut.onClickTryAgain() }
        verifyBlocking(pubkyRepo) { importLegacyContacts() }
        assertTrue(sut.isWorking.value)

        imported.complete(false)
        assertFalse(sut.isWorking.value)
        assertTrue(sut.isUnreached.value)
    }

    @Test
    fun `try again restores the session first when the wallet waits for it`() = test {
        awaitsSession.value = true
        val restore = CompletableDeferred<PubkyIdentityReadiness>()
        whenever(pubkyRepo.awaitIdentityReady()).doSuspendableAnswer { restore.await() }
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)

        repeat(2) { sut.onClickTryAgain() }
        verify(pubkyRepo).awaitIdentityReady()
        assertTrue(sut.isWorking.value)

        restore.complete(PubkyIdentityReadiness.Unavailable)
        assertFalse(sut.isWorking.value)
        // The sign-in opens the wallet itself, and without one it can't open.
        verify(walletService, never()).launchStart()
    }

    @Test
    fun `try again with an open wallet ends with the read of its payments, and the sign-in goes on by itself`() = test {
        openToken.value = 1L
        isFirstReadUnreached.value = true
        awaitsSession.value = true
        whenever(pubkyRepo.awaitIdentityReady()).doSuspendableAnswer {
            isRestoringSession.value = true
            awaitCancellation()
        }
        var read = CompletableDeferred<Unit>()
        whenever(walletService.readAgain()).doSuspendableAnswer { read.await() }
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)

        sut.onClickTryAgain()
        assertTrue(sut.isWorking.value)
        read.complete(Unit)
        assertFalse(sut.isWorking.value)

        read = CompletableDeferred()
        sut.onClickTryAgain()
        assertTrue(sut.isWorking.value)
        verifyBlocking(walletService, times(2)) { readAgain() }
        verifyBlocking(pubkyRepo) { awaitIdentityReady() }
    }

    @Test
    fun `try again opens the wallet at once, and once while that runs`() = test {
        mayOpenLater.value = true
        val starts = List(2) { Job() }
        whenever(walletService.launchStart()).thenReturn(starts.first(), starts.last())
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)
        assertFalse(sut.isWorking.value)

        repeat(2) { sut.onClickTryAgain() }
        verify(walletService).launchStart()
        assertTrue(sut.isWorking.value)

        starts.first().complete()
        assertFalse(sut.isWorking.value)

        sut.onClickTryAgain()
        verify(walletService, times(2)).launchStart()
    }

    @Test
    fun `try again ends with a sign-out, and is there anew for the next identity`() = test {
        mayOpenLater.value = true
        val waits = mutableListOf<CompletableDeferred<Unit>>()
        whenever(walletService.awaitMayStart()).doSuspendableAnswer {
            CompletableDeferred<Unit>().also { waits += it }.await()
        }
        whenever(walletService.launchStart()).thenReturn(Job())
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)
        sut.onClickTryAgain()
        assertTrue(sut.isWorking.value)

        mayOpenLater.value = false
        assertFalse(sut.isWorking.value)
        waits.single().complete(Unit)
        verify(walletService, never()).launchStart()

        mayOpenLater.value = true
        assertFalse(sut.isWorking.value, "Nobody asked for it")
        sut.onClickTryAgain()
        waits.last().complete(Unit)
        verify(walletService).launchStart()
    }

    @Test
    fun `try again while the wallet tries by itself makes no other start and ends with that one`() = test {
        mayOpenLater.value = true
        startsInProgress.value = 1
        val sut = WalletUnreachedViewModel(walletService, pubkyRepo)
        assertFalse(sut.isWorking.value, "Nobody asked for it")

        sut.onClickTryAgain()
        assertTrue(sut.isWorking.value)

        startsInProgress.value = 0
        assertFalse(sut.isWorking.value)
        verify(walletService, never()).launchStart()
    }
}
