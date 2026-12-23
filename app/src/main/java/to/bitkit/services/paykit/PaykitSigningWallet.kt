package to.bitkit.services.paykit

import com.synonym.paykit.WalletHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/**
 * One opening of the Paykit wallet, for the calls the key of its identity [publicKey] signs. From its close on none
 * starts, and the close waits for those that run, so nothing is signed after a sign-out or a wipe.
 */
class PaykitSigningWallet(private val host: WalletHost, val publicKey: String) {
    private data class Calls(val isOpen: Boolean = true, val running: Int = 0)

    private val calls = MutableStateFlow(Calls())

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

    /** Lets no call start any more. */
    fun close() = calls.update { it.copy(isOpen = false) }

    /** Returns once no call runs. */
    suspend fun awaitCalls() {
        calls.first { it.running == 0 }
    }
}
