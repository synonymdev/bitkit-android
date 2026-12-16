package to.bitkit.ui.screens.paymentrequests

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import to.bitkit.R
import to.bitkit.ext.UiDateStyle
import to.bitkit.models.PubkyProfile
import to.bitkit.models.transactionSpeedUiText
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.MoneySSB
import to.bitkit.ui.components.NumberPadActionButton
import to.bitkit.ui.components.PaykitAmountDisplay
import to.bitkit.ui.components.PaymentAuthorizationHost
import to.bitkit.ui.components.PaymentRequestSummary
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SendCell
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.usdtExactAmount
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.subscriptions.frequencyText
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.uiDateText

@Composable
fun PaymentRequestSheet(
    request: PaykitIncomingRequest,
    onClose: () -> Unit,
    onLockChange: (Boolean) -> Unit = {},
    viewModel: PaymentRequestSheetViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()

    LaunchedEffect(uiState.isLocked) { onLockChange(uiState.isLocked) }

    LaunchedEffect(request.key) { viewModel.load(request) }
    // A sheet closed with a question still up leaves no acceptance kept for its retry. A rotation keeps the sheet,
    // and the question with it.
    val activity = LocalActivity.current
    DisposableEffect(request.key) {
        onDispose { if (activity?.isChangingConfigurations != true) viewModel.forgetAcceptance(request) }
    }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect {
            when (it) {
                PaymentRequestSheetEffect.Close -> onClose()
            }
        }
    }

    PaymentAuthorizationHost(
        useBiometrics = uiState.authorization,
        pinDescriptionRes = R.string.security__pin_send,
        onCancel = viewModel::onAuthorizationCancelled,
        onVerify = viewModel::onAuthorized,
        modifier = Modifier.sheetHeight()
    ) {
        Content(
            uiState = uiState,
            request = request,
            contact = contacts.contactFor(request.payee),
            onSelectOption = viewModel::selectOption,
            onPay = viewModel::pay,
            onEnableUsdt = viewModel::enableUsdt,
            onDecline = viewModel::decline,
            modifier = Modifier.fillMaxSize()
        )
    }

    uiState.confirmation?.let {
        AppAlertDialog(
            title = stringResource(R.string.wallet__payment_request_confirm_title),
            text = stringResource(PaymentRequestDisplay.confirmationRes(it.reason)),
            confirmText = stringResource(R.string.wallet__payment_request_pay),
            dismissText = stringResource(R.string.common__cancel),
            onConfirm = viewModel::confirmPay,
            onDismiss = viewModel::dismissConfirmation,
            confirmTestTag = "PaymentRequestConfirmYes",
            modifier = Modifier.testTag("PaymentRequestConfirmDialog")
        )
    }
}

