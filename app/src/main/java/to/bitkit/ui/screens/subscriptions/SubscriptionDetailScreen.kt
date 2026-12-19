package to.bitkit.ui.screens.subscriptions

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import com.synonym.paykit.RequestId
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import to.bitkit.R
import to.bitkit.ext.UiDateStyle
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitBitcoin
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.FillWidth
import to.bitkit.ui.components.PaykitAmountDisplay
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SwipeToConfirm
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.paymentrequests.PaymentRequestCard
import to.bitkit.ui.screens.paymentrequests.PaymentRequestDisplay
import to.bitkit.ui.screens.paymentrequests.contactFor
import to.bitkit.ui.screens.paymentrequests.paykitAmount
import to.bitkit.ui.screens.paymentrequests.title
import to.bitkit.ui.screens.paymentrequests.toPaykitAmount
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.uiDateText
import androidx.compose.runtime.key as composeKey

/** A subscription as 3.2.0 showed it, with Pay while a period is due and Cancel while it runs. */
@Composable
fun SubscriptionDetailScreen(
    key: String,
    viewModel: SubscriptionsViewModel,
    onBack: () -> Unit,
    onPay: (PaykitIncomingRequest) -> Unit,
    onCancel: (String) -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    DetailContent(
        key = key,
        uiState = uiState,
        contacts = contacts.toImmutableList(),
        onBack = onBack,
        onPay = onPay,
        onCancel = onCancel,
    )
}

@Composable
private fun DetailContent(
    key: String,
    uiState: SubscriptionsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onBack: () -> Unit,
    onPay: (PaykitIncomingRequest) -> Unit,
    onCancel: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val incoming = uiState.paying.firstOrNull { it.key == key }
    val sent = uiState.proposed.firstOrNull { it.id == key }
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Colors.Black)
            .navigationBarsPadding()
            .testTag("SubscriptionDetail")
    ) {
        AppTopBar(
            titleText = (incoming?.note ?: sent?.note)?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.subscriptions__subscription),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )
        when {
            incoming != null -> {
                val canPay = uiState.canPay(incoming)
                // An open proposal is declined here as a running subscription is cancelled.
                val canCancel = incoming.isRunning || incoming.isOpenProposal
                DetailBody(
                    cadence = incoming.recurrence?.let { cadence(it) }.orEmpty(),
                    amount = incoming.amount.toPaykitAmount(),
                    contact = contacts.contactFor(incoming.payee),
                    isFaded = !canCancel,
                ) {
                    item { IncomingGrid(incoming, uiState.needsCheck(incoming)) }
                    paidPeriods(incoming, contacts.contactFor(incoming.payee))
                }
                Footer(
                    onCancel = { onCancel(incoming.key) }.takeIf { canCancel },
                    onPay = { onPay(incoming) }.takeIf { canPay },
                )
            }

            sent != null -> {
                DetailBody(
                    cadence = sent.frequency?.let { cadence(it.recurrence(0L)) }.orEmpty(),
                    amount = sent.paykitAmount,
                    contact = contacts.contactFor(sent.payer),
                    isFaded = !sent.isRunning,
                ) {
                    item { SentGrid(sent) }
                }
                Footer(onCancel = { onCancel(sent.id) }.takeIf { sent.isRunning }, onPay = null)
            }

            uiState.hasLoaded -> {
                FillHeight()
                BodyM(
                    text = stringResource(R.string.subscriptions__unavailable),
                    color = Colors.White64,
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                )
                FillHeight()
            }
        }
    }
}

@Composable
private fun ColumnScope.DetailBody(
    cadence: String,
    amount: PaykitAmount?,
    contact: PubkyProfile,
    isFaded: Boolean,
    content: LazyListScope.() -> Unit,
) {
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(32.dp),
        modifier = Modifier
            .weight(1f)
            .alpha(if (isFaded) 0.5f else 1f),
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                Caption13Up(text = cadence, color = Colors.White64)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    amount?.let { PaykitAmountDisplay(it, modifier = Modifier.weight(1f)) } ?: FillWidth()
                    PubkyContactAvatar(profile = contact, size = 48.dp)
                }
            }
        }
        content()
    }
}

private fun LazyListScope.paidPeriods(
    request: PaykitIncomingRequest,
    contact: PubkyProfile,
) {
    val paid = request.paidPeriods.sortedByDescending { it.startsAt }
    if (paid.isEmpty()) return
    item {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Caption13Up(text = stringResource(R.string.subscriptions__payments), color = Colors.White64)
            paid.forEach { period ->
                PaymentRequestCard(
                    contact = contact,
                    amount = request.amount.toPaykitAmount(),
                    note = uiDateText(period.startsAt / 1000uL, UiDateStyle.DATE),
                    status = null,
                    testTagId = "${request.key}-${period.startsAt}",
                )
            }
        }
    }
}

