@file:Suppress("MatchingDeclarationName")

package to.bitkit.ui.screens.paymentrequests

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import to.bitkit.R
import to.bitkit.ext.getClipboardText
import to.bitkit.ext.nowMillis
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAmountConversion
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitPaymentRequestDraft
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.paykitRate
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.ui.LocalCurrencies
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.CaptionB
import to.bitkit.ui.components.DefaultSheetContainerColor
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.NumberPad
import to.bitkit.ui.components.NumberPadActionButton
import to.bitkit.ui.components.NumberPadAmountText
import to.bitkit.ui.components.NumberPadTextField
import to.bitkit.ui.components.NumberPadType
import to.bitkit.ui.components.PaykitAcceptedMethods
import to.bitkit.ui.components.PaykitAmountCell
import to.bitkit.ui.components.PaykitAmountDisplay
import to.bitkit.ui.components.PaykitPaymentOption
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.PubkyContactRow
import to.bitkit.ui.components.SHEET_INTRO_IMAGE_WIDTH_FRACTION
import to.bitkit.ui.components.TextInput
import to.bitkit.ui.components.UnitButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.NumberPadInputHandler
import to.bitkit.ui.utils.withAccent
import to.bitkit.viewmodels.AmountInputViewModel
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** The longest dollar amount the number pad takes. */
private const val MAX_USD_INPUT_LENGTH = 18

enum class PaymentRequestExpiration(val duration: Duration) {
    Hour(1.hours),
    Day(1.days),
    Week(7.days),
    Month(30.days);

    companion object {
        fun from(expiration: Instant, now: Instant): PaymentRequestExpiration {
            if (expiration <= now) return Week
            return entries.minBy {
                abs(((now + it.duration) - expiration).inWholeMilliseconds)
            }
        }
    }
}

