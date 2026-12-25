package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One read of what the wallet lists for all who ask for it after the same news. The wallet takes one call at a time,
 * and each change makes several screens, the reminders and the automatic payments ask for the same.
 */
internal class PaykitSharedRead<T>(
    /** The reads run in it, not in who asks. */
    private val scope: CoroutineScope,
    /** Counts the news: what was read before the last one may be out of date. */
    private val news: () -> Long,
    private val read: suspend (NativeWallet) -> T,
) {
    private class Result<T>(val wallet: NativeWallet, val news: Long, val value: T)

    private val mutex = Mutex()
    private var last: Result<T>? = null

    /**
     * What [wallet] lists since the last news. Who asks during a read waits for it, and reads anew if it fails. It goes
     * on when who began it stops waiting, or the others would lose its turn in the wallet.
     */
    suspend fun of(wallet: NativeWallet): T {
        val caller = currentCoroutineContext()
        return scope.async {
            mutex.withLock {
                val current = news()
                last?.takeIf { it.wallet === wallet && it.news == current }?.let { return@withLock it.value }
                // Given up while it waited for its turn: nobody would get what it reads.
                caller.ensureActive()
                read(wallet).also { last = Result(wallet, current, it) }
            }
        }.await()
    }
}
