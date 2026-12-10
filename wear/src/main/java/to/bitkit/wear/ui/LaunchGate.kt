package to.bitkit.wear.ui

import to.bitkit.wear.data.HandoffStore
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.nfc.NfcTapFilter
import to.bitkit.wear.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Decides what an intent's request may open, for the whole process: the repeat of a tap and anything that arrives
 * while a send is under way open nothing. It is asked before a request reaches a screen and holds no activity's
 * state, so it decides the same whichever activity instance Android handed the intent to.
 */
@Singleton
class LaunchGate @Inject constructor(
    private val tapFilter: NfcTapFilter,
    private val sendMonitor: SendMonitor,
    private val handoffs: HandoffStore,
) {
    companion object {
        private const val TAG = "LaunchGate"
    }

    /** Whether a send is under way anywhere in the process. */
    val isSending: Boolean get() = sendMonitor.isSending.value

    /**
     * What to show for [request], read from an intent, or null for nothing. For a tapped tag, [isTap], a request
     * that is no [LaunchRequest.Send] becomes the tag's refusal, and a repeat of the last tap, told by the request
     * or else by [tapData], the tag's first record, is dropped. A [LaunchRequest.Handoff] becomes the send of the
     * request the phone handed over under its id, taken once; one dropped for a send under way is reported to the
     * phone as busy, and one that is no request the watch takes as refused.
     */
    fun admit(request: LaunchRequest?, isTap: Boolean = false, tapData: String? = null): LaunchRequest? {
        if (request is LaunchRequest.Handoff && !isTap) return admitHandoff(request)
        val asked = if (isTap) request as? LaunchRequest.Send ?: LaunchRequest.TagRefused else request
        if (isTap) {
            val tapped = (asked as? LaunchRequest.Send)?.input ?: tapData.orEmpty()
            // The filter hears of every tap, also one dropped below, so its repeats stay dropped afterwards.
            if (!tapFilter.isNew(tapped)) {
                Logger.debug("Dropped a repeat of an NFC tap", context = TAG)
                return null
            }
            if (asked is LaunchRequest.TagRefused) {
                Logger.info("Refused an NFC tag without a payment request the watch takes", context = TAG)
            }
        }
        if (asked == null) return null
        if (isSending) {
            Logger.info("Dropped launch request '${asked::class.simpleName}' during a send", context = TAG)
            return null
        }
        return asked
    }

    private fun admitHandoff(request: LaunchRequest.Handoff): LaunchRequest? {
        val input = handoffs.take(request.id) ?: run {
            Logger.info("Dropped a handed-off request that is unknown, taken or too late", context = TAG)
            return null
        }
        if (isSending) {
            Logger.info("Dropped a handed-off request during a send", context = TAG)
            handoffs.onDropped(request.id, isBusy = true)
            return null
        }
        return LaunchRequest.handedOff(request.id, input) ?: run {
            Logger.info("Dropped a handed-off request the watch does not take", context = TAG)
            handoffs.onDropped(request.id, isBusy = false)
            null
        }
    }

    /**
     * The screens dropped [request] after it was admitted: with [isBusy] for a send that started meanwhile, and
     * otherwise because nothing can show it, as outside Home. For a handed-off request the phone is told, busy or
     * refused, so its line does not stay on "sent"; any other request is just gone.
     */
    fun onDrop(request: LaunchRequest, isBusy: Boolean) {
        val id = (request as? LaunchRequest.Send)?.handoffId ?: return
        handoffs.onDropped(id, isBusy)
    }
}
