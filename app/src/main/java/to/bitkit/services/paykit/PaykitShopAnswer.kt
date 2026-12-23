package to.bitkit.services.paykit

import to.bitkit.models.PubkyAuthClaim

/**
 * What a shop's link was answered with. The shop may have it even when sending it failed, so a retry sends the same
 * bytes again.
 */
class PaykitShopAnswer(
    val accountId: String,
    val sharesUsdt: Boolean,
    internal val message: ByteArray,
    internal val isDelivered: Boolean = false,
) {
    /** The request alone doesn't say what the shop asks for, so the [claim] belongs to the key. */
    data class Key(val requestHash: String, val claim: PubkyAuthClaim)

    internal fun delivered() = PaykitShopAnswer(accountId, sharesUsdt, message, isDelivered = true)
}
