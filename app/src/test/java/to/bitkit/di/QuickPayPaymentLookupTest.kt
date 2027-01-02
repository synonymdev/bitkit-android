package to.bitkit.di

import org.junit.Test
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.QuickPayReconcileRow
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.SparkSendStatus
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

class QuickPayPaymentLookupTest : BaseUnitTest() {
    private val lightningRepo = mock<LightningRepo> { on { uncertainNodeSends() } doReturn emptySet() }
    private val sparkRepo = mock<SparkRepo>()
    private val lookup = RepoModule.provideQuickPayPaymentLookup(lightningRepo, sparkRepo)

    @Test
    fun `a spark retry still pending outranks an older failed channel attempt`() = test {
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(nodeSend(PaymentStatus.FAILED)))
        whenever(sparkRepo.lightningSendStatuses()).thenReturn(sparkSend(SparkPaymentStatus.PENDING))

        val row = lookup.rows()?.single { it.invoicePaymentHash == "hash" }

        assertEquals(QuickPayReconcileRow.Status.PENDING, row?.status)
    }

    @Test
    fun `a spark send that paid settles the payment the channel failed`() = test {
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(nodeSend(PaymentStatus.FAILED)))
        whenever(sparkRepo.lightningSendStatuses()).thenReturn(sparkSend(SparkPaymentStatus.COMPLETED))

        val row = lookup.rows()?.single { it.invoicePaymentHash == "hash" }

        assertEquals(QuickPayReconcileRow.Status.SUCCEEDED, row?.status)
    }

    @Test
    fun `an uncertain node send is pending whether the node lists an earlier failure or nothing of it`() = test {
        whenever(lightningRepo.uncertainNodeSends()).thenReturn(setOf("hash"))
        val cases = mapOf(
            emptyMap<String, SparkSendStatus>() to QuickPayReconcileRow.Status.PENDING,
            sparkSend(SparkPaymentStatus.FAILED) to QuickPayReconcileRow.Status.PENDING,
            sparkSend(SparkPaymentStatus.COMPLETED) to QuickPayReconcileRow.Status.SUCCEEDED,
        )
        for (node in listOf(listOf(nodeSend(PaymentStatus.FAILED)), emptyList())) {
            whenever(lightningRepo.listPaymentsOrNull()).thenReturn(node)
            for ((spark, status) in cases) {
                whenever(sparkRepo.lightningSendStatuses()).thenReturn(spark)
                val name = "Node: ${node.size}, Spark: $spark"

                assertEquals(status, lookup.rows()?.single()?.status, name)
                assertEquals(status, lookup.listing(setOf("hash")).rows.single().status, name)
            }
        }
    }

    @Test
    fun `a node send uncertain before or after the list is read is pending`() = test {
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(nodeSend(PaymentStatus.FAILED)))
        whenever(sparkRepo.lightningSendStatuses()).thenReturn(emptyMap())
        for ((before, after) in listOf(setOf("hash") to emptySet<String>(), emptySet<String>() to setOf("hash"))) {
            whenever(lightningRepo.uncertainNodeSends()).thenReturn(before, after)

            assertEquals(QuickPayReconcileRow.Status.PENDING, lookup.rows()?.single()?.status, "Before: $before")
        }
    }

    @Test
    fun `the lookup is unavailable while spark cannot list its payments`() = test {
        whenever(lightningRepo.listPaymentsOrNull()).thenReturn(listOf(nodeSend(PaymentStatus.FAILED)))
        whenever(sparkRepo.lightningSendStatuses()).thenReturn(null)

        assertNull(lookup.rows())
    }

    @Test
    fun `a rail that can't list its payments leaves open only what it may have a send of`() = test {
        val cases = listOf(true to true, true to false, false to true, false to false)
        for ((isNode, mayHaveSend) in cases) {
            val node = listOf(nodeSend(PaymentStatus.FAILED))
            whenever(lightningRepo.listPaymentsOrNull()).thenReturn(if (isNode) null else node)
            val spark = sparkSend(SparkPaymentStatus.FAILED)
            whenever(sparkRepo.lightningSendStatuses()).thenReturn(if (isNode) spark else null)
            // The one that lists its payments keeps the opposite, which doesn't count.
            whenever(lightningRepo.mayHaveNodeSend("hash")).thenReturn(mayHaveSend == isNode)
            whenever(sparkRepo.mayHaveSend("hash")).thenReturn(mayHaveSend != isNode)

            val listing = lookup.listing(setOf("hash"))

            val name = "Node: $isNode, may have a send: $mayHaveSend"
            assertEquals(if (mayHaveSend) setOf("hash") else emptySet(), listing.unread, name)
            assertEquals(QuickPayReconcileRow.Status.FAILED, listing.rows.single().status, name)
        }
    }

    private fun sparkSend(status: SparkPaymentStatus) = mapOf("hash" to SparkSendStatus(status))

    private fun nodeSend(status: PaymentStatus) = PaymentDetails(
        id = "hash",
        kind = PaymentKind.Bolt11(hash = "hash", preimage = null, secret = null, description = null, bolt11 = "bolt11"),
        amountMsat = 1_000_000uL,
        feePaidMsat = null,
        direction = PaymentDirection.OUTBOUND,
        status = status,
        latestUpdateTimestamp = 0uL,
    )
}