@Composable
fun PaymentRequestAmountScreen(
    viewModel: CreatePaymentRequestViewModel,
    amountInputViewModel: AmountInputViewModel,
    onBack: () -> Unit,
    onContinue: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    PaymentRequestAmountContent(
        amountInputViewModel = amountInputViewModel,
        initialDraft = PaykitPaymentRequestDraft(
            amount = uiState.amount,
            note = uiState.note,
            expiresAt = Clock.System.now() + uiState.expiration.duration,
        ),
        contact = uiState.payer?.let { contacts.contactFor(it) },
        onBack = onBack,
        onContinue = {
            viewModel.setAmount(it.amount)
            onContinue()
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PaymentRequestAmountContent(
    amountInputViewModel: AmountInputViewModel,
    initialDraft: PaykitPaymentRequestDraft,
    contact: PubkyProfile?,
    onBack: () -> Unit,
    onContinue: (PaykitPaymentRequestDraft) -> Unit,
    modifier: Modifier = Modifier,
    allowedAssets: ImmutableList<PaykitAsset> = persistentListOf(PaykitAsset.BTC, PaykitAsset.USD),
    conversion: PaykitAmountConversion = remember { PaykitAmountConversion() },
) {
    val initialAmount = initialDraft.amount
    val currencies = LocalCurrencies.current
    val amountState by amountInputViewModel.uiState.collectAsStateWithLifecycle()

    var asset by rememberSaveable(initialAmount.asset) { mutableStateOf(initialAmount.asset) }
    var dollars by rememberSaveable(initialAmount) {
        mutableStateOf(
            if (initialAmount.asset != PaykitAsset.BTC && initialAmount.atomic != 0uL) initialAmount.inputValue else ""
        )
    }
    var conversionError by rememberSaveable { mutableStateOf(false) }
    var isNumberPadFocused by remember { mutableStateOf(false) }
    val defaultBringIntoView = LocalBringIntoViewSpec.current
    val bringIntoView = remember(defaultBringIntoView) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
                if (isNumberPadFocused) {
                    0f
                } else {
                    defaultBringIntoView.calculateScrollDistance(offset, size, containerSize)
                }
        }
    }
    val entered = if (asset == PaykitAsset.BTC) {
        PaykitAmount(asset, amountState.sats.toULong())
    } else {
        runCatching { PaykitAmount.parseInput(asset, dollars) }.getOrNull()
    }
    // Applied once per amount handed in, so a recreation keeps what the user typed since.
    val initialKey = "${initialAmount.asset}:${initialAmount.atomic}"
    var appliedInitialKey by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(initialKey) {
        if (appliedInitialKey == initialKey) return@LaunchedEffect
        appliedInitialKey = initialKey
        // A screen shown again restores what it had when it was left, which may be an earlier amount.
        asset = initialAmount.asset
        dollars = if (asset != PaykitAsset.BTC && initialAmount.atomic != 0uL) initialAmount.inputValue else ""
        if (initialAmount.asset == PaykitAsset.BTC) {
            val sats = initialAmount.atomic.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
            amountInputViewModel.setSats(sats, currencies)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .testTag("PaymentRequestAmount")
    ) {
        SheetTopBar(
            titleText = stringResource(R.string.wallet__payment_request_amount),
            onBack = onBack,
            action = contact?.let {
                {
                    PubkyContactAvatar(
                        profile = it,
                        size = 32.dp,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                }
            },
        )
        CompositionLocalProvider(LocalBringIntoViewSpec provides bringIntoView) {
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                val maxHeight = this.maxHeight
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight)
                        .padding(horizontal = 16.dp)
                ) {
                    VerticalSpacer(16.dp)
                    DenominationLayout(asset, Alignment.Bottom) { displayAsset ->
                        if (displayAsset == PaykitAsset.BTC) {
                            NumberPadTextField(
                                viewModel = amountInputViewModel,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("PaymentRequestAmountField")
                            )
                        } else {
                            NumberPadAmountText(
                                value = dollars.ifEmpty { "0" },
                                symbol = "$",
                                modifier = Modifier.testTag("PaymentRequestAmountField")
                            )
                        }
                    }
                    FillHeight(min = 12.dp)
                    DenominationLayout(asset, Alignment.Top) { displayAsset ->
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("PaymentRequestAmountActions"),
                        ) {
                            if (allowedAssets.size > 1) {
                                DenominationToggle(
                                    asset = asset,
                                    amount = entered,
                                    allowedAssets = allowedAssets,
                                    conversion = conversion,
                                    onConvert = {
                                        asset = it.asset
                                        if (it.asset == PaykitAsset.BTC) {
                                            val sats = it.atomic.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()
                                            amountInputViewModel.setSats(sats, currencies)
                                        } else {
                                            dollars = if (it.atomic == 0uL) "" else it.inputValue
                                        }
                                        conversionError = false
                                    },
                                    onUnavailable = { conversionError = true },
                                )
                            }
                            if (displayAsset == PaykitAsset.BTC) {
                                UnitButton(
                                    onClick = { amountInputViewModel.switchUnit(currencies) },
                                    color = Colors.Brand,
                                    modifier = Modifier.testTag("PaymentRequestAmountUnit")
                                )
                            }
                        }
                    }
                    if (conversionError) {
                        BodyS(
                            text = stringResource(R.string.wallet__payment_request_rate_unavailable),
                            color = Colors.White64,
                        )
                    }
                    HorizontalDivider(
                        color = Colors.White10,
                        modifier = Modifier
                            .padding(top = 12.dp)
                            .testTag("PaymentRequestAmountDivider"),
                    )
                    val padModifier = Modifier
                        .onFocusChanged { isNumberPadFocused = it.isFocused }
                        .testTag("PaymentRequestNumberPad")
                    if (asset == PaykitAsset.BTC) {
                        NumberPad(
                            viewModel = amountInputViewModel,
                            currencies = currencies,
                            availableHeight = maxHeight,
                            modifier = padModifier
                        )
                    } else {
                        NumberPad(
                            onPress = {
                                dollars = NumberPadInputHandler.handleInput(
                                    it,
                                    dollars,
                                    MAX_USD_INPUT_LENGTH,
                                    PaykitAsset.USD.decimals,
                                )
                            },
                            type = NumberPadType.DECIMAL,
                            availableHeight = maxHeight,
                            modifier = padModifier
                        )
                    }
                    PrimaryButton(
                        text = stringResource(R.string.common__continue),
                        enabled = (entered?.atomic ?: 0uL) > 0uL,
                        onClick = { entered?.let { onContinue(initialDraft.copy(amount = it)) } },
                        modifier = Modifier.testTag("PaymentRequestAmountContinue"),
                    )
                    VerticalSpacer(16.dp)
                }
            }
        }
    }
}

