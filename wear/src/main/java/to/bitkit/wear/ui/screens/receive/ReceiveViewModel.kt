package to.bitkit.wear.ui.screens.receive

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.wear.data.NfcMonitor
import to.bitkit.wear.data.NfcState
import to.bitkit.wear.data.SendMonitor
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.env.Env
import to.bitkit.wear.ext.runSuspendCatching
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.ReceiveError
import to.bitkit.wear.models.ReceiveInvoice
import to.bitkit.wear.models.WatchPayment
import to.bitkit.wear.nfc.NfcRepeatGuard
import to.bitkit.wear.nfc.NfcTagEmitter
import to.bitkit.wear.nfc.nfcPaymentUri
import to.bitkit.wear.repositories.PaymentsRepo
import to.bitkit.wear.repositories.WalletRepo
import to.bitkit.wear.repositories.WalletStatus
import to.bitkit.wear.ui.screens.home.DisplayAmount
import to.bitkit.wear.ui.screens.home.bitcoinAmount
import to.bitkit.wear.utils.Logger
import java.time.Instant
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The receive QR: an amountless invoice made once the wallet is ready, shown until it is paid or nearly expired.
 * A nearly expired invoice is replaced by a new one and still watched until it expires; a paid one, shown or
 * replaced, turns into a check until the wearer asks for a new invoice.
 *
 * The invoice on screen is also what the watch may offer as an NFC tag, [ReceiveUiState.nfcUri]: only while the
 * wallet is ready and only until the invoice expires by the watch's clock, so a tag never carries a stale or a paid
 * invoice. The screen decides whether it is offered at all (see `receiveTagUri`).
 *
 * The timers here count the time the watch is awake, which stands still while it sleeps, so the expiry is also read
 * from the wall clock, [nowSecs]: whenever the tag's request is published, when the screen starts to offer it
 * ([isTagCurrent]), and when the screen shows again ([onShow]), which replaces an invoice that expired meanwhile
 * and sets the timers of one that did not to what the wall clock leaves of them.
 */
