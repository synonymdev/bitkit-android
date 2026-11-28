package to.bitkit.wear.nfc

/** Routes the NDEF tag application to [NdefTagService] and takes the route away again. */
internal interface TagRoute {
    /** Whether readers now reach the service, and no other app's service under the same application id. */
    fun open(): Boolean

    fun close()
}

/**
 * Offers one payment request to NFC readers through [NdefTagService], from [start] until [stop]. The logic of the
 * phone's `NfcEmitterEffect` (`to.bitkit.ui.shared.effects.NfcEffects`), apart from the screen so it can be tested:
 * the request is published first, and taken back when the route to the service cannot be opened, so the screen
 * never says it can be tapped when no reader would reach it.
 */
internal class NfcTagOffer(
    private val route: TagRoute,
    private val emitter: NfcTagEmitter = NfcTagEmitter,
) {
    private var token: Long? = null

    val isOffered: Boolean get() = token != null

    /** Offers [uri], instead of what was offered before. Returns whether a reader can now read it. */
    fun start(uri: String): Boolean {
        stop()
        val published = emitter.publish(uri)
        if (route.open()) {
            token = published
            return true
        }
        emitter.clear(published)
        return false
    }

    /** Stops offering. The request is cleared before the route closes, so a reader mid-tap is served nothing more. */
    fun stop() {
        val published = token ?: return
        token = null
        // Another offer may have published since; it then owns the route too. A request that was revoked left
        // nothing published, and its route still closes here.
        if (!emitter.clear(published) && emitter.currentMessage() != null) return
        route.close()
    }
}
