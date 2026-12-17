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
import to.bitkit.services.paykit.PaykitWalletClosedError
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
    fun `only the first change that finds the wallet open presents, and a reset doesn't arm it again`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        var incoming: List<PaykitIncomingRequest>? = null
        whenever(requests.incomingRequests()).thenAnswer { incoming ?: throw PaykitWalletClosedError() }
        val sut = PaymentRequestPresenter(requests)
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.onChange({ true }) { shown += it }
        assertTrue(shown.isEmpty())

        incoming = listOf(payable())
        sut.onChange({ true }) { shown += it }
        assertEquals(listOf(payable().key), shown.map { it.key })

        incoming = listOf(payable(2))
        sut.onChange({ true }) { shown += it }
        assertEquals(1, shown.size)
        assertEquals(1, sut.payableCount.value)

        sut.reset()
        sut.onChange({ true }) { shown += it }
        assertEquals(1, shown.size)
        sut.presentNext({ true }) { shown += it }
        assertEquals(listOf(payable().key, payable(2).key), shown.map { it.key })
    }

    private fun payable(seed: Int = 1) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { seed.toByte() }),
        payee = "pubky",
        amount = Amount("btc", "0.0001"),
        note = "",
        expiresAtMs = null,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
    )
}
