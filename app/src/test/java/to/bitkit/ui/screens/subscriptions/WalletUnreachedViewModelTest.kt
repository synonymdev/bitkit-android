package to.bitkit.ui.screens.subscriptions

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.repositories.PubkyIdentityReadiness
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.RingSignInError
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WalletUnreachedViewModelTest : BaseUnitTest() {
    private val mayOpenLater = MutableStateFlow(false)
    private val openToken = MutableStateFlow(0L)
    private val startsInProgress = MutableStateFlow(0)
    private val isFirstReadUnreached = MutableStateFlow(false)
    private val isRefused = MutableStateFlow(false)
    private val walletService = mock<PaykitWalletService> {
        on { mayOpenLater } doReturn mayOpenLater
        on { openToken } doReturn openToken
        on { startsInProgress } doReturn startsInProgress
        on { isFirstReadUnreached } doReturn isFirstReadUnreached
        on { isRefused } doReturn isRefused
    }
    private val awaitsSession = MutableStateFlow(false)
    private val isRestoringSession = MutableStateFlow(false)
    private val identityRefreshVersion = MutableStateFlow(0L)
    private val areLegacyPaymentsUnreached = MutableStateFlow(false)
    private val publicKey = MutableStateFlow<String?>("pubky")
    private val pubkyRepo = mock<PubkyRepo> {
        on { publicKey } doReturn publicKey
        on { areLegacyPaymentsUnreached } doReturn areLegacyPaymentsUnreached
        on { awaitsSession } doReturn awaitsSession
        on { isRestoringSession } doReturn isRestoringSession
        on { identityRefreshVersion } doReturn identityRefreshVersion
    }
    private val isWaitingForRing = MutableStateFlow(false)
    private var needsApproval = false
    private var isSessionEnded = false
    private val ringSignInRepo = mock<RingSignInRepo> {
        on { isWaitingForRing } doReturn isWaitingForRing
        onBlocking { needsApproval() } doSuspendableAnswer { needsApproval }
        onBlocking { isSessionEnded() } doSuspendableAnswer { isSessionEnded }
    }
    private val context = mock<Context> {
        on { getString(R.string.profile__auth_error_title) } doReturn "Authorization Failed"
    }

    @Test
    fun `a wallet is unreached from its first failed start until it is open, also while it tries again`() = test {
        val sut = createSut()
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
        val sut = createSut()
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
        val sut = createSut()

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
        val sut = createSut()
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
        val sut = createSut()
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
        val sut = createSut()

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
        val sut = createSut()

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
        val sut = createSut()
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
        val sut = createSut()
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
        val sut = createSut()
        assertFalse(sut.isWorking.value, "Nobody asked for it")

        sut.onClickTryAgain()
        assertTrue(sut.isWorking.value)

        startsInProgress.value = 0
        assertFalse(sut.isWorking.value)
        verify(walletService, never()).launchStart()
    }

    @Test
    fun `a wallet that something else keeps closed is unreached too, also while it tries again`() = test {
        val sut = createSut()
        startsInProgress.value = 1
        assertFalse(sut.isUnreached.value, "Still opening for the first time")

        isRefused.value = true
        startsInProgress.value = 0
        assertTrue(sut.isUnreached.value)
        whenever(walletService.launchStart()).thenReturn(Job())
        sut.onClickTryAgain()
        verify(walletService).launchStart()
        verifyBlocking(ringSignInRepo, never()) { retryPaykitWallet() }

        startsInProgress.value = 1
        assertTrue(sut.isUnreached.value, "Trying again")

        openToken.value = 1L
        assertFalse(sut.isUnreached.value, "Open")
        isRefused.value = false
        startsInProgress.value = 0
        openToken.value = 0L
        assertFalse(sut.isUnreached.value, "Closed, though nothing kept it from opening")
    }

    @Test
    fun `a wallet that only ring's approval opens is unreached, as after ring removed bitkit meanwhile`() = test {
        openToken.value = 1L
        val sut = createSut()
        assertFalse(sut.isUnreached.value)

        needsApproval = true
        openToken.value = 0L
        assertTrue(sut.isUnreached.value)

        needsApproval = false
        startsInProgress.value = 1
        assertFalse(sut.isUnreached.value, "Ring approved bitkit, and the wallet opens")

        needsApproval = true
        startsInProgress.value = 0
        assertTrue(sut.isUnreached.value)
        needsApproval = false
        publicKey.value = null
        assertFalse(sut.isUnreached.value, "Signed out")
    }

    @Test
    fun `try again asks ring where only its approval opens the wallet, and again while that waits`() = test {
        needsApproval = true
        var asked = 0
        whenever(ringSignInRepo.retryPaykitWallet()).doSuspendableAnswer {
            asked++
            try {
                isWaitingForRing.value = true
                awaitCancellation()
            } finally {
                isWaitingForRing.value = false
            }
        }
        val sut = createSut()

        repeat(2) {
            sut.onClickTryAgain()
            assertEquals(it + 1, asked)
            assertTrue(isWaitingForRing.value)
            assertFalse(sut.isWorking.value, "The button opens Ring again")
            assertTrue(sut.isUnreached.value)
        }
        verify(walletService, never()).launchStart()

        sut.stopWalletRetry()
        assertFalse(isWaitingForRing.value, "The list was left")
    }

    @Test
    fun `an open wallet whose session ring ended is unreached, and try again asks ring`() = test {
        openToken.value = 1L
        isSessionEnded = true
        whenever(ringSignInRepo.retryPaykitWallet()).thenReturn(Result.success(true))
        val sut = createSut()
        assertTrue(sut.isCutOff.value)
        assertTrue(sut.isUnreached.value)

        sut.onClickTryAgain()

        verify(ringSignInRepo).retryPaykitWallet()
        verify(walletService, never()).readAgain()

        isSessionEnded = false
        openToken.value = 2L
        assertFalse(sut.isCutOff.value, "Ring approved bitkit, and the wallet opened again")
        assertFalse(sut.isUnreached.value)
    }

    @Test
    fun `try again tells when ring refused`() = test {
        needsApproval = true
        val answer = CompletableDeferred<Result<Boolean>>()
        whenever(ringSignInRepo.retryPaykitWallet()).doSuspendableAnswer { answer.await() }
        val toasts = mutableListOf<Toast>()
        backgroundScope.launch { ToastEventBus.events.collect { toasts += it } }
        val sut = createSut()

        sut.onClickTryAgain()
        assertTrue(sut.isWorking.value, "Ring isn't open yet")
        answer.complete(Result.failure(RingSignInError()))

        assertFalse(sut.isWorking.value)
        assertEquals("Authorization Failed", toasts.single().title)
    }

    @Test
    fun `nothing opens once the list was left while ring was looked up`() = test {
        mayOpenLater.value = true
        val sut = createSut()
        for (needsApproval in listOf(true, false)) {
            val answer = CompletableDeferred<Boolean>()
            whenever(ringSignInRepo.needsApproval()).doSuspendableAnswer { answer.await() }
            sut.onClickTryAgain()
            assertTrue(sut.isWorking.value)

            sut.stopWalletRetry()
            answer.complete(needsApproval)

            assertFalse(sut.isWorking.value)
        }
        verifyBlocking(ringSignInRepo, never()) { retryPaykitWallet() }
        verify(walletService, never()).launchStart()
    }

    @Test
    fun `an empty list on screen can be tried again as soon as the session was refused`() = test {
        openToken.value = 1L
        val sut = createSut()
        assertFalse(sut.isCutOff.value)

        isSessionEnded = true
        identityRefreshVersion.value += 1

        assertTrue(sut.isCutOff.value)
        assertTrue(sut.isUnreached.value)
    }

    @Test
    fun `an identity ring removed bitkit from has no empty list, though its wallet is closed`() = test {
        openToken.value = 1L
        val sut = createSut()
        assertFalse(sut.isCutOff.value)

        needsApproval = true
        identityRefreshVersion.value += 1
        assertTrue(sut.isCutOff.value, "The wallet still closes")
        openToken.value = 0L
        assertTrue(sut.isCutOff.value, "An empty list says that it couldn't be reached")
        assertTrue(sut.isUnreached.value)

        needsApproval = false
        openToken.value = 2L
        assertFalse(sut.isCutOff.value, "Ring approved bitkit, and the wallet opened again")
    }

    @Test
    fun `a closed wallet that only ring's approval opens can be tried again however that was found`() = test {
        val sut = createSut()
        assertFalse(sut.isCutOff.value || sut.isUnreached.value)

        needsApproval = true
        identityRefreshVersion.value += 1

        assertTrue(sut.isCutOff.value)
        assertTrue(sut.isUnreached.value, "The list never only waits")
    }

    private fun createSut() = WalletUnreachedViewModel(context, walletService, pubkyRepo, ringSignInRepo)
}
