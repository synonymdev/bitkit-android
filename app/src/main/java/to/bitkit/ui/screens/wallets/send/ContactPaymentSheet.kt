package to.bitkit.ui.screens.wallets.send

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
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
import kotlinx.collections.immutable.persistentListOf
import to.bitkit.R
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitPaymentRequestDraft
import to.bitkit.models.PubkyProfile
import to.bitkit.models.transactionSpeedUiText
import to.bitkit.services.paykit.PaykitPublicEndpoint
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption
import to.bitkit.ui.components.MoneySSB
import to.bitkit.ui.components.NumberPadActionButton
import to.bitkit.ui.components.PaykitAmountDisplay
import to.bitkit.ui.components.PaymentAuthorizationHost
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.SendCell
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.paymentrequests.PaymentRequestAmountContent
import to.bitkit.ui.screens.paymentrequests.PaymentRequestDisplay
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPayOption
import to.bitkit.ui.screens.paymentrequests.SpendingOnchainFee
import to.bitkit.ui.screens.paymentrequests.contactFor
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.viewmodels.AmountInputViewModel
import kotlin.time.Instant

@Composable
fun ContactPaymentSheet(
    publicKey: String,
    onClose: () -> Unit,
    onLockChange: (Boolean) -> Unit = {},
    viewModel: ContactPaymentViewModel = hiltViewModel(),
    amountInputViewModel: AmountInputViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(uiState.isLocked) { onLockChange(uiState.isLocked) }
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val contact = contacts.contactFor(publicKey)

    LaunchedEffect(publicKey) { viewModel.load(publicKey) }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect {
            when (it) {
                ContactPaymentEffect.Close -> onClose()
            }
        }
    }
    BackHandler { if (!viewModel.back()) onClose() }

    val modifier = Modifier
        .fillMaxSize()
        .testTag("ContactPaymentSheet")
    PaymentAuthorizationHost(
        useBiometrics = uiState.authorization,
        pinDescriptionRes = R.string.security__pin_send,
        onCancel = viewModel::onAuthorizationCancelled,
        onVerify = viewModel::onAuthorized,
        modifier = Modifier.sheetHeight()
    ) {
        when (uiState.step) {
            ContactPaymentStep.AMOUNT -> PaymentRequestAmountContent(
                amountInputViewModel = amountInputViewModel,
                initialDraft = PaykitPaymentRequestDraft(
                    amount = PaykitAmount(PaykitAsset.BTC, uiState.sats),
                    note = "",
                    expiresAt = Instant.DISTANT_FUTURE,
                ),
                contact = contact,
                onBack = onClose,
                onContinue = { viewModel.setAmount(it.amount.atomic) },
                allowedAssets = persistentListOf(PaykitAsset.BTC),
                modifier = modifier
            )

            ContactPaymentStep.REVIEW -> ReviewContent(
                uiState = uiState,
                contact = contact,
                onBack = { viewModel.back() },
                onSelectOption = viewModel::selectOption,
                onPay = viewModel::pay,
                modifier = modifier
            )

            ContactPaymentStep.PUBLIC_ENDPOINTS -> PublicEndpointsContent(
                uiState = uiState,
                contact = contact,
                onBack = { viewModel.back() },
                onSelect = viewModel::selectPublicEndpoint,
                modifier = modifier
            )
        }
    }

    uiState.confirmation?.let {
        AppAlertDialog(
            title = stringResource(R.string.wallet__payment_request_confirm_title),
            text = stringResource(PaymentRequestDisplay.confirmationRes(it.reason)),
            confirmText = stringResource(R.string.wallet__payment_request_pay),
            dismissText = stringResource(R.string.common__cancel),
            onConfirm = viewModel::confirmPay,
            onDismiss = viewModel::dismissConfirmation,
            confirmTestTag = "ContactPaymentConfirmYes",
            modifier = Modifier.testTag("ContactPaymentConfirmDialog")
        )
    }
}

