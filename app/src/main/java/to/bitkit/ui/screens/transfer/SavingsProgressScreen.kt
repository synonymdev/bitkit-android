package to.bitkit.ui.screens.transfer

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.screens.transfer.components.TransferAnimationView
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.phoneScreenWidth
import to.bitkit.ui.utils.removeAccentTags
import to.bitkit.ui.utils.withAccent
import to.bitkit.ui.utils.withAccentBoldBright
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.TransferViewModel
import to.bitkit.viewmodels.WalletViewModel

@Composable
fun SavingsProgressScreen(
    app: AppViewModel,
    transfer: TransferViewModel,
    wallet: WalletViewModel,
    onContinueClick: () -> Unit = {},
) {
    val resources = LocalResources.current
    var progressState by remember { mutableStateOf(SavingsProgressState.PROGRESS) }

    // Spark's withdrawal failed: its balance stayed in Spending, so the transfer is not reported as done.
    fun toastSparkFailure(movesChannels: Boolean) {
        app.toast(
            type = Toast.ToastType.ERROR,
            title = resources.getString(R.string.lightning__savings_spark_failed_toast),
            description = resources.getString(
                if (movesChannels) {
                    R.string.lightning__savings_spark_failed_channels
                } else {
                    R.string.lightning__savings_spark_failed
                }
            ),
        )
    }

    fun showSparkFailure(movesChannels: Boolean) {
        progressState = if (movesChannels) {
            SavingsProgressState.SPARK_FAILED_PARTIAL
        } else {
            SavingsProgressState.SPARK_FAILED
        }
    }

    // Effect to execute the transfer & update UI
    LaunchedEffect(Unit) {
        runChannelClose(
            transfer = transfer,
            wallet = wallet,
            onSuccess = {
                if (transfer.isSparkWithdrawFailed.value) {
                    showSparkFailure(movesChannels = transfer.hasChannelsToClose())
                } else {
                    progressState = SavingsProgressState.SUCCESS
                }
            },
            onInterrupted = {
                if (transfer.isSparkWithdrawFailed.value) toastSparkFailure(movesChannels = true)
                progressState = SavingsProgressState.INTERRUPTED
            },
            onGiveUp = { app.showSheet(Sheet.ForceTransfer) },
        )
    }

    SavingsProgressContent(
        progressState = progressState,
        onContinueClick = { onContinueClick() },
        modifier = Modifier.keepScreenOn(),
    )
}

/** Outer ring against the screen width, as iOS draws its 311 pt ring on a 402 pt screen. */
private const val RING_SCREEN_SHARE = 311f / 402f

/** Inner ring against the outer one, iOS's 207 of 311 pt. */
private const val INNER_RING_SHARE = 207f / 311f

/** The figure's square against the outer ring, iOS's 256 of 311 pt. */
private const val FIGURE_SHARE = 256f / 311f

/** Cooperatively close the selected channel(s), retrying on failure. */
private suspend fun runChannelClose(
    transfer: TransferViewModel,
    wallet: WalletViewModel,
    onSuccess: () -> Unit,
    onInterrupted: () -> Unit,
    onGiveUp: () -> Unit,
) {
    val closesChannels = transfer.hasChannelsToClose()
    val channelsFailedToCoopClose = transfer.closeConfirmedChannels()

    if (channelsFailedToCoopClose.isEmpty()) {
        wallet.refreshState()
        if (closesChannels) delay(5000)
        onSuccess()
        return
    }

    transfer.startCoopCloseRetries(
        channels = channelsFailedToCoopClose,
        onGiveUp = onGiveUp,
    )
    delay(2500)
    onInterrupted()
}

