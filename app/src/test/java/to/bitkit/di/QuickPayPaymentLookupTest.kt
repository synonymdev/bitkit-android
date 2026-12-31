package to.bitkit.di

import com.synonym.bitkitcore.PaymentState
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LightningSend
import to.bitkit.repositories.QuickPayReconcileRow
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QuickPayPaymentLookupTest : BaseUnitTest() {
    private val lightningRepo = mock<LightningRepo>()
    private val lookup = RepoModule.provideQuickPayPaymentLookup(lightningRepo)

    @Test
    fun `each known send gives the row of its state`() = test {
        val expected = mapOf(
            PaymentState.PENDING to QuickPayReconcileRow.Status.PENDING,
            PaymentState.SUCCEEDED to QuickPayReconcileRow.Status.SUCCEEDED,
            PaymentState.FAILED to QuickPayReconcileRow.Status.FAILED,
        )
        for ((state, status) in expected) {
            whenever(lightningRepo.lightningSends()).thenReturn(listOf(LightningSend("hash", state)))

            val row = QuickPayReconcileRow("hash", "hash", isOutboundBolt11 = true, status = status)
            assertEquals(listOf(row), lookup.rows())
        }
    }

    @Test
    fun `a send whose state nothing knows has no row`() = test {
        whenever(lightningRepo.lightningSends()).thenReturn(listOf(LightningSend("hash", state = null)))

        assertEquals(emptyList(), lookup.rows())
    }

    @Test
    fun `the lookup is unavailable while the sends cannot be listed`() = test {
        whenever(lightningRepo.lightningSends()).thenReturn(null)

        assertNull(lookup.rows())
    }
}
