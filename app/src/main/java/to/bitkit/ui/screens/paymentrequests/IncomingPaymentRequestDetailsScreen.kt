package to.bitkit.ui.screens.paymentrequests

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ext.UiDateStyle
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.ui.components.AddTagButton
import to.bitkit.ui.components.AddTagSheet
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.PaykitAmountDisplay
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.TagButton
import to.bitkit.ui.components.Title
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.ZigzagDivider
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.uiDateText
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun IncomingPaymentRequestDetailsScreen(
    key: String,
    onBack: () -> Unit,
    onPay: (PaykitIncomingRequest, ImmutableList<String>) -> Unit,
    viewModel: PaymentRequestsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val request = uiState.items.firstOrNull { it.key == key }

    IncomingPaymentRequestDetailsContent(
        request = request,
        contact = request?.let { contacts.contactFor(it.counterparty) },
        onBack = onBack,
        onPay = onPay,
        onDismiss = { scope.launch { if (viewModel.dismiss(it)) onBack() } },
        isLoading = !uiState.hasLoaded,
    )
}

@Composable
internal fun IncomingPaymentRequestDetailsContent(
    request: PaymentRequestItem?,
    contact: PubkyProfile?,
    onBack: () -> Unit,
    onPay: (PaykitIncomingRequest, ImmutableList<String>) -> Unit,
    onDismiss: (PaykitIncomingRequest) -> Unit,
    modifier: Modifier = Modifier,
    isLoading: Boolean = false,
) {
    var selectedTags by remember(request?.key) { mutableStateOf<ImmutableList<String>>(persistentListOf()) }
    var isAddingTag by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Colors.Black)
            .navigationBarsPadding()
            .testTag("PaymentRequestDetailsScreen")
    ) {
        AppTopBar(
            titleText = stringResource(R.string.wallet__payment_request),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )
        if (request == null || contact == null) {
            if (isLoading) return@Column
            FillHeight()
            BodyM(
                text = stringResource(R.string.wallet__payment_request_status_unavailable),
                color = Colors.White64,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            FillHeight()
            return@Column
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            VerticalSpacer(16.dp)
            AmountAndStatus(request, contact)
            VerticalSpacer(24.dp)
            DateAndTime(request)
            VerticalSpacer(20.dp)
            Counterparty(request, contact)
            request.stopReason?.let {
                VerticalSpacer(16.dp)
                Caption13Up(
                    text = contact.name,
                    color = Colors.White64,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                VerticalSpacer(8.dp)
                BodyM(text = "“$it”", modifier = Modifier.testTag("PaymentRequestStopReason"))
            }
            VerticalSpacer(16.dp)
            HorizontalDivider(color = Colors.White10)
            VerticalSpacer(16.dp)
            if (!request.isReadOnly) {
                PaymentRequestTags(
                    tags = selectedTags,
                    onRemove = { selectedTags = (selectedTags - it).toImmutableList() },
                    onAdd = { isAddingTag = true },
                )
                VerticalSpacer(16.dp)
                HorizontalDivider(color = Colors.White10)
                VerticalSpacer(16.dp)
            }
            Caption13Up(text = stringResource(R.string.wallet__payment_request_note), color = Colors.White64)
            VerticalSpacer(8.dp)
            ZigzagDivider()
            Title(
                text = request.note.ifBlank { stringResource(R.string.wallet__payment_request) },
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Colors.White10)
                    .padding(24.dp)
            )
        }

        request.payable?.let { payable ->
            Actions(
                isDismissing = request.isBusy,
                onDismiss = { onDismiss(payable) },
                onPay = { onPay(payable, selectedTags) },
            )
        }
    }

    if (isAddingTag) {
        AddTagSheet(
            onDismiss = { isAddingTag = false },
            onSave = { tag ->
                selectedTags = (selectedTags + tag.trim()).filter(String::isNotBlank).distinct().toImmutableList()
                isAddingTag = false
            },
        )
    }
}

@Composable
private fun AmountAndStatus(request: PaymentRequestItem, contact: PubkyProfile) {
    Caption13Up(
        text = stringResource(R.string.wallet__payment_request_requested_amount),
        color = Colors.White64,
    )
    VerticalSpacer(8.dp)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        request.amount?.let {
            PaykitAmountDisplay(
                amount = it,
                prefix = request.amountPrefix,
                modifier = Modifier.weight(1f)
            )
        }
        if (request.isPaid) {
            PaymentRequestRailIcon(request = request, size = 48.dp)
        } else {
            PubkyContactAvatar(profile = contact, size = 48.dp)
        }
    }
    BodyM(
        text = paymentRequestUsdtStatus(request) ?: stringResource(request.statusRes),
        color = Colors.White64,
        modifier = Modifier.testTag("PaymentRequestDetailsStatus")
    )
}

