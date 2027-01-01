package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainWalletException
import org.junit.Test
import org.lightningdevkit.ldknode.NodeException
import to.bitkit.utils.AppError
import to.bitkit.utils.LdkError
import to.bitkit.utils.ServiceError
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class OnchainErrorTest {
    @Test
    fun `the wallet's errors are told apart, with the rate in both units`() {
        // 1001 sat/kwu is above 4 sat/vB, so the next whole rate is 5.
        assertEquals(
            OnchainError.ReplacementFeeTooLow(minSatsPerVByte = 5uL, minSatPerKwu = 1_001uL),
            OnchainError.of(OnchainWalletException.ReplacementFeeTooLow(1_001uL)),
        )
        assertEquals(
            OnchainError.FeeRateTooLow(minSatsPerVByte = 4uL),
            OnchainError.of(OnchainWalletException.FeeRateTooLow(1_000uL)),
        )
        assertEquals(OnchainError.InsufficientFunds, OnchainError.of(OnchainWalletException.InsufficientFunds()))
        assertEquals(OnchainError.CoinsNotWorthFee, OnchainError.of(OnchainWalletException.UneconomicalOutputs()))
        assertEquals(OnchainError.CoinsChanged, OnchainError.of(OnchainWalletException.UtxoNotSpendable()))
        assertEquals(OnchainError.CoinsSpent, OnchainError.of(OnchainWalletException.InputsAlreadySpent()))
        assertEquals(OnchainError.NothingForFee, OnchainError.of(OnchainWalletException.NoChangeOutput()))
        assertEquals(OnchainError.MayFundChannel, OnchainError.of(OnchainWalletException.TransactionMayFundChannel()))
        assertEquals(OnchainError.Connection, OnchainError.of(OnchainWalletException.Connection("refused")))
        assertIs<OnchainError.Other>(OnchainError.of(OnchainWalletException.Internal("disk")))
    }

    @Test
    fun `the node's errors and the wrappers around them give the same cases`() {
        val funds = NodeException.InsufficientFunds("funds")
        assertEquals(OnchainError.InsufficientFunds, OnchainError.of(funds))
        assertEquals(OnchainError.InsufficientFunds, OnchainError.of(LdkError(funds)))
        assertEquals(OnchainError.InsufficientFunds, OnchainError.of(AppError(cause = LdkError(funds))))
        assertEquals(
            OnchainError.InsufficientFunds,
            OnchainError.of(PreparedOnchainSendRefused(OnchainWalletException.InsufficientFunds())),
        )
        assertEquals(OnchainError.NotReady, OnchainError.of(ServiceError.NodeNotSetup()))
        assertEquals(OnchainError.NotReady, OnchainError.of(OnchainWalletNotOpen()))
        assertEquals(OnchainError.NotReady, OnchainError.of(OnchainReservedIndexesUnreadable(IOException("disk"))))
        assertEquals(OnchainError.Refused("conflict"), OnchainError.of(OnchainSendRefusedByServer("conflict")))
    }

    @Test
    fun `an error that is not the wallet's has no case`() {
        assertNull(OnchainError.of(null))
        assertNull(OnchainError.of(IllegalStateException("other")))
        assertNull(OnchainError.of(AppError("other")))
    }
}
