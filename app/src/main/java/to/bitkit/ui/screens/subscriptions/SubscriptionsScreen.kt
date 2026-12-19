package to.bitkit.ui.screens.subscriptions

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import to.bitkit.R
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.CaptionB
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.MoneyMSB
import to.bitkit.ui.components.PaykitAmountCell
import to.bitkit.ui.components.PaykitCreditDialog
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.screens.paymentrequests.PaymentRequestDisplay
import to.bitkit.ui.screens.paymentrequests.contactFor
import to.bitkit.ui.screens.paymentrequests.paykitAmount
import to.bitkit.ui.screens.paymentrequests.toPaykitAmount
import to.bitkit.ui.screens.wallets.activity.components.CustomTabRowWithSpacing
import to.bitkit.ui.screens.wallets.activity.components.TabItem
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent

@Composable
fun SubscriptionsScreen(
    viewModel: SubscriptionsViewModel,
    onBack: () -> Unit,
    onDetail: (String) -> Unit,
    onCreateSubscription: () -> Unit,
    onAllowance: (AllowanceRoute) -> Unit,
    pendingPaymentRequestCount: Int = 0,
    paymentsContent: @Composable (Modifier) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    SubscriptionsContent(
        uiState = uiState,
        contacts = contacts.toImmutableList(),
        onBack = onBack,
        onDetail = onDetail,
        onCreateSubscription = onCreateSubscription,
        onAllowance = onAllowance,
        onDismissV01Notice = viewModel::dismissV01Notice,
        pendingPaymentRequestCount = pendingPaymentRequestCount,
        paymentsContent = paymentsContent,
    )

    val creditQuestion by viewModel.creditQuestion.collectAsStateWithLifecycle()
    creditQuestion?.let {
        PaykitCreditDialog(question = it, onConfirm = viewModel::acceptCredit, onDismiss = viewModel::dismissCredit)
    }
}

@Composable
internal fun SubscriptionsContent(
    uiState: SubscriptionsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onBack: () -> Unit,
    onDetail: (String) -> Unit,
    onCreateSubscription: () -> Unit,
    onAllowance: (AllowanceRoute) -> Unit,
    onDismissV01Notice: () -> Unit,
    modifier: Modifier = Modifier,
    pendingPaymentRequestCount: Int = 0,
    paymentsContent: @Composable (Modifier) -> Unit = {},
) {
    val tabs = remember { SubscriptionTab.entries.toImmutableList() }
    var selectedIndex by rememberSaveable { mutableIntStateOf(0) }
    val selectedTab = tabs[selectedIndex]
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .testTag("SubscriptionsScreen")
    ) {
        AppTopBar(
            titleText = stringResource(R.string.subscriptions__title),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )
        CustomTabRowWithSpacing(
            tabs = tabs,
            currentTabIndex = selectedIndex,
            selectedColor = Colors.White,
            onTabChange = { selectedIndex = it.ordinal },
            badgeCount = { tab -> pendingPaymentRequestCount.takeIf { tab == SubscriptionTab.Payments } },
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        // The payment requests list brings its own Request Payment button, as in 3.2.0.
        if (selectedTab == SubscriptionTab.Payments) {
            paymentsContent(Modifier.weight(1f))
            return@Column
        }
        LazyColumn(
            contentPadding = PaddingValues(top = 24.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp),
        ) {
            if (uiState.showsV01Notice) item(key = "v01") { V01Notice(onDismissV01Notice) }
            when (selectedTab) {
                SubscriptionTab.Overview -> overview(uiState, contacts, onDetail)
                SubscriptionTab.Allowances -> allowances(uiState, contacts, onAllowance)
                SubscriptionTab.Payments -> Unit
            }
        }
        when {
            selectedTab == SubscriptionTab.Payments || !uiState.isIdentityChecked -> Unit
            uiState.isUnavailable -> BodyM(
                text = stringResource(R.string.contacts__ring_pay_unavailable),
                color = Colors.White64,
                modifier = Modifier
                    .padding(16.dp)
                    .testTag("SubscriptionsUnavailable"),
            )

            selectedTab == SubscriptionTab.Overview -> SecondaryButton(
                text = stringResource(R.string.subscriptions__create_subscription),
                onClick = onCreateSubscription,
                modifier = Modifier
                    .padding(16.dp)
                    .testTag("SubscriptionCreate")
            )

            else -> SecondaryButton(
                text = stringResource(R.string.subscriptions__allowance_add),
                onClick = { onAllowance(AllowanceRoute.Set) },
                modifier = Modifier
                    .padding(16.dp)
                    .testTag("AllowanceAdd")
            )
        }
    }
}

