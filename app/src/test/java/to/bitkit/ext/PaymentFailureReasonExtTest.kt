package to.bitkit.ext

import android.content.Context
import breez_sdk_spark.SdkException
import org.junit.Test
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.SendFailureDetails
import to.bitkit.repositories.LnurlInvoiceTimeoutError
import to.bitkit.repositories.NodeNotRunningError
import to.bitkit.repositories.NodeRunTimeoutError
import to.bitkit.services.SparkError
import to.bitkit.utils.LdkError
import to.bitkit.utils.ServiceError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PaymentFailureReasonExtTest {
    private val context = mock<Context>()

    @Test
    fun `routing failures use generic payment copy in send context`() {
        val generic = "Generic route message"
        whenever(context.getString(R.string.wallet__payment_route_not_found)).thenReturn(generic)

        assertEquals(generic, PaymentFailureReason.ROUTE_NOT_FOUND.toUserMessage(context))
        assertEquals(generic, PaymentFailureReason.ROUTE_NOT_FOUND.toSendFailureDetails(context).message)
    }

    @Test
    fun `unmapped reasons fall back to generic payment failure copy`() {
        val message = "Generic payment failed"
        whenever(context.getString(R.string.wallet__payment_failed_description)).thenReturn(message)

        assertEquals(message, PaymentFailureReason.UNEXPECTED_ERROR.toUserMessage(context))
        assertEquals(message, (null as PaymentFailureReason?).toUserMessage(context))
    }

    @Test
    fun `send failure messages fall back for blank and internal exception messages`() {
        val message = "Generic payment failed"
        whenever(context.getString(R.string.wallet__payment_failed_description)).thenReturn(message)

        assertEquals(message, Exception("  ").toSendFailureMessage(context))
        assertEquals(
            message,
            LdkError(NodeException.DuplicatePayment("Duplicate payment.")).toSendFailureMessage(context),
        )
    }

    @Test
    fun `a node that isn't running shows the existing payment failure copy`() {
        val message = "Generic payment failed"
        whenever(context.getString(R.string.wallet__payment_failed_description)).thenReturn(message)

        val stopped = NodeNotRunningError("payInvoice", NodeLifecycleState.Stopped)
        val errors = listOf(
            stopped,
            NodeRunTimeoutError("payInvoice"),
            ServiceError.NodeNotSetup(),
            ServiceError.NodeNotStarted(),
        )

        errors.forEach { assertEquals(message, it.toSendFailureDetails(context).message) }
        // The reason stays for support.
        assertTrue(stopped.toSendFailureDetails(context).failureType.contains("Stopped"))
        assertEquals("NodeIsNotSetup", ServiceError.NodeNotSetup().toSendFailureDetails(context).failureType)
    }

    @Test
    fun `a refused pre-restore invoice asks for a new invoice`() {
        val message = "Please request a new invoice."
        whenever(context.getString(R.string.wallet__payment_failed_description)).thenReturn("Generic payment failed")
        whenever(context.getString(R.string.wallet__payment_restored_invoice)).thenReturn(message)

        assertEquals(message, SparkError.RestoredInvoiceUnverified().toSendFailureMessage(context))
        val wrapped = IllegalStateException(SparkError.RestoredInvoiceUnverified())
        assertEquals(message, wrapped.toSendFailureMessage(context))
    }

    @Test
    fun `a payment over the spark balance says so`() {
        val message = "The amount exceeds your available balance."
        whenever(context.getString(R.string.wallet__payment_failed_description)).thenReturn("Generic payment failed")
        whenever(context.getString(R.string.wallet__send_amount_exceeded__description)).thenReturn(message)

        assertEquals(message, SparkError.SendOverBalance().toSendFailureMessage(context))
    }

    @Test
    fun `an LNURL service without an answer shows the existing copy of a failed invoice fetch`() {
        val message = "Error fetching lnurl invoice"
        whenever(context.getString(R.string.wallet__payment_failed_description)).thenReturn("Generic payment failed")
        whenever(context.getString(R.string.wallet__error_lnurl_invoice_fetch)).thenReturn(message)

        assertEquals(message, LnurlInvoiceTimeoutError().toSendFailureDetails(context).message)
    }

    @Test
    fun `spark failures show the existing payment failure copy`() {
        val message = "Generic payment failed"
        whenever(context.getString(R.string.wallet__payment_failed_description)).thenReturn(message)

        val refused = SparkError.SendRefused("Spark could not prepare the payment")

        assertEquals(message, refused.toSendFailureMessage(context))
        assertEquals(message, SdkException.Generic("insufficient funds").toSendFailureMessage(context))
    }

    @Test
    fun `payment failure reason compact failure types use lower camel case`() {
        assertEquals("routeNotFound", PaymentFailureReason.ROUTE_NOT_FOUND.toCompactFailureType())
    }

    @Test
    fun `compact failure types use android ldk error classes`() {
        assertEquals(
            "DuplicatePayment",
            LdkError(NodeException.DuplicatePayment("Duplicate payment.")).toCompactFailureType(),
        )
        assertEquals(
            "InvalidCustomTlvs",
            LdkError(NodeException.InvalidCustomTlvs("Invalid custom TLVs")).toCompactFailureType(),
        )
    }

    @Test
    fun `compact failure types fall back to the exception class name`() {
        assertEquals("IllegalStateException", IllegalStateException().toCompactFailureType())
    }

    @Test
    fun `compact failure types ignore sentence punctuation`() {
        assertNotEquals("Unknown", Exception("Payment sending failed.").toCompactFailureType())
    }

    @Test
    fun `routing cache reset is gated to one routing failure retry attempt`() {
        val routingFailure = SendFailureDetails(
            message = "Route not found",
            failureType = "routeNotFound",
            resetRoutingCachesOnRetry = true,
        )
        val genericFailure = routingFailure.copy(resetRoutingCachesOnRetry = false)

        assertTrue(routingFailure.shouldResetRoutingCaches(routingCacheResetAttempted = false))
        assertFalse(routingFailure.shouldResetRoutingCaches(routingCacheResetAttempted = true))
        assertFalse(genericFailure.shouldResetRoutingCaches(routingCacheResetAttempted = false))
    }
}
