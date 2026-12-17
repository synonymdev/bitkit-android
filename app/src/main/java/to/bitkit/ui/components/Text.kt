
package to.bitkit.ui.components

import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.modifiers.TextAutoSizeLayoutScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.toUpperCase
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.Colors
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.floor

/** Minimum font size for auto-sized [Display] titles so they remain distinct from body text. */
internal val DISPLAY_AUTO_SIZE_MIN_FONT_SIZE = 20.sp

/** Font-size step used when shrinking [Display] text to fit without unexpected line wraps. */
internal val DISPLAY_AUTO_SIZE_STEP_SIZE = 1.sp

@Composable
fun Display(
    text: String,
    modifier: Modifier = Modifier,
    fontWeight: FontWeight = FontWeight.Black,
    fontSize: TextUnit = 44.sp,
    color: Color = MaterialTheme.colorScheme.primary,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
    textAlign: TextAlign? = null,
    autoSize: Boolean = true,
    minFontSize: TextUnit = DISPLAY_AUTO_SIZE_MIN_FONT_SIZE,
    preserveLineBreaks: Boolean = true,
) {
    DisplayText(
        text = AnnotatedString(text.uppercase()),
        fontWeight = fontWeight,
        fontSize = fontSize,
        fixedLineHeight = AppTextStyles.Display.lineHeight,
        color = color,
        letterSpacing = AppTextStyles.Display.letterSpacing,
        maxLines = maxLines,
        overflow = overflow,
        textAlign = textAlign,
        autoSize = autoSize,
        minFontSize = minFontSize,
        preserveLineBreaks = preserveLineBreaks,
        modifier = modifier
    )
}

@Composable
fun Display(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 44.sp,
    color: Color = MaterialTheme.colorScheme.primary,
    letterSpacing: TextUnit = (-1).sp,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
    textAlign: TextAlign? = null,
    autoSize: Boolean = true,
    minFontSize: TextUnit = DISPLAY_AUTO_SIZE_MIN_FONT_SIZE,
    preserveLineBreaks: Boolean = true,
) {
    DisplayText(
        text = text.toUpperCase(),
        fontWeight = AppTextStyles.Display.fontWeight ?: FontWeight.Black,
        fontSize = fontSize,
        fixedLineHeight = fontSize,
        color = color,
        letterSpacing = letterSpacing,
        maxLines = maxLines,
        overflow = overflow,
        textAlign = textAlign,
        autoSize = autoSize,
        minFontSize = minFontSize,
        preserveLineBreaks = preserveLineBreaks,
        modifier = modifier
    )
}

@Composable
private fun DisplayText(
    text: AnnotatedString,
    fontWeight: FontWeight,
    fontSize: TextUnit,
    fixedLineHeight: TextUnit,
    color: Color,
    letterSpacing: TextUnit,
    maxLines: Int,
    overflow: TextOverflow,
    textAlign: TextAlign?,
    autoSize: Boolean,
    minFontSize: TextUnit,
    preserveLineBreaks: Boolean,
    modifier: Modifier = Modifier,
) {
    val canAutoSize = autoSize && fontSize.isSp && minFontSize.isSp && minFontSize.value < fontSize.value
    val locale = LocalLocale.current.platformLocale
    val textAutoSize = remember(canAutoSize, minFontSize, fontSize, maxLines, preserveLineBreaks, locale) {
        if (canAutoSize) {
            DisplayAutoSize(
                minFontSize = minFontSize,
                maxFontSize = fontSize,
                maxLines = maxLines,
                preserveLineBreaks = preserveLineBreaks,
                locale = locale,
            )
        } else {
            null
        }
    }
    val resolvedLineHeight = if (canAutoSize) 1.em else fixedLineHeight
    val resolvedLetterSpacing = if (canAutoSize && letterSpacing.isSp && fontSize.value > 0f) {
        (letterSpacing.value / fontSize.value).em
    } else {
        letterSpacing
    }

    Text(
        text = text,
        style = AppTextStyles.Display.merge(
            fontWeight = fontWeight,
            fontSize = fontSize,
            lineHeight = resolvedLineHeight,
            letterSpacing = resolvedLetterSpacing,
            color = color,
        ),
        autoSize = textAutoSize,
        maxLines = maxLines,
        overflow = overflow,
        textAlign = textAlign,
        modifier = modifier
    )
}

