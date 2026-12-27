package to.bitkit.ui.screens.subscriptions

import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import to.bitkit.R
import to.bitkit.ext.getClipboardText
import to.bitkit.ext.sanitizeNote
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAmountConversion
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitPaymentRequestDraft
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PaykitRequestPricing
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.paykitRate
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitSubscriptionDraft
import to.bitkit.services.paykit.PaykitSubscriptionMetadata
import to.bitkit.services.paykit.SubscriptionFrequency
import to.bitkit.ui.LocalCurrencies
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.PaykitAcceptedMethods
import to.bitkit.ui.components.PaykitAmountDisplay
import to.bitkit.ui.components.PaykitPaymentOption
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactRow
import to.bitkit.ui.components.TextInput
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.paymentrequests.PaymentRequestAmountContent
import to.bitkit.ui.screens.paymentrequests.PaymentRequestExpiration
import to.bitkit.ui.screens.paymentrequests.PaymentRequestRecipientContent
import to.bitkit.ui.screens.paymentrequests.title
import to.bitkit.ui.screens.wallets.activity.components.CustomTabRowWithSpacing
import to.bitkit.ui.screens.wallets.activity.components.TabItem
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberSubscriptionNotificationsRequest
import to.bitkit.ui.utils.withAccent
import to.bitkit.viewmodels.AmountInputViewModel
import kotlin.time.Clock

