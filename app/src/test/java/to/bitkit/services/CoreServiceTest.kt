package to.bitkit.services

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.CrossChainTransferStatus
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import org.junit.Test
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import to.bitkit.data.PaykitSwapHold
import to.bitkit.ext.create
import to.bitkit.repositories.CrossChainTransferRecordStatus
import to.bitkit.repositories.toCore
import to.bitkit.repositories.toCrossChainTransfer
import to.bitkit.test.UsdtSpendingFixtures
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreServiceTest {

    @Test
    fun `merge hw snapshot keeps one transfer row for the same transaction`() {
        val existing = activity(
            id = "transfer",
            isTransfer = true,
            channelId = "channel",
            transferTxId = "funding",
        )
        val incoming = activity(id = "transfer")

        val result = mergePlan(existing = listOf(existing), incoming = listOf(incoming))

        assertTrue(result.toDelete.isEmpty())
        assertEquals(1, result.toUpsert.size)
        val merged = result.toUpsert.single() as Activity.Onchain
        assertTrue(merged.v1.isTransfer)
        assertEquals("channel", merged.v1.channelId)
        assertEquals("funding", merged.v1.transferTxId)
    }

    @Test
    fun `merge hw snapshot deletes only stale non-transfer rows`() {
        val stale = activity(id = "stale")
        val transfer = activity(id = "transfer", isTransfer = true)
        val incoming = activity(id = "current")

        val result = mergePlan(
            existing = listOf(stale, transfer),
            incoming = listOf(incoming),
        )

        assertEquals(listOf(stale), result.toDelete)
        assertEquals(listOf(incoming), result.toUpsert)
        assertFalse(result.toDelete.single().v1.isTransfer)
    }

    @Test
    fun `merge hw snapshot keeps locally created pending send until watcher reports it`() {
        val pendingSend = activity(id = "pendingSend").let {
            Activity.Onchain(
                it.v1.copy(
                    txType = PaymentType.SENT,
                    confirmed = false,
                    createdAt = 100_000uL,
                )
            )
        }

        val result = mergePlan(
            existing = listOf(pendingSend),
            incoming = emptyList(),
        )

        assertTrue(result.toDelete.isEmpty())
    }

    @Test
    fun `merge hw snapshot deletes expired pending send missing from snapshot`() {
        val pendingSend = activity(id = "pendingSend").let {
            Activity.Onchain(
                it.v1.copy(
                    txType = PaymentType.SENT,
                    confirmed = false,
                    createdAt = 1uL,
                )
            )
        }

        val result = mergePlan(existing = listOf(pendingSend), incoming = emptyList())

        assertEquals(listOf(pendingSend), result.toDelete)
    }

    @Test
    fun `merge hw snapshot recovers transfer from known funding tx when no stored row remains`() {
        val result = mergePlan(
            existing = emptyList(),
            incoming = listOf(activity(id = "fundingTx")),
            transferChannelIdsByFundingTxId = mapOf("fundingTx" to "channel-1"),
        )

        val recovered = result.upserted("fundingTx")
        assertEquals(true, recovered?.isTransfer)
        assertEquals("channel-1", recovered?.channelId)
    }

    @Test
    fun `merge hw snapshot leaves unrelated transaction unmarked`() {
        val result = mergePlan(
            existing = emptyList(),
            incoming = listOf(activity(id = "someOtherTx")),
            transferChannelIdsByFundingTxId = mapOf("fundingTx" to "channel-1"),
        )

        val untouched = result.upserted("someOtherTx")
        assertEquals(false, untouched?.isTransfer)
        assertNull(untouched?.channelId)
    }

    @Test
    fun `merge hw snapshot keeps stored channel id over recovered channel id`() {
        val result = mergePlan(
            existing = listOf(activity(id = "fundingTx", isTransfer = true, channelId = "stored-channel")),
            incoming = listOf(activity(id = "fundingTx")),
            transferChannelIdsByFundingTxId = mapOf("fundingTx" to "channel-1"),
        )

        val merged = result.upserted("fundingTx")
        assertEquals(true, merged?.isTransfer)
        assertEquals("stored-channel", merged?.channelId)
    }

    @Test
    fun `merge hw snapshot keeps stored contact`() {
        val result = mergePlan(
            existing = listOf(activityWithContact(id = "tx", contact = "pubky-contact")),
            incoming = listOf(activity(id = "tx")),
        )

        assertEquals("pubky-contact", result.upserted("tx")?.contact)
    }

    @Test
    fun `merge hw snapshot keeps stored seen timestamp`() {
        val result = mergePlan(
            existing = listOf(Activity.Onchain(activity(id = "tx").v1.copy(seenAt = 42uL))),
            incoming = listOf(activity(id = "tx")),
        )

        assertEquals(42uL, result.upserted("tx")?.seenAt)
    }

    @Test
    fun `merge hw snapshot fills missing channel id on stored transfer`() {
        val result = mergePlan(
            existing = listOf(activity(id = "fundingTx", isTransfer = false, channelId = null)),
            incoming = listOf(activity(id = "fundingTx")),
            transferChannelIdsByFundingTxId = mapOf("fundingTx" to "channel-1"),
        )

        val merged = result.upserted("fundingTx")
        assertEquals(true, merged?.isTransfer)
        assertEquals("channel-1", merged?.channelId)
    }

    @Test
    fun `merge hw snapshot recovers transfer matching on tx id not activity id`() {
        val result = mergePlan(
            existing = emptyList(),
            incoming = listOf(activity(id = "rebuilt-activity-id", txId = "fundingTx")),
            transferChannelIdsByFundingTxId = mapOf("fundingTx" to "channel-1"),
        )

        val recovered = result.upserted("rebuilt-activity-id")
        assertEquals(true, recovered?.isTransfer)
        assertEquals("channel-1", recovered?.channelId)
    }

    @Test
    fun `merge hw snapshot leaves activities unchanged without known transfers`() {
        val result = mergePlan(existing = emptyList(), incoming = listOf(activity(id = "fundingTx")))

        val untouched = result.upserted("fundingTx")
        assertEquals(false, untouched?.isTransfer)
        assertNull(untouched?.channelId)
    }

    @Test
    fun `merge hw snapshot leaves lightning activities untouched`() {
        val lightning = lightningActivity(id = "fundingTx")

        val result = mergePlan(
            existing = emptyList(),
            incoming = listOf(lightning),
            transferChannelIdsByFundingTxId = mapOf("fundingTx" to "channel-1"),
        )

        assertEquals(listOf(lightning), result.toUpsert)
    }

    @Test
    fun `payment update refreshes amount fee preimage and status on successful retry`() {
        val failed = failedSend(value = 300_000uL, fee = 5uL, preimage = null)

        val result = failed.withPaymentUpdate(
            payment = payment(amountMsat = 22_000uL, feePaidMsat = 1_999uL, latestUpdateTimestamp = 200uL),
            kind = bolt11(preimage = "preimage"),
            state = PaymentState.SUCCEEDED,
            contact = "contact",
        )

        assertEquals(22uL, result.value)
        assertEquals(1uL, result.fee)
        assertEquals("preimage", result.preimage)
        assertEquals(PaymentState.SUCCEEDED, result.status)
        assertEquals(200uL, result.updatedAt)
        assertEquals("contact", result.contact)
    }

    @Test
    fun `payment update keeps untouched fields of the existing row`() {
        val failed = failedSend(value = 300_000uL, fee = 5uL, preimage = null)

        val result = failed.withPaymentUpdate(
            payment = payment(amountMsat = 22_000uL, feePaidMsat = 1_000uL, latestUpdateTimestamp = 200uL),
            kind = bolt11(preimage = "preimage", bolt11 = "other-invoice"),
            state = PaymentState.SUCCEEDED,
            contact = null,
        )

        assertEquals(failed.id, result.id)
        assertEquals(failed.txType, result.txType)
        assertEquals(failed.timestamp, result.timestamp)
        assertEquals(failed.invoice, result.invoice)
        assertEquals(failed.seenAt, result.seenAt)
        assertEquals(failed.createdAt, result.createdAt)
    }

    @Test
    fun `payment update keeps prior fee when fee paid is unknown`() {
        val result = failedSend(fee = 5uL).withPaymentUpdate(
            payment = payment(feePaidMsat = null),
            kind = bolt11(),
            state = PaymentState.SUCCEEDED,
            contact = null,
        )

        assertEquals(5uL, result.fee)
    }

    @Test
    fun `payment update keeps prior value when amount is unknown`() {
        val result = failedSend(value = 300_000uL).withPaymentUpdate(
            payment = payment(amountMsat = null),
            kind = bolt11(),
            state = PaymentState.SUCCEEDED,
            contact = null,
        )

        assertEquals(300_000uL, result.value)
    }

    @Test
    fun `payment update keeps prior preimage when retry has none`() {
        val result = failedSend(preimage = "old-preimage").withPaymentUpdate(
            payment = payment(),
            kind = bolt11(preimage = null),
            state = PaymentState.PENDING,
            contact = null,
        )

        assertEquals("old-preimage", result.preimage)
    }

    @Test
    fun `payment update keeps prior message when description is a description hash`() {
        val result = failedSend(message = "lnurl comment").withPaymentUpdate(
            payment = payment(),
            kind = bolt11(description = "a".repeat(64)),
            state = PaymentState.SUCCEEDED,
            contact = null,
        )

        assertEquals("lnurl comment", result.message)
    }

    @Test
    fun `payment update keeps prior message when description differs`() {
        val result = failedSend(message = "coffee").withPaymentUpdate(
            payment = payment(),
            kind = bolt11(description = "tea"),
            state = PaymentState.SUCCEEDED,
            contact = null,
        )

        assertEquals("coffee", result.message)
    }

    @Test
    fun `pending message fills an empty message`() {
        val result = failedSend(message = "").withPendingMessage(pendingMessage = "thanks", description = null)

        assertEquals("thanks", result.message)
    }

    @Test
    fun `pending message replaces the description hash reported by LDK`() {
        val descriptionHash = "a".repeat(64)
        val created = failedSend(message = descriptionHash)

        val result = created.withPendingMessage(pendingMessage = "thanks", description = descriptionHash)

        assertEquals("thanks", result.message)
    }

    @Test
    fun `pending message keeps a stored message that differs from the description`() {
        val result = failedSend(message = "coffee").withPendingMessage(
            pendingMessage = "thanks",
            description = "a".repeat(64),
        )

        assertEquals("coffee", result.message)
    }

    @Test
    fun `stored note fills an empty message or replaces a description hash`() {
        assertEquals("lunch", failedSend(message = "").withStoredNote("lunch").message)
        assertEquals("lunch", failedSend(message = "a".repeat(64)).withStoredNote("lunch").message)
    }

    @Test
    fun `stored note keeps an invoice description and skips a description hash`() {
        assertEquals("tea", failedSend(message = "tea").withStoredNote("lunch").message)
        assertEquals("", failedSend(message = "").withStoredNote("b".repeat(64)).message)
    }

    @Test
    fun `a payment of an invoice with no description takes its request's note, and keeps one it has`() {
        val received = failedSend(message = "").copy(txType = PaymentType.RECEIVED, status = PaymentState.SUCCEEDED)
        val noted = received.withRequestNote("Dinner")

        assertEquals("Dinner", noted.message)
        assertEquals("Dinner", noted.withPaymentUpdate(payment(), bolt11(), PaymentState.SUCCEEDED, null).message)
        assertEquals("Dinner", noted.withRequestNote("Other").message)
        assertEquals("Dinner", failedSend(message = "").withRequestNote("Dinner").message)
    }

    @Test
    fun `a swap hold shows the delivered amount, the rest as fee, and the payment's note`() {
        val description = "pubky-swap reverse f3fd5a9e"
        val hold = PaykitSwapHold(deliveredSats = 20_000uL, note = "Swap")

        val result = failedSend(value = 20_986uL, fee = 2uL, message = description).withSwapHold(hold, description)

        assertEquals(20_000uL, result.value)
        assertEquals(988uL, result.fee)
        assertEquals("Swap", result.message)
        assertEquals(result, result.withSwapHold(hold, description))
    }

    @Test
    fun `a swap hold row synced again without a routing fee counts the swap fee once`() {
        val description = "pubky-swap reverse f3fd5a9e"
        val hold = PaykitSwapHold(deliveredSats = 20_000uL, note = "Swap")
        val stored = failedSend(value = 20_986uL, fee = 2uL, message = description).withSwapHold(hold, description)

        val result = stored.withoutSwapHold(hold, grossSats = 20_986uL).withPaymentUpdate(
            payment = payment(amountMsat = 20_986_000uL, feePaidMsat = null),
            kind = bolt11(description = description),
            state = PaymentState.FAILED,
            contact = null,
        ).withSwapHold(hold, description)

        assertEquals(20_000uL, result.value)
        assertEquals(988uL, result.fee)
        assertEquals("Swap", result.message)
    }

    @Test
    fun `a swap hold without a note drops the provider's text, and other payments stay as they are`() {
        val description = "pubky-swap reverse f3fd5a9e"
        val send = failedSend(value = 20_986uL, message = description)

        assertEquals("", send.withSwapHold(PaykitSwapHold(deliveredSats = 20_000uL), description).message)
        assertEquals(send, send.withSwapHold(hold = null, description = description))
    }

    @Test
    fun `a pending usdt send takes the settled delivery another device stored`() {
        val stored = usdtSend(PaymentState.SUCCEEDED, CrossChainTransferRecordStatus.COMPLETED, "9800000", "0xabc")
        val local = usdtSend(PaymentState.PENDING, CrossChainTransferRecordStatus.PENDING)

        val merged = assertNotNull(local.withSettledUsdtDelivery(stored))

        assertEquals(PaymentState.SUCCEEDED, merged.status)
        assertEquals(CrossChainTransferStatus.COMPLETED, merged.crossChain?.status)
        assertEquals("9800000", merged.crossChain?.deliveredAmount)
        assertEquals("0xabc", merged.crossChain?.txHash)
    }

    @Test
    fun `a settled usdt send never takes a pending or another delivery`() {
        val settled = usdtSend(PaymentState.SUCCEEDED, CrossChainTransferRecordStatus.COMPLETED, "9800000", "0xabc")
        val pending = usdtSend(PaymentState.PENDING, CrossChainTransferRecordStatus.PENDING)

        assertNull(settled.withSettledUsdtDelivery(pending))
        assertNull(settled.withSettledUsdtDelivery(settled))
        assertNull(
            usdtSend(PaymentState.PENDING, CrossChainTransferRecordStatus.PENDING, orderId = "other")
                .withSettledUsdtDelivery(settled)
        )
    }

    @Test
    fun `a delivered usdt send still pending takes the stored status and the transaction it lacks`() {
        val stored = usdtSend(PaymentState.SUCCEEDED, CrossChainTransferRecordStatus.COMPLETED, "9800000", "0xabc")
        val local = usdtSend(PaymentState.PENDING, CrossChainTransferRecordStatus.COMPLETED, "9800000")

        val merged = assertNotNull(local.withSettledUsdtDelivery(stored))

        assertEquals(PaymentState.SUCCEEDED, merged.status)
        assertEquals("0xabc", merged.crossChain?.txHash)
    }

    @Test
    fun `missing pending message keeps the stored message`() {
        val descriptionHash = "a".repeat(64)
        val created = failedSend(message = descriptionHash)

        assertEquals(created, created.withPendingMessage(pendingMessage = null, description = descriptionHash))
        assertEquals(created, created.withPendingMessage(pendingMessage = " ", description = descriptionHash))
    }

    @Test
    fun `confirmation with block time before first seen lowers timestamp to block time`() {
        val pending = activity(id = "tx").v1.copy(timestamp = 2_000uL)

        val result = pending.withConfirmation(isConfirmed = true, confirmTimestamp = 1_500uL)

        assertTrue(result.confirmed)
        assertEquals(1_500uL, result.timestamp)
        assertEquals(1_500uL, result.confirmTimestamp)
        assertTrue(checkNotNull(result.confirmTimestamp) >= result.timestamp)
    }

    @Test
    fun `confirmation with block time after first seen keeps timestamp`() {
        val pending = activity(id = "tx").v1.copy(timestamp = 2_000uL)

        val result = pending.withConfirmation(isConfirmed = true, confirmTimestamp = 2_500uL)

        assertTrue(result.confirmed)
        assertEquals(2_000uL, result.timestamp)
        assertEquals(2_500uL, result.confirmTimestamp)
    }

    @Test
    fun `unconfirmed update keeps timestamp`() {
        val pending = activity(id = "tx").v1.copy(timestamp = 2_000uL)

        val result = pending.withConfirmation(isConfirmed = false, confirmTimestamp = null)

        assertFalse(result.confirmed)
        assertEquals(2_000uL, result.timestamp)
        assertNull(result.confirmTimestamp)
    }

    private fun mergePlan(
        existing: List<Activity.Onchain>,
        incoming: List<Activity>,
        currentTimestamp: ULong = 100_000uL,
        transferChannelIdsByFundingTxId: Map<String, String> = emptyMap(),
    ) = mergeHwSnapshot(
        existing = existing,
        incoming = incoming,
        currentTimestamp = currentTimestamp,
        transferChannelIdsByFundingTxId = transferChannelIdsByFundingTxId,
    )

    private fun HwSnapshotMerge.upserted(id: String): OnchainActivity? =
        toUpsert.filterIsInstance<Activity.Onchain>().firstOrNull { it.v1.id == id }?.v1

    private fun activity(
        id: String,
        txId: String = id,
        isTransfer: Boolean = false,
        channelId: String? = null,
        transferTxId: String? = null,
    ) = Activity.Onchain(
        OnchainActivity.create(
            walletId = "hardware-wallet",
            id = id,
            txType = PaymentType.RECEIVED,
            txId = txId,
            value = 1uL,
            fee = 0uL,
            address = "",
            timestamp = 1uL,
            isTransfer = isTransfer,
            channelId = channelId,
            transferTxId = transferTxId,
        )
    )

    private fun activityWithContact(id: String, contact: String) = Activity.Onchain(
        activity(id).v1.copy(contact = contact)
    )

    private fun lightningActivity(id: String) = Activity.Lightning(
        LightningActivity.create(
            walletId = "hardware-wallet",
            id = id,
            txType = PaymentType.RECEIVED,
            status = PaymentState.SUCCEEDED,
            value = 1uL,
            invoice = "",
            timestamp = 1uL,
        )
    )

    private fun usdtSend(
        status: PaymentState,
        delivery: CrossChainTransferRecordStatus,
        delivered: String? = null,
        txHash: String? = null,
        orderId: String = "order-1",
    ) = LightningActivity.create(
        walletId = "wallet",
        id = "usdt-send",
        txType = PaymentType.SENT,
        status = status,
        value = 10_000uL,
        invoice = "ethereum:0x1111111111111111111111111111111111111111",
        timestamp = 100uL,
        crossChain = UsdtSpendingFixtures.orchestra().toCrossChainTransfer(null)
            .copy(orderId = orderId, status = delivery, deliveredAmount = delivered, txHash = txHash)
            .toCore(),
    )

    private fun failedSend(
        value: ULong = 300_000uL,
        fee: ULong = 0uL,
        message: String = "",
        preimage: String? = null,
    ) = LightningActivity.create(
        walletId = "wallet",
        id = "payment-hash",
        txType = PaymentType.SENT,
        status = PaymentState.FAILED,
        value = value,
        invoice = "invoice",
        timestamp = 100uL,
        fee = fee,
        message = message,
        preimage = preimage,
        seenAt = 150uL,
    )

    private fun payment(
        amountMsat: ULong? = 22_000uL,
        feePaidMsat: ULong? = 1_000uL,
        latestUpdateTimestamp: ULong = 200uL,
    ) = PaymentDetails(
        id = "payment-hash",
        kind = bolt11(),
        amountMsat = amountMsat,
        feePaidMsat = feePaidMsat,
        direction = PaymentDirection.OUTBOUND,
        status = PaymentStatus.SUCCEEDED,
        latestUpdateTimestamp = latestUpdateTimestamp,
    )

    private fun bolt11(
        preimage: String? = null,
        description: String? = null,
        bolt11: String? = "invoice",
    ) = PaymentKind.Bolt11(
        hash = "payment-hash",
        preimage = preimage,
        secret = null,
        description = description,
        bolt11 = bolt11,
    )
}
