package to.bitkit.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.utils.withAccent
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class DisplayComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `annotated display title respects explicit newlines on narrow width`() {
        val text = "Found\n<accent>profile & contacts</accent>".withAccent()
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(240.dp)) {
                        Display(
                            text = text,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(240.dp)) {
                        Display(
                            text = text,
                            autoSize = false,
                            modifier = Modifier.testTag("FixedSize")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertTrue(fixedLayout.lineCount > 2)
        assertEquals(2, autoLayout.lineCount)
        assertTrue(autoLayout.firstLineHeight() < fixedLayout.firstLineHeight())
        assertFalse(autoLayout.hasVisualOverflow)
    }

    @Test
    fun `short display title keeps full 44sp size`() {
        val text = "Coming\n<accent>soon</accent>".withAccent()
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(328.dp)) {
                        Display(
                            text = text,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(328.dp)) {
                        Display(
                            text = text,
                            autoSize = false,
                            modifier = Modifier.testTag("FixedSize")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertEquals(2, autoLayout.lineCount)
        assertEquals(fixedLayout.firstLineHeight(), autoLayout.firstLineHeight())
    }

    @Test
    fun `string display title with newline auto-sizes to preserve line count`() {
        val text = "Obteniendo\ninformación del contacto"
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(328.dp)) {
                        Display(
                            text = text,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(328.dp)) {
                        Display(
                            text = text,
                            autoSize = false,
                            modifier = Modifier.testTag("FixedSize")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertTrue(fixedLayout.lineCount > 2)
        assertEquals(2, autoLayout.lineCount)
        assertTrue(autoLayout.firstLineHeight() < fixedLayout.firstLineHeight())
        assertFalse(autoLayout.hasVisualOverflow)
    }

    @Test
    fun `title without newlines keeps 44sp when wrapping cleanly at word boundaries`() {
        val text = "Add your <accent>hardware wallet</accent>".withAccent()
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(328.dp)) {
                        Display(
                            text = text,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(328.dp)) {
                        Display(
                            text = text,
                            autoSize = false,
                            modifier = Modifier.testTag("FixedSize")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertEquals(fixedLayout.firstLineHeight(), autoLayout.firstLineHeight())
        assertFalse(hasMidWordWrap(autoLayout.layoutInput.text.text, autoLayout))
    }

    @Test
    fun `long single word without newlines shrinks to avoid mid-word wrap`() {
        val text = "Wiederherstellung fehlgeschlagen".withAccent()
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(260.dp)) {
                        Display(
                            text = text,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(260.dp)) {
                        Display(
                            text = text,
                            autoSize = false,
                            modifier = Modifier.testTag("FixedSize")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertTrue(hasMidWordWrap(fixedLayout.layoutInput.text.text, fixedLayout))
        assertTrue(autoLayout.firstLineHeight() < fixedLayout.firstLineHeight())
        assertFalse(hasMidWordWrap(autoLayout.layoutInput.text.text, autoLayout))
    }

    @Test
    fun `extremely long line clamps at minFontSize and wraps instead of clipping`() {
        val text = "A very long display line that cannot fit on one line\nsecond"
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(160.dp)) {
                        Display(
                            text = text,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(160.dp)) {
                        Display(
                            text = AnnotatedString(text),
                            fontSize = DISPLAY_AUTO_SIZE_MIN_FONT_SIZE,
                            autoSize = false,
                            modifier = Modifier.testTag("MinFloor")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val floorLayout = composeRule.onNodeWithTag("MinFloor").textLayoutResult()

        assertEquals(floorLayout.firstLineHeight(), autoLayout.firstLineHeight())
        assertTrue(autoLayout.lineCount > 2)
        assertFalse(autoLayout.hasVisualOverflow)
    }

    @Test
    fun `maxLines constrained display shrinks before ellipsizing`() {
        val text = "Satoshi Nakamoto Bitcoin"
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(220.dp)) {
                        Display(
                            text = text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(220.dp)) {
                        Display(
                            text = text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            autoSize = false,
                            modifier = Modifier.testTag("FixedSize")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertTrue(fixedLayout.isLineEllipsized(fixedLayout.lineCount - 1))
        assertTrue(autoLayout.lineCount <= 2)
        assertTrue(autoLayout.firstLineHeight() < fixedLayout.firstLineHeight())
        assertFalse(autoLayout.isLineEllipsized(autoLayout.lineCount - 1))
    }

    @Test
    fun `cjk profile name keeps full 44sp when wrapping cleanly across allowed lines`() {
        val text = "山田太郎比特币资料"
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(240.dp)) {
                        Display(
                            text = text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(240.dp)) {
                        Display(
                            text = text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            autoSize = false,
                            modifier = Modifier.testTag("FixedSize")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertEquals(2, fixedLayout.lineCount)
        assertFalse(fixedLayout.isLineEllipsized(fixedLayout.lineCount - 1))
        assertEquals(2, autoLayout.lineCount)
        assertEquals(fixedLayout.firstLineHeight(), autoLayout.firstLineHeight())
        assertFalse(hasMidWordWrap(autoLayout.layoutInput.text.text, autoLayout))
    }

    @Test
    fun `large system font scale still preserves explicit newline count`() {
        val text = "About your\n<accent>spending balance</accent>".withAccent()
        composeRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.3f),
            ) {
                AppThemeSurface {
                    Column {
                        Box(modifier = Modifier.width(328.dp)) {
                            Display(
                                text = text,
                                modifier = Modifier.testTag("AutoSized")
                            )
                        }
                        Box(modifier = Modifier.width(328.dp)) {
                            Display(
                                text = text,
                                autoSize = false,
                                modifier = Modifier.testTag("FixedSize")
                            )
                        }
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertTrue(fixedLayout.lineCount > 2)
        assertEquals(2, autoLayout.lineCount)
        assertTrue(autoLayout.firstLineHeight() < fixedLayout.firstLineHeight())
        assertFalse(autoLayout.hasVisualOverflow)
    }

    @Test
    fun `empty state spending title wraps at word boundaries at full 44sp when preserveLineBreaks is false`() {
        val text = "<accent>Send\nbitcoin</accent>\nto your\nspending balance".withAccent()
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(220.dp)) {
                        Display(
                            text = text,
                            preserveLineBreaks = false,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(220.dp)) {
                        Display(
                            text = text,
                            autoSize = false,
                            modifier = Modifier.testTag("FixedSize")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertEquals(5, fixedLayout.lineCount)
        assertEquals(5, autoLayout.lineCount)
        assertEquals(fixedLayout.firstLineHeight(), autoLayout.firstLineHeight())
        assertFalse(hasMidWordWrap(autoLayout.layoutInput.text.text, autoLayout))
    }

    @Test
    fun `empty state long single word still shrinks to avoid mid-word wrap when preserveLineBreaks is false`() {
        val text = "<accent>Stuur\nbitcoin</accent>\nnaar je\nbestedingssaldo".withAccent()
        composeRule.setContent {
            AppThemeSurface {
                Column {
                    Box(modifier = Modifier.width(220.dp)) {
                        Display(
                            text = text,
                            preserveLineBreaks = false,
                            modifier = Modifier.testTag("AutoSized")
                        )
                    }
                    Box(modifier = Modifier.width(220.dp)) {
                        Display(
                            text = text,
                            autoSize = false,
                            modifier = Modifier.testTag("FixedSize")
                        )
                    }
                }
            }
        }

        val autoLayout = composeRule.onNodeWithTag("AutoSized").textLayoutResult()
        val fixedLayout = composeRule.onNodeWithTag("FixedSize").textLayoutResult()

        assertTrue(hasMidWordWrap(fixedLayout.layoutInput.text.text, fixedLayout))
        assertEquals(4, autoLayout.lineCount)
        assertTrue(autoLayout.firstLineHeight() < fixedLayout.firstLineHeight())
        assertFalse(hasMidWordWrap(autoLayout.layoutInput.text.text, autoLayout))
    }

    private fun TextLayoutResult.firstLineHeight(): Float = getLineBottom(0) - getLineTop(0)

    private fun SemanticsNodeInteraction.textLayoutResult(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        val action = fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action
        checkNotNull(action) { "Missing GetTextLayoutResult semantics action" }.invoke(results)
        return results.single()
    }
}
