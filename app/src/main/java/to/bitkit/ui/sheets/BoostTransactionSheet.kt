package to.bitkit.ui.sheets

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synonym.bitkitcore.Activity
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.BITCOIN_SYMBOL
import to.bitkit.models.formatToModernDisplay
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.BiometricsView
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheet
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.HorizontalSpacer
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SheetSize
import to.bitkit.ui.components.SwipeToConfirm
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.rememberMoneyText
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.wallets.send.SendPinCheckScreen
import to.bitkit.ui.settingsViewModel
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberBiometricAuthSupported
import to.bitkit.ui.utils.withAccent

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoostTransactionSheet(
    viewModel: BoostTransactionViewModel = hiltViewModel(),
    onSuccess: () -> Unit,
    onFailure: () -> Unit,
    onPending: () -> Unit,
    onMaxFee: () -> Unit,
    onMinFee: () -> Unit,
    onDismiss: () -> Unit,
    onViewPayment: (String) -> Unit,
    item: Activity.Onchain,
) {
    val haptic = LocalHapticFeedback.current

    val dispatchEffect by rememberUpdatedState<(BoostTransactionEffects) -> Unit> { event ->
        when (event) {
            BoostTransactionEffects.OnBoostFailed -> {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onFailure()
            }

            BoostTransactionEffects.OnBoostPending -> {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onPending()
            }

            BoostTransactionEffects.OnBoostSuccess -> {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onSuccess()
            }

            BoostTransactionEffects.OnMaxFee -> {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onMaxFee()
            }

            BoostTransactionEffects.OnMinFee -> {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onMinFee()
            }
        }
    }

    LaunchedEffect(viewModel, item.v1.walletId, item.v1.txId) {
        launch(start = CoroutineStart.UNDISPATCHED) {
            viewModel.boostTransactionEffect.collect { event ->
                if (viewModel.canDeliver(event, item)) dispatchEffect(event.effect)
            }
        }
        val origin = viewModel.setupActivity(item)
        try {
            awaitCancellation()
        } finally {
            viewModel.clearActivity(origin)
        }
    }

    val dismiss by rememberUpdatedState(onDismiss)
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    // The wallet changed: nothing was sent, and what is shown belongs to the wallet before
    LaunchedEffect(uiState.isObsolete) {
        if (!uiState.isObsolete) return@LaunchedEffect
        viewModel.clearActivity()
        dismiss()
    }

    BottomSheet(onDismissRequest = {
        viewModel.clearActivity()
        onDismiss()
    }) {
        if (uiState.isApprovalAsked) {
            RaiseApproval(onAnswer = viewModel::onApproval)
        } else {
            BoostTransactionContent(
                uiState = uiState,
                onClickEdit = viewModel::onClickEdit,
                onClickUseSuggestedFee = viewModel::onClickUseSuggestedFee,
                onChangeAmount = viewModel::onChangeAmount,
                onSwipe = viewModel::onConfirmBoost,
                onViewPayment = {
                    viewModel.clearActivity()
                    dismiss()
                    onViewPayment(it)
                },
            )
        }
    }
}

@Composable
private fun RaiseApproval(onAnswer: (Boolean) -> Unit) {
    val settings = settingsViewModel ?: return
    val isBiometricEnabled by settings.isBiometricEnabled.collectAsStateWithLifecycle()
    val canUseBiometrics = appViewModel?.canUseBiometrics?.collectAsStateWithLifecycle()?.value == true
    val isBiometrySupported = rememberBiometricAuthSupported()
    var isPinAsked by remember { mutableStateOf(false) }
    Box(modifier = Modifier.sheetHeight(SheetSize.LARGE)) {
        if (!isPinAsked && isBiometricEnabled && isBiometrySupported && canUseBiometrics) {
            BiometricsView(onSuccess = { onAnswer(true) }, onFailure = { isPinAsked = true })
        } else {
            SendPinCheckScreen(onBack = { onAnswer(false) }, onSuccess = { onAnswer(true) })
        }
    }
}

