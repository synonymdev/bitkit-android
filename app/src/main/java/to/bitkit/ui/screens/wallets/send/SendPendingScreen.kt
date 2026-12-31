package to.bitkit.ui.screens.wallets.send

import androidx.annotation.StringRes
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import to.bitkit.R
import to.bitkit.ext.withPaymentReview
import to.bitkit.models.BITCOIN_SYMBOL
import to.bitkit.models.Toast
import to.bitkit.models.WalletScope
import to.bitkit.models.formatToModernDisplay
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.refusalText
import to.bitkit.onchain.textOf
import to.bitkit.repositories.OnchainRecoveryFeeRate
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.PendingPaymentResolution
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.BalanceHeaderView
import to.bitkit.ui.components.BiometricsView
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.TextInput
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.settingsViewModel
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberBiometricAuthSupported
import to.bitkit.viewmodels.SanityWarning

const val RECOVERY_PIN_CHECK_RESULT_KEY = "RECOVERY_PIN_CHECK_RESULT_KEY"

@Composable
fun SendPendingScreen(
    paymentHash: String,
    amount: Long,
    observeResolution: Boolean = true,
    isOnchain: Boolean = false,
    onPaymentSuccess: (String, Long) -> Unit,
    onPaymentError: (PendingPaymentResolution.Failure) -> Unit,
    onClose: () -> Unit,
    onViewDetails: (String) -> Unit,
    viewModel: SendPendingViewModel,
    walletId: String = WalletScope.default,
    refusalReason: String? = null,
    retryOriginal:
    suspend (
        OnchainSendAttempt,
        ULong,
        suspend (OnchainPreparedReceipt, List<SanityWarning>) -> Unit
    ) -> Result<OnchainSendOutcome>,
    onRecovered: (String, Long) -> Unit,
    savedStateHandle: SavedStateHandle,
    onNavigateToPin: () -> Unit,
    beginPaymentReview: () -> (() -> Unit),
    onRecoveredTransfer: (OnchainSendAttempt) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    val txid = paymentHash.takeIf { isOnchain && it.matches(Regex("[0-9a-fA-F]{64}")) }
    LaunchedEffect(Unit) {
        if (isOnchain) {
            viewModel.initOnchain(txid, amount, walletId)
        } else if (observeResolution) {
            viewModel.init(paymentHash, amount)
        }
    }

    uiState.resolution?.takeIf { observeResolution }?.let { resolution ->
        LaunchedEffect(resolution) {
            when (resolution) {
                is PendingPaymentResolution.Success -> onPaymentSuccess(
                    resolution.paymentHash,
                    resolution.amountWithFeeSats ?: amount,
                )
                is PendingPaymentResolution.Failure -> onPaymentError(resolution)
            }
            viewModel.onResolutionHandled()
        }
    }

    var showAbandonConfirmation by remember { mutableStateOf(false) }
    LaunchedEffect(uiState.asksCancelAgain) {
        if (!uiState.asksCancelAgain) return@LaunchedEffect
        showAbandonConfirmation = true
        viewModel.onCancelAskedAgain()
    }
    AbandonExpiredPayment(
        abandonError = uiState.abandonErrorMessage(),
        isAbandoned = uiState.abandoned,
        title = uiState.abandonTitle,
        note = when {
            uiState.isSpentElsewhere -> R.string.wallet__send_pending__abandon_spent_note
            uiState.isCoinMissing -> R.string.wallet__send_pending__cancel_left_note
            else -> uiState.abandonableAttempt.abandonNote()
        },
        doneText = if (uiState.isSpentElsewhere) {
            R.string.wallet__send_pending__abandon_spent_done
        } else {
            R.string.wallet__send_pending__abandon_done
        },
        showConfirmation = showAbandonConfirmation,
        onConfirm = { requiresPin, useBiometrics ->
            showAbandonConfirmation = false
            viewModel.abandonExpired(requiresPin, useBiometrics)
        },
        onDismiss = { showAbandonConfirmation = false },
        onClose = onClose,
    )

    CancelLostToast(uiState.isCancelLost)
    uiState.recoveredTxid?.let { winner ->
        LaunchedEffect(winner) { onRecovered(winner, uiState.amount) }
    }
    uiState.recoveredTransfer?.let { winner ->
        LaunchedEffect(winner.attemptId, winner.txid) { onRecoveredTransfer(winner) }
    }
    RecoveryAuthorization(
        uiState,
        savedStateHandle,
        onNavigateToPin,
        viewModel,
        beginPaymentReview,
        showAbandonConfirmation,
        { rate, approve -> viewModel.retryOriginal(rate) { attempt, fee -> retryOriginal(attempt, fee, approve) } },
    ) { onRetry ->
        SendPendingContent(
            amount = if (observeResolution || isOnchain) uiState.amount else amount,
            isOnchain = isOnchain,
            activityId = uiState.activityId,
            txid = uiState.currentTxid ?: txid,
            refusalReason = refusalReason,
            onClose = onClose,
            onViewDetails = onViewDetails,
            canRetry = uiState.canRetry,
            isRecovering = uiState.isRecovering,
            recoveryError = uiState.abandonErrorMessage() ?: uiState.recoveryErrorMessage(),
            onRetry = onRetry,
            onViewEarlier = uiState.refusingActivityId?.takeIf { uiState.coreRefusal?.earlierTxid != null }
                ?.let { activityId -> { onViewDetails(activityId) } },
            canAbandon = uiState.abandonableAttempt != null,
            abandonTitle = uiState.abandonTitle,
            isCancelWaiting = uiState.isCancelWaiting,
            isAbandoning = uiState.isAbandoning,
            onAbandon = { showAbandonConfirmation = true },
            modifier = if (uiState.asksToKeepOpen) Modifier.keepScreenOn() else Modifier,
        )
    }
}

