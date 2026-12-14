package to.bitkit.ui.settings.general

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.HwWallet
import to.bitkit.models.TransportType
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BottomSheet
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.HorizontalSpacer
import to.bitkit.ui.components.HwWalletConnectionIcon
import to.bitkit.ui.components.MoneySSB
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.TextInput
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.wallets.HwWalletDetailUiState
import to.bitkit.ui.screens.wallets.HwWalletViewModel
import to.bitkit.ui.screens.wallets.RemoveHwWalletDialog
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent

/** The empty state's Trezor box in the Figma frame: full width (343) by 311, the whole device fitted inside. */
private const val EMPTY_ILLUSTRATION_ASPECT_RATIO = 343f / 311f

/** Figma's gap between the empty state illustration and the header, left out with the illustration. */
private val EMPTY_ILLUSTRATION_GAP = 64.dp

@Composable
fun HardwareWalletsSettingsScreen(
    navController: NavController,
    onClickAdd: () -> Unit,
    viewModel: HwWalletViewModel = hiltViewModel(),
) {
    val wallets by viewModel.wallets.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    Content(
        wallets = wallets,
        uiState = uiState,
        onBack = { navController.popBackStack() },
        onClickAdd = onClickAdd,
        onRemoveClick = viewModel::onRemoveClick,
        onConfirmRemove = { viewModel.removeDevice(it.id) },
        onDismissRemoveDialog = viewModel::onDismissRemoveDialog,
        onKeepBackupDataChange = viewModel::onKeepBackupDataChange,
        onRenameClick = viewModel::onRenameClick,
        onDismissRenameSheet = viewModel::onDismissRenameSheet,
        onLabelChange = viewModel::onLabelChange,
        onSaveLabel = viewModel::saveDeviceLabel,
    )
}

@Composable
internal fun Content(
    wallets: ImmutableList<HwWallet>,
    uiState: HwWalletDetailUiState,
    onBack: () -> Unit = {},
    onClickAdd: () -> Unit = {},
    onRemoveClick: (HwWallet) -> Unit = {},
    onConfirmRemove: (HwWallet) -> Unit = {},
    onDismissRemoveDialog: () -> Unit = {},
    onKeepBackupDataChange: (Boolean) -> Unit = {},
    onRenameClick: (HwWallet) -> Unit = {},
    onDismissRenameSheet: () -> Unit = {},
    onLabelChange: (String) -> Unit = {},
    onSaveLabel: () -> Unit = {},
) {
    ScreenColumn(
        modifier = Modifier.testTag("HardwareWalletsScreen")
    ) {
        AppTopBar(
            titleText = stringResource(R.string.settings__hardware_wallets__nav_title),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
        ) {
            if (wallets.isEmpty()) {
                EmptyState(modifier = Modifier.weight(1f))
            } else {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    items(
                        items = wallets,
                        key = { it.id },
                    ) { wallet ->
                        HwWalletRow(
                            wallet = wallet,
                            onRemoveClick = onRemoveClick,
                            onClickRename = onRenameClick,
                        )
                        HorizontalDivider(color = Colors.White10)
                    }
                    item {
                        // As in the Figma frame: the angled Trezor, 311 wide, 64 below the list.
                        Image(
                            painter = painterResource(R.drawable.trezor_angled),
                            contentDescription = null,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 64.dp, start = 16.dp, end = 16.dp)
                                .aspectRatio(1f)
                        )
                    }
                }
            }

            PrimaryButton(
                text = stringResource(R.string.settings__hardware_wallets__add_button),
                onClick = onClickAdd,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("AddHardwareWallet")
            )
            VerticalSpacer(16.dp)
        }
    }

    uiState.isPendingRemoval?.let { wallet ->
        RemoveHwWalletDialog(
            walletName = wallet.name,
            keepBackupData = uiState.keepBackupDataOnRemoval,
            onKeepBackupDataChange = onKeepBackupDataChange,
            onConfirm = { onConfirmRemove(wallet) },
            onDismiss = onDismissRemoveDialog,
        )
    }

    uiState.isPendingRename?.let { wallet ->
        RenameHardwareWalletSheet(
            wallet = wallet,
            labelInput = uiState.labelInput,
            isSavingLabel = uiState.isSavingLabel,
            isRenameSaved = uiState.isRenameSaved,
            onLabelChange = onLabelChange,
            onSave = onSaveLabel,
            onDismiss = onDismissRenameSheet,
        )
    }
}

@Composable
private fun EmptyState(modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // Scrolls only when the text alone is taller than the slot (a short split-screen window). With the slot as
        // the minimum height, the weighted image still gets the room left over, as in an unscrolled column.
        Column(
            verticalArrangement = Arrangement.Bottom,
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
        ) {
            Image(
                painter = painterResource(R.drawable.trezor_angled),
                contentDescription = null,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .align(Alignment.CenterHorizontally)
                    // With no height left (a short split-screen window) aspectRatio measures past its slot,
                    // and the art would draw over the top bar: leave it out, with its gap, when it does not fit.
                    .layout { measurable, constraints ->
                        val gap = EMPTY_ILLUSTRATION_GAP.roundToPx()
                        val placeable = measurable.measure(constraints.offset(vertical = -gap))
                        // measuredWidth/Height: width and height are already clamped to the constraints.
                        val fits = placeable.measuredWidth <= constraints.maxWidth &&
                            placeable.measuredHeight > 0 &&
                            placeable.measuredHeight + gap <= constraints.maxHeight
                        if (fits) {
                            layout(placeable.width, placeable.height + gap) { placeable.place(0, 0) }
                        } else {
                            layout(0, 0) {}
                        }
                    }
                    // No fillMaxWidth: on a short screen the box keeps its ratio and shrinks to the room left.
                    .aspectRatio(EMPTY_ILLUSTRATION_ASPECT_RATIO)
            )
            Display(stringResource(R.string.hardware__intro_header).withAccent(accentColor = Colors.Blue))
            VerticalSpacer(8.dp)
            BodyM(stringResource(R.string.hardware__intro_text), color = Colors.White64)
            VerticalSpacer(32.dp)
        }
    }
}

