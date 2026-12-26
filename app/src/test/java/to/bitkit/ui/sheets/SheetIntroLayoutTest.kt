package to.bitkit.ui.sheets

import android.content.res.Configuration
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import to.bitkit.R
import to.bitkit.ui.components.SheetIntro
import to.bitkit.ui.theme.AppThemeSurface
import java.util.Locale
import kotlin.math.abs
import kotlin.test.assertTrue

@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class SheetIntroLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
    @Test
    fun `restart sheet keeps its buttons and its whole text on a small phone`() {
        val viewModel = mock<ContactRestartViewModel> {
            on { uiState } doReturn MutableStateFlow(ContactRestartUiState(isStopped = true))
        }
        var case by mutableStateOf("en" to 1f)
        composeRule.setContent {
            val (language, fontScale) = case
            key(case) {
                Localized(language, fontScale) {
                    AppThemeSurface {
                        ContactRestartSheet(
                            onLater = {},
                            modifier = Modifier.height(SMALL_PHONE_SHEET_HEIGHT),
                            viewModel = viewModel,
                        )
                    }
                }
            }
        }

        val failures = mutableListOf<String>()
        listOf("en", "de", "pl", "es", "fr", "pt").forEach { language ->
            listOf(1f, 1.3f, 2f).forEach { fontScale ->
                case = language to fontScale
                composeRule.waitForIdle()
                runCatching { assertRestartSheetFits() }
                    .onFailure { failures += "$language $fontScale: ${it.message}" }
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n", prefix = "\n"))
    }

    @Config(sdk = [34], qualifiers = "w411dp-h914dp-xhdpi")
    @Test
    fun `a short text on a normal phone keeps the layout`() {
        composeRule.setContent {
            AppThemeSurface {
                SheetIntro(
                    navTitle = "Title",
                    title = AnnotatedString("Short title"),
                    description = AnnotatedString("A short description."),
                    image = R.drawable.exclamation_mark,
                    continueText = "Continue",
                    onContinue = {},
                    cancelText = "Later",
                    onCancel = {},
                    modifier = Modifier.height(NORMAL_PHONE_SHEET_HEIGHT),
                )
            }
        }

        val sheet = bounds("SheetIntro")
        val image = bounds("SheetIntroImage")
        val title = bounds("SheetIntroTitle")
        val description = bounds("SheetIntroDescription")
        val cancel = bounds("SheetIntroCancel")
        val primary = bounds("SheetIntroContinue")

        assertNear(sheet.bottom - 16.dp, primary.bottom)
        assertNear(cancel.top, primary.top)
        assertNear(sheet.left + 32.dp, cancel.left)
        assertNear(sheet.right - 32.dp, primary.right)
        assertNear(cancel.width, primary.width)
        assertNear(16.dp, primary.left - cancel.right)
        assertNear(56.dp, primary.height)
        assertNear(primary.top - 32.dp, description.bottom)
        assertNear(description.top - 8.dp, title.bottom)
        assertNear(title.top - 32.dp, image.bottom)
    }

    private fun assertRestartSheetFits() {
        val tag = "ContactRestartSheet"
        val sheet = bounds(tag)
        val buttons = listOf(bounds("${tag}Cancel"), bounds("${tag}Continue"))
        buttons.forEach {
            assertTrue(it.top >= sheet.top && it.bottom <= sheet.bottom, "button outside the sheet: $it in $sheet")
            assertTrue(it.height >= 55.5.dp, "button squeezed to ${it.height}")
        }

        val scroller = composeRule.onAllNodes(hasScrollAction()).fetchSemanticsNodes()
        if (scroller.isNotEmpty()) {
            composeRule.onNode(hasScrollAction())
                .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
            composeRule.waitForIdle()
        }
        val description = composeRule.onNodeWithTag("${tag}Description", useUnmergedTree = true)
        val end = description.getUnclippedBoundsInRoot().bottom
        val visibleBottom = if (scroller.isEmpty()) {
            buttons.minOf { it.top }
        } else {
            composeRule.onNode(hasScrollAction()).getUnclippedBoundsInRoot().bottom
        }
        assertTrue(end <= visibleBottom + 0.5.dp, "description ends at $end, visible to $visibleBottom")
        assertTrue(visibleBottom <= buttons.minOf { it.top }, "text runs under the buttons")
        assertTrue(!description.textLayout().hasVisualOverflow, "description is cut")
    }

    private fun bounds(tag: String): DpRect =
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.first()
    }

    private fun assertNear(expected: Dp, actual: Dp) =
        assertTrue(abs(expected.value - actual.value) <= 0.5f, "expected $expected, was $actual")

    @Composable
    private fun Localized(language: String, fontScale: Float, content: @Composable () -> Unit) {
        val configuration = Configuration(LocalConfiguration.current).apply {
            setLocale(Locale.forLanguageTag(language))
            this.fontScale = fontScale
        }
        val context = LocalContext.current.createConfigurationContext(configuration)
        CompositionLocalProvider(
            LocalContext provides context,
            LocalConfiguration provides configuration,
            LocalDensity provides Density(context),
            content = content,
        )
    }

    private companion object {
        // What the sheet host leaves for the content below its drag handle and above the navigation bar.
        val SMALL_PHONE_SHEET_HEIGHT = 453.dp
        val NORMAL_PHONE_SHEET_HEIGHT = 727.dp
    }
}
