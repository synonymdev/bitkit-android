package to.bitkit.ui.screens.paymentrequests

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import to.bitkit.R
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.PaykitAmountCell
import to.bitkit.ui.components.PaykitCreditDialog
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.screens.subscriptions.frequencyText
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.shared.util.outerGlow
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent

@Composable
fun PaymentRequestsScreen(
    viewModel: PaymentRequestsViewModel,
    onBack: () -> Unit,
    onPay: (PaykitIncomingRequest) -> Unit,
    onRequestPayment: () -> Unit,
    onSubscription: (String) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()

    PaymentRequestsContent(
        uiState = uiState,
        contacts = contacts.toImmutableList(),
        onBack = onBack,
        onPay = onPay,
        onDecline = viewModel::decline,
        onCancel = viewModel::cancel,
        onRequestPayment = onRequestPayment,
        onSubscription = onSubscription,
    )

    val creditQuestion by viewModel.creditQuestion.collectAsStateWithLifecycle()
    creditQuestion?.let {
        PaykitCreditDialog(question = it, onConfirm = viewModel::acceptCredit, onDismiss = viewModel::dismissCredit)
    }
}

/** The payment requests list and its Request Payment button, as Subscriptions' Payments tab shows them. */
@Composable
fun PaymentRequestsTab(
    viewModel: PaymentRequestsViewModel,
    onPay: (PaykitIncomingRequest) -> Unit,
    onRequestPayment: () -> Unit,
    modifier: Modifier = Modifier,
    onSubscription: (String) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()

    PaymentRequestsBody(
        uiState = uiState,
        contacts = contacts.toImmutableList(),
        onPay = onPay,
        onDecline = viewModel::decline,
        onCancel = viewModel::cancel,
        onRequestPayment = onRequestPayment,
        onSubscription = onSubscription,
        modifier = modifier,
    )
}

@Composable
internal fun PaymentRequestsContent(
    uiState: PaymentRequestsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onBack: () -> Unit,
    onPay: (PaykitIncomingRequest) -> Unit,
    onDecline: (PaykitIncomingRequest) -> Unit,
    onCancel: (PaykitSentRequest) -> Unit,
    onRequestPayment: () -> Unit,
    modifier: Modifier = Modifier,
    onSubscription: (String) -> Unit = {},
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
    ) {
        AppTopBar(
            titleText = stringResource(R.string.wallet__payment_requests),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )
        PaymentRequestsBody(
            uiState = uiState,
            contacts = contacts,
            onPay = onPay,
            onDecline = onDecline,
            onCancel = onCancel,
            onRequestPayment = onRequestPayment,
            onSubscription = onSubscription,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun PaymentRequestsBody(
    uiState: PaymentRequestsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onPay: (PaykitIncomingRequest) -> Unit,
    onDecline: (PaykitIncomingRequest) -> Unit,
    onCancel: (PaykitSentRequest) -> Unit,
    onRequestPayment: () -> Unit,
    onSubscription: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val (activeIncoming, pastIncoming) = uiState.incoming.partition {
        PaymentRequestDisplay.isActive(it.status) || uiState.needsCheck(it)
    }
    val activeSent = uiState.sent.filter { PaymentRequestDisplay.isActive(it) }
    val pastSent = uiState.sent.filterNot { PaymentRequestDisplay.isActive(it) }
    Column(modifier = modifier.testTag("PaymentRequestsScreen")) {
        val isEmpty = uiState.incoming.isEmpty() && uiState.sent.isEmpty() && uiState.duePeriods.isEmpty()
        if (!uiState.isIdentityChecked) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    // On the box: the indicator itself has no size of its own, so it is never laid out as shown.
                    .testTag("PaymentRequestsLoading")
            ) {
                GradientCircularProgressIndicator()
            }
        } else if (uiState.hasLoaded && isEmpty) {
            EmptyState(modifier = Modifier.weight(1f))
        } else {
            LazyColumn(
                contentPadding = PaddingValues(top = 24.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 16.dp),
            ) {
                if (activeIncoming.isNotEmpty() || activeSent.isNotEmpty() || uiState.duePeriods.isNotEmpty()) {
                    item { SectionTitle(stringResource(R.string.wallet__payment_requests_section)) }
                    duePeriodCards(uiState, contacts, onPay, onSubscription)
                    incomingCards(activeIncoming, uiState, contacts, onPay, onDecline)
                    sentCards(activeSent, uiState, contacts, onCancel)
                }
                if (pastIncoming.isNotEmpty() || pastSent.isNotEmpty()) {
                    item { SectionTitle(stringResource(R.string.wallet__payment_requests_earlier)) }
                    incomingCards(pastIncoming, uiState, contacts, onPay, onDecline)
                    sentCards(pastSent, uiState, contacts, onCancel)
                }
            }
        }
        when {
            !uiState.isIdentityChecked -> Unit
            uiState.isUnavailable -> BodyM(
                text = stringResource(R.string.contacts__ring_pay_unavailable),
                color = Colors.White64,
                modifier = Modifier
                    .padding(16.dp)
                    .testTag("PaymentRequestsUnavailable"),
            )

            else -> PrimaryButton(
                text = stringResource(R.string.wallet__payment_request_request_payment),
                onClick = onRequestPayment,
                modifier = Modifier
                    .padding(16.dp)
                    .testTag("PaymentRequestRequestPayment")
            )
        }
    }
}

