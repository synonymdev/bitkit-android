package to.bitkit.ext

import com.synonym.bitkitcore.PubkyException
import to.bitkit.data.keychain.KeychainError
import to.bitkit.services.PubkyProfileIdentityChangedError
import to.bitkit.services.PubkySessionIdentityError

/** bitkit-core's error for a social v1 profile link that is not an http(s) URL (`pubky/profile_json.rs`). */
private const val NON_WEB_PROFILE_LINK_REASON = "Pubky profile link URL must be a canonical http or https URL"

/** How bitkit-core ends the reason of a refusal that the homeserver answered with 401 (`pubky/errors.rs`). */
private const val UNAUTHORIZED_REASON_SUFFIX = "(HTTP 401)"

/** How bitkit-core words the homeserver's answer to a write or delete, right before its status. */
internal const val PUBKY_SERVER_ANSWER = "responded with an error: "

private const val HTTP_REQUEST_TIMEOUT = 408
private const val HTTP_INSUFFICIENT_STORAGE = 507

private inline fun Throwable.anyCause(predicate: (Throwable) -> Boolean): Boolean =
    generateSequence(this) { it.cause }.any(predicate)

/** The session or key can't do this: a missing, expired or foreign grant, or a key that does not match it. */
fun Throwable.isPubkyIdentityError(): Boolean = anyCause { it is PubkyException.Identity }

/**
 * The homeserver doesn't take the session any more. That alone doesn't say why: the session was ended, or this phone's
 * clock is off.
 */
fun Throwable.isPubkySessionUnauthorized(): Boolean =
    anyCause { it is PubkyException.Identity && it.reason.endsWith(UNAUTHORIZED_REASON_SUFFIX) }

/** There was no session of the identity that the profile was to be written for. */
fun Throwable.isPubkyProfileIdentityChanged(): Boolean = anyCause { it is PubkyProfileIdentityChangedError }

/** The homeserver answered that the session is none, or can't do what was asked, unlike when it gave no answer. */
fun Throwable.isPubkySessionRefused(): Boolean = anyCause {
    it is PubkyException.Identity || it is PubkyException.AuthFailed || it is PubkyException.Refused ||
        it is PubkyException.InvalidCapabilities || it is PubkySessionIdentityError
}

/** A write that bitkit-core never sent, or that was refused: only some [PubkyException.WriteFailed] are unclear. */
fun Throwable.isPubkyWriteNotSent(): Boolean =
    anyCause { it is PubkyException } && !anyCause { it is PubkyException.WriteFailed && !it.isRefusedWrite() }

// A timeout can be answered in front of the homeserver, after the write ran.
private fun PubkyException.WriteFailed.isRefusedWrite(): Boolean {
    val status = reason.substringAfter(PUBKY_SERVER_ANSWER, "").takeWhile { it.isDigit() }.toIntOrNull()
    return status == HTTP_INSUFFICIENT_STORAGE || status in 400..499 && status != HTTP_REQUEST_TIMEOUT
}

/** The homeserver or the relays that name it could not be reached, or their answer was lost. */
fun Throwable.isPubkyConnectionFailure(): Boolean = anyCause { it is PubkyException.Transport }

fun Throwable.isPubkyTemporarilyUnavailable(): Boolean =
    anyCause { it is PubkyException.Transport || it is PubkyException.ConcurrentUpdate }

/** As [isPubkyTemporarilyUnavailable], or the keychain gave out nothing, which can be there at the next read. */
fun Throwable.isTemporaryPubkyRestoreFailure(): Boolean =
    isPubkyTemporarilyUnavailable() || anyCause { it is KeychainError.FailedToLoad }

fun Throwable.isPubkyConcurrentUpdate(): Boolean = anyCause { it is PubkyException.ConcurrentUpdate }

fun Throwable.isPubkySignupCodeRejected(): Boolean = anyCause { it is PubkyException.SignupCodeRejected }

fun Throwable.isPubkyNonWebProfileLinkRejected(): Boolean =
    anyCause { it is PubkyException.InvalidInput && it.reason == NON_WEB_PROFILE_LINK_REASON }
