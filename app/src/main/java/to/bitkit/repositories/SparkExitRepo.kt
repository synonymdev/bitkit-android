package to.bitkit.repositories

import breez_sdk_spark.CpfpFundingKind
import breez_sdk_spark.CpfpFundingStrategy
import breez_sdk_spark.CpfpSigner
import breez_sdk_spark.ExitLeafSelection
import breez_sdk_spark.ExitTransactionStatus
import breez_sdk_spark.PrepareRecoverFundsRequest
import breez_sdk_spark.RecoveryTxKind
import breez_sdk_spark.singleKeyCpfpSigner
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.GetAddressResponse
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.data.WalletOpening
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.FeeRate
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.TransferType
import to.bitkit.models.safe
import to.bitkit.onchain.OnchainHandedOn
import to.bitkit.onchain.OnchainReplacement
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainTxidFollower
import to.bitkit.services.CoreService
import to.bitkit.services.SparkError
import to.bitkit.services.SparkService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.ServiceError
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Runs a Spark emergency exit: the quote, the fee funding, then the driver until every step is on-chain. The exit
 * survives restarts through [SparkExitStore], and is driven while Bitkit is open, by WorkManager while it is closed,
 * and after a notification brings the user back when a timelock matures.
 */
@Singleton
class SparkExitRepo @Inject constructor(
    private val work: SparkExitWork,
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val sparkService: SparkService,
    private val sparkRepo: SparkRepo,
    private val lightningRepo: LightningRepo,
    private val transferRepo: TransferRepo,
    private val activityRepo: ActivityRepo,
    private val coreService: CoreService,
    private val keychain: Keychain,
    private val httpClient: HttpClient,
    private val clock: Clock,
    private val sparkExitTip: SparkExitTip,
    private val cacheStore: CacheStore,
) {
    /** Spark reads the node's chain, so a savings payment, which goes out on it, reaches the exit. */
    internal var sharesNodeChain: () -> Boolean = { Env.sparkSharesNodeChain }

    companion object {
        private const val TAG = "SparkExitRepo"

        /** How often the exit is driven while Bitkit is in the foreground. */
        private val FOREGROUND_TICK_INTERVAL = 60.seconds

        /** How long a background run waits for Spark to connect before it gives up on the SDK steps. */
        private val BACKGROUND_CONNECT_TIMEOUT = 2.minutes

        /** How long a payment waits for a tick to end before its replacement is saved, else it is not sent. */
        private val HAND_ON_LOCK_TIMEOUT = 20.seconds
        private val HAND_ON_LOCK_RETRY = 100.milliseconds
    }

    private val scope = appScope(bgDispatcher, TAG)
    private val tickMutex = Mutex()

    /** The exit a start is still settling: no tick drives it until its optimization wait, requote and reconnect end. */
    @Volatile
    private var startingCreatedAt: Long? = null

    /** One start or fee payment at a time: a second tap never pays or creates twice. */
    private val paymentMutex = Mutex()
    private var foregroundJob: Job? = null

    @Volatile
    private var walletIndex = 0

    /** The last read of a funding address and what it held, so an ask a held payment hid can show again. */
    @Volatile
    private var lastFundingRead: Pair<String, List<EsploraUtxo>>? = null

    @Volatile
    private var isLoaded = false

    private val _state = MutableStateFlow(SparkExitState())
    val state: StateFlow<SparkExitState> = _state.asStateFlow()

    init {
        scope.launch {
            sparkRepo.walletWiped.collect {
                if (it != walletIndex) return@collect
                // Closed first: a tick or background run still going writes nothing more of the wiped exit.
                isWriteClosed = true
                foregroundJob?.cancel()
                foregroundJob = null
                tickMutex.withLock {
                    runCatching { store.deleteWithCopies() }
                        .onFailure { e ->
                            Logger.warn(
                                "Failed to delete the wiped Spark exit record",
                                e,
                                context = TAG
                            )
                        }
                    runCatching { lostLeafStore.delete() }
                    runCatching { earlierAddressStore.delete() }
                        .onFailure { e -> Logger.warn("Failed to delete the wiped exit addresses", e, context = TAG) }
                    work.cancelAll()
                    _state.update { SparkExitState() }
                    lastFundingRead = null
                    isLoaded = false
                    // A later exit, of a new or restored wallet, writes again.
                    isWriteClosed = false
                }
            }
        }
    }

    private val store get() = SparkExitStore(File(Env.sparkExitRecordPath(walletIndex)))

    /** Closed while a wipe of the wallet runs: a save then throws and writes nothing. */
    @Volatile
    private var isWriteClosed = false

    private fun saveRecord(record: SparkExitRecord) {
        if (isWriteClosed) throw SparkExitError("The Spark exit's wallet was wiped")
        store.save(record)
    }

    private val lostLeafStore get() = SparkExitLostLeafStore(File(Env.sparkExitLostLeavesPath(walletIndex)))

    private val earlierAddressStore
        get() = SparkExitEarlierAddressStore(File(Env.sparkExitEarlierAddressesPath(walletIndex)))

    /** Lists [entry] next to the record, which a later exit may then replace; a failed write only logs. */
    private fun keepEarlierAddress(entry: SparkExitEarlierAddress?) {
        entry ?: return
        runCatching { earlierAddressStore.add(entry) }
            .onSuccess { listed -> _state.update { it.copy(earlierAddresses = listed) } }
            .onFailure { Logger.warn("Failed to keep a Spark exit address", it, context = TAG) }
    }

    private val chain: SparkExitChain?
        get() = EsploraSparkExitChain.defaultHosts(sparkService.networkName)
            ?.let { EsploraSparkExitChain(it, httpClient) }

    // region lifecycle

    /**
     * Loads the exit of [walletIndex], Spark's own by default, once, takes Spark off Lightning while it runs, and
     * settles a finished one.
     */
    suspend fun load(walletIndex: Int? = null): Result<SparkExitRecord?> = withContext(bgDispatcher) {
        runSuspendCatching {
            val index = walletIndex ?: sparkRepo.walletIndex
            if (isLoaded && this@SparkExitRepo.walletIndex == index) return@runSuspendCatching _state.value.record
            this@SparkExitRepo.walletIndex = index
            val loaded = runSuspendCatching { store.load() }.getOrElse {
                Logger.error("Failed to read the Spark exit record", it, context = TAG)
                salvage()
            }
            isLoaded = true
            val earlier = runCatching { earlierAddressStore.load() }
                .onFailure { Logger.warn("Failed to read the earlier exit addresses", it, context = TAG) }
                .getOrDefault(emptyList())
            _state.update { it.copy(record = loaded, earlierAddresses = earlier) }
            // A savings payment a stop left unsaved is kept from the journal, under the tick lock so no tick, cancel
            // or wipe changes the record meanwhile.
            val record = if (loaded?.savingsSendStarted != null) {
                tickMutex.withLock { _state.value.record?.let { keepAcceptedSavingsSend(it) } }
            } else {
                loaded
            }
            // A record that kept its change before the list existed is listed too.
            record?.let { keepEarlierAddress(SparkExitEarlierAddress.keptChange(it, Env.network, clock.nowMs())) }
            rememberLostLeaves(record)
            record?.let { settleIfFinished(it) }
            settleOrphanedTransfers(record)
            if (record?.needsDriving == true) work.schedulePeriodic()
            record
        }
    }

    private fun salvage(): SparkExitRecord? {
        val store = store
        val text = runCatching { store.loadText() }.getOrNull()
        runCatching { store.setAside(clock.nowMs()) }
            .onFailure { Logger.warn("Failed to set the unreadable Spark exit record aside", it, context = TAG) }
        val salvaged = text?.let { SparkExitJson.salvage(it, clock.nowMs()) }
        if (salvaged == null) {
            // Nothing to rebuild from: only the copy set aside stays.
            runCatching { store.delete() }
            return null
        }
        runCatching { saveRecord(salvaged) }
            .onFailure { Logger.error("Failed to save the salvaged Spark exit record", it, context = TAG) }
        Logger.warn("Salvaged the Spark exit record in phase '${salvaged.phase}' to rebuild from chain", context = TAG)
        return salvaged
    }

    /** Drives the exit every minute while Bitkit is in the foreground. */
    fun onAppForegrounded() {
        if (foregroundJob?.isActive == true) return
        foregroundJob = scope.launch {
            load().onFailure { Logger.error("Failed to load the Spark exit", it, context = TAG) }
            refreshEarlierAddresses()
            lookAtEndedAddress()
            while (isActive && _state.value.record?.needsDriving == true) {
                tick()
                delay(FOREGROUND_TICK_INTERVAL)
            }
        }
    }

    /**
     * Reads what each watched earlier exit address holds: kept change, and a cancelled exit's address for about four
     * weeks after the cancel, so a late payment or change spent by hand shows with its balance.
     */
    suspend fun refreshEarlierAddresses() = withContext(bgDispatcher) {
        val chain = chain ?: return@withContext
        runSuspendCatching { recoverFunding(chain) }
            .onFailure { Logger.warn("Failed to look for earlier exits' funding after a restore", it, context = TAG) }
        val now = clock.nowMs()
        val watched = runCatching { earlierAddressStore.load() }.getOrDefault(emptyList()).filter { it.isWatched }
        for (entry in watched) {
            val utxos = runSuspendCatching { chain.utxos(entry.address) }.getOrNull() ?: continue
            val sats = utxos.fold(0uL) { sum, utxo -> sum.safe() + utxo.value.safe() }
            runCatching { earlierAddressStore.updateRead(entry.address, sats, now) }
                .onSuccess { listed -> _state.update { it.copy(earlierAddresses = listed) } }
        }
    }

    /**
     * Reads the funding address of an ended exit for coins that arrived since, whatever transaction paid them: they
     * join its leftover, which the loop then sweeps to savings. It reads for about four weeks and ends with the first
     * read that works at or after them, but not while a sweep is out or the leftover waits. The look alone neither
     * shows the exit as running nor keeps background runs going.
     */
    suspend fun lookAtEndedAddress() = withContext(bgDispatcher) {
        runSuspendCatching {
            tickMutex.withLock {
                val record = _state.value.record?.takeIf { !it.isActive && !it.isAddressWatchOver } ?: return@withLock
                val now = clock.nowMs()
                val watched = record.withAddressWatch(now)
                val address = record.funding.firstOrNull()?.address
                val utxos = address?.let { runSuspendCatching { chain?.utxos(it) }.getOrNull() }
                val looked = if (utxos == null) watched else watched.withAddressLooked(utxos, now)
                if (looked == record) return@withLock
                saveRecord(looked)
                _state.update { it.copy(record = looked) }
                if (looked.needsDriving && !record.needsDriving) {
                    Logger.info("Adding coins that reached an ended Spark exit to its leftover", context = TAG)
                    work.schedulePeriodic()
                }
            }
        }.onFailure { Logger.warn("Failed to look at an ended Spark exit's address", it, context = TAG) }
        Unit
    }

    private fun SparkExitRecord.withAddressLooked(utxos: List<EsploraUtxo>, now: Long): SparkExitRecord {
        val updated = SparkExitMath.withArrivedAfterEnd(this, utxos)
        val isOver = now >= (updated.addressWatchedUntil ?: Long.MAX_VALUE) && !updated.isLeftoverSweepPending
        return if (isOver) updated.copy(isAddressWatchOver = true) else updated
    }

    fun onAppBackgrounded() {
        foregroundJob?.cancel()
        foregroundJob = null
    }

    /**
     * One background run: the steps the stored recovery allows without the SDK first, then, once Spark connects, the
     * SDK check. It never starts the Lightning node. An ended exit only sweeps its leftover, which needs no SDK.
     */
    suspend fun runInBackground(): Result<SparkExitRecord?> = withContext(bgDispatcher) {
        runSuspendCatching {
            // Spark has not started in a cold background run, so its wallet index is not known yet.
            load(work.activeWalletIndex()).getOrThrow()
            if (_state.value.record?.needsDriving != true) {
                // Queued for a record that could not be read, or by a tick before a wipe: nothing is left to drive.
                work.cancelAll()
                return@runSuspendCatching _state.value.record
            }
            tick()
            if (_state.value.isExiting && !sparkService.isConnected) {
                // The connect keeps going past the timeout, so the next run finds Spark connecting or connected.
                val connect = scope.async { sparkRepo.start(walletIndex, WalletOpening.EXIT) }
                withTimeoutOrNull(BACKGROUND_CONNECT_TIMEOUT) { connect.await() }
                if (sparkService.isConnected) tick()
            }
            _state.value.record
        }
    }

    // endregion

    // region tick

    /** Moves the exit one step forward; a tick already running makes this one a no-op. */
    suspend fun tick(): Result<SparkExitRecord?> = withContext(bgDispatcher) {
        val isStarting = _state.value.record?.let { it.createdAt == startingCreatedAt } == true
        if (isStarting || !tickMutex.tryLock()) return@withContext Result.success(_state.value.record)
        try {
            runSuspendCatching { tickLocked() }
                .onFailure {
                    Logger.error("Failed to drive the Spark exit", it, context = TAG)
                    _state.update { state -> state.copy(lastError = it.message) }
                    // Steps the run saved before it failed are on disk, newer than the record it started from.
                    runSuspendCatching { store.load() }.getOrNull()?.let { saved ->
                        _state.update { state -> state.copy(record = saved) }
                    }
                    // A run that failed did not keep the exit on track: the alerts still run and the alarm may fire.
                    _state.value.record?.takeIf { record -> record.needsDriving }?.let { record ->
                        runSuspendCatching { afterTick(record, record, isOnTrack = false, reportedLostLeafIds()) }
                            .onFailure { e -> Logger.warn("Failed to update Spark exit alerts", e, context = TAG) }
                    }
                }
        } finally {
            // Every tick keeps the background work queued, so one failed or skipped run never ends the chain. Before
            // the unlock, so a wipe waiting on the lock cancels it after.
            if (_state.value.record?.needsDriving == true) work.schedulePeriodic()
            tickMutex.unlock()
        }
    }

    private suspend fun tickLocked(): SparkExitRecord? {
        val loaded = _state.value.record?.takeIf { it.needsDriving } ?: return _state.value.record
        val current = keepAcceptedSavingsSend(loaded)
        val chain = chain ?: return current
        Logger.debug("Driving Spark exit in phase '${current.phase}'", context = TAG)
        val tip = runSuspendCatching { chain.tipHeight() }.getOrNull()
        _state.update { it.copy(tipHeight = tip ?: it.tipHeight) }
        tip?.let { height -> sparkExitTip.height.update { height } }
        refreshNetworkFees(chain)
        val seen = refreshFundingSeen(chain, current)
        if (current.isActive) noteSavingsSend(current)
        val store = store
        // A reconnect for the exit that failed left Spark ready but disconnected: the tick connects it again.
        if (current.isActive && !sparkService.isConnected) sparkRepo.reconnectForExit()
        val recovering = sparkService.exitRecovering()
        val driver = driver(chain, recovering, current, tip)
        // Read before this tick's losses are kept, so a leaf lost now is still reported once.
        val reportedLost = reportedLostLeafIds()
        val ticked = driver.tick(current)
        val updated = ticked.withAddressWatch(clock.nowMs())
        if (updated != ticked) saveRecord(updated)
        rememberLostLeaves(updated)
        _state.update { it.copy(record = updated, lastError = null) }
        // Funding the tick adopted, or an exit it ended, leaves no refused savings payment to pay again.
        if (updated.fundedSats != current.fundedSats || updated.isActive != current.isActive) noteSavingsSend(updated)
        // A tick that changed the phase, such as a build short of fees, needs the funding state of the new phase.
        // So does one that forgot the exit's own payment, or stopped waiting for an unsaved one, which brings the ask
        // back. A failed read then keeps the first: a short payment it saw still counts, so only the rest is asked for.
        if (updated.phase != current.phase || updated.fundingPaymentTxid != current.fundingPaymentTxid ||
            updated.isSavingsSendUnsaved != current.isSavingsSendUnsaved
        ) {
            refreshFundingSeen(chain, updated, earlier = seen)
        }
        // Spark's balance next to the exit's leaves shows value outside the exit.
        if (recovering != null) _state.update { it.copy(sparkBalanceSats = sparkRepo.state.value.balanceSats) }
        // A rebuild needs the SDK; every other running step can go out from the stored recovery without it. Steps
        // refused again and again keep the exit from moving, however often it runs.
        val canMove = recovering != null || !updated.isRebuilding
        // Without the SDK nothing rebuilds over a step that keeps failing. A step the network holds but does not
        // confirm is underpriced, which no run changes. Either way the alarm may fire.
        val isStuckWithoutSdk = recovering == null && updated.stuckStep != null
        val isOnTrack = tip != null && canMove && updated.surfacedRejection == null && !updated.isFeeChainStuck &&
            updated.unpublishedStep == null &&
            !isStuckWithoutSdk && updated.underpricedStep(tip) == null
        afterTick(updated, current, isOnTrack, reportedLost)
        return updated
    }

    private fun driver(
        chain: SparkExitChain,
        recovering: SparkExitRecovering?,
        record: SparkExitRecord,
        tip: UInt?,
    ) = SparkExitDriver(
        chain = chain,
        recovering = recovering,
        // The record's own funding key, also for exits started before each exit had an index of its own.
        makeSigner = { signer(record.fundingIndex) },
        save = ::saveRecord,
        nowMillis = clock::nowMs,
        tip = tip,
        trustedFeeRate = { lightningRepo.getFeeRates().getOrNull()?.fast?.toULong() },
    )

    private suspend fun afterTick(
        record: SparkExitRecord,
        previous: SparkExitRecord,
        isOnTrack: Boolean,
        reportedLost: Set<String>,
    ) {
        record.transferId?.let { transferRepo.updateClaimableAtHeight(it, record.claimableAtHeight) }
        if (record.isLeftoverKept && !previous.isLeftoverKept) {
            keepEarlierAddress(SparkExitEarlierAddress.keptChange(record, Env.network, clock.nowMs()))
        }
        settleIfFinished(record)
        updateAlerts(record, previous, isOnTrack, reportedLost)
        if (!record.isActive && previous.isActive) {
            Logger.info("Ended Spark exit with phase '${record.phase}'", context = TAG)
            sparkRepo.setExiting(false)
        }
        if (!record.needsDriving) work.cancelAll()
    }

    private suspend fun settleIfFinished(record: SparkExitRecord) {
        // The sweep's activity is marked as a transfer whenever the wallet has it, also after the transfer settled:
        // a cold background run can end the exit before the wallet synced the sweep.
        val sweepTxid = record.recovery?.transactions?.firstOrNull { it.kind == RecoveryTxKind.SWEEP }?.txid
            ?: record.landedSweepTxid
        val sweepActivity = sweepTxid?.let { activityRepo.getOnchainActivityByTxId(it) }
        if (sweepActivity != null && !sweepActivity.isTransfer) {
            activityRepo.updateActivity(sweepActivity.id, Activity.Onchain(sweepActivity.copy(isTransfer = true)))
        }
        val transferId = record.transferId ?: return
        if (transferRepo.isSettled(transferId).getOrDefault(true)) return
        // Leaves the operators could not co-sign are still on their way to savings, before and while they are retried,
        // as are cooperative steps not yet in a block: the transfer keeps counting them, less what already confirmed.
        val isCooperativePending = record.recovery?.transactions.orEmpty().any {
            it.kind == RecoveryTxKind.COOPERATIVE && it.status !is ExitTransactionStatus.Confirmed
        }
        if (!record.isActive || (sweepActivity != null && !record.hasLeavesOutstanding && !isCooperativePending)) {
            transferRepo.markSettled(transferId)
        }
    }

    private suspend fun settleOrphanedTransfers(record: SparkExitRecord?) {
        val owned = record?.takeIf { it.isActive }?.transferId
        transferRepo.activeTransfers.first()
            .filter { it.type == TransferType.SPARK_EXIT && it.id != owned }
            .forEach {
                Logger.warn("Settling Spark exit transfer '${it.id}' with no running exit", context = TAG)
                transferRepo.markSettled(it.id)
            }
    }

    private suspend fun refreshNetworkFees(chain: SparkExitChain) {
        val fees = runSuspendCatching {
            if (sparkService.isConnected) {
                SparkExitNetworkFees(sparkService.fastestFeeRate(), sparkService.halfHourFeeRate())
            } else {
                chain.networkFees()
            }
        }.onFailure { Logger.warn("Failed to read the network fee rates for the Spark exit", it, context = TAG) }
            .getOrNull()
        _state.update { it.copy(networkFees = fees ?: it.networkFees) }
    }

    /** Reads the funding address for [record], or goes by [earlier] when the read fails; returns the UTXOs used. */
    private suspend fun refreshFundingSeen(
        chain: SparkExitChain,
        record: SparkExitRecord,
        earlier: List<EsploraUtxo>? = null,
    ): List<EsploraUtxo>? {
        val address = record.funding.firstOrNull()?.address ?: return null
        _state.update { it.copy(fundingAddress = address) }
        if (record.fundingShortfallSats == null) {
            _state.update { it.copy(fundingState = null) }
            return null
        }
        val utxos = runSuspendCatching { chain.utxos(address) }.getOrNull() ?: earlier
        noteFundingSeen(record, utxos)
        return utxos
    }

    /** What [utxos] at the funding address, null when unread, says the exit still needs. */
    private fun noteFundingSeen(record: SparkExitRecord, utxos: List<EsploraUtxo>?) {
        // Only new funding counts as seen; adopted inputs and their CPFP change are already part of the exit.
        val seen = utxos?.let { SparkExitMath.newFunding(it, record) }?.fold(0uL) { sum, utxo ->
            sum.safe() + utxo.value.safe()
        }
        val address = record.funding.firstOrNull()?.address
        if (utxos != null && address != null) lastFundingRead = address to utxos
        _state.update {
            it.copy(
                fundingSeenSats = seen ?: it.fundingSeenSats,
                fundingState = SparkExitMath.fundingState(record, utxos),
            )
        }
    }

    private fun updateAlerts(
        record: SparkExitRecord,
        previous: SparkExitRecord,
        isOnTrack: Boolean,
        reportedLost: Set<String>,
    ) {
        // A started exit nothing reached yet is reminded about once, 4 hours in; funds seen or paid, or another phase,
        // call the reminder off.
        val remindIn = SparkExitAlerts.fundingReminderIn(
            record,
            _state.value.fundingSeenSats,
            clock.nowMs(),
            Env.network
        )
        if (remindIn != null) {
            work.scheduleFundingReminder(record.createdAt, remindIn)
        } else {
            work.cancelFundingReminder(record.createdAt)
        }
        SparkExitAlerts.losses(record, previous, reportedLost).forEach {
            work.notify(it, amountSats = record.lostSats.takeIf { _ -> it == SparkExitAlert.Lost })
        }
        // The exit stopped rebuilding and says it is not moving: no later run fixes that, so the user hears now.
        if (SparkExitAlerts.isNewlyStalled(record, previous)) {
            val untilMaturity = SparkExitMath.untilNextMaturity(record.recovery, _state.value.tipHeight, Env.network)
            val deadline = SparkExitMath.deadline(untilMaturity, Env.network)
            work.notify(
                SparkExitAlert.NotMoving,
                deadlineAtMillis = clock.nowMs() + deadline.deadlineIn.inWholeMilliseconds
            )
        }
        // Funding at the address that covers the fees only waits to confirm: there is nothing to ask for.
        val isCovered = _state.value.fundingState == SparkExitFundingState.Seen
        if (SparkExitAlerts.isFundingAskBack(record, previous) && !isCovered) work.notify(SparkExitAlert.Funding)
        if (SparkExitAlerts.isFundingAskWithdrawn(record, previous)) work.dismissFundingAsk()
        when (record.phase) {
            // Waiting on the operators for a week needs nothing from the user, so nothing reminds them.
            SparkExitRecord.Phase.Running if record.isWaitingForOperators -> {
                work.keepFeeLow(null)
                work.cancelDeadline()
            }
            SparkExitRecord.Phase.Running -> {
                val tip = _state.value.tipHeight
                work.keepFeeLow(record.feeRateSatPerVbyte.takeIf { record.underpricedStep(tip) != null })
                if (!isOnTrack) return
                val untilMaturity = SparkExitMath.untilNextMaturity(record.recovery, tip, Env.network)
                work.armDeadline(
                    SparkExitMath.deadline(untilMaturity, Env.network),
                    clock.nowMs(),
                )
            }
            // While a higher fee confirms, the generation out there is still driven, and its deadline stands.
            is SparkExitRecord.Phase.NeedsFunding if record.isDrivingWhileFunding -> {
                if (previous.phase !is SparkExitRecord.Phase.NeedsFunding && !record.isAwaitingOwnPayment) {
                    work.notify(SparkExitAlert.Funding)
                }
                if (!isOnTrack) return
                val untilMaturity = SparkExitMath.untilNextMaturity(
                    record.recovery,
                    _state.value.tipHeight,
                    Env.network
                )
                work.armDeadline(SparkExitMath.deadline(untilMaturity, Env.network), clock.nowMs())
            }
            is SparkExitRecord.Phase.NeedsFunding -> {
                work.cancelDeadline()
                // A payment from savings, such as a higher fee, is on its way: nothing to ask the user for.
                if (previous.phase !is SparkExitRecord.Phase.NeedsFunding && !record.isAwaitingOwnPayment) {
                    work.notify(SparkExitAlert.Funding)
                }
            }
            else -> work.cancelDeadline()
        }
    }

    private fun reportedLostLeafIds(): Set<String> = runCatching { lostLeafStore.load() }
        .onFailure { Logger.warn("Failed to read the lost Spark exit leaves", it, context = TAG) }
        .getOrDefault(emptySet())

    private fun rememberLostLeaves(record: SparkExitRecord?) {
        val ids = record?.lostLeaves?.map { it.leafId }?.takeIf { it.isNotEmpty() } ?: return
        runCatching { lostLeafStore.add(ids) }
            .onFailure { Logger.warn("Failed to keep the lost Spark exit leaves '$ids'", it, context = TAG) }
    }

    /** What Android lets the exit do while Bitkit is closed, for the progress screen. */
    fun backgroundLimits(): SparkExitBackgroundLimits = work.backgroundLimits()

    // endregion

    // region quote and start

    /** Quotes an exit of every leaf to a fresh savings address at the SDK's fastest fee rate. */
    suspend fun loadQuote(): Result<SparkExitQuote> = withContext(bgDispatcher) {
        runSuspendCatching {
            val recovering = sparkService.exitRecovering() ?: throw SparkError.NotConnected()
            if (sparkRepo.needsSettling()) _state.update { it.copy(isSettling = true) }
            sparkRepo.settleForExit().also { _state.update { it.copy(isSettling = false) } }.getOrThrow()
            val feeRate = maxOf(1uL, sparkService.fastestFeeRate())
            val destination = _state.value.pending?.destination ?: lightningRepo.newAddress().getOrThrow()
            // Leaves an earlier exit lost to an older state stay listed by the operators, but cannot be exited.
            val lost = reportedLostLeafIds() + _state.value.record?.lostLeaves?.map { it.leafId }.orEmpty()
            val quote = recovering.prepareAll(quoteRequest(feeRate, destination), lost)
                .copy(sparkBalanceSats = sparkRepo.state.value.balanceSats)
            // Chosen here, so the funding screen, the fee estimate and the record all use one address.
            val fundingIndex = nextFundingIndex()
            val fundingAddress = fundingKey(fundingIndex).address
            _state.update {
                it.copy(
                    pending = SparkExitPending(quote, destination, feeRate, fundingIndex),
                    fundingAddress = fundingAddress,
                    // What an earlier exit's address showed is not paid toward this one.
                    fundingSeenSats = 0uL,
                    fundingSeenCount = 0,
                )
            }
            quote
        }.onFailure {
            Logger.error("Failed to quote the Spark exit", it, context = TAG)
        }
    }

    /**
     * The higher rates the running exit can move to, each with what its funding address must still receive and what
     * that costs from savings, found by building the exit at each rate without broadcasting. Needs Spark connected.
     */
    suspend fun feeBumpOptions(): Result<List<SparkExitFeeBumpOption>> = withContext(bgDispatcher) {
        runSuspendCatching {
            val record = requireNotNull(_state.value.record?.takeIf { it.isActive }) { "No running Spark exit" }
            val chain = requireNotNull(chain) { "No chain host for this network" }
            val recovering = sparkService.exitRecovering() ?: throw SparkError.NotConnected()
            refreshNetworkFees(chain)
            val fees = requireNotNull(_state.value.networkFees) { "No network fee rates" }
            val driver = driver(chain, recovering, record, _state.value.tipHeight)
            val address = requireNotNull(record.funding.firstOrNull()?.address) { "No Spark exit funding address" }
            // The rates every option's savings payment is priced at, and later sent at.
            val feeRates = lightningRepo.getFeeRates().getOrThrow()
            val priced = SparkExitFeeBumpOption.rates(record.feeRateSatPerVbyte, fees).map { (speed, rate) ->
                runSuspendCatching {
                    feeBumpOption(speed, rate, driver.feeBumpShortfall(record, rate), address, feeRates)
                }
            }
            // A rate at which a leaf can't pay its own exit is not offered. With no rate left only for that reason,
            // that is the error the screen names.
            priced.mapNotNull { it.getOrNull() }.ifEmpty {
                val errors = priced.mapNotNull { it.exceptionOrNull() }
                throw errors.firstOrNull { it !is SparkExitFeeBumpLeavesBehind } ?: errors.firstOrNull()
                    ?: SparkExitError("No rate to offer")
            }
        }.onFailure {
            Logger.error("Failed to price a higher Spark exit fee", it, context = TAG)
        }
    }

    /** What savings can pay to the funding address now, for the fee bump's rows. */
    suspend fun savingsLimit(): Result<SavingsLimit> = withContext(bgDispatcher) {
        runSuspendCatching {
            val address = requireNotNull(_state.value.record?.funding?.firstOrNull()?.address) { "No funding address" }
            savingsLimit(address, lightningRepo.getFeeRates().getOrThrow())
        }
    }

    private suspend fun savingsLimit(address: String, feeRates: FeeRates): SavingsLimit =
        lightningRepo.savingsLimit(address, TransactionSpeed.Fast, feeRates)

    /**
     * Moves the running exit to [option]'s rate: pays what its funding address still needs from savings, like the
     * first funding, then rebuilds what has not confirmed at that rate, which replaces it in the mempool.
     */
    suspend fun payHigherFee(option: SparkExitFeeBumpOption): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            if (!paymentMutex.tryLock()) throw SparkExitError("A Spark exit payment is already being made")
            try {
                // A payment that went out is always saved, even when the fee bump screen goes away meanwhile.
                withContext(NonCancellable) { payHigherFeeLocked(option) }
            } finally {
                paymentMutex.unlock()
            }
        }.onFailure {
            Logger.error("Failed to raise the Spark exit fee", it, context = TAG)
        }
    }

    /**
     * The option at [rate]: [extraSats] more at the funding address,
     * and what savings pays to send it at [feeRates].
     */
    internal suspend fun feeBumpOption(
        speed: FeeRate,
        rate: ULong,
        extraSats: ULong,
        address: String,
        feeRates: FeeRates,
    ): SparkExitFeeBumpOption {
        val paymentFee = if (extraSats == 0uL) {
            0uL
        } else {
            // A placeholder fee would show and approve a total the payment does not keep to: any error fails it.
            lightningRepo.calculateTotalFee(
                amountSats = extraSats,
                address = address,
                speed = TransactionSpeed.Fast,
                feeRates = feeRates,
                allowFallback = false,
            ).getOrThrow()
        }
        return SparkExitFeeBumpOption(speed, rate, extraSats, extraSats.safe() + paymentFee.safe(), feeRates)
    }

    private suspend fun payHigherFeeLocked(option: SparkExitFeeBumpOption) {
        val record = requireNotNull(_state.value.record?.takeIf { it.isActive }) { "No running Spark exit" }
        val address = requireNotNull(record.funding.firstOrNull()?.address) { "No Spark exit funding address" }
        // On a chain Spark does not read, the exit would never see the payment.
        require(option.extraSats == 0uL || sharesNodeChain()) { "Spark does not read the node's chain" }
        val txid = if (option.extraSats > 0uL) {
            val approvedFeeSats = option.totalSats.safe() - option.extraSats.safe()
            runSuspendCatching { sendFunding(address, option.extraSats, option.feeRates, approvedFeeSats) }.getOrElse {
                // With no answer it may still go out: kept like a payment of unknown result.
                pendingFundingTxid(it, address) ?: throw it
            }
        } else {
            null
        }
        tickMutex.withLock {
            val current = _state.value.record ?: return@withLock
            if (current.isRebuilding && current.isActive) {
                // It started rebuilding meanwhile: the rebuild adopts the payment, and an exit that ends before it
                // does keeps watching it until its outputs join the leftover.
                Logger.warn("Not applying a higher fee to a Spark exit that started rebuilding", context = TAG)
                txid?.let { watchPayment(current, it) }
                return@withLock
            }
            if (!current.isActive) {
                // The exit ended while savings paid: the payment is watched until its outputs reach the address, then
                // joins the leftover the sweep sends back to savings.
                val paid = txid ?: return@withLock
                Logger.warn("Watching higher fee '$paid' paid after the Spark exit ended", context = TAG)
                watchPayment(current, paid)
                return@withLock
            }
            val bumped = current.applyFeeBump(option.rateSatPerVbyte, option.extraSats, txid)
            saveRecord(bumped)
            _state.update {
                it.copy(record = bumped, fundingState = SparkExitMath.fundingState(bumped, utxos = null))
            }
        }
        // Progress says at once whether the payment may still land.
        _state.value.record?.takeIf { it.isActive }?.let { noteSavingsSend(it) }
        if (_state.value.record?.needsDriving == true) work.schedulePeriodic()
        Logger.info(
            "Raised the Spark exit fee to '${option.rateSatPerVbyte}' sat/vB, paying '${option.extraSats}' sats",
            context = TAG,
        )
        scope.launch { tick() }
    }

    private fun watchPayment(record: SparkExitRecord, txid: String) {
        val watched = record.withFundingPayment(txid).copy(
            fundingPaymentSeenAtHeight = null,
            fundingPaymentMissingSince = null,
        )
        saveRecord(watched)
        _state.update { it.copy(record = watched) }
    }

    // Each fee-bumped transaction gets a UTXO of its own, so one lost fee race strands one step's funding, not the
    // chain after it.
    private fun quoteRequest(feeRate: ULong, destination: String) = PrepareRecoverFundsRequest(
        feeRateSatPerVbyte = feeRate,
        fundingKind = CpfpFundingKind.P2wpkh,
        fundingStrategy = CpfpFundingStrategy.PER_NODE,
        destination = destination,
        selection = ExitLeafSelection.All,
    )

    /**
     * The fee Savings pays to send the fee funding at the fast rate, at least [floorSats], the fee a start was
     * refused for. Fails when the rates cannot be read; the rates it priced are the ones the payment at the start
     * sends at.
     */
    suspend fun savingsFundingFee(floorSats: ULong? = null): Result<SparkExitSavingsFunding> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                val pending = requireNotNull(_state.value.pending) { "No Spark exit quote" }
                val address = requireNotNull(_state.value.fundingAddress) { "No Spark exit funding address" }
                val fundingSats = savingsFundingSats(pending.quote.fundingSats, pending.feeRate)
                val feeRates = lightningRepo.getFeeRates().getOrThrow()
                val estimateSats = lightningRepo.calculateTotalFee(
                    amountSats = fundingSats,
                    address = address,
                    speed = TransactionSpeed.Fast,
                    feeRates = feeRates,
                    allowFallback = false,
                ).getOrThrow()
                // Coin selection can need more fee than the estimate: the start approves what it was refused for.
                val feeSats = maxOf(estimateSats, floorSats ?: 0uL)
                _state.update {
                    it.copy(pending = it.pending?.copy(savingsFeeRates = feeRates, savingsFeeSats = feeSats))
                }
                val limit = savingsLimit(address, feeRates)
                SparkExitSavingsFunding(
                    feeSats = feeSats,
                    canPay = SparkExitMath.canFundFromSavings(
                        limit,
                        fundingSats,
                        feeSats,
                        sharesNodeChain(),
                    ),
                )
            }
        }

    /** What savings pays toward [fundingSats]: what the funding address still lacks after what reached it. */
    private fun savingsFundingSats(fundingSats: ULong, feeRate: ULong): ULong = _state.value.let {
        SparkExitMath.savingsFundingSats(fundingSats, it.fundingSeenCount, it.fundingSeenSats, feeRate)
    }

    /** Reads what reached the funding address, for the funding screen while the user pays from another wallet. */
    suspend fun refreshFundingAddress(): Result<ULong> = withContext(bgDispatcher) {
        runSuspendCatching {
            val chain = requireNotNull(chain) { "No chain host for this network" }
            val address = requireNotNull(_state.value.fundingAddress) { "No Spark exit funding address" }
            val utxos = chain.utxos(address)
            lastFundingRead = address to utxos
            val seen = utxos.fold(0uL) { sum, utxo -> sum.safe() + utxo.value.safe() }
            _state.update { it.copy(fundingSeenSats = seen, fundingSeenCount = utxos.size) }
            seen
        }
    }

    /**
     * Starts the exit for the current quote: writes its record, moves the Spark balance into transfer to savings and,
     * with [fundFromSavings], pays the fee funding from savings.
     */
    suspend fun start(fundFromSavings: Boolean): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            if (!paymentMutex.tryLock()) throw SparkExitError("A Spark exit is already starting")
            try {
                startLocked(fundFromSavings)
            } finally {
                paymentMutex.unlock()
            }
        }.onFailure {
            Logger.error("Failed to start the Spark exit", it, context = TAG)
        }
    }

    private suspend fun startLocked(fundFromSavings: Boolean) {
        if (_state.value.isExiting) throw SparkExitError("A Spark exit is already running")
        val pending = requireNotNull(_state.value.pending) { "No Spark exit quote" }
        val network = requireNotNull(sparkService.networkName) { "Spark is not available on this network" }
        val key = fundingKey(pending.fundingIndex)
        var quote = pending.quote
        // A payment to the ended exit this one replaces may still land: its address stays listed and read, and Payment
        // Pending releases a savings send to it instead of retrying it. A record or journal that
        // can't be read, or a failed write, refuses the start before anything is held.
        store.load()?.takeIf { !it.isActive }?.let { ended ->
            val attempt = lightningRepo.currentOnchainSendAttempt()
            SparkExitEarlierAddress.endedExit(
                ended,
                attempt?.takeIf { it.isUnresolved && it.mayFundSparkExit && it.walletIndex == walletIndex }?.address,
                Env.network,
                clock.nowMs(),
            )?.let { entry ->
                val listed = earlierAddressStore.add(entry)
                _state.update { it.copy(earlierAddresses = listed) }
            }
        }
        // Spark stops paying and receiving in the same step the transfer counts its balance, before any wait.
        sparkRepo.holdForExit()
        val transferId = transferRepo.createTransfer(TransferType.SPARK_EXIT, quote.incomingSats.toLong())
            .onFailure { sparkRepo.releaseExitHold() }
            .getOrThrow()
        // A send that passed its exit check before the hold may still spend leaves. One still sending after the wait
        // refuses the start before anything is saved, so the user starts again once it ended.
        runCatching { sparkRepo.awaitSpendsIdle() }.onFailure {
            withContext(NonCancellable) { transferRepo.markSettled(transferId) }
            sparkRepo.releaseExitHold()
        }.getOrThrow()
        var record = SparkExitRecord(
            network = network,
            createdAt = clock.nowMs(),
            phase = SparkExitRecord.Phase.AwaitingFunding(quote.fundingSats),
            feeRateSatPerVbyte = pending.feeRate,
            destination = pending.destination,
            leafIds = quote.leafIds,
            funding = listOf(
                SparkExitRecord.Funding(index = pending.fundingIndex, address = key.address, pubkey = key.pubkey),
            ),
            expectedSats = quote.incomingSats,
            skippedLeafCount = quote.prepared.skipped.size,
            fundingStrategy = SparkExitRecord.PER_NODE,
            leafTotalSats = quote.leafTotalSats,
            leafSats = quote.leafSats,
            outsideSats = quote.outsideSats,
            transferId = transferId,
        )
        // Saved with its transfer in one write, so no running exit is ever stored without the transfer counting it. A
        // failed save settles the transfer again; one a killed start left behind is settled as an orphan on load.
        runCatching { saveRecord(record) }.onFailure {
            transferRepo.markSettled(transferId)
            sparkRepo.releaseExitHold()
        }.getOrThrow()
        // Once saved, the start runs to its end even when its screen goes away: an exit left half started would keep
        // Spark on Lightning with its leaf optimization on, and nothing would drive or fund it.
        withContext(NonCancellable) {
            cacheStore.update {
                // Never lowers an index a restore's scan moved past this quote's.
                val past = maxOf(it.sparkExitNextFundingIndexes[fundingIndexKey] ?: 0, pending.fundingIndex.toInt() + 1)
                val next = it.sparkExitNextFundingIndexes + (fundingIndexKey to past)
                it.copy(sparkExitNextFundingIndexes = next)
            }
            // A cancelled exit's address this exit funds again is this exit's now, not an earlier exit's.
            runCatching { earlierAddressStore.remove(key.address) }
                .onSuccess { listed -> _state.update { it.copy(earlierAddresses = listed) } }
            val createdAt = record.createdAt
            // Published for the screens and a cancel, but driven only once the start settled the leaves it exits.
            startingCreatedAt = createdAt
            _state.update { it.copy(record = record, pending = null, fundingAddress = key.address) }
            isLoaded = true
            // Reconnecting for the exit disconnects Spark, which would cut a running leaf optimization short.
            val isCurrent = try {
                sparkRepo.awaitOptimizationIdle()
                // A cancel during the wait ended this exit: nothing more of the start runs, and nothing is paid.
                tickMutex.withLock {
                    if (!isStarting(createdAt)) return@withLock false
                    // An optimization since the quote swapped leaves: the exit is quoted again over the leaves Spark
                    // holds.
                    requote(pending)?.let { fresh ->
                        // A failed write goes on with the confirmed quote, as a failed requote does.
                        val requoted = writeRequote(requireNotNull(_state.value.record), fresh) ?: return@let
                        quote = fresh
                        record = requoted
                        _state.update { it.copy(record = record) }
                    }
                    // Under the lock, so a cancel can't release Spark between the check and taking it off Lightning.
                    sparkRepo.setExiting(true, reconnect = true)
                    true
                }
            } finally {
                startingCreatedAt = null
            }
            if (!isCurrent) throw SparkExitStartCancelled()
            work.schedulePeriodic()
            Logger.info(
                "Started Spark exit of '${quote.exitSats}' sats over '${quote.leafIds.size}' leaves",
                context = TAG,
            )
            // Driven before paying, so a failed payment from savings still leaves the exit watching its address.
            scope.launch { tick() }
            onAppForegrounded()
            // Savings pays at most what the user confirmed: Progress asks for the rest of a higher fresh amount.
            // Funding another wallet already sent to the address is not paid again.
            val savingsSats = savingsFundingSats(minOf(quote.fundingSats, pending.quote.fundingSats), pending.feeRate)
            if (fundFromSavings && savingsSats > 0uL) {
                runSuspendCatching {
                    payFunding(createdAt, key.address, savingsSats, pending.savingsFeeRates, pending.savingsFeeSats)
                }
                    // A refused payment shows on progress at once, with the offer to pay again, and one that may
                    // still land with its note.
                    .also { _state.value.record?.let { current -> noteSavingsSend(current) } }
                    .getOrThrow()
            }
        }
    }

    /**
     * The started exit moved onto [fresh]: a transfer for its amount, saved, then the confirmed quote's transfer
     * settled. Null when that write fails, with a transfer made for it settled again.
     */
    private suspend fun writeRequote(current: SparkExitRecord, fresh: SparkExitQuote): SparkExitRecord? {
        val freshTransfer = transferRepo.createTransfer(TransferType.SPARK_EXIT, fresh.incomingSats.toLong())
            .onFailure { Logger.warn("Failed to create the requoted Spark exit transfer", it, context = TAG) }
            .getOrNull()
            ?: return null
        val requoted = current.copy(
            phase = SparkExitRecord.Phase.AwaitingFunding(fresh.fundingSats),
            leafIds = fresh.leafIds,
            expectedSats = fresh.incomingSats,
            skippedLeafCount = fresh.prepared.skipped.size,
            leafTotalSats = fresh.leafTotalSats,
            leafSats = fresh.leafSats,
            outsideSats = fresh.outsideSats,
            transferId = freshTransfer,
        )
        runCatching { saveRecord(requoted) }.onFailure {
            Logger.warn("Failed to save the requoted Spark exit", it, context = TAG)
            transferRepo.markSettled(freshTransfer)
            return null
        }
        current.transferId?.let { transferRepo.markSettled(it) }
        return requoted
    }

    /** The exit created at [createdAt] is still the one on record and running: no cancel or wipe ended it. */
    private fun isStarting(createdAt: Long): Boolean =
        _state.value.record?.let { it.createdAt == createdAt && it.isActive } == true

    private suspend fun requote(pending: SparkExitPending): SparkExitQuote? {
        val recovering = sparkService.exitRecovering() ?: return null
        val lost = reportedLostLeafIds() + _state.value.record?.lostLeaves?.map { it.leafId }.orEmpty()
        val request = quoteRequest(pending.feeRate, pending.destination)
        val fresh = runSuspendCatching { recovering.prepareAll(request, lost) }
            .onFailure { Logger.warn("Failed to quote the Spark exit again at its start", it, context = TAG) }
            .getOrNull()
            ?: return null
        if (fresh.leafIds.toSet() == pending.quote.leafIds.toSet() || fresh.prepared.leaves.isEmpty()) return null
        Logger.warn("Quoting the Spark exit again: its leaves changed since the quote", context = TAG)
        return fresh.copy(sparkBalanceSats = sparkRepo.state.value.balanceSats)
    }

    private suspend fun payFunding(
        createdAt: Long,
        address: String,
        sats: ULong,
        feeRates: FeeRates?,
        approvedFeeSats: ULong?,
        isDue: suspend (SparkExitState) -> Boolean = { true },
    ) {
        // Under the tick lock from the check to the saved txid: a cancel either ends the exit before anything is paid
        // or finds the payment and refuses. After the tick in flight, so its save cannot drop the txid.
        tickMutex.withLock {
            if (!isStarting(createdAt)) {
                Logger.info("Spark exit ended before savings paid its funding; nothing is paid", context = TAG)
                return@withLock
            }
            if (!isDue(_state.value)) throw SparkExitError("No refused savings payment to pay again")
            markSavingsSend(address, lightningRepo.currentOnchainSendAttempt()?.attemptId)
            val txid = runSuspendCatching { sendFunding(address, sats, feeRates, approvedFeeSats) }
                .onFailure {
                    // Only a send with no answer may still land; any other failure sent nothing, or a node refused it.
                    if (it !is OnchainSendPendingError) clearSavingsSend()
                    // Refused before it went out for a higher fee: progress offers it again at that fee.
                    val changed = (it as? OnchainSendNotDispatchedError)?.cause as? OnchainSendChangedError
                    changed?.preparedFeeSats?.let { fee -> noteSavingsRefusal(sats, fee) }
                    // Refused by a node, or with no answer, it went out: its own retry or the exit's wait takes over.
                    if (it is OnchainSendPendingError || it is SparkExitError) noteSavingsRefusal(null)
                }
                .getOrElse {
                    pendingFundingTxid(it, address)?.let { pending -> keepFundingPayment(pending) }
                    throw it
                }
            keepFundingPayment(txid)
        }
    }

    /**
     * Keeps [txid] as the exit's savings payment: progress shows it paid, with no ask, until it lands or the
     * own-payment wait forgets it. Kept even when the save fails, so progress never offers to pay it again; a later
     * tick saves it.
     */
    private fun keepFundingPayment(txid: String) {
        val record = _state.value.record ?: return
        val paid = record.withFundingPayment(txid).copy(savingsRefusal = null, savingsSendStarted = null)
        runCatching { saveRecord(paid) }
            .onFailure { Logger.error("Failed to save the Spark exit funding payment", it, context = TAG) }
        _state.update {
            it.copy(record = paid, fundingState = SparkExitMath.fundingState(paid, utxos = null))
        }
    }

    /**
     * Saves the replacement of a payment from savings to the exit beside its earlier transactions, before it goes out.
     * Null when the payment is not the exit's funding, which is read without the tick lock first, so no other payment
     * waits for a tick. Throws when the exit cannot be read, the tick does not end in time or the save fails.
     */
    suspend fun handOnFunding(replacement: OnchainReplacement): OnchainHandedOn? =
        withContext(bgDispatcher + NonCancellable) {
            val stored = checkNotNull(SparkExitFundingRelease.storedExit(replacement.walletIndex)) {
                "The Spark exit could not be read"
            }
            if (stored.record?.isFundedBy(replacement) != true) return@withContext null
            // The load can wait for the tick lock too. It goes on by itself, so a wait cut short here loses none of it
            val previous = withTickLockInTime(
                before = { scope.async { load(replacement.walletIndex) }.await().getOrThrow() },
            ) { saveReplacement(replacement) } ?: return@withContext null
            object : OnchainHandedOn {
                override suspend fun onNotSent() = settle(isKept = false)

                override suspend fun onRefused() = settle(isKept = true)

                private suspend fun settle(isKept: Boolean) {
                    withContext(bgDispatcher + NonCancellable) {
                        // Left in place it is one more transaction to look for, and the next ticks show a known one
                        runSuspendCatching {
                            withTickLockInTime { undoReplacement(replacement, previous, isKept) }
                        }.onFailure { Logger.warn("Failed to take back a Spark exit payment", it, context = TAG) }
                    }
                }
            }
        }

    /** The save of the exit's own retry, which already holds the tick lock. Nothing else may use it. */
    private inner class HeldLockFollower : OnchainTxidFollower {
        override suspend fun handOn(replacement: OnchainReplacement): OnchainHandedOn {
            val previous = checkNotNull(saveReplacement(replacement)) { "The Spark exit is not paid by this payment" }
            return object : OnchainHandedOn {
                override suspend fun onNotSent() = undoReplacement(replacement, previous, isKept = false)

                override suspend fun onRefused() = undoReplacement(replacement, previous, isKept = true)
            }
        }
    }

    private fun SparkExitRecord.isFundedBy(replacement: OnchainReplacement): Boolean =
        replacement.earlierTxids.any(::isFundingPayment) || funding.firstOrNull()?.address == replacement.address

    /** Under the tick lock, in one write. Gives the record from before, or null when it is not the exit's payment. */
    private fun saveReplacement(replacement: OnchainReplacement): SparkExitRecord? {
        val record = _state.value.record?.takeIf { it.isFundedBy(replacement) } ?: return null
        val replaced = record.withFundingReplacement(replacement.earlierTxids, replacement.txid)
        saveRecord(replaced)
        _state.update { it.copy(record = replaced) }
        return record
    }

    /** Under the tick lock. The exit shows the payment as before; [isKept] still looks for the replacement too. */
    private fun undoReplacement(replacement: OnchainReplacement, previous: SparkExitRecord, isKept: Boolean) {
        val record = _state.value.record?.takeIf { it.createdAt == previous.createdAt } ?: return
        val isShown = record.fundingPaymentTxid == replacement.txid
        val versions = record.fundingPaymentTxids
        val undone = record.copy(
            fundingPaymentTxid = if (isShown) previous.fundingPaymentTxid else record.fundingPaymentTxid,
            fundingPaymentTxids = if (isKept) {
                versions
            } else {
                (versions - replacement.txid).takeIf { it.size > 1 }.orEmpty()
            },
        )
        // Kept in memory even when the save fails; a later tick saves it.
        runCatching { saveRecord(undone) }
            .onFailure { Logger.warn("Failed to save a Spark exit payment taken back", it, context = TAG) }
        _state.update { it.copy(record = undone) }
    }

    /**
     * Runs [block] under the tick lock, or throws when [before] and the wait for the lock do not end in time. The
     * exit's own payments wait for the send journal while they hold it, so a payment that holds the journal must not
     * wait for it without an end.
     */
    private suspend fun <T> withTickLockInTime(before: suspend () -> Unit = {}, block: () -> T): T {
        var isLocked = false
        withTimeoutOrNull(HAND_ON_LOCK_TIMEOUT) {
            before()
            while (!isLocked) {
                isLocked = tickMutex.tryLock()
                if (!isLocked) delay(HAND_ON_LOCK_RETRY)
            }
        }
        if (!isLocked) throw SparkExitError("The Spark exit is busy")
        return try {
            block()
        } finally {
            tickMutex.unlock()
        }
    }

    private fun markSavingsSend(address: String, earlierAttemptId: String?) {
        val record = requireNotNull(_state.value.record) { "No running Spark exit" }
        // Its height comes from the next tick's tip: the one in memory may be an earlier exit's or stale.
        val started = SparkExitRecord.SavingsSendStarted(address, atHeight = null, earlierAttemptId)
        val marked = record.copy(savingsSendStarted = started)
        saveRecord(marked)
        _state.update { it.copy(record = marked, fundingState = SparkExitMath.fundingState(marked, lastRead(marked))) }
    }

    private fun lastRead(record: SparkExitRecord): List<EsploraUtxo>? =
        lastFundingRead?.takeIf { it.first == record.funding.firstOrNull()?.address }?.second

    private fun clearSavingsSend() {
        val record = _state.value.record?.takeIf { it.savingsSendStarted != null } ?: return
        val cleared = record.copy(savingsSendStarted = null)
        // Kept in memory even when the save fails; a later tick saves it.
        runCatching { saveRecord(cleared) }
            .onFailure { Logger.warn("Failed to clear the started Spark exit savings payment", it, context = TAG) }
        // The hold ends: the ask the last read of the address found shows again, reduced by a partial payment, or the
        // full ask until the next read when there was none.
        val isHeld = _state.value.fundingState == SparkExitFundingState.Paid && !cleared.isAwaitingOwnPayment
        val asked = lastRead(cleared)?.let { SparkExitMath.fundingState(cleared, it) }
        _state.update { it.copy(record = cleared, fundingState = if (isHeld) asked else it.fundingState) }
    }

    /**
     * The transaction of a savings payment to [address] with no answer yet: it may still go out, so it is kept like
     * one of unknown result. From the error, or else from the send journal. A retry the journal rolled back to refused
     * never went out, whatever txid its error names.
     */
    private suspend fun pendingFundingTxid(error: Throwable, address: String): String? {
        if (error !is OnchainSendPendingError) return null
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
            ?.takeIf { it.address == address }
        if (attempt?.evidence == OnchainSendEvidence.Rejected) return null
        val isPending = attempt?.evidence == OnchainSendEvidence.Pending ||
            attempt?.evidence == OnchainSendEvidence.Unknown
        return error.txid ?: attempt?.takeIf { isPending }?.txid
    }

    private fun noteSavingsRefusal(sats: ULong, feeSats: ULong) =
        noteSavingsRefusal(SparkExitRecord.SavingsRefusal(sats, feeSats))

    private fun noteSavingsRefusal(refusal: SparkExitRecord.SavingsRefusal?) {
        val record = _state.value.record?.takeIf { it.savingsRefusal != refusal } ?: return
        val refused = record.copy(savingsRefusal = refusal)
        runCatching { saveRecord(refused) }
            .onFailure { Logger.warn("Failed to save the refused Spark exit savings payment", it, context = TAG) }
            .onSuccess { _state.update { it.copy(record = refused) } }
    }

    /**
     * Prices the start's refused savings payment again at the fast rate, at least at the fee it was refused for. Fails
     * when nothing is refused or the rates cannot be read; [paySavingsRefusal] sends at the rates it priced.
     */
    suspend fun priceSavingsRefusal(): Result<SparkExitSavingsRetry> = withContext(bgDispatcher) {
        runSuspendCatching {
            val record = requireNotNull(_state.value.record) { "No running Spark exit" }
            val refusal = requireNotNull(savingsRefusal(_state.value)) { "No refused savings payment to pay again" }
            val address = requireNotNull(record.funding.firstOrNull()?.address) { "No Spark exit funding address" }
            val feeRates = lightningRepo.getFeeRates().getOrThrow()
            val estimateSats = lightningRepo.calculateTotalFee(
                amountSats = refusal.sats,
                address = address,
                speed = TransactionSpeed.Fast,
                feeRates = feeRates,
                allowFallback = false,
            ).getOrThrow()
            val feeSats = maxOf(estimateSats, refusal.feeSats)
            val limit = savingsLimit(address, feeRates)
            SparkExitSavingsRetry(
                sats = refusal.sats,
                feeSats = feeSats,
                feeRates = feeRates,
                canPay = SparkExitMath.canFundFromSavings(limit, refusal.sats, feeSats, sharesNodeChain()),
            )
        }
    }

    /**
     * Pays the start's refused savings payment at [retry]'s fee, the one progress showed, which it never exceeds: a
     * higher one is refused again and noted for the next price.
     */
    suspend fun paySavingsRefusal(retry: SparkExitSavingsRetry): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            require(sharesNodeChain()) { "Spark does not read the node's chain" }
            if (!paymentMutex.tryLock()) throw SparkExitError("A Spark exit payment is already running")
            try {
                // Never cut short between the payment and its saved txid.
                withContext(NonCancellable) {
                    val record = requireNotNull(_state.value.record) { "No running Spark exit" }
                    val address = requireNotNull(record.funding.firstOrNull()?.address) {
                        "No Spark exit funding address"
                    }
                    // Checked again under the tick lock, over the address read now: funding may have reached it since
                    // the last tick, or a tick adopted it.
                    var isKept = false
                    runSuspendCatching {
                        payFunding(record.createdAt, address, retry.sats, retry.feeRates, retry.feeSats) { exit ->
                            val loaded = exit.record ?: return@payFunding false
                            // A lost accepted payment is kept: it was paid, so nothing is due.
                            val current = keepAcceptedSavingsSend(loaded)
                            isKept = current.fundingPaymentTxid != loaded.fundingPaymentTxid
                            if (isKept) return@payFunding false
                            val held = requireNotNull(chain) { "No chain host for this network" }.utxos(address)
                            // Progress shows what the read found, so it stops offering savings once funding arrived.
                            noteFundingSeen(current, held)
                            savingsRefusal(_state.value)?.let {
                                it.sats == retry.sats && it.feeSats <= retry.feeSats
                            } == true
                        }
                    }
                        // A payment that went out and failed shows as such, with its own retry.
                        .also { _state.value.record?.let { current -> noteSavingsSend(current) } }
                        .recover { if (isKept) Unit else throw it }
                        .getOrThrow()
                }
            } finally {
                paymentMutex.unlock()
            }
        }.onFailure {
            Logger.error("Failed to pay the refused Spark exit funding from savings", it, context = TAG)
        }
    }

    /** Reads the savings send attempt itself: the flags a tick sets are not read yet after a relaunch. */
    private suspend fun savingsRefusal(exit: SparkExitState): SparkExitRecord.SavingsRefusal? {
        val record = exit.record ?: return null
        val attempt = savingsSend(record)
        // An accepted send counts too: its txid may not be on the record yet, after a stop or a failed save.
        val hasSavingsSend = exit.isSavingsSendUnresolved || exit.isSavingsPaymentRefused ||
            attempt?.isUnresolved == true || attempt?.hasPositiveEvidence == true ||
            SparkExitMath.isSavingsPaymentRefused(record, attempt)
        return SparkExitMath.savingsRefusal(record, exit.fundingState, hasSavingsSend, exit.fundingSeenSats)
    }

    private suspend fun savingsSend(record: SparkExitRecord): OnchainSendAttempt? {
        val address = record.funding.firstOrNull()?.address ?: return null
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
        return attempt?.takeIf { it.address == address }
    }

    /**
     * A savings payment that went out, whose txid a stop or failed save lost, is the exit's payment: kept on the record
     * before a later send can take its place in the journal. Only while a refusal or a started payment is on record,
     * so a payment the exit forgot since (dropped, or short) is never kept again.
     */
    private suspend fun keepAcceptedSavingsSend(record: SparkExitRecord): SparkExitRecord {
        if (!canKeepAcceptedSavingsSend(record)) return record
        // The journal's attempt to any address: one elsewhere says the journal moved on, not that nothing went out.
        val journalWallet = lightningRepo.currentWalletIndex
        val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrElse { return record }
        if (attempt == null && journalWallet == walletIndex && isStartedSendNeverSent(record)) {
            Logger.info("Forgetting the started Spark exit savings payment the journal never sent", context = TAG)
            clearSavingsSend()
            return _state.value.record ?: record
        }
        return keepAcceptedSavingsSend(record, attempt)
    }

    /**
     * Whether the started savings payment of [record] never went out, once the send journal holds no attempt: the
     * journal is the exit wallet's, which saves a send before it goes out, and no transaction ever reached the started
     * payment's address. The address read covers a payment the journal no longer holds: one a later send replaced
     * before that send was dropped, or one from a journal a restore did not bring back. Called under the tick lock,
     * so it never runs between marking a payment and its admission to the journal.
     */
    private suspend fun isStartedSendNeverSent(record: SparkExitRecord): Boolean {
        val address = record.savingsSendStarted?.address ?: return false
        if (lightningRepo.currentWalletIndex != walletIndex) return false
        val chain = chain ?: return false
        return runSuspendCatching { !chain.isAddressUsed(address) }.getOrDefault(false)
    }

    private fun canKeepAcceptedSavingsSend(record: SparkExitRecord): Boolean =
        record.isActive && record.phase is SparkExitRecord.Phase.AwaitingFunding &&
            record.fundingPaymentTxid == null && (record.savingsRefusal != null || record.savingsSendStarted != null)

    private fun keepAcceptedSavingsSend(record: SparkExitRecord, attempt: OnchainSendAttempt?): SparkExitRecord {
        if (!canKeepAcceptedSavingsSend(record)) return record
        val address = record.funding.firstOrNull()?.address ?: return record
        val started = record.savingsSendStarted
        // The journal's attempt from before the started payment is never it.
        val own = attempt?.takeIf { it.address == address && it.attemptId != started?.earlierAttemptId }
        val isNoAnswer = own?.evidence == OnchainSendEvidence.Pending || own?.evidence == OnchainSendEvidence.Unknown
        val txid = own?.takeIf { it.hasPositiveEvidence || (started != null && isNoAnswer) }?.txid
        if (txid == null) {
            // Only the earlier attempt: nothing was admitted, so nothing went out. One a node refused is paid again by
            // its own retry. No attempt at all proves nothing here: the journal may be another wallet's, which only
            // the journal's wallet and an unused address rule out.
            val isNotSent = (attempt != null && attempt.attemptId == started?.earlierAttemptId) ||
                own?.evidence == OnchainSendEvidence.Rejected
            if (started != null && isNotSent) {
                Logger.info("Forgetting the started Spark exit savings payment that never went out", context = TAG)
                clearSavingsSend()
                return _state.value.record ?: record
            }
            return record
        }
        Logger.warn("Keeping a Spark exit funding the record lost", context = TAG)
        // Any of its transactions can be the one that lands
        val versions = own.candidateTxids.takeIf { it.size > 1 }.orEmpty()
        val paid = record.copy(
            fundingPaymentTxid = txid,
            fundingPaymentTxids = versions,
            savingsRefusal = null,
            savingsSendStarted = null,
        )
        // Kept as paid even when the save fails, as after the payment; a later tick saves it.
        runCatching { saveRecord(paid) }
            .onFailure { Logger.error("Failed to save the Spark exit funding payment", it, context = TAG) }
        _state.update { it.copy(record = paid, fundingState = SparkExitMath.fundingState(paid, utxos = null)) }
        return paid
    }

    private suspend fun noteSavingsSend(record: SparkExitRecord) {
        val attempt = savingsSend(record)
        _state.update {
            it.copy(
                isSavingsSendUnresolved = attempt?.isUnresolved == true,
                isSavingsPaymentRefused = SparkExitMath.isSavingsPaymentRefused(record, attempt),
            )
        }
    }

    /**
     * Refuses paying [attempt] to a Spark exit again once the stored exit of its wallet no longer asks for it, read
     * right before dispatch; an exit that cannot be read refuses a send that may fund one.
     */
    suspend fun authorizePayAgain(attempt: OnchainSendAttempt) {
        if (!attempt.mayFundSparkExit) return
        val exit = withContext(bgDispatcher) { SparkExitFundingRelease.storedExit(attempt) }
        checkNotNull(exit) { "The Spark exit could not be read" }
        authorizePayAgain(attempt, exit)
    }

    /** Funding from another wallet may have reached the address while the payment was prepared. */
    private suspend fun authorizePayAgain(attempt: OnchainSendAttempt, exit: SparkExitFundingRelease.Exit) {
        check(!attempt.releaseApproved) { "Its release was approved" }
        if (!SparkExitFundingRelease.isExitFunding(attempt, exit)) return
        val utxos = runSuspendCatching { chain?.utxos(attempt.address) }.getOrNull()
        check(SparkExitFundingRelease.mayPayAgain(attempt, exit, utxos)) {
            "The Spark exit no longer asks for this funding"
        }
    }

    /**
     * Pays the exit's fee funding from savings again after a node refused the payment: the same attempt, re-signed at
     * the rate the user approved over the inputs it already spends. Every version spends those inputs, so at most one
     * ever confirms, and it never needs the refused one to be known gone from the mempool first.
     */
    suspend fun retrySavingsPayment(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            if (!paymentMutex.tryLock()) throw SparkExitError("A Spark exit payment is already running")
            try {
                // Under the tick lock from the check to the saved txid, as the start's payment: a cancel either ends
                // the exit before savings pays again or finds the payment and refuses. Never cut short between the two.
                withContext(NonCancellable) {
                    tickMutex.withLock {
                        val record = requireNotNull(_state.value.record?.takeIf { it.isActive }) {
                            "No running Spark exit"
                        }
                        val refused = savingsSend(record)?.takeIf { SparkExitMath.isSavingsPaymentRefused(record, it) }
                            ?: throw SparkExitError("No refused savings payment to pay again")
                        // Funding another wallet sent since is not paid again; an address that can't be read pays
                        // nothing either.
                        val held = requireNotNull(chain) { "No chain host for this network" }.utxos(refused.address)
                        noteFundingSeen(record, held)
                        if (SparkExitMath.newFunding(held, record).isNotEmpty()) {
                            throw SparkExitError("Funding already reached the Spark exit's address")
                        }
                        // The retried attempt is the journal's current one, and this payment.
                        markSavingsSend(refused.address, earlierAttemptId = null)
                        val outcome = lightningRepo.retryOriginalOnchainSend(
                            attemptId = refused.attemptId,
                            walletId = refused.walletId,
                            feeRateSatsPerVByte = refused.feeRateSatsPerVByte,
                            follower = HeldLockFollower(),
                        ) {
                            check(it.attemptId == refused.attemptId && it.address == refused.address)
                            authorizePayAgain(it, SparkExitFundingRelease.Exit(record, _state.value.earlierAddresses))
                        }
                            .getOrElse {
                                pendingFundingTxid(it, refused.address)?.let { pending -> keepFundingPayment(pending) }
                                _state.value.record?.let { current -> noteSavingsSend(current) }
                                // Only a send with no answer may still land; one the journal rolled back to refused
                                // never went out.
                                if (it !is OnchainSendPendingError || _state.value.isSavingsPaymentRefused) {
                                    clearSavingsSend()
                                }
                                throw it
                            }
                        val txid = runSuspendCatching { fundingTxid(outcome, refused.amountSats) }
                            // A node refused it again: its own retry pays it.
                            .onFailure { clearSavingsSend() }
                            .getOrThrow()
                        keepFundingPayment(txid)
                        _state.value.record?.let { current -> noteSavingsSend(current) }
                        Unit
                    }
                }
            } finally {
                paymentMutex.unlock()
            }
        }.onFailure {
            Logger.error("Failed to pay the Spark exit funding from savings again", it, context = TAG)
        }
    }

    /** Savings never pays more fee than [approvedFeeSats], the one confirmed: a higher one asks again. */
    private suspend fun sendFunding(
        address: String,
        sats: ULong,
        feeRates: FeeRates?,
        approvedFeeSats: ULong?,
    ): String {
        val outcome = lightningRepo.sendOnChain(
            address = address,
            sats = sats,
            speed = TransactionSpeed.Fast,
            feeRates = feeRates,
            approvedMiningFeeSats = approvedFeeSats,
        ).getOrThrow()
        return fundingTxid(outcome, sats)
    }

    private suspend fun fundingTxid(outcome: OnchainSendOutcome, sats: ULong): String {
        if (outcome is OnchainSendOutcome.Rejected) {
            throw SparkExitError("Spark exit funding was not accepted: '$outcome'")
        }
        // A send no host confirmed may still go out: it counts as paid, so the exit keeps watching its address and
        // cannot be cancelled. The own-payment wait forgets it if no host ever sees it.
        if (outcome is OnchainSendOutcome.Unknown) {
            Logger.warn("Spark exit funding went out with an unknown result", context = TAG)
            return outcome.txid
        }
        runSuspendCatching { lightningRepo.completeAcceptedOrdinaryFollowup(outcome.txid) }
            .onFailure { Logger.warn("Failed to finish the Spark exit funding locally", it, context = TAG) }
        Logger.info("Funded the Spark exit with '$sats' sats", context = TAG)
        return outcome.txid
    }

    /**
     * Whether the exit can stop at no cost: nothing was built and its funding address received nothing, so Spark
     * comes back as it was.
     */
    val canCancel: Boolean
        get() {
            val exit = _state.value
            val record = exit.record ?: return false
            return record.phase is SparkExitRecord.Phase.AwaitingFunding &&
                record.recovery == null &&
                record.fundedSats == 0uL &&
                record.fundingPaymentTxid == null &&
                !record.isSavingsSendUnsaved &&
                !exit.isSavingsSendUnresolved &&
                exit.fundingSeenSats == 0uL
        }

    /** The user opened the result of an exit that failed or lost leaves: Emergency exit may start a new one now. */
    suspend fun markResultSeen(): Result<Unit> = withContext(bgDispatcher) {
        runSuspendCatching {
            tickMutex.withLock {
                val record = _state.value.record?.takeIf { it.hasUnseenResult }
                    ?: return@withLock
                val seen = record.copy(isResultSeen = true)
                saveRecord(seen)
                _state.update { it.copy(record = seen) }
            }
        }
    }

    /**
     * Stops an exit that nothing was paid into. The funding address is read again first: anything that reached it
     * keeps the record, as an ended exit whose leftover sweep sends it to savings; an address that cannot be read
     * refuses the cancel. Under the tick lock, so a tick in flight cannot save the record back.
     */
    suspend fun cancel(): Result<SparkExitCancel> = withContext(bgDispatcher) {
        runSuspendCatching {
            // Runs to its end once begun, so a cancel that settled the transfer always releases Spark.
            withContext(NonCancellable) {
                tickMutex.withLock {
                    // A savings send to the address still unresolved may be retried later: the exit keeps watching it.
                    val attempt = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }
                        .getOrElse { throw SparkExitCancelUnreadable() }
                    // A refused start's accepted savings payment the record lost is kept first, so it stops the cancel.
                    val record = _state.value.record?.let { keepAcceptedSavingsSend(it, attempt) }
                        ?: throw SparkExitError("No Spark exit to cancel")
                    val address = requireNotNull(record.funding.firstOrNull()?.address) {
                        "No Spark exit funding address"
                    }
                    val isSending = attempt?.address == address && attempt.isUnresolved
                    _state.update { it.copy(isSavingsSendUnresolved = isSending) }
                    if (!canCancel) throw SparkExitError("The Spark exit can no longer be cancelled")
                    val chain = requireNotNull(chain) { "No chain host for this network" }
                    val utxos = runSuspendCatching { chain.utxos(address) }
                        .getOrElse { throw SparkExitCancelUnreadable() }
                    record.transferId?.let { transferRepo.markSettled(it) }
                    val outcome = if (utxos.isEmpty()) {
                        // Its address stays listed, and is read for a late payment in the foreground for four weeks.
                        keepEarlierAddress(SparkExitEarlierAddress.cancelledFunding(record, Env.network, clock.nowMs()))
                        store.delete()
                        giveFundingIndexBack(record.fundingIndex)
                        _state.update { it.copy(record = null) }
                        work.cancelAll()
                        SparkExitCancel.Cancelled
                    } else {
                        val leftover = utxos.map { SparkExitRecord.Leftover(it.txid, it.vout, it.value) }
                        val ended = record.copy(
                            phase = SparkExitRecord.Phase.Failed(CANCELLED_REASON),
                            leftover = leftover,
                            isResultSeen = true,
                            isCancelled = true,
                        ).withAddressWatch(clock.nowMs())
                        saveRecord(ended)
                        _state.update { it.copy(record = ended) }
                        work.schedulePeriodic()
                        SparkExitCancel.Sweeping
                    }
                    // Nothing was paid from Spark: the balance it showed before the exit shows again.
                    sparkRepo.releaseExitHold()
                    sparkRepo.setExiting(false, reconnect = true)
                    Logger.info("Cancelled the Spark exit with outcome '$outcome'", context = TAG)
                    outcome
                }
            }
        }
    }

    // endregion

    // region keys

    private val fundingIndexKey get() = SparkExitMath.walletKey(Env.network, walletIndex)

    /** A payment landing late at a forgotten exit's funding address is seen by the next exit, which uses it. */
    private suspend fun giveFundingIndexBack(index: UInt) = cacheStore.update {
        val indexes = it.sparkExitNextFundingIndexes
        val back = SparkExitMath.fundingIndexAfterForget(indexes[fundingIndexKey], index) ?: return@update it
        it.copy(sparkExitNextFundingIndexes = indexes + (fundingIndexKey to back))
    }

    /**
     * While a restore is pending, as after a restore from the phrase or from a backup, the funding addresses are
     * scanned first: a restored index can predate the last exit's funding. A scan the chain fails throws and keeps
     * nothing, so no quote reuses that funding address.
     */
    private suspend fun nextFundingIndex(): UInt {
        val scanned = chain?.let { recoverFunding(it) }?.toInt()
        val kept = cacheStore.data.first().sparkExitNextFundingIndexes[fundingIndexKey]
        val stored = runSuspendCatching { store.load() }.getOrNull()
        return SparkExitMath.nextFundingIndex(listOfNotNull(kept, scanned).maxOrNull(), stored)
    }

    /**
     * Finds earlier exits' funding after a restore. Scans for the next index and keeps it: from 0 with no index kept
     * and no record, else from the index a restore brought back, reading each funding address below it once too. Each
     * funding address that still holds coins and nothing watches is listed as kept change, so it is watched for good.
     * Throws when a read or that listing fails, keeping no index and the restore pending, so it runs again on the next
     * start.
     *
     * @return the index the scan found, or null when no restore was pending.
     */
    private suspend fun recoverFunding(chain: SparkExitChain): UInt? {
        val cache = cacheStore.data.first()
        val kept = cache.sparkExitNextFundingIndexes[fundingIndexKey]
        val stored = runSuspendCatching { store.load() }.getOrNull()
        val isPending = if (kept == null) stored == null else fundingIndexKey in cache.sparkExitFundingRecoveryPending
        if (!isPending) return null
        val addresses = mutableMapOf<UInt, String>()
        suspend fun address(index: UInt) = addresses.getOrPut(index) { fundingAddress(index).address }
        val used = mutableListOf<UInt>()
        // A restored index can predate the last exit's funding, when its backup didn't land, so the scan goes on from
        // it.
        val scanned = SparkExitMath.scanNextFundingIndex(from = kept?.toUInt() ?: 0u) { index ->
            chain.isAddressUsed(address(index)).also { if (it) used += index }
        }
        val candidates = if (kept == null) used else (0u until kept.toUInt()).toList() + used
        // A forgotten exit's funding address is no longer watched once the scan moves the index past it, so one that
        // holds coins is listed again, as kept change.
        val listed = runCatching { earlierAddressStore.load() }.getOrDefault(emptyList())
            .filter { it.kind != SparkExitEarlierAddress.Kind.CANCELLED_FUNDING }
            .map { it.address }
        val watched = listed + stored?.funding?.map { it.address }.orEmpty()
        for (index in candidates.filter { address(it) !in watched }) {
            val address = address(index)
            val sats = chain.utxos(address).fold(0uL) { sum, utxo -> sum.safe() + utxo.value.safe() }
            if (sats == 0uL) continue
            val path = SparkExitFundingKey.path(index.toInt(), Env.network)
            // A failed write throws here, so the restore stays pending and the address is looked for again.
            val listedNow = earlierAddressStore.add(
                SparkExitEarlierAddress(address, path, SparkExitEarlierAddress.Kind.KEPT_CHANGE, sats, clock.nowMs())
            )
            _state.update { it.copy(earlierAddresses = listedNow) }
        }
        cacheStore.update {
            val indexes = it.sparkExitNextFundingIndexes
            val next = maxOf(indexes[fundingIndexKey] ?: 0, scanned.toInt())
            it.copy(
                sparkExitNextFundingIndexes = indexes + (fundingIndexKey to next),
                sparkExitFundingRecoveryPending = it.sparkExitFundingRecoveryPending - fundingIndexKey,
            )
        }
        return scanned
    }

    private suspend fun fundingAddress(index: UInt): GetAddressResponse {
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name) ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
        val path = SparkExitFundingKey.path(index = index.toInt(), network = Env.network)
        return coreService.onchain.deriveBitcoinAddress(mnemonic, path, Env.network, passphrase)
    }

    private suspend fun fundingKey(index: UInt): SparkExitFundingKey.Derived {
        val mnemonic = keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name) ?: throw ServiceError.MnemonicNotFound()
        val passphrase = keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)
        val path = SparkExitFundingKey.path(index = index.toInt(), network = Env.network)
        val address = fundingAddress(index)
        val wif = coreService.onchain.derivePrivateKey(mnemonic, path, Env.network, passphrase)
        return SparkExitFundingKey.Derived(address.address, address.publicKey, SparkExitFundingKey.secretKey(wif))
    }

    private suspend fun signer(index: UInt): CpfpSigner = singleKeyCpfpSigner(fundingKey(index).secretKey)

    // endregion
}

