package to.bitkit.ui.screens.wallets.receive

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import kotlinx.serialization.Serializable
import to.bitkit.R
import to.bitkit.repositories.LightningState
import to.bitkit.repositories.WalletState
import to.bitkit.ui.LocalCurrencies
import to.bitkit.ui.components.ConnectionIssuesView
import to.bitkit.ui.components.modelNameRes
import to.bitkit.ui.navigateTo
import to.bitkit.ui.screens.paymentrequests.CreatePaymentRequestViewModel
import to.bitkit.ui.screens.paymentrequests.PaymentRequestAmountScreen
import to.bitkit.ui.screens.paymentrequests.PaymentRequestDetailsScreen
import to.bitkit.ui.screens.paymentrequests.PaymentRequestRecipientScreen
import to.bitkit.ui.screens.paymentrequests.PaymentRequestSentScreen
import to.bitkit.ui.screens.transfer.hardware.HwPassphrasePromptSheet
import to.bitkit.ui.screens.wallets.send.AddTagScreen
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.rememberViewModelStoreOwner
import to.bitkit.ui.utils.ScreenDeepLinks
import to.bitkit.ui.utils.composableWithDefaultTransitions
import to.bitkit.ui.walletViewModel
import to.bitkit.viewmodels.AmountInputViewModel
import to.bitkit.viewmodels.AppViewModel

