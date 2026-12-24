package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One read of what the wallet lists for all who ask for it after the same news. The wallet takes one call at a time,
 * and each change makes several screens, the reminders and the automatic payments ask for the same.
 */
internal class PaykitSharedRead<T>(
    /** Counts the news: what was read before the last one may be out of date. */
    private val news: () -> Long,
    private val read: suspend (NativeWallet) -> T,
) {
    private class Result<T>(val wallet: NativeWallet, val news: Long, val value: T)

    private val mutex = Mutex()
    private var last: Result<T>? = null

    /** What [wallet] lists since the last news. Who asks during a read waits for it, and reads anew if it fails. */
    suspend fun of(wallet: NativeWallet): T = mutex.withLock {
        val current = news()
        last?.takeIf { it.wallet === wallet && it.news == current }?.let { return@withLock it.value }
        read(wallet).also { last = Result(wallet, current, it) }
    }
}