@Composable
internal fun SavingsProgressContent(
    progressState: SavingsProgressState,
    modifier: Modifier = Modifier,
    onContinueClick: () -> Unit = {},
) {
    val inProgress = progressState == SavingsProgressState.PROGRESS
    val isSparkFailed = progressState.isSparkFailed
    // Nothing leaves the screen while the transfer runs, so it can't be started a second time.
    BackHandler(enabled = inProgress) {}
    ScreenColumn(
        modifier = modifier.testTag(
            when (progressState) {
                SavingsProgressState.PROGRESS -> "TransferSettingUp"
                SavingsProgressState.SPARK_FAILED,
                SavingsProgressState.SPARK_FAILED_PARTIAL,
                -> "SavingsSparkFailed"

                else -> "TransferSuccess"
            }
        )
    ) {
        AppTopBar(
            titleText = when (progressState) {
                SavingsProgressState.PROGRESS,
                SavingsProgressState.SPARK_FAILED,
                SavingsProgressState.SPARK_FAILED_PARTIAL,
                -> stringResource(R.string.lightning__transfer__nav_title)

                SavingsProgressState.SUCCESS -> stringResource(R.string.lightning__transfer_success__nav_title)
                SavingsProgressState.INTERRUPTED -> stringResource(R.string.lightning__savings_interrupted__nav_title)
                    .removeAccentTags().replace("\n", " ")
            },
            onBackClick = null,
            actions = {
                if (!inProgress) DrawerNavIcon()
            },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            VerticalSpacer(12.dp)
            ProgressMessage(progressState = progressState)
            FillHeight()
            if (inProgress) {
                TransferAnimationView(
                    largeCircleRes = R.drawable.onchain_sync_large,
                    smallCircleRes = R.drawable.onchain_sync_small,
                    keepAssetRatios = true,
                    innerRingShare = INNER_RING_SHARE,
                    figureShare = FIGURE_SHARE,
                    maxSize = phoneScreenWidth() * RING_SCREEN_SHARE,
                )
            } else {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(top = 16.dp)
                ) {
                    Image(
                        painter = painterResource(
                            if (progressState == SavingsProgressState.SUCCESS) {
                                R.drawable.check
                            } else {
                                R.drawable.exclamation_mark
                            }
                        ),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(256.dp)
                    )
                }
            }

            FillHeight()

            if (!inProgress) {
                PrimaryButton(
                    text = stringResource(
                        when (progressState) {
                            SavingsProgressState.SUCCESS -> R.string.common__continue
                            else -> R.string.common__ok
                        }
                    ),
                    onClick = onContinueClick,
                    modifier = Modifier.testTag(
                        if (isSparkFailed) "SavingsSparkFailed-button" else "TransferSuccess-button"
                    ),
                )
            }
            VerticalSpacer(16.dp)
        }
    }
}

@Composable
private fun ProgressMessage(progressState: SavingsProgressState) {
    val (titleRes, textRes) = when (progressState) {
        SavingsProgressState.PROGRESS ->
            R.string.lightning__savings_progress__title to R.string.lightning__savings_progress__text

        SavingsProgressState.SUCCESS ->
            R.string.lightning__transfer_success__title_savings to R.string.lightning__transfer_success__text_savings

        SavingsProgressState.INTERRUPTED ->
            R.string.lightning__savings_interrupted__title to R.string.lightning__savings_interrupted__text

        SavingsProgressState.SPARK_FAILED ->
            R.string.lightning__savings_spark_failed__title to R.string.lightning__savings_spark_failed

        SavingsProgressState.SPARK_FAILED_PARTIAL ->
            R.string.lightning__savings_spark_failed__title to R.string.lightning__savings_spark_failed_channels
    }
    Display(text = stringResource(titleRes).withAccent())
    VerticalSpacer(8.dp)
    BodyM(
        text = stringResource(textRes).withAccentBoldBright(),
        color = Colors.White64,
    )
}

/** `SPARK_FAILED_PARTIAL`: Spark's balance did not move, while the selected channels still did. */
enum class SavingsProgressState {
    PROGRESS, SUCCESS, INTERRUPTED, SPARK_FAILED, SPARK_FAILED_PARTIAL;

    val isSparkFailed get() = this == SPARK_FAILED || this == SPARK_FAILED_PARTIAL
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewProgress() {
    AppThemeSurface {
        SavingsProgressContent(
            progressState = SavingsProgressState.PROGRESS,
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewSuccess() {
    AppThemeSurface {
        SavingsProgressContent(
            progressState = SavingsProgressState.SUCCESS,
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewInterrupted() {
    AppThemeSurface {
        SavingsProgressContent(
            progressState = SavingsProgressState.INTERRUPTED,
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewSparkFailed() {
    AppThemeSurface {
        SavingsProgressContent(
            progressState = SavingsProgressState.SPARK_FAILED_PARTIAL,
        )
    }
}
