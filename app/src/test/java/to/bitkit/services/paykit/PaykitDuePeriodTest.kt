package to.bitkit.services.paykit

import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.synonym.paykit.AllowanceRole
import com.synonym.paykit.AllowanceStatus
import com.synonym.paykit.AllowanceTotals
import com.synonym.paykit.AllowanceView
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.FeedWake
import com.synonym.paykit.KeptPeer
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequest
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.ReconciliationFinish
import com.synonym.paykit.RecurringRequest
import com.synonym.paykit.RecurringRequestStatus
import com.synonym.paykit.RequestDestination
import com.synonym.paykit.RequestId
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletReceiveReport
import dagger.Lazy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.ext.nowMillis
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.LightningState
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import to.bitkit.ui.screens.paymentrequests.PaykitShownRequests
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import java.io.File
import kotlin.test.assertEquals
import kotlin.time.TimeSource

/**
 * What reading the feed pays by itself, does with a subscription period that is due, and asks the wallet for, on the
 * wallet's own parts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PaykitDuePeriodTest : BaseUnitTest() {
    companion object {
        /** The JVM class holding Paykit's top-level functions, which Kotlin cannot name. */
        private const val PAYKIT_FUNCTIONS_CLASS = "com.synonym.paykit.PaykitKt"
        private const val DAY = 86_400_000uL
        private const val HOUR = 3_600_000L
        private val PAYEE = ByteArray(32) { 1 }

        /** The wallet's calls that only read, among those named after a payment. */
        private val READS = setOf("payments", "paymentOutcomes", "payeeActivity")
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val startsAt = (nowMillis() - HOUR).toULong()
    private val dueNow = BillingPeriod(startsAt, startsAt + DAY)
    private val wallet = mock<NativeWallet>()
    private val report = mock<WalletReceiveReport> { on { events } doReturn emptyList() }
    private val allowanceJournal by lazy {
        PaykitAllowanceJournal(
            PaykitJsonFile(file("allowances"), PaykitAllowanceState.serializer()) { PaykitAllowanceState() },
        )
    }
    private val isAppOnScreen = MutableStateFlow(true)
    private val storeWrites = MutableStateFlow(0L)
    private val workManager = mock<WorkManager>()
    private val settingsStore = mock<SettingsStore> {
        on { data } doReturn flowOf(SettingsData(notificationsGranted = true))
        on { isPaykitSwitchOn } doReturn flowOf(true)
    }
    private val reminders = PaykitSubscriptionReminders(
        settingsStore = settingsStore,
        workManager = { workManager },
        areNotificationsEnabled = { true },
        arePaymentsAvailable = true,
    )

    @Test
    fun `an active allowance never pays a due subscription period, and its reminders come as before`() = withDays {
        test {
            val running = subscription()
            stubWallet()
            whenever(wallet.recurringRequests()).thenReturn(recurringRequestList(running))
            val requests = requests()
            val allowances = allowances()
            val automaticPayments = automaticPayments(requests, allowances)
            val service = service(requests, allowances, automaticPayments)
            backgroundScope.launch { automaticPayments.follow() }

            repeat(2) { readOnce(service) }

            assertEquals(listOf(dueNow), requests.recurringRequests().single().duePeriods)
            val sent = mockingDetails(wallet).invocations.map { it.method.name.substringBefore('-') }
                .filter { (it.startsWith("pay") && it !in READS) || it.startsWith("accept") }
            assertEquals(emptyList(), sent)
            val work = argumentCaptor<OneTimeWorkRequest>()
            verify(workManager).enqueueUniqueWork(
                eq("paykit-subscription-${PaykitIncomingRequest.key(running.id)}@${dueNow.endsAt}"),
                eq(ExistingWorkPolicy.REPLACE),
                work.capture(),
            )
            assertEquals(
                dueNow.endsAt.toLong(),
                work.firstValue.workSpec.input.getLong(PaykitSubscriptionReminders.KEY_DUE_AT, 0L),
            )
        }
    }

    @Test
    fun `a request is paid automatically once the feed is read to its end, unless it was cancelled further on`() =
        test {
            stubWallet()
            whenever(wallet.payUnderAllowance(any(), any(), anyOrNull()))
                .thenAnswer { throw WalletException.NotSent(mock()) }
            val requests = requests()
            val allowances = allowances()
            val automaticPayments = automaticPayments(requests, allowances)
            val service = service(requests, allowances, automaticPayments)
            backgroundScope.launch { automaticPayments.follow() }
            readOnce(service)

            whenever(report.more).thenReturn(true)
            whenever(wallet.requests()).thenReturn(requestList(request(3), request(4)))
            readOnce(service)
            verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())

            whenever(report.more).thenReturn(false)
            whenever(wallet.requests()).thenReturn(requestList(request(3, OneTimeRequestStatus.CANCELLED), request(4)))
            readOnce(service)

            val paid = argumentCaptor<RequestId>()
            verify(wallet).payUnderAllowance(paid.capture(), any(), anyOrNull())
            assertEquals(PaykitIncomingRequest.key(request(4).id), PaykitIncomingRequest.key(paid.firstValue))
        }

    @Test
    fun `nothing is paid automatically while the feed is stopped, also what an earlier read brought`() = test {
        stubWallet()
        val requests = requests()
        val allowances = allowances()
        val automaticPayments = automaticPayments(requests, allowances)
        val service = service(requests, allowances, automaticPayments)
        backgroundScope.launch { automaticPayments.follow() }
        readOnce(service)
        isAppOnScreen.value = false
        whenever(wallet.requests()).thenReturn(requestList(request(3)))
        readOnce(service)

        whenever(report.stopped).thenReturn(true)
        readOnce(service)
        isAppOnScreen.value = true
        whenever(wallet.requests()).thenReturn(requestList(request(3), request(4)))
        readOnce(service)

        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())
    }

    @Test
    fun `nothing is paid automatically while the feed is read on`() = test {
        stubWallet()
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull()))
            .thenAnswer { throw WalletException.NotSent(mock()) }
        val requests = requests()
        val allowances = allowances()
        val service = service(requests, allowances, automaticPayments(requests, allowances))
        readOnce(service)
        whenever(wallet.receive()).doSuspendableAnswer { awaitCancellation() }
        backgroundScope.launch { readOnce(service) }

        val result = requests.payUnderAllowance(request(3).id, "0303", 1_000uL) { true }

        assertEquals(PaykitAutomaticPayResult.WAITING, result)
        verify(wallet, never()).payUnderAllowance(any(), any(), anyOrNull())
    }

    @Test
    fun `a read of the feed lists the allowances once for all that asks, and not at all if nothing came`() = test {
        stubWallet()
        var lists = 0
        whenever(wallet.allowances()).doSuspendableAnswer {
            lists++
            allowanceList(activeAllowance())
        }
        var hasNews = true
        whenever(wallet.receive()).doSuspendableAnswer {
            if (hasNews) storeWrites.update { it + 1 }
            report
        }
        whenever(wallet.payUnderAllowance(any(), any(), anyOrNull()))
            .thenAnswer { throw WalletException.NotSent(mock()) }
        lateinit var automaticPayments: PaykitAutomaticPayments
        val requests = requests { wallet, isAlone -> automaticPayments.onReading(wallet, isAlone) }
        val allowances = allowances()
        automaticPayments = automaticPayments(requests, allowances)
        val service = service(requests, allowances, automaticPayments)
        val presenter = presenter(requests, allowances)
        backgroundScope.launch { automaticPayments.follow() }
        backgroundScope.launch { presenter.changes.collect { presenter.presentNext({ true }, { true }) {} } }
        suspend fun listsInRead(): Int {
            lists = 0
            readOnce(service)
            return lists
        }
        // The Allowance starts to pay with the first ones.
        repeat(2) { readOnce(service) }

        val withMessage = listsInRead()
        hasNews = false
        val withNothing = listsInRead()
        hasNews = true
        whenever(wallet.requests()).thenReturn(requestList(request(3)))
        val withRequest = listsInRead()
        // Before this one they are listed for the request as well, as both can have come together.
        val afterRequest = listsInRead()

        verify(wallet).payUnderAllowance(any(), any(), anyOrNull())
        assertEquals(listOf(1, 0, 1, 2), listOf(withMessage, withNothing, withRequest, afterRequest))
    }

    private suspend fun readOnce(service: PaykitWalletService) =
        service.readFeedOnce(wallet, PaykitSendPasses()) {
            service.followRead(wallet, it)
            service.scheduleReminders(it)
        }

    private suspend fun stubWallet() {
        whenever(wallet.receive()).thenReturn(report)
        whenever(wallet.feedWait(any())).thenReturn(FeedWake.READY)
        whenever(wallet.unacknowledgedEvents()).thenReturn(emptyList())
        whenever(wallet.paymentOutcomes()).thenReturn(emptyList())
        whenever(wallet.payments()).thenReturn(emptyList())
        whenever(wallet.requests()).thenReturn(requestList())
        val notFound = mock<WalletFailure> { on { code() } doReturn "not_found" }
        whenever(wallet.request(any())).doSuspendableAnswer {
            val key = PaykitIncomingRequest.key(it.getArgument(0))
            wallet.requests().entries.firstOrNull { request -> PaykitIncomingRequest.key(request.id) == key }
                ?: throw WalletException.Permanent(notFound)
        }
        whenever(wallet.recurringRequests()).thenReturn(recurringRequestList())
        wallet.stubFromLists()
        whenever(wallet.blockedCounterparties()).thenReturn(emptyList())
        whenever(wallet.keptPeer(any())).thenReturn(KeptPeer.KEPT)
        whenever(wallet.notices()).thenReturn(emptyList())
        whenever(wallet.allowances()).thenReturn(allowanceList(activeAllowance()))
        whenever(wallet.finishReconciliation()).thenReturn(ReconciliationFinish.Done(mock()))
    }

    private fun request(seed: Int, status: OneTimeRequestStatus = OneTimeRequestStatus.OPEN) = OneTimeRequest(
        id = RequestId(PAYEE, ByteArray(32) { seed.toByte() }),
        record = ByteArray(8),
        amount = PaykitBitcoin.amount(1_000uL),
        paymentReference = "note",
        label = null,
        proposalExpiresAtMs = null,
        createdAtMs = startsAt,
        paymentDeadlineMs = null,
        acceptedEndpointIdentifiers = null,
        conversion = null,
        metadataJson = null,
        status = status,
        stopReason = null,
        stoppedBy = null,
        held = null,
        manualOnly = false,
        divergent = false,
        receipt = null,
        allowance = null,
        proofJson = null,
    )

    private fun subscription() = RecurringRequest(
        id = RequestId(PAYEE, ByteArray(32) { 2 }),
        record = ByteArray(0),
        amount = PaykitBitcoin.amount(1_000uL),
        paymentReference = "",
        label = "Gym",
        proposalExpiresAtMs = null,
        createdAtMs = startsAt,
        acceptanceCreatedAtMs = startsAt,
        periodDeadlineS = null,
        acceptedEndpointIdentifiers = null,
        conversion = null,
        metadataJson = null,
        status = RecurringRequestStatus.SUBSCRIBED,
        stopReason = null,
        stoppedBy = null,
        held = null,
        manualOnly = false,
        divergent = false,
        receipt = null,
        recurrence = SubscriptionFrequency.DAILY.recurrence(startsAt.toLong()),
        destination = RequestDestination.Any,
        perPeriodEndpoints = false,
        periods = emptyList(),
    )

    private fun activeAllowance() = AllowanceView(
        record = ByteArray(8) { 3 },
        counterparty = PAYEE,
        allowanceId = "id",
        role = AllowanceRole.ALLOWER,
        proposedHere = true,
        terms = PaykitWalletAllowances.terms(perPaymentSats = 10_000uL, monthlySats = 100_000uL),
        acceptanceCreatedAtMs = startsAt,
        status = AllowanceStatus.ACCEPTED,
        endNotRecorded = false,
        executorAppId = null,
        consented = true,
        confirmationNeeded = false,
        hold = mock(),
        resumeNeeded = false,
        blocked = null,
        totals = AllowanceTotals(paid = PaykitBitcoin.amount(0uL), reserved = PaykitBitcoin.amount(0uL)),
    )

    private fun requests(
        onReading: suspend (NativeWallet, isAlone: () -> Boolean) -> Unit = { _, _ -> },
    ) = PaykitWalletRequests(
        wallet = { wallet },
        orders = PaykitJsonFile(file("orders"), ListSerializer(PaykitSentRequest.serializer())) { emptyList() },
        journal = PaykitMethodJournal(
            PaykitJsonFile(file("journal"), ListSerializer(PaykitMethodAttempt.serializer())) { emptyList() },
        ),
        ledger = PaykitJsonFile(
            file("outcomes"),
            MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
        ) { emptyMap() },
        walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json),
        plans = PaykitPaymentPlans(),
        effects = { null },
        usdtAddress = { "" },
        orderPayments = mock(),
        receipts = mock(),
        rails = { mock() },
        ioDispatcher = testDispatcher,
        storeWrites = storeWrites,
        onReading = onReading,
    )

    private fun presenter(requests: PaykitWalletRequests, allowances: PaykitWalletAllowances) = PaymentRequestPresenter(
        requests = requests,
        allowances = allowances,
        shownRequests = PaykitShownRequests(memoryKeychain(), testDispatcher),
        walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json),
        ioDispatcher = testDispatcher,
        checks = { emptyList() },
        notifications = mock { on { posted() } doReturn emptySet() },
        identity = { PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 5 }) },
    )

    private fun service(
        requests: PaykitWalletRequests,
        allowances: PaykitWalletAllowances,
        automaticPayments: PaykitAutomaticPayments,
    ) = PaykitWalletService(
        store = mock(),
        pubkyService = mock(),
        keychain = mock(),
        json = Json,
        pubkyRepo = Lazy { mock() },
        lightningRepo = Lazy { mock { on { lightningState } doReturn MutableStateFlow(LightningState()) } },
        requests = Lazy { requests },
        rails = Lazy { mock() },
        usdtRail = Lazy { mock() },
        paymentChecks = Lazy { mock() },
        usdtContacts = Lazy { mock() },
        receipts = Lazy { mock() },
        contactLists = Lazy { mock() },
        walletBackup = mock(),
        publicEndpoints = Lazy { mock() },
        allowances = Lazy { allowances },
        automaticPayments = Lazy { automaticPayments },
        requestPresenter = Lazy { mock() },
        reminders = Lazy { reminders },
        requestNotifications = mock(),
        keepContactPaymentsOn = Lazy { mock() },
        locksReaders = Lazy { mock() },
        pushRegistration = Lazy { mock() },
        sharedPubkyClient = mock(),
        backedUpRecords = Lazy { mock() },
        leftRecords = Lazy { mock() },
        storeBackups = mock(),
        storeBackupStore = mock(),
        legacyBackup = mock(),
        settingsStore = settingsStore,
        accountLoss = PaykitAccountLoss(mock(), testDispatcher),
        timeSource = TimeSource.Monotonic,
        ioDispatcher = testDispatcher,
    )

    private fun automaticPayments(requests: PaykitWalletRequests, allowances: PaykitWalletAllowances) =
        PaykitAutomaticPayments(
            wallet = { wallet },
            requests = { requests },
            allowances = allowances,
            journal = allowanceJournal,
            lightning = mock {
                on { becameReady } doReturn emptyFlow()
                on { balanceSettled } doReturn emptyFlow()
                on { isReady(any()) } doReturn true
                on { canSend(any()) } doReturn true
            },
            ioDispatcher = testDispatcher,
            isEnabled = flowOf(true),
            enabledAtMs = flowOf(0L),
            isReconciled = { true },
            lookUpPayments = { PaykitUncertainPayments(emptySet(), wholeReads = 0L) },
            hasUnjudgedMessage = { _, _ -> false },
            isAppOnScreen = isAppOnScreen,
            isSessionRefused = { false },
            deletedContacts = { emptySet() },
            contactsNow = { emptyList() },
            hasPendingRemoval = { false },
            isBeingDeleted = { false },
            checks = { emptyList() },
        )

    private fun allowances() = PaykitWalletAllowances(
        wallet = { wallet },
        journal = allowanceJournal,
        walletBackup = PaykitWalletBackupStore(memoryKeychain(), Json),
        ioDispatcher = testDispatcher,
        isEnabled = flowOf(true),
        storeWrites = storeWrites::value,
    )

    private fun file(name: String) = File(folder.root, "$name.json")

    /** Paykit's `billingPeriodAt` as whole days from [startsAt]. */
    private fun withDays(block: () -> Unit) {
        val answer = Answer<Any?> { call ->
            if (!call.method.name.startsWith("billingPeriodAt")) return@Answer null
            val index = ((call.arguments[1] as Long).toULong() - startsAt) / DAY
            BillingPeriod(startsAt + index * DAY, startsAt + (index + 1uL) * DAY)
        }
        mockStatic(Class.forName(PAYKIT_FUNCTIONS_CLASS), answer).use { block() }
    }
}