class SparkExitError(message: String) : AppError(message)

/** The funding address could not be read, so a cancel could not tell whether money reached it. */
class SparkExitCancelUnreadable : AppError("Could not read the Spark exit funding address")

/** The exit was cancelled while it started, before anything was paid: nothing more of the start ran. */
class SparkExitStartCancelled : AppError("The Spark exit was cancelled while it started")

/** A higher fee rate would leave [sats] of the exit's leaves on Spark, so it is not offered. */
class SparkExitFeeBumpLeavesBehind(val sats: ULong) : AppError("A higher fee would leave part of the exit on Spark")

/** The record's failed reason for an exit the user cancelled after funding reached its address. */
const val CANCELLED_REASON = "Cancelled"

/** What cancelling did: the exit is gone, or funding had reached its address and is being sent to savings. */
enum class SparkExitCancel { Cancelled, Sweeping }

/** A quote the user is looking at, with what the exit is built from once it starts. */
data class SparkExitPending(
    val quote: SparkExitQuote,
    val destination: String,
    val feeRate: ULong,
    /** The funding key index this exit takes. */
    val fundingIndex: UInt,
    /** The rates the fee of paying the funding from savings was priced at, which that payment sends at. */
    val savingsFeeRates: FeeRates? = null,
    /** The fee of paying the funding from savings the user confirmed, which that payment never exceeds. */
    val savingsFeeSats: ULong? = null,
)

