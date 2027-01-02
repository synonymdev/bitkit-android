package to.bitkit.ui.screens.wallets.usdt

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synonym.bitkitcore.UsdtDepositAddress
import com.synonym.bitkitcore.UsdtDepositDetail
import com.synonym.bitkitcore.UsdtDepositNetwork
import com.synonym.bitkitcore.usdtFormatAmount
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentMapOf
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.repositories.UsdtWalletState
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SendCell
import to.bitkit.ui.components.UsdtAmountHeader
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.usdDisplayAmount
import to.bitkit.ui.components.usdtOverviewAmount
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.wallets.activity.components.CustomTabRowWithSpacing
import to.bitkit.ui.screens.wallets.receive.ReceiveTab
import to.bitkit.ui.shared.modifiers.swipeToChangeTab
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.Transitions
import java.util.Locale

@Composable
internal fun ColumnScope.UsdtDepositReceiveScreen(
    viewModel: UsdtViewModel,
    tabs: ImmutableList<ReceiveTab>,
    onSelectTab: (ReceiveTab) -> Unit,
    tabLabels: ImmutableMap<ReceiveTab, String> = persistentMapOf(),
    onBack: () -> Unit,
    onBlockingChange: (Boolean) -> Unit,
    deposits: UsdtDepositViewModel = hiltViewModel(),
    onContacts: (() -> Unit)? = null,
) {
    val wallet by viewModel.wallet.collectAsStateWithLifecycle()
    val walletUi by viewModel.state.collectAsStateWithLifecycle()
    val state by deposits.state.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(ReceivePage.ADDRESS) }
    var amount by rememberSaveable { mutableStateOf("") }
    var draftAmount by rememberSaveable { mutableStateOf("") }
    var feesShownFor by rememberSaveable { mutableStateOf<String?>(null) }
    val app = appViewModel
    val back = {
        if (!state.busy) {
            when (page) {
                ReceivePage.FEES -> {
                    deposits.selectNetwork(state.network)
                    page = ReceivePage.AMOUNT
                }
                ReceivePage.AMOUNT -> {
                    draftAmount = amount
                    if (state.network != null && state.address == null) deposits.selectNetwork(null)
                    page = ReceivePage.ADDRESS
                }
                ReceivePage.NETWORKS -> page = ReceivePage.ADDRESS
                ReceivePage.ADDRESS -> onBack()
            }
        }
    }
    LaunchedEffect(state.busy) { onBlockingChange(state.busy) }
    DisposableEffect(Unit) { onDispose { onBlockingChange(false) } }
    LaunchedEffect(state.address) {
        val address = state.address?.address
        when {
            // The app can restore the page without the address it was for.
            address == null -> if (page == ReceivePage.FEES) page = ReceivePage.ADDRESS
            // Only a new address, not one shown before the contacts were opened.
            address != feesShownFor -> page = ReceivePage.FEES
        }
        feesShownFor = address
    }
    UsdtRefreshEffect(viewModel, receiving = true, onReceived = { !state.busy })
    BackHandler(onBack = back)
    AnimatedContent(
        targetState = ShownPage(page, state, if (page == ReceivePage.AMOUNT) draftAmount else amount),
        contentKey = { it.page },
        transitionSpec = {
            if (targetState.page > initialState.page) {
                Transitions.defaultEnter togetherWith Transitions.defaultExit
            } else {
                ContentTransform(Transitions.defaultPopEnter, Transitions.defaultPopExit, targetContentZIndex = -1f)
            }
        },
        label = "UsdtReceivePage",
        modifier = Modifier.weight(1f)
    ) { shown ->
        val target = shown.page
        val isCurrent = { target == page }
        Column(modifier = Modifier.fillMaxSize().background(Colors.Gray7).padding(horizontal = 16.dp)) {
            SheetTopBar(
                titleText = stringResource(
                    when (target) {
                        ReceivePage.ADDRESS -> R.string.usdt__receive_title
                        ReceivePage.NETWORKS -> R.string.usdt__receive_network_title
                        ReceivePage.AMOUNT -> R.string.usdt__receive_amount_title
                        ReceivePage.FEES -> R.string.usdt__receive_fees_title
                    }
                ),
                onBack = whenCurrent(isCurrent, back).takeIf { target != ReceivePage.ADDRESS },
                action = if (target == ReceivePage.ADDRESS && onContacts != null) {
                    {
                        IconButton(onClick = whenCurrent(isCurrent, onContacts)) {
                            Icon(
                                painterResource(R.drawable.ic_users),
                                stringResource(R.string.wallet__payment_request_choose_recipient)
                            )
                        }
                    }
                } else {
                    null
                },
            )
            VerticalSpacer(
                if (target == ReceivePage.NETWORKS || target == ReceivePage.AMOUNT) 8.dp else 16.dp
            )
            if (target == ReceivePage.ADDRESS) {
                CustomTabRowWithSpacing(
                    tabs = tabs,
                    currentTabIndex = tabs.indexOf(ReceiveTab.USDT),
                    labelOverrides = tabLabels,
                    onTabChange = whenCurrentOf(isCurrent, onSelectTab)
                )
                VerticalSpacer(16.dp)
            }
            walletUi.error?.let { BodyS(stringResource(it), color = Colors.Brand) }
            val tabIndex = tabs.indexOf(ReceiveTab.USDT)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .then(
                        if (target == ReceivePage.ADDRESS) {
                            Modifier.swipeToChangeTab(
                                tabIndex,
                                tabs.size,
                                whenCurrentOf(isCurrent) { onSelectTab(tabs[it]) },
                                wrapAround = true,
                            )
                        } else {
                            Modifier
                        }
                    )
            ) {
                UsdtDepositReceiveContent(
                    page = target,
                    onPage = whenCurrentOf(isCurrent) { page = it },
                    wallet = wallet,
                    receiveError = walletUi.refreshError,
                    state = shown.state,
                    amount = shown.amount,
                    onNetwork = whenCurrentOf(isCurrent) {
                        if (state.network != it) {
                            amount = ""
                            draftAmount = ""
                            deposits.selectNetwork(it)
                        }
                        page = if (it == null || state.address != null && state.network == it) {
                            ReceivePage.ADDRESS
                        } else {
                            ReceivePage.AMOUNT
                        }
                    },
                    onAmount = whenCurrentOf(isCurrent) {
                        if (draftAmount != it) deposits.clearError()
                        draftAmount = it
                    },
                    onCreate = whenCurrent(isCurrent) {
                        if (state.network == null) {
                            amount = draftAmount
                            page = ReceivePage.ADDRESS
                        } else {
                            deposits.prepare(draftAmount)
                        }
                    },
                    onHistory = { app?.navigateToUsdtDeposits() },
                    onRefresh = whenCurrent(isCurrent) {
                        draftAmount = if (state.network == null) amount else draftAmount
                        deposits.selectNetwork(state.network)
                        page = ReceivePage.AMOUNT
                    },
                )
            }
        }
    }
}

