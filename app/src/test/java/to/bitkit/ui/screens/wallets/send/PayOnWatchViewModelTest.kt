package to.bitkit.ui.screens.wallets.send

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.repositories.PayOnWatchResult
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PayOnWatchViewModelTest : BaseUnitTest() {
    private companion object {
        const val INVOICE = "lnbcrt10u1pexample"
    }

    private val repo = mock<WatchLinkRepo>()

    @Test
    fun `pay on watch is offered only while the paired watch is reachable`() = test {
        whenever { repo.isWatchReachable() }.thenReturn(false)
        val sut = PayOnWatchViewModel(repo)

        sut.refresh()
        assertFalse(sut.uiState.value.isAvailable)

        whenever { repo.isWatchReachable() }.thenReturn(true)
        sut.refresh()
        assertTrue(sut.uiState.value.isAvailable)
    }

    @Test
    fun `a tap shows each result line the handoff gives`() = test {
        whenever(repo.payOnWatch(INVOICE)).thenReturn(flowOf(PayOnWatchResult.Sent, PayOnWatchResult.Busy))
        val sut = PayOnWatchViewModel(repo)

        sut.onPayOnWatchClick(INVOICE)

        assertEquals(PayOnWatchResult.Busy, sut.uiState.value.result)
        assertFalse(sut.uiState.value.isSending)
    }

    @Test
    fun `a tap while a handoff is on its way hands nothing more over`() = test {
        whenever(repo.payOnWatch(INVOICE)).thenReturn(MutableSharedFlow())
        val sut = PayOnWatchViewModel(repo)

        sut.onPayOnWatchClick(INVOICE)
        sut.onPayOnWatchClick(INVOICE)

        assertTrue(sut.uiState.value.isSending)
        assertNull(sut.uiState.value.result)
        verify(repo, times(1)).payOnWatch(INVOICE)
    }
}
