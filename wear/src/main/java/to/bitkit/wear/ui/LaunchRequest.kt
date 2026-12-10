package to.bitkit.wear.ui

import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import androidx.core.content.IntentCompat
import to.bitkit.wear.data.HandoffStore
import to.bitkit.wear.nfc.NdefCodec
import to.bitkit.wear.nfc.nfcPaymentRequest
import to.bitkit.wearlink.LinkHandoff
import to.bitkit.wearlink.LinkPaths

/** What an intent that opened the app asks for, beyond showing it. */
sealed interface LaunchRequest {
    /**
     * Pay the payment input of a `bitcoin:`, `lightning:`, `lnurl:`, `lnurlp:` or `spark:` link, in any case, or
     * the one read from an NFC tag. [pausesAtArrival] is [to.bitkit.wear.data.ScreenMonitor.pauses] when the link
     * or tap arrived, so QuickPay can tell whether the wearer left since; 0 until the activity sets it, which counts
     * every pause. [handoffId] is the id of the request the paired phone handed over, when it is one: such a send
     * never goes out under QuickPay, and the phone is told when it is dropped.
     */
    data class Send(val input: String, val pausesAtArrival: Long = 0, val handoffId: String? = null) : LaunchRequest {
        val isHandoff: Boolean get() = handoffId != null
    }

    /**
     * Open the payment request the paired phone handed over under [id], which the link names alone: the request is
     * taken from what arrived over the link ([to.bitkit.wear.data.HandoffStore]), so any app may send the link.
     */
    data class Handoff(val id: String) : LaunchRequest

    /** Show the receive QR, as from the tile. */
    data object Receive : LaunchRequest

    /** Show the Pair screen, as when the phone starts a pairing; it only shows a screen, so any app may ask. */
    data object Pair : LaunchRequest

    /** Say that the tapped NFC tag holds no payment request the watch takes; never made from a link. */
    data object TagRefused : LaunchRequest

    companion object {
        /** The extra that asks for [Receive], set by the tile. */
        const val EXTRA_OPEN = "to.bitkit.wear.OPEN"
        const val OPEN_RECEIVE = "receive"

        /** The manifest's link schemes, lowercased. `lnurlw` and `lnurlc` are left out: the watch only pays. */
        private val SEND_SCHEMES = setOf("bitcoin", "lightning", "lnurl", "lnurlp", "spark")

        /**
         * The request of an intent with [action], [data] and the [open] extra, or null for a plain launch. For a
         * tapped NFC tag, [tagTexts] holds the texts of the tag's records when the intent carries the tag's
         * message: see [tagInput].
         */
        fun from(action: String?, data: String?, open: String?, tagTexts: List<String>? = null): LaunchRequest? {
            if (open == OPEN_RECEIVE) return Receive
            if (action == Intent.ACTION_VIEW && data?.lowercase()?.startsWith(LinkPaths.PAIR_URI) == true) return Pair
            if (action == Intent.ACTION_VIEW && data?.lowercase()?.startsWith("${LinkPaths.PAY_URI}?") == true) {
                return handoffId(data)?.let(::Handoff)
            }
            val input = when (action) {
                Intent.ACTION_VIEW -> data
                NfcAdapter.ACTION_NDEF_DISCOVERED -> tagInput(data, tagTexts)
                else -> null
            }
            if (input.isNullOrBlank()) return null
            val scheme = input.substringBefore(':', missingDelimiterValue = "").lowercase()
            return if (scheme in SEND_SCHEMES) Send(input) else null
        }

        /**
         * The payment request of a tapped tag, read as the phone reads one: the one request its records hold,
         * [NdefCodec.payableText], or [data], the first record as Android hands it over, when the intent came
         * without the tag's message; then the phone's rewrite and refusal, [nfcPaymentRequest]. Null, so nothing
         * opens, for a tag with several different requests or with a required parameter no flow fulfils.
         */
        internal fun tagInput(data: String?, tagTexts: List<String>?): String? {
            val text = if (tagTexts != null) NdefCodec.payableText(tagTexts) else data
            return text?.takeIf { it.isNotBlank() }?.let(::nfcPaymentRequest)
        }

        /**
         * The send of the payment request the paired phone handed over under [id], [input] as the phone read it: a
         * BOLT11 invoice that carries its amount, with or without its `lightning:` scheme
         * ([HandoffStore.lightningLink]). Null for anything else, which the watch refuses. It never goes out under
         * QuickPay.
         */
        fun handedOff(id: String, input: String): Send? {
            val link = HandoffStore.lightningLink(input) ?: return null
            val send = from(Intent.ACTION_VIEW, link, open = null) as? Send ?: return null
            return send.copy(handoffId = id)
        }

        /** The request id the handoff link [data] names, or null for a link without one the phone makes. */
        private fun handoffId(data: String): String? = data.substringAfter('?').split('&')
            .firstOrNull { it.startsWith("${LinkPaths.PAY_ID}=") }
            ?.substringAfter('=')
            ?.takeIf(LinkHandoff::isId)

        fun from(intent: Intent?): LaunchRequest? =
            intent?.let { from(it.action, it.dataString, it.getStringExtra(EXTRA_OPEN), it.tagTexts()) }

        /** The texts of the records of the tag that sent this intent, or null when it carries no tag message. */
        private fun Intent.tagTexts(): List<String>? {
            if (action != NfcAdapter.ACTION_NDEF_DISCOVERED) return null
            val messages = runCatching {
                IntentCompat.getParcelableArrayExtra(this, NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)
            }.getOrNull()
            if (messages.isNullOrEmpty()) return null
            return messages.filterIsInstance<NdefMessage>().flatMap { NdefCodec.decodeTexts(it.toByteArray()) }
        }
    }
}

/**
 * Whether an intent with [flags] is one Android replays from Recents: the link or the tile's request that once
 * opened the app, sent again long after the wearer saw it. Such an intent is a plain launch, whatever it asks for.
 */
fun isReplayedLaunch(flags: Int): Boolean = flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
