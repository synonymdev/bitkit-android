package to.bitkit.onchain

import org.junit.Test
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the app reads of the on-chain wallet of bitkit-core. */
class CoreOnchainReaderTest : BaseUnitTest() {
    private val wallet = mock<OnchainWalletService>()
    private val sut = CoreOnchainReader(wallet)

    @Test
    fun `heights and the tip are read, whatever case a txid has`() = test {
        whenever(wallet.listedHeights()).thenReturn(mapOf("ab" to 120u, "cd" to 0u))
        whenever(wallet.tipHeight()).thenReturn(125u)

        // As asked for; 0 is unconfirmed, and one the wallet does not list is left out
        assertEquals(mapOf("AB" to 120u, "cd" to 0u), sut.confirmationHeights(listOf("AB", "cd", "ef")))
        assertEquals(125u, sut.tipHeight())
    }

    @Test
    fun `the balance is the wallet's`() = test {
        val savings = OnchainBalance(totalSats = 5uL, spendableSats = 4uL)
        whenever(wallet.balance()).thenReturn(savings)

        assertEquals(savings, sut.balance())
    }

    @Test
    fun `a wallet that is closed or fails is unknown and never empty`() = test {
        var failure: Exception = OnchainWalletNotOpen()
        whenever(wallet.listedHeights()).doSuspendableAnswer { throw failure }
        whenever(wallet.balance()).doSuspendableAnswer { throw failure }
        whenever(wallet.tipHeight()).doSuspendableAnswer { throw failure }
        for (next in listOf(failure, IllegalStateException("store busy"))) {
            failure = next

            assertNull(sut.confirmationHeights(listOf("ab")))
            assertNull(sut.balance())
            assertNull(sut.tipHeight())
        }
    }
}
