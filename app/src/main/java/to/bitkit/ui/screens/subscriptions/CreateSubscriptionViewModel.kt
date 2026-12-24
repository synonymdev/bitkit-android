package to.bitkit.ui.screens.subscriptions

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import to.bitkit.R
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.PaykitPaymentRequestTargets
import to.bitkit.repositories.PaykitReceivingMethodsRepo
import to.bitkit.repositories.PaykitRequestTargetsRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitSubscriptionDraft
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.toSubscription
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.sendPaused
import to.bitkit.utils.Logger
import to.bitkit.utils.SubscriptionIcon
import javax.inject.Inject

/** Proposes a subscription to a contact. */
@HiltViewModel
class CreateSubscriptionViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val requests: PaykitWalletRequests,
    private val pubkyRepo: PubkyRepo,
    private val targetsRepo: PaykitRequestTargetsRepo,
    receivingMethodsRepo: PaykitReceivingMethodsRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "CreateSubscriptionViewModel"

        /** How long the check of who can be asked stays subscribed after the screen stops listening. */
        private const val SUBSCRIPTION_TIMEOUT_MS = 5_000L
    }

    val contacts: StateFlow<List<PubkyProfile>> = pubkyRepo.contacts

    /** The contacts a subscription can be proposed to. */
    val targets: StateFlow<PaykitPaymentRequestTargets> = targetsRepo.targets.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(SUBSCRIPTION_TIMEOUT_MS),
        PaykitPaymentRequestTargets(emptyList(), PaykitPaymentRequestTargetsStatus.Loading),
    )

    private val _uiState = MutableStateFlow(CreateSubscriptionUiState())
    val uiState: StateFlow<CreateSubscriptionUiState> = _uiState.asStateFlow()

    private var iconBytes: ByteArray? = null

    init {
        viewModelScope.launch {
            receivingMethodsRepo.paykitReceivingMethods.collect { methods ->
                _uiState.update { it.copy(receivingMethods = methods.toImmutableList()) }
            }
        }
    }

    /** Reads the contacts again for the recipient step when they weren't loaded yet. */
    fun loadContactsIfNeeded() {
        viewModelScope.launch { targetsRepo.loadContactsIfNeeded() }
    }

    fun loadIcon(uri: Uri) {
        _uiState.update { it.copy(isLoadingIcon = true) }
        viewModelScope.launch {
            withContext(ioDispatcher) { runSuspendCatching { SubscriptionIcon.load(context.contentResolver, uri) } }
                .onSuccess { bytes ->
                    iconBytes = bytes
                    _uiState.update { it.copy(iconUri = uri) }
                }
                .onFailure {
                    Logger.warn("Failed to load a subscription's icon", it, context = TAG)
                    toastError(R.string.subscriptions__icon_error)
                }
            _uiState.update { it.copy(isLoadingIcon = false) }
        }
    }

    fun onRateUnavailable() {
        viewModelScope.launch { toastError(R.string.wallet__payment_request_rate_unavailable) }
    }

    /** Proposes [draft] to [payer]. The proposal goes out also once its sheet, and this ViewModel with it, is gone. */
    fun create(draft: PaykitSubscriptionDraft, payer: String, onCreated: (PaykitSubscription) -> Unit) {
        if (_uiState.value.isCreating) return
        _uiState.update { it.copy(isCreating = true) }
        // The user proposes it as the identity signed in now, never as one that signs in meanwhile.
        val signIn = pubkyRepo.signIn.value
        viewModelScope.launch {
            withContext(NonCancellable) {
                runSuspendCatching { propose(draft, payer, signIn) }
                    .onSuccess {
                        when {
                            viewModelScope.isActive -> onCreated(it)
                            it.hasFailed -> toastError(R.string.settings__support__title_unsuccess)
                            else -> toastQueued()
                        }
                    }
                    .onFailure {
                        if (it == PubkyContactError.SignInChanged) {
                            Logger.info("Stopped proposing a subscription after a sign-out", context = TAG)
                            return@onFailure
                        }
                        Logger.error("Failed to propose a subscription", it, context = TAG)
                        when (it) {
                            is PaykitRequestsError.RecipientUnavailable ->
                                toastError(R.string.wallet__payment_request_recipient_unavailable)

                            is PaykitRequestsError.SubscriptionTooLong ->
                                toastError(R.string.subscriptions__content_too_long)

                            else -> if (!ToastEventBus.sendPaused(it, context)) ToastEventBus.send(it)
                        }
                    }
                _uiState.update { it.copy(isCreating = false) }
            }
        }
    }

    private suspend fun propose(
        draft: PaykitSubscriptionDraft,
        payer: String,
        signIn: PubkySignIn?,
    ): PaykitSubscription {
        val iconUri = iconBytes?.let {
            // The wallet itself refuses only the proposal, when the icon is public already.
            if (requests.isWalletPaused) throw PaykitRequestsError.WalletPaused()
            pubkyRepo.uploadAvatar(it, signIn = signIn).getOrThrow()
        }
        val sent = requests.sendSubscription(
            payer = payer,
            draft = draft.copy(
                name = draft.name.trim(),
                description = draft.description.trim(),
                iconUri = iconUri,
            ),
            isCurrent = { pubkyRepo.signIn.value == signIn },
        )
        return checkNotNull(sent.toSubscription())
    }

    private suspend fun toastQueued() = ToastEventBus.send(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.subscriptions__title),
        description = context.getString(R.string.subscriptions__proposal_queued_description),
        testTag = "SubscriptionProposalQueuedToast",
    )

    private suspend fun toastError(description: Int) = ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.common__error),
        description = context.getString(description),
    )
}

@Immutable
data class CreateSubscriptionUiState(
    /** The ways this wallet can be paid now, as endpoint identifiers. */
    val receivingMethods: ImmutableList<String> = persistentListOf(),
    val iconUri: Uri? = null,
    val isLoadingIcon: Boolean = false,
    val isCreating: Boolean = false,
)
