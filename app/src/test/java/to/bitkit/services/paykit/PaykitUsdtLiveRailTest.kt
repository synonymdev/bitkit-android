package to.bitkit.services.paykit

import com.synonym.bitkitcore.UsdtException
import com.synonym.bitkitcore.UsdtTransfer
import com.synonym.bitkitcore.UsdtVerifiedPayment
import com.synonym.bitkitcore.UsdtWallet
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.CacheStore
import to.bitkit.repositories.UsdtRepo
import to.bitkit.services.UsdtService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Instant

class PaykitUsdtLiveRailTest : BaseUnitTest() {
    companion object {
        private const val PAYEE = "0x00000000000000000000000000000000000000bb"
        private val PROOF = PaykitUsdtProfile.Proof("42161", "0x" + "dd".repeat(32), "1", "0xsig")
        private val DEADLINE = Instant.fromEpochMilliseconds(1_800_000_000_123)
    }

    private val wallet = mock<UsdtWallet>()
    private val service = mock<UsdtService>()
    private val sut by lazy { PaykitUsdtLiveRail(UsdtRepo(service, mock<CacheStore>(), testDispatcher)) }

    @Test
    fun `a transfer refused right before it leaves is never sent and fails with that refusal`() = test {
        val refusal = PaykitRailNotSent("request ended", PaykitPaymentFailure.REQUEST_EXPIRED)

        assertSame(refusal, assertFailsWith<PaykitRailNotSent> { sut.send("quote", DEADLINE) { throw refusal } })

        verify(service, never()).send(any<String>(), anyOrNull())
    }

    @Test
    fun `core gets the deadline, and a transfer it stopped there is unsent unless core keeps it`() = test {
        val kept = mock<UsdtTransfer> { on { id } doReturn "quote" }
        whenever(service.send("quote", DEADLINE)).thenAnswer { throw UsdtException.SubmissionDeadlineExpired() }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.history()).thenReturn(emptyList())

        val unsent = assertFailsWith<PaykitRailNotSent> { sut.send("quote", DEADLINE) {} }
        assertEquals(PaykitPaymentFailure.USDT_QUOTE_EXPIRED, unsent.failure)

        // Core ends it as failed itself, once no block can hold it any more.
        whenever(wallet.history()).thenReturn(listOf(kept))
        assertFailsWith<UsdtException.SubmissionDeadlineExpired> { sut.send("quote", DEADLINE) {} }
    }

    @Test
    fun `a proof counts for the transfer it names`() = test {
        val transfer = UsdtVerifiedPayment("id", "transfer", "0xaa", PAYEE, 1_000_000uL, 9uL)
        whenever(service.wallet()).thenReturn(wallet)
        doReturn(transfer).whenever(wallet).verifyPaymentProof(any(), any())

        assertEquals(PaykitUsdtVerified("transfer", PAYEE, 1_000_000uL, 9L), sut.verify(PAYEE, "attempt", PROOF))
    }

    @Test
    fun `a wrong proof or a transfer not found proves nothing, and a chain out of reach can't tell`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        doReturn(null).whenever(wallet).verifyPaymentProof(any(), any())
        assertNull(sut.verify(PAYEE, "attempt", PROOF))

        doThrow(UsdtException.InvalidPaymentProof()).whenever(wallet).verifyPaymentProof(any(), any())
        assertNull(sut.verify(PAYEE, "attempt", PROOF))

        doThrow(UsdtException.NetworkUnavailable()).whenever(wallet).verifyPaymentProof(any(), any())
        assertFailsWith<UsdtException.NetworkUnavailable> { sut.verify(PAYEE, "attempt", PROOF) }
    }
}