data class SparkExitSavingsFunding(
    val feeSats: ULong,
    val canPay: Boolean,
)

/** The start's refused savings payment priced again: [sats] at a fee of [feeSats], sent at [feeRates]. */
data class SparkExitSavingsRetry(
    val sats: ULong,
    val feeSats: ULong,
    val feeRates: FeeRates,
    val canPay: Boolean,
) {
    /** What leaves savings: the funding and the fee of the payment that sends it. */
    val totalSats: ULong get() = sats.safe() + feeSats.safe()
}

data class SparkExitState(
    val record: SparkExitRecord? = null,
    val pending: SparkExitPending? = null,
    val tipHeight: UInt? = null,
    /** Confirmed or not, what reached the funding address. */
    val fundingSeenSats: ULong = 0uL,
    /** A savings send to the funding address is unresolved and may be retried: cancel stays off. */
    val isSavingsSendUnresolved: Boolean = false,
    /** A node refused the savings payment of the exit's fee funding: progress says so and offers to pay again. */
    val isSavingsPaymentRefused: Boolean = false,
    /** How many payments make up [fundingSeenSats] before the exit starts: each adds its own input fee. */
    val fundingSeenCount: Int = 0,
    /** What progress shows while the exit needs fee funding. */
    val fundingState: SparkExitFundingState? = null,
    val fundingAddress: String? = null,
    val lastError: String? = null,
    /** Spark's balance as last seen while the SDK drove the exit. */
    val sparkBalanceSats: ULong? = null,
    /** The quote waits for Spark to finish moving leaves, so value in flight is not left out of the exit. */
    val isSettling: Boolean = false,
    /** What the network asks now, for the fee bump and its hint. */
    val networkFees: SparkExitNetworkFees? = null,
    /** Funding addresses of earlier exits that hold, or may still receive, coins. */
    val earlierAddresses: List<SparkExitEarlierAddress> = emptyList(),
) {
    val isExiting: Boolean get() = record?.isActive == true

    /** Emergency exit opens progress rather than a new exit. */
    val showsResult: Boolean get() = record?.showsResult == true

    /**
     * What stays on Spark while the exit runs: Spark's balance beyond the quote's leaves, or, once published leaves
     * left the balance, what the start saw beyond them and the leaves the exit left behind, whichever is more.
     */
    val outsideExitSats: ULong?
        get() {
            val active = record?.takeIf { it.isActive } ?: return null
            // A leaf the exit left behind stays on Spark, so it counts here, not in the transfer.
            val exitLeafSats = active.leafTotalSats?.let { it.safe() - active.leftBehindLeafSats.safe() }
            val live = SparkExitMath.outsideExitSats(exitLeafSats, sparkBalanceSats) ?: 0uL
            val floor = (active.outsideSats ?: 0uL).safe() + active.leftBehindLeafSats.safe()
            return maxOf(live, floor).takeIf { it > 0uL }
        }

    /**
     * What the exit still brings to savings: what it expects less what reached savings already, and less the first
     * fee funding nobody paid yet, which the expected amount counts as returned. Null without an exit.
     */
    val inTransferSats: ULong?
        get() {
            val exit = record ?: return null
            // Reached only once its sweep or cooperative step confirmed: the plan lists the sweep from the first build.
            // A leaf an older state claimed never reaches savings, so it leaves the transfer too.
            val confirmed = exit.recovery?.let { SparkExitMath.confirmedReceived(it, exit.destination) }.orEmpty()
            val received = (exit.earlierReceivedSats + confirmed).values
                .fold(0uL) { sum, sats -> sum.safe() + sats.safe() }
            val unpaid = (exit.phase as? SparkExitRecord.Phase.AwaitingFunding)
                ?.takeIf { exit.fundingPaymentTxid == null }
                ?.let { it.requiredSats.safe() - maxOf(exit.fundedSats, fundingSeenSats).safe() }
                ?: 0uL
            // A leaf the exit left behind stays on Spark.
            val notComing = exit.lostSats.safe() + exit.leftBehindLeafSats.safe()
            return ((exit.expectedSats.safe() - received.safe()).safe() - unpaid.safe()).safe() - notComing.safe()
        }
}
