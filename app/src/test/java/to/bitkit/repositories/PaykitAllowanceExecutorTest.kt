package to.bitkit.repositories

import com.synonym.bitkitcore.PaymentState
import com.synonym.paykit.AccountingBillingPeriod
import com.synonym.paykit.AllowanceAccountingBlock
import com.synonym.paykit.AllowanceAccountingReconciliation
import com.synonym.paykit.AllowanceAccountingState
import com.synonym.paykit.AllowanceAssociationRecord
import com.synonym.paykit.AllowanceAssociationRevision
import com.synonym.paykit.AllowanceCandidate
import com.synonym.paykit.AllowanceLifecycleState
import com.synonym.paykit.AllowanceSelectionInput
import com.synonym.paykit.ConversionRate
import com.synonym.paykit.OutboundPrivateSendReport
import com.synonym.paykit.PaymentAccountingScope
import com.synonym.paykit.PaymentAttemptDecision
import com.synonym.paykit.PaymentConversion
import com.synonym.paykit.PaymentDisposition
import com.synonym.paykit.PaymentExecutionChecks
import com.synonym.paykit.PaymentExecutionMode
import com.synonym.paykit.PaymentExecutionStatus
import com.synonym.paykit.PaymentOccurrence
import com.synonym.paykit.PaymentOccurrenceKey
import com.synonym.paykit.PaymentOccurrenceRecord
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PaymentOutcomeReport
import com.synonym.paykit.PaymentRequestRecord
import com.synonym.paykit.PaymentRequestScope
import com.synonym.paykit.PrivateStreamIntakeReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PaykitAllowanceStateBackup
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitRequestPricing
import to.bitkit.repositories.PaykitAllowanceFixtures.ALLOWANCE_ID
import to.bitkit.repositories.PaykitAllowanceFixtures.SECOND_ALLOWANCE_ID
import to.bitkit.repositories.PaykitAllowanceLocalState.JournalEntry
import to.bitkit.repositories.PaykitAllowanceLocalState.Stage
import to.bitkit.services.PaykitSdkService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import to.bitkit.utils.SubscriptionClockOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@Suppress("LargeClass")
class PaykitAllowanceExecutorTest : BaseUnitTest() {
    companion object {
        private const val AUTOMATIC_ATTEMPT_ID = "attempt-1"
        private const val MANUAL_ATTEMPT_ID = "manual-1"
        private const val INVOICE = "lnbcrt10u1allowancetestinvoice"
        private const val ONCHAIN_ADDRESS = "bcrt1qallowancetestaddress"
        private const val PAYMENT_APP_ID = "bitkit"
        private val PAYMENT_HASH = "ab".repeat(32)
        private val STATE_KEY = Keychain.Key.PAYKIT_ALLOWANCE_STATE.name
    }

    private val fixtures = PaykitAllowanceFixtures
    private val identity = fixtures.identityKey
    private val sdk = mock<PaykitSdkService>()
    private val payer = mock<PaykitAllowancePayer>()
    private val keychain = mock<Keychain>()
    private var storedState: String? = null
    private val otherKeychainValues = mutableMapOf<String, String>()
    private var failSave: (String) -> Boolean = { false }
    private var now = fixtures.now
    private val clock = object : Clock {
        override fun now(): Instant = this@PaykitAllowanceExecutorTest.now
    }

    private var accountingState: AllowanceAccountingState? = fixtures.accountingState()
    private var candidates = listOf(candidate())
    private var automaticReservation: PaymentAttemptDecision? = null
    private var manualReservation: PaymentAttemptDecision? = null
    private var beginDecision: PaymentAttemptDecision? = null
    private val evaluatedTrustedTimes = mutableListOf<String>()
    private val selections = mutableListOf<AllowanceSelectionInput>()
    private val acceptedChecks = mutableListOf<PaymentExecutionChecks>()
    private var beforeAcceptance: suspend () -> Unit = {}
    private val reservedAssociationRevisions = mutableListOf<ULong>()
    private val recordedOutcomes = mutableListOf<PaymentOutcomeReport>()
    private val reconciliations = mutableListOf<AllowanceAccountingReconciliation>()
    private val paymentStates = mutableMapOf<String, PaymentState>()
    private var listsPayments = true
    private val events = mutableListOf<PaykitAllowanceEvent>()
    private var openPaymentConflict = Result.success<OnchainOpenPaymentConflict>(OnchainOpenPaymentConflict.None)
    private val openPayments = mock<OnchainOpenPaymentsRepo>()
    private val unmarked = mutableSetOf<PaykitPaymentRequestId>()
    private lateinit var sut: PaykitAllowanceExecutor

    @Before
    fun setUp() = test {
        stubLedger()
        stubAttempts()
        stubPayer()
        whenever(openPayments.unattendedPaymentConflict(any())).doSuspendableAnswer { openPaymentConflict }
        whenever(openPayments.isUnmarkedRequest(any())).doSuspendableAnswer { it.getArgument<Any>(0) in unmarked }
        whenever(openPayments.noteUnmarkedRequest(any())).doSuspendableAnswer {
            unmarked += it.getArgument<PaykitPaymentRequestId>(0)
        }
        val amount = fixtures.accountingAmount("0.00001")
        sut = PaykitAllowanceExecutor(
            ioDispatcher = testDispatcher,
            paykitSdkService = sdk,
            store = PaykitAllowanceStore(keychain),
            payer = payer,
            openPayments = openPayments,
            clock = clock,
            accountingAmount = { _, _ -> amount },
        )
    }

    private suspend fun stubLedger() {
        whenever(keychain.loadString(any())).thenAnswer {
            if (it.getArgument<String>(0) == STATE_KEY) storedState else otherKeychainValues[it.getArgument(0)]
        }
        whenever(keychain.delete(any())).doSuspendableAnswer {
            otherKeychainValues.remove(it.getArgument<String>(0))
            Unit
        }
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            if (it.getArgument<String>(0) != STATE_KEY) {
                otherKeychainValues[it.getArgument(0)] = it.getArgument(1)
                return@doSuspendableAnswer Unit
            }
            val state = it.getArgument<String>(1)
            if (failSave(state)) throw TestAllowanceError("save")
            storedState = state
        }

