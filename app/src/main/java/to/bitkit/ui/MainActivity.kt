package to.bitkit.ui

import android.app.NotificationManager
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.content.IntentCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import to.bitkit.R
import to.bitkit.androidServices.LightningNodeService
import to.bitkit.androidServices.LightningNodeService.Companion.ACTION_START_SERVICE
import to.bitkit.androidServices.LightningNodeService.Companion.CHANNEL_ID_NODE
import to.bitkit.data.WalletResetRecovery
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.SamRockSetupRequest
import to.bitkit.nfc.NfcRepeatGuard
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.security.WipeReason
import to.bitkit.security.WipeState
import to.bitkit.ui.components.AuthCheckView
import to.bitkit.ui.components.BottomSheetOverlayHost
import to.bitkit.ui.components.BottomSheetOverlayState
import to.bitkit.ui.components.IsOnlineTracker
import to.bitkit.ui.components.ToastOverlay
import to.bitkit.ui.components.modelNameRes
import to.bitkit.ui.onboarding.CreateWalletWithPassphraseScreen
import to.bitkit.ui.onboarding.IntroScreen
import to.bitkit.ui.onboarding.OnboardingSlidesScreen
import to.bitkit.ui.onboarding.RestoreWalletScreen
import to.bitkit.ui.onboarding.TermsOfUseScreen
import to.bitkit.ui.onboarding.WarningMultipleDevicesScreen
import to.bitkit.ui.screens.CriticalUpdateScreen
import to.bitkit.ui.screens.MigrationLoadingScreen
import to.bitkit.ui.screens.MigrationRecoveryScreen
import to.bitkit.ui.screens.SplashScreen
import to.bitkit.ui.screens.recovery.WalletResetRecoveryScreen
import to.bitkit.ui.screens.wipe.WipeGateScreen
import to.bitkit.ui.sheets.ForgotPinSheet
import to.bitkit.ui.sheets.NewTransactionSheet
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.utils.ScreenDeepLinks
import to.bitkit.ui.utils.composableWithDefaultTransitions
import to.bitkit.ui.utils.enableAppEdgeToEdge
import to.bitkit.ui.utils.hwVendorOrNull
import to.bitkit.ui.utils.isHwBootloader
import to.bitkit.utils.Logger
import to.bitkit.viewmodels.ActivityListViewModel
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.BackupsViewModel
import to.bitkit.viewmodels.BlocktankViewModel
import to.bitkit.viewmodels.CurrencyViewModel
import to.bitkit.viewmodels.SettingsViewModel
import to.bitkit.viewmodels.TransferViewModel
import to.bitkit.viewmodels.WalletViewModel
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    private companion object {
        const val KEY_CONSUMED_LAUNCH_INTENT = "consumed_launch_intent"
    }

    @Inject
    lateinit var hwWalletRepo: HwWalletRepo

    private val appViewModel by viewModels<AppViewModel>()
    private val walletViewModel by viewModels<WalletViewModel>()
    private val blocktankViewModel by viewModels<BlocktankViewModel>()
    private val currencyViewModel by viewModels<CurrencyViewModel>()
    private val activityListViewModel by viewModels<ActivityListViewModel>()
    private val transferViewModel by viewModels<TransferViewModel>()
    private val settingsViewModel by viewModels<SettingsViewModel>()
    private val backupsViewModel by viewModels<BackupsViewModel>()

    /** Set when a tag tap launched or resumed the app, so [onResume] can hold NFC while the tag stays in range. */
    private var nfcTagToGuard: Tag? = null
    private var guardNfcOnResume = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        initNotificationChannel()
        initNotificationChannel(
            id = CHANNEL_ID_NODE,
            name = getString(R.string.notification__channel_node__name),
            desc = getString(R.string.notification__channel_node__body),
            importance = NotificationManager.IMPORTANCE_LOW
        )

        intent.removeNavDestinationExtras()
        val consumedLaunchIntent = savedInstanceState?.getString(KEY_CONSUMED_LAUNCH_INTENT)
        val currentLaunchIntent = intent.launchKey()
        if (currentLaunchIntent == null || currentLaunchIntent != consumedLaunchIntent) {
            handleLaunchIntent(intent)
        }

        installSplashScreen()
        enableAppEdgeToEdge()
        setContent {
            AppThemeSurface(
                modifier = Modifier.semantics {
                    testTagsAsResourceId = true // see https://github.com/appium/appium/issues/15138
                }
            ) {
                val scope = rememberCoroutineScope()
                val isRecoveryMode by walletViewModel.isRecoveryMode.collectAsStateWithLifecycle()
                val notificationsGranted by settingsViewModel.notificationsGranted.collectAsStateWithLifecycle()
                val keepActive by settingsViewModel.keepBitkitActiveInBackground.collectAsStateWithLifecycle()
                val walletState by walletViewModel.walletState.collectAsStateWithLifecycle()
                val walletExists = walletState.walletExists
                val walletResetRecovery = walletState.walletResetRecovery
                val isCheckingRNMigration by walletViewModel.isCheckingRNMigration.collectAsStateWithLifecycle()
                val isRNMigrationUnavailable by walletViewModel.isRNMigrationUnavailable.collectAsStateWithLifecycle()
                val isShowingMigrationLoading by walletViewModel.isShowingMigrationLoading.collectAsStateWithLifecycle()
                val restoreState by walletViewModel.restoreState.collectAsStateWithLifecycle()
                val isCriticalUpdateRequired by appViewModel.isCriticalUpdateRequired.collectAsStateWithLifecycle()
                val wipeState by appViewModel.wipeState.collectAsStateWithLifecycle()
                val hazeState = rememberHazeState(blurEnabled = true)
                val bottomSheetOverlayState = remember { BottomSheetOverlayState() }
                val authSheetOverlayState = remember { BottomSheetOverlayState() }
                val isAuthenticated by appViewModel.isAuthenticated.collectAsState()
                val focusManager = LocalFocusManager.current
                val keyboardController = LocalSoftwareKeyboardController.current

                LaunchedEffect(
                    walletExists,
                    isRecoveryMode,
                    notificationsGranted,
                    keepActive,
                    restoreState,
                    walletResetRecovery,
                    wipeState.isGateUp,
                ) {
                    val canStartService = walletExists && notificationsGranted && keepActive && restoreState.isIdle()
                    if (canStartService && !isRecoveryMode && !wipeState.isGateUp &&
                        walletResetRecovery == WalletResetRecovery.Clear
                    ) {
                        tryStartForegroundService()
                    } else {
                        stopForegroundService()
                    }
                }

                RootDestination(
                    wipeState = wipeState,
                    isCriticalUpdateRequired = isCriticalUpdateRequired,
                    isShowingMigrationLoading = isShowingMigrationLoading,
                    isCheckingRNMigration = isCheckingRNMigration,
                    isRNMigrationUnavailable = isRNMigrationUnavailable,
                    walletExists = walletExists,
                    isRecoveryMode = isRecoveryMode,
                    wipeGate = { WipeGateScreen(isChannelMigrationPending = appViewModel::isChannelMigrationPending) },
                    walletResetRecovery = walletResetRecovery,
                    resetRecovery = { WalletResetRecoveryScreen(walletViewModel, appViewModel, settingsViewModel) },
                    criticalUpdate = {
                        val lifecycle = LocalLifecycleOwner.current.lifecycle
                        DisposableEffect(lifecycle, walletExists, isRecoveryMode, notificationsGranted, keepActive) {
                            val observer = LifecycleEventObserver { _, event ->
                                if (event != Lifecycle.Event.ON_STOP) return@LifecycleEventObserver
                                val keptAliveByService = notificationsGranted &&
                                    keepActive &&
                                    appViewModel.isForegroundServiceRunning()
                                if (walletExists && !isRecoveryMode && !keptAliveByService) {
                                    walletViewModel.stop()
                                }
                            }
                            lifecycle.addObserver(observer)
                            onDispose { lifecycle.removeObserver(observer) }
                        }
                        CriticalUpdateScreen()
                    },
                    migrationCheck = { SplashScreen() },
                    migrationLoading = {
                        // The loader hides the wallet screen, whose foreground starts the node.
                        val lifecycle = LocalLifecycleOwner.current.lifecycle
                        DisposableEffect(lifecycle, walletExists, isRecoveryMode, notificationsGranted, keepActive) {
                            val observer = LifecycleEventObserver { _, event ->
                                when (event) {
                                    Lifecycle.Event.ON_START -> walletViewModel.startAfterMigration()
                                    // The wallet screen's background stop is hidden too.
                                    Lifecycle.Event.ON_STOP -> {
                                        val keptAliveByService = notificationsGranted &&
                                            keepActive &&
                                            appViewModel.isForegroundServiceRunning()
                                        if (walletExists && !isRecoveryMode && !keptAliveByService) {
                                            walletViewModel.stop()
                                        }
                                    }

                                    else -> Unit
                                }
                            }
                            lifecycle.addObserver(observer)
                            onDispose { lifecycle.removeObserver(observer) }
                        }
                        MigrationLoadingScreen(isVisible = true)
                    },
                    migrationRecovery = {
                        MigrationRecoveryScreen(onRetry = walletViewModel::refreshWalletResetRecovery)
                    },
                    onboarding = {
                        CompositionLocalProvider(LocalAppViewModel provides appViewModel) {
                            OnboardingNav(
                                startupNavController = rememberNavController(),
                                scope = scope,
                                appViewModel = appViewModel,
                                walletViewModel = walletViewModel,
                                modifier = Modifier.hazeSource(hazeState, zIndex = 0f)
                            )
                        }
                    },
                    wallet = {
                        IsOnlineTracker(appViewModel)
                        LaunchedEffect(isAuthenticated) {
                            if (!isAuthenticated) {
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                            }
                        }
                        CompositionLocalProvider(LocalIsAppLocked provides !isAuthenticated) {
                            ContentView(
                                appViewModel = appViewModel,
                                walletViewModel = walletViewModel,
                                blocktankViewModel = blocktankViewModel,
                                currencyViewModel = currencyViewModel,
                                activityListViewModel = activityListViewModel,
                                transferViewModel = transferViewModel,
                                settingsViewModel = settingsViewModel,
                                backupsViewModel = backupsViewModel,
                                hazeState = hazeState,
                                bottomSheetOverlayState = bottomSheetOverlayState,
                                modifier = Modifier.hazeSource(hazeState, zIndex = 0f)
                            )
                        }

                        AnimatedVisibility(
                            visible = !isAuthenticated,
                            enter = EnterTransition.None,
                            exit = fadeOut(),
                        ) {
                            AuthCheckView(
                                showLogoOnPin = true,
                                appViewModel = appViewModel,
                                settingsViewModel = settingsViewModel,
                                onSuccess = { appViewModel.setIsAuthenticated(true) },
                            )
                        }

                        val showForgotPinSheet by appViewModel.showForgotPinSheet.collectAsStateWithLifecycle()
                        if (showForgotPinSheet) {
                            CompositionLocalProvider(LocalBottomSheetOverlayState provides authSheetOverlayState) {
                                ForgotPinSheet(
                                    isChannelMigrationPending = appViewModel::isChannelMigrationPending,
                                    onDismiss = { appViewModel.setShowForgotPin(false) },
                                    onResetClick = { walletViewModel.wipeWallet(WipeReason.FORGOT_PIN) },
                                )
                            }
                        }

                        BottomSheetOverlayHost(state = authSheetOverlayState)
                    },
                )

                val transactionSheetDetails by appViewModel.transactionSheet.collectAsStateWithLifecycle()
                val hideBalance by settingsViewModel.hideBalance.collectAsStateWithLifecycle()
                if (walletExists && !wipeState.isGateUp && isAuthenticated &&
                    walletResetRecovery == WalletResetRecovery.Clear &&
                    transactionSheetDetails != NewTransactionSheetDetails.EMPTY
                ) {
                    NewTransactionSheet(
                        appViewModel = appViewModel,
                        bottomSheetOverlayState = bottomSheetOverlayState,
                        hideBalance = hideBalance,
                    )
                }

                val currentToast by appViewModel.currentToast.collectAsStateWithLifecycle()
                ToastOverlay(
                    toast = currentToast,
                    hazeState = hazeState,
                    onDismiss = { appViewModel.hideToast() },
                    onDragStart = { appViewModel.pauseToast() },
                    onDragEnd = { appViewModel.resumeToast() }
                )

                SplashScreen(appViewModel.splashVisible)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        if (!isMainThread()) {
            runOnUiThread { onNewIntent(intent) }
            return
        }

        intent.removeNavDestinationExtras()
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    /**
     * Navigation 2.9 opens the destination these extras name for any caller; 2.10 trusts them only from this app.
     * Bitkit never sets them, so drop them: an exported launch can then reach only the declared deep links.
     */
    private fun Intent.removeNavDestinationExtras() {
        removeExtra("android-support-nav:controller:deepLinkIds")
        removeExtra("android-support-nav:controller:deepLinkArgs")
    }

    private fun handleLaunchIntent(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_SPARK_EXIT, false)) {
            intent.removeExtra(EXTRA_SPARK_EXIT)
            appViewModel.onSparkExitNotificationTapped()
        }
        if (intent.getBooleanExtra(EXTRA_PAYKIT_SUBSCRIPTION_PAYMENT_DUE, false)) {
            intent.removeExtra(EXTRA_PAYKIT_SUBSCRIPTION_PAYMENT_DUE)
            appViewModel.onPaykitSubscriptionNotificationTapped(
                payerIdentity = intent.getStringExtra(EXTRA_PAYKIT_PAYER_IDENTITY),
                requestId = intent.paykitPaymentRequestId(),
            )
        }
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            handleUsbAttachIntent(intent)
            return
        }

        if (intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED) {
            guardNfcOnResume = true
            nfcTagToGuard = IntentCompat.getParcelableExtra(intent, NfcAdapter.EXTRA_TAG, Tag::class.java)
        }
        appViewModel.handleDeeplinkIntent(intent)

        if (ScreenDeepLinks.detachScreenUri(intent)) {
            setIntent(intent)
        }
    }

    private fun Intent.paykitPaymentRequestId(): PaykitPaymentRequestId? {
        val requestId = getStringExtra(EXTRA_PAYKIT_PAYMENT_REQUEST_ID) ?: return null
        val counterparty = getStringExtra(EXTRA_PAYKIT_COUNTERPARTY) ?: return null
        val billingPeriodStartsAt = getStringExtra(EXTRA_PAYKIT_BILLING_PERIOD_STARTS_AT) ?: return null

        return PaykitPaymentRequestId(
            paymentRequestId = requestId,
            counterparty = counterparty,
            billingPeriodStartsAt = billingPeriodStartsAt,
        )
    }

    /**
     * The OS delivers the USB attach event as an activity intent (via the app picker),
     * not as a broadcast, so it is forwarded from here to trigger the silent reconnect.
     */
    private fun handleUsbAttachIntent(intent: Intent) {
        val device = intent.usbDevice()
        if (device == null) {
            appViewModel.onUsbDeviceAttached()
            return
        }
        val vendor = device.hwVendorOrNull() ?: return

        appViewModel.onUsbDeviceAttached(
            deviceId = device.deviceName.takeUnless { device.isHwBootloader() },
            deviceModel = getString(vendor.modelNameRes()),
            vendor = vendor,
        )
    }

    private fun isMainThread() = Looper.myLooper() == Looper.getMainLooper()

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        intent.launchKey()?.let { outState.putString(KEY_CONSUMED_LAUNCH_INTENT, it) }
    }

    override fun onResume() {
        super.onResume()
        if (guardNfcOnResume) {
            guardNfcOnResume = false
            NfcRepeatGuard.engage(this, nfcTagToGuard)
            nfcTagToGuard = null
        }
        appViewModel.onAppResumed()
        // A permission dialog launched from a sheet that has since closed loses its result callback.
        settingsViewModel.setNotificationPreference(areNotificationsEnabled())
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) appViewModel.lockOnBackground()
    }

    override fun onDestroy() {
        super.onDestroy()
        // A Jade left with an open Bluetooth link when the process dies can refuse connections until
        // it is power-cycled, so release every link when the activity is going away for good. The
        // repository clears its session with the transport, off the main thread.
        if (isFinishing) hwWalletRepo.onActivityFinishing()
        if (!settingsViewModel.notificationsGranted.value) {
            stopForegroundService()
        }
    }

    /**
     * Attempts to start the LightningNodeService if it's not already running.
     */
    private fun tryStartForegroundService() {
        runCatching {
            Logger.debug("Attempting to start LightningNodeService", context = "MainActivity")
            startForegroundService(
                Intent(this, LightningNodeService::class.java).apply {
                    action = ACTION_START_SERVICE
                },
            )
        }.onFailure { error ->
            Logger.error("Failed to start LightningNodeService", error, context = "MainActivity")
        }
    }

    private fun stopForegroundService() {
        runCatching {
            stopService(Intent(this, LightningNodeService::class.java))
        }.onFailure { error ->
            Logger.error("Failed to stop LightningNodeService", error, context = "MainActivity")
        }
    }
}

