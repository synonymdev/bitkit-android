package to.bitkit.repositories

import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** What the journal keeps of each version of a payment. */
@OptIn(ExperimentalTime::class)
class OnchainAttemptVersionsTest : BaseUnitTest() {
    private val key = Keychain.Key.ONCHAIN_SEND_ATTEMPT.name
    private val keychain = mock<Keychain>()
    private var saved: String? = null
    private val store by lazy { OnchainSendAttemptStore(testDispatcher, keychain, mock(), Clock.System) }

    private val coinA = OnchainOutpoint("11".repeat(32), 0u)
    private val coinB = OnchainOutpoint("22".repeat(32), 1u)
    private val coinC = OnchainOutpoint("33".repeat(32), 2u)
    private val first = "ab".repeat(32)
    private val second = "cd".repeat(32)

    @Before
    fun setUp() {
        whenever(keychain.loadString(key, 0)).thenAnswer { saved }
        whenever { keychain.upsertString(eq(key), any(), eq(0)) }.doSuspendableAnswer { saved = it.getArgument(1) }
    }

    private fun receipt(txid: String, vararg inputs: OnchainOutpoint, amount: ULong = AMOUNT) =
        OnchainPreparedReceipt(txid, inputs.toList(), ADDRESS, amount, 200uL, 2uL)

    private suspend fun admit(isMax: Boolean = true, orderId: String? = null, isTransfer: Boolean = false) =
        store.admit(
            walletId = WalletScope.default, requestId = null, orderId = orderId, address = ADDRESS, amountSats = AMOUNT,
            isMaxAmount = isMax, feeRateSatsPerVByte = 2uL, isTransfer = isTransfer, channelId = null,
            tags = emptyList(), beforeSendAttempt = {},
        )

    private suspend fun sent(): OnchainSendAttempt {
        val attempt = admit()
        store.retainPreparedReceipt(attempt.attemptId, 0, receipt(first, coinA, coinB), isRecovery = false)
        store.broadcastPreparedCandidate(attempt.attemptId, 0, first) {
            it()
            OnchainSendOutcome.Unknown(first)
        }
        return store.recordOutcome(attempt.attemptId, OnchainSendOutcome.Unknown(first), 0)
    }

    private suspend fun OnchainSendAttempt.retry(receipt: OnchainPreparedReceipt) =
        store.retainPreparedReceipt(attemptId, 0, receipt, isRecovery = true)

    @Test
    fun `each version keeps its own amount and inputs`() = test {
        val attempt = sent().retry(receipt(second, coinA, coinB, coinC))

        assertEquals(mapOf(first to AMOUNT, second to AMOUNT), attempt.candidateAmounts)
        assertEquals(setOf(coinA, coinB), attempt.inputsOf(first, stored = null))
        assertEquals(setOf(coinA, coinB, coinC), attempt.inputsOf(second, stored = null))
        assertEquals(setOf(first, second), attempt.candidateFeeRates.keys)
        assertEquals(setOf(first, second), attempt.candidateMiningFees.keys)
        assertEquals(attempt, store.current())
    }

    @Test
    fun `a retry that sent nothing leaves no trace of its version`() = test {
        val original = sent()
        original.retry(receipt(second, coinA, coinB))

        store.discardUnsubmittedRetryCandidate(original, second)

        assertEquals(original, store.current())
    }

    @Test
    fun `an older attempt keeps its first coins and leaves a later version to the wallet's details`() = test {
        val older = sent().retry(receipt(second, coinA, coinB, coinC)).copy(
            isAmountFixed = null,
            candidateAmounts = null,
            candidateInputs = null,
        )
        val third = "ef".repeat(32)

        val updated = older.withVersionOf(receipt(third, coinA, coinB))

        assertEquals(mapOf(first to AMOUNT, second to AMOUNT, third to AMOUNT), updated.candidateAmounts)
        assertEquals(setOf(coinA, coinB), updated.inputsOf(first, stored = null))
        assertNull(updated.inputsOf(second, stored = null))
        assertEquals(setOf(coinA, coinB, coinC), updated.inputsOf(second, stored = listOf(coinA, coinB, coinC)))
    }

