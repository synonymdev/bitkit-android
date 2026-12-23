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
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.Logger

private const val TAG = "PaykitErrorMessage"

/** What a toast says about this error: a retry hint for one of Paykit or Pubky, whose own text is a raw SDK detail. */
fun Throwable.toastDescription(context: Context): String? {
    if (this is PaykitRequestsError.Unavailable) return context.getString(R.string.wallet__payment_request_unavailable)
    val error = generateSequence(this) { it.cause }.firstOrNull { it.isPaykitError() } ?: return message
    Logger.error("Showed a retry hint for '${PaykitWalletService.describe(error)}'", this, context = TAG)
    return context.getString(R.string.other__try_again)
}

private fun Throwable.isPaykitError(): Boolean = when (this) {
    is WalletException, is DispatchApprovalException, is MethodException, is StorageException, is HomeserverException,
    is InternalException, is PubkyException, is PaykitWalletClosedError,
    -> true

    else -> false
}
