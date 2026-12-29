package to.bitkit.services.paykit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * The payments by hand that a screen waits for. The wallet takes one call at a time, so what can as well come after
 * them waits until there is none, see [readingForList].
 */
internal class PaykitAwaitedPayments(private val scope: CoroutineScope) {
    private val count = MutableStateFlow(0)

    val isEmpty: Boolean get() = count.value == 0

    suspend fun awaitNone() {
        count.first { it == 0 }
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

/**
 * Runs a [read] of the wallet that only shows a list, or reminds of what is in it. While a payment by hand has no
 * answer yet it waits, unless the list was read since the last news. Never for a read that decides something, nor
 * around more than the read, as all that it calls waits too.
 */
suspend fun <T> readingForList(read: suspend () -> T): T = withContext(ReadingForList) { read() }

internal suspend fun isReadingForList(): Boolean = currentCoroutineContext()[ReadingForList] != null
