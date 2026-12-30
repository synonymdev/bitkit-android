package to.bitkit.services.paykit

import com.synonym.bitkitcore.UsdtException
import com.synonym.bitkitcore.UsdtPaymentProof
import com.synonym.bitkitcore.UsdtPaymentProofBinding
import com.synonym.bitkitcore.UsdtTransfer
import com.synonym.bitkitcore.UsdtTransferStatus
import com.synonym.bitkitcore.UsdtVerifiedPayment
import com.synonym.bitkitcore.UsdtWallet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.CacheStore
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.services.UsdtService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitUsdtLiveRailTest : BaseUnitTest() {
    companion object {
        private const val OWN_ADDRESS = "0x00000000000000000000000000000000000000bb"
        private const val PAYER = "6frao8w9ss5cn544qd64hynikrbr97ae1s5941c7ma5e1epifhgy"
        private const val PAYEE = "7p4fn44qoshcwgfndz5grt7fyyz1eycqyduxdqe8o58of1byzodo"
        private val PROOF = PaykitUsdtProfile.Proof("42161", "0x" + "dd".repeat(32), "1", "0xsig")

        // As Paykit's USDT proof fixtures have it.
        private val BINDING = UsdtPaymentProofBinding(
            payer = PAYER,
            payee = PAYEE,
            paymentAppId = "paykit-v0.2",
            paymentRequestId = "paykit-v0.2",
            paymentReference = "paykit-v0.2",
            paymentEndpointIdentifier = "usdt-arbitrum-address",
            periodStartsAt = "",
            periodEndsAt = "",
            conversionQuoteId = "",
        )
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
    fun `after a failed submission only the stored history tells whether a transfer went out`() = test {
        val kept = mock<UsdtTransfer> { on { id } doReturn "quote" }
        whenever(service.wallet()).thenReturn(wallet)
        whenever(service.send("quote", DEADLINE)).thenAnswer { throw UsdtException.NetworkUnavailable() }
        whenever { wallet.checkRecentExecution("quote") }.doSuspendableAnswer { awaitCancellation() }

        whenever(wallet.history()).thenReturn(listOf(kept))
        assertFailsWith<UsdtException.NetworkUnavailable> { sendWithin(1.minutes) }

        whenever(wallet.history()).thenReturn(emptyList())
        assertFailsWith<PaykitRailNotSent> { sendWithin(1.minutes) }

        whenever(wallet.history()).thenAnswer { throw UsdtException.InvalidBackup() }
        assertFailsWith<UsdtException.NetworkUnavailable> { sendWithin(1.minutes) }

        verify(wallet, never()).checkRecentExecution(any())
    }

    private suspend fun sendWithin(time: Duration) = withTimeout(time) { sut.send("quote", DEADLINE) {} }

    @Test
    fun `a transfer read for Paykit shows in the wallet as it is then`() = test {
        val pending = transfer(UsdtTransferStatus.PENDING)
        val confirmed = transfer(UsdtTransferStatus.CONFIRMED)
        val repo = UsdtRepo(service, mock<CacheStore>(), testDispatcher)
        whenever(service.wallet()).thenReturn(wallet)
        whenever(service.send("quote", DEADLINE)).thenReturn(pending)
        repo.sendQuoted("quote", DEADLINE).getOrThrow()
        whenever(wallet.checkRecentExecution("quote")).thenReturn(confirmed)

        val read = PaykitUsdtLiveRail(repo).transfer("quote")

        assertEquals(PaykitUsdtTransfer.Status.CONFIRMED, read?.status)
        assertEquals(listOf(confirmed), repo.state.value.transfers)
    }

    private fun transfer(status: UsdtTransferStatus) = mock<UsdtTransfer> {
        on { id } doReturn "quote"
        on { this.status } doReturn status
    }

    @Test
    fun `a proof counts for the transfer it names, signed for the payer and the payee`() = test {
        val transfer = UsdtVerifiedPayment("id", "transfer", "0xaa", OWN_ADDRESS, 1_000_000uL, 9uL)
        whenever(service.wallet()).thenReturn(wallet)
        doReturn(transfer).whenever(wallet).verifyPaymentProof(eq(BINDING), any())

        val verified = PaykitUsdtVerified("transfer", OWN_ADDRESS, 1_000_000uL, 9L)
        assertEquals(verified, sut.verify(PAYER, PAYEE, PROOF))
    }

    @Test
    fun `a transfer proven to have arrived reads the balance once`() = test {
        val transfer = UsdtVerifiedPayment("id", "transfer", "0xaa", OWN_ADDRESS, 1_000_000uL, 9uL)
        val repo = UsdtRepo(service, mock<CacheStore>(), testDispatcher)
        val sut = PaykitUsdtLiveRail(repo)
        whenever(service.wallet()).thenReturn(wallet)
        whenever(wallet.receiveAddress()).thenReturn(OWN_ADDRESS)
        whenever(wallet.balance()).thenReturn(1_000_000uL)
        doReturn(null, transfer, transfer).whenever(wallet).verifyPaymentProof(any(), any())

        assertNull(sut.verify(PAYER, PAYEE, PROOF))
        verify(wallet, never()).balance()
        repeat(2) { assertEquals("transfer", sut.verify(PAYER, PAYEE, PROOF)?.transferId) }

        assertEquals(1_000_000uL, repo.state.value.balance)
        verify(wallet, times(1)).balance()
    }

    @Test
    fun `a transfer proven just before a wipe reads no balance for the next wallet`() = test {
        val transfer = UsdtVerifiedPayment("id", "transfer", "0xaa", OWN_ADDRESS, 1_000_000uL, 9uL)
        val proven = CompletableDeferred<Unit>()
        val repo = UsdtRepo(service, mock<CacheStore>(), testDispatcher)
        whenever(service.wallet()).thenReturn(wallet)
        doSuspendableAnswer {
            proven.await()
            transfer
        }.whenever(wallet).verifyPaymentProof(any(), any())

        // Its own dispatcher lets the wipe begin as soon as the lock is free.
        val verified = async(StandardTestDispatcher(testScheduler)) {
            PaykitUsdtLiveRail(repo).verify(PAYER, PAYEE, PROOF)
        }
        runCurrent()
        val wipe = async { repo.wipe() }
        runCurrent()
        proven.complete(Unit)

        assertEquals("transfer", verified.await()?.transferId)
        wipe.await().getOrThrow()
        runCurrent()
        assertEquals(UsdtWalletState(), repo.state.value)
        verify(wallet, never()).balance()
    }

    @Test
    fun `a payment made is signed for the payer and the payee`() = test {
        val signed = UsdtPaymentProof(PROOF.chainId, PROOF.transactionHash, PROOF.receiptLogIndex, PROOF.signature)
        whenever(service.paymentProof("transfer", BINDING)).thenReturn(signed)

        assertEquals(PROOF, sut.proof("transfer", PAYER, PAYEE))
    }

    @Test
    fun `a server that limits the requests for a proof is asked again only after a minute`() = test {
        var now = DEADLINE
        val clock = object : Clock {
            override fun now() = now
        }
        val sut = PaykitUsdtLiveRail(UsdtRepo(service, mock<CacheStore>(), testDispatcher, clock))
        whenever(service.paymentProof("transfer", BINDING)).thenAnswer { throw UsdtException.RateLimited() }
        assertFailsWith<UsdtException.RateLimited> { sut.proof("transfer", PAYER, PAYEE) }

        now += 59.seconds
        assertFailsWith<UsdtException.RateLimited> { sut.proof("transfer", PAYER, PAYEE) }
        verify(service, times(1)).paymentProof(any(), any())

        now += 1.seconds
        assertFailsWith<UsdtException.RateLimited> { sut.proof("transfer", PAYER, PAYEE) }
        verify(service, times(2)).paymentProof(any(), any())
    }

    @Test
    fun `a wrong proof or a transfer not found proves nothing, and a chain out of reach can't tell`() = test {
        whenever(service.wallet()).thenReturn(wallet)
        doReturn(null).whenever(wallet).verifyPaymentProof(any(), any())
        assertNull(sut.verify(PAYER, PAYEE, PROOF))

        doThrow(UsdtException.InvalidPaymentProof()).whenever(wallet).verifyPaymentProof(any(), any())
        assertNull(sut.verify(PAYER, PAYEE, PROOF))

        doThrow(UsdtException.NetworkUnavailable()).whenever(wallet).verifyPaymentProof(any(), any())
        assertFailsWith<UsdtException.NetworkUnavailable> { sut.verify(PAYER, PAYEE, PROOF) }
    }
}