@Composable
fun BoostTransactionContent(
    uiState: BoostTransactionUiState,
    onClickEdit: () -> Unit,
    onClickUseSuggestedFee: () -> Unit,
    onChangeAmount: (Boolean) -> Unit,
    onSwipe: () -> Unit,
    modifier: Modifier = Modifier,
    onViewPayment: (String) -> Unit = {},
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = modifier
            .sheetHeight(if (uiState.isPaidOtherwise) SheetSize.MEDIUM else SheetSize.SMALL)
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag(BoostTransactionTestTags.BOOST_TRANSACTION_CONTENT)
    ) {
        SheetTopBar(
            titleText = stringResource(
                if (uiState.isRaise) R.string.wallet__raise_fee else R.string.wallet__boost_title
            ),
            modifier = Modifier.testTag(BoostTransactionTestTags.SHEET_TOP_BAR)
        )
        VerticalSpacer(16.dp)

        val bodyText = if (uiState.isDefaultMode) {
            R.string.wallet__boost_fee_recomended
        } else {
            R.string.wallet__boost_fee_custom
        }

        BodyS(
            text = when {
                uiState.publicationSlow -> stringResource(R.string.wallet__boost_pending_msg)
                else -> uiState.note ?: stringResource(bodyText)
            },
            color = Colors.White64,
            modifier = Modifier.testTag(BoostTransactionTestTags.DESCRIPTION_TEXT)
        )

        if (uiState.isPaidOtherwise) {
            VerticalSpacer(8.dp)
            BodyS(
                text = stringResource(R.string.wallet__raise_fee_paid_otherwise),
                color = Colors.Yellow,
                modifier = Modifier.testTag(BoostTransactionTestTags.PAID_OTHERWISE)
            )
        }

        uiState.blockingActivityId?.let { id ->
            VerticalSpacer(8.dp)
            SecondaryButton(
                text = stringResource(R.string.wallet__send_dropped_prompt_view),
                size = ButtonSize.Small,
                onClick = { onViewPayment(id) },
                modifier = Modifier.testTag(BoostTransactionTestTags.VIEW_PAYMENT)
            )
        }

        VerticalSpacer(24.dp)
        Column(
            modifier = Modifier.testTag(if (uiState.isRbf) "RBFBoost" else "CPFPBoost")
        ) {
            when {
                uiState.loading -> LoadingState()
                uiState.isDefaultMode -> DefaultModeContent(
                    uiState = uiState,
                    onClickEdit = onClickEdit,
                    onSwipe = onSwipe,
                )

                else -> CustomModeContent(
                    uiState = uiState,
                    onChangeAmount = onChangeAmount,
                    onClickUseSuggestedFee = onClickUseSuggestedFee,
                    onSwipe = onSwipe,
                )
            }
        }
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun LoadingState() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(32.dp)
    ) {
        CircularProgressIndicator(
            color = Colors.Yellow,
            modifier = Modifier
                .size(32.dp)
                .testTag(BoostTransactionTestTags.LOADING_INDICATOR)
        )
        FillHeight()
    }
}

@Composable
private fun DefaultModeContent(
    uiState: BoostTransactionUiState,
    onClickEdit: () -> Unit,
    onSwipe: () -> Unit,
) {
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickableAlpha(enabled = !uiState.feeLocked) { onClickEdit() }
                .testTag(BoostTransactionTestTags.EDIT_FEE_ROW)
        ) {
            Image(
                painter = painterResource(R.drawable.ic_timer_alt_yellow),
                contentDescription = null,
                modifier = Modifier
                    .size(24.dp)
                    .testTag(BoostTransactionTestTags.TIMER_ICON)
            )

            HorizontalSpacer(16.dp)

            Column(modifier = Modifier.weight(1f)) {
                BodyMSB(
                    text = stringResource(R.string.wallet__boost),
                    color = Colors.White,
                    modifier = Modifier.testTag(BoostTransactionTestTags.BOOST_TITLE)
                )
                BodySSB(
                    text = uiState.estimateTime,
                    color = Colors.White64,
                    modifier = Modifier.testTag(BoostTransactionTestTags.ESTIMATE_TIME)
                )
            }

            Column(
                horizontalAlignment = Alignment.End,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    BodyMSB(
                        text = rememberFeeText(uiState, color = Colors.White),
                        color = Colors.White,
                        modifier = Modifier.testTag(BoostTransactionTestTags.TOTAL_FEE_PRIMARY)
                    )

                    Icon(
                        painter = painterResource(R.drawable.ic_pencil_simple),
                        contentDescription = stringResource(R.string.common__edit),
                        modifier = Modifier
                            .size(16.dp)
                            .testTag(BoostTransactionTestTags.EDIT_FEE_ICON)
                    )
                }

                BodySSB(
                    text = rememberFeeText(uiState, color = Colors.White64, reversed = true),
                    color = Colors.White64,
                    modifier = Modifier.testTag(BoostTransactionTestTags.TOTAL_FEE_SECONDARY)
                )
                AddedFee(uiState)
            }
        }

        FillHeight(min = 16.dp)

        SwipeToConfirm(
            text = stringResource(if (uiState.feeLocked) R.string.common__retry else R.string.wallet__boost_swipe),
            color = Colors.Yellow,
            endIcon = R.drawable.ic_timer_alt_yellow,
            onConfirm = onSwipe,
            enabled = uiState.isFeeReady,
            loading = uiState.boosting,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(BoostTransactionTestTags.SWIPE_TO_CONFIRM)
        )
    }
}