@Composable
fun ReceiveSheet(
    appViewModel: AppViewModel,
    walletState: WalletState,
    isOffline: Boolean,
    presentationId: String,
    startRoute: ReceiveRoute = ReceiveRoute.QR,
    initialTab: ReceiveTab? = null,
    onBlockingChange: (Boolean) -> Unit = {},
    onLockChange: (Boolean) -> Unit = {},
    onUsdtSelected: (Boolean) -> Unit = {},
    hardwareWalletId: String? = null,
    editInvoiceAmountViewModel: AmountInputViewModel = hiltViewModel(),
    hwReceiveViewModel: HwReceiveViewModel = hiltViewModel(),
    // The request's ViewModels are this presentation's, cleared once the sheet is gone.
    requestViewModelStoreOwner: ViewModelStoreOwner = rememberViewModelStoreOwner("receive:$presentationId"),
    createRequestViewModel: CreatePaymentRequestViewModel = hiltViewModel(requestViewModelStoreOwner),
    requestAmountViewModel: AmountInputViewModel = hiltViewModel(requestViewModelStoreOwner),
) {
    val wallet = requireNotNull(walletViewModel)
    val navController = rememberNavController()
    val rootRoute = startRoute.rootRoute()
    val currencies = LocalCurrencies.current

    val invoiceEditState = rememberSaveable(saver = ReceiveInvoiceEditState.Saver) { ReceiveInvoiceEditState() }

    LaunchedEffect(startRoute) {
        navController.navigateToReceiveStart(startRoute)
    }
    LaunchedEffect(startRoute) {
        if (startRoute is ReceiveRoute.PaymentRequestAmount) createRequestViewModel.start(startRoute.publicKey)
        if (startRoute is ReceiveRoute.SubscriptionRecipient) createRequestViewModel.startSubscription()
    }
    val createRequestState by createRequestViewModel.uiState.collectAsStateWithLifecycle()
    val canRequestFromContacts by createRequestViewModel.canRequestFromContacts.collectAsStateWithLifecycle()
    // A request being sent holds the sheet open: no dismiss, and Back leaves no screen of it.
    LaunchedEffect(createRequestState.isSending) { onLockChange(createRequestState.isSending) }
    LaunchedEffect(createRequestState.sent?.id) {
        if (createRequestState.sent == null) return@LaunchedEffect
        navController.navigateTo(ReceiveRoute.PaymentRequestSent) {
            popUpTo(navController.graph.id) { inclusive = true }
        }
    }
    val lightningState: LightningState by wallet.lightningState.collectAsStateWithLifecycle()
    val sparkState by wallet.sparkState.collectAsStateWithLifecycle()
    val hardwareWallets by hwReceiveViewModel.wallets.collectAsStateWithLifecycle()
    val hwReceiveState by hwReceiveViewModel.uiState.collectAsStateWithLifecycle()
    val selectedHardwareWalletId = hardwareWalletId ?: hardwareWallets.singleOrNull()?.id

    DisposableEffect(hwReceiveViewModel) {
        onDispose(hwReceiveViewModel::cancel)
    }
    fun resetEditInvoiceAmount() {
        val amountSats = walletState.bip21AmountSats
        if (amountSats == null || amountSats == 0uL) {
            editInvoiceAmountViewModel.clearInput()
        } else {
            editInvoiceAmountViewModel.setSats(amountSats.toLong(), currencies)
        }
    }

    LaunchedEffect(presentationId) {
        if (wallet.openReceive(presentationId)) editInvoiceAmountViewModel.clearInput()
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .sheetHeight(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .testTag("ReceiveScreen"),
        ) {
            NavHost(
                navController = navController,
                startDestination = rootRoute,
            ) {
                composableWithDefaultTransitions<ReceiveRoute.QR> {
                    ReceiveQrScreen(
                        onUsdtSelected = onUsdtSelected,
                        walletState = walletState,
                        lightningState = lightningState,
                        canReceiveWithSpark = sparkState.isUsable,
                        onClickEditInvoice = {
                            invoiceEditState.beginSoftwareEdit(it, walletState.bip21Description)
                            resetEditInvoiceAmount()
                            navController.navigateTo(ReceiveRoute.EditInvoice)
                        },
                        onClickHardwareEditInvoice = {
                            invoiceEditState.beginHardwareEdit(walletState.bip21Description)
                            resetEditInvoiceAmount()
                            navController.navigateTo(ReceiveRoute.EditInvoice)
                        },
                        initialTab = invoiceEditState.initialTab(hardwareWalletId) ?: initialTab,
                        onBlockingChange = onBlockingChange,
                        onClose = appViewModel::hideSheet,
                        hardwareWalletId = selectedHardwareWalletId,
                        hardwareTabLabel = hardwareWallets.firstOrNull { it.id == selectedHardwareWalletId }
                            ?.let { stringResource(it.vendor.modelNameRes()) },
                        hardwareReceiveState = hwReceiveState,
                        onLoadHardwareAddress = hwReceiveViewModel::loadAddress,
                        onRetryHardwareAddress = hwReceiveViewModel::retryAddress,
                        onRetryInvoice = { wallet.retryReceiveInvoice() },
                        onVerifyHardwareAddress = hwReceiveViewModel::verifyAddress,
                        showPaymentRequestContacts = canRequestFromContacts,
                        onClickPaymentRequestContacts = {
                            createRequestViewModel.startFromContacts()
                            navController.navigateTo(ReceiveRoute.PaymentRequestRecipient)
                        },
                    )
                }
                composableWithDefaultTransitions<ReceiveRoute.EditInvoice> {
                    val walletUiState by wallet.walletState.collectAsStateWithLifecycle()
                    @Suppress("ViewModelForwarding")
                    EditInvoiceScreen(
                        amountInputViewModel = editInvoiceAmountViewModel,
                        walletUiState = walletUiState.copy(bip21Description = invoiceEditState.note),
                        onBack = { navController.popBackStack() },
                        updateInvoice = { wallet.updateBip21Invoice(it, invoiceEditState.note) },
                        onClickAddTag = { navController.navigateTo(ReceiveRoute.AddTag) },
                        onClickTag = wallet::removeTag,
                        onDescriptionUpdate = invoiceEditState::updateNote,
                        onchainOnly = invoiceEditState.isHardwareInvoice,
                        updateOnchainInvoice = {
                            wallet.updateBip21Description(invoiceEditState.note)
                            wallet.setBip21AmountSats(it)
                        },
                        showPaymentRequestButton = canRequestFromContacts && !invoiceEditState.isHardwareInvoice,
                        onClickPaymentRequest = { sats, note ->
                            createRequestViewModel.prefill(sats, note)
                            navController.navigateTo(ReceiveRoute.PaymentRequestRecipient)
                        },
                    )
                }
                composableWithDefaultTransitions<ReceiveRoute.PaymentRequestRecipient> {
                    PaymentRequestRecipientScreen(
                        viewModel = createRequestViewModel,
                        onBack = {
                            if (!navController.popBackStack()) appViewModel.hideSheet()
                        },
                        onSelect = {
                            navController.navigateTo(
                                if (createRequestState.hasPrefilledAmount) {
                                    ReceiveRoute.PaymentRequestDetails
                                } else {
                                    ReceiveRoute.PaymentRequestAmount()
                                }
                            )
                        },
                    )
                }
                composableWithDefaultTransitions<ReceiveRoute.SubscriptionRecipient> {
                    PaymentRequestRecipientScreen(
                        viewModel = createRequestViewModel,
                        onBack = {
                            if (!navController.popBackStack()) appViewModel.hideSheet()
                        },
                        onSelect = { navController.navigateTo(ReceiveRoute.PaymentRequestAmount()) },
                    )
                }
                composableWithDefaultTransitions<ReceiveRoute.PaymentRequestAmount> {
                    @Suppress("ViewModelForwarding")
                    PaymentRequestAmountScreen(
                        viewModel = createRequestViewModel,
                        amountInputViewModel = requestAmountViewModel,
                        onBack = {
                            if (!navController.popBackStack()) appViewModel.hideSheet()
                        },
                        onContinue = {
                            if (!navController.popBackStack<ReceiveRoute.PaymentRequestDetails>(inclusive = false)) {
                                navController.navigateTo(ReceiveRoute.PaymentRequestDetails)
                            }
                        },
                    )
                }
                composableWithDefaultTransitions<ReceiveRoute.PaymentRequestDetails> {
                    PaymentRequestDetailsScreen(
                        viewModel = createRequestViewModel,
                        onBack = { navController.popBackStack() },
                        onEditAmount = {
                            if (!navController.popBackStack<ReceiveRoute.PaymentRequestAmount>(inclusive = false)) {
                                navController.navigateTo(ReceiveRoute.PaymentRequestAmount())
                            }
                        },
                    )
                }
                composableWithDefaultTransitions<ReceiveRoute.PaymentRequestSent> {
                    PaymentRequestSentScreen(
                        viewModel = createRequestViewModel,
                        onDone = appViewModel::hideSheet,
                    )
                }
                composableWithDefaultTransitions<ReceiveRoute.AddTag> {
                    AddTagScreen(
                        onBack = {
                            navController.popBackStack()
                        },
                        onTagSelected = { tag ->
                            wallet.addTagToSelected(tag)
                            navController.popBackStack()
                        },
                        tqgInputTestTag = "TagInputReceive",
                        addButtonTestTag = "ReceiveTagsSubmit",
                    )
                }
            }
        }

        ReceivePassphrasePrompt(
            state = hwReceiveState,
            onSubmit = hwReceiveViewModel::submitPassphrase,
            onDismiss = hwReceiveViewModel::dismissPassphrase,
        )

        AnimatedVisibility(
            visible = isOffline,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            ConnectionIssuesView(titleText = stringResource(R.string.wallet__receive_bitcoin))
        }
    }
    // After the NavHost, so it also wins over Back within the sheet.
    BackHandler(enabled = createRequestState.isSending) {}
}

