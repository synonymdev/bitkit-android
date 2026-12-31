package to.bitkit.onchain

import android.content.Context
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.R
import to.bitkit.repositories.OnchainSendNotDispatchedError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OnchainWaitTest {
    private val ready = OnchainReadinessState()
    private val owed = OnchainSendNotDispatchedError(OnchainWalletScanOwed())
    private val context = mock<Context> {
        on { getString(R.string.wallet__onchain_catching_up) } doReturn "Safe."
        on { getString(R.string.wallet__onchain_keep_open) } doReturn "Keep open."
        on { getString(R.string.wallet__onchain_unavailable) } doReturn "Restart."
        on { getString(R.string.wallet__onchain_unavailable_storage) } doReturn "Free up storage."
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
    fun `savings that sync are the reason`() {
        val wait = ready.copy(phase = OnchainWalletPhase.CatchingUp, isScanRunning = true).waitAfter(owed)

        assertEquals(OnchainWait.CATCHING_UP, wait)
        assertEquals("Safe.\nKeep open.", context.refusalText("No funds", wait))
    }

    @Test
    fun `a wallet that was not opened yet refuses sends, shows the saved balance and no mark`() {
        val opening = OnchainReadinessState.NOT_OPENED

        assertFalse(opening.canSend)
        assertFalse(opening.syncedOnce)
        assertTrue(opening.showsSavedBalance)
        assertFalse(opening.isCatchingUp)
        assertFalse(opening.isSyncing)
        assertFalse(opening.isFirstSyncOver)
        // Nor does what an earlier session left end the wait
        assertFalse(opening.copy(syncedOnce = true).isFirstSyncOver)
        assertFalse(opening.copy(isLastSyncFailed = true).isFirstSyncOver)
        assertFalse(opening.isHistoryComplete)
        assertEquals(OnchainWait.CATCHING_UP, opening.waitAfter())
        assertEquals(OnchainAddressWait.LOADING, opening.addressWait())
    }

    @Test
    fun `the history is complete only for an open wallet that synced and owes nothing`() {
        assertTrue(ready.isHistoryComplete)
        listOf(
            ready.copy(phase = OnchainWalletPhase.Opening),
            ready.copy(phase = OnchainWalletPhase.CatchingUp),
            ready.copy(phase = OnchainWalletPhase.Unavailable(OnchainUnavailableCause.OTHER)),
            ready.copy(syncedOnce = false),
            ready.copy(scanOwed = true),
            ready.copy(scanOwed = true, importOwed = true),
        ).forEach { assertFalse(it.isHistoryComplete, "$it") }
        // Its server may never answer, and the scan found what it would have told
        assertTrue(ready.copy(importOwed = true).isHistoryComplete)
    }

    @Test
    fun `a refused address while sends work says nothing of sends`() {
        listOf(ready.copy(scanOwed = true), ready.copy(isScanRunning = true)).forEach {
            val wait = it.waitAfter(owed)

            assertEquals(OnchainWait.ADDRESS_OWED, wait)
            assertEquals("Keep open.", context.refusalText("No address", wait))
        }
    }

    @Test
    fun `savings that did not open are the reason, and asking for them opens them again`() = runTest {
        fun closed(cause: OnchainUnavailableCause) = ready.copy(phase = OnchainWalletPhase.Unavailable(cause))
        val other = closed(OnchainUnavailableCause.OTHER).waitAfter()
        val storage = closed(OnchainUnavailableCause.STORAGE).waitAfter(owed)
        val byError = ready.waitAfter(OnchainSendNotDispatchedError(OnchainWalletNotOpen()))

        assertEquals("Restart.", context.refusalText("No funds", other))
        assertEquals("Free up storage.", context.refusalText("No funds", storage))
        assertEquals(OnchainWait.UNAVAILABLE, byError)
        listOf(other, storage).forEach {
            assertTrue(checkNotNull(it).isReason)
            assertFalse(it.asksToKeepOpen)
        }

        val readiness = OnchainReadiness()
        var requests = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            readiness.openRequests.collect { requests++ }
        }
        readiness.waitForUser()
        readiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }
        readiness.waitForUser()
        assertEquals(0, requests)
        readiness.update { closed(OnchainUnavailableCause.OTHER) }
        readiness.waitForUser()
        assertEquals(1, requests)
    }
}
