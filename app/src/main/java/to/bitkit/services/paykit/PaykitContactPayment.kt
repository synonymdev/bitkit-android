package to.bitkit.services.paykit

import androidx.annotation.StringRes
import com.synonym.paykit.WalletException
import to.bitkit.R
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.Logger

/** The contact keeps no details for this wallet, so only its public ones are left to pay it at. */
private val WITHOUT_DETAILS = setOf("waiting_for_list", "no_destination")

private val FAILED_READS = setOf("identity_unconfirmed", "identity_unavailable", "dispatch_unavailable")

/** How a contact can be paid without a request, asked before the user enters an amount. */
sealed interface PaykitContactPayment {
    data class Open(val destinations: List<PaykitDestination>) : PaykitContactPayment

    /** The contact can't be paid now, for the reason [message] tells the user. */
    data class Failure(@StringRes val message: Int) : PaykitContactPayment

    companion object {
        private const val TAG = "PaykitContactPayment"

        /**
         * Asks for the details [publicKey] keeps for this wallet. Only a contact without any is paid at its public
         * ones: a read that failed, or a phone whose clock is behind, says nothing about what it keeps.
         */
        suspend fun resolve(requests: PaykitWalletRequests, publicKey: String): PaykitContactPayment {
            val kept = runSuspendCatching { destinations(requests, publicKey, isPublic = false) }
            val refusal = kept.exceptionOrNull() ?: return Open(kept.getOrThrow())
            if (requests.failureMessage(refusal) != R.string.slashtags__error_pay_empty_msg) {
                return failure(requests, refusal)
            }
            return runSuspendCatching { destinations(requests, publicKey, isPublic = true) }.fold(
                onSuccess = { Open(it) },
                onFailure = { failure(requests, it) },
            )
        }

        private fun failure(requests: PaykitWalletRequests, error: Throwable): Failure {
            Logger.warn("A contact can't be paid now: '${PaykitWalletService.describe(error)}'", context = TAG)
            return Failure(requests.failureMessage(error))
        }

        /** Whether [publicKey] lists public details this wallet may pay. */
        suspend fun hasPublicDestinations(requests: PaykitWalletRequests, publicKey: String): Boolean =
            runSuspendCatching { destinations(requests, publicKey, isPublic = true) }.isSuccess

        /**
         * The ways [publicKey] can be paid now, either all private or all public. Paykit is asked for the smallest
         * amount in each currency, since the user enters the real one later. Throws why there is none.
         */
        private suspend fun destinations(
            requests: PaykitWalletRequests,
            publicKey: String,
            isPublic: Boolean,
        ): List<PaykitDestination> {
            val amounts = buildList {
                add(PaykitBitcoin.amount(1uL))
                if (requests.isUsdtEnabled()) add(PaykitUsdtProfile.amount(1uL))
            }
            val reads = amounts.map { amount ->
                runSuspendCatching {
                    requests.contactDestinations(publicKey, amount, isPublic, isEntered = false)
                }
            }
            val found = reads.flatMap { it.getOrDefault(emptyList()) }
            if (found.isNotEmpty()) return found
            val errors = reads.mapNotNull { it.exceptionOrNull() }
            // One failed read is enough to not know: the other's "no details" is no answer for both.
            throw errors.firstOrNull { requests.refusalCode(it) !in WITHOUT_DETAILS } ?: errors.firstOrNull()
                ?: PaykitRequestsError.NoDestination()
        }
    }
}

/** Why a contact can't be paid now, as the user is told: that it enabled no payments when it keeps no details. */
@StringRes
fun PaykitWalletRequests.failureMessage(error: Throwable): Int {
    val code = refusalCode(error)
    return when {
        code in WITHOUT_DETAILS -> R.string.slashtags__error_pay_empty_msg
        code == "waiting_for_list_clock_behind" -> R.string.wallet__contact_pay_clock_behind
        code == "unsupported_endpoint" -> R.string.slashtags__error_pay_not_opened_msg
        code == null || code in FAILED_READS || error is WalletException.RetryLater ->
            R.string.wallet__payment_request_identity_unconfirmed

        else -> R.string.wallet__contact_pay_refused
    }
}
