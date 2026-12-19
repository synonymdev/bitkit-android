package to.bitkit.ui.screens.subscriptions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.FillHeight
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
import to.bitkit.ui.screens.paymentrequests.contactFor
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

private const val DEFAULT_PER_PAYMENT_USD = 5
private const val DEFAULT_MONTHLY_USD = 100

@Composable
fun AllowanceSheet(
    route: AllowanceRoute,
    onClose: () -> Unit,
    viewModel: AllowanceSheetViewModel,
    onLockChange: (Boolean) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    LaunchedEffect(uiState.isWorking) { onLockChange(uiState.isWorking) }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect {
            when (it) {
                AllowanceSheetEffect.Close -> onClose()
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
            route = route,
            uiState = uiState,
            contacts = contacts.toImmutableList(),
            onClose = onClose,
            onPropose = viewModel::propose,
            onAccept = viewModel::accept,
            onDecline = viewModel::decline,
            onConfirm = viewModel::confirmExecutor,
            onEnd = viewModel::end,
        )
    }
}

@Composable
private fun Content(
    route: AllowanceRoute,
    uiState: AllowanceSheetUiState,
    contacts: ImmutableList<PubkyProfile>,
    onClose: () -> Unit,
    onPropose: (publicKey: String, perPaymentUsd: Int, monthlyUsd: Int) -> Unit,
    onAccept: (PaykitAllowance) -> Unit,
    onDecline: (PaykitAllowance) -> Unit,
    onConfirm: (PaykitAllowance) -> Unit,
    onEnd: (PaykitAllowance) -> Unit,
) {
    val modifier = Modifier.sheetHeight()
    when (route) {
        AllowanceRoute.Set -> SetFlow(
            contacts = contacts,
            isWorking = uiState.isWorking,
            onSave = onPropose,
            modifier = modifier,
        )

        is AllowanceRoute.Detail -> {
            val allowance = uiState.allowances.firstOrNull { it.key == route.key }
            when {
                allowance == null -> if (uiState.hasLoaded) UnavailableContent(onClose, modifier)
                allowance.status == PaykitAllowance.Status.AWAITING_MY_ANSWER -> ReviewContent(
                    allowance = allowance,
                    counterparty = contacts.contactFor(allowance.counterparty),
                    busy = uiState.busy,
                    onDecline = { onDecline(allowance) },
                    onAccept = { onAccept(allowance) },
                    modifier = modifier,
                )

                else -> DetailContent(
                    allowance = allowance,
                    counterparty = contacts.contactFor(allowance.counterparty),
                    busy = uiState.busy,
                    failures = uiState.failures,
                    onConfirm = { onConfirm(allowance) },
                    onEnd = { onEnd(allowance) },
                    modifier = modifier,
                )
            }
        }
    }
}

