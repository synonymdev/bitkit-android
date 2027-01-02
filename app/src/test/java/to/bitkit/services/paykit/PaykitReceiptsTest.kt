package to.bitkit.services.paykit

import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.WalletException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import kotlin.test.assertEquals

class PaykitReceiptsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val wallet = mock<NativeWallet>()
    private lateinit var sut: PaykitReceipts

    @Before
    fun setUp() {
        sut = createSut()
    }

    private fun createSut() = PaykitReceipts(
        PaykitJsonFile(File(folder.root, "receipts.json"), ListSerializer(PaykitReceipt.serializer())) { emptyList() },
    )

    private suspend fun PaykitReceipts.status(payment: String) = statuses.first()[payment]

    @Test
    fun `a receipt reads sending until the payer's inbox took it, and is known again after a restart`() = runTest {
        sut.add("msg", listOf("HASH", "TXID"))
        sut.add("msg", listOf("other"))
        assertEquals(
            mapOf("hash" to PaykitReceiptStatus.SENDING, "txid" to PaykitReceiptStatus.SENDING),
            sut.statuses.first(),
        )

        whenever(wallet.messageDelivery("msg")).thenReturn(MessageDelivery.Accepted(1uL))
        sut.refresh(wallet)

        assertEquals(PaykitReceiptStatus.SENT, sut.status("hash"))
        assertEquals(PaykitReceiptStatus.SENT, createSut().status("txid"))
    }

    @Test
    fun `a receipt that stopped reads failed and one Paykit no longer knows of shows nothing`() = runTest {
        sut.add("stopped", listOf("one"))
        sut.add("forgotten", listOf("two"))
        val failed = mock<MessageDelivery.Failed>()
        whenever(wallet.messageDelivery("stopped")).thenReturn(failed)
        whenever(wallet.messageDelivery("forgotten")).thenReturn(null)

        sut.refresh(wallet)

        assertEquals(mapOf("one" to PaykitReceiptStatus.FAILED), sut.statuses.first())
        // It stays for the backup, as nothing says that it wasn't sent.
        assertEquals(listOf(PaykitReceipt(listOf("two"), "forgotten", PaykitReceiptStatus.UNKNOWN)), createSut().sent())
    }

    @Test
    fun `a restored unknown receipt whose payment the backup lists as sent is sent at once`() = runTest {
        sut.restore(listOf("one"), listOf(PaykitReceipt(listOf("one"), "msg", PaykitReceiptStatus.UNKNOWN)))

        assertEquals(PaykitReceiptStatus.SENT, sut.status("one"))
    }

    // "x" paid the first request in full and a part of the second, "y" the rest of the second.
    @Test
    fun `a payment listed as sent doesn't say that a receipt for it and another payment was sent`() = runTest {
        sut.restore(listOf("x"), listOf(PaykitReceipt(listOf("x", "y"), "second", PaykitReceiptStatus.UNKNOWN)))

        assertEquals(mapOf("x" to PaykitReceiptStatus.SENT), sut.statuses.first())
        assertEquals(listOf("x"), sut.sent().filter { it.status == PaykitReceiptStatus.SENT }.flatMap { it.payments })
    }

    @Test
    fun `a receipt added after a restore that lists only a part of its payments is not sent yet`() = runTest {
        sut.restore(listOf("x"))

        sut.add("second", listOf("x", "y"))

        assertEquals(PaykitReceiptStatus.SENDING, sut.status("y"))
        assertEquals(PaykitReceiptStatus.SENT, sut.status("x"))
    }

    @Test
    fun `a payment listed as sent stays so beside a receipt for it that failed`() = runTest {
        sut.restore(listOf("x"))
        sut.add("second", listOf("x", "y"))
        val failed = mock<MessageDelivery.Failed>()
        whenever(wallet.messageDelivery("second")).thenReturn(failed)

        sut.refresh(wallet)

        assertEquals(mapOf("x" to PaykitReceiptStatus.SENT, "y" to PaykitReceiptStatus.FAILED), sut.statuses.first())
    }

    @Test
    fun `a restored sent payment shows as sent beside a receipt here that failed`() = runTest {
        sut.add("here", listOf("x", "y"))
        val failed = mock<MessageDelivery.Failed>()
        whenever(wallet.messageDelivery("here")).thenReturn(failed)
        sut.refresh(wallet)

        sut.restore(listOf("x"), listOf(PaykitReceipt(listOf("x", "z"), "there", PaykitReceiptStatus.UNKNOWN)))

        assertEquals(mapOf("x" to PaykitReceiptStatus.SENT, "y" to PaykitReceiptStatus.FAILED), sut.statuses.first())
        assertEquals(listOf("x"), sut.sent().filter { it.status == PaykitReceiptStatus.SENT }.flatMap { it.payments })
    }

    @Test
    fun `a backup that knows an unknown receipt as sent shows it as sent`() = runTest {
        sut.add("by-message", listOf("one"))
        sut.add("by-payment", listOf("two"))
        sut.add("unheard", listOf("three"))
        whenever(wallet.messageDelivery(any())).thenReturn(null)
        sut.refresh(wallet)

        sut.restore(listOf("TWO"), listOf(PaykitReceipt(listOf("one"), "by-message", PaykitReceiptStatus.SENT)))

        assertEquals(
            mapOf("one" to PaykitReceiptStatus.SENT, "two" to PaykitReceiptStatus.SENT),
            sut.statuses.first(),
        )
    }

    @Test
    fun `a delivery that can't be read leaves the receipt as it was, and a settled one is not read again`() = runTest {
        sut.add("msg", listOf("hash"))
        whenever(wallet.messageDelivery("msg")).thenThrow(WalletException.Closed())
        sut.refresh(wallet)
        assertEquals(PaykitReceiptStatus.SENDING, sut.status("hash"))

        val other = mock<NativeWallet>()
        val restored = createSut().apply { restore(listOf("older")) }
        whenever(other.messageDelivery("msg")).thenReturn(MessageDelivery.Accepted(1uL))
        restored.refresh(other)
        val later = mock<NativeWallet>()
        restored.refresh(later)

        verify(later, never()).messageDelivery(any())
        assertEquals(PaykitReceiptStatus.SENT, restored.status("older"))
    }

    @Test
    fun `a backup holds the payments whose receipt was sent, and a restore keeps sent over local sending or failed`() =
        runTest {
            sut.add("sent", listOf("hash", "TXID"))
            sut.add("failed", listOf("here"))
            sut.add("partial-failed", listOf("sent-part", "stopped"))
            val failed = mock<MessageDelivery.Failed>()
            whenever(wallet.messageDelivery("sent")).thenReturn(MessageDelivery.Accepted(1uL))
            whenever(wallet.messageDelivery("failed")).thenReturn(failed)
            whenever(wallet.messageDelivery("partial-failed")).thenReturn(failed)
            sut.refresh(wallet)
            sut.add("sending", listOf("newer"))
            sut.add("still-sending", listOf("pending"))
            sut.add("partial-sending", listOf("sent-part", "later"))
            assertEquals(listOf("hash", "txid"), sut.sent().flatMap { it.payments }.sorted())

            sut.restore(listOf("NEWER", "HERE", "SENT-PART", "Restored", "hash"))
            val afterFirstRestore = sut.sent()
            sut.restore(listOf("here", "newer"))
            sut.restore(emptyList())
            assertEquals(afterFirstRestore, sut.sent())

            assertEquals(PaykitReceiptStatus.SENT, sut.status("newer"))
            assertEquals(PaykitReceiptStatus.SENT, sut.status("here"))
            assertEquals(PaykitReceiptStatus.SENT, sut.status("sent-part"))
            assertEquals(PaykitReceiptStatus.SENT, sut.status("restored"))
            assertEquals(PaykitReceiptStatus.SENDING, sut.status("pending"))
            assertEquals(PaykitReceiptStatus.FAILED, sut.status("stopped"))
            assertEquals(PaykitReceiptStatus.SENDING, sut.status("later"))
            val sent = createSut().sent().flatMap { it.payments }.sorted()
            assertEquals(listOf("hash", "here", "newer", "restored", "sent-part", "txid"), sent)
        }

    @Test
    fun `a receipt a backup says was sent stays so once Paykit names its message`() = runTest {
        sut.restore(listOf("hash", "other"))

        sut.add("msg", listOf("HASH"))
        // Paykit knows of no delivery from before the restore.
        whenever(wallet.messageDelivery("msg")).thenReturn(null)
        sut.refresh(wallet)

        assertEquals(PaykitReceiptStatus.SENT, sut.status("hash"))
        val named = PaykitReceipt(listOf("hash"), "msg", PaykitReceiptStatus.SENT)
        assertEquals(listOf(named), sut.sent().filter { it.msgId != null })
    }

    @Test
    fun `receipts kept on screen go once their store is deleted`() = runTest {
        sut.add("msg", listOf("hash"))
        assertEquals(1, sut.statuses.first().size)

        File(folder.root, "receipts.json").delete()
        sut.reload()

        assertEquals(emptyMap(), sut.statuses.first())
    }
}
