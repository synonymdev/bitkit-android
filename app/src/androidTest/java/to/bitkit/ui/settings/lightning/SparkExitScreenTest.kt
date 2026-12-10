package to.bitkit.ui.settings.lightning

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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

    private companion object {
        /** A Polish title that wraps to three lines at 200% font size and 320 dp wide. */
        const val LONG_TITLE = "Wymuszony transfer środków"
    }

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

    @Test
    fun testFooterScrollsToItsLastButtonInShortWindow() {
        var clicked = false
        setScreen(height = 260.dp, footerButtons = 3, onLastClick = { clicked = true })

        val lastBottom = composeTestRule.onNodeWithTag("Footer2").getUnclippedBoundsInRoot().bottom
        assertTrue(lastBottom > 260.dp, "the last footer button starts outside the window, at $lastBottom")
        composeTestRule.onNodeWithTag("Footer2").performScrollTo().performClick()

        assertTrue(clicked, "the last footer button is reachable")
    }

    private fun setScreen(height: Dp?, footerButtons: Int = 1, onLastClick: () -> Unit = {}) {
        composeTestRule.setContent {
            LargeText {
                AppThemeSurface {
                    val size = Modifier.width(320.dp).then(if (height != null) Modifier.height(height) else Modifier)
                    Box(modifier = size) {
                        SparkExitScreen(
                            title = LONG_TITLE,
                            onBackClick = {},
                            actions = {},
                            footer = {
                                repeat(footerButtons) { index ->
                                    val isLast = index == footerButtons - 1
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(56.dp)
                                            .testTag(if (index == 0) "Footer" else "Footer$index")
                                            .then(if (isLast) Modifier.clickable(onClick = onLastClick) else Modifier)
                                    )
                                }
                            },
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
}
