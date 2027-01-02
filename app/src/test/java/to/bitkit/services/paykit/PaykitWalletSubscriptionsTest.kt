package to.bitkit.services.paykit

import com.synonym.paykit.AcceptOptions
import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.DeliveryEvent
import com.synonym.paykit.DispatchRefusal
import com.synonym.paykit.DispatchRefusalKind
import com.synonym.paykit.InboxEvent
import com.synonym.paykit.ListEndpoint
import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PayeeActivityList
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.PayeeStatus
import com.synonym.paykit.PaymentDecision
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOptions
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentRefusal
import com.synonym.paykit.PaymentResult
import com.synonym.paykit.PaymentStage
import com.synonym.paykit.PeriodView
import com.synonym.paykit.Receipt
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestList
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.RefusalKind
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestDraft
import com.synonym.paykit.RequestId
import com.synonym.paykit.SentMessage
import com.synonym.paykit.SentRequest
import com.synonym.paykit.ShownDestination
import com.synonym.paykit.StoppedBy
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.PubkyContactError
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Done
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.test.memoryKeychain
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** The subscriptions a wallet pays and sells: their proposals, acceptance and Billing Periods. */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass")
class PaykitWalletSubscriptionsTest {
    companion object {
        private val PAYER_BYTES = ByteArray(32) { 4 }
        private val PAYER = checkNotNull(PubkyPublicKeyFormat.fromBytes(PAYER_BYTES))
        private val HASH = ByteArray(32) { 9 }
        private val RECORD = ByteArray(8) { 7 }
        private val IDENTITY = ByteArray(32) { 5 }
        private val REQUEST_KEY = PaykitIncomingRequest.key(RequestId(PAYER_BYTES, HASH))

        /** The JVM class holding Paykit's top-level functions, which Kotlin cannot name. */
        private const val PAYKIT_FUNCTIONS_CLASS = "com.synonym.paykit.PaykitKt"
        private const val DAY = 86_400_000L
        private const val ATTEMPT_ID = "attempt"
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val wallet = mock<NativeWallet>()
    private val stage = PaykitPaymentPlans()
    private val orderPayments = mock<PaykitOrderPayments>()
    private val keychainValues = mutableMapOf<String, String>()
    private val walletBackup = PaykitWalletBackupStore(memoryKeychain(keychainValues), Json)
    private val plan = PaykitPaymentPlan(PaykitMethodAttempt.Rail.LIGHTNING, amountSats = 5uL)
    private val reviewed = PaykitDestination(
        appId = "aa",
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = "payload",
        payloadHash = "bb",
        amount = PaykitBitcoin.amount(5uL),
    )
    private var nowMs = 0L
    private var storeChanges = 0
    private var onStoreChange: () -> Unit = {}

    /** Whether the feed is read at once, for each failed call that can have left a message. */
    private val messagesLeft = mutableListOf<Boolean>()
    private var onMessageLeft: () -> Unit = {}
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(nowMs)
    }
    private var steps = 0L
    private val underWay = PaykitActionsUnderWay(nowMs = { steps++ })
    private lateinit var orders: PaykitJsonFile<List<PaykitSentRequest>>
    private lateinit var sut: PaykitWalletRequests

    private val receipts by lazy {
        PaykitReceipts(
            PaykitJsonFile(File(folder.root, "receipts.json"), ListSerializer(PaykitReceipt.serializer())) {
                emptyList()
            },
        )
    }

    @Before
    fun setUp() {
        orders = PaykitJsonFile(File(folder.root, "sent.json"), ListSerializer(PaykitSentRequest.serializer())) {
            emptyList()
        }
        val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
        whenever { wallet.receive() }.thenReturn(report)
        whenever { wallet.identity() }.thenReturn(IDENTITY)
        whenever { wallet.payments() }.thenReturn(emptyList())
        whenever { wallet.paymentOutcomes() }.thenReturn(emptyList())
        whenever { wallet.requests() }.thenReturn(requestList())
        whenever { wallet.recurringRequests() }.thenReturn(recurringRequestList())
        wallet.stubFromLists()
        whenever { wallet.blockedCounterparties() }.thenReturn(emptyList())
        whenever { wallet.acceptSubscription(any(), anyOrNull()) }
            .thenReturn(SentMessage("message", MessageDelivery.Queued(0uL, null)))
        whenever { orderPayments.find(any()) }.thenReturn(emptyMap())
        sut = createSut()
    }

    private fun createSut(
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        isPaused: () -> Boolean = { false },
        openWallet: () -> NativeWallet? = { wallet },
        scheduleReminders: suspend (suspend () -> List<PaykitIncomingRequest>) -> Unit = {},
        isReconciledSinceLoss: (NativeWallet) -> Boolean = { true },
        leaveToUser: (String, () -> Boolean) -> Unit = { _, _ -> },
        markDeclined: suspend (PaykitIncomingRequest) -> Unit = {},
    ) = PaykitWalletRequests(
        isPaused = isPaused,
        wallet = openWallet,
        orders = orders,
        journal = PaykitMethodJournal(
            PaykitJsonFile(File(folder.root, "journal.json"), ListSerializer(PaykitMethodAttempt.serializer())) {
                emptyList()
            },
        ),
        ledger = PaykitJsonFile(
            File(folder.root, "outcomes.json"),
            MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
        ) { emptyMap() },
        walletBackup = walletBackup,
        plans = stage,
        effects = { null },
        usdtAddress = { "0xabc" },
        orderPayments = orderPayments,
        receipts = receipts,
        rails = { mock() },
        ioDispatcher = ioDispatcher,
        clock = clock,
        scheduleReminders = scheduleReminders,
        onStoreChanged = {
            storeChanges++
            onStoreChange()
        },
        onMessageLeft = {
            messagesLeft += it
            onMessageLeft()
        },
        isReconciledSinceLoss = isReconciledSinceLoss,
        underWay = underWay,
        leaveToUser = leaveToUser,
        markDeclined = markDeclined,
    )

    @Test
    fun `a subscription is proposed with its terms and metadata and names no invoice or address`() = runTest {
        var draft: RequestDraft? = null
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            draft = it.getArgument<RequestDraft>(1)
            SentRequest("msg", mock<MessageDelivery>(), RequestId(PAYER_BYTES, HASH))
        }
        whenever(wallet.appId()).thenReturn(byteArrayOf(1, 2))
        nowMs = DAY

        val sent = sut.sendSubscription(
            PAYER,
            PaykitSubscriptionDraft(
                amount = PaykitAmount(PaykitAsset.BTC, 1_000uL),
                name = "Gym",
                description = "Every week",
                frequency = SubscriptionFrequency.WEEKLY,
                expiresIn = 1.days,
                acceptedEndpointIdentifiers = listOf(MethodId.Bolt11.rawValue),
                iconUri = "pubky://icon",
            ),
        ) { true }

