package to.bitkit.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.Colors

/** Width fraction used by intro sheet artwork. */
const val SHEET_INTRO_IMAGE_WIDTH_FRACTION = 0.8f

/** The size of a one-colour icon that stands in for intro sheet artwork, centred in the artwork's slot. */
private val SHEET_INTRO_ICON_SIZE = 160.dp

/** The space above the title. */
private val SHEET_INTRO_TITLE_SPACE = 32.dp

/**
 * A one-colour [icon] that stands in for intro sheet artwork where none exists, enlarged and centred in the artwork's
 * slot, in Brand orange, as the intro sheets' accented titles.
 */
@Composable
fun ColumnScope.SheetIntroIcon(
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
    ) {
        Image(
            painter = painterResource(icon),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            colorFilter = ColorFilter.tint(Colors.Brand),
            modifier = modifier.size(SHEET_INTRO_ICON_SIZE)
        )
    }
}

/**
 * An intro sheet with its buttons pinned at the bottom. Where the sheet is too short, the artwork shrinks first, then
 * the title and description scroll above the buttons. Where that leaves no line of text in sight, all of it scrolls.
 */
@Composable
fun SheetIntro(
    navTitle: String,
    title: AnnotatedString,
    description: AnnotatedString,
    @DrawableRes image: Int,
    continueText: String,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
    continueLoading: Boolean = false,
    cancelText: String? = null,
    onCancel: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    testTag: String = "SheetIntro",
    cancelTestTag: String = "${testTag}Cancel",
    continueTestTag: String = "${testTag}Continue",
    isImageIcon: Boolean = false,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .testTag(testTag)
    ) {
        SheetTopBar(navTitle, onBack = onBack)

        BoxWithConstraints {
            // The buttons are as tall wherever they are, so this can't flip back and forth.
            var buttonsHeight by remember { mutableStateOf(0.dp) }
            // The tallest the main one was with this label, as a loading spinner may be lower.
            var continueHeight by remember(maxWidth, continueText) { mutableStateOf(0.dp) }
            val density = LocalDensity.current
            val titleLine = with(density) { AppTextStyles.Display.lineHeight.toDp() }
            val isPinned = maxHeight >= buttonsHeight + SHEET_INTRO_TITLE_SPACE + titleLine
            val buttons = @Composable {
                Column(
                    modifier = Modifier.onSizeChanged { buttonsHeight = with(density) { it.height.toDp() } }
                ) {
                    VerticalSpacer(32.dp)
                    SheetIntroButtons(
                        continueText = continueText,
                        onContinue = onContinue,
                        continueLoading = continueLoading,
                        cancelText = cancelText,
                        onCancel = onCancel,
                        testTag = "${testTag}Buttons",
                        cancelTestTag = cancelTestTag,
                        continueTestTag = continueTestTag,
                        continueModifier = Modifier
                            .onSizeChanged {
                                continueHeight = maxOf(continueHeight, with(density) { it.height.toDp() })
                            }
                            .heightIn(min = continueHeight),
                    )
                    VerticalSpacer(16.dp)
                }
            }

            Column(
                modifier = Modifier.padding(horizontal = 32.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    if (isImageIcon) {
                        SheetIntroIcon(icon = image, modifier = Modifier.testTag("${testTag}Image"))
                    } else {
                        Box(
                            contentAlignment = Alignment.BottomCenter,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        ) {
                            Image(
                                painter = painterResource(image),
                                contentDescription = null,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth(SHEET_INTRO_IMAGE_WIDTH_FRACTION)
                                    .heightIn(max = 320.dp)
                                    .testTag("${testTag}Image")
                            )
                        }
                    }

                    // Measured before the artwork, which gets what is left. A new text starts at its top.
                    val scrollState = key(title, description) { rememberScrollState() }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                    ) {
                        VerticalSpacer(SHEET_INTRO_TITLE_SPACE)
                        Display(
                            text = title,
                            color = Colors.White,
                            modifier = Modifier.testTag("${testTag}Title")
                        )
                        VerticalSpacer(8.dp)
                        BodyM(
                            text = description,
                            color = Colors.White64,
                            modifier = Modifier.testTag("${testTag}Description")
                        )
                        if (!isPinned) buttons()
                    }
                }
                if (isPinned) buttons()
            }
        }
    }
}

@Composable
private fun SheetIntroButtons(
    continueText: String,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
    continueLoading: Boolean = false,
    cancelText: String? = null,
    onCancel: (() -> Unit)? = null,
    testTag: String = "SheetIntroButtons",
    cancelTestTag: String = "SheetIntroCancel",
    continueTestTag: String = "SheetIntroContinue",
    continueModifier: Modifier = Modifier,
) {
    if (cancelText == null || onCancel == null) {
        PrimaryButton(
            text = continueText,
            onClick = onContinue,
            isLoading = continueLoading,
            modifier = modifier.then(continueModifier).testTag(continueTestTag)
        )
        return
    }

    ButtonPair(
        secondaryLabel = cancelText,
        primaryLabel = continueText,
        modifier = modifier.testTag(testTag),
    ) {
        SecondaryButton(
            text = cancelText,
            onClick = onCancel,
            modifier = Modifier.testTag(cancelTestTag)
        )
        PrimaryButton(
            text = continueText,
            onClick = onContinue,
            isLoading = continueLoading,
            modifier = continueModifier.testTag(continueTestTag)
        )
    }
}
