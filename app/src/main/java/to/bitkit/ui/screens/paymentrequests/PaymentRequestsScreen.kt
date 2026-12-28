package to.bitkit.ui.screens.paymentrequests

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synonym.paykit.Amount
import com.synonym.paykit.RequestId
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import to.bitkit.R
import to.bitkit.ext.UiDateStyle
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.PaykitAmountCell
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.usdtExactAmount
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.subscriptions.ListLoading
import to.bitkit.ui.screens.subscriptions.isWalletCutOff
import to.bitkit.ui.screens.subscriptions.walletPausedCard
import to.bitkit.ui.screens.subscriptions.walletUnreached
import to.bitkit.ui.screens.wallets.activity.components.CircularIcon
import to.bitkit.ui.shared.effects.KeepListAtTop
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.shared.util.outerGlow
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.uiDateText
import to.bitkit.ui.utils.withAccent
import kotlin.time.Duration.Companion.milliseconds

/** The requests the sheet shows at once; the list shows the rest. */
private const val SHEET_REQUEST_COUNT = 3

/** The requests that wait for the user, opened from the bell. */
@Composable
fun PaymentRequestsSheet(
    onNotNow: () -> Unit,
    onSeeAll: () -> Unit,
    onPay: (PaykitIncomingRequest) -> Unit,
    onDetails: (String) -> Unit,
    viewModel: PaymentRequestsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val pending = uiState.waiting

    val isAnswered = uiState.hasLoaded && pending.isEmpty()
    LaunchedEffect(isAnswered) { if (isAnswered) onNotNow() }

    PaymentRequestsSheetContent(
        requests = pending,
        contacts = contacts.toImmutableList(),
        onNotNow = onNotNow,
        onSeeAll = onSeeAll,
        onPay = onPay,
        onDismiss = viewModel::decline,
        onDetails = onDetails,
    )
}

@Composable
internal fun PaymentRequestsSheetContent(
    requests: ImmutableList<PaymentRequestItem>,
    contacts: ImmutableList<PubkyProfile>,
    onNotNow: () -> Unit,
    onSeeAll: () -> Unit,
    onPay: (PaykitIncomingRequest) -> Unit,
    onDismiss: (PaykitIncomingRequest) -> Unit,
    onDetails: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .sheetHeight()
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("PaymentRequestsSheet")
    ) {
        SheetTopBar(titleText = stringResource(R.string.wallet__payment_requests))
        BodyM(
            text = stringResource(R.string.wallet__payment_requests_review),
            color = Colors.White64,
            modifier = Modifier.align(Alignment.CenterHorizontally)
        )
        VerticalSpacer(24.dp)
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(requests.take(SHEET_REQUEST_COUNT), key = { it.key }) { request ->
                PaymentRequestCard(
                    request = request,
                    contact = contacts.contactFor(request.counterparty),
                    onClick = { onDetails(request.key) },
                    onPay = onPay,
                    onDismiss = onDismiss,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SecondaryButton(
                text = stringResource(R.string.wallet__payment_requests_not_now),
                onClick = onNotNow,
                modifier = Modifier.weight(1f)
            )
            PrimaryButton(
                text = stringResource(R.string.wallet__payment_requests_see_all),
                onClick = onSeeAll,
                modifier = Modifier
                    .weight(1f)
                    .testTag("PaymentRequestsSeeAll")
            )
        }
        VerticalSpacer(16.dp)
    }
}

@Composable
fun PaymentRequestsScreen(
    onBack: () -> Unit,
    onPay: (PaykitIncomingRequest) -> Unit,
    onRequestPayment: () -> Unit,
    onAddContact: () -> Unit,
    onDetails: (String) -> Unit,
    showsNavigationBar: Boolean = true,
    topPadding: Dp = 0.dp,
    viewModel: PaymentRequestsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val hasNoContacts by viewModel.hasNoContacts.collectAsStateWithLifecycle()

    PaymentRequestsContent(
        uiState = uiState,
        contacts = contacts.toImmutableList(),
        onBack = onBack,
        onPay = onPay,
        onDismiss = viewModel::decline,
        onRequestPayment = if (hasNoContacts) onAddContact else onRequestPayment,
        onDetails = onDetails,
        showsNavigationBar = showsNavigationBar,
        topPadding = topPadding,
        walletPausedCard = walletPausedCard(),
        walletUnreached = walletUnreached(),
        isWalletCutOff = isWalletCutOff(),
    )
}

