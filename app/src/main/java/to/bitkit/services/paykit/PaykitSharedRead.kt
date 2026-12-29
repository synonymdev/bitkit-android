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
    private val nowMs: () -> Long,
    /** What a read for a list or the reminders waits for, see [readingForList] and [readingForReminders]. */
    private val awaited: PaykitAwaitedPayments,
    private val read: suspend (NativeWallet) -> T,
) {
    /** What the wallet gave to a read that began at [atMs]: it says nothing of what came since. */
    class Timed<T>(val value: T, val atMs: Long)

    private class Result<T>(val wallet: NativeWallet, val news: Long, val read: Timed<T>)

    private val mutex = Mutex()

    @Volatile
    private var last: Result<T>? = null

    /** Whether it was read since the app started, or since [forget]. */
    val wasRead: Boolean get() = last != null

    /** What was read is another store's. */
    fun forget() {
        last = null
    }

    /**
     * What [wallet] lists since the last news. Who asks during a read waits for it, and reads anew if it fails. It goes
     * on when who began it stops waiting, or the others would lose its turn in the wallet.
     */
    suspend fun of(wallet: NativeWallet): T = timed(wallet).value

    /** What [of] gives, with when it was read, which isn't before [sinceMs]. */
    suspend fun timed(wallet: NativeWallet, sinceMs: Long = 0): Timed<T> {
        val isForList = isReadingForList()
        val isForReminders = isReadingForReminders()
        fun mayAsk() = when {
            isForList -> awaited.mayReadLists(isFirst = !wasRead)
            isForReminders -> awaited.mayReadReminders
            else -> true
        }
        while (true) {
            readInTurn(wallet, sinceMs, ::mayAsk)?.let { return it }
            // Without a turn of its own, so whoever decides something by the same list gets it meanwhile.
            if (isForReminders) awaited.awaitMayReadReminders() else awaited.awaitMayReadLists(isFirst = !wasRead)
        }
    }

    /**
     * Has what [of] gives ready for the lists, unless they wait for a payment as its turn comes, see [readingForList].
     */
    suspend fun prepare(wallet: NativeWallet) {
        readInTurn(wallet, sinceMs = 0, mayAsk = { awaited.mayReadLists(isFirst = !wasRead) })
    }

    // Null when it would have to ask the wallet as its turn comes, and [mayAsk] says no.
    private suspend fun readInTurn(wallet: NativeWallet, sinceMs: Long, mayAsk: () -> Boolean): Timed<T>? {
        val caller = currentCoroutineContext()
        return scope.async {
            mutex.withLock {
                val current = news()
                // One dated later than now is from before the clock was set back.
                last?.takeIf { it.wallet === wallet && it.news == current && it.read.atMs in sinceMs..nowMs() }
                    ?.let { return@withLock it.read }
                // Given up while it waited for its turn: nobody would get what it reads.
                caller.ensureActive()
                if (!mayAsk()) return@withLock null
                val startedMs = nowMs()
                val value = read(wallet)
                Timed(value, readTimeMs(startedMs, nowMs())).also { last = Result(wallet, current, it) }
            }
        }.await()
    }
}

/**
 * The time to go by for a read that began at [startedMs] and ended at [endedMs]. When the clock was set back meanwhile,
 * nothing tells how long ago the read began, so it is 0 and says nothing of what passed since.
 */
internal fun readTimeMs(startedMs: Long, endedMs: Long): Long = if (startedMs > endedMs) 0L else startedMs
