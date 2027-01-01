package to.bitkit.ui.screens.wallets.send

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Devices
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.NetworkType
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ext.DatePattern
import to.bitkit.ext.commentAllowed
import to.bitkit.ext.ellipsisMiddle
import to.bitkit.ext.formatInvoiceExpiryRelative
import to.bitkit.ext.formatted
import to.bitkit.models.BITCOIN_SYMBOL
import to.bitkit.models.FeeRate
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PubkyProfile
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.formatToModernDisplay
import to.bitkit.repositories.MethodId
import to.bitkit.repositories.PaykitPaymentRequest
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.AddTagButton
import to.bitkit.ui.components.BalanceHeaderView
import to.bitkit.ui.components.BiometricsView
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.EarlierPaymentDialog
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.PaykitAmountDisplay
import to.bitkit.ui.components.PaymentRequestInvoiceNote
import to.bitkit.ui.components.PaymentRequestSummary
import to.bitkit.ui.components.PaymentReviewIllustration
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.SendCell
import to.bitkit.ui.components.SwipeToConfirm
import to.bitkit.ui.components.SyncNodeVariant
import to.bitkit.ui.components.SyncNodeView
import to.bitkit.ui.components.TagButton
import to.bitkit.ui.components.TextInput
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.rememberMoneyText
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.settingsViewModel
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberBiometricAuthSupported
import to.bitkit.ui.utils.withAccent
import to.bitkit.viewmodels.LnurlParams
import to.bitkit.viewmodels.OnchainFeeUi
import to.bitkit.viewmodels.SanityWarning
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendRefusal
import to.bitkit.viewmodels.SendUiState
import to.bitkit.viewmodels.canSwipeToPay
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val EXPIRY_REFRESH_INTERVAL = 60.seconds

/** How long the confirm stays locked after a swipe once nothing runs for it, before it frees the screen. */
internal val SWIPE_IDLE_RELEASE = 1.seconds

/** Characters of a swap provider's pubky shown on the confirm screen. */
private const val PROVIDER_KEY_LENGTH = 12
const val SEND_CONFIRM_RESET_RESULT_KEY = "SEND_CONFIRM_RESET_RESULT_KEY"

/**
 * Calls [onReset] for each reset [SEND_CONFIRM_RESET_RESULT_KEY] carries. The key goes back to false rather than
 * away, since removing it detaches this collector from any later reset.
 */
internal suspend fun SavedStateHandle.collectConfirmResets(onReset: () -> Unit) {
    getStateFlow(SEND_CONFIRM_RESET_RESULT_KEY, false).collect {
        if (!it) return@collect
        onReset()
        set(SEND_CONFIRM_RESET_RESULT_KEY, false)
    }
}

