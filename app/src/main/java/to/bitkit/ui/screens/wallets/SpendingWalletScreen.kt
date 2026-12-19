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
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import org.lightningdevkit.ldknode.ChannelDetails
import to.bitkit.R
import to.bitkit.ext.createChannelDetails
import to.bitkit.models.BalanceState
import to.bitkit.ui.LocalBalances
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
import to.bitkit.ui.screens.wallets.activity.components.rememberActivityContacts
import to.bitkit.ui.screens.wallets.activity.utils.previewLightningActivityItems
import to.bitkit.ui.shared.util.blockPointerInputPassthrough
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.theme.TopBarGradient
import to.bitkit.ui.utils.withAccent

@Composable
fun SpendingWalletScreen(
    channels: ImmutableList<ChannelDetails>,
    lightningActivities: ImmutableList<Activity>,
    onAllActivityButtonClick: () -> Unit,
    onActivityItemClick: (Activity) -> Unit,
    onEmptyActivityRowClick: () -> Unit,
    onTransferToSavingsClick: () -> Unit,
    onTransferFromSavingsClick: () -> Unit,
    onBackClick: () -> Unit,
    balances: BalanceState = LocalBalances.current,
    hasSparkBalance: Boolean = false,
) {
    val showEmptyState by remember(balances.totalLightningSats, lightningActivities.size) {
        val hasLnFunds = balances.totalLightningSats == 0uL
        val hasActivity = lightningActivities.isNotEmpty()
        mutableStateOf(hasLnFunds && !hasActivity)
    }
    val canTransfer by remember(balances.totalLightningSats, channels.size, hasSparkBalance) {
        val hasLnBalance = balances.totalLightningSats > 0uL
        val hasChannels = channels.isNotEmpty()
        mutableStateOf(hasLnBalance && (hasChannels || hasSparkBalance))
    }
    val canTransferFromSavings by remember(showEmptyState, balances.totalOnchainSats) {
        mutableStateOf(showEmptyState && balances.totalOnchainSats > 0uL)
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
                painter = painterResource(id = R.drawable.coin_stack_x_2),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (155).dp)
                    .size(330.dp)
                    .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Vertical))
            )
        }

        AppTopBar(
            titleText = stringResource(R.string.wallet__spending__title),
            icon = R.drawable.ic_ln_circle,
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
                        SpendingWalletHeader(
                            balances = balances,
                            canTransferFromSavings = canTransferFromSavings,
                            hazeState = hazeState,
                            onTransferFromSavingsClick = onTransferFromSavingsClick,
                        )
                    }

                    EmptyStateView(
                        text = stringResource(R.string.wallet__spending__onboarding)
                            .withAccent(accentColor = Colors.Purple),
                        modifier = Modifier
                            .padding(top = 24.dp)
                            .navigationBarsPadding()
                    )
                }
            }
        } else {
            val contacts by rememberActivityContacts()
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp)
            ) {
                item {
                    SpendingWalletHeader(
                        balances = balances,
                        canTransferFromSavings = false,
                        hazeState = hazeState,
                        onTransferFromSavingsClick = onTransferFromSavingsClick,
                    )
                }

                item { VerticalSpacer(32.dp) }

                if (canTransfer) {
                    item {
                        SecondaryButton(
                            onClick = onTransferToSavingsClick,
                            text = stringResource(R.string.wallet__transfer_to_savings),
                            icon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_transfer),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            hazeState = hazeState,
                            modifier = Modifier.testTag("TransferToSavings")
                        )
                    }
                    item { VerticalSpacer(32.dp) }
                }

                activityListGroupedItems(
                    items = lightningActivities,
                    onActivityItemClick = onActivityItemClick,
                    onEmptyActivityRowClick = onEmptyActivityRowClick,
                    showFooter = true,
                    onAllActivityButtonClick = onAllActivityButtonClick,
                    contacts = contacts,
                )
            }
        }
    }
}

@Composable
private fun SpendingWalletHeader(
    balances: BalanceState,
    canTransferFromSavings: Boolean,
    hazeState: HazeState,
    onTransferFromSavingsClick: () -> Unit,
) {
    StatusBarSpacer()
    TopBarSpacer()
    BalanceHeaderView(
        sats = balances.totalLightningSats.toLong(),
        testTag = "TotalBalance",
        modifier = Modifier
            .fillMaxWidth()
            .testTag("TotalBalance")
    )

    if (balances.balanceInTransferToSpending > 0u) {
        IncomingTransfer(
            amount = balances.balanceInTransferToSpending,
            modifier = Modifier.padding(vertical = 8.dp)
        )
    }

    if (canTransferFromSavings) {
        VerticalSpacer(32.dp)
        SecondaryButton(
            onClick = onTransferFromSavingsClick,
            text = stringResource(R.string.lightning__transfer_from_savings_button),
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_transfer),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            },
            hazeState = hazeState,
            modifier = Modifier.testTag("TransferFromSavings")
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        Box {
            SpendingWalletScreen(
                channels = persistentListOf(createChannelDetails()),
                lightningActivities = previewLightningActivityItems(),
                onAllActivityButtonClick = {},
                onActivityItemClick = {},
                onEmptyActivityRowClick = {},
                onTransferToSavingsClick = {},
                onTransferFromSavingsClick = {},
                onBackClick = {},
                balances = BalanceState(totalLightningSats = 50_000u),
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
            SpendingWalletScreen(
                channels = persistentListOf(createChannelDetails()),
                lightningActivities = previewLightningActivityItems(),
                onAllActivityButtonClick = {},
                onActivityItemClick = {},
                onEmptyActivityRowClick = {},
                onTransferToSavingsClick = {},
                onTransferFromSavingsClick = {},
                onBackClick = {},
                balances = BalanceState(
                    totalLightningSats = 50_000u,
                    balanceInTransferToSpending = 25_000u,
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
            SpendingWalletScreen(
                channels = persistentListOf(createChannelDetails()),
                lightningActivities = persistentListOf(),
                onAllActivityButtonClick = {},
                onActivityItemClick = {},
                onEmptyActivityRowClick = {},
                onTransferToSavingsClick = {},
                onTransferFromSavingsClick = {},
                onBackClick = {},
                balances = BalanceState(totalLightningSats = 50_000u),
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
            SpendingWalletScreen(
                channels = persistentListOf(),
                lightningActivities = persistentListOf(),
                onAllActivityButtonClick = {},
                onActivityItemClick = {},
                onEmptyActivityRowClick = {},
                onTransferToSavingsClick = {},
                onTransferFromSavingsClick = {},
                onBackClick = {},
            )
            TabBar()
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewEmptyWithSavings() {
    AppThemeSurface {
        Box {
            SpendingWalletScreen(
                channels = persistentListOf(),
                lightningActivities = persistentListOf(),
                onAllActivityButtonClick = {},
                onActivityItemClick = {},
                onEmptyActivityRowClick = {},
                onTransferToSavingsClick = {},
                onTransferFromSavingsClick = {},
                onBackClick = {},
                balances = BalanceState(totalOnchainSats = 100_000u),
            )
            TabBar()
        }
    }
}