@Composable
private fun DenominationLayout(
    asset: PaykitAsset,
    verticalAlignment: Alignment.Vertical,
    content: @Composable (PaykitAsset) -> Unit,
) {
    Layout(content = {
        Box(modifier = if (asset == PaykitAsset.BTC) Modifier else Modifier.clearAndSetSemantics {}) {
            content(PaykitAsset.BTC)
        }
        Box(modifier = if (asset != PaykitAsset.BTC) Modifier else Modifier.clearAndSetSemantics {}) {
            content(PaykitAsset.USD)
        }
    }) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minHeight = 0)) }
        val height = placeables.maxOf { it.height }
        val visible = placeables[if (asset == PaykitAsset.BTC) 0 else 1]
        layout(placeables.maxOf { it.width }, height) {
            visible.placeRelative(0, verticalAlignment.align(visible.height, height))
        }
    }
}

@Composable
private fun DenominationToggle(
    asset: PaykitAsset,
    amount: PaykitAmount?,
    onConvert: (PaykitAmount) -> Unit,
    onUnavailable: () -> Unit,
    allowedAssets: ImmutableList<PaykitAsset>,
    conversion: PaykitAmountConversion,
) {
    val currencies = LocalCurrencies.current
    val nextAsset = allowedAssets.firstOrNull { it != asset }
    NumberPadActionButton(
        text = asset.code.uppercase(),
        icon = if (nextAsset != null) R.drawable.ic_transfer else null,
        color = Colors.Brand,
        clickable = nextAsset != null,
        debounce = Duration.ZERO,
        onClick = {
            if (nextAsset == null) return@NumberPadActionButton
            runCatching { conversion.convert(amount, nextAsset, currencies.paykitRate, nowMillis()) }
                .onSuccess(onConvert)
                .onFailure { onUnavailable() }
        },
        modifier = Modifier.testTag("PaymentRequestDenominationToggle")
    )
}

@Composable
fun PaymentRequestDetailsScreen(
    viewModel: CreatePaymentRequestViewModel,
    onBack: () -> Unit,
    onEditAmount: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    // The system's Back leaves a request being sent just as the button does.
    BackHandler(enabled = uiState.isSending, onBack = onBack)
    PaymentRequestDetailsContent(
        uiState = uiState,
        contact = contacts.contactFor(uiState.payer.orEmpty()),
        onBack = onBack,
        onEditAmount = onEditAmount,
        onNoteChange = viewModel::setNote,
        onExpirationChange = viewModel::setExpiration,
        onToggleMethod = viewModel::toggleMethod,
        onSend = viewModel::send,
    )
}