@Composable
fun RootDestination(
    wipeState: WipeState,
    isCriticalUpdateRequired: Boolean,
    isShowingMigrationLoading: Boolean,
    isCheckingRNMigration: Boolean,
    isRNMigrationUnavailable: Boolean,
    walletExists: Boolean,
    isRecoveryMode: Boolean,
    wipeGate: @Composable () -> Unit,
    criticalUpdate: @Composable () -> Unit,
    migrationCheck: @Composable () -> Unit,
    migrationLoading: @Composable () -> Unit,
    migrationRecovery: @Composable () -> Unit,
    onboarding: @Composable () -> Unit,
    wallet: @Composable () -> Unit,
    walletResetRecovery: WalletResetRecovery,
    resetRecovery: @Composable () -> Unit,
) {
    when {
        wipeState.isGateUp -> wipeGate()
        isCriticalUpdateRequired -> criticalUpdate()
        walletResetRecovery != WalletResetRecovery.Clear -> resetRecovery()
        isRNMigrationUnavailable -> migrationRecovery()
        isShowingMigrationLoading && !isRecoveryMode -> migrationLoading()
        isCheckingRNMigration -> migrationCheck()
        !walletExists && !isRecoveryMode -> onboarding()
        else -> wallet()
    }
}

internal fun Intent?.launchKey(): String? {
    this ?: return null
    return when (action) {
        in AppViewModel.DEEPLINK_ACTIONS -> data?.toString()?.let {
            SamRockSetupRequest.sanitizedLaunchKey(it) ?: it
        }
        UsbManager.ACTION_USB_DEVICE_ATTACHED -> listOfNotNull(action, usbDevice()?.deviceName).joinToString(":")
        else -> null
    }
}