private fun LazyListScope.overview(
    uiState: SubscriptionsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onDetail: (String) -> Unit,
) {
    if (uiState.hasLoaded && uiState.paying.isEmpty() && uiState.proposed.isEmpty()) {
        item(key = "empty") { EmptyState() }
        return
    }
    item(key = "metrics") {
        Metrics(
            monthlyCostSats = uiState.monthlyCostSats,
            activeCount = uiState.active.size,
            createdCount = uiState.proposed.count { it.isRunning },
        )
    }
    incomingSection(R.string.subscriptions__proposals, uiState.proposals, uiState, contacts, onDetail)
    incomingSection(R.string.subscriptions__active, uiState.active, uiState, contacts, onDetail)
    if (uiState.proposed.isNotEmpty()) {
        item(key = "created") { SectionTitle(R.string.subscriptions__created) }
        items(uiState.proposed, key = { it.id }) { request ->
            SubscriptionRow(
                contact = contacts.contactFor(request.payer),
                note = request.note,
                amount = request.paykitAmount,
                status = stringResource(PaymentRequestDisplay.statusRes(request.status)),
                testTagId = request.id,
                isFaded = !request.isRunning,
                onClick = { onDetail(request.id) },
            )
        }
    }
    incomingSection(R.string.subscriptions__expired, uiState.ended, uiState, contacts, onDetail, isFaded = true)
}

private fun LazyListScope.incomingSection(
    @StringRes titleRes: Int,
    requests: List<PaykitIncomingRequest>,
    uiState: SubscriptionsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onDetail: (String) -> Unit,
    isFaded: Boolean = false,
) {
    if (requests.isEmpty()) return
    item(key = "section-$titleRes") { SectionTitle(titleRes) }
    items(requests, key = { it.key }) { request ->
        SubscriptionRow(
            contact = contacts.contactFor(request.payee),
            note = request.note,
            amount = request.amount.toPaykitAmount(),
            status = stringResource(subscriptionStatusRes(request, uiState.needsCheck(request))),
            testTagId = request.key,
            isFaded = isFaded,
            onClick = { onDetail(request.key) },
        )
    }
}

private fun LazyListScope.allowances(
    uiState: SubscriptionsUiState,
    contacts: ImmutableList<PubkyProfile>,
    onAllowance: (AllowanceRoute) -> Unit,
) {
    item(key = "paused") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("AllowancesPaused")) {
            BodyMSB(text = stringResource(R.string.subscriptions__allowances_paused_title))
            BodyS(
                text = stringResource(R.string.subscriptions__allowances_paused_history_description),
                color = Colors.White64,
            )
        }
    }
    if (uiState.hasLoaded && uiState.allowances.isEmpty()) {
        item(key = "allowances-empty") {
            BodyM(text = stringResource(R.string.subscriptions__allowances_empty_description), color = Colors.White64)
        }
        return
    }
    items(uiState.allowances, key = { it.key }) { allowance ->
        val contact = contacts.contactFor(allowance.counterparty)
        SubscriptionRow(
            contact = contact,
            note = contact.name,
            amount = null,
            status = stringResource(allowance.statusRes()),
            testTagId = allowance.key,
            isFaded = allowance.isInactive,
            onClick = { onAllowance(AllowanceRoute.Detail(allowance.key)) },
        )
    }
}

@Composable
private fun Metrics(monthlyCostSats: ULong?, activeCount: Int, createdCount: Int) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("SubscriptionMetrics")
    ) {
        Metric(R.string.subscriptions__monthly_cost, R.drawable.ic_calendar, Modifier.weight(1f)) {
            monthlyCostSats?.let {
                // A saturated sum stays the largest amount shown, never a negative one.
                MoneyMSB(sats = it.coerceAtMost(Long.MAX_VALUE.toULong()).toLong(), showSymbol = true)
            } ?: BodyMSB(text = "—")
        }
        VerticalDivider(color = Colors.White16, modifier = Modifier.height(50.dp))
        Metric(R.string.subscriptions__active, R.drawable.ic_arrows_clockwise) {
            BodyMSB(text = activeCount.toString())
        }
        VerticalDivider(color = Colors.White16, modifier = Modifier.height(50.dp))
        Metric(R.string.subscriptions__created, R.drawable.ic_asterisk) {
            BodyMSB(text = createdCount.toString())
        }
    }
}