@Composable
private fun IncomingGrid(request: PaykitIncomingRequest, needsCheck: Boolean) {
    val next = request.nextPeriod
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            DetailCell(
                R.string.subscriptions__subscription,
                request.note.ifBlank { stringResource(R.string.subscriptions__subscription) },
                R.drawable.ic_cube,
                Modifier.weight(1f),
            )
            DetailCell(
                R.string.subscriptions__frequency,
                request.recurrence?.let { frequencyText(it) }.orEmpty(),
                R.drawable.ic_arrows_clockwise,
                Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            DetailCell(
                R.string.subscriptions__status,
                stringResource(
                    if (request.isRunning && !needsCheck) {
                        R.string.subscriptions__active
                    } else {
                        subscriptionStatusRes(request, needsCheck)
                    }
                ),
                R.drawable.ic_check,
                Modifier
                    .weight(1f)
                    .testTag("SubscriptionStatus"),
            )
            next?.let {
                DetailCell(
                    R.string.subscriptions__renews,
                    uiDateText(it.startsAt / 1000uL, UiDateStyle.DATE),
                    R.drawable.ic_calendar,
                    Modifier.weight(1f),
                )
            } ?: FillWidth()
        }
    }
}

@Composable
private fun SentGrid(request: PaykitSentRequest) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            DetailCell(
                R.string.subscriptions__subscription,
                request.note.ifBlank { stringResource(R.string.subscriptions__subscription) },
                R.drawable.ic_cube,
                Modifier.weight(1f),
            )
            DetailCell(
                R.string.subscriptions__frequency,
                request.frequency?.title().orEmpty(),
                R.drawable.ic_arrows_clockwise,
                Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            DetailCell(
                R.string.subscriptions__status,
                stringResource(PaymentRequestDisplay.statusRes(request.status)),
                R.drawable.ic_check,
                Modifier
                    .weight(1f)
                    .testTag("SubscriptionStatus"),
            )
            DetailCell(
                R.string.subscriptions__subscribers,
                if (request.status == PaykitSentRequest.Status.ACCEPTED) "1" else "0",
                R.drawable.ic_users,
                Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun DetailCell(
    @StringRes titleRes: Int,
    value: String,
    @DrawableRes iconRes: Int,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.height(68.dp)) {
        Caption13Up(text = stringResource(titleRes), color = Colors.White64)
        VerticalSpacer(8.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = Colors.Purple,
                modifier = Modifier.size(16.dp)
            )
            BodySSB(text = value, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        FillHeight()
        HorizontalDivider(color = Colors.White10)
    }
}

@Composable
private fun Footer(onCancel: (() -> Unit)?, onPay: (() -> Unit)?) {
    if (onCancel == null && onPay == null) return
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.padding(16.dp)
    ) {
        onCancel?.let {
            val icon: @Composable () -> Unit = {
                Icon(painterResource(R.drawable.ic_x), contentDescription = null, modifier = Modifier.size(16.dp))
            }
            val modifier = Modifier
                .weight(1f)
                .testTag("SubscriptionCancel")
            val text = stringResource(R.string.subscriptions__cancel)
            if (onPay != null) {
                SecondaryButton(text = text, onClick = it, icon = icon, modifier = modifier)
            } else {
                PrimaryButton(text = text, onClick = it, icon = icon, modifier = modifier)
            }
        }
        // A recurring request is paid only through its current period, never the one-time path.
        onPay?.let {
            PrimaryButton(
                text = stringResource(R.string.wallet__payment_request_pay),
                onClick = it,
                icon = {
                    Icon(
                        painterResource(R.drawable.ic_coins),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("SubscriptionPay")
            )
        }
    }
}

/** Cancels a subscription, as 3.2.0's Cancel Subscription sheet did: no later period is due. */
@Composable
fun SubscriptionCancelSheet(
    key: String,
    onClose: () -> Unit,
    viewModel: SubscriptionsViewModel,
    modifier: Modifier = Modifier,
    onLockChange: (Boolean) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val isCancelling = key in uiState.busyKeys
    LaunchedEffect(isCancelling) { onLockChange(isCancelling) }
    LaunchedEffect(viewModel) {
        viewModel.cancelled.collect { if (it == key) onClose() }
    }
    CancelContent(
        key = key,
        uiState = uiState,
        contacts = contacts.toImmutableList(),
        onCancelIncoming = viewModel::cancel,
        onCancelSent = viewModel::cancel,
        onClose = onClose,
        modifier = modifier,
    )
}

@Composable
private fun CancelContent(
    key: String,
    uiState: SubscriptionsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onCancelIncoming: (PaykitIncomingRequest) -> Unit,
    onCancelSent: (PaykitSentRequest) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val incoming = uiState.paying.firstOrNull { it.key == key }
    val sent = uiState.proposed.firstOrNull { it.id == key }
    val amount = incoming?.amount?.toPaykitAmount() ?: sent?.paykitAmount
    val contact = contacts.contactFor(incoming?.payee ?: sent?.payer.orEmpty())
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("CancelSubscriptionSheet")
    ) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__cancel_subscription))
        if (incoming == null && sent == null && uiState.hasLoaded) {
            FillHeight()
            BodyM(
                text = stringResource(R.string.subscriptions__unavailable),
                color = Colors.White64,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            FillHeight()
            PrimaryButton(
                text = stringResource(R.string.common__close),
                onClick = onClose,
                modifier = Modifier.testTag("SubscriptionCancelClose")
            )
            VerticalSpacer(16.dp)
            return@Column
        }
        amount?.let { PaykitAmountDisplay(it) }
        VerticalSpacer(24.dp)
        SubscriptionRow(
            contact = contact,
            note = incoming?.note ?: sent?.note.orEmpty(),
            amount = null,
            status = contact.name,
            testTagId = key,
            isFaded = false,
            onClick = {},
        )
        FillHeight()
        Image(
            painter = painterResource(R.drawable.cross),
            contentDescription = null,
            modifier = Modifier
                .size(256.dp)
                .align(Alignment.CenterHorizontally),
        )
        FillHeight()
        // A failure starts the swipe over, however fast it came.
        composeKey(uiState.failures) {
            SwipeToConfirm(
                text = stringResource(R.string.subscriptions__swipe_to_cancel),
                color = Colors.Brand,
                loading = key in uiState.busyKeys,
                // Enabled once the subscription loaded, so the swipe never acts on nothing.
                enabled = incoming != null || sent != null,
                onConfirm = {
                    incoming?.let { onCancelIncoming(it) } ?: sent?.let { onCancelSent(it) }
                },
                modifier = Modifier.testTag("SubscriptionCancelSwipe")
            )
        }
        VerticalSpacer(16.dp)
    }
}

