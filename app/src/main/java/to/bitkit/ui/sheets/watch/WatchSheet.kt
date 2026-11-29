package to.bitkit.ui.sheets.watch

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import to.bitkit.R
import to.bitkit.models.FIAT_DECIMALS
import to.bitkit.models.formatCurrency
import to.bitkit.ui.components.AuthCheckView
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.PaymentAuthorizationHost
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SheetSize
import to.bitkit.ui.components.Slider
import to.bitkit.ui.components.Title
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.settings.SettingsButtonRow
import to.bitkit.ui.components.settings.SettingsButtonValue
import to.bitkit.ui.components.settings.SettingsSwitchRow
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.settingsViewModel
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.wearlink.KeyLevel
import java.math.BigDecimal
import kotlin.time.Duration.Companion.seconds

/** How often the sheet looks for a connected watch while it has none to pair. */
private val REFRESH_INTERVAL = 3.seconds

/**
 * Everything about the Wear OS watch in one sheet, opened from Settings › General › Watch. It shows the connected
 * watch with Pair, or what is missing; then the pairing: one code on both screens, the app's PIN or biometric check
 * when confirming sends the watch this phone's wallet, the transfer, and its end; and for a paired watch its state
 * with Unpair and Erase. A phone without a PIN sends no wallet: that pairing ends on a line that says to set one.
 * A pairing under way is cancelled when the sheet closes, unless the wallet is already on its way. With
 * [pairNodeId], as from the prompt to pair, the sheet opens on a pairing with that watch as if Pair were tapped.
 */
@Composable
fun WatchSheet(
    app: AppViewModel,
    pairNodeId: String? = null,
    viewModel: WatchSheetViewModel = hiltViewModel(),
    quickPayViewModel: WatchQuickPayViewModel = hiltViewModel(),
) {
    val settings = settingsViewModel ?: return
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val quickPay by quickPayViewModel.uiState.collectAsStateWithLifecycle()
    val authorization = quickPay.authorization
    val isWaitingForWatch = uiState.pairing == null && uiState.paired == null

    LaunchedEffect(viewModel) { viewModel.onSheetOpen(pairNodeId) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, isWaitingForWatch, lifecycleOwner) {
        if (!isWaitingForWatch) return@LaunchedEffect
        // Only while the app shows: nothing looks for a watch from the background.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(REFRESH_INTERVAL)
                viewModel.refresh()
            }
        }
    }
    DisposableEffect(viewModel) {
        onDispose { viewModel.onSheetClose() }
    }

    // Back leaves the watch's QuickPay for the watch; the PIN check, composed after this, takes Back first.
    BackHandler(enabled = uiState.isQuickPayShown, onBack = viewModel::onQuickPayBack)
    Box {
        PaymentAuthorizationHost(
            useBiometrics = authorization?.useBiometrics,
            pinDescriptionRes = R.string.security__pin_quickpay,
            onCancel = quickPayViewModel::onAuthorizationCancelled,
            onVerify = { authorization?.let(quickPayViewModel::onAuthorized) },
        ) {
            Content(
                uiState = uiState,
                quickPay = quickPay,
                onPairClick = viewModel::onPairClick,
                onInstallClick = viewModel::onInstallClick,
                onPairClose = viewModel::onPairClose,
                onPairConfirm = viewModel::onPairConfirm,
                onUnpairClick = viewModel::onUnpairClick,
                onEraseClick = viewModel::onEraseClick,
                onStopWaitingClick = viewModel::onStopWaitingClick,
                onDialogConfirm = viewModel::onDialogConfirm,
                onDialogDismiss = viewModel::onDialogDismiss,
                onQuickPayClick = viewModel::onQuickPayClick,
                onQuickPayBack = viewModel::onQuickPayBack,
                onQuickPayToggle = { quickPayViewModel.setEnabled(!quickPay.isEnabled) },
                onQuickPayAmountChange = quickPayViewModel::setAmount,
                onQuickPayLimitChange = quickPayViewModel::setDailyLimitMultiplier,
                onDismiss = { app.hideSheet() },
            )
        }
        if (uiState.isAuthShown) {
            AuthCheckView(
                appViewModel = app,
                settingsViewModel = settings,
                onSuccess = viewModel::onAuthSuccess,
                onBack = viewModel::onAuthDismiss,
            )
        }
        // Back leaves the check for the code; without this it would close the sheet and cancel the pairing.
        BackHandler(enabled = uiState.isAuthShown, onBack = viewModel::onAuthDismiss)
    }
}

