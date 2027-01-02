package to.bitkit.services

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Allows one signing and payment at a time per hardware wallet, across recreated send sheets and transfers. */
@Singleton
class HardwarePaymentOwnership @Inject constructor() {
    /** How many payments and cleanups each wallet still waits for. */
    private val walletsInProgress = ConcurrentHashMap<String, Int>()

    /**
     * Runs [pay] unless another payment from [walletId] still runs, and returns whether it did. A cancelled payment
     * counts until [pay] returned. What its caller cleans up after that, as the device's session, isn't covered.
     */
    suspend fun runExclusively(walletId: String, pay: suspend () -> Unit): Boolean {
        if (walletsInProgress.putIfAbsent(walletId, 1) != null) return false
        try {
            pay()
        } finally {
            release(walletId)
        }
        return true
    }

    /** Runs [cleanup], also beside a payment from [walletId], and starts no other payment from it until that ended. */
    suspend fun holdWhile(walletId: String, cleanup: suspend () -> Unit) {
        walletsInProgress.merge(walletId, 1) { held, added -> held + added }
        try {
            cleanup()
        } finally {
            release(walletId)
        }
    }

    private fun release(walletId: String) {
        walletsInProgress.computeIfPresent(walletId) { _, held -> if (held > 1) held - 1 else null }
    }
}