@Composable
private fun ReviewContent(
    uiState: ContactPaymentUiState,
    contact: PubkyProfile,
    onBack: () -> Unit,
    onSelectOption: (PaymentRequestPayOption) -> Unit,
    onPay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        SheetTopBar(
            titleText = stringResource(R.string.wallet__send_review),
            onBack = if (uiState.isPaying) null else onBack,
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(32.dp),
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            VerticalSpacer(0.dp)
            PaykitAmountDisplay(
                amount = PaykitAmount(PaykitAsset.BTC, uiState.sats),
                modifier = Modifier.testTag("ContactPaymentReviewAmount")
            )
            SendCell(caption = stringResource(R.string.wallet__send_to)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PubkyContactAvatar(profile = contact, size = 32.dp)
                    BodySSB(text = contact.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            val publicOption = uiState.publicEndpoint?.let { ContactPaymentRefusal.option(it) }
            if (publicOption != null) {
                SendCell(caption = stringResource(R.string.wallet__contact_pay_public_title)) {
                    BodySSB(
                        text = stringResource(publicOption.titleRes),
                        color = publicOption.color,
                        modifier = Modifier.testTag("ContactPaymentPublicEndpoint")
                    )
                }
            } else {
                PayFrom(selected = uiState.option, onSelect = onSelectOption)
            }
            when (uiState.option) {
                PaymentRequestPayOption.SAVINGS -> OnchainFee(uiState)
                PaymentRequestPayOption.SPENDING -> uiState.spendingOnchainFeeSats?.let { SpendingOnchainFee(it) }
                else -> Unit
            }
        }
        VerticalSpacer(16.dp)
        PrimaryButton(
            text = stringResource(R.string.wallet__payment_request_pay),
            onClick = onPay,
            enabled = uiState.canPay,
            isLoading = uiState.isPaying,
            modifier = Modifier.testTag("ContactPaymentPay")
        )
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
                    text = stringResource(option.titleRes),
                    color = option.color,
                    onClick = { onSelect(option) },
                    modifier = Modifier
                        .alpha(if (isSelected) 1f else 0.5f)
                        .semantics { this.selected = isSelected }
                        .testTag("ContactPaymentPayFrom-${option.name.lowercase()}")
                )
            }
        }
    }
}

@Composable
private fun OnchainFee(uiState: ContactPaymentUiState) {
    SendCell(caption = stringResource(R.string.wallet__send_fee_and_speed)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.testTag("ContactPaymentFee")
        ) {
            BodySSB(text = uiState.speed.transactionSpeedUiText(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            uiState.estimatedFeeSats?.let { MoneySSB(sats = it.toLong(), showSymbol = true) }
        }
    }
}

@Composable
private fun PublicEndpointsContent(
    uiState: ContactPaymentUiState,
    contact: PubkyProfile,
    onBack: () -> Unit,
    onSelect: (PaykitPublicEndpoint) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        SheetTopBar(titleText = stringResource(R.string.wallet__contact_pay_public_title), onBack = onBack)
        BodyM(
            text = stringResource(R.string.wallet__contact_pay_public_description).replace("{name}", contact.name),
            color = Colors.White64,
        )
        if (uiState.isClockBehind) {
            VerticalSpacer(8.dp)
            BodyM(text = stringResource(R.string.wallet__contact_pay_clock_behind), color = Colors.Yellow)
        }
        VerticalSpacer(24.dp)
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(uiState.publicEndpoints, key = { it.key }) { endpoint ->
                val option = ContactPaymentRefusal.option(endpoint) ?: return@items
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickableAlpha { onSelect(endpoint) }
                        .padding(vertical = 16.dp)
                        .testTag("ContactPaymentPublic-${endpoint.identifier}")
                ) {
                    BodyMSB(text = stringResource(option.titleRes), color = option.color)
                    Caption(
                        text = endpoint.payload,
                        color = Colors.White64,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }
                HorizontalDivider(color = Colors.White10)
            }
        }
    }
}

private val PaymentRequestPayOption.titleRes: Int
    get() = when (this) {
        PaymentRequestPayOption.SAVINGS -> R.string.wallet__savings__title
        else -> R.string.wallet__spending__title
    }

private val PaymentRequestPayOption.color
    get() = if (this == PaymentRequestPayOption.SAVINGS) Colors.Brand else Colors.Purple

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    val publicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    AppThemeSurface {
        BottomSheetPreview {
            ReviewContent(
                uiState = ContactPaymentUiState(
                    publicKey = publicKey,
                    step = ContactPaymentStep.REVIEW,
                    sats = 25_000uL,
                    option = PaymentRequestPayOption.SAVINGS,
                ),
                contact = PubkyProfile.placeholder(publicKey),
                onBack = {},
                onSelectOption = {},
                onPay = {},
                modifier = Modifier.sheetHeight()
            )
        }
    }
}
