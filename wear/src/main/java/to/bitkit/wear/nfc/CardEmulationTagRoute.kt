package to.bitkit.wear.nfc

import android.app.Activity
import android.content.ComponentName
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import to.bitkit.wear.utils.Logger

/**
 * Routes the NDEF tag application to [NdefTagService] while [activity] is resumed, as the phone's `NfcEmitterEffect`
 * does: the application id is registered for the service only meanwhile, and the service is made the preferred
 * one, so Bitkit answers no reader elsewhere and another app with the same application id does not answer instead.
 */
internal class CardEmulationTagRoute(private val activity: Activity) : TagRoute {
    companion object {
        private const val TAG = "CardEmulationTagRoute"
        private val NDEF_AIDS = listOf(Type4TagEmulator.NDEF_AID_HEX)
    }

    private val service = ComponentName(activity, NdefTagService::class.java)
    private val cardEmulation: CardEmulation? by lazy {
        runCatching { NfcAdapter.getDefaultAdapter(activity)?.let(CardEmulation::getInstance) }
            .onFailure { Logger.warn("Failed to reach card emulation", it, context = TAG) }
            .getOrNull()
    }

    /** Whether both the route and the preference were set: without the preference the route is taken back. */
    override fun open(): Boolean {
        val cardEmulation = cardEmulation ?: return false
        return runCatching {
            val isRegistered = cardEmulation.registerAidsForService(service, CardEmulation.CATEGORY_OTHER, NDEF_AIDS)
            if (!isRegistered) return@runCatching false
            if (cardEmulation.setPreferredService(activity, service)) return@runCatching true
            cardEmulation.removeAidsForService(service, CardEmulation.CATEGORY_OTHER)
            false
        }.onFailure { Logger.warn("Failed to register NFC tag service", it, context = TAG) }
            .onSuccess { if (!it) Logger.warn("NFC tag service registration was refused", context = TAG) }
            .getOrDefault(false)
    }

    /** Each step by itself: the preference can only be unset while resumed, and the id must go either way. */
    override fun close() {
        val cardEmulation = cardEmulation ?: return
        runCatching { cardEmulation.unsetPreferredService(activity) }
            .onFailure { Logger.warn("Failed to unset the preferred NFC tag service", it, context = TAG) }
        runCatching { cardEmulation.removeAidsForService(service, CardEmulation.CATEGORY_OTHER) }
            .onFailure { Logger.warn("Failed to remove the NFC tag application id", it, context = TAG) }
    }
}
