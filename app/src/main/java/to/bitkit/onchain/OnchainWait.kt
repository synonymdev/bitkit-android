package to.bitkit.onchain

import android.content.Context
import to.bitkit.R

/** Why an on-chain action has to wait for the wallet, and what the user reads then. */
enum class OnchainWait {
    /** The wallet has not looked at its known addresses yet, so nothing is sent from savings. */
    CATCHING_UP,

    /** A full scan runs. A refusal can come from a view as old as the scan. */
    SCANNING,
}

/** What the wallet is busy with, for an on-chain action that was refused with [error]. Null when it is up to date. */
fun OnchainReadinessState.waitAfter(error: Throwable? = null): OnchainWait? = when {
    isCatchingUp || generateSequence(error) { it.cause }.any { it is OnchainWalletScanOwed } -> OnchainWait.CATCHING_UP
    isScanRunning -> OnchainWait.SCANNING
    else -> null
}

/** The text of a refusal, with what the user has to know of [wait]. */
fun Context.refusalText(text: String, wait: OnchainWait?): String = when (wait) {
    OnchainWait.CATCHING_UP ->
        getString(R.string.wallet__onchain_catching_up) + "\n" + getString(R.string.wallet__onchain_keep_open)

    OnchainWait.SCANNING -> text + "\n" + getString(R.string.wallet__onchain_keep_open)
    null -> text
}
