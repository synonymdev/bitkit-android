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
    private val nowMs: () -> Long,
    /** What a read for a list or the reminders waits for, see [readingForList] and [readingForReminders]. */
    private val awaited: PaykitAwaitedPayments,
    private val source: Source<T>,
    private val expiriesMs: (T) -> List<Long>,
) {
    /**
     * The reads run in [scope], not in who asks. [news] counts the news: what was read before the last one may be out
     * of date.
     */
    constructor(
        scope: CoroutineScope,
        news: () -> Long,
        nowMs: () -> Long,
        awaited: PaykitAwaitedPayments,
        read: suspend (NativeWallet) -> T,
    ) : this(nowMs, awaited, Wallet(scope, news, nowMs, read), expiriesMs = { emptyList() })

    /** What the wallet gave to a read that began at [atMs]: it says nothing of what came since. */
    class Timed<T>(val value: T, val atMs: Long)

    private interface Source<T> {
        val hasBegun: Boolean
        val sinceNews: Timed<T>?

        /**
         * What was read last if [takes] takes it and it isn't from before [sinceMs], or else a new read, which it is
         * told of too. Null when that would have to ask the wallet as its turn comes, and [mayAsk] says no.
         */
        suspend fun read(
            wallet: NativeWallet,
            sinceMs: Long,
            mayAsk: () -> Boolean,
            takes: (read: Timed<T>, isNew: Boolean) -> Boolean,
        ): Timed<T>?

        fun forget()
    }

    /** Asks the wallet, for one at a time. */
    private class Wallet<T>(
        private val scope: CoroutineScope,
        private val news: () -> Long,
        private val nowMs: () -> Long,
        private val ask: suspend (NativeWallet) -> T,
    ) : Source<T> {
        private class Result<T>(val wallet: NativeWallet, val news: Long, val read: Timed<T>)

        private val mutex = Mutex()

        @Volatile
        private var last: Result<T>? = null

        // The news that the last read began after.
        @Volatile
        private var begunAt: Long? = null

        override val hasBegun get() = begunAt == news()
        override val sinceNews get() = last?.takeIf { it.news == news() }?.read

        override fun forget() {
            last = null
            begunAt = null
        }

        override suspend fun read(
            wallet: NativeWallet,
            sinceMs: Long,
            mayAsk: () -> Boolean,
            takes: (Timed<T>, Boolean) -> Boolean,
        ): Timed<T>? {
            val caller = currentCoroutineContext()
            return scope.async {
                mutex.withLock {
                    // Given up while it waited for its turn: nobody would get what it reads.
                    caller.ensureActive()
                    val current = news()
                    // One dated later than now is from before the clock was set back.
                    last?.takeIf { it.wallet === wallet && it.news == current && it.read.atMs in sinceMs..nowMs() }
                        ?.read?.takeIf { takes(it, false) }?.let { return@withLock it }
                    if (!mayAsk()) return@withLock null
                    val startedMs = nowMs()
                    begunAt = current
                    val value = ask(wallet)
                    Timed(value, readTimeMs(startedMs, nowMs())).also {
                        last = Result(wallet, current, it)
                        takes(it, true)
                    }
                }
            }.await()
        }
    }

    @Volatile
    private var last: Timed<T>? = null

    /** Whether it was read since the app started, or since [forget]. */
    val wasRead: Boolean get() = last != null

    /** Whether a read of it began since the last news, also one that still goes on. */
    val hasBegun: Boolean get() = source.hasBegun

    /** What was read last, however old, null until [wasRead]. */
    val lastValue: T? get() = last?.value

    /** What was read since the last news, null until then. */
    val currentValue: T? get() = source.sinceNews?.value

    /** What was read is another store's. */
    fun forget() {
        source.forget()
        last = null
    }

    /**
     * The read of one of the lists that this one reads at once, so that what is read for one is there for the others.
     * Each counts as read, and waits, by itself. What was read for another one is read anew once one of its
     * [expiriesMs] passed since, as only a read of the list itself has that told.
     */
    fun <P> part(expiriesMs: (P) -> List<Long>, select: (T) -> P): PaykitSharedRead<P> {
        fun of(read: Timed<T>) = Timed(select(read.value), read.atMs)
        val part = object : Source<P> {
            override val hasBegun get() = source.hasBegun
            override val sinceNews get() = source.sinceNews?.let(::of)

            override suspend fun read(
                wallet: NativeWallet,
                sinceMs: Long,
                mayAsk: () -> Boolean,
                takes: (Timed<P>, Boolean) -> Boolean,
            ) = source.read(wallet, sinceMs, mayAsk) { read, isNew -> takes(of(read), isNew) }?.let(::of)

            override fun forget() = source.forget()
        }
        return PaykitSharedRead(nowMs, awaited, part, expiriesMs)
    }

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
            source.read(wallet, sinceMs, ::mayAsk, ::takes)?.let { return it }
            // Without a turn of its own, so whoever decides something by the same list gets it meanwhile.
            waiting?.let { awaited.awaitMayRead(it, isFirst = !wasRead) }
        }
    }

    /**
     * Has what [of] gives ready for the lists, unless they wait for a payment as its turn comes, see [readingForList].
     */
    suspend fun prepare(wallet: NativeWallet) {
        val list = PaykitWaitingRead(isForReminders = false)
        source.read(wallet, sinceMs = 0, mayAsk = { awaited.mayRead(list, isFirst = !wasRead) }, ::takes)
    }

    // It counts as read by that. One read for another list doesn't serve once something in it expired since.
    private fun takes(read: Timed<T>, isNew: Boolean): Boolean {
        val isOwn = isNew || last?.value === read.value
        val isTaken = isOwn || expiriesMs(read.value).none { it in read.atMs + 1..nowMs() }
        if (isTaken) last = read
        return isTaken
    }
}

/**
 * The time to go by for a read that began at [startedMs] and ended at [endedMs]. When the clock was set back meanwhile,
 * nothing tells how long ago the read began, so it is 0 and says nothing of what passed since.
 */
internal fun readTimeMs(startedMs: Long, endedMs: Long): Long = if (startedMs > endedMs) 0L else startedMs
