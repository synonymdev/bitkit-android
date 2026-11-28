// Copied from app/src/main/java/to/bitkit/nfc/NfcTagEmitter.kt, with [NfcTagEmitter.revoke] added; keep both in sync.
package to.bitkit.wear.nfc

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The payment request this device currently offers over NFC.
 *
 * The Receive screen publishes its request while it is in the foreground and clears it when it
 * leaves, so [NdefTagService] answers a reader only while that request is on screen.
 * The service and the UI run in the same process, so a process-wide holder is enough.
 */
object NfcTagEmitter {
    private class Published(val token: Long, val uri: String, val message: ByteArray)

    private val tokens = AtomicLong(0)
    private val published = AtomicReference<Published?>(null)

    /** Publishes [uri] and returns the token that [clear] needs, so a later publisher is not cleared. */
    fun publish(uri: String): Long {
        val token = tokens.incrementAndGet()
        published.set(Published(token, uri, NdefCodec.encodeUriMessage(uri)))
        return token
    }

    /** Clears the request published with [token]; returns false when another one replaced it. */
    fun clear(token: Long): Boolean {
        val current = published.get() ?: return false
        return current.token == token && published.compareAndSet(current, null)
    }

    /**
     * Takes [uri] back at once, whoever published it: the moment its invoice is paid, without waiting for the screen
     * to stop the offer. A reader is served nothing more of it.
     */
    fun revoke(uri: String) {
        val current = published.get() ?: return
        if (current.uri == uri) published.compareAndSet(current, null)
    }

    fun currentMessage(): ByteArray? = published.get()?.message
}
