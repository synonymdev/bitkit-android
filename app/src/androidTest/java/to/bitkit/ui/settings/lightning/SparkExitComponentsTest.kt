package to.bitkit.ui.settings.lightning

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import to.bitkit.test.annotations.ComposeUi
import to.bitkit.ui.components.ButtonPair
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.theme.AppThemeSurface

@ComposeUi
class SparkExitComponentsTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun testButtonPairStacksWhenLabelsDoNotFitSideBySide() {
        setContent(fontScale = 2f) { TestButtons() }

        val cancel = composeTestRule.onNodeWithTag("Cancel").getUnclippedBoundsInRoot()
        val next = composeTestRule.onNodeWithTag("Continue").getUnclippedBoundsInRoot()
        assertTrue(next.top >= cancel.bottom, "Continue starts at ${next.top}, beside Cancel ending at ${cancel.bottom}")
        assertOneLine("Anuluj")
        assertOneLine("Kontynuuj")
    }

    @Test
    fun testButtonPairStaysStackedWhileContinueLoads() {
        setContent(fontScale = 2f) { TestButtons(isLoading = true) }

        val cancel = composeTestRule.onNodeWithTag("Cancel").getUnclippedBoundsInRoot()
        val next = composeTestRule.onNodeWithTag("Continue").getUnclippedBoundsInRoot()
        assertTrue(next.top >= cancel.bottom, "the loading Continue at ${next.top} moved beside Cancel")
        assertOneLine("Anuluj")
    }

    @Test
    fun testButtonPairSitsSideBySideWhenLabelsFit() {
        setContent(fontScale = 1f, width = 360.dp) { TestButtons() }

        val cancel = composeTestRule.onNodeWithTag("Cancel").getUnclippedBoundsInRoot()
        val next = composeTestRule.onNodeWithTag("Continue").getUnclippedBoundsInRoot()
        assertEquals(cancel.top, next.top)
        assertOneLine("Anuluj")
        assertOneLine("Kontynuuj")
    }

    @Test
    fun testAmountRowGrowsWithWrappedLabel() {
        setContent(fontScale = 2f) {
            SparkExitAmountRow(label = "Potvrzení nouzových poplatků", sats = 1_000u, modifier = Modifier.testTag("Row"))
        }

        val height = composeTestRule.onNodeWithTag("Row").getUnclippedBoundsInRoot().height
        assertTrue(height > 50.dp, "the row stays $height tall with a two-line label")
    }

    @Test
    fun testStepGrowsWithWrappedLabelBesideExploreButton() {
        setContent(fontScale = 2f) {
            Column(modifier = Modifier.testTag("Step")) {
                SparkExitStep(title = "Potvrzení nouzových poplatků", isDone = true, onExplore = {})
            }
        }

        // Taller than the old fixed 50 dp row plus its 1 dp divider.
        val height = composeTestRule.onNodeWithTag("Step").getUnclippedBoundsInRoot().height
        assertTrue(height > 60.dp, "the step stays $height tall with a two-line label")
    }

    private fun assertOneLine(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        composeTestRule.onNodeWithText(label).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult]
            .action?.invoke(layouts)
        val layout = layouts.single()
        // Not hasVisualOverflow: a centered label narrower than its box reports a width overflow.
        assertTrue(layout.lineCount == 1 && !layout.didOverflowHeight, "\"$label\" takes ${layout.lineCount} lines")
        val lineWidth = layout.getLineRight(0) - layout.getLineLeft(0)
        assertTrue(lineWidth <= layout.size.width + 1f, "\"$label\" is clipped: $lineWidth px in ${layout.size.width}")
    }

    @Composable
    private fun TestButtons(isLoading: Boolean = false) {
        ButtonPair(secondaryLabel = "Anuluj", primaryLabel = "Kontynuuj") {
            SecondaryButton(text = "Anuluj", onClick = {}, testTag = "Cancel")
            PrimaryButton(
                text = "Kontynuuj",
                onClick = {},
                isLoading = isLoading,
                modifier = Modifier.testTag("Continue"),
            )
        }
    }

    private fun setContent(fontScale: Float, width: Dp = 320.dp, content: @Composable () -> Unit) {
        composeTestRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale = fontScale),
                LocalInspectionMode provides true,
            ) {
                AppThemeSurface {
                    Box(modifier = Modifier.width(width)) { content() }
                }
            }
        }
    }
}
