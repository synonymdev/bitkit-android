package to.bitkit.ui.screens.subscriptions

import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.rememberLottieComposition
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ext.UiDateStyle
import to.bitkit.ext.dateTimeFormatterOf
import to.bitkit.ext.nowMillis
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitBillingPeriod
import to.bitkit.models.PaykitExchangeRate
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.paykitRate
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Done
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.services.paykit.PaykitFirstPayment
import to.bitkit.services.paykit.PaykitRequestSender.Companion.ANSWER_WAIT
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitSubscriptionAcceptance
import to.bitkit.ui.LocalCurrencies
import to.bitkit.ui.components.AllowanceRoute
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.FillWidth
import to.bitkit.ui.components.MoneyMSB
import to.bitkit.ui.components.PaykitAmountCell
import to.bitkit.ui.components.PaykitAmountDisplay
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SubscriptionRoute
import to.bitkit.ui.components.SwipeToConfirm
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.rememberMoneyText
import to.bitkit.ui.components.usdtDisplaySats
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.scaffold.rememberChromeHazeStyle
import to.bitkit.ui.screens.paymentrequests.colors
import to.bitkit.ui.screens.subscriptions.SubscriptionsViewModel.FirstPayment
import to.bitkit.ui.screens.wallets.activity.components.CircularIcon
import to.bitkit.ui.screens.wallets.activity.components.CustomTabRowWithSpacing
import to.bitkit.ui.screens.wallets.activity.components.TabItem
import to.bitkit.ui.settingsViewModel
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.sheets.TransactionConfetti
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberSubscriptionNotificationsRequest
import to.bitkit.ui.utils.removeAccentTags
import to.bitkit.ui.utils.uiDateText
import to.bitkit.ui.utils.withAccent
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

@Composable
fun SubscriptionsScreen(
    viewModel: SubscriptionsViewModel,
    onBack: () -> Unit,
    onDetails: (String) -> Unit,
    onReview: (String) -> Unit,
    onCreateSubscription: () -> Unit,
    onAllowance: (AllowanceRoute) -> Unit,
    showPayments: Boolean = false,
    pendingPaymentRequestCount: Int = 0,
    paymentsContent: @Composable (topPadding: Dp) -> Unit = {},
    allowancesViewModel: AllowancesViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val now = rememberSubscriptionNow(uiState.subscriptions)
    val contactList = contacts.toImmutableList()
    val showAllowances = settingsViewModel?.areAllowancesEnabled?.collectAsStateWithLifecycle()?.value == true
    val pausedCard = walletPausedCard()
    val unreached = walletUnreached()
    val isCutOff = isWalletCutOff()

    AllowanceAuthorizationHost(viewModel = allowancesViewModel) {
        SubscriptionsContent(
            uiState = uiState,
            contacts = contactList,
            now = now,
            onBack = onBack,
            initialTab = if (showPayments) SubscriptionTab.Payments else SubscriptionTab.Overview,
            showAllowances = showAllowances,
            pendingPaymentRequestCount = pendingPaymentRequestCount,
            walletPausedCard = pausedCard,
            walletUnreached = unreached,
            isWalletCutOff = isCutOff,
            onSubscription = { subscription ->
                if (subscription.isPayer && subscription.isProposalVisible(now)) {
                    onReview(subscription.id)
                } else {
                    onDetails(subscription.id)
                }
            },
            onCreateSubscription = onCreateSubscription,
            paymentsContent = paymentsContent,
            allowancesContent = { topPadding ->
                AllowancesScreen(
                    topPadding = topPadding,
                    onClickAdd = { onAllowance(AllowanceRoute.Set(listed = it)) },
                    onClickAllowance = {
                        val route = if (it.isAnswerable) AllowanceRoute.Review(it.id) else AllowanceRoute.Details(it.id)
                        onAllowance(route)
                    },
                    walletPausedCard = pausedCard,
                    walletUnreached = unreached,
                    isWalletCutOff = isCutOff,
                    viewModel = allowancesViewModel,
                )
            },
        )
    }
}

