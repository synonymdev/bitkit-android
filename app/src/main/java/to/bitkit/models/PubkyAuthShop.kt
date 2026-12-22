package to.bitkit.models

import androidx.compose.runtime.Immutable
import com.synonym.paykit.AppRequestView
import com.synonym.paykit.AppScope
import to.bitkit.ext.toHex

/** A shop asking to join the identity as a Paykit app of its own, as the signed request in its link names it. */
@Immutable
data class PubkyAuthShop(
    val appId: String,
    val label: String,
    /** What the shop's request is recognized by, as hex: the statements that answer it name it. */
    val requestHash: String,
) {
    companion object {
        /** Service name shown for a shop, whose link names only the shop's own record file. */
        const val SERVICE_NAME = "paykit"

        /**
         * The shop behind [request], or null unless it asks for exactly the rights a shop needs, each once: to request
         * payments under one label, to mark the payments it received, and to read the contacts. Any other app is
         * approved in Pubky Ring.
         */
        fun from(request: AppRequestView): PubkyAuthShop? {
            val label = labelOf(request.scopes) ?: return null
            return PubkyAuthShop(request.appId.toHex(), label, request.requestHash.toHex())
        }

        /** The label a shop with [scopes] requests payments under, or null unless they are exactly a shop's rights. */
        fun labelOf(scopes: List<AppScope>): String? {
            val label = scopes.filterIsInstance<AppScope.RequestLabel>().singleOrNull()?.label ?: return null
            val rights = setOf(AppScope.RequestLabel(label), AppScope.Settlements, AppScope.Contacts)
            return label.takeIf { scopes.size == rights.size && scopes.toSet() == rights }
        }
    }
}
