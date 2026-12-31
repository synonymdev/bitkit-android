package to.bitkit.ui.screens.wallets.usdt

import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import breez_sdk_spark.CrossChainRoutePair
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtException
import com.synonym.bitkitcore.UsdtPaymentRequest
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.UsdtTransferStatus
import com.synonym.bitkitcore.usdtFormatAmount
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.requiresPaymentAuth
import to.bitkit.env.Env
import to.bitkit.ext.nowMillis
import to.bitkit.ext.nowTimestamp
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAmountError
import to.bitkit.models.PaykitAsset
import to.bitkit.models.USat
import to.bitkit.models.safe
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.PaykitPaymentRequestError
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.UsdtSelfSendError
import to.bitkit.repositories.UsdtSpendingError
import to.bitkit.repositories.UsdtSpendingPayment
import to.bitkit.repositories.UsdtSpendingQuote
import to.bitkit.repositories.isEnded
import to.bitkit.repositories.parseUsdtPaymentRequest
import to.bitkit.repositories.paykitRate
import to.bitkit.repositories.satsToUsdt
import to.bitkit.repositories.usdtToSats
import to.bitkit.utils.Logger
import to.bitkit.viewmodels.SanityWarning
import to.bitkit.viewmodels.SendUiState
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class UsdtViewModel @Inject constructor(
    private val repo: UsdtRepo,
    private val settingsStore: SettingsStore,
    private val sparkRepo: SparkRepo,
    private val currencyRepo: CurrencyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "UsdtViewModel"

        /** How often a submitted payment from Spending is read again while Orchestra delivers it. */
        private val SPENDING_POLL_INTERVAL = 10.seconds

        /** A quote with less time left than this, in seconds, is quoted again rather than reused. */
        private const val QUOTE_REUSE_MARGIN_SECS = 5u

        /** How long a Spending route lookup that failed waits before it asks again, doubling up to the maximum. */
        private val ROUTE_RETRY_DELAY = 2.seconds

        /** The longest wait between two lookups of a Spending route that keeps failing. */
        private val ROUTE_RETRY_MAX_DELAY = 30.seconds
    }

    val destinations = flow {
        repo.sendDestinations()
            .onSuccess { emit(it) }
            .onFailure { Logger.warn("Could not load USDT bridge destinations", it, context = TAG) }
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        Env.usdtDestinations.toImmutableList()
    )

    val wallet = repo.state

    /**
     * What Spending can pay a USDT address with, which the source picker shows as its balance: all of it, since an
     * Orchestra deposit is a Spark transfer and never pays the Lightning service fee.
     */
    val spendingSendableSats = sparkRepo.state.map { it.spendingSats }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        sparkRepo.state.value.spendingSats,
    )
    fun consumeReceipt(id: String) = repo.consumeReceipt(id)
    val settings = settingsStore.data.catch {
        if (it is CancellationException) throw it
        settingsReadFailed(it)
        emit(SettingsData(hideBalance = true))
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        SettingsData(hideBalance = true)
    )
    var sendPayment: (suspend (UsdtQuote) -> Unit)? = null
        set(value) {
            if (value != null) requiresPaymentContext = true
            field = value
        }
    private var requiresPaymentContext = false

    /** Asks about an earlier payment to the same contact; true while the question waits for its answer. */
    var asksAboutEarlierPayment: (suspend () -> Boolean)? = null

    /** Takes the answer of a PIN or biometric check that is for something else than the quote. */
    private var onApproval: ((Boolean) -> Unit)? = null

    /** The contact's payment under review, kept while another screen covers the review. */
    var reviewedSend: SendUiState? = null
    private val _state = MutableStateFlow(UsdtSendState())
    private var maximumQuote: UsdtQuote? = null
    private var preparedQuote: PreparedQuote? = null
    private var submissionFailureGeneration: Long? = null
    private var maximumSpendingQuote: UsdtSpendingQuote? = null
    private var preparedSpendingQuote: UsdtSpendingQuote? = null
    private var spendingRoute: SpendingRoute? = null
    private var routeRetry: Job? = null

    /** The recipient and network the user picked USDT for, so Max doesn't go on from Spending. */
    private var usdtPickedFor: Pair<String, UsdtDestination>? = null
    private var isSendingFromSpending = false
    private var spendingTracking: Job? = null
    private var quoteGeneration = 0L
    val state = _state.asStateFlow()

    var isSendPresented: Boolean
        get() = repo.isSendPresented
        set(value) {
            repo.setSendPresented(this, value)
            if (!value) {
                // A new payment flow quotes afresh, from either source.
                preparedQuote = null
                preparedSpendingQuote = null
                maximumSpendingQuote = null
                usdtPickedFor = null
                routeRetry?.cancel()
            }
        }

    fun shouldRefresh(enabled: Boolean): Boolean = repo.shouldRefresh(enabled)

    suspend fun refresh(history: Boolean = false) {
        repo.refresh(history)
            .onSuccess {
                _state.update { current ->
                    val recovered = current.submitted && current.canRetryRecovery &&
                        repo.recoveryGeneration != submissionFailureGeneration
                    current.copy(
                        refreshError = null,
                        error = current.error.takeUnless { recovered },
                        canRetryRecovery = current.canRetryRecovery && !recovered,
                    )
                }
            }
            .onFailure { error ->
                Logger.warn("Failed to refresh USDT with '${error.javaClass.simpleName}'", context = TAG)
                _state.update { it.copy(refreshError = error.messageResource()) }
            }
    }

    suspend fun waitForTransfer() {
        val state = _state.value
        val quote = state.quote ?: return
        if (!state.submitted || !state.busy) return
        try {
            if (quote.destination != UsdtDestination.ARBITRUM) return
            repo.waitForTransfer(quote.id)
                .onSuccess { _state.update { it.copy(refreshError = null) } }
                .onFailure { error ->
                    Logger.warn("Failed to check USDT payment", error, context = TAG)
                    _state.update { it.copy(refreshError = error.messageResource()) }
                }
        } finally {
            _state.update { it.copy(busy = false) }
        }
    }

    fun isValidRecipient(value: String, destination: UsdtDestination) = parseUsdtPaymentRequest(
        value,
        destination
    ).isSuccess

    fun validateRecipient(value: String, destination: UsdtDestination, onValid: (UsdtPaymentRequest) -> Unit) {
        parseUsdtPaymentRequest(value, destination)
            .onSuccess { request ->
                _state.update { it.copy(error = null) }
                onValid(request)
            }
            .onFailure { error -> _state.update { it.copy(error = error.messageResource()) } }
    }

    /**
     * Quotes the payment from the source picked. Without [isSourcePicked], a payment USDT can't quote goes on from
     * Spending where Spending can pay; a USDT the user picked keeps its own error. An [isAmountFixed] request never
     * offers Spending, whose delivery lands below the amount by Orchestra's fee.
     */
    fun quote(
        recipient: String,
        amount: String,
        destination: UsdtDestination,
        isAmountFixed: Boolean = false,
        isSourcePicked: Boolean = false,
    ) = viewModelScope.launch {
        if (!_state.value.canQuote) return@launch
        _state.update { it.reset(busy = true) }
        routeRetry?.cancel()
        val generation = ++quoteGeneration
        // Paying from USDT doesn't wait for the route lookup, which only decides whether the review offers Spending.
        val spendingOption = async { !isAmountFixed && canPayFromSpending(recipient, destination) }
        if (_state.value.source == UsdtPaySource.SPENDING) {
            val canPayFromSpending = spendingOption.await()
            _state.update {
                it.copy(
                    canPayFromSpending = canPayFromSpending,
                    source = if (canPayFromSpending) UsdtPaySource.SPENDING else UsdtPaySource.USDT,
                )
            }
            if (canPayFromSpending) {
                quoteSpending(recipient, amount, destination)
                return@launch
            }
        } else {
            launch {
                val canPayFromSpending = spendingOption.await()
                // A lookup for an earlier recipient or network never decides a later quote's review.
                if (generation == quoteGeneration) _state.update { it.copy(canPayFromSpending = canPayFromSpending) }
            }
        }
        val maximum = maximumQuote?.takeIf {
            it.recipient == recipient && it.destination == destination && usdtFormatAmount(it.amount) == amount
        }
        val sender = wallet.value.address
        val reusable = preparedQuote?.takeIf {
            sender.isNotEmpty() && it.sender == sender && it.amount == amount &&
                it.quote.recipient == recipient && it.quote.destination == destination &&
                it.quote.expiresAt > nowTimestamp().epochSecond.toULong() + 5u
        }?.quote
        preparedQuote = null
        val result = when {
            maximum == null -> {
                maximumQuote = null
                (reusable?.let { Result.success(it) } ?: repo.quote(recipient, amount, destination))
                    .onSuccess { preparedQuote = PreparedQuote(it, amount, sender) }
            }
            maximum.expiresAt > nowTimestamp().epochSecond.toULong() + 5u -> Result.success(maximum)
            else -> repo.quoteMaximum(recipient, destination)
        }
        // When USDT can't quote it, as with too little USDT, a payment Spending can make goes on from Spending.
        if (!isSourcePicked &&
            result.exceptionOrNull().fallsBackToSpending(recipient, wallet.value.address) &&
            spendingOption.await() && generation == quoteGeneration
        ) {
            usdtPickedFor = null
            _state.update { it.copy(source = UsdtPaySource.SPENDING, canPayFromSpending = true) }
            quoteSpending(recipient, amount, destination)
            return@launch
        }
        result.onSuccess { quote -> _state.update { it.copy(quote = quote, busy = false) } }
            .onFailure { error ->
                Logger.warn("Failed to quote USDT with '${error.javaClass.simpleName}'", context = TAG)
                _state.update {
                    it.copy(error = error.messageResource(), errorAmount = error.bridgeLimit(), busy = false)
                }
            }
    }

    fun quoteMaximum(
        recipient: String,
        destination: UsdtDestination,
        onAmount: (String) -> Unit,
    ) = viewModelScope.launch {
        if (!_state.value.canQuote) return@launch
        _state.update { it.reset(busy = true, preparingMaximum = true) }
        routeRetry?.cancel()
        quoteGeneration++
        preparedQuote = null
        if (_state.value.source == UsdtPaySource.SPENDING && !canPayFromSpending(recipient, destination)) {
            _state.update { it.copy(source = UsdtPaySource.USDT, canPayFromSpending = false) }
        }
        if (_state.value.source == UsdtPaySource.SPENDING) {
            quoteSpendingMaximum(recipient, destination)
                .onSuccess { quote ->
                    maximumSpendingQuote = quote
                    onAmount(usdtFormatAmount(quote.usdtAmount))
                    _state.update { it.copy(busy = false, preparingMaximum = false) }
                }
                .onFailure { error -> _state.update { it.failedSpendingQuote(error, preparingMaximum = false) } }
            return@launch
        }
        val usdtMaximum = repo.quoteMaximum(recipient, destination)
        // Max goes on from Spending when USDT can't quote it and Spending can pay, unless the user picked USDT.
        if (!isUsdtPicked(recipient, destination) &&
            usdtMaximum.exceptionOrNull().fallsBackToSpending(recipient, wallet.value.address) &&
            canPayFromSpending(recipient, destination)
        ) {
            _state.update { it.copy(source = UsdtPaySource.SPENDING, canPayFromSpending = true) }
            quoteSpendingMaximum(recipient, destination)
                .onSuccess { quote ->
                    maximumSpendingQuote = quote
                    onAmount(usdtFormatAmount(quote.usdtAmount))
                    _state.update { it.copy(busy = false, preparingMaximum = false) }
                }
                .onFailure { error -> _state.update { it.failedSpendingQuote(error, preparingMaximum = false) } }
            return@launch
        }
        usdtMaximum
            .onSuccess { quote ->
                maximumQuote = quote
                onAmount(usdtFormatAmount(quote.amount))
                _state.update { it.copy(busy = false, preparingMaximum = false) }
            }
            .onFailure { error ->
                _state.update {
                    it.copy(
                        error = error.messageResource(),
                        errorAmount = error.bridgeLimit(),
                        busy = false,
                        preparingMaximum = false
                    )
                }
            }
    }

    suspend fun readPaymentSettings(onLoaded: (SettingsData) -> Unit) {
        runSuspendCatching { settingsStore.data.first() }
            .onSuccess {
                _state.update { state -> state.copy(error = null) }
                onLoaded(it)
            }
            .onFailure(::settingsReadFailed)
    }

    private fun settingsReadFailed(error: Throwable) {
        Logger.warn("Failed to read payment settings", error, context = TAG)
        _state.update { it.copy(error = R.string.usdt__error_storage) }
    }

    fun confirm() = viewModelScope.launch {
        if (_state.value.busy || _state.value.submitted) return@launch
        if (_state.value.warning != null || _state.value.authenticationRequired) return@launch
        _state.value.spendingQuote?.let {
            confirmSpending(it)
            return@launch
        }
        val quote = _state.value.quote ?: return@launch
        _state.update { it.copy(busy = true) }
        var paymentSettings: SettingsData? = null
        try {
            // A payment from Spending names no contact, so only this one can be to the same person
            if (asksAboutEarlierPayment?.invoke() == true) return@launch
            readPaymentSettings { paymentSettings = it }
        } finally {
            _state.update { if (it.quote?.id == quote.id) it.copy(busy = false) else it }
        }
        val settings = paymentSettings ?: return@launch
        if (_state.value.quote?.id != quote.id) return@launch
        val warnings = quote.warnings(wallet.value.balance, settings.enableSendAmountWarning)
        val warning = warnings.firstOrNull { it !in _state.value.confirmedWarnings }
        if (warning != null) {
            _state.update { it.copy(warning = warning) }
            return@launch
        }
        if (settings.requiresPaymentAuth) {
            _state.update { it.copy(authenticationRequired = true) }
        } else {
            send(quote)
        }
    }

    fun acceptWarning() {
        val warning = _state.value.warning ?: return
        _state.update {
            it.copy(
                warning = null,
                confirmedWarnings = (it.confirmedWarnings + warning).toImmutableList()
            )
        }
        confirm()
    }

    /** Asks for the PIN or biometrics as a payment does, for what is not the payment of the quote. */
    fun approve(onAnswer: (Boolean) -> Unit) = viewModelScope.launch {
        if (!_state.value.canQuote) {
            onAnswer(false)
            return@launch
        }
        var paymentSettings: SettingsData? = null
        readPaymentSettings { paymentSettings = it }
        val settings = paymentSettings
        if (settings == null || !settings.requiresPaymentAuth) {
            onAnswer(settings != null)
            return@launch
        }
        onApproval = onAnswer
        _state.update { it.copy(authenticationRequired = true) }
    }

    fun authenticationVerified() {
        if (_state.value.authenticationRequired) {
            onApproval?.let { onAnswer ->
                onApproval = null
                _state.update { it.copy(authenticationRequired = false) }
                onAnswer(true)
                return
            }
            _state.value.spendingQuote?.let {
                _state.update { state -> state.copy(authenticationRequired = false) }
                sendSpending(it)
                return
            }
            val quote = _state.value.quote ?: return
            _state.update { it.copy(authenticationRequired = false) }
            send(quote)
        }
    }
    fun cancelAuthentication() {
        _state.update { it.copy(authenticationRequired = false) }
        onApproval?.let { onAnswer ->
            onApproval = null
            onAnswer(false)
        }
    }

    fun edit() {
        spendingTracking?.cancel()
        routeRetry?.cancel()
        requotedExpiredSubmission = false
        // A route lookup still running for the review being left never decides the next one.
        quoteGeneration++
        // Leaving the review or the send pays from USDT again; the next quote looks up Spending again.
        _state.update { it.reset().copy(source = UsdtPaySource.USDT, canPayFromSpending = false) }
    }

    /**
     * Pays from [source] instead, dropping the quote and quoting again. Spending is offered only where
     * [UsdtSendState.canPayFromSpending].
     */
    fun selectSource(
        source: UsdtPaySource,
        recipient: String,
        amount: String,
        destination: UsdtDestination,
        isAmountFixed: Boolean = false,
    ) {
        val state = _state.value
        if (state.source == source || !state.canQuote) return
        if (source == UsdtPaySource.SPENDING && !state.canPayFromSpending) return
        maximumQuote = null
        maximumSpendingQuote = null
        usdtPickedFor = (recipient to destination).takeIf { source == UsdtPaySource.USDT }
        _state.update { it.copy(source = source) }
        quote(recipient, amount, destination, isAmountFixed, isSourcePicked = true)
    }

    /** Keeps the reviewed quote when a warning is declined; the warning shows again on the next swipe. */
    fun dismissWarning() = _state.update { it.copy(warning = null) }

    // One automatic requote per expired submission; a later expiry waits for the user's own retry.
    private var requotedExpiredSubmission = false

    /** Replaces an expired quote and keeps the review, telling the user to check the new fee and swipe again. */
    fun requote(recipient: String, amount: String, destination: UsdtDestination) = viewModelScope.launch {
        if (_state.value.error != R.string.usdt__error_expired || requotedExpiredSubmission) return@launch
        requotedExpiredSubmission = true
        _state.update { it.copy(error = null) }
        quote(recipient, amount, destination).join()
        _state.update { if (it.quote != null) it.copy(error = R.string.usdt__error_quote_refreshed) else it }
    }

    fun retryRecovery() = viewModelScope.launch {
        val current = state.value
        val quote = current.quote ?: return@launch
        if (!current.submitted || !current.canRetryRecovery || current.retryingRecovery) return@launch
        _state.update { it.copy(retryingRecovery = true) }
        try {
            val result = repo.retryTransfer(quote.id)
            if (!_state.value.submitted || _state.value.quote?.id != quote.id) return@launch
            result
                .onSuccess {
                    if (repo.recoveryGeneration != submissionFailureGeneration) {
                        _state.update { it.copy(error = null, canRetryRecovery = false) }
                    }
                }
                .onFailure { error ->
                    submissionFailureGeneration = repo.recoveryGeneration
                    _state.update { it.copy(error = error.messageResource()) }
                }
        } finally {
            _state.update {
                if (it.submitted && it.quote?.id == quote.id) it.copy(retryingRecovery = false) else it
            }
        }
    }

    private data class PreparedQuote(val quote: UsdtQuote, val amount: String, val sender: String)

    private data class SpendingRoute(
        val recipient: String,
        val destination: UsdtDestination,
        val route: CrossChainRoutePair?,
    )

    /**
     * Whether Spending can pay [recipient] on [destination]: never for a Paykit payment, which settles with a proof an
     * Orchestra delivery can't give, and only while Spark can send and a route pays that network.
     */
    private suspend fun canPayFromSpending(recipient: String, destination: UsdtDestination): Boolean {
        if (requiresPaymentContext || !sparkRepo.canPayUsdt()) return false
        return spendingRoute(recipient, destination) != null
    }

    private fun isUsdtPicked(recipient: String, destination: UsdtDestination) =
        usdtPickedFor == recipient to destination

    private suspend fun spendingRoute(recipient: String, destination: UsdtDestination): CrossChainRoutePair? {
        spendingRoute?.takeIf { it.recipient == recipient && it.destination == destination }?.let { return it.route }
        val generation = quoteGeneration
        val result = sparkRepo.usdtRoute(recipient, destination)
            .onFailure { Logger.warn("Failed to load the USDT route from Spending", it, context = TAG) }
        val route = result.getOrNull()
        if (route != null) spendingRoute = SpendingRoute(recipient, destination, route)
        if (result.isFailure && generation == quoteGeneration) retrySpendingRoute(recipient, destination, generation)
        return route
    }

    /**
     * Asks again for a Spending route whose lookup failed, as while offline, until one answers, so the review offers
     * Spending once it can pay. A new quote, a payment sent, or no review shown ends it.
     */
    private fun retrySpendingRoute(recipient: String, destination: UsdtDestination, generation: Long) {
        routeRetry?.cancel()
        routeRetry = viewModelScope.launch {
            var wait = ROUTE_RETRY_DELAY
            while (generation == quoteGeneration && !_state.value.submitted) {
                delay(wait)
                val state = _state.value
                val isReviewGone = !state.busy && state.quote == null && state.spendingQuote == null
                if (generation != quoteGeneration || state.submitted || isReviewGone) return@launch
                val result = sparkRepo.usdtRoute(recipient, destination)
                if (result.isFailure) {
                    wait = minOf(wait * 2, ROUTE_RETRY_MAX_DELAY)
                    continue
                }
                val route = result.getOrNull() ?: return@launch
                spendingRoute = SpendingRoute(recipient, destination, route)
                if (generation == quoteGeneration && !_state.value.submitted && !requiresPaymentContext &&
                    sparkRepo.canPayUsdt()
                ) {
                    _state.update { it.copy(canPayFromSpending = true) }
                }
                return@launch
            }
        }
    }

    private suspend fun quoteSpending(recipient: String, amount: String, destination: UsdtDestination) {
        val now = nowTimestamp().epochSecond.toULong() + QUOTE_REUSE_MARGIN_SECS
        val maximum = maximumSpendingQuote?.takeIf {
            it.recipient == recipient && it.destination == destination && usdtFormatAmount(it.usdtAmount) == amount
        }
        val reusable = preparedSpendingQuote?.takeIf {
            it.recipient == recipient && it.destination == destination && usdtFormatAmount(it.usdtAmount) == amount &&
                (it.expiresAt ?: 0uL) > now
        }
        preparedSpendingQuote = null
        val result = when {
            maximum == null -> {
                maximumSpendingQuote = null
                reusable?.let { Result.success(it) } ?: runSuspendCatching {
                    val route = spendingRoute(recipient, destination) ?: throw UsdtSpendingError.Unavailable()
                    val usdtAmount = PaykitAmount.parseInput(PaykitAsset.USDT, amount).atomic
                    val sats = usdtToSats(amount, currencyRepo.currencyState.value.paykitRate, nowMillis())
                    sparkRepo.quoteUsdt(recipient, destination, route, usdtAmount, sats).getOrThrow()
                }
            }
            (maximum.expiresAt ?: 0uL) > now -> Result.success(maximum)
            else -> quoteSpendingMaximum(recipient, destination).onSuccess { maximumSpendingQuote = it }
        }
        result.onSuccess { quote ->
            if (!quote.isMaximum) preparedSpendingQuote = quote
            _state.update { it.copy(spendingQuote = quote, busy = false) }
        }.onFailure { error ->
            Logger.warn("Failed to quote USDT from Spending with '${error.javaClass.simpleName}'", context = TAG)
            _state.update { it.failedSpendingQuote(error) }
        }
    }

    /**
     * Quotes all of Spending, its fees included; the quote's USDT amount is what the recipient gets plus the fee, so
     * no exchange rate is needed. An Orchestra deposit is a Spark transfer, which never pays the Lightning service
     * fee, so none of the balance is kept back for it.
     */
    private suspend fun quoteSpendingMaximum(
        recipient: String,
        destination: UsdtDestination,
    ): Result<UsdtSpendingQuote> = runSuspendCatching {
        val route = spendingRoute(recipient, destination) ?: throw UsdtSpendingError.Unavailable()
        val sats = sparkRepo.state.value.spendingSats
        sparkRepo.quoteUsdt(recipient, destination, route, usdtAmount = 0uL, sats, isMaximum = true).getOrThrow()
    }

    private suspend fun confirmSpending(quote: UsdtSpendingQuote) {
        _state.update { it.copy(busy = true) }
        var paymentSettings: SettingsData? = null
        try {
            readPaymentSettings { paymentSettings = it }
        } finally {
            _state.update { if (it.spendingQuote?.id == quote.id) it.copy(busy = false) else it }
        }
        val settings = paymentSettings ?: return
        if (_state.value.spendingQuote?.id != quote.id) return
        val transferFee = runCatching {
            satsToUsdt(quote.transferFeeSats, currencyRepo.currencyState.value.paykitRate, nowMillis())
        }.getOrDefault(0uL)
        val warnings = quote.warnings(sparkRepo.state.value.spendingSats, settings.enableSendAmountWarning, transferFee)
        val warning = warnings.firstOrNull { it !in _state.value.confirmedWarnings }
        if (warning != null) {
            _state.update { it.copy(warning = warning) }
            return
        }
        if (settings.requiresPaymentAuth) {
            _state.update { it.copy(authenticationRequired = true) }
        } else {
            sendSpending(quote)
        }
    }

    /** The id and recipient of a Spending send whose outcome isn't on screen yet (see `SparkRepo.finishUsdtSend`). */
    private var unfinishedSpendingSend: Pair<String, String>? = null

    /** The submitted screen shows the Spending send's outcome, so its journal can close or mark it seen. */
    fun spendingOutcomeShown() {
        val (id, recipient) = unfinishedSpendingSend ?: return
        unfinishedSpendingSend = null
        viewModelScope.launch { sparkRepo.finishUsdtSend(id, recipient) }
    }

    /** Sends [quote] once: a second swipe, or a send racing this one, sends nothing. */
    private fun sendSpending(quote: UsdtSpendingQuote) = viewModelScope.launch {
        val state = _state.value
        if (state.spendingQuote?.id != quote.id || state.busy || state.submitted || isSendingFromSpending) {
            return@launch
        }
        isSendingFromSpending = true
        maximumSpendingQuote = null
        preparedSpendingQuote = null
        _state.update { it.copy(busy = true, error = null) }
        try {
            // A USDT payment to this recipient still pending may deliver too, so Spending doesn't pay meanwhile.
            val isUsdtPending = repo.hasPendingSend(quote.recipient).getOrElse {
                _state.update { state -> state.failedSpendingQuote(it) }
                return@launch
            }
            if (isUsdtPending) {
                _state.update { it.failedSpendingQuote(UsdtException.PendingTransfer()) }
                return@launch
            }
            sparkRepo.sendUsdt(quote)
                .onSuccess { payment ->
                    requotedExpiredSubmission = false
                    _state.update { it.copy(busy = false, submitted = true, spendingPayment = payment) }
                    unfinishedSpendingSend = payment.id to quote.recipient
                    trackSpending(payment.id)
                }
                .onFailure { error ->
                    if (error is UsdtSpendingError.QuoteExpired && !requotedExpiredSubmission) {
                        requotedExpiredSubmission = true
                        _state.update { it.copy(busy = false, spendingQuote = null) }
                        requoteSpending(quote)
                        return@onFailure
                    }
                    // A send that may have gone out stays on Spending, where its retry waits for it to settle.
                    _state.update {
                        val staysOnSpending =
                            error is UsdtSpendingError.Pending || error is UsdtSpendingError.SentEarlier
                        if (staysOnSpending) it.failedQuote(error) else it.failedSpendingQuote(error)
                    }
                }
        } finally {
            isSendingFromSpending = false
        }
    }

    /** Replaces the expired [expired] and keeps the review, telling the user to check the new fee and swipe again. */
    private suspend fun requoteSpending(expired: UsdtSpendingQuote) {
        _state.update { it.copy(busy = true) }
        val result = if (expired.isMaximum) {
            quoteSpendingMaximum(expired.recipient, expired.destination)
        } else {
            runSuspendCatching {
                val route = spendingRoute(expired.recipient, expired.destination)
                    ?: throw UsdtSpendingError.Unavailable()
                val sats = usdtToSats(
                    usdtFormatAmount(expired.usdtAmount),
                    currencyRepo.currencyState.value.paykitRate,
                    nowMillis(),
                )
                sparkRepo.quoteUsdt(expired.recipient, expired.destination, route, expired.usdtAmount, sats)
                    .getOrThrow()
            }
        }
        result.onSuccess { quote ->
            if (quote.isMaximum) maximumSpendingQuote = quote
            _state.update {
                // The new quote's fee or debit may be higher, so its warnings are confirmed again.
                it.copy(
                    spendingQuote = quote,
                    busy = false,
                    error = R.string.usdt__error_quote_refreshed,
                    confirmedWarnings = persistentListOf(),
                )
            }
        }.onFailure { error -> _state.update { it.failedSpendingQuote(error) } }
    }

    /** Follows payment [id] as Spark reports it, and reads it again while Orchestra delivers it. */
    private fun trackSpending(id: String) {
        spendingTracking?.cancel()
        spendingTracking = viewModelScope.launch {
            val updates = launch {
                sparkRepo.usdtSpendingPayments.filter { it.id == id }.collect { onSpendingPayment(it) }
            }
            while (_state.value.spendingPayment?.isSettled != true) {
                delay(SPENDING_POLL_INTERVAL)
                sparkRepo.usdtSpendingPayment(id)
                    .onSuccess { onSpendingPayment(it) }
                    .onFailure { Logger.warn("Failed to read USDT payment '$id' from Spending", it, context = TAG) }
            }
            updates.cancel()
        }
    }

    private fun onSpendingPayment(payment: UsdtSpendingPayment) {
        _state.update {
            if (it.spendingPayment?.id != payment.id) return@update it
            // A read that lands after a settled update is older, and never takes the payment back to pending.
            if (it.spendingPayment.isSettled && !payment.isSettled) return@update it
            // An update without Orchestra's details keeps the ones already read.
            it.copy(spendingPayment = payment.copy(transfer = payment.transfer ?: it.spendingPayment.transfer))
        }
    }

    private fun send(quote: UsdtQuote) = viewModelScope.launch {
        if (_state.value.quote?.id != quote.id) return@launch
        if (_state.value.busy) return@launch
        maximumQuote = null
        preparedQuote = null
        requotedExpiredSubmission = false
        _state.update { it.copy(busy = true, error = null) }
        runSuspendCatching {
            // A payment from Spending whose outcome is unknown may already pay this recipient.
            sparkRepo.heldUsdtSend(quote.recipient)?.let { throw it }
            val payment = sendPayment
            if (requiresPaymentContext && payment == null) throw PaykitPaymentRequestError.RequestUnavailable
            if (payment != null) payment(quote) else repo.send(quote).getOrThrow()
        }
            .onSuccess {
                _state.update { it.copy(submitted = true) }
            }
            .onFailure { error ->
                Logger.warn("Failed to send USDT with '${error.javaClass.simpleName}'", context = TAG)
                val transfer = wallet.value.transfers.firstOrNull { it.id == quote.id }
                val recorded = transfer != null
                submissionFailureGeneration = repo.recoveryGeneration
                _state.update {
                    it.copy(
                        submitted = recorded,
                        busy = false,
                        quote = quote.takeIf { recorded },
                        error = error.messageResource(),
                        submissionErrorStatus = transfer?.status,
                        submissionDeadlineExpired = error is UsdtException.SubmissionDeadlineExpired,
                        canRetryRecovery = recorded && error is UsdtException.BackupUnavailable,
                    )
                }
            }
    }
}