private fun Intent.usbDevice(): UsbDevice? =
    IntentCompat.getParcelableExtra(this, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)

@Composable
private fun OnboardingNav(
    startupNavController: NavHostController,
    scope: CoroutineScope,
    appViewModel: AppViewModel,
    walletViewModel: WalletViewModel,
    modifier: Modifier = Modifier,
) {
    NavHost(
        navController = startupNavController,
        startDestination = StartupRoutes.Terms,
        modifier = modifier,
    ) {
        composable<StartupRoutes.Terms> {
            TermsOfUseScreen(
                onNavigateToIntro = {
                    startupNavController.navigateTo(StartupRoutes.Intro)
                }
            )
        }
        composableWithDefaultTransitions<StartupRoutes.Intro> {
            IntroScreen(
                onStartClick = {
                    startupNavController.navigateTo(StartupRoutes.Slides())
                },
                onSkipClick = {
                    startupNavController.navigateTo(StartupRoutes.Slides(StartupRoutes.LAST_SLIDE_INDEX))
                },
            )
        }
        composableWithDefaultTransitions<StartupRoutes.Slides> { navBackEntry ->
            val isSettingUpWallet by walletViewModel.isSettingUpWallet.collectAsStateWithLifecycle()
            val route = navBackEntry.toRoute<StartupRoutes.Slides>()
            OnboardingSlidesScreen(
                currentTab = route.tab,
                isCreating = isSettingUpWallet,
                onAdvancedSetupClick = { startupNavController.navigateTo(StartupRoutes.Advanced) },
                onCreateClick = {
                    scope.launch {
                        runCatching {
                            appViewModel.resetIsAuthenticatedState()
                            walletViewModel.createWallet(bip39Passphrase = null)
                        }.onFailure {
                            appViewModel.toast(it)
                        }
                    }
                },
                onRestoreClick = {
                    startupNavController.navigateTo(
                        StartupRoutes.WarningMultipleDevices
                    )
                },
            )
        }
        composableWithDefaultTransitions<StartupRoutes.WarningMultipleDevices> {
            WarningMultipleDevicesScreen(
                onBackClick = {
                    startupNavController.popBackStack()
                },
                onConfirmClick = {
                    startupNavController.navigateTo(StartupRoutes.Restore)
                }
            )
        }
        composableWithDefaultTransitions<StartupRoutes.Restore> {
            val isSettingUpWallet by walletViewModel.isSettingUpWallet.collectAsStateWithLifecycle()
            RestoreWalletScreen(
                isRestoring = isSettingUpWallet,
                onBackClick = { startupNavController.popBackStack() },
                onRestoreClick = { mnemonic, passphrase ->
                    scope.launch {
                        runCatching {
                            appViewModel.resetIsAuthenticatedState()
                            walletViewModel.restoreWallet(mnemonic, passphrase)
                        }.onFailure {
                            appViewModel.toast(it)
                        }
                    }
                }
            )
        }
        composableWithDefaultTransitions<StartupRoutes.Advanced> {
            val isSettingUpWallet by walletViewModel.isSettingUpWallet.collectAsStateWithLifecycle()
            CreateWalletWithPassphraseScreen(
                isCreating = isSettingUpWallet,
                onBackClick = { startupNavController.popBackStack() },
                onCreateClick = { passphrase ->
                    scope.launch {
                        runCatching {
                            appViewModel.resetIsAuthenticatedState()
                            walletViewModel.createWallet(bip39Passphrase = passphrase)
                        }.onFailure {
                            appViewModel.toast(it)
                        }
                    }
                },
            )
        }
    }
}

private object StartupRoutes {
    const val LAST_SLIDE_INDEX = 4

    @Serializable
    data object Terms

    @Serializable
    data object Intro

    @Serializable
    data class Slides(val tab: Int = 0)

    @Serializable
    data object Restore

    @Serializable
    data object Advanced

    @Serializable
    data object WarningMultipleDevices
}
