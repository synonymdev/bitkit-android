package to.bitkit.ui.utils

import android.content.Context
import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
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
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals

class PubkyAuthErrorMessageTest : BaseUnitTest() {
    private val context: Context = mock()

    @Test
    fun `unmapped errors show a localized fallback instead of remote text`() {
        val localizedMessage = "Localized unknown error"
        whenever(context.getString(R.string.common__error_body)).thenReturn(localizedMessage)
        val remoteMessage = "Server responded with an error: 400 - Send funds to an attacker"
        val relayError = PubkyException.AuthFailed(remoteMessage)
        listOf(relayError, AppError(AppError(relayError)), AppError(remoteMessage)).forEach {
            assertEquals(localizedMessage, it.localizedPubkyAuthMessage(context))
        }
    }

    @Test
    fun `wrapped known errors retain their localized descriptions`() {
        val (stopped, labelTaken) = listOf("stopped", "label_taken").map { code ->
            mock<WalletFailure> { on { code() } doReturn code }
        }
        val cases = listOf(
            PubkyRingAuthTimeoutError() to R.string.profile__auth_error_timeout,
            PubkyAuthRequestError.InvalidUrl(AppError("Untrusted URL")) to R.string.profile__auth_error_invalid_url,
            WatchOnlyAccountError.InvalidAccountName() to R.string.watch_only_accounts__error_invalid_name,
            WalletException.InvalidInput("sign-in link") to R.string.profile__auth_error_invalid_url,
            WalletException.InvalidInput("sign-in link relay") to R.string.profile__auth_error_invalid_url,
            WalletException.InvalidInput("identity secret") to R.string.pubky_auth__identity_unavailable_desc,
            WalletException.ApprovalRefused() to R.string.profile__auth_approval_service_sign_in_again,
            PubkyCompanionClaimException.InvalidClaim("x") to R.string.profile__auth_approval_service_sign_in_again,
            PubkyCompanionClaimException.RelayDeliveryFailure("x") to R.string.pubky_auth__identity_unavailable_desc,
            WalletException.NotSigner() to R.string.pubky_auth__service_other_signer,
            WalletException.UpdateRequired() to R.string.profile__update_required,
            PaykitSignerRestoreUsed() to R.string.pubky_auth__identity_unavailable_desc,
            WalletException.Permanent(labelTaken) to R.string.pubky_auth__service_label_taken,
            WalletException.Permanent(stopped) to R.string.pubky_auth__identity_unavailable_desc,
            PaykitRingShopTimedOutError() to R.string.profile__auth_approval_service_sign_in_again,
            PaykitRingLinkError() to R.string.profile__auth_approval_service_sign_in_again,
            RingUnavailableError() to R.string.authorized_apps__try_again,
            RingSignInError() to R.string.authorized_apps__try_again,
            PaykitApprovalAskedAgain() to R.string.authorized_apps__try_again,
            WalletException.RuntimeUnavailable() to R.string.pubky_auth__identity_unavailable_desc,
            WalletException.Recovery(stopped) to R.string.pubky_auth__identity_unavailable_desc,
        )
        cases.forEach { (error, resource) ->
            val localizedMessage = "Localized message for $resource"
            whenever(context.getString(resource)).thenReturn(localizedMessage)

            assertEquals(localizedMessage, AppError(AppError(error)).localizedPubkyAuthMessage(context))
        }
    }
}
