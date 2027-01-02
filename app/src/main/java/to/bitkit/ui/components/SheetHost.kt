package to.bitkit.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import to.bitkit.models.SamRockSetupRequest
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.ui.screens.wallets.receive.ReceiveRoute
import to.bitkit.ui.screens.wallets.receive.ReceiveTab
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.sheets.BackupRoute
import to.bitkit.ui.sheets.PinRoute
import to.bitkit.ui.sheets.SendRoute
import to.bitkit.ui.sheets.WidgetsRoute
import to.bitkit.ui.sheets.hardware.HardwareRoute
import to.bitkit.ui.theme.AppShapes
import to.bitkit.ui.theme.Colors
import java.util.UUID

enum class SheetSize { LARGE, MEDIUM, COMPACT, SMALL, CALENDAR; }

val DefaultSheetContainerColor = Color(0xFF141414) // Equivalent to White08 on a Black background

enum class SheetHandlePlacement {
    ScaffoldSlot,
    ContentOverlay,
}

/** Answering or ending a subscription, by request key or sent request ID. */
sealed interface SubscriptionRoute {
    val id: String

    data class Review(override val id: String) : SubscriptionRoute
    data class Success(override val id: String) : SubscriptionRoute
    data class Details(override val id: String) : SubscriptionRoute
    data class Cancel(override val id: String) : SubscriptionRoute
}

@Stable
sealed interface AllowanceRoute {
    /** Sets a new one, beside those [listed] on the screen it is added on, by ID. */
    data class Set(val listed: List<String>) : AllowanceRoute
    data class Review(val entryId: String) : AllowanceRoute
    data class Details(val entryId: String) : AllowanceRoute
}

@Stable
sealed interface Sheet {
    data class Send(
        val route: SendRoute = SendRoute.Recipient,
        val hardwareWalletId: String? = null,

        /** The contact's request it pays. */
        val request: PaykitIncomingRequest? = null,

        /** Whether it still waits for where and how [request] is paid. */
        val isPreparing: Boolean = false,

        /** Whether [request] is the first payment of a subscription the user just accepted. */
        val isFirstPayment: Boolean = false,
    ) : Sheet
    data class Receive(
        val route: ReceiveRoute = ReceiveRoute.QR,
        val initialTab: ReceiveTab? = null,
        val hardwareWalletId: String? = null,
        val presentationId: String = UUID.randomUUID().toString(),
    ) : Sheet

    data class CreateSubscription(val presentationId: String = UUID.randomUUID().toString()) : Sheet
    data class Subscription(
        val route: SubscriptionRoute,
        val presentationId: String = UUID.randomUUID().toString(),
    ) : Sheet

    /** Setting, answering or ending an Allowance. */
    data class Allowance(
        val route: AllowanceRoute,
        val presentationId: String = UUID.randomUUID().toString(),
    ) : Sheet

    /** The payment requests that wait for the user. */
    data object PaymentRequests : Sheet
    data class Pin(val route: PinRoute = PinRoute.Prompt()) : Sheet
    data object ChangePin : Sheet
    data object DisablePin : Sheet
    data class Backup(val route: BackupRoute = BackupRoute.ShowMnemonic) : Sheet
    data class Hardware(val route: HardwareRoute = HardwareRoute.Intro) : Sheet
    data class Widgets(val route: WidgetsRoute = WidgetsRoute.Gallery) : Sheet
    data object ActivityDateRangeSelector : Sheet
    data object ActivityTagSelector : Sheet
    data class LnurlAuth(val domain: String, val lnurl: String, val k1: String) : Sheet
    data object ForceTransfer : Sheet
    data object ConnectionClosed : Sheet
    data object TransferUnavailable : Sheet

    /** Starting contact payments again, as the settings open it. */
    data object ContactRestart : Sheet

    /**
     * The Wear OS watch: pairing it, its state, unpairing and erasing it. With [pairNodeId] the sheet opens on a
     * pairing with that connected watch, as from the prompt to pair it.
     */
    data class Watch(val pairNodeId: String? = null) : Sheet
    data class BTCPayConnection(
        val setup: SamRockSetupRequest,
        val isConnecting: Boolean = false,
        val errorText: String? = null,
    ) : Sheet
    data class QrScanner(
        val isPubkyScan: Boolean = false,
        val showBackButton: Boolean = true,
        /** Whether the scanner also takes payment requests over NFC and Bluetooth: only when it opens to pay. */
        val readsNearby: Boolean = false,
    ) : Sheet
    data class PubkyAuth(val authUrl: String) : Sheet

    data class TimedSheet(val type: TimedSheetType) : Sheet
}

