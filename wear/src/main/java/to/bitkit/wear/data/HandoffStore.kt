package to.bitkit.wear.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import to.bitkit.wearlink.HandoffInbox
import to.bitkit.wearlink.PayRequestDoc
import to.bitkit.wearlink.PayResult
import to.bitkit.wearlink.PayResultDoc
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The payment requests the paired phone handed to the watch, in memory only, between their arrival over the link and
 * the link that opens them (`docs/wear.md`, Pairing › Payment handoff). The link only names a request's id: the
 * request itself is taken from here, once and within [HandoffInbox.WINDOW_MS]. A request the app drops after it was
 * kept is reported in [dropped], so the phone is told: busy for a send under way, refused where the app cannot show
 * it, as outside Home.
 */
@Singleton
class HandoffStore internal constructor(nowMs: () -> Long) {
    companion object {
        private const val DROPPED_BUFFER = 8
        private const val LIGHTNING_SCHEME = "lightning"

        /**
         * The human-readable part of a BOLT11 invoice that carries its amount: `ln`, the network (mainnet, testnet,
         * signet or regtest), and the amount with its optional multiplier.
         */
        private val BOLT11_AMOUNT_HRP = Regex("^ln(bcrt|tbs|tb|bc)[1-9][0-9]*[munp]?$")

        /**
         * [input] as the `lightning:` link the watch opens, or null when it is not what the phone hands over: a
         * BOLT11 invoice that carries its amount, with or without the `lightning:` scheme, in any case. An invoice
         * without an amount, an LNURL, a Lightning address, an offer and every other scheme are refused. Only the
         * invoice's human-readable part is read here; the send flow decodes and checks the invoice itself.
         */
        fun lightningLink(input: String): String? {
            val invoice = when {
                !input.contains(':') -> input
                input.startsWith("$LIGHTNING_SCHEME:", ignoreCase = true) -> input.substringAfter(':')
                else -> return null
            }
            // The data part's characters leave out '1', so the last one ends the human-readable part.
            val hrp = invoice.lowercase().substringBeforeLast('1', missingDelimiterValue = "")
            if (!BOLT11_AMOUNT_HRP.matches(hrp) || invoice.length == hrp.length + 1) return null
            return "$LIGHTNING_SCHEME:$invoice"
        }
    }

    @Inject
    constructor() : this(System::currentTimeMillis)

    private val inbox = HandoffInbox(nowMs)
    private val _dropped = MutableSharedFlow<PayResultDoc>(extraBufferCapacity = DROPPED_BUFFER)

    /** The kept requests the app dropped, each with what the phone is told of it. */
    val dropped: Flow<PayResultDoc> = _dropped.asSharedFlow()

    /** Keeps [request]; false when its id was seen before. */
    fun put(request: PayRequestDoc): Boolean = inbox.put(request)

    /** The input of the request [id], once, while it is new enough; null otherwise. */
    fun take(id: String): String? = inbox.take(id)

    /**
     * The app dropped the kept request [id]: with [isBusy] for a send under way, which the phone hears as busy, and
     * otherwise because it cannot be shown, which the phone hears as a refusal.
     */
    fun onDropped(id: String, isBusy: Boolean) {
        _dropped.tryEmit(PayResultDoc(id, if (isBusy) PayResult.Busy else PayResult.Refused))
    }
}
