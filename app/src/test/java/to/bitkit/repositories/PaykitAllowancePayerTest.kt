package to.bitkit.repositories

import com.synonym.paykit.PaymentOutcome
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentStatus
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.WalletScope
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.ServiceError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

class PaykitAllowancePayerTest : BaseUnitTest() {
    private val paymentProofRepo = mock<PaykitPaymentProofRepo>()
    private val lightningRepo = mock<LightningRepo>()
    private val paymentRequestRepo = mock<PaykitPaymentRequestRepo>()
    private val sut = PaykitAllowancePayer(mock(), paymentProofRepo, lightningRepo, paymentRequestRepo)

    private val requestId = PaykitPaymentRequestId(paymentRequestId = "req-1", counterparty = "payee")
    private val txid = "ab".repeat(32)
    private val paymentHash = "cd".repeat(32)

    @Before
    fun setUp() = test {
        whenever(paymentProofRepo.hasVerifiedOnchainProof(any(), any())).thenReturn(false)
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(emptyList())
        whenever(lightningRepo.canListSparkPayments()).thenReturn(true)
        whenever(lightningRepo.sparkLightningSend(any())).thenReturn(SparkLightningSend.NotFound)
    }

    @Test
    fun `a lightning payment checks its contact again right before submission`() = test {
        val request = mock<PaykitPaymentRequest>()
        var isAllowedAtSubmission: Boolean? = null
        var handOvers = 0
        whenever(lightningRepo.payInvoiceRecheckedAtSubmission(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .doSuspendableAnswer {
                isAllowedAtSubmission = it.getArgument<suspend () -> Boolean>(4).invoke()
                Result.failure(ServiceError.PaymentStoppedAtSubmission())
            }
        whenever(paymentRequestRepo.ensureAutomaticPaymentAllowed(request))
            .thenReturn(Result.failure(PaykitPaymentRequestError.RequestUnavailable))

        val result = sut.payLightning(request, "lnbc1", null, null, 10_000uL) { handOvers++ }

        assertFalse(requireNotNull(isAllowedAtSubmission))
        assertEquals(0, handOvers)
        assertTrue(result.exceptionOrNull() is ServiceError.PaymentStoppedAtSubmission)
        verify(lightningRepo).payInvoiceRecheckedAtSubmission(eq("lnbc1"), isNull(), isNull(), eq(10_000uL), any())

        whenever(paymentRequestRepo.ensureAutomaticPaymentAllowed(request)).thenReturn(Result.success(Unit))
        sut.payLightning(request, "lnbc1", null, null, 10_000uL) { handOvers++ }
        assertEquals(1, handOvers)
    }

    @Test
    fun `a lightning send the node does not know is read from spark`() = test {
        val statuses = mapOf(
            SparkPaymentStatus.COMPLETED to PaymentStatus.SUCCEEDED,
            SparkPaymentStatus.PENDING to PaymentStatus.PENDING,
            SparkPaymentStatus.FAILED to PaymentStatus.FAILED,
        )
        for ((spark, node) in statuses) {
            whenever(lightningRepo.sparkLightningSend(paymentHash)).thenReturn(SparkLightningSend.Found(spark, null))

            assertEquals(node, sut.lightningPaymentStatus(paymentHash))
        }
    }

    @Test
    fun `a spark retry of an invoice the node failed decides its status`() = test {
        val failed = mock<PaymentDetails> {
            on { direction } doReturn PaymentDirection.OUTBOUND
            on { id } doReturn paymentHash
            on { status } doReturn PaymentStatus.FAILED
        }
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(failed))
        assertEquals(PaymentStatus.FAILED, sut.lightningPaymentStatus(paymentHash))

        whenever(lightningRepo.sparkLightningSend(paymentHash))
            .thenReturn(SparkLightningSend.Found(SparkPaymentStatus.COMPLETED, "preimage"))
        assertEquals(PaymentStatus.SUCCEEDED, sut.lightningPaymentStatus(paymentHash))
    }

    @Test
    fun `a lightning send neither rail knows is one the wallet never made`() = test {
        assertTrue(sut.canListLightningPayments())
        assertNull(sut.lightningPaymentStatus(paymentHash))
    }

    @Test
    fun `a spark send is never read as unsent while spark cannot list its payments`() = test {
        whenever(lightningRepo.canListSparkPayments()).thenReturn(false)
        whenever(lightningRepo.sparkLightningSend(paymentHash)).thenReturn(SparkLightningSend.Unavailable)

        assertFalse(sut.canListLightningPayments())
        assertEquals(PaymentStatus.PENDING, sut.lightningPaymentStatus(paymentHash))
    }

    @Test
    fun `refused or unknown broadcast stays unresolved`() = test {
        for (evidence in listOf(OnchainSendEvidence.Rejected, OnchainSendEvidence.Unknown)) {
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(attempt(evidence))

            assertNull(sut.onchainPaymentOutcome(requestId, txid))
        }
    }

    @Test
    fun `accepted or observed attempt for the request succeeds`() = test {
        for (evidence in listOf(OnchainSendEvidence.Accepted, OnchainSendEvidence.Observed)) {
            whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(attempt(evidence))

            assertEquals(PaymentOutcome.SUCCEEDED, sut.onchainPaymentOutcome(requestId, txid))
        }
    }

    @Test
    fun `accepted attempt for another request proves nothing`() = test {
        whenever(lightningRepo.currentOnchainSendAttempt())
            .thenReturn(
                attempt(OnchainSendEvidence.Accepted).copy(requestId = requestId.copy(paymentRequestId = "req-2"))
            )

        assertNull(sut.onchainPaymentOutcome(requestId, txid))
    }

    @Test
    fun `verified proof succeeds after the attempt was replaced`() = test {
        whenever(lightningRepo.currentOnchainSendAttempt()).thenReturn(null)
        whenever(paymentProofRepo.hasVerifiedOnchainProof(requestId, txid)).thenReturn(true)

        assertEquals(PaymentOutcome.SUCCEEDED, sut.onchainPaymentOutcome(requestId, txid))
    }

    @Test
    fun `unreadable attempt and no proof stays unresolved`() = test {
        whenever(lightningRepo.currentOnchainSendAttempt()).thenThrow(IllegalStateException("unreadable"))

        assertNull(sut.onchainPaymentOutcome(requestId, txid))
    }

    private fun attempt(evidence: OnchainSendEvidence) = OnchainSendAttempt(
        walletId = WalletScope.default, attemptId = "attempt", requestId = requestId,
        orderId = null, address = "address", amountSats = 1_000uL, isMaxAmount = false,
        feeRateSatsPerVByte = 2uL, isTransfer = false, channelId = null, tags = emptyList(),
        txid = txid, evidence = evidence, candidateTxids = listOf(txid),
    )
}
