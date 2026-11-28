package to.bitkit.ui.settings.watch

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import to.bitkit.R
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.Title
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.wearlink.KeyLevel

@Composable
fun WatchSettingsScreen(
    onBack: () -> Unit,
    onPairClick: () -> Unit,
    viewModel: WatchSettingsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose {}
    }
    Content(
        uiState = uiState,
        onBack = onBack,
        onPairClick = onPairClick,
        onUnpairClick = viewModel::onUnpairClick,
        onEraseClick = viewModel::onEraseClick,
        onStopWaitingClick = viewModel::onStopWaitingClick,
        onDialogConfirm = viewModel::onDialogConfirm,
        onDialogDismiss = viewModel::onDialogDismiss,
    )
}

@Composable
private fun Content(
    uiState: WatchSettingsUiState,
    onBack: () -> Unit = {},
    onPairClick: () -> Unit = {},
    onUnpairClick: () -> Unit = {},
    onEraseClick: () -> Unit = {},
    onStopWaitingClick: () -> Unit = {},
    onDialogConfirm: () -> Unit = {},
    onDialogDismiss: () -> Unit = {},
) {
    ScreenColumn(modifier = Modifier.testTag("PairedWatchScreen")) {
        AppTopBar(
            titleText = stringResource(R.string.settings__watch__nav_title),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            VerticalSpacer(16.dp)
            val paired = uiState.paired
            when {
                paired != null -> Paired(
                    watch = paired,
                    onUnpairClick = onUnpairClick,
                    onEraseClick = onEraseClick,
                    onStopWaitingClick = onStopWaitingClick,
                )
                else -> Unpaired(uiState = uiState, onPairClick = onPairClick)
            }
            VerticalSpacer(16.dp)
        }
    }

    uiState.dialog?.let { dialog ->
        val isErase = dialog == WatchRemoveDialog.Erase
        AppAlertDialog(
            title = stringResource(
                if (isErase) R.string.settings__watch__erase_title else R.string.settings__watch__unpair_title,
            ),
            text = stringResource(
                if (isErase) R.string.settings__watch__erase_text else R.string.settings__watch__unpair_text,
            ),
            confirmText = stringResource(
                if (isErase) R.string.settings__watch__erase_confirm else R.string.settings__watch__unpair,
            ),
            confirmTextColor = if (isErase) Colors.Red else Colors.Brand,
            onConfirm = onDialogConfirm,
            onDismiss = onDialogDismiss,
            modifier = Modifier.testTag("PairedWatchRemoveDialog")
        )
    }
}

@Composable
private fun Unpaired(
    uiState: WatchSettingsUiState,
    onPairClick: () -> Unit,
) {
    val connected = uiState.connected
    val text = when {
        uiState.isLoading -> stringResource(R.string.settings__watch__looking)
        connected == null -> stringResource(R.string.settings__watch__no_watch)
        !connected.canPair -> stringResource(R.string.settings__watch__no_app).replace("{name}", connected.name)
        else -> stringResource(R.string.settings__watch__ready).replace("{name}", connected.name)
    }
    BodyM(
        text = text,
        color = Colors.White64,
        modifier = Modifier.testTag("PairedWatchStatus")
    )
    VerticalSpacer(32.dp)
    PrimaryButton(
        text = stringResource(R.string.settings__watch__pair_button),
        onClick = onPairClick,
        enabled = connected?.canPair == true,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("PairedWatchPair")
    )
}

@Composable
private fun Paired(
    watch: PairedWatch,
    onUnpairClick: () -> Unit,
    onEraseClick: () -> Unit,
    onStopWaitingClick: () -> Unit,
) {
    Title(text = watch.name, modifier = Modifier.testTag("PairedWatchName"))
    VerticalSpacer(16.dp)
    BodyMSB(
        text = stringResource(R.string.settings__watch__full_wallet),
        modifier = Modifier.testTag("PairedWatchFullWallet")
    )
    VerticalSpacer(8.dp)
    BodyM(
        text = stringResource(
            when (watch.keyLevel) {
                KeyLevel.StrongBox -> R.string.settings__watch__key_strongbox
                KeyLevel.TrustedEnvironment -> R.string.settings__watch__key_tee
                null -> R.string.settings__watch__key_unverified
            },
        ),
        color = Colors.White64,
        modifier = Modifier.testTag("PairedWatchKeyLevel")
    )
    VerticalSpacer(8.dp)
    BodyM(
        text = stringResource(
            if (watch.isSettingsUpToDate) {
                R.string.settings__watch__settings_synced
            } else {
                R.string.settings__watch__settings_pending
            },
        ),
        color = Colors.White64,
        modifier = Modifier.testTag("PairedWatchSettingsState")
    )
    VerticalSpacer(32.dp)
    if (watch.isRemoving) {
        BodyM(
            text = stringResource(
                if (watch.isErasing) {
                    R.string.settings__watch__erase_pending
                } else {
                    R.string.settings__watch__unpair_pending
                },
            ),
            color = Colors.White64,
            modifier = Modifier.testTag("PairedWatchRemovePending")
        )
        VerticalSpacer(16.dp)
        SecondaryButton(
            text = stringResource(R.string.settings__watch__stop_waiting),
            onClick = onStopWaitingClick,
            modifier = Modifier.fillMaxWidth(),
            testTag = "PairedWatchStopWaiting",
        )
        return
    }
    SecondaryButton(
        text = stringResource(R.string.settings__watch__unpair),
        onClick = onUnpairClick,
        modifier = Modifier.fillMaxWidth(),
        testTag = "PairedWatchUnpair",
    )
    VerticalSpacer(16.dp)
    SecondaryButton(
        text = stringResource(R.string.settings__watch__erase),
        onClick = onEraseClick,
        modifier = Modifier.fillMaxWidth(),
        testTag = "PairedWatchErase",
    )
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewUnpaired() {
    AppThemeSurface {
        Content(
            uiState = WatchSettingsUiState(
                isLoading = false,
                connected = ConnectedWatch("Pixel Watch 3", canPair = true),
            ),
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewPaired() {
    AppThemeSurface {
        Content(
            uiState = WatchSettingsUiState(
                isLoading = false,
                paired = PairedWatch(
                    name = "Pixel Watch 3",
                    keyLevel = KeyLevel.StrongBox,
                    isSettingsUpToDate = false,
                    isRemoving = false,
                    isErasing = false,
                ),
            ),
        )
    }
}
