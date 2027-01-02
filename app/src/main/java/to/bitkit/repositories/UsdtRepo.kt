package to.bitkit.repositories

import androidx.compose.runtime.Stable
import com.synonym.bitkitcore.UsdtDeposit
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtException
import com.synonym.bitkitcore.UsdtPaymentRequest
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.UsdtTransfer
import com.synonym.bitkitcore.UsdtTransferStatus
import com.synonym.bitkitcore.UsdtWallet
import com.synonym.bitkitcore.usdtParseAmount
import com.synonym.bitkitcore.usdtParsePaymentRequest
import com.synonym.bitkitcore.usdtValidateRecipient
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.data.CachedUsdtBalance
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.Endpoint
import to.bitkit.models.PaykitUsdt
import to.bitkit.services.UsdtService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.security.MessageDigest
import java.text.DecimalFormatSymbols
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Singleton
class UsdtRepo @Inject constructor(
    private val service: UsdtService,
    private val cacheStore: CacheStore,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val clock: Clock = Clock.System,
) {
    companion object {
        private const val TAG = "UsdtRepo"

        /** Allows for block timestamps that trail the device clock. */
        private val RECEIPT_CLOCK_MARGIN = 60.seconds
    }

    private val displayCacheNetwork = MessageDigest.getInstance("SHA-256")
        .digest("${Env.network}:${Env.usdtRpcUrl}:${Env.usdtBundlerUrl}".encodeToByteArray()).contentToString()
    private val repoScope = appScope(ioDispatcher, TAG)
    private val mutex = Mutex()

    /** Core gives a quote once, so those given since the app started are kept for a payment made later on one. */
    private val quotes = ConcurrentHashMap<String, UsdtQuote>()

    /** The USDT sends on screen, two while one takes the other's place. */
    private val sendPresenters = ConcurrentHashMap.newKeySet<Any>()
    val isSendPresented get() = sendPresenters.isNotEmpty()

    fun setSendPresented(presenter: Any, isPresented: Boolean) {
        if (isPresented) sendPresenters.add(presenter) else sendPresenters.remove(presenter)
    }

    /** The confirmed payments the balance was read for, so it is read once for each. */
    private val balanceReadFor = ConcurrentHashMap.newKeySet<String>()

    /** Counts the balance reads begun, and which of them is shown: one that began before that shows nothing. */
    private var balanceReads = 0L
    private var shownBalanceRead = 0L

    /** How often the servers were asked for each payment, so its wait leaves out a check another one just made. */
    private val checks = mutableMapOf<String, Int>()
    private var nextRefresh = 0L

    /**
     * Also set without the lock, so work already waiting for it asks nothing either. Each wallet has its own, so a
     * balance read that ends after a wipe holds back nothing of the next one.
     */
    private var rateLimitedUntil = AtomicLong()

    /** When the last payment was sent here, in seconds by this phone's clock. A block can be dated by another one. */
    private var lastSentAt = 0L

    /**
     * Before the first complete history sync, a confirmed receipt counts as new only if its block
     * time is after this point (first refresh of a wallet, or the start of a restore). Older entries
     * are history the sync is still discovering.
     */
    private var receiptsSince = receiptBaseline()
    private val announcedReceiptIds = mutableSetOf<String>()

    /** Receipts saved before this launch were already celebrated, so the first refresh marks them announced. */
    private var seedAnnouncedReceipts = true

    /** Set when a restore starts, so the window survives a refresh that first sets the restored address. */
    private var restoreReceiptsSince: ULong? = null
    private val _state = MutableStateFlow(UsdtWalletState())
    val state = _state.asStateFlow()
    val recoveryGeneration: Long get() = service.recoveryGeneration
    fun consumeReceipt(id: String): Boolean = _state.getAndUpdate {
        it.copy(pendingReceipts = it.pendingReceipts.filterNot { receipt -> receipt.id == id }.toImmutableList())
    }.pendingReceipts.any { it.id == id }

    suspend fun refresh(history: Boolean, force: Boolean = false) = withContext(ioDispatcher) {
        mutex.withLock {
            val refreshAfter = if (force) rateLimitedUntil.get() else maxOf(nextRefresh, rateLimitedUntil.get())
            if (clock.now().toEpochMilliseconds() < refreshAfter) {
                return@withLock if (force) Result.failure(UsdtException.RateLimited()) else Result.success(Unit)
            }
            _state.update { it.copy(refreshing = true, balanceIsStale = true) }
            try {
                runSuspendCatching {
                    val wallet = service.wallet()
                    val address = wallet.receiveAddress()
                    if (_state.value.address != address) {
                        _state.update { UsdtWalletState(address = address, refreshing = true) }
                        resetReceiptBaseline()
                    }
                    if (_state.value.balance == null) {
                        runSuspendCatching { cacheStore.data.first().usdtDisplayBalance }
                            .onSuccess { cached ->
                                _state.update {
                                    it.copy(cachedBalance = cached?.balanceFor(address, displayCacheNetwork))
                                }
                            }.onFailure { Logger.warn("Failed to load display balance", it, context = TAG) }
                    }
                    val previous = _state.value.transfers.takeIf { _state.value.historyComplete }
                    val saved = wallet.history().toImmutableList()
                    if (seedAnnouncedReceipts) {
                        announcedReceiptIds += saved.receiptIds()
                        seedAnnouncedReceipts = false
                    }
                    _state.update { it.copy(receiveUri = wallet.receiveUri(), transfers = saved) }
                    // A sync that was cut short can have stored some, and the next one may have to wait.
                    announceNewReceipts(previous, saved)
                    val settlement = runSuspendCatching {
                        val read = ++balanceReads
                        showBalance(address, wallet.balance(), read)
                        refreshTransfers(wallet, saved)
                    }
                    if (settlement.exceptionOrNull() is UsdtException.RateLimited) settlement.getOrThrow()
                    // With those from before the refresh, as the block that just confirmed one can be dated after now.
                    if (history && !isSendPresented && !hasJustSent(saved + _state.value.transfers)) {
                        val before = _state.value.transfers
                        val complete = wallet.syncHistory()
                        val current = wallet.history().toImmutableList()
                        _state.update { it.copy(historyComplete = it.historyComplete || complete, transfers = current) }
                        readBalanceAfterSends(before, current)
                        // The balance above can be from before these arrived, and one read covers them all. The last
                        // read always counts, so it is this one, which notes them as read for.
                        readBalanceAfterReceipts(announceNewReceipts(previous, current))
                    }
                    settlement.getOrThrow()
                }.also {
                    if (it.exceptionOrNull() is UsdtException.RateLimited) {
                        noteRateLimit(rateLimitedUntil)
                    }
                    nextRefresh = maxOf(
                        rateLimitedUntil.get(),
                        clock.now().toEpochMilliseconds() + 10.seconds.inWholeMilliseconds
                    )
                }
            } finally {
                _state.update { it.copy(refreshing = false) }
            }
        }
    }

    /** Checks the pending payments. The balance shown can be from before those now confirmed. */
    private suspend fun refreshTransfers(wallet: UsdtWallet, saved: List<UsdtTransfer>) {
        val transfers = wallet.refreshTransfers().toImmutableList()
        _state.update { it.copy(transfers = transfers) }
        readBalanceAfterSends(saved, transfers)
    }

    /** Reads the balance for each send that was pending [before] and is confirmed [now]. */
    private fun readBalanceAfterSends(before: List<UsdtTransfer>, now: List<UsdtTransfer>) {
        val pending = before.pendingSends()
        // One whose block was replaced is pending again, and can be confirmed anew.
        balanceReadFor.removeAll(pending + now.pendingSends())
        now.filter { it.isConfirmed && it.id in pending }.forEach { readBalanceAfterPayment(it.id) }
    }

    /**
     * Shows the [balance] that [read] brought, which has its number from [balanceReads]. A later read can know of a
     * payment this one doesn't, so the balance stays out of date while that is under way or once it failed.
     */
    private suspend fun showBalance(address: String, balance: ULong, read: Long) {
        shownBalanceRead = read
        _state.update { it.copy(balance = balance, balanceIsStale = read != balanceReads) }
        runSuspendCatching {
            cacheStore.update {
                it.copy(usdtDisplayBalance = CachedUsdtBalance(address, displayCacheNetwork, balance))
            }
        }.onFailure { Logger.warn("Failed to cache display balance", it, context = TAG) }
    }

    /**
     * Reads the balance after payment [id], sent or received, was confirmed, once and without anything waiting for it.
     * The read itself is made without the wallet's lock, so the payment's proof never waits for it either. Core reads
     * the balance from the chain alone, so other wallet work, also a wipe, can go on meanwhile. Called with the lock
     * held, so what is noted here never mixes with a refresh or the next wallet.
     */
    internal fun readBalanceAfterPayment(id: String) {
        if (balanceReadFor.add(id)) readBalance("payment '$id'")
    }

    /**
     * Reads the balance once for all of [ids], which the history just showed as received. One counts as read for only
     * once this succeeded, so its proof doesn't rely on a read that is still under way or failed.
     */
    private fun readBalanceAfterReceipts(ids: List<String>) {
        if (!balanceReadFor.containsAll(ids)) readBalance("receipts '$ids'") { balanceReadFor += ids }
    }

    /** What shows is out of date from now on, until this read or a later one succeeded. */
    private fun readBalance(reason: String, onRead: () -> Unit = {}) {
        val read = ++balanceReads
        _state.update { it.copy(balanceIsStale = true) }
        repoScope.launch {
            runSuspendCatching {
                val (wallet, limitedUntil) = operation {
                    // A later read is shown already, or the wallet was wiped.
                    if (read <= shownBalanceRead) return@operation null
                    if (isRateLimited()) throw UsdtException.RateLimited()
                    wallet() to rateLimitedUntil
                }.getOrThrow() ?: return@runSuspendCatching
                val balance = notingRateLimit(limitedUntil) { wallet.balance() }
                operation {
                    if (read > shownBalanceRead) {
                        showBalance(wallet.receiveAddress(), balance, read)
                        onRead()
                    }
                }.getOrThrow()
            }.onFailure { Logger.warn("Failed to read balance after $reason", it, context = TAG) }
        }
    }

    private fun receiptBaseline() = (clock.now() - RECEIPT_CLOCK_MARGIN).epochSeconds.coerceAtLeast(0).toULong()

    private fun resetReceiptBaseline() {
        receiptsSince = restoreReceiptsSince ?: receiptBaseline()
        restoreReceiptsSince = null
        announcedReceiptIds.clear()
        seedAnnouncedReceipts = true
    }

    /**
     * Whether a payment was made in the last minute, also one in [transfers] from before the app started. The history
     * sync can take longer than 20 seconds, and until it ends the payment can't be looked up and gets no proof, also
     * once it is confirmed.
     */
    private fun hasJustSent(transfers: List<UsdtTransfer>): Boolean {
        val sentAt = transfers.filterNot { it.isIncoming }.map { it.timestamp.toLong() } + lastSentAt
        return sentAt.any { clock.now().epochSeconds - it in 0L until 60L }
    }

    private fun List<UsdtTransfer>.receiptIds() =
        filter { it.isIncoming && it.status == UsdtTransferStatus.CONFIRMED }.map { it.id }.toSet()

    private fun announceNewReceipts(previous: List<UsdtTransfer>?, current: List<UsdtTransfer>): List<String> {
        val knownIds = previous.orEmpty().receiptIds()
        val received = current.filter {
            it.isIncoming && it.status == UsdtTransferStatus.CONFIRMED && it.amount > 0u &&
                it.id !in knownIds && it.id !in announcedReceiptIds &&
                (previous != null || it.timestamp >= receiptsSince)
        }
        val receivedIds = received.map { it.id }
        if (receivedIds.isEmpty()) return receivedIds
        announcedReceiptIds += receivedIds
        _state.update {
            it.copy(
                pendingReceipts = (it.pendingReceipts + received).distinctBy { receipt -> receipt.id }.toImmutableList()
            )
        }
        return receivedIds
    }

    /**
     * Asks for the payment [id] until it isn't pending anymore, for five seconds. A refresh that held the wallet for
     * all of them, or until too late for an answer, can have asked before the payment was confirmed, so it is then
     * asked for once after that, which nothing waits for.
     */
    suspend fun waitForTransfer(id: String): Result<Unit> = withContext(ioDispatcher) {
        var isAsked = false
        val waited = withTimeoutOrNull(5.seconds) {
            var seen: Int? = null
            var isPending = operation {
                checkPending(id).also {
                    isAsked = true
                    seen = checks[id]
                }
            }
            while (isPending.getOrDefault(false)) {
                // Without the lock, so the payment's proof and other wallet work can go on in between.
                val settled = withTimeoutOrNull(1.seconds) { state.first { !it.transfers.isSendPending(id) } }
                if (settled != null) break
                // Other work may have settled it, or wiped the wallet, while this waited for the lock.
                isPending = operation {
                    val isChecked = checks[id] != seen && !isRateLimited()
                    val isStillPending = state.value.transfers.isSendPending(id) && (isChecked || checkPending(id))
                    isStillPending.also { seen = checks[id] }
                }
            }
            isPending.map {}
        }
        if (waited != null || isAsked) return@withContext waited ?: Result.success(Unit)
        repoScope.launch {
            // Not of a wallet that was wiped meanwhile.
            operation { state.value.transfers.isSendPending(id) && checkPending(id) }
                .onFailure { Logger.warn("Failed to check USDT payment '$id'", it, context = TAG) }
        }
        Result.success(Unit)
    }

    private suspend fun UsdtService.checkPending(id: String): Boolean {
        if (isRateLimited()) return false
        val transfer = checkRecentExecution(id) ?: return false
        _state.update {
            val transfers = it.transfers.filter { saved -> saved.id != transfer.id }
            it.copy(transfers = (listOf(transfer) + transfers).toImmutableList())
        }
        if (transfer.isConfirmed) readBalanceAfterPayment(id)
        return transfer.status == UsdtTransferStatus.PENDING
    }

    private suspend fun UsdtService.checkRecentExecution(id: String): UsdtTransfer? {
        checks[id] = (checks[id] ?: 0) + 1
        return notingRateLimit { wallet().checkRecentExecution(id) }
    }

    suspend fun paymentEndpoint(): Result<Endpoint> = operation { PaykitUsdt.endpoint(paymentAddress) }

    suspend fun sendDestinations() = operation {
        (Env.usdtDestinations + service.wallet().orchestraDestinations()).distinct().toImmutableList()
    }

    fun hasStoredWallet(): Boolean = runCatching { service.hasStoredWallet }.getOrDefault(false)

    fun shouldRefresh(enabled: Boolean): Boolean = enabled || state.value.hasFundsOrPendingTransfers ||
        (state.value.balanceIsStale && hasStoredWallet())

    fun backupSnapshot(): String? = service.backupSnapshot()

    val isRecoveryRestorePending: Boolean get() = service.isRecoveryRestorePending

    /**
     * Waits for wallet work to finish and starts the receipt window, so a receipt that confirms while
     * the backups download still celebrates.
     */
    suspend fun prepareForRecoveryRestore() = mutex.withLock {
        receiptsSince = receiptBaseline()
        restoreReceiptsSince = receiptsSince
    }

    suspend fun retryTransfer(id: String): Result<Unit> = paymentOperation {
        val wallet = wallet()
        val saved = wallet.history()
        val transfer = saved.firstOrNull { it.id == id } ?: throw UsdtException.InvalidBackup()
        if (transfer.status == UsdtTransferStatus.PENDING) refreshTransfers(wallet, saved)
    }

    suspend fun restoreBackup(snapshot: String) = withContext(ioDispatcher) {
        mutex.withLock {
            runSuspendCatching {
                val wallet = service.wallet(requiresNetwork = false)
                wallet.restoreBackup(snapshot)
                clearDisplayBalance()
                restoreReceiptsSince = null
                val address = wallet.receiveAddress()
                val restored = wallet.history().toImmutableList()
                // Restored history is not new. Queued receipts of the same wallet still celebrate.
                announcedReceiptIds += restored.receiptIds()
                _state.update {
                    it.copy(
                        address = address,
                        balance = null,
                        cachedBalance = null,
                        balanceIsStale = true,
                        transfers = restored,
                        historyComplete = false,
                        pendingReceipts = if (it.address == address) it.pendingReceipts else persistentListOf(),
                        pendingDepositIds = persistentSetOf(),
                    )
                }
            }
        }
    }

    internal fun updateDeposits(deposits: List<UsdtDeposit>) {
        _state.update { wallet ->
            wallet.copy(
                pendingDepositIds = (
                    wallet.pendingDepositIds - deposits.map { it.id }.toSet() +
                        deposits.filter { it.needsSettlement }.map { it.id }
                    ).toImmutableSet(),
            )
        }
    }

    /**
     * Whether a USDT send to [recipient] is still pending in the wallet's stored history, read now so a relaunch before
     * the history loads still finds it: a payment from Spending to that recipient waits, as both could deliver.
     */
    suspend fun hasPendingSend(recipient: String): Result<Boolean> = operation {
        wallet().history().hasPendingSend(recipient)
    }

    /**
     * Transfer [id] as it is now, which the wallet shows from then on too, or null when it never was sent. While the
     * servers limit the requests it is as the wallet keeps it.
     */
    internal suspend fun transfer(id: String): UsdtTransfer? = operation {
        val wallet = wallet()
        val checked = if (isRateLimited()) null else checkRecentExecution(id)
        val transfer = checked ?: wallet.history().firstOrNull { it.id == id }
        _state.update { state ->
            val transfers = state.transfers.map { saved -> transfer?.takeIf { it.id == saved.id } ?: saved }
            state.copy(transfers = transfers.toImmutableList())
        }
        if (transfer?.isConfirmed == true) readBalanceAfterPayment(id)
        transfer
    }.getOrThrow()

    internal suspend fun <T> operation(block: suspend UsdtService.() -> T): Result<T> = withContext(ioDispatcher) {
        mutex.withLock { runSuspendCatching { block(service) } }
    }

    internal suspend fun <T> paymentOperation(block: suspend UsdtService.() -> T): Result<T> = operation {
        if (isRateLimited()) throw UsdtException.RateLimited()
        notingRateLimit { block(this) }
    }

    private fun isRateLimited() = clock.now().toEpochMilliseconds() < rateLimitedUntil.get()

    private suspend fun <T> notingRateLimit(
        limitedUntil: AtomicLong = rateLimitedUntil,
        block: suspend () -> T,
    ): T = runSuspendCatching { block() }.onFailure {
        if (it is UsdtException.RateLimited) {
            noteRateLimit(limitedUntil)
        }
    }.getOrThrow()

    /** Two requests can end out of order, and the later end counts. */
    private fun noteRateLimit(limitedUntil: AtomicLong) {
        val until = clock.now().toEpochMilliseconds() + 60.seconds.inWholeMilliseconds
        limitedUntil.updateAndGet { maxOf(it, until) }
    }

    suspend fun wipe(clearCredentials: suspend () -> Unit = {}) = withContext(ioDispatcher) {
        mutex.withLock {
            clearDisplayBalance()
            clearCredentials()
            runSuspendCatching { service.wipe() }.also {
                quotes.clear()
                balanceReadFor.clear()
                _state.update { UsdtWalletState() }
                restoreReceiptsSince = null
                nextRefresh = 0L
                rateLimitedUntil = AtomicLong()
                lastSentAt = 0L
            }
        }
    }

    private suspend fun clearDisplayBalance() {
        shownBalanceRead = ++balanceReads
        runSuspendCatching { cacheStore.update { it.copy(usdtDisplayBalance = null) } }
            .onFailure { Logger.warn("Failed to clear display balance", it, context = TAG) }
    }

    suspend fun quote(
        recipient: String,
        amount: String,
        destination: UsdtDestination,
        locale: Locale = Locale.getDefault(),
    ) = paymentOperation {
        val wallet = wallet()
        if (recipient.trim().equals(wallet.receiveAddress(), ignoreCase = true)) throw UsdtSelfSendError()
        wallet.quoteTransfer(
            recipient,
            usdtParseAmount(amount.replace(DecimalFormatSymbols.getInstance(locale).decimalSeparator, '.')),
            destination
        ).also(::keep)
    }

    suspend fun quoteMaximum(recipient: String, destination: UsdtDestination) = paymentOperation {
        val wallet = wallet()
        if (recipient.trim().equals(wallet.receiveAddress(), ignoreCase = true)) throw UsdtSelfSendError()
        wallet.quoteMaxTransfer(recipient, destination).also(::keep)
    }

    /** The quote given under [quoteId] since the app started, null for an unknown one. */
    fun quoted(quoteId: String): UsdtQuote? = quotes[quoteId]

    fun keep(quote: UsdtQuote) {
        val now = clock.now().epochSeconds.toULong()
        quotes.values.removeIf { it.expiresAt <= now }
        quotes[quote.id] = quote
    }

    suspend fun send(
        quote: UsdtQuote,
        submissionDeadline: Instant? = null,
        beforeSend: suspend () -> Unit = {},
    ) = paymentOperation {
        runSuspendCatching {
            beforeSend()
            quote.requireValidForSubmission(clock.now())
            lastSentAt = clock.now().epochSeconds
            send(quote, submissionDeadline).also { transfer ->
                _state.update {
                    it.copy(
                        transfers = (listOf(transfer) + it.transfers.filter { saved -> saved.id != transfer.id })
                            .toImmutableList()
                    )
                }
            }
        }.onFailure { publishHistory() }.getOrThrow()
    }

    /**
     * Sends the transfer core quoted under [quoteId], for a payment reviewed elsewhere (Paykit). [beforeSend] runs once
     * the wallet's earlier work is done, right before the transfer is sent; nothing is sent when it throws. Core never
     * submits the transfer after [submissionDeadline], also not when it tries a stored one again.
     */
    suspend fun sendQuoted(
        quoteId: String,
        submissionDeadline: Instant,
        beforeSend: () -> Unit = {},
    ) = paymentOperation {
        beforeSend()
        lastSentAt = clock.now().epochSeconds
        runSuspendCatching {
            this.send(quoteId, submissionDeadline).also { transfer ->
                _state.update {
                    it.copy(
                        transfers = (listOf(transfer) + it.transfers.filter { saved -> saved.id != transfer.id })
                            .toImmutableList()
                    )
                }
            }
        }.onFailure { publishHistory() }.getOrThrow()
    }

    // A failed send may still have queued its transfer durably, which the history then shows.
    private suspend fun UsdtService.publishHistory() {
        runSuspendCatching { wallet().history().toImmutableList() }
            .onSuccess { transfers -> _state.update { it.copy(transfers = transfers) } }
    }
}