@Composable
internal fun PaymentRequestsContent(
    uiState: PaymentRequestsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onBack: () -> Unit,
    onPay: (PaykitIncomingRequest) -> Unit,
    onDismiss: (PaykitIncomingRequest) -> Unit,
    onRequestPayment: () -> Unit,
    onDetails: (String) -> Unit,
    modifier: Modifier = Modifier,
    showsNavigationBar: Boolean = true,
    topPadding: Dp = 0.dp,
    walletPausedCard: (@Composable () -> Unit)? = null,
    walletUnreached: (@Composable () -> Unit)? = null,
    isWalletCutOff: Boolean = false,
) {
    val items = uiState.listed
    val sections = remember(items, uiState.loadedAtMs) { PaymentRequestSections.from(items, uiState.loadedAtMs) }
    val density = LocalDensity.current
    var footerHeight by remember { mutableStateOf(0.dp) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(if (showsNavigationBar) Modifier.gradientBackground() else Modifier)
            .testTag("PaymentRequestsScreen")
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (showsNavigationBar) {
                AppTopBar(
                    titleText = stringResource(R.string.wallet__payment_requests),
                    onBackClick = onBack,
                    actions = { DrawerNavIcon() },
                )
            }
            when {
                uiState.isLoadingScreen || isWalletCutOff && items.isEmpty() -> ListLoading(
                    testTag = "PaymentRequestsLoading",
                    topPadding = topPadding + 24.dp,
                    walletPausedCard = walletPausedCard,
                    walletUnreached = walletUnreached.takeUnless { isWalletCutOff && !uiState.hasLoaded },
                    modifier = Modifier.weight(1f)
                )

                items.isEmpty() -> EmptyState(
                    walletPausedCard = walletPausedCard,
                    modifier = Modifier
                        .weight(1f)
                        .padding(top = topPadding, bottom = footerHeight)
                )

                else -> {
                    val listState = rememberLazyListState()
                    KeepListAtTop(listState, rows = sections to (walletPausedCard != null))

                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(
                            top = topPadding + 24.dp,
                            bottom = footerHeight + 16.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 16.dp)
                    ) {
                        walletPausedCard?.let { card -> item(key = "paused") { card() } }
                        if (sections.active.isNotEmpty()) {
                            item(key = "requests") { SectionTitle(R.string.wallet__payment_requests_section) }
                            items(sections.active, key = { it.key }) { request ->
                                PaymentRequestCard(
                                    request = request,
                                    contact = contacts.contactFor(request.counterparty),
                                    onClick = { onDetails(request.key) },
                                    onPay = onPay,
                                    onDismiss = onDismiss,
                                )
                            }
                        }
                        sections.history.forEach { (period, requests) ->
                            item(key = "history-${period.name}") { SectionTitle(period.titleRes) }
                            items(requests, key = { it.key }) { request ->
                                PaymentRequestCard(
                                    request = request,
                                    contact = contacts.contactFor(request.counterparty),
                                    subtitle = paymentRequestHistorySubtitle(request),
                                    onClick = { onDetails(request.key) },
                                    onPay = onPay,
                                    onDismiss = onDismiss,
                                )
                            }
                        }
                        item { VerticalSpacer(8.dp) }
                    }
                }
            }
        }

        Footer(
            onRequestPayment = onRequestPayment,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .onSizeChanged { footerHeight = with(density) { it.height.toDp() } }
        )
    }
}

