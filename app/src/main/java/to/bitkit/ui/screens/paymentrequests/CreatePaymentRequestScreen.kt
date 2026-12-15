@file:Suppress("MatchingDeclarationName")

package to.bitkit.ui.screens.paymentrequests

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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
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
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAmountConversion
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.paykitRate
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.ui.LocalCurrencies
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.CaptionB
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.NumberPad
import to.bitkit.ui.components.NumberPadActionButton
import to.bitkit.ui.components.NumberPadAmountText
import to.bitkit.ui.components.NumberPadTextField
import to.bitkit.ui.components.NumberPadType
import to.bitkit.ui.components.PaykitAmountCell
import to.bitkit.ui.components.PaykitAmountDisplay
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
import kotlin.time.Duration

/** The longest dollar amount the USDT number pad takes. */
private const val MAX_USDT_INPUT_LENGTH = 18

/** Decimals typed for a USDT amount, as dollars and cents. */
private const val USDT_INPUT_DECIMALS = 2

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
        initialAmount = uiState.amount,
        contact = uiState.payer?.let { contacts.contactFor(it) },
        allowedAssets = if (uiState.isUsdtEnabled) {
            persistentListOf(PaykitAsset.BTC, PaykitAsset.USDT)
        } else {
            persistentListOf(PaykitAsset.BTC)
        },
        onBack = onBack,
        onContinue = {
            viewModel.setAmount(it)
            onContinue()
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PaymentRequestAmountContent(
    amountInputViewModel: AmountInputViewModel,
    initialAmount: PaykitAmount,
    contact: PubkyProfile?,
    onBack: () -> Unit,
    onContinue: (PaykitAmount) -> Unit,
    modifier: Modifier = Modifier,
    allowedAssets: ImmutableList<PaykitAsset> = persistentListOf(PaykitAsset.BTC),
    conversion: PaykitAmountConversion = remember { PaykitAmountConversion() },
) {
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
                                    MAX_USDT_INPUT_LENGTH,
                                    USDT_INPUT_DECIMALS,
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
                        onClick = { entered?.let(onContinue) },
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
            content(PaykitAsset.USDT)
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
    PaymentRequestDetailsContent(
        uiState = uiState,
        contact = contacts.contactFor(uiState.payer.orEmpty()),
        onBack = onBack,
        onEditAmount = onEditAmount,
        onNoteChange = viewModel::setNote,
        onExpirationChange = viewModel::setExpiration,
        onToggleRail = viewModel::toggleRail,
        onFrequencyChange = viewModel::setFrequency,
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
    onToggleRail: (PaymentRequestRail) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    onFrequencyChange: (SubscriptionFrequency) -> Unit = {},
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Colors.Gray7)
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp)
            .testTag("PaymentRequestDetails")
    ) {
        SheetTopBar(
            titleText = stringResource(
                if (uiState.isSubscription) {
                    R.string.subscriptions__create_subscription
                } else {
                    R.string.wallet__payment_request
                }
            ),
            onBack = onBack.takeUnless { uiState.isSending },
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
                text = stringResource(R.string.wallet__note),
                color = Colors.White64,
                style = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
            )
            VerticalSpacer(8.dp)
            TextInput(
                value = uiState.note,
                onValueChange = onNoteChange,
                placeholder = stringResource(R.string.wallet__receive_note_placeholder),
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
            uiState.frequency?.let {
                Caption13Up(text = stringResource(R.string.subscriptions__frequency), color = Colors.White64)
                VerticalSpacer(8.dp)
                OptionTabs(
                    options = SubscriptionFrequency.entries.toImmutableList(),
                    selected = it,
                    title = { option -> option.title() },
                    testTag = { option -> "SubscriptionFrequency${option.name}" },
                    onSelect = onFrequencyChange,
                    enabled = !uiState.isSending,
                )
            } ?: OptionTabs(
                options = PaymentRequestExpiration.entries.toImmutableList(),
                selected = uiState.expiration,
                title = { option -> option.title() },
                testTag = { option -> "PaymentRequestExpiry${option.name}" },
                onSelect = onExpirationChange,
                enabled = !uiState.isSending,
                caption = stringResource(R.string.wallet__payment_request_expires),
            )
            if (!uiState.isSubscription && uiState.availableRails.isNotEmpty()) {
                VerticalSpacer(32.dp)
                AcceptedRails(
                    rails = uiState.availableRails.toImmutableList(),
                    selected = uiState.selectedRails.toImmutableList(),
                    onToggle = onToggleRail,
                    enabled = !uiState.isSending,
                )
            }
            VerticalSpacer(32.dp)
        }
        PrimaryButton(
            text = stringResource(
                if (uiState.isSubscription) {
                    R.string.subscriptions__propose_subscription
                } else {
                    R.string.wallet__payment_request_send_request
                }
            ),
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            enabled = !uiState.isSending && uiState.canSend,
            isLoading = uiState.isSending,
            onClick = onSend,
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
private fun <T> OptionTabs(
    options: ImmutableList<T>,
    selected: T,
    title: @Composable (T) -> String,
    testTag: (T) -> String,
    onSelect: (T) -> Unit,
    enabled: Boolean = true,
    caption: String? = null,
) {
    caption?.let {
        Caption13Up(text = it, color = Colors.White64)
        VerticalSpacer(8.dp)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        options.forEach { option ->
            val isSelected = option == selected
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .weight(1f)
                    .clickableAlpha(enabled = enabled) { onSelect(option) }
                    .semantics { this.selected = isSelected }
                    .testTag(testTag(option)),
            ) {
                VerticalSpacer(8.dp)
                CaptionB(
                    text = title(option),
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
}

@Composable
private fun AcceptedRails(
    rails: ImmutableList<PaymentRequestRail>,
    selected: ImmutableList<PaymentRequestRail>,
    onToggle: (PaymentRequestRail) -> Unit,
    enabled: Boolean = true,
) {
    Caption13Up(text = stringResource(R.string.wallet__payment_request_accepted_methods), color = Colors.White64)
    VerticalSpacer(8.dp)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        rails.forEach { rail ->
            val isSelected = rail in selected
            NumberPadActionButton(
                text = when (rail) {
                    PaymentRequestRail.Savings -> stringResource(R.string.wallet__savings__title)
                    PaymentRequestRail.Spending -> stringResource(R.string.wallet__spending__title)
                },
                color = when (rail) {
                    PaymentRequestRail.Savings -> Colors.Brand
                    PaymentRequestRail.Spending -> Colors.Purple
                },
                outlined = true,
                textStyle = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
                trailingIcon = if (isSelected) R.drawable.ic_x else R.drawable.ic_plus_small,
                onClick = { onToggle(rail) },
                enabled = enabled,
                modifier = Modifier
                    .alpha(if (isSelected) 1f else 0.5f)
                    .semantics { this.selected = isSelected }
                    .testTag("PaymentRequestAccept-${rail.id}")
            )
        }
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
    PaymentRequestRecipientContent(
        contacts = contacts.toImmutableList(),
        onBack = onBack,
        onPaste = { context.getClipboardText()?.trim().orEmpty() },
        onSelect = {
            viewModel.selectRecipient(it)
            onSelect()
        },
    )
}

@Composable
internal fun PaymentRequestRecipientContent(
    contacts: ImmutableList<PubkyProfile>,
    onBack: () -> Unit,
    onPaste: () -> String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val recipients = remember(contacts, query) {
        val trimmed = query.trim()
        contacts.filter {
            trimmed.isEmpty() ||
                it.publicKey.contains(trimmed, ignoreCase = true) ||
                it.name.contains(trimmed, ignoreCase = true)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp)
            .testTag("PaymentRequestRecipient")
    ) {
        SheetTopBar(
            titleText = stringResource(R.string.wallet__payment_request_choose_recipient),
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
                        .clickableAlpha { query = PubkyPublicKeyFormat.bounded(onPaste()) }
                        .padding(horizontal = 24.dp)
                        .testTag("PaymentRequestRecipientPaste")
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
                .testTag("PaymentRequestRecipientSearch")
        )
        VerticalSpacer(32.dp)
        Caption13Up(text = stringResource(R.string.contacts__contacts_header), color = Colors.White64)
        VerticalSpacer(16.dp)
        HorizontalDivider(color = Colors.White10)
        LazyColumn(modifier = Modifier.weight(1f)) {
            if (recipients.isEmpty()) {
                item {
                    BodyM(
                        text = stringResource(
                            if (contacts.isEmpty()) {
                                R.string.wallet__payment_request_recipient_unavailable
                            } else {
                                R.string.wallet__payment_request_recipient_no_match
                            }
                        ),
                        color = Colors.White64,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 24.dp)
                            .testTag("PaymentRequestRecipientUnavailable")
                    )
                }
            }
            items(items = recipients, key = { it.publicKey }) { contact ->
                PubkyContactRow(
                    profile = contact,
                    onClick = { onSelect(contact.publicKey) },
                    verticalPadding = 24.dp,
                    selectionColor = Colors.Brand,
                    modifier = Modifier.testTag("PaymentRequestContact${contact.publicKey}"),
                )
                HorizontalDivider(color = Colors.White10)
            }
        }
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
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("PaymentRequestSent"),
    ) {
        SheetTopBar(titleText = stringResource(R.string.wallet__payment_request_sent_title))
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
                        painter = painterResource(R.drawable.check),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth(SHEET_INTRO_IMAGE_WIDTH_FRACTION)
                            .fillMaxHeight()
                            .testTag("PaymentRequestSentCheck"),
                    )
                }
                Display(
                    text = stringResource(R.string.wallet__payment_request_sent_headline)
                        .withAccent(accentColor = Colors.Purple),
                )
                VerticalSpacer(12.dp)
                BodyM(
                    text = stringResource(R.string.wallet__payment_request_sent_description),
                    color = Colors.White64,
                    modifier = Modifier.fillMaxWidth(),
                )
                VerticalSpacer(32.dp)
                Caption13Up(
                    text = stringResource(R.string.wallet__payment_request_recipient),
                    color = Colors.White64,
                    style = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
                )
                VerticalSpacer(8.dp)
                RecipientCard(
                    contact = contact,
                    amount = sent.paykitAmount,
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
internal fun SubscriptionFrequency.title(): String = stringResource(
    when (this) {
        SubscriptionFrequency.DAILY -> R.string.subscriptions__daily
        SubscriptionFrequency.WEEKLY -> R.string.subscriptions__weekly
        SubscriptionFrequency.MONTHLY -> R.string.subscriptions__monthly
        SubscriptionFrequency.YEARLY -> R.string.subscriptions__yearly
    }
)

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
                    canReceiveLightning = true,
                ),
                contact = PubkyProfile.placeholder(PREVIEW_KEY),
                onBack = {},
                onEditAmount = {},
                onNoteChange = {},
                onExpirationChange = {},
                onToggleRail = {},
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
                contacts = persistentListOf(PubkyProfile.placeholder(PREVIEW_KEY)),
                onBack = {},
                onPaste = { "" },
                onSelect = {},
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
