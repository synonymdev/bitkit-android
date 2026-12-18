package to.bitkit.ui.screens.shop.shopDiscover

import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h1280dp-xhdpi")
@RunWith(RobolectricTestRunner::class)
class ShopDiscoverScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `market categories stay under the tabs while the tab changes on a portrait tablet`() {
        composeRule.setContent {
            AppThemeSurface {
                ShopDiscoverScreen(onBack = {}, navigateWebView = { _, _ -> }, navigateMarket = {})
            }
        }
        val tabBottom = composeRule.onNodeWithTag("Tab-market").getUnclippedBoundsInRoot().bottom

        // Robolectric's clock starts inside the click debounce window.
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("Tab-market").performClick()
        val gaps = List(FRAMES) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onAllNodesWithTag("MarketCategory-all").fetchSemanticsNodes().firstOrNull()
                ?.let { composeRule.onNodeWithTag("MarketCategory-all").getUnclippedBoundsInRoot().top - tabBottom }
        }.filterNotNull()

        assertTrue(gaps.isNotEmpty(), "the market categories never appeared")
        assertTrue(gaps.all { it in 0.dp..40.dp }, "distance from the tabs to the first category per frame: $gaps")
    }

    private companion object {
        const val FRAMES = 60
    }
}
