package to.bitkit.onchain

import org.junit.Test
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.NodeStatus
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.TransactionDetails
import org.lightningdevkit.ldknode.TxInput
import org.lightningdevkit.ldknode.TxOutput
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.services.LightningService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull
import com.synonym.bitkitcore.TransactionDetails as CoreTransactionDetails
import com.synonym.bitkitcore.TxInput as CoreTxInput
import com.synonym.bitkitcore.TxOutput as CoreTxOutput

class LdkOnchainReaderTest : BaseUnitTest() {
    private val lightningService = mock<LightningService>()
    private val sut = LdkOnchainReader(lightningService)

    @Test
    fun `a reading takes the on-chain and the Lightning numbers from one look at the node`() = test {
        val node = BalanceDetails(
            totalOnchainBalanceSats = 120_000uL,
            spendableOnchainBalanceSats = 95_000uL,
            totalAnchorChannelsReserveSats = 25_000uL,
            totalLightningBalanceSats = 7_000uL,
            lightningBalances = emptyList(),
            pendingBalancesFromChannelClosures = emptyList(),
        )
        whenever(lightningService.balances).thenReturn(node)

        assertEquals(OnchainBalanceReading(node, OnchainBalance(120_000uL, 95_000uL)), sut.balanceReading())
        verify(lightningService, times(1)).balances
    }

    @Test
    fun `nothing is read without a node`() = test {
        assertEquals(OnchainBalanceReading(node = null, onchain = null), sut.balanceReading())
        assertNull(sut.lastSyncTime(null))
        assertNull(sut.walletTxids())
        assertNull(sut.confirmationHeights(listOf("aa")))
        assertNull(sut.transactionDetails("aa", 0))
    }

    @Test
    fun `the last sync time is that of the node's on-chain wallet`() {
        val status = mock<NodeStatus> {
            on { latestOnchainWalletSyncTimestamp } doReturn 5uL
            on { latestLightningWalletSyncTimestamp } doReturn 9uL
        }

        assertEquals(5uL, sut.lastSyncTime(status))
        verifyNoInteractions(lightningService)
    }

    @Test
    fun `the wallet's transactions are its on-chain payments in lower case`() = test {
        whenever(lightningService.listPayments()).thenReturn(
            listOf(
                payment(PaymentKind.Onchain("AABB", ConfirmationStatus.Unconfirmed)),
                payment(PaymentKind.Bolt11("cc", null, null, null, null)),
                payment(PaymentKind.Onchain("dd", ConfirmationStatus.Confirmed("hash", 100u, 0uL))),
            ),
        )

        assertEquals(setOf("aabb", "dd"), sut.walletTxids())
    }

    @Test
    fun `the heights of many transactions come from one list, without what is not in it`() = test {
        whenever(lightningService.listPayments()).thenReturn(
            listOf(
                payment(PaymentKind.Onchain("AABB", ConfirmationStatus.Unconfirmed)),
                payment(PaymentKind.Bolt11("cc", null, null, null, null)),
                payment(PaymentKind.Onchain("dd", ConfirmationStatus.Confirmed("hash", 100u, 0uL))),
            ),
        )

        assertEquals(mapOf("aabb" to 0u, "DD" to 100u), sut.confirmationHeights(listOf("aabb", "DD", "cc", "ee")))
        verify(lightningService, times(1)).listPayments()
    }

    @Test
    fun `transaction details of the asked wallet keep every field`() = test {
        val details = TransactionDetails(
            amountSats = -1_500L,
            inputs = listOf(TxInput("parent", 3u, "sig", listOf("witness"), 7u)),
            outputs = listOf(TxOutput("0014", "v0_p2wpkh", "address", 1_000L, 1u)),
        )
        whenever(lightningService.getTransactionDetails("aa", 7)).thenReturn(details)

        val expected = CoreTransactionDetails(
            walletId = "wallet0",
            txId = "aa",
            amountSats = -1_500L,
            inputs = listOf(CoreTxInput("parent", 3u, "sig", listOf("witness"), 7u)),
            outputs = listOf(CoreTxOutput("0014", "v0_p2wpkh", "address", 1_000L, 1u)),
        )
        assertEquals(expected, sut.transactionDetails("aa", 7))
        assertNull(sut.transactionDetails("aa", 0))
    }

    private fun payment(kind: PaymentKind) = PaymentDetails(
        id = "id",
        kind = kind,
        amountMsat = null,
        feePaidMsat = null,
        direction = PaymentDirection.INBOUND,
        status = PaymentStatus.SUCCEEDED,
        latestUpdateTimestamp = 0uL,
    )
}
