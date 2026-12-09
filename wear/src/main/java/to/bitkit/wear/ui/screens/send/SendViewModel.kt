package to.bitkit.wear.ui.screens.send

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.wear.R
import to.bitkit.wear.data.AmbientMonitor
import to.bitkit.wear.data.ElapsedClock
import to.bitkit.wear.data.ForegroundMonitor
import to.bitkit.wear.data.ScreenMonitor
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.ext.runSuspendCatching
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.PaymentState
import to.bitkit.wear.models.PreparedSend
import to.bitkit.wear.models.SendError
import to.bitkit.wear.models.SendRequest
import to.bitkit.wear.repositories.CurrencyRepo
import to.bitkit.wear.repositories.PaymentsRepo
import to.bitkit.wear.repositories.SendOutcomeRepo
import to.bitkit.wear.repositories.WalletRepo
import to.bitkit.wear.repositories.WalletStatus
import to.bitkit.wear.security.DeviceLock
import to.bitkit.wear.ui.Routes
import to.bitkit.wear.ui.screens.home.DisplayAmount
import to.bitkit.wear.ui.screens.home.bitcoinAmount
import to.bitkit.wear.ui.screens.home.fiatAmount
import to.bitkit.wear.utils.Logger
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

/**
 * The send flow for one payment input from a deeplink: it waits for the wallet, reads the input, asks for an amount
 * only when the input names none, prices the send and shows it for review. The send goes out only after the hold to
 * pay completes, unless [PaymentsRepo.skipConfirmation] lets it out under QuickPay, straight from pricing to sending,
 * and the result closes the flow by itself. A payment that Spark took and that has not settled shows as pending for
 * [PENDING_CLOSE_DELAY]; an outcome that arrives meanwhile replaces it at once, and a later one is told by the app's
 * outcome overlay ([SendOutcomeRepo]). The flow itself starts only once the wearer was shown how every earlier
 * payment ended ([SendOutcomeRepo.awaitTold]), under its loading ring, so the end of an old payment never follows
 * the result of a new one; from then on, while its screen shows, no outcome covers it
 * ([SendMonitor.isOutcomeHeld]).
 * The app pays only online: a wallet that is offline before the send starts ends the flow on [SendStep.Offline],
 * and the request is dropped, not kept for when the network returns. A send that finds the wallet not ready after
 * all, as one that raced a disconnect, sent nothing: the flow returns to the review, with the hold off until the
 * wallet is ready again.
 *
 * QuickPay is asked only for a send the wearer is there for: one priced within [QUICKPAY_WINDOW] of its link, with
 * the app on screen, out of ambient mode and the watch unlocked all the while. "On screen" is read from the
 * activity itself ([ScreenMonitor]): no pause since the link arrived, counted from [Routes.SEND_PAUSES], and resumed
 * now. The app's foreground state stops only about 700 ms after the activity, too late for a send priced in between,
 * and never for a shorter leave. A link that waited longer for the
 * wallet, as while it connects, or across a lock, a pause or ambient mode, always ends on the review and the hold,
 * so nothing is ever paid long after the wearer looked away. Nor is a flow whose screen is no longer shown, as
 * one that a new link, tap or tile request just took off the back stack: it never pays unseen. A wallet that turns
 * offline during that wait ends the flow as above, with no QuickPay and no review. Only the first flow of a link
 * asks: one that Android builds again for the same link, as after the process was killed and the back stack
 * restored, finds its mark in the saved state and ends on the review. A request the paired phone handed over
 * ([Routes.SEND_HANDOFF]) never asks: the wearer did not start it on the watch, so it always ends on the review.
 */
