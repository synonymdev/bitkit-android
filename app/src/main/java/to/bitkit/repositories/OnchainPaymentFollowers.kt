package to.bitkit.repositories

import to.bitkit.onchain.OnchainHandedOn
import to.bitkit.onchain.OnchainReplacement
import to.bitkit.onchain.OnchainTxidFollower
import javax.inject.Inject
import javax.inject.Singleton

/** What follows payments from Savings by their transaction id: transfers to Spending and the running Spark exit. */
@Singleton
class OnchainPaymentFollowers @Inject constructor(
    private val sparkRepo: SparkRepo,
    private val sparkExitRepo: SparkExitRepo,
) : OnchainTxidFollower {
    override suspend fun handOn(replacement: OnchainReplacement): OnchainHandedOn {
        // A payment is one or the other, so one record is written
        if (replacement.mayFundSpending) sparkRepo.handOnDeposit(replacement)?.let { return it }
        return sparkExitRepo.handOnFunding(replacement) ?: OnchainHandedOn.Nothing
    }
}
