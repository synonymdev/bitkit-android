package to.bitkit.repositories

import breez_sdk_spark.CooperativeRecoveryError
import breez_sdk_spark.CooperativeRecoveryFailure
import breez_sdk_spark.CpfpFundingStrategy
import breez_sdk_spark.ExitTransactionStatus
import breez_sdk_spark.PerBranchFunding
import breez_sdk_spark.RecoveryFunding
import breez_sdk_spark.RecoveryTxKind
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.lightningdevkit.ldknode.Network
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.models.FeeRate
import to.bitkit.utils.SignedTransactionId
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SparkExitFundingTest {
    @Test
    fun `quote splits what arrives from what it costs`() {
        val quote = SparkExitQuote(SparkExitFixtures.prepared(funding = 20_000uL))

        assertEquals(100_000uL, quote.exitSats)
        assertEquals(9_000uL, quote.networkFeeSats)
        assertEquals(91_000uL, quote.receiveSats)
        assertEquals(20_000uL, quote.fundingSats)
        assertEquals(111_000uL, quote.incomingSats)
        assertEquals(listOf("leaf-1"), quote.leafIds)
        assertTrue(quote.isWorthExiting)
    }

    @Test
    fun `quote is not worth exiting when fees reach the value or nothing is left`() {
        val expensive = SparkExitQuote(SparkExitFixtures.prepared(totalFeeSats = 100_000uL))

        assertFalse(expensive.isWorthExiting)
        assertEquals(0uL, expensive.receiveSats)
        assertFalse(SparkExitQuote(SparkExitFixtures.prepared(leaves = emptyList())).isWorthExiting)
    }

    @Test
    fun `a started savings payment whose txid was never kept holds the ask and the offer to pay again`() {
        val started = SparkExitFixtures.record().copy(
            savingsRefusal = SparkExitRecord.SavingsRefusal(20_000uL, 650uL),
            savingsSendStarted = SparkExitRecord.SavingsSendStarted(SparkExitFixtures.FUNDING_ADDRESS, 990u, null),
        )
        val partial = listOf(EsploraUtxo("e1".repeat(32), 0u, 5_000uL, EsploraTxStatus(false)))

        assertTrue(started.isAwaitingOwnPayment)
        assertIs<SparkExitFundingState.Paid>(SparkExitMath.fundingState(started, emptyList()))
        // It may pay the rest of another wallet's partial payment.
        assertIs<SparkExitFundingState.Paid>(SparkExitMath.fundingState(started, partial))
        assertNull(SparkExitMath.savingsRefusal(started, funding = null, hasSavingsSend = false))
        assertFalse(SparkExitAlerts.isAwaitingFirstFunding(started), "no reminder to fund it")

        val expired = started.withSavingsSendLooked(990u + SparkExitRecord.OWN_PAYMENT_TIMEOUT_BLOCKS)
        assertNull(expired.savingsSendStarted)
        assertIs<SparkExitFundingState.Ask>(SparkExitMath.fundingState(expired, emptyList()))
        assertEquals(started.savingsRefusal, SparkExitMath.savingsRefusal(expired, null, hasSavingsSend = false))
    }

    @Test
    fun `cooperative only quote needs no funding`() {
        assertEquals(0uL, SparkExitQuote(SparkExitFixtures.prepared(funding = null)).fundingSats)
    }

    @Test
    fun `shortfall counts what the funding address already holds`() {
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.NeedsFunding(23_000uL)).copy(
            funding = listOf(
                SparkExitRecord.Funding(0u, SparkExitFixtures.FUNDING_ADDRESS, "02ab", "f0", 1u, 20_000uL)
            ),
        )

        assertEquals(20_000uL, record.fundedSats)
        assertEquals(3_000uL, record.fundingShortfallSats)
        assertNull(record.copy(phase = SparkExitRecord.Phase.NeedsFunding(20_000uL)).fundingShortfallSats)
        assertNull(record.copy(phase = SparkExitRecord.Phase.Running).fundingShortfallSats)
    }

    @Test
    fun `needed funding counts what the funding address still holds`() {
        // The headless regtest run: 9,035 held, the SDK wants 9,085 in all.
        assertEquals(9_085uL, SparkExitMath.neededFunding(9_085uL, fundedSats = 9_035uL, held = 9_035uL))
        // A Redo: a 20,000 input lives on as 13,000 of change, and the rebuild needs 15,000.
        assertEquals(22_000uL, SparkExitMath.neededFunding(15_000uL, fundedSats = 20_000uL, held = 13_000uL))
        assertEquals(20_001uL, SparkExitMath.neededFunding(12_000uL, fundedSats = 20_000uL, held = 13_000uL))
        assertEquals(20_000uL, SparkExitMath.neededFunding(15_000uL, fundedSats = 20_000uL, held = null))
    }

    @Test
    fun `a top up adds the input fee of each coin beyond the ones the sdk sized it on`() {
        val inputFee = SparkExitMath.inputFeeSats(2uL)
        assertEquals(136uL, inputFee)
        // The qa-03 run at 2 sat/vB: 9,035 held, the SDK wants 9,085, and the coin that pays the 50 adds its own input.
        assertEquals(9_221uL, SparkExitMath.neededFunding(9_085uL, fundedSats = 9_035uL, held = 9_035uL, inputFee))
        assertEquals(15_136uL, SparkExitMath.neededFunding(15_000uL, fundedSats = 0uL, held = null, inputFee))
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.NeedsFunding(9_221uL)).copy(
            funding = listOf(
                SparkExitRecord.Funding(0u, SparkExitFixtures.FUNDING_ADDRESS, "02ab", "f0", 1u, 9_035uL)
            ),
        )
        assertEquals(SparkExitFundingState.Ask(294uL, 0uL, 186uL), SparkExitMath.fundingState(record, emptyList()))
        // Two coins of 1,000 cover a 1,999 shortfall only with the second coin's input fee on top.
        val coins = listOf(SparkExitFixtures.utxo("a", value = 1_000uL), SparkExitFixtures.utxo("b", value = 1_000uL))
        assertNull(SparkExitMath.fundingTopUp(coins, requiredSats = 1_999uL, inputFeeSats = inputFee))
        assertEquals(2, SparkExitMath.fundingTopUp(coins, requiredSats = 1_864uL, inputFeeSats = inputFee)?.size)
    }

    @Test
    fun `the countdown follows the longest path of timelocks and blocks left`() {
        val transactions = listOf(
            SparkExitFixtures.tx("n1", status = ExitTransactionStatus.Confirmed(990u)),
            SparkExitFixtures.tx("n2", dependsOn = listOf("n1")),
            SparkExitFixtures.tx(
                "r1",
                kind = RecoveryTxKind.REFUND,
                dependsOn = listOf("n2"),
                status = ExitTransactionStatus.WaitingForDependencies,
                csv = 100u,
            ),
            SparkExitFixtures.tx(
                "r2",
                kind = RecoveryTxKind.REFUND,
                dependsOn = listOf("n1"),
                status = ExitTransactionStatus.WaitingForTimelock(1_050u),
            ),
            SparkExitFixtures.tx("s", kind = RecoveryTxKind.SWEEP, dependsOn = listOf("r1", "r2")),
        )

        // n2 (1) then r1 (100 + 1) then the sweep (1); r2's path is shorter.
        assertEquals(103u, SparkExitMath.blocksToFinish(transactions, tip = 1_000u))
        assertEquals(1_103u, SparkExitMath.claimableAtHeight(SparkExitFixtures.recovery(transactions), tip = 1_000u))
        // n2 confirmed: one block less, not a jump.
        val moved = transactions.map {
            if (it.txid == "n2") it.copy(status = ExitTransactionStatus.Confirmed(1_001u)) else it
        }
        assertEquals(1_103u, SparkExitMath.claimableAtHeight(SparkExitFixtures.recovery(moved), tip = 1_001u))
        assertNull(SparkExitMath.blocksToFinish(listOf(transactions.first()), tip = 1_000u))
    }

    @Test
    fun `what reached savings is what the sweep and cooperative steps of every generation pay the destination`() {
        val address = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        val destination = AddressScript.of(address)
        val other = AddressScript.of("bcrt1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqc8gma6")
        fun paying(vararg outputs: Pair<Long, ByteArray>): String {
            fun le(
                value: Long,
                size: Int
            ) = (0 until size).joinToString("") { "%02x".format((value shr (8 * it)) and 0xff) }
            val body = outputs.joinToString("") { (value, script) ->
                le(value, 8) + "%02x".format(script.size) + script.toHexString()
            }
            return "02000000" + "01" + "11".repeat(32) + le(0, 4) + "00" + "ffffffff" +
                "%02x".format(outputs.size) + body + le(0, 4)
        }
        val cooperative = SparkExitFixtures.tx(
            "c",
            kind = RecoveryTxKind.COOPERATIVE,
            status = ExitTransactionStatus.Confirmed(900u),
        ).copy(txHex = paying(5_000L to destination, 700L to other))
        val first = SparkExitFixtures.recovery(
            listOf(
                cooperative,
                SparkExitFixtures.tx("n", kind = RecoveryTxKind.NODE).copy(txHex = paying(1_000L to destination)),
            ),
        )
        // A Redo after the cooperative leaf landed: the new generation no longer lists it.
        val rebuilt = SparkExitFixtures.recovery(
            listOf(SparkExitFixtures.tx("s", kind = RecoveryTxKind.SWEEP).copy(txHex = paying(90_000L to destination))),
        )
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.Running).copy(destination = address)
            .adopt(first, 1L)
            .adopt(rebuilt, 2L)

        assertEquals(mapOf("c" to 5_000uL), record.earlierReceivedSats)
        assertEquals(95_000uL, SparkExitMath.receivedSats(record))
        // Listed again, it counts once.
        val relisted = SparkExitFixtures.recovery(listOf(cooperative) + rebuilt.transactions)
        assertEquals(95_000uL, SparkExitMath.receivedSats(record.copy(recovery = relisted)))
    }

    @Test
    fun `the funding the sweep returns counts as fees, not spending balance`() {
        val address = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        val destination = AddressScript.of(address)
        val unspent = "aa".repeat(32)
        val refund = "bb".repeat(32)
        val child = rawTx(listOf(unspent to 0), listOf(3_000L to byteArrayOf()))
        val childTxid = SignedTransactionId.fromHex(child)
        val sweep = SparkExitFixtures.tx("s", kind = RecoveryTxKind.SWEEP).copy(
            txHex = rawTx(listOf(refund to 0, unspent to 1, childTxid to 0), listOf(96_500L to destination)),
        )
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.Done).copy(
            destination = address,
            funding = listOf(
                SparkExitRecord.Funding(0u, SparkExitFixtures.FUNDING_ADDRESS, "02ab", unspent, 1u, 4_000uL)
            ),
            recovery = SparkExitFixtures.recovery(listOf(SparkExitFixtures.tx("n", cpfp = child), sweep)),
            earlierReceivedSats = mapOf("c" to 5_000uL),
            sweptLeftover = listOf(SparkExitRecord.SweptLeftover("l", 1_000uL)),
        )

        // The unspent funding UTXO and the CPFP child's change; the refund's output is the exited value.
        assertEquals(7_000uL, SparkExitMath.returnedFundingSats(record))
        assertEquals(SparkExitReturned(spendingSats = 94_500uL, feesSats = 8_000uL), SparkExitMath.returned(record))
    }

    @Test
    fun `a replaced generation keeps the funding its confirmed sweep returned`() {
        val address = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        val destination = AddressScript.of(address)
        val unspent = "aa".repeat(32)
        val refund = "bb".repeat(32)
        val sweep = SparkExitFixtures.tx(
            "s",
            kind = RecoveryTxKind.SWEEP,
            status = ExitTransactionStatus.Confirmed(900u),
        ).copy(txHex = rawTx(listOf(refund to 0, unspent to 0), listOf(54_000L to destination)))
        val cooperative = SparkExitFixtures.tx("c", kind = RecoveryTxKind.COOPERATIVE).copy(
            txHex = rawTx(listOf(refund to 1), listOf(10_000L to destination)),
        )
        val swept = SparkExitFixtures.record(SparkExitRecord.Phase.Done).copy(
            destination = address,
            funding = listOf(
                SparkExitRecord.Funding(0u, SparkExitFixtures.FUNDING_ADDRESS, "02ab", unspent, 0u, 4_000uL)
            ),
            recovery = SparkExitFixtures.recovery(listOf(sweep)),
        )

        // A retry for leaves the sweep left behind recovers them cooperatively only.
        val retried = swept.adopt(SparkExitFixtures.recovery(listOf(cooperative)), atMillis = 0L)

        assertEquals(mapOf("s" to 4_000uL), retried.earlierReturnedFundingSats)
        assertEquals(SparkExitReturned(spendingSats = 60_000uL, feesSats = 4_000uL), SparkExitMath.returned(retried))
        val restored = SparkExitJson.decode(SparkExitJson.encode(retried))
        assertEquals(retried.earlierReturnedFundingSats, restored.earlierReturnedFundingSats)
    }

    @Test
    fun `the returned split always adds up to what reached savings`() {
        val address = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        val unspent = "aa".repeat(32)
        val random = Random(7)
        repeat(200) {
            val received = random.nextLong(1L, 200_000L)
            val funding = random.nextLong(0L, 300_000L).toULong()
            val leftover = random.nextLong(0L, 50_000L).toULong()
            val sweep = SparkExitFixtures.tx("s", kind = RecoveryTxKind.SWEEP).copy(
                txHex = rawTx(listOf(unspent to 0), listOf(received to AddressScript.of(address))),
            )
            val record = SparkExitFixtures.record(SparkExitRecord.Phase.Done).copy(
                destination = address,
                funding = listOf(
                    SparkExitRecord.Funding(0u, SparkExitFixtures.FUNDING_ADDRESS, "02ab", unspent, 0u, funding),
                ),
                recovery = SparkExitFixtures.recovery(listOf(sweep)),
                sweptLeftover = listOf(SparkExitRecord.SweptLeftover("l", leftover)),
            )

            val returned = assertNotNull(SparkExitMath.returned(record))

            assertEquals(received.toULong() + leftover, returned.spendingSats + returned.feesSats)
            assertEquals(received.toULong() - minOf(funding, received.toULong()), returned.spendingSats)
        }
    }

    @Test
    fun `an exit's value is in transfer until savings holds its sweep, from the first build on`() {
        val address = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        val script = AddressScript.of(address)
        // One output of 90,000 to the destination.
        val hex = "02000000" + "01" + "11".repeat(32) + "00000000" + "00" + "ffffffff" + "01" +
            "905f010000000000" + "%02x".format(script.size) + script.toHexString() + "00000000"
        val sweep = SparkExitFixtures.tx("s", kind = RecoveryTxKind.SWEEP).copy(txHex = hex)
        val built = SparkExitFixtures.record(SparkExitRecord.Phase.Running)
            .copy(destination = address, expectedSats = 95_000uL)
            .adopt(SparkExitFixtures.recovery(listOf(sweep)), 1L)

        // The plan lists the sweep from the first build: nothing reached savings yet.
        assertEquals(95_000uL, SparkExitState(record = built).inTransferSats)

        val landed = built.copy(
            recovery = built.recovery?.copy(
                transactions = listOf(sweep.copy(status = ExitTransactionStatus.Confirmed(900u))),
            ),
        )
        assertEquals(95_000uL, SparkExitState(record = landed).inTransferSats)
        assertEquals(5_000uL, SparkExitState(record = landed, savingsTxids = setOf("s")).inTransferSats)

        // What the exit didn't bring is no longer on its way once it ended.
        val ended = landed.copy(phase = SparkExitRecord.Phase.Done)
        assertEquals(90_000uL, SparkExitState(record = ended).inTransferSats)
        assertEquals(0uL, SparkExitState(record = ended, savingsTxids = setOf("s")).inTransferSats)
    }

    @Test
    fun `a leaf an older state claimed leaves the transfer`() {
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.Running)
            .copy(expectedSats = 150_000uL, leafIds = listOf("leaf-1", "leaf-2"))
            .adopt(SparkExitFixtures.recovery(listOf(SparkExitFixtures.tx("n1"))), 1L)
            .copy(lostLeaves = listOf(SparkExitRecord.LostLeaf("leaf-1", 100_000uL)))

        assertEquals(50_000uL, SparkExitState(record = record).inTransferSats)
    }

    @Test
    fun `a leaf the exit left behind leaves the transfer`() {
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.Running)
            .copy(expectedSats = 150_000uL, leafIds = listOf("leaf-1", "leaf-2"), leafTotalSats = 108_192uL)
            .adopt(SparkExitFixtures.recovery(listOf(SparkExitFixtures.tx("n1"))), 1L)
            .copy(leftBehindLeaves = listOf(SparkExitRecord.LeftBehindLeaf("leaf-2", 8_192uL, "its refund cannot pay")))
        val state = SparkExitState(record = record, sparkBalanceSats = 108_192uL)

        assertEquals(141_808uL, state.inTransferSats, "the leaf stays on Spark")
        assertEquals(8_192uL, state.outsideExitSats, "Spending counts the leaf that stays on Spark")
        assertEquals(8_192uL, SparkExitMath.staysOnSparkSats(108_192uL, record))
    }

    @Test
    fun `a leaf the exit left behind stays counted once the exit's leaves left spark's balance`() {
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.Running)
            .copy(expectedSats = 150_000uL, leafIds = listOf("leaf-1", "leaf-2"), leafTotalSats = 108_192uL)
            .adopt(SparkExitFixtures.recovery(listOf(SparkExitFixtures.tx("n1"))), 1L)
            .copy(leftBehindLeaves = listOf(SparkExitRecord.LeftBehindLeaf("leaf-2", 8_192uL, "its refund cannot pay")))

        val state = SparkExitState(record = record, sparkBalanceSats = 8_192uL)

        assertEquals(141_808uL, state.inTransferSats)
        assertEquals(8_192uL, state.outsideExitSats, "the left-behind leaf vanished from Spending")
    }

    @Test
    fun `a wait for a leaf that may still move tries again at doubling gaps up to a day and ends after a week`() {
        assertFalse(SparkExitMath.isRetryDue(since = 1_000u, retriedAt = 1_000u, tip = 1_005u))
        assertTrue(SparkExitMath.isRetryDue(since = 1_000u, retriedAt = 1_000u, tip = 1_006u))
        assertFalse(SparkExitMath.isRetryDue(since = 1_000u, retriedAt = 1_024u, tip = 1_047u))
        assertTrue(SparkExitMath.isRetryDue(since = 1_000u, retriedAt = 1_024u, tip = 1_048u))
        assertFalse(SparkExitMath.isRetryDue(since = 1_000u, retriedAt = 1_500u, tip = 1_643u))
        assertTrue(SparkExitMath.isRetryDue(since = 1_000u, retriedAt = 1_500u, tip = 1_644u))
        assertFalse(SparkExitMath.isRetryReleased(since = 1_000u, tip = 2_007u))
        assertTrue(SparkExitMath.isRetryReleased(since = 1_000u, tip = 2_008u))
    }

    @Test
    fun `spark's balance beyond the exit's leaves is outside the exit`() {
        assertEquals(17_097uL, SparkExitMath.outsideExitSats(leafTotalSats = 32_768uL, balanceSats = 49_865uL))
        assertNull(SparkExitMath.outsideExitSats(leafTotalSats = 90_112uL, balanceSats = 9_789uL))
        assertNull(SparkExitMath.outsideExitSats(leafTotalSats = null, balanceSats = 9_789uL))
    }

    @Test
    fun `claimable height is the latest timelock`() {
        val recovery = SparkExitFixtures.recovery(
            listOf(
                SparkExitFixtures.tx("a", status = ExitTransactionStatus.WaitingForTimelock(2_000u)),
                SparkExitFixtures.tx("b", status = ExitTransactionStatus.WaitingForTimelock(2_400u)),
                SparkExitFixtures.tx("c", status = ExitTransactionStatus.Confirmed(5u)),
            ),
        )

        assertEquals(2_400u, SparkExitMath.claimableAtHeight(recovery))
        assertEquals(1, SparkExitMath.confirmedCount(recovery))
        assertNull(SparkExitMath.claimableAtHeight(SparkExitFixtures.recovery(listOf(SparkExitFixtures.tx("d")))))
    }

    @Test
    fun `timelocks are matured only once no refund waits`() {
        val waiting = SparkExitFixtures.tx(
            "r1",
            kind = RecoveryTxKind.REFUND,
            status = ExitTransactionStatus.WaitingForDependencies,
        )
        val ready = waiting.copy(status = ExitTransactionStatus.Ready)
        val timelocked = waiting.copy(status = ExitTransactionStatus.WaitingForTimelock(2_000u))

        assertFalse(SparkExitMath.areTimelocksMatured(listOf(SparkExitFixtures.tx("n1"), waiting)))
        assertFalse(SparkExitMath.areTimelocksMatured(listOf(timelocked)))
        assertFalse(SparkExitMath.areTimelocksMatured(listOf(SparkExitFixtures.tx("n1"))))
        assertTrue(SparkExitMath.areTimelocksMatured(listOf(ready)))
    }

    @Test
    fun `reminder targets the next timelock to mature`() {
        val recovery = SparkExitFixtures.recovery(
            listOf(
                SparkExitFixtures.tx("a", status = ExitTransactionStatus.WaitingForTimelock(900u)),
                SparkExitFixtures.tx("b", status = ExitTransactionStatus.WaitingForTimelock(2_400u)),
                SparkExitFixtures.tx("c", status = ExitTransactionStatus.WaitingForTimelock(2_000u)),
            ),
        )

        assertEquals(2_000u, SparkExitMath.nextMaturityHeight(recovery, tip = 1_000u))
        assertNull(SparkExitMath.nextMaturityHeight(recovery, tip = 2_400u))
    }

    @Test
    fun `funding utxos are the confirmed ones once together they cover the amount`() {
        val utxos = listOf(
            SparkExitFixtures.utxo("small", value = 999uL),
            SparkExitFixtures.utxo("pending", value = 50_000uL, confirmed = false),
            SparkExitFixtures.utxo("big", value = 2_000uL),
        )

        assertEquals(listOf("big", "small"), SparkExitMath.fundingTopUp(utxos, requiredSats = 2_999uL)?.map { it.txid })
        assertNull(SparkExitMath.fundingTopUp(utxos, requiredSats = 3_000uL))
        assertNull(SparkExitMath.fundingTopUp(emptyList(), requiredSats = 0uL))
        // At 20 sat/vB a 294-sat coin costs more than it adds: the 10,000-sat coin alone funds 10,000.
        val withDust = listOf(
            SparkExitFixtures.utxo("dust", value = 294uL),
            SparkExitFixtures.utxo("coin", value = 10_000uL)
        )
        val inputFee = SparkExitMath.inputFeeSats(20uL)
        assertEquals(
            listOf("coin"),
            SparkExitMath.fundingTopUp(withDust, requiredSats = 10_000uL, inputFeeSats = inputFee)?.map { it.txid },
        )
        assertNull(SparkExitMath.fundingTopUp(withDust, requiredSats = 10_001uL, inputFeeSats = inputFee))
    }

    @Test
    fun `savings must cover the funding and its fee`() {
        assertTrue(SparkExitMath.canFundFromSavings(10_500uL, 10_000uL, 500uL, sharesNodeChain = true))
        assertFalse(SparkExitMath.canFundFromSavings(10_499uL, 10_000uL, 500uL, sharesNodeChain = true))
        assertFalse(SparkExitMath.canFundFromSavings(10_000uL, 0uL, 0uL, sharesNodeChain = true))
    }

    @Test
    fun `savings cannot fund an exit on a chain spark does not read`() {
        assertFalse(SparkExitMath.canFundFromSavings(10_500uL, 10_000uL, 500uL, sharesNodeChain = false))
    }

    @Test
    fun `eta uses the network's block time`() {
        assertEquals(100.minutes, SparkExitMath.timeUntil(110u, 100u, Network.BITCOIN))
        assertEquals(5.minutes, SparkExitMath.timeUntil(110u, 100u, Network.REGTEST))
        assertEquals(Duration.ZERO, SparkExitMath.timeUntil(90u, 100u, Network.BITCOIN))
    }

    @Test
    fun `deadline warns 12 blocks into the operators' window of the next step`() {
        val mainnet = SparkExitMath.deadline(2.hours, Network.BITCOIN)
        assertEquals(SparkExitDeadline(warnIn = 4.hours, deadlineIn = 10.hours + 20.minutes), mainnet)
        val regtest = SparkExitMath.deadline(Duration.ZERO, Network.REGTEST)
        assertEquals(SparkExitDeadline(warnIn = 6.minutes, deadlineIn = 25.minutes), regtest)
    }

    @Test
    fun `deadline warns under half of the smaller of the 50- and 100-block windows on every network`() {
        listOf(Network.BITCOIN to 10.minutes, Network.REGTEST to 30.seconds).forEach { (network, block) ->
            val maturity = 3.hours
            val deadline = SparkExitMath.deadline(maturity, network)
            assertTrue(deadline.warnIn - maturity < block * minOf(50, 100) / 2, "$network warns too late")
            assertEquals(block * 50, deadline.deadlineIn - maturity)
        }
    }

    @Test
    fun `a step that can be published now puts the deadline in the current window`() {
        val far = SparkExitFixtures.tx("far", status = ExitTransactionStatus.WaitingForTimelock(1_100u))
        val waiting = SparkExitFixtures.recovery(listOf(far))
        assertEquals(100.minutes * 10, SparkExitMath.untilNextMaturity(waiting, tip = 1_000u, Network.BITCOIN))

        val ready = SparkExitFixtures.recovery(listOf(far, SparkExitFixtures.tx("n1")))
        assertEquals(Duration.ZERO, SparkExitMath.untilNextMaturity(ready, tip = 1_000u, Network.BITCOIN))

        val matured = SparkExitFixtures.tx("r1", status = ExitTransactionStatus.WaitingForTimelock(990u))
        val behindTip = SparkExitFixtures.recovery(listOf(far, matured))
        assertEquals(Duration.ZERO, SparkExitMath.untilNextMaturity(behindTip, tip = 1_000u, Network.BITCOIN))

        val blocked = SparkExitFixtures.tx("n2", dependsOn = listOf("n1"))
        val waitingForParent = SparkExitFixtures.recovery(listOf(far, blocked))
        assertEquals(100.minutes * 10, SparkExitMath.untilNextMaturity(waitingForParent, tip = 1_000u, Network.BITCOIN))
    }

    @Test
    fun `funding key derives on its own account`() {
        assertEquals("m/84'/1'/7797'/0/0", SparkExitFundingKey.path(0, Network.REGTEST))
        assertEquals("m/84'/0'/7797'/0/3", SparkExitFundingKey.path(3, Network.BITCOIN))
    }

    @Test
    fun `decodes a compressed wif`() {
        val key = SparkExitFundingKey.secretKey("KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU73sVHnoWn")

        assertContentEquals(ByteArray(31) + byteArrayOf(1), key)
    }

    @Test
    fun `rejects a wif with a bad checksum or an uncompressed key`() {
        assertFailsWith<SparkExitFundingKey.InvalidWif> {
            SparkExitFundingKey.secretKey("KwDiBf89QgGbjEhKnhXJuH7LrciVrZi3qYjgd9M7rFU73sVHnoWo")
        }
        assertFailsWith<SparkExitFundingKey.InvalidWif> {
            SparkExitFundingKey.secretKey("5HpHagT65TZzG1PH3CSu63k8DbpvD8s5ip4nEB3kEsreAnchuDf")
        }
        assertFailsWith<SparkExitFundingKey.InvalidWif> { SparkExitFundingKey.secretKey("0OIl") }
    }

    @Test
    fun `cpfp child txids ignore witness data`() {
        val segwit = "0200000000010111111111111111111111111111111111111111111111111111111111111111110000000000" +
            "ffffffff01e80300000000000016001422222222222222222222222222222222222222220202abcd0301020300000000"
        val recovery = SparkExitFixtures.recovery(
            listOf(
                SparkExitFixtures.tx("a", cpfp = SparkExitFixtures.PARENT_HEX),
                SparkExitFixtures.tx("b", cpfp = segwit),
                SparkExitFixtures.tx("c", cpfp = "02zz"),
                SparkExitFixtures.tx("d"),
            ),
        )

        assertEquals(
            listOf(SparkExitFixtures.PARENT_TXID, SparkExitFixtures.PARENT_TXID),
            SparkExitTxids.cpfpChildTxids(recovery),
        )
    }

    @Test
    fun `progress waits for a payment from savings and asks only for what is still missing`() {
        val record = SparkExitFixtures.record().copy(fundingPaymentTxid = "paid")
        val paidPending = listOf(SparkExitFixtures.utxo("paid", value = 20_000uL, confirmed = false))
        assertEquals(SparkExitFundingState.Paid, SparkExitMath.fundingState(record, paidPending))
        assertEquals(SparkExitFundingState.Paid, SparkExitMath.fundingState(record, utxos = null))
        // Confirmed but short: only the rest is asked for, with the input fee of the coin that pays it.
        val paidShort = listOf(SparkExitFixtures.utxo("paid", value = 15_000uL))
        assertEquals(
            SparkExitFundingState.Ask(5_136uL, 15_000uL, 20_136uL),
            SparkExitMath.fundingState(record, paidShort)
        )
        // Once adopted, a later shortfall no longer reads as paid.
        val topUp = record.copy(
            phase = SparkExitRecord.Phase.NeedsFunding(30_000uL),
            funding = listOf(record.funding.single().copy(txid = "paid", vout = 0u, valueSats = 20_000uL)),
        )
        assertEquals(SparkExitFundingState.Ask(10_000uL), SparkExitMath.fundingState(topUp, emptyList()))
    }

    @Test
    fun `a node-refused savings payment is no longer refused once the exit holds funding`() {
        val record = SparkExitFixtures.record()
        val refused = mock<OnchainSendAttempt> {
            on { address } doReturn SparkExitFixtures.FUNDING_ADDRESS
            on { evidence } doReturn OnchainSendEvidence.Rejected
        }
        assertTrue(SparkExitMath.isSavingsPaymentRefused(record, refused))
        val adopted = record.funding.single().copy(txid = "f0", vout = 0u, valueSats = 20_000uL)
        val funded = record.copy(funding = listOf(adopted))
        assertFalse(SparkExitMath.isSavingsPaymentRefused(funded, refused))
    }

    @Test
    fun `a start's refused savings payment is offered only while nothing funds the exit`() {
        val refusal = SparkExitRecord.SavingsRefusal(20_000uL, 650uL)
        val record = SparkExitFixtures.record().copy(savingsRefusal = refusal)
        assertEquals(refusal, SparkExitMath.savingsRefusal(record, funding = null, hasSavingsSend = false))
        assertEquals(refusal, SparkExitMath.savingsRefusal(record, SparkExitFundingState.Ask(20_000uL), false))
        // Funding seen before stays seen when a later address read fails: never offered over it.
        val seen = SparkExitMath.savingsRefusal(
            record,
            SparkExitFundingState.Ask(20_000uL),
            hasSavingsSend = false,
            fundingSeenSats = 8_000uL,
        )
        assertNull(seen)
        // Something reached the address, savings paid, or a savings send went out: none is offered.
        assertNull(SparkExitMath.savingsRefusal(record, SparkExitFundingState.Ask(12_000uL, 8_000uL, 20_000uL), false))
        assertNull(SparkExitMath.savingsRefusal(record, SparkExitFundingState.Seen, false))
        assertNull(SparkExitMath.savingsRefusal(record.copy(fundingPaymentTxid = "paid"), null, false))
        assertNull(SparkExitMath.savingsRefusal(record, funding = null, hasSavingsSend = true))
        val adopted = record.funding.single().copy(txid = "ext", vout = 0u, valueSats = 20_000uL)
        val funded = record.copy(funding = listOf(adopted))
        assertNull(SparkExitMath.savingsRefusal(funded, funding = null, hasSavingsSend = false))
    }

    @Test
    fun `progress waits for an external payment seen in the mempool`() {
        val record = SparkExitFixtures.record()
        val seen = listOf(SparkExitFixtures.utxo("ext", value = 20_000uL, confirmed = false))
        assertEquals(SparkExitFundingState.Seen, SparkExitMath.fundingState(record, seen))
        val partial = listOf(SparkExitFixtures.utxo("ext", value = 8_000uL, confirmed = false))
        assertEquals(
            SparkExitFundingState.Ask(12_136uL, 8_000uL, 20_136uL),
            SparkExitMath.fundingState(record, partial)
        )
        assertNull(SparkExitMath.fundingState(record.copy(phase = SparkExitRecord.Phase.Running), seen))
    }

    /**
     * The qa-03 rerun: right after an exit lost a leaf, Spark's balance still counted it for about 10 minutes, and a
     * record from before the lost-leaf list also held a leaf the balance had dropped already.
     */
    @Test
    fun `lost leaves stay out of what stays on spark whether the balance counts them or not`() {
        val failed = SparkExitFixtures.record(SparkExitRecord.Phase.Failed("Claimed by an older state"))
        val record = failed.copy(
            leafTotalSats = 65_536uL,
            lostLeaves = listOf(SparkExitRecord.LostLeaf("lost", 65_536uL)),
        )
        assertEquals(3_392uL, SparkExitMath.staysOnSparkSats(68_928uL, record), "balance still counts it")
        assertEquals(3_392uL, SparkExitMath.staysOnSparkSats(3_392uL, record), "balance synced")

        val older = failed.copy(
            leafTotalSats = 131_072uL,
            lostLeaves = listOf(
                SparkExitRecord.LostLeaf("lost-before", 65_536uL),
                SparkExitRecord.LostLeaf("lost", 65_536uL),
            ),
        )
        assertEquals(3_392uL, SparkExitMath.staysOnSparkSats(68_928uL, older))
        assertEquals(3_392uL, SparkExitMath.staysOnSparkSats(3_392uL, older))
    }

    @Test
    fun `until spark synced after an exit only what the exit left there counts`() {
        val done = SparkExitFixtures.record(SparkExitRecord.Phase.Done).copy(
            leafTotalSats = 100_000uL,
            outsideSats = 20_000uL,
            leftBehindLeaves = listOf(SparkExitRecord.LeftBehindLeaf("leaf-2", 8_000uL, "its refund cannot pay")),
            endedAt = 1_000_500L,
        )

        assertEquals(28_000uL, SparkExitMath.balanceAfterExit(120_000uL, 1_000uL, done), "the exited leaves count")
        assertEquals(35_000uL, SparkExitMath.balanceAfterExit(127_000uL, 1_000uL, done), "a late claim is hidden")
        assertEquals(28_000uL, SparkExitMath.balanceAfterExit(28_000uL, null, done), "the leaves had left already")
        assertEquals(120_000uL, SparkExitMath.balanceAfterExit(120_000uL, 1_001uL, done), "spark synced since")

        val cancelled = done.copy(phase = SparkExitRecord.Phase.Failed("Cancelled"), isCancelled = true)
        assertEquals(120_000uL, SparkExitMath.balanceAfterExit(120_000uL, 1_000uL, cancelled), "nothing was exited")
    }

    @Test
    fun `a spark sync after an exit counts also when the clock was set back`() {
        val done = SparkExitFixtures.record(SparkExitRecord.Phase.Done)
            .copy(leafTotalSats = 100_000uL, outsideSats = 20_000uL, endedAt = 90_000_000L, sparkSyncedAt = 1_060uL)
        val syncedAhead = done.copy(sparkSyncedAt = 89_990uL)

        assertEquals(20_000uL, SparkExitMath.balanceAfterExit(120_000uL, 1_060uL, done))
        assertEquals(120_000uL, SparkExitMath.balanceAfterExit(120_000uL, 1_120uL, done), "hidden until the clock")
        assertEquals(120_000uL, SparkExitMath.balanceAfterExit(120_000uL, 1_120uL, syncedAhead), "hidden for long")
    }

    @Test
    fun `a second exit keeps what the first took out of spending until spark synced`() {
        val first = SparkExitFixtures.record(SparkExitRecord.Phase.Done)
            .copy(leafTotalSats = 100_000uL, outsideSats = 20_000uL, endedAt = 1_100_000L, sparkSyncedAt = 1_060uL)
        val running = SparkExitFixtures.record(SparkExitRecord.Phase.Running).copy(
            leafTotalSats = 15_000uL,
            outsideSats = 5_000uL,
            earlierExits = SparkExitMath.earlierExits(first, lastSyncedAt = 1_060uL),
        )
        val done = running.copy(phase = SparkExitRecord.Phase.Done, endedAt = 1_110_000L, sparkSyncedAt = 1_060uL)

        assertEquals(20_000uL, SparkExitMath.balanceAfterExit(120_000uL, 1_060uL, running), "the first's money is back")
        assertEquals(20_000uL, SparkExitMath.balanceAfterExit(20_000uL, 1_060uL, running), "its leaves had left")
        assertEquals(20_000uL, SparkExitMath.balanceAfterExit(20_000uL, 1_120uL, running))
        assertEquals(5_000uL, SparkExitMath.balanceAfterExit(120_000uL, 1_060uL, done), "the first's money is back")
        assertEquals(listOf(100_000uL, 15_000uL), SparkExitMath.earlierExits(done, 1_060uL).map { it.sats })
        assertEquals(120_000uL, SparkExitMath.balanceAfterExit(120_000uL, 1_120uL, done), "spark synced since")
        assertTrue(SparkExitMath.earlierExits(done, 1_120uL).isEmpty())
    }

    @Test
    fun `a forgotten exit gives its funding address back when it was the last one used`() {
        assertEquals(3, SparkExitMath.fundingIndexAfterForget(kept = 4, index = 3u), "a late payment goes unwatched")
        assertEquals(6, SparkExitMath.fundingIndexAfterForget(kept = 6, index = 3u))
        assertNull(SparkExitMath.fundingIndexAfterForget(kept = null, index = 3u))
    }

    @Test
    fun `savings pays only what the funding address still lacks`() {
        assertEquals(20_000uL, SparkExitMath.savingsFundingSats(20_000uL, 0, 0uL, 2uL))
        // Another wallet sent 8,000: savings sends the rest, plus the input fee its own payment adds.
        assertEquals(12_136uL, SparkExitMath.savingsFundingSats(20_000uL, 1, 8_000uL, 2uL), "savings pays it again")
        assertEquals(0uL, SparkExitMath.savingsFundingSats(20_000uL, 1, 20_000uL, 2uL))
    }

    @Test
    fun `each exit takes a funding key index no earlier exit used`() {
        assertEquals(0u, SparkExitMath.nextFundingIndex(kept = null, stored = null))
        val old = SparkExitFixtures.record(SparkExitRecord.Phase.Done)
        assertEquals(1u, SparkExitMath.nextFundingIndex(kept = null, stored = old))
        assertEquals(4u, SparkExitMath.nextFundingIndex(kept = 4, stored = old))
        val later = old.copy(funding = old.funding.map { it.copy(index = 6u) })
        assertEquals(7u, SparkExitMath.nextFundingIndex(kept = 4, stored = later))
        val cancelled = later.copy(isCancelled = true)
        assertEquals(6u, SparkExitMath.nextFundingIndex(kept = 6, stored = cancelled), "a late payment goes unused")
        val funded = cancelled.copy(leftover = listOf(SparkExitRecord.Leftover("late", 0u, 5_000uL)))
        assertEquals(7u, SparkExitMath.nextFundingIndex(kept = 6, stored = funded))
    }

    @Test
    fun `a partial payment shows what arrived and what is still due`() {
        val partial = SparkExitPartialFunding(8_000uL, 20_000uL, 12_000uL)
        assertEquals(partial, SparkExitMath.partialFunding(8_000uL, 20_000uL))
        assertNull(SparkExitMath.partialFunding(0uL, 20_000uL))
        assertNull(SparkExitMath.partialFunding(20_000uL, 20_000uL))

        // On Progress the top-up counts only new funding, unconfirmed included, against the shortfall and the input
        // fee of the coin still to send.
        val record = SparkExitFixtures.record()
        val seen = listOf(SparkExitFixtures.utxo("ext", value = 8_000uL, confirmed = false))
        val ask = assertIs<SparkExitFundingState.Ask>(SparkExitMath.fundingState(record, seen))
        assertEquals(SparkExitPartialFunding(8_000uL, 20_136uL, 12_136uL), ask.partial)
        assertNull(SparkExitFundingState.Ask(20_000uL).partial)
    }

    @Test
    fun `a top up under dust is asked as the funding output's dust limit`() {
        val record = SparkExitFixtures.record()
        val almost = listOf(SparkExitFixtures.utxo("ext", value = 19_932uL))
        val ask = SparkExitFundingState.Ask(294uL, 19_932uL, 20_136uL)
        assertEquals(ask, SparkExitMath.fundingState(record, almost))
        // The hint names the shortfall as it is and asks for dust at least.
        assertEquals(SparkExitPartialFunding(19_932uL, 20_136uL, 294uL), ask.partial)
        assertEquals(
            SparkExitPartialFunding(19_932uL, 20_000uL, 294uL),
            SparkExitMath.partialFunding(19_932uL, 20_000uL)
        )
    }

    @Test
    fun `before the start each payment beyond the first adds its input fee`() {
        // 2 sat/vB: 136 sats per extra input.
        val one = SparkExitMath.prestartFunding(
            20_000uL,
            payments = 1,
            receivedSats = 20_000uL,
            feeRateSatPerVbyte = 2uL
        )
        assertEquals(SparkExitPrestartFunding(isCovered = true, partial = null), one)
        // Short after one payment: the hint names the funding plus the fee of the coin still to send.
        val short = SparkExitMath.prestartFunding(
            20_000uL,
            payments = 1,
            receivedSats = 8_000uL,
            feeRateSatPerVbyte = 2uL
        )
        assertEquals(SparkExitPartialFunding(8_000uL, 20_136uL, 12_136uL), short.partial)
        assertFalse(short.isCovered)
        // Two payments that reach the funding still miss the second one's input fee.
        val two = SparkExitMath.prestartFunding(
            20_000uL,
            payments = 2,
            receivedSats = 20_000uL,
            feeRateSatPerVbyte = 2uL
        )
        assertFalse(two.isCovered)
        assertEquals(SparkExitPartialFunding(20_000uL, 20_272uL, 294uL), two.partial)
        assertTrue(SparkExitMath.prestartFunding(20_000uL, 2, 20_136uL, 2uL).isCovered)
        assertEquals(SparkExitPrestartFunding(false, null), SparkExitMath.prestartFunding(20_000uL, 0, 0uL, 2uL))
    }

    @Test
    fun `the fan-out's outputs at the funding address are not new funding`() {
        val recovery = SparkExitFixtures.recovery(listOf(SparkExitFixtures.tx("fan", kind = RecoveryTxKind.FAN_OUT)))
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.NeedsFunding(30_000uL)).copy(recovery = recovery)
        val utxos = listOf(
            SparkExitFixtures.utxo("fan", value = 5_000uL),
            SparkExitFixtures.utxo("ext", value = 9_000uL)
        )

        assertEquals(listOf("ext"), SparkExitMath.newFunding(utxos, record).map { it.txid })
        // Kept for the generations after it too.
        val next = record.adopt(SparkExitFixtures.recovery(emptyList()), 1L)
        assertEquals(listOf("ext"), SparkExitMath.newFunding(utxos, next).map { it.txid })
    }

    @Test
    fun `a per-node quote asks for the whole funding`() {
        val entries = List(3) { PerBranchFunding("leaf-$it", 2_000uL) }
        val prepared = SparkExitFixtures.prepared().let {
            it.copy(funding = RecoveryFunding(7_000uL, entries, CpfpFundingStrategy.PER_NODE))
        }
        assertEquals(7_000uL, SparkExitQuote(prepared).fundingSats)
    }

    @Test
    fun `a fee bump offers rates strictly above the exit's, normal only between it and fast`() {
        val fees = SparkExitNetworkFees(fastest = 9uL, halfHour = 6uL)
        assertEquals(listOf(FeeRate.FAST to 9uL, FeeRate.NORMAL to 6uL), SparkExitFeeBumpOption.rates(2uL, fees))
        assertEquals(listOf(FeeRate.FAST to 9uL), SparkExitFeeBumpOption.rates(6uL, fees))
        // The network asks no more than the exit pays, yet the mempool refuses it: one above, to replace it.
        assertEquals(listOf(FeeRate.FAST to 10uL), SparkExitFeeBumpOption.rates(9uL, fees))
    }

    @Test
    fun `pay a higher fee is offered while the exit runs underpriced or below the network`() {
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.Running)
            .adopt(SparkExitFixtures.recovery(listOf(SparkExitFixtures.tx("n1"))), 0L)
        val rising = SparkExitNetworkFees(fastest = 9uL, halfHour = 6uL)
        val calm = SparkExitNetworkFees(fastest = 2uL, halfHour = 1uL)
        assertTrue(record.canPayHigherFee(1_000u, rising))
        assertFalse(record.canPayHigherFee(1_000u, calm))
        // Accepted, but unconfirmed for more than 6 blocks.
        val slow = record.copy(
            broadcastLog = listOf(
                SparkExitRecord.BroadcastAttempt(
                    record.generation,
                    "n1",
                    1,
                    0,
                    0L,
                    "accepted",
                    true,
                    acceptedAtHeight = 990u
                ),
            ),
        )
        assertTrue(slow.canPayHigherFee(1_000u, calm))
        assertFalse(slow.copy(isRebuilding = true).canPayHigherFee(1_000u, rising))
        // A retry of failed leaves that built its own recovery can be sped up; one waiting on the operators can't.
        assertTrue(slow.copy(failedLeafRetrySince = 1_000u).canPayHigherFee(1_000u, rising))
        val waitingOnOperators = record.adopt(
            SparkExitFixtures.recovery(
                emptyList(),
                failed = listOf(
                    CooperativeRecoveryFailure(
                        "leaf-1",
                        "o",
                        0u,
                        CooperativeRecoveryError.OperatorsUnavailable("down"),
                    ),
                ),
            ),
            0L,
        ).copy(failedLeafRetrySince = 1_000u)
        assertFalse(waitingOnOperators.canPayHigherFee(1_000u, rising))
        assertFalse(SparkExitFixtures.record().canPayHigherFee(1_000u, rising))
    }

    @Test
    fun `a failed-leaf retry with its own steps still to confirm is not waiting only on the operators`() {
        val failed = listOf(
            CooperativeRecoveryFailure("coop-2", "o", 0u, CooperativeRecoveryError.OperatorsUnavailable("down")),
        )
        val live = SparkExitFixtures.record(SparkExitRecord.Phase.Running)
            .adopt(SparkExitFixtures.recovery(listOf(SparkExitFixtures.tx("c1")), failed = failed), 0L)
            .copy(failedLeafRetrySince = 1_000u)
        assertFalse(live.isWaitingForOperators, "c1 still has a deadline")

        val landed = live.copy(
            recovery = live.recovery?.copy(
                transactions = listOf(SparkExitFixtures.tx("c1", status = ExitTransactionStatus.Confirmed(1_001u))),
            ),
        )
        assertTrue(landed.isWaitingForOperators)
    }

    @Test
    fun `a new generation keeps the sweep that landed before it`() {
        val swept = SparkExitFixtures.recovery(
            listOf(
                SparkExitFixtures.tx("s", kind = RecoveryTxKind.SWEEP, status = ExitTransactionStatus.Confirmed(9u))
            ),
        )
        val record = SparkExitFixtures.record(SparkExitRecord.Phase.Running).adopt(swept, 0L)
        val retried = record.adopt(SparkExitFixtures.recovery(emptyList()), 1L)
        assertEquals("s", retried.landedSweepTxid)
        assertEquals("s", retried.adopt(SparkExitFixtures.recovery(emptyList()), 2L).landedSweepTxid)
        assertEquals(retried, SparkExitJson.decode(SparkExitJson.encode(retried)))
    }

    @Test
    fun `the leftover sweeps at the network's cheapest rate, never above the exit's, at least 1 sat per vbyte`() {
        assertEquals(2uL, SparkExitMath.sweepFeeRate(economy = 2uL, exitRate = 9uL))
        assertEquals(9uL, SparkExitMath.sweepFeeRate(economy = 20uL, exitRate = 9uL))
        assertEquals(9uL, SparkExitMath.sweepFeeRate(economy = null, exitRate = 9uL))
        assertEquals(1uL, SparkExitMath.sweepFeeRate(economy = 0uL, exitRate = 9uL))
    }

    @Test
    fun `a leftover sweep takes only coins worth more than their input fee`() {
        val coins = listOf(
            SparkExitSweep.Input("a", 0u, 294uL),
            SparkExitSweep.Input("b", 0u, 340uL),
            SparkExitSweep.Input("c", 0u, 341uL),
        )
        // 68 vB at 5 sat/vB is 340 sats.
        assertEquals(listOf("c"), SparkExitSweep.worthSweeping(coins, 5uL).map { it.txid })
        assertEquals(listOf("a", "b", "c"), SparkExitSweep.worthSweeping(coins, 4uL).map { it.txid })
    }

    /** The local regtest rerun's case 4: an exit asking for 2,283 at 2 sat/vB, so 136 sats per extra input. */
    @Test
    fun `the pre-start hint and the progress top-up name the same total with every extra input's fee`() {
        val one = SparkExitMath.prestartFunding(2_283uL, payments = 1, receivedSats = 1_283uL, feeRateSatPerVbyte = 2uL)
        assertEquals(SparkExitPartialFunding(1_283uL, 2_419uL, 1_136uL), one.partial)
        val two = SparkExitMath.prestartFunding(2_283uL, payments = 2, receivedSats = 2_283uL, feeRateSatPerVbyte = 2uL)
        assertEquals(SparkExitPartialFunding(2_283uL, 2_555uL, 294uL), two.partial)
        assertTrue(SparkExitMath.prestartFunding(2_283uL, 2, 2_419uL, 2uL).isCovered)

        val topUp = SparkExitFixtures.record(SparkExitRecord.Phase.NeedsFunding(2_283uL))
        val first = listOf(SparkExitFixtures.utxo("a", value = 1_283uL))
        val ask = assertIs<SparkExitFundingState.Ask>(SparkExitMath.fundingState(topUp, first))
        assertEquals(SparkExitPartialFunding(1_283uL, 2_419uL, 1_136uL), ask.partial)
        val second = first + SparkExitFixtures.utxo("b", value = 1_000uL)
        val again = assertIs<SparkExitFundingState.Ask>(SparkExitMath.fundingState(topUp, second))
        assertEquals(SparkExitPartialFunding(2_283uL, 2_555uL, 294uL), again.partial)
    }

    @Test
    fun `a funding scan takes the index past the last used address and reads the gap limit past it`() = runTest {
        val reads = mutableListOf<UInt>()

        val next = SparkExitMath.scanNextFundingIndex {
            reads += it
            it in setOf(0u, 2u, 5u)
        }

        assertEquals(6u, next)
        assertEquals((0u..(5u + SparkExitMath.FUNDING_SCAN_GAP_LIMIT.toUInt())).toList(), reads)
    }

    @Test
    fun `a funding scan from past its ceiling still reads forward`() = runTest {
        val from = SparkExitMath.FUNDING_SCAN_MAX_ADDRESSES.toUInt()
        val reads = mutableListOf<UInt>()

        val next = SparkExitMath.scanNextFundingIndex(from) {
            reads += it
            it == from
        }

        assertEquals(from + 1u, next)
        assertEquals((from..(from + SparkExitMath.FUNDING_SCAN_GAP_LIMIT.toUInt())).toList(), reads)
    }

    @Test
    fun `a funding scan from the top of the index range ends instead of wrapping around`() = runTest {
        val from = UInt.MAX_VALUE - 5u
        val reads = mutableListOf<UInt>()

        val next = SparkExitMath.scanNextFundingIndex(from) {
            reads += it
            true
        }

        assertEquals(UInt.MAX_VALUE, next)
        assertEquals((from until UInt.MAX_VALUE).toList(), reads)
    }

    @Test
    fun `a funding scan stops at its ceiling when every address reads as used`() = runTest {
        var reads = 0

        val next = SparkExitMath.scanNextFundingIndex {
            reads++
            true
        }

        assertEquals(SparkExitMath.FUNDING_SCAN_MAX_ADDRESSES.toUInt(), next)
        assertEquals(SparkExitMath.FUNDING_SCAN_MAX_ADDRESSES, reads)
    }

    private fun rawTx(inputs: List<Pair<String, Int>>, outputs: List<Pair<Long, ByteArray>>): String {
        fun le(
            value: Long,
            size: Int
        ) = (0 until size).joinToString("") { "%02x".format((value shr (8 * it)) and 0xff) }
        val ins = inputs.joinToString("") { (txid, vout) ->
            txid.chunked(2).reversed().joinToString("") + le(vout.toLong(), 4) + "00" + "ffffffff"
        }
        val outs = outputs.joinToString("") { (value, script) ->
            le(value, 8) + "%02x".format(script.size) + script.toHexString()
        }
        return "02000000" + "%02x".format(inputs.size) + ins + "%02x".format(outputs.size) + outs + le(0, 4)
    }
}
