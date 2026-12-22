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
        sut.add("msg", listOf("HASH", "BCRT1Q"))
        sut.add("msg", listOf("other"))
        assertEquals(
            mapOf("hash" to PaykitReceiptStatus.SENDING, "bcrt1q" to PaykitReceiptStatus.SENDING),
            sut.statuses.first(),
        )

        whenever(wallet.messageDelivery("msg")).thenReturn(MessageDelivery.Accepted(1uL))
        sut.refresh(wallet)

        assertEquals(PaykitReceiptStatus.SENT, sut.status("hash"))
        assertEquals(PaykitReceiptStatus.SENT, createSut().status("bcrt1q"))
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
    }

    @Test
    fun `a delivery that can't be read leaves the receipt as it was, and a settled one is not read again`() = runTest {
        sut.add("msg", listOf("hash"))
        whenever(wallet.messageDelivery("msg")).thenThrow(WalletException.RetryLater(mock()))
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
    fun `a backup holds the payments whose receipt was sent, and a restore only adds`() = runTest {
        sut.add("sent", listOf("hash", "BCRT1Q"))
        whenever(wallet.messageDelivery("sent")).thenReturn(MessageDelivery.Accepted(1uL))
        sut.refresh(wallet)
        sut.add("sending", listOf("newer"))
        assertEquals(listOf("bcrt1q", "hash"), sut.backup())

        sut.restore(listOf("NEWER", "Restored", "hash"))
        sut.restore(emptyList())

        assertEquals(PaykitReceiptStatus.SENDING, sut.status("newer"))
        assertEquals(PaykitReceiptStatus.SENT, sut.status("restored"))
        assertEquals(listOf("bcrt1q", "hash", "restored"), createSut().backup())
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