/** "Per month" for one unit, "Every 3 months" for more, as iOS names a recurrence. */
@Composable
private fun cadence(recurrence: Recurrence): String = when (recurrence.unit) {
    RecurrenceUnit.DAY if recurrence.every == 1uL -> stringResource(R.string.subscriptions__per_day)
    RecurrenceUnit.WEEK if recurrence.every == 1uL -> stringResource(R.string.subscriptions__per_week)
    RecurrenceUnit.MONTH if recurrence.every == 1uL -> stringResource(R.string.subscriptions__per_month)
    RecurrenceUnit.YEAR if recurrence.every == 1uL -> stringResource(R.string.subscriptions__per_year)
    else -> every(recurrence)
}

/** "Monthly" for one unit, "Every 3 months" for more. */
@Composable
internal fun frequencyText(recurrence: Recurrence): String = SubscriptionFrequency.entries
    .firstOrNull { recurrence.every == 1uL && it.unit == recurrence.unit }
    ?.title()
    ?: every(recurrence)

@Composable
private fun every(recurrence: Recurrence): String {
    val res = when (recurrence.unit) {
        RecurrenceUnit.DAY -> R.string.subscriptions__every_days
        RecurrenceUnit.WEEK -> R.string.subscriptions__every_weeks
        RecurrenceUnit.MONTH -> R.string.subscriptions__every_months
        RecurrenceUnit.YEAR -> R.string.subscriptions__every_years
        RecurrenceUnit.MINUTE, RecurrenceUnit.HOUR -> null
    } ?: return stringResource(R.string.subscriptions__unsupported_frequency)
    return stringResource(res, recurrence.every.coerceAtMost(Int.MAX_VALUE.toULong()).toInt())
}

private val previewRequest = PaykitIncomingRequest(
    id = RequestId(ByteArray(32) { 1 }, ByteArray(32) { 2 }),
    payee = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
    amount = PaykitBitcoin.amount(25_000uL),
    note = "Gym",
    expiresAtMs = null,
    status = PaykitIncomingRequest.Status.PAYABLE,
    manualOnly = true,
    recurrence = SubscriptionFrequency.MONTHLY.recurrence(0L),
    period = BillingPeriod(0uL, 10uL),
    isSubscribed = true,
)

@Preview(showSystemUi = true)
@Composable
private fun DetailPreview() {
    AppThemeSurface {
        DetailContent(
            key = previewRequest.key,
            uiState = SubscriptionsUiState(paying = persistentListOf(previewRequest), hasLoaded = true),
            contacts = persistentListOf(),
            onBack = {},
            onPay = {},
            onCancel = {},
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun CancelPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            CancelContent(
                key = previewRequest.key,
                uiState = SubscriptionsUiState(paying = persistentListOf(previewRequest), hasLoaded = true),
                contacts = persistentListOf(),
                onCancelIncoming = {},
                onCancelSent = {},
                onClose = {},
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun CancelUnavailablePreview() {
    AppThemeSurface {
        BottomSheetPreview {
            CancelContent(
                key = "missing",
                uiState = SubscriptionsUiState(hasLoaded = true),
                contacts = persistentListOf(),
                onCancelIncoming = {},
                onCancelSent = {},
                onClose = {},
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}
