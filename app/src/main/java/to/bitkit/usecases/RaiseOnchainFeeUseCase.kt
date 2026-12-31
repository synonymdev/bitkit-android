package to.bitkit.usecases

import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.WalletScope
import to.bitkit.onchain.redacted
import to.bitkit.repositories.OnchainOpenPayment
import to.bitkit.repositories.OnchainOpenPaymentsRepo
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject

/** The payment is not in the state any more in which the user was asked about it. Nothing was sent. */
class OnchainPaymentStateChanged : AppError("The state of the payment changed")

/**
 * "Raise the fee" of a closed payment from Savings that no server is known to have, at the same amount. An open one is
 * retried on Payment Pending, and an accepted one is boosted.
 */
class RaiseOnchainFeeUseCase @Inject constructor(
    private val openPayments: OnchainOpenPaymentsRepo,
    private val paykitPaymentProofRepo: PaykitPaymentProofRepo,
    private val sparkRepo: SparkRepo,
    private val authorizeSendAgain: AuthorizeSendAgainUseCase,
) {
    companion object {
        private const val TAG = "RaiseOnchainFeeUseCase"
    }

    /** Whether the fee of [activity] can be raised, by what is known without asking the wallet. */
    fun observe(activity: OnchainActivity): Flow<Boolean> = openPayments.openPayments.map { payments ->
        runSuspendCatching { payments.of(activity) != null }
            .onFailure { Logger.warn("Failed to look for a fee to raise: ${redacted(it)}", context = TAG) }
            .getOrDefault(false)
    }

    /** The payment of [activity] when its fee can be raised, by the wallet's records of now; null for a boost. */
    suspend fun find(activity: OnchainActivity): OnchainOpenPayment? = openPayments.readNow().of(activity)

    /**
     * To be called right before the replacement of [activity] is handed over, and as [isRaise] before its fee is shown.
     * Throws when it may not be sent. One that was accepted meanwhile is an ordinary boost, except for a transfer. One
     * that is open but cannot be raised has an open send, was replaced by another payment, or is an older version.
     */
    suspend fun authorize(activity: OnchainActivity, isRaise: Boolean) {
        val open = openPayments.readNow()
        val payment = open.of(activity)
        if (payment == null) {
            val isOpen = open.any { it.txids.any { txid -> txid.equals(activity.txId, ignoreCase = true) } }
            if (activity.isTransfer || isOpen || openPayments.isDropped(activity.txId)) {
                throw OnchainPaymentStateChanged()
            }
            return
        }
        // Not asked for as one: the request, the exit and the PIN were not checked
        if (!isRaise) throw OnchainPaymentStateChanged()
        val paidBy = if (activity.isTransfer) {
            null
        } else {
            paykitPaymentProofRepo.requestOfOnchainPayment(payment.txids).getOrThrow()
        }
        authorizeSendAgain(
            OnchainSendAgain(
                address = activity.address,
                amountSats = activity.value,
                txids = payment.txids,
                requestId = paidBy?.first,
                payerIdentity = paidBy?.second,
            )
        ).getOrThrow()
    }

    private suspend fun List<OnchainOpenPayment>.of(activity: OnchainActivity): OnchainOpenPayment? {
        val isOwn = activity.walletId == WalletScope.default && activity.txType == PaymentType.SENT
        if (!isOwn || activity.confirmed) return null
        val payment = find { it.txid.equals(activity.txId, ignoreCase = true) && it.attempt == null && !it.isReplaced }
        // The order behind another transfer is not known any more, and Blocktank no longer sells channels
        return payment?.takeIf { !activity.isTransfer || sparkRepo.isTransferToSpark(activity.address, it.txids) }
    }
}
