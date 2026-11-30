package to.bitkit.wear.ui

import android.net.Uri

object Routes {
    const val ONBOARDING = "onboarding"

    /** The graph of the restore screens, which share one view model. */
    const val RESTORE = "restore"
    const val RESTORE_START = "restore/start"
    const val RESTORE_WORD_INDEX = "index"
    const val RESTORE_WORD = "restore/word/{$RESTORE_WORD_INDEX}"
    const val RESTORE_CHECKSUM = "restore/checksum"
    const val RESTORE_PASSPHRASE = "restore/passphrase"
    const val WALLET_REMOVED = "wallet_removed"

    /** The home pager, with the balance, receive, activity and settings pages. */
    const val HOME = "home"
    const val ABOUT = "about"

    /** The full-screen QR of a receive invoice. */
    const val RECEIVE_QR = "receive/qr"

    /**
     * The send flow for the payment input in [SEND_INPUT], from a deeplink; [SEND_HANDOFF] when the paired phone
     * handed the request over, which never goes out under QuickPay.
     */
    const val SEND_INPUT = "input"
    const val SEND_HANDOFF = "handoff"
    const val SEND = "send?$SEND_INPUT={$SEND_INPUT}&$SEND_HANDOFF={$SEND_HANDOFF}"

    /** The one-line refusal of a tapped NFC tag without a payment request the watch takes. */
    const val TAG_REFUSED = "tag_refused"

    /** One payment of the activity list, by its id in [ACTIVITY_PAYMENT_ID]. */
    const val ACTIVITY_PAYMENT_ID = "id"
    const val ACTIVITY_DETAIL = "activity/{$ACTIVITY_PAYMENT_ID}"
    const val UNSUPPORTED = "unsupported"

    /** The pairing with the phone: the confirmation code, and for a watch without a wallet the wallet's arrival. */
    const val PAIR = "pair"

    fun restoreWord(index: Int): String = "restore/word/$index"

    fun send(input: String, isHandoff: Boolean = false): String =
        "send?$SEND_INPUT=${Uri.encode(input)}&$SEND_HANDOFF=$isHandoff"

    fun activityDetail(paymentId: String): String = "activity/${Uri.encode(paymentId)}"
}
