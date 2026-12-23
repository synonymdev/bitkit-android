package to.bitkit.models

import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
data class PaykitBillingPeriod(
    val startsAt: Instant,
    val endsAt: Instant,
)
