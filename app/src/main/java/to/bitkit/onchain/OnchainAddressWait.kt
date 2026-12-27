package to.bitkit.onchain

/** What the receive screen shows in place of an on-chain address when there is none. */
enum class OnchainAddressWait {
    /** Nothing holds an address back. */
    NONE,

    /** The wallet has to sync, to read ldk-node's indexes or to scan before it hands out an address. */
    LOADING,

    /** What the address waits for needs the network, and there is none. */
    OFFLINE,

    /** What the address waits for failed. It is tried again, and the user can ask for it. */
    FAILED,
}

/** What an address waits for while the receive screen has none. */
fun OnchainReadinessState.addressWait(): OnchainAddressWait = when {
    phase is OnchainWalletPhase.Unavailable -> OnchainAddressWait.FAILED
    isScanRunning -> OnchainAddressWait.LOADING
    !isCatchingUp && syncedOnce && !scanOwed && !importOwed && !syncOwed -> OnchainAddressWait.NONE
    isOffline -> OnchainAddressWait.OFFLINE
    isLastSyncFailed || isLastScanFailed -> OnchainAddressWait.FAILED
    else -> OnchainAddressWait.LOADING
}

/** Whether no address could be had because the on-chain wallet is not that far, which is not an error to show. */
fun Throwable.isOnchainWalletNotReady(): Boolean =
    generateSequence(this) { it.cause }.any { it is OnchainWalletScanOwed || it is OnchainWalletNotOpen }
