package to.bitkit.ui.screens.wallets.usdt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtTransfer
import com.synonym.bitkitcore.UsdtTransferStatus
import com.synonym.bitkitcore.usdtFormatAmount
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import to.bitkit.R
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.repositories.UsdtSpendingQuote
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BottomSheet
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.PaymentAuthentication
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.components.TabBar
import to.bitkit.ui.components.UsdtAmountHeader
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.WalletBalanceContent
import to.bitkit.ui.components.usdtOverviewAmount
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.screens.wallets.activity.components.activityGroupTitleResource
import to.bitkit.ui.screens.wallets.receive.ReceiveTab
import to.bitkit.ui.screens.wallets.send.SendFundingSourceButton
import to.bitkit.ui.settingsViewModel
import to.bitkit.ui.shared.UiConstants
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.blockPointerInputPassthrough
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.viewmodels.SendFundingOption
import to.bitkit.viewmodels.SendFundingSource
import to.bitkit.viewmodels.SendMethod
import to.bitkit.viewmodels.SendUiState
import kotlin.time.Duration.Companion.seconds

@Composable
fun RowScope.UsdtWalletBalance(onClick: () -> Unit, viewModel: UsdtViewModel = hiltViewModel()) {
    val wallet by viewModel.wallet.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    WalletBalanceContent(
        title = "USDT",
        titleStyle = UsdtDetailStyles.Caption,
        icon = {
            Image(
                painterResource(R.drawable.tether_circle),
                contentDescription = null,
                modifier = Modifier.padding(end = 4.dp).size(24.dp)
            )
        },
        modifier = Modifier.clickableAlpha(onClick = onClick).padding(vertical = 4.dp)
            .testTag("UsdtWallet")
    ) {
        BodyMSB(
            if (settings.hideBalance) {
                UiConstants.HIDE_BALANCE_SHORT
            } else {
                (wallet.balance ?: wallet.cachedBalance)?.let { "$ " + usdtOverviewAmount(it) } ?: "—"
            },
            style = UsdtDetailStyles.HistoryTitle
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UsdtWalletScreen(
    onBack: () -> Unit,
    initialTransferId: String? = null,
    initialRecipient: String = "",
    initialAmount: String = "",
    onActivityDetail: (String) -> Unit = {},
    viewModel: UsdtViewModel = hiltViewModel()
) {
    val app = appViewModel
    val wallet by viewModel.wallet.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    var page by rememberUsdtPage(initialRecipient, state)
    val sending = page in listOf(UsdtPage.RECIPIENT, UsdtPage.MANUAL, UsdtPage.AMOUNT)
    DisposableEffect(viewModel, sending) {
        if (sending) viewModel.isSendPresented = true
        onDispose { if (sending) viewModel.isSendPresented = false }
    }
    var selectedTransferId by rememberSaveable(initialTransferId) { mutableStateOf(initialTransferId) }
    var recipient by rememberSaveable { mutableStateOf(initialRecipient) }
    var amount by rememberSaveable { mutableStateOf(initialAmount) }
    // The recipient whose scanned or linked request named the amount; the payee set it, so it cannot be edited.
    var fixedAmountRecipient by rememberSaveable {
        mutableStateOf(initialRecipient.takeIf { isPositiveUsdtAmount(initialAmount) })
    }
    val isAmountFixed = fixedAmountRecipient != null
    var maximumAmount by rememberSaveable { mutableStateOf<String?>(null) }
    MaximumSpendingAmountEffect(state.spendingQuote, amount, maximumAmount) {
        amount = it
        maximumAmount = it
    }
    val destinations by viewModel.destinations.collectAsStateWithLifecycle()
    val sparkSendableSats by viewModel.spendingSendableSats.collectAsStateWithLifecycle()
    var destination by rememberSaveable { mutableStateOf(UsdtDestination.ARBITRUM) }
    InitialUsdtQuoteEffect(
        payment = InitialUsdtPayment(page, recipient, amount, destination, hasQuote = state.hasQuote),
        initialRecipient = initialRecipient,
        initialAmount = initialAmount,
        onQuote = { viewModel.quote(recipient, amount, destination, isAmountFixed) },
    )
    val dismissalBlocked = state.busy || state.authenticationRequired
    val dismiss = {
        if (!dismissalBlocked) {
            viewModel.edit()
            page = UsdtPage.WALLET
        }
    }
    val back = {
        when {
            state.busy -> Unit
            state.authenticationRequired -> viewModel.cancelAuthentication()
            state.submitted -> dismiss()
            state.hasQuote -> {
                viewModel.edit()
                // Amount cannot change a fixed amount, so Back leaves it as well.
                if (isAmountFixed) page = UsdtPage.MANUAL
            }
            page in listOf(UsdtPage.AMOUNT, UsdtPage.MANUAL) -> {
                viewModel.edit()
                page = if (page == UsdtPage.AMOUNT) UsdtPage.MANUAL else UsdtPage.RECIPIENT
            }
            else -> dismiss()
        }
    }
    BackHandler(enabled = page == UsdtPage.WALLET) {
        if (selectedTransferId != null && initialTransferId == null) selectedTransferId = null else onBack()
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, state.submitted) {
        if (state.submitted) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.waitForTransfer()
            }
        }
    }
    UsdtRefreshEffect(
        viewModel,
        pending = wallet.transfers.any { it.status == UsdtTransferStatus.PENDING },
    ) {
        page == UsdtPage.WALLET && selectedTransferId == null
    }
    val selectedTransfer = wallet.transfers.firstOrNull { it.id == selectedTransferId }
    if (selectedTransfer != null) {
        UsdtActivityDetail(selectedTransfer, settings.hideBalance, wallet.address) {
            if (initialTransferId == null) selectedTransferId = null else onBack()
        }
    } else {
        UsdtWalletContent(
            wallet = wallet,
            hideBalance = settings.hideBalance,
            onReceive = {
                app?.requestUsdtEnable {
                    viewModel.edit()
                    app.showSheet(Sheet.Receive(initialTab = ReceiveTab.USDT))
                }
            },
            onSend = {
                app?.requestUsdtEnable {
                    recipient = ""
                    amount = ""
                    fixedAmountRecipient = null
                    viewModel.edit()
                    page = UsdtPage.RECIPIENT
                }
            },
            onBack = onBack,
            onActivityClick = { selectedTransferId = it.id },
        )
    }

    state.warning?.let { warning ->
        AppAlertDialog(
            title = stringResource(R.string.common__are_you_sure),
            text = stringResource(warning.message),
            confirmText = stringResource(R.string.wallet__send_yes),
            dismissText = stringResource(R.string.common__cancel),
            onConfirm = viewModel::acceptWarning,
            onDismiss = viewModel::edit,
            modifier = Modifier.testTag(warning.testTag)
        )
    }
    if (page != UsdtPage.WALLET) {
        val blocked by rememberUpdatedState(dismissalBlocked)
        val sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || !blocked },
        )
        BottomSheet(
            onDismissRequest = dismiss,
            sheetState = sheetState,
            containerColor = Colors.Gray7,
            dragHandleTopPadding = 8.dp,
        ) {
            BackHandler(onBack = back)
            Column(
                modifier = Modifier.sheetHeight(isModal = true).background(Colors.Gray7)
                    .navigationBarsPadding().imePadding()
                    .padding(bottom = 16.dp)
            ) {
                when {
                    state.authenticationRequired -> PaymentAuthentication(
                        useBiometrics = settings.isBiometricEnabled,
                        onCancel = viewModel::cancelAuthentication,
                        onVerify = viewModel::authenticationVerified,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )

                    else -> UsdtPaymentContent(
                        wallet = wallet, state = state, page = page, recipient = recipient, amount = amount,
                        destination = destination,
                        destinations = destinations,
                        onSpendingOutcomeShown = viewModel::spendingOutcomeShown,
                        onDestinationChange = {
                            if (destination != it) {
                                if (amount == maximumAmount) amount = ""
                                maximumAmount = null
                                destination = it
                                if (recipient.isNotEmpty() && !viewModel.isValidRecipient(recipient, it)) {
                                    page = UsdtPage.MANUAL
                                }
                                viewModel.edit()
                            }
                        },
                        onRecipientChange = {
                            recipient = it
                            viewModel.edit()
                        },
                        onAmountChange = {
                            if (amount != it) {
                                viewModel.edit()
                                amount = it
                                maximumAmount = null
                            }
                        },
                        onRecipientContinue = { value ->
                            viewModel.validateRecipient(value, destination) { request ->
                                if (request.chainId != null) destination = UsdtDestination.ARBITRUM
                                val requestAmount = request.amount?.let { usdtFormatAmount(it) }
                                fixedAmountRecipient =
                                    fixedUsdtAmountRecipient(request.recipient, requestAmount, fixedAmountRecipient)
                                recipient = request.recipient
                                amount = requestAmount ?: amount
                                page = UsdtPage.AMOUNT
                                if (fixedAmountRecipient != null) {
                                    viewModel.quote(recipient, amount, destination, isAmountFixed = true)
                                }
                            }
                        },
                        onPageChange = {
                            if (!state.busy) {
                                viewModel.edit()
                                page = it
                            }
                        },
                        onBack = back, onReview = { viewModel.quote(recipient, amount, destination, isAmountFixed) },
                        onMaximum = {
                            viewModel.quoteMaximum(recipient, destination) {
                                amount = it
                                maximumAmount = it
                            }
                        },
                        onConfirm = { viewModel.confirm() }, onRetryRecovery = { viewModel.retryRecovery() },
                        onDone = dismiss,
                        hideBalance = settings.hideBalance,
                        amountEditable = !isAmountFixed,
                        isScannedAmount = isAmountFixed,
                        onDetails = {
                            // A Spending payment has no USDT quote, so only its activity opens.
                            val spendingPaymentId = state.spendingPayment?.id
                            selectedTransferId = state.quote?.id
                            dismiss()
                            spendingPaymentId?.let(onActivityDetail)
                        },
                        fundingSource = usdtPaySourceSlot(state, sparkSendableSats) {
                            viewModel.selectSource(it, recipient, amount, destination, isAmountFixed)
                        },
                    )
                }
            }
        }
    }
}