    @Test
    fun `sending a version again does not write what it spends`() = test {
        val attempt = sent().copy(candidateInputs = emptyMap())

        // The receipt of a version that is sent again can only guess its coins when nothing tells them
        assertNull(attempt.withVersionOf(receipt(first, coinA, coinB)).inputsOf(first, stored = null))
    }

    @Test
    fun `a version whose journal and wallet details differ is unknown`() = test {
        val attempt = sent()

        assertNull(attempt.inputsOf(first, stored = listOf(coinA)))
        assertEquals(setOf(coinA, coinB), attempt.inputsOf(first, stored = listOf(coinB, coinA)))
    }

    @Test
    fun `a payment that went through as a smaller version is shown with what it paid`() = test {
        val attempt = sent().copy(
            candidateTxids = listOf(first, second),
            candidateFeeRates = mapOf(first to 2uL, second to 4uL),
            candidateAmounts = mapOf(first to AMOUNT, second to 99_000uL),
        )

        assertEquals(AMOUNT, attempt.paidSats)
        assertEquals(99_000uL, attempt.copy(txid = second, evidence = OnchainSendEvidence.Accepted).paidSats)
        assertEquals(AMOUNT, attempt.copy(txid = first, evidence = OnchainSendEvidence.Observed).paidSats)
    }

    @Test
    fun `a smaller version keeps the asked amount, and no later one pays more`() = test {
        val smaller = sent().retry(receipt(second, coinA, amount = 99_000uL))
        assertEquals(AMOUNT, smaller.amountSats)
        assertEquals(99_000uL, smaller.newestAmountSats)
        assertEquals(mapOf(first to AMOUNT, second to 99_000uL), smaller.candidateAmounts)

        val third = "ef".repeat(32)
        for (amount in listOf(AMOUNT, 99_001uL)) {
            assertFailsWith<IllegalArgumentException> { smaller.retry(receipt(third, coinA, coinB, amount = amount)) }
        }
        assertEquals(98_000uL, smaller.retry(receipt(third, coinA, amount = 98_000uL)).newestAmountSats)
    }

    @Test
    fun `a version that is sent again pays its own amount`() = test {
        val smaller = sent().retry(receipt(second, coinA, amount = 99_000uL))

        assertFailsWith<IllegalArgumentException> { smaller.retry(receipt(first, coinA, coinB, amount = 99_000uL)) }
        val again = smaller.retry(receipt(first, coinA, coinB))
        assertEquals(smaller.candidateAmounts, again.candidateAmounts)
        assertEquals(smaller.candidateInputs, again.candidateInputs)
    }

    @Test
    fun `a version that could confirm beside another is not kept`() = test {
        val smaller = sent().retry(receipt(second, coinA, amount = 99_000uL))
        val third = "ef".repeat(32)
        val refused = listOf(
            receipt(third, coinB, amount = 98_000uL),
            receipt(third, coinA, coinC, amount = 98_000uL),
        )
        for (receipt in refused) {
            assertFailsWith<IllegalArgumentException> { smaller.retry(receipt) }
        }
        assertEquals(smaller, store.current())
    }

    @Test
    fun `a fixed amount is not kept as a smaller version`() = test {
        val attempt = admit(orderId = "order")
        store.retainPreparedReceipt(attempt.attemptId, 0, receipt(first, coinA, coinB), isRecovery = false)
        val sent = store.recordOutcome(attempt.attemptId, OnchainSendOutcome.Unknown(first), 0)

        assertFailsWith<IllegalArgumentException> { sent.retry(receipt(second, coinA, coinB, amount = 99_000uL)) }
    }

