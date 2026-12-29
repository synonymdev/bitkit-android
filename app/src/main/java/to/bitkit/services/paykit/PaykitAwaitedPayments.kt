package to.bitkit.services.paykit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * The payments by hand that a screen waits for, and the requests open to pay. The wallet takes one call at a time, so
 * what can as well come after them waits until there is none, see [readingForList].
 */
internal class PaykitAwaitedPayments(private val scope: CoroutineScope) {
    private val count = MutableStateFlow(0)
    private val openCount = MutableStateFlow(0)

    val isEmpty: Boolean get() = count.value == 0

    /** Whether a list may be read: nobody waits for a payment, and no request is open to pay. */
    val mayReadLists: Boolean get() = isEmpty && openCount.value == 0

    suspend fun awaitNone() {
        count.first { it == 0 }
    }

    suspend fun awaitMayReadLists() {
        combine(count, openCount) { paying, open -> paying == 0 && open == 0 }.first { it }
    }

    /**
     * Follows a request just opened to pay until [screen] no longer [isShown] it, and counts it while the app is
     * [onScreen]. Both are looked at as either changes, and each second for what changes without them.
     */
    suspend fun whileOpen(screen: StateFlow<*>, onScreen: Flow<Boolean>, isShown: () -> Boolean) {
        var isCounted = false
        fun count(isNow: Boolean) {
            if (isNow == isCounted) return
            isCounted = isNow
            openCount.update { if (isNow) it + 1 else it - 1 }
        }
        try {
            while (isShown()) {
                val isOnScreen = onScreen.first()
                count(isOnScreen)
                withTimeoutOrNull(1.seconds) {
                    combine(screen, onScreen) { _, now -> now != isOnScreen || !isShown() }.first { it }
                }
            }
        } finally {
            count(false)
        }
    }

    /**
     * Runs [pay] as one of them until it ends, or until its screen no longer [isShown], which is looked at each second:
     * a payment that goes on alone keeps nothing waiting.
     */
    suspend fun <T> during(isShown: () -> Boolean, pay: suspend () -> T): T {
        val isCounted = AtomicBoolean(true)
        fun end() {
            if (isCounted.getAndSet(false)) count.update { it - 1 }
        }
        count.update { it + 1 }
        val leaving = scope.launch {
            while (isShown()) delay(1.seconds)
            end()
        }
        return try {
            pay()
        } finally {
            leaving.cancel()
            end()
        }
    }
}

private object ReadingForList : CoroutineContext.Element, CoroutineContext.Key<ReadingForList> {
    override val key: CoroutineContext.Key<*> get() = this
}

private object ReadingForReminders : CoroutineContext.Element, CoroutineContext.Key<ReadingForReminders> {
    override val key: CoroutineContext.Key<*> get() = this
}

/**
 * Runs a [read] of the wallet that only shows a list. While a request is open to pay or a payment by hand has no answer
 * yet it waits, unless the list was read since the last news. Never for a read that decides something, nor around more
 * than the read, as all that it calls waits too.
 */
suspend fun <T> readingForList(read: suspend () -> T): T = withContext(ReadingForList) { read() }

internal suspend fun isReadingForList(): Boolean = currentCoroutineContext()[ReadingForList] != null

/**
 * Like [readingForList], for a [read] that moves the reminders. It waits only for a payment by hand: one of what ended
 * mustn't stay for as long as a request is open.
 */
suspend fun <T> readingForReminders(read: suspend () -> T): T = withContext(ReadingForReminders) { read() }

internal suspend fun isReadingForReminders(): Boolean = currentCoroutineContext()[ReadingForReminders] != null
