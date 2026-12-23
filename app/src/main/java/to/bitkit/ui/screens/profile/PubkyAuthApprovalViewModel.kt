package to.bitkit.ui.screens.profile

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.PubkyCompanionClaimException
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.WalletException
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.Endpoint
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthPermission
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PubkyAlreadySignedInError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WatchOnlyAccountAuthorizationStartError
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.services.PubkyRingAuthTimeoutError
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.isRefusedAppLink
import to.bitkit.ui.utils.localizedPubkyAuthMessage
import to.bitkit.ui.utils.showToast
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

@HiltViewModel
class PubkyAuthApprovalViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val pubkyRepo: PubkyRepo,
    private val watchOnlyAccountRepo: WatchOnlyAccountRepo,
    private val usdtRepo: UsdtRepo,
    private val usdtPreferences: UsdtPreferencesRepo,
    private val paykitAppsRepo: PaykitAppsRepo,
) : ViewModel() {
    companion object {
        private const val TAG = "PubkyAuthApprovalVM"

        /** How long an approval may take before the sheet says that Bitkit finishes it by itself. */
        private val FINISHING_DELAY = 5.seconds
    }

    private val _uiState = MutableStateFlow(PubkyAuthApprovalUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<PubkyAuthApprovalEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    init {
        viewModelScope.launch {
            usdtPreferences.enabled.collect { enabled ->
                val newlyEnabled = enabled && !_uiState.value.isUsdtEnabled
                _uiState.update { state ->
                    state.copy(
                        isUsdtEnabled = enabled,
                        shareUsdt = state.shareUsdt && enabled,
                        usdtAddress = state.usdtAddress.takeIf { enabled },
                        state = if (!enabled && state.state == ApprovalState.WatchOnlyConsent &&
                            state.bitkitClaim?.sharesBitcoin != true
                        ) {
                            ApprovalState.Authorize
                        } else if (newlyEnabled && state.usdtRequired &&
                            state.state == ApprovalState.Authorize
                        ) {
                            ApprovalState.WatchOnlyConsent
                        } else {
                            state.state
                        },
                    )
                }
                if (newlyEnabled) loadUsdtAddress(_uiState.value.authUrl)
            }
        }
        viewModelScope.launch { paykitAppsRepo.signInEnds.collect { dropShops() } }
    }

    private val inFlightAuthorization = AtomicReference<InFlightAuthorization?>()
    private var pendingApproval: Job? = null

    // The sheet of the approval Bitkit still finishes, for when its link is opened again.
    private var pendingSheet: PubkyAuthApprovalUiState? = null

    // The link of the sheet the user has open, if any.
    private var openUrl: String? = null

    // A shop joins the pubky its sheet shows. Once that signed out, neither the sheet nor how its approval ends is for
    // whoever is here next.
    private suspend fun dropShops() {
        pendingApproval?.cancel()
        pendingSheet = null
        inFlightAuthorization.get()?.takeIf { it.uiState?.isShop == true }?.let {
            it.job?.cancel()
            inFlightAuthorization.compareAndSet(it, null)
        }
        val shown = _uiState.value
        if (!shown.isShop) return
        dismiss(shown.authUrl)
        _uiState.compareAndSet(shown, PubkyAuthApprovalUiState())
    }

    fun load(authUrl: String) {
        openUrl = authUrl
        inFlightAuthorization.get()?.takeIf { it.authUrl == authUrl }?.let { authorization ->
            if (_uiState.value.authUrl != authUrl) {
                authorization.uiState?.let { authorizingState ->
                    _uiState.update { authorizingState }
                }
            }
            return
        }
        if (showPendingApproval(authUrl) || !resetForLoad(authUrl)) return
        viewModelScope.launch {
            val request = pubkyRepo.parseAuthUrl(authUrl).getOrElse {
                if (_uiState.value.authUrl != authUrl) return@launch
                Logger.error("Failed to parse auth request", it, context = TAG)
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.profile__auth_error_title),
                    description = it.localizedPubkyAuthMessage(context),
                )
                _effects.emit(PubkyAuthApprovalEffect.Dismiss)
                return@launch
            }
            if (_uiState.value.authUrl != authUrl) return@launch
            val unknownService = context.getString(R.string.profile__auth_approval_service_unknown)
            val serviceName = request.serviceNames.takeIf {
                it.isNotEmpty()
            }?.joinToString(context.getString(R.string.profile__auth_approval_services_separator)) ?: unknownService
            val usdtEnabled = usdtPreferences.enabled.first()
            val identityPublicKey = pubkyRepo.publicKey.value ?: pubkyRepo.localIdentityPublicKey()
            // A shop joins the pubky shown here, so one of Ring's is shown before its session is restored, too.
            val shownPublicKey = identityPublicKey ?: request.shop?.let { pubkyRepo.storedIdentityPublicKey() }
            val expectedSigner = request.expectedSigner
            if (expectedSigner != null && shownPublicKey != null &&
                !PubkyAuthRequest.isExpectedSigner(expectedSigner, shownPublicKey)
            ) {
                Logger.warn("Refused auth request for another pubky", context = TAG)
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.profile__auth_error_title),
                    description = PubkyAuthRequestError.SignerMismatch(expectedSigner)
                        .localizedPubkyAuthMessage(context),
                )
                _effects.emit(PubkyAuthApprovalEffect.Dismiss)
                return@launch
            }
            val profile = approvalProfile(shownPublicKey)
            val existingAccounts = runSuspendCatching {
                if (request.bitkitClaim?.sharesBitcoin == true &&
                    !watchOnlyAccountRepo.hasIncompleteSetup(authUrl)
                ) {
                    watchOnlyAccountRepo.currentWalletAccounts.first()
                        .filter { it.setupState == WatchOnlyAccountSetupState.Active }
                } else {
                    emptyList()
                }
            }.getOrElse {
                if (_uiState.value.authUrl != authUrl) return@launch
                Logger.error("Failed to load server accounts", it, context = TAG)
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.profile__auth_error_title),
                    description = it.localizedPubkyAuthMessage(context),
                )
                _effects.emit(PubkyAuthApprovalEffect.Dismiss)
                return@launch
            }
            if (_uiState.value.authUrl != authUrl) return@launch
            _uiState.update {
                it.copy(
                    state = if (request.bitkitClaim?.sharesBitcoin == true ||
                        (request.bitkitClaim?.sharesUsdt == true && usdtEnabled)
                    ) {
                        ApprovalState.WatchOnlyConsent
                    } else {
                        ApprovalState.Authorize
                    },
                    clientId = request.clientId,
                    homeserverPublicKey = request.homeserverPublicKey,
                    createsIdentity = request.requiresIdentityCreation(identityPublicKey != null),
                    serviceName = serviceName,
                    permissions = request.permissions.toImmutableList(),
                    relayUrl = request.relayDisplayUrl,
                    bitkitClaim = request.bitkitClaim,
                    shop = request.shop,
                    profile = profile,
                    isUsdtEnabled = usdtEnabled,
                    shareUsdt = usdtEnabled,
                    existingAccounts = existingAccounts.toImmutableList(),
                )
            }
            if (usdtEnabled) loadUsdtAddress(authUrl)
        }
    }

    fun setShareUsdt(enabled: Boolean) {
        if (_uiState.value.state !in listOf(ApprovalState.WatchOnlyConsent, ApprovalState.Authorize) ||
            !_uiState.value.isUsdtEnabled || _uiState.value.usdtRequired
        ) {
            return
        }
        _uiState.update { it.copy(shareUsdt = enabled) }
    }

    fun loadUsdtAddress(authUrl: String) {
        if (_uiState.value.authUrl != authUrl || _uiState.value.bitkitClaim?.sharesUsdt != true) return
        _uiState.update { it.copy(usdtAddress = null, usdtUnavailable = false) }
        viewModelScope.launch {
            if (!usdtPreferences.enabled.first()) {
                _uiState.update { if (it.authUrl == authUrl) it.copy(shareUsdt = false) else it }
                return@launch
            }
            val address = usdtRepo.paymentEndpoint().getOrNull()?.value
            _uiState.update {
                if (it.authUrl == authUrl && it.isUsdtEnabled) {
                    it.copy(
                        usdtAddress = address,
                        usdtUnavailable = address == null,
                        shareUsdt = (it.usdtRequired || it.shareUsdt) && address != null,
                    )
                } else {
                    it
                }
            }
        }
    }

    fun requestAuthorize(authUrl: String) {
        val state = _uiState.value
        if (state.authUrl != authUrl || state.state != ApprovalState.Authorize || !state.canAuthorize) return
        if (!_uiState.compareAndSet(state, state.copy(state = ApprovalState.Authenticating))) return
        viewModelScope.launch {
            _effects.emit(PubkyAuthApprovalEffect.RequestLocalAuth(authUrl))
        }
    }

    fun approveWatchOnlyConsent(authUrl: String) {
        _uiState.update { state ->
            if (state.authUrl == authUrl && state.state == ApprovalState.WatchOnlyConsent && state.canAuthorize) {
                state.copy(
                    state = if (state.showsAccountChoice) ApprovalState.ChooseAccount else ApprovalState.Authorize,
                )
            } else {
                state
            }
        }
    }

    /** Selects the existing account to share again, or `null` for a new account. */
    fun selectAccount(authUrl: String, accountId: String?) {
        _uiState.update { state ->
            if (state.authUrl == authUrl && state.state == ApprovalState.ChooseAccount) {
                state.copy(selectedAccountId = accountId)
            } else {
                state
            }
        }
    }

    fun confirmAccountChoice(authUrl: String) {
        _uiState.update { state ->
            if (state.authUrl == authUrl && state.state == ApprovalState.ChooseAccount) {
                state.copy(state = ApprovalState.Authorize)
            } else {
                state
            }
        }
    }

    fun returnToPreviousStep(authUrl: String) {
        _uiState.update { state ->
            if (state.authUrl != authUrl) return@update state
            when {
                state.state == ApprovalState.ChooseAccount -> state.copy(state = ApprovalState.WatchOnlyConsent)
                state.state != ApprovalState.Authorize -> state
                state.showsAccountChoice -> state.copy(state = ApprovalState.ChooseAccount)
                state.showsReceivingDetails -> state.copy(state = ApprovalState.WatchOnlyConsent)
                else -> state
            }
        }
    }

    fun cancelLocalAuth(authUrl: String) {
        _uiState.update { state ->
            if (state.authUrl == authUrl && state.state == ApprovalState.Authenticating) {
                state.copy(state = ApprovalState.Authorize)
            } else {
                state
            }
        }
    }

    /** The user left the sheet. An approval that still runs goes on, and a toast tells how it ended. */
    fun onSheetClosed(authUrl: String) {
        cancelLocalAuth(authUrl)
        if (openUrl == authUrl) openUrl = null
    }

    fun confirmAuthorize(authUrl: String) {
        val authorization = InFlightAuthorization(authUrl)
        if (!inFlightAuthorization.compareAndSet(null, authorization)) return
        val authorizingState = transitionToAuthorizing(authUrl)
        if (authorizingState == null) {
            inFlightAuthorization.compareAndSet(authorization, null)
            return
        }
        authorization.uiState = authorizingState

        authorization.job = viewModelScope.launch {
            try {
                authorize(authUrl)
            } finally {
                inFlightAuthorization.compareAndSet(authorization, null)
            }
        }
    }

    private suspend fun authorize(authUrl: String) {
        val request = pubkyRepo.parseAuthUrl(authUrl).getOrElse {
            handleApprovalFailure(it, authUrl)
            return
        }
        val approvalState = _uiState.value
        if (approvalState.authUrl != authUrl) return
        if (request.bitkitClaim != approvalState.bitkitClaim || request.clientId != approvalState.clientId ||
            request.permissions != approvalState.permissions || request.relayDisplayUrl != approvalState.relayUrl ||
            request.shop != approvalState.shop
        ) {
            handleApprovalFailure(PubkyAuthRequestError.RequesterChanged, authUrl)
            return
        }
        if (request.shop != null) {
            approveShop(request.shop, authUrl, approvalState.profile?.publicKey)
            return
        }
        val reuseAccountId = approvalState.deliveredAccountId
            ?: approvalState.selectedAccountId.takeIf { approvalState.showsAccountChoice }
        if (!approveRequest(request, authUrl, approvalState.createsIdentity, reuseAccountId)) {
            // A retry resumes an unfinished new account, so the choice of an existing one is no longer offered.
            dropAccountChoiceIfSetupUnfinished(authUrl)
            return
        }

        Logger.info("Auth approved for '${request.serviceNames.firstOrNull().orEmpty()}'", context = TAG)
        if (approvalState.createsIdentity) {
            _effects.emit(PubkyAuthApprovalEffect.Dismiss)
            return
        }
        showSuccess(authUrl)
    }

    private suspend fun approveShop(shop: PubkyAuthShop, authUrl: String, shownPublicKey: String?) {
        pendingApproval?.cancel()
        val finishing = viewModelScope.launch {
            delay(FINISHING_DELAY)
            showFinishing(authUrl)
        }
        val result = try {
            paykitAppsRepo.approve(authUrl, shop, shownPublicKey)
        } finally {
            finishing.cancel()
        }
        val outcome = result.getOrElse {
            handleApprovalFailure(it, authUrl)
            if (it.isRefusedAppLink()) dismiss(authUrl)
            return
        }
        Logger.info("Shop approval ended as '$outcome'", context = TAG)
        if (outcome == AppApprovalOutcome.PENDING) {
            showFinishing(authUrl)
            pendingSheet = inFlightAuthorization.get()?.uiState
            pendingApproval = viewModelScope.launch { followPendingApproval(shop, authUrl) }
        } else {
            tellEnd(outcome, authUrl)
        }
    }

    /** Tells once how an approval ended: a success on its sheet while that is open, anything else by a toast. */
    private suspend fun tellEnd(outcome: AppApprovalOutcome, authUrl: String) {
        if (outcome == AppApprovalOutcome.COMPLETED) {
            showSuccess(authUrl)
            if (openUrl != authUrl) outcome.showToast(context)
            return
        }
        // Authorizing the same link again changes nothing, so the sheet closes.
        outcome.showToast(context)
        dismiss(authUrl)
    }

    private suspend fun dismiss(authUrl: String) {
        if (_uiState.value.authUrl == authUrl) _effects.emit(PubkyAuthApprovalEffect.Dismiss)
    }

    /** Shows an approval Bitkit still finishes as the user left it. They said yes to it, so nothing is asked again. */
    private fun showPendingApproval(authUrl: String): Boolean {
        val sheet = pendingSheet?.takeIf { it.authUrl == authUrl } ?: return false
        val shop = sheet.shop?.takeIf { paykitAppsRepo.outcomes[it.appId] == AppApprovalOutcome.PENDING }
            ?: return false
        _uiState.update { sheet }
        pendingApproval?.cancel()
        pendingApproval = viewModelScope.launch { followPendingApproval(shop, authUrl) }
        return true
    }

    /** Waits for the end of an approval Bitkit still finishes, and tells it. */
    private suspend fun followPendingApproval(shop: PubkyAuthShop, authUrl: String) {
        // One that ended unseen may have gone through or not, so a sheet that still waits for it says to check.
        val outcome = paykitAppsRepo.awaitOutcome(shop.appId)
            ?: AppApprovalOutcome.UNCONFIRMED.takeIf { openUrl == authUrl }
            ?: return
        tellEnd(outcome, authUrl)
    }

    private fun showFinishing(authUrl: String) {
        inFlightAuthorization.get()?.takeIf { it.authUrl == authUrl }?.let {
            it.uiState = it.uiState?.copy(isFinishing = true)
        }
        _uiState.update { if (it.authUrl == authUrl) it.copy(isFinishing = true) else it }
    }

    private fun showSuccess(authUrl: String) =
        _uiState.update { if (it.authUrl == authUrl) it.copy(state = ApprovalState.Success) else it }

    private suspend fun approveRequest(
        request: PubkyAuthRequest,
        authUrl: String,
        createsIdentity: Boolean,
        reuseAccountId: String?,
    ): Boolean = if (createsIdentity) {
        pubkyRepo.approveSignupAuth(request).fold(
            onSuccess = { true },
            onFailure = {
                handleApprovalFailure(it, authUrl)
                false
            },
        )
    } else {
        approveSignInRequest(request, authUrl, reuseAccountId)
    }

    private suspend fun approveSignInRequest(
        request: PubkyAuthRequest,
        authUrl: String,
        reuseAccountId: String?,
    ): Boolean {
        if (request.expectedSigner != null) {
            pubkyRepo.checkExpectedSigner(authUrl).onFailure {
                handleApprovalFailure(it, authUrl)
                return false
            }
        }
        val endpoint = runSuspendCatching {
            validatedUsdtEndpoint(request)
        }.getOrElse {
            handleApprovalFailure(it, authUrl)
            loadUsdtAddress(authUrl)
            return false
        }
        val preparedClaim = runSuspendCatching {
            if (request.bitkitClaim?.sharesBitcoin == true) {
                watchOnlyAccountRepo.prepareUnsignedClaim(authUrl, defaultWatchOnlyAccountName(request), reuseAccountId)
            } else {
                null
            }
        }.getOrElse {
            handleApprovalFailure(it, authUrl)
            return false
        }

        // A reused account is already active: it skips the setup states and only needs tracking on.
        val isReused = preparedClaim?.account?.setupState == WatchOnlyAccountSetupState.Active
        // The server can hold the claim as soon as it is sent, so a reused account is tracked before delivery and
        // stays tracked whatever the outcome.
        preparedClaim?.takeIf { isReused }?.let { claim ->
            runSuspendCatching { watchOnlyAccountRepo.trackReusedAccount(claim.account.id) }.getOrElse {
                handleApprovalFailure(it, authUrl)
                return false
            }
        }
        var preserveAuthorizingState = preparedClaim?.account?.setupState == WatchOnlyAccountSetupState.Authorizing
        preparedClaim?.takeUnless { isReused }?.let { claim ->
            runSuspendCatching { watchOnlyAccountRepo.beginAuthorization(claim.account.id) }
                .onSuccess { preserveAuthorizingState = it }
                .getOrElse {
                    if (it is WatchOnlyAccountAuthorizationStartError) {
                        preserveAuthorizingState = it.preserveAuthorizingState
                    }
                    cancelIncompleteSetup(claim.account.id, preserveAuthorizingState)
                    handleApprovalFailure(it, authUrl)
                    return false
                }
        }

        val approvalResult = runSuspendCatching {
            request.bitkitClaim?.let { claimType ->
                val sharedEndpoint = endpoint.takeIf { usdtPreferences.enabled.first() }
                if (claimType.requiresUsdtAddress && sharedEndpoint == null) {
                    throw PubkyAuthRequestError.InvalidPaymentDetails
                }
                _uiState.update { it.copy(shareUsdt = sharedEndpoint != null) }
                val payload = claimType.unsignedPayload(preparedClaim, sharedEndpoint)
                pubkyRepo.approveAuthWithCompanionClaim(authUrl, request.clientId, payload).getOrThrow()
            } ?: pubkyRepo.approveAuth(authUrl, request.capabilities, request.clientId).getOrThrow()
        }
        if (approvalResult.isFailure) {
            val approvalError = checkNotNull(approvalResult.exceptionOrNull()) { "Authorization failed" }
            val timedOut = approvalError.isRingTimeout()
            preparedClaim?.let { claim ->
                when {
                    // The server holds (or may hold, after a timeout) the reused account, so a retry shares it.
                    isReused && (timedOut || approvalError.isPostDeliveryAuthorizationFailure()) ->
                        pinDeliveredAccount(authUrl, claim.account.id)
                    // A timed-out approval may have delivered the account, so its tracking stays on.
                    !isReused && !approvalError.isPostDeliveryAuthorizationFailure() -> cancelIncompleteSetup(
                        claim.account.id,
                        preserveAuthorizingState || timedOut,
                    )
                }
            }
            handleApprovalFailure(approvalError, authUrl)
            return false
        }

        return runSuspendCatching {
            preparedClaim?.takeUnless { isReused }?.let { watchOnlyAccountRepo.markActive(it.account.id) }
        }.onFailure { handleApprovalFailure(it, authUrl) }.isSuccess
    }

    private fun pinDeliveredAccount(authUrl: String, accountId: String) {
        _uiState.update { state ->
            if (state.authUrl == authUrl) {
                state.copy(
                    deliveredAccountId = accountId,
                    existingAccounts = persistentListOf(),
                    selectedAccountId = accountId,
                    state = state.state
                        .takeUnless { it == ApprovalState.ChooseAccount }
                        ?: ApprovalState.WatchOnlyConsent,
                )
            } else {
                state
            }
        }
    }

    private suspend fun dropAccountChoiceIfSetupUnfinished(authUrl: String) {
        if (!_uiState.value.showsAccountChoice) return
        val isUnfinished = runSuspendCatching { watchOnlyAccountRepo.hasIncompleteSetup(authUrl) }.getOrDefault(false)
        if (!isUnfinished) return
        _uiState.update { state ->
            if (state.authUrl == authUrl) {
                state.copy(
                    existingAccounts = persistentListOf(),
                    selectedAccountId = null,
                    state = state.state
                        .takeUnless { it == ApprovalState.ChooseAccount }
                        ?: ApprovalState.WatchOnlyConsent,
                )
            } else {
                state
            }
        }
    }

    private suspend fun validatedUsdtEndpoint(request: PubkyAuthRequest): Endpoint? {
        val claim = request.bitkitClaim ?: return null
        if (!claim.sharesUsdt) return null
        if (!_uiState.value.shareUsdt || !usdtPreferences.enabled.first()) {
            if (claim.requiresUsdtAddress) throw PubkyAuthRequestError.InvalidPaymentDetails
            return null
        }
        return usdtRepo.paymentEndpoint().getOrThrow().also {
            if (it.value != _uiState.value.usdtAddress) throw PubkyAuthRequestError.InvalidPaymentDetails
        }
    }

    private fun transitionToAuthorizing(authUrl: String): PubkyAuthApprovalUiState? {
        val initialState = _uiState.value
        val ready = initialState.state in setOf(ApprovalState.Authorize, ApprovalState.Authenticating)
        if (initialState.authUrl != authUrl || !initialState.canAuthorize || !ready) {
            return null
        }
        val authorizingState = initialState.copy(state = ApprovalState.Authorizing)
        return authorizingState.takeIf { _uiState.compareAndSet(initialState, it) }
    }

    private fun resetForLoad(authUrl: String): Boolean {
        while (true) {
            val currentState = _uiState.value
            val isAuthorizing = currentState.state == ApprovalState.Authorizing &&
                inFlightAuthorization.get()?.authUrl == authUrl
            if (
                currentState.authUrl == authUrl &&
                (currentState.state == ApprovalState.Authenticating || isAuthorizing)
            ) {
                return false
            }
            if (_uiState.compareAndSet(currentState, PubkyAuthApprovalUiState(authUrl = authUrl))) return true
        }
    }

    private suspend fun cancelIncompleteSetup(
        accountId: String,
        preserveAuthorizingState: Boolean,
    ) {
        runSuspendCatching {
            watchOnlyAccountRepo.cancelAuthorization(accountId, preserveAuthorizingState)
        }
            .onFailure {
                Logger.error(
                    "Failed to unload incomplete watch-only account",
                    it,
                    context = TAG,
                )
            }
    }

    private suspend fun handleApprovalFailure(error: Throwable, authUrl: String) {
        // A Paykit error was logged where it came up, without the text a service sent with it.
        if (error !is PubkyAlreadySignedInError && error !is WalletException) {
            Logger.error("Auth approval failed", error, context = TAG)
        }
        if (_uiState.value.authUrl != authUrl) return
        if (error is PubkyAlreadySignedInError) {
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.pubky_auth__already_signed_in),
            )
            _effects.emit(PubkyAuthApprovalEffect.Dismiss)
            return
        }
        _uiState.update { it.copy(state = ApprovalState.Authorize, isFinishing = false) }
        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.profile__auth_error_title),
            description = error.localizedPubkyAuthMessage(context),
        )
    }

    private fun defaultWatchOnlyAccountName(request: PubkyAuthRequest): String {
        val serviceName = request.serviceNames.firstOrNull()
            ?: context.getString(R.string.profile__auth_approval_service_unknown)
        return context.getString(R.string.profile__auth_approval_watch_only_account_default_name, serviceName)
    }

    private fun approvalProfile(identityPublicKey: String?): PubkyProfile? {
        pubkyRepo.profile.value?.let { return it }
        val publicKey = identityPublicKey ?: return null
        return PubkyProfile.forDisplay(
            publicKey = publicKey,
            name = pubkyRepo.displayName.value,
            imageUrl = pubkyRepo.displayImageUri.value,
        )
    }

    fun dismiss() {
        viewModelScope.launch { _effects.emit(PubkyAuthApprovalEffect.Dismiss) }
    }
}

