package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.ListEndpoint
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.env.Defaults
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.sanitizeNote
import to.bitkit.ext.toInvoiceText
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAmountError
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitExchangeRate
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PaykitRequestPrice
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.repositories.PaykitReceivingMethodsRepo
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.paykitRate
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitRequestSend
import to.bitkit.services.paykit.PaykitRequestSender
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSendWatch
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.ui.components.PaykitPaymentOption
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendPaused
import to.bitkit.ui.utils.toastDescription
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Requests a payment from a contact: recipient, amount, then note, expiry and rails, then the sent request. */
@HiltViewModel
class CreatePaymentRequestViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val requests: PaykitWalletRequests,
    private val sender: PaykitRequestSender,
    private val lightningRepo: LightningRepo,
    private val walletRepo: WalletRepo,
    private val currencyRepo: CurrencyRepo,
    private val activityRepo: ActivityRepo,
    private val targetsRepo: PaykitRequestTargetsRepo,
    private val clock: Clock,
    private val pubkyRepo: PubkyRepo,
    receivingMethods: PaykitReceivingMethodsRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "CreatePaymentRequestViewModel"

        /** How long the check of who can be asked stays subscribed after the screen stops listening. */
        private const val SUBSCRIPTION_TIMEOUT_MS = 5_000L
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    /** The contacts that can be asked for a payment. */
    val targets: StateFlow<PaykitPaymentRequestTargets> = targetsRepo.targets.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        PaykitPaymentRequestTargets(emptyList(), PaykitPaymentRequestTargetsStatus.Loading),
    )

    private val _uiState = MutableStateFlow(CreatePaymentRequestUiState())
    val uiState: StateFlow<CreatePaymentRequestUiState> = _uiState.asStateFlow()

    // The last send. An earlier one can still end, which changes nothing of what the user does since.
    @Volatile
    private var sending: PaykitRequestSend? = null

    init {
        viewModelScope.launch {
            receivingMethods.paykitReceivingMethods.collect { methods ->
                // A request being sent keeps the details it is sent with.
                _uiState.first { !it.isSending }
                _uiState.update { it.copy(receivingMethods = methods.toImmutableList()) }
            }
        }
        viewModelScope.launch {
            receivingMethods.lightningInboundSats.collect { sats ->
                _uiState.first { !it.isSending }
                _uiState.update { it.copy(lightningInboundSats = sats) }
            }
        }
        viewModelScope.launch {
            currencyRepo.currencyState.map { it.paykitRate }.distinctUntilChanged().collect { rate ->
                _uiState.first { !it.isSending }
                _uiState.update { it.copy(rate = rate, pricedAtMillis = clock.now().toEpochMilliseconds()) }
            }
        }
        viewModelScope.launch {
            requests.changes.collect { refreshSent() }
        }
        viewModelScope.launch {
            _uiState.map { state -> state.payer.takeIf { state.needsOnchainAddress } }
                .distinctUntilChanged()
                .filterNotNull()
                .collectLatest { walletRepo.prepareRequestAddress(it) }
        }
    }

    /** Starts the request for [payer] when no recipient was picked yet. */
    fun start(payer: String?) {
        if (payer == null || _uiState.value.payer != null) return
        selectRecipient(payer)
    }

    /**
     * Starts a request from the invoice being edited: its amount and note, so only the recipient is left to pick, with
     * nothing kept from a request started before. One still being sent keeps its details, as for any other change.
     */
    fun prefill(sats: ULong, note: String) = change {
        CreatePaymentRequestUiState(
            amount = PaykitAmount(PaykitAsset.BTC, sats),
            note = note.sanitizeNote(PaymentRequestEndpoints.MAX_NOTE_LENGTH),
            receivingMethods = it.receivingMethods,
            lightningInboundSats = it.lightningInboundSats,
            rate = it.rate,
            pricedAtMillis = it.pricedAtMillis,
            hasPrefilledAmount = true,
        )
    }

    /** Starts a request from Receive's contacts, with nothing kept from an invoice edited before. */
    fun startFromContacts() = change {
        CreatePaymentRequestUiState(
            receivingMethods = it.receivingMethods,
            lightningInboundSats = it.lightningInboundSats,
            rate = it.rate,
            pricedAtMillis = it.pricedAtMillis,
        )
    }

    /** Reads the contacts again for the recipient step when they weren't loaded yet. */
    fun loadContactsIfNeeded() {
        viewModelScope.launch { targetsRepo.loadContactsIfNeeded() }
    }

    fun selectRecipient(publicKey: String) = change { it.copy(payer = publicKey) }

    fun setAmount(amount: PaykitAmount) = change { it.copy(amount = amount) }

    fun setNote(note: String) = change {
        it.copy(note = note.sanitizeNote(PaymentRequestEndpoints.MAX_NOTE_LENGTH))
    }

    fun setExpiration(expiration: PaymentRequestExpiration) = change { it.copy(expiration = expiration) }

    fun toggleMethod(option: PaykitPaymentOption) = change {
        val excluded = if (option in it.excludedMethods) it.excludedMethods - option else it.excludedMethods + option
        it.copy(excludedMethods = excluded.toImmutableSet())
    }

    // A request being sent keeps the details it is sent with, also while the user is back at an earlier step.
    private fun change(update: (CreatePaymentRequestUiState) -> CreatePaymentRequestUiState) = _uiState.update {
        if (it.isSending) it else update(it)
    }

    /** [shown] are the chosen ways to be paid as the screen showed them: Send may leave one out, never add one. */
    fun send(shown: ImmutableList<String>) {
        if (_uiState.value.isSending) return
        // Read again as the request is built: the rate and its age decide which ways are offered and at what price.
        val pricedAt = clock.now()
        _uiState.update {
            it.copy(rate = currencyRepo.currencyState.value.paykitRate, pricedAtMillis = pricedAt.toEpochMilliseconds())
        }
        val state = _uiState.value
        val payer = state.payer ?: return
        if (state.amount.atomic == 0uL) return
        val methods = state.selectedMethods.filter { it in shown }.toImmutableList()
        // The user asks for it as the identity signed in now, never as one that signs in meanwhile.
        val signIn = pubkyRepo.signIn.value
        if (sender.isOffline) {
            viewModelScope.launch { showSendError(PaykitRequestsError.Offline()) }
            return
        }
        if (methods.isEmpty()) {
            viewModelScope.launch {
                ToastEventBus.send(type = Toast.ToastType.ERROR, title = context.getString(R.string.common__error))
            }
            return
        }
        val started = PaykitRequestSend()
        sending = started
        _uiState.update { it.copy(isSending = true) }
        sender.start(
            started = started,
            send = { watch -> sendRequest(state, methods, payer, signIn, pricedAt, watch) },
            onUnanswered = { show(it, started, signIn) },
            onEnd = { result ->
                result.onSuccess { show(it, started, signIn) }.onFailure {
                    onSendFailed(it, signIn)
                    _uiState.update { state -> if (sending === started) state.copy(isSending = false) else state }
                }
                // Paykit can refuse it just before it is shown as queued.
                refreshSent()
            },
        )
    }

    // The sheet shows how the request stands; once it is gone, a notice says so if the request failed.
    private suspend fun show(sent: PaykitSentRequest, started: PaykitRequestSend, signIn: PubkySignIn?) {
        _uiState.update {
            val isItsScreen = sending === started && (it.isSending || it.sent?.id == sent.id)
            if (isItsScreen) it.copy(isSending = false, sent = if (isCurrent(signIn)) sent else it.sent) else it
        }
        if (viewModelScope.isActive || !isCurrent(signIn)) return
        if (sent.status == PaykitSentRequest.Status.FAILED) {
            toastError(context.getString(R.string.settings__support__title_unsuccess))
        }
    }

    // Whoever signs in while a request is sent has nothing to do with it, so they aren't told how it ended.
    private fun isCurrent(signIn: PubkySignIn?): Boolean = pubkyRepo.signIn.value == signIn

    private suspend fun onSendFailed(error: Throwable, signIn: PubkySignIn?) {
        if (error == PubkyContactError.SignInChanged) {
            Logger.info("Stopped sending a payment request after a sign-out", context = TAG)
            return
        }
        Logger.error("Failed to send payment request", error, context = TAG)
        if (isCurrent(signIn)) showSendError(error)
    }

    private suspend fun sendRequest(
        state: CreatePaymentRequestUiState,
        methods: ImmutableList<String>,
        payer: String,
        signIn: PubkySignIn?,
        pricedAt: Instant,
        watch: PaykitSendWatch,
    ): PaykitSentRequest {
        val note = state.note.trim()
        val now = clock.now()
        val lifetime = state.expiration.duration
        val price = PaykitRequestPrice.at(state.amount, methods, state.rate, pricedAt)
        return requests.sendRequest(
            payer = payer,
            price = price,
            note = note,
            expiresAtMs = (now + lifetime).toEpochMilliseconds(),
            endpoints = runSuspendCatching { endpoints(payer, price, note, lifetime, methods) }
                .getOrElse { throw EndpointUnavailableError(it) },
            watch = watch,
            isCurrent = { isCurrent(signIn) },
        )
    }

    /** The user goes back from a request being sent: it isn't sent, unless its order is kept already. */
    fun leaveSend() {
        if (sending?.leave() == true) _uiState.update { it.copy(isSending = false) }
    }

    override fun onCleared() {
        sending?.leave()
    }

    private suspend fun endpoints(
        payer: String,
        price: PaykitRequestPrice,
        note: String,
        lifetime: Duration,
        methods: List<String>,
    ) = PaymentRequestEndpoints.build(
        sats = price.sats,
        note = note,
        lifetime = lifetime,
        methods = methods,
        invoice = { amount, description, expiry ->
            lightningRepo.createInvoice(amount, description, expiry).getOrThrow().also {
                // One made after the send ended is never used.
                currentCoroutineContext().ensureActive()
                // A note too long for the description is kept for the payment, so its activity shows it.
                if (description.isEmpty() && note.isNotEmpty()) activityRepo.keepRequestNote(it, note)
            }
        },
        address = { walletRepo.newRequestAddress(payer).getOrThrow() },
        usdt = { requests.usdtEndpoint() },
    )

    private suspend fun showSendError(error: Throwable) {
        if (ToastEventBus.sendPaused(error, context)) return
        val description = when (error) {
            is PaykitRequestsError.RecipientUnavailable ->
                context.getString(R.string.wallet__payment_request_recipient_unavailable)

            is PaykitAmountError.RateUnavailable ->
                context.getString(R.string.wallet__payment_request_rate_unavailable)

            is EndpointUnavailableError -> context.getString(R.string.other__try_again)

            else -> error.toastDescription(context)?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.common__error_body)
        }
        toastError(description)
    }

    private suspend fun toastError(description: String) = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = description,
    )

    private suspend fun refreshSent() {
        val id = _uiState.value.sent?.id ?: return
        runSuspendCatching { requests.sentRequests().firstOrNull { it.id == id } }
            .onSuccess { sent ->
                _uiState.update { if (sent != null && it.sent?.id == id) it.copy(sent = sent) else it }
            }
    }
}

