package to.bitkit.ui.sheets.hardware

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import kotlinx.serialization.Serializable
import to.bitkit.R
import to.bitkit.ext.isBluetoothEnabled
import to.bitkit.ext.startActivityAppSettings
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.Toast
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.components.SheetSize
import to.bitkit.ui.components.modelNameRes
import to.bitkit.ui.navigateTo
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.utils.ScreenDeepLinks
import to.bitkit.ui.utils.composableWithDefaultTransitions
import to.bitkit.utils.Logger
import to.bitkit.viewmodels.AppViewModel

private const val TAG = "HardwareSheet"

/** Runtime nearby-devices permissions needed to BLE-scan: SCAN + CONNECT on Android 12+, else fine location. */
private val bluetoothPermissions: List<String>
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
    } else {
        listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
    }

/**
 * Entry point for the hardware-wallet connect flow opened from the home suggestion card and the
 * Hardware Wallets settings Add button. Hosts the four connect steps (Intro -> Searching -> Found
 * -> Paired) plus the Pair Device step shown when the device asks for its one-time pairing code.
 * Continuing from the intro starts USB discovery immediately; Bluetooth discovery is included once
 * the nearby-devices permission is granted and Bluetooth is turned on.
 */
@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun HardwareSheet(
    sheet: Sheet.Hardware,
    appViewModel: AppViewModel,
    onFinish: () -> Unit = {},
    viewModel: HwConnectViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var showBlePermissionDialog by remember { mutableStateOf(false) }
    var blePermissionRequested by remember { mutableStateOf(false) }

    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (context.isBluetoothEnabled) viewModel.setBluetoothScanningEnabled()
    }

    val errorTitle = stringResource(R.string.common__error)
    val bluetoothEnableError = stringResource(R.string.hardware__bluetooth_enable_error)
    val enableBleScanning: () -> Unit = {
        if (context.isBluetoothEnabled) {
            viewModel.setBluetoothScanningEnabled()
        } else {
            runCatching { enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                .onFailure {
                    Logger.warn("Failed to request enabling Bluetooth", it, context = TAG)
                    appViewModel.toast(
                        type = Toast.ToastType.ERROR,
                        title = errorTitle,
                        description = bluetoothEnableError,
                    )
                }
        }
    }
    val blePermissions = rememberMultiplePermissionsState(bluetoothPermissions) { results ->
        if (results.isNotEmpty() && results.values.all { it }) {
            enableBleScanning()
        } else {
            showBlePermissionDialog = true
        }
    }
    val requestBleAccess: () -> Unit = {
        when {
            blePermissions.allPermissionsGranted -> enableBleScanning()
            blePermissionRequested && !blePermissions.shouldShowRationale -> showBlePermissionDialog = true
            else -> {
                blePermissionRequested = true
                blePermissions.launchMultiplePermissionRequest()
            }
        }
    }
    val onIntroContinue: () -> Unit = {
        val includeBluetooth = blePermissions.allPermissionsGranted && context.isBluetoothEnabled
        viewModel.onIntroContinue(includeBluetooth = includeBluetooth)
        if (!includeBluetooth) {
            requestBleAccess()
        }
    }

    DisposableEffect(Unit) {
        onDispose { viewModel.resetState() }
    }

    ConnectEffectHandler(
        viewModel = viewModel,
        navController = navController,
        appViewModel = appViewModel,
        onFinish = onFinish,
    )

    LaunchedEffect(sheet.route) {
        if (sheet.route is HardwareRoute.PairCode) {
            navController.navigateTo(sheet.route)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .sheetHeight(SheetSize.LARGE)
            .testTag("HardwareWalletSheet")
    ) {
        NavHost(
            navController = navController,
            startDestination = sheet.route,
        ) {
            composableWithDefaultTransitions<HardwareRoute.Intro> {
                HwIntroSheet(
                    onContinue = onIntroContinue,
                    onCancel = appViewModel::hideSheet,
                )
            }
            composableWithDefaultTransitions<HardwareRoute.Searching> {
                HwSearchingSheet(
                    errorMessage = uiState.errorMessage,
                    onUseQrCode = viewModel::onUseQrCode,
                    onCancel = appViewModel::hideSheet,
                )
            }
            composableWithDefaultTransitions<HardwareRoute.QrScan> {
                HwQrScanSheet(
                    uiState = uiState,
                    onScan = viewModel::onQrScanned,
                    onPinReplyDone = viewModel::onQrPinReplyDone,
                    onCancel = appViewModel::hideSheet,
                )
            }
            composableWithDefaultTransitions<HardwareRoute.Found> { backStackEntry ->
                val route = backStackEntry.toRoute<HardwareRoute.Found>()
                LaunchedEffect(route.deviceId, route.deviceModel, route.vendor) {
                    viewModel.onFoundRoute(
                        deviceId = route.deviceId,
                        deviceModel = route.deviceModel,
                        vendor = route.vendor,
                    )
                }
                val deviceModel = uiState.deviceModel.ifBlank {
                    route.deviceModel.ifBlank { stringResource(route.vendor.modelNameRes()) }
                }
                HwFoundSheet(
                    deviceModel = deviceModel,
                    vendor = uiState.vendor,
                    isConnecting = uiState.isConnecting,
                    isUnlocking = uiState.isUnlocking,
                    errorMessage = uiState.errorMessage,
                    onConnect = { viewModel.onConnectClick(route.deviceId) },
                    onCancel = {
                        viewModel.cancelConnect()
                        appViewModel.hideSheet()
                    },
                )
            }
            composableWithDefaultTransitions<HardwareRoute.Paired> {
                HwPairedSheet(
                    uiState = uiState,
                    onLabelChange = viewModel::onLabelChange,
                    onPassphrase = viewModel::onPassphraseClick,
                    onFinish = viewModel::onFinishClick,
                )
            }
            composableWithDefaultTransitions<HardwareRoute.Passphrase> {
                HwPassphraseSheet(
                    uiState = uiState,
                    onPassphraseChange = viewModel::onPassphraseChange,
                    onBack = {
                        viewModel.onPassphraseBack()
                        navController.popBackStack()
                    },
                    onContinue = viewModel::onPassphraseSubmit,
                )
            }
            composableWithDefaultTransitions<HardwareRoute.PassphrasePaired> {
                HwPassphrasePairedSheet(
                    uiState = uiState,
                    onLabelChange = viewModel::onLabelChange,
                    onPassphrase = viewModel::onPassphraseClick,
                    onFinish = viewModel::onFinishClick,
                )
            }
            composableWithDefaultTransitions<HardwareRoute.PairCode> { backStackEntry ->
                val route = backStackEntry.toRoute<HardwareRoute.PairCode>()
                HwPairCodeSheet(
                    requestId = route.requestId,
                    onSubmit = appViewModel::submitPairingCode,
                    onCancel = appViewModel::cancelPairingCode,
                )
            }
        }
    }

    BackHandler {
        viewModel.cancelConnect()
        appViewModel.hideSheet()
    }

    if (showBlePermissionDialog) {
        AppAlertDialog(
            title = stringResource(R.string.hardware__bluetooth_permission_title),
            text = stringResource(R.string.hardware__bluetooth_permission_text),
            confirmText = stringResource(R.string.hardware__bluetooth_permission_settings),
            onConfirm = {
                showBlePermissionDialog = false
                context.startActivityAppSettings()
            },
            onDismiss = { showBlePermissionDialog = false },
        )
    }
}

@Composable
private fun ConnectEffectHandler(
    viewModel: HwConnectViewModel,
    navController: NavHostController,
    appViewModel: AppViewModel,
    onFinish: () -> Unit,
) {
    LaunchedEffect(Unit) {
        viewModel.effects.collect { effect ->
            when (effect) {
                HwConnectEffect.NavigateToSearching -> navController.navigateTo(HardwareRoute.Searching)
                HwConnectEffect.NavigateToQrScan -> navController.navigateTo(HardwareRoute.QrScan)
                is HwConnectEffect.NavigateToFound -> navController.navigateTo(
                    HardwareRoute.Found(
                        deviceId = effect.deviceId,
                        deviceModel = effect.deviceModel,
                        vendor = effect.vendor,
                    ),
                )
                is HwConnectEffect.NavigateToPairCode -> navController.navigateTo(
                    HardwareRoute.PairCode(requestId = effect.requestId),
                )
                HwConnectEffect.NavigateToPaired -> navController.navigateTo(HardwareRoute.Paired)
                HwConnectEffect.NavigateToPassphrase -> navController.navigateTo(HardwareRoute.Passphrase)
                HwConnectEffect.NavigateToPassphrasePaired ->
                    navController.navigateTo(HardwareRoute.PassphrasePaired)
                HwConnectEffect.Dismiss -> appViewModel.hideSheet()
                HwConnectEffect.Finish -> {
                    appViewModel.hideSheet()
                    onFinish()
                }
            }
        }
    }
}

sealed interface HardwareRoute {
    sealed interface DeepLinkStart : HardwareRoute

    sealed interface InternalOnly : HardwareRoute

    @Serializable
    data object Intro : DeepLinkStart

    @Serializable
    data object Searching : InternalOnly

    @Serializable
    data class Found(
        val deviceId: String? = null,
        val deviceModel: String = "",
        val vendor: HwWalletVendor = HwWalletVendor.TREZOR,
    ) : InternalOnly

    /** A Jade in QR mode: scan its xpub QR code instead of connecting. */
    @Serializable
    data object QrScan : InternalOnly

    @Serializable
    data object Paired : InternalOnly

    @Serializable
    data object Passphrase : InternalOnly

    @Serializable
    data object PassphrasePaired : InternalOnly

    @Serializable
    data class PairCode(val requestId: Long) : InternalOnly

    companion object {
        private val DEEP_LINK_STARTS: List<DeepLinkStart> = listOf(
            Intro,
        )

        fun fromDeepLink(path: String): DeepLinkStart? =
            ScreenDeepLinks.matchStart(path, Intro, DEEP_LINK_STARTS)
    }
}
