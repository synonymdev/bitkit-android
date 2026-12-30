package to.bitkit.repositories

import com.synonym.paykit.NativeWallet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.services.paykit.PaykitRingShopApproval
import to.bitkit.services.paykit.PaykitRingSignIn
import to.bitkit.services.paykit.PaykitRingSignInResult
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.RingApproval
import to.bitkit.services.paykit.RingApprovalUnanswered
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.screens.profile.PubkyChoiceViewModel
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalCoroutinesApi::class)
class RingSignInRepoTest : BaseUnitTest() {
    companion object {
        private const val PUBKY = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val OTHER_PUBKY = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        private const val LINK = "pubkyauth://signin_grant?secret=s"
    }

    private val adopted = PubkySignIn("pubky$PUBKY", generation = 1)
    private val identityExists = MutableStateFlow<Boolean?>(false)
    private val signIn = MutableStateFlow<PubkySignIn?>(null)
    private val openToken = MutableStateFlow(0L)
    private val isRefused = MutableStateFlow(false)
    private val ringReturns = MutableSharedFlow<Unit>()
    private val approval = CompletableDeferred<PaykitRingSignInResult>()
    private var ending: PaykitRingSignInResult? = null
    private val ringSignIn = mock<PaykitRingSignIn<NativeWallet>>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val ringShop = mock<PaykitRingShopApproval>()
    private val paykitWalletService = mock<PaykitWalletService> {
        on { ringSignIn } doReturn ringSignIn
        on { ringShop } doReturn ringShop
    }
    private val sharedPubkyClient = mock<SharedPubkyClient>()
    private val isUndecided = MutableStateFlow(false)
    private val settingsStore = mock<SettingsStore>()
    private val sut =
        RingSignInRepo(pubkyRepo, paykitWalletService, sharedPubkyClient, settingsStore, testDispatcher)

