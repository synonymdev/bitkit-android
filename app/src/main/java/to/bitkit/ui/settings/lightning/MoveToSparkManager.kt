package to.bitkit.ui.settings.lightning

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.PaymentDetails
import to.bitkit.async.appScope
import to.bitkit.di.BgDispatcher
import to.bitkit.models.safe
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.MoveToSparkError
import to.bitkit.repositories.MoveToSparkMath
import to.bitkit.repositories.MoveToSparkOutcome
import to.bitkit.repositories.MoveToSparkPlan
import to.bitkit.repositories.MoveToSparkRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.usecases.CloseChannelUseCase
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Holds the Update Spending Balance modal's state for the app's lifetime, so a move and its outcome outlive the modal:
 * leaving while the payment is under way no longer stops the wait, and opening the modal again shows that move. The
 * move itself runs in [MoveToSparkWorker], so the app going to the background does not stop it. Once a move settles,
 * it closes the channels the move emptied.
 */
@Singleton
class MoveToSparkManager @Inject constructor(
    @BgDispatcher bgDispatcher: CoroutineDispatcher,
    private val moveToSparkRepo: MoveToSparkRepo,
    private val lightningRepo: LightningRepo,
    private val walletRepo: WalletRepo,
    private val closeChannelUseCase: CloseChannelUseCase,
    private val moveToSparkWork: MoveToSparkWork,
) {
    companion object {
        private const val TAG = "MoveToSparkManager"
    }

    private val scope = appScope(bgDispatcher, TAG)

    private val _uiState = MutableStateFlow<MoveToSparkUiState>(MoveToSparkUiState.Quoting())
    val uiState: StateFlow<MoveToSparkUiState> = _uiState.asStateFlow()

    /** Counts quotes, moves and resets; a quote or move writes its result only while it is still the latest. */
    private val generation = AtomicInteger(0)
    private val latestScreen = AtomicInteger(0)
    private var quoteJob: Job? = null

    /** The move [move] hands to [MoveToSparkWorker], taken by its [runPendingMove]. */
    private val pendingMove = AtomicReference<PendingMove?>(null)

    /** The wait for a part the worker left in flight. */
    private var lateWaitJob: Job? = null

    private val _hasRetainedMove = MutableStateFlow(false)

    /**
     * A move was started and its outcome is still the screen's, so opening the screen again keeps it and its entry
     * points stay, also once no balance is left to move.
     */
    val hasRetainedMove: StateFlow<Boolean> = _hasRetainedMove.asStateFlow()

    private var keepsOutcome: Boolean
        get() = _hasRetainedMove.value
        set(value) = _hasRetainedMove.update { value }

    /** A swiped payment that has not settled yet; leaving the screen keeps it, so it is never quoted over. */
    @Volatile
    private var isMoveInFlight = false

    /** What a move moved before its rest failed to quote, so Try Again still ends on that move's outcome. */
    @Volatile
    private var movedBeforeRest: MoveToSparkOutcome.Moved? = null

    /**
     * What the last move moved when it stopped with a balance left, so the next quote says what that Update did.
     * Kept when the modal closes, so reopening it does not ask again without it; a new move or a finished one
     * clears it.
     */
    @Volatile
    private var lastMovedSats: ULong? = null

    /**
     * Opens the screen: quotes a new move, unless one is quoting or a move is running or still shows its outcome.
     * Returns the screen's token for [reset].
     */
    fun start(): Int {
        val screen = latestScreen.incrementAndGet()
        if (!keepsOutcome && quoteJob?.isActive != true) {
            // A new opening quotes afresh, not as the Try Again of a move shown before.
            movedBeforeRest = null
            quote()
        }
        return screen
    }

    /**
     * Forgets the last move once its [screen] is left, unless its payment is still in flight or a newer screen opened
     * before this one closed.
     */
    fun reset(screen: Int) {
        if (screen != latestScreen.get() || isMoveInFlight) return
        generation.incrementAndGet()
        quoteJob?.cancel()
        keepsOutcome = false
        movedBeforeRest = null
        _uiState.update { MoveToSparkUiState.Quoting(lastAttempt()) }
    }

    /** Drops the move, its outcome and any quote when the wallet is wiped, so the next wallet starts on a new quote. */
    fun resetForWipe() {
        generation.incrementAndGet()
        quoteJob?.cancel()
        pendingMove.set(null)
        moveToSparkWork.cancel()
        lateWaitJob?.cancel()
        keepsOutcome = false
        isMoveInFlight = false
        movedBeforeRest = null
        lastMovedSats = null
        _uiState.update { MoveToSparkUiState.Quoting() }
    }

    /** Quotes moving everything the channels can send, in parts when one payment does not route. */
    fun quote() = quote(movedNow = null)

    private fun quote(movedNow: MoveToSparkOutcome.Moved?) {
        val moved = movedNow ?: movedBeforeRest
        val quoteGeneration = generation.incrementAndGet()
        keepsOutcome = false
        _uiState.update { MoveToSparkUiState.Quoting(lastAttempt()) }
        quoteJob?.cancel()
        quoteJob = scope.launch {
            val quoted = moveToSparkRepo.quoteAll().fold(
                onSuccess = { MoveToSparkUiState.Confirm(it, lastAttempt = lastAttempt()) },
                onFailure = {
                    // A rest that no longer routes ends the move; any other failure leaves a rest to try again.
                    val restStops = it is MoveToSparkError.TooLarge || it is MoveToSparkError.NothingToMove
                    if (moved != null && restStops) {
                        MoveToSparkUiState.Done(moved)
                    } else {
                        it.toUiState()
                    }
                },
            )
            if (generation.get() != quoteGeneration) return@launch
            if (quoted is MoveToSparkUiState.Done) lastMovedSats = null
            keepsOutcome = quoted is MoveToSparkUiState.Done
            movedBeforeRest = moved.takeIf { quoted is MoveToSparkUiState.Failed }
            _uiState.update { quoted }
        }
    }

    fun move() {
        val confirm = _uiState.value as? MoveToSparkUiState.Confirm ?: return
        if (confirm.isMoving) return
        val plan = confirm.plan
        val channelsBefore = lightningRepo.lightningState.value.channels.toList()
        val moveGeneration = generation.incrementAndGet()
        keepsOutcome = true
        isMoveInFlight = true
        lastMovedSats = null
        _uiState.update { confirm.copy(isMoving = true) }
        pendingMove.set(PendingMove(plan, channelsBefore, moveGeneration))
        moveToSparkWork.enqueue()
    }

    /**
     * Runs the move [move] handed over, until its parts settle, fail or time out; a part still in flight is waited for
     * afterwards, outside the worker. Returns false when no move waits, as after the process restarted.
     */
    suspend fun runPendingMove(): Boolean {
        val pending = pendingMove.getAndSet(null) ?: return false
        val (plan, channelsBefore, moveGeneration) = pending
        var waitsLate = false
        val paymentsBefore = lightningRepo.listPaymentsOrNull()
        try {
            moveToSparkRepo.moveAll(plan).fold(
                onSuccess = { outcome ->
                    val inFlight = outcome as? MoveToSparkOutcome.InFlight
                    val settled = inFlight?.let {
                        scope.async(start = CoroutineStart.UNDISPATCHED) { moveToSparkRepo.awaitSettled(it) }
                    }
                    val done = done(outcome)
                    if (done == null) {
                        requote(moveGeneration, outcome as? MoveToSparkOutcome.Moved)
                    } else if (generation.get() == moveGeneration) {
                        _uiState.update { done }
                    }
                    if (outcome is MoveToSparkOutcome.Moved) closeEmptied(channelsBefore, paymentsBefore)
                    if (inFlight != null && settled != null) {
                        waitsLate = true
                        lateWaitJob = scope.launch {
                            try {
                                settled.await().let {
                                    showLateOutcome(it, inFlight.earlierSats, moveGeneration)
                                    if (it.isSuccess || inFlight.earlierSats > 0uL) {
                                        closeEmptied(channelsBefore, paymentsBefore)
                                    }
                                }
                            } finally {
                                settled.cancel()
                                if (generation.get() == moveGeneration) isMoveInFlight = false
                            }
                        }
                    }
                },
                onFailure = { error ->
                    if (error is MoveToSparkError.FeeRose) {
                        // As elsewhere when a fee rises, the modal shows the new fee for what is left.
                        val moved = error.movedSats.takeIf { it > 0uL }
                            ?.let { MoveToSparkOutcome.Moved(it, error.feeSats) }
                        requote(moveGeneration, moved)
                        if (moved != null) closeEmptied(channelsBefore, paymentsBefore)
                    } else if (generation.get() == moveGeneration) {
                        // Try Again quotes from the channels, which may still hold the failed part.
                        refreshChannels()
                        _uiState.update { error.toUiState() }
                    }
                },
            )
        } finally {
            if (!waitsLate && generation.get() == moveGeneration) isMoveInFlight = false
        }
        return true
    }

    private suspend fun done(outcome: MoveToSparkOutcome, waitsForHtlcs: Boolean = false): MoveToSparkUiState.Done? {
        walletRepo.syncNodeAndWallet()
        refreshChannels()
        // The parts' loop already waited out their HTLCs, so only a late outcome waits here.
        val movableSats = if (waitsForHtlcs) moveToSparkRepo.movableSatsSettled() else moveToSparkRepo.movableSats()
        val hasRest = outcome is MoveToSparkOutcome.Moved && MoveToSparkMath.hasMovableBalance(movableSats)
        return if (hasRest) null else MoveToSparkUiState.Done(outcome)
    }

    private fun refreshChannels() {
        // The sync skips the channels' refresh while another sync runs, and they may still hold a failed part.
        if (lightningRepo.lightningState.value.nodeLifecycleState.isRunning()) lightningRepo.syncState()
    }

    private fun requote(moveGeneration: Int, moved: MoveToSparkOutcome.Moved?) {
        if (generation.get() != moveGeneration) return
        isMoveInFlight = false
        lastMovedSats = moved?.amountSats ?: 0uL
        quote(moved)
    }

    private fun lastAttempt(): MoveToSparkLastAttempt? = lastMovedSats?.let { movedSats ->
        val heldMsat = lightningRepo.lightningState.value.channels.filter { it.isUsable }
            .fold(0uL) { total, channel -> total.safe() + channel.outboundCapacityMsat.safe() }
        MoveToSparkLastAttempt(movedSats, leftSats = heldMsat / 1000uL)
    }

    private suspend fun closeEmptied(channelsBefore: List<ChannelDetails>, paymentsBefore: List<PaymentDetails>?) {
        closeChannelUseCase.closeEmptiedByMove(channelsBefore, paymentsBefore)
    }

    private suspend fun showLateOutcome(
        settled: Result<MoveToSparkOutcome.Moved>,
        earlierSats: ULong,
        moveGeneration: Int,
    ) {
        if (generation.get() != moveGeneration || !uiState.value.isInFlight()) return
        val moved = settled.getOrNull()?.let { it.copy(amountSats = it.amountSats.safe() + earlierSats.safe()) }
            ?: earlierSats.takeIf { it > 0uL }?.let { MoveToSparkOutcome.Moved(it, feeSats = 0uL) }
        val late = if (moved == null) {
            // Try Again quotes from the channels, which still hold the failed part until they are read again.
            refreshChannels()
            MoveToSparkUiState.Failed(MoveToSparkFailure.UNKNOWN)
        } else {
            done(moved, waitsForHtlcs = true)
        }
        if (late == null) {
            if (uiState.value.isInFlight()) requote(moveGeneration, moved)
            return
        }
        _uiState.update { if (generation.get() == moveGeneration && it.isInFlight()) late else it }
    }

    private fun MoveToSparkUiState.isInFlight(): Boolean =
        this is MoveToSparkUiState.Done && outcome is MoveToSparkOutcome.InFlight

    private fun Throwable.toUiState(): MoveToSparkUiState = when (this) {
        is MoveToSparkError.NothingToMove -> MoveToSparkUiState.Failed(MoveToSparkFailure.NOTHING_TO_MOVE)
        is MoveToSparkError.SparkUnavailable -> MoveToSparkUiState.Failed(MoveToSparkFailure.SPARK_UNAVAILABLE)
        else -> MoveToSparkUiState.Failed(MoveToSparkFailure.UNKNOWN)
    }
}

private data class PendingMove(
    val plan: MoveToSparkPlan,
    val channelsBefore: List<ChannelDetails>,
    val generation: Int,
)
