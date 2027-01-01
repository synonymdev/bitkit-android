package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainFeeRate
import com.synonym.bitkitcore.OnchainWalletException
import org.lightningdevkit.ldknode.NodeException
import to.bitkit.utils.LdkError
import to.bitkit.utils.ServiceError

/** The wallet refused to build the transaction, as one of the coins it was asked to spend is not there any more. */
val Throwable.isCoinGone: Boolean
    get() = generateSequence(this) { it.cause }.any { it is OnchainWalletException.UtxoNotSpendable }

/**
 * Why an on-chain transaction could not be built or sent, the same for every wallet behind [OnchainBackend]. The
 * wallets throw their own errors, so each keeps its text; [of] tells code which case one is. No case decides that
 * nothing was sent: only [PreparedOnchainSendRefused] does.
 */
sealed interface OnchainError {
    data object InsufficientFunds : OnchainError
    data object CannotBuild : OnchainError
    data class AmountBelowDust(val minSats: ULong) : OnchainError

    /** The lowest rate that replaces what a node may still hold, in sat/vB rounded up and in the wallet's own unit. */
    data class ReplacementFeeTooLow(val minSatsPerVByte: ULong, val minSatPerKwu: ULong) : OnchainError

    /** The lowest rate a node takes, in sat/vB rounded up. */
    data class FeeRateTooLow(val minSatsPerVByte: ULong) : OnchainError
    data object CoinsNotWorthFee : OnchainError
    data object CoinsChanged : OnchainError

    /** Another payment spent the coins of the one that was to be sent again. */
    data object CoinsSpent : OnchainError

    /** The payment sent all of its coins and may not pay less, so its fee cannot be raised with them. */
    data object AmountFixed : OnchainError

    /** Whether the payment is on the network is not known yet, and its coins count as spent until then. */
    data object StillChecking : OnchainError
    data object TooManyUnconfirmed : OnchainError
    data class UnsettledPayment(val txid: String) : OnchainError
    data class DroppedPayment(val txid: String) : OnchainError
    data class ParentDropped(val txid: String) : OnchainError
    data object UseCpfp : OnchainError

    /** The payment sent all of its coins and there is no other one that could pay a higher fee. */
    data object NothingForFee : OnchainError

    /** Its fee cannot change, as a channel may wait for exactly this transaction. */
    data object MayFundChannel : OnchainError
    data class HasDescendant(val txid: String) : OnchainError
    data class Refused(val reason: String) : OnchainError
    data object Gone : OnchainError
    data object Connection : OnchainError
    data object NotReady : OnchainError
    data class Other(val message: String) : OnchainError