@Composable
private fun DateAndTime(request: PaymentRequestItem) {
    val createdAt = request.createdAtMs?.milliseconds?.inWholeSeconds?.toULong()
    val unknown = stringResource(R.string.wallet__payment_request_status_unavailable)
    // As the arrow of a paid one. One nothing was paid for yet is purple, unless it is already known to be in USDT.
    val isByRail = request.isPaid || request.paidWith == PaykitMethodAttempt.Rail.USDT
    val iconColor = if (isByRail) request.paidWith.colors().icon else Colors.Purple
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        RequestDetailCell(
            title = stringResource(R.string.wallet__payment_request_date),
            value = createdAt?.let { uiDateText(it, UiDateStyle.DATE) } ?: unknown,
            iconRes = R.drawable.ic_calendar,
            iconColor = iconColor,
            modifier = Modifier.weight(1f)
        )
        RequestDetailCell(
            title = stringResource(R.string.wallet__payment_request_time),
            value = createdAt?.let { uiDateText(it, UiDateStyle.TIME) } ?: unknown,
            iconRes = R.drawable.ic_clock,
            iconColor = iconColor,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun Counterparty(request: PaymentRequestItem, contact: PubkyProfile) {
    Caption13Up(
        text = stringResource(
            if (request.isMerchantRequest) R.string.wallet__send_to else R.string.wallet__payment_request_contact
        ),
        color = Colors.White64,
    )
    VerticalSpacer(8.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .background(Colors.Gray6, RoundedCornerShape(8.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        PubkyContactAvatar(profile = contact, size = 40.dp)
        BodyMSB(text = contact.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Actions(isDismissing: Boolean, onDismiss: () -> Unit, onPay: () -> Unit) {
    PaymentRequestActions(modifier = Modifier.padding(16.dp)) {
        SecondaryButton(
            text = stringResource(R.string.wallet__payment_request_dismiss),
            onClick = onDismiss,
            enabled = !isDismissing,
            isLoading = isDismissing,
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_x),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            },
            testTag = "PaymentRequestDetailsDismiss"
        )
        PrimaryButton(
            text = stringResource(R.string.wallet__payment_request_pay),
            onClick = onPay,
            enabled = !isDismissing,
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_coins),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
            },
            modifier = Modifier.testTag("PaymentRequestDetailsPay")
        )
    }
}

@Composable
private fun PaymentRequestTags(
    tags: ImmutableList<String>,
    onRemove: (String) -> Unit,
    onAdd: () -> Unit,
) {
    Caption13Up(text = stringResource(R.string.wallet__tags), color = Colors.White64)
    VerticalSpacer(8.dp)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tags.forEach { tag ->
            TagButton(
                text = tag,
                displayIconClose = true,
                onClick = { onRemove(tag) },
            )
        }
        AddTagButton(
            onClick = onAdd,
            modifier = Modifier.testTag("PaymentRequestAddTag")
        )
    }
}

@Composable
private fun RequestDetailCell(
    title: String,
    value: String,
    @DrawableRes iconRes: Int,
    iconColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Caption13Up(text = title, color = Colors.White64)
        VerticalSpacer(8.dp)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = iconColor,
                modifier = Modifier.size(16.dp)
            )
            BodySSB(text = value, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        VerticalSpacer(12.dp)
        HorizontalDivider(color = Colors.White10)
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    val payee = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    AppThemeSurface {
        IncomingPaymentRequestDetailsContent(
            request = PaymentRequestItem.from(
                PaykitIncomingRequest(
                    id = RequestId(ByteArray(32), ByteArray(32)),
                    payee = payee,
                    amount = Amount("btc", "0.00025"),
                    note = "Dinner",
                    expiresAtMs = null,
                    status = PaykitIncomingRequest.Status.PAYABLE,
                    manualOnly = false,
                    createdAtMs = 1_800_000_000_000,
                ),
            ),
            contact = PubkyProfile.placeholder(payee),
            onBack = {},
            onPay = { _, _ -> },
            onDismiss = {},
        )
    }
}
