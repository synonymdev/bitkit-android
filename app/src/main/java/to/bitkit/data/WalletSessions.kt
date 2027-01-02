package to.bitkit.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * One wallet's stay on this device, from its creation or restore until its wipe. Work bound to it carries it in its
 * coroutine context and on the thread it runs on, so whatever it calls can tell which wallet it belongs to.
 */
class WalletSession internal constructor(val id: Long) :
    AbstractCoroutineContextElement(Key), ThreadContextElement<WalletSession?> {
    companion object Key : CoroutineContext.Key<WalletSession> {
        private val onThread = ThreadLocal<WalletSession?>()

        /** The session the calling work is bound to; null for work bound to none, such as the wipe itself. */
        val ofCaller: WalletSession? get() = onThread.get()

        /** Fails when the calling work belongs to a wiped wallet, for a check right before a write or a payment. */
        fun requireCallerActive() {
            ofCaller?.requireActive()
        }
    }

    private val jobs = mutableSetOf<Job>()

    @Volatile
    var isEnded = false
        private set

    override fun updateThreadContext(context: CoroutineContext): WalletSession? =
        onThread.get().also { onThread.set(this) }

    override fun restoreThreadContext(context: CoroutineContext, oldState: WalletSession?) = onThread.set(oldState)

    fun requireActive() {
        if (isEnded) throw WalletSessionEnded()
    }

    /** Tracks [job] until it completes; false when the session ended, so the job must not run. */
    internal fun track(job: Job): Boolean {
        val isTracked = synchronized(jobs) { !isEnded && jobs.add(job) }
        if (isTracked) job.invokeOnCompletion { synchronized(jobs) { jobs.remove(job) } }
        return isTracked
    }

    internal fun end() {
        val running = synchronized(jobs) {
            isEnded = true
            jobs.toList()
        }
        running.forEach { it.cancel(CancellationException("Wallet session '$id' ended")) }
    }

    internal suspend fun awaitOver() = synchronized(jobs) { jobs.toList() }.joinAll()
}

/** Fails work of a wallet that was wiped, before it reaches the wallet opened after it. */
class WalletSessionEnded : AppError("The wallet this belongs to was wiped")

/**
 * Binds work to the wallet it was started for. A wipe ends the session at once, which cancels its work, and the next
 * wallet is created or restored only once that work is over, so neither can meet the other.
 *
 * Unlike [WalletConnectionRecovery], which drains its operations inside the wipe, nothing here lengthens the wipe: work
 * that is slow to stop, such as a payment the Spark SDK is sending, ends in the background.
 */
@Singleton
class WalletSessions @Inject constructor() {
    companion object {
        private const val TAG = "WalletSessions"
    }

    private val lock = Any()
    private val ended = mutableListOf<WalletSession>()

    @Volatile
    var current = WalletSession(1)
        private set

    /**
     * Runs [block] bound to the wallet its caller belongs to, else to the current one. Fails with [WalletSessionEnded]
     * once that wallet is wiped, also when [block] was already running, and leaves its caller uncancelled.
     */
    suspend fun <T> bound(block: suspend CoroutineScope.() -> T): T =
        within(WalletSession.ofCaller ?: current, block)

    /** Like [bound], with the failure as its result. */
    suspend fun <T> boundResult(block: suspend CoroutineScope.() -> Result<T>): Result<T> = try {
        bound(block)
    } catch (e: WalletSessionEnded) {
        // A caller of the same wallet is cancelled too, so it stops here instead of handling a failure.
        currentCoroutineContext().ensureActive()
        WalletSession.requireCallerActive()
        Result.failure(e)
    }

    /** Like [bound], for work without a result, which ends quietly once its wallet is wiped. */
    suspend fun runBound(block: suspend CoroutineScope.() -> Unit) =
        runWithin(WalletSession.ofCaller ?: current, block)

    /** Like [bound], for work that belongs to [session]. */
    suspend fun <T> within(session: WalletSession, block: suspend CoroutineScope.() -> T): T = try {
        withContext(session) {
            if (!session.track(coroutineContext.job)) throw WalletSessionEnded()
            block()
        }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (session.isEnded) throw WalletSessionEnded()
        throw e
    }

    /** Like [runBound], for work that belongs to [session], such as handling an event of its wallet. */
    suspend fun runWithin(session: WalletSession, block: suspend CoroutineScope.() -> Unit) = try {
        within(session, block)
    } catch (_: WalletSessionEnded) {
        Logger.debug("Ended work of wiped wallet session '${session.id}'", context = TAG)
    }

    /**
     * Launches [block] in [scope], which can outlive its caller, bound to [session]: the wallet its caller belongs to,
     * else the current one.
     */
    fun launchIn(
        scope: CoroutineScope,
        session: WalletSession = WalletSession.ofCaller ?: current,
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        val job = scope.launch(session, CoroutineStart.LAZY) {
            try {
                block()
            } catch (e: WalletSessionEnded) {
                Logger.debug("Ended work of wiped wallet session '${session.id}'", context = TAG)
                // Ends as cancelled, so whoever watches the job never takes it for finished work.
                throw CancellationException("Wallet session '${session.id}' ended", e)
            }
        }
        if (session.track(job)) job.start() else job.cancel()
        return job
    }

    /** Like [launchIn], for work whose result its caller awaits; [context] can add a parent job. */
    fun <T> asyncIn(
        scope: CoroutineScope,
        context: CoroutineContext = EmptyCoroutineContext,
        start: CoroutineStart = CoroutineStart.LAZY,
        block: suspend CoroutineScope.() -> T,
    ): Deferred<T> {
        val session = WalletSession.ofCaller ?: current
        val deferred = scope.async(context + session, start) {
            // Tracked before it does anything, whichever way it starts, so it never runs unseen past a wipe.
            if (!session.track(coroutineContext.job)) {
                throw CancellationException("Wallet session '${session.id}' ended")
            }
            block()
        }
        deferred.start()
        return deferred
    }

    /** Ends the current session and signals its work to stop, without waiting for it. */
    fun end() {
        val session = synchronized(lock) {
            current.also { if (it !in ended) ended.add(it) }
        }
        session.end()
        Logger.info("Ended wallet session '${session.id}'", context = TAG)
    }

    /** Waits up to [timeout] until no work of an ended session runs; false when some still does. */
    suspend fun awaitOver(timeout: Duration): Boolean {
        val sessions = synchronized(lock) { ended.toList() }
        if (sessions.isEmpty()) return true
        withTimeoutOrNull(timeout) { sessions.forEach { it.awaitOver() } } ?: return false
        synchronized(lock) { ended.removeAll { it in sessions && it !== current } }
        return true
    }

    /** Opens a session for the wallet that exists from now on; keeps the current one when it was never ended. */
    fun open() = synchronized(lock) {
        if (!current.isEnded) return@synchronized
        current = WalletSession(current.id + 1)
        Logger.info("Opened wallet session '${current.id}'", context = TAG)
    }
}
