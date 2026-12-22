package to.bitkit.ui.components

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import to.bitkit.R
import to.bitkit.ui.appViewModel
import to.bitkit.ui.screens.wallets.send.SendPinCheckScreen
import to.bitkit.ui.utils.rememberBiometricAuthSupported

@Composable
internal fun PaymentAuthentication(
    useBiometrics: Boolean,
    onCancel: () -> Unit,
    onVerify: () -> Unit,
    modifier: Modifier = Modifier,
    @StringRes pinDescriptionRes: Int = R.string.security__pin_send,
) {
    val canUseBiometrics = appViewModel?.canUseBiometrics?.collectAsStateWithLifecycle()?.value == true
    val supported = rememberBiometricAuthSupported() && canUseBiometrics
    var fallbackToPin by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        if (useBiometrics && supported && !fallbackToPin) {
            BiometricsView(onSuccess = onVerify, onFailure = { fallbackToPin = true })
        } else {
            SendPinCheckScreen(onBack = onCancel, onSuccess = onVerify, descriptionRes = pinDescriptionRes)
        }
    }
}
