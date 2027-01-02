package to.bitkit.models

import androidx.compose.runtime.Immutable
import com.synonym.paykit.AppScope
import com.synonym.paykit.AppStandingView
import com.synonym.paykit.AppSummaryView
import to.bitkit.ext.toHex

/** An app that may use the identity, as Authorized Apps shows it. */
@Immutable
data class PaykitAuthorizedApp(
    val appId: String,
    /** What the app calls itself; null if it wasn't approved on this phone. */
    val clientId: String?,
    val kind: Kind,
    val expiresAtMs: Long?,
    val status: Status,
) {
    enum class Kind {
        /** Requests payments and can't pay, as a shop. */
        SERVICE,

        /** Another wallet of the same pubky. */
        WALLET,

        /** Its rights aren't known here, or fit neither of the others. */
        UNKNOWN,
    }

    enum class Status {
        THIS_DEVICE,
        CONNECTED,
        EXPIRED,

        /** The user disconnected it, and Bitkit still has to end a part of its access. */
        DISCONNECTED,
    }

    companion object {
        private val WALLET_RIGHTS = setOf(AppScope.Pay, AppScope.Request, AppScope.ManageContacts)

        fun from(app: AppSummaryView, clientId: String?, isThisDevice: Boolean, nowMs: Long): PaykitAuthorizedApp {
            val expiresAtMs = app.expiresAtMs?.toLong()
            return PaykitAuthorizedApp(
                appId = app.appId.toHex(),
                clientId = clientId,
                kind = kindOf(app.scopes.orEmpty()),
                expiresAtMs = expiresAtMs,
                status = when {
                    isThisDevice -> Status.THIS_DEVICE
                    app.isRevoked() -> Status.DISCONNECTED
                    expiresAtMs != null && expiresAtMs <= nowMs -> Status.EXPIRED
                    else -> Status.CONNECTED
                },
            )
        }

        private fun kindOf(scopes: List<AppScope>) = when {
            PubkyAuthShop.labelOf(scopes) != null -> Kind.SERVICE
            scopes.containsAll(WALLET_RIGHTS) -> Kind.WALLET
            else -> Kind.UNKNOWN
        }
    }
}

/**
 * Whether the user disconnected this app. An app that only expired can be renewed under its App ID and needs its grants
 * for that.
 */
fun AppSummaryView.isRevoked() = standing is AppStandingView.Revoking || standing is AppStandingView.Removed
