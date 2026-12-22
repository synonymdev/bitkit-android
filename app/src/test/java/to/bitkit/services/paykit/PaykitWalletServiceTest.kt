package to.bitkit.services.paykit

import com.synonym.paykit.FeedWake
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.InboxEvent
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletReceiveReport
import dagger.Lazy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.PubkyService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletServiceTest : BaseUnitTest() {
    companion object {
        private const val DISPATCH_ORIGIN = "https://dispatch.example"
        private const val SECRET_KEY = "aa"
        private const val IDENTITY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    }

    private val store = mock<PaykitWalletStore>()
    private val keychain = mock<Keychain>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val pubkyService = mock<PubkyService>()
    private val sut = createSut(Dispatchers.IO)

    @Test
    fun `acknowledgement stops before the first event this layer does not handle`() {
        val events = listOf(
            WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Other),
            WalletEvent(byteArrayOf(2), emptyList(), WalletEventData.Inbox(mock<InboxEvent>())),
            WalletEvent(byteArrayOf(3), emptyList(), WalletEventData.Other),
        )

        assertContentEquals(byteArrayOf(1), PaykitWalletService.lastHandledId(events))
        assertNull(PaykitWalletService.lastHandledId(events.drop(1)))
        assertNull(PaykitWalletService.lastHandledId(emptyList()))
    }

    @Test
    fun `an error is described by its kind, never by its message`() {
        assertEquals("unexpected", PaykitWalletService.describe(IllegalStateException("secret aa")))
        assertEquals("homeserver timeout", PaykitWalletService.describe(HomeserverException.Timeout()))
    }

    @Test
    fun `a store with no enrollment of this identity is deleted before the wallet enrolls`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn("pubkyself")
        // Copied from another identity's enrollment: it is dropped, and the store with it.
        val copied = PaykitEnrollmentState(reference = "00", clientKey = "00", authSecret = "00", identity = "other")
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(copied))
        whenever(store.exists).thenReturn(true)

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_ENROLLMENT.name) }
        verify(store).delete()
    }

    @Test
    fun `an installed enrollment whose store is gone is dropped so the identity enrolls anew`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(IDENTITY)
        val installed = PaykitEnrollmentState("00", "00", "00", appId = "00", identity = IDENTITY)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(installed))
        whenever(store.exists).thenReturn(false)

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_ENROLLMENT.name) }
        verify(store, never()).delete()
    }

    @Test
    fun `a wipe while the dispatch session is extended keeps the wallet closed`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            sut.wipe()
            Result.success(Unit)
        }

        sut.start(DISPATCH_ORIGIN)

        verify(store).delete()
        verify(store, never()).exists
        verify(keychain, never()).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a start during a wallet reset signs in to nothing and leaves the wallet closed`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        var isSessionCurrent: Boolean? = null
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            isSessionCurrent = it.getArgument<() -> Boolean>(1)()
            Result.success(Unit)
        }

        sut.tearingDown {
            sut.wipe()
            sut.start(DISPATCH_ORIGIN)
        }

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        verify(keychain, never()).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(sut.nativeWallet)
        assertNull(isSessionCurrent)
    }

    @Test
    fun `a reset that begins while the session is extended stops the sign-in and the open`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        var isSessionCurrent: Boolean? = null
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            sut.tearingDown { isSessionCurrent = it.getArgument<() -> Boolean>(1)() }
            Result.success(Unit)
        }

        sut.start(DISPATCH_ORIGIN)

        assertEquals(false, isSessionCurrent)
        verify(store, never()).exists
        verify(keychain, never()).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a reset cancelled while it waits lets the next start sign in`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))
        val waiting = CompletableDeferred<Unit>()
        val reset = launch {
            sut.tearingDown {
                waiting.complete(Unit)
                awaitCancellation()
            }
        }
        waiting.await()
        reset.cancelAndJoin()

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo) { ensureDispatchSession(eq(SECRET_KEY), any()) }
    }

    @Test
    fun `a wallet a stop overtook while it opened is shut down, even by a cancelled start, and never runs`() = test {
        var isClosed = false
        val wallet = mock<NativeWallet>()
        whenever(wallet.shutdown()).doSuspendableAnswer {
            yield()
            isClosed = true
        }

        launch {
            currentCoroutineContext().cancel()
            sut.runIfCurrent(wallet, isCurrent = false)
        }.join()

        assertTrue(isClosed)
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a wallet whose start was cancelled as it opened is shut down and never runs`() = test {
        val wallet = mock<NativeWallet>()

        launch {
            currentCoroutineContext().cancel()
            sut.runIfCurrent(wallet, isCurrent = true)
        }.join()

        verifyBlocking(wallet) { shutdown() }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a shutdown cancelled while the wallet closes still closes it`() = test {
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val wallet = mock<NativeWallet>()
        whenever(wallet.shutdown()).doSuspendableAnswer {
            closing.complete(Unit)
            release.await()
            closed.complete(Unit)
            Unit
        }
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }
        sut.runIfCurrent(wallet, isCurrent = true)

        val shutdown = launch { sut.shutdown() }
        closing.await()
        shutdown.cancelAndJoin()
        assertFalse(closed.isCompleted)

        release.complete(Unit)
        closed.await()
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a key that cannot be read leaves the wallet closed without failing`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name))
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name) }

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a sign-out stops the wallet and keeps its enrollment and store`() = test {
        val wallet = runningWallet()

        sut.signOut()

        verifyBlocking(wallet) { shutdown() }
        verifyBlocking(keychain, never()) { delete(any()) }
        verify(store, never()).delete()
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a payment still open at a sign-out resumes once the same identity is back`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallets = List(2) { mock<NativeWallet>() }
        wallets.forEach {
            stubReads(it, ArrayDeque(listOf(report())))
            whenever(it.resumePayments()).thenReturn(emptyList())
        }

        service.runWallet(wallets.first())
        advanceTimeBy(1.seconds)
        service.signOut()

        // The payment's record is in the store, which only the kept enrollment opens again.
        verify(store, never()).delete()
        verifyBlocking(keychain, never()) { delete(any()) }
        service.runWallet(wallets.last())
        advanceTimeBy(1.seconds)
        verifyBlocking(wallets.last()) { resumePayments() }
    }

    @Test
    fun `a wipe stops the wallet and deletes its store`() = test {
        val wallet = runningWallet()

        sut.wipe()

        verifyBlocking(wallet) { shutdown() }
        verify(store).delete()
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `an identity signed in after a sign-out or a wipe can restore its signer`() = test {
        for (end in listOf<suspend () -> Unit>({ sut.signOut() }, { sut.wipe() })) {
            sut.allowSignerRestore()
            assertTrue(sut.mayRestoreSigner { true })

            end()

            assertTrue(sut.mayRestoreSigner { true })
        }
    }

    @Test
    fun `a Ring identity neither enrolls nor touches the enrollment of bitkit's own`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(true)
        val state = PaykitEnrollmentState("ref", "key", "auth", appId = "app", identity = IDENTITY)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(state))
        whenever(store.exists).thenReturn(true)
        sut.allowSignerRestore()

        sut.start(DISPATCH_ORIGIN)
        sut.signOut()

        // The session comes before the enrollment, so a start that asks for none approves and restores nothing.
        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        verify(keychain, never()).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        verifyBlocking(keychain, never()) { delete(any()) }
        verify(store, never()).delete()
        assertNull(sut.nativeWallet)

        // Back on Bitkit's own identity, the enrollment it left opens again.
        assertEquals("app", KeychainPaykitEnrollmentStateStore(keychain, Json).loadFor(IDENTITY)?.appId)
    }

    @Test
    fun `an identity adopted from Ring before the update is never signed for`() = test {
        // As Bitkit has saved one since 2.6.0: the Ring source and a session, and no key of its own.
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(true)
        sut.allowSignerRestore()

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        verifyBlocking(pubkyService, never()) { publicKeyFromSecret(any()) }
        verifyBlocking(keychain, never()) { upsertString(eq(Keychain.Key.PAYKIT_ENROLLMENT.name), any()) }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `the signer is restored once for each time the user opens the app`() = test {
        // A process started in the background, as by a push.
        assertFalse(sut.mayRestoreSigner { true })

        sut.allowSignerRestore()
        assertTrue(sut.mayRestoreSigner { true })
        assertFalse(sut.mayRestoreSigner { true })

        sut.allowSignerRestore()
        assertTrue(sut.mayRestoreSigner { true })
    }

    @Test
    fun `a stop during the enrollment ends it before the signer is restored, and keeps the restore`() = test {
        sut.allowSignerRestore()

        assertFalse(sut.mayRestoreSigner { false })

        assertTrue(sut.mayRestoreSigner { true })
    }

    @Test
    fun `shutdown returns only after the feed has stopped`() = test {
        val inReceive = CompletableDeferred<Unit>()
        var feedEnded = false
        val wallet = runningWallet {
            inReceive.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { delay(50) }
                feedEnded = true
            }
        }
        inReceive.await()

        sut.shutdown()

        assertTrue(feedEnded)
        verifyBlocking(wallet) { shutdown() }
    }

    @Test
    fun `a feed whose wallet was closed under it stops reading`() = test {
        // On the test's clock, so a feed that kept retrying would read again within the minute.
        val service = createSut(StandardTestDispatcher(testScheduler))
        var reads = 0
        val wallet = mock<NativeWallet>()
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.receive()).doSuspendableAnswer {
            reads++
            throw WalletException.Closed()
        }

        service.runWallet(wallet)
        advanceTimeBy(1.minutes)

        assertEquals(1, reads)
    }

    @Test
    fun `a feed whose wallet was closed under its resume stops reading`() = test {
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).doSuspendableAnswer { throw WalletException.Closed() }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(1.minutes)

        verifyBlocking(wallet, times(1)) { receive() }
        verifyBlocking(wallet, times(1)) { resumePayments() }
    }

    @Test
    fun `payments resume once, only after a new enrollment's records are listed`() = test {
        val wallet = mock<NativeWallet>()
        val left = ArrayDeque(listOf(report(more = true), report(recordsUnlisted = "retry"), report(), report()))
        stubReads(wallet, left)
        val leftAtResume = mutableListOf<Int>()
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            leftAtResume += left.size
            emptyList()
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        // Listed within seconds: neither the wait for the feed nor the one after a failure comes between.
        advanceTimeBy(5.seconds)

        assertEquals(listOf(1), leftAtResume)
        assertTrue(left.isEmpty())
    }

    @Test
    fun `a payment resume that failed is tried again at the next read`() = test {
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report(), report())))
        var resumes = 0
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            if (++resumes == 1) error("offline")
            emptyList()
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(5.seconds)

        assertEquals(2, resumes)
    }

    @Test
    fun `a feed stopped at an event waits before it reads again`() = test {
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> {
            on { stopped } doReturn true
            on { more } doReturn true
            on { events } doReturn emptyList()
        }
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())

        assertTrue(sut.readFeedOnce(wallet))
        verifyBlocking(wallet, never()) { feedWait(any()) }
    }

    private fun createSut(ioDispatcher: CoroutineDispatcher) = PaykitWalletService(
        store = store,
        pubkyService = pubkyService,
        keychain = keychain,
        json = Json,
        pubkyRepo = Lazy { pubkyRepo },
        ioDispatcher = ioDispatcher,
    )

    private fun report(more: Boolean = false, recordsUnlisted: String? = null) = mock<WalletReceiveReport> {
        on { this.more } doReturn more
        on { this.recordsUnlisted } doReturn recordsUnlisted
        on { events } doReturn emptyList()
    }

    /** The feed takes one of [reports] at each read, then waits. */
    private suspend fun stubReads(wallet: NativeWallet, reports: ArrayDeque<WalletReceiveReport>) {
        whenever(wallet.receive()).doSuspendableAnswer { reports.removeFirstOrNull() ?: awaitCancellation() }
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())
        whenever(wallet.feedWait(any())).thenReturn(FeedWake.READY)
    }

    private suspend fun runningWallet(receive: suspend () -> Nothing = { awaitCancellation() }): NativeWallet {
        val wallet = mock<NativeWallet>()
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.receive()).doSuspendableAnswer { receive() }
        sut.runWallet(wallet)
        return wallet
    }
}
