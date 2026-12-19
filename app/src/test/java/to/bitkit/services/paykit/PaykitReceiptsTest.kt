package to.bitkit.services.paykit

import com.synonym.paykit.MessageDelivery
import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.flow.first
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.test.BaseUnitTest
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaykitReceiptsTest : BaseUnitTest() {
    companion object {
        private const val HASH = "ab12"
        private const val MSG_ID = "msg-1"
        private const val ATTEMPT = "attempt-1"
    }

    @get:Rule
    val folder = TemporaryFolder()

    private val sut by lazy {
        PaykitReceipts(
            PaykitJsonFile(File(folder.root, "receipts.json"), ListSerializer(PaykitReceipt.serializer())) {
                emptyList()
            },
        )
    }

    @Test
    fun `a credit keeps its receipt for the payment its own attempt verified`() = test {
        val msgId = sut.credit(
            confirm = {
                sut.noteVerified(ATTEMPT, HASH.uppercase())
                MSG_ID
            },
            attemptOf = { ATTEMPT },
        )

        assertEquals(MSG_ID, msgId)
        assertEquals(mapOf(HASH to PaykitReceiptStatus.SENDING), sut.statuses.first())
    }

    @Test
    fun `a payment verified for another attempt meanwhile never takes the credit's receipt`() = test {
        sut.credit(
            confirm = {
                sut.noteVerified("other", "feed")
                sut.noteVerified(ATTEMPT, HASH)
                MSG_ID
            },
            attemptOf = { ATTEMPT },
        )

        assertEquals(mapOf(HASH to PaykitReceiptStatus.SENDING), sut.statuses.first())
    }

    @Test
    fun `a credit whose attempt verified nothing here keeps nothing`() = test {
        sut.credit(confirm = { MSG_ID }, attemptOf = { ATTEMPT })
        sut.credit(confirm = { MSG_ID }, attemptOf = { null })

        assertTrue(sut.statuses.first().isEmpty())
    }

    @Test
    fun `a credit that credits nothing keeps nothing`() = test {
        val msgId = sut.credit(
            confirm = {
                sut.noteVerified(ATTEMPT, HASH)
                null
            },
            attemptOf = { ATTEMPT },
        )

        assertNull(msgId)
        assertTrue(sut.statuses.first().isEmpty())
    }

    @Test
    fun `a receipts file that can't be read still answers the credit made`() = test {
        File(folder.root, "receipts.json").writeText("not json")

        val msgId = sut.credit(
            confirm = {
                sut.noteVerified(ATTEMPT, HASH)
                MSG_ID
            },
            attemptOf = { ATTEMPT },
        )

        assertEquals(MSG_ID, msgId)
    }

    @Test
    fun `a reload after a wipe forgets the payments verified before it`() = test {
        sut.noteVerified(ATTEMPT, HASH)
        sut.reload()

        sut.credit(confirm = { MSG_ID }, attemptOf = { ATTEMPT })

        assertTrue(sut.statuses.first().isEmpty())
    }

    @Test
    fun `a refresh follows each receipt's delivery`() = test {
        sut.credit(
            confirm = {
                sut.noteVerified(ATTEMPT, HASH)
                MSG_ID
            },
            attemptOf = { ATTEMPT },
        )
        val wallet = mock<NativeWallet>()
        whenever(wallet.messageDelivery(MSG_ID)).thenReturn(MessageDelivery.Accepted(acceptedAtMs = 1u))

        sut.refresh(wallet)

        assertEquals(mapOf(HASH to PaykitReceiptStatus.SENT), sut.statuses.first())
    }

    @Test
    fun `delivery states map to the receipt line`() {
        assertEquals(PaykitReceiptStatus.SENDING, PaykitReceipts.status(MessageDelivery.Queued(1u, null)))
        assertEquals(PaykitReceiptStatus.SENDING, PaykitReceipts.status(MessageDelivery.CertificateNotCurrent(1u, 1u)))
        assertEquals(PaykitReceiptStatus.FAILED, PaykitReceipts.status(MessageDelivery.Failed("gone", 1u)))
        assertNull(PaykitReceipts.status(null))
    }
}
