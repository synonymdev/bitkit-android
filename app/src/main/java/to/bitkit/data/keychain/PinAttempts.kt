package to.bitkit.data.keychain

import to.bitkit.env.Env

/** A restricted recovery check cannot authorize erasure. A nonnumeric value blocks normal PIN access on restart. */
internal const val RECOVERY_PIN_EXHAUSTED = "recovery-exhausted"

/** Only a missing counter means a fresh PIN. Corruption must neither grant guesses nor trigger a wipe. */
internal fun decodePinAttemptsRemaining(value: String?): Int? {
    if (value == null) return null
    return value.toIntOrNull()?.takeIf { it in 0..Env.PIN_ATTEMPTS && it.toString() == value }
        ?: throw KeychainError.FailedToLoad(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)
}