@Composable
internal fun SubscriptionsContent(
    uiState: SubscriptionsUiState,
    contacts: ImmutableList<PubkyProfile>,
    now: Instant,
    onBack: () -> Unit,
    onSubscription: (PaykitSubscription) -> Unit,
    onCreateSubscription: () -> Unit,
    initialTab: SubscriptionTab = SubscriptionTab.Overview,
    showAllowances: Boolean = true,
    pendingPaymentRequestCount: Int = 0,
    walletPausedCard: (@Composable () -> Unit)? = null,
    walletUnreached: (@Composable () -> Unit)? = null,
    isWalletCutOff: Boolean = false,
    paymentsContent: @Composable (topPadding: Dp) -> Unit = {},
    allowancesContent: @Composable (topPadding: Dp) -> Unit = {},
) {
    val subscriptions = uiState.subscriptions
    val sections = subscriptionSections(subscriptions, now)
    val hasVisibleSubscriptions = with(sections) {
        proposals.isNotEmpty() || active.isNotEmpty() || expired.isNotEmpty() || created.isNotEmpty()
    }
    val tabs = SubscriptionTab.entries.filter { showAllowances || it != SubscriptionTab.Allowances }.toImmutableList()
    var selectedTabIndex by rememberSaveable { mutableIntStateOf(initialTab.ordinal) }
    val selectedTab = SubscriptionTab.entries[selectedTabIndex].takeIf { it in tabs } ?: SubscriptionTab.Overview

    val hazeState = rememberHazeState()
    val density = LocalDensity.current
    var headerHeight by remember { mutableStateOf(0.dp) }
    var footerHeight by remember { mutableStateOf(0.dp) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Colors.Black)
            .testTag("SubscriptionsScreen")
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .hazeSource(hazeState)
        ) {
            if (selectedTab == SubscriptionTab.Payments) {
                paymentsContent(headerHeight)
            } else if (selectedTab == SubscriptionTab.Allowances) {
                allowancesContent(headerHeight)
            } else if ((!uiState.hasLoaded || isWalletCutOff) && !hasVisibleSubscriptions) {
                // Whether there are subscriptions isn't known yet.
                ListLoading(
                    testTag = "SubscriptionsLoading",
                    topPadding = headerHeight + 32.dp,
                    walletPausedCard = walletPausedCard,
                    walletUnreached = walletUnreached,
                    modifier = Modifier.fillMaxSize()
                )
            } else if (!hasVisibleSubscriptions) {
                SubscriptionEmptyState(
                    walletPausedCard = walletPausedCard,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = headerHeight, bottom = footerHeight)
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = headerHeight + 32.dp,
                        bottom = footerHeight + 32.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(32.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    walletPausedCard?.let { card -> item { card() } }
                    item {
                        SubscriptionMetrics(
                            monthlyCosts = subscriptionMonthlyCosts(subscriptions, now).toImmutableList(),
                            activeCount = sections.active.count { !it.isUnavailable },
                            createdCount = sections.created.size,
                        )
                    }
                    subscriptionSection(
                        titleRes = R.string.subscriptions__proposals,
                        subscriptions = sections.proposals,
                        contacts = contacts,
                        now = now,
                        onSubscription = onSubscription,
                    )
                    subscriptionSection(
                        titleRes = R.string.subscriptions__active,
                        subscriptions = sections.active,
                        contacts = contacts,
                        now = now,
                        onSubscription = onSubscription,
                    )
                    subscriptionSection(
                        titleRes = R.string.subscriptions__expired,
                        subscriptions = sections.expired,
                        contacts = contacts,
                        now = now,
                        onSubscription = onSubscription,
                    )
                    subscriptionSection(
                        titleRes = R.string.subscriptions__created,
                        subscriptions = sections.created,
                        contacts = contacts,
                        now = now,
                        onSubscription = onSubscription,
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .onSizeChanged { headerHeight = with(density) { it.height.toDp() } }
                .hazeEffect(state = hazeState, style = rememberChromeHazeStyle())
        ) {
            AppTopBar(
                titleText = stringResource(R.string.subscriptions__title),
                onBackClick = onBack,
                actions = { DrawerNavIcon() },
            )
            SubscriptionTabs(
                tabs = tabs,
                selectedTab = selectedTab,
                pendingPaymentRequestCount = pendingPaymentRequestCount,
                onTabChange = { selectedTabIndex = it.ordinal },
            )
        }

        if (selectedTab == SubscriptionTab.Overview) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .onSizeChanged { footerHeight = with(density) { it.height.toDp() } }
                    .navigationBarsPadding()
            ) {
                VerticalSpacer(16.dp)
                SecondaryButton(
                    text = stringResource(R.string.subscriptions__create),
                    onClick = onCreateSubscription,
                    hazeState = hazeState,
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .testTag("SubscriptionCreate")
                )
                VerticalSpacer(16.dp)
            }
        }
    }
}

internal data class SubscriptionSections(
    val proposals: List<PaykitSubscription>,
    val active: List<PaykitSubscription>,
    val expired: List<PaykitSubscription>,
    val created: List<PaykitSubscription>,
)

internal fun subscriptionSections(
    subscriptions: List<PaykitSubscription>,
    now: Instant,
) = SubscriptionSections(
    proposals = subscriptions.filter { it.isPayer && it.isProposalVisible(now) },
    active = subscriptions.filter { it.isPayer && it.runsUntilPaidThrough(now) && !it.isStopped(now) },
    expired = subscriptions.filter {
        it.isPayer && (it.hasEnded(now) && it.wasAccepted || it.isStopped(now)) ||
            it.isCreatedAndLapsed(now) || it.wasNeverSent
    },
    created = subscriptions.filter { it.isCreatedVisible(now) && !it.isCreatedAndLapsed(now) },
)

private fun LazyListScope.subscriptionSection(
    @StringRes titleRes: Int,
    subscriptions: List<PaykitSubscription>,
    contacts: ImmutableList<PubkyProfile>,
    now: Instant,
    onSubscription: (PaykitSubscription) -> Unit,
) {
    if (subscriptions.isEmpty()) return
    item(key = "subscription-section-$titleRes") {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Caption13Up(text = stringResource(titleRes), color = Colors.White64)
            subscriptions.forEach { subscription ->
                SubscriptionRow(
                    subscription = subscription,
                    contact = contacts.contactFor(subscription),
                    subtitle = subscription.rowSubtitle(now),
                    faded = subscription.hasEnded(now),
                    onClick = { onSubscription(subscription) },
                )
            }
        }
    }
}

@Composable
private fun SubscriptionTabs(
    tabs: ImmutableList<SubscriptionTab>,
    selectedTab: SubscriptionTab,
    pendingPaymentRequestCount: Int,
    onTabChange: (SubscriptionTab) -> Unit,
) {
    CustomTabRowWithSpacing(
        tabs = tabs,
        currentTabIndex = tabs.indexOf(selectedTab),
        selectedColor = Colors.White,
        onTabChange = onTabChange,
        badgeCount = { tab -> pendingPaymentRequestCount.takeIf { tab == SubscriptionTab.Payments } },
        modifier = Modifier.padding(horizontal = 16.dp)
    )
}

internal enum class SubscriptionTab : TabItem {
    Overview,
    Allowances,
    Payments;

    override val uiText: String
        @Composable get() = stringResource(
            when (this) {
                Overview -> R.string.subscriptions__overview
                Allowances -> R.string.subscriptions__allowances
                Payments -> R.string.subscriptions__payments
            }
        )
}

@Composable
private fun SubscriptionEmptyState(
    modifier: Modifier = Modifier,
    walletPausedCard: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 32.dp)
    ) {
        walletPausedCard?.invoke()
        FillHeight()
        Image(
            painter = painterResource(R.drawable.subscription_intro_clock),
            contentDescription = null,
            modifier = Modifier
                .size(256.dp)
                .align(Alignment.CenterHorizontally)
        )
        VerticalSpacer(32.dp)
        Display(
            text = stringResource(R.string.subscriptions__empty_headline).withAccent(accentColor = Colors.Purple),
        )
        VerticalSpacer(8.dp)
        BodyM(text = stringResource(R.string.subscriptions__empty_description), color = Colors.White64)
    }
}

