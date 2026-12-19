package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.EndpointCandidate
import com.synonym.paykit.EndpointFailure
import com.synonym.paykit.EndpointSupport
import com.synonym.paykit.MethodDeclaration
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodHandoff
import com.synonym.paykit.MethodOutcome
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.MethodProof
import com.synonym.paykit.MethodTransfer
import com.synonym.paykit.PaymentMethod
import com.synonym.paykit.SelectedEndpoints
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

/**
 * The payment method of the foundation: it pays nothing and says so, so the wallet opens, receives and reads without a
 * payment rail. The requests-and-paying flow replaces it with the wallet's rail.
 */
class PaykitRefusingPaymentMethod : PaymentMethod {
    companion object {
        private const val REFUSAL = "Bitkit does not pay through Paykit yet"

        /** No idempotency and no history: Paykit itself refuses to pay through it (`PaymentMethodWithoutLookup`). */
        val declaration = MethodDeclaration(
            idempotent = false,
            idempotencyRetentionMs = null,
            history = false,
            historyRetentionMs = null,
            historySurvivesRestore = false,
            longestCompletionMs = 1.days.inWholeMilliseconds.toULong(),
            paymentTimeToleranceMs = 2.hours.inWholeMilliseconds.toULong(),
        )

        val endpoints: List<EndpointSupport> = emptyList()
    }

    override fun selectEndpoints(candidates: List<EndpointCandidate>, amount: Amount?): SelectedEndpoints =
        SelectedEndpoints(
            payable = emptyList(),
            failures = candidates.map { EndpointFailure(it.id, MethodException.NotSubmitted(REFUSAL)) },
        )

    override fun transfer(endpoint: String, payload: String, amount: Amount): MethodTransfer =
        throw MethodException.NotSubmitted(REFUSAL)

    override suspend fun pay(payment: MethodPayment): MethodOutcome = throw MethodException.NotSubmitted(REFUSAL)

    override suspend fun payment(attemptId: String): MethodOutcome? = null

    override suspend fun allowanceHistory(payer: ByteArray): List<MethodHandoff>? = null

    override suspend fun verify(proof: MethodProof): ULong? = null

    override fun settlementId(endpoint: String, proofJson: ByteArray): ByteArray? = null
}
