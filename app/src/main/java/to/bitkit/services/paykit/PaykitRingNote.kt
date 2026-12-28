package to.bitkit.services.paykit

import kotlinx.serialization.Serializable
import to.bitkit.models.PubkyPublicKeyFormat

/**
 * What Bitkit knows of who manages an identity, beside its enrollment, which is dropped when the first one is refused.
 * Only an answer of Paykit's or the homeserver's writes it. No backup has it, and it goes with the sign-in and with a
 * wipe.
 */
@Serializable
data class PaykitRingNote(
    val identity: String,
    /** As [PaykitEnrollmentState.isSignedElsewhere]. */
    val isSignedElsewhere: Boolean = false,
    /** As [PaykitEnrollmentState.isSessionRefused]. */
    val isSessionRefused: Boolean = false,
) {
    fun isFor(publicKey: String): Boolean = PubkyPublicKeyFormat.matches(identity, publicKey)
}

/** A pubky Pubky Ring manages, with whether the homeserver refused Bitkit's session of it. */
data class PaykitRingManaged(val pubky: String, val isSessionRefused: Boolean)

/** What the enrollment of an identity and its [PaykitRingNote] say together. */
data class PaykitRingKnowledge(
    /** Pubky Ring, or another installation, signs for the identity rather than this one. */
    val isSignedElsewhere: Boolean,
    /** The homeserver refused Bitkit's session of the identity, and there is no new one yet. */
    val isSessionRefused: Boolean,
    /** One of the two can't be read, so it may say either. */
    val isUnread: Boolean = false,
    /** As [isUnread], and a later read may tell. One that is damaged never does. */
    val mayBeReadLater: Boolean = false,
)
