package to.bitkit.services.paykit

import com.synonym.paykit.AccountEvent
import com.synonym.paykit.AllowList
import com.synonym.paykit.AllowedPeer
import com.synonym.paykit.Amount
import com.synonym.paykit.FeedWake
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.InboxEvent
import com.synonym.paykit.ListsLeftOut
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentMethod
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentStage
import com.synonym.paykit.ReplyGrant
import com.synonym.paykit.RequestId
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletReceiveReport
import dagger.Lazy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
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
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.services.PubkyService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.utils.AppError
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletServiceTest : BaseUnitTest() {
    companion object {
        private const val DISPATCH_ORIGIN = "https://dispatch.example"
        private const val SECRET_KEY = "aa"
        private const val RING_KEY = "bb"
        private val ALICE_BYTES = ByteArray(32) { 1 }
        private val BOB_BYTES = ByteArray(32) { 2 }
        private val CAROL_BYTES = ByteArray(32) { 3 }
        private val ALICE = checkNotNull(PubkyPublicKeyFormat.fromBytes(ALICE_BYTES))
        private val BOB = checkNotNull(PubkyPublicKeyFormat.fromBytes(BOB_BYTES))
        private val CAROL = checkNotNull(PubkyPublicKeyFormat.fromBytes(CAROL_BYTES))
        private val RING_PUBKY = ALICE.removePrefix("pubky")
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val store = mock<PaykitWalletStore>()
    private val keychain = mock<Keychain>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val openAttempts = MutableStateFlow(emptySet<String>())
    private val requests = mock<PaykitWalletRequests> {
        on { openPayments() } doReturn openAttempts
        onBlocking { betweenOutcomes<Any?>(any()) } doSuspendableAnswer { it.getArgument<() -> Any?>(0)() }
    }
    private val paymentChecks = mock<PaykitPaymentChecks>()
    private val usdtContacts = mock<PaykitUsdtContacts>()
    private val receipts = mock<PaykitReceipts>()
    private val contactLists = mock<PaykitContactLists> {
        on { allowList(any()) } doSuspendableAnswer { it.getArgument<NativeWallet>(0).allowList() }
        on { removing<Any?>(any(), any(), any()) } doSuspendableAnswer {
            it.getArgument<suspend () -> Any?>(2)()
        }
    }
    private val pubkyService = mock<PubkyService>()
    private val sharedPubkyClient = mock<SharedPubkyClient>()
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
    fun `events for the log only hold no later ones back`() {
        val events = listOf(
            AccountEvent.ListsUnverified(2uL, 1uL, contributed = false, ListsLeftOut.NOTHING),
            AccountEvent.ListsDiffer(3uL, 2uL, 1uL),
        )
        for (event in events) {
            val logged = WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Account(event))
            val later = WalletEvent(byteArrayOf(2), emptyList(), WalletEventData.Other)
            assertContentEquals(byteArrayOf(2), PaykitWalletService.lastHandledId(listOf(logged, later)), "$event")
        }
    }

    @Test
    fun `an error is described by its kind, never by its message`() {
        assertEquals("unexpected", PaykitWalletService.describe(IllegalStateException("secret aa")))
        assertEquals("homeserver timeout", PaykitWalletService.describe(HomeserverException.Timeout()))
        assertEquals("signer_restore_used", PaykitWalletService.describe(PaykitSignerRestoreUsed()))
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
    fun `a wallet can open only with payments on, a dispatch set and bitkit's own key, and a key read error fails`() {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)

        assertFalse(sut.canOpen(paymentsAvailable = false, dispatchOrigin = DISPATCH_ORIGIN))
        assertFalse(sut.canOpen(paymentsAvailable = true, dispatchOrigin = null))
        assertTrue(sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))

        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name))
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name) }
        assertFailsWith<KeychainError> { sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN) }
    }

    @Test
    fun `the wallet of a Ring identity can open once its app is installed here`() {
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn("to.pubky.ring:$RING_PUBKY")
        val asked = PaykitEnrollmentState("ref", "key", "auth", null, PaykitEnrollmentState.SCOPES, identity = ALICE)
        val installed = asked.installed(byteArrayOf(1, 2))
        val ofAnother = PaykitEnrollmentState("ref", "key", "auth", "0102", PaykitEnrollmentState.SCOPES, BOB)

        for ((state, canOpen) in listOf(null to false, asked to false, ofAnother to false, installed to true)) {
            whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))
                .thenReturn(state?.let { Json.encodeToString(it) })

            assertEquals(canOpen, sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
        }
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

        inOrder(contactLists, wallet) {
            verify(contactLists).withdrawAll(wallet)
            verify(wallet).shutdown()
        }
        verifyBlocking(keychain, never()) { delete(any()) }
        verify(store, never()).delete()
        verify(contactLists, never()).reload()
        verify(paymentChecks, never()).reload()
        verify(usdtContacts, never()).reload()
        verify(receipts, never()).reload()
        verify(requests, times(2)).onReset()
        verify(requests, never()).forgetPayments()
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `the payment lists are withdrawn also when the ended sign-in closes the wallet before the sign-out`() = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service = createSut(dispatcher)
        val signIn = MutableStateFlow<PubkySignIn?>(PubkySignIn(ALICE, 1))
        whenever(pubkyRepo.signIn).thenReturn(signIn)
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        val lightningRepo = mock<LightningRepo> {
            on { lightningState } doReturn node
            on { monitoredTypesVersion } doReturn MutableStateFlow(0L)
        }
        val connectivityRepo = mock<ConnectivityRepo> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
        }
        val starter = PaykitWalletStarter(
            { lightningRepo },
            { pubkyRepo },
            { connectivityRepo },
            { service },
            { mock<PrivatePaykitAddressReservationRepo>() },
            { mock<RingSignInRepo>() },
            dispatcher,
        )
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        starter.start(backgroundScope)
        runCurrent()
        service.runWallet(wallet)

        // As in every teardown: the sign-in ends first, and the wallet follows it on its own.
        signIn.value = null
        runCurrent()
        assertNull(service.nativeWallet)
        service.signOut()

        inOrder(contactLists, wallet) {
            verify(contactLists).withdrawAll(wallet)
            verify(wallet).shutdown()
        }
    }

    @Test
    fun `a close that isn't a sign-out, as when the app leaves the screen, leaves the payment lists out`() = test {
        val wallet = runningWallet()

        sut.shutdown()

        verify(wallet).shutdown()
        verify(contactLists, never()).withdrawAll(any())
        verify(contactLists, never()).removing<Any?>(any(), any(), any())
        verify(wallet, never()).withdrawListFrom(any())
    }

    @Test
    fun `a sign-out waits only shortly for the payment lists to be withdrawn`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer { awaitCancellation() }

        service.runWallet(wallet)
        val start = testScheduler.currentTime
        service.signOut()

        assertEquals(3.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        verify(contactLists).withdrawAll(wallet)
        verify(wallet).shutdown()
    }

    @Test
    fun `a wipe waits only shortly for the payment lists to be withdrawn`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer { awaitCancellation() }

        service.runWallet(wallet)
        val start = testScheduler.currentTime
        try {
            withTimeoutOrNull(1.minutes) { service.withdrawContactLists() }
            assertEquals(3.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        } finally {
            service.shutdown()
        }
    }

    @Test
    fun `with no wallet open every end of an identity withdraws its lists through the installed one`() = test {
        val ends = listOf<suspend (PaykitWalletService) -> Unit>(
            { it.withdrawContactLists() },
            { it.close() },
            { it.signOut() },
            { it.wipe() },
        )
        for (end in ends) {
            val service = createSut(testDispatcher)
            val wallet = installedWallet(service)

            end(service)

            inOrder(contactLists, wallet) {
                verify(contactLists).withdrawAll(wallet)
                verify(wallet).shutdown()
            }
            assertNull(service.nativeWallet)
        }
    }

    @Test
    fun `the lists an installed wallet withdrew are forgotten`() = test {
        whenever(store.file(any())).thenReturn(folder.root.resolve("lists.json"))
        whenever(store.writeFile(any())).thenAnswer { it.getArgument<() -> Unit>(0)() }
        val list = PaykitContactList(address = "bcrt1qaddress1", madeAtMs = 0, isSent = true)
        folder.root.resolve("lists.json").writeText(
            Json.encodeToString(PaykitContactListsRecord(lists = mapOf(ALICE to list)))
        )
        lateinit var service: PaykitWalletService
        val lists = PaykitContactLists(
            store = store,
            walletService = Lazy { service },
            addressReservationRepo = Lazy { mock() },
            lightningRepo = Lazy { mock() },
            sparkRepo = Lazy { mock() },
            activityRepo = Lazy { mock() },
            backupRepo = Lazy { mock() },
            requests = Lazy { requests },
        )
        service = createSut(testDispatcher, lists)
        val wallet = installedWallet(service)
        assertTrue(lists.hasListsToWithdraw)

        service.signOut()

        verify(wallet).withdrawListFrom(ALICE_BYTES)
        lists.reload()
        assertFalse(lists.hasListsToWithdraw)
    }

    @Test
    fun `a ring identity's installed wallet withdraws the lists with the session ring granted it`() = test {
        val service = createSut(testDispatcher)
        val wallet = installedWallet(service, ringSession = "ring", ownSession = null)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn("to.pubky.ring:$RING_PUBKY")

        service.signOut()

        verify(contactLists).withdrawAll(wallet)
    }

    @Test
    fun `a wipe of the identity signed in next leaves the lists of the one before alone`() = test {
        // Alice signed out, and Bob signed in without opening a wallet yet: hers is still the one installed.
        val service = createSut(testDispatcher)
        installedWallet(service, ringSession = "ring")
        service.derivePublicKey = { BOB }
        whenever(pubkyService.sessionSecret(BOB)).thenReturn("bob")
        var loads = 0
        service.loadInstalled = { mock<NativeWallet>().also { loads++ } }

        service.withdrawContactLists()
        service.wipe()

        assertEquals(0, loads)
        verify(contactLists, never()).withdrawAll(any())
    }

    @Test
    fun `no wallet opens to withdraw nothing, without a session to withdraw with, or at a plain close`() = test {
        val service = createSut(testDispatcher)
        var loads = 0
        installedWallet(service, ownSession = null)
        service.loadInstalled = { mock<NativeWallet>().also { loads++ } }

        service.signOut()
        whenever(pubkyService.sessionSecret(ALICE)).thenReturn("own")
        service.shutdown()
        whenever(contactLists.hasListsToWithdraw).thenReturn(false)
        service.signOut()

        assertEquals(0, loads)
        verify(contactLists, never()).withdrawAll(any())
    }

    @Test
    fun `an installed wallet that cannot open ends neither a sign-out nor a wipe`() = test {
        val service = createSut(testDispatcher)
        installedWallet(service)
        service.loadInstalled = { throw StorageException.InUse() }

        service.withdrawContactLists()
        service.signOut()

        verify(contactLists, never()).withdrawAll(any())
        assertNull(service.nativeWallet)
    }

    @Test
    fun `a server that never answers holds a sign-out or a wipe no longer with no wallet open`() = test {
        val service = createSut(testDispatcher)
        val wallet = installedWallet(service)
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer { awaitCancellation() }

        for (end in listOf<suspend () -> Unit>({ service.withdrawContactLists() }, { service.signOut() })) {
            val start = testScheduler.currentTime
            end()
            assertEquals(3.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        }
        verify(wallet, times(2)).shutdown()
    }

    @Test
    fun `no other wallet opens on the store while a closed one withdraws the lists`() = test {
        val service = createSut(testDispatcher)
        val wallet = installedWallet(service)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        val withdrawn = CompletableDeferred<Unit>()
        whenever(contactLists.withdrawAll(wallet)).doSuspendableAnswer { withdrawn.await() }
        val withdrawal = launch { service.withdrawContactLists() }
        var loads = 0

        assertNull(service.openForWake { mock<NativeWallet>().also { loads++ } })
        withdrawn.complete(Unit)
        withdrawal.join()

        assertEquals(0, loads)
        verify(wallet).shutdown()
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
        verify(contactLists).reload()
        verify(requests).forgetPayments()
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
    fun `a Ring identity is set up with the key ring shares, which is never stored`() = test {
        // As Bitkit has saved one since 2.6.0: the Ring source and a session, and no key of its own.
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenAnswer { throw AppError("stops here") }

        assertFalse(sut.start(DISPATCH_ORIGIN))

        verifyBlocking(pubkyRepo) { ensureDispatchSession(eq(RING_KEY), any()) }
        verifyBlocking(pubkyService) { publicKeyFromSecret(RING_KEY) }
        verifyBlocking(keychain, never()) { upsertString(any(), any()) }
    }

    @Test
    fun `a wallet asks for ring's approval only when paykit says another signer manages a Ring identity`() = test {
        val answers = listOf(
            WalletException.NotSigner() to true,
            WalletException.SignerRestoreRequired() to true,
            PaykitSignerRestoreUsed() to false,
            WalletException.EnrollmentUnavailable() to false,
            WalletException.EnrollmentConflict() to false,
            WalletException.Closed() to false,
            AppError("offline") to false,
        )
        var answer: Exception? = null
        whenever(pubkyService.publicKeyFromSecret(any())).thenAnswer { throw checkNotNull(answer) }
        for ((error, isManagedByRing) in answers) {
            answer = error
            stubRingIdentity()
            assertEquals(isManagedByRing, sut.start(DISPATCH_ORIGIN), "$error")

            whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(null)
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
            whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
            assertFalse(sut.start(DISPATCH_ORIGIN), "$error for bitkit's own identity")
        }
    }

    @Test
    fun `a start that waited for another takes its answer that ring manages the identity`() = test {
        val sut = createSut(testDispatcher)
        stubRingIdentity()
        val answer = CompletableDeferred<Unit>()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).doSuspendableAnswer {
            answer.await()
            throw WalletException.NotSigner()
        }

        val starts = List(2) { async { sut.start(DISPATCH_ORIGIN) } }
        runCurrent()
        answer.complete(Unit)

        assertEquals(listOf(true, true), starts.awaitAll())
        verifyBlocking(pubkyService, times(1)) { publicKeyFromSecret(RING_KEY) }

        // A later one, as of the user's retry, asks again.
        assertTrue(sut.start(DISPATCH_ORIGIN))
        verifyBlocking(pubkyService, times(2)) { publicKeyFromSecret(RING_KEY) }
    }

    @Test
    fun `a Ring identity stays closed while ring shares no key, and nobody is asked`() = test {
        stubRingIdentity()
        whenever(sharedPubkyClient.ringCredential(RING_PUBKY)).thenReturn(Result.failure(AppError("not installed")))

        assertFalse(sut.start(DISPATCH_ORIGIN))

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        verifyBlocking(pubkyService, never()) { publicKeyFromSecret(any()) }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `an app ring approved needs no session of the identity, but opens only while it is signed in`() = test {
        stubRingIdentity()
        val approved = PaykitEnrollmentState("ref", "key", "auth", "0102", PaykitEnrollmentState.SCOPES, ALICE)
            .withRingSession("ring_session")
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(approved))
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenAnswer { throw AppError("stops here") }

        // A sign-out ends the sign-in first and deletes the identity's keys last.
        whenever(pubkyRepo.currentSignIn()).thenReturn(null)
        sut.start(DISPATCH_ORIGIN)
        verifyBlocking(pubkyService, never()) { publicKeyFromSecret(any()) }

        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, generation = 1))
        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        verifyBlocking(pubkyService) { publicKeyFromSecret(RING_KEY) }
    }

    private suspend fun stubRingIdentity() {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn("to.pubky.ring:$RING_PUBKY")
        whenever(sharedPubkyClient.ringCredential(RING_PUBKY)).thenReturn(Result.success(RING_KEY))
        whenever(pubkyRepo.ensureDispatchSession(eq(RING_KEY), any())).thenReturn(Result.success(Unit))
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, generation = 1))
    }

    @Test
    fun `the signer is restored once each time it is allowed`() = test {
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
        val wallet = runningWallet(receive = {
            inReceive.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { delay(50) }
                feedEnded = true
            }
        })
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
    fun `an opened wallet counts as a start until its contacts are read or it closes`() = test {
        runningWallet()

        assertEquals(1, sut.startsInProgress.value)
        sut.markContactsRead(sut.openToken.value)
        sut.markContactsRead(sut.openToken.value)
        assertEquals(0, sut.startsInProgress.value)

        sut.shutdown()
        assertEquals(0L, sut.openToken.value)
        runningWallet()
        assertEquals(1, sut.startsInProgress.value)
        sut.shutdown()
        assertEquals(0, sut.startsInProgress.value)
    }

    @Test
    fun `contacts read for an earlier open leave a reopened wallet counted until its own are read`() = test {
        runningWallet()
        val first = sut.openToken.value
        sut.shutdown()
        runningWallet()
        val second = sut.openToken.value

        sut.markContactsRead(first)
        assertEquals(1, sut.startsInProgress.value)
        sut.markContactsRead(0L)
        assertEquals(1, sut.startsInProgress.value)
        sut.markContactsRead(second)
        assertEquals(0, sut.startsInProgress.value)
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
    fun `records that stay unlisted are asked for less and less often, and anew once listed`() = test {
        val wallet = mock<NativeWallet>()
        val readAt = mutableListOf<Long>()
        var isListed = false
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        stubReads(wallet) {
            if (readAt.size == 11) awaitCancellation()
            readAt += testScheduler.currentTime / 1_000
            report(recordsUnlisted = if (isListed) null else "retry").also { isListed = false }
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(100.seconds)
        assertEquals(listOf<Long>(0, 1, 3, 7, 15, 31, 61, 91), readAt)

        isListed = true
        advanceTimeBy(24.seconds)
        assertEquals(listOf<Long>(121, 121, 122), readAt.drop(8))
    }

    @Test
    fun `the requests count as synced only once a new enrollment's records are listed`() = test {
        val wallet = mock<NativeWallet>()
        val left = ArrayDeque(listOf(report(recordsUnlisted = "retry"), report()))
        stubReads(wallet, left)
        val leftAtSync = mutableListOf<Int>()
        whenever(requests.onSynced()).thenAnswer { leftAtSync += left.size }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(5.seconds)

        assertEquals(listOf(0), leftAtSync)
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
    fun `a payment paykit left unfinished resumes at each read, until its failure reaches the request flows`() = test {
        val failed = PaymentOutcome.Failed("attempt", "on-chain send failed")
        var stage = PaymentStage.PAYING
        val payment = mock<PaymentEntry> { on { this.stage } doAnswer { stage } }
        val wallet = mock<NativeWallet>()
        val left = ArrayDeque(List(5) { report() })
        stubReads(wallet, left)
        whenever(wallet.payments()).thenReturn(listOf(payment))
        var resumes = 0
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            if (++resumes < 3) return@doSuspendableAnswer emptyList()
            stage = PaymentStage.FINISHED
            listOf(failed)
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(5.seconds)

        assertTrue(left.isEmpty())
        assertEquals(3, resumes)
        verify(requests).handleOutcomes(listOf(failed), wallet)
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

    @Test
    fun `an opened wallet tells the request lists to read it, and they count as synced only after its feed is read`() =
        test {
            val wallet = runningWallet(receive = { awaitCancellation() })

            verify(requests).onReset()
            verify(requests, never()).onSynced()

            sut.shutdown()
            verify(requests, times(2)).onReset()
            verifyBlocking(wallet) { shutdown() }
        }

    @Test
    fun `a feed read counts from when it returned and marks the lists synced after it was handled`() = test {
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())
        whenever(wallet.feedWait(any())).thenReturn(FeedWake.QUIET)

        sut.readFeedOnce(wallet)

        val order = inOrder(requests, contactLists)
        order.verify(requests).onRead(wallet, report)
        order.verify(requests).afterReceive(wallet, hasEvents = false)
        order.verify(requests).onSynced()
        order.verify(contactLists).afterReceive()
    }

    @Test
    fun `a partial feed read, with more to come or stopped at an event, never marks the request lists synced`() =
        test {
            val wallet = mock<NativeWallet>()
            val reports = listOf(true to false, false to true).map { (hasMore, isStopped) ->
                mock<WalletReceiveReport> {
                    on { events } doReturn emptyList()
                    on { more } doReturn hasMore
                    on { stopped } doReturn isStopped
                }
            }
            whenever(wallet.receive()).thenReturn(reports[0], reports[1])
            whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
            whenever(wallet.notices()).thenReturn(emptyList())

            sut.readFeedOnce(wallet)
            sut.readFeedOnce(wallet)

            verify(requests, never()).onSynced()
            verify(contactLists, never()).afterReceive()
        }

    @Test
    fun `a feed read tells the request lists to reload only when it brought events`() = test {
        val wallet = mock<NativeWallet>()
        val event = mock<WalletEvent> { on { data } doReturn mock<WalletEventData.Inbox>() }
        val reports = listOf(emptyList(), listOf(event)).map { events ->
            mock<WalletReceiveReport> {
                on { this.events } doReturn events
                on { more } doReturn true
            }
        }
        whenever(wallet.receive()).thenReturn(reports[0], reports[1])
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())

        sut.readFeedOnce(wallet)
        sut.readFeedOnce(wallet)

        verifyBlocking(requests) { afterReceive(wallet, hasEvents = false) }
        verifyBlocking(requests) { afterReceive(wallet, hasEvents = true) }
    }

    @Test
    fun `contacts are the kept peers of the allow list`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, false, null)),
        )
        runningWallet { whenever(it.allowList()).thenReturn(list) }

        assertEquals(listOf(ALICE), sut.contacts())
    }

    @Test
    fun `a contacts read the wallet shuts down under fails as a closed wallet`() = test {
        runningWallet { whenever(it.allowList()).thenAnswer { throw WalletException.Closed() } }

        assertFailsWith<PaykitWalletClosedError> { sut.contacts() }
    }

    @Test
    fun `a kept peer that is also blocked is no contact`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, true, null)),
            deny = listOf(BOB_BYTES.copyOf()),
        )
        runningWallet { whenever(it.allowList()).thenReturn(list) }

        assertEquals(listOf(ALICE), sut.contacts())
    }

    @Test
    fun `an enrollment for other scopes is dropped with its store so the identity enrolls anew`() = test {
        for (scopes in listOf(null, "pay")) {
            val stateStore =
                MemoryStateStore(PaykitEnrollmentState("ref", "key", "auth", appId = "app", scopes, identity = ALICE))
            whenever(store.exists).thenReturn(true)

            assertNull(sut.resumableEnrollment(stateStore, ALICE))
            assertNull(stateStore.load())
        }

        verify(store, times(2)).delete()
    }

    @Test
    fun `an installed enrollment whose store is gone is dropped so the identity enrolls anew`() = test {
        val stateStore = MemoryStateStore(
            PaykitEnrollmentState("ref", "key", "auth", appId = "app", PaykitEnrollmentState.SCOPES, identity = ALICE),
        )
        whenever(store.exists).thenReturn(false)

        assertNull(sut.resumableEnrollment(stateStore, ALICE))

        assertNull(stateStore.load())
    }

    @Test
    fun `an enrollment for bitkit's scopes resumes and keeps its store`() = test {
        val state =
            PaykitEnrollmentState("ref", "key", "auth", appId = "app", PaykitEnrollmentState.SCOPES, identity = ALICE)
        whenever(store.exists).thenReturn(true)

        assertEquals(state, sut.resumableEnrollment(MemoryStateStore(state), ALICE))

        verify(keychain, never()).delete(Keychain.Key.PAYKIT_ENROLLMENT.name)
        verify(store, never()).delete()
    }

    @Test
    fun `keeping contacts unblocks only a denied peer, then keeps it with no reply grant`() = test {
        val list = allowList(deny = listOf(BOB_BYTES.copyOf()))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.keepContacts(listOf(ALICE, BOB))

        val order = inOrder(wallet)
        order.verify(wallet).keepPeer(ALICE_BYTES)
        order.verify(wallet).unblock(BOB_BYTES)
        order.verify(wallet).keepPeer(BOB_BYTES)
        verify(wallet, never()).unblock(ALICE_BYTES)
        verify(requests).notifyChanged()
        verify(wallet, never()).allowConnect(any())
        verify(contactLists).contactsSaved()
    }

    @Test
    fun `a save cut short after its unblock leaves no contact and finishes when saved again`() = test {
        var deny = listOf(ALICE_BYTES.copyOf())
        var peers = emptyList<AllowedPeer>()
        var isOffline = true
        runningWallet {
            whenever(it.allowList()).thenAnswer { allowList(peers, deny) }
            whenever(it.unblock(ALICE_BYTES)).thenAnswer { deny = emptyList() }
            whenever(it.keepPeer(ALICE_BYTES)).thenAnswer {
                if (isOffline) error("offline")
                peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null))
            }
        }

        assertFailsWith<IllegalStateException> { sut.keepContacts(listOf(ALICE)) }
        assertEquals(emptyList(), sut.contacts())
        verify(contactLists).contactsSaved()

        isOffline = false
        sut.keepContacts(listOf(ALICE))
        assertEquals(listOf(ALICE), sut.contacts())
    }

    @Test
    fun `deleting a contact drops both reasons it was admitted and blocks no one`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteContact(ALICE)

        val order = inOrder(contactLists, wallet)
        order.verify(contactLists).removing<Any?>(eq(wallet), eq(ALICE), any())
        order.verify(wallet).removeReply(ALICE_BYTES)
        order.verify(wallet).removeKeptPeer(ALICE_BYTES)
        verify(wallet, never()).block(any())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a contact saved again while their removal runs stays`() = test {
        var peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null))
        val service = createSut(StandardTestDispatcher(testScheduler))
        runningWallet(service = service) {
            whenever(it.allowList()).thenAnswer { allowList(peers) }
            whenever(it.keepPeer(ALICE_BYTES))
                .thenAnswer { peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)) }
            whenever(it.removeKeptPeer(ALICE_BYTES)).thenAnswer { peers = emptyList() }
        }
        val withdrawn = CompletableDeferred<Unit>()
        whenever(contactLists.removing<Any?>(any(), any(), any())).doSuspendableAnswer {
            withdrawn.await()
            it.getArgument<suspend () -> Any?>(2)()
        }

        launch { service.deleteContact(ALICE) }
        runCurrent()
        launch { service.keepContacts(listOf(ALICE)) }
        runCurrent()
        withdrawn.complete(Unit)
        runCurrent()

        assertEquals(1, peers.size)
    }

    @Test
    fun `deleting all contacts again finishes a peer whose deletion failed after its reply went`() = test {
        val kept = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())))
        val replyGone = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        var removals = 0
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(kept, kept, replyGone)
            whenever(it.removeKeptPeer(ALICE_BYTES)).thenAnswer { if (++removals == 1) error("offline") }
        }

        assertFailsWith<IllegalStateException> { sut.deleteAllContacts() }

        sut.deleteAllContacts()

        verify(wallet).removeReply(ALICE_BYTES)
        verify(wallet, times(2)).removeKeptPeer(ALICE_BYTES)
    }

    @Test
    fun `deleting a peer calls only what it holds`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = false, reply = null)),
            deny = listOf(BOB_BYTES),
        )
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteContact(ALICE)
        sut.deleteContact(BOB)

        verify(wallet, never()).block(any())
        verify(wallet, never()).removeKeptPeer(any())
        verify(wallet, never()).removeReply(any())
    }

    @Test
    fun `an import keeps only peers that are neither contacts nor blocked`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())),
            deny = listOf(BOB_BYTES),
        )
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        val carolUppercase = "pubky" + CAROL.removePrefix("pubky").uppercase()

        assertEquals(listOf(CAROL), sut.importContacts(listOf(ALICE, BOB, CAROL, carolUppercase)))

        verify(wallet, times(1)).keepPeer(CAROL_BYTES)
        verify(wallet, never()).allowConnect(any())
        verify(wallet, never()).keepPeer(ALICE_BYTES)
        verify(wallet, never()).keepPeer(BOB_BYTES)
    }

    @Test
    fun `an import leaves a peer kept without a reply grant as the contact it is`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        assertEquals(emptyList(), sut.importContacts(listOf(ALICE)))

        verify(wallet, never()).keepPeer(any())
        verify(wallet, never()).allowConnect(any())
    }

    @Test
    fun `deleting all contacts deletes each kept peer and leaves other peers alone`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, false, null)),
        )
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteAllContacts()

        verify(wallet).removeKeptPeer(ALICE_BYTES)
        verify(wallet, never()).removeReply(any())
        verify(wallet, never()).removeKeptPeer(BOB_BYTES)
    }

    @Test
    fun `deleting all contacts stops once the wallet it began on is stopped`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, true, null)),
        )
        var reads = 0
        val wallet = runningWallet {
            whenever(it.allowList()).doSuspendableAnswer {
                // The second read is the first removal's: a sign-out stops the wallet right then.
                if (++reads == 2) sut.shutdown()
                list
            }
        }

        assertFailsWith<PaykitWalletClosedError> { sut.deleteAllContacts() }

        verify(wallet, never()).removeKeptPeer(any())
    }

    @Test
    fun `contact calls on a closed wallet fail as closed`() = test {
        assertFailsWith<PaykitWalletClosedError> { sut.contacts() }
        assertFailsWith<PaykitWalletClosedError> { sut.keepContacts(listOf(ALICE)) }
        assertEquals(0L, sut.openToken.value)

        runningWallet()
        assertNotEquals(0L, sut.openToken.value)
        sut.shutdown()
        assertEquals(0L, sut.openToken.value)
    }

    @Test
    fun `a payment paykit began without asking the payment method is looked up after the next feed read`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        var stage = PaymentStage.FINISHED
        val payment = mock<PaymentEntry> { on { this.stage } doAnswer { stage } }
        val lookups = mutableListOf<Long>()
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) {
            if (reads == 4) awaitCancellation()
            if (reads++ > 0) delay(1.minutes)
            report()
        }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            lookups += testScheduler.currentTime / 1_000
            if (stage == PaymentStage.ATTEMPTED) stage = PaymentStage.ABANDONED
            emptyList()
        }

        service.runWallet(wallet)
        advanceTimeBy(90.seconds)
        assertEquals(listOf(0L), lookups)
        stage = PaymentStage.ATTEMPTED
        advanceTimeBy(1.hours)

        assertEquals(listOf(0L, 120), lookups)
        service.shutdown()
    }

    private class MemoryStateStore(private var state: PaykitEnrollmentState?) : PaykitEnrollmentStateStore {
        override fun load() = state

        override suspend fun save(state: PaykitEnrollmentState) = Unit

        override suspend fun delete() {
            state = null
        }
    }

    @Test
    fun `an open payment is looked up again while the app is open, less and less often until it ended`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val outcome = PaymentOutcome.Paid("first", "message")
        val lookups = mutableListOf<Long>()
        val offline = WalletException.RetryLater(mock<WalletFailure>())
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            lookups += testScheduler.currentTime / 1_000
            if (lookups.size == 2) throw offline
            listOf(outcome)
        }
        fun seen() = lookups.toList().also { lookups.clear() }

        service.runWallet(wallet)
        advanceTimeBy(1.hours)
        assertEquals(listOf(0L), seen())

        openAttempts.value = setOf("first")
        advanceTimeBy(1.hours)
        // 5, 10, 20, 40, 80, 160 and 320 seconds apart, then ten minutes.
        val start = 3_600L
        assertEquals(listOf(5L, 15, 35, 75, 155, 315, 635, 1_235, 1_835, 2_435, 3_035), seen().map { it - start })
        // Every one but the failed.
        verifyBlocking(requests, times(1 + 11 - 1)) { handleOutcomes(listOf(outcome), wallet) }

        openAttempts.value = setOf("first", "second")
        advanceTimeBy(16.seconds)
        assertEquals(listOf(5L, 15), seen().map { it - 2 * start })

        openAttempts.value = emptySet()
        advanceTimeBy(1.hours)
        assertEquals(emptyList(), seen())
        service.shutdown()
    }

    @Test
    fun `a payment that ended is looked up until paykit wrote how it ended`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val paid = PaymentOutcome.Paid("first", "message")
        val offline = WalletException.RetryLater(mock<WalletFailure>())
        var stage = PaymentStage.FINISHED
        val payment = mock<PaymentEntry> { on { this.stage } doAnswer { stage } }
        val lookups = mutableListOf<Long>()
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            lookups += testScheduler.currentTime / 1_000
            when (lookups.size) {
                1 -> emptyList()
                // The look-up saves that the payment settled, but after Paykit stopped waiting for its answer.
                2 -> emptyList<PaymentOutcome>().also { openAttempts.value = emptySet() }
                3 -> throw offline
                else -> listOf(paid).also { stage = PaymentStage.FINISHED }
            }
        }
        service.runWallet(wallet)
        advanceTimeBy(1.hours)

        stage = PaymentStage.PAYING
        openAttempts.value = setOf("first")
        advanceTimeBy(1.hours)

        // As the wallet opened, five seconds after the payment, five after it ended and ten after the failed one.
        assertEquals(listOf(0L, 3_605, 3_610, 3_620), lookups)
        verifyBlocking(requests) { handleOutcomes(listOf(paid), wallet) }
        service.shutdown()
    }

    @Test
    fun `a failed payment paykit couldn't report at the start is looked up with none open`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val pending = PaymentOutcome.Pending("first")
        val failed = PaymentOutcome.Failed("first", "no route")
        var stage = PaymentStage.RAIL_FAILED
        val payment = mock<PaymentEntry> { on { this.stage } doAnswer { stage } }
        val lookups = mutableListOf<Long>()
        val wallet = mock<NativeWallet>()
        // The records are listed only by the fourth read, seven seconds in, and no payment resumes before that.
        stubReads(wallet, ArrayDeque(List(3) { report(recordsUnlisted = "listing") } + report()))
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            lookups += testScheduler.currentTime / 1_000
            if (lookups.size == 1) listOf(pending) else listOf(failed).also { stage = PaymentStage.FINISHED }
        }

        service.runWallet(wallet)
        advanceTimeBy(1.hours)

        assertEquals(listOf(7L, 12), lookups)
        verifyBlocking(requests) { handleOutcomes(listOf(failed), wallet) }
        service.shutdown()
    }

    @Test
    fun `resumed payment outcomes are handed to the request flows`() = test {
        val outcome = PaymentOutcome.Pending("attempt")
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).thenReturn(listOf(outcome))

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(5.seconds)

        verify(requests).handleOutcomes(listOf(outcome), wallet)
    }

    private fun allowList(peers: List<AllowedPeer> = emptyList(), deny: List<ByteArray> = emptyList()) =
        AllowList(peers = peers, deny = deny, flagged = emptyList(), inviteCodes = emptyList())

    private fun report(more: Boolean = false, recordsUnlisted: String? = null) = mock<WalletReceiveReport> {
        on { this.more } doReturn more
        on { this.recordsUnlisted } doReturn recordsUnlisted
        on { events } doReturn emptyList()
    }

    /** The feed takes one of [reports] at each read, then waits. */
    private suspend fun stubReads(wallet: NativeWallet, reports: ArrayDeque<WalletReceiveReport>) =
        stubReads(wallet) { reports.removeFirstOrNull() ?: awaitCancellation() }

    private suspend fun stubReads(wallet: NativeWallet, read: suspend () -> WalletReceiveReport) {
        whenever(wallet.receive()).doSuspendableAnswer { read() }
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())
        whenever(wallet.feedWait(any())).thenReturn(FeedWake.READY)
    }

    // Stubs land before the feed starts calling the wallet on another thread.
    private suspend fun runningWallet(
        receive: suspend () -> Nothing = { awaitCancellation() },
        service: PaykitWalletService = sut,
        stub: suspend (NativeWallet) -> Unit = {},
    ): NativeWallet {
        val wallet = mock<NativeWallet>()
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.receive()).doSuspendableAnswer { receive() }
        stub(wallet)
        service.runWallet(wallet)
        return wallet
    }

    @Test
    fun `a wake returns the payable requests and shuts down without paying or acknowledging`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever(wallet.receive()).thenReturn(report)
        val open = request(BOB_BYTES, OneTimeRequestStatus.OPEN)
        val held = listOf(open, request(CAROL_BYTES, OneTimeRequestStatus.PAID))
        whenever(wallet.requests()).thenReturn(held)
        var loaded: String? = null

        val requests = sut.openForWake { enrollment -> wallet.also { loaded = enrollment.appId } }

        assertEquals(listOf(BOB), requests?.map { it.payee })
        assertEquals("0102", loaded)
        verifyBlocking(wallet) { shutdown() }
        verifyBlocking(wallet, never()) { resumePayments() }
        verifyBlocking(wallet, never()) { acknowledgeEvents(any()) }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a wake while the app holds the wallet or with the store in use opens nothing`() = test {
        stubWakeEnrollment()
        sut.runWallet(mock<NativeWallet>())
        var loads = 0

        assertNull(
            sut.openForWake {
                loads++
                mock<NativeWallet>()
            },
        )
        assertEquals(0, loads)

        sut.shutdown()
        assertNull(sut.openForWake { throw StorageException.InUse() })
    }

    @Test
    fun `a wake for an identity not enrolled here opens nothing and drops nothing`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        val other = PaykitEnrollmentState("ref", "key", "auth", "0102", PaykitEnrollmentState.SCOPES, identity = BOB)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(other))
        whenever(store.exists).thenReturn(true)
        var loads = 0

        assertNull(
            sut.openForWake {
                loads++
                mock<NativeWallet>()
            },
        )

        assertEquals(0, loads)
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_ENROLLMENT.name)
        verify(store, never()).delete()
    }

    @Test
    fun `a wake's payment method refuses every payment and answers lookups as the wallet's own`() = test {
        val method = mock<PaymentMethod>()
        whenever(method.payment("attempt")).thenReturn(null)
        val wake = PaykitWakePaymentMethod(method)

        assertFailsWith<MethodException.NotSubmitted> { wake.pay(mock<MethodPayment>()) }
        assertFailsWith<MethodException.NotSubmitted> { wake.transfer("endpoint", "payload", mock<Amount>()) }
        assertNull(wake.payment("attempt"))
        verifyBlocking(method) { payment("attempt") }
        verifyBlocking(method, never()) { pay(any()) }
    }

    /** A wallet installed for [ALICE], who is signed in and whose contacts hold lists. It is not open. */
    private fun installedWallet(
        service: PaykitWalletService,
        ringSession: String? = null,
        ownSession: String? = "own",
    ): NativeWallet {
        val state = PaykitEnrollmentState(
            reference = "ref",
            clientKey = "key",
            authSecret = "auth",
            appId = "0102",
            scopes = PaykitEnrollmentState.SCOPES,
            identity = ALICE,
            ringSession = ringSession,
        )
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(state))
        whenever(store.exists).thenReturn(true)
        whenever(pubkyService.sessionSecret(ALICE)).thenReturn(ownSession)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        service.derivePublicKey = { ALICE }
        whenever(contactLists.hasListsToWithdraw).thenReturn(true)
        val wallet = mock<NativeWallet>()
        service.loadInstalled = { wallet }
        return wallet
    }

    private suspend fun stubWakeEnrollment() {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        val state = PaykitEnrollmentState("ref", "key", "auth", "0102", PaykitEnrollmentState.SCOPES, identity = ALICE)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(state))
        whenever(store.exists).thenReturn(true)
    }

    private fun request(payee: ByteArray, status: OneTimeRequestStatus): OneTimeRequest {
        val id = mock<RequestId> { on { this.payee } doReturn payee }
        return mock<OneTimeRequest> {
            on { this.id } doReturn id
            on { amount } doReturn mock<Amount>()
            on { paymentReference } doReturn ""
            on { this.status } doReturn status
        }
    }

    private fun createSut(
        ioDispatcher: CoroutineDispatcher,
        contactLists: PaykitContactLists = this.contactLists,
    ) = PaykitWalletService(
        store = store,
        pubkyService = pubkyService,
        keychain = keychain,
        json = Json,
        pubkyRepo = Lazy { pubkyRepo },
        lightningRepo = Lazy { mock<LightningRepo>() },
        requests = Lazy { requests },
        rails = Lazy { mock<PaykitLivePaymentRails>() },
        usdtRail = Lazy { mock<PaykitUsdtLiveRail>() },
        paymentChecks = Lazy { paymentChecks },
        usdtContacts = Lazy { usdtContacts },
        receipts = Lazy { receipts },
        contactLists = Lazy { contactLists },
        walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json),
        sharedPubkyClient = sharedPubkyClient,
        ioDispatcher = ioDispatcher,
    )
}