/** An invoice or address the request offers couldn't be made, as without a connection. Its own text is a raw detail. */
private class EndpointUnavailableError(cause: Throwable) : AppError(cause)

@Immutable
data class CreatePaymentRequestUiState(
    val payer: String? = null,
    val amount: PaykitAmount = PaykitAmount(PaykitAsset.BTC, 0uL),
    val note: String = "",
    val expiration: PaymentRequestExpiration = PaymentRequestExpiration.Week,
    /** The endpoint identifiers this wallet can be paid by now. */
    val receivingMethods: ImmutableList<String> = persistentListOf(),
    /** The most the channels can take in over Lightning, null when nothing limits it. */
    val lightningInboundSats: ULong? = null,
    val excludedMethods: ImmutableSet<PaykitPaymentOption> = persistentSetOf(),
    /** The market rate a dollar amount is quoted at, null while none is known. */
    val rate: PaykitExchangeRate? = null,
    /** When the ways to be paid were last judged by [rate]'s age, null to take it as fresh. */
    val pricedAtMillis: Long? = null,
    val isSending: Boolean = false,
    val sent: PaykitSentRequest? = null,
    /** The amount came from the invoice being edited, so the recipient step leads straight to the details. */
    val hasPrefilledAmount: Boolean = false,
) {
    /** The ways this request can be paid. */
    val availableMethods: ImmutableList<String>
        get() = PaymentRequestEndpoints.available(
            amount = amount,
            methods = receivingMethods,
            rate = rate,
            lightningInboundSats = lightningInboundSats,
            excluded = excludedEndpoints,
            nowMillis = pricedAtMillis ?: rate?.timestampMillis ?: 0,
        ).toImmutableList()

    val selectedMethods: ImmutableList<String>
        get() {
            val excluded = excludedEndpoints
            return availableMethods.filter { it !in excluded }.toImmutableList()
        }

    private val excludedEndpoints: Set<String>
        get() = excludedMethods.flatMapTo(mutableSetOf()) { it.endpoints(receivingMethods) }

    /** Whether this request takes an on-chain address as filled in so far. While it has no amount, any may follow. */
    val needsOnchainAddress: Boolean
        get() {
            val methods = if (amount.atomic == 0uL) receivingMethods else availableMethods
            return PaykitPaymentOption.Savings !in excludedMethods &&
                PaykitPaymentOption.Savings.endpoints(methods).isNotEmpty()
        }

    val canSend: Boolean get() = amount.atomic > 0uL && selectedMethods.isNotEmpty()
}