/** Where a USDT payment is paid from: the USDT wallet, or Spending's bitcoin through Orchestra. */
enum class UsdtPaySource { USDT, SPENDING }

@Stable
data class UsdtSendState(
    val preparingMaximum: Boolean = false,
    val quote: UsdtQuote? = null,
    val source: UsdtPaySource = UsdtPaySource.USDT,
    /** Spending can pay this address on its network, so the review offers it. */
    val canPayFromSpending: Boolean = false,
    val spendingQuote: UsdtSpendingQuote? = null,
    val spendingPayment: UsdtSpendingPayment? = null,
    val busy: Boolean = false,
    val submitted: Boolean = false,
    val retryingRecovery: Boolean = false,
    val canRetryRecovery: Boolean = false,
    val submissionErrorStatus: UsdtTransferStatus? = null,
    val submissionDeadlineExpired: Boolean = false,
    val authenticationRequired: Boolean = false,
    val warning: SanityWarning? = null,
    val confirmedWarnings: ImmutableList<SanityWarning> = persistentListOf(),
    @StringRes val error: Int? = null,
    val errorAmount: String? = null,
    @StringRes val refreshError: Int? = null,
) {
    val canQuote: Boolean
        get() = !busy && !submitted && !authenticationRequired && warning == null

    /** A quote is under review, from USDT or from Spending. */
    val hasQuote: Boolean
        get() = quote != null || spendingQuote != null

    /** A fresh state for the next quote, which keeps the source picked and whether Spending can pay. */
    fun reset(busy: Boolean = false, preparingMaximum: Boolean = false) = UsdtSendState(
        busy = busy,
        preparingMaximum = preparingMaximum,
        refreshError = refreshError,
        source = source,
        canPayFromSpending = canPayFromSpending,
    )

    fun failedQuote(error: Throwable, preparingMaximum: Boolean = this.preparingMaximum) = copy(
        error = error.messageResource(),
        errorAmount = error.bridgeLimit(),
        busy = false,
        preparingMaximum = preparingMaximum,
        spendingQuote = null,
    )

    /** A failed quote from Spending, which pays from USDT again so the amount page never stays on Spending. */
    fun failedSpendingQuote(error: Throwable, preparingMaximum: Boolean = this.preparingMaximum) =
        failedQuote(error, preparingMaximum).copy(source = UsdtPaySource.USDT)

    fun submissionError(status: UsdtTransferStatus?): Int? {
        if (status == null || status == UsdtTransferStatus.CONFIRMED) return null
        val expiredFailure = submissionDeadlineExpired && submissionErrorStatus == UsdtTransferStatus.PENDING &&
            status == UsdtTransferStatus.FAILED
        return error.takeIf { status == submissionErrorStatus || expiredFailure }
    }
}