        val sentDraft = checkNotNull(draft)
        assertEquals(PaykitBitcoin.amount(1_000uL), sentDraft.amount)
        assertEquals(RequestDestination.Any, sentDraft.destination)
        assertEquals(listOf(MethodId.Bolt11.rawValue), sentDraft.acceptedEndpointIdentifiers)
        assertEquals(SubscriptionFrequency.WEEKLY.recurrence(DAY), sentDraft.recurrence)
        assertEquals((2 * DAY).toULong(), sentDraft.proposalExpiresAtMs)
        assertNull(sentDraft.conversion)
        assertEquals(false, sentDraft.perPeriodEndpoints)
        val metadata = PaykitSubscriptionMetadata.parse(sentDraft.metadataJson?.decodeToString())
        assertEquals(PaykitSubscriptionMetadata(description = "Every week", iconUri = "pubky://icon"), metadata)
        assertEquals("Gym", payeeNote(sentDraft.metadataJson, label = null, sentDraft.paymentReference))
        assertEquals(listOf(sent), orders.load())
        assertNull(sent.appId, "It is paid to what any app of the identity shares")
        assertEquals("Every week", sent.description)
    }

    @Test
    fun `a subscription priced in dollars takes usdt at one dollar`() = runTest {
        var draft: RequestDraft? = null
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            draft = it.getArgument<RequestDraft>(1)
            SentRequest("msg", mock<MessageDelivery>(), RequestId(PAYER_BYTES, HASH))
        }

        val sent = sut.sendSubscription(
            PAYER,
            PaykitSubscriptionDraft(
                amount = PaykitAmount(PaykitAsset.USD, 500uL),
                name = "Gym",
                description = "",
                frequency = SubscriptionFrequency.MONTHLY,
                expiresIn = 1.days,
                acceptedEndpointIdentifiers = listOf(MethodId.UsdtArbitrum.rawValue),
            ),
        ) { true }

        val sentDraft = checkNotNull(draft)
        assertEquals("usd", sentDraft.amount.asset)
        assertEquals(
            RequestConversion.Fixed(listOf(ConversionRate(PaykitAsset.USDT.code, "1"))),
            sentDraft.conversion,
        )
        assertEquals(500uL, sent.usdCents)
        assertEquals(PaykitAmount(PaykitAsset.USD, 500uL), sent.toSubscription()?.amount)

        val received = subscription(acceptedAtMs = null).copy(
            amount = sentDraft.amount,
            acceptedEndpointIdentifiers = sentDraft.acceptedEndpointIdentifiers,
            conversion = sentDraft.conversion,
            status = RecurringRequestStatus.OPEN,
        )
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(received))
        val proposal = sut.recurringRequests().single().toSubscription(isUsdtEnabled = true)
        assertEquals(true, proposal?.isAmountSupported)
    }

    @Test
    fun `only endpoints that serve every period have to be ones that can be paid again`() = runTest {
        val invoice = RequestDestination.Endpoints(listOf(ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, "lnbc1")))
        val proposal = subscription(acceptedAtMs = null).copy(status = RecurringRequestStatus.OPEN)
        suspend fun isSupported(destination: RequestDestination, perPeriodEndpoints: Boolean): Boolean? {
            whenever(wallet.recurringRequests()).thenReturn(
                recurringRequestList(
                    proposal.copy(destination = destination, perPeriodEndpoints = perPeriodEndpoints),
                ),
            )
            sut.notifyChanged()
            return sut.recurringRequests().single().toSubscription(isUsdtEnabled = true)?.isAmountSupported
        }

        assertEquals(false, isSupported(invoice, perPeriodEndpoints = false))
        assertEquals(true, isSupported(invoice, perPeriodEndpoints = true))
        assertEquals(true, isSupported(RequestDestination.Any, perPeriodEndpoints = false))
    }

    @Test
    fun `a proposal Paykit refuses fails and is kept nowhere`() = runTest {
        whenever(wallet.sendRequest(any(), any())).thenAnswer { throw WalletException.NotSent(failure("blocked")) }

        assertFailsWith<WalletException.NotSent> {
            sut.sendSubscription(
                PAYER,
                PaykitSubscriptionDraft(
                    amount = PaykitAmount(PaykitAsset.BTC, 1_000uL),
                    name = "Gym",
                    description = "",
                    frequency = SubscriptionFrequency.WEEKLY,
                    expiresIn = 1.days,
                    acceptedEndpointIdentifiers = listOf(MethodId.Bolt11.rawValue),
                ),
            ) { true }
        }

        assertTrue(orders.load().isEmpty())
    }

    @Test
    fun `a proposal never goes out from a wallet opened after its sign-in ended`() = runTest {
        var isCurrent = true
        val sut = createSut(openWallet = { wallet.also { isCurrent = false } })
        val draft = PaykitSubscriptionDraft(
            amount = PaykitAmount(PaykitAsset.BTC, 1_000uL),
            name = "Gym",
            description = "",
            frequency = SubscriptionFrequency.WEEKLY,
            expiresIn = 1.days,
            acceptedEndpointIdentifiers = listOf(MethodId.Bolt11.rawValue),
        )

        val result = runCatching { sut.sendSubscription(PAYER, draft) { isCurrent } }

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertTrue(orders.load().isEmpty())
        verify(wallet, never()).sendRequest(any(), any())
    }

    @Test
    fun `a proposal Paykit finds too long says so and is kept nowhere`() = runTest {
        val draft = PaykitSubscriptionDraft(
            amount = PaykitAmount(PaykitAsset.BTC, 1_000uL),
            name = "Gym",
            description = "",
            frequency = SubscriptionFrequency.WEEKLY,
            expiresIn = 1.days,
            acceptedEndpointIdentifiers = listOf(MethodId.Bolt11.rawValue),
        )
        val refusals = listOf(
            WalletException.InvalidInput("payment_reference"),
            WalletException.NotSent(failure("message_too_large")),
        )

        for (refusal in refusals) {
            whenever(wallet.sendRequest(any(), any())).thenAnswer { throw refusal }

            assertFailsWith<PaykitRequestsError.SubscriptionTooLong> { sut.sendSubscription(PAYER, draft) { true } }
        }

        assertTrue(orders.load().isEmpty())
    }

    @Test
    fun `a proposal that names no way to be paid never goes out as taking any`() = runTest {
        var accepted: List<String>? = null
        // Paykit refuses an empty list, and takes none at all as any way to pay.
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            accepted = it.getArgument<RequestDraft>(1).acceptedEndpointIdentifiers
            throw WalletException.NotSent(failure("invalid_input"))
        }

        assertFailsWith<WalletException.NotSent> {
            sut.sendSubscription(
                PAYER,
                PaykitSubscriptionDraft(
                    amount = PaykitAmount(PaykitAsset.BTC, 1_000uL),
                    name = "Gym",
                    description = "",
                    frequency = SubscriptionFrequency.WEEKLY,
                    expiresIn = 1.days,
                    acceptedEndpointIdentifiers = emptyList(),
                ),
            ) { true }
        }

        assertEquals(emptyList(), accepted)
    }

    @Test
    fun `a paid period of a recurring request is credited by its own record`() = runTest {
        val periodRecord = ByteArray(8) { 5 }
        val period = periodView(BillingPeriod(0uL, 10uL), record = periodRecord)
        val credited = periodView(BillingPeriod(10uL, 20uL), isCredited = true)
        val recurring = payee(PayeeStatus.ACCEPTED).copy(periods = listOf(period, credited))
        whenever(wallet.payeeActivity()).thenReturn(activityList(recurring))

        sut.followOrders(wallet)

        verify(wallet).confirmPayment(periodRecord, null)
        verify(wallet, never()).confirmPayment(RECORD, null)
        assertTrue(storeChanges > 0, "The credited period asks for a backup of the store")
    }

    @Test
    fun `the payment of a credited period shows its receipt`() = runTest {
        val period = periodView(BillingPeriod(0uL, 10uL))
        val receipt = Receipt(
            record = RECORD,
            payee = IDENTITY,
            requestHash = HASH,
            period = period.billingPeriod,
            attemptId = ATTEMPT_ID,
            messageId = "receipt",
            acceptedAtMs = null,
            paymentReference = null,
            metadataJson = null,
        )
        val credited = period.copy(credited = true, receipt = receipt)
        whenever(wallet.payeeActivity()).thenReturn(
            activityList(payee(PayeeStatus.ACCEPTED).copy(periods = listOf(period))),
            activityList(payee(PayeeStatus.ACCEPTED).copy(periods = listOf(credited))),
        )
        whenever(wallet.confirmPayment(any(), anyOrNull())).thenAnswer {
            sut.onPaymentVerified(ATTEMPT_ID, listOf("HASH"))
            "receipt"
        }

        sut.followOrders(wallet)

        assertEquals(mapOf("hash" to PaykitReceiptStatus.SENDING), receipts.statuses.first())
    }

    @Test
    fun `a subscription canceled at the payer asks for a backup of the store`() = runTest {
        orders.save(listOf(PaykitSentRequest("id", PAYER, 1uL, "", 0L, record = RECORD.toHex())))
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenReturn("message")

        assertFalse(sut.cancelSubscription("id"))

        verify(wallet).cancelSentRequest(RECORD, null)
        assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status)
        assertTrue(storeChanges > 0)
    }

    @Test
    fun `a subscription whose cancel Paykit kept is canceled until nothing waits, and then as its record says`() =
        runTest {
            val ends = listOf(
                PayeeStatus.REQUESTED to PaykitSentRequest.Status.REQUESTED,
                PayeeStatus.ACCEPTED to PaykitSentRequest.Status.ACCEPTED,
                PayeeStatus.REJECTED to PaykitSentRequest.Status.DECLINED,
                PayeeStatus.CANCELLED to PaykitSentRequest.Status.CANCELLED,
            )
            val kept = keptError()
            whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw kept }
            for ((status, expected) in ends) {
                for (isRestarted in listOf(false, true)) {
                    val name = "$status, restarted: $isRestarted"
                    sut = createSut()
                    orders.save(listOf(created()))
                    messagesLeft.clear()
                    whenever(wallet.payeeActivity()).thenReturn(activityList(payee(status)))
                    read()

                    read { assertTrue(sut.cancelSubscription("id"), name) }
                    assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status, name)
                    assertEquals(listOf(true), messagesLeft, name)

                    if (isRestarted) sut = createSut()
                    // Nothing was read yet that could say it.
                    sut.followOrders(wallet)
                    assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status, name)
                    val unfinished = listOf(
                        report(more = true),
                        report(stopped = true),
                        report(keptBatches()),
                        report(keptBatches(), scopeKeysAwaited = true),
                    )
                    for (report in unfinished) {
                        read(report)
                        assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status, name)
                    }

                    read()
                    assertEquals(expected, orders.load().single().status, name)
                    assertFalse(orders.load().single().isCancelKept, name)
                }
            }
        }

    @Test
    fun `a kept cancel ends as its record says also while a key or a record of others is awaited`() = runTest {
        val kept = keptError()
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw kept }
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        for (report in listOf(report(scopeKeysAwaited = true), report(deferred()))) {
            for (isRestarted in listOf(false, true)) {
                sut = createSut()
                orders.save(listOf(created()))
                read(report) { sut.cancelSubscription("id") }
                assertEquals(
                    PaykitSentRequest.Status.CANCELLED,
                    orders.load().single().status,
                    "The read began before the cancel",
                )

                if (isRestarted) sut = createSut()
                read(report)

                assertEquals(PaykitSentRequest.Status.ACCEPTED, orders.load().single().status, "$isRestarted")
                assertFalse(orders.load().single().isCancelKept)
            }
        }
    }

    @Test
    fun `a cancel kept just as the orders follow their records counts until a later read`() = runTest {
        val saved = orders
        saved.save(listOf(created()))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        val kept = keptError()
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw kept }
        var cancelsNext = false
        orders = spy(saved)
        doAnswer {
            if (cancelsNext) {
                cancelsNext = false
                runBlocking { sut.cancelSubscription("id") }
            }
            saved.load()
        }.whenever(orders).load()
        sut = createSut()
        read()

        cancelsNext = true
        sut.followOrders(wallet)

        assertFalse(cancelsNext)
        assertEquals(PaykitSentRequest.Status.CANCELLED, saved.load().single().status)
        assertTrue(saved.load().single().isCancelKept)
        read()
        assertEquals(PaykitSentRequest.Status.ACCEPTED, saved.load().single().status)
    }

    @Test
    fun `a subscription open again after its kept cancel was refused can be canceled again`() = runTest {
        orders.save(listOf(created()))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        read()
        val kept = keptError()
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw kept }
        sut.cancelSubscription("id")
        read()
        assertEquals(PaykitSentRequest.Status.ACCEPTED, orders.load().single().status)

        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenReturn("message")
        sut.cancelSubscription("id")
        read()

        // Its record may be older than the cancel that went out.
        assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status)
    }

    @Test
    fun `a kept cancel that the read asked for at once finds refused leaves the subscription open`() = runTest {
        orders.save(listOf(created()))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        read()
        val kept = keptError()
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw kept }
        // Read to its end before the call that asks for it returns.
        onMessageLeft = { runBlocking { read() } }

        sut.cancelSubscription("id")

        assertEquals(listOf(true), messagesLeft)
        assertEquals(PaykitSentRequest.Status.ACCEPTED, orders.load().single().status)
        assertFalse(orders.load().single().isCancelKept)
    }

    @Test
    fun `a sent subscription its payer canceled before can't be canceled any more, and reads canceled`() = runTest {
        var changes = 0
        val collector = launch(Dispatchers.Unconfined) { sut.changes.collect { changes++ } }
        orders.save(listOf(created(), created().copy(id = "other")).map { it.copy(record = RECORD.toHex()) })
        whenever(wallet.cancelSentRequest(any(), anyOrNull()))
            .thenAnswer { throw WalletException.Permanent(failure("cancelled")) }

        assertFailsWith<PaykitRequestsError.Unavailable> { sut.cancelSubscription("id") }

        val statuses = orders.load().associate { it.id to it.status }
        assertEquals(PaykitSentRequest.Status.CANCELLED, statuses["id"])
        assertEquals(created().status, statuses["other"])
        assertEquals(1, changes)
        collector.cancel()
    }

    @Test
    fun `a cancel of a sent subscription that Paykit didn't keep is an error, and it stays as it was`() = runTest {
        orders.save(listOf(created()))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        read()
        for ((error, isLeft) in mapOf(
            WalletException.OutcomeUnknown(failure("transport_no_answer")) to true,
            WalletException.NotSent(failure("transport")) to false,
            // The payer can still have one whose record isn't found here.
            WalletException.Permanent(failure("not_found")) to false,
        )) {
            messagesLeft.clear()
            whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw error }

            assertEquals<Throwable>(error, assertFailsWith<WalletException> { sut.cancelSubscription("id") })

            assertEquals(PaykitSentRequest.Status.ACCEPTED, orders.load().single().status, "$error")
            assertEquals(listOf(true).takeIf { isLeft }.orEmpty(), messagesLeft, "$error")
        }
    }

    @Test
    fun `a subscription without a record can't be canceled, as it may be on its way, and stays as it was`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        for (order in listOf(created(), created().copy(requestHash = null))) {
            orders.save(listOf(order))

            assertFailsWith<PaykitRequestsError.UnknownRequest> { sut.cancelSubscription("id") }

            assertEquals(listOf(order), orders.load())
        }
        verify(wallet, never()).cancelSentRequest(any(), anyOrNull())
    }

    @Test
    fun `a subscription whose record is first looked up for its cancel confirms no payment then`() = runTest {
        orders.save(listOf(created()))
        val period = periodView(day(0))
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(payee(PayeeStatus.ACCEPTED).copy(periods = listOf(period))))
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenReturn("message")

        assertFalse(sut.cancelSubscription("id"))

        verify(wallet).cancelSentRequest(RECORD, null)
        verify(wallet, never()).confirmPayment(any(), anyOrNull())
        assertEquals(PaykitSentRequest.Status.CANCELLED, orders.load().single().status)
    }

    @Test
    fun `a paid period of a shop's subscription is left for the shop to confirm`() = runTest {
        val period = periodView(BillingPeriod(0uL, 10uL))
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(payee(PayeeStatus.ACCEPTED).copy(label = "shop", periods = listOf(period))))

        sut.followOrders(wallet)

        verify(wallet, never()).confirmPayment(any(), anyOrNull())
    }

    @Test
    fun `an accepted subscription this identity created is active until it ends, a shop's never here`() = runTest {
        val accepted = payee(PayeeStatus.ACCEPTED)
        listOf(
            accepted to true,
            accepted.copy(label = "shop") to false,
            accepted.copy(status = PayeeStatus.REQUESTED) to false,
            accepted.copy(status = PayeeStatus.CANCELLED) to false,
        ).forEach { (record, isActive) ->
            orders.save(listOf(created()))
            whenever(wallet.payeeActivity()).thenReturn(activityList(record))
            sut.followOrders(wallet)

            assertEquals(setOfNotNull(PAYER.takeIf { isActive }), sut.activeSubscriptions(), "$record")
        }
    }

    @Test
    fun `a subscription the user pays isn't active once it ended, also when its record contradicts itself`() = runTest {
        withDays {
            val running = subscription()
            val ended = running.copy(status = RecurringRequestStatus.ENDED)
            listOf(
                running to true,
                running.copy(divergent = true) to true,
                ended to false,
                ended.copy(divergent = true) to false,
            ).forEach { (request, isActive) ->
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(request))
                sut.notifyChanged()

                assertEquals(setOfNotNull(PAYER.takeIf { isActive }), sut.activeSubscriptions(), "$request")
            }
        }
    }

    @Test
    fun `a subscription that a feed read still under way brought is active, whatever was read before`() = runTest {
        withDays {
            for (clockMoves in listOf(0L, -1L, 1L)) {
                nowMs = DAY / 2
                var subscriptions = recurringRequestList()
                whenever(wallet.recurringRequests()).thenAnswer { subscriptions }
                sut.notifyChanged()
                assertTrue(sut.receivedRequests().isEmpty())
                assertTrue(sut.recurringRequests().isEmpty())
                val answer = CompletableDeferred<Unit>()
                whenever(wallet.receive()).doSuspendableAnswer {
                    subscriptions = recurringRequestList(subscription())
                    answer.await()
                    mock<WalletReceiveReport> { on { events } doReturn emptyList() }
                }
                val receive = launch(Dispatchers.Unconfined) { sut.receive(wallet) }
                nowMs += clockMoves
                clearInvocations(wallet)

                assertEquals(setOf(PAYER), sut.activeSubscriptions(), "$clockMoves")
                assertTrue(receive.isActive)
                sut.receivedRequests()
                verify(wallet).requestLists()
                verify(wallet, never()).payments()

                answer.complete(Unit)
                receive.join()
            }
        }
    }

    @Test
    fun `a subscription of a blocked payer, which the list leaves out, isn't active`() = runTest {
        orders.save(listOf(created()))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        sut.followOrders(wallet)
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))

        assertTrue(sut.sentRequests().isEmpty())
        assertTrue(sut.activeSubscriptions().isEmpty())
    }

    @Test
    fun `a subscription is active once the wallet is up to date, also one only another phone knew`() = runTest {
        nowMs = DAY
        val (sent, draft) = sendMonthly()
        whenever(wallet.payeeActivity())
            .thenReturn(activityList(recordOf(draft).copy(status = PayeeStatus.ACCEPTED)))
        // Asked for here and accepted since, also after a send that ended unclear, or asked for on the other phone.
        val unclear = sent.copy(requestHash = null, msgId = null)
        for (kept in listOf(listOf(sent), listOf(unclear), emptyList())) {
            orders.save(kept)
            assertTrue(sut.activeSubscriptions().isEmpty(), "$kept")

            assertEquals(PaykitFeedReadEnd.COMPLETE, sut.bringUpToDate(wallet))

            assertEquals(setOf(PAYER), sut.activeSubscriptions(), "$kept")
        }
    }

    @Test
    fun `the wallet isn't up to date while a subscription may have gone out, which its one read decides`() = runTest {
        nowMs = DAY
        val (sent, draft) = sendMonthly()
        val unclear = sent.copy(requestHash = null, msgId = null)
        val end = report()
        val stopped = report(stopped = true)
        var reads = 0
        whenever(wallet.receive()).thenAnswer { if (reads++ == 0) end else stopped }
        suspend fun broughtUpToDate(order: PaykitSentRequest, activity: PayeeActivityList): PaykitFeedReadEnd {
            orders.save(listOf(order))
            whenever(wallet.payeeActivity()).thenReturn(activity)
            reads = 0
            return sut.bringUpToDate(wallet).also { assertEquals(1, reads) }
        }

        // The record that can't be opened may be the subscription's, accepted by now.
        val unread = activityList(leftOut = 1uL)
        assertEquals(PaykitFeedReadEnd.INCOMPLETE, broughtUpToDate(unclear, unread))
        assertEquals(PaykitFeedReadEnd.COMPLETE, broughtUpToDate(unclear.copy(frequency = null), unread))

        val accepted = activityList(recordOf(draft).copy(status = PayeeStatus.ACCEPTED), leftOut = 1uL)
        assertEquals(PaykitFeedReadEnd.COMPLETE, broughtUpToDate(unclear, accepted))
        assertEquals(setOf(PAYER), sut.activeSubscriptions())

        assertEquals(PaykitFeedReadEnd.COMPLETE, broughtUpToDate(unclear, activityList()))
        assertEquals(PaykitSentRequest.Status.FAILED, orders.load().single().status)
    }

    @Test
    fun `a subscription canceled here isn't active while the payer's app hasn't answered`() = runTest {
        orders.save(listOf(created().copy(status = PaykitSentRequest.Status.CANCELLED)))
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        sut.followOrders(wallet)

        assertTrue(sut.activeSubscriptions().isEmpty())
    }

    @Test
    fun `one the user is subscribing to counts as active until that is over`() = runTest {
        assertEquals(emptySet(), sut.activeSubscriptions())
        val subject: Subject = Subject.Subscription(REQUEST_KEY)

        val accepting = underWay.run(Action.ACCEPT, subject) { sut.activeSubscriptions() }

        assertEquals(setOf(PAYER), accepting?.getOrThrow())
        assertEquals(emptySet(), sut.activeSubscriptions())
        val declining = underWay.run(Action.DECLINE, subject) { sut.activeSubscriptions() }
        assertEquals(emptySet(), declining?.getOrThrow())
    }

    @Test
    fun `an acceptance Paykit keeps for later counts for its contact and the profile until it was sent`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        withDays {
            val open = subscription(acceptedAtMs = null).copy(status = RecurringRequestStatus.OPEN)
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
            whenever(wallet.acceptSubscription(any(), anyOrNull()))
                .thenReturn(SentMessage("message", MessageDelivery.Kept(ByteArray(1))))
            underWay.run(
                action = Action.ACCEPT,
                on = Subject.Subscription(REQUEST_KEY),
                isListed = { it != PaykitSubscriptionAcceptance.Kept },
            ) { sut.subscribe(proposal(day(0))) }
            val accepting = PaykitRunningSubscription(REQUEST_KEY, mayBePaid = true)

            // Nor does a read end that which couldn't send it.
            for (reads in 0..1) {
                assertEquals(setOf(PAYER), sut.activeSubscriptions(), "$reads")
                assertEquals(listOf(accepting), sut.runningSubscriptions().subscriptions, "$reads")
                read(report(keptBatches()))
            }

            read()
            assertEquals(emptySet(), sut.activeSubscriptions(), "It was refused for good")
            assertEquals(emptyList(), sut.runningSubscriptions().subscriptions)
        }
    }

    @Test
    fun `a record without a subscription to show or end here isn't active`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        sut.followOrders(wallet)

        assertTrue(sut.activeSubscriptions().isEmpty())
    }

    @Test
    fun `a subscription the user pays runs until its end is recorded, also with a blocked payee`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        withDays {
            val running = subscription()
            val canceled = running.copy(status = RecurringRequestStatus.CANCELLED)
            val until = SubscriptionFrequency.DAILY.recurrence(0L).copy(endsAt = DAY.toULong())
            val runs = PaykitRunningSubscription(REQUEST_KEY, received = running.id)
            val hidden = runs.copy(isShown = false)
            val expected = listOf(
                running to runs,
                running.copy(divergent = true) to runs,
                running.copy(status = RecurringRequestStatus.HELD) to runs,
                running.copy(recurrence = until) to runs.copy(endsAt = Instant.fromEpochMilliseconds(DAY)),
                running.copy(status = RecurringRequestStatus.BLOCKED) to hidden,
                running.copy(status = RecurringRequestStatus.BLOCKED, periods = listOf(beingPaid(day(0)))) to
                    runs.copy(mayBePaid = true),
                running.copy(periods = listOf(beingPaid(day(0)))) to runs.copy(mayBePaid = true),
                running.copy(periods = listOf(beingPaid(day(0)).copy(beingPaidHere = false))) to
                    runs.copy(mayBePaid = true),
                // Until it is recorded, another app of the user can still pay it.
                canceled to hidden,
                // Its record may only say of a payment that the user accepted it.
                canceled.copy(acceptanceCreatedAtMs = null, periods = listOf(periodView(day(0)))) to hidden,
                canceled.copy(stoppedBy = StoppedBy.PAYER) to null,
                canceled.copy(stoppedBy = StoppedBy.PAYEE) to null,
                // Nor did the user subscribe to a proposal whose decline isn't recorded.
                canceled.copy(acceptanceCreatedAtMs = null) to null,
                running.copy(status = RecurringRequestStatus.ENDED) to null,
                running.copy(status = RecurringRequestStatus.OPEN, acceptanceCreatedAtMs = null) to null,
                // The Subscriptions screen can't show it.
                running.copy(amount = Amount("doge", "1")) to null,
            )
            for ((request, subscription) in expected) {
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(request))
                sut.notifyChanged()

                val found = sut.runningSubscriptions()

                assertEquals(listOfNotNull(subscription), found.subscriptions, "$request")
                assertTrue(found.isWhole)
            }
        }
    }

    @Test
    fun `a period paid while a request is still open to pay moves the reminders`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription()))
        withDays {
            nowMs = DAY + 1
            val paid = PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")), emptyList())
            whenever(wallet.payPeriod(any(), any(), any())).thenReturn(paid)
            val scheduled = mutableListOf<List<PaykitIncomingRequest>>()
            val sut = createSut(scheduleReminders = { scheduled.add(it()) })
            val open = launch(Dispatchers.Unconfined) {
                sut.whileOpen(MutableStateFlow(Unit), flowOf(true)) { true }
            }

            sut.payPeriod(duePeriod(day(1)), plan, reviewed) { true }

            assertEquals(1, scheduled.size)
            open.cancel()
        }
    }

    @Test
    fun `a payment of a running subscription may have gone out until its period is shown as paid`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        suspend fun mayBePaid(vararg periods: PeriodView): Boolean {
            val request = subscription().copy(periods = periods.toList())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(request))
            sut.notifyChanged()
            return sut.runningSubscriptions().subscriptions.single().mayBePaid
        }
        withDays {
            nowMs = DAY + 1
            val paid = PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")), emptyList())
            var isUnderWay = false
            whenever(wallet.payPeriod(any(), any(), any())).doSuspendableAnswer {
                isUnderWay = mayBePaid(periodView(day(0)))
                paid
            }

            sut.payPeriod(duePeriod(day(1)), plan, reviewed) { true }

            assertTrue(isUnderWay)
            assertTrue(mayBePaid(periodView(day(0))))
            assertFalse(mayBePaid(periodView(day(0)), periodView(day(1))))
            assertTrue(mayBePaid(periodView(day(0)), periodView(day(1)), beingPaid(day(2))))
            assertTrue(mayBePaid(periodView(day(1)), beingPaid(day(2)).copy(beingPaidHere = false)))
        }
    }

    @Test
    fun `a subscription this identity created runs until it is canceled, also with a blocked payer`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        val runs = PaykitRunningSubscription("id")
        orders.save(listOf(created()))
        sut.followOrders(wallet)
        assertEquals(listOf(runs), sut.runningSubscriptions().subscriptions)

        whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
        sut.notifyChanged()
        assertEquals(listOf(runs.copy(isShown = false)), sut.runningSubscriptions().subscriptions)

        sut.cancelSubscription("id")
        assertEquals(emptyList(), sut.runningSubscriptions().subscriptions)
    }

    @Test
    fun `one the user is subscribing to counts as running until that is over, and can't be ended before`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        withDays {
            val open = subscription().copy(status = RecurringRequestStatus.OPEN, acceptanceCreatedAtMs = null)
            val accepting = PaykitRunningSubscription(REQUEST_KEY, mayBePaid = true)
            val subject: Subject = Subject.Subscription(REQUEST_KEY)
            for (listed in listOf(listOf(open), listOf(subscription()), emptyList())) {
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(*listed.toTypedArray()))
                sut.notifyChanged()
                val answer = CompletableDeferred<Unit>()
                val action = async(start = CoroutineStart.UNDISPATCHED) {
                    underWay.run(Action.ACCEPT, subject) { answer.await() }
                }

                val found = sut.runningSubscriptions().subscriptions
                answer.complete(Unit)
                action.await()

                assertEquals(listOf(accepting), found)
                val left = sut.runningSubscriptions().subscriptions
                assertEquals(listed.filter { it != open }.map { it.id }, left.map { it.received })
                assertTrue(left.none { it.mayBePaid })
            }

            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
            sut.notifyChanged()
            underWay.run(Action.ACCEPT, subject) { error("Refused") }
            assertEquals(emptyList(), sut.runningSubscriptions().subscriptions, "one that failed")
            underWay.run(Action.DECLINE, subject) {
                assertEquals(emptyList(), sut.runningSubscriptions().subscriptions)
            }
        }
    }

    @Test
    fun `a record that can't be opened may be one more running subscription`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList())
        assertTrue(sut.runningSubscriptions().isWhole)

        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(leftOut = 1uL))
        sut.notifyChanged()
        assertFalse(sut.runningSubscriptions().isWhole)

        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList())
        whenever(wallet.payeeActivity()).thenReturn(activityList(leftOut = 1uL))
        sut.notifyChanged()
        assertFalse(sut.runningSubscriptions().isWhole)

        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(complete = false))
        sut.notifyChanged()
        assertFailsWith<PaykitRequestsError.RecordsNotListed> { sut.runningSubscriptions() }
    }

    @Test
    fun `a running subscription ends on the side it is on, and one that ended before is no error`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenReturn("message")
        orders.save(listOf(created()))
        val request = RequestId(PAYER_BYTES, HASH)
        val received = PaykitRunningSubscription(REQUEST_KEY, received = request)
        val created = PaykitRunningSubscription("id")

        assertNull(sut.end(received, wallet))
        assertEquals("message", sut.end(created, wallet))

        verify(wallet).cancelRequest(request, null)
        verify(wallet).cancelSentRequest(RECORD, null)

        val ended = WalletException.Permanent(failure("cancelled"))
        whenever(wallet.cancelRequest(any(), anyOrNull())).thenAnswer { throw ended }
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw ended }
        assertNull(sut.end(received, wallet))
        assertNull(sut.end(created, wallet))

        val refused = WalletException.NotSent(failure("transport"))
        whenever(wallet.cancelRequest(any(), anyOrNull())).thenAnswer { throw refused }
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw refused }
        assertFailsWith<WalletException.NotSent> { sut.end(received, wallet) }
        assertFailsWith<WalletException.NotSent> { sut.end(created, wallet) }
    }

    @Test
    fun `a running subscription ends in the wallet it was found in, though another opened meanwhile`() = runTest {
        orders.save(listOf(created().copy(record = RECORD.toHex())))
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenReturn("message")
        val other = mock<NativeWallet>()
        val sut = createSut(openWallet = { other })
        val request = RequestId(PAYER_BYTES, HASH)

        sut.end(PaykitRunningSubscription(REQUEST_KEY, received = request), wallet)
        // What is saved is the next identity's by now, so nothing is noted there.
        assertFailsWith<PaykitWalletClosedError> { sut.end(PaykitRunningSubscription("id"), wallet) }

        verify(wallet).cancelRequest(request, null)
        verify(wallet).cancelSentRequest(RECORD, null)
        verify(other, never()).cancelRequest(any(), anyOrNull())
        verify(other, never()).cancelSentRequest(any(), anyOrNull())
    }

    @Test
    fun `a cancel by hand is on its way until the payer's server has it, also once the app was closed`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenReturn("message")
        orders.save(listOf(created()))
        assertFalse(sut.isCancelOnItsWay(wallet))

        sut.cancelSubscription("id")

        // Only its file is left.
        orders = PaykitJsonFile(File(folder.root, "sent.json"), ListSerializer(PaykitSentRequest.serializer())) {
            emptyList()
        }
        val opened = createSut()
        val deliveries = listOf(
            MessageDelivery.Kept(ByteArray(1)) to true,
            MessageDelivery.Queued(1uL, null) to true,
            MessageDelivery.WaitingForAdmission(1uL, 1uL) to true,
            MessageDelivery.CertificateNotCurrent(1uL, 1uL) to true,
            MessageDelivery.Other to true,
            MessageDelivery.Accepted(1uL) to false,
            MessageDelivery.Failed("expired", 1uL) to true,
            null to false,
        )
        for ((delivery, isOnItsWay) in deliveries) {
            whenever(wallet.messageDelivery("message")).thenReturn(delivery)

            assertEquals(isOnItsWay, opened.isCancelOnItsWay(wallet), "$delivery")

            // One just sent has to arrive.
            val hasArrived = delivery is MessageDelivery.Accepted
            assertEquals(!hasArrived, opened.isCancelOnItsWay(wallet, justSent = setOf("message")), "$delivery")
        }
    }

    @Test
    fun `a cancel that failed for good is on its way until 30 days after it was made`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenReturn("message")
        orders.save(listOf(created()))
        val canceledAtMs = 100 * DAY
        nowMs = canceledAtMs
        sut.cancelSubscription("id")
        // Paykit takes no second one, so that doesn't count.
        nowMs += DAY
        whenever(wallet.cancelSentRequest(any(), anyOrNull()))
            .thenAnswer { throw WalletException.Permanent(failure("cancelled")) }
        assertFailsWith<PaykitRequestsError.Unavailable> { sut.cancelSubscription("id") }

        // One saved without its time counts from when it failed.
        val failedAtMs = canceledAtMs + 10 * DAY
        whenever(wallet.messageDelivery("message")).thenReturn(MessageDelivery.Failed("refused", failedAtMs.toULong()))
        val saved = orders.load().single()
        for ((order, sinceMs) in listOf(saved to canceledAtMs, saved.copy(cancelSentAtMs = null) to failedAtMs)) {
            orders.save(listOf(order))
            // The clock can be set back.
            val expected = listOf(
                0L to true,
                sinceMs - 1 to true,
                sinceMs to true,
                sinceMs + 30 * DAY - 1 to true,
                sinceMs + 30 * DAY to false,
            )
            for ((atMs, isOnItsWay) in expected) {
                nowMs = atMs
                assertEquals(isOnItsWay, sut.isCancelOnItsWay(wallet), "$atMs, since $sinceMs")
                assertEquals(isOnItsWay, sut.isCancelOnItsWay(wallet, justSent = setOf("message")), "Just sent, $atMs")
            }
        }
    }

    @Test
    fun `a cancel whose way can't be looked up counts as on its way`() = runTest {
        orders.save(listOf(created().copy(status = PaykitSentRequest.Status.CANCELLED, cancelMsgId = "message")))
        whenever(wallet.messageDelivery("message"))
            .thenAnswer { throw WalletException.RetryLater(failure("transport_no_answer")) }

        assertTrue(sut.isCancelOnItsWay(wallet))
    }

    @Test
    fun `a cancel that Paykit kept is on its way until a read of the feed decides it`() = runTest {
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        orders.save(listOf(created()))
        read()
        val kept = keptError()
        whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw kept }

        assertNull(sut.end(PaykitRunningSubscription("id"), wallet))

        assertTrue(sut.isCancelOnItsWay(wallet))
        assertEquals(emptyList(), sut.runningSubscriptions().subscriptions)

        // Refused for good, so its payer has it still.
        read()
        assertFalse(sut.isCancelOnItsWay(wallet))
        assertEquals(listOf("id"), sut.runningSubscriptions().subscriptions.map { it.id })
    }

    @Test
    fun `the message of a cancel stays with its subscription, and one saved without it still loads`() = runTest {
        val canceled = created().copy(status = PaykitSentRequest.Status.CANCELLED, record = RECORD.toHex())
        orders.save(listOf(canceled))
        val file = File(folder.root, "sent.json")
        assertFalse("cancelMsgId" in file.readText())
        assertFalse("cancelSentAtMs" in file.readText())
        fun load() = PaykitJsonFile(file, ListSerializer(PaykitSentRequest.serializer())) { emptyList() }.load()
        assertEquals(listOf(canceled), load())

        val sent = canceled.copy(cancelMsgId = "message", cancelSentAtMs = DAY)
        orders.save(listOf(sent))
        assertEquals(listOf(sent), load())

        // A wallet backup has no subscription in it, and the records it is restored with say nothing of the message.
        val backup = sut.backup()
        assertTrue(backup.isEmpty())
        sut.restore(backup.mapNotNull { (id, request) -> request.toOrder(id) }, wallet)
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.CANCELLED)))
        sut.followOrders(wallet)
        assertEquals("message", orders.load().single().cancelMsgId)
        assertEquals(DAY, orders.load().single().cancelSentAtMs)
    }

    @Test
    fun `a subscription canceled here stays so until the payer's app answers, one the payer ended reads canceled`() {
        val order = created()
        val canceled = order.copy(status = PaykitSentRequest.Status.CANCELLED)

        assertEquals(
            PaykitSentRequest.Status.CANCELLED,
            PaykitWalletRequests.status(payee(PayeeStatus.ACCEPTED), canceled),
        )
        assertEquals(
            PaykitSentRequest.Status.ACCEPTED,
            PaykitWalletRequests.status(payee(PayeeStatus.ACCEPTED), order),
        )
        assertEquals(
            PaykitSentRequest.Status.CANCELLED,
            PaykitWalletRequests.status(payee(PayeeStatus.CANCELLED), order),
        )
        assertEquals(
            PaykitSentRequest.Status.DECLINED,
            PaykitWalletRequests.status(payee(PayeeStatus.REJECTED), order),
        )
    }

    @Test
    fun `subscribing accepts the subscription and returns the payment due now, which it leaves unpaid`() = runTest {
        withDays {
            val scheduled = mutableListOf<List<PaykitIncomingRequest>>()
            val sut = createSut(scheduleReminders = { scheduled.add(it()) })
            nowMs = 2 * DAY + 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(acceptedAtMs = nowMs)))

            val due = sut.subscribed(proposal(day(2)))

            verify(wallet).acceptSubscription(any(), isNull())
            assertEquals(day(2), due?.request?.period)
            assertEquals(true, due?.request?.isPayable)
            assertEquals(1, scheduled.size)
            assertTrue(storeChanges > 0, "The subscription asks for a backup of the store")
            verify(wallet, never()).payPeriod(any(), any(), any())
        }
    }

    @Test
    fun `subscribing reads no payments, as neither its reminders nor its first payment show one`() = runTest {
        withDays {
            val sut = createSut(scheduleReminders = { it() })
            nowMs = 2 * DAY + 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(acceptedAtMs = nowMs)))

            assertEquals(day(2), sut.subscribed(proposal(day(2)))?.request?.period)

            verify(wallet, never()).payments()
        }
    }

    @Test
    fun `where the first payment goes is read before the acceptance that approves it`() = runTest {
        withDays {
            nowMs = 2 * DAY + 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(acceptedAtMs = nowMs)))
            whenever(wallet.periodDestinationPreview(any(), any(), any())).thenReturn(listOf(shown()))

            val first = sut.subscribed(proposal(day(2)))

            assertEquals(listOf(reviewed), first?.destinations)
            inOrder(wallet) {
                verify(wallet).periodDestinationPreview(any(), eq(day(2)), any())
                verify(wallet).acceptSubscription(any(), isNull())
            }
        }
    }

    @Test
    fun `a subscription accepted once its next period started reads where that one goes anew`() = runTest {
        withDays {
            nowMs = 2 * DAY + 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(acceptedAtMs = nowMs)))
            whenever(wallet.periodDestinationPreview(any(), any(), any())).thenReturn(listOf(shown()))

            val first = sut.subscribed(proposal(day(1)))

            assertEquals(day(2), first?.request?.period)
            assertNull(first?.destinations)
        }
    }

    // The payee's cancellation can wait to be judged until the payment asks for it.
    @Test
    fun `a subscription canceled before its first payment is refused it and isn't active any more`() = runTest {
        withDays {
            nowMs = 2 * DAY + 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(acceptedAtMs = nowMs)))
            whenever(wallet.periodDestinationPreview(any(), any(), any())).thenReturn(listOf(shown()))
            val first = checkNotNull(sut.subscribed(proposal(day(2))))
            assertEquals(PaykitSubscription.State.ACTIVE, sut.recurringRequests().single().toSubscription()?.state)
            val canceled = subscription(acceptedAtMs = nowMs).copy(status = RecurringRequestStatus.CANCELLED)
            whenever(wallet.payPeriod(any(), any(), any())).doSuspendableAnswer {
                doReturn(recurringRequestList(canceled)).whenever(wallet).recurringRequests()
                PaymentResult(PaymentDecision.Error(WalletException.Permanent(failure("cancelled"))), emptyList())
            }

            val payment = sut.payPeriod(first.request, plan, reviewed) { true }

            assertEquals(PaykitPayment(PaykitPayResult.Refused("cancelled"), attempt = null), payment)
            assertEquals(PaykitSubscription.State.CANCELED, sut.recurringRequests().single().toSubscription()?.state)
            assertTrue(sut.duePayments().none { it.isPayable })
        }
    }

    @Test
    fun `a subscription that tells only once accepted where it is paid is accepted all the same`() = runTest {
        withDays {
            nowMs = 2 * DAY + 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(acceptedAtMs = nowMs)))
            whenever(wallet.periodDestinationPreview(any(), any(), any()))
                .thenAnswer { throw WalletException.NeedsUser(failure("not_subscribed")) }

            val first = sut.subscribed(proposal(day(2)))

            verify(wallet).acceptSubscription(any(), isNull())
            assertEquals(day(2), first?.request?.period)
            assertNull(first?.destinations)
        }
    }

    @Test
    fun `subscribing before the first period starts leaves nothing to pay`() = runTest {
        withDays {
            nowMs = 2 * DAY + 1
            val upcoming = subscription(acceptedAtMs = nowMs)
                .copy(recurrence = SubscriptionFrequency.DAILY.recurrence(4 * DAY))
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(upcoming))

            assertNull(sut.subscribed(proposal(day(4))))
        }
    }

    @Test
    fun `each period missed since the user subscribed is due, also after a restart`() = runTest {
        withDays {
            nowMs = 5 * DAY + 1
            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(subscription(paid = listOf(day(2)), acceptedAtMs = 2 * DAY + 1)))

            val due = createSut().duePayments()

            assertEquals(listOf(day(3), day(4), day(5)), due.map { it.period })
            assertTrue(due.all { it.isPayable })
        }
    }

    @Test
    fun `a subscription Paykit can't open right now goes on, and its due period can't be paid until it opens`() =
        runTest {
            withDays {
                nowMs = DAY + 1
                val subscribed = subscription(paid = listOf(day(0)))
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscribed))
                assertTrue(sut.duePayments().single().isPayable)

                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(leftOut = 1uL))
                sut.notifyChanged()
                val unread = sut.duePayments().single()
                assertEquals(day(1), unread.period)
                assertTrue(unread.isOpen)
                assertFalse(unread.isPayable)
                val listed = sut.recurringRequests().single()
                assertTrue(listed.isRenewing)
                assertEquals(PaykitSubscription.State.ACTIVE, listed.toSubscription()?.state)

                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscribed))
                sut.notifyChanged()
                assertTrue(sut.duePayments().single().isPayable)
            }
        }

    @Test
    fun `while another phone goes on with the wallet a due period is shown, but isn't the user's to pay`() = runTest {
        val sut = createSut(isPaused = { true })
        withDays {
            nowMs = DAY + 1
            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))

            val due = sut.duePayments().single()

            assertTrue(due.isOpen)
            assertFalse(due.isPayable)
            assertEquals(PaykitSubscription.State.ACTIVE, sut.recurringRequests().single().toSubscription()?.state)
        }
    }

    @Test
    fun `a subscription that doesn't say when it was accepted is due from its first paid period, or from now`() =
        runTest {
            withDays {
                nowMs = 5 * DAY + 1
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(acceptedAtMs = null)))
                assertEquals(listOf(day(5)), sut.duePayments().map { it.period })

                nowMs = 6 * DAY + 1
                whenever(wallet.recurringRequests())
                    .thenReturn(recurringRequestList(subscription(paid = listOf(day(3)), acceptedAtMs = null)))
                sut.notifyChanged()
                assertEquals(listOf(day(4), day(5), day(6)), sut.duePayments().map { it.period })
            }
        }

    @Test
    fun `a restored wallet shows its subscriptions before its first read, with no period due until then`() = runTest {
        withDays {
            nowMs = 3 * DAY + 1
            val scheduled = mutableListOf<List<BillingPeriod>>()
            val sut = createSut(scheduleReminders = { read -> scheduled += read().flatMap { it.duePeriods } })
            val subscribed = subscription().copy(periods = listOf(periodView(day(0)), beingPaid(day(2))))
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscribed, complete = false))

            val shown = sut.recurringSoFar().requests.single()
            assertEquals(listOf(day(0)), shown.paidPeriods)
            assertEquals(
                listOf(day(2) to PaykitIncomingRequest.Status.BEING_PAID),
                shown.duePayments().map { it.period to it.status },
            )
            assertEquals(PaykitSubscription.State.ACTIVE, shown.toSubscription()?.state)

            assertFailsWith<PaykitRequestsError.RecordsNotListed> { sut.recurringRequests() }
            assertFailsWith<PaykitRequestsError.RecordsNotListed> { sut.activeSubscriptions() }
            sut.dismiss(duePeriod(day(1)))
            assertEquals(emptyList(), scheduled)
            assertNull(sut.lastSubscriptions())

            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscribed))
            sut.notifyChanged()
            assertEquals(listOf(day(2), day(3)), sut.duePayments().map { it.period })
        }
    }

    @Test
    fun `a look at the proposals goes by a new read, without one of a blocked contact`() = runTest {
        withDays {
            val open = subscription(acceptedAtMs = null)
                .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
            suspend fun listed(list: RecurringRequestList): Pair<List<String>, Boolean> {
                nowMs++
                whenever(wallet.recurringRequests()).thenReturn(list)
                val listed = sut.listedProposals()
                assertEquals(listed.isWhole, withoutPaidWith { sut.recurringForLists() }.hasAll)
                assertEquals(list.entries.map { PaykitIncomingRequest.key(it.id) }.toSet(), listed.listed)
                return listed.entries.map { it.id } to listed.isWhole
            }
            assertEquals(listOf(REQUEST_KEY) to true, listed(recurringRequestList(open)))
            assertEquals(emptyList<String>() to false, listed(recurringRequestList(leftOut = 1uL)))
            assertEquals(emptyList<String>() to true, listed(recurringRequestList(subscription())))
            val incomplete = recurringRequestList(open, complete = false)
            assertFailsWith<PaykitRequestsError.RecordsNotListed> { listed(incomplete) }

            whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
            sut.notifyChanged()
            assertEquals(emptyList<String>() to true, listed(recurringRequestList(open)))
        }
    }

    @Test
    fun `a proposal expires only by a complete list`() = runTest {
        withDays {
            nowMs = 2 * DAY
            val open = subscription(acceptedAtMs = null)
                .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
            for (proposal in listOf(open, open.copy(status = RecurringRequestStatus.EXPIRED))) {
                sut = createSut()
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(proposal, complete = false))
                sut.notifyChanged()
                val shown = sut.recurringSoFar().requests.single().toSubscription()
                assertEquals(PaykitSubscription.State.PROPOSED, shown?.state)

                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(proposal))
                sut.notifyChanged()
                assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.recurringRequests().single().status)
            }
        }
    }

    @Test
    fun `a proposal that expired since the one-time requests were read is read anew, and only once`() = runTest {
        withDays {
            val open = subscription(acceptedAtMs = null)
                .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
            nowMs = DAY / 2
            sut.receivedRequests()

            nowMs = DAY
            repeat(2) {
                assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.recurringRequests().single().status)
            }
            verify(wallet, times(2)).requestLists()
        }
    }

    /** Its record may say that it was accepted. */
    @Test
    fun `a proposal Paykit can't open right now expires only once its record was read since`() = runTest {
        withDays {
            val open = subscription(acceptedAtMs = null)
                .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
            suspend fun shown(list: RecurringRequestList): PaykitSubscription {
                whenever(wallet.recurringRequests()).thenReturn(list)
                sut.notifyChanged()
                val read = sut.recurringForLists()
                return assertNotNull(read.requests.single().toSubscription()).asReadAt(read.atMs)
            }
            nowMs = DAY / 2
            assertFalse(shown(recurringRequestList(open)).isExpired(Instant.fromEpochMilliseconds(nowMs)))

            nowMs = DAY
            val now = Instant.fromEpochMilliseconds(nowMs)
            val kept = shown(recurringRequestList(leftOut = 1uL))
            assertFalse(kept.isExpired(now))
            assertTrue(kept.isProposalVisible(now))
            assertFalse(kept.isProposalActionable(now))

            for (list in listOf(recurringRequestList(open), recurringRequestList(leftOut = 1uL))) {
                assertTrue(shown(list).isExpired(now))
            }
        }
    }

    @Test
    fun `a proposal read by a clock that was ahead isn't expired once its deadline comes with nothing read between`() =
        runTest {
            withDays {
                nowMs = 2 * DAY
                val open = subscription(acceptedAtMs = null)
                    .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
                assertEquals(PaykitIncomingRequest.Status.EXPIRED, sut.recurringRequests().single().status)

                nowMs = DAY
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(leftOut = 1uL))
                sut.notifyChanged()

                val read = sut.recurringForLists()
                val shown = assertNotNull(read.requests.single().toSubscription()).asReadAt(read.atMs)
                assertFalse(shown.isExpired(Instant.fromEpochMilliseconds(nowMs)))
            }
        }

    /** The list was read once for all who ask, such as the reminders, before one of them asks after the expiry. */
    @Test
    fun `a proposal doesn't expire by a list read before that, and is read again at once`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            val open = subscription(acceptedAtMs = null)
                .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
            nowMs = DAY - 1
            sut.readLists(wallet)
            nowMs = DAY
            val now = Instant.fromEpochMilliseconds(nowMs)
            suspend fun shown(): PaykitSubscription {
                val read = sut.recurringForLists()
                return assertNotNull(read.requests.single().toSubscription()).asReadAt(read.atMs)
            }

            val before = shown()
            assertFalse(before.isExpired(now))
            assertFalse(before.isProposalActionable(now))

            advanceTimeBy(1.seconds)
            assertEquals(1, changes)
            assertTrue(shown().isExpired(now))
            advanceTimeBy(1.seconds)
            assertEquals(1, changes)
        }
    }

    /** That read may have begun before the deadline. */
    @Test
    fun `a proposal doesn't expire by a read during which the clock was put right, and is read again at once`() =
        runTest {
            withDays {
                val dispatcher = UnconfinedTestDispatcher(testScheduler)
                sut = createSut(ioDispatcher = dispatcher)
                var changes = 0
                backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
                val open = subscription(acceptedAtMs = null)
                    .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
                whenever(wallet.recurringRequests()).thenAnswer {
                    nowMs = DAY
                    recurringRequestList(open)
                }
                suspend fun isExpired(): Boolean {
                    val read = sut.recurringForLists()
                    val shown = assertNotNull(read.requests.single().toSubscription()).asReadAt(read.atMs)
                    return shown.isExpired(Instant.fromEpochMilliseconds(nowMs))
                }
                nowMs = 2 * DAY

                assertFalse(isExpired())

                advanceTimeBy(1.seconds)
                assertEquals(1, changes)
                assertTrue(isExpired())
                advanceTimeBy(1.seconds)
                assertEquals(1, changes)
            }
        }

    /** The blocked contacts are read after the wallet listed the subscriptions. */
    @Test
    fun `the subscriptions are read again at once when the clock was put right after the wallet listed them`() =
        runTest {
            withDays {
                val dispatcher = UnconfinedTestDispatcher(testScheduler)
                sut = createSut(ioDispatcher = dispatcher)
                var changes = 0
                backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
                val open = subscription(acceptedAtMs = null)
                    .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = (2 * DAY).toULong())
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
                whenever(wallet.blockedCounterparties()).thenAnswer {
                    nowMs = DAY
                    emptyList<ByteArray>()
                }
                nowMs = 3 * DAY
                sut.recurringRequests()

                advanceTimeBy(1.seconds)
                assertEquals(1, changes)
                assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.recurringRequests().single().status)
                advanceTimeBy(1.seconds)
                assertEquals(1, changes)
            }
        }

    @Test
    fun `an accepted proposal isn't expired by a list that isn't complete and is behind its record`() = runTest {
        withDays {
            nowMs = DAY
            val proposal = subscription(acceptedAtMs = null)
                .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
            val held = proposal.copy(status = RecurringRequestStatus.HELD, acceptanceCreatedAtMs = 1uL)
            for (accepted in listOf(subscription(), held)) {
                sut = createSut()
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(accepted))
                assertTrue(sut.recurringRequests().single().isSubscribed)

                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(proposal, complete = false))
                sut.notifyChanged()
                val shown = assertNotNull(sut.recurringSoFar().requests.single().toSubscription())
                assertFalse(shown.isExpired(Instant.fromEpochMilliseconds(nowMs)))
            }
        }
    }

    /** Paykit can still list one as held then, as its last time from the server can be behind the phone's. */
    @Test
    fun `a proposal a whole read showed as expired stays so while Paykit can't open its record`() = runTest {
        withDays {
            val now = Instant.fromEpochMilliseconds(DAY)
            for (status in listOf(RecurringRequestStatus.OPEN, RecurringRequestStatus.HELD)) {
                sut = createSut()
                val proposal = subscription(acceptedAtMs = null)
                    .copy(status = status, proposalExpiresAtMs = DAY.toULong())
                suspend fun isShownExpired(list: RecurringRequestList): Boolean {
                    whenever(wallet.recurringRequests()).thenReturn(list)
                    sut.notifyChanged()
                    val read = sut.recurringForLists()
                    return assertNotNull(read.requests.single().toSubscription()).asReadAt(read.atMs).isExpired(now)
                }
                nowMs = DAY - 1
                assertFalse(isShownExpired(recurringRequestList(proposal)), "$status")
                nowMs = DAY
                assertFalse(isShownExpired(recurringRequestList(leftOut = 1uL)), "$status, read only before that")

                assertTrue(isShownExpired(recurringRequestList(proposal)), "$status")
                assertTrue(isShownExpired(recurringRequestList(leftOut = 1uL)), "$status, read since")
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(proposal, complete = false))
                sut.notifyChanged()
                val soFar = assertNotNull(sut.recurringSoFar().requests.single().toSubscription())
                assertTrue(soFar.isExpired(now), "$status, read since, and the list isn't complete any more")
            }
        }
    }

    /** The order follows its record only after a read, and the list of received requests says nothing of it. */
    @Test
    fun `a sent proposal expires only once its record was read unanswered since`() = runTest {
        orders.save(listOf(created().copy(status = PaykitSentRequest.Status.REQUESTED, expiresAtMs = DAY)))
        val unanswered = payee(PayeeStatus.REQUESTED)
        val now = Instant.fromEpochMilliseconds(DAY)
        fun shownIn(read: PaykitSentRead) =
            assertNotNull(read.requests.single().toSubscription()).asReadAt(read.atMs)
        suspend fun assertShown(isExpired: Boolean, message: String) {
            assertEquals(isExpired, shownIn(sut.sentForLists()).isExpired(now), message)
            sut.recurringRequests()
            val last = assertNotNull(sut.lastSubscriptions()).second
            assertEquals(isExpired, shownIn(last).isExpired(now), "$message, as read last")
        }
        nowMs = DAY - 1
        whenever(wallet.payeeActivity()).thenReturn(activityList(unanswered))
        sut.isHistoryLoading()
        assertShown(isExpired = false, "Read before that")

        nowMs = DAY
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        assertShown(isExpired = false, "Accepted, though the last read since the news doesn't say so")
        // Nothing else says that the read from before was asked again.
        verify(wallet, times(2)).payeeActivity()
        val accepted = shownIn(sut.sentForLists())
        assertTrue(accepted.isCreatedVisible(now))
        assertFalse(accepted.canCancel(now))
        val lists = listOf(
            activityList(unanswered, complete = false) to false,
            activityList(leftOut = 1uL) to false,
            activityList(unanswered, leftOut = 1uL, notLoaded = 1uL) to true,
            activityList(notLoaded = 1uL) to true,
        )
        for ((list, isExpired) in lists) {
            whenever(wallet.payeeActivity()).thenReturn(list)
            sut.notifyChanged()
            assertShown(isExpired, "$list")
        }
    }

    /** The payer may have a proposal whose delivery failed, and may have accepted it in time. */
    @Test
    fun `an undelivered proposal expires only once its record was read unanswered since`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        sut = createSut(ioDispatcher = dispatcher)
        var changes = 0
        backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
        orders.save(
            listOf(
                created().copy(status = PaykitSentRequest.Status.FAILED, record = RECORD.toHex(), expiresAtMs = DAY),
            ),
        )
        val now = Instant.fromEpochMilliseconds(DAY)
        suspend fun isListed(): Boolean {
            val read = sut.sentForLists()
            return assertNotNull(read.requests.single().toSubscription()).asReadAt(read.atMs).isCreatedVisible(now)
        }
        nowMs = DAY - 1
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.REQUESTED)))
        assertTrue(isListed(), "Read before the deadline")

        nowMs = DAY
        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.ACCEPTED)))
        advanceTimeBy(1.seconds)
        assertEquals(1, changes, "An open list is read again at the deadline")
        assertTrue(isListed(), "Accepted, which the order only follows later")

        whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.REQUESTED)))
        sut.notifyChanged()
        assertFalse(isListed(), "Read unanswered since")
    }

    @Test
    fun `a subscription listed before stays while the list isn't complete`() = runTest {
        withDays {
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription()))
            val listed = sut.recurringRequests().single()

            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(complete = false))
            sut.notifyChanged()

            assertEquals(listed.id, sut.recurringSoFar().requests.single().id)
            assertEquals(listOf(listed), sut.lastSubscriptions()?.first?.requests)
        }
    }

    @Test
    fun `a period is dismissed at once while the reminders wait for an allowance's payment`() = runTest {
        withDays {
            nowMs = 3 * DAY + 1
            // As the reminders move one after the other.
            val moving = Mutex()
            val sut = createSut(scheduleReminders = { read -> moving.withLock { read() } })
            val subscribed = subscription(paid = listOf(day(1)), acceptedAtMs = day(1).startsAt.toLong())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscribed))
            val due = sut.duePayments().first()
            sut.notifyChanged()
            sut.expectAutomaticPayment()
            val refresh = launch(start = CoroutineStart.UNDISPATCHED) {
                moving.withLock { readingForReminders { sut.recurringRequests() } }
            }
            assertTrue(refresh.isActive)

            assertNotNull(withTimeoutOrNull(1.seconds) { sut.dismiss(due) })

            assertFalse(sut.isAutomaticPaymentFirst)
            refresh.join()
            assertEquals(listOf(day(3)), sut.duePayments().map { it.period })
        }
    }

    @Test
    fun `dismissing a period waits for no reminders, also as another payment begins meanwhile`() = runTest {
        withDays {
            nowMs = 3 * DAY + 1
            // As the reminders move one after the other.
            val moving = Mutex()
            var moved = 0
            val sut = createSut(
                ioDispatcher = UnconfinedTestDispatcher(testScheduler),
                scheduleReminders = { read -> moving.withLock { read().also { moved++ } } },
            )
            val subscribed = subscription(paid = listOf(day(1)), acceptedAtMs = day(1).startsAt.toLong())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscribed))
            val due = sut.duePayments().first()
            sut.notifyChanged()
            sut.expectAutomaticPayment()
            launch(start = CoroutineStart.UNDISPATCHED) {
                moving.withLock { readingForReminders { sut.recurringRequests() } }
            }
            assertTrue(moving.isLocked)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                sut.changes.first()
                sut.expectAutomaticPayment()
            }

            sut.dismiss(due)

            assertEquals(0, currentTime)
            assertTrue(sut.isAutomaticPaymentFirst)
            assertEquals(0, moved)
            advanceTimeBy(11.seconds)
            assertEquals(1, moved)
        }
    }

    @Test
    fun `declining a request waits for no reminders`() = runTest {
        val reads = CompletableDeferred<Unit>()
        var moved = 0
        val sut = createSut(scheduleReminders = { reads.await().also { moved++ } })

        val declining = launch(start = CoroutineStart.UNDISPATCHED) { sut.decline(RequestId(PAYER_BYTES, HASH)) }
        runCurrent()
        val hasDeclined = declining.isCompleted
        assertEquals(0, moved)
        // Before the check, as a decline that waits for them can't be cancelled and would hang the test.
        reads.complete(Unit)
        declining.join()

        assertTrue(hasDeclined)
        assertEquals(1, moved)
    }

    @Test
    fun `dismissed subscription period stays out of queue after refresh`() = runTest {
        withDays {
            nowMs = 3 * DAY + 1
            val scheduled = mutableListOf<List<BillingPeriod>>()
            val sut = createSut(scheduleReminders = { read -> scheduled += read().flatMap { it.duePeriods } })
            val subscribed = subscription(paid = listOf(day(1)), acceptedAtMs = day(1).startsAt.toLong())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscribed))
            val due = sut.duePayments()
            assertEquals(listOf(day(2), day(3)), due.map { it.period })

            sut.dismiss(due.first())

            assertEquals(listOf(due.first().key), sut.dismissed.value)
            assertEquals(listOf(day(3)), sut.duePayments().map { it.period })
            assertEquals(listOf(day(3)), createSut().duePayments().map { it.period })
            assertEquals(listOf(day(3)), scheduled.last())
            verify(wallet, never()).cancelRequest(any(), anyOrNull())
        }
    }

    @Test
    fun `a dismissed period isn't due again though what was dismissed can't be read`() = runTest {
        withDays {
            nowMs = 3 * DAY + 1
            val subscribed = subscription(paid = listOf(day(1)), acceptedAtMs = day(1).startsAt.toLong())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscribed))
            sut.dismiss(sut.duePayments().first())
            keychainValues[Keychain.Key.PAYKIT_WALLET_BACKUP.name] = "unreadable"
            sut.notifyChanged()

            assertEquals(listOf(day(3)), sut.duePayments().map { it.period })
            assertEquals(listOf(day(2), day(3)), createSut().duePayments().map { it.period }, "After a restart")
        }
    }

    @Test
    fun `a period dismissed before a restore isn't offered again, and nothing is paid or accepted`() = runTest {
        withDays {
            nowMs = 3 * DAY + 1
            val subscribed = subscription(paid = listOf(day(1)), acceptedAtMs = day(1).startsAt.toLong())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscribed))
            val dismissed = """{"$REQUEST_KEY":{"dismissed":{"${day(2).startsAt}":true}}}"""
            val restored = """{"subscriptions":{"${IDENTITY.toHex()}":$dismissed}}"""
            walletBackup.update { it + Json.decodeFromString<PaykitWalletBackup>(restored) }

            sut.afterReceive(wallet)

            val due = sut.duePayments()
            assertEquals(listOf(day(3)), due.map { it.period })
            sut.dismiss(due.single())
            assertTrue(sut.duePayments().isEmpty())
            val both = """{"$REQUEST_KEY":{"dismissed":{"${day(2).startsAt}":true,"${day(3).startsAt}":true}}}"""
            val expected = """{"subscriptions":{"${IDENTITY.toHex()}":$both}}"""
            assertEquals(Json.decodeFromString<PaykitWalletBackup>(expected), walletBackup.load())
            verify(wallet, never()).payPeriod(any(), any(), any())
            verify(wallet, never()).acceptSubscription(any(), anyOrNull())

            whenever(wallet.identity()).thenReturn(PAYER_BYTES)
            assertEquals(listOf(day(2), day(3)), sut.duePayments().map { it.period }, "It is that identity's choice")
        }
    }

    @Test
    fun `a period dismissed before a wipe isn't held back in the wallet restored after it`() = runTest {
        withDays {
            nowMs = 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription()))
            val due = sut.duePayments().single()
            sut.dismiss(due)
            assertEquals(listOf(due.key), sut.dismissed.value)

            walletBackup.update { PaykitWalletBackup() }
            sut.forgetPayments()

            assertEquals(listOf(due.key), sut.duePayments().map { it.key })
            assertTrue(sut.dismissed.value.isEmpty())
        }
    }

    @Test
    fun `a period dismissed as its wallet closes isn't kept for the next wallet`() = runTest {
        withDays {
            nowMs = 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription()))
            val due = sut.duePayments().single()
            var opened = wallet
            val switching = createSut(openWallet = { opened.also { opened = mock() } })

            assertFailsWith<PaykitWalletClosedError> { switching.dismiss(due) }

            assertTrue(switching.dismissed.value.isEmpty())
            assertEquals(listOf(day(0)), createSut().duePayments().map { it.period })
        }
    }

    @Test
    fun `dismissing a request or a subscription proposal declines it`() = runTest {
        val oneTime = proposal(day(0)).copy(recurrence = null, period = null)

        sut.dismiss(oneTime)
        sut.dismiss(proposal(day(0)))

        verify(wallet, times(2)).rejectRequest(oneTime.id, null)
        verify(wallet, never()).cancelRequest(any(), anyOrNull())
        assertEquals(listOf(oneTime.key, proposal(day(0)).key), sut.dismissed.value)
    }

    @Test
    fun `a request is marked shown, then left to the user, before Paykit is asked to decline it`() = runTest {
        val steps = mutableListOf<String>()
        sut = createSut(
            leaveToUser = { key, _ -> steps += "left $key" },
            markDeclined = { steps += "shown ${it.key}" },
        )
        whenever(wallet.rejectRequest(any(), anyOrNull())).doSuspendableAnswer {
            steps += "declined"
            "message"
        }
        val oneTime = proposal(day(0)).copy(recurrence = null, period = null)

        sut.dismiss(oneTime)
        // No allowance pays a subscription.
        sut.dismiss(proposal(day(0)))

        assertEquals(listOf("shown ${oneTime.key}", "left ${oneTime.key}", "declined", "declined"), steps)
    }

    @Test
    fun `a decline goes on when its screen is left while the request is being marked shown`() = runTest {
        val marking = CompletableDeferred<Unit>()
        val marked = CompletableDeferred<Unit>()
        val left = mutableListOf<String>()
        sut = createSut(
            leaveToUser = { key, _ -> left += key },
            markDeclined = {
                marking.complete(Unit)
                marked.await()
            },
        )
        val oneTime = proposal(day(0)).copy(recurrence = null, period = null)

        val declining = launch(start = CoroutineStart.UNDISPATCHED) { sut.dismiss(oneTime) }
        marking.await()
        declining.cancel()
        marked.complete(Unit)
        declining.join()

        assertEquals(listOf(oneTime.key), left)
        verify(wallet).rejectRequest(oneTime.id, null)
    }

    @Test
    fun `a decline stays with the wallet it began with`() = runTest {
        val next = mock<NativeWallet>()
        var opened = wallet
        sut = createSut(openWallet = { opened }, markDeclined = { opened = next })
        val oneTime = proposal(day(0)).copy(recurrence = null, period = null)

        sut.dismiss(oneTime)

        verify(wallet).rejectRequest(oneTime.id, null)
        verify(next, never()).rejectRequest(any(), anyOrNull())
    }

    @Test
    fun `a due period is pending while Paykit says this wallet pays it, and in doubt while it may be paid`() = runTest {
        withDays {
            nowMs = DAY + 1
            val subscription = subscription(paid = listOf(day(0)))
            val running = beingPaid(day(1))
            // One that failed, or that a restore brought back, can still be open.
            val open = paymentEntry(day(1), PaymentStage.PAYING)
            whenever(wallet.payments()).thenReturn(listOf(open))
            val expected = mapOf(
                running to PaykitIncomingRequest.Status.BEING_PAID,
                running.copy(beingPaidHere = false) to PaykitIncomingRequest.Status.MAY_BE_PAID,
                running.copy(beingPaidHere = false, mayBePaid = false) to PaykitIncomingRequest.Status.PAYABLE,
            )
            for ((period, status) in expected) {
                whenever(wallet.recurringRequests())
                    .thenReturn(recurringRequestList(subscription.copy(periods = subscription.periods + period)))
                sut.notifyChanged()

                assertEquals(status, sut.duePayments().single().status)
            }
        }
    }

    // As Paykit does after the server lost the account, refuses each payment of a period until that is confirmed.
    private suspend fun stubDoubtSinceLoss(): Pair<PaymentRefusal, List<PaymentOptions>> {
        val since = mock<PaymentRefusal> { on { kind() } doReturn RefusalKind.MayBePaid(doubtSinceLoss) }
        val failure = failure("may_be_paid")
        whenever(failure.refusal()).thenReturn(since)
        val asked = mutableListOf<PaymentOptions>()
        whenever(wallet.periodDestinationPreview(any(), any(), any())).thenAnswer {
            val options = it.getArgument<PaymentOptions>(2)
            asked += options
            if (since !in options.confirmedRefusals) throw WalletException.NeedsUser(failure)
            listOf(shown())
        }
        return since to asked
    }

    @Test
    fun `the periods of a subscription from before the server lost the account are paid over that doubt`() = runTest {
        withDays {
            nowMs = DAY + 1
            val (since, _) = stubDoubtSinceLoss()
            // Paykit says so only of a period with a record, and refuses to pay any other as well.
            val unclear = beingPaid(day(0)).copy(beingPaidHere = false)
            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(subscription().copy(periods = listOf(unclear))))

            val due = sut.duePayments()

            assertEquals(
                listOf(PaykitIncomingRequest.Status.HELD, PaykitIncomingRequest.Status.PAYABLE),
                due.map { it.status },
            )
            assertTrue(due.all { it.isPayable })
            for (period in due) {
                assertEquals(listOf(since), sut.destinationsOf(period).single().confirmations)
            }
        }
    }

    @Test
    fun `no period from before the loss is paid until all records are here and reconciled`() = runTest {
        withDays {
            nowMs = DAY + 1
            val (_, asked) = stubDoubtSinceLoss()
            val unclear = beingPaid(day(0)).copy(beingPaidHere = false)
            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(subscription().copy(periods = listOf(unclear))))
            sut = createSut(isReconciledSinceLoss = { false })

            val due = sut.duePayments()

            assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, due.first().status)
            for (period in due) assertFailsWith<WalletException.NeedsUser> { sut.destinationsOf(period) }
            assertTrue(asked.all { it.confirmedRefusals.isEmpty() })
        }
    }

    @Test
    fun `no period from before the loss is paid once the subscription ended, also while Paykit keeps that`() = runTest {
        withDays {
            nowMs = DAY + 1
            stubDoubtSinceLoss()
            val unclear = beingPaid(day(0)).copy(beingPaidHere = false)
            val running = subscription().copy(periods = listOf(unclear))
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(running))
            val kept = keptError()
            whenever(wallet.cancelRequest(any(), anyOrNull())).thenAnswer { throw kept }
            assertEquals(PaykitIncomingRequest.Status.HELD, sut.duePayments().first().status)

            sut.endSubscription(running.id)

            val ended = sut.recurringRequests().single()
            assertEquals(PaykitIncomingRequest.Status.CANCELLED, ended.status)
            assertEquals(listOf(PaykitIncomingRequest.Status.MAY_BE_PAID), ended.duePayments().map { it.status })
        }
    }

    @Test
    fun `a period this wallet paid before the loss, or past its deadline, stays in doubt`() = runTest {
        withDays {
            nowMs = 1_001
            stubDoubtSinceLoss()
            val unclear = beingPaid(day(0)).copy(beingPaidHere = false)
            val subscription = subscription().copy(periods = listOf(unclear))
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription))
            assertEquals(PaykitIncomingRequest.Status.HELD, sut.duePayments().single().status)

            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(subscription.copy(periodDeadlineS = 1uL)))
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, sut.duePayments().single().status)

            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription))
            sut.journal.begin(
                PaykitMethodAttempt(
                    attemptId = ATTEMPT_ID,
                    endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
                    payload = "lnbcrt1",
                    amountValue = "0.00000005",
                    rail = PaykitMethodAttempt.Rail.LIGHTNING,
                    createdAtMs = 0L,
                    paysFor = duePeriod().key,
                )
            )
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.MAY_BE_PAID, sut.duePayments().single().status)
            assertFailsWith<WalletException.NeedsUser> { sut.destinationsOf(duePeriod()) }
        }
    }

    @Test
    fun `a period in doubt only since the loss is held again if its payment is never made`() = runTest {
        withDays {
            nowMs = 1_001
            stubDoubtSinceLoss()
            val unclear = beingPaid(day(0)).copy(beingPaidHere = false)
            val subscription = subscription().copy(periods = listOf(unclear))
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription))
            assertEquals(PaykitIncomingRequest.Status.HELD, sut.duePayments().single().status)

            whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }
            val paying = launch { sut.payPeriod(duePeriod(), plan, reviewed) { true } }
            runCurrent()
            assertEquals(setOf(duePeriod().key), sut.paying.value)
            val lists = mapOf(
                subscription to PaykitIncomingRequest.Status.HELD,
                // Paykit was told to pay this one.
                subscription.copy(periods = listOf(unclear.copy(beingPaidHere = true))) to null,
                // Nobody pays this one any more.
                subscription.copy(periodDeadlineS = 1uL) to null,
            )
            for ((listed, before) in lists) {
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(listed))
                sut.notifyChanged()

                val payment = sut.duePayments().single()

                assertEquals(PaykitIncomingRequest.Status.BEING_PAID, payment.status)
                assertEquals(before, payment.statusBeforePayment)
            }
            paying.cancelAndJoin()
        }
    }

    @Test
    fun `subscribing to one from before the loss approves no payment that may be made already`() = runTest {
        withDays {
            nowMs = 2 * DAY + 1
            val (since, asked) = stubDoubtSinceLoss()
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(acceptedAtMs = nowMs)))

            val first = checkNotNull(sut.subscribed(proposal(day(2))))

            verify(wallet).acceptSubscription(any(), isNull())
            assertNull(first.destinations)
            assertTrue(asked.all { it.confirmedRefusals.isEmpty() })
            assertEquals(listOf(since), sut.destinationsOf(first.request).single().confirmations)
        }
    }

    @Test
    fun `subscribing to one held after a restore confirms that refusal and no other`() = runTest {
        withDays {
            val held = mock<PaymentRefusal> { on { kind() } doReturn mock<RefusalKind.HeldAfterRestore>() }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription()))

            sut.subscribe(proposal(day(0)).copy(held = held))

            val acceptance = AcceptOptions(possiblyCancelledConfirmed = held, blockedConfirmed = null)
            verify(wallet).acceptSubscription(any(), eq(acceptance))
        }
    }

    @Test
    fun `a subscription Paykit refuses isn't subscribed to and tells no screen`() = runTest {
        val changes = mutableListOf<Unit>()
        val collector = launch(Dispatchers.Unconfined) { sut.changes.collect { changes += it } }
        whenever(wallet.acceptSubscription(any(), anyOrNull()))
            .thenAnswer { throw WalletException.NeedsUser(failure("blocked")) }

        assertFailsWith<WalletException.NeedsUser> { sut.subscribe(proposal(day(0))) }

        assertTrue(changes.isEmpty())
        collector.cancel()
    }

    @Test
    fun `a proposal that ended, as at its payee or on another device, can't be subscribed to any more`() =
        runTest {
            var changes = 0
            val collector = launch(Dispatchers.Unconfined) { sut.changes.collect { changes++ } }
            var code = ""
            whenever(wallet.acceptSubscription(any(), anyOrNull()))
                .thenAnswer { throw WalletException.Permanent(failure(code)) }

            val refusals = listOf("cancelled", "rejected", "deadline_passed", "not_found")
            for ((index, refusal) in refusals.withIndex()) {
                code = refusal
                val error = assertFailsWith<PaykitRequestsError>(code) { sut.subscribe(proposal(day(0))) }
                assertEquals(code == "deadline_passed", error is PaykitRequestsError.Expired, code)
                assertEquals(code != "deadline_passed", error is PaykitRequestsError.Unavailable, code)
                // The screens read their lists again, so none shows it open any more.
                assertEquals(index + 1, changes, code)
            }
            collector.cancel()
        }

    @Test
    fun `one accepted earlier, as on another device, is subscribed to without approving what is due`() = runTest {
        withDays {
            nowMs = DAY + 1
            whenever(wallet.acceptSubscription(any(), anyOrNull()))
                .thenAnswer { throw WalletException.Permanent(failure("subscribed")) }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            whenever(wallet.periodDestinationPreview(any(), any(), any())).thenReturn(listOf(shown()))

            val due = sut.subscribed(proposal(day(1)))

            assertEquals(day(1), due?.request?.period)
            assertNull(due?.destinations)
        }
    }

    @Test
    fun `an accepted subscription Paykit pays nothing of is no success`() = runTest {
        withDays {
            val answers = listOf(
                recurringRequestList(),
                recurringRequestList(subscription().copy(divergent = true)),
                recurringRequestList(subscription().copy(status = RecurringRequestStatus.CANCELLED)),
            )
            for (listed in answers) {
                whenever(wallet.recurringRequests()).thenReturn(listed)

                assertFailsWith<PaykitRequestsError.Unavailable> { sut.subscribe(proposal(day(0))) }
            }
        }
    }

    @Test
    fun `a subscription Paykit accepted is no failure when its first payment can't be read`() = runTest {
        whenever(wallet.recurringRequests()).thenAnswer { throw WalletException.RetryLater(failure("transport")) }

        assertNull(sut.subscribed(proposal(day(0))))

        verify(wallet).acceptSubscription(any(), isNull())
    }

    @Test
    fun `a subscription Paykit can't open right after it accepted it is no failure`() = runTest {
        withDays {
            val proposed = subscription(acceptedAtMs = null).copy(status = RecurringRequestStatus.OPEN)
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(proposed))
            assertFalse(sut.recurringRequests().single().isSubscribed)
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(leftOut = 1uL))

            assertNull(sut.subscribed(proposal(day(0))))

            verify(wallet).acceptSubscription(any(), isNull())
        }
    }

    @Test
    fun `an acceptance Paykit keeps for later is no failure, and its proposal runs once the feed was read`() = runTest {
        withDays {
            nowMs = 2 * DAY + 1
            val open = subscription(acceptedAtMs = null).copy(status = RecurringRequestStatus.OPEN)
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
            whenever(wallet.acceptSubscription(any(), anyOrNull()))
                .thenReturn(SentMessage("message", MessageDelivery.Kept(ByteArray(1))))

            assertEquals(PaykitSubscriptionAcceptance.Kept, sut.subscribe(proposal(day(2))))

            verify(wallet).acceptSubscription(any(), isNull())
            assertEquals(PaykitSubscription.State.PROPOSED, sut.recurringRequests().single().toSubscription()?.state)
            assertEquals(listOf(true), messagesLeft, "The next read sends it, which doesn't wait for news")

            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(acceptedAtMs = nowMs)))
            read()
            assertEquals(PaykitSubscription.State.ACTIVE, sut.recurringRequests().single().toSubscription()?.state)
        }
    }

    @Test
    fun `an acceptance given again after a restart is made once, and its first payment still asks`() = runTest {
        withDays {
            val open = subscription(acceptedAtMs = null).copy(status = RecurringRequestStatus.OPEN)
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
            var accept = { SentMessage("message", MessageDelivery.Kept(ByteArray(1))) }
            whenever(wallet.acceptSubscription(any(), anyOrNull())).doSuspendableAnswer { accept() }
            assertEquals(PaykitSubscriptionAcceptance.Kept, sut.subscribe(proposal(day(0))))

            sut = createSut()
            for (code in listOf("transport_no_answer", "kept_batches_ahead")) {
                val behind = behindKeptError(code)
                accept = { throw behind }
                assertEquals(PaykitSubscriptionAcceptance.Kept, sut.subscribe(proposal(day(0))), code)
            }
            assertEquals(PaykitSubscription.State.PROPOSED, sut.recurringRequests().single().toSubscription()?.state)

            // The read of the feed sent the first one.
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription()))
            val subscribed = WalletException.Permanent(failure("subscribed"))
            accept = { throw subscribed }
            read()
            assertEquals(day(0), sut.subscribed(proposal(day(0)))?.request?.period)
            assertEquals(PaykitSubscription.State.ACTIVE, sut.recurringRequests().single().toSubscription()?.state)
            assertEquals(listOf(day(0)), sut.duePayments().map { it.period })
            verify(wallet, never()).payRequest(any(), any())
        }
    }

    @Test
    fun `the end of a subscription behind what Paykit kept earlier leaves it as it is, and a decline fails`() =
        runTest {
            withDays {
                val behind = behindKeptError("transport_no_answer")
                whenever(wallet.cancelRequest(any(), anyOrNull())).thenAnswer { throw behind }
                whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw behind }
                whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw behind }
                val running = subscription()
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(running))
                orders.save(listOf(created().copy(record = RECORD.toHex())))

                assertTrue(sut.endSubscription(running.id))
                assertTrue(sut.cancelSubscription("id"))

                assertTrue(sut.recurringRequests().single().isSubscribed)
                assertEquals(created().status, orders.load().single().status)
                assertEquals<Throwable>(behind, assertFailsWith<WalletException> { sut.decline(running.id) })
            }
        }

    @Test
    fun `an answer of Paykit counts at once, however long it takes to read what follows`() = runTest {
        withDays {
            val running = subscription()
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(running))
            val kept = keptError()
            var end = {}
            whenever(wallet.cancelRequest(any(), anyOrNull())).thenAnswer { end() }
            var reads = CompletableDeferred<Unit>()
            val sut = createSut(scheduleReminders = { reads.await() })
            val subject: Subject = Subject.Subscription(REQUEST_KEY)

            suspend fun isUnconfirmed(call: suspend () -> Any): Boolean {
                reads = CompletableDeferred()
                val action = async(start = CoroutineStart.UNDISPATCHED) { underWay.run(Action.END, subject) { call() } }
                assertTrue(subject in underWay.actions.value)
                return underWay.tellsUnconfirmed(subject).also {
                    reads.complete(Unit)
                    action.await()
                }
            }

            assertFalse(isUnconfirmed { sut.subscribe(proposal(day(0))) })
            assertFalse(isUnconfirmed { sut.endSubscription(running.id) })
            end = { throw kept }
            assertTrue(isUnconfirmed { sut.endSubscription(running.id) }, "Paykit still has it to send")
        }
    }

    @Test
    fun `each step of subscribing counts once it is over`() = runTest {
        withDays {
            val subject: Subject = Subject.Subscription(REQUEST_KEY)
            val before = mutableMapOf<String, Long?>()
            fun note(step: String) = before.putIfAbsent(step, underWay.steppedAtMs(subject))
            val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
            whenever(wallet.receive()).thenAnswer { report.also { note("feed") } }
            whenever(wallet.periodDestinationPreview(any(), any(), any()))
                .thenAnswer { listOf(shown()).also { note("ways") } }
            whenever(wallet.acceptSubscription(any(), anyOrNull())).thenAnswer { null.also { note("acceptance") } }
            whenever(wallet.recurringRequests())
                .thenAnswer { recurringRequestList(subscription()).also { note("list") } }

            underWay.run(Action.ACCEPT, subject, isListed = { note("end").let { true } }) {
                sut.subscribe(proposal(day(0)))
            }

            val expected = mapOf<String, Long?>(
                "feed" to 1L,
                "ways" to 2L,
                "acceptance" to 3L,
                "list" to 4L,
                "end" to 5L,
            )
            assertEquals(expected, before)
        }
    }

    @Test
    fun `a cancel at the payer counts as answered before it is noted, and not while Paykit keeps it`() = runTest {
        val kept = keptError()
        val subject: Subject = Subject.Subscription("id")
        val cancels = listOf<Pair<() -> String, Boolean>>({ "message" } to false, { throw kept } to true)
        for ((cancel, isUnconfirmed) in cancels) {
            orders.save(listOf(created().copy(record = RECORD.toHex())))
            whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { cancel() }
            val seen = mutableListOf<Boolean>()
            onStoreChange = { seen += underWay.tellsUnconfirmed(subject) }

            underWay.run(Action.END, subject) { sut.cancelSubscription("id") }

            assertEquals(isUnconfirmed, seen.first())
            underWay.reset()
        }
    }

    @Test
    fun `a subscription a deleted profile has to end fails behind what Paykit kept earlier`() = runTest {
        val request = RequestId(PAYER_BYTES, HASH)
        orders.save(listOf(created().copy(record = RECORD.toHex())))
        for (code in listOf("transport_no_answer", "kept_batches_ahead")) {
            val behind = behindKeptError(code)
            whenever(wallet.cancelRequest(any(), anyOrNull())).thenAnswer { throw behind }
            whenever(wallet.cancelSentRequest(any(), anyOrNull())).thenAnswer { throw behind }

            for (running in listOf(
                PaykitRunningSubscription(REQUEST_KEY, received = request),
                PaykitRunningSubscription("id"),
            )) {
                assertEquals<Throwable>(behind, assertFailsWith<WalletException> { sut.end(running, wallet) })
            }
        }
        assertEquals(created().status, orders.load().single().status)
        assertFalse(orders.load().single().isCancelKept)
    }

    @Test
    fun `only a read to the end of the feed that began after a kept acceptance ends it`() = runTest {
        val subject: Subject = Subject.Subscription(REQUEST_KEY)
        suspend fun accept() = underWay.run(Action.ACCEPT, subject, isListed = { false }) {}
        read { accept() }
        assertTrue(subject in underWay.actions.value, "It began before")

        for (report in listOf(report(more = true), report(stopped = true), report(keptBatches()))) read(report)
        assertTrue(subject in underWay.actions.value)

        for (report in listOf(report(), report(deferred()))) {
            accept()
            read(report)
            assertTrue(underWay.actions.value.isEmpty())
        }

        accept()
        sut.forgetActions()
        assertTrue(underWay.actions.value.isEmpty())
    }

    @Test
    fun `an acceptance Paykit kept and then refused for good never counts as gone through`() = runTest {
        val subject: Subject = Subject.Subscription(REQUEST_KEY)
        val done = mutableListOf<Done>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { underWay.wentThrough.collect { done += it } }
        val refused = DeliveryEvent.BatchRefused(ByteArray(1), "conflict")
        val refusal = WalletEvent(ByteArray(1), emptyList(), WalletEventData.Delivery(refused))
        // It is sent again before the feed is read, which can take more than one read.
        for (reports in listOf(listOf(report(refusal)), listOf(report(refusal, more = true), report()))) {
            underWay.run(Action.ACCEPT, subject, isListed = { false }) {}
            done.clear()

            reports.forEach { read(it) }

            assertTrue(underWay.actions.value.isEmpty())
            assertTrue(done.isEmpty())
        }
    }

    @Test
    fun `the subscriptions read last are there while the wallet doesn't answer, but none of another store`() = runTest {
        val blocked = ByteArray(32) { 6 }
        val theirs = created().copy(id = "blocked", payer = checkNotNull(PubkyPublicKeyFormat.fromBytes(blocked)))
        orders.save(listOf(created(), theirs))
        whenever(wallet.blockedCounterparties()).thenReturn(listOf(blocked))
        val open = subscription(acceptedAtMs = null).copy(status = RecurringRequestStatus.OPEN)
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
        assertNull(sut.lastSubscriptions(), "Nothing was read yet")
        val recurring = sut.recurringRequests()
        val sent = sut.sentRequests()
        assertEquals(listOf(REQUEST_KEY), recurring.map { it.key })
        assertEquals(listOf("id"), sent.map { it.id })

        sut.notifyChanged()
        whenever(wallet.recurringRequests()).doSuspendableAnswer { awaitCancellation() }
        whenever(wallet.blockedCounterparties()).doSuspendableAnswer { awaitCancellation() }
        assertEquals(recurring to sent, sut.lastSubscriptions()?.let { it.first.requests to it.second.requests })

        sut.onStoreReplaced()
        assertNull(sut.lastSubscriptions())
    }

    @Test
    fun `what was read by a clock that was ahead isn't shown as read last`() = runTest {
        withDays {
            val open = subscription(acceptedAtMs = null)
                .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
            orders.save(listOf(created().copy(status = PaykitSentRequest.Status.REQUESTED, expiresAtMs = DAY)))
            whenever(wallet.payeeActivity()).thenReturn(activityList(payee(PayeeStatus.REQUESTED)))
            suspend fun lastSent(): PaykitSubscription {
                val sent = assertNotNull(sut.lastSubscriptions()).second
                return assertNotNull(sent.requests.single().toSubscription()).asReadAt(sent.atMs)
            }
            nowMs = 2 * DAY
            sut.recurringRequests()
            sut.sentForLists()
            assertTrue(lastSent().isExpired(Instant.fromEpochMilliseconds(nowMs)))

            nowMs = DAY
            assertNull(sut.lastSubscriptions())

            // The received ones are read again, and the records of the sent ones are not.
            sut.recurringRequests()
            assertFalse(lastSent().isExpired(Instant.fromEpochMilliseconds(nowMs)))
            sut.sentForLists()
            assertTrue(lastSent().isExpired(Instant.fromEpochMilliseconds(nowMs)))
        }
    }

    @Test
    fun `a subscription whose caller is gone once it was accepted still tells screens and reminders`() = runTest {
        var reschedules = 0
        val sut = createSut(scheduleReminders = {
            yield()
            reschedules++
        })
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription()))
        val changes = async(start = CoroutineStart.UNDISPATCHED) { sut.changes.first() }

        val subscribing = launch(start = CoroutineStart.UNDISPATCHED) { sut.subscribe(proposal(day(0))) }
        subscribing.cancelAndJoin()

        verify(wallet).acceptSubscription(any(), isNull())
        assertEquals(Unit, withTimeout(1.seconds) { changes.await() })
        assertEquals(1, reschedules)
    }

    @Test
    fun `ending a subscription stops its period being paid before Paykit takes the cancel`() = runTest {
        val period = PaykitReviewedRequest(duePeriod().key, null)
        val other = PaykitReviewedRequest("other@0", null)
        sut.journal.running.start("attempt", period)
        sut.journal.running.start("other", other)
        var refusal: PaykitPaymentFailure? = null
        whenever(wallet.cancelRequest(any(), anyOrNull())).doSuspendableAnswer {
            refusal = period.refusal
            "record"
        }

        assertFalse(sut.endSubscription(duePeriod().id))
        assertTrue(storeChanges > 0, "The canceled subscription asks for a backup of the store")

        assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, refusal)
        assertNull(other.refusal)
    }

    @Test
    fun `a request or subscription that ended before can't be ended any more, and the lists show it`() = runTest {
        var changes = 0
        var reschedules = 0
        val sut = createSut(scheduleReminders = { reschedules++ })
        val collector = launch(Dispatchers.Unconfined) { sut.changes.collect { changes++ } }
        var code = ""
        whenever(wallet.rejectRequest(any(), anyOrNull()))
            .thenAnswer { throw WalletException.Permanent(failure(code)) }
        whenever(wallet.cancelRequest(any(), anyOrNull()))
            .thenAnswer { throw WalletException.Permanent(failure(code)) }
        val id = duePeriod().id
        val refusals = listOf("cancelled", "rejected", "already_paid", "deadline_passed", "not_found")
            .map { it to suspend { sut.decline(id) } } +
            listOf("cancelled", "rejected", "not_found").map { it to suspend { sut.endSubscription(id) } }

        for ((index, refusal) in refusals.withIndex()) {
            code = refusal.first
            assertFailsWith<PaykitRequestsError.Unavailable>(code) { refusal.second() }
            assertEquals(index + 1, changes, code)
            assertEquals(index + 1, reschedules, code)
        }
        collector.cancel()
    }

    @Test
    fun `a subscription whose end Paykit kept asks for no period, but still shows one that may be paid`() = runTest {
        withDays {
            nowMs = 2 * DAY + 1
            val unclear = periodView(day(1)).copy(paid = false, mayBePaid = true)
            val running = subscription(paid = listOf(day(0))).let { it.copy(periods = it.periods + unclear) }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(running))
            val kept = keptError()
            whenever(wallet.cancelRequest(any(), anyOrNull())).thenAnswer { throw kept }
            assertEquals(listOf(day(1), day(2)), sut.duePayments().map { it.period })

            assertTrue(sut.endSubscription(running.id))

            val ended = sut.recurringRequests().single()
            assertEquals(PaykitIncomingRequest.Status.CANCELLED, ended.status)
            assertEquals(listOf(day(1)), ended.duePeriods)
            assertEquals(emptyList(), sut.duePayments())
            assertEquals(listOf(true), messagesLeft)

            // The server refused it for good, so the subscription goes on.
            read()
            assertEquals(listOf(day(1), day(2)), sut.duePayments().map { it.period })
        }
    }

    @Test
    fun `a proposal whose decline Paykit kept reads declined, unless it ended another way`() = runTest {
        withDays {
            val open = subscription(acceptedAtMs = null).copy(status = RecurringRequestStatus.OPEN)
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open))
            val kept = keptError()
            whenever(wallet.rejectRequest(any(), anyOrNull())).thenAnswer { throw kept }

            sut.decline(open.id)
            assertEquals(PaykitIncomingRequest.Status.DECLINED, sut.recurringRequests().single().status)

            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(open.copy(status = RecurringRequestStatus.CANCELLED)))
            sut.notifyChanged()
            assertEquals(PaykitIncomingRequest.Status.CANCELLED, sut.recurringRequests().single().status)
        }
    }

    @Test
    fun `an acceptance whose outcome is unknown has the feed read again`() = runTest {
        whenever(wallet.acceptSubscription(any(), anyOrNull()))
            .thenAnswer { throw WalletException.OutcomeUnknown(failure("transport_no_answer")) }

        assertFailsWith<WalletException.OutcomeUnknown> { sut.subscribe(proposal(day(0))) }

        assertEquals(listOf(true), messagesLeft)
    }

    @Test
    fun `a period being paid stops once its subscription's record contradicts itself`() = runTest {
        withDays {
            for (status in listOf(RecurringRequestStatus.SUBSCRIBED, RecurringRequestStatus.ENDED)) {
                whenever(wallet.recurringRequests())
                    .thenReturn(recurringRequestList(subscription().copy(status = status)))
                sut.notifyChanged()
                val period = PaykitReviewedRequest(duePeriod().key, null)
                sut.journal.running.start("attempt", period)
                sut.afterReceive(wallet)
                assertNull(period.refusal, "$status")

                whenever(wallet.recurringRequests())
                    .thenReturn(recurringRequestList(subscription().copy(status = status, divergent = true)))
                sut.notifyChanged()
                sut.afterReceive(wallet)

                assertEquals(PaykitPaymentFailure.REQUEST_UNAVAILABLE, period.refusal, "$status")
            }
        }
    }

    @Test
    fun `a decline moves the reminders even when its caller is gone once the cancel went out`() = runTest {
        var reschedules = 0
        val sut = createSut(scheduleReminders = {
            yield()
            reschedules++
        })

        val declining = launch(start = CoroutineStart.UNDISPATCHED) { sut.decline(RequestId(PAYER_BYTES, HASH)) }
        declining.cancelAndJoin()

        verify(wallet).rejectRequest(any(), anyOrNull())
        assertEquals(1, reschedules)
    }

    @Test
    fun `a period is shown after the feed is read and paid exactly as shown, never to a public endpoint`() = runTest {
        val previews = mutableListOf<PaymentOptions>()
        val paid = mutableListOf<PaymentOptions>()
        val asked = mutableListOf<BillingPeriod>()
        whenever(wallet.periodDestinationPreview(any(), any(), any())).doSuspendableAnswer {
            verify(wallet).receive()
            asked += it.getArgument<BillingPeriod>(1)
            previews += it.getArgument<PaymentOptions>(2)
            listOf(shown())
        }
        val outcome = PaymentOutcome.Paid("attempt", "message")
        whenever(wallet.payPeriod(any(), any(), any())).doSuspendableAnswer {
            asked += it.getArgument<BillingPeriod>(1)
            paid += it.getArgument<PaymentOptions>(2)
            PaymentResult(PaymentDecision.Outcome(outcome), emptyList())
        }
        val due = duePeriod()

        val shown = sut.destinationsOf(due).single()
        val result = sut.payRequest(due, plan, shown) { true }.result

        assertEquals(reviewed, shown)
        assertEquals(PaykitPayResult.Outcome(outcome), result)
        assertEquals(listOf(day(0), day(0)), asked)
        assertFalse(previews.single().publicEndpointsConfirmed)
        val options = paid.single()
        assertFalse(options.publicEndpointsConfirmed)
        assertFalse(options.unconfirmedIdentityConfirmed)
        assertEquals(reviewed.payloadHash, options.expectedPayloadHash?.toHex())
        assertEquals(reviewed.amount, options.expectedAmount)
        inOrder(wallet) {
            verify(wallet).receive()
            verify(wallet).payPeriod(any(), any(), any())
        }
        verify(wallet, never()).acceptSubscription(any(), anyOrNull())
    }

    @Test
    fun `a period's preview says which one it is for, and only one with rates that it has them`() = runTest {
        val previews = mutableListOf<PaykitPreview?>()
        whenever(wallet.periodDestinationPreview(any(), any(), any())).thenAnswer {
            previews += stage.preview
            listOf(shown())
        }
        val fixed = RequestConversion.Fixed(listOf(ConversionRate("usdt", "100000")))

        for (conversion in listOf(null, fixed, RequestConversion.PerPeriod)) {
            sut.destinationsOf(duePeriod().copy(conversion = conversion))
        }

        val plain = PaykitPreview(paysFor = duePeriod().key)
        val rated = plain.copy(hasRates = true)
        assertEquals(listOf<PaykitPreview?>(plain, rated, rated), previews)
    }

    @Test
    fun `a period tried again after a failed payment is never paid in public, also with nothing else left`() = runTest {
        val asked = mutableListOf<PaymentOptions>()
        val paid = mutableListOf<PaymentOptions>()
        val failed = PaymentOutcome.Failed("attempt", "message")
        whenever(wallet.payPeriod(any(), any(), any())).thenAnswer {
            paid += it.getArgument<PaymentOptions>(2)
            PaymentResult(PaymentDecision.Outcome(failed), emptyList())
        }
        val due = duePeriod()

        for (code in listOf("waiting_for_list", "no_destination", "unsupported_endpoint")) {
            val refusal = WalletException.NotSent(failure(code))
            whenever(wallet.periodDestinationPreview(any(), any(), any())).thenAnswer {
                asked += it.getArgument<PaymentOptions>(2)
                listOf(shown())
            }
            val way = sut.destinationsOf(due).single()
            assertFalse(way.isPublic)
            assertEquals(PaykitPayResult.Outcome(failed), sut.payRequest(due, plan, way) { true }.result)

            whenever(wallet.periodDestinationPreview(any(), any(), any())).thenAnswer {
                asked += it.getArgument<PaymentOptions>(2)
                throw refusal
            }
            val thrown = assertFailsWith<WalletException> { sut.destinationsOf(due) }
            assertEquals(code, sut.refusalCode(thrown))
        }

        assertEquals(List(6) { false }, asked.map { it.publicEndpointsConfirmed })
        assertEquals(List(3) { false }, paid.map { it.publicEndpointsConfirmed })
        verify(wallet, never()).contactDestinationPreview(any(), any(), any())
        verify(wallet, never()).payWithoutRequest(any(), any(), any())
    }

    @Test
    fun `a period whose payee sent no payment list yet is refused, not looked up in public`() = runTest {
        listOf("waiting_for_list", "waiting_for_list_clock_behind", "no_destination").forEach { code ->
            val confirmed = mutableListOf<Boolean>()
            whenever(wallet.periodDestinationPreview(any(), any(), any())).thenAnswer {
                confirmed += it.getArgument<PaymentOptions>(2).publicEndpointsConfirmed
                throw WalletException.RetryLater(failure(code))
            }

            val error = assertFailsWith<WalletException.RetryLater> { sut.destinationsOf(duePeriod()) }

            assertEquals(code, sut.refusalCode(error))
            assertEquals(listOf(false), confirmed, code)
        }
        verify(wallet, never()).payPeriod(any(), any(), any())
    }

    @Test
    fun `a period's payment and its review end soon while Paykit's server gives no answer`() = runTest {
        val sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }

        val paid = withTimeout(10.seconds) { sut.payPeriod(duePeriod(), plan, reviewed) { true } }
        val review = assertFailsWith<PaykitRequestsError> {
            withTimeout(10.seconds) { sut.destinationsOf(duePeriod()) }
        }

        assertEquals(PaykitPayResult.Refused("transport_no_answer"), paid.result)
        assertNull(paid.attempt)
        assertEquals("transport_no_answer", sut.refusalCode(review))
        verify(wallet, never()).payPeriod(any(), any(), any())
        verify(wallet, never()).periodDestinationPreview(any(), any(), any())
    }

    @Test
    fun `a period is known to be being paid until its outcome is recorded`() = runTest {
        var paying = emptySet<String>()
        whenever(wallet.payPeriod(any(), any(), any())).doSuspendableAnswer {
            paying = sut.paying.value
            PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")), emptyList())
        }

        sut.payPeriod(duePeriod(), plan, reviewed) { true }

        assertEquals(setOf(duePeriod().key), paying)
        assertTrue(sut.paying.value.isEmpty())
    }

    @Test
    fun `a subscription is named by the note in its metadata, and its payment is handed that note`() = runTest {
        withDays {
            nowMs = DAY + 1
            val shop = subscription().copy(label = "shop", metadataJson = "{\"note\":\"Box\"}".encodeToByteArray())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(shop, shop.copy(metadataJson = null)))
            assertEquals(listOf("Box", ""), sut.recurringRequests().map { it.note })
            var note: String? = null
            whenever(wallet.payPeriod(any(), any(), any())).doSuspendableAnswer {
                note = stage.current?.request?.note
                PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Paid("attempt", "message")), emptyList())
            }

            sut.payPeriod(duePeriod().copy(note = "Box"), plan, reviewed) { true }

            assertEquals("Box", note)
        }
    }

    @Test
    fun `a period gets the payment that carries its subscription's reference and no other one`() = runTest {
        withDays {
            nowMs = 1
            val generated = PaykitPaymentReference.of(note = "", orderId = "0a1b2c3d")
            for (reference in listOf(generated, PaykitPaymentReference.of(generated, "1"), "x".repeat(256))) {
                whenever(wallet.recurringRequests())
                    .thenReturn(recurringRequestList(subscription().copy(paymentReference = reference)))
                val sut = createSut()
                val isFor = mutableListOf<Boolean?>()
                whenever(wallet.payPeriod(any(), any(), any())).thenAnswer {
                    isFor += listOf(reference, "Gym").map { stage.current?.isFor(payment(it)) }
                    PaymentResult(PaymentDecision.Outcome(PaymentOutcome.Pending("attempt")), emptyList())
                }

                sut.payPeriod(sut.duePayments().single(), plan, reviewed) { true }

                assertEquals(listOf<Boolean?>(true, false), isFor, reference)
            }
        }
    }

    private fun payment(reference: String) = MethodPayment(
        payer = ByteArray(32),
        payee = PAYER_BYTES,
        endpoint = reviewed.endpoint,
        payload = reviewed.payload,
        amount = reviewed.amount,
        attemptId = "attempt",
        paymentReference = reference,
        userStarted = true,
    )

    @Test
    fun `a period whose payment may have gone out is pending and never offered again`() = runTest {
        val errors = listOf(
            WalletException.OutcomeUnknown(failure("outcome_unknown")),
            WalletException.Storage(StorageException.Unknown()),
            WalletException.Closed(),
        )
        withDays {
            nowMs = 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription()))
            for (error in errors) {
                for (isThrown in listOf(true, false)) {
                    val sut = createSut()
                    val due = sut.duePayments().single()
                    assertTrue(due.isPayable)
                    whenever(wallet.payPeriod(any(), any(), any())).doSuspendableAnswer {
                        stage.began("attempt")
                        if (isThrown) throw error
                        PaymentResult(PaymentDecision.Error(error), emptyList())
                    }

                    val result = sut.payRequest(due, plan, reviewed) { true }.result

                    assertEquals(PaykitPayResult.Pending, result, "$error")
                    assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.duePayments().single().status, "$error")
                    assertEquals(false, sut.current(due)?.isPayable, "$error")
                }
            }
        }
    }

    @Test
    fun `a period whose payment had not begun when the wallet closed is not pending`() = runTest {
        withDays {
            nowMs = 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription()))
            whenever(wallet.payPeriod(any(), any(), any())).thenAnswer { throw WalletException.Closed() }

            assertFailsWith<WalletException.Closed> { sut.payPeriod(duePeriod(), plan, reviewed) { true } }

            assertTrue(sut.duePayments().single().isPayable)
        }
    }

    @Test
    fun `a period whose payment outcome is unknown tells screens and moves its reminder`() = runTest {
        var reschedules = 0
        val sut = createSut(scheduleReminders = { reschedules++ })
        val changes = async(start = CoroutineStart.UNDISPATCHED) { sut.changes.first() }
        whenever(wallet.payPeriod(any(), any(), any())).thenAnswer {
            stage.began("attempt")
            throw WalletException.OutcomeUnknown(failure("outcome_unknown"))
        }

        sut.payPeriod(duePeriod(), plan, reviewed) { true }

        assertEquals(Unit, withTimeout(1.seconds) { changes.await() })
        assertEquals(1, reschedules)
    }

    @Test
    fun `the lists are told when the next period of a running subscription starts`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            nowMs = DAY / 2
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            assertTrue(sut.duePayments().isEmpty())

            advanceTimeBy((DAY / 2).milliseconds)
            assertEquals(0, changes)
            nowMs = DAY
            runCurrent()

            assertEquals(1, changes)
            assertEquals(listOf<BillingPeriod?>(day(1)), sut.duePayments().map { it.period })
        }
    }

    @Test
    fun `the lists are told of a period that starts between two of their reads`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            nowMs = DAY / 2
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            assertTrue(sut.duePayments().isEmpty())

            // Another list reads as the period starts, before the reload set by the first read.
            nowMs = DAY
            repeat(2) { assertEquals(listOf<BillingPeriod?>(day(1)), sut.duePayments().map { it.period }) }

            assertEquals(1, changes)
        }
    }

    @Test
    fun `the lists are told at once of a period that started while they were read`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            nowMs = DAY / 2
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            whenever(wallet.payments()).doSuspendableAnswer {
                nowMs = DAY
                emptyList()
            }

            assertTrue(sut.duePayments().isEmpty())
            runCurrent()

            assertEquals(1, changes)
        }
    }

    @Test
    fun `the lists aren't told of a period whose subscription is gone`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            nowMs = DAY / 2
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            assertTrue(sut.duePayments().isEmpty())

            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList())
            sut.expireReads()
            assertTrue(sut.duePayments().isEmpty())
            nowMs = DAY
            advanceTimeBy((DAY / 2 + 1).milliseconds)

            assertEquals(0, changes)
        }
    }

    @Test
    fun `subscriptions that can't be read once still tell the lists when a period starts`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            nowMs = DAY / 2
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            sut.duePayments()
            whenever(wallet.payments()).thenAnswer { throw WalletException.Closed() }
            sut.expireReads()
            assertFailsWith<WalletException.Closed> { sut.duePayments() }

            nowMs = DAY
            advanceTimeBy((DAY / 2 + 1).milliseconds)

            assertEquals(1, changes)
        }
    }

    @Test
    fun `lists that can't be read as a period starts are told again until one can`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            nowMs = DAY / 2
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            sut.duePayments()
            nowMs = DAY
            advanceTimeBy((DAY / 2 + 1).milliseconds)
            assertEquals(1, changes)

            var isReadable = false
            whenever(wallet.payments()).thenAnswer {
                if (isReadable) emptyList<PaymentEntry>() else throw WalletException.Closed()
            }
            for (told in 1..3) {
                repeat(2) { assertFailsWith<WalletException.Closed> { sut.duePayments() } }
                assertEquals(told, changes)
                advanceTimeBy(31.seconds)
                assertEquals(told + 1, changes)
            }
            assertFailsWith<WalletException.Closed> { sut.duePayments() }

            // The first read that works tells the others at once.
            isReadable = true
            repeat(2) { assertEquals(listOf<BillingPeriod?>(day(1)), sut.duePayments().map { it.period }) }
            advanceTimeBy(31.seconds)
            assertEquals(5, changes)
        }
    }

    @Test
    fun `lists that couldn't be read aren't told again once the wallet closed`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            nowMs = DAY / 2
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            sut.duePayments()
            nowMs = DAY
            whenever(wallet.payments()).thenAnswer { throw WalletException.Closed() }
            sut.expireReads()
            assertFailsWith<WalletException.Closed> { sut.duePayments() }

            sut.onReset()
            assertFailsWith<WalletException.Closed> { sut.duePayments() }
            advanceTimeBy(DAY.milliseconds)

            assertEquals(1, changes)
        }
    }

    @Test
    fun `a read that ends after the wallet closed doesn't have the lists told again and again`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            var openWallet: NativeWallet? = wallet
            sut = createSut(ioDispatcher = dispatcher, openWallet = { openWallet })
            nowMs = DAY / 2
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            val payments = CompletableDeferred<List<PaymentEntry>>()
            whenever(wallet.payments()).doSuspendableAnswer { payments.await() }
            val read = async(dispatcher) { sut.duePayments() }

            openWallet = null
            sut.onReset()
            payments.complete(emptyList())
            read.await()
            var changes = 0
            backgroundScope.launch(dispatcher) {
                sut.changes.collect {
                    changes++
                    assertFailsWith<PaykitWalletClosedError> { sut.duePayments() }
                }
            }
            nowMs = DAY
            advanceTimeBy((DAY / 2 + 1).milliseconds)
            val changesAtStart = changes
            advanceTimeBy(5.minutes)

            assertEquals(changesAtStart, changes)
        }
    }

    @Test
    fun `lists are told again when another of them can't be read as a period starts`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            nowMs = DAY / 2
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            sut.duePayments()
            nowMs = DAY
            advanceTimeBy((DAY / 2 + 1).milliseconds)
            assertEquals(1, changes)

            // The screens read the lists together, so the due payment isn't shown when the first read fails.
            var isClosed = true
            whenever(wallet.requests()).thenAnswer { if (isClosed) throw WalletException.Closed() else requestList() }
            for (told in 1..3) {
                isClosed = true
                assertFailsWith<WalletException.Closed> { sut.incomingRequests() }
                isClosed = false
                assertEquals(listOf<BillingPeriod?>(day(1)), sut.duePayments().map { it.period })
                assertEquals(told, changes)
                advanceTimeBy(31.seconds)
                assertEquals(told + 1, changes)
            }
        }
    }

    /** Only a list read since then shows it as expired. */
    @Test
    fun `the lists are told once as a proposal expires`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            val open = subscription(acceptedAtMs = null)
                .copy(status = RecurringRequestStatus.OPEN, proposalExpiresAtMs = DAY.toULong())
            val canceled = open.copy(
                id = RequestId(PAYER_BYTES, ByteArray(32) { 7 }),
                status = RecurringRequestStatus.CANCELLED,
                proposalExpiresAtMs = (DAY / 2).toULong(),
            )
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(open, canceled))
            assertEquals(2, sut.recurringRequests().size)

            nowMs = DAY / 2
            advanceTimeBy((DAY / 2 + 1).milliseconds)
            assertEquals(0, changes)
            nowMs = DAY
            advanceTimeBy((DAY / 2).milliseconds)
            assertEquals(1, changes)

            assertTrue(sut.recurringRequests().any { it.status == PaykitIncomingRequest.Status.EXPIRED })
            advanceTimeBy(DAY.milliseconds)
            assertEquals(1, changes)
        }
    }

    @Test
    fun `no start wakes the lists for a subscription that asks for no payment then`() = runTest {
        withDays {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            sut = createSut(ioDispatcher = dispatcher)
            nowMs = DAY / 2
            var changes = 0
            backgroundScope.launch(dispatcher) { sut.changes.collect { changes++ } }
            val stopped = listOf(RecurringRequestStatus.CANCELLED, RecurringRequestStatus.OPEN)
                .map { subscription(acceptedAtMs = null).copy(status = it) }
            val divergent = subscription(paid = listOf(day(0))).copy(status = RecurringRequestStatus.DIVERGENT)
            for (request in stopped + divergent) {
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(request))
                sut.duePayments()
                advanceTimeBy((2 * DAY).milliseconds)
            }

            assertEquals(0, changes)
        }
    }

    @Test
    fun `a subscription of a blocked payee is listed only while one of its payments may have gone out`() = runTest {
        withDays {
            nowMs = 1
            whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
            // Paykit marks only a running one as blocked: one a restore holds keeps that status.
            for (status in listOf(RecurringRequestStatus.BLOCKED, RecurringRequestStatus.HELD)) {
                val subscription = subscription().copy(status = status)
                whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription))
                sut.notifyChanged()

                assertTrue(sut.recurringRequests().isEmpty(), "$status")
                assertTrue(sut.duePayments().isEmpty(), "$status")

                whenever(wallet.recurringRequests())
                    .thenReturn(recurringRequestList(subscription.copy(periods = listOf(beingPaid(day(0))))))
                sut.notifyChanged()
                assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.duePayments().single().status, "$status")
            }
        }
    }

    @Test
    fun `a period's payment goes out again by what a feed read still under way brought of it`() = runTest {
        withDays {
            nowMs = 1
            val retry = PaykitSavingsRetry(sut, mock(), mock(), clock)
            val send = refusedPaykitSend(ATTEMPT_ID)
            sut.journal.begin(
                PaykitMethodAttempt(
                    attemptId = ATTEMPT_ID,
                    endpoint = "endpoint",
                    payload = "address",
                    amountValue = "1",
                    rail = PaykitMethodAttempt.Rail.ONCHAIN,
                    createdAtMs = 0,
                    paysFor = PaykitIncomingRequest.key(subscription().id, day(0)),
                )
            )
            val open = subscription().copy(periods = listOf(beingPaid(day(0))))
            var listed = { recurringRequestList(open) }
            doAnswer { listed() }.whenever(wallet).recurringRequests()
            val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
            var duringRead: suspend () -> Unit = {}
            doSuspendableAnswer {
                duringRead()
                report
            }.whenever(wallet).receive()
            val failed = { throw WalletException.RetryLater(failure("store_busy")) }
            val cases = listOf(
                { recurringRequestList(open.copy(status = RecurringRequestStatus.CANCELLED)) } to false,
                { recurringRequestList(subscription(paid = listOf(day(0)))) } to false,
                { recurringRequestList(open.copy(divergent = true)) } to false,
                { recurringRequestList(open) } to true,
                failed to false,
            )
            for ((name, prepare) in retry.lastChecks(send)) {
                for ((brought, goesOut) in cases) {
                    listed = { recurringRequestList(open) }
                    sut.notifyChanged()
                    assertTrue(retry.isOffered(send))
                    val check = prepare()
                    duringRead = {
                        listed = brought
                        if (goesOut) check() else assertFailsWith<OnchainSendBlockedError>(name) { check() }
                    }

                    sut.receive(wallet)
                }
            }
        }
    }

    @Test
    fun `a period's payment in doubt goes out again only while its payee isn't blocked`() = runTest {
        withDays {
            nowMs = 1
            val retry = PaykitSavingsRetry(sut, mock(), mock(), clock)
            val send = refusedPaykitSend(ATTEMPT_ID)
            sut.journal.begin(
                PaykitMethodAttempt(
                    attemptId = ATTEMPT_ID,
                    endpoint = "endpoint",
                    payload = "address",
                    amountValue = "1",
                    rail = PaykitMethodAttempt.Rail.ONCHAIN,
                    createdAtMs = 0,
                    paysFor = PaykitIncomingRequest.key(subscription().id, day(0)),
                )
            )
            val subscription = subscription().copy(periods = listOf(beingPaid(day(0))))
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription))
            assertEquals(listOf(true, true, true), retry.answers(send))

            whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
            // Paykit marks only a running one as blocked: an ended one, and one a restore holds, keep their status.
            val blocked =
                listOf(RecurringRequestStatus.BLOCKED, RecurringRequestStatus.ENDED, RecurringRequestStatus.HELD)
            for (status in blocked) {
                whenever(wallet.recurringRequests())
                    .thenReturn(recurringRequestList(subscription.copy(status = status)))
                assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.duePayments().single().status, "$status")
                assertEquals(listOf(false, false, false), retry.answers(send), "$status")
            }

            whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription))
            assertEquals(listOf(true, true, true), retry.answers(send))
        }
    }

    @Test
    fun `the wallet's keys are the unpaid periods, and the subscription's own while its payee is blocked`() = runTest {
        withDays {
            nowMs = DAY + 1
            val subscription = subscription(paid = listOf(day(0)))
            val key = PaykitIncomingRequest.key(subscription.id)
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription))
            assertEquals(setOf(PaykitIncomingRequest.key(subscription.id, day(1))), sut.listedKeys())

            // Paykit marks only a running one as blocked.
            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(subscription.copy(status = RecurringRequestStatus.BLOCKED)))
            sut.notifyChanged()
            assertEquals(setOf(key), sut.listedKeys())
            val read = sut.recurringForLists()
            assertEquals(emptyList(), read.requests)
            assertEquals(setOf(key), read.listed)
            whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
            whenever(wallet.recurringRequests())
                .thenReturn(recurringRequestList(subscription.copy(status = RecurringRequestStatus.HELD)))
            sut.notifyChanged()
            assertEquals(setOf(key), sut.listedKeys())
        }
    }

    @Test
    fun `a canceled subscription leaves the lists while its payee is blocked`() = runTest {
        withDays {
            nowMs = 1
            val canceled = subscription(paid = listOf(day(0))).copy(status = RecurringRequestStatus.CANCELLED)
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(canceled))
            assertEquals(1, sut.recurringRequests().single().paidPayments().size)

            whenever(wallet.blockedCounterparties()).thenReturn(listOf(PAYER_BYTES))
            sut.notifyChanged()

            assertTrue(sut.recurringRequests().isEmpty())
        }
    }

    @Test
    fun `a canceled subscription keeps the rows of the periods that may have been paid, and asks for none`() = runTest {
        withDays {
            nowMs = 3 * DAY + 1
            val unclear = periodView(day(1)).copy(paid = false, mayBePaid = true)
            val canceled = subscription(paid = listOf(day(0))).copy(status = RecurringRequestStatus.CANCELLED)
                .let { it.copy(periods = it.periods + unclear + beingPaid(day(2))) }
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(canceled))

            val listed = sut.recurringRequests().single()

            assertEquals(PaykitIncomingRequest.Status.CANCELLED, listed.status)
            assertEquals(
                listOf(
                    PaykitIncomingRequest.key(canceled.id, day(1)) to PaykitIncomingRequest.Status.MAY_BE_PAID,
                    PaykitIncomingRequest.key(canceled.id, day(2)) to PaykitIncomingRequest.Status.BEING_PAID,
                ),
                listed.duePayments().map { it.key to it.status },
            )
            assertEquals(PaykitIncomingRequest.Status.BEING_PAID, sut.current(listed.duePayments().last())?.status)
            // Nor is a savings payment of one sent again.
            assertEquals(emptyList(), sut.duePayments())
        }
    }

    @Test
    fun `a paid period says which way it was paid, whatever was tried after`() = runTest {
        withDays {
            nowMs = DAY + 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            val payment = paymentEntry(day(0), PaymentStage.FINISHED, isPaid = true)
            val failed = paymentEntry(day(0), PaymentStage.FINISHED, endpoint = PaykitUsdtProfile.IDENTIFIER)
            whenever(wallet.payments()).thenReturn(listOf(payment, failed))

            val paid = sut.recurringRequests().single().paidPayments().single()

            assertEquals(day(0), paid.period)
            assertEquals(PaykitIncomingRequest.Status.PAID, paid.status)
            assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, paid.paidWith)
        }
    }

    @Test
    fun `what only decides on a period reads no payments, and the lists keep the ways last known`() = runTest {
        withDays {
            nowMs = DAY + 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            val payment = paymentEntry(day(0), PaymentStage.FINISHED, isPaid = true)
            whenever(wallet.payments()).thenReturn(listOf(payment))
            val shown = sut.recurringRequests()
            sut.sentRequests()
            assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, shown.single().paidPayments().single().paidWith)
            clearInvocations(wallet)
            val renamed = subscription(paid = listOf(day(0))).copy(paymentReference = "Pool")
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(renamed))
            sut.notifyChanged()

            val due = withoutPaidWith { sut.duePayments() }.single()
            assertEquals(PaykitIncomingRequest.Status.PAYABLE, sut.current(due)?.status)
            assertNotNull(sut.listedKeys())

            verify(wallet, never()).payments()
            // A screen shows it at once as read since, with the ways last known.
            val last = assertNotNull(sut.lastSubscriptions()).first.requests.single()
            assertEquals("Pool", last.paymentReference)
            assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, last.paidPayments().single().paidWith)

            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(renamed, complete = false))
            sut.notifyChanged()
            val soFar = withoutPaidWith { sut.recurringSoFar() }.requests.single()
            assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, soFar.paidPayments().single().paidWith)
            verify(wallet, never()).payments()
        }
    }

    @Test
    fun `a period paid to an address from spending says spending`() = runTest {
        withDays {
            nowMs = DAY + 1
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(subscription(paid = listOf(day(0)))))
            val address = PaykitBitcoin.onchainIdentifiers().first()
            val payment = paymentEntry(day(0), PaymentStage.FINISHED, endpoint = address, isPaid = true)
            whenever(wallet.payments()).thenReturn(listOf(payment))
            sut.journal.begin(
                PaykitMethodAttempt(
                    attemptId = ATTEMPT_ID,
                    endpoint = address,
                    payload = "address",
                    amountValue = "1",
                    rail = PaykitMethodAttempt.Rail.ONCHAIN,
                    createdAtMs = 0,
                    state = PaykitMethodAttempt.State.PAID,
                    viaSpending = true,
                )
            )

            val paid = sut.recurringRequests().single().paidPayments().single()

            assertEquals(PaykitMethodAttempt.Rail.LIGHTNING, paid.paidWith)
        }
    }

    /** Paykit's record of the subscription that [draft] asked [PAYER] for. */
    private fun recordOf(draft: RequestDraft) = payee(PayeeStatus.REQUESTED).copy(
        paymentReference = draft.paymentReference,
        destination = draft.destination,
        amount = draft.amount,
        recurrence = draft.recurrence,
        proposalExpiresAtMs = draft.proposalExpiresAtMs,
        acceptedEndpointIdentifiers = draft.acceptedEndpointIdentifiers,
        conversion = draft.conversion,
        metadataJson = draft.metadataJson,
    )

    /** Asks [PAYER] for a subscription, and returns its order with what went out. */
    private suspend fun sendMonthly(
        amount: PaykitAmount = PaykitAmount(PaykitAsset.BTC, 1_000uL),
        endpoint: String = MethodId.Bolt11.rawValue,
    ): Pair<PaykitSentRequest, RequestDraft> {
        var draft: RequestDraft? = null
        whenever(wallet.sendRequest(any(), any())).doSuspendableAnswer {
            draft = it.getArgument<RequestDraft>(1)
            SentRequest("msg", mock<MessageDelivery>(), RequestId(PAYER_BYTES, HASH))
        }
        val sent = sut.sendSubscription(
            PAYER,
            PaykitSubscriptionDraft(
                amount = amount,
                name = "Gym",
                description = "Every month",
                frequency = SubscriptionFrequency.MONTHLY,
                expiresIn = 1.days,
                acceptedEndpointIdentifiers = listOf(endpoint),
                iconUri = "pubky://icon",
            ),
        ) { true }
        return sent to checkNotNull(draft)
    }

    @Test
    fun `a subscription this wallet asked for is listed again after a restore, and never as a one-time request`() =
        runTest {
            nowMs = DAY
            val asked = listOf(
                PaykitAmount(PaykitAsset.BTC, 1_000uL) to MethodId.Bolt11.rawValue,
                PaykitAmount(PaykitAsset.USD, 550uL) to MethodId.UsdtArbitrum.rawValue,
            )
            for ((amount, endpoint) in asked) {
                orders.save(emptyList())
                val (_, draft) = sendMonthly(amount, endpoint)
                val record = recordOf(draft)
                    .copy(status = PayeeStatus.ACCEPTED, periods = listOf(periodView(day(1), isCredited = true)))
                whenever(wallet.payeeActivity()).thenReturn(activityList(record))
                sut.followOrders(wallet)
                val before = orders.load().single()
                assertEquals(PaykitSentRequest.Status.ACCEPTED, before.status)

                // The restored wallet has Paykit's store and no order of its own.
                orders.save(emptyList())
                repeat(2) { sut.followOrders(wallet) }

                val restored = orders.load().single()
                assertEquals(before.toSubscription()?.copy(id = restored.id), restored.toSubscription(), "$amount")
                assertEquals(emptyMap(), sut.backup(), "It would come back as a one-time request")
            }
        }

    @Test
    fun `a canceled subscription this wallet asked for is listed again after a restore, with its paid period`() =
        runTest {
            nowMs = DAY
            for (isCanceledHere in listOf(true, false)) {
                orders.save(emptyList())
                val (sent, draft) = sendMonthly()
                val accepted = recordOf(draft).copy(
                    status = PayeeStatus.ACCEPTED,
                    acceptanceCreatedAtMs = DAY.toULong(),
                    periods = listOf(periodView(day(1), isCredited = true)),
                )
                whenever(wallet.payeeActivity()).thenReturn(activityList(accepted))
                sut.followOrders(wallet)
                if (isCanceledHere) sut.cancelSubscription(sent.id)
                whenever(wallet.payeeActivity()).thenReturn(activityList(accepted.copy(status = PayeeStatus.CANCELLED)))
                sut.followOrders(wallet)
                val before = checkNotNull(orders.load().single().toSubscription())
                assertEquals(PaykitSubscription.State.CANCELED, before.state)

                orders.save(emptyList())
                sut.followOrders(wallet)

                val restored = checkNotNull(orders.load().single().toSubscription())
                assertEquals(before.copy(id = restored.id), restored, "Canceled here: $isCanceledHere")
                assertEquals(listOf(day(1).toPaykitBillingPeriod()), restored.paidPeriods)
                for (now in listOf(DAY, 3 * DAY)) {
                    assertTrue(restored.isCreatedVisible(Instant.fromEpochMilliseconds(now)), "Listed at $now")
                }
            }
        }

    @Test
    fun `a subscription whose send is unclear isn't listed twice`() = runTest {
        val (sent, draft) = sendMonthly()
        val record = recordOf(draft)
        whenever(wallet.payeeActivity()).thenReturn(activityList(record))
        val unclear = sent.copy(requestHash = null, msgId = null)
        orders.save(listOf(unclear))

        sut.followOrders(wallet)

        assertEquals(listOf(unclear), orders.load(), "The record may be the one of this send")

        val failed = unclear.copy(status = PaykitSentRequest.Status.FAILED)
        orders.save(listOf(failed))

        sut.followOrders(wallet)

        val listed = orders.load()
        assertEquals(failed, listed.first())
        assertEquals(listOf(record.requestHash?.toHex()), listed.drop(1).map { it.requestHash }, "It never went out")
    }

    @Test
    fun `only a subscription Bitkit asked for and can show is listed`() = runTest {
        val own = recordOf(sendMonthly().second)
        orders.save(emptyList())
        val others = listOf(
            own.copy(label = "shop"),
            own.copy(recurring = false, recurrence = null),
            own.copy(recurrence = own.recurrence?.copy(every = 2uL)),
            own.copy(amount = Amount("doge", "1")),
            own.copy(requestHash = null),
        )
        for (record in others) {
            whenever(wallet.payeeActivity()).thenReturn(activityList(record))

            sut.followOrders(wallet)

            assertEquals(emptyList(), orders.load(), "$record")
        }
    }

    /** The payment due once [request] is subscribed to. */
    private suspend fun PaykitWalletRequests.subscribed(request: PaykitIncomingRequest): PaykitFirstPayment? =
        assertIs<PaykitSubscriptionAcceptance.Sent>(subscribe(request)).due

    private fun failure(code: String) = mock<WalletFailure> { on { code() } doReturn code }

    /** An error of a call whose message Paykit kept, to send it later. */
    private fun keptError() = failure("transport_no_answer").let {
        whenever(it.keptBatch()).thenReturn(ByteArray(1))
        WalletException.OutcomeUnknown(it)
    }

    /** An error of a call Paykit did nothing of, as sending what it kept earlier failed with [code]. */
    private fun behindKeptError(code: String): WalletException {
        val ahead = DispatchRefusalKind.KeptBatchesAhead(ByteArray(1), null, null, 1uL)
        val refusal = mock<DispatchRefusal> { on { kind() } doReturn ahead }
        return WalletException.NotSent(failure(code).also { whenever(it.dispatchRefusal()).thenReturn(refusal) })
    }

    private fun report(
        vararg events: WalletEvent,
        more: Boolean = false,
        stopped: Boolean = false,
        scopeKeysAwaited: Boolean = false,
    ) = mock<WalletReceiveReport> {
        on { this.events } doReturn events.toList()
        on { this.more } doReturn more
        on { this.stopped } doReturn stopped
        on { this.scopeKeysAwaited } doReturn scopeKeysAwaited
    }

    private fun keptBatches() =
        WalletEvent(ByteArray(1), emptyList(), WalletEventData.Delivery(DeliveryEvent.KeptBatchesWaiting(1uL, "code")))

    private fun deferred() = WalletEvent(
        ByteArray(1),
        emptyList(),
        WalletEventData.Inbox(InboxEvent.ProtocolDeferred(1uL, null, "paykit", "allowance")),
    )

    /** Reads the feed, while [meanwhile] happens, and follows what that brought. */
    private suspend fun read(report: WalletReceiveReport = report(), meanwhile: suspend () -> Unit = {}) {
        var next = meanwhile
        whenever(wallet.receive()).doSuspendableAnswer {
            next().also { next = {} }
            report
        }
        sut.onRead(wallet, sut.receive(wallet))
        sut.afterReceive(wallet)
    }

    private fun payee(status: PayeeStatus) = PayeeRequest(
        record = RECORD,
        payer = PAYER_BYTES,
        requestHash = HASH,
        paymentReference = null,
        destination = null,
        amount = PaykitBitcoin.amount(1uL),
        label = null,
        attemptId = null,
        status = status,
        stopReason = null,
        stoppedBy = null,
        divergent = false,
        recurring = true,
        recurrence = null,
        perPeriodEndpoints = false,
        createdAtMs = null,
        acceptanceCreatedAtMs = null,
        proposalExpiresAtMs = null,
        paymentDeadlineMs = null,
        periodDeadlineS = null,
        acceptedEndpointIdentifiers = null,
        conversion = null,
        metadataJson = null,
        periods = emptyList(),
    )

    private fun created() = PaykitSentRequest(
        id = "id",
        payer = PAYER,
        sats = 5uL,
        note = "Gym",
        createdAtMs = 0L,
        requestHash = HASH.toHex(),
        frequency = SubscriptionFrequency.DAILY,
    )

    private fun day(index: Int) = BillingPeriod((index * DAY).toULong(), ((index + 1) * DAY).toULong())

    /** Paykit's `billingPeriodAt` as whole days from 0. */
    private inline fun withDays(block: () -> Unit) {
        val answer = Answer<Any?> { call ->
            if (!call.method.name.startsWith("billingPeriodAt")) return@Answer null
            day(((call.arguments[1] as Long) / DAY).toInt())
        }
        mockStatic(Class.forName(PAYKIT_FUNCTIONS_CLASS), answer).use { block() }
    }

    private fun periodView(period: BillingPeriod, record: ByteArray = RECORD, isCredited: Boolean = false) =
        PeriodView(
            record = record,
            billingPeriod = period,
            details = emptyList(),
            paid = true,
            recordUnread = false,
            mayBePaid = false,
            beingPaidHere = false,
            credited = isCredited,
            receipt = null,
            allowance = null,
            proofJson = null,
        )

    private fun beingPaid(period: BillingPeriod) =
        periodView(period).copy(paid = false, mayBePaid = true, beingPaidHere = true)

    private fun paymentEntry(
        period: BillingPeriod,
        stage: PaymentStage,
        endpoint: String = PaykitBitcoin.LIGHTNING_BOLT11,
        isPaid: Boolean = false,
    ) = mock<PaymentEntry> {
        on { attemptId } doReturn ATTEMPT_ID
        on { payee } doReturn PAYER_BYTES
        on { requestHash } doReturn HASH
        on { this.period } doReturn period
        on { this.stage } doReturn stage
        on { this.endpoint } doReturn endpoint
        on { paidByMethod } doReturn isPaid
    }

    private fun subscription(
        paid: List<BillingPeriod> = emptyList(),
        acceptedAtMs: Long? = 0L,
    ) = RecurringRequest(
        id = RequestId(PAYER_BYTES, HASH),
        record = RECORD,
        amount = PaykitBitcoin.amount(5uL),
        paymentReference = "Gym",
        label = null,
        proposalExpiresAtMs = null,
        createdAtMs = 0uL,
        acceptanceCreatedAtMs = acceptedAtMs?.toULong(),
        periodDeadlineS = null,
        acceptedEndpointIdentifiers = null,
        conversion = null,
        metadataJson = null,
        status = RecurringRequestStatus.SUBSCRIBED,
        stopReason = null,
        stoppedBy = null,
        held = null,
        manualOnly = true,
        divergent = false,
        receipt = null,
        recurrence = SubscriptionFrequency.DAILY.recurrence(0L),
        destination = RequestDestination.Any,
        perPeriodEndpoints = false,
        periods = paid.map(::periodView),
    )

    private fun proposal(period: BillingPeriod) = PaykitIncomingRequest(
        id = RequestId(PAYER_BYTES, HASH),
        payee = PAYER,
        amount = PaykitBitcoin.amount(5uL),
        note = "",
        createdAtMs = 0L,
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
        recurrence = SubscriptionFrequency.DAILY.recurrence(0L),
        period = period,
    )

    private fun duePeriod(period: BillingPeriod = day(0)) = proposal(period).copy(isSubscribed = true)

    private fun shown() = ShownDestination(
        appId = reviewed.appId.fromHex(),
        identifier = reviewed.endpoint,
        payload = reviewed.payload,
        payloadHash = reviewed.payloadHash.fromHex(),
        amount = reviewed.amount,
        confirmations = emptyList(),
    )
}
