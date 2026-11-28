package to.bitkit.ui.settings.watch

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import to.bitkit.R
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.AuthCheckView
import to.bitkit.ui.components.BiometricsView
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.HorizontalSpacer
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.settingsViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberBiometricAuthSupported

/** The phone's own check before a wallet is sent to a watch: the same one the app's other protected actions use. */
private enum class LocalAuth { None, AuthCheck, Biometrics }

/**
 * The phone's side of a pairing with a watch. Both screens show one code; this one's Pair button says they match.
 * For a watch without a wallet the button first runs the phone's PIN or biometric check, since confirming sends the
 * watch this phone's recovery phrase. A phone with neither set has no check to run, as when it shows the phrase.
 */
@Composable
fun WatchPairScreen(
    onBack: () -> Unit,
    viewModel: WatchPairViewModel = hiltViewModel(),
) {
    val app = appViewModel ?: return
    val settings = settingsViewModel ?: return
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isPinEnabled by settings.isPinEnabled.collectAsStateWithLifecycle()
    val isBiometricEnabled by settings.isBiometricEnabled.collectAsStateWithLifecycle()
    val isBiometrySupported = rememberBiometricAuthSupported()
    var auth by remember { mutableStateOf(LocalAuth.None) }

    Box(modifier = Modifier.fillMaxSize()) {
        Content(
            step = uiState.step,
            onBack = onBack,
            onCancel = {
                viewModel.onCancel()
                onBack()
            },
            onConfirm = { sendsWallet ->
                auth = when {
                    !sendsWallet -> LocalAuth.None
                    isPinEnabled -> LocalAuth.AuthCheck
                    isBiometricEnabled && isBiometrySupported -> LocalAuth.Biometrics
                    else -> LocalAuth.None
                }
                if (auth == LocalAuth.None) viewModel.onConfirm(isAuthenticated = sendsWallet)
            },
        )
        when (auth) {
            LocalAuth.None -> Unit
            LocalAuth.AuthCheck -> AuthCheckView(
                appViewModel = app,
                settingsViewModel = settings,
                onSuccess = {
                    auth = LocalAuth.None
                    viewModel.onConfirm(isAuthenticated = true)
                },
                onBack = { auth = LocalAuth.None },
            )
            LocalAuth.Biometrics -> BiometricsView(
                onSuccess = {
                    auth = LocalAuth.None
                    viewModel.onConfirm(isAuthenticated = true)
                },
                onFailure = { auth = LocalAuth.None },
            )
        }
    }
}

@Composable
private fun Content(
    step: WatchPairStep,
    onBack: () -> Unit = {},
    onCancel: () -> Unit = {},
    onConfirm: (Boolean) -> Unit = {},
) {
    ScreenColumn(modifier = Modifier.testTag("PairedWatchPairScreen")) {
        AppTopBar(
            titleText = stringResource(R.string.settings__watch__pair_title),
            onBackClick = onBack,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp)
        ) {
            VerticalSpacer(16.dp)
            when (step) {
                WatchPairStep.Connecting ->
                    Message(R.string.settings__watch__pair_connecting, "PairedWatchPairConnecting")
                WatchPairStep.Sending -> Message(R.string.settings__watch__pair_sending, "PairedWatchPairSending")
                WatchPairStep.Done -> Message(R.string.settings__watch__pair_done, "PairedWatchPairDone")
                is WatchPairStep.Failed -> Message(step.message, "PairedWatchPairError")
                is WatchPairStep.Code -> Code(step)
            }
            FillHeight()
            when (step) {
                is WatchPairStep.Code -> CodeButtons(step = step, onCancel = onCancel, onConfirm = onConfirm)
                WatchPairStep.Done, is WatchPairStep.Failed -> PrimaryButton(
                    text = stringResource(R.string.common__ok),
                    onClick = onBack,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("PairedWatchPairClose")
                )
                WatchPairStep.Connecting -> SecondaryButton(
                    text = stringResource(R.string.common__cancel),
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "PairedWatchCodeCancel",
                )
                WatchPairStep.Sending -> Unit
            }
            VerticalSpacer(16.dp)
        }
    }
}

@Composable
private fun Code(step: WatchPairStep.Code) {
    BodyM(
        text = stringResource(R.string.settings__watch__pair_code_text).replace("{name}", step.watchName),
        color = Colors.White64,
    )
    VerticalSpacer(32.dp)
    Display(
        text = step.code,
        modifier = Modifier.testTag("PairedWatchCode")
    )
    VerticalSpacer(32.dp)
    if (step.sendsWallet) {
        BodyMSB(
            text = stringResource(R.string.settings__watch__pair_sends_wallet),
            modifier = Modifier.testTag("PairedWatchSendsWallet")
        )
        VerticalSpacer(8.dp)
    }
    if (step.sendsWallet && !step.isVerified) {
        // Only a debug build gets this far with an unverified watch, so the line is not localized.
        BodyM(
            text = "Debug build: this watch's secure hardware was not verified.",
            color = Colors.Red,
            modifier = Modifier.testTag("PairedWatchUnverified")
        )
        VerticalSpacer(8.dp)
    }
    if (step.isConfirmed) {
        BodyM(
            text = stringResource(R.string.settings__watch__pair_waiting),
            color = Colors.White64,
            modifier = Modifier.testTag("PairedWatchPairWaiting")
        )
    }
}

@Composable
private fun CodeButtons(
    step: WatchPairStep.Code,
    onCancel: () -> Unit,
    onConfirm: (Boolean) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth()) {
        SecondaryButton(
            text = stringResource(R.string.common__cancel),
            onClick = onCancel,
            modifier = Modifier.weight(1f),
            testTag = "PairedWatchCodeCancel",
        )
        HorizontalSpacer(16.dp)
        PrimaryButton(
            text = stringResource(R.string.settings__watch__pair_confirm),
            onClick = { onConfirm(step.sendsWallet) },
            enabled = !step.isConfirmed,
            modifier = Modifier
                .weight(1f)
                .testTag("PairedWatchCodeConfirm")
        )
    }
}

@Composable
private fun Message(
    text: Int,
    testTag: String,
) {
    BodyM(
        text = stringResource(text),
        color = Colors.White64,
        modifier = Modifier.testTag(testTag)
    )
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewCode() {
    AppThemeSurface {
        Content(
            step = WatchPairStep.Code(
                code = "048213",
                watchName = "Pixel Watch 3",
                sendsWallet = true,
                isVerified = true,
                isConfirmed = false,
            ),
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewFailed() {
    AppThemeSurface {
        Content(step = WatchPairStep.Failed(R.string.settings__watch__error_different_wallet))
    }
}
