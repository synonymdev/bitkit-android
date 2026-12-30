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
internal class PaykitSharedRead<T> private constructor(
    /** The reads run in it, not in who asks. */
    private val scope: CoroutineScope,
    /** Counts the news: what was read before the last one may be out of date. */
    private val news: () -> Long,
    private val nowMs: () -> Long,
    /** What a read for a list or the reminders waits for, see [readingForList] and [readingForReminders]. */
    private val awaited: PaykitAwaitedPayments,
    private val reader: Reader<T>,
) {
    constructor(
        scope: CoroutineScope,
        news: () -> Long,
        nowMs: () -> Long,
        awaited: PaykitAwaitedPayments,
        read: suspend (NativeWallet) -> T,
    ) : this(
        scope,
        news,
        nowMs,
        awaited,
        Reader { wallet, _ ->
            val startedMs = nowMs()
            val value = read(wallet)
            Timed(value, readTimeMs(startedMs, nowMs()))
        },
    )

    /** Gives what is as of `sinceMs` at least. */
    private fun interface Reader<T> {
        suspend fun read(wallet: NativeWallet, sinceMs: Long): Timed<T>
    }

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
     * The read of one of the lists that this one reads at once, so that what is read for one is there for the others.
     * Each counts as read, and waits, by itself. What was read for another one is read anew once one of its
     * [expiriesMs] passed since, as only a read of the list itself has that told.
     */
    fun <P> part(expiriesMs: (P) -> List<Long>, select: (T) -> P): PaykitSharedRead<P> = PaykitSharedRead(
        scope,
        news,
        nowMs,
        awaited,
        Reader { wallet, sinceMs ->
            val read = readInTurn(wallet, sinceMs, mayAsk = { true }) { last ->
                expiriesMs(select(last.value)).none { it in last.atMs + 1..nowMs() }
            }
            requireNotNull(read) { "The wallet may always be asked here" }.let { Timed(select(it.value), it.atMs) }
        },
    )

    /**
     * What [wallet] lists since the last news. Who asks during a read waits for it, and reads anew if it fails. It goes
     * on when who began it stops waiting, or the others would lose its turn in the wallet.
     */
    suspend fun of(wallet: NativeWallet): T = timed(wallet).value

    /** What [of] gives, with when it was read, which isn't before [sinceMs]. */
    suspend fun timed(wallet: NativeWallet, sinceMs: Long = 0): Timed<T> {
        val waiting = waitingRead()
        fun mayAsk() = waiting == null || awaited.mayRead(waiting, isFirst = !wasRead)
        while (true) {
            readInTurn(wallet, sinceMs, ::mayAsk)?.let { return it }
            // Without a turn of its own, so whoever decides something by the same list gets it meanwhile.
            waiting?.let { awaited.awaitMayRead(it, isFirst = !wasRead) }
        }
    }

    /**
     * Has what [of] gives ready for the lists, unless they wait for a payment as its turn comes, see [readingForList].
     */
    suspend fun prepare(wallet: NativeWallet) {
        val list = PaykitWaitingRead(isForReminders = false)
        readInTurn(wallet, sinceMs = 0, mayAsk = { awaited.mayRead(list, isFirst = !wasRead) })
    }

    // Null when it would have to ask the wallet as its turn comes, and [mayAsk] says no.
    // What was read before serves only while it [isCurrent].
    private suspend fun readInTurn(
        wallet: NativeWallet,
        sinceMs: Long,
        mayAsk: () -> Boolean,
        isCurrent: (Timed<T>) -> Boolean = { true },
    ): Timed<T>? {
        val caller = currentCoroutineContext()
        return scope.async {
            mutex.withLock {
                val current = news()
                // One dated later than now is from before the clock was set back.
                last?.takeIf { it.wallet === wallet && it.news == current && it.read.atMs in sinceMs..nowMs() }
                    ?.takeIf { isCurrent(it.read) }?.let { return@withLock it.read }
                // Given up while it waited for its turn: nobody would get what it reads.
                caller.ensureActive()
                if (!mayAsk()) return@withLock null
                reader.read(wallet, sinceMs).also { last = Result(wallet, current, it) }
            }
        }.await()
    }
}

/**
 * The time to go by for a read that began at [startedMs] and ended at [endedMs]. When the clock was set back meanwhile,
 * nothing tells how long ago the read began, so it is 0 and says nothing of what passed since.
 */
internal fun readTimeMs(startedMs: Long, endedMs: Long): Long = if (startedMs > endedMs) 0L else startedMs
