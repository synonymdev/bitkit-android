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
    // Also while the scan runs: the wallet hands out an address beside it
    handsOutBeforeScan && isViewKnown -> OnchainAddressWait.NONE
    isScanRunning -> OnchainAddressWait.LOADING
    !scanOwed && isViewKnown -> OnchainAddressWait.NONE
    isOffline -> OnchainAddressWait.OFFLINE
    isLastSyncFailed || isLastScanFailed -> OnchainAddressWait.FAILED
    else -> OnchainAddressWait.LOADING
}

// A scan finds what the import would have told, so after it an import that is still owed holds nothing back
private val OnchainReadinessState.isViewKnown: Boolean
    get() = canSend && syncedOnce && !(importOwed && scanOwed) && !syncOwed && !isAddressUndecided

/** Whether only the on-chain address is missing: receiving on Lightning and Spark goes on without one. */
fun Throwable.isOnlyOnchainAddressMissing(): Boolean = generateSequence(this) { it.cause }.any {
    it is OnchainWalletScanOwed || it is OnchainWalletNotOpen || it is OnchainReservedIndexesUnreadable
}

/** Whether the address comes by itself once the wallet has looked, so that its absence is no error to show. */
fun Throwable.isOnchainScanOwed(): Boolean = generateSequence(this) { it.cause }.any { it is OnchainWalletScanOwed }
