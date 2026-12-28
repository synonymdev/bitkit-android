package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import com.synonym.paykit.SignedStatement
import com.synonym.paykit.WalletHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/**
 * One opening of the Paykit wallet, for the calls the key of its identity [publicKey] signs. How they end counts only
 * in the sign-in it was opened for, see [PaykitWalletService.signInId]. From its close on none starts. The close waits
 * a little for those that run and then takes the store from them through [revokeStore], so nothing new is signed after
 * a sign-out or a wipe.
 */
class PaykitSigningWallet(
    private val host: WalletHost,
    val publicKey: String,
    val signInId: Long,
    private val revokeStore: () -> Unit,
) {
    companion object {
        private const val TAG = "PaykitSigningWallet"

        /** How long a close waits for the calls that run. Without a connection one can take minutes. */
        val CLOSE_LIMIT = 3.seconds
    }

    private data class Calls(val isOpen: Boolean = true, val running: Int = 0)

    private val calls = MutableStateFlow(Calls())

    /** This device's own app in the wallet; null until the wallet runs. */
    @Volatile
    internal var app: NativeWallet? = null

    /**
     * How many wipes began before this wallet opened. What its calls answer is saved only while no other one has, see
     * [PaykitEnrollmentStateStore.save].
     */
    @Volatile
    internal var wipesBefore = KeychainPaykitEnrollmentStateStore.wipesBegun
        private set

    /** What shops were answered while the wallet is open, so none of it outlasts a sign-out or a wipe. */
    internal val shopAnswers = ConcurrentHashMap<PaykitShopAnswer.Key, PaykitShopAnswer>()

    @Volatile
    private var hasWaited = false

    /** Runs [call] on the wallet's host. Fails with [PaykitWalletClosedError] once the wallet is closed. */
    suspend fun <T> run(call: suspend (WalletHost) -> T): T {
        val before = calls.getAndUpdate { if (it.isOpen) it.copy(running = it.running + 1) else it }
        if (!before.isOpen) throw PaykitWalletClosedError()
        return try {
            call(host)
        } finally {
            calls.update { it.copy(running = it.running - 1) }
        }
    }

    /**
     * Signs a statement of Bitkit's own protocol with this device's app key, whichever app holds the identity's. Fails
     * with [PaykitWalletClosedError] once this wallet is closed, even if another one is open.
     */
    suspend fun signStatement(label: String, fields: List<ByteArray>): SignedStatement =
        run { (app ?: throw PaykitWalletClosedError()).signStatement(label, fields) }

    /** The wallet goes on after a wipe that failed before it closed this one. */
    fun onWipeFailed() {
        wipesBefore = KeychainPaykitEnrollmentStateStore.wipesBegun
    }

    /** Lets no call start any more. */
    fun close() = calls.update { it.copy(isOpen = false) }

    /** After [close], returns once no call runs or [CLOSE_LIMIT] is over. The limit counts once for each close. */
    suspend fun awaitCalls() {
        if (hasWaited) return
        withTimeoutOrNull(CLOSE_LIMIT) { calls.first { it.running == 0 } }
            ?: Logger.warn("Closed the Paykit wallet before its signer calls ended", context = TAG)
        hasWaited = true
    }

    /**
     * Takes the store once [awaitCalls] returned and the wallet needs it no more. A call that runs on has lost it by
     * then, and Paykit signs and sends nothing new that it couldn't save.
     */
    suspend fun end() {
        awaitCalls()
        revokeStore()
    }
}