@Composable
internal fun PaymentRequestDetailsContent(
    uiState: CreatePaymentRequestUiState,
    contact: PubkyProfile,
    onBack: () -> Unit,
    onEditAmount: () -> Unit,
    onNoteChange: (String) -> Unit,
    onExpirationChange: (PaymentRequestExpiration) -> Unit,
    onToggleMethod: (PaykitPaymentOption) -> Unit,
    onSend: (ImmutableList<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Read once as this is composed: Send hands over what is shown, not what the state holds at the tap.
    val shownMethods = uiState.selectedMethods
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(DefaultSheetContainerColor)
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp)
            .testTag("PaymentRequestDetails")
    ) {
        SheetTopBar(
            titleText = stringResource(R.string.wallet__payment_request),
            onBack = onBack,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            VerticalSpacer(8.dp)
            Caption13Up(text = stringResource(R.string.wallet__payment_request_amount), color = Colors.White64)
            VerticalSpacer(16.dp)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .clickableAlpha(enabled = !uiState.isSending, onClick = onEditAmount)
                    .testTag("PaymentRequestEditAmount")
            ) {
                PaykitAmountDisplay(
                    amount = uiState.amount,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .width(IntrinsicSize.Max)
                )
                Icon(
                    painter = painterResource(R.drawable.ic_pencil_simple),
                    contentDescription = stringResource(R.string.common__edit),
                    tint = Colors.White,
                    modifier = Modifier.size(24.dp)
                )
            }
            VerticalSpacer(32.dp)
            Caption13Up(
                text = stringResource(R.string.wallet__payment_request_note),
                color = Colors.White64,
                style = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
            )
            VerticalSpacer(8.dp)
            TextInput(
                value = uiState.note,
                onValueChange = onNoteChange,
                placeholder = stringResource(R.string.wallet__payment_request_note_placeholder),
                maxLines = 2,
                enabled = !uiState.isSending,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("PaymentRequestNote"),
            )
            VerticalSpacer(32.dp)
            Caption13Up(text = stringResource(R.string.wallet__payment_request_recipient), color = Colors.White64)
            VerticalSpacer(8.dp)
            RecipientCard(contact = contact, amount = uiState.amount, subtitle = uiState.note)
            VerticalSpacer(32.dp)
            Caption13Up(text = stringResource(R.string.wallet__payment_request_expires), color = Colors.White64)
            VerticalSpacer(8.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                PaymentRequestExpiration.entries.forEach { option ->
                    val isSelected = option == uiState.expiration
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .weight(1f)
                            .clickableAlpha(enabled = !uiState.isSending) { onExpirationChange(option) }
                            .semantics { selected = isSelected }
                            .testTag("PaymentRequestExpiry${option.name}"),
                    ) {
                        VerticalSpacer(8.dp)
                        CaptionB(
                            text = option.title(),
                            color = if (isSelected) Colors.White else Colors.White50,
                            letterSpacing = 0.sp,
                        )
                        VerticalSpacer(8.dp)
                        HorizontalDivider(
                            thickness = 2.dp,
                            color = if (isSelected) Colors.White else Colors.White50,
                        )
                    }
                }
            }
            if (uiState.availableMethods.isNotEmpty()) {
                VerticalSpacer(32.dp)
                PaykitAcceptedMethods(
                    title = stringResource(R.string.wallet__payment_request_accepted_methods),
                    availableMethods = uiState.availableMethods,
                    selectedMethods = shownMethods,
                    testTagPrefix = "PaymentRequest",
                    onClickMethod = onToggleMethod,
                )
            }
            VerticalSpacer(32.dp)
        }
        PrimaryButton(
            text = stringResource(R.string.wallet__payment_request_send_request),
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            enabled = !uiState.isSending && uiState.canSend,
            isLoading = uiState.isSending,
            onClick = { onSend(shownMethods) },
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_paper_plane_tilt),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
            modifier = Modifier.testTag("PaymentRequestSend"),
        )
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun RecipientCard(
    contact: PubkyProfile,
    amount: PaykitAmount,
    subtitle: String,
    modifier: Modifier = Modifier,
    status: String? = null,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .background(Colors.Gray6, RoundedCornerShape(16.dp))
            .padding(16.dp),
    ) {
        PubkyContactAvatar(profile = contact, size = 40.dp)
        Column(
            modifier = Modifier
                .padding(start = 16.dp)
                .weight(1f)
        ) {
            BodyMSB(text = contact.name, maxLines = 1, letterSpacing = 0.sp)
            CaptionB(
                text = subtitle.ifBlank { stringResource(R.string.wallet__payment_request) },
                color = Colors.White64,
                maxLines = 1,
                letterSpacing = 0.sp,
            )
        }
        PaykitAmountCell(amount = amount, status = status)
    }
}

