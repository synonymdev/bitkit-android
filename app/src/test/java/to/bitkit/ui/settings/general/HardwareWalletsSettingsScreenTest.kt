package to.bitkit.ui.settings.general

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.DpRect
import androidx.test.core.app.ApplicationProvider
import kotlinx.collections.immutable.persistentListOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import to.bitkit.R
import to.bitkit.ui.screens.wallets.HwWalletDetailUiState
import to.bitkit.ui.theme.AppThemeSurface
import kotlin.test.assertTrue

@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class HardwareWalletsSettingsScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Config(sdk = [34], qualifiers = "w300dp-h340dp-port")
    @Test
    fun `short window scrolls to the heading and body above the add button`() {
        composeRule.setContent {
            AppThemeSurface {
                Content(wallets = persistentListOf(), uiState = HwWalletDetailUiState())
            }
        }
        val body = ApplicationProvider.getApplicationContext<Context>().getString(R.string.hardware__intro_text)
        val scroller = composeRule.onNode(hasScrollAction())
        val range = scroller.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(range.maxValue() > 0f, "the empty state should overflow this window")

        val heading = composeRule.onNodeWithText("Add your", substring = true, ignoreCase = true)
        heading.performScrollTo().assertIsDisplayed()
        assertTrue(
            scroller.getUnclippedBoundsInRoot().contains(heading.getUnclippedBoundsInRoot()),
            "the heading is clipped by the scroller",
        )
        val bodyNode = composeRule.onNodeWithText(body)
        bodyNode.performScrollTo().assertIsDisplayed()
        assertTrue(
            scroller.getUnclippedBoundsInRoot().contains(bodyNode.getUnclippedBoundsInRoot()),
            "the body is clipped by the scroller",
        )
        composeRule.onNodeWithTag("AddHardwareWallet").assertIsDisplayed()
    }
}

private fun DpRect.contains(other: DpRect): Boolean =
    other.left >= left && other.top >= top && other.right <= right && other.bottom <= bottom
