package to.bitkit.services.paykit

import android.content.Context
import com.synonym.bitkitcore.UsdtException
import org.junit.Test
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.ext.toSendFailureDetails
import to.bitkit.models.SendFailureDetails
import to.bitkit.repositories.OnchainSendChangedError
import to.bitkit.services.SparkError
import to.bitkit.utils.LdkError
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PaykitPaymentFailureTest {
    private val context = mock<Context> {
        on { getString(any()) } doAnswer { "text ${it.getArgument<Int>(0)}" }
    }

    @Test
    fun `an error the user can be told about is found also inside another one`() {
        val wrapped = IllegalStateException(SparkError.InvoiceExpired())

        assertEquals(PaykitPaymentFailure.INVOICE_EXPIRED, PaykitPaymentFailure.of(wrapped))
        assertEquals(PaykitPaymentFailure.FEE_CHANGED, PaykitPaymentFailure.of(OnchainSendChangedError(1uL)))
        assertEquals(
            PaykitPaymentFailure.BALANCE_TOO_LOW,
            PaykitPaymentFailure.of(LdkError(NodeException.InsufficientFunds("low"))),
        )
        assertEquals(PaykitPaymentFailure.BALANCE_TOO_LOW, PaykitPaymentFailure.of(SparkError.SendOverBalance()))
        assertEquals(PaykitPaymentFailure.USDT_QUOTE_EXPIRED, PaykitPaymentFailure.of(UsdtException.QuoteExpired()))
        assertNull(PaykitPaymentFailure.of(IllegalStateException("socket closed")))
    }

    @Test
    fun `a payment below the least amount an endpoint takes is told that amount`() {
        whenever(context.getString(R.string.wallet__lnurl_pay__error_min__description))
            .thenReturn("The minimum amount for this invoice is ₿ {amount}.")

        assertEquals(
            "The minimum amount for this invoice is ₿ 1 500.",
            PaykitPaymentFailure.message(PaykitPaymentFailure.BELOW_MINIMUM, context, minimumAmount = "1 500"),
        )
    }

    @Test
    fun `a reason of the node is told in the node's words and keeps its retry`() {
        val failure = PaykitPaymentFailure.of(PaymentFailureReason.ROUTE_NOT_FOUND)

        assertEquals(PaykitPaymentFailure.ROUTE_NOT_FOUND, failure)
        assertEquals(
            PaymentFailureReason.ROUTE_NOT_FOUND.toSendFailureDetails(context, "invoice"),
            PaykitPaymentFailure.details(failure, context, paymentRequest = "invoice"),
        )
        assertNull(PaykitPaymentFailure.of(PaymentFailureReason.UNEXPECTED_ERROR))
    }

    @Test
    fun `without a reason the user is told that nothing was sent`() {
        assertEquals(
            SendFailureDetails(
                message = "text ${R.string.wallet__payment_request_failed}",
                failureType = "Unknown",
                resetRoutingCachesOnRetry = false,
            ),
            PaykitPaymentFailure.details(failure = null, context),
        )
    }
}