// A Spending maximum quoted again shows its new figure, so Continue after going back still reuses it.
@Composable
private fun MaximumSpendingAmountEffect(
    spendingQuote: UsdtSpendingQuote?,
    amount: String,
    maximumAmount: String?,
    onAmountChange: (String) -> Unit,
) {
    LaunchedEffect(spendingQuote) {
        val quote = spendingQuote?.takeIf { it.isMaximum } ?: return@LaunchedEffect
        if (maximumAmount != null && amount == maximumAmount) onAmountChange(usdtFormatAmount(quote.usdtAmount))
    }
}

@Composable
private fun InitialUsdtQuoteEffect(
    payment: InitialUsdtPayment,
    initialRecipient: String,
    initialAmount: String,
    onQuote: () -> Unit,
) {
    var isRequested by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (isRequested) return@LaunchedEffect
        isRequested = true
        val isInitialPayment = payment.page == UsdtPage.AMOUNT && payment.recipient == initialRecipient &&
            payment.amount == initialAmount && payment.destination == UsdtDestination.ARBITRUM && !payment.hasQuote
        if (isInitialPayment && shouldQuoteInitialUsdtPayment(initialRecipient, initialAmount)) onQuote()
    }
}

private data class InitialUsdtPayment(
    val page: UsdtPage,
    val recipient: String,
    val amount: String,
    val destination: UsdtDestination,
    val hasQuote: Boolean,
)

