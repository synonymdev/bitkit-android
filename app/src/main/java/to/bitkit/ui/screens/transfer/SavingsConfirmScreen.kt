package to.bitkit.ui.screens.transfer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.ConnectionIssuesView
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FeeInfo
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.MoneyDisplay
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SwipeToConfirm
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.currencyViewModel
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.transferViewModel
import to.bitkit.ui.utils.withAccent
import to.bitkit.ui.walletViewModel

@Composable
fun SavingsConfirmScreen(
    isOffline: Boolean,
    onConfirm: () -> Unit,
    onBackClick: () -> Unit,
) {
    val currency = currencyViewModel ?: return
    val transfer = transferViewModel ?: return
    val wallet = walletViewModel ?: return

    val sparkState by wallet.sparkState.collectAsStateWithLifecycle()
    val sparkSats = sparkState.spendingSats

    val isSparkTooSmall by transfer.isSparkWithdrawTooSmall.collectAsStateWithLifecycle()
    val pricesSpark = sparkSats > 0uL

    val sparkFeeSats by transfer.sparkWithdrawFeeSats.collectAsStateWithLifecycle()
    val isSparkFeePricing by transfer.isSparkFeePricing.collectAsStateWithLifecycle()

    val uiState = savingsConfirmUiState(
        sparkSats = sparkSats,
        sparkFeeSats = sparkFeeSats,
        isSparkTooSmall = isSparkTooSmall,
        isPricing = isSparkFeePricing,
    )

    // Pull the latest balances so a just-received payment is reflected in the amounts below.
    LaunchedEffect(Unit) {
        wallet.refreshBalances()
    }

    LaunchedEffect(pricesSpark, sparkSats) {
        if (pricesSpark) transfer.loadSparkWithdrawFee(sparkSats)
    }

    Box {
        SavingsConfirmContent(
            uiState = uiState,
            onBackClick = onBackClick,
            onAmountClick = { currency.switchUnit() },
            onSparkFeeRetry = { transfer.loadSparkWithdrawFee(sparkSats) },
            onSwipeConfirm = { shownSparkSats, shownFeeSats ->
                transfer.confirmSavingsSwipe(shownSparkSats, shownFeeSats).also { if (it) onConfirm() }
            },
        )
        AnimatedVisibility(
            visible = isOffline,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            ConnectionIssuesView(
                titleText = stringResource(R.string.lightning__transfer__nav_title),
                modifier = Modifier.statusBarsPadding()
            )
        }
    }
}

/** One moment of the confirm screen, kept as it was once its swipe is accepted. */
@Immutable
internal data class SavingsConfirmUiState(
    val sparkAmount: ULong = 0uL,
    val sparkFeeSats: ULong? = null,
    /** Spark's balance moves only at the fee shown, so the transfer waits for the price. */
    val isSparkFeePricing: Boolean = false,
    val isSparkUnpriced: Boolean = false,
    val isNothingToMove: Boolean = false,
    val isSparkTooSmall: Boolean = false,
)

internal fun savingsConfirmUiState(
    sparkSats: ULong,
    sparkFeeSats: ULong?,
    isSparkTooSmall: Boolean,
    isPricing: Boolean,
): SavingsConfirmUiState {
    val withdrawsSpark = sparkSats > 0uL && !isSparkTooSmall
    val sparkAmount = if (withdrawsSpark) sparkSats else 0uL
    val isTooSmall = sparkSats > 0uL && isSparkTooSmall
    return SavingsConfirmUiState(
        sparkAmount = sparkAmount,
        sparkFeeSats = sparkFeeSats.takeIf { withdrawsSpark },
        isSparkFeePricing = withdrawsSpark && isPricing,
        isSparkUnpriced = withdrawsSpark && sparkFeeSats == null || isTooSmall,
        isNothingToMove = !withdrawsSpark,
        isSparkTooSmall = isTooSmall,
    )
}

