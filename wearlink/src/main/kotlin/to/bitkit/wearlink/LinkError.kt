package to.bitkit.wearlink

/** Every failure of the link. A message never holds key material, a recovery phrase or a confirmation code. */
sealed class LinkError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** A message that is not what this version of the protocol writes. */
    class Malformed(cause: Throwable? = null) : LinkError("The message cannot be read", cause)

    /** The two apps share no protocol version. */
    class UpdateRequired : LinkError("The peer speaks another protocol version")

    class Timeout : LinkError("The pairing timed out")

    /** This device's user cancelled. */
    class Cancelled : LinkError("The pairing was cancelled")

    /** The other device ended the pairing; [reason] is what it said, which nothing authenticates. */
    class PeerAborted(val reason: AbortReason) : LinkError("The peer ended the pairing with '$reason'")

    /** The watch holds a wallet, and it is not this phone's. */
    class DifferentWallet : LinkError("The peer holds a different wallet")

    /** The two sides did not derive the same keys: the handshake was altered on the way. */
    class KeyMismatch : LinkError("The peer derived other keys")

    /** The watch's key could not be shown to live in its secure hardware, so no seed is sent to it. */
    class AttestationFailed(val failure: AttestationFailure) :
        LinkError("The watch's key attestation failed with '$failure'")

    /** Too many seed transfers were started and not finished; none starts before [untilMs]. */
    class Throttled(val untilMs: Long) : LinkError("Seed transfer is locked")

    /** The phone app has no PIN, so its user cannot be checked before a seed is sent; none is. */
    class PinRequired : LinkError("The phone has no PIN to authorize a seed transfer")

    /** The seed transfer was confirmed without this phone's own authentication. */
    class NotAuthorized : LinkError("The seed transfer was not authorized")

    /** The watch did not store the seed it was sent. */
    class TransferFailed(val reason: StoreFailure) : LinkError("The watch did not store the wallet: '$reason'")

    /** The peer cannot be reached now. */
    class Unreachable(cause: Throwable? = null) : LinkError("The peer is not reachable", cause)

    /** An envelope that is not for this pairing, was altered, or is not newer than the last one taken. */
    class Rejected(why: String) : LinkError("Rejected an envelope: $why")

    class NotPaired : LinkError("No peer is paired")

    /** A key operation failed in the platform's key store. */
    class KeyFailure(cause: Throwable? = null) : LinkError("The link key operation failed", cause)
}

/** Why a side ended a pairing, as told to the other in clear. It only picks the line the other shows. */
enum class AbortReason { Cancelled, DifferentWallet, UpdateRequired, Unverified, Failed }

/** Why the watch did not store a seed it received. */
enum class StoreFailure { InvalidPhrase, WrongNetwork, InsecureKey, HasWallet, Failed }
