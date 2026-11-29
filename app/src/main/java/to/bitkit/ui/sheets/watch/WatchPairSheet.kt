package to.bitkit.ui.sheets.watch

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.tooling.preview.Preview
import to.bitkit.R
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.SheetIntro
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent

/**
 * The timed sheet that offers to pair a connected watch that has Bitkit. Pair opens the Watch sheet on a pairing,
 * which shows the code on both screens and asks for the PIN before it sends a wallet; Later closes it.
 */
@Composable
fun WatchPairSheet(
    onPair: () -> Unit,
    onLater: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SheetIntro(
        navTitle = stringResource(R.string.settings__watch__nav_title),
        title = stringResource(R.string.settings__watch__pair_prompt_title).withAccent(accentColor = Colors.Brand),
        description = AnnotatedString(stringResource(R.string.settings__watch__pair_prompt_text)),
        image = R.drawable.ic_watch,
        imageTint = Colors.Brand,
        continueText = stringResource(R.string.settings__watch__pair_confirm),
        onContinue = onPair,
        cancelText = stringResource(R.string.common__later),
        onCancel = onLater,
        testTag = "PairedWatchPrompt",
        cancelTestTag = "PairedWatchPromptLater",
        continueTestTag = "PairedWatchPromptPair",
        modifier = modifier.sheetHeight(isModal = true)
    )
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            WatchPairSheet(onPair = {}, onLater = {})
        }
    }
}
