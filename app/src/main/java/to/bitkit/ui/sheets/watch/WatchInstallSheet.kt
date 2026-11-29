package to.bitkit.ui.sheets.watch

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.tooling.preview.Preview
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import to.bitkit.R
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.SheetIntro
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent

/**
 * The timed sheet that offers once to install Bitkit on a connected watch that has none. Install closes it only once
 * the listing opened on the watch; Later and any other dismissal close it for good.
 */
@Composable
fun WatchInstallSheet(
    onDismiss: () -> Unit,
    viewModel: WatchInstallViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    Content(
        watchName = uiState.watchName,
        onInstall = { viewModel.onInstallClick(onDismiss) },
        onLater = onDismiss,
    )
}

@Composable
private fun Content(
    watchName: String?,
    modifier: Modifier = Modifier,
    onInstall: () -> Unit = {},
    onLater: () -> Unit = {},
) {
    val name = watchName ?: stringResource(R.string.settings__watch__nav_title)
    SheetIntro(
        navTitle = stringResource(R.string.settings__watch__nav_title),
        title = stringResource(R.string.settings__watch__install_title).withAccent(accentColor = Colors.Brand),
        description = AnnotatedString(stringResource(R.string.settings__watch__install_text).replace("{name}", name)),
        image = R.drawable.ic_watch,
        imageTint = Colors.Brand,
        continueText = stringResource(R.string.settings__watch__install_button),
        onContinue = onInstall,
        cancelText = stringResource(R.string.common__later),
        onCancel = onLater,
        testTag = "WatchInstallSheet",
        cancelTestTag = "WatchInstallLater",
        continueTestTag = "WatchInstallConfirm",
        modifier = modifier.sheetHeight(isModal = true)
    )
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(watchName = "Pixel Watch 3")
        }
    }
}