private val UsdtTransfer.isConfirmed get() = status == UsdtTransferStatus.CONFIRMED

private fun List<UsdtTransfer>.isSendPending(id: String) = any { it.id == id && it.isPendingSend }

private fun List<UsdtTransfer>.pendingSends() = filter { it.isPendingSend }.mapTo(mutableSetOf()) { it.id }

private val UsdtTransfer.isPendingSend get() = !isIncoming && status == UsdtTransferStatus.PENDING

/** Whether a send to [recipient] in these transfers is still pending. */
internal fun List<UsdtTransfer>.hasPendingSend(recipient: String): Boolean = any {
    // A bridging send, or one needing attention, can still deliver.
    !it.isIncoming && it.status in UNRESOLVED_SEND_STATUSES && it.recipient.equals(recipient, ignoreCase = true)
}

private val UNRESOLVED_SEND_STATUSES = setOf(
    UsdtTransferStatus.PENDING,
    UsdtTransferStatus.BRIDGING,
    UsdtTransferStatus.BRIDGE_NEEDS_ATTENTION,
)

internal fun UsdtQuote.requireValidForSubmission(now: Instant) {
    if (expiresAt <= (now + 5.seconds).epochSeconds.toULong()) throw UsdtException.QuoteExpired()
}

fun parseUsdtPaymentRequest(value: String, destination: UsdtDestination = UsdtDestination.ARBITRUM) = runCatching {
    if (value.contains(':')) {
        usdtParsePaymentRequest(value)
    } else {
        UsdtPaymentRequest(usdtValidateRecipient(value, destination), null, null)
    }
}

@Stable
data class UsdtWalletState(
    val address: String = "",
    val receiveUri: String = "",
    val balance: ULong? = null,
    val cachedBalance: ULong? = null,
    val balanceIsStale: Boolean = true,
    val refreshing: Boolean = false,
    val transfers: ImmutableList<UsdtTransfer> = persistentListOf(),
    val historyComplete: Boolean = false,
    val pendingReceipts: ImmutableList<UsdtTransfer> = persistentListOf(),
    val pendingDepositIds: ImmutableSet<String> = persistentSetOf(),
)

class UsdtSelfSendError : AppError("Cannot send USDT to own address")