@Immutable
internal data class DisplayAutoSize(
    private val minFontSize: TextUnit,
    private val maxFontSize: TextUnit,
    private val stepSize: TextUnit = DISPLAY_AUTO_SIZE_STEP_SIZE,
    private val maxLines: Int = Int.MAX_VALUE,
    private val preserveLineBreaks: Boolean = true,
    private val locale: Locale = Locale.getDefault(),
) : TextAutoSize {
    override fun TextAutoSizeLayoutScope.getFontSize(
        constraints: Constraints,
        text: AnnotatedString,
    ): TextUnit {
        val targetMaxLines = if (preserveLineBreaks) resolveTargetMaxLines(text.text, maxLines) else maxLines
        val lineBreaker = lazy(LazyThreadSafetyMode.NONE) {
            BreakIterator.getLineInstance(locale).apply { setText(text.text) }
        }
        val useSp = minFontSize.isSp && maxFontSize.isSp && stepSize.isSp
        val minValue = if (useSp) minFontSize.value else minFontSize.toPx()
        val maxValue = if (useSp) maxFontSize.value else maxFontSize.toPx()
        val stepValue = if (useSp) stepSize.value else stepSize.toPx()
        val best = findDisplayFontSize(
            minValue = minValue,
            maxValue = maxValue,
            stepValue = stepValue,
        ) { candidate ->
            val fontSize = if (useSp) candidate.sp else candidate.toSp()
            doesDisplayLayoutFit(
                text = text.text,
                layoutResult = performLayout(constraints, text, fontSize),
                targetMaxLines = targetMaxLines,
                locale = locale,
                lineBreaker = lineBreaker,
            )
        }
        return if (useSp) best.sp else best.toSp()
    }
}

