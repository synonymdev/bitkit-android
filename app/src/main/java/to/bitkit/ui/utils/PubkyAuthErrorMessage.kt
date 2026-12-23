package to.bitkit.ui.utils

import android.content.Context
import com.synonym.bitkitcore.PubkyException
import to.bitkit.R
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.repositories.WatchOnlyAccountError
import to.bitkit.services.PubkyRingAuthTimeoutError

/** Characters shown from each end of the pubky a request names. */
private const val SIGNER_EDGE_LENGTH = 4

fun Throwable.localizedPubkyAuthMessage(context: Context): String? {
    var current: Throwable? = this
    while (current != null) {
        if (current is PubkyAuthRequestError.SignerMismatch) {
            val signer = current.expectedSigner
            return context.getString(
                R.string.profile__auth_error_other_pubky,
                "${signer.take(SIGNER_EDGE_LENGTH)}...${signer.takeLast(SIGNER_EDGE_LENGTH)}",
            )
        }
        val messageResource = current.pubkyAuthMessageResource()
        if (messageResource != null) {
            return context.getString(messageResource)
        }
        current = current.cause
    }
    return context.getString(R.string.common__error_body)
}

private fun Throwable.pubkyAuthMessageResource() = when (this) {
    is PubkyRingAuthTimeoutError -> R.string.profile__auth_error_timeout
    is PubkyAuthRequestError.InvalidUrl -> R.string.profile__auth_error_invalid_url
    PubkyAuthRequestError.InvalidPaymentDetails -> R.string.profile__auth_approval_usdt_unavailable
    PubkyAuthRequestError.RequesterChanged -> R.string.profile__auth_error_invalid_url
    PubkyAuthRequestError.MissingBitkitClaim -> R.string.profile__auth_error_missing_claim
    PubkyAuthRequestError.DuplicateBitkitClaim -> R.string.profile__auth_error_duplicate_claim
    is PubkyAuthRequestError.UnsupportedBitkitClaim -> R.string.profile__auth_error_unsupported_claim
    PubkyAuthRequestError.InvalidBitkitClaimCapabilities -> R.string.profile__auth_error_invalid_capabilities
    is PubkyException.SignupCodeRejected -> R.string.profile__auth_error_signup_code_rejected
    is PubkyException.Transport -> R.string.pubky_auth__identity_unavailable_desc
    is WatchOnlyAccountError.AuthorizationAccountMissing -> R.string.watch_only_accounts__setup_not_finished
    is WatchOnlyAccountError.InvalidAccountName -> R.string.watch_only_accounts__error_invalid_name
    is WatchOnlyAccountError.InvalidExtendedPublicKey -> R.string.watch_only_accounts__error_invalid_xpub
    else -> null
}
