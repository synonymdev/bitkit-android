package to.bitkit.models

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** The limits picked in USD on the Set Allowance sheet. The Allowance's terms have them in bitcoin alone. */
@Serializable
@Immutable
data class PaykitAllowanceLimits(
    val perPaymentUsd: Int,
    val monthlyUsd: Int,
) {
    companion object {
        /** Slider stops on the Set Allowance sheet, in whole US dollars. */
        val PER_PAYMENT_STOPS_USD = listOf(1, 5, 10, 20, 50)

        /** Slider stops on the Set Allowance sheet, in whole US dollars. */
        val MONTHLY_STOPS_USD = listOf(10, 50, 100, 200, 500)
    }
}
