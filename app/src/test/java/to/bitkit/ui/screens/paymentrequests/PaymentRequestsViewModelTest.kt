package to.bitkit.ui.screens.paymentrequests

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitPaymentChecks
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentRequestsViewModelTest : BaseUnitTest(StandardTestDispatcher()) {
    private val requests = mock<PaykitWalletRequests>()
    private val checks = mock<PaykitPaymentChecks>()
    private val pubkyRepo = mock<PubkyRepo>()

    @Test
    fun `a change during the first load reloads and shows what the reload read`() = test {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        whenever(requests.changes).thenReturn(changes)
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(checks.all()).thenReturn(emptyList())
        val firstRead = CompletableDeferred<Unit>()
        var reads = 0
        whenever(requests.sentRequests()).doSuspendableAnswer {
            if (++reads == 1) firstRead.await()
            if (reads == 1) emptyList() else listOf(SENT)
        }
        whenever(requests.incomingRequests()).thenReturn(emptyList())
        val sut = PaymentRequestsViewModel(testDispatcher, requests, checks, pubkyRepo)
        runCurrent()

        changes.emit(Unit)
        runCurrent()
        firstRead.complete(Unit)
        advanceUntilIdle()

        assertTrue(reads >= 2)
        assertEquals(listOf(SENT), sut.uiState.value.sent)
    }

    private companion object {
        val SENT = PaykitSentRequest("id", "pubkypayer", 1uL, "", 0L)
    }
}
