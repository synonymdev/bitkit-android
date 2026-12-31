package to.bitkit.onchain

import org.junit.Test
import org.lightningdevkit.ldknode.BalanceDetails
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.services.LightningService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the app reads of the on-chain wallet of bitkit-core. */
class CoreOnchainReaderTest : BaseUnitTest() {
    private val wallet = mock<OnchainWalletService>()
    private val lightningService = mock<LightningService>()
    private val sut = CoreOnchainReader(wallet, lightningService)

    @Test
    fun `heights and the tip are read with a stopped node, whatever case a txid has`() = test {
        whenever(wallet.listedHeights()).thenReturn(mapOf("ab" to 120u, "cd" to 0u))
        whenever(wallet.tipHeight()).thenReturn(125u)
        whenever(lightningService.balances).thenReturn(null)

        // As asked for; 0 is unconfirmed, and one the wallet does not list is left out
        assertEquals(mapOf("AB" to 120u, "cd" to 0u), sut.confirmationHeights(listOf("AB", "cd", "ef")))
        assertEquals(125u, sut.tipHeight())
        assertEquals(setOf("ab", "cd"), sut.walletTxids())
    }

    @Test
    fun `each balance is told without the other`() = test {
        val savings = OnchainBalance(totalSats = 5uL, spendableSats = 4uL)
        whenever(wallet.balance()).thenReturn(savings)
        assertEquals(OnchainBalanceReading(node = null, onchain = savings), sut.balanceReading())

        val node = mock<BalanceDetails>()
        whenever(lightningService.balances).thenReturn(node)
        whenever(wallet.balance()).doSuspendableAnswer { throw OnchainWalletNotOpen() }
        assertEquals(OnchainBalanceReading(node = node, onchain = null), sut.balanceReading())
    }

    @Test
    fun `a wallet that is closed or fails is unknown and never empty`() = test {
        var failure: Exception = OnchainWalletNotOpen()
        whenever(wallet.listedHeights()).doSuspendableAnswer { throw failure }
        whenever(wallet.tipHeight()).doSuspendableAnswer { throw failure }
        for (next in listOf(failure, IllegalStateException("store busy"))) {
            failure = next

            assertNull(sut.confirmationHeights(listOf("ab")))
            assertNull(sut.walletTxids())
            assertNull(sut.tipHeight())
        }
    }
}