@Composable
private fun SubscriptionMetrics(monthlyCosts: ImmutableList<PaykitAmount>, activeCount: Int, createdCount: Int) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("SubscriptionMetrics")
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Caption13Up(text = stringResource(R.string.subscriptions__monthly_cost), color = Colors.White64)
            VerticalSpacer(8.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painterResource(R.drawable.ic_calendar),
                    contentDescription = null,
                    tint = Colors.Purple,
                    modifier = Modifier.size(24.dp)
                )
                val totalSats = subscriptionMonthlyCostSats(monthlyCosts, LocalCurrencies.current.paykitRate)
                if (totalSats != null) {
                    MoneyMSB(sats = totalSats, showSymbol = true)
                } else {
                    BodyMSB(text = "—")
                }
            }
        }
        VerticalDivider(color = Colors.White16, modifier = Modifier.height(50.dp))
        Column {
            Caption13Up(text = stringResource(R.string.subscriptions__active), color = Colors.White64)
            VerticalSpacer(8.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_arrows_clockwise), contentDescription = null, tint = Colors.Purple)
                BodyMSB(text = activeCount.toString())
            }
        }
        VerticalDivider(color = Colors.White16, modifier = Modifier.height(50.dp))
        Column {
            Caption13Up(text = stringResource(R.string.subscriptions__created), color = Colors.White64)
            VerticalSpacer(8.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_asterisk), contentDescription = null, tint = Colors.Purple)
                BodyMSB(text = createdCount.toString())
            }
        }
    }
}

@Composable
fun SubscriptionDetailScreen(
    viewModel: SubscriptionsViewModel,
    id: String,
    onBack: () -> Unit,
    onMoreInfo: (String) -> Unit,
    onCancel: (String) -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val subscription = uiState.subscriptions.firstOrNull { it.id == id }
    SubscriptionDetailContent(
        subscription = subscription,
        contacts = contacts.toImmutableList(),
        now = rememberSubscriptionNow(listOfNotNull(subscription).toImmutableList()),
        onBack = onBack,
        onMoreInfo = onMoreInfo,
        onCancel = onCancel,
        hasLoaded = uiState.hasLoaded,
    )
}

@Composable
internal fun SubscriptionDetailContent(
    subscription: PaykitSubscription?,
    contacts: ImmutableList<PubkyProfile>,
    now: Instant,
    onBack: () -> Unit,
    onMoreInfo: (String) -> Unit,
    onCancel: (String) -> Unit,
    hasLoaded: Boolean = true,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Colors.Black)
            .navigationBarsPadding()
            .testTag("SubscriptionDetail")
    ) {
        AppTopBar(
            titleText = subscription?.note ?: stringResource(R.string.subscriptions__subscription),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )
        if (subscription == null) {
            if (!hasLoaded) {
                ListLoading(
                    testTag = "SubscriptionDetailLoading",
                    topPadding = 0.dp,
                    modifier = Modifier.weight(1f)
                )
                return@Column
            }
            FillHeight()
            BodyM(
                text = stringResource(R.string.subscriptions__unavailable),
                color = Colors.White64,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            FillHeight()
            return@Column
        }

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(32.dp),
            modifier = Modifier
                .weight(1f)
                .alpha(if (subscription.hasEnded(now)) 0.5f else 1f),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Caption13Up(text = subscription.recurrence.cadenceText(), color = Colors.White64)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        PaykitAmountDisplay(subscription.amount, modifier = Modifier.weight(1f))
                        SubscriptionAvatar(
                            subscription = subscription,
                            contact = contacts.contactFor(subscription),
                            size = 48.dp,
                        )
                    }
                }
            }
            if (subscription.isHeldAfterRestore) {
                item { HeldAfterRestoreText() }
            }
            item { SubscriptionDetailsGrid(subscription, now) }
            val payments = subscription.payments()
            if (payments.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Caption13Up(text = stringResource(R.string.subscriptions__payments), color = Colors.White64)
                        payments.forEach { payment ->
                            SubscriptionPaymentCard(subscription, payment)
                        }
                    }
                }
            }
        }
        SubscriptionDetailFooter(subscription, now, onMoreInfo = onMoreInfo, onCancel = onCancel)
    }
}

/** The paid periods as the detail lists them: the latest first. */
internal fun PaykitSubscription.payments(): List<PaykitBillingPeriod> =
    (if (isCreatedByUser) submittedPeriods else paidPeriods).sortedByDescending { it.startsAt }

