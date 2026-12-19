package to.bitkit.ui.screens.paymentrequests

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.ListEndpoint
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.env.Defaults
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Requests a payment from a contact: recipient, amount, then note, expiry and rails, then the sent request. */
@HiltViewModel
class CreatePaymentRequestViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val requests: PaykitWalletRequests,
    private val lightningRepo: LightningRepo,
    private val walletRepo: WalletRepo,
    private val settingsStore: SettingsStore,
    private val usdtPreferences: UsdtPreferencesRepo,
    private val activityRepo: ActivityRepo,
    private val pubkyRepo: PubkyRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "CreatePaymentRequestViewModel"

        /** How long the contacts check stays subscribed after the screen stops listening. */
        private const val SUBSCRIPTION_TIMEOUT_MS = 5_000L

        /**
         * Whether Receive offers a request to a contact: Paykit payments on, someone to ask, and an identity that isn't
         * Pubky Ring's, which has no Paykit wallet to send from. [isRing] is read only when the rest allows a request.
         */
        suspend fun canRequestFromContacts(
            arePaymentsAvailable: Boolean,
            isUiEnabled: Boolean,
            hasContacts: Boolean,
            isRing: suspend () -> Boolean,
        ): Boolean = arePaymentsAvailable && isUiEnabled && hasContacts && !isRing()
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    /** Whether Receive offers a request to a contact, as [canRequestFromContacts] decides. */
    val canRequestFromContacts: StateFlow<Boolean> = combine(
        settingsStore.isPaykitEnabled,
        contacts,
    ) { enabled, list ->
        canRequestFromContacts(
            arePaymentsAvailable = PaykitFeatureFlags.arePaymentsAvailable,
            isUiEnabled = PaykitFeatureFlags.isUiEnabled(enabled),
            hasContacts = list.isNotEmpty(),
            isRing = { pubkyRepo.isRingAdoptedIdentity() },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS), false)

    private val _uiState = MutableStateFlow(CreatePaymentRequestUiState())
    val uiState: StateFlow<CreatePaymentRequestUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            // As paying reads it: a wallet holding USDT or a USDT transfer has USDT on.
            val isUsdtEnabled = usdtPreferences.enabled.first()
            // A subscription is bitcoin only, whenever it started.
            _uiState.update { it.copy(isUsdtEnabled = isUsdtEnabled && it.frequency == null) }
        }
        viewModelScope.launch {
            requests.changes.collect { refreshSent() }
        }
    }

    /** Starts the request for [payer] when no recipient was picked yet. */
    fun start(payer: String?) {
        if (payer == null || _uiState.value.payer != null) return
        selectRecipient(payer)
    }

    /**
     * Starts a request from the invoice being edited: its amount and note, so only the recipient is left to pick, with
     * nothing kept from a request started before.
     */
    fun prefill(sats: ULong, note: String) = _uiState.update {
        CreatePaymentRequestUiState(isUsdtEnabled = it.isUsdtEnabled).copy(
            amount = PaykitAmount(PaykitAsset.BTC, sats),
            note = note.take(PaymentRequestEndpoints.MAX_NOTE_LENGTH),
            canReceiveLightning = lightningRepo.canReceive(),
            hasPrefilledAmount = true,
        )
    }

    /** Starts a request from Receive's contacts, with nothing kept from an invoice edited before. */
    fun startFromContacts() = _uiState.update { CreatePaymentRequestUiState(isUsdtEnabled = it.isUsdtEnabled) }

    /**
     * Starts a subscription proposal, once per sheet: the same steps, with a frequency in place of the expiry and
     * rails.
     */
    fun startSubscription() {
        if (_uiState.value.frequency != null) return
        _uiState.update {
            CreatePaymentRequestUiState(isUsdtEnabled = false, frequency = SubscriptionFrequency.MONTHLY)
        }
    }

    fun setFrequency(frequency: SubscriptionFrequency) = _uiState.update {
        if (it.frequency == null) it else it.copy(frequency = frequency)
    }

    fun selectRecipient(publicKey: String) = _uiState.update { it.copy(payer = publicKey) }

    // A request being sent keeps the details it is sent with.
    fun setAmount(amount: PaykitAmount) = _uiState.update {
        if (it.isSending) it else it.copy(amount = amount, canReceiveLightning = lightningRepo.canReceive())
    }

    fun setNote(note: String) = _uiState.update {
        if (it.isSending) it else it.copy(note = note.take(PaymentRequestEndpoints.MAX_NOTE_LENGTH))
    }

    fun setExpiration(expiration: PaymentRequestExpiration) = _uiState.update {
        if (it.isSending) it else it.copy(expiration = expiration)
    }

    fun toggleRail(rail: PaymentRequestRail) = _uiState.update {
        if (it.isSending) return@update it
        val excluded = if (rail in it.excludedRails) it.excludedRails - rail else it.excludedRails + rail
        it.copy(excludedRails = excluded.toImmutableSet())
    }

    fun send() {
        val state = _uiState.value
        val payer = state.payer ?: return
        if (state.isSending || !state.canSend) return
        _uiState.update { it.copy(isSending = true) }
        viewModelScope.launch {
            val note = state.note.trim()
            val nowMs = nowMillis()
            val expiresAtMs = nowMs + state.expiration.duration.inWholeMilliseconds
            runSuspendCatching {
                state.frequency?.let {
                    return@runSuspendCatching requests.sendSubscription(payer, state.amount.atomic, note, it)
                }
                if (state.amount.asset == PaykitAsset.USDT) {
                    return@runSuspendCatching requests.sendUsdtRequest(payer, state.amount.atomic, note, expiresAtMs)
                }
                val sats = state.amount.atomic
                val endpoints = PaymentRequestEndpoints.build(
                    sats = sats,
                    note = note,
                    lifetime = (expiresAtMs - nowMs).milliseconds,
                    rails = state.selectedRails,
                    invoice = { amount, description, expiry ->
                        lightningRepo.createInvoice(amount, description, expiry).getOrThrow().also {
                            // A note too long for the description is kept for the payment, so its activity shows it.
                            if (description.isEmpty() && note.isNotEmpty()) activityRepo.keepRequestNote(it, note)
                        }
                    },
                    address = { walletRepo.getOnchainAddress().ifEmpty { walletRepo.newAddress().getOrThrow() } },
                )
                if (endpoints.isEmpty()) {
                    ToastEventBus.send(type = Toast.ToastType.ERROR, title = context.getString(R.string.common__error))
                    return@runSuspendCatching null
                }
                requests.sendRequest(payer, sats, note, expiresAtMs, endpoints)
            }.onSuccess { sent ->
                _uiState.update { it.copy(isSending = false, sent = sent) }
            }.onFailure {
                Logger.error("Failed to send payment request", it, context = TAG)
                ToastEventBus.send(it)
                _uiState.update { it.copy(isSending = false) }
            }
        }
    }

    private suspend fun refreshSent() {
        val id = _uiState.value.sent?.id ?: return
        runSuspendCatching { requests.sentRequests().firstOrNull { it.id == id } }
            .onSuccess { sent -> sent?.let { _uiState.update { state -> state.copy(sent = it) } } }
    }
}

