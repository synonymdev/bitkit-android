package to.bitkit.ui.sheets

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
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
import to.bitkit.repositories.ConnectivityState
import to.bitkit.ui.components.SheetIntro
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.TransferViewModel
import java.util.Locale
import kotlin.math.abs
import kotlin.test.assertEquals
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
        var stacked = 0
        listOf("en", "de", "pl", "es", "fr", "pt").forEach { language ->
            listOf(1f, 1.3f, 2f).forEach { fontScale ->
                case = language to fontScale
                composeRule.waitForIdle()
                runCatching {
                    assertAWholeLineIsVisible("ContactRestartSheet")
                    if (assertButtonsInOrderAndWhole("ContactRestartSheet")) stacked++
                    assertRestartSheetFits()
                }
                    .onFailure { failures += "$language $fontScale: ${it.message}" }
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n", prefix = "\n"))
        assertTrue(stacked > 0, "no case stacked the buttons")
    }

    @Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
    @Test
    fun `force transfer in a very short window scrolls its warning and then its buttons`() {
        val appViewModel = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
        }
        val transferViewModel = mock<TransferViewModel> {
            on { isForceTransferLoading } doReturn MutableStateFlow(false)
        }
        composeRule.setContent {
            AppThemeSurface {
                Box(modifier = Modifier.height(SHORT_WINDOW_SHEET_HEIGHT)) {
                    ForceTransferSheet(appViewModel = appViewModel, transferViewModel = transferViewModel)
                }
            }
        }

        assertAWholeLineIsVisible("ForceTransfer")
        composeRule.onNodeWithTag("CancelButton").assertIsNotDisplayed()
        composeRule.onNodeWithTag("ForceTransferButton").assertIsNotDisplayed()

        val description = composeRule.onNodeWithTag("ForceTransferDescription", useUnmergedTree = true)
        description.performScrollTo()
        val warning = description.getUnclippedBoundsInRoot()
        assertTrue(viewport().let { warning.top >= it.top && warning.bottom <= it.bottom }, "warning cut: $warning")
        assertTrue(!description.textLayout().hasVisualOverflow, "warning is cut")

        assertEachButtonCanBeSeen()
        assertButtonsInOrderAndWhole("CancelButton", "ForceTransferButton")
    }

    @Config(sdk = [34], qualifiers = "w360dp-h840dp-xhdpi")
    @Test
    fun `force transfer keeps a line of text in sight above tall buttons, however high the window is`() {
        val isLoading = MutableStateFlow(false)
        val appViewModel = mock<AppViewModel> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
        }
        val transferViewModel = mock<TransferViewModel> { on { isForceTransferLoading } doReturn isLoading }
        var height by mutableStateOf(0.dp)
        composeRule.setContent {
            key(height) {
                Localized("ru", 2f) {
                    AppThemeSurface {
                        Box(modifier = Modifier.size(width = 220.dp, height = height)) {
                            ForceTransferSheet(appViewModel = appViewModel, transferViewModel = transferViewModel)
                        }
                    }
                }
            }
        }

        val failures = mutableListOf<String>()
        val places = mutableSetOf<Boolean>()
        // From where the taller button fits under the top bar.
        for (dp in 400..800 step 10) {
            isLoading.value = false
            height = dp.dp
            composeRule.waitForIdle()
            val isPinned = areButtonsPinned()
            places += isPinned
            runCatching {
                assertAWholeLineIsVisible("ForceTransfer")
                assertEachButtonCanBeSeen()
                val buttons = listOf("CancelButton", "ForceTransferButton")
                val before = buttons.map { bounds(it) }
                isLoading.value = true
                composeRule.waitForIdle()
                assertEquals(before, buttons.map { bounds(it) }, "the buttons move while the sheet works")
                assertEquals(isPinned, areButtonsPinned(), "the buttons move while the sheet works")
            }.onFailure { failures += "$dp: ${it.message}" }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n", prefix = "\n"))
        assertEquals(setOf(true, false), places)
    }

    @Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
    @Test
    fun `a new text starts at its top`() {
        var title by mutableStateOf("Short title")
        var text by mutableStateOf("A long description that has to scroll. ".repeat(20))
        composeRule.setContent {
            AppThemeSurface {
                SheetIntro(
                    navTitle = "Title",
                    title = AnnotatedString(title),
                    description = AnnotatedString(text),
                    image = R.drawable.exclamation_mark,
                    continueText = "Continue",
                    onContinue = {},
                    modifier = Modifier.height(SMALL_PHONE_SHEET_HEIGHT),
                )
            }
        }
        scrollToEnd()
        assertTrue(scrollPosition() > 0f, "nothing to scroll")

        text = "Another long description that has to scroll. ".repeat(20)
        composeRule.waitForIdle()
        assertEquals(0f, scrollPosition())

        scrollToEnd()
        title = "Another title"
        composeRule.waitForIdle()
        assertEquals(0f, scrollPosition())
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
        if (scroller.isNotEmpty()) scrollToEnd()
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

    private fun areButtonsPinned(): Boolean = composeRule
        .onAllNodes(hasTestTag("CancelButton") and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes().isEmpty()

    /** Each by itself, after scrolling to it where the buttons scroll with the text. */
    private fun assertEachButtonCanBeSeen() {
        val isPinned = areButtonsPinned()
        for (tag in listOf("CancelButton", "ForceTransferButton")) {
            if (!isPinned) composeRule.onNodeWithTag(tag).performScrollTo()
            composeRule.onNodeWithTag(tag).assertIsDisplayed()
            val button = bounds(tag)
            val area = if (isPinned) bounds("ForceTransfer") else viewport()
            assertTrue(
                button.top >= area.top && button.bottom <= area.bottom && button.height >= 55.5.dp,
                "$tag cut: $button in $area",
            )
            if (isPinned) assertTrue(button.top >= viewport().bottom, "$tag over the text: $button")
        }
    }

    private fun viewport(): DpRect = composeRule.onNode(hasScrollAction()).getUnclippedBoundsInRoot()

    private fun scrollToEnd() {
        composeRule.onNode(hasScrollAction())
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        composeRule.waitForIdle()
    }

    private fun scrollPosition(): Float = composeRule.onNode(hasScrollAction())
        .fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    /** At least one line of the title or the description is inside the scrolling area as a whole. */
    private fun assertAWholeLineIsVisible(tag: String) {
        val viewport = viewport()
        val isVisible = listOf("${tag}Title", "${tag}Description").any {
            val node = composeRule.onNodeWithTag(it, useUnmergedTree = true)
            val top = node.getUnclippedBoundsInRoot().top
            val layout = node.textLayout()
            (0 until layout.lineCount).any { line ->
                with(composeRule.density) {
                    top + layout.getLineTop(line).toDp() >= viewport.top &&
                        top + layout.getLineBottom(line).toDp() <= viewport.bottom
                }
            }
        }
        assertTrue(isVisible, "no whole line of text in $viewport")
    }

    private fun assertButtonsInOrderAndWhole(tag: String) =
        assertButtonsInOrderAndWhole("${tag}Cancel", "${tag}Continue")

    /** Returns whether the buttons are stacked, the main one below. */
    private fun assertButtonsInOrderAndWhole(cancelTag: String, continueTag: String): Boolean {
        val cancel = bounds(cancelTag)
        val primary = bounds(continueTag)
        val isStacked = primary.top >= cancel.bottom
        assertTrue(isStacked || primary.left >= cancel.right, "buttons out of order: $cancel, $primary")
        listOf(cancelTag, continueTag).forEach {
            val label = composeRule.onNode(
                hasAnyAncestor(hasTestTag(it)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text),
                useUnmergedTree = true,
            )
            val button = bounds(it)
            val text = label.getUnclippedBoundsInRoot()
            assertTrue(text.top >= button.top && text.bottom <= button.bottom, "label outside $it: $text in $button")
            // Not hasVisualOverflow: a centred label's semantics layout reports a width overflow that isn't drawn.
            val layout = label.textLayout()
            val isWhole = !layout.didOverflowHeight &&
                layout.getLineEnd(layout.lineCount - 1) == layout.layoutInput.text.length
            assertTrue(isWhole, "label of $it is cut")
        }
        return isStacked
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
        val SHORT_WINDOW_SHEET_HEIGHT = 230.dp
    }
}