private fun UsdtQuote.warnings(balance: ULong?, warnOver100: Boolean): List<SanityWarning> = buildList {
    if (balance != null && amount > balance / 2u) add(SanityWarning.OVER_HALF_USDT_BALANCE)
    if (warnOver100 && amount > 100_000_000u) add(SanityWarning.VALUE_OVER_100_USD)
    val totalCost = USat(maximumFee) + USat(USat(amount) - USat(receivedAmount))
    if (totalCost > 10_000_000u) add(SanityWarning.FEE_OVER_10_USD)
    if (totalCost > amount / 2u) add(SanityWarning.FEE_OVER_HALF_VALUE)
}

/**
 * The send warnings of a payment from Spending, as a regular Spending send checks them, in USDT base units:
 * [transferFee] is Spark's transfer fee at the current price.
 */
internal fun UsdtSpendingQuote.warnings(
    spendingSats: ULong,
    warnOver100: Boolean,
    transferFee: ULong,
): List<SanityWarning> = buildList {
    if (debitSats > spendingSats / 2u) add(SanityWarning.OVER_HALF_BALANCE)
    if (warnOver100 && usdtAmount > 100_000_000u) add(SanityWarning.VALUE_OVER_100_USD)
    val totalFee = fee.safe() + transferFee.safe()
    if (totalFee > usdtAmount / 2u) add(SanityWarning.FEE_OVER_HALF_VALUE)
    if (totalFee > 10_000_000u) add(SanityWarning.FEE_OVER_10_USD)
}

