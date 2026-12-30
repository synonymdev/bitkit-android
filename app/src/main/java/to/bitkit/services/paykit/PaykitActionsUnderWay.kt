package to.bitkit.services.paykit

import android.os.SystemClock
import dagger.Lazy
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.paykit.PaykitRequestSender.Companion.ANSWER_WAIT
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The answers and changes to subscriptions and Allowances that aren't over yet. They belong to the app and not to the
 * sheet each was made in, which can be closed and opened again meanwhile: Paykit's call takes 40 seconds and more while
 * its server doesn't answer.
 */
@Singleton
class PaykitActionsUnderWay(
    /** An action waits for the next read of the feed, see [run]. */
    private val onAwaitsRead: () -> Unit = {},
    /** Goes on while the phone sleeps. */
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    companion object {
        /** How many actions wait for a sheet that is busy to hear of them. */
        private const val MAX_UNHEARD = 16
    }

    @Inject
    constructor(walletService: Lazy<PaykitWalletService>) : this(
        onAwaitsRead = { walletService.get().onMessageLeft(readsNow = true) },
    )

    enum class Action { PROPOSE, ACCEPT, DECLINE, END, RESUME }

    /** What an action is about. There is one at a time for each, so accepting and declining exclude each other too. */
    sealed interface Subject {
        data class Subscription(val id: String) : Subject

        /** By its record, see [PaykitAllowance.id]. */
        data class Allowance(val id: String) : Subject

        /** The contact a new Allowance is for, which has no record yet. */
        data class Contact(val publicKey: String) : Subject

        /** All Allowances that wait for the user before they pay automatically again. */
        data object PausedAllowances : Subject
    }

    /** An [action] that went through, what it was about, and the ID of the Allowance it set, if any. */
    data class Done(val action: Action, val subject: Subject, val newId: String? = null)

    /** The Allowance with [id] that the [contact] had already when the user set a new one. */
    data class Earlier(val contact: Subject.Contact, val id: String)

    private class Entry(val action: Action) {
        /** See [Done.newId]. */
        var newId: String? = null

        /** Its place in [order] once its call went through. */
        var endedAt: Long? = null

        var isListed = false

        /** See [onAnswered]. */
        var isAnswered = false

        /** See [tellsUnconfirmed]. */
        var isTold = false

        /** Whether Paykit refused something since this began, see [onRefused]. */
        var mayBeRefused = false

        /**
         * Whether a sheet opened since its call went through closes as it is over. The one for a new Allowance always
         * does: left open, it could propose a second one beside the first that went out after all.
         */
        val closesSheet: Boolean
            get() = endedAt != null && (isListed || !mayBeRefused || action == Action.PROPOSE)
    }

    // Marks the call an entry is for, so that one from before a [reset] says nothing about a later one.
    private class Call(val entry: Entry) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Call>
    }

    private val lock = Any()
    private val entries = mutableMapOf<Subject, Entry>()

    // Those whose [run] isn't over, also when [feedWasRead] ended the action while [run] still reads the list.
    private val running = mutableMapOf<Subject, Entry>()

    // Kept once an acceptance is over, as the opening of its first payment goes by it too.
    private val steppedAtMs = mutableMapOf<Subject, Long>()

    /** Counts the sign-ins, so that what one began can tell that it is over, see [reset]. */
    @Volatile
    var signIn = 0
        private set

    // Numbers the reads of the feed and the calls that went through in the order they came.
    private var order = 0L

    private val _actions = MutableStateFlow<ImmutableMap<Subject, Action>>(persistentMapOf())

    /** What is under way now, by what it is about. */
    val actions: StateFlow<ImmutableMap<Subject, Action>> = _actions.asStateFlow()

    /**
     * When the last acceptance of [subject] began, or its last step was over, as [onStep] and [onAnswered] tell, by
     * [SystemClock.elapsedRealtime]. A step says that Paykit's server answers, however slowly, so whoever waits only
     * for [ANSWER_WAIT] waits anew, unless that was up before the step was over. Null for one that wasn't accepted
     * since the user signed in.
     */
    fun steppedAtMs(subject: Subject): Long? = synchronized(lock) { steppedAtMs[subject] }

    /** The subscriptions whose acceptance is under way. */
    fun accepting(): Set<String> = actions.value.filterValues { it == Action.ACCEPT }.keys
        .filterIsInstance<Subject.Subscription>().map { it.id }.toSet()

    private val _wentThrough = MutableSharedFlow<Done>(
        extraBufferCapacity = MAX_UNHEARD,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Tells of an action that went through, so that a sheet for the same closes: as its call did, and as it is over,
     * for a sheet opened in between.
     */
    val wentThrough: SharedFlow<Done> = _wentThrough.asSharedFlow()

    private val _foundEarlier = MutableSharedFlow<Earlier>(
        extraBufferCapacity = MAX_UNHEARD,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Tells of the Allowance a contact had already, so that the sheet for a new one shows it instead. */
    val foundEarlier: SharedFlow<Earlier> = _foundEarlier.asSharedFlow()

    fun onFoundEarlier(earlier: Earlier) {
        _foundEarlier.tryEmit(earlier)
    }

    /**
     * Makes the [call] of [action], to its end also when the caller is gone. While another action on the same is under
     * way it makes none and returns null. After a call that went through the action stays under way until the list
     * shows it, as [isListed] tells, or else until the feed was read to its end: Paykit can have kept the call to send
     * it later, and then lists nothing of it yet. A read that began before the call returned doesn't count, so another
     * one follows at once. [newId] is for [Done.newId]. [onFailed] tells why the call failed, unless the sign-in ended
     * meanwhile: the next identity has nothing to do with it.
     */
    suspend fun <T> run(
        action: Action,
        on: Subject,
        isListed: suspend (T) -> Boolean = { true },
        onFailed: suspend (Throwable) -> Unit = {},
        newId: (T) -> String? = { null },
        call: suspend () -> T,
    ): Result<T>? {
        val entry = Entry(action)
        if (!enter(on, entry)) return null
        return withContext(NonCancellable + Call(entry)) {
            try {
                runSuspendCatching { call() }.onSuccess {
                    onWentThrough(on, entry, newId(it))
                    val isShown = isListed(it)
                    synchronized(lock) { entry.isListed = isShown }
                }.onFailure {
                    if (isUnderWay(on, entry)) onFailed(it)
                }
            } finally {
                onRunOver(on, entry)
                if (entry.endedAt == null || entry.isListed) leave(on, entry)
                if (isUnderWay(on, entry)) onAwaitsRead()
            }
        }
    }

    /**
     * Paykit answered the call on [subject], and kept nothing of it to send it later. What is read after that can take
     * long, and the action stays under way until then. Only the call itself says so, from within [run].
     */
    suspend fun onAnswered(subject: Subject) = report(subject) { it.isAnswered = true }

    /** A step of the call on [subject] is over, see [steppedAtMs]. Only the call itself says so, from within [run]. */
    suspend fun onStep(subject: Subject) = report(subject) {}

    /** Whether Paykit accepted [subject], as [onAnswered] says, while that is under way or its lists are still read. */
    fun isAccepted(subject: Subject): Boolean = synchronized(lock) {
        val entry = running[subject] ?: entries[subject]
        entry?.action == Action.ACCEPT && entry.isAnswered
    }

    private suspend fun report(subject: Subject, change: (Entry) -> Unit) {
        val entry = currentCoroutineContext()[Call]?.entry ?: return
        synchronized(lock) {
            if (running[subject] !== entry) return
            change(entry)
            val last = steppedAtMs[subject]?.takeIf { entry.action == Action.ACCEPT } ?: return
            val now = nowMs()
            // Whoever waits gave up by then, or does so in a moment, as when the phone slept.
            if (now - last < ANSWER_WAIT.inWholeMilliseconds) steppedAtMs[subject] = now
        }
    }

    /**
     * Whether the user is to be told that what is under way on [subject] isn't confirmed yet: once for each action, and
     * not after Paykit answered or its call went through.
     */
    fun tellsUnconfirmed(subject: Subject): Boolean = synchronized(lock) {
        val entry = entries[subject]?.takeIf { it.endedAt == null && !it.isAnswered && !it.isTold }
            ?: return@synchronized false
        entry.isTold = true
        true
    }

    /** A read of the feed begins. Returns its place among the calls, for [feedWasRead]. */
    fun feedReadBegins(): Long = synchronized(lock) { ++order }

    /**
     * A read of the feed that began at [start] got to its end. What Paykit kept of the calls that went through before
     * it was sent by then or refused for good, so the lists say how each ended.
     */
    fun feedWasRead(start: Long) {
        val over = synchronized(lock) { entries.filterValues { entry -> entry.endedAt?.let { it < start } == true } }
        over.forEach { (subject, entry) -> leave(subject, entry) }
    }

    /**
     * Paykit refused for good something it had kept to send it later. That can be any of what is under way, so the
     * [feedWasRead] that ends it tells nobody that it went through: its sheet stays, and the lists say how it ended.
     */
    fun onRefused() = synchronized(lock) { entries.values.forEach { it.mayBeRefused = true } }

    /** The identity they were for signed out. */
    fun reset() = synchronized(lock) {
        signIn++
        entries.clear()
        running.clear()
        steppedAtMs.clear()
        publish()
    }

    private fun enter(subject: Subject, entry: Entry): Boolean = synchronized(lock) {
        if (subject in entries) return@synchronized false
        entries[subject] = entry
        running[subject] = entry
        if (entry.action == Action.ACCEPT) steppedAtMs[subject] = nowMs()
        publish()
        true
    }

    private fun onRunOver(subject: Subject, entry: Entry) = synchronized(lock) {
        if (running[subject] === entry) running -= subject
    }

    private fun isUnderWay(subject: Subject, entry: Entry): Boolean = synchronized(lock) { entries[subject] === entry }

    // One from before a [reset] tells nobody any more, and leaves alone what is under way on the same since.
    private fun onWentThrough(subject: Subject, entry: Entry, newId: String?) {
        synchronized(lock) {
            if (entries[subject] !== entry) return
            entry.endedAt = ++order
            entry.newId = newId
        }
        _wentThrough.tryEmit(Done(entry.action, subject, newId))
    }

    private fun leave(subject: Subject, entry: Entry) {
        val closesSheet = synchronized(lock) {
            if (entries[subject] !== entry) return
            entries -= subject
            publish()
            entry.closesSheet
        }
        if (closesSheet) _wentThrough.tryEmit(Done(entry.action, subject, entry.newId))
    }

    private fun publish() {
        _actions.update { entries.mapValues { it.value.action }.toImmutableMap() }
    }
}
