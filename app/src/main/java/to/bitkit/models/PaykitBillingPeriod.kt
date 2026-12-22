package to.bitkit.models

import com.synonym.paykit.BillingPeriod
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
data class PaykitBillingPeriod(
    val startsAt: Instant,
    val endsAt: Instant,
) {
    val sdkValue: BillingPeriod
        get() = BillingPeriod(startsAt.toEpochMilliseconds().toULong(), endsAt.toEpochMilliseconds().toULong())
}