@HiltViewModel
class SendViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val paymentsRepo: PaymentsRepo,
    private val walletRepo: WalletRepo,
    private val currencyRepo: CurrencyRepo,
    private val settingsStore: SettingsStore,
    private val foregroundMonitor: ForegroundMonitor,
    private val screenMonitor: ScreenMonitor,
    private val ambientMonitor: AmbientMonitor,
    private val sendMonitor: SendMonitor,
    private val sendOutcomeRepo: SendOutcomeRepo,
    private val deviceLock: DeviceLock,
    private val clock: ElapsedClock,
) : ViewModel() {
    companion object {
        private const val TAG = "SendViewModel"

        /** How long a send waits on the network before the screen says it is waiting for it. */
        val WAITING_HINT_DELAY = 3.seconds

        /** How long the sent check shows before the flow closes. */
        val SENT_CLOSE_DELAY = 2.seconds

        /** How long a pending or unknown outcome shows, and waits for the outcome, before the flow closes. */
        val PENDING_CLOSE_DELAY = 5.seconds

        /** The fee shows on review only from this share of the amount, in percent; a smaller fee needs no line. */
        const val FEE_SHOWN_PERCENT = 1uL

        /** The longest amount the wearer can type, in digits: more than every bitcoin there will be, in sats. */
        const val MAX_AMOUNT_DIGITS = 16

        /**
         * How long after its link arrived a send may still go out under QuickPay: long enough for a wallet that
         * connects and syncs as the link opens the app, and short enough that the wearer still looks at it.
         */
        val QUICKPAY_WINDOW = 30.seconds

        /** The saved state's mark that a flow already ran for this link, so a rebuilt one never asks QuickPay. */
        const val KEY_STARTED = "send_started"
    }

    private val input: String = savedStateHandle.get<String>(Routes.SEND_INPUT).orEmpty()

    /** The activity's pauses when the link arrived; any pause after it means the wearer may have left. */
    private val pausesAtArrival: Long = savedStateHandle.get<Long>(Routes.SEND_PAUSES) ?: 0L

    /** Whether the paired phone handed this request over: it always ends on the review and the hold. */
    private val isHandoff: Boolean = savedStateHandle.get<Boolean>(Routes.SEND_HANDOFF) == true

    private val _uiState = MutableStateFlow(SendUiState())
    val uiState: StateFlow<SendUiState> = _uiState.asStateFlow()

    private val _effects = Channel<SendEffect>(Channel.BUFFERED)
    val effects: Flow<SendEffect> = _effects.receiveAsFlow()

    private var request: SendRequest? = null
    private var prepared: PreparedSend? = null
    private var unit = BitcoinDisplayUnit.MODERN

    /** Reads, prices and shows the request before the send; cancelled when the wallet goes offline. */
    private var flow: Job? = null

    /** When the link arrived, on [clock]. */
    private val arrivedAtMs = clock.nowMs()

    /**
     * Whether the wearer was away at some time since the link arrived: see [isAttended]. It never turns back, and a
     * flow rebuilt for a link that already had one starts with it set, however long ago the link arrived.
     */
    @Volatile
    private var wasAway = savedStateHandle.get<Boolean>(KEY_STARTED) == true

    /**
     * Whether this flow's screen is shown: its back stack entry is started. A view model is made as its screen
     * shows, and lives a moment longer than an entry that was popped: see [onShownChange].
     */
    @Volatile
    private var isShown = true

    /** Whether the flow is past its start, where the outcomes of earlier payments are told: see [awaitOutcomesTold]. */
    private var isPastStart = false

    /** Whether this flow keeps outcomes from showing right now: see [updateOutcomeHold]. */
    private var holdsOutcomes = false

    /** Whether the wallet was seen out of [WalletStatus.Paused], which it may be in only while the app returns. */
    private var hasLeftPause = false

    init {
        savedStateHandle[KEY_STARTED] = true
        flow = viewModelScope.launch { start() }
        viewModelScope.launch {
            combine(
                walletRepo.walletState,
                foregroundMonitor.isForeground,
                ambientMonitor.isAmbient,
            ) { wallet, isForeground, isAmbient -> Triple(wallet.status, isForeground, isAmbient) }
                .collect { (status, isForeground, isAmbient) ->
                    val isPausedAgain = status == WalletStatus.Paused && hasLeftPause
                    if (status != WalletStatus.Paused) hasLeftPause = true
                    if (!isThere(status, isForeground, isAmbient) || isPausedAgain) wasAway = true
                }
        }
        viewModelScope.launch {
            walletRepo.walletState.collect { wallet ->
                _uiState.update { it.copy(isWalletReady = wallet.status == WalletStatus.Ready) }
                // A start that failed is not retried by itself, so the flow ends rather than wait for Ready.
                if (wallet.status == WalletStatus.Offline || wallet.status == WalletStatus.Error) dropOffline()
            }
        }
    }

    /**
     * The screen's back stack entry started or stopped. A stopped one asks no QuickPay, so a flow that another
     * request replaced cannot pay in the moment before its view model is cleared. Nor does it keep an outcome from
     * showing over the screen that took its place.
     */
    fun onShownChange(isShown: Boolean) {
        this.isShown = isShown
        updateOutcomeHold()
    }

    override fun onCleared() {
        isShown = false
        updateOutcomeHold()
    }

    /** Keeps outcomes from showing while this flow's screen shows and is past its start, and no longer. */
    private fun updateOutcomeHold() {
        val isWanted = isShown && isPastStart
        if (isWanted == holdsOutcomes) return
        holdsOutcomes = isWanted
        if (isWanted) sendMonitor.holdOutcomes() else sendMonitor.releaseOutcomes()
    }

    /**
     * Waits, under the loading ring, until the wearer was shown how every earlier payment ended, and from then on
     * keeps outcomes from showing over this flow. An outcome that arrived between the two is waited for as well.
     */
    private suspend fun awaitOutcomesTold() {
        while (true) {
            sendOutcomeRepo.awaitTold()
            isPastStart = true
            updateOutcomeHold()
            if (sendOutcomeRepo.outcomes.value.isEmpty()) return
            isPastStart = false
            updateOutcomeHold()
        }
    }

    fun onAmountChange(text: String) {
        val digits = text.filter { it.isDigit() }.take(MAX_AMOUNT_DIGITS)
        _uiState.update { state ->
            val step = state.step as? SendStep.Amount ?: return@update state
            state.copy(amountText = digits, step = step.copy(isOutOfRange = false))
        }
    }

    fun onAmountConfirm() {
        val step = _uiState.value.step as? SendStep.Amount ?: return
        val request = request ?: return
        val amount = _uiState.value.amountText.toULongOrNull()
        if (amount == null || amount == 0uL || !step.contains(amount)) {
            _uiState.update { it.copy(step = step.copy(isOutOfRange = true)) }
            return
        }
        flow = viewModelScope.launch { prepare(request, amount) }
    }

    /** Sends the reviewed payment once the hold to pay completes, while the wallet is ready. */
    fun onHoldComplete() {
        val prepared = prepared ?: return
        val state = _uiState.value
        if (state.step !is SendStep.Review || !state.isWalletReady) return
        send(prepared)
    }

    /** Closes the flow from a failure's one action. */
    fun onCloseClick() {
        _effects.trySend(SendEffect.Close)
    }

    /**
     * Ends a flow whose send has not started on [SendStep.Offline], also when the wallet could not start: on arrival,
     * while the input is read or priced, during the amount entry or on review. A send already under way keeps its own
     * outcome.
     */
    private fun dropOffline() {
        val step = _uiState.value.step
        if (step !is SendStep.Loading && step !is SendStep.Amount && step !is SendStep.Review) return
        Logger.info("Dropped a send request while offline", context = TAG)
        flow?.cancel()
        request = null
        prepared = null
        // The refusal is this flow's own end, also for a flow that still waited at its start.
        isPastStart = true
        updateOutcomeHold()
        _uiState.update { it.copy(step = SendStep.Offline) }
    }

    /** Shows [step] unless the flow already ended on [SendStep.Offline]. */
    private fun show(step: SendStep) {
        _uiState.update { if (it.step is SendStep.Offline) it else it.copy(step = step) }
    }

    private suspend fun start() {
        // A flow rebuilt after the process ended finds the wallet never started: the home screen, which starts it,
        // is not shown under a restored flow.
        if (walletRepo.walletState.value.status == WalletStatus.Idle) viewModelScope.launch { walletRepo.start() }
        // The wait for the outcomes can outlast the wallet, as when the watch is turned away meanwhile: nothing is
        // read or priced until both hold at once.
        while (true) {
            walletRepo.walletState.first { it.status == WalletStatus.Ready }
            awaitOutcomesTold()
            if (walletRepo.walletState.value.status == WalletStatus.Ready) break
            isPastStart = false
            updateOutcomeHold()
        }
        val parsed = paymentsRepo.parse(input).getOrElse {
            fail(it)
            return
        }
        request = parsed
        if (parsed.fixedAmountSats == null) {
            show(amountStep(parsed))
            return
        }
        prepare(parsed, amountSats = null)
    }

    private suspend fun prepare(request: SendRequest, amountSats: ULong?) {
        show(SendStep.Loading)
        unit = runSuspendCatching { settingsStore.data.first().displayUnit }.getOrDefault(BitcoinDisplayUnit.MODERN)
        val result = paymentsRepo.prepare(request, amountSats).getOrElse {
            if (it is SendError.AmountOutOfRange && request.fixedAmountSats == null) {
                show(amountStep(request).copy(isOutOfRange = true))
            } else {
                fail(it)
            }
            return
        }
        if (_uiState.value.step is SendStep.Offline) return
        prepared = result
        // Asked last and only when it can apply, since a yes is counted against the day's limit. The wearer may
        // have looked away while it was answered, hence the second look, which the repo takes before it says yes.
        if (isQuickPayOpen() && paymentsRepo.skipConfirmation(result, ::canQuickPay)) {
            Logger.info("Skipped the hold to pay under QuickPay", context = TAG)
            send(result)
            return
        }
        show(review(result, request))
    }

    /** Whether QuickPay may be asked for a send priced now: see the class. A handed-off request never asks. */
    private fun isQuickPayOpen(): Boolean = !isHandoff &&
        canQuickPay() && clock.nowMs() - arrivedAtMs in 0..QUICKPAY_WINDOW.inWholeMilliseconds

    /**
     * Whether this flow is shown, the wearer is there and the wallet is not offline, by its status now and by a
     * request already dropped for it, which nothing pays later.
     */
    private fun canQuickPay(): Boolean = isShown && isAttended() &&
        walletRepo.walletState.value.status != WalletStatus.Offline &&
        _uiState.value.step !is SendStep.Offline

    /**
     * Whether the wearer was there since the link arrived and still is: the app on screen, its activity never paused
     * since the link and resumed now, not in ambient mode, the watch never locked, and the wallet never paused after
     * it ran.
     */
    private fun isAttended(): Boolean = !wasAway &&
        screenMonitor.pauses.value == pausesAtArrival &&
        screenMonitor.isResumed.value &&
        isThere(
            walletRepo.walletState.value.status,
            foregroundMonitor.isForeground.value,
            ambientMonitor.isAmbient.value,
        )

    private fun isThere(status: WalletStatus, isForeground: Boolean, isAmbient: Boolean): Boolean =
        isForeground && !isAmbient && status != WalletStatus.Locked

    private suspend fun review(prepared: PreparedSend, request: SendRequest): SendStep.Review {
        val currency = settingsStore.data.first().selectedCurrency
        val amount = prepared.amountSats.toLong()
        val isFeeShown = prepared.feeSats > 0uL && prepared.feeSats * 100uL >= prepared.amountSats * FEE_SHOWN_PERCENT
        return SendStep.Review(
            amount = bitcoinAmount(amount, unit),
            fiat = fiatAmount(amount, currencyRepo.rates.value, currency),
            fee = if (isFeeShown) bitcoinAmount(prepared.feeSats.toLong(), unit) else null,
            payee = (prepared.payee ?: request.payee)?.takeIf { it.isNotBlank() },
        )
    }

    private fun send(prepared: PreparedSend) {
        _uiState.update { it.copy(step = SendStep.Sending()) }
        viewModelScope.launch {
            // The sync before the send waits on the network, and so does a send whose wallet went offline. With
            // the wallet online and the payment handed to Spark, the ring says the rest.
            val hint = launch {
                delay(WAITING_HINT_DELAY)
                combine(sendMonitor.isSyncing, walletRepo.walletState) { isSyncing, wallet ->
                    isSyncing || wallet.status == WalletStatus.Offline
                }.collect { isWaiting ->
                    _uiState.update { state ->
                        val step = state.step as? SendStep.Sending ?: return@update state
                        state.copy(step = step.copy(isWaiting = isWaiting))
                    }
                }
            }
            val result = paymentsRepo.send(prepared)
            hint.cancel()
            val outcome = result.fold(
                onSuccess = {
                    when (it.state) {
                        PaymentState.Completed -> SendResult.Sent
                        PaymentState.Pending -> SendResult.Pending
                        PaymentState.Failed -> null
                    }
                },
                onFailure = { if (it is SendError.Unknown) SendResult.Unknown else null },
            )
            if (outcome == null) {
                val error = result.exceptionOrNull()
                if (error is SendError.NotReady) reconnect(prepared) else fail(error)
                return@launch
            }
            Logger.info("Finished send with outcome '$outcome'", context = TAG)
            // The amount Spark paid, which is an earlier send's when the request was already sent at another amount.
            val paymentId = result.getOrNull()?.id ?: (result.exceptionOrNull() as? SendError.Unknown)?.paymentId
            finish(outcome, result.getOrNull()?.amountSats ?: prepared.amountSats, paymentId)
        }
    }

    /**
     * Back to the review of [prepared] after a send that found the wallet not ready: nothing was sent, and the
     * wearer is not left on an error for a wallet that is only connecting again. The hold stays off, under the
     * loading ring, while the wallet starts again; a wallet that turns out to be offline ends the flow as always.
     */
    private suspend fun reconnect(prepared: PreparedSend) {
        val request = request
        if (request == null) {
            fail(SendError.NotReady())
            return
        }
        Logger.info("Returned to the review to wait for the wallet", context = TAG)
        val review = review(prepared, request)
        _uiState.update { if (it.step is SendStep.Offline) it else it.copy(step = review, isWalletReady = false) }
        walletRepo.start()
        // Read once the start returns: a status that was already offline while the send ran, or that went back to
        // it unchanged, emits nothing new for the collector, which ignored it during the send.
        val status = walletRepo.walletState.value.status
        if (status == WalletStatus.Offline || status == WalletStatus.Error) {
            dropOffline()
            return
        }
        _uiState.update { it.copy(isWalletReady = status == WalletStatus.Ready) }
    }

    /**
     * Shows [result] with [amountSats] and then closes the flow. A result other than sent waits, while it shows,
     * for the outcome of the payment [paymentId]: sent replaces it, with the amount Spark paid, and so does failed,
     * which stays until the wearer closes it. An outcome nobody would read here, in ambient mode, with the app off
     * screen, with the watch locked or with this flow's screen no longer shown, is left to the app's overlay, which
     * shows it once the wearer is back.
     */
    private suspend fun finish(result: SendResult, amountSats: ULong?, paymentId: String? = null) {
        showDone(result, amountSats)
        if (result == SendResult.Sent) {
            val wasRead = isRead()
            delay(SENT_CLOSE_DELAY)
            // A retry tells how an earlier attempt watched under this id ended: read here, it is not told again.
            if (paymentId != null && wasRead && isRead()) sendOutcomeRepo.consume(paymentId)
            _effects.send(SendEffect.Close)
            return
        }
        val outcome = withTimeoutOrNull(PENDING_CLOSE_DELAY) {
            if (paymentId == null) awaitCancellation() else sendOutcomeRepo.awaitLive(paymentId)
        }
        when {
            outcome == null -> Unit
            !isRead() -> sendOutcomeRepo.enqueue(outcome)
            outcome.isSent -> {
                Logger.info("Switched a pending send to sent", context = TAG)
                showDone(SendResult.Sent, outcome.amountSats)
                sendOutcomeRepo.consume(outcome.id)
                delay(SENT_CLOSE_DELAY)
            }
            else -> {
                Logger.info("Switched a pending send to failed", context = TAG)
                show(SendStep.Failed(SendFailure.Failed))
                sendOutcomeRepo.consume(outcome.id)
                return
            }
        }
        _effects.send(SendEffect.Close)
    }

    private fun isRead(): Boolean = isShown && foregroundMonitor.isForeground.value &&
        screenMonitor.isResumed.value && !ambientMonitor.isAmbient.value && !deviceLock.isLocked.value

    private fun showDone(result: SendResult, amountSats: ULong?) {
        val amount = amountSats?.let { bitcoinAmount(it.toLong(), unit) }
        _uiState.update { it.copy(step = SendStep.Done(result, amount)) }
    }

    /**
     * Shows why nothing was sent. A payment of this request that Spark lists as under way is no failure: it shows as
     * pending, with the amount of that payment when Spark lists it, also when it was found before the review. That
     * payment is watched for its outcome, as it may not be yet: the phone may have made it, or the process that sent
     * it ended before it noted it. A wallet busy with another send is a failure, as nothing of this request went out.
     */
    private suspend fun fail(error: Throwable?) {
        if (error is SendError.InFlight) {
            error.paymentId?.let { sendOutcomeRepo.watch(it, reservation = null) }
            finish(SendResult.Pending, error.amountSats ?: prepared?.amountSats, error.paymentId)
            return
        }
        show(SendStep.Failed(SendFailure.of(error)))
        // A retry tells how an earlier attempt watched under this id ended: read here, it is not told again.
        val failedId = (error as? SendError.Failed)?.paymentId
        if (failedId != null && isRead()) sendOutcomeRepo.consume(failedId)
    }

    private fun amountStep(request: SendRequest): SendStep.Amount = when (request) {
        is SendRequest.Lnurl -> SendStep.Amount(minSats = request.minSats, maxSats = request.maxSats)
        else -> SendStep.Amount()
    }
}

