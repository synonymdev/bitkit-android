package to.bitkit.services

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.getActivityById
import com.synonym.bitkitcore.updateActivity
import com.synonym.bitkitcore.upsertActivity
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import to.bitkit.async.ServiceQueue
import to.bitkit.data.CacheStore
import to.bitkit.ext.create
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.receiptResolverFixture
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ActivityServiceLightningMessageTest : BaseUnitTest() {
    companion object {
        private const val BITKIT_CORE_FFI_CLASS = "com.synonym.bitkitcore.Bitkitcore_androidKt"
        private const val HASH = "payment-hash"
        private const val COMMENT = "thanks"
        private val DESCRIPTION_HASH = "a".repeat(64)
    }

    private val cacheStore = mock<CacheStore>()

    private var row: Activity? = null

    @Test
    fun `set message replaces an empty message or a description hash and nothing else`() = coreTest {
        val expected = mapOf("" to COMMENT, DESCRIPTION_HASH to COMMENT, "coffee" to "coffee")
        for ((message, stored) in expected) {
            val sent = sent(status = PaymentState.SUCCEEDED, message = message, fee = 1uL, preimage = "pre")
            row = Activity.Lightning(sent)

            sut().setLightningMessageIfEmpty(HASH, COMMENT)

            assertEquals(sent.copy(message = stored), (row as Activity.Lightning).v1)
        }
        verify(cacheStore, times(expected.size)).removePendingLightningMessage(HASH)
    }

    @Test
    fun `set message keeps the pending comment when the row does not exist yet`() = coreTest {
        sut().setLightningMessageIfEmpty(HASH, COMMENT)

        assertNull(row)
        verify(cacheStore, never()).removePendingLightningMessage(any())
    }

    private fun coreTest(block: suspend () -> Unit) = test {
        ServiceQueue.CORE.background {
            mockStatic(Class.forName(BITKIT_CORE_FFI_CLASS)).use { native ->
                native.`when`<Activity?> { getActivityById(any(), any()) }.thenAnswer { row }
                native.`when`<Unit> { updateActivity(any(), any()) }.thenAnswer {
                    row = it.arguments[1] as Activity
                    null
                }
                native.`when`<Unit> { upsertActivity(any()) }.thenAnswer {
                    row = it.arguments[0] as Activity
                    null
                }
                block()
            }
        }
    }

    private fun sut() = ActivityService(
        coreService = mock(),
        cacheStore = cacheStore,
        privatePaykitContactResolver = javax.inject.Provider { receiptResolverFixture(testDispatcher) },
    )

    private fun sent(
        status: PaymentState,
        message: String,
        fee: ULong = 0uL,
        preimage: String? = null,
    ) = LightningActivity.create(
        id = HASH,
        txType = PaymentType.SENT,
        status = status,
        value = 22uL,
        invoice = "invoice",
        timestamp = 100uL,
        fee = fee,
        message = message,
        preimage = preimage,
    )
}
