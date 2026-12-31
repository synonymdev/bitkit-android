package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainWalletException
import org.junit.Test
import to.bitkit.R
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OnchainRefusalTest {
    private fun case(error: OnchainWalletException) = requireNotNull(OnchainError.of(error))

    @Test
    fun `each error of core has its text on a send, with its rate or its payment`() {
        val expected = mapOf(
            OnchainWalletException.UnsettledBroadcastPaysAddress("tx") to
                OnchainRefusal(R.string.wallet__send_error_address_unsettled, earlierTxid = "tx"),
            OnchainWalletException.DroppedBroadcastPaysAddress("tx") to
                OnchainRefusal(R.string.wallet__send_error_address_unsettled, earlierTxid = "tx"),
            OnchainWalletException.ParentTransactionDropped("parent") to
                OnchainRefusal(R.string.wallet__send_error_parent_dropped, earlierTxid = "parent"),
            OnchainWalletException.ReplacementFeeTooLow(1_001uL) to
                OnchainRefusal(R.string.wallet__send_fee_minimum, minFeeRate = 5uL),
            OnchainWalletException.FeeRateTooLow(1_001uL) to
                OnchainRefusal(R.string.wallet__send_fee_too_low, minFeeRate = 5uL),
            OnchainWalletException.TooManyUnconfirmedAncestors() to
                OnchainRefusal(R.string.wallet__send_error_unconfirmed_chain),
            OnchainWalletException.UneconomicalOutputs() to
                OnchainRefusal(R.string.wallet__send_error_coins_not_worth_fee),
        )
        for ((error, refusal) in expected) {
            assertEquals(refusal, case(error).refusalOnSend(), error::class.simpleName)
        }
        assertEquals(R.string.wallet__onchain_rejected, OnchainError.Refused("fee").refusalOnSend()?.text)
        assertNull(case(OnchainWalletException.InsufficientFunds()).refusalOnSend())
    }

    @Test
    fun `no text of a retry says that nothing was sent`() {
        val errors = listOf(
            OnchainWalletException.UnsettledBroadcastPaysAddress("tx"),
            OnchainWalletException.DroppedBroadcastPaysAddress("tx"),
            OnchainWalletException.ReplacementFeeTooLow(1_001uL),
            OnchainWalletException.TransactionMayFundChannel(),
        ).map(::case) + OnchainError.Refused("fee")
        val saysNothingWasSent = setOf(R.string.wallet__send_fee_minimum, R.string.wallet__onchain_rejected)

        val texts = errors.map { requireNotNull(it.refusalOnRetry()).text }

        assertEquals(errors.size, texts.toSet().size)
        assertEquals(emptySet(), texts.toSet() intersect saysNothingWasSent)
    }

    @Test
    fun `sending again tells spent coins from coins in use, and a dropped parent by its id`() {
        assertEquals(
            R.string.wallet__send_again_coins_spent,
            case(OnchainWalletException.InputsAlreadySpent()).refusalOnSendAgain()?.text,
        )
        assertEquals(
            R.string.wallet__send_again_later,
            case(OnchainWalletException.UtxoNotSpendable()).refusalOnSendAgain()?.text,
        )
        assertEquals(
            "parent",
            case(OnchainWalletException.ParentTransactionDropped("parent")).refusalOnSendAgain()?.earlierTxid,
        )
    }

    @Test
    fun `each error of core has its text on a boost`() {
        val expected = mapOf(
            OnchainWalletException.ReplacementFeeTooLow(1_001uL) to
                OnchainRefusal(R.string.wallet__send_fee_minimum, minFeeRate = 5uL),
            OnchainWalletException.FeeRateTooLow(1_001uL) to
                OnchainRefusal(R.string.wallet__send_fee_too_low, minFeeRate = 5uL),
            OnchainWalletException.TransactionMayFundChannel() to
                OnchainRefusal(R.string.wallet__boost_error_fee_fixed),
            OnchainWalletException.TransactionNotOwned() to
                OnchainRefusal(R.string.wallet__boost_error_fee_fixed),
            OnchainWalletException.TransactionNotReplaceable() to
                OnchainRefusal(R.string.wallet__boost_error_fee_fixed),
            OnchainWalletException.NoChangeOutput() to
                OnchainRefusal(R.string.wallet__boost_error_no_change),
            OnchainWalletException.InsufficientFunds() to
                OnchainRefusal(R.string.wallet__boost_error_funds),
            OnchainWalletException.TransactionHasDescendant("child") to
                OnchainRefusal(R.string.wallet__boost_error_descendant, earlierTxid = "child"),
            OnchainWalletException.UneconomicalOutputs() to
                OnchainRefusal(R.string.wallet__send_error_coins_not_worth_fee),
            OnchainWalletException.TooManyUnconfirmedAncestors() to
                OnchainRefusal(R.string.wallet__send_error_unconfirmed_chain),
            OnchainWalletException.ParentTransactionDropped("parent") to
                OnchainRefusal(R.string.wallet__send_error_parent_dropped, earlierTxid = "parent"),
        )
        for ((error, refusal) in expected) {
            assertEquals(refusal, case(error).refusalOnBoost(), error::class.simpleName)
        }
        assertNull(case(OnchainWalletException.Connection("refused")).refusalOnBoost())
    }

    @Test
    fun `raising a fee says what a payment of everything waits for, and else what a boost says`() {
        val expected = mapOf(
            OnchainWalletException.NoChangeOutput() to R.string.wallet__raise_fee_all_sent,
            OnchainWalletException.InputsAlreadySpent() to R.string.wallet__send_again_coins_spent,
            OnchainWalletException.UtxoNotSpendable() to R.string.wallet__send_again_later,
            OnchainWalletException.TransactionMayFundChannel() to R.string.wallet__boost_error_fee_fixed,
        )
        for ((error, text) in expected) {
            assertEquals(OnchainRefusal(text), case(error).refusalOnRaise(), error::class.simpleName)
        }
        assertEquals(R.string.wallet__send_again_not_dropped, OnchainError.Gone.refusalOnRaise()?.text)
        assertNull(case(OnchainWalletException.Connection("refused")).refusalOnRaise())
    }
}
