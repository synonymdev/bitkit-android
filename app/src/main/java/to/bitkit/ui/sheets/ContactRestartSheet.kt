package to.bitkit.ui.sheets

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

/** Starts contact payments again after their server lost the account. It closes by itself once they work again. */
@Composable
fun ContactRestartSheet(
    onLater: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ContactRestartViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    Content(
        uiState = uiState,
        onLater = onLater,
        onRestart = viewModel::onClickRestart,
        onOpenRing = viewModel::onClickOpenRing,
        modifier = modifier.sheetHeight(isModal = true)
    )
}

@Composable
private fun Content(
    uiState: ContactRestartUiState,
    modifier: Modifier = Modifier,
    onLater: () -> Unit = {},
    onRestart: () -> Unit = {},
    onOpenRing: () -> Unit = {},
) {
    val isInRing = uiState.isInRing
    SheetIntro(
        navTitle = stringResource(R.string.other__contact_restart__nav_title),
        title = stringResource(R.string.other__contact_restart__title).withAccent(accentColor = Colors.Yellow),
        description = AnnotatedString(
            stringResource(
                if (isInRing) R.string.other__contact_restart__text_ring else R.string.other__contact_restart__text
            )
        ),
        image = R.drawable.exclamation_mark,
        continueText = stringResource(
            if (isInRing) R.string.other__contact_restart__open_ring else R.string.other__contact_restart__continue
        ),
        onContinue = if (isInRing) onOpenRing else onRestart,
        continueLoading = uiState.isRunning,
        cancelText = stringResource(R.string.common__later),
        onCancel = onLater,
        testTag = "ContactRestartSheet",
        modifier = modifier
    )
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(uiState = ContactRestartUiState(isStopped = true), modifier = Modifier.sheetHeight(isModal = true))
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewRunning() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = ContactRestartUiState(isStopped = true, isRunning = true),
                modifier = Modifier.sheetHeight(isModal = true)
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewInRing() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = ContactRestartUiState(isStopped = true, isInRing = true),
                modifier = Modifier.sheetHeight(isModal = true)
            )
        }
    }
}