        whenever(sdk.allowanceAccountingState()).thenAnswer { accountingState }
        whenever(sdk.reconcileAllowanceAccounting(any())).doSuspendableAnswer {
            val reconciliation = it.getArgument<AllowanceAccountingReconciliation>(0)
            reconciliations += reconciliation
            AllowanceAccountingState(
                revision = (reconciliation.expectedRevision ?: 0uL) + 1uL,
                epoch = accountingState?.epoch ?: "epoch-1",
                requiresReconciliation = false,
                history = reconciliation.history,
            ).also { reconciled -> accountingState = reconciled }
        }
        whenever(sdk.evaluateAllowanceCandidates(any(), any())).doSuspendableAnswer {
            evaluatedTrustedTimes += it.getArgument<String>(1)
            candidates
        }
        whenever(sdk.acceptPaymentRequestAutomatically(any(), any(), any(), any())).doSuspendableAnswer {
            beforeAcceptance()
            it.getArgument<suspend () -> Unit>(3).invoke()
            val selection = it.getArgument<AllowanceSelectionInput>(1)
            selections += selection
            acceptedChecks += it.getArgument<PaymentExecutionChecks>(2)
            AllowanceAssociationRecord(
                request = fixtures.accountingScope(it.getArgument<PaymentRequestScope>(0).paymentRequestId),
                revisions = listOf(
                    AllowanceAssociationRevision(
                        revision = 1uL,
                        allowanceId = selection.allowanceId,
                        effectiveFrom = null,
                        authorizationId = null,
                        authorizedAt = selection.trustedTime,
                    ),
                ),
            )
        }
        whenever(sdk.claimPaymentRequestForExecution(any(), any())).thenReturn(mock<PaymentRequestRecord>())
        whenever(sdk.processOutboundPrivateMessages(any()))
            .thenReturn(OutboundPrivateSendReport(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()))
        whenever(sdk.receivePrivateMessages(any()))
            .thenReturn(PrivateStreamIntakeReport(null, emptyList(), emptyList()))
    }

    private suspend fun stubAttempts() {
        val preparedAutomatic = PaymentAttemptDecision.Ready(
            fixtures.attemptRecord(AUTOMATIC_ATTEMPT_ID, status = PaymentExecutionStatus.PREPARED),
        )
        val submittedAutomatic = PaymentAttemptDecision.Ready(
            fixtures.attemptRecord(AUTOMATIC_ATTEMPT_ID, status = PaymentExecutionStatus.SUBMITTED),
        )
        val preparedManual = PaymentAttemptDecision.Ready(
            fixtures.attemptRecord(
                MANUAL_ATTEMPT_ID,
                mode = PaymentExecutionMode.MANUAL,
                allowanceId = null,
                status = PaymentExecutionStatus.PREPARED,
            ),
        )
        val submittedManual = PaymentAttemptDecision.Ready(
            fixtures.attemptRecord(
                MANUAL_ATTEMPT_ID,
                mode = PaymentExecutionMode.MANUAL,
                allowanceId = null,
                status = PaymentExecutionStatus.SUBMITTED,
            ),
        )
        val recordedAttempt = fixtures.attemptRecord(AUTOMATIC_ATTEMPT_ID, status = PaymentExecutionStatus.SUCCEEDED)

        whenever(sdk.reserveAutomaticPayment(any(), any(), any())).doSuspendableAnswer {
            reservedAssociationRevisions += (it.arguments[1] as Long).toULong()
            automaticReservation ?: preparedAutomatic
        }
        whenever(sdk.reserveManualPayment(any(), any())).doSuspendableAnswer { manualReservation ?: preparedManual }
        whenever(sdk.beginPaymentExecution(any(), any())).doSuspendableAnswer {
            beginDecision ?: if (it.getArgument<String>(0) == MANUAL_ATTEMPT_ID) submittedManual else submittedAutomatic
        }
        whenever(sdk.recordPaymentOutcome(any())).doSuspendableAnswer {
            recordedOutcomes += it.getArgument<PaymentOutcomeReport>(0)
            recordedAttempt
        }
        whenever(sdk.markPaymentManualOnly(any())).doSuspendableAnswer {
            PaymentOccurrenceRecord(
                key = PaymentOccurrenceKey(fixtures.accountingScope("manual-only"), billingPeriod = null),
                disposition = PaymentDisposition.ManualOnly,
                allowanceId = null,
                associationRevision = null,
                attempts = emptyList(),
            )
        }
    }

    private suspend fun stubPayer() {
        whenever(payer.resolve(any(), any())).thenReturn(Result.success(lightningPayment()))
        whenever(payer.canPay(any())).thenReturn(true)
        whenever(payer.acceptOnThisInstall<AllowanceAssociationRecord>(any(), any())).doSuspendableAnswer {
            runCatching { it.getArgument<suspend () -> AllowanceAssociationRecord>(1).invoke() }
        }
        whenever(payer.consumePaymentList(any(), any(), any())).thenReturn(Result.success(Unit))
        whenever(payer.releasePaymentList(any(), any(), any())).thenReturn(Result.success(Unit))
        whenever(payer.prepareProof(any(), any(), any(), anyOrNull())).thenReturn(Result.success(Unit))
        whenever(payer.associateLightningPayment(any(), any(), any(), any())).thenReturn(Result.success(Unit))
        whenever(
            payer.payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
        ).thenReturn(Result.success(PAYMENT_HASH))
        whenever(payer.failLightningPayment(any(), any(), any())).thenReturn(true)
        whenever(payer.discardLightningProof(any(), any())).thenReturn(Result.success(Unit))
        whenever(payer.lightningPaymentState(any())).thenAnswer { paymentStates[it.getArgument<String>(0)] }
        whenever(payer.canListLightningPayments()).thenAnswer { listsPayments }
        whenever(payer.isUnknownSendUnsent(any())).thenReturn(true)
    }

    // region An open payment from Savings

    private val openPayment = OnchainOpenPayment("aa", listOf("aa"), OnchainOpenPayment.State.DROPPED)

    private suspend fun autoPay() = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

    private suspend fun verifyNothingAcceptedOrPaid() {
        verify(sdk, never()).claimPaymentRequestForExecution(any(), any())
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verify(sdk, never()).reserveAutomaticPayment(any(), any(), any())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a request that an open payment may be for is left to the user for good`() = test {
        val request = fixtures.paymentRequest()
        val conflicts = listOf(
            OnchainOpenPaymentConflict.Same(openPayment),
            OnchainOpenPaymentConflict.Unknown(openPayment),
        )
        for (conflict in conflicts) {
            openPaymentConflict = Result.success(conflict)
            assertEquals(PaykitAllowanceAutoPayResult.MANUAL, autoPay())
        }

        verify(openPayments, times(2)).unattendedPaymentConflict(
            OnchainPaymentEvidence(contactPublicKey = request.counterparty, requestId = request.id),
        )
        verify(sdk, times(2)).markPaymentManualOnly(any())
        verify(openPayments, times(2)).noteHeldRequest(request.id, openPayment)
        verifyNothingAcceptedOrPaid()
    }

    @Test
    fun `an open payment to another contact does not hold a request`() = test {
        openPaymentConflict = Result.success(OnchainOpenPaymentConflict.Other)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, autoPay())

        verify(sdk, never()).markPaymentManualOnly(any())
    }

    @Test
    fun `a request left to the user stays so once the earlier payment is no longer open`() = test {
        val request = fixtures.paymentRequest()
        val marked = fixtures.occurrence(request.paymentRequestId, emptyList(), allowanceId = null)
            .copy(disposition = PaymentDisposition.ManualOnly)
        accountingState = fixtures.accountingState(occurrences = listOf(marked))

        // As after a restart, or with another total paid automatically: only Paykit's mark tells
        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, autoPay())

        verify(openPayments, never()).unattendedPaymentConflict(any())
        verifyNothingAcceptedOrPaid()
    }

    @Test
    fun `a request waits for a later pass while the ledger cannot be read or reconciled`() = test {
        // The first read reconciles, the second looks for the mark that leaves a request to the user, the third counts
        // what the allowances paid
        for (failing in 1..3) {
            var reads = 0
            whenever(sdk.allowanceAccountingState()).thenAnswer {
                if (++reads == failing) throw TestAllowanceError("read")
                accountingState
            }
            assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, autoPay(), "read $failing")
        }

        whenever(sdk.allowanceAccountingState()).thenAnswer { accountingState }
        accountingState = accountingState?.copy(requiresReconciliation = true)
        whenever(sdk.reconcileAllowanceAccounting(any())).doSuspendableAnswer { throw TestAllowanceError("write") }
        assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, autoPay())

        verify(openPayments, times(1)).unattendedPaymentConflict(any())
        verifyNothingAcceptedOrPaid()
    }

    @Test
    fun `a request waits for a later pass while its allowances cannot be evaluated`() = test {
        whenever(sdk.evaluateAllowanceCandidates(any(), any())).doSuspendableAnswer { throw TestAllowanceError("read") }

        assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, autoPay())

        verifyNothingAcceptedOrPaid()
    }

    @Test
    fun `a request is left to the user where no ledger is there yet`() = test {
        val request = fixtures.paymentRequest()
        accountingState = null
        // The SDK refuses the mark without a ledger
        whenever(sdk.markPaymentManualOnly(any())).doSuspendableAnswer {
            if (accountingState == null) throw TestAllowanceError("no ledger")
            fixtures.occurrence(request.paymentRequestId, emptyList(), allowanceId = null)
        }

        sut.activate(identity)
        assertTrue(sut.markManualOnly(request).isSuccess)
        verify(sdk).markPaymentManualOnly(any())
        assertEquals(1, reconciliations.size)
        assertEquals(emptySet(), unmarked)
    }

    @Test
    fun `a request left to the user with allowances off is not paid once they are on`() = test {
        val request = fixtures.paymentRequest()
        accountingState = null
        whenever(sdk.markPaymentManualOnly(any())).doSuspendableAnswer { throw TestAllowanceError("no ledger") }
        // The earlier payment can be sent again
        assertTrue(sut.markManualOnly(request).isSuccess)
        assertEquals(setOf(request.id), unmarked)

        // Allowances on: it waits until the mark is set
        accountingState = fixtures.accountingState()
        assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, autoPay())
        verifyNothingAcceptedOrPaid()

        clearInvocations(sdk)
        whenever(sdk.markPaymentManualOnly(any())).doSuspendableAnswer {
            fixtures.occurrence(request.paymentRequestId, emptyList(), allowanceId = null)
        }
        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, autoPay())
        val scope = PaymentRequestScope(request.counterparty, request.paymentRequestId)
        verify(sdk).markPaymentManualOnly(PaymentOccurrence(scope, billingPeriod = null))
        verifyNothingAcceptedOrPaid()
    }

    @Test
    fun `with a ledger a mark that fails is noted and told, and it works with allowances off`() = test {
        val request = fixtures.paymentRequest()
        whenever(sdk.markPaymentManualOnly(any())).doSuspendableAnswer { throw TestAllowanceError("store") }
        assertTrue(sut.markManualOnly(request).isFailure)
        assertEquals(setOf(request.id), unmarked)

        unmarked.clear()
        var isReadable = false
        whenever(sdk.allowanceAccountingState()).thenAnswer {
            if (isReadable) accountingState else throw TestAllowanceError("read")
        }
        assertTrue(sut.markManualOnly(request).isFailure)
        assertEquals(setOf(request.id), unmarked)

        unmarked.clear()
        isReadable = true
        whenever(sdk.markPaymentManualOnly(any())).doSuspendableAnswer {
            fixtures.occurrence(request.paymentRequestId, emptyList(), allowanceId = null)
        }
        assertTrue(sut.markManualOnly(request).isSuccess)
        assertEquals(emptySet(), unmarked)
    }

    @Test
    fun `only the due period of a subscription is left to the user`() = test {
        val period = PaykitBillingPeriod(Instant.parse("2026-09-01T00:00:00Z"), Instant.parse("2026-10-01T00:00:00Z"))
        val next = PaykitBillingPeriod(Instant.parse("2026-10-01T00:00:00Z"), Instant.parse("2026-11-01T00:00:00Z"))
        val request = fixtures.paymentRequest().copy(billingPeriod = period)
        val scope = PaymentRequestScope(request.counterparty, request.paymentRequestId)
        val marked = fixtures.occurrence(request.paymentRequestId, emptyList(), allowanceId = null).let {
            // The SDK's own spelling of the same times
            val key = AccountingBillingPeriod("2026-09-01T00:00:00+00:00", "2026-10-01T00:00:00+00:00")
            it.copy(key = it.key.copy(billingPeriod = key), disposition = PaymentDisposition.ManualOnly)
        }
        whenever(sdk.markPaymentManualOnly(any())).thenReturn(marked)

        assertTrue(sut.markManualOnly(request).isSuccess)
        verify(sdk).markPaymentManualOnly(PaymentOccurrence(scope, period.sdkValue))

        // Marked once, and the next period on its own
        accountingState = fixtures.accountingState(occurrences = listOf(marked))
        assertTrue(sut.markManualOnly(request).isSuccess)
        assertTrue(sut.markManualOnly(request.copy(billingPeriod = next)).isSuccess)
        verify(sdk, times(1)).markPaymentManualOnly(PaymentOccurrence(scope, period.sdkValue))
        verify(sdk).markPaymentManualOnly(PaymentOccurrence(scope, next.sdkValue))
    }

    @Test
    fun `a request waits for a later pass while the open payments or the mark fail`() = test {
        openPaymentConflict = Result.failure(OnchainOpenPaymentsUnreadable())
        assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, autoPay())
        verify(sdk, never()).markPaymentManualOnly(any())

        openPaymentConflict = Result.success(OnchainOpenPaymentConflict.Same(openPayment))
        whenever(sdk.markPaymentManualOnly(any())).doSuspendableAnswer { throw TestAllowanceError("store") }
        assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, autoPay())
        assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, autoPay())

        verify(sdk, times(2)).markPaymentManualOnly(any())
        verify(openPayments, never()).noteHeldRequest(any(), any())
        verifyNothingAcceptedOrPaid()
    }

    @Test
    fun `a request with a payment that runs or is done takes no mark`() = test {
        val request = fixtures.paymentRequest()
        openPaymentConflict = Result.success(OnchainOpenPaymentConflict.Same(openPayment))
        for (status in listOf(PaymentExecutionStatus.UNKNOWN, PaymentExecutionStatus.SUCCEEDED)) {
            val attempt = fixtures.attemptRecord(MANUAL_ATTEMPT_ID, status = status)
            accountingState = fixtures.accountingState(
                occurrences = listOf(fixtures.occurrence(request.paymentRequestId, listOf(attempt))),
            )
            assertEquals(PaykitAllowanceAutoPayResult.MANUAL, autoPay())
            assertIs<PaykitAllowanceError.PaymentAlreadyRecorded>(sut.markManualOnly(request).exceptionOrNull())
        }
        verify(sdk, never()).markPaymentManualOnly(any())

        // A failed one takes it
        val failed = fixtures.attemptRecord(MANUAL_ATTEMPT_ID, status = PaymentExecutionStatus.FAILED)
        accountingState = fixtures.accountingState(
            occurrences = listOf(fixtures.occurrence(request.paymentRequestId, listOf(failed))),
        )
        assertTrue(sut.markManualOnly(request).isSuccess)
        verify(sdk).markPaymentManualOnly(any())
    }

    @Test
    fun `a request left to the user is paid by a swipe once`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()
        assertTrue(sut.markManualOnly(request).isSuccess)

        assertEquals(MANUAL_ATTEMPT_ID, sut.beginManualPayment(request, fixtures.lightningIdentifier).getOrThrow())

        manualReservation = PaymentAttemptDecision.Blocked(AllowanceAccountingBlock.PaymentAlreadyRecorded)
        val second = sut.beginManualPayment(request, fixtures.lightningIdentifier)
        assertIs<PaykitAllowanceError.PaymentAlreadyRecorded>(second.exceptionOrNull())
    }

    // endregion

    // region Admission

    @Test
    fun `uncovered request never reaches the SDK`() = test {
        val request = fixtures.paymentRequest()
        val uncovering = listOf(
            emptyList(),
            listOf(fixtures.allowance(role = PaykitAllowance.Role.ALLOWEE)),
            listOf(fixtures.allowance(state = AllowanceLifecycleState.PROPOSED)),
            listOf(fixtures.allowance(state = AllowanceLifecycleState.ENDED)),
            listOf(fixtures.allowance(counterparty = fixtures.otherCounterpartyKey)),
        )

        for (allowances in uncovering) {
            assertEquals(PaykitAllowanceAutoPayResult.NOT_COVERED, sut.autoPay(request, allowances, identity))
        }
        verifyNoInteractions(sdk, payer, keychain)
    }

    @Test
    fun `covered lightning request runs admission in order and hands off to the node`() = test {
        val request = fixtures.paymentRequest()

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, result)
        val order = inOrder(sdk, payer)
        order.verify(sdk).evaluateAllowanceCandidates(any(), any())
        order.verify(payer).resolve(eq(request), eq(listOf(fixtures.lightningIdentifier)))
        order.verify(payer).acceptOnThisInstall<AllowanceAssociationRecord>(eq(request), any())
        order.verify(sdk).claimPaymentRequestForExecution(request.counterparty, request.paymentRequestId)
        order.verify(sdk).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        order.verify(sdk).reserveAutomaticPayment(any(), any(), any())
        order.verify(sdk).receivePrivateMessages(request.counterparty)
        order.verify(sdk).beginPaymentExecution(eq(AUTOMATIC_ATTEMPT_ID), any())
        order.verify(payer).consumePaymentList(request.counterparty, lightningPayment().context, AUTOMATIC_ATTEMPT_ID)
        order.verify(payer).prepareProof(request, fixtures.lightningIdentifier, PAYMENT_APP_ID, ALLOWANCE_ID)
        order.verify(payer).associateLightningPayment(
            request,
            PAYMENT_HASH,
            fixtures.lightningIdentifier,
            PAYMENT_APP_ID,
        )
        order.verify(payer).payLightning(any(), eq(INVOICE), isNull(), anyOrNull(), any())
        verify(sdk, never()).recordPaymentOutcome(any())
        // The proof delivered after the payment sends the queued acceptance with it.
        verify(sdk, never()).processOutboundPrivateMessages(any())
        assertEquals(listOf(PaykitAllowanceTime.format(fixtures.now)), evaluatedTrustedTimes)
        assertEquals(listOf(ALLOWANCE_ID), selections.map { it.allowanceId })
        assertEquals(listOf(fixtures.lightningIdentifier), acceptedChecks.map { it.paymentEndpointIdentifier })
        assertEquals(listOf(1uL), reservedAssociationRevisions)

        val entry = sut.localState(identity).journal.single()
        assertEquals(AUTOMATIC_ATTEMPT_ID, entry.attemptId)
        assertEquals(Stage.SENT, entry.stage)
        assertTrue(entry.isAutomatic)
        assertEquals(request.id, entry.requestId)
        assertEquals(ALLOWANCE_ID, entry.allowanceId)
        assertEquals(1_000uL, entry.amountSats)
        assertEquals(PAYMENT_HASH, entry.paymentHash)
        assertEquals(fixtures.lightningIdentifier, entry.paymentEndpointIdentifier)
        assertFalse(sut.isHandling(request.id))
    }

    @Test
    fun `a request kept manual after its acceptance sends the acceptance at once`() = test {
        automaticReservation = PaymentAttemptDecision.Blocked(AllowanceAccountingBlock.ManualOnly)
        val request = fixtures.paymentRequest()

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk).processOutboundPrivateMessages(request.counterparty)
    }

    @Test
    fun `an automatic payment asks for a backup before it leaves the wallet`() = test {
        var backups = 0
        backgroundScope.launch { sut.spendBackups.collect { backups++ } }
        whenever(payer.payLightning(any(), any(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            assertEquals(1, backups)
            assertEquals(Stage.SENDING, sut.localState(identity).journal.single().stage)
            Result.success(PAYMENT_HASH)
        }

        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        verify(payer).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a request counts as paid only once its payment may have left`() = test {
        val request = fixtures.paymentRequest()
        for (stage in Stage.entries) {
            seedJournal(journalEntry(MANUAL_ATTEMPT_ID, request, stage, PAYMENT_HASH))
            val expected = stage in setOf(Stage.SENDING, Stage.SENT, Stage.UNKNOWN, Stage.SUCCEEDED)
            assertEquals(expected, sut.localState(identity).hasSentPayment(request.id), "stage '$stage'")
        }
    }

    @Test
    fun `automatic lightning payment caps routing fees at one percent of the request`() = test {
        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        // A 1 000 sat request may spend at most 10 sat (10 000 msat) on routing fees.
        verify(payer).payLightning(any(), eq(INVOICE), isNull(), anyOrNull(), eq(10_000uL))
    }

    @Test
    fun `node settlement that arrives before the send call returns is kept`() = test {
        sut.activate(identity)
        whenever(payer.payLightning(any(), any(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = true)
            Result.success(PAYMENT_HASH)
        }

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, result)
        assertEquals(Stage.SUCCEEDED, sut.localState(identity).journal.single().stage)
        assertEquals(listOf(PaymentOutcomeReport(AUTOMATIC_ATTEMPT_ID, PaymentOutcome.SUCCEEDED)), recordedOutcomes)
    }

    @Test
    fun `amount-less invoice is paid exactly the requested amount`() = test {
        whenever(payer.resolve(any(), any()))
            .thenReturn(Result.success(lightningPayment().copy(lightningInvoiceHasAmount = false)))

        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        verify(payer).payLightning(any(), eq(INVOICE), eq(1_000uL), anyOrNull(), any())
    }

    @Test
    fun `request waits without acceptance while the payee's payment list is pending`() = test {
        whenever(payer.resolve(any(), any())).thenReturn(Result.failure(PaykitAllowanceError.PaymentListPending))

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
    }

    @Test
    fun `allowances turned off before acceptance leave the request without acceptance`() = test {
        sut.activate(identity)
        whenever(payer.resolve(any(), any())).doSuspendableAnswer {
            sut.activate(null)
            Result.success(lightningPayment())
        }

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `allowances turned off while the acceptance waits leave the request without acceptance`() = test {
        sut.activate(identity)
        whenever(payer.acceptOnThisInstall<AllowanceAssociationRecord>(any(), any())).doSuspendableAnswer {
            sut.stopAdmitting()
            runCatching { it.getArgument<suspend () -> AllowanceAssociationRecord>(1).invoke() }
        }

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).claimPaymentRequestForExecution(any(), any())
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
    }

    @Test
    fun `allowances turned off while the claim waits leave the request without acceptance`() = test {
        sut.activate(identity)
        whenever(sdk.claimPaymentRequestForExecution(any(), any())).doSuspendableAnswer {
            sut.stopAdmitting()
            mock<PaymentRequestRecord>()
        }

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertTrue(selections.isEmpty())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `allowances turned off while the acceptance waits for the SDK lock leave the request without acceptance`() =
        test {
            sut.activate(identity)
            beforeAcceptance = { sut.stopAdmitting() }

            val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

            assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
            assertTrue(selections.isEmpty())
            verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
        }

    @Test
    fun `a payment sent before allowances turned off still settles`() = test {
        sut.activate(identity)
        seedJournal(journalEntry("attempt-1", fixtures.paymentRequest(), Stage.SENT, paymentHash = PAYMENT_HASH))

        sut.pause(identity)
        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = true)

        assertEquals(listOf(Stage.SUCCEEDED), sut.localState(identity).journal.map { it.stage })
    }

    @Test
    fun `payment proof is measured with its allowance before the request is accepted`() = test {
        val request = fixtures.paymentRequest()
        whenever(
            sdk.paymentProofEventLength(any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())
        ).thenReturn(PaykitSdkService.MAX_MESSAGE_BYTES.toUInt())

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, result)
        val order = inOrder(sdk, payer)
        order.verify(sdk).paymentProofEventLength(
            paymentReference = request.paymentReference,
            paymentAppId = PAYMENT_APP_ID,
            paymentEndpointIdentifier = fixtures.lightningIdentifier,
            proofJson = PaykitPaymentProofKind.Lightning.longestProofJson(),
            billingPeriod = null,
            conversionQuoteId = null,
            allowanceId = ALLOWANCE_ID,
        )
        order.verify(payer).acceptOnThisInstall<AllowanceAssociationRecord>(eq(request), any())
    }

    @Test
    fun `request whose payment proof would not fit one message stays manual without acceptance`() = test {
        whenever(
            sdk.paymentProofEventLength(any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull())
        ).thenReturn(PaykitSdkService.MAX_MESSAGE_BYTES.toUInt() + 1u)

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(payer, never()).acceptOnThisInstall<AllowanceAssociationRecord>(any(), any())
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verify(sdk, never()).reserveAutomaticPayment(any(), any(), any())
    }

    @Test
    fun `request neither the channels nor Spark can fund stays manual without claim or acceptance`() = test {
        whenever(payer.canPay(any())).thenReturn(false)
        val request = fixtures.paymentRequest()

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(payer, never()).acceptOnThisInstall<AllowanceAssociationRecord>(any(), any())
        verify(sdk, never()).claimPaymentRequestForExecution(any(), any())
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verify(sdk, never()).reserveAutomaticPayment(any(), any(), any())
    }

    @Test
    fun `request the wallet can fund is accepted after the funds check`() = test {
        val request = fixtures.paymentRequest()

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, result)
        val order = inOrder(payer, sdk)
        order.verify(payer).canPay(any())
        order.verify(payer).acceptOnThisInstall<AllowanceAssociationRecord>(eq(request), any())
        order.verify(sdk).acceptPaymentRequestAutomatically(any(), any(), any(), any())
    }

    @Test
    fun `blocked candidate stays manual without acceptance`() = test {
        candidates = listOf(candidate(blocked = AllowanceAccountingBlock.SharedRule("amount_outside_range")))

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk).evaluateAllowanceCandidates(any(), any())
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verify(sdk, never()).reserveAutomaticPayment(any(), any(), any())
        verifyNoInteractions(payer)
    }

    @Test
    fun `allowance without per-payment and monthly limits never pays automatically`() = test {
        val request = fixtures.paymentRequest(amountSats = 50_000_000uL)
        val unbounded = fixtures.allowance(perPaymentMaxSats = null, monthlyLimitSats = null, monthlyAnchor = null)

        val result = sut.autoPay(request, listOf(unbounded), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `automatic lightning payment carries the request's submission deadline`() = test {
        val request = fixtures.paymentRequest()

        sut.autoPay(request, listOf(fixtures.allowance()), identity)

        verify(payer).payLightning(any(), any(), anyOrNull(), eq(request.submissionDeadline(null)), any())
    }

    @Test
    fun `request above the per-payment limit stays manual and notifies once`() = test {
        collectEvents()
        candidates = listOf(candidate(blocked = AllowanceAccountingBlock.SharedRule("amount_outside_range")))
        val request = fixtures.paymentRequest()
        val allowances = listOf(fixtures.allowance(perPaymentMaxSats = 500uL))

        val first = sut.autoPay(request, allowances, identity)
        val second = sut.autoPay(request, allowances, identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, first)
        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, second)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
        assertEquals(
            listOf<PaykitAllowanceEvent>(PaykitAllowanceEvent.LimitReached(fixtures.counterpartyKey, 1_000uL)),
            events
        )
    }

    @Test
    fun `over the monthly cap stays manual and notifies once`() = test {
        collectEvents()
        accountingState = stateNearTheMonthlyCap()
        val request = fixtures.paymentRequest()

        val first = sut.autoPay(request, listOf(fixtures.allowance()), identity)
        val second = sut.autoPay(request, listOf(fixtures.allowance()), identity)
        val limitReached: PaykitAllowanceEvent = PaykitAllowanceEvent.LimitReached(fixtures.counterpartyKey, 1_000uL)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, first)
        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, second)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verify(sdk, never()).reserveAutomaticPayment(any(), any(), any())
        verifyNoInteractions(payer)
        assertEquals(listOf(limitReached), events)
    }

    @Test
    fun `a ledger older than one already read keeps the request manual`() = test {
        sut.updateLocalState(identity) { it.copy(ledgerRevisionFloor = 5uL) }
        accountingState = fixtures.accountingState(revision = 4uL)

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
        assertEquals(5uL, sut.localState(identity).ledgerRevisionFloor)
    }

    @Test
    fun `resuming takes the ledger read now while this wallet's own spending still counts`() = test {
        sut.activate(identity)
        val spend = PaykitAllowanceLocalState.AutomaticSpend(
            attemptId = "local-1",
            counterparty = fixtures.counterpartyKey,
            allowanceId = ALLOWANCE_ID,
            amountSats = 49_500uL,
            admittedAtMillis = fixtures.now.toEpochMilliseconds(),
        )
        sut.updateLocalState(identity) { it.copy(ledgerRevisionFloor = 5uL, automaticSpends = listOf(spend)) }
        accountingState = fixtures.accountingState(revision = 4uL)

        val pausedBefore = sut.isLedgerBehind(identity)
        sut.acceptCurrentLedger(identity)
        val overLimit = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)
        sut.updateLocalState(identity) { it.copy(automaticSpends = emptyList()) }
        val underLimit = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertTrue(pausedBefore)
        assertFalse(sut.isLedgerBehind(identity))
        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, overLimit)
        assertEquals(PaykitAllowanceAutoPayResult.STARTED, underLimit)
    }

    @Test
    fun `a restored wallet keeps requests manual until automatic payments resume`() = test {
        PaykitAllowanceStore(keychain).pauseAfterRestore()
        val request = fixtures.paymentRequest()

        val paused = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, paused)
        assertTrue(sut.isPausedAfterRestore())
        verify(sdk, never()).evaluateAllowanceCandidates(any(), any())
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)

        sut.resumeAfterRestore()
        val resumed = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertFalse(sut.isPausedAfterRestore())
        assertEquals(PaykitAllowanceAutoPayResult.STARTED, resumed)
    }

    @Test
    fun `an allowance with limits this wallet does not check keeps the request manual`() = test {
        collectEvents()
        val request = fixtures.paymentRequest()

        val unchecked = sut.autoPay(request, listOf(fixtures.allowance(hasUncheckedLimits = true)), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, unchecked)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
        assertTrue(events.isEmpty(), "Limits this wallet does not check raise no Limit Reached")

        val bounded = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, bounded)
    }

    @Test
    fun `only the strict ledger check fails when the ledger cannot be read`() = test {
        sut.updateLocalState(identity) { it.copy(ledgerRevisionFloor = 5uL) }
        var failLedgerRead = true
        whenever(sdk.allowanceAccountingState()).doSuspendableAnswer {
            if (failLedgerRead) throw TestAllowanceError("ledger")
            accountingState
        }

        assertFalse(sut.isLedgerBehind(identity))
        assertIs<TestAllowanceError>(runSuspendCatching { sut.isLedgerBehindOrThrow(identity) }.exceptionOrNull())

        failLedgerRead = false
        accountingState = fixtures.accountingState(revision = 4uL)

        assertTrue(sut.isLedgerBehindOrThrow(identity))
    }

    @Test
    fun `a ledger that goes behind this wallet during admission keeps the request manual`() = test {
        sut.updateLocalState(identity) { it.copy(ledgerRevisionFloor = 5uL) }
        whenever(sdk.allowanceAccountingState())
            .thenReturn(fixtures.accountingState(revision = 5uL), fixtures.accountingState(revision = 3uL))

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
    }

    @Test
    fun `recovery leaves a ledger behind the floor unwritten`() = test {
        sut.updateLocalState(identity) { it.copy(ledgerRevisionFloor = 5uL) }
        accountingState = fixtures.accountingState(revision = 4uL, requiresReconciliation = true)

        sut.recover(identity)

        assertTrue(reconciliations.isEmpty())
        assertEquals(5uL, sut.localState(identity).ledgerRevisionFloor)
    }

    @Test
    fun `a missing ledger after one was read keeps the request manual`() = test {
        sut.updateLocalState(identity) { it.copy(ledgerRevisionFloor = 5uL) }
        accountingState = null

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertTrue(reconciliations.isEmpty())
        verifyNoInteractions(payer)
    }

    @Test
    fun `a request waits for a later pass while the floor cannot be saved`() = test {
        accountingState = fixtures.accountingState(revision = 7uL)
        failSave = { it.contains("\"ledgerRevisionFloor\":7") }

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.DEFERRED, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
    }

    @Test
    fun `an automatic payment raises the ledger floor`() = test {
        accountingState = fixtures.accountingState(revision = 7uL)

        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(7uL, sut.localState(identity).ledgerRevisionFloor)
    }

    @Test
    fun `local spending above the ledger's keeps the request manual`() = test {
        val spend = PaykitAllowanceLocalState.AutomaticSpend(
            attemptId = "local-1",
            counterparty = fixtures.counterpartyKey,
            allowanceId = ALLOWANCE_ID,
            amountSats = 49_500uL,
            admittedAtMillis = Instant.parse("2026-09-20T10:00:00Z").toEpochMilliseconds(),
        )
        sut.updateLocalState(identity) { it.copy(automaticSpends = listOf(spend)) }

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
    }

    @Test
    fun `an automatic payment counts locally until it fails`() = test {
        sut.activate(identity)

        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)
        val spend = sut.localState(identity).automaticSpends.single()
        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)

        assertEquals(AUTOMATIC_ATTEMPT_ID, spend.attemptId)
        assertEquals(1_000uL, spend.amountSats)
        assertTrue(sut.localState(identity).automaticSpends.isEmpty())
    }

    @Test
    fun `a failed automatic payment sends its acceptance once it settles`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()

        sut.autoPay(request, listOf(fixtures.allowance()), identity)
        verify(sdk, never()).processOutboundPrivateMessages(any())
        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)

        verify(sdk).processOutboundPrivateMessages(request.counterparty)
    }

    @Test
    fun `recovery drops the spend of a failed attempt the journal no longer holds`() = test {
        val spend = PaykitAllowanceLocalState.AutomaticSpend(
            attemptId = "trimmed-1",
            counterparty = fixtures.counterpartyKey,
            allowanceId = ALLOWANCE_ID,
            amountSats = 1_000uL,
            admittedAtMillis = 1L,
        )
        sut.updateLocalState(identity) { it.copy(automaticSpends = listOf(spend)) }
        accountingState = fixtures.accountingState(
            occurrences = listOf(
                fixtures.occurrence(
                    "trimmed-1",
                    listOf(fixtures.attemptRecord("trimmed-1", status = PaymentExecutionStatus.FAILED)),
                ),
            ),
        )

        sut.recover(identity)

        assertTrue(sut.localState(identity).automaticSpends.isEmpty())
    }

    @Test
    fun `spending the ledger lacks adds to the ledger's own`() = test {
        val spend = PaykitAllowanceLocalState.AutomaticSpend(
            attemptId = "local-1",
            counterparty = fixtures.counterpartyKey,
            allowanceId = ALLOWANCE_ID,
            amountSats = 25_000uL,
            admittedAtMillis = fixtures.now.toEpochMilliseconds(),
        )
        sut.updateLocalState(identity) { it.copy(automaticSpends = listOf(spend)) }
        accountingState = fixtures.accountingState(
            occurrences = listOf(
                fixtures.occurrence(
                    "other-install",
                    listOf(
                        fixtures.attemptRecord(
                            "other-1",
                            amount = "0.00025",
                            status = PaymentExecutionStatus.SUCCEEDED,
                        ),
                    ),
                ),
            ),
        )

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
    }

    @Test
    fun `a request this wallet already paid never pays automatically again`() = test {
        val request = fixtures.paymentRequest()
        seedJournal(journalEntry(AUTOMATIC_ATTEMPT_ID, request, Stage.SENT, PAYMENT_HASH))

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
    }

    @Test
    fun `recovery keeps a sent attempt the ledger still holds as prepared`() = test {
        val request = fixtures.paymentRequest()
        val spend = PaykitAllowanceLocalState.AutomaticSpend(
            attemptId = AUTOMATIC_ATTEMPT_ID,
            counterparty = fixtures.counterpartyKey,
            allowanceId = ALLOWANCE_ID,
            amountSats = 1_000uL,
            admittedAtMillis = fixtures.now.toEpochMilliseconds(),
        )
        seedJournal(journalEntry(AUTOMATIC_ATTEMPT_ID, request, Stage.SENT, PAYMENT_HASH))
        sut.updateLocalState(identity) { it.copy(automaticSpends = listOf(spend)) }
        accountingState = fixtures.accountingState(
            occurrences = listOf(
                fixtures.occurrence(
                    request.paymentRequestId,
                    listOf(fixtures.attemptRecord(AUTOMATIC_ATTEMPT_ID, status = PaymentExecutionStatus.PREPARED)),
                ),
            ),
        )

        sut.recover(identity)

        verify(sdk, never()).recordPaymentOutcome(any())
        assertEquals(listOf(spend), sut.localState(identity).automaticSpends)
        assertEquals(Stage.SENT, sut.localState(identity).journal.single().stage)
    }

    @Test
    fun `an allowance seen ended never pays automatically again`() = test {
        sut.rememberEndedAllowances(identity, listOf(fixtures.allowance(state = AllowanceLifecycleState.ENDED)))

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an end saved during a handoff reaches the sdk after it`() = test {
        val handoffStarted = CompletableDeferred<Unit>()
        val handoffReleased = CompletableDeferred<Unit>()
        val submitted = PaymentAttemptDecision.Ready(
            fixtures.attemptRecord(AUTOMATIC_ATTEMPT_ID, status = PaymentExecutionStatus.SUBMITTED),
        )
        whenever(sdk.beginPaymentExecution(any(), any())).doSuspendableAnswer {
            handoffStarted.complete(Unit)
            handoffReleased.await()
            submitted
        }
        var isEndSent = false
        val payment = launch { sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity) }
        handoffStarted.await()

        val end = launch { sut.rememberEnding(identity, listOf(fixtures.allowance())) { isEndSent = true } }
        runCurrent()

        assertFalse(isEndSent)
        assertTrue(sut.localState(identity).endedAllowanceIds.isEmpty())
        handoffReleased.complete(Unit)
        payment.join()
        end.join()
        assertTrue(isEndSent)
        assertEquals(setOf(fixtures.allowance().key), sut.localState(identity).endedAllowanceIds)
    }

    @Test
    fun `another contact's payments under the same allowance id never fill this contact's cap`() = test {
        collectEvents()
        val otherScope = PaymentAccountingScope(
            localPublicKey = fixtures.identityKey,
            counterparty = fixtures.otherCounterpartyKey,
            paymentRequestId = "other-paid",
        )
        accountingState = fixtures.accountingState(
            occurrences = listOf(
                PaymentOccurrenceRecord(
                    key = PaymentOccurrenceKey(request = otherScope, billingPeriod = null),
                    disposition = PaymentDisposition.Automatic,
                    allowanceId = ALLOWANCE_ID,
                    associationRevision = 1uL,
                    attempts = listOf(paidAttempt("other-paid", "0.000495", "2026-09-05T10:00:00Z")),
                ),
            ),
        )
        val allowances = listOf(
            fixtures.allowance(counterparty = fixtures.otherCounterpartyKey),
            fixtures.allowance(),
        )

        val result = sut.autoPay(fixtures.paymentRequest(), allowances, identity)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, result)
        assertTrue(events.none { it is PaykitAllowanceEvent.LimitReached })
    }

    @Test
    fun `execution claim held by another app keeps the request manual before any acceptance`() = test {
        whenever(sdk.claimPaymentRequestForExecution(any(), any())).doSuspendableAnswer {
            error("Another app owns the execution claim")
        }

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verify(sdk, never()).reserveAutomaticPayment(any(), any(), any())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `blocked reservation marks the payment manual only`() = test {
        collectEvents()
        automaticReservation = PaymentAttemptDecision.Blocked(
            AllowanceAccountingBlock.SharedRule("period_amount_limit"),
        )
        val request = fixtures.paymentRequest()

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        val limitReached: PaykitAllowanceEvent = PaykitAllowanceEvent.LimitReached(fixtures.counterpartyKey, 1_000uL)
        val scope = PaymentRequestScope(request.counterparty, request.paymentRequestId)
        verify(sdk).markPaymentManualOnly(PaymentOccurrence(scope, billingPeriod = null))
        verify(sdk, never()).beginPaymentExecution(any(), any())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
        assertEquals(emptyList(), sut.localState(identity).journal)
        assertEquals(listOf(limitReached), events)
    }

    @Test
    fun `a bitcoin request that also offers a USDT rail is paid automatically`() = test {
        val request = fixtures.paymentRequest().copy(
            pricing = PaykitRequestPricing(PaymentConversion.Fixed(listOf(ConversionRate("usdt-arbitrum", "100000")))),
        )

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, result)
        verify(payer).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a reservation blocked for another reason keeps the request manual without Limit Reached`() = test {
        collectEvents()
        automaticReservation = PaymentAttemptDecision.Blocked(AllowanceAccountingBlock.SharedRule("not_active"))

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertTrue(events.none { it is PaykitAllowanceEvent.LimitReached })
    }

    @Test
    fun `a failing begin call releases the reservation before anything is sent`() = test {
        whenever(sdk.beginPaymentExecution(any(), any())).doSuspendableAnswer { throw TestAllowanceError("begin") }

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertEquals(listOf(PaymentOutcomeReport(AUTOMATIC_ATTEMPT_ID, PaymentOutcome.FAILED)), recordedOutcomes)
        verify(payer, never()).consumePaymentList(any(), any(), any())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `blocked begin records a failed outcome`() = test {
        beginDecision = PaymentAttemptDecision.Blocked(AllowanceAccountingBlock.ManualOnly)

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertEquals(listOf(PaymentOutcomeReport(AUTOMATIC_ATTEMPT_ID, PaymentOutcome.FAILED)), recordedOutcomes)
        assertEquals(listOf(Stage.FAILED), sut.localState(identity).journal.map { it.stage })
        verify(payer, never()).consumePaymentList(any(), any(), any())
        verify(payer, never()).prepareProof(any(), any(), any(), anyOrNull())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a payment that fails inside autoPay sends its acceptance once`() = test {
        whenever(payer.prepareProof(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(PaykitPaymentRequestError.RequestUnavailable))
        val request = fixtures.paymentRequest()

        sut.autoPay(request, listOf(fixtures.allowance()), identity)

        verify(sdk, times(1)).processOutboundPrivateMessages(request.counterparty)
    }

    @Test
    fun `failed proof preparation releases the attempt before any payment`() = test {
        whenever(payer.prepareProof(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.failure(PaykitPaymentRequestError.RequestUnavailable))
        val request = fixtures.paymentRequest()

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(payer).cancelProofPreparation(request)
        verify(payer).releasePaymentList(eq(request.counterparty), any(), any())
        assertEquals(listOf(PaymentOutcomeReport(AUTOMATIC_ATTEMPT_ID, PaymentOutcome.FAILED)), recordedOutcomes)
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `unsaved journal stops the attempt before anything is consumed`() = test {
        sut.updateLocalState(identity) { it.copy(ledgerRevisionFloor = 1uL) }
        failSave = { true }

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertEquals(listOf(PaymentOutcomeReport(AUTOMATIC_ATTEMPT_ID, PaymentOutcome.FAILED)), recordedOutcomes)
        verify(sdk, never()).beginPaymentExecution(any(), any())
        verify(payer, never()).consumePaymentList(any(), any(), any())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `unsaved sending stage releases the payment list and never sends`() = test {
        failSave = { "SENDING" in it }
        val request = fixtures.paymentRequest()

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertEquals(listOf(PaymentOutcomeReport(AUTOMATIC_ATTEMPT_ID, PaymentOutcome.FAILED)), recordedOutcomes)
        verify(payer).discardLightningProof(PAYMENT_HASH, request.id)
        verify(payer).releasePaymentList(any(), any(), any())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `lightning send failure releases only a payment that never left`() = test {
        whenever(
            payer.payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
        ).thenReturn(Result.failure(TestAllowanceError("send")))
        whenever(payer.failLightningPayment(any(), any(), any())).thenReturn(true, false)

        val firstRequest = fixtures.paymentRequest(id = "request-1")
        val secondRequest = fixtures.paymentRequest(id = "request-2")
        val first = sut.autoPay(firstRequest, listOf(fixtures.allowance()), identity)
        val second = sut.autoPay(secondRequest, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, first)
        // An uncertain send stays with the node, whose payment event records the outcome.
        assertEquals(PaykitAllowanceAutoPayResult.STARTED, second)
        assertEquals(
            listOf(PaymentOutcome.FAILED, PaymentOutcome.UNKNOWN),
            recordedOutcomes.map { it.outcome },
        )
        assertEquals(Stage.UNKNOWN, sut.localState(identity).journal.single().stage)
        verify(payer).failLightningPayment(eq(PAYMENT_HASH), any(), eq(firstRequest.id))
        verify(payer).failLightningPayment(eq(PAYMENT_HASH), any(), eq(secondRequest.id))
    }

    @Test
    fun `a refused lightning payment is journaled unsent before its proof is cleared`() = test {
        sut.activate(identity)
        whenever(
            payer.payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
        ).thenReturn(Result.failure(TestAllowanceError("refused")))
        whenever(payer.submissionSentNothing(any())).thenReturn(true)
        var stageAtCleanup: Stage? = null
        whenever(payer.failLightningPayment(any(), any(), any())).doSuspendableAnswer {
            stageAtCleanup = sut.localState(identity).journal.single().stage
            true
        }

        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        // Recovery after a kill here finds an unsent attempt and fails it.
        assertEquals(Stage.SUBMITTED, stageAtCleanup)
    }

    @Test
    fun `a payment list given back by a failed send stays given back after the node's failure event`() = test {
        sut.activate(identity)
        whenever(
            payer.payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
        ).thenReturn(Result.failure(TestAllowanceError("send")))
        whenever(payer.failLightningPayment(any(), any(), any())).thenReturn(true)

        // The node's failure event lands during the failed send's release; a repeated release is owner-checked.
        var isSettling = false
        whenever(payer.releasePaymentList(any(), any(), any())).doSuspendableAnswer {
            if (!isSettling) {
                isSettling = true
                sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)
            }
            Result.success(Unit)
        }

        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        verify(payer, atLeastOnce()).releasePaymentList(any(), any(), eq(AUTOMATIC_ATTEMPT_ID))
        assertNull(sut.localState(identity).journal.single().paymentListVersion)
    }

    @Test
    fun `a payment list whose cleared version cannot be saved stays journaled for recovery`() = test {
        sut.activate(identity)
        seedJournal(
            journalEntry("attempt-1", fixtures.paymentRequest(), Stage.SENT, paymentHash = PAYMENT_HASH)
                .copy(paymentListVersion = 4uL, previousPaymentListVersion = 3uL),
        )
        failSave = { true }

        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)

        verify(payer, times(1)).releasePaymentList(any(), any(), any())
        assertEquals(4uL, sut.localState(identity).journal.single().paymentListVersion)
    }

    @Test
    fun `a payment list whose cleared claim could not be saved is given back by the next recovery`() = test {
        sut.activate(identity)
        seedJournal(
            journalEntry("attempt-1", fixtures.paymentRequest(), Stage.SENT, paymentHash = PAYMENT_HASH)
                .copy(paymentListVersion = 4uL, previousPaymentListVersion = 3uL),
        )
        var saves = 0
        // The stage save succeeds; only the claim clear that follows it fails.
        failSave = { ++saves == 2 }

        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)

        assertEquals(listOf(Stage.FAILED), sut.localState(identity).journal.map { it.stage })
        assertEquals(4uL, sut.localState(identity).journal.single().paymentListVersion)

        failSave = { false }
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("attempt-1", PaymentExecutionStatus.FAILED)),
        )
        sut.recover(identity)

        verify(payer, times(2)).releasePaymentList(any(), any(), any())
        assertNull(sut.localState(identity).journal.single().paymentListVersion)
    }

    @Test
    fun `recovery gives back a list a failed attempt never consumed only as that attempt`() = test {
        beginDecision = PaymentAttemptDecision.Blocked(AllowanceAccountingBlock.ManualOnly)
        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)
        verify(payer, never()).consumePaymentList(any(), any(), any())

        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(AUTOMATIC_ATTEMPT_ID, PaymentExecutionStatus.FAILED)),
        )
        sut.recover(identity)

        // The claim belongs to whoever consumed the list since, so this owner's release changes nothing.
        verify(payer, times(1)).releasePaymentList(any(), any(), eq(AUTOMATIC_ATTEMPT_ID))
    }

    @Test
    fun `a payment list whose release fails is given back by the next recovery`() = test {
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("consumed", PaymentExecutionStatus.SUBMITTED)),
        )
        seedJournal(journalEntry("consumed", request, Stage.SUBMITTED).copy(paymentListVersion = 4uL))
        whenever(payer.releasePaymentList(any(), any(), any()))
            .thenReturn(Result.failure(TestAllowanceError("release")))

        sut.recover(identity)

        assertEquals(4uL, sut.localState(identity).journal.single().paymentListVersion)

        whenever(payer.releasePaymentList(any(), any(), any())).thenReturn(Result.success(Unit))
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("consumed", PaymentExecutionStatus.FAILED)),
        )
        sut.recover(identity)

        verify(payer, times(2)).releasePaymentList(any(), any(), eq("consumed"))
        assertNull(sut.localState(identity).journal.single().paymentListVersion)
    }

    @Test
    fun `recovery failing an attempt while its settlement records it gives the payment list back once`() = test {
        sut.activate(identity)
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("attempt-1", PaymentExecutionStatus.SUBMITTED)),
        )
        seedJournal(
            journalEntry("attempt-1", fixtures.paymentRequest(), Stage.SENT, paymentHash = PAYMENT_HASH)
                .copy(paymentListVersion = 4uL),
        )
        paymentStates[PAYMENT_HASH] = PaymentState.FAILED
        var isRecovering = false
        whenever(sdk.recordPaymentOutcome(any())).doSuspendableAnswer {
            recordedOutcomes += it.getArgument<PaymentOutcomeReport>(0)
            if (!isRecovering) {
                isRecovering = true
                sut.recover(identity)
            }
            fixtures.attemptRecord("attempt-1", status = PaymentExecutionStatus.FAILED)
        }

        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)

        verify(payer, times(1)).releasePaymentList(any(), any(), any())
    }

    @Test
    fun `a settlement during recovery's node lookup gives the payment list back once`() = test {
        sut.activate(identity)
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("attempt-1", PaymentExecutionStatus.SUBMITTED)),
        )
        seedJournal(
            journalEntry("attempt-1", fixtures.paymentRequest(), Stage.SENT, paymentHash = PAYMENT_HASH)
                .copy(paymentListVersion = 4uL),
        )
        var isSettling = false
        whenever(payer.lightningPaymentState(PAYMENT_HASH)).doSuspendableAnswer {
            if (!isSettling) {
                isSettling = true
                sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)
            }
            PaymentState.FAILED
        }

        sut.recover(identity)

        verify(payer, times(1)).releasePaymentList(any(), any(), any())
    }

    @Test
    fun `a payment list the node's failure event gave back during the send is not given back again`() = test {
        sut.activate(identity)
        whenever(payer.payLightning(any(), any(), anyOrNull(), anyOrNull(), any())).doSuspendableAnswer {
            sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)
            Result.failure(TestAllowanceError("send"))
        }
        whenever(payer.failLightningPayment(any(), any(), any())).thenReturn(true)

        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        verify(payer, times(1)).releasePaymentList(any(), any(), any())
    }

    @Test
    fun `payee offering only an on-chain endpoint stays manual before any acceptance`() = test {
        whenever(payer.resolve(any(), any())).thenReturn(Result.success(onchainPayment()))

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verify(sdk, never()).reserveAutomaticPayment(any(), any(), any())
        verify(payer, never()).consumePaymentList(any(), any(), any())
    }

    @Test
    fun `request in another asset stays manual`() = test {
        val request = fixtures.paymentRequest().copy(amount = PaykitAmount(PaykitAsset.USDT, 1_000_000uL))

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        verify(sdk, never()).evaluateAllowanceCandidates(any(), any())
    }

    @Test
    fun `lightning settlement records success for the journaled attempt`() = test {
        collectEvents()
        val request = fixtures.paymentRequest()
        seedJournal(journalEntry("attempt-1", request, Stage.SENT, paymentHash = PAYMENT_HASH))
        sut.activate(identity)

        sut.lightningPaymentSettled("f".repeat(64), succeeded = true)
        assertEquals(emptyList(), recordedOutcomes)

        sut.lightningPaymentSettled(PAYMENT_HASH.uppercase(), succeeded = true)
        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = true)

        assertEquals(listOf(PaymentOutcomeReport("attempt-1", PaymentOutcome.SUCCEEDED)), recordedOutcomes)
        assertEquals(listOf(Stage.SUCCEEDED), sut.localState(identity).journal.map { it.stage })
        assertEquals(listOf("attempt-1"), sut.succeededAutomaticPayments(identity).map { it.attemptId })
        assertEquals(
            listOf(PaykitAllowanceEvent.PaidAutomatically(fixtures.counterpartyKey, 1_000uL, PAYMENT_HASH)),
            events.filterIsInstance<PaykitAllowanceEvent.PaidAutomatically>(),
        )
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `an automatic payment keeps its lasting total once the journal trims it`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()
        seedJournal(journalEntry("attempt-1", request, Stage.SENT, paymentHash = PAYMENT_HASH))
        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = true)
        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = true)

        var manualAttempts = 0
        whenever(sdk.reserveManualPayment(any(), any())).doSuspendableAnswer {
            PaymentAttemptDecision.Ready(
                fixtures.attemptRecord(
                    "manual-${manualAttempts++}",
                    mode = PaymentExecutionMode.MANUAL,
                    allowanceId = null,
                    status = PaymentExecutionStatus.PREPARED,
                ),
            )
        }
        repeat(200) { sut.beginManualPayment(fixtures.paymentRequest(id = "manual-$it"), fixtures.onchainIdentifier) }

        val state = sut.localState(identity)
        assertTrue(state.journal.none { it.attemptId == "attempt-1" }, "The journal keeps only its newest entries")
        val key = PaykitAllowance.key(request.counterparty, ALLOWANCE_ID)
        assertEquals(mapOf(key to 1_000uL), state.autoPaidSatsByAllowance)
        assertEquals(setOf(request.id), state.autoPaidRequestIds)
    }

    @Test
    fun `a failed automatic lightning payment gives the payee's payment list back`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()
        seedJournal(
            journalEntry("attempt-1", request, Stage.SENT, paymentHash = PAYMENT_HASH)
                .copy(paymentListVersion = 4uL, previousPaymentListVersion = 3uL),
        )

        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)

        assertEquals(listOf(PaymentOutcomeReport("attempt-1", PaymentOutcome.FAILED)), recordedOutcomes)
        verify(payer).releasePaymentList(
            eq(request.counterparty),
            eq(PrivatePaykitPaymentContext(emptyMap(), paymentListVersion = 4uL, previousPaymentListVersion = 3uL)),
            any(),
        )
        assertTrue(sut.isAutomaticPayment(PAYMENT_HASH.uppercase()))
        assertFalse(sut.isAutomaticPayment("f".repeat(64)))
    }

    @Test
    fun `a later manual retry of the same invoice is not an automatic payment`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()
        seedJournal(
            journalEntry("automatic", request, Stage.FAILED, paymentHash = PAYMENT_HASH),
            journalEntry("manual", request, Stage.SENT, paymentHash = PAYMENT_HASH).copy(isAutomatic = false),
        )

        assertFalse(sut.isAutomaticPayment(PAYMENT_HASH))
    }

    @Test
    fun `automatic attempts journal the payment list they consume`() = test {
        sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        val entry = sut.localState(identity).journal.single()
        assertEquals(lightningPayment().context.paymentListVersion, entry.paymentListVersion)
    }

    @Test
    fun `open lightning attempts settle from the node's payment status`() = test {
        val paidHash = "1".repeat(64)
        val pendingHash = "2".repeat(64)
        val request = fixtures.paymentRequest()
        seedJournal(
            journalEntry("paid", request, Stage.UNKNOWN, paymentHash = paidHash),
            journalEntry("pending", request, Stage.SENT, paymentHash = pendingHash),
        )
        paymentStates[paidHash] = PaymentState.SUCCEEDED
        paymentStates[pendingHash] = PaymentState.PENDING
        sut.activate(identity)

        sut.settleOpenLightningAttempts()

        assertEquals(listOf(PaymentOutcomeReport("paid", PaymentOutcome.SUCCEEDED)), recordedOutcomes)
    }

    @Test
    fun `recovery reports an automatic payment that settled while the app was closed`() = test {
        collectEvents()
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("sent-paid", PaymentExecutionStatus.SUBMITTED)),
        )
        seedJournal(journalEntry("sent-paid", request, Stage.SENT, paymentHash = PAYMENT_HASH))
        paymentStates[PAYMENT_HASH] = PaymentState.SUCCEEDED

        sut.recover(identity)

        assertEquals(
            listOf(PaykitAllowanceEvent.PaidAutomatically(fixtures.counterpartyKey, 1_000uL, PAYMENT_HASH)),
            events.filterIsInstance<PaykitAllowanceEvent.PaidAutomatically>(),
        )
    }

    @Test
    fun `recovery counts automatic payments the ledger keeps beyond the journal`() = test {
        val counted = fixtures.paymentRequest(id = "req-counted")
        sut.updateLocalState(identity) {
            it.copy(
                autoPaidSatsByAllowance = mapOf(PaykitAllowance.key(counted.counterparty, ALLOWANCE_ID) to 1_000uL),
                autoPaidRequestIds = setOf(counted.id),
            )
        }
        accountingState = fixtures.accountingState(
            occurrences = listOf(
                occurrence("counted", PaymentExecutionStatus.SUCCEEDED),
                occurrence("restored", PaymentExecutionStatus.SUCCEEDED),
                occurrence("failed", PaymentExecutionStatus.FAILED),
            ),
        )

        sut.recover(identity)

        val state = sut.localState(identity)
        val key = PaykitAllowance.key(counted.counterparty, ALLOWANCE_ID)
        assertEquals(mapOf(key to 2_000uL), state.autoPaidSatsByAllowance, "Only the uncounted success is added")
        assertEquals(
            setOf("req-counted", "req-restored"),
            state.autoPaidRequestIds.mapTo(mutableSetOf()) { it.paymentRequestId },
        )
    }

    @Test
    fun `a ledger success whose journal entry is still open counts once`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest(id = "req-pending")
        seedJournal(journalEntry("pending", request, Stage.SENT, paymentHash = PAYMENT_HASH))
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("pending", PaymentExecutionStatus.SUCCEEDED)),
        )

        sut.recover(identity)

        val state = sut.localState(identity)
        assertEquals(Stage.SUCCEEDED, state.journal.single().stage)
        assertEquals(
            mapOf(PaykitAllowance.key(request.counterparty, ALLOWANCE_ID) to 1_000uL),
            state.autoPaidSatsByAllowance,
        )
    }

    @Test
    fun `recovery settles a restored submitted attempt from the node`() = test {
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("restored", PaymentExecutionStatus.SUBMITTED)),
        )
        val captured = PaykitAllowanceLocalState(
            journal = listOf(journalEntry("restored", request, Stage.SUBMITTED, paymentHash = PAYMENT_HASH)),
        )
        seedJournal(*PaykitAllowanceStateBackup(captured).restored().journal.toTypedArray())
        paymentStates[PAYMENT_HASH] = PaymentState.SUCCEEDED

        sut.recover(identity)

        assertEquals(listOf(PaymentOutcome.SUCCEEDED), recordedOutcomes.map { it.outcome })
        assertEquals(Stage.SUCCEEDED, sut.localState(identity).journal.single().stage)
    }

    @Test
    fun `a failed automatic payment found by recovery sends its acceptance`() = test {
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("restored", PaymentExecutionStatus.SUBMITTED)),
        )
        seedJournal(journalEntry("restored", request, Stage.SENT, paymentHash = PAYMENT_HASH))
        paymentStates[PAYMENT_HASH] = PaymentState.FAILED

        sut.recover(identity)

        assertEquals(listOf(PaymentOutcome.FAILED), recordedOutcomes.map { it.outcome })
        verify(sdk).processOutboundPrivateMessages(request.counterparty)
    }

    @Test
    fun `a failed automatic payment settled by reconciliation sends its acceptance`() = test {
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("restored", PaymentExecutionStatus.FAILED)),
        )
        seedJournal(journalEntry("restored", request, Stage.SENT, paymentHash = PAYMENT_HASH))

        sut.recover(identity)

        assertEquals(Stage.FAILED, sut.localState(identity).journal.single().stage)
        verify(sdk).processOutboundPrivateMessages(request.counterparty)
    }

    @Test
    fun `a restored submitted attempt waits until the node can list payments`() = test {
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("restored", PaymentExecutionStatus.SUBMITTED)),
        )
        val captured = PaykitAllowanceLocalState(
            journal = listOf(journalEntry("restored", request, Stage.SUBMITTED, paymentHash = PAYMENT_HASH)),
        )
        seedJournal(*PaykitAllowanceStateBackup(captured).restored().journal.toTypedArray())
        paymentStates[PAYMENT_HASH] = PaymentState.SUCCEEDED
        listsPayments = false

        sut.recover(identity)

        assertTrue(recordedOutcomes.isEmpty(), "Nothing is settled before the node runs")
        assertEquals(Stage.SUBMITTED, sut.localState(identity).journal.single().stage)

        listsPayments = true
        sut.recover(identity)

        assertEquals(listOf(PaymentOutcome.SUCCEEDED), recordedOutcomes.map { it.outcome })
    }

    @Test
    fun `an attempt with an unknown payment fails only when no earlier version can have paid it`() = test {
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("restored", PaymentExecutionStatus.SUBMITTED)),
        )
        val entry = journalEntry("restored", request, Stage.SUBMITTED, paymentHash = PAYMENT_HASH)
        seedJournal(entry)
        whenever(payer.isUnknownSendUnsent(fixtures.now)).thenReturn(false)

        sut.recover(identity)

        assertFalse(recordedOutcomes.any { it.outcome == PaymentOutcome.FAILED })
        verify(payer, never()).discardLightningProof(any(), any())

        seedJournal(entry)
        whenever(payer.isUnknownSendUnsent(fixtures.now)).thenReturn(true)
        sut.recover(identity)

        assertEquals(PaymentOutcomeReport("restored", PaymentOutcome.FAILED), recordedOutcomes.last())
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `recovery gives the payment list back when it fails an automatic attempt`() = test {
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("consumed", PaymentExecutionStatus.SUBMITTED)),
        )
        seedJournal(journalEntry("consumed", request, Stage.SUBMITTED).copy(paymentListVersion = 4uL))

        sut.recover(identity)

        assertEquals(listOf(PaymentOutcomeReport("consumed", PaymentOutcome.FAILED)), recordedOutcomes)
        verify(payer).releasePaymentList(
            eq(request.counterparty),
            eq(PrivatePaykitPaymentContext(emptyMap(), paymentListVersion = 4uL)),
            any(),
        )
    }

    @Test
    fun `recovery syncs an attempt the ledger already settled and announces it once`() = test {
        collectEvents()
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("settled", PaymentExecutionStatus.SUCCEEDED)),
        )
        seedJournal(journalEntry("settled", request, Stage.SENT, paymentHash = PAYMENT_HASH))
        sut.activate(identity)

        sut.recover(identity)

        // Recovery alone settles it, before any node event arrives.
        val paid = PaykitAllowanceEvent.PaidAutomatically(fixtures.counterpartyKey, 1_000uL, PAYMENT_HASH)
        assertEquals(listOf(Stage.SUCCEEDED), sut.localState(identity).journal.map { it.stage })
        assertEquals(listOf(paid), events.filterIsInstance<PaykitAllowanceEvent.PaidAutomatically>())

        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = true)

        assertEquals(listOf(paid), events.filterIsInstance<PaykitAllowanceEvent.PaidAutomatically>())
    }

    @Test
    fun `recovery syncs an attempt the ledger already failed and gives its payment list back`() = test {
        val request = fixtures.paymentRequest()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence("failed", PaymentExecutionStatus.FAILED)),
        )
        seedJournal(
            journalEntry("failed", request, Stage.SENT, paymentHash = PAYMENT_HASH).copy(paymentListVersion = 5uL),
        )

        sut.recover(identity)

        assertEquals(listOf(Stage.FAILED), sut.localState(identity).journal.map { it.stage })
        verify(payer).releasePaymentList(
            eq(request.counterparty),
            eq(PrivatePaykitPaymentContext(emptyMap(), paymentListVersion = 5uL)),
            any(),
        )
    }

    @Test
    fun `local capacity check hands back a request while the ledger is behind`() = test {
        collectEvents()
        sut.updateLocalState(identity) { it.copy(ledgerRevisionFloor = 5uL) }
        accountingState = fixtures.accountingState(revision = 4uL)

        val isManual = sut.classifyAboveLimit(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertTrue(isManual)
        assertTrue(events.isEmpty(), "A ledger behind the wallet raises no Limit Reached")
    }

    @Test
    fun `local capacity check hands back a request while paused after a restore`() = test {
        collectEvents()
        PaykitAllowanceStore(keychain).pauseAfterRestore()

        val isManual = sut.classifyAboveLimit(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertTrue(isManual)
        assertTrue(events.isEmpty(), "A restore pause raises no Limit Reached")
        verify(sdk, never()).allowanceAccountingState()
    }

    @Test
    fun `local capacity check hands back a request under limits this wallet does not check`() = test {
        collectEvents()
        val unchecked = listOf(fixtures.allowance(hasUncheckedLimits = true))

        val isManual = sut.classifyAboveLimit(fixtures.paymentRequest(), unchecked, identity)

        assertTrue(isManual)
        assertTrue(events.isEmpty(), "Limits this wallet does not check raise no Limit Reached")
        val mixed = unchecked + fixtures.allowance(allowanceId = PaykitAllowanceFixtures.SECOND_ALLOWANCE_ID)
        assertFalse(sut.classifyAboveLimit(fixtures.paymentRequest(), mixed, identity))
    }

    @Test
    fun `local capacity check hands back a request only an allowance with unchecked limits fits`() = test {
        collectEvents()
        val request = fixtures.paymentRequest(amountSats = 20_000uL)

        val isManual = sut.classifyAboveLimit(request, mixedAllowances(), identity)

        assertTrue(isManual)
        assertTrue(events.isEmpty(), "A request an allowance still fits raises no Limit Reached")
    }

    @Test
    fun `a request only an allowance with unchecked limits fits stays manual without Limit Reached`() = test {
        collectEvents()
        val request = fixtures.paymentRequest(amountSats = 20_000uL)
        val aboveCheckedCap = candidate(AllowanceAccountingBlock.SharedRule("amount_outside_range"))
        val candidateSets = listOf(
            listOf(aboveCheckedCap, candidate(allowanceId = SECOND_ALLOWANCE_ID)),
            listOf(
                aboveCheckedCap,
                candidate(
                    AllowanceAccountingBlock.SharedRule("no_eligible_endpoint"),
                    allowanceId = SECOND_ALLOWANCE_ID,
                ),
            ),
        )

        for (sdkCandidates in candidateSets) {
            candidates = sdkCandidates

            val result = sut.autoPay(request, mixedAllowances(), identity)

            assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        }
        assertTrue(events.isEmpty(), "A request an allowance still fits raises no Limit Reached")
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
    }

    @Test
    fun `a request a checked allowance fits pays through it even when an unchecked one also matches`() = test {
        candidates = listOf(candidate(allowanceId = SECOND_ALLOWANCE_ID), candidate())

        val result = sut.autoPay(fixtures.paymentRequest(amountSats = 1_000uL), mixedAllowances(), identity)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, result)
        assertEquals(listOf(ALLOWANCE_ID), selections.map { it.allowanceId })
    }

    @Test
    fun `a request no matching allowance fits raises Limit Reached`() = test {
        collectEvents()
        val request = fixtures.paymentRequest(amountSats = 20_000uL)
        val spend = PaykitAllowanceLocalState.AutomaticSpend(
            attemptId = "local-unchecked",
            counterparty = fixtures.counterpartyKey,
            allowanceId = SECOND_ALLOWANCE_ID,
            amountSats = 40_000uL,
            admittedAtMillis = fixtures.now.toEpochMilliseconds(),
        )
        sut.updateLocalState(identity) { it.copy(automaticSpends = listOf(spend)) }
        candidates = listOf(
            candidate(AllowanceAccountingBlock.SharedRule("amount_outside_range")),
            candidate(allowanceId = SECOND_ALLOWANCE_ID),
        )
        val limitReached: PaykitAllowanceEvent = PaykitAllowanceEvent.LimitReached(fixtures.counterpartyKey, 20_000uL)

        val result = sut.autoPay(request, mixedAllowances(), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertEquals(listOf(limitReached), events)
        verifyNoInteractions(payer)

        val isManual = sut.classifyAboveLimit(request, mixedAllowances(), identity)

        assertTrue(isManual)
        assertEquals(listOf(limitReached), events, "Limit Reached is raised once per request")
    }

    @Test
    fun `local capacity check hands back a request whose covering allowances have all ended`() = test {
        collectEvents()
        sut.updateLocalState(identity) {
            it.copy(endedAllowanceIds = setOf(PaykitAllowance.key(fixtures.counterpartyKey, ALLOWANCE_ID)))
        }

        val isManual = sut.classifyAboveLimit(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertTrue(isManual)
        assertTrue(events.isEmpty(), "Ended allowances raise no Limit Reached")
    }

    @Test
    fun `a request whose covering allowances have all ended stays manual without Limit Reached`() = test {
        collectEvents()
        sut.updateLocalState(identity) {
            it.copy(endedAllowanceIds = setOf(PaykitAllowance.key(fixtures.counterpartyKey, ALLOWANCE_ID)))
        }
        val request = fixtures.paymentRequest(amountSats = 20_000uL)

        val result = sut.autoPay(request, listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertTrue(events.isEmpty(), "Ended allowances raise no Limit Reached")
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
    }

    @Test
    fun `a checked allowance the SDK blocks stays manual without Limit Reached when it fits locally`() = test {
        collectEvents()
        candidates = listOf(candidate(AllowanceAccountingBlock.SharedRule("no_eligible_endpoint")))

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.MANUAL, result)
        assertTrue(events.isEmpty(), "A request the allowance still fits raises no Limit Reached")
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
        verifyNoInteractions(payer)
    }

    @Test
    fun `local capacity check flags only requests that fit no allowance`() = test {
        collectEvents()
        accountingState = stateNearTheMonthlyCap()

        assertTrue(sut.classifyAboveLimit(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity))
        assertFalse(
            sut.classifyAboveLimit(fixtures.paymentRequest(amountSats = 1uL), listOf(fixtures.allowance()), identity)
        )
        assertFalse(sut.classifyAboveLimit(fixtures.paymentRequest(), emptyList(), identity))
        assertEquals(1, events.count { it is PaykitAllowanceEvent.LimitReached })
    }

    @Test
    fun `recovery resolves open attempts without paying again`() = test {
        val request = fixtures.paymentRequest()
        val paidHash = "1".repeat(64)
        val pendingHash = "2".repeat(64)
        accountingState = fixtures.accountingState(
            revision = 4uL,
            occurrences = listOf(
                occurrence("prepared", PaymentExecutionStatus.PREPARED),
                occurrence("old-epoch", PaymentExecutionStatus.PREPARED, epoch = "epoch-0"),
                occurrence("never-sent", PaymentExecutionStatus.SUBMITTED),
                occurrence("sent-paid", PaymentExecutionStatus.SUBMITTED),
                occurrence("sent-pending", PaymentExecutionStatus.SUBMITTED),
                occurrence("done", PaymentExecutionStatus.SUCCEEDED),
            ),
        )
        seedJournal(
            journalEntry("prepared", request, Stage.PREPARED),
            journalEntry("never-sent", request, Stage.SUBMITTED),
            journalEntry("sent-paid", request, Stage.SENT, paymentHash = paidHash),
            journalEntry("sent-pending", request, Stage.SENT, paymentHash = pendingHash),
        )
        paymentStates[paidHash] = PaymentState.SUCCEEDED
        paymentStates[pendingHash] = PaymentState.PENDING

        sut.recover(identity)

        val expected = mapOf(
            "prepared" to PaymentOutcome.FAILED,
            "never-sent" to PaymentOutcome.FAILED,
            "sent-paid" to PaymentOutcome.SUCCEEDED,
            "sent-pending" to PaymentOutcome.UNKNOWN,
        )
        assertEquals(expected, recordedOutcomes.associate { it.attemptId to it.outcome })
        assertEquals(4, recordedOutcomes.size)
        assertEquals(
            mapOf(
                "prepared" to Stage.FAILED,
                "never-sent" to Stage.FAILED,
                "sent-paid" to Stage.SUCCEEDED,
                "sent-pending" to Stage.UNKNOWN,
            ),
            sut.localState(identity).journal.associate { it.attemptId to it.stage },
        )
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
        verify(payer, never()).resolve(any(), any())
        assertEquals(emptyList(), reconciliations)
    }

    @Test
    fun `recovery settles an on-chain attempt only on the wallet's positive evidence`() = test {
        val request = fixtures.paymentRequest()
        val refusedTxid = "a".repeat(64)
        val acceptedTxid = "b".repeat(64)
        accountingState = fixtures.accountingState(
            occurrences = listOf(
                occurrence("onchain-refused", PaymentExecutionStatus.UNKNOWN),
                occurrence("onchain-accepted", PaymentExecutionStatus.UNKNOWN),
            ),
        )
        seedJournal(
            journalEntry("onchain-refused", request, Stage.UNKNOWN).copy(transactionId = refusedTxid),
            journalEntry("onchain-accepted", request, Stage.UNKNOWN).copy(transactionId = acceptedTxid),
        )
        whenever(payer.onchainPaymentOutcome(request.id, refusedTxid)).thenReturn(null)
        whenever(payer.onchainPaymentOutcome(request.id, acceptedTxid)).thenReturn(PaymentOutcome.SUCCEEDED)

        sut.recover(identity)

        assertEquals(
            listOf(PaymentOutcomeReport("onchain-accepted", PaymentOutcome.SUCCEEDED)),
            recordedOutcomes,
        )
        assertEquals(
            mapOf("onchain-refused" to Stage.UNKNOWN, "onchain-accepted" to Stage.SUCCEEDED),
            sut.localState(identity).journal.associate { it.attemptId to it.stage },
        )
    }

    @Test
    fun `recovery leaves a wallet without a ledger untouched`() = test {
        accountingState = null

        sut.recover(identity)

        verify(sdk).allowanceAccountingState()
        verify(sdk, never()).reconcileAllowanceAccounting(any())
        verify(sdk, never()).recordPaymentOutcome(any())
    }

    @Test
    fun `recovery leaves a manual payment in progress alone`() = test {
        sut.activate(identity)
        val attemptId = sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier).getOrThrow()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(MANUAL_ATTEMPT_ID, PaymentExecutionStatus.SUBMITTED)),
        )

        sut.recover(identity)
        assertEquals(emptyList(), recordedOutcomes)

        sut.finishManualPayment(checkNotNull(attemptId), PaymentOutcome.SUCCEEDED)
        assertEquals(listOf(PaymentOutcomeReport(MANUAL_ATTEMPT_ID, PaymentOutcome.SUCCEEDED)), recordedOutcomes)
    }

    @Test
    fun `a reconciliation knows no outcome of a payment in progress`() = test {
        sut.activate(identity)
        sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier, PAYMENT_HASH).getOrThrow()
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(MANUAL_ATTEMPT_ID, PaymentExecutionStatus.SUBMITTED)),
            requiresReconciliation = true,
        )
        reconciliations.clear()

        sut.recover(identity)

        assertEquals(emptyList(), reconciliations.single().outcomes)
        assertEquals(Stage.SUBMITTED, sut.localState(identity).journal.single().stage)
    }

    @Test
    fun `a manual payment settled as failed before it is saved as sending is stopped`() = test {
        sut.activate(identity)
        whenever(sdk.beginPaymentExecution(any(), any())).doSuspendableAnswer {
            sut.updateLocalState(identity) { state ->
                state.copy(journal = state.journal.map { it.copy(stage = Stage.FAILED) })
            }
            PaymentAttemptDecision.Ready(
                fixtures.attemptRecord(
                    MANUAL_ATTEMPT_ID,
                    mode = PaymentExecutionMode.MANUAL,
                    allowanceId = null,
                    status = PaymentExecutionStatus.SUBMITTED,
                ),
            )
        }

        val result = sut.beginManualPayment(fixtures.paymentRequest(), fixtures.onchainIdentifier)

        assertIs<PaykitAllowanceError.AttemptEnded>(result.exceptionOrNull())
        assertEquals(Stage.FAILED, sut.localState(identity).journal.single().stage)
    }

    @Test
    fun `a manual payment cancelled while it begins is released`() = test {
        sut.activate(identity)
        val reached = CompletableDeferred<Unit>()
        whenever(sdk.beginPaymentExecution(any(), any())).doSuspendableAnswer {
            reached.complete(Unit)
            awaitCancellation()
        }
        val payment = launch { sut.beginManualPayment(fixtures.paymentRequest(), fixtures.onchainIdentifier) }
        reached.await()

        payment.cancelAndJoin()

        assertEquals(listOf(PaymentOutcomeReport(MANUAL_ATTEMPT_ID, PaymentOutcome.FAILED)), recordedOutcomes)
        assertEquals(Stage.FAILED, sut.localState(identity).journal.single().stage)
        // Not live any more: a ledger that did not hear of it is told again
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(MANUAL_ATTEMPT_ID, PaymentExecutionStatus.SUBMITTED)),
        )
        recordedOutcomes.clear()
        sut.recover(identity)
        assertEquals(listOf(PaymentOutcomeReport(MANUAL_ATTEMPT_ID, PaymentOutcome.FAILED)), recordedOutcomes)
    }

    @Test
    fun `recovery settles a handed over manual lightning payment whose event never came`() = test {
        sut.activate(identity)
        val attemptId = checkNotNull(
            sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier).getOrThrow(),
        )
        sut.manualLightningPaymentSent(attemptId, PAYMENT_HASH)
        sut.releaseManualLightningPayment(attemptId)
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(attemptId, PaymentExecutionStatus.SUBMITTED)),
        )

        // Spark does not list it yet
        sut.recover(identity)
        assertEquals(emptyList(), recordedOutcomes.filter { it.outcome == PaymentOutcome.FAILED })

        paymentStates[PAYMENT_HASH] = PaymentState.SUCCEEDED
        sut.recover(identity)
        assertEquals(PaymentOutcomeReport(attemptId, PaymentOutcome.SUCCEEDED), recordedOutcomes.last())
    }

    @Test
    fun `a handed over manual lightning payment whose send was not saved stays open`() = test {
        sut.activate(identity)
        val attemptId = checkNotNull(
            sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier, PAYMENT_HASH).getOrThrow(),
        )
        failSave = { true }
        sut.manualLightningPaymentSent(attemptId, PAYMENT_HASH)
        failSave = { false }
        sut.releaseManualLightningPayment(attemptId)
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(attemptId, PaymentExecutionStatus.SUBMITTED)),
        )

        sut.recover(identity)

        assertEquals(emptyList(), recordedOutcomes)
    }

    @Test
    fun `a manual lightning payment handed over without an active identity stays open`() = test {
        sut.activate(identity)
        val attemptId = checkNotNull(
            sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier, PAYMENT_HASH).getOrThrow(),
        )
        sut.activate(null)
        assertFalse(sut.manualLightningPaymentSent(attemptId, PAYMENT_HASH))
        sut.releaseManualLightningPayment(attemptId)
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(attemptId, PaymentExecutionStatus.SUBMITTED)),
        )

        sut.recover(identity)

        assertEquals(emptyList(), recordedOutcomes)
    }

    @Test
    fun `a manual lightning payment settled as failed is not sent`() = test {
        sut.activate(identity)
        val attemptId = checkNotNull(
            sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier, PAYMENT_HASH).getOrThrow(),
        )
        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = false)

        assertTrue(sut.manualLightningPaymentSent(attemptId, PAYMENT_HASH))
        assertEquals(Stage.FAILED, sut.localState(identity).journal.single().stage)
    }

    // endregion

    // region Manual payments

    @Test
    fun `recovery never fails a manual on-chain payment that may have left before the kill`() = test {
        sut.activate(identity)
        val attemptId =
            checkNotNull(sut.beginManualPayment(fixtures.paymentRequest(), fixtures.onchainIdentifier).getOrThrow())
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(attemptId, PaymentExecutionStatus.SUBMITTED)),
        )
        val restarted = PaykitAllowanceExecutor(
            ioDispatcher = testDispatcher,
            paykitSdkService = sdk,
            store = PaykitAllowanceStore(keychain),
            payer = payer,
            openPayments = openPayments,
            clock = clock,
            accountingAmount = { _, _ -> fixtures.accountingAmount("0.00001") },
        )

        restarted.recover(identity)

        assertEquals(
            emptyList(),
            recordedOutcomes.filter { it.attemptId == attemptId && it.outcome == PaymentOutcome.FAILED },
        )
    }

    @Test
    fun `recovery fails a refused manual lightning payment whose outcome was not recorded`() = test {
        sut.activate(identity)
        val attemptId = checkNotNull(
            sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier, PAYMENT_HASH).getOrThrow(),
        )
        sut.manualLightningPaymentSent(attemptId, PAYMENT_HASH)

        // Killed after the refusal cleared the proof, before the failure reached the ledger.
        sut.manualLightningPaymentRefused(attemptId)
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(attemptId, PaymentExecutionStatus.SUBMITTED)),
        )
        recordedOutcomes.clear()
        val restarted = PaykitAllowanceExecutor(
            ioDispatcher = testDispatcher,
            paykitSdkService = sdk,
            store = PaykitAllowanceStore(keychain),
            payer = payer,
            openPayments = openPayments,
            clock = clock,
            accountingAmount = { _, _ -> fixtures.accountingAmount("0.00001") },
        )
        restarted.recover(identity)

        assertEquals(listOf(PaymentOutcomeReport(attemptId, PaymentOutcome.FAILED)), recordedOutcomes)
        val order = inOrder(sdk, payer)
        order.verify(payer).discardLightningProof(eq(PAYMENT_HASH), any())
        order.verify(sdk).recordPaymentOutcome(PaymentOutcomeReport(attemptId, PaymentOutcome.FAILED))
    }

    @Test
    fun `recovery discards the started proof of a refused automatic payment`() = test {
        val request = fixtures.paymentRequest()
        // Killed after the refusal was journaled as unsent, before its started proof was discarded.
        seedJournal(journalEntry(AUTOMATIC_ATTEMPT_ID, request, Stage.SUBMITTED, PAYMENT_HASH))
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(AUTOMATIC_ATTEMPT_ID, PaymentExecutionStatus.SUBMITTED)),
        )

        sut.recover(identity)

        assertEquals(listOf(PaymentOutcomeReport(AUTOMATIC_ATTEMPT_ID, PaymentOutcome.FAILED)), recordedOutcomes)
        val order = inOrder(sdk, payer)
        order.verify(payer).discardLightningProof(PAYMENT_HASH, request.id)
        order.verify(sdk).recordPaymentOutcome(PaymentOutcomeReport(AUTOMATIC_ATTEMPT_ID, PaymentOutcome.FAILED))
    }

    @Test
    fun `recovery leaves a refused payment open when its proof cannot be discarded`() = test {
        val request = fixtures.paymentRequest()
        seedJournal(journalEntry(AUTOMATIC_ATTEMPT_ID, request, Stage.SUBMITTED, PAYMENT_HASH))
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(AUTOMATIC_ATTEMPT_ID, PaymentExecutionStatus.SUBMITTED)),
        )
        whenever(payer.discardLightningProof(any(), any())).thenReturn(Result.failure(TestAllowanceError("store")))

        sut.recover(identity)

        // The next recovery discards the proof and fails the attempt.
        assertEquals(emptyList(), recordedOutcomes)
        assertEquals(listOf(Stage.SUBMITTED), sut.localState(identity).journal.map { it.stage })
    }

    @Test
    fun `recovery settles a manual lightning payment restored from a backup taken before the send`() = test {
        sut.activate(identity)
        val attemptId = checkNotNull(
            sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier, PAYMENT_HASH.uppercase())
                .getOrThrow(),
        )
        val captured = sut.localState(identity)
        assertEquals(Stage.SUBMITTED, captured.journal.single().stage)
        seedJournal(*PaykitAllowanceStateBackup(captured).restored().journal.toTypedArray())
        accountingState = fixtures.accountingState(
            occurrences = listOf(occurrence(attemptId, PaymentExecutionStatus.SUBMITTED)),
        )
        paymentStates[PAYMENT_HASH] = PaymentState.SUCCEEDED
        val restarted = PaykitAllowanceExecutor(
            ioDispatcher = testDispatcher,
            paykitSdkService = sdk,
            store = PaykitAllowanceStore(keychain),
            payer = payer,
            openPayments = openPayments,
            clock = clock,
            accountingAmount = { _, _ -> fixtures.accountingAmount("0.00001") },
        )

        restarted.recover(identity)

        assertEquals(listOf(PaymentOutcomeReport(attemptId, PaymentOutcome.SUCCEEDED)), recordedOutcomes)
    }

    @Test
    fun `a released manual on-chain payment is recorded failed`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()
        val attemptId = checkNotNull(sut.beginManualPayment(request, fixtures.onchainIdentifier).getOrThrow())
        sut.finishManualPayment(attemptId, PaymentOutcome.UNKNOWN, transactionId = "c".repeat(64))
        recordedOutcomes.clear()

        sut.onchainSendReleased(fixtures.otherCounterpartyKey, request.id)
        assertEquals(emptyList(), recordedOutcomes, "Another identity's release changes nothing")

        sut.onchainSendReleased(identity, request.id)

        assertEquals(listOf(PaymentOutcomeReport(attemptId, PaymentOutcome.FAILED)), recordedOutcomes)
        assertEquals(Stage.FAILED, sut.localState(identity).journal.single().stage)
    }

    @Test
    fun `a manual on-chain payment found sent later is recorded succeeded with its txid`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()
        val attemptId = checkNotNull(sut.beginManualPayment(request, fixtures.onchainIdentifier).getOrThrow())
        sut.finishManualPayment(attemptId, PaymentOutcome.UNKNOWN)
        recordedOutcomes.clear()

        sut.onchainSendSettled(identity, request.id, "c".repeat(64))

        assertEquals(listOf(PaymentOutcomeReport(attemptId, PaymentOutcome.SUCCEEDED)), recordedOutcomes)
        val entry = sut.localState(identity).journal.single()
        assertEquals(Stage.SUCCEEDED, entry.stage)
        assertEquals("c".repeat(64), entry.transactionId)
    }

    @Test
    fun `manual payment fails when the request is already recorded`() = test {
        sut.activate(identity)
        manualReservation = PaymentAttemptDecision.Blocked(AllowanceAccountingBlock.PaymentAlreadyRecorded)

        val result = sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier)

        assertIs<PaykitAllowanceError.PaymentAlreadyRecorded>(result.exceptionOrNull())
        verify(sdk, never()).beginPaymentExecution(any(), any())
    }

    @Test
    fun `a manual payment of a request this wallet already paid fails while the ledger has no record of it`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()
        seedJournal(journalEntry(AUTOMATIC_ATTEMPT_ID, request, Stage.SUCCEEDED, PAYMENT_HASH))

        val result = sut.beginManualPayment(request, fixtures.lightningIdentifier)

        assertIs<PaykitAllowanceError.PaymentAlreadyRecorded>(result.exceptionOrNull())
        verify(sdk, never()).reserveManualPayment(any(), any())
    }

    @Test
    fun `a manual payment is not reported to a ledger behind this wallet`() = test {
        sut.activate(identity)
        sut.updateLocalState(identity) { it.copy(ledgerRevisionFloor = 5uL) }
        accountingState = fixtures.accountingState(revision = 4uL)

        val attemptId = sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier).getOrThrow()

        assertNull(attemptId)
        assertTrue(reconciliations.isEmpty())
        verify(sdk, never()).reserveManualPayment(any(), any())
    }

    @Test
    fun `manual payment is journaled and submitted when ready`() = test {
        sut.activate(identity)
        val request = fixtures.paymentRequest()

        val attemptId = sut.beginManualPayment(request, fixtures.lightningIdentifier).getOrThrow()

        assertEquals(MANUAL_ATTEMPT_ID, attemptId)
        val entry = sut.localState(identity).journal.single()
        assertEquals(Stage.SUBMITTED, entry.stage)
        assertFalse(entry.isAutomatic)
        assertNull(entry.allowanceId)

        sut.manualLightningPaymentSent(MANUAL_ATTEMPT_ID, PAYMENT_HASH.uppercase())
        assertEquals(PAYMENT_HASH, sut.localState(identity).journal.single().paymentHash)
        assertEquals(Stage.SENT, sut.localState(identity).journal.single().stage)

        val sent = sut.beginManualPayment(request, fixtures.lightningIdentifier)
        assertIs<PaykitAllowanceError.PaymentAlreadyRecorded>(sent.exceptionOrNull())

        manualReservation = PaymentAttemptDecision.Blocked(AllowanceAccountingBlock.ManualOnly)
        val other = fixtures.paymentRequest(id = "550e8400-e29b-41d4-a716-446655440002")
        assertNull(sut.beginManualPayment(other, fixtures.lightningIdentifier).getOrThrow())
    }

    @Test
    fun `manual lightning attempt settled by the node is recorded once and never counts as automatic`() = test {
        collectEvents()
        sut.activate(identity)
        val attemptId = checkNotNull(
            sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier).getOrThrow(),
        )
        sut.manualLightningPaymentSent(attemptId, PAYMENT_HASH)

        sut.lightningPaymentSettled(PAYMENT_HASH, succeeded = true)
        sut.finishManualPayment(attemptId, PaymentOutcome.SUCCEEDED)

        assertEquals(listOf(PaymentOutcomeReport(MANUAL_ATTEMPT_ID, PaymentOutcome.SUCCEEDED)), recordedOutcomes)
        assertEquals(emptyList(), events.filterIsInstance<PaykitAllowanceEvent.PaidAutomatically>())
        assertEquals(emptyList(), sut.succeededAutomaticPayments(identity))
    }

    @Test
    fun `manual payment is not reported without an identity or for an outgoing request`() = test {
        assertNull(sut.beginManualPayment(fixtures.paymentRequest(), fixtures.lightningIdentifier).getOrThrow())

        sut.activate(identity)
        val outgoing = fixtures.paymentRequest().copy(direction = PaykitPaymentRequestDirection.Outgoing)
        assertNull(sut.beginManualPayment(outgoing, fixtures.lightningIdentifier).getOrThrow())
        verifyNoInteractions(sdk)
    }

    // endregion

    // region Trusted time and reconciliation

    @Test
    fun `trusted time never moves backwards`() = test {
        val start = fixtures.now

        val first = sut.trustedTime(identity)
        now = start - 1.hours
        val afterClockMovedBack = sut.trustedTime(identity)
        now = start + 1.minutes
        val afterClockMovedForward = sut.trustedTime(identity)

        assertEquals(PaykitAllowanceTime.format(start), first)
        assertEquals(PaykitAllowanceTime.format(start), afterClockMovedBack)
        assertEquals(PaykitAllowanceTime.format(start + 1.minutes), afterClockMovedForward)
        assertEquals((start + 1.minutes).toEpochMilliseconds(), sut.localState(identity).lastTrustedTimeMillis)
    }

    @Test
    fun `missing ledger is reconciled with an empty history`() = test {
        accountingState = null

        val reconciled = sut.ensureReconciled(identity)
        sut.ensureReconciled(identity)

        val reconciliation = reconciliations.single()
        assertNull(reconciliation.expectedRevision)
        assertTrue(reconciliation.history.associations.isEmpty())
        assertTrue(reconciliation.history.occurrences.isEmpty())
        assertTrue(reconciliation.history.watermarks.isEmpty())
        assertEquals(emptyList(), reconciliation.outcomes)
        assertEquals(PaykitAllowanceTime.format(fixtures.now), reconciliation.trustedTime)
        assertFalse(reconciled.requiresReconciliation)
    }

    @Test
    fun `ledger that requires reconciliation is reconciled at its revision`() = test {
        val request = fixtures.paymentRequest()
        val paidHash = "3".repeat(64)
        accountingState = fixtures.accountingState(
            revision = 7uL,
            requiresReconciliation = true,
            occurrences = listOf(
                occurrence("prepared", PaymentExecutionStatus.PREPARED),
                occurrence("sent-paid", PaymentExecutionStatus.SUBMITTED),
            ),
        )
        seedJournal(journalEntry("sent-paid", request, Stage.SENT, paymentHash = paidHash))
        paymentStates[paidHash] = PaymentState.SUCCEEDED

        sut.ensureReconciled(identity)

        val reconciliation = reconciliations.single()
        assertEquals(7uL, reconciliation.expectedRevision)
        assertEquals(
            listOf("prepared", "sent-paid"),
            reconciliation.history.occurrences.flatMap { it.attempts }.map { it.attemptId },
        )
        assertEquals(
            listOf(
                PaymentOutcomeReport("prepared", PaymentOutcome.FAILED),
                PaymentOutcomeReport("sent-paid", PaymentOutcome.SUCCEEDED),
            ),
            reconciliation.outcomes,
        )
        verify(payer, never()).payLightning(any(), any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a manual on-chain attempt the journal knows as sent stays open when the ledger says prepared`() = test {
        val request = fixtures.paymentRequest()
        val ids = listOf("sending", "accepted", "not-seen", "never-left")
        accountingState = fixtures.accountingState(
            requiresReconciliation = true,
            occurrences = ids.map { occurrence(it, PaymentExecutionStatus.PREPARED) },
        )
        fun onchain(id: String, stage: Stage, txid: String? = null) = journalEntry(id, request, stage).copy(
            isAutomatic = false,
            allowanceId = null,
            paymentEndpointIdentifier = fixtures.onchainIdentifier,
            transactionId = txid,
        )
        seedJournal(
            onchain("sending", Stage.SENDING),
            onchain("accepted", Stage.UNKNOWN, txid = "a".repeat(64)),
            onchain("not-seen", Stage.UNKNOWN, txid = "b".repeat(64)),
            onchain("never-left", Stage.PREPARED),
        )
        whenever(payer.onchainPaymentOutcome(request.id, "a".repeat(64))).thenReturn(PaymentOutcome.SUCCEEDED)

        sut.ensureReconciled(identity)

        assertEquals(
            listOf(
                PaymentOutcomeReport("accepted", PaymentOutcome.SUCCEEDED),
                PaymentOutcomeReport("never-left", PaymentOutcome.FAILED),
            ),
            reconciliations.single().outcomes,
        )
    }

    @Test
    fun `a prepared attempt with a payment hash is looked up before a reconciliation settles it`() = test {
        val request = fixtures.paymentRequest()
        val ids = listOf("paid", "failed", "pending", "may-be-paid", "no-hash", "no-entry")
        val hashes = ids.take(4).withIndex().associate { (index, id) -> id to "$index".repeat(64) }
        accountingState = fixtures.accountingState(
            requiresReconciliation = true,
            occurrences = ids.map { occurrence(it, PaymentExecutionStatus.PREPARED) },
        )
        seedJournal(
            *ids.dropLast(1).map { journalEntry(it, request, Stage.PREPARED, paymentHash = hashes[it]) }.toTypedArray(),
        )
        paymentStates[hashes.getValue("paid")] = PaymentState.SUCCEEDED
        paymentStates[hashes.getValue("failed")] = PaymentState.FAILED
        paymentStates[hashes.getValue("pending")] = PaymentState.PENDING
        whenever(payer.isUnknownSendUnsent(fixtures.now)).thenReturn(false)

        sut.ensureReconciled(identity)

        assertEquals(
            listOf(
                PaymentOutcomeReport("paid", PaymentOutcome.SUCCEEDED),
                PaymentOutcomeReport("failed", PaymentOutcome.FAILED),
                PaymentOutcomeReport("no-hash", PaymentOutcome.FAILED),
                PaymentOutcomeReport("no-entry", PaymentOutcome.FAILED),
            ),
            reconciliations.single().outcomes,
        )
    }

    @Test
    fun `admission uses the injected clock for the monthly window`() = test {
        accountingState = stateNearTheMonthlyCap()
        now = Instant.parse("2026-10-02T12:00:00Z")

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(PaykitAllowanceAutoPayResult.STARTED, result, "September's attempts must not count in October")
        assertEquals(listOf(PaykitAllowanceTime.format(now)), evaluatedTrustedTimes)
    }

    @Test
    fun `admission ignores the subscription clock offset`() = test {
        offsetSubscriptionClock(days = 400)
        accountingState = stateNearTheMonthlyCap()

        val result = sut.autoPay(fixtures.paymentRequest(), listOf(fixtures.allowance()), identity)

        assertEquals(
            PaykitAllowanceAutoPayResult.MANUAL,
            result,
            "September's attempts must count; the offset would move the window a year ahead",
        )
        assertEquals(listOf(PaykitAllowanceTime.format(fixtures.now)), evaluatedTrustedTimes)
        verify(sdk, never()).acceptPaymentRequestAutomatically(any(), any(), any(), any())
    }

    // endregion

    // region Helpers

    private fun offsetSubscriptionClock(days: Int) {
        SubscriptionClockOffset.setOffsetDays(days)
        assumeTrue(
            "The subscription clock offset is unavailable in this build",
            SubscriptionClockOffset.offsetDays == days,
        )
    }

    @After
    fun resetSubscriptionClockOffset() {
        SubscriptionClockOffset.setOffsetDays(0)
    }

    private fun mixedAllowances() = listOf(
        fixtures.allowance(perPaymentMaxSats = 5_000uL, monthlyLimitSats = 50_000uL),
        fixtures.allowance(
            allowanceId = SECOND_ALLOWANCE_ID,
            perPaymentMaxSats = 50_000uL,
            monthlyLimitSats = 50_000uL,
            hasUncheckedLimits = true,
        ),
    )

    private fun TestScope.collectEvents() {
        backgroundScope.launch { sut.events.collect { events += it } }
    }

    private fun candidate(
        blocked: AllowanceAccountingBlock? = null,
        allowanceId: String = ALLOWANCE_ID,
    ) = AllowanceCandidate(
        allowanceId = allowanceId,
        eligiblePaymentEndpointIdentifiers = listOf(PaykitAllowanceFixtures.lightningIdentifier),
        blocked = blocked,
    )

    private fun lightningPayment() = PrivatePaykitAllowancePayment(
        endpoint = Endpoint(
            methodId = MethodId.Bolt11,
            value = INVOICE,
            rawPayload = """{"value":"$INVOICE"}""",
        ),
        appId = PAYMENT_APP_ID,
        context = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to PAYMENT_APP_ID), 3uL),
        lightningPaymentHash = PAYMENT_HASH,
        lightningInvoiceHasAmount = true,
    )

    private fun onchainPayment() = PrivatePaykitAllowancePayment(
        endpoint = Endpoint(
            methodId = MethodId.P2wpkh,
            value = ONCHAIN_ADDRESS,
            rawPayload = """{"value":"$ONCHAIN_ADDRESS"}""",
        ),
        appId = PAYMENT_APP_ID,
        context = PrivatePaykitPaymentContext(mapOf(MethodId.P2wpkh.rawValue to PAYMENT_APP_ID), 3uL),
        lightningPaymentHash = null,
        lightningInvoiceHasAmount = false,
    )

    /** Three succeeded automatic payments this month total 49,500 sats of the 50,000 sat cap. */
    private fun stateNearTheMonthlyCap() = fixtures.accountingState(
        occurrences = listOf(
            fixtures.occurrence(
                "paid-1",
                listOf(paidAttempt("paid-1", "0.0002", "2026-09-05T10:00:00Z")),
            ),
            fixtures.occurrence(
                "paid-2",
                listOf(paidAttempt("paid-2", "0.0002", "2026-09-12T10:00:00Z")),
            ),
            fixtures.occurrence(
                "paid-3",
                listOf(paidAttempt("paid-3", "0.000095", "2026-09-20T10:00:00Z")),
            ),
        ),
    )

    private fun paidAttempt(id: String, amount: String, admittedAt: String) = fixtures.attemptRecord(
        id = id,
        amount = amount,
        admittedAt = admittedAt,
        status = PaymentExecutionStatus.SUCCEEDED,
    )

    private fun occurrence(
        attemptId: String,
        status: PaymentExecutionStatus,
        epoch: String = "epoch-1",
    ) = fixtures.occurrence(
        requestId = "req-$attemptId",
        attempts = listOf(fixtures.attemptRecord(id = attemptId, status = status, epoch = epoch)),
    )

    private fun journalEntry(
        attemptId: String,
        request: PaykitPaymentRequest,
        stage: Stage,
        paymentHash: String? = null,
    ) = JournalEntry(
        attemptId = attemptId,
        isAutomatic = true,
        requestId = request.id,
        allowanceId = ALLOWANCE_ID,
        amountSats = request.amount.atomic,
        paymentEndpointIdentifier = fixtures.lightningIdentifier,
        paymentHash = paymentHash,
        stage = stage,
        createdAtMillis = fixtures.now.toEpochMilliseconds(),
    )

    private suspend fun seedJournal(vararg entries: JournalEntry) {
        sut.updateLocalState(identity) { it.copy(journal = entries.toList()) }
    }

    // endregion
}

private class TestAllowanceError(message: String) : AppError(message)
