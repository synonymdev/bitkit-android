package to.bitkit.onchain

import android.content.Context
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.R
import to.bitkit.repositories.OnchainSendNotDispatchedError
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OnchainWaitTest {
    private val ready = OnchainReadinessState()
    private val context = mock<Context> {
        on { getString(R.string.wallet__onchain_catching_up) } doReturn "Safe."
        on { getString(R.string.wallet__onchain_keep_open) } doReturn "Keep open."
    }

    @Test
    fun `a wallet that is up to date adds nothing to a refusal`() {
        val wait = ready.copy(scanOwed = true).waitAfter(IllegalStateException())

        assertNull(wait)
        assertEquals("No funds", context.refusalText("No funds", wait))
    }

    @Test
    fun `a running scan is told under the reason`() {
        val wait = ready.copy(isScanRunning = true).waitAfter(IllegalStateException())

        assertEquals(OnchainWait.SCANNING, wait)
        assertEquals("No funds\nKeep open.", context.refusalText("No funds", wait))
    }

    @Test
    fun `savings that sync are the reason, whether the state or the error says so`() {
        val byState = ready.copy(phase = OnchainWalletPhase.CatchingUp, isScanRunning = true).waitAfter()
        val byError = ready.waitAfter(OnchainSendNotDispatchedError(OnchainWalletScanOwed()))

        assertEquals(OnchainWait.CATCHING_UP, byState)
        assertEquals(OnchainWait.CATCHING_UP, byError)
        assertEquals("Safe.\nKeep open.", context.refusalText("No funds", byState))
    }
}
