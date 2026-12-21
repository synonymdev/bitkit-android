package to.bitkit.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.util.blockPointerInputPassthrough
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberBiometricAuthSupported
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.SettingsViewModel

@Composable
fun AuthCheckView(
    showLogoOnPin: Boolean = false,
    appViewModel: AppViewModel,
    settingsViewModel: SettingsViewModel,
    isBiometrySupported: Boolean = rememberBiometricAuthSupported(),
    requireBiometrics: Boolean = false,
    requirePin: Boolean = false,
    onSuccess: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    isResetRecovery: Boolean = false,
    onClickForgotPin: (() -> Unit)? = null,
) {
    val isBiometricsEnabled by settingsViewModel.isBiometricEnabled.collectAsStateWithLifecycle()
    val canUseBiometrics by appViewModel.canUseBiometrics.collectAsStateWithLifecycle()
    val attemptsRemaining by appViewModel.pinAttemptsRemaining.collectAsStateWithLifecycle()

    AuthCheckViewContent(
        isBiometricsEnabled = isBiometricsEnabled,
        isBiometrySupported = isBiometrySupported,
        canUseBiometrics = canUseBiometrics,
        showLogoOnPin = showLogoOnPin,
        attemptsRemaining = attemptsRemaining,
        requireBiometrics = requireBiometrics,
        requirePin = requirePin,
        isResetRecovery = isResetRecovery,
        validatePin = { pin ->
            if (isResetRecovery) appViewModel.validateRecoveryPin(pin) else appViewModel.validatePin(pin)
        },
        onSuccess = onSuccess,
        onBack = onBack,
        onClickForgotPin = onClickForgotPin ?: { appViewModel.setShowForgotPin(true) },
    )
}

@Composable
private fun AuthCheckViewContent(
    isBiometricsEnabled: Boolean,
    isBiometrySupported: Boolean,
    canUseBiometrics: Boolean,
    showLogoOnPin: Boolean,
    attemptsRemaining: Int,
    requireBiometrics: Boolean = false,
    requirePin: Boolean = false,
    isResetRecovery: Boolean = false,
    validatePin: suspend (String) -> Boolean,
    onSuccess: (() -> Unit)? = null,
    onBack: (() -> Unit)?,
    onClickForgotPin: () -> Unit,
) {
    var showBio by rememberSaveable { mutableStateOf(isBiometricsEnabled) }

    LaunchedEffect(isBiometricsEnabled) {
        showBio = isBiometricsEnabled
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .background(Colors.Black)
            .blockPointerInputPassthrough()
            .navigationBarsPadding()
    ) {
        if (canUseBiometrics && ((showBio && isBiometrySupported && !requirePin) || requireBiometrics)) {
            BiometricsView(
                onSuccess = { onSuccess?.invoke() },
                onFailure = { showBio = false },
            )
        } else {
            PinPad(
                showLogo = showLogoOnPin,
                validatePin = validatePin,
                isResetRecovery = isResetRecovery,
                attemptsRemaining = attemptsRemaining,
                allowBiometrics = canUseBiometrics && isBiometricsEnabled && isBiometrySupported && !requirePin,
                onShowBiometrics = { showBio = true },
                onSuccess = onSuccess,
                onBack = onBack,
                onClickForgotPin = onClickForgotPin,
            )
        }
    }
}

@Composable
private fun PinPad(
    showLogo: Boolean = false,
    validatePin: suspend (String) -> Boolean,
    attemptsRemaining: Int,
    isResetRecovery: Boolean,
    allowBiometrics: Boolean,
    onShowBiometrics: () -> Unit,
    onSuccess: (() -> Unit)?,
    onBack: (() -> Unit)? = null,
    onClickForgotPin: () -> Unit = {},
) {
    var pin by remember { mutableStateOf("") }
    val isLastAttempt = attemptsRemaining == 1

    val entry = pin
    LaunchedEffect(entry) {
        if (entry.length == Env.PIN_LENGTH) {
            if (validatePin(entry)) {
                onSuccess?.invoke()
            }
            pin = ""
        }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.testTag("PinPad")
    ) {
        AppTopBar(titleText = null, onBackClick = onBack)
        Box(
            contentAlignment = Alignment.BottomCenter,
            modifier = Modifier.weight(1f)
        ) {
            if (showLogo) {
                Image(
                    painter = painterResource(R.drawable.bitkit_logo),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(280.dp)
                )
            }
        }
        Subtitle(text = stringResource(R.string.security__pin_enter), modifier = Modifier.padding(bottom = 32.dp))

        if (attemptsRemaining in 1 until Env.PIN_ATTEMPTS) {
            if (isLastAttempt) {
                val warning = if (isResetRecovery) {
                    R.string.security__recovery_pin_last_attempt
                } else {
                    R.string.security__pin_last_attempt
                }
                BodyS(
                    text = stringResource(warning),
                    color = Colors.Brand,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .testTag("LastAttempt")
                )
            } else {
                BodyS(
                    text = stringResource(R.string.security__pin_attempts)
                        .replace("{attemptsRemaining}", "$attemptsRemaining"),
                    color = Colors.Brand,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .clickableAlpha { onClickForgotPin() }
                        .testTag("AttemptsRemaining")
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
        }

        if (allowBiometrics) {
            val biometricsName = stringResource(R.string.security__bio)
            PrimaryButton(
                text = stringResource(R.string.security__pin_use_biometrics)
                    .replace("{biometricsName}", biometricsName),
                onClick = onShowBiometrics,
                fullWidth = false,
                size = ButtonSize.Small,
                icon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_fingerprint),
                        contentDescription = null,
                        tint = Colors.Brand,
                        modifier = Modifier.size(16.dp)
                    )
                },
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        PinDots(
            pin = pin,
            modifier = Modifier.padding(vertical = 16.dp),
        )
        NumberPad(
            onPress = { key ->
                if (key == KEY_DELETE) {
                    if (pin.isNotEmpty()) {
                        pin = pin.dropLast(1)
                    }
                } else if (pin.length < Env.PIN_LENGTH) {
                    pin += key
                }
            },
            type = NumberPadType.SIMPLE,
            modifier = Modifier.height(310.dp),
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun PreviewBio() {
    AppThemeSurface {
        AuthCheckViewContent(
            onSuccess = {},
            onBack = {},
            isBiometricsEnabled = true,
            isBiometrySupported = true,
            canUseBiometrics = true,
            showLogoOnPin = true,
            validatePin = { true },
            attemptsRemaining = 8,
            onClickForgotPin = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun PreviewPin() {
    AppThemeSurface {
        AuthCheckViewContent(
            onSuccess = {},
            onBack = {},
            isBiometricsEnabled = false,
            isBiometrySupported = true,
            canUseBiometrics = true,
            showLogoOnPin = true,
            validatePin = { true },
            attemptsRemaining = 8,
            onClickForgotPin = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun PreviewPinAttempts() {
    AppThemeSurface {
        AuthCheckViewContent(
            onSuccess = {},
            onBack = null,
            isBiometricsEnabled = false,
            isBiometrySupported = true,
            canUseBiometrics = true,
            showLogoOnPin = false,
            validatePin = { true },
            attemptsRemaining = 6,
            onClickForgotPin = {},
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun PreviewPinAttemptLast() {
    AppThemeSurface {
        AuthCheckViewContent(
            onSuccess = {},
            onBack = {},
            isBiometricsEnabled = false,
            isBiometrySupported = true,
            canUseBiometrics = true,
            showLogoOnPin = true,
            validatePin = { true },
            attemptsRemaining = 1,
            onClickForgotPin = {},
        )
    }
}