@Composable
fun PaymentRequestRecipientScreen(
    viewModel: CreatePaymentRequestViewModel,
    onBack: () -> Unit,
    onSelect: () -> Unit,
) {
    val context = LocalContext.current
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val targets by viewModel.targets.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.loadContactsIfNeeded() }
    PaymentRequestRecipientContent(
        targets = targets.targets.toImmutableList(),
        targetsStatus = targets.status,
        contacts = contacts.toImmutableList(),
        onBack = onBack,
        onPaste = { context.getClipboardText()?.trim().orEmpty() },
        onSelected = {
            viewModel.selectRecipient(it.publicKey)
            onSelect()
        },
    )
}

@Composable
internal fun PaymentRequestRecipientContent(
    targets: ImmutableList<PaykitPaymentRequestTarget>,
    targetsStatus: PaykitPaymentRequestTargetsStatus,
    contacts: ImmutableList<PubkyProfile>,
    onBack: () -> Unit,
    onPaste: () -> String,
    onSelected: (PaykitPaymentRequestTarget) -> Unit,
    modifier: Modifier = Modifier,
    @StringRes titleRes: Int = R.string.wallet__payment_request_choose_recipient,
    selectedTarget: PaykitPaymentRequestTarget? = null,
    testTagPrefix: String = "PaymentRequest",
    action: (@Composable () -> Unit)? = null,
    footer: @Composable () -> Unit = {},
) {
    var query by rememberSaveable { mutableStateOf("") }

    val recipients = remember(targets, contacts, query) {
        targets.mapNotNull { target ->
            contacts.firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, target.publicKey) }
                ?.let { target to it }
        }.filter { (target, contact) ->
            query.isBlank() ||
                target.publicKey.contains(query.trim(), ignoreCase = true) ||
                contact.name.contains(query.trim(), ignoreCase = true)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp)
            .testTag("${testTagPrefix}Recipient")
    ) {
        SheetTopBar(
            titleText = stringResource(titleRes),
            action = action,
            onBack = onBack,
        )
        Caption13Up(text = stringResource(R.string.wallet__payment_request_recipient), color = Colors.White64)
        VerticalSpacer(8.dp)
        TextInput(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.wallet__payment_request_enter_pubky),
            singleLine = true,
            trailingIcon = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .clickableAlpha {
                            query = PubkyPublicKeyFormat.bounded(onPaste())
                        }
                        .padding(horizontal = 24.dp)
                        .testTag("${testTagPrefix}RecipientPaste")
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_clipboard_text),
                        contentDescription = null,
                        tint = Colors.White,
                        modifier = Modifier.size(16.dp),
                    )
                    CaptionB(text = stringResource(R.string.wallet__payment_request_paste))
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag("${testTagPrefix}RecipientSearch")
        )
        VerticalSpacer(32.dp)
        Caption13Up(text = stringResource(R.string.contacts__contacts_header), color = Colors.White64)
        VerticalSpacer(16.dp)
        HorizontalDivider(color = Colors.White10)
        LazyColumn(modifier = Modifier.weight(1f)) {
            val emptyState = recipientEmptyState(
                hasRecipients = recipients.isNotEmpty(),
                hasEligibleTargets = targets.isNotEmpty(),
                query = query,
                status = targetsStatus,
            )
            when (emptyState) {
                null -> Unit
                RecipientEmptyState.Loading -> item {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 24.dp)
                            .semantics { progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate }
                            .testTag("${testTagPrefix}RecipientLoading")
                    ) {
                        GradientCircularProgressIndicator(modifier = Modifier.size(32.dp))
                    }
                }
                RecipientEmptyState.Failed -> item {
                    RecipientEmptyMessage(
                        textRes = R.string.wallet__payment_request_recipient_failed,
                        modifier = Modifier.testTag("${testTagPrefix}RecipientFailed")
                    )
                }
                RecipientEmptyState.Unavailable, RecipientEmptyState.NoMatch -> item {
                    RecipientEmptyMessage(
                        textRes = if (emptyState == RecipientEmptyState.Unavailable) {
                            R.string.wallet__payment_request_recipient_unavailable
                        } else {
                            R.string.wallet__payment_request_recipient_no_match
                        },
                        modifier = Modifier.testTag("${testTagPrefix}RecipientUnavailable")
                    )
                }
            }
            items(
                items = recipients,
                key = { (target, _) -> target.publicKey },
            ) { (target, contact) ->
                PubkyContactRow(
                    profile = contact,
                    onClick = { onSelected(target) },
                    verticalPadding = 24.dp,
                    isSelected = selectedTarget?.let { it == target },
                    selectionColor = Colors.Brand,
                    modifier = Modifier.testTag("${testTagPrefix}Contact${contact.publicKey}"),
                )
                HorizontalDivider(color = Colors.White10)
            }
        }
        footer()
    }
}

