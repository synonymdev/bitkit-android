package to.bitkit.models

import androidx.compose.runtime.Stable
import kotlinx.serialization.Serializable

@Stable
@Serializable
data class BalanceState(
    val totalOnchainSats: ULong = 0uL,
    val sparkBalanceSats: ULong? = null,
    val sparkPendingDepositSats: ULong? = null,
) {
    val totalSats
        get() = totalOnchainSats
            .safe()
            .plus(totalLightningSats.safe())
            .safe()
            .plus(balanceInTransferToSavings.safe())
            .safe()
            .plus(balanceInTransferToSpending.safe())

    val totalHardwareSats get() = hardwareWallets.fold(0uL) { acc, wallet -> acc.safe() + wallet.sats.safe() }

    val totalWithHardwareSats get() = totalSats.safe() + totalHardwareSats.safe()
}
