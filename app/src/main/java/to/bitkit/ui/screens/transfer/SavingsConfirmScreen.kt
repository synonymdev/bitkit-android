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
import to.bitkit.ext.amountOnClose
import to.bitkit.ext.filterOpen
import to.bitkit.models.safe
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

    val lightningState by wallet.lightningState.collectAsStateWithLifecycle()
    val openChannels = lightningState.channels.filterOpen()

    val sparkState by wallet.sparkState.collectAsStateWithLifecycle()
    val sparkSats = sparkState.spendingSats

    val isSparkTooSmall by transfer.isSparkWithdrawTooSmall.collectAsStateWithLifecycle()
    // A Spark balance too small to move is left out, so the channels still move.
    val pricesSpark = sparkSats > 0uL
    val withdrawsSpark = pricesSpark && !isSparkTooSmall
    val isOnlySparkTooSmall = pricesSpark && isSparkTooSmall && openChannels.isEmpty()

    val sparkFeeSats by transfer.sparkWithdrawFeeSats.collectAsStateWithLifecycle()
    val isSparkFeePricing by transfer.isSparkFeePricing.collectAsStateWithLifecycle()
    val isSparkFeeFailed by transfer.isSparkFeeFailed.collectAsStateWithLifecycle()

    // Until Spark is priced its balance can't move, but the channels still can, so the transfer drops to them alone.
    val isSparkQuoteFailed = withdrawsSpark && isSparkFeeFailed && !isSparkFeePricing && openChannels.isNotEmpty()

    val channelsAmount = openChannels.sumOf { it.amountOnClose }
    val sparkAmount = sparkSatsToMove(sparkSats, sparkFeeSats, isSparkTooSmall, hasChannels = openChannels.isNotEmpty())

    // Pull the latest node balances so a just-received payment is reflected in the amounts below.
    LaunchedEffect(Unit) {
        wallet.refreshBalances()
    }

    LaunchedEffect(pricesSpark, sparkSats) {
        if (pricesSpark) transfer.loadSparkWithdrawFee(sparkSats)
    }

    Box {
        SavingsConfirmContent(
            channelsAmount = channelsAmount,
            sparkAmount = sparkAmount,
            sparkFeeSats = sparkFeeSats.takeIf { withdrawsSpark },
            // Spark's part moves only at the fee shown, so nothing is confirmed before it is priced.
            isSparkFeePricing = sparkAmount > 0uL && isSparkFeePricing,
            isSparkUnpriced = sparkAmount > 0uL && sparkFeeSats == null || isOnlySparkTooSmall,
            isSparkQuoteFailed = isSparkQuoteFailed,
            isSparkStaying = pricesSpark && sparkAmount == 0uL && openChannels.isNotEmpty(),
            isSparkPending = withdrawsSpark && !isSparkQuoteFailed,
            isNothingToMove = openChannels.isEmpty() && !withdrawsSpark,
            isSparkTooSmall = isOnlySparkTooSmall,
            onBackClick = onBackClick,
            onAmountClick = { currency.switchUnit() },
            onSparkFeeRetry = { transfer.loadSparkWithdrawFee(sparkSats) },
            onSwipeConfirm = { shownSparkSats, shownFeeSats ->
                // Moves only what the swipe was made on: Spark's part goes only when the amount included it.
                transfer.confirmSavingsSwipe(openChannels, shownSparkSats > 0uL, shownSparkSats, shownFeeSats)
                    .also { if (it) onConfirm() }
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

/** Spark's part of the transfer: none while its fee is not priced and channels can move without it. */
internal fun sparkSatsToMove(
    sparkSats: ULong,
    sparkFeeSats: ULong?,
    isSparkTooSmall: Boolean,
    hasChannels: Boolean,
): ULong = if (isSparkTooSmall || sparkFeeSats == null && hasChannels) 0uL else sparkSats

@Composable
internal fun SavingsConfirmContent(
    channelsAmount: ULong,
    sparkAmount: ULong,
    sparkFeeSats: ULong?,
    isSparkFeePricing: Boolean,
    isSparkUnpriced: Boolean,
    isSparkQuoteFailed: Boolean = false,
    isSparkStaying: Boolean = false,
    isSparkPending: Boolean = false,
    isNothingToMove: Boolean = false,
    isSparkTooSmall: Boolean,
    onBackClick: () -> Unit = {},
    onAmountClick: () -> Unit = {},
    onSparkFeeRetry: () -> Unit = {},
    onSwipeConfirm: (shownSparkSats: ULong, shownFeeSats: ULong?) -> Boolean = { _, _ -> true },
) {
    val scope = rememberCoroutineScope()
    val headlineAmount = channelsAmount.safe() + sparkAmount.safe()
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
                    MoneyDisplay(sats = headlineAmount.toLong(), onClick = onAmountClick)

                    if (sparkFeeSats != null || isSparkFeePricing) {
                        VerticalSpacer(16.dp)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            modifier = Modifier.height(IntrinsicSize.Min),
                        ) {
                            FeeInfo(
                                label = stringResource(R.string.lightning__savings_confirm__spark_fee),
                                amount = (sparkFeeSats ?: 0uL).toLong(),
                                isLoading = isSparkFeePricing,
                            )
                        }
                    }

                    if (isSparkUnpriced && !isSparkFeePricing) {
                        VerticalSpacer(16.dp)
                        if (isSparkTooSmall) {
                            BodyM(
                                text = stringResource(R.string.lightning__savings_confirm__amount_too_low),
                                color = Colors.Red,
                            )
                        } else {
                            SparkFeeError(onRetry = onSparkFeeRetry)
                        }
                    }

                    if (isSparkQuoteFailed) {
                        VerticalSpacer(16.dp)
                        SparkFeeError(onRetry = onSparkFeeRetry)
                    }

                    if (isSparkStaying) {
                        VerticalSpacer(16.dp)
                        BodyM(
                            text = stringResource(
                                if (isSparkPending) {
                                    R.string.lightning__savings_confirm__spark_pending
                                } else {
                                    R.string.lightning__savings_spark_failed
                                }
                            ),
                            color = Colors.White64,
                            modifier = Modifier.testTag("SavingsSparkStays"),
                        )
                    }

                    FillHeight()
                }
            }

            var isLoading by remember { mutableStateOf(false) }
            // Read at swipe time, as the swipe's gesture keeps the lambda from the composition it started in.
            val shownSpark by rememberUpdatedState(sparkAmount to sparkFeeSats)
            val commitSwipe by rememberUpdatedState(onSwipeConfirm)
            // A swipe under way when Spark joins or leaves the transfer starts over, so it approves what is shown.
            key(sparkAmount > 0uL) {
                SwipeToConfirm(
                    text = stringResource(R.string.lightning__transfer__swipe),
                    loading = isLoading || isSparkFeePricing,
                    enabled = !isSparkUnpriced && !isNothingToMove,
                    confirmed = isLoading,
                    color = Colors.Brand,
                    onConfirm = {
                        val (shownSparkSats, shownFeeSats) = shownSpark
                        scope.launch {
                            isLoading = true
                            delay(300)
                            // Spark changed since the swipe began: reset the swipe so the new fee is approved first.
                            if (!commitSwipe(shownSparkSats, shownFeeSats)) isLoading = false
                        }
                    }
                )
            }
            VerticalSpacer(16.dp)
        }
    }
}

/** Spark's withdrawal fee could not be priced, so Spark's part can't move until it is retried here. */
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
            channelsAmount = 50_123u,
            sparkAmount = 12_000u,
            sparkFeeSats = 1_470u,
            isSparkFeePricing = false,
            isSparkUnpriced = false,
            isSparkTooSmall = false,
        )
    }
}
