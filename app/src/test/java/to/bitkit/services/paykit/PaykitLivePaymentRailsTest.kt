package to.bitkit.services.paykit

import com.synonym.bitkitcore.LnurlPayData
import org.junit.Test
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendEvidence
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PaykitLivePaymentRailsTest {
    companion object {
        private val TXID = "cc".repeat(32)
        private val REPLACEMENT = "dd".repeat(32)
    }

    private fun lnurl(minSendable: ULong, maxSendable: ULong) = LnurlPayData(
        uri = "lnurl1payee",
        callback = "https://example.com/pay",
        minSendable = minSendable,
        maxSendable = maxSendable,
        metadataStr = "[]",
        commentAllowed = null,
        allowsNostr = false,
        nostrPubkey = null,
    )

    @Test
    fun `an lnurl accepts exactly the routed millisats within its limits`() {
        val data = lnurl(minSendable = 1_000uL, maxSendable = 2_000_000uL)

        assertTrue(PaykitLivePaymentRails.lnurlAccepts(data, 1_000uL))
        assertTrue(PaykitLivePaymentRails.lnurlAccepts(data, 2_000_000uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 999uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 2_000_001uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(lnurl(0uL, 1_000uL), 0uL))
    }

    @Test
    fun `an lnurl fixed to a fraction of a sat takes no whole-sat amount around it`() {
        val data = lnurl(minSendable = 500_500uL, maxSendable = 500_500uL)

        assertTrue(PaykitLivePaymentRails.lnurlAccepts(data, 500_500uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 500_000uL))
        assertFalse(PaykitLivePaymentRails.lnurlAccepts(data, 501_000uL))
    }

    @Test
    fun `a savings send the journal holds is settled by its evidence`() {
        val pending = attempt(txid = TXID, candidates = listOf(TXID))

        assertEquals(PaykitRailOnchainStatus.Pending, PaykitLivePaymentRails.savingsStatus(TXID, pending, null))
        assertEquals(
            PaykitRailOnchainStatus.Sent(REPLACEMENT),
            PaykitLivePaymentRails.savingsStatus(
                TXID,
                attempt(REPLACEMENT, listOf(TXID, REPLACEMENT), evidence = OnchainSendEvidence.Accepted),
                null,
            ),
        )
    }

    @Test
    fun `a released savings send fails once the wallet no longer knows it`() {
        val other = attempt(txid = REPLACEMENT, candidates = listOf(REPLACEMENT))

        assertEquals(PaykitRailOnchainStatus.Pending, PaykitLivePaymentRails.savingsStatus(TXID, other, null))
        assertEquals(PaykitRailOnchainStatus.Failed, PaykitLivePaymentRails.savingsStatus(TXID, null, emptyList()))
        assertEquals(
            PaykitRailOnchainStatus.Pending,
            PaykitLivePaymentRails.savingsStatus(TXID, null, listOf(payment(ConfirmationStatus.Unconfirmed))),
        )
        assertEquals(
            PaykitRailOnchainStatus.Sent(TXID),
            PaykitLivePaymentRails.savingsStatus(
                TXID,
                null,
                listOf(payment(ConfirmationStatus.Confirmed("00".repeat(32), height = 1u, timestamp = 1uL))),
            ),
        )
    }

    private fun attempt(
        txid: String,
        candidates: List<String>,
        evidence: OnchainSendEvidence = OnchainSendEvidence.Pending,
    ) = OnchainSendAttempt(
        walletId = "wallet",
        attemptId = "send",
        requestId = null,
        orderId = null,
        address = "bcrt1qpayee",
        amountSats = 1_000uL,
        isMaxAmount = false,
        feeRateSatsPerVByte = 2uL,
        isTransfer = false,
        channelId = null,
        tags = emptyList(),
        evidence = evidence,
        txid = txid,
        candidateTxids = candidates,
    )

    private fun payment(status: ConfirmationStatus) = PaymentDetails(
        id = TXID,
        kind = PaymentKind.Onchain(txid = TXID, status = status),
        amountMsat = 1_000_000uL,
        feePaidMsat = null,
        direction = PaymentDirection.OUTBOUND,
        status = PaymentStatus.PENDING,
        latestUpdateTimestamp = 0uL,
    )
}
