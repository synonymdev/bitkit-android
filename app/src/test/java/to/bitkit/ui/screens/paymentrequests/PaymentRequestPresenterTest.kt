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
