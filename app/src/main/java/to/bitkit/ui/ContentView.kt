
package to.bitkit.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavOptionsBuilder
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.synonym.bitkitcore.Activity
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import to.bitkit.R
import to.bitkit.appwidget.AppWidgetRefreshReason
import to.bitkit.appwidget.appWidgetRefreshScheduler
import to.bitkit.env.Env
import to.bitkit.ext.filterOpen
import to.bitkit.ext.rawId
import to.bitkit.ext.walletId
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.HwWalletBalance
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PubkyContactLink
import to.bitkit.models.Toast
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.LightningState
import to.bitkit.services.paykit.toSubscription
import to.bitkit.ui.Routes.ExternalConnection
import to.bitkit.ui.components.AllowanceRoute
import to.bitkit.ui.components.AuthCheckScreen
import to.bitkit.ui.components.BottomSheetOverlayHost
import to.bitkit.ui.components.BottomSheetOverlayState
import to.bitkit.ui.components.DefaultSheetContainerColor
import to.bitkit.ui.components.DrawerMenu
import to.bitkit.ui.components.PayContactAgainDialog
import to.bitkit.ui.components.PaymentAuthorizationHost
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.components.SheetDragHandle
import to.bitkit.ui.components.SheetHandlePlacement
import to.bitkit.ui.components.SheetHost
import to.bitkit.ui.components.SubscriptionRoute
import to.bitkit.ui.components.TabBar
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.ui.onboarding.InitializingWalletView
import to.bitkit.ui.onboarding.WalletConnectionRecoveryView
import to.bitkit.ui.onboarding.WalletRestoreErrorView
import to.bitkit.ui.onboarding.WalletRestoreSuccessView
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.screens.common.ComingSoonScreen
import to.bitkit.ui.screens.contacts.AddContactScreen
import to.bitkit.ui.screens.contacts.AddContactViewModel
import to.bitkit.ui.screens.contacts.ContactActivityScreen
import to.bitkit.ui.screens.contacts.ContactActivityViewModel
import to.bitkit.ui.screens.contacts.ContactDetailScreen
import to.bitkit.ui.screens.contacts.ContactDetailViewModel
import to.bitkit.ui.screens.contacts.ContactImportOverviewScreen
import to.bitkit.ui.screens.contacts.ContactImportOverviewViewModel
import to.bitkit.ui.screens.contacts.ContactImportSelectScreen
import to.bitkit.ui.screens.contacts.ContactImportSelectViewModel
import to.bitkit.ui.screens.contacts.ContactScanDialog
import to.bitkit.ui.screens.contacts.ContactsIntroScreen
import to.bitkit.ui.screens.contacts.ContactsScreen
import to.bitkit.ui.screens.contacts.ContactsViewModel
import to.bitkit.ui.screens.contacts.EditContactScreen
import to.bitkit.ui.screens.contacts.EditContactViewModel
import to.bitkit.ui.screens.contacts.shouldDiscardPendingImport
import to.bitkit.ui.screens.paymentrequests.IncomingPaymentRequestDetailsScreen
import to.bitkit.ui.screens.paymentrequests.PaymentRequestsScreen
import to.bitkit.ui.screens.paymentrequests.PaymentRequestsSheet
import to.bitkit.ui.screens.profile.AuthorizedAppsScreen
import to.bitkit.ui.screens.profile.AuthorizedAppsViewModel
import to.bitkit.ui.screens.profile.CreateProfileScreen
import to.bitkit.ui.screens.profile.CreateProfileViewModel
import to.bitkit.ui.screens.profile.EditProfileScreen
import to.bitkit.ui.screens.profile.EditProfileViewModel
import to.bitkit.ui.screens.profile.PayContactsScreen
import to.bitkit.ui.screens.profile.PayContactsViewModel
import to.bitkit.ui.screens.profile.ProfileIntroScreen
import to.bitkit.ui.screens.profile.ProfileScreen
import to.bitkit.ui.screens.profile.ProfileViewModel
import to.bitkit.ui.screens.profile.PubkyAuthApprovalSheet
import to.bitkit.ui.screens.profile.PubkyChoiceScreen
import to.bitkit.ui.screens.profile.PubkyChoiceViewModel
import to.bitkit.ui.screens.recovery.RecoveryMnemonicScreen
import to.bitkit.ui.screens.recovery.RecoveryModeScreen
import to.bitkit.ui.screens.settings.DevSettingsScreen
import to.bitkit.ui.screens.settings.FeeSettingsScreen
import to.bitkit.ui.screens.settings.LdkDebugScreen
import to.bitkit.ui.screens.settings.LegacyRnRecoveryScreen
import to.bitkit.ui.screens.settings.ProbingToolScreen
import to.bitkit.ui.screens.settings.VssDebugScreen
import to.bitkit.ui.screens.shop.ShopIntroScreen
import to.bitkit.ui.screens.shop.pubkyMarket.openPubkyMarket
import to.bitkit.ui.screens.shop.shopDiscover.ShopDiscoverScreen
import to.bitkit.ui.screens.shop.shopWebView.ShopWebViewScreen
import to.bitkit.ui.screens.subscriptions.AllowanceSheet
import to.bitkit.ui.screens.subscriptions.CreateSubscriptionSheet
import to.bitkit.ui.screens.subscriptions.SubscriptionDetailScreen
import to.bitkit.ui.screens.subscriptions.SubscriptionSheet
import to.bitkit.ui.screens.subscriptions.SubscriptionsScreen
import to.bitkit.ui.screens.subscriptions.SubscriptionsViewModel
import to.bitkit.ui.screens.transfer.FundingScreen
import to.bitkit.ui.screens.transfer.SavingsAdvancedScreen
import to.bitkit.ui.screens.transfer.SavingsAvailabilityScreen
import to.bitkit.ui.screens.transfer.SavingsConfirmScreen
import to.bitkit.ui.screens.transfer.SavingsIntroScreen
import to.bitkit.ui.screens.transfer.SavingsProgressScreen
import to.bitkit.ui.screens.transfer.SettingUpScreen
import to.bitkit.ui.screens.transfer.SparkFundingViewModel
import to.bitkit.ui.screens.transfer.SpendingAmountScreen
import to.bitkit.ui.screens.transfer.SpendingConfirmScreen
import to.bitkit.ui.screens.transfer.SpendingIntroScreen
import to.bitkit.ui.screens.transfer.TransferIntroScreen
import to.bitkit.ui.screens.transfer.TransferLearnMoreScreen
import to.bitkit.ui.screens.transfer.external.ExternalAmountScreen
import to.bitkit.ui.screens.transfer.external.ExternalConfirmScreen
import to.bitkit.ui.screens.transfer.external.ExternalConnectionScreen
import to.bitkit.ui.screens.transfer.external.ExternalNodeViewModel
import to.bitkit.ui.screens.transfer.external.ExternalSuccessScreen
import to.bitkit.ui.screens.transfer.external.LnurlChannelScreen
import to.bitkit.ui.screens.transfer.hardware.SpendingHwSignScreen
import to.bitkit.ui.screens.transfer.hardware.SpendingHwSignedScreen
import to.bitkit.ui.screens.trezor.TrezorScreen
import to.bitkit.ui.screens.wallets.HardwareWalletScreen
import to.bitkit.ui.screens.wallets.HomeScreen
import to.bitkit.ui.screens.wallets.SavingsWalletScreen
import to.bitkit.ui.screens.wallets.SpendingWalletScreen
import to.bitkit.ui.screens.wallets.activity.ActivityAssignContactScreen
import to.bitkit.ui.screens.wallets.activity.ActivityDetailScreen
import to.bitkit.ui.screens.wallets.activity.ActivityExploreScreen
import to.bitkit.ui.screens.wallets.activity.AllActivityScreen
import to.bitkit.ui.screens.wallets.activity.DateRangeSelectorSheet
import to.bitkit.ui.screens.wallets.activity.TagSelectorSheet
import to.bitkit.ui.screens.wallets.receive.ReceiveRoute
import to.bitkit.ui.screens.wallets.receive.ReceiveSheet
import to.bitkit.ui.screens.wallets.send.HwSendViewModel
import to.bitkit.ui.screens.wallets.suggestion.BuyIntroScreen
import to.bitkit.ui.screens.wallets.usdt.UsdtDepositsScreen
import to.bitkit.ui.screens.wallets.usdt.UsdtWalletScreen
import to.bitkit.ui.screens.widgets.WidgetsIntroScreen
import to.bitkit.ui.settings.BackupSettingsScreen
import to.bitkit.ui.settings.LanguageSettingsScreen
import to.bitkit.ui.settings.LogDetailScreen
import to.bitkit.ui.settings.LogsScreen
import to.bitkit.ui.settings.SettingsScreen
import to.bitkit.ui.settings.advanced.AddressTypePreferenceScreen
import to.bitkit.ui.settings.advanced.AddressViewerScreen
import to.bitkit.ui.settings.advanced.CoinSelectPreferenceScreen
import to.bitkit.ui.settings.advanced.ElectrumConfigScreen
import to.bitkit.ui.settings.advanced.RgsServerScreen
import to.bitkit.ui.settings.advanced.WatchOnlyAccountsScreen
import to.bitkit.ui.settings.appStatus.AppStatusScreen
import to.bitkit.ui.settings.backgroundPayments.BackgroundPaymentsIntroScreen
import to.bitkit.ui.settings.backgroundPayments.BackgroundPaymentsSettings
import to.bitkit.ui.settings.backups.ResetAndRestoreScreen
import to.bitkit.ui.settings.general.DefaultUnitSettingsScreen
import to.bitkit.ui.settings.general.HardwareWalletsSettingsScreen
import to.bitkit.ui.settings.general.LocalCurrencySettingsScreen
import to.bitkit.ui.settings.general.TagsSettingsScreen
import to.bitkit.ui.settings.general.WidgetsSettingsScreen
import to.bitkit.ui.settings.lightning.ChannelDetailScreen
import to.bitkit.ui.settings.lightning.CloseConnectionScreen
import to.bitkit.ui.settings.lightning.LightningConnectionsScreen
import to.bitkit.ui.settings.lightning.LightningConnectionsViewModel
import to.bitkit.ui.settings.lightning.SparkDetailScreen
import to.bitkit.ui.settings.lightning.SparkExitConfirmScreen
import to.bitkit.ui.settings.lightning.SparkExitFeeBumpScreen
import to.bitkit.ui.settings.lightning.SparkExitFundingScreen
import to.bitkit.ui.settings.lightning.SparkExitIntroScreen
import to.bitkit.ui.settings.lightning.SparkExitPayScreen
import to.bitkit.ui.settings.lightning.SparkExitProgressScreen
import to.bitkit.ui.settings.lightning.SparkExitQuoteScreen
import to.bitkit.ui.settings.lightning.SparkExitStartedEffect
import to.bitkit.ui.settings.lightning.SparkExitViewModel
import to.bitkit.ui.settings.pin.PinManagementScreen
import to.bitkit.ui.settings.quickPay.QuickPayIntroScreen
import to.bitkit.ui.settings.quickPay.QuickPaySettingsScreen
import to.bitkit.ui.settings.quickPay.QuickPaySettingsViewModel
import to.bitkit.ui.settings.support.ReportIssueResultScreen
import to.bitkit.ui.settings.support.ReportIssueScreen
import to.bitkit.ui.settings.support.SupportScreen
import to.bitkit.ui.settings.transactionSpeed.CustomFeeSettingsScreen
import to.bitkit.ui.settings.transactionSpeed.TransactionSpeedSettingsScreen
import to.bitkit.ui.shared.util.presentationViewModelStores
import to.bitkit.ui.shared.util.rememberViewModelStoreOwner
import to.bitkit.ui.sheets.BTCPayConnectionSheet
import to.bitkit.ui.sheets.BackgroundPaymentsIntroSheet
import to.bitkit.ui.sheets.BackupRoute
import to.bitkit.ui.sheets.BackupSheet
import to.bitkit.ui.sheets.CancelContactPaymentOnLeave
import to.bitkit.ui.sheets.ChangePinSheet
import to.bitkit.ui.sheets.ConnectionClosedSheet
import to.bitkit.ui.sheets.ContactRestartSheet
import to.bitkit.ui.sheets.DisablePinSheet
import to.bitkit.ui.sheets.ForceTransferSheet
import to.bitkit.ui.sheets.HighBalanceWarningSheet
import to.bitkit.ui.sheets.LnurlAuthSheet
import to.bitkit.ui.sheets.NfcIntroSheet
import to.bitkit.ui.sheets.PinSheet
import to.bitkit.ui.sheets.QrScanningSheet
import to.bitkit.ui.sheets.QuickPayIntroSheet
import to.bitkit.ui.sheets.SendSheet
import to.bitkit.ui.sheets.TransferUnavailableSheet
import to.bitkit.ui.sheets.UpdateSheet
import to.bitkit.ui.sheets.UsdtIntroSheet
import to.bitkit.ui.sheets.WIDGETS_STORE_KEY_PREFIX
import to.bitkit.ui.sheets.WidgetsSheet
import to.bitkit.ui.sheets.hardware.HardwareSheet
import to.bitkit.ui.sheets.hardware.HwQrOverlay
import to.bitkit.ui.sheets.watch.WatchInstallSheet
import to.bitkit.ui.sheets.watch.WatchPairSheet
import to.bitkit.ui.sheets.watch.WatchSheet
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.AutoReadClipboardHandler
import to.bitkit.ui.utils.RequestNotificationPermissions
import to.bitkit.ui.utils.ScreenDeepLinks
import to.bitkit.ui.utils.SheetDeepLinks
import to.bitkit.ui.utils.composableWithDefaultTransitions
import to.bitkit.ui.utils.deepLinkableComposable
import to.bitkit.ui.utils.navigationWithDefaultTransitions
import to.bitkit.ui.utils.rememberIs24HourFormat
import to.bitkit.ui.utils.rememberRequestNotificationPermission
import to.bitkit.utils.Logger
import to.bitkit.viewmodels.ActivityListViewModel
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.BackupsViewModel
import to.bitkit.viewmodels.BlocktankViewModel
import to.bitkit.viewmodels.ConnectionStartupFailure
import to.bitkit.viewmodels.CurrencyViewModel
import to.bitkit.viewmodels.MainScreenEffect
import to.bitkit.viewmodels.RestoreState
import to.bitkit.viewmodels.SettingsViewModel
import to.bitkit.viewmodels.TransferViewModel
import to.bitkit.viewmodels.WalletViewModel
import to.bitkit.viewmodels.canProceedWithoutRestore

internal fun shouldPresentWalletRecovery(
    walletIsInitializing: Boolean,
    restoreState: RestoreState,
    connectionFailure: ConnectionStartupFailure?,
): Boolean = walletIsInitializing ||
    restoreState is RestoreState.InProgress ||
    restoreState is RestoreState.BackupFailed ||
    connectionFailure?.requiresRecovery == true