@Composable
private fun RecipientEmptyMessage(
    @StringRes textRes: Int,
    modifier: Modifier = Modifier,
) {
    BodyM(
        text = stringResource(textRes),
        color = Colors.White64,
        textAlign = TextAlign.Center,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 24.dp)
    )
}

internal enum class RecipientEmptyState {
    Loading,
    Failed,
    Unavailable,
    NoMatch,
}

/**
 * What the picker shows instead of recipients: null when it has some to list.
 * A failed check with a search that filtered out known recipients is a plain no-match.
 */
internal fun recipientEmptyState(
    hasRecipients: Boolean,
    hasEligibleTargets: Boolean,
    query: String,
    status: PaykitPaymentRequestTargetsStatus,
): RecipientEmptyState? {
    if (hasRecipients) return null
    val isSearching = query.isNotBlank()
    return when (status) {
        PaykitPaymentRequestTargetsStatus.Loading -> RecipientEmptyState.Loading
        PaykitPaymentRequestTargetsStatus.Failed if isSearching && hasEligibleTargets -> RecipientEmptyState.NoMatch
        PaykitPaymentRequestTargetsStatus.Failed -> RecipientEmptyState.Failed
        PaykitPaymentRequestTargetsStatus.Loaded if !isSearching -> RecipientEmptyState.Unavailable
        PaykitPaymentRequestTargetsStatus.Loaded -> RecipientEmptyState.NoMatch
    }
}

@Composable
fun PaymentRequestSentScreen(
    viewModel: CreatePaymentRequestViewModel,
    onDone: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val sent = uiState.sent ?: return
    PaymentRequestSentContent(
        sent = sent,
        contact = contacts.contactFor(sent.payer),
        onDone = onDone,
    )
}

