package to.bitkit.onchain

import android.content.Context
import to.bitkit.R

/**
 * Why an on-chain action has to wait for the wallet, and what the user reads then.
 *
 * @property isReason The wallet is why the action was refused, so its text stands in place of the action's own.
 */
enum class OnchainWait(val isReason: Boolean) {
    /** The wallet has not looked at its known addresses yet, so nothing is sent from savings. */
    CATCHING_UP(isReason = true),

    /** Savings can be sent, and only an own address the action needs waits for the scan. */
    ADDRESS_OWED(isReason = true),

    /** A full scan runs. A refusal can come from a view as old as the scan. */
    SCANNING(isReason = false),

    /** The wallet could not be opened, so nothing is known of the savings. */
    UNAVAILABLE(isReason = true),

    /** As [UNAVAILABLE], because the phone could not read or write its storage. */
    UNAVAILABLE_STORAGE(isReason = true),
    ;

    val isUnavailable: Boolean get() = this == UNAVAILABLE || this == UNAVAILABLE_STORAGE

    /** The text asks to keep the app open, so the screen stays on. */
    val asksToKeepOpen: Boolean get() = !isUnavailable
}

/** What the wallet is busy with, for an on-chain action that was refused with [error]. Null when it is up to date. */
fun OnchainReadinessState.waitAfter(error: Throwable? = null): OnchainWait? {
    val causes = generateSequence(error) { it.cause }
    return when {
        phase is OnchainWalletPhase.Unavailable -> phase.wait
        isCatchingUp || isOpening -> OnchainWait.CATCHING_UP
        causes.any { it is OnchainWalletNotOpen } -> OnchainWait.UNAVAILABLE
        causes.any { it is OnchainWalletScanOwed } -> OnchainWait.ADDRESS_OWED
        isScanRunning -> OnchainWait.SCANNING
        else -> null
    }
}

/** [waitAfter] for an action the user just asked for: a wallet that is closed is opened again for the next try. */
fun OnchainReadiness.waitForUser(error: Throwable? = null): OnchainWait? =
    state.value.waitAfter(error).also { if (it?.isUnavailable == true) requestOpen() }

val OnchainWalletPhase.Unavailable.wait: OnchainWait
    get() = if (cause == OnchainUnavailableCause.STORAGE) OnchainWait.UNAVAILABLE_STORAGE else OnchainWait.UNAVAILABLE

/** The text of a refusal, with what the user has to know of [wait]. */
fun Context.refusalText(text: String, wait: OnchainWait?): String = when (wait) {
    OnchainWait.CATCHING_UP ->
        getString(R.string.wallet__onchain_catching_up) + "\n" + getString(R.string.wallet__onchain_keep_open)

    OnchainWait.ADDRESS_OWED -> getString(R.string.wallet__onchain_keep_open)
    OnchainWait.SCANNING -> text + "\n" + getString(R.string.wallet__onchain_keep_open)
    OnchainWait.UNAVAILABLE -> getString(R.string.wallet__onchain_unavailable)
    OnchainWait.UNAVAILABLE_STORAGE -> getString(R.string.wallet__onchain_unavailable_storage)
    null -> text
}