private fun LazyListScope.incomingCards(
    requests: List<PaykitIncomingRequest>,
    uiState: PaymentRequestsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onPay: (PaykitIncomingRequest) -> Unit,
    onDecline: (PaykitIncomingRequest) -> Unit,
) {
    items(requests, key = { it.key }) { request ->
        val needsCheck = uiState.needsCheck(request)
        // A payment that may already have gone out is never offered again.
        val canAct = request.canAct && !needsCheck
        PaymentRequestCard(
            contact = contacts.contactFor(request.payee),
            amount = request.amount.toPaykitAmount(),
            note = request.note,
            status = stringResource(
                if (needsCheck) {
                    R.string.wallet__payment_request_needs_check
                } else {
                    PaymentRequestDisplay.statusRes(request.status)
                }
            ),
            testTagId = request.id.requestHash.toHex(),
            isBusy = request.key in uiState.busyKeys,
            onPay = { onPay(request) }.takeIf { canAct && !uiState.isUnavailable },
            onDecline = { onDecline(request) }.takeIf { canAct && !uiState.isUnavailable },
        )
    }
}

private fun LazyListScope.duePeriodCards(
    uiState: PaymentRequestsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onPay: (PaykitIncomingRequest) -> Unit,
    onSubscription: (String) -> Unit,
) {
    items(uiState.duePeriods, key = { "period-${it.key}" }) { request ->
        val needsCheck = uiState.needsCheck(request)
        // No Dismiss: a subscription is cancelled on its own screen.
        PaymentRequestCard(
            contact = contacts.contactFor(request.payee),
            amount = request.amount.toPaykitAmount(),
            note = request.note.ifBlank { stringResource(R.string.subscriptions__subscription) },
            // A subscription, and how often it is due, until a payment may need checking.
            status = if (needsCheck) {
                stringResource(R.string.wallet__payment_request_needs_check)
            } else {
                listOfNotNull(
                    stringResource(R.string.subscriptions__subscription),
                    request.recurrence?.let { frequencyText(it) },
                ).joinToString(" · ")
            },
            testTagId = "period-${request.id.requestHash.toHex()}",
            isBusy = request.key in uiState.busyKeys,
            onPay = { onPay(request) }.takeIf { !needsCheck },
            onClick = { onSubscription(request.key) },
        )
    }
}

