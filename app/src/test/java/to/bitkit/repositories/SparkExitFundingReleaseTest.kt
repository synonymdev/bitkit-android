package to.bitkit.repositories

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SparkExitFundingReleaseTest {
    companion object {
        private const val EXIT_FUNDING_ADDRESS = "bcrt1qexitfunding"
    }

    @Test
    fun `Spark exit funding is paid again only while the exit asks or waits for this payment`() {
        val attempt = exitFundingAttempt()
        val asking = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)),
            emptyList()
        )
        val arrived = EsploraUtxo("f1".repeat(32), 0u, 6_000uL, EsploraTxStatus(confirmed = false))
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, asking, emptyList()))
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(arrived)), "Another wallet covered it")
        val partial = arrived.copy(value = 1_000uL)
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(partial)), "It still asks for the rest")
        val own = arrived.copy(txid = assertNotNull(attempt.txid))
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(own)), "Its own coin covers it: a bump")
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(own, arrived)), "Others alone cover it")
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, asking, null))
        val funded = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.Running, fundingTxid = "f1".repeat(32)),
            emptyList(),
        )
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, funded, emptyList()))
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt.copy(address = "bcrt1qordinary"), funded, null))
        val awaiting = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)).copy(fundingPaymentTxid = attempt.txid),
            emptyList(),
        )
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, awaiting, emptyList()))
        assertTrue(SparkExitFundingRelease.mayPayAgain(attempt, awaiting, listOf(partial)), "It waits for this payment")
        assertFalse(
            SparkExitFundingRelease.mayPayAgain(attempt, awaiting, listOf(arrived)),
            "Another wallet covered it",
        )
        val otherPayment = SparkExitFundingRelease.Exit(
            exitRecord(SparkExitRecord.Phase.AwaitingFunding(5_000uL)).copy(fundingPaymentTxid = "f2".repeat(32)),
            emptyList(),
        )
        assertFalse(
            SparkExitFundingRelease.mayPayAgain(attempt, otherPayment, emptyList()),
            "It waits for another payment",
        )
        val dust = own.copy(value = 100uL)
        assertFalse(
            SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(dust, arrived)),
            "Others alone cover it",
        )
        val confirmed = own.copy(status = EsploraTxStatus(confirmed = true))
        assertFalse(SparkExitFundingRelease.mayPayAgain(attempt, asking, listOf(confirmed)), "Its own coin confirmed")
    }

    private fun exitFundingAttempt(txid: String = "ab".repeat(32)) = OnchainSendAttempt(
        walletId = "wallet0",
        attemptId = "attempt-1",
        requestId = null,
        orderId = null,
        address = EXIT_FUNDING_ADDRESS,
        amountSats = 1_000uL,
        isMaxAmount = false,
        feeRateSatsPerVByte = 1uL,
        isTransfer = false,
        channelId = null,
        tags = emptyList(),
        evidence = OnchainSendEvidence.Unknown,
        txid = txid,
        originalInputs = listOf(OnchainSendInput("11".repeat(32), 0u)),
        candidateTxids = listOf(txid),
    )

    private fun exitRecord(phase: SparkExitRecord.Phase, fundingTxid: String? = null) =
        SparkExitFixtures.record(phase).copy(
            funding = listOf(
                SparkExitRecord.Funding(
                    index = 0u,
                    address = EXIT_FUNDING_ADDRESS,
                    pubkey = "02",
                    txid = fundingTxid,
                    vout = fundingTxid?.let { 0u },
                    valueSats = fundingTxid?.let { 5_000uL },
                )
            ),
            expectedSats = 1_000uL,
        )
}