/** A payment request with a recipient and a positive amount opens on its review, as tapping Review would. */
internal fun shouldQuoteInitialUsdtPayment(recipient: String, amount: String): Boolean =
    recipient.isNotEmpty() && isPositiveUsdtAmount(amount)

internal fun isPositiveUsdtAmount(amount: String): Boolean =
    runCatching { PaykitAmount.parseInput(PaykitAsset.USDT, amount) }.isSuccess

/**
 * The recipient whose request fixes the amount. A positive requested amount fixes it for that recipient.
 * Continuing with the same recipient and no amount, as after Back from review, keeps it; any other recipient
 * clears it.
 */
internal fun fixedUsdtAmountRecipient(recipient: String, requestAmount: String?, fixedRecipient: String?): String? =
    when {
        requestAmount != null -> recipient.takeIf { isPositiveUsdtAmount(requestAmount) }
        fixedRecipient.equals(recipient, ignoreCase = true) -> fixedRecipient
        else -> null
    }

@Composable
internal fun rememberUsdtPage(initialRecipient: String, state: UsdtSendState): MutableState<UsdtPage> {
    val paymentInProgress = state.submitted || (state.busy && state.hasQuote)
    return rememberSaveable(
        stateSaver = Saver(
            save = { if (paymentInProgress) UsdtPage.WALLET.name else it.name },
            restore = { if (paymentInProgress) UsdtPage.AMOUNT else UsdtPage.valueOf(it) },
        ),
    ) {
        mutableStateOf(if (initialRecipient.isEmpty()) UsdtPage.WALLET else UsdtPage.AMOUNT)
    }
}