private fun LazyListScope.sentCards(
    requests: List<PaykitSentRequest>,
    uiState: PaymentRequestsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onCancel: (PaykitSentRequest) -> Unit,
) {
    items(requests, key = { it.id }) { request ->
        PaymentRequestCard(
            contact = contacts.contactFor(request.payer),
            amount = request.paykitAmount,
            note = request.note,
            status = stringResource(PaymentRequestDisplay.statusRes(request)),
            testTagId = request.id,
            isBusy = request.id in uiState.busyKeys,
            onCancel = { onCancel(request) }.takeIf {
                PaymentRequestDisplay.isActive(request) && !uiState.isUnavailable
            },
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Caption13Up(text = text, color = Colors.White64)
}

@Composable
private fun EmptyState(modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(horizontal = 16.dp)) {
        FillHeight()
        Image(
            painter = painterResource(R.drawable.restore),
            contentDescription = null,
            modifier = Modifier
                .size(256.dp)
                .align(Alignment.CenterHorizontally)
                .testTag("PaymentRequestsEmptyIllustration"),
        )
        FillHeight()
        Display(
            text = stringResource(R.string.wallet__payment_requests_empty_headline)
                .withAccent(accentColor = Colors.Purple),
        )
        VerticalSpacer(12.dp)
        BodyM(
            text = stringResource(R.string.wallet__payment_requests_empty_description),
            color = Colors.White64,
        )
        VerticalSpacer(24.dp)
    }
}

@Composable
internal fun PaymentRequestCard(
    contact: PubkyProfile,
    amount: PaykitAmount?,
    note: String,
    status: String?,
    testTagId: String,
    modifier: Modifier = Modifier,
    isBusy: Boolean = false,
    onPay: (() -> Unit)? = null,
    onDecline: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val isHighlighted = onPay != null
    Card(
        colors = CardDefaults.cardColors(containerColor = Colors.Gray6),
        shape = MaterialTheme.shapes.medium,
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (isHighlighted) {
                    Modifier
                        .outerGlow(
                            glowColor = Colors.Brand,
                            glowOpacity = 0.16f,
                            glowRadius = 64.dp,
                            cornerRadius = 16.dp,
                        )
                        .border(1.dp, Colors.Brand.copy(alpha = 0.5f), MaterialTheme.shapes.medium)
                } else {
                    Modifier
                }
            )
            .then(onClick?.let { Modifier.clickableAlpha(onClick = it) } ?: Modifier)
            .testTag("PaymentRequestRow-$testTagId")
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .weight(1f)
                    .width(IntrinsicSize.Max)
                    .align(Alignment.CenterVertically)
            ) {
                PubkyContactAvatar(profile = contact, size = 40.dp)
                Column(modifier = Modifier.weight(1f)) {
                    BodyMSB(text = contact.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BodyS(
                        text = note.ifBlank { stringResource(R.string.wallet__payment_request) },
                        color = Colors.White64,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            amount?.let {
                PaykitAmountCell(
                    amount = it,
                    status = status,
                    maxAmountLines = 1,
                    statusModifier = Modifier.width(IntrinsicSize.Max),
                )
            }
        }
        if (onPay != null || onDecline != null || onCancel != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Colors.Gray5)
                    .padding(16.dp),
            ) {
                onDecline?.let {
                    SecondaryButton(
                        text = stringResource(R.string.wallet__payment_request_dismiss),
                        onClick = it,
                        isLoading = isBusy,
                        enabled = !isBusy,
                        icon = { ButtonIcon(R.drawable.ic_x) },
                        size = ButtonSize.Small,
                        testTag = "PaymentRequestDismiss-$testTagId",
                        modifier = Modifier.weight(1f)
                    )
                }
                onCancel?.let {
                    SecondaryButton(
                        text = stringResource(R.string.common__cancel),
                        onClick = it,
                        isLoading = isBusy,
                        enabled = !isBusy,
                        icon = { ButtonIcon(R.drawable.ic_x) },
                        size = ButtonSize.Small,
                        testTag = "PaymentRequestCancel-$testTagId",
                        modifier = Modifier.weight(1f)
                    )
                }
                onPay?.let {
                    PrimaryButton(
                        text = stringResource(R.string.wallet__payment_request_pay),
                        onClick = it,
                        enabled = !isBusy,
                        icon = { ButtonIcon(R.drawable.ic_coins) },
                        size = ButtonSize.Small,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("PaymentRequestPay-$testTagId")
                    )
                }
            }
        }
    }
}

@Composable
private fun ButtonIcon(@DrawableRes iconRes: Int) {
    Icon(painter = painterResource(iconRes), contentDescription = null, modifier = Modifier.size(16.dp))
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    val payee = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    AppThemeSurface {
        PaymentRequestsContent(
            uiState = PaymentRequestsUiState(
                incoming = persistentListOf(
                    PaykitIncomingRequest(
                        id = RequestId(ByteArray(32), ByteArray(32)),
                        payee = payee,
                        amount = Amount("btc", "0.00025"),
                        note = "Dinner",
                        expiresAtMs = null,
                        status = PaykitIncomingRequest.Status.PAYABLE,
                        manualOnly = false,
                    ),
                ),
                sent = persistentListOf(
                    PaykitSentRequest(
                        id = "sent",
                        payer = payee,
                        sats = 10_000uL,
                        note = "Lunch",
                        createdAtMs = 0,
                        status = PaykitSentRequest.Status.REQUESTED,
                    ),
                ),
                hasLoaded = true,
                isIdentityChecked = true,
            ),
            contacts = persistentListOf(),
            onBack = {},
            onPay = {},
            onDecline = {},
            onCancel = {},
            onRequestPayment = {},
        )
    }
}
