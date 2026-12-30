package to.bitkit.ui.screens.wallets

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.synonym.bitkitcore.Activity
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import to.bitkit.R
import to.bitkit.models.ActivityBannerType
import to.bitkit.models.BalanceState
import to.bitkit.ui.LocalBalances
import to.bitkit.ui.components.ActivityBanner
import to.bitkit.ui.components.BalanceHeaderView
import to.bitkit.ui.components.EmptyStateView
import to.bitkit.ui.components.IncomingTransfer
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.StatusBarSpacer
import to.bitkit.ui.components.TabBar
import to.bitkit.ui.components.TopBarSpacer
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.screens.wallets.activity.components.activityListGroupedItems
import to.bitkit.ui.screens.wallets.activity.utils.previewOnchainActivityItems
import to.bitkit.ui.shared.util.blockPointerInputPassthrough
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.theme.TopBarGradient
import to.bitkit.ui.utils.withAccent

@Composable
fun SavingsWalletScreen(
    onchainActivities: ImmutableList<Activity>,
    onAllActivityButtonClick: () -> Unit,
    onEmptyActivityRowClick: () -> Unit,
    onActivityItemClick: (Activity) -> Unit,
    onTransferToSpendingClick: () -> Unit,
    onBackClick: () -> Unit,
    forceCloseRemainingDuration: String? = null,
    balances: BalanceState = LocalBalances.current,
) {
    val showEmptyState by remember(balances.totalOnchainSats, onchainActivities.size) {
        val hasFunds = balances.totalOnchainSats > 0uL
        val hasActivity = onchainActivities.isNotEmpty()
        mutableStateOf(!hasFunds && !hasActivity)
    }
    val canTransfer by remember(balances.totalOnchainSats) {
        mutableStateOf(balances.totalOnchainSats > 0uL)
    }

    val hazeState = rememberHazeState()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .blockPointerInputPassthrough()
    ) {
        // Background layer: hazeSource must be a sibling of hazeEffect, not a parent.
        // Haze can't blur an ancestor — source and effect must be at the same level.
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(Colors.Black)
                .hazeSource(hazeState)
        ) {
            Image(
                painter = painterResource(id = R.drawable.piggybank),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 0.dp)
                    .offset(x = (160).dp)
                    .size(360.dp)
                    .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Vertical))
            )
        }

        AppTopBar(
            titleText = stringResource(R.string.wallet__savings__title),
            icon = R.drawable.ic_btc_circle,
            onBackClick = onBackClick,
            actions = {
                DrawerNavIcon()
            },
            modifier = Modifier
                .hazeEffect(state = hazeState) {
                    mask = TopBarGradient
                }
                .background(TopBarGradient)
                .zIndex(1f)
                .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Vertical))
        )

        if (showEmptyState) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                Column(
                    verticalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                    ) {
                        SavingsWalletHeader(
                            balances = balances,
                            forceCloseRemainingDuration = forceCloseRemainingDuration,
                        )
                    }

                    EmptyStateView(
                        text = stringResource(R.string.wallet__savings__onboarding).withAccent(),
                        modifier = Modifier
                            .padding(top = 24.dp)
                            .navigationBarsPadding()
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp)
            ) {
                item {
                    SavingsWalletHeader(
                        balances = balances,
                        forceCloseRemainingDuration = forceCloseRemainingDuration,
                    )
                }

                item { VerticalSpacer(32.dp) }

                if (canTransfer) {
                    item {
                        SecondaryButton(
                            onClick = onTransferToSpendingClick,
                            text = stringResource(R.string.wallet__transfer_to_spending),
                            icon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_transfer),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            hazeState = hazeState,
                            modifier = Modifier.testTag("TransferToSpending")
                        )
                    }
                    item { VerticalSpacer(32.dp) }
                }

                activityListGroupedItems(
                    items = onchainActivities,
                    onActivityItemClick = onActivityItemClick,
                    onEmptyActivityRowClick = onEmptyActivityRowClick,
                    showFooter = true,
                    onAllActivityButtonClick = onAllActivityButtonClick,
                )
            }
        }
    }
}

@Composable
private fun SavingsWalletHeader(
    balances: BalanceState,
    forceCloseRemainingDuration: String?,
) {
    StatusBarSpacer()
    TopBarSpacer()
    BalanceHeaderView(
        sats = balances.totalOnchainSats.toLong(),
        testTag = "TotalBalance",
        modifier = Modifier
            .fillMaxWidth()
            .testTag("TotalBalance")
    )

    if (balances.balanceInTransferToSavings > 0u) {
        IncomingTransfer(
            amount = balances.balanceInTransferToSavings,
            remainingDuration = forceCloseRemainingDuration,
            modifier = Modifier.padding(vertical = 8.dp)
        )
    } else if (balances.showsPendingChannelReturn) {
        val banner = ActivityBannerType.SAVINGS
        ActivityBanner(
            gradientColor = banner.color,
            title = stringResource(banner.title),
            icon = banner.icon,
            modifier = Modifier.padding(vertical = 8.dp)
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        Box {
            SavingsWalletScreen(
                onchainActivities = previewOnchainActivityItems(),
                onAllActivityButtonClick = {},
                onActivityItemClick = {},
                onEmptyActivityRowClick = {},
                onTransferToSpendingClick = {},
                onBackClick = {},
                balances = BalanceState(totalOnchainSats = 50_000u),
            )
            TabBar()
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewTransfer() {
    AppThemeSurface {
        Box {
            SavingsWalletScreen(
                onchainActivities = previewOnchainActivityItems(),
                onAllActivityButtonClick = {},
                onActivityItemClick = {},
                onEmptyActivityRowClick = {},
                onTransferToSpendingClick = {},
                onBackClick = {},
                balances = BalanceState(
                    totalOnchainSats = 50_000u,
                    balanceInTransferToSavings = 25_000u,
                ),
            )
            TabBar()
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewNoActivity() {
    AppThemeSurface {
        Box {
            SavingsWalletScreen(
                onchainActivities = persistentListOf(),
                onAllActivityButtonClick = {},
                onActivityItemClick = {},
                onEmptyActivityRowClick = {},
                onTransferToSpendingClick = {},
                onBackClick = {},
                balances = BalanceState(totalOnchainSats = 50_000u),
            )
            TabBar()
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewEmpty() {
    AppThemeSurface {
        Box {
            SavingsWalletScreen(
                onchainActivities = persistentListOf(),
                onAllActivityButtonClick = {},
                onActivityItemClick = {},
                onEmptyActivityRowClick = {},
                onTransferToSpendingClick = {},
                onBackClick = {},
            )
            TabBar()
        }
    }
}
