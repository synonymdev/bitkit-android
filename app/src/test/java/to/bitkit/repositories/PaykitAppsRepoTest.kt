package to.bitkit.repositories

import app.cash.turbine.test
import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.AppReviewView
import com.synonym.paykit.AppScope
import com.synonym.paykit.AppStandingView
import com.synonym.paykit.AppSummaryView
import com.synonym.paykit.GrantPathView
import com.synonym.paykit.PathAccessKind
import com.synonym.paykit.ResumedAppApproval
import com.synonym.paykit.ResumedAppApprovals
import com.synonym.paykit.ReviewedApp
import com.synonym.paykit.RevokedApp
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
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
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAuthorizedApp
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitSigner
import to.bitkit.services.paykit.PaykitSignerRestoreUsed
import to.bitkit.services.paykit.PaykitSigningWallet
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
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
        private const val NEWER_LINK = "pubkyauth://signin_grant?x-pubky-dispatch-request=b"
        private const val NEWEST_LINK = "pubkyauth://signin_grant?x-pubky-dispatch-request=c"
        private const val SELLER = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        private const val OTHER = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        private const val CLIENT_ID = "shop.example"
        private const val RECORD_PATH = "/pub/paykit/v0/apps/07"
        private val SIGNER_ID = ByteArray(16) { 9 }
        private val SHOP = PubkyAuthShop(appId = "07", label = "shop-1", requestHash = "0a")
        private val ACCOUNT_SHOP = WatchOnlyAccountShop(SHOP.appId, SELLER)
        private val SHOP_SCOPES =
            listOf(AppScope.RequestLabel(SHOP.label), AppScope.Settlements, AppScope.Contacts)

        /** The folders Paykit adds for a shop's rights. */
        private val SHOP_FOLDERS = listOf(
            GrantPathView(
                "/priv/paykit/v1/payee/labels/shop/",
                PathAccessKind.READ_WRITE,
                "Keep the history of payments received through this app",
            ),
            GrantPathView(
                "/priv/paykit/v1/settlements/",
                PathAccessKind.READ_WRITE,
                "Keep track of which payments were credited",
            ),
        )
    }

    private val signInIds = MutableStateFlow(0L)
    private val walletService = mock<PaykitWalletService> { on { signInId } doReturn signInIds }
    private val identityUpdates = MutableStateFlow(0L)
    private val requests = mock<PaykitWalletRequests> { on { identityUpdates } doReturn identityUpdates }
    private val pubkyService = mock<PubkyService>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val accountRepo = mock<WatchOnlyAccountRepo> {
        on { requestFingerprint(any()) } doAnswer { it.getArgument(0) }
    }
    private val signer = FakeSigner()
    private val stored = MutableStateFlow(PubkyStoreData())
    private val pubkyStore = mock<PubkyStore> { on { data } doReturn stored }
    private val wallet = PaykitSigningWallet(mock(), SELLER, 0) {}
    private val clock = mock<Clock>()
    private val start = Instant.fromEpochMilliseconds(1_000_000)
    private val sut by lazy {
        PaykitAppsRepo(
            walletService = walletService,
            requests = requests,
            pubkyService = pubkyService,
            pubkyRepo = pubkyRepo,
            watchOnlyAccountRepo = accountRepo,
            pubkyStore = pubkyStore,
            clock = clock,
            ioDispatcher = testDispatcher,
        )
    }

    @Before
    fun setUp() {
        whenever { pubkyRepo.checkExpectedSigner(any()) }.thenReturn(Result.success(SELLER))
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0).invoke(stored.value)
            Unit
        }
        whenever { walletService.appId() }.thenReturn("01")
        whenever { walletService.isSessionRefused() }.thenReturn(false)
        whenever { walletService.mayBeSessionRefused() }.thenReturn(false)
        whenever { walletService.signerError(any()) }.thenAnswer { it.getArgument(0) }
        whenever(clock.now()).thenReturn(start)
        openWallet()
    }

    @Test
    fun `the wallet is opened and the homeserver record republished before anything is signed`() = test {
        assertSame(wallet, sut.open(LINK, SELLER).getOrThrow())
        assertTrue(signer.approved.isEmpty())

        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())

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
    fun `an open wallet approves, lists and disconnects nothing while bitkit waits for ring's approval`() = test {
        signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
        val calls = listOf<suspend () -> Result<*>>(
            { sut.open(LINK, SELLER) },
            { sut.loadApps() },
            { sut.disconnect(SHOP.appId) },
        )
        whenever(walletService.mayBeSessionRefused()).thenReturn(true)
        for ((index, call) in calls.withIndex()) {
            assertIs<PaykitWalletClosedError>(call().exceptionOrNull(), "It can't be read, $index")
        }

        whenever(walletService.isSessionRefused()).thenReturn(true)
        for ((index, call) in calls.withIndex()) {
            assertIs<WalletException.NotSigner>(call().exceptionOrNull(), "$index")
        }

        // The start comes first, as it can bring a new session.
        verifyBlocking(walletService, times(2 * calls.size)) { startSigner() }
        assertTrue(signer.reviewed.isEmpty())
        assertTrue(signer.disconnects.isEmpty())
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
        assertTrue(signer.reviewed.isEmpty())

        // The same pubky's wallet opened anew meanwhile.
        doReturn(PaykitSigningWallet(mock(), SELLER, 0) {}).whenever(walletService).signingWallet()
        sut.approve(LINK, SHOP, CLIENT_ID, wallet).getOrThrow()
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
    fun `a link with Paykit's folders for the shop's rights is approved`() = test {
        signer.grantPaths = SHOP_FOLDERS

        assertEquals(wallet, sut.open(LINK, SELLER).getOrThrow())
        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())

        assertEquals(1, signer.approved.size)
    }

    @Test
    fun `a link that asks for the user's files too is refused before anything is shared, approved or named`() = test {
        val file = GrantPathView("/pub/pubky.app/profile.json", PathAccessKind.READ_WRITE, null)
        signer.grantPaths = SHOP_FOLDERS + file
        val refused = PubkyAuthRequestError.InvalidBitkitClaimCapabilities

        assertEquals(refused, sut.open(LINK, SELLER).exceptionOrNull())
        assertEquals(refused, approve().exceptionOrNull())

        assertEquals(listOf(LINK, LINK), signer.reviewed)
        signer.reviews.forEach { verify(it).close() }
        assertTrue(signer.approved.isEmpty())
        assertTrue(stored.value.authorizedAppNames.isEmpty())
        assertTrue(sut.outcomes.isEmpty())
        verifyBlocking(pubkyService, never()) { republishIdentityIfNeeded() }
    }

    @Test
    fun `the apps of a pubky another app signs for are neither listed nor disconnected here`() = test {
        whenever(walletService.startSigner()).doSuspendableAnswer { throw WalletException.NotSigner() }

        assertIs<WalletException.NotSigner>(sut.loadApps().exceptionOrNull())
        assertIs<WalletException.NotSigner>(sut.disconnect(SHOP.appId).exceptionOrNull())

        assertTrue(signer.disconnects.isEmpty())
    }

    @Test
    fun `an open wallet's list tells too that only the user's tap has this phone sign`() = test {
        val missing = WalletException.SignerRestoreRequired()
        signer.failures += missing
        whenever(walletService.repairSigner(wallet)).doSuspendableAnswer { throw missing }
        whenever { walletService.signerError(missing) }.thenReturn(WalletException.NotSigner())

        assertIs<WalletException.NotSigner>(sut.loadApps().exceptionOrNull())
    }

    @Test
    fun `an approval this device doesn't sign for is neither repeated nor resumed`() = test {
        signer.failures += WalletException.NotSigner()

        assertIs<WalletException.NotSigner>(approve().exceptionOrNull())

        assertEquals(1, signer.approved.size)
        assertEquals(0, signer.resumes)
    }

    @Test
    fun `without the identity's key nothing is approved, listed or disconnected`() = test {
        whenever { walletService.withSigner<Any>(any(), any()) }.doSuspendableAnswer { throw PaykitWalletClosedError() }

        assertIs<PaykitWalletClosedError>(approve().exceptionOrNull())

        assertIs<PaykitWalletClosedError>(sut.loadApps().exceptionOrNull())
        assertIs<PaykitWalletClosedError>(sut.disconnect(SHOP.appId).exceptionOrNull())
        assertTrue(signer.approved.isEmpty())
        assertTrue(signer.disconnects.isEmpty())
        assertTrue(sut.outcomes.isEmpty())
    }

    @Test
    fun `the account's setup is finished only when its shop has joined, at once or after a resume`() = test {
        for (outcome in AppApprovalOutcome.entries - AppApprovalOutcome.COMPLETED) {
            signer.outcome = outcome
            approve()
            resume(outcome)
        }
        signer.outcome = AppApprovalOutcome.PENDING
        approve()
        verifyBlocking(accountRepo, never()) { finishSetup(any()) }

        resume(AppApprovalOutcome.COMPLETED)
        verifyBlocking(accountRepo) { finishSetup(ACCOUNT_SHOP) }

        signer.outcome = AppApprovalOutcome.COMPLETED
        approve()
        verifyBlocking(accountRepo, times(2)) { finishSetup(ACCOUNT_SHOP) }
    }

    @Test
    fun `an approval ends its own setup before it finishes it, and a resume ends none that runs`() = test {
        resume(AppApprovalOutcome.COMPLETED)
        verify(accountRepo, never()).endSetup()
        clearInvocations(accountRepo)

        approve().getOrThrow()
        inOrder(accountRepo) {
            verify(accountRepo).endSetup()
            verifyBlocking(accountRepo) { finishSetup(ACCOUNT_SHOP) }
        }

        signer.failures += WalletException.RuntimeUnavailable()
        assertTrue(approve().isFailure)
        verify(accountRepo, times(2)).endSetup()
    }

    @Test
    fun `a shop that joins as its seller signs out finishes the account of that seller`() = test {
        val gate = CompletableDeferred<Unit>()
        signer.approveGate = gate
        val approval = launch { approve() }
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

        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())
    }

    @Test
    fun `a busy signer reviews again by itself and any other failed review is not repeated`() = test {
        signer.reviewFailures += listOf(inUse(), inUse())
        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())
        assertEquals(3, signer.reviewed.size)
        assertEquals(1, signer.approved.size)
        assertEquals(2_000, currentTime)

        signer.reviewed.clear()
        signer.reviewFailures += WalletException.Storage(StorageException.Full())
        assertIs<WalletException.Storage>(approve().exceptionOrNull())
        assertEquals(1, signer.reviewed.size)
        assertEquals(1, signer.approved.size)
        assertEquals(0, signer.resumes)
    }

    @Test
    fun `a busy signer gets the same review again until it takes it, however long that is`() = test {
        signer.approveFailures += List(30) { inUse() }

        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())

        assertEquals(1, signer.reviewed.size)
        assertEquals(31, signer.approved.size)
        assertEquals(1, signer.approved.distinctBy { System.identityHashCode(it) }.size)
        assertEquals(0, signer.resumes)
    }

    @Test
    fun `an approval that waits for a busy signer ends with its wallet`() = test {
        signer.approveFailures += List(30) { inUse() }
        val approval = async { approve() }
        advanceTimeBy(5.seconds)
        assertTrue(approval.isActive)

        whenever { walletService.withSigner<Any>(eq(wallet), any()) }.doSuspendableAnswer {
            throw PaykitWalletClosedError()
        }

        assertIs<PaykitWalletClosedError>(approval.await().exceptionOrNull())
        assertTrue(sut.outcomes.isEmpty())
    }

    @Test
    fun `no outcome is followed by a second approval, not even after a resume`() = test {
        for (outcome in AppApprovalOutcome.entries) {
            signer.approved.clear()
            signer.outcome = outcome
            assertEquals(outcome, approve().getOrThrow())
            resume(outcome)
            assertEquals(1, signer.approved.size, "$outcome")
        }
    }

    @Test
    fun `an approval that could not be saved is not made again, and a resume tells how it ended`() = test {
        sut.resumeOnce()
        for (outcome in AppApprovalOutcome.entries) {
            signer.approved.clear()
            signer.resumes = 0
            signer.failures += listOf(WalletException.Storage(StorageException.Full()), inUse())
            signer.resumed = resumedApprovals(outcome)

            sut.untoldOutcomes.test {
                assertEquals(outcome, approveOnSheet().getOrThrow())
                expectNoEvents()
            }

            assertEquals(1, signer.approved.size, "$outcome")
            assertEquals(2, signer.resumes, "$outcome")
            assertEquals(outcome, sut.outcomes[SHOP.appId])
        }
    }

    @Test
    fun `with nothing kept a failed approval is left to the user, whose next one gets its own review`() = test {
        signer.failures += WalletException.Storage(StorageException.Full())
        assertIs<WalletException.Storage>(approve().exceptionOrNull())
        signer.failures += WalletException.RuntimeUnavailable()
        assertIs<WalletException.RuntimeUnavailable>(approve().exceptionOrNull())
        assertEquals(2, signer.approved.size)
        assertEquals(1, signer.resumes)
        assertTrue(sut.outcomes.isEmpty())

        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())

        assertEquals(listOf(LINK, LINK, LINK), signer.reviewed)
        assertEquals(3, signer.approved.distinctBy { System.identityHashCode(it) }.size)
        signer.approved.forEach { verify(it).close() }
    }

    @Test
    fun `a failed save tells how other approvals ended`() = test {
        signer.failures += WalletException.Storage(StorageException.Full())
        signer.resumed = ResumedAppApprovals(
            SIGNER_ID,
            listOf(ResumedAppApproval("08".fromHex(), AppApprovalOutcome.COMPLETED)),
            periodicWorkError = null,
        )

        assertIs<WalletException.Storage>(approve().exceptionOrNull())

        sut.untoldOutcomes.test { assertEquals(AppApprovalOutcome.COMPLETED, awaitItem()) }
        verifyBlocking(accountRepo) { finishSetup(WatchOnlyAccountShop("08", SELLER)) }
    }

    @Test
    fun `a resume waits for an approval that is running`() = test {
        val gate = CompletableDeferred<Unit>()
        signer.approveGate = gate
        val approval = launch { approve() }
        runCurrent()
        assertEquals(1, signer.approved.size)

        val resume = launch { sut.resumeOnce() }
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
        approve()

        sut.untoldOutcomes.test {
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
    fun `an approval a sheet follows is told only there, also when Paykit no longer names it`() = test {
        val ends = mapOf(
            AppApprovalOutcome.COMPLETED to resumedApprovals(AppApprovalOutcome.COMPLETED),
            AppApprovalOutcome.DROPPED to resumedApprovals(AppApprovalOutcome.DROPPED),
            AppApprovalOutcome.UNCONFIRMED to ResumedAppApprovals(SIGNER_ID, emptyList(), null),
        )
        signer.outcome = AppApprovalOutcome.PENDING
        sut.untoldOutcomes.test {
            for ((expected, resumed) in ends) {
                approve()
                // The sheet that was closed and opened again waits anew.
                val left = launch { followOnSheet() }
                val end = async { followOnSheet() }
                runCurrent()
                left.cancel()
                resume(AppApprovalOutcome.PENDING)
                assertTrue(end.isActive)

                signer.resumed = resumed
                sut.resumeOnce()
                assertEquals(expected, end.await())
                expectNoEvents()
            }

            approve()
            resume(AppApprovalOutcome.COMPLETED)
            assertEquals(AppApprovalOutcome.COMPLETED, awaitItem())
        }
    }

    @Test
    fun `an end its sheet went away without telling is told afterwards, once`() = test {
        val gate = CompletableDeferred<Unit>()
        sut.untoldOutcomes.test {
            for (outcome in AppApprovalOutcome.entries - AppApprovalOutcome.PENDING) {
                signer.outcome = outcome
                val sheet = launch { sut.following(SHOP.appId) { approve().also { gate.await() } } }
                runCurrent()
                resume(outcome)
                expectNoEvents()

                sheet.cancelAndJoin()
                assertEquals(outcome, awaitItem())
                resume(outcome)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `an approval goes on when its caller goes away, and tells how it ended`() = test {
        for (outcome in AppApprovalOutcome.entries - AppApprovalOutcome.PENDING) {
            val gate = CompletableDeferred<Unit>()
            signer.outcome = outcome
            signer.approveGate = gate
            sut.untoldOutcomes.test {
                val approval = launch { approve() }
                runCurrent()
                approval.cancelAndJoin()
                val resume = launch { sut.resumeOnce() }
                runCurrent()
                verify(signer.approved.last(), never()).close()
                assertEquals(0, signer.resumes)
                expectNoEvents()

                gate.complete(Unit)
                resume.join()
                assertEquals(outcome, awaitItem())
            }
            verify(signer.approved.last()).close()
            assertEquals(outcome, sut.outcomes[SHOP.appId])
            signer.resumes = 0
        }
    }

    @Test
    fun `a resume waits until an approval has been recorded`() = test {
        val setup = CompletableDeferred<Unit>()
        whenever(accountRepo.finishSetup(any())).doSuspendableAnswer { setup.await() }
        val approval = launch { approve() }
        val resume = launch { sut.resumeOnce() }
        runCurrent()
        assertEquals(1, signer.approved.size)
        assertEquals(0, signer.resumes)

        setup.complete(Unit)
        joinAll(approval, resume)

        assertEquals(1, signer.resumes)
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED), sut.outcomes)
    }

    @Test
    fun `an approval waits until a resume has recorded what it found`() = test {
        val setup = CompletableDeferred<Unit>()
        whenever(accountRepo.finishSetup(any())).doSuspendableAnswer { setup.await() }
        val resume = launch { resume(AppApprovalOutcome.COMPLETED) }
        runCurrent()

        signer.outcome = AppApprovalOutcome.PENDING
        val approval = launch { approve() }
        runCurrent()
        assertTrue(signer.reviewed.isEmpty())
        setup.complete(Unit)
        joinAll(resume, approval)

        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.PENDING), sut.outcomes)
        assertTrue(sut.isResumeDue())
    }

    @Test
    fun `an earlier approval of a shop stays known when its next one fails`() = test {
        backgroundScope.launch { sut.followPendingApprovals() }
        for (outcome in listOf(AppApprovalOutcome.PENDING, AppApprovalOutcome.UNCONFIRMED)) {
            signer.outcome = outcome
            approveOnSheet()
            signer.reviewFailures += WalletException.RuntimeUnavailable()

            assertIs<WalletException.RuntimeUnavailable>(approveOnSheet().exceptionOrNull())

            assertEquals(mapOf(SHOP.appId to outcome), sut.outcomes)
            // Paykit names it again, which is no news.
            sut.untoldOutcomes.test {
                resume(outcome)
                expectNoEvents()
            }
        }
    }

    @Test
    fun `a pending approval goes on after a newer one of its shop failed`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        approveOnSheet()
        resume(AppApprovalOutcome.PENDING)
        backgroundScope.launch { sut.followPendingApprovals() }

        for (failures in listOf(signer.reviewFailures, signer.approveFailures)) {
            failures += WalletException.RuntimeUnavailable()
            assertTrue(approveOnSheet(NEWER_LINK).isFailure)
            assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.PENDING), sut.outcomes)
            assertTrue(sut.isResumeDue())
        }
        val resumesBefore = signer.resumes
        advanceTimeBy(61.seconds)
        assertEquals(resumesBefore + 1, signer.resumes)

        signer.resumed = resumedApprovals(AppApprovalOutcome.COMPLETED)
        sut.untoldOutcomes.test {
            advanceTimeBy(1.minutes)
            assertEquals(AppApprovalOutcome.COMPLETED, awaitItem())
        }
        verifyBlocking(accountRepo) { finishEarlierSetup(ACCOUNT_SHOP, setOf(NEWER_LINK)) }
    }

    @Test
    fun `an earlier approval that ends after a newer one is neither shown nor told as that`() = test {
        for (newer in listOf(AppApprovalOutcome.COMPLETED, AppApprovalOutcome.DROPPED)) {
            signer.outcome = AppApprovalOutcome.PENDING
            approveOnSheet()
            signer.outcome = newer
            approveOnSheet(NEWER_LINK)
            clearInvocations(accountRepo)

            sut.untoldOutcomes.test {
                for (earlier in AppApprovalOutcome.entries) {
                    resume(earlier)
                    assertEquals(mapOf(SHOP.appId to newer), sut.outcomes)
                }
                expectNoEvents()
            }

            // The shop joined by it, and has the account that was shared for it.
            verifyBlocking(accountRepo) { finishEarlierSetup(ACCOUNT_SHOP, setOf(NEWER_LINK)) }
            verifyBlocking(accountRepo, never()) { finishSetup(any()) }
        }
    }

    @Test
    fun `while two approvals of a shop go on its sheet waits for the newer one`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        approveOnSheet()
        approveOnSheet(NEWER_LINK)
        val end = async { followOnSheet() }
        runCurrent()

        sut.untoldOutcomes.test {
            for (earlier in AppApprovalOutcome.entries) {
                resume(earlier, AppApprovalOutcome.PENDING)
                assertTrue(end.isActive, "$earlier")
                assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.PENDING), sut.outcomes)
            }
            verifyBlocking(accountRepo) { finishEarlierSetup(ACCOUNT_SHOP, setOf(NEWER_LINK)) }
            verifyBlocking(accountRepo, never()) { finishSetup(any()) }

            resume(AppApprovalOutcome.DROPPED, AppApprovalOutcome.COMPLETED)
            assertEquals(AppApprovalOutcome.COMPLETED, end.await())
            expectNoEvents()
        }
        verifyBlocking(accountRepo) { finishSetup(ACCOUNT_SHOP) }
    }

    @Test
    fun `the end of an earlier approval doesn't stand for a newer one that could not be saved`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        approveOnSheet()

        sut.untoldOutcomes.test {
            // Paykit names one link, so it is the earlier one, and that ends as itself.
            signer.failures += WalletException.Storage(StorageException.Full())
            signer.resumed = resumedApprovals(AppApprovalOutcome.UNCONFIRMED)
            assertIs<WalletException.Storage>(approveOnSheet(NEWER_LINK).exceptionOrNull())
            assertEquals(AppApprovalOutcome.UNCONFIRMED, awaitItem())

            // With two of them the newer one was kept.
            signer.failures += WalletException.Storage(StorageException.Full())
            signer.resumed = resumedApprovals(AppApprovalOutcome.UNCONFIRMED, AppApprovalOutcome.COMPLETED)
            assertEquals(AppApprovalOutcome.COMPLETED, approveOnSheet(NEWER_LINK).getOrThrow())
            expectNoEvents()
        }
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED), sut.outcomes)
    }

    @Test
    fun `a new approval that failed is not taken for one of several earlier ones`() = test {
        val pending = AppApprovalOutcome.PENDING
        val unconfirmed = AppApprovalOutcome.UNCONFIRMED
        val completed = AppApprovalOutcome.COMPLETED
        // How the two earlier ones stood, those Paykit names after the failure, and how the new one stands then.
        val cases = listOf(
            Triple(listOf(pending, completed), listOf(completed), null),
            Triple(listOf(pending, completed), listOf(completed, pending), pending),
            Triple(listOf(unconfirmed, AppApprovalOutcome.DROPPED), listOf(unconfirmed), null),
            Triple(listOf(unconfirmed, unconfirmed), listOf(unconfirmed, unconfirmed), null),
            Triple(listOf(unconfirmed, unconfirmed), listOf(unconfirmed, unconfirmed, completed), completed),
        )
        for ((earlier, named, expected) in cases) {
            signInAgain()
            resume()
            listOf(LINK, NEWER_LINK).zip(earlier).forEach { (link, outcome) ->
                signer.outcome = outcome
                approve(link).getOrThrow()
            }

            assertEquals(expected, approveUnsaved(NEWEST_LINK, *named.toTypedArray()), "$earlier $named")
        }
    }

    @Test
    fun `a new approval that failed is not taken for one the wallet opened with`() = test {
        for (hasResumed in listOf(false, true)) {
            signInAgain()
            if (hasResumed) resume(AppApprovalOutcome.PENDING)

            assertNull(approveUnsaved(LINK, AppApprovalOutcome.COMPLETED), "$hasResumed")
        }
    }

    @Test
    fun `an approval kept at its second try still counts beside an earlier one`() = test {
        val pending = AppApprovalOutcome.PENDING
        resume()
        signer.outcome = pending
        approve(LINK).getOrThrow()
        approve(NEWER_LINK).getOrThrow()
        assertEquals(pending, approveUnsaved(NEWER_LINK, pending, pending))

        assertNull(approveUnsaved(NEWEST_LINK, pending, pending))
    }

    @Test
    fun `an earlier approval that completes finishes no account set up for a newer link that failed`() = test {
        for (newer in listOf(null, AppApprovalOutcome.DROPPED)) {
            signInAgain()
            resume()
            signer.outcome = AppApprovalOutcome.PENDING
            approve(LINK).getOrThrow()
            newer?.let {
                signer.outcome = it
                approve(NEWER_LINK).getOrThrow()
            }
            clearInvocations(accountRepo)

            assertNull(approveUnsaved(NEWEST_LINK, AppApprovalOutcome.COMPLETED))

            val waitingLinks = setOfNotNull(NEWEST_LINK, NEWER_LINK.takeIf { newer != null })
            verifyBlocking(accountRepo) { finishEarlierSetup(ACCOUNT_SHOP, waitingLinks) }
            verifyBlocking(accountRepo, never()) { finishSetup(any()) }
        }
    }

    @Test
    fun `an approval that may have been saved is the last one for the accounts`() = test {
        resume()
        signer.outcome = AppApprovalOutcome.PENDING
        approve(LINK).getOrThrow()
        signer.approveFailures += WalletException.Storage(StorageException.Full())
        signer.failures += WalletException.Storage(StorageException.Full())
        assertTrue(approve(NEWER_LINK).isFailure)

        resume(AppApprovalOutcome.COMPLETED, AppApprovalOutcome.PENDING)

        verifyBlocking(accountRepo) { finishEarlierSetup(ACCOUNT_SHOP, setOf(NEWER_LINK)) }
        verifyBlocking(accountRepo, never()) { finishSetup(any()) }
    }

    @Test
    fun `an earlier approval that ends later finishes no account set up for a newer link that failed`() = test {
        val pending = listOf(AppApprovalOutcome.PENDING)
        val completed = listOf(AppApprovalOutcome.COMPLETED)
        val full = WalletException.Storage(StorageException.Full())
        // How the newer approval failed and the resume after it, and what the resumes name then.
        val cases = listOf(
            Triple(full, full, listOf(completed)),
            Triple(full, full, listOf(pending, completed)),
            Triple(full, null, listOf(pending, completed)),
            Triple(WalletException.ApprovalRefused(), null, listOf(completed)),
        )
        for ((failure, resumeFailure, resumes) in cases) {
            signInAgain()
            resume()
            signer.outcome = AppApprovalOutcome.PENDING
            approve(LINK).getOrThrow()
            signer.approveFailures += failure
            resumeFailure?.let { signer.failures += it }
            signer.resumed = resumedApprovals(*resumes.first().toTypedArray())
            assertTrue(approve(NEWER_LINK).isFailure)
            clearInvocations(accountRepo)

            resumes.forEach { resume(*it.toTypedArray()) }

            verifyBlocking(accountRepo) { finishEarlierSetup(ACCOUNT_SHOP, setOf(NEWER_LINK)) }
            verifyBlocking(accountRepo, never()) { finishSetup(any()) }
        }
    }

    @Test
    fun `an approval that may have been saved finishes its account only once that is sure`() = test {
        val pending = AppApprovalOutcome.PENDING
        val completed = AppApprovalOutcome.COMPLETED
        // The last approval is over, so those named are an earlier one's, and the new one's only if there is one more.
        val cases = listOf(
            listOf(listOf(completed)) to false,
            listOf(listOf(completed, pending)) to false,
            listOf(listOf(pending, pending), listOf(completed, pending)) to false,
            listOf(listOf(pending, pending), listOf(completed, pending), listOf(completed)) to true,
        )
        for ((resumes, isFinished) in cases) {
            signInAgain()
            resume()
            listOf(LINK to pending, NEWER_LINK to completed).forEach { (link, outcome) ->
                signer.outcome = outcome
                approve(link).getOrThrow()
            }
            signer.approveFailures += WalletException.Storage(StorageException.Full())
            signer.failures += WalletException.Storage(StorageException.Full())
            assertTrue(approve(NEWEST_LINK).isFailure)
            clearInvocations(accountRepo)

            resumes.forEach { resume(*it.toTypedArray()) }

            verifyBlocking(accountRepo) { finishEarlierSetup(eq(ACCOUNT_SHOP), argThat { NEWEST_LINK in this }) }
            verifyBlocking(accountRepo, times(if (isFinished) 1 else 0)) { finishSetup(any()) }
        }
    }

    @Test
    fun `an earlier approval that completes finishes no account of a link that is tried again`() = test {
        val pending = AppApprovalOutcome.PENDING
        val completed = AppApprovalOutcome.COMPLETED
        for ((named, expected) in listOf(listOf(completed, pending) to pending, listOf(completed) to null)) {
            signInAgain()
            resume()
            signer.outcome = pending
            approve(LINK).getOrThrow()
            approve(NEWER_LINK).getOrThrow()
            clearInvocations(accountRepo)

            assertEquals(expected, approveUnsaved(NEWER_LINK, *named.toTypedArray()))

            verifyBlocking(accountRepo) { finishEarlierSetup(ACCOUNT_SHOP, setOf(NEWER_LINK)) }
            verifyBlocking(accountRepo, never()) { finishSetup(any()) }
        }
    }

    @Test
    fun `the account of a link that failed waits for the approval of the next link`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        approve(LINK).getOrThrow()
        signer.approveFailures += WalletException.ApprovalRefused()
        assertTrue(approve(NEWER_LINK).isFailure)
        approve(NEWEST_LINK).getOrThrow()

        resume(AppApprovalOutcome.COMPLETED, AppApprovalOutcome.PENDING)
        verifyBlocking(accountRepo) { finishEarlierSetup(ACCOUNT_SHOP, setOf(NEWER_LINK, NEWEST_LINK)) }
        verifyBlocking(accountRepo, never()) { finishSetup(any()) }

        resume(AppApprovalOutcome.COMPLETED)
        verifyBlocking(accountRepo) { finishSetup(ACCOUNT_SHOP) }
    }

    @Test
    fun `an approval that may have been saved is told once it ended, though an earlier one had ended`() = test {
        backgroundScope.launch { sut.followPendingApprovals() }
        approveOnSheet()
        signer.approveFailures += WalletException.Storage(StorageException.Full())
        signer.failures += WalletException.RuntimeUnavailable()
        assertIs<WalletException.Storage>(approveOnSheet(NEWER_LINK).exceptionOrNull())

        sut.untoldOutcomes.test {
            signer.resumed = resumedApprovals(AppApprovalOutcome.DROPPED)
            advanceTimeBy(61.seconds)
            assertEquals(AppApprovalOutcome.DROPPED, awaitItem())
        }
    }

    @Test
    fun `an outcome the sheet already told is not told again by a resume`() = test {
        signer.outcome = AppApprovalOutcome.UNCONFIRMED
        approveOnSheet()

        sut.untoldOutcomes.test {
            resume(AppApprovalOutcome.UNCONFIRMED)
            expectNoEvents()
        }
    }

    @Test
    fun `an outcome is kept for a screen that opens later`() = test {
        resume(AppApprovalOutcome.DROPPED)

        sut.untoldOutcomes.test { assertEquals(AppApprovalOutcome.DROPPED, awaitItem()) }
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
        sut.untoldOutcomes.test {
            expectNoEvents()
            // News for this sign-in, though the one before ended the same.
            resume(AppApprovalOutcome.UNCONFIRMED)
            assertEquals(AppApprovalOutcome.UNCONFIRMED, awaitItem())

            approve()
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
            val approval = launch { approve() }
            runCurrent()
            signInAgain()
            gate.complete(Unit)
            approval.join()
            assertTrue(sut.outcomes.isEmpty(), "$outcome")

            val resumeGate = CompletableDeferred<Unit>()
            signer.resumeGate = resumeGate
            sut.untoldOutcomes.test {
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
    fun `a call that outlasts its sign-in holds up nothing in the next one`() = test {
        val gate = CompletableDeferred<Unit>()
        signer.resumeGate = gate
        sut.resume()
        runCurrent()
        signInAgain()
        signer.resumeGate = null
        signer.resumed = resumedApprovals(AppApprovalOutcome.DROPPED)
        sut.resume()
        runCurrent()
        val resumed = sut.outcomes

        signer.approveGate = gate
        launch { approve() }
        runCurrent()
        signInAgain()
        signer.approveGate = null
        val approval = async { approve() }
        val list = async { sut.loadApps() }
        runCurrent()
        val states = listOf(approval.isCompleted, list.isCompleted)
        gate.complete(Unit)

        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.DROPPED), resumed)
        assertEquals(listOf(true, true), states)
    }

    @Test
    fun `a wait that starts after its sign-in ended tells nothing`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        approve()
        signInAgain()

        val wait = launch { sut.awaitOutcome(SHOP.appId) }
        runCurrent()

        assertTrue(wait.isActive)
        wait.cancel()
    }

    @Test
    fun `a failed resume leaves the next one free, and approvals are told despite failed periodic work`() = test {
        signer.failures += WalletException.RuntimeUnavailable()
        sut.resumeOnce()
        whenever(walletService.signingWallet()).thenAnswer { throw PaykitWalletClosedError() }
        sut.resumeOnce()
        openWallet()

        sut.untoldOutcomes.test {
            resume(AppApprovalOutcome.COMPLETED, periodicWorkError = WalletException.RuntimeUnavailable())
            assertEquals(AppApprovalOutcome.COMPLETED, awaitItem())
        }
    }

    @Test
    fun `one resume runs at a time, and one more follows however often it was asked for meanwhile`() = test {
        val gate = CompletableDeferred<Unit>()
        signer.resumeGate = gate
        sut.resume()
        runCurrent()

        repeat(3) { sut.resume() }
        runCurrent()
        assertEquals(1, signer.resumes)
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, signer.resumes)
    }

    @Test
    fun `a wallet that opens while another one's resume waits for the signer is resumed after it`() = test {
        signer.failures += inUse()
        sut.resume()
        runCurrent()
        assertEquals(1, signer.resumes)

        signInAgain(OTHER)
        whenever { walletService.withSigner<Any>(eq(wallet), any()) }.doSuspendableAnswer {
            throw PaykitWalletClosedError()
        }
        signer.resumed = resumedApprovals(AppApprovalOutcome.COMPLETED)
        sut.resume()
        advanceUntilIdle()

        assertEquals(2, signer.resumes)
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED), sut.outcomes)
    }

    @Test
    fun `an open list hears of an app that joined and of a disconnect, whoever made it`() = test {
        sut.listChanges.test {
            approve()
            awaitItem()
            for (outcome in AppApprovalOutcome.entries - AppApprovalOutcome.COMPLETED) {
                signer.outcome = outcome
                approve()
            }
            expectNoEvents()
            // As soon as it joined, and at the end of the resume.
            resume(AppApprovalOutcome.COMPLETED)
            repeat(2) { awaitItem() }

            signer.resumed = ResumedAppApprovals(SIGNER_ID, emptyList(), null)
            signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
            sut.resumeOnce()
            awaitItem()
            expectNoEvents()

            sut.disconnect(SHOP.appId).getOrThrow()
            awaitItem()
        }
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
        resume(AppApprovalOutcome.COMPLETED, periodicWorkError = WalletException.RuntimeUnavailable())
        assertTrue(sut.isResumeDue())
        resume(AppApprovalOutcome.COMPLETED)
        signer.failures += WalletException.RuntimeUnavailable()
        sut.resumeOnce()
        assertTrue(sut.isResumeDue())
    }

    @Test
    fun `an open list hears at once that another app signs for the pubky, and that bitkit does again`() = test {
        signer.listed = listOf(app(SHOP.appId))
        sut.resumeOnce()
        assertFalse(sut.isResumeDue())

        sut.listChanges.test {
            signer.isTakenOver = true
            assertEquals(1, sut.loadApps().getOrThrow().size)
            expectNoEvents()

            identityUpdates.value++
            runCurrent()
            awaitItem()
            assertIs<WalletException.NotSigner>(sut.loadApps().exceptionOrNull())

            signer.takeOver()
            identityUpdates.value++
            advanceTimeBy(61.seconds)
            awaitItem()
            assertEquals(1, sut.loadApps().getOrThrow().size)
        }
    }

    @Test
    fun `an open list hears of the end of each resume, however it ended`() = test {
        sut.listChanges.test {
            // The second time too, as the list may not have loaded after the first one.
            repeat(2) {
                signer.failures += WalletException.NotSigner()
                sut.resumeOnce()
                awaitItem()
            }
            signer.failures += WalletException.RuntimeUnavailable()
            sut.resumeOnce()
            awaitItem()

            signer.resumedFirst += signer.resumed.copy(periodicWorkError = WalletException.SignerRestoreRequired())
            whenever(walletService.repairSigner(wallet)).doSuspendableAnswer { throw WalletException.NotSigner() }
            sut.resumeOnce()
            awaitItem()

            whenever(walletService.signingWallet()).thenAnswer { throw PaykitWalletClosedError() }
            sut.resumeOnce()
            awaitItem()
            expectNoEvents()
        }
    }

    @Test
    fun `an open list hears of the end of the resume after a failed save too, however it ended`() = test {
        signer.isTakenOver = true
        sut.listChanges.test {
            // Paykit says that another app signs beside its answer the first time, and in place of one after that.
            repeat(2) {
                signer.approveFailures += WalletException.Storage(StorageException.Full())
                assertIs<WalletException.Storage>(approve().exceptionOrNull())
                awaitItem()
                expectNoEvents()
            }
        }
        assertEquals(2, signer.resumes)
    }

    @Test
    fun `nothing goes on while the profile is deleted, and what is pending does once that failed`() = test {
        resume(AppApprovalOutcome.PENDING)
        backgroundScope.launch { sut.followPendingApprovals() }
        whenever(pubkyRepo.isDeletingProfile()).thenReturn(true)

        advanceTimeBy(5.minutes)
        sut.resumeIfDue()
        runCurrent()
        assertEquals(1, signer.resumes)
        assertTrue(sut.isResumeDue())

        whenever(pubkyRepo.isDeletingProfile()).thenReturn(false)
        advanceTimeBy(61.seconds)
        assertEquals(2, signer.resumes)
    }

    @Test
    fun `a deletion of the profile that begins while a resume waits for its turn holds it back`() = test {
        signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
        val listGate = CompletableDeferred<Unit>()
        signer.listGate = listGate
        val list = launch { sut.loadApps() }
        val resume = launch { sut.resumeOnce() }
        runCurrent()

        whenever(pubkyRepo.isDeletingProfile()).thenReturn(true)
        listGate.complete(Unit)
        list.join()
        resume.join()

        assertEquals(0, signer.resumes)
        verifyBlocking(pubkyService, never()) { republishIdentityIfNeeded() }
        assertTrue(signer.disconnects.isEmpty())
        assertTrue(sut.isResumeDue())
    }

    @Test
    fun `a list opened after the pubky's document changed knows that another app signs`() = test {
        signer.listed = listOf(app(SHOP.appId))
        signer.isTakenOver = true
        // Nothing here was needed when it changed.
        identityUpdates.value = 1

        assertTrue(sut.outcomes.isEmpty())
        runCurrent()

        assertEquals(1, signer.resumes)
        assertIs<WalletException.NotSigner>(sut.loadApps().exceptionOrNull())
    }

    @Test
    fun `a change of the pubky's document is looked at once, and more of them once a minute`() = test {
        sut.resumeOnce()

        identityUpdates.value++
        runCurrent()
        assertEquals(2, signer.resumes)

        repeat(3) {
            identityUpdates.value++
            advanceTimeBy(15.seconds)
        }
        assertEquals(2, signer.resumes)
        advanceTimeBy(16.seconds)
        assertEquals(3, signer.resumes)

        advanceTimeBy(3.hours)
        assertEquals(3, signer.resumes)
    }

    @Test
    fun `a change bitkit itself makes to the pubky's document is looked at once more, and that ends it`() = test {
        sut.resumeOnce()
        // As when an app's certificate is due: what is published then isn't due again.
        signer.onResume = { if (signer.resumes == 2) identityUpdates.value++ }
        // An open list loads after each resume, and asks for none.
        var loads = 0
        backgroundScope.launch { sut.listChanges.collect { sut.loadApps().onSuccess { loads++ } } }

        identityUpdates.value++
        advanceTimeBy(3.hours)

        assertEquals(3, signer.resumes)
        assertEquals(2, loads)
        assertEquals(2, identityUpdates.value)
    }

    @Test
    fun `a change of the pubky's document that can't be looked at stays due for the next return`() = test {
        class Hindrance(val begin: suspend () -> Unit, val end: suspend () -> Unit)
        val hindrances = listOf(
            // The wallet closed, as in the background.
            Hindrance(
                begin = { whenever(walletService.signingWallet()).thenAnswer { throw PaykitWalletClosedError() } },
                end = { openWallet() },
            ),
            Hindrance(
                begin = { whenever(walletService.mayBeSessionRefused()).thenReturn(true) },
                end = { whenever(walletService.mayBeSessionRefused()).thenReturn(false) },
            ),
        )
        for ((index, hindrance) in hindrances.withIndex()) {
            sut.resumeOnce()
            assertFalse(sut.isResumeDue(), "$index")
            val resumesBefore = signer.resumes

            hindrance.begin()
            identityUpdates.value++
            advanceTimeBy(5.minutes)
            assertEquals(resumesBefore, signer.resumes, "$index")
            assertTrue(sut.isResumeDue(), "$index")

            hindrance.end()
            sut.resumeIfDue()
            runCurrent()
            assertEquals(resumesBefore + 1, signer.resumes, "$index")
            assertFalse(sut.isResumeDue(), "$index")
        }
    }

    @Test
    fun `a change of the pubky's document waits while bitkit takes it over or starts its account again`() = test {
        sut.resumeOnce()
        signer.isTakenOver = true
        // Paykit runs one call of the signer at a time and does nothing for another one meanwhile.
        signer.busy = CompletableDeferred()

        sut.listChanges.test {
            identityUpdates.value++
            advanceTimeBy(30.seconds)
            assertEquals(1, signer.resumes)
            expectNoEvents()

            signer.takeOver()
            signer.busy?.complete(Unit)
            advanceTimeBy(2.seconds)
            assertEquals(2, signer.resumes)
            awaitItem()
        }
    }

    @Test
    fun `a change of the pubky's document waits while the profile is deleted`() = test {
        sut.resumeOnce()
        val isDeleted = CompletableDeferred<Unit>()
        whenever { pubkyRepo.awaitProfileDeletion() }.doSuspendableAnswer { isDeleted.await() }

        identityUpdates.value++
        advanceTimeBy(5.minutes)
        assertEquals(1, signer.resumes)

        // It failed, so the pubky is still here.
        isDeleted.complete(Unit)
        runCurrent()
        assertEquals(2, signer.resumes)
    }

    @Test
    fun `an approval left open goes on at the next return, however short after the last resume`() = test {
        resume(AppApprovalOutcome.COMPLETED)
        signer.outcome = AppApprovalOutcome.PENDING

        approve()

        assertTrue(sut.isResumeDue())
        sut.resumeIfDue()
        advanceUntilIdle()
        assertEquals(2, signer.resumes)
        sut.resumeIfDue()
        advanceUntilIdle()
        assertEquals(2, signer.resumes)
    }

    @Test
    fun `an approval left open while a resume runs goes on at the next return`() = test {
        val gate = CompletableDeferred<Unit>()
        signer.listGate = gate
        signer.outcome = AppApprovalOutcome.PENDING
        val resuming = launch { sut.resumeOnce() }
        runCurrent()

        // It waits for the resume's use of the signer to end.
        val approving = launch { approve() }
        runCurrent()
        assertTrue(signer.approved.isEmpty())
        gate.complete(Unit)
        joinAll(resuming, approving)

        assertEquals(1, signer.approved.size)
        assertTrue(sut.isResumeDue())
    }

    @Test
    fun `a resume publishes the homeserver record before Paykit asks for a grant`() = test {
        whenever { pubkyService.republishIdentityIfNeeded() }.doSuspendableAnswer { assertEquals(0, signer.resumes) }

        sut.resumeOnce()

        verifyBlocking(pubkyService) { republishIdentityIfNeeded() }
        assertEquals(1, signer.resumes)
    }

    @Test
    fun `an app's name is kept only when its link is approved`() = test {
        stored.value = PubkyStoreData(authorizedAppNames = names("earlier.example"))
        val before = stored.value
        sut.open(LINK, SELLER).getOrThrow()
        assertEquals(before, stored.value)
        signer.reviewFailures += WalletException.RuntimeUnavailable()
        approve()
        assertEquals(before, stored.value)

        approve().getOrThrow()

        assertEquals(names(CLIENT_ID), stored.value.authorizedAppNames)
    }

    @Test
    fun `an app connected to two identities has the name of each one's link`() = test {
        signer.listed = listOf(app(SHOP.appId))
        approve().getOrThrow()

        signInAgain("pubky$OTHER")
        assertNull(sut.loadApps().getOrThrow().single().clientId)
        sut.approve(LINK, SHOP, "other.example", walletService.signingWallet()).getOrThrow()
        assertEquals("other.example", sut.loadApps().getOrThrow().single().clientId)

        signInAgain()
        assertEquals(CLIENT_ID, sut.loadApps().getOrThrow().single().clientId)
    }

    @Test
    fun `a name that can't be kept doesn't stop the approval`() = test {
        whenever { pubkyStore.update(any()) }.doSuspendableAnswer { error("store") }

        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())
    }

    @Test
    fun `a label another connected app uses is refused before anything is shared`() = test {
        val refused = WalletException.Permanent(mock<WalletFailure> { on { code() } doReturn "label_taken" })
        signer.reviewFailures += refused

        assertSame(refused, sut.open(LINK, SELLER).exceptionOrNull())

        assertTrue(stored.value.authorizedAppNames.isEmpty())
        verifyBlocking(pubkyService, never()) { republishIdentityIfNeeded() }
    }

    @Test
    fun `the list has this phone's app first, each app's name and standing, and no finished disconnect`() = test {
        stored.value = PubkyStoreData(authorizedAppNames = names(CLIENT_ID), disconnectedApps = finished("0c"))
        val past = start.toEpochMilliseconds().toULong()
        signer.listed = listOf(
            app("07", scopes = SHOP_SCOPES),
            app("08", expiresAtMs = past),
            app("09", AppStandingView.Removed),
            app("01"),
            app("0c", AppStandingView.Removed),
        )

        val apps = sut.loadApps().getOrThrow()

        assertEquals(
            listOf(
                "01" to PaykitAuthorizedApp.Status.THIS_DEVICE,
                "07" to PaykitAuthorizedApp.Status.CONNECTED,
                "08" to PaykitAuthorizedApp.Status.EXPIRED,
                "09" to PaykitAuthorizedApp.Status.DISCONNECTED,
            ),
            apps.map { it.appId to it.status },
        )
        assertEquals(listOf(PubkyService.clientId, CLIENT_ID, null, null), apps.map { it.clientId })
    }

    @Test
    fun `an app disconnected from one identity is still listed and disconnected for another`() = test {
        signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
        assertTrue(sut.disconnect(SHOP.appId).getOrThrow())
        assertTrue(sut.loadApps().getOrThrow().isEmpty())

        doReturn(PaykitSigningWallet(mock(), "pubky$OTHER", 0) {}).whenever(walletService).signingWallet()
        signer.listed = listOf(app(SHOP.appId))
        assertEquals(PaykitAuthorizedApp.Status.CONNECTED, sut.loadApps().getOrThrow().single().status)
        assertTrue(sut.disconnect(SHOP.appId).getOrThrow())

        assertEquals(2, signer.disconnects.count { it.startsWith("revoke") })
        assertEquals(
            finished(SHOP.appId) + ("pubky$OTHER" to setOf(SHOP.appId)),
            stored.value.disconnectedApps,
        )
    }

    @Test
    fun `an app that is connected is never hidden`() = test {
        stored.value = PubkyStoreData(disconnectedApps = finished(SHOP.appId))
        signer.listed = listOf(app(SHOP.appId), app("08", AppStandingView.Unknown))

        assertEquals(listOf(SHOP.appId, "08"), sut.loadApps().getOrThrow().map { it.appId })
    }

    @Test
    fun `a list that can't be read is a failure and not an empty list`() = test {
        signer.failures += WalletException.RuntimeUnavailable()

        assertIs<WalletException.RuntimeUnavailable>(sut.loadApps().exceptionOrNull())
    }

    @Test
    fun `a takeover that was cut off is told as another app that signs, which only the user's tap finishes`() = test {
        val left = mutableListOf<Throwable>()
        whenever { walletService.withSigner<Any>(any(), any()) }.doSuspendableAnswer {
            runCatching { it.getArgument<suspend (PaykitSigner) -> Any>(1).invoke(signer) }
                .onFailure(left::add).getOrThrow()
        }
        whenever(walletService.canManageHere()).thenReturn(true)
        signer.failures += unavailable()

        assertIs<WalletException.NotSigner>(sut.loadApps().exceptionOrNull())
        // The wallet service takes any answer of Paykit's for what its signer says.
        assertFalse(left.single() is WalletException)

        // One that Pubky Ring shares, or while another phone goes on with the wallet.
        whenever(walletService.canManageHere()).thenReturn(false)
        signer.failures += unavailable()
        assertIs<WalletException.RetryLater>(sut.loadApps().exceptionOrNull())
    }

    @Test
    fun `a server without an answer before the list is no takeover that was cut off`() = test {
        whenever(walletService.canManageHere()).thenReturn(true)
        signer.failures += WalletException.SignerRestoreRequired()
        whenever(walletService.repairSigner(wallet)).doSuspendableAnswer { throw unavailable() }
        assertIs<WalletException.RetryLater>(sut.loadApps().exceptionOrNull())

        whenever(walletService.startSigner()).doSuspendableAnswer { throw unavailable() }
        assertIs<WalletException.RetryLater>(sut.loadApps().exceptionOrNull())
    }

    @Test
    fun `the list is offered while the identity's key is here, though the wallet was never set up`() = test {
        whenever(walletService.canOpen()).thenReturn(false)
        whenever(walletService.hasSignerKey()).thenReturn(true)
        assertTrue(sut.canListApps())
        whenever(walletService.hasSignerKey()).thenReturn(false)
        assertFalse(sut.canListApps())
    }

    @Test
    fun `apps left out as bitkit manages the pubky again lose their access right after, and only then`() = test {
        whenever(walletService.canManageHere()).thenReturn(true)
        assertTrue(sut.canManageHere())
        var failure: WalletException? = WalletException.RuntimeUnavailable()
        whenever(walletService.manageHere()).doSuspendableAnswer { failure?.let { throw it } ?: Unit }
        assertIs<WalletException.RuntimeUnavailable>(sut.manageHere().exceptionOrNull())
        advanceUntilIdle()
        assertEquals(0, signer.resumes)

        failure = null
        assertTrue(sut.manageHere().isSuccess)
        advanceUntilIdle()
        assertEquals(1, signer.resumes)
        verifyBlocking(walletService, times(2)) { manageHere() }
    }

    @Test
    fun `a disconnect removes the app and then ends its grants`() = test {
        signer.listed = listOf(app(SHOP.appId))

        assertTrue(sut.disconnect(SHOP.appId).getOrThrow())

        assertEquals(listOf("revoke 07", "end $RECORD_PATH"), signer.disconnects)
        assertEquals(finished(SHOP.appId), stored.value.disconnectedApps)
    }

    @Test
    fun `neither the list nor an approval waits while the homeserver ends the grants of a disconnected app`() = test {
        signer.listed = listOf(app("08", AppStandingView.Removed))
        val calls = listOf<suspend () -> Unit>({ sut.disconnect("08") }, { sut.resumeOnce() })
        for (call in calls) {
            stored.value = PubkyStoreData()
            signer.disconnects.clear()
            val gate = CompletableDeferred<Unit>()
            signer.endGrantsGate = gate
            val disconnecting = launch { call() }
            runCurrent()
            assertEquals(listOf("revoke 08", "end /pub/paykit/v0/apps/08"), signer.disconnects)

            val list = async { sut.loadApps() }
            val approval = async { approve() }
            runCurrent()
            val states = listOf(list.isCompleted, approval.isCompleted, disconnecting.isActive)
            gate.complete(Unit)
            disconnecting.join()

            assertEquals(listOf(true, true, true), states)
            assertEquals(finished("08"), stored.value.disconnectedApps)
        }
    }

    @Test
    fun `an approval or a disconnect that outlasts its wallet keeps nothing of the app`() = test {
        signer.onReview = { wallet.close() }
        approve()

        val open = PaykitSigningWallet(mock(), SELLER, 0) {}
        doReturn(open).whenever(walletService).signingWallet()
        signer.onEndGrants = { open.close() }
        assertFalse(sut.disconnect(SHOP.appId).getOrThrow())

        assertEquals(listOf("revoke 07", "end $RECORD_PATH"), signer.disconnects)
        assertEquals(PubkyStoreData(), stored.value)
    }

    @Test
    fun `a disconnect that kept nothing leaves the app connected and its grants alone`() = test {
        for (error in listOf(WalletException.RuntimeUnavailable(), WalletException.NotSigner())) {
            signer.listed = listOf(app(SHOP.appId))
            signer.revokeFailure = error

            assertIsSameKind(error, sut.disconnect(SHOP.appId).exceptionOrNull())
        }

        assertEquals(listOf("revoke 07", "revoke 07"), signer.disconnects)
        assertTrue(stored.value.disconnectedApps.isEmpty())
    }

    @Test
    fun `an app another device disconnected is not this device's to finish`() = test {
        signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
        for (error in listOf(WalletException.NotSigner(), WalletException.SignerRestoreRequired())) {
            signer.revokeFailure = error

            assertIsSameKind(error, sut.disconnect(SHOP.appId).exceptionOrNull())
        }

        // Once more after the signer's records were restored.
        assertEquals(List(3) { "revoke 07" }, signer.disconnects)
    }

    @Test
    fun `a disconnect whose signer can't be restored again is not finished by what another device did`() = test {
        signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
        signer.revokeFailure = WalletException.SignerRestoreRequired()
        whenever(walletService.repairSigner(wallet)).doSuspendableAnswer { throw PaykitSignerRestoreUsed() }

        assertIsSameKind(PaykitSignerRestoreUsed(), sut.disconnect(SHOP.appId).exceptionOrNull())

        assertEquals(listOf("revoke 07"), signer.disconnects)
        assertTrue(stored.value.disconnectedApps.isEmpty())
    }

    @Test
    fun `a call that finds the signer's records damaged is made again once they are restored`() = test {
        val damaged = WalletException.SignerRestoreRequired()
        signer.listed = listOf(app(SHOP.appId))
        signer.failures += damaged
        assertEquals(listOf(SHOP.appId), sut.loadApps().getOrThrow().map { it.appId })
        verifyBlocking(walletService, times(1)) { repairSigner(wallet) }

        signer.reviewFailures += damaged
        signer.approveFailures += damaged
        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())
        verifyBlocking(walletService, times(3)) { repairSigner(wallet) }
        assertEquals(2, signer.approved.size)
    }

    @Test
    fun `an approval that found the signer's records damaged is made on a new review once they are restored`() = test {
        signer.approveFailures += WalletException.SignerRestoreRequired()

        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())

        verifyBlocking(walletService) { repairSigner(wallet) }
        assertEquals(listOf(LINK, LINK), signer.reviewed)
        assertEquals(2, signer.approved.distinctBy { System.identityHashCode(it) }.size)
        signer.approved.forEach { verify(it).close() }
    }

    @Test
    fun `an approval isn't made again under a label that the restored records name for another app`() = test {
        val refused = WalletException.Permanent(mock<WalletFailure> { on { code() } doReturn "label_taken" })
        signer.approveFailures += WalletException.SignerRestoreRequired()
        whenever(walletService.repairSigner(wallet)).doSuspendableAnswer { signer.reviewFailures += refused }

        assertSame(refused, approve().exceptionOrNull())

        assertEquals(1, signer.approved.size)
    }

    @Test
    fun `the review after the records are restored refuses a link that asks for the user's files too`() = test {
        signer.approveFailures += WalletException.SignerRestoreRequired()
        whenever(walletService.repairSigner(wallet)).doSuspendableAnswer {
            signer.grantPaths = listOf(GrantPathView("/pub/pubky.app/profile.json", PathAccessKind.READ_WRITE, null))
        }

        assertEquals(PubkyAuthRequestError.InvalidBitkitClaimCapabilities, approve().exceptionOrNull())

        assertEquals(1, signer.approved.size)
        signer.reviews.forEach { verify(it).close() }
    }

    @Test
    fun `a signer that is busy when it is to be restored is waited for`() = test {
        signer.failures += WalletException.SignerRestoreRequired()
        val answers = ArrayDeque(listOf<WalletException?>(inUse(), null))
        whenever(walletService.repairSigner(wallet)).doSuspendableAnswer { answers.removeFirst()?.let { throw it } }

        assertTrue(sut.loadApps().isSuccess)

        assertTrue(answers.isEmpty())
    }

    @Test
    fun `a signer that can't be restored fails the call, which isn't made again`() = test {
        val errors = listOf(PaykitSignerRestoreUsed(), WalletException.NotSigner(), WalletException.UpdateRequired())
        for (error in errors) {
            signer.failures += WalletException.SignerRestoreRequired()
            doSuspendableAnswer { throw error }.whenever(walletService).repairSigner(wallet)

            assertIsSameKind(error, sut.loadApps().exceptionOrNull())
        }
        assertTrue(signer.failures.isEmpty())
    }

    @Test
    fun `a call that an unfinished start of the account holds up is made again once that is finished`() = test {
        signer.listed = listOf(app(SHOP.appId))
        signer.failures += startUnfinished()
        assertEquals(listOf(SHOP.appId), sut.loadApps().getOrThrow().map { it.appId })
        verifyBlocking(walletService, times(1)) { finishAccountStart(wallet) }

        signer.reviewFailures += startUnfinished()
        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())
        verifyBlocking(walletService, times(2)) { finishAccountStart(wallet) }

        signer.failures += startUnfinished()
        resume(AppApprovalOutcome.COMPLETED)
        assertEquals(2, signer.resumes)
        verifyBlocking(walletService, times(3)) { finishAccountStart(wallet) }
        verifyBlocking(walletService, never()) { repairSigner(any()) }
    }

    @Test
    fun `an approval that met an unfinished start is asked for again, and never made on the same yes`() = test {
        signer.approveFailures += startUnfinished()

        assertIs<PaykitApprovalAskedAgain>(approve().exceptionOrNull())

        verifyBlocking(walletService) { finishAccountStart(wallet) }
        assertEquals(1, signer.approved.size)
        assertEquals(listOf(LINK), signer.reviewed)

        assertEquals(AppApprovalOutcome.COMPLETED, approve().getOrThrow())
    }

    @Test
    fun `a start that can't be finished fails the call, which isn't made again`() = test {
        val offline = WalletException.RuntimeUnavailable()
        doSuspendableAnswer { throw offline }.whenever(walletService).finishAccountStart(wallet)
        signer.failures += startUnfinished()
        signer.approveFailures += startUnfinished()

        assertIsSameKind(offline, sut.loadApps().exceptionOrNull())
        assertIsSameKind(offline, approve().exceptionOrNull())
        assertEquals(1, signer.approved.size)
        verifyBlocking(walletService, times(2)) { finishAccountStart(wallet) }

        // Once finished without this call, it is made again only once.
        doSuspendableAnswer { }.whenever(walletService).finishAccountStart(wallet)
        val again = startUnfinished()
        signer.failures += listOf(startUnfinished(), again)
        assertSame(again, sut.loadApps().exceptionOrNull())
    }

    @Test
    fun `the signer id a resume names is kept`() = test {
        resume()

        verifyBlocking(walletService) { keepSignerId(wallet, SIGNER_ID) }
    }

    @Test
    fun `the signer id of a resume that can't tell whether this phone still signs isn't kept`() = test {
        // The backup may hold the ID of another phone's signer already, which a restore needs.
        for (error in listOf(WalletException.NotSigner(), WalletException.RuntimeUnavailable())) {
            resume(periodicWorkError = error)
        }

        assertEquals(2, signer.resumes)
        verifyBlocking(walletService, never()) { keepSignerId(any(), any()) }
    }

    @Test
    fun `periodic work that finds the signer's records damaged restores them and resumes again`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        approve()
        val damaged = WalletException.SignerRestoreRequired()
        signer.resumedFirst += resumedApprovals(AppApprovalOutcome.COMPLETED, periodicWorkError = damaged)

        // What the first resume ended isn't named again.
        resume()

        assertEquals(2, signer.resumes)
        verifyBlocking(walletService, times(1)) { repairSigner(wallet) }
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED), sut.outcomes)
        assertFalse(sut.isResumeDue())
    }

    @Test
    fun `what a resume answered counts also when the signer's records can't be restored`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        approve()
        whenever(walletService.repairSigner(wallet)).doSuspendableAnswer { throw PaykitSignerRestoreUsed() }

        resume(AppApprovalOutcome.COMPLETED, periodicWorkError = WalletException.SignerRestoreRequired())

        verifyBlocking(walletService) { repairSigner(wallet) }
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.COMPLETED), sut.outcomes)
        assertTrue(sut.isResumeDue())
    }

    @Test
    fun `a disconnect Paykit kept but could not publish ends the grants and goes on later`() = test {
        resume(AppApprovalOutcome.COMPLETED)
        assertFalse(sut.isResumeDue())
        signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
        signer.revokeFailure = WalletException.RuntimeUnavailable()

        assertFalse(sut.disconnect(SHOP.appId).getOrThrow())

        assertEquals(listOf("revoke 07", "end $RECORD_PATH"), signer.disconnects)
        assertTrue(stored.value.disconnectedApps.isEmpty())
        assertTrue(sut.isResumeDue())

        signer.revokeFailure = null
        resume(AppApprovalOutcome.COMPLETED)
        assertEquals(finished(SHOP.appId), stored.value.disconnectedApps)
        assertFalse(sut.isResumeDue())
    }

    @Test
    fun `a disconnect that is still being published is not finished`() = test {
        signer.standing = AppStandingView.Revoking(atDispatch = true)

        assertFalse(sut.disconnect(SHOP.appId).getOrThrow())

        assertEquals(listOf("revoke 07", "end $RECORD_PATH"), signer.disconnects)
        assertTrue(stored.value.disconnectedApps.isEmpty())
    }

    @Test
    fun `grants that did not end are ended by a later resume, and once`() = test {
        signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
        signer.grantsFailure = PubkyException.WriteFailed("offline")
        assertFalse(sut.disconnect(SHOP.appId).getOrThrow())
        assertTrue(stored.value.disconnectedApps.isEmpty())

        signer.grantsFailure = null
        repeat(2) { resume(AppApprovalOutcome.COMPLETED) }

        assertEquals(finished(SHOP.appId), stored.value.disconnectedApps)
        assertEquals(2, signer.disconnects.count { it.startsWith("end") })
    }

    @Test
    fun `a resume ends the access of disconnected apps only`() = test {
        signer.listed = listOf(
            app("02"),
            app("03", expiresAtMs = 1uL),
            app("04", AppStandingView.Unknown),
            app("05", AppStandingView.Revoking(atDispatch = false)),
            app("06", AppStandingView.Removed),
        )

        sut.resumeOnce()

        assertEquals(listOf("revoke 05", "revoke 06"), signer.disconnects.filter { it.startsWith("revoke") })
        assertEquals(finished("05", "06"), stored.value.disconnectedApps)
    }

    @Test
    fun `nothing goes on by itself with the pubky's own key while bitkit waits for ring's approval`() = test {
        resume(AppApprovalOutcome.COMPLETED)
        assertFalse(sut.isResumeDue())
        whenever(walletService.mayBeSessionRefused()).thenReturn(true)
        signer.listed = listOf(app("05", AppStandingView.Revoking(atDispatch = false)))

        resume(AppApprovalOutcome.PENDING)

        assertEquals(1, signer.resumes)
        assertTrue(signer.disconnects.isEmpty())
        assertTrue(sut.isResumeDue())

        whenever(walletService.mayBeSessionRefused()).thenReturn(false)
        resume(AppApprovalOutcome.COMPLETED)
        assertEquals(2, signer.resumes)
        assertEquals(finished("05"), stored.value.disconnectedApps)
    }

    @Test
    fun `a resume ends no access once bitkit waits for ring's approval, also when it began before`() = test {
        whenever(walletService.mayBeSessionRefused()).thenReturn(false, true)
        signer.listed = listOf(app("05", AppStandingView.Revoking(atDispatch = false)))

        resume(AppApprovalOutcome.COMPLETED)

        assertEquals(1, signer.resumes)
        assertTrue(signer.disconnects.isEmpty())
        assertTrue(sut.isResumeDue())
    }

    @Test
    fun `bitkit's own app that was removed before leaves the list once its grants ended`() = test {
        whenever(walletService.removedAppId(SELLER)).thenReturn("06")
        signer.listed = listOf(app("05", AppStandingView.Removed), app("06", AppStandingView.Removed))
        // Paykit removes no app whose records the wallet's own store has.
        signer.revokeFailure = WalletException.ApprovalRefused()
        signer.grantsFailure = PubkyException.WriteFailed("offline")

        sut.resumeOnce()

        assertTrue(stored.value.disconnectedApps.isEmpty())
        assertTrue(sut.isResumeDue())

        signer.grantsFailure = null
        repeat(2) { sut.resumeOnce() }

        // The same answer about another app doesn't say that nothing is left of it.
        assertEquals(finished("06"), stored.value.disconnectedApps)
        assertEquals(listOf("05"), sut.loadApps().getOrThrow().map { it.appId })
        assertEquals(2, signer.disconnects.count { it == "end /pub/paykit/v0/apps/06" })
    }

    @Test
    fun `bitkit's own app stays on the list while its removal is still being published or failed otherwise`() = test {
        whenever(walletService.removedAppId(SELLER)).thenReturn("06")
        val unfinished = listOf(
            AppStandingView.Revoking(atDispatch = true) to WalletException.ApprovalRefused(),
            AppStandingView.Removed to WalletException.RuntimeUnavailable(),
        )
        for ((standing, error) in unfinished) {
            signer.listed = listOf(app("06", standing))
            signer.revokeFailure = error

            sut.resumeOnce()

            assertTrue(stored.value.disconnectedApps.isEmpty(), "$standing")
            assertEquals(listOf("06"), sut.loadApps().getOrThrow().map { it.appId }, "$standing")
        }
    }

    @Test
    fun `a disconnect and a resume that finishes the same one run one after the other, and only one ends it`() = test {
        signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
        for (isResumeFirst in listOf(true, false)) {
            stored.value = PubkyStoreData()
            signer.disconnects.clear()
            val gate = CompletableDeferred<Unit>()
            signer.endGrantsGate = gate
            val disconnect = suspend { assertTrue(sut.disconnect(SHOP.appId).getOrThrow()) }
            val calls = listOf(disconnect, sut::resumeOnce).let { if (isResumeFirst) it.reversed() else it }
            val running = calls.map { launch { it() } }
            runCurrent()
            val started = signer.disconnects.toList()
            gate.complete(Unit)
            running.joinAll()

            assertEquals(listOf("revoke 07", "end $RECORD_PATH"), started)
            // The user's own one always asks Paykit, whatever a resume did before.
            assertEquals(if (isResumeFirst) 2 else 1, signer.disconnects.count { it.startsWith("revoke") })
            assertEquals(finished(SHOP.appId), stored.value.disconnectedApps)
        }
    }

    @Test
    fun `a failed resume of the approvals doesn't hold up a disconnect`() = test {
        signer.listed = listOf(app(SHOP.appId, AppStandingView.Removed))
        signer.failures += WalletException.RuntimeUnavailable()

        sut.resumeOnce()

        assertEquals(finished(SHOP.appId), stored.value.disconnectedApps)
        assertTrue(sut.isResumeDue())
    }

    // As the sheet does: it tells how the approval ended itself.
    private suspend fun approveOnSheet(link: String = LINK) = sut.following(SHOP.appId) {
        approve(link).onSuccess { if (it != AppApprovalOutcome.PENDING) sut.markTold(SHOP.appId) }
    }

    private suspend fun followOnSheet() = sut.following(SHOP.appId) {
        sut.awaitOutcome(SHOP.appId).also { sut.markTold(SHOP.appId) }
    }

    private suspend fun approve(link: String = LINK) =
        sut.approve(link, SHOP, CLIENT_ID, walletService.signingWallet())

    // Fails to save the approval of [link], after which Paykit names [named]. Null when it doesn't count as kept.
    private suspend fun approveUnsaved(link: String, vararg named: AppApprovalOutcome): AppApprovalOutcome? {
        signer.approveFailures += WalletException.Storage(StorageException.Full())
        signer.resumed = resumedApprovals(*named)
        return approve(link).onFailure { assertIs<WalletException.Storage>(it) }.getOrNull()
    }

    private fun names(name: String) = mapOf("pubky$SELLER" to mapOf(SHOP.appId to name))

    private fun finished(vararg appIds: String) = mapOf("pubky$SELLER" to appIds.toSet())

    // An error without a message comes back from another coroutine as a copy.
    private fun assertIsSameKind(expected: Throwable, actual: Throwable?) =
        assertEquals(expected::class, assertNotNull(actual)::class)

    private fun app(
        appId: String,
        standing: AppStandingView = AppStandingView.Listed,
        scopes: List<AppScope>? = SHOP_SCOPES,
        expiresAtMs: ULong? = null,
    ) = AppSummaryView(appId.fromHex(), standing, scopes, expiresAtMs, "/pub/paykit/v0/apps/$appId")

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

        approve()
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
    fun `an earlier pending approval goes on every minute until it ends, though a newer one has ended`() = test {
        backgroundScope.launch { sut.followPendingApprovals() }
        val ends = listOf(AppApprovalOutcome.COMPLETED, AppApprovalOutcome.DROPPED, AppApprovalOutcome.UNCONFIRMED)
        for (newer in ends) {
            signInAgain()
            signer.outcome = AppApprovalOutcome.PENDING
            approveOnSheet(LINK)
            signer.outcome = newer
            approveOnSheet(NEWER_LINK)
            // An unconfirmed one is named again for an hour.
            val named = listOfNotNull(newer.takeIf { it == AppApprovalOutcome.UNCONFIRMED }).toTypedArray()
            val resumesBefore = signer.resumes

            sut.untoldOutcomes.test {
                signer.resumed = resumedApprovals(AppApprovalOutcome.PENDING, *named)
                advanceTimeBy(121.seconds)
                assertEquals(resumesBefore + 2, signer.resumes, "$newer")

                signer.resumed = resumedApprovals(AppApprovalOutcome.COMPLETED, *named)
                advanceTimeBy(10.minutes)
                assertEquals(resumesBefore + 3, signer.resumes, "$newer")
                expectNoEvents()
            }
            assertEquals(mapOf(SHOP.appId to newer), sut.outcomes)
        }
    }

    @Test
    fun `a pending approval Paykit no longer names is not confirmed, told once and not gone on with`() = test {
        signer.outcome = AppApprovalOutcome.PENDING
        backgroundScope.launch { sut.followPendingApprovals() }
        approve()

        signer.resumed = ResumedAppApprovals(SIGNER_ID, emptyList(), null)
        sut.untoldOutcomes.test {
            advanceTimeBy(10.minutes)
            assertEquals(AppApprovalOutcome.UNCONFIRMED, awaitItem())
            assertEquals(1, signer.resumes)

            sut.resumeOnce()
            expectNoEvents()
        }
        assertEquals(mapOf(SHOP.appId to AppApprovalOutcome.UNCONFIRMED), sut.outcomes)
        verifyBlocking(accountRepo, never()) { finishSetup(any()) }
    }

    // As Paykit names the approvals of a shop, the earliest first.
    private suspend fun resume(vararg outcomes: AppApprovalOutcome, periodicWorkError: WalletException? = null) {
        signer.resumed = resumedApprovals(*outcomes, periodicWorkError = periodicWorkError)
        sut.resumeOnce()
    }

    private fun resumedApprovals(vararg outcomes: AppApprovalOutcome, periodicWorkError: WalletException? = null) =
        ResumedAppApprovals(SIGNER_ID, outcomes.map { ResumedAppApproval(SHOP.appId.fromHex(), it) }, periodicWorkError)

    private fun inUse() = WalletException.Storage(StorageException.InUse())

    private fun unavailable() = WalletException.RetryLater(
        mock<WalletFailure> { on { code() } doReturn "dispatch_unavailable" },
    )

    private fun startUnfinished() = WalletException.Recovery(
        mock<WalletFailure> { on { code() } doReturn "account_start_unfinished" },
    )

    private class FakeSigner : PaykitSigner {
        val reviewed = mutableListOf<String>()
        val reviews = mutableListOf<ReviewedApp>()
        var grantPaths = emptyList<GrantPathView>()
        val approved = mutableListOf<ReviewedApp>()
        val reviewFailures = ArrayDeque<WalletException>()
        val approveFailures = ArrayDeque<WalletException>()
        val failures = ArrayDeque<WalletException>()
        var outcome = AppApprovalOutcome.COMPLETED
        var resumed = ResumedAppApprovals(SIGNER_ID, emptyList(), null)
        val resumedFirst = ArrayDeque<ResumedAppApprovals>()
        var approveGate: CompletableDeferred<Unit>? = null
        var resumeGate: CompletableDeferred<Unit>? = null
        var resumes = 0
        var listed = emptyList<AppSummaryView>()
        var listGate: CompletableDeferred<Unit>? = null
        var standing: AppStandingView = AppStandingView.Removed
        var revokeFailure: WalletException? = null
        var grantsFailure: Exception? = null
        var endGrantsGate: CompletableDeferred<Unit>? = null
        val disconnects = mutableListOf<String>()
        var onResume = {}

        /** Set while another call of the signer runs, for which Paykit does nothing of a second one. */
        var busy: CompletableDeferred<Unit>? = null

        /** Whether another app signs by now, which only a resume finds out. */
        var isTakenOver = false
        private var knowsTakeover = false

        /** Has this device sign again. */
        fun takeOver() {
            isTakenOver = false
            knowsTakeover = false
        }

        override suspend fun apps(): List<AppSummaryView> {
            listGate?.await()
            if (knowsTakeover) throw WalletException.NotSigner()
            failures.removeFirstOrNull()?.let { throw it }
            return listed
        }

        override suspend fun revokeApp(appId: ByteArray): RevokedApp {
            disconnects += "revoke ${appId.toHex()}"
            revokeFailure?.let { throw it }
            return RevokedApp(standing, "/pub/paykit/v0/apps/${appId.toHex()}")
        }

        override suspend fun endGrants(path: String) {
            disconnects += "end $path"
            endGrantsGate?.await()
            onEndGrants()
            grantsFailure?.let { throw it }
        }
        var onEndGrants = {}
        var onReview = {}

        override suspend fun reviewApp(link: String): ReviewedApp {
            reviewed += link
            onReview()
            reviewFailures.removeFirstOrNull()?.let { throw it }
            return mock<ReviewedApp> {
                on { summary() } doReturn
                    AppReviewView(SHOP.appId.fromHex(), CLIENT_ID, SHOP_SCOPES, emptyList(), "", grantPaths, "", false)
            }.also { reviews += it }
        }

        override suspend fun approveApp(app: ReviewedApp): AppApprovalOutcome {
            approved += app
            approveGate?.await()
            approveFailures.removeFirstOrNull()?.let { throw it }
            failures.removeFirstOrNull()?.let { throw it }
            return outcome
        }

        override suspend fun resumeAppApprovals(): ResumedAppApprovals {
            if (busy?.isCompleted == false) throw WalletException.Storage(StorageException.InUse())
            resumes++
            resumeGate?.await()
            onResume()
            failures.removeFirstOrNull()?.let { throw it }
            if (knowsTakeover) throw WalletException.NotSigner()
            if (isTakenOver) {
                knowsTakeover = true
                return resumed.copy(periodicWorkError = WalletException.NotSigner())
            }
            return resumedFirst.removeFirstOrNull() ?: resumed
        }
    }
}