internal fun shouldFinishWalletInitialization(
    nodeLifecycleState: NodeLifecycleState,
    restoreState: RestoreState,
    isRestoringFromRNRemoteBackup: Boolean,
): Boolean = nodeLifecycleState == NodeLifecycleState.Running &&
    restoreState !is RestoreState.InProgress &&
    restoreState !is RestoreState.BackupFailed &&
    !isRestoringFromRNRemoteBackup

/**
 * Whether [sheet] counts as seen once it is visible, and never opens by itself again after: the USDT intro, a payment
 * request, and a subscription or Allowance to answer.
 */
internal fun isSeenOnceVisible(sheet: Sheet?): Boolean = when (sheet) {
    is Sheet.TimedSheet -> sheet.type == TimedSheetType.USDT
    is Sheet.Send -> sheet.request != null
    is Sheet.Subscription -> sheet.route is SubscriptionRoute.Review
    is Sheet.Allowance -> sheet.route is AllowanceRoute.Review
    else -> false
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("CyclomaticComplexMethod")
fun ContentView(
    appViewModel: AppViewModel,
    walletViewModel: WalletViewModel,
    blocktankViewModel: BlocktankViewModel,
    currencyViewModel: CurrencyViewModel,
    activityListViewModel: ActivityListViewModel,
    transferViewModel: TransferViewModel,
    settingsViewModel: SettingsViewModel,
    backupsViewModel: BackupsViewModel,
    hazeState: HazeState,
    bottomSheetOverlayState: BottomSheetOverlayState,
    modifier: Modifier = Modifier,
) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val context = LocalContext.current
    val appWidgetRefreshScheduler = remember(context) { context.appWidgetRefreshScheduler }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    val walletUiState by walletViewModel.walletState.collectAsStateWithLifecycle()
    val lightningState by walletViewModel.lightningState.collectAsStateWithLifecycle()
    val nodeLifecycleState = lightningState.nodeLifecycleState

    val isRecoveryMode by walletViewModel.isRecoveryMode.collectAsStateWithLifecycle()
    val notificationsGranted by settingsViewModel.notificationsGranted.collectAsStateWithLifecycle()
    val keepActiveInBackground by settingsViewModel.keepBitkitActiveInBackground.collectAsStateWithLifecycle()
    val walletExists = walletUiState.walletExists

    val requestNotificationPermission = rememberRequestNotificationPermission(
        onPermissionResult = { granted -> settingsViewModel.setNotificationPreference(granted) },
        onPreTiramisu = { navController.navigateTo(Routes.BackgroundPaymentsSettings) },
    )

    // Effects on app entering fg (ON_START) / bg (ON_STOP)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (walletExists && !isRecoveryMode) {
                        walletViewModel.start()
                    }

                    appViewModel.consumePaymentReceivedInBackground()
                    appViewModel.presentIncomingPaymentRequest()

                    appWidgetRefreshScheduler.runInBackground {
                        ensureScheduled(AppWidgetRefreshReason.APP_FOREGROUND)
                        requestCatchUp(AppWidgetRefreshReason.APP_FOREGROUND)
                    }
                    currencyViewModel.triggerRefresh()
                    appViewModel.checkAdoptedPubkySource()
                    appViewModel.startPubkyMaintenance()
                    appViewModel.startSparkExitDriving()
                    appViewModel.startWakePresence()
                }

                Lifecycle.Event.ON_STOP -> {
                    appViewModel.stopPubkyMaintenance()
                    appViewModel.stopSparkExitDriving()
                    appViewModel.stopWakePresence()
                    val keptAliveByService = notificationsGranted &&
                        keepActiveInBackground &&
                        appViewModel.isForegroundServiceRunning()
                    if (walletExists && !isRecoveryMode && !keptAliveByService) {
                        walletViewModel.stop()
                    }
                }

                else -> Unit
            }
        }

        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            appViewModel.stopPubkyMaintenance()
            appViewModel.stopWakePresence()
        }
    }

    LaunchedEffect(Unit) { walletViewModel.handleHideBalanceOnOpen() }

    val pendingScreenDeepLink by appViewModel.pendingScreenDeepLink.collectAsStateWithLifecycle()

    LaunchedEffect(pendingScreenDeepLink) {
        val uri = pendingScreenDeepLink ?: return@LaunchedEffect

        navController.currentBackStackEntryFlow.first()
        appViewModel.consumeScreenDeepLink()

        SheetDeepLinks.sheetFor(uri)?.let {
            appViewModel.showSheet(it)
            return@LaunchedEffect
        }

        val request = Intent(Intent.ACTION_VIEW, uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val handled = navController.handleDeepLink(request)

        if (shouldDismissSheetForScreenLink(handled, appViewModel.currentSheet.value)) {
            appViewModel.hideSheet()
        }
        if (!handled) {
            Logger.warn("Unhandled screen deeplink '$uri'", context = "ContentView")
        }
    }

    val isSparkExitRequested by appViewModel.isSparkExitRequested.collectAsStateWithLifecycle()
    LaunchedEffect(isSparkExitRequested) {
        if (!isSparkExitRequested) return@LaunchedEffect
        // Waits for the navigation graph, which a cold start from the notification sets up only after this runs.
        navController.currentBackStackEntryFlow.first()
        val showsResult = appViewModel.onSparkExitOpened()
        // Inside the connections graph, so the exit screens find their shared view model and Done goes back to Spark.
        navController.navigateTo(Routes.SparkDetail)
        if (showsResult) navController.navigateTo(Routes.SparkExitProgress)
    }
    DisposableEffect(navController) {
        var previous: NavDestination? = null
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            if (shouldDiscardPendingImport(previous, destination)) appViewModel.discardPendingPubkyImport()
            previous = destination
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }

    LaunchedEffect(appViewModel) {
        appViewModel.mainScreenEffect.collect {
            when (it) {
                is MainScreenEffect.Navigate -> if (it.clearStack) {
                    navController.navigateTo(it.route) { popUpTo(0) { inclusive = true } }
                } else if (it.route is Routes.UsdtPayment) {
                    navController.navigateToUsdtPayment(it.route)
                } else {
                    navController.navigateTo(it.route)
                }

                MainScreenEffect.NavigateToPubkyChoice ->
                    navController.navigateTo(Routes.PubkyChoice) { popUpTo(Routes.Home) }

                is MainScreenEffect.ProcessClipboardAutoRead -> {
                    val isOnHome = navController.currentDestination?.hasRoute<Routes.Home>() == true
                    if (!isOnHome) {
                        navController.navigateToHome()
                        delay(100) // Small delay to ensure navigation completes
                    }
                    appViewModel.onScanResult(it.data, routePubkyKeys = true)
                }
            }
        }
    }

    var walletIsInitializing by remember { mutableStateOf(nodeLifecycleState == NodeLifecycleState.Initializing) }
    val restoreState by walletViewModel.restoreState.collectAsStateWithLifecycle()
    val isRestoringFromRNRemoteBackup by walletViewModel.isRestoringFromRNRemoteBackup.collectAsStateWithLifecycle()
    val walletInitShouldFinish = shouldFinishWalletInitialization(
        nodeLifecycleState,
        restoreState,
        isRestoringFromRNRemoteBackup,
    )

    // React to nodeLifecycleState changes
    LaunchedEffect(nodeLifecycleState) {
        if (nodeLifecycleState == NodeLifecycleState.Initializing) {
            walletIsInitializing = true
        }
    }

    val backupRestoreFailed = restoreState is RestoreState.BackupFailed

    val connectionFailure by walletViewModel.connectionStartupError.collectAsStateWithLifecycle()
    val connectionRetryBusy by walletViewModel.connectionRetryBusy.collectAsStateWithLifecycle()
    val canProceedWithoutRestore = canProceedWithoutRestore(
        restoreState,
        connectionFailure?.canProceedWithoutRestore,
    )

    val connectionEditor by walletViewModel.connectionEditor.collectAsStateWithLifecycle()
    if (connectionEditor != null) {
        WalletConnectionRecoveryView(
            state = checkNotNull(connectionEditor).let { it.copy(busy = it.busy || connectionRetryBusy) },
            onBack = walletViewModel::closeConnectionRecovery,
            onElectrum = walletViewModel::editRecoveryElectrum,
            onRgs = walletViewModel::editRecoveryRgs,
            onResetElectrum = { walletViewModel.editRecoveryElectrum(Env.electrumServerUrl) },
            onResetRgs = { walletViewModel.editRecoveryRgs(Env.ldkRgsServerUrl.orEmpty()) },
            onSave = walletViewModel::saveRecoveryConnection,
            onRetry = walletViewModel::retryRecoveryConnection,
        )
        return
    }

    if (shouldPresentWalletRecovery(walletIsInitializing, restoreState, connectionFailure)) {
        if (nodeLifecycleState is NodeLifecycleState.ErrorStarting ||
            backupRestoreFailed || connectionFailure != null
        ) {
            WalletRestoreErrorView(
                retryCount = restoreState.retryCount(),
                allowProceedWithoutRestore = canProceedWithoutRestore,
                isBusy = connectionRetryBusy,
                onConnectionSettings = walletViewModel::openConnectionRecovery,
                hazeState = hazeState,
                onRetry = {
                    if (backupRestoreFailed && nodeLifecycleState == NodeLifecycleState.Running) {
                        walletIsInitializing = true
                        walletViewModel.onBackupRestoreRetry()
                    } else {
                        walletViewModel.onRestoreRetry()
                    }
                },
                onProceedWithoutRestore = {
                    walletViewModel.onProceedWithoutRestore {
                        walletIsInitializing = false
                    }
                },
            )
        } else {
            // wallet is being created or restored
            InitializingWalletView(
                shouldFinish = walletInitShouldFinish,
                onComplete = {
                    Logger.debug("Wallet finished initializing but node state is $nodeLifecycleState")

                    if (nodeLifecycleState == NodeLifecycleState.Running) {
                        walletIsInitializing = false
                    }
                },
                isRestoring = restoreState.isOngoing(),
            )
        }
        return
    } else if (restoreState is RestoreState.Completed) {
        WalletRestoreSuccessView(
            onContinue = { walletViewModel.onRestoreContinue() },
            failedCategories = remember(restoreState) {
                (restoreState as? RestoreState.Completed)?.failedCategories.orEmpty().toImmutableList()
            },
        )
        return
    }

    val balance by walletViewModel.balanceState.collectAsStateWithLifecycle()
    val currencies by currencyViewModel.uiState.collectAsStateWithLifecycle()

    // Keep backups in sync
    LaunchedEffect(backupsViewModel) { backupsViewModel.observeAndSyncBackups() }

    CompositionLocalProvider(
        LocalAppViewModel provides appViewModel,
        LocalWalletViewModel provides walletViewModel,
        LocalBlocktankViewModel provides blocktankViewModel,
        LocalCurrencyViewModel provides currencyViewModel,
        LocalActivityListViewModel provides activityListViewModel,
        LocalTransferViewModel provides transferViewModel,
        LocalSettingsViewModel provides settingsViewModel,
        LocalBackupsViewModel provides backupsViewModel,
        LocalDrawerState provides drawerState,
        LocalBottomSheetOverlayState provides bottomSheetOverlayState,
        LocalIs24HourFormat provides rememberIs24HourFormat(),
        LocalBalances provides balance,
        LocalCurrencies provides currencies,
    ) {
        AutoReadClipboardHandler()
        if (appViewModel.showUsdtEnablePrompt) {
            AppAlertDialog(
                title = stringResource(R.string.usdt__enable_title),
                text = stringResource(R.string.usdt__enable_description),
                confirmText = stringResource(R.string.usdt__enable),
                confirmTestTag = "UsdtEnablePromptContinue",
                dismissTestTag = "UsdtEnablePromptCancel",
                onConfirm = appViewModel::confirmUsdtEnable,
                onDismiss = appViewModel::dismissUsdtEnablePrompt,
                modifier = Modifier.testTag("UsdtEnablePrompt")
            )
        }
        val payAgainPrompt by appViewModel.payAgainPrompt.collectAsStateWithLifecycle()
        payAgainPrompt?.let { prompt ->
            key(prompt.id) {
                PayContactAgainDialog(
                    onCheckActivity = {
                        if (appViewModel.leaveForEarlierPayment(prompt)) {
                            navController.navigateToAllActivity(activityListViewModel::clearFilters)
                        }
                    },
                    onContinue = { appViewModel.payContactAgain(prompt) },
                    onDismiss = { appViewModel.dismissPayAgainPrompt(prompt) },
                )
            }
        }

        val hasSeenWidgetsIntro by settingsViewModel.hasSeenWidgetsIntro.collectAsStateWithLifecycle()
        val hasSeenShopIntro by settingsViewModel.hasSeenShopIntro.collectAsStateWithLifecycle()
        val hasSeenProfileIntro by settingsViewModel.hasSeenProfileIntro.collectAsStateWithLifecycle()
        val isPubkyProfileSetupPending by settingsViewModel.isPubkyProfileSetupPending.collectAsStateWithLifecycle()
        val isProfileAuthenticated by settingsViewModel.isPubkyAuthenticated.collectAsStateWithLifecycle()
        val profilePublicKey by settingsViewModel.pubkyPublicKey.collectAsStateWithLifecycle()
        val isPaykitEnabled by settingsViewModel.isPaykitEnabled.collectAsStateWithLifecycle()
        val arePaykitPaymentsOn by settingsViewModel.arePaykitPaymentsOn.collectAsStateWithLifecycle()
        val isPaykitSwitchOn by settingsViewModel.isPaykitSwitchOn.collectAsStateWithLifecycle()
        val hasSeenContactsIntro by settingsViewModel.hasSeenContactsIntro.collectAsStateWithLifecycle()
        val arePubkyContactsConfirmedEmpty by settingsViewModel.arePubkyContactsConfirmedEmpty
            .collectAsStateWithLifecycle()
        val showWidgets by settingsViewModel.showWidgets.collectAsStateWithLifecycle()
        val currentSheet by appViewModel.currentSheet.collectAsStateWithLifecycle()
        val lifecycleState by lifecycle.currentStateFlow.collectAsState()
        val isSeenWhenUncovered = isSeenOnceVisible(currentSheet)
        val isIntroUncovered = !LocalIsAppLocked.current && lifecycleState == Lifecycle.State.RESUMED
        val hwSendViewModel = hiltViewModel<HwSendViewModel>()
        val hwSendUiState by hwSendViewModel.uiState.collectAsStateWithLifecycle()
        var receiveBlocking by remember(currentSheet) { mutableStateOf(false) }
        var receiveUsdt by remember(currentSheet) { mutableStateOf(false) }
        var isSheetClosing by remember(currentSheet) { mutableStateOf(false) }
        // A sheet's ViewModels outlive an Activity recreation, and go once the sheet no longer shows that presentation.
        val presentationStores = presentationViewModelStores()
        LaunchedEffect(currentSheet) { presentationStores.retain { keepsPresentationStore(currentSheet, it) } }
        val sendState by appViewModel.sendUiState.collectAsStateWithLifecycle()
        val usesFlatSheetStyle = when (val sheet = currentSheet) {
            is Sheet.TimedSheet -> sheet.type == TimedSheetType.USDT
            is Sheet.Receive -> receiveUsdt
            is Sheet.Send -> sendState.paykitUsesUsdt
            is Sheet.PubkyAuth -> true
            else -> false
        }
        val canDismissSheet = !receiveBlocking && (currentSheet !is Sheet.Send || hwSendUiState.canLeave)
        var homeWalletPageRequest by remember { mutableIntStateOf(0) }
        var isSendConfirmLocked by remember { mutableStateOf(false) }
        var homeWidgetsPageRequest by remember { mutableIntStateOf(0) }
        val navigateToHomeWallet = {
            homeWalletPageRequest++
            navController.navigateToHome()
        }
        val navigateToHomeWidgets = {
            homeWidgetsPageRequest++
            navController.navigateToHome()
        }
        val onConsumeHomeWalletPageRequest = {
            homeWalletPageRequest = 0
        }
        val onConsumeHomeWidgetsPageRequest = {
            homeWidgetsPageRequest = 0
        }

        Box(
            modifier = modifier.fillMaxSize()
        ) {
            HwQrOverlay()
            SheetHost(
                shouldExpand = currentSheet != null,
                onDismiss = { appViewModel.hideSheet() },
                visibilityKey = if (isSeenWhenUncovered) currentSheet to isIntroUncovered else currentSheet,
                onVisible = {
                    if (!isSeenWhenUncovered || isIntroUncovered) appViewModel.onSheetVisible(currentSheet)
                },
                dismissEnabled = !isSendConfirmLocked && canDismissSheet,
                onClosingChange = { isSheetClosing = it },
                sheetDragHandle = { SheetDragHandle(topPadding = if (usesFlatSheetStyle) 8.dp else 12.dp) },
                sheetHandlePlacement = when (currentSheet) {
                    is Sheet.Widgets -> SheetHandlePlacement.ContentOverlay
                    else -> SheetHandlePlacement.ScaffoldSlot
                },
                sheetContainerColor = when {
                    usesFlatSheetStyle || currentSheet is Sheet.Widgets -> Colors.Gray7
                    currentSheet is Sheet.Subscription || currentSheet is Sheet.Allowance -> Colors.Gray6
                    else -> DefaultSheetContainerColor
                },
                sheets = {
                    when (val sheet = currentSheet) {
                        null -> Unit
                        is Sheet.Send -> {
                            key(sheet.route) {
                                SendSheet(
                                    appViewModel = appViewModel,
                                    walletViewModel = walletViewModel,
                                    startDestination = sheet.route,
                                    hardwareWalletId = sheet.hardwareWalletId,
                                    preparingRequest = sheet.request.takeIf { sheet.isPreparing },
                                    startedSubscription = remember(sheet.request, sheet.isFirstPayment) {
                                        sheet.request?.takeIf { sheet.isFirstPayment }?.toSubscription()
                                    },
                                    hwSendViewModel = hwSendViewModel,
                                    canPayContacts = PaykitFeatureFlags.canPayContacts(isPaykitSwitchOn),
                                    onConfirmLockChange = { isSendConfirmLocked = it },
                                )
                            }
                        }

                        is Sheet.Receive -> {
                            val walletState by walletViewModel.walletState.collectAsStateWithLifecycle()
                            val connectivityState by appViewModel.isOnline.collectAsStateWithLifecycle()

                            key(receiveSheetPresentationKey(sheet)) {
                                ReceiveSheet(
                                    appViewModel = appViewModel,
                                    startRoute = sheet.route,
                                    initialTab = sheet.initialTab,
                                    onBlockingChange = { receiveBlocking = it },
                                    onUsdtSelected = { receiveUsdt = it },
                                    hardwareWalletId = sheet.hardwareWalletId,
                                    walletState = walletState,
                                    isOffline = connectivityState != ConnectivityState.CONNECTED,
                                    presentationId = receiveSheetPresentationKey(sheet),
                                    requestViewModelStoreOwner = rememberViewModelStoreOwner(receiveStoreKey(sheet)),
                                    isClosing = isSheetClosing,
                                )
                            }
                        }

                        // Each presentation gets ViewModels of its own, cleared once its sheet is gone.
                        is Sheet.CreateSubscription -> {
                            val owner = rememberViewModelStoreOwner(createSubscriptionStoreKey(sheet))
                            CreateSubscriptionSheet(
                                onClose = { appViewModel.hideSheet() },
                                viewModel = hiltViewModel(viewModelStoreOwner = owner),
                                amountInputViewModel = hiltViewModel(viewModelStoreOwner = owner),
                                isClosing = isSheetClosing,
                            )
                        }

                        is Sheet.Subscription -> {
                            val viewModel: SubscriptionsViewModel = hiltViewModel(
                                viewModelStoreOwner = rememberViewModelStoreOwner(subscriptionStoreKey(sheet)),
                            )
                            SubscriptionSheet(
                                viewModel = viewModel,
                                initialRoute = sheet.route,
                                onClose = { appViewModel.hideSheet() },
                                onPay = {
                                    appViewModel.openFirstPayment(
                                        payment = it,
                                        from = sheet,
                                        // Nothing is paid by itself after the user closed the review.
                                        isWanted = { !isSheetClosing && viewModel.isFirstPaymentWanted() },
                                        onNotOpened = viewModel::leaveFirstPayment,
                                    )
                                },
                                isClosing = { isSheetClosing },
                            )
                        }

                        is Sheet.Allowance -> AllowanceSheet(
                            route = sheet.route,
                            onClose = { appViewModel.hideSheet() },
                            viewModel = hiltViewModel(
                                viewModelStoreOwner = rememberViewModelStoreOwner(allowanceStoreKey(sheet)),
                            ),
                            isClosing = { isSheetClosing },
                        )

                        Sheet.PaymentRequests -> PaymentRequestsSheet(
                            onNotNow = { appViewModel.hideSheet() },
                            onSeeAll = {
                                appViewModel.hideSheet()
                                navController.navigateTo(Routes.Subscriptions(showPayments = true))
                            },
                            onPay = { appViewModel.openPaymentRequest(it) },
                            onDetails = {
                                appViewModel.hideSheet()
                                navController.navigateTo(Routes.PaymentRequestDetails(it))
                            },
                        )

                        is Sheet.ActivityDateRangeSelector -> DateRangeSelectorSheet()
                        is Sheet.ActivityTagSelector -> TagSelectorSheet()
                        is Sheet.Pin -> PinSheet(sheet, appViewModel)
                        Sheet.ChangePin -> ChangePinSheet(appViewModel)
                        Sheet.DisablePin -> DisablePinSheet(appViewModel)
                        is Sheet.Backup -> BackupSheet(sheet, onDismiss = { appViewModel.hideSheet() })
                        is Sheet.Hardware -> HardwareSheet(
                            sheet = sheet,
                            appViewModel = appViewModel,
                            onFinish = navigateToHomeWallet,
                        )
                        is Sheet.Widgets -> {
                            WidgetsSheet(
                                sheet = sheet,
                                app = appViewModel,
                                fiatSymbol = LocalCurrencies.current.currencySymbol,
                                showWidgets = showWidgets,
                                onNavigateHomeWidgets = navigateToHomeWidgets,
                                onOpenWidgetsSettings = {
                                    navController.navigateTo(Routes.WidgetsSettings)
                                },
                            )
                        }
                        is Sheet.LnurlAuth -> LnurlAuthSheet(sheet, appViewModel)
                        Sheet.ForceTransfer -> ForceTransferSheet(appViewModel, transferViewModel)
                        is Sheet.Watch -> WatchSheet(appViewModel, pairNodeId = sheet.pairNodeId)
                        Sheet.ConnectionClosed -> ConnectionClosedSheet(
                            onDismiss = { appViewModel.hideSheet() },
                        )
                        Sheet.TransferUnavailable -> TransferUnavailableSheet(
                            onContinue = {
                                navController.navigateTo(ExternalConnection())
                                appViewModel.hideSheet()
                            },
                        )

                        Sheet.ContactRestart -> ContactRestartSheet(onLater = { appViewModel.hideSheet() })
                        is Sheet.BTCPayConnection -> BTCPayConnectionSheet(sheet, appViewModel)
                        is Sheet.QrScanner -> QrScanningSheet(sheet, appViewModel)
                        is Sheet.PubkyAuth -> PubkyAuthApprovalSheet(
                            authUrl = sheet.authUrl,
                            viewModel = hiltViewModel(),
                            onDismiss = { appViewModel.hideSheet() },
                        )
                        is Sheet.TimedSheet -> {
                            when (sheet.type) {
                                TimedSheetType.USDT -> UsdtIntroSheet(
                                    onDecline = {
                                        settingsViewModel.setUsdtEnabled(
                                            false
                                        ) { appViewModel.dismissTimedSheet() }
                                    },
                                    onEnable = {
                                        settingsViewModel.setUsdtEnabled(
                                            true
                                        ) { appViewModel.dismissTimedSheet() }
                                    },
                                )
                                TimedSheetType.APP_UPDATE -> {
                                    UpdateSheet(onCancel = { appViewModel.dismissTimedSheet() })
                                }

                                TimedSheetType.CONTACT_RESTART -> {
                                    ContactRestartSheet(onLater = { appViewModel.dismissTimedSheet() })
                                }

                                TimedSheetType.BACKUP -> {
                                    BackupSheet(
                                        sheet = Sheet.Backup(BackupRoute.Intro),
                                        onDismiss = { appViewModel.dismissTimedSheet() }
                                    )
                                }

                                TimedSheetType.NOTIFICATIONS -> {
                                    BackgroundPaymentsIntroSheet(
                                        onLater = {
                                            appViewModel.dismissTimedSheet()
                                            settingsViewModel.setBgPaymentsIntroSeen(true)
                                        },
                                        onEnable = {
                                            appViewModel.dismissTimedSheet()
                                            settingsViewModel.setBgPaymentsIntroSeen(true)
                                            requestNotificationPermission()
                                        },
                                    )
                                }

                                TimedSheetType.QUICK_PAY -> {
                                    QuickPayIntroSheet(
                                        onLater = {
                                            settingsViewModel.setQuickPayIntroSeen(true)
                                            appViewModel.dismissTimedSheet()
                                        },
                                        onContinue = {
                                            settingsViewModel.setQuickPayIntroSeen(true)
                                            appViewModel.dismissTimedSheet()
                                            navController.navigateTo(Routes.QuickPaySettings)
                                        },
                                    )
                                }

                                TimedSheetType.NFC -> {
                                    // Turning QuickPay on asks for the payment PIN, as in QuickPay settings.
                                    val quickPaySettings: QuickPaySettingsViewModel = hiltViewModel()
                                    val quickPayState by quickPaySettings.uiState.collectAsStateWithLifecycle()
                                    val authorization = quickPayState.authorization
                                    PaymentAuthorizationHost(
                                        useBiometrics = authorization?.useBiometrics,
                                        pinDescriptionRes = R.string.security__pin_quickpay,
                                        onCancel = quickPaySettings::onAuthorizationCancelled,
                                        onVerify = { authorization?.let(quickPaySettings::onAuthorized) },
                                    ) {
                                        NfcIntroSheet(
                                            isQuickPayEnabled = quickPayState.isQuickPayEnabled,
                                            onToggleQuickPay = {
                                                quickPaySettings.setQuickPayEnabled(!quickPayState.isQuickPayEnabled)
                                            },
                                            onSettings = {
                                                appViewModel.dismissTimedSheet()
                                                navController.navigateTo(Routes.QuickPaySettings)
                                            },
                                            onContinue = { appViewModel.dismissTimedSheet() },
                                        )
                                    }
                                }

                                TimedSheetType.WATCH_INSTALL -> WatchInstallSheet(
                                    onDismiss = { appViewModel.dismissTimedSheet() },
                                )

                                TimedSheetType.WATCH_PAIR -> WatchPairSheet(
                                    onPair = appViewModel::pairPromptedWatch,
                                    onLater = { appViewModel.dismissTimedSheet() },
                                )

                                TimedSheetType.HIGH_BALANCE -> {
                                    HighBalanceWarningSheet(
                                        understoodClick = { appViewModel.dismissTimedSheet() },
                                        learnMoreClick = {
                                            val intent =
                                                Intent(Intent.ACTION_VIEW, Env.STORING_BITCOINS_URL.toUri())
                                            context.startActivity(intent)
                                            appViewModel.dismissTimedSheet()
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    var isHomeCalculatorInputActive by remember { mutableStateOf(false) }

                    RootNavHost(
                        navController = navController,
                        drawerState = drawerState,
                        walletViewModel = walletViewModel,
                        appViewModel = appViewModel,
                        activityListViewModel = activityListViewModel,
                        settingsViewModel = settingsViewModel,
                        currencyViewModel = currencyViewModel,
                        transferViewModel = transferViewModel,
                        homeWalletPageRequest = homeWalletPageRequest,
                        homeWidgetsPageRequest = homeWidgetsPageRequest,
                        onConsumeHomeWalletPageRequest = onConsumeHomeWalletPageRequest,
                        onConsumeHomeWidgetsPageRequest = onConsumeHomeWidgetsPageRequest,
                        onNavigateHomeWidgets = navigateToHomeWidgets,
                        onHomeCalculatorInputActiveChanged = { isHomeCalculatorInputActive = it },
                    )

                    val currentDestination = navBackStackEntry?.destination
                    val isOnHome = currentDestination?.hasRoute<Routes.Home>() == true
                    PubkyProfileSetupEffect(
                        isEnabled = isPaykitEnabled,
                        isPending = isPubkyProfileSetupPending,
                        publicKey = profilePublicKey,
                        canNavigate = currentSheet == null,
                        openPageId = navBackStackEntry
                            ?.takeIf { it.destination.hasRoute<Routes.CreateProfile>() }?.id,
                        onNavigate = {
                            // A page still there is for another pubky.
                            navController.navigateTo(Routes.CreateProfile) {
                                popUpTo<Routes.CreateProfile> { inclusive = true }
                            }
                        },
                    )
                    val currentHardwareWalletId = navBackStackEntry
                        ?.takeIf { it.destination.hasRoute<Routes.HardwareWallet>() }
                        ?.toRoute<Routes.HardwareWallet>()
                        ?.walletId
                    val showTabBar = currentDestination != null && (
                        isOnHome ||
                            currentDestination.hasRoute<Routes.AllActivity>() ||
                            currentDestination.hasRoute<Routes.Savings>() ||
                            currentDestination.hasRoute<Routes.Spending>() ||
                            currentDestination.hasRoute<Routes.HardwareWallet>()
                        )
                    val hideTabBarForCalculator = isOnHome && isHomeCalculatorInputActive

                    LaunchedEffect(isOnHome) {
                        if (!isOnHome) {
                            isHomeCalculatorInputActive = false
                        }
                    }

                    if (showTabBar) {
                        TabBar(
                            isVisible = !hideTabBarForCalculator,
                            onSendClick = {
                                appViewModel.showSheet(Sheet.Send(hardwareWalletId = currentHardwareWalletId))
                            },
                            onReceiveClick = {
                                appViewModel.showSheet(Sheet.Receive(hardwareWalletId = currentHardwareWalletId))
                            },
                            onScanClick = { appViewModel.showScannerSheet(showBackButton = false) },
                        )
                    }
                }
            }

            DrawerMenu(
                drawerState = drawerState,
                rootNavController = navController,
                hasSeenWidgetsIntro = hasSeenWidgetsIntro,
                hasSeenShopIntro = hasSeenShopIntro,
                hasSeenProfileIntro = hasSeenProfileIntro,
                hasSeenContactsIntro = hasSeenContactsIntro,
                areContactsConfirmedEmpty = arePubkyContactsConfirmedEmpty,
                isProfileAuthenticated = isProfileAuthenticated,
                profileIdentityExists = settingsViewModel.pubkyIdentityExists,
                isPaykitEnabled = isPaykitEnabled,
                arePaykitPaymentsOn = arePaykitPaymentsOn == true,
                showWidgets = showWidgets,
                onOpenWalletHome = navigateToHomeWallet,
                onOpenWidgetsHome = navigateToHomeWidgets,
                onOpenWidgetsSheet = { appViewModel.showSheet(Sheet.Widgets()) },
                modifier = Modifier.align(Alignment.TopEnd)
            )

            BottomSheetOverlayHost(state = bottomSheetOverlayState)

            val contactScan by appViewModel.contactScan.collectAsStateWithLifecycle()
            if (!LocalIsAppLocked.current) {
                contactScan?.let { ContactScanDialog(onCancel = it::cancel) }
            }
            val hasOverlaySheet = bottomSheetOverlayState.entries.isNotEmpty() || drawerState.isOpen ||
                contactScan != null
            LaunchedEffect(hasOverlaySheet) {
                appViewModel.setPaymentRequestOverlayVisible(hasOverlaySheet)
            }
        }
    }
}

/** Opens Create Profile for a signed-in pubky that has no profile yet, once each. [isPending] is null until read. */
@Composable
internal fun PubkyProfileSetupEffect(
    isEnabled: Boolean,
    isPending: Boolean?,
    publicKey: String?,
    canNavigate: Boolean,
    openPageId: String?,
    onNavigate: () -> Unit,
) {
    // Kept with the pages Android restores, so what was open stays as it was.
    val navigation = rememberSaveable(saver = PubkyProfileSetupNavigation.Saver) { PubkyProfileSetupNavigation() }
    LaunchedEffect(isEnabled, isPending, publicKey, canNavigate, openPageId) {
        if (navigation.shouldNavigate(isEnabled, isPending, publicKey, canNavigate, openPageId)) onNavigate()
    }
}

internal class PubkyProfileSetupNavigation(
    private var resumedFor: String? = null,
    // The id of the page last open and the pubky it was opened for, null for the wallet's own one.
    private var openPage: Pair<String, String?>? = null,
) {
    companion object {
        val Saver = Saver<PubkyProfileSetupNavigation, Pair<String?, Pair<String, String?>?>>(
            save = { it.resumedFor to it.openPage },
            restore = { (resumedFor, openPage) -> PubkyProfileSetupNavigation(resumedFor, openPage) },
        )
    }

    fun shouldNavigate(
        isEnabled: Boolean,
        isPending: Boolean?,
        publicKey: String?,
        canNavigate: Boolean,
        openPageId: String?,
    ): Boolean {
        if (openPageId != null) {
            openPage = openPage?.takeIf { it.first == openPageId } ?: (openPageId to publicKey)
        }
        if (isPending == null) return false
        if (!isPending) {
            resumedFor = null
            return false
        }
        // Whatever opened it, leaving it doesn't open it again. One for another pubky doesn't count.
        if (openPageId != null && openPage?.second == publicKey) resumedFor = publicKey
        if (!isEnabled || publicKey == null || !canNavigate || resumedFor == publicKey) return false
        resumedFor = publicKey
        return true
    }
}

@Composable
private fun RootNavHost(
    navController: NavHostController,
    drawerState: DrawerState,
    walletViewModel: WalletViewModel,
    appViewModel: AppViewModel,
    activityListViewModel: ActivityListViewModel,
    settingsViewModel: SettingsViewModel,
    currencyViewModel: CurrencyViewModel,
    transferViewModel: TransferViewModel,
    homeWalletPageRequest: Int,
    homeWidgetsPageRequest: Int,
    onConsumeHomeWalletPageRequest: () -> Unit,
    onConsumeHomeWidgetsPageRequest: () -> Unit,
    onNavigateHomeWidgets: () -> Unit,
    onHomeCalculatorInputActiveChanged: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    NavHost(navController, startDestination = Routes.Home) {
        home(
            walletViewModel = walletViewModel,
            appViewModel = appViewModel,
            activityListViewModel = activityListViewModel,
            settingsViewModel = settingsViewModel,
            navController = navController,
            drawerState = drawerState,
            homeWalletPageRequest = homeWalletPageRequest,
            homeWidgetsPageRequest = homeWidgetsPageRequest,
            onConsumeHomeWalletPageRequest = onConsumeHomeWalletPageRequest,
            onConsumeHomeWidgetsPageRequest = onConsumeHomeWidgetsPageRequest,
            onCalculatorInputActiveChanged = onHomeCalculatorInputActiveChanged,
            transferViewModel = transferViewModel,
        )
        allActivity(
            activityListViewModel = activityListViewModel,
            navController = navController,
        )
        settings(navController, settingsViewModel)
        contacts(navController, settingsViewModel, appViewModel, activityListViewModel)
        paymentRequests(navController, settingsViewModel, appViewModel)
        profile(navController, settingsViewModel, appViewModel)
        shop(navController, settingsViewModel, appViewModel)
        generalSettingsSubScreens(navController, appViewModel, settingsViewModel)
        advancedSettingsSubScreens(navController)
        transactionSpeedSettings(navController)
        pinManagement(navController)
        defaultUnitSettings(currencyViewModel, navController)
        localCurrencySettings(currencyViewModel, navController)
        backupSettings(navController)
        resetAndRestoreSettings(navController)
        lightningConnections(
            navController,
            walletViewModel,
            transferViewModel,
        )
        activityItem(activityListViewModel, navController, settingsViewModel)
        authCheck(navController)
        logs(navController)
        suggestions(navController)
        support(navController)
        widgets(
            navController = navController,
            settingsViewModel = settingsViewModel,
            appViewModel = appViewModel,
            onNavigateHomeWidgets = onNavigateHomeWidgets,
        )
        recoveryMode(navController, appViewModel)

        // TODO extract transferNavigation
        navigationWithDefaultTransitions<Routes.TransferRoot>(
            startDestination = Routes.SavingsIntro,
        ) {
            deepLinkableComposable<Routes.TransferIntro> {
                TransferIntroScreen(
                    onContinueClick = {
                        navController.navigateToTransferFunding()
                        settingsViewModel.setHasSeenTransferIntro(true)
                    },
                    onBackClick = { navController.popBackStack() },
                )
            }
            deepLinkableComposable<Routes.SpendingIntro> {
                SpendingIntroScreen(
                    onContinueClick = {
                        navController.navigateTo(Routes.SparkFundingNav)
                        settingsViewModel.setHasSeenSpendingIntro(true)
                    },
                    onBackClick = { navController.popBackStack() },
                )
            }
            deepLinkableComposable<Routes.SpendingIntroHw> { entry ->
                val walletId = entry.toRoute<Routes.SpendingIntroHw>().walletId
                SpendingIntroScreen(
                    onContinueClick = {
                        navController.navigateTo(Routes.SpendingAmountHw(walletId))
                        settingsViewModel.setHasSeenSpendingIntro(true)
                    },
                    onBackClick = { navController.popBackStack() },
                )
            }
            deepLinkableComposable<Routes.SavingsIntro> {
                val lightningState by walletViewModel.lightningState.collectAsStateWithLifecycle()
                val sparkState by walletViewModel.sparkState.collectAsStateWithLifecycle()
                SavingsIntroScreen(
                    onContinueClick = {
                        navController.navigateToTransferSavings(
                            isSparkOnly = isSparkOnly(lightningState, sparkState.spendingSats),
                            transferViewModel = transferViewModel,
                        )
                        settingsViewModel.setHasSeenSavingsIntro(true)
                    },
                    onBackClick = { navController.popBackStack() },
                )
            }
            deepLinkableComposable<Routes.SavingsAvailability> {
                SavingsAvailabilityScreen(
                    onBackClick = { navController.popBackStack() },
                    onCancelClick = { navController.navigateToHome() },
                    onContinueClick = {
                        transferViewModel.beginSavingsTransfer()
                        navController.navigateTo(Routes.SavingsConfirm)
                    },
                )
            }
            deepLinkableComposable<Routes.SavingsConfirm> {
                val connectivityState by appViewModel.isOnline.collectAsStateWithLifecycle()
                SavingsConfirmScreen(
                    isOffline = connectivityState != ConnectivityState.CONNECTED,
                    onConfirm = { navController.navigateTo(Routes.SavingsProgress) },
                    onAdvancedClick = { navController.navigateTo(Routes.SavingsAdvanced) },
                    onBackClick = { navController.popBackStack() },
                )
            }
            deepLinkableComposable<Routes.SavingsAdvanced> {
                SavingsAdvancedScreen(
                    onContinueClick = { navController.popBackStack<Routes.SavingsConfirm>(inclusive = false) },
                    onBackClick = { navController.popBackStack() },
                )
            }
            composableWithDefaultTransitions<Routes.SavingsProgress> {
                SavingsProgressScreen(
                    app = appViewModel,
                    wallet = walletViewModel,
                    transfer = transferViewModel,
                    onContinueClick = { navController.navigateOnSavingsTransferExit() },
                )
            }
            deepLinkableComposable<Routes.Funding> {
                val sparkState by walletViewModel.sparkState.collectAsStateWithLifecycle()
                val balances = LocalBalances.current
                val hasSeenSpendingIntro by settingsViewModel.hasSeenSpendingIntro.collectAsStateWithLifecycle()
                val canFundOnChain by Env.sparkSharesNodeChainFlow
                    .collectAsStateWithLifecycle(initialValue = Env.sparkSharesNodeChain)
                FundingScreen(
                    canFundWithSpark = sparkState.isUsable,
                    canFundOnChain = canFundOnChain,
                    onTransfer = { navController.navigateToTransferSpendingStart(hasSeenSpendingIntro) },
                    onFund = {
                        scope.launch {
                            navController.navigateToHome()
                            delay(500) // Wait for nav to actually finish
                            appViewModel.showSheet(Sheet.Receive())
                        }
                    },
                    onManual = { navController.navigateTo(Routes.ExternalNav) },
                    onHardware = {
                        fundingHardwareRoute(balances.hardwareWallets, hasSeenSpendingIntro)
                            ?.let { navController.navigateTo(it) }
                            ?: appViewModel.showSheet(Sheet.Hardware())
                    },
                    onBackClick = { navController.popBackStack() },
                )
            }
            navigationWithDefaultTransitions<Routes.SparkFundingNav>(
                startDestination = Routes.SpendingAmount,
            ) {
                deepLinkableComposable<Routes.SpendingAmount> {
                    val parentEntry = remember(it) { navController.getBackStackEntry(Routes.SparkFundingNav) }
                    val connectivityState by appViewModel.isOnline.collectAsStateWithLifecycle()
                    SpendingAmountScreen(
                        viewModel = hiltViewModel<SparkFundingViewModel>(parentEntry),
                        isOffline = connectivityState != ConnectivityState.CONNECTED,
                        onBackClick = { navController.popBackStack() },
                        onQuoteReady = { navController.navigateTo(Routes.SpendingConfirm) },
                    )
                }
                deepLinkableComposable<Routes.SpendingAmountHw> { entry ->
                    val walletId = entry.toRoute<Routes.SpendingAmountHw>().walletId
                    val parentEntry = remember(entry) { navController.getBackStackEntry(Routes.SparkFundingNav) }
                    val viewModel = hiltViewModel<SparkFundingViewModel>(parentEntry)
                    val connectivityState by appViewModel.isOnline.collectAsStateWithLifecycle()
                    LaunchedEffect(walletId) { viewModel.useHardwareWallet(walletId) }
                    SpendingAmountScreen(
                        viewModel = viewModel,
                        isOffline = connectivityState != ConnectivityState.CONNECTED,
                        onBackClick = { navController.popBackStack() },
                        onQuoteReady = { navController.navigateTo(Routes.SpendingHwSign(walletId)) },
                    )
                }
                composableWithDefaultTransitions<Routes.SpendingHwSign> { entry ->
                    val walletId = entry.toRoute<Routes.SpendingHwSign>().walletId
                    val parentEntry = remember(entry) { navController.getBackStackEntry(Routes.SparkFundingNav) }
                    SpendingHwSignScreen(
                        walletId = walletId,
                        viewModel = hiltViewModel<SparkFundingViewModel>(parentEntry),
                        onBackClick = { navController.popBackStack() },
                        onSent = {
                            navController.navigateTo(Routes.SpendingHwSigned) {
                                popUpTo<Routes.SpendingHwSign> { inclusive = true }
                            }
                        },
                    )
                }
                composableWithDefaultTransitions<Routes.SpendingHwSigned> {
                    val parentEntry = remember(it) { navController.getBackStackEntry(Routes.SparkFundingNav) }
                    SpendingHwSignedScreen(
                        viewModel = hiltViewModel<SparkFundingViewModel>(parentEntry),
                        onContinue = {
                            navController.navigateTo(Routes.SettingUp()) {
                                popUpTo<Routes.SpendingHwSigned> { inclusive = true }
                            }
                        },
                        onCloseClick = { navController.navigateToHome() },
                    )
                }
                composableWithDefaultTransitions<Routes.SpendingConfirm> {
                    val parentEntry = remember(it) { navController.getBackStackEntry(Routes.SparkFundingNav) }
                    val connectivityState by appViewModel.isOnline.collectAsStateWithLifecycle()
                    SpendingConfirmScreen(
                        viewModel = hiltViewModel<SparkFundingViewModel>(parentEntry),
                        isOffline = connectivityState != ConnectivityState.CONNECTED,
                        onBackClick = { navController.popBackStack() },
                        onLearnMoreClick = { navController.navigateTo(Routes.TransferLearnMore) },
                        onSent = { navController.navigateToSettingUp() },
                        onFundingPending = { attempt -> appViewModel.showPendingTransfer(attempt) },
                    )
                }
                composableWithDefaultTransitions<Routes.TransferLearnMore> {
                    TransferLearnMoreScreen(
                        onBackClick = { navController.popBackStack() },
                        onContinueClick = { navController.popBackStack() },
                    )
                }
                composableWithDefaultTransitions<Routes.SettingUp> {
                    val parentEntry = remember(it) { navController.getBackStackEntry(Routes.SparkFundingNav) }
                    val viewModel = hiltViewModel<SparkFundingViewModel>(parentEntry)
                    val txid = it.toRoute<Routes.SettingUp>().txid
                    LaunchedEffect(txid) { txid?.let(viewModel::showDeposit) }
                    BackHandler { navController.navigateToHome() }
                    SettingUpScreen(
                        viewModel = viewModel,
                        onContinueClick = { navController.navigateToHome() },
                    )
                }
            }
            navigationWithDefaultTransitions<Routes.ExternalNav>(
                startDestination = ExternalConnection(),
            ) {
                deepLinkableComposable<ExternalConnection> {
                    val parentEntry = remember(it) { navController.getBackStackEntry(Routes.ExternalNav) }
                    val route = it.toRoute<ExternalConnection>()
                    val viewModel = hiltViewModel<ExternalNodeViewModel>(parentEntry)

                    ExternalConnectionScreen(
                        route = route,
                        viewModel = viewModel,
                        onNodeConnected = { navController.navigateTo(Routes.ExternalAmount) },
                        onScanClick = {
                            appViewModel.showScannerSheet {
                                viewModel.parseNodeUri(it)
                            }
                        },
                        onBackClick = { navController.popBackStack() },
                    )
                }
                composableWithDefaultTransitions<Routes.ExternalAmount> {
                    val parentEntry = remember(it) { navController.getBackStackEntry(Routes.ExternalNav) }
                    val viewModel = hiltViewModel<ExternalNodeViewModel>(parentEntry)

                    ExternalAmountScreen(
                        viewModel = viewModel,
                        onContinue = { navController.navigateTo(Routes.ExternalConfirm) },
                        onBackClick = { navController.popBackStack() },
                    )
                }
                composableWithDefaultTransitions<Routes.ExternalConfirm> {
                    val parentEntry = remember(it) { navController.getBackStackEntry(Routes.ExternalNav) }
                    val viewModel = hiltViewModel<ExternalNodeViewModel>(parentEntry)

                    ExternalConfirmScreen(
                        viewModel = viewModel,
                        onConfirm = {
                            walletViewModel.refreshState()
                            navController.navigateTo(Routes.ExternalSuccess)
                        },
                        onBackClick = { navController.popBackStack() },
                    )
                }
                composableWithDefaultTransitions<Routes.LnurlChannel> {
                    LnurlChannelScreen(
                        route = it.toRoute<Routes.LnurlChannel>(),
                        onConnected = { navController.navigateTo(Routes.ExternalSuccess) },
                        onBack = { navController.popBackStack() },
                        onClose = { navController.navigateToHome() },
                    )
                }
                composableWithDefaultTransitions<Routes.ExternalSuccess> {
                    ExternalSuccessScreen(
                        onContinue = { navController.navigateToHome() },
                    )
                }
            }
        }
    }
}

// region destinations
private fun NavGraphBuilder.home(
    walletViewModel: WalletViewModel,
    appViewModel: AppViewModel,
    activityListViewModel: ActivityListViewModel,
    settingsViewModel: SettingsViewModel,
    navController: NavHostController,
    drawerState: DrawerState,
    homeWalletPageRequest: Int,
    homeWidgetsPageRequest: Int,
    onConsumeHomeWalletPageRequest: () -> Unit,
    onConsumeHomeWidgetsPageRequest: () -> Unit,
    onCalculatorInputActiveChanged: (Boolean) -> Unit,
    transferViewModel: TransferViewModel,
) {
    composable<Routes.Home>(deepLinks = ScreenDeepLinks.linksFor(Routes.Home::class)) {
        val isRefreshing by walletViewModel.isRefreshing.collectAsStateWithLifecycle()
        val isRecoveryMode by walletViewModel.isRecoveryMode.collectAsStateWithLifecycle()
        val hazeState = rememberHazeState()

        // Only keep notification permission state in sync; the system dialog is requested
        // from the background payments intro sheet, not automatically on the home screen.
        RequestNotificationPermissions(
            showPermissionDialog = false,
            onPermissionChange = { granted ->
                settingsViewModel.setNotificationPreference(granted)
            }
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .hazeSource(hazeState)
        ) {
            HomeScreen(
                isRefreshing = isRefreshing,
                drawerState = drawerState,
                rootNavController = navController,
                walletNavController = navController,
                settingsViewModel = settingsViewModel,
                walletViewModel = walletViewModel,
                appViewModel = appViewModel,
                activityListViewModel = activityListViewModel,
                walletPageRequest = homeWalletPageRequest,
                widgetsPageRequest = homeWidgetsPageRequest,
                onConsumeWalletPageRequest = onConsumeHomeWalletPageRequest,
                onConsumeWidgetsPageRequest = onConsumeHomeWidgetsPageRequest,
                onCalculatorInputActiveChanged = onCalculatorInputActiveChanged,
            )
        }
    }
    composableWithDefaultTransitions<Routes.UsdtDeposits> {
        UsdtDepositsScreen(onBack = { navController.popBackStack() })
    }
    composableWithDefaultTransitions<Routes.UsdtActivity> { entry ->
        UsdtWalletScreen(
            onBack = { navController.popBackStack() },
            initialTransferId = entry.toRoute<Routes.UsdtActivity>().transferId,
            onActivityDetail = { navController.navigateTo(Routes.ActivityDetail(it)) },
        )
    }
    deepLinkableComposable<Routes.UsdtWallet> {
        UsdtWalletScreen(
            onBack = { navController.popBackStack() },
            onActivityDetail = { navController.navigateTo(Routes.ActivityDetail(it)) },
        )
    }
    composableWithDefaultTransitions<Routes.UsdtPayment> { entry ->
        val payment = entry.toRoute<Routes.UsdtPayment>()
        UsdtWalletScreen(
            onBack = { navController.popBackStack() },
            initialRecipient = payment.recipient,
            initialAmount = payment.amount,
            onActivityDetail = { navController.navigateTo(Routes.ActivityDetail(it)) },
        )
    }
    deepLinkableComposable<Routes.Savings> {
        val sparkState by walletViewModel.sparkState.collectAsStateWithLifecycle()
        val hasSeenSpendingIntro by settingsViewModel.hasSeenSpendingIntro.collectAsStateWithLifecycle()
        val onchainActivities by activityListViewModel.onchainActivities.collectAsStateWithLifecycle()
        val forceCloseRemainingDuration by appViewModel.forceCloseRemainingDuration.collectAsStateWithLifecycle()

        SavingsWalletScreen(
            onchainActivities = onchainActivities ?: persistentListOf(),
            onAllActivityButtonClick = { navController.navigateToAllActivity(activityListViewModel::clearFilters) },
            onActivityItemClick = {
                navController.navToActivityDetail(
                    activityListViewModel.resolvePublishedRbfActivity(it)
                )
            },
            onEmptyActivityRowClick = { appViewModel.showSheet(Sheet.Receive()) },
            onTransferToSpendingClick = {
                if (sparkState.isUsable && Env.sparkSharesNodeChain) {
                    navController.navigateToTransferSpendingStart(hasSeenSpendingIntro)
                } else {
                    appViewModel.showSheet(Sheet.TransferUnavailable)
                }
            },
            onBackClick = { navController.popBackStack() },
            forceCloseRemainingDuration = forceCloseRemainingDuration,
        )
    }
    deepLinkableComposable<Routes.Spending> {
        val hasSeenSavingsIntro by settingsViewModel.hasSeenSavingsIntro.collectAsStateWithLifecycle()
        val hasSeenSpendingIntro by settingsViewModel.hasSeenSpendingIntro.collectAsStateWithLifecycle()
        val sparkState by walletViewModel.sparkState.collectAsStateWithLifecycle()
        val lightningState by walletViewModel.lightningState.collectAsStateWithLifecycle()
        val lightningActivities by activityListViewModel.lightningActivities.collectAsStateWithLifecycle()

        SpendingWalletScreen(
            channels = lightningState.channels,
            hasSparkBalance = sparkState.shownSpendingSats > 0uL,
            lightningActivities = lightningActivities ?: persistentListOf(),
            onAllActivityButtonClick = { navController.navigateToAllActivity(activityListViewModel::clearFilters) },
            onActivityItemClick = {
                navController.navToActivityDetail(
                    activityListViewModel.resolvePublishedRbfActivity(it)
                )
            },
            onEmptyActivityRowClick = { appViewModel.showSheet(Sheet.Receive()) },
            onTransferToSavingsClick = {
                if (!hasSeenSavingsIntro) {
                    navController.navigateToTransferSavingsIntro()
                } else {
                    navController.navigateToTransferSavings(
                        isSparkOnly = isSparkOnly(lightningState, sparkState.spendingSats),
                        transferViewModel = transferViewModel,
                    )
                }
            },
            onTransferFromSavingsClick = {
                if (sparkState.isUsable && Env.sparkSharesNodeChain) {
                    navController.navigateToTransferSpendingStart(hasSeenSpendingIntro)
                } else {
                    appViewModel.showSheet(Sheet.TransferUnavailable)
                }
            },
            onBackClick = { navController.popBackStack() },
        )
    }
    deepLinkableComposable<Routes.HardwareWallet> {
        val walletId = it.toRoute<Routes.HardwareWallet>().walletId
        val sparkState by walletViewModel.sparkState.collectAsStateWithLifecycle()
        val hasSeenSpendingIntro by settingsViewModel.hasSeenSpendingIntro.collectAsStateWithLifecycle()
        HardwareWalletScreen(
            walletId = walletId,
            onActivityItemClick = {
                navController.navToActivityDetail(
                    activityListViewModel.resolvePublishedRbfActivity(it)
                )
            },
            onTransferToSpendingClick = { walletId ->
                if (sparkState.isUsable && Env.sparkSharesNodeChain) {
                    navController.navigateToTransferSpendingStart(hasSeenSpendingIntro, walletId)
                } else {
                    appViewModel.showSheet(Sheet.TransferUnavailable)
                }
            },
            onBackClick = { navController.popBackStack() },
        )
    }
}

private fun NavGraphBuilder.allActivity(
    activityListViewModel: ActivityListViewModel,
    navController: NavHostController,
) {
    deepLinkableComposable<Routes.AllActivity> {
        AllActivityScreen(
            viewModel = activityListViewModel,
            onBack = { navController.popBackStack() },
            onActivityItemClick = {
                navController.navToActivityDetail(
                    activityListViewModel.resolvePublishedRbfActivity(it)
                )
            },
        )
    }
}

private fun NavGraphBuilder.settings(
    navController: NavHostController,
    settingsViewModel: SettingsViewModel,
) {
    deepLinkableComposable<Routes.Settings> {
        SettingsScreen(navController)
    }
    @Suppress("ForbiddenComment")
    // TODO: display as sheet
    deepLinkableComposable<Routes.QuickPayIntro> {
        QuickPayIntroScreen(
            onBack = { navController.popBackStack() },
            onContinue = {
                settingsViewModel.setQuickPayIntroSeen(true)
                navController.navigateTo(Routes.QuickPaySettings)
            }
        )
    }
    deepLinkableComposable<Routes.QuickPaySettings> {
        QuickPaySettingsScreen(
            onBack = { navController.popBackStack() },
        )
    }
    deepLinkableComposable<Routes.DevSettings> {
        DevSettingsScreen(navController)
    }
    composableWithDefaultTransitions<Routes.LegacyRnRecovery> {
        LegacyRnRecoveryScreen(navController)
    }
    deepLinkableComposable<Routes.Trezor> {
        TrezorScreen(navController)
    }
    deepLinkableComposable<Routes.LdkDebug> {
        LdkDebugScreen(navController)
    }
    deepLinkableComposable<Routes.VssDebug> {
        VssDebugScreen(navController)
    }
    deepLinkableComposable<Routes.ProbingTool> {
        ProbingToolScreen(navController)
    }
    deepLinkableComposable<Routes.FeeSettings> {
        FeeSettingsScreen(navController)
    }
    deepLinkableComposable<Routes.LanguageSettings> {
        LanguageSettingsScreen(
            onBackClick = { navController.popBackStack() },
        )
    }
}

@Composable
private fun PaykitRouteGuard(
    settingsViewModel: SettingsViewModel,
    navController: NavHostController,
    redirectWhenDisabled: Boolean = true,
    disabledContent: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val isPaykitEnabled by settingsViewModel.isPaykitEnabled.collectAsStateWithLifecycle()
    val isPaykitStateLoaded by settingsViewModel.isPaykitStateLoaded.collectAsStateWithLifecycle()

    if (!isPaykitStateLoaded) return

    if (isPaykitEnabled) {
        content()
    } else if (redirectWhenDisabled) {
        LaunchedEffect(Unit) {
            navController.navigateToHome()
        }
    } else {
        disabledContent()
    }
}

/** The Ring contact import keeps contacts in Bitkit's own store until the wallet enrolls: it needs no payments. */
internal fun Routes.opensWithoutPaykitPayments(): Boolean =
    this is Routes.ContactImportOverview || this is Routes.ContactImportSelect

/** Contacts live on the Paykit wallet's allow list, so they open with Paykit payments; without: Coming soon. */
@Composable
private fun ContactsRouteGuard(
    settingsViewModel: SettingsViewModel,
    navController: NavHostController,
    route: Routes? = null,
    content: @Composable () -> Unit,
) {
    val arePaykitPaymentsOn by settingsViewModel.arePaykitPaymentsOn.collectAsStateWithLifecycle()
    if (arePaykitPaymentsOn == null) return

    if (arePaykitPaymentsOn == false && route?.opensWithoutPaykitPayments() != true) {
        ComingSoonScreen(
            onWalletOverviewClick = { navController.navigateToHome() },
            onBackClick = { navController.popBackStack() }
        )
        return
    }
    PaykitRouteGuard(
        settingsViewModel = settingsViewModel,
        navController = navController,
        redirectWhenDisabled = false,
        disabledContent = {
            ComingSoonScreen(
                onWalletOverviewClick = { navController.navigateToHome() },
                onBackClick = { navController.popBackStack() }
            )
        },
        content = content,
    )
}

private fun NavGraphBuilder.paymentRequests(
    navController: NavHostController,
    settingsViewModel: SettingsViewModel,
    appViewModel: AppViewModel,
) {
    composableWithDefaultTransitions<Routes.Subscriptions> { backStackEntry ->
        ContactsRouteGuard(settingsViewModel, navController) {
            val isAuthenticated by settingsViewModel.isPubkyAuthenticated.collectAsStateWithLifecycle()
            val hasSeenProfileIntro by settingsViewModel.hasSeenProfileIntro.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            SubscriptionsScreen(
                viewModel = hiltViewModel(),
                onBack = { navController.popBackStack() },
                onDetails = { navController.navigateTo(Routes.SubscriptionDetail(it)) },
                onReview = { appViewModel.showSheet(Sheet.Subscription(SubscriptionRoute.Review(it))) },
                onCreateSubscription = { appViewModel.showSheet(Sheet.CreateSubscription()) },
                onAllowance = { appViewModel.showSheet(Sheet.Allowance(it)) },
                showPayments = backStackEntry.toRoute<Routes.Subscriptions>().showPayments,
                pendingPaymentRequestCount = appViewModel.payableRequestCount.collectAsStateWithLifecycle().value,
                paymentsContent = { topPadding ->
                    PaymentRequestsScreen(
                        onBack = { navController.popBackStack() },
                        onPay = { appViewModel.openPaymentRequest(it) },
                        onRequestPayment = {
                            appViewModel.showSheet(Sheet.Receive(route = ReceiveRoute.PaymentRequestRecipient))
                        },
                        onAddContact = {
                            when {
                                isAuthenticated -> navController.navigateTo(Routes.Contacts(showAddContactSheet = true))
                                else -> scope.launch {
                                    navController.navigateToProfile(
                                        settingsViewModel.pubkyIdentityExists,
                                        hasSeenProfileIntro,
                                    )
                                }
                            }
                        },
                        onDetails = { navController.navigateTo(Routes.PaymentRequestDetails(it)) },
                        showsNavigationBar = false,
                        topPadding = topPadding,
                    )
                },
            )
        }
    }
    composableWithDefaultTransitions<Routes.SubscriptionDetail> { backStackEntry ->
        ContactsRouteGuard(settingsViewModel, navController) {
            SubscriptionDetailScreen(
                viewModel = hiltViewModel(),
                id = backStackEntry.toRoute<Routes.SubscriptionDetail>().key,
                onBack = { navController.popBackStack() },
                onMoreInfo = { appViewModel.showSheet(Sheet.Subscription(SubscriptionRoute.Details(it))) },
                onCancel = { appViewModel.showSheet(Sheet.Subscription(SubscriptionRoute.Cancel(it))) },
            )
        }
    }
    composableWithDefaultTransitions<Routes.PaymentRequestDetails> { backStackEntry ->
        ContactsRouteGuard(settingsViewModel, navController) {
            IncomingPaymentRequestDetailsScreen(
                key = backStackEntry.toRoute<Routes.PaymentRequestDetails>().key,
                onBack = { navController.popBackStack() },
                onPay = { request, tags -> appViewModel.openPaymentRequest(request, tags) },
            )
        }
    }
}

private fun NavGraphBuilder.contacts(
    navController: NavHostController,
    settingsViewModel: SettingsViewModel,
    appViewModel: AppViewModel,
    activityListViewModel: ActivityListViewModel,
) {
    deepLinkableComposable<Routes.Contacts> { backStackEntry ->
        ContactsRouteGuard(settingsViewModel, navController) {
            val route = backStackEntry.toRoute<Routes.Contacts>()
            val viewModel: ContactsViewModel = hiltViewModel()
            ContactsScreen(
                viewModel = viewModel,
                onBackClick = { navController.popBackStack() },
                onClickMyProfile = { navController.navigateTo(Routes.Profile) },
                onClickContact = { navController.navigateTo(Routes.ContactDetail(it)) },
                onAddContact = { navController.navigateTo(Routes.AddContact(it)) },
                onScanQr = {
                    appViewModel.showScannerSheet(isPubkyScan = true) { scannedData ->
                        navController.navigateTo(Routes.AddContact(PubkyContactLink.publicKeyOrInput(scannedData)))
                    }
                },
                onOpenImport = { navController.navigateTo(Routes.ContactImportOverview) },
                openAddContactSheet = route.showAddContactSheet,
            )
        }
    }
    deepLinkableComposable<Routes.ContactsIntro> {
        ContactsRouteGuard(settingsViewModel, navController) {
            val isAuthenticated by settingsViewModel.isPubkyAuthenticated.collectAsStateWithLifecycle()
            val hasSeenProfileIntro by settingsViewModel.hasSeenProfileIntro.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            ContactsIntroScreen(
                onContinue = {
                    settingsViewModel.setHasSeenContactsIntro(true)
                    when {
                        isAuthenticated -> navController.navigateTo(
                            Routes.Contacts(showAddContactSheet = true)
                        ) { popUpTo(Routes.Home) }

                        else -> scope.launch {
                            navController.navigateToProfile(
                                settingsViewModel.pubkyIdentityExists,
                                hasSeenProfileIntro,
                            ) { popUpTo(Routes.Home) }
                        }
                    }
                },
                onBackClick = { navController.popBackStack() },
            )
        }
    }
    deepLinkableComposable<Routes.ContactDetail> { backStackEntry ->
        ContactsRouteGuard(settingsViewModel, navController) {
            val route = backStackEntry.toRoute<Routes.ContactDetail>()
            val viewModel: ContactDetailViewModel = hiltViewModel()
            val openingContact by appViewModel.openingContact.collectAsStateWithLifecycle()
            CancelContactPaymentOnLeave(appViewModel)
            ContactDetailScreen(
                viewModel = viewModel,
                isOpeningPayment = openingContact != null,
                onBackClick = { navController.popBackStack() },
                onActivityClick = { navController.navigateTo(Routes.ContactActivity(it)) },
                showDeleteAction = route.showDeleteAction,
                onContactDeleted = {
                    navController.navigateTo(Routes.Contacts()) { popUpTo(Routes.Home) }
                },
                onEditContact = { navController.navigateTo(Routes.EditContact(it)) },
                onRequestPayment = {
                    appViewModel.showSheet(Sheet.Receive(route = ReceiveRoute.PaymentRequestAmount(it)))
                },
                onPay = { appViewModel.openContactPayment(it) },
                onCancelPay = { appViewModel.cancelContactPaymentOpening() },
            )
        }
    }
    deepLinkableComposable<Routes.ContactActivity> {
        ContactsRouteGuard(settingsViewModel, navController) {
            val viewModel: ContactActivityViewModel = hiltViewModel()
            ContactActivityScreen(
                viewModel = viewModel,
                onBackClick = { navController.popBackStack() },
                onActivityItemClick = {
                    navController.navToActivityDetail(
                        activityListViewModel.resolvePublishedRbfActivity(it)
                    )
                },
            )
        }
    }
    deepLinkableComposable<Routes.AddContact> {
        ContactsRouteGuard(settingsViewModel, navController) {
            val viewModel: AddContactViewModel = hiltViewModel()
            val openingContact by appViewModel.openingContact.collectAsStateWithLifecycle()
            CancelContactPaymentOnLeave(appViewModel)
            AddContactScreen(
                viewModel = viewModel,
                isOpeningPayment = openingContact != null,
                onBackClick = { navController.popBackStack() },
                onContactSaved = { publicKey -> navController.navigateToSavedContact(publicKey) },
                onPay = { appViewModel.openContactPayment(it) },
            )
        }
    }
    deepLinkableComposable<Routes.EditContact> {
        ContactsRouteGuard(settingsViewModel, navController) {
            val viewModel: EditContactViewModel = hiltViewModel()
            EditContactScreen(
                viewModel = viewModel,
                onBackClick = { navController.popBackStack() },
                onContactDeleted = {
                    navController.navigateTo(Routes.Contacts()) { popUpTo(Routes.Home) }
                },
            )
        }
    }
    deepLinkableComposable<Routes.ContactImportOverview> {
        ContactsRouteGuard(settingsViewModel, navController, Routes.ContactImportOverview) {
            val viewModel: ContactImportOverviewViewModel = hiltViewModel()
            ContactImportOverviewScreen(
                viewModel = viewModel,
                onBackClick = { navController.popBackStack() },
                onNavigateToSelect = { navController.navigateTo(Routes.ContactImportSelect) },
                onImportComplete = {
                    navController.navigateTo(Routes.PayContacts) { popUpTo(Routes.Home) }
                },
            )
        }
    }
    deepLinkableComposable<Routes.ContactImportSelect> {
        ContactsRouteGuard(settingsViewModel, navController, Routes.ContactImportSelect) {
            val viewModel: ContactImportSelectViewModel = hiltViewModel()
            ContactImportSelectScreen(
                viewModel = viewModel,
                onBackClick = { navController.popBackStack() },
                onImportComplete = {
                    navController.navigateTo(Routes.PayContacts) { popUpTo(Routes.Home) }
                },
            )
        }
    }
}

private fun NavGraphBuilder.profile(
    navController: NavHostController,
    settingsViewModel: SettingsViewModel,
    appViewModel: AppViewModel,
) {
    deepLinkableComposable<Routes.Profile> {
        PaykitRouteGuard(
            settingsViewModel = settingsViewModel,
            navController = navController,
            redirectWhenDisabled = false,
            disabledContent = {
                ComingSoonScreen(
                    onWalletOverviewClick = { navController.navigateToHome() },
                    onBackClick = { navController.popBackStack() }
                )
            },
        ) {
            val viewModel: ProfileViewModel = hiltViewModel()
            ProfileScreen(
                viewModel = viewModel,
                onBackClick = { navController.popBackStack() },
                onEditProfile = { navController.navigateTo(Routes.EditProfile) },
                onAuthorizedApps = { navController.navigateTo(Routes.AuthorizedApps) },
            )
        }
    }
    composableWithDefaultTransitions<Routes.AuthorizedApps> {
        PaykitRouteGuard(settingsViewModel, navController) {
            val viewModel: AuthorizedAppsViewModel = hiltViewModel()
            AuthorizedAppsScreen(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
            )
        }
    }
    deepLinkableComposable<Routes.ProfileIntro> {
        PaykitRouteGuard(settingsViewModel, navController) {
            ProfileIntroScreen(
                onContinue = {
                    settingsViewModel.setHasSeenProfileIntro(true)
                    navController.navigateTo(Routes.PubkyChoice)
                },
                onBackClick = { navController.popBackStack() },
            )
        }
    }
    deepLinkableComposable<Routes.PubkyChoice> {
        PaykitRouteGuard(settingsViewModel, navController) {
            val viewModel: PubkyChoiceViewModel = hiltViewModel()
            PubkyChoiceScreen(
                viewModel = viewModel,
                onNavigateToCreateProfile = { navController.navigateTo(Routes.CreateProfile) },
                onNavigateToContactImportOverview = {
                    navController.navigateTo(Routes.ContactImportOverview) { popUpTo(Routes.Home) }
                },
                onNavigateToPayContacts = {
                    navController.navigateTo(Routes.PayContacts) { popUpTo(Routes.Home) }
                },
                onNavigateToProfile = {
                    navController.navigateTo(Routes.Profile) { popUpTo(Routes.Home) }
                },
                onBackClick = { navController.popBackStack() },
            )
        }
    }
    deepLinkableComposable<Routes.CreateProfile> {
        PaykitRouteGuard(settingsViewModel, navController) {
            val viewModel: CreateProfileViewModel = hiltViewModel()
            CreateProfileScreen(
                viewModel = viewModel,
                onNavigateToPayContacts = {
                    navController.navigateTo(Routes.PayContacts) { popUpTo(Routes.Home) }
                },
                onBackClick = { navController.popBackStack() },
            )
        }
    }
    deepLinkableComposable<Routes.EditProfile> {
        PaykitRouteGuard(settingsViewModel, navController) {
            val hasSeenProfileIntro by settingsViewModel.hasSeenProfileIntro.collectAsStateWithLifecycle()
            val viewModel: EditProfileViewModel = hiltViewModel()
            EditProfileScreen(
                viewModel = viewModel,
                onBackClick = { navController.popBackStack() },
                onExitProfile = {
                    val nextRoute = if (hasSeenProfileIntro) {
                        Routes.PubkyChoice
                    } else {
                        Routes.ProfileIntro
                    }
                    navController.navigateTo(nextRoute) { popUpTo(Routes.Home) }
                },
                onManageSubscriptions = { navController.navigateTo(Routes.Subscriptions()) },
                onDeletionOpenChange = appViewModel::setProfileDeletionOpen,
            )
        }
    }
    deepLinkableComposable<Routes.PayContacts> {
        PaykitRouteGuard(settingsViewModel, navController) {
            val viewModel: PayContactsViewModel = hiltViewModel()
            PayContactsScreen(
                viewModel = viewModel,
                onContinue = {
                    navController.navigateTo(Routes.Profile) { popUpTo(Routes.Home) }
                },
                onBackClick = { navController.popBackStack() },
            )
        }
    }
}

private fun NavGraphBuilder.shop(
    navController: NavHostController,
    settingsViewModel: SettingsViewModel,
    appViewModel: AppViewModel,
) {
    deepLinkableComposable<Routes.ShopIntro> {
        ShopIntroScreen(
            onContinue = {
                settingsViewModel.setHasSeenShopIntro(true)
                navController.navigateTo(Routes.ShopDiscover)
            },
            onBackClick = {
                navController.popBackStack()
            }
        )
    }
    deepLinkableComposable<Routes.ShopDiscover> {
        val context = LocalContext.current
        ShopDiscoverScreen(
            onBack = { navController.popBackStack() },
            navigateWebView = { page, title ->
                navController.navigateTo(Routes.ShopWebView(page = page, title = title))
            },
            navigateMarket = { categoryId -> openPubkyMarket(context, categoryId) },
        )
    }
    deepLinkableComposable<Routes.ShopWebView> {
        val blockedNavigationMessage = stringResource(R.string.other__shop__external_link_blocked)
        ShopWebViewScreen(
            onClose = { navController.navigateToHome() },
            onBack = { navController.popBackStack() },
            page = it.toRoute<Routes.ShopWebView>().page,
            title = it.toRoute<Routes.ShopWebView>().title,
            onPaymentIntent = { data ->
                appViewModel.onScanResult(data, allowPubkyAuth = false)
            },
            onBlockedNavigation = {
                appViewModel.toast(
                    type = Toast.ToastType.WARNING,
                    title = blockedNavigationMessage,
                )
            },
        )
    }
}

private fun NavGraphBuilder.generalSettingsSubScreens(
    navController: NavHostController,
    appViewModel: AppViewModel,
    settingsViewModel: SettingsViewModel,
) {
    deepLinkableComposable<Routes.WidgetsSettings> {
        WidgetsSettingsScreen(navController)
    }

    deepLinkableComposable<Routes.TagsSettings> {
        TagsSettingsScreen(navController)
    }
    deepLinkableComposable<Routes.HardwareWalletsSettings> {
        HardwareWalletsSettingsScreen(
            navController = navController,
            onClickAdd = { appViewModel.showSheet(Sheet.Hardware()) },
        )
    }
    deepLinkableComposable<Routes.BackgroundPaymentsSettings> {
        BackgroundPaymentsSettings(
            onBack = { navController.popBackStack() },
        )
    }
    deepLinkableComposable<Routes.BackgroundPaymentsIntro> {
        val notificationPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            settingsViewModel.setNotificationPreference(granted)
        }
        BackgroundPaymentsIntroScreen(
            onBack = { navController.popBackStack() },
            onEnable = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                navController.navigateTo(Routes.BackgroundPaymentsSettings)
            },
        )
    }
}

private fun NavGraphBuilder.advancedSettingsSubScreens(navController: NavHostController) {
    deepLinkableComposable<Routes.CoinSelectPreference> {
        CoinSelectPreferenceScreen(navController)
    }
    deepLinkableComposable<Routes.ElectrumConfig> {
        ElectrumConfigScreen(navController)
    }
    deepLinkableComposable<Routes.RgsServer> {
        RgsServerScreen(navController)
    }
    deepLinkableComposable<Routes.AddressTypePreference> {
        AddressTypePreferenceScreen(navController)
    }
    deepLinkableComposable<Routes.AddressViewer> {
        AddressViewerScreen(navController)
    }
    deepLinkableComposable<Routes.WatchOnlyAccounts> {
        WatchOnlyAccountsScreen(navController)
    }

    deepLinkableComposable<Routes.NodeInfo> {
        NodeInfoScreen(navController)
    }
}

private fun NavGraphBuilder.transactionSpeedSettings(navController: NavHostController) {
    deepLinkableComposable<Routes.TransactionSpeedSettings> {
        TransactionSpeedSettingsScreen(navController)
    }
    deepLinkableComposable<Routes.CustomFeeSettings> {
        CustomFeeSettingsScreen(navController)
    }
}

private fun NavGraphBuilder.pinManagement(navController: NavHostController) {
    deepLinkableComposable<Routes.PinManagement> {
        PinManagementScreen(navController)
    }
}

private fun NavGraphBuilder.defaultUnitSettings(
    currencyViewModel: CurrencyViewModel,
    navController: NavHostController,
) {
    deepLinkableComposable<Routes.DefaultUnitSettings> {
        DefaultUnitSettingsScreen(currencyViewModel, navController)
    }
}

private fun NavGraphBuilder.localCurrencySettings(
    currencyViewModel: CurrencyViewModel,
    navController: NavHostController,
) {
    deepLinkableComposable<Routes.LocalCurrencySettings> {
        LocalCurrencySettingsScreen(currencyViewModel, navController)
    }
}

private fun NavGraphBuilder.backupSettings(
    navController: NavHostController,
) {
    deepLinkableComposable<Routes.BackupSettings> {
        BackupSettingsScreen(navController)
    }
}

private fun NavGraphBuilder.resetAndRestoreSettings(
    navController: NavHostController,
) {
    deepLinkableComposable<Routes.ResetAndRestoreSettings> {
        ResetAndRestoreScreen(navController)
    }
}

private fun NavGraphBuilder.lightningConnections(
    navController: NavHostController,
    walletViewModel: WalletViewModel,
    transferViewModel: TransferViewModel,
) {
    navigationWithDefaultTransitions<Routes.ConnectionsNav>(
        startDestination = Routes.LightningConnections,
    ) {
        deepLinkableComposable<Routes.LightningConnections> {
            val parentEntry = remember(it) { navController.getBackStackEntry(Routes.ConnectionsNav) }
            val viewModel = hiltViewModel<LightningConnectionsViewModel>(parentEntry)
            LightningConnectionsScreen(navController, viewModel)
        }
        deepLinkableComposable<Routes.ChannelDetail> {
            val route = it.toRoute<Routes.ChannelDetail>()
            ChannelDetailScreen(
                channelId = route.channelId,
                navController = navController,
            )
        }
        deepLinkableComposable<Routes.SparkDetail> {
            val lightningState by walletViewModel.lightningState.collectAsStateWithLifecycle()
            val sparkState by walletViewModel.sparkState.collectAsStateWithLifecycle()
            val hasSeenSavingsIntro = settingsViewModel?.hasSeenSavingsIntro
                ?.collectAsStateWithLifecycle()?.value == true
            SparkDetailScreen(
                onBack = { navController.popBackStack() },
                onTransferToSavings = {
                    if (hasSeenSavingsIntro) {
                        navController.navigateToTransferSavings(
                            isSparkOnly = isSparkOnly(lightningState, sparkState.spendingSats),
                            transferViewModel = transferViewModel,
                        )
                    } else {
                        navController.navigateToTransferSavingsIntro()
                    }
                },
                onEmergencyExit = { showsResult ->
                    navController.navigateTo(if (showsResult) Routes.SparkExitProgress else Routes.SparkExitIntro)
                },
            )
        }
        sparkExit(navController)
        deepLinkableComposable<Routes.CloseConnection> {
            val route = it.toRoute<Routes.CloseConnection>()
            CloseConnectionScreen(
                channelId = route.channelId,
                navController = navController,
            )
        }
    }
}

private fun NavGraphBuilder.sparkExit(navController: NavHostController) {
    @Composable
    fun exitViewModel(entry: NavBackStackEntry): SparkExitViewModel {
        val parentEntry = remember(entry) { navController.getBackStackEntry(Routes.ConnectionsNav) }
        return hiltViewModel<SparkExitViewModel>(parentEntry)
    }
    // Progress always sits right above the screen it returns to: Spark, which starting an exit pops back to first,
    // or the screen that opened it directly, such as App Status. Once progress is gone, a second call pops nothing.
    val leaveExit = { navController.popBackStack<Routes.SparkExitProgress>(inclusive = true) }
    val openProgress = {
        navController.popBackStack<Routes.SparkDetail>(inclusive = false)
        navController.navigateTo(Routes.SparkExitProgress)
    }
    composableWithDefaultTransitions<Routes.SparkExitIntro> {
        SparkExitIntroScreen(
            onBack = { navController.popBackStack() },
            onContinue = { navController.navigateTo(Routes.SparkExitQuote) },
        )
    }
    composableWithDefaultTransitions<Routes.SparkExitQuote> {
        val viewModel = exitViewModel(it)
        SparkExitStartedEffect(viewModel, openProgress)
        SparkExitQuoteScreen(
            viewModel = viewModel,
            onBack = { navController.popBackStack() },
            onContinue = { needsFunding ->
                navController.navigateTo(if (needsFunding) Routes.SparkExitFunding else Routes.SparkExitConfirm)
            },
        )
    }
    composableWithDefaultTransitions<Routes.SparkExitFunding> {
        val viewModel = exitViewModel(it)
        SparkExitStartedEffect(viewModel, openProgress)
        SparkExitFundingScreen(
            viewModel = viewModel,
            onBack = { navController.popBackStack() },
            onPayFromSavings = { navController.navigateTo(Routes.SparkExitConfirm) },
            onPayExternally = { navController.navigateTo(Routes.SparkExitPay) },
        )
    }
    composableWithDefaultTransitions<Routes.SparkExitPay> {
        SparkExitPayScreen(
            viewModel = exitViewModel(it),
            onBack = { navController.popBackStack() },
            onStart = openProgress,
        )
    }
    composableWithDefaultTransitions<Routes.SparkExitConfirm> {
        SparkExitConfirmScreen(
            viewModel = exitViewModel(it),
            onBack = { navController.popBackStack() },
            onStart = openProgress,
        )
    }
    composableWithDefaultTransitions<Routes.SparkExitProgress> {
        SparkExitProgressScreen(
            viewModel = exitViewModel(it),
            onDone = { leaveExit() },
            onWalletOverview = { navController.navigateToHome() },
            onPayHigherFee = { navController.navigateTo(Routes.SparkExitFeeBump) },
        )
    }
    composableWithDefaultTransitions<Routes.SparkExitFeeBump> {
        SparkExitFeeBumpScreen(
            viewModel = exitViewModel(it),
            onBack = { navController.popBackStack() },
            onDone = { navController.popBackStack() },
        )
    }
}

private fun NavGraphBuilder.activityItem(
    activityListViewModel: ActivityListViewModel,
    navController: NavHostController,
    settingsViewModel: SettingsViewModel,
) {
    deepLinkableComposable<Routes.ActivityDetail> {
        val route = it.toRoute<Routes.ActivityDetail>()
        ActivityDetailScreen(
            listViewModel = activityListViewModel,
            route = route,
            onExploreClick = { id -> navController.navigateToActivityExplore(id, route.walletId) },
            onAssignContactClick = { id -> navController.navigateTo(Routes.ActivityAssignContact(id)) },
            onChannelClick = { channelId ->
                navController.navigateTo(Routes.ChannelDetail(channelId))
            },
            onBackClick = { navController.popBackStack() },
            onCloseClick = { navController.navigateToHome() },
        )
    }
    deepLinkableComposable<Routes.ActivityAssignContact> {
        ContactsRouteGuard(settingsViewModel, navController) {
            val route = it.toRoute<Routes.ActivityAssignContact>()
            ActivityAssignContactScreen(
                activityId = route.id,
                onBackClick = { navController.popBackStack() },
            )
        }
    }
    deepLinkableComposable<Routes.ActivityExplore> {
        ActivityExploreScreen(
            route = it.toRoute(),
            onBackClick = { navController.popBackStack() },
        )
    }
}

private fun NavGraphBuilder.authCheck(
    navController: NavHostController,
) {
    composableWithDefaultTransitions<Routes.AuthCheck> {
        val route = it.toRoute<Routes.AuthCheck>()
        AuthCheckScreen(
            route = route,
            navController = navController,
        )
    }
}

private fun NavGraphBuilder.logs(
    navController: NavHostController,
) {
    deepLinkableComposable<Routes.Logs> {
        LogsScreen(navController)
    }
    deepLinkableComposable<Routes.LogDetail> {
        val route = it.toRoute<Routes.LogDetail>()
        LogDetailScreen(
            navController = navController,
            fileName = route.fileName,
        )
    }
}

private fun NavGraphBuilder.suggestions(
    navController: NavHostController,
) {
    deepLinkableComposable<Routes.BuyIntro> {
        BuyIntroScreen(
            onBackClick = { navController.popBackStack() }
        )
    }
}

private fun NavGraphBuilder.recoveryMode(
    navController: NavHostController,
    appViewModel: AppViewModel,
) {
    composableWithDefaultTransitions<Routes.RecoveryMode> {
        RecoveryModeScreen(
            onNavigateToSeed = {
                navController.navigateTo(Routes.RecoveryMnemonic)
            },
            appViewModel = appViewModel
        )
    }
    composableWithDefaultTransitions<Routes.RecoveryMnemonic> {
        RecoveryMnemonicScreen(
            onNavigateBack = {
                navController.popBackStack()
            }
        )
    }
}

private fun NavGraphBuilder.support(
    navController: NavHostController,
) {
    deepLinkableComposable<Routes.Support> {
        SupportScreen(navController)
    }

    deepLinkableComposable<Routes.AppStatus> {
        AppStatusScreen(navController)
    }

    deepLinkableComposable<Routes.ReportIssue> {
        val route = it.toRoute<Routes.ReportIssue>()
        ReportIssueScreen(
            prefillMessage = route.prefillMessage,
            onBack = { navController.popBackStack() },
            navigateResultScreen = { isSuccess ->
                if (isSuccess) {
                    navController.navigateTo(Routes.ReportIssueSuccess)
                } else {
                    navController.navigateTo(Routes.ReportIssueFailure)
                }
            }
        )
    }

    deepLinkableComposable<Routes.ReportIssueSuccess> {
        ReportIssueResultScreen(
            isSuccess = true,
            onBack = { navController.popBackStack() },
            onClose = { navController.navigateToHome() },
        )
    }

    deepLinkableComposable<Routes.ReportIssueFailure> {
        ReportIssueResultScreen(
            isSuccess = false,
            onBack = { navController.popBackStack() },
            onClose = { navController.navigateToHome() },
        )
    }
}

private fun NavGraphBuilder.widgets(
    navController: NavHostController,
    settingsViewModel: SettingsViewModel,
    appViewModel: AppViewModel,
    onNavigateHomeWidgets: () -> Unit,
) {
    deepLinkableComposable<Routes.WidgetsIntro> {
        val showWidgets by settingsViewModel.showWidgets.collectAsStateWithLifecycle()

        WidgetsIntroScreen(
            onViewOrganize = {
                settingsViewModel.setHasSeenWidgetsIntro(true)
                if (showWidgets) {
                    onNavigateHomeWidgets()
                } else {
                    appViewModel.showSheet(Sheet.Widgets())
                }
            },
            onAddWidget = {
                settingsViewModel.setHasSeenWidgetsIntro(true)
                appViewModel.showSheet(Sheet.Widgets())
            },
            onBackClick = { navController.popBackStack() },
        )
    }
}

// endregion

// region events
/** Replaces Add Contact, whatever key form it was opened with, by the saved contact. */
fun NavController.navigateToSavedContact(publicKey: String) {
    navigateTo(Routes.ContactDetail(publicKey, showDeleteAction = true)) {
        popUpTo<Routes.AddContact> { inclusive = true }
    }
}

fun NavController.navigateToHome() {
    val popped = popBackStack<Routes.Home>(inclusive = false)
    if (!popped) {
        navigateTo(Routes.Home) { popUpTo(graph.startDestinationId) }
    }
}

fun NavController.navigateToAllActivity(onClearFilters: () -> Unit) {
    onClearFilters()
    navigateTo(Routes.AllActivity)
}

/**
 * Navigates to [route] with [launchSingleTop] always enabled to prevent
 * duplicate destinations on the back stack (e.g. from double-taps).
 *
 * Use the optional [builder] to add extra nav options like `popUpTo`.
 */
inline fun <reified T : Any> NavController.navigateTo(
    route: T,
    noinline builder: NavOptionsBuilder.() -> Unit = {},
) {
    navigate(route) {
        builder()
        launchSingleTop = true
    }
}

fun NavController.navigateToUsdtPayment(payment: Routes.UsdtPayment) {
    navigateTo(payment) { popUpTo<Routes.UsdtPayment> { inclusive = true } }
}

fun profileDestination(identityExists: Boolean?, hasSeenIntro: Boolean): Routes.DeepLinkable? = when (identityExists) {
    true -> Routes.Profile
    false -> if (hasSeenIntro) Routes.PubkyChoice else Routes.ProfileIntro
    null -> null
}

suspend fun NavController.navigateToProfile(
    identityExists: Flow<Boolean?>,
    hasSeenIntro: Boolean,
    builder: NavOptionsBuilder.() -> Unit = {},
) {
    val origin = currentBackStackEntry
    val destination = requireNotNull(profileDestination(identityExists.filterNotNull().first(), hasSeenIntro))
    if (currentBackStackEntry != origin) return
    navigateTo(destination, builder)
}

fun NavController.navigateToPinManagement() = navigateTo(Routes.PinManagement)

fun NavController.navigateToAuthCheck(
    showLogoOnPin: Boolean = false,
    requirePin: Boolean = false,
    requireBiometrics: Boolean = false,
    onSuccessActionId: String,
    builder: NavOptionsBuilder.() -> Unit = {},
) = navigateTo(
    route = Routes.AuthCheck(
        showLogoOnPin = showLogoOnPin,
        requirePin = requirePin,
        requireBiometrics = requireBiometrics,
        onSuccessActionId = onSuccessActionId,
    ),
    builder = builder,
)

fun NavController.navigateToDefaultUnitSettings() = navigateTo(Routes.DefaultUnitSettings)

fun NavController.navigateToLocalCurrencySettings() = navigateTo(Routes.LocalCurrencySettings)

fun NavController.navigateToBackupSettings() = navigateTo(Routes.BackupSettings)

fun NavController.navigateToDevSettings() = navigateTo(Routes.DevSettings)

fun NavController.navigateToTransferSavingsIntro() = navigateTo(Routes.SavingsIntro)

/** Opens Transfer to Savings, past the availability note when only Spark's balance moves: it lands at once. */
fun NavController.navigateToTransferSavings(isSparkOnly: Boolean, transferViewModel: TransferViewModel) {
    if (!isSparkOnly) {
        navigateTo(Routes.SavingsAvailability)
        return
    }
    transferViewModel.beginSavingsTransfer()
    navigateTo(Routes.SavingsConfirm)
}

/** Spark holds the whole spending balance: the node runs, so its channel list is loaded, and none is open. */
internal fun isSparkOnly(lightningState: LightningState, sparkSpendingSats: ULong) =
    lightningState.nodeLifecycleState.isRunning() &&
        lightningState.channels.filterOpen().isEmpty() &&
        sparkSpendingSats > 0uL

/**
 * Exits the savings transfer to home. The coop close retry job holds on to this callback for up to
 * 30 minutes, so it is ignored unless the savings progress screen that owns it is still on screen.
 * Matching the whole transfer graph would also pop a transfer to spending the user started since.
 */
fun NavController.navigateOnSavingsTransferExit() {
    val isOnSavingsProgress = currentDestination?.hasRoute<Routes.SavingsProgress>() == true
    if (!isOnSavingsProgress) return
    navigateToHome()
}

internal fun shouldDismissSheetForScreenLink(handled: Boolean, currentSheet: Sheet?): Boolean =
    handled && currentSheet != null

internal fun receiveSheetPresentationKey(sheet: Sheet.Receive): String = sheet.presentationId

internal fun receiveStoreKey(sheet: Sheet.Receive) = "receive:${sheet.presentationId}"

internal fun createSubscriptionStoreKey(sheet: Sheet.CreateSubscription) = "createsub:${sheet.presentationId}"

internal fun subscriptionStoreKey(sheet: Sheet.Subscription) = "subscription:${sheet.presentationId}"

internal fun allowanceStoreKey(sheet: Sheet.Allowance) = "allowance:${sheet.presentationId}"

/** Whether [sheet], the one on screen, still shows the presentation of the ViewModel store [key]. */
internal fun keepsPresentationStore(sheet: Sheet?, key: String): Boolean = when (sheet) {
    is Sheet.Receive -> key == receiveStoreKey(sheet)
    is Sheet.CreateSubscription -> key == createSubscriptionStoreKey(sheet)
    is Sheet.Subscription -> key == subscriptionStoreKey(sheet)
    is Sheet.Allowance -> key == allowanceStoreKey(sheet)
    is Sheet.Widgets -> key.startsWith(WIDGETS_STORE_KEY_PREFIX)
    else -> false
}

fun NavController.navigateToTransferFunding() = navigateTo(Routes.Funding)

fun NavController.navigateToTransferIntro() = navigateTo(Routes.TransferIntro)

fun NavController.navigateToTransferSpendingStart(hasSeenSpendingIntro: Boolean) =
    navigateTo(transferSpendingStartRoute(hasSeenSpendingIntro))

internal fun transferSpendingStartRoute(hasSeenSpendingIntro: Boolean): Routes = when {
    hasSeenSpendingIntro -> Routes.SparkFundingNav
    else -> Routes.SpendingIntro
}

fun NavController.navigateToTransferSpendingStart(hasSeenSpendingIntro: Boolean, walletId: String) =
    navigateTo(transferSpendingStartRoute(hasSeenSpendingIntro, walletId))

/** Where Funding's hardware row starts Transfer to Spending, from a funded wallet first; null when none is paired. */
internal fun fundingHardwareRoute(wallets: List<HwWalletBalance>, hasSeenSpendingIntro: Boolean): Routes? {
    val wallet = wallets.firstOrNull { it.sats > 0uL } ?: wallets.firstOrNull() ?: return null
    return transferSpendingStartRoute(hasSeenSpendingIntro, wallet.id)
}

internal fun transferSpendingStartRoute(hasSeenSpendingIntro: Boolean, walletId: String): Routes = when {
    hasSeenSpendingIntro -> Routes.SpendingAmountHw(walletId)
    else -> Routes.SpendingIntroHw(walletId)
}

/** Shows the transfer's progress in place of its confirm screen, so going back cannot swipe it again. */
fun NavController.navigateToSettingUp() = navigateTo(Routes.SettingUp()) {
    popUpTo<Routes.SpendingConfirm> { inclusive = true }
}

/** Opens the progress of the deposit in [txid], as the transfer banner on Home does. */
fun NavController.navigateToTransferProgress(txid: String) = navigateTo(Routes.SettingUp(txid))

fun NavController.navToActivityDetail(activity: Activity) = navigateTo(
    Routes.ActivityDetail(
        id = activity.rawId(),
        walletId = activity.walletId(),
    )
)

fun NavController.navigateToActivityExplore(id: String, walletId: String?) =
    navigateTo(Routes.ActivityExplore(id, walletId))

fun NavController.navigateToLogDetail(fileName: String) = navigateTo(Routes.LogDetail(fileName))

fun NavController.navigateToTransactionSpeedSettings() = navigateTo(Routes.TransactionSpeedSettings)

fun NavController.navigateToCustomFeeSettings() = navigateTo(Routes.CustomFeeSettings)

fun NavController.navigateToWidgetsSettings() = navigateTo(Routes.WidgetsSettings)

fun NavController.navigateToQuickPaySettings(hasSeenIntro: Boolean = true) =
    navigateTo(if (hasSeenIntro) Routes.QuickPaySettings else Routes.QuickPayIntro)

fun NavController.navigateToTagsSettings() = navigateTo(Routes.TagsSettings)

fun NavController.navigateToLanguageSettings() = navigateTo(Routes.LanguageSettings)

// endregion

@Stable
sealed interface Routes {
    sealed interface DeepLinkable : Routes

    sealed interface InternalOnly : Routes

    @Serializable
    data object Home : Routes.DeepLinkable

    @Serializable
    data object Savings : Routes.DeepLinkable

    @Serializable
    data object Spending : Routes.DeepLinkable

    @Serializable
    data class HardwareWallet(val walletId: String) : Routes.DeepLinkable

    @Serializable
    data object UsdtWallet : Routes.DeepLinkable

    @Serializable
    data object UsdtDeposits : Routes.InternalOnly

    @Serializable
    data class UsdtActivity(val transferId: String) : Routes.InternalOnly

    @Serializable
    data class UsdtPayment(val recipient: String, val amount: String) : Routes.InternalOnly

    @Serializable
    data object Settings : Routes.DeepLinkable

    @Serializable
    data object NodeInfo : Routes.DeepLinkable

    @Serializable
    data object WidgetsSettings : Routes.DeepLinkable

    @Serializable
    data object TransactionSpeedSettings : Routes.DeepLinkable

    @Serializable
    data object TagsSettings : Routes.DeepLinkable

    @Serializable
    data object HardwareWalletsSettings : Routes.DeepLinkable

    @Serializable
    data object CoinSelectPreference : Routes.DeepLinkable

    @Serializable
    data object ElectrumConfig : Routes.DeepLinkable

    @Serializable
    data object RgsServer : Routes.DeepLinkable

    @Serializable
    data object AddressTypePreference : Routes.DeepLinkable

    @Serializable
    data object WatchOnlyAccounts : Routes.DeepLinkable

    @Serializable
    data object CustomFeeSettings : Routes.DeepLinkable

    @Serializable
    data object AddressViewer : Routes.DeepLinkable

    @Serializable
    data object PinManagement : Routes.DeepLinkable

    @Serializable
    data class AuthCheck(
        val showLogoOnPin: Boolean = false,
        val requirePin: Boolean = false,
        val requireBiometrics: Boolean = false,
        val onSuccessActionId: String,
    ) : Routes.InternalOnly

    @Serializable
    data object DefaultUnitSettings : Routes.DeepLinkable

    @Serializable
    data object LocalCurrencySettings : Routes.DeepLinkable

    @Serializable
    data object BackupSettings : Routes.DeepLinkable

    @Serializable
    data object ResetAndRestoreSettings : Routes.DeepLinkable

    @Serializable
    data object Logs : Routes.DeepLinkable

    @Serializable
    data class LogDetail(val fileName: String) : Routes.DeepLinkable

    @Serializable
    data object ConnectionsNav : Routes.DeepLinkable

    @Serializable
    data object LightningConnections : Routes.DeepLinkable

    @Serializable
    data class ChannelDetail(val channelId: String) : Routes.DeepLinkable

    @Serializable
    data object SparkDetail : Routes.DeepLinkable

    @Serializable
    data class CloseConnection(val channelId: String) : Routes.DeepLinkable

    @Serializable
    data object SparkExitIntro : Routes.InternalOnly

    @Serializable
    data object SparkExitQuote : Routes.InternalOnly

    @Serializable
    data object SparkExitFunding : Routes.InternalOnly

    @Serializable
    data object SparkExitPay : Routes.InternalOnly

    @Serializable
    data object SparkExitConfirm : Routes.InternalOnly

    @Serializable
    data object SparkExitProgress : Routes.InternalOnly

    @Serializable
    data object SparkExitFeeBump : Routes.InternalOnly

    @Serializable
    data object DevSettings : Routes.DeepLinkable

    @Serializable
    data object LegacyRnRecovery : Routes.InternalOnly

    @Serializable
    data object LdkDebug : Routes.DeepLinkable

    @Serializable
    data object VssDebug : Routes.DeepLinkable

    @Serializable
    data object ProbingTool : Routes.DeepLinkable

    @Serializable
    data object FeeSettings : Routes.DeepLinkable

    @Serializable
    data object TransferRoot : Routes.DeepLinkable

    @Serializable
    data object TransferIntro : Routes.DeepLinkable

    @Serializable
    data object SpendingIntro : Routes.DeepLinkable

    @Serializable
    data class SpendingIntroHw(val walletId: String) : Routes.DeepLinkable

    @Serializable
    data object SavingsIntro : Routes.DeepLinkable

    @Serializable
    data object SavingsAvailability : Routes.DeepLinkable

    @Serializable
    data object SavingsConfirm : Routes.DeepLinkable

    @Serializable
    data object SavingsAdvanced : Routes.DeepLinkable

    @Serializable
    data object SavingsProgress : Routes.InternalOnly

    @Serializable
    data object Funding : Routes.DeepLinkable

    @Serializable
    data object ExternalNav : Routes.DeepLinkable

    @Serializable
    data object SparkFundingNav : Routes.InternalOnly

    @Serializable
    data object SpendingAmount : Routes.DeepLinkable

    @Serializable
    data class SpendingAmountHw(val walletId: String) : Routes.DeepLinkable

    @Serializable
    data class SpendingHwSign(val walletId: String) : Routes.InternalOnly

    @Serializable
    data object SpendingHwSigned : Routes.InternalOnly

    @Serializable
    data object SpendingConfirm : Routes.InternalOnly

    @Serializable
    data object TransferLearnMore : Routes.InternalOnly

    /** The transfer's progress; [txid] names the deposit to show when the screen opens outside the transfer flow. */
    @Serializable
    data class SettingUp(val txid: String? = null) : Routes.InternalOnly

    @Serializable
    data class ExternalConnection(val scannedNodeUri: String? = null) : Routes.DeepLinkable

    @Serializable
    data object ExternalAmount : Routes.InternalOnly

    @Serializable
    data object ExternalConfirm : Routes.InternalOnly

    @Serializable
    data object ExternalSuccess : Routes.InternalOnly

    @Serializable
    data class LnurlChannel(val uri: String, val callback: String, val k1: String) : Routes.InternalOnly

    @Serializable
    data class ActivityDetail(val id: String, val walletId: String? = null) : Routes.DeepLinkable

    @Serializable
    data class ActivityAssignContact(val id: String) : Routes.DeepLinkable

    @Serializable
    data class ActivityExplore(val id: String, val walletId: String? = null) : Routes.DeepLinkable

    @Serializable
    data object BuyIntro : Routes.DeepLinkable

    @Serializable
    data object Support : Routes.DeepLinkable

    @Serializable
    data class ReportIssue(val prefillMessage: String? = null) : Routes.DeepLinkable

    @Serializable
    data object ReportIssueSuccess : Routes.DeepLinkable

    @Serializable
    data object ReportIssueFailure : Routes.DeepLinkable

    @Serializable
    data object QuickPayIntro : Routes.DeepLinkable

    @Serializable
    data object QuickPaySettings : Routes.DeepLinkable

    @Serializable
    data object LanguageSettings : Routes.DeepLinkable

    @Serializable
    data class Contacts(val showAddContactSheet: Boolean = false) : Routes.DeepLinkable

    @Serializable
    data object ContactsIntro : Routes.DeepLinkable

    @Serializable
    data class ContactDetail(
        val publicKey: String,
        val showDeleteAction: Boolean = false,
    ) : Routes.DeepLinkable

    @Serializable
    data class ContactActivity(val publicKey: String) : Routes.DeepLinkable

    @Serializable
    data class PaymentRequestDetails(val key: String) : Routes.InternalOnly

    @Serializable
    data class Subscriptions(val showPayments: Boolean = false) : Routes.InternalOnly

    /** A subscription, by its request key or, for one this identity proposed, its sent request ID. */
    @Serializable
    data class SubscriptionDetail(val key: String) : Routes.InternalOnly

    @Serializable
    data object PayContacts : Routes.DeepLinkable

    @Serializable
    data object Profile : Routes.DeepLinkable

    @Serializable
    data object ProfileIntro : Routes.DeepLinkable

    @Serializable
    data object PubkyChoice : Routes.DeepLinkable

    @Serializable
    data object CreateProfile : Routes.DeepLinkable

    @Serializable
    data object EditProfile : Routes.DeepLinkable

    @Serializable
    data object AuthorizedApps : Routes.InternalOnly

    @Serializable
    data class AddContact(val publicKey: String) : Routes.DeepLinkable

    @Serializable
    data class EditContact(val publicKey: String) : Routes.DeepLinkable

    @Serializable
    data object ContactImportOverview : Routes.DeepLinkable

    @Serializable
    data object ContactImportSelect : Routes.DeepLinkable

    @Serializable
    data object ShopIntro : Routes.DeepLinkable

    @Serializable
    data object ShopDiscover : Routes.DeepLinkable

    @Serializable
    data class ShopWebView(val page: String, val title: String) : Routes.DeepLinkable

    @Serializable
    data object WidgetsIntro : Routes.DeepLinkable

    @Serializable
    data object AppStatus : Routes.DeepLinkable

    @Serializable
    data object RecoveryMode : Routes.InternalOnly

    @Serializable
    data object RecoveryMnemonic : Routes.InternalOnly

    @Serializable
    data object BackgroundPaymentsIntro : Routes.DeepLinkable

    @Serializable
    data object BackgroundPaymentsSettings : Routes.DeepLinkable

    @Serializable
    data object AllActivity : Routes.DeepLinkable

    @Serializable
    data object Trezor : Routes.DeepLinkable
}
