package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.EndpointCandidate
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodOutcome
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.MethodTransfer
import com.synonym.paykit.PaymentMethod
import com.synonym.paykit.SelectedEndpoints
import com.synonym.paykit.UndecidedEndpoint

/**
 * The payment method of a wallet opened for a push wake: it refuses every payment, so a wake never pays, and answers
 * the rest (lookups, proofs) as the wallet's own method does.
 */
class PaykitWakePaymentMethod(private val method: PaymentMethod) : PaymentMethod by method {
    companion object {
        private const val REFUSAL = "Bitkit pays only while the app is open"
    }

    override fun selectEndpoints(candidates: List<EndpointCandidate>, requestedAmount: Amount?): SelectedEndpoints =
        SelectedEndpoints(
            payable = emptyList(),
            undecided = candidates.map { UndecidedEndpoint(it.id, MethodException.NotSubmitted(REFUSAL)) },
        )

    override fun transfer(endpoint: String, payload: String, amount: Amount): MethodTransfer =
        throw MethodException.NotSubmitted(REFUSAL)

    override suspend fun pay(payment: MethodPayment): MethodOutcome = throw MethodException.NotSubmitted(REFUSAL)
}