/** Whether Orchestra's delivery of this payment ended, as delivered, failed or refunded. */
internal val UsdtSpendingPayment.isSettled: Boolean
    get() = isFailed || transfer?.isEnded == true

@StringRes
internal fun Throwable.messageResource(): Int = when (this) {
    is UsdtSpendingError -> messageResource()
    is PaykitAmountError -> messageResource()
    is PaykitPaymentRequestError.RequestExpired -> R.string.wallet__payment_request_expired
    is PaykitPaymentRequestError -> R.string.wallet__payment_request_unavailable
    is UsdtSelfSendError -> R.string.usdt__error_self_send
    is UsdtException.NotConfigured -> R.string.usdt__error_configuration
    is UsdtException.InvalidAmount -> R.string.usdt__error_amount
    is UsdtException.BridgeAmountTooSmall -> R.string.usdt__error_bridge_amount
    is UsdtException.BridgeAmountBelowMinimum -> if (minUsdCents != null) {
        R.string.usdt__deposit_minimum
    } else {
        R.string.usdt__error_bridge_minimum
    }
    is UsdtException.BridgeAmountAboveMaximum -> if (maxUsdCents != null) {
        R.string.usdt__deposit_maximum
    } else {
        R.string.usdt__error_bridge_maximum
    }
    is UsdtException.BridgeLiquidityUnavailable -> R.string.usdt__error_bridge_liquidity
    is UsdtException.InvalidAddress, is UsdtException.WrongNetwork -> R.string.usdt__error_address
    is UsdtException.InsufficientBalance -> R.string.usdt__error_balance
    is UsdtException.QuoteExpired -> R.string.usdt__error_expired
    is UsdtException.SubmissionDeadlineExpired -> R.string.wallet__payment_request_expired
    is UsdtException.PendingTransfer -> R.string.usdt__error_pending
    is UsdtException.DepositNeedsAttention -> R.string.usdt__deposit_attention
    is UsdtException.DepositNotFound -> R.string.usdt__deposit_not_found
    is UsdtException.DepositAuthorizationRejected -> R.string.usdt__deposit_authorization
    is UsdtException.DepositAmountOutOfRange -> R.string.usdt__deposit_amount_out_of_range
    is UsdtException.UnsupportedRoute -> R.string.usdt__error_route
    is UsdtException.InvalidCredentials -> R.string.usdt__error_wallet
    is UsdtException.ClockSkew -> R.string.usdt__error_clock
    is UsdtException.UnsupportedDelegation -> R.string.usdt__error_delegation
    is UsdtException.BackupUnavailable -> R.string.usdt__error_backup
    is UsdtException.InvalidBackup, is UsdtException.Storage -> R.string.usdt__error_storage
    is UsdtException.RateLimited -> R.string.usdt__error_rate_limit
    is UsdtException.LogRangeTooLarge, is UsdtException.InvalidResponse -> R.string.usdt__error_response
    is UsdtException.TransactionRejected -> if (reason == "Paymaster fee collection failed") {
        R.string.usdt__error_fee_collection
    } else {
        R.string.usdt__error_rejected
    }
    else -> R.string.usdt__error_network
}