@Composable
private fun SubscriptionPaymentCard(subscription: PaykitSubscription, period: PaykitBillingPeriod) {
    val colors = subscription.railOf(period).colors(isPaid = period in subscription.paidPeriods)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(Colors.Gray6)
            .padding(16.dp)
            .testTag("SubscriptionPayment-${period.startsAt.toEpochMilliseconds()}")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .weight(1f)
                .width(IntrinsicSize.Max)
                .align(Alignment.CenterVertically)
        ) {
            CircularIcon(
                icon = painterResource(if (subscription.isPayer) R.drawable.ic_sent else R.drawable.ic_received),
                iconColor = colors.icon,
                backgroundColor = colors.background,
                size = 40.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                BodyMSB(
                    text = subscription.note ?: stringResource(R.string.subscriptions__subscription),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                BodyS(
                    text = uiDateText(period.startsAt.epochSeconds.toULong(), UiDateStyle.DATE),
                    color = Colors.White64,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        PaykitAmountCell(
            amount = subscription.amount,
            prefix = if (subscription.isPayer) "-" else "+",
            showBitcoinSymbol = false,
            // The payer reported it, and this wallet hasn't found the payment yet.
            status = stringResource(R.string.wallet__payment_request_pending)
                .takeIf { period !in subscription.paidPeriods },
            maxAmountLines = 1,
            statusModifier = Modifier.width(IntrinsicSize.Max),
        )
    }
}

/** Shown while the user can still answer a subscription a restore put on hold: a cancel may be missing here. */
@Composable
private fun HeldAfterRestoreText() {
    BodyM(
        text = stringResource(R.string.wallet__payment_request_held_after_restore),
        color = Colors.White64,
        modifier = Modifier.testTag("SubscriptionHeldAfterRestore")
    )
}

@Composable
private fun SubscriptionDetailsGrid(subscription: PaykitSubscription, now: Instant) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SubscriptionDetailCell(
                stringResource(R.string.subscriptions__subscription),
                subscription.note ?: stringResource(R.string.subscriptions__subscription),
                R.drawable.ic_cube,
                Modifier.weight(1f),
            )
            SubscriptionDetailCell(
                stringResource(R.string.subscriptions__frequency),
                frequencyText(subscription.recurrence),
                R.drawable.ic_arrows_clockwise,
                Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SubscriptionDetailCell(
                stringResource(R.string.subscriptions__status),
                stringResource(subscription.statusRes(now)),
                R.drawable.ic_check,
                Modifier
                    .weight(1f)
                    .testTag("SubscriptionStatus"),
            )
            if (subscription.shouldShowTiming(now)) {
                SubscriptionDetailCell(
                    stringResource(subscription.timingTitleRes(now)),
                    subscription.renewalText(now),
                    R.drawable.ic_calendar,
                    Modifier.weight(1f),
                )
            } else {
                FillWidth()
            }
        }
        if (subscription.isCreatedByUser) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                SubscriptionDetailCell(
                    stringResource(R.string.subscriptions__subscribers),
                    if (subscription.state == PaykitSubscription.State.ACTIVE) "1" else "0",
                    R.drawable.ic_users,
                    Modifier.weight(1f),
                )
                SubscriptionDetailCell(
                    stringResource(R.string.subscriptions__payments),
                    subscription.paidPeriods.size.toString(),
                    R.drawable.ic_coins,
                    Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun SubscriptionDetailCell(
    title: String,
    value: String,
    @DrawableRes iconRes: Int,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .height(68.dp)
    ) {
        Caption13Up(text = title, color = Colors.White64)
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
private fun SubscriptionDetailFooter(
    subscription: PaykitSubscription,
    now: Instant,
    onMoreInfo: (String) -> Unit,
    onCancel: (String) -> Unit,
) {
    val hasMoreInfo = subscription.metadata.description != null || subscription.metadata.benefits.isNotEmpty()
    val canCancel = subscription.canCancel(now)
    if (!hasMoreInfo && !canCancel) return
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp)
    ) {
        if (hasMoreInfo && !subscription.isCreatedByUser) {
            SecondaryButton(
                text = stringResource(R.string.subscriptions__more_info),
                onClick = { onMoreInfo(subscription.id) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("SubscriptionMoreInfo")
            )
        }
        if (canCancel) {
            PrimaryButton(
                text = stringResource(
                    if (subscription.isCreatedByUser) R.string.common__delete else R.string.subscriptions__cancel
                ),
                onClick = { onCancel(subscription.id) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("SubscriptionCancel"),
                icon = {
                    Icon(
                        painter = painterResource(
                            if (subscription.isCreatedByUser) R.drawable.ic_trash else R.drawable.ic_x
                        ),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
            )
        }
    }
}

/** Figma draws the review clock at 288dp inside its 256dp slot, rotated 15 degrees and shifted 7dp left. */
private const val CLOCK_SCALE = 288f / 256f
private const val CLOCK_ROTATION_DEGREES = 15f
private val CLOCK_OFFSET_X = (-7).dp

@Composable
fun SubscriptionSheet(
    viewModel: SubscriptionsViewModel,
    initialRoute: SubscriptionRoute,
    onClose: () -> Unit,
    onPay: (PaykitFirstPayment) -> Unit,
    isClosing: () -> Boolean = { false },
    requestNotifications: () -> Unit = rememberSubscriptionNotificationsRequest(),
) {
    var route by remember(initialRoute) { mutableStateOf(initialRoute) }
    var previousRoute by remember(initialRoute) { mutableStateOf<SubscriptionRoute?>(null) }
    // The answer given in this sheet, which can be closed meanwhile: it then goes on without it.
    var isAnswering by remember(initialRoute) { mutableStateOf(false) }
    // It closes already: closing it again would close the next sheet.
    var isLeaving by remember(initialRoute) { mutableStateOf(false) }
    // A swipe that did nothing goes back, so the next one is a whole one again.
    var failures by remember(initialRoute) { mutableIntStateOf(0) }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val underWay by viewModel.underWay.collectAsStateWithLifecycle()
    val firstPayment by viewModel.firstPayment.collectAsStateWithLifecycle()
    val subject = Subject.Subscription(initialRoute.id)
    // Until its answer is here, and then until it is clear what becomes of the first payment. As it is right now.
    val isLoading = { isAnswering || viewModel.firstPayment.value != null }
    // Also one from a sheet closed before this one.
    val isWorking = isLoading() || firstPayment != null || isLeaving || subject in underWay
    val subscription = uiState.subscriptions.firstOrNull { it.id == route.id }
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val now = rememberSubscriptionNow(listOfNotNull(subscription).toImmutableList())
    // In the sheet's scope, as a step leaves when the subscription is gone before its call returns.
    val scope = rememberCoroutineScope()
    val leave = {
        if (!isLeaving) {
            isLeaving = true
            onClose()
        }
    }
    val isShown = { isShown(scope, isLeaving, isClosing()) }
    val onAccepted: (PaykitFirstPayment?) -> Unit = { due ->
        val success = SubscriptionRoute.Success(initialRoute.id)
        // The payment of a sheet that gave up, or that the user closes already, opens later, to be reviewed. Asked
        // right now, as the sheet can close before this is drawn again.
        if (!isShown() || success.isGone(viewModel.uiState.value, Clock.System.now())) {
            leave()
        } else if (due != null && viewModel.openFirstPayment(subject)) {
            onPay(due)
        } else {
            route = success
        }
    }

    LaunchedEffect(route, subscription, isLoading(), uiState.hasLoaded, now) {
        if (route.isGone(uiState, now, isLoading())) leave()
    }
    FirstPaymentLeft(viewModel, onLeft = { onAccepted(null) }, onSignedOut = leave)
    LaunchedEffect(viewModel, initialRoute) {
        viewModel.awaitDone(initialRoute) {
            // An acceptance made in this sheet says itself what comes next.
            route is SubscriptionRoute.Cancel || !isLoading() && route !is SubscriptionRoute.Success
        }
        leave()
    }
    CloseUnanswered(
        viewModel = viewModel,
        route = route,
        isLoading = isLoading,
        onClose = {
            viewModel.tellUnconfirmed(it, isShown)
            leave()
        },
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .sheetHeight()
            .gradientBackground(startColor = Colors.Gray6, endColor = Colors.Black)
            .testTag("SubscriptionSheet")
    ) {
        if (route is SubscriptionRoute.Success) {
            // The acceptance went out, also while the list doesn't have it.
            SubscriptionSuccess(onClose = leave, paymentType = null)
            return@Box
        }
        if (subscription == null) {
            if (uiState.hasLoaded && !isWorking) SubscriptionUnavailable(onClose = onClose)
            return@Box
        }
        when (route) {
            is SubscriptionRoute.Review -> key(failures) {
                SubscriptionReview(
                    subscription = subscription,
                    now = now,
                    contact = contacts.contactFor(subscription),
                    onDetails = {
                        if (!isWorking) {
                            previousRoute = route
                            route = SubscriptionRoute.Details(subscription.id)
                        }
                    },
                    onSubscribe = {
                        requestNotifications()
                        isAnswering = true
                        scope.launch {
                            val result = viewModel.subscribe(subscription, isShown)
                            result?.onSuccess { acceptance ->
                                when (acceptance) {
                                    // Nothing says yet that the subscription runs, so its proposal stays in the list.
                                    PaykitSubscriptionAcceptance.Kept -> leave()

                                    is PaykitSubscriptionAcceptance.Sent -> onAccepted(acceptance.due)
                                }
                            }?.onFailure {
                                if (it is PaykitRequestsError.Unavailable || it is PaykitRequestsError.Expired) leave()
                            }
                            if (result?.isSuccess != true && !isLeaving) failures++
                            isAnswering = false
                        }
                    },
                    isWorking = isWorking,
                )
            }
            is SubscriptionRoute.Success -> Unit
            is SubscriptionRoute.Details -> SubscriptionMoreInfo(
                subscription = subscription,
                contact = contacts.contactFor(subscription),
                onBack = {
                    previousRoute?.let { route = it } ?: onClose()
                    previousRoute = null
                },
            )
            is SubscriptionRoute.Cancel -> key(failures) {
                SubscriptionCancel(
                    subscription = subscription,
                    contact = contacts.contactFor(subscription),
                    onDetails = {
                        if (!isWorking) {
                            previousRoute = route
                            route = SubscriptionRoute.Details(subscription.id)
                        }
                    },
                    onCancel = {
                        isAnswering = true
                        scope.launch {
                            // It closes as soon as the call went through.
                            val result = viewModel.cancel(subscription, isShown)
                            result?.onFailure { if (it is PaykitRequestsError.Unavailable) leave() }
                            if (result?.isSuccess != true && !isLeaving) failures++
                            isAnswering = false
                        }
                    },
                    isWorking = isWorking,
                )
            }
        }
    }
}

/**
 * Whether [list] tells that what a sheet at this route shows is over, so that it closes. While the review [isLoading],
 * a proposal gone from the list can be the one accepted there.
 */
internal fun SubscriptionRoute.isGone(
    list: SubscriptionsUiState,
    now: Instant,
    isLoading: Boolean = false,
): Boolean {
    val subscription = list.subscriptions.firstOrNull { it.id == id }
    return when (this) {
        is SubscriptionRoute.Review ->
            list.hasLoaded && !isLoading && subscription?.isProposalVisible(now) != true
        // Its payee can cancel it before the user sees that screen, as while the system asks for notifications. Its
        // fixed end can come before the list was read.
        is SubscriptionRoute.Success -> subscription?.hasEnded(now) == true
        is SubscriptionRoute.Details, is SubscriptionRoute.Cancel -> false
    }
}

/** Whether the user still sees the sheet that [scope] is of. */
internal fun isShown(scope: CoroutineScope, isLeaving: Boolean, isClosing: Boolean) =
    scope.isActive && !isLeaving && !isClosing

/**
 * Waits until the action a sheet at [route] was opened for went through, and that [closes] the sheet. Another action on
 * the same subscription can still end late, and leaves it open.
 */
private suspend fun SubscriptionsViewModel.awaitDone(route: SubscriptionRoute, closes: () -> Boolean) {
    val action = when (route) {
        is SubscriptionRoute.Review -> Action.ACCEPT
        is SubscriptionRoute.Cancel -> Action.END
        else -> awaitCancellation()
    }
    wentThrough.first { it == Done(action, Subject.Subscription(route.id)) && closes() }
}

/**
 * Says once the first payment is given up, with [onSignedOut] when the user signed out since the swipe, else with
 * [onLeft]. It is given up too when the sheet that was swiped goes, as with a recreated activity.
 */
@Composable
private fun FirstPaymentLeft(viewModel: SubscriptionsViewModel, onLeft: () -> Unit, onSignedOut: () -> Unit) {
    val firstPayment by viewModel.firstPayment.collectAsStateWithLifecycle()
    LaunchedEffect(firstPayment) {
        if (firstPayment != FirstPayment.LEFT) return@LaunchedEffect
        if (viewModel.isSignedInAsSwiped()) onLeft() else onSignedOut()
    }
    DisposableEffect(viewModel) {
        onDispose { viewModel.onSheetGone() }
    }
}

/**
 * Closes the sheet at [route] when it takes too long: its own answer and the first payment after it, for as long as it
 * [isLoading], or an answer from a sheet closed before it. The swipe that accepts pays too, so it isn't given up while
 * it gets on, see [SubscriptionsViewModel.timeLeft]. Once Paykit accepted, only the first payment is given up instead.
 */
@Composable
private fun CloseUnanswered(
    viewModel: SubscriptionsViewModel,
    route: SubscriptionRoute,
    isLoading: () -> Boolean,
    onClose: suspend (Subject) -> Unit,
) {
    val subject = Subject.Subscription(route.id)
    val underWay by viewModel.underWay.collectAsStateWithLifecycle()
    val isAwaited = isLoading() || subject in underWay
    CloseUnanswered(
        awaited = subject.takeIf {
            (route is SubscriptionRoute.Review || route is SubscriptionRoute.Cancel) && isAwaited
        },
        isUnderWay = { isLoading() || it in viewModel.underWay.value },
        onClose = {
            if (route is SubscriptionRoute.Review && viewModel.isAccepted(it)) {
                viewModel.leaveFirstPayment()
            } else {
                onClose(it)
            }
        },
        timeLeft = { if (route is SubscriptionRoute.Review) viewModel.timeLeft(it) else Duration.ZERO },
    )
}

/**
 * Closes a sheet that shows [awaited] as under way for as long as [after]: Paykit's call takes 40 seconds and more
 * while its server doesn't answer. The call goes on, and the list shows what it is about as it is. What got on
 * meanwhile has some [timeLeft] then. It is asked and not observed, as nothing is while the app is in the background.
 */
@Composable
internal fun CloseUnanswered(
    awaited: Subject?,
    isUnderWay: (Subject) -> Boolean,
    onClose: suspend (Subject) -> Unit,
    after: Duration = ANSWER_WAIT,
    timeLeft: (Subject) -> Duration = { Duration.ZERO },
) {
    val close by rememberUpdatedState(onClose)
    val remaining by rememberUpdatedState(timeLeft)
    LaunchedEffect(awaited) {
        if (awaited == null) return@LaunchedEffect
        var left = after
        while (left.isPositive()) {
            delay(left)
            left = remaining(awaited)
        }
        // The answer can have come just now.
        if (isUnderWay(awaited)) close(awaited)
    }
}

@Composable
private fun SubscriptionUnavailable(onClose: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__subscription))
        FillHeight()
        BodyM(text = stringResource(R.string.subscriptions__unavailable), color = Colors.White64)
        FillHeight()
        PrimaryButton(text = stringResource(R.string.common__close), onClick = onClose)
        VerticalSpacer(16.dp)
    }
}

/** Keeps the review of an accepted subscription on screen while its first payment is sent. */
@Composable
fun SubscriptionFirstPaymentProgress(
    subscription: PaykitSubscription,
    contact: PubkyProfile,
    modifier: Modifier = Modifier,
) {
    SubscriptionReview(
        subscription = subscription,
        contact = contact,
        now = rememberSubscriptionNow(persistentListOf(subscription)),
        onDetails = null,
        onSubscribe = {},
        isPaying = true,
        modifier = modifier
    )
}

@Composable
internal fun SubscriptionReview(
    subscription: PaykitSubscription,
    contact: PubkyProfile,
    now: Instant,
    onDetails: (() -> Unit)?,
    onSubscribe: () -> Unit,
    modifier: Modifier = Modifier,
    isWorking: Boolean = false,
    isPaying: Boolean = false,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__review_and_subscribe))
        if (subscription.amount.asset == PaykitAsset.BTC) {
            rememberMoneyText(sats = subscription.displaySats, reversed = true, showSymbol = true)?.let {
                Caption13Up(text = it.removeAccentTags(), color = Colors.White64)
            }
        }
        PaykitAmountDisplay(subscription.amount)
        VerticalSpacer(24.dp)
        // Empty when the payee takes every way to pay, so there are none to name.
        if (subscription.acceptedEndpointIdentifiers.isNotEmpty()) {
            SubscriptionPaymentMethods(
                title = stringResource(R.string.subscriptions__payment_methods),
                endpoints = subscription.acceptedEndpointIdentifiers.toImmutableList(),
            )
            VerticalSpacer(24.dp)
        }
        SubscriptionProviderCard(subscription, contact, onClick = onDetails, showAsCard = true)
        if (!subscription.isRecurrenceSupported) {
            VerticalSpacer(16.dp)
            BodyM(text = stringResource(R.string.subscriptions__unsupported_description), color = Colors.White64)
        } else if (!subscription.isAmountSupported) {
            VerticalSpacer(16.dp)
            BodyM(
                text = stringResource(R.string.subscriptions__unsupported_payment_description),
                color = Colors.White64,
            )
        }
        if (subscription.isHeldAfterRestore) {
            VerticalSpacer(16.dp)
            HeldAfterRestoreText()
        }
        FillHeight()
        Image(
            painter = painterResource(R.drawable.subscription_clock),
            contentDescription = null,
            modifier = Modifier
                .size(256.dp)
                .align(Alignment.CenterHorizontally)
                .graphicsLayer {
                    scaleX = CLOCK_SCALE
                    scaleY = CLOCK_SCALE
                    rotationZ = CLOCK_ROTATION_DEGREES
                    translationX = CLOCK_OFFSET_X.toPx()
                }
        )
        FillHeight()
        if (isWorking || isPaying || subscription.isProposalActionable(now)) {
            SwipeToConfirm(
                text = stringResource(R.string.subscriptions__swipe_to_subscribe),
                color = if (subscription.takesOnlyUsdt) Colors.Usdt else Colors.Brand,
                loading = isWorking || isPaying,
                confirmed = isPaying,
                onConfirm = onSubscribe,
                modifier = Modifier.testTag("SubscriptionSubscribeSwipe")
            )
        }
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun SubscriptionProviderCard(
    subscription: PaykitSubscription,
    contact: PubkyProfile,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    showAsCard: Boolean = onClick != null,
) {
    val displayedSubtitle = subtitle ?: subscription.subscriptionFrequencyText()
    val cardModifier = if (!showAsCard) {
        Modifier.fillMaxWidth()
    } else {
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Colors.Gray6)
            .then(onClick?.let { Modifier.clickable(onClick = it) } ?: Modifier)
            .padding(16.dp)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = cardModifier
    ) {
        SubscriptionAvatar(subscription = subscription, contact = contact, size = 40.dp)
        Column(Modifier.padding(start = 16.dp).weight(1f)) {
            BodyMSB(
                text = subscription.note ?: stringResource(R.string.subscriptions__subscription),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BodyS(
                text = displayedSubtitle,
                color = Colors.White64,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (showAsCard) {
            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Colors.White64)
        }
    }
}

@Composable
fun SubscriptionSuccess(
    onClose: () -> Unit,
    paymentType: NewTransactionSheetType?,
    modifier: Modifier = Modifier,
    usdtAmount: ULong? = null,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .navigationBarsPadding()
    ) {
        if (usdtAmount != null) {
            TransactionConfetti(
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.ONCHAIN,
                    direction = NewTransactionSheetDirection.SENT,
                    usdtAmount = usdtAmount,
                )
            )
        } else {
            val composition by rememberLottieComposition(
                LottieCompositionSpec.RawRes(subscriptionConfettiResource(paymentType))
            )
            LottieAnimation(
                composition = composition,
                contentScale = ContentScale.Crop,
                iterations = 100,
                modifier = Modifier.fillMaxSize()
            )
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            SheetTopBar(titleText = stringResource(R.string.subscriptions__subscribed))
            FillHeight()
            Image(
                painter = painterResource(R.drawable.check),
                contentDescription = null,
                modifier = Modifier.size(256.dp).align(Alignment.CenterHorizontally)
            )
            FillHeight()
            PrimaryButton(text = stringResource(R.string.common__close), onClick = onClose)
            VerticalSpacer(16.dp)
        }
    }
}

@RawRes
internal fun subscriptionConfettiResource(paymentType: NewTransactionSheetType?): Int =
    if (paymentType == NewTransactionSheetType.ONCHAIN) R.raw.confetti_orange else R.raw.confetti_purple

@Composable
private fun SubscriptionMoreInfo(
    subscription: PaykitSubscription,
    contact: PubkyProfile,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__details), onBack = onBack)
        SubscriptionProviderCard(subscription, contact)
        VerticalSpacer(24.dp)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.weight(1f)) {
            subscription.metadata.description?.let { item { BodyM(it) } }
            items(subscription.metadata.benefits) { benefit ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BodySSB("•")
                    BodySSB(benefit)
                }
            }
        }
        PrimaryButton(text = stringResource(R.string.common__ok), onClick = onBack)
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun SubscriptionCancel(
    subscription: PaykitSubscription,
    contact: PubkyProfile,
    onDetails: () -> Unit,
    onCancel: () -> Unit,
    isWorking: Boolean,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        SheetTopBar(
            titleText = stringResource(
                if (subscription.isCreatedByUser) {
                    R.string.subscriptions__delete_subscription
                } else {
                    R.string.subscriptions__cancel_subscription
                }
            )
        )
        if (subscription.amount.asset == PaykitAsset.BTC) {
            rememberMoneyText(sats = subscription.displaySats, reversed = true, showSymbol = true)?.let {
                Caption13Up(text = it.removeAccentTags(), color = Colors.White64)
            }
        }
        PaykitAmountDisplay(subscription.amount)
        VerticalSpacer(24.dp)
        SubscriptionProviderCard(
            subscription = subscription,
            contact = contact,
            subtitle = subscription.rowSubtitle(Clock.System.now()),
            onClick = onDetails,
        )
        FillHeight()
        Image(
            painter = painterResource(
                if (subscription.isCreatedByUser) R.drawable.subscription_trash else R.drawable.cross
            ),
            contentDescription = null,
            modifier = Modifier
                .size(256.dp)
                .align(Alignment.CenterHorizontally),
        )
        FillHeight()
        SwipeToConfirm(
            text = stringResource(
                if (subscription.isCreatedByUser) {
                    R.string.subscriptions__swipe_to_delete
                } else {
                    R.string.subscriptions__swipe_to_cancel
                }
            ),
            color = Colors.Brand,
            loading = isWorking,
            onConfirm = onCancel,
            modifier = Modifier.testTag("SubscriptionCancelSwipe")
        )
        VerticalSpacer(16.dp)
    }
}