/** What the send screen shows. */
sealed interface SendStep {
    /** Waiting for the wallet, reading the input or pricing the send. */
    data object Loading : SendStep

    /** The wearer types the amount of an input that names none, within [minSats] to [maxSats] when known. */
    data class Amount(
        val minSats: ULong? = null,
        val maxSats: ULong? = null,
        val isOutOfRange: Boolean = false,
    ) : SendStep {
        fun contains(amountSats: ULong): Boolean =
            (minSats == null || amountSats >= minSats) && (maxSats == null || amountSats <= maxSats)
    }

    /** The priced send with the hold to pay. [fee] is set only when it is worth showing. */
    data class Review(
        val amount: DisplayAmount,
        val fiat: DisplayAmount?,
        val fee: DisplayAmount?,
        val payee: String?,
    ) : SendStep

    /**
     * The send is under way; [isWaiting] while it waits on the network for longer than a moment: for its sync with
     * Spark, or with the wallet offline.
     */
    data class Sending(val isWaiting: Boolean = false) : SendStep

    /**
     * The send went out: sent, pending, or with an outcome not known yet. Pending is also a payment of the request
     * that was already under way. A sent and a pending payment show their [amount], which is null when it is not
     * known.
     */
    data class Done(val result: SendResult, val amount: DisplayAmount?) : SendStep

