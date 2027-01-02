package to.bitkit.services.paykit

import org.junit.Test
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.SpendableUtxo
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.repositories.LightningRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PaykitSavingsFeeTest : BaseUnitTest() {
    private val coin = SpendableUtxo(OutPoint("aa".repeat(32), 0u), 9_000uL)
    private val lightningRepo = mock<LightningRepo>()

    @Test
    fun `a quote names its coins also for a user who picks coins by hand`() = test {
        whenever(lightningRepo.determineUtxosToSpend(any(), any())).thenReturn(null)
        whenever(lightningRepo.selectUtxosWithAlgorithm(any(), any(), any(), anyOrNull()))
            .thenReturn(Result.success(listOf(coin)))
        whenever(lightningRepo.calculateTotalFeeAtRate(eq("payee"), eq(4_000uL), eq(1uL), eq(listOf(coin))))
            .thenReturn(Result.success(153uL))

        assertEquals(
            PaykitSavingsFee.Quote(153uL, listOf(coin.outpoint)),
            PaykitSavingsFee.quote(lightningRepo, sats = 4_000uL, satsPerVbyte = 1uL, address = "payee"),
        )
    }

    @Test
    fun `a wallet that can't list its coins can't tell what a reviewed payment costs`() = test {
        val plan = PaykitPaymentPlan(
            PaykitMethodAttempt.Rail.ONCHAIN,
            amountSats = 4_000uL,
            satsPerVbyte = 1u,
            savingsFeeCapSats = 153uL,
            coins = listOf(coin.outpoint),
        )
        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.failure(IllegalStateException("stopped")))

        assertNull(PaykitSavingsFee.requote(lightningRepo, plan, address = "payee"))
    }
}