@Composable
private fun Footer(onRequestPayment: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(16.dp)
    ) {
        PrimaryButton(
            text = stringResource(R.string.wallet__payment_request_request_payment),
            onClick = onRequestPayment,
            modifier = Modifier.testTag("PaymentRequestCreate")
        )
    }
}

@Composable
private fun SectionTitle(@StringRes titleRes: Int) {
    Caption13Up(text = stringResource(titleRes), color = Colors.White64)
}

@Composable
private fun EmptyState(
    modifier: Modifier = Modifier,
    walletPausedCard: (@Composable () -> Unit)? = null,
) {
    Column(modifier = modifier.padding(horizontal = 16.dp)) {
        walletPausedCard?.let {
            VerticalSpacer(24.dp)
            it()
        }
        FillHeight()
        Image(
            painter = painterResource(R.drawable.restore),
            contentDescription = null,
            modifier = Modifier
                .size(256.dp)
                .align(Alignment.CenterHorizontally)
                .testTag("PaymentRequestsEmptyIllustration")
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

/** How the USDT that arrived for a sent request counts and how much it was, null when none did. */
@Composable
internal fun paymentRequestUsdtStatus(request: PaymentRequestItem): String? {
    val units = request.receivedUsdtUnits ?: return null
    val status = request.amountStatusRes ?: return null
    return "${stringResource(status)} · ${usdtExactAmount(units)} USDT"
}

/** [amountStatus] takes the place of the amount's value in the other currency. */
@Composable
internal fun PaymentRequestCard(
    request: PaymentRequestItem,
    contact: PubkyProfile,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    amountStatus: String? = paymentRequestUsdtStatus(request) ?: request.amountStatusRes?.let { stringResource(it) },
    onClick: (() -> Unit)? = null,
    onPay: (PaykitIncomingRequest) -> Unit = {},
    onDismiss: (PaykitIncomingRequest) -> Unit = {},
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Colors.Gray6),
        shape = MaterialTheme.shapes.medium,
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (request.payable != null) {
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
            .clickableAlpha(enabled = onClick != null) { onClick?.invoke() }
            .testTag("PaymentRequestRow-${request.tagId}")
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
                if (request.isPaid) {
                    PaymentRequestRailIcon(request = request, size = 40.dp)
                } else {
                    PubkyContactAvatar(profile = contact, size = 40.dp)
                }
                Column(modifier = Modifier.weight(1f)) {
                    BodyMSB(text = contact.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row {
                        BodyS(
                            text = subtitle ?: paymentRequestNote(request),
                            color = Colors.White64,
                            // Only the warning is shown whole, not the note of a paid one.
                            maxLines = if (request.needsCheck && subtitle == stringResource(request.statusRes)) {
                                Int.MAX_VALUE
                            } else {
                                1
                            },
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        // Beside the note, which is cut for it, as only this tells that the user didn't pay it.
                        if (request.isAutoPaid && (request.isPaid || request.isUnconfirmed)) {
                            BodyS(
                                text = " · ${stringResource(R.string.subscriptions__allowance_auto_paid)}",
                                color = Colors.White64,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
            request.amount?.let {
                PaykitAmountCell(
                    amount = it,
                    prefix = request.amountPrefix,
                    status = amountStatus,
                    maxAmountLines = 1,
                    statusModifier = Modifier.width(IntrinsicSize.Max),
                )
            }
        }
        request.payable?.let { payable ->
            PaymentRequestActions(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Colors.Gray5)
                    .padding(16.dp)
            ) {
                SecondaryButton(
                    text = stringResource(R.string.wallet__payment_request_dismiss),
                    onClick = { onDismiss(payable) },
                    isLoading = request.isBusy,
                    enabled = !request.isBusy,
                    icon = { ButtonIcon(R.drawable.ic_x) },
                    size = ButtonSize.Small,
                    testTag = "PaymentRequestDismiss-${request.tagId}"
                )
                PrimaryButton(
                    text = stringResource(R.string.wallet__payment_request_pay),
                    onClick = { onPay(payable) },
                    enabled = !request.isBusy,
                    icon = { ButtonIcon(R.drawable.ic_coins) },
                    size = ButtonSize.Small,
                    modifier = Modifier.testTag("PaymentRequestPay-${request.tagId}")
                )
            }
        }
    }
}

/** The buttons at one width side by side, or below each other when a label would break in its share of the line. */
@Composable
internal fun PaymentRequestActions(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val gap = 16.dp.roundToPx()
        val share = (constraints.maxWidth - gap * (measurables.size - 1)) / measurables.size
        val isStacked = measurables.any { it.maxIntrinsicWidth(Constraints.Infinity) > share }
        val width = if (isStacked) constraints.maxWidth else share
        val buttons = measurables.map { it.measure(Constraints(minWidth = width, maxWidth = width)) }
        val stackedHeight = buttons.sumOf { it.height } + gap * (buttons.size - 1)
        layout(constraints.maxWidth, if (isStacked) stackedHeight else buttons.maxOf { it.height }) {
            var offset = 0
            buttons.forEach {
                if (isStacked) it.placeRelative(0, offset) else it.placeRelative(offset, 0)
                offset += gap + if (isStacked) it.height else it.width
            }
        }
    }
}

@Composable
internal fun PaymentRequestRailIcon(request: PaymentRequestItem, size: Dp) {
    val colors = request.paidWith.colors()
    CircularIcon(
        icon = painterResource(if (request.isIncoming) R.drawable.ic_sent else R.drawable.ic_received),
        iconColor = colors.icon,
        backgroundColor = colors.background,
        size = size,
    )
}

@Composable
internal fun paymentRequestHistorySubtitle(request: PaymentRequestItem): String =
    if (request.isPaid || request.isUnconfirmed) paymentRequestNote(request) else stringResource(request.statusRes)

@Composable
private fun paymentRequestNote(request: PaymentRequestItem): String = request.note.ifBlank {
    if (request.isSubscription) stringResource(R.string.subscriptions__subscription) else paymentRequestDate(request)
}

@Composable
private fun paymentRequestDate(request: PaymentRequestItem): String =
    request.createdAtMs?.let { uiDateText(it.milliseconds.inWholeSeconds.toULong(), UiDateStyle.DATE) }
        ?: stringResource(request.statusRes)

@Composable
private fun ButtonIcon(@DrawableRes iconRes: Int) {
    Icon(painter = painterResource(iconRes), contentDescription = null, modifier = Modifier.size(16.dp))
}

private val previewRequest = PaykitIncomingRequest(
    id = RequestId(ByteArray(32), ByteArray(32)),
    payee = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
    amount = Amount("btc", "0.00025"),
    note = "Dinner",
    createdAtMs = 0L,
    expiresAtMs = null,
    status = PaykitIncomingRequest.Status.PAYABLE,
    manualOnly = false,
)

@Preview(showSystemUi = true)
@Composable
private fun PaymentRequestsSheetPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            PaymentRequestsSheetContent(
                requests = persistentListOf(PaymentRequestItem.from(previewRequest)),
                contacts = persistentListOf(),
                onNotNow = {},
                onSeeAll = {},
                onPay = {},
                onDismiss = {},
                onDetails = {},
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        PaymentRequestsContent(
            uiState = PaymentRequestsUiState(
                incoming = persistentListOf(previewRequest),
                sent = persistentListOf(
                    PaykitSentRequest(
                        id = "sent",
                        payer = previewRequest.payee,
                        sats = 10_000uL,
                        note = "Lunch",
                        createdAtMs = 0,
                        status = PaykitSentRequest.Status.REQUESTED,
                    ),
                ),
                hasLoaded = true,
            ),
            contacts = persistentListOf(),
            onBack = {},
            onPay = {},
            onDismiss = {},
            onRequestPayment = {},
            onDetails = {},
        )
    }
}
