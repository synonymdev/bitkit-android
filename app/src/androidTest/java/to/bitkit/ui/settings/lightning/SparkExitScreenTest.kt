package to.bitkit.ui.settings.lightning

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.theme.AppThemeSurface

@ComposeUi
class SparkExitScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun testWrappedTitlePushesContentBelowHeader() {
        setScreen(height = null)

        val titleBottom = composeTestRule.onNodeWithText(LONG_TITLE).getUnclippedBoundsInRoot().bottom
        val contentTop = composeTestRule.onNodeWithTag("Content").getUnclippedBoundsInRoot().top
        assertTrue(contentTop >= titleBottom, "content starts at $contentTop, under the title ending at $titleBottom")
    }

    @Test
    fun testFooterStaysBelowHeaderInShortWindow() {
        setScreen(height = 160.dp)

        val titleBottom = composeTestRule.onNodeWithText(LONG_TITLE).getUnclippedBoundsInRoot().bottom
        val footerTop = composeTestRule.onNodeWithTag("Footer").getUnclippedBoundsInRoot().top
        assertTrue(footerTop >= titleBottom, "footer starts at $footerTop, under the title ending at $titleBottom")
    }

    private fun setScreen(height: Dp?) {
        composeTestRule.setContent {
            LargeText {
                AppThemeSurface {
                    val size = Modifier.width(320.dp).then(if (height != null) Modifier.height(height) else Modifier)
                    Box(modifier = size) {
                        SparkExitScreen(
                            title = LONG_TITLE,
                            onBackClick = {},
                            actions = {},
                            footer = { Box(modifier = Modifier.height(56.dp).testTag("Footer")) },
                        ) { topPadding ->
                            Text(text = "Content", modifier = Modifier.padding(top = topPadding).testTag("Content"))
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun LargeText(content: @Composable () -> Unit) {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f), content = content)
    }

    private companion object {
        const val LONG_TITLE = "Wymuszony transfer środków"
    }
}
