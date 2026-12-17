package to.bitkit.ui.components

import androidx.compose.ui.text.TextLayoutResult
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DisplayAutoSizeTest {
    @Test
    fun `resolveTargetMaxLines targets explicit newline count when present`() {
        assertEquals(Int.MAX_VALUE, resolveTargetMaxLines("ADD YOUR HARDWARE WALLET", Int.MAX_VALUE))
        assertEquals(2, resolveTargetMaxLines("SATOSHI NAKAMOTO", 2))
        assertEquals(2, resolveTargetMaxLines("FOUND\nPROFILE & CONTACTS", Int.MAX_VALUE))
        assertEquals(6, resolveTargetMaxLines("TO GET\nSTARTED\nSEND\nBITCOIN\nTO YOUR\nWALLET", Int.MAX_VALUE))
        assertEquals(2, resolveTargetMaxLines("LINE 1\nLINE 2\nLINE 3", 2))
    }

    @Test
    fun `hasMidWordWrap detects letter splits but allows Unicode line-break boundaries`() {
        assertFalse(hasMidWordWrap("FOUND\nPROFILE", layoutResult(lineStarts = listOf(0, 6)), Locale.US))
        assertFalse(hasMidWordWrap("ADD YOUR HARDWARE", layoutResult(lineStarts = listOf(0, 9)), Locale.US))
        assertFalse(hasMidWordWrap("BITCOIN-WALLET", layoutResult(lineStarts = listOf(0, 8)), Locale.US))
        assertFalse(hasMidWordWrap("BTC/USD", layoutResult(lineStarts = listOf(0, 4)), Locale.US))
        assertFalse(hasMidWordWrap("中文个人资料名称", layoutResult(lineStarts = listOf(0, 4)), Locale.SIMPLIFIED_CHINESE))
        assertFalse(hasMidWordWrap("山田太郎プロフィール", layoutResult(lineStarts = listOf(0, 4)), Locale.JAPANESE))
        assertFalse(hasMidWordWrap("あいうえおかきく", layoutResult(lineStarts = listOf(0, 4)), Locale.JAPANESE))
        assertFalse(hasMidWordWrap("SHORT", layoutResult(lineStarts = listOf(0)), Locale.US))
        assertTrue(hasMidWordWrap("WIEDERHERSTELLUNG", layoutResult(lineStarts = listOf(0, 14)), Locale.GERMAN))
        assertTrue(
            hasMidWordWrap(
                text = "ВОССТАНОВЛЕНИЕ",
                layoutResult = layoutResult(lineStarts = listOf(0, 7)),
                locale = Locale.forLanguageTag("ru"),
            )
        )
    }

    @Test
    fun `doesDisplayLayoutFit rejects visual overflow ellipsis extra lines and mid-word wraps`() {
        assertTrue(doesDisplayLayoutFit("FOUND\nCONTACTS", layoutResult(lineStarts = listOf(0, 6)), targetMaxLines = 2))
        assertFalse(
            doesDisplayLayoutFit(
                "FOUND\nPROFILE & CONTACTS",
                layoutResult(lineStarts = listOf(0, 6, 16)),
                targetMaxLines = 2,
            )
        )
        assertFalse(
            doesDisplayLayoutFit(
                "FOUND\nCONTACTS",
                layoutResult(lineStarts = listOf(0, 6), hasVisualOverflow = true),
                targetMaxLines = 2,
            )
        )
        assertFalse(
            doesDisplayLayoutFit(
                "LONG NAME",
                layoutResult(lineStarts = listOf(0), lastLineEllipsized = true),
                targetMaxLines = 1,
            )
        )
        assertFalse(
            doesDisplayLayoutFit(
                "WIEDERHERSTELLUNG",
                layoutResult(lineStarts = listOf(0, 14)),
                targetMaxLines = Int.MAX_VALUE,
            )
        )
    }

    @Test
    fun `findDisplayFontSize returns maxValue on first check when text fits`() {
        var calls = 0
        val resolved = findDisplayFontSize(minValue = 20f, maxValue = 44f, stepValue = 1f) {
            calls++
            true
        }

        assertEquals(44f, resolved)
        assertEquals(1, calls)
    }

    @Test
    fun `findDisplayFontSize picks largest fitting step without rechecking maxValue`() {
        val checked = mutableListOf<Float>()
        val resolved = findDisplayFontSize(minValue = 20f, maxValue = 44f, stepValue = 1f) { size ->
            checked.add(size)
            size <= 33f
        }

        assertEquals(33f, resolved)
        assertEquals(1, checked.count { it == 44f })
    }

    @Test
    fun `findDisplayFontSize clamps to minValue when nothing fits`() {
        val resolved = findDisplayFontSize(minValue = 20f, maxValue = 44f, stepValue = 1f) { false }

        assertEquals(20f, resolved)
    }

    @Test
    fun `findDisplayFontSize handles non-multiple ranges and degenerate bounds`() {
        val fractional = findDisplayFontSize(minValue = 20f, maxValue = 44.5f, stepValue = 1f) { it <= 44f }
        assertEquals(44f, fractional)

        assertEquals(16f, findDisplayFontSize(minValue = 20f, maxValue = 16f, stepValue = 1f) { false })
        assertEquals(44f, findDisplayFontSize(minValue = 20f, maxValue = 44f, stepValue = 0f) { false })
    }

    private fun layoutResult(
        lineStarts: List<Int>,
        hasVisualOverflow: Boolean = false,
        lastLineEllipsized: Boolean = false,
    ): TextLayoutResult = mock {
        on { lineCount } doReturn lineStarts.size
        on { this.hasVisualOverflow } doReturn hasVisualOverflow
        lineStarts.forEachIndexed { index, start ->
            on { getLineStart(index) } doReturn start
            on { isLineEllipsized(index) } doReturn (lastLineEllipsized && index == lineStarts.lastIndex)
        }
    }
}
