package to.bitkit.ui.screens.wallets.usdt

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtTransferStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import to.bitkit.R
import to.bitkit.ui.components.PaymentAuthentication
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.screens.subscriptions.SubscriptionSuccess
import to.bitkit.ui.screens.wallets.send.AutoPayOverlay
import to.bitkit.ui.screens.wallets.send.SendFundingSourceButton
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.theme.Colors
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.SendEvent
import to.bitkit.viewmodels.SendUiState
import kotlin.time.Duration.Companion.seconds

@Composable
fun PaykitUsdtReview(
    uiState: SendUiState,
    app: AppViewModel,
    onBack: () -> Unit,
    onDone: () -> Unit,
    onLockChange: (Boolean) -> Unit,
    viewModel: UsdtViewModel = hiltViewModel(),
    autoPayContent: (@Composable () -> Unit)? = null,
) {
    val wallet by viewModel.wallet.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val paymentActive = state.busy || state.authenticationRequired
    DisposableEffect(paymentActive) {
        onLockChange(paymentActive)
        onDispose { onLockChange(false) }
    }
    val isResultShown = state.submitted
    DisposableEffect(isResultShown) {
        if (isResultShown) app.onPaymentResultShown(true)
        onDispose { if (isResultShown) app.onPaymentResultShown(false) }
    }
    var details by remember { mutableStateOf(false) }
    var isAutomatic by remember { mutableStateOf(false) }
    val back = {
        if (!paymentActive) {
            if (state.submitted) onDone() else onBack()
        }
    }
    DisposableEffect(viewModel) {
        viewModel.sendPayment = app::sendPaykitUsdt
        viewModel.isSendPresented = true
        onDispose {
            viewModel.sendPayment = null
            viewModel.isSendPresented = false
        }
    }
    // None once the payment left USDT, while this review is still on its way out.
    val recipient = uiState.usdtRecipient.takeIf { uiState.paykitUsesUsdt }
    val needsQuote = recipient != null && !state.hasQuote && state.error == null && state.canQuote
    LaunchedEffect(needsQuote) {
        if (needsQuote) viewModel.quote(recipient, uiState.paykitAmount, UsdtDestination.ARBITRUM)
    }
    LaunchedEffect(Unit) {
        isAutomatic = app.takeInitialSubscriptionPaymentStart()
        if (!isAutomatic) return@LaunchedEffect
        payOnceQuoted(viewModel)
        // Nothing went out once its quote is gone, and the next one is the user's.
        viewModel.state.first { !it.hasQuote }
        isAutomatic = false
    }
    LaunchedEffect(state.quote, state.error) {
        if (recipient == null) return@LaunchedEffect
        if (state.quote == null && state.error == R.string.usdt__error_expired && uiState.isPaymentRequest) {
            viewModel.requote(recipient, uiState.paykitAmount, UsdtDestination.ARBITRUM)
        }
    }
    LaunchedEffect(state.submitted, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            followSubmittedPayment(viewModel)
        }
    }
    // A payment that went out by itself is the user's from the first question they turn down.
    val cancelAuthentication = {
        isAutomatic = false
        viewModel.cancelAuthentication()
    }
    BackHandler { if (state.authenticationRequired) cancelAuthentication() else back() }
    state.warning?.let { warning ->
        AppAlertDialog(
            title = stringResource(R.string.common__are_you_sure),
            text = stringResource(warning.message),
            confirmText = stringResource(R.string.wallet__send_yes),
            dismissText = stringResource(R.string.common__cancel),
            onConfirm = viewModel::acceptWarning,
            onDismiss = {
                isAutomatic = false
                viewModel.dismissWarning()
            }
        )
    }
    val transfer = wallet.transfers.firstOrNull { it.id == state.quote?.id }
    val isFirstPaymentPaid = uiState.isInitialSubscriptionPayment && state.submitted && !state.busy &&
        transfer?.status == UsdtTransferStatus.CONFIRMED
    if (isFirstPaymentPaid) {
        SubscriptionSuccess(onClose = onDone, paymentType = null, usdtAmount = transfer.amount)
    } else if (details && transfer != null) {
        UsdtActivityDetail(transfer, settings.hideBalance, wallet.address, containerColor = Colors.Gray7) {
            details = false
        }
    } else {
        Box {
            Column(
                Modifier.sheetHeight().background(Colors.Gray7)
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp)
            ) {
                if (state.authenticationRequired) {
                    PaymentAuthentication(
                        settings.isBiometricEnabled,
                        cancelAuthentication,
                        viewModel::authenticationVerified,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                } else {
                    UsdtPaymentContent(
                        wallet, state, UsdtPage.AMOUNT,
                        uiState.usdtRecipient.orEmpty(), uiState.paykitAmount, UsdtDestination.ARBITRUM,
                        onRecipientChange = {},
                        onAmountChange = {},
                        onRecipientContinue = {},
                        onPageChange = { back() },
                        onBack = back,
                        onReview = {
                            isAutomatic = false
                            recipient?.let { viewModel.quote(it, uiState.paykitAmount, UsdtDestination.ARBITRUM) }
                        },
                        onConfirm = {
                            isAutomatic = false
                            viewModel.confirm()
                        },
                        onDone = onDone,
                        onDetails = { details = true },
                        onRetryRecovery = { viewModel.retryRecovery() },
                        hideBalance = settings.hideBalance,
                        amountEditable = false,
                        isPaymentRequest = uiState.isPaymentRequest,
                        paymentRequestNote = uiState.paymentRequestNote,
                        requestWarnings = uiState.requestWarnings,
                        isMerchantRequest = uiState.isMerchantPaymentRequest,
                        contact = uiState.contactPaymentProfile,
                        // Until another screen takes over, also while the balance picked instead loads its fee.
                        isSwitching = uiState.isFundingSourceLoading || !uiState.paykitUsesUsdt,
                        fundingSource = if (uiState.canSwitchConfirmFundingSource) {
                            {
                                SendFundingSourceButton(
                                    uiState = uiState,
                                    onClick = { app.setSendEvent(SendEvent.PaymentMethodSelect(it)) },
                                    interactionsEnabled = !paymentActive && !state.submitted,
                                    confirmation = true,
                                )
                            }
                        } else {
                            null
                        },
                    )
                }
            }
            AutoPayOverlay(isVisible = isAutomatic && (state.busy || needsQuote), content = autoPayContent)
        }
    }
}

/** Pays the reviewed USDT by itself once it is quoted. One that can't be, or not from USDT, is left to the user. */
internal suspend fun payOnceQuoted(viewModel: UsdtViewModel) {
    val quoted = viewModel.state.first { it.hasQuote || it.error != null }
    if (quoted.quote != null) viewModel.confirm()
}

private suspend fun followSubmittedPayment(viewModel: UsdtViewModel) {
    if (!viewModel.state.value.submitted) return
    viewModel.waitForTransfer()
    while (viewModel.wallet.value.transfers.any {
            it.id == viewModel.state.value.quote?.id && it.status == UsdtTransferStatus.PENDING
        }
    ) {
        delay(10.seconds)
        viewModel.refresh()
    }
}
