package to.bitkit.usecases

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PaykitPaymentRequest
import to.bitkit.repositories.PaykitPaymentRequestError
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.PaykitPaymentRequestRepo
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class AuthorizeSendAgainUseCaseTest : BaseUnitTest() {
    private companion object {
        val REQUEST_ID = PaykitPaymentRequestId("request", "payee")
        val DEADLINE = Instant.fromEpochSeconds(100)
    }

    private val request = mock<PaykitPaymentRequest> { on { id } doReturn REQUEST_ID }
    private val pending = MutableStateFlow(emptyList<PaykitPaymentRequest>())
    private val history = MutableStateFlow(listOf(request))
    private val exitRepo = mock<SparkExitRepo>()
    private val requestRepo = mock<PaykitPaymentRequestRepo> {
        on { pendingRequests } doReturn pending
        on { paymentRequestHistory } doReturn history
    }
    private val proofRepo = mock<PaykitPaymentProofRepo>()
    private val sut = AuthorizeSendAgainUseCase(exitRepo, requestRepo, proofRepo)

    private val attempt = OnchainSendAttempt(
        walletId = "wallet0", attemptId = "attempt", requestId = REQUEST_ID, orderId = null,
        address = "address", amountSats = 1_000uL, isMaxAmount = false, feeRateSatsPerVByte = 1uL,
        isTransfer = false, channelId = null, tags = emptyList(), evidence = OnchainSendEvidence.Unknown,
        payerIdentity = "payer", txid = "tx", candidateTxids = listOf("tx"),
    )
    private val closed = OnchainSendAgain(
        address = "address",
        amountSats = 1_000uL,
        txids = listOf("old", "tx"),
        requestId = REQUEST_ID,
        payerIdentity = "payer",
    )

    @Before
    fun setUp() {
        whenever { requestRepo.ensurePaymentAllowed(any()) }.thenReturn(Result.success(Unit))
        whenever { requestRepo.ensureClosedPaymentAllowed(any()) }.thenReturn(Result.success(Unit))
        whenever { proofRepo.authorizeOnchainRecovery(any(), any()) }.thenReturn(Result.success(DEADLINE))
        whenever { proofRepo.authorizeClosedOnchainPayment(any(), any()) }.thenReturn(Result.success(DEADLINE))
    }

    @Test
    fun `a payment of an order is always refused`() = test {
        for (payment in listOf(OnchainSendAgain(attempt.copy(orderId = "order")), closed.copy(orderId = "order"))) {
            assertIs<TransferUnavailableError>(sut(payment).exceptionOrNull())
        }
        verifyNoInteractions(exitRepo, proofRepo)
    }

    @Test
    fun `an ordinary payment has no deadline`() = test {
        val ordinary = attempt.copy(requestId = null)
        assertNull(sut(OnchainSendAgain(ordinary)).getOrThrow())
        verify(exitRepo).authorizePayAgain(ordinary)
        verifyNoInteractions(proofRepo)
    }

    @Test
    fun `an exit that no longer asks refuses, also for a closed payment`() = test {
        whenever(exitRepo.authorizePayAgain(any())).doSuspendableAnswer { error("not asked") }

        assertTrue(sut(OnchainSendAgain(attempt.copy(requestId = null))).isFailure)
        assertTrue(sut(closed.copy(requestId = null)).isFailure)

        val asked = argumentCaptor<OnchainSendAttempt>()
        verify(exitRepo, times(2)).authorizePayAgain(asked.capture())
        assertEquals(closed.txids, asked.lastValue.candidateTxids)
        assertEquals(closed.address, asked.lastValue.address)
        assertTrue(asked.lastValue.mayFundSparkExit)
    }

    @Test
    fun `an open and a closed payment of a request take their own checks`() = test {
        assertEquals(DEADLINE, sut(OnchainSendAgain(attempt)).getOrThrow())
        verify(proofRepo).authorizeOnchainRecovery(request, attempt)
        verify(requestRepo, never()).ensureClosedPaymentAllowed(any())

        assertEquals(DEADLINE, sut(closed).getOrThrow())
        verify(proofRepo).authorizeClosedOnchainPayment(request, closed)
        verify(requestRepo).ensurePaymentAllowed(request)
    }

    @Test
    fun `a request that is gone or not allowed, and a proof that does not fit, refuse`() = test {
        for (payment in listOf(OnchainSendAgain(attempt), closed)) {
            setUp()
            history.value = emptyList()
            assertIs<PaykitPaymentRequestError.RequestUnavailable>(sut(payment).exceptionOrNull())
            history.value = listOf(request)

            val expired = Result.failure<Unit>(PaykitPaymentRequestError.RequestExpired)
            whenever(requestRepo.ensurePaymentAllowed(any())).thenReturn(expired)
            whenever(requestRepo.ensureClosedPaymentAllowed(any())).thenReturn(expired)
            assertIs<PaykitPaymentRequestError.RequestExpired>(sut(payment).exceptionOrNull())

            setUp()
            val unfit = Result.failure<Instant?>(PaykitPaymentRequestError.OperationInProgress)
            whenever(proofRepo.authorizeOnchainRecovery(any(), any())).thenReturn(unfit)
            whenever(proofRepo.authorizeClosedOnchainPayment(any(), any())).thenReturn(unfit)
            assertIs<PaykitPaymentRequestError.OperationInProgress>(sut(payment).exceptionOrNull())
        }
    }
}