@StringRes
private fun PaykitAmountError.messageResource(): Int = when (this) {
    PaykitAmountError.InvalidAmount -> R.string.usdt__error_amount
    PaykitAmountError.RateUnavailable -> R.string.wallet__payment_request_rate_unavailable
}

@StringRes
private fun UsdtSpendingError.messageResource(): Int = when (this) {
    is UsdtSpendingError.Unavailable -> R.string.usdt__error_route
    is UsdtSpendingError.AmountOutOfRange -> when {
        boundUsdCents != null && isTooSmall -> R.string.usdt__deposit_minimum
        boundUsdCents != null -> R.string.usdt__deposit_maximum
        isTooSmall -> R.string.usdt__error_bridge_minimum
        else -> R.string.usdt__error_bridge_maximum
    }
    is UsdtSpendingError.RouteUnavailable -> R.string.usdt__error_bridge_liquidity
    is UsdtSpendingError.InsufficientFunds -> R.string.usdt__error_balance_spending
    is UsdtSpendingError.QuoteExpired -> R.string.usdt__error_expired
    is UsdtSpendingError.Pending -> R.string.usdt__error_pending
    is UsdtSpendingError.SentEarlier -> R.string.usdt__error_sent_earlier
    is UsdtSpendingError.RateUnavailable -> R.string.wallet__payment_request_rate_unavailable
}

private fun Throwable.bridgeLimit(): String? = when (this) {
    is UsdtSpendingError.AmountOutOfRange -> boundUsdCents?.toString()?.usdCents()
    is UsdtException.BridgeAmountBelowMinimum -> minUsdCents?.usdCents()
    is UsdtException.BridgeAmountAboveMaximum -> maxUsdCents?.usdCents()
    else -> null
}

/**
 * Whether a failed USDT quote goes on from Spending, which a payment to the wallet's own address never does. The
 * address is compared too, since an error such as a rate limit comes before USDT's own-address check.
 */
internal fun Throwable?.fallsBackToSpending(recipient: String, ownAddress: String): Boolean =
    this != null && this !is UsdtSelfSendError &&
        !(ownAddress.isNotEmpty() && recipient.trim().equals(ownAddress, ignoreCase = true))
