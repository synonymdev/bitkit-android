package to.bitkit.services.paykit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * The payments by hand that a screen waits for, the requests open to pay, and the payment an Allowance is about to
 * make. The wallet takes one call at a time, so what can as well come after them waits until there is none, see
 * [readingForList].
 */
internal class PaykitAwaitedPayments(private val scope: CoroutineScope) {
    companion object {
        /** How long the rest waits for a payment under an Allowance at most. */
        private val AUTOMATIC_FIRST = 10.seconds
    }

    private val count = MutableStateFlow(0)
    private val openCount = MutableStateFlow(0)

    // How long the rest still waits for a payment under an Allowance: one whose request may just have arrived, and that
    // of the pass that runs, which goes on with the time of the first. Each is over once it isn't active any more.
    private val expected = AtomicReference<Job?>()
    private val passing = AtomicReference<Job?>()

    private val automatic: Job?
        get() = listOf(passing, expected).firstNotNullOfOrNull { it.get()?.takeIf(Job::isActive) }

    val isAutomaticFirst: Boolean get() = automatic != null

    /** Whether the reminders may be read: no payment is awaited, by hand or under an Allowance. */
    val mayReadReminders: Boolean get() = count.value == 0 && !isAutomaticFirst

    /**
     * Whether a list may be read: as for the reminders, and no request is open to pay. One read for the [isFirst] time
     * waits for no Allowance, as a screen has nothing to show until then.
     */
    fun mayReadLists(isFirst: Boolean): Boolean =
        count.value == 0 && openCount.value == 0 && (isFirst || !isAutomaticFirst)

    suspend fun awaitNoneByHand() {
        count.first { it == 0 }
    }

    suspend fun awaitNoneByHandOrOpen() {
        combine(count, openCount) { paying, open -> paying == 0 && open == 0 }.first { it }
    }

    suspend fun awaitNoAutomatic() {
        while (true) (automatic ?: return).join()
    }

    suspend fun awaitMayReadReminders() {
        while (!mayReadReminders) {
            awaitNoneByHand()
            awaitNoAutomatic()
        }
    }

    suspend fun awaitMayReadLists(isFirst: Boolean) {
        while (!mayReadLists(isFirst)) {
            awaitNoneByHandOrOpen()
            if (!isFirst) awaitNoAutomatic()
        }
    }

    /**
     * An Allowance may be about to pay what just arrived. The rest waits until the next pass, or until [checkExpected]
     * finds nothing to pay. This does nothing again before one of them, so that a long feed doesn't keep the rest
     * waiting.
     */
    fun expectAutomatic() {
        val time = automaticFirst()
        if (expected.compareAndSet(null, time)) time.start() else time.cancel()
    }

    private fun automaticFirst(): Job = scope.launch(start = CoroutineStart.LAZY) { delay(AUTOMATIC_FIRST) }

    /** Ends what [expectAutomatic] began, if it did, unless something [canPay] now. */
    suspend fun checkExpected(canPay: suspend () -> Boolean) {
        if (expected.get() != null && !canPay()) endExpected()
    }

    private fun endExpected() {
        expected.getAndSet(null)?.cancel()
    }

    /** Runs a [pass] of the automatic payments. The rest waits for it until it ended, or [endAutomatic]. */
    suspend fun duringPass(pass: suspend () -> Unit) {
        val time = expected.get() ?: automaticFirst().apply { start() }
        // In this order, so that nothing comes between. What arrives from now on is the next pass's.
        passing.set(time)
        expected.compareAndSet(time, null)
        try {
            pass()
        } finally {
            time.cancel()
        }
    }

    /** The rest waits for no payment under an Allowance any more. */
    fun endAutomatic() {
        passing.get()?.cancel()
        endExpected()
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
 * Runs a [read] of the wallet that only shows a list. While a request is open to pay, a payment by hand has no answer
 * yet or an Allowance is about to pay it waits, unless the list was read since the last news. Never for a read that
 * decides something, nor around more than the read, as all that it calls waits too.
 */
suspend fun <T> readingForList(read: suspend () -> T): T = withContext(ReadingForList) { read() }

internal suspend fun isReadingForList(): Boolean = currentCoroutineContext()[ReadingForList] != null

/**
 * Like [readingForList], for a [read] that moves the reminders. It waits only for a payment: one of what ended mustn't
 * stay for as long as a request is open.
 */
suspend fun <T> readingForReminders(read: suspend () -> T): T = withContext(ReadingForReminders) { read() }

internal suspend fun isReadingForReminders(): Boolean = currentCoroutineContext()[ReadingForReminders] != null