@Composable
fun CreateSubscriptionSheet(
    onClose: () -> Unit,
    viewModel: CreateSubscriptionViewModel = hiltViewModel(),
    amountInputViewModel: AmountInputViewModel = hiltViewModel(key = "SubscriptionAmount"),
    requestNotifications: () -> Unit = rememberSubscriptionNotificationsRequest(),
    isClosing: Boolean = false,
) {
    val context = LocalContext.current
    val currencies = LocalCurrencies.current
    val contacts by viewModel.contacts.collectAsStateWithLifecycle()
    val targets by viewModel.targets.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val receivingMethods = uiState.receivingMethods
    var step by remember { mutableStateOf(SubscriptionCreationStep.Details) }
    var amount by remember { mutableStateOf(PaykitAmount(PaykitAsset.BTC, 0uL)) }
    val amountConversion = remember { PaykitAmountConversion() }
    var restrictedMethods by remember { mutableStateOf<List<String>?>(null) }
    val acceptedMethods = PaykitRequestPricing.subscriptionEndpoints(amount.asset, receivingMethods, restrictedMethods)
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var frequency by remember { mutableStateOf(SubscriptionFrequency.MONTHLY) }
    var expiration by remember { mutableStateOf(PaymentRequestExpiration.Week) }
    var selectedTarget by remember { mutableStateOf<PaykitPaymentRequestTarget?>(null) }

    // A proposal being sent keeps the details it is sent with, also while the user is back at an earlier step.
    val change = { update: () -> Unit -> if (!uiState.isCreating) update() }

    LaunchedEffect(Unit) { viewModel.loadContactsIfNeeded() }
    // A proposal being sent is left as the sheet begins to close, and not only once it is off screen.
    LaunchedEffect(isClosing) { if (isClosing) viewModel.leaveProposal() }
    LaunchedEffect(uiState.created?.id) {
        if (uiState.created != null) step = SubscriptionCreationStep.Sent
    }

    when (step) {
        SubscriptionCreationStep.Details -> CreateSubscriptionDetails(
            amount = amount,
            availableMethods = receivingMethods,
            acceptedMethods = acceptedMethods.toImmutableList(),
            name = name,
            description = description,
            frequency = frequency,
            selectedIconUri = uiState.iconUri,
            isLoadingIcon = uiState.isLoadingIcon,
            isCreating = uiState.isCreating,
            onAmountClick = { change { step = SubscriptionCreationStep.Amount } },
            onClickMethod = { option ->
                change {
                    val endpoints = option.endpoints(receivingMethods)
                    if (option.asset != amount.asset) {
                        runCatching {
                            amountConversion.convert(
                                amount,
                                option.asset,
                                currencies.paykitRate,
                                Clock.System.now().toEpochMilliseconds()
                            )
                        }.onSuccess {
                            amount = it
                            restrictedMethods = endpoints
                        }.onFailure { viewModel.onRateUnavailable() }
                    } else {
                        restrictedMethods = if (endpoints.any { it in acceptedMethods }) {
                            acceptedMethods - endpoints.toSet()
                        } else {
                            acceptedMethods + endpoints.filter { it !in acceptedMethods }
                        }
                    }
                }
            },
            onNameChange = { name = it.sanitizeNote(PaykitSubscriptionMetadata.MAX_NAME_LENGTH) },
            onDescriptionChange = { description = it.take(PaykitSubscriptionMetadata.MAX_DESCRIPTION_LENGTH) },
            onFrequencyChange = { change { frequency = it } },
            onIconSelected = viewModel::loadIcon,
            onChooseRecipient = { step = SubscriptionCreationStep.Recipient },
            modifier = Modifier.sheetHeight()
        )
        SubscriptionCreationStep.Amount -> PaymentRequestAmountContent(
            amountInputViewModel = amountInputViewModel,
            allowedAssets = listOf(PaykitAsset.BTC, PaykitAsset.USD).filter {
                PaykitRequestPricing.subscriptionEndpoints(it, receivingMethods).isNotEmpty()
            }.toImmutableList(),
            conversion = amountConversion,
            initialDraft = PaykitPaymentRequestDraft(
                amount = amount,
                note = name,
                expiresAt = Clock.System.now() + expiration.duration,
            ),
            contact = null,
            onBack = { step = SubscriptionCreationStep.Details },
            onContinue = {
                if (amount.asset != it.amount.asset) restrictedMethods = null
                amount = it.amount
                step = SubscriptionCreationStep.Details
            },
            modifier = Modifier.sheetHeight()
        )
        SubscriptionCreationStep.Recipient -> SubscriptionRecipient(
            targets = targets.targets.toImmutableList(),
            targetsStatus = targets.status,
            contacts = contacts.toImmutableList(),
            selectedTarget = selectedTarget,
            expiration = expiration,
            hasAcceptedMethods = acceptedMethods.isNotEmpty(),
            isCreating = uiState.isCreating,
            isLoadingIcon = uiState.isLoadingIcon,
            onBack = {
                viewModel.leaveProposal()
                step = SubscriptionCreationStep.Details
            },
            onPaste = { context.getClipboardText()?.trim().orEmpty() },
            onSelected = { change { selectedTarget = it } },
            onExpirationChange = { change { expiration = it } },
            onPropose = {
                requestNotifications()
                selectedTarget?.let { target ->
                    viewModel.create(
                        draft = PaykitSubscriptionDraft(
                            amount = amount,
                            name = name,
                            description = description,
                            frequency = frequency,
                            expiresIn = expiration.duration,
                            acceptedEndpointIdentifiers = acceptedMethods,
                        ),
                        payer = target.publicKey,
                    )
                }
            },
        )
        SubscriptionCreationStep.Sent -> uiState.created?.let {
            SubscriptionProposalSent(
                subscription = it,
                contact = contacts.firstOrNull { contact ->
                    PubkyPublicKeyFormat.matches(contact.publicKey, it.counterparty)
                } ?: PubkyProfile.placeholder(it.counterparty),
                onDone = onClose,
                modifier = Modifier.sheetHeight()
            )
        }
    }
}

