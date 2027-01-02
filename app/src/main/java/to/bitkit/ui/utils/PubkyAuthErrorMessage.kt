package to.bitkit.ui.utils

import android.content.Context
import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.WalletException
import to.bitkit.R
import to.bitkit.data.sharedpubky.RingUnavailableError
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.repositories.PaykitApprovalAskedAgain
import to.bitkit.repositories.RingSignInError
import to.bitkit.repositories.WatchOnlyAccountError
import to.bitkit.services.PubkyRingAuthTimeoutError
import to.bitkit.services.paykit.PaykitRingLinkError
import to.bitkit.services.paykit.PaykitRingShopTimedOutError
import to.bitkit.services.paykit.PaykitSignerRestoreUsed
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.usecases.ShopSheetClosedError
import to.bitkit.usecases.isBeforeSending

/** How Paykit names each part of an app's sign-in link that it refuses. */
private const val APP_LINK_FIELD = "sign-in link"

/** Paykit's code when another app of the identity holds the label a shop asks for. */
private const val LABEL_TAKEN = "label_taken"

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

/** Whether Paykit doesn't use an app's sign-in link, as one whose relay isn't public. */
private fun WalletException.isInvalidAppLink() =
    this is WalletException.InvalidInput && field.startsWith(APP_LINK_FIELD)

/** Whether another app is connected under the label of the one to approve, which leaves nothing approved. */
private fun WalletException.isLabelTaken() = this is WalletException.Permanent && failure.code() == LABEL_TAKEN

/** Whether an app's sign-in link was refused for good, so that authorizing it again can't help. */
fun Throwable.isRefusedAppLink() =
    isBeforeSending() || this is WalletException.ApprovalRefused ||
        this is PaykitRingShopTimedOutError || this is PaykitRingLinkError ||
        this is PubkyAuthRequestError.InvalidBitkitClaimCapabilities ||
        this is WalletException && (isInvalidAppLink() || isLabelTaken())

private fun Throwable.pubkyAuthMessageResource() = when (this) {
    is PubkyRingAuthTimeoutError -> R.string.profile__auth_error_timeout
    is PubkyAuthRequestError.InvalidUrl -> R.string.profile__auth_error_invalid_url
    PubkyAuthRequestError.InvalidPaymentDetails -> R.string.profile__auth_approval_usdt_unavailable
    PubkyAuthRequestError.RequesterChanged -> R.string.profile__auth_error_invalid_url
    PubkyAuthRequestError.DuplicateBitkitClaim -> R.string.profile__auth_error_duplicate_claim
    is PubkyAuthRequestError.UnsupportedBitkitClaim -> R.string.profile__auth_error_unsupported_claim
    PubkyAuthRequestError.InvalidBitkitClaimCapabilities -> R.string.profile__auth_error_invalid_capabilities
    is PubkyException.SignupCodeRejected -> R.string.profile__auth_error_signup_code_rejected
    is WalletException.NotSigner -> R.string.pubky_auth__service_other_signer
    is WalletException.UpdateRequired -> R.string.profile__update_required
    is WalletException if isInvalidAppLink() -> R.string.profile__auth_error_invalid_url
    is WalletException if isLabelTaken() -> R.string.pubky_auth__service_label_taken
    is WalletException.ApprovalRefused,
    is PaykitRingShopTimedOutError,
    is PaykitRingLinkError,
    -> R.string.profile__auth_approval_service_sign_in_again

    is RingUnavailableError, is RingSignInError, is ShopSheetClosedError, is PaykitApprovalAskedAgain ->
        R.string.authorized_apps__try_again

    is PubkyCompanionClaimException if isBeforeSending() -> R.string.profile__auth_approval_service_sign_in_again
    is PubkyException.Transport,
    is PubkyCompanionClaimException.RelayDeliveryFailure,
    is PaykitSignerRestoreUsed,
    is PaykitWalletClosedError,
    is WalletException,
    -> R.string.pubky_auth__identity_unavailable_desc

    is WatchOnlyAccountError.AuthorizationAccountMissing -> R.string.watch_only_accounts__setup_not_finished
    is WatchOnlyAccountError.InvalidAccountName -> R.string.watch_only_accounts__error_invalid_name
    is WatchOnlyAccountError.InvalidExtendedPublicKey -> R.string.watch_only_accounts__error_invalid_xpub
    else -> null
}
