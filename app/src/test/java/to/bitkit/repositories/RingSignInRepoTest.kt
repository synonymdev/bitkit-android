package to.bitkit.repositories

import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.models.NodeLifecycleState
import to.bitkit.services.paykit.PaykitRingSignIn
import to.bitkit.services.paykit.PaykitRingSignInResult
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RingSignInRepoTest : BaseUnitTest() {
    companion object {
        private const val PUBKY = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val LINK = "pubkyauth://signin_grant?secret=s"
    }

    private val adopted = PubkySignIn("pubky$PUBKY", generation = 1)
    private val identityExists = MutableStateFlow<Boolean?>(false)
    private val ringReturns = MutableSharedFlow<Unit>()
    private val approval = CompletableDeferred<PaykitRingSignInResult>()
    private var ending: PaykitRingSignInResult? = null
    private val ringSignIn = mock<PaykitRingSignIn<NativeWallet>>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
    private val lightningRepo = mock<LightningRepo> { on { lightningState } doReturn nodeState }
    private val paykitWalletService = mock<PaykitWalletService> { on { ringSignIn } doReturn ringSignIn }
    private val sharedPubkyClient = mock<SharedPubkyClient>()
    private val sut = RingSignInRepo(pubkyRepo, lightningRepo, paykitWalletService, sharedPubkyClient, testDispatcher)

    @Before
    fun setUp() = test {
        whenever(pubkyRepo.identityExists).thenReturn(identityExists)
        whenever(pubkyRepo.ringReturns).thenReturn(ringReturns)
        whenever(pubkyRepo.currentSignIn()).thenReturn(adopted)
        whenever(pubkyRepo.adoptRingIdentity(eq(PUBKY), any())).thenReturn(Result.success(true))
        whenever(pubkyRepo.abandonRingIdentity(adopted)).thenReturn(Result.success(Unit))
        whenever(pubkyRepo.ringSignInLink(PUBKY)).thenReturn(Result.success(LINK))
        whenever(sharedPubkyClient.openRing(LINK)).thenReturn(Result.success(Unit))
        whenever(ringSignIn.await()).doSuspendableAnswer { ending ?: approval.await() }
    }

    @Test
    fun `bitkit manages an identity ring doesn't, without opening ring`() = test {
        whenever(paykitWalletService.start()).thenReturn(false)

        assertEquals(true, sut.signIn(PUBKY).getOrThrow())

        verify(sharedPubkyClient, never()).openRing(any())
        verify(pubkyRepo, never()).abandonRingIdentity(any())
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `an identity ring removed bitkit from signs in only with ring's new approval, node or not`() = test {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        whenever(paykitWalletService.isRemovedByRing(PUBKY)).thenReturn(true)

        val result = async { sut.signIn(PUBKY) }
        runCurrent()
        verify(sharedPubkyClient).openRing(LINK)
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
        verify(paykitWalletService, never()).start()

        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, result.await().getOrThrow())
        verify(pubkyRepo, times(1)).adoptRingIdentity(eq(PUBKY), any())
        verify(paykitWalletService).launchStart()
    }

    @Test
    fun `a retry signs an identity ring removed bitkit from in again once ring approved`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.isRemovedByRing(PUBKY)).thenReturn(true)
        whenever(pubkyRepo.currentSignIn()).thenReturn(null)

        val result = async { sut.retryPaykitWallet() }
        runCurrent()
        verify(sharedPubkyClient).openRing(LINK)
        verify(pubkyRepo, never()).restoreSessionIfNeeded()

        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertTrue(result.await().isSuccess)
        inOrder(pubkyRepo, paykitWalletService) {
            verify(pubkyRepo).restoreSessionIfNeeded()
            verify(paykitWalletService).launchStart()
        }
    }

    @Test
    fun `a wallet that can't open now or in time keeps the identity signed in`() = test {
        whenever(paykitWalletService.start()).doSuspendableAnswer { awaitCancellation() }
        assertEquals(true, sut.signIn(PUBKY).getOrThrow())
        verify(paykitWalletService, times(1)).start()

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        assertEquals(true, sut.signIn(PUBKY).getOrThrow())
        verify(paykitWalletService, times(1)).start()

        verify(sharedPubkyClient, never()).openRing(any())
        verify(pubkyRepo, never()).abandonRingIdentity(any())
    }

    @Test
    fun `an identity ring manages is signed in only once ring approved bitkit`() = test {
        whenever(paykitWalletService.start()).thenReturn(true)

        val result = async { sut.signIn(PUBKY) }
        runCurrent()

        inOrder(pubkyRepo, sharedPubkyClient) {
            verify(pubkyRepo).adoptRingIdentity(eq(PUBKY), any())
            verify(pubkyRepo).abandonRingIdentity(adopted)
            verify(sharedPubkyClient).openRing(LINK)
        }
        verify(pubkyRepo, times(1)).adoptRingIdentity(any(), any())
        assertTrue(sut.isWaitingForRing.value)

        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, result.await().getOrThrow())
        verify(pubkyRepo, times(2)).adoptRingIdentity(eq(PUBKY), any())
        verify(paykitWalletService).launchStart()
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `a cancel in ring is no error, and a refusal or a timeout is one without a text`() = test {
        whenever(paykitWalletService.start()).thenReturn(true)

        ending = PaykitRingSignInResult.Cancelled
        val cancelled = sut.signIn(PUBKY)
        assertTrue(cancelled.isSuccess)
        assertNull(cancelled.getOrThrow())

        for (ended in listOf(PaykitRingSignInResult.Refused, PaykitRingSignInResult.TimedOut)) {
            ending = ended

            assertNull(assertIs<RingSignInError>(sut.signIn(PUBKY).exceptionOrNull()).message)
        }
        verify(paykitWalletService, never()).launchStart()
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `a sign-in whose ring can't open ends`() = test {
        whenever(paykitWalletService.start()).thenReturn(true)
        whenever(sharedPubkyClient.openRing(LINK)).thenReturn(Result.failure(AppError("not installed")))

        assertEquals("not installed", sut.signIn(PUBKY).exceptionOrNull()?.message)

        verify(ringSignIn, never()).await()
        // Once for a sign-in another identity left open, and once for this one.
        verify(ringSignIn, times(2)).cancel()
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `leaving keeps the request open, and choosing the identity again goes on with it`() = test {
        whenever(paykitWalletService.start()).thenReturn(true)
        val left = async { sut.signIn(PUBKY) }
        runCurrent()
        left.cancelAndJoin()
        assertFalse(sut.isWaitingForRing.value)
        verify(ringSignIn, times(1)).cancel()

        whenever(ringSignIn.isOpenFor(PUBKY)).thenReturn(true)
        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, sut.signIn(PUBKY).getOrThrow())
        verify(ringSignIn, times(1)).cancel()
        verify(paykitWalletService, times(1)).start()
        verify(pubkyRepo, times(2)).adoptRingIdentity(any(), any())
        verify(sharedPubkyClient, times(2)).openRing(LINK)
    }

    @Test
    fun `an adoption ring has to approve is undone although the screen went away meanwhile`() = test {
        val answer = CompletableDeferred<Boolean>()
        whenever(paykitWalletService.start()).doSuspendableAnswer { answer.await() }
        val left = async { sut.signIn(PUBKY) }
        runCurrent()

        left.cancel()
        answer.complete(true)
        left.join()

        verify(pubkyRepo).abandonRingIdentity(adopted)
        verify(sharedPubkyClient, never()).openRing(any())
    }

    @Test
    fun `a failed adoption opens neither the wallet nor ring`() = test {
        whenever(pubkyRepo.adoptRingIdentity(eq(PUBKY), any())).thenReturn(Result.failure(AppError("no key")))

        assertEquals("no key", sut.signIn(PUBKY).exceptionOrNull()?.message)

        verify(paykitWalletService, never()).start()
        verify(sharedPubkyClient, never()).openRing(any())
    }

    @Test
    fun `a sign-in goes on after a restart without opening ring`() = test {
        whenever(ringSignIn.identity()).thenReturn(PUBKY)

        sut.resume()
        runCurrent()
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())

        approval.complete(PaykitRingSignInResult.Approved("session"))
        runCurrent()

        verify(pubkyRepo).adoptRingIdentity(eq(PUBKY), any())
        verify(paykitWalletService).launchStart()
        verify(sharedPubkyClient, never()).openRing(any())
    }

    @Test
    fun `a sign-in the user left goes on when ring returns, and one still waiting goes on once`() = test {
        whenever(paykitWalletService.start()).thenReturn(true)
        sut.resume()
        val left = async { sut.signIn(PUBKY) }
        runCurrent()
        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        ringReturns.emit(Unit)
        runCurrent()
        verify(ringSignIn, times(1)).await()

        left.cancelAndJoin()
        ringReturns.emit(Unit)
        runCurrent()
        approval.complete(PaykitRingSignInResult.Approved("session"))
        runCurrent()

        verify(pubkyRepo, times(2)).adoptRingIdentity(eq(PUBKY), any())
        verify(paykitWalletService).launchStart()
        verify(sharedPubkyClient, times(1)).openRing(LINK)
    }

    @Test
    fun `a restart leaves an approved identity to its wallet and ends the sign-in another replaced`() = test {
        identityExists.value = true

        sut.resume()
        runCurrent()
        verify(ringSignIn, never()).cancel()

        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        whenever(ringSignIn.isApprovedFor(PUBKY)).thenReturn(true)
        sut.resume()
        runCurrent()
        verify(ringSignIn, never()).cancel()

        whenever(ringSignIn.isApprovedFor(PUBKY)).thenReturn(false)
        sut.resume()
        runCurrent()
        verify(ringSignIn).cancel()
        verify(ringSignIn, never()).await()
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
    }

    @Test
    fun `a retry opens the wallet, or asks ring when it manages the identity, which stays signed in`() = test {
        whenever(paykitWalletService.start()).thenReturn(false)
        assertTrue(sut.retryPaykitWallet().isSuccess)
        verify(paykitWalletService, never()).start()

        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        assertTrue(sut.retryPaykitWallet().isSuccess)
        verify(sharedPubkyClient, never()).openRing(any())

        whenever(paykitWalletService.start()).thenReturn(true)
        val result = async { sut.retryPaykitWallet() }
        runCurrent()
        verify(sharedPubkyClient).openRing(LINK)
        assertTrue(sut.isWaitingForRing.value)
        verify(paykitWalletService, never()).launchStart()

        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertTrue(result.await().isSuccess)
        verify(paykitWalletService).launchStart()
        verify(pubkyRepo, never()).abandonRingIdentity(any())
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `a profile is connected again through ring only while a removal stands`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenReturn(false)
        assertEquals(false, sut.reconnectRemoved().getOrThrow())
        verify(sharedPubkyClient, never()).openRing(any())
        verify(paykitWalletService, never()).start()

        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenReturn(true)
        ending = PaykitRingSignInResult.Refused
        assertIs<RingSignInError>(sut.reconnectRemoved().exceptionOrNull())
        ending = PaykitRingSignInResult.Approved("session")
        assertEquals(true, sut.reconnectRemoved().getOrThrow())
        verify(sharedPubkyClient, times(2)).openRing(LINK)
        verify(paykitWalletService).launchStart()
    }

    @Test
    fun `a retry ring didn't approve opens no wallet, and is an error only when ring refused`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.start()).thenReturn(true)

        ending = PaykitRingSignInResult.Cancelled
        assertTrue(sut.retryPaykitWallet().isSuccess)

        ending = PaykitRingSignInResult.Refused
        assertIs<RingSignInError>(sut.retryPaykitWallet().exceptionOrNull())

        verify(paykitWalletService, never()).launchStart()
    }

    @Test
    fun `a retry goes on after a restart with the identity signed in`() = test {
        identityExists.value = true
        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)

        sut.resume()
        runCurrent()
        verify(ringSignIn, never()).cancel()

        approval.complete(PaykitRingSignInResult.Approved("session"))
        runCurrent()

        verify(paykitWalletService).launchStart()
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
    }

    @Test
    fun `choosing the identity while its sign-in goes on after a restart adopts it once`() = test {
        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        whenever(ringSignIn.isOpenFor(PUBKY)).thenReturn(true)
        sut.resume()
        runCurrent()

        val result = async { sut.signIn(PUBKY) }
        runCurrent()
        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, result.await().getOrThrow())
        verify(pubkyRepo, times(1)).adoptRingIdentity(any(), any())
    }
}