@Composable
internal fun ColumnScope.UsdtDepositReceiveContent(
    page: ReceivePage,
    onPage: (ReceivePage) -> Unit,
    wallet: UsdtWalletState,
    receiveError: Int?,
    state: DepositUiState,
    amount: String,
    onNetwork: (UsdtDepositNetwork?) -> Unit,
    onAmount: (String) -> Unit,
    onCreate: () -> Unit,
    onHistory: () -> Unit,
    onRefresh: () -> Unit,
) {
    when (page) {
        ReceivePage.NETWORKS -> NetworkSelector(state, onNetwork, onHistory)
        ReceivePage.AMOUNT -> UsdtReceiveAmountContent(
            amount,
            state.network == null,
            state.busy,
            state.error,
            state.amountLimits,
            onAmount,
            onCreate
        )
        ReceivePage.FEES -> {
            FeeEstimate(state.address, onContinue = { onPage(ReceivePage.ADDRESS) })
        }
        ReceivePage.ADDRESS -> {
            val atomic = runCatching { PaykitAmount.parseInput(PaykitAsset.USDT, amount).atomic }.getOrNull()
            val uri = if (atomic == null) wallet.receiveUri else wallet.receiveUri + "&uint256=$atomic"
            UsdtReceiveContent(
                address = state.address?.address ?: wallet.address,
                uri = state.address?.uri ?: uri,
                nearbyRequest = usdtNearbyRequest(depositUri = state.address?.uri, receiveUri = uri),
                error = receiveError,
                network = state.network?.label ?: "Arbitrum One",
                amount = state.address?.let { usdtFormatAmount(it.amount) }
                    ?: atomic?.let { usdtFormatAmount(it) }.orEmpty(),
                onEdit = onRefresh,
                onNetwork = { onPage(ReceivePage.NETWORKS) },
            )
        }
    }
}

@Composable
private fun ColumnScope.FeeEstimate(address: UsdtDepositAddress?, onContinue: () -> Unit) {
    if (address == null) return
    UsdtAmountHeader(usdtFormatAmount(address.amount), displayAmount = usdtOverviewAmount(address.amount))
    VerticalSpacer(24.dp)
    BodyM(stringResource(R.string.usdt__deposit_fee_note), color = Colors.White64, letterSpacing = 0.sp)
    VerticalSpacer(24.dp)
    EstimateRow(
        stringResource(R.string.usdt__receive_fee),
        if (address.amount >= address.estimatedReceived) {
            usdtOverviewAmount(address.amount - address.estimatedReceived)
        } else {
            "—"
        }
    )
    EstimateRow(stringResource(R.string.usdt__receive_estimate), usdtOverviewAmount(address.estimatedReceived))
    FillHeight()
    PrimaryButton(
        stringResource(R.string.common__continue),
        onClick = onContinue,
        textStyle = UsdtDetailStyles.Body,
        modifier = Modifier.testTag("UsdtReceiveFeesContinue")
    )
}