internal fun List<PubkyProfile>.contactFor(subscription: PaykitSubscription): PubkyProfile =
    firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, subscription.counterparty) }
        ?: PubkyProfile.placeholder(subscription.counterparty)

/** "Per month" for one unit, "Every 3 months" for more. */
@Composable
private fun Recurrence.cadenceText(): String {
    val isSingle = every == 1uL
    val res = when (unit) {
        RecurrenceUnit.DAY -> if (isSingle) R.string.subscriptions__per_day else R.string.subscriptions__every_days
        RecurrenceUnit.WEEK -> if (isSingle) R.string.subscriptions__per_week else R.string.subscriptions__every_weeks
        RecurrenceUnit.MONTH ->
            if (isSingle) R.string.subscriptions__per_month else R.string.subscriptions__every_months

        RecurrenceUnit.YEAR -> if (isSingle) R.string.subscriptions__per_year else R.string.subscriptions__every_years
        RecurrenceUnit.MINUTE, RecurrenceUnit.HOUR ->
            return stringResource(R.string.subscriptions__unsupported_frequency)
    }
    if (isSingle) return stringResource(res)
    return stringResource(res, every.coerceAtMost(Int.MAX_VALUE.toULong()).toInt())
}

/** "Monthly" for one unit, "Every 3 months" for more. */
@Composable
internal fun frequencyText(recurrence: Recurrence): String {
    if (recurrence.every != 1uL) return recurrence.cadenceText()
    return when (recurrence.unit) {
        RecurrenceUnit.DAY -> stringResource(R.string.subscriptions__daily)
        RecurrenceUnit.WEEK -> stringResource(R.string.subscriptions__weekly)
        RecurrenceUnit.MONTH -> stringResource(R.string.subscriptions__monthly)
        RecurrenceUnit.YEAR -> stringResource(R.string.subscriptions__yearly)
        RecurrenceUnit.MINUTE, RecurrenceUnit.HOUR ->
            stringResource(R.string.subscriptions__unsupported_frequency)
    }
}

