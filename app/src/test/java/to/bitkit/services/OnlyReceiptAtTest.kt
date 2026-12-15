package to.bitkit.services

import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import org.junit.Test
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OnlyReceiptAtTest : BaseUnitTest() {
    private companion object {
        const val ADDRESS = "bcrt1qfn50lqawrce0evh66qrnlt8j447lwmeyqp5gmd"
        const val ROW_SECS = 1_765_000_000uL
        const val DAY_SECS = 86_400uL
        const val WALLET_ID = "wallet0"
    }

    @Test
    fun `a receipt in a block shortly before the row matches`() {
        assertEquals("paid", onlyReceiptAt(row(ROW_SECS), listOf(receipt("paid", ROW_SECS - 30uL * 60uL))))
    }

    @Test
    fun `a receipt from an earlier request at a reused address does not match`() {
        val old = receipt("earlier", ROW_SECS - 3uL * DAY_SECS)
        assertNull(onlyReceiptAt(row(ROW_SECS), listOf(old)))
        assertEquals("paid", onlyReceiptAt(row(ROW_SECS), listOf(old, receipt("paid", ROW_SECS + 600uL))))
    }

    @Test
    fun `a row in milliseconds compares in seconds`() {
        val rowMillis = row(ROW_SECS * 1000uL)
        assertEquals("paid", onlyReceiptAt(rowMillis, listOf(receipt("paid", ROW_SECS + 600uL))))
        assertNull(onlyReceiptAt(rowMillis, listOf(receipt("earlier", ROW_SECS - 3uL * DAY_SECS))))
    }

    @Test
    fun `two receipts after the row leave the payment unknown`() {
        val receipts = listOf(receipt("a", ROW_SECS + 60uL), receipt("b", ROW_SECS + 120uL))
        assertNull(onlyReceiptAt(row(ROW_SECS), receipts))
    }

    @Test
    fun `a send row never matches a receipt`() {
        assertNull(onlyReceiptAt(row(ROW_SECS).copy(isReceive = false), listOf(receipt("paid", ROW_SECS))))
    }

    private fun row(createdAt: ULong) = PreActivityMetadata(
        walletId = WALLET_ID,
        paymentId = "request",
        createdAt = createdAt,
        tags = listOf("rent"),
        paymentHash = null,
        txId = null,
        address = ADDRESS,
        isReceive = true,
        feeRate = 0u,
        isTransfer = false,
        channelId = null,
    )

    private fun receipt(id: String, timestamp: ULong) = OnchainActivity(
        walletId = WALLET_ID,
        id = id,
        txType = PaymentType.RECEIVED,
        txId = id,
        value = 1000uL,
        fee = 1uL,
        feeRate = 1uL,
        address = ADDRESS,
        confirmed = true,
        timestamp = timestamp,
        isBoosted = false,
        boostTxIds = emptyList(),
        isTransfer = false,
        doesExist = true,
        confirmTimestamp = null,
        channelId = null,
        transferTxId = null,
        contact = null,
        createdAt = null,
        updatedAt = null,
        seenAt = null,
    )
}