@Composable
internal fun CreateSubscriptionDetails(
    amount: PaykitAmount,
    availableMethods: ImmutableList<String>,
    acceptedMethods: ImmutableList<String>,
    name: String,
    description: String,
    frequency: SubscriptionFrequency,
    selectedIconUri: Uri?,
    isLoadingIcon: Boolean,
    isCreating: Boolean,
    onAmountClick: () -> Unit,
    onClickMethod: (PaykitPaymentOption) -> Unit,
    onNameChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    onFrequencyChange: (SubscriptionFrequency) -> Unit,
    onIconSelected: (Uri) -> Unit,
    onChooseRecipient: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        it?.let(onIconSelected)
    }
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) {
        it?.let(onIconSelected)
    }
    val launchPhotoPicker = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } else {
            gallery.launch("image/*")
        }
    }

    val density = LocalDensity.current
    val isKeyboardVisible = WindowInsets.ime.getBottom(density) > 0
    var footerHeight by remember { mutableStateOf(0.dp) }
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Colors.Gray7)
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp)
            .testTag("CreateSubscription")
    ) {
        SheetTopBar(titleText = stringResource(R.string.subscriptions__create_subscription))
        Box(modifier = Modifier.weight(1f)) {
            LazyColumn(
                contentPadding = PaddingValues(bottom = if (isKeyboardVisible) 0.dp else footerHeight),
                modifier = Modifier.fillMaxSize().padding(bottom = if (isKeyboardVisible) footerHeight else 0.dp)
            ) {
                item {
                    VerticalSpacer(8.dp)
                    Caption13Up(text = stringResource(R.string.wallet__payment_request_amount), color = Colors.White64)
                    VerticalSpacer(16.dp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier
                            .clickableAlpha(onClick = onAmountClick)
                            .testTag("SubscriptionEditAmount")
                    ) {
                        PaykitAmountDisplay(
                            amount = amount,
                            modifier = Modifier.weight(1f, fill = false).width(IntrinsicSize.Max)
                        )
                        Icon(
                            painter = painterResource(R.drawable.ic_pencil_simple),
                            contentDescription = stringResource(R.string.common__edit),
                            tint = Colors.White,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    VerticalSpacer(24.dp)
                    Caption13Up(text = stringResource(R.string.subscriptions__frequency), color = Colors.White64)
                    VerticalSpacer(8.dp)
                    SubscriptionFrequencyPicker(frequency, onFrequencyChange)
                    VerticalSpacer(24.dp)
                    PaykitAcceptedMethods(
                        title = stringResource(R.string.subscriptions__accepted_payments),
                        availableMethods = availableMethods,
                        selectedMethods = acceptedMethods,
                        testTagPrefix = "Subscription",
                        onClickMethod = onClickMethod,
                        modifier = Modifier.testTag("SubscriptionAcceptedMethods")
                    )
                    VerticalSpacer(24.dp)
                    Caption13Up(
                        text = stringResource(R.string.subscriptions__name),
                        color = Colors.White64,
                        style = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
                    )
                    VerticalSpacer(8.dp)
                    TextInput(
                        value = name,
                        onValueChange = onNameChange,
                        placeholder = stringResource(R.string.subscriptions__name_placeholder),
                        singleLine = true,
                        enabled = !isCreating,
                        modifier = Modifier.fillMaxWidth().testTag("SubscriptionName")
                    )
                    VerticalSpacer(24.dp)
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Caption13Up(
                                text = stringResource(R.string.subscriptions__description),
                                color = Colors.White64,
                                style = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
                            )
                            VerticalSpacer(8.dp)
                            TextInput(
                                value = description,
                                onValueChange = onDescriptionChange,
                                placeholder = stringResource(R.string.subscriptions__description_placeholder),
                                minLines = 4,
                                maxLines = 4,
                                enabled = !isCreating,
                                modifier = Modifier.fillMaxWidth().testTag("SubscriptionDescription")
                            )
                        }
                        Column {
                            Caption13Up(
                                text = stringResource(R.string.subscriptions__custom_icon),
                                color = Colors.White64,
                                style = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
                            )
                            VerticalSpacer(8.dp)
                            val iconDescription = stringResource(R.string.subscriptions__custom_icon_description)
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Colors.White10)
                                    .clickable(enabled = !isLoadingIcon && !isCreating, onClick = launchPhotoPicker)
                                    .semantics { contentDescription = iconDescription }
                                    .testTag("SubscriptionIconPicker")
                            ) {
                                if (selectedIconUri == null) {
                                    SubscriptionDefaultIcon(size = 40.dp)
                                } else {
                                    AsyncImage(
                                        model = selectedIconUri,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))
                                    )
                                }
                            }
                        }
                    }
                    VerticalSpacer(24.dp)
                }
            }
            Column(
                modifier = Modifier.align(Alignment.BottomCenter)
                    .onSizeChanged { footerHeight = with(density) { it.height.toDp() } }
            ) {
                PrimaryButton(
                    text = stringResource(R.string.subscriptions__choose_recipient),
                    textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
                    onClick = onChooseRecipient,
                    enabled = amount.atomic > 0uL && name.isNotBlank() &&
                        !isLoadingIcon && acceptedMethods.isNotEmpty(),
                    modifier = Modifier.testTag("SubscriptionChooseRecipient")
                )
                VerticalSpacer(16.dp)
            }
        }
    }
}

