package to.bitkit.ui.settings.lightning

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import to.bitkit.R
import to.bitkit.models.HealthState
import to.bitkit.ui.Routes
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.CaptionB
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.MoneyCaptionB
import to.bitkit.ui.components.MoneySSB
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SparkBalanceBar
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.navigateTo
import to.bitkit.ui.navigateToTransferFunding
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.util.shareZipFile
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent

@Composable
fun SpendingSettingsScreen(
    navController: NavController,
    viewModel: SpendingSettingsViewModel,
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.refreshObservedState()
    }

    Content(
        uiState = uiState,
        onBack = { navController.popBackStack() },
        onClickFund = { navController.navigateToTransferFunding() },
        onClickExportLogs = {
            viewModel.zipLogsForSharing { uri -> context.shareZipFile(uri) }
        },
        onClickSpark = { navController.navigateTo(Routes.SparkDetail) },
        onRetry = viewModel::onRetry,
        onRefresh = viewModel::onPullToRefresh,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Content(
    uiState: SpendingSettingsUiState,
    onBack: () -> Unit = {},
    onClickFund: () -> Unit = {},
    onClickExportLogs: () -> Unit = {},
    onClickSpark: () -> Unit = {},
    onRetry: () -> Unit = {},
    onRefresh: () -> Unit = {},
) {
    ScreenColumn(
        modifier = Modifier.testTag("SpendingSettings")
    ) {
        AppTopBar(
            titleText = stringResource(R.string.lightning__funding__nav_title),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )

        PullToRefreshBox(
            isRefreshing = uiState.isRefreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize()
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight)
                        .padding(horizontal = 16.dp)
                ) {
                    uiState.spendingSats?.let { SpendingBalance(sats = it) }
                    uiState.spark?.let {
                        SparkItem(spark = it, health = uiState.sparkHealth, onClick = onClickSpark)
                    }
                    when (uiState.status) {
                        SpendingStatus.CONNECTING -> Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        ) {
                            GradientCircularProgressIndicator(
                                modifier = Modifier
                                    .size(32.dp)
                                    .testTag("SpendingConnecting")
                            )
                        }

                        SpendingStatus.UNREACHABLE -> {
                            SparkUnreachable()
                            FillHeight()
                        }

                        SpendingStatus.LISTED -> FillHeight()
                        SpendingStatus.EMPTY -> EmptyStateContent(modifier = Modifier.weight(1f))
                    }
                    VerticalSpacer(16.dp)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        SecondaryButton(
                            text = stringResource(R.string.lightning__conn_button_export_logs),
                            onClick = onClickExportLogs,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("export_logs_button")
                        )
                        if (uiState.status == SpendingStatus.EMPTY) {
                            PrimaryButton(
                                text = stringResource(R.string.lightning__conn_onboarding_button),
                                onClick = onClickFund,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("add_connection_button")
                            )
                        } else if (uiState.isSparkUnreachable) {
                            PrimaryButton(
                                text = stringResource(R.string.common__retry),
                                onClick = onRetry,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("SpendingSettingsRetry")
                            )
                        }
                    }
                    VerticalSpacer(16.dp)
                }
            }
        }
    }
}

@Composable
private fun SpendingBalance(sats: ULong) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp)
            .testTag("SpendingSettingsBalance")
    ) {
        Caption13Up(text = stringResource(R.string.lightning__spending_label), color = Colors.White64)
        VerticalSpacer(8.dp)
        MoneySSB(sats = sats.toLong(), showSymbol = true)
    }
    HorizontalDivider()
}

/** Worded as Spark's row on App Status. */
@Composable
private fun SparkUnreachable() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp)
            .testTag("SpendingSettingsUnreachable")
    ) {
        BodyMSB(text = stringResource(R.string.settings__status__spark__title))
        BodyM(text = stringResource(R.string.settings__status__spark__error), color = Colors.Red)
    }
}

@Composable
internal fun SparkItem(
    spark: SparkUi,
    health: HealthState?,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickableAlpha { onClick() }
            .testTag("SparkConnection")
    ) {
        VerticalSpacer(16.dp)
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            BodyMSB(
                text = stringResource(R.string.lightning__spark_provider_value),
                modifier = Modifier.weight(1f)
            )
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                tint = Colors.White64,
                modifier = Modifier.size(24.dp)
            )
        }
        VerticalSpacer(8.dp)
        when {
            spark.balanceSats != null -> SparkBalanceBar(
                balanceSats = spark.balanceSats.toLong(),
                isReceiving = spark.isReceiving,
            )

            health == null -> BodyM(
                text = stringResource(R.string.wallet__payment_request_status_unavailable),
                color = Colors.White64,
            )

            health == HealthState.ERROR ->
                BodyM(text = stringResource(R.string.settings__status__spark__error), color = Colors.Red)

            else -> BodyM(text = stringResource(R.string.settings__status__spark__pending), color = Colors.Yellow)
        }
        VerticalSpacer(16.dp)
        HorizontalDivider()
    }
}

@Composable
internal fun SparkTransactionRow(
    title: String,
    txid: String,
    amountSats: ULong,
    onOpenTx: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
            .clickableAlpha { onOpenTx(txid) }
    ) {
        Column(modifier = Modifier.weight(1f)) {
            CaptionB(text = title)
            CaptionB(
                text = txid,
                color = Colors.White64,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
        MoneyCaptionB(
            sats = amountSats.toLong(),
            symbol = true,
            modifier = Modifier.padding(start = 16.dp)
        )
    }
}

@Composable
private fun EmptyStateContent(modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            Image(
                painter = painterResource(R.drawable.lightning),
                contentDescription = null,
                modifier = Modifier.size(256.dp)
            )
        }

        Display(
            text = stringResource(R.string.lightning__conn_onboarding_title)
                .withAccent(accentColor = Colors.Purple),
        )

        VerticalSpacer(8.dp)

        BodyM(
            text = stringResource(R.string.lightning__conn_onboarding_text),
            color = Colors.White64,
        )

        VerticalSpacer(32.dp)
    }
}

@Preview
@Composable
private fun Preview() {
    AppThemeSurface {
        Content(
            uiState = SpendingSettingsUiState(
                status = SpendingStatus.LISTED,
                spark = SparkUi(balanceSats = 580_000uL, isReceiving = true),
            )
        )
    }
}

@Preview
@Composable
private fun PreviewEmpty() {
    AppThemeSurface {
        Content(uiState = SpendingSettingsUiState(status = SpendingStatus.EMPTY))
    }
}

@Preview
@Composable
private fun PreviewConnecting() {
    AppThemeSurface {
        Content(uiState = SpendingSettingsUiState())
    }
}

@Preview
@Composable
private fun PreviewUnreachable() {
    AppThemeSurface {
        Content(
            uiState = SpendingSettingsUiState(
                status = SpendingStatus.UNREACHABLE,
                isSparkUnreachable = true,
                spendingSats = 50_000uL,
            )
        )
    }
}