/** The endpoints a request from this wallet offers, each made fresh for the request when it is sent. */
object PaymentRequestEndpoints {
    /** A BOLT11 description holds at most this many bytes; a longer note travels only with the request. */
    const val MAX_INVOICE_DESCRIPTION_BYTES = 639

    /** The longest note a request carries. */
    const val MAX_NOTE_LENGTH = 256

    /** The shortest invoice lifetime, for a request that expires sooner. */
    private val MIN_INVOICE_LIFETIME = 60.seconds

    /**
     * The ways in [methods] that a request for [amount] can be paid. On-chain needs more than the dust limit, which
     * payers refuse, and Lightning takes no more than [lightningInboundSats]; a dollar amount is held to both in the
     * sats [rate] quotes. A way that needs a rate is left out while there is none that is fresh at [nowMillis], as long
     * as another way the user didn't exclude remains: otherwise all stay, and sending says that the rate is missing.
     */
    fun available(
        amount: PaykitAmount,
        methods: List<String>,
        rate: PaykitExchangeRate? = null,
        lightningInboundSats: ULong? = null,
        excluded: Set<String> = emptySet(),
        nowMillis: Long = rate?.timestampMillis ?: 0,
    ): List<String> {
        // Only the size is asked here, so the rate's age doesn't count: sending prices the request at a fresh one.
        val sats = runCatching {
            amount.convertedTo(PaykitAsset.BTC, rate, rate?.timestampMillis ?: 0).atomic
        }.getOrNull()
        val isTooSmall = sats != null && sats <= Defaults.dustLimit.toULong()
        val isTooLarge = sats != null && lightningInboundSats != null && sats > lightningInboundSats
        val taking = methods.filter {
            when (MethodId.fromRawValue(it)) {
                MethodId.Bolt11 -> !isTooLarge
                MethodId.UsdtArbitrum, null -> true
                else -> !isTooSmall
            }
        }
        val needsRate = { method: String ->
            (method == MethodId.UsdtArbitrum.rawValue) == (amount.asset == PaykitAsset.BTC)
        }
        val isPriceable = rate != null && runCatching { rate.value(nowMillis) }.isSuccess
        val priced = if (isPriceable) taking else taking.filterNot(needsRate)
        return if (priced.any { it !in excluded }) priced else taking
    }

    /** An invoice for exactly [sats] that lives as long as the request, an on-chain address and USDT, for [methods]. */
    suspend fun build(
        sats: ULong?,
        note: String,
        lifetime: Duration,
        methods: List<String>,
        invoice: suspend (sats: ULong, description: String, expirySeconds: UInt) -> String,
        address: suspend () -> String,
        usdt: suspend () -> ListEndpoint,
    ): List<ListEndpoint> = buildList {
        if (sats != null && MethodId.Bolt11.rawValue in methods) {
            val expiry = lifetime.coerceAtLeast(MIN_INVOICE_LIFETIME).inWholeSeconds
                .coerceAtMost(UInt.MAX_VALUE.toLong())
            val description = note.toInvoiceText()
                .takeIf { it.toByteArray().size <= MAX_INVOICE_DESCRIPTION_BYTES }
                .orEmpty()
            add(ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, invoice(sats, description, expiry.toUInt())))
        }
        if (sats != null && methods.any { MethodId.fromRawValue(it)?.isOnchain == true }) {
            val onchain = address()
            add(ListEndpoint(checkNotNull(PaykitBitcoin.onchainIdentifier(onchain)), onchain))
        }
        if (MethodId.UsdtArbitrum.rawValue in methods) add(usdt())
    }
}