@Composable
private fun SubscriptionFrequencyPicker(
    selected: SubscriptionFrequency,
    onSelected: (SubscriptionFrequency) -> Unit,
) {
    CustomTabRowWithSpacing(
        tabs = creationFrequencies,
        currentTabIndex = creationFrequencies.indexOfFirst { it.frequency == selected },
        onTabChange = { onSelected(it.frequency) },
        selectedColor = Colors.White,
        labelStyle = AppTextStyles.CaptionB.copy(letterSpacing = 0.sp),
        labelMinHeight = 18.dp,
    )
}

@Composable
internal fun SubscriptionRecipient(
    targets: ImmutableList<PaykitPaymentRequestTarget>,
    targetsStatus: PaykitPaymentRequestTargetsStatus,
    contacts: ImmutableList<PubkyProfile>,
    selectedTarget: PaykitPaymentRequestTarget?,
    expiration: PaymentRequestExpiration,
    hasAcceptedMethods: Boolean,
    isCreating: Boolean,
    isLoadingIcon: Boolean,
    onBack: () -> Unit,
    onPaste: () -> String,
    onSelected: (PaykitPaymentRequestTarget) -> Unit,
    onExpirationChange: (PaymentRequestExpiration) -> Unit,
    onPropose: () -> Unit,
) {
    // The system's Back leaves a proposal being sent just as the button does.
    BackHandler(enabled = isCreating, onBack = onBack)
    PaymentRequestRecipientContent(
        targets = targets,
        targetsStatus = targetsStatus,
        contacts = contacts,
        onBack = onBack,
        onPaste = onPaste,
        onSelected = onSelected,
        titleRes = R.string.subscriptions__choose_recipient,
        selectedTarget = selectedTarget,
        testTagPrefix = "Subscription",
        action = { SubscriptionExpirationMenu(expiration, onExpirationChange) },
        footer = {
            PrimaryButton(
                text = stringResource(R.string.subscriptions__propose_subscription),
                onClick = onPropose,
                isLoading = isCreating,
                enabled = selectedTarget != null && hasAcceptedMethods && !isLoadingIcon,
                modifier = Modifier.testTag("SubscriptionPropose")
            )
            VerticalSpacer(16.dp)
        },
        modifier = Modifier.sheetHeight()
    )
}