@Composable
private fun SetFlow(
    contacts: ImmutableList<PubkyProfile>,
    isWorking: Boolean,
    onSave: (publicKey: String, perPaymentUsd: Int, monthlyUsd: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var contactKey by rememberSaveable { mutableStateOf<String?>(null) }
    val contact = contacts.firstOrNull { it.publicKey == contactKey }?.withNameFallback()
    if (contact == null) {
        ContactContent(contacts = contacts, onContact = { contactKey = it.publicKey }, modifier = modifier)
    } else {
        // System Back returns to the contact choice, as the top bar's back does, and does nothing while saving.
        BackHandler { if (!isWorking) contactKey = null }
        SetContent(
            contact = contact,
            isWorking = isWorking,
            onBack = { contactKey = null },
            onSave = { perPayment, monthly -> onSave(contact.publicKey, perPayment, monthly) },
            modifier = modifier,
        )
    }
}

@Composable
private fun ContactContent(
    contacts: ImmutableList<PubkyProfile>,
    onContact: (PubkyProfile) -> Unit,
    modifier: Modifier = Modifier,
) {
    SheetColumn(modifier = modifier) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__allowance_choose_contact))
        if (contacts.isEmpty()) {
            VerticalSpacer(16.dp)
            BodyM(text = stringResource(R.string.subscriptions__allowance_no_contacts), color = Colors.White64)
            FillHeight()
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(contacts, key = { it.publicKey }) { contact ->
                    PubkyContactRow(
                        profile = contact,
                        onClick = { onContact(contact) },
                        modifier = Modifier.testTag("AllowanceContact-${contact.name}")
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun SetContent(
    contact: PubkyProfile,
    isWorking: Boolean,
    onBack: () -> Unit,
    onSave: (perPaymentUsd: Int, monthlyUsd: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val perPaymentStops = remember { AllowanceSheetViewModel.PER_PAYMENT_STOPS_USD.toImmutableList() }
    val monthlyStops = remember { AllowanceSheetViewModel.MONTHLY_STOPS_USD.toImmutableList() }
    var perPaymentUsd by rememberSaveable { mutableIntStateOf(DEFAULT_PER_PAYMENT_USD) }
    var monthlyUsd by rememberSaveable { mutableIntStateOf(DEFAULT_MONTHLY_USD) }

    SheetColumn(modifier = modifier.testTag("SetAllowance")) {
        SheetTopBar(
            titleText = stringResource(R.string.subscriptions__allowance_set_title),
            onBack = onBack.takeUnless { isWorking },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            CounterpartyCard(counterparty = contact)
            VerticalSpacer(16.dp)
            BodyM(
                text = stringResource(R.string.subscriptions__allowance_set_explanation)
                    .replace("{name}", contact.name),
                color = Colors.White64,
            )
            LimitSlider(
                title = stringResource(R.string.subscriptions__allowance_payment_limit),
                value = perPaymentUsd,
                stops = perPaymentStops,
                onValueChange = { perPaymentUsd = AllowanceSheetViewModel.clampPerPayment(it, monthlyUsd) },
                testTag = "AllowancePerPayment",
            )
            VerticalSpacer(16.dp)
            HorizontalDivider()
            LimitSlider(
                title = stringResource(R.string.subscriptions__allowance_monthly_allowance),
                value = monthlyUsd,
                stops = monthlyStops,
                onValueChange = {
                    monthlyUsd = it
                    perPaymentUsd = AllowanceSheetViewModel.clampPerPayment(perPaymentUsd, it)
                },
                testTag = "AllowanceMonthly",
            )
            VerticalSpacer(16.dp)
            HorizontalDivider()
            VerticalSpacer(16.dp)
            BodyM(
                text = stringResource(R.string.subscriptions__allowances_paused_history_description),
                color = Colors.White64,
            )
            VerticalSpacer(16.dp)
        }
        PrimaryButton(
            text = stringResource(R.string.subscriptions__allowance_save),
            onClick = { onSave(perPaymentUsd, monthlyUsd) },
            isLoading = isWorking,
            modifier = Modifier.testTag("AllowanceSave")
        )
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun LimitSlider(
    title: String,
    value: Int,
    stops: ImmutableList<Int>,
    onValueChange: (Int) -> Unit,
    testTag: String,
) {
    Caption13Up(text = title, color = Colors.White64, modifier = Modifier.padding(vertical = 16.dp))
    Slider(
        value = value,
        steps = stops,
        onValueChange = onValueChange,
        activeColor = Colors.Purple,
        trackColor = Colors.Purple32,
        stopTestTag = { "${testTag}Stop-$it" },
        modifier = Modifier.testTag(testTag)
    )
}

@Composable
private fun ReviewContent(
    allowance: PaykitAllowance,
    counterparty: PubkyProfile,
    busy: AllowanceAction?,
    onDecline: () -> Unit,
    onAccept: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SheetColumn(modifier = modifier.testTag("AllowanceReview")) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__allowance_title))
        // Scrolls on a small screen or a large font, so the actions below always show.
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            CounterpartyCard(counterparty = counterparty, isCard = true)
            VerticalSpacer(24.dp)
            allowance.limits?.let { LimitsGrid(it) }
            VerticalSpacer(24.dp)
            BodyM(
                text = stringResource(
                    if (allowance.hasBitkitTerms) {
                        R.string.subscriptions__allowances_paused_history_description
                    } else {
                        R.string.subscriptions__allowance_unsupported_terms
                    }
                ),
                color = Colors.White64,
                modifier = Modifier.testTag("AllowanceReviewExplanation")
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SecondaryButton(
                text = stringResource(R.string.subscriptions__allowance_decline),
                onClick = onDecline,
                enabled = busy == null,
                isLoading = busy == AllowanceAction.DECLINE,
                modifier = Modifier
                    .weight(1f)
                    .testTag("AllowanceDecline")
            )
            // Terms Bitkit can't show truly are never accepted.
            if (allowance.hasBitkitTerms) {
                PrimaryButton(
                    text = stringResource(R.string.subscriptions__allowance_accept),
                    onClick = onAccept,
                    enabled = busy == null || busy == AllowanceAction.ACCEPT,
                    isLoading = busy == AllowanceAction.ACCEPT,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("AllowanceAccept")
                )
            }
        }
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun DetailContent(
    allowance: PaykitAllowance,
    counterparty: PubkyProfile,
    busy: AllowanceAction?,
    failures: Int,
    onConfirm: () -> Unit,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SheetColumn(modifier = modifier.testTag("AllowanceDetail")) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__allowance_title))
        val needsConfirmation = allowance.needsConfirmation && allowance.status == PaykitAllowance.Status.ACTIVE
        // Scrolls on a small screen or a large font, so the actions below always show.
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            CounterpartyCard(counterparty = counterparty, isCard = true)
            VerticalSpacer(24.dp)
            allowance.limits?.let { LimitsGrid(it) }
            VerticalSpacer(24.dp)
            Caption13Up(text = stringResource(R.string.subscriptions__allowance_paid_so_far), color = Colors.White64)
            VerticalSpacer(8.dp)
            // Usage needs the payer's full payment history, which Bitkit can't give yet.
            BodySSB(
                text = stringResource(R.string.subscriptions__allowance_usage_unknown),
                modifier = Modifier.testTag("AllowancePaidSoFar")
            )
            VerticalSpacer(24.dp)
            BodyM(
                text = stringResource(
                    if (needsConfirmation && !allowance.hasBitkitTerms) {
                        R.string.subscriptions__allowance_unsupported_terms
                    } else {
                        allowance.statusRes()
                    }
                ),
                color = Colors.White64,
                modifier = Modifier.testTag("AllowanceDetailStatus")
            )
        }
        // As with accepting, terms Bitkit can't show truly are never confirmed.
        if (needsConfirmation && allowance.hasBitkitTerms) {
            PrimaryButton(
                text = stringResource(R.string.subscriptions__allowances_paused_resume),
                onClick = onConfirm,
                enabled = busy == null || busy == AllowanceAction.CONFIRM,
                isLoading = busy == AllowanceAction.CONFIRM,
                modifier = Modifier.testTag("AllowanceConfirm")
            )
            VerticalSpacer(16.dp)
        }
        // Ending never waits on a confirmation, so a payer can always stop an Allowance.
        if (allowance.canEnd) {
            // A failure starts the swipe over, however fast it came.
            key(failures) {
                SwipeToConfirm(
                    text = stringResource(
                        if (allowance.status == PaykitAllowance.Status.AWAITING_ANSWER) {
                            R.string.subscriptions__allowance_swipe_withdraw
                        } else {
                            R.string.subscriptions__allowance_swipe_end
                        }
                    ),
                    color = Colors.Purple,
                    loading = busy == AllowanceAction.END,
                    enabled = busy == null || busy == AllowanceAction.END,
                    onConfirm = onEnd,
                    modifier = Modifier.testTag("AllowanceEnd")
                )
            }
            VerticalSpacer(16.dp)
        }
    }
}

@Composable
private fun UnavailableContent(onClose: () -> Unit, modifier: Modifier = Modifier) {
    SheetColumn(modifier = modifier) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__allowance_title))
        FillHeight()
        BodyM(text = stringResource(R.string.subscriptions__allowance_error_unavailable), color = Colors.White64)
        FillHeight()
        PrimaryButton(text = stringResource(R.string.common__close), onClick = onClose)
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun SheetColumn(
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
private fun CounterpartyCard(counterparty: PubkyProfile, isCard: Boolean = false) {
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
            BodyMSB(text = counterparty.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun LimitsGrid(limits: PaykitAllowance.Limits) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
        LimitCell(
            title = stringResource(R.string.subscriptions__allowance_per_payment),
            sats = limits.perPaymentSats,
            testTag = "AllowancePerPaymentValue",
            modifier = Modifier.weight(1f)
        )
        LimitCell(
            title = stringResource(R.string.subscriptions__allowance_each_month),
            sats = limits.monthlySats,
            testTag = "AllowanceMonthlyValue",
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun LimitCell(title: String, sats: ULong, testTag: String, modifier: Modifier = Modifier) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = modifier.testTag(testTag)) {
        Caption13Up(text = title, color = Colors.White64)
        MoneyCaptionB(sats = sats.toLong(), color = Colors.White, symbol = true)
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            ContactContent(contacts = persistentListOf(), onContact = {}, modifier = Modifier.sheetHeight())
        }
    }
}