@Stable
internal class ReceiveInvoiceEditState {
    var isHardwareInvoice by mutableStateOf(false)
        private set
    private var returnTab by mutableStateOf<ReceiveTab?>(null)

    /** The note being typed in Edit. It reaches the request only when the edit is confirmed. */
    var note by mutableStateOf("")
        private set

    fun beginSoftwareEdit(sourceTab: ReceiveTab, note: String = "") {
        isHardwareInvoice = false
        returnTab = sourceTab
        this.note = note
    }

    fun beginHardwareEdit(note: String = "") {
        isHardwareInvoice = true
        returnTab = ReceiveTab.HARDWARE
        this.note = note
    }

    fun updateNote(text: String) = run { note = text }

    companion object {
        /** Keeps the edit across an activity recreation such as a dark mode or font scale change. */
        val Saver = listSaver<ReceiveInvoiceEditState, Any?>(
            save = { listOf(it.isHardwareInvoice, it.returnTab?.name, it.note) },
            restore = { saved ->
                ReceiveInvoiceEditState().apply {
                    isHardwareInvoice = saved[0] as Boolean
                    returnTab = (saved[1] as String?)?.let(ReceiveTab::valueOf)
                    note = saved[2] as String
                }
            },
        )
    }

    fun initialTab(hardwareWalletId: String?): ReceiveTab? =
        returnTab ?: ReceiveTab.HARDWARE.takeIf { hardwareWalletId != null || isHardwareInvoice }
}

@Composable
internal fun ReceivePassphrasePrompt(
    state: HwReceiveUiState,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!state.isPassphraseRequired) return

    HwPassphrasePromptSheet(
        isVerifying = state.isVerifyingPassphrase,
        onSubmit = onSubmit,
        onDismiss = onDismiss,
        bodyText = stringResource(R.string.hardware__passphrase_verify_address_text),
    )
}

sealed interface ReceiveRoute {
    sealed interface DeepLinkStart : ReceiveRoute

    sealed interface InternalOnly : ReceiveRoute

    @Serializable
    data object QR : DeepLinkStart

    @Serializable
    data object EditInvoice : DeepLinkStart

    @Serializable
    data object AddTag : DeepLinkStart

    @Serializable
    data object PaymentRequestRecipient : InternalOnly

    /** Opens the amount step for [publicKey], or for the recipient picked before when null. */
    @Serializable
    data class PaymentRequestAmount(val publicKey: String? = null) : InternalOnly

    @Serializable
    data object PaymentRequestDetails : InternalOnly

    @Serializable
    data object PaymentRequestSent : InternalOnly

    /** Proposes a subscription to a contact, through the request steps. */
    @Serializable
    data object SubscriptionRecipient : InternalOnly

    companion object {
        private val DEEP_LINK_STARTS: List<DeepLinkStart> = listOf(
            QR,
            EditInvoice,
            AddTag,
        )

        fun fromDeepLink(path: String): DeepLinkStart? =
            ScreenDeepLinks.matchStart(path, QR, DEEP_LINK_STARTS)
    }
}

internal fun ReceiveRoute.rootRoute(): ReceiveRoute = if (this is ReceiveRoute.DeepLinkStart) ReceiveRoute.QR else this

internal fun NavController.navigateToReceiveStart(startRoute: ReceiveRoute) {
    if (startRoute != startRoute.rootRoute()) navigateTo(startRoute)
}