@Composable
internal fun UsdtWalletContent(
    wallet: UsdtWalletState,
    hideBalance: Boolean,
    onReceive: () -> Unit,
    onSend: () -> Unit,
    onBack: () -> Unit,
    onActivityClick: (UsdtTransfer) -> Unit = {},
) {
    val settings = settingsViewModel
    val app = appViewModel
    val allowSwipe by settings?.enableSwipeToHideBalance?.collectAsStateWithLifecycle() ?: remember {
        mutableStateOf(false)
    }
    Box(modifier = Modifier.fillMaxSize().background(Colors.Black).blockPointerInputPassthrough()) {
        UsdtCoinIllustration(
            modifier = Modifier.align(Alignment.TopEnd)
                .offset(x = 81.dp, y = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 4.dp)
                .scale(scaleX = -1f, scaleY = 1f)
        )
        Column {
            AppTopBar(
                titleText = "USDT",
                onBackClick = onBack,
                icon = R.drawable.tether_circle,
                actions = { DrawerNavIcon() }
            )
            LazyColumn(modifier = Modifier.padding(horizontal = 16.dp)) {
                item {
                    VerticalSpacer(16.dp)
                    UsdtAmountHeader(
                        amount = wallet.balance?.let { usdtFormatAmount(it) } ?: "—",
                        displayAmount = wallet.balance?.let { usdtOverviewAmount(it) },
                        hideBalance = hideBalance,
                        onToggleHide = if (allowSwipe) ({ settings?.setHideBalance(!hideBalance) }) else null,
                        modifier = Modifier.testTag("UsdtBalance")
                    )
                    VerticalSpacer(32.dp)
                }
                itemsIndexed(wallet.transfers, key = { _, transfer -> transfer.id }) { index, transfer ->
                    val heading = activityGroupTitleResource(transfer.timestamp)
                    if (index == 0 || activityGroupTitleResource(wallet.transfers[index - 1].timestamp) != heading) {
                        Caption13Up(
                            stringResource(heading),
                            color = Colors.White64,
                            modifier = Modifier.padding(top = if (index == 0) 0.dp else 16.dp, bottom = 16.dp)
                        )
                    }
                    UsdtActivityRow(transfer, hideBalance, onClick = { onActivityClick(transfer) })
                    VerticalSpacer(16.dp)
                }
                item {
                    VerticalSpacer(120.dp)
                }
            }
        }
        TabBar(onSendClick = onSend, onReceiveClick = onReceive, onScanClick = {
            app?.showScannerSheet(showBackButton = false)
        })
    }
}

@Composable
internal fun UsdtCoinIllustration(modifier: Modifier = Modifier) {
    Image(
        painterResource(R.drawable.tether_coin),
        contentDescription = null,
        modifier = modifier.size(256.dp).offset(y = 32.dp)
    )
}