internal enum class ReceivePage { ADDRESS, NETWORKS, AMOUNT, FEES }

private fun whenCurrent(isCurrent: () -> Boolean, block: () -> Unit): () -> Unit = { if (isCurrent()) block() }

private fun <T> whenCurrentOf(isCurrent: () -> Boolean, block: (T) -> Unit): (T) -> Unit = {
    if (isCurrent()) block(it)
}

private data class ShownPage(val page: ReceivePage, val state: DepositUiState, val amount: String)

@Composable
private fun ColumnScope.NetworkSelector(
    state: DepositUiState,
    onNetwork: (UsdtDepositNetwork?) -> Unit,
    onHistory: () -> Unit,
) {
    val density = LocalDensity.current
    var footerHeight by remember { mutableStateOf(0.dp) }
    Box(modifier = Modifier.weight(1f)) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = footerHeight)
        ) {
            UsdtNetworkRow("Arbitrum One", state.network == null, onClick = { onNetwork(null) })
            state.networks.forEach { item ->
                UsdtNetworkRow(item.label, state.network == item, onClick = { onNetwork(item) })
            }
            BodyS(
                stringResource(R.string.usdt__receive_network_note),
                color = Colors.White64,
                letterSpacing = 0.sp,
                modifier = Modifier.padding(vertical = 16.dp)
            )
            UsdtCoinIllustration(modifier = Modifier.align(Alignment.CenterHorizontally))
            state.error?.let { BodyS(stringResource(it), color = Colors.White64) }
        }
        if (Env.usdtDepositsUrl != null) {
            Column(
                modifier = Modifier.align(Alignment.BottomCenter)
                    .onSizeChanged { footerHeight = with(density) { it.height.toDp() } }
            ) {
                VerticalSpacer(16.dp)
                PrimaryButton(
                    stringResource(R.string.usdt__deposit_history),
                    onClick = onHistory,
                    textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
                    modifier = Modifier.testTag("UsdtDepositHistory")
                )
            }
        }
    }
}

@Composable
private fun EstimateRow(title: String, value: String) {
    SendCell(caption = title, captionStyle = UsdtDetailStyles.Caption, dividerSpacing = 24.dp) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            BodySSB("± $", color = Colors.White64, style = UsdtDetailStyles.Value)
            BodySSB(value, style = UsdtDetailStyles.Body)
        }
    }
    VerticalSpacer(24.dp)
}

internal val UsdtDepositNetwork.label: String
    get() = when (this) {
        UsdtDepositNetwork.ETHEREUM -> "Ethereum"
        UsdtDepositNetwork.SOLANA -> "Solana"
        UsdtDepositNetwork.POLYGON -> "Polygon"
        UsdtDepositNetwork.BSC -> "BNB Smart Chain"
        UsdtDepositNetwork.BASE -> "Base"
        UsdtDepositNetwork.TRON -> "Tron"
    }
internal fun String.depositNetwork(): UsdtDepositNetwork? =
    UsdtDepositNetwork.entries.firstOrNull { it.name.equals(this, ignoreCase = true) }
internal fun String.usdCents(locale: Locale = Locale.getDefault()): String = toULongOrNull()?.let {
    "$" + usdDisplayAmount(it, locale)
} ?: "—"
internal fun depositStatus(status: String, code: String?): Int = when (status) {
    "completed" -> R.string.usdt__confirmed
    "refunded" -> R.string.usdt__deposit_refunded
    "refunding", "refund_requested" -> if (code == null || code == "standing_refund_pending") {
        R.string.usdt__deposit_refunding
    } else {
        R.string.usdt__deposit_needs_attention
    }
    "pending", "processing", "funded", "confirming", "swapping", "bridging", "delivering" -> {
        if (code == null) R.string.usdt__pending else R.string.usdt__deposit_needs_attention
    }
    else -> R.string.usdt__deposit_needs_attention
}

internal val UsdtDepositDetail.statusCode: String?
    get() = if (order != null) order?.code else deposit.code

internal fun UsdtDepositDetail.statusResource(): Int = depositStatus(order?.status ?: deposit.status, statusCode)

/**
 * The request offered to nearby phones on USDT Receive. Nearby phones pay USDT on Arbitrum only, so a deposit
 * address on another network is not offered.
 */
internal fun usdtNearbyRequest(depositUri: String?, receiveUri: String): String? =
    receiveUri.takeIf { depositUri == null && it.isNotEmpty() }
