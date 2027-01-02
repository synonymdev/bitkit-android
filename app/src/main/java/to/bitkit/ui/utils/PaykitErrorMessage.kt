package to.bitkit.ui.utils

import android.content.Context
import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.DispatchApprovalException
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.InternalException
import com.synonym.paykit.MethodException
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.RingApprovalUnanswered
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger

private const val TAG = "PaykitErrorMessage"

/** Marks the [pausedToast]. */
const val PAUSED_TOAST = "WalletPausedToast"

/** Marks the warning of a failed backup when only Paykit's is due, which ends once another phone goes on with it. */
const val PAYKIT_BACKUP_TOAST = "PaykitBackupFailedToast"

/** Marks the toast of [sendUnconfirmed]. */
const val UNCONFIRMED_TOAST = "PaymentRequestUnconfirmedToast"

/** Marks the toast that an Allowance paid. */
const val ALLOWANCE_PAID_TOAST = "AllowancePaidToast"
const val ALLOWANCE_LIMIT_TOAST = "AllowanceLimitToast"
const val ALLOWANCE_OFFER_TOAST = "AllowanceOfferAcceptedToast"

/** The toast of a refusal because another phone goes on with the wallet, in the words of its card. Null for others. */
fun Throwable.pausedToast(context: Context): Toast? {
    if (!PaykitWalletService.isFromPause(this)) return null
    return Toast(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.subscriptions__phone_paused_title),
        description = context.getString(R.string.subscriptions__phone_paused_description),
        autoHide = true,
        testTag = PAUSED_TOAST,
    )
}

/** Shows the [pausedToast] of [error], and answers whether there was one. */
suspend fun ToastEventBus.sendPaused(error: Throwable, context: Context): Boolean {
    send(error.pausedToast(context) ?: return false)
    return true
}

/** Shows the [pausedToast] of [error], or else an error toast with its [toastDescription]. */
suspend fun ToastEventBus.sendDescribed(error: Throwable, context: Context) {
    if (sendPaused(error, context)) return
    send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = error.toastDescription(context)?.takeIf(String::isNotBlank)
            ?: context.getString(R.string.common__error_body),
    )
}

/** Tells that Paykit hasn't confirmed yet what the user did, which may still go through. */
suspend fun ToastEventBus.sendUnconfirmed(context: Context) = send(
    type = Toast.ToastType.INFO,
    title = context.getString(R.string.subscriptions__pending),
    description = context.getString(R.string.subscriptions__unanswered_description),
    testTag = UNCONFIRMED_TOAST,
)

/** What a toast says about this error: a retry hint for one of Paykit or Pubky, whose own text is a raw SDK detail. */
fun Throwable.toastDescription(context: Context): String? {
    if (this is PaykitRequestsError.Unavailable) return context.getString(R.string.wallet__payment_request_unavailable)
    if (this is PaykitRequestsError.Expired) return context.getString(R.string.wallet__payment_request_expired)
    if (this is PaykitRequestsError.Offline) return context.getString(R.string.hardware__send_broadcast_failed_text)
    if (this is PaykitRequestsError.PreparationTimeout) return context.getString(R.string.other__try_again)
    val error = generateSequence(this) { it.cause }.firstOrNull { it.isPaykitError() } ?: return message
    Logger.error("Showed a retry hint for '${PaykitWalletService.describe(error)}'", this, context = TAG)
    return context.getString(R.string.other__try_again)
}

private fun Throwable.isPaykitError(): Boolean = when (this) {
    is WalletException, is DispatchApprovalException, is MethodException, is StorageException, is HomeserverException,
    is InternalException, is PubkyException, is PaykitWalletClosedError, is RingApprovalUnanswered,
    is PaykitRequestsError.RecordsNotListed,
    -> true

    else -> false
}
