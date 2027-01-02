package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.AccountEvent
import com.synonym.paykit.AccountLoss
import com.synonym.paykit.AccountLossReason
import com.synonym.paykit.AccountStart
import com.synonym.paykit.AllowList
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowedPeer
import com.synonym.paykit.Amount
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.AppStandingView
import com.synonym.paykit.AppSummaryView
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.DeliveryEvent
import com.synonym.paykit.DispatchAlarm
import com.synonym.paykit.EndpointCandidate
import com.synonym.paykit.EndpointSource
import com.synonym.paykit.EnrollmentInfo
import com.synonym.paykit.EnrollmentRequest
import com.synonym.paykit.FeedWake
import com.synonym.paykit.GrantException
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.InboxEvent
import com.synonym.paykit.KeptPeer
import com.synonym.paykit.LeaveOutcome
import com.synonym.paykit.ListAnswer
import com.synonym.paykit.ListCall
import com.synonym.paykit.ListsLeftOut
import com.synonym.paykit.LocalSigner
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodOutcome
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.MethodProof
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.PaidFor
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PaymentDecision
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentMethod
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.PaymentStage
import com.synonym.paykit.PeerAnswer
import com.synonym.paykit.ReconciliationFinish
import com.synonym.paykit.RecordBaseCause
import com.synonym.paykit.RecurrenceUnit
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.ReplyGrant
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestId
import com.synonym.paykit.RequestLists
import com.synonym.paykit.ResumedAppApprovals
import com.synonym.paykit.ReviewedApp
import com.synonym.paykit.RevokedApp
import com.synonym.paykit.SelfEnrollmentApproval
import com.synonym.paykit.SignedStatement
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEnrollment
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletHost
import com.synonym.paykit.WalletNotice
import com.synonym.paykit.WalletNoticeKind
import com.synonym.paykit.WalletPause
import com.synonym.paykit.WalletReceiveReport
import com.synonym.paykit.WalletReconciliation
import com.synonym.vssclient.VssException
import com.synonym.vssclient.VssItem
import dagger.Lazy
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.TransactionDetails
import org.mockito.AdditionalAnswers
import org.mockito.InOrder
import org.mockito.Mockito.after
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.timeout
import org.mockito.Mockito.withSettings
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.check
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.description
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitLegacyBackupStore
import to.bitkit.data.backup.PaykitStoreBackupStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.data.paykit.PaykitWalletStoreHandle
import to.bitkit.data.sharedpubky.RingUnavailableError
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.di.json
import to.bitkit.ext.WipeDrainTimeout
import to.bitkit.ext.createChannelDetails
import to.bitkit.ext.toHex
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PaykitStoreBackup
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningRail
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.PubkySignInEndedError
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.repositories.RingSignInRepo
import to.bitkit.security.WipeCoordinator
import to.bitkit.security.WipeState
import to.bitkit.services.PubkyService
import to.bitkit.services.PubkySessionIdentityError
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import to.bitkit.ui.screens.paymentrequests.PaymentRequestsViewModel
import to.bitkit.ui.screens.subscriptions.WalletUnreachedViewModel
import to.bitkit.usecases.KeepContactPaymentsOnUseCase
import to.bitkit.utils.AppError
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitWalletServiceTest : BaseUnitTest() {
    companion object {
        private const val DISPATCH_ORIGIN = "https://dispatch.example"
        private val NEW_APP = EnrollmentInfo(byteArrayOf(3, 4), "/pub/app/record:rw")
        private const val SECRET_KEY = "aa"
        private const val RING_KEY = "bb"
        private const val RING_NOTE = "PAYKIT_RING_NOTE"
        private const val DAMAGED = "{"
        private const val ADDRESS = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"

        /** The JVM class holding Paykit's top-level functions, which Kotlin cannot name. */
        private const val PAYKIT_FUNCTIONS_CLASS = "com.synonym.paykit.PaykitKt"

        /** The position of `beforeSubmit` among `PaykitPaymentRails.payLightning`'s arguments. */
        private const val BEFORE_SUBMIT = 5

        /** The same among `PaykitPaymentRails.sendOnchain`'s. */
        private const val BEFORE_ONCHAIN_SUBMIT = 12
        private val ALICE_BYTES = ByteArray(32) { 1 }
        private val BOB_BYTES = ByteArray(32) { 2 }
        private val CAROL_BYTES = ByteArray(32) { 3 }
        private val ALICE = checkNotNull(PubkyPublicKeyFormat.fromBytes(ALICE_BYTES))
        private val BOB = checkNotNull(PubkyPublicKeyFormat.fromBytes(BOB_BYTES))
        private val CAROL = checkNotNull(PubkyPublicKeyFormat.fromBytes(CAROL_BYTES))
        private val RING_PUBKY = ALICE.removePrefix("pubky")
        private val OWN_COPY = PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5))
        private val ACCOUNT_LOSS = AccountLoss("https://lost.example", 1uL, AccountLossReason.DATA_LOST)
        private val PAID = PaykitRunningSubscription("paid", received = RequestId(ALICE_BYTES, byteArrayOf(1)))
        private val SENT = PaykitRunningSubscription("sent")
        private val NEW_SIGNER = LocalSigner(byteArrayOf(6), cutOff = emptyList(), recordsReplaced = false)
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val store = mock<PaykitWalletStore> {
        on { withFiles<Any?>(any()) } doAnswer { it.getArgument<() -> Any?>(0)() }
    }
    private var ringNote: String? = null
    private val keychain = mock<Keychain> {
        on { loadString(RING_NOTE) } doAnswer { ringNote }
        onBlocking { upsertString(eq(RING_NOTE), any()) } doAnswer { ringNote = it.getArgument(1) }
        onBlocking { delete(RING_NOTE) } doAnswer { ringNote = null }
    }
    private val publicKey = MutableStateFlow<String?>(ALICE)
    private val awaitsSession = MutableStateFlow(false)
    private val isRestoringSession = MutableStateFlow(false)
    private val pubkyRepo: PubkyRepo = mock {
        on { publicKey } doReturn publicKey
        on { awaitsSession } doReturn awaitsSession
        on { isRestoringSession } doReturn isRestoringSession
        on { identityRefreshVersion } doReturn MutableStateFlow(0L)
        on { areLegacyPaymentsUnreached } doReturn MutableStateFlow(false)
        // The same as without the user's tap, unless a test tells them apart.
        onBlocking { ensureDispatchSessionToManage(any(), any()) } doSuspendableAnswer {
            pubkyRepo.ensureDispatchSession(it.getArgument(0), it.getArgument(1))
        }
    }
    private val publicEndpoints = mock<PublicPaykitRepo>()
    private val keepContactPaymentsOn = mock<KeepContactPaymentsOnUseCase>()
    private val openAttempts = MutableStateFlow(emptySet<String>())
    private val paymentNews = MutableStateFlow(PaykitPaymentNews())
    private val methodJournal = mock<PaykitMethodJournal>()

    // What runs, how one of it ends, and whether a cancel is still on its way, of those just sent.
    private var running = PaykitRunningSubscriptions(emptyList(), isWhole = true)
    private var end: suspend (PaykitRunningSubscription) -> String? = { ended(it) }
    private var isOnItsWay: (justSent: Set<String>) -> Boolean = { false }
    private var hasUnansweredPayment = false

    // What the requests do with the answer to a read before they hand it on.
    private var afterAnswer: suspend () -> Unit = {}
    private val requests = mock<PaykitWalletRequests> {
        on { onRead(any(), any()) } doReturn PaykitFeedReadEnd.COMPLETE
        on { openPayments() } doReturn openAttempts
        on { journal } doReturn methodJournal
        on { paymentNews } doReturn paymentNews
        on { hasUnansweredPayment } doAnswer { hasUnansweredPayment }
        onBlocking { receive(any(), any()) } doSuspendableAnswer {
            val report = it.getArgument<NativeWallet>(0).receive()
            it.getArgument<(WalletReceiveReport) -> Unit>(1)(report)
            afterAnswer()
            report
        }
        onBlocking { receiveAside(any()) } doSuspendableAnswer { it.getArgument<NativeWallet>(0).receive() }
        onBlocking { receiveForWake(any(), any()) } doSuspendableAnswer {
            if (it.getArgument<suspend () -> Boolean>(1)()) it.getArgument<NativeWallet>(0).receive() else null
        }
        onBlocking { editingRecord<Any?>(any(), any()) } doSuspendableAnswer {
            it.getArgument<suspend () -> Any?>(1)()
        }
        onBlocking { followDeliveries(any()) } doReturn false
        onBlocking { bringUpToDate(any()) } doReturn PaykitFeedReadEnd.COMPLETE
        onBlocking { missingPayments(any()) } doReturn 0
        onBlocking { payments(any()) } doSuspendableAnswer { it.getArgument<NativeWallet>(0).payments() }
        onBlocking { betweenOutcomes<Any?>(any()) } doSuspendableAnswer { it.getArgument<() -> Any?>(0)() }
        onBlocking { activeSubscriptions() } doReturn emptySet()
        onBlocking { runningSubscriptions() } doSuspendableAnswer { running }
        onBlocking { end(any(), any()) } doSuspendableAnswer { end(it.getArgument(0)) }
        onBlocking { isCancelOnItsWay(any(), any()) } doSuspendableAnswer { isOnItsWay(it.getArgument(1)) }
    }
    private val rails = mock<PaykitLivePaymentRails> {
        on { paymentChanges } doReturn emptyFlow()
        on { began(any(), any()) } doReturn true
    }
    private val paymentChecks = mock<PaykitPaymentChecks>()
    private val usdtContacts = mock<PaykitUsdtContacts>()
    private val allowances = mock<PaykitWalletAllowances> {
        on { onReading() } doReturn PaykitGoneContacts()
        onBlocking { refresh() } doReturn Result.success(Unit)
    }
    private val automaticPayments = mock<PaykitAutomaticPayments>()
    private val requestPresenter = mock<PaymentRequestPresenter>()
    private val reminders = mock<PaykitSubscriptionReminders>()
    private val requestNotifications = mock<PaykitRequestNotifications>()
    private val receipts = mock<PaykitReceipts>()
    private val locksReaders = mock<PaykitLocksReaders>()
    private val backedUpRecords = mock<PaykitBackedUpRecords>()
    private val leftRecords = mock<PaykitLeftRecords>()
    private val contactLists = mock<PaykitContactLists> {
        on { whileDeletingAll<Any?>(any()) } doSuspendableAnswer { it.getArgument<suspend () -> Any?>(0)() }
        on { withoutLists<Any?>(any()) } doSuspendableAnswer { it.getArgument<suspend () -> Any?>(0)() }
        on { allowList(any()) } doSuspendableAnswer { it.getArgument<NativeWallet>(0).allowList() }
        on { removing<Any?>(any(), any(), any()) } doSuspendableAnswer {
            it.getArgument<suspend () -> Any?>(2)()
        }
        on { removingAll(any(), any(), any()) } doSuspendableAnswer {
            it.getArgument<suspend () -> Map<String, Throwable>>(2)()
        }
    }
    private val pubkyService = mock<PubkyService>()
    private val sharedPubkyClient = mock<SharedPubkyClient>()
    private val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
    private val nodeEvents = MutableSharedFlow<Event>(extraBufferCapacity = 64)
    private val lightningRepo = mock<LightningRepo> {
        on { lightningState } doReturn nodeState
        on { nodeEvents } doReturn this@PaykitWalletServiceTest.nodeEvents
    }
    private val isPaykitSwitchOn = MutableStateFlow(true)
    private val settingsStore = mock<SettingsStore> { on { isPaykitSwitchOn } doReturn isPaykitSwitchOn }
    private val storeBackups = mock<PaykitStoreBackups>()
    private val storeBackupStore = mock<PaykitStoreBackupStore>()
    private val legacyBackup = mock<PaykitLegacyBackupStore>()
    private val walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json)

    // Dispatched like the services' own work: an unconfined dispatcher can leave its part until the test waits.
    private val accountLoss = PaykitAccountLoss(store, StandardTestDispatcher(testDispatcher.scheduler))
    private val created = mutableListOf<PaykitWalletService>()
    private val pushRegistration = mock<PaykitPushRegistration>()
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
    fun `an alarm that ended holds nothing back, one that stands does`() {
        val rollback = DispatchAlarm.Rollback("epoch")
        fun event(id: Byte, data: AccountEvent) =
            WalletEvent(byteArrayOf(id), emptyList(), WalletEventData.Account(data))
        val alarm = event(1, AccountEvent.Alarm(rollback))
        val other = event(2, AccountEvent.AlarmEnded(DispatchAlarm.Rollback("sequence"), 2uL))
        val ended = event(3, AccountEvent.AlarmEnded(DispatchAlarm.Rollback("epoch"), 2uL))

        assertNull(PaykitWalletService.lastHandledId(listOf(alarm)))
        assertNull(PaykitWalletService.lastHandledId(listOf(alarm, other)))
        assertContentEquals(byteArrayOf(3), PaykitWalletService.lastHandledId(listOf(alarm, other, ended)))
        // One that came after the end stands again.
        val again = event(4, AccountEvent.Alarm(rollback))
        assertContentEquals(byteArrayOf(3), PaykitWalletService.lastHandledId(listOf(alarm, ended, again)))
    }

    @Test
    fun `events for the log only hold no later ones back`() {
        val events = listOf(
            AccountEvent.ListsUnverified(2uL, 1uL, contributed = false, ListsLeftOut.NOTHING),
            AccountEvent.ListsDiffer(3uL, 2uL, 1uL),
            AccountEvent.RecordBaseUnread(mock<RecordBaseCause>()),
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
        // Also when a deletion cut short took the database only.
        whenever(store.hasFiles).thenReturn(true)

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_ENROLLMENT.name) }
        verify(store).delete()
    }

    @Test
    fun `sign-out and wipe each forget the identity's reminders and allowance state`() = test {
        sut.signOut()
        sut.wipe()

        // Each of them at once, before the wallet closes and after.
        verify(reminders, times(6)).removeAll()
        verify(requestNotifications, times(6)).clear()
        verify(requests, times(2)).forgetActions()
        verify(allowances, times(2)).reset()
        verify(automaticPayments, times(2)).reset()
    }

    @Test
    fun `a close forgets the reminders, which lead nowhere, and keeps the allowance state`() = test {
        sut.close()

        verify(reminders, times(2)).removeAll()
        verify(requestNotifications, times(2)).clear()
        verify(allowances, never()).reset()
        verify(automaticPayments, never()).reset()
    }

    @Test
    fun `a close forgets what is under way at once when the sign-in ended, and never with paykit only off`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, 1))
            service.close()
            verify(requests, never()).forgetActions()

            val wallet = mock<NativeWallet>()
            stubReads(wallet) { awaitCancellation() }
            whenever(wallet.shutdown()).doSuspendableAnswer { delay(90.seconds) }
            service.runWallet(wallet)
            whenever(pubkyRepo.currentSignIn()).thenReturn(null)
            val close = launch(start = CoroutineStart.UNDISPATCHED) { service.close() }
            runCurrent()

            assertFalse(close.isCompleted, "The next identity can sign in meanwhile")
            verify(requests).forgetActions()
            close.join()
        }

    @Test
    fun `a shutdown before the revocation forgets none of the identity's state`() = test {
        sut.shutdown()

        verify(reminders, never()).removeAll()
        verify(requestNotifications, never()).clear()
        verify(allowances, never()).reset()
    }

    @Test
    fun `a wipe while the dispatch session is extended keeps the wallet closed`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            sut.wipe()
            Result.success(Unit)
        }

        sut.start(DISPATCH_ORIGIN)

        verify(store).wipe()
        verify(store, never()).exists
        // Read by the wipe alone, to withdraw the public endpoints.
        verify(keychain, times(1)).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `at launch the wallet set up here opens before the session is back`() = test {
        awaitsSession.value = true
        whenever(store.exists).thenReturn(true)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        stubEnrollment(ownEnrollment())
        stubKeyOwner(SECRET_KEY)

        sut.start(DISPATCH_ORIGIN)
        verifyOpened(SECRET_KEY)

        stubRingIdentity()
        whenever(pubkyRepo.currentSignIn()).thenReturn(null)
        // Also one whose session a sign-out ended.
        for (enrollment in listOf(ringEnrollment(), ringEnrollment().withoutRingSession())) {
            stubEnrollment(enrollment)
            stubKeyOwner(RING_KEY)
            clearInvocations(pubkyService)

            sut.start(DISPATCH_ORIGIN)
            verifyOpened(RING_KEY)
        }
        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
    }

    @Test
    fun `a start before the wallet may be open does nothing, and one after waiting for that goes on`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, 1))
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))
        val service = createSut(testDispatcher)
        service.isInUse = false

        service.launchStart().join()
        val inUse = async { service.awaitInUse() }
        runCurrent()
        assertFalse(inUse.isCompleted)
        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }

        service.isInUse = true
        inUse.await()
        service.launchStart().join()
        verifyBlocking(pubkyRepo) { ensureDispatchSession(eq(SECRET_KEY), any()) }
    }

    @Test
    fun `a wait for use ends once the app is left, and not before it was ever on screen`() = test {
        val service = createSut(testDispatcher)
        service.isInUse = false

        val first = async { service.awaitInUseUnlessLeft(service.timesAppWasLeft) }
        runCurrent()
        assertFalse(first.isCompleted)
        service.timesAppWasLeft = 1
        runCurrent()
        assertTrue(first.isCompleted)
        assertFalse(first.await())

        // Left before this wait, which the app may now be coming back for.
        val next = async { service.awaitInUseUnlessLeft(service.timesAppWasLeft) }
        runCurrent()
        assertFalse(next.isCompleted)
        service.isInUse = true
        assertTrue(next.await())
        // Left while the node runs, the wallet stays in use.
        assertTrue(service.awaitInUseUnlessLeft(0))
    }

    @Test
    fun `without a wallet set up here for the identity, or once no session is awaited, a start needs the session`() =
        test {
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
            whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any()))
                .thenReturn(Result.failure(AppError("offline")))
            whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
            val cases = mapOf<String, () -> Unit>(
                "no session awaited" to { awaitsSession.value = false },
                "signed in" to { whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, 1)) },
                "none set up" to { stubEnrollment(null) },
                "set up for another identity" to { stubEnrollment(ownEnrollment(identity = BOB)) },
                "not approved yet" to { stubEnrollment(ownEnrollment(appId = null)) },
                "restored and not read yet" to { stubEnrollment(ownEnrollment(isRestoredUnread = true)) },
                "without its store" to { whenever(store.exists).thenReturn(false) },
            )
            for ((name, change) in cases) {
                awaitsSession.value = true
                whenever(pubkyRepo.currentSignIn()).thenReturn(null)
                whenever(store.exists).thenReturn(true)
                stubEnrollment(ownEnrollment())
                change()
                clearInvocations(pubkyRepo)

                sut.start(DISPATCH_ORIGIN)

                verifyBlocking(pubkyRepo, times(1).description(name)) { ensureDispatchSession(eq(SECRET_KEY), any()) }
                assertNull(sut.nativeWallet, name)
            }
        }

    @Test
    fun `a wallet that opened before its session stays open until that is known to be of no use`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        var answer = Result.failure<Unit>(AppError(PubkyException.Transport("offline")))
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer { answer }
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)

        service.start(DISPATCH_ORIGIN)
        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }

        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, 1))
        service.start(DISPATCH_ORIGIN)
        assertSame(wallet, service.nativeWallet)
        assertTrue(service.awaitsSessionCheck)
        assertTrue(service.mayOpenLater.value)

        answer = Result.success(Unit)
        service.start(DISPATCH_ORIGIN)
        service.start(DISPATCH_ORIGIN)
        assertSame(wallet, service.nativeWallet)
        assertFalse(service.awaitsSessionCheck)
        assertFalse(service.mayOpenLater.value)
        verifyBlocking(pubkyRepo, times(2)) { ensureDispatchSession(eq(SECRET_KEY), any()) }
    }

    @Test
    fun `an app ring approved that opened at launch asks for the identity's session only without ring's own`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            stubRingIdentity()
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { awaitCancellation() }
            whenever(store.exists).thenReturn(true)
            stubEnrollment(ringEnrollment())
            service.runIfCurrent(wallet, isCurrent = true, openedWith = RING_KEY)

            service.start(DISPATCH_ORIGIN)
            assertFalse(service.awaitsSessionCheck)
            verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }

            service.shutdown()
            stubEnrollment(ringEnrollment().withoutRingSession())
            whenever(pubkyRepo.ensureDispatchSession(eq(RING_KEY), any()))
                .thenReturn(Result.failure(PubkyException.Identity("Pubky session rejected (HTTP 401)")))
            service.runIfCurrent(wallet, isCurrent = true, openedWith = RING_KEY)

            service.start(DISPATCH_ORIGIN)
            assertNull(service.nativeWallet)
        }

    @Test
    fun `a wallet that opened before its session closes once that is refused, and takes nothing back`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, 1))
        val refusals = listOf(
            PubkyException.Identity("Pubky session rejected (HTTP 401)"),
            PubkyException.AuthFailed("restore Pubky session (HTTP 401)"),
            PubkyException.Refused("denied"),
            PubkyException.InvalidCapabilities("scope"),
            PubkySessionIdentityError(),
        )
        for (refusal in refusals) {
            whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any()))
                .thenReturn(Result.failure(AppError(refusal)))
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { awaitCancellation() }
            service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)

            service.start(DISPATCH_ORIGIN)

            assertNull(service.nativeWallet, "$refusal")
            assertFalse(service.awaitsSessionCheck)
            verifyBlocking(wallet) { shutdown() }
            verifyBlocking(publicEndpoints, never()) { withdraw(wallet) }
        }
    }

    @Test
    fun `a wallet that opened before a sign-in with another pubky closes, and that one's start goes on`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("cc")
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(BOB, 1))
        whenever(pubkyRepo.ensureDispatchSession(eq("cc"), any())).thenReturn(Result.success(Unit))
        whenever(pubkyService.publicKeyFromSecret("cc")).thenAnswer { throw AppError("open") }
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)

        service.start(DISPATCH_ORIGIN)

        verifyBlocking(wallet) { shutdown() }
        assertNull(service.nativeWallet)
        verifyBlocking(pubkyRepo) { ensureDispatchSession(eq("cc"), any()) }
        verifyBlocking(pubkyService) { publicKeyFromSecret("cc") }
    }

    @Test
    fun `a sign-in with another pubky first ends the one before, until its own wallet can open`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        var key = SECRET_KEY
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenAnswer { key }
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, 1))
        whenever(pubkyRepo.ensureDispatchSession(any(), any())).thenReturn(Result.failure(AppError("offline")))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        whenever(wallet.shutdown()).doSuspendableAnswer { delay(5.seconds) }
        service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
        val ends = signInEnds(service)

        service.start(DISPATCH_ORIGIN)
        assertSame(wallet, service.nativeWallet)
        assertFalse(service.hasSignedOut)
        assertEquals(emptyList(), ends)

        key = "cc"
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(BOB, 1))
        val start = launch(start = CoroutineStart.UNDISPATCHED) { service.start(DISPATCH_ORIGIN) }
        runCurrent()
        assertEquals(listOf(true), ends)
        assertTrue(service.hasSignedOut)
        verify(requestNotifications).clear()
        assertFalse(start.isCompleted)

        start.join()
        assertNull(service.nativeWallet)
        assertFalse(service.hasSignedOut)
        assertEquals(listOf(true), ends)
    }

    /** Whether the sign-in counted as ended, each time its number moved on. */
    private fun TestScope.signInEnds(service: PaykitWalletService): List<Boolean> {
        val ends = mutableListOf<Boolean>()
        // Runs as the number moves on, before anything that follows.
        backgroundScope.launch(Executor { it.run() }.asCoroutineDispatcher()) {
            service.signInId.drop(1).collect { ends += service.hasSignedOut }
        }
        return ends
    }

    @Test
    fun `a sign-in with another pubky closes also the wallet an open under way still brings`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        whenever(store.exists).thenReturn(true)
        stubEnrollment(ownEnrollment())
        awaitsSession.value = true
        var key = SECRET_KEY
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenAnswer { key }
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        var isOpening = false
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).doSuspendableAnswer {
            // The start first asks whose wallet is installed, before it opens it.
            if (!isOpening) return@doSuspendableAnswer ALICE.also { isOpening = true }
            delay(5.seconds)
            service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
            throw AppError("open")
        }
        whenever(pubkyService.publicKeyFromSecret("cc")).thenAnswer { throw AppError("open") }
        val first = launch { service.start(DISPATCH_ORIGIN) }
        runCurrent()

        key = "cc"
        awaitsSession.value = false
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(BOB, 1))
        whenever(pubkyRepo.ensureDispatchSession(eq("cc"), any())).thenReturn(Result.success(Unit))
        service.start(DISPATCH_ORIGIN)

        first.join()
        verifyBlocking(wallet) { shutdown() }
        assertNull(service.nativeWallet)
        verifyBlocking(pubkyService) { publicKeyFromSecret("cc") }
    }

    @Test
    fun `what this phone kept of a pubky goes with its wallet when another one signed in`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("cc")
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(BOB, 1))
        whenever(pubkyRepo.ensureDispatchSession(eq("cc"), any())).thenReturn(Result.failure(AppError("offline")))
        val wallet = pausedWallet()
        service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
        runCurrent()
        assertTrue(service.isPaused.value)
        clearInvocations(reminders)

        service.start(DISPATCH_ORIGIN)

        assertFalse(service.isPaused.value)
        verifyNothingIsToldAround(wallet)
        verify(requests).forgetActions()
        verify(allowances).reset()
        verify(automaticPayments).reset()
        verifyBlocking(publicEndpoints) { forgetOffer() }
        verifyBlocking(publicEndpoints, never()) { withdraw(any()) }
    }

    @Test
    fun `the homeserver's session is waited for only while it is restored and the wallet is in use`() = test {
        val session = MutableStateFlow<String?>(null)
        whenever(pubkyService.dispatchSessionSecret(ALICE)).thenAnswer { session.value }
        isRestoringSession.value = true

        val restored = async { sut.restoredSession(ALICE, null) }
        runCurrent()
        assertFalse(restored.isCompleted)
        session.value = "session"
        isRestoringSession.value = false
        assertEquals("session", restored.await())

        // Offline, where the restore ended without one.
        session.value = null
        assertNull(sut.restoredSession(ALICE, null))

        isRestoringSession.value = true
        val left = async { sut.restoredSession(ALICE, null) }
        runCurrent()
        assertFalse(left.isCompleted)
        sut.isInUse = false
        assertNull(left.await())
    }

    @Test
    fun `the own session counts as none until it covers paykit's folders, and one from ring as it is`() = test {
        whenever(pubkyService.sessionSecret(ALICE)).thenReturn("own")

        assertNull(sut.restoredSession(ALICE, null))
        val approvedByRing = PaykitEnrollmentState.fresh(ALICE).withRingSession("ring")
        assertEquals("ring", sut.restoredSession(ALICE, approvedByRing))

        whenever(pubkyService.dispatchSessionSecret(ALICE)).thenReturn("own")
        assertEquals("own", sut.restoredSession(ALICE, null))
    }

    @Test
    fun `before the sign-in a wallet reads its lists and feed, and only then acts for the identity`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        publicKey.value = null
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        // What is sent has the lists read again too.
        whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }

        service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
        service.markContactsRead(service.openToken.value)
        runCurrent()

        verifyBlocking(requests) { showRead(wallet, hasEvents = false) }
        verifyBlocking(wallet, times(2)) { receive() }
        verifyBlocking(requests, never()) { afterReceive(wallet) }
        verifyBlocking(automaticPayments, never()) { follow() }
        verifyBlocking(automaticPayments, never()) { onReceived(any(), any()) }
        verifyBlocking(publicEndpoints, never()) { syncIfOwed(wallet) }
        verify(requests, never()).reloadNow()

        publicKey.value = ALICE
        runCurrent()

        verifyBlocking(requests) { afterReceive(wallet) }
        verifyBlocking(automaticPayments) { follow() }
        verifyBlocking(automaticPayments) { onReceived(eq(true), any()) }
        verifyBlocking(publicEndpoints) { syncIfOwed(wallet) }
        verify(requests).reloadNow()
        verify(requests, never()).notifyChanged()
    }

    @Test
    fun `what waits is sent at once before the sign-in too, after the lists are read`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        publicKey.value = null
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
        service.markContactsRead(service.openToken.value)

        runCurrent()

        inOrder(requests, wallet) {
            verifyBlocking(requests) { showRead(wallet, hasEvents = false) }
            verifyBlocking(requests) { readLists(wallet) }
            verifyBlocking(wallet) { flush() }
        }
        verifyBlocking(requests, never()) { afterReceive(wallet) }
    }

    @Test
    fun `a wallet that opened without a connection reads its feed and sends what waits once it is signed in`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            publicKey.value = null
            val wallet = mock<NativeWallet>()
            var isOnline = false
            stubReads(wallet) { if (isOnline) awaitCancellation() else throw IOException("offline") }
            service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
            advanceTimeBy(10.seconds)
            verifyBlocking(wallet, times(1)) { receive() }
            clearInvocations(wallet)

            isOnline = true
            publicKey.value = ALICE
            runCurrent()

            verifyBlocking(wallet) { receive() }
            verifyBlocking(wallet) { flush() }
        }

    @Test
    fun `an opened wallet's lists are read before its first read of the feed, but not for good`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque())
        val lists = CompletableDeferred<Unit>()
        whenever(requests.readLists(wallet)).doSuspendableAnswer { lists.await() }

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        verifyBlocking(requests, times(2)) { readLists(wallet) }
        verifyBlocking(wallet, never()) { receive() }

        advanceTimeBy(3.seconds)
        verifyBlocking(wallet) { receive() }
    }

    @Test
    fun `back in the app the feed is read at once, as the lists still show what they had`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque())
        whenever(requests.hasReadLists).thenReturn(true)
        whenever(requests.readLists(wallet)).doSuspendableAnswer { awaitCancellation() }

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()

        verifyBlocking(wallet) { receive() }
    }

    @Test
    fun `a received payment has the feed read at once, and many together share the read`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val report = report()
        stubReads(wallet) { report }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        clearInvocations(wallet)

        repeat(5) { nodeEvents.emit(Event.PaymentReceived(null, "hash$it", 1_000uL, emptyList())) }
        runCurrent()

        verifyBlocking(wallet) { receive() }
    }

    @Test
    fun `a confirmed payment has the feed read and followed at once`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val report = report()
        stubReads(wallet) { report }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        clearInvocations(wallet, requests)

        nodeEvents.emit(confirmedOnchain("txid"))
        runCurrent()

        verifyBlocking(wallet) { receive() }
        verifyBlocking(requests) { afterReceive(wallet) }
    }

    @Test
    fun `payments that confirm together share a read`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val report = report()
        stubReads(wallet) { report }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        clearInvocations(wallet)

        repeat(5) { nodeEvents.emit(confirmedOnchain("txid$it")) }
        runCurrent()

        verifyBlocking(wallet) { receive() }
    }

    @Test
    fun `payments that confirm during a read share the next one`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val report = report()
        val reading = CompletableDeferred<Unit>()
        stubReads(wallet) { report.also { reading.await() } }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()

        repeat(5) { nodeEvents.emit(confirmedOnchain("txid$it")) }
        runCurrent()
        verifyBlocking(wallet) { receive() }

        reading.complete(Unit)
        runCurrent()
        verifyBlocking(wallet, times(2)) { receive() }
    }

    @Test
    fun `a payment seen before its confirmation has no feed read`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val report = report()
        stubReads(wallet) { report }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        clearInvocations(wallet)

        nodeEvents.emit(Event.OnchainTransactionReceived("txid", onchainDetails))
        runCurrent()

        verifyBlocking(wallet, never()) { receive() }
    }

    private val onchainDetails = TransactionDetails(amountSats = 1_000L, inputs = emptyList(), outputs = emptyList())

    private fun confirmedOnchain(txid: String) = Event.OnchainTransactionConfirmed(
        txid = txid,
        blockHash = "block",
        blockHeight = 100u,
        confirmationTime = 0uL,
        details = onchainDetails,
    )

    /** An Allowance is about to pay while this is true. */
    private suspend fun stubAutomaticPayment() = MutableStateFlow(true).also { isFirst ->
        whenever(requests.isAutomaticPaymentFirst).thenAnswer { isFirst.value }
        whenever(requests.awaitAutomaticPayment()).doSuspendableAnswer {
            isFirst.first { !it }
            Unit
        }
        doAnswer { isFirst.value = false }.whenever(requests).endAutomaticPayment()
    }

    @Test
    fun `what can wait follows the payment an allowance is about to make, and the feed waits for nothing`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val isFirst = stubAutomaticPayment()
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report())))
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            service.runIfCurrent(wallet, isCurrent = true)

            advanceTimeBy(9.seconds)
            verifyBlocking(wallet, times(2)) { receive() }
            verifyBlocking(automaticPayments) { onReceived(eq(true), any()) }
            verifyBlocking(wallet, never()) { resumePayments() }
            verifyBlocking(wallet, never()) { updateHistory() }
            verifyBlocking(wallet, never()) { flush() }
            verifyBlocking(publicEndpoints, never()) { syncIfOwed(wallet) }

            isFirst.value = false
            advanceTimeBy(9.seconds)
            verifyBlocking(wallet) { resumePayments() }
            verifyBlocking(wallet, atLeastOnce()) { updateHistory() }
            verifyBlocking(wallet, atLeastOnce()) { flush() }
            verifyBlocking(publicEndpoints) { syncIfOwed(wallet) }
        }

    @Test
    fun `an allowance's payment has Paykit look up earlier ones at once, though the lists wait for it`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        stubAutomaticPayment()
        val wallet = mock<NativeWallet>()
        whenever(wallet.resumePayments()).thenReturn(emptyList())

        val lookUp = async { service.lookUpPayments(wallet) }
        runCurrent()

        assertNotNull(lookUp.await())
        verifyBlocking(wallet) { resumePayments() }
        whenever(wallet.resumePayments()).doSuspendableAnswer { throw WalletException.RetryLater(failure("transport")) }
        assertNull(service.lookUpPayments(wallet))
    }

    @Test
    fun `once an identity's lists end nothing waits for an allowance's payment any more`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val isFirst = stubAutomaticPayment()
        assertEquals(service.signInId.value, service.signedIn.first())

        service.endLists()

        assertFalse(isFirst.value)
        assertTrue(service.hasSignedOut)
        assertNull(service.signedIn.first())
    }

    @Test
    fun `what a change queues waits for an allowance's payment, unless the user made it`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        stubAutomaticPayment()
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        service.runIfCurrent(wallet, isCurrent = true)
        advanceTimeBy(3.seconds)
        verifyBlocking(wallet, never()) { flush() }

        service.onStoreChanged()
        advanceTimeBy(3.seconds)
        verifyBlocking(wallet, never()) { flush() }

        requests.endAutomaticPayment()
        service.onStoreChanged()
        advanceTimeBy(3.seconds)
        verifyBlocking(wallet, atLeastOnce()) { flush() }
    }

    @Test
    fun `whether an allowance may pay is known before anything follows a read, and again before the lists`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            val part = report(more = true, events = listOf(newsEvent()))
            val report = report()
            stubReads(wallet, ArrayDeque(listOf(part, report)))
            whenever(requests.hasReadLists).thenReturn(true)
            service.runIfCurrent(wallet, isCurrent = true)
            runCurrent()

            inOrder(automaticPayments, requests) {
                verify(automaticPayments).onArrived(part)
                verify(requests).onRead(wallet, part)
                verify(automaticPayments).onArrived(report)
                verify(requests).onRead(wallet, report)
                verifyBlocking(requests) { showRead(wallet, hasEvents = true) }
                verifyBlocking(automaticPayments) { onListed(follows = true) }
                verifyBlocking(requests) { readLists(wallet) }
            }
        }

    @Test
    fun `at launch the contacts are read before the first read of the feed, but not for good`() = feedTest {
        publicKey.value = null
        for (areRead in listOf(true, false)) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque())
            service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
            runCurrent()
            verifyBlocking(wallet, never()) { receive() }

            if (areRead) service.markContactsRead(service.openToken.value) else advanceTimeBy(3.seconds)
            runCurrent()
            verifyBlocking(wallet) { receive() }
            service.shutdown()
        }
    }

    // The first answer tells whose enrollment it is, the second one is the open's.
    private suspend fun stubKeyOwner(secretKey: String) {
        var asked = 0
        doSuspendableAnswer { if (asked++ == 0) ALICE else throw AppError("open") }
            .whenever(pubkyService).publicKeyFromSecret(secretKey)
    }

    private fun verifyOpened(secretKey: String) =
        verifyBlocking(pubkyService, times(2)) { publicKeyFromSecret(secretKey) }

    private fun ownEnrollment(
        identity: String = ALICE,
        appId: String? = "0102",
        isRestoredUnread: Boolean = false,
    ) = PaykitEnrollmentState(
        reference = "00",
        clientKey = "00",
        authSecret = "00",
        appId = appId,
        scopes = PaykitEnrollmentState.SCOPES,
        identity = identity,
        isRestoredUnread = isRestoredUnread,
    )

    @Test
    fun `the wallet stays closed until a pending wallet restore ended`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(true)

        sut.start(DISPATCH_ORIGIN)
        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }

        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)).thenReturn(false)
        sut.start(DISPATCH_ORIGIN)
        verifyBlocking(pubkyRepo) { ensureDispatchSession(eq(SECRET_KEY), any()) }
    }

    @Test
    fun `a pending restore that cannot be read keeps the wallet closed without failing`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name))
            .thenAnswer { throw AppError("unreadable") }

        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `the wallet stays closed while a wipe is pending or its intent cannot be read`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))
        var isReadable = true
        whenever(keychain.loadWipePending()).thenAnswer { if (isReadable) "{}" else throw AppError("unreadable") }

        sut.start(DISPATCH_ORIGIN)
        isReadable = false
        sut.start(DISPATCH_ORIGIN)

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
    }

    @Test
    fun `a start the app was left before or during opens nothing`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        var isSessionCurrent: Boolean? = null
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            sut.isInUse = false
            isSessionCurrent = it.getArgument<() -> Boolean>(1)()
            Result.success(Unit)
        }

        sut.start(DISPATCH_ORIGIN)
        assertEquals(false, isSessionCurrent)
        verify(keychain, never()).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)

        sut.start(DISPATCH_ORIGIN)
        verifyBlocking(pubkyRepo, times(1)) { ensureDispatchSession(any(), any()) }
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
        // Read by the wipe alone, to withdraw the public endpoints.
        verify(keychain, times(1)).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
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
    fun `a wallet that a sign-out overtakes while it is asked for a pause or a loss is shut down and never runs`() =
        feedTest {
            val ran = listOf("pause", "loss").filter { answer ->
                val service = createSut(StandardTestDispatcher(testScheduler))
                var isCurrent = true
                val wallet = openWallet()
                whenever(wallet.paused()).thenAnswer { null.also { if (answer == "pause") isCurrent = false } }
                whenever(wallet.accountLoss()).thenAnswer { null.also { if (answer == "loss") isCurrent = false } }
                var isClosed = false
                whenever(wallet.shutdown()).doSuspendableAnswer { isClosed = true }

                service.runIfCurrent(wallet, { isCurrent })

                assertFalse(isCurrent, answer)
                service.nativeWallet != null || !isClosed
            }
            assertEquals(emptyList(), ran)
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
    fun `a close waits, once the wallet is shut down, for what a payment by hand still reads`() = feedTest {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        val read = CompletableDeferred<Unit>()
        whenever(requests.awaitReadToPay()).doSuspendableAnswer { read.await() }
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        sut.runWallet(wallet)

        val close = launch { sut.shutdown() }
        runCurrent()
        val isClosedBefore = close.isCompleted
        read.complete(Unit)
        close.join()

        verifyBlocking(wallet) { shutdown() }
        assertFalse(isClosedBefore)
    }

    @Test
    fun `a start during a close waits for it and then opens, while one on a running wallet does nothing`() = feedTest {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        val withdrawn = CompletableDeferred<Unit>()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer {
            withdrawn.await()
        }
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        sut.runWallet(wallet)
        sut.start(DISPATCH_ORIGIN)
        val close = launch { sut.close() }
        runCurrent()

        val start = launch { sut.start(DISPATCH_ORIGIN) }
        runCurrent()
        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        withdrawn.complete(Unit)
        joinAll(close, start)

        verifyBlocking(wallet) { shutdown() }
        verifyBlocking(pubkyRepo) { ensureDispatchSession(eq(SECRET_KEY), any()) }
    }

    @Test
    fun `a wallet can open only with payments on, a dispatch and bitkit's own key, and a read error fails`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)

        assertFalse(sut.canOpen(paymentsAvailable = false, dispatchOrigin = DISPATCH_ORIGIN))
        assertFalse(sut.canOpen(paymentsAvailable = true, dispatchOrigin = null))
        assertTrue(sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))

        isPaykitSwitchOn.value = false
        assertFalse(sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
        isPaykitSwitchOn.value = true

        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name))
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name) }
        assertFailsWith<KeychainError> { sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN) }
    }

    @Test
    fun `a wallet is expected while one can open, and none after a sign-out though the key goes last`() = test {
        val sut = createSut(testDispatcher)
        suspend fun isExpected() = sut.isWalletExpected(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN)
        assertFalse(isExpected())
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        assertTrue(isExpected())
        assertFalse(sut.isWalletExpected(paymentsAvailable = false, dispatchOrigin = DISPATCH_ORIGIN))

        for (end in listOf<suspend () -> Unit>({ sut.signOut() }, { sut.leave(ALICE) }, { sut.wipe() })) {
            var wasExpected = true
            whenever(requests.onReset()).doAnswer {
                launch(start = CoroutineStart.UNDISPATCHED) { wasExpected = isExpected() }
                Unit
            }
            end()

            assertFalse(wasExpected, "The lists reload as the wallet closes")
            assertFalse(isExpected())

            sut.start(DISPATCH_ORIGIN)
            assertTrue(isExpected(), "The next sign-in's wallet is")
        }

        sut.shutdown()
        assertTrue(isExpected(), "One that only closed opens again")
    }

    @Test
    fun `the wallet of a Ring identity can open once its app is installed here`() = test {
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
    fun `the signer's key is here while ring shares it, before any app is installed and never with payments off`() =
        test {
            stubRingIdentity()
            assertFalse(sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
            assertTrue(sut.hasSignerKey(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
            assertFalse(sut.hasSignerKey(paymentsAvailable = false, dispatchOrigin = DISPATCH_ORIGIN))
            assertFalse(sut.hasSignerKey(paymentsAvailable = true, dispatchOrigin = null))
            isPaykitSwitchOn.value = false
            assertFalse(sut.hasSignerKey(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
            isPaykitSwitchOn.value = true

            whenever(sharedPubkyClient.ringCredential(RING_PUBKY))
                .thenReturn(Result.failure(AppError("not installed")))
            assertFalse(sut.hasSignerKey(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
        }

    @Test
    fun `ring's key may still come unless ring doesn't have the pubky, and never with payments off`() = test {
        stubRingIdentity()
        whenever(sharedPubkyClient.ringCredential(RING_PUBKY)).thenReturn(Result.failure(AppError("no answer")))
        val answers = listOf(
            Result.success(persistentListOf(RING_PUBKY)) to true,
            Result.failure<ImmutableList<String>>(AppError("no answer")) to true,
            Result.success(persistentListOf<String>()) to false,
            Result.failure<ImmutableList<String>>(RingUnavailableError()) to false,
        )
        for ((listed, mayCome) in answers) {
            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(listed)
            assertEquals(mayCome, sut.mayGetRingKey(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
        }

        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        assertFalse(sut.mayGetRingKey(paymentsAvailable = false, dispatchOrigin = DISPATCH_ORIGIN))
        assertFalse(sut.mayGetRingKey(paymentsAvailable = true, dispatchOrigin = null))
        isPaykitSwitchOn.value = false
        assertFalse(sut.mayGetRingKey(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
    }

    @Test
    fun `the signer's key of bitkit's own identity is here, and one that can't be read counts as none`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        assertTrue(sut.hasSignerKey(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))

        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name))
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name) }
        assertFalse(sut.hasSignerKey(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
    }

    @Test
    fun `with Paykit turned off neither the app nor a wake opens the wallet`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        isPaykitSwitchOn.value = false

        sut.start(DISPATCH_ORIGIN)
        val requests = sut.openForWake { error("The wallet was opened") }

        assertNull(requests)
        assertNull(sut.nativeWallet)
        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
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
    fun `a payment one wallet prepares is not sent once that wallet closes, and the next wallet pays again`() = test {
        val journal = stubInvoice()
        var prepare: suspend () -> Unit = {}
        var sends = 0
        whenever(rails.payLightning(any(), any(), anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            prepare()
            it.getArgument<(PaykitLightningSubmission) -> Unit>(BEFORE_SUBMIT)(
                PaykitLightningSubmission(LightningRail.Ldk),
            )
            sends++
            throw PaykitRailNotSent("no route")
        }
        val admitted = sut.paymentMethod()
        runningWallet()

        prepare = { sut.shutdown() }
        assertEquals(MethodOutcome.Failed, admitted.pay(payment("first")))
        assertEquals(0, sends)

        prepare = {}
        assertFailsWith<MethodException.NotSubmitted> { admitted.pay(payment("second")) }
        assertNull(journal.attempt("second"))
        assertEquals(0, sends)
        assertEquals(MethodOutcome.Failed, sut.paymentMethod().pay(payment("third")))
        assertEquals(1, sends)
    }

    @Test
    fun `a wallet that closed counts as closed also once it opened again`() = test {
        runningWallet()
        val isOpen = sut.openCheck()
        assertTrue(isOpen())

        sut.shutdown()
        assertFalse(isOpen())

        runningWallet()
        assertFalse(isOpen())
        assertTrue(sut.openCheck().invoke())
    }

    @Test
    fun `an open wallet sends nothing while it isn't in use, also what it prepared before`() = test {
        val journal = stubInvoice()
        var prepare: () -> Unit = {}
        var sends = 0
        fun send(check: () -> Unit): Nothing {
            prepare()
            check()
            sends++
            throw PaykitRailNotSent("refused")
        }
        whenever(rails.payLightning(any(), any(), anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            val beforeSubmit = it.getArgument<(PaykitLightningSubmission) -> Unit>(BEFORE_SUBMIT)
            send { beforeSubmit(PaykitLightningSubmission(LightningRail.Ldk)) }
        }
        whenever(
            rails.sendOnchain(
                any(), any(), any(), any(), anyOrNull(), any(), any(), any(), anyOrNull(), anyOrNull(), any(), any(),
                any(), any(),
            )
        ).doSuspendableAnswer { send(it.getArgument(BEFORE_ONCHAIN_SUBMIT)) }
        val spending = spendingPlan()
        val savings = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, 1_000uL, satsPerVbyte = 1u)
        val method = sut.paymentMethod()
        val wallet = runningWallet()

        val payments = mapOf("lightning" to (spending to ::payment), "savings" to (savings to ::onchainPayment))
        for ((id, planned) in payments) {
            val (plan, pay) = planned
            whenever(rails.stagedPlan()).thenReturn(plan.reviewedFor(pay("")))
            sends = 0

            prepare = { sut.isInUse = false }
            assertEquals(MethodOutcome.Failed, method.pay(pay("$id 1")), id)
            assertEquals(PaykitMethodAttempt.State.FAILED, journal.attempt("$id 1")?.state, id)

            prepare = {}
            assertFailsWith<MethodException.NotSubmitted>(id) { method.pay(pay("$id 2")) }
            assertNull(journal.attempt("$id 2"), id)
            assertEquals(0, sends, id)

            sut.isInUse = true
            method.pay(pay("$id 3"))
            assertEquals(1, sends, id)
        }
        assertSame(wallet, sut.nativeWallet)
    }

    @Test
    fun `a payment by hand sends nothing once the feed brings its request's cancellation while it is prepared`() =
        feedTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val wallet = mock<NativeWallet>().also { it.stubFromLists() }
            val plans = PaykitPaymentPlans()
            val requests = requestsOf(wallet, plans, dispatcher)
            val service = createSut(dispatcher, requests = requests)
            val news = Channel<Unit>(Channel.UNLIMITED)
            val open = request(BOB_BYTES, OneTimeRequestStatus.OPEN)
            stubLists(wallet, open)
            val report = report()
            stubReads(wallet) { report }
            whenever(wallet.feedWait(any())).doSuspendableAnswer {
                news.receive()
                FeedWake.READY
            }
            service.runIfCurrent(wallet, isCurrent = true)
            runCurrent()

            val prepared = CompletableDeferred<Unit>()
            val steps = mutableListOf<String>()
            whenever(rails.isNodeRunning()).thenReturn(true)
            whenever(rails.hasPaid(any())).thenReturn(false)
            whenever(rails.stagedPlan()).thenAnswer { plans.current }
            whenever(rails.began(any(), any())).thenAnswer { plans.began(it.getArgument(0), it.getArgument(1)) }
            whenever(
                rails.sendOnchain(
                    any(), any(), any(), any(), anyOrNull(), any(), any(), any(), anyOrNull(), anyOrNull(), any(),
                    any(), any(), any(),
                )
            ).doSuspendableAnswer {
                steps += "prepares"
                prepared.await()
                it.getArgument<() -> Unit>(BEFORE_ONCHAIN_SUBMIT)()
                steps += "sent"
                "txid"
            }
            val shown = shown(open.id)
            val payment = onchainPayment("attempt").copy(
                payer = ALICE_BYTES,
                payee = BOB_BYTES,
                amount = shown.amount,
                paymentReference = shown.paymentReference,
            )
            val method = service.paymentMethod()
            whenever(wallet.payRequest(any(), any())).doSuspendableAnswer {
                method.pay(payment)
                PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Failed("attempt", "message")), emptyList())
            }
            val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.ONCHAIN, amountSats = 5uL, satsPerVbyte = 1u)
            val destination = PaykitDestination("0a", payment.endpoint, payment.payload, "0b", payment.amount)
            backgroundScope.launch { requests.pay(shown, plan, destination) { true } }
            runCurrent()
            assertEquals(listOf("prepares"), steps)

            stubLists(wallet, request(BOB_BYTES, OneTimeRequestStatus.CANCELLED))
            news.send(Unit)
            runCurrent()
            prepared.complete(Unit)
            runCurrent()

            assertEquals(listOf("prepares"), steps)
            val failure = requests.journal.attempt("attempt")?.failure
            assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, failure)
        }

    private fun cancelledSubscription() = RecurringRequest(
        id = RequestId(BOB_BYTES, ByteArray(32) { 9 }),
        record = ByteArray(8) { 7 },
        amount = PaykitBitcoin.amount(5uL),
        paymentReference = "Gym",
        label = null,
        proposalExpiresAtMs = null,
        createdAtMs = 0uL,
        acceptanceCreatedAtMs = 0uL,
        periodDeadlineS = null,
        acceptedEndpointIdentifiers = null,
        conversion = null,
        metadataJson = null,
        status = RecurringRequestStatus.CANCELLED,
        stopReason = null,
        stoppedBy = null,
        held = null,
        manualOnly = true,
        divergent = false,
        receipt = null,
        recurrence = SubscriptionFrequency.DAILY.recurrence(0L),
        destination = RequestDestination.Any,
        perPeriodEndpoints = false,
        periods = emptyList(),
    )

    private suspend fun stubLists(wallet: NativeWallet, request: OneTimeRequest) {
        whenever(wallet.requests()).thenReturn(requestList(request))
        whenever(wallet.request(any())).thenReturn(request)
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList())
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(wallet.keptPeer(any())).thenReturn(KeptPeer.KEPT)
    }

    /** The requests of [wallet] themselves, for what they and the feed do together. */
    private fun requestsOf(wallet: NativeWallet, plans: PaykitPaymentPlans, ioDispatcher: CoroutineDispatcher) =
        PaykitWalletRequests(
            wallet = { wallet },
            orders = PaykitJsonFile(
                File(folder.root, "orders.json"),
                ListSerializer(PaykitSentRequest.serializer()),
            ) { emptyList() },
            journal = attempts(),
            ledger = PaykitJsonFile(
                File(folder.root, "outcomes.json"),
                MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
            ) { emptyMap() },
            walletBackup = walletBackup,
            plans = plans,
            effects = { null },
            usdtAddress = { "" },
            orderPayments = mock(),
            receipts = receipts,
            rails = { rails },
            ioDispatcher = ioDispatcher,
        )

    private fun attempts() = PaykitMethodJournal(
        PaykitJsonFile(File(folder.root, "attempts.json"), ListSerializer(PaykitMethodAttempt.serializer())) {
            emptyList()
        },
    )

    @Test
    fun `the contact of a received usdt payment is kept for the profile paid, also while the wallet closes`() = test {
        val kept = contactsOnceChecked { it.shutdown() }

        assertEquals(mapOf(ALICE_BYTES.toHex() to mapOf("0xab:17" to BOB)), kept)
    }

    @Test
    fun `no contact of a received usdt payment is kept once the profile paid left the phone`() = test {
        for (next in listOf(null, CAROL)) {
            var enrolled: String? = ALICE

            val kept = contactsOnceChecked({ enrolled }) { enrolled = next }

            assertEquals(emptyMap(), kept, "$next")
        }
    }

    @Test
    fun `an updated wallet refuses a usdt transfer that v0 1 recorded, and a new one confirms it`() = test {
        whenever(requests.journal).thenReturn(mock())
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { true }
        val records = mutableMapOf<String, String>()
        val legacyBackup = PaykitLegacyBackupStore(memoryKeychain(records), json)
        val usdt = mock<PaykitUsdtRail>()
        whenever(usdt.ownAddress()).thenReturn("0xown")
        whenever(usdt.verify(any(), any(), any())).thenReturn(PaykitUsdtVerified("0xAB:17", "0xOWN", 1uL, 9L))

        val method = createSut(testDispatcher, legacyBackup = legacyBackup).paymentMethod(usdt)

        assertEquals(9_000uL, method.verify(usdtProof()))

        fun receipt(logIndex: Int) = """{"paymentId":"42161:0x${"cd".repeat(32)}:$logIndex"}"""
        records[Keychain.Key.PAYKIT_USDT_PAYMENTS.name] = """{"receipts":[${receipt(2)}]}"""
        assertEquals(9_000uL, method.verify(usdtProof()))

        records[Keychain.Key.PAYKIT_USDT_PAYMENTS.name] = """{"receipts":[${receipt(1)}]}"""
        assertNull(method.verify(usdtProof()))
    }

    /** The contacts kept after Bob's payment to Alice was checked. [meanwhile] runs before the server answers. */
    private suspend fun contactsOnceChecked(
        enrolled: () -> String? = { ALICE },
        meanwhile: suspend (PaykitWalletService) -> Unit,
    ): Map<String, Map<String, String>> {
        whenever(requests.journal).thenReturn(mock())
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { true }
        val usdt = mock<PaykitUsdtRail>()
        val file = PaykitJsonFile(folder.newFile().apply { delete() }, PaykitUsdtContacts.serializer) { emptyMap() }
        val contacts = PaykitUsdtContacts(file, enrolled)
        val service = createSut(testDispatcher, usdtContacts = contacts)
        whenever(usdt.ownAddress()).thenReturn("0xown")
        whenever(usdt.verify(any(), any(), any())).doSuspendableAnswer {
            meanwhile(service)
            PaykitUsdtVerified("0xAB:17", "0xOWN", 1uL, 9L)
        }
        assertEquals(9_000uL, service.paymentMethod(usdt).verify(usdtProof()))
        return contacts.backup()
    }

    private fun usdtProof() = MethodProof(
        BOB_BYTES,
        ALICE_BYTES,
        PaykitUsdtProfile.IDENTIFIER,
        null,
        PaykitUsdtProfile.amount(1uL),
        PaidFor.UNREQUESTED,
        "attempt",
        PaykitUsdtProfile.Proof("42161", "0x" + "cd".repeat(32), "1", "0x" + "ab".repeat(65)).json,
    )

    /** An invoice that the spending balance can pay, see [payment]. Returns the journal of the payments. */
    private suspend fun stubInvoice(): PaykitMethodJournal {
        val journal = attempts()
        whenever(requests.journal).thenReturn(journal)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        whenever(rails.isNodeRunning()).thenReturn(true)
        whenever(rails.stagedPlan()).thenReturn(spendingPlan())
        whenever(rails.paymentHash("bolt11")).thenReturn("aa".repeat(32))
        return journal
    }

    private fun spendingPlan() = spendingPlan(1_000uL, onchainFeeCapSats = null)
        .reviewedFor(payment(""))

    private fun PaykitPaymentPlan.reviewedFor(payment: MethodPayment) = copy(
        payee = ALICE,
        destination = PaykitDestination("app", payment.endpoint, payment.payload, "hash", payment.amount),
    )

    private fun payment(attemptId: String) = MethodPayment(
        BOB_BYTES,
        ALICE_BYTES,
        PaykitBitcoin.LIGHTNING_BOLT11,
        "bolt11",
        PaykitBitcoin.amount(1_000uL),
        attemptId,
        null,
        userStarted = true,
    )

    private fun onchainPayment(attemptId: String) = MethodPayment(
        BOB_BYTES,
        ALICE_BYTES,
        checkNotNull(PaykitBitcoin.onchainIdentifier(ADDRESS)),
        ADDRESS,
        PaykitBitcoin.amount(1_000uL),
        attemptId,
        null,
        userStarted = true,
    )

    @Test
    fun `the payment lists are withdrawn also when the ended sign-in closes the wallet before sign-out`() = feedTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service = createSut(dispatcher)
        val signIn = MutableStateFlow<PubkySignIn?>(PubkySignIn(ALICE, 1))
        whenever(pubkyRepo.signIn).thenReturn(signIn)
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        val lightningRepo = mock<LightningRepo> {
            on { lightningState } doReturn node
            on { monitoredTypesVersion } doReturn MutableStateFlow(0L)
            on { isRecoveryMode } doReturn MutableStateFlow(false)
        }
        val connectivityRepo = mock<ConnectivityRepo> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
        }
        val wipeCoordinator = mock<WipeCoordinator> { on { state } doReturn MutableStateFlow(WipeState.Idle) }
        whenever(backedUpRecords.signerIdMerges).thenReturn(MutableStateFlow(0))
        val starter = PaykitWalletStarter(
            { lightningRepo },
            { pubkyRepo },
            { connectivityRepo },
            { service },
            { mock<PrivatePaykitAddressReservationRepo>() },
            { mock<RingSignInRepo>() },
            { mock<PaykitAppsRepo>() },
            { wipeCoordinator },
            { settingsStore },
            { backedUpRecords },
            { mock<BackupRepo>() },
            { walletBackup },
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
        verify(contactLists, never()).removingAll(any(), any(), any())
        verify(wallet, never()).queueLists(argThat { any { it is ListCall.Withdraw } })
    }

    @Test
    fun `a sign-out waits only shortly for the payment lists to be withdrawn`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer { awaitCancellation() }

        service.runWallet(wallet)
        val start = testScheduler.currentTime
        val signOut = async { service.signOut() }
        runCurrent()
        // Nothing of the identity is told while that takes.
        verify(requestNotifications, times(2)).clear()
        verify(reminders, times(2)).removeAll()
        signOut.await()

        assertEquals(3.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        verify(contactLists).withdrawAll(wallet)
        // A server that is silent isn't asked for more, so that stays for the next sign-in.
        verify(pushRegistration, never()).unregister(any())
        verifyNothingIsToldAround(wallet)
    }

    /** What the app told of the identity goes before the wallet closes, and what came meanwhile right after. */
    private suspend fun verifyNothingIsToldAround(wallet: NativeWallet) =
        inOrder(reminders, requestNotifications, wallet) {
            verify(reminders).removeAll()
            verify(requestNotifications).clear()
            verify(wallet).shutdown()
            verify(reminders).removeAll()
            verify(requestNotifications).clear()
        }

    @Test
    fun `a sign-out empties the lists at once, however long the wallet takes to close`() = feedTest {
        val ends = listOf<suspend (PaykitWalletService) -> Unit>({ it.signOut() }, { it.wipe() }, { it.leave(ALICE) })
        whenever(publicEndpoints.withdraw(any())).doSuspendableAnswer { delay(90.seconds) }
        for (end in ends) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { awaitCancellation() }
            whenever(wallet.shutdown()).doSuspendableAnswer { delay(90.seconds) }
            service.runWallet(wallet)
            runCurrent()
            assertSame(wallet, service.listedWallet)
            clearInvocations(requests, allowances)
            val signInEnds = signInEnds(service)

            val ended = launch(start = CoroutineStart.UNDISPATCHED) { end(service) }
            runCurrent()

            assertEquals(listOf(true), signInEnds)
            assertNull(service.listedWallet)
            verify(requests).forgetActions()
            verify(requests, atLeastOnce()).onStoreReplaced()
            verify(requests, atLeastOnce()).notifyChanged()
            verify(allowances, atLeastOnce()).reload()
            assertFalse(ended.isCompleted)
            ended.join()
        }
    }

    @Test
    fun `the lists end before the sign-out closes the wallet, which its last backup needs`() = test {
        val wallet = runningWallet()
        clearInvocations(requests, allowances)

        sut.endLists()

        assertNull(sut.listedWallet)
        verify(requests).onStoreReplaced()
        verify(requests).notifyChanged()
        verify(allowances).reload()
        // Nor does a notice stay visible until then.
        verify(reminders).removeAll()
        verify(requestNotifications).clear()
        assertSame(wallet, sut.nativeWallet)
        verify(wallet, never()).shutdown()
    }

    @Test
    fun `payments of 3_2 stay off the list while the wallet of a sign-out is open for its last backup`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val storeVersion = MutableStateFlow(0L)
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        whenever(requests.storeVersion).thenReturn(storeVersion)
        whenever(requests.changes).thenReturn(changes)
        whenever(requests.paying).thenReturn(MutableStateFlow(emptySet()))
        whenever(requests.onStoreReplaced()).thenAnswer { storeVersion.value++ }
        whenever(requests.notifyChanged()).thenAnswer { changes.tryEmit(Unit) }
        whenever(requests.isWalletExpected()).doSuspendableAnswer { service.isWalletExpected() }
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (service.listedWallet == null) throw PaykitWalletClosedError()
            emptyList()
        }
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            if (service.listedWallet == null) throw PaykitWalletClosedError()
            emptyList()
        }
        whenever(requests.sentForLists()).thenReturn(PaykitSentRead(emptyList(), atMs = 0L))
        whenever(allowances.changes).thenReturn(MutableSharedFlow())
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.namedContacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.contactsLoadVersion).thenReturn(MutableStateFlow(0L))
        val payment = LegacyPaykitPayment("pubkypayee", "5", "usd", 1L, LegacyPaykitPayment.Kind.PAID)
        val lateRead = CompletableDeferred<Unit>()
        var reads = 0
        whenever(pubkyRepo.legacyPayments()).doSuspendableAnswer {
            if (++reads == 2) lateRead.await()
            mapOf("old" to payment)
        }
        val wallet = runningWallet(service) { whenever(it.identity()).thenReturn(ByteArray(32) { 7 }) }
        val list = PaymentRequestsViewModel(mock(), requests, allowances, service, pubkyRepo, Clock.System)
        runCurrent()
        assertEquals(listOf("old"), list.uiState.value.items.map { it.key })

        service.endLists()
        runCurrent()
        assertTrue(list.uiState.value.items.isEmpty())
        lateRead.complete(Unit)
        runCurrent()

        assertEquals(2, reads)
        assertSame(wallet, service.nativeWallet)
        assertTrue(list.uiState.value.items.isEmpty())
    }

    @Test
    fun `a sign-out empties the lists also while something else still holds the wallet`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        whenever(publicEndpoints.withdraw(any())).doSuspendableAnswer { delay(10.seconds) }
        service.runWallet(wallet)
        // It holds the wallet for as long as it takes.
        val deletion = launch { service.withdrawPublicEndpoints() }
        runCurrent()
        clearInvocations(requests)

        val signOut = launch { service.signOut() }
        runCurrent()

        verify(requests).onStoreReplaced()
        // A payment that ends meanwhile is still written down.
        assertSame(wallet, service.nativeWallet)
        deletion.join()
        signOut.join()
    }

    @Test
    fun `a sign-out waits only shortly to hear whether another phone goes on with the wallet`() = feedTest {
        val opened = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        opened.runWallet(wallet)
        runCurrent()
        whenever(wallet.paused()).doSuspendableAnswer {
            delay(90.seconds)
            null
        }
        var start = testScheduler.currentTime

        opened.signOut()

        assertEquals(1.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        verify(wallet).shutdown()

        val closed = createSut(StandardTestDispatcher(testScheduler))
        val installed = installedWallet(closed)
        var isAskedAgain = false
        whenever(installed.paused()).doSuspendableAnswer {
            if (isAskedAgain) delay(90.seconds)
            null
        }
        whenever(publicEndpoints.withdraw(installed)).doSuspendableAnswer { isAskedAgain = true }
        start = testScheduler.currentTime

        closed.signOut()

        assertEquals(1.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        verify(installed).shutdown()
    }

    @Test
    fun `a sign-out sends the withdrawn lists, but closes the wallet in a few seconds`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer { delay(2.seconds) }
        service.runWallet(wallet)
        runCurrent()
        // It tries every contact, and one of them can't be reached.
        whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }
        clearInvocations(wallet)
        val start = testScheduler.currentTime

        service.signOut()

        assertEquals(3.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        val order = inOrder(contactLists, wallet)
        order.verify(contactLists).withdrawAll(wallet)
        order.verify(wallet, times(1)).flush()
        order.verify(wallet).shutdown()
    }

    @Test
    fun `a sign-out keeps what it sent when it gives up on a contact who can't be reached`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        service.runWallet(wallet)
        runCurrent()
        whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }
        var follows = 0
        whenever(requests.followDeliveries(wallet)).doSuspendableAnswer {
            // As a call of the wallet, which a cancelled caller can't make.
            currentCoroutineContext().ensureActive()
            follows++
            false
        }

        service.signOut()

        assertTrue(follows > 0)
        verifyBlocking(wallet) { shutdown() }
    }

    @Test
    fun `a sign-out and a profile deletion send what still waits, also with no list to withdraw`() = feedTest {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val ends = listOf<Pair<suspend (PaykitWalletService) -> Unit, suspend (NativeWallet) -> Unit>>(
            Pair({ it.signOut() }, { it.shutdown() }),
            Pair({ it.leave(ALICE) }, { it.leaveDispatch(any()) }),
        )
        for ((end, closes) in ends) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report())))
            whenever(wallet.leaveDispatch(any())).thenReturn(LeaveOutcome.LEFT)
            service.runWallet(wallet)
            runCurrent()
            clearInvocations(wallet)

            end(service)

            inOrder(wallet, requests) {
                // As the proof of a payment made just before.
                verifyBlocking(wallet, times(1)) { flush() }
                // The backup and the next open tell what went out.
                verifyBlocking(requests) { followDeliveries(wallet) }
                verifyBlocking(wallet) { closes(this) }
            }
        }
    }

    @Test
    fun `a wallet opened for a withdrawal alone counts as open while it sends what waits`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = installedWallet(service)
        val seen = mutableListOf<Boolean>()
        whenever(wallet.flush()).doSuspendableAnswer {
            seen += service.isOpen(wallet)
            // An order is written without a wallet only while none is open.
            seen += service.isOpen(null)
        }
        assertFalse(service.isOpen(wallet))

        service.signOut()

        assertEquals(listOf(true, false), seen)
        assertFalse(service.isOpen(wallet))
        assertTrue(service.isOpen(null))
    }

    @Test
    fun `a sign-out gives a running approval and the withdrawals the same seconds, then takes the store`() = feedTest {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer { awaitCancellation() }
        whenever(publicEndpoints.withdraw(any())).doSuspendableAnswer { awaitCancellation() }
        val revoke = mock<() -> Unit>()
        service.runWallet(wallet)
        service.openSigningWallet = PaykitSigningWallet(mock(), ALICE, 0, revoke)
        val approval = launch { service.withSigner { awaitCancellation() } }
        runCurrent()
        val start = testScheduler.currentTime

        service.signOut()

        assertEquals(3.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        // The withdrawals write to that store too, and so does the wallet until it is shut down.
        val order = inOrder(contactLists, publicEndpoints, wallet, revoke)
        order.verify(contactLists).withdrawAll(wallet)
        order.verify(publicEndpoints).withdraw(wallet)
        order.verify(wallet).shutdown()
        order.verify(revoke).invoke()
        approval.cancel()
    }

    @Test
    fun `a wipe leaves one withdrawal without an answer at most and waits for the wallet to close`() = feedTest {
        whenever(keychain.loadWipePending()).thenReturn("{}")
        var silent = ""
        suspend fun answer(call: String) = if (call == silent) awaitCancellation() else Unit
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer { answer("lists") }
        whenever(publicEndpoints.withdraw(any())).doSuspendableAnswer { answer("endpoints") }
        whenever(pushRegistration.unregister(any())).doSuspendableAnswer { answer("pushes") }
        val calls = listOf("endpoints", "lists", "pushes")
        for (index in calls.indices) {
            silent = calls[index]
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = runningWallet(service) {
                whenever(it.shutdown()).doSuspendableAnswer { delay(40.seconds) }
            }
            runCurrent()
            clearInvocations(wallet)
            val start = testScheduler.currentTime

            val close = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { service.closeForWipe(withdraws = true) }
            }
            advanceTimeBy(5.seconds)

            verify(publicEndpoints).withdraw(wallet)
            verify(contactLists, times(if (index >= 1) 1 else 0)).withdrawAll(wallet)
            // Also when the push relay gives no answer, what the lists kept was sent before.
            verify(wallet, times(if (index >= 2) 1 else 0)).flush()
            verify(pushRegistration, times(if (index >= 2) 1 else 0)).unregister(wallet)
            verify(wallet).shutdown()
            assertTrue(close.await().isSuccess)
            assertEquals(43.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
            verify(wallet, never()).leaveDispatch(any())
        }
    }

    @Test
    fun `lists that use up all their time leave the endpoints of a wipe taken down`() = feedTest {
        whenever(keychain.loadWipePending()).thenReturn("{}")
        var isTakenDown = false
        whenever(publicEndpoints.withdraw(any())).doSuspendableAnswer {
            delay(2_900.milliseconds)
            isTakenDown = true
        }
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer { awaitCancellation() }
        val service = createSut(StandardTestDispatcher(testScheduler))
        // As slow as the wipe allows all along.
        val wallet = runningWallet(service) {
            whenever(it.shutdown()).doSuspendableAnswer { delay(40.seconds) }
        }
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            delay(4_900.milliseconds)
            FeedWake.QUIET
        }
        runCurrent()
        clearInvocations(wallet)
        val start = testScheduler.currentTime

        service.closeForWipe(withdraws = true)

        assertEquals(50_800, testScheduler.currentTime - start)
        assertTrue(isTakenDown)
        verify(contactLists).withdrawAll(wallet)
        verify(wallet, never()).flush()
        verify(wallet).shutdown()
    }

    @Test
    fun `a withdrawal that fails holds up no other one of a wipe`() = feedTest {
        whenever(contactLists.withdrawAll(any())).thenAnswer { throw WalletException.RetryLater(failure("transport")) }
        whenever(publicEndpoints.withdraw(any())).thenAnswer { throw WalletException.RetryLater(failure("transport")) }
        whenever(pushRegistration.unregister(any())).thenAnswer { throw AppError("offline") }
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service)
        runCurrent()
        clearInvocations(wallet)

        service.closeForWipe(withdraws = true)

        inOrder(contactLists, publicEndpoints, pushRegistration, wallet) {
            verify(publicEndpoints).withdraw(wallet)
            verify(contactLists).withdrawAll(wallet)
            verify(wallet).flush()
            verify(pushRegistration).unregister(wallet)
            verify(wallet).shutdown()
        }
    }

    @Test
    fun `a wipe that isn't saved yet withdraws nothing without a sign of life of the server`() = feedTest {
        val closes = listOf<suspend (PaykitWalletService) -> Unit>(
            { it.close(isForWipe = true) },
            { it.closeForWipe(withdraws = true) },
        )
        for (close in closes) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = runningWallet(service)
            whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
            whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
            val installed = installedWallet(service)
            runCurrent()
            val start = testScheduler.currentTime

            close(service)
            service.closeForWipe(withdraws = true)

            assertEquals(5.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
            verify(wallet).shutdown()
            verify(installed, never()).feedWait(any())
        }
        verify(contactLists, never()).withdrawAll(any())
        verify(publicEndpoints, never()).withdraw(any())
        verify(pushRegistration, never()).unregister(any())
    }

    @Test
    fun `a sign-out still withdraws after a wipe gate that came down without a wipe`() = feedTest {
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service)
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        val installed = installedWallet(service)
        runCurrent()
        service.close(isForWipe = true)
        verify(contactLists, never()).withdrawAll(any())

        service.signOut()

        verify(contactLists).withdrawAll(installed)
        verify(publicEndpoints).withdraw(installed)
    }

    @Test
    fun `a wipe still withdraws after a wipe gate that came down without a wipe`() = feedTest {
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service)
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        val installed = installedWallet(service)
        runCurrent()
        service.close(isForWipe = true)
        verify(contactLists, never()).withdrawAll(any())

        service.onWipeGateDown()
        service.closeForWipe(withdraws = true)

        verify(publicEndpoints).withdraw(installed)
        verify(contactLists).withdrawAll(installed)
    }

    @Test
    fun `a wipe still withdraws after a wipe gate that came down before its close had its turn`() = feedTest {
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        val service = createSut(StandardTestDispatcher(testScheduler))
        runningWallet(service) {
            whenever(it.shutdown()).doSuspendableAnswer { delay(10.seconds) }
        }
        val installed = installedWallet(service)
        var isSilent = true
        whenever(installed.feedWait(any())).doSuspendableAnswer {
            if (isSilent) awaitCancellation() else FeedWake.QUIET
        }
        runCurrent()
        val ends = listOf<suspend () -> Unit>(
            { service.shutdown() },
            { service.close(isForWipe = true) },
            { service.onWipeGateDown() },
        ).map { end -> launch { end() }.also { runCurrent() } }
        ends.joinAll()
        verify(installed).feedWait(0u)
        verify(publicEndpoints, never()).withdraw(any())

        isSilent = false
        service.closeForWipe(withdraws = true)

        verify(publicEndpoints).withdraw(installed)
        verify(contactLists).withdrawAll(installed)
    }

    @Test
    fun `a wipe whose first try gave up before its turn still withdraws once`() = feedTest {
        whenever(keychain.loadWipePending()).thenReturn("{}")
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        val service = createSut(StandardTestDispatcher(testScheduler))
        runningWallet(service) {
            whenever(it.shutdown()).doSuspendableAnswer { delay(70.seconds) }
        }
        val installed = installedWallet(service)
        runCurrent()
        val shutdown = launch { service.shutdown() }
        runCurrent()

        assertFailsWith<WipeDrainTimeout> { service.closeForWipe(withdraws = true) }
        verify(publicEndpoints, never()).withdraw(any())
        service.closeForWipe(withdraws = false)

        verify(publicEndpoints).withdraw(installed)
        verify(contactLists).withdrawAll(installed)
        shutdown.join()
    }

    @Test
    fun `a wipe still withdraws where its gate closed before the session was restored`() = test {
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        val service = createSut(testDispatcher)
        val installed = installedWallet(service, ownSession = null)

        service.close(isForWipe = true)
        verify(contactLists, never()).withdrawAll(any())

        whenever(pubkyService.sessionSecret(ALICE)).thenReturn("own")
        whenever(keychain.loadWipePending()).thenReturn("{}")
        service.closeForWipe(withdraws = true)

        inOrder(contactLists, installed) {
            verify(contactLists).withdrawAll(installed)
            verify(installed).shutdown()
        }
    }

    @Test
    fun `a wipe withdraws nothing without a sign of life of the server`() = feedTest {
        whenever(keychain.loadWipePending()).thenReturn("{}")
        val silent: suspend () -> FeedWake = { awaitCancellation() }
        val refused: suspend () -> FeedWake = { throw WalletException.Closed() }
        for ((answer, seconds) in listOf(silent to 5, refused to 0)) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = runningWallet(service)
            whenever(wallet.feedWait(any())).doSuspendableAnswer { answer() }
            runCurrent()
            clearInvocations(wallet)
            val start = testScheduler.currentTime

            service.closeForWipe(withdraws = true)

            assertEquals(seconds.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
            inOrder(wallet) {
                verify(wallet).paused()
                verify(wallet).feedWait(0u)
                verify(wallet).shutdown()
            }
            verify(wallet, never()).flush()
        }
        verify(contactLists, never()).withdrawAll(any())
        verify(publicEndpoints, never()).withdraw(any())
        verify(pushRegistration, never()).unregister(any())
    }

    @Test
    fun `a wipe asks for no sign of life while another call holds the wallet`() = feedTest {
        whenever(keychain.loadWipePending()).thenReturn("{}")
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service)
        runCurrent()
        clearInvocations(wallet)
        whenever(wallet.paused()).doSuspendableAnswer { awaitCancellation() }

        service.closeForWipe(withdraws = true)

        verify(wallet, never()).feedWait(any())
        verify(contactLists, never()).withdrawAll(any())
        verify(wallet).shutdown()
    }

    @Test
    fun `a wipe withdraws once and opens no wallet to do so again`() = test {
        whenever(keychain.loadWipePending()).thenReturn("{}")
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        val service = createSut(testDispatcher)
        val installed = installedWallet(service)
        val wallet = runningWallet(service)

        // The wipe gate closes the wallet too.
        service.close(isForWipe = true)
        service.closeForWipe(withdraws = true)
        service.closeForWipe(withdraws = false)
        service.wipe()

        inOrder(contactLists, publicEndpoints, wallet) {
            verify(publicEndpoints).withdraw(wallet)
            verify(contactLists).withdrawAll(wallet)
            verify(wallet).flush()
            verify(wallet).shutdown()
        }
        verify(contactLists, never()).withdrawAll(installed)
        verify(installed, never()).shutdown()
    }

    @Test
    fun `a wipe that goes on after a restart opens no wallet to withdraw`() = test {
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        for (isPending in listOf(true, false)) {
            whenever(keychain.loadWipePending()).thenReturn(if (isPending) "{}" else null)
            val service = createSut(testDispatcher)
            val installed = installedWallet(service)

            service.closeForWipe(withdraws = false)

            verify(contactLists, never()).withdrawAll(any())
            verify(installed, never()).shutdown()
        }
    }

    @Test
    fun `a wipe fails when the wallet doesn't close in time, and the next try waits for the same close`() = feedTest {
        whenever(keychain.loadWipePending()).thenReturn("{}")
        val released = CompletableDeferred<Unit>()
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service) { whenever(it.shutdown()).doSuspendableAnswer { released.await() } }

        assertFailsWith<WipeDrainTimeout> { service.closeForWipe(withdraws = true) }
        val retry = launch { service.closeForWipe(withdraws = false) }
        runCurrent()
        assertFalse(retry.isCompleted)
        released.complete(Unit)
        retry.join()

        assertFalse(retry.isCancelled)
        verify(contactLists).withdrawAll(any())
        verify(wallet).shutdown()
        verify(store, never()).wipe()
    }

    @Test
    fun `lists still held withdraw through the installed wallet once the public endpoints are down`() = test {
        whenever(publicEndpoints.isTakenDown).thenReturn(true)
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        val ends = listOf<suspend (PaykitWalletService) -> Unit>(
            { it.closeForWipe(withdraws = true) },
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
    fun `a sign-out after a return that failed to reopen withdraws through the installed wallet`() = test {
        val service = createSut(testDispatcher)
        val closed = runningWallet(service)
        val installed = installedWallet(service)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))
        service.shutdown()
        service.start(DISPATCH_ORIGIN)
        verify(pubkyRepo).ensureDispatchSession(eq(SECRET_KEY), any())
        assertNull(service.nativeWallet)

        service.signOut()

        verify(contactLists, never()).withdrawAll(closed)
        verify(contactLists).withdrawAll(installed)
        verify(publicEndpoints).withdraw(installed)
        verify(installed).shutdown()
    }

    @Test
    fun `the lists an installed wallet withdrew are forgotten`() = test {
        lateinit var service: PaykitWalletService
        val lists = keptLists(givenBy = "0102") { service }
        service = createSut(testDispatcher, lists)
        val wallet = installedWallet(service)
        whenever(wallet.queueLists(withdrawing(ALICE))).thenReturn(listOf(ListAnswer(ALICE_BYTES, null, null)))
        assertTrue(lists.hasListsToWithdraw("0102"))

        service.signOut()

        verify(wallet).queueLists(withdrawing(ALICE))
        lists.reload()
        assertFalse(lists.hasListsToWithdraw("0102"))
    }

    @Test
    fun `no wallet opens for the lists of an app removed before`() = test {
        whenever(publicEndpoints.isTakenDown).thenReturn(true)
        lateinit var service: PaykitWalletService
        service = createSut(testDispatcher, keptLists(givenBy = "09") { service })
        val wallet = installedWallet(service)

        service.signOut()

        verify(wallet, never()).queueLists(argThat { any { it is ListCall.Withdraw } })
        verify(wallet, never()).shutdown()
    }

    @Test
    fun `no wallet opens for the lists without a session to withdraw with, or at a plain close`() = test {
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        val service = createSut(testDispatcher)
        val wallet = installedWallet(service, ownSession = null)

        service.signOut()
        whenever(pubkyService.sessionSecret(ALICE)).thenReturn("own")
        service.shutdown()

        verify(contactLists, never()).withdrawAll(any())
        verify(wallet, never()).shutdown()
    }

    @Test
    fun `a payment still open at a sign-out resumes once the same identity is back`() = feedTest {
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
    fun `no backup waits for a wallet that a sign-out closed, but for one that opens again`() = test {
        runningWallet()
        sut.shutdown()
        verify(storeBackups, never()).forgetReads()

        runningWallet()
        sut.close()
        verify(storeBackups, atLeastOnce()).forgetReads()
    }

    @Test
    fun `a read that ends after the close leaves no store to back up`() = feedTest {
        val backups = PaykitStoreBackups(
            storeBackupStore,
            PaykitStoreBackups.sentFile(File(folder.newFolder(), "backed-up.json")),
            memoryKeychain(),
            StandardTestDispatcher(testScheduler),
        )
        val service = createSut(StandardTestDispatcher(testScheduler), storeBackups = backups)
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        service.runWallet(wallet)
        runCurrent()
        assertTrue(backups.isReady.value)
        val wasReady = mutableListOf<Boolean>()
        whenever(requests.awaitReadToPay()).doSuspendableAnswer {
            wasReady += backups.isReady.value
            backups.onRead(wallet, report())
            wasReady += backups.isReady.value
        }

        service.close()

        assertEquals(listOf(false, true), wasReady)
        assertFalse(backups.isReady.value)
    }

    @Test
    fun `a wipe stops the wallet and deletes its store`() = test {
        val wallet = runningWallet()

        sut.wipe()

        verifyBlocking(wallet) { shutdown() }
        verify(store).wipe()
        verify(storeBackups, atLeastOnce()).forgetReads()
        verify(contactLists).reload()
        verify(requests).forgetPayments()
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a profile deletion leaves the dispatch once and deletes the store, but the backup only once it left`() = test {
        val answers = listOf<Pair<() -> LeaveOutcome, LeaveOutcome>>(
            { LeaveOutcome.LEFT } to LeaveOutcome.LEFT,
            { LeaveOutcome.TAKEN_OVER } to LeaveOutcome.TAKEN_OVER,
            { LeaveOutcome.PENDING } to LeaveOutcome.PENDING,
            { throw WalletException.Storage(StorageException.Unavailable()) } to LeaveOutcome.PENDING,
        )
        for ((answer, outcome) in answers) {
            val hasLeft = outcome == LeaveOutcome.LEFT
            // Nothing told this phone before that another one goes on with the wallet, and so with its requests.
            val isTakenOver = outcome == LeaveOutcome.TAKEN_OVER
            clearInvocations(requests, store, storeBackups, keychain, allowances)
            stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
            val wallet = runningWallet { whenever(it.leaveDispatch(any())).thenAnswer { answer() } }

            sut.leave(ALICE)

            inOrder(requests, backedUpRecords, keychain, contactLists, wallet, store, storeBackups) {
                verifyBlocking(backedUpRecords) { keep() }
                verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_ENROLLMENT.name) }
                verifyBlocking(contactLists) { withdrawAll(wallet) }
                verifyBlocking(wallet) { leaveDispatch(5_000uL) }
                if (!isTakenOver) {
                    // The backup doesn't say which app sent one, and the same pubky can sign in again. A payer can
                    // still pay what went out while the app may not have left.
                    verify(requests).onAppRemoved("0102", wallet = null, endsUnknown = true, endsSent = hasLeft)
                    verifyBlocking(backedUpRecords) { keep(ALICE_BYTES) }
                }
                // While this phone still knows how far it has read.
                if (hasLeft) verifyBlocking(storeBackups) { remove(ALICE_BYTES, byteArrayOf(1, 2)) }
                // While this phone still knows what it stored.
                if (!isTakenOver) verifyBlocking(storeBackups) { onProfileDeleted("0102") }
                verify(store).delete()
            }
            if (isTakenOver) {
                verify(requests, never()).onAppRemoved(any(), anyOrNull(), any(), any())
                verifyBlocking(storeBackups, never()) { onProfileDeleted(anyOrNull()) }
            }
            // Another phone may need it while the app didn't leave.
            if (!hasLeft) verifyBlocking(storeBackups, never()) { remove(any(), any()) }
            assertFalse(sut.isPaused.value)
            // A leave closes the wallet itself.
            verifyBlocking(wallet, never()) { shutdown() }
            verify(allowances).reset()
            assertNull(sut.nativeWallet)
        }
    }

    @Test
    fun `with no wallet open a profile deletion leaves the dispatch, also with nothing to withdraw`() = test {
        whenever(publicEndpoints.isTakenDown).thenReturn(true)
        // Without a homeserver session there is nothing to withdraw with either.
        for ((session, answer) in listOf(
            "own" to LeaveOutcome.LEFT,
            null to LeaveOutcome.LEFT,
            "own" to LeaveOutcome.PENDING,
        )) {
            clearInvocations(store, storeBackups)
            val service = createSut(testDispatcher)
            val wallet = installedWallet(service, ownSession = session)
            whenever(wallet.leaveDispatch(any())).thenReturn(answer)

            service.leave(ALICE)

            inOrder(wallet, store, storeBackups) {
                verifyBlocking(wallet, atLeastOnce()) { paused() }
                verifyBlocking(wallet) { leaveDispatch(5_000uL) }
                if (answer == LeaveOutcome.LEFT) {
                    verifyBlocking(storeBackups) { remove(ALICE_BYTES, byteArrayOf(1, 2)) }
                }
                verify(store).delete()
            }
            if (answer != LeaveOutcome.LEFT) verifyBlocking(storeBackups, never()) { remove(any(), any()) }
            assertNull(service.nativeWallet)
        }
    }

    @Test
    fun `a profile deletion leaves the open requests to another phone that goes on with the wallet`() = test {
        // Known from the store, or only once the wallet that opens for it is told to leave.
        val answers = listOf(
            WalletPause(1uL, 2uL) to LeaveOutcome.LEFT,
            null to LeaveOutcome.TAKEN_OVER,
            null to LeaveOutcome.PENDING,
        )
        for ((pause, outcome) in answers) {
            val service = createSut(testDispatcher)
            val wallet = installedWallet(service)
            whenever(wallet.paused()).thenReturn(pause)
            whenever(wallet.leaveDispatch(any())).thenReturn(outcome)
            clearInvocations(requests, backedUpRecords)

            service.leave(ALICE)

            verifyBlocking(backedUpRecords) { keep() }
            verifyBlocking(storeBackups, times(if (outcome == LeaveOutcome.PENDING) 1 else 0)) {
                onProfileDeleted("0102")
            }
            if (outcome == LeaveOutcome.PENDING) {
                verify(requests).onAppRemoved("0102", wallet = null, endsUnknown = true, endsSent = false)
                verifyBlocking(backedUpRecords) { keep(ALICE_BYTES) }
            } else {
                verify(requests, never()).onAppRemoved(any(), anyOrNull(), any(), any())
                verifyBlocking(backedUpRecords, never()) { keep(ALICE_BYTES) }
            }
        }
    }

    @Test
    fun `a pubky made again here gets a new app, but goes on with another phone's, and after a wipe`() = feedTest {
        val another = PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 3uL, byteArrayOf(6))
        val cases = listOf(Triple("its own", OWN_COPY, false), Triple("another phone's", another, false)) +
            Triple("its own after a wipe", OWN_COPY, true)
        whenever(store.delete()).thenAnswer { whenever(store.exists).thenReturn(false) }
        whenever(keychain.delete(Keychain.Key.PAYKIT_ENROLLMENT.name)).doSuspendableAnswer { keepEnrollment(null) }
        for ((name, stored, isWiped) in cases) {
            val noted = mutableMapOf<String, String>()
            val backups = PaykitStoreBackups(
                storeBackupStore,
                PaykitStoreBackups.sentFile(File(folder.newFolder(), "backed-up.json")),
                memoryKeychain(noted),
                StandardTestDispatcher(testScheduler),
            )
            val service = createSut(StandardTestDispatcher(testScheduler), storeBackups = backups)
            installUnreadable()
            whenever(storeBackupStore.save(any(), any())).thenReturn(true)
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report(sequence = 2uL))))
            whenever(wallet.identity()).thenReturn(ALICE_BYTES)
            whenever(wallet.backup()).thenReturn(OWN_COPY.data)
            whenever(wallet.leaveDispatch(any())).thenReturn(LeaveOutcome.PENDING)
            service.runWallet(wallet)
            runCurrent()
            backups.upload()

            service.leave(ALICE)
            if (isWiped) noted.clear()
            whenever(storeBackupStore.load(any())).thenReturn(stored)
            val restored = mock<NativeWallet>().also { stubReads(it, ArrayDeque(listOf(report()))) }
            val enrolled = openWallet()
            withHost(onLoad = { error("Its store is gone") }, { restored }, enrolled) { _, _ ->
                assertNull(service.tryStart(DISPATCH_ORIGIN), name)
            }

            val isNew = stored == OWN_COPY && !isWiped
            assertSame(if (isNew) enrolled else restored, service.nativeWallet, name)
            assertEquals(if (isNew) "0304" else "0102", savedEnrollment()?.appId, name)
            if (!isNew) {
                // One restored here is this phone's own app from then on.
                whenever(restored.leaveDispatch(any())).thenReturn(LeaveOutcome.PENDING)
                service.leave(ALICE)
                val next = openWallet()
                withHost(onLoad = { error("Its store is gone") }, enrolled = next) { _, _ ->
                    assertNull(service.tryStart(DISPATCH_ORIGIN), name)
                }
                assertSame(next, service.nativeWallet, name)
            }
            service.shutdown()
        }
    }

    @Test
    fun `an identity's app comes back after the deletion of the one that signed in with ring after it`() = feedTest {
        val keys = mutableMapOf<String, String>()
        val backups = PaykitStoreBackups(
            storeBackupStore,
            PaykitStoreBackups.sentFile(File(folder.newFolder(), "backed-up.json")),
            memoryKeychain(keys),
            StandardTestDispatcher(testScheduler),
        )
        // The one before signed out, so its store is still here.
        backups.onRestored(OWN_COPY)
        stubRingIdentity()
        whenever(store.exists).thenReturn(true)
        whenever(store.hasFiles).thenReturn(true)
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(true)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        keepEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, BOB))
        whenever(keychain.delete(Keychain.Key.PAYKIT_ENROLLMENT.name)).doSuspendableAnswer { keepEnrollment(null) }
        stubRingSignIn(sessionSecret = "new_session")
        val service = createSut(StandardTestDispatcher(testScheduler), storeBackups = backups)
        val approved = openWallet()
        whenever(approved.leaveDispatch(any())).thenReturn(LeaveOutcome.LEFT)
        withHost(onLoad = { error("It isn't the one that signed in") }, enrolled = approved) { _, _ ->
            assertNull(service.tryStart(DISPATCH_ORIGIN))
        }
        assertSame(approved, service.nativeWallet)
        assertEquals("0304", savedEnrollment()?.appId)
        verify(store, never()).delete()

        service.leave(ALICE)

        verify(store).delete()
        assertFalse(backups.isOfDeletedProfile(OWN_COPY))
    }

    @Test
    fun `an approval newer than the enrolled app is installed first, once it is known to stand`() = feedTest {
        stubRingIdentity()
        whenever(store.exists).thenReturn(true)
        whenever(store.hasFiles).thenReturn(true)
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        keepEnrollment(ringEnrollment())
        stubRingSignIn(sessionSecret = "new_session")
        val old = openWallet()
        val approved = openWallet()

        // Not known to stand yet: the enrolled app goes on.
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(null)
        val service = createSut(StandardTestDispatcher(testScheduler))
        withHost(onLoad = { old }, enrolled = approved) { _, _ -> assertNull(service.tryStart(DISPATCH_ORIGIN)) }
        assertSame(old, service.nativeWallet)
        assertEquals("0102", savedEnrollment()?.appId)

        // Nor does it cut off a payment that has no answer yet, also one that began while the approval was read.
        var isPaying = false
        stubInvoice()
        val method = service.paymentMethod()
        var late: Result<MethodOutcome>? = null
        whenever(requests.closeUnlessPaying(any())).thenAnswer {
            if (isPaying) return@thenAnswer false
            it.getArgument<() -> Unit>(0)()
            // From then on, though the wallet has yet to close.
            assertSame(old, service.nativeWallet)
            late = runBlocking { runCatching { method.pay(payment("late")) } }
            true
        }
        val signIn = keychain.loadString(Keychain.Key.PAYKIT_RING_SIGN_IN.name)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_RING_SIGN_IN.name))
            .thenAnswer { signIn.also { isPaying = true } }
        service.closeForApproval(RING_PUBKY)
        assertTrue(isPaying)
        assertSame(old, service.nativeWallet)
        stubRingSignIn(sessionSecret = "new_session")
        isPaying = false
        service.closeForApproval(RING_PUBKY)
        assertNull(service.nativeWallet)
        assertTrue(late?.exceptionOrNull() is MethodException.NotSubmitted, "$late")

        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(true)
        withHost(onLoad = { old }, enrolled = approved) { _, _ -> assertNull(service.tryStart(DISPATCH_ORIGIN)) }

        assertSame(approved, service.nativeWallet)
        assertEquals("0304", savedEnrollment()?.appId)
        assertEquals("0102", savedEnrollment()?.removedAppId)
        assertEquals(true, savedEnrollment()?.isRemovalUnconfirmed, "What it sent can still be paid")
        verify(requests).onAppRemoved("0102", wallet = null, endsSent = false)
        verify(store, never()).delete()
    }

    @Test
    fun `an approval that comes while the wallet opens looks for a payment only once it is open`() = feedTest {
        stubRingIdentity()
        whenever(store.exists).thenReturn(true)
        whenever(store.hasFiles).thenReturn(true)
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        keepEnrollment(ringEnrollment())
        stubRingSignIn(sessionSecret = "new_session")
        // Not known to stand yet, so the enrolled app opens.
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(null)
        val old = openWallet()
        val service = createSut(StandardTestDispatcher(testScheduler))
        val askedWith = mutableListOf<NativeWallet?>()
        // A payment began as soon as it was open.
        whenever(requests.closeUnlessPaying(any())).thenAnswer {
            askedWith += service.nativeWallet
            false
        }
        val loaded = CompletableDeferred<NativeWallet>()
        withHost(onLoad = { old }) { host, _ ->
            whenever(host.load(any())).doSuspendableAnswer { loaded.await() }
            val opening = async { service.tryStart(DISPATCH_ORIGIN) }
            runCurrent()
            val closing = async { service.closeForApproval(RING_PUBKY) }
            runCurrent()
            assertFalse(closing.isCompleted)
            loaded.complete(old)
            assertNull(opening.await())
            closing.await()
        }

        assertEquals(listOf<NativeWallet?>(old), askedWith)
        assertSame(old, service.nativeWallet)
    }

    @Test
    fun `a pubky another phone signs for goes on with that phone's app once its copy is there`() = feedTest {
        val service = unenrolledPhone()
        val restored = mock<NativeWallet>().also { stubReads(it, ArrayDeque(listOf(report()))) }
        withHost(onLoad = { error("Nothing to load") }, onRestore = { restored }) { host, enrollment ->
            stubApproval(host, enrollment) { throw WalletException.NotSigner() }
            // Only the one of the deleted profile's app is stored, which this phone leaves out.
            whenever(storeBackupStore.load(any())).thenReturn(OWN_COPY)
            whenever(storeBackups.isOfDeletedProfile(OWN_COPY)).thenReturn(true)
            repeat(2) {
                assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
                assertNull(savedEnrollment())
            }
            verifyBlocking(host, never()) { restore(any(), any()) }

            val another = PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 3uL, byteArrayOf(6))
            whenever(storeBackupStore.load(any())).thenReturn(another)
            whenever(host.restore(any(), any())).thenAnswer {
                assertFalse(store.hasFiles, "Nothing of the refused enrollment is left")
                restored
            }
            assertNull(service.tryStart(DISPATCH_ORIGIN))
        }

        assertSame(restored, service.nativeWallet)
        assertEquals("0102", savedEnrollment()?.appId)
        service.shutdown()
    }

    @Test
    fun `an enrollment without an answer goes on until it is refused`() = feedTest {
        val service = unenrolledPhone()
        withHost(onLoad = { error("Nothing to load") }) { host, enrollment ->
            var answer: Exception = AppError("offline")
            stubApproval(host, enrollment) { throw answer }
            service.tryStart(DISPATCH_ORIGIN)
            val reference = assertNotNull(savedEnrollment()).reference

            val unanswered = listOf(
                WalletException.OutcomeUnknown(failure("transport_no_answer")),
                WalletException.SignerRestoreRequired(),
                WalletException.EnrollmentConflict(),
            )
            for (error in unanswered) {
                answer = error
                service.tryStart(DISPATCH_ORIGIN)
                assertEquals(reference, savedEnrollment()?.reference, "$error")
            }

            answer = WalletException.NotSigner()
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
            assertNull(savedEnrollment())
        }
    }

    @Test
    fun `a refused enrollment that is still there at the next start ends then`() = feedTest {
        var isKept = true
        val service = unenrolledPhone { !isKept }
        val restored = mock<NativeWallet>().also { stubReads(it, ArrayDeque(listOf(report()))) }
        withHost(onLoad = { error("Nothing to load") }, onRestore = { restored }) { host, enrollment ->
            stubApproval(host, enrollment) { throw WalletException.NotSigner() }
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
            assertNotNull(savedEnrollment())

            isKept = false
            whenever(storeBackupStore.load(any())).thenReturn(OWN_COPY)
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
            assertNull(savedEnrollment())

            assertNull(service.tryStart(DISPATCH_ORIGIN))
        }

        assertSame(restored, service.nativeWallet)
        service.shutdown()
    }

    @Test
    fun `a refused enrollment stays where a removed app came before it or Ring has the key`() = feedTest {
        val removed = PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE).removed()
        val service = unenrolledPhone()
        withHost(onLoad = { error("Nothing to load") }) { host, enrollment ->
            stubApproval(host, enrollment) { throw WalletException.NotSigner() }
            for (earlier in listOf(removed, removed.replaced())) {
                val state = PaykitEnrollmentState.fresh(ALICE).after(earlier)
                keepEnrollment(state)
                assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
                assertEquals(state.reference, savedEnrollment()?.reference)
            }

            keepEnrollment(null)
            stubRingIdentity()
            whenever(pubkyRepo.ensureDispatchSession(eq(RING_KEY), any())).thenReturn(Result.success(Unit))
            whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
            assertEquals(OtherSigner.RING, service.tryStart(DISPATCH_ORIGIN))
            assertEquals(true, savedEnrollment()?.isSignedElsewhere)
        }
    }

    @Test
    fun `ring manages a pubky made in bitkit once another signer has it and ring here holds it itself`() = feedTest {
        val service = unenrolledPhone()
        val shared = Result.success(persistentListOf(BOB.removePrefix("pubky"), RING_PUBKY))
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(shared)
        assertNull(service.ringManagedPubky(), "Nobody said who signs")

        withHost(onLoad = { error("Nothing to load") }) { host, enrollment ->
            var answer: Exception = WalletException.NotSigner()
            stubApproval(host, enrollment) { throw answer }
            // The signer this wallet saved can come back.
            whenever(host.restoreOwnSigner(any(), any())).doSuspendableAnswer {
                throw WalletException.SignerRestoreRequired()
            }
            for (unsaid in listOf(AppError("offline"), WalletException.SignerRestoreRequired())) {
                walletBackup.update { it.withSignerId(ALICE_BYTES, byteArrayOf(5)) }
                answer = unsaid
                assertFalse(service.start(DISPATCH_ORIGIN), "$unsaid")
                assertNull(service.ringManagedPubky(), "$unsaid")
            }

            // Another phone's Bitkit signs, and Ring here has only the reference to the pubky, or isn't there.
            answer = WalletException.NotSigner()
            val unshared = listOf(
                Result.success(persistentListOf(BOB.removePrefix("pubky"))),
                Result.failure(AppError("Ring provider unavailable")),
            )
            for (others in unshared) {
                whenever(sharedPubkyClient.listRingIdentities()).thenReturn(others)
                assertFalse(service.start(DISPATCH_ORIGIN))
                assertNull(service.ringManagedPubky())
                assertFalse(service.needsRingApproval())
            }

            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(shared)
            assertEquals(RING_PUBKY, service.ringManagedPubky())
            assertTrue(service.needsRingApproval())
            assertTrue(service.start(DISPATCH_ORIGIN))
        }

        assertNull(service.ringPubky())
        service.signOut()
        assertNull(service.ringManagedPubky(), "Of the sign-in that ended")
    }

    @Test
    fun `ring's approval is asked for after a second removal too, whatever the start fails with`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val failures = listOf(AppError("offline"), WalletException.OutcomeUnknown(failure("transport_no_answer")))
        for (failure in failures) {
            val service = unenrolledPhone()
            keepEnrollment(ringEnrollment().removed().withoutRingSession())
            withHost(onLoad = { error("Nothing to load") }) { host, enrollment ->
                stubApproval(host, enrollment) { throw failure }

                service.start(DISPATCH_ORIGIN)

                assertTrue(service.needsRingApproval(), "$failure")
            }
            service.shutdown()
        }
    }

    @Test
    fun `that ring manages a pubky made in bitkit is known after a restart, for as long as ring has it`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        keepEnrollment(ownEnrollment().removed())
        withHost(onLoad = { error("Nothing to load") }) { host, enrollment ->
            stubApproval(host, enrollment) { throw WalletException.NotSigner() }
            assertTrue(service.start(DISPATCH_ORIGIN))
        }

        val restarted = createSut(StandardTestDispatcher(testScheduler))
        assertEquals(RING_PUBKY, restarted.ringManagedPubky())
        assertTrue(restarted.needsRingApproval())

        for (gone in listOf(Result.success(persistentListOf<String>()), Result.failure(AppError("Ring is gone")))) {
            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(gone)
            assertNull(restarted.ringManagedPubky())
            assertFalse(restarted.needsRingApproval())
        }
    }

    @Test
    fun `an enrollment says that another one signs until this phone does`() = feedTest {
        val host = mock<WalletHost>()
        val (service, _) = losingWallet(host) { awaitCancellation() }
        keepEnrollment(ownEnrollment())

        for (periodicWork in listOf(WalletException.NotSigner(), null)) {
            whenever(host.resumeAppApprovals(any(), any()))
                .thenReturn(ResumedAppApprovals(ByteArray(16), emptyList(), periodicWork))
            service.withSigner { it.resumeAppApprovals() }

            assertEquals(periodicWork != null, savedEnrollment()?.isSignedElsewhere)
        }
    }

    @Test
    fun `that another one signs is known after a restart without an enrollment too, until this phone does`() =
        feedTest {
            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
            val host = mock<WalletHost>()
            val (service, _) = losingWallet(host) { awaitCancellation() }
            for (periodicWork in listOf(WalletException.NotSigner(), null)) {
                whenever(host.resumeAppApprovals(any(), any()))
                    .thenReturn(ResumedAppApprovals(ByteArray(16), emptyList(), periodicWork))
                service.withSigner { it.resumeAppApprovals() }

                val restarted = createSut(StandardTestDispatcher(testScheduler))
                assertEquals(RING_PUBKY.takeIf { periodicWork != null }, restarted.ringManagedPubky())
            }
        }

    @Test
    fun `who manages a pubky is known after a restart also where bitkit's first enrollment was refused`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        withHost(onLoad = { error("Nothing to load") }) { host, enrolling ->
            stubApproval(host, enrolling) { throw WalletException.NotSigner() }
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
            assertNull(savedEnrollment())

            val restarted = createSut(StandardTestDispatcher(testScheduler))
            assertEquals(RING_PUBKY, restarted.ringManagedPubky())
            assertTrue(restarted.needsRingApproval())
            restarted.noteSessionRefused(ALICE, restarted.wipes)

            assertRefusedAfterRestarts("a refusal without an enrollment")
            assertNull(savedEnrollment(), "The next start still looks for the app of another phone's copy")

            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.failure(RingUnavailableError()))
            assertNull(createSut(StandardTestDispatcher(testScheduler)).ringManagedPubky(), "Ring is gone")
        }
    }

    @Test
    fun `a note that can't be cleared stops nothing that has happened`() = test {
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, Json)
        val refused = ownEnrollment().sessionRefused()
        val note = Json.encodeToString(PaykitRingNote(ALICE, isSignedElsewhere = true, isSessionRefused = true))
        whenever(keychain.upsertString(eq(RING_NOTE), any())).thenAnswer { throw KeychainError.FailedToSave(RING_NOTE) }
        whenever(keychain.delete(RING_NOTE)).thenAnswer { throw KeychainError.FailedToDelete(RING_NOTE) }
        // Stubbing calls what was stubbed before, which forgets the note.
        ringNote = note

        stateStore.forgetOtherSigner(ALICE)
        for (end in listOf(stateStore::forgetSessionRefused, stateStore::onSignedOut)) {
            keepEnrollment(refused)

            end()

            assertEquals(false, savedEnrollment()?.isSessionRefused)
        }
        assertEquals(note, ringNote)
    }

    @Test
    fun `a dropped enrollment of the signed-in pubky leaves in the note what it knew`() = test {
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, Json)
        whenever(keychain.delete(Keychain.Key.PAYKIT_ENROLLMENT.name)).doSuspendableAnswer { keepEnrollment(null) }
        val refused = ownEnrollment().sessionRefused()

        keepEnrollment(refused)
        whenever(keychain.upsertString(eq(RING_NOTE), any())).thenAnswer { throw KeychainError.FailedToSave(RING_NOTE) }
        assertFailsWith<KeychainError> { stateStore.drop(ALICE) }
        assertEquals(true, savedEnrollment()?.isSessionRefused, "It stays while the note can't keep it")

        whenever(keychain.upsertString(eq(RING_NOTE), any())).thenAnswer { ringNote = it.getArgument(1) }
        stateStore.drop(ALICE)
        assertNull(savedEnrollment())
        assertEquals(
            PaykitRingNote(ALICE, isSignedElsewhere = true, isSessionRefused = true),
            ringNote?.let { Json.decodeFromString<PaykitRingNote>(it) },
        )

        // Neither one that Bitkit signs for itself, nor one of another pubky, says anything.
        ringNote = null
        for (quiet in listOf(ownEnrollment(), ownEnrollment(BOB).sessionRefused())) {
            keepEnrollment(quiet)
            stateStore.drop(ALICE)
            assertNull(savedEnrollment())
            assertNull(ringNote)
        }
    }

    @Test
    fun `that ring manages a pubky stays known when the app it approved is dropped after a new sign-in`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val approved = ownEnrollment().withRingSession("ring_session")
        val otherScopes = PaykitEnrollmentState("00", "00", "00", "0102", "pay", ALICE, "ring_session")
        for ((app, hasStore) in listOf(otherScopes to true, approved to false)) {
            val service = unenrolledPhone()
            keepEnrollment(app)
            whenever(store.exists).thenReturn(hasStore)
            service.signOut()
            assertNull(ringNote)
            assertEquals(RING_PUBKY, service.ringManagedPubky())

            assertNull(service.resumableEnrollment(KeychainPaykitEnrollmentStateStore(keychain, Json), ALICE))

            assertNull(savedEnrollment())
            assertEquals(RING_PUBKY, service.ringManagedPubky(), "$hasStore")
        }
    }

    @Test
    fun `an enrollment that can't be read keeps no refusal in the note once there is a session`() = test {
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, Json)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(DAMAGED)
        ringNote = Json.encodeToString(PaykitRingNote(ALICE, isSignedElsewhere = true, isSessionRefused = true))

        assertFailsWith<SerializationException> { stateStore.forgetSessionRefused() }

        assertFalse(stateStore.knownOf(ALICE).isSessionRefused)
        assertTrue(stateStore.knownOf(ALICE).isSignedElsewhere)
    }

    @Test
    fun `a refused first enrollment is dropped only once it is kept that another one signs`() = feedTest {
        var noteAtDeletion: String? = null
        val service = unenrolledPhone {
            noteAtDeletion = ringNote
            true
        }
        whenever(keychain.upsertString(eq(RING_NOTE), any())).thenAnswer { throw KeychainError.FailedToSave(RING_NOTE) }
        withHost(onLoad = { error("Nothing to load") }) { host, enrolling ->
            stubApproval(host, enrolling) { throw WalletException.NotSigner() }
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
            assertNotNull(savedEnrollment(), "The next start is refused again")

            whenever(keychain.upsertString(eq(RING_NOTE), any())).thenAnswer { ringNote = it.getArgument(1) }
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
        }

        assertNull(savedEnrollment())
        assertNotNull(noteAtDeletion)
    }

    @Test
    fun `an app restored after a refused enrollment opens without saying that bitkit signs`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        val restored = mock<NativeWallet>().also { stubReads(it, ArrayDeque(listOf(report()))) }
        withHost(onLoad = { error("Nothing to load") }, onRestore = { restored }) { host, enrolling ->
            stubApproval(host, enrolling) { throw WalletException.NotSigner() }
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
            whenever(storeBackupStore.load(any())).thenReturn(OWN_COPY)
            assertNull(service.tryStart(DISPATCH_ORIGIN))
        }

        assertSame(restored, service.nativeWallet)
        assertEquals(RING_PUBKY, createSut(StandardTestDispatcher(testScheduler)).ringManagedPubky())
        assertEquals(true, savedEnrollment()?.isSignedElsewhere)
        service.signOut()
        assertTrue(service.isManagedByRing(RING_PUBKY), "The app stays installed")
    }

    @Test
    fun `a restored app whose signer another one took over keeps that`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).restored(byteArrayOf(1, 2), missingSignerId = byteArrayOf(5)))
        val host = mock<WalletHost>()
        whenever(host.restoreOwnSigner(any(), any())).doSuspendableAnswer { throw WalletException.NotSigner() }
        enrolling {
            losingWallet(host) { awaitCancellation() }.first.allowSignerRestore()
            runCurrent()
        }

        verifyBlocking(host) { restoreOwnSigner(any(), any()) }
        assertNull(savedEnrollment()?.missingSignerId)
        assertEquals(true, savedEnrollment()?.isSignedElsewhere)
        assertNotNull(ringNote)
        assertEquals(RING_PUBKY, createSut(StandardTestDispatcher(testScheduler)).ringManagedPubky())
    }

    @Test
    fun `an answer that comes after the sign-out says nothing of the next sign-in`() = feedTest {
        val host = mock<WalletHost>()
        val isAnswered = CompletableDeferred<Unit>()
        whenever(host.apps(any())).doSuspendableAnswer {
            isAnswered.await()
            throw WalletException.NotSigner()
        }
        val (service, _) = losingWallet(host) { awaitCancellation() }
        keepEnrollment(ownEnrollment())
        val call = async { runCatching { service.withSigner { it.apps() } } }
        runCurrent()

        service.signOut()
        isAnswered.complete(Unit)

        assertIs<WalletException.NotSigner>(call.await().exceptionOrNull())
        assertNull(ringNote)
        assertEquals(false, savedEnrollment()?.isSignedElsewhere)
    }

    @Test
    fun `what is known of who manages a pubky ends with its sign-in, and is never another pubky's`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val ends = mapOf<String, suspend (PaykitWalletService) -> Unit>(
            "a sign-out" to { it.signOut() },
            "a deleted profile" to { it.leave(ALICE) },
        )
        for ((name, end) in ends) {
            val service = unenrolledPhone()
            service.noteSessionRefused(ALICE, service.wipes)
            assertTrue(service.isSessionRefused(), name)

            end(service)

            val restarted = createSut(StandardTestDispatcher(testScheduler))
            assertFalse(restarted.isSessionRefused(), name)
            assertNull(restarted.ringManagedPubky(), name)
        }

        val service = unenrolledPhone()
        service.noteSessionRefused(BOB, service.wipes)
        assertFalse(service.isSessionRefused())
        assertNull(service.ringManagedPubky())
        service.noteSessionRefused(ALICE, service.wipes)
        assertTrue(service.isSessionRefused())
        assertEquals(RING_PUBKY, service.ringManagedPubky())
    }

    @Test
    fun `an open that was refused is told until the wallet opens or the sign-in ends`() = feedTest {
        val service = unenrolledPhone()
        val enrolled = openWallet()
        withHost(onLoad = { error("Nothing to load") }, enrolled = enrolled) { host, enrollment ->
            var answer: WalletException? = null
            stubApproval(host, enrollment) {
                answer?.let { throw it }
                SelfEnrollmentApproval(ALICE_BYTES, byteArrayOf(2), "", NEW_SIGNER.signerId)
            }
            val answers = listOf(
                WalletException.RetryLater(failure("dispatch_unavailable")) to false,
                WalletException.NotSigner() to true,
                WalletException.UpdateRequired() to true,
            )
            for ((error, isRefused) in answers) {
                answer = error
                service.start(DISPATCH_ORIGIN)
                assertEquals(isRefused, service.isRefused.value, "$error")
            }

            answer = WalletException.NotSigner()
            service.start(DISPATCH_ORIGIN)
            assertTrue(service.isRefused.value)
            service.signOut()
            assertFalse(service.isRefused.value, "Signed out")

            service.start(DISPATCH_ORIGIN)
            assertTrue(service.isRefused.value)
            answer = null
            service.start(DISPATCH_ORIGIN)
            assertSame(enrolled, service.nativeWallet)
            assertFalse(service.isRefused.value, "Open")
        }
    }

    @Test
    fun `the app of bitkit that was removed is known for its identity alone`() = feedTest {
        val service = unenrolledPhone()
        assertNull(service.removedAppId(ALICE))
        val removed = ownEnrollment().removed()
        val next = PaykitEnrollmentState.fresh(ALICE).after(removed).installed(byteArrayOf(3, 4))
        for (enrollment in listOf(removed, next)) {
            keepEnrollment(enrollment)
            assertEquals("0102", service.removedAppId(RING_PUBKY))
            assertNull(service.removedAppId(BOB))
        }
        keepEnrollment(ownEnrollment())
        assertNull(service.removedAppId(ALICE))
    }

    @Test
    fun `a refused session is kept with the enrollment until there is a new one`() = feedTest {
        val service = unenrolledPhone()
        assertFalse(service.isSessionRefused())
        service.noteSessionRefused(ALICE, service.wipes)
        assertTrue(service.isSessionRefused(), "Also where nothing is enrolled")

        keepEnrollment(ownEnrollment(BOB))
        service.noteSessionRefused(ALICE, service.wipes)
        assertEquals(false, savedEnrollment()?.isSessionRefused)

        val ends = listOf<suspend (PaykitWalletService) -> Unit>({ it.forgetSessionRefused() }, { it.signOut() })
        for (end in ends) {
            keepEnrollment(ownEnrollment())
            service.noteSessionRefused(ALICE, service.wipes)
            assertTrue(service.isSessionRefused())
            assertTrue(createSut(StandardTestDispatcher(testScheduler)).isSessionRefused(), "After a restart")

            end(service)

            assertFalse(service.isSessionRefused())
            assertEquals("0102", savedEnrollment()?.appId)
        }
    }

    @Test
    fun `a note or an enrollment that can't be read never hides what the other one says`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        keepEnrollment(ownEnrollment())
        service.noteSessionRefused(ALICE, service.wipes)
        val note = ringNote
        ringNote = DAMAGED
        for (unread in listOf("note", "enrollment")) {
            assertTrue(service.isSessionRefused(), unread)
            assertTrue(service.mayBeSessionRefused(), unread)
            assertEquals(RING_PUBKY, service.ringManagedPubky(), unread)

            ringNote = note
            whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(DAMAGED)
        }
    }

    @Test
    fun `a damaged note holds nothing back, and goes once the pubky has a session or signs out`() = feedTest {
        val service = unenrolledPhone()
        val ends = listOf<suspend (PaykitWalletService) -> Unit>({ it.forgetSessionRefused() }, { it.signOut() })
        for (end in ends) {
            ringNote = DAMAGED
            assertFalse(service.isSessionRefused())
            assertFalse(service.mayBeSessionRefused(), "It reads the same every time")

            end(service)

            assertNull(ringNote)
        }

        ringNote = DAMAGED
        service.noteSessionRefused(ALICE, service.wipes)
        assertTrue(service.isSessionRefused(), "The next answer takes its place")
    }

    @Test
    fun `a note that the keychain doesn't give out for a moment stays, except for a sign-out`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        service.noteSessionRefused(ALICE, service.wipes)
        val note = assertNotNull(ringNote)
        whenever(keychain.loadString(RING_NOTE)).thenAnswer { throw KeychainError.FailedToLoad(RING_NOTE) }

        assertFalse(service.isSessionRefused())
        assertTrue(service.mayBeSessionRefused(), "What goes on by itself waits")
        service.forgetSessionRefused()
        assertEquals(note, ringNote)

        service.signOut()
        assertNull(ringNote)
    }

    @Test
    fun `the enrollment keeps an ended sign-in and another signer while the note can't be read`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        keepEnrollment(ownEnrollment())
        whenever(keychain.loadString(RING_NOTE)).thenAnswer { throw KeychainError.FailedToLoad(RING_NOTE) }

        service.noteSessionRefused(ALICE, service.wipes)

        assertTrue(service.isSessionRefused())
        assertEquals(RING_PUBKY, service.ringManagedPubky())
    }

    @Test
    fun `a refused session of the wiped identity isn't kept`() = feedTest {
        val service = unenrolledPhone()
        val wipesBefore = service.wipes
        service.tearingDown {
            service.noteSessionRefused(ALICE, wipesBefore)
            assertNull(savedEnrollment())
            // Asked about while the wipe was under way.
            service.noteSessionRefused(ALICE, service.wipes)
            assertNull(savedEnrollment())
        }
        service.noteSessionRefused(ALICE, wipesBefore)
        assertNull(savedEnrollment())
        assertNull(ringNote)

        service.noteSessionRefused(ALICE, service.wipes)
        assertTrue(service.isSessionRefused(), "Of the next wallet")
    }

    @Test
    fun `who signs is kept with a refused session where the enrollment didn't say it`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        withHost(onLoad = { error("Nothing to load") }) { host, enrolling ->
            stubApproval(host, enrolling) { throw WalletException.NotSigner() }
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
        }
        keepEnrollment(ownEnrollment())
        assertEquals(RING_PUBKY, service.ringManagedPubky(), "Known without it")

        service.noteSessionRefused(ALICE, service.wipes)

        val restarted = createSut(StandardTestDispatcher(testScheduler))
        assertTrue(restarted.isSessionRefused())
        assertEquals(RING_PUBKY, restarted.ringManagedPubky())
    }

    @Test
    fun `no other save of the enrollment loses a refused session or brings it back`() = feedTest {
        val service = unenrolledPhone()
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, Json)
        val before = ownEnrollment()
        val fresh = PaykitEnrollmentState.fresh(ALICE)
        val approved = fresh.withRingSession("ring_session")
        val saves = listOf<suspend () -> PaykitEnrollmentState>(
            { stateStore.change(before) { it.read() } },
            { stateStore.change(before) { it.installed(byteArrayOf(1, 2)) } },
            { stateStore.change(before) { it.restored(byteArrayOf(1, 2), missingSignerId = null) } },
            { stateStore.change(before) { it.removed() } },
            // Also one made of an older copy.
            { stateStore.saveNew { fresh.after(before) } },
            { stateStore.saveNew { fresh.after(before.sessionRefused()) } },
            { stateStore.saveNew { approved.after(before).installed(byteArrayOf(3, 4)) } },
        )
        for ((index, save) in saves.withIndex()) {
            keepEnrollment(before)
            service.noteSessionRefused(ALICE, service.wipes)

            val saved = save()

            assertEquals(saved.reference to saved.appId, savedEnrollment()?.run { reference to appId }, "$index")
            assertTrue(service.isSessionRefused(), "$index")
            assertEquals(true, savedEnrollment()?.isSignedElsewhere, "$index")

            keepEnrollment(before)
            service.noteSessionRefused(ALICE, service.wipes)
            service.forgetSessionRefused()

            save()

            assertFalse(service.isSessionRefused(), "$index")
        }

        // It says nothing of another pubky.
        keepEnrollment(ownEnrollment(BOB).sessionRefused())
        stateStore.saveNew { before }
        assertEquals(false, savedEnrollment()?.run { isSessionRefused || isSignedElsewhere })
    }

    @Test
    fun `an approval stays with its app, while a refused session goes on with the pubky`() = feedTest {
        val service = unenrolledPhone()
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, Json)
        val approved = ownEnrollment().withRingSession("ring_session")
        val fresh = PaykitEnrollmentState.fresh(ALICE)
        val changes = listOf<suspend () -> Unit>(
            { stateStore.saveNew { fresh } },
            { stateStore.saveNew { fresh.after(it) } },
            { stateStore.saveNew { fresh.restored(byteArrayOf(3, 4), missingSignerId = null) } },
        )
        for ((index, change) in changes.withIndex()) {
            keepEnrollment(approved)
            service.noteSessionRefused(ALICE, service.wipes)
            assertEquals("ring_session", service.ringGrant(ALICE)?.sessionSecret, "$index")

            change()

            assertNull(service.ringGrant(ALICE), "$index")
            assertEquals(false, savedEnrollment()?.isRingApproved, "$index")
            assertEquals(true, savedEnrollment()?.isSignedElsewhere, "$index")
            assertTrue(service.isSessionRefused(), "$index")
        }
    }

    @Test
    fun `an unreadable note holds the own key back while ring has the pubky, and nobody without ring`() = feedTest {
        val service = unenrolledPhone()
        keepEnrollment(ownEnrollment())
        whenever(keychain.loadString(RING_NOTE)).thenAnswer { throw KeychainError.FailedToLoad(RING_NOTE) }

        val answers = listOf(
            Result.success(persistentListOf(RING_PUBKY)) to false,
            Result.failure<ImmutableList<String>>(AppError("No cursor")) to false,
            Result.failure<ImmutableList<String>>(RingUnavailableError()) to true,
            Result.success(persistentListOf<String>()) to true,
        )
        for ((answer, signsIn) in answers) {
            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(answer)

            val known = runCatching { service.knownRingManagedPubky() }

            if (signsIn) {
                assertNull(known.getOrThrow(), "$answer")
            } else {
                assertEquals(RingApprovalUnanswered, known.exceptionOrNull(), "$answer")
            }
        }

        // Read again, it goes the normal way.
        doReturn(null).whenever(keychain).loadString(RING_NOTE)
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        assertNull(service.knownRingManagedPubky())

        doReturn(DAMAGED).whenever(keychain).loadString(RING_NOTE)
        assertNull(service.knownRingManagedPubky(), "A damaged note never says more")
        doReturn(null).whenever(keychain).loadString(RING_NOTE)
        doReturn(DAMAGED).whenever(keychain).loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(service.knownRingManagedPubky(), "Nor does a damaged enrollment")
    }

    @Test
    fun `an own key that can't be read holds nobody back without ring`() = feedTest {
        val service = unenrolledPhone()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name))
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name) }

        val answers = listOf(
            Result.success(persistentListOf(RING_PUBKY)) to RingApprovalUnanswered,
            Result.failure<ImmutableList<String>>(AppError("No cursor")) to RingApprovalUnanswered,
            Result.failure<ImmutableList<String>>(RingUnavailableError()) to null,
            Result.success(persistentListOf<String>()) to null,
        )
        for ((answer, expected) in answers) {
            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(answer)

            val known = runCatching { service.knownRingManagedPubky() }

            assertEquals(expected, known.exceptionOrNull(), "$answer")
            assertNull(known.getOrNull(), "$answer")
        }
    }

    @Test
    fun `no read that fails after the first one lets the own key sign in while ring manages the pubky`() = feedTest {
        val service = unenrolledPhone()
        keepEnrollment(ownEnrollment().sessionRefused())
        val saved = keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        var reads = 0
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenAnswer {
            reads++
            if (reads > 1) throw KeychainError.FailedToLoad(Keychain.Key.PAYKIT_ENROLLMENT.name)
            saved
        }

        val known = service.knownRingManagedPubky()

        assertEquals(PaykitRingManaged(RING_PUBKY, isSessionRefused = true), known)
        assertEquals(1, reads)
    }

    @Test
    fun `a pubky with a refused session is ring's until ring is gone, also while ring doesn't answer`() = feedTest {
        val service = unenrolledPhone()
        // Also once Ring approved the app, until there is a session.
        val enrollments = listOf(ownEnrollment().signedElsewhere(), ownEnrollment().withRingSession("ring_session"))
        for ((enrollment, isRefused) in enrollments.flatMap { listOf(it to true, it to false) }) {
            keepEnrollment(if (isRefused) enrollment.sessionRefused() else enrollment)
            val answers = listOf(
                Result.success(persistentListOf(RING_PUBKY)) to RING_PUBKY,
                Result.failure<ImmutableList<String>>(AppError("No cursor")) to RING_PUBKY.takeIf { isRefused },
                Result.failure<ImmutableList<String>>(RingUnavailableError()) to null,
                Result.success(persistentListOf<String>()) to null,
            )
            for ((answer, expected) in answers) {
                whenever(sharedPubkyClient.listRingIdentities()).thenReturn(answer)
                assertEquals(expected, service.ringManagedPubky(), "$answer, refused: $isRefused")
                // Nothing signs in with the pubky's own key while Ring doesn't answer.
                val isOpen = answer.exceptionOrNull()?.let { it !is RingUnavailableError } == true && !isRefused
                val known = runCatching { service.knownRingManagedPubky() }
                assertEquals(RingApprovalUnanswered.takeIf { isOpen }, known.exceptionOrNull(), "$answer")
                assertEquals(expected, known.getOrNull()?.pubky, "$answer, refused: $isRefused")
            }
        }
    }

    @Test
    fun `a refused session is remembered whatever becomes of the enrollment that another signer refuses`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val fresh = PaykitEnrollmentState.fresh(ALICE)
        val enrollments = mapOf(
            "none" to null,
            "none installed yet" to fresh,
            "a removed app's" to ownEnrollment().removed(),
            "other scopes" to PaykitEnrollmentState("00", "00", "00", "0102", "pay", ALICE),
            "a restored app that was removed" to fresh.restored(byteArrayOf(1, 2), missingSignerId = null),
            "one of ring's that was removed" to ringEnrollment().restored(byteArrayOf(1, 2), missingSignerId = null),
        )
        for ((name, enrollment) in enrollments) {
            ringNote = null
            val service = unenrolledPhone()
            keepEnrollment(enrollment)
            service.noteSessionRefused(ALICE, service.wipes)
            val removed = mock<NativeWallet>()
            whenever(removed.receive()).doSuspendableAnswer { throw removal() }
            withHost(onLoad = { removed }) { host, enrolling ->
                stubApproval(host, enrolling) { throw WalletException.NotSigner() }
                service.tryStart(DISPATCH_ORIGIN)

                assertRefusedAfterRestarts(name)
            }
            service.shutdown()
        }
    }

    @Test
    fun `a refused session is remembered once the store of its app was set aside`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val installed = ownEnrollment()
        for ((name, enrollment) in mapOf("an installed app" to installed, "a removed app" to installed.removed())) {
            ringNote = null
            val service = unenrolledPhone()
            installUnreadable(enrollment)
            service.noteSessionRefused(ALICE, service.wipes)
            clearInvocations(store)
            withHost(onLoad = { throw unreadable() }) { host, enrolling ->
                stubApproval(host, enrolling) { throw WalletException.NotSigner() }
                stubEnrolling(enrolling) { if (store.exists) throw unreadable() }
                service.tryStart(DISPATCH_ORIGIN)
                verify(store, description(name)).replace("0102-1")

                assertRefusedAfterRestarts(name)
            }
            service.shutdown()
        }
    }

    @Test
    fun `nothing is remembered of an enrollment without a refused session, or of the pubky before`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val enrollments = mapOf(
            "no refusal" to PaykitEnrollmentState("00", "00", "00", "0102", "pay", ALICE).signedElsewhere(),
            "another pubky's" to ownEnrollment(BOB).sessionRefused(),
        )
        for ((name, enrollment) in enrollments) {
            val service = unenrolledPhone()
            keepEnrollment(enrollment)
            withHost(onLoad = { error("Nothing to load") }) { host, enrolling ->
                stubApproval(host, enrolling) { throw WalletException.NotSigner() }
                assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN), name)
            }
            assertNull(savedEnrollment(), name)
            assertFalse(createSut(StandardTestDispatcher(testScheduler)).isSessionRefused(), name)
            service.shutdown()
        }
    }

    /** Starts the app again twice. [PubkyRepo] signs in with the pubky's own key unless both are known each time. */
    private suspend fun TestScope.assertRefusedAfterRestarts(name: String) = repeat(2) {
        val restarted = createSut(StandardTestDispatcher(testScheduler))
        assertTrue(restarted.isSessionRefused(), name)
        assertEquals(RING_PUBKY, restarted.ringManagedPubky(), name)

        assertEquals(OtherSigner.UNKNOWN, restarted.tryStart(DISPATCH_ORIGIN), name)

        assertTrue(restarted.isSessionRefused(), name)
        assertEquals(RING_PUBKY, restarted.ringManagedPubky(), name)
        restarted.shutdown()
    }

    @Test
    fun `ring's approval ends the refusal once the pubky has a session again`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(true)
        val service = unenrolledPhone()
        keepEnrollment(ownEnrollment().sessionRefused().removed())
        stubRingSignIn(sessionSecret = "new_session")
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            assertTrue(service.isSessionRefused(), "The approval alone is no session")
            service.forgetSessionRefused()
            Result.success(Unit)
        }
        val enrolled = openWallet()

        withHost(onLoad = { error("Nothing to load") }, enrolled = enrolled) { _, _ ->
            assertNull(service.tryStart(DISPATCH_ORIGIN))
        }

        assertSame(enrolled, service.nativeWallet)
        assertEquals("0304", savedEnrollment()?.appId)
        assertFalse(service.isSessionRefused())
        assertEquals(RING_PUBKY, service.ringManagedPubky())
    }

    @Test
    fun `a start without a session waits for ring's approval and leaves everything as it is`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        val state = PaykitEnrollmentState.fresh(ALICE).sessionRefused()
        keepEnrollment(state)
        stubSessionEnded()

        withHost(onLoad = { error("Nothing to load") }) { _, enrollment ->
            repeat(2) { assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN)) }
            assertTrue(service.start(DISPATCH_ORIGIN))
            verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
        }

        assertTrue(service.needsRingApproval())
        assertTrue(service.canManageHere())
        assertEquals(Json.encodeToString(state), Json.encodeToString(savedEnrollment()))
        verify(store, never()).delete()
        verify(requests, never()).forgetActions()
        verify(requests, never()).onAppRemoved(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `the wallet of an installed app opens without a session, and closes once its app was removed`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        installUnreadable(ownEnrollment().sessionRefused())
        stubSessionEnded()
        val service = createSut(StandardTestDispatcher(testScheduler))
        val isRemoved = CompletableDeferred<Unit>()
        val wallet = mock<NativeWallet>()
        whenever(wallet.appId()).thenReturn(byteArrayOf(1, 2))
        stubReads(wallet) {
            isRemoved.await()
            throw removal()
        }
        withHost(onLoad = { wallet }) { _, enrollment ->
            assertNull(service.tryStart(DISPATCH_ORIGIN))
            // What it holds stays on the screen.
            assertSame(wallet, service.nativeWallet)

            isRemoved.complete(Unit)
            advanceTimeBy(1.minutes)

            assertNull(service.nativeWallet)
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
            verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
        }
        assertEquals("0102", savedEnrollment()?.removedAppId)
        assertTrue(service.isSessionRefused())
        assertTrue(service.needsRingApproval())
    }

    @Test
    fun `without an answer about ring's approval an installed app opens, and another start is tried later`() =
        feedTest {
            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
            val service = unenrolledPhone()
            keepEnrollment(PaykitEnrollmentState.fresh(ALICE).sessionRefused())
            stubSessionEnded(RingApprovalUnanswered)
            withHost(onLoad = { error("Nothing to load") }) { _, enrollment ->
                assertNull(service.tryStart(DISPATCH_ORIGIN))
                verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
            }
            assertNull(service.nativeWallet)
            assertTrue(service.mayOpenLater.value)
            assertTrue(service.isSessionRefused())

            installUnreadable(ownEnrollment().sessionRefused())
            stubSessionEnded(RingApprovalUnanswered)
            val wallet = openWallet()
            whenever(wallet.appId()).thenReturn(byteArrayOf(1, 2))
            withHost(onLoad = { wallet }) { _, _ -> assertNull(service.tryStart(DISPATCH_ORIGIN)) }
            assertSame(wallet, service.nativeWallet)
            assertTrue(service.isSessionRefused())
        }

    @Test
    fun `the app ring approved can be installed while the session stays refused`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val old = openWallet()
        val approved = openWallet()
        // No answer when the session was looked for, and then none or one when the wallet opens.
        for ((isStanding, wallet) in listOf(null to old, true to approved)) {
            installUnreadable(ownEnrollment().sessionRefused())
            whenever(store.hasFiles).thenReturn(true)
            stubSessionEnded(RingApprovalUnanswered)
            stubRingSignIn(sessionSecret = "new_session")
            whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(isStanding)
            val service = createSut(StandardTestDispatcher(testScheduler))
            withHost(onLoad = { old }, enrolled = approved) { _, _ -> assertNull(service.tryStart(DISPATCH_ORIGIN)) }

            assertSame(wallet, service.nativeWallet)
            assertTrue(service.mayBeSessionRefused())
            assertEquals("0304".takeIf { wallet === approved }, service.ringGrant(RING_PUBKY)?.appId)
            service.shutdown()
        }
    }

    @Test
    fun `the user's tap to manage a pubky in bitkit doesn't wait for ring's approval`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).sessionRefused())
        stubSessionEnded()
        whenever(pubkyRepo.ensureDispatchSessionToManage(eq(SECRET_KEY), any())).doSuspendableAnswer {
            service.forgetSessionRefused()
            Result.success(Unit)
        }
        val enrolled = openWallet()
        withHost(onLoad = { error("Nothing to load") }, enrolled = enrolled) { host, enrollment ->
            var isSigner = false
            stubApproval(host, enrollment) {
                if (!isSigner) throw WalletException.NotSigner()
                SelfEnrollmentApproval(ALICE_BYTES, byteArrayOf(2), "", NEW_SIGNER.signerId)
            }
            whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
                NEW_SIGNER.also { isSigner = true }
            }
            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
            verifyBlocking(pubkyRepo, never()) { ensureDispatchSessionToManage(any(), any()) }

            service.manageHere(DISPATCH_ORIGIN)
        }

        assertSame(enrolled, service.nativeWallet)
        for (each in listOf(service, createSut(StandardTestDispatcher(testScheduler)))) {
            assertNull(each.ringManagedPubky())
            assertFalse(each.isSessionRefused())
        }
    }

    // Only Ring's approval brings the signed-in identity a session.
    private suspend fun stubSessionEnded(error: Throwable = PubkySignInEndedError) =
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(error))

    @Test
    fun `ring manages a pubky made in bitkit too whose signer this wallet never knew`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        withHost(onLoad = { error("Nothing to load") }) { host, enrollment ->
            // Ring took it over from a version of Bitkit that saved no signer ID.
            stubApproval(host, enrollment) { throw WalletException.SignerRestoreRequired() }

            assertTrue(service.start(DISPATCH_ORIGIN))

            verifyBlocking(host, never()) { restoreOwnSigner(any(), any()) }
        }
        assertEquals(RING_PUBKY, service.ringManagedPubky())
        assertTrue(service.needsRingApproval())
        assertTrue(service.canManageHere())
    }

    @Test
    fun `an open wallet's signer that only the user's tap brings back is told as another one`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val missing = WalletException.SignerRestoreRequired()
        val unfinished = refusal("account_start_unfinished")
        val host = mock<WalletHost>()
        whenever(host.apps(any())).doSuspendableAnswer { throw missing }
        for (savedId in listOf(byteArrayOf(5), null)) {
            walletBackup.update { PaykitWalletBackup() }
            val (service, wallet) = losingWallet(host, savedId) { awaitCancellation() }

            assertFailsWith<WalletException.SignerRestoreRequired> { service.withSigner { it.apps() } }

            assertEquals(RING_PUBKY.takeIf { savedId == null }, service.ringManagedPubky())
            assertIs<AppError>(service.signerError(AppError("offline")))
            assertIs<WalletException.NotSigner>(service.signerError(unfinished))
            val told = service.signerError(missing)
            if (savedId == null) assertIs<WalletException.NotSigner>(told) else assertSame(missing, told)

            // Another phone goes on with the wallet.
            service.onPaused(wallet)
            assertSame(missing, service.signerError(missing))
            assertSame(unfinished, service.signerError(unfinished))
            service.shutdown()
        }
    }

    @Test
    fun `ring's approval brings a pubky made in bitkit its app back, and it stays bitkit's own`() = feedTest {
        val removed = PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE).removed()
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(true)
        for (earlier in listOf(null, removed)) {
            val service = unenrolledPhone()
            keepEnrollment(earlier)
            whenever(keychain.loadString(Keychain.Key.PAYKIT_RING_SIGN_IN.name)).thenReturn(null)
            val enrolled = openWallet()
            withHost(onLoad = { error("Nothing to load") }, enrolled = enrolled) { host, enrollment ->
                stubApproval(host, enrollment) { throw WalletException.NotSigner() }
                assertTrue(service.start(DISPATCH_ORIGIN))

                // Ring is asked, and Bitkit in front again before the answer came.
                stubRingSignIn(sessionSecret = null)
                assertTrue(service.start(DISPATCH_ORIGIN))
                assertTrue(service.ringSignIn.isOpenFor(RING_PUBKY), "The request is still open")
                verifyBlocking(host, times(1)) {
                    approveOwnEnrollment(any(), any(), any(), any(), any(), any(), any())
                }

                stubRingSignIn(sessionSecret = "new_session")
                assertFalse(service.start(DISPATCH_ORIGIN))
            }

            assertSame(enrolled, service.nativeWallet)
            assertEquals("0304", savedEnrollment()?.appId)
            assertFalse(service.needsRingApproval())
            assertNull(service.ringPubky())
            assertEquals(SECRET_KEY, keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name))
            service.shutdown()
        }
        verifyBlocking(keychain, never()) { upsertString(eq(Keychain.Key.SHARED_PUBKY_SOURCE.name), any()) }
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `an approval ring took back leaves a pubky made in bitkit as it was, to be asked for again`() = feedTest {
        val removed = PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE).removed()
        val next = PaykitEnrollmentState.fresh(ALICE).after(removed)
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        for (earlier in listOf(null, removed, next, removed.sessionRefused())) {
            val service = unenrolledPhone()
            keepEnrollment(earlier)
            stubRingSignIn(sessionSecret = "new_session")
            withHost(onLoad = { error("Nothing is installed") }, enrolled = openWallet()) { host, _ ->
                assertTrue(service.start(DISPATCH_ORIGIN))
                runCurrent()
                verifyBlocking(host, never()) { completeEnrollment(any()) }
            }

            assertNull(service.nativeWallet)
            assertTrue(service.needsRingApproval())
            assertFalse(service.ringSignIn.isOpenFor(RING_PUBKY), "The next try asks Ring")
            assertEquals(earlier?.reference, savedEnrollment()?.reference)
            assertEquals(earlier?.isSessionRefused, savedEnrollment()?.isSessionRefused)
            assertEquals(false, savedEnrollment()?.isSignInRevoked ?: false)
        }
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `a shop's request goes to ring for the pubky that is signed in, whoever made it`() = feedTest {
        val service = unenrolledPhone()
        val link = "pubkyauth://signin_grant?secret=abc"
        val saved = mutableMapOf<String, String>()
        whenever(keychain.upsertString(eq(Keychain.Key.PAYKIT_RING_SHOP.name), any()))
            .thenAnswer { saved[Keychain.Key.PAYKIT_RING_SHOP.name] = it.getArgument(1) }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_RING_SHOP.name))
            .thenAnswer { saved[Keychain.Key.PAYKIT_RING_SHOP.name] }

        service.ringShop.begin(link, RING_PUBKY, "shop", accountId = null, usdtAddress = null)

        assertTrue("spk=$RING_PUBKY" in service.ringShop.ringLink(link))
        assertFailsWith<PaykitRingShopTimedOutError> {
            service.ringShop.begin(link, BOB, "shop", accountId = null, usdtAddress = null)
        }
    }

    @Test
    fun `the approval and session of an app ring removed go too for a pubky made in bitkit`() = feedTest {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        for (isApprovalKept in listOf(false, true)) {
            keepEnrollment(ringEnrollment())
            // Kept until the relay deleted its copy.
            if (isApprovalKept) stubRingSignIn(sessionSecret = "ring_session", appId = "0102")

            mockConstruction(PaykitSdkRingRelay::class.java).use { relays ->
                val (service, wallet) = refusingWallet(removal())
                runCurrent()

                verifyBlocking(wallet) { shutdown() }
                assertEquals(true, savedEnrollment()?.isRemoved)
                assertNull(savedEnrollment()?.ringSession)
                verifyBlocking(relays.constructed().single(), atLeastOnce()) {
                    revoke("ring_session", PubkyService.clientId)
                }
                assertNull(service.ringSignIn.grant(RING_PUBKY), "It isn't taken for a new one")
            }
        }
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `an app ring approved for a pubky made in bitkit that is given up ends its session`() = feedTest {
        installUnreadable()
        keepEnrollment(ringEnrollment())
        val enrolled = openWallet()
        val service = createSut(StandardTestDispatcher(testScheduler))

        mockConstruction(PaykitSdkRingRelay::class.java).use { relays ->
            withHost(onLoad = { throw unreadable() }, enrolled = enrolled) { _, _ ->
                service.start(DISPATCH_ORIGIN)
                runCurrent()
            }
            verifyBlocking(relays.constructed().single()) { revoke("ring_session", PubkyService.clientId) }
        }

        assertSame(enrolled, service.nativeWallet)
        val next = assertNotNull(savedEnrollment())
        assertEquals("0304" to null, next.appId to next.ringSession)
        assertTrue(next.isReplacement)
        // The next app writes with the identity's own session, so its host is another one.
        verifyBlocking(pubkyRepo, times(2)) { ensureDispatchSession(eq(SECRET_KEY), any()) }
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `ring is asked for a pubky made in bitkit only once no start is under way`() = feedTest {
        val service = unenrolledPhone()
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        // Bitkit's part is done by then: Bitkit Core asks the relay next.
        whenever(pubkyService.initialize()).thenAnswer { throw AppError("stops here") }

        withHost(onLoad = { error("Nothing to load") }) { host, enrollment ->
            stubApproval(host, enrollment) { throw WalletException.NotSigner() }
            var begun = 0
            whenever(enrollment.beginEnrollment(any(), any())).doSuspendableAnswer { NEW_APP.also { begun++ } }
            val answered = CompletableDeferred<Unit>()
            whenever(host.approveOwnEnrollment(any(), any(), any(), any(), any(), any(), any())).doSuspendableAnswer {
                answered.await()
                throw WalletException.NotSigner()
            }
            val start = async { service.start(DISPATCH_ORIGIN) }
            runCurrent()

            val request = async { runCatching { service.beginRingSignIn(RING_PUBKY, DISPATCH_ORIGIN, isOwn = true) } }
            runCurrent()
            val begunMeanwhile = begun
            answered.complete(Unit)

            assertTrue(start.await())
            assertEquals("stops here", request.await().exceptionOrNull()?.message)
            assertEquals(1, begunMeanwhile, "The start's own")
            assertEquals(2, begun)

            // The user signed out before the retry got here. It is no sign-in then, which would bring the pubky back.
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
            assertNull(service.beginRingSignIn(RING_PUBKY, DISPATCH_ORIGIN, isOwn = true))
            assertEquals(2, begun)
        }
        verifyBlocking(keychain, never()) { upsertString(eq(Keychain.Key.PAYKIT_RING_SIGN_IN.name), any()) }
    }

    @Test
    fun `ring isn't asked for a pubky made in bitkit whose sign-out ends while its key is looked at`() = feedTest {
        // The retry can come before the sign-out, or once that closed the wallet and before it deletes the key.
        val begun = listOf(false, true).associate { isSigningOut ->
            val service = unenrolledPhone()
            whenever(pubkyRepo.isSigningOut).thenReturn(isSigningOut)
            val isKeyRead = CompletableDeferred<Unit>()
            whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).doSuspendableAnswer {
                isKeyRead.await()
                ALICE
            }
            var begun = 0

            withHost(onLoad = { error("Nothing to load") }) { _, enrollment ->
                whenever(enrollment.beginEnrollment(any(), any())).doSuspendableAnswer { NEW_APP.also { begun++ } }
                val dispatcher = StandardTestDispatcher(testScheduler)
                val request = async(dispatcher) {
                    runCatching { service.beginRingSignIn(RING_PUBKY, DISPATCH_ORIGIN, isOwn = true) }
                }
                runCurrent()
                val signOut = async(dispatcher) { if (!isSigningOut) service.signOut() }
                runCurrent()
                service.ringSignIn.cancel()
                whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
                whenever(pubkyRepo.isSigningOut).thenReturn(false)
                isKeyRead.complete(Unit)
                request.await()
                signOut.await()
            }
            isSigningOut to begun
        }
        assertEquals(mapOf(false to 0, true to 0), begun)
    }

    @Test
    fun `an open wallet's pubky is managed here again on the user's tap alone, and once for it`() = feedTest {
        val host = mock<WalletHost>()
        whenever(host.apps(any())).doSuspendableAnswer { throw WalletException.NotSigner() }
        whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).thenReturn(NEW_SIGNER)
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val (service, wallet) = losingWallet(host) { awaitCancellation() }
        assertFailsWith<WalletException.NotSigner> { service.withSigner { it.apps() } }
        assertEquals(RING_PUBKY, service.ringManagedPubky())
        assertTrue(service.canManageHere())
        advanceTimeBy(2.hours)
        verifyBlocking(host, never()) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }

        enrolling { service.manageHere(DISPATCH_ORIGIN) }
        advanceTimeBy(2.hours)

        verifyBlocking(host, times(1)) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }
        verifyBlocking(host) { startAccountAgain(any(), isNull(), eq(DISPATCH_ORIGIN), isNull()) }
        assertContentEquals(NEW_SIGNER.signerId, walletBackup.load().signerId(ALICE_BYTES))
        assertNull(service.ringManagedPubky())
        assertSame(wallet, service.nativeWallet)
    }

    @Test
    fun `a pubky whose app was removed is managed here again and gets its app back`() = feedTest {
        val removed = PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE).removed()
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        for (earlier in listOf(null, removed)) {
            val service = unenrolledPhone()
            keepEnrollment(earlier)
            walletBackup.update { PaykitWalletBackup() }
            val enrolled = openWallet()
            withHost(onLoad = { error("Nothing to load") }, enrolled = enrolled) { host, enrollment ->
                var isSigner = false
                stubApproval(host, enrollment) {
                    if (!isSigner) throw WalletException.NotSigner()
                    SelfEnrollmentApproval(ALICE_BYTES, byteArrayOf(2), "", NEW_SIGNER.signerId)
                }
                whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
                    NEW_SIGNER.also { isSigner = true }
                }
                assertTrue(service.start(DISPATCH_ORIGIN))
                // Ring was asked before the user chose Bitkit.
                stubRingSignIn(sessionSecret = null)
                assertTrue(service.start(DISPATCH_ORIGIN))
                verifyBlocking(host, never()) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }

                service.manageHere(DISPATCH_ORIGIN)

                verifyBlocking(host, times(1)) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }
                verifyBlocking(host) { startAccountAgain(any(), isNull(), eq(DISPATCH_ORIGIN), isNull()) }
            }

            assertSame(enrolled, service.nativeWallet)
            assertEquals("0304", savedEnrollment()?.appId)
            assertContentEquals(NEW_SIGNER.signerId, walletBackup.load().signerId(ALICE_BYTES))
            assertFalse(service.ringSignIn.isOpenFor(RING_PUBKY), "Ring's answer would bring another app")
            assertFalse(service.needsRingApproval())
            service.shutdown()
        }
    }

    @Test
    fun `an app ring approved writes with the pubky's own session once the user has bitkit manage it`() = feedTest {
        whenever(pubkyService.dispatchSessionSecret(ALICE)).thenReturn("own_session")
        for (failure in listOf(null, WalletException.OutcomeUnknown(failure("transport_no_answer")))) {
            keepEnrollment(ringEnrollment())
            val host = mock<WalletHost>()
            val (service, _) = losingWallet(host) { awaitCancellation() }
            val session = suspend { service.restoredSession(ALICE, ringEnrollment()) }
            assertEquals("ring_session", session())
            var signedWith: String? = null
            whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
                signedWith = session()
                failure?.let { throw it } ?: NEW_SIGNER
            }

            mockConstruction(PaykitSdkRingRelay::class.java).use { relays ->
                enrolling {
                    val tap = runCatching { service.manageHere(DISPATCH_ORIGIN) }
                    assertEquals(failure == null, tap.isSuccess)
                }
                runCurrent()
                verifyBlocking(relays.constructed().single()) { revoke("ring_session", PubkyService.clientId) }
            }

            assertEquals("own_session", signedWith)
            // Also after a failure, as Paykit can still finish a takeover that stopped part way.
            assertEquals("own_session", session())
            val saved = assertNotNull(savedEnrollment())
            assertEquals("0102", saved.appId)
            assertNull(saved.ringSession)
            assertEquals(failure != null, saved.isRingApproved)
            service.shutdown()
        }
    }

    @Test
    fun `without the pubky's own session nothing is taken over, and ring's app goes on with its own`() = feedTest {
        val host = mock<WalletHost>()
        whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).thenReturn(NEW_SIGNER)
        for (endsSignIn in listOf(false, true)) {
            keepEnrollment(ringEnrollment())
            val (service, _) = losingWallet(host) { awaitCancellation() }
            whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
                if (!endsSignIn) return@doSuspendableAnswer Result.failure(AppError("offline"))
                service.signOut()
                Result.success(Unit)
            }

            enrolling { assertFailsWith<AppError> { service.manageHere(DISPATCH_ORIGIN) } }

            // The sign-out ends that one.
            if (endsSignIn) continue
            assertEquals("ring_session", savedEnrollment()?.ringSession)
            assertEquals("ring_session", service.restoredSession(ALICE, ringEnrollment()))
        }
        verifyBlocking(host, never()) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }
    }

    @Test
    fun `an account ring's app lost starts again here with the pubky's own session too`() = feedTest {
        whenever(pubkyService.dispatchSessionSecret(ALICE)).thenReturn("own_session")
        keepEnrollment(ringEnrollment())
        val host = mock<WalletHost>()
        val (service, _) = losingWallet(host) { report(stopped = accountLoss.version == 0) }
        runCurrent()
        var signedWith: String? = null
        whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
            signedWith = service.restoredSession(ALICE, ringEnrollment())
            NEW_SIGNER
        }

        mockConstruction(PaykitSdkRingRelay::class.java).use {
            enrolling { assertTrue(service.startAccountAgain()) }
        }

        assertEquals("own_session", signedWith)
        assertNull(savedEnrollment()?.ringSession)
    }

    @Test
    fun `an account that can't start again without a signer id leaves ring's app its session`() = feedTest {
        keepEnrollment(ringEnrollment())
        val host = mock<WalletHost>()
        val (service, _) = losingWallet(host, signerId = null) { report(stopped = accountLoss.version == 0) }
        runCurrent()

        mockConstruction(PaykitSdkRingRelay::class.java).use {
            enrolling { assertFailsWith<WalletException.SignerRestoreRequired> { service.startAccountAgain() } }
        }

        assertEquals("ring_session", savedEnrollment()?.ringSession)
        assertEquals("ring_session", service.restoredSession(ALICE, ringEnrollment()))
        verifyBlocking(host, never()) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }
    }

    @Test
    fun `an app ring approved is bitkit's own again once the signer here answers`() = feedTest {
        keepEnrollment(ringEnrollment().withoutRingSession())
        val host = mock<WalletHost>()
        val (service, _) = losingWallet(host) { awaitCancellation() }

        for ((periodicWork, isRingApproved) in listOf(WalletException.NotSigner() to true, null to false)) {
            whenever(host.resumeAppApprovals(any(), any()))
                .thenReturn(ResumedAppApprovals(ByteArray(16), emptyList(), periodicWork))
            service.withSigner { it.resumeAppApprovals() }

            assertEquals("0102", savedEnrollment()?.appId)
            assertEquals(isRingApproved, savedEnrollment()?.isRingApproved)
        }
    }

    @Test
    fun `a signer that answers once a wipe began changes nothing of the enrollment`() = feedTest {
        val enrollment = ringEnrollment().withoutRingSession()
        keepEnrollment(enrollment)
        val answer = CompletableDeferred<ResumedAppApprovals>()
        val host = mock<WalletHost>()
        whenever(host.resumeAppApprovals(any(), any())).doSuspendableAnswer { answer.await() }
        val (service, _) = losingWallet(host) { awaitCancellation() }
        val work = async(StandardTestDispatcher(testScheduler)) { service.withSigner { it.resumeAppApprovals() } }
        runCurrent()
        verifyBlocking(host) { resumeAppApprovals(any(), any()) }

        service.tearingDown {
            answer.complete(ResumedAppApprovals(ByteArray(16), emptyList(), null))
            work.await()
        }

        assertEquals(Json.encodeToString(enrollment), keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))
    }

    @Test
    fun `a takeover answered after a wipe brings nothing of the wallet back`() = feedTest {
        val (service, answer) = answersLate { awaitCancellation() }

        val result = answerAfterWipe(service, answer) { service.manageHere(DISPATCH_ORIGIN) }

        assertIs<PaykitWalletClosedError>(result.exceptionOrNull())
    }

    @Test
    fun `an account started again after a wipe brings nothing of the wallet back`() = feedTest {
        val (service, answer) = answersLate { report(stopped = accountLoss.version == 0) }
        runCurrent()

        val result = answerAfterWipe(service, answer) { service.startAccountAgain() }

        assertEquals(false, result.getOrThrow())
    }

    @Test
    fun `a signer call whose key is read only once a wipe began keeps nothing either`() = feedTest {
        val host = mock<WalletHost>()
        val isAnswered = CompletableDeferred<Unit>()
        whenever(host.apps(any())).doSuspendableAnswer {
            isAnswered.await()
            throw WalletException.NotSigner()
        }
        whenever(host.restoreOwnSigner(any(), any())).doSuspendableAnswer {
            isAnswered.await()
            NEW_SIGNER
        }
        val (service, _) = losingWallet(host) { awaitCancellation() }
        keepEnrollment(ownEnrollment())
        val isKeyRead = CompletableDeferred<Unit>()
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).doSuspendableAnswer {
            isKeyRead.await()
            ALICE
        }
        val wallet = service.signingWallet()
        service.allowSignerRestore()

        enrolling {
            val listing = async { runCatching { service.withSigner(wallet) { it.apps() } } }
            val repair = async { runCatching { service.repairSigner(wallet) } }
            runCurrent()
            service.tearingDown {
                isKeyRead.complete(Unit)
                runCurrent()
                verifyBlocking(host) { apps(any()) }
                verifyBlocking(host) { restoreOwnSigner(any(), any()) }
                service.shutdown()
                walletBackup.update { PaykitWalletBackup() }
            }
            isAnswered.complete(Unit)

            assertIs<WalletException.NotSigner>(listing.await().exceptionOrNull())
            assertIs<PaykitWalletClosedError>(repair.await().exceptionOrNull())
        }

        assertEquals(false, savedEnrollment()?.isSignedElsewhere)
        assertNull(walletBackup.load().signerId(ALICE_BYTES))
    }

    @Test
    fun `a wallet that goes on after a wipe that failed keeps what its signer answers`() = feedTest {
        val host = mock<WalletHost>()
        whenever(host.apps(any())).doSuspendableAnswer { throw WalletException.NotSigner() }
        whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).thenReturn(NEW_SIGNER)
        val (service, wallet) = losingWallet(host) { awaitCancellation() }
        keepEnrollment(ownEnrollment())

        assertFailsWith<AppError> { service.tearingDown { throw AppError("Failed") } }

        assertSame(wallet, service.nativeWallet)
        assertFailsWith<WalletException.NotSigner> { service.withSigner { it.apps() } }
        assertEquals(true, savedEnrollment()?.isSignedElsewhere)
        enrolling { service.manageHere(DISPATCH_ORIGIN) }
        assertContentEquals(NEW_SIGNER.signerId, walletBackup.load().signerId(ALICE_BYTES))
        assertEquals(false, savedEnrollment()?.isSignedElsewhere)
    }

    /** A running service whose signer answers a start of the account only once the second is completed. */
    private suspend fun TestScope.answersLate(
        read: suspend () -> WalletReceiveReport,
    ): Pair<PaykitWalletService, LateAnswer> {
        val hasBegun = CompletableDeferred<Unit>()
        val isAnswered = CompletableDeferred<Unit>()
        val host = mock<WalletHost>()
        whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
            hasBegun.complete(Unit)
            isAnswered.await()
            NEW_SIGNER
        }
        return losingWallet(host, read = read).first to LateAnswer(hasBegun, isAnswered)
    }

    private class LateAnswer(val hasBegun: CompletableDeferred<Unit>, val isAnswered: CompletableDeferred<Unit>)

    private suspend fun <T> TestScope.answerAfterWipe(
        service: PaykitWalletService,
        answer: LateAnswer,
        call: suspend () -> T,
    ): Result<T> {
        lateinit var tap: Deferred<Result<T>>
        enrolling {
            tap = async(StandardTestDispatcher(testScheduler)) { runCatching { call() } }
            runCurrent()
            assertTrue(answer.hasBegun.isCompleted)
            assertFalse(tap.isCompleted)
            service.tearingDown {
                // Which gives up waiting for it.
                service.shutdown()
                walletBackup.update { PaykitWalletBackup() }
            }
            answer.isAnswered.complete(Unit)
            tap.await()
        }

        assertNull(walletBackup.load().signerId(ALICE_BYTES))
        return tap.await()
    }

    @Test
    fun `a takeover that finds the store unreadable is made once, and the store stays where it is`() = feedTest {
        val service = unenrolledPhone()
        withHost(onLoad = { error("Nothing to load") }) { host, enrollment ->
            stubApproval(host, enrollment) { throw WalletException.NotSigner() }
            whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
                throw unreadable()
            }
            service.start(DISPATCH_ORIGIN)

            assertFailsWith<WalletException.Storage> { service.manageHere(DISPATCH_ORIGIN) }

            verifyBlocking(host, times(1)) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }
        }
        verify(store, never()).replace(any())
    }

    @Test
    fun `a start of the account that only the user's tap can finish is told as another signer`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        val service = unenrolledPhone()
        val enrolled = openWallet()
        withHost(onLoad = { error("Nothing to load") }, enrolled = enrolled) { host, enrollment ->
            var isUnfinished = true
            stubApproval(host, enrollment) {
                if (isUnfinished) throw refusal("account_start_unfinished")
                SelfEnrollmentApproval(ALICE_BYTES, byteArrayOf(2), "", NEW_SIGNER.signerId)
            }
            whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
                NEW_SIGNER.also { isUnfinished = false }
            }

            assertEquals(OtherSigner.UNKNOWN, service.tryStart(DISPATCH_ORIGIN))
            assertFalse(service.start(DISPATCH_ORIGIN), "Ring doesn't sign")
            assertNull(service.ringManagedPubky())
            verifyBlocking(host, never()) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }

            service.manageHere(DISPATCH_ORIGIN)
        }
        assertSame(enrolled, service.nativeWallet)
    }

    @Test
    fun `a pubky that couldn't be managed here stays as it was, and no start tries it again`() = feedTest {
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(RING_PUBKY)))
        walletBackup.update { it.withSignerId(ALICE_BYTES, byteArrayOf(5)) }
        val service = unenrolledPhone()
        withHost(onLoad = { error("Nothing to load") }) { host, enrollment ->
            stubApproval(host, enrollment) { throw WalletException.NotSigner() }
            whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
                throw WalletException.OutcomeUnknown(failure("transport_no_answer"))
            }
            assertTrue(service.start(DISPATCH_ORIGIN))

            assertFailsWith<WalletException.OutcomeUnknown> { service.manageHere(DISPATCH_ORIGIN) }
            repeat(2) { assertTrue(service.start(DISPATCH_ORIGIN)) }

            verifyBlocking(host, times(1)) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }
        }
        assertEquals(RING_PUBKY, service.ringManagedPubky())
        assertContentEquals(byteArrayOf(5), walletBackup.load().signerId(ALICE_BYTES))
        assertNull(service.nativeWallet)
    }

    @Test
    fun `a pubky managed here again whose app can't be enrolled yet gets it from the next start`() = feedTest {
        val service = unenrolledPhone()
        val enrolled = openWallet()
        withHost(onLoad = { error("Nothing to load") }, enrolled = enrolled) { host, enrollment ->
            var refused: WalletException? = WalletException.NotSigner()
            stubApproval(host, enrollment) {
                refused?.let { throw it }
                SelfEnrollmentApproval(ALICE_BYTES, byteArrayOf(2), "", NEW_SIGNER.signerId)
            }
            whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
                NEW_SIGNER.also { refused = WalletException.OutcomeUnknown(failure("transport_no_answer")) }
            }
            service.start(DISPATCH_ORIGIN)

            service.manageHere(DISPATCH_ORIGIN)
            assertNull(service.nativeWallet)
            assertContentEquals(NEW_SIGNER.signerId, walletBackup.load().signerId(ALICE_BYTES))

            refused = null
            assertNull(service.tryStart(DISPATCH_ORIGIN))
            verifyBlocking(host, times(1)) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }
        }
        assertSame(enrolled, service.nativeWallet)
    }

    @Test
    fun `neither a pubky of ring's, nor one that another phone goes on with, is managed here`() = feedTest {
        val host = mock<WalletHost>()
        val (service, wallet) = losingWallet(host) { awaitCancellation() }
        service.onPaused(wallet)
        assertFalse(service.canManageHere())
        enrolling { assertFailsWith<PaykitWalletClosedError> { service.manageHere(DISPATCH_ORIGIN) } }

        val (other, _) = losingWallet(host) { awaitCancellation() }
        assertTrue(other.canManageHere())
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn("to.pubky.ring:$RING_PUBKY")
        assertEquals(RING_PUBKY, other.ringPubky())
        assertFalse(other.canManageHere())
        enrolling { assertFailsWith<PaykitWalletClosedError> { other.manageHere(DISPATCH_ORIGIN) } }

        verifyBlocking(host, never()) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }
    }

    @Test
    fun `a tap to manage a pubky here ends with its sign-in`() = feedTest {
        val host = mock<WalletHost>()
        whenever(host.startAccountAgain(any(), anyOrNull(), any(), anyOrNull())).doSuspendableAnswer {
            throw WalletException.Storage(StorageException.InUse())
        }
        val (service, _) = losingWallet(host) { awaitCancellation() }
        enrolling {
            val tap = async(StandardTestDispatcher(testScheduler)) {
                runCatching { service.manageHere(DISPATCH_ORIGIN) }
            }
            runCurrent()
            service.signOut()
            advanceTimeBy(1.minutes)

            assertIs<PaykitWalletClosedError>(tap.await().exceptionOrNull())
        }
        verifyBlocking(host, times(1)) { startAccountAgain(any(), anyOrNull(), any(), anyOrNull()) }
        assertContentEquals(byteArrayOf(5), walletBackup.load().signerId(ALICE_BYTES))
    }

    /** A phone where Alice, whose key it has, signs in without an app of hers. */
    private suspend fun TestScope.unenrolledPhone(mayDelete: () -> Boolean = { true }): PaykitWalletService {
        installUnreadable()
        keepEnrollment(null)
        whenever(keychain.delete(Keychain.Key.PAYKIT_ENROLLMENT.name)).doSuspendableAnswer {
            if (!mayDelete()) throw KeychainError.FailedToDelete(Keychain.Key.PAYKIT_ENROLLMENT.name)
            keepEnrollment(null)
        }
        return createSut(StandardTestDispatcher(testScheduler))
    }

    /** Has the approval of an app that enrolls end as [approve] does. The enrollment leaves its files in the store. */
    private suspend fun stubApproval(
        host: WalletHost,
        enrollment: WalletEnrollment,
        approve: () -> SelfEnrollmentApproval,
    ) {
        var hasFiles = false
        whenever(store.hasFiles).thenAnswer { hasFiles }
        whenever(store.delete()).thenAnswer { hasFiles = false }
        enrollment.stub {
            onBlocking { prepareEnrollment(any(), any(), any(), any(), any(), any()) } doSuspendableAnswer {
                hasFiles = true
                EnrollmentRequest(NEW_APP.appId, ByteArray(32), byteArrayOf(1))
            }
        }
        host.stub {
            onBlocking {
                approveOwnEnrollment(any(), any(), any(), any(), any(), any(), any())
            } doSuspendableAnswer { approve() }
        }
    }

    @Test
    fun `a loss that an open wallet tells of only at the deletion keeps its app too`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = installedWallet(service)
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.leaveDispatch(any())).thenReturn(LeaveOutcome.PENDING)
        service.runWallet(wallet)
        runCurrent()
        whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)

        service.tearingDown { service.leave(ALICE) }

        verifyBlocking(wallet) { leaveDispatch(any()) }
        verifyBlocking(storeBackups, never()) { onProfileDeleted(anyOrNull()) }
    }

    @Test
    fun `an app whose account was lost comes back after a profile deletion, as only it starts that again`() = test {
        val lost = PaykitAccountLoss.State.Lost(null)
        val losses = listOf<Pair<String, suspend (NativeWallet) -> Unit>>(
            "told" to { accountLoss.found(lost, accountLoss.version) },
            "of its signer" to { accountLoss.signerFound(lost, accountLoss.version) },
            "told by its store" to { whenever(it.accountLoss()).thenReturn(ACCOUNT_LOSS) },
        )
        for ((name, lose) in losses) {
            val service = createSut(testDispatcher)
            val wallet = installedWallet(service)
            whenever(wallet.leaveDispatch(any())).thenReturn(LeaveOutcome.PENDING)
            lose(wallet)

            service.tearingDown { service.leave(ALICE) }

            verifyBlocking(wallet, times(1).description(name)) { leaveDispatch(any()) }
            verifyBlocking(storeBackups, never().description(name)) { onProfileDeleted(anyOrNull()) }
            assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value, name)

            // What was found of that account says nothing of the next one.
            whenever(installedWallet(service).leaveDispatch(any())).thenReturn(LeaveOutcome.PENDING)
            service.leave(ALICE)
            verifyBlocking(storeBackups, times(1).description(name)) { onProfileDeleted("0102") }
            clearInvocations(storeBackups)
        }
    }

    @Test
    fun `a loss that ended with a sign-in or with paykit turned off tells nothing of a later deletion`() = test {
        for (end in listOf<suspend (PaykitWalletService) -> Unit>({ it.signOut() }, { it.close() })) {
            val service = createSut(testDispatcher)
            accountLoss.found(PaykitAccountLoss.State.Lost(null), accountLoss.version)
            end(service)
            whenever(installedWallet(service).leaveDispatch(any())).thenReturn(LeaveOutcome.PENDING)

            service.leave(ALICE)
        }

        verifyBlocking(storeBackups, times(2)) { onProfileDeleted("0102") }
    }

    @Test
    fun `a profile deletion leaves the backup of a wallet that can't say whether it is paused`() = test {
        for (isOpen in listOf(true, false)) {
            val service = createSut(testDispatcher)
            val installed = installedWallet(service)
            val wallet = if (isOpen) runningWallet(service) else installed
            whenever(wallet.paused()).thenAnswer { throw WalletException.Storage(StorageException.Unavailable()) }
            whenever(wallet.leaveDispatch(any())).thenReturn(LeaveOutcome.LEFT)

            service.leave(ALICE)

            verifyBlocking(wallet, times(1).description("open: $isOpen")) { leaveDispatch(any()) }
        }
        verifyBlocking(storeBackups, never()) { remove(any(), any()) }
        verify(store, times(2)).delete()
    }

    @Test
    fun `a profile deletion whose wallet can't open deletes the store and leaves its backup`() = test {
        val service = createSut(testDispatcher)
        installedWallet(service)
        service.loadInstalled = { throw StorageException.InUse() }

        service.leave(ALICE)

        verify(requests).onAppRemoved("0102", wallet = null, endsUnknown = true, endsSent = false)
        verifyBlocking(storeBackups, never()) { remove(any(), any()) }
        verify(store).delete()
    }

    @Test
    fun `a profile deletion ends the sign-in at once, as a sign-out does`() = test {
        val signIn = sut.signInId.value

        sut.leave(ALICE)

        assertNotEquals(signIn, sut.signInId.value)
    }

    @Test
    fun `a profile deletion leaves what an identity signed in before keeps here for its next sign-in`() = test {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))

        // The wallet of the deleted one never opened, so nothing here is its own.
        for (deleted in listOf(BOB, null)) sut.leave(deleted)

        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_ENROLLMENT.name) }
        verify(store, never()).delete()
        verifyBlocking(storeBackups, never()) { remove(any(), any()) }
        verifyBlocking(backedUpRecords, never()) { keep() }
        // The rest is as after any sign-out.
        verify(allowances, times(2)).reset()
        assertTrue(sut.mayRestoreSigner { true })
    }

    @Test
    fun `a profile deletion leaves the store while the enrollment can't be read`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.PAYKIT_ENROLLMENT.name) }

        assertFailsWith<KeychainError> { sut.leave(ALICE) }

        verifyBlocking(keychain, never()) { delete(any()) }
        verify(store, never()).delete()
        verifyBlocking(storeBackups, never()) { remove(any(), any()) }
    }

    @Test
    fun `a profile deletion ends also when the store's backup can't be removed`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        for (answer in listOf<suspend () -> Unit>({ throw AppError("offline") }, { awaitCancellation() })) {
            val wallet = installedWallet(service)
            whenever(wallet.leaveDispatch(any())).thenReturn(LeaveOutcome.LEFT)
            whenever(storeBackups.remove(any(), any())).doSuspendableAnswer { answer() }
            val startedAt = testScheduler.currentTime

            service.leave(ALICE)

            assertTrue(testScheduler.currentTime - startedAt <= 5.seconds.inWholeMilliseconds)
        }
        verifyBlocking(storeBackups, times(2)) { remove(any(), any()) }
        verify(store, times(2)).delete()
    }

    @Test
    fun `a profile deletion ends also when the store can't be deleted, and still removes its backup`() = test {
        whenever(installedWallet(sut).leaveDispatch(any())).thenReturn(LeaveOutcome.LEFT)
        whenever(store.delete()).thenThrow(IllegalStateException("disk"))

        sut.leave(ALICE)

        verify(requests).forgetPayments()
        verify(automaticPayments).forgetRemovals()
        verifyBlocking(storeBackups) { remove(ALICE_BYTES, byteArrayOf(1, 2)) }
    }

    @Test
    fun `a wipe that leaves the store fails and still drops what the wallet showed`() = test {
        whenever(store.wipe()).thenThrow(IllegalStateException("disk"))

        assertFailsWith<IllegalStateException> { sut.wipe() }

        verify(requests).forgetPayments()
        verify(paymentChecks).reload()
        verify(usdtContacts).reload()
        verify(receipts).reload()
    }

    @Test
    fun `an identity signed in after a sign-out, a profile deletion or a wipe can restore its signer`() = test {
        for (end in listOf<suspend () -> Unit>({ sut.signOut() }, { sut.leave(ALICE) }, { sut.wipe() })) {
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
    fun `a wallet another signer keeps closed says so for bitkit's own identity too`() = test {
        val answers = listOf(
            WalletException.NotSigner() to true,
            WalletException.SignerRestoreRequired() to true,
            WalletException.EnrollmentUnavailable() to false,
            AppError("offline") to false,
        )
        whenever(pubkyRepo.ensureDispatchSession(any(), any())).thenReturn(Result.success(Unit))
        var answer: Exception? = null
        whenever(pubkyService.publicKeyFromSecret(any())).thenAnswer { throw checkNotNull(answer) }
        for ((error, isManagedElsewhere) in answers) {
            answer = error
            stubRingIdentity()
            assertEquals(OtherSigner.RING.takeIf { isManagedElsewhere }, sut.tryStart(DISPATCH_ORIGIN), "$error")

            whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(null)
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
            assertEquals(OtherSigner.UNKNOWN.takeIf { isManagedElsewhere }, sut.tryStart(DISPATCH_ORIGIN), "$error")
        }
    }

    @Test
    fun `a wallet may open later only when something couldn't be reached`() = test {
        val failures = listOf(
            WalletException.RetryLater(failure("transport")) to true,
            WalletException.OutcomeUnknown(failure("transport_no_answer")) to true,
            VssException.ConnectionException("offline") to true,
            WalletException.UpdateRequired() to false,
            WalletException.NotSigner() to false,
            WalletException.Recovery(failure("certificate_refused")) to false,
            pausedWalletError() to false,
            WalletException.OutcomeUnknown(failure("invalid_response")) to false,
            WalletException.Storage(StorageException.Corrupt()) to false,
        )
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        var answer: Exception? = null
        whenever(pubkyService.publicKeyFromSecret(any())).thenAnswer { throw checkNotNull(answer) }
        for ((error, mayOpenLater) in failures) {
            answer = error
            sut.start(DISPATCH_ORIGIN)
            assertEquals(mayOpenLater, sut.mayOpenLater.value, "$error")
        }

        // A keychain that fails while the session is extended refuses nothing.
        val keychainErrors = listOf(KeychainError.FailedToLoad("key"), AppError(KeychainError.FailedToSave("key")))
        for (error in keychainErrors + PubkyException.Transport("offline")) {
            whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(error))
            sut.start(DISPATCH_ORIGIN)
            assertTrue(sut.mayOpenLater.value, "$error")
            assertFalse(sut.isRefused.value, "$error")
        }

        // A start whose caller goes away tells nothing.
        doSuspendableAnswer { awaitCancellation() }.whenever(pubkyRepo)
            .ensureDispatchSession(eq(SECRET_KEY), any())
        assertNull(withTimeoutOrNull(1.seconds) { sut.tryStart(DISPATCH_ORIGIN) })
        assertTrue(sut.mayOpenLater.value)

        // Nothing is there to open any more.
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        sut.start(DISPATCH_ORIGIN)
        assertFalse(sut.mayOpenLater.value)
    }

    @Test
    fun `nothing is left to open later once a wallet is open or its identity signed out`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        val answer = CompletableDeferred(Result.failure<Unit>(PubkyException.Transport("offline")))
        var answers: CompletableDeferred<Result<Unit>> = answer
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer { answers.await() }
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }

        service.start(DISPATCH_ORIGIN)
        assertTrue(service.mayOpenLater.value)
        service.runIfCurrent(wallet, isCurrent = true)
        assertFalse(service.mayOpenLater.value, "Open")

        service.shutdown()
        answers = CompletableDeferred()
        val overtaken = launch { service.start(DISPATCH_ORIGIN) }
        runCurrent()
        service.runIfCurrent(wallet, isCurrent = true)
        answers.complete(answer.await())
        overtaken.join()
        assertSame(wallet, service.nativeWallet)
        assertFalse(service.mayOpenLater.value, "Opened by another start")

        service.shutdown()
        service.start(DISPATCH_ORIGIN)
        assertTrue(service.mayOpenLater.value)
        service.signOut()
        assertFalse(service.mayOpenLater.value, "Signed out")
    }

    @Test
    fun `a start that a sign-out overtook leaves nothing to open later when it fails`() = feedTest {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, 1))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        // The second one checks the session of a wallet that opened before it.
        for (isOpen in listOf(false, true)) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            if (isOpen) service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
            val asked = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Result<Unit>>()
            whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
                asked.complete(Unit)
                answer.await()
            }
            val overtaken = launch { service.start(DISPATCH_ORIGIN) }
            asked.await()

            service.signOut()
            answer.complete(Result.failure(PubkyException.Transport("offline")))
            overtaken.join()

            assertFalse(service.mayOpenLater.value, "Open: $isOpen")
        }
    }

    @Test
    fun `a start that fails after another one overtook it leaves what that one found out`() = feedTest {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        for (isOpened in listOf(false, true)) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val asked = CompletableDeferred<Unit>()
            val refusal = CompletableDeferred<Result<Unit>>()
            var answer = refusal
            whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
                asked.complete(Unit)
                answer.await()
            }
            val overtaken = launch { service.start(DISPATCH_ORIGIN) }
            asked.await()

            if (isOpened) {
                service.runIfCurrent(wallet, isCurrent = true)
            } else {
                service.shutdown()
                answer = CompletableDeferred(Result.failure(PubkyException.Transport("offline")))
                service.start(DISPATCH_ORIGIN)
            }
            refusal.complete(Result.failure(AppError("refused")))
            overtaken.join()

            assertTrue(service.mayOpenAgain(ALICE), "Opened: $isOpened")
            assertEquals(!isOpened, service.mayOpenLater.value, "Opened: $isOpened")
        }
    }

    @Test
    fun `a start whose session comes after another one overtook it leaves what that one found out`() = feedTest {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, 1))
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        val failures = listOf(PubkyException.Transport("offline") to true, AppError("refused") to false)
        // The second one checks the session of a wallet that opened before it.
        for (isOpen in listOf(false, true)) {
            for ((error, mayOpen) in failures) {
                val service = createSut(StandardTestDispatcher(testScheduler))
                if (isOpen) service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
                val asked = CompletableDeferred<Unit>()
                val session = CompletableDeferred<Result<Unit>>()
                var answer = session
                whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
                    asked.complete(Unit)
                    answer.await()
                }
                val overtaken = launch { service.start(DISPATCH_ORIGIN) }
                asked.await()

                service.shutdown()
                answer = CompletableDeferred(Result.failure(error))
                service.start(DISPATCH_ORIGIN)
                session.complete(Result.success(Unit))
                overtaken.join()

                assertEquals(mayOpen, service.mayOpenLater.value, "Open: $isOpen, $error")
                assertEquals(mayOpen, service.mayOpenAgain(ALICE), "Open: $isOpen, $error")
            }
        }
    }

    @Test
    fun `a start whose key another one replaced leaves what the start for that one found out`() = feedTest {
        var key = SECRET_KEY
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenAnswer { key }
        var asked = CompletableDeferred<Unit>()
        var session = CompletableDeferred<Result<Unit>>()
        whenever(pubkyRepo.ensureDispatchSession(any(), any())).doSuspendableAnswer {
            if (it.getArgument<String>(0) != SECRET_KEY) {
                Result.failure(PubkyException.Transport("offline"))
            } else {
                asked.complete(Unit)
                session.await()
            }
        }
        for (result in listOf<Result<Unit>>(Result.success(Unit), Result.failure(AppError("refused")))) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            key = SECRET_KEY
            asked = CompletableDeferred()
            session = CompletableDeferred()
            val overtaken = launch { service.start(DISPATCH_ORIGIN) }
            asked.await()

            key = "bb"
            service.start(DISPATCH_ORIGIN)
            session.complete(result)
            overtaken.join()

            assertTrue(service.mayOpenLater.value, "$result")
        }
    }

    // The real service, opened as with payments on, whose server refuses each open and asks to wait as [onOpen] says.
    private suspend fun TestScope.refusedService(
        ioDispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
        onOpen: () -> ULong?,
    ): PaykitWalletService {
        val service = createSut(ioDispatcher, timeSource = testScheduler.timeSource)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        whenever(pubkyRepo.signIn).thenReturn(MutableStateFlow(PubkySignIn("pubky-key", 1)))
        whenever(pubkyService.publicKeyFromSecret(any())).thenAnswer {
            val wait = onOpen()
            val limited = mock<WalletFailure> {
                on { code() } doReturn "dispatch_rate_limited"
                on { retryAfterMs() } doReturn wait
            }
            throw WalletException.RetryLater(limited)
        }
        val opened = mock<PaykitWalletService>(defaultAnswer = AdditionalAnswers.delegatesTo<Any>(service))
        doSuspendableAnswer { service.start(DISPATCH_ORIGIN) }.whenever(opened).start()
        doAnswer { backgroundScope.launch { service.start(DISPATCH_ORIGIN) } }.whenever(opened).launchStart()
        return opened
    }

    private fun starter(service: PaykitWalletService): PaykitWalletStarter {
        whenever(lightningRepo.isRecoveryMode).thenReturn(MutableStateFlow(false))
        whenever(lightningRepo.monitoredTypesVersion).thenReturn(MutableStateFlow(0L))
        whenever(backedUpRecords.signerIdMerges).thenReturn(MutableStateFlow(0))
        val connectivity = mock<ConnectivityRepo> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
        }
        val wipeCoordinator = mock<WipeCoordinator> { on { state } doReturn MutableStateFlow(WipeState.Idle) }
        return PaykitWalletStarter(
            { lightningRepo },
            { pubkyRepo },
            { connectivity },
            { service },
            { mock<PrivatePaykitAddressReservationRepo>() },
            { mock<RingSignInRepo>() },
            { mock<PaykitAppsRepo>() },
            { wipeCoordinator },
            { settingsStore },
            { backedUpRecords },
            { mock<BackupRepo>() },
            { walletBackup },
            StandardTestDispatcher(testDispatcher.scheduler),
        ).apply { onForeground() }
    }

    private fun unreachedScreen(service: PaykitWalletService): WalletUnreachedViewModel {
        val ringSignInRepo = mock<RingSignInRepo> {
            on { isWaitingForRing } doReturn MutableStateFlow(false)
            onBlocking { needsApproval() } doReturn false
            onBlocking { isSessionEnded() } doReturn false
        }
        return WalletUnreachedViewModel(mock(), service, pubkyRepo, ringSignInRepo)
    }

    @Test
    fun `an open the server asked to wait with is not tried again before that, by itself or by the user`() = test {
        val opens = mutableListOf<Long>()
        val service = refusedService {
            opens += testScheduler.currentTime
            60_000uL
        }
        val screen = unreachedScreen(service)
        starter(service).start(backgroundScope)
        runCurrent()
        assertEquals(listOf(0L), opens)
        assertTrue(service.mayOpenLater.value)

        advanceTimeBy(5.seconds)
        screen.onClickTryAgain()
        service.launchStart()
        advanceTimeBy(54.seconds)
        assertEquals(listOf(0L), opens, "Opens within the 60 seconds the server asked to wait")
        assertTrue(screen.isWorking.value)
        assertTrue(service.mayOpenLater.value)

        // Both go on then, and the one that comes second keeps to the answer of the first.
        advanceTimeBy(2.seconds)
        assertEquals(listOf(0L, 60_000L), opens)
        assertFalse(screen.isWorking.value)
        assertTrue(screen.isUnreached.value)
    }

    @Test
    fun `a wait the server asks for while the next try is already planned moves that one`() = test {
        val opens = mutableListOf<Long>()
        var wait: ULong? = null
        val service = refusedService {
            opens += testScheduler.currentTime
            wait
        }
        val screen = unreachedScreen(service)
        starter(service).start(backgroundScope)
        // By itself after 1, 2, 4 and 8 seconds, and next after 16.
        advanceTimeBy(16.seconds)
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 15_000L), opens)
        opens.clear()

        wait = 60_000uL
        advanceTimeBy(4.seconds)
        screen.onClickTryAgain()
        advanceTimeBy(59.seconds)
        assertEquals(listOf(20_000L), opens, "Opens within the 60 seconds the server asked to wait")

        advanceTimeBy(2.seconds)
        assertEquals(listOf(20_000L, 80_000L), opens)
    }

    @Test
    fun `the user's own try goes out once the wait is over, and waits for no later one`() = test {
        val opens = mutableListOf<Long>()
        val service = refusedService(testDispatcher) {
            opens += testScheduler.currentTime
            60_000uL
        }
        val screen = unreachedScreen(service)
        service.start()
        advanceTimeBy(5.seconds)

        screen.onClickTryAgain()
        advanceTimeBy(56.seconds)
        assertEquals(listOf(0L, 60_000L), opens)
        assertFalse(screen.isWorking.value)

        // Another start gets a new wait just before the user's try would go out.
        backgroundScope.launch {
            delay(59.seconds)
            service.start()
        }
        screen.onClickTryAgain()
        advanceTimeBy(60.seconds)
        assertEquals(listOf(0L, 60_000L, 120_000L), opens)
        assertFalse(screen.isWorking.value)
    }

    @Test
    fun `a wait holds for the identity and the server it came from, also after a sign-out`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val limited = mock<WalletFailure> { on { retryAfterMs() } doReturn 60_000uL }
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenAnswer { throw WalletException.RetryLater(limited) }
        assertNull(service.tryStart(DISPATCH_ORIGIN))
        assertEquals(60.seconds, service.askedToWait)

        // Another app signs for the next identity, which only an open finds out.
        service.signOut()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenAnswer { throw WalletException.NotSigner() }
        stubRingIdentity()
        assertEquals(OtherSigner.RING, service.tryStart(DISPATCH_ORIGIN))
        assertEquals(Duration.ZERO, service.askedToWait)

        service.signOut()
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        assertNull(service.tryStart(DISPATCH_ORIGIN))
        verifyBlocking(pubkyService) { publicKeyFromSecret(SECRET_KEY) }
        assertEquals(60.seconds, service.askedToWait)
        assertTrue(service.mayOpenLater.value)

        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any()))
            .thenReturn(Result.failure(AppError("offline")))
        assertNull(service.tryStart(DISPATCH_ORIGIN))
        assertEquals(60.seconds, service.askedToWait, "A failure that names no wait ends none")

        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        service.tryStart("https://other.example")
        verifyBlocking(pubkyService, times(2)) { publicKeyFromSecret(SECRET_KEY) }
    }

    @Test
    fun `each identity keeps to its own wait, also after another one was asked to wait`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val waits = mapOf(SECRET_KEY to 60.seconds, "bb" to 90.seconds)
        for ((key, wait) in waits) {
            val limited = mock<WalletFailure> { on { retryAfterMs() } doReturn wait.inWholeMilliseconds.toULong() }
            whenever(pubkyRepo.ensureDispatchSession(eq(key), any())).thenReturn(Result.success(Unit))
            whenever(pubkyService.publicKeyFromSecret(key)).thenAnswer { throw WalletException.RetryLater(limited) }
        }
        repeat(2) { round ->
            for ((key, wait) in waits) {
                whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(key)
                assertNull(service.tryStart(DISPATCH_ORIGIN))
                assertEquals(wait, service.askedToWait, "$round")
                service.signOut()
                assertEquals(Duration.ZERO, service.askedToWait, "It was for the identity before: $round")
            }
        }
        for (key in waits.keys) verifyBlocking(pubkyService) { publicKeyFromSecret(key) }
    }

    @Test
    fun `a wipe ends the waits, also one that came during it, and a sign-out keeps them`() = feedTest {
        val limited = mock<WalletFailure> { on { retryAfterMs() } doReturn 60_000uL }
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        var asks = 0
        var answer = CompletableDeferred<Unit>()
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).doSuspendableAnswer {
            asks++
            answer.await()
            throw WalletException.RetryLater(limited)
        }
        val ends = mapOf<String, suspend (PaykitWalletService) -> Unit>(
            "sign-out" to { it.signOut() },
            "wipe" to { it.wipe() },
        )
        for ((name, end) in ends) {
            for (comesDuringIt in listOf(false, true)) {
                val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
                answer = CompletableDeferred()
                asks = 0
                val start = launch { service.tryStart(DISPATCH_ORIGIN) }
                runCurrent()
                if (!comesDuringIt) answer.complete(Unit)
                runCurrent()
                val ending = launch { end(service) }
                runCurrent()
                answer.complete(Unit)
                joinAll(start, ending)
                assertEquals(1, asks, "$name $comesDuringIt")
                if (name == "wipe") assertEquals(Duration.ZERO, service.askedToWait, "$comesDuringIt")

                service.tryStart(DISPATCH_ORIGIN)
                assertEquals(if (name == "wipe") 2 else 1, asks, "$name $comesDuringIt")
            }
        }
    }

    @Test
    fun `a wait holds also when the start it came for is cancelled before it ends`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val limited = mock<WalletFailure> { on { retryAfterMs() } doReturn 60_000uL }
        stubRingIdentity()
        var isRefused = false
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenAnswer {
            isRefused = true
            throw WalletException.RetryLater(limited)
        }
        // The start asks Ring once more after the refusal, whether the key is still the same.
        var hasRingAnswer = false
        whenever(sharedPubkyClient.ringCredential(RING_PUBKY)).doSuspendableAnswer {
            if (isRefused && !hasRingAnswer) awaitCancellation()
            Result.success(RING_KEY)
        }
        val cancelled = launch { service.tryStart(DISPATCH_ORIGIN) }
        runCurrent()
        assertTrue(isRefused)
        cancelled.cancelAndJoin()
        assertEquals(60.seconds, service.askedToWait, "Known at once, so what comes next can end it")

        hasRingAnswer = true
        isRefused = false
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.tryStart(DISPATCH_ORIGIN) }
        runCurrent()
        assertFalse(isRefused, "The server is asked again within the wait")
        assertEquals(60.seconds, service.askedToWait)
    }

    @Test
    fun `a wallet set up here may open again until a start fails for good`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val enrolled = ringEnrollment()
        val unfinished = PaykitEnrollmentState("00", "00", "00", null, PaykitEnrollmentState.SCOPES, ALICE)
        for (state in listOf(null, unfinished, ringEnrollment(identity = "other"), enrolled.removed())) {
            stubEnrollment(state)
            assertFalse(service.mayOpenAgain(ALICE), "Never set up here, or removed")
        }
        stubEnrollment(enrolled)
        assertTrue(service.mayOpenAgain(ALICE), "Not started yet")

        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        var answer: suspend () -> String = { throw WalletException.UpdateRequired() }
        whenever(pubkyService.publicKeyFromSecret(any())).doSuspendableAnswer { answer() }
        val failures = listOf(
            WalletException.RetryLater(failure("transport")) to true,
            VssException.ConnectionException("offline") to true,
            WalletException.UpdateRequired() to false,
            WalletException.NotSigner() to false,
            WalletException.Storage(StorageException.Corrupt()) to false,
        )
        for ((error, mayOpenAgain) in failures) {
            answer = { throw error }
            service.start(DISPATCH_ORIGIN)
            assertEquals(mayOpenAgain, service.mayOpenAgain(ALICE), "$error")
            val mayHold = service.mayHoldWallet(ALICE, paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN)
            assertTrue(mayHold, "$error")
        }

        answer = { awaitCancellation() }
        val start = launch(start = CoroutineStart.UNDISPATCHED) { service.start(DISPATCH_ORIGIN) }
        runCurrent()
        assertTrue(service.mayOpenAgain(ALICE), "Another start is under way")
        start.cancelAndJoin()
        assertTrue(service.mayOpenAgain(ALICE), "It told nothing")
    }

    @Test
    fun `a wallet set up here may be held until ring removes its app, though nothing opens it`() =
        test {
            suspend fun mayHold() = sut.mayHoldWallet(ALICE, paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN)
            val asked = PaykitEnrollmentState("00", "00", "00", null, PaykitEnrollmentState.SCOPES, ALICE)
            val installed = asked.installed(byteArrayOf(1, 2))
            val next = asked.after(installed.removed())
            whenever(sharedPubkyClient.ringCredential(RING_PUBKY)).thenReturn(Result.failure(AppError("not shared")))

            for (ringPubky in listOf(null, "to.pubky.ring:$RING_PUBKY")) {
                whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(ringPubky)
                for (state in listOf(null, asked, ringEnrollment(identity = BOB))) {
                    stubEnrollment(state)
                    assertFalse(mayHold(), "Never set up here, and no key signs: $ringPubky")
                }
                for (state in listOf(installed, next.installed(byteArrayOf(3, 4)))) {
                    stubEnrollment(state)
                    assertTrue(mayHold(), "Set up here, though no key signs: $ringPubky")
                }
                for (state in listOf(installed.removed(), next)) {
                    stubEnrollment(state)
                    assertEquals(ringPubky == null, mayHold(), "Bitkit enrolls a new app by itself: $ringPubky")
                }
            }
            stubRingSignIn(sessionSecret = null)
            assertFalse(mayHold(), "Pubky Ring hasn't answered")
            stubRingSignIn(sessionSecret = "session")
            assertTrue(mayHold(), "Pubky Ring approved an app still to be installed")

            stubEnrollment(installed)
            assertFalse(sut.mayHoldWallet(ALICE, paymentsAvailable = false, dispatchOrigin = DISPATCH_ORIGIN))
            assertFalse(sut.mayHoldWallet(ALICE, paymentsAvailable = true, dispatchOrigin = null))
            whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))
                .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.PAYKIT_ENROLLMENT.name) }
            for (isOn in listOf(true, false)) {
                isPaykitSwitchOn.value = isOn
                assertFailsWith<KeychainError>("Switched on: $isOn") { mayHold() }
            }
        }

    @Test
    fun `with paykit switched off a wallet that was ever set up here may be held`() = test {
        isPaykitSwitchOn.value = false
        val asked = PaykitEnrollmentState("00", "00", "00", null, PaykitEnrollmentState.SCOPES, ALICE)
        val installed = asked.installed(byteArrayOf(1, 2))
        val next = asked.after(installed.removed())

        for (ringPubky in listOf(null, "to.pubky.ring:$RING_PUBKY")) {
            whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(ringPubky)
            for (state in listOf(installed, installed.removed(), next, next.installed(byteArrayOf(3, 4)))) {
                stubEnrollment(state)
                val mayHold = sut.mayHoldWallet(ALICE, paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN)
                assertTrue(mayHold, "$ringPubky, ${state.appId}, ${state.removedAppId}")
            }
            assertFalse(sut.mayHoldWallet(ALICE, paymentsAvailable = false, dispatchOrigin = DISPATCH_ORIGIN))
            assertFalse(sut.mayHoldWallet(ALICE, paymentsAvailable = true, dispatchOrigin = null))
        }
    }

    @Test
    fun `with paykit switched off a phone where none was ever set up holds no wallet`() = test {
        suspend fun mayHold() = sut.mayHoldWallet(ALICE, paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN)
        val asked = PaykitEnrollmentState("00", "00", "00", null, PaykitEnrollmentState.SCOPES, ALICE)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)

        for (state in listOf(null, asked, ringEnrollment(identity = BOB))) {
            stubEnrollment(state)
            isPaykitSwitchOn.value = true
            assertTrue(mayHold(), "Switched on, one can still be set up: ${state?.identity}")
            isPaykitSwitchOn.value = false
            assertFalse(mayHold(), "${state?.identity}")
        }
    }

    @Test
    fun `a phone that never opened its wallet may get one until another one signs and no backup is left`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        suspend fun mayHold() = service.mayHoldWallet(ALICE, paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        var answer: suspend () -> String = { throw WalletException.NotSigner() }
        whenever(pubkyService.publicKeyFromSecret(any())).doSuspendableAnswer { answer() }
        var backup: () -> PaykitStoreCopy? = { null }
        whenever(storeBackupStore.load(any())).thenAnswer { backup() }
        assertTrue(mayHold(), "Not started yet")

        service.start(DISPATCH_ORIGIN)
        assertFalse(mayHold(), "Another one signs")
        backup = { PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5)) }
        assertTrue(mayHold(), "Another phone with this wallet has an app")
        whenever(storeBackups.isOfDeletedProfile(any())).thenReturn(true)
        assertFalse(mayHold(), "It was of a profile deleted here")
        backup = { throw AppError("offline") }
        assertFailsWith<AppError> { mayHold() }

        backup = { null }
        val passing = listOf(
            WalletException.RetryLater(failure("transport")),
            WalletException.OutcomeUnknown(failure("transport_no_answer")),
            VssException.ConnectionException("offline"),
            AppError("The backup can't be read"),
            WalletException.UpdateRequired(),
            // The signer's ID can still come with the wallet backup, and the next launch may restore it again.
            WalletException.SignerRestoreRequired(),
            PaykitSignerRestoreUsed(),
            WalletException.Recovery(failure("stopped")),
            WalletException.Storage(StorageException.Corrupt()),
        )
        for (error in passing) {
            answer = { throw error }
            service.start(DISPATCH_ORIGIN)
            assertTrue(mayHold(), "$error")
        }

        answer = { throw WalletException.NotSigner() }
        service.start(DISPATCH_ORIGIN)
        assertFalse(mayHold())
        answer = { awaitCancellation() }
        val start = launch(start = CoroutineStart.UNDISPATCHED) { service.start(DISPATCH_ORIGIN) }
        runCurrent()
        assertTrue(mayHold(), "Another start is under way")
        start.cancelAndJoin()
    }

    @Test
    fun `the key ring shares may bring a wallet until another app signs and no backup is left`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        suspend fun mayHold() = service.mayHoldWallet(ALICE, paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN)
        stubRingIdentity()
        var error: Exception = WalletException.RetryLater(failure("transport"))
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenAnswer { throw error }
        var backup: PaykitStoreCopy? = null
        whenever(storeBackupStore.load(any())).thenAnswer { backup }
        val asked = PaykitEnrollmentState("00", "00", "00", null, PaykitEnrollmentState.SCOPES, ALICE)

        for (state in listOf(null, asked)) {
            stubEnrollment(state)
            assertTrue(mayHold(), "Not started yet")
        }
        assertFalse(service.start(DISPATCH_ORIGIN))
        assertTrue(mayHold(), "The start can work the next time")

        error = WalletException.NotSigner()
        assertTrue(service.start(DISPATCH_ORIGIN))
        assertFalse(mayHold(), "Another app signs")
        backup = PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5))
        assertTrue(mayHold(), "Another phone with this wallet has an app")
        backup = null
        service.signOut()
        assertTrue(mayHold(), "Not started yet since the sign-out")

        error = WalletException.RetryLater(failure("transport"))
        assertFalse(service.start(DISPATCH_ORIGIN))
        stubEnrollment(asked.installed(byteArrayOf(1, 2)).removed())
        assertFalse(mayHold(), "Ring removed the app, and the key brings no other one")
    }

    @Test
    fun `a wallet a newer version signed for asks for an update, whoever holds the key`() = test {
        whenever(pubkyRepo.ensureDispatchSession(any(), any())).thenReturn(Result.success(Unit))
        whenever(pubkyService.publicKeyFromSecret(any())).thenAnswer { throw WalletException.UpdateRequired() }
        stubRingIdentity()
        assertEquals(OtherSigner.NEWER, sut.tryStart(DISPATCH_ORIGIN))
        assertFalse(sut.start(DISPATCH_ORIGIN))

        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        assertEquals(OtherSigner.NEWER, sut.tryStart(DISPATCH_ORIGIN))

        assertIs<WalletException.UpdateRequired>(OtherSigner.NEWER.error())
        assertIs<WalletException.NotSigner>(OtherSigner.RING.error())
        assertIs<WalletException.NotSigner>(OtherSigner.UNKNOWN.error())
    }

    @Test
    fun `a start that waited for another takes its answer that ring manages the identity`() = feedTest {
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
        val mayHold = sut.mayHoldWallet(ALICE, paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN)
        assertFalse(mayHold, "Both know that another app signs")

        // A later one, as of the user's retry, asks again.
        assertTrue(sut.start(DISPATCH_ORIGIN))
        verifyBlocking(pubkyService, times(2)) { publicKeyFromSecret(RING_KEY) }
    }

    @Test
    fun `a start doesn't take the answer that ring manages the identity whose key its own replaced`() = feedTest {
        val sut = createSut(testDispatcher)
        stubRingIdentity()
        val answer = CompletableDeferred<Unit>()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).doSuspendableAnswer {
            answer.await()
            throw WalletException.NotSigner()
        }
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenAnswer { throw AppError("stops here") }
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))

        val replaced = async { sut.tryStart(DISPATCH_ORIGIN) }
        runCurrent()
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        val next = async { sut.tryStart(DISPATCH_ORIGIN) }
        runCurrent()
        answer.complete(Unit)

        assertEquals(OtherSigner.RING, replaced.await())
        assertNull(next.await())
        verifyBlocking(pubkyService) { publicKeyFromSecret(SECRET_KEY) }
    }

    @Test
    fun `a start doesn't take the answer that ring manages an identity whose key was replaced after it`() = feedTest {
        val sut = createSut(testDispatcher)
        stubRingIdentity()
        val answer = CompletableDeferred<Unit>()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).doSuspendableAnswer {
            answer.await()
            throw WalletException.NotSigner()
        }
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenAnswer { throw AppError("stops here") }
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))

        val refused = async { sut.tryStart(DISPATCH_ORIGIN) }
        runCurrent()
        val next = async { sut.tryStart(DISPATCH_ORIGIN) }
        runCurrent()
        // The one that waited reads the switch, then the key, once it has the answer.
        val switchOn = flow {
            whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(null)
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
            emit(true)
        }
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(switchOn)
        answer.complete(Unit)

        assertEquals(OtherSigner.RING, refused.await())
        assertNull(next.await())
        verifyBlocking(pubkyService) { publicKeyFromSecret(SECRET_KEY) }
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
        whenever(store.exists).thenReturn(true)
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

    @Test
    fun `a start that drops the app ring approved ensures the identity's own session`() = test {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenAnswer { throw AppError("stops here") }
        val otherScopes = PaykitEnrollmentState("00", "00", "00", "0102", "pay", ALICE, "ring_session")
        val cases = listOf(otherScopes to true, ringEnrollment() to false)
        for ((index, case) in cases.withIndex()) {
            val (saved, hasStore) = case
            whenever(store.exists).thenReturn(hasStore)
            stubEnrollment(saved)

            sut.start(DISPATCH_ORIGIN)

            verifyBlocking(pubkyRepo, times(index + 1)) { ensureDispatchSession(eq(RING_KEY), any()) }
        }
    }

    @Test
    fun `the app after a restored one that ring removed enrolls without the session of that one`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))

        withRemovedRingApp {
            assertNull(service.tryStart(DISPATCH_ORIGIN))

            assertSame(enrolled, service.nativeWallet)
            // Each host keeps the session it was made with.
            assertEquals(2, hosts().size)
            val (first, second) = hosts()
            verifyBlocking(first, never()) { completeEnrollment(any()) }
            inOrder(removed, second) {
                verifyBlocking(removed) { shutdown() }
                verifyBlocking(second) { completeEnrollment(any()) }
            }
            assertEquals("0304", enrollment()?.appId)
        }
    }

    @Test
    fun `an app that ring removed is not restored again by the start that found it`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        whenever(storeBackupStore.load(any())).thenReturn(PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5)))

        withRemovedRingApp {
            service.start(DISPATCH_ORIGIN)

            assertSame(enrolled, service.nativeWallet)
            hosts().forEach { verifyBlocking(it, never()) { restore(any(), any()) } }
        }
    }

    @Test
    fun `the app after one that ring removed enrolls once the identity's own session is ensured`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        whenever(storeBackupStore.load(any())).thenReturn(PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5)))

        withRemovedRingApp {
            var answer = Result.failure<Unit>(PubkyException.Transport("offline"))
            whenever(pubkyRepo.ensureDispatchSession(eq(RING_KEY), any())).doSuspendableAnswer { answer }
            service.start(DISPATCH_ORIGIN)
            assertNull(service.nativeWallet)
            assertTrue(service.mayOpenLater.value)

            answer = Result.success(Unit)
            service.start(DISPATCH_ORIGIN)

            assertSame(enrolled, service.nativeWallet)
            hosts().forEach { verifyBlocking(it, never()) { restore(any(), any()) } }
            inOrder(removed, pubkyRepo, hosts().last()) {
                verifyBlocking(removed) { shutdown() }
                verifyBlocking(pubkyRepo, times(2)) { ensureDispatchSession(eq(RING_KEY), any()) }
                verifyBlocking(hosts().last()) { completeEnrollment(any()) }
            }
        }
    }

    @Test
    fun `an app opened here before that ring removed until it is taken back is followed by one like that too`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val copy = PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5))
            whenever(storeBackupStore.load(any())).thenReturn(copy)

            withRemovedRingApp(isTakenBack = true) {
                save(ringEnrollment())
                service.runIfCurrent(pausedWallet(), isCurrent = true)
                runCurrent()

                assertTrue(service.useThisPhone { service.start(DISPATCH_ORIGIN) }.isSuccess)

                assertSame(enrolled, service.nativeWallet)
                inOrder(removed, pubkyRepo, hosts().last()) {
                    verifyBlocking(removed) { shutdown() }
                    verifyBlocking(pubkyRepo) { ensureDispatchSession(eq(RING_KEY), any()) }
                    verifyBlocking(hosts().last()) { completeEnrollment(any()) }
                }
            }
        }

    @Test
    fun `a stop or sign-out while the session of the app after a removed one is ensured wins`() = feedTest {
        for (end in listOf<suspend (PaykitWalletService) -> Unit>({ it.shutdown() }, { it.signOut() })) {
            val service = createSut(StandardTestDispatcher(testScheduler))

            withRemovedRingApp {
                // Needs the wallet's lock, while a sign-out holds the one this call takes.
                whenever(pubkyRepo.ensureDispatchSession(eq(RING_KEY), any())).doSuspendableAnswer {
                    end(service)
                    Result.success(Unit)
                }

                assertNotNull(withTimeoutOrNull(1.minutes) { service.start(DISPATCH_ORIGIN) })

                assertNull(service.nativeWallet)
                hosts().forEach { verifyBlocking(it, never()) { completeEnrollment(any()) } }
            }
        }
    }

    @Test
    fun `a start that finds a removed app twice ends, and leaves the rest to the next one`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))

        withRemovedRingApp {
            whenever(pubkyRepo.ensureDispatchSession(eq(RING_KEY), any())).doSuspendableAnswer {
                save(restored)
                Result.success(Unit)
            }

            assertNotNull(withTimeoutOrNull(1.minutes) { service.start(DISPATCH_ORIGIN) })

            assertNull(service.nativeWallet)
            verifyBlocking(removed, times(2)) { shutdown() }
            verifyBlocking(pubkyRepo, times(1)) { ensureDispatchSession(any(), any()) }
        }
    }

    private class RemovedRingApp(
        val removed: NativeWallet,
        val enrolled: NativeWallet,
        val restored: PaykitEnrollmentState,
        val hosts: () -> List<WalletHost>,
        val enrollment: () -> PaykitEnrollmentState?,
        val save: (PaykitEnrollmentState) -> Unit,
    )

    /**
     * Runs [block] where Ring removed the restored app that opens next, or with [isTakenBack] the one that is taken
     * back from another phone. One restored again can't be read.
     */
    private suspend fun withRemovedRingApp(
        isTakenBack: Boolean = false,
        block: suspend RemovedRingApp.() -> Unit,
    ) {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        whenever(store.exists).thenReturn(true)
        val restored = ringEnrollment().restored(byteArrayOf(1, 2), missingSignerId = null)
        var saved: String? = Json.encodeToString(restored)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenAnswer { saved }
        whenever(keychain.delete(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenAnswer { saved = null }
        whenever(keychain.upsertString(eq(Keychain.Key.PAYKIT_ENROLLMENT.name), any()))
            .thenAnswer { saved = it.getArgument(1) }
        val removed = mock<NativeWallet>()
        whenever(removed.receive()).doSuspendableAnswer { throw removal() }
        val restoredAgain = mock<NativeWallet>()
        var isReadOnce = false
        stubReads(restoredAgain) {
            if (isReadOnce) awaitCancellation()
            isReadOnce = true
            throw WalletException.RetryLater(failure("transport"))
        }
        val enrolled = mock<NativeWallet>()
        stubReads(enrolled) { awaitCancellation() }

        // Both are objects of the native library, which unit tests lack.
        val hosts = mockConstruction(WalletHost::class.java) { host, _ ->
            host.stub {
                onBlocking { load(any()) } doReturn removed
                onBlocking { restore(any(), any()) } doReturn if (isTakenBack) removed else restoredAgain
                onBlocking { completeEnrollment(any()) } doReturn enrolled
            }
        }
        val enrollments = mockConstruction(WalletEnrollment::class.java) { enrollment, _ ->
            enrollment.stub {
                onBlocking { beginEnrollment(any(), any()) } doReturn NEW_APP
                // Has the app of this reference opened, without an approval.
                onBlocking { prepareEnrollment(any(), any(), any(), any(), any(), any()) } doSuspendableAnswer {
                    throw WalletException.EnrollmentUnavailable()
                }
            }
        }
        hosts.use {
            enrollments.use {
                RemovedRingApp(
                    removed = removed,
                    enrolled = enrolled,
                    restored = restored,
                    hosts = hosts::constructed,
                    enrollment = { saved?.let { Json.decodeFromString<PaykitEnrollmentState>(it) } },
                    save = { saved = Json.encodeToString(it) },
                ).block()
            }
        }
    }

    @Test
    fun `a sign-out forgets the session ring granted, and the app then opens with the identity's own`() = test {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenAnswer { throw AppError("stops here") }
        stubEnrollment(ringEnrollment())
        val saved = argumentCaptor<String>()

        sut.signOut()

        verifyBlocking(keychain) { upsertString(eq(Keychain.Key.PAYKIT_ENROLLMENT.name), saved.capture()) }
        assertFalse("ringSession" in saved.firstValue)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(saved.firstValue)
        assertEquals("0102", Json.decodeFromString<PaykitEnrollmentState>(saved.firstValue).appId)
        sut.start(DISPATCH_ORIGIN)
        verifyBlocking(pubkyRepo) { ensureDispatchSession(eq(RING_KEY), any()) }
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_ENROLLMENT.name) }
    }

    @Test
    fun `an app ring removed never opens again, and ring is asked without a session or a key check`() = test {
        stubRingIdentity()
        stubEnrollment(ringEnrollment().removed())

        assertTrue(sut.isRemovedByRing())
        assertTrue(sut.start(DISPATCH_ORIGIN))

        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        verifyBlocking(pubkyService, never()) { publicKeyFromSecret(any()) }
        assertFalse(sut.canOpen(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(store.exists).thenReturn(true)
        var wakes = 0
        assertNull(sut.openForWake { mock<NativeWallet>().also { wakes++ } })
        assertEquals(0, wakes)
        verifyBlocking(keychain, never()) { delete(any()) }
        verify(store, never()).delete()
    }

    @Test
    fun `a start that can't read once whether ring removed bitkit is tried again unless damaged`() = test {
        stubRingIdentity()
        // At the start's first look, or at the one after the session was refused.
        listOf(true, false).flatMap { listOf(it to false, it to true) }.forEach { (failsAtFirst, isDamaged) ->
            val case = "At first: $failsAtFirst, damaged: $isDamaged"
            var isUnreadable = failsAtFirst
            var state = ringEnrollment()
            keepEnrollment(null) {
                if (!isUnreadable) return@keepEnrollment state
                if (isDamaged) Json.decodeFromString<PaykitEnrollmentState>("{}")
                throw KeychainError.FailedToLoad(Keychain.Key.PAYKIT_ENROLLMENT.name)
            }
            whenever(pubkyRepo.ensureDispatchSession(eq(RING_KEY), any())).doSuspendableAnswer {
                isUnreadable = true
                Result.failure(AppError("refused"))
            }

            assertFalse(sut.start(DISPATCH_ORIGIN), case)
            // Damaged, it stays so: nothing starts it again by itself.
            assertEquals(!isDamaged, sut.mayOpenLater.value, case)
            assertEquals(isDamaged, sut.isRefused.value, case)
            assertTrue(runCatching { sut.isRemovedByRing(RING_PUBKY) }.isFailure, case)

            isUnreadable = false
            state = state.removed()
            assertTrue(sut.start(DISPATCH_ORIGIN), case)
        }
    }

    @Test
    fun `a removal stands after a sign-out, only for its own identity, until ring approves again`() = test {
        stubEnrollment(ringEnrollment().removed())
        assertTrue(sut.isRemovedByRing(RING_PUBKY))
        assertFalse(sut.isRemovedByRing(BOB))
        assertFalse(sut.isRemovedByRing())

        stubRingSignIn(sessionSecret = null)
        assertTrue(sut.isRemovedByRing(RING_PUBKY))
        stubRingSignIn(sessionSecret = "new_session")
        assertFalse(sut.isRemovedByRing(RING_PUBKY))

        for (kept in listOf(null, ringEnrollment())) {
            stubEnrollment(kept)
            assertFalse(sut.isRemovedByRing(RING_PUBKY))
        }
    }

    @Test
    fun `what a removed app left stays when ring approves a new one`() = test {
        whenever(store.exists).thenReturn(true)
        val stateStore = mock<PaykitEnrollmentStateStore>()
        for (left in listOf(ringEnrollment().removed(), PaykitEnrollmentState.fresh(ALICE).revoked())) {
            whenever(stateStore.load()).thenReturn(left)

            assertEquals(true, sut.resumableEnrollment(stateStore, ALICE)?.isRemoved)
        }

        verifyBlocking(stateStore, never()) { delete() }
        verify(store, never()).delete()
    }

    @Test
    fun `that another installation signs for a ring identity stays known, also through a sign-out`() = test {
        stubRingIdentity()
        var error: Exception = WalletException.NotSigner()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenAnswer { throw error }
        for (answer in listOf(error, WalletException.SignerRestoreRequired())) {
            error = answer
            keepEnrollment(PaykitEnrollmentState.fresh(ALICE))
            assertFalse(sut.isManagedByRing(), "$error")
            assertFalse(sut.needsApproval(RING_PUBKY), "$error")

            assertTrue(sut.start(DISPATCH_ORIGIN))
            sut.signOut()

            assertTrue(sut.isManagedByRing(RING_PUBKY), "$error")
            assertTrue(sut.needsApproval(RING_PUBKY), "$error")
            assertFalse(sut.isRemovedByRing(RING_PUBKY), "$error")
            assertFalse(sut.isManagedByRing(BOB) || sut.needsApproval(BOB), "$error")
        }
        // An approval that waits is finished, not asked for again.
        stubRingSignIn(sessionSecret = "new_session")
        assertTrue(sut.isManagedByRing(RING_PUBKY))
        assertFalse(sut.needsApproval(RING_PUBKY))
    }

    @Test
    fun `an app that is installed needs no approval, also while its signer or its store is missing`() = test {
        stubRingIdentity()
        val elsewhere = PaykitEnrollmentState.fresh(ALICE).signedElsewhere()
        val installed = listOf(
            ringEnrollment(),
            ringEnrollment().refused("aside"),
            elsewhere.restored(byteArrayOf(1, 2), missingSignerId = byteArrayOf(5, 6)),
        )

        keepEnrollment(elsewhere)
        assertTrue(sut.needsApproval(RING_PUBKY))
        for (state in installed) {
            keepEnrollment(state)
            assertFalse(sut.needsApproval(RING_PUBKY), "$state")
        }
    }

    @Test
    fun `an outage doesn't say who signs, and an identity made in bitkit is never one of ring's`() = test {
        stubRingIdentity()
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE))
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenAnswer { throw AppError("offline") }
        assertNull(sut.tryStart(DISPATCH_ORIGIN))

        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenAnswer { throw WalletException.NotSigner() }
        assertEquals(OtherSigner.UNKNOWN, sut.tryStart(DISPATCH_ORIGIN))

        assertEquals(false, savedEnrollment()?.isManagedByRing)
        assertFalse(sut.isManagedByRing())
    }

    @Test
    fun `an identity signed out and chosen again without a revoke opens the same app, without ring`() = feedTest {
        stubRingIdentity()
        installUnreadable(ringEnrollment())
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(publicEndpoints.isTakenDown).thenReturn(true)
        val service = createSut(StandardTestDispatcher(testScheduler))
        service.signOut()
        assertNull(savedEnrollment()?.ringSession)
        assertTrue(service.isManagedByRing(RING_PUBKY))
        assertFalse(service.needsApproval(RING_PUBKY))
        val wallet = openWallet()

        withHost(onLoad = { wallet }) { host, enrollment ->
            assertFalse(service.start(DISPATCH_ORIGIN))
            runCurrent()

            assertSame(wallet, service.nativeWallet)
            verifyBlocking(host) { load(argThat { contentEquals(byteArrayOf(1, 2)) }) }
            verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
        }
        assertEquals("0102", savedEnrollment()?.appId)
        // What it asked for stays open.
        verify(requests, never()).onAppRemoved(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `a sign-in the user ended in ring is out as after a removal, over restarts`() = feedTest {
        stubRingIdentity()
        whenever(store.exists).thenReturn(true)
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        val approvedAgain = PaykitEnrollmentState.fresh(ALICE).withRingSession("new_session")
            .after(ringEnrollment().revoked()).installed(byteArrayOf(3, 4))
        val ended = listOf(ringEnrollment(), approvedAgain, PaykitEnrollmentState.fresh(ALICE).signedElsewhere())
        for (state in ended) {
            clearInvocations(pubkyRepo, requests)
            keepEnrollment(state)
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = if (state.appId != null) runningWallet(service) else null
            assertFalse(service.isRemovedByRing())
            assertEquals(state.ringSession, service.ringGrant(RING_PUBKY)?.sessionSecret)
            assertNull(service.ringGrant(BOB))

            repeat(2) { service.onSignInRevoked(RING_PUBKY) }
            assertEquals(wallet, service.nativeWallet)
            verify(requests).forgetActions()
            runCurrent()

            assertNull(service.nativeWallet)
            assertNull(savedEnrollment()?.ringSession)
            verifyBlocking(pubkyRepo, times(1)) { disconnectRemovedIdentity(RING_PUBKY) }
            if (wallet != null) {
                verifyBlocking(wallet) { shutdown() }
                verify(requests).onAppRemoved(checkNotNull(state.appId), wallet = null, endsSent = false)
            }
            // The identity may still list the app, so nothing that went out ends.
            verify(requests, times(if (wallet == null) 0 else 1)).onAppRemoved(any(), anyOrNull(), any(), any())
            repeat(2) {
                val restarted = createSut(StandardTestDispatcher(testScheduler))
                assertTrue(restarted.isRemovedByRing() && restarted.needsApproval(RING_PUBKY))
                assertEquals(OtherSigner.RING, restarted.tryStart(DISPATCH_ORIGIN))
                var wakes = 0
                assertNull(restarted.openForWake { mock<NativeWallet>().also { wakes++ } })
                assertEquals(0, wakes)
                assertNull(restarted.nativeWallet)
            }
            verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
        }
        verify(store, never()).delete()
        verify(store, never()).setAside(any())
    }

    @Test
    fun `a sign-in the user ended in ring brings nothing of a wiped wallet back`() = feedTest {
        stubRingIdentity()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        // What waits for its save as a wipe begins.
        stubRingSignIn(sessionSecret = "ring_session", appId = "0102") {
            KeychainPaykitEnrollmentStateStore.beginWipe()
        }
        val service = createSut(StandardTestDispatcher(testScheduler))
        keepEnrollment(ringEnrollment())
        val enrollment = checkNotNull(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))

        service.tearingDown { service.onSignInRevoked(RING_PUBKY) }
        runCurrent()
        assertEquals(enrollment, keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name), "During it")
        service.onSignInRevoked(RING_PUBKY)
        runCurrent()
        assertEquals(enrollment, keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name), "Begun before it")
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }

        service.onSignInRevoked(RING_PUBKY)
        assertEquals(true, savedEnrollment()?.isRemoved, "Of a wallet that is still there")
    }

    // The wallet can wait long for a server that doesn't answer, and the user go back to Ring meanwhile.
    @Test
    fun `an app ring approves while the wallet of the one before closes opens, and its identity stays`() = feedTest {
        stubRingIdentity()
        whenever(store.exists).thenReturn(true)
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(true)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        keepEnrollment(ringEnrollment())
        val service = createSut(StandardTestDispatcher(testScheduler))
        // What [PubkyRepo] asks before it disconnects the identity.
        val isRemoved = mutableListOf<Boolean>()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).doSuspendableAnswer {
            isRemoved += service.isRemovedByRing(RING_PUBKY)
            Result.success(Unit)
        }
        val answer = CompletableDeferred<Unit>()
        runningWallet(service) { whenever(it.shutdown()).doSuspendableAnswer { answer.await() } }
        service.onSignInRevoked(RING_PUBKY)
        runCurrent()
        assertTrue(service.isRemovedByRing())

        stubRingSignIn(sessionSecret = "new_session")
        val enrolled = openWallet()
        withHost(onLoad = { error("It never opens again") }, enrolled = enrolled) { _, _ ->
            val start = launch { service.tryStart(DISPATCH_ORIGIN) }
            runCurrent()
            assertNull(service.nativeWallet)
            answer.complete(Unit)
            start.join()
        }
        runCurrent()

        assertSame(enrolled, service.nativeWallet)
        assertEquals("0304", savedEnrollment()?.appId)
        assertEquals(listOf(false), isRemoved)
    }

    @Test
    fun `what follows the end of an app leaves the wallet of the next one open`() = feedTest {
        stubRingIdentity()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        keepEnrollment(ringEnrollment())
        val service = createSut(StandardTestDispatcher(testScheduler))
        service.onSignInRevoked(RING_PUBKY)

        // Ring approved Bitkit again before the rest began.
        val next = PaykitEnrollmentState.fresh(ALICE).withRingSession("new_session")
            .after(checkNotNull(savedEnrollment())).installed(byteArrayOf(3, 4))
        keepEnrollment(next)
        val wallet = runningWallet(service)
        runCurrent()

        assertSame(wallet, service.nativeWallet)
        verifyBlocking(wallet, never()) { shutdown() }
        // That also ends requests that name no app, which can be the next one's by now.
        verify(requests, never()).onAppRemoved("0102", wallet = null, endsSent = false)
    }

    // That one can open right as the end still finds the marker of the app before.
    @Test
    fun `the end of an app refuses no payment of the wallet that opened for the next one`() = feedTest {
        stubRingIdentity()
        stubInvoice()
        whenever(rails.payLightning(any(), any(), anyOrNull(), any(), any(), any()))
            .doSuspendableAnswer { throw PaykitRailNotSent("no route") }
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        keepEnrollment(ringEnrollment())
        val service = createSut(StandardTestDispatcher(testScheduler))
        runningWallet(service)
        runCurrent()
        service.onSignInRevoked(RING_PUBKY)
        val removed = checkNotNull(savedEnrollment())
        val next = PaykitEnrollmentState.fresh(ALICE).withRingSession("new_session").after(removed)
            .installed(byteArrayOf(3, 4))
        var marker = removed
        var method: PaykitWalletPaymentMethod? = null
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenAnswer {
            val found = marker
            if (found == removed) {
                marker = next
                launch { service.shutdown() }
                runCurrent()
                method = service.paymentMethod()
            }
            Json.encodeToString(found)
        }
        runCurrent()

        assertEquals(MethodOutcome.Failed, checkNotNull(method).pay(payment("first")))
    }

    @Test
    fun `the end of an app overtakes no start, which opens the next one ring approved`() = feedTest {
        stubRingIdentity()
        whenever(store.exists).thenReturn(true)
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(true)
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        keepEnrollment(ringEnrollment())
        val key = CompletableDeferred<Unit>()
        whenever(sharedPubkyClient.ringCredential(RING_PUBKY)).doSuspendableAnswer {
            key.await()
            Result.success(RING_KEY)
        }
        val service = createSut(StandardTestDispatcher(testScheduler))
        val enrolled = openWallet()

        withHost(onLoad = { error("It never opens again") }, enrolled = enrolled) { _, _ ->
            val start = launch { service.tryStart(DISPATCH_ORIGIN) }
            runCurrent()
            service.onSignInRevoked(RING_PUBKY)
            stubRingSignIn(sessionSecret = "new_session")
            runCurrent()
            key.complete(Unit)
            start.join()
        }

        assertSame(enrolled, service.nativeWallet)
        assertEquals("0304", savedEnrollment()?.appId)
    }

    // Bitkit keeps the approval of the app it installed until the relay deleted its copy.
    @Test
    fun `a sign-in the user ended in ring is out with the approval of its app still kept, not with a later one`() =
        feedTest {
            stubRingIdentity()
            whenever(store.exists).thenReturn(true)
            whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
            for ((approvedAppId, isOut) in listOf("0102" to true, "0304" to false)) {
                keepEnrollment(ringEnrollment())
                stubRingSignIn(sessionSecret = "ring_session", appId = approvedAppId)
                val service = createSut(StandardTestDispatcher(testScheduler))
                assertTrue(service.isManagedByRing(), approvedAppId)

                service.onSignInRevoked(RING_PUBKY)
                runCurrent()

                val restarted = createSut(StandardTestDispatcher(testScheduler))
                assertEquals(isOut, restarted.isRemovedByRing(), approvedAppId)
                assertEquals(isOut, restarted.needsApproval(RING_PUBKY), approvedAppId)
                // The user's next try goes on with an approval that is still kept, without asking Ring.
                assertEquals(!isOut, restarted.ringSignIn.isOpenFor(RING_PUBKY), approvedAppId)
                assertEquals("0102", savedEnrollment()?.removedAppId)
            }
        }

    // Ring can answer while it is in front, and the user end Bitkit's sign-in before returning.
    @Test
    fun `an approval taken back before its use installs nothing, and bitkit is out over restarts`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.disconnectRemovedIdentity(ALICE)).thenReturn(Result.success(Unit))
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        val removed = ringEnrollment().removed()
        val signedElsewhere = PaykitEnrollmentState.fresh(ALICE).signedElsewhere()
        for (state in listOf(null, ringEnrollment(BOB), removed, signedElsewhere)) {
            clearInvocations(pubkyRepo)
            keepEnrollment(state)
            stubRingSignIn(sessionSecret = "new_session")
            val service = createSut(StandardTestDispatcher(testScheduler))
            assertTrue(service.isManagedByRing())
            assertFalse(service.isRemovedByRing() || service.needsApproval(RING_PUBKY))

            withHost(onLoad = { error("Nothing is installed") }, enrolled = openWallet()) { host, _ ->
                assertEquals(OtherSigner.RING, service.tryStart(DISPATCH_ORIGIN))
                runCurrent()
                verifyBlocking(host, never()) { completeEnrollment(any()) }
            }

            assertNull(service.nativeWallet)
            verifyBlocking(pubkyRepo, times(1)) { disconnectRemovedIdentity(ALICE) }
            val restarted = createSut(StandardTestDispatcher(testScheduler))
            assertTrue(restarted.isRemovedByRing() && restarted.needsApproval(RING_PUBKY))
            // The next try asks Ring.
            assertFalse(restarted.ringSignIn.isOpenFor(RING_PUBKY))
        }
        verifyBlocking(pubkyRepo, never()) { ensureDispatchSession(any(), any()) }
    }

    // With an approval the identity counts as approved again, and would stay signed in.
    @Test
    fun `an approval taken back is gone before the identity is disconnected`() = test {
        stubRingIdentity()
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        val service = createSut(testDispatcher)
        val isRemoved = mutableListOf<Boolean>()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).doSuspendableAnswer {
            isRemoved += service.isRemovedByRing(RING_PUBKY)
            Result.success(Unit)
        }
        for (state in listOf(null, ringEnrollment(), ringEnrollment().removed())) {
            isRemoved.clear()
            keepEnrollment(state)
            stubRingSignIn(sessionSecret = "new_session")

            assertEquals(RingApproval.ENDED, service.checkApproval(RING_PUBKY))

            assertEquals(listOf(true), isRemoved, "${state?.appId}")
        }
    }

    @Test
    fun `the payments that may have gone out are read for the identity of the open wallet`() = feedTest {
        val identity = ByteArray(32) { 7 }
        val check = PaykitPaymentCheck(attemptId = "a")
        whenever(leftRecords.paymentChecks(identity)).thenReturn(listOf(check))
        val service = createSut(StandardTestDispatcher(testScheduler))
        assertFailsWith<PaykitWalletClosedError>("Nothing says whose they are") { service.warnedPayments() }

        runningWallet(service) { whenever(it.identity()).thenReturn(identity) }

        assertEquals(listOf(check), service.warnedPayments())
    }

    @Test
    fun `an approval found ended leaves alone the app of a newer one, installed before that got the lock`() = feedTest {
        stubRingIdentity()
        keepEnrollment(ringEnrollment())
        stubRingSignIn(sessionSecret = "new_session")
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val approval = CompletableDeferred<RingApproval?>()

        whileClosing(service) {
            launch { approval.complete(service.checkApproval(RING_PUBKY)) }
            runCurrent()
            stubRingSignIn(sessionSecret = "newer_session", appId = "0506")
            keepEnrollment(
                PaykitEnrollmentState.fresh(ALICE).withRingSession("newer_session").installed(byteArrayOf(5, 6)),
            )
        }

        assertNull(approval.await(), "The caller goes on with the newer one")
        assertEquals("newer_session", savedEnrollment()?.ringSession)
        assertFalse(service.isRemovedByRing(RING_PUBKY))
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `an approval found ended takes out its app, installed and no longer kept once that got the lock`() = feedTest {
        stubRingIdentity()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        keepEnrollment(ringEnrollment())
        stubRingSignIn(sessionSecret = "new_session")
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        val service = createSut(StandardTestDispatcher(testScheduler))

        whileClosing(service) {
            launch { service.checkApproval(RING_PUBKY) }
            runCurrent()
            keepEnrollment(
                PaykitEnrollmentState.fresh(ALICE).withRingSession("new_session").installed(byteArrayOf(3, 4)),
            )
            keychain.delete(Keychain.Key.PAYKIT_RING_SIGN_IN.name)
        }

        assertTrue(service.isRemovedByRing(RING_PUBKY) && service.needsApproval(RING_PUBKY))
        verifyBlocking(pubkyRepo) { disconnectRemovedIdentity(RING_PUBKY) }
    }

    @Test
    fun `an approval taken back goes also when the removal is recorded by another caller meanwhile`() = test {
        stubRingIdentity()
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        val (installed, removed) = listOf(ringEnrollment(), ringEnrollment().removed()).map { Json.encodeToString(it) }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(installed, removed)
        stubRingSignIn(sessionSecret = "new_session")

        assertEquals(RingApproval.ENDED, sut.checkApproval(RING_PUBKY))

        assertNull(sut.ringSignIn.grant(RING_PUBKY))
        assertTrue(sut.isRemovedByRing(RING_PUBKY))
    }

    // As the connection changes, which ends the restore of the session that asked.
    @Test
    fun `an approval found ended goes also when its caller is cancelled while it waits for the lock`() = feedTest {
        stubRingIdentity()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        keepEnrollment(ringEnrollment())
        stubRingSignIn(sessionSecret = "new_session")
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        val service = createSut(StandardTestDispatcher(testScheduler))

        whileClosing(service) {
            val check = launch { service.checkApproval(RING_PUBKY) }
            runCurrent()
            check.cancelAndJoin()
        }

        assertTrue(service.isRemovedByRing(RING_PUBKY) && service.needsApproval(RING_PUBKY))
        assertFalse(service.ringSignIn.isOpenFor(RING_PUBKY))
        verifyBlocking(pubkyRepo) { disconnectRemovedIdentity(RING_PUBKY) }
    }

    @Test
    fun `an approval found ended during a wipe writes nothing once the keychain is empty`() = feedTest {
        stubRingIdentity()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        keepEnrollment(ringEnrollment())
        val (answered, deleted) = List(2) { CompletableDeferred<Unit>() }
        stubRingSignIn(sessionSecret = "new_session", appId = "0102") { deleted.await() }
        whenever(pubkyService.isAppGrantStanding("new_session", "0102")).doSuspendableAnswer {
            answered.await()
            false
        }
        val service = createSut(StandardTestDispatcher(testScheduler))
        val check = async { service.checkApproval(RING_PUBKY) }
        runCurrent()

        service.tearingDown {
            answered.complete(Unit)
            runCurrent()
            // As the wipe leaves the keychain.
            keepEnrollment(null)
            deleted.complete(Unit)
            runCurrent()
        }

        assertNull(savedEnrollment())
        assertNull(check.await())
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `an approval taken back before anybody signed in with it changes nothing for another identity`() = test {
        keepEnrollment(ringEnrollment(BOB))
        stubRingSignIn(sessionSecret = "new_session")
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)

        assertEquals(RingApproval.ENDED, sut.checkApproval(RING_PUBKY))

        assertNull(sut.checkApproval(RING_PUBKY))
        assertEquals(true, savedEnrollment()?.isFor(BOB))
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `an approval waits while nobody can say whether it stands, and is asked about right before its use`() =
        feedTest {
            stubRingIdentity()
            whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
            whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
            keepEnrollment(ringEnrollment().removed())
            stubRingSignIn(sessionSecret = "new_session")
            val service = createSut(StandardTestDispatcher(testScheduler))
            val enrolled = openWallet()

            withHost(onLoad = { error("It never opens again") }, enrolled = enrolled) { host, _ ->
                assertNull(service.tryStart(DISPATCH_ORIGIN))
                assertTrue(service.mayOpenLater.value)
                assertEquals(RingApproval.UNKNOWN, service.checkApproval(RING_PUBKY))
                assertTrue(service.ringSignIn.isApprovedFor(RING_PUBKY))
                verifyBlocking(host, never()) { completeEnrollment(any()) }

                whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(true)
                assertEquals(RingApproval.STANDING, service.checkApproval(RING_PUBKY))
                assertNull(service.tryStart(DISPATCH_ORIGIN))
            }

            assertSame(enrolled, service.nativeWallet)
            assertEquals("0304", savedEnrollment()?.appId)
            verifyBlocking(pubkyService, times(4)) { isAppGrantStanding(any(), any()) }
        }

    @Test
    fun `an approval that stood as the user signed in is asked about again as the wallet opens`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(true)
        keepEnrollment(ringEnrollment().removed())
        stubRingSignIn(sessionSecret = "new_session")
        val service = createSut(StandardTestDispatcher(testScheduler))
        assertEquals(RingApproval.STANDING, service.checkApproval(RING_PUBKY))

        // The user ends it before the wallet opens.
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        withHost(onLoad = { error("Nothing is installed") }, enrolled = openWallet()) { host, _ ->
            assertEquals(OtherSigner.RING, service.tryStart(DISPATCH_ORIGIN))
            verifyBlocking(host, never()) { completeEnrollment(any()) }
        }

        assertNull(service.nativeWallet)
        assertTrue(service.needsApproval(RING_PUBKY))
    }

    @Test
    fun `an approval another caller ends while the wallet opens enrolls nothing with the key ring shares`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        var endMeanwhile: suspend () -> Unit = {}
        pubkyService.stub {
            onBlocking { isAppGrantStanding("new_session", "0304") } doSuspendableAnswer {
                endMeanwhile()
                false
            }
        }
        for (state in listOf(ringEnrollment().removed(), PaykitEnrollmentState.fresh(ALICE).revoked())) {
            keepEnrollment(state)
            stubRingSignIn(sessionSecret = "new_session")
            val service = createSut(StandardTestDispatcher(testScheduler))
            endMeanwhile = { service.ringSignIn.cancelApp("0304") }

            withHost(onLoad = { error("Nothing is installed") }, enrolled = openWallet()) { host, enrollment ->
                assertEquals(OtherSigner.RING, service.tryStart(DISPATCH_ORIGIN))
                verifyBlocking(host, never()) { completeEnrollment(any()) }
                verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
            }

            assertNull(service.nativeWallet)
            assertTrue(service.isRemovedByRing(RING_PUBKY) && service.needsApproval(RING_PUBKY))
        }
    }

    @Test
    fun `ring's approval of another pubky is used at the first start after bitkit was revoked on one`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(true)
        whenever(store.exists).thenReturn(true)
        whenever(store.hasFiles).thenReturn(true)
        val revoked = ringEnrollment(BOB).revoked()
        for (marker in listOf(revoked, PaykitEnrollmentState.fresh(BOB).after(revoked).installed(byteArrayOf(9)))) {
            clearInvocations(leftRecords)
            keepEnrollment(marker)
            stubRingSignIn(sessionSecret = "new_session")
            val service = createSut(StandardTestDispatcher(testScheduler))
            val enrolled = openWallet()

            withHost(onLoad = { error("Nothing is installed") }, enrolled = enrolled) { _, enrollment ->
                assertNull(service.tryStart(DISPATCH_ORIGIN))
                verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
            }

            assertSame(enrolled, service.nativeWallet)
            val next = assertNotNull(savedEnrollment())
            assertTrue(next.isFor(ALICE))
            // The store still holds what the removed app left.
            assertEquals("0304" to "0102", next.appId to next.removedAppId)
            inOrder(leftRecords) {
                verify(leftRecords).putAway(argThat { isFor(BOB) && removedAppId == "0102" })
                verify(leftRecords).bringBack(argThat { isFor(ALICE) && appId == "0304" })
            }
        }
        verify(store, never()).setAside(any())
        verify(store, never()).delete()
    }

    @Test
    fun `an approval of another pubky that ended leaves the store of the app removed before it as it is`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.disconnectRemovedIdentity(ALICE)).thenReturn(Result.success(Unit))
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        whenever(store.exists).thenReturn(true)
        whenever(store.hasFiles).thenReturn(true)
        keepEnrollment(ringEnrollment(BOB).revoked())
        stubRingSignIn(sessionSecret = "new_session")
        val service = createSut(StandardTestDispatcher(testScheduler))

        withHost(onLoad = { error("Nothing is installed") }, enrolled = openWallet()) { host, _ ->
            assertEquals(OtherSigner.RING, service.tryStart(DISPATCH_ORIGIN))
            verifyBlocking(host, never()) { completeEnrollment(any()) }
        }

        assertTrue(service.isRemovedByRing() && service.needsApproval(RING_PUBKY))
        // So its store still goes aside, and isn't deleted, once an identity takes its place.
        assertEquals("0102", savedEnrollment()?.removedAppId)
        verify(store, never()).setAside(any())
        verify(store, never()).delete()
    }

    @Test
    fun `an approval waits with the marker of the pubky before it while nobody can say whether it stands`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        whenever(store.exists).thenReturn(true)
        whenever(store.hasFiles).thenReturn(true)
        keepEnrollment(ringEnrollment(BOB).revoked())
        stubRingSignIn(sessionSecret = "new_session")
        val service = createSut(StandardTestDispatcher(testScheduler))

        withHost(onLoad = { error("Nothing is installed") }, enrolled = openWallet()) { _, _ ->
            assertNull(service.tryStart(DISPATCH_ORIGIN))
        }

        assertNull(service.nativeWallet)
        assertTrue(service.ringSignIn.isApprovedFor(RING_PUBKY))
        assertTrue(assertNotNull(savedEnrollment()).isFor(BOB))
        verify(leftRecords, never()).bringBack(any())
    }

    // Restoring the identity's session asks about the approval too, just as the wallet opens with it.
    @Test
    fun `an approval found ended while the wallet opens with it files nothing it brings back under another pubky`() =
        feedTest {
            stubRingIdentity()
            whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
            whenever(pubkyRepo.disconnectRemovedIdentity(ALICE)).thenReturn(Result.success(Unit))
            whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
            whenever(store.exists).thenReturn(true)
            whenever(store.hasFiles).thenReturn(true)
            whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false, true)
            keepEnrollment(ringEnrollment(BOB).revoked())
            stubRingSignIn(sessionSecret = "new_session")
            var isBroughtBack = false
            doAnswer { isBroughtBack = true }.whenever(leftRecords).bringBack(any())
            val putAwayAfter = mutableListOf<Boolean>()
            doAnswer { putAwayAfter += isBroughtBack }.whenever(leftRecords).putAway(any())
            val kept = CompletableDeferred<Unit>()
            var keeps = 0
            whenever(backedUpRecords.keep()).doSuspendableAnswer { if (keeps++ == 0) kept.await() }
            val service = createSut(StandardTestDispatcher(testScheduler))

            withHost(onLoad = { error("Nothing is installed") }, enrolled = openWallet()) { _, _ ->
                val check = async { service.checkApproval(RING_PUBKY) }
                runCurrent()
                val start = launch { service.tryStart(DISPATCH_ORIGIN) }
                runCurrent()
                kept.complete(Unit)

                assertEquals(RingApproval.ENDED, check.await())
                start.join()
            }
            runCurrent()

            assertEquals(listOf(false), putAwayAfter)
            assertNull(service.nativeWallet)
            assertTrue(service.isRemovedByRing(RING_PUBKY) && service.needsApproval(RING_PUBKY))
        }

    @Test
    fun `an approval that came while the wallet opened with one that ended waits for the next start`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        keepEnrollment(ringEnrollment().removed())
        stubRingSignIn(sessionSecret = "new_session")
        val service = createSut(StandardTestDispatcher(testScheduler))
        pubkyService.stub {
            onBlocking { isAppGrantStanding("new_session", "0304") } doSuspendableAnswer {
                service.ringSignIn.cancelApp("0304")
                stubRingSignIn(sessionSecret = "newer_session", appId = "0506")
                false
            }
        }

        withHost(onLoad = { error("Nothing is installed") }, enrolled = openWallet()) { host, enrollment ->
            assertNull(service.tryStart(DISPATCH_ORIGIN))
            verifyBlocking(host, never()) { completeEnrollment(any()) }
            verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
        }

        assertTrue(service.mayOpenLater.value)
        assertTrue(service.ringSignIn.isApprovedFor(RING_PUBKY))
    }

    @Test
    fun `only the identity whose sign-in ended is out`() = test {
        stubRingIdentity()
        for (kept in listOf(null, ringEnrollment(BOB))) {
            stubEnrollment(kept)
            sut.onSignInRevoked(RING_PUBKY)
        }

        verifyBlocking(keychain, never()) { upsertString(any(), any()) }
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `a start that finds the user ended the sign-in in ring says that ring has to approve`() = test {
        stubRingIdentity()
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).signedElsewhere())
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        var isEnded = false
        whenever(pubkyRepo.ensureDispatchSession(eq(RING_KEY), any())).doSuspendableAnswer {
            if (isEnded) sut.onSignInRevoked(RING_PUBKY)
            Result.failure(AppError("refused"))
        }

        assertNull(sut.tryStart(DISPATCH_ORIGIN))
        isEnded = true
        assertEquals(OtherSigner.RING, sut.tryStart(DISPATCH_ORIGIN))
        verifyBlocking(pubkyService, never()) { publicKeyFromSecret(any()) }
    }

    @Test
    fun `the store a removed app left goes aside, never deleted, once its place is needed`() = test {
        val approvedAgain = ringEnrollment().removed().installed(byteArrayOf(9))
        val outdated = PaykitEnrollmentState("ref", "key", "auth", "09", "pay", ALICE, removedAppId = "0102")
        val cases = listOf(ringEnrollment().removed() to BOB, approvedAgain to BOB, outdated to ALICE)
        for ((saved, identity) in cases) {
            clearInvocations(store, requests, allowances)
            var exists = true
            whenever(store.exists).thenAnswer { exists }
            whenever(store.setAside(any())).thenAnswer { exists = false }
            val stateStore = MemoryStateStore(saved)

            assertNull(sut.resumableEnrollment(stateStore, identity))

            verify(store).setAside("0102")
            verify(store, never()).delete()
            verify(requests).forgetPayments()
            inOrder(requests) {
                verify(requests).onStoreReplaced()
                verify(requests).onReset()
            }
            verify(allowances).reload()
            assertNull(stateStore.load())
        }
    }

    @Test
    fun `an enrollment saved before removals were kept is not removed`() {
        val saved = """{"reference":"00","clientKey":"00","authSecret":"00","appId":"0102","identity":"$ALICE"}"""

        assertFalse(Json.decodeFromString<PaykitEnrollmentState>(saved).isRemoved)
    }

    @Test
    fun `no outage, lost data or refusal of today proves a removal`() {
        val recoveries = listOf("dispatch_not_current", "gone", "left", "stopped", "recovery_required").map(::refusal)
        val errors = recoveries + listOf(
            WalletException.RetryLater(failure("transport_no_connection")),
            WalletException.OutcomeUnknown(failure("dispatch_not_current")),
            WalletException.NeedsUser(failure("read_again")),
            WalletException.Storage(StorageException.Unavailable()),
            WalletException.NotSigner(),
            WalletException.SignerRestoreRequired(),
            WalletException.Closed(),
            HomeserverException.Unavailable(),
            AppError("offline"),
        )

        for (error in errors) assertFalse(PaykitWalletService.isRemoved(error), "$error")
        assertTrue(PaykitWalletService.isRemoved(removal()))
    }

    @Test
    fun `a removal is kept, ends its requests and session, closes the wallet and disconnects once`() = test {
        stubRingIdentity()
        keepEnrollment(ringEnrollment())
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        val (service, wallet) = refusingWallet(removal())
        val isOpen = service.openCheck()
        assertTrue(isOpen())

        testScheduler.advanceTimeBy(1.hours)

        verifyBlocking(wallet, times(1)) { receive() }
        verifyBlocking(wallet) { shutdown() }
        assertNull(service.nativeWallet)
        assertFalse(isOpen())
        verify(requests, never()).onStoreReplaced()
        verifyBlocking(keychain) {
            upsertString(
                eq(Keychain.Key.PAYKIT_ENROLLMENT.name),
                argThat {
                    val kept = Json.decodeFromString<PaykitEnrollmentState>(this)
                    kept.isRemoved && kept.appId == "0102" && kept.isRingApproved && kept.ringSession == null
                },
            )
        }
        // The wallet still writes with the session until it closed. Revoking it sets the client up first.
        inOrder(requests, wallet, pubkyService) {
            verify(requests).forgetActions()
            verifyBlocking(wallet) { shutdown() }
            verifyBlocking(pubkyService, times(1)) { initialize() }
        }
        verifyBlocking(pubkyRepo, times(1)) { disconnectRemovedIdentity(RING_PUBKY) }
        verify(requests, times(1)).onAppRemoved("0102", wallet)
        verify(store, never()).delete()
    }

    @Test
    fun `an approval still saved for the app ring removed doesn't open it again`() = test {
        stubRingIdentity()
        keepEnrollment(ringEnrollment())
        stubRingSignIn(sessionSecret = "ring_session", appId = "0102")
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        refusingWallet(removal())

        testScheduler.advanceTimeBy(1.minutes)

        inOrder(keychain) {
            verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_RING_SIGN_IN.name) }
            verifyBlocking(keychain) { upsertString(eq(Keychain.Key.PAYKIT_ENROLLMENT.name), any()) }
        }
        verifyBlocking(pubkyService, times(1).description("Revoked once")) { initialize() }
    }

    @Test
    fun `an approval newer than the app ring removed stays, and the identity counts as approved`() = test {
        stubRingIdentity()
        keepEnrollment(ringEnrollment())
        stubRingSignIn(sessionSecret = "new_session")
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        val (service, _) = refusingWallet(removal())

        testScheduler.advanceTimeBy(1.minutes)

        assertEquals("0102", savedEnrollment()?.removedAppId)
        assertTrue(service.ringSignIn.isApprovedFor(RING_PUBKY))
        assertFalse(service.isRemovedByRing())
    }

    @Test
    fun `any other refusal leaves the wallet open and the identity signed in`() = test {
        stubRingIdentity()
        stubEnrollment(ringEnrollment())
        for (error in listOf(refusal("dispatch_not_current"), WalletException.RetryLater(failure("offline")))) {
            val (service, wallet) = refusingWallet(error)

            testScheduler.advanceTimeBy(5.minutes)

            verifyBlocking(wallet, never()) { shutdown() }
            assertEquals(wallet, service.nativeWallet)
            service.shutdown()
        }
        verifyBlocking(keychain, never()) { upsertString(any(), any()) }
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `a removal of an earlier app is not kept`() = test {
        stubRingIdentity()
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0304", PaykitEnrollmentState.SCOPES, ALICE))
        val (ofAnotherApp, _) = refusingWallet(removal())
        testScheduler.advanceTimeBy(5.minutes)
        ofAnotherApp.shutdown()

        verifyBlocking(keychain, never()) { upsertString(any(), any()) }
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
        verify(requests, never()).onAppRemoved(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `a removed app of an identity made in bitkit is closed for the next open to enroll a new one`() = test {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val (service, wallet) = refusingWallet(removal())

        testScheduler.advanceTimeBy(5.minutes)

        verifyBlocking(wallet, times(1)) { receive() }
        verifyBlocking(wallet) { shutdown() }
        assertNull(service.nativeWallet)
        verifyBlocking(keychain, times(1)) {
            upsertString(
                eq(Keychain.Key.PAYKIT_ENROLLMENT.name),
                argThat { Json.decodeFromString<PaykitEnrollmentState>(this).isRemoved },
            )
        }
        verify(requests).onAppRemoved("0102", wallet)
        verify(requests).forgetActions()
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
        verify(store, never()).delete()
    }

    @Test
    fun `the requests of a removed app end again when the next app opens, as saving that may have failed`() = feedTest {
        for (earlier in listOf(ringEnrollment().removed(), ringEnrollment().revoked(), null)) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            clearInvocations(requests)
            stubEnrollment(
                PaykitEnrollmentState("00", "00", "00", "0304", PaykitEnrollmentState.SCOPES, ALICE).after(earlier),
            )

            val wallet = runningWallet(service)
            runCurrent()

            if (earlier == null) {
                verify(requests, never()).onAppRemoved(any(), anyOrNull(), any(), any())
            } else {
                // The identity may still list one whose sign-in Ring ended, so what that one sent can be paid.
                val isGone = !earlier.isRemovalUnconfirmed
                verify(requests).onAppRemoved("0102", wallet, endsSent = isGone, endsUnknown = false)
            }
        }
    }

    @Test
    fun `an app restored from a backup that turns out removed is closed for the next open to drop`() = feedTest {
        stubRingIdentity()
        val restored = PaykitEnrollmentState.fresh(ALICE).restored(byteArrayOf(1, 2), missingSignerId = null)
        stubEnrollment(restored)
        val (service, wallet) = refusingWallet(removal())

        testScheduler.advanceTimeBy(5.minutes)

        verifyBlocking(wallet, times(1)) { receive() }
        verifyBlocking(wallet) { shutdown() }
        assertNull(service.nativeWallet)
        verifyBlocking(keychain, never()) { upsertString(any(), any()) }
        verifyBlocking(pubkyRepo, never()) { disconnectRemovedIdentity(any()) }
    }

    @Test
    fun `a restored app that was removed ends its requests before they are kept, and its session`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val restored = ringEnrollment().restored(byteArrayOf(1, 2), missingSignerId = null)

        service.dropRemoved(restored)
        runCurrent()

        inOrder(requests, backedUpRecords, store, pubkyService) {
            // No wallet is open then.
            verify(requests).onAppRemoved("0102", null)
            verifyBlocking(backedUpRecords) { keep() }
            verify(store).delete()
            // Revoking the session sets the client up first.
            verifyBlocking(pubkyService) { initialize() }
        }
    }

    @Test
    fun `a wallet whose store paykit can't read opens by itself from the copy this phone stored last`() = feedTest {
        installUnreadable()
        whenever(storeBackupStore.loadOrRequireUpdate(any())).thenReturn(OWN_COPY)
        whenever(storeBackups.isOwn(OWN_COPY)).thenReturn(true)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val restored = openWallet()

        withHost(onLoad = { throw unreadable() }, onRestore = { restored }) { host, _ ->
            assertNull(service.tryStart(DISPATCH_ORIGIN))

            assertSame(restored, service.nativeWallet)
            assertFalse(service.isPaused.value)
            inOrder(host, store, requests) {
                verifyBlocking(host) { load(byteArrayOf(1, 2)) }
                verify(store).closeDatabase()
                verifyBlocking(host) { load(byteArrayOf(1, 2)) }
                verify(store).replace("0102-1")
                verifyBlocking(host) { restore(byteArrayOf(1, 2), OWN_COPY.data) }
                verifyBlocking(requests) { keepUnfinished() }
            }
        }
        verify(store, never()).delete()
        verify(store, never()).setAside(any())
        assertEquals("0102", savedEnrollment()?.appId)
        assertEquals(false, savedEnrollment()?.isRemoved)
    }

    @Test
    fun `a replaced store that broke before it opened once makes way at the next start of the app, once a start`() =
        feedTest {
            // As the start before left it.
            installUnreadable(
                PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE).replaced(),
            )
            whenever(storeBackupStore.loadOrRequireUpdate(any())).thenReturn(OWN_COPY)
            whenever(storeBackups.isOwn(OWN_COPY)).thenReturn(true)
            val service = createSut(StandardTestDispatcher(testScheduler))
            val restored = openWallet()

            withHost(onLoad = { throw unreadable() }, onRestore = { restored }) { host, enrollment ->
                assertNull(service.tryStart(DISPATCH_ORIGIN))
                assertSame(restored, service.nativeWallet)

                service.shutdown()
                whenever(store.exists).thenReturn(true)
                repeat(2) { service.tryStart(DISPATCH_ORIGIN) }

                assertNull(service.nativeWallet)
                assertFalse(service.isPaused.value)
                verifyBlocking(host, times(6)) { load(any()) }
                verifyBlocking(host, times(1)) { restore(any(), any()) }
                verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
            }
            verify(store, times(1)).replace(any())
            verify(store, never()).delete()
        }

    @Test
    fun `whatever else keeps the wallet closed leaves its store and its enrollment as they are`() = feedTest {
        val temporary = listOf(
            WalletException.Storage(StorageException.Full()),
            WalletException.Storage(StorageException.Unavailable()),
            WalletException.Storage(StorageException.InUse()),
            WalletException.Storage(StorageException.Unknown()),
            StorageException.Unavailable(),
            KeychainError.FailedToLoad("key"),
            WalletException.RetryLater(failure("transport_no_connection")),
            WalletException.Recovery(failure("not_now")),
            WalletException.NotJoined(),
            WalletException.UpdateRequired(),
            WalletException.RuntimeUnavailable(),
            OutOfMemoryError(),
        )
        for (error in temporary) {
            installUnreadable()
            val before = assertNotNull(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))
            val service = createSut(StandardTestDispatcher(testScheduler))

            withHost(onLoad = { throw error }) { host, enrollment ->
                repeat(3) { service.tryStart(DISPATCH_ORIGIN) }

                verifyBlocking(host, times(3).description("$error")) { load(any()) }
                verifyBlocking(host, never().description("$error")) { restore(any(), any()) }
                verifyBlocking(enrollment, never().description("$error")) { beginEnrollment(any(), any()) }
            }
            assertNull(service.nativeWallet, "$error")
            assertFalse(service.isPaused.value, "$error")
            assertEquals(before, keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name), "$error")
        }
        verify(store, never()).replace(any())
        verify(store, never()).setAside(any())
        verify(store, never()).delete()
        verifyBlocking(storeBackupStore, never()) { loadOrRequireUpdate(any()) }
    }

    @Test
    fun `without a usable copy an identity made in bitkit gets a new app, and what the last one sent stays open`() =
        feedTest {
            val client = mock<VssBackupClient>()
            whenever { client.setup(any()) }.thenReturn(Result.success(Unit))
            val broken = VssItem(PaykitStoreBackup.KEY, "no json".encodeToByteArray(), 1)
            whenever { client.getObject(PaykitStoreBackup.KEY) }.thenReturn(Result.success(broken))
            val brokenStore = PaykitStoreBackupStore(client, Clock.System)
            var copiesRead = 0
            val copies = listOf<suspend (ByteArray) -> PaykitStoreCopy?>(
                { null },
                { OWN_COPY },
                brokenStore::loadOrRequireUpdate,
            )
            for (copy in copies) {
                installUnreadable()
                clearInvocations(requests)
                whenever(storeBackupStore.loadOrRequireUpdate(any())).doSuspendableAnswer {
                    copy(it.getArgument(0)).also { copiesRead++ }
                }
                whenever(storeBackups.isOwn(OWN_COPY)).thenReturn(true)
                val service = createSut(StandardTestDispatcher(testScheduler))
                val enrolled = openWallet()

                val restore = { throw WalletException.NeedsUser(failure("backup_unusable")) }
                withHost(onLoad = { throw unreadable() }, onRestore = restore, enrolled = enrolled) { _, _ ->
                    assertNull(service.tryStart(DISPATCH_ORIGIN))
                    runCurrent()
                }

                assertSame(enrolled, service.nativeWallet)
                val state = assertNotNull(savedEnrollment())
                // The identity still lists the last one, so what it sent can be paid.
                assertEquals("0304" to null, state.appId to state.removedAppId)
                assertNull(state.refusedStore)
                assertTrue(state.isReplacement)
                verifyBlocking(requests) { keepUnfinished() }
                verify(requests, times(1)).onAppRemoved(any(), anyOrNull(), any(), any())
                verify(requests).onAppRemoved("0102", wallet = null, endsSent = false)
                verify(store, never()).delete()
            }
            assertEquals(copies.size, copiesRead)
            verifyBlocking(client) { getObject(PaykitStoreBackup.KEY) }
        }

    @Test
    fun `without a usable copy an identity of ring is disconnected as after ring removed bitkit`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        installUnreadable(ringEnrollment())
        // Kept until the relay deleted its copy.
        stubRingSignIn(sessionSecret = "ring_session", appId = "0102")
        val service = createSut(StandardTestDispatcher(testScheduler))

        withHost(onLoad = { throw unreadable() }) { host, enrollment ->
            assertEquals(OtherSigner.RING, service.tryStart(DISPATCH_ORIGIN))
            assertFalse(service.ringSignIn.isOpenFor(RING_PUBKY), "The next try asks Ring")
            runCurrent()
            assertEquals(OtherSigner.RING, service.tryStart(DISPATCH_ORIGIN))

            verifyBlocking(host, times(2)) { load(any()) }
            verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
        }

        assertTrue(service.isRemovedByRing())
        val state = assertNotNull(savedEnrollment())
        assertTrue(state.isRingApproved && state.isReplacement)
        verify(requests, times(1)).onAppRemoved("0102", wallet = null, endsSent = false)
        assertNull(state.ringSession)
        // Revoking the session sets the client up first.
        verifyBlocking(pubkyService, times(1)) { initialize() }
        verifyBlocking(pubkyRepo, times(1)) { disconnectRemovedIdentity(RING_PUBKY) }
        verify(store, never()).delete()

        // Ring taking the access back after that changes nothing of it.
        service.onSignInRevoked(RING_PUBKY)
        runCurrent()

        assertEquals(true, savedEnrollment()?.isReplacement)
        verify(requests, times(1)).onAppRemoved(any(), anyOrNull(), any(), any())
    }

    @Test
    fun `an app whose store waits for its backup as ring takes the access back is given up`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        installUnreadable(ringEnrollment())
        whenever(storeBackupStore.loadOrRequireUpdate(any())).doSuspendableAnswer { throw AppError("offline") }
        val service = createSut(StandardTestDispatcher(testScheduler))
        withHost(onLoad = { throw unreadable() }) { _, _ -> service.tryStart(DISPATCH_ORIGIN) }
        assertNotNull(savedEnrollment()?.refusedStore)
        assertFalse(service.isRemovedByRing())

        service.onSignInRevoked(RING_PUBKY)
        runCurrent()

        assertTrue(service.isRemovedByRing())
        verify(requests, times(1)).onAppRemoved("0102", wallet = null, endsSent = false)
        beginNextWithRing(service)
        assertNextWarns()
    }

    // The files with the payments still open are beside the store that moved, until the next one has them.
    @Test
    fun `an app that ended as its store went aside, and whose access ring took back, leaves its open payments`() =
        feedTest {
            stubRingIdentity()
            whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
            whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
            leaveHalfwayAside(ringEnrollment()) { it.tryStart(DISPATCH_ORIGIN) }
            val service = createSut(StandardTestDispatcher(testScheduler))
            whenever(pubkyRepo.ensureDispatchSession(eq(RING_KEY), any())).doSuspendableAnswer {
                service.onSignInRevoked(RING_PUBKY)
                Result.failure(AppError("refused"))
            }

            assertEquals(OtherSigner.RING, service.tryStart(DISPATCH_ORIGIN))
            runCurrent()

            assertTrue(service.isRemovedByRing())
            verify(store, never()).replace(any())
            beginNextWithRing(service)
            verify(store).replace("0102-1")
            assertNextWarns()
        }

    @Test
    fun `a sign-in the user ends in ring while a store goes aside stays ended`() = feedTest {
        stubRingIdentity()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        // The next app isn't installed yet.
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).after(ringEnrollment().removed()).refused("0102-1"))
        val service = createSut(StandardTestDispatcher(testScheduler))
        whenever(store.replace("0102-1")).thenAnswer { runBlocking { service.onSignInRevoked(RING_PUBKY) } }

        beginNextWithRing(service)

        assertTrue(service.isRemovedByRing())
        assertNextWarns()
    }

    @Test
    fun `a sign-in the user ends in ring right as the store that went aside is replaced stays ended`() = feedTest {
        stubRingIdentity()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        val begun = PaykitEnrollmentState.fresh(ALICE).after(ringEnrollment().removed()).refused("0102-1")
        val service = createSut(StandardTestDispatcher(testScheduler))
        var end: Job? = null
        // It reads the enrollment right before the next one takes its place, and waits for that save.
        keepEnrollment(begun, onSave = {
            if (end == null) end = launch(start = CoroutineStart.UNDISPATCHED) { service.onSignInRevoked(RING_PUBKY) }
        })

        beginNextWithRing(service)
        checkNotNull(end).join()
        runCurrent()

        assertNotEquals(begun.reference, savedEnrollment()?.reference)
        assertTrue(service.isRemovedByRing())
        assertNextWarns()
        verifyBlocking(pubkyRepo, times(1)) { disconnectRemovedIdentity(RING_PUBKY) }
    }

    @Test
    fun `the end of a sign-in in ring spares only what ring approved since`() = feedTest {
        stubRingIdentity()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        val begun = PaykitEnrollmentState.fresh(ALICE).signedElsewhere()
        val approved = PaykitEnrollmentState.fresh(ALICE).withRingSession("new_session")
        val changes = mapOf(
            "the next one without an app" to Triple(begun, PaykitEnrollmentState.fresh(ALICE).after(begun), true),
            "an app Bitkit enrolled itself" to Triple(begun, begun.installed(byteArrayOf(1, 2)), true),
            "a session that ended" to Triple(ringEnrollment(), ringEnrollment().withoutRingSession(), true),
            "the first approval" to Triple(begun, approved.after(begun).installed(byteArrayOf(3, 4)), false),
            "another app" to
                Triple(ringEnrollment(), approved.after(ringEnrollment()).installed(byteArrayOf(3, 4)), false),
            "the same app" to
                Triple(ringEnrollment(), approved.after(ringEnrollment()).installed(byteArrayOf(1, 2)), false),
        )
        for ((name, change) in changes) {
            val (before, since, isEnded) = change
            clearInvocations(pubkyRepo, requests)
            val earlierReads = ArrayDeque<PaykitEnrollmentState>()
            keepEnrollment(since, onLoad = { earlierReads.removeFirstOrNull() })
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = if (since.appId != null) runningWallet(service) else null
            earlierReads += before

            service.onSignInRevoked(RING_PUBKY)
            runCurrent()

            assertEquals(isEnded, service.isRemovedByRing(), name)
            verifyBlocking(pubkyRepo, times(if (isEnded) 1 else 0)) { disconnectRemovedIdentity(RING_PUBKY) }
            if (isEnded) {
                assertNull(service.nativeWallet, name)
                since.appId?.let { verify(requests).onAppRemoved(it, wallet = null, endsSent = false) }
            } else {
                assertEquals(Json.encodeToString(since), Json.encodeToString(savedEnrollment()), name)
                assertSame(wallet, service.nativeWallet, name)
            }
        }
    }

    // It warns of the payments only the store that went knew, and what the app before it sent stays open.
    private fun assertNextWarns() {
        val next = PaykitEnrollmentState.fresh(ALICE).after(savedEnrollment())
        assertTrue(next.isReplacement)
        assertNull(next.removedAppId)
        assertNull(next.refusedStore)
    }

    /** Begins a sign-in through Ring up to where Bitkit Core asks the relay, once no store goes aside any more. */
    private suspend fun beginNextWithRing(service: PaykitWalletService) {
        whenever(pubkyService.initialize()).thenAnswer { throw AppError("stops here") }
        withHost(onLoad = { error("It never opens again") }) { _, enrollment ->
            stubEnrolling(enrollment) { assertNull(savedEnrollment()?.refusedStore) }

            val failure = assertFailsWith<AppError> { service.beginRingSignIn(RING_PUBKY, DISPATCH_ORIGIN) }

            assertEquals("stops here", failure.message)
            verifyBlocking(enrollment) { beginEnrollment(any(), any()) }
        }
    }

    // Paykit enrolls the next app in the store the removed one left.
    @Test
    fun `an unreadable store that only a removed app left goes aside, and the next app gets another`() = feedTest {
        val removed = PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE).removed()
        // A start that ended before the next app joined.
        val begun = PaykitEnrollmentState.fresh(ALICE).after(removed)
        for (state in listOf(removed, begun)) {
            clearInvocations(store, requests)
            installUnreadable(state)
            var isAside = false
            whenever(store.replace("0102-1")).thenAnswer { isAside = true }
            val service = createSut(StandardTestDispatcher(testScheduler))
            val enrolled = openWallet()

            withHost(onLoad = { error("It never opens again") }, enrolled = enrolled) { _, enrollment ->
                stubEnrolling(enrollment) { if (!isAside) throw unreadable() }
                service.tryStart(DISPATCH_ORIGIN)
                runCurrent()
            }

            assertSame(enrolled, service.nativeWallet)
            // The next store has the files of this one, for the same identity.
            verify(automaticPayments, never()).forgetRemovals()
            val next = assertNotNull(savedEnrollment())
            assertEquals("0304" to null, next.appId to next.removedAppId)
            assertTrue(next.isReplacement)
            inOrder(store, requests) {
                verify(store).closeDatabase()
                verify(store).replace("0102-1")
                verifyBlocking(requests) { keepUnfinished() }
            }
            verify(store, never()).delete()
        }
    }

    @Test
    fun `ring is asked for the next app also when the store the removed one left can't be read`() = feedTest {
        stubRingIdentity()
        installUnreadable(ringEnrollment().removed())
        var isAside = false
        whenever(store.replace("0102-1")).thenAnswer { isAside = true }
        // Bitkit's part is done by then: Bitkit Core asks the relay next.
        whenever(pubkyService.initialize()).thenAnswer { throw AppError("stops here") }
        val service = createSut(StandardTestDispatcher(testScheduler))

        withHost(onLoad = { error("It never opens again") }) { _, enrollment ->
            stubEnrolling(enrollment) { if (!isAside) throw unreadable() }

            val failure = assertFailsWith<AppError> { service.beginRingSignIn(RING_PUBKY, DISPATCH_ORIGIN) }

            assertEquals("stops here", failure.message)
        }
        val state = assertNotNull(savedEnrollment())
        assertTrue(state.isRemoved && state.isRingApproved && state.isReplacement)
        verify(store, times(1)).replace(any())
        verify(store, never()).delete()
    }

    // Bitkit's own files, with the payments still open, follow the store only after it moved.
    @Test
    fun `a removed app's store that a start left halfway aside is finished before the next app is enrolled`() =
        feedTest {
            val removed = PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE).removed()
            for (state in listOf(removed, PaykitEnrollmentState.fresh(ALICE).after(removed))) {
                clearInvocations(store, requests)
                leaveHalfwayAside(state) { it.tryStart(DISPATCH_ORIGIN) }
                val service = createSut(StandardTestDispatcher(testScheduler))
                val enrolled = openWallet()

                withHost(onLoad = { error("It never opens again") }, enrolled = enrolled) { _, enrollment ->
                    service.tryStart(DISPATCH_ORIGIN)
                    runCurrent()

                    inOrder(store, enrollment, requests) {
                        verify(store).replace("0102-1")
                        // Ring can revoke while the files are away: what was never sent ends now that they are back.
                        verify(requests).onAppRemoved("0102", wallet = null, endsSent = false)
                        verifyBlocking(enrollment) { beginEnrollment(any(), any()) }
                        verifyBlocking(requests) { keepUnfinished() }
                    }
                }

                assertSame(enrolled, service.nativeWallet)
                val next = assertNotNull(savedEnrollment())
                assertEquals("0304" to null, next.appId to next.refusedStore)
                verify(store, never()).delete()
            }
        }

    @Test
    fun `ring is asked for the next app only once the store left halfway aside is finished`() = feedTest {
        stubRingIdentity()
        whenever(pubkyService.initialize()).thenAnswer { throw AppError("stops here") }
        leaveHalfwayAside(ringEnrollment().removed()) { service ->
            assertFailsWith<AppError> { service.beginRingSignIn(RING_PUBKY, DISPATCH_ORIGIN) }
        }
        val service = createSut(StandardTestDispatcher(testScheduler))
        // Until then nothing opens the removed app either.
        assertTrue(service.isRemovedByRing())
        assertFalse(service.mayOpenAgain(ALICE))

        withHost(onLoad = { error("It never opens again") }) { _, enrollment ->
            assertFailsWith<AppError> { service.beginRingSignIn(RING_PUBKY, DISPATCH_ORIGIN) }

            inOrder(store, enrollment) {
                verify(store).replace("0102-1")
                verifyBlocking(enrollment) { beginEnrollment(any(), any()) }
            }
        }
        val state = assertNotNull(savedEnrollment())
        assertTrue(state.isRemoved && state.isReplacement)
        assertNull(state.refusedStore)
        verify(store, never()).delete()
    }

    @Test
    fun `a sign-in with another pubky finishes the store left halfway aside too`() = feedTest {
        stubRingIdentity()
        keepEnrollment(ringEnrollment(BOB).removed().refused("0102-1"))
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }

        beginNextWithRing(createSut(StandardTestDispatcher(testScheduler)))

        verify(store).replace("0102-1")
        val left = assertNotNull(savedEnrollment())
        assertTrue(left.isFor(BOB) && left.isRemoved && left.isReplacement)
    }

    // The app ends once the store has moved, so another name would be free now.
    private suspend fun TestScope.leaveHalfwayAside(
        state: PaykitEnrollmentState,
        start: suspend (PaykitWalletService) -> Unit,
    ) {
        installUnreadable(state)
        whenever(store.replace(any())).thenAnswer { throw AppError("ended") }
        val service = createSut(StandardTestDispatcher(testScheduler))
        withHost(onLoad = { throw unreadable() }) { _, enrollment ->
            stubEnrolling(enrollment) { throw unreadable() }
            start(service)
        }
        verify(store).replace("0102-1")
        clearInvocations(store)
        whenever(store.exists).thenReturn(false)
        whenever(store.asideName("0102")).thenReturn("0102-2")
        doNothing().whenever(store).replace(any())
    }

    @Test
    fun `the store a removed app left stays while its trouble can pass, and goes aside once a start`() = feedTest {
        val busy = WalletException.Storage(StorageException.Unavailable())
        for ((error, replaced) in listOf(busy to 0, AppError("offline") to 0, unreadable() to 1)) {
            clearInvocations(store)
            installUnreadable(
                PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE).removed(),
            )
            val service = createSut(StandardTestDispatcher(testScheduler))

            withHost(onLoad = { error("It never opens again") }) { _, enrollment ->
                stubEnrolling(enrollment) { throw error }
                repeat(2) { service.tryStart(DISPATCH_ORIGIN) }
            }

            assertNull(service.nativeWallet, "$error")
            verify(store, times(replaced).description("$error")).replace(any())
            verify(store, never()).delete()
        }
    }

    private suspend fun stubEnrolling(enrollment: WalletEnrollment, onBegin: () -> Unit) {
        whenever(enrollment.beginEnrollment(any(), any())).doSuspendableAnswer {
            onBegin()
            NEW_APP
        }
    }

    @Test
    fun `an unreadable wallet that another phone goes on with is paused until the user goes on here`() = feedTest {
        installUnreadable()
        whenever(storeBackupStore.loadOrRequireUpdate(any())).thenReturn(OWN_COPY)
        whenever(storeBackupStore.load(any())).thenReturn(OWN_COPY)
        val service = createSut(StandardTestDispatcher(testScheduler))
        suspend fun isExpected() = service.isWalletExpected(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN)
        val restored = openWallet()

        withHost(onLoad = { throw unreadable() }, onRestore = { restored }) { host, enrollment ->
            // From before the wallet was closed.
            accountLoss.signerFound(PaykitAccountLoss.State.Lost(null), accountLoss.version)
            assertTrue(isExpected())
            assertNull(service.tryStart(DISPATCH_ORIGIN))

            assertNull(service.nativeWallet)
            assertTrue(service.isPaused.value)
            assertFalse(service.isRefused.value, "The lists say which phone goes on")
            assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)
            assertFalse(isExpected(), "The lists end their loading")
            assertFalse(service.mayOpenLater.value)
            verify(requests, atLeastOnce()).notifyChanged()
            verifyBlocking(host, never()) { restore(any(), any()) }

            assertTrue(service.useThisPhone { service.tryStart(DISPATCH_ORIGIN) }.isSuccess)

            assertSame(restored, service.nativeWallet)
            assertFalse(service.isPaused.value)
            assertTrue(isExpected())
            verifyBlocking(host, times(2)) { load(any()) }
            verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
        }
    }

    @Test
    fun `while the backup can't be had, or only a later version reads it, an unreadable wallet waits`() = feedTest {
        val offline = AppError("offline")
        val cases = listOf(
            offline to null,
            WalletException.UpdateRequired() to OtherSigner.NEWER,
        )
        for ((error, signer) in cases) {
            installUnreadable()
            whenever(storeBackupStore.loadOrRequireUpdate(any())).thenAnswer { throw error }
            val service = createSut(StandardTestDispatcher(testScheduler))

            withHost(onLoad = { throw unreadable() }) { host, enrollment ->
                repeat(2) { assertEquals(signer, service.tryStart(DISPATCH_ORIGIN)) }

                verifyBlocking(host, times(2)) { load(any()) }
                verifyBlocking(host, never()) { restore(any(), any()) }
                verifyBlocking(enrollment, never()) { beginEnrollment(any(), any()) }
            }

            val state = assertNotNull(savedEnrollment())
            assertEquals("0102", state.appId)
            assertFalse(state.isRemoved)
            assertEquals("0102-1", state.refusedStore)
            assertFalse(service.isPaused.value)
        }
    }

    /** Has the app of [state] installed for the signed-in identity, in a store no wallet opens. */
    private suspend fun installUnreadable(
        state: PaykitEnrollmentState =
            PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE),
    ) {
        keepEnrollment(state)
        if (state.ringSession == null) {
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
            whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
            whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        }
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        whenever(store.asideName("0102")).thenReturn("0102-1")
        var exists = true
        whenever(store.exists).thenAnswer { exists }
        whenever(store.replace(any())).thenAnswer { exists = false }
    }

    private fun savedEnrollment(): PaykitEnrollmentState? =
        keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)?.let { Json.decodeFromString(it) }

    private fun unreadable() = WalletException.Storage(StorageException.Corrupt())

    private suspend fun openWallet() = mock<NativeWallet>().also { wallet -> stubReads(wallet) { awaitCancellation() } }

    private suspend fun PaykitWalletService.runIfCurrent(
        wallet: NativeWallet,
        isCurrent: Boolean,
        openedWith: String? = null,
    ) = runIfCurrent(wallet, { isCurrent }, openedWith)

    /** Runs [block] with the objects of the native library that a start makes, which unit tests lack. */
    private suspend fun withHost(
        onLoad: () -> NativeWallet,
        onRestore: () -> NativeWallet = { error("Nothing to restore") },
        enrolled: NativeWallet? = null,
        block: suspend (host: WalletHost, enrollment: WalletEnrollment) -> Unit,
    ) {
        // Every start makes its own, and all of them count as one here.
        val host = mock<WalletHost>()
        host.stub {
            onBlocking { load(any()) } doSuspendableAnswer { onLoad() }
            onBlocking { restore(any(), any()) } doSuspendableAnswer { onRestore() }
            onBlocking { completeEnrollment(any()) } doSuspendableAnswer { checkNotNull(enrolled) }
        }
        val enrollment = mock<WalletEnrollment>()
        enrollment.stub {
            onBlocking { beginEnrollment(any(), any()) } doReturn NEW_APP
            // Has the app of this reference opened, without an approval.
            onBlocking { prepareEnrollment(any(), any(), any(), any(), any(), any()) } doSuspendableAnswer {
                throw WalletException.EnrollmentUnavailable()
            }
        }
        val asHost = withSettings().defaultAnswer(AdditionalAnswers.delegatesTo<WalletHost>(host))
        val asEnrollment = withSettings().defaultAnswer(AdditionalAnswers.delegatesTo<WalletEnrollment>(enrollment))
        mockConstruction(WalletHost::class.java, asHost).use {
            mockConstruction(WalletEnrollment::class.java, asEnrollment).use { block(host, enrollment) }
        }
    }

    /** Runs [block] while the wallet of [service] closes, which holds the lock that long. */
    private suspend fun TestScope.whileClosing(service: PaykitWalletService, block: suspend () -> Unit) {
        val closed = CompletableDeferred<Unit>()
        runningWallet(service) { whenever(it.shutdown()).doSuspendableAnswer { closed.await() } }
        val shutdown = launch { service.shutdown() }
        runCurrent()
        block()
        closed.complete(Unit)
        shutdown.join()
        runCurrent()
    }

    /** A service whose wallet, of the app 0102, answers every read with [error]. */
    private suspend fun TestScope.refusingWallet(error: Exception): Pair<PaykitWalletService, NativeWallet> {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        whenever(wallet.appId()).thenReturn(byteArrayOf(1, 2))
        stubReads(wallet) { throw error }
        service.runWallet(wallet)
        return service to wallet
    }

    private fun removal() = WalletException.NeedsUser(failure("app_removed"))

    private fun failure(code: String) = mock<WalletFailure> { on { code() } doReturn code }

    private fun refusal(code: String) = WalletException.Recovery(failure(code))

    private fun ringEnrollment(identity: String = ALICE) =
        PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, identity, "ring_session")

    private fun stubEnrollment(state: PaykitEnrollmentState?) {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))
            .thenReturn(state?.let { Json.encodeToString(it) })
    }

    private suspend fun stubRingSignIn(
        sessionSecret: String?,
        appId: String = "0304",
        onDelete: suspend () -> Unit = {},
    ) {
        val state = PaykitRingSignInState(
            identity = ALICE,
            enrollment = PaykitEnrollmentState("01", "01", "01", null, PaykitEnrollmentState.SCOPES, ALICE),
            appId = appId,
            clientSecretKey = "client",
            capabilities = "capabilities",
            approvalLink = "link",
            nonce = "nonce",
            expiresAtMs = Long.MAX_VALUE,
            sessionSecret = sessionSecret,
        )
        var saved: String? = Json.encodeToString(state)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_RING_SIGN_IN.name)).thenAnswer { saved }
        whenever(keychain.delete(Keychain.Key.PAYKIT_RING_SIGN_IN.name)).doSuspendableAnswer {
            onDelete()
            saved = null
        }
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
    fun `a wipe deletes the store only after the automatic payments have stopped`() = test {
        val inPayments = CompletableDeferred<Unit>()
        var hasStopped = false
        var hadStopped: Boolean? = null
        whenever { automaticPayments.follow() }.doSuspendableAnswer {
            inPayments.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { delay(50) }
                hasStopped = true
            }
        }
        doAnswer { hadStopped = hasStopped }.whenever(store).wipe()
        runningWallet()
        inPayments.await()

        sut.wipe()

        assertEquals(true, hadStopped)
    }

    @Test
    fun `automatic payments that fail don't end the feed`() = feedTest {
        whenever { automaticPayments.follow() }.doSuspendableAnswer { throw IOException("settings") }
        val service = createSut(StandardTestDispatcher(testScheduler))
        var isReading = false

        runningWallet(service, receive = {
            isReading = true
            try {
                awaitCancellation()
            } finally {
                isReading = false
            }
        })
        runCurrent()

        assertTrue(isReading)
    }

    @Test
    fun `a feed is read on for as long as the server doesn't answer`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        var isAnswering = false
        var reads = 0
        stubReads(wallet) {
            reads++
            if (isAnswering) report() else throw WalletException.RetryLater(failure("dispatch_unavailable"))
        }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runWallet(wallet)

        repeat(24) {
            val before = reads
            advanceTimeBy(1.hours)
            assertTrue(reads - before >= 100, "It read ${reads - before} times in hour $it")
        }
        isAnswering = true
        advanceTimeBy(1.minutes)

        verify(automaticPayments).onReceived(isAtEnd = true, mayStart = true)
    }

    @Test
    fun `a feed whose wallet was closed under it stops reading`() = feedTest {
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
    fun `a feed whose wallet was closed under its resume stops reading`() = feedTest {
        val wallet = mock<NativeWallet>()
        var isClosed = false
        var readsAfter = 0
        stubReads(wallet) {
            if (isClosed) {
                readsAfter++
                throw WalletException.Closed()
            }
            report()
        }
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            isClosed = true
            throw WalletException.Closed()
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(1.minutes)

        assertEquals(1, readsAfter)
        verifyBlocking(wallet, times(1)) { resumePayments() }
    }

    @Test
    fun `payments resume once, only after a new enrollment's records are listed`() = feedTest {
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

        assertTrue(leftAtResume.single() <= 1)
        assertTrue(left.isEmpty())
    }

    @Test
    fun `records that stay unlisted are asked for less and less often, and anew once listed`() = feedTest {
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
    fun `the requests count as synced only once a new enrollment's records are listed`() = feedTest {
        val wallet = mock<NativeWallet>()
        val left = ArrayDeque(listOf(report(recordsUnlisted = "retry"), report()))
        stubReads(wallet, left)
        val leftAtSync = mutableListOf<Int>()
        whenever(requests.onSynced()).thenAnswer { leftAtSync += left.size }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        runCurrent()
        verifyBlocking(automaticPayments, never()) { onReceived(any(), any()) }
        advanceTimeBy(5.seconds)

        assertEquals(listOf(0), leftAtSync)
        verifyBlocking(automaticPayments) { onReceived(eq(true), any()) }
    }

    @Test
    fun `a payment resume that failed is tried again a minute later`() = feedTest {
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) {
            if (++reads > 1) delay(1.minutes)
            report()
        }
        var resumes = 0
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            if (++resumes == 1) error("offline")
            emptyList()
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(59.seconds)
        assertEquals(1, resumes)
        advanceTimeBy(1.hours)

        assertEquals(2, resumes)
    }

    @Test
    fun `a payment paykit left unfinished resumes until its failure reaches the requests`() = feedTest {
        val failed = PaymentOutcome.Failed("attempt", "on-chain send failed")
        var stage = PaymentStage.PAYING
        val payment = paymentEntry { stage }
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
        assertEquals(1, resumes, "Not after every read")
        advanceTimeBy(1.hours)

        assertEquals(3, resumes)
        verify(requests).handleOutcomes(listOf(failed), wallet)
    }

    @Test
    fun `a payment from before a restart is settled though the first reads stop and only a later one ends`() =
        feedTest {
            val wallet = mock<NativeWallet>()
            var reads = 0
            stubReads(wallet) {
                if (reads == 3) awaitCancellation()
                report(stopped = ++reads < 3)
            }
            var stage = PaymentStage.PAYING
            val payment = paymentEntry { stage }
            whenever(wallet.payments()).thenReturn(listOf(payment))
            val paid = PaymentOutcome.Paid("first", "message")
            val resumedAt = mutableListOf<Long>()
            // Paykit repeats no payment before it read the whole feed.
            whenever(wallet.resumePayments()).doSuspendableAnswer {
                resumedAt += testScheduler.currentTime / 1_000
                if (reads < 3) return@doSuspendableAnswer listOf(PaymentOutcome.Uncertain("first"))
                stage = PaymentStage.FINISHED
                listOf(paid)
            }

            createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
            advanceTimeBy(1.hours)

            assertEquals(listOf(60L), resumedAt)
            verify(requests).handleOutcomes(listOf(paid), wallet)
        }

    @Test
    fun `a payment left by a start whose read was cut off is settled once, as the feed is read to its end`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            doAnswer { paymentNews.update { it.copy(returns = it.returns + 1) } }.whenever(requests).onReturn()
            val wallet = mock<NativeWallet>()
            var isOnline = true
            var pagesLeft = 3
            stubReads(wallet) {
                if (pagesLeft == 0) awaitCancellation()
                if (!isOnline) throw WalletException.RetryLater(failure("transport"))
                report(more = --pagesLeft > 0).also { isOnline = pagesLeft != 2 }
            }
            var stage = PaymentStage.PAYING
            val payment = paymentEntry { stage }
            whenever(wallet.payments()).thenReturn(listOf(payment))
            val paid = PaymentOutcome.Paid("first", "message")
            val resumedAt = mutableListOf<Long>()
            whenever(wallet.resumePayments()).doSuspendableAnswer {
                resumedAt += testScheduler.currentTime / 1_000
                if (pagesLeft > 0) return@doSuspendableAnswer listOf(PaymentOutcome.Uncertain("first"))
                stage = PaymentStage.FINISHED
                listOf(paid)
            }

            service.runWallet(wallet)
            repeat(2) {
                advanceTimeBy(5.seconds)
                service.onReturn()
            }
            advanceTimeBy(30.seconds)
            assertEquals(emptyList(), resumedAt)
            verifyBlocking(automaticPayments, never()) { onReceived(eq(true), any()) }
            isOnline = true
            advanceTimeBy(1.hours)

            // The feed tries again every half a minute while it has no connection.
            assertEquals(listOf(60L), resumedAt)
            verify(requests).handleOutcomes(listOf(paid), wallet)
            verifyBlocking(automaticPayments) { onReceived(eq(true), any()) }
        }

    @Test
    fun `a payment paykit calls uncertain resumes again right after the next whole read`() = feedTest {
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) {
            if (reads == 3) awaitCancellation()
            if (reads > 0) delay(10.seconds)
            report(more = ++reads == 2)
        }
        var stage = PaymentStage.PAYING
        val payment = paymentEntry { stage }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        val paid = PaymentOutcome.Paid("first", "message")
        val resumedAt = mutableListOf<Long>()
        // A message of the payee waits for the read that is whole again.
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumedAt += testScheduler.currentTime / 1_000
            if (reads < 3) return@doSuspendableAnswer listOf(PaymentOutcome.Uncertain("first"))
            stage = PaymentStage.FINISHED
            listOf(paid)
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(1.hours)

        assertEquals(listOf(0L, 20), resumedAt)
        verify(requests).handleOutcomes(listOf(paid), wallet)
    }

    @Test
    fun `a payment paykit calls uncertain resumes again after the next whole read also when it wasn't handled`() =
        feedTest {
            val wallet = mock<NativeWallet>()
            var reads = 0
            stubReads(wallet) {
                if (++reads == 3) awaitCancellation()
                if (reads > 1) delay(20.seconds)
                report()
            }
            val payment = paymentEntry { PaymentStage.PAYING }
            whenever(wallet.payments()).thenReturn(listOf(payment))
            whenever(requests.handleOutcomes(any(), any())).doSuspendableAnswer { error("full") }
            val resumedAt = mutableListOf<Long>()
            whenever(wallet.resumePayments()).doSuspendableAnswer {
                resumedAt += testScheduler.currentTime / 1_000
                listOf(PaymentOutcome.Uncertain("first"))
            }

            createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
            advanceTimeBy(50.seconds)

            assertEquals(listOf(0L, 20), resumedAt)
        }

    @Test
    fun `a payment paykit calls uncertain resumes again after a whole read that ends once paykit said so`() = feedTest {
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) {
            if (++reads == 4) awaitCancellation()
            if (reads > 1) delay(20.seconds)
            report()
        }
        val payment = paymentEntry { PaymentStage.PAYING }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        val resumedAt = mutableListOf<Long>()
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumedAt += testScheduler.currentTime / 1_000
            // It waits for the wallet first, and a read ends meanwhile.
            if (resumedAt.size == 1) delay(30.seconds)
            listOf(PaymentOutcome.Uncertain("first"))
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(80.seconds)

        assertEquals(listOf(0L, 40), resumedAt)
    }

    @Test
    fun `a read that left a message waiting is no whole read for an uncertain payment, one without keys is`() =
        feedTest {
            val deferred = WalletEventData.Inbox(InboxEvent.ProtocolDeferred(1uL, null, "paykit", "allowance"))
            val wallet = mock<NativeWallet>()
            var reads = 0
            stubReads(wallet) {
                if (++reads == 4) awaitCancellation()
                if (reads > 1) delay(20.seconds)
                val events = listOf(WalletEvent(byteArrayOf(1), emptyList(), deferred)).filter { reads == 2 }
                report(scopeKeysAwaited = true, events = events)
            }
            whenever(requests.onRead(any(), any())).thenAnswer { PaykitFeedReadEnd.of(it.getArgument(1)) }
            val payment = paymentEntry { PaymentStage.PAYING }
            whenever(wallet.payments()).thenReturn(listOf(payment))
            val resumedAt = mutableListOf<Long>()
            whenever(wallet.resumePayments()).doSuspendableAnswer {
                resumedAt += testScheduler.currentTime / 1_000
                listOf(PaymentOutcome.Uncertain("first"))
            }

            createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
            advanceTimeBy(50.seconds)

            assertEquals(listOf(0L, 40), resumedAt)
        }

    @Test
    fun `a read still handled when paykit answers isn't the one an uncertain payment waits for`() = feedTest {
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) {
            if (++reads == 4) awaitCancellation()
            if (reads > 1) delay(20.seconds)
            report()
        }
        afterAnswer = { if (reads == 2) delay(15.seconds) }
        val payment = paymentEntry { PaymentStage.PAYING }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        val resumedAt = mutableListOf<Long>()
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumedAt += testScheduler.currentTime / 1_000
            if (resumedAt.size == 1) delay(30.seconds)
            listOf(PaymentOutcome.Uncertain("first"))
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(80.seconds)

        assertEquals(listOf(0L, 55), resumedAt)
    }

    @Test
    fun `a payment called uncertain before is asked for again when its end couldn't be handled`() = feedTest {
        val paid = PaymentOutcome.Paid("first", "message")
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        val payment = paymentEntry { PaymentStage.FINISHED }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        // Handling it failed before that changed.
        whenever(requests.uncertainPayments()).thenReturn(setOf("first"))
        var resumes = 0
        whenever(requests.handleOutcomes(any(), any())).doSuspendableAnswer { if (resumes == 1) error("full") }
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumes++
            listOf(paid)
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(1.hours)

        assertEquals(2, resumes)
        verify(requests, times(2)).handleOutcomes(listOf(paid), wallet)
    }

    @Test
    fun `an uncertain payment still resumes after the next whole read when paykit was asked without the ledger`() =
        feedTest {
            val wallet = mock<NativeWallet>()
            var reads = 0
            stubReads(wallet) {
                if (++reads == 3) awaitCancellation()
                if (reads > 1) delay(70.seconds)
                report()
            }
            val payment = paymentEntry { PaymentStage.PAYING }
            whenever(wallet.payments()).thenReturn(listOf(payment))
            whenever(requests.uncertainPayments()).thenReturn(emptySet(), null)
            val resumedAt = mutableListOf<Long>()
            // Paykit names it only until that is acknowledged.
            whenever(wallet.resumePayments()).doSuspendableAnswer {
                resumedAt += testScheduler.currentTime / 1_000
                if (resumedAt.size == 1) listOf(PaymentOutcome.Uncertain("first")) else emptyList()
            }

            createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
            advanceTimeBy(100.seconds)

            assertEquals(listOf(0L, 60, 70), resumedAt)
        }

    @Test
    fun `a payment paykit called uncertain before the start resumes again after the next whole read too`() = feedTest {
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) {
            if (reads == 3) awaitCancellation()
            if (reads > 0) delay(10.seconds)
            report(more = ++reads == 2)
        }
        val payment = paymentEntry { PaymentStage.PAYING }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(requests.uncertainPayments()).thenReturn(setOf("first"))
        val resumedAt = mutableListOf<Long>()
        // Paykit names it only until that is acknowledged.
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumedAt += testScheduler.currentTime / 1_000
            emptyList()
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(50.seconds)

        assertEquals(listOf(0L, 20), resumedAt)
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

        assertTrue(readOnce(wallet))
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
    fun `a feed read counts from when it returned and is shown before anything acts on it`() = test {
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())
        whenever(wallet.feedWait(any())).thenReturn(FeedWake.QUIET)
        whenever(contactLists.onReading()).thenReturn(7L)

        readOnce(wallet)

        val order = inOrder(requests, contactLists, automaticPayments)
        order.verify(contactLists).onReading()
        order.verify(requests).onRead(wallet, report)
        order.verify(contactLists).onRead(removals = 7L, hasSentAll = true)
        order.verify(requests).showRead(wallet, hasEvents = false)
        order.verify(requests).onSynced()
        order.verify(contactLists).afterReceive()
        order.verify(requests).afterReceive(wallet)
        order.verify(automaticPayments).onReceived(eq(true), any())
    }

    @Test
    fun `a removal Paykit kept was sent once a read did all of this wallet's own, also while it waits for a key`() =
        test {
            val wallet = mock<NativeWallet>()
            whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
            whenever(wallet.notices()).thenReturn(emptyList())
            whenever(wallet.feedWait(any())).thenReturn(FeedWake.QUIET)
            whenever(requests.onRead(any(), any())).thenAnswer { PaykitFeedReadEnd.of(it.getArgument(1)) }

            for ((report, isSent) in listOf(report(more = true) to false, report(scopeKeysAwaited = true) to true)) {
                clearInvocations(contactLists)
                whenever(wallet.receive()).thenReturn(report)

                readOnce(wallet)

                verify(contactLists).onRead(any(), hasSentAll = eq(isSent))
            }
        }

    @Test
    fun `a contact who can't be reached holds up no feed read, and what a read queues follows in a pass of its own`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            val event = mock<WalletEvent> { on { data } doReturn mock<WalletEventData.Inbox>() }
            val news = report(events = listOf(event), sequence = 2uL)
            val arrival = CompletableDeferred<Unit>()
            val reports = ArrayDeque(listOf(report(sequence = 1uL), news))
            stubReads(wallet) {
                if (reports.size == 1) arrival.await()
                reports.removeFirstOrNull() ?: awaitCancellation()
            }
            val lookup = CompletableDeferred<Unit>()
            whenever(wallet.flush()).doSuspendableAnswer { lookup.await() }

            service.runIfCurrent(wallet, isCurrent = true)
            runCurrent()
            arrival.complete(Unit)
            runCurrent()

            verifyBlocking(wallet, times(3)) { receive() }
            verifyBlocking(requests) { showRead(wallet, hasEvents = true) }
            verifyBlocking(requests, times(2)) { afterReceive(wallet) }
            verifyBlocking(wallet, times(1)) { flush() }

            lookup.complete(Unit)
            runCurrent()
            verifyBlocking(wallet, times(2)) { flush() }
        }

    @Test
    fun `what a read brought is read for the lists before the feed is read on, but not for good`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val event = WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Other)
        val reports = ArrayDeque(List(2) { report(events = listOf(event)) })
        stubReads(wallet, reports)
        val lists = CompletableDeferred<Unit>()
        whenever(requests.readLists(wallet)).doSuspendableAnswer { if (reports.size < 2) lists.await() }

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        verifyBlocking(requests) { showRead(wallet, hasEvents = true) }
        verifyBlocking(wallet, times(1)) { receive() }

        lists.complete(Unit)
        whenever(requests.readLists(wallet)).doSuspendableAnswer { awaitCancellation() }
        runCurrent()
        verifyBlocking(wallet, times(2)) { receive() }

        advanceTimeBy(3.seconds)
        verifyBlocking(wallet, times(3)) { receive() }
    }

    @Test
    fun `a sending pass lets the lists be read first, but not for good`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        val followed = CompletableDeferred<Unit>()
        whenever(requests.afterReceive(wallet)).doSuspendableAnswer { followed.await() }
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        verifyBlocking(requests) { showRead(wallet, hasEvents = false) }
        verifyBlocking(wallet, never()) { flush() }

        followed.complete(Unit)
        runCurrent()
        inOrder(requests, wallet) {
            verifyBlocking(requests) { afterReceive(wallet) }
            verifyBlocking(requests) { readLists(wallet) }
            verifyBlocking(wallet) { flush() }
        }

        clearInvocations(wallet)
        whenever(requests.readLists(wallet)).doSuspendableAnswer { awaitCancellation() }
        service.sendQueued()
        advanceTimeBy(2.seconds)
        verifyBlocking(wallet, never()) { flush() }
        runCurrent()
        verifyBlocking(wallet) { flush() }
    }

    @Test
    fun `reminders hold up nothing that follows a read, and one look makes up for all reads meanwhile`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val arrivals = Channel<WalletReceiveReport>(Channel.UNLIMITED)
        stubReads(wallet) { arrivals.receive() }
        val looks = mutableListOf<CompletableDeferred<Unit>>()
        whenever(reminders.reschedule(any())).doSuspendableAnswer {
            CompletableDeferred<Unit>().also { look -> looks += look }.await()
        }
        service.runIfCurrent(wallet, isCurrent = true)

        repeat(3) {
            arrivals.send(report())
            runCurrent()
        }

        verifyBlocking(automaticPayments, times(3)) { onReceived(any(), any()) }
        assertEquals(1, looks.size, "Never two at once")
        repeat(2) {
            looks.last().complete(Unit)
            runCurrent()
        }
        assertEquals(2, looks.size)
    }

    @Test
    fun `the reminders wait for a payment by hand as the lists do, and read no payments`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        val asked = mutableListOf<Pair<Boolean, Boolean>>()
        whenever(requests.recurringRequests()).doSuspendableAnswer {
            emptyList<PaykitIncomingRequest>().also { asked += isReadingForReminders() to isWithoutPaidWith() }
        }
        whenever(reminders.reschedule(any())).doSuspendableAnswer {
            it.getArgument<suspend () -> List<PaykitIncomingRequest>>(0)()
            Unit
        }

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()

        assertEquals(listOf(true to true), asked)
    }

    @Test
    fun `news of a cancelled subscription moves the reminders also while a request is open to pay`() = feedTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wallet = mock<NativeWallet>().also { it.stubFromLists() }
        val requests = requestsOf(wallet, PaykitPaymentPlans(), dispatcher)
        val service = createSut(dispatcher, requests = requests)
        stubLists(wallet, request(BOB_BYTES, OneTimeRequestStatus.OPEN))
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(cancelledSubscription()))
        stubReads(wallet, ArrayDeque(listOf(report())))
        val reminded = mutableListOf<PaykitIncomingRequest>()
        whenever(reminders.reschedule(any())).doSuspendableAnswer {
            reminded += it.getArgument<suspend () -> List<PaykitIncomingRequest>>(0)()
            Unit
        }
        backgroundScope.launch { requests.whileOpen(MutableStateFlow(Unit), flowOf(true)) { true } }
        runCurrent()

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()

        assertEquals(listOf(false), reminded.map { it.isRenewing })
    }

    @Test
    fun `granting notifications moves the reminders as news does, and reads no payments`() = feedTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wallet = mock<NativeWallet>().also { it.stubFromLists() }
        val requests = requestsOf(wallet, PaykitPaymentPlans(), dispatcher)
        val service = createSut(dispatcher, requests = requests)
        stubLists(wallet, request(BOB_BYTES, OneTimeRequestStatus.OPEN))
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(cancelledSubscription()))
        stubReads(wallet, ArrayDeque(listOf(report())))
        var onGranted: (suspend () -> List<PaykitIncomingRequest>)? = null
        whenever(reminders.followNotifications(any())).doSuspendableAnswer {
            onGranted = it.getArgument(0)
            awaitCancellation()
        }
        backgroundScope.launch { requests.whileOpen(MutableStateFlow(Unit), flowOf(true)) { true } }
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        clearInvocations(wallet)
        requests.notifyChanged()

        val read = backgroundScope.async { checkNotNull(onGranted)() }
        runCurrent()

        assertTrue(read.isCompleted)
        verify(wallet, never()).payments()
    }

    @Test
    fun `a sending pass lets the lists be read before it and after it, also when it fails`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()

        for (failure in listOf(null, AppError("offline"))) {
            whenever(wallet.flush()).doSuspendableAnswer { failure?.let { throw it } }
            clearInvocations(wallet, requests)

            service.sendQueued()
            runCurrent()

            inOrder(requests, wallet) {
                verifyBlocking(requests) { readLists(wallet) }
                verifyBlocking(wallet) { flush() }
                // Before the lists are told, once, so they show a request that it delivered as sent.
                verifyBlocking(requests) { followDeliveries(wallet) }
                verify(requests).notifyChanged()
                verifyBlocking(wallet, never()) { flush() }
            }
        }
    }

    @Test
    fun `what a change in the app queues goes out at once and holds up nothing, whatever is being sent`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        verifyBlocking(wallet, times(2)) { receive() }
        whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }
        clearInvocations(wallet)

        service.onStoreChanged()
        service.sendQueued()
        verify(storeBackups).onChanged()
        runCurrent()

        verifyBlocking(wallet, times(1)) { flush() }
    }

    @Test
    fun `what can't be sent slows no read down and is tried again after a pause`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(List(3) { report() }))
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.flush()).doSuspendableAnswer { throw AppError("offline") }

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        verifyBlocking(wallet, times(4)) { receive() }
        verifyBlocking(wallet, atLeastOnce()) { flush() }

        clearInvocations(wallet)
        advanceTimeBy(61.seconds)
        verifyBlocking(wallet) { flush() }
        assertFalse(service.isPaused.value)
    }

    @Test
    fun `the lists are read again after a sending pass, which can bring news also when it fails`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()

        for (failure in listOf(null, AppError("offline"))) {
            val sending = CompletableDeferred<Unit>()
            whenever(wallet.flush()).doSuspendableAnswer {
                sending.await()
                failure?.let { throw it }
            }
            service.sendQueued()
            runCurrent()
            clearInvocations(requests)

            sending.complete(Unit)
            runCurrent()

            verify(requests, description("$failure")).notifyChanged()
        }
    }

    @Test
    fun `what a sending pass delivered shows while it still waits for a contact who can't be reached`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }
        var isDelivered = false
        whenever(requests.followDeliveries(wallet)).thenAnswer { isDelivered.also { isDelivered = false } }
        clearInvocations(wallet, requests)

        service.sendQueued()
        advanceTimeBy(2.seconds)
        runCurrent()
        verifyBlocking(wallet, times(1)) { flush() }
        verify(requests, never()).notifyChanged()

        isDelivered = true
        advanceTimeBy(2.seconds)
        runCurrent()
        verify(requests, times(1)).notifyChanged()
        verifyBlocking(wallet, times(1)) { flush() }
    }

    @Test
    fun `what is refused as paused while it is sent pauses the wallet`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = pausedWallet()
        whenever(wallet.paused()).thenReturn(null)
        whenever(wallet.flush()).doSuspendableAnswer { throw refusal("paused") }

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()

        assertTrue(service.isPaused.value)
    }

    @Test
    fun `a removal found while something is sent has the feed read at once, and closes the wallet once`() = feedTest {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        var isRemoved = false
        stubReads(wallet) { if (isRemoved) throw removal() else report() }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        whenever(wallet.flush()).doSuspendableAnswer {
            isRemoved = true
            throw removal()
        }

        service.runWallet(wallet)
        advanceTimeBy(1.seconds)

        verifyBlocking(wallet, times(2)) { receive() }
        verifyBlocking(wallet, times(1)) { shutdown() }
        verify(requests, times(1)).onAppRemoved("0102", wallet)
        assertNull(service.nativeWallet)
    }

    @Test
    fun `a message a failed call can have left goes out after a read of the feed, which comes at once`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { report() }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runWallet(wallet)
        advanceTimeBy(1.seconds)
        clearInvocations(wallet, storeBackups)

        service.onMessageLeft(readsNow = true)
        advanceTimeBy(1.seconds)

        inOrder(wallet) {
            verifyBlocking(wallet) { receive() }
            verifyBlocking(wallet) { flush() }
        }
        verify(storeBackups).onChanged()
        verifyBlocking(wallet, times(1)) { receive() }
        verifyBlocking(wallet, times(1)) { flush() }
    }

    @Test
    fun `a message left by a call the feed makes again goes out after the next read, which comes as usual`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { report() }
            whenever(wallet.feedWait(any())).doSuspendableAnswer {
                delay(it.getArgument<Int>(0).seconds)
                FeedWake.QUIET
            }
            service.runWallet(wallet)
            // Between two reads, with minutes to go until the next pass that comes by itself.
            advanceTimeBy(200.seconds)
            clearInvocations(wallet, storeBackups)

            service.onMessageLeft(readsNow = false)
            advanceTimeBy(30.seconds)
            verifyBlocking(wallet, never()) { receive() }
            verify(storeBackups).onChanged()

            advanceTimeBy(20.seconds)
            inOrder(wallet) {
                verifyBlocking(wallet) { receive() }
                verifyBlocking(wallet) { flush() }
            }
        }

    @Test
    fun `a feed that waits to be read again after an error is read at once for a message left`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) {
            reads++
            if (reads == 1) throw WalletException.RetryLater(failure("transport"))
            report()
        }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runWallet(wallet)
        advanceTimeBy(1.seconds)
        assertEquals(1, reads)

        service.onMessageLeft(readsNow = true)
        advanceTimeBy(1.seconds)

        assertEquals(2, reads)
    }

    @Test
    fun `a contact being looked up holds a sign-out up only shortly, and no shutdown or pause`() = feedTest {
        val shutdown: suspend (PaykitWalletService) -> Unit = { it.shutdown() }
        val ends = teardowns().drop(2).map { it to 3.seconds } + (("shutdown" to shutdown) to Duration.ZERO)
        for ((teardown, longest) in ends) {
            val (name, end) = teardown
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report())))
            whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }
            service.runIfCurrent(wallet, isCurrent = true)
            runCurrent()
            verifyBlocking(wallet) { flush() }
            val start = testScheduler.currentTime

            end(service)

            assertEquals(longest.inWholeMilliseconds, testScheduler.currentTime - start, name)
        }
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()

        service.onPaused(wallet)
        runCurrent()

        verify(contactLists).forgetAll()
        service.shutdown()
    }

    @Test
    fun `payments that take long to look up hold up neither the reads nor the public endpoints`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report(), report())))
        whenever(wallet.resumePayments()).doSuspendableAnswer { awaitCancellation() }

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()

        verifyBlocking(wallet, times(3)) { receive() }
        verify(requests, atLeastOnce()).onSynced()
        verifyBlocking(requests, atLeastOnce()) { afterReceive(wallet) }
        verifyBlocking(publicEndpoints, atLeastOnce()) { syncIfOwed(wallet) }
        verifyBlocking(automaticPayments, atLeastOnce()) { onReceived(eq(true), any()) }
        inOrder(requests, wallet) {
            verifyBlocking(requests) { readLists(wallet) }
            verifyBlocking(wallet) { resumePayments() }
        }
    }

    @Test
    fun `what a resume or a reconciliation leaves to send goes out, also when it fails or tells nothing`() = feedTest {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val next = CompletableDeferred<Unit>()
        val reports = ArrayDeque(List(2) { report() })
        stubReads(wallet) {
            if (reports.size == 1) next.await()
            reports.removeFirstOrNull() ?: awaitCancellation()
        }
        whenever(wallet.resumePayments()).doSuspendableAnswer { error("offline") }
        whenever(wallet.finishReconciliation()).thenReturn(ReconciliationFinish.Later)
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        verifyBlocking(wallet, never()) { resumePayments() }
        verifyBlocking(wallet, times(1)) { flush() }

        next.complete(Unit)
        runCurrent()
        verifyBlocking(wallet, times(2)) { flush() }

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        clearInvocations(requests)
        runCurrent()
        verifyBlocking(wallet, times(1)) { resumePayments() }
        verify(requests, atLeastOnce()).expireReads()
        verifyBlocking(wallet, times(3)) { flush() }
    }

    @Test
    fun `leaving sends what waits, then waits for the usdt payment just made and sends its proof`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = openWallet(service)
        val settled = CompletableDeferred<Unit>()
        stubRecentUsdt { settled.await() }
        val sent = CompletableDeferred<Unit>()

        val finishing = launch { service.finishRecentPayments() }
        runCurrent()
        verifyBlocking(wallet, times(1)) { flush() }
        assertTrue(finishing.isActive)

        whenever(wallet.flush()).doSuspendableAnswer { sent.await() }
        settled.complete(Unit)
        runCurrent()
        verifyBlocking(wallet, times(2)) { flush() }
        assertTrue(finishing.isActive)
        sent.complete(Unit)
        runCurrent()

        assertTrue(finishing.isCompleted)
        // It pays and settles nothing itself.
        verifyBlocking(wallet, never()) { resumePayments() }
        verifyBlocking(requests, never()) { handleOutcomes(any(), any()) }
    }

    @Test
    fun `leaving waits for nothing without a usdt payment just made, or an open wallet that may pay`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        stubRecentUsdt { awaitCancellation() }
        service.finishRecentPayments()

        val wallet = openWallet(service)
        whenever(requests.hasRecentUsdt()).thenReturn(false)
        service.finishRecentPayments()

        whenever(requests.hasRecentUsdt()).thenReturn(true)
        service.onPaused(wallet)
        service.finishRecentPayments()

        runCurrent()
        assertEquals(0L, testScheduler.currentTime)
        verifyBlocking(requests, never()) { awaitRecentUsdt(any()) }
        verifyBlocking(wallet, never()) { flush() }
    }

    @Test
    fun `what ends the wallet or its sign-in ends the wait for a payment just made at once`() = feedTest {
        val ends = mapOf<String, suspend (PaykitWalletService, NativeWallet) -> Unit>(
            "shutdown" to { service, _ -> service.shutdown() },
            "sign-out" to { service, _ -> service.signOut() },
            "wipe" to { service, _ -> service.wipe() },
            "another phone" to { service, wallet -> service.onPaused(wallet) },
        )
        stubRecentUsdt { awaitCancellation() }
        val dispatcher = StandardTestDispatcher(testScheduler)
        for ((name, end) in ends) {
            val service = createSut(dispatcher)
            val wallet = openWallet(service)
            val finishing = launch(dispatcher) { service.finishRecentPayments() }
            runCurrent()
            verifyBlocking(requests) { awaitRecentUsdt(wallet) }
            assertTrue(finishing.isActive, name)

            val ending = launch(dispatcher) { end(service, wallet) }
            runCurrent()

            assertTrue(finishing.isCompleted, name)
            ending.join()
            service.shutdown()
        }
    }

    @Test
    fun `a wait for a payment just made that fails ends, and the next one goes on`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = openWallet(service)
        var settle: suspend () -> Unit = { throw AppError("offline") }
        stubRecentUsdt { settle() }

        service.finishRecentPayments()

        settle = {}
        clearInvocations(wallet)
        service.finishRecentPayments()
        verifyBlocking(wallet, atLeastOnce()) { flush() }
    }

    /** A wallet that [service] opened, past its first read and the pass that follows it. */
    private suspend fun TestScope.openWallet(service: PaykitWalletService): NativeWallet {
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        clearInvocations(wallet, requests)
        return wallet
    }

    /** A USDT payment was just made, and Paykit knows how it ended once [settled] returns. */
    private suspend fun stubRecentUsdt(settled: suspend () -> Unit) {
        whenever(requests.hasRecentUsdt()).thenReturn(true)
        whenever(requests.awaitRecentUsdt(any())).doSuspendableAnswer { settled() }
    }

    @Test
    fun `one sending pass follows the first read, however long it takes to show it`() = feedTest {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(requests.showRead(wallet, hasEvents = false)).doSuspendableAnswer { delay(1.seconds) }

        service.runIfCurrent(wallet, isCurrent = true)
        advanceTimeBy(30.seconds)

        verifyBlocking(wallet, times(1)) { finishReconciliation() }
        verifyBlocking(wallet, times(1)) { flush() }
    }

    @Test
    fun `a read that began before the last one was looked at says so to the automatic payments`() = test {
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { report() }
        val reads = mutableListOf<PaykitWalletService.FeedRead>()
        repeat(2) { sut.readFeedOnce(wallet, PaykitSendPasses()) { reads += it } }

        reads.forEach { sut.followRead(wallet, it) }
        readOnce(wallet)

        inOrder(automaticPayments) {
            verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = true) }
            verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = false) }
            verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = true) }
        }
    }

    @Test
    fun `an allowance may start only after a read that left nothing waiting`() = test {
        val wallet = mock<NativeWallet>()
        val kept = WalletEventData.Delivery(DeliveryEvent.KeptBatchesWaiting(1uL, "code"))
        val deferred = WalletEventData.Inbox(InboxEvent.ProtocolDeferred(1uL, null, "paykit", "allowance"))
        fun brought(vararg events: WalletEventData) =
            report(events = events.map { WalletEvent(byteArrayOf(1), emptyList(), it) })
        val reads = listOf(
            brought() to true,
            brought(kept) to false,
            brought(deferred) to false,
            brought(deferred, kept) to false,
            report(scopeKeysAwaited = true) to false,
        )
        stubReads(wallet, ArrayDeque(reads.map { it.first }))
        whenever(requests.onRead(any(), any())).thenAnswer { PaykitFeedReadEnd.of(it.getArgument(1)) }

        for ((_, mayStart) in reads) {
            clearInvocations(automaticPayments)
            readOnce(wallet)
            verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = mayStart) }
        }
    }

    @Test
    fun `an open wallet follows whether its public endpoints are shared, and a failure ends nothing else`() = test {
        val followed = CompletableDeferred<NativeWallet>()
        whenever { publicEndpoints.followSharing(any()) }.doSuspendableAnswer {
            followed.complete(it.getArgument(0))
            throw AppError("offline")
        }

        val wallet = runningWallet(receive = { awaitCancellation() })

        assertEquals(wallet, followed.await())
        verifyBlocking(wallet, timeout(1_000)) { receive() }
        verifyBlocking(wallet, never()) { shutdown() }
        sut.shutdown()
    }

    @Test
    fun `no public endpoints are shared before a ring sign-in knows whether its pubky has a profile`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        val isKnown = CompletableDeferred<Unit>()
        whenever { pubkyRepo.awaitRingAdoption() }.doSuspendableAnswer { isKnown.await() }
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        runCurrent()

        verify(requests, atLeastOnce()).onSynced()
        verifyBlocking(wallet, atLeastOnce()) { flush() }
        verifyBlocking(keepContactPaymentsOn, never()) { invoke() }
        verifyBlocking(publicEndpoints, never()) { followSharing(any()) }
        verifyBlocking(publicEndpoints, never()) { syncIfOwed(any()) }

        // Then at once, not only with the next read.
        isKnown.complete(Unit)
        runCurrent()
        verifyBlocking(keepContactPaymentsOn, times(1)) { invoke() }
        verifyBlocking(publicEndpoints) { followSharing(wallet) }
        verifyBlocking(publicEndpoints, times(1)) { syncIfOwed(wallet) }
    }

    @Test
    fun `the requests are presented and paid, and all is sent, while the public endpoints are still being published`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report(), report())))
            whenever { publicEndpoints.syncIfOwed(wallet) }.doSuspendableAnswer { awaitCancellation() }

            service.runIfCurrent(wallet, isCurrent = true)
            runCurrent()

            verifyBlocking(publicEndpoints, times(1)) { syncIfOwed(wallet) }
            verify(requests, atLeastOnce()).onSynced()
            verifyBlocking(automaticPayments, atLeastOnce()) { onReceived(eq(true), any()) }
            verifyBlocking(wallet, atLeastOnce()) { flush() }
            verifyBlocking(wallet, times(3)) { receive() }
        }

    @Test
    fun `public endpoints that fail to publish slow no read down and go out after the next one`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val next = CompletableDeferred<Unit>()
        val reports = ArrayDeque(listOf(report(), report()))
        stubReads(wallet) {
            if (reports.size == 1) next.await()
            reports.removeFirstOrNull() ?: awaitCancellation()
        }
        whenever { publicEndpoints.syncIfOwed(wallet) }.doSuspendableAnswer { throw AppError("offline") }

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        verifyBlocking(wallet, times(2)) { receive() }
        verifyBlocking(publicEndpoints, times(1)) { syncIfOwed(wallet) }

        next.complete(Unit)
        runCurrent()
        verifyBlocking(publicEndpoints, times(2)) { syncIfOwed(wallet) }
    }

    @Test
    fun `contacts that couldn't be read as the wallet opened are asked for after each whole read of the feed`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
            stubReads(wallet) { reports.receive() }
            service.runIfCurrent(wallet, isCurrent = true)

            reports.send(report(more = true))
            runCurrent()
            verifyBlocking(pubkyRepo, never()) { loadContactsIfUnread() }

            for (count in 1..2) {
                reports.send(report())
                runCurrent()
                verifyBlocking(pubkyRepo, times(count)) { loadContactsIfUnread() }
            }
        }

    @Test
    fun `the public endpoints go out again once the node runs and once it can receive`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        val wallet = mock<NativeWallet>()
        val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
        stubReads(wallet) { reports.receive() }
        service.runIfCurrent(wallet, isCurrent = true)
        val running = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        val receiving = running.copy(channels = persistentListOf(createChannelDetails().copy(isUsable = true)))

        // Before the feed was read, that read publishes them.
        nodeState.value = running
        runCurrent()
        verifyBlocking(publicEndpoints, never()) { syncIfOwed(any()) }

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        reports.send(report())
        runCurrent()
        // The last is a channel that lost its peer for a moment.
        val syncs = listOf(running to 2, receiving to 3, running to 3)
        verifyBlocking(publicEndpoints, times(1)) { syncIfOwed(wallet) }
        for ((state, count) in syncs) {
            nodeState.value = state
            runCurrent()
            verifyBlocking(publicEndpoints, times(count)) { syncIfOwed(wallet) }
        }
    }

    @Test
    fun `the public endpoints wait for the last read of a long feed, so the requests show first`() = test {
        val wallet = readWallet(hasMore = listOf(true, false))

        assertFalse(readOnce(wallet))
        verifyBlocking(publicEndpoints, never()) { syncIfOwed(any()) }

        assertFalse(readOnce(wallet))
        verifyBlocking(publicEndpoints) { syncIfOwed(wallet) }
    }

    @Test
    fun `a feed that comes in parts is shown and followed once, after the last of them`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val parts = listOf(report(more = true, events = listOf(newsEvent())), report(more = true), report())
        stubSlowReads(wallet, 1.seconds, parts)

        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        clearInvocations(requests)
        advanceTimeBy(2_500.milliseconds)
        verifyBlocking(wallet, times(3)) { receive() }
        verifyBlocking(requests, never()) { readLists(any()) }
        verifyBlocking(wallet, never()) { flush() }
        advanceTimeBy(1.seconds)

        verify(requests, times(3)).onRead(eq(wallet), any())
        verifyBlocking(storeBackups, times(3)) { onRead(eq(wallet), any()) }
        verifyBlocking(wallet, times(3)) { unacknowledgedEvents() }
        verifyBlocking(wallet, times(1)) { finishReconciliation() }
        verifyBlocking(requests, times(1)) { showRead(eq(wallet), any()) }
        inOrder(requests, automaticPayments) {
            verify(requests, times(3)).onRead(eq(wallet), any())
            // One of the earlier parts brought the news.
            verifyBlocking(requests) { showRead(wallet, hasEvents = true) }
            verify(requests).onSynced()
            verifyBlocking(requests) { afterReceive(wallet) }
            verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = true) }
        }
        verifyBlocking(requests, times(1)) { afterReceive(wallet) }
        verifyBlocking(automaticPayments, times(1)) { onReceived(any(), any()) }
        verifyBlocking(wallet, times(1)) { notices() }
        verifyBlocking(wallet, atLeastOnce()) { flush() }
    }

    @Test
    fun `each part of a feed stops the payment whose request it ended`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubSlowReads(wallet, 1.seconds, listOf(report(more = true), report(more = true), report()))

        service.runIfCurrent(wallet, isCurrent = true)
        for (count in 1..2) {
            advanceTimeBy(1.seconds)
            runCurrent()
            verifyBlocking(requests, times(count)) { stopEndedPayments(wallet) }
        }
        verifyBlocking(requests, never()) { showRead(any(), any()) }
    }

    @Test
    fun `the screens hear in between of a feed that goes on for long, and it waits for none of their reads`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
            val wallet = mock<NativeWallet>()
            val parts = List(6) { report(more = true, events = if (it == 1) listOf(newsEvent()) else emptyList()) }
            stubSlowReads(wallet, 2.seconds, parts + report())
            service.runIfCurrent(wallet, isCurrent = true)
            runCurrent()
            whenever(requests.readLists(wallet)).doSuspendableAnswer { awaitCancellation() }

            // The first part came after 2 seconds, and the third is the first one that is 3 seconds later.
            advanceTimeBy(5.seconds)
            verifyBlocking(requests, never()) { showRead(any(), any()) }
            advanceTimeBy(8.seconds)

            inOrder(requests, automaticPayments) {
                verifyBlocking(requests) { showRead(wallet, hasEvents = true) }
                // Or a request no Allowance pays would wait for the end of the feed.
                verifyBlocking(automaticPayments) { onListed(follows = true) }
                verifyBlocking(requests) { showRead(wallet, hasEvents = false) }
            }
            verifyBlocking(wallet, times(7)) { receive() }
            verifyBlocking(requests, never()) { afterReceive(wallet) }
            verify(requests, never()).onSynced()

            advanceTimeBy(3.seconds)
            verifyBlocking(requests, times(1)) { afterReceive(wallet) }
            verify(requests).onSynced()
        }

    @Test
    fun `what the parts of a feed brought is shown and followed when the next one fails`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        whenever(requests.onRead(any(), any())).thenAnswer { PaykitFeedReadEnd.of(it.getArgument(1)) }
        val reads = ArrayDeque<() -> WalletReceiveReport>(
            listOf(
                { report(more = true, events = listOf(newsEvent())) },
                { throw WalletException.RetryLater(failure("transport")) },
                { report() },
            ),
        )
        stubReads(wallet) {
            delay(1.seconds)
            reads.removeFirstOrNull()?.invoke() ?: awaitCancellation()
        }
        service.runIfCurrent(wallet, isCurrent = true)

        advanceTimeBy(1_500.milliseconds)
        verify(requests).onRead(eq(wallet), any())
        verifyBlocking(wallet, never()) { finishReconciliation() }
        verifyBlocking(requests, never()) { showRead(any(), any()) }
        verifyBlocking(requests, never()) { afterReceive(any()) }

        advanceTimeBy(8.seconds)
        inOrder(wallet, requests) {
            verifyBlocking(wallet) { finishReconciliation() }
            verifyBlocking(requests) { showRead(wallet, hasEvents = true) }
            verifyBlocking(requests) { afterReceive(wallet) }
        }
        verifyBlocking(wallet, times(1)) { finishReconciliation() }
        verifyBlocking(requests, times(1)) { showRead(any(), any()) }
        verifyBlocking(requests, times(1)) { afterReceive(any()) }
        verifyBlocking(automaticPayments) { onReceived(isAtEnd = false, mayStart = false) }
        verifyBlocking(wallet) { flush() }
        verify(requests, never()).onSynced()

        advanceTimeBy(30.seconds)
        verifyBlocking(wallet, times(2)) { finishReconciliation() }
        verifyBlocking(requests, times(1)) { showRead(wallet, hasEvents = false) }
        verifyBlocking(requests, times(2)) { afterReceive(wallet) }
        verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = true) }
    }

    @Test
    fun `the parts before a failed one aren't reconciled for a lost account or a removed app`() = feedTest {
        val offline = WalletException.RetryLater(failure("transport"))
        val failures = listOf<Pair<String, suspend (NativeWallet) -> Nothing>>(
            "started again" to {
                accountLoss.reset()
                throw offline
            },
            "removed" to { throw removal() },
            "lost" to {
                whenever(it.accountLoss()).thenReturn(ACCOUNT_LOSS)
                throw offline
            },
        )
        for ((name, fail) in failures) {
            clearInvocations(requests)
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            var reads = 0
            stubReads(wallet) { if (++reads == 1) report(more = true) else fail(wallet) }
            service.runIfCurrent(wallet, isCurrent = true)

            advanceTimeBy(10.seconds)

            assertEquals(2, reads, name)
            verifyBlocking(wallet, never()) { finishReconciliation() }
            verifyBlocking(requests, times(1)) { showRead(wallet, hasEvents = false) }
            verifyBlocking(requests, times(1)) { afterReceive(wallet) }
            service.shutdown()
        }
    }

    @Test
    fun `a wallet found closed as the parts before a failed one are reconciled ends the feed`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) {
            if (++reads == 1) report(more = true) else throw WalletException.RetryLater(failure("transport"))
        }
        whenever(wallet.finishReconciliation()).thenAnswer { throw WalletException.Closed() }
        service.runIfCurrent(wallet, isCurrent = true)

        advanceTimeBy(2.minutes)

        assertEquals(2, reads)
        verifyBlocking(wallet, times(1)) { finishReconciliation() }
        verifyBlocking(requests, never()) { showRead(any(), any()) }
        verifyBlocking(requests, never()) { afterReceive(any()) }
    }

    @Test
    fun `the parts of a feed are followed once also when the last one fails after the screens were told`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        whenever(requests.onRead(any(), any())).thenAnswer { PaykitFeedReadEnd.of(it.getArgument(1)) }
        stubReads(wallet, ArrayDeque(listOf(report(more = true, events = listOf(newsEvent())), report(), report())))
        var failures = 1
        whenever(contactLists.afterReceive()).thenAnswer { if (failures-- > 0) error("full") }
        service.runIfCurrent(wallet, isCurrent = true)

        advanceTimeBy(10.seconds)
        verifyBlocking(requests, times(1)) { showRead(wallet, hasEvents = true) }
        verifyBlocking(requests, times(1)) { afterReceive(wallet) }
        verifyBlocking(automaticPayments, times(1)) { onReceived(any(), any()) }
        verifyBlocking(automaticPayments) { onReceived(isAtEnd = false, mayStart = false) }

        advanceTimeBy(30.seconds)
        verifyBlocking(requests, times(1)) { showRead(wallet, hasEvents = true) }
        verifyBlocking(requests, times(2)) { afterReceive(wallet) }
        verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = true) }
    }

    @Test
    fun `a wallet closed between the parts of a feed follows none, and the next one starts anew`() = feedTest {
        val ends = listOf<suspend (PaykitWalletService) -> Unit>({ it.shutdown() }, { it.signOut() }, { it.wipe() })
        for (end in ends) {
            clearInvocations(requests, automaticPayments)
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report(more = true, events = listOf(newsEvent())))))
            service.runIfCurrent(wallet, isCurrent = true)
            runCurrent()

            end(service)
            verifyBlocking(requests, never()) { showRead(any(), any()) }
            verifyBlocking(requests, never()) { afterReceive(any()) }

            val next = mock<NativeWallet>()
            stubReads(next, ArrayDeque(listOf(report())))
            service.runIfCurrent(next, isCurrent = true)
            runCurrent()
            verifyBlocking(requests) { showRead(next, hasEvents = false) }
            verifyBlocking(automaticPayments, times(1)) { onReceived(isAtEnd = true, mayStart = true) }
            service.shutdown()
        }
    }

    @Test
    fun `a pause between the parts of a feed has the lists read again and follows nothing`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val event = WalletEvent(byteArrayOf(1), emptyList(), takenOver())
        val reads = ArrayDeque<suspend () -> WalletReceiveReport>(
            listOf(
                { report(more = true, events = listOf(newsEvent())) },
                {
                    whenever(wallet.paused()).thenReturn(WalletPause(1uL, 2uL))
                    clearInvocations(requests)
                    report(events = listOf(event))
                },
            ),
        )
        stubReads(wallet) { reads.removeFirstOrNull()?.invoke() ?: awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true)

        advanceTimeBy(1.minutes)

        assertTrue(service.isPaused.value)
        verifyBlocking(wallet, times(2)) { receive() }
        verify(requests, atLeastOnce()).notifyChanged()
        verifyBlocking(requests, never()) { afterReceive(any()) }
        verifyBlocking(wallet, never()) { flush() }
        verifyBlocking(wallet, never()) { finishReconciliation() }
    }

    @Test
    fun `an account lost between the parts of a feed reconciles nothing, and what they brought is shown`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val parts = listOf(report(more = true, events = listOf(newsEvent())), report(stopped = true))
        stubReads(wallet, ArrayDeque(parts))
        whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)
        whenever(requests.onRead(any(), any())).thenAnswer { PaykitFeedReadEnd.of(it.getArgument(1)) }
        service.runIfCurrent(wallet, isCurrent = true)

        advanceTimeBy(10.seconds)

        verifyBlocking(requests, times(1)) { showRead(wallet, hasEvents = true) }
        verifyBlocking(requests, times(1)) { afterReceive(wallet) }
        verifyBlocking(automaticPayments) { onReceived(isAtEnd = false, mayStart = false) }
        verifyBlocking(wallet, never()) { finishReconciliation() }
        assertFalse(service.isReconciled(wallet))
    }

    @Test
    fun `an account that started again counts as not reconciled from the first part of a feed that says so`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
            stubReads(wallet) { reports.receive() }
            service.runIfCurrent(wallet, isCurrent = true)
            reports.send(report())
            runCurrent()
            assertTrue(service.isReconciled(wallet))

            reports.send(report(generation = 2uL, more = true))
            runCurrent()
            assertFalse(service.isReconciled(wallet))
            reports.send(report(generation = 2uL))
            runCurrent()

            assertTrue(service.isReconciled(wallet))
            verifyBlocking(wallet, times(2)) { finishReconciliation() }
        }

    @Test
    fun `an allowance looked at between the parts of a feed starts only after the next one`() = test {
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report(), report(more = true), report(), report())))
        val parts = PaykitWalletService.FeedParts(testScheduler.timeSource)
        val reads = mutableListOf<PaykitWalletService.FeedRead>()
        suspend fun read() = sut.readFeedOnce(wallet, PaykitSendPasses(), parts) { reads += it }
        repeat(2) { read() }

        sut.followRead(wallet, reads.removeFirst())
        repeat(2) {
            read()
            sut.followRead(wallet, reads.removeFirst())
        }

        inOrder(automaticPayments) {
            verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = true) }
            verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = false) }
            verifyBlocking(automaticPayments) { onReceived(isAtEnd = true, mayStart = true) }
        }
    }

    @Test
    fun `a node that starts between the parts of a feed leaves the public endpoints to the last one`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        val wallet = mock<NativeWallet>()
        val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
        stubReads(wallet) { reports.receive() }
        service.runIfCurrent(wallet, isCurrent = true)
        reports.send(report())
        reports.send(report(more = true))
        runCurrent()
        verifyBlocking(publicEndpoints, times(1)) { syncIfOwed(wallet) }

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        runCurrent()
        verifyBlocking(publicEndpoints, times(1)) { syncIfOwed(wallet) }

        reports.send(report())
        runCurrent()
        verifyBlocking(publicEndpoints, times(2)) { syncIfOwed(wallet) }
    }

    @Test
    fun `a node that starts while the last part of a feed is shown leaves the public endpoints to that part`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
            val wallet = mock<NativeWallet>()
            val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
            stubReads(wallet) { reports.receive() }
            service.runIfCurrent(wallet, isCurrent = true)
            reports.send(report())
            reports.send(report(more = true))
            runCurrent()
            val shown = CompletableDeferred<Unit>()
            whenever(requests.showRead(any(), any())).doSuspendableAnswer { shown.await() }
            reports.send(report())
            runCurrent()
            verifyBlocking(requests, times(2)) { showRead(any(), any()) }

            nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
            runCurrent()
            verifyBlocking(publicEndpoints, times(1)) { syncIfOwed(wallet) }

            shown.complete(Unit)
            runCurrent()
            verifyBlocking(publicEndpoints, times(2)) { syncIfOwed(wallet) }

            nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
            runCurrent()
            nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
            runCurrent()
            verifyBlocking(publicEndpoints, times(3)) { syncIfOwed(wallet) }
        }

    private fun newsEvent() = WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Other)

    /** The feed gives one of [reports] each time after [pause], then waits. */
    private suspend fun stubSlowReads(wallet: NativeWallet, pause: Duration, reports: List<WalletReceiveReport>) {
        val left = ArrayDeque(reports)
        stubReads(wallet) {
            delay(pause)
            left.removeFirstOrNull() ?: awaitCancellation()
        }
    }

    private suspend fun readWallet(hasMore: List<Boolean> = listOf(false)): NativeWallet {
        val wallet = mock<NativeWallet>()
        val reports = hasMore.map { isMore ->
            mock<WalletReceiveReport> {
                on { events } doReturn emptyList()
                on { more } doReturn isMore
            }
        }
        whenever(wallet.receive()).thenReturn(reports.first(), *reports.drop(1).toTypedArray())
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())
        whenever(wallet.feedWait(any())).thenReturn(FeedWake.QUIET)
        return wallet
    }

    @Test
    fun `the notices that stand after each feed read are looked at for a backup`() = test {
        val wallet = readWallet()
        val notice = mock<WalletNotice> { on { kind } doReturn WalletNoticeKind.SETTLEMENT_CREDITED_ELSEWHERE }
        whenever(wallet.notices()).thenReturn(emptyList(), listOf(notice))

        repeat(2) { readOnce(wallet) }

        inOrder(storeBackups) {
            verify(storeBackups).onNotices(emptyList())
            verify(storeBackups).onNotices(listOf(notice))
        }
    }

    @Test
    fun `the Locks readers are checked only after a feed read to its end`() = test {
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        val sold = listOf(mock<PayeeRequest>())
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())
        whenever(wallet.feedWait(any())).thenReturn(FeedWake.QUIET)
        whenever(requests.serviceRecords()).thenReturn(sold)
        whenever(requests.onRead(any(), any()))
            .thenReturn(PaykitFeedReadEnd.MORE, PaykitFeedReadEnd.INCOMPLETE, PaykitFeedReadEnd.COMPLETE)

        readOnce(wallet)
        readOnce(wallet)
        verify(locksReaders, never()).check(any(), any())

        readOnce(wallet)
        verify(locksReaders).check(sold, wallet)
    }

    @Test
    fun `closing the wallet ends the check of the Locks readers first`() = test {
        val startedFor = CompletableDeferred<NativeWallet>()
        val isEnded = CompletableDeferred<Unit>()
        whenever(locksReaders.run(any())).doSuspendableAnswer {
            startedFor.complete(it.getArgument(0))
            try {
                awaitCancellation()
            } finally {
                isEnded.complete(Unit)
            }
        }
        val wallet = runningWallet(receive = { awaitCancellation() })
        assertEquals(wallet, startedFor.await())

        sut.shutdown()

        assertTrue(isEnded.isCompleted)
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

            readOnce(wallet)
            readOnce(wallet)

            verify(requests, never()).onSynced()
            verify(contactLists, never()).afterReceive()
        }

    @Test
    fun `a feed read tells the request lists to reload only when it brought events`() = test {
        val wallet = mock<NativeWallet>()
        val event = mock<WalletEvent> { on { data } doReturn mock<WalletEventData.Inbox>() }
        val reports = listOf(emptyList(), listOf(event)).map { events ->
            mock<WalletReceiveReport> { on { this.events } doReturn events }
        }
        whenever(wallet.receive()).thenReturn(reports[0], reports[1])
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.notices()).thenReturn(emptyList())

        readOnce(wallet)
        readOnce(wallet)

        verifyBlocking(requests) { showRead(wallet, hasEvents = false) }
        verifyBlocking(requests) { showRead(wallet, hasEvents = true) }
    }

    @Test
    fun `a sign-out cancelled during the withdrawal still closes the wallet and keeps the enrollment`() = test {
        val service = createSut(testDispatcher)
        val withdrawn = CompletableDeferred<Unit>()
        whenever { publicEndpoints.withdraw(any()) }.doSuspendableAnswer { withdrawn.await() }
        val wallet = runningWallet(service)

        val signOut = launch { service.signOut() }
        signOut.cancelAndJoin()
        verifyBlocking(wallet, never()) { shutdown() }
        withdrawn.complete(Unit)

        verifyBlocking(wallet) { shutdown() }
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_ENROLLMENT.name)
        assertNull(service.nativeWallet)
    }

    @Test
    fun `a shutdown tells the allowance screens to reload, as the open did`() = test {
        runningWallet()
        verify(allowances).reload()

        sut.shutdown()

        // The wallet may open again, so what they show stays until then.
        verify(allowances).reload(keepsEntries = true)
    }

    @Test
    fun `a shutdown waits for the limits of a proposal once the wallet names no identity any more`() = test {
        val wallet = runningWallet()

        sut.shutdown()

        inOrder(wallet, allowances) {
            verify(wallet).shutdown()
            verify(allowances).awaitLimits()
        }
    }

    @Test
    fun `a shutdown leaves the public endpoints and their invoice up`() = test {
        val wallet = runningWallet()

        sut.shutdown()

        verifyBlocking(wallet) { shutdown() }
        verify(publicEndpoints, never()).withdraw(any())
        verify(publicEndpoints, never()).forgetOffer()
    }

    @Test
    fun `closing withdraws the payment lists and the public endpoints once, before the wallet shuts down`() = test {
        val wallet = runningWallet()

        sut.close()

        for (withdrawal in listOf<suspend (InOrder) -> Unit>(
            { it.verify(publicEndpoints).withdraw(wallet) },
            { it.verify(contactLists).withdrawAll(wallet) },
        )) {
            val order = inOrder(publicEndpoints, contactLists, wallet)
            withdrawal(order)
            order.verify(wallet).shutdown()
        }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a sign-out with no wallet open still drops the stored public invoice`() = test {
        sut.signOut()

        verify(publicEndpoints).forgetOffer()
        verify(publicEndpoints, never()).withdraw(any())
    }

    @Test
    fun `with no wallet open every teardown withdraws through the installed one and closes it`() = test {
        val teardowns = listOf<suspend (PaykitWalletService) -> Unit>(
            { it.withdrawPublicEndpoints() },
            { it.closeForWipe(withdraws = true) },
            { it.close() },
            { it.signOut() },
            { it.wipe() },
        )
        for (teardown in teardowns) {
            val service = createSut(testDispatcher)
            val wallet = installedWallet(service)

            teardown(service)

            val order = inOrder(publicEndpoints, wallet)
            order.verify(publicEndpoints).withdraw(wallet)
            order.verify(wallet).shutdown()
            assertNull(service.nativeWallet)
        }
    }

    @Test
    fun `a teardown reads the feed once more for a withdrawal paykit refuses before the feed's end`() = test {
        val teardowns = listOf<suspend (PaykitWalletService) -> Unit>(
            { it.withdrawPublicEndpoints() },
            { it.signOut() },
        )
        for (teardown in teardowns) {
            val service = createSut(testDispatcher)
            val wallet = installedWallet(service)
            val refusals = ArrayDeque(listOf(WalletException.RetryLater(failure("record_read_owed"))))
            whenever { publicEndpoints.withdraw(wallet) }.thenAnswer { refusals.removeFirstOrNull()?.let { throw it } }

            teardown(service)

            val order = inOrder(publicEndpoints, wallet)
            order.verify(publicEndpoints).withdraw(wallet)
            order.verify(wallet).receive()
            order.verify(publicEndpoints).withdraw(wallet)
            order.verify(wallet).shutdown()
        }
    }

    @Test
    fun `no wallet pays by itself any more once its identity ends here, unless that fails`() = test {
        val service = createSut(testDispatcher)
        val wallet = runningWallet(service)
        service.isInUse = true
        assertSame(wallet, service.allowanceWallet)

        service.tearingDown {
            assertSame(wallet, service.payingWallet)
            assertNull(service.allowanceWallet)
        }
        assertSame(wallet, service.allowanceWallet)

        var isAsked = false
        whenever { publicEndpoints.withdraw(wallet) }.thenAnswer {
            assertNull(service.allowanceWallet)
            isAsked = true
        }
        service.signOut()
        assertTrue(isAsked)
    }

    @Test
    fun `no wallet pays by itself from when a sign-out begins, until the next one opens`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))
        val service = createSut(testDispatcher)
        val wallet = runningWallet(service)
        service.isInUse = true

        // It stays open and in use for the store's last backup.
        service.endLists()

        assertSame(wallet, service.payingWallet)
        assertNull(service.allowanceWallet)
        service.signOut()
        service.start(DISPATCH_ORIGIN)
        val next = runningWallet(service)
        assertSame(next, service.allowanceWallet)
    }

    @Test
    fun `no wallet pays by itself during a sign-out, also when a start from before it goes on only then`() = feedTest {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))
        val service = createSut(StandardTestDispatcher(testScheduler))
        service.isInUse = true
        val goesOn = CompletableDeferred<Unit>()
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(
            flow {
                goesOn.await()
                emit(true)
            },
        )
        val start = launch { service.start(DISPATCH_ORIGIN) }
        runCurrent()
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(isPaykitSwitchOn)
        // Another one opened it meanwhile.
        val wallet = openWallet()
        service.runIfCurrent(wallet, isCurrent = true)
        assertSame(wallet, service.allowanceWallet)

        service.endLists()
        goesOn.complete(Unit)
        start.join()

        assertSame(wallet, service.payingWallet)
        assertNull(service.allowanceWallet)
        assertNull(service.listedWallet)
    }

    @Test
    fun `no wallet opens during a sign-out, and the next one pays by itself, also when that failed`() = feedTest {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        val service = createSut(StandardTestDispatcher(testScheduler))
        service.isInUse = true
        // As once it opened.
        val wallet = openWallet()
        var opens = 0
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).doSuspendableAnswer {
            opens++
            service.runIfCurrent(wallet, isCurrent = true)
            throw AppError("open")
        }
        val goesOn = CompletableDeferred<Unit>()
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(
            flow {
                goesOn.await()
                emit(true)
            },
        )
        val start = launch { service.start(DISPATCH_ORIGIN) }
        runCurrent()
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(isPaykitSwitchOn)

        whenever(pubkyRepo.isSigningOut).thenReturn(true)
        service.endLists()
        goesOn.complete(Unit)
        start.join()
        service.start(DISPATCH_ORIGIN)
        assertEquals(0, opens)
        assertNull(service.nativeWallet)
        assertFalse(service.isWalletExpected(paymentsAvailable = true, dispatchOrigin = DISPATCH_ORIGIN))

        whenever(pubkyRepo.isSigningOut).thenReturn(false)
        service.start(DISPATCH_ORIGIN)
        assertSame(wallet, service.allowanceWallet)
    }

    @Test
    fun `a wallet pays nothing by itself once another pubky's key is found, also before it closes`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        service.isInUse = true
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(BOB, 1))
        whenever(pubkyRepo.ensureDispatchSession(eq("cc"), any())).thenReturn(Result.success(Unit))
        whenever(pubkyService.publicKeyFromSecret("cc")).thenAnswer { throw AppError("open") }
        val wallet = openWallet()
        service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
        assertSame(wallet, service.allowanceWallet)
        whenever(publicEndpoints.withdraw(wallet)).doSuspendableAnswer { delay(10.seconds) }
        var isHeld = false
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenAnswer {
            // It holds the wallet for as long as it takes.
            if (!isHeld) {
                isHeld = true
                launch(start = CoroutineStart.UNDISPATCHED) { service.withdrawPublicEndpoints() }
            }
            "cc"
        }

        val start = launch { service.start(DISPATCH_ORIGIN) }
        runCurrent()

        assertTrue(isHeld)
        assertSame(wallet, service.nativeWallet)
        assertNull(service.allowanceWallet)
        start.join()
        verifyBlocking(wallet) { shutdown() }
    }

    @Test
    fun `every withdrawal of the endpoints counts as a look that missed something, as Paykit can read before it`() =
        test {
            var isCounted = false
            whenever { requests.editingRecord<Any?>(any(), any()) }.doSuspendableAnswer {
                isCounted = true
                it.getArgument<suspend () -> Any?>(1)().also { isCounted = false }
            }
            val opens = listOf<suspend (PaykitWalletService) -> NativeWallet>(
                { installedWallet(it) },
                { runningWallet(it) },
            )
            for (open in opens) {
                for ((name, teardown) in teardowns()) {
                    val service = createSut(testDispatcher)
                    val wallet = open(service)
                    val counted = mutableListOf<Boolean>()
                    whenever { publicEndpoints.withdraw(wallet) }.thenAnswer { counted += isCounted }

                    teardown(service)

                    assertEquals(listOf(true), counted, name)
                }
            }
        }

    @Test
    fun `removals that couldn't be noted go with their store and stay with its identity`() = test {
        val service = createSut(testDispatcher)
        runningWallet(service)
        service.signOut()
        verify(automaticPayments, never()).forgetRemovals()

        service.wipe()
        verify(automaticPayments).forgetRemovals()

        clearInvocations(automaticPayments)
        whenever(store.exists).thenReturn(true)
        whenever(store.hasFiles).thenReturn(true)
        service.resumableEnrollment(MemoryStateStore(ownEnrollment(BOB)), ALICE)
        verify(automaticPayments, atLeastOnce()).forgetRemovals()
    }

    @Test
    fun `a wallet reads the feed as any other when it is open for a push message or a withdrawal alone`() = test {
        stubWakeEnrollment()
        val service = createSut(testDispatcher)
        val asides = mutableListOf<Boolean>()
        val awakened = mock<NativeWallet>()
        val report = report()
        whenever(awakened.receive()).doSuspendableAnswer {
            asides += service.isOpenHere(awakened)
            report
        }
        whenever(awakened.requests()).thenReturn(requestList())
        service.openForWake { awakened }
        val withdrawing = installedWallet(service)
        val refusals = ArrayDeque(listOf(WalletException.RetryLater(failure("record_read_owed"))))
        whenever { publicEndpoints.withdraw(withdrawing) }.thenAnswer { refusals.removeFirstOrNull()?.let { throw it } }
        whenever(withdrawing.receive()).doSuspendableAnswer {
            asides += service.isOpenHere(withdrawing)
            report
        }
        service.signOut()

        assertEquals(listOf(true, true), asides)
        verifyBlocking(requests) { receiveForWake(eq(awakened), any()) }
        verifyBlocking(requests) { receiveAside(withdrawing) }
        for (wallet in listOf(awakened, withdrawing)) assertFalse(service.isOpenHere(wallet))
    }

    @Test
    fun `a teardown of the open wallet handles what the read for a refused withdrawal brings`() = test {
        val service = createSut(testDispatcher)
        val wallet = runningWallet(service)
        whenever { publicEndpoints.withdraw(wallet) }
            .thenAnswer { throw WalletException.RetryLater(failure("record_read_owed")) }

        service.close()

        val order = inOrder(publicEndpoints, requests, wallet)
        order.verify(publicEndpoints).withdraw(wallet)
        order.verifyBlocking(requests) { readFeed(wallet) }
        order.verify(publicEndpoints).withdraw(wallet)
        order.verify(wallet).shutdown()
    }

    @Test
    fun `a sign-out waits no longer for a read that never ends, nor reads for another refusal`() = test {
        for (code in listOf("record_read_owed", "transport_no_connection")) {
            val service = createSut(testDispatcher)
            val wallet = installedWallet(service)
            whenever { publicEndpoints.withdraw(wallet) }
                .thenAnswer { throw WalletException.RetryLater(failure(code)) }
            whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }
            val startedAt = testScheduler.currentTime

            service.signOut()

            val waited = if (code == "record_read_owed") 3.seconds else Duration.ZERO
            assertEquals(waited.inWholeMilliseconds, testScheduler.currentTime - startedAt)
            verify(publicEndpoints).withdraw(wallet)
            verify(wallet).shutdown()
        }
    }

    @Test
    fun `a ring identity's installed wallet withdraws with the session ring granted it`() = test {
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn("to.pubky.ring:$RING_PUBKY")
        val service = createSut(testDispatcher)
        val wallet = installedWallet(service, ringSession = "ring", ownSession = null)

        service.signOut()

        verify(publicEndpoints).withdraw(wallet)
        verify(contactLists).withdrawAll(wallet)
    }

    // A sign-out keeps the store and its enrollment. The next identity's teardown can come before its own wallet opens
    // and replaces them.
    @Test
    fun `a teardown leaves the lists and endpoints of an identity that signed out before alone`() = test {
        whenever(contactLists.hasListsToWithdraw(any())).thenReturn(true)
        val signIns = listOf(
            "nobody" to {},
            "bitkit's own" to { whenever(pubkyService.sessionSecret(BOB)).thenReturn("own") },
            "one of ring's" to {
                whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name))
                    .thenReturn("to.pubky.ring:${BOB.removePrefix("pubky")}")
            },
        )
        val teardowns = listOf<suspend (PaykitWalletService) -> Unit>(
            { it.withdrawPublicEndpoints() },
            { it.signOut() },
            { it.wipe() },
        )
        for ((name, signIn) in signIns) {
            signIn()
            for (ringSession in listOf(null, "ring")) {
                for (teardown in teardowns) {
                    val service = createSut(testDispatcher)
                    val wallet = installedWallet(service, ringSession = ringSession, ownSession = null)

                    teardown(service)

                    verify(wallet, never().description(name)).shutdown()
                }
            }
        }
        verify(contactLists, never()).withdrawAll(any())
        verify(publicEndpoints, never()).withdraw(any())
        verify(publicEndpoints, times(signIns.size * 2 * teardowns.size)).forgetOffer()
    }

    @Test
    fun `a teardown opens no wallet without a session to withdraw with, nor once the endpoints are down`() = test {
        val service = createSut(testDispatcher)
        val signedOut = installedWallet(service, ownSession = null)

        service.signOut()
        whenever(pubkyService.sessionSecret(ALICE)).thenReturn("own")
        whenever(publicEndpoints.isTakenDown).thenReturn(true)
        service.signOut()

        verify(publicEndpoints, never()).withdraw(any())
        verify(publicEndpoints, times(2)).forgetOffer()
        verify(signedOut, never()).shutdown()
    }

    @Test
    fun `an installed wallet that cannot open still drops the stored invoice`() = test {
        val service = createSut(testDispatcher)
        installedWallet(service)
        service.loadInstalled = { throw StorageException.InUse() }

        service.signOut()

        verify(publicEndpoints).forgetOffer()
        assertNull(service.nativeWallet)
    }

    @Test
    fun `a homeserver that never answers holds no teardown longer with no wallet open`() = test {
        val service = createSut(testDispatcher)
        val wallet = installedWallet(service)
        whenever(publicEndpoints.withdraw(wallet)).doSuspendableAnswer { awaitCancellation() }
        whenever(contactLists.withdrawAll(wallet)).doSuspendableAnswer { awaitCancellation() }
        val limits = listOf<Pair<suspend () -> Unit, Duration>>(
            suspend { service.withdrawPublicEndpoints() } to 15.seconds,
            suspend { service.signOut() } to 3.seconds,
        )
        for ((teardown, limit) in limits) {
            val startedAt = testScheduler.currentTime

            teardown()

            assertEquals(limit.inWholeMilliseconds, testScheduler.currentTime - startedAt)
        }
        verify(wallet, times(2)).shutdown()
    }

    @Test
    fun `no other wallet opens on the store while a closed one withdraws`() = test {
        val service = createSut(testDispatcher)
        val wallet = installedWallet(service)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        val withdrawn = CompletableDeferred<Unit>()
        whenever(publicEndpoints.withdraw(wallet)).doSuspendableAnswer { withdrawn.await() }
        val withdrawal = launch { service.withdrawPublicEndpoints() }
        var loads = 0

        assertNull(
            service.openForWake {
                loads++
                mock<NativeWallet>()
            },
        )
        withdrawn.complete(Unit)
        withdrawal.join()

        assertEquals(0, loads)
        verify(wallet).shutdown()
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
    fun `the contacts' fetch hides whom another app blocked, and has nothing read again without that`() = feedTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wallet = mock<NativeWallet>().also { it.stubFromLists() }
        val requests = requestsOf(wallet, PaykitPaymentPlans(), dispatcher)
        val service = createSut(dispatcher, requests = requests)
        stubLists(wallet, request(BOB_BYTES, OneTimeRequestStatus.OPEN))
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }
        service.runWallet(wallet)
        runCurrent()
        var told = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { requests.changes.collect { told++ } }
        suspend fun shown() = withoutPaidWith { requests.incomingRead().requests.size }
        suspend fun fetch(vararg blocked: ByteArray) {
            // Paykit marks an open request of someone blocked in its list of requests, so that is read again, too.
            val status = if (blocked.isEmpty()) OneTimeRequestStatus.OPEN else OneTimeRequestStatus.BLOCKED
            stubLists(wallet, request(BOB_BYTES, status))
            whenever(wallet.blockedCounterparties()).thenReturn(blocked.toList())
            whenever(wallet.allowList()).thenReturn(allowList(deny = blocked.toList()))
            service.contacts()
        }
        assertEquals(1, shown())

        fetch()
        requests.reloadNow()
        assertEquals(1, shown())
        assertEquals(1, told)
        verify(wallet, times(1)).requestLists()
        verify(wallet, times(1)).blockedCounterparties()

        fetch(BOB_BYTES)
        assertEquals(2, told)
        assertEquals(0, shown(), "Blocked on another device since the lists were read")

        fetch(BOB_BYTES)
        assertEquals(2, told)

        fetch()
        assertEquals(3, told)
        assertEquals(1, shown(), "Unblocked there")
    }

    @Test
    fun `the contacts' fetch hides whom another app blocked also before the block list is read`() = feedTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wallet = mock<NativeWallet>().also { it.stubFromLists() }
        val requests = requestsOf(wallet, PaykitPaymentPlans(), dispatcher)
        val service = createSut(dispatcher, requests = requests)
        stubLists(wallet, request(BOB_BYTES, OneTimeRequestStatus.OPEN))
        // As the wallet takes one call at a time, its turn only comes after the fetch.
        val turn = CompletableDeferred<Unit>()
        var blocked = emptyList<ByteArray>()
        whenever(wallet.blockedCounterparties()).doSuspendableAnswer {
            turn.await()
            blocked
        }
        service.runWallet(wallet)
        runCurrent()
        var told = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { requests.changes.collect { told++ } }

        whenever(wallet.allowList()).thenReturn(allowList(deny = listOf(BOB_BYTES)))
        service.contacts()
        assertEquals(0, told, "Nothing was read before the fetch")
        verify(wallet, never()).requestLists()

        assertEquals(emptyList(), withoutPaidWith { requests.recurringRequests() })
        whenever(wallet.allowList()).thenReturn(allowList())
        service.contacts()
        assertEquals(0, told, "Nobody is blocked")
        verify(wallet, times(1)).requestLists()

        blocked = listOf(BOB_BYTES)
        val marked = requestList(request(BOB_BYTES, OneTimeRequestStatus.BLOCKED))
        whenever(wallet.requests()).thenReturn(marked)
        whenever(wallet.allowList()).thenReturn(allowList(deny = blocked))
        service.contacts()
        turn.complete(Unit)
        assertEquals(0, withoutPaidWith { requests.incomingRead().requests.size })
        assertEquals(1, told)
        verify(wallet, times(2)).requestLists()
    }

    @Test
    fun `requests read while the contacts' fetch names someone blocked are read again`() = feedTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val wallet = mock<NativeWallet>()
        val requests = requestsOf(wallet, PaykitPaymentPlans(), dispatcher)
        val service = createSut(dispatcher, requests = requests)
        stubLists(wallet, request(BOB_BYTES, OneTimeRequestStatus.OPEN))
        val turn = CompletableDeferred<Unit>()
        whenever(wallet.blockedCounterparties()).doSuspendableAnswer {
            turn.await()
            listOf(BOB_BYTES)
        }
        val answer = CompletableDeferred<Unit>()
        whenever(wallet.requestLists()).doSuspendableAnswer {
            // What the wallet has as it is asked
            val lists = RequestLists(wallet.requests(), wallet.recurringRequests())
            answer.await()
            lists
        }
        service.runWallet(wallet)
        runCurrent()
        var told = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { requests.changes.collect { told++ } }
        // Asks who is blocked only once it has some
        val read = async { withoutPaidWith { requests.recurringRequests() } }
        runCurrent()
        verify(wallet).requestLists()

        val marked = requestList(request(BOB_BYTES, OneTimeRequestStatus.BLOCKED))
        whenever(wallet.requests()).thenReturn(marked)
        whenever(wallet.allowList()).thenReturn(allowList(deny = listOf(BOB_BYTES)))
        service.contacts()
        assertEquals(1, told)
        answer.complete(Unit)
        turn.complete(Unit)

        assertEquals(emptyList(), read.await())
        assertEquals(0, withoutPaidWith { requests.incomingRead().requests.size })
        verify(wallet, times(2)).requestLists()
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
    fun `whom the user blocked is told at once, after an enrollment only with a whole read and the server's list`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            assertNull(service.blockedPeers())
            val wallet = mock<NativeWallet>()
            val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
            stubReads(wallet) { reports.receive() }
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            whenever(wallet.blockedCounterparties()).thenReturn(listOf(BOB_BYTES.copyOf()))
            service.runWallet(wallet)
            assertEquals(setOf(BOB), service.blockedPeers(), "An app read before knows it at once, also offline")

            keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
            suspend fun read(report: WalletReceiveReport) {
                reports.send(report)
                advanceTimeBy(5.seconds)
            }
            for (part in listOf(report(more = true), report(recordsUnlisted = "retry"))) {
                read(part)
                assertNull(service.blockedPeers())
            }
            verifyBlocking(wallet, never()) { allowList() }

            // The wallet's own list is empty then, whomever the user blocked. Keys can take weeks to come.
            var isOffline = true
            whenever(wallet.allowList()).thenAnswer {
                if (isOffline) throw WalletException.RetryLater(failure("transport"))
                allowList()
            }
            read(report(scopeKeysAwaited = true))
            assertNull(service.blockedPeers())
            assertEquals(true, savedEnrollment()?.isEnrolledUnread)

            isOffline = false
            val told = mutableListOf<Boolean?>()
            doAnswer { told += savedEnrollment()?.isEnrolledUnread }.whenever(requests).notifyChanged()
            read(report(scopeKeysAwaited = true))
            assertEquals(setOf(BOB), service.blockedPeers())
            assertEquals(false, savedEnrollment()?.isEnrolledUnread)
            assertTrue(false in told, "The lists reload once it is noted")

            read(report())
            verifyBlocking(wallet, times(2)) { allowList() }
        }

    @Test
    fun `a new app's first whole read is unreached until it was made, and the user can have it tried at once`() =
        feedTest {
            keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            val offline = WalletException.RetryLater(failure("transport"))
            var isListOffline = true
            var read: suspend () -> WalletReceiveReport = { throw offline }
            var reads = 0
            stubReads(wallet) {
                reads++
                read()
            }
            whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
            whenever(wallet.allowList()).thenAnswer { if (isListOffline) throw offline else allowList() }
            fun readAgain() {
                val before = reads
                val again = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.readAgain() }
                advanceTimeBy(5.seconds)
                assertEquals(before + 1, reads)
                assertTrue(again.isCompleted)
            }

            service.runWallet(wallet)
            assertFalse(service.isFirstReadUnreached.value, "Not tried yet")
            advanceTimeBy(5.seconds)
            assertTrue(service.isFirstReadUnreached.value)
            assertNull(service.blockedPeers())
            readAgain()
            assertTrue(service.isFirstReadUnreached.value)

            read = { report() }
            readAgain()
            assertTrue(service.isFirstReadUnreached.value, "The list of whom the user blocked is still missing")

            isListOffline = false
            readAgain()
            assertFalse(service.isFirstReadUnreached.value)
            assertEquals(emptySet(), service.blockedPeers())

            read = { throw offline }
            readAgain()
            assertFalse(service.isFirstReadUnreached.value, "The wallet knows what it holds")

            read = { awaitCancellation() }
            val again = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.readAgain() }
            runCurrent()
            assertFalse(again.isCompleted)
            service.shutdown()
            runCurrent()
            assertTrue(again.isCompleted, "Nothing is read any more")
        }

    @Test
    fun `a new app's first whole read is unreached, too, while only the session can't be restored`() = feedTest {
        val installed = PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2))
        for (state in listOf(installed.read(), installed)) {
            keepEnrollment(state)
            publicKey.value = null
            awaitsSession.value = true
            isRestoringSession.value = true
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { report() }
            whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
            whenever(wallet.allowList()).thenReturn(allowList())

            service.runWallet(wallet)
            advanceTimeBy(20.seconds)
            assertFalse(service.isFirstReadUnreached.value, "Restoring the session for the first time")

            isRestoringSession.value = false
            advanceTimeBy(20.seconds)
            assertEquals(state.isEnrolledUnread, service.isFirstReadUnreached.value)
            verifyBlocking(wallet, never()) { allowList() }

            awaitsSession.value = false
            publicKey.value = ALICE
            advanceTimeBy(20.seconds)
            assertFalse(service.isFirstReadUnreached.value)
            assertEquals(emptySet(), service.blockedPeers())
            service.shutdown()
        }
    }

    @Test
    fun `trying again ends with the read of the payments while the sign-in still hangs`() = feedTest {
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
        publicKey.value = null
        awaitsSession.value = true
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val reports = ArrayDeque(listOf(report(), report()))
        stubReads(wallet, reports)
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runWallet(wallet)
        advanceTimeBy(5.seconds)
        assertTrue(service.isFirstReadUnreached.value)

        isRestoringSession.value = true
        val again = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.readAgain() }
        advanceTimeBy(5.seconds)

        assertEquals(0, reports.size)
        assertTrue(again.isCompleted)
        assertTrue(service.isFirstReadUnreached.value, "Whom the user blocked is asked once there is a sign-in")
        service.shutdown()
    }

    @Test
    fun `every failure can carry the wait a server asked for`() {
        val failure = mock<WalletFailure> { on { retryAfterMs() } doReturn 5_000uL }
        val errors = listOf(
            WalletException.OutcomeUnknown(failure),
            WalletException.NeedsUser(failure),
            WalletException.RetryLater(failure),
            WalletException.NotSent(failure),
            WalletException.Permanent(failure),
            WalletException.Recovery(failure),
        )
        for (error in errors) assertEquals(5.seconds, error.retryAfter(), "$error")
        assertNull(WalletException.Closed().retryAfter())
    }

    @Test
    fun `a wait a server asked for counts also when the wallet closes as its answer is there`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val closing = mock<NativeWallet>()
        stubReads(closing) { throw refusalFor(60.seconds) }
        whenever(closing.accountLoss()).doSuspendableAnswer { awaitCancellation() }
        service.runWallet(closing)
        advanceTimeBy(5.seconds)
        service.shutdown()

        val next = mock<NativeWallet>()
        val reads = mutableListOf<Long>()
        stubReads(next) {
            reads += testScheduler.currentTime / 1_000
            awaitCancellation()
        }
        service.runWallet(next)
        advanceTimeBy(65.seconds)

        assertEquals(listOf(60L), reads)
        service.shutdown()
    }

    @Test
    fun `a wait a server asked for doesn't start anew after what follows the read`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val wallet = mock<NativeWallet>()
        val reads = mutableListOf<Long>()
        stubReads(wallet) {
            reads += testScheduler.currentTime / 1_000
            if (reads.size == 1) throw refusalFor(60.seconds) else awaitCancellation()
        }
        whenever(wallet.accountLoss()).doSuspendableAnswer {
            delay(40.seconds)
            null
        }

        service.runWallet(wallet)
        advanceTimeBy(150.seconds)

        assertEquals(listOf(0L, 70L), reads)
        service.shutdown()
    }

    @Test
    fun `the feed is read again only once the wait a server asked for is over, also for try again`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val wallet = mock<NativeWallet>()
        val reads = mutableListOf<Long>()
        var wait: ULong? = 20_000uL
        stubReads(wallet) {
            reads += testScheduler.currentTime / 1_000
            throw WalletException.RetryLater(mock<WalletFailure> { on { retryAfterMs() } doReturn wait })
        }
        fun tryAgain() = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.readAgain() }

        service.runWallet(wallet)
        advanceTimeBy(5.seconds)
        var again = tryAgain()
        wait = 50_000uL
        advanceTimeBy(14.seconds)
        assertEquals(listOf(0L), reads)
        assertFalse(again.isCompleted)
        advanceTimeBy(2.seconds)
        assertEquals(listOf(0L, 20L), reads)
        assertTrue(again.isCompleted)

        // Bitkit's own reads wait as long.
        advanceTimeBy(30.seconds)
        assertEquals(listOf(0L, 20L), reads)
        again = tryAgain()
        advanceTimeBy(18.seconds)
        assertFalse(again.isCompleted)
        assertEquals(listOf(0L, 20L), reads)
        advanceTimeBy(2.seconds)
        assertEquals(listOf(0L, 20L, 70L), reads)
        assertTrue(again.isCompleted)
    }

    @Test
    fun `a read under way as the user tries again can end with a wait, and one read follows after that`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val wallet = mock<NativeWallet>()
        val reads = mutableListOf<Long>()
        var read: suspend () -> WalletReceiveReport = { throw WalletException.RetryLater(mock<WalletFailure>()) }
        stubReads(wallet) {
            reads += testScheduler.currentTime / 1_000
            read()
        }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        service.runWallet(wallet)
        advanceTimeBy(5.seconds)
        read = {
            delay(5.seconds)
            throw refusalFor(60.seconds)
        }
        advanceTimeBy(27.seconds)
        assertEquals(listOf(0L, 30L), reads)

        val again = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.readAgain() }
        runCurrent()
        assertFalse(again.isCompleted)
        read = { report() }
        advanceTimeBy(5.seconds)
        assertTrue(again.isCompleted)
        advanceTimeBy(57.seconds)
        assertEquals(listOf(0L, 30L), reads)

        advanceTimeBy(60.seconds)
        assertEquals(listOf(0L, 30L, 95L), reads, "It serves all who asked before it")
    }

    @Test
    fun `no server is asked again before the wait it asked for, also as whom the user blocked was asked`() = feedTest {
        val seconds = mapOf<String, suspend () -> WalletReceiveReport>(
            "goes through" to { report() },
            "ends with a shorter wait" to {
                delay(20.seconds)
                throw refusalFor(10.seconds)
            },
        )
        for ((name, second) in seconds) {
            keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
            val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
            val wallet = mock<NativeWallet>()
            var mayAskAt = 0L
            val early = mutableListOf<String>()
            fun note(call: String) {
                if (testScheduler.currentTime < mayAskAt) early += call
            }
            var reads = 0
            stubReads(wallet) {
                note("read")
                if (++reads == 2) second() else report()
            }
            whenever(wallet.feedWait(any())).doSuspendableAnswer {
                delay(10.seconds)
                FeedWake.QUIET
            }
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
            var asked = 0
            whenever(wallet.allowList()).doSuspendableAnswer {
                note("allowList")
                if (++asked > 1) return@doSuspendableAnswer allowList()
                delay(15.seconds)
                mayAskAt = testScheduler.currentTime + 60_000
                throw refusalFor(60.seconds)
            }

            service.runWallet(wallet)
            advanceTimeBy(70.seconds)
            assertEquals(1, asked, name)
            assertEquals(2, reads, name)
            assertNull(service.blockedPeers(), name)

            advanceTimeBy(30.seconds)
            assertEquals(emptyList(), early, name)
            assertEquals(emptySet(), service.blockedPeers(), name)
            service.shutdown()
        }
    }

    @Test
    fun `trying again during a read ends with that one and makes no other, while word of news still does`() = feedTest {
        for (isNews in listOf(false, true)) {
            val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
            val wallet = mock<NativeWallet>()
            val reads = mutableListOf<Long>()
            val start = testScheduler.currentTime
            stubReads(wallet) {
                reads += (testScheduler.currentTime - start) / 1_000
                delay(5.seconds)
                throw WalletException.RetryLater(failure("transport"))
            }
            service.runWallet(wallet)
            advanceTimeBy(2.seconds)
            assertEquals(1, reads.size)

            val again = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.readAgain() }
            if (isNews) service.onMessageLeft(readsNow = true)
            advanceTimeBy(2.seconds)
            assertFalse(again.isCompleted)
            advanceTimeBy(3.seconds)
            assertTrue(again.isCompleted)
            advanceTimeBy(20.seconds)
            assertEquals(if (isNews) 2 else 1, reads.size, "$reads")
            service.shutdown()
        }
    }

    @Test
    fun `trying again ends once a new app knows whom the user blocked, or that failed`() = feedTest {
        val offline = WalletException.RetryLater(failure("transport"))
        for (listing in listOf(Result.success(allowList()), Result.failure(offline))) {
            keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { report() }
            whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
            var asked = 0
            whenever(wallet.allowList()).doSuspendableAnswer {
                if (++asked == 1) throw offline
                delay(10.seconds)
                listing.getOrThrow()
            }
            service.runWallet(wallet)
            advanceTimeBy(5.seconds)
            assertTrue(service.isFirstReadUnreached.value)

            val again = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.readAgain() }
            advanceTimeBy(8.seconds)
            assertEquals(2, asked)
            assertFalse(again.isCompleted, "$listing")
            advanceTimeBy(3.seconds)
            assertTrue(again.isCompleted, "$listing")
            assertEquals(listing.isFailure, service.isFirstReadUnreached.value)
            service.shutdown()
        }
    }

    @Test
    fun `trying again ends also when another read follows before whom the user blocked was asked for its own`() =
        feedTest {
            keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            val reports = ArrayDeque(listOf(report(), report(), report(), report(more = true)))
            stubReads(wallet, reports)
            whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
            val offline = WalletException.RetryLater(failure("transport"))
            val listing = CompletableDeferred<AllowList>()
            var asked = 0
            whenever(wallet.allowList()).doSuspendableAnswer { if (++asked == 1) throw offline else listing.await() }
            service.runWallet(wallet)
            advanceTimeBy(5.seconds)
            assertTrue(service.isFirstReadUnreached.value)
            service.onMessageLeft(readsNow = true)
            advanceTimeBy(5.seconds)
            assertEquals(2, asked)

            val again = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.readAgain() }
            advanceTimeBy(5.seconds)
            assertEquals(1, reports.size)
            assertFalse(again.isCompleted, "Whom the user blocked is still asked")
            service.onMessageLeft(readsNow = true)
            advanceTimeBy(5.seconds)
            assertEquals(0, reports.size)
            listing.completeExceptionally(offline)
            advanceTimeBy(5.seconds)

            assertTrue(again.isCompleted)
            assertTrue(service.isFirstReadUnreached.value)
            service.shutdown()
        }

    @Test
    fun `the longer of two waits that servers ask for at the same time counts`() = feedTest {
        var meanwhile = {}
        val timeSource = object : TimeSource {
            override fun markNow(): TimeMark {
                meanwhile()
                return testScheduler.timeSource.markNow()
            }
        }
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = timeSource)
        val wallet = mock<NativeWallet>()
        val reads = mutableListOf<Long>()
        stubReads(wallet) {
            reads += testScheduler.currentTime / 1_000
            awaitCancellation()
        }
        meanwhile = {
            meanwhile = {}
            service.noteReadWait(60.seconds)
        }
        service.noteReadWait(10.seconds)

        service.runWallet(wallet)
        advanceTimeBy(70.seconds)

        assertEquals(listOf(60L), reads)
        service.shutdown()
    }

    @Test
    fun `a wallet another phone goes on with, or that is forgotten, waits for no first read`() = feedTest {
        val ends = mapOf<String, suspend (PaykitWalletService, NativeWallet) -> Unit>(
            "another phone" to { service, wallet -> service.onPaused(wallet) },
            "wipe" to { service, _ -> service.wipe() },
        )
        for ((name, end) in ends) {
            keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { throw WalletException.RetryLater(failure("transport")) }
            service.runWallet(wallet)
            advanceTimeBy(5.seconds)
            assertTrue(service.isFirstReadUnreached.value, name)

            end(service, wallet)
            advanceTimeBy(5.seconds)

            assertFalse(service.isFirstReadUnreached.value, name)
            service.shutdown()
        }
    }

    private fun refusalFor(wait: Duration): WalletException {
        val failure = mock<WalletFailure> { on { retryAfterMs() } doReturn wait.inWholeMilliseconds.toULong() }
        return WalletException.RetryLater(failure)
    }

    @Test
    fun `try again ends at once while nothing reads the feed`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        fun assertEndsAtOnce(state: String) {
            val again = backgroundScope.launch(StandardTestDispatcher(testScheduler)) { service.readAgain() }
            runCurrent()
            assertTrue(again.isCompleted, state)
        }
        assertEndsAtOnce("Not open")

        val wallet = mock<NativeWallet>()
        stubReads(wallet) { throw WalletException.Closed() }
        service.runWallet(wallet)
        advanceTimeBy(5.seconds)
        assertEndsAtOnce("The wallet ended by itself")

        service.shutdown()
        assertEndsAtOnce("Closed")
    }

    @Test
    fun `the open wallet tells whose it is before the sign-in, and not once that ended`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        assertNull(service.openIdentity())
        val wallet = openWallet()
        whenever(wallet.identity()).thenReturn(ALICE_BYTES)
        service.runWallet(wallet)
        assertEquals(ALICE, service.openIdentity())

        service.endLists()
        assertNull(service.openIdentity())
    }

    @Test
    fun `nothing a new app's first read brought waits for the list of whom the user blocked`() = feedTest {
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val reads = ArrayDeque(listOf(report(), report()))
        stubReads(wallet, reads)
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        val list = CompletableDeferred<AllowList>()
        whenever(wallet.allowList()).doSuspendableAnswer { list.await() }

        service.runWallet(wallet)
        advanceTimeBy(30.seconds)

        verifyBlocking(wallet) { allowList() }
        verifyBlocking(wallet, times(3)) { receive() }
        verifyBlocking(wallet) { resumePayments() }
        verifyBlocking(requests, times(2)) { afterReceive(wallet) }
        assertEquals(true, savedEnrollment()?.isEnrolledUnread)

        list.complete(allowList())
        advanceTimeBy(5.seconds)
        assertEquals(false, savedEnrollment()?.isEnrolledUnread)
    }

    @Test
    fun `what a new app read or reconciled as a wipe began is noted nowhere`() = feedTest {
        val list = CompletableDeferred<AllowList>()
        val answer = CompletableDeferred<WalletReconciliation>()
        for (isRead in listOf(false, true)) {
            val installed = PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2))
            val enrollment = if (isRead) installed.read() else installed
            keepEnrollment(enrollment)
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report())))
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            whenever(wallet.allowList()).doSuspendableAnswer { list.await() }
            whenever(wallet.reconcile()).doSuspendableAnswer { answer.await() }
            service.runWallet(wallet)
            advanceTimeBy(5.seconds)

            service.tearingDown {
                if (isRead) answer.complete(reconciliation()) else list.complete(allowList())
                advanceTimeBy(5.seconds)
            }

            assertEquals(Json.encodeToString(enrollment), keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))
            service.shutdown()
        }
    }

    @Test
    fun `an app whose sign-in ring ends while its first whole read is saved stays out`() = feedTest {
        stubRingIdentity()
        whenever(pubkyRepo.disconnectRemovedIdentity(RING_PUBKY)).thenReturn(Result.success(Unit))
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).withRingSession("ring_session").installed(byteArrayOf(1, 2)))
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        var isRead = false
        stubReads(wallet) { report().also { isRead = true } }
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        // What is asked between reading the marker and writing it.
        whenever(wallet.allowList()).doSuspendableAnswer {
            if (isRead && savedEnrollment()?.isRemoved == false) service.onSignInRevoked(RING_PUBKY)
            allowList()
        }

        service.runWallet(wallet)
        advanceTimeBy(5.seconds)

        val state = assertNotNull(savedEnrollment())
        assertTrue(state.isRemoved)
        assertNull(state.ringSession)
        assertTrue(service.isRemovedByRing())
        assertNull(service.nativeWallet)
    }

    @Test
    fun `a new enrollment reconciles once, beside the feed and only after its first whole read`() = feedTest {
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
        val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
        val outcomes = listOf(PaymentOutcome.Paid("first", "message"))
        val answer = CompletableDeferred<WalletReconciliation>()
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { reports.receive() }
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.reconcile()).doSuspendableAnswer { answer.await() }
        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        for (part in listOf(report(more = true), report(recordsUnlisted = "retry"))) {
            reports.send(part)
            advanceTimeBy(5.seconds)
        }
        verifyBlocking(wallet, never()) { reconcile() }

        repeat(2) {
            reports.send(report())
            advanceTimeBy(5.seconds)
        }
        verifyBlocking(wallet) { reconcile() }
        verifyBlocking(wallet, times(5)) { receive() }
        // The part with more to come is followed with the next read.
        verifyBlocking(requests, times(3)) { afterReceive(wallet) }
        verify(storeBackups, never()).onChanged()

        answer.complete(WalletReconciliation(outcomes, doubtful = emptyList(), payerSkipped = false))
        advanceTimeBy(1.seconds)
        verifyBlocking(requests) { handleOutcomes(outcomes, wallet) }
        verify(storeBackups).onChanged()

        val opened = mock<NativeWallet>()
        stubReads(opened) { reports.receive() }
        whenever(opened.resumePayments()).thenReturn(emptyList())
        createSut(StandardTestDispatcher(testScheduler)).runWallet(opened)
        repeat(4) { reports.send(report()) }
        advanceTimeBy(5.seconds)

        verifyBlocking(wallet) { reconcile() }
        verifyBlocking(opened, never()) { reconcile() }
    }

    @Test
    fun `a new app of an account that started again is reconciled once for both`() = feedTest {
        stubStoreFiles()
        // Whichever comes first, also where that one failed.
        for (failures in 0..1) {
            keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(List(3) { report(generation = 2uL + failures.toULong()) }))
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            var asked = 0
            whenever(wallet.reconcile()).thenAnswer {
                if (asked++ < failures) throw WalletException.RetryLater(failure("transport"))
                reconciliation()
            }

            service.runWallet(wallet)
            advanceTimeBy(5.seconds)

            assertEquals(failures + 1, asked)
            assertTrue(service.isReconciledSinceLoss(wallet))
            val kept = checkNotNull(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))
            assertFalse(Json.decodeFromString<PaykitEnrollmentState>(kept).isUnreconciled)
            service.shutdown()
        }
    }

    @Test
    fun `a new enrollment's reconciliation that failed follows the next whole read, also after a restart`() = feedTest {
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
        val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
        var asked = 0
        suspend fun open(): PaykitWalletService {
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { reports.receive() }
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            whenever(wallet.reconcile()).doSuspendableAnswer {
                if (++asked < 3) throw WalletException.RetryLater(mock<WalletFailure>())
                reconciliation()
            }
            return createSut(StandardTestDispatcher(testScheduler)).also { it.runWallet(wallet) }
        }
        suspend fun readWhole() {
            reports.send(report())
            advanceTimeBy(10.minutes)
        }

        val service = open()
        readWhole()
        assertEquals(1, asked)
        readWhole()
        assertEquals(2, asked)
        service.shutdown()

        open()
        assertEquals(2, asked)
        repeat(2) { readWhole() }
        assertEquals(3, asked)
    }

    @Test
    fun `an app read before and a restored one aren't reconciled as a new enrollment is`() = feedTest {
        val readBefore = PaykitEnrollmentState("ref", "key", "auth", "0102", PaykitEnrollmentState.SCOPES, ALICE)
        val restored = PaykitEnrollmentState.fresh(ALICE).restored(byteArrayOf(1, 2), missingSignerId = null)
        for (state in listOf(readBefore, restored)) {
            keepEnrollment(state)
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report(), report())))
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            val service = createSut(StandardTestDispatcher(testScheduler))
            service.runWallet(wallet)
            advanceTimeBy(5.minutes)

            verifyBlocking(wallet, times(3)) { receive() }
            verifyBlocking(wallet, never()) { reconcile() }
            service.shutdown()
        }
    }

    @Test
    fun `a new enrollment reconciles only once signed in, off the pay screen and between payments`() = feedTest {
        keepEnrollment(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(1, 2)))
        publicKey.value = null
        val isPayScreenOpen = MutableStateFlow(true)
        whenever(storeBackups.awaitPayScreenClosed()).doSuspendableAnswer {
            isPayScreenOpen.first { !it }
            Unit
        }
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.reconcile()).thenReturn(reconciliation())
        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)

        val waits = listOf(
            { publicKey.value = ALICE },
            { paymentNews.update { it.begun() } },
            { isPayScreenOpen.value = false },
        )
        for (end in waits) {
            advanceTimeBy(1.minutes)
            verifyBlocking(wallet, never()) { reconcile() }
            end()
        }
        advanceTimeBy(1.minutes)
        verifyBlocking(wallet, never()) { reconcile() }

        paymentNews.update { it.ended(isDecided = true) }
        advanceTimeBy(1.minutes)
        verifyBlocking(wallet) { reconcile() }
    }

    @Test
    fun `the records of old payments are updated until nothing is left, only while nobody waits for the wallet`() =
        feedTest {
            val isPayScreenOpen = MutableStateFlow(false)
            whenever(storeBackups.awaitPayScreenClosed()).doSuspendableAnswer {
                isPayScreenOpen.first { !it }
                Unit
            }
            val wallet = mock<NativeWallet>()
            val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
            // The look after the wallet opened finds nothing.
            var asked = -1
            stubReads(wallet) { reports.receive() }
            whenever(wallet.updateHistory()).doSuspendableAnswer {
                asked++
                if (asked == 2) isPayScreenOpen.value = true
                if (asked == 4) throw refusal("alarm")
                asked in 1..2
            }
            val service = createSut(StandardTestDispatcher(testScheduler))
            service.runWallet(wallet)
            suspend fun read(report: WalletReceiveReport) {
                reports.send(report)
                advanceTimeBy(1.minutes)
            }

            read(report(more = true))
            assertEquals(0, asked)
            read(report())
            assertEquals(2, asked)

            verify(storeBackups, never()).onHistoryMoved()

            isPayScreenOpen.value = false
            advanceTimeBy(1.minutes)
            assertEquals(3, asked)
            verify(storeBackups).onHistoryMoved()

            repeat(2) { read(report()) }
            assertEquals(5, asked, "One that failed follows the next read")
            verifyBlocking(requests, never()) { showLoaded(any(), any()) }
            verify(storeBackups).onHistoryMoved()
        }

    @Test
    fun `the records of old payments are looked at once after the wallet opened, also without a read`() = feedTest {
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        whenever(requests.missingPayments(wallet)).thenReturn(1)
        whenever(wallet.updateHistory()).thenReturn(false)

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(24.hours)

        verifyBlocking(wallet) { updateHistory() }
        verify(requests).onHistoryUpdated(wallet, isStalled = true)
    }

    @Test
    fun `the records of old payments are looked at again once the session of an open wallet was extended`() = feedTest {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        var answer = Result.failure<Unit>(AppError(PubkyException.Transport("offline")))
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer { answer }
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { awaitCancellation() }
        val service = createSut(StandardTestDispatcher(testScheduler))
        service.runIfCurrent(wallet, isCurrent = true, openedWith = SECRET_KEY)
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(ALICE, 1))

        service.start(DISPATCH_ORIGIN)
        advanceTimeBy(1.hours)
        verifyBlocking(wallet) { updateHistory() }

        answer = Result.success(Unit)
        repeat(2) { service.start(DISPATCH_ORIGIN) }
        advanceTimeBy(1.hours)
        verifyBlocking(wallet, times(2)) { updateHistory() }
    }

    @Test
    fun `a look at old payments that gets no answer is over until the next read`() = feedTest {
        val wallet = mock<NativeWallet>()
        val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
        stubReads(wallet) { reports.receive() }
        // Paykit ends a look that the homeserver doesn't answer, and says so in the next call.
        var calls = 0
        whenever(wallet.updateHistory()).thenAnswer { ++calls % 2 == 1 }
        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(24.hours)
        assertEquals(2, calls, "The look after the wallet opened")

        for (looks in 2..3) {
            reports.send(report())
            advanceTimeBy(24.hours)
            assertEquals(2 * looks, calls)
        }
    }

    @Test
    fun `older payments show as they are loaded from the homeserver`() = feedTest {
        val wallet = mock<NativeWallet>()
        val reports = Channel<WalletReceiveReport>(Channel.UNLIMITED)
        stubReads(wallet) { reports.receive() }
        // How many are missing after each step of an update, the last of which can't be read.
        var steps = ArrayDeque<Int>()
        var missing = 3
        val shown = mutableListOf<Int>()
        val stalled = mutableListOf<Boolean>()
        whenever(requests.missingPayments(wallet)).thenAnswer { missing }
        whenever(requests.showLoaded(eq(wallet), any())).thenAnswer { missing.also { shown += it } }
        whenever(requests.onHistoryUpdated(eq(wallet), any())).thenAnswer { stalled += it.getArgument<Boolean>(1) }
        whenever(wallet.updateHistory()).thenAnswer { steps.removeFirstOrNull()?.let { missing = it } != null }
        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        suspend fun update(vararg left: Int) {
            steps = ArrayDeque(left.toList())
            reports.send(report())
            advanceTimeBy(1.minutes)
        }

        advanceTimeBy(1.minutes)
        assertEquals(listOf(true), stalled, "The look after the wallet opened loaded none")
        stalled.clear()
        update(2, 1)
        assertEquals(listOf(2, 1), shown)
        assertEquals(listOf(false), stalled, "It loaded two, so the next may load the last")
        update(1)
        update()
        assertEquals(listOf(false, true, true), stalled)
        update(0)
        update()
        assertEquals(listOf(false, true, true, false, false), stalled)
        assertEquals(listOf(2, 1, 1, 0), shown)

        // How many there are is known only once the first step read which ones the homeserver has.
        stalled.clear()
        missing = 1
        update(6, 3)
        update(6)
        assertEquals(listOf(false, true), stalled)
    }

    @Test
    fun `older payments aren't loading after an update that failed`() = feedTest {
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(requests.missingPayments(wallet)).thenReturn(1)
        whenever(wallet.updateHistory()).thenAnswer { throw refusal("alarm") }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(1.minutes)

        verify(requests, times(2)).onHistoryUpdated(wallet, isStalled = true)
    }

    /** Keeps [state] as the keychain does, and what is saved in its place. */
    private suspend fun keepEnrollment(
        state: PaykitEnrollmentState?,
        onSave: () -> Unit = {},
        onLoad: () -> PaykitEnrollmentState? = { null },
    ) {
        var saved = state?.let { Json.encodeToString(it) }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name))
            .thenAnswer { onLoad()?.let { Json.encodeToString(it) } ?: saved }
        whenever(keychain.upsertString(eq(Keychain.Key.PAYKIT_ENROLLMENT.name), any())).thenAnswer {
            onSave()
            saved = it.getArgument(1)
        }
    }

    @Test
    fun `an enrollment for other scopes is dropped with its store so the identity enrolls anew`() = test {
        for (scopes in listOf(null, "pay")) {
            val stateStore =
                MemoryStateStore(PaykitEnrollmentState("ref", "key", "auth", appId = "app", scopes, identity = ALICE))
            whenever(store.hasFiles).thenReturn(true)

            assertNull(sut.resumableEnrollment(stateStore, ALICE))
            assertNull(stateStore.load())
        }

        verify(store, times(2)).delete()
    }

    @Test
    fun `the session ring granted a dropped app ends, whether its identity, its scopes or its store changed`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val otherScopes = PaykitEnrollmentState("00", "00", "00", "0102", "pay", ALICE, "ring_session")
        val cases = listOf(ringEnrollment(BOB) to true, otherScopes to true, ringEnrollment() to false)
        for ((index, case) in cases.withIndex()) {
            val (saved, hasStore) = case
            whenever(store.exists).thenReturn(hasStore)
            val stateStore = MemoryStateStore(saved)

            assertNull(service.resumableEnrollment(stateStore, ALICE))
            runCurrent()

            assertNull(stateStore.load())
            // Revoking the session sets the client up first.
            verifyBlocking(pubkyService, times(index + 1)) { initialize() }
        }
    }

    @Test
    fun `the store of a sign-in ring approved is kept for its installation, whatever the start before left`() = test {
        whenever(store.hasFiles).thenReturn(true)
        fun saved(identity: String, session: String?) = whenever(
            keychain.loadString(Keychain.Key.PAYKIT_RING_SIGN_IN.name),
        ).thenReturn(Json.encodeToString(ringSignInState(identity, session)))

        saved(ALICE, "session")
        assertNull(sut.resumableEnrollment(MemoryStateStore(null), ALICE))
        verify(store, never()).delete()
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_RING_SIGN_IN.name)

        saved(ALICE, session = null)
        assertNull(sut.resumableEnrollment(MemoryStateStore(null), ALICE))
        verify(store, times(1)).delete()
        saved(BOB, "session")
        assertNull(sut.resumableEnrollment(MemoryStateStore(null), ALICE))
        verify(store, times(2)).delete()
    }

    private fun ringSignInState(identity: String, sessionSecret: String?) = PaykitRingSignInState(
        identity = identity,
        enrollment = PaykitEnrollmentState.fresh(identity),
        appId = "app",
        clientSecretKey = "client",
        capabilities = "/pub/app/record:rw",
        approvalLink = "pubkyauth://signin_grant",
        nonce = "nonce",
        expiresAtMs = Long.MAX_VALUE,
        sessionSecret = sessionSecret,
    )

    @Test
    fun `a replaced store's records are kept for the wallet backup while its marker says whose they are`() = test {
        whenever(store.hasFiles).thenReturn(true)
        // Without a database it took the place of one that couldn't be opened, and has only the files beside that.
        val replaced = listOf(
            Triple(PaykitEnrollmentState.SCOPES, BOB, true),
            Triple("pay", ALICE, true),
            Triple(PaykitEnrollmentState.SCOPES, BOB, false),
        )
        for ((index, marker) in replaced.withIndex()) {
            val (scopes, identity, hasDatabase) = marker
            whenever(store.exists).thenReturn(hasDatabase)
            val stateStore =
                MemoryStateStore(PaykitEnrollmentState("ref", "key", "auth", appId = "app", scopes, identity))
            var keptFor: String? = null
            whenever(backedUpRecords.keep()).doSuspendableAnswer { keptFor = stateStore.load()?.identity }

            assertNull(sut.resumableEnrollment(stateStore, ALICE))

            assertEquals(identity, keptFor)
            verifyBlocking(backedUpRecords, times(index + 1)) { keep() }
            verify(store, times(index + 1)).delete()
        }
        val order = inOrder(backedUpRecords, store)
        order.verify(backedUpRecords).keep()
        order.verify(store).delete()
    }

    @Test
    fun `an identity's requests are put away while its marker says whose they are, or the next one never opens`() =
        test {
            whenever(store.exists).thenReturn(true)
            whenever(store.hasFiles).thenReturn(true)
            val removed = ringEnrollment(BOB).revoked()
            for (marker in listOf(ownEnrollment(BOB), ringEnrollment(BOB), removed)) {
                clearInvocations(leftRecords, store, requests)
                val stateStore = MemoryStateStore(marker)
                doAnswer { throw AppError("full") }.whenever(leftRecords).putAway(any())

                assertFailsWith<AppError> { sut.resumableEnrollment(stateStore, ALICE) }

                assertSame(marker, stateStore.load())
                verify(store, never()).delete()
                verify(store, never()).setAside(any())

                var putAway: PaykitEnrollmentState? = null
                doAnswer { putAway = stateStore.load() }.whenever(leftRecords).putAway(marker)
                assertNull(sut.resumableEnrollment(stateStore, ALICE))
                assertSame(marker, putAway)
                assertNull(stateStore.load())
                // The lists are read again without them.
                verify(requests, atLeastOnce()).onReset()
            }
        }

    @Test
    fun `an identity's own requests are never put away as it signs in again`() = test {
        whenever(store.exists).thenReturn(true)
        whenever(store.hasFiles).thenReturn(true)
        val own = listOf(
            ownEnrollment(ALICE.removePrefix("pubky")),
            ringEnrollment().revoked(),
            PaykitEnrollmentState("ref", "key", "auth", appId = "app", "pay", ALICE),
        )
        for (marker in own) sut.resumableEnrollment(MemoryStateStore(marker), ALICE)

        verify(leftRecords, never()).putAway(any())
    }

    @Test
    fun `an identity whose approval ended is out only once the requests of the one before it are put away`() = test {
        stubRingIdentity()
        whenever(store.hasFiles).thenReturn(true)
        whenever(pubkyService.isAppGrantStanding("new_session", "0304")).thenReturn(false)
        whenever(pubkyRepo.disconnectRemovedIdentity(any())).thenReturn(Result.success(Unit))
        keepEnrollment(ringEnrollment(BOB))
        stubRingSignIn(sessionSecret = "new_session")
        doAnswer { throw AppError("full") }.whenever(leftRecords).putAway(any())

        assertFailsWith<AppError> { sut.checkApproval(RING_PUBKY) }

        assertTrue(assertNotNull(savedEnrollment()).isFor(BOB))
        doNothing().whenever(leftRecords).putAway(any())
        assertEquals(RingApproval.ENDED, sut.checkApproval(RING_PUBKY))
        assertTrue(assertNotNull(savedEnrollment()).run { isFor(ALICE) && isRemoved })
    }

    @Test
    fun `an identity gets back what it left before its wallet shows, also when that fails`() = feedTest {
        keepEnrollment(ownEnrollment())
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
        whenever(store.exists).thenReturn(true)
        for (error in listOf(null, AppError("full"))) {
            clearInvocations(leftRecords)
            val service = createSut(StandardTestDispatcher(testScheduler))
            var wasOpen: Boolean? = null
            doAnswer {
                wasOpen = service.nativeWallet != null
                error?.let { throw it }
            }.whenever(leftRecords).bringBack(any())
            val loaded = openWallet()

            withHost(onLoad = { loaded }) { _, _ -> assertNull(service.tryStart(DISPATCH_ORIGIN)) }

            assertSame(loaded, service.nativeWallet)
            assertEquals(false, wasOpen)
            verify(leftRecords).bringBack(argThat { isFor(ALICE) && appId == "0102" })
        }
    }

    @Test
    fun `a store that nothing says whose it is leaves no records, and one that can't be read is replaced`() = test {
        whenever(store.exists).thenReturn(true)
        whenever(store.hasFiles).thenReturn(true)

        assertNull(sut.resumableEnrollment(MemoryStateStore(null), ALICE))

        verifyBlocking(backedUpRecords, never()) { keep() }
        whenever(backedUpRecords.keep()).thenThrow(IllegalStateException("unreadable"))
        val other = PaykitEnrollmentState("ref", "key", "auth", appId = "app", PaykitEnrollmentState.SCOPES, BOB)
        assertNull(sut.resumableEnrollment(MemoryStateStore(other), ALICE))
        verify(store, times(2)).delete()
    }

    @Test
    fun `an opened wallet has the backed up records before it reads its feed`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }

        service.runWallet(wallet)
        runCurrent()

        val order = inOrder(backedUpRecords, wallet)
        order.verify(backedUpRecords).restore(wallet)
        order.verify(wallet).receive()
        service.shutdown()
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
    fun `keeping contacts adds no reply grant, then unblocks only a denied peer`() = test {
        val list = allowList(deny = listOf(BOB_BYTES.copyOf()))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.keepContacts(listOf(ALICE, BOB))

        val order = inOrder(wallet, contactLists, automaticPayments)
        // Before the first request, so the lists are ready when the save ends.
        order.verify(contactLists).contactsSaving(wallet, listOf(ALICE, BOB))
        // While the wallet doesn't admit them yet.
        order.verify(automaticPayments).noteGone(eq(listOf(ALICE, BOB)), any())
        order.verify(wallet).keepPeers(peersOf(ALICE, BOB))
        order.verify(contactLists).contactSaved(wallet, ALICE)
        order.verify(wallet).unblock(BOB_BYTES)
        order.verify(contactLists).contactSaved(wallet, BOB)
        verify(wallet, never()).unblock(ALICE_BYTES)
        verify(requests).notifyChanged()
        verify(wallet, never()).allowConnect(any())
        verify(contactLists).contactsSaved()
    }

    @Test
    fun `a failed save leaves a blocked peer blocked and finishes when saved again`() = test {
        var deny = listOf(ALICE_BYTES.copyOf())
        var peers = emptyList<AllowedPeer>()
        var isOffline = true
        runningWallet {
            whenever(it.allowList()).thenAnswer { allowList(peers, deny) }
            whenever(it.unblock(ALICE_BYTES)).thenAnswer { deny = emptyList() }
            doAnswer { call ->
                if (isOffline) error("offline")
                peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null))
                done(call.getArgument(0))
            }.whenever(it).keepPeers(peersOf(ALICE))
        }

        assertFailsWith<IllegalStateException> { sut.keepContacts(listOf(ALICE)) }
        verify(contactLists, never()).contactSaved(any(), any())
        assertEquals(1, deny.size)
        assertEquals(emptyList(), sut.contacts())
        verify(contactLists).contactsSaved()

        isOffline = false
        sut.keepContacts(listOf(ALICE))
        assertEquals(listOf(ALICE), sut.contacts())
    }

    @Test
    fun `a contact who wasn't gone is saved without their allowances starting anew`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.keepContacts(listOf(ALICE))

        verify(wallet).keepPeers(peersOf(ALICE))
        verify(automaticPayments).noteGone(eq(emptyList()), any())
    }

    @Test
    fun `allowances start anew with a deleted contact saved again, though a reply grant admits them already`() = test {
        val replied = listOf(ALICE_BYTES, BOB_BYTES).map { AllowedPeer(it, kept = false, reply = mock<ReplyGrant>()) }
        val list = allowList(peers = replied)
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.keepContacts(listOf(ALICE))
        sut.importContacts(listOf(BOB))

        val order = inOrder(wallet, automaticPayments)
        order.verify(automaticPayments).noteGone(eq(listOf(ALICE)), any())
        order.verify(wallet).keepPeers(peersOf(ALICE))
        order.verify(automaticPayments).noteGone(eq(listOf(BOB)), any())
        order.verify(wallet).keepPeers(peersOf(BOB))
    }

    @Test
    fun `saving contacts tells all right before the call and then who may still be saved and who was`() = test {
        val unanswered = WalletException.OutcomeUnknown(mock<WalletFailure>())
        val contacts = listOf(ALICE, BOB, CAROL)
        val saving = mutableListOf<Pair<Set<String>, Set<String>>>()
        var read: () -> AllowList = { throw unanswered }
        val wallet = runningWallet {
            whenever(it.allowList()).thenAnswer { read() }
            doAnswer {
                assertEquals(listOf(contacts.toSet() to emptySet()), saving)
                listOf(PeerAnswer(ALICE_BYTES, null), PeerAnswer(BOB_BYTES, unanswered), PeerAnswer(CAROL_BYTES, null))
            }.whenever(it).keepPeers(peersOf(ALICE, BOB, CAROL))
        }
        suspend fun save() = assertFails { sut.keepContacts(contacts) { maySave, saved -> saving += maySave to saved } }

        assertEquals(unanswered.failure, assertIs<WalletException.RetryLater>(save()).failure)
        assertEquals(emptyList(), saving)
        verify(wallet, never()).keepPeers(any())
        val list = allowList()
        read = { list }
        assertEquals(unanswered, save())

        assertEquals(listOf(contacts.toSet() to emptySet(), setOf(BOB) to setOf(ALICE, CAROL)), saving)
        verify(contactLists).contactSaved(wallet, ALICE)
        verify(contactLists).contactSaved(wallet, CAROL)
    }

    @Test
    fun `a refused save holds up no other contact and a save that may still arrive is told first`() = test {
        val refused = WalletException.NotSent(failure("refused"))
        val unanswered = WalletException.OutcomeUnknown(failure("transport_no_answer"))
        val list = allowList(deny = listOf(ALICE_BYTES, BOB_BYTES, CAROL_BYTES))
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            val answers = listOf(
                PeerAnswer(ALICE_BYTES, refused),
                PeerAnswer(BOB_BYTES, unanswered),
                PeerAnswer(CAROL_BYTES, null),
            )
            doReturn(answers).whenever(it).keepPeers(peersOf(ALICE, BOB, CAROL))
        }
        val saving = mutableListOf<Pair<Set<String>, Set<String>>>()

        val error = assertFails {
            sut.keepContacts(listOf(ALICE, BOB, CAROL)) { maySave, saved -> saving += maySave to saved }
        }

        assertEquals(unanswered, error)
        assertEquals(setOf(BOB) to setOf(CAROL), saving.last())
        verify(wallet).keepPeers(peersOf(ALICE, BOB, CAROL))
        verify(wallet).unblock(CAROL_BYTES)
        verify(wallet).unblock(any())
        verify(contactLists).contactSaved(wallet, CAROL)
        verify(contactLists).contactSaved(any(), any())
        verify(contactLists).contactsSaved()
    }

    @Test
    fun `contacts count as saved only once paykit answered for each of the call`() = test {
        val list = allowList()
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            doReturn(listOf(PeerAnswer(ALICE_BYTES, null))).whenever(it).keepPeers(peersOf(ALICE, BOB))
        }

        assertFailsWith<IllegalStateException> { sut.keepContacts(listOf(ALICE, BOB)) { _, _ -> } }

        verify(wallet).keepPeers(peersOf(ALICE, BOB))
        verify(contactLists, never()).contactSaved(any(), any())
    }

    @Test
    fun `a contact who can't be unblocked keeps no other from being saved, and isn't told as saved`() = test {
        val unanswered = WalletException.OutcomeUnknown(failure("transport_no_answer"))
        val wallet = runningWallet {
            val list = allowList(deny = listOf(ALICE_BYTES, BOB_BYTES))
            whenever(it.allowList()).thenReturn(list)
            whenever(it.unblock(ALICE_BYTES)).thenAnswer { throw unanswered }
        }
        val saving = mutableListOf<Pair<Set<String>, Set<String>>>()

        val error = assertFails {
            sut.keepContacts(listOf(ALICE, BOB)) { maySave, saved -> saving += maySave to saved }
        }

        assertEquals(unanswered, error)
        assertEquals(setOf(ALICE) to setOf(BOB), saving.last())
        verify(wallet).unblock(BOB_BYTES)
        verify(contactLists).contactSaved(wallet, BOB)
        verify(contactLists).contactSaved(any(), any())
    }

    @Test
    fun `contacts that can't be read before an import are a plain failure, as none was begun to be saved`() = test {
        val unanswered = WalletException.OutcomeUnknown(failure("transport_no_answer"))
        val wallet = runningWallet { whenever(it.allowList()).thenAnswer { throw unanswered } }

        val error = assertFailsWith<WalletException.RetryLater> { sut.importContacts(listOf(ALICE)) }

        assertEquals(unanswered.failure, error.failure)
        verify(wallet, never()).keepPeers(any())
    }

    @Test
    fun `a contact is leaving after a removal without an answer, not when it never began`() = test {
        val unanswered = WalletException.OutcomeUnknown(failure("transport_no_answer"))
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        var read: () -> AllowList = { throw unanswered }
        lateinit var service: PaykitWalletService
        val lists = keptLists(givenBy = "0102") { service }
        service = createSut(testDispatcher, lists)
        val wallet = runningWallet(service) {
            whenever(it.appId()).thenReturn(byteArrayOf(1, 2))
            whenever(it.allowList()).thenAnswer { read() }
            whenever(it.queueLists(withdrawing(ALICE))).thenReturn(listOf(ListAnswer(ALICE_BYTES, null, null)))
            whenever(it.removeKeptPeer(ALICE_BYTES)).thenAnswer { throw unanswered }
        }
        val begun = mutableListOf<String>()
        // Until a read that sent all, one from before the start may still be kept.
        lists.onRead(lists.onReading(), hasSentAll = true)
        assertFalse(lists.hasPendingRemoval())

        val error = assertFailsWith<WalletException.RetryLater> { service.deleteContact(ALICE) { begun += it } }
        assertEquals(unanswered.failure, error.failure)
        assertEquals(emptyList(), begun)
        verify(wallet, never()).removeKeptPeer(any())
        assertFalse(lists.hasPendingRemoval(), "Their payment list can go out again")

        // Nor where something else failed before the wallet was asked to remove them.
        read = { throw WalletException.Storage(StorageException.Full()) }
        assertFailsWith<WalletException.Storage> { service.deleteContact(ALICE) { begun += it } }
        read = { list }
        assertFailsWith<IOException> { service.deleteContact(ALICE) { throw IOException("full") } }
        assertEquals(emptyList(), begun)
        verify(wallet, never()).removeKeptPeer(any())
        assertFalse(lists.hasPendingRemoval())

        assertEquals(unanswered, assertFails { service.deleteContact(ALICE) { begun += it } })
        assertEquals(listOf(ALICE), begun)
        assertTrue(lists.hasPendingRemoval())
    }

    @Test
    fun `a contact is told as staying only where the wallet surely changed nothing`() = test {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val kept = mock<WalletFailure> {
            on { code() } doReturn "transport"
            on { keptBatch() } doReturn ByteArray(1)
        }
        val ends = listOf(
            WalletException.OutcomeUnknown(failure("transport_no_answer")) to false,
            WalletException.Storage(StorageException.Full()) to false,
            WalletException.Recovery(failure("recovery")) to false,
            WalletException.Closed() to false,
            WalletException.UpdateRequired() to false,
            WalletException.RetryLater(kept) to false,
            WalletException.NeedsUser(kept) to false,
            WalletException.NotSent(failure("refused")) to true,
            WalletException.NotSent(kept) to true,
            WalletException.Permanent(kept) to true,
            WalletException.RetryLater(failure("transport")) to true,
            WalletException.NeedsUser(failure("limit")) to true,
            WalletException.Permanent(failure("refused")) to true,
            WalletException.RuntimeUnavailable() to true,
            WalletException.Reentrant() to true,
            WalletException.NotJoined() to true,
            WalletException.InvalidInput("peer identity") to true,
        )
        val answer = AtomicReference<WalletException>()
        runningWallet {
            whenever(it.allowList()).thenReturn(list)
            whenever(it.removePeers(any())).thenAnswer { listOf(PeerAnswer(ALICE_BYTES, answer.get())) }
        }

        for ((error, isStaying) in ends) {
            answer.set(error)
            val staying = mutableListOf<Set<String>>()

            assertFails { sut.deleteAllContacts({}) { staying += it } }

            assertEquals(if (isStaying) listOf(setOf(ALICE)) else emptyList(), staying, "$error")
        }
    }

    @Test
    fun `a contact isn't saved again while their allowances can't be stopped`() = test {
        val list = allowList(deny = listOf(ALICE_BYTES.copyOf()))
        // Before a wallet runs, which calls this mock from another thread.
        whenever(automaticPayments.noteGone(any(), any())).thenAnswer { throw IOException("full") }
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        assertFailsWith<IOException> { sut.keepContacts(listOf(ALICE)) }
        assertFailsWith<IOException> { sut.importContacts(listOf(BOB)) }

        verify(wallet, never()).keepPeers(any())
        verify(wallet, never()).unblock(any())
    }

    @Test
    fun `a contact deleted or blocked here is noted as gone, and goes also when that fails`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        // Before a wallet runs, which calls this mock from another thread.
        whenever(automaticPayments.noteGone(any(), any())).thenAnswer { throw IOException("full") }
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteContact(ALICE)
        sut.importBlocks(listOf(BOB), takenOver = emptySet())

        val order = inOrder(wallet, automaticPayments)
        order.verify(wallet).removeKeptPeer(ALICE_BYTES)
        order.verify(automaticPayments).noteGone(eq(listOf(ALICE)), any())
        order.verify(wallet).block(BOB_BYTES)
        order.verify(automaticPayments).noteGone(eq(listOf(BOB)), any())
    }

    @Test
    fun `a contact is noted as gone also when their removal may still take effect, not once it is refused`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val refused = WalletException.Permanent(failure("refused"))
        val ends = listOf(
            WalletException.OutcomeUnknown(failure("transport_no_answer")) to true,
            WalletException.Storage(StorageException.Full()) to true,
            WalletException.Recovery(failure("recovery")) to true,
            CancellationException("closed") to true,
            IllegalStateException("unknown") to true,
            refused to false,
        )
        var error: Throwable = refused
        runningWallet {
            whenever(it.allowList()).thenReturn(list)
            whenever(it.removeKeptPeer(ALICE_BYTES)).thenAnswer { throw error }
            whenever(it.block(BOB_BYTES)).thenAnswer { throw error }
        }
        for ((end, isNoted) in ends) {
            error = end
            clearInvocations(automaticPayments)

            assertFails { sut.deleteContact(ALICE) }
            assertFails { sut.importBlocks(listOf(BOB), takenOver = emptySet()) }

            val count = if (isNoted) times(1) else never()
            verify(automaticPayments, count).noteGone(eq(listOf(ALICE)), any())
            verify(automaticPayments, count).noteGone(eq(listOf(BOB)), any())
        }
    }

    @Test
    fun `a contact is noted as gone as soon as their reply grant went, also when the rest is refused`() = test {
        val both = AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())
        val lists = listOf(both, both.copy(reply = null)).map { allowList(peers = listOf(it)) }
        val refused = WalletException.Permanent(failure("refused"))
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(lists[0], lists[1])
            whenever(it.removeKeptPeer(ALICE_BYTES)).thenAnswer { throw refused }
        }

        assertEquals(refused, assertFails { sut.deleteContact(ALICE) })

        inOrder(wallet, automaticPayments) {
            verify(wallet).removeReply(ALICE_BYTES)
            verify(automaticPayments).noteGone(eq(listOf(ALICE)), any())
            verify(wallet).removeKeptPeer(ALICE_BYTES)
        }

        // Without a reply grant nothing went.
        assertFails { sut.deleteContact(ALICE) }
        verify(wallet).removeReply(any())
        verify(automaticPayments).noteGone(eq(listOf(ALICE)), any())
    }

    @Test
    fun `a contact without a reply grant is noted as gone once`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteContact(ALICE)

        verify(wallet, never()).removeReply(any())
        verify(wallet).removeKeptPeer(ALICE_BYTES)
        verify(automaticPayments).noteGone(eq(listOf(ALICE)), any())
    }

    @Test
    fun `a contact change the wallet stops during is not noted for the next identity`() = test {
        val stopping = runningWallet {
            whenever(it.allowList()).doSuspendableAnswer {
                sut.shutdown()
                allowList()
            }
        }
        assertFailsWith<PaykitWalletClosedError> { sut.keepContacts(listOf(ALICE)) }
        sut.runWallet(stopping)
        assertFailsWith<PaykitWalletClosedError> { sut.importContacts(listOf(ALICE)) }

        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            whenever(it.removeKeptPeer(ALICE_BYTES)).doSuspendableAnswer { sut.shutdown() }
            whenever(it.block(BOB_BYTES)).doSuspendableAnswer { sut.shutdown() }
        }
        sut.deleteContact(ALICE)
        sut.runWallet(wallet)
        sut.importBlocks(listOf(BOB), takenOver = emptySet())

        verify(wallet).block(BOB_BYTES)
        verify(automaticPayments, never()).noteGone(any(), any())
    }

    @Test
    fun `a contact change is noted only while its wallet is still the open one`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val wallets = mutableListOf<NativeWallet>()
        val written = mutableListOf<Boolean>()
        // Before a wallet runs, which calls this mock from another thread.
        whenever(automaticPayments.noteGone(any(), any())).thenAnswer {
            val canWrite = it.getArgument<() -> Boolean>(1)
            written += canWrite()
            // The next identity's wallet opens before the note is written.
            sut.runWallet(wallets.first())
            written += canWrite()
            sut.runWallet(wallets.last())
        }
        wallets += runningWallet()
        wallets += runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteContact(ALICE)
        sut.importContacts(listOf(BOB))

        assertEquals(listOf(true, false, true, false), written)
    }

    @Test
    fun `a contact kept as the wallet stops is not unblocked, and the others are told as saved`() = test {
        val list = allowList(deny = listOf(ALICE_BYTES.copyOf()))
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            doSuspendableAnswer { call ->
                sut.shutdown()
                done(call.getArgument(0))
            }.whenever(it).keepPeers(peersOf(ALICE, BOB))
        }
        var told: Set<String>? = null

        assertFailsWith<PaykitWalletClosedError> { sut.keepContacts(listOf(ALICE, BOB)) { _, saved -> told = saved } }

        verify(wallet, never()).unblock(any())
        assertEquals(setOf(BOB), told)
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

    @Test
    fun `the open requests of deleted contacts count as shown before the wallet removes any of them`() = test {
        val peers = listOf(ALICE_BYTES, BOB_BYTES).map { AllowedPeer(it, kept = true, reply = null) }
        val list = allowList(peers + AllowedPeer(CAROL_BYTES, kept = false, reply = mock<ReplyGrant>()))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteContact(ALICE)
        sut.deleteAllContacts()

        val order = inOrder(requestPresenter, wallet, requests)
        order.verify(requestPresenter).markRequestsShown(setOf(ALICE))
        order.verify(wallet).removeKeptPeer(ALICE_BYTES)
        // The lists then show what an allowance would have paid as the user's to pay.
        order.verify(requests).notifyChanged()
        order.verify(requestPresenter).markRequestsShown(setOf(ALICE, BOB))
        order.verify(wallet).removePeers(peersOf(ALICE, BOB))
        order.verify(requests).notifyChanged()
    }

    @Test
    fun `a contact saved again while their removal runs stays`() = feedTest {
        var peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null))
        val service = createSut(StandardTestDispatcher(testScheduler))
        runningWallet(service = service) {
            whenever(it.allowList()).thenAnswer { allowList(peers) }
            doAnswer { call ->
                peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null))
                done(call.getArgument(0))
            }.whenever(it).keepPeers(peersOf(ALICE))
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
    fun `a contact with an active subscription stays, and others can still be deleted`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, true, null), AllowedPeer(BOB_BYTES, true, null)))
        var subscribed = setOf(ALICE)
        whenever(requests.activeSubscriptions()).thenAnswer { subscribed }
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        assertFailsWith<PubkyContactError.ActiveSubscription> { sut.deleteContact(ALICE) }
        sut.deleteContact(BOB)

        verify(wallet, never()).block(ALICE_BYTES)
        verify(wallet, never()).removeKeptPeer(ALICE_BYTES)
        verify(wallet).removeKeptPeer(BOB_BYTES)

        // Once it ended, the contact goes.
        subscribed = emptySet()
        sut.deleteContact(ALICE)
        verify(wallet).removeKeptPeer(ALICE_BYTES)
    }

    @Test
    fun `a profile without a subscription goes, and one only a new read brings has the user asked again`() = test {
        var brought: () -> Unit = {}
        whenever(requests.bringUpToDate(any())).thenAnswer {
            brought()
            PaykitFeedReadEnd.COMPLETE
        }
        runningWallet()

        assertFalse(sut.hasSubscriptionsToEnd())
        sut.requireDeletableProfile()

        // The other phone accepted it, which the list kept here doesn't know before the read.
        brought = { runs(PAID) }
        assertFailsWith<PubkyContactError.SubscriptionsToEnd> { sut.requireDeletableProfile() }
        verify(requests, never()).end(any(), any())
        assertTrue(sut.hasSubscriptionsToEnd())

        sut.requireDeletableProfile(endsSubscriptions = true)
        verify(requests).end(eq(PAID), any())

        // Nor does one that the dialog named, and that ended meanwhile, keep the profile.
        brought = { runs() }
        sut.requireDeletableProfile(endsSubscriptions = true)
        verify(requests, times(1)).end(any(), any())
    }

    @Test
    fun `deleting a profile ends the subscriptions of both sides, also those with a blocked contact`() = test {
        val sent = mutableListOf<Set<String>>()
        isOnItsWay = {
            sent += it
            false
        }
        val hidden = listOf(PAID.copy(id = "blocked", isShown = false), SENT.copy(id = "other", isShown = false))
        runs(PAID, SENT, *hidden.toTypedArray())
        val wallet = runningWallet()

        assertTrue(sut.hasSubscriptionsToEnd())
        sut.requireDeletableProfile(endsSubscriptions = true)

        for (subscription in listOf(PAID, SENT) + hidden) verify(requests).end(subscription, wallet)
        // The cancels just sent have to arrive.
        assertEquals(setOf("message:sent", "message:other"), sent.last())
        verifyBlocking(wallet, never()) { flush() }
    }

    @Test
    fun `nothing ends while one subscription can't end here`() = test {
        val first = Instant.fromEpochMilliseconds(1)
        val last = Instant.fromEpochMilliseconds(2)
        val fixed = PAID.copy(id = "fixed", endsAt = first)
        runningWallet()
        val refusals = listOf(
            listOf(fixed) to first,
            listOf(fixed, fixed.copy(id = "later", endsAt = last)) to last,
            // An end date says when the profile can go only where each has one.
            listOf(PAID, fixed) to null,
            listOf(SENT, PAID.copy(id = "unclear", mayBePaid = true)) to null,
            // No screen shows one with a blocked contact, but it goes on all the same.
            listOf(PAID.copy(isShown = false, mayBePaid = true)) to null,
            listOf(fixed.copy(isShown = false)) to first,
            listOf(PAID, SENT, fixed.copy(isShown = false)) to null,
        )
        for ((subscriptions, endsAt) in refusals) {
            runs(*subscriptions.toTypedArray())

            assertFalse(sut.hasSubscriptionsToEnd())
            for (endsSubscriptions in listOf(true, false)) {
                val error = assertFailsWith<PubkyContactError.ActiveSubscription>("$subscriptions") {
                    sut.requireDeletableProfile(endsSubscriptions)
                }
                assertEquals(endsAt, error.endsAt, "$subscriptions")
            }
        }
        verify(requests, never()).end(any(), any())
    }

    @Test
    fun `a payment without an answer keeps the profile before the user is asked or anything ends`() = test {
        runningWallet()
        hasUnansweredPayment = true
        for (subscriptions in listOf(emptyList(), listOf(PAID, SENT))) {
            runs(*subscriptions.toTypedArray())
            for (endsSubscriptions in listOf(true, false)) {
                assertFailsWith<PaykitRequestsError.PaymentUnderWay>("$subscriptions") {
                    sut.requireDeletableProfile(endsSubscriptions)
                }
            }
        }
        verify(requests, never()).end(any(), any())

        hasUnansweredPayment = false
        sut.requireDeletableProfile(endsSubscriptions = true)
        verify(requests).end(eq(PAID), any())
    }

    @Test
    fun `a deletion ends nothing of another identity whose wallet opens meanwhile`() = test {
        runs(PAID)
        whenever(requests.runningSubscriptions()).doSuspendableAnswer {
            runningWallet()
            running
        }
        runningWallet()

        assertFailsWith<PaykitWalletClosedError> { sut.requireDeletableProfile(endsSubscriptions = true) }
        verify(requests, never()).end(any(), any())
    }

    @Test
    fun `a record that can't be opened keeps a profile only while a subscription has to end`() = test {
        runningWallet()
        running = PaykitRunningSubscriptions(emptyList(), isWhole = false)
        sut.requireDeletableProfile()

        running = PaykitRunningSubscriptions(listOf(PAID), isWhole = false)
        assertFalse(sut.hasSubscriptionsToEnd())
        assertFailsWith<PubkyContactError.ActiveSubscription> { sut.requireDeletableProfile(endsSubscriptions = true) }
        verify(requests, never()).end(any(), any())
    }

    @Test
    fun `an identity of pubky ring stays while a subscription runs, and none ends`() = test {
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn("to.pubky.ring:$RING_PUBKY")
        runningWallet()
        for (subscription in listOf(PAID, SENT)) {
            runs(subscription)
            assertFalse(sut.hasSubscriptionsToEnd())
            assertFailsWith<PubkyContactError.ActiveSubscription> {
                sut.requireDeletableProfile(endsSubscriptions = true)
            }
        }
        verify(requests, never()).end(any(), any())

        // Nobody can see one with a blocked contact, nor end it here.
        val hidden = PAID.copy(isShown = false)
        for (subscription in listOf(hidden, hidden.copy(endsAt = Instant.fromEpochMilliseconds(1)))) {
            runs(subscription)
            sut.requireDeletableProfile()
        }
    }

    @Test
    fun `a profile stays when one subscription fails to end, and the others stay ended`() = test {
        runs(PAID, SENT)
        runningWallet()
        end = { if (it == PAID) throw WalletException.NotSent(failure("transport")) else ended(it) }

        assertFailsWith<PubkyContactError.ActiveSubscription> { sut.requireDeletableProfile(endsSubscriptions = true) }
        verify(requests).end(eq(SENT), any())
        assertEquals(listOf(PAID), running.subscriptions)

        // Its end that Paykit keeps to record it later says as little.
        end = { null }
        assertFailsWith<PubkyContactError.ActiveSubscription> { sut.requireDeletableProfile(endsSubscriptions = true) }

        end = { ended(it) }
        sut.requireDeletableProfile(endsSubscriptions = true)
        verify(requests, times(1)).end(eq(SENT), any())
    }

    @Test
    fun `a subscription whose end gets no answer keeps a profile in time, and ends all the same`() = feedTest {
        val answer = CompletableDeferred<Unit>()
        end = {
            if (it == PAID) answer.await()
            ended(it)
        }
        runs(PAID, SENT)
        val service = createSut(StandardTestDispatcher(testScheduler))
        runningWallet(service)

        val deletion = async { runCatching { service.requireDeletableProfile(endsSubscriptions = true) } }
        advanceTimeBy(1.seconds)
        // Neither waits for the other.
        assertEquals(listOf(PAID), running.subscriptions)
        assertFalse(deletion.isCompleted)
        advanceTimeBy(30.seconds)
        assertTrue(deletion.isCompleted)
        assertIs<PubkyContactError.ActiveSubscription>(deletion.await().exceptionOrNull())

        answer.complete(Unit)
        advanceTimeBy(1.seconds)
        assertEquals(emptyList(), running.subscriptions)
    }

    @Test
    fun `a deletion that is cut off in the middle still ends what it began to`() = feedTest {
        val answer = CompletableDeferred<Unit>()
        end = {
            answer.await()
            ended(it)
        }
        runs(PAID, SENT)
        val service = createSut(StandardTestDispatcher(testScheduler))
        runningWallet(service)

        val deletion = launch { service.requireDeletableProfile(endsSubscriptions = true) }
        advanceTimeBy(1.seconds)
        verify(requests, times(2)).end(any(), any())
        deletion.cancel()
        answer.complete(Unit)
        advanceTimeBy(1.seconds)

        assertTrue(deletion.isCancelled)
        assertEquals(emptyList(), running.subscriptions)
    }

    @Test
    fun `a contact that can't be reached keeps a profile in time, until the cancel arrived`() = feedTest {
        val arrived = mutableSetOf<String>()
        val cancels = mutableSetOf<String>()
        end = { subscription -> ended(subscription)?.also { cancels += it } }
        isOnItsWay = { (cancels - arrived).isNotEmpty() }
        val other = SENT.copy(id = "other")
        runs(SENT, other)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service)
        var send: suspend () -> Unit = { arrived += "message:other" }
        val closed = CompletableDeferred<Unit>()
        // It tries the other contact until the wallet closes.
        whenever(wallet.flush()).doSuspendableAnswer {
            send()
            closed.await()
        }
        whenever(wallet.shutdown()).doSuspendableAnswer {
            closed.complete(Unit)
            Unit
        }

        val deletion = async { runCatching { service.requireDeletableProfile(endsSubscriptions = true) } }
        advanceTimeBy(31.seconds)
        assertTrue(deletion.isCompleted)
        assertIs<PaykitRequestsError.DeletionTimeout>(deletion.await().exceptionOrNull())
        assertEquals(emptyList(), running.subscriptions)
        assertEquals(setOf("message:other"), arrived)

        // Nothing is left to end, so what is on its way is tried once more.
        clearInvocations(wallet)
        send = {
            delay(5.seconds)
            arrived += "message:sent"
        }
        val again = async { runCatching { service.requireDeletableProfile() } }
        advanceTimeBy(4.seconds)
        assertFalse(again.isCompleted)
        advanceTimeBy(3.seconds)
        assertTrue(again.isCompleted)
        assertTrue(again.await().isSuccess)
        verifyBlocking(wallet) { flush() }
        verify(requests, times(2)).end(any(), any())
    }

    @Test
    fun `a profile stays once a try to send a cancel ended without it arriving`() = test {
        isOnItsWay = { true }
        val wallet = runningWallet()

        assertFailsWith<PaykitRequestsError.DeletionTimeout> { sut.requireDeletableProfile() }
        verifyBlocking(wallet) { flush() }

        whenever(wallet.flush()).doSuspendableAnswer { throw AppError("offline") }
        assertFailsWith<PaykitRequestsError.DeletionTimeout> { sut.requireDeletableProfile() }
    }

    @Test
    fun `a profile stays when another phone or a new subscription comes while the others end`() = test {
        val wallet = runningWallet()
        runs(PAID)
        end = { ended(it).also { runs(SENT) } }
        assertFailsWith<PubkyContactError.ActiveSubscription> { sut.requireDeletableProfile(endsSubscriptions = true) }

        runs(PAID)
        end = { subscription ->
            ended(subscription).also { whenever(wallet.paused()).thenReturn(WalletPause(1uL, 2uL)) }
        }
        assertFailsWith<PaykitRequestsError.WalletPaused> { sut.requireDeletableProfile(endsSubscriptions = true) }
        assertTrue(sut.isPaused.value)
    }

    @Test
    fun `a wallet that doesn't answer in time has the user asked as without subscriptions`() = feedTest {
        whenever(requests.runningSubscriptions()).doSuspendableAnswer { awaitCancellation() }
        val service = createSut(StandardTestDispatcher(testScheduler))
        runningWallet(service)

        val asked = async { service.hasSubscriptionsToEnd() }
        advanceTimeBy(3.seconds)

        assertTrue(asked.isCompleted)
        assertFalse(asked.await())
    }

    @Test
    fun `the check before a profile deletion has the wallet to itself, without the contacts' lists`() = test {
        val steps = mutableListOf<String>()
        whenever(contactLists.withoutLists<Any?>(any())).doSuspendableAnswer {
            steps += "no lists"
            it.getArgument<suspend () -> Any?>(0)().also { steps += "lists" }
        }
        whenever(requests.bringUpToDate(any())).thenAnswer {
            steps += "read"
            PaykitFeedReadEnd.COMPLETE
        }
        runningWallet()

        sut.requireDeletableProfile()

        assertEquals(listOf("no lists", "read", "lists"), steps)
    }

    @Test
    fun `a profile stays while the feed can't be read to its end, whatever the list kept here says`() = test {
        var read: () -> PaykitFeedReadEnd = { throw WalletException.RetryLater(failure("transport")) }
        whenever(requests.bringUpToDate(any())).thenAnswer { read() }
        runningWallet()

        val error = assertFailsWith<PaykitRequestsError.NotUpToDate> { sut.requireDeletableProfile() }
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is WalletException.RetryLater })
        for (end in PaykitFeedReadEnd.entries - PaykitFeedReadEnd.COMPLETE) {
            read = { end }
            assertFailsWith<PaykitRequestsError.NotUpToDate>("$end") { sut.requireDeletableProfile() }
        }

        verify(requests, never()).runningSubscriptions()
        assertFalse(sut.isPaused.value)
    }

    @Test
    fun `a profile stays while another phone goes on with the wallet, whatever its read says`() = feedTest {
        val reads = listOf<Pair<WalletPause?, () -> PaykitFeedReadEnd>>(
            WalletPause(1uL, 2uL) to { PaykitFeedReadEnd.INCOMPLETE },
            WalletPause(1uL, 2uL) to { PaykitFeedReadEnd.COMPLETE },
            null to { throw refusal("paused") },
        )
        for ((pause, read) in reads) {
            val service = createSut(testDispatcher)
            val wallet = mock<NativeWallet>()
            whenever(wallet.paused()).thenReturn(pause)
            whenever(requests.bringUpToDate(wallet)).thenAnswer { read() }
            service.runWallet(wallet)
            assertFalse(service.isPaused.value)

            assertFailsWith<PaykitRequestsError.WalletPaused> { service.requireDeletableProfile() }

            assertTrue(service.isPaused.value)
        }
        verify(requests, never()).runningSubscriptions()
    }

    @Test
    fun `where no read can end any more what the wallet holds decides whether a profile can go`() = test {
        var loss: () -> AccountLoss? = { throw removal() }
        var read: () -> PaykitFeedReadEnd = { throw removal() }
        var ringPubky: String? = "to.pubky.ring:$RING_PUBKY"
        whenever(requests.bringUpToDate(any())).thenAnswer { read() }
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenAnswer { ringPubky }
        runningWallet { whenever(it.accountLoss()).thenAnswer { loss() } }

        // Nothing goes out any more either, so a cancel that Paykit kept holds up no deletion.
        isOnItsWay = { true }
        // Pubky Ring removed the app, which its wallet then answers whatever it is asked.
        sut.requireDeletableProfile()
        assertFalse(sut.isAccountLost())
        runs(PAID)
        assertFailsWith<PubkyContactError.ActiveSubscription> { sut.requireDeletableProfile(endsSubscriptions = true) }

        runs(PAID.copy(isShown = false))
        ringPubky = null
        loss = { AccountLoss(DISPATCH_ORIGIN, 1uL, AccountLossReason.DATA_LOST) }
        read = { throw WalletException.RetryLater(failure("transport")) }
        sut.requireDeletableProfile()
        read = { PaykitFeedReadEnd.INCOMPLETE }
        sut.requireDeletableProfile()
        assertTrue(sut.isAccountLost())
        runs(PAID)
        assertFailsWith<PubkyContactError.ActiveSubscription> { sut.requireDeletableProfile(endsSubscriptions = true) }

        // Ring removes the app only after the read, so another try reads that.
        loss = { throw removal() }
        assertFailsWith<PaykitRequestsError.NotUpToDate> { sut.requireDeletableProfile() }
        verify(requests, never()).end(any(), any())
    }

    @Test
    fun `a profile stays while its server shows other data than before, as that can still have the contacts`() = test {
        val loss = AccountLoss(DISPATCH_ORIGIN, 1uL, AccountLossReason.DATA_CONTRADICTS)
        whenever(requests.bringUpToDate(any())).thenAnswer { throw refusal("stopped") }
        runningWallet { whenever(it.accountLoss()).thenReturn(loss) }

        assertFalse(sut.isAccountLost())
        assertFailsWith<PaykitRequestsError.NotUpToDate> { sut.requireDeletableProfile() }
    }

    @Test
    fun `a server that stays silent keeps a profile in time, though the wallet answers nothing meanwhile`() = feedTest {
        whenever(requests.bringUpToDate(any())).doSuspendableAnswer { awaitCancellation() }
        val service = createSut(StandardTestDispatcher(testScheduler))
        // It goes on with the read nobody waits for any more, and takes one call at a time.
        val wallet = runningWallet(service)
        whenever(wallet.paused()).doSuspendableAnswer { awaitCancellation() }
        whenever(wallet.accountLoss()).doSuspendableAnswer { awaitCancellation() }

        val deletion = async { runCatching { service.requireDeletableProfile() } }
        advanceTimeBy(31.seconds)
        assertTrue(deletion.isCompleted)
        assertIs<PaykitRequestsError.NotUpToDate>(deletion.await().exceptionOrNull())

        val lost = async { runCatching { service.isAccountLost() } }
        advanceTimeBy(31.seconds)
        assertTrue(lost.isCompleted)
        assertIs<PaykitRequestsError.DeletionTimeout>(lost.await().exceptionOrNull())
    }

    @Test
    fun `deleting all contacts ends once the server gives no answer, however long the read took`() = feedTest {
        val list = allowList(listOf(ALICE_BYTES, BOB_BYTES).map { AllowedPeer(it, kept = true, reply = null) })
        val service = createSut(StandardTestDispatcher(testScheduler))
        var answers: suspend () -> Unit = { delay(20.seconds) }
        var readList: suspend () -> AllowList = {
            delay(20.seconds)
            list
        }
        val wallet = runningWallet(service) {
            whenever(it.allowList()).doSuspendableAnswer { readList() }
            doSuspendableAnswer { call ->
                answers()
                done(call.getArgument(0))
            }.whenever(it).removePeers(peersOf(ALICE, BOB))
        }

        val begun = mutableListOf<List<String>>()
        suspend fun deleteAll(): Result<Unit> {
            begun.clear()
            return runCatching { service.deleteAllContacts({ begun += it }) {} }
        }
        val slow = async { deleteAll() }
        advanceTimeBy(41.seconds)
        assertTrue(slow.isCompleted)
        assertTrue(slow.await().isSuccess)
        verify(wallet).allowList()

        answers = { awaitCancellation() }
        val silent = async { deleteAll() }
        advanceTimeBy(51.seconds)
        assertTrue(silent.isCompleted)
        assertIs<PaykitRequestsError.DeletionTimeout>(silent.await().exceptionOrNull())
        assertEquals(listOf(listOf(ALICE, BOB)), begun)
        verify(wallet, times(2)).removePeers(peersOf(ALICE, BOB))

        clearInvocations(wallet)
        readList = { awaitCancellation() }
        val unread = async { deleteAll() }
        advanceTimeBy(31.seconds)
        assertTrue(unread.isCompleted)
        assertIs<PaykitRequestsError.DeletionTimeout>(unread.await().exceptionOrNull())
        assertTrue(begun.isEmpty())
        verify(wallet, never()).removePeers(any())
    }

    @Test
    fun `deleting all contacts gives each group of at most thirty two its own thirty seconds`() = feedTest {
        val peers = (1..33).map { n -> AllowedPeer(ByteArray(32) { n.toByte() }, kept = true, reply = null) }
        val groups = peers.map { checkNotNull(PubkyPublicKeyFormat.fromBytes(it.pubky)) }.chunked(32)
        val list = allowList(peers)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val begun = mutableListOf<List<String>>()
        var answersLast = true
        val wallet = runningWallet(service) {
            whenever(it.allowList()).thenReturn(list)
            doSuspendableAnswer { call ->
                val removing = call.getArgument<List<ByteArray>>(0)
                assertEquals(begun.last(), removing.mapNotNull(PubkyPublicKeyFormat::fromBytes))
                if (!answersLast && removing.size == 1) awaitCancellation()
                delay(29.seconds)
                done(removing)
            }.whenever(it).removePeers(any())
        }

        service.deleteAllContacts({ begun += it }) {}

        assertEquals(groups, begun)
        verify(wallet).allowList()
        inOrder(wallet) {
            verify(wallet).removePeers(peersOf(*groups.first().toTypedArray()))
            verify(wallet).removePeers(peersOf(groups.last().single()))
        }

        // The second call gets all thirty seconds even after the first took twenty nine.
        answersLast = false
        begun.clear()
        val start = testScheduler.currentTime
        assertFailsWith<PaykitRequestsError.DeletionTimeout> { service.deleteAllContacts({ begun += it }) {} }
        assertEquals(59.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        assertEquals(groups, begun)
    }

    @Test
    fun `deleting all contacts counts those who may also reply twice, as paykit does`() = feedTest {
        fun peers(count: Int, mayReply: (Int) -> Boolean) = (1..count).map { n ->
            AllowedPeer(ByteArray(32) { n.toByte() }, true, if (mayReply(n)) mock<ReplyGrant>() else null)
        }
        // A contact's two removals go in one request of eight, so a request can stay one short: 7 + 7 + 7 + 7.
        val cases = listOf(
            peers(33) { it == 1 } to listOf(31, 2),
            peers(33) { true } to listOf(16, 16, 1),
            peers(33) { it % 8 == 0 } to listOf(28, 5),
        )

        for ((peers, sizes) in cases) {
            val begun = mutableListOf<List<String>>()
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = runningWallet(service) {
                whenever(it.allowList()).thenReturn(allowList(peers))
                whenever(it.removePeers(any())).thenAnswer { call -> done(call.getArgument(0)) }
            }

            service.deleteAllContacts({ begun += it }) {}

            assertEquals(sizes, begun.map { it.size })
            assertEquals(peers.map { PubkyPublicKeyFormat.fromBytes(it.pubky) }, begun.flatten())
            verify(wallet, times(sizes.size)).removePeers(any())
            service.shutdown()
        }
    }

    @Test
    fun `a contact refused for good keeps none of the next group, and the deletion still fails`() = test {
        val peers = (1..33).map { n -> AllowedPeer(ByteArray(32) { n.toByte() }, kept = true, reply = null) }
        val groups = peers.map { checkNotNull(PubkyPublicKeyFormat.fromBytes(it.pubky)) }.chunked(32)
        val list = allowList(peers)
        val refused = WalletException.Permanent(failure("refused"))
        val answers = peers.take(32).mapIndexed { index, peer ->
            PeerAnswer(peer.pubky, if (index == 0) refused else null)
        }
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            doReturn(answers).whenever(it).removePeers(peersOf(*groups.first().toTypedArray()))
        }
        val begun = mutableListOf<List<String>>()
        val staying = mutableListOf<Set<String>>()

        assertEquals(refused, assertFails { sut.deleteAllContacts({ begun += it }) { staying += it } })

        assertEquals(groups, begun)
        assertEquals(listOf(setOf(groups.first().first())), staying)
        verify(wallet).removePeers(peersOf(groups.last().single()))
    }

    @Test
    fun `a removal that fails for another reason than the contact ends the deletion after its group`() = test {
        val peers = (1..33).map { n -> AllowedPeer(ByteArray(32) { n.toByte() }, kept = true, reply = null) }
        val list = allowList(peers)
        val refused = WalletException.Permanent(failure("refused"))
        val ends = listOf(
            WalletException.RetryLater(failure("transport")),
            WalletException.NotSent(failure("transport")),
            WalletException.OutcomeUnknown(failure("transport_no_answer")),
        )
        val answer = AtomicReference<WalletException>()
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            // Without a connection each contact gets its own answer, and the call itself doesn't fail.
            whenever(it.removePeers(any())).thenAnswer { call ->
                call.getArgument<List<ByteArray>>(0).mapIndexed { index, peer ->
                    PeerAnswer(peer, if (index == 0) refused else answer.get())
                }
            }
        }

        for (error in ends) {
            answer.set(error)
            clearInvocations(wallet)

            assertEquals(error, assertFails { sut.deleteAllContacts() })

            verify(wallet).removePeers(any())
        }
    }

    @Test
    fun `a wallet that closes tells whom it surely still has only when it wasn't asked to remove them`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val deletions = listOf<suspend (suspend () -> Unit) -> Unit>(
            { onRemoving -> sut.deleteContact(ALICE) { onRemoving() } },
            { onRemoving -> sut.deleteAllContacts({ onRemoving() }) {} },
        )
        for (delete in deletions) {
            val unasked = runningWallet { whenever(it.allowList()).thenReturn(list) }

            val before = assertFailsWith<PaykitWalletClosedError> { delete { sut.shutdown() } }

            assertEquals(setOf(ALICE), before.staying)
            verify(unasked, never()).removeKeptPeer(any())
            verify(unasked, never()).removePeers(any())
            verify(automaticPayments, never()).noteGone(any(), any())

            runningWallet {
                whenever(it.allowList()).thenReturn(list)
                whenever(it.removeKeptPeer(ALICE_BYTES)).thenAnswer { throw WalletException.Closed() }
                whenever(it.removePeers(any())).thenAnswer { throw WalletException.Closed() }
            }

            val during = assertFailsWith<PaykitWalletClosedError> { delete {} }

            assertEquals(emptySet(), during.staying)
            sut.shutdown()
            clearInvocations(automaticPayments)
        }
    }

    @Test
    fun `a removal refused as a whole ends the deletion of all contacts at once`() = test {
        val peers = (1..33).map { n -> AllowedPeer(ByteArray(32) { n.toByte() }, kept = true, reply = null) }
        val first = peers.take(32).map { checkNotNull(PubkyPublicKeyFormat.fromBytes(it.pubky)) }
        val list = allowList(peers)
        val refused = WalletException.Permanent(failure("refused"))
        val unanswered = IllegalStateException("no answer for any of them")
        val ends = listOf(
            refused to listOf(first.toSet()),
            IllegalStateException("unknown") to emptyList<Set<String>>(),
            unanswered to emptyList(),
        )
        val answer = AtomicReference<Exception>()
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            whenever(it.removePeers(any())).thenAnswer {
                answer.get().takeIf { error -> error !== unanswered }?.let { error -> throw error }
                emptyList<PeerAnswer>()
            }
        }

        for ((error, stays) in ends) {
            answer.set(error)
            clearInvocations(wallet)
            val begun = mutableListOf<List<String>>()
            val staying = mutableListOf<Set<String>>()

            val failure = assertFails { sut.deleteAllContacts({ begun += it }) { staying += it } }

            assertEquals(error::class, failure::class)
            assertEquals(listOf(first), begun, "$error")
            assertEquals(stays, staying, "$error")
            verify(wallet).removePeers(any())
        }
    }

    @Test
    fun `a deletion of all contacts cut off in its second group is finished after a restart`() = feedTest {
        val peers = (1..65).map { n -> AllowedPeer(ByteArray(32) { n.toByte() }, kept = true, reply = null) }
        val contacts = peers.map { checkNotNull(PubkyPublicKeyFormat.fromBytes(it.pubky)) }
        val groups = contacts.chunked(32)
        val unsent = WalletException.NotSent(failure("transport"))
        val unanswered = WalletException.OutcomeUnknown(failure("transport_no_answer"))
        // The first sixteen of the second group are gone each time. These say what becomes known of the others.
        val cutOffs = listOf<Triple<suspend (Int) -> WalletException, (Throwable) -> Boolean, Set<String>>>(
            Triple({ if (it == 16) unsent else unanswered }, { it === unanswered }, setOf(groups[1][16])),
            Triple({ WalletException.Closed() }, { it is PaykitWalletClosedError && it.staying.isEmpty() }, emptySet()),
            Triple({ awaitCancellation() }, { it is PaykitRequestsError.DeletionTimeout }, emptySet()),
        )
        val notedGone = mutableListOf<List<String>>()
        doAnswer {
            notedGone += it.getArgument<List<String>>(0)
            Unit
        }.whenever(automaticPayments).noteGone(any(), any())

        for ((answer, isExpected, stays) in cutOffs) {
            val left = contacts.toMutableSet()
            val asked = mutableListOf<List<String>>()
            var isCutOff = true
            suspend fun openApp() = createSut(StandardTestDispatcher(testScheduler)).also { service ->
                runningWallet(service) { wallet ->
                    whenever(wallet.allowList()).thenAnswer {
                        allowList(peers.filterIndexed { index, _ -> contacts[index] in left })
                    }
                    doSuspendableAnswer { call ->
                        val removing = call.getArgument<List<ByteArray>>(0)
                        val group = removing.mapNotNull(PubkyPublicKeyFormat::fromBytes)
                        asked += group
                        val removed = if (isCutOff && asked.size == 2) 16 else group.size
                        left.removeAll(group.take(removed).toSet())
                        removing.mapIndexed { index, peer ->
                            PeerAnswer(peer, if (index < removed) null else answer(index))
                        }
                    }.whenever(wallet).removePeers(any())
                }
            }
            notedGone.clear()
            val begun = mutableListOf<List<String>>()
            val staying = mutableListOf<Set<String>>()
            val app = openApp()

            val error = assertFails { app.deleteAllContacts({ begun += it }) { staying += it } }

            assertTrue(isExpected(error), "$error")
            assertEquals(groups.take(2), asked, "$error")
            assertEquals(groups.take(2), begun, "$error")
            assertEquals(listOf(stays).filter { it.isNotEmpty() }, staying, "$error")
            assertEquals(listOf(groups[0], groups[1] - stays), notedGone, "$error")

            app.shutdown()
            isCutOff = false
            asked.clear()
            openApp().deleteAllContacts()

            assertEquals(listOf(contacts.drop(48)), asked, "$error")
            assertTrue(left.isEmpty(), "$error")
        }
    }

    @Test
    fun `a wallet that can't name its requests keeps no contact from being deleted with the profile`() = feedTest {
        val list = allowList(listOf(ALICE_BYTES, BOB_BYTES).map { AllowedPeer(it, kept = true, reply = null) })
        whenever(requestPresenter.markRequestsShown(any())).doSuspendableAnswer { awaitCancellation() }
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service) { whenever(it.allowList()).thenReturn(list) }

        val deletion = async { runCatching { service.deleteAllContacts() } }
        advanceTimeBy(9.seconds)
        verify(requestPresenter).markRequestsShown(setOf(ALICE, BOB))
        verify(wallet, never()).removePeers(any())
        advanceTimeBy(2.seconds)

        assertTrue(deletion.isCompleted)
        assertTrue(deletion.await().isSuccess)
        verify(wallet).removePeers(peersOf(ALICE, BOB))
    }

    @Test
    fun `a profile made in bitkit stays once its app was removed, and the feed makes way for a new one`() = feedTest {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        var isRemoved = false
        stubReads(wallet) { if (isRemoved) throw removal() else report() }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        whenever(requests.bringUpToDate(wallet)).thenAnswer {
            isRemoved = true
            throw removal()
        }
        service.runWallet(wallet)
        advanceTimeBy(1.seconds)

        assertFailsWith<PaykitRequestsError.NotUpToDate> { service.requireDeletableProfile() }
        advanceTimeBy(1.seconds)

        verify(requests, never()).runningSubscriptions()
        verifyBlocking(wallet, times(2)) { receive() }
        verifyBlocking(wallet, times(1)) { shutdown() }
        verify(requests, times(1)).onAppRemoved("0102", wallet)
        assertNull(service.nativeWallet)
    }

    @Test
    fun `deleting all contacts again finishes a peer with both reasons whose removal failed`() = test {
        val kept = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())))
        val refused = WalletException.NotSent(failure("transport"))
        var removals = 0
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(kept)
            doAnswer {
                val error = if (++removals == 1) refused else null
                listOf(PeerAnswer(ALICE_BYTES, error))
            }.whenever(it).removePeers(peersOf(ALICE))
        }

        val begun = mutableListOf<List<String>>()
        assertEquals(refused, assertFails { sut.deleteAllContacts({ begun += it }) {} })
        assertEquals(listOf(listOf(ALICE)), begun)

        sut.deleteAllContacts()

        verify(wallet, times(2)).allowList()
        verify(wallet, times(2)).removePeers(peersOf(ALICE))
        verify(wallet, never()).removeReply(any())
        verify(wallet, never()).removeKeptPeer(any())
    }

    @Test
    fun `deleting a contact tells right before the call that may remove them, which waits for that`() = test {
        val unanswered = WalletException.OutcomeUnknown(mock<WalletFailure>())
        val kept = AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())
        val calls = mutableListOf<String>()
        var read: () -> AllowList = { throw unanswered }
        var isReplyGone = true
        runningWallet {
            whenever(it.allowList()).thenAnswer { read() }
            whenever(it.removeReply(ALICE_BYTES)).thenAnswer {
                calls += "reply"
                if (!isReplyGone) throw unanswered
            }
            whenever(it.removeKeptPeer(ALICE_BYTES)).thenAnswer { calls += "contact" }
        }
        suspend fun callsOf(note: () -> Unit = {}): Pair<List<String>, Throwable?> {
            calls.clear()
            val deletion = runCatching {
                sut.deleteContact(ALICE) {
                    calls += "note"
                    note()
                }
            }
            return calls.toList() to deletion.exceptionOrNull()
        }

        val (begun, error) = callsOf()
        assertEquals(emptyList(), begun)
        assertEquals(unanswered.failure, assertIs<WalletException.RetryLater>(error).failure)
        val list = allowList(peers = listOf(kept))
        read = { list }
        assertEquals(listOf("reply", "note", "contact") to null, callsOf())
        val full = WalletException.Permanent(failure("full"))
        assertEquals(listOf("reply", "note") to full, callsOf { throw full })
        // They surely stay a contact.
        isReplyGone = false
        assertEquals(listOf("reply") to unanswered, callsOf())
    }

    @Test
    fun `deleting all contacts notes the whole group before removing either reason`() = test {
        val kept = AllowedPeer(ALICE_BYTES, kept = true, reply = mock<ReplyGrant>())
        val list = allowList(listOf(kept, AllowedPeer(BOB_BYTES, kept = true, reply = null)))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }
        val begun = mutableListOf<List<String>>()

        assertFailsWith<IOException> {
            sut.deleteAllContacts({
                begun += it
                throw IOException("full")
            }) {}
        }

        assertEquals(listOf(listOf(ALICE, BOB)), begun)
        verify(wallet).allowList()
        verify(wallet, never()).removePeers(any())
        verify(wallet, never()).removeReply(any())
        verify(wallet, never()).removeKeptPeer(any())
        verify(wallet, never()).block(any())
    }

    @Test
    fun `only a contact whose removal was refused is told as staying, and is left out of those gone`() = test {
        val peers = listOf(ALICE_BYTES, BOB_BYTES, CAROL_BYTES).map { AllowedPeer(it, kept = true, reply = null) }
        val list = allowList(peers)
        val refused = WalletException.NotSent(failure("refused"))
        val unanswered = WalletException.OutcomeUnknown(failure("transport_no_answer"))
        val answers = listOf(
            PeerAnswer(ALICE_BYTES, refused),
            PeerAnswer(BOB_BYTES, unanswered),
            PeerAnswer(CAROL_BYTES, null),
        )
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            doReturn(answers).whenever(it).removePeers(peersOf(ALICE, BOB, CAROL))
        }
        val begun = mutableListOf<List<String>>()

        val staying = mutableListOf<Set<String>>()

        assertEquals(unanswered, assertFails { sut.deleteAllContacts({ begun += it }) { staying += it } })

        assertEquals(listOf(setOf(ALICE)), staying)
        assertEquals(listOf(listOf(ALICE, BOB, CAROL)), begun)
        verify(wallet).removePeers(peersOf(ALICE, BOB, CAROL))
        verify(automaticPayments).noteGone(eq(listOf(BOB, CAROL)), any())
        verify(automaticPayments).noteGone(any(), any())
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
    fun `an import blocks who isn't blocked yet, but no contact the user added`() = test {
        val dave = PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 9 })!!
        val list = allowList(
            peers = listOf(ALICE_BYTES, CAROL_BYTES).map { AllowedPeer(it, kept = true, reply = null) },
            deny = listOf(BOB_BYTES),
        )
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        clearInvocations(requests)

        sut.importBlocks(listOf(ALICE, BOB, CAROL, dave), takenOver = setOf(CAROL))

        verify(wallet, never()).block(ALICE_BYTES)
        verify(wallet, never()).block(BOB_BYTES)
        // A blocked contact keeps no payment list, so it is withdrawn with the block.
        inOrder(contactLists, wallet) {
            verify(contactLists).removing<Any?>(eq(wallet), eq(CAROL), any())
            verify(wallet).block(CAROL_BYTES)
            verify(contactLists).removing<Any?>(eq(wallet), eq(dave), any())
            verify(wallet).block(ByteArray(32) { 9 })
        }
        verify(requests, times(2)).notifyChanged()
        verify(wallet, never()).unblock(any())
        verify(wallet, never()).removeKeptPeer(any())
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

        // While the wallet doesn't admit them yet.
        val order = inOrder(wallet, automaticPayments)
        order.verify(automaticPayments).noteGone(eq(listOf(CAROL)), any())
        order.verify(wallet).keepPeers(peersOf(CAROL))
        verify(wallet, never()).allowConnect(any())
        verify(wallet).keepPeers(any())
    }

    @Test
    fun `an import leaves a peer kept without a reply grant as the contact it is`() = test {
        val list = allowList(peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        assertEquals(emptyList(), sut.importContacts(listOf(ALICE)))

        verify(wallet, never()).keepPeers(any())
        verify(wallet, never()).allowConnect(any())
    }

    @Test
    fun `deleting all contacts deletes each kept peer and leaves other peers alone`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, false, null)),
        )
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        sut.deleteAllContacts()

        verify(wallet).removePeers(peersOf(ALICE))
        verify(wallet).removePeers(any())
        verify(wallet, never()).removeReply(any())
        verify(wallet, never()).removeKeptPeer(any())
        // It reads the lists anew, which would be once for each of them.
        verify(requests, never()).activeSubscriptions()
    }

    @Test
    fun `deleting all contacts first takes every list back and sends that`() = test {
        val list = allowList(listOf(ALICE_BYTES, BOB_BYTES).map { AllowedPeer(it, kept = true, reply = null) })
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }
        clearInvocations(wallet)

        sut.deleteAllContacts()

        inOrder(contactLists, wallet) {
            verify(contactLists).takeAllBack(eq(wallet), eq(listOf(ALICE, BOB)), any())
            verify(wallet, atLeastOnce()).flush()
            verify(contactLists).removingAll(eq(wallet), eq(listOf(ALICE, BOB)), any())
            verify(wallet).removePeers(peersOf(ALICE, BOB))
        }
    }

    @Test
    fun `no contact is deleted while the lists can't be taken back or sent`() = test {
        val list = allowList(listOf(ALICE_BYTES, BOB_BYTES).map { AllowedPeer(it, kept = true, reply = null) })
        val unanswered = WalletException.RetryLater(failure("transport"))
        val begun = mutableSetOf<String>()
        val takingBack = AtomicReference<WalletException?>(unanswered)
        val sending = AtomicReference<WalletException?>(null)
        // Set up before the wallet runs: the service calls it on other threads from then on.
        whenever(contactLists.takeAllBack(any(), any(), any())).thenAnswer { takingBack.get()?.let { throw it } }
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            whenever(it.flush()).thenAnswer { sending.get()?.let { error -> throw error } }
        }

        assertEquals(unanswered, assertFails { sut.deleteAllContacts({ begun += it }) {} })
        takingBack.set(null)
        // By its kind, as an error without a message is copied on its way up.
        for (failure in listOf(unanswered, WalletException.RuntimeUnavailable())) {
            sending.set(failure)
            assertEquals(failure::class, assertFails { sut.deleteAllContacts({ begun += it }) {} }::class)
        }

        assertEquals(emptySet(), begun)
        verify(wallet, never()).removePeers(any())
    }

    @Test
    fun `no contact is deleted once another phone took over while the withdrawals were sent`() = test {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val pause = AtomicReference<WalletPause?>(null)
        val deleting = AtomicBoolean(false)
        whenever(contactLists.takeAllBack(any(), any(), any())).thenAnswer { deleting.set(true) }
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            whenever(it.paused()).thenAnswer { pause.get() }
            whenever(it.flush()).thenAnswer { if (deleting.get()) pause.set(WalletPause(1uL, 2uL)) }
        }
        val begun = mutableSetOf<String>()

        assertIs<PaykitRequestsError.WalletPaused>(assertFails { sut.deleteAllContacts({ begun += it }) {} })

        assertEquals(emptySet(), begun)
        verify(wallet, never()).removePeers(any())
    }

    @Test
    fun `no contact is deleted while the wallet can't say whether another phone took over`() = feedTest {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service) { whenever(it.allowList()).thenReturn(list) }
        whenever(wallet.paused()).doSuspendableAnswer { awaitCancellation() }

        val deletion = async { runCatching { service.deleteAllContacts() } }
        advanceTimeBy(31.seconds)

        assertTrue(deletion.isCompleted)
        assertIs<PaykitRequestsError.DeletionTimeout>(deletion.await().exceptionOrNull())
        verify(wallet, never()).removePeers(any())
    }

    @Test
    fun `a send of the withdrawals paykit refuses for good keeps no contact from being deleted`() = test {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val wallet = runningWallet {
            whenever(it.allowList()).thenReturn(list)
            whenever(it.flush()).thenAnswer { throw WalletException.Permanent(failure("refused")) }
        }

        sut.deleteAllContacts()

        inOrder(wallet) {
            verify(wallet, atLeastOnce()).flush()
            verify(wallet).removePeers(peersOf(ALICE))
        }
    }

    @Test
    fun `deleting all contacts ends with none deleted once taking a list back gets no answer`() = feedTest {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service) { whenever(it.allowList()).thenReturn(list) }
        whenever(contactLists.takeAllBack(any(), any(), any())).doSuspendableAnswer {
            val ask = it.getArgument<suspend (suspend () -> Unit) -> Unit>(2)
            ask { awaitCancellation() }
        }

        val deletion = async { runCatching { service.deleteAllContacts() } }
        advanceTimeBy(31.seconds)

        assertTrue(deletion.isCompleted)
        assertIs<PaykitRequestsError.DeletionTimeout>(deletion.await().exceptionOrNull())
        verify(wallet, never()).removePeers(any())
    }

    @Test
    fun `contacts who can't be reached hold up deleting all contacts for three seconds at most`() = feedTest {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = runningWallet(service) { whenever(it.allowList()).thenReturn(list) }
        whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }

        val deletion = async { runCatching { service.deleteAllContacts() } }
        advanceTimeBy(3.seconds - 1.milliseconds)
        verify(wallet, never()).removePeers(any())
        advanceTimeBy(1.seconds)

        assertTrue(deletion.isCompleted)
        assertNull(deletion.await().exceptionOrNull())
        verify(wallet).removePeers(peersOf(ALICE))
    }

    @Test
    fun `the sign-out that ends a profile deletion waits for contacts only as long as it left them`() = feedTest {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        // How long the deletion's own send takes, null without an end, and how long the sign-out goes on with it.
        for ((sendTime, left) in listOf(null to Duration.ZERO, 2.seconds to 1.seconds)) {
            for (leaves in listOf(true, false)) {
                clearInvocations(pushRegistration)
                val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
                val wallet = runningWallet(service) { whenever(it.allowList()).thenReturn(list) }
                var isSigningOut = false
                var isSentAgain = false
                whenever(wallet.flush()).doSuspendableAnswer {
                    if (isSigningOut) isSentAgain = true
                    if (isSigningOut || sendTime == null) awaitCancellation()
                    delay(sendTime)
                }
                service.deleteAllContacts()
                isSigningOut = true
                val start = testScheduler.currentTime

                if (leaves) service.leave(ALICE) else service.signOut()

                val expected = if (leaves) left else 3.seconds
                val waited = (testScheduler.currentTime - start).milliseconds
                assertEquals(expected, waited, "Send took $sendTime, leaves: $leaves")
                assertTrue(isSentAgain, "Begun also where nobody waits for it")
                if (leaves) verify(pushRegistration).unregister(wallet)
            }
        }
    }

    @Test
    fun `a profile deletion that tries again waits for contacts only as long as the first try left`() = feedTest {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val wallet = runningWallet(service) { whenever(it.allowList()).thenReturn(list) }
        var sendTime = 2.seconds
        whenever(wallet.flush()).doSuspendableAnswer { delay(sendTime) }
        val waits = mutableListOf<Duration>()
        suspend fun delete() {
            val start = testScheduler.currentTime
            service.deleteAllContacts()
            waits += (testScheduler.currentTime - start).milliseconds
        }

        service.allowDeletionSend()
        delete()
        sendTime = 10.seconds
        clearInvocations(wallet)
        delete()
        delete()

        assertEquals(listOf(2.seconds, 1.seconds, Duration.ZERO), waits)
        verify(wallet, times(2)).flush()

        // The next one the user asks for has the whole time again.
        service.allowDeletionSend()
        delete()
        assertEquals(3.seconds, waits.last())
    }

    @Test
    fun `a profile deletion that asked no contact has the whole wait, whatever the one before used`() = feedTest {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val open = suspend {
            runningWallet(service) {
                whenever(it.allowList()).thenReturn(list)
                whenever(it.flush()).doSuspendableAnswer { awaitCancellation() }
            }
        }
        open()
        service.deleteAllContacts()
        service.leave(ALICE)
        open()
        service.allowDeletionSend()
        val start = testScheduler.currentTime

        service.leave(ALICE)

        assertEquals(3.seconds, (testScheduler.currentTime - start).milliseconds)
    }

    @Test
    fun `a sign-out after a cancelled profile deletion waits as long for contacts as any other`() = feedTest {
        val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
        val service = createSut(StandardTestDispatcher(testScheduler), timeSource = testScheduler.timeSource)
        val wallet = runningWallet(service) { whenever(it.allowList()).thenReturn(list) }
        whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }
        val deletion = launch { runCatching { service.deleteAllContacts() } }
        advanceTimeBy(2.seconds)
        deletion.cancel()
        advanceTimeBy(1.seconds)
        val start = testScheduler.currentTime

        service.signOut()

        assertEquals(3.seconds, (testScheduler.currentTime - start).milliseconds)
    }

    @Test
    fun `deleting all contacts goes on as soon as the withdrawals are sent, and with nobody once cancelled`() =
        feedTest {
            val list = allowList(listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null)))
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = runningWallet(service) { whenever(it.allowList()).thenReturn(list) }
            whenever(wallet.flush()).doSuspendableAnswer { delay(2.seconds) }

            val cancelled = async { runCatching { service.deleteAllContacts() } }
            advanceTimeBy(1.seconds)
            // Not joined: what this body starts after it waited for a job runs only once it waits again.
            cancelled.cancel()
            advanceTimeBy(5.seconds)
            assertTrue(cancelled.isCompleted)
            verify(wallet, never()).removePeers(any())

            val deletion = async { runCatching { service.deleteAllContacts() } }
            advanceTimeBy(2.seconds - 1.milliseconds)
            verify(wallet, never()).removePeers(any())
            advanceTimeBy(100.milliseconds)

            assertTrue(deletion.isCompleted)
            assertNull(deletion.await().exceptionOrNull())
            verify(wallet).removePeers(peersOf(ALICE))
        }

    @Test
    fun `deleting all contacts stops once the wallet it began on is stopped`() = test {
        val list = allowList(
            peers = listOf(AllowedPeer(ALICE_BYTES, kept = true, reply = null), AllowedPeer(BOB_BYTES, true, null)),
        )
        whenever(requestPresenter.markRequestsShown(setOf(ALICE, BOB))).doSuspendableAnswer { sut.shutdown() }
        val wallet = runningWallet { whenever(it.allowList()).thenReturn(list) }

        val begun = mutableSetOf<String>()
        assertFailsWith<PaykitWalletClosedError> { sut.deleteAllContacts({ begun += it }) {} }
        assertTrue(begun.isEmpty())

        verify(wallet, never()).removePeers(any())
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
    fun `a payment paykit began without asking the payment method resumes as soon as the call ended`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        var stage = PaymentStage.FINISHED
        val payment = paymentEntry { stage }
        val resumedAt = mutableListOf<Long>()
        val wallet = mock<NativeWallet>()
        stubReads(wallet) {
            delay(1.minutes)
            report()
        }
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumedAt += testScheduler.currentTime / 1_000
            if (stage == PaymentStage.ATTEMPTED) stage = PaymentStage.ABANDONED
            emptyList()
        }

        service.runWallet(wallet)
        advanceTimeBy(90.seconds)
        assertEquals(listOf(60L), resumedAt)
        stage = PaymentStage.ATTEMPTED
        paymentNews.update { it.begun().ended(isDecided = true) }
        advanceTimeBy(1.hours)

        assertEquals(listOf(60L, 90), resumedAt)
    }

    private class MemoryStateStore(private var state: PaykitEnrollmentState?) : PaykitEnrollmentStateStore {
        override fun load() = state

        override suspend fun save(
            wipesBefore: Int,
            make: (PaykitEnrollmentState?) -> PaykitEnrollmentState?,
        ): PaykitEnrollmentState? = make(state)

        override suspend fun delete() {
            state = null
        }
    }

    @Test
    fun `an open payment resumes again less and less often, and at once when the method knows how it ended`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val outcome = PaymentOutcome.Paid("first", "message")
            val resumedAt = mutableListOf<Long>()
            val offline = WalletException.RetryLater(mock<WalletFailure>())
            var stage = PaymentStage.PAYING
            var isFailing = false
            val payment = paymentEntry { stage }
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report())))
            whenever(wallet.resumePayments()).doSuspendableAnswer {
                resumedAt += testScheduler.currentTime / 60_000
                if (isFailing) throw offline.also { isFailing = false }
                listOf(outcome)
            }
            fun seen() = resumedAt.toList().also { resumedAt.clear() }

            service.runWallet(wallet)
            advanceTimeBy(1.hours)
            assertEquals(listOf(0L), seen())

            whenever(wallet.payments()).thenReturn(listOf(payment))
            isFailing = true
            paymentNews.update { it.begun().ended(isDecided = false) }
            advanceTimeBy(23.minutes)
            assertEquals(listOf(0L, 1, 3, 7, 12, 17, 22), seen().map { it - 60 })
            // Every one but the failed.
            verifyBlocking(requests, times(1 + 7 - 1)) { handleOutcomes(listOf(outcome), wallet) }

            paymentNews.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
            runCurrent()
            assertEquals(listOf(23L), seen().map { it - 60 })

            stage = PaymentStage.FINISHED
            advanceTimeBy(1.hours)
            assertEquals(1, seen().size)
        }

    @Test
    fun `a wallet that opens shows its open payments before the node runs`() = feedTest {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Starting)
        openAttempts.value = setOf("first")
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        runCurrent()

        verifyBlocking(requests) { showOpenPayments() }
    }

    @Test
    fun `an open payment resumes only while the node runs, and at each start of it`() = feedTest {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Starting)
        openAttempts.value = setOf("first")
        val service = createSut(StandardTestDispatcher(testScheduler))
        val payment = paymentEntry { PaymentStage.PAYING }
        val resumedAt = mutableListOf<Long>()
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumedAt += testScheduler.currentTime / 1_000
            listOf(PaymentOutcome.Pending("first"))
        }
        fun seen() = resumedAt.toList().also { resumedAt.clear() }

        service.runWallet(wallet)
        advanceTimeBy(1.hours)
        assertEquals(listOf(0L), seen())

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        advanceTimeBy(61.seconds)
        assertEquals(listOf(3_600L, 3_660), seen())

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        advanceTimeBy(1.hours)
        assertEquals(emptyList(), seen())

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        advanceTimeBy(6.seconds)
        assertEquals(1, seen().size)
    }

    @Test
    fun `a payment paykit hasn't finished resumes once while the node is off, also with none open here`() = feedTest {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val payment = paymentEntry { PaymentStage.RAIL_PAID }
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.resumePayments()).thenReturn(emptyList())

        service.runWallet(wallet)
        advanceTimeBy(1.hours)

        verifyBlocking(wallet, times(1)) { resumePayments() }
    }

    @Test
    fun `a payment that ends as paid while the node is off is told to paykit once, and no other`() = feedTest {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Starting)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val resumedAt = mutableListOf<Long>()
        val payment = paymentEntry { PaymentStage.PAYING }
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumedAt += testScheduler.currentTime / 1_000
            emptyList()
        }
        fun learn(vararg results: Pair<String, PaykitMethodAttempt.State>) =
            paymentNews.update { it.copy(results = it.results + results) }
        service.runWallet(wallet)
        advanceTimeBy(1.minutes)
        whenever(wallet.payments()).thenReturn(listOf(payment))

        learn("another" to PaykitMethodAttempt.State.PAID, "failed" to PaykitMethodAttempt.State.FAILED)
        advanceTimeBy(1.minutes)
        assertEquals(emptyList(), resumedAt, "Paykit lacks nothing of these")

        learn("first" to PaykitMethodAttempt.State.PAID)
        advanceTimeBy(1.minutes)
        learn("later" to PaykitMethodAttempt.State.FAILED)
        advanceTimeBy(1.hours)
        assertEquals(listOf(120L), resumedAt)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        advanceTimeBy(1.seconds)
        assertEquals(2, resumedAt.size)
        service.shutdown()
    }

    @Test
    fun `a paid payment whose resume failed without the node is told with the next news or return, then no more`() =
        feedTest {
            nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Starting)
            val service = createSut(StandardTestDispatcher(testScheduler))
            val offline = WalletException.RetryLater(mock<WalletFailure>())
            var resumes = 0
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report())))
            whenever(wallet.resumePayments()).doSuspendableAnswer {
                if (++resumes < 3) throw offline
                emptyList()
            }
            service.runWallet(wallet)
            advanceTimeBy(1.minutes)
            val payment = paymentEntry { PaymentStage.PAYING }
            whenever(wallet.payments()).thenReturn(listOf(payment))

            paymentNews.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
            advanceTimeBy(1.hours)
            assertEquals(1, resumes, "It isn't tried again by itself")

            paymentNews.update { it.copy(results = it.results + ("later" to PaykitMethodAttempt.State.FAILED)) }
            advanceTimeBy(1.hours)
            assertEquals(2, resumes)

            repeat(2) {
                paymentNews.update { it.copy(returns = it.returns + 1) }
                advanceTimeBy(1.hours)
                assertEquals(3, resumes, "Paykit was told once")
            }
            service.shutdown()
        }

    @Test
    fun `a paid payment paykit is unsure of without the node is asked for with each news or return until it is told`() =
        feedTest {
            nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Starting)
            val service = createSut(StandardTestDispatcher(testScheduler))
            var resumes = 0
            var stage = PaymentStage.PAYING
            // Paykit tells it only until that is acknowledged, and what it told is kept from then on.
            var kept = emptySet<String>()
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report())))
            whenever(wallet.resumePayments()).doSuspendableAnswer {
                if (++resumes == 5) {
                    stage = PaymentStage.FINISHED
                    return@doSuspendableAnswer listOf(PaymentOutcome.Paid("first", "message"))
                }
                if (kept.isEmpty()) listOf(PaymentOutcome.Uncertain("first")) else emptyList()
            }
            whenever(requests.handleOutcomes(any(), any())).doSuspendableAnswer {
                if (resumes == 1) error("full")
                kept = if (stage == PaymentStage.FINISHED) emptySet() else setOf("first")
            }
            // What is kept can't be read once.
            whenever(requests.uncertainPayments()).thenAnswer { kept.takeUnless { resumes == 4 } }
            service.runWallet(wallet)
            advanceTimeBy(1.minutes)
            val payment = paymentEntry { stage }
            whenever(wallet.payments()).thenReturn(listOf(payment))

            paymentNews.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
            advanceTimeBy(1.hours)
            assertEquals(1, resumes, "It isn't asked again by itself")

            for (asked in listOf(2, 3, 4, 5, 5)) {
                paymentNews.update { it.copy(returns = it.returns + 1) }
                advanceTimeBy(1.hours)
                assertEquals(asked, resumes)
            }
            service.shutdown()
        }

    @Test
    fun `paykit isn't asked without the node while another payment is open, which nothing can tell of`() = feedTest {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Starting)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        service.runWallet(wallet)
        advanceTimeBy(1.minutes)
        var others = PaymentStage.PAYING
        val other = mock<PaymentEntry> {
            on { attemptId } doReturn "other"
            on { stage } doAnswer { others }
        }
        val payments = listOf(paymentEntry { PaymentStage.PAYING }, other)
        whenever(wallet.payments()).thenReturn(payments)

        paymentNews.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
        advanceTimeBy(1.minutes)
        verify(wallet, never()).resumePayments()

        others = PaymentStage.FINISHED
        paymentNews.update { it.begun().ended(isDecided = true) }
        advanceTimeBy(1.minutes)
        verify(wallet).resumePayments()
        service.shutdown()
    }

    @Test
    fun `with none open the payments resume exactly once, when the node runs`() = feedTest {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val lookups = mutableListOf<Long>()
        val wallet = mock<NativeWallet>()
        stubReads(wallet) {
            delay(1.minutes)
            report()
        }
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            lookups += testScheduler.currentTime / 1_000
            emptyList()
        }

        service.runWallet(wallet)
        advanceTimeBy(1.hours)
        assertEquals(emptyList(), lookups)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        advanceTimeBy(1.hours)
        assertEquals(listOf(3_600L), lookups)
        service.shutdown()
    }

    @Test
    fun `payments whose resume the node stopped under resume once more when it runs`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        var resumes = 0
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            if (++resumes == 1) nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
            emptyList()
        }

        service.runWallet(wallet)
        advanceTimeBy(1.hours)
        assertEquals(1, resumes)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        advanceTimeBy(1.hours)
        assertEquals(2, resumes)
        service.shutdown()
    }

    @Test
    fun `a payment that ended resumes until paykit wrote how it ended`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val paid = PaymentOutcome.Paid("first", "message")
        val offline = WalletException.RetryLater(mock<WalletFailure>())
        var stage = PaymentStage.FINISHED
        val payment = paymentEntry { stage }
        val resumedAt = mutableListOf<Long>()
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumedAt += testScheduler.currentTime / 1_000
            when (resumedAt.size) {
                1 -> emptyList()
                // The method saves that the payment settled, but after Paykit stopped waiting for its answer.
                2 -> emptyList<PaymentOutcome>().also {
                    paymentNews.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
                }
                3 -> throw offline
                else -> listOf(paid).also { stage = PaymentStage.FINISHED }
            }
        }
        service.runWallet(wallet)
        advanceTimeBy(1.hours)

        stage = PaymentStage.PAYING
        paymentNews.update { it.begun().ended(isDecided = false) }
        advanceTimeBy(1.hours)

        // As the wallet opened, after the payment, once the method knew more, and a minute after the failed one.
        assertEquals(listOf(0L, 3_600, 3_600, 3_660), resumedAt)
        verifyBlocking(requests) { handleOutcomes(listOf(paid), wallet) }
    }

    @Test
    fun `a wallet opened again in the same sign-in resumes only when a payment may have changed since`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        var resumes = 0
        suspend fun resumesOf(change: () -> Unit = {}): Int {
            resumes = 0
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report())))
            whenever(wallet.resumePayments()).doSuspendableAnswer {
                resumes++
                emptyList()
            }
            service.runWallet(wallet)
            advanceTimeBy(5.seconds)
            change()
            advanceTimeBy(5.seconds)
            service.shutdown()
            return resumes
        }

        assertEquals(1, resumesOf())
        assertEquals(0, resumesOf())
        assertEquals(0, resumesOf { paymentNews.update { it.copy(returns = 1) } })
        assertEquals(0, resumesOf { paymentNews.update { it.begun().ended(isDecided = true) } })
        assertEquals(1, resumesOf())
        service.signOut()
        assertEquals(1, resumesOf())
    }

    @Test
    fun `a return with no payment open sends what waits, without a resume`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        doAnswer { paymentNews.update { it.copy(returns = it.returns + 1) } }.whenever(requests).onReturn()
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        service.runWallet(wallet)
        advanceTimeBy(30.seconds)
        verifyBlocking(wallet, times(1)) { resumePayments() }
        clearInvocations(wallet)

        service.onReturn()
        advanceTimeBy(5.seconds)

        verifyBlocking(wallet, times(1)) { flush() }
        verifyBlocking(wallet, never()) { resumePayments() }
    }

    @Test
    fun `a failed payment paykit couldn't report at the start resumes again with none open here`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val pending = PaymentOutcome.Pending("first")
        val failed = PaymentOutcome.Failed("first", "no route")
        var stage = PaymentStage.RAIL_FAILED
        val payment = paymentEntry { stage }
        val resumedAt = mutableListOf<Long>()
        val wallet = mock<NativeWallet>()
        // The records are listed only by the fourth read, seven seconds in, and no payment resumes before that.
        stubReads(wallet, ArrayDeque(List(3) { report(recordsUnlisted = "listing") } + report()))
        whenever(wallet.payments()).thenReturn(listOf(payment))
        whenever(wallet.resumePayments()).doSuspendableAnswer {
            resumedAt += testScheduler.currentTime / 1_000
            if (resumedAt.size == 1) listOf(pending) else listOf(failed).also { stage = PaymentStage.FINISHED }
        }

        service.runWallet(wallet)
        advanceTimeBy(1.hours)

        assertEquals(listOf(7L, 67), resumedAt)
        verifyBlocking(requests) { handleOutcomes(listOf(failed), wallet) }
    }

    @Test
    fun `what a resume left to send goes out once its outcomes are handled, also when they can't be`() = feedTest {
        val outcome = PaymentOutcome.Pending("attempt")
        for (error in listOf(null, AppError("storage"))) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report())))
            val resumed = CompletableDeferred<List<PaymentOutcome>>()
            whenever(wallet.resumePayments()).doSuspendableAnswer { resumed.await() }
            val handled = CompletableDeferred<Unit>()
            whenever(requests.handleOutcomes(listOf(outcome), wallet)).doSuspendableAnswer {
                handled.await()
                error?.let { throw it }
            }
            service.runWallet(wallet)
            advanceTimeBy(5.seconds)
            verifyBlocking(wallet) { resumePayments() }
            clearInvocations(wallet)

            resumed.complete(listOf(outcome))
            runCurrent()
            verifyBlocking(requests) { handleOutcomes(listOf(outcome), wallet) }
            verifyBlocking(wallet, never()) { flush() }

            handled.complete(Unit)
            runCurrent()
            verifyBlocking(wallet, times(1)) { flush() }
            service.shutdown()
            service.signOut()
        }
    }

    @Test
    fun `resumed payment outcomes are handed to the request flows`() = feedTest {
        val outcome = PaymentOutcome.Pending("attempt")
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.resumePayments()).thenReturn(listOf(outcome))

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(5.seconds)

        verify(requests).handleOutcomes(listOf(outcome), wallet)
    }

    @Test
    fun `the signer is there only while the wallet is open`() = test {
        assertFailsWith<PaykitWalletClosedError> { sut.withSigner { } }

        val wallet = signingWallet()
        assertEquals("signed", sut.withSigner { "signed" })

        sut.shutdown()
        assertFailsWith<PaykitWalletClosedError> { sut.withSigner { } }
        assertNull(sut.openSigningWallet)

        // Opened again, the wallet doesn't go on with what began before.
        signingWallet()
        assertEquals("signed", sut.withSigner { "signed" })
        assertFailsWith<PaykitWalletClosedError> { sut.withSigner(wallet) { error("signed on a closed wallet") } }
    }

    @Test
    fun `a sign-out and a wipe end the sign-in at once, and a shutdown keeps it`() = test {
        for (end in listOf<suspend () -> Unit>({ sut.signOut() }, { sut.wipe() })) {
            signingWallet()
            val signInId = sut.signInId.value
            sut.shutdown()
            assertEquals(signInId, sut.signInId.value)

            signingWallet()
            val approval = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val caller = launch {
                sut.withSigner {
                    started.complete(Unit)
                    approval.await()
                }
            }
            started.await()
            val closing = launch(start = CoroutineStart.UNDISPATCHED) { end() }
            assertEquals(signInId + 1, sut.signInId.value)
            assertTrue(closing.isActive)

            approval.complete(Unit)
            joinAll(caller, closing)
            assertEquals(signInId + 1, sut.signInId.value)
        }
    }

    @Test
    fun `no other pubky's key signs in the open wallet`() = test {
        signingWallet()
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(BOB)

        assertFailsWith<PaykitWalletClosedError> { sut.withSigner { error("signed as another pubky") } }
    }

    @Test
    fun `a sign-out and a wipe wait for an approval that runs, also when nobody waits for it any more`() = test {
        for (end in listOf<suspend () -> Unit>({ sut.signOut() }, { sut.wipe() })) {
            signingWallet()
            val started = CompletableDeferred<Unit>()
            val approval = CompletableDeferred<Unit>()
            var hasEnded = false
            val caller = launch {
                sut.withSigner {
                    started.complete(Unit)
                    approval.await()
                    hasEnded = true
                }
            }
            started.await()
            caller.cancelAndJoin()

            val closing = launch { end() }
            while (sut.openSigningWallet != null) yield()
            assertFailsWith<PaykitWalletClosedError> { sut.withSigner { error("signed while closing") } }
            // Real time, in which a close that doesn't wait would end.
            withContext(Dispatchers.IO) { delay(200.milliseconds) }
            assertTrue(closing.isActive)
            verify(store, never()).wipe()

            approval.complete(Unit)
            closing.join()
            assertTrue(hasEnded)
        }
        verify(store).wipe()
    }

    @Test
    fun `a wipe waits only seconds for an approval that never returns, which then writes nothing`() = feedTest {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        whenever(store.acquire(any(), any())).thenReturn(true)
        whenever(store.commitIf(any(), any(), any())).thenReturn(true)
        val owner = byteArrayOf(1)
        val handle = PaykitWalletStoreHandle(store)
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque())
        service.runWallet(wallet)
        service.openSigningWallet = PaykitSigningWallet(mock(), ALICE, 0, handle::revoke)
        val network = CompletableDeferred<Unit>()
        val approval = async {
            service.withSigner {
                assertTrue(handle.acquire("signer", owner))
                assertTrue(handle.commitIf("signer", owner, emptyList()))
                network.await()
                handle.commitIf("signer", owner, emptyList())
            }
        }
        runCurrent()
        val startedAt = testScheduler.currentTime

        service.wipe()

        val waited = (testScheduler.currentTime - startedAt).milliseconds
        assertEquals(PaykitSigningWallet.CLOSE_LIMIT, waited)
        inOrder(store) {
            verify(store).release("signer", owner)
            verify(store).wipe()
        }
        network.complete(Unit)
        assertFalse(approval.await())
        verify(store, times(1)).commitIf(any(), any(), any())
    }

    @Test
    fun `a Ring identity signs with the key ring shares, read each time, and not at all once ring is gone`() = test {
        stubRingIdentity()
        ringSigningWallet(mock())

        assertEquals("signed", sut.withSigner { "signed" })
        sut.withSigner { it.endGrants("/pub/app") }
        verifyBlocking(pubkyService) { endAppGrants("/pub/app", RING_KEY) }
        verifyBlocking(sharedPubkyClient, times(2)) { ringCredential(RING_PUBKY) }
        verifyBlocking(keychain, never()) { upsertString(any(), any()) }

        whenever(sharedPubkyClient.ringCredential(RING_PUBKY)).thenReturn(Result.failure(AppError("not installed")))
        assertFailsWith<PaykitWalletClosedError> { sut.withSigner { error("signed without a key") } }
    }

    @Test
    fun `an approval that finds another installation signs keeps that, and the installed app`() = test {
        stubRingIdentity()
        keepEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        ringSigningWallet(mock())
        assertFalse(sut.isManagedByRing())

        assertFailsWith<WalletException.NotSigner> { sut.withSigner<Unit> { throw WalletException.NotSigner() } }

        assertTrue(sut.isManagedByRing())
        assertFalse(sut.needsApproval(RING_PUBKY))
    }

    @Test
    fun `no signer is repaired where ring signs, nor while another phone goes on with the wallet`() = test {
        val host = mock<WalletHost>()
        stubRingIdentity()
        ringSigningWallet(host)
        assertFailsWith<WalletException.SignerRestoreRequired> { sut.repairSigner(sut.signingWallet()) }

        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        sut.onPaused(checkNotNull(sut.nativeWallet))
        assertFailsWith<WalletException.SignerRestoreRequired> { sut.repairSigner(sut.signingWallet()) }

        verifyBlocking(host, never()) { restoreOwnSigner(any(), any()) }
    }

    @Test
    fun `the id a wallet's signer goes by is kept for its own identity, and not once it closed`() = test {
        val wallet = PaykitSigningWallet(mock(), ALICE, 0) {}
        val identity = checkNotNull(PubkyPublicKeyFormat.toBytes(ALICE))

        sut.keepSignerId(wallet, byteArrayOf(7))
        assertContentEquals(byteArrayOf(7), walletBackup.load().signerId(identity))

        wallet.close()
        sut.keepSignerId(wallet, byteArrayOf(8))
        assertContentEquals(byteArrayOf(7), walletBackup.load().signerId(identity))
    }

    @Test
    fun `the id a wallet's signer goes by is not kept once a wipe began, unless that fails`() = test {
        val wallet = PaykitSigningWallet(mock(), ALICE, 0) {}
        val identity = checkNotNull(PubkyPublicKeyFormat.toBytes(ALICE))

        KeychainPaykitEnrollmentStateStore.beginWipe()
        sut.keepSignerId(wallet, byteArrayOf(7))
        assertNull(walletBackup.load().signerId(identity))

        wallet.onWipeFailed()
        sut.keepSignerId(wallet, byteArrayOf(7))
        assertContentEquals(byteArrayOf(7), walletBackup.load().signerId(identity))
    }

    @Test
    fun `paykit gets the key ring shares for a review, an approval and a resume, wiped after each`() = test {
        stubRingIdentity()
        val secrets = mutableListOf<ByteArray>()
        val keys = mutableListOf<String>()
        fun use(secret: ByteArray) {
            secrets += secret
            keys += secret.toHex()
        }
        val review = mock<ReviewedApp>()
        whenever { review.approve(any(), any()) }.doSuspendableAnswer {
            use(it.getArgument(0))
            AppApprovalOutcome.COMPLETED
        }
        val host = mock<WalletHost>()
        whenever { host.reviewApp(any(), eq("link")) }.doSuspendableAnswer {
            use(it.getArgument(0))
            review
        }
        whenever { host.resumeAppApprovals(any(), any()) }.doSuspendableAnswer {
            use(it.getArgument(0))
            ResumedAppApprovals(ByteArray(16), emptyList(), null)
        }
        ringSigningWallet(host)

        val reviewed = sut.withSigner { it.reviewApp("link") }
        assertEquals(AppApprovalOutcome.COMPLETED, sut.withSigner { it.approveApp(reviewed) })
        sut.withSigner { it.resumeAppApprovals() }

        assertEquals(List(3) { RING_KEY }, keys)
        assertTrue(secrets.all { secret -> secret.all { it == 0.toByte() } })
    }

    @Test
    fun `paykit gets the key ring shares to list and to disconnect an app`() = test {
        stubRingIdentity()
        val keys = mutableListOf<String>()
        val host = mock<WalletHost>()
        whenever { host.apps(any()) }.doSuspendableAnswer {
            keys += it.getArgument<ByteArray>(0).toHex()
            emptyList<AppSummaryView>()
        }
        whenever { host.revokeApp(any(), any()) }.doSuspendableAnswer {
            keys += it.getArgument<ByteArray>(0).toHex()
            RevokedApp(AppStandingView.Removed, "/pub/app")
        }
        ringSigningWallet(host)

        sut.withSigner { it.apps() }
        sut.withSigner { it.revokeApp(byteArrayOf(1)) }

        assertEquals(List(2) { RING_KEY }, keys)
    }

    @Test
    fun `the grant of an app is made with ring's key, and not once ring is gone`() = test {
        stubRingIdentity()
        val grants = sut.grantApprover(RING_KEY)
        grants.approveGrant("link", "shop.test", "caps")

        whenever(sharedPubkyClient.ringCredential(RING_PUBKY)).thenReturn(Result.failure(AppError("not installed")))
        assertFailsWith<GrantException.NotSent> { grants.approveGrant("link", "shop.test", "caps") }

        verifyBlocking(pubkyService, times(1)) { approveAppGrant(any(), any(), any(), any()) }
        verifyBlocking(pubkyService) { approveAppGrant("link", "shop.test", "caps", RING_KEY) }
    }

    @Test
    fun `a statement is signed only in its own wallet while that is open`() = test {
        val fields = listOf(byteArrayOf(1))
        val signed = SignedStatement(byteArrayOf(2), byteArrayOf(3))
        val wallet = PaykitSigningWallet(mock(), ALICE, 0) {}
        sut.openSigningWallet = wallet
        assertFailsWith<PaykitWalletClosedError> { wallet.signStatement("label", fields) }

        runningWallet { whenever(it.signStatement("label", fields)).thenReturn(signed) }
        assertSame(signed, wallet.signStatement("label", fields))

        sut.shutdown()
        sut.openSigningWallet = PaykitSigningWallet(mock(), BOB, 0) {}
        val next = runningWallet { whenever(it.signStatement("label", fields)).thenReturn(signed) }
        assertFailsWith<PaykitWalletClosedError> { wallet.signStatement("label", fields) }
        verifyBlocking(next, never()) { signStatement(any(), any()) }
    }

    @Test
    fun `a sign-out lets nothing more be signed, though its wallet still waits to close`() = test {
        // On the test's own thread, so the close is under way before the sign-out begins.
        val service = createSut(StandardTestDispatcher(testScheduler))
        val shutdown = CompletableDeferred<Unit>()
        runningWallet(service) { whenever(it.shutdown()).doSuspendableAnswer { shutdown.await() } }
        val closing = launch { service.shutdown() }
        runCurrent()
        val wallet = PaykitSigningWallet(mock(), ALICE, 0) {}
        service.openSigningWallet = wallet

        val signingOut = launch { service.signOut() }
        runCurrent()
        assertFailsWith<PaykitWalletClosedError> { wallet.run {} }

        shutdown.complete(Unit)
        joinAll(closing, signingOut)
    }

    @Test
    fun `a grant is made only for the identity that approved it`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY, "bb", null)
        val grants = sut.grantApprover(SECRET_KEY)

        grants.approveGrant("link", "shop.test", "caps")
        repeat(2) { assertFailsWith<GrantException.NotSent> { grants.approveGrant("link", "shop.test", "caps") } }

        verifyBlocking(pubkyService, times(1)) { approveAppGrant(any(), any(), any(), any()) }
        verifyBlocking(pubkyService) { approveAppGrant("link", "shop.test", "caps", SECRET_KEY) }
    }

    @Test
    fun `the feed waits for the receipt watch's start clear before its first pass`() = test {
        val released = CompletableDeferred<Unit>()
        whenever(publicEndpoints.watchReceipts(any())).doSuspendableAnswer {
            released.await()
            it.getArgument<() -> Unit>(0)()
            awaitCancellation()
        }

        val wallet = runningWallet()

        verifyBlocking(wallet, after(200).never()) { receive() }
        released.complete(Unit)
        verifyBlocking(wallet, timeout(1_000)) { receive() }
        sut.shutdown()
    }

    @Test
    fun `a wallet finishes its reconciliation after each read, and stays reconciled once paykit says so`() = test {
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { report() }
        val answers = ArrayDeque<() -> ReconciliationFinish>(
            listOf(
                { ReconciliationFinish.Later },
                { throw WalletException.RetryLater(mock<WalletFailure>()) },
                { throw WalletException.Recovery(mock<WalletFailure>()) },
                { ReconciliationFinish.Done(reconciliation()) },
                { ReconciliationFinish.Done(null) },
                { ReconciliationFinish.Later },
                { throw WalletException.RetryLater(mock<WalletFailure>()) },
            ),
        )
        whenever(wallet.finishReconciliation()).thenAnswer { answers.removeFirst()() }

        // What automatic payments go by, which ask Paykit nothing themselves.
        val states = List(7) {
            readOnce(wallet)
            sut.isReconciled(wallet)
        }

        assertEquals(List(3) { false } + List(4) { true }, states)
        assertFalse(sut.isReconciled(mock()))
        verifyBlocking(wallet, times(7)) { receive() }
        verifyBlocking(wallet, times(7)) { finishReconciliation() }
    }

    @Test
    fun `what a key that came late opened is reconciled, handled and sent like the rest`() = feedTest {
        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { report() }
        val paid = PaymentOutcome.Paid("a", "message")
        val finishes = ArrayDeque(
            listOf(
                ReconciliationFinish.Done(reconciliation()),
                ReconciliationFinish.Done(null),
                ReconciliationFinish.Done(null),
                ReconciliationFinish.Done(reconciliation().copy(resolved = listOf(paid))),
            ),
        )
        whenever(wallet.finishReconciliation())
            .thenAnswer { finishes.removeFirstOrNull() ?: ReconciliationFinish.Done(null) }
        val news = Channel<Unit>(Channel.CONFLATED)
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            news.receive()
            FeedWake.READY
        }
        val service = createSut(StandardTestDispatcher(testScheduler))
        service.runWallet(wallet)
        advanceTimeBy(5.seconds)
        verify(requests).onReconciled()
        clearInvocations(requests, storeBackups, wallet)

        news.send(Unit)
        advanceTimeBy(5.seconds)
        verifyBlocking(wallet) { finishReconciliation() }
        verify(requests, never()).onReconciled()
        verify(requests, never()).expireReads()
        verify(storeBackups, never()).onChanged()
        verifyBlocking(wallet, never()) { flush() }

        news.send(Unit)
        advanceTimeBy(5.seconds)
        verify(requests).onReconciled()
        verify(requests).expireReads()
        verifyBlocking(requests) { handleOutcomes(listOf(paid), wallet) }
        verify(storeBackups, atLeastOnce()).onChanged()
        verifyBlocking(wallet) { flush() }
        assertTrue(service.isReconciled(wallet))
    }

    @Test
    fun `a reconciliation that resolved nothing backs the store up too, unless nothing was restored`() = test {
        val (new, restored) = List(2) { mock<NativeWallet>().also { wallet -> stubReads(wallet) { report() } } }
        whenever(new.finishReconciliation()).thenReturn(ReconciliationFinish.Done(null))
        whenever(restored.finishReconciliation()).thenReturn(ReconciliationFinish.Done(reconciliation()))

        readOnce(new)
        verify(storeBackups, never()).onChanged()

        readOnce(restored)
        verify(storeBackups).onChanged()
    }

    @Test
    fun `a restored wallet reads again at once when it is reconciled, and any other waits for its feed`() = feedTest {
        for ((restored, reads) in listOf(reconciliation() to 2, null to 1)) {
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { report() }
            whenever(wallet.finishReconciliation())
                .thenReturn(ReconciliationFinish.Done(restored), ReconciliationFinish.Done(null))
            whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }

            val service = createSut(StandardTestDispatcher(testScheduler))
            service.runWallet(wallet)
            advanceTimeBy(1.seconds)

            verifyBlocking(wallet, times(reads)) { receive() }
            service.shutdown()
        }
    }

    @Test
    fun `a restored wallet reads on by itself, less and less often, until it is reconciled`() = feedTest {
        val wallet = mock<NativeWallet>()
        val readAt = mutableListOf<Long>()
        stubReads(wallet) {
            readAt += testScheduler.currentTime / 1_000
            report()
        }
        val answers = ArrayDeque<() -> ReconciliationFinish>(
            List(3) { { ReconciliationFinish.Later } } + { ReconciliationFinish.Done(reconciliation()) },
        )
        whenever(wallet.finishReconciliation())
            .thenAnswer { answers.removeFirstOrNull()?.invoke() ?: ReconciliationFinish.Done(null) }
        // A feed without news.
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            delay(it.getArgument<Int>(0).seconds)
            FeedWake.QUIET
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(100.seconds)

        assertEquals(listOf<Long>(0, 1, 3, 7, 7, 67), readAt)
    }

    @Test
    fun `a reconciliation that failed waits for the feed as usual`() = feedTest {
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { report() }
        whenever(wallet.finishReconciliation()).thenAnswer { throw WalletException.RetryLater(mock<WalletFailure>()) }
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            delay(it.getArgument<Int>(0).seconds)
            FeedWake.QUIET
        }

        createSut(StandardTestDispatcher(testScheduler)).runWallet(wallet)
        advanceTimeBy(59.seconds)

        verifyBlocking(wallet, times(1)) { receive() }
    }

    @Test
    fun `a wallet opened again finishes its reconciliation again, before its payments resume`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        for (wallet in List(2) { mock<NativeWallet>() }) {
            stubReads(wallet, ArrayDeque(listOf(report())))
            whenever(wallet.resumePayments()).thenReturn(emptyList())
            whenever(wallet.finishReconciliation()).thenReturn(ReconciliationFinish.Done(reconciliation()))
            // A payment made since the last open.
            paymentNews.update { it.begun().ended(isDecided = true) }
            service.runWallet(wallet)
            advanceTimeBy(5.seconds)

            inOrder(wallet) {
                verifyBlocking(wallet) { receive() }
                verifyBlocking(wallet) { finishReconciliation() }
                verifyBlocking(wallet) { resumePayments() }
            }
            service.shutdown()
        }
    }

    @Test
    fun `an account is lost once paykit says so after a read that stopped or failed, for either reason`() = feedTest {
        for (reason in AccountLossReason.entries) {
            val lost = AccountLoss("https://lost.example", 1uL, reason)
            for (read in listOf({ report(stopped = true) }, { throw refusal("dispatch_recovery_required") })) {
                accountLoss.reset()
                val wallet = mock<NativeWallet>()
                stubReads(wallet) { read() }
                whenever(wallet.accountLoss()).thenReturn(lost)
                val service = createSut(StandardTestDispatcher(testScheduler))

                service.runWallet(wallet)
                runCurrent()

                assertSame(lost, assertIs<PaykitAccountLoss.State.Lost>(accountLoss.state.value).loss)
                verifyBlocking(wallet, never()) { finishReconciliation() }
                assertFalse(service.isReconciled(wallet))
                service.shutdown()
            }
        }
    }

    @Test
    fun `the open wallet's app registers for push until the wallet closes`() = test {
        var isFollowed = false
        whenever(pushRegistration.follow(any())).doSuspendableAnswer {
            isFollowed = true
            try {
                awaitCancellation()
            } finally {
                isFollowed = false
            }
        }
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))

        service.runWallet(wallet)
        runCurrent()
        assertTrue(isFollowed)
        verify(pushRegistration).follow(wallet)
        service.shutdown()

        assertFalse(isFollowed)
        // The identity stays, so its requests go on waking the app.
        verify(pushRegistration, never()).unregister(any())
    }

    @Test
    fun `each read, also a wake's, tells whether the push registration went and none was made since`() = test {
        stubWakeEnrollment()
        val made = WalletEventData.Delivery(DeliveryEvent.PushRegistered(1uL))
        val removed = WalletEventData.Delivery(DeliveryEvent.PushRemoved)
        val reads = listOf(
            emptyList<WalletEventData>() to false,
            listOf(made, removed) to true,
            listOf(removed, made) to false,
            listOf(WalletEventData.Account(AccountEvent.AccountBack)) to true,
        )
        for ((events, isLost) in reads) {
            val report = report(generation = 2uL, events = events.map { WalletEvent(byteArrayOf(1), emptyList(), it) })
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { report }
            clearInvocations(pushRegistration)

            readOnce(wallet)
            sut.openForWake { wallet }

            verify(pushRegistration, times(2)).onFeedRead(2uL, isLost)
        }
    }

    @Test
    fun `every leaving ends the pushes before the wallet shuts down`() = test {
        val leavings = listOf<suspend (PaykitWalletService) -> Unit>(
            { it.closeForWipe(withdraws = true) },
            { it.close() },
            { it.signOut() },
            { it.wipe() },
        )
        for (leaving in leavings) {
            val service = createSut(testDispatcher)
            val wallet = installedWallet(service)

            leaving(service)

            val order = inOrder(pushRegistration, wallet)
            order.verify(pushRegistration).unregister(wallet)
            order.verify(wallet).shutdown()
        }
    }

    @Test
    fun `a leaving ends the pushes once the lists are sent, and waits only shortly for that`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        val steps = mutableListOf<String>()
        whenever(contactLists.withdrawAll(any())).doSuspendableAnswer {
            delay(1.seconds)
            steps += "lists"
        }
        whenever(publicEndpoints.withdraw(any())).doSuspendableAnswer { awaitCancellation() }
        whenever(pushRegistration.unregister(any())).doSuspendableAnswer {
            steps += "pushes"
            awaitCancellation()
        }
        service.runWallet(wallet)
        whenever(wallet.flush()).thenAnswer { steps += "sent" }
        val start = testScheduler.currentTime

        service.signOut()

        assertEquals(3.seconds.inWholeMilliseconds, testScheduler.currentTime - start)
        assertEquals(listOf("lists", "sent", "pushes"), steps)
        verify(wallet).shutdown()
    }

    @Test
    fun `a push relay that is silent or gone ends no read of the feed, and what follows each goes on`() = feedTest {
        val silent: suspend () -> Unit = { awaitCancellation() }
        val gone: suspend () -> Unit = { throw WalletException.RetryLater(failure("push_relay_unavailable")) }
        for (answer in listOf(silent, gone)) {
            clearInvocations(requests, automaticPayments)
            whenever(pushRegistration.follow(any())).doSuspendableAnswer { answer() }
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(List(3) { report() }))

            service.runWallet(wallet)
            advanceTimeBy(5.seconds)

            verify(pushRegistration).follow(wallet)
            verify(requests, times(3)).showRead(eq(wallet), any())
            verify(automaticPayments, times(3)).onListed(follows = true)
            service.shutdown()
        }
    }

    @Test
    fun `a push relay that fails holds up no leaving`() = test {
        val wallet = runningWallet()
        whenever(pushRegistration.unregister(any())).doSuspendableAnswer { throw WalletException.Closed() }

        sut.signOut()

        verify(publicEndpoints).withdraw(wallet)
        verify(wallet).shutdown()
    }

    @Test
    fun `a remembered push registration cannot reopen a wallet after sign-out`() = test {
        val service = createSut(testDispatcher)
        installedWallet(service, ownSession = null)
        var opened = false
        service.loadInstalled = {
            opened = true
            mock()
        }
        whenever(publicEndpoints.isTakenDown).thenReturn(true)
        whenever(pushRegistration.mayBeRegistered(any())).thenReturn(true)

        service.closeForWipe(withdraws = true)

        assertFalse(opened)
        verify(pushRegistration, never()).unregister(any())
    }

    @Test
    fun `with the public endpoints down a wallet still opens to end the pushes`() = test {
        val service = createSut(testDispatcher)
        val wallet = installedWallet(service)
        whenever(publicEndpoints.isTakenDown).thenReturn(true)
        whenever(pushRegistration.mayBeRegistered(any())).thenReturn(true)

        service.signOut()

        val order = inOrder(pushRegistration, wallet)
        order.verify(pushRegistration).unregister(wallet)
        order.verify(wallet).shutdown()
    }

    @Test
    fun `a loss found before shows as the wallet opens, and only a read ends one`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val read = CompletableDeferred<WalletReceiveReport>()
        stubReads(wallet) { read.await() }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)

        service.runIfCurrent(wallet, isCurrent = true)
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(ACCOUNT_LOSS), accountLoss.state.value)
        service.shutdown()

        whenever(wallet.accountLoss()).thenReturn(null)
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(ACCOUNT_LOSS), accountLoss.state.value)

        read.complete(report())
        runCurrent()
        assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
    }

    @Test
    fun `no loss shows for a wallet that a stop overtook as it opened, or that another phone goes on with`() =
        feedTest {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val overtaken = mock<NativeWallet>()
            val paused = pausedWallet()
            for (wallet in listOf(overtaken, paused)) whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)

            service.runIfCurrent(overtaken, isCurrent = false)
            assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)

            service.runIfCurrent(paused, isCurrent = true)
            runCurrent()
            assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
        }

    @Test
    fun `no account is lost on a healthy wallet, in an outage or where the feed waits for something else`() = feedTest {
        val healthy = suspend { report() }
        val outage = suspend { throw WalletException.RetryLater(failure("dispatch_unavailable")) }
        val pending = suspend { throw refusal("dispatch_recovery_required") }
        val stopped = suspend { report(stopped = true) }
        for (read in listOf(healthy, outage, pending, stopped)) {
            val wallet = mock<NativeWallet>()
            stubReads(wallet) { read() }
            whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
            val service = createSut(StandardTestDispatcher(testScheduler))

            service.runWallet(wallet)
            advanceTimeBy(5.minutes)

            assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
            service.shutdown()
        }
    }

    @Test
    fun `a phone another one took over from tells of no loss, as that one starts the account again`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { report(stopped = true) }
        whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)
        service.runWallet(wallet)
        runCurrent()
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(ACCOUNT_LOSS), accountLoss.state.value)

        whenever(wallet.paused()).thenReturn(WalletPause(1uL, 2uL))
        service.onPaused(wallet)
        runCurrent()

        assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
        assertFalse(service.startAccountAgain())
    }

    @Test
    fun `a loss is told of while the wallet is shut down, but not once it closed for good`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { report(stopped = true) }
        whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)
        service.runWallet(wallet)
        runCurrent()

        service.shutdown()
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(ACCOUNT_LOSS), accountLoss.state.value)

        // As when Pubky Ring removed Bitkit, or the user turned Paykit off.
        service.close()
        assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
        assertFalse(service.startAccountAgain())
    }

    @Test
    fun `a loss found again while the wallet is closed for good isn't told, unless the wallet goes on`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) { report(stopped = true).also { reads++ } }
        whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)
        service.runWallet(wallet)
        runCurrent()

        service.tearingDown {
            val before = reads
            advanceTimeBy(1.minutes)
            assertTrue(reads > before)
            assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
        }

        advanceTimeBy(1.minutes)
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(ACCOUNT_LOSS), accountLoss.state.value)
    }

    @Test
    fun `an account its server doesn't know is lost until a read works again, whatever fails meanwhile`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val reads = ArrayDeque<suspend () -> WalletReceiveReport>(
            listOf(
                { throw WalletException.Permanent(failure("dispatch_not_found")) },
                { throw WalletException.RetryLater(failure("transport")) },
                { report() },
            ),
        )
        stubReads(wallet) { reads.removeFirst()() }
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }

        service.runWallet(wallet)
        val states = List(3) {
            runCurrent()
            advanceTimeBy(if (it == 0) 1.seconds else 30.seconds)
            accountLoss.state.value
        }

        val lost = PaykitAccountLoss.State.Lost(null)
        assertEquals(listOf(lost, lost, PaykitAccountLoss.State.None), states)
    }

    @Test
    fun `the lists hear of a loss that a failed read tells, and of the read that finds the account as before`() =
        feedTest {
            stubStoreFiles()
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            var read: () -> WalletReceiveReport = { report(generation = 2uL) }
            stubReads(wallet) { read() }
            whenever(wallet.finishReconciliation())
                .thenReturn(ReconciliationFinish.Done(reconciliation()), ReconciliationFinish.Done(null))
            val news = Channel<Unit>(Channel.CONFLATED)
            whenever(wallet.feedWait(any())).doSuspendableAnswer {
                news.receive()
                FeedWake.READY
            }
            service.runWallet(wallet)
            advanceTimeBy(5.seconds)
            assertTrue(service.isReconciledSinceLoss(wallet))
            // The end of a send tells the lists too.
            whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }
            // Whether a request from before the loss can be paid as the lists are told to read it anew.
            val told = mutableListOf<Boolean>()
            doAnswer { told += service.isReconciledSinceLoss(wallet) }.whenever(requests).notifyChanged()

            read = { throw WalletException.Permanent(failure("dispatch_not_found")) }
            news.send(Unit)
            advanceTimeBy(1.seconds)
            assertEquals(listOf(false), told)
            assertFalse(service.isReconciled(wallet))

            read = { report(generation = 2uL) }
            service.onReturn()
            advanceTimeBy(1.seconds)
            assertEquals(listOf(false, true), told)
            assertTrue(service.isReconciled(wallet))
            verify(requests).onReconciled()
        }

    @Test
    fun `the lists hear of a loss once what was read before it is dropped`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        var isLost = false
        stubReads(wallet) { report(stopped = isLost) }
        whenever(wallet.accountLoss()).thenAnswer { ACCOUNT_LOSS.takeIf { isLost } }
        val news = Channel<Unit>(Channel.CONFLATED)
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            news.receive()
            FeedWake.READY
        }
        service.runWallet(wallet)
        advanceTimeBy(5.seconds)
        val steps = mutableListOf<String>()
        whenever(requests.onRead(any(), any())).thenAnswer {
            steps += "dropped"
            PaykitFeedReadEnd.INCOMPLETE
        }
        doAnswer {
            if (accountLoss.state.value != PaykitAccountLoss.State.None) steps += "told"
        }.whenever(requests).notifyChanged()

        isLost = true
        news.send(Unit)
        advanceTimeBy(1.seconds)

        assertEquals(listOf("dropped", "told"), steps.take(2))
    }

    @Test
    fun `where ring manages the pubky a lost account starts again there`() = feedTest {
        stubRingIdentity()
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { report(stopped = true) }
        whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)

        service.runWallet(wallet)
        runCurrent()

        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.InRing(ACCOUNT_LOSS), accountLoss.state.value)
        assertFalse(service.startAccountAgain())
    }

    @Test
    fun `an account made in bitkit that ring manages by now starts again there at once`() = feedTest {
        val host = mock<WalletHost>()
        val (service, _) = losingWallet(host) { report(stopped = true) }
        runCurrent()
        val shared = Result.success(persistentListOf(RING_PUBKY))
        val lost = PaykitAccountLoss.State.Lost(ACCOUNT_LOSS)
        val inRing = PaykitAccountLoss.State.InRing(ACCOUNT_LOSS)
        val answers = listOf(
            Triple(WalletException.NotSigner(), Result.success(persistentListOf<String>()), lost),
            Triple(WalletException.NotSigner(), shared, inRing),
            // Ring isn't on this phone any more.
            Triple(WalletException.NotSigner(), Result.failure(AppError("Ring provider unavailable")), lost),
            Triple(WalletException.NotSigner(), shared, inRing),
            Triple(null, shared, lost),
        )
        for ((periodicWork, ringPubkys, state) in answers) {
            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(ringPubkys)
            whenever(host.resumeAppApprovals(any(), any()))
                .thenReturn(ResumedAppApprovals(ByteArray(16), emptyList(), periodicWork))
            service.withSigner { it.resumeAppApprovals() }

            // The next read of the feed.
            advanceTimeBy(31.seconds)

            assertEquals(state, accountLoss.state.value, "$periodicWork")
        }
        verifyBlocking(host, never()) { startAccountAgain(any(), any(), any(), anyOrNull()) }
    }

    @Test
    fun `the return to the app reads a lost account at once, which ring may have started again`() = feedTest {
        stubRingIdentity()
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val reads = ArrayDeque(listOf(report(stopped = true), report(), report()))
        stubReads(wallet, reads)
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)
        service.runWallet(wallet)
        runCurrent()
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.InRing(ACCOUNT_LOSS), accountLoss.state.value)

        service.onReturn()
        runCurrent()
        assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)

        // While nothing is lost the feed waits for news as usual.
        service.onReturn()
        runCurrent()
        assertEquals(1, reads.size)
    }

    @Test
    fun `a started account is read at once, and nothing counts as reconciled before that is done anew`() = feedTest {
        val host = mock<WalletHost>()
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).thenReturn(NEW_SIGNER)
        val generations = ArrayDeque(listOf(1uL, 1uL, 2uL))
        val (service, wallet) = losingWallet(host) {
            val generation = generations.removeFirst()
            report(generation = generation, stopped = generations.size == 1)
        }
        advanceTimeBy(1.seconds)
        verifyBlocking(wallet, times(2)) { receive() }
        verifyBlocking(wallet, times(1)) { finishReconciliation() }
        assertFalse(service.isReconciled(wallet))
        var isReconciledAtRead: Boolean? = null
        whenever(wallet.finishReconciliation()).doSuspendableAnswer {
            isReconciledAtRead = service.isReconciled(wallet)
            ReconciliationFinish.Done(null)
        }

        enrolling { assertTrue(service.startAccountAgain()) }

        assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
        assertFalse(service.isReconciled(wallet))
        runCurrent()
        assertEquals(false, isReconciledAtRead)
        assertTrue(service.isReconciled(wallet))
        verifyBlocking(wallet, times(2)) { finishReconciliation() }
        verifyBlocking(host) { startAccountAgain(any(), eq(byteArrayOf(5)), any(), eq(ACCOUNT_LOSS)) }
        assertContentEquals(NEW_SIGNER.signerId, walletBackup.load().signerId(ALICE_BYTES))
    }

    @Test
    fun `a read from before the account started again reconciles nothing after it`() = feedTest {
        val host = mock<WalletHost>()
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).thenReturn(NEW_SIGNER)
        val before = CompletableDeferred<WalletReceiveReport>()
        val reads = ArrayDeque<suspend () -> WalletReceiveReport>(
            listOf({ report(stopped = true) }, { before.await() }, { awaitCancellation() }),
        )
        val (service, wallet) = losingWallet(host) { reads.removeFirst()() }
        advanceTimeBy(31.seconds)
        assertEquals(1, reads.size)

        enrolling { assertTrue(service.startAccountAgain()) }
        before.complete(report())
        runCurrent()

        assertTrue(reads.isEmpty())
        verifyBlocking(wallet, never()) { finishReconciliation() }
        assertFalse(service.isReconciled(wallet))
    }

    @Test
    fun `an account started again elsewhere is reconciled once with all its records, also before a later open`() =
        feedTest {
            stubStoreFiles()
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            val listed = CompletableDeferred<WalletReceiveReport>()
            val reads = ArrayDeque<suspend () -> WalletReceiveReport>(
                listOf(
                    { report(generation = 2uL, recordsUnlisted = "records_unlisted") },
                    { report(generation = 2uL, more = true) },
                    { listed.await() },
                ),
            )
            stubReads(wallet) { reads.removeFirstOrNull()?.invoke() ?: awaitCancellation() }
            val paid = PaymentOutcome.Paid("a", "message")
            val answer = CompletableDeferred<WalletReconciliation>()
            whenever(wallet.reconcile()).doSuspendableAnswer { answer.await() }

            service.runWallet(wallet)
            advanceTimeBy(5.seconds)
            // Paykit has nothing to finish here, though another app's records are still to come.
            assertTrue(reads.isEmpty())
            assertTrue(service.isReconciled(wallet))
            assertFalse(service.isReconciledSinceLoss(wallet))
            verifyBlocking(wallet, never()) { reconcile() }

            listed.complete(report(generation = 2uL))
            runCurrent()
            assertFalse(service.isReconciledSinceLoss(wallet))
            // The lists also reload for the changed store, which is before the user may pay.
            var isToldOnceReconciled = false
            doAnswer { isToldOnceReconciled = isToldOnceReconciled || service.isReconciledSinceLoss(wallet) }
                .whenever(requests).notifyChanged()
            answer.complete(reconciliation().copy(resolved = listOf(paid)))
            runCurrent()

            assertTrue(service.isReconciledSinceLoss(wallet))
            verifyBlocking(requests) { handleOutcomes(listOf(paid), wallet) }
            assertTrue(isToldOnceReconciled)
            verifyBlocking(wallet, times(1)) { reconcile() }
            service.shutdown()

            val later = mock<NativeWallet>()
            stubReads(later, ArrayDeque(listOf(report(generation = 2uL))))
            val next = createSut(StandardTestDispatcher(testScheduler))
            next.runWallet(later)
            assertFalse(next.isReconciledSinceLoss(later))
            advanceTimeBy(5.seconds)
            assertTrue(next.isReconciledSinceLoss(later))
            verifyBlocking(later, never()) { reconcile() }
            next.shutdown()

            // The server lost the account once more.
            val lostAgain = mock<NativeWallet>()
            stubReads(lostAgain, ArrayDeque(listOf(report(generation = 3uL))))
            whenever(lostAgain.reconcile()).doSuspendableAnswer { awaitCancellation() }
            val last = createSut(StandardTestDispatcher(testScheduler))
            last.runWallet(lostAgain)
            advanceTimeBy(5.seconds)
            assertFalse(last.isReconciledSinceLoss(lostAgain))
            verifyBlocking(lostAgain) { reconcile() }
        }

    @Test
    fun `an account that starts again while its reconciliation is kept isn't reconciled by that one`() = feedTest {
        stubStoreFiles()
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val isReading = CompletableDeferred<Unit>()
        val isKeeping = CompletableDeferred<Unit>()
        val reads = ArrayDeque<suspend () -> WalletReceiveReport>(
            listOf(
                { report(generation = 2uL) },
                {
                    isReading.complete(Unit)
                    isKeeping.await()
                    report(generation = 3uL)
                },
            ),
        )
        stubReads(wallet) { reads.removeFirstOrNull()?.invoke() ?: awaitCancellation() }
        val finishes = ArrayDeque(listOf(ReconciliationFinish.Done(null), ReconciliationFinish.Later))
        whenever(wallet.finishReconciliation()).thenAnswer { finishes.removeFirst() }
        whenever(wallet.reconcile()).doSuspendableAnswer {
            isReading.await()
            reconciliation()
        }
        whenever(store.writeFile(any())).thenAnswer {
            it.getArgument<() -> Unit>(0)()
            isKeeping.complete(Unit)
        }

        service.runWallet(wallet)
        advanceTimeBy(5.seconds)

        assertTrue(finishes.isEmpty())
        verifyBlocking(wallet) { reconcile() }
        assertFalse(service.isReconciled(wallet))
    }

    @Test
    fun `an app that takes over the store of a removed one is reconciled anew`() = feedTest {
        stubStoreFiles()
        // As it was kept before it named the app.
        File(folder.root, "account-loss-reconciled.json").writeText("\"2\"")
        val removed = byteArrayOf(1, 2)
        val reconciles = listOf(removed, removed, byteArrayOf(3, 4)).map { appId ->
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(listOf(report(generation = 2uL))))
            whenever(wallet.appId()).thenReturn(appId)
            var count = 0
            whenever(wallet.reconcile()).thenAnswer {
                count++
                reconciliation()
            }

            service.runWallet(wallet)
            advanceTimeBy(5.seconds)

            assertTrue(service.isReconciledSinceLoss(wallet))
            service.shutdown()
            count
        }

        assertEquals(listOf(1, 0, 1), reconciles)
    }

    @Test
    fun `a reconciliation since the loss that failed is made again after the next read`() = feedTest {
        stubStoreFiles()
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        var reads = 0
        stubReads(wallet) {
            reads++
            report(generation = 2uL)
        }
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            delay(it.getArgument<Int>(0).seconds)
            FeedWake.QUIET
        }
        val answers = ArrayDeque<() -> WalletReconciliation>(
            listOf({ throw WalletException.RetryLater(failure("transport")) }, { reconciliation() }),
        )
        whenever(wallet.reconcile()).thenAnswer { answers.removeFirst()() }

        service.runWallet(wallet)
        advanceTimeBy(5.seconds)
        assertFalse(service.isReconciledSinceLoss(wallet))
        verify(requests).onReconciled()
        assertEquals(1, reads)

        advanceTimeBy(1.minutes)
        assertTrue(service.isReconciledSinceLoss(wallet))
        // What couldn't be credited before is asked about again, with another read right away.
        verify(requests, times(2)).onReconciled()
        assertEquals(3, reads)

        advanceTimeBy(10.minutes)
        verifyBlocking(wallet, times(2)) { reconcile() }
    }

    @Test
    fun `what Paykit reconciled after the start itself, and an account never lost, need no other one`() = feedTest {
        stubStoreFiles()
        for ((generation, finish) in listOf(2uL to reconciliation(), 1uL to null)) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = mock<NativeWallet>()
            stubReads(wallet, ArrayDeque(List(2) { report(generation = generation) }))
            whenever(wallet.finishReconciliation()).thenReturn(ReconciliationFinish.Done(finish))

            service.runWallet(wallet)
            advanceTimeBy(5.seconds)

            assertTrue(service.isReconciled(wallet))
            assertEquals(finish != null, service.isReconciledSinceLoss(wallet))
            verifyBlocking(wallet, never()) { reconcile() }
            service.shutdown()
        }
    }

    @Test
    fun `an account another app started again is reconciled anew too`() = test {
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(1uL, 1uL, 2uL, 2uL).map { report(generation = it) }))
        val (done, later) = ReconciliationFinish.Done(null) to ReconciliationFinish.Later
        whenever(wallet.finishReconciliation()).thenReturn(done, done, later, done)

        val states = List(4) {
            readOnce(wallet)
            sut.isReconciled(wallet)
        }

        assertEquals(listOf(true, true, false, true), states)
    }

    @Test
    fun `the allowances hear in which generation the account is only once it was reconciled there`() = test {
        val wallet = mock<NativeWallet>()
        stubReads(wallet) { report(generation = 2uL) }
        whenever(wallet.finishReconciliation())
            .thenReturn(ReconciliationFinish.Later, ReconciliationFinish.Done(null))

        repeat(2) { readOnce(wallet) }

        inOrder(allowances) {
            verifyBlocking(allowances) { afterReceive(wallet, null) }
            verifyBlocking(allowances) { afterReceive(wallet, 2uL) }
        }
    }

    @Test
    fun `the allowances hear whether a read brought all there is`() = test {
        val wallet = mock<NativeWallet>()
        val unlisted = report(recordsUnlisted = "retry")
        stubReads(wallet, ArrayDeque(listOf(unlisted, report(stopped = true), report())))
        whenever(wallet.finishReconciliation()).thenReturn(ReconciliationFinish.Later)

        repeat(3) { readOnce(wallet) }

        inOrder(allowances) {
            verifyBlocking(allowances, times(2)) { afterReceive(wallet, null, isAtEnd = false) }
            verifyBlocking(allowances) { afterReceive(wallet, null, isAtEnd = true) }
        }
    }

    @Test
    fun `the allowances hear who was gone as a read began only once it brought all there is`() = test {
        val wallet = mock<NativeWallet>()
        val before = PaykitGoneContacts(mapOf(ALICE to 1L), proposals = 1L)
        var gone = before
        whenever(allowances.onReading()).thenAnswer { gone }
        stubReads(wallet) {
            // Noted while the feed is read, so this read can't tell.
            gone = PaykitGoneContacts(mapOf(ALICE to 1L, BOB to 2L), proposals = 2L)
            report()
        }
        whenever(wallet.finishReconciliation()).thenReturn(ReconciliationFinish.Later)
        val ends = ArrayDeque(PaykitFeedReadEnd.entries)
        whenever(requests.onRead(any(), any())).thenAnswer { ends.removeFirst() }

        repeat(ends.size) {
            gone = before
            readOnce(wallet)
        }

        verifyBlocking(allowances) { afterReceive(wallet, null, isAtEnd = true, gone = before) }
        verifyBlocking(allowances, times(PaykitFeedReadEnd.entries.size - 1)) {
            afterReceive(wallet, null, isAtEnd = true, gone = PaykitGoneContacts())
        }
    }

    @Test
    fun `a start whose end isn't known is made again only by the user, and then the same`() = feedTest {
        val host = mock<WalletHost>()
        val unknown = WalletException.OutcomeUnknown(failure("transport_no_answer"))
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer { throw unknown }
        var isStarted = false
        val (service, _) = losingWallet(host) { report(stopped = !isStarted) }
        runCurrent()

        enrolling { assertFailsWith<WalletException.OutcomeUnknown> { service.startAccountAgain() } }
        advanceTimeBy(1.hours)
        verifyBlocking(host, times(1)) { startAccountAgain(any(), any(), any(), anyOrNull()) }
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(ACCOUNT_LOSS), accountLoss.state.value)

        enrolling { assertFailsWith<WalletException.OutcomeUnknown> { service.startAccountAgain() } }
        verifyBlocking(host, times(2)) {
            startAccountAgain(any(), eq(byteArrayOf(5)), any(), eq(ACCOUNT_LOSS))
        }

        // It had begun after all, as the next read shows.
        isStarted = true
        advanceTimeBy(30.seconds)
        assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
        assertFalse(service.startAccountAgain())
    }

    @Test
    fun `a start runs once, to its end without its caller, and waits for the busy signer`() = feedTest {
        val host = mock<WalletHost>()
        val answer = CompletableDeferred<LocalSigner>()
        var calls = 0
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer {
            calls++
            if (calls == 1) throw WalletException.Storage(StorageException.InUse())
            answer.await()
        }
        val (service, _) = losingWallet(host) { report(stopped = true) }
        runCurrent()

        enrolling {
            val caller = launch { service.startAccountAgain() }
            advanceTimeBy(2.seconds)
            assertEquals(2, calls)
            assertFalse(service.startAccountAgain())
            caller.cancelAndJoin()
            // What the feed finds meanwhile ends no start.
            advanceTimeBy(1.minutes)
            assertIs<PaykitAccountLoss.State.Running>(accountLoss.state.value)

            answer.complete(NEW_SIGNER)
            runCurrent()
        }

        assertEquals(2, calls)
        assertContentEquals(NEW_SIGNER.signerId, walletBackup.load().signerId(ALICE_BYTES))
    }

    @Test
    fun `a start tells of no end once the sign-in ended or another phone went on, but does after a shutdown`() =
        feedTest {
            val ends = listOf<suspend (PaykitWalletService) -> Unit>(
                { it.signOut() },
                { it.tearingDown { it.wipe() } },
                { it.close() },
                // As the wallet stands still for the other phone.
                { accountLoss.reset() },
                // The next identity's server lost its account too.
                {
                    accountLoss.reset()
                    accountLoss.found(PaykitAccountLoss.State.Lost(null), accountLoss.version)
                },
            )
            val closed = Result.failure<LocalSigner>(WalletException.Closed())
            val started = Result.success(NEW_SIGNER)
            for ((index, end) in ends.withIndex()) {
                assertEquals(false, startCutShortBy(closed, end = end).getOrThrow(), "failed $index")
                assertEquals(false, startCutShortBy(started, end = end).getOrThrow(), "started $index")
            }

            assertIs<WalletException.Closed>(startCutShortBy(closed) { it.shutdown() }.exceptionOrNull())
            assertTrue(startCutShortBy(started) { it.shutdown() }.getOrThrow())
        }

    @Test
    fun `no start fails while another phone takes over or the wallet is being closed`() = feedTest {
        val ends = listOf<suspend (PaykitWalletService) -> Unit>(
            { it.onPaused(checkNotNull(it.nativeWallet)) },
            { it.close() },
            { it.signOut() },
            { service -> service.tearingDown { service.wipe() } },
        )
        for ((index, end) in ends.withIndex()) {
            accountLoss.reset()
            val reading = CompletableDeferred<Unit>()
            var reads = 0
            val (service, _) = losingWallet(mock()) {
                // What ends the feed waits for the read under way.
                if (++reads > 1) withContext(NonCancellable) { reading.await() }
                report(stopped = true)
            }
            runCurrent()
            assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(ACCOUNT_LOSS), accountLoss.state.value)
            val ending = try {
                service.onReturn()
                runCurrent()
                assertEquals(2, reads, "$index")

                launch(StandardTestDispatcher(testScheduler)) { end(service) }.also {
                    runCurrent()
                    assertFalse(service.startAccountAgain(), "$index")
                }
            } finally {
                // A read that never ends would keep the test from ending too.
                reading.complete(Unit)
            }
            ending.join()
            service.shutdown()
        }
    }

    @Test
    fun `a start that succeeds as another phone takes over tells of no end`() = feedTest {
        val host = mock<WalletHost>()
        val answer = CompletableDeferred<LocalSigner>()
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer { answer.await() }
        val reading = CompletableDeferred<Unit>()
        var reads = 0
        val (service, _) = losingWallet(host) {
            // The wallet stands still only after the read under way.
            if (++reads > 1) withContext(NonCancellable) { reading.await() }
            report(stopped = true)
        }
        runCurrent()
        try {
            enrolling {
                val start = async(StandardTestDispatcher(testScheduler)) { service.startAccountAgain() }
                runCurrent()
                service.onReturn()
                runCurrent()
                assertEquals(2, reads)
                service.onPaused(checkNotNull(service.nativeWallet))
                runCurrent()
                assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)

                answer.complete(NEW_SIGNER)
                assertFalse(start.await())
            }
        } finally {
            // A read that never ends would keep the test from ending too.
            reading.complete(Unit)
        }
        service.shutdown()
    }

    @Test
    fun `a start tells of no end once another pubky signed in`() = feedTest {
        val outcomes = listOf(Result.failure<LocalSigner>(WalletException.Closed()), Result.success(NEW_SIGNER))
        whenever(pubkyRepo.ensureDispatchSession(eq("cc"), any())).thenReturn(Result.failure(AppError("offline")))
        for (outcome in outcomes) {
            val answer = startCutShortBy(outcome, openedWith = SECRET_KEY) {
                whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("cc")
                whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn(BOB, 1))
                it.start(DISPATCH_ORIGIN)
            }
            assertEquals(false, answer.getOrThrow())
        }
    }

    @Test
    fun `a start that outlives its wallet leaves what the next one reconciled`() = feedTest {
        val host = mock<WalletHost>()
        val answer = CompletableDeferred<LocalSigner>()
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer { answer.await() }
        val (service, _) = losingWallet(host) { report(stopped = true) }
        runCurrent()
        enrolling {
            val start = async(StandardTestDispatcher(testScheduler)) { service.startAccountAgain() }
            runCurrent()
            assertIs<PaykitAccountLoss.State.Running>(accountLoss.state.value)
            service.close()
            val next = mock<NativeWallet>()
            stubReads(next, ArrayDeque(listOf(report())))
            service.runWallet(next)
            runCurrent()
            assertTrue(service.isReconciled(next))

            answer.complete(NEW_SIGNER)
            assertFalse(start.await())
            assertTrue(service.isReconciled(next))
        }
    }

    @Test
    fun `a start that was asked for before another identity signed in starts nothing for that one`() = feedTest {
        val starts = listOf<suspend (PaykitWalletService, PaykitSigningWallet) -> Unit>(
            { service, _ -> service.startAccountAgain() },
            { service, wallet -> service.finishAccountStart(wallet) },
        )
        whenever(pubkyService.publicKeyFromSecret("cc")).thenReturn(BOB)
        walletBackup.update { it.withSignerId(BOB_BYTES, byteArrayOf(6)) }
        for ((index, start) in starts.withIndex()) {
            accountLoss.reset()
            val (host, nextHost) = mock<WalletHost>() to mock<WalletHost>()
            for (each in listOf(host, nextHost)) {
                whenever(each.startAccountAgain(any(), any(), any(), anyOrNull())).thenReturn(NEW_SIGNER)
            }
            val (service, _) = losingWallet(host) { report(stopped = true) }
            runCurrent()
            val wallet = service.signingWallet()

            enrolling {
                val asked = async(start = CoroutineStart.UNDISPATCHED) { runCatching { start(service, wallet) } }
                assertIs<PaykitAccountLoss.State.Running>(accountLoss.state.value, "$index")
                // Before the start got its turn.
                wallet.close()
                whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("cc")
                service.openSigningWallet = PaykitSigningWallet(nextHost, BOB, 1) {}
                assertIs<PaykitWalletClosedError>(asked.await().exceptionOrNull(), "$index")
            }

            for (each in listOf(host, nextHost)) {
                verifyBlocking(each, never()) { startAccountAgain(any(), any(), any(), anyOrNull()) }
            }
            service.shutdown()
        }
    }

    @Test
    fun `a sign-out while a start still looks for the loss keeps that start from going out`() = feedTest {
        val host = mock<WalletHost>()
        val stopped = refusal("stopped")
        val found = CompletableDeferred<AccountStart>()
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer { throw stopped }
        whenever(host.surveyAccountStart(any(), any(), any())).doSuspendableAnswer { found.await() }
        val (service, _) = losingWallet(host) { report(stopped = true) }
        runCurrent()

        enrolling {
            val start = async(StandardTestDispatcher(testScheduler)) { service.startAccountAgain() }
            runCurrent()
            verifyBlocking(host) { surveyAccountStart(any(), any(), any()) }
            val ending = launch(StandardTestDispatcher(testScheduler)) { service.close() }
            runCurrent()
            found.complete(AccountStart(ACCOUNT_LOSS, cutOff = emptyList()))
            assertFalse(start.await())
            ending.join()
        }

        verifyBlocking(host, times(1)) { startAccountAgain(any(), any(), any(), anyOrNull()) }
    }

    /** What a start answers that ends as [outcome] after [end] began. */
    private suspend fun TestScope.startCutShortBy(
        outcome: Result<LocalSigner>,
        openedWith: String? = null,
        end: suspend (PaykitWalletService) -> Unit,
    ): Result<Boolean> {
        accountLoss.reset()
        val host = mock<WalletHost>()
        val answer = CompletableDeferred<LocalSigner>()
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer { answer.await() }
        val (service, _) = losingWallet(host, openedWith = openedWith) { report(stopped = true) }
        runCurrent()
        val result = CompletableDeferred<Result<Boolean>>()
        // After an earlier start the test's own dispatcher begins a launch only once the test waits.
        val dispatcher = StandardTestDispatcher(testScheduler)
        enrolling {
            launch(dispatcher) { result.complete(runCatching { service.startAccountAgain() }) }
            runCurrent()
            assertIs<PaykitAccountLoss.State.Running>(accountLoss.state.value)
            val ending = launch(dispatcher) { end(service) }
            runCurrent()
            answer.completeWith(outcome)
            ending.join()
            result.join()
        }
        service.shutdown()
        return result.await()
    }

    @Test
    fun `a signer that stopped has the user start the account again, while the wallet goes on`() = feedTest {
        val host = mock<WalletHost>()
        val stopped = refusal("stopped")
        whenever(host.reviewApp(any(), any())).doSuspendableAnswer { throw stopped }
        whenever(host.apps(any())).thenReturn(emptyList())
        whenever(host.startAccountAgain(any(), any(), any(), eq(null))).doSuspendableAnswer { throw stopped }
        whenever(host.surveyAccountStart(any(), eq(byteArrayOf(5)), any()))
            .thenReturn(AccountStart(ACCOUNT_LOSS, cutOff = emptyList()))
        whenever(host.startAccountAgain(any(), any(), any(), eq(ACCOUNT_LOSS))).thenReturn(NEW_SIGNER)
        val (service, wallet) = losingWallet(host) { report() }
        whenever(wallet.accountLoss()).thenReturn(null)
        val news = Channel<Unit>(Channel.CONFLATED)
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            news.receive()
            FeedWake.READY
        }
        runCurrent()
        val offered = PaykitAccountLoss.State.Lost(null)

        assertFailsWith<WalletException.Recovery> { service.withSigner { it.reviewApp("link") } }
        // The list of the apps is read from what the signer keeps here.
        service.withSigner { it.apps() }
        news.send(Unit)
        runCurrent()
        assertEquals<PaykitAccountLoss.State>(offered, accountLoss.offered.value)
        assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
        assertTrue(service.isReconciled(wallet))

        enrolling { assertTrue(service.startAccountAgain()) }
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)
        verifyBlocking(host) { startAccountAgain(any(), eq(byteArrayOf(5)), any(), eq(ACCOUNT_LOSS)) }

        // Its periodic work tells it too, and that it signs again. A failure without a connection tells nothing.
        val offline = WalletException.RetryLater(failure("transport"))
        val shown = listOf(null, stopped, offline, null, stopped, WalletException.NotSigner()).map { error ->
            whenever(host.resumeAppApprovals(any(), any()))
                .thenReturn(ResumedAppApprovals(ByteArray(16), emptyList(), error))
            service.withSigner { it.resumeAppApprovals() }
            accountLoss.offered.value
        }
        val none = PaykitAccountLoss.State.None
        assertEquals(listOf(none, offered, offered, none, offered, none), shown)
    }

    @Test
    fun `the wallet goes on as before when its stopped signer turns out to be managed elsewhere`() = feedTest {
        val host = mock<WalletHost>()
        val stopped = refusal("stopped")
        whenever(host.reviewApp(any(), any())).doSuspendableAnswer { throw stopped }
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer {
            throw WalletException.NotSigner()
        }
        val (service, wallet) = losingWallet(host) { report() }
        whenever(wallet.accountLoss()).thenReturn(null)
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        runCurrent()
        assertFailsWith<WalletException.Recovery> { service.withSigner { it.reviewApp("link") } }
        assertTrue(service.isReconciled(wallet))

        enrolling { assertFailsWith<WalletException.NotSigner> { service.startAccountAgain() } }

        // The feed isn't read again before this.
        assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)
        val inRing = PaykitAccountLoss.State.InRing(null, isRefused = true)
        assertEquals<PaykitAccountLoss.State>(inRing, accountLoss.offered.value)
        assertTrue(service.isReconciled(wallet))

        // That another app signs doesn't have this one sign again.
        val shown = listOf(WalletException.NotSigner(), stopped, null, stopped).map { error ->
            whenever(host.resumeAppApprovals(any(), any()))
                .thenReturn(ResumedAppApprovals(ByteArray(16), emptyList(), error))
            service.withSigner { it.resumeAppApprovals() }
            accountLoss.offered.value
        }
        val offered = PaykitAccountLoss.State.Lost(null)
        assertEquals(listOf(inRing, inRing, PaykitAccountLoss.State.None, offered), shown)
    }

    @Test
    fun `a start of the account that the app was closed in is offered again and finished by one tap`() = feedTest {
        val host = mock<WalletHost>()
        val (refused, unfinished) = WalletException.ApprovalRefused() to refusal("account_start_unfinished")
        whenever(host.reviewApp(any(), any())).doSuspendableAnswer { throw refused }
        val (service, wallet) = losingWallet(host) { report() }
        whenever(wallet.accountLoss()).thenReturn(null)
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        runCurrent()

        // No refusal that names no start says that the signer waits for it, as while it holds an alarm.
        assertFailsWith<WalletException.ApprovalRefused> { service.withSigner { it.reviewApp("link") } }
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)
        whenever(host.resumeAppApprovals(any(), any()))
            .thenReturn(ResumedAppApprovals(ByteArray(16), emptyList(), refused))
        service.withSigner { it.resumeAppApprovals() }
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)
        doSuspendableAnswer { throw refused }.whenever(host).resumeAppApprovals(any(), any())
        assertFailsWith<WalletException.ApprovalRefused> { service.withSigner { it.resumeAppApprovals() } }
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)

        var isFinished = false
        whenever(host.startAccountAgain(any(), any(), any(), eq(null))).doSuspendableAnswer {
            isFinished = true
            NEW_SIGNER
        }
        doSuspendableAnswer {
            if (!isFinished) throw unfinished
            ResumedAppApprovals(ByteArray(16), emptyList(), null)
        }.whenever(host).resumeAppApprovals(any(), any())
        assertFailsWith<WalletException.Recovery> { service.withSigner { it.resumeAppApprovals() } }
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(null), accountLoss.offered.value)
        assertEquals(PaykitAccountLoss.State.None, accountLoss.state.value)

        enrolling { assertTrue(service.startAccountAgain()) }
        service.withSigner { it.resumeAppApprovals() }
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)
        verifyBlocking(host) { startAccountAgain(any(), eq(byteArrayOf(5)), any(), eq(null)) }
        verifyBlocking(host, never()) { surveyAccountStart(any(), any(), any()) }
    }

    @Test
    fun `a start that a call found unfinished is finished without a loss, and only once`() = feedTest {
        val host = mock<WalletHost>()
        val unfinished = refusal("account_start_unfinished")
        whenever(host.reviewApp(any(), any())).doSuspendableAnswer { throw unfinished }
        var isStarted = false
        whenever(host.startAccountAgain(any(), any(), any(), eq(null))).doSuspendableAnswer {
            isStarted = true
            NEW_SIGNER
        }
        // The wallet tells of the loss that the start is for.
        val (service, _) = losingWallet(host) { report(stopped = !isStarted) }
        runCurrent()
        enrolling { service.finishAccountStart(service.signingWallet()) }
        verifyBlocking(host, times(1)) { startAccountAgain(any(), eq(byteArrayOf(5)), any(), eq(null)) }
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)

        assertFailsWith<WalletException.Recovery> { service.withSigner { it.reviewApp("link") } }
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(null), accountLoss.offered.value)
        enrolling { repeat(2) { service.finishAccountStart(service.signingWallet()) } }
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)
        verifyBlocking(host) { startAccountAgain(any(), eq(NEW_SIGNER.signerId), any(), eq(null)) }
        verifyBlocking(host, times(2)) { startAccountAgain(any(), any(), any(), anyOrNull()) }
    }

    @Test
    fun `an unfinished start that can't go on begins no other one without the user, who can start again`() = feedTest {
        val host = mock<WalletHost>()
        val (stopped, unfinished) = refusal("stopped") to refusal("account_start_unfinished")
        whenever(host.reviewApp(any(), any())).doSuspendableAnswer { throw unfinished }
        whenever(host.startAccountAgain(any(), any(), any(), eq(null))).doSuspendableAnswer { throw stopped }
        whenever(host.surveyAccountStart(any(), any(), any()))
            .thenReturn(AccountStart(ACCOUNT_LOSS, cutOff = emptyList()))
        whenever(host.startAccountAgain(any(), any(), any(), eq(ACCOUNT_LOSS))).thenReturn(NEW_SIGNER)
        val (service, wallet) = losingWallet(host) { report() }
        whenever(wallet.accountLoss()).thenReturn(null)
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        runCurrent()
        assertFailsWith<WalletException.Recovery> { service.withSigner { it.reviewApp("link") } }

        enrolling {
            val error = assertFailsWith<WalletException.Recovery> {
                service.finishAccountStart(service.signingWallet())
            }
            assertSame(stopped, error)
        }

        verifyBlocking(host, never()) { surveyAccountStart(any(), any(), any()) }
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(null), accountLoss.offered.value)
        enrolling { assertTrue(service.startAccountAgain()) }
        verifyBlocking(host) { startAccountAgain(any(), eq(byteArrayOf(5)), any(), eq(ACCOUNT_LOSS)) }
    }

    @Test
    fun `a phone that another one took over from offers no start for its own signer`() = feedTest {
        val host = mock<WalletHost>()
        val (service, wallet) = losingWallet(host) { report() }
        whenever(wallet.accountLoss()).thenReturn(null)
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        runCurrent()
        val stopped = ResumedAppApprovals(ByteArray(16), emptyList(), refusal("stopped"))
        whenever(host.resumeAppApprovals(any(), any())).thenReturn(stopped)
        service.withSigner { it.resumeAppApprovals() }
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(null), accountLoss.offered.value)

        service.onPaused(wallet)
        runCurrent()
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)

        // Its periodic work still runs at each return to the app.
        service.withSigner { it.resumeAppApprovals() }
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)
    }

    @Test
    fun `a takeover ends a start under way at once, and nothing starts until the user goes on here`() = feedTest {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        whenever(storeBackupStore.load(any()))
            .thenReturn(PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5)))
        val host = mock<WalletHost>()
        val answer = CompletableDeferred<LocalSigner>()
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer { answer.await() }
        val stopped = ResumedAppApprovals(ByteArray(16), emptyList(), refusal("stopped"))
        whenever(host.resumeAppApprovals(any(), any())).thenReturn(stopped)
        val (service, wallet) = losingWallet(host) { report() }
        whenever(wallet.accountLoss()).thenReturn(null)
        val waiting = CompletableDeferred<Unit>()
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            // The wallet stands still only after the call under way.
            withContext(NonCancellable) { waiting.await() }
            awaitCancellation()
        }
        runCurrent()
        service.withSigner { it.resumeAppApprovals() }
        val none = PaykitAccountLoss.State.None

        try {
            enrolling {
                val start = async(StandardTestDispatcher(testScheduler)) { service.startAccountAgain() }
                runCurrent()
                assertIs<PaykitAccountLoss.State.Running>(accountLoss.offered.value)

                service.onPaused(wallet)
                assertEquals(none, accountLoss.offered.value, "The sheet closes")
                answer.completeExceptionally(WalletException.RetryLater(failure("transport")))
                assertFalse(start.await())
                assertEquals(none, accountLoss.offered.value)
                assertFalse(service.startAccountAgain())
                verifyBlocking(host, times(1)) { startAccountAgain(any(), any(), any(), anyOrNull()) }
            }
        } finally {
            // A call that never ends would keep the test from ending too.
            waiting.complete(Unit)
        }
        runCurrent()

        val taken = service.useThisPhone {
            service.openSigningWallet = PaykitSigningWallet(host, ALICE, 0) {}
            service.runIfCurrent(mock<NativeWallet>().also { stubReads(it, ArrayDeque()) }, isCurrent = true)
        }
        assertTrue(taken.isSuccess)
        service.withSigner { it.resumeAppApprovals() }
        assertEquals<PaykitAccountLoss.State>(PaykitAccountLoss.State.Lost(null), accountLoss.offered.value)
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).thenReturn(NEW_SIGNER)
        enrolling { assertTrue(service.startAccountAgain()) }
        assertEquals(none, accountLoss.offered.value)
    }

    @Test
    fun `a takeover while a start still looks for the loss keeps that start from going out`() = feedTest {
        val host = mock<WalletHost>()
        val stopped = refusal("stopped")
        val found = CompletableDeferred<AccountStart>()
        whenever(host.apps(any())).doSuspendableAnswer { throw stopped }
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer { throw stopped }
        whenever(host.surveyAccountStart(any(), any(), any())).doSuspendableAnswer { found.await() }
        val (service, wallet) = losingWallet(host) { report() }
        whenever(wallet.accountLoss()).thenReturn(null)
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        runCurrent()
        assertFailsWith<WalletException.Recovery> { service.withSigner { it.apps() } }

        enrolling {
            val start = async(StandardTestDispatcher(testScheduler)) { service.startAccountAgain() }
            runCurrent()
            verifyBlocking(host) { surveyAccountStart(any(), any(), any()) }
            service.onPaused(wallet)
            found.complete(AccountStart(ACCOUNT_LOSS, cutOff = emptyList()))
            assertFalse(start.await())
        }

        verifyBlocking(host, times(1)) { startAccountAgain(any(), any(), any(), anyOrNull()) }
        assertEquals(PaykitAccountLoss.State.None, accountLoss.offered.value)
    }

    @Test
    fun `an account that another installation signs for, or whose signer id is gone, isn't started here`() = feedTest {
        val host = mock<WalletHost>()
        whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).doSuspendableAnswer {
            throw WalletException.NotSigner()
        }
        val (service, _) = losingWallet(host) { report(stopped = true) }
        runCurrent()
        enrolling { assertFailsWith<WalletException.NotSigner> { service.startAccountAgain() } }
        advanceTimeBy(1.minutes)
        val refused = PaykitAccountLoss.State.InRing(ACCOUNT_LOSS, isRefused = true)
        assertEquals<PaykitAccountLoss.State>(refused, accountLoss.state.value)
        service.shutdown()

        accountLoss.reset()
        walletBackup.update { PaykitWalletBackup() }
        val idless = mock<WalletHost>()
        val (other, _) = losingWallet(idless, signerId = null) { report(stopped = true) }
        runCurrent()
        enrolling { assertFailsWith<WalletException.SignerRestoreRequired> { other.startAccountAgain() } }
        assertEquals<PaykitAccountLoss.State>(refused, accountLoss.state.value)
        verifyBlocking(idless, never()) { startAccountAgain(any(), any(), any(), anyOrNull()) }
    }

    @Test
    fun `a payment under way when the account was lost is only looked up after the start, never sent again`() =
        feedTest {
            val journal = PaykitMethodJournal(
                PaykitJsonFile(File(folder.root, "attempts.json"), ListSerializer(PaykitMethodAttempt.serializer())) {
                    emptyList()
                },
            )
            whenever(requests.journal).thenReturn(journal)
            whenever<suspend () -> Boolean>(requests.isUsdtEnabled).thenReturn { false }
            whenever(rails.isNodeRunning()).thenReturn(true)
            whenever(rails.stagedPlan()).thenReturn(spendingPlan())
            whenever(rails.paymentHash("bolt11")).thenReturn("aa".repeat(32))
            var sends = 0
            whenever(rails.payLightning(any(), any(), anyOrNull(), any(), any(), any())).doSuspendableAnswer {
                it.getArgument<(PaykitLightningSubmission) -> Unit>(BEFORE_SUBMIT)(
                    PaykitLightningSubmission(LightningRail.Ldk),
                )
                sends += 1
            }
            whenever(rails.lightningPayment(any(), any())).thenReturn(
                PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
            )
            val payment = MethodPayment(
                BOB_BYTES,
                ALICE_BYTES,
                PaykitBitcoin.LIGHTNING_BOLT11,
                "bolt11",
                PaykitBitcoin.amount(1_000uL),
                "first",
                null,
                userStarted = true,
            )
            val host = mock<WalletHost>()
            whenever(host.startAccountAgain(any(), any(), any(), anyOrNull())).thenReturn(NEW_SIGNER)
            val (service, wallet) = losingWallet(host) {
                report(stopped = accountLoss.version == 0, generation = accountLoss.version.toULong())
            }
            val method = service.paymentMethod()
            val asked = mutableListOf<MethodOutcome?>()
            // Paykit repeats the call of an attempt it doesn't know the end of, and asks for it.
            whenever(wallet.finishReconciliation()).doSuspendableAnswer {
                asked += method.pay(payment)
                asked += method.payment("first")
                ReconciliationFinish.Done(null)
            }
            assertEquals(MethodOutcome.Pending, method.pay(payment))
            runCurrent()
            assertTrue(asked.isEmpty())

            enrolling { service.startAccountAgain() }
            runCurrent()

            assertEquals(List<MethodOutcome?>(2) { MethodOutcome.Pending }, asked)
            assertEquals(1, sends)
        }

    /** A running service whose signing wallet calls [host] and whose wallet lost its account once a read stops. */
    private suspend fun TestScope.losingWallet(
        host: WalletHost,
        signerId: ByteArray? = byteArrayOf(5),
        openedWith: String? = null,
        read: suspend () -> WalletReceiveReport,
    ): Pair<PaykitWalletService, NativeWallet> {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        signerId?.let { id -> walletBackup.update { it.withSignerId(ALICE_BYTES, id) } }
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, read)
        whenever(wallet.accountLoss()).thenReturn(ACCOUNT_LOSS)
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            yield()
            // Nothing more comes in once the account started again.
            if (accountLoss.version == 0) FeedWake.READY else awaitCancellation()
        }
        service.openSigningWallet = PaykitSigningWallet(host, ALICE, 0) {}
        if (openedWith == null) {
            service.runWallet(wallet)
        } else {
            service.runIfCurrent(wallet, isCurrent = true, openedWith = openedWith)
        }
        return service to wallet
    }

    private fun stubStoreFiles() {
        whenever(store.file(any())).thenAnswer { File(folder.root, it.getArgument<String>(0)) }
        whenever(store.writeFile(any())).thenAnswer { it.getArgument<() -> Unit>(0)() }
    }

    /** Runs [block] where Paykit's enrollment, which the signer's calls are made next to, can be created. */
    private suspend fun enrolling(block: suspend () -> Unit) =
        mockConstruction(WalletEnrollment::class.java).use { block() }

    @Test
    fun `each feed read tells the store's backup where it ended`() = test {
        val wallet = mock<NativeWallet>()
        val report = report()
        stubReads(wallet) { report }

        readOnce(wallet)

        verifyBlocking(storeBackups) { onRead(wallet, report) }
    }

    @Test
    fun `a wallet paused at its open pays, sends, backs up and withdraws nothing`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = pausedWallet()

        service.runIfCurrent(wallet, isCurrent = true)
        advanceTimeBy(2.minutes)

        assertTrue(service.isPaused.value)
        assertSame(wallet, service.nativeWallet)
        assertNull(service.payingWallet)
        verifyStandsStill(wallet)
        verifyBlocking(wallet, never()) { receive() }
        // What it held stays on the screens, read again now that nothing changes it any more.
        verify(requests, atLeastOnce()).notifyChanged()
        verifyBlocking(allowances) { refresh() }
        verify(reminders).removeAll()
        // The contacts' lists lead to this phone, so each contact gets a new one when it goes on.
        verify(contactLists).forgetAll()
    }

    @Test
    fun `the read that finds the wallet taken over is the last one, and what it brought goes nowhere`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = pausedWallet()
        whenever(wallet.paused()).thenReturn(null, WalletPause(1uL, 2uL))
        val taken = WalletEvent(byteArrayOf(9), emptyList(), takenOver())
        val report = report(events = listOf(taken))
        stubReads(wallet, ArrayDeque(listOf(report, report())))
        whenever(wallet.unacknowledgedEvents()).thenReturn(listOf(taken))
        whenever(requestNotifications.clearInsufficientBalance()).thenThrow(IllegalStateException("no manager"))

        service.runIfCurrent(wallet, isCurrent = true)
        advanceTimeBy(2.minutes)

        assertTrue(service.isPaused.value)
        verifyBlocking(wallet, times(1)) { receive() }
        verifyStandsStill(wallet)
        verify(requestNotifications).clearInsufficientBalance()
        verify(contactLists).forgetAll()
        verifyBlocking(wallet) { acknowledgeEvents(byteArrayOf(9)) }
    }

    @Test
    fun `the phone that goes on hears of the other one and says nothing`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val taken = WalletEvent(byteArrayOf(9), emptyList(), takenOver())
        val report = report(events = listOf(taken))
        stubReads(wallet, ArrayDeque(listOf(report)))
        whenever(wallet.unacknowledgedEvents()).thenReturn(listOf(taken))

        service.runIfCurrent(wallet, isCurrent = true)
        advanceTimeBy(1.seconds)

        assertFalse(service.isPaused.value)
        assertSame(wallet, service.payingWallet)
        verifyBlocking(wallet) { acknowledgeEvents(byteArrayOf(9)) }
        verifyBlocking(wallet, atLeastOnce()) { flush() }
        verifyBlocking(storeBackups) { onRead(wallet, report) }
        verify(contactLists, never()).forgetAll()
        service.shutdown()
    }

    @Test
    fun `a read refused as paused ends the reads`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = pausedWallet()
        whenever(wallet.paused()).thenReturn(null)
        whenever(wallet.receive()).thenAnswer { throw refusal("paused") }

        service.runIfCurrent(wallet, isCurrent = true)
        advanceTimeBy(5.minutes)

        try {
            assertTrue(service.isPaused.value)
            verifyBlocking(wallet, times(1)) { receive() }
            verifyStandsStill(wallet)
        } finally {
            // Reads that go on would never let the test end.
            service.shutdown()
        }
    }

    @Test
    fun `a payment refused as paused stops a wallet that waits for its feed at once`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.feedWait(any())).doSuspendableAnswer { awaitCancellation() }
        service.runIfCurrent(wallet, isCurrent = true)
        advanceTimeBy(1.seconds)

        service.onPaused(wallet)
        advanceTimeBy(5.minutes)

        assertTrue(service.isPaused.value)
        verifyBlocking(wallet, times(1)) { receive() }
        verify(contactLists).forgetAll()
        // So a store that can't be read later is known to be the other phone's to go on with.
        verify(storeBackups).forgetSent()
    }

    @Test
    fun `a wallet replaced meanwhile doesn't pause the one that is open now`() = feedTest {
        val service = createSut(testDispatcher)
        val replaced = mock<NativeWallet>()
        val open = mock<NativeWallet>()
        service.runWallet(replaced)
        service.runWallet(open)

        service.onPaused(replaced)
        assertFalse(service.isPaused.value)

        service.onPaused(open)
        assertTrue(service.isPaused.value)
    }

    @Test
    fun `once a screen told of a pause, the open wallet says whether it is the one that stands still`() = feedTest {
        val service = createSut(testDispatcher)
        val wallet = mock<NativeWallet>()
        service.onPauseTold()
        assertFalse(service.isPaused.value)

        service.runWallet(wallet)
        service.onPauseTold()
        assertFalse(service.isPaused.value)

        whenever(wallet.paused()).thenReturn(WalletPause(1uL, 2uL))
        service.onPauseTold()
        assertTrue(service.isPaused.value)
        assertSame(wallet, service.nativeWallet)
    }

    @Test
    fun `no teardown of a paused wallet takes anything back, as it is the other phone's`() = feedTest {
        for ((name, teardown) in teardowns()) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = pausedWallet()
            stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
            service.runIfCurrent(wallet, isCurrent = true)
            runCurrent()

            teardown(service)

            verifyBlocking(wallet, never().description(name)) {
                queueLists(argThat { any { it is ListCall.Withdraw } })
            }
            service.shutdown()
        }
        verifyBlocking(publicEndpoints, never()) { withdraw(any()) }
        verifyBlocking(contactLists, never()) { withdrawAll(any()) }
        verifyBlocking(storeBackups, never()) { remove(any(), any()) }
        verify(publicEndpoints, times(teardowns().size)).forgetOffer()
    }

    @Test
    fun `with no wallet open a teardown finds the installed one paused and takes nothing back`() = test {
        for ((name, teardown) in teardowns()) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = installedWallet(service)
            whenever(wallet.paused()).thenReturn(WalletPause(1uL, 2uL))

            teardown(service)

            verifyBlocking(wallet, atLeastOnce().description(name)) { shutdown() }
            verifyBlocking(wallet, never().description(name)) { leaveDispatch(any()) }
        }
        verifyBlocking(publicEndpoints, never()) { withdraw(any()) }
        verifyBlocking(storeBackups, never()) { remove(any(), any()) }
    }

    @Test
    fun `a profile deletion that only finds the pause while it withdraws leaves the other phone's backup`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        service.runIfCurrent(wallet, isCurrent = true)
        advanceTimeBy(1.seconds)
        whenever(publicEndpoints.withdraw(wallet)).doSuspendableAnswer {
            doReturn(WalletPause(1uL, 2uL)).whenever(wallet).paused()
            throw refusal("paused")
        }

        service.leave(ALICE)

        verifyBlocking(wallet) { shutdown() }
        verifyBlocking(wallet, never()) { leaveDispatch(any()) }
        verifyBlocking(storeBackups, never()) { remove(any(), any()) }
    }

    @Test
    fun `a profile deletion that can't learn of a pause in time leaves the backup another phone may need`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        service.runIfCurrent(wallet, isCurrent = true)
        advanceTimeBy(1.seconds)
        whenever(wallet.paused()).doSuspendableAnswer {
            delay(90.seconds)
            null
        }
        whenever(wallet.leaveDispatch(any())).thenReturn(LeaveOutcome.LEFT)

        service.leave(ALICE)

        verifyBlocking(wallet) { leaveDispatch(any()) }
        verifyBlocking(storeBackups, never()) { remove(any(), any()) }
    }

    @Test
    fun `a pause that refuses the withdrawal of a profile deletion is known from then on`() = feedTest {
        val refused = refusal("paused")
        for (isOpen in listOf(true, false)) {
            val service = createSut(testDispatcher)
            val wallet = if (isOpen) runningWallet(service) else installedWallet(service)
            whenever { publicEndpoints.withdraw(wallet) }.thenAnswer { throw refused }
            assertFalse(service.isPaused.value)

            assertFailsWith<WalletException.Recovery>("Open: $isOpen") { service.withdrawPublicEndpoints() }

            assertTrue(service.isPaused.value, "Open: $isOpen")
        }
    }

    @Test
    fun `a pause the wallet knows of once its withdrawal failed otherwise is known too`() = feedTest {
        val offline = WalletException.RetryLater(failure("transport"))
        val service = createSut(testDispatcher)
        var pause: WalletPause? = null
        val wallet = runningWallet(service) { whenever(it.paused()).thenAnswer { pause } }
        whenever(publicEndpoints.withdraw(wallet)).thenAnswer {
            pause = WalletPause(1uL, 2uL)
            throw offline
        }

        assertFailsWith<WalletException.RetryLater> { service.withdrawPublicEndpoints() }

        assertTrue(service.isPaused.value)
    }

    @Test
    fun `with paykit switched off a pause stops the withdrawal of a profile deletion as well`() = feedTest {
        isPaykitSwitchOn.value = false
        val refused = refusal("paused")

        val told = createSut(testDispatcher)
        val pausedWallet = installedWallet(told)
        whenever(pausedWallet.paused()).thenReturn(WalletPause(1uL, 2uL))
        told.withdrawPublicEndpoints()
        assertTrue(told.isPaused.value, "The store knows of it already")
        verifyBlocking(publicEndpoints, never()) { withdraw(any()) }

        val finding = createSut(testDispatcher)
        val wallet = installedWallet(finding)
        whenever { publicEndpoints.withdraw(wallet) }.thenAnswer { throw refused }
        assertFailsWith<WalletException.Recovery> { finding.withdrawPublicEndpoints() }
        assertTrue(finding.isPaused.value, "Only the withdrawal finds it")
    }

    @Test
    fun `the pause stays while the wallet is closed and ends with the sign-in`() = feedTest {
        val signIn = PubkySignIn(ALICE, 1)
        var current: PubkySignIn? = null
        whenever(pubkyRepo.currentSignIn()).thenAnswer { current }
        // As when Pubky Ring removed Bitkit, or the user leaves.
        val ends = listOf<suspend (PaykitWalletService) -> Unit>(
            {
                current = null
                it.close()
            },
            { it.signOut() },
            { it.wipe() },
            { it.leave(ALICE) },
        )
        for ((index, end) in ends.withIndex()) {
            current = signIn
            val service = createSut(StandardTestDispatcher(testScheduler))
            service.runIfCurrent(pausedWallet(), isCurrent = true)

            service.shutdown()
            assertTrue(service.isPaused.value, "$index")

            end(service)
            assertFalse(service.isPaused.value, "$index")
        }
    }

    @Test
    fun `switching paykit off keeps a known pause, also while the session is awaited`() = feedTest {
        val signIns = listOf(PubkySignIn(ALICE, 1), null)
        for (signIn in signIns) {
            whenever(pubkyRepo.currentSignIn()).thenReturn(signIn)
            awaitsSession.value = signIn == null
            val service = createSut(StandardTestDispatcher(testScheduler))
            service.runIfCurrent(pausedWallet(), isCurrent = true)
            isPaykitSwitchOn.value = false

            service.close()

            assertNull(service.nativeWallet)
            assertTrue(service.isPaused.value, "$signIn")
            isPaykitSwitchOn.value = true
        }
    }

    @Test
    fun `an identity that signs in while the wallet of the one before still closes isn't paused`() = feedTest {
        var current: PubkySignIn? = null
        whenever(pubkyRepo.currentSignIn()).thenAnswer { current }
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = pausedWallet()
        service.runIfCurrent(wallet, isCurrent = true)
        val closed = CompletableDeferred<Unit>()
        whenever(wallet.shutdown()).doSuspendableAnswer { closed.await() }

        val close = launch { service.close() }
        runCurrent()
        current = PubkySignIn(BOB, 2)
        closed.complete(Unit)
        close.join()

        assertFalse(service.isPaused.value)
    }

    @Test
    fun `a wake of a paused wallet tells of no request`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = report()
        whenever(wallet.receive()).thenReturn(report)
        val open = request(BOB_BYTES, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open))
        whenever(wallet.paused()).thenReturn(WalletPause(1uL, 2uL))

        assertNull(sut.openForWake { wallet })

        verifyBlocking(wallet) { shutdown() }
    }

    @Test
    fun `a wake whose read ends because another phone goes on finds the pause, so nobody tries again`() = test {
        stubWakeEnrollment()
        val stopped = report(stopped = true)
        val reads = listOf<Triple<WalletPause?, Boolean, () -> WalletReceiveReport>>(
            Triple(WalletPause(1uL, 2uL), true, { stopped }),
            Triple(null, true, { throw refusal("paused") }),
            // One that only ended early is tried again.
            Triple(null, false, { stopped }),
        )
        for ((pause, isPaused, read) in reads) {
            val service = createSut(testDispatcher)
            val wallet = mock<NativeWallet>()
            whenever(wallet.paused()).thenReturn(pause)
            whenever(wallet.receive()).thenAnswer { read() }

            assertNull(service.openForWake { wallet })

            assertEquals(isPaused, service.isPaused.value)
            verifyBlocking(wallet, never()) { requests() }
        }
    }

    @Test
    fun `a wake that finds the pause after its read leaves the reminders`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = report()
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(wallet.requests()).thenAnswer { throw refusal("paused") }

        assertNull(sut.openForWake { wallet })

        assertTrue(sut.isPaused.value)
        verifyBlocking(wallet, never()) { recurringRequests() }
    }

    @Test
    fun `going on here without a newer backup of this app fails and leaves the wallet open and paused`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = pausedWallet()
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        val another = PaykitStoreCopy(byteArrayOf(3), 1uL, 2uL, byteArrayOf(5))

        for (copy in listOf(null, another)) {
            whenever(storeBackupStore.load(any())).thenReturn(copy)
            assertTrue(service.useThisPhone().isFailure)
        }
        whenever(storeBackupStore.load(any())).thenAnswer { throw AppError("offline") }
        assertTrue(service.useThisPhone().isFailure)

        verifyBlocking(storeBackupStore, times(3)) { load(ALICE_BYTES) }
        verifyBlocking(wallet, never()) { shutdown() }
        assertSame(wallet, service.nativeWallet)
        assertTrue(service.isPaused.value)
    }

    @Test
    fun `going on here opens the wallet from the other phone's backup, or as it was when that fails`() = feedTest {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val copy = PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5))
        whenever(storeBackupStore.load(any())).thenReturn(copy)
        for (isRestored in listOf(true, false)) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            service.runIfCurrent(pausedWallet(), isCurrent = true)
            val opened = if (isRestored) mock<NativeWallet>() else pausedWallet()
            val starts = mutableListOf<Pair<PaykitStoreCopy?, Boolean>>()

            val result = service.useThisPhone {
                // The open takes both: the backup, and the one restore of the signer, which the other phone has.
                starts += service.takenBack?.copy to service.mayRestoreSigner { true }
                if (isRestored || starts.size == 2) service.runIfCurrent(opened, isCurrent = true)
            }
            val shown = service.nativeWallet
            service.shutdown()

            assertEquals(isRestored, result.isSuccess)
            assertSame(opened, shown)
            assertEquals(listOfNotNull(copy to true, (null to false).takeUnless { isRestored }), starts)
        }
    }

    @Test
    fun `going on here is off once the wallet it was asked for changed while the backup loaded`() = feedTest {
        val marker = PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE)
        val another = PaykitEnrollmentState("01", "01", "01", "0102", PaykitEnrollmentState.SCOPES, BOB)
        val copy = PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5))
        val changes = listOf<Pair<String, suspend (PaykitWalletService) -> Unit>>(
            "Another sign-in" to {
                it.signOut()
                it.runIfCurrent(pausedWallet(), isCurrent = true)
            },
            "Another enrollment" to { stubEnrollment(another) },
            "No pause any more" to {
                it.shutdown()
                val wallet = mock<NativeWallet>()
                stubReads(wallet, ArrayDeque(listOf(report())))
                it.runIfCurrent(wallet, isCurrent = true)
            },
        )
        for ((name, change) in changes) {
            stubEnrollment(marker)
            val service = createSut(StandardTestDispatcher(testScheduler))
            service.runIfCurrent(pausedWallet(), isCurrent = true)
            val loaded = CompletableDeferred<PaykitStoreCopy?>()
            whenever(storeBackupStore.load(any())).doSuspendableAnswer { loaded.await() }
            clearInvocations(storeBackupStore)
            var starts = 0
            // At once, so that it has asked for the backup before the change.
            val goingOn = async(start = CoroutineStart.UNDISPATCHED) { service.useThisPhone { starts++ } }
            runCurrent()
            verifyBlocking(storeBackupStore, times(1).description(name)) { load(ALICE_BYTES) }
            change(service)
            runCurrent()
            val wallet = checkNotNull(service.nativeWallet)

            loaded.complete(copy)

            assertTrue(goingOn.await().isFailure, name)
            assertSame(wallet, service.nativeWallet, name)
            verifyBlocking(wallet, never().description(name)) { shutdown() }
            assertEquals(0, starts, name)
            assertNull(service.takenBack, name)
            service.shutdown()
        }
    }

    @Test
    fun `going on here opens nothing once a sign-out began, neither from the backup nor as it was`() = feedTest {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        whenever(storeBackupStore.load(any())).thenReturn(PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5)))
        for ((beginsBeforeStart, expectedStarts) in listOf(true to 0, false to 1)) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            service.loadInstalled = { mock() }
            val wallet = pausedWallet()
            service.runIfCurrent(wallet, isCurrent = true)
            val signOut = { launch(start = CoroutineStart.UNDISPATCHED) { service.signOut() } }
            whenever(wallet.shutdown()).thenAnswer { if (beginsBeforeStart) signOut() }
            var starts = 0

            val result = service.useThisPhone {
                starts++
                if (!beginsBeforeStart) signOut()
            }
            runCurrent()

            assertTrue(result.isFailure)
            assertEquals(expectedStarts, starts)
            assertNull(service.nativeWallet)
            assertNull(service.takenBack)
        }
    }

    @Test
    fun `going on here is off while the identity's state goes`() = feedTest {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = pausedWallet()
        service.runIfCurrent(wallet, isCurrent = true)
        whenever(storeBackupStore.load(any())).thenReturn(PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5)))

        service.tearingDown { assertTrue(service.useThisPhone { error("Nothing may open") }.isFailure) }

        verifyBlocking(wallet, never()) { shutdown() }
        assertSame(wallet, service.nativeWallet)
    }

    @Test
    fun `what the wallet gave counts on while it closes and opens again, and no more once its store goes`() = feedTest {
        stubEnrollment(PaykitEnrollmentState("00", "00", "00", "0102", PaykitEnrollmentState.SCOPES, ALICE))
        val copy = PaykitStoreCopy(byteArrayOf(1, 2), 1uL, 2uL, byteArrayOf(5))
        whenever(storeBackupStore.load(any())).thenReturn(copy)
        val ends = teardowns().filter { (name) -> !name.startsWith("withdraw") } +
            listOf<Pair<String, suspend (PaykitWalletService) -> Unit>>(
                "shutdown" to { it.shutdown() },
                "useThisPhone" to { it.useThisPhone() },
            )
        for ((name, end) in ends) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            service.runIfCurrent(if (name == "useThisPhone") pausedWallet() else mock(), isCurrent = true)
            runCurrent()
            clearInvocations(requests, allowances)
            val calls = mutableListOf<String>()
            whenever(requests.onStoreReplaced())
                .thenAnswer { calls += "replaced, listed: ${service.listedWallet != null}" }
            whenever(requests.onReset()).thenAnswer { calls += "reset" }

            end(service)

            val expected = if (name == "shutdown") listOf("reset") else listOf("replaced, listed: false", "reset")
            assertEquals(expected, calls.distinct().take(expected.size), name)
            verify(allowances, atLeastOnce().description(name)).reload(keepsEntries = name == "shutdown")
        }
    }

    @Test
    fun `a wallet that isn't paused is never restored over`() = test {
        val wallet = runningWallet()

        assertTrue(sut.useThisPhone().isSuccess)

        verifyBlocking(storeBackupStore, never()) { load(any()) }
        verifyBlocking(wallet, never()) { shutdown() }
    }

    private fun teardowns() = listOf<Pair<String, suspend (PaykitWalletService) -> Unit>>(
        "withdrawPublicEndpoints" to { it.withdrawPublicEndpoints() },
        "closeForWipe" to { it.closeForWipe(withdraws = true) },
        "close" to { it.close() },
        "signOut" to { it.signOut() },
        "wipe" to { it.wipe() },
        "leave" to { it.leave(ALICE) },
    )

    private fun takenOver() = WalletEventData.Account(AccountEvent.RegisteredElsewhere(1uL, 2uL))

    private suspend fun pausedWallet(): NativeWallet {
        val wallet = mock<NativeWallet>()
        stubReads(wallet, ArrayDeque(listOf(report())))
        whenever(wallet.paused()).thenReturn(WalletPause(1uL, 2uL))
        return wallet
    }

    /** Paykit was asked to pay, send, back up or withdraw nothing, and nothing that would is left running. */
    private fun verifyStandsStill(wallet: NativeWallet) {
        verifyBlocking(wallet, never()) { flush() }
        verifyBlocking(wallet, never()) { resumePayments() }
        verifyBlocking(wallet, never()) { finishReconciliation() }
        verifyBlocking(wallet, never()) { feedWait(any()) }
        verifyBlocking(storeBackups, never()) { onRead(any(), any()) }
        verifyBlocking(publicEndpoints, never()) { syncIfOwed(any()) }
        verifyBlocking(publicEndpoints, never()) { withdraw(any()) }
        verifyBlocking(contactLists, never()) { withdrawAll(any()) }
        verifyBlocking(automaticPayments, never()) { onReceived(any(), any()) }
        verifyBlocking(reminders, never()) { reschedule(any()) }
    }

    private fun reconciliation() =
        WalletReconciliation(resolved = emptyList(), doubtful = emptyList(), payerSkipped = false)

    private suspend fun PaykitWalletService.keepContacts(publicKeys: List<String>) =
        keepContacts(publicKeys) { _, _ -> }

    private suspend fun PaykitWalletService.deleteContact(publicKey: String) = deleteContact(publicKey) {}

    private suspend fun PaykitWalletService.deleteAllContacts() = deleteAllContacts({}) {}

    private fun allowList(peers: List<AllowedPeer> = emptyList(), deny: List<ByteArray> = emptyList()) =
        AllowList(peers = peers, deny = deny, flagged = emptyList(), inviteCodes = emptyList())

    private fun report(
        more: Boolean = false,
        recordsUnlisted: String? = null,
        events: List<WalletEvent> = emptyList(),
        sequence: ULong = 0uL,
        generation: ULong = 1uL,
        stopped: Boolean = false,
        scopeKeysAwaited: Boolean = false,
    ) = mock<WalletReceiveReport> {
        on { this.generation } doReturn generation
        on { this.stopped } doReturn stopped
        on { this.sequence } doReturn sequence
        on { this.more } doReturn more
        on { this.recordsUnlisted } doReturn recordsUnlisted
        on { this.scopeKeysAwaited } doReturn scopeKeysAwaited
        on { this.events } doReturn events
    }

    private fun paymentEntry(stage: () -> PaymentStage) = mock<PaymentEntry> {
        on { attemptId } doReturn "first"
        on { this.stage } doAnswer { stage() }
    }

    /** The feed takes one of [reports] at each read, then waits. */
    private suspend fun stubReads(wallet: NativeWallet, reports: ArrayDeque<WalletReceiveReport>) =
        stubReads(wallet) { reports.removeFirstOrNull() ?: awaitCancellation() }

    private suspend fun stubReads(wallet: NativeWallet, read: suspend () -> WalletReceiveReport) {
        whenever(wallet.receive()).doSuspendableAnswer { read() }
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.appId()).thenReturn(byteArrayOf(1, 2))
        whenever(wallet.notices()).thenReturn(emptyList())
        // What follows a read has its turn before the next one.
        whenever(wallet.feedWait(any())).doSuspendableAnswer {
            yield()
            FeedWake.READY
        }
        whenever(wallet.finishReconciliation()).thenReturn(ReconciliationFinish.Done(null))
    }

    @Test
    fun `the notifications of an identity that leaves are gone before anything waits for a server`() = test {
        val service = createSut(testDispatcher)
        val wallet = runningWallet(service)
        whenever(publicEndpoints.withdraw(wallet)).doSuspendableAnswer { awaitCancellation() }

        val signOut = launch { service.signOut() }
        runCurrent()

        assertFalse(signOut.isCompleted)
        verify(requestNotifications, times(2)).clear()
        signOut.join()
    }

    @Test
    fun `a homeserver that never answers the withdrawal gives up so the sign-out still shuts the wallet down`() = test {
        val service = createSut(testDispatcher)
        val wallet = runningWallet(service)
        whenever(publicEndpoints.withdraw(wallet)).doSuspendableAnswer { awaitCancellation() }
        val startedAt = testScheduler.currentTime

        service.close()

        assertEquals(3.seconds.inWholeMilliseconds, testScheduler.currentTime - startedAt)
        verify(wallet).shutdown()
        assertNull(service.nativeWallet)
    }

    @Test
    fun `a profile deletion gives a slow homeserver longer to take the public endpoints down`() = test {
        val service = createSut(testDispatcher)
        val wallet = runningWallet(service)
        whenever(publicEndpoints.withdraw(wallet)).doSuspendableAnswer { awaitCancellation() }
        val startedAt = testScheduler.currentTime

        service.withdrawPublicEndpoints()

        assertEquals(15.seconds.inWholeMilliseconds, testScheduler.currentTime - startedAt)
        verify(wallet, never()).shutdown()
        service.shutdown()
    }

    // Stubs land before the feed starts calling the wallet on another thread.
    private suspend fun signingWallet(): PaykitSigningWallet {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        runningWallet()
        return PaykitSigningWallet(mock(), ALICE, 0) {}.also { sut.openSigningWallet = it }
    }

    private suspend fun ringSigningWallet(host: WalletHost) {
        whenever(pubkyService.publicKeyFromSecret(RING_KEY)).thenReturn(ALICE)
        runningWallet()
        sut.openSigningWallet = PaykitSigningWallet(host, ALICE, 0) {}
    }

    private fun runs(vararg subscriptions: PaykitRunningSubscription) {
        running = PaykitRunningSubscriptions(subscriptions.toList(), isWhole = true)
    }

    // The payer is told of one this identity created.
    private fun ended(subscription: PaykitRunningSubscription): String? {
        running = running.copy(subscriptions = running.subscriptions - subscription)
        return "message:${subscription.id}".takeIf { subscription.received == null }
    }

    private fun withdrawing(contact: String) = argThat<List<ListCall>> {
        val call = singleOrNull() as? ListCall.Withdraw
        call != null && PubkyPublicKeyFormat.fromBytes(call.recipient) == contact
    }

    private fun peersOf(vararg contacts: String) = argThat<List<ByteArray>> {
        map(PubkyPublicKeyFormat::fromBytes) == contacts.toList()
    }

    private fun done(peers: List<ByteArray>) = peers.map { PeerAnswer(it, null) }

    private suspend fun runningWallet(
        service: PaykitWalletService = sut,
        receive: suspend () -> Nothing = { awaitCancellation() },
        stub: suspend (NativeWallet) -> Unit = {},
    ): NativeWallet {
        val wallet = mock<NativeWallet>()
        whenever(wallet.resumePayments()).thenReturn(emptyList())
        whenever(wallet.receive()).doSuspendableAnswer { receive() }
        whenever(wallet.keepPeers(any())).thenAnswer { done(it.getArgument(0)) }
        whenever(wallet.removePeers(any())).thenAnswer { done(it.getArgument(0)) }
        stub(wallet)
        service.runWallet(wallet)
        return wallet
    }

    @Test
    fun `a wake waits past an earlier read, a waiting message and a part for a whole new read`() = feedTest {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = mock<NativeWallet>()
        val first = CompletableDeferred<WalletReceiveReport>()
        val last = CompletableDeferred<WalletReceiveReport>()
        var reads = 0
        stubReads(wallet) {
            when (++reads) {
                1 -> first.await()
                2 -> report(events = listOf(deferred()))
                3 -> report(more = true)
                4 -> last.await()
                else -> awaitCancellation()
            }
        }
        whenever(requests.onRead(any(), any())).thenAnswer { PaykitFeedReadEnd.of(it.getArgument(1)) }
        service.runIfCurrent(wallet, isCurrent = true)
        runCurrent()
        assertEquals(1, reads)
        val wake = backgroundScope.launch { service.awaitWakeRead() }
        runCurrent()

        first.complete(report())
        runCurrent()
        assertEquals(4, reads)
        assertFalse(wake.isCompleted)

        last.complete(report())
        runCurrent()
        assertTrue(wake.isCompleted)
    }

    @Test
    fun `a wake tells which of its requests an allowance pays, and leaves out what may be paid already`() = test {
        val wallet = mock<NativeWallet>()
        val incoming = (1..4).map(::incoming)
        val (covered, warned, other) = incoming
        val unsure = incoming.last()
        whenever(leftRecords.paymentChecks(anyOrNull())).thenReturn(
            listOf(PaykitPaymentCheck("earlier", requestHash = warned.id.requestHash.toHex())),
        )
        for (mayCover in listOf(emptySet(), setOf(unsure.key))) {
            whenever(automaticPayments.coveredOnWake(wallet, incoming, setOf(other.key)))
                .thenReturn(PaykitCoveredOnWake(setOf(covered.key), mayCover))

            val expected = PaykitWakeRead(
                requests = listOf(
                    covered.copy(awaitsAutomaticPayment = true),
                    other,
                    unsure.copy(awaitsAutomaticPayment = mayCover.isNotEmpty()),
                ),
                mayBeCovered = mayCover,
            )
            assertEquals(expected, sut.unpaidOnWake(wallet, PaykitWakeRead(incoming), tried = setOf(other.key)))
        }

        // While that can't be told none counts as the user's.
        doAnswer { error("no records") }.whenever(leftRecords).paymentChecks(anyOrNull())
        val held = PaykitWakeRead(
            incoming.map { it.copy(awaitsAutomaticPayment = true) },
            mayBeCovered = incoming.map { it.key }.toSet(),
        )
        assertEquals(held, sut.unpaidOnWake(wallet, PaykitWakeRead(incoming)))
        doAnswer { throw PaykitRequestsError.WalletPaused() }.whenever(leftRecords).paymentChecks(anyOrNull())
        assertFailsWith<PaykitRequestsError.WalletPaused> { sut.unpaidOnWake(wallet, PaykitWakeRead(incoming)) }
    }

    @Test
    fun `a wake tells of the offers the user has to answer, and whether another can be missing`() = test {
        val wallet = mock<NativeWallet>()
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(CAROL_BYTES))
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val open = proposal(1).copy(proposalExpiresAtMs = (nowMs + 60_000).toULong())
        val left = listOf(
            proposal(2, payee = CAROL_BYTES),
            proposal(3).copy(proposalExpiresAtMs = (nowMs - 1).toULong()),
            proposal(4).copy(status = RecurringRequestStatus.HELD, held = mock<PaymentRefusal>()),
            proposal(5).copy(status = RecurringRequestStatus.REJECTED),
            proposal(6).copy(status = RecurringRequestStatus.DIVERGENT),
            proposal(7).copy(recurrence = open.recurrence.copy(unit = RecurrenceUnit.HOUR)),
            // Bitkit pays no such amount.
            proposal(8).copy(amount = Amount("eur", "5")),
            cancelledSubscription(),
        )
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open, *left.toTypedArray()))
        val asked = allowance("a")
        val others = listOf(
            allowance("b").copy(isBlocked = true),
            allowance("c").copy(isProposedByMe = true),
            allowance("d").copy(role = PaykitAllowance.Role.ALLOWEE),
            allowance("e").copy(lifecycle = AllowanceStatus.ACCEPTED),
        )
        whenever(allowances.listed(wallet)).thenReturn(PaykitListedAllowances(others + asked, hasAll = true))
        val areAllowancesEnabled = MutableStateFlow(true)
        whenever(settingsStore.areAllowancesEnabled).thenReturn(areAllowancesEnabled)
        val period = BillingPeriod(1uL, 2uL)
        val answer = Answer<Any?> { period.takeIf { _ -> it.method.name.startsWith("billingPeriodAt") } }

        mockStatic(Class.forName(PAYKIT_FUNCTIONS_CLASS), answer).use {
            val subscription = PaykitOffer(
                kind = PaykitOffer.Kind.SUBSCRIPTION,
                id = PaykitIncomingRequest.key(open.id),
                counterparty = BOB,
                expiresAt = Instant.fromEpochMilliseconds(nowMs + 60_000),
            )
            // It still waits, but isn't told as new.
            val held = PaykitOffer(
                kind = PaykitOffer.Kind.SUBSCRIPTION,
                id = PaykitIncomingRequest.key(left[2].id),
                counterparty = BOB,
                isHeld = true,
            )
            val allowance = PaykitOffer(PaykitOffer.Kind.ALLOWANCE, "a", BOB)
            // Those of a blocked contact can wait again.
            val blockedId = PaykitIncomingRequest.key(left.first().id)
            val subscriptions = PaykitOfferList(
                kind = PaykitOffer.Kind.SUBSCRIPTION,
                waiting = listOf(subscription, held),
                listed = (left + open).map { "subscription:${PaykitIncomingRequest.key(it.id)}" }.toSet(),
            )
            val asks = PaykitOfferList(
                kind = PaykitOffer.Kind.ALLOWANCE,
                waiting = listOf(allowance),
                listed = (others + asked).map { "allowance:${it.id}" }.toSet(),
            )
            val proposals = PaykitWakeOffers(
                subscriptions = subscriptions,
                allowances = null,
                open = setOf(subscription.key, held.key, "subscription:$blockedId"),
                hasAll = true,
            )
            val all = proposals.copy(
                allowances = asks,
                open = proposals.open + setOf("allowance:a", "allowance:b"),
            )
            assertEquals(all, sut.offersOnWake(wallet))
            areAllowancesEnabled.value = false
            assertEquals(proposals, sut.offersOnWake(wallet))
            // Switched off during the read.
            areAllowancesEnabled.value = true
            whenever(allowances.listed(wallet)).thenAnswer {
                areAllowancesEnabled.value = false
                PaykitListedAllowances(listOf(asked), hasAll = true)
            }
            assertEquals(proposals, sut.offersOnWake(wallet))

            // What can be read is there all the same.
            areAllowancesEnabled.value = true
            for (hasAll in listOf(false, true)) {
                val lacking = PaykitListedAllowances(others + asked, hasAll, isWhole = false)
                doReturn(lacking).whenever(allowances).listed(wallet)
                val expected = all.copy(allowances = asks.copy(isWhole = false), hasAll = hasAll)
                assertEquals(expected, sut.offersOnWake(wallet))
            }
            whenever(allowances.listed(wallet)).thenReturn(PaykitListedAllowances(others + asked, hasAll = true))
            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(open, *left.toTypedArray(), leftOut = 1uL))
            val lacking = all.copy(subscriptions = subscriptions.copy(isWhole = false), hasAll = false)
            assertEquals(lacking, sut.offersOnWake(wallet))

            // Neither kind waits for the other.
            fun unread(kind: PaykitOffer.Kind) = PaykitOfferList(kind, isWhole = false)
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open, complete = false))
            val withoutSubscriptions = PaykitWakeOffers(
                subscriptions = unread(PaykitOffer.Kind.SUBSCRIPTION),
                allowances = asks,
                open = setOf("allowance:a", "allowance:b"),
                hasAll = false,
            )
            assertEquals(withoutSubscriptions, sut.offersOnWake(wallet))
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open, *left.toTypedArray()))
            whenever(allowances.listed(wallet)).doSuspendableAnswer { awaitCancellation() }
            val withoutAllowances = proposals.copy(allowances = unread(PaykitOffer.Kind.ALLOWANCE), hasAll = false)
            assertEquals(withoutAllowances, sut.offersOnWake(wallet))
            assertEquals(PaykitWakeRead.REST_TIMEOUT, testScheduler.currentTime.milliseconds)
            doAnswer { throw PaykitRequestsError.RecordsNotListed() }.whenever(allowances).listed(wallet)
            assertEquals(withoutAllowances, sut.offersOnWake(wallet))
            doAnswer { throw PaykitRequestsError.WalletPaused() }.whenever(allowances).listed(wallet)
            assertNull(sut.offersOnWake(wallet))
        }
    }

    private fun proposal(seed: Int, payee: ByteArray = BOB_BYTES) = cancelledSubscription().copy(
        id = RequestId(payee, ByteArray(32) { seed.toByte() }),
        acceptanceCreatedAtMs = null,
        status = RecurringRequestStatus.OPEN,
        recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L),
    )

    private fun allowance(id: String) = PaykitAllowance(
        id = id,
        counterparty = BOB,
        role = PaykitAllowance.Role.ALLOWER,
        lifecycle = AllowanceStatus.PROPOSED,
        isProposedByMe = false,
        perPaymentMaxSats = 1uL,
        monthlyLimitSats = 2uL,
    )

    private fun incoming(seed: Int) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { seed.toByte() }),
        payee = BOB,
        amount = Amount("btc", "0.0001"),
        note = "",
        createdAtMs = 0L,
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
    )

    @Test
    fun `a wake removes the reminders of what ended, but none of a subscription that can be missing`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = report()
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(wallet.requests()).thenReturn(requestList())

        val duePayment = PaykitIncomingRequest.key(cancelledSubscription().id, BillingPeriod(1uL, 2uL))
        val missing = RequestId(CAROL_BYTES, ByteArray(32) { 9 })
        val missingPayment = PaykitIncomingRequest.key(missing, BillingPeriod(1uL, 2uL))
        whenever(requestNotifications.posted()).thenReturn(setOf("request", duePayment, missingPayment))

        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(complete = false))
        assertEquals(emptyList(), sut.openForWake { wallet }?.requests)
        verifyBlocking(reminders, never()) { removeEnded(any(), any()) }
        verify(requestNotifications, never()).removeSettled(any(), any())

        for ((leftOut, told) in listOf(1uL to setOf(duePayment), 0uL to setOf(duePayment, missingPayment))) {
            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(cancelledSubscription(), leftOut = leftOut))
            assertEquals(emptyList(), sut.openForWake { wallet }?.requests)
            verifyBlocking(reminders) {
                removeEnded(check { assertEquals(listOf(false), it.map { it.isRenewing }) }, eq(leftOut == 0uL))
            }
            verify(requestNotifications).removeSettled(told, emptyList())
        }

        // They go by the subscriptions alone.
        whenever(wallet.requests()).thenReturn(requestList(complete = false))
        assertNull(sut.openForWake { wallet })
        verify(requestNotifications, times(2)).removeSettled(setOf(duePayment, missingPayment), emptyList())
        verifyBlocking(reminders, never()) { reschedule(any()) }
    }

    @Test
    fun `a wake that can't read the subscriptions in time isn't done, and the next one removes the reminders`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = report()
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(wallet.requests()).thenReturn(requestList())
        whenever(settingsStore.areAllowancesEnabled).thenReturn(MutableStateFlow(false))
        val duePayment = PaykitIncomingRequest.key(cancelledSubscription().id, BillingPeriod(1uL, 2uL))
        whenever(requestNotifications.posted()).thenReturn(setOf(duePayment))
        var reads = 0
        whenever(wallet.recurringRequests()).doSuspendableAnswer {
            if (reads++ == 0) delay(PaykitWakeRead.REST_TIMEOUT + 1.seconds)
            recurringRequestList(cancelledSubscription())
        }
        val service = createSut(testDispatcher)

        assertEquals(false, service.openForWake { wallet }?.offers?.hasAll)
        verify(requestNotifications, never()).removeSettled(any(), any())

        assertEquals(true, service.openForWake { wallet }?.offers?.hasAll)
        verify(requestNotifications).removeSettled(setOf(duePayment), emptyList())
        verifyBlocking(reminders) { removeEnded(any(), eq(true)) }
    }

    private fun deferred(): WalletEvent {
        val event = InboxEvent.ProtocolDeferred(1uL, null, "paykit", "request")
        return WalletEvent(byteArrayOf(1), emptyList(), WalletEventData.Inbox(event))
    }

    @Test
    fun `a wake caught by shutdown gives up when the writer stays busy`() = test {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        val wallet = openWallet()
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(wallet.shutdown()).doSuspendableAnswer {
            closing.complete(Unit)
            release.await()
        }
        sut.runIfCurrent(wallet, isCurrent = true)
        val signIn = assertNotNull(sut.currentSignIn)
        sut.isInUse = false
        val shutdown = launch { sut.shutdown() }
        closing.await()

        val cancelled = async(StandardTestDispatcher(testScheduler)) { sut.readAfterShutdown(wallet, signIn) { true } }
        runCurrent()
        cancelled.cancelAndJoin()
        val started = testScheduler.currentTime
        val unlock = launch {
            delay(PaykitWakeRead.REST_TIMEOUT + 1.seconds)
            release.complete(Unit)
        }
        val read = sut.readAfterShutdown(wallet, signIn) { true }
        val elapsed = (testScheduler.currentTime - started).milliseconds
        unlock.join()
        shutdown.join()

        assertTrue(cancelled.isCancelled)
        assertEquals(PaykitWakeRead.REST_TIMEOUT, elapsed)
        assertNull(read)
    }

    @Test
    fun `a wake caught by shutdown waits for the writer and reads without paying`() = test {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        stubWakeEnrollment()
        val wallet = openWallet()
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(wallet.shutdown()).doSuspendableAnswer {
            closing.complete(Unit)
            release.await()
        }
        sut.runIfCurrent(wallet, isCurrent = true)
        val signIn = assertNotNull(sut.currentSignIn)
        sut.isInUse = false
        val wake = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever(wake.receive()).thenReturn(report)
        whenever(wake.blockedCounterparties()).thenReturn(emptyList())
        whenever(wake.requests()).thenReturn(requestList())
        var loads = 0
        sut.loadInstalled = {
            loads++
            wake
        }

        val shutdown = launch { sut.shutdown() }
        closing.await()
        val read = async { sut.readAfterShutdown(wallet, signIn) { true } }
        runCurrent()
        assertEquals(0, loads)
        assertFalse(read.isCompleted)
        release.complete(Unit)
        shutdown.join()

        val result = read.await()
        assertEquals(1, loads)
        assertTrue(assertNotNull(result).isEarly)
        verifyBlocking(wake) { shutdown() }
        verifyBlocking(wake, never()) { resumePayments() }

        val otherSignInWallet = openWallet()
        sut.runIfCurrent(otherSignInWallet, isCurrent = true)
        sut.isInUse = false
        sut.shutdown()
        assertEquals(signIn, sut.currentSignIn)
        assertNull(sut.readAfterShutdown(otherSignInWallet, signIn + 1) { true })

        val disallowedWallet = openWallet()
        sut.runIfCurrent(disallowedWallet, isCurrent = true)
        sut.isInUse = false
        sut.shutdown()
        assertEquals(signIn, sut.currentSignIn)
        assertNull(sut.readAfterShutdown(disallowedWallet, signIn) { false })
        assertEquals(1, loads)
    }

    @Test
    fun `a wake that may not read any more once the wallet opened closes it without reading the feed`() = test {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        stubWakeEnrollment()
        suspend fun closeForBackground(): NativeWallet {
            val wallet = openWallet()
            sut.runIfCurrent(wallet, isCurrent = true)
            sut.isInUse = false
            sut.shutdown()
            return wallet
        }

        var allowed = true
        val refused = mock<NativeWallet>()
        sut.loadInstalled = {
            allowed = false
            refused
        }
        val closed = closeForBackground()
        assertNull(sut.readAfterShutdown(closed, assertNotNull(sut.currentSignIn)) { allowed })
        verifyBlocking(refused, never()) { receive() }
        verifyBlocking(refused, never()) { recurringRequests() }
        verifyBlocking(refused) { shutdown() }

        // The app that comes back while the wallet opens reads the feed itself.
        val returned = mock<NativeWallet>()
        sut.loadInstalled = {
            sut.isInUse = true
            returned
        }
        val closedAgain = closeForBackground()
        assertNull(sut.readAfterShutdown(closedAgain, assertNotNull(sut.currentSignIn)) { true })
        verifyBlocking(returned, never()) { receive() }
        verifyBlocking(returned) { shutdown() }
    }

    @Test
    fun `a wake that may not read any more between its reads of the feed makes no other`() = test {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        stubWakeEnrollment()
        for (endsAfter in listOf("receive", "flush")) {
            val open = openWallet()
            sut.runIfCurrent(open, isCurrent = true)
            sut.isInUse = false
            sut.shutdown()
            val reads = mutableListOf<String>()
            val waiting = report()
            whenever(waiting.sendersAwaited).thenReturn(1u)
            val wake = mock<NativeWallet>()
            whenever(wake.receive()).thenAnswer { waiting.also { reads += "receive" } }
            whenever(wake.flush()).thenAnswer { reads += "flush" }
            sut.loadInstalled = { wake }

            assertNull(sut.readAfterShutdown(open, assertNotNull(sut.currentSignIn)) { endsAfter !in reads })

            assertEquals(listOf("receive", "flush").take(if (endsAfter == "receive") 1 else 2), reads)
            verifyBlocking(wake, never()) { recurringRequests() }
            verifyBlocking(wake) { shutdown() }
        }
    }

    @Test
    fun `a wake that may not read any more doesn't look at the requests before another read or a lookup`() = test {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        stubWakeEnrollment()
        // With Allowances on, what is stored is looked at before each.
        requests.stub {
            onBlocking { receiveForWake(any(), any()) } doSuspendableAnswer {
                val wallet = it.getArgument<NativeWallet>(0)
                wallet.requests()
                if (it.getArgument<suspend () -> Boolean>(1)()) wallet.receive() else null
            }
            onBlocking { editingRecord<Any?>(any(), any()) } doSuspendableAnswer {
                it.getArgument<NativeWallet>(0).requests()
                it.getArgument<suspend () -> Any?>(1)()
            }
        }
        val another = report(more = true)
        val waiting = report()
        whenever(waiting.sendersAwaited).thenReturn(1u)
        val untilRead = listOf("requests", "receive")
        val untilLookup = untilRead + listOf("requests", "flush")
        for ((report, expected) in listOf(another to untilRead, waiting to untilRead, waiting to untilLookup)) {
            val open = openWallet()
            sut.runIfCurrent(open, isCurrent = true)
            sut.isInUse = false
            sut.shutdown()
            val reads = mutableListOf<String>()
            val listed = requestList()
            val wake = mock<NativeWallet>()
            whenever(wake.requests()).thenAnswer { listed.also { reads += "requests" } }
            whenever(wake.receive()).thenAnswer { report.also { reads += "receive" } }
            whenever(wake.flush()).thenAnswer { reads += "flush" }
            sut.loadInstalled = { wake }

            assertNull(sut.readAfterShutdown(open, assertNotNull(sut.currentSignIn)) { expected.last() !in reads })

            assertEquals(expected, reads)
            verifyBlocking(wake) { shutdown() }
        }
    }

    @Test
    fun `a wake that may not read any more after the whole feed reads nothing else and removes no reminder`() = test {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        stubWakeEnrollment()
        whenever(leftRecords.paymentChecks(any())).thenReturn(emptyList())
        val steps = listOf("receive", "blocked", "requests", "Allowances")
        for (endsAfter in steps) {
            val open = openWallet()
            sut.runIfCurrent(open, isCurrent = true)
            sut.isInUse = false
            sut.shutdown()
            val reads = mutableListOf<String>()
            val whole = report()
            val listed = requestList(request(BOB_BYTES, OneTimeRequestStatus.OPEN))
            val wake = mock<NativeWallet>()
            whenever(wake.receive()).thenAnswer { whole.also { reads += "receive" } }
            whenever(wake.identity()).thenReturn(ALICE_BYTES)
            whenever(wake.blockedCounterparties()).thenAnswer { emptyList<ByteArray>().also { reads += "blocked" } }
            whenever(wake.requests()).thenAnswer { listed.also { reads += "requests" } }
            whenever(automaticPayments.coveredOnWake(any(), any(), any())).thenAnswer {
                PaykitCoveredOnWake().also { reads += "Allowances" }
            }
            sut.loadInstalled = { wake }

            assertNull(sut.readAfterShutdown(open, assertNotNull(sut.currentSignIn)) { endsAfter !in reads })

            assertEquals(steps.take(steps.indexOf(endsAfter) + 1), reads)
            verifyBlocking(wake, never()) { recurringRequests() }
            verifyBlocking(reminders, never()) { removeEnded(any(), any()) }
            verifyBlocking(wake) { shutdown() }
        }
    }

    @Test
    fun `a wake cancelled while it asks whether it may read closes the wallet`() = test {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        stubWakeEnrollment()
        val wallet = openWallet()
        sut.runIfCurrent(wallet, isCurrent = true)
        sut.isInUse = false
        sut.shutdown()
        val wake = mock<NativeWallet>()
        var hasLoaded = false
        sut.loadInstalled = {
            hasLoaded = true
            wake
        }
        val asking = CompletableDeferred<Unit>()
        val read = async {
            sut.readAfterShutdown(wallet, assertNotNull(sut.currentSignIn)) {
                if (hasLoaded) {
                    asking.complete(Unit)
                    awaitCancellation()
                }
                true
            }
        }
        asking.await()

        read.cancelAndJoin()

        verifyBlocking(wake, never()) { receive() }
        verifyBlocking(wake) { shutdown() }
    }

    @Test
    fun `isClosingForBackground stays true when shutdown's caller is cancelled while shutdown runs`() = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        withContext(dispatcher) {
            val sut = createSut(dispatcher)
            val wallet = openWallet()
            val shutdownEntered = CompletableDeferred<Unit>()
            val releaseShutdown = CompletableDeferred<Unit>()
            whenever(wallet.shutdown()).doSuspendableAnswer {
                shutdownEntered.complete(Unit)
                releaseShutdown.await()
            }
            sut.runIfCurrent(wallet, isCurrent = true)
            sut.isInUse = false

            val caller = launch { sut.shutdown() }
            shutdownEntered.await()
            assertTrue(sut.isClosingForBackground)

            caller.cancelAndJoin()
            assertTrue(sut.isClosingForBackground)

            releaseShutdown.complete(Unit)
            advanceUntilIdle()
            assertFalse(sut.isClosingForBackground)
        }
    }

    @Test
    fun `a wake whose sign-in ends during load closes the wallet without reading the feed`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        stubWakeEnrollment()
        val wake = mock<NativeWallet>()
        val opening = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val read = async {
            service.openForWake {
                opening.complete(Unit)
                release.await()
                wake
            }
        }
        opening.await()

        val signOut = launch { service.signOut() }
        runCurrent()
        release.complete(Unit)
        val result = read.await()
        signOut.join()

        assertNull(result)
        verifyBlocking(wake, never()) { receive() }
        verifyBlocking(wake, times(1)) { shutdown() }
    }

    @Test
    fun `a wake caught by shutdown keeps the writer through a slow open and closes it even on cancellation`() = test {
        stubWakeEnrollment()
        for (cancel in listOf(false, true)) {
            val service = createSut(StandardTestDispatcher(testScheduler))
            val wallet = openWallet()
            service.runIfCurrent(wallet, isCurrent = true)
            val signIn = assertNotNull(service.currentSignIn)
            service.isInUse = false
            service.shutdown()
            val wake = mock<NativeWallet>()
            val wakeReport = report()
            val wakeRequests = requestList()
            whenever(wake.receive()).thenReturn(wakeReport)
            whenever(wake.blockedCounterparties()).thenReturn(emptyList())
            whenever(wake.requests()).thenReturn(wakeRequests)
            val opening = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            service.loadInstalled = {
                opening.complete(Unit)
                release.await()
                wake
            }

            val read = async { service.readAfterShutdown(wallet, signIn) { true } }
            opening.await()
            if (cancel) read.cancel()
            delay(PaykitWakeRead.REST_TIMEOUT + 1.seconds)
            var secondWriter = false
            service.openForWake {
                secondWriter = true
                wake
            }
            release.complete(Unit)
            read.join()

            assertFalse(secondWriter)
            if (cancel) {
                assertTrue(read.isCancelled)
                verifyBlocking(wake, never()) { receive() }
            } else {
                assertNotNull(read.await())
            }
            verifyBlocking(wake) { shutdown() }
            assertNull(service.readAfterShutdown(wallet, signIn) { true })
        }
    }

    @Test
    fun `a wake caught by shutdown cannot reopen a restored app the feed found removed`() = feedTest {
        stubWakeEnrollment()
        stubEnrollment(PaykitEnrollmentState.fresh(ALICE).restored(byteArrayOf(1, 2), missingSignerId = null))
        val (service, wallet) = refusingWallet(removal())
        val signIn = assertNotNull(service.currentSignIn)
        runCurrent()
        verifyBlocking(wallet) { shutdown() }
        service.isInUse = false
        var loaded = false
        service.loadInstalled = {
            loaded = true
            mock()
        }

        assertNull(service.readAfterShutdown(wallet, signIn) { true })
        assertFalse(loaded)
    }

    @Test
    fun `a wake waiting on an open wallet's feed wakes with closed when shutdown closes it`() = test {
        val service = createSut(StandardTestDispatcher(testScheduler))
        val wallet = openWallet()
        service.runIfCurrent(wallet, isCurrent = true)
        val waiting = async { runCatching { service.awaitWakeRead() } }
        runCurrent()
        assertFalse(waiting.isCompleted)

        service.shutdown()
        runCurrent()

        assertIs<PaykitWalletClosedError>(waiting.await().exceptionOrNull())
    }

    @Test
    fun `a wake caught by shutdown never opens after a failed close`() = test {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        val wallet = openWallet()
        whenever(wallet.shutdown()).thenAnswer { throw WalletException.Closed() }
        sut.runIfCurrent(wallet, isCurrent = true)
        sut.isInUse = false
        sut.shutdown()
        var asked = false

        val read = sut.readAfterShutdown(wallet, assertNotNull(sut.currentSignIn)) {
            asked = true
            true
        }

        assertNull(read)
        assertFalse(asked)
    }

    @Test
    fun `a wake caught by shutdown checks for a wipe after session preparation`() = test {
        val sut = createSut(StandardTestDispatcher(testScheduler))
        stubWakeEnrollment()
        val wallet = openWallet()
        sut.runIfCurrent(wallet, isCurrent = true)
        sut.isInUse = false
        sut.shutdown()
        var prepared = false
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).doSuspendableAnswer {
            prepared = true
            whenever(keychain.loadWipePending()).thenReturn("{}")
            Result.success(Unit)
        }
        var loaded = false
        sut.loadInstalled = {
            loaded = true
            mock()
        }

        assertNull(sut.readAfterShutdown(wallet, assertNotNull(sut.currentSignIn)) { true })
        assertTrue(prepared)
        assertFalse(loaded)
    }

    @Test
    fun `a wake returns the payable requests, also held ones, and shuts down without paying them`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever(wallet.receive()).thenReturn(report)
        val open = request(BOB_BYTES, OneTimeRequestStatus.OPEN)
        whenever(wallet.identity()).thenReturn(ALICE_BYTES)
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(leftRecords.paymentChecks(ALICE_BYTES)).thenReturn(emptyList())
        val held = request(CAROL_BYTES, OneTimeRequestStatus.HELD)
        val paid = request(ALICE_BYTES, OneTimeRequestStatus.PAID)
        whenever(wallet.requests()).thenReturn(requestList(open, held, paid))
        var loaded: String? = null

        val requests = sut.openForWake { enrollment -> wallet.also { loaded = enrollment.appId } }?.requests

        assertEquals(listOf(BOB, CAROL), requests?.map { it.payee })
        assertEquals("0102", loaded)
        verifyBlocking(wallet) { shutdown() }
        verifyBlocking(wallet, never()) { resumePayments() }
        verifyBlocking(wallet, never()) { acknowledgeEvents(any()) }
        assertNull(sut.nativeWallet)
    }

    @Test
    fun `a wake looks up an awaited sender once and reads again before listing requests`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val waiting = report()
        whenever(waiting.sendersAwaited).thenReturn(1u)
        val ready = report()
        whenever(wallet.receive()).thenReturn(waiting, ready)
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(wallet.requests()).thenReturn(requestList())

        assertEquals(emptyList(), sut.openForWake { wallet }?.requests)

        val order = inOrder(requests, wallet)
        order.verify(requests).receiveForWake(eq(wallet), any())
        order.verify(wallet).receive()
        order.verify(requests).editingRecord<Unit>(eq(wallet), any())
        order.verify(wallet).flush()
        order.verify(requests).receiveForWake(eq(wallet), any())
        order.verify(wallet).receive()
        order.verify(wallet).requests()
        order.verify(wallet).shutdown()
    }

    @Test
    fun `a wake still waiting after a lookup leaves the job for a retry`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val waiting = report()
        whenever(waiting.sendersAwaited).thenReturn(1u)
        whenever(wallet.receive()).thenReturn(waiting)

        assertNull(sut.openForWake { wallet })

        verifyBlocking(wallet) { flush() }
        verifyBlocking(wallet, never()) { requests() }
        verifyBlocking(wallet) { shutdown() }
    }

    @Test
    fun `a wake with a stuck lookup always releases the wallet`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val waiting = report()
        whenever(waiting.sendersAwaited).thenReturn(1u)
        whenever(wallet.receive()).thenReturn(waiting)
        whenever(wallet.flush()).doSuspendableAnswer { awaitCancellation() }

        assertNull(sut.openForWake { wallet })

        verifyBlocking(wallet) { shutdown() }
    }

    @Test
    fun `a wake skips a blocked payee and a possible payment even when both requests are still open`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val read = report()
        whenever(wallet.receive()).thenReturn(read)
        whenever(wallet.identity()).thenReturn(ALICE_BYTES)
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(BOB_BYTES))
        val blocked = request(BOB_BYTES, OneTimeRequestStatus.OPEN)
        val uncertain = request(CAROL_BYTES, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(blocked, uncertain))
        val check = PaykitPaymentCheck("attempt", requestHash = "01".repeat(32))
        whenever(leftRecords.paymentChecks(any())).thenReturn(listOf(check))

        val wake = checkNotNull(sut.openForWake { wallet })
        assertEquals(emptyList(), wake.requests)
        val key = PaykitIncomingRequest.key(blocked.id)
        val posted = setOf(key, PaykitIncomingRequest.key(uncertain.id))
        assertEquals(setOf(key), wake.settledBalanceNotices(posted))
    }

    @Test
    fun `a wake names no request while the list isn't complete, and says when one can be missing`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.identity()).thenReturn(ALICE_BYTES)
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(leftRecords.paymentChecks(ALICE_BYTES)).thenReturn(emptyList())
        val open = request(BOB_BYTES, OneTimeRequestStatus.OPEN)
        whenever(wallet.requests()).thenReturn(requestList(open, complete = false))

        assertNull(sut.openForWake { wallet })

        whenever(wallet.requests()).thenReturn(requestList(open, leftOut = 1uL))
        val read = sut.openForWake { wallet }
        assertEquals(listOf(open.id), read?.requests?.map { it.id })
        assertEquals(setOf(PaykitIncomingRequest.key(open.id)), read?.listed)
        assertEquals(false, read?.hasAll)
    }

    @Test
    fun `an interrupted feed never offers an earlier request for payment`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val stopped = report(stopped = true)
        val unlisted = report(recordsUnlisted = "offline")
        val waiting = report(events = listOf(deferred()))
        val more = report(more = true)
        whenever(wallet.receive()).thenReturn(stopped, unlisted, waiting, more)

        repeat(4) { assertNull(sut.openForWake { wallet }) }
        verifyBlocking(wallet, never()) { requests() }
    }

    @Test
    fun `each read of a wake tells the store's backup where it ended`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val reports = listOf(report(more = true), report())
        whenever(wallet.receive()).thenReturn(reports[0], reports[1])
        whenever(wallet.requests()).thenReturn(requestList())

        sut.openForWake { wallet }

        for (report in reports) verifyBlocking(storeBackups) { onRead(wallet, report) }
    }

    @Test
    fun `a wake that finds a restored app removed leaves it to the app's own open, which enrolls anew`() = test {
        stubWakeEnrollment()
        stubEnrollment(PaykitEnrollmentState.fresh(ALICE).restored(byteArrayOf(1, 2), missingSignerId = null))
        val wallet = mock<NativeWallet>()
        whenever(wallet.receive()).thenAnswer { throw removal() }

        assertNull(sut.openForWake { wallet })

        verifyBlocking(wallet) { shutdown() }
        verifyBlocking(keychain, never()) { upsertString(eq(Keychain.Key.PAYKIT_ENROLLMENT.name), any()) }
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_ENROLLMENT.name) }
        // Paykit refuses every later read as well, so the open finds it removed too.
        assertEquals(true, wallet.isAppRemoved { _, _ -> })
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
    fun `a wake that waits for a server gives the wallet back once the app opens`() = test {
        stubWakeEnrollment()
        val service = createSut(testDispatcher)
        val wallet = mock<NativeWallet>()
        whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }
        val wake = async { service.openForWake { wallet } }
        runCurrent()
        assertFalse(wake.isCompleted)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.failure(AppError("offline")))

        val start = launch { service.start(DISPATCH_ORIGIN) }
        runCurrent()

        assertTrue(start.isCompleted)
        assertTrue(wake.isCompleted)
        assertNull(wake.await())
        verifyBlocking(wallet) { shutdown() }
    }

    @Test
    fun `a wake gives the requests it read also when the offers take too long`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = report()
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.requests()).thenReturn(requestList())
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList())
        whenever(settingsStore.areAllowancesEnabled).thenReturn(MutableStateFlow(false))
        // The first read is for the requests.
        var reads = 0
        whenever(wallet.blockedCounterparties()).doSuspendableAnswer {
            if (reads++ == 0) emptyList() else awaitCancellation()
        }

        assertEquals(PaykitWakeRead(emptyList(), hasAll = true), createSut(testDispatcher).openForWake { wallet })
        assertEquals(2, reads)
        verifyBlocking(wallet) { shutdown() }
    }

    @Test
    fun `a wake reads the rest though the look at the allowances begins late or never ends`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = report()
        val open = request(BOB_BYTES, OneTimeRequestStatus.OPEN)
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.identity()).thenReturn(ALICE_BYTES)
        whenever(leftRecords.paymentChecks(ALICE_BYTES)).thenReturn(emptyList())
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(wallet.requests()).doSuspendableAnswer {
            delay(PaykitWakeRead.TIMEOUT - 4.seconds)
            requestList(open)
        }
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList())
        whenever(settingsStore.areAllowancesEnabled).thenReturn(MutableStateFlow(true))
        whenever(allowances.listed(wallet)).thenReturn(PaykitListedAllowances(listOf(allowance("a")), hasAll = true))
        val service = createSut(testDispatcher)

        for (takes in listOf(PaykitWakeRead.REST_TIMEOUT, Duration.INFINITE)) {
            whenever(automaticPayments.coveredOnWake(any(), any(), any())).doSuspendableAnswer {
                delay(takes)
                PaykitCoveredOnWake()
            }

            val read = service.openForWake { wallet }

            assertEquals(listOf(open.id), read?.requests?.map { it.id })
            assertEquals(takes.isInfinite(), read?.requests?.single()?.awaitsAutomaticPayment)
            val uncertain = if (takes.isFinite()) emptySet() else setOf(PaykitIncomingRequest.key(open.id))
            assertEquals(uncertain, read?.mayBeCovered)
            assertEquals(true, read?.hasAll)
            assertEquals(listOf("allowance:a"), read?.offers?.allowances?.waiting?.map { it.key })
        }
    }

    @Test
    fun `a wake reads the rest though the subscriptions never answer, also after slow requests`() = test {
        stubWakeEnrollment()
        val wallet = mock<NativeWallet>()
        val report = report()
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(wallet.requests()).doSuspendableAnswer {
            delay(PaykitWakeRead.REST_TIMEOUT * 2)
            requestList()
        }
        whenever(wallet.recurringRequests()).doSuspendableAnswer { awaitCancellation() }
        whenever(settingsStore.areAllowancesEnabled).thenReturn(MutableStateFlow(true))
        whenever(allowances.listed(wallet)).doSuspendableAnswer {
            delay(1.seconds)
            PaykitListedAllowances(listOf(allowance("a")), hasAll = true)
        }

        val read = createSut(testDispatcher).openForWake { wallet }

        assertEquals(listOf("allowance:a"), read?.offers?.allowances?.waiting?.map { it.key })
        assertEquals(true, read?.hasAll)
        assertEquals(false, read?.offers?.hasAll)
    }

    @Test
    fun `a wake while a wipe is pending opens nothing`() = test {
        stubWakeEnrollment()
        whenever(keychain.loadWipePending()).thenReturn("{}")
        var loads = 0

        assertNull(
            sut.openForWake {
                loads++
                mock<NativeWallet>()
            },
        )
        assertEquals(0, loads)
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
        // Undecided, or the payee would hear that this wallet can use none of them.
        val candidate =
            EndpointCandidate(3u, "endpoint", "payload", EndpointSource.PRIVATE_PAYMENT_LIST, PaidFor.UNREQUESTED)
        val selected = wake.selectEndpoints(listOf(candidate), mock<Amount>())
        assertEquals(emptyList(), selected.payable)
        assertIs<MethodException.NotSubmitted>(selected.undecided.single { it.id == 3u }.error)
        assertNull(wake.payment("attempt"))
        verifyBlocking(method) { payment("attempt") }
        verifyBlocking(method, never()) { pay(any()) }
    }

    /** The lists as kept on disk, with one that the app [givenBy] gave Alice. */
    private fun keptLists(givenBy: String, service: () -> PaykitWalletService): PaykitContactLists {
        whenever(store.file(any())).thenReturn(folder.root.resolve("lists.json"))
        whenever(store.writeFile(any())).thenAnswer { it.getArgument<() -> Unit>(0)() }
        val list = PaykitContactList(address = "bcrt1qaddress1", madeAtMs = 0, isSent = true)
        folder.root.resolve("lists.json").writeText(
            Json.encodeToString(PaykitContactListsRecord(appId = givenBy, lists = mapOf(ALICE to list)))
        )
        return PaykitContactLists(
            store = store,
            walletService = Lazy { service() },
            addressReservationRepo = Lazy { mock() },
            lightningRepo = Lazy { mock() },
            sparkRepo = Lazy { mock() },
            activityRepo = Lazy { mock() },
            backupRepo = Lazy { mock() },
            requests = Lazy { requests },
            pubkyStore = mock(),
            keychain = keychain,
            json = Json,
        )
    }

    private suspend fun installedWallet(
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
        var saved: String? = Json.encodeToString(state)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenAnswer { saved }
        whenever(keychain.delete(Keychain.Key.PAYKIT_ENROLLMENT.name)).doSuspendableAnswer { saved = null }
        whenever(store.exists).thenReturn(true)
        whenever(pubkyService.sessionSecret(ALICE)).thenReturn(ownSession)
        val wallet = mock<NativeWallet>()
        whenever(wallet.appId()).thenReturn(byteArrayOf(1, 2))
        service.loadInstalled = { wallet }
        return wallet
    }

    private suspend fun stubWakeEnrollment() {
        whenever(automaticPayments.coveredOnWake(any(), any(), any())).thenReturn(PaykitCoveredOnWake())
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY)
        whenever(pubkyService.publicKeyFromSecret(SECRET_KEY)).thenReturn(ALICE)
        whenever(pubkyRepo.ensureDispatchSession(eq(SECRET_KEY), any())).thenReturn(Result.success(Unit))
        val state = PaykitEnrollmentState("ref", "key", "auth", "0102", PaykitEnrollmentState.SCOPES, identity = ALICE)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_ENROLLMENT.name)).thenReturn(Json.encodeToString(state))
        whenever(store.exists).thenReturn(true)
    }

    private fun request(payee: ByteArray, status: OneTimeRequestStatus): OneTimeRequest {
        val id = RequestId(payee, ByteArray(32) { if (payee.contentEquals(BOB_BYTES)) 2 else 1 })
        return mock<OneTimeRequest> {
            on { this.id } doReturn id
            on { amount } doReturn PaykitBitcoin.amount(1_000uL)
            on { paymentReference } doReturn ""
            on { this.status } doReturn status
        }
    }

    /** Reads the feed once, with all that follows the read. */
    private suspend fun readOnce(wallet: NativeWallet): Boolean = sut.readFeedOnce(wallet, PaykitSendPasses()) {
        sut.followRead(wallet, it)
        sut.publish(wallet, it)
    }

    /** A test on virtual time that leaves a wallet open, whose sending passes would never end. */
    private fun feedTest(block: suspend TestScope.() -> Unit) = test {
        try {
            block()
        } finally {
            created.forEach { it.shutdown() }
        }
    }

    private fun createSut(
        ioDispatcher: CoroutineDispatcher,
        contactLists: PaykitContactLists = this.contactLists,
        usdtContacts: PaykitUsdtContacts = this.usdtContacts,
        storeBackups: PaykitStoreBackups = this.storeBackups,
        requests: PaykitWalletRequests = this.requests,
        legacyBackup: PaykitLegacyBackupStore = this.legacyBackup,
        timeSource: TimeSource = TimeSource.Monotonic,
    ) = PaykitWalletService(
        store = store,
        pubkyService = pubkyService,
        keychain = keychain,
        json = Json,
        pubkyRepo = Lazy { pubkyRepo },
        lightningRepo = Lazy { lightningRepo },
        requests = Lazy { requests },
        rails = Lazy { rails },
        usdtRail = Lazy { mock<PaykitUsdtLiveRail>() },
        paymentChecks = Lazy { paymentChecks },
        usdtContacts = Lazy { usdtContacts },
        receipts = Lazy { receipts },
        contactLists = Lazy { contactLists },
        locksReaders = Lazy { locksReaders },
        walletBackup = walletBackup,
        publicEndpoints = Lazy { publicEndpoints },
        allowances = Lazy { allowances },
        automaticPayments = Lazy { automaticPayments },
        requestPresenter = Lazy { requestPresenter },
        reminders = Lazy { reminders },
        requestNotifications = requestNotifications,
        keepContactPaymentsOn = Lazy { keepContactPaymentsOn },
        pushRegistration = Lazy { pushRegistration },
        sharedPubkyClient = sharedPubkyClient,
        backedUpRecords = Lazy { backedUpRecords },
        leftRecords = Lazy { leftRecords },
        storeBackups = storeBackups,
        storeBackupStore = storeBackupStore,
        legacyBackup = legacyBackup,
        settingsStore = settingsStore,
        accountLoss = accountLoss,
        timeSource = timeSource,
        ioDispatcher = ioDispatcher,
    ).apply {
        isInUse = true
        created += this
    }
}