@Composable
private fun Metric(
    @StringRes titleRes: Int,
    @DrawableRes iconRes: Int,
    modifier: Modifier = Modifier,
    value: @Composable () -> Unit,
) {
    Column(modifier = modifier) {
        Caption13Up(text = stringResource(titleRes), color = Colors.White64)
        VerticalSpacer(8.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = Colors.Purple,
                modifier = Modifier.size(24.dp)
            )
            value()
        }
    }
}

@Composable
private fun SectionTitle(@StringRes titleRes: Int) {
    Caption13Up(text = stringResource(titleRes), color = Colors.White64)
}

@Composable
private fun V01Notice(onDismiss: () -> Unit) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Colors.Gray6)
            .padding(16.dp)
            .testTag("SubscriptionsV01Notice")
    ) {
        BodyMSB(text = stringResource(R.string.subscriptions__v01_notice_title))
        BodyS(text = stringResource(R.string.subscriptions__v01_notice_description), color = Colors.White64)
        PrimaryButton(
            text = stringResource(R.string.common__ok),
            onClick = onDismiss,
            modifier = Modifier.testTag("SubscriptionsV01NoticeDismiss")
        )
    }
}

@Composable
private fun EmptyState() {
    Column(modifier = Modifier.fillMaxWidth()) {
        Image(
            painter = painterResource(R.drawable.subscription_intro_clock),
            contentDescription = null,
            modifier = Modifier
                .size(256.dp)
                .align(Alignment.CenterHorizontally)
        )
        VerticalSpacer(32.dp)
        Display(text = stringResource(R.string.subscriptions__empty_headline).withAccent(accentColor = Colors.Purple))
        VerticalSpacer(8.dp)
        BodyM(text = stringResource(R.string.subscriptions__empty_description), color = Colors.White64)
    }
}

@Composable
internal fun SubscriptionRow(
    contact: PubkyProfile,
    note: String,
    amount: PaykitAmount?,
    status: String,
    testTagId: String,
    isFaded: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (isFaded) 0.5f else 1f)
            .clip(RoundedCornerShape(16.dp))
            .background(Colors.Gray6)
            .clickableAlpha(onClick = onClick)
            .padding(16.dp)
            .testTag("SubscriptionRow-$testTagId")
    ) {
        PubkyContactAvatar(profile = contact, size = 40.dp)
        Column(
            modifier = Modifier
                .padding(start = 16.dp)
                .weight(1f)
        ) {
            BodyMSB(
                text = note.ifBlank { stringResource(R.string.subscriptions__subscription) },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            CaptionB(text = status, color = Colors.White64, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        amount?.let { PaykitAmountCell(it) }
    }
}

@StringRes
internal fun subscriptionStatusRes(request: PaykitIncomingRequest, needsCheck: Boolean): Int = when {
    needsCheck -> R.string.wallet__payment_request_needs_check
    request.isRunning && request.period != null && request.canAct -> R.string.subscriptions__pending
    request.isRunning -> R.string.subscriptions__subscribed
    else -> PaymentRequestDisplay.statusRes(request.status)
}

@StringRes
internal fun PaykitAllowance.statusRes(): Int = when (status) {
    PaykitAllowance.Status.ACTIVE -> R.string.subscriptions__allowance_status_active
    PaykitAllowance.Status.AWAITING_ANSWER -> R.string.subscriptions__allowance_status_waiting
    PaykitAllowance.Status.AWAITING_MY_ANSWER -> R.string.subscriptions__allowance_status_needs_answer
    PaykitAllowance.Status.DECLINED -> R.string.subscriptions__allowance_status_declined
    PaykitAllowance.Status.ENDED -> R.string.subscriptions__allowance_status_ended
    PaykitAllowance.Status.CONFLICTED -> R.string.subscriptions__allowance_status_conflicted
}

internal enum class SubscriptionTab : TabItem {
    Overview,
    Allowances,
    Payments,
    ;

    override val uiText: String
        @Composable get() = stringResource(
            when (this) {
                Overview -> R.string.subscriptions__overview
                Allowances -> R.string.subscriptions__allowances
                Payments -> R.string.subscriptions__payments
            }
        )
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        SubscriptionsContent(
            uiState = SubscriptionsUiState(hasLoaded = true, showsV01Notice = true, isIdentityChecked = true),
            contacts = persistentListOf(),
            onBack = {},
            onDetail = {},
            onCreateSubscription = {},
            onAllowance = {},
            onDismissV01Notice = {},
        )
    }
}