internal fun findDisplayFontSize(
    minValue: Float,
    maxValue: Float,
    stepValue: Float,
    fits: (Float) -> Boolean,
): Float {
    if (stepValue <= 0f || minValue >= maxValue) return maxValue
    if (fits(maxValue)) return maxValue

    val maxSteps = floor((maxValue - minValue) / stepValue).toInt()
    if (maxSteps <= 0) return minValue

    var low = 0
    var high = if (minValue + maxSteps * stepValue >= maxValue) maxSteps - 1 else maxSteps
    var best = 0
    while (low <= high) {
        val mid = (low + high) ushr 1
        if (fits(minValue + mid * stepValue)) {
            best = mid
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    return minValue + best * stepValue
}

internal fun resolveTargetMaxLines(text: String, maxLines: Int): Int {
    val explicitLines = text.count { it == '\n' } + 1
    return if (explicitLines > 1) minOf(maxLines, explicitLines) else maxLines
}

internal fun doesDisplayLayoutFit(
    text: String,
    layoutResult: TextLayoutResult,
    targetMaxLines: Int,
    locale: Locale = Locale.getDefault(),
    lineBreaker: Lazy<BreakIterator>? = null,
): Boolean {
    if (layoutResult.hasVisualOverflow) return false
    val lineCount = layoutResult.lineCount
    if (lineCount > 0 && layoutResult.isLineEllipsized(lineCount - 1)) return false
    if (lineCount > targetMaxLines) return false
    return !hasMidWordWrap(text, layoutResult, locale, lineBreaker)
}

internal fun hasMidWordWrap(
    text: String,
    layoutResult: TextLayoutResult,
    locale: Locale = Locale.getDefault(),
    lineBreaker: Lazy<BreakIterator>? = null,
): Boolean {
    if (layoutResult.lineCount <= 1 || text.isEmpty()) return false
    var localBreaker: BreakIterator? = null
    for (lineIndex in 1 until layoutResult.lineCount) {
        val start = layoutResult.getLineStart(lineIndex)
        if (start in 1 until text.length && text[start - 1].isLetterOrDigit() && text[start].isLetterOrDigit()) {
            val breaker = lineBreaker?.value
                ?: localBreaker
                ?: BreakIterator.getLineInstance(locale).apply { setText(text) }.also { localBreaker = it }
            if (!breaker.isBoundary(start)) {
                return true
            }
        }
    }
    return false
}

@Composable
fun Display34(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
) {
    Text(
        text = text,
        style = AppTextStyles.Display34.merge(
            color = color,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun Headline(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
) {
    Text(
        text = text.toUpperCase(),
        style = AppTextStyles.Headline.merge(
            color = color,
            textAlign = textAlign,
        ),
        modifier = modifier
    )
}

@Composable
fun Headline20(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    Text(
        text = text,
        style = AppTextStyles.Headline.merge(
            fontSize = 20.sp,
            lineHeight = 20.sp,
            letterSpacing = (-.5).sp,
            color = color,
        ),
        modifier = modifier
    )
}

@Composable
fun Headline24(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    Text(
        text = text.toUpperCase(),
        style = AppTextStyles.Headline.merge(
            fontSize = 24.sp,
            lineHeight = 24.sp,
            color = color,
        ),
        modifier = modifier
    )
}

@Composable
fun Title(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
    textAlign: TextAlign = TextAlign.Unspecified,
    style: TextStyle = AppTextStyles.Title,
) {
    Text(
        text = text,
        maxLines = maxLines,
        overflow = overflow,
        style = style.merge(
            color = color,
            textAlign = textAlign,
        ),
        modifier = modifier
    )
}

@Composable
fun Subtitle(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
    style: TextStyle = AppTextStyles.Subtitle,
) {
    Text(
        text = text,
        style = style.merge(
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun BodyM(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    style: TextStyle = AppTextStyles.BodyM,
) {
    BodyM(
        text = AnnotatedString(text),
        style = style,
        letterSpacing = letterSpacing,
        color = color,
        modifier = modifier,
        textAlign = textAlign,
        maxLines = maxLines,
        minLines = minLines,
        overflow = overflow,
    )
}

@Composable
fun BodyM(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    style: TextStyle = AppTextStyles.BodyM,
) {
    Text(
        text = text,
        style = style.merge(
            letterSpacing = letterSpacing,
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        minLines = minLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun BodyMSB(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    textAlign: TextAlign = TextAlign.Start,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    style: TextStyle = AppTextStyles.BodyMSB,
) {
    BodyMSB(
        text = AnnotatedString(text),
        style = style,
        letterSpacing = letterSpacing,
        color = color,
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier,
        textAlign = textAlign,
    )
}

@Composable
fun BodyMSB(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    textAlign: TextAlign = TextAlign.Start,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    style: TextStyle = AppTextStyles.BodyMSB,
) {
    Text(
        text = text,
        style = style.merge(
            letterSpacing = letterSpacing,
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun BodyMB(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    textAlign: TextAlign = TextAlign.Start,
) {
    Text(
        text = text,
        style = AppTextStyles.BodyMB.merge(
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun BodyS(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    style: TextStyle = AppTextStyles.BodyS,
) {
    BodyS(
        text = AnnotatedString(text),
        style = style,
        letterSpacing = letterSpacing,
        color = color,
        textAlign = textAlign,
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun BodyS(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    style: TextStyle = AppTextStyles.BodyS,
) {
    Text(
        text = text,
        style = style.merge(
            letterSpacing = letterSpacing,
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun BodySSB(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    style: TextStyle = AppTextStyles.BodySSB,
) {
    BodySSB(
        text = AnnotatedString(text),
        style = style,
        color = color,
        modifier = modifier,
        maxLines = maxLines,
        overflow = overflow,
    )
}

@Composable
fun BodySSB(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    style: TextStyle = AppTextStyles.BodySSB,
) {
    Text(
        text = text,
        style = style.merge(
            color = color,
        ),
        modifier = modifier,
        maxLines = maxLines,
        overflow = overflow,
    )
}

@Composable
fun BodySB(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
) {
    Text(
        text = text,
        style = AppTextStyles.BodySB.merge(
            color = color,
            textAlign = textAlign,
        ),
        modifier = modifier
    )
}

@Composable
fun Text13Up(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
) {
    Text(
        text = text.uppercase(),
        style = AppTextStyles.CaptionM.merge(
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun Caption(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
) {
    Text(
        text = text,
        style = AppTextStyles.Caption.merge(
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun CaptionM(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
) {
    Text(
        text = text,
        style = AppTextStyles.CaptionM.merge(
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun CaptionB(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    lineHeight: TextUnit = TextUnit.Unspecified,
    style: TextStyle = AppTextStyles.CaptionB,
) {
    CaptionB(
        text = AnnotatedString(text),
        style = style,
        modifier = modifier,
        color = color,
        textAlign = textAlign,
        maxLines = maxLines,
        overflow = overflow,
        letterSpacing = letterSpacing,
        lineHeight = lineHeight,
    )
}

@Composable
fun CaptionB(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    lineHeight: TextUnit = TextUnit.Unspecified,
    style: TextStyle = AppTextStyles.CaptionB,
) {
    Text(
        text = text,
        style = style.merge(
            letterSpacing = letterSpacing,
            lineHeight = lineHeight,
            color = color,
            textAlign = textAlign,
        ),
        modifier = modifier,
        maxLines = maxLines,
        overflow = overflow,
    )
}

@Composable
fun Caption13Up(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    style: TextStyle = AppTextStyles.CaptionM,
) {
    Text(
        text = text.uppercase(),
        style = style.merge(
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}

@Composable
fun Footnote(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Colors.White32,
    textAlign: TextAlign = TextAlign.Start,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = if (maxLines == 1) TextOverflow.Ellipsis else TextOverflow.Clip,
) {
    Text(
        text = text,
        style = AppTextStyles.FootnoteM.merge(
            color = color,
            textAlign = textAlign,
        ),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier
    )
}