    /** Nothing was sent, for [failure]. */
    data class Failed(val failure: SendFailure) : SendStep

    /** Nothing was sent: the wallet went offline before the send started. The flow ends here. */
    data object Offline : SendStep
}

enum class SendResult { Sent, Pending, Unknown }

/** Why nothing was sent by this flow, with its one-line copy. */
enum class SendFailure(@StringRes val text: Int) {
    NotReady(R.string.send__error_not_ready),
    Invalid(R.string.send__error_invalid),
    Unsupported(R.string.send__error_unsupported),
    Expired(R.string.send__error_expired),
    OwnInvoice(R.string.send__error_own_invoice),
    OutOfRange(R.string.send__error_out_of_range),
    Insufficient(R.string.send__error_insufficient),
    AlreadyPaid(R.string.send__error_already_paid),
    Busy(R.string.send__error_busy),
    Failed(R.string.send__error_failed),
    ;

    companion object {
        fun of(error: Throwable?): SendFailure = when (error) {
            is SendError.NotReady -> NotReady
            is SendError.Invalid -> Invalid
            is SendError.Unsupported -> Unsupported
            is SendError.Expired -> Expired
            is SendError.OwnInvoice -> OwnInvoice
            is SendError.AmountOutOfRange -> OutOfRange
            is SendError.InsufficientBalance -> Insufficient
            is SendError.AlreadyPaid -> AlreadyPaid
            is SendError.Busy -> Busy
            else -> Failed
        }
    }
}

sealed interface SendEffect {
    /** The flow is over: back to the screen the deeplink found. */
    data object Close : SendEffect
}

@Immutable
data class SendUiState(
    val step: SendStep = SendStep.Loading,
    val amountText: String = "",
    val isWalletReady: Boolean = false,
) {
    /** Whether the hold to pay can start: only on review with the wallet ready. */
    val isHoldEnabled: Boolean get() = step is SendStep.Review && isWalletReady

    /** Whether the flow must not be left by a swipe, since a send is under way. */
    val isBusy: Boolean get() = step is SendStep.Sending
}
