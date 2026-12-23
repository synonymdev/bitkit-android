package to.bitkit.services.paykit

import androidx.annotation.StringRes
import com.synonym.paykit.WalletException
import to.bitkit.R
import to.bitkit.ext.runSuspendCatching

/** How a contact can be paid without a request, asked before the user enters an amount. */
sealed interface PaykitContactPayment {
    data class Open(val destinations: List<PaykitDestination>) : PaykitContactPayment

    /** The contact can't be paid now, for the reason [message] tells the user. */
    data class Failure(@StringRes val message: Int) : PaykitContactPayment

    companion object {
        private const val CLOCK_BEHIND = "waiting_for_list_clock_behind"

        /** The contact keeps no details for this wallet, so its public ones are left to pay it at. */
        private val WITHOUT_DETAILS = setOf("waiting_for_list", "no_destination")

        private val FAILED_READS = setOf("identity_unconfirmed", "identity_unavailable", "dispatch_unavailable")

        /**
         * Asks for the details [publicKey] keeps for this wallet first. Only a contact without any is paid at its
         * public ones: a read that failed, or a phone whose clock is behind, says nothing about what it keeps.
         */
        suspend fun resolve(requests: PaykitWalletRequests, publicKey: String): PaykitContactPayment {
            val kept = runSuspendCatching { destinations(requests, publicKey, isPublic = false) }
            kept.onSuccess { return Open(it) }
            requests.failureMessage(kept.exceptionOrNull())?.let { return Failure(it) }
            return runSuspendCatching { destinations(requests, publicKey, isPublic = true) }.fold(
                onSuccess = { Open(it) },
                onFailure = {
                    Failure(requests.failureMessage(it) ?: R.string.slashtags__error_pay_empty_msg)
                },
            )
        }

        /**
         * The ways [publicKey] can be paid now, either all private or all public. Paykit is asked for the smallest
         * amount in each currency, since the user enters the real one later. Throws why there is none.
         */
        suspend fun destinations(
            requests: PaykitWalletRequests,
            publicKey: String,
            isPublic: Boolean,
        ): List<PaykitDestination> {
            val amounts = buildList {
                add(PaykitBitcoin.amount(1uL))
                if (requests.isUsdtEnabled()) add(PaykitUsdtProfile.amount(1uL))
            }
            val reads = amounts.map { amount ->
                runSuspendCatching { requests.contactDestinations(publicKey, amount, isPublic) }
            }
            val found = reads.flatMap { it.getOrDefault(emptyList()) }
            if (found.isNotEmpty()) return found
            val errors = reads.mapNotNull { it.exceptionOrNull() }
            // One failed read is enough to not know: the other's "no details" is no answer for both.
            throw errors.firstOrNull { requests.failureMessage(it) != null } ?: errors.firstOrNull()
                ?: PaykitRequestsError.NoDestination()
        }

        /** What [error] tells the user, null when it only says that the contact keeps no details. */
        @StringRes
        private fun PaykitWalletRequests.failureMessage(error: Throwable?): Int? {
            val code = error?.let(::refusalCode)
            return when {
                code in WITHOUT_DETAILS -> null
                code == CLOCK_BEHIND -> R.string.wallet__contact_pay_clock_behind
                code == null || code in FAILED_READS || error is WalletException.RetryLater ->
                    R.string.wallet__payment_request_identity_unconfirmed

                else -> R.string.wallet__contact_pay_refused
            }
        }
    }
}
