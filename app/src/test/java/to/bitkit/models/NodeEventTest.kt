package to.bitkit.models

import org.junit.Test
import org.lightningdevkit.ldknode.Event
import to.bitkit.utils.jsonLogOf
import kotlin.test.assertEquals
import org.lightningdevkit.ldknode.PaymentFailureReason as LdkPaymentFailureReason

class NodeEventTest {
    @Test
    fun `payment events keep every field`() {
        assertEquals(
            PaymentEvent.Received("id", "hash", 1_234uL),
            Event.PaymentReceived("id", "hash", 1_234uL, emptyList()).toNodeEvent(),
        )
        assertEquals(
            PaymentEvent.Successful("id", "hash", "preimage", 5uL),
            Event.PaymentSuccessful("id", "hash", "preimage", 5uL).toNodeEvent(),
        )
        assertEquals(
            PaymentEvent.Failed("id", null, null),
            Event.PaymentFailed("id", null, null).toNodeEvent(),
        )
    }

    @Test
    fun `every failure reason keeps its name`() {
        val mapped = LdkPaymentFailureReason.entries.map {
            (Event.PaymentFailed("id", "hash", it).toNodeEvent() as PaymentEvent.Failed).reason?.name
        }

        assertEquals(LdkPaymentFailureReason.entries.map { it.name }, mapped)
        assertEquals(PaymentFailureReason.entries.map { it.name }.toSet(), mapped.toSet())
    }

    @Test
    fun `an event that settles no payment is passed on as it is`() {
        val claimable = Event.PaymentClaimable("id", "hash", 1uL, null, emptyList())
        val replaced = Event.OnchainTransactionReplaced("txid", listOf("conflict"))

        assertEquals(LdkNodeEvent(claimable), claimable.toNodeEvent())
        assertEquals(LdkNodeEvent(replaced), replaced.toNodeEvent())
    }

    @Test
    fun `payment events log the text the ldk-node ones did`() {
        val sent: Event = Event.PaymentSuccessful("id", "hash", "preimage", 5uL)
        val failed: Event = Event.PaymentFailed("id", "hash", LdkPaymentFailureReason.ROUTE_NOT_FOUND)

        assertEquals(jsonLogOf(sent), sent.toNodeEvent().toLogText())
        assertEquals(jsonLogOf(failed), failed.toNodeEvent().toLogText())
    }
}
