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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.wear.data.NfcMonitor
import to.bitkit.wear.data.NfcState
import to.bitkit.wear.data.SettingsStore
import to.bitkit.wear.env.Env
import to.bitkit.wear.ext.runSuspendCatching
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.ReceiveInvoice
import to.bitkit.wear.models.WatchPayment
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
 */
@HiltViewModel
class ReceiveViewModel internal constructor(
    private val paymentsRepo: PaymentsRepo,
    private val walletRepo: WalletRepo,
    private val settingsStore: SettingsStore,
    nfcMonitor: NfcMonitor,
    private val nowSecs: () -> Long,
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
    ) : this(paymentsRepo, walletRepo, settingsStore, nfcMonitor, { Instant.now().epochSecond })

    private val _uiState = MutableStateFlow(ReceiveUiState())
    val uiState: StateFlow<ReceiveUiState> = _uiState.asStateFlow()

    /** Whether NFC is on, for the hint beside the QR. */
    val nfcState: StateFlow<NfcState> = nfcMonitor.state

    /** Whether the watch can act as an NFC tag at all. */
    val hasCardEmulation: StateFlow<Boolean> = nfcMonitor.hasCardEmulation

    private var job: Job? = null

    init {
        refresh()
    }

    /** Makes a new invoice: after an error, and after the last one was paid. */
    fun onRefreshClick() = refresh()

    private fun refresh() {
        job?.cancel()
        job = viewModelScope.launch {
            _uiState.update { ReceiveUiState(isLoading = true) }
            val paid = CompletableDeferred<WatchPayment>()
            val watcherScope = this
            val rotation = launch { rotate(watcherScope, paid) }
            val payment = paid.await()
            // Paid: the tag goes first, before anything here suspends, so a paid invoice is never offered.
            coroutineContext.cancelChildren()
            _uiState.update { it.copy(nfcUri = null) }
            rotation.join()
            Logger.info("Received payment '${payment.id}'", context = TAG)
            val unit = runSuspendCatching { settingsStore.data.first().displayUnit }
                .getOrDefault(BitcoinDisplayUnit.MODERN)
            _uiState.update { ReceiveUiState(paidAmount = bitcoinAmount(payment.amountSats.toLong(), unit)) }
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
            _uiState.update { ReceiveUiState(qrContent = invoice.bolt11.uppercase()) }
            val expiresIn = (invoice.expiresAtSecs.toLong() - nowSecs()).seconds
            tag = watcherScope.launch { offerTag(invoice, expiresIn) }
            val lifetime = (expiresIn - EXPIRY_MARGIN).coerceAtLeast(MIN_LIFETIME)
            watcherScope.launch {
                withTimeoutOrNull(expiresIn.coerceAtLeast(lifetime + EXPIRY_MARGIN)) { paymentsRepo.awaitPaid(invoice) }
                    ?.let { paid.complete(it) }
            }
            delay(lifetime)
            Logger.debug("Replacing invoice '${invoice.paymentHash}' before it expires", context = TAG)
            _uiState.update { it.copy(isLoading = true) }
        }
    }

    /**
     * Keeps [ReceiveUiState.nfcUri] at [invoice]'s request while that invoice is the one on screen, the wallet is
     * ready and [expiresIn] has not passed, and takes it away at the first of them that ends.
     */
    private suspend fun offerTag(invoice: ReceiveInvoice, expiresIn: Duration) {
        val uri = nfcPaymentUri(invoice.bolt11) ?: return
        val qrContent = invoice.bolt11.uppercase()
        fun set(value: String?) = _uiState.update { if (it.qrContent == qrContent) it.copy(nfcUri = value) else it }
        try {
            withTimeoutOrNull(expiresIn) {
                walletRepo.walletState.map { it.status == WalletStatus.Ready }
                    .distinctUntilChanged()
                    .collect { isReady -> set(uri.takeIf { isReady }) }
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

    /** Makes an invoice once the wallet is ready. */
    private suspend fun create(): Result<ReceiveInvoice> {
        walletRepo.walletState.first { it.status == WalletStatus.Ready }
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
    val isLoading: Boolean = false,
    val isError: Boolean = false,
    /** What the paid invoice brought in, shown with the check. */
    val paidAmount: DisplayAmount? = null,
)
