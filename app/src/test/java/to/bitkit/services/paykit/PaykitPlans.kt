package to.bitkit.services.paykit

/** What the payment method does once it saved the attempt [attemptId] for the plan staged now, if there is one. */
internal fun PaykitPaymentPlans.began(attemptId: String) {
    current?.let { began(it, attemptId) }
}