@Composable
fun SendConfirmScreen(
    savedStateHandle: SavedStateHandle,
    uiState: SendUiState,
    isNodeRunning: Boolean,
    canAutoStart: Boolean,
    canGoBack: Boolean,
    onBack: () -> Unit,
    onEvent: (SendEvent) -> Unit,
    onClickAddTag: () -> Unit,
    onClickTag: (String) -> Unit,
    onNavigateToPin: () -> Unit,
    isSwipeRunning: Boolean = false,
    onLockChange: (Boolean) -> Unit = {},
    onApprovalChange: (Boolean) -> Unit = {},
    onSwipeRelease: (SendUiState) -> Boolean = { true },
    isAwaitingSavingsSync: Boolean = false,
    isSavingsScanOwed: Boolean = false,
    syncNodeVariant: SyncNodeVariant = SyncNodeVariant.LIGHTNING,
    autoPayContent: (@Composable () -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var isLoading by rememberSaveable { mutableStateOf(false) }
    var showBiometrics by remember(uiState.session) { mutableStateOf(false) }
    var isSwipeReleased by remember { mutableStateOf(false) }
    val currentOnEvent by rememberUpdatedState(onEvent)
    val isInitialSubscriptionPayment by rememberUpdatedState(uiState.isInitialSubscriptionPayment)

    val settings = settingsViewModel ?: return
    val isPinEnabled by settings.isPinEnabled.collectAsStateWithLifecycle()
    val pinForPayments by settings.isPinForPaymentsEnabled.collectAsStateWithLifecycle()
    val isBiometricEnabled by settings.isBiometricEnabled.collectAsStateWithLifecycle()
    val canUseBiometrics = appViewModel?.canUseBiometrics?.collectAsStateWithLifecycle()?.value == true
    val isBiometrySupported = rememberBiometricAuthSupported()

    // Handle result from PinCheckScreen
    LaunchedEffect(savedStateHandle) {
        savedStateHandle.getStateFlow<Boolean?>(PIN_CHECK_RESULT_KEY, null)
            .filterNotNull()
            .collect { isSuccess ->
                isLoading = isSuccess
                savedStateHandle.remove<Boolean>(PIN_CHECK_RESULT_KEY)
                if (!isSuccess && isInitialSubscriptionPayment) {
                    currentOnEvent(SendEvent.CancelInitialSubscriptionPayment)
                }
            }
    }

    LaunchedEffect(savedStateHandle) {
        savedStateHandle.collectConfirmResets { isLoading = false }
    }

    // Confirm with pin or bio if required
    LaunchedEffect(uiState.shouldConfirmPay) {
        if (!uiState.shouldConfirmPay) return@LaunchedEffect
        if (isPinEnabled && pinForPayments) {
            currentOnEvent(SendEvent.ClearPayConfirmation)
            if (isBiometricEnabled && isBiometrySupported && canUseBiometrics) {
                showBiometrics = true
            } else {
                onNavigateToPin()
            }
        } else {
            currentOnEvent(SendEvent.PayConfirmed)
        }
    }

    LaunchedEffect(uiState.initialSubscriptionPaymentAutoStartPending, canAutoStart) {
        if (!uiState.initialSubscriptionPaymentAutoStartPending || !canAutoStart) return@LaunchedEffect
        isLoading = uiState.shouldAutomaticallyPay
        currentOnEvent(SendEvent.StartInitialSubscriptionPayment)
    }

    LaunchedEffect(uiState.initialSubscriptionPaymentNeedsConfirmation) {
        if (uiState.initialSubscriptionPaymentNeedsConfirmation) isLoading = false
    }

    // The prepared send costs more than the fee approved, so the swipe is offered again on its actual fee
    LaunchedEffect(uiState.isPreparedFeeReview) {
        if (uiState.isPreparedFeeReview) isLoading = false
    }

    // Another visit of this review, or a reset of it, offers no swipe while the one before it still runs
    val isBusy = isLoading || (isSwipeRunning && !uiState.isPreparedFeeReview)
    val isLocked = rememberConfirmLock(isBusy, isSwipeRunning, uiState, showBiometrics)

    // A running swipe holds the sheet too, until it moves on or returns here
    DisposableEffect(isLocked) {
        onLockChange(isLocked)
        onDispose { onLockChange(false) }
    }
    BackHandler(enabled = isLocked) {}

    // Without the node, or for another send, the swipe is replaced before its animation ends, so it never confirms
    LaunchedEffect(isNodeRunning, uiState.session) {
        isSwipeReleased = false
    }

    val isApproving = isSwipeReleased || isLocked || showBiometrics || uiState.isAsking
    DisposableEffect(isApproving) {
        onApprovalChange(isApproving)
        onDispose { onApprovalChange(false) }
    }

    SendConfirmContent(
        uiState = uiState,
        isNodeRunning = isNodeRunning,
        isLoading = isBusy,
        showBiometrics = showBiometrics,
        canGoBack = canGoBack,
        isLocked = isLocked,
        isAwaitingSavingsSync = isAwaitingSavingsSync,
        isSavingsScanOwed = isSavingsScanOwed,
        syncNodeVariant = syncNodeVariant,
        initialShowDetails = uiState.isInitialSubscriptionPayment && !uiState.shouldAutomaticallyPay,
        autoPayContent = autoPayContent,
        onBack = onBack,
        onEvent = onEvent,
        onClickAddTag = onClickAddTag,
        onClickTag = onClickTag,
        onDismissRetainedSendWarning = { isLoading = false },
        onSwipeRelease = { onSwipeRelease(uiState).also { isSwipeReleased = it } },
        onSwipeToConfirm = {
            isLoading = true
            isSwipeReleased = false
            scope.launch {
                delay(300.milliseconds)
                onEvent(SendEvent.SwipeToPay(uiState.session))
            }
        },
        onBiometricsSuccess = {
            isLoading = true
            showBiometrics = false
            onEvent(SendEvent.PayConfirmed)
        },
        onBiometricsFailure = {
            // Loading stays on, as on the direct PIN path; the PIN result resets it.
            showBiometrics = false
            onNavigateToPin()
        },
    )
}

/**
 * Whether the confirm screen is locked: from the swipe until it moves on or returns here. A swipe with nothing
 * running for it for [SWIPE_IDLE_RELEASE], such as one stopped before paying, no longer holds it, and neither does
 * the amount warning or the biometrics prompt, which the user answers. The review of a prepared fee clears the
 * swipe's loading, so it stays leavable until the user swipes again to accept it.
 */
@Composable
internal fun rememberConfirmLock(
    isLoading: Boolean,
    isSwipeRunning: Boolean,
    uiState: SendUiState,
    showBiometrics: Boolean = false,
): Boolean {
    val isAnswering = showBiometrics || uiState.isAsking
    // Keyed so a new run, or a closed prompt, locks from its first composition, before the effect resets it.
    var isSwipeIdle by remember(isLoading, isSwipeRunning, uiState.shouldConfirmPay, isAnswering) {
        mutableStateOf(false)
    }
    LaunchedEffect(isLoading, isSwipeRunning, uiState.shouldConfirmPay, isAnswering) {
        if (!isLoading || isSwipeRunning || uiState.shouldConfirmPay || isAnswering) return@LaunchedEffect
        delay(SWIPE_IDLE_RELEASE)
        isSwipeIdle = true
    }
    if (isAnswering) return false
    return isLoading && !isSwipeIdle
}

@Composable
internal fun AutoPayOverlay(
    isVisible: Boolean,
    content: (@Composable () -> Unit)?,
) {
    if (!isVisible || content == null) return
    Box(
        modifier = Modifier
            .fillMaxSize()
            .gradientBackground()
    ) {
        content()
    }
}

@Composable
internal fun SendConfirmContent(
    uiState: SendUiState,
    isNodeRunning: Boolean,
    isLoading: Boolean,
    showBiometrics: Boolean,
    modifier: Modifier = Modifier,
    preparingRequest: PaykitPaymentRequest? = null,
    preparingContact: PubkyProfile? = null,
    canGoBack: Boolean = true,
    isLocked: Boolean = false,
    initialShowDetails: Boolean = false,
    isAwaitingSavingsSync: Boolean = false,
    isSavingsScanOwed: Boolean = false,
    syncNodeVariant: SyncNodeVariant = SyncNodeVariant.LIGHTNING,
    autoPayContent: (@Composable () -> Unit)? = null,
    onBack: () -> Unit = {},
    onEvent: (SendEvent) -> Unit = {},
    onClickAddTag: () -> Unit = {},
    onClickTag: (String) -> Unit = {},
    onDismissRetainedSendWarning: () -> Unit = {},
    onSwipeToConfirm: () -> Unit = {},
    onSwipeRelease: () -> Boolean = { true },
    onBiometricsSuccess: () -> Unit = {},
    onBiometricsFailure: () -> Unit = {},
) {
    val isPreparing = preparingRequest != null
    val isAutomaticPaymentLoading = uiState.shouldAutomaticallyPay &&
        (uiState.initialSubscriptionPaymentAutoStartPending || isLoading)
    Box(
        modifier = modifier.testTag(
            if (isPreparing || uiState.isPaymentRequest) "PaymentRequestConfirm" else "SendConfirm",
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (isPreparing || uiState.isPaymentRequest) {
                        Modifier.background(Colors.Gray7)
                    } else {
                        Modifier.gradientBackground()
                    }
                )
                .navigationBarsPadding()
        ) {
            val isLnurlPay = uiState.paysLnurl

            SendContactTopBar(
                titleText = when {
                    isPreparing -> stringResource(R.string.wallet__payment_request)
                    uiState.isInitialSubscriptionPayment -> stringResource(R.string.subscriptions__review_and_subscribe)
                    uiState.isSubscriptionPayment -> stringResource(R.string.subscriptions__subscription)
                    uiState.isPaymentRequest -> stringResource(R.string.wallet__payment_request)
                    isLnurlPay -> stringResource(R.string.wallet__lnurl_p_title)
                    else -> stringResource(R.string.wallet__send_review)
                },
                contact = if (isPreparing) preparingContact else uiState.contactPaymentProfile,
                onBack = onBack.takeIf { canGoBack && !isLocked },
            )

            Spacer(Modifier.height(16.dp))

            if (!isPreparing && isAutomaticPaymentLoading) {
                FillHeight()
                GradientCircularProgressIndicator(modifier = Modifier.size(32.dp).align(Alignment.CenterHorizontally))
                FillHeight()
            } else if (isPreparing || isNodeRunning) {
                ContentRunning(
                    uiState = uiState,
                    isLoading = isLoading,
                    preparingRequest = preparingRequest,
                    preparingContact = preparingContact,
                    initialShowDetails = initialShowDetails,
                    isAwaitingSavingsSync = isAwaitingSavingsSync,
                    isSavingsScanOwed = isSavingsScanOwed,
                    // The payment's inputs stay as swiped while the swipe runs
                    onEvent = { if (!isLocked) onEvent(it) },
                    onClickAddTag = { if (!isLocked) onClickAddTag() },
                    onClickTag = { if (!isLocked) onClickTag(it) },
                    onSwipeToConfirm = onSwipeToConfirm,
                    onSwipeRelease = onSwipeRelease,
                )
            } else {
                SyncNodeView(
                    variant = syncNodeVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .testTag("sync_node_view")
                )
            }
        }

        AutoPayOverlay(isVisible = !isPreparing && isAutomaticPaymentLoading, content = autoPayContent)

        if (showBiometrics && !isPreparing) {
            BiometricsView(
                onSuccess = onBiometricsSuccess,
                onFailure = onBiometricsFailure,
            )
        }

        uiState.earlierPaymentQuestion?.takeUnless { isPreparing }?.let { question ->
            EarlierPaymentDialog(
                question = question,
                onSendAgain = { onEvent(SendEvent.SendEarlierPaymentAgain) },
                onView = { onEvent(SendEvent.ViewEarlierPayment) },
                onPayAnyway = { onEvent(SendEvent.PayAnyway) },
                onCancel = { onEvent(SendEvent.DismissEarlierPayment) },
            )
        }

        uiState.refusal?.takeUnless { isPreparing }?.let { SendRefusalDialog(it, onEvent) }

        uiState.showSanityWarningDialog?.takeUnless { isPreparing }?.let { dialog ->
            AppAlertDialog(
                title = stringResource(dialog.title),
                text = stringResource(dialog.message),
                confirmText = stringResource(R.string.wallet__send_yes),
                dismissText = stringResource(R.string.common__cancel),
                onConfirm = { onEvent(SendEvent.ConfirmAmountWarning(dialog)) },
                onDismiss = {
                    onEvent(SendEvent.DismissAmountWarning)
                    when {
                        dialog == SanityWarning.RETAINED_HARDWARE_SEND -> onDismissRetainedSendWarning()
                        uiState.isInitialSubscriptionPayment -> onEvent(SendEvent.CancelInitialSubscriptionPayment)
                        else -> onBack()
                    }
                },
                modifier = Modifier
                    .semantics { testTagsAsResourceId = true }
                    .testTag(dialog.testTag),
            )
        }
    }
}