@Suppress("LongParameterList")
@Composable
private fun Content(
    uiState: WatchSheetUiState,
    modifier: Modifier = Modifier,
    quickPay: WatchQuickPayUiState = WatchQuickPayUiState(),
    onPairClick: () -> Unit = {},
    onInstallClick: () -> Unit = {},
    onPairClose: () -> Unit = {},
    onPairConfirm: () -> Unit = {},
    onUnpairClick: () -> Unit = {},
    onEraseClick: () -> Unit = {},
    onStopWaitingClick: () -> Unit = {},
    onDialogConfirm: () -> Unit = {},
    onDialogDismiss: () -> Unit = {},
    onQuickPayClick: () -> Unit = {},
    onQuickPayBack: () -> Unit = {},
    onQuickPayToggle: () -> Unit = {},
    onQuickPayAmountChange: (Int) -> Unit = {},
    onQuickPayLimitChange: (Int) -> Unit = {},
    onDismiss: () -> Unit = {},
) {
    val pairing = uiState.pairing
    val paired = uiState.paired
    val isQuickPayShown = uiState.isQuickPayShown && pairing == null
    Column(
        modifier = modifier
            .sheetHeight(SheetSize.LARGE)
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("PairedWatchSheet")
    ) {
        SheetTopBar(
            titleText = stringResource(
                when {
                    isQuickPayShown -> R.string.settings__watch__quickpay
                    pairing == null -> R.string.settings__watch__nav_title
                    else -> R.string.settings__watch__pair_title
                },
            ),
            onBack = onQuickPayBack.takeIf { isQuickPayShown },
        )
        VerticalSpacer(16.dp)
        when {
            isQuickPayShown -> WatchQuickPay(
                state = quickPay,
                onToggle = onQuickPayToggle,
                onAmountChange = onQuickPayAmountChange,
                onLimitChange = onQuickPayLimitChange,
            )
            pairing != null -> Pairing(step = pairing, onClose = onPairClose, onConfirm = onPairConfirm)
            paired != null -> Paired(
                watch = paired,
                isQuickPayEnabled = quickPay.isEnabled,
                onQuickPayClick = onQuickPayClick,
                onUnpairClick = onUnpairClick,
                onEraseClick = onEraseClick,
                onStopWaitingClick = onStopWaitingClick,
                onDismiss = onDismiss,
            )
            else -> Unpaired(
                uiState = uiState,
                isQuickPayEnabled = quickPay.isEnabled,
                onQuickPayClick = onQuickPayClick,
                onPairClick = onPairClick,
                onInstallClick = onInstallClick,
            )
        }
        VerticalSpacer(16.dp)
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
private fun ColumnScope.Unpaired(
    uiState: WatchSheetUiState,
    isQuickPayEnabled: Boolean,
    onQuickPayClick: () -> Unit,
    onPairClick: () -> Unit,
    onInstallClick: () -> Unit,
) {
    val connected = uiState.connected
    val text = when {
        uiState.isLoading -> stringResource(R.string.settings__watch__looking)
        connected == null -> stringResource(R.string.settings__watch__no_watch)
        !connected.hasApp -> stringResource(R.string.settings__watch__no_app).replace("{name}", connected.name)
        !connected.isNearby -> stringResource(R.string.settings__watch__error_unreachable)
        else -> stringResource(R.string.settings__watch__ready).replace("{name}", connected.name)
    }
    BodyM(
        text = text,
        color = Colors.White64,
        modifier = Modifier.testTag("PairedWatchStatus")
    )
    VerticalSpacer(16.dp)
    QuickPayRow(isEnabled = isQuickPayEnabled, onClick = onQuickPayClick)
    Illustration(R.drawable.phone)
    if (connected != null && !connected.hasApp) {
        PrimaryButton(
            text = stringResource(R.string.settings__watch__install_on_watch),
            onClick = onInstallClick,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("PairedWatchInstall")
        )
        return
    }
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
private fun ColumnScope.Paired(
    watch: PairedWatch,
    isQuickPayEnabled: Boolean,
    onQuickPayClick: () -> Unit,
    onUnpairClick: () -> Unit,
    onEraseClick: () -> Unit,
    onStopWaitingClick: () -> Unit,
    onDismiss: () -> Unit,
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
    if (watch.isRemoving) {
        VerticalSpacer(16.dp)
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
        Illustration(R.drawable.hourglass)
        SecondaryButton(
            text = stringResource(R.string.settings__watch__stop_waiting),
            onClick = onStopWaitingClick,
            modifier = Modifier.fillMaxWidth(),
            testTag = "PairedWatchStopWaiting",
        )
        return
    }
    VerticalSpacer(16.dp)
    QuickPayRow(isEnabled = isQuickPayEnabled, onClick = onQuickPayClick)
    Illustration(if (watch.keyLevel == null) R.drawable.shield else R.drawable.shield_check)
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SecondaryButton(
            text = stringResource(R.string.settings__watch__unpair),
            onClick = onUnpairClick,
            fullWidth = false,
            modifier = Modifier.weight(1f),
            testTag = "PairedWatchUnpair",
        )
        PrimaryButton(
            text = stringResource(R.string.common__ok),
            onClick = onDismiss,
            fullWidth = false,
            modifier = Modifier
                .weight(1f)
                .testTag("PairedWatchClose")
        )
    }
    VerticalSpacer(16.dp)
    SecondaryButton(
        text = stringResource(R.string.settings__watch__erase),
        onClick = onEraseClick,
        modifier = Modifier.fillMaxWidth(),
        testTag = "PairedWatchErase",
    )
}

@Composable
private fun QuickPayRow(
    isEnabled: Boolean,
    onClick: () -> Unit,
) {
    SettingsButtonRow(
        title = stringResource(R.string.settings__watch__quickpay),
        value = SettingsButtonValue.StringValue(
            stringResource(if (isEnabled) R.string.settings__bg__on else R.string.settings__bg__off),
        ),
        onClick = onClick,
        modifier = Modifier.testTag("PairedWatchQuickPay")
    )
}

/**
 * The watch's own QuickPay: the switch, the amount of one payment and the daily limit, with the sliders of the
 * phone's QuickPay settings, and what the paired watch spent under QuickPay today.
 */
@Composable
private fun ColumnScope.WatchQuickPay(
    state: WatchQuickPayUiState,
    onToggle: () -> Unit,
    onAmountChange: (Int) -> Unit,
    onLimitChange: (Int) -> Unit,
) {
    val amountSteps = remember { persistentListOf(1, 5, 10, 20, 50) }
    val limitSteps = remember { persistentListOf(1, 3, 5, 10, 50) }
    val multiplierFormat = stringResource(R.string.settings__quickpay__settings__multiplier_format)
    Column(
        modifier = Modifier
            .weight(1f)
            .verticalScroll(rememberScrollState())
    ) {
        SettingsSwitchRow(
            title = stringResource(R.string.settings__watch__quickpay),
            isChecked = state.isEnabled,
            onClick = onToggle,
            modifier = Modifier.testTag("PairedWatchQuickPayToggle")
        )
        VerticalSpacer(16.dp)
        if (!state.isPhoneQuickPayEnabled) {
            BodyMSB(
                text = stringResource(R.string.settings__watch__quickpay_phone_off),
                modifier = Modifier.testTag("PairedWatchQuickPayPhoneOff")
            )
            VerticalSpacer(16.dp)
        }
        BodyM(
            text = stringResource(R.string.settings__watch__quickpay_text).replace("{amount}", "${state.amount}"),
            color = Colors.White64,
        )
        VerticalSpacer(32.dp)
        Caption13Up(text = stringResource(R.string.settings__quickpay__settings__label), color = Colors.White64)
        VerticalSpacer(16.dp)
        Slider(
            value = state.amount,
            steps = amountSteps,
            onValueChange = onAmountChange,
            stopTestTag = { "PairedWatchQuickPayAmountStop-${amountSteps[it]}" },
            modifier = Modifier.testTag("PairedWatchQuickPayAmount")
        )
        VerticalSpacer(32.dp)
        Caption13Up(text = stringResource(R.string.settings__quickpay__settings__daily_label), color = Colors.White64)
        VerticalSpacer(16.dp)
        BodyM(
            text = stringResource(R.string.settings__watch__quickpay_daily_text)
                .replace("{limit}", "${state.amount * state.dailyLimitMultiplier}"),
            color = Colors.White64,
        )
        VerticalSpacer(16.dp)
        Slider(
            value = state.dailyLimitMultiplier,
            steps = limitSteps,
            onValueChange = onLimitChange,
            formatLabel = { multiplierFormat.replace("{multiplier}", it.toString()) },
            stopTestTag = { "PairedWatchQuickPayLimitStop-${limitSteps[it]}" },
            modifier = Modifier.testTag("PairedWatchQuickPayLimit")
        )
        state.spentTodayCents?.let { cents ->
            VerticalSpacer(32.dp)
            BodyM(
                text = stringResource(R.string.settings__watch__quickpay_spent).replace("{spent}", dollars(cents)),
                color = Colors.White64,
                modifier = Modifier.testTag("PairedWatchSpentToday")
            )
        }
    }
}

private fun dollars(cents: Long): String = BigDecimal.valueOf(cents, FIAT_DECIMALS).let {
    it.formatCurrency() ?: it.toPlainString()
}

@Composable
private fun ColumnScope.Pairing(
    step: WatchPairStep,
    onClose: () -> Unit,
    onConfirm: () -> Unit,
) {
    when (step) {
        WatchPairStep.Connecting -> {
            Message(R.string.settings__watch__pair_connecting, "PairedWatchPairConnecting")
            Illustration(R.drawable.phone)
            SecondaryButton(
                text = stringResource(R.string.common__cancel),
                onClick = onClose,
                modifier = Modifier.fillMaxWidth(),
                testTag = "PairedWatchCodeCancel",
            )
        }
        is WatchPairStep.Code -> Code(step = step, onCancel = onClose, onConfirm = onConfirm)
        WatchPairStep.Sending -> {
            Message(R.string.settings__watch__pair_sending, "PairedWatchPairSending")
            Illustration(R.drawable.transfer)
        }
        WatchPairStep.Done -> {
            Message(R.string.settings__watch__pair_done, "PairedWatchPairDone")
            Illustration(R.drawable.check)
            CloseButton(onClose)
        }
        is WatchPairStep.Failed -> {
            Message(step.message, "PairedWatchPairError")
            Illustration(R.drawable.cross)
            CloseButton(onClose)
        }
    }
}

@Composable
private fun ColumnScope.Code(
    step: WatchPairStep.Code,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    BodyM(
        text = stringResource(R.string.settings__watch__pair_code_text).replace("{name}", step.watchName),
        color = Colors.White64,
    )
    VerticalSpacer(32.dp)
    Display(
        text = step.code,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("PairedWatchCode")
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
    Illustration(R.drawable.keyring)
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SecondaryButton(
            text = stringResource(R.string.common__cancel),
            onClick = onCancel,
            fullWidth = false,
            modifier = Modifier.weight(1f),
            testTag = "PairedWatchCodeCancel",
        )
        PrimaryButton(
            text = stringResource(R.string.settings__watch__pair_confirm),
            onClick = onConfirm,
            enabled = !step.isConfirmed,
            fullWidth = false,
            modifier = Modifier
                .weight(1f)
                .testTag("PairedWatchCodeConfirm")
        )
    }
}

@Composable
private fun CloseButton(onClick: () -> Unit) {
    PrimaryButton(
        text = stringResource(R.string.common__ok),
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("PairedWatchPairClose")
    )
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

@Composable
private fun ColumnScope.Illustration(@DrawableRes image: Int) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f)
    ) {
        Image(
            painter = painterResource(image),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(200.dp)
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewUnpaired() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = WatchSheetUiState(
                    isLoading = false,
                    connected = ConnectedWatch("Pixel Watch 3", hasApp = true, isNearby = true),
                ),
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewCode() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = WatchSheetUiState(
                    isLoading = false,
                    pairing = WatchPairStep.Code(
                        code = "048213",
                        watchName = "Pixel Watch 3",
                        sendsWallet = true,
                        isVerified = true,
                        isConfirmed = false,
                    ),
                ),
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewPaired() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = WatchSheetUiState(
                    isLoading = false,
                    paired = PairedWatch(
                        name = "Pixel Watch 3",
                        keyLevel = KeyLevel.StrongBox,
                        isSettingsUpToDate = false,
                        isRemoving = false,
                        isErasing = false,
                    ),
                ),
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewQuickPay() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = WatchSheetUiState(isLoading = false, isQuickPayShown = true),
                quickPay = WatchQuickPayUiState(
                    isEnabled = true,
                    amount = 5,
                    dailyLimitMultiplier = 3,
                    spentTodayCents = 125,
                ),
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}