@get:StringRes
private val SendPendingUiState.abandonTitle: Int
    get() = if (isCoinMissing) {
        R.string.wallet__send_pending__cancel_left
    } else {
        R.string.wallet__send_pending__abandon
    }

@Composable
private fun CancelLostToast(isCancelLost: Boolean) {
    val text = stringResource(R.string.wallet__send_pending__cancel_lost)
    LaunchedEffect(isCancelLost) {
        if (isCancelLost) ToastEventBus.send(type = Toast.ToastType.INFO, title = text)
    }
}

@Composable
private fun AbandonExpiredPayment(
    abandonError: String?,
    isAbandoned: Boolean,
    @StringRes title: Int,
    @StringRes note: Int,
    @StringRes doneText: Int,
    showConfirmation: Boolean,
    onConfirm: (requiresPin: Boolean, useBiometrics: Boolean) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
) {
    val settings = settingsViewModel ?: return
    val isPinEnabled by settings.isPinEnabled.collectAsStateWithLifecycle()
    val pinForPayments by settings.isPinForPaymentsEnabled.collectAsStateWithLifecycle()
    val isBiometricEnabled by settings.isBiometricEnabled.collectAsStateWithLifecycle()
    val canUseBiometrics = appViewModel?.canUseBiometrics?.collectAsStateWithLifecycle()?.value == true
    val isBiometrySupported = rememberBiometricAuthSupported()
    val abandonedToast = stringResource(doneText)
    // The cancel can take up to 30 s; a failure is announced, not only shown above the hourglass.
    LaunchedEffect(abandonError) {
        abandonError?.let { ToastEventBus.send(type = Toast.ToastType.WARNING, title = it) }
    }
    LaunchedEffect(isAbandoned) {
        if (isAbandoned) {
            ToastEventBus.send(type = Toast.ToastType.SUCCESS, title = abandonedToast)
            onClose()
        }
    }
    if (showConfirmation) {
        AppAlertDialog(
            title = stringResource(title),
            text = stringResource(note),
            confirmText = stringResource(R.string.common__continue),
            dismissText = stringResource(R.string.common__cancel),
            onConfirm = {
                onConfirm(isPinEnabled && pinForPayments, isBiometricEnabled && isBiometrySupported && canUseBiometrics)
            },
            onDismiss = onDismiss,
        )
    }
}

@StringRes
private fun OnchainSendAttempt?.abandonNote(): Int = when {
    this?.isBlocktankFunding == true -> R.string.wallet__send_pending__abandon_transfer_note
    this?.mayFundSparkExit == true -> R.string.wallet__send_pending__abandon_exit_note
    else -> R.string.wallet__send_pending__abandon_note
}

@Composable
private fun SendPendingUiState.abandonErrorMessage(): String? = when (abandonError) {
    null -> null
    AbandonError.MayStillConfirm -> stringResource(R.string.wallet__send_pending__abandon_refused)
    AbandonError.SyncUnavailable -> stringResource(R.string.wallet__send_pending__abandon_sync)
    AbandonError.ReleasePending -> stringResource(R.string.wallet__send_pending__abandon_pending)
    AbandonError.ScanRunning -> stringResource(R.string.wallet__onchain_cancel_wait)
    AbandonError.CatchingUp,
    AbandonError.SavingsUnavailable,
    AbandonError.SavingsUnavailableStorage,
    -> LocalContext.current.refusalText("", abandonError.wait)
}

