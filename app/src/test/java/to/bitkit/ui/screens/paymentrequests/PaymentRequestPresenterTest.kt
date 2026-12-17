package to.bitkit.ui.screens.paymentrequests

import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.junit.Test
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PaymentRequestPresenterTest : BaseUnitTest() {
    private val requests = mock<PaykitWalletRequests>()

    @Test
    fun `a reset while a check reads the requests presents nothing of the old wallet`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val read = CompletableDeferred<List<PaykitIncomingRequest>>()
        whenever(requests.incomingRequests()).doSuspendableAnswer { read.await() }
        val sut = PaymentRequestPresenter(requests)
        val shown = mutableListOf<PaykitIncomingRequest>()
        val check = launch { sut.presentNext({ true }) { shown += it } }
        testScheduler.runCurrent()

        sut.reset()
        read.complete(listOf(payable()))
        check.join()

        assertTrue(shown.isEmpty())
        assertEquals(0, sut.payableCount.value)
    }

    @Test
    fun `a check asked while one reads waits for it, then reads again and presents what arrived`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val firstRead = CompletableDeferred<List<PaykitIncomingRequest>>()
        var reads = 0
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (++reads == 1) firstRead.await() else listOf(payable())
        }
        val sut = PaymentRequestPresenter(requests)
        val shown = mutableListOf<PaykitIncomingRequest>()
        val first = launch { sut.presentNext({ true }) { shown += it } }
        testScheduler.runCurrent()

        val second = launch { sut.presentNext({ true }) { shown += it } }
        testScheduler.runCurrent()
        firstRead.complete(emptyList())
        first.join()
        second.join()

        assertEquals(2, reads)
        assertEquals(listOf(payable().key), shown.map { it.key })
    }

    @Test
    fun `a count refresh updates the payable count and presents nothing, leaving the request for later`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        val sut = PaymentRequestPresenter(requests)
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.refreshCount()

        assertEquals(1, sut.payableCount.value)
        sut.presentNext({ true }) { shown += it }
        assertEquals(listOf(payable().key), shown.map { it.key })
    }

    private fun payable() = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { 1 }),
        payee = "pubky",
        amount = Amount("btc", "0.0001"),
        note = "",
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
    )
}