    @Before
    fun setUp() = test {
        whenever(settingsStore.isRingSignInUndecided).thenReturn(isUndecided)
        whenever(settingsStore.setRingSignInUndecided(any())).thenAnswer {
            isUndecided.value = it.getArgument(0)
            Unit
        }
        whenever(pubkyRepo.identityExists).thenReturn(identityExists)
        whenever(pubkyRepo.signIn).thenReturn(signIn)
        whenever(paykitWalletService.openToken).thenReturn(openToken)
        whenever(paykitWalletService.isRefused).thenReturn(isRefused)
        whenever(pubkyRepo.ringReturns).thenReturn(ringReturns)
        whenever(pubkyRepo.currentSignIn()).thenReturn(adopted)
        whenever(pubkyRepo.hasIdentity()).thenReturn(false)
        whenever(pubkyRepo.isSeedPubky(PUBKY)).thenReturn(false)
        whenever(pubkyRepo.adoptRingIdentity(eq(PUBKY), any())).thenReturn(Result.success(true))
        whenever(pubkyRepo.abandonRingIdentity(adopted)).thenReturn(Result.success(true))
        whenever(pubkyRepo.ringSignInLink(PUBKY)).thenReturn(Result.success(LINK))
        whenever(sharedPubkyClient.openRing(LINK)).thenReturn(Result.success(Unit))
        whenever(ringSignIn.await()).doSuspendableAnswer { ending ?: approval.await() }
        whenever(ringSignIn.isApprovedFor(PUBKY)).thenAnswer {
            (ending ?: if (approval.isCompleted) approval.getCompleted() else null) is PaykitRingSignInResult.Approved
        }
        whenever(paykitWalletService.checkApproval(PUBKY)).thenAnswer {
            RingApproval.STANDING.takeIf { ringSignIn.isApprovedFor(PUBKY) }
        }
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.mayGetRingKey()).thenReturn(false)
        whenever(paykitWalletService.mayBeSessionRefused()).thenReturn(false)
        // One of Ring's, unless a test signs in with one made in Bitkit.
        whenever(paykitWalletService.signedInPubky()).thenAnswer { paykitWalletService.ringPubky() }
        whenever(paykitWalletService.needsRingApproval()).thenAnswer {
            paykitWalletService.ringPubky()?.let(paykitWalletService::needsApproval) == true
        }
    }

    private suspend fun signInWithOwnPubky(isManagedByRing: Boolean = true) {
        doReturn(PUBKY).whenever(paykitWalletService).signedInPubky()
        doReturn(isManagedByRing).whenever(paykitWalletService).needsRingApproval()
        whenever(pubkyRepo.ringSignInLink(PUBKY, isOwn = true)).thenReturn(Result.success(LINK))
        whenever(paykitWalletService.start()).thenReturn(isManagedByRing)
    }

    @Test
    fun `a retry asks ring once it ended the session, also with the wallet open, and opens it anew`() = test {
        signInWithOwnPubky(isManagedByRing = false)
        whenever(paykitWalletService.isSessionRefused()).thenReturn(true)
        whenever(paykitWalletService.ringManagedPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())

        val result = async { sut.retryPaykitWallet() }
        runCurrent()
        verify(sharedPubkyClient).openRing(LINK)
        verify(paykitWalletService, never()).closeForApproval(any())
        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, result.await().getOrThrow())
        inOrder(paykitWalletService) {
            verify(paykitWalletService).closeForApproval(PUBKY)
            verify(paykitWalletService).startIfInUse()
        }
    }

    @Test
    fun `an approval that comes after the user left the list opens the open wallet anew`() = test {
        signInWithOwnPubky(isManagedByRing = false)
        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())

        identityExists.value = true

        sut.resume()
        runCurrent()
        verify(paykitWalletService, never()).closeForApproval(any())
        approval.complete(PaykitRingSignInResult.Approved("session"))
        runCurrent()

        inOrder(paykitWalletService) {
            verify(paykitWalletService).closeForApproval(PUBKY)
            verify(paykitWalletService).startIfInUse()
        }
    }

    @Test
    fun `bitkit manages an identity ring doesn't, without opening ring`() = test {
        whenever(paykitWalletService.start()).thenReturn(false)

        assertEquals(true, sut.signIn(PUBKY).getOrThrow())

        verify(sharedPubkyClient, never()).openRing(any())
        verify(pubkyRepo, never()).abandonRingIdentity(any())
        inOrder(pubkyRepo, paykitWalletService) {
            verify(paykitWalletService).start()
            verify(pubkyRepo).completeRingAdoption()
        }
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `an identity that needs ring's approval signs in only with that, never with the shared key first`() = test {
        whenever(paykitWalletService.needsApproval(PUBKY)).thenReturn(true)

        val result = async { sut.signIn(PUBKY) }
        runCurrent()
        verify(sharedPubkyClient).openRing(LINK)
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
        verify(paykitWalletService, never()).start()

        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, result.await().getOrThrow())
        verify(pubkyRepo, times(1)).adoptRingIdentity(eq(PUBKY), any())
        verify(paykitWalletService).startIfInUse()
    }

    @Test
    fun `a retry signs an identity ring removed bitkit from in again once ring approved`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.needsApproval(PUBKY)).thenReturn(true)
        whenever(pubkyRepo.currentSignIn()).thenReturn(null)

        val result = async { sut.retryPaykitWallet() }
        runCurrent()
        verify(sharedPubkyClient).openRing(LINK)
        verify(pubkyRepo, never()).restoreSessionIfNeeded()

        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertTrue(result.await().isSuccess)
        inOrder(pubkyRepo, paykitWalletService) {
            verify(pubkyRepo).restoreSessionIfNeeded()
            verify(paykitWalletService).startIfInUse()
        }
    }

    @Test
    fun `a wallet that can't open now or in time keeps the identity signed in`() = test {
        whenever(paykitWalletService.start()).doSuspendableAnswer { awaitCancellation() }
        assertEquals(true, sut.signIn(PUBKY).getOrThrow())
        verify(paykitWalletService, times(1)).start()

        // Stubbed without a call, which would wait as the one above.
        doReturn(false).whenever(paykitWalletService).start()
        assertEquals(true, sut.signIn(PUBKY).getOrThrow())

        verify(sharedPubkyClient, never()).openRing(any())
        verify(pubkyRepo, never()).abandonRingIdentity(any())
    }

    @Test
    fun `an identity ring manages is signed in only once ring approved bitkit`() = test {
        val undecided = mutableListOf<Boolean>()
        whenever(pubkyRepo.adoptRingIdentity(eq(PUBKY), any())).doSuspendableAnswer {
            undecided += isUndecided.value
            Result.success(true)
        }
        whenever(paykitWalletService.start()).thenAnswer {
            undecided += isUndecided.value
            true
        }
        whenever(pubkyRepo.abandonRingIdentity(adopted)).doSuspendableAnswer {
            undecided += isUndecided.value
            Result.success(true)
        }

        val result = async { sut.signIn(PUBKY) }
        runCurrent()

        inOrder(pubkyRepo, sharedPubkyClient) {
            verify(pubkyRepo).adoptRingIdentity(eq(PUBKY), any())
            verify(pubkyRepo).abandonRingIdentity(adopted)
            verify(sharedPubkyClient).openRing(LINK)
        }
        assertEquals(listOf(true, true, true), undecided)
        assertFalse(isUndecided.value)
        verify(pubkyRepo, times(1)).adoptRingIdentity(any(), any())
        // The adoption Ring took back leaves the identity's Paykit v0.1 endpoints to its other devices.
        verify(pubkyRepo, never()).completeRingAdoption()
        assertTrue(sut.isWaitingForRing.value)

        // As when it couldn't be saved that the first one is decided.
        isUndecided.value = true
        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, result.await().getOrThrow())
        verify(pubkyRepo, times(2)).adoptRingIdentity(eq(PUBKY), any())
        verify(pubkyRepo).completeRingAdoption()
        verify(paykitWalletService).startIfInUse()
        assertFalse(sut.isWaitingForRing.value)
        // Ring approved the second one, so it is decided from its start.
        assertEquals(listOf(true, true, true, false), undecided)
    }

    @Test
    fun `an approved pubky leaves the sign-in of another that is still there to be decided`() = test {
        whenever(ringSignIn.isOpenFor(PUBKY)).thenReturn(true)
        ending = PaykitRingSignInResult.Approved("session")
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        whenever(pubkyRepo.adoptRingIdentity(eq(PUBKY), any())).thenReturn(Result.failure(IllegalStateException()))
        isUndecided.value = true

        assertTrue(sut.signIn(PUBKY).isFailure)

        assertTrue(isUndecided.value)
    }

    @Test
    fun `an approval whose sign-in ended before it was used adopts nothing`() = test {
        whenever(ringSignIn.isOpenFor(PUBKY)).thenReturn(true)
        ending = PaykitRingSignInResult.Approved("session")
        // A wipe or a sign-out ended it.
        whenever(ringSignIn.isApprovedFor(PUBKY)).thenReturn(false)

        assertNull(sut.signIn(PUBKY).getOrThrow())

        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
        verify(paykitWalletService, never()).startIfInUse()
    }

    @Test
    fun `an approval taken back in ring, or that nobody can vouch for now, signs nobody in`() = test {
        whenever(ringSignIn.isOpenFor(PUBKY)).thenReturn(true)
        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        ending = PaykitRingSignInResult.Approved("session")
        val cases = listOf(RingApproval.ENDED to RingSignInError(), RingApproval.UNKNOWN to RingApprovalUnanswered)
        for ((answer, error) in cases) {
            whenever(paykitWalletService.checkApproval(PUBKY)).thenReturn(answer)

            assertEquals(error::class, sut.signIn(PUBKY).exceptionOrNull()?.let { it::class })
            // As after a restart.
            sut.resume()
            runCurrent()
        }

        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
        verify(paykitWalletService, never()).startIfInUse()
        // It goes on waiting, unless the check ended it.
        verify(ringSignIn, never()).cancel()
    }

    @Test
    fun `a sign-in the app was closed during is decided after the restart, without opening ring`() = test {
        for (isManagedByRing in listOf(true, false)) {
            clearInvocations(pubkyRepo)
            whenever(paykitWalletService.start()).thenReturn(isManagedByRing)
            restartUndecided()
            assertTrue(isUndecided.value, "Its session isn't back yet")
            signIn.value = adopted
            runCurrent()

            assertFalse(isUndecided.value)
            verify(pubkyRepo, times(if (isManagedByRing) 1 else 0)).abandonRingIdentity(adopted)
            verify(pubkyRepo, times(if (isManagedByRing) 0 else 1)).completeRingAdoption()
        }
        verify(sharedPubkyClient, never()).openRing(any())

        // The app was closed before anybody was signed in.
        clearInvocations(paykitWalletService)
        whenever(pubkyRepo.currentSignIn()).thenReturn(null)
        restartUndecided(isSignedIn = false)
        assertFalse(isUndecided.value)
        verify(paykitWalletService, never()).start()
    }

    @Test
    fun `a sign-in the app was closed during stays undecided until the wallet told`() = test {
        val inUse = CompletableDeferred<Unit>()
        whenever(paykitWalletService.awaitInUse()).doSuspendableAnswer { inUse.await() }
        whenever(paykitWalletService.mayGetRingKey()).thenReturn(true)
        whenever(paykitWalletService.start()).thenReturn(false)
        restartUndecided()
        signIn.value = adopted
        runCurrent()
        verify(paykitWalletService, never()).start()

        inUse.complete(Unit)
        runCurrent()
        verify(paykitWalletService).start()
        assertTrue(isUndecided.value, "The wallet didn't open, so nobody told")
        verify(pubkyRepo, never()).completeRingAdoption()

        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        openToken.value = 1
        runCurrent()
        assertFalse(isUndecided.value)
        verify(pubkyRepo).completeRingAdoption()
        verify(pubkyRepo, never()).abandonRingIdentity(any())

        // One refused for another reason told as well.
        whenever(paykitWalletService.nativeWallet).thenReturn(null)
        isRefused.value = true
        restartUndecided()
        signIn.value = adopted
        runCurrent()
        assertFalse(isUndecided.value)
    }

    @Test
    fun `a removal by ring found only after the wallet was refused signs out, also once the keychain works again`() =
        test {
            isRefused.value = true
            whenever(paykitWalletService.start()).thenReturn(false)
            var reads = 0
            whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenAnswer {
                if (++reads == 1) throw KeychainError.FailedToLoad(Keychain.Key.PAYKIT_ENROLLMENT.name)
                true
            }
            restartUndecided()
            signIn.value = adopted
            runCurrent()
            assertTrue(isUndecided.value, "Nothing told yet")
            verify(pubkyRepo, never()).abandonRingIdentity(any())

            advanceTimeBy(1.minutes)

            assertFalse(isUndecided.value)
            verify(pubkyRepo).abandonRingIdentity(adopted)
            verify(pubkyRepo, never()).completeRingAdoption()
        }

    @Test
    fun `a damaged record of the app leaves a sign-in the app was closed during undecided until the next launch`() =
        test {
            isRefused.value = true
            whenever(paykitWalletService.start()).thenReturn(false)
            whenever(paykitWalletService.isRemovedByRing(anyOrNull()))
                .thenAnswer { throw SerializationException("damaged") }
            restartUndecided()
            signIn.value = adopted
            advanceTimeBy(10.minutes)

            assertTrue(isUndecided.value)
            verify(paykitWalletService).start()
            verify(pubkyRepo, never()).completeRingAdoption()
        }

    @Test
    fun `a retry of the wallet leaves a sign-in the app was closed during to be decided`() = test {
        restartUndecided()
        assertTrue(sut.retryPaykitWallet().isSuccess)
        runCurrent()

        whenever(paykitWalletService.start()).thenReturn(true)
        signIn.value = adopted
        runCurrent()

        assertFalse(isUndecided.value)
        verify(pubkyRepo).abandonRingIdentity(adopted)
    }

    @Test
    fun `choosing a pubky while another is still being restored leaves that one's sign-in to be decided`() = test {
        whenever(pubkyRepo.hasIdentity()).thenReturn(true)
        isUndecided.value = true
        for (isOwn in listOf(true, false)) {
            whenever(pubkyRepo.isSeedPubky(PUBKY)).thenReturn(isOwn)

            assertTrue(sut.signIn(PUBKY).isFailure)

            assertTrue(isUndecided.value, "The wallet's own: $isOwn")
        }
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
    }

    /** As when Android ended the app while [RingSignInRepo.signIn] asked who manages the identity. */
    private fun TestScope.restartUndecided(isSignedIn: Boolean = true) {
        isUndecided.value = true
        identityExists.value = isSignedIn
        signIn.value = null
        sut.resume()
        runCurrent()
    }

    @Test
    fun `an adoption that ended while the wallet asked who manages it opens no ring`() = test {
        whenever(paykitWalletService.start()).thenReturn(true)
        // A sign-out, a wipe or another identity came first.
        whenever(pubkyRepo.abandonRingIdentity(adopted)).thenReturn(Result.success(false))
        ending = PaykitRingSignInResult.Approved("session")

        assertNull(sut.signIn(PUBKY).getOrThrow())

        verify(sharedPubkyClient, never()).openRing(any())
        verify(pubkyRepo, times(1)).adoptRingIdentity(any(), any())
        verify(paykitWalletService, never()).startIfInUse()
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
        verify(paykitWalletService, never()).startIfInUse()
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
    fun `opening ring again asks with the open request only, and ends none`() = test {
        whenever(ringSignIn.openLink(PUBKY)).thenReturn(LINK)
        whenever(sharedPubkyClient.openRing(LINK)).thenReturn(Result.failure(AppError("not installed")))
        assertEquals("not installed", sut.reopenRing(PUBKY).exceptionOrNull()?.message)
        verify(sharedPubkyClient).openRing(LINK)

        // It ended before the tap.
        whenever(ringSignIn.openLink(PUBKY)).thenReturn(null)
        assertTrue(sut.reopenRing(PUBKY).isSuccess)

        verify(sharedPubkyClient, times(1)).openRing(any())
        verify(pubkyRepo, never()).ringSignInLink(any(), any())
        verify(ringSignIn, never()).cancel()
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
    fun `ring doesn't open once the user left while its link was made`() = test {
        val link = CompletableDeferred<String>()
        whenever(paykitWalletService.start()).thenReturn(true)
        whenever(pubkyRepo.ringSignInLink(PUBKY)).doSuspendableAnswer {
            withContext(NonCancellable) { Result.success(link.await()) }
        }
        val left = async { sut.signIn(PUBKY) }
        runCurrent()

        left.cancel()
        link.complete(LINK)
        left.join()

        verify(pubkyRepo).ringSignInLink(PUBKY)
        verify(sharedPubkyClient, never()).openRing(any())
        verify(ringSignIn, never()).await()
    }

    @Test
    fun `a failed adoption opens neither the wallet nor ring`() = test {
        whenever(pubkyRepo.adoptRingIdentity(eq(PUBKY), any())).thenReturn(Result.failure(AppError("no key")))

        assertEquals("no key", sut.signIn(PUBKY).exceptionOrNull()?.message)

        verify(paykitWalletService, never()).start()
        verify(sharedPubkyClient, never()).openRing(any())
    }

    @Test
    fun `an invalid pubky leaves the open sign-in alone`() = test {
        assertTrue(sut.signIn("invalid").isFailure)

        verify(ringSignIn, never()).cancel()
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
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
        verify(paykitWalletService).startIfInUse()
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
        verify(paykitWalletService).startIfInUse()
        verify(sharedPubkyClient, times(1)).openRing(LINK)
    }

    @Test
    fun `a sign-in the user left goes on when the app comes back without ring returning`() = test {
        whenever(paykitWalletService.start()).thenReturn(true)
        val left = async { sut.signIn(PUBKY) }
        runCurrent()
        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        sut.onForeground()
        runCurrent()
        verify(ringSignIn, times(1)).await()

        left.cancelAndJoin()
        repeat(2) { sut.onForeground() }
        runCurrent()
        verify(ringSignIn, times(2)).await()
        approval.complete(PaykitRingSignInResult.Approved("session"))
        runCurrent()

        verify(pubkyRepo, times(2)).adoptRingIdentity(eq(PUBKY), any())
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
        assertEquals(false, sut.retryPaykitWallet().getOrThrow(), "The wallet couldn't open")
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        assertEquals(true, sut.retryPaykitWallet().getOrThrow())
        verify(sharedPubkyClient, never()).openRing(any())

        whenever(paykitWalletService.nativeWallet).thenReturn(null)
        whenever(paykitWalletService.start()).thenReturn(true)
        val result = async { sut.retryPaykitWallet() }
        runCurrent()
        verify(sharedPubkyClient).openRing(LINK)
        assertTrue(sut.isWaitingForRing.value)
        verify(paykitWalletService, never()).startIfInUse()

        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, result.await().getOrThrow())
        verify(paykitWalletService).startIfInUse()
        // The user can end this approval as well, also in the same run.
        verify(pubkyRepo).askAgainForRevocation()
        verify(pubkyRepo, never()).abandonRingIdentity(any())
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `only a ring identity waits for ring's approval, also after ring couldn't be opened`() = test {
        assertFalse(sut.needsApproval())
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        assertFalse(sut.needsApproval())
        whenever(paykitWalletService.needsApproval(PUBKY)).thenReturn(true)
        assertTrue(sut.needsApproval())

        whenever(sharedPubkyClient.openRing(LINK)).thenReturn(Result.failure(AppError("not installed")))
        assertTrue(sut.retryPaykitWallet().isFailure)

        assertTrue(sut.needsApproval())
        verify(ringSignIn).cancel()
        // Without a connection, Ring's key or a session it says no, though only Ring can open the wallet.
        verify(paykitWalletService, never()).start()
        verify(paykitWalletService, never()).startIfInUse()
        verify(pubkyRepo, never()).abandonRingIdentity(any())
    }

    @Test
    fun `a pubky made in bitkit that ring manages asks ring until it approved, and stays signed in`() = test {
        signInWithOwnPubky()
        assertTrue(sut.needsApproval())

        ending = PaykitRingSignInResult.Cancelled
        assertEquals(true, sut.retryPaykitWallet().getOrThrow())
        ending = PaykitRingSignInResult.Refused
        assertIs<RingSignInError>(sut.retryPaykitWallet().exceptionOrNull())
        verify(paykitWalletService, never()).startIfInUse()
        assertTrue(sut.needsApproval())

        ending = PaykitRingSignInResult.Approved("session")
        assertEquals(true, sut.retryPaykitWallet().getOrThrow())

        verify(pubkyRepo, times(3)).ringSignInLink(PUBKY, isOwn = true)
        verify(sharedPubkyClient, times(3)).openRing(LINK)
        verify(paykitWalletService).startIfInUse()
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
        verify(pubkyRepo, never()).abandonRingIdentity(any())
        verify(pubkyRepo, never()).completeRingAdoption()
    }

    @Test
    fun `a pubky made in bitkit that nobody else is known to sign for opens no ring`() = test {
        signInWithOwnPubky(isManagedByRing = false)

        assertFalse(sut.needsApproval())
        assertEquals(false, sut.retryPaykitWallet().getOrThrow())

        verify(sharedPubkyClient, never()).openRing(any())
    }

    @Test
    fun `a retry asks ring once the start failed and only ring's approval brings a session`() = test {
        signInWithOwnPubky(isManagedByRing = false)
        ending = PaykitRingSignInResult.Approved("session")
        whenever(ringSignIn.isApprovedFor(PUBKY)).thenReturn(false)
        whenever(pubkyRepo.needsRingForSession()).thenReturn(true)
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        assertEquals(true, sut.retryPaykitWallet().getOrThrow())
        verify(pubkyRepo, never()).needsRingForSession()
        verify(sharedPubkyClient, never()).openRing(any())

        whenever(paykitWalletService.nativeWallet).thenReturn(null)
        assertEquals(true, sut.retryPaykitWallet().getOrThrow())

        inOrder(paykitWalletService, pubkyRepo, sharedPubkyClient) {
            // As on the user's tap, whatever was asked before.
            verify(pubkyRepo).askAgainForRevocation()
            verify(pubkyRepo).needsRingForSession()
            verify(sharedPubkyClient).openRing(LINK)
            verify(paykitWalletService).startIfInUse()
        }
    }

    @Test
    fun `a retry of a pubky made in bitkit goes on after a restart`() = test {
        identityExists.value = true
        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        signInWithOwnPubky()

        sut.resume()
        runCurrent()
        verify(ringSignIn, never()).cancel()

        approval.complete(PaykitRingSignInResult.Approved("session"))
        runCurrent()

        verify(paykitWalletService).startIfInUse()
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
    }

    @Test
    fun `a retry of a pubky made in bitkit that is signed out by then signs nobody in after a restart`() = test {
        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        whenever(ringSignIn.isOwn()).thenReturn(true)
        approval.complete(PaykitRingSignInResult.Approved("session"))

        sut.resume()
        runCurrent()

        verify(ringSignIn).cancel()
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
        verify(paykitWalletService, never()).startIfInUse()
    }

    @Test
    fun `a retry opens the wallet with an approval that is here already, without opening ring again`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(ringSignIn.isOpenFor(PUBKY)).thenReturn(true)
        whenever(pubkyRepo.ringSignInLink(PUBKY)).thenReturn(Result.success(null))
        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, sut.retryPaykitWallet().getOrThrow())

        verify(sharedPubkyClient, never()).openRing(any())
        verify(paykitWalletService, never()).start()
        verify(paykitWalletService).startIfInUse()
    }

    @Test
    fun `a profile is connected again through ring only while a removal stands`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenReturn(false)
        assertEquals(false, sut.reconnectRemoved().getOrThrow())
        verify(sharedPubkyClient, never()).openRing(any())
        verify(paykitWalletService, never()).start()

        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenReturn(true)
        whenever(paykitWalletService.needsApproval(PUBKY)).thenReturn(true)
        ending = PaykitRingSignInResult.Refused
        assertIs<RingSignInError>(sut.reconnectRemoved().exceptionOrNull())
        ending = PaykitRingSignInResult.Approved("session")
        assertEquals(true, sut.reconnectRemoved().getOrThrow())
        verify(sharedPubkyClient, times(2)).openRing(LINK)
        verify(paykitWalletService).startIfInUse()
    }

    @Test
    fun `a retry ring didn't approve opens no wallet, and is an error only when ring refused`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.start()).thenReturn(true)

        ending = PaykitRingSignInResult.Cancelled
        assertEquals(true, sut.retryPaykitWallet().getOrThrow())

        ending = PaykitRingSignInResult.Refused
        assertIs<RingSignInError>(sut.retryPaykitWallet().exceptionOrNull())

        verify(paykitWalletService, never()).startIfInUse()
    }

    @Test
    fun `a retry opens no ring for an identity that is gone once the wallet answers`() = test {
        ending = PaykitRingSignInResult.Approved("session")
        for (later in listOf(null, "another")) {
            var ringPubky: String? = PUBKY
            whenever(paykitWalletService.ringPubky()).thenAnswer { ringPubky }
            whenever(paykitWalletService.start()).doSuspendableAnswer {
                ringPubky = later
                true
            }

            assertTrue(sut.retryPaykitWallet().isSuccess)
        }

        verify(sharedPubkyClient, never()).openRing(any())
        verify(paykitWalletService, never()).startIfInUse()
    }

    @Test
    fun `a step that needs the wallet asks ring for bitkit's approval and waits until the wallet is open`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.start()).thenReturn(true)
        val opening = Job()
        whenever(paykitWalletService.launchStart()).thenReturn(opening)
        val result = async { sut.openPaykitWallet() }
        runCurrent()
        verify(sharedPubkyClient).openRing(LINK)

        approval.complete(PaykitRingSignInResult.Approved("session"))
        runCurrent()
        assertFalse(result.isCompleted)
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        opening.complete()

        assertEquals(true, result.await().getOrThrow())
        assertEquals(true, sut.openPaykitWallet().getOrThrow())
        verify(sharedPubkyClient, times(1)).openRing(any())
    }

    @Test
    fun `a step that needs the wallet doesn't wait for a retry nobody answers, and goes on with its request`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.start()).thenReturn(true)
        whenever(paykitWalletService.launchStart()).thenReturn(Job().apply { complete() })
        val retry = async { sut.retryPaykitWallet() }
        runCurrent()
        verify(sharedPubkyClient, times(1)).openRing(LINK)
        assertFalse(retry.isCompleted)

        val step = async { sut.openPaykitWallet() }
        runCurrent()

        assertTrue(retry.isCompleted)
        assertEquals(true, retry.await().getOrThrow(), "Nothing went wrong with it")
        verify(sharedPubkyClient, times(2)).openRing(LINK)
        verify(ringSignIn, never()).cancel()
        assertTrue(sut.isWaitingForRing.value)
        assertFalse(step.isCompleted)

        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, step.await().getOrThrow())
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `a step that needs the wallet opens it once the user is back from ring`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.start()).thenReturn(true)
        val isInUse = Job()
        whenever(paykitWalletService.awaitInUse()).doSuspendableAnswer { isInUse.join() }
        whenever(paykitWalletService.launchStart()).thenReturn(Job().apply { complete() })
        approval.complete(PaykitRingSignInResult.Approved("session"))

        val result = async { sut.openPaykitWallet() }
        runCurrent()
        verify(paykitWalletService, never()).launchStart()

        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        isInUse.complete()
        assertEquals(true, result.await().getOrThrow())
        verify(paykitWalletService).launchStart()
    }

    @Test
    fun `a step that needs the wallet learns of a cancel, a refusal and a wallet that stays closed`() = test {
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)
        whenever(paykitWalletService.start()).thenReturn(true)

        ending = PaykitRingSignInResult.Cancelled
        assertEquals(false, sut.openPaykitWallet().getOrThrow())
        ending = PaykitRingSignInResult.Refused
        assertIs<RingSignInError>(sut.openPaykitWallet().exceptionOrNull())

        whenever(paykitWalletService.start()).thenReturn(false)
        assertIs<PaykitWalletClosedError>(sut.openPaykitWallet().exceptionOrNull())
        verify(paykitWalletService, never()).launchStart()
    }

    @Test
    fun `a step that needs the wallet doesn't take one that opened while nothing says whether ring ended it`() = test {
        signInWithOwnPubky(isManagedByRing = false)
        whenever(paykitWalletService.start()).thenAnswer {
            whenever(paykitWalletService.nativeWallet).thenReturn(mock())
            false
        }
        whenever(paykitWalletService.mayBeSessionRefused()).thenReturn(true)

        assertIs<PaykitWalletClosedError>(sut.openPaykitWallet().exceptionOrNull())
    }

    @Test
    fun `a step that needs the wallet doesn't take the open one while nothing says whether ring ended it`() = test {
        signInWithOwnPubky(isManagedByRing = false)
        whenever(paykitWalletService.nativeWallet).thenReturn(mock())
        assertEquals(true, sut.openPaykitWallet().getOrThrow())

        whenever(paykitWalletService.mayBeSessionRefused()).thenReturn(true)

        assertIs<PaykitWalletClosedError>(sut.openPaykitWallet().exceptionOrNull())
        verify(sharedPubkyClient, never()).openRing(any())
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

        verify(paykitWalletService).startIfInUse()
        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
    }

    @Test
    fun `after a restart a shop that waits for the sign-in learns how ring answered`() = test {
        identityExists.value = true
        whenever(ringSignIn.identity()).thenReturn(PUBKY)
        whenever(paykitWalletService.ringPubky()).thenReturn(PUBKY)

        sut.resume()
        runCurrent()
        verifyNoInteractions(ringShop)
        approval.complete(PaykitRingSignInResult.Refused)
        runCurrent()

        verify(ringShop).onSignIn(PUBKY, PaykitRingSignInResult.Refused)
        verify(paykitWalletService, never()).startIfInUse()

        val approved = PaykitRingSignInResult.Approved("session")
        ending = approved
        whenever(ringSignIn.isApprovedFor(PUBKY)).thenReturn(false)
        ringReturns.emit(Unit)
        runCurrent()

        verify(ringShop).onSignIn(PUBKY, approved)
        verify(paykitWalletService).startIfInUse()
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

    @Test
    fun `the wallet's own pubky signs in at once, and ring is asked after as for any own one`() = test {
        whenever(pubkyRepo.isSeedPubky(PUBKY)).thenReturn(true)
        // Ring signs for it, and Bitkit has no app.
        signInWithOwnPubky()
        whenever(paykitWalletService.needsApproval(PUBKY)).thenReturn(true)
        // Left by an earlier sign-in, which has nothing to say about this one.
        isUndecided.value = true

        val result = sut.signIn(PUBKY)
        runCurrent()

        assertEquals(true, result.getOrThrow())
        assertFalse(isUndecided.value)
        inOrder(settingsStore, pubkyRepo) {
            verify(settingsStore).setRingSignInUndecided(false)
            verify(pubkyRepo).adoptRingIdentity(eq(PUBKY), any())
        }
        verify(pubkyRepo).completeRingAdoption()
        verify(pubkyRepo, never()).abandonRingIdentity(any())
        verify(pubkyRepo).ringSignInLink(PUBKY, isOwn = true)
        verify(sharedPubkyClient).openRing(LINK)
    }

    @Test
    fun `a cancel or refusal in ring leaves the own pubky signed in`() = test {
        whenever(pubkyRepo.isSeedPubky(PUBKY)).thenReturn(true)
        signInWithOwnPubky()
        for (answer in listOf(PaykitRingSignInResult.Cancelled, PaykitRingSignInResult.Refused)) {
            ending = answer

            assertEquals(true, sut.signIn(PUBKY).getOrThrow())
            runCurrent()
        }
        verify(pubkyRepo, never()).abandonRingIdentity(any())
        verify(sharedPubkyClient, times(2)).openRing(LINK)
    }

    @Test
    fun `a try again opens ring once more when the user came back from the sign-in without an answer`() = test {
        whenever(pubkyRepo.isSeedPubky(PUBKY)).thenReturn(true)
        signInWithOwnPubky()
        assertEquals(true, sut.signIn(PUBKY).getOrThrow())
        runCurrent()
        verify(sharedPubkyClient, times(1)).openRing(LINK)
        whenever(ringSignIn.isOpenFor(PUBKY)).thenReturn(true)
        clearInvocations(ringSignIn)

        val retry = async { sut.retryPaykitWallet() }
        runCurrent()

        verify(sharedPubkyClient, times(2)).openRing(LINK)
        verify(ringSignIn, never()).cancel()
        assertTrue(sut.isWaitingForRing.value)
        assertFalse(retry.isCompleted)

        approval.complete(PaykitRingSignInResult.Approved("session"))

        assertEquals(true, retry.await().getOrThrow())
        runCurrent()
        verify(paykitWalletService, times(1)).startIfInUse()
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `a sign-in after a sign-out doesn't wait for ring's answer after the one before`() = test {
        val signedIn = stubOwnSignIns()
        repeat(2) {
            // The sign-out couldn't end the request, as when the keychain fails, so its answer is still waited for.
            signedIn.value = null
            val result = async { sut.signIn(PUBKY) }
            runCurrent()

            assertTrue(result.isCompleted)
            assertEquals(true, result.await().getOrThrow())
            verify(sharedPubkyClient, times(it + 1)).openRing(LINK)
        }
    }

    @Test
    fun `a try again that waited for the sign-in asks ring in its place`() = test {
        stubOwnSignIns()
        val isAdopted = holdAdoption()
        val signIn = async { sut.signIn(PUBKY) }
        runCurrent()
        val retry = async { sut.retryPaykitWallet() }
        runCurrent()
        assertFalse(signIn.isCompleted)

        isAdopted.complete()
        runCurrent()

        assertEquals(true, signIn.await().getOrThrow())
        verify(sharedPubkyClient, times(1)).openRing(LINK)
        assertFalse(retry.isCompleted)

        approval.complete(PaykitRingSignInResult.Cancelled)
        runCurrent()

        assertEquals(true, retry.await().getOrThrow())
        verify(sharedPubkyClient, times(1)).openRing(LINK)
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `a try again opens ring once more after two sign-ins of which one waited for the other`() = test {
        val signedIn = stubOwnSignIns()
        val isAdopted = holdAdoption()
        val signIns = List(2) { async { sut.signIn(PUBKY) } }
        runCurrent()
        // The user signs out before the second one has its turn.
        signedIn.value = null
        isAdopted.complete()
        runCurrent()
        signIns.forEach { assertEquals(true, it.await().getOrThrow()) }
        verify(sharedPubkyClient, times(1)).openRing(LINK)

        val retry = async { sut.retryPaykitWallet() }
        runCurrent()

        verify(sharedPubkyClient, times(2)).openRing(LINK)
        assertFalse(retry.isCompleted)
        retry.cancel()
    }

    @Test
    fun `a try again that comes just before the lock is free asks ring in place of the sign-in's question`() = test {
        stubOwnSignIns()
        val isAdopted = holdAdoption()
        val mayLock = holdLock(of = 2)
        val signIn = async { sut.signIn(PUBKY) }
        val retry = async { sut.retryPaykitWallet() }
        runCurrent()

        isAdopted.complete()
        runCurrent()
        assertEquals(true, signIn.await().getOrThrow())
        verify(sharedPubkyClient, never()).openRing(any())

        mayLock.complete()
        runCurrent()
        verify(sharedPubkyClient, times(1)).openRing(LINK)

        approval.complete(PaykitRingSignInResult.Cancelled)
        runCurrent()
        assertEquals(true, retry.await().getOrThrow())
        verify(sharedPubkyClient, times(1)).openRing(LINK)
    }

    @Test
    fun `ring isn't asked again when a try again came and went before the sign-in's own question`() = test {
        stubOwnSignIns()
        val mayOpen = Job()
        whenever(paykitWalletService.canOpen()).doSuspendableAnswer {
            mayOpen.join()
            true
        }
        assertEquals(true, sut.signIn(PUBKY).getOrThrow())
        val retry = async { sut.retryPaykitWallet() }
        runCurrent()
        verify(sharedPubkyClient, times(1)).openRing(LINK)
        approval.complete(PaykitRingSignInResult.Cancelled)
        assertEquals(true, retry.await().getOrThrow())

        mayOpen.complete()
        runCurrent()

        verify(sharedPubkyClient, times(1)).openRing(LINK)
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `a second sign-in that comes just before the lock is free doesn't wait for ring's answer either`() = test {
        val signedIn = stubOwnSignIns()
        val isAdopted = holdAdoption()
        val mayLock = holdLock(of = 2)
        val signIns = List(2) { async { sut.signIn(PUBKY) } }
        runCurrent()

        isAdopted.complete()
        runCurrent()
        signedIn.value = null
        mayLock.complete()
        runCurrent()

        assertTrue(signIns.all { it.isCompleted })
        signIns.forEach { assertEquals(true, it.await().getOrThrow()) }
        verify(sharedPubkyClient, times(1)).openRing(LINK)
    }

    @Test
    fun `ring isn't asked after a sign-in for another pubky that signed in meanwhile`() = test {
        val signedIn = stubOwnSignIns()
        val mayOpen = Job()
        whenever(paykitWalletService.canOpen()).doSuspendableAnswer {
            mayOpen.join()
            true
        }
        assertEquals(true, sut.signIn(PUBKY).getOrThrow())
        runCurrent()

        signedIn.value = OTHER_PUBKY
        mayOpen.complete()
        runCurrent()

        verify(pubkyRepo, never()).ringSignInLink(any(), any())
        verify(sharedPubkyClient, never()).openRing(any())
        assertFalse(sut.isWaitingForRing.value)
    }

    @Test
    fun `ring opens after the own pubky's sign-in only when the user stayed on the screen for it`() = test {
        val signedIn = stubOwnSignIns()
        whenever(pubkyRepo.signIn).thenReturn(MutableStateFlow(null))
        whenever(pubkyRepo.ringIdentities()).thenReturn(Result.success(persistentListOf()))
        whenever(pubkyRepo.prepareImport()).thenReturn(Result.success(Unit))
        whenever(pubkyRepo.pendingImportContacts).thenReturn(MutableStateFlow(emptyList()))
        for (isLeft in listOf(true, false)) {
            signedIn.value = null
            val isAdopted = holdAdoption()
            val choice = PubkyChoiceViewModel(mock(), pubkyRepo, sut)
            val screen = launch { choice.effects.collect {} }
            choice.onIdentityClick(PUBKY)
            runCurrent()

            if (isLeft) screen.cancel()
            isAdopted.complete()
            runCurrent()

            assertEquals(PUBKY, signedIn.value)
            verify(sharedPubkyClient, times(if (isLeft) 0 else 1)).openRing(LINK)
            // It opens all the same where Ring needn't be asked.
            if (isLeft) verify(paykitWalletService).startIfInUse()
            screen.cancel()
        }
    }

    // Signs in with the wallet's own pubky, which Ring manages. As in [PubkyRepo], it takes no other one signed in.
    private suspend fun stubOwnSignIns(): MutableStateFlow<String?> {
        val signedIn = MutableStateFlow<String?>(null)
        whenever(pubkyRepo.isSeedPubky(PUBKY)).thenReturn(true)
        signInWithOwnPubky()
        doSuspendableAnswer { signedIn.value }.whenever(paykitWalletService).signedInPubky()
        whenever(pubkyRepo.ringSignInLink(OTHER_PUBKY, isOwn = true)).thenReturn(Result.success(LINK))
        whenever(pubkyRepo.adoptRingIdentity(eq(PUBKY), any())).doSuspendableAnswer {
            runCatching {
                check(signedIn.value == null) { "Sign out first" }
                signedIn.value = PUBKY
                true
            }
        }
        return signedIn
    }

    // The caller that takes the sign-in lock as number [of] is held just before that until the returned job completes.
    private fun holdLock(of: Int): CompletableJob = Job().also { job ->
        val field = RingSignInRepo::class.java.getDeclaredField("signInMutex").apply { isAccessible = true }
        val mutex = field.get(sut) as Mutex
        var locks = 0
        val held = object : Mutex by mutex {
            override suspend fun lock(owner: Any?) {
                if (++locks == of) job.join()
                mutex.lock(owner)
            }
        }
        field.set(sut, held)
    }

    // The next sign-ins stay in their last step until the returned job completes.
    private suspend fun holdAdoption(): CompletableJob = Job().also { job ->
        whenever(pubkyRepo.completeRingAdoption()).doSuspendableAnswer {
            job.join()
            Result.success(Unit)
        }
    }

    @Test
    fun `ring isn't asked after the own pubky's sign-in while no wallet may open`() = test {
        whenever(pubkyRepo.isSeedPubky(PUBKY)).thenReturn(true)
        signInWithOwnPubky()
        for (canOpen in listOf({ false }, { error("Locked") })) {
            whenever(paykitWalletService.canOpen()).thenAnswer { canOpen() }

            assertEquals(true, sut.signIn(PUBKY).getOrThrow())
            runCurrent()

            assertFalse(sut.isWaitingForRing.value)
            doReturn(true).whenever(paykitWalletService).canOpen()
        }
        verify(pubkyRepo, never()).ringSignInLink(any(), any())
        verify(sharedPubkyClient, never()).openRing(any())
    }

    @Test
    fun `a sign-in fails while nothing says whether the pubky is the wallet's own`() = test {
        whenever(pubkyRepo.isSeedPubky(PUBKY)).thenAnswer { error("Locked") }

        assertTrue(sut.signIn(PUBKY).isFailure)

        verify(pubkyRepo, never()).adoptRingIdentity(any(), any())
        verify(sharedPubkyClient, never()).openRing(any())
    }
}
