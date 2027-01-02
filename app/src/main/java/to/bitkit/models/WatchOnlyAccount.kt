package to.bitkit.models

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.lightningdevkit.ldknode.Network
import to.bitkit.env.Env

const val WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX = 999
const val WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE = "nativeSegwit"
const val WATCH_ONLY_ACCOUNT_SERIALIZED_XPUB_LENGTH = 78

@Serializable
enum class WatchOnlyAccountSetupState {
    @SerialName("pendingDelivery")
    PendingDelivery,

    @SerialName("authorizing")
    Authorizing,

    @SerialName("active")
    Active,
}

@Serializable
@Immutable
data class WatchOnlyAccountRecord(
    val id: String,
    val walletIndex: Int,
    val accountIndex: Int,
    val addressType: String,
    val xpub: String,
    val requestFingerprint: String,
    val createdAt: Long,
    val name: String,
    val isTrackingEnabled: Boolean,
    val setupState: WatchOnlyAccountSetupState,
    /** The App ID of the shop this account is shared with, as hex; null for an account from before Paykit v0.2. */
    val appId: String? = null,
    /** The pubky that shared the account with that shop, as z-base-32 without the `pubky` prefix. */
    val sellerPubky: String? = null,
) {
    val shop: WatchOnlyAccountShop?
        get() = if (appId != null && sellerPubky != null) WatchOnlyAccountShop(appId, sellerPubky) else null

    val derivationPath: String
        get() {
            val coinType = if (Env.network == Network.BITCOIN) 0 else 1
            return "m/84'/$coinType'/$accountIndex'"
        }
}

/** A shop as one seller connected it: the App ID of its server, and the seller's pubky without the `pubky` prefix. */
data class WatchOnlyAccountShop(val appId: String, val sellerPubky: String) {
    companion object {
        /** The shop [appId] of the seller [publicKey], written with or without prefix; null when that is no key. */
        fun of(appId: String, publicKey: String): WatchOnlyAccountShop? =
            PubkyPublicKeyFormat.normalizedStored(publicKey)
                ?.let { WatchOnlyAccountShop(appId, sellerPubky = it.removePrefix("pubky")) }
    }
}

data class PreparedWatchOnlyAccountClaim(
    val account: WatchOnlyAccountRecord,
    val payload: ByteArray,
)
