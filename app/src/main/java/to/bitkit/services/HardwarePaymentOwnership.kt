package to.bitkit.services

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Allows one signing and payment at a time per hardware wallet, across recreated send sheets and transfers. */
@Singleton
class HardwarePaymentOwnership @Inject constructor() {
    private val walletsInProgress = ConcurrentHashMap.newKeySet<String>()

    /**
     * Runs [pay] unless another payment from [walletId] still runs, and returns whether it did. A cancelled payment
     * counts until [pay] returned. What its caller cleans up after that, as the device's session, isn't covered.
     */
    suspend fun runExclusively(walletId: String, pay: suspend () -> Unit): Boolean {
        if (!walletsInProgress.add(walletId)) return false
        try {
            pay()
        } finally {
            walletsInProgress.remove(walletId)
        }
        return true
    }
}