    @Test
    fun `only a payment of everything that is no transfer may get smaller`() = test {
        val max = admit()

        assertFalse(max.hasFixedAmount)
        assertTrue(max.copy(isAmountFixed = true).hasFixedAmount)
        assertTrue(max.copy(isAmountFixed = null, isMaxAmount = false).hasFixedAmount)
        assertFalse(max.copy(isAmountFixed = null).hasFixedAmount)
        assertTrue(max.copy(isTransfer = true).hasFixedAmount)
        assertTrue(max.copy(orderId = "order").hasFixedAmount)
    }

    @Test
    fun `a transfer to spending is admitted with a fixed amount`() = test {
        assertEquals(true, admit(isTransfer = true).isAmountFixed)
    }

    @Test
    fun `only what is sent as everything is stored with an amount that is not fixed`() = test {
        assertEquals(false, admit().isAmountFixed)
        saved = null
        // Also the maximum the user chose, when it is sent as an amount
        assertEquals(true, admit(isMax = false).isAmountFixed)
    }

    /** [sent] with a smaller second version whose amount, or coins, the journal lost, as after a damaged backup. */
    private suspend fun lost(change: (OnchainSendAttempt) -> OnchainSendAttempt): OnchainSendAttempt =
        change(sent().retry(receipt(second, coinA, amount = 99_000uL))).also { saved = Json.encodeToString(it) }

    @Test
    fun `an amount the journal lost is not taken for the asked one`() = test {
        val attempt = lost { it.copy(candidateAmounts = mapOf(first to AMOUNT)) }
        val third = "ef".repeat(32)

        assertNull(attempt.newestAmountSats)
        assertFailsWith<IllegalArgumentException> { attempt.retry(receipt(third, coinA, coinB, amount = 100_001uL)) }
        // A smaller amount pays its fee from the original coins only, here too
        assertFailsWith<IllegalArgumentException> {
            attempt.retry(receipt(third, coinA, coinB, coinC, amount = 98_000uL))
        }
        assertEquals(attempt, store.current())
        val whole = attempt.retry(receipt(third, coinA, coinB))
        assertEquals(AMOUNT, whole.newestAmountSats)

        // Every version of a payment that is not of everything pays the asked amount
        assertEquals(AMOUNT, attempt.copy(isMaxAmount = false).newestAmountSats)
    }

    @Test
    fun `next to a version whose coins the journal lost every original coin is needed`() = test {
        val attempt = lost { it.copy(candidateInputs = mapOf(first to listOf(coinA, coinB))) }
        val third = "ef".repeat(32)

        assertFailsWith<IllegalArgumentException> { attempt.retry(receipt(third, coinA, amount = 98_000uL)) }
        assertFalse(releaseOutbids(receipt(third, coinA).copy(miningFeeSats = 900uL), attempt))
        assertTrue(releaseOutbids(receipt(third, coinA, coinB).copy(miningFeeSats = 900uL), attempt))
        assertEquals(98_000uL, attempt.retry(receipt(third, coinA, coinB, amount = 98_000uL)).newestAmountSats)
    }

    @Test
    fun `a cancel that was not sent leaves no record, and a changed attempt keeps its own`() = test {
        val original = sent()
        val waiting = requireNotNull(store.recordRelease(original, "77".repeat(32), waitsForBlock = true))

        store.forgetRelease(waiting.copy(tags = listOf("other")))
        assertEquals(waiting, store.current())

        store.forgetRelease(waiting)
        assertEquals(original, store.current())
    }

    @Test
    fun `a restore over an attempt whose cancel waits keeps the cancel`() = test {
        val original = sent()
        val waiting = requireNotNull(store.recordRelease(original, "77".repeat(32), waitsForBlock = true))

        store.restoreActive(original.copy(restoredFromBackup = true))

        val restored = requireNotNull(store.current())
        assertEquals(waiting.releaseTxid, restored.releaseTxid)
        assertTrue(restored.releaseWaitsForBlock && restored.restoredFromBackup)
    }

    private companion object {
        const val ADDRESS = "bcrt1qrecipient"
        const val AMOUNT = 100_000uL
    }
}
