package to.bitkit.ui.screens.wallets

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import to.bitkit.models.ActivityBannerType
import to.bitkit.models.BalanceState
import to.bitkit.models.BannerItem
import to.bitkit.models.WalletScope
import to.bitkit.ui.components.hasMidWordWrap
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class EmptyWalletLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    @Config(qualifiers = "fr-w360dp-h640dp")
    fun `empty spending callout lays out below transfer button without overlap on short french screen`() {
        composeRule.setContent {
            AppThemeSurface {
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    SpendingWalletScreen(
                        channels = persistentListOf(),
                        lightningActivities = persistentListOf(),
                        onAllActivityButtonClick = {},
                        onActivityItemClick = {},
                        onEmptyActivityRowClick = {},
                        onTransferToSavingsClick = {},
                        onTransferFromSavingsClick = {},
                        onBackClick = {},
                        balances = BalanceState(totalOnchainSats = 50_000u),
                    )
                }
            }
        }

        val transferButtonBounds = composeRule.onNodeWithTag("TransferFromSavings")
            .fetchSemanticsNode()
            .boundsInRoot
        val headlineNode = composeRule.onNodeWithText("SOLDE DÉPENSES", substring = true, ignoreCase = true)
        val headlineBounds = headlineNode.fetchSemanticsNode().boundsInRoot
        val headlineLayout = headlineNode.textLayoutResult()

        assertTrue(
            transferButtonBounds.bottom <= headlineBounds.top,
            "Expected empty Spending headline (top=${headlineBounds.top}) to lay out below " +
                "TransferFromSavings button (bottom=${transferButtonBounds.bottom})",
        )
        assertFalse(hasMidWordWrap(headlineLayout.layoutInput.text.text, headlineLayout))
    }

    @Test
    @Config(qualifiers = "fr-w360dp-h640dp")
    fun `empty savings callout lays out below balance and incoming transfer on short french screen`() {
        composeRule.setContent {
            AppThemeSurface {
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    SavingsWalletScreen(
                        onchainActivities = persistentListOf(),
                        onAllActivityButtonClick = {},
                        onEmptyActivityRowClick = {},
                        onActivityItemClick = {},
                        onTransferToSpendingClick = {},
                        onBackClick = {},
                        forceCloseRemainingDuration = "14d",
                        balances = BalanceState(balanceInTransferToSavings = 25_000u),
                    )
                }
            }
        }

        val incomingTransferBounds = composeRule.onNodeWithText("±14d", substring = true)
            .fetchSemanticsNode()
            .boundsInRoot
        val headlineNode = composeRule.onNodeWithText("COMPTE D'ÉPARGNE", substring = true, ignoreCase = true)
        val headlineBounds = headlineNode.fetchSemanticsNode().boundsInRoot
        val headlineLayout = headlineNode.textLayoutResult()

        assertTrue(
            incomingTransferBounds.bottom <= headlineBounds.top,
            "Expected empty Savings headline (top=${headlineBounds.top}) to lay out below " +
                "IncomingTransfer row (bottom=${incomingTransferBounds.bottom})",
        )
        assertFalse(hasMidWordWrap(headlineLayout.layoutInput.text.text, headlineLayout))
    }

    @Test
    @Config(qualifiers = "nl-w360dp-h552dp")
    fun `empty home callout lays out below savings card without overlap on short dutch screen`() {
        WalletScope.pushTestOverride("default").use {
            composeRule.setContent {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    AppThemeSurface {
                        Box(modifier = Modifier.size(width = 360.dp, height = 552.dp)) {
                            WalletPage(
                                isRefreshing = false,
                                homeUiState = HomeUiState(showEmptyState = true),
                                latestActivities = persistentListOf(),
                                balances = BalanceState(),
                                isSmallScreen = true,
                                onRefresh = {},
                                onNavigateToAllActivity = {},
                                onNavigateToActivityItem = {},
                                onNavigateToSavings = {},
                                onNavigateToSpending = {},
                                onSpendingBannerClick = null,
                                onSavingsBannerClick = null,
                                onClickHardwareWallet = {},
                                onClickUsdt = {},
                            )
                        }
                    }
                }
            }

            val savingsCardBounds = composeRule.onNodeWithTag("ActivitySavings", useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            val headlineNode = composeRule.onNodeWithText("OM TE BEGINNEN", substring = true, ignoreCase = true)
            val headlineBounds = headlineNode.fetchSemanticsNode().boundsInRoot
            val headlineLayout = headlineNode.textLayoutResult()

            assertTrue(
                savingsCardBounds.bottom <= headlineBounds.top,
                "Expected empty Home headline (top=${headlineBounds.top}) to lay out below " +
                    "ActivitySavings card (bottom=${savingsCardBounds.bottom})",
            )
            assertFalse(hasMidWordWrap(headlineLayout.layoutInput.text.text, headlineLayout))
        }
    }

    @Test
    fun `home shows the banner of an incoming transfer before any activity`() {
        WalletScope.pushTestOverride("default").use {
            composeRule.setContent {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    AppThemeSurface {
                        WalletPage(
                            isRefreshing = false,
                            homeUiState = HomeUiState(
                                banners = persistentListOf(
                                    BannerItem(type = ActivityBannerType.SAVINGS, title = "TRANSFER IN PROGRESS"),
                                ),
                            ),
                            latestActivities = persistentListOf(),
                            balances = BalanceState(balanceInTransferToSavings = 25_000u),
                            isSmallScreen = false,
                            onRefresh = {},
                            onNavigateToAllActivity = {},
                            onNavigateToActivityItem = {},
                            onNavigateToSavings = {},
                            onNavigateToSpending = {},
                            onSpendingBannerClick = null,
                            onSavingsBannerClick = null,
                            onClickHardwareWallet = {},
                            onClickUsdt = {},
                        )
                    }
                }
            }

            composeRule.onNodeWithTag("ActivityBannerSavings").assertExists()
        }
    }

    private fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val action = fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action
        checkNotNull(action) { "Missing GetTextLayoutResult semantics action" }.invoke(results)
        return results.single()
    }
}