@Composable
private fun SubscriptionExpirationMenu(
    expiration: PaymentRequestExpiration,
    onExpirationChange: (PaymentRequestExpiration) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    IconButton(
        onClick = { expanded = true },
        modifier = Modifier.testTag("SubscriptionExpiration")
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_timer_outline),
            contentDescription = stringResource(R.string.wallet__payment_request_expires),
            tint = Colors.White,
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            PaymentRequestExpiration.entries.forEach { option ->
                DropdownMenuItem(
                    text = { BodyM(option.title()) },
                    onClick = {
                        onExpirationChange(option)
                        expanded = false
                    },
                    trailingIcon = if (option == expiration) {
                        {
                            Icon(
                                painter = painterResource(R.drawable.ic_check),
                                contentDescription = null,
                                tint = Colors.Purple,
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }
}

@Composable
internal fun SubscriptionProposalSent(
    subscription: PaykitSubscription,
    contact: PubkyProfile,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Only one that Paykit has goes out by itself.
    val isSending = !subscription.isDelivered && !subscription.hasFailed && !subscription.isWithPaykit
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("SubscriptionProposalSent")
    ) {
        SheetTopBar(
            titleText = stringResource(
                when {
                    subscription.hasFailed || isSending -> R.string.subscriptions__subscription
                    subscription.isDelivered -> R.string.wallet__payment_request_sent_title
                    else -> R.string.subscriptions__proposal_queued_title
                }
            ),
        )
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            Column(
                verticalArrangement = Arrangement.Bottom,
                modifier = Modifier.verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight).testTag("SubscriptionConfirmationBody")
            ) {
                Image(
                    painter = painterResource(
                        when {
                            subscription.hasFailed -> R.drawable.cross
                            !subscription.isDelivered -> R.drawable.hourglass
                            else -> R.drawable.check
                        }
                    ),
                    contentDescription = null,
                    modifier = Modifier
                        .size(256.dp)
                        .align(Alignment.CenterHorizontally)
                        .testTag(
                            when {
                                subscription.hasFailed -> "SubscriptionProposalSentCross"
                                !subscription.isDelivered -> "SubscriptionProposalSentHourglass"
                                else -> "SubscriptionProposalSentCheck"
                            }
                        )
                )
                Display(
                    text = stringResource(
                        when {
                            subscription.hasFailed -> R.string.settings__support__title_unsuccess
                            isSending -> R.string.subscriptions__proposal_sending_headline
                            subscription.isDelivered -> R.string.subscriptions__proposal_sent_headline
                            else -> R.string.subscriptions__proposal_queued_headline
                        }
                    ).withAccent(accentColor = Colors.Purple),
                )
                if (!subscription.hasFailed && !isSending) {
                    VerticalSpacer(8.dp)
                    BodyM(
                        text = stringResource(
                            if (subscription.isDelivered) {
                                R.string.subscriptions__proposal_sent_description
                            } else {
                                R.string.subscriptions__proposal_queued_description
                            }
                        ),
                        color = Colors.White64,
                    )
                }
                VerticalSpacer(16.dp)
                PubkyContactRow(
                    profile = contact,
                    onClick = {},
                    verticalPadding = 16.dp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Colors.Gray6)
                        .padding(horizontal = 16.dp)
                )
                VerticalSpacer(16.dp)
                SubscriptionRow(
                    subscription = subscription,
                    contact = contact,
                    faded = false,
                    subtitle = subscription.subscriptionFrequencyText(),
                )
                VerticalSpacer(24.dp)
            }
        }
        PrimaryButton(
            text = stringResource(R.string.common__ok),
            onClick = onDone,
        )
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun SubscriptionFrequency.title(): String = stringResource(
    when (this) {
        SubscriptionFrequency.DAILY -> R.string.subscriptions__daily
        SubscriptionFrequency.WEEKLY -> R.string.subscriptions__weekly
        SubscriptionFrequency.MONTHLY -> R.string.subscriptions__monthly
        SubscriptionFrequency.YEARLY -> R.string.subscriptions__yearly
    }
)

private enum class SubscriptionCreationStep { Details, Amount, Recipient, Sent }

private enum class SubscriptionFrequencyOption(val frequency: SubscriptionFrequency) : TabItem {
    Day(SubscriptionFrequency.DAILY),
    Week(SubscriptionFrequency.WEEKLY),
    Month(SubscriptionFrequency.MONTHLY),
    Year(SubscriptionFrequency.YEARLY);

    override val uiText: String
        @Composable get() = frequency.title()
}

private val creationFrequencies = SubscriptionFrequencyOption.entries.toImmutableList()

@Composable
internal fun SubscriptionPaymentMethods(title: String, endpoints: ImmutableList<String>) {
    Column(modifier = Modifier.testTag("SubscriptionAcceptedMethods")) {
        Caption13Up(
            text = title,
            color = Colors.White64,
        )
        VerticalSpacer(8.dp)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (MethodId.UsdtArbitrum.rawValue in endpoints) {
                BodyMSB(text = "USDT", color = Colors.Usdt)
            }
            if (endpoints.any { MethodId.fromRawValue(it)?.isOnchain == true }) {
                BodyMSB(text = stringResource(R.string.wallet__savings__title), color = Colors.Brand)
            }
            if (MethodId.Bolt11.rawValue in endpoints || MethodId.Lnurl.rawValue in endpoints) {
                BodyMSB(text = stringResource(R.string.wallet__spending__title), color = Colors.Purple)
            }
            if (endpoints.isEmpty()) {
                BodyM(
                    text = stringResource(R.string.wallet__payment_request_status_unavailable),
                    color = Colors.White64,
                )
            }
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun CreateSubscriptionDetailsPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            CreateSubscriptionDetails(
                amount = PaykitAmount(PaykitAsset.BTC, 100_000uL),
                availableMethods = persistentListOf(MethodId.P2wpkh.rawValue, MethodId.UsdtArbitrum.rawValue),
                acceptedMethods = persistentListOf(MethodId.P2wpkh.rawValue, MethodId.Bolt11.rawValue),
                name = "Rent Support",
                description = "Monthly support",
                frequency = SubscriptionFrequency.MONTHLY,
                selectedIconUri = null,
                isLoadingIcon = false,
                isCreating = false,
                onAmountClick = {},
                onClickMethod = {},
                onNameChange = {},
                onDescriptionChange = {},
                onFrequencyChange = {},
                onIconSelected = {},
                onChooseRecipient = {},
                modifier = Modifier.sheetHeight()
            )
        }
    }
}