@Composable
internal fun PaykitSubscription.subscriptionFrequencyText(): String {
    if (recurrence.every != 1uL) return recurrence.cadenceText()
    return when (recurrence.unit) {
        RecurrenceUnit.DAY -> stringResource(R.string.subscriptions__daily_subscription)
        RecurrenceUnit.WEEK -> stringResource(R.string.subscriptions__weekly_subscription)
        RecurrenceUnit.MONTH -> stringResource(R.string.subscriptions__monthly_subscription)
        RecurrenceUnit.YEAR -> stringResource(R.string.subscriptions__yearly_subscription)
        RecurrenceUnit.MINUTE, RecurrenceUnit.HOUR ->
            stringResource(R.string.subscriptions__unsupported_frequency)
    }
}

@Composable
private fun PaykitSubscription.rowSubtitle(now: Instant): String {
    createdRowSubtitle(now)?.let { return it }
    val (res, date) = rowSubtitleSpec(now) ?: return subscriptionFrequencyText()
    return if (date == null) stringResource(res) else stringResource(res, date.formatShortDate())
}

/** The string and date behind the row subtitle, or null when it shows the frequency. */
internal fun PaykitSubscription.rowSubtitleSpec(now: Instant): Pair<Int, Instant?>? = when {
    hasFailed && isProposalVisible(now) -> R.string.wallet__payment_request_status_unavailable to null
    isProposalVisible(now) -> null
    isCancelUnrecorded -> R.string.subscriptions__pending to null
    !isRecurrenceSupported -> null
    wasNeverSent -> R.string.settings__support__title_unsuccess to null
    runsUntilPaidThrough(now) -> when {
        isUnavailable -> R.string.wallet__payment_request_status_unavailable to null
        endsAt != null || !isActive(now) -> R.string.subscriptions__expires_date to expiryDate()
        else -> nextPeriodAfter(now)?.startsAt?.let { R.string.subscriptions__renews_date to it }
    }
    else -> endsAt?.let { R.string.subscriptions__expires_date to (canceledPaidThrough() ?: it) }
        ?: (R.string.subscriptions__expired to null)
}