@Immutable
data class CreatePaymentRequestUiState(
    val payer: String? = null,
    val amount: PaykitAmount = PaykitAmount(PaykitAsset.BTC, 0uL),
    val note: String = "",
    val expiration: PaymentRequestExpiration = PaymentRequestExpiration.Week,
    val excludedRails: ImmutableSet<PaymentRequestRail> = persistentSetOf(),
    val canReceiveLightning: Boolean = false,
    val isUsdtEnabled: Boolean = false,
    val isSending: Boolean = false,
    val sent: PaykitSentRequest? = null,
    /** The amount came from the invoice being edited, so the recipient step leads straight to the details. */
    val hasPrefilledAmount: Boolean = false,
    /** A subscription proposal's frequency; null for a one-time request. */
    val frequency: SubscriptionFrequency? = null,
) {
    val isSubscription: Boolean get() = frequency != null

    val availableRails: List<PaymentRequestRail>
        get() = if (amount.asset == PaykitAsset.BTC) {
            PaymentRequestEndpoints.available(amount.atomic, canReceiveLightning)
        } else {
            emptyList()
        }

    val selectedRails: List<PaymentRequestRail> get() = availableRails.filter { it !in excludedRails }

    val canSend: Boolean
        get() = amount.atomic > 0uL && when {
            isSubscription -> amount.asset == PaykitAsset.BTC
            else -> amount.asset == PaykitAsset.USDT || selectedRails.isNotEmpty()
        }
}

enum class PaymentRequestExpiration(val duration: Duration) {
    Hour(1.hours),
    Day(1.days),
    Week(7.days),
    Month(30.days),
}

/** Where a requested payment can land: savings take an on-chain address, spending a Lightning invoice. */
enum class PaymentRequestRail(val id: String) {
    Savings("savings"),
    Spending("spending"),
}

/** The endpoints a request from this wallet offers, each made fresh for the request when it is sent. */
object PaymentRequestEndpoints {
    /** A BOLT11 description holds at most this many bytes; a longer note travels only with the request. */
    const val MAX_INVOICE_DESCRIPTION_BYTES = 639

    /** The longest note a request carries. */
    const val MAX_NOTE_LENGTH = 256

    /** The shortest invoice lifetime, for a request that expires sooner. */
    private val MIN_INVOICE_LIFETIME = 60.seconds

    /** The rails a request for [sats] can offer. On-chain needs at least the dust limit, which payers refuse below. */
    fun available(sats: ULong, canReceiveLightning: Boolean): List<PaymentRequestRail> =
        PaymentRequestRail.entries.filter {
            when (it) {
                PaymentRequestRail.Savings -> sats >= Defaults.dustLimit.toULong()
                PaymentRequestRail.Spending -> canReceiveLightning
            }
        }

    /** An invoice for exactly [sats] that lives as long as the request, and an on-chain address, for [rails]. */
    suspend fun build(
        sats: ULong,
        note: String,
        lifetime: Duration,
        rails: List<PaymentRequestRail>,
        invoice: suspend (sats: ULong, description: String, expirySeconds: UInt) -> String,
        address: suspend () -> String,
    ): List<ListEndpoint> = buildList {
        if (PaymentRequestRail.Spending in rails) {
            val expiry = lifetime.coerceAtLeast(MIN_INVOICE_LIFETIME).inWholeSeconds
                .coerceAtMost(UInt.MAX_VALUE.toLong())
            val description = note.takeIf { it.toByteArray().size <= MAX_INVOICE_DESCRIPTION_BYTES }.orEmpty()
            add(ListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, invoice(sats, description, expiry.toUInt())))
        }
        if (PaymentRequestRail.Savings in rails) {
            val onchain = address()
            PaykitBitcoin.onchainIdentifier(onchain)?.let { add(ListEndpoint(it, onchain)) }
                ?: Logger.warn("Found no Paykit endpoint identifier for the receive address", context = "Endpoints")
        }
    }
}
