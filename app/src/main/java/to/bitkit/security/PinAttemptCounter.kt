package to.bitkit.security

import kotlinx.coroutines.sync.Mutex
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.Logger

/** Verification and gate recovery share this lock so neither sees a decrement before its PIN check finishes. */
internal class PinAttemptCounter(private val keychain: Keychain) {
    val mutex = Mutex()

    // Only this process knows that a stored zero came from a match. Never persist an exemption from lockout.
    private var pendingResetWallet: Int? = null

    suspend fun remaining(): Int {
        val attempts = keychain.loadPinAttemptsRemaining()
        if (attempts == 0 && pendingResetWallet != null && pendingResetWallet == keychain.currentWalletIndex()) {
            // Repair only the previous match. The new entry still has to be counted and checked.
            reset()
            return Env.PIN_ATTEMPTS
        }
        forgetMatch()
        return attempts
    }

    /** Returns the wallet to which a final attempt belongs, before comparing the PIN. */
    suspend fun record(remaining: Int): Int? {
        val wallet = if (remaining == 0) keychain.currentWalletIndex() else null
        save(remaining)
        return wallet
    }

    suspend fun resetAfterMatch(lastAttemptWallet: Int?) {
        pendingResetWallet = lastAttemptWallet
        reset()
    }

    fun forgetMatch() {
        pendingResetWallet = null
    }

    private suspend fun reset() {
        runSuspendCatching { save(Env.PIN_ATTEMPTS) }.onFailure { error ->
            Logger.warn("Failed to reset PIN attempts", error, context = "PinAttemptCounter")
            // Deleting the counter restores the full allowance without needing encryption.
            keychain.delete(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)
            check(keychain.loadPinAttemptsRemaining() == Env.PIN_ATTEMPTS)
        }
        forgetMatch()
    }

    private suspend fun save(remaining: Int) =
        keychain.upsertString(Keychain.Key.PIN_ATTEMPTS_REMAINING.name, remaining.toString())
}
