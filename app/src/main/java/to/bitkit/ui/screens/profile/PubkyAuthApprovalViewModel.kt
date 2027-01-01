package to.bitkit.ui.screens.profile

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.WalletException
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.data.PubkyCachedProfile
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthPermission
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.repositories.PaykitApprovalAskedAgain
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.repositories.PubkyAlreadySignedInError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WatchOnlyAccountRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.utils.isRefusedAppLink
import to.bitkit.ui.utils.localizedPubkyAuthMessage
import to.bitkit.ui.utils.showToast
import to.bitkit.usecases.ConnectShopUseCase
import to.bitkit.usecases.ShopAnswerGoneError
import to.bitkit.usecases.ShopChoice
import to.bitkit.usecases.ShopSheet
import to.bitkit.usecases.ShopSheetClosedError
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
    private val connectShop: ConnectShopUseCase,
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

    private val inFlightAuthorization = AtomicReference<InFlightAuthorization?>()
    private var pendingApproval: Job? = null

    // The sheet of the approval Bitkit still finishes, for when its link is opened again.
    private var pendingSheet: PubkyAuthApprovalUiState? = null

    // The link of the sheet the user has open, if any.
    private var openUrl: String? = null

    // Whether the app's lock is open. A trip to Ring can close it, and the sheet stays behind it.
    private var isUnlocked: Flow<Boolean> = MutableStateFlow(false)

    // Counts [dropShops], so that a shop's link which was still being read isn't shown afterwards.
    private var signInsEnded = 0

    init {
        viewModelScope.launch {
            usdtPreferences.enabled.collect { enabled ->
                val newlyEnabled = enabled && !_uiState.value.isUsdtEnabled
                _uiState.update { state ->
                    state.copy(
                        isUsdtEnabled = enabled,
                        shareUsdt = state.shareUsdt && (enabled || state.isAnswered),
                        usdtAddress = state.usdtAddress.takeIf { enabled },
                    )
                }
                if (newlyEnabled) loadUsdtAddress(_uiState.value.authUrl)
            }
        }
        viewModelScope.launch {
            // Only the user can finish it in Ring, so the sheet doesn't say that Bitkit does.
            connectShop.isAskingRing.filter { it }.collect { _uiState.update { it.copy(isFinishing = false) } }
        }
        viewModelScope.launch {
            // A sheet that was closed is opened again for it, and then goes on as it loads.
            connectShop.linksReadyAfterRing.filter { it == openUrl }.collect { goOnAfterRing(it) }
        }
        viewModelScope.launch { paykitAppsRepo.signInEnds.collect { dropShops() } }
        viewModelScope.launch {
            combine(
                pubkyRepo.publicKey,
                pubkyRepo.profile,
                pubkyRepo.cachedProfile,
            ) { publicKey, profile, cachedProfile ->
                ProfileSnapshot(publicKey, profile, cachedProfile)
            }.collect(::refreshOpenProfile)
        }
    }

    // A shop joins the pubky its sheet shows. Once that signed out, neither the sheet nor how its approval ends is for
    // whoever is here next.
    private suspend fun dropShops() {
        signInsEnded++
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

    fun load(authUrl: String, isUnlocked: Flow<Boolean>) {
        openUrl = authUrl
        this.isUnlocked = isUnlocked
        inFlightAuthorization.get()?.takeIf { it.authUrl == authUrl }?.let { authorization ->
            if (_uiState.value.authUrl != authUrl) {
                authorization.uiState?.let { authorizingState ->
                    _uiState.update { authorizingState }
                }
            }
            return
        }
        if (showPendingApproval(authUrl) || !resetForLoad(authUrl)) return
        val signInsEndedBefore = signInsEnded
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
            val identityPublicKey = identityPublicKey()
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
            val shop = watchOnlyAccountShop(request.shop, shownPublicKey)
            val (answer, existingAccounts) = runSuspendCatching {
                val answer = connectShop.answerTo(request)
                answer to if (answer == null) reusableAccounts(request, shop) else emptyList()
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
            if (request.shop != null && signInsEnded != signInsEndedBefore) {
                dismiss(authUrl)
                return@launch
            }
            val profile = approvalProfile(shownPublicKey)
            _uiState.update {
                it.copy(
                    state = if (request.bitkitClaim != null) {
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
                    // A retry sends the same answer again, so nothing in it can be chosen.
                    isAnswered = answer != null,
                    shareUsdt = answer?.sharesUsdt ?: usdtEnabled,
                    existingAccounts = existingAccounts.toImmutableList(),
                    selectedAccountId = existingAccounts.accountOf(shop),
                )
            }
            if (usdtEnabled) loadUsdtAddress(authUrl)
            if (request.shop != null) goOnAfterRing(authUrl)
        }
    }

    /**
     * Goes on after Ring with what the seller chose, without asking again: they said yes to it before. Once Ring
     * approved the shop, that is shared. Once it approved Bitkit itself, Ring gets the shop's link.
     */
    private suspend fun goOnAfterRing(authUrl: String) {
        if (_uiState.value.authUrl != authUrl) return
        awaitUnlock()
        if (_uiState.value.authUrl != authUrl || !_uiState.value.state.isBeforeAuthorizing) return
        val kept = connectShop.readyAfterRing(authUrl).getOrElse {
            handleApprovalFailure(it, authUrl)
            dismiss(authUrl)
            return
        } ?: return
        _uiState.update { state ->
            if (state.authUrl == authUrl && state.state.isBeforeAuthorizing) {
                val shown = if (kept.isApproved) {
                    state.withoutAccountChoice().copy(isAnswered = true)
                } else {
                    state.copy(selectedAccountId = kept.accountId, usdtAddress = kept.usdtAddress ?: state.usdtAddress)
                }
                shown.copy(state = ApprovalState.Authorize, shareUsdt = kept.usdtAddress != null)
            } else {
                state
            }
        }
        confirmAuthorize(authUrl)
    }

    private suspend fun awaitUnlock() {
        isUnlocked.first { it }
    }

    private inner class OpenSheet(private val authUrl: String) : ShopSheet {
        override val isOpen get() = openUrl == authUrl

        override suspend fun awaitUnlock() = this@PubkyAuthApprovalViewModel.awaitUnlock()
    }

    fun setShareUsdt(enabled: Boolean) {
        if (_uiState.value.state !in listOf(ApprovalState.WatchOnlyConsent, ApprovalState.Authorize) ||
            !_uiState.value.isUsdtEnabled || _uiState.value.isAnswered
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
                _uiState.update { if (it.authUrl == authUrl && !it.isAnswered) it.copy(shareUsdt = false) else it }
                return@launch
            }
            val address = usdtRepo.paymentEndpoint().getOrNull()?.value
            _uiState.update {
                if (it.authUrl == authUrl && it.isUsdtEnabled) {
                    it.copy(
                        usdtAddress = address,
                        usdtUnavailable = address == null,
                        shareUsdt = it.shareUsdt && (address != null || it.isAnswered),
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
        if (inFlightAuthorization.get() != null) {
            tellBusy()
            return
        }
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
        stopAskingRing(authUrl)
        if (openUrl == authUrl) openUrl = null
    }

    // With the sheet closed nobody waits for Ring to approve Bitkit, so the shop isn't handed to Ring after it.
    private fun stopAskingRing(authUrl: String) {
        val authorization = inFlightAuthorization.get()?.takeIf { it.authUrl == authUrl } ?: return
        if (!connectShop.isAskingRing.value) return
        authorization.job?.cancel()
        _uiState.update { if (it.authUrl == authUrl) it.copy(state = ApprovalState.Authorize) else it }
    }

    fun confirmAuthorize(authUrl: String) {
        val authorization = InFlightAuthorization(authUrl)
        if (!inFlightAuthorization.compareAndSet(null, authorization)) {
            val state = _uiState.value
            if (state.authUrl != authUrl || !state.state.isBeforeAuthorizing) return
            cancelLocalAuth(authUrl)
            tellBusy()
            return
        }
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

    // One link is authorized at a time, and the one before can go on behind another link's sheet.
    private fun tellBusy() {
        viewModelScope.launch {
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.profile__auth_approval_authorizing),
                description = context.getString(R.string.profile__auth_approval_service_finishing),
            )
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
            paykitAppsRepo.following(request.shop.appId) { approveShop(request, request.shop, approvalState) }
            return
        }
        val approval = if (approvalState.createsIdentity) {
            pubkyRepo.approveSignupAuth(request)
        } else {
            pubkyRepo.approveAuth(authUrl, request.capabilities, request.clientId)
        }
        approval.onFailure {
            handleApprovalFailure(it, authUrl)
            return
        }

        Logger.info("Auth approved for '${request.serviceNames.firstOrNull().orEmpty()}'", context = TAG)
        if (approvalState.createsIdentity) {
            _effects.emit(PubkyAuthApprovalEffect.Dismiss)
            return
        }
        showSuccess(authUrl)
    }

    private suspend fun approveShop(
        request: PubkyAuthRequest,
        shop: PubkyAuthShop,
        approvalState: PubkyAuthApprovalUiState,
    ) {
        val authUrl = request.rawUrl
        val choice = approvalState.choice.takeIf { approvalState.isAnswered } ?: ShopChoice(
            accountName = defaultWatchOnlyAccountName(request),
            accountId = approvalState.selectedAccountId.takeIf { approvalState.showsAccountChoice },
            usdtAddress = approvalState.usdtAddress.takeIf { approvalState.shareUsdt },
            seller = approvalState.profile?.publicKey,
            isAsked = !approvalState.isAnswered,
        )
        if (choice.isAsked) _uiState.update { if (it.authUrl == authUrl) it.copy(choice = choice) else it }
        pendingApproval?.cancel()
        val finishing = viewModelScope.launch {
            delay(FINISHING_DELAY)
            if (!connectShop.isAskingRing.value) showFinishing(authUrl)
        }
        val result = try {
            connectShop(request, choice, OpenSheet(authUrl))
        } finally {
            finishing.cancel()
        }
        showAnswer(request)
        val outcome = result.getOrElse {
            val isUntold = when (it) {
                // The sheet asks what the user hasn't been asked yet.
                is ShopAnswerGoneError -> true
                // Whoever was told that Bitkit finishes it by itself has to hear that it doesn't.
                is ShopSheetClosedError, is PaykitApprovalAskedAgain ->
                    inFlightAuthorization.get()?.uiState?.isFinishing != true
                else -> false
            }
            if (isUntold) showAuthorize(authUrl) else handleApprovalFailure(it, authUrl, isShop = true)
            if (it.isRefusedAppLink()) {
                dismiss(authUrl)
                return
            }
            startOver(request, shop)
            return
        } ?: return showAuthorize(authUrl)
        Logger.info("Shop approval ended as '$outcome'", context = TAG)
        if (outcome == AppApprovalOutcome.PENDING) {
            showFinishing(authUrl)
            pendingSheet = inFlightAuthorization.get()?.uiState
            followPendingApproval(shop, authUrl)
        } else {
            tellEnd(shop, outcome, authUrl)
        }
    }

    /** Tells once how an approval ended: a success on its sheet while that is open, anything else by a toast. */
    private suspend fun tellEnd(shop: PubkyAuthShop, outcome: AppApprovalOutcome, authUrl: String) {
        paykitAppsRepo.markTold(shop.appId)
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
        followPendingApproval(shop, authUrl)
        return true
    }

    /** Waits for the end of an approval Bitkit still finishes, and tells it. It starts here, so no end is missed. */
    private fun followPendingApproval(shop: PubkyAuthShop, authUrl: String) {
        val earlier = pendingApproval
        pendingApproval = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            paykitAppsRepo.following(shop.appId) {
                tellEnd(shop, paykitAppsRepo.awaitOutcome(shop.appId), authUrl)
            }
        }
        earlier?.cancel()
    }

    private fun showFinishing(authUrl: String) {
        inFlightAuthorization.get()?.takeIf { it.authUrl == authUrl }?.let {
            it.uiState = it.uiState?.copy(isFinishing = true)
        }
        _uiState.update { if (it.authUrl == authUrl) it.copy(isFinishing = true) else it }
    }

    private fun showAuthorize(authUrl: String) = _uiState.update {
        if (it.authUrl == authUrl) it.copy(state = ApprovalState.Authorize, isFinishing = false) else it
    }

    private fun showSuccess(authUrl: String) =
        _uiState.update { if (it.authUrl == authUrl) it.copy(state = ApprovalState.Success) else it }

    /** Shows what the shop may already have for this link, which a retry can't change. */
    private suspend fun showAnswer(request: PubkyAuthRequest) {
        val answer = connectShop.answerTo(request) ?: return
        fun answered(state: PubkyAuthApprovalUiState) =
            state.withoutAccountChoice().copy(isAnswered = true, shareUsdt = answer.sharesUsdt)
        // The approval's own sheet too, which is shown when the link is opened again.
        inFlightAuthorization.get()?.takeIf { it.authUrl == request.rawUrl }?.let {
            it.uiState = it.uiState?.let(::answered)
        }
        _uiState.update { if (it.authUrl == request.rawUrl) answered(it) else it }
    }

    /** Prepares the sheet for a retry after a failed approval, which left it ready to authorize. */
    private suspend fun startOver(request: PubkyAuthRequest, shop: PubkyAuthShop) {
        val authUrl = request.rawUrl
        val shown = _uiState.value.takeIf { it.authUrl == authUrl } ?: return
        if (!shown.isAnswered) {
            // A retry resumes an unfinished new account, so the choice of an existing one is no longer offered.
            dropAccountChoiceIfSetupUnfinished(authUrl, shop)
            if (shown.choice?.usdtAddress != null) loadUsdtAddress(authUrl)
        } else if (connectShop.answerTo(request) == null && !isApprovedByRing(authUrl)) {
            askAgain(request, watchOnlyAccountShop(shop, shown.profile?.publicKey))
        }
    }

    // What the user chose before Ring opened is kept with its approval, so nothing is chosen anew.
    private suspend fun isApprovedByRing(authUrl: String) =
        connectShop.readyAfterRing(authUrl).map { it?.isApproved == true }.getOrDefault(true)

    // An answer goes with the wallet it was made in. What the user chose on this sheet before still counts. One that
    // opened with the answer hasn't asked them, so they choose now, and the USDT address is shared only if they say so.
    private suspend fun askAgain(request: PubkyAuthRequest, shop: WatchOnlyAccountShop?) {
        val accounts = runSuspendCatching { reusableAccounts(request, shop) }.getOrElse {
            Logger.error("Failed to load server accounts", it, context = TAG)
            return
        }
        _uiState.update { state ->
            if (state.authUrl != request.rawUrl) return@update state
            val choice = state.choice
            state.copy(
                state = if (choice == null) ApprovalState.WatchOnlyConsent else state.state,
                isAnswered = false,
                shareUsdt = choice?.usdtAddress != null,
                existingAccounts = accounts.toImmutableList(),
                selectedAccountId = if (choice == null) accounts.accountOf(shop) else choice.accountId,
            )
        }
        loadUsdtAddress(request.rawUrl)
    }

    /** The accounts [shop] can get again; none while an unfinished setup goes on. */
    private suspend fun reusableAccounts(request: PubkyAuthRequest, shop: WatchOnlyAccountShop?) =
        if (request.bitkitClaim != null && !watchOnlyAccountRepo.hasIncompleteSetup(request.rawUrl, shop)) {
            watchOnlyAccountRepo.currentWalletAccounts.first()
                .filter { it.setupState == WatchOnlyAccountSetupState.Active }
        } else {
            emptyList()
        }

    private fun List<WatchOnlyAccountRecord>.accountOf(shop: WatchOnlyAccountShop?) =
        firstOrNull { it.shop != null && it.shop == shop }?.id

    private suspend fun dropAccountChoiceIfSetupUnfinished(authUrl: String, shop: PubkyAuthShop) {
        val shown = _uiState.value
        if (!shown.showsAccountChoice) return
        val isUnfinished = runSuspendCatching {
            watchOnlyAccountRepo.hasIncompleteSetup(authUrl, watchOnlyAccountShop(shop, shown.profile?.publicKey))
        }.getOrDefault(false)
        if (isUnfinished) _uiState.update { if (it.authUrl == authUrl) it.withoutAccountChoice() else it }
    }

    private suspend fun identityPublicKey() = pubkyRepo.publicKey.value ?: pubkyRepo.localIdentityPublicKey()

    private fun watchOnlyAccountShop(shop: PubkyAuthShop?, publicKey: String?): WatchOnlyAccountShop? =
        if (shop != null && publicKey != null) WatchOnlyAccountShop.of(shop.appId, publicKey) else null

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

    // A shop's approval goes on while another link is open, so its failure is told there too.
    private suspend fun handleApprovalFailure(error: Throwable, authUrl: String, isShop: Boolean = false) {
        // A Paykit error was logged where it came up, without the text a service sent with it.
        if (error !is PubkyAlreadySignedInError && error !is WalletException) {
            Logger.error("Auth approval failed", error, context = TAG)
        }
        if (_uiState.value.authUrl != authUrl && !isShop) return
        if (error is PubkyAlreadySignedInError) {
            ToastEventBus.send(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.pubky_auth__already_signed_in),
            )
            _effects.emit(PubkyAuthApprovalEffect.Dismiss)
            return
        }
        showAuthorize(authUrl)
        ToastEventBus.send(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.profile__auth_error_title),
            description = error.localizedPubkyAuthMessage(context),
            waitsForUnlock = true,
        )
    }

    private fun defaultWatchOnlyAccountName(request: PubkyAuthRequest): String {
        val serviceName = request.serviceNames.firstOrNull()
            ?: context.getString(R.string.profile__auth_approval_service_unknown)
        return context.getString(R.string.profile__auth_approval_watch_only_account_default_name, serviceName)
    }

    private fun refreshOpenProfile(snapshot: ProfileSnapshot) {
        _uiState.update { state -> state.withRefreshedProfile(snapshot) }
        inFlightAuthorization.get()?.let { authorization ->
            authorization.uiState?.let { current ->
                authorization.uiState = current.withRefreshedProfile(snapshot)
            }
        }
        pendingSheet?.let { current ->
            pendingSheet = current.withRefreshedProfile(snapshot)
        }
    }

    private fun PubkyAuthApprovalUiState.withRefreshedProfile(snapshot: ProfileSnapshot): PubkyAuthApprovalUiState {
        val shownPublicKey = profile?.publicKey ?: return this
        val refreshed = approvalProfileFor(shownPublicKey, snapshot, allowSignedOutCache = false) ?: return this
        return if (refreshed == profile) this else copy(profile = refreshed)
    }

    private fun approvalProfile(identityPublicKey: String?): PubkyProfile? {
        val publicKey = identityPublicKey ?: return null
        val snapshot = ProfileSnapshot(
            publicKey = pubkyRepo.publicKey.value,
            profile = pubkyRepo.profile.value,
            cachedProfile = pubkyRepo.cachedProfile.value,
        )
        return approvalProfileFor(publicKey, snapshot, allowSignedOutCache = true)
            ?: PubkyProfile.forDisplay(publicKey = publicKey, name = null, imageUrl = null)
    }

    private fun approvalProfileFor(
        identityPublicKey: String,
        snapshot: ProfileSnapshot,
        allowSignedOutCache: Boolean,
    ): PubkyProfile? {
        snapshot.profile?.let { profile ->
            return if (PubkyPublicKeyFormat.matches(profile.publicKey, identityPublicKey)) {
                profile.copy(publicKey = identityPublicKey)
            } else {
                null
            }
        }
        val activePublicKey = snapshot.publicKey
        if (activePublicKey == null && !allowSignedOutCache) return null
        if (activePublicKey != null && !PubkyPublicKeyFormat.matches(activePublicKey, identityPublicKey)) {
            return null
        }
        snapshot.cachedProfile?.let { cached ->
            if (PubkyPublicKeyFormat.matches(cached.publicKey, identityPublicKey)) {
                return PubkyProfile.forDisplay(
                    publicKey = identityPublicKey,
                    name = cached.name.ifBlank { null },
                    imageUrl = cached.imageUri,
                )
            }
        }
        if (activePublicKey == null) return null
        return PubkyProfile.forDisplay(publicKey = identityPublicKey, name = null, imageUrl = null)
    }

    private data class ProfileSnapshot(
        val publicKey: String?,
        val profile: PubkyProfile?,
        val cachedProfile: PubkyCachedProfile?,
    )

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
    val isAnswered: Boolean = false,
    /** What the user chose on this sheet when they last authorized; null while they haven't, or weren't asked. */
    val choice: ShopChoice? = null,
    val isFinishing: Boolean = false,
) {
    val showsAccountChoice: Boolean get() = bitkitClaim != null && existingAccounts.isNotEmpty()
    val isShop: Boolean get() = shop != null
    val showsUsdtDetails: Boolean get() = bitkitClaim?.sharesUsdt == true && isUsdtEnabled
    val showsReceivingDetails: Boolean get() = bitkitClaim != null
    val canAuthorize: Boolean get() = !showsUsdtDetails || !shareUsdt || usdtAddress != null || isAnswered

    fun withoutAccountChoice() = copy(
        existingAccounts = persistentListOf(),
        selectedAccountId = null,
        state = state.takeUnless { it == ApprovalState.ChooseAccount } ?: ApprovalState.WatchOnlyConsent,
    )
}

sealed interface ApprovalState {
    /** Whether the request is shown and the user hasn't authorized it. */
    val isBeforeAuthorizing: Boolean
        get() = this == WatchOnlyConsent || this == ChooseAccount || this == Authorize || this == Authenticating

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