@Composable
internal fun SavingsConfirmContent(
    uiState: SavingsConfirmUiState,
    onBackClick: () -> Unit = {},
    onAmountClick: () -> Unit = {},
    onSparkFeeRetry: () -> Unit = {},
    onSwipeConfirm: (shownSparkSats: ULong, shownFeeSats: ULong?) -> Boolean = { _, _ -> true },
) {
    val scope = rememberCoroutineScope()
    // What was shown when the swipe was accepted, so a quote that lands before progress opens changes nothing.
    var acceptedState by remember { mutableStateOf<SavingsConfirmUiState?>(null) }
    val shownState = acceptedState ?: uiState
    ScreenColumn {
        AppTopBar(
            titleText = stringResource(R.string.lightning__transfer__nav_title),
            onBackClick = onBackClick,
            actions = { DrawerNavIcon() },
        )
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .fillMaxSize()
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight)
                ) {
                    VerticalSpacer(32.dp)
                    Display(text = stringResource(R.string.lightning__transfer__confirm).withAccent())
                    VerticalSpacer(32.dp)

                    Caption13Up(
                        text = stringResource(R.string.lightning__savings_confirm__label),
                        color = Colors.White64,
                    )
                    VerticalSpacer(16.dp)
                    MoneyDisplay(sats = shownState.sparkAmount.toLong(), onClick = onAmountClick)

                    if (shownState.sparkFeeSats != null || shownState.isSparkFeePricing) {
                        VerticalSpacer(16.dp)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.height(IntrinsicSize.Min),
                        ) {
                            FeeInfo(
                                label = stringResource(R.string.lightning__savings_confirm__spark_fee),
                                amount = (shownState.sparkFeeSats ?: 0uL).toLong(),
                                isLoading = shownState.isSparkFeePricing,
                            )
                        }
                    }

                    if (shownState.isSparkUnpriced && !shownState.isSparkFeePricing) {
                        VerticalSpacer(16.dp)
                        if (shownState.isSparkTooSmall) {
                            BodyM(
                                text = stringResource(R.string.lightning__savings_confirm__amount_too_low),
                                color = Colors.Red,
                            )
                        } else {
                            SparkFeeError(onRetry = onSparkFeeRetry)
                        }
                    }

                    FillHeight()
                }
            }

            val isLoading = acceptedState != null
            // Read at swipe time, as the swipe's gesture keeps the lambda from the composition it started in.
            val swipedState by rememberUpdatedState(shownState)
            val commitSwipe by rememberUpdatedState(onSwipeConfirm)
            // A swipe under way when the amount or the fee changes starts over, so it approves what is shown.
            key(shownState.sparkAmount, shownState.sparkFeeSats) {
                SwipeToConfirm(
                    text = stringResource(R.string.lightning__transfer__swipe),
                    loading = isLoading || shownState.isSparkFeePricing,
                    enabled = !shownState.isSparkUnpriced && !shownState.isNothingToMove,
                    confirmed = isLoading,
                    color = Colors.Brand,
                    onConfirm = {
                        val accepted = swipedState
                        scope.launch {
                            acceptedState = accepted
                            delay(300)
                            // Spark changed since the swipe began: reset the swipe so the new fee is approved first.
                            if (!commitSwipe(accepted.sparkAmount, accepted.sparkFeeSats)) acceptedState = null
                        }
                    }
                )
            }
            VerticalSpacer(16.dp)
        }
    }
}

/** Spark's withdrawal fee could not be priced, so its balance can't move until it is retried here. */
@Composable
private fun SparkFeeError(onRetry: () -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        BodyM(
            text = stringResource(R.string.lightning__spending_confirm__error_quote),
            color = Colors.Red,
            modifier = Modifier.weight(1f),
        )
        PrimaryButton(
            text = stringResource(R.string.common__retry),
            size = ButtonSize.Small,
            fullWidth = false,
            onClick = onRetry,
            modifier = Modifier.testTag("SavingsSparkFeeRetry"),
        )
    }
}

@Preview(showSystemUi = true, showBackground = true)
@Composable
private fun SavingsConfirmScreenPreview() {
    AppThemeSurface {
        SavingsConfirmContent(
            uiState = SavingsConfirmUiState(
                sparkAmount = 12_000u,
                sparkFeeSats = 1_470u,
            ),
        )
    }
}
