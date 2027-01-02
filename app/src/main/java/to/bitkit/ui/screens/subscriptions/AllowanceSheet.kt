package to.bitkit.ui.screens.subscriptions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import to.bitkit.R
import to.bitkit.models.PaykitAllowanceLimits
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.ui.LocalAppViewModel
import to.bitkit.ui.components.AllowanceRoute
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.MoneyCaptionB
import to.bitkit.ui.components.PaymentAuthorizationHost
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.PubkyContactRow
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.Slider
import to.bitkit.ui.components.SwipeToConfirm
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberSubscriptionNotificationsRequest
import to.bitkit.ui.utils.withAccent
import to.bitkit.viewmodels.AppViewModel
import kotlin.time.Duration.Companion.seconds

private const val DEFAULT_PER_PAYMENT_INDEX = 1
private const val DEFAULT_MONTHLY_INDEX = 2

/** Paykit is stopped from waiting for its server before, so its own answer normally still shows in the sheet. */
internal val UNANSWERED_CLOSE = 8.seconds

@Composable
fun AllowanceSheet(
    route: AllowanceRoute,
    onClose: () -> Unit,
    viewModel: AllowancesViewModel = hiltViewModel(),
    isClosing: () -> Boolean = { false },
    requestNotifications: () -> Unit = rememberSubscriptionNotificationsRequest(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.refresh() }

    val scope = rememberCoroutineScope()
    val visibility = rememberSheetVisibility(isClosing)
    // The Allowance the contact had already takes the place of the new one.
    var earlierId by rememberSaveable(route) { mutableStateOf<String?>(null) }
    val shown = earlierId?.let { AllowanceRoute.Details(it) } ?: route
    // What the sheet is about, for a new Allowance once its contact is chosen.
    var contactKey by rememberSaveable(route) { mutableStateOf<String?>(null) }
    val subject = when (shown) {
        is AllowanceRoute.Set -> contactKey?.let { Subject.Contact(it) }
        is AllowanceRoute.Review -> Subject.Allowance(shown.entryId)
        is AllowanceRoute.Details -> Subject.Allowance(shown.entryId)
    }
    var isLeaving by remember(route) { mutableStateOf(false) }
    val leave = {
        if (!isLeaving) {
            isLeaving = true
            onClose()
        }
    }
    LaunchedEffect(viewModel, subject) {
        val contact = subject as? Subject.Contact ?: return@LaunchedEffect
        earlierId = viewModel.foundEarlier.first { it.contact == contact }.id
    }
    // One the user doesn't get to see, also as its details are missing, is shown by the next try.
    val onShown = { contact: String?, id: String? ->
        if (contact != null && id != null && visibility.isSeen) viewModel.onShown(contact, id)
    }
    val listedEarlierId = earlierId?.takeIf { id -> uiState.isLoaded && uiState.allowances.any { it.id == id } }
    LaunchedEffect(viewModel, listedEarlierId) {
        // It stays open, so one that came under the PIN screen or in the background is seen after that.
        visibility.awaitSeen()
        onShown(contactKey, listedEarlierId)
    }
    LaunchedEffect(viewModel, shown, subject) {
        // Only what this sheet is for: an acceptance can still end late, over the details of the same Allowance.
        val actions = when (shown) {
            is AllowanceRoute.Set -> setOf(Action.PROPOSE)
            is AllowanceRoute.Review -> setOf(Action.ACCEPT, Action.DECLINE)
            is AllowanceRoute.Details -> setOf(Action.END)
        }
        val done = viewModel.wentThrough.first { it.subject == subject && it.action in actions }
        onShown(contactKey, done.newId)
        leave()
    }
    // Also one from a sheet closed before this one.
    val action = subject?.let { uiState.underWay[it] }
    val isWorking = action != null || isLeaving
    CloseUnanswered(
        // A new one is in no list yet that would show it.
        awaited = subject?.takeIf { shown !is AllowanceRoute.Set && action != null },
        isUnderWay = viewModel::isUnderWay,
        onClose = {
            if (!isClosing()) viewModel.tellUnconfirmed(it)
            leave()
        },
        after = UNANSWERED_CLOSE,
    )

    // A new one needs none of those there are, so it keeps what the user entered while the wallet opens again.
    if (!uiState.isLoaded && shown !is AllowanceRoute.Set) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .sheetHeight()
                .gradientBackground(startColor = Colors.Gray6, endColor = Colors.Black)
        )
        return
    }

    // A cancelled check or a failed end resets the swiped End control, which otherwise stays at its confirmed end.
    var authorizationCancels by remember { mutableIntStateOf(0) }
    val onAuthorizationCancel: () -> Unit = {
        viewModel.onAuthorizationCancelled()
        authorizationCancels++
    }
    PaymentAuthorizationHost(
        useBiometrics = uiState.authorization?.useBiometrics,
        pinDescriptionRes = R.string.security__pin_allowance,
        onCancel = onAuthorizationCancel,
        onVerify = viewModel::onAuthorized,
        modifier = Modifier.sheetHeight()
    ) {
        when (shown) {
            is AllowanceRoute.Set -> {
                LaunchedEffect(viewModel) { viewModel.loadContactsIfNeeded() }
                AllowanceSetFlow(
                    contacts = uiState.contacts,
                    contactsStatus = uiState.contactsStatus,
                    contactKey = contactKey,
                    isWorking = isWorking,
                    onContactChange = { contactKey = it },
                    onSave = { contact, perPaymentUsd, monthlyUsd ->
                        // None is set beside another one for the same contact that the user didn't see.
                        viewModel.propose(contact, perPaymentUsd, monthlyUsd, seen = shown.listed)
                    },
                )
            }

            is AllowanceRoute.Review -> {
                val allowance = uiState.allowances.firstOrNull { it.id == shown.entryId }
                // One withdrawn or answered elsewhere leaves nothing to answer; the user's own answer closes the sheet.
                if (allowance == null || !allowance.isAnswerable && !isWorking) {
                    AllowanceUnavailableContent(onClose = onClose, modifier = Modifier.sheetHeight())
                } else {
                    AllowanceReviewContent(
                        allowance = allowance,
                        answer = action,
                        isWorking = isWorking,
                        onClickDecline = { viewModel.decline(allowance.id) },
                        onClickAccept = {
                            requestNotifications()
                            viewModel.accept(allowance.id)
                        },
                        modifier = Modifier.sheetHeight()
                    )
                }
            }

            is AllowanceRoute.Details -> {
                val allowance = uiState.allowances.firstOrNull { it.id == shown.entryId }
                if (allowance == null) {
                    AllowanceUnavailableContent(onClose = onClose, modifier = Modifier.sheetHeight())
                } else {
                    key(authorizationCancels, uiState.failures) {
                        AllowanceDetailContent(
                            allowance = allowance,
                            isWorking = isWorking,
                            onEnd = { viewModel.end(allowance.id) { isShown(scope, isLeaving, isClosing()) } },
                            modifier = Modifier.sheetHeight()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberSheetVisibility(isClosing: () -> Boolean): SheetVisibility {
    val app = LocalAppViewModel.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentIsClosing by rememberUpdatedState(isClosing)
    return remember(app, lifecycle) { SheetVisibility(app, lifecycle) { currentIsClosing() } }
}

/** Whether the user sees the sheet: not while it slides out, under the PIN screen or in the background. */
private class SheetVisibility(
    private val app: AppViewModel?,
    private val lifecycle: Lifecycle,
    private val isClosing: () -> Boolean,
) {
    // For the moment it is asked at, as nothing is drawn anew in the background.
    val isSeen: Boolean
        get() = !isClosing() && app?.isAuthenticated?.value != false &&
            lifecycle.currentState == Lifecycle.State.RESUMED

    suspend fun awaitSeen() {
        val isUnlocked = app?.isAuthenticated ?: flowOf(true)
        combine(isUnlocked, lifecycle.currentStateFlow, snapshotFlow(isClosing)) { _, _, _ -> isSeen }.first { it }
    }
}

@Composable
private fun AllowanceSetFlow(
    contacts: ImmutableList<PubkyProfile>,
    contactsStatus: PaykitPaymentRequestTargetsStatus,
    contactKey: String?,
    isWorking: Boolean,
    onContactChange: (String?) -> Unit,
    onSave: (contact: PubkyProfile, perPaymentUsd: Int, monthlyUsd: Int) -> Unit,
) {
    val contact = contacts.firstOrNull { it.publicKey == contactKey }

    if (contact == null) {
        AllowanceContactContent(
            contacts = contacts,
            status = contactsStatus,
            onClickContact = { onContactChange(it.publicKey) },
            modifier = Modifier.sheetHeight()
        )
    } else {
        // System Back returns to the contact choice, as the top bar's back does. What is being saved goes on.
        val onBack = { onContactChange(null) }
        BackHandler(onBack = onBack)
        SetAllowanceContent(
            contact = contact,
            isWorking = isWorking,
            onBack = onBack,
            onClickSave = { perPaymentUsd, monthlyUsd -> onSave(contact, perPaymentUsd, monthlyUsd) },
            modifier = Modifier.sheetHeight()
        )
    }
}

@Composable
private fun AllowanceContactContent(
    contacts: ImmutableList<PubkyProfile>,
    status: PaykitPaymentRequestTargetsStatus,
    onClickContact: (PubkyProfile) -> Unit,
    modifier: Modifier = Modifier,
) {
    AllowanceSheetColumn(modifier = modifier) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__allowance_choose_contact))
        if (contacts.isEmpty() && status == PaykitPaymentRequestTargetsStatus.Loading) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                GradientCircularProgressIndicator(
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("AllowanceContactsLoading")
                )
            }
        } else if (contacts.isEmpty()) {
            VerticalSpacer(16.dp)
            BodyM(
                text = stringResource(
                    if (status == PaykitPaymentRequestTargetsStatus.Failed) {
                        R.string.wallet__payment_request_recipient_failed
                    } else {
                        R.string.subscriptions__allowance_no_contacts
                    }
                ),
                color = Colors.White64,
            )
            FillHeight()
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(contacts, key = { it.publicKey }) { contact ->
                    PubkyContactRow(
                        profile = contact,
                        onClick = { onClickContact(contact) },
                        modifier = Modifier.testTag("AllowanceContact-${contact.name}")
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun SetAllowanceContent(
    contact: PubkyProfile,
    isWorking: Boolean,
    onBack: () -> Unit,
    onClickSave: (perPaymentUsd: Int, monthlyUsd: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val perPaymentStops = remember { PaykitAllowanceLimits.PER_PAYMENT_STOPS_USD.toImmutableList() }
    val monthlyStops = remember { PaykitAllowanceLimits.MONTHLY_STOPS_USD.toImmutableList() }
    var perPaymentUsd by rememberSaveable { mutableIntStateOf(perPaymentStops[DEFAULT_PER_PAYMENT_INDEX]) }
    var monthlyUsd by rememberSaveable { mutableIntStateOf(monthlyStops[DEFAULT_MONTHLY_INDEX]) }

    AllowanceSheetColumn(modifier = modifier.testTag("SetAllowance")) {
        SheetTopBar(
            titleText = stringResource(R.string.subscriptions__allowance_set_title),
            onBack = onBack,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            AllowanceCounterpartyCard(counterparty = contact)
            VerticalSpacer(16.dp)
            BodyM(
                text = stringResource(R.string.subscriptions__allowance_set_explanation)
                    .replace("{name}", contact.name),
                color = Colors.White64,
            )
            VerticalSpacer(16.dp)
            AllowanceLimitSlider(
                title = stringResource(R.string.subscriptions__allowance_payment_limit),
                value = perPaymentUsd,
                stops = perPaymentStops,
                onValueChange = { perPaymentUsd = it },
                testTag = "AllowancePerPayment",
            )
            VerticalSpacer(16.dp)
            HorizontalDivider()
            AllowanceLimitSlider(
                title = stringResource(R.string.subscriptions__allowance_monthly_allowance),
                value = monthlyUsd,
                stops = monthlyStops,
                onValueChange = { monthlyUsd = it },
                testTag = "AllowanceMonthly",
            )
            VerticalSpacer(16.dp)
            HorizontalDivider()
            VerticalSpacer(16.dp)
            BodyS(
                text = stringResource(R.string.subscriptions__allowance_set_summary)
                    .replace("{perPayment}", AllowanceAmountText.short(perPaymentUsd))
                    .replace("{monthly}", AllowanceAmountText.short(monthlyUsd)),
                color = Colors.White64,
                modifier = Modifier.testTag("AllowanceSummary")
            )
            VerticalSpacer(16.dp)
        }
        PrimaryButton(
            text = stringResource(R.string.subscriptions__allowance_save),
            onClick = { onClickSave(perPaymentUsd, monthlyUsd) },
            isLoading = isWorking,
            modifier = Modifier.testTag("AllowanceSave")
        )
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun AllowanceLimitSlider(
    title: String,
    value: Int,
    stops: ImmutableList<Int>,
    onValueChange: (Int) -> Unit,
    testTag: String,
) {
    Caption13Up(
        text = title,
        color = Colors.White64,
        modifier = Modifier.padding(vertical = 16.dp)
    )
    Slider(
        value = value,
        steps = stops,
        onValueChange = onValueChange,
        formatLabel = AllowanceAmountText::short,
        activeColor = Colors.Purple,
        trackColor = Colors.Purple32,
        stopTestTag = { "${testTag}Stop-$it" },
        modifier = Modifier.testTag(testTag)
    )
}

@Composable
private fun AllowanceReviewContent(
    allowance: AllowanceUi,
    answer: Action?,
    isWorking: Boolean,
    onClickDecline: () -> Unit,
    onClickAccept: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AllowanceSheetColumn(modifier = modifier.testTag("AllowanceReview")) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__allowance_title))
        // Scrolls on a small screen or with a large font, so the buttons below always show.
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            VerticalSpacer(16.dp)
            Display(text = allowance.reviewHeadline.withAccent(accentColor = Colors.Purple))
            VerticalSpacer(16.dp)
            AllowanceCounterpartyCard(counterparty = allowance.counterparty, isCard = true)
            VerticalSpacer(24.dp)
            AllowanceLimitsGrid(allowance = allowance)
            VerticalSpacer(24.dp)
            BodyM(text = allowance.reviewExplanation, color = Colors.White64)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SecondaryButton(
                text = stringResource(R.string.subscriptions__allowance_decline),
                onClick = onClickDecline,
                isLoading = answer == Action.DECLINE,
                enabled = !isWorking,
                modifier = Modifier
                    .weight(1f)
                    .testTag("AllowanceDecline")
            )
            PrimaryButton(
                text = stringResource(R.string.subscriptions__allowance_accept),
                onClick = onClickAccept,
                isLoading = answer == Action.ACCEPT,
                enabled = !isWorking,
                modifier = Modifier
                    .weight(1f)
                    .testTag("AllowanceAccept")
            )
        }
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun AllowanceDetailContent(
    allowance: AllowanceUi,
    isWorking: Boolean,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AllowanceSheetColumn(modifier = modifier.testTag("AllowanceDetail")) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__allowance_title))
        // Scrolls on a small screen or with a large font, so the swipe below always shows.
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            AllowanceCounterpartyCard(counterparty = allowance.counterparty, isCard = true)
            VerticalSpacer(24.dp)
            AllowanceLimitsGrid(allowance = allowance)
            VerticalSpacer(24.dp)
            Caption13Up(text = stringResource(R.string.subscriptions__allowance_paid_so_far), color = Colors.White64)
            VerticalSpacer(8.dp)
            BodySSB(text = allowance.paidSoFar, modifier = Modifier.testTag("AllowancePaidSoFar"))
            VerticalSpacer(24.dp)
            BodyM(
                text = allowance.explanation,
                color = Colors.White64,
                modifier = Modifier.testTag("AllowanceDetailStatus")
            )
        }
        if (allowance.canEnd) {
            SwipeToConfirm(
                text = stringResource(
                    if (allowance.isProposal) {
                        R.string.subscriptions__allowance_swipe_withdraw
                    } else {
                        R.string.subscriptions__allowance_swipe_end
                    }
                ),
                color = Colors.Purple,
                loading = isWorking,
                onConfirm = onEnd,
            )
            VerticalSpacer(16.dp)
        }
    }
}

@Composable
private fun AllowanceUnavailableContent(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AllowanceSheetColumn(modifier = modifier) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__allowance_title))
        FillHeight()
        BodyM(text = stringResource(R.string.subscriptions__allowance_error_unavailable), color = Colors.White64)
        FillHeight()
        PrimaryButton(text = stringResource(R.string.common__close), onClick = onClose)
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun AllowanceSheetColumn(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground(startColor = Colors.Gray6, endColor = Colors.Black)
            .navigationBarsPadding()
            .padding(horizontal = 16.dp),
        content = content,
    )
}

@Composable
private fun AllowanceCounterpartyCard(
    counterparty: PubkyProfile,
    isCard: Boolean = false,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isCard) {
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Colors.Gray6)
                        .padding(16.dp)
                } else {
                    Modifier
                }
            )
            .testTag("AllowanceCounterparty")
    ) {
        PubkyContactAvatar(profile = counterparty, size = 48.dp)
        Column(
            modifier = Modifier
                .padding(start = 16.dp)
                .weight(1f)
        ) {
            Caption13Up(
                text = counterparty.truncatedPublicKey,
                color = Colors.White64,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BodyMSB(
                text = counterparty.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AllowanceLimitsGrid(allowance: AllowanceUi) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
        AllowanceLimitCell(
            title = stringResource(R.string.subscriptions__allowance_per_payment),
            upTo = allowance.perPaymentUpTo,
            sats = allowance.perPaymentSats,
            testTag = "AllowancePerPaymentValue",
            modifier = Modifier.weight(1f)
        )
        AllowanceLimitCell(
            title = stringResource(R.string.subscriptions__allowance_each_month),
            upTo = allowance.monthlyUpTo,
            sats = allowance.monthlySats,
            testTag = "AllowanceMonthlyValue",
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun AllowanceLimitCell(
    title: String,
    upTo: String,
    sats: Long?,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = modifier) {
        Caption13Up(text = title, color = Colors.White64)
        BodySSB(text = upTo, modifier = Modifier.testTag(testTag))
        sats?.let { MoneyCaptionB(sats = it, color = Colors.White64, symbol = true) }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            AllowanceContactContent(
                contacts = persistentListOf(
                    previewAllowance(name = "Leo").counterparty,
                    PubkyProfile.forDisplay(
                        publicKey = "pubkyqzx4bxnsmp6n1u3y3uyt6hbjmaqwzs5tbaxkh7wwcbzjb8sccq3o",
                        name = "Mia",
                        imageUrl = null,
                    ),
                ),
                status = PaykitPaymentRequestTargetsStatus.Loaded,
                onClickContact = {},
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview2() {
    AppThemeSurface {
        BottomSheetPreview {
            AllowanceContactContent(
                contacts = persistentListOf(),
                status = PaykitPaymentRequestTargetsStatus.Loaded,
                onClickContact = {},
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview3() {
    AppThemeSurface {
        BottomSheetPreview {
            SetAllowanceContent(
                contact = previewAllowance(name = "Leo").counterparty,
                isWorking = false,
                onBack = {},
                onClickSave = { _, _ -> },
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview4() {
    AppThemeSurface {
        BottomSheetPreview {
            AllowanceReviewContent(
                allowance = previewAllowance(name = "Ana").copy(
                    status = PaykitAllowance.Status.AWAITING_MY_ANSWER,
                    subtitle = "Waiting for your answer",
                    isAnswerable = true,
                    isProposal = true,
                ),
                answer = null,
                isWorking = false,
                onClickDecline = {},
                onClickAccept = {},
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview5() {
    AppThemeSurface {
        BottomSheetPreview {
            AllowanceDetailContent(
                allowance = previewAllowance(),
                isWorking = false,
                onEnd = {},
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview6() {
    AppThemeSurface {
        BottomSheetPreview {
            AllowanceDetailContent(
                allowance = previewAllowance().copy(
                    status = PaykitAllowance.Status.ENDED,
                    subtitle = "Ended · $2.00 paid automatically",
                    explanation = "This allowance has ended. Every request asks again.",
                    canEnd = false,
                ),
                isWorking = false,
                onEnd = {},
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview7() {
    AppThemeSurface {
        BottomSheetPreview {
            AllowanceUnavailableContent(onClose = {}, modifier = Modifier.sheetHeight())
        }
    }
}