@Composable
internal fun PaymentRequestSentContent(
    sent: PaykitSentRequest,
    contact: PubkyProfile,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isFailed = sent.status == PaykitSentRequest.Status.FAILED
    // Only one that Paykit has goes out by itself.
    val isQueued = sent.status == PaykitSentRequest.Status.SENDING && sent.isWithPaykit
    val isSending = sent.status == PaykitSentRequest.Status.SENDING && !sent.isWithPaykit
    // The check is for one that was delivered.
    val isUndelivered = isSending || isQueued
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("PaymentRequestSent"),
    ) {
        SheetTopBar(
            titleText = stringResource(
                when {
                    isFailed || isSending -> R.string.wallet__payment_request
                    isQueued -> R.string.subscriptions__proposal_queued_title
                    else -> R.string.wallet__payment_request_sent_title
                }
            )
        )
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    Image(
                        painter = painterResource(
                            when {
                                isFailed -> R.drawable.cross
                                isUndelivered -> R.drawable.hourglass
                                else -> R.drawable.check
                            }
                        ),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth(SHEET_INTRO_IMAGE_WIDTH_FRACTION)
                            .fillMaxHeight()
                            .testTag(
                                when {
                                    isFailed -> "PaymentRequestSentCross"
                                    isUndelivered -> "PaymentRequestSentHourglass"
                                    else -> "PaymentRequestSentCheck"
                                }
                            ),
                    )
                }
                Display(
                    text = stringResource(
                        when {
                            isFailed -> R.string.settings__support__title_unsuccess
                            isSending -> R.string.wallet__payment_request_sending_headline
                            else -> R.string.wallet__payment_request_sent_headline
                        }
                    ).withAccent(accentColor = Colors.Purple),
                )
                if (!isFailed && !isSending) {
                    VerticalSpacer(12.dp)
                    BodyM(
                        text = stringResource(
                            if (isQueued) {
                                R.string.wallet__payment_request_queued_description
                            } else {
                                R.string.wallet__payment_request_sent_description
                            }
                        ),
                        color = Colors.White64,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                VerticalSpacer(32.dp)
                Caption13Up(
                    text = stringResource(R.string.wallet__payment_request_recipient),
                    color = Colors.White64,
                    style = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
                )
                VerticalSpacer(8.dp)
                RecipientCard(
                    contact = contact,
                    amount = sent.amount,
                    subtitle = sent.note,
                    status = stringResource(PaymentRequestDisplay.statusRes(sent)),
                    modifier = Modifier.testTag("PaymentRequestSentCard"),
                )
                VerticalSpacer(16.dp)
            }
        }
        PrimaryButton(
            text = stringResource(R.string.common__ok),
            onClick = onDone,
            modifier = Modifier.testTag("PaymentRequestSentOk"),
        )
        VerticalSpacer(16.dp)
    }
}

@Composable
internal fun PaymentRequestExpiration.title(): String = stringResource(
    when (this) {
        PaymentRequestExpiration.Hour -> R.string.wallet__payment_request_expiry_hour
        PaymentRequestExpiration.Day -> R.string.wallet__payment_request_expiry_day
        PaymentRequestExpiration.Week -> R.string.wallet__payment_request_expiry_week
        PaymentRequestExpiration.Month -> R.string.wallet__payment_request_expiry_month
    }
)

private const val PREVIEW_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
private val PREVIEW_METHODS = persistentListOf(MethodId.Bolt11.rawValue, MethodId.P2wpkh.rawValue)

@Preview(showSystemUi = true)
@Composable
private fun PaymentRequestDetailsPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            PaymentRequestDetailsContent(
                uiState = CreatePaymentRequestUiState(
                    payer = PREVIEW_KEY,
                    amount = PaykitAmount(PaykitAsset.BTC, 25_000uL),
                    note = "Dinner",
                    receivingMethods = PREVIEW_METHODS,
                ),
                contact = PubkyProfile.placeholder(PREVIEW_KEY),
                onBack = {},
                onEditAmount = {},
                onNoteChange = {},
                onExpirationChange = {},
                onToggleMethod = {},
                onSend = {},
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PaymentRequestRecipientPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            PaymentRequestRecipientContent(
                targets = persistentListOf(PaykitPaymentRequestTarget(PREVIEW_KEY)),
                targetsStatus = PaykitPaymentRequestTargetsStatus.Loaded,
                contacts = persistentListOf(PubkyProfile.placeholder(PREVIEW_KEY)),
                onBack = {},
                onPaste = { "" },
                onSelected = {},
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PaymentRequestSentPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            PaymentRequestSentContent(
                sent = PaykitSentRequest(
                    id = "sent",
                    payer = PREVIEW_KEY,
                    sats = 25_000uL,
                    note = "Dinner",
                    createdAtMs = 0,
                    status = PaykitSentRequest.Status.REQUESTED,
                ),
                contact = PubkyProfile.placeholder(PREVIEW_KEY),
                onDone = {},
                modifier = Modifier.sheetHeight(),
            )
        }
    }
}
