package to.bitkit.services.paykit

import com.synonym.paykit.AllowanceList
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.OneTimeRequestList
import com.synonym.paykit.PayeeActivityList
import com.synonym.paykit.RecurringRequestList
import com.synonym.paykit.WalletException
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.Logger

// A restored wallet lists what it has before it read all its records, and one with a new certificate can lack some for
// a moment. The screens show such a list, and whatever decides something by a list goes by a whole one only.

internal suspend fun OneTimeRequestList.whole(wallet: NativeWallet) = also { requireWhole(complete, wallet) }

internal suspend fun RecurringRequestList.whole(wallet: NativeWallet) = also { requireWhole(complete, wallet) }

internal suspend fun PayeeActivityList.whole(wallet: NativeWallet) = also { requireWhole(complete, wallet) }

internal suspend fun AllowanceList.whole(wallet: NativeWallet) = also { requireWhole(complete, wallet) }

/** The one-time requests that Paykit's store holds, as they stand at [nowMs]. Fails while some can be missing. */
internal suspend fun NativeWallet.oneTimeRequests(nowMs: Long): List<PaykitIncomingRequest> =
    requests().whole(this).entries.mapNotNull { request ->
        PubkyPublicKeyFormat.fromBytes(request.id.payee)?.let { PaykitIncomingRequest.from(request, it, nowMs) }
    }

private suspend fun requireWhole(complete: Boolean, wallet: NativeWallet) {
    if (complete) return
    // No read of a wallet that another phone goes on with completes it.
    throw if (wallet.paused() != null) PaykitRequestsError.WalletPaused() else PaykitRequestsError.RecordsNotListed()
}

/** Only a locally incomplete list is an expected wait. Keep the original diagnostics for SDK errors. */
internal inline fun Throwable.logListRead(context: String, warn: () -> Unit) {
    if (this is PaykitRequestsError.RecordsNotListed) {
        Logger.debug("Waiting for Paykit to list all records", context = context)
    } else {
        warn()
    }
}

/**
 * Whether the wallet hasn't read all its records yet, so what it holds is still to come. It can't while the keys to
 * what a new certificate reads are missing.
 */
internal fun Throwable.isRecordsNotListed(): Boolean = this is PaykitRequestsError.RecordsNotListed ||
    this is WalletException.RetryLater && failure.code() in setOf("records_not_listed", "scope_keys_awaited")

/** Whether only a whole list was missing, so that what there is can be shown. */
internal fun Throwable.isListIncomplete(): Boolean = isRecordsNotListed() || this is PaykitRequestsError.WalletPaused
