package to.bitkit.wear.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.navigation.navigation
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.currentBackStackEntryAsState
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import to.bitkit.wear.ext.navigateTo
import to.bitkit.wear.ui.components.NfcReaderEffect
import to.bitkit.wear.ui.components.isAmbient
import to.bitkit.wear.ui.screens.activity.ActivityDetailScreen
import to.bitkit.wear.ui.screens.activity.ActivityViewModel
import to.bitkit.wear.ui.screens.home.HomeScreen
import to.bitkit.wear.ui.screens.onboarding.OnboardingScreen
import to.bitkit.wear.ui.screens.pair.PairScreen
import to.bitkit.wear.ui.screens.receive.ReceiveQrScreen
import to.bitkit.wear.ui.screens.removed.WalletRemovedScreen
import to.bitkit.wear.ui.screens.restore.RestoreChecksumScreen
import to.bitkit.wear.ui.screens.restore.RestoreEffect
import to.bitkit.wear.ui.screens.restore.RestorePassphraseScreen
import to.bitkit.wear.ui.screens.restore.RestoreStartScreen
import to.bitkit.wear.ui.screens.restore.RestoreViewModel
import to.bitkit.wear.ui.screens.restore.RestoreWordScreen
import to.bitkit.wear.ui.screens.send.SendScreen
import to.bitkit.wear.ui.screens.send.TagRefusedScreen
import to.bitkit.wear.ui.screens.settings.AboutScreen
import to.bitkit.wear.ui.screens.unsupported.UnsupportedScreen
import to.bitkit.wear.utils.Logger

@Composable
fun WearNavHost(
    startRoute: String,
    launchRequest: LaunchRequest?,
    onLaunchRequestHandle: () -> Unit,
    modifier: Modifier = Modifier,
    isSendUnderWay: () -> Boolean = { false },
    onTagRead: (tagTexts: List<String>) -> Unit = {},
) {
    val navController = rememberSwipeDismissableNavController()
    var isRestoreSaving by remember { mutableStateOf(false) }
    var isSending by remember { mutableStateOf(false) }
    var pairRequests by remember { mutableIntStateOf(0) }
    val currentOnLaunchRequestHandle by rememberUpdatedState(onLaunchRequestHandle)
    val currentIsSendUnderWay by rememberUpdatedState(isSendUnderWay)
    LaunchedEffect(launchRequest) {
        val request = launchRequest ?: return@LaunchedEffect
        currentOnLaunchRequestHandle()
        // A send under way keeps its screen: leaving it would hide the outcome of a payment that may have gone out.
        // The process is asked too, as the screen's own state follows a send that just started by a frame.
        if (isSending || currentIsSendUnderWay()) {
            Logger.info("Dropped launch request '${request::class.simpleName}' during a send", context = TAG)
            return@LaunchedEffect
        }
        // The Pair screen already shows, perhaps on the end of the last pairing: it takes the request itself.
        if (request is LaunchRequest.Pair && navController.currentBackStackEntry?.destination?.route == Routes.PAIR) {
            pairRequests++
            return@LaunchedEffect
        }
        navController.showLaunchRequest(request)
    }
    // Paying comes first: every screen reads a tapped payment tag (see NfcReaderEffect), except the receive QR, which
    // offers the watch's own tag that reader mode would pause. The always-on screen does not read.
    val route = navController.currentBackStackEntryAsState().value?.destination?.route
    NfcReaderEffect(onRead = onTagRead, enabled = route != null && route != Routes.RECEIVE_QR && !isAmbient())
    SwipeDismissableNavHost(
        navController = navController,
        startDestination = startRoute,
        userSwipeEnabled = !isRestoreSaving && !isSending,
        modifier = modifier
    ) {
        composable(Routes.ONBOARDING) {
            OnboardingScreen(
                onRestoreClick = { navController.navigateTo(Routes.RESTORE) },
                onWalletFind = { navController.navigateClearingBackStack(Routes.HOME) },
            )
        }
        restore(navController, onSavingChange = { isRestoreSaving = it })
        composable(Routes.WALLET_REMOVED) {
            WalletRemovedScreen(onConfirm = { navController.navigateClearingBackStack(Routes.ONBOARDING) })
        }
        composable(Routes.HOME) {
            HomeScreen(
                onReceiveClick = { navController.navigateTo(Routes.RECEIVE_QR) },
                onPaymentClick = { navController.navigateTo(Routes.activityDetail(it)) },
                onAboutClick = { navController.navigateTo(Routes.ABOUT) },
                onWalletRemove = { navController.navigateClearingBackStack(Routes.ONBOARDING) },
                onSeedKeyLoss = { navController.navigateClearingBackStack(Routes.WALLET_REMOVED) },
            )
        }
        composable(Routes.ABOUT) {
            AboutScreen()
        }
        composable(Routes.RECEIVE_QR) {
            ReceiveQrScreen()
        }
        composable(
            route = Routes.SEND,
            arguments = listOf(
                navArgument(Routes.SEND_INPUT) { type = NavType.StringType },
                navArgument(Routes.SEND_PAUSES) {
                    type = NavType.LongType
                    defaultValue = 0L
                },
            ),
        ) {
            SendScreen(
                onClose = { navController.popBackStack(Routes.SEND, inclusive = true) },
                onBusyChange = { isSending = it },
            )
        }
        composable(Routes.TAG_REFUSED) {
            TagRefusedScreen(onClose = { navController.popBackStack(Routes.TAG_REFUSED, inclusive = true) })
        }
        composable(
            route = Routes.ACTIVITY_DETAIL,
            arguments = listOf(navArgument(Routes.ACTIVITY_PAYMENT_ID) { type = NavType.StringType }),
        ) {
            val homeEntry = remember(it) { navController.getBackStackEntry(Routes.HOME) }
            ActivityDetailScreen(
                paymentId = it.arguments?.getString(Routes.ACTIVITY_PAYMENT_ID).orEmpty(),
                viewModel = hiltViewModel<ActivityViewModel>(homeEntry),
            )
        }
        composable(Routes.UNSUPPORTED) {
            UnsupportedScreen()
        }
        composable(Routes.PAIR) {
            PairScreen(
                pairRequests = pairRequests,
                onClose = { navController.popBackStack(Routes.PAIR, inclusive = true) },
                onWalletReceive = { navController.navigateClearingBackStack(Routes.HOME) },
            )
        }
    }
}