/** The text asks to keep the app open, so the screen stays on. */
private val SendPendingUiState.asksToKeepOpen: Boolean
    get() = listOfNotNull(abandonError?.wait, retryRefusal?.wait).any { it.asksToKeepOpen }

@Composable
private fun SendPendingUiState.recoveryErrorMessage(): String? = when {
    retryRefusal != null ->
        LocalContext.current.refusalText(stringResource(R.string.wallet__send_retry_not_sent), retryRefusal.wait)

    coreRefusal != null -> LocalContext.current.textOf(coreRefusal)
    recoveryError == null -> null
    invalidFeeRate -> stringResource(R.string.wallet__send_pending__retry_invalid_fee)
    else -> stringResource(R.string.wallet__send_pending__retry_error)
}

@Composable
private fun RecoveryAuthorization(
    uiState: SendPendingUiState,
    savedStateHandle: SavedStateHandle,
    onNavigateToPin: () -> Unit,
    viewModel: SendPendingViewModel,
    beginPaymentReview: () -> (() -> Unit),
    showAbandonConfirmation: Boolean,
    retryOriginal: (ULong, suspend (OnchainPreparedReceipt, List<SanityWarning>) -> Unit) -> Unit,
    content: @Composable (() -> Unit) -> Unit,
) {
    var showFeeApproval by remember { mutableStateOf(false) }
    var feeInput by rememberSaveable { mutableStateOf("") }
    val settings = settingsViewModel ?: return
    val isPinEnabled by settings.isPinEnabled.collectAsStateWithLifecycle()
    val pinForPayments by settings.isPinForPaymentsEnabled.collectAsStateWithLifecycle()
    val isBiometricEnabled by settings.isBiometricEnabled.collectAsStateWithLifecycle()
    val canUseBiometrics = appViewModel?.canUseBiometrics?.collectAsStateWithLifecycle()?.value == true
    val isBiometrySupported = rememberBiometricAuthSupported()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reviewing = (showFeeApproval && uiState.recoveryAttempt != null) ||
        showAbandonConfirmation || uiState.recoveryApproval != null
    LaunchedEffect(reviewing, lifecycle, beginPaymentReview) {
        if (!reviewing) return@LaunchedEffect
        lifecycle.withPaymentReview(beginPaymentReview)
    }
    LaunchedEffect(savedStateHandle) { viewModel.followRecoveryPin(savedStateHandle) }
    LaunchedEffect(uiState.recoveryApproval) {
        if (viewModel.openRecoveryPin()) onNavigateToPin()
    }
    when (val approval = uiState.recoveryApproval) {
        is RecoveryApproval.Fee -> AppAlertDialog(
            title = stringResource(R.string.wallet__send_pending__retry_title),
            confirmText = stringResource(R.string.wallet__send_pending__retry_authorize),
            dismissText = stringResource(R.string.common__cancel),
            onConfirm = { viewModel.answerRecoveryApproval(true) },
            onDismiss = { viewModel.answerRecoveryApproval(false) },
            properties = DialogProperties(),
        ) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                RecoveryRecipient(approval.receipt.address, approval.receipt.amountSats.toLong())
                approval.receipt.insteadOfSats?.let { insteadOf ->
                    val amount = approval.receipt.amountSats.formatToModernDisplay()
                    val previous = insteadOf.formatToModernDisplay()
                    VerticalSpacer(16.dp)
                    BodyM(
                        stringResource(R.string.wallet__send_retry_smaller_amount)
                            .replace("{amount}", "$BITCOIN_SYMBOL $amount")
                            .replace("{previous}", "$BITCOIN_SYMBOL $previous"),
                        modifier = Modifier.testTag("RetryOtherAmount")
                    )
                }
                if (approval.receipt.isAmountUnchecked) {
                    VerticalSpacer(16.dp)
                    BodyM(
                        stringResource(R.string.wallet__send_amount_changed_title),
                        modifier = Modifier.testTag("RetryUncheckedAmount")
                    )
                }
                VerticalSpacer(16.dp)
                Caption13Up(stringResource(R.string.wallet__send_fee_and_speed), color = Colors.White64)
                VerticalSpacer(8.dp)
                BodySSB(
                    stringResource(R.string.wallet__send_fee_total)
                        .replace("{feeSats}", requireNotNull(approval.receipt.miningFeeSats).toString())
                )
                BodyM(
                    "${approval.receipt.feeRateSatsPerVByte} " + stringResource(R.string.common__sat_vbyte),
                    color = Colors.White64,
                )
            }
        }
        is RecoveryApproval.Release -> AppAlertDialog(
            title = stringResource(uiState.abandonTitle),
            text = stringResource(R.string.wallet__send_pending__abandon_release)
                .replace("{fee}", requireNotNull(approval.receipt.miningFeeSats).toString()),
            confirmText = stringResource(R.string.wallet__send_yes),
            dismissText = stringResource(R.string.common__cancel),
            onConfirm = { viewModel.answerRecoveryApproval(true) },
            onDismiss = { viewModel.answerRecoveryApproval(false) },
        )
        is RecoveryApproval.Warning -> AppAlertDialog(
            title = stringResource(R.string.common__are_you_sure),
            text = stringResource(approval.warning.message),
            confirmText = stringResource(R.string.wallet__send_yes),
            dismissText = stringResource(R.string.common__cancel),
            onConfirm = { viewModel.answerRecoveryApproval(true) },
            onDismiss = { viewModel.answerRecoveryApproval(false) },
        )
        RecoveryApproval.Biometrics -> BiometricsView(
            onSuccess = { viewModel.answerRecoveryApproval(true) },
            onFailure = { viewModel.useRecoveryPin() },
        )
        else -> Unit
    }
    if (showFeeApproval) {
        uiState.recoveryAttempt?.let { original ->
            RecoveryFeeDialog(
                original = original,
                canPayLess = original.isMaxAmount && !original.hasFixedAmount && !uiState.isSparkExitFunding,
                raisedFeeRate = uiState.raisedFeeRate,
                feeInput = feeInput,
                onFeeChange = { feeInput = it },
                onClose = { showFeeApproval = false },
            ) { rate ->
                showFeeApproval = false
                retryOriginal(rate) { receipt, warnings ->
                    viewModel.approveRecoveryFee(
                        receipt,
                        warnings,
                        isPinEnabled && pinForPayments,
                        isBiometricEnabled && isBiometrySupported && canUseBiometrics,
                    )
                }
            }
        }
    }
    content {
        feeInput = uiState.retryFeeRate?.toString().orEmpty()
        showFeeApproval = true
    }
}

