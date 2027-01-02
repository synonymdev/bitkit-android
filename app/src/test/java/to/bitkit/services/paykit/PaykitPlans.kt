package to.bitkit.services.paykit

import com.synonym.paykit.RequestId
import to.bitkit.models.PubkyPublicKeyFormat

/** What the payment method does once it saved the attempt [attemptId] for the plan staged now, if there is one. */
internal fun PaykitPaymentPlans.began(attemptId: String) {
    current?.let { began(it, attemptId) }
}

/** The request [id] as a screen or an Allowance hands it over to be paid. */
internal fun shown(id: RequestId, paymentReference: String = "Dinner") = PaykitIncomingRequest(
    id = id,
    payee = checkNotNull(PubkyPublicKeyFormat.fromBytes(id.payee)),
    amount = PaykitBitcoin.amount(5uL),
    note = "",
    createdAtMs = 0L,
    expiresAtMs = null,
    status = PaykitIncomingRequest.Status.PAYABLE,
    manualOnly = false,
    paymentReference = paymentReference,
)

internal suspend fun PaykitWalletRequests.pay(
    id: RequestId,
    plan: PaykitPaymentPlan,
    destination: PaykitDestination,
    screen: PaykitPaymentScreen,
): PaykitPayment = pay(shown(id), plan, destination, screen)

internal suspend fun PaykitWalletRequests.payUnderAllowance(
    id: RequestId,
    allowanceId: String,
    sats: ULong,
    isStillCovered: suspend () -> Boolean,
): PaykitAutomaticPayResult = payUnderAllowance(shown(id), allowanceId, sats) { isStillCovered() }
