package to.bitkit.repositories

import app.cash.turbine.test
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.ResumedAppApproval
import com.synonym.paykit.ResumedAppApprovals
import com.synonym.paykit.ReviewedApp
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.ext.fromHex
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitSigner
import to.bitkit.services.paykit.PaykitSigningWallet
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitAppsRepoTest : BaseUnitTest() {
    companion object {
        private const val LINK = "pubkyauth://signin_grant?x-pubky-dispatch-request=a"
        private const val SELLER = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        private const val OTHER = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        private val SHOP = PubkyAuthShop(appId = "07", label = "shop-1", requestHash = "0a")
        private val ACCOUNT_SHOP = WatchOnlyAccountShop(SHOP.appId, SELLER)
    }

    private val signInIds = MutableStateFlow(0L)
    private val walletService = mock<PaykitWalletService> { on { signInId } doReturn signInIds }
    private val pubkyService = mock<PubkyService>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val accountRepo = mock<WatchOnlyAccountRepo>()
    private val signer = FakeSigner()
    private val wallet = PaykitSigningWallet(mock(), SELLER, 0) {}
    private val clock = mock<Clock>()
    private val start = Instant.fromEpochMilliseconds(1_000_000)
    private val sut by lazy {
        PaykitAppsRepo(walletService, pubkyService, pubkyRepo, accountRepo, clock, testDispatcher)
    }

    @Before
    fun setUp() {
        whenever { pubkyRepo.checkExpectedSigner(any()) }.thenReturn(Result.success(SELLER))
        whenever(clock.now()).thenReturn(start)
        openWallet()
    }

    @Test
    fun `the wallet is opened and the homeserver record republished before anything is signed`() = test {
        assertEquals(SELLER, sut.open(LINK, SELLER).getOrThrow())
        assertTrue(signer.approved.isEmpty())

        assertEquals(AppApprovalOutcome.COMPLETED, sut.approve(LINK, SHOP, SELLER).getOrThrow())

        assertEquals(listOf(LINK, LINK), signer.reviewed)
        assertEquals(1, signer.approved.size)
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED), sut.outcomes)
        inOrder(walletService, pubkyService) {
            verifyBlocking(walletService) { startSigner() }
            verifyBlocking(pubkyService) { republishIdentityIfNeeded() }
            verifyBlocking(walletService, times(2)) { withSigner<Any>(eq(wallet), any()) }
        }
    }

    @Test
    fun `a link for another pubky is refused before anything starts`() = test {
        val mismatch = PubkyAuthRequestError.SignerMismatch("other")
        whenever(pubkyRepo.checkExpectedSigner(LINK)).thenReturn(Result.failure(mismatch))

        assertEquals(mismatch, sut.open(LINK, SELLER).exceptionOrNull())

        verifyBlocking(walletService, never()) { startSigner() }
    }

    @Test
    fun `a pubky another app signs for is refused here before anything is shared or approved`() = test {
        whenever(walletService.startSigner()).doSuspendableAnswer { throw WalletException.NotSigner() }

        assertIs<WalletException.NotSigner>(sut.open(LINK, SELLER).exceptionOrNull())

        assertTrue(signer.reviewed.isEmpty())
        assertTrue(signer.approved.isEmpty())
    }

    @Test
    fun `only the pubky the user saw is asked and approves, and only on the wallet it was reviewed on`() = test {
        val mismatch = PubkyAuthRequestError.SignerMismatch(OTHER)
        assertEquals(mismatch, sut.open(LINK, "pubky$OTHER").exceptionOrNull())
        assertEquals(PubkyAuthRequestError.RequesterChanged, sut.open(LINK, null).exceptionOrNull())
        verifyBlocking(walletService, never()) { startSigner() }

        // Another pubky signed in while the wallet opened, or after it did.
        doReturn(PaykitSigningWallet(mock(), OTHER, 0) {}).whenever(walletService).signingWallet()
        val left = PubkyAuthRequestError.SignerMismatch(SELLER)
        assertEquals(left, sut.open(LINK, SELLER).exceptionOrNull())
        assertEquals(left, sut.approve(LINK, SHOP, SELLER).exceptionOrNull())
        assertTrue(signer.reviewed.isEmpty())

        openWallet()
        signer.onReview = {
            doReturn(PaykitSigningWallet(mock(), SELLER, 0) {}).whenever(walletService).signingWallet()
        }
        sut.approve(LINK, SHOP, "pubky$SELLER").getOrThrow()
        verifyBlocking(walletService, times(2)) { withSigner<Any>(eq(wallet), any()) }
        verifyBlocking(walletService, times(2)) { withSigner<Any>(any(), any()) }
    }

    @Test
    fun `a link Paykit refuses is told before anything is shared or approved`() = test {
        val refused = WalletException.InvalidInput("sign-in link relay")
        signer.reviewFailures += refused

        assertEquals(refused, sut.open(LINK, SELLER).exceptionOrNull())

        assertEquals(listOf(LINK), signer.reviewed)
        assertTrue(signer.approved.isEmpty())
    }

    @Test
    fun `an approval this device doesn't sign for is neither repeated nor resumed`() = test {
        signer.failures += WalletException.NotSigner()

        assertIs<WalletException.NotSigner>(sut.approve(LINK, SHOP, SELLER).exceptionOrNull())

        assertEquals(1, signer.approved.size)
        assertEquals(0, signer.resumes)
    }

    @Test
    fun `without the identity's key nothing is approved`() = test {
        whenever { walletService.withSigner<Any>(any(), any()) }.doSuspendableAnswer { throw PaykitWalletClosedError() }

        assertIs<PaykitWalletClosedError>(sut.approve(LINK, SHOP, SELLER).exceptionOrNull())

        assertTrue(signer.approved.isEmpty())
        assertTrue(sut.outcomes.isEmpty())
    }

    @Test
    fun `the account's setup is finished only when its shop has joined, at once or after a resume`() = test {
        for (outcome in AppApprovalOutcome.entries - AppApprovalOutcome.COMPLETED) {
            signer.outcome = outcome
            sut.approve(LINK, SHOP, SELLER)
            resume(outcome)
        }
        verifyBlocking(accountRepo, never()) { finishSetup(any()) }

        resume(AppApprovalOutcome.COMPLETED)
        verifyBlocking(accountRepo) { finishSetup(ACCOUNT_SHOP) }

        signer.outcome = AppApprovalOutcome.COMPLETED
        sut.approve(LINK, SHOP, SELLER)
        verifyBlocking(accountRepo, times(2)) { finishSetup(ACCOUNT_SHOP) }
    }

    @Test
    fun `a shop that joins as its seller signs out finishes the account of that seller`() = test {
        val gate = CompletableDeferred<Unit>()
        signer.approveGate = gate
        val approval = launch { sut.approve(LINK, SHOP, SELLER) }
        runCurrent()
        signInAgain(OTHER)

        gate.complete(Unit)
        approval.join()

        verifyBlocking(accountRepo) { finishSetup(ACCOUNT_SHOP) }
        verifyBlocking(accountRepo, times(1)) { finishSetup(any()) }
    }

    @Test
    fun `a setup that can't be saved as finished changes no outcome`() = test {
        whenever(accountRepo.finishSetup(any())).doSuspendableAnswer { error("store") }

        assertEquals(AppApprovalOutcome.COMPLETED, sut.approve(LINK, SHOP, SELLER).getOrThrow())
    }

    @Test
    fun `a busy signer reviews again by itself and any other failed review is not repeated`() = test {
        signer.reviewFailures += listOf(inUse(), inUse())
        assertEquals(AppApprovalOutcome.COMPLETED, sut.approve(LINK, SHOP, SELLER).getOrThrow())
        assertEquals(3, signer.reviewed.size)
        assertEquals(1, signer.approved.size)
        assertEquals(2_000, currentTime)

        signer.reviewed.clear()
        signer.reviewFailures += WalletException.Storage(StorageException.Full())
        assertIs<WalletException.Storage>(sut.approve(LINK, SHOP, SELLER).exceptionOrNull())
        assertEquals(1, signer.reviewed.size)
        assertEquals(1, signer.approved.size)
        assertEquals(0, signer.resumes)
    }

    @Test
    fun `no outcome is followed by a second approval, not even after a resume`() = test {
        for (outcome in AppApprovalOutcome.entries) {
            signer.approved.clear()
            signer.outcome = outcome
            assertEquals(outcome, sut.approve(LINK, SHOP, SELLER).getOrThrow())
            resume(outcome)
            assertEquals(1, signer.approved.size, "$outcome")
        }
    }

    @Test
    fun `an approval that could not be saved is not made again, and a resume tells how it ended`() = test {
        for (failure in listOf(inUse(), WalletException.Storage(StorageException.Full()))) {
            for (outcome in AppApprovalOutcome.entries) {
                signer.approved.clear()
                signer.resumes = 0
                signer.failures += listOf(failure, inUse())
                signer.resumed = resumedApprovals(outcome)

                sut.resumedOutcomes.test {
                    assertEquals(outcome, sut.approve(LINK, SHOP, SELLER).getOrThrow())
                    expectNoEvents()
                }

                assertEquals(1, signer.approved.size, "$outcome")
                assertEquals(2, signer.resumes, "$outcome")
                assertEquals(outcome, sut.outcomes[SHOP.appId])
            }
        }
    }

    @Test
    fun `with nothing kept a failed approval is left to the user, whose next one gets its own review`() = test {
        signer.failures += WalletException.Storage(StorageException.Full())
        assertIs<WalletException.Storage>(sut.approve(LINK, SHOP, SELLER).exceptionOrNull())
        signer.failures += WalletException.RuntimeUnavailable()
        assertIs<WalletException.RuntimeUnavailable>(sut.approve(LINK, SHOP, SELLER).exceptionOrNull())
        assertEquals(2, signer.approved.size)
        assertEquals(1, signer.resumes)
        assertTrue(sut.outcomes.isEmpty())

        assertEquals(AppApprovalOutcome.COMPLETED, sut.approve(LINK, SHOP, SELLER).getOrThrow())

        assertEquals(listOf(LINK, LINK, LINK), signer.reviewed)
        assertEquals(3, signer.approved.distinctBy { System.identityHashCode(it) }.size)
        signer.approved.forEach { verify(it).close() }
    }

    @Test
    fun `a failed save tells how other approvals ended`() = test {
        signer.failures += WalletException.Storage(StorageException.Full())
        signer.resumed = ResumedAppApprovals(
            listOf(ResumedAppApproval("08".fromHex(), AppApprovalOutcome.COMPLETED)),
            periodicWorkError = null,
        )

        assertIs<WalletException.Storage>(sut.approve(LINK, SHOP, SELLER).exceptionOrNull())

        sut.resumedOutcomes.test { assertEquals(AppApprovalOutcome.COMPLETED, awaitItem()) }
        verifyBlocking(accountRepo) { finishSetup(WatchOnlyAccountShop("08", SELLER)) }
    }

    @Test
    fun `a resume waits for an approval that is running`() = test {
        val gate = CompletableDeferred<Unit>()
        signer.approveGate = gate
        val approval = launch { sut.approve(LINK, SHOP, SELLER) }
        runCurrent()
        assertEquals(1, signer.approved.size)

        val resume = launch { sut.resumeApprovalsOnce() }
        runCurrent()
        assertEquals(0, signer.resumes)

        gate.complete(Unit)
        approval.join()
        resume.join()
        assertEquals(1, signer.resumes)
    }

    @Test
    fun `a resumed approval is told once and a pending one not at all`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        sut.approve(LINK, SHOP, SELLER)

        sut.resumedOutcomes.test {
            resume(AppApprovalOutcome.PENDING)
            expectNoEvents()
            repeat(3) { resume(AppApprovalOutcome.UNCONFIRMED) }
            assertEquals(AppApprovalOutcome.UNCONFIRMED, awaitItem())
            expectNoEvents()
            resume(AppApprovalOutcome.COMPLETED)
            assertEquals(AppApprovalOutcome.COMPLETED, awaitItem())
        }
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED), sut.outcomes)
    }

    @Test
    fun `an approval a sheet waits for is told only there, also when Paykit no longer names it`() = test {
        val ends = mapOf(
            AppApprovalOutcome.COMPLETED to resumedApprovals(AppApprovalOutcome.COMPLETED),
            AppApprovalOutcome.DROPPED to resumedApprovals(AppApprovalOutcome.DROPPED),
            null to ResumedAppApprovals(emptyList(), null),
        )
        signer.outcome = AppApprovalOutcome.PENDING
        sut.resumedOutcomes.test {
            for ((expected, resumed) in ends) {
                sut.approve(LINK, SHOP, SELLER)
                // The sheet that was closed and opened again waits anew.
                val left = launch { sut.awaitOutcome(SHOP.appId) }
                val end = async { sut.awaitOutcome(SHOP.appId) }
                runCurrent()
                left.cancel()
                resume(AppApprovalOutcome.PENDING)
                assertTrue(end.isActive)

                signer.resumed = resumed
                sut.resumeApprovalsOnce()
                assertEquals(expected, end.await())
                expectNoEvents()
            }

            sut.approve(LINK, SHOP, SELLER)
            resume(AppApprovalOutcome.COMPLETED)
            assertEquals(AppApprovalOutcome.COMPLETED, awaitItem())
        }
    }

    @Test
    fun `an outcome the sheet already told is not told again by a resume`() = test {
        signer.outcome = AppApprovalOutcome.UNCONFIRMED
        sut.approve(LINK, SHOP, SELLER)

        sut.resumedOutcomes.test {
            resume(AppApprovalOutcome.UNCONFIRMED)
            expectNoEvents()
        }
    }

    @Test
    fun `an outcome is kept for a screen that opens later`() = test {
        resume(AppApprovalOutcome.DROPPED)

        sut.resumedOutcomes.test { assertEquals(AppApprovalOutcome.DROPPED, awaitItem()) }
    }

    @Test
    fun `nothing of an ended sign-in shows, wakes or holds up the next one`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        backgroundScope.launch { sut.followPendingApprovals() }
        resume(AppApprovalOutcome.UNCONFIRMED)
        assertFalse(sut.isResumeDue())
        signInAgain()

        assertTrue(sut.outcomes.isEmpty())
        assertTrue(sut.isResumeDue())
        sut.resumedOutcomes.test {
            expectNoEvents()
            // News for this sign-in, though the one before ended the same.
            resume(AppApprovalOutcome.UNCONFIRMED)
            assertEquals(AppApprovalOutcome.UNCONFIRMED, awaitItem())

            sut.approve(LINK, SHOP, SELLER)
            val wait = launch { sut.awaitOutcome(SHOP.appId) }
            runCurrent()
            signInAgain()
            val resumes = signer.resumes
            advanceTimeBy(5.minutes)
            assertEquals(resumes, signer.resumes)

            // The wait of the ended sign-in is told neither this outcome nor that there is none.
            resume(AppApprovalOutcome.COMPLETED)
            assertEquals(AppApprovalOutcome.COMPLETED, awaitItem())
            assertTrue(wait.isActive)
            wait.cancel()
        }
    }

    @Test
    fun `an approval and a resume that outlast their sign-in leave nothing in the next one`() = test {
        for (outcome in AppApprovalOutcome.entries) {
            val gate = CompletableDeferred<Unit>()
            signer.outcome = outcome
            signer.approveGate = gate
            val approval = launch { sut.approve(LINK, SHOP, SELLER) }
            runCurrent()
            signInAgain()
            gate.complete(Unit)
            approval.join()
            assertTrue(sut.outcomes.isEmpty(), "$outcome")

            val resumeGate = CompletableDeferred<Unit>()
            signer.resumeGate = resumeGate
            sut.resumedOutcomes.test {
                val resume = launch { resume(outcome) }
                runCurrent()
                signInAgain()
                resumeGate.complete(Unit)
                resume.join()
                expectNoEvents()
            }
            assertTrue(sut.outcomes.isEmpty(), "$outcome")
            assertTrue(sut.isResumeDue(), "$outcome")
        }
    }

    @Test
    fun `a failed resume leaves the next one free, and approvals are told despite failed periodic work`() = test {
        signer.failures += WalletException.RuntimeUnavailable()
        sut.resumeApprovalsOnce()
        whenever(walletService.signingWallet()).thenAnswer { throw PaykitWalletClosedError() }
        sut.resumeApprovalsOnce()
        openWallet()

        sut.resumedOutcomes.test {
            resume(AppApprovalOutcome.COMPLETED, WalletException.RuntimeUnavailable())
            assertEquals(AppApprovalOutcome.COMPLETED, awaitItem())
        }
    }

    @Test
    fun `one resume runs at a time`() = test {
        val gate = CompletableDeferred<Unit>()
        signer.resumeGate = gate
        val first = launch { sut.resumeApprovalsOnce() }
        runCurrent()

        sut.resumeApprovalsOnce()
        gate.complete(Unit)
        first.join()

        assertEquals(1, signer.resumes)
    }

    @Test
    fun `a return to the app resumes again after an hour, or at once while something is open`() = test {
        assertTrue(sut.isResumeDue())
        resume(AppApprovalOutcome.COMPLETED)
        assertFalse(sut.isResumeDue())
        whenever(clock.now()).thenReturn(start + 59.minutes)
        assertFalse(sut.isResumeDue())
        whenever(clock.now()).thenReturn(start + 1.hours)
        assertTrue(sut.isResumeDue())

        // A phone clock set back must not hold the resume off for longer.
        whenever(clock.now()).thenReturn(start - 1.minutes)
        assertTrue(sut.isResumeDue())

        resume(AppApprovalOutcome.PENDING)
        assertTrue(sut.isResumeDue())
        resume(AppApprovalOutcome.UNCONFIRMED)
        assertFalse(sut.isResumeDue())
        resume(AppApprovalOutcome.COMPLETED, WalletException.RuntimeUnavailable())
        assertTrue(sut.isResumeDue())
        resume(AppApprovalOutcome.COMPLETED)
        signer.failures += WalletException.RuntimeUnavailable()
        sut.resumeApprovalsOnce()
        assertTrue(sut.isResumeDue())
    }

    @Test
    fun `an approval left open goes on at the next return, however short after the last resume`() = test {
        resume(AppApprovalOutcome.COMPLETED)
        signer.outcome = AppApprovalOutcome.PENDING

        sut.approve(LINK, SHOP, SELLER)

        assertTrue(sut.isResumeDue())
        sut.resumeApprovalsIfDue()
        advanceUntilIdle()
        assertEquals(2, signer.resumes)
        sut.resumeApprovalsIfDue()
        advanceUntilIdle()
        assertEquals(2, signer.resumes)
    }

    @Test
    fun `a resume publishes the homeserver record before Paykit asks for a grant`() = test {
        whenever { pubkyService.republishIdentityIfNeeded() }.doSuspendableAnswer { assertEquals(0, signer.resumes) }

        sut.resumeApprovalsOnce()

        verifyBlocking(pubkyService) { republishIdentityIfNeeded() }
        assertEquals(1, signer.resumes)
    }

    // The same pubky or another one: what an approval belongs to is the sign-in.
    private fun signInAgain(publicKey: String = SELLER) {
        signInIds.value++
        doReturn(PaykitSigningWallet(mock(), publicKey, signInIds.value) {}).whenever(walletService).signingWallet()
    }

    private fun openWallet() {
        doReturn(wallet).whenever(walletService).signingWallet()
        whenever { walletService.withSigner<Any>(any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend (PaykitSigner) -> Any>(1).invoke(signer)
        }
    }

    @Test
    fun `a pending approval goes on every minute until it ends, also after a failed resume`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        signer.resumed = resumedApprovals(AppApprovalOutcome.PENDING)
        backgroundScope.launch { sut.followPendingApprovals() }
        advanceTimeBy(5.minutes)
        assertEquals(0, signer.resumes)

        sut.approve(LINK, SHOP, SELLER)
        advanceTimeBy(59.seconds)
        assertEquals(0, signer.resumes)
        advanceTimeBy(2.seconds)
        assertEquals(1, signer.resumes)

        signer.failures += WalletException.RuntimeUnavailable()
        advanceTimeBy(1.minutes)
        assertEquals(2, signer.resumes)
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.PENDING), sut.outcomes)

        signer.resumed = resumedApprovals(AppApprovalOutcome.COMPLETED)
        advanceTimeBy(10.minutes)
        assertEquals(3, signer.resumes)
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED), sut.outcomes)
    }

    @Test
    fun `a pending approval Paykit no longer names is not gone on with`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        backgroundScope.launch { sut.followPendingApprovals() }
        sut.approve(LINK, SHOP, SELLER)

        signer.resumed = ResumedAppApprovals(emptyList(), null)
        advanceTimeBy(10.minutes)

        assertEquals(1, signer.resumes)
        assertTrue(sut.outcomes.isEmpty())
    }

    private suspend fun resume(outcome: AppApprovalOutcome, periodicWorkError: WalletException? = null) {
        signer.resumed = resumedApprovals(outcome, periodicWorkError)
        sut.resumeApprovalsOnce()
    }

    private fun resumedApprovals(outcome: AppApprovalOutcome, periodicWorkError: WalletException? = null) =
        ResumedAppApprovals(listOf(ResumedAppApproval(SHOP.appId.fromHex(), outcome)), periodicWorkError)

    private fun inUse() = WalletException.Storage(StorageException.InUse())

    private class FakeSigner : PaykitSigner {
        val reviewed = mutableListOf<String>()
        val approved = mutableListOf<ReviewedApp>()
        val reviewFailures = ArrayDeque<WalletException>()
        val failures = ArrayDeque<WalletException>()
        var outcome = AppApprovalOutcome.COMPLETED
        var resumed = ResumedAppApprovals(emptyList(), null)
        var approveGate: CompletableDeferred<Unit>? = null
        var resumeGate: CompletableDeferred<Unit>? = null
        var resumes = 0
        var onReview = {}

        override suspend fun reviewApp(link: String): ReviewedApp {
            reviewed += link
            onReview()
            reviewFailures.removeFirstOrNull()?.let { throw it }
            return mock()
        }

        override suspend fun approveApp(app: ReviewedApp): AppApprovalOutcome {
            approved += app
            approveGate?.await()
            failures.removeFirstOrNull()?.let { throw it }
            return outcome
        }

        override suspend fun resumeAppApprovals(): ResumedAppApprovals {
            resumes++
            resumeGate?.await()
            failures.removeFirstOrNull()?.let { throw it }
            return resumed
        }
    }
}
