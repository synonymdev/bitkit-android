package to.bitkit.onchain

import android.content.Context
import androidx.annotation.StringRes
import to.bitkit.R

/**
 * Why a payment from Savings could not be sent, in words, and what the user can do about it.
 *
 * @property minFeeRate The lowest rate in sat/vB that works, to be filled in for the user.
 * @property earlierTxid The payment that has to be dealt with first. The same payment fails again until then.
 */
data class OnchainRefusal(
    @StringRes val text: Int,
    val minFeeRate: ULong? = null,
    val earlierTxid: String? = null,
)

fun Context.textOf(refusal: OnchainRefusal): String =
    getString(refusal.text).replace("{rate}", refusal.minFeeRate?.toString().orEmpty())

/** For a new payment, of which nothing was sent. Null for a reason without a text of its own. */
fun OnchainError.refusalOnSend(): OnchainRefusal? = when (this) {
    is OnchainError.ReplacementFeeTooLow -> OnchainRefusal(R.string.wallet__send_fee_minimum, minSatsPerVByte)
    is OnchainError.FeeRateTooLow -> OnchainRefusal(R.string.wallet__send_fee_too_low, minSatsPerVByte)
    is OnchainError.UnsettledPayment -> OnchainRefusal(R.string.wallet__send_error_address_unsettled, null, txid)
    is OnchainError.DroppedPayment -> OnchainRefusal(R.string.wallet__send_error_address_unsettled, null, txid)
    is OnchainError.ParentDropped -> OnchainRefusal(R.string.wallet__send_error_parent_dropped, null, txid)
    OnchainError.TooManyUnconfirmed -> OnchainRefusal(R.string.wallet__send_error_unconfirmed_chain)
    OnchainError.CoinsNotWorthFee -> OnchainRefusal(R.string.wallet__send_error_coins_not_worth_fee)
    is OnchainError.Refused -> OnchainRefusal(R.string.wallet__onchain_rejected)
    else -> null
}

/** For the retry of an open payment, whose first copy can still go through. */
fun OnchainError.refusalOnRetry(): OnchainRefusal? = when (this) {
    is OnchainError.ReplacementFeeTooLow -> OnchainRefusal(R.string.wallet__send_retry_fee_minimum, minSatsPerVByte)
    is OnchainError.FeeRateTooLow -> OnchainRefusal(R.string.wallet__send_fee_too_low, minSatsPerVByte)
    is OnchainError.UnsettledPayment -> OnchainRefusal(R.string.wallet__send_retry_address_unsettled, null, txid)
    is OnchainError.DroppedPayment -> OnchainRefusal(R.string.wallet__send_retry_address_dropped, null, txid)
    is OnchainError.ParentDropped -> OnchainRefusal(R.string.wallet__send_error_parent_dropped, null, txid)
    OnchainError.TooManyUnconfirmed -> OnchainRefusal(R.string.wallet__send_error_unconfirmed_chain)
    OnchainError.AmountFixed -> OnchainRefusal(R.string.wallet__send_retry_amount_fixed)
    OnchainError.StillChecking -> OnchainRefusal(R.string.wallet__send_retry_checking)
    OnchainError.MayFundChannel -> OnchainRefusal(R.string.wallet__send_retry_fee_fixed)
    OnchainError.CoinsNotWorthFee -> OnchainRefusal(R.string.wallet__send_error_coins_not_worth_fee)
    is OnchainError.Refused -> OnchainRefusal(R.string.wallet__send_again_refused)
    else -> null
}

/** For a dropped payment that is sent again unchanged. */
fun OnchainError.refusalOnSendAgain(): OnchainRefusal? = when (this) {
    is OnchainError.ParentDropped -> OnchainRefusal(R.string.wallet__send_error_parent_dropped, null, txid)
    OnchainError.CoinsSpent -> OnchainRefusal(R.string.wallet__send_again_coins_spent)
    OnchainError.CoinsChanged -> OnchainRefusal(R.string.wallet__send_again_later)
    OnchainError.Gone -> OnchainRefusal(R.string.wallet__send_again_not_dropped)
    is OnchainError.Refused -> OnchainRefusal(R.string.wallet__send_again_refused)
    else -> null
}

/** For a boost of a payment that is on the network. Nothing was sent, and the payment stays as it is. */
fun OnchainError.refusalOnBoost(): OnchainRefusal? = when (this) {
    is OnchainError.ReplacementFeeTooLow -> OnchainRefusal(R.string.wallet__send_fee_minimum, minSatsPerVByte)
    is OnchainError.FeeRateTooLow -> OnchainRefusal(R.string.wallet__send_fee_too_low, minSatsPerVByte)
    is OnchainError.ParentDropped -> OnchainRefusal(R.string.wallet__send_error_parent_dropped, null, txid)
    is OnchainError.HasDescendant -> OnchainRefusal(R.string.wallet__boost_error_descendant, null, txid)
    OnchainError.TooManyUnconfirmed -> OnchainRefusal(R.string.wallet__send_error_unconfirmed_chain)
    OnchainError.CoinsNotWorthFee -> OnchainRefusal(R.string.wallet__send_error_coins_not_worth_fee)
    OnchainError.InsufficientFunds -> OnchainRefusal(R.string.wallet__boost_error_funds)
    OnchainError.NothingForFee -> OnchainRefusal(R.string.wallet__boost_error_no_change)
    OnchainError.MayFundChannel,
    OnchainError.UseCpfp -> OnchainRefusal(R.string.wallet__boost_error_fee_fixed)

    else -> null
}

/** For a higher fee of a closed payment that no server is known to have. Nothing was sent. */
fun OnchainError.refusalOnRaise(): OnchainRefusal? = when (this) {
    OnchainError.NothingForFee -> OnchainRefusal(R.string.wallet__raise_fee_all_sent)
    OnchainError.CoinsSpent -> OnchainRefusal(R.string.wallet__send_again_coins_spent)
    OnchainError.CoinsChanged -> OnchainRefusal(R.string.wallet__send_again_later)
    OnchainError.Gone -> OnchainRefusal(R.string.wallet__send_again_not_dropped)
    else -> refusalOnBoost()
}