/**@param priority Priority levels for timed sheets (higher number = higher priority)*/
enum class TimedSheetType(val priority: Int) {
    APP_UPDATE(priority = 6),
    CONTACT_RESTART(priority = 5),
    USDT(priority = 5),
    BACKUP(priority = 4),
    NOTIFICATIONS(priority = 3),
    NFC(priority = 2),
    QUICK_PAY(priority = 2),
    HIGH_BALANCE(priority = 1),
    WATCH_PAIR(priority = 1),
    WATCH_INSTALL(priority = 0),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SheetHost(
    shouldExpand: Boolean,
    modifier: Modifier = Modifier,
    onDismiss: () -> Unit = {},
    visibilityKey: Any? = null,
    onVisible: () -> Unit = {},
    dismissEnabled: Boolean = true,
    // Told as the sheet begins to close, before its animation and onDismiss, and when it opens again after all.
    onClosingChange: (Boolean) -> Unit = {},
    sheetHandlePlacement: SheetHandlePlacement = SheetHandlePlacement.ScaffoldSlot,
    sheetDragHandle: @Composable (() -> Unit)? = { SheetDragHandle() },
    scaffoldContainerColor: Color = MaterialTheme.colorScheme.surface,
    sheetContainerColor: Color = DefaultSheetContainerColor,
    sheetState: SheetState? = null,
    sheets: @Composable ColumnScope.() -> Unit,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val currentShouldExpand by rememberUpdatedState(shouldExpand)
    val resolvedSheetState = rememberSheetHostState(
        sheetState = sheetState,
        dismissEnabled = dismissEnabled,
        shouldExpand = shouldExpand,
        onClosingChange = onClosingChange,
    )
    val scaffoldState = rememberBottomSheetScaffoldState(
        bottomSheetState = resolvedSheetState,
    )
    var wasSheetVisible by remember { mutableStateOf(false) }
    var visibleKey by remember { mutableStateOf<Any?>(null) }

    LaunchedEffect(shouldExpand, visibilityKey) {
        if (shouldExpand) {
            scaffoldState.bottomSheetState.expand()
        } else {
            scaffoldState.bottomSheetState.hide()
        }
    }

    LaunchedEffect(scaffoldState.bottomSheetState.isVisible, visibilityKey) {
        if (scaffoldState.bottomSheetState.isVisible) {
            wasSheetVisible = true
            if (currentShouldExpand && visibleKey != visibilityKey) {
                visibleKey = visibilityKey
                onVisible()
            }
        } else if (wasSheetVisible) {
            val dismissedKey = visibleKey
            wasSheetVisible = false
            visibleKey = null
            if (dismissedKey == visibilityKey) onDismiss()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        BottomSheetScaffold(
            scaffoldState = scaffoldState,
            containerColor = scaffoldContainerColor,
            sheetPeekHeight = 0.dp,
            sheetShape = AppShapes.sheet,
            sheetContent = {
                when (sheetHandlePlacement) {
                    SheetHandlePlacement.ScaffoldSlot -> sheets()
                    SheetHandlePlacement.ContentOverlay -> OverlayHandleSheetContent(sheets)
                }
            },
            sheetDragHandle = when (sheetHandlePlacement) {
                SheetHandlePlacement.ScaffoldSlot -> {
                    sheetDragHandle
                }
                SheetHandlePlacement.ContentOverlay -> null
            },
            sheetContainerColor = sheetContainerColor,
            sheetContentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            content()

            // Dismiss on back
            BackHandler(enabled = scaffoldState.bottomSheetState.isVisible) {
                if (dismissEnabled) {
                    scope.launch {
                        scaffoldState.bottomSheetState.hide()
                    }
                }
            }

            Scrim(scaffoldState.bottomSheetState, enabled = dismissEnabled) {
                scope.launch {
                    val dismissBeforeVisible = !scaffoldState.bottomSheetState.isVisible &&
                        scaffoldState.bottomSheetState.targetValue != SheetValue.Hidden
                    scaffoldState.bottomSheetState.hide()
                    if (dismissBeforeVisible) onDismiss()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun rememberSheetHostState(
    sheetState: SheetState?,
    dismissEnabled: Boolean,
    shouldExpand: Boolean,
    onClosingChange: (Boolean) -> Unit,
): SheetState {
    val currentDismissEnabled by rememberUpdatedState(dismissEnabled)
    val currentShouldExpand by rememberUpdatedState(shouldExpand)
    val currentOnClosingChange by rememberUpdatedState(onClosingChange)
    var isHiding by remember { mutableStateOf(false) }
    return sheetState ?: rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = {
            val wasHiding = isHiding
            when (it) {
                // Asked as the sheet begins to hide and once more when it is off screen, where a no would keep it open.
                SheetValue.Hidden -> (isHiding || currentDismissEnabled || !currentShouldExpand)
                    .also { canHide -> isHiding = canHide }

                SheetValue.Expanded -> true.also { isHiding = false }
                SheetValue.PartiallyExpanded -> true
            }.also { if (isHiding != wasHiding) currentOnClosingChange(isHiding) }
        },
    )
}

@Composable
private fun OverlayHandleSheetContent(
    sheets: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            sheets()
        }

        SheetDragHandle(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .zIndex(1f)
        )
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun Scrim(
    bottomSheetState: SheetState,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val isBottomSheetVisible = bottomSheetState.targetValue != SheetValue.Hidden
    val scrimAlpha by animateFloatAsState(
        targetValue = if (isBottomSheetVisible) 0.5f else 0f,
        animationSpec = tween(durationMillis = 300),
        label = "sheetScrimAlpha"
    )
    if (scrimAlpha > 0f || isBottomSheetVisible) {
        val interactionModifier = if (enabled) {
            Modifier.clickableAlpha(pressedAlpha = 1f, onClick = onClick)
        } else {
            Modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Colors.Black.copy(alpha = scrimAlpha))
                .then(interactionModifier)
        )
    }
}