@Composable
private fun HwWalletRow(
    wallet: HwWallet,
    onRemoveClick: (HwWallet) -> Unit,
    onClickRename: (HwWallet) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .testTag("HardwareWalletRow_${wallet.id}")
    ) {
        HwConnectionBadge(transportType = wallet.transportType, isConnected = wallet.isConnected)
        HorizontalSpacer(12.dp)
        BodyM(
            text = wallet.name,
            maxLines = 1,
            modifier = Modifier
                .weight(1f)
                .clickableAlpha { onClickRename(wallet) }
                .testTag("HardwareWalletRowName${wallet.id}")
        )
        HorizontalSpacer(8.dp)
        MoneySSB(
            sats = wallet.balanceSats.toLong(),
            color = Colors.White64,
            accent = Colors.White64,
            showSymbol = true,
        )
        IconButton(
            onClick = { onRemoveClick(wallet) },
            modifier = Modifier.testTag("HardwareWalletRowDelete_${wallet.id}")
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_trash),
                contentDescription = stringResource(R.string.common__remove),
                tint = Colors.White64,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RenameHardwareWalletSheet(
    wallet: HwWallet,
    labelInput: String,
    isSavingLabel: Boolean,
    isRenameSaved: Boolean,
    onLabelChange: (String) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val dismissKeyboard = {
        focusManager.clearFocus()
        keyboardController?.hide()
    }

    fun closeSheet() {
        scope.launch {
            dismissKeyboard()
            sheetState.hide()
            onDismiss()
        }
    }

    LaunchedEffect(isRenameSaved) {
        if (isRenameSaved) {
            dismissKeyboard()
            sheetState.hide()
            onDismiss()
        }
    }

    BottomSheet(
        onDismissRequest = { closeSheet() },
        sheetState = sheetState,
        modifier = Modifier.imePadding()
    ) {
        RenameHardwareWalletContent(
            labelInput = labelInput,
            isSavingLabel = isSavingLabel,
            onLabelChange = onLabelChange,
            onSave = {
                dismissKeyboard()
                onSave()
            },
            modifier = Modifier
                .sheetHeight(isModal = true)
                .testTag("RenameHardwareWalletSheet${wallet.id}")
        )
    }
}

@Composable
private fun RenameHardwareWalletContent(
    labelInput: String,
    isSavingLabel: Boolean,
    onLabelChange: (String) -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }
    val isSaveEnabled = labelInput.trim().isNotEmpty()

    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .imePadding()
    ) {
        SheetTopBar(titleText = stringResource(R.string.settings__hardware_wallets__rename_title))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 32.dp)
        ) {
            VerticalSpacer(16.dp)
            Caption13Up(stringResource(R.string.settings__hardware_wallets__name_label), color = Colors.White64)
            VerticalSpacer(8.dp)
            TextInput(
                value = labelInput,
                onValueChange = onLabelChange,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (isSaveEnabled) onSave() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .testTag("RenameHardwareWalletInput")
            )
        }
        FillHeight()
        PrimaryButton(
            text = stringResource(R.string.common__save),
            onClick = onSave,
            isLoading = isSavingLabel,
            enabled = isSaveEnabled,
            modifier = Modifier
                .padding(horizontal = 32.dp)
                .testTag("RenameHardwareWalletSave")
        )
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun HwConnectionBadge(
    transportType: TransportType,
    isConnected: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(if (isConnected || transportType == TransportType.QR) Colors.Green16 else Colors.White16)
    ) {
        HwWalletConnectionIcon(
            transportType = transportType,
            isConnected = isConnected,
            modifier = Modifier.size(16.dp)
        )
    }
}

private fun previewWallet(
    id: String = "dev1",
    name: String = "Trezor Safe 3",
    transportType: TransportType = TransportType.BLUETOOTH,
    isConnected: Boolean = true,
    balanceSats: ULong = 10_562_411uL,
) = HwWallet(
    id = id,
    name = name,
    model = name.removePrefix("Trezor ").ifEmpty { null },
    transportType = transportType,
    isConnected = isConnected,
    balanceSats = balanceSats,
    activities = persistentListOf(),
)

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        Content(
            wallets = listOf(
                previewWallet(),
                previewWallet(
                    id = "dev2",
                    name = "Ledger Nano X",
                    transportType = TransportType.USB,
                    isConnected = false,
                    balanceSats = 2_735_180uL,
                ),
            ).toImmutableList(),
            uiState = HwWalletDetailUiState(),
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewEmpty() {
    AppThemeSurface {
        Content(
            wallets = persistentListOf(),
            uiState = HwWalletDetailUiState(),
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewRemoveDialog() {
    AppThemeSurface {
        Content(
            wallets = persistentListOf(previewWallet()),
            uiState = HwWalletDetailUiState(isPendingRemoval = previewWallet()),
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewRenameSheet() {
    AppThemeSurface {
        Content(
            wallets = persistentListOf(previewWallet()),
            uiState = HwWalletDetailUiState(
                isPendingRename = previewWallet(),
                labelInput = "Trezor Safe 3",
            ),
        )
    }
}