@Composable
private fun Content(
    uiState: PaymentRequestSheetUiState,
    request: PaykitIncomingRequest,
    contact: PubkyProfile,
    onSelectOption: (PaymentRequestPayOption) -> Unit,
    onPay: () -> Unit,
    onEnableUsdt: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = if (uiState.option == PaymentRequestPayOption.SAVINGS) Colors.Brand else Colors.Purple
    Column(
        modifier = modifier
            .fillMaxWidth()
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("PaymentRequestSheet")
    ) {
        SheetTopBar(titleText = stringResource(R.string.wallet__payment_request))
        Column(
            verticalArrangement = Arrangement.spacedBy(32.dp),
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            VerticalSpacer(0.dp)
            request.amount.toPaykitAmount()?.let {
                PaykitAmountDisplay(amount = it, modifier = Modifier.testTag("PaymentRequestAmount"))
            }
            PaymentRequestSummary(
                profile = contact,
                note = request.note.takeIf { it.isNotBlank() },
                accentColor = accent,
            )
            // A proposed subscription says so, and how often it is due.
            request.recurrence?.let {
                SendCell(caption = stringResource(R.string.subscriptions__subscription)) {
                    BodySSB(text = frequencyText(it), modifier = Modifier.testTag("PaymentRequestFrequency"))
                }
            }
            request.expiresAtMs?.let { expiresAtMs ->
                SendCell(caption = stringResource(R.string.wallet__payment_request_expires)) {
                    BodySSB(
                        text = uiDateText((expiresAtMs / 1000).toULong(), UiDateStyle.DATE_TIME),
                        modifier = Modifier.testTag("PaymentRequestExpiry")
                    )
                }
            }
            if (request.isUsdt) {
                UsdtFee(uiState.usdtFeeCap)
            } else {
                PayFrom(selected = uiState.option, onSelect = onSelectOption)
                when (uiState.option) {
                    PaymentRequestPayOption.SAVINGS -> OnchainFee(uiState)
                    PaymentRequestPayOption.SPENDING -> uiState.spendingOnchainFeeSats?.let { SpendingOnchainFee(it) }
                    else -> Unit
                }
            }
        }
        VerticalSpacer(16.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            // A subscription the user pays ends with Cancel on its detail, never here.
            if (!request.isSubscribed) {
                SecondaryButton(
                    text = stringResource(R.string.wallet__payment_request_dismiss),
                    onClick = onDecline,
                    enabled = !uiState.isPaying,
                    isLoading = uiState.isDeclining,
                    testTag = "PaymentRequestDecline",
                    modifier = Modifier.weight(1f)
                )
            }
            when {
                // A build without USDT only dismisses a USDT request.
                request.isUsdt && !uiState.isUsdtAvailable -> Unit
                request.isUsdt && !uiState.isUsdtEnabled -> PrimaryButton(
                    text = stringResource(R.string.usdt__enable),
                    onClick = onEnableUsdt,
                    enabled = !uiState.isDeclining,
                    isLoading = uiState.isEnablingUsdt,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("PaymentRequestEnableUsdt")
                )

                else -> PrimaryButton(
                    text = stringResource(R.string.wallet__payment_request_pay),
                    onClick = onPay,
                    enabled = uiState.canPay && !uiState.isDeclining,
                    isLoading = uiState.isPaying,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("PaymentRequestConfirmPay")
                )
            }
        }
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun PayFrom(
    selected: PaymentRequestPayOption?,
    onSelect: (PaymentRequestPayOption) -> Unit,
) {
    SendCell(caption = stringResource(R.string.wallet__payment_request_pay_from)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(PaymentRequestPayOption.SPENDING, PaymentRequestPayOption.SAVINGS).forEach { option ->
                val isSelected = option == selected
                NumberPadActionButton(
                    text = stringResource(
                        if (option == PaymentRequestPayOption.SPENDING) {
                            R.string.wallet__spending__title
                        } else {
                            R.string.wallet__savings__title
                        }
                    ),
                    color = if (option == PaymentRequestPayOption.SPENDING) Colors.Purple else Colors.Brand,
                    onClick = { onSelect(option) },
                    modifier = Modifier
                        .alpha(if (isSelected) 1f else 0.5f)
                        .semantics { this.selected = isSelected }
                        .testTag("PaymentRequestPayFrom-${option.name.lowercase()}")
                )
            }
        }
    }
}

@Composable
private fun OnchainFee(uiState: PaymentRequestSheetUiState) {
    SendCell(caption = stringResource(R.string.wallet__send_fee_and_speed)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.testTag("PaymentRequestFee")
        ) {
            BodySSB(text = uiState.speed.transactionSpeedUiText(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            uiState.estimatedFeeSats?.let { MoneySSB(sats = it.toLong(), showSymbol = true) }
        }
    }
}

@Composable
internal fun SpendingOnchainFee(feeSats: ULong) {
    SendCell(caption = stringResource(R.string.wallet__payment_request_spending_onchain_fee)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.testTag("PaymentRequestSpendingOnchainFee")
        ) {
            BodySSB(text = "≤")
            MoneySSB(sats = feeSats.toLong(), showSymbol = true)
        }
    }
}

@Composable
private fun UsdtFee(feeCap: ULong?) {
    SendCell(caption = stringResource(R.string.wallet__send_fee_and_speed)) {
        BodySSB(
            text = feeCap?.let { "$" + usdtExactAmount(it) } ?: "",
            modifier = Modifier.testTag("PaymentRequestFee")
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    val request = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32)),
        payee = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
        amount = Amount("btc", "0.00025"),
        note = "Dinner",
        expiresAtMs = 1_800_000_000_000,
        status = PaykitIncomingRequest.Status.PAYABLE,
        manualOnly = false,
    )
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = PaymentRequestSheetUiState(request = request, option = PaymentRequestPayOption.SAVINGS),
                request = request,
                contact = PubkyProfile.placeholder(request.payee),
                onSelectOption = {},
                onPay = {},
                onEnableUsdt = {},
                onDecline = {},
                modifier = Modifier.sheetHeight()
            )
        }
    }
}
