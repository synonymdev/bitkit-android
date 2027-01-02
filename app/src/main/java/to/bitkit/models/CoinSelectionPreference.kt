package to.bitkit.models

import to.bitkit.onchain.OnchainCoinSelection

enum class CoinSelectionPreference {
    SmallestFirst,
    LargestFirst,
    Consolidate,
    FirstInFirstOut,
    LastInFirstOut,
    BranchAndBound,
    SingleRandomDraw,
}

fun CoinSelectionPreference.toCoinSelectAlgorithm(): Result<OnchainCoinSelection> {
    return when (this) {
        CoinSelectionPreference.SmallestFirst -> Result.failure(
            NotImplementedError("SmallestFirst not implemented as algorithm in ldk-node")
        )

        CoinSelectionPreference.LargestFirst -> Result.success(
            OnchainCoinSelection.LARGEST_FIRST
        )

        CoinSelectionPreference.Consolidate -> Result.failure(
            NotImplementedError("Consolidate not implemented as algorithm in ldk-node")
        )

        CoinSelectionPreference.FirstInFirstOut -> Result.success(
            OnchainCoinSelection.OLDEST_FIRST
        )

        CoinSelectionPreference.LastInFirstOut -> Result.failure(
            NotImplementedError("LastInFirstOut not implemented as algorithm in ldk-node")
        )

        CoinSelectionPreference.BranchAndBound -> Result.success(
            OnchainCoinSelection.BRANCH_AND_BOUND
        )

        CoinSelectionPreference.SingleRandomDraw -> Result.success(
            OnchainCoinSelection.SINGLE_RANDOM_DRAW
        )
    }
}
