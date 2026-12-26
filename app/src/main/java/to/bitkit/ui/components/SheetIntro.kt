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
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.settings.lightning.SparkExitButtonPair
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.Colors

/** Width fraction used by intro sheet artwork. */
const val SHEET_INTRO_IMAGE_WIDTH_FRACTION = 0.8f

/** The size of a one-colour icon that stands in for intro sheet artwork, centred in the artwork's slot. */
private val SHEET_INTRO_ICON_SIZE = 160.dp

/** Below this height under the top bar, pinned buttons would squeeze out the text, so they scroll with it. */
private val SHEET_INTRO_MIN_PINNED_HEIGHT = 280.dp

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
 * the title and description scroll above the buttons. In a very short window the buttons scroll with them.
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
            // By the whole height below the top bar, not by what the buttons leave, so it can't flip back and forth.
            val isPinned = maxHeight >= SHEET_INTRO_MIN_PINNED_HEIGHT
            val buttons = @Composable {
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
                )
                VerticalSpacer(16.dp)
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

                    // Measured before the artwork, which gets what is left. A new description starts at its top.
                    val scrollState = key(description) { rememberScrollState() }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                    ) {
                        VerticalSpacer(32.dp)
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
) {
    if (cancelText == null || onCancel == null) {
        PrimaryButton(
            text = continueText,
            onClick = onContinue,
            isLoading = continueLoading,
            modifier = modifier.testTag(continueTestTag)
        )
        return
    }

    SparkExitButtonPair(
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
            modifier = Modifier.testTag(continueTestTag)
        )
    }
}
