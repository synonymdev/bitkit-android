package to.bitkit.onchain

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OnchainAddressWaitTest {
    private val ready = OnchainReadinessState()

    @Test
    fun `nothing holds an address back once all is known`() {
        assertEquals(OnchainAddressWait.NONE, ready.addressWait())
        assertEquals(OnchainAddressWait.NONE, ready.copy(isLastSyncFailed = true).addressWait())
    }

    @Test
    fun `an address waits for the first sync, the import, an owed sync and an owed scan`() {
        listOf(
            ready.copy(phase = OnchainWalletPhase.CatchingUp),
            ready.copy(syncedOnce = false),
            ready.copy(scanOwed = true, importOwed = true),
            ready.copy(syncOwed = true),
            ready.copy(scanOwed = true),
        ).forEach {
            assertEquals(OnchainAddressWait.LOADING, it.addressWait(), "$it")
            assertEquals(OnchainAddressWait.FAILED, it.copy(isLastSyncFailed = true).addressWait(), "$it")
        }
    }

    @Test
    fun `an import that is still owed after the scan holds no address back`() {
        assertEquals(OnchainAddressWait.NONE, ready.copy(importOwed = true).addressWait())
        assertEquals(OnchainAddressWait.LOADING, ready.copy(importOwed = true, syncOwed = true).addressWait())
    }

    @Test
    fun `an account that hands out before its scan waits for the first sync, the import and an owed sync only`() {
        val early = ready.copy(scanOwed = true, handsOutBeforeScan = true)
        listOf(early, early.copy(isScanRunning = true), early.copy(isLastScanFailed = true)).forEach {
            assertEquals(OnchainAddressWait.NONE, it.addressWait(), "$it")
        }
        listOf(
            early.copy(phase = OnchainWalletPhase.CatchingUp),
            early.copy(syncedOnce = false),
            early.copy(importOwed = true),
            early.copy(syncOwed = true),
        ).forEach { assertEquals(OnchainAddressWait.LOADING, it.addressWait(), "$it") }
    }

    @Test
    fun `a failed scan is an error until the next one runs`() {
        val failed = ready.copy(scanOwed = true, isLastScanFailed = true)

        assertEquals(OnchainAddressWait.FAILED, failed.addressWait())
        assertEquals(OnchainAddressWait.LOADING, failed.copy(isScanRunning = true).addressWait())
    }

    @Test
    fun `without a network the address waits for that, unless nothing holds it back or a scan still runs`() {
        val offline = ready.copy(isOffline = true)

        assertEquals(OnchainAddressWait.NONE, offline.addressWait())
        val waiting = offline.copy(phase = OnchainWalletPhase.CatchingUp, scanOwed = true)
        assertEquals(OnchainAddressWait.OFFLINE, waiting.addressWait())
        assertEquals(OnchainAddressWait.LOADING, waiting.copy(isScanRunning = true).addressWait())
        assertEquals(OnchainAddressWait.LOADING, waiting.copy(isOffline = false).addressWait())
    }

    @Test
    fun `a wallet that did not open is an error`() {
        val closed = OnchainWalletPhase.Unavailable(OnchainUnavailableCause.OTHER)
        assertEquals(OnchainAddressWait.FAILED, ready.copy(phase = closed).addressWait())
    }

    @Test
    fun `an address that is missing alone is told from any other error, and one that will come from one that fails`() {
        val owed = IllegalStateException(OnchainWalletScanOwed())
        val alone = listOf(OnchainWalletNotOpen(), OnchainReservedIndexesUnreadable(IllegalStateException()))

        (alone + owed).forEach { assertTrue(it.isOnlyOnchainAddressMissing(), "$it") }
        assertFalse(IllegalStateException("other").isOnlyOnchainAddressMissing())
        assertTrue(owed.isOnchainScanOwed())
        alone.forEach { assertFalse(it.isOnchainScanOwed(), "$it") }
    }
}