@Composable
private fun RecoveryFeeDialog(
    original: OnchainSendAttempt,
    canPayLess: Boolean,
    raisedFeeRate: ULong?,
    feeInput: String,
    onFeeChange: (String) -> Unit,
    onClose: () -> Unit,
    onAuthorize: (ULong) -> Unit,
) {
    val feeRate = OnchainRecoveryFeeRate.parse(feeInput)
    val isInvalid = feeInput.isNotBlank() && feeRate == null
    AppAlertDialog(
        title = stringResource(R.string.wallet__send_pending__retry_title),
        confirmText = stringResource(R.string.common__continue),
        dismissText = stringResource(R.string.common__cancel),
        confirmEnabled = feeRate != null,
        onConfirm = { feeRate?.let(onAuthorize) },
        onDismiss = onClose,
        properties = DialogProperties(),
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            BodyM(
                stringResource(
                    if (canPayLess) {
                        R.string.wallet__send_pending__retry_description_max
                    } else {
                        R.string.wallet__send_pending__retry_description
                    }
                ),
                color = Colors.White64,
            )
            raisedFeeRate?.let {
                VerticalSpacer(8.dp)
                BodyM(
                    stringResource(R.string.wallet__send_retry_higher_fee).replace("{rate}", it.toString()),
                    color = Colors.White64,
                )
            }
            VerticalSpacer(16.dp)
            RecoveryRecipient(original.address, original.paidSats.toLong())
            VerticalSpacer(16.dp)
            Caption13Up(stringResource(R.string.wallet__send_fee_custom), color = Colors.White64)
            VerticalSpacer(8.dp)
            TextInput(
                value = feeInput,
                onValueChange = onFeeChange,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                suffix = { BodySSB(stringResource(R.string.common__sat_vbyte), color = Colors.White64) },
                isError = isInvalid,
                supportingText = {
                    if (isInvalid) BodyS(stringResource(R.string.wallet__send_pending__retry_invalid_fee))
                },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun RecoveryRecipient(address: String, amountSats: Long) {
    Caption13Up(stringResource(R.string.wallet__send_to), color = Colors.White64)
    VerticalSpacer(8.dp)
    SelectionContainer { BodySSB(address) }
    VerticalSpacer(16.dp)
    BalanceHeaderView(sats = amountSats, modifier = Modifier.fillMaxWidth())
}

@Composable
internal fun SendPendingContent(
    amount: Long,
    isOnchain: Boolean,
    activityId: String?,
    onClose: () -> Unit,
    onViewDetails: (String) -> Unit,
    modifier: Modifier = Modifier,
    txid: String? = null,
    refusalReason: String? = null,
    canRetry: Boolean = false,
    isRecovering: Boolean = false,
    recoveryError: String? = null,
    onRetry: () -> Unit = {},
    onViewEarlier: (() -> Unit)? = null,
    canAbandon: Boolean = false,
    @StringRes abandonTitle: Int = R.string.wallet__send_pending__abandon,
    isCancelWaiting: Boolean = false,
    isAbandoning: Boolean = false,
    onAbandon: () -> Unit = {},
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
    ) {
        SheetTopBar(stringResource(R.string.wallet__send_pending__nav_title))

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                VerticalSpacer(16.dp)
                BalanceHeaderView(sats = amount, modifier = Modifier.fillMaxWidth())
                recoveryError?.let {
                    VerticalSpacer(16.dp)
                    BodyM(it, color = Colors.White64)
                }

                VerticalSpacer(32.dp)
                BodyM(
                    stringResource(
                        when {
                            isCancelWaiting -> R.string.wallet__send_pending__cancel_waiting
                            isOnchain -> R.string.wallet__send_pending__onchain_description
                            else -> R.string.wallet__send_pending__description
                        },
                    ),
                    color = Colors.White64,
                    modifier = Modifier.testTag(if (isCancelWaiting) "CancelWaiting" else "PendingDescription"),
                )

                if (isOnchain) {
                    refusalReason?.let {
                        VerticalSpacer(16.dp)
                        BodyM(stringResource(R.string.wallet__send_pending__refusal, it), color = Colors.White64)
                    }
                    txid?.let {
                        VerticalSpacer(16.dp)
                        SelectionContainer {
                            BodyM(stringResource(R.string.wallet__send_pending__txid, it), color = Colors.White64)
                        }
                    }
                }

                VerticalSpacer(32.dp)
                HourglassAnimation(modifier = Modifier.align(Alignment.CenterHorizontally))
                VerticalSpacer(16.dp)
            }
            VerticalSpacer(16.dp)
            onViewEarlier?.let {
                SecondaryButton(
                    text = stringResource(R.string.wallet__send_dropped_prompt_view),
                    onClick = it,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ViewEarlierPayment")
                )
                VerticalSpacer(16.dp)
            }
            if (canRetry) {
                SecondaryButton(
                    text = stringResource(R.string.wallet__send_pending__retry_title),
                    enabled = !isRecovering && !isAbandoning,
                    onClick = onRetry,
                    modifier = Modifier.fillMaxWidth(),
                )
                VerticalSpacer(16.dp)
            }
            if (canAbandon) {
                SecondaryButton(
                    text = stringResource(abandonTitle),
                    enabled = !isAbandoning && !isRecovering,
                    onClick = onAbandon,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("AbandonExpiredOnchainPayment"),
                )
                if (isAbandoning) {
                    VerticalSpacer(8.dp)
                    BodyM(stringResource(R.string.wallet__send_pending__abandon_checking), color = Colors.White64)
                }
                VerticalSpacer(16.dp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                SecondaryButton(
                    text = stringResource(R.string.wallet__send_details),
                    enabled = activityId != null,
                    onClick = { activityId?.let(onViewDetails) },
                    modifier = Modifier.weight(1f),
                )
                PrimaryButton(
                    text = stringResource(R.string.common__close),
                    onClick = onClose,
                    modifier = Modifier.weight(1f),
                )
            }
            VerticalSpacer(16.dp)
        }
    }
}

@Composable
fun HourglassAnimation(modifier: Modifier = Modifier) {
    val infiniteTransition = rememberInfiniteTransition(label = "hourglass")
    val rotation by infiniteTransition.animateFloat(
        initialValue = -16f,
        targetValue = 16f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3000, easing = EaseInOut),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "hourglassRotation",
    )
    Image(
        painter = painterResource(R.drawable.hourglass),
        contentDescription = null,
        modifier = modifier
            .size(256.dp)
            .rotate(rotation),
    )
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            SendPendingContent(
                amount = 50_000L,
                isOnchain = false,
                activityId = null,
                onClose = {},
                onViewDetails = {},
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}