@Composable
private fun CustomModeContent(
    uiState: BoostTransactionUiState,
    onChangeAmount: (Boolean) -> Unit,
    onClickUseSuggestedFee: () -> Unit,
    onSwipe: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.testTag(BoostTransactionTestTags.CUSTOM_MODE_CONTENT),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            QuantityButton(
                icon = painterResource(R.drawable.ic_minus),
                iconColor = Colors.Red,
                backgroundColor = Colors.Red16,
                enabled = uiState.decreaseEnabled && !uiState.feeLocked,
                onClick = { onChangeAmount(false) },
                contentDescription = stringResource(R.string.wallet__boost_decrease_fee),
                modifier = Modifier.testTag(BoostTransactionTestTags.DECREASE_FEE_BUTTON)
            )

            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                BodyMSB(
                    text = "$BITCOIN_SYMBOL ${uiState.feeRate}/vbyte",
                    color = Colors.White,
                    modifier = Modifier.testTag(BoostTransactionTestTags.FEE_RATE_TEXT)
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    BodySSB(
                        text = rememberFeeText(uiState, color = Colors.White64, reversed = true),
                        color = Colors.White64,
                        modifier = Modifier.testTag(BoostTransactionTestTags.TOTAL_FEE_SECONDARY)
                    )

                    BodySSB(
                        text = uiState.estimateTime,
                        color = Colors.White64,
                        modifier = Modifier.testTag(BoostTransactionTestTags.ESTIMATE_TIME)
                    )
                }
                AddedFee(uiState)
            }

            QuantityButton(
                icon = painterResource(R.drawable.ic_plus),
                iconColor = Colors.Green,
                backgroundColor = Colors.Green16,
                enabled = uiState.increaseEnabled && !uiState.feeLocked,
                onClick = { onChangeAmount(true) },
                contentDescription = stringResource(R.string.wallet__boost_increase_fee),
                modifier = Modifier.testTag(BoostTransactionTestTags.INCREASE_FEE_BUTTON)
            )
        }

        VerticalSpacer(16.dp)

        SecondaryButton(
            text = stringResource(R.string.wallet__boost_recomended_button),
            fullWidth = false,
            onClick = onClickUseSuggestedFee,
            enabled = !uiState.feeLocked,
            size = ButtonSize.Small,
            modifier = Modifier.testTag(BoostTransactionTestTags.USE_SUGGESTED_FEE_BUTTON)
        )

        FillHeight(min = 16.dp)

        SwipeToConfirm(
            text = stringResource(if (uiState.feeLocked) R.string.common__retry else R.string.wallet__boost_swipe),
            color = Colors.Yellow,
            endIcon = R.drawable.ic_timer_alt_yellow,
            onConfirm = onSwipe,
            enabled = uiState.isFeeReady,
            loading = uiState.boosting,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(BoostTransactionTestTags.SWIPE_TO_CONFIRM)
        )
    }
}

/** The fee of what was prepared, "…" until it is there, and nothing when the wallet refused to prepare it. */
@Composable
private fun rememberFeeText(
    uiState: BoostTransactionUiState,
    color: Color,
    reversed: Boolean = false,
): AnnotatedString {
    if (uiState.totalFeeSats == 0uL) return AnnotatedString(if (uiState.note == null) FEE_PENDING else "")
    return rememberMoneyText(sats = uiState.totalFeeSats.toLong(), reversed = reversed, showSymbol = true)
        ?.withAccent(defaultColor = color, accentColor = color)
        ?: AnnotatedString("")
}