@Composable
private fun PaykitSubscription.createdRowSubtitle(now: Instant): String? {
    // One that failed isn't on its way, so [rowSubtitleSpec] says how it stands.
    if (!isCreatedByUser || hasFailed) return null
    return when {
        isProposalVisible(now) -> stringResource(
            when {
                isDelivered -> R.string.subscriptions__proposal_sent_status
                isWithPaykit -> R.string.subscriptions__proposal_queued_status
                else -> R.string.wallet__payment_request_sending
            }
        )
        isActive(now) -> stringResource(
            if (paidPeriods.size == 1) {
                R.string.subscriptions__created_summary_single_payment
            } else {
                R.string.subscriptions__created_summary
            },
            paidPeriods.size,
        )
        else -> null
    }
}

internal fun PaykitSubscription.shouldShowTiming(now: Instant): Boolean =
    if (isUnavailable) endsAt != null else isActive(now) || expiryDate() != null && !isCancelUnrecorded

internal fun PaykitSubscription.expiryDate(): Instant? =
    canceledPaidThrough() ?: endsAt ?: paidPeriods.maxOfOrNull { it.endsAt }

/** One Paykit pays nothing of doesn't run, unless it is canceled and still paid for: listed as expired. */
private fun PaykitSubscription.isStopped(now: Instant): Boolean =
    isUnavailable && canceledPaidThrough()?.let { it > now } != true

