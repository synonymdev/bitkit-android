package to.bitkit.wear.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import to.bitkit.wearlink.HandoffInbox
import to.bitkit.wearlink.PayRequestDoc
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The payment requests the paired phone handed to the watch, in memory only, between their arrival over the link and
 * the link that opens them (`docs/wear.md`, Pairing › Payment handoff). The link only names a request's id: the
 * request itself is taken from here, once and within [HandoffInbox.WINDOW_MS]. A request the app drops after it was
 * kept, as for a send under way, is reported in [dropped], so the phone is told the watch was busy.
 */
@Singleton
class HandoffStore internal constructor(nowMs: () -> Long) {
    companion object {
        private const val DROPPED_BUFFER = 8
        private const val LIGHTNING_SCHEME = "lightning"

        /**
         * [input] as the `lightning:` link the watch opens, or null when it is no Lightning request: the phone
         * hands over BOLT11 invoices, with or without their scheme, and nothing else is taken.
         */
        fun lightningLink(input: String): String? {
            val link = if (input.contains(':')) input else "$LIGHTNING_SCHEME:$input"
            if (!link.startsWith("$LIGHTNING_SCHEME:", ignoreCase = true)) return null
            return link.takeIf { it.substringAfter(':').isNotBlank() }
        }
    }

    @Inject
    constructor() : this(System::currentTimeMillis)

    private val inbox = HandoffInbox(nowMs)
    private val _dropped = MutableSharedFlow<String>(extraBufferCapacity = DROPPED_BUFFER)

    /** The ids of kept requests the app dropped for a send under way. */
    val dropped: Flow<String> = _dropped.asSharedFlow()

    /** Keeps [request]; false when its id was seen before. */
    fun put(request: PayRequestDoc): Boolean = inbox.put(request)

    /** The input of the request [id], once, while it is new enough; null otherwise. */
    fun take(id: String): String? = inbox.take(id)

    fun onDropped(id: String) {
        _dropped.tryEmit(id)
    }
}