@Stable
data class PubkyAuthApprovalUiState(
    val authUrl: String = "",
    val state: ApprovalState = ApprovalState.Loading,
    val clientId: String = "",
    val homeserverPublicKey: String? = null,
    val createsIdentity: Boolean = false,
    val serviceName: String = "",
    val permissions: ImmutableList<PubkyAuthPermission> = persistentListOf(),
    val relayUrl: String? = null,
    val bitkitClaim: PubkyAuthClaim? = null,
    val shop: PubkyAuthShop? = null,
    val profile: PubkyProfile? = null,
    val usdtAddress: String? = null,
    val usdtUnavailable: Boolean = false,
    val shareUsdt: Boolean = true,
    val isUsdtEnabled: Boolean = false,
    val existingAccounts: ImmutableList<WatchOnlyAccountRecord> = persistentListOf(),
    val selectedAccountId: String? = null,
    val deliveredAccountId: String? = null,
    val isFinishing: Boolean = false,
) {
    val showsAccountChoice: Boolean get() = bitkitClaim?.sharesBitcoin == true && existingAccounts.isNotEmpty()
    val isShop: Boolean get() = shop != null
    val showsUsdtDetails: Boolean get() = bitkitClaim?.sharesUsdt == true && isUsdtEnabled
    val showsReceivingDetails: Boolean get() = bitkitClaim?.sharesBitcoin == true || showsUsdtDetails
    val usdtRequired: Boolean get() = bitkitClaim?.requiresUsdtAddress == true
    val canAuthorize: Boolean get() = when {
        usdtRequired -> isUsdtEnabled && shareUsdt && usdtAddress != null
        else -> !showsUsdtDetails || !shareUsdt || usdtAddress != null
    }
}

sealed interface ApprovalState {
    data object Loading : ApprovalState
    data object WatchOnlyConsent : ApprovalState
    data object ChooseAccount : ApprovalState
    data object Authorize : ApprovalState
    data object Authenticating : ApprovalState
    data object Authorizing : ApprovalState
    data object Success : ApprovalState
}

sealed interface PubkyAuthApprovalEffect {
    data class RequestLocalAuth(val authUrl: String) : PubkyAuthApprovalEffect
    data object Dismiss : PubkyAuthApprovalEffect
}

private class InFlightAuthorization(
    val authUrl: String,
) {
    @Volatile
    var uiState: PubkyAuthApprovalUiState? = null

    @Volatile
    var job: Job? = null
}

private fun Throwable.causeChain() = generateSequence(this) { it.cause }

private fun Throwable.isPostDeliveryAuthorizationFailure() =
    causeChain().any { it is PubkyCompanionClaimException.AuthorizationFailure }

// Service calls wrap errors in AppError, so the timeout can sit anywhere in the cause chain.
private fun Throwable.isRingTimeout() = causeChain().any { it is PubkyRingAuthTimeoutError }

private val PubkyAuthClaim.requiresUsdtAddress: Boolean
    get() = sharesUsdt && !sharesBitcoin