/**
 * A canceled subscription the user created with a payment, confirmed or not, past its last confirmed period: listed as
 * expired, not as created.
 */
private fun PaykitSubscription.isCreatedAndLapsed(now: Instant): Boolean =
    isCreatedByUser && state == PaykitSubscription.State.CANCELED && !runsUntilPaidThrough(now) &&
        (paidPeriods + submittedPeriods).isNotEmpty()

/** Shown as expired: it no longer runs, whether canceled, rejected or lapsed. */
internal fun PaykitSubscription.hasEnded(now: Instant): Boolean = isExpired(now) && !runsUntilPaidThrough(now)

@StringRes
internal fun PaykitSubscription.statusRes(now: Instant): Int = when {
    hasFailed && isProposalVisible(now) -> R.string.wallet__payment_request_status_unavailable
    isProposalVisible(now) || isCancelUnrecorded -> R.string.subscriptions__pending
    wasNeverSent -> R.string.settings__support__title_unsuccess
    isUnavailable && runsUntilPaidThrough(now) -> R.string.wallet__payment_request_status_unavailable
    runsUntilPaidThrough(now) -> R.string.subscriptions__active
    else -> R.string.subscriptions__expired
}

@StringRes
internal fun PaykitSubscription.timingTitleRes(now: Instant): Int = when {
    isActive(now) && endsAt == null -> R.string.subscriptions__renews
    runsUntilPaidThrough(now) -> R.string.subscriptions__expires
    else -> R.string.subscriptions__expired
}

@Composable
private fun PaykitSubscription.renewalText(now: Instant): String {
    val date = if (isActive(now)) {
        endsAt ?: nextPeriodAfter(now)?.startsAt
    } else {
        expiryDate()
    }
    return date?.formatShortDate() ?: stringResource(R.string.subscriptions__ongoing)
}

@Composable
private fun rememberSubscriptionNow(subscriptions: ImmutableList<PaykitSubscription>): Instant {
    var now by remember(subscriptions) { mutableStateOf(Clock.System.now()) }
    LaunchedEffect(subscriptions, now) {
        val nextTransition = nextSubscriptionTransition(subscriptions, now)
            ?: return@LaunchedEffect
        delay(nextTransition - now)
        now = Clock.System.now()
    }
    return now
}

internal fun nextSubscriptionTransition(subscriptions: List<PaykitSubscription>, now: Instant): Instant? {
    val activeSubscriptions = subscriptions.filter { it.isActive(now) }
    val dates = subscriptions.flatMap {
        listOf(it.startsAt, it.proposalExpiresAt, it.endsAt)
    }.filterNotNull().toMutableList()
    dates += activeSubscriptions.mapNotNull { it.nextPeriodAfter(now)?.startsAt }
    dates += subscriptions.filter { it.isProposalVisible(now) }.mapNotNull { it.periodAt(now)?.endsAt }
    dates += subscriptions.mapNotNull { it.canceledPaidThrough() }
    return dates.filter { it > now }.minOrNull()
}

private fun Instant.formatShortDate(): String = dateTimeFormatterOf("MMMM d")
    .format(java.time.Instant.ofEpochMilli(toEpochMilliseconds()))

internal val PaykitSubscription.displaySats: Long
    get() = amount.atomic.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()

internal fun subscriptionMonthlyCostSats(
    amounts: List<PaykitAmount>,
    rate: PaykitExchangeRate?,
    now: Long = nowMillis(),
): Long? {
    var total = 0L
    for (amount in amounts) {
        val sats = when {
            amount.atomic == 0UL -> 0L
            amount.asset == PaykitAsset.BTC -> amount.atomic.takeIf { it <= Long.MAX_VALUE.toULong() }?.toLong()
            else -> usdtDisplaySats(amount.value, rate, now)
        } ?: return null
        if (sats > Long.MAX_VALUE - total) return null
        total += sats
    }
    return total
}

internal fun subscriptionMonthlyCosts(
    subscriptions: List<PaykitSubscription>,
    now: Instant,
): List<PaykitAmount> {
    val active = subscriptions.filter { it.isPayer && !it.isUnavailable && it.runsUntilPaidThrough(now) }
    val assets = active.map { it.amount.asset }.distinct().ifEmpty { listOf(PaykitAsset.BTC) }
    return assets.sortedBy { it.code }.map { asset ->
        val total = active.filter { it.amount.asset == asset }.fold(BigDecimal.ZERO) { total, subscription ->
            val annualPeriods = when (subscription.recurrence.unit) {
                RecurrenceUnit.MINUTE -> 525_600L
                RecurrenceUnit.HOUR -> 8_760L
                RecurrenceUnit.DAY -> 365L
                RecurrenceUnit.WEEK -> 52L
                RecurrenceUnit.MONTH -> 12L
                RecurrenceUnit.YEAR -> 1L
            }
            val denominator = BigDecimal(subscription.recurrence.every.toString()).multiply(BigDecimal.valueOf(12))
            val monthlyCost = BigDecimal(subscription.amount.atomic.toString())
                .multiply(BigDecimal.valueOf(annualPeriods))
                .divide(denominator, MathContext.DECIMAL128)
                .setScale(0, RoundingMode.HALF_UP)
            total.add(monthlyCost)
        }
        PaykitAmount(asset, total.coerceAtMost(BigDecimal(ULong.MAX_VALUE.toString())).toPlainString().toULong())
    }
}