private fun NavGraphBuilder.restore(
    navController: NavController,
    onSavingChange: (Boolean) -> Unit,
) {
    navigation(startDestination = Routes.RESTORE_START, route = Routes.RESTORE) {
        composable(Routes.RESTORE_START) {
            RestoreStartScreen(viewModel = restoreViewModel(navController, it))
        }
        composable(
            route = Routes.RESTORE_WORD,
            arguments = listOf(navArgument(Routes.RESTORE_WORD_INDEX) { type = NavType.IntType }),
        ) {
            RestoreWordScreen(
                index = it.arguments?.getInt(Routes.RESTORE_WORD_INDEX) ?: 0,
                viewModel = restoreViewModel(navController, it),
            )
        }
        composable(Routes.RESTORE_CHECKSUM) {
            restoreViewModel(navController, it)
            RestoreChecksumScreen(
                onReviewClick = { navController.showRestoreWord(0) },
            )
        }
        composable(Routes.RESTORE_PASSPHRASE) {
            RestorePassphraseScreen(
                viewModel = restoreViewModel(navController, it),
                onSavingChange = onSavingChange,
            )
        }
    }
}

@Composable
private fun restoreViewModel(navController: NavController, entry: NavBackStackEntry): RestoreViewModel {
    val graphEntry = remember(entry) { navController.getBackStackEntry(Routes.RESTORE) }
    val viewModel = hiltViewModel<RestoreViewModel>(graphEntry)
    LaunchedEffect(viewModel, navController) {
        viewModel.effects.collect {
            when (it) {
                RestoreEffect.ShowStart -> navController.popBackStack(Routes.RESTORE_START, inclusive = false)
                is RestoreEffect.ShowWord -> navController.showRestoreWord(it.index)
                RestoreEffect.ShowChecksumError -> navController.navigateTo(Routes.RESTORE_CHECKSUM)
                RestoreEffect.ShowPassphrase -> navController.navigateTo(Routes.RESTORE_PASSPHRASE)
                RestoreEffect.Restored -> navController.navigateClearingBackStack(Routes.HOME)
            }
        }
    }
    return viewModel
}

private fun NavController.showRestoreWord(index: Int) {
    val current = currentBackStackEntry
    val isShown = current?.destination?.route == Routes.RESTORE_WORD &&
        current.arguments?.getInt(Routes.RESTORE_WORD_INDEX) == index
    if (isShown) return
    navigateTo(Routes.restoreWord(index)) {
        if (index == 0) popUpTo(Routes.RESTORE_START)
    }
}

/**
 * Opens what [request] asks for above Home: the send flow of a deeplink or a tapped tag, the tile's receive QR, the
 * refusal of a tag the watch does not take, or the pairing with the phone. Without a wallet,
 * or outside Home's back stack, such as during the restore, the request is dropped; the caller drops it while a send
 * is under way.
 */
private fun NavController.showLaunchRequest(request: LaunchRequest) {
    if (request is LaunchRequest.Pair) {
        showPair()
        return
    }
    val hasHome = runCatching { getBackStackEntry(Routes.HOME) }.isSuccess
    if (!hasHome) {
        Logger.info("Dropped launch request '${request::class.simpleName}' outside home", context = TAG)
        return
    }
    popBackStack(Routes.HOME, inclusive = false)
    when (request) {
        is LaunchRequest.Send -> navigateTo(Routes.send(request.input, request.pausesAtArrival))
        LaunchRequest.Receive -> navigateTo(Routes.RECEIVE_QR)
        LaunchRequest.TagRefused -> navigateTo(Routes.TAG_REFUSED)
        LaunchRequest.Pair -> Unit
    }
}

/**
 * Opens the Pair screen above Home, or above onboarding for a watch without a wallet, which is how it receives one.
 * Anywhere else, such as during the restore, the request is dropped. This is the only way to the Pair screen: the
 * watch never starts a pairing, the phone does and asks for it.
 */
private fun NavController.showPair() {
    val route = currentBackStackEntry?.destination?.route
    val hasHome = runCatching { getBackStackEntry(Routes.HOME) }.isSuccess
    if (!canShowPair(route, hasHome)) {
        Logger.info("Dropped the pair request outside home and onboarding", context = TAG)
        return
    }
    if (hasHome) popBackStack(Routes.HOME, inclusive = false)
    navigateTo(Routes.PAIR)
}

/**
 * Whether the phone's pair request may open the Pair screen: above Home, [hasHome] in the back stack, or on
 * onboarding, the screen [route] of a watch without a wallet.
 */
internal fun canShowPair(route: String?, hasHome: Boolean): Boolean = hasHome || route == Routes.ONBOARDING

private const val TAG = "WearNavHost"

/** Navigates to [route] as the only screen, so swiping back leaves the app instead of returning. */
fun NavController.navigateClearingBackStack(route: String) {
    navigateTo(route) { popUpTo(graph.id) { inclusive = true } }
}