@HiltViewModel
class ReceiveViewModel internal constructor(
    private val paymentsRepo: PaymentsRepo,
    private val walletRepo: WalletRepo,
    private val settingsStore: SettingsStore,
    nfcMonitor: NfcMonitor,
    private val sendMonitor: SendMonitor,
    private val nowSecs: () -> Long,
    private val revokeTag: () -> Unit = NfcTagEmitter::revoke,
) : ViewModel() {
    companion object {
        private const val TAG = "ReceiveViewModel"

        /** How long before its expiry an invoice is replaced, so a payer never scans one that is about to expire. */
        val EXPIRY_MARGIN = 60.seconds

        /**
         * The shortest time an invoice shows before it is replaced, so a watch whose clock runs ahead of Spark's
         * does not make invoices one after another.
         */
        val MIN_LIFETIME = 30.seconds

        /** How long after a failure the replacement of an invoice that is still valid is tried again. */
        val RETRY_DELAY = 5.seconds
    }

    @Inject
    constructor(
        paymentsRepo: PaymentsRepo,
        walletRepo: WalletRepo,
        settingsStore: SettingsStore,
        nfcMonitor: NfcMonitor,
        sendMonitor: SendMonitor,
    ) : this(paymentsRepo, walletRepo, settingsStore, nfcMonitor, sendMonitor, { Instant.now().epochSecond })

    private val _uiState = MutableStateFlow(ReceiveUiState())
    val uiState: StateFlow<ReceiveUiState> = _uiState.asStateFlow()

    /** Whether NFC is on, for the hint beside the QR. */
    val nfcState: StateFlow<NfcState> = nfcMonitor.state

    /** Whether the watch can act as an NFC tag at all. */
    val hasCardEmulation: StateFlow<Boolean> = nfcMonitor.hasCardEmulation

    /** Whether the repeat guard holds reader mode after a tap, which keeps every reader from the watch's tag. */
    val isReaderHeld: StateFlow<Boolean> = NfcRepeatGuard.isHeld

    private var job: Job? = null

    /** Asks the rotation and the tag to read the wall clock again: see [onShow]. */
    private val clockChecks = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    init {
        refresh()
    }

    private var holdsOutcomes = false

    /**
     * The screen's back stack entry started or stopped. While it shows, the outcome of an earlier payment waits
     * ([SendMonitor.isOutcomeHeld]): it would cover the QR a payer is scanning, or read as this invoice's own check.
     */
    fun onShownChange(isShown: Boolean) {
        if (isShown == holdsOutcomes) return
        holdsOutcomes = isShown
        if (isShown) sendMonitor.holdOutcomes() else sendMonitor.releaseOutcomes()
    }

    override fun onCleared() = onShownChange(false)

    /**
     * Makes a new invoice: after an error, and after the last one was paid. A wallet whose start failed is started
     * again first, since nothing else retries it.
     */
    fun onRefreshClick() = refresh(isStartNeeded = walletRepo.walletState.value.status == WalletStatus.Error)

    /**
     * The screen shows again, after the app returned, ambient mode ended or the wearer asked for the QR: the watch
     * may have slept past the invoice's expiry, so its tag request goes at once and the rotation replaces the
     * invoice now. An invoice that is not due yet has its timers set again from the wall clock.
     */
    fun onShow() {
        _uiState.update { if (it.nfcUri != null && !isCurrent(it.expiresAtSecs)) it.copy(nfcUri = null) else it }
        clockChecks.tryEmit(Unit)
    }

    /**
     * Whether the invoice on screen still has a tag request and has not expired by the watch's clock; asked
     * whenever its tag starts, so a request that was taken away a frame ago, as a paid one, is not started again.
     */
    fun isTagCurrent(): Boolean = _uiState.value.let { it.nfcUri != null && isCurrent(it.expiresAtSecs) }

    private fun isCurrent(expiresAtSecs: Long?): Boolean = expiresAtSecs != null && nowSecs() < expiresAtSecs

    private fun refresh(isStartNeeded: Boolean = false) {
        job?.cancel()
        job = viewModelScope.launch {
            _uiState.update { ReceiveUiState(isLoading = true) }
            if (isStartNeeded) walletRepo.start()
            val paid = CompletableDeferred<WatchPayment>()
            val watcherScope = this
            val rotation = launch { rotate(watcherScope, paid) }
            val payment = paid.await()
            // Paid: the tag goes first, before anything here suspends, so a paid invoice is never offered. It is
            // also taken from the NFC service here, a frame before the screen stops the offer: whatever it holds,
            // since only this screen publishes, and it may still hold the request of an invoice just replaced.
            coroutineContext.cancelChildren()
            revokeTag()
            _uiState.update { it.copy(nfcUri = null) }
            rotation.join()
            Logger.info("Received payment '${payment.id}'", context = TAG)
            val unit = runSuspendCatching { settingsStore.data.first().displayUnit }
                .getOrDefault(BitcoinDisplayUnit.MODERN)
            _uiState.update {
                ReceiveUiState(paidId = payment.id, paidAmount = bitcoinAmount(payment.amountSats.toLong(), unit))
            }
        }
    }

    /**
     * Shows one invoice after another, each replaced shortly before it expires. Every invoice is watched in
     * [watcherScope] until it expires, also after its replacement shows, so a payer who scanned the earlier QR
     * still completes [paid].
     */
    private suspend fun rotate(watcherScope: CoroutineScope, paid: CompletableDeferred<WatchPayment>) {
        var tag: Job? = null
        while (true) {
            // The invoice on screen stays until its replacement exists, or until it is about to expire.
            val isShowing = _uiState.value.qrContent != null
            val created = (if (isShowing) replace() else null) ?: run {
                _uiState.update { ReceiveUiState(isLoading = true) }
                create()
            }
            val invoice = created.getOrElse {
                _uiState.update { ReceiveUiState(isError = true) }
                return
            }
            if (Env.isDebug) Logger.debug("Showing invoice '${invoice.bolt11}'", context = TAG)
            // The replaced invoice's tag ends before the new invoice shows, so the tag is never behind the QR.
            tag?.cancelAndJoin()
            val expiresAtSecs = invoice.expiresAtSecs.toLong()
            _uiState.update { ReceiveUiState(qrContent = invoice.bolt11.uppercase(), expiresAtSecs = expiresAtSecs) }
            val expiresIn = (expiresAtSecs - nowSecs()).seconds
            tag = watcherScope.launch { offerTag(invoice, expiresIn, paid) }
            val lifetime = (expiresIn - EXPIRY_MARGIN).coerceAtLeast(MIN_LIFETIME)
            watcherScope.launch {
                withTimeoutOrNull(expiresIn.coerceAtLeast(lifetime + EXPIRY_MARGIN)) { paymentsRepo.awaitPaid(invoice) }
                    ?.let { paid.complete(it) }
            }
            awaitWallClock(untilSecs = nowSecs() + lifetime.inWholeSeconds, timeout = lifetime)
            Logger.debug("Replacing invoice '${invoice.paymentHash}' before it expires", context = TAG)
            // An invoice the watch slept past is not shown while its replacement is made.
            val isExpired = nowSecs() >= expiresAtSecs && expiresIn > Duration.ZERO
            _uiState.update { if (isExpired) ReceiveUiState(isLoading = true) else it.copy(isLoading = true) }
        }
    }

    /**
     * Waits [timeout], which ends at [untilSecs] on the wall clock. The timeout stands still while the watch sleeps,
     * so at every [clockChecks] it is set again to what the wall clock leaves of it, and a watch that woke before
     * [untilSecs] and stays awake still returns on time.
     */
    private suspend fun awaitWallClock(untilSecs: Long, timeout: Duration) {
        var left = timeout
        while (left > Duration.ZERO) {
            withTimeoutOrNull(left) { clockChecks.first() } ?: return
            left = (untilSecs - nowSecs()).seconds
        }
    }

    /**
     * Keeps [ReceiveUiState.nfcUri] at [invoice]'s request while that invoice is the one on screen, the wallet is
     * ready and the invoice has not expired, by [expiresIn] set again from the wall clock (see [awaitWallClock])
     * and by the wall clock at every publish, and takes it away at the first of them that ends. A wallet that was
     * not ready may have been paid meanwhile, so the request returns only after Spark's list was read and shows no
     * payment; one it shows completes [paid].
     */
    private suspend fun offerTag(
        invoice: ReceiveInvoice,
        expiresIn: Duration,
        paid: CompletableDeferred<WatchPayment>,
    ) {
        val uri = nfcPaymentUri(invoice.bolt11) ?: return
        val qrContent = invoice.bolt11.uppercase()
        fun set(value: String?) = _uiState.update { if (it.qrContent == qrContent) it.copy(nfcUri = value) else it }
        var wasAway = false
        try {
            coroutineScope {
                val offer = launch {
                    walletRepo.walletState.map { it.status == WalletStatus.Ready }
                        .distinctUntilChanged()
                        .collectLatest { isReady ->
                            if (!isReady) {
                                wasAway = true
                                set(null)
                                return@collectLatest
                            }
                            if (wasAway) {
                                // A list that cannot be read keeps the tag away until the wallet is ready anew.
                                val receipt = paymentsRepo.findPaid(invoice).getOrElse { return@collectLatest }
                                if (receipt != null) {
                                    paid.complete(receipt)
                                    return@collectLatest
                                }
                                wasAway = false
                            }
                            set(uri.takeIf { isCurrent(invoice.expiresAtSecs.toLong()) })
                        }
                }
                awaitWallClock(untilSecs = invoice.expiresAtSecs.toLong(), timeout = expiresIn)
                offer.cancel()
            }
        } finally {
            set(null)
        }
    }

    /**
     * Makes the invoice that replaces the one on screen, trying again after a failure for as long as that one is
     * valid. Null when none could be made within [EXPIRY_MARGIN].
     */
    private suspend fun replace(): Result<ReceiveInvoice>? = withTimeoutOrNull(EXPIRY_MARGIN) {
        var created = create()
        while (created.isFailure) {
            delay(RETRY_DELAY)
            created = create()
        }
        created
    }

    /** Makes an invoice once the wallet is ready, or fails at once when the wallet could not start. */
    private suspend fun create(): Result<ReceiveInvoice> {
        val wallet = walletRepo.walletState.first { it.status == WalletStatus.Ready || it.status == WalletStatus.Error }
        if (wallet.status == WalletStatus.Error) return Result.failure(ReceiveError.NotReady())
        return paymentsRepo.createInvoice()
    }
}

@Immutable
data class ReceiveUiState(
    /** The uppercased invoice the QR shows, or null while there is none to show. */
    val qrContent: String? = null,
    /**
     * The request of the invoice in [qrContent] as the watch's NFC tag offers it, `lightning:` and the invoice, or
     * null while it must not be offered: the wallet is not ready, or the invoice expired.
     */
    val nfcUri: String? = null,
    /** When the invoice in [qrContent] expires, in epoch seconds. */
    val expiresAtSecs: Long? = null,
    val isLoading: Boolean = false,
    val isError: Boolean = false,
    /** The payment that paid the invoice, which its celebration is decided for once. */
    val paidId: String? = null,
    /** What the paid invoice brought in, shown with the check. */
    val paidAmount: DisplayAmount? = null,
)
