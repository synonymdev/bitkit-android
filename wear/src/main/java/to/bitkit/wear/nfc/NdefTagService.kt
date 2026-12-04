package to.bitkit.wear.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

/**
 * Presents the receive QR's invoice as an NFC Forum Type 4 tag, so a phone or a point of sale reads it like any NDEF
 * tag. It answers only while [NfcTagEmitter] holds a request, which the receive QR screen publishes while it shows
 * the invoice (see [NfcTagOffer]). The watch's counterpart of the phone's `to.bitkit.androidServices.NdefTagService`,
 * with the same tag application and record; keep the two in sync.
 */
class NdefTagService : HostApduService() {
    private val emulator = Type4TagEmulator(NfcTagEmitter::currentMessage)

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val apdu = commandApdu ?: return Type4TagEmulator.SW_WRONG_LENGTH
        return emulator.process(apdu)
    }

    override fun onDeactivated(reason: Int) {
        emulator.reset()
    }
}