@Composable
internal fun SendRefusalDialog(refusal: SendRefusal, onEvent: (SendEvent) -> Unit) {
    val hasPayment = refusal.activityId != null
    AppAlertDialog(
        title = stringResource(R.string.wallet__error_sending_title),
        text = refusal.text,
        confirmText = stringResource(
            if (hasPayment) R.string.wallet__send_dropped_prompt_view else R.string.common__ok
        ),
        dismissText = stringResource(R.string.common__cancel),
        onConfirm = { onEvent(if (hasPayment) SendEvent.ViewRefusingPayment else SendEvent.DismissRefusal) },
        onDismiss = { onEvent(SendEvent.DismissRefusal) },
        modifier = Modifier.testTag("SendRefusalDialog"),
    )
}

@Composable
@Suppress("CyclomaticComplexMethod")
private fun ContentRunning(
    uiState: SendUiState,
    isLoading: Boolean,
    modifier: Modifier = Modifier,
    preparingRequest: PaykitPaymentRequest? = null,
    preparingContact: PubkyProfile? = null,
    initialShowDetails: Boolean = false,
    isAwaitingSavingsSync: Boolean = false,
    isSavingsScanOwed: Boolean = false,
    onEvent: (SendEvent) -> Unit = {},
    onClickAddTag: () -> Unit = {},
    onClickTag: (String) -> Unit = {},
    onSwipeToConfirm: () -> Unit = {},
    onSwipeRelease: () -> Boolean = { true },
) {
    var showDetails by rememberSaveable(initialShowDetails) { mutableStateOf(initialShowDetails) }
    val swipeProgress = remember { mutableFloatStateOf(0f) }
    val isPreparing = preparingRequest != null
    val isLnurlPay = !isPreparing && uiState.paysLnurl
    val isHardwareFeeLoading = uiState.hardwareWalletId != null && uiState.onchainFeeUi.isLoading

    val accentColor = when {
        preparingRequest != null -> preparingRequest.preparingAccentColor()
        uiState.payMethod == SendMethod.LIGHTNING -> Colors.Purple
        else -> Colors.Brand
    }

    Column(
        modifier = modifier
            .padding(horizontal = 16.dp)
            .fillMaxSize()
    ) {
        if (preparingRequest != null) {
            Caption13Up(
                text = stringResource(R.string.wallet__payment_request_requested_amount),
                color = Colors.White64
            )
            VerticalSpacer(8.dp)
        }
        if (preparingRequest != null && preparingRequest.amount.asset != PaykitAsset.BTC) {
            PaykitAmountDisplay(preparingRequest.amount)
        } else {
            BalanceHeaderView(
                sats = (preparingRequest?.amount?.atomic ?: uiState.amount).toLong(),
                useSwipeToHide = false,
                onClick = {
                    if (!isPreparing && uiState.isAmountEditable) onEvent(SendEvent.BackToAmount)
                },
                testTag = "ReviewAmount",
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("ReviewAmount")
            )
        }

        if (!isPreparing && isSavingsScanOwed && uiState.isMaxFromSavings()) {
            VerticalSpacer(8.dp)
            BodyS(
                text = stringResource(R.string.wallet__send_max_still_scanning),
                color = Colors.White64,
                modifier = Modifier.testTag("SendMaxStillScanning")
            )
        }

        if (!isPreparing && uiState.isPaymentRequest && uiState.canSwitchConfirmFundingSource && !showDetails) {
            VerticalSpacer(16.dp)
            SendFundingSourceButton(
                uiState = uiState,
                onClick = { onEvent(SendEvent.PaymentMethodSelect(it)) },
                interactionsEnabled = !isLoading && !isHardwareFeeLoading,
                confirmation = true,
                modifier = Modifier.align(Alignment.End).testTag("SendConfirmAssetButton")
            )
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag("SendConfirmContent")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
            ) {
                VerticalSpacer(if (isPreparing || uiState.isPaymentRequest) 24.dp else 44.dp)

                if (isLnurlPay && !uiState.isPaymentRequest) {
                    LnurlPayDetails(uiState = uiState, isLoading = isLoading, onEvent = onEvent)
                } else if (showDetails && !isPreparing) {
                    when (uiState.payMethod) {
                        SendMethod.ONCHAIN -> {
                            OnChainDetails(
                                uiState = uiState,
                                interactionsEnabled = !isLoading && !isHardwareFeeLoading,
                                onEvent = onEvent,
                            )
                            VerticalSpacer(16.dp)
                            TagsSection(uiState, onClickTag, onClickAddTag)
                            uiState.confirmationRequestNote?.let {
                                VerticalSpacer(16.dp)
                                PaymentRequestInvoiceNote(note = it)
                            }
                        }

                        SendMethod.LIGHTNING -> {
                            LightningDetails(
                                uiState = uiState,
                                interactionsEnabled = !isLoading,
                                onEvent = onEvent,
                                onClickTag = onClickTag,
                                onClickAddTag = onClickAddTag,
                            )
                            val lnurlPay = uiState.lnurl as? LnurlParams.LnurlPay
                            if (uiState.paysLnurl && lnurlPay?.data?.commentAllowed() == true) {
                                LnurlCommentSection(uiState, onEvent, enabled = !isLoading)
                            }
                        }
                    }
                } else {
                    if (isPreparing || uiState.isPaymentRequest) {
                        PaymentRequestSummary(
                            profile = if (isPreparing) preparingContact else uiState.contactPaymentProfile,
                            note = if (isPreparing) preparingRequest.note else uiState.confirmationRequestNote,
                            accentColor = accentColor,
                        )
                        VerticalSpacer(16.dp)
                    }
                    PaymentReviewIllustration(
                        swipeProgress = { swipeProgress.floatValue },
                        isPaymentRequest = isPreparing || uiState.isPaymentRequest,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        uiState.feeRefusal?.takeUnless { isPreparing || uiState.payMethod != SendMethod.ONCHAIN }?.let {
            VerticalSpacer(16.dp)
            BodyS(text = it, color = Colors.White64, modifier = Modifier.testTag("SendFeeRefusal"))
        }

        uiState.heldRequestNote?.takeUnless { isPreparing }?.let {
            VerticalSpacer(16.dp)
            BodyS(
                text = stringResource(R.string.wallet__send_held_request_note)
                    .replace("{amount}", "$BITCOIN_SYMBOL ${it.amountSats.formatToModernDisplay()}")
                    .replace("{date}", Instant.ofEpochSecond(it.timestamp.toLong()).formatted(DatePattern.DATE_FORMAT)),
                color = Colors.White64,
                modifier = Modifier.testTag("HeldRequestNote")
            )
        }

        if ((!isLnurlPay || uiState.isPaymentRequest) && !isPreparing) {
            PrimaryButton(
                text = stringResource(
                    if (showDetails) R.string.common__hide_details else R.string.common__show_details
                ),
                size = ButtonSize.Small,
                onClick = { showDetails = !showDetails },
                icon = {
                    Icon(
                        painter = painterResource(
                            if (showDetails) {
                                R.drawable.ic_eye_slash
                            } else {
                                when (uiState.payMethod) {
                                    SendMethod.ONCHAIN -> R.drawable.ic_speed_normal
                                    SendMethod.LIGHTNING -> R.drawable.ic_lightning
                                }
                            }
                        ),
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(16.dp)
                    )
                },
                fullWidth = false,
                color = Colors.Gray65,
                enableGradient = false,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .testTag("SendConfirmToggleDetails")
            )
        }

        VerticalSpacer(16.dp)

        // A drag that began on one send never ends on the next
        key(uiState.session) {
            SwipeToConfirm(
                text = stringResource(
                    if (!isPreparing && uiState.isInitialSubscriptionPayment) {
                        R.string.subscriptions__swipe_to_subscribe_and_pay
                    } else {
                        R.string.wallet__send_swipe
                    }
                ),
                color = accentColor,
                // an onchain refresh can lower a max amount, so the amount is not final until it settles
                // Its fee waits for the first Savings sync, so there is nothing to approve yet
                enabled = !isPreparing && !isAwaitingSavingsSync && uiState.canSwipeToPay(),
                loading = isPreparing || isLoading,
                confirmed = !isPreparing && isLoading,
                progress = swipeProgress,
                onConfirm = onSwipeToConfirm,
                onRelease = onSwipeRelease,
                modifier = if (isPreparing) {
                    Modifier.semantics { disabled() }.testTag("PaymentRequestPreparing")
                } else {
                    Modifier
                }
            )
        }
        VerticalSpacer(16.dp)
    }
}

private fun SendUiState.isMaxFromSavings() =
    isMaxAmount && payMethod == SendMethod.ONCHAIN && hardwareWalletId == null

@Composable
private fun LnurlCommentSection(
    uiState: SendUiState,
    onEvent: (SendEvent) -> Unit,
    enabled: Boolean,
) {
    Spacer(modifier = Modifier.height(16.dp))
    Caption13Up(stringResource(R.string.wallet__lnurl_pay_confirm__comment), color = Colors.White64)
    Spacer(modifier = Modifier.height(8.dp))

    TextInput(
        value = uiState.comment,
        placeholder = stringResource(R.string.wallet__lnurl_pay_confirm__comment_placeholder),
        onValueChange = { onEvent(SendEvent.CommentChange(it)) },
        minLines = 3,
        maxLines = 3,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("CommentInput")
    )
}

@Composable
private fun TagsSection(
    uiState: SendUiState,
    onClickTag: (String) -> Unit,
    onClickAddTag: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SendCell(
        caption = stringResource(R.string.wallet__tags),
        modifier = modifier
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            uiState.selectedTags.forEach { tagText ->
                TagButton(
                    text = tagText,
                    displayIconClose = true,
                    onClick = { onClickTag(tagText) },
                )
            }
            AddTagButton(
                onClick = onClickAddTag,
                modifier = Modifier.testTag("TagsAddSend")
            )
        }
    }
}

@Composable
private fun OnChainDetails(
    uiState: SendUiState,
    interactionsEnabled: Boolean,
    onEvent: (SendEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val feeUi = uiState.onchainFeeUi
    Column(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.height(IntrinsicSize.Min)
        ) {
            SendCell(
                caption = stringResource(R.string.wallet__send_from),
                modifier = Modifier.weight(1f)
            ) {
                SendFundingSourceButton(
                    uiState = uiState,
                    onClick = { onEvent(SendEvent.PaymentMethodSelect(it)) },
                    interactionsEnabled = interactionsEnabled,
                    confirmation = true,
                    modifier = Modifier.testTag("SendConfirmAssetButton")
                )
            }
            SendCell(
                caption = stringResource(
                    if (uiState.isPaymentRequest && !uiState.isMerchantPaymentRequest) {
                        R.string.wallet__payment_request_contact
                    } else {
                        R.string.wallet__send_to
                    }
                ),
                modifier = Modifier.weight(1f)
            ) {
                if (uiState.contactPaymentProfile != null) {
                    ContactRecipient(profile = uiState.contactPaymentProfile)
                } else {
                    BodySSB(
                        text = uiState.address,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                        style = AppTextStyles.BodySSB.copy(
                            fontFeatureSettings = AppTextStyles.NO_CONTEXTUAL_ALTERNATES,
                        ),
                        modifier = Modifier
                            .height(28.dp)
                            .wrapContentHeight(Alignment.CenterVertically)
                            .clickableAlpha { onEvent(SendEvent.NavToAddress) }
                            .testTag("ReviewUri")
                    )
                }
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.height(IntrinsicSize.Min)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickableAlpha(enabled = interactionsEnabled && !uiState.isRetainedHardwarePayment) {
                        onEvent(SendEvent.SpeedAndFee)
                    }
            ) {
                SendCell(caption = stringResource(R.string.wallet__send_fee_and_speed)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (feeUi.isLoading) {
                            GradientCircularProgressIndicator(
                                tint = feeUi.rate.color,
                                modifier = Modifier
                                    .size(16.dp)
                                    .padding(3.dp),
                            )
                        } else {
                            Icon(
                                painterResource(feeUi.rate.icon),
                                contentDescription = null,
                                tint = feeUi.rate.color,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        val feeTextModifier = Modifier.animateContentSize(animationSpec = tween(200))
                        if (feeUi.sats == null) {
                            BodySSB(
                                text = stringResource(feeUi.rate.title),
                                modifier = feeTextModifier
                            )
                        } else {
                            val feeText = let {
                                val prefix = stringResource(feeUi.rate.title)
                                val value = rememberMoneyText(feeUi.sats, showSymbol = true)
                                "$prefix ($value)"
                            }
                            BodySSB(
                                text = feeText.withAccent(accentColor = Colors.White),
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                                modifier = feeTextModifier
                            )
                        }
                        Icon(
                            painterResource(R.drawable.ic_pencil_simple),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
            SendCell(
                caption = stringResource(R.string.wallet__send_confirming_in),
                modifier = Modifier.weight(1f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_clock),
                        contentDescription = null,
                        tint = Colors.Brand,
                        modifier = Modifier.size(16.dp)
                    )
                    val confirmationRate = if (feeUi.rate == FeeRate.CUSTOM) {
                        FeeRate.forConfirmation(uiState.speed, uiState.feeRates)
                    } else {
                        feeUi.rate
                    }
                    BodySSB(stringResource(confirmationRate.description))
                }
            }
        }
    }
}

@Composable
private fun LightningDetails(
    uiState: SendUiState,
    interactionsEnabled: Boolean,
    onEvent: (SendEvent) -> Unit,
    onClickTag: (String) -> Unit,
    onClickAddTag: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isLnurlPay = uiState.paysLnurl
    val expirySeconds = uiState.decodedInvoice?.expirySeconds
    val description = uiState.decodedInvoice?.description
    val destination = uiState.routedPaykitRoute?.serviceLeg?.endpoint?.value
        ?: when (val lnurl = uiState.lnurl) {
            is LnurlParams.LnurlPay -> lnurl.data.uri
            else -> uiState.decodedInvoice?.bolt11.orEmpty()
        }

    Column(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.height(IntrinsicSize.Min)
        ) {
            SendCell(
                caption = stringResource(R.string.wallet__send_from),
                modifier = Modifier.weight(1f)
            ) {
                SendFundingSourceButton(
                    uiState = uiState,
                    onClick = { onEvent(SendEvent.PaymentMethodSelect(it)) },
                    interactionsEnabled = interactionsEnabled,
                    confirmation = true,
                    modifier = Modifier.testTag("SendConfirmAssetButton")
                )
            }
            SendCell(
                caption = stringResource(
                    if (uiState.isPaymentRequest && !uiState.isMerchantPaymentRequest) {
                        R.string.wallet__payment_request_contact
                    } else {
                        R.string.wallet__send_to
                    }
                ),
                modifier = Modifier.weight(1f)
            ) {
                if (uiState.contactPaymentProfile != null) {
                    ContactRecipient(profile = uiState.contactPaymentProfile)
                } else {
                    BodySSB(
                        text = destination,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                        modifier = Modifier
                            .height(28.dp)
                            .wrapContentHeight(Alignment.CenterVertically)
                            .clickableAlpha { onEvent(SendEvent.NavToAddress) }
                            .testTag("ReviewUri")
                    )
                }
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.height(IntrinsicSize.Min)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .let { if (uiState.canSwitchWallet) it.clickableAlpha { onEvent(SendEvent.SpeedAndFee) } else it }
            ) {
                SendCell(caption = stringResource(R.string.wallet__send_fee_and_speed)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_lightning),
                            contentDescription = null,
                            tint = Colors.Purple,
                            modifier = Modifier.size(16.dp)
                        )
                        uiState.lightningFeeSats
                            ?.takeIf { it > 0 }
                            ?.let { feeSat ->
                                val feeText = let {
                                    val prefix = stringResource(R.string.fee__instant__title)
                                    val value = rememberMoneyText(feeSat, showSymbol = true)
                                    "$prefix (± $value)"
                                }
                                BodySSB(
                                    text = feeText.withAccent(accentColor = Colors.White),
                                    maxLines = 1,
                                    overflow = TextOverflow.MiddleEllipsis,
                                )
                            } ?: BodySSB(text = stringResource(R.string.fee__instant__title))
                        if (uiState.canSwitchWallet) {
                            Icon(
                                painterResource(R.drawable.ic_pencil_simple),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
            if (!isLnurlPay && expirySeconds != null) {
                SendCell(
                    caption = stringResource(R.string.wallet__send_invoice_expiration),
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_timer),
                            contentDescription = null,
                            tint = Colors.Purple,
                            modifier = Modifier.size(16.dp)
                        )
                        val timestampSeconds = uiState.decodedInvoice.timestampSeconds
                        val invoiceExpiryText by produceState("", timestampSeconds, expirySeconds) {
                            val expiryMoment = timestampSeconds + expirySeconds
                            while (true) {
                                val now = System.currentTimeMillis() / 1000
                                val remaining = (expiryMoment.toLong() - now).coerceAtLeast(0)
                                value = formatInvoiceExpiryRelative(remaining.toULong())
                                delay(EXPIRY_REFRESH_INTERVAL)
                            }
                        }
                        BodySSB(text = invoiceExpiryText)
                    }
                }
            }
        }

        val swapRoute = uiState.paykitSwapRoute
        val swapQuote = swapRoute?.quote
        if (swapQuote != null) {
            val provider = swapRoute.providerName?.takeIf { it.isNotBlank() }
                ?: swapQuote.providerPubky.ellipsisMiddle(PROVIDER_KEY_LENGTH)
            SendCell(caption = stringResource(R.string.wallet__send_swap_route)) {
                BodySSB(
                    text = stringResource(R.string.wallet__send_swap_route_provider, provider),
                    maxLines = 1,
                    modifier = Modifier.testTag("ReviewSwapRoute")
                )
            }
        }

        if (!isLnurlPay && !description.isNullOrEmpty() && description.trim() != uiState.confirmationRequestNote) {
            SendCell(caption = stringResource(R.string.wallet__note)) {
                Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    BodySSB(text = description, maxLines = 1)
                }
            }
        }

        if (!isLnurlPay) {
            TagsSection(
                uiState = uiState,
                onClickTag = onClickTag,
                onClickAddTag = onClickAddTag,
            )
        }

        uiState.confirmationRequestNote?.let {
            PaymentRequestInvoiceNote(note = it)
        }
    }
}

@Composable
private fun ContactRecipient(
    profile: PubkyProfile,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .padding(vertical = 2.dp)
            .testTag("ReviewContactRecipient")
    ) {
        PubkyContactAvatar(profile = profile, size = 24.dp)
        BodySSB(
            text = profile.name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** An on-chain pick, a Spark leg or a swap route keeps the contact's LNURL in state without paying it. */
private val SendUiState.paysLnurl: Boolean
    get() = lnurl is LnurlParams.LnurlPay && payMethod == SendMethod.LIGHTNING &&
        routedPaykitRoute?.serviceLeg == null && activePaykitSwapRoute == null

private val SendUiState.confirmationRequestNote: String?
    get() = paymentRequestNote?.trim()?.takeIf { isPaymentRequest && it.isNotEmpty() }

@Composable
private fun LnurlPayDetails(
    uiState: SendUiState,
    isLoading: Boolean,
    onEvent: (SendEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val lnurlPay = uiState.lnurl as? LnurlParams.LnurlPay ?: return
    Column(modifier = modifier.fillMaxWidth()) {
        SendCell(caption = stringResource(R.string.wallet__send_invoice)) {
            BodySSB(
                text = lnurlPay.data.uri,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                modifier = Modifier
                    .height(28.dp)
                    .wrapContentHeight(Alignment.CenterVertically)
                    .clickableAlpha { onEvent(SendEvent.NavToAddress) }
                    .testTag("ReviewUri")
            )
        }

        VerticalSpacer(16.dp)

        SendCell(caption = stringResource(R.string.wallet__send_fee_and_speed)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    painterResource(R.drawable.ic_lightning),
                    contentDescription = null,
                    tint = Colors.Purple,
                    modifier = Modifier.size(16.dp)
                )
                uiState.lightningFeeSats
                    ?.takeIf { it > 0 }
                    ?.let { feeSat ->
                        val feeText = let {
                            val prefix = stringResource(R.string.fee__instant__title)
                            val value = rememberMoneyText(feeSat, showSymbol = true)
                            "$prefix (± $value)"
                        }
                        BodySSB(
                            text = feeText.withAccent(accentColor = Colors.White),
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                    } ?: BodySSB(text = stringResource(R.string.fee__instant__title))
            }
        }

        if (lnurlPay.data.commentAllowed()) {
            LnurlCommentSection(uiState, onEvent, enabled = !isLoading)
        }
    }
}

private fun sendUiState() = SendUiState(
    amount = 2_345u,
    address = "bcrt1qkgfgyxyqhvkdqh04sklnzxphmcds6vft6y7h0r",
    decodedInvoice = LightningInvoice(
        bolt11 = "lnbcrt1p5frwyedq2gf5hg6mfwsnp4qdkkcte90vc7c5z6z72uu5p2schwkmlx9j704tuwm2z59wfgku46xpp56yfmwmfxtl",
        paymentHash = ByteArray(0),
        amountSatoshis = 6_543u,
        timestampSeconds = 0u,
        expirySeconds = 3600u,
        isExpired = false,
        networkType = NetworkType.REGTEST,
        payeeNodeId = null,
        description = "Some invoice description",
    ),
)

private fun PaykitPaymentRequest.preparingAccentColor(): Color {
    val methods = acceptedPaymentEndpointIdentifiers.mapNotNull(MethodId::fromRawValue)
    return when {
        methods.isEmpty() -> Colors.White64
        methods.all { it == MethodId.UsdtArbitrum } -> Colors.Usdt
        methods.all { it == MethodId.Bolt11 || it == MethodId.Lnurl } -> Colors.Purple
        methods.all { it.isOnchain } -> Colors.Brand
        else -> Colors.White64
    }
}

@Preview(showSystemUi = true, group = "onchain")
@Composable
private fun PreviewOnChain() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    selectedTags = persistentListOf("car", "house", "uber"),
                    speed = TransactionSpeed.Medium,
                    onchainFeeUi = OnchainFeeUi(
                        rate = FeeRate.NORMAL,
                        sats = 1_234,
                    ),
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true, group = "onchain details")
@Composable
private fun PreviewOnChainDetails() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    selectedTags = persistentListOf("car", "house", "uber"),
                    speed = TransactionSpeed.Medium,
                    onchainFeeUi = OnchainFeeUi(
                        rate = FeeRate.NORMAL,
                        sats = 1_234,
                    ),
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                initialShowDetails = true,
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Preview(showSystemUi = true, group = "lightning details")
@Composable
private fun PreviewLightningDetails() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    amount = 6_543u,
                    payMethod = SendMethod.LIGHTNING,
                    selectedTags = persistentListOf("coffee"),
                    lightningFeeSats = 43,
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                initialShowDetails = true,
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Preview(showSystemUi = true, group = "onchain", device = Devices.NEXUS_5)
@Composable
private fun PreviewOnChainLongFeeSmallScreen() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    amount = 2_345_678u,
                    selectedTags = persistentListOf("car", "house", "uber"),
                    speed = TransactionSpeed.Custom(12_345u),
                    onchainFeeUi = OnchainFeeUi(
                        rate = FeeRate.CUSTOM,
                        sats = 654_321,
                    ),
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true, group = "onchain")
@Composable
private fun PreviewOnChainFeeLoading() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    selectedTags = persistentListOf("car", "house", "uber"),
                    onchainFeeUi = OnchainFeeUi(isLoading = true),
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewLightning() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    amount = 6_543u,
                    payMethod = SendMethod.LIGHTNING,
                    selectedTags = persistentListOf(),
                    lightningFeeSats = 43,
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true, group = "payment request")
@Composable
private fun PreviewPaymentRequest() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    amount = 21_000u,
                    payMethod = SendMethod.LIGHTNING,
                    isPaymentRequest = true,
                    contactPaymentProfile = PubkyProfile.placeholder("pk8e3xqyn5ha6swnhwp4bcw4dkj").copy(
                        name = "Anna Pleb",
                    ),
                    paymentRequestNote = "Lunch last week",
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true, group = "payment request")
@Composable
private fun PreviewPaymentRequestDetails() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    amount = 21_000u,
                    payMethod = SendMethod.LIGHTNING,
                    lightningFeeSats = 1,
                    isPaymentRequest = true,
                    contactPaymentProfile = PubkyProfile.placeholder("pk8e3xqyn5ha6swnhwp4bcw4dkj").copy(
                        name = "Areem Holden",
                    ),
                    paymentRequestNote = "Lunch last week",
                    selectedTags = persistentListOf("Lunch"),
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                initialShowDetails = true,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true, group = "payment request")
@Composable
private fun PreviewPaymentRequestWithoutNote() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    amount = 21_000u,
                    isPaymentRequest = true,
                    contactPaymentProfile = PubkyProfile.placeholder("pk8e3xqyn5ha6swnhwp4bcw4dkj"),
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewLnurl() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    payMethod = SendMethod.LIGHTNING,
                    lnurl = LnurlParams.LnurlPay(
                        data = LnurlPayData(
                            uri = "veryLongLnurlPayUri12345677890123456789012345678901234567890",
                            callback = "",
                            metadataStr = "",
                            commentAllowed = 255u,
                            minSendable = 1000u,
                            maxSendable = 1000_000u,
                            allowsNostr = false,
                            nostrPubkey = null,
                        ),
                    ),
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true, group = "lnurl details")
@Composable
private fun PreviewLnurlDetails() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    amount = 5_000u,
                    payMethod = SendMethod.LIGHTNING,
                    lightningFeeSats = 12,
                    lnurl = LnurlParams.LnurlPay(
                        data = LnurlPayData(
                            uri = "veryLongLnurlPayUri12345677890123456789012345678901234567890",
                            callback = "",
                            metadataStr = "",
                            commentAllowed = 255u,
                            minSendable = 1000u,
                            maxSendable = 1000_000u,
                            allowsNostr = false,
                            nostrPubkey = null,
                        ),
                    ),
                    comment = "Thanks for the coffee!",
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = false,
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewBio() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState(),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = true,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewDialog() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    showSanityWarningDialog = SanityWarning.VALUE_OVER_100_USD,
                ),
                isNodeRunning = true,
                isLoading = false,
                showBiometrics = true,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewNodeNotRunning() {
    AppThemeSurface {
        BottomSheetPreview {
            SendConfirmContent(
                uiState = sendUiState().copy(
                    payMethod = SendMethod.LIGHTNING,
                    lnurl = LnurlParams.LnurlPay(
                        data = LnurlPayData(
                            uri = "veryLongLnurlPayUri12345677890123456789012345678901234567890",
                            callback = "",
                            metadataStr = "",
                            commentAllowed = 255u,
                            minSendable = 1000u,
                            maxSendable = 1000_000u,
                            allowsNostr = false,
                            nostrPubkey = null,
                        ),
                    ),
                ),
                isNodeRunning = false,
                isLoading = false,
                showBiometrics = false,
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}