    companion object {
        /** The case of [error], looking through the wrappers the journal and the wallets add; null for other errors. */
        fun of(error: Throwable?): OnchainError? = when (error) {
            null -> null
            is OnchainWalletException -> ofCore(error)
            is NodeException -> ofNode(error)
            is LdkError -> error.nodeException?.let(::ofNode)
            is OnchainSendRefusedByServer -> Refused(error.reason)
            is OnchainCancelCannotOutbid -> CoinsNotWorthFee
            is OnchainRetryAmountFixed -> AmountFixed
            is OnchainRetryStillChecking -> StillChecking
            is OnchainWalletNotOpen,
            is OnchainWalletScanOwed,
            is OnchainReservedIndexesUnreadable,
            is ServiceError.NodeNotSetup -> NotReady

            else -> of(error.cause.takeIf { it !== error })
        }

        @Suppress("CyclomaticComplexMethod")
        internal fun ofCore(error: OnchainWalletException): OnchainError = when (error) {
            is OnchainWalletException.InsufficientFunds,
            is OnchainWalletException.NoSpendableOutputs -> InsufficientFunds

            is OnchainWalletException.SigningFailed,
            is OnchainWalletException.TransactionVerificationFailed,
            is OnchainWalletException.TransactionTooLarge,
            is OnchainWalletException.InvalidAddress,
            is OnchainWalletException.AddressNetworkMismatch,
            is OnchainWalletException.ZeroAmount -> CannotBuild

            is OnchainWalletException.AmountBelowDust -> AmountBelowDust(error.minSats)
            is OnchainWalletException.ReplacementFeeTooLow -> replacementFeeTooLow(error.minSatPerKwu)
            is OnchainWalletException.FeeRateTooLow ->
                FeeRateTooLow(OnchainFeeRate(error.minSatPerKwu).toSatsPerVByteCeil())

            is OnchainWalletException.UneconomicalOutputs -> CoinsNotWorthFee

            is OnchainWalletException.InputsAlreadySpent -> CoinsSpent
            is OnchainWalletException.UtxoNotSpendable,
            is OnchainWalletException.PreparedSendExpired,
            is OnchainWalletException.PreparedSendCancelled -> CoinsChanged

            is OnchainWalletException.TooManyUnconfirmedAncestors -> TooManyUnconfirmed
            is OnchainWalletException.UnsettledBroadcastPaysAddress -> UnsettledPayment(error.txid)
            is OnchainWalletException.TransactionAlreadyBroadcast -> UnsettledPayment(error.txid)
            is OnchainWalletException.DroppedBroadcastPaysAddress -> DroppedPayment(error.txid)
            is OnchainWalletException.ParentTransactionDropped -> ParentDropped(error.parentTxid)

            is OnchainWalletException.TransactionMayFundChannel -> MayFundChannel
            is OnchainWalletException.TransactionNotOwned,
            is OnchainWalletException.TransactionNotReplaceable -> UseCpfp

            is OnchainWalletException.NoChangeOutput -> NothingForFee

            is OnchainWalletException.TransactionHasDescendant -> HasDescendant(error.descendantTxid)

            is OnchainWalletException.TransactionNotFound,
            is OnchainWalletException.TransactionAlreadyConfirmed -> Gone

            is OnchainWalletException.Connection,
            is OnchainWalletException.Timeout,
            is OnchainWalletException.SyncSuperseded,
            is OnchainWalletException.SyncFailed -> Connection

            is OnchainWalletException.WalletStopped -> NotReady

            is OnchainWalletException.AccountNotRegistered,
            is OnchainWalletException.AccountXpubMismatch,
            is OnchainWalletException.AddressTypeAlreadyMonitored,
            is OnchainWalletException.AddressTypeIsPrimary,
            is OnchainWalletException.AddressTypeNotMonitored,
            is OnchainWalletException.FeeEstimateUnavailable,
            is OnchainWalletException.FeeRateTooHigh,
            is OnchainWalletException.Internal,
            is OnchainWalletException.InvalidIndex,
            is OnchainWalletException.InvalidInput,
            is OnchainWalletException.InvalidMnemonic,
            is OnchainWalletException.InvalidServerUrl,
            is OnchainWalletException.NetworkMismatch,
            is OnchainWalletException.Persistence,
            is OnchainWalletException.PreparedSendAlreadyBroadcast,
            is OnchainWalletException.RevealLimitExceeded,
            is OnchainWalletException.SeedMismatch,
            is OnchainWalletException.ServerNetworkMismatch,
            is OnchainWalletException.StoreCorrupt,
            is OnchainWalletException.StoreInUse,
            is OnchainWalletException.StoreUnsupportedVersion,
            is OnchainWalletException.TransactionFeeUnknown -> Other(error.message.orEmpty())
        }

        private fun ofNode(error: NodeException): OnchainError = when (error) {
            is NodeException.InsufficientFunds -> InsufficientFunds

            is NodeException.OnchainTxCreationFailed,
            is NodeException.InvalidAmount,
            is NodeException.WalletOperationFailed -> CannotBuild

            is NodeException.TransactionNotFound,
            is NodeException.TransactionAlreadyConfirmed -> Gone

            is NodeException.NotRunning -> NotReady
            else -> Other(error.message.orEmpty())
        }

        private fun replacementFeeTooLow(minSatPerKwu: ULong) =
            ReplacementFeeTooLow(OnchainFeeRate(minSatPerKwu).toSatsPerVByteCeil(), minSatPerKwu)
    }
}
