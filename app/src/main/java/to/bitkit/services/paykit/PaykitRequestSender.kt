package to.bitkit.services.paykit

import com.synonym.paykit.WalletException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Sends payment requests and subscription proposals. Until its order is kept, a send is only prepared: it ends with
 * nothing sent when the user leaves, when the connection is lost and after [PREPARATION_LIMIT]. From then on it goes on
 * without its screen and without a limit, as only Paykit can tell whether the request went out: its call to a Dispatch
 * that doesn't answer can take a minute. A second call meanwhile would be a second request.
 */
@Singleton
class PaykitRequestSender @Inject constructor(
    private val connectivityRepo: ConnectivityRepo,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitRequestSender"

        /** How long all that comes before the order may take together, such as its invoice, addresses and icon. */
        private val PREPARATION_LIMIT = 10.seconds

        /**
         * How long the user waits for Paykit's answer once the order is kept, before it is shown without that. The
         * sheets and buttons of subscriptions and Allowances wait as long for the answer to theirs.
         */
        val ANSWER_WAIT = 5.seconds
    }

    private val scope = appScope(ioDispatcher, TAG)

    /** Whether the phone has no network at all. */
    val isOffline: Boolean get() = connectivityRepo.isOnline.value == ConnectivityState.DISCONNECTED

    /**
     * Prepares and sends one request with [send], which asks its [PaykitSendWatch] before it keeps the order and when
     * Paykit refuses it. [onUnanswered] is given the order when Paykit's answer takes longer than [ANSWER_WAIT], and
     * [onEnd] is told how the send ended, also once its screen is gone: with the order as it was kept when the send may
     * have gone out, but ended without Paykit's answer. Neither is called for one the user left before its order was
     * kept. Both can be called before this returns, so who has to tell its sends apart gives each its own [started].
     */
    fun start(
        started: PaykitRequestSend = PaykitRequestSend(),
        send: suspend (PaykitSendWatch) -> PaykitSentRequest,
        onUnanswered: suspend (PaykitSentRequest) -> Unit,
        onEnd: suspend (Result<PaykitSentRequest>) -> Unit,
    ): PaykitRequestSend {
        // On its own, as a call to the node can't be canceled: without a network it waits for its remote store.
        val sending = scope.async { send(started).also { started.onKept(it) } }
        sending.invokeOnCompletion { it?.let(started::fail) }
        val limit = scope.launch { started.end(awaitLimit()) }
        started.kept.invokeOnCompletion {
            limit.cancel()
            if (it != null) sending.cancel()
        }
        scope.launch {
            val result = runSuspendCatching {
                val order = started.kept.await()
                val isAnswered = withTimeoutOrNull(ANSWER_WAIT) { sending.join() } != null
                if (!isAnswered && started.markTold()) onUnanswered(order)
                answer(sending) ?: order
            }
            onEnd(result)
        }
        return started
    }

    // Null when the wallet closed during the send, which may have gone out: its order stays listed, and a second try
    // could be a second request. Nothing here cancels a send whose order is kept, so one canceled all the same, as by a
    // time limit within it, ended like that too.
    private suspend fun answer(sending: Deferred<PaykitSentRequest>): PaykitSentRequest? = try {
        sending.await()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        Logger.warn("Canceled a Paykit request's send after its order was kept", e, context = TAG)
        null
    } catch (e: WalletException.Closed) {
        Logger.warn("Closed the Paykit wallet during a request's send", e, context = TAG)
        null
    }

    private suspend fun awaitLimit(): PaykitRequestsError {
        val lost = withTimeoutOrNull(PREPARATION_LIMIT) {
            connectivityRepo.isOnline.first { it == ConnectivityState.DISCONNECTED }
        }
        return if (lost != null) PaykitRequestsError.Offline() else PaykitRequestsError.PreparationTimeout()
    }
}

/** What the wallet asks about a request it sends, as its user can leave meanwhile. */
interface PaykitSendWatch {
    /**
     * Asked right before the order is kept: when this says no, nothing may be kept or sent. After a yes the send goes
     * on, whether or not the user leaves.
     */
    fun mayKeep(): Boolean

    /** Told once [order] is kept. Nothing is told for one that can't be: its error ends the send, with nothing sent. */
    fun onKept(order: PaykitSentRequest)

    /**
     * Asked once Paykit refused the request whose order is kept: whether the order may just go, as the user still waits
     * for the answer. One the user left behind, or saw without it, stays, as failed.
     */
    fun mayDrop(): Boolean
}

/** A payment request or subscription proposal on its way out, see [PaykitRequestSender]. */
class PaykitRequestSend internal constructor() : PaykitSendWatch {
    private enum class Told { NOTHING, ON_ITS_WAY, REFUSED }
    private enum class Preparation { RUNNING, ENDED, DONE }

    /** Completed once, by whichever comes first: the order that is kept, or what ends the send before that. */
    internal val kept = CompletableDeferred<PaykitSentRequest>()
    private val told = AtomicReference(Told.NOTHING)
    private val preparation = AtomicReference(Preparation.RUNNING)

    override fun mayKeep(): Boolean = preparation.compareAndSet(Preparation.RUNNING, Preparation.DONE)

    override fun onKept(order: PaykitSentRequest) {
        // A send that returns without having asked is decided here.
        if (mayKeep() || preparation.get() == Preparation.DONE) kept.complete(order)
    }

    override fun mayDrop(): Boolean = told.compareAndSet(Told.NOTHING, Told.REFUSED)

    /** Ends it with [reason] while it is only prepared. Returns whether that is so. */
    internal fun end(reason: Throwable): Boolean =
        preparation.compareAndSet(Preparation.RUNNING, Preparation.ENDED).also {
            if (it) kept.completeExceptionally(reason)
        }

    /** The send itself failed with [error]. That tells nothing more of one that was ended, or whose order is kept. */
    internal fun fail(error: Throwable) {
        // Where nothing ended it from here, a time limit of one of its own calls canceled it.
        val reason = if (error is CancellationException) PaykitRequestsError.PreparationTimeout() else error
        if (!end(reason) && preparation.get() == Preparation.DONE) kept.completeExceptionally(reason)
    }

    /** The user goes back. Returns whether that ended it with nothing sent; one whose order is kept goes on. */
    fun leave(): Boolean {
        if (end(CancellationException("The user left"))) return true
        markTold()
        return false
    }

    /** The user takes the request as on its way. Returns whether that is so: not when it was refused before. */
    internal fun markTold(): Boolean {
        told.compareAndSet(Told.NOTHING, Told.ON_ITS_WAY)
        return told.get() == Told.ON_ITS_WAY
    }
}