@Composable
private fun AddedFee(uiState: BoostTransactionUiState) {
    val added = uiState.addedFeeSats ?: return
    BodySSB(
        text = stringResource(R.string.wallet__boost_fee_added)
            .replace("{amount}", "$BITCOIN_SYMBOL ${added.formatToModernDisplay()}"),
        color = Colors.White64,
        modifier = Modifier.testTag(BoostTransactionTestTags.ADDED_FEE)
    )
}

@Composable
fun QuantityButton(
    icon: Painter,
    iconColor: Color,
    backgroundColor: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current

    IconButton(
        onClick = {
            if (enabled) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
        },
        enabled = enabled,
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = backgroundColor,
            contentColor = iconColor,
            disabledContainerColor = Colors.Gray3,
            disabledContentColor = Colors.Gray1
        ),
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
    ) {
        Icon(
            painter = icon,
            contentDescription = contentDescription,
            tint = if (enabled) iconColor else Colors.Gray1,
            modifier = Modifier.size(16.dp),
        )
    }
}

private const val FEE_PENDING = "…"

object BoostTransactionTestTags {
    const val BOOST_TRANSACTION_CONTENT = "boost_transaction_content"
    const val SHEET_TOP_BAR = "sheet_top_bar"
    const val DESCRIPTION_TEXT = "description_text"
    const val LOADING_INDICATOR = "loading_indicator"
    const val CUSTOM_MODE_CONTENT = "custom_mode_content"
    const val EDIT_FEE_ROW = "CustomFeeButton"
    const val EDIT_FEE_ICON = "edit_fee_icon"
    const val TIMER_ICON = "timer_icon"
    const val BOOST_TITLE = "boost_title"
    const val ESTIMATE_TIME = "estimate_time"
    const val TOTAL_FEE_PRIMARY = "total_fee_primary"
    const val TOTAL_FEE_SECONDARY = "total_fee_secondary"
    const val ADDED_FEE = "added_fee"
    const val PAID_OTHERWISE = "paid_otherwise"
    const val VIEW_PAYMENT = "view_payment"
    const val SWIPE_TO_CONFIRM = "swipe_to_confirm"
    const val DECREASE_FEE_BUTTON = "Minus"
    const val INCREASE_FEE_BUTTON = "Plus"
    const val FEE_RATE_TEXT = "fee_rate_text"

    @Suppress("SpellCheckingInspection")
    const val USE_SUGGESTED_FEE_BUTTON = "RecommendedFeeButton"
}

@Preview(showSystemUi = true, name = "Default mode")
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            BoostTransactionContent(
                onClickEdit = {},
                onClickUseSuggestedFee = {},
                onChangeAmount = {},
                onSwipe = {},
                uiState = BoostTransactionUiState(
                    totalFeeSats = 4250UL,
                    estimateTime = "±10-20 minutes",
                    loading = false,
                    isDefaultMode = true,
                    feeRate = 4UL,
                    isFeeReady = true,
                    addedFeeSats = 1200UL,
                ),
            )
        }
    }
}

@Preview(showSystemUi = true, name = "Custom mode")
@Composable
private fun PreviewCustomMode() {
    AppThemeSurface {
        BottomSheetPreview {
            BoostTransactionContent(
                onClickEdit = {},
                onClickUseSuggestedFee = {},
                onChangeAmount = {},
                onSwipe = {},
                uiState = BoostTransactionUiState(
                    totalFeeSats = 4250UL,
                    estimateTime = "±10-20 minutes",
                    loading = false,
                    isDefaultMode = false,
                    feeRate = 4UL,
                    isFeeReady = true,
                    addedFeeSats = 1200UL,
                ),
            )
        }
    }
}

@Preview(showSystemUi = true, name = "Loading state")
@Composable
private fun PreviewLoading() {
    AppThemeSurface {
        BottomSheetPreview {
            BoostTransactionContent(
                onClickEdit = {},
                onClickUseSuggestedFee = {},
                onChangeAmount = {},
                onSwipe = {},
                uiState = BoostTransactionUiState(
                    totalFeeSats = 4250UL,
                    estimateTime = "±10-20 minutes",
                    loading = true,
                    isDefaultMode = false,
                    feeRate = 4UL,
                    isFeeReady = true,
                    addedFeeSats = 1200UL,
                ),
            )
        }
    }
}
