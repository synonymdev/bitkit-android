package to.bitkit.repositories

import com.synonym.bitkitcore.PaymentState
import com.synonym.paykit.PaymentOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.models.WalletScope
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.ServiceError
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class PaykitAllowancePayerTest : BaseUnitTest() {
    private val paymentProofRepo = mock<PaykitPaymentProofRepo>()
    private val lightningRepo = mock<LightningRepo>()
    private val paymentRequestRepo = mock<PaykitPaymentRequestRepo>()
    private val cacheData = MutableStateFlow(AppCacheData())
    private val cacheStore = mock<CacheStore> { on { data } doReturn cacheData }
    private val isRestoring = MutableStateFlow(false)
    private val backupRepo = mock<BackupRepo> { on { restoreInProgress } doReturn isRestoring }
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochSeconds(NOW)
    }
    private val sut = PaykitAllowancePayer(
        mock(),
        paymentProofRepo,
        lightningRepo,
        paymentRequestRepo,
        cacheStore,
        { backupRepo },
        clock,
    )

    private val requestId = PaykitPaymentRequestId(paymentRequestId = "req-1", counterparty = "payee")
    private val txid = "ab".repeat(32)
    private val paymentHash = "cd".repeat(32)

    @Before
    fun setUp() = test {
        whenever(paymentProofRepo.hasVerifiedOnchainProof(any(), any())).thenReturn(false)
        whenever(lightningRepo.canListSparkPayments()).thenReturn(true)
        whenever(lightningRepo.lightningSend(paymentHash)).thenReturn(LightningSend(paymentHash, state = null))
        whenever { cacheStore.update(any()) }.thenAnswer {
            cacheData.update(it.getArgument<(AppCacheData) -> AppCacheData>(0))
        }
    }

    @Test
    fun `a lightning payment checks its contact again right before submission`() = test {
        val request = mock<PaykitPaymentRequest>()
        var isAllowedAtSubmission: Boolean? = null
        whenever(lightningRepo.payInvoiceRecheckedAtSubmission(any(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .doSuspendableAnswer {
                isAllowedAtSubmission = it.getArgument<suspend () -> Boolean>(4).invoke()
                Result.failure(ServiceError.PaymentStoppedAtSubmission())
            }
        whenever(paymentRequestRepo.ensureAutomaticPaymentAllowed(request))
            .thenReturn(Result.failure(PaykitPaymentRequestError.RequestUnavailable))

        val result = sut.payLightning(request, "lnbc1", null, null, 10_000uL)

        assertFalse(requireNotNull(isAllowedAtSubmission))
        assertTrue(result.exceptionOrNull() is ServiceError.PaymentStoppedAtSubmission)
        verify(lightningRepo).payInvoiceRecheckedAtSubmission(eq("lnbc1"), isNull(), isNull(), eq(10_000uL), any())
    }

    @Test
    fun `a lightning send has the state the wallet knows of it`() = test {
        for (state in PaymentState.entries + null) {
            whenever(lightningRepo.lightningSend(paymentHash)).thenReturn(LightningSend(paymentHash, state))

            assertEquals(state, sut.lightningPaymentState(paymentHash))
        }
    }

    @Test
    fun `a lightning send that cannot be read is never read as unsent`() = test {
        whenever(lightningRepo.lightningSend(paymentHash)).thenAnswer { throw IOException("disk") }

        assertEquals(PaymentState.PENDING, sut.lightningPaymentState(paymentHash))
    }

    @Test
    fun `the payments are not complete while spark cannot list its own or a restore runs`() = test {
        assertTrue(sut.canListLightningPayments())

        isRestoring.value = true
        assertFalse(sut.canListLightningPayments())

        isRestoring.value = false
        whenever(lightningRepo.canListSparkPayments()).thenReturn(false)
        assertFalse(sut.canListLightningPayments())
    }

    @Test
    fun `an unknown send counts as never made only when this wallet would know it`() = test {
        val before = Instant.fromEpochSeconds(NOW - 1)
        val after = Instant.fromEpochSeconds(NOW + 1)

        // A wallet whose earlier version kept the hashes of its node sends
        cacheData.value = AppCacheData(ldkSendHashesSeeded = true, sparkOnlySince = NOW)
        assertTrue(sut.isUnknownSendUnsent(before))

        // An update from a version that never kept them
        cacheData.value = AppCacheData(sparkOnlySince = NOW)
        assertFalse(sut.isUnknownSendUnsent(before))
        assertTrue(sut.isUnknownSendUnsent(after))

        // A restored wallet, whose backup can lack the last sends
        cacheData.value = AppCacheData(ldkSendHashesSeeded = true, sparkOnlySince = 0, sparkRestoredAt = NOW)
        assertFalse(sut.isUnknownSendUnsent(before))
        assertTrue(sut.isUnknownSendUnsent(after))

        cacheData.value = AppCacheData()
        assertFalse(sut.isUnknownSendUnsent(after))
        whenever(cacheStore.data).thenReturn(flow { throw IOException("disk") })
        assertFalse(sut.isUnknownSendUnsent(after))
    }

    @Test
    fun `the first start of this version is kept once`() = test {
        sut.markFirstStart()
        assertEquals(NOW, cacheData.value.sparkOnlySince)

        cacheData.value = AppCacheData(sparkOnlySince = 5)
        sut.markFirstStart()
        assertEquals(5, cacheData.value.sparkOnlySince)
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

    private companion object {
        const val NOW = 1_800_000_000L
    }
}
