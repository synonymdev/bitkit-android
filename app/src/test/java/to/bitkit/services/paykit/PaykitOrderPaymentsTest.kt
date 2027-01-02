package to.bitkit.services.paykit

import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.hours

class PaykitOrderPaymentsTest {
    companion object {
        private const val INVOICE = "lnbcrt1invoice"
        private const val HASH = "0909"
        private const val ADDRESS = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        private val ONCHAIN = PaykitOnchainReceived(confirmedAtMs = 7L, txids = listOf("txid"))
        private val RECEIVED = PaykitUsdtReceived("0xab:1", 5_000_000uL, 9L)
    }

    private val rails = mock<PaykitPaymentRails> { on { paymentHash(INVOICE) } doReturn HASH }
    private val script = assertNotNull(PaykitBitcoin.script(ADDRESS))
    private val order = PaykitSentRequest("id", "payer", sats = 1_000uL, "", 0L, invoice = INVOICE, address = ADDRESS)
    private var version = 1L
    private val sut = PaykitOrderPayments(rails = { rails }, paymentsVersion = { version })

    @Test
    fun `a request's own invoice or address tells its payment once the whole amount arrived`() = runTest {
        whenever(rails.receivedLightning(HASH, 1_000_000uL)).thenReturn(5L)
        assertEquals(
            mapOf("id" to PaykitOrderPayment(PaykitMethodAttempt.Rail.LIGHTNING, 5L)),
            sut.find(listOf(order)),
        )

        whenever(rails.receivedOnchain(script, 1_000uL)).thenReturn(ONCHAIN)
        assertEquals(
            mapOf("savings" to PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, 7L)),
            PaykitOrderPayments({ rails }, { version }).find(listOf(order.copy(id = "savings", invoice = null))),
        )
    }

    @Test
    fun `payments are searched again only after the wallet took one in`() = runTest {
        assertEquals(emptyMap(), sut.find(listOf(order)))
        assertEquals(emptyMap(), sut.find(listOf(order)))
        verify(rails, times(1)).receivedOnchain(script, 1_000uL)

        version = 2L
        whenever(rails.receivedOnchain(script, 1_000uL)).thenReturn(ONCHAIN)

        assertEquals(setOf("id"), sut.find(listOf(order)).keys)
    }

    @Test
    fun `a found payment is not looked up again while no payment came in`() = runTest {
        whenever(rails.receivedOnchain(script, 1_000uL)).thenReturn(ONCHAIN)

        assertEquals(setOf("id"), sut.find(listOf(order)).keys)
        assertEquals(emptySet(), sut.find(listOf(order)).keys)
        verify(rails, times(1)).receivedOnchain(script, 1_000uL)
    }

    @Test
    fun `a request whose payment is known is not searched for`() = runTest {
        sut.find(listOf(order.copy(paidWith = PaykitMethodAttempt.Rail.ONCHAIN)))

        verify(rails, never()).receivedLightning(any(), any())
        verify(rails, never()).receivedOnchain(any(), any())
    }

    @Test
    fun `a rail that can't tell is asked again and hides no payment on the other`() = runTest {
        whenever(rails.receivedLightning(any(), any())).doSuspendableAnswer { throw PaykitRailUnavailable() }
        assertEquals(emptyMap(), sut.find(listOf(order)))

        whenever(rails.receivedOnchain(script, 1_000uL)).thenReturn(ONCHAIN)

        assertEquals(
            mapOf("id" to PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, 7L)),
            sut.find(listOf(order)),
        )
    }

    @Test
    fun `a search tells which requests it looked for in full`() = runTest {
        val unanswered = order.copy(id = "savings", invoice = null)
        whenever(rails.receivedOnchain(any(), any())).doSuspendableAnswer {
            if (it.getArgument<String>(0) == script) throw PaykitRailUnavailable()
            null
        }
        val answered = order.copy(id = "lightning", address = null)

        assertEquals(setOf("lightning"), sut.search(listOf(unanswered, answered)).searched)
        whenever(rails.receivedOnchain(any(), any())).thenReturn(null)
        assertEquals(setOf("savings", "lightning"), sut.search(listOf(unanswered, answered)).searched)
        assertEquals(emptySet(), sut.search(listOf(unanswered, answered)).searched)
    }

    @Test
    fun `a request its proof paid is searched for once more, unless usdt paid it`() = runTest {
        val paid = order.copy(status = PaykitSentRequest.Status.PAID)
        assertEquals(emptyMap(), sut.find(listOf(order)))
        whenever(rails.receivedOnchain(script, 1_000uL)).thenReturn(ONCHAIN)

        val paidInUsdt = paid.copy(usdtReceived = RECEIVED, receiptMsgId = "receipt")
        assertEquals(emptyMap(), sut.find(listOf(paidInUsdt)))
        assertEquals(setOf("id"), sut.find(listOf(paidInUsdt.copy(receiptMsgId = null))).keys)
        assertEquals(setOf("id"), sut.find(listOf(paid)).keys)
    }

    @Test
    fun `too little usdt keeps no bitcoin payment from being found`() = runTest {
        whenever(rails.receivedOnchain(script, 1_000uL)).thenReturn(ONCHAIN)

        val underpaid = order.copy(status = PaykitSentRequest.Status.PROOF_RECEIVED, usdtReceived = RECEIVED)

        assertEquals(setOf("id"), sut.find(listOf(underpaid)).keys)
    }

    @Test
    fun `a dollar request takes no payment that settled or confirmed after its deadline`() =
        runTest {
            val deadlineMs = 24.hours.inWholeMilliseconds
            val dollars = order.copy(usdCents = 500uL, expiresAtMs = 0L)
            suspend fun find(of: PaykitSentRequest) = PaykitOrderPayments({ rails }, { 1L }).find(listOf(of))

            whenever(rails.receivedLightning(any(), any())).thenReturn(deadlineMs + 1)
            assertEquals(emptyMap(), find(dollars))
            assertEquals(setOf("id"), find(dollars.copy(usdCents = null)).keys)
            whenever(rails.receivedLightning(any(), any())).thenReturn(deadlineMs)
            assertEquals(setOf("id"), find(dollars).keys)

            val savings = dollars.copy(invoice = null)
            whenever(rails.receivedOnchain(any(), any())).thenReturn(ONCHAIN.copy(confirmedAtMs = deadlineMs + 1))
            assertEquals(emptyMap(), find(savings))
            assertEquals(setOf("id"), find(savings.copy(usdCents = null)).keys)
            whenever(rails.receivedOnchain(any(), any())).thenReturn(ONCHAIN.copy(confirmedAtMs = deadlineMs))
            assertEquals(
                mapOf("id" to PaykitOrderPayment(PaykitMethodAttempt.Rail.ONCHAIN, deadlineMs)),
                find(savings),
            )
        }

    @Test
    fun `a request that takes no bitcoin asks no bitcoin rail`() = runTest {
        assertEquals(emptyMap(), sut.find(listOf(order.copy(sats = 0uL))))

        verify(rails, never()).receivedLightning(any(), any())
        verify(rails, never()).receivedOnchain(any(), any())
    }
}