/** The review's funding source slot: the USDT/Spending picker while Spending can pay, else none. */
private fun usdtPaySourceSlot(
    state: UsdtSendState,
    spendingSats: ULong,
    onSelect: (UsdtPaySource) -> Unit,
): (@Composable () -> Unit)? {
    if (!state.canPayFromSpending && state.source != UsdtPaySource.SPENDING) return null
    return {
        UsdtPaySourceButton(
            source = state.source,
            spendingSats = spendingSats,
            enabled = !state.busy && !state.submitted,
            onSelect = onSelect,
        )
    }
}

/** Pays a USDT address from USDT or from Spending, in the existing funding source picker. */
@Composable
private fun UsdtPaySourceButton(
    source: UsdtPaySource,
    spendingSats: ULong,
    enabled: Boolean,
    onSelect: (UsdtPaySource) -> Unit,
) {
    val uiState = remember(source, spendingSats) {
        SendUiState(
            canSwitchFundingSource = true,
            fundingOptions = persistentListOf(
                SendFundingOption(SendFundingSource.Usdt, enabled = true),
                SendFundingOption(SendFundingSource.Spending, balance = spendingSats, enabled = true),
            ),
            paykitUsesUsdt = source == UsdtPaySource.USDT,
            payMethod = SendMethod.LIGHTNING,
        )
    }
    SendFundingSourceButton(
        uiState = uiState,
        onClick = { onSelect(if (it == SendFundingSource.Spending) UsdtPaySource.SPENDING else UsdtPaySource.USDT) },
        interactionsEnabled = enabled,
    )
}

internal val UsdtDestination.label: String get() = when (this) {
    UsdtDestination.STABLE -> "Stable"
    UsdtDestination.ETHEREUM -> "Ethereum"
    UsdtDestination.ARBITRUM -> "Arbitrum One"
    UsdtDestination.POLYGON -> "Polygon"
    UsdtDestination.PLASMA -> "Plasma"
    UsdtDestination.BASE -> "Base"
    UsdtDestination.BSC -> "BNB Smart Chain"
    UsdtDestination.SOLANA -> "Solana"
    UsdtDestination.TRON -> "Tron"
}

@Composable
internal fun UsdtRefreshEffect(
    viewModel: UsdtViewModel,
    pending: Boolean = false,
    receiving: Boolean = false,
    onReceived: () -> Boolean = { true },
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val app = appViewModel
    val isPending by rememberUpdatedState(pending)
    val isReceiving by rememberUpdatedState(receiving)
    val wallet by viewModel.wallet.collectAsStateWithLifecycle()
    val receipt = wallet.pendingReceipts.firstOrNull()
    val sheet = app?.currentSheet?.collectAsStateWithLifecycle()?.value
    val transactionSheet = app?.transactionSheet?.collectAsStateWithLifecycle()?.value
    val canReceive = onReceived() && (receiving || sheet == null) &&
        transactionSheet == NewTransactionSheetDetails.EMPTY
    val canPresent by rememberUpdatedState(canReceive)
    LaunchedEffect(receipt?.id, canReceive, lifecycle) {
        if (receipt != null && canReceive) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                app.showTransactionSheet(
                    NewTransactionSheetDetails(
                        type = NewTransactionSheetType.ONCHAIN,
                        direction = NewTransactionSheetDirection.RECEIVED,
                        usdtAmount = receipt.amount,
                        usdtTransferId = receipt.id,
                    ),
                    shouldShow = {
                        canPresent && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            app.transactionSheet.value == NewTransactionSheetDetails.EMPTY &&
                            viewModel.consumeReceipt(receipt.id)
                    },
                )
            }
        }
    }
    LaunchedEffect(lifecycle, viewModel, app) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                viewModel.refresh(history = true)
                delay(if (isReceiving || isPending) 10.seconds else 30.seconds)
            }
        }
    }
}

internal enum class UsdtPage {
    WALLET,
    RECIPIENT,
    MANUAL,
    AMOUNT,
}

@Preview
@Composable
private fun Preview() {
    AppThemeSurface {
        UsdtWalletContent(UsdtWalletState(balance = 100_000_000u), false, {}, {}, {})
    }
}
