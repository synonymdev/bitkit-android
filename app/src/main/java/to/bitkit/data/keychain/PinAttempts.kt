package to.bitkit.data.keychain

import to.bitkit.env.Env

/** Only a missing counter means a fresh PIN. Corruption must neither grant guesses nor trigger a wipe. */
internal fun decodePinAttemptsRemaining(value: String?): Int? {
    if (value == null) return null
    return value.toIntOrNull()?.takeIf { it in 0..Env.PIN_ATTEMPTS && it.toString() == value }
        ?: throw KeychainError.FailedToLoad(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)
}
