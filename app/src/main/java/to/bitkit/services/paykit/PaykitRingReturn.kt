package to.bitkit.services.paykit

import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.encodeToUrl
import java.net.URI
import java.net.URLDecoder

private const val RETURN_SCHEME = "bitkit"
private const val RETURN_HOST = "paykit-ring"
private const val SUCCESS_PATH = "/success"
private const val CANCEL_PATH = "/cancel"
private const val ERROR_PATH = "/error"
private const val NONCE = "nonce"

/**
 * What a link Pubky Ring returns with means for the sign-in that waits. It only ends or shortens the wait: whether Ring
 * approved is read from the relay, never from here.
 */
enum class PaykitRingReturn {
    /** Ring sent its approval: it is on the relay within minutes. */
    SENT,

    /** Ring can't tell whether its approval was sent: it is on the relay within minutes, or never. */
    UNCONFIRMED,

    /** Ring may still send an approval: it keeps one it couldn't deliver, and its screen stays open to try again. */
    OPEN,

    /** The user closed Ring's request. */
    CANCELLED,

    /** Ring won't approve this request. */
    REFUSED;

    companion object {
        private const val ERROR_CODE = "errorCode"
        private const val REFUSED_PREFIX = "dispatch-refused/"

        /** Refused by the server, not by Ring, which asks it again when the user approves again. */
        private const val ENROLLMENT_HELD = "dispatch-refused/first-enrollment-held"

        /** Ring lost the answer to its one delivery and never repeats it. */
        private const val DELIVERY_UNCONFIRMED = "dispatch-pending/unconfirmed"

        /** Whether [link] is one of Ring's return links, of any sign-in. */
        fun isReturnLink(link: String): Boolean = link.startsWith("$RETURN_SCHEME://$RETURN_HOST/", ignoreCase = true)

        /** Reads [link], or null when it doesn't belong to the sign-in [nonce] names. */
        fun parse(link: String, nonce: String): PaykitRingReturn? {
            if (!isReturnLink(link)) return null
            val uri = runCatching { URI(link) }.getOrNull() ?: return null
            val query = uri.rawQuery.orEmpty().split('&').map { it.substringBefore('=') to it.substringAfter('=', "") }
            if (query.singleOrNull { it.first == NONCE }?.second != nonce) return null
            return when (uri.path) {
                SUCCESS_PATH -> SENT
                CANCEL_PATH -> CANCELLED
                ERROR_PATH -> fromErrorCode(
                    query.firstOrNull { it.first == ERROR_CODE }
                        ?.let { URLDecoder.decode(it.second, Charsets.UTF_8.name()) },
                )

                else -> null
            }
        }

        private fun fromErrorCode(code: String?): PaykitRingReturn = when {
            code == DELIVERY_UNCONFIRMED -> UNCONFIRMED
            code == ENROLLMENT_HELD -> OPEN
            code?.startsWith(REFUSED_PREFIX) == true -> REFUSED
            else -> OPEN
        }
    }
}

/**
 * The link that opens Ring for [approvalLink]: only [identity] may approve it, and Ring returns with [nonce]. All three
 * return links are always there: without the one for errors, Ring reports a refusal as a cancel. Ring refuses a link
 * that names its signer twice, so one that names [identity] already is left at that.
 */
fun paykitRingLink(approvalLink: String, identity: String, nonce: String): String {
    val signer = requireNotNull(PubkyPublicKeyFormat.canonicalized(identity)) { "Invalid Pubky public key" }
    val expectedSigner = PubkyAuthRequest.parseExpectedSigner(approvalLink).getOrThrow()
    require(PubkyAuthRequest.isExpectedSigner(expectedSigner, signer)) { "The link names another signer" }
    val returnLink = { path: String -> "$RETURN_SCHEME://$RETURN_HOST$path?$NONCE=$nonce".encodeToUrl() }
    return approvalLink +
        (if (expectedSigner == null) "&spk=${signer.removePrefix("pubky")}" else "") +
        "&x-source=Bitkit" +
        "&x-success=${returnLink(SUCCESS_PATH)}" +
        "&x-cancel=${returnLink(CANCEL_PATH)}" +
        "&x-error=${returnLink(ERROR_PATH)}"
}
