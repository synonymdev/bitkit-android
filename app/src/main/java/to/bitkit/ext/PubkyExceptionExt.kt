package to.bitkit.ext

import com.synonym.bitkitcore.PubkyException
import to.bitkit.services.PubkySessionIdentityError

/** bitkit-core's error for a social v1 profile link that is not an http(s) URL (`pubky/profile_json.rs`). */
private const val NON_WEB_PROFILE_LINK_REASON = "Pubky profile link URL must be a canonical http or https URL"

private inline fun Throwable.anyCause(predicate: (Throwable) -> Boolean): Boolean =
    generateSequence(this) { it.cause }.any(predicate)

/** The session or key can't do this: a missing, expired or foreign grant, or a key that does not match it. */
fun Throwable.isPubkyIdentityError(): Boolean = anyCause { it is PubkyException.Identity }

/** The homeserver answered that the session is none, or can't do what was asked, unlike when it gave no answer. */
fun Throwable.isPubkySessionRefused(): Boolean = anyCause {
    it is PubkyException.Identity || it is PubkyException.AuthFailed || it is PubkyException.Refused ||
        it is PubkyException.InvalidCapabilities || it is PubkySessionIdentityError
}

/** The homeserver or the relays that name it could not be reached, or their answer was lost. */
fun Throwable.isPubkyConnectionFailure(): Boolean = anyCause { it is PubkyException.Transport }

fun Throwable.isPubkyTemporarilyUnavailable(): Boolean =
    anyCause { it is PubkyException.Transport || it is PubkyException.ConcurrentUpdate }

fun Throwable.isPubkyConcurrentUpdate(): Boolean = anyCause { it is PubkyException.ConcurrentUpdate }

fun Throwable.isPubkySignupCodeRejected(): Boolean = anyCause { it is PubkyException.SignupCodeRejected }

fun Throwable.isPubkyNonWebProfileLinkRejected(): Boolean =
    anyCause { it is PubkyException.InvalidInput && it.reason == NON_WEB_PROFILE_LINK_REASON }
