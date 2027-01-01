@file:OptIn(ExperimentalTime::class)

package to.bitkit.viewmodels

import android.content.Context
import android.content.Intent
import android.icu.text.ListFormatter
import android.net.Uri
import android.nfc.NfcAdapter
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlAuthData
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.LnurlWithdrawData
import com.synonym.bitkitcore.OnChainInvoice
import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaykitRoute
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PubkySwapRoutePayment
import com.synonym.bitkitcore.PubkySwapRouteQuote
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.ServiceRouteLeg
import com.synonym.bitkitcore.SortDirection
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.paykit.PaymentConversion
import com.synonym.paykit.PaymentRequestLifecycleState
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.ClosureReason
import org.lightningdevkit.ldknode.Event
import to.bitkit.App
import to.bitkit.BuildConfig
import to.bitkit.R
import to.bitkit.data.CacheStore
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.data.dto.AppUpdate
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.RECOVERY_PIN_EXHAUSTED
import to.bitkit.data.resetPin
import to.bitkit.di.BgDispatcher
import to.bitkit.domain.commands.NotifyPaymentReceived
import to.bitkit.domain.commands.NotifyPaymentReceivedHandler
import to.bitkit.env.Defaults
import to.bitkit.env.Env
import to.bitkit.ext.WatchResult
import to.bitkit.ext.amountOnClose
import to.bitkit.ext.amountSats
import to.bitkit.ext.callbackAmountMsats
import to.bitkit.ext.channelId
import to.bitkit.ext.claimableAtHeight
import to.bitkit.ext.debitSat
import to.bitkit.ext.deliveredSat
import to.bitkit.ext.getClipboardText
import to.bitkit.ext.getSatsPerVByteFor
import to.bitkit.ext.isFixedAmount
import to.bitkit.ext.isHwUserCancellation
import to.bitkit.ext.isPaykitError
import to.bitkit.ext.maxSendableSat
import to.bitkit.ext.maxWithdrawableSat
import to.bitkit.ext.minSendableSat
import to.bitkit.ext.minWithdrawableSat
import to.bitkit.ext.nowMillis
import to.bitkit.ext.rawId
import to.bitkit.ext.removeSpaces
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.setClipboardText
import to.bitkit.ext.supportPaymentRequest
import to.bitkit.ext.toHex
import to.bitkit.ext.toSendFailureDetails
import to.bitkit.ext.toUserMessage
import to.bitkit.ext.totalValue
import to.bitkit.ext.walletId
import to.bitkit.ext.watchUntil
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.BITCOIN_SYMBOL
import to.bitkit.models.Bolt11
import to.bitkit.models.FeeRate
import to.bitkit.models.HwFundingSignedTx
import to.bitkit.models.HwWallet
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.LdkNodeEvent
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAmountConversion
import to.bitkit.models.PaykitAmountError
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitRequestPayment
import to.bitkit.models.PaymentEvent
import to.bitkit.models.PaymentFailureReason
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyContactLink
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.SamRockSetupRequest
import to.bitkit.models.SendFailureDetails
import to.bitkit.models.Suggestion
import to.bitkit.models.Toast
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.TransferType
import to.bitkit.models.TransportType
import to.bitkit.models.USD
import to.bitkit.models.WalletScope
import to.bitkit.models.addressTypeInfo
import to.bitkit.models.msatFloorOf
import to.bitkit.models.safe
import to.bitkit.models.sanitizedDeeplinkLogValue
import to.bitkit.models.sanitizedQrLogValue
import to.bitkit.models.toActivityFilter
import to.bitkit.models.toLogText
import to.bitkit.models.toNetwork
import to.bitkit.models.toTxType
import to.bitkit.nearby.isAddresslessWithoutInvoice
import to.bitkit.nfc.isRefusedScan
import to.bitkit.nfc.nfcPaymentRequest
import to.bitkit.onchain.OnchainAddressWait
import to.bitkit.onchain.OnchainEffectsRouter
import to.bitkit.onchain.OnchainError
import to.bitkit.onchain.OnchainEventNotice
import to.bitkit.onchain.OnchainListedTransaction
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPaymentNoLongerDropped
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.OnchainRebroadcastOutcome
import to.bitkit.onchain.OnchainRefusal
import to.bitkit.onchain.OnchainScanRunning
import to.bitkit.onchain.OnchainSendOutcome
import to.bitkit.onchain.OnchainSyncReason
import to.bitkit.onchain.OnchainUtxo
import to.bitkit.onchain.OnchainWait
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletPhase
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.onchain.addressWait
import to.bitkit.onchain.isCoinGone
import to.bitkit.onchain.redacted
import to.bitkit.onchain.refusalOnSend
import to.bitkit.onchain.refusalOnSendAgain
import to.bitkit.onchain.refusalText
import to.bitkit.onchain.textOf
import to.bitkit.onchain.wait
import to.bitkit.onchain.waitForUser
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.BlocktankRepo
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.repositories.ContactPaymentSettingsRepo
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.Endpoint
import to.bitkit.repositories.HealthRepo
import to.bitkit.repositories.HwRetainedSend
import to.bitkit.repositories.HwRetainedSendRepo
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.IncomingPaykitPaymentRequestFailureReason
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LnurlPayInvoiceMismatchError
import to.bitkit.repositories.MethodId
import to.bitkit.repositories.NodeEventUpdate
import to.bitkit.repositories.OnchainPaymentEvidence
import to.bitkit.repositories.OnchainPaymentFollowers
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendAttemptUnreadableError
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendChangedError
import to.bitkit.repositories.OnchainSendNotDispatchedError
import to.bitkit.repositories.OnchainSendPendingError
import to.bitkit.repositories.OnchainSendReviewEndedError
import to.bitkit.repositories.OnchainSendReviewInterruptedError
import to.bitkit.repositories.PaykitAllowanceEntry
import to.bitkit.repositories.PaykitAllowanceError
import to.bitkit.repositories.PaykitAllowanceEvent
import to.bitkit.repositories.PaykitAllowanceRepo
import to.bitkit.repositories.PaykitOnchainPaymentProofResolution
import to.bitkit.repositories.PaykitPaymentProofKind
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PaykitPaymentRequest
import to.bitkit.repositories.PaykitPaymentRequestCreation
import to.bitkit.repositories.PaykitPaymentRequestDiagnostics
import to.bitkit.repositories.PaykitPaymentRequestDraft
import to.bitkit.repositories.PaykitPaymentRequestError
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.PaykitPaymentRequestRefreshMode
import to.bitkit.repositories.PaykitPaymentRequestRepo
import to.bitkit.repositories.PaykitPaymentRequestTarget
import to.bitkit.repositories.PaykitReceiptRepo
import to.bitkit.repositories.PaykitRouteRepo
import to.bitkit.repositories.PaykitSparkWithdrawalRelease
import to.bitkit.repositories.PaykitSubscription
import to.bitkit.repositories.PaykitSubscriptionDraft
import to.bitkit.repositories.PaykitSubscriptionId
import to.bitkit.repositories.PaykitUsdtPaymentRepo
import to.bitkit.repositories.PaymentAbortedBeforeSend
import to.bitkit.repositories.PaymentPendingException
import to.bitkit.repositories.PendingPaymentNotification
import to.bitkit.repositories.PendingPaymentRepo
import to.bitkit.repositories.PendingPaymentResolution
import to.bitkit.repositories.PreActivityMetadataRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PrivatePaykitPaymentContext
import to.bitkit.repositories.PrivatePaykitRepo
import to.bitkit.repositories.PubkyIdentityReadiness
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.repositories.PubkySwapClaimTimeoutException
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.PublicPaykitPaymentResult
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.repositories.QuickPayPaymentFailedError
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.SamRockRepo
import to.bitkit.repositories.SparkExitRepo
import to.bitkit.repositories.SparkWithdrawalOutcome
import to.bitkit.repositories.SparkWithdrawalSettlement
import to.bitkit.repositories.TransferRepo
import to.bitkit.repositories.UsdtPreferencesRepo
import to.bitkit.repositories.UsdtRepo
import to.bitkit.repositories.WakeRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.repositories.WidgetsRepo
import to.bitkit.repositories.incomingPaymentRequestFailureReason
import to.bitkit.repositories.isUnsentWithoutServer
import to.bitkit.repositories.onchainPaymentTerms
import to.bitkit.repositories.parseUsdtPaymentRequest
import to.bitkit.repositories.paykitRate
import to.bitkit.security.PinResult
import to.bitkit.security.PinVerifier
import to.bitkit.security.WipeCoordinator
import to.bitkit.security.WipeState
import to.bitkit.services.AppUpdaterService
import to.bitkit.services.CoreService
import to.bitkit.services.MigrationService
import to.bitkit.services.NodeServiceFgState
import to.bitkit.services.PaykitSdkOperationLock.Priority
import to.bitkit.services.PubkyService
import to.bitkit.services.SparkError
import to.bitkit.ui.ID_NOTIFICATION_SKIPPED
import to.bitkit.ui.MainActivity
import to.bitkit.ui.Routes
import to.bitkit.ui.components.AllowanceRoute
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.components.SubscriptionRoute
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.ui.pushNotification
import to.bitkit.ui.screens.wallets.receive.ReceiveRoute
import to.bitkit.ui.screens.wallets.send.HwRetainedSendStatus
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.shared.toast.ToastQueueManager
import to.bitkit.ui.sheets.SendRetryRoute
import to.bitkit.ui.sheets.SendRoute
import to.bitkit.ui.sheets.hardware.HardwareRoute
import to.bitkit.ui.theme.TRANSITION_SCREEN_MS
import to.bitkit.ui.utils.ScreenDeepLinks
import to.bitkit.ui.utils.localizedPubkyAuthMessage
import to.bitkit.ui.utils.removeAccentTags
import to.bitkit.usecases.AuthorizeSendAgainUseCase
import to.bitkit.usecases.EarlierPaymentNotReplacedError
import to.bitkit.usecases.EarlierPaymentQuestion
import to.bitkit.usecases.EarlierPaymentUseCase
import to.bitkit.usecases.FormatMoneyValue
import to.bitkit.usecases.HeldRequestNote
import to.bitkit.usecases.KeepContactPaymentsOnUseCase
import to.bitkit.usecases.NewPayment
import to.bitkit.usecases.OnchainSendAgain
import to.bitkit.usecases.RefreshContactPaykitLinkUseCase
import to.bitkit.usecases.TransferUnavailableError
import to.bitkit.utils.AppError
import to.bitkit.utils.ClipboardPromptValidator
import to.bitkit.utils.Logger
import to.bitkit.utils.NetworkValidationHelper
import to.bitkit.utils.ServiceError
import to.bitkit.utils.isStoppedAtSubmission
import to.bitkit.utils.timedsheets.TimedSheetManager
import to.bitkit.utils.timedsheets.sheets.AppUpdateTimedSheet
import to.bitkit.utils.timedsheets.sheets.BackupTimedSheet
import to.bitkit.utils.timedsheets.sheets.HighBalanceTimedSheet
import to.bitkit.utils.timedsheets.sheets.NfcTimedSheet
import to.bitkit.utils.timedsheets.sheets.NotificationsTimedSheet
import to.bitkit.utils.timedsheets.sheets.QuickPayTimedSheet
import to.bitkit.utils.timedsheets.sheets.UsdtTimedSheet
import to.bitkit.utils.timedsheets.sheets.WatchInstallTimedSheet
import to.bitkit.utils.timedsheets.sheets.WatchPairTimedSheet
import java.math.BigDecimal
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.TimeSource

@OptIn(ExperimentalTime::class)
@HiltViewModel
class AppViewModel @Inject constructor(
    connectivityRepo: ConnectivityRepo,
    healthRepo: HealthRepo,
    toastManagerProvider: @JvmSuppressWildcards (CoroutineScope) -> ToastQueueManager,
    timedSheetManagerProvider: @JvmSuppressWildcards (CoroutineScope) -> TimedSheetManager,
    @ApplicationContext private val context: Context,
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val keychain: Keychain,
    private val connectionRecovery: WalletConnectionRecovery,
    private val pinVerifier: PinVerifier,
    private val wipeCoordinator: WipeCoordinator,
    private val lightningRepo: LightningRepo,
    private val pendingPaymentRepo: PendingPaymentRepo,
    private val walletRepo: WalletRepo,
    private val hwWalletRepo: HwWalletRepo,
    private val hwRetainedSendRepo: HwRetainedSendRepo,
    private val backupRepo: BackupRepo,
    private val settingsStore: SettingsStore,
    private val currencyRepo: CurrencyRepo,
    private val activityRepo: ActivityRepo,
    private val preActivityMetadataRepo: PreActivityMetadataRepo,
    private val blocktankRepo: BlocktankRepo,
    private val appUpdaterService: AppUpdaterService,
    private val notifyPaymentReceivedHandler: NotifyPaymentReceivedHandler,
    private val cacheStore: CacheStore,
    private val quickPayRepo: QuickPayRepo,
    private val transferRepo: TransferRepo,
    private val migrationService: MigrationService,
    private val coreService: CoreService,
    private val nodeServiceFgState: NodeServiceFgState,
    private val pubkyRepo: PubkyRepo,
    private val publicPaykitRepo: PublicPaykitRepo,
    private val privatePaykitRepo: PrivatePaykitRepo,
    private val privatePaykitAddressReservationRepo: PrivatePaykitAddressReservationRepo,
    private val contactPaymentSettingsRepo: ContactPaymentSettingsRepo,
    private val keepContactPaymentsOn: KeepContactPaymentsOnUseCase,
    private val paykitPaymentRequestRepo: PaykitPaymentRequestRepo,
    private val paykitAllowanceRepo: PaykitAllowanceRepo,
    private val paykitPaymentProofRepo: PaykitPaymentProofRepo,
    private val paykitPaymentRequestDiagnostics: PaykitPaymentRequestDiagnostics,
    private val refreshContactPaykitLink: RefreshContactPaykitLinkUseCase,
    private val usdtRepo: UsdtRepo,
    private val pubkySwapsRouteRepo: PubkySwapsRouteRepo,
    private val paykitRouteRepo: PaykitRouteRepo,
    val paykitUsdtPayments: PaykitUsdtPaymentRepo,
    private val paykitReceiptRepo: PaykitReceiptRepo,
    private val samRockRepo: SamRockRepo,
    private val appUpdateSheet: AppUpdateTimedSheet,
    private val backupSheet: BackupTimedSheet,
    private val notificationsSheet: NotificationsTimedSheet,
    private val quickPaySheet: QuickPayTimedSheet,
    private val nfcSheet: NfcTimedSheet,
    private val usdtSheet: UsdtTimedSheet,
    private val usdtPreferences: UsdtPreferencesRepo,
    private val highBalanceSheet: HighBalanceTimedSheet,
    private val watchPairSheet: WatchPairTimedSheet,
    private val watchInstallSheet: WatchInstallTimedSheet,
    private val formatMoneyValue: FormatMoneyValue,
    private val widgetsRepo: WidgetsRepo,
    private val wakeRepo: WakeRepo,
    private val timeSource: TimeSource,
    private val sparkExitRepo: SparkExitRepo,
    private val authorizeSendAgain: AuthorizeSendAgainUseCase,
    private val onchainPaymentFollowers: OnchainPaymentFollowers,
    private val earlierPayment: EarlierPaymentUseCase,
    private val onchainReadiness: OnchainReadiness,
    private val onchainEffects: OnchainEffectsRouter,
    private val onchainStarter: OnchainWalletStarter,
) : ViewModel() {
    /** Whether the wallet synced once, in this run or an earlier one, so that its coins and fees can be shown. */
    val hasSavingsHistory: StateFlow<Boolean> = onchainReadiness.state.map { it.syncedOnce }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), onchainReadiness.state.value.syncedOnce)

    /** Whether a review of all savings says that a scan can still find more. */
    val isSavingsScanOwed: StateFlow<Boolean> = onchainReadiness.state.map { it.scanOwed }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** The savings amount is not final yet. */
    val isSavingsSyncing: StateFlow<Boolean> = onchainReadiness.state.map { it.isSyncing }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val isSavingsCatchingUp: StateFlow<Boolean> = onchainReadiness.state.map { it.isCatchingUp }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val healthState = healthRepo.healthState

    val isOnline = connectivityRepo.isOnline
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ConnectivityState.CONNECTED)

    var splashVisible by mutableStateOf(true)
        private set

    val forceCloseRemainingDuration = transferRepo.forceCloseRemainingDuration
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _sendUiState = MutableStateFlow(SendUiState())
    val sendUiState = _sendUiState.asStateFlow()

    private val quickPayRequestIds = AtomicLong(0L)
    private val _quickPayData = MutableStateFlow<QuickPayRequest?>(null)
    val quickPayData = _quickPayData.asStateFlow()

    private val scanMutex = Mutex()

    @Volatile
    private var scheduledScan: ScheduledScan? = null
    private var hardwareAvailableRefresh: Job? = null
    private var pubkyAuthWaitToast: Toast? = null

    private val deferredScanLock = Any()
    private var deferredScan: DeferredScan? = null
    private var scanAfterPubkyAuth: DeferredScan? = null

    private val _sendEffect = MutableSharedFlow<SendEffect>(extraBufferCapacity = 1)
    val sendEffect = _sendEffect.asSharedFlow()
    private fun setSendEffect(
        effect: SendEffect,
        canPresent: suspend () -> Boolean = { true },
    ) = viewModelScope.launch {
        if (canPresent()) _sendEffect.emit(effect)
    }

    private val _isCriticalUpdateRequired = MutableStateFlow(false)
    val isCriticalUpdateRequired = _isCriticalUpdateRequired.asStateFlow()

    private val _mainScreenEffect = MutableSharedFlow<MainScreenEffect>(extraBufferCapacity = 1)
    val mainScreenEffect = _mainScreenEffect.asSharedFlow()
    private fun mainScreenEffect(
        effect: MainScreenEffect,
        canPresent: suspend () -> Boolean = { true },
    ) = viewModelScope.launch {
        if (canPresent()) _mainScreenEffect.emit(effect)
    }

    /** Scanned payments that wait for the node or a usable channel before they can be reviewed. */
    private val _isSendWaitingForNode = MutableStateFlow(0)
    val isSendWaitingForNode: StateFlow<Boolean> = _isSendWaitingForNode
        .map { it > 0 }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _savingsWait = MutableStateFlow(SavingsWait.NONE)

    /** The wait of a payment for savings that catch up. The user can close it. */
    val savingsWait = _savingsWait.asStateFlow()

    /**
     * Runs [wait] counted in [isSendWaitingForNode], since the recipient steps have no overlay of their own. Outside
     * the Send sheet nothing reads the count, so a deeplink or home-scanner payment that waits past
     * [NODE_WAIT_TOAST_DELAY] shows a toast instead.
     */
    private suspend fun <T> showingNodeWait(wait: suspend () -> T): T {
        _isSendWaitingForNode.update { it + 1 }
        // Shown and dismissed in one coroutine, so a wait ending as the toast appears cannot leave it behind
        val toastJob = viewModelScope.launch {
            delay(NODE_WAIT_TOAST_DELAY)
            if (_currentSheet.value is Sheet.Send || _currentSheet.value is Sheet.SavingsWait) return@launch
            val waitToast = Toast(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.lightning__sync_connecting).removeAccentTags().replace('\n', ' '),
                // No time estimate: this wait can include a node start of up to a minute
                autoHide = false,
                testTag = NODE_WAIT_TOAST_TAG,
                isLoading = true,
            )
            toastManager.enqueue(waitToast)
            try {
                awaitCancellation()
            } finally {
                toastManager.dismiss(waitToast)
            }
        }
        return try {
            wait()
        } finally {
            // Joined so the toast is gone before the caller can enqueue a result toast that would re-queue it
            withContext(NonCancellable) { toastJob.cancelAndJoin() }
            _isSendWaitingForNode.update { it - 1 }
        }
    }

    /** As [showingNodeWait], for a wait without a limit: outside the Send sheet it has a sheet that can be closed. */
    private suspend fun showingSavingsWait(wait: suspend () -> Unit) {
        _savingsWait.update { SavingsWait.STARTED }
        val showing = viewModelScope.launch {
            delay(NODE_WAIT_TOAST_DELAY)
            if (!isSendSheetShownOrPending() && _currentSheet.value !is Sheet.SavingsWait) {
                showSheet(Sheet.SavingsWait) { _savingsWait.value != SavingsWait.NONE }
            }
            delay(SAVINGS_SYNC_WAIT - NODE_WAIT_TOAST_DELAY)
            _savingsWait.update { SavingsWait.LONG }
        }
        try {
            wait()
        } finally {
            withContext(NonCancellable) { showing.cancelAndJoin() }
            _savingsWait.update { SavingsWait.NONE }
        }
    }

    /** Drops the payment that waits for savings, unless its own scan asks. It opens nothing later. */
    private fun cancelSavingsWait() {
        if (!isSavingsWaiting() || isRunningScan.get() == true) return
        Logger.info("Dropping the payment that waits for savings", context = TAG)
        scheduledScan?.job?.cancel()
    }

    /** The sheet can outlast the wait until the payment opens Send. */
    private fun isSavingsWaiting() = _savingsWait.value != SavingsWait.NONE || _currentSheet.value is Sheet.SavingsWait

    /** Send takes the place of the sheet itself. */
    private fun endSavingsWaitSheet() {
        if (isSendSheetShownOrPending()) return
        closeSavingsWaitSheet()
        if (_currentSheet.value == null && sheetTransitionJob?.isActive != true) showQueuedSheet()
    }

    private fun closeSavingsWaitSheet() {
        if (_savingsWait.value == SavingsWait.NONE) _currentSheet.update { if (it is Sheet.SavingsWait) null else it }
    }

    /**
     * Waits for the node's channels before a Lightning send. When Spark covers [amountSats] there is no wait for a
     * usable channel: a running node only publishes its current channels, which the send limit reads, and a node not
     * running yet is skipped, so a payment opened right after launch does not wait for the node to start.
     */
    private suspend fun waitForUsableChannels(
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        amountSats: ULong? = null,
    ) {
        requireCurrentPaymentPreparation(walletGeneration)
        val isNodeRunning = lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
        val sparkCovers = amountSats != null && lightningRepo.canSendWithSpark(amountSats)
        when {
            // A wait for a usable channel is shown, past a slow or queued start; with Spark covering, only the
            // channels are published
            !sparkCovers -> showingNodeWait {
                lightningRepo.awaitPendingNodeStart()
                lightningRepo.waitForUsableChannels(awaitUsable = true)
            }
            isNodeRunning -> lightningRepo.waitForUsableChannels(awaitUsable = false)
        }
        requireCurrentPaymentPreparation(walletGeneration)
        walletRepo.refreshMaxSendLightning()
        requireCurrentPaymentPreparation(walletGeneration)
    }

    private val sendEvents = MutableSharedFlow<SendEvent>()
    private var amountContinuePending = false

    /** Bumped when Amount is left, before the queue reaches the reset, so a Continue still waiting can tell. */
    private var amountResets = 0L
    private var fundingSourceSwitchPending = false
    private var onchainSendRefreshJob: Job? = null
    private var sendStateGeneration = 0L

    /** Bumped only when a new send starts, unlike [sendStateGeneration], which edits within one send also bump. */
    @Volatile
    private var sendSession = 0L
    private var maxRoutingFeeJob: Job? = null

    /** Whether the payer is approving the send; see [onSendApprovalChange]. */
    private val isSendApprovalPending = MutableStateFlow(false)

    /** The network fee on screen at the last swipe, with its [sendSession]: the most the payer approved. */
    private var swipedOnchainFee: Pair<Long, Long?>? = null

    /** Whether the last swipe hasn't passed its checks, or was cancelled at its warning or PIN: it confirms nothing. */
    private var isSwipeUnchecked = false

    /** The question the user answered with paying anyway, for the send it was asked on. */
    @Volatile
    private var paidAnyway: EarlierPaymentAnswer? = null

    /** The send, and the earlier payment that one prepared payment of it did not replace. */
    @Volatile
    private var notReplaced: Pair<Long, String>? = null

    /** The send that left out the coins of the payment it was to replace, and would again, so it cannot replace it. */
    @Volatile
    private var cannotReplaceSession: Long? = null

    /** The earlier payment that goes out again in the place of the send under review, once PIN or biometrics pass. */
    @Volatile
    private var sendsEarlierAgain: EarlierPaymentAnswer? = null

    /** The answer whose note at the earlier payment goes again when its payment is not handed over. */
    private var notedPaidAnyway: EarlierPaymentAnswer? = null

    /** The last [sendSession] whose on-chain payment started: a finished wallet sync no longer estimates it again. */
    private var confirmedSendSession: Long? = null

    /** The send that has paid, or may have, and so never pays again; see [showSentAgain]. */
    private var sentSend: SentSend? = null

    /** The withdraw Confirm on screen; see [onWithdrawConfirmVisit]. */
    @Volatile
    private var withdrawConfirmVisit: String? = null

    /** Whether the Send sheet shows a step that picks a recipient; see [onRecipientStepShown]. */
    @Volatile
    private var isRecipientStepShown = false

    /** The send session and amountless invoice whose amount Continue accepted; see [onAmountShown]. */
    private var acceptedAmountInvoice: Pair<Long, String>? = null

    /** Swipes and payments still running from the confirm screen, by [sendSession]; see [isSendSwipeRunning]. */
    private val sendSwipeRuns = mutableMapOf<Long, Int>()
    private val _isSendSwipeRunning = MutableStateFlow(false)

    /** True while a swipe of the current send, or the payment it confirmed, runs; the confirm stays locked. */
    val isSendSwipeRunning = _isSendSwipeRunning.asStateFlow()

    /** Amount left the back stack, by any Back or a predictive gesture, so a waiting Continue stops. */
    fun onAmountLeft() {
        amountResets++
    }

    fun setSendEvent(event: SendEvent) {
        if ((currentSheet.value as? Sheet.Send)?.preparingRequest != null) return
        if (preparedFeeReview != null && event.changesReviewedSend()) return
        when (event) {
            SendEvent.AmountContinue -> {
                if (amountContinuePending) return
                amountContinuePending = true
            }

            SendEvent.AmountReset -> amountResets++

            SendEvent.PaymentMethodSwitch, is SendEvent.PaymentMethodSelect -> {
                if (fundingSourceSwitchPending) return
                fundingSourceSwitchPending = true
            }

            else -> Unit
        }
        viewModelScope.launch { sendEvents.emit(event) }
    }

    private val _isAuthenticated = MutableStateFlow(false)
    private val backgroundLocks = AtomicLong(0L)
    val isAuthenticated = _isAuthenticated.asStateFlow()

    val wipeState = wipeCoordinator.state

    val canUseBiometrics = pinVerifier.canUseBiometrics
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Cached so the app can be locked synchronously when the activity stops. */
    private val isPinEnabled = settingsStore.data
        .map { it.isPinEnabled }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _pendingScreenDeepLink = MutableStateFlow<Uri?>(null)
    val pendingScreenDeepLink = _pendingScreenDeepLink.asStateFlow()

    private val _showForgotPinSheet = MutableStateFlow(false)
    val showForgotPinSheet = _showForgotPinSheet.asStateFlow()

    private val _currentSheet: MutableStateFlow<Sheet?> = MutableStateFlow(null)
    val currentSheet = _currentSheet.asStateFlow()
    private val _transactionSheet = MutableStateFlow(NewTransactionSheetDetails.EMPTY)
    val transactionSheet = _transactionSheet.asStateFlow()

    /** Pending requests, without those an allowance is paying now or this wallet already paid. */
    val pendingPaymentRequests: StateFlow<List<PaykitPaymentRequest>> = combine(
        paykitPaymentRequestRepo.pendingRequests,
        paykitAllowanceRepo.pendingFilterVersion,
        paykitAllowanceRepo.handlingRequestIds,
    ) { requests, _, handling ->
        requests.filterNot { it.id in handling || paykitAllowanceRepo.hasSentPayment(it) }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Every pending request, those [pendingPaymentRequests] hides included, for a request's status line. */
    val allPendingPaymentRequests = paykitPaymentRequestRepo.pendingRequests

    val paymentRequestHistory = paykitPaymentRequestRepo.paymentRequestHistory

    /**
     * History rows for the requests list, without the pending requests [pendingPaymentRequests] hides, so none lists as
     * unavailable. Details still look a request up in [paymentRequestHistory].
     */
    val listedPaymentRequestHistory: StateFlow<List<PaykitPaymentRequest>> = combine(
        paykitPaymentRequestRepo.paymentRequestHistory,
        paykitPaymentRequestRepo.pendingRequests,
        pendingPaymentRequests,
    ) { history, pending, shown ->
        val hiddenIds = pending.mapTo(mutableSetOf()) { it.id } - shown.mapTo(mutableSetOf()) { it.id }
        history.filterNot { it.id in hiddenIds }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val eligiblePaymentRequestTargets = paykitPaymentRequestRepo.eligibleTargets
    val eligiblePaymentRequestTargetsStatus = paykitPaymentRequestRepo.eligibleTargetsStatus
    val isCreatingPaymentRequest = paykitPaymentRequestRepo.isCreatingRequest
    private val _rejectingPaymentRequestIds = MutableStateFlow<Set<PaykitPaymentRequestId>>(emptySet())
    val rejectingPaymentRequestIds = _rejectingPaymentRequestIds.asStateFlow()
    private val _isAcceptingSubscription = MutableStateFlow(false)
    val isAcceptingSubscription = _isAcceptingSubscription.asStateFlow()
    private val _isRetryingInitialSubscriptionPayment = MutableStateFlow(false)
    val isRetryingInitialSubscriptionPayment = _isRetryingInitialSubscriptionPayment.asStateFlow()
    val subscriptions = paykitPaymentRequestRepo.subscriptions
    val pubkyContacts = pubkyRepo.contacts
    val pubkyPublicKey = pubkyRepo.publicKey
    val pubkyContactsLoadVersion = pubkyRepo.contactsLoadVersion
    private var sheetTransitionJob: Job? = null
    private var isUsdtIntroPresented = false
    private var transitionSheet: Sheet? = null
    private var paymentRequestSheetTransitionJob: Job? = null
    private var queuedPairingCodeRequestId: Long? = null
    private var isConnectionClosedQueued = false
    private var receiveSheetContext: ReceiveSheetContext? = null

    private data class ReceiveSheetContext(
        val sheet: Sheet.Receive,
        val cachedBolt11s: Set<String> = emptySet(),
        val bolt11s: Set<String> = emptySet(),
        val paymentHashes: Set<String> = emptySet(),
        val onchainAddresses: Set<String> = emptySet(),
    ) {
        fun withRequest(bolt11: String, paymentHash: String, onchainAddress: String): ReceiveSheetContext {
            // The invoice cached before this visit is replaced on open and never shown, so its payment is not ours
            val isIssuedInVisit = bolt11.isNotEmpty() && bolt11 !in cachedBolt11s
            return copy(
                bolt11s = bolt11s + setOfNotNull(bolt11.takeIf { isIssuedInVisit }),
                paymentHashes = paymentHashes + setOfNotNull(paymentHash.takeIf { isIssuedInVisit && it.isNotEmpty() }),
                onchainAddresses = onchainAddresses + setOfNotNull(onchainAddress.takeIf { it.isNotEmpty() }),
            )
        }

        fun isSettledBy(update: NodeEventUpdate): Boolean = when (val event = update.event) {
            is PaymentEvent.Received ->
                update.settledReceiveInvoice?.bolt11 in bolt11s || event.paymentHash in paymentHashes

            else -> false
        }

        fun isPaidBy(transactions: List<OnchainListedTransaction>): Boolean = transactions.any { transaction ->
            !transaction.isHistory && !transaction.isConfirmed &&
                transaction.outputAddresses.any { it in onchainAddresses }
        }
    }

    private data class SubscriptionNotificationTarget(
        val identity: String,
        val requestId: PaykitPaymentRequestId,
    )

    private val processedPaymentsLock = Any()
    private val processedPayments = mutableSetOf<String>()
    private val contactPaymentContextLock = Any()

    /** The Paykit router was asked for this payment's way on Continue or a request's confirm, so a switch reroutes. */
    @Volatile
    private var paykitRouteDecided = false
    private var activeContactPaymentContext: ContactPaymentContext? = null
    val usdtWallet = usdtRepo.state
    val isUsdtEnabled = usdtPreferences.enabled.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val isUsdtVisible = usdtPreferences.visible.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    var showUsdtEnablePrompt by mutableStateOf(false)
        private set
    private var pendingUsdtAction: (suspend () -> Unit)? = null
    private var pendingUsdtCancel: (() -> Unit)? = null
    private var isEnablingUsdt = false

    fun requestUsdtEnable(onCancel: () -> Unit = {}, onEnabled: suspend () -> Unit) {
        if (isUsdtEnabled.value) {
            viewModelScope.launch { onEnabled() }
            return
        }
        pendingUsdtAction = onEnabled
        pendingUsdtCancel = onCancel
        timedSheetManager.cancelPendingCheck()
        showUsdtEnablePrompt = true
    }

    fun dismissUsdtEnablePrompt() {
        val onCancel = pendingUsdtCancel
        clearUsdtEnablePrompt()
        onCancel?.invoke()
    }

    private fun clearUsdtEnablePrompt() {
        pendingUsdtCancel = null
        showUsdtEnablePrompt = false
        pendingUsdtAction = null
    }

    fun confirmUsdtEnable() {
        val action = pendingUsdtAction ?: return
        if (isEnablingUsdt) return
        isEnablingUsdt = true
        viewModelScope.launch {
            try {
                usdtPreferences.setEnabled(true).onSuccess {
                    isUsdtEnabled.first { it }
                    if (pendingUsdtAction !== action) return@onSuccess
                    clearUsdtEnablePrompt()
                    action()
                }.onFailure { toast(it) }
            } finally {
                isEnablingUsdt = false
            }
        }
    }

    /** The busy USDT reviews on screen, two while one takes the other's place, with whether each payment is sent. */
    private val busyUsdtReviews = mutableStateMapOf<Any, Boolean>()
    val isPaykitUsdtBusy get() = busyUsdtReviews.isNotEmpty()

    /** Whether a contact's USDT payment on screen is on its way, not only being prepared or approved. */
    val isPaykitUsdtUnderWay get() = busyUsdtReviews.containsValue(true)

    fun updatePaykitUsdtBusy(review: Any, busy: Boolean, isUnderWay: Boolean = false) {
        if (busy) busyUsdtReviews[review] = isUnderWay else busyUsdtReviews.remove(review)
    }

    val paykitReceivingMethods = combine(
        settingsStore.data,
        lightningRepo.lightningState,
        usdtRepo.state,
    ) { settings, _, _ ->
        paykitPaymentRequestRepo.acceptedPaymentEndpointIdentifiers(settings)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var paykitPaymentTerms: PaykitRequestPayment? = null
    private var paykitReviewedAmount: PaykitAmount? = null
    private var paykitAmountConversion = PaykitAmountConversion()
    private val pendingContactPaymentContexts = mutableMapOf<String, ContactPaymentContext>()
    private val _requestedPaymentRequestId = MutableStateFlow<PaykitPaymentRequestId?>(null)
    private val expiredFeedbackRequestIds = mutableSetOf<PaykitPaymentRequestId>()
    val requestedPaymentRequestId = _requestedPaymentRequestId.asStateFlow()
    private val paymentRequestPreparation = MutableStateFlow<PaymentRequestPreparation?>(null)
    private val dismissedPreparingRequestIds = mutableSetOf<PaykitPaymentRequestId>()
    private var requestedPaymentRequest: PaykitPaymentRequest? = null
    private var shouldRestorePaymentRequestSheet = false
    private var preparedContactPaymentContext: ContactPaymentContext? = null
    private var privatePaykitAppRegistrationIdentity: String? = null
    private var requestedPaymentRequestIdentity: String? = null
    private var deferredSubscriptionNotification: SubscriptionNotificationTarget? = null
    private var requestedPaymentRequestTags: ImmutableList<String> = persistentListOf()
    private var uncertainOnchainPaymentRequestId: PaykitPaymentRequestId? = null

    /** The address and amount of the uncertain Spark withdrawal to a contact a pending screen waits on. */
    @Volatile
    private var uncertainSparkWithdrawal: Pair<String, ULong>? = null

    /** The swap whose hold payment went out for a send, which may still pay the contact, so that send pays once. */
    @Volatile
    private var committedSwap: CommittedSwap? = null

    /** The swap behind each hold payment still out, so a hold that fails gives the contact's list back. */
    private val swapIdsByHoldHash = ConcurrentHashMap<String, String>()
    private var isPresentingPaymentRequest = false
    private val isPaymentRequestPollingStopped = MutableStateFlow(false)
    private var isPaymentRequestOverlayVisible = false
    private var paymentRequestPresentationGeneration = 0L
    private var activePaymentRequestPresentationGeneration: Long? = null
    private var paymentRequestIdentity: String? = null
    private var isPaymentRequestIdentityActivating = false

    @Volatile
    private var isSubmittingPaymentRequest = false

    @Volatile
    private var isSoftwarePaymentSubmissionActive = false

    // The confirmed send that holds the submission guard; dismissing that send releases the guard for the next one.
    @Volatile
    private var confirmedPaymentSubmission: Any? = null

    // The prepared send whose mining fee is above the reviewed one, held until it is approved again or cancelled.
    @Volatile
    private var preparedFeeReview: PreparedFeeReview? = null

    @Volatile
    private var isSendReviewVisible = true
    private val activePaymentSubmissions = mutableSetOf<Any>()
    private var paykitPaymentRequestPollingJob: Job? = null
    private var paykitSessionRestoreRetryJob: Job? = null
    private var paykitContactsRefreshJob: Job? = null
    private var keepContactPaymentsOnJob: Job? = null
    private var shopContactImportJob: Job? = null
    private val paymentRequestPresentationRetryAttempts = mutableMapOf<PaykitPaymentRequestId, Int>()
    private val paymentRequestPresentationRetryJobs = mutableMapOf<PaykitPaymentRequestId, Job>()
    private val paymentRequestPresentationCompletionJobs = mutableMapOf<PaykitPaymentRequestId, Job>()
    private val timedSheetManager = timedSheetManagerProvider(viewModelScope).apply {
        registerSheet(appUpdateSheet)
        registerSheet(usdtSheet)
        registerSheet(backupSheet)
        registerSheet(notificationsSheet)
        // Registered before QuickPay at the same priority: the NFC sheet includes the QuickPay toggle.
        registerSheet(nfcSheet)
        registerSheet(quickPaySheet)
        registerSheet(highBalanceSheet)
        // Registered after High balance at the same priority, so the wallet's own warning comes first.
        registerSheet(watchPairSheet)
        registerSheet(watchInstallSheet)
    }
    private var addressValidationJob: Job? = null

    /**
     * A request read or entered during this Send visit: a camera, gallery, paste or nearby read on the recipient
     * screen, an address continued, or a read from Send's own scanner. It is cancelled when Send closes or the user
     * enters a request manually.
     */
    private var sendVisitScanJob: Job? = null

    /**
     * True from Enter Manually, Contacts or Send closing until the recipient screen shows again. A read the screen
     * still delivers while it leaves (a camera frame, a gallery pick or a nearby read) is dropped.
     */
    private var hasLeftSendRecipient = false

    /**
     * True on the main thread while a scan job runs, so a scan that closes Send itself (to open LNURL auth,
     * withdraw or another sheet) does not cancel itself. Only a dismissal from outside the scan cancels it.
     */
    private val isRunningScan = ThreadLocal<Boolean>()

    /**
     * Bumped each time the wallet locks (the background lock, a PIN reset or the setter), so a scan that was
     * already preparing can tell it crossed a lock.
     */
    @Volatile
    private var lockGeneration = 0L

    /** [lockGeneration] when the scan now holding [scanMutex] started, or null outside a scan. */
    private var scanLockGeneration: Long? = null
    private var lastPrivatePaykitContactKeys: Set<String> = emptySet()
    private val allowancePauseRevision = MutableStateFlow(0L)
    private val isPaykitEnabled = settingsStore.isPaykitEnabled
        .map { PaykitFeatureFlags.isUiEnabled(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setShowForgotPin(value: Boolean) {
        _showForgotPinSheet.value = value
    }

    fun setIsAuthenticated(value: Boolean) {
        if (value && wipeState.value.isGateUp) return
        // Before the unlock, which lets the payment that waits go on
        val replacesWait = value && hasDeferredScan() && isSavingsWaiting()
        if (replacesWait) cancelSavingsWait()
        _isAuthenticated.value = value
        if (!value) {
            lockGeneration++
            clearPaymentRequestPreparation()
            return
        }

        markDeferredScanUnlocked()

        val sheet = _currentSheet.value
        if (sheet != null && hasDeferredScan() && (replacesWait || canCloseSheetForDeferredScan(sheet))) {
            Logger.info("Closing '${sheet::class.simpleName}' to flush scan deferred while locked", context = TAG)
            hideSheet()
            return
        }

        flushDeferredScan()
    }

    private fun canCloseSheetForDeferredScan(sheet: Sheet) = !isHighPrioritySheet(sheet) && sheet !is Sheet.QrScanner

    private fun markDeferredScanUnlocked() {
        synchronized(deferredScanLock) {
            deferredScan = deferredScan?.copy(suppressQuickPay = true)
            scanAfterPubkyAuth = scanAfterPubkyAuth?.copy(suppressQuickPay = true)
        }
    }

    val pinAttemptsRemaining = pinVerifier.storedAttempts
        .stateIn(viewModelScope, SharingStarted.Lazily, 0)

    fun addTagToSelected(newTag: String) {
        // A prepared send saved its tags with its attempt, before the fee review.
        if (preparedFeeReview != null) return
        _sendUiState.update {
            it.copy(
                selectedTags = (it.selectedTags + newTag).distinct().toImmutableList()
            )
        }
        viewModelScope.launch {
            settingsStore.addLastUsedTag(newTag)
        }
    }

    fun removeTag(tag: String) {
        if (preparedFeeReview != null) return
        _sendUiState.update {
            it.copy(
                selectedTags = it.selectedTags.filterNot { tagItem -> tagItem == tag }.toImmutableList()
            )
        }
    }

    private val toastManager = toastManagerProvider(viewModelScope)

    // Toasts are hidden only while dev mode and the "Disable All Toasts" dev setting are both on
    private val areToastsDisabled = settingsStore.data
        .map { it.isDevModeEnabled && it.disableAllToasts }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Every property with a value stands above init: what init launches runs at once and can reach all of them

    private val _resolvedHardwarePayments = MutableStateFlow<
        ImmutableMap<Pair<String, String>, PaykitOnchainPaymentProofResolution>
        >(persistentMapOf())
    val resolvedHardwarePayments = _resolvedHardwarePayments.asStateFlow()

    private val _isSparkExitRequested = MutableStateFlow(false)

    /** An emergency exit notification was tapped; kept until the UI opens the exit, so a cold start keeps it. */
    val isSparkExitRequested = _isSparkExitRequested.asStateFlow()

    /** A Spark emergency exit is under way, so the Savings transfer banner on Home opens its progress. */
    val isSparkExiting: StateFlow<Boolean> = sparkExitRepo.state.map { it.isExiting }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val transactionSheetsEnabled = MutableStateFlow(true)
    private val deferredLightningReceiptMutex = Mutex()
    private val deferredLightningReceiptIds = mutableSetOf<Pair<Long, String>>()

    private val _successSendUiState = MutableStateFlow(
        NewTransactionSheetDetails(
            type = NewTransactionSheetType.LIGHTNING,
            direction = NewTransactionSheetDirection.SENT,
        )
    )

    val successSendUiState = _successSendUiState.asStateFlow()

    private val backgroundReceiveMutex = Mutex()

    // Hidden at display time, not enqueue time, so a toast raised together with a dev mode change follows the new state
    val currentToast: StateFlow<Toast?> = combine(toastManager.currentToast, areToastsDisabled) { toast, disabled ->
        toast.takeUnless { disabled }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        viewModelScope.launch { tellSavingsUnavailable() }
        viewModelScope.launch {
            // The fee estimated before the wallet's first sync is a placeholder, since it had no coins yet. One from
            // the coins of an earlier run can be out of date once this run has synced.
            combine(onchainReadiness.state, walletRepo.savingsSyncedAt) { state, syncedAt ->
                state.syncedOnce to (syncedAt != null)
            }.distinctUntilChanged()
                .filter { (hasSavingsHistory, _) -> hasSavingsHistory }
                .collectLatest { refreshSendAfterSavingsSync() }
        }
        viewModelScope.launch {
            usdtPreferences.enabled.distinctUntilChanged().collect {
                updateCanSwitchWallet()
                if (isPaykitEnabled.value) {
                    refreshPublicPaykitEndpointsIfEnabled()
                    refreshPrivatePaykitEndpointsIfEnabled("USDT availability", requeueActive = true)
                }
            }
        }
        viewModelScope.launch {
            ToastEventBus.events.collect {
                toast(it)
            }
        }
        viewModelScope.launch {
            // Delays are required for auth check on launch functionality
            delay(AUTH_CHECK_INITIAL_DELAY_MS)
            resetIsAuthenticatedState()
            delay(AUTH_CHECK_SPLASH_DELAY_MS)
            splashVisible = false
        }
        viewModelScope.launch {
            var wasGateUp = false
            wipeState.collect {
                if (it == WipeState.Running || it is WipeState.Failed) hideNewTransactionSheet()
                when {
                    it.isGateUp -> {
                        isConnectionClosedQueued = false
                        cancelSavingsWait()
                        setIsAuthenticated(false)
                    }
                    // A gate that drops without a wipe, e.g. once an unreadable intent reads as none, leaves the
                    // launch auth state stale
                    wasGateUp -> resetIsAuthenticatedStateInternal()
                }
                wasGateUp = it.isGateUp
            }
        }
        viewModelScope.launch {
            quickPayRepo.unhandledFailures.collect {
                notifyPaymentFailed((it as? QuickPayPaymentFailedError)?.reason)
            }
        }
        viewModelScope.launch {
            hwWalletRepo.wallets.collect {
                if (_sendUiState.value.fundingOptions.isNotEmpty()) updateCanSwitchWallet()
            }
        }
        viewModelScope.launch {
            hwWalletRepo.receivedTxs.collect { tx ->
                showTransactionSheet(
                    NewTransactionSheetDetails(
                        type = NewTransactionSheetType.ONCHAIN,
                        direction = NewTransactionSheetDirection.RECEIVED,
                        paymentHashOrTxId = tx.txid,
                        activityId = tx.txid,
                        activityWalletId = tx.walletId,
                        sats = tx.sats.toLong(),
                    ),
                )
            }
        }
        viewModelScope.launch {
            hwWalletRepo.pairingCodeRequestId.collect { requestId ->
                if (requestId != null) {
                    showPairingCodeSheet(requestId)
                } else {
                    queuedPairingCodeRequestId = null
                    val shouldFlush = _currentSheet.value is Sheet.Hardware &&
                        (_currentSheet.value as? Sheet.Hardware)?.route is HardwareRoute.PairCode
                    _currentSheet.update { sheet ->
                        if (sheet is Sheet.Hardware && sheet.route is HardwareRoute.PairCode) null else sheet
                    }
                    if (shouldFlush) flushDeferredScan()
                }
            }
        }
        viewModelScope.launch {
            widgetsRepo.refreshEnabledWidgets()
        }
        viewModelScope.launch {
            timedSheetManager.currentSheet.collect { sheetType ->
                if (sheetType == null) {
                    val shouldFlush = _currentSheet.value is Sheet.TimedSheet
                    _currentSheet.update { current ->
                        if (current is Sheet.TimedSheet) null else current
                    }
                    if (shouldFlush) flushDeferredScan()
                }
            }
        }
        viewModelScope.launch {
            isAuthenticated.collect { authenticated ->
                if (authenticated) timedSheetManager.reevaluate()
            }
        }
        viewModelScope.launch {
            // A watch with Bitkit that connects while Home shows gets its prompt then, not on the next Home visit.
            watchPairSheet.watchChanges().collect { timedSheetManager.reevaluate() }
        }
        viewModelScope.launch {
            combine(
                currentSheet,
                isAuthenticated,
                showForgotPinSheet,
                transactionSheet,
            ) { sheet, authenticated, forgotPin, receipt ->
                sheet == null && authenticated && !forgotPin && receipt == NewTransactionSheetDetails.EMPTY
            }.collect {
                if (it) retryUsdtIntro()
            }
        }
        viewModelScope.launch {
            pubkyRepo.sessionRestorationFailed.collect { failed ->
                if (failed) {
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.profile__session_expired),
                    )
                    pubkyRepo.clearSessionRestorationFailed()
                }
            }
        }
        viewModelScope.launch {
            pubkyRepo.sessionRestorationNeedsUpdate.collect {
                if (it && App.currentActivity?.value is MainActivity) showPaykitUpdatePrompt()
            }
        }
        viewModelScope.launch {
            pubkyRepo.adoptedSourceLost.collect { lost ->
                if (lost) {
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.profile__source_lost),
                    )
                    mainScreenEffect(MainScreenEffect.NavigateToPubkyChoice)
                    pubkyRepo.clearAdoptedSourceLost()
                }
            }
        }
        viewModelScope.launch {
            pubkyRepo.contactImportFailure.collect { error ->
                if (error != null) {
                    ToastEventBus.send(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.common__error),
                        description = error.message,
                    )
                    pubkyRepo.clearContactImportFailure()
                }
            }
        }
        observeReceiveSheetInvoice()
        observeReceiveSheetClosed()
        observeLdkNodeEvents()
        observeOnchainWallet()
        observeLightningUsableChannels()
        observeSparkReady()
        observePublicPaykitEndpoints()
        observePublicPaykitInvoiceExpiry()
        observePrivatePaykitContacts()
        observePaykitPaymentRequestConnectivity()
        observeSavedContactsLoadFailure()
        observeIncomingPaykitPaymentRequests()
        observePaykitOnchainPaymentResolution()
        observePaykitSparkWithdrawalReleases()
        observeSparkWithdrawalSettlements()
        observePaykitAllowanceEvents()
        observeSendEvents()
        viewModelScope.launch {
            checkCriticalAppUpdate()
        }
        viewModelScope.launch {
            migrationService.isPinImported.filter { it }.collect { resetIsAuthenticatedStateInternal() }
        }
    }

    private fun observeLdkNodeEvents() {
        viewModelScope.launch {
            lightningRepo.nodeEventUpdates.collect { handleLdkEvent(it) }
        }
    }

    private fun observeOnchainWallet() {
        // The only collector: a received payment waits in the router until it is shown here
        viewModelScope.launch { onchainEffects.notices.collect { showOnchainNotice(it) } }
        viewModelScope.launch { onchainEffects.listed.collect { followListedTransactions(it) } }
        viewModelScope.launch {
            // Paykit publishes without savings while the wallet gives no address. Before the scan of a restored wallet
            // it can be refused one while the receive screen is not, so the end of the scan counts too
            onchainReadiness.state.map { (it.addressWait() == OnchainAddressWait.NONE) to it.scanOwed }
                .distinctUntilChanged()
                .drop(1)
                .filter { (hasAddress, _) -> hasAddress }
                .collect {
                    if (!isPaykitEnabled.value) return@collect
                    refreshPublicPaykitEndpointsIfEnabled()
                    // Also a contact in the batch that runs: it can have been refused an address already
                    refreshPrivatePaykitEndpointsIfEnabled("savings address available", requeueActive = true)
                }
        }
        viewModelScope.launch {
            combine(
                onchainReadiness.state,
                lightningRepo.lightningState,
            ) { state, lightning ->
                listOf(state.isFirstSyncOver, state.syncedOnce, lightning.nodeLifecycleState.isRunning())
            }.distinctUntilChanged().collect { consumePaymentReceivedInBackground() }
        }
        viewModelScope.launch {
            combine(onchainReadiness.state, settingsStore.data) { state, settings ->
                state.isHistoryComplete && settings.pendingRestoreAddressTypePrune
            }.distinctUntilChanged().collectLatest { isDue -> if (isDue) pruneAddressTypesAfterRestore() }
        }
    }

    private suspend fun followListedTransactions(transactions: List<OnchainListedTransaction>) {
        receiveSheetContext?.takeIf { it.isPaidBy(transactions) }?.let(::closeSettledReceiveSheet)
        runSuspendCatching { schedulePublicPaykitRefreshAfterActivitySync(publicPaykitPublicationAdmission()) }
            .onFailure { Logger.error("Failed to follow listed transactions", it, context = TAG) }
    }

    private fun observeReceiveSheetInvoice() {
        viewModelScope.launch {
            walletRepo.walletState
                .map { Triple(it.bolt11, it.bolt11PaymentHash, it.onchainAddress) }
                .distinctUntilChanged()
                .collect { (bolt11, paymentHash, onchainAddress) ->
                    val receiveSheet = _currentSheet.value as? Sheet.Receive ?: return@collect
                    val context = receiveSheetContext?.takeIf { it.sheet === receiveSheet } ?: return@collect
                    // Every request shown during this visit stays, so a late payment of a replaced one still closes it
                    receiveSheetContext = context.withRequest(bolt11, paymentHash, onchainAddress)
                }
        }
    }

    private suspend fun newReceiveSheetContext(
        sheet: Sheet.Receive,
        replaced: ReceiveSheetContext?,
    ): ReceiveSheetContext {
        // A Receive sheet replacing another keeps the requests that one showed, so their payment still closes it
        val shownBolt11s = replaced?.bolt11s.orEmpty()
        // The cache can hold an invoice the wallet state has not loaded yet
        val storedBolt11 = runSuspendCatching { cacheStore.data.first().bolt11 }.getOrDefault("")
        return ReceiveSheetContext(
            sheet = sheet,
            cachedBolt11s = setOf(walletRepo.getBolt11(), storedBolt11),
            bolt11s = shownBolt11s,
            paymentHashes = replaced?.paymentHashes.orEmpty(),
            onchainAddresses = replaced?.onchainAddresses.orEmpty(),
        ).withRequest(bolt11 = "", paymentHash = "", onchainAddress = walletRepo.getOnchainAddress())
    }

    private fun observeReceiveSheetClosed() {
        viewModelScope.launch {
            var openReceiveSheet: Sheet.Receive? = null
            _currentSheet.collect { sheet ->
                val receiveSheet = sheet as? Sheet.Receive
                val closed = openReceiveSheet?.takeIf { it.presentationId != receiveSheet?.presentationId }
                // A refresh after the sheet is gone must not issue an invoice for its amount
                if (closed != null) walletRepo.resetReceiveRequest()
                openReceiveSheet = receiveSheet
            }
        }
    }

    private fun observeLightningUsableChannels() {
        viewModelScope.launch {
            var hadUsableChannels = false
            lightningRepo.lightningState
                .map { state -> state.channels.any { it.isUsable } }
                .distinctUntilChanged()
                .collect { hasUsableChannels ->
                    if (hasUsableChannels && !hadUsableChannels) {
                        refreshPaykitEndpointsAfterChannelAvailabilityChanged(
                            reason = "channel usable",
                            forceRefreshLightning = true,
                        )
                    }
                    hadUsableChannels = hasUsableChannels
                }
        }
    }

    private fun observeSparkReady() {
        viewModelScope.launch {
            lightningRepo.isSparkReady.filter { it }.collect {
                refreshPaykitEndpointsAfterChannelAvailabilityChanged(
                    reason = "spark ready",
                    forceRefreshLightning = true,
                )
            }
        }
    }

    @OptIn(FlowPreview::class)
    private fun observePublicPaykitEndpoints() {
        viewModelScope.launch {
            walletRepo.walletState
                .map { it.onchainAddress }
                .distinctUntilChanged()
                .combine(isPaymentRequestPollingStopped) { address, stopped -> address.takeUnless { stopped } }
                .combine(privatePaykitRepo.isProfileDeletionInProgress) { address, deleting ->
                    address.takeUnless { deleting }
                }
                .debounce(PUBLIC_PAYKIT_SYNC_DEBOUNCE)
                .collect { address ->
                    if (address != null && !isPaymentRequestPollingStopped.value) {
                        refreshPublicPaykitEndpointsIfEnabled()
                    }
                }
        }
    }

    private fun observePublicPaykitInvoiceExpiry() {
        viewModelScope.launch {
            settingsStore.data
                .map { it.sharesPublicPaykitEndpoints to it.publicPaykitBolt11ExpiresAtMillis }
                .distinctUntilChanged()
                .collectLatest { (sharesPublicPaykitEndpoints, expiresAtMillis) ->
                    if (!sharesPublicPaykitEndpoints || expiresAtMillis <= 0) return@collectLatest

                    val refreshAtMillis = expiresAtMillis - PUBLIC_PAYKIT_BOLT11_REFRESH_WINDOW.inWholeMilliseconds
                    val delayMillis = (refreshAtMillis - System.currentTimeMillis()).coerceAtLeast(0)
                    delay(delayMillis.milliseconds)
                    if (!isPaymentRequestPollingStopped.value) refreshPublicPaykitEndpointsIfEnabled()
                }
        }
    }

    fun refreshPrivatePaykitEndpoints() {
        viewModelScope.launch { refreshPrivatePaykitEndpointsIfEnabled("foreground") }
    }

    fun checkAdoptedPubkySource() {
        viewModelScope.launch { pubkyRepo.checkAdoptedSource() }
    }

    private suspend fun refreshPublicPaykitEndpointsIfEnabled(
        forceRefreshLightning: Boolean = false,
        canPublish: (() -> Boolean)? = null,
    ) {
        if (canPublish != null && !canPublish()) return
        val signIn = pubkyRepo.currentSignIn()
        val restorationGuard = if (forceRefreshLightning && signIn == null) pubkyRepo.savedIdentityGuard() else null
        val settings = settingsStore.data.first()
        if (!isPaykitEnabled.value || !settings.sharesPublicPaykitEndpoints) return
        if (forceRefreshLightning) {
            publicPaykitRepo.requestLightningRefresh(signIn, restorationGuard)
        }
        if (privatePaykitRepo.isProfileDeletionInProgress.value) return

        pubkyRepo.isRestoringSession.first { !it }
        val restoredSignIn = signIn ?: pubkyRepo.currentSignIn()
        val admission = canPublish ?: publicPaykitPublicationAdmission(restoredSignIn)

        contactPaymentSettingsRepo.reconcilePendingEndpoints(waitForTurn = true) {
            publicPaykitRepo.syncCurrentPublishedEndpoints(
                canPublish = admission,
            )
                .onFailure { Logger.warn("Failed to refresh public Paykit endpoints", it, context = TAG) }
        }
    }

    private fun publicPaykitPublicationAdmission(signIn: PubkySignIn? = pubkyRepo.currentSignIn()): () -> Boolean {
        return {
            signIn != null && pubkyRepo.isCurrent(signIn) && !privatePaykitRepo.isProfileDeletionInProgress.value
        }
    }

    private fun observePrivatePaykitContacts() {
        viewModelScope.launch {
            combine(
                pubkyRepo.publicKey,
                pubkyRepo.contacts,
                pubkyRepo.contactsLoadVersion,
                combine(
                    settingsStore.isPaykitEnabled.map { PaykitFeatureFlags.isUiEnabled(it) },
                    settingsStore.areAllowancesEnabled,
                    allowancePauseRevision,
                ) { isPaykitEnabled, areAllowancesEnabled, pauseRevision ->
                    Triple(isPaykitEnabled, areAllowancesEnabled, pauseRevision)
                },
                privatePaykitRepo.isProfileDeletionInProgress,
            ) { publicKey, contacts, contactsLoadVersion, allowanceSettings, deleting ->
                val (isPaykitEnabled, areAllowancesEnabled, pauseRevision) = allowanceSettings
                PaykitContactSyncState(
                    publicKey = publicKey,
                    contactKeys = contacts.map { it.publicKey }.toSet(),
                    contactsLoaded = contactsLoadVersion > 0L,
                    isPaykitEnabled = isPaykitEnabled,
                    areAllowancesEnabled = areAllowancesEnabled,
                    allowancePauseRevision = pauseRevision,
                ).takeUnless { deleting }
            }
                .distinctUntilChanged()
                .filterNotNull()
                .collect(::synchronizePaykitContacts)
        }
        // The sync above collects sequentially, so turning allowances off in Dev Settings stops them here at once.
        viewModelScope.launch {
            settingsStore.areAllowancesEnabled
                .distinctUntilChanged()
                .filter { !it }
                .collect {
                    paykitAllowanceRepo.pause()
                    // Off/on can coalesce while contact sync waits; revoked activation still needs a fresh sync.
                    allowancePauseRevision.update { it + 1 }
                }
        }
    }

    private suspend fun areAllowancesEnabled() = settingsStore.areAllowancesEnabled.first()

    private suspend fun synchronizePaykitContacts(state: PaykitContactSyncState) {
        if (!state.isPaykitEnabled || state.publicKey == null) {
            isPaymentRequestIdentityActivating = true
            lastPrivatePaykitContactKeys = emptySet()
            resetPaykitPresentationState(
                dismissActiveRequest = paymentRequestIdentity != null,
                preserveRequestedPaymentRequest = paymentRequestIdentity == null,
            )
            paymentRequestIdentity = null
            paykitAllowanceRepo.deactivate()
            try {
                paykitPaymentRequestRepo.clear()
            } finally {
                val remainsUnavailable = !isPaykitEnabled.value || pubkyRepo.publicKey.value == null
                if (remainsUnavailable) isPaymentRequestIdentityActivating = false
            }
            return
        }

        val signIn = pubkyRepo.currentSignIn()
        if (signIn == null || !PubkyPublicKeyFormat.matches(signIn.publicKey, state.publicKey)) return
        val isStillCurrent = { isCurrentPaykitContactSync(state, signIn) }
        val identityChanged = !PubkyPublicKeyFormat.matches(paymentRequestIdentity, state.publicKey)
        if (identityChanged) {
            resetPaykitPresentationState(
                dismissActiveRequest = paymentRequestIdentity != null,
                preserveRequestedPaymentRequest = paymentRequestIdentity == null,
            )
        }

        isPaymentRequestIdentityActivating = true
        val requestRefresh = try {
            paykitPaymentRequestRepo.activate(state.publicKey)
            if (!isStillCurrent()) return
            if (state.areAllowancesEnabled && areAllowancesEnabled()) {
                paykitAllowanceRepo.activate(state.publicKey) { areAllowancesEnabled() && isStillCurrent() }
            }
            // Allowances may have turned off while this activated, before the activation took effect.
            if (!state.areAllowancesEnabled || !areAllowancesEnabled()) paykitAllowanceRepo.pause(state.publicKey)
            if (!pubkyRepo.isCurrent(signIn)) return
            paymentRequestIdentity = state.publicKey
            refreshPrivateOnlyPaykitApp("contact sync", onlyIfNeeded = !identityChanged)
            if (!state.contactsLoaded || !synchronizeSavedPaykitContacts(state.contactKeys, isStillCurrent)) return
            if (isPaymentRequestPollingStopped.value) return
            val result = refreshIncomingPaykitPaymentRequests(
                forceFresh = true,
                refreshPriority = Priority.Background,
                onlyWhileActive = true,
            )
            if (!isPaymentRequestPollingStopped.value) refreshPaymentRequestTargets(force = true)
            result
        } finally {
            if (PubkyPublicKeyFormat.matches(pubkyRepo.publicKey.value, state.publicKey)) {
                isPaymentRequestIdentityActivating = false
            }
        }
        requestRefresh.onSuccess { presentNextIncomingPaykitPaymentRequest() }
    }

    private fun isCurrentPaykitContactSync(state: PaykitContactSyncState, signIn: PubkySignIn): Boolean =
        pubkyRepo.isCurrent(signIn) && isPaykitEnabled.value && !privatePaykitRepo.isProfileDeletionInProgress.value &&
            state.allowancePauseRevision == allowancePauseRevision.value &&
            (pubkyRepo.contactsLoadVersion.value > 0L) == state.contactsLoaded &&
            pubkyRepo.contacts.value.map { it.publicKey }.toSet() == state.contactKeys

    private suspend fun synchronizeSavedPaykitContacts(
        contactKeys: Set<String>,
        isStillCurrent: () -> Boolean,
    ): Boolean {
        if (!isStillCurrent()) return false
        val removedKeys = lastPrivatePaykitContactKeys - contactKeys
        if (removedKeys.isNotEmpty()) {
            privatePaykitRepo.removeSavedContacts(removedKeys, isStillCurrent)
                .onFailure { Logger.warn("Failed to remove private Paykit contacts", it, context = TAG) }
        }
        if (!isStillCurrent()) return false
        privatePaykitRepo.scheduleSavedContactPreparation(contactKeys, isStillCurrent)
            .onFailure { Logger.warn("Failed to prepare private Paykit contacts", it, context = TAG) }
        if (!isStillCurrent()) return false
        privatePaykitRepo.pruneUnsavedContactState(contactKeys, isStillCurrent)
            .onFailure { Logger.warn("Failed to prune private Paykit contact state", it, context = TAG) }
        if (!isStillCurrent()) return false
        lastPrivatePaykitContactKeys = contactKeys
        return true
    }

    private suspend fun refreshPrivatePaykitEndpointsIfEnabled(
        reason: String,
        forceRefreshLightning: Boolean = false,
        requeueActive: Boolean = false,
    ) {
        val signIn = if (forceRefreshLightning) pubkyRepo.currentSignIn() else null
        val isStillCurrent = signIn?.let { { pubkyRepo.isCurrent(it) } }
        if (privatePaykitRepo.isProfileDeletionInProgress.value) {
            if (forceRefreshLightning && isPaykitEnabled.value && signIn != null) {
                privatePaykitRepo.refreshKnownSavedContactEndpoints(
                    reason,
                    forceRefreshLightning = true,
                    isStillCurrent = isStillCurrent,
                )
            }
            return
        }
        val contactKeys = pubkyRepo.contacts.value.map { it.publicKey }
        retryPendingPaykitEndpointRemoval(contactKeys, reason)

        if (!isPaykitEnabled.value) return
        if (privatePaykitRepo.isProfileDeletionInProgress.value) {
            if (forceRefreshLightning && signIn != null) {
                privatePaykitRepo.refreshKnownSavedContactEndpoints(
                    reason,
                    forceRefreshLightning = true,
                    isStillCurrent = isStillCurrent,
                )
            }
            return
        }

        refreshPrivateOnlyPaykitApp(reason)
        privatePaykitRepo.reconcileReservedReceiveIndexes()
            .onFailure {
                Logger.warn("Failed to reconcile private Paykit receive indexes for '$reason'", it, context = TAG)
            }
        privatePaykitRepo.refreshKnownSavedContactEndpoints(
            reason,
            forceRefreshLightning = forceRefreshLightning,
            requeueActive = requeueActive,
            isStillCurrent = isStillCurrent,
        )
        if (isPaymentRequestPollingStopped.value) return
        refreshIncomingPaykitPaymentRequests(
            forceFresh = true,
            refreshPriority = Priority.Background,
            onlyWhileActive = true,
        )
        if (!isPaymentRequestPollingStopped.value) refreshPaymentRequestTargets(force = true)
    }

    private fun observeSavedContactsLoadFailure() {
        viewModelScope.launch {
            pubkyRepo.contactsLoadCompletionVersion
                .filter { it > 0L && pubkyRepo.contactsLoadVersion.value == 0L }
                .collect { paykitPaymentRequestRepo.markEligibleTargetsUnknown() }
        }
    }

    private fun observePaykitPaymentRequestConnectivity() {
        viewModelScope.launch {
            isOnline
                .drop(1)
                .filter { it == ConnectivityState.CONNECTED }
                .collect {
                    pubkyRepo.restoreSessionIfNeeded()
                    if (paykitPaymentRequestPollingJob?.isActive == true) {
                        paykitPaymentRequestPollingJob?.cancel()
                        paykitPaymentRequestPollingJob = null
                        startPaykitPaymentRequestPolling()
                    }
                    refreshPrivatePaykitEndpointsIfEnabled("network restored")
                }
        }
    }

    fun resolvedHardwarePaymentFor(walletId: String, transactionId: String): PaykitOnchainPaymentProofResolution? =
        _resolvedHardwarePayments.value[walletId to transactionId.lowercase()]?.takeIf {
            PubkyPublicKeyFormat.matches(pubkyRepo.publicKey.value, it.identity)
        }

    fun consumeResolvedHardwarePayment(resolution: PaykitOnchainPaymentProofResolution) {
        val key = resolution.walletId to resolution.transactionId.lowercase()
        _resolvedHardwarePayments.update { current ->
            if (current[key] == resolution) (current - key).toImmutableMap() else current
        }
    }

    private fun observePaykitOnchainPaymentResolution() {
        viewModelScope.launch {
            combine(paykitPaymentProofRepo.onchainPaymentResolutions, pubkyRepo.publicKey) { resolutions, _ ->
                resolutions
            }.collect { resolutions ->
                resolutions.forEach(::handlePaykitOnchainPaymentResolution)
            }
        }
    }

    private fun observeSparkWithdrawalSettlements() {
        viewModelScope.launch {
            lightningRepo.sparkWithdrawalSettlements.collect(::handleSparkWithdrawalSettlement)
        }
    }

    private fun handleSparkWithdrawalSettlement(settlement: SparkWithdrawalSettlement) {
        if (uncertainSparkWithdrawal != (settlement.address to settlement.amountSats)) return
        uncertainSparkWithdrawal = null
        val txid = settlement.txid
        val key = settlement.address to settlement.amountSats
        if (txid == null) clearSentSend(key)
        if (_currentSheet.value !is Sheet.Send) return
        if (txid != null) {
            onSendSuccess(sparkWithdrawalSent(txid, settlement.amountSats), paidSession = sentSendSession(key))
            return
        }
        setSendEffect(SendEffect.NavigateToError(SparkError.WithdrawalNotSent().toSendFailureDetails(context)))
    }

    private fun sparkWithdrawalSent(txid: String, amountSats: ULong) = NewTransactionSheetDetails(
        type = NewTransactionSheetType.ONCHAIN,
        direction = NewTransactionSheetDirection.SENT,
        paymentHashOrTxId = txid,
        sats = amountSats.toLong(),
    )

    private fun observePaykitSparkWithdrawalReleases() {
        viewModelScope.launch {
            combine(paykitPaymentProofRepo.sparkWithdrawalReleases, pubkyRepo.publicKey) { releases, _ ->
                releases
            }.collect { releases ->
                releases.forEach(::handlePaykitSparkWithdrawalRelease)
            }
        }
    }

    private fun handlePaykitSparkWithdrawalRelease(release: PaykitSparkWithdrawalRelease) {
        if (!PubkyPublicKeyFormat.matches(pubkyRepo.publicKey.value, release.identity)) return
        paykitPaymentProofRepo.consumeSparkWithdrawalRelease(release)
        clearSentSend(release.requestId)
        if (uncertainOnchainPaymentRequestId != release.requestId || _currentSheet.value !is Sheet.Send) return
        uncertainOnchainPaymentRequestId = null
        // Spark never sent it and its proof is released, so the request can be tried again.
        setSendEffect(
            SendEffect.NavigateToError(SparkError.WithdrawalNotSent().toSendFailureDetails(context)),
        )
    }

    private fun handlePaykitOnchainPaymentResolution(resolution: PaykitOnchainPaymentProofResolution) {
        if (!PubkyPublicKeyFormat.matches(pubkyRepo.publicKey.value, resolution.identity)) return
        if (resolution.walletId != WalletScope.default) {
            _resolvedHardwarePayments.update {
                (it + ((resolution.walletId to resolution.transactionId.lowercase()) to resolution)).toImmutableMap()
            }
        }
        paykitPaymentProofRepo.consumeOnchainPaymentResolution(resolution)
        val resolvesCurrentPayment = uncertainOnchainPaymentRequestId == resolution.requestId
        if (!resolvesCurrentPayment) {
            synchronizeResolvedPaykitOnchainPayment(resolution, updateSendDetails = false)
            return
        }
        uncertainOnchainPaymentRequestId = null
        if (
            _currentSheet.value !is Sheet.Send ||
            _sendUiState.value.incomingPaymentRequestId != resolution.requestId
        ) {
            synchronizeResolvedPaykitOnchainPayment(resolution, updateSendDetails = false)
            return
        }
        onSendSuccess(
            NewTransactionSheetDetails(
                type = NewTransactionSheetType.ONCHAIN,
                direction = NewTransactionSheetDirection.SENT,
                paymentHashOrTxId = resolution.transactionId,
                sats = resolution.amountSats?.toLong() ?: _sendUiState.value.amount.toLong(),
                activityWalletId = resolution.walletId,
                isLoadingDetails = true,
            ),
            paidSession = sentSendSession(resolution.requestId),
        )
        synchronizeResolvedPaykitOnchainPayment(resolution, updateSendDetails = true)
    }

    private fun synchronizeResolvedPaykitOnchainPayment(
        resolution: PaykitOnchainPaymentProofResolution,
        updateSendDetails: Boolean,
    ) {
        viewModelScope.launch {
            if (resolution.walletId == WalletScope.default) {
                onchainStarter.afterOwnTransaction()
                activityRepo.syncActivities(requireFresh = true)
            }
            activityRepo.setContact(
                contactPublicKey = resolution.requestId.counterparty,
                forPaymentId = resolution.transactionId,
                syncLdkPayments = false,
                walletId = resolution.walletId,
            ).onFailure {
                Logger.warn("Failed to associate a resolved Paykit payment with its contact", it, context = TAG)
            }
            if (updateSendDetails) {
                _successSendUiState.update { it.copy(isLoadingDetails = false) }
            }
        }
    }

    private suspend fun refreshIncomingPaykitPaymentRequests(
        mode: PaykitPaymentRequestRefreshMode = PaykitPaymentRequestRefreshMode.FULL,
        forceFresh: Boolean = false,
        messagePriority: Priority = Priority.Background,
        refreshPriority: Priority? = null,
        onlyWhileActive: Boolean = false,
        reconcileProofs: Boolean = mode == PaykitPaymentRequestRefreshMode.FULL,
    ): Result<Unit> {
        if (!isPaykitEnabled.value || pubkyRepo.publicKey.value == null || !walletRepo.walletExists()) {
            return Result.failure(PaykitPaymentRequestError.RequestUnavailable)
        }
        if (privatePaykitRepo.isProfileDeletionInProgress.value ||
            onlyWhileActive && isPaymentRequestPollingStopped.value
        ) {
            return Result.failure(PaykitPaymentRequestError.RequestUnavailable)
        }
        if (onlyWhileActive && reconcileProofs) {
            val signIn = pubkyRepo.currentSignIn()
                ?: return Result.failure(PaykitPaymentRequestError.RequestUnavailable)
            paykitPaymentRequestRepo.isPaymentSubmissionActive.first { !it }
            currentCoroutineContext().ensureActive()
            if (!pubkyRepo.isCurrent(signIn) || !isPaykitEnabled.value || !walletRepo.walletExists() ||
                isPaymentRequestPollingStopped.value || privatePaykitRepo.isProfileDeletionInProgress.value
            ) {
                return Result.failure(PaykitPaymentRequestError.RequestUnavailable)
            }
        }
        if (reconcileProofs) paykitPaymentProofRepo.reconcile()
        if (privatePaykitRepo.isProfileDeletionInProgress.value ||
            onlyWhileActive && isPaymentRequestPollingStopped.value
        ) {
            return Result.failure(PaykitPaymentRequestError.RequestUnavailable)
        }
        // New requests and an allowance's acceptance can arrive in one intake: requests an allowance may cover are
        // held from presentation until the allowances are refreshed too.
        val releaseCoverage = paykitAllowanceRepo.beginCoverageUpdate()
        val result = try {
            val refreshed = if (forceFresh && refreshPriority != null) {
                paykitPaymentRequestRepo.refreshAfterStateChange(mode, refreshPriority)
            } else if (forceFresh) {
                paykitPaymentRequestRepo.refreshAfterStateChange(mode)
            } else {
                paykitPaymentRequestRepo.refresh(mode, messagePriority)
            }
            refreshed.onSuccess {
                activityRepo.backfillPaykitContacts()
                clearHandledSubscriptionNotification()
                if (mode == PaykitPaymentRequestRefreshMode.FULL) {
                    reconcilePaykitUsdt()
                    paykitReceiptRepo.reconcile()
                }
                paykitAllowanceRepo.refresh()
            }
        } finally {
            releaseCoverage()
        }
        return result.onSuccess {
            earlierPayment.keepNotesOf(
                pending = paykitPaymentRequestRepo.pendingRequests.value,
                history = paykitPaymentRequestRepo.paymentRequestHistory.value,
            )
            paykitAllowanceRepo.acceptOffersFromAllowers(
                canAnnounce = { !privatePaykitRepo.isProfileDeletionInProgress.value },
                canContinue = { !(onlyWhileActive && isPaymentRequestPollingStopped.value) },
            )
            if (processAllowanceRequests()) refreshRequestsUnderCoverageHold()
            presentNextIncomingPaykitPaymentRequest()
        }
    }

    private suspend fun refreshRequestsUnderCoverageHold() {
        // An intake after automatic payments can bring an allowance change too, so it runs under the coverage hold.
        val releaseCoverage = paykitAllowanceRepo.beginCoverageUpdate()
        try {
            paykitPaymentRequestRepo.refresh().onSuccess { paykitAllowanceRepo.refresh() }
        } finally {
            releaseCoverage()
        }
    }

    /** Automatic payments hold background Paykit work back like a manual payment submission does. */
    private suspend fun processAllowanceRequests(): Boolean {
        if (!areAllowancesEnabled()) return false
        val finishSubmission = beginPaymentSubmission()
        return try {
            // A request whose manual sheet is open or being prepared is the user's to pay, never the allowance's.
            val manualIds = setOfNotNull(
                paymentRequestPreparation.value?.request?.id,
                activeContactPaymentContext?.incomingPaymentRequest?.id,
            )
            paykitAllowanceRepo.processIncomingRequests(
                paykitPaymentRequestRepo.pendingRequests.value.filterNot { it.id in manualIds },
            )
        } finally {
            finishSubmission()
        }
    }

    private fun observePaykitAllowanceEvents() {
        viewModelScope.launch {
            paykitAllowanceRepo.events.collect(::handlePaykitAllowanceEvent)
        }
        viewModelScope.launch {
            // Announced here rather than by the refresh that accepted them, which polling may cancel.
            paykitAllowanceRepo.offersToAnnounce.filter { it.isNotEmpty() }.collect { offers ->
                announceAcceptedAllowanceOffers(offers)
                paykitAllowanceRepo.markOffersAnnounced(offers)
            }
        }
        viewModelScope.launch {
            // A request held while allowances updated is presented once they settle, whether or not the refresh
            // succeeded, including one the user tapped.
            paykitAllowanceRepo.isUpdatingFlow.drop(1).filter { !it }.collect {
                val isCurrent = PubkyPublicKeyFormat.matches(paymentRequestIdentity, pubkyRepo.publicKey.value)
                if (isPaykitEnabled.value && isCurrent) presentNextIncomingPaykitPaymentRequest()
            }
        }
    }

    private fun handlePaykitAllowanceEvent(event: PaykitAllowanceEvent) {
        when (event) {
            is PaykitAllowanceEvent.PaidAutomatically -> notifyAllowanceEvent(
                type = Toast.ToastType.LIGHTNING,
                title = context.getString(R.string.subscriptions__allowance_executed_title),
                description = context.getString(R.string.subscriptions__allowance_executed_description)
                    .replace("{amount}", allowanceFiatAmount(event.amountSats))
                    .replace("{name}", allowanceContactName(event.counterparty)),
                testTag = "AllowancePaidToast",
            )

            is PaykitAllowanceEvent.LimitReached -> {
                // Unlocked in the foreground, the request sheet already shows the request.
                if (App.currentActivity?.value != null && _isAuthenticated.value) return
                notifyAllowanceEvent(
                    type = Toast.ToastType.WARNING,
                    title = context.getString(R.string.subscriptions__allowance_limit_title),
                    description = context.getString(R.string.subscriptions__allowance_limit_description)
                        .replace("{amount}", allowanceFiatAmount(event.amountSats))
                        .replace("{name}", allowanceContactName(event.counterparty)),
                    testTag = "AllowanceLimitToast",
                )
            }

            PaykitAllowanceEvent.LedgerChanged -> Unit
        }
    }

    private fun announceAcceptedAllowanceOffers(offers: List<PaykitAllowanceEntry>) {
        // Several offers accepted in one refresh are announced together, so no toast replaces another.
        val description = allowanceOffersAcceptedDescription(
            names = offers.map { it.counterparty }.distinct().map(::allowanceContactName),
            single = context.getString(R.string.subscriptions__allowance_offer_accepted_description),
            several = context.getString(R.string.subscriptions__allowance_offers_accepted_description),
            formatNames = { ListFormatter.getInstance().format(it) },
        ) ?: return
        notifyAllowanceEvent(
            type = Toast.ToastType.SUCCESS,
            title = context.getString(R.string.subscriptions__allowance_offer_accepted_title),
            description = description,
            testTag = "AllowanceOfferAcceptedToast",
        )
    }

    /**
     * Allowance events post a system notification when allowed, as on iOS: the request sheet that opens right after a
     * limit is reached would cover an in-app toast. When notifications are off they fall back to a toast.
     */
    private fun notifyAllowanceEvent(type: Toast.ToastType, title: String, description: String, testTag: String) {
        val isPosted = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            context.pushNotification(title, description) != ID_NOTIFICATION_SKIPPED
        if (isPosted) return
        toast(type = type, title = title, description = description, testTag = testTag)
    }

    private fun allowanceFiatAmount(sats: ULong): String =
        currencyRepo.convertSatsToFiat(sats.toLong()).getOrNull()?.let { "${it.symbol}${it.formatted}" }
            ?: "$sats sats"

    private fun allowanceContactName(publicKey: String): String =
        pubkyRepo.contacts.value.firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
            ?.name
            ?.takeIf { it.isNotBlank() }
            ?: PubkyPublicKeyFormat.display(publicKey)

    private suspend fun clearHandledSubscriptionNotification() {
        val requestId = requestedPaymentRequestId.value ?: return
        val identity = requestedPaymentRequestIdentity ?: return
        val generation = paymentRequestPresentationGeneration
        if (!paykitPaymentRequestRepo.isSubscriptionNotificationHandled(requestId, identity)) return
        if (!requestedPaymentRequestTargetsCurrentIdentity()) return
        if (generation != paymentRequestPresentationGeneration || requestedPaymentRequestId.value != requestId ||
            requestedPaymentRequestIdentity != identity
        ) {
            return
        }
        invalidatePaymentRequestPresentation()
        clearRequestedPaymentRequest()
    }

    private suspend fun refreshPaymentRequestTargets(force: Boolean = false) {
        if (privatePaykitRepo.isProfileDeletionInProgress.value) return
        if (!isPaykitEnabled.value || pubkyRepo.publicKey.value == null || !walletRepo.walletExists()) return
        // An empty list read before the saved contacts load is not "no contacts"; the load triggers this again.
        if (pubkyRepo.contactsLoadVersion.value == 0L) {
            val didContactsLoadFail = pubkyRepo.contactsLoadCompletionVersion.value > 0L &&
                !pubkyRepo.isLoadingContacts.value
            if (didContactsLoadFail) paykitPaymentRequestRepo.markEligibleTargetsUnknown()
            return
        }
        paykitPaymentRequestRepo.refreshEligibleTargets(
            savedPublicKeys = pubkyRepo.contacts.value.map { it.publicKey },
            force = force,
        )
    }

    private fun isAutomaticPaykitWorkPaused(): Boolean =
        isPaymentRequestPollingStopped.value || privatePaykitRepo.isProfileDeletionInProgress.value

    fun onSparkExitNotificationTapped() = _isSparkExitRequested.update { true }

    /** Opens the running emergency exit's progress, the way its notification does. */
    fun onSparkExitBannerTapped() = _isSparkExitRequested.update { true }

    /**
     * Says whether the exit opens on its progress rather than a new exit, then clears the tapped notification: cleared
     * once nothing more suspends, as the screen that waits on it restarts and would cut the open short.
     */
    suspend fun onSparkExitOpened(): Boolean {
        sparkExitRepo.load()
        _isSparkExitRequested.update { false }
        return sparkExitRepo.state.value.showsResult
    }

    /** Drives a Spark emergency exit every minute while Bitkit is in the foreground. */
    fun startSparkExitDriving() = sparkExitRepo.onAppForegrounded()

    fun stopSparkExitDriving() = sparkExitRepo.onAppBackgrounded()

    /** Keeps the wake registration in step and tells the gateway the app is open, so it holds back fallback alerts. */
    fun startWakePresence() = wakeRepo.onAppForeground()

    fun stopWakePresence() = wakeRepo.onAppBackground()

    fun startPaykitPaymentRequestPolling() {
        privatePaykitRepo.setContactPreparationActive(true)
        isPaymentRequestPollingStopped.update { false }
        if (paykitPaymentRequestPollingJob?.isActive == true) return

        startPaykitSessionRestoreRetries()
        startPaykitContactsRefresh()
        startKeepContactPaymentsOn()
        paykitPaymentRequestPollingJob = viewModelScope.launch {
            if (!isAutomaticPaykitWorkPaused() && isOnline.value == ConnectivityState.CONNECTED) {
                pubkyRepo.republishIdentityIfNeeded()
            }
            refreshIncomingPaykitPaymentRequests(messagePriority = Priority.Background, onlyWhileActive = true)
            refreshPaymentRequestTargets()
            var maintenanceIntervalIndex = 0
            var nextMaintenance = timeSource.markNow() + PAYKIT_MAINTENANCE_INTERVALS.first()
            while (true) {
                delay(PAYKIT_PAYMENT_REQUEST_REFRESH_INTERVAL)
                if (isOnline.value != ConnectivityState.CONNECTED || isAutomaticPaykitWorkPaused()) continue
                val refreshMaintenance = nextMaintenance.hasPassedNow()
                if (refreshMaintenance) {
                    maintenanceIntervalIndex =
                        (maintenanceIntervalIndex + 1).coerceAtMost(PAYKIT_MAINTENANCE_INTERVALS.lastIndex)
                    nextMaintenance = timeSource.markNow() + PAYKIT_MAINTENANCE_INTERVALS[maintenanceIntervalIndex]
                    refreshPaykitMaintenance()
                }
                val refreshIdentity = pubkyRepo.publicKey.value
                startShopContactImport()
                refreshIncomingPaykitPaymentRequests(
                    if (refreshMaintenance) {
                        PaykitPaymentRequestRefreshMode.FULL
                    } else {
                        PaykitPaymentRequestRefreshMode.INBOX
                    },
                    messagePriority = Priority.Background,
                    onlyWhileActive = true,
                )
                if (refreshMaintenance) {
                    refreshIdlePaykitContactEndpoints(refreshIdentity)
                    refreshPaymentRequestTargets(force = true)
                }
            }
        }
    }

    private suspend fun refreshPaykitMaintenance() {
        if (isPaykitEnabled.value && walletRepo.walletExists()) pubkyRepo.restoreSessionIfNeeded()
        if (isAutomaticPaykitWorkPaused()) return
        pubkyRepo.republishIdentityIfNeeded()
        retryPendingPaykitEndpointRemoval(
            contactKeys = pubkyRepo.contacts.value.map { it.publicKey },
            reason = "payment request polling",
        )
    }

    /** Payments are always on while a profile exists; turns either mode back on once per foreground. */
    private fun startKeepContactPaymentsOn() {
        if (keepContactPaymentsOnJob?.isActive == true) return
        keepContactPaymentsOnJob = viewModelScope.launch {
            isOnline.first { it == ConnectivityState.CONNECTED }
            keepContactPaymentsOn()
        }
    }

    private fun startPaykitContactsRefresh() {
        if (paykitContactsRefreshJob?.isActive == true) return
        paykitContactsRefreshJob = viewModelScope.launch {
            pubkyRepo.awaitInitialization()
            combine(isOnline, isPaykitEnabled, pubkyRepo.publicKey, privatePaykitRepo.isProfileDeletionInProgress) {
                    connectivity, enabled, publicKey, deleting ->
                publicKey.takeIf { connectivity == ConnectivityState.CONNECTED && enabled && !deleting }
            }.distinctUntilChanged().collectLatest { publicKey ->
                shopContactImportJob?.cancel()
                shopContactImportJob = null
                if (publicKey != null && walletRepo.walletExists()) {
                    startShopContactImport()
                    pubkyRepo.refreshContacts()
                }
            }
        }
    }

    private fun startPaykitSessionRestoreRetries() {
        if (paykitSessionRestoreRetryJob?.isActive == true) return
        paykitSessionRestoreRetryJob = viewModelScope.launch {
            combine(isOnline, isPaykitEnabled) { connectivity, enabled ->
                connectivity == ConnectivityState.CONNECTED && enabled
            }.distinctUntilChanged().collectLatest { shouldRetry ->
                if (shouldRetry && walletRepo.walletExists()) pubkyRepo.retryDeferredSessionRestoration()
            }
        }
    }

    private fun startShopContactImport() {
        if (shopContactImportJob?.isActive == true || isAutomaticPaykitWorkPaused()) return
        if (!isPaykitEnabled.value || isOnline.value != ConnectivityState.CONNECTED) return
        if (pubkyRepo.publicKey.value == null || !walletRepo.walletExists()) return
        shopContactImportJob = viewModelScope.launch {
            pubkyRepo.importShopContacts()
        }
    }

    private suspend fun refreshIdlePaykitContactEndpoints(expectedIdentity: String?) {
        currentCoroutineContext().ensureActive()
        if (expectedIdentity == null) return
        if (!PubkyPublicKeyFormat.matches(expectedIdentity, pubkyRepo.publicKey.value)) return
        if (!isPaykitEnabled.value || isOnline.value != ConnectivityState.CONNECTED ||
            isPaymentRequestPresentationBlocked()
        ) {
            return
        }
        privatePaykitRepo.refreshKnownSavedContactEndpoints("payment request polling")
    }

    fun synchronizeSubscriptionNotifications(enabled: Boolean) {
        paykitPaymentRequestRepo.synchronizeSubscriptionNotifications(enabled)
    }

    fun onPaykitSubscriptionNotificationTapped(
        payerIdentity: String?,
        requestId: PaykitPaymentRequestId? = null,
    ) {
        if (payerIdentity != null && requestId != null) {
            val currentIdentity = pubkyRepo.publicKey.value
            if (currentIdentity != null && !PubkyPublicKeyFormat.matches(currentIdentity, payerIdentity)) return
            invalidatePaymentRequestPresentation()
            deferredSubscriptionNotification = null
            _requestedPaymentRequestId.update { requestId }
            requestedPaymentRequest = null
            shouldRestorePaymentRequestSheet = false
            requestedPaymentRequestIdentity = payerIdentity
            requestedPaymentRequestTags = persistentListOf()
        }
        viewModelScope.launch {
            val hasIdentity = pubkyRepo.publicKey.value != null ||
                runSuspendCatching { pubkyRepo.hasIdentity() }.getOrDefault(true)
            val canPresent = PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitEnabled.first()) &&
                walletRepo.walletExists() && hasIdentity
            if (!canPresent) {
                if (requestedPaymentRequestId.value == requestId && requestedPaymentRequestIdentity == payerIdentity) {
                    invalidatePaymentRequestPresentation()
                    clearRequestedPaymentRequest()
                }
                return@launch
            }
            refreshIncomingPaykitPaymentRequests(PaykitPaymentRequestRefreshMode.STORED)
        }
    }

    fun stopPaykitPaymentRequestPolling() {
        shopContactImportJob?.cancel()
        shopContactImportJob = null
        paykitContactsRefreshJob?.cancel()
        paykitContactsRefreshJob = null
        privatePaykitRepo.setContactPreparationActive(false)
        isPaymentRequestPollingStopped.update { true }
        paykitSessionRestoreRetryJob?.cancel()
        paykitSessionRestoreRetryJob = null
        clearPaymentRequestPreparation()
        paykitPaymentRequestPollingJob?.cancel()
        paykitPaymentRequestPollingJob = null
        clearPaymentRequestPresentationRetries()
    }

    private fun observeIncomingPaykitPaymentRequests() {
        viewModelScope.launch {
            combine(paymentRequestPreparation, pubkyRepo.publicKey, paykitPaymentRequestRepo.pendingRequests) {
                    preparation, identity, pending ->
                preparation?.takeUnless {
                    PubkyPublicKeyFormat.matches(it.identity, identity) && it.request in pending
                }
            }.filterNotNull().collect(::clearPaymentRequestPreparation)
        }
        observePaymentProofChanges()
        viewModelScope.launch {
            var previousSheet: Sheet? = null
            currentSheet.collect { sheet ->
                val wasPreparingRequest = (previousSheet as? Sheet.Send)?.preparingRequest != null
                previousSheet = sheet
                if (sheet != null && sheet !== paymentRequestPreparation.value?.sheet) clearPaymentRequestPreparation()
                if (sheet == null && !wasPreparingRequest) {
                    presentNextIncomingPaykitPaymentRequest()
                }
            }
        }
        viewModelScope.launch {
            paykitPaymentRequestRepo.pendingRequests.drop(1).collect(::onPendingPaykitRequestsChanged)
        }
        viewModelScope.launch {
            paykitPaymentRequestRepo.expiredProposals.collect(::toastExpiredPaymentRequests)
        }
    }

    private suspend fun onPendingPaykitRequestsChanged(requests: List<PaykitPaymentRequest>) {
        retainPaymentRequestPresentationState(requests)
        val activeRequest = activeIncomingPaymentRequest()
        val isProtected = isSubmittingPaymentRequest || uncertainOnchainPaymentRequestId == activeRequest?.id ||
            isPreparedContactPayment(synchronized(contactPaymentContextLock) { activeContactPaymentContext })
        if (activeRequest != null && !isProtected) {
            if (currentSheet.value is Sheet.Send && requests.none { it.id == activeRequest.id }) hideSheet()
        }
        if (
            isPaykitEnabled.value && paymentRequestIdentity != null &&
            PubkyPublicKeyFormat.matches(paymentRequestIdentity, pubkyRepo.publicKey.value)
        ) {
            presentNextIncomingPaykitPaymentRequest()
        }
    }

    private fun observePaymentProofChanges() {
        viewModelScope.launch {
            var changeVersion = 0L
            merge(
                paykitPaymentProofRepo.paymentRequestStateChanges(pubkyRepo.publicKey),
                paykitUsdtPayments.paymentRequestStateVersion.drop(1).map { Unit },
            )
                .map { ++changeVersion }
                .combine(paykitPaymentRequestRepo.isPaymentSubmissionActive) { version, active ->
                    version.takeUnless { active }
                }
                .combine(isPaymentRequestPollingStopped) { version, stopped ->
                    version.takeUnless { stopped }
                }
                .combine(privatePaykitRepo.isProfileDeletionInProgress) { version, deleting ->
                    version.takeUnless { deleting }
                }
                .filterNotNull()
                .distinctUntilChanged()
                .collect {
                    refreshIncomingPaykitPaymentRequests(
                        PaykitPaymentRequestRefreshMode.STORED,
                        forceFresh = true,
                        refreshPriority = Priority.Background,
                        onlyWhileActive = true,
                        reconcileProofs = true,
                    )
                }
        }
    }

    fun onSheetVisible(sheet: Sheet?) {
        if (sheet is Sheet.TimedSheet && sheet.type == TimedSheetType.USDT) {
            if (sheet === currentSheet.value && _isAuthenticated.value) {
                viewModelScope.launch { settingsStore.update { it.copy(hasSeenUsdtIntro = true) } }
            }
            return
        }
        if (sheet is Sheet.Subscription && sheet.route is SubscriptionRoute.Review) {
            subscription(sheet.route.id)?.let { subscription ->
                viewModelScope.launch {
                    paykitPaymentRequestRepo.markSubscriptionProposalPresented(subscription)
                }
            }
            return
        }
        if (sheet !is Sheet.Send || sheet !== currentSheet.value || sheet.preparingRequest != null) return
        val request = activeIncomingPaymentRequest() ?: return
        val isListed = paykitPaymentRequestRepo.pendingRequest(request.id) != null
        if (!isListed || paykitPaymentRequestRepo.isExpired(request)) return
        completePaymentRequestPresentation(request)
        paymentRequestPresentationGeneration++
        clearRequestedPaymentRequest(restoreDeferredReminder = false)
        clearPaymentRequestPresentationRetry(request.id)
    }

    private suspend fun presentNextIncomingPaykitPaymentRequest() {
        val walletGeneration = connectionRecovery.currentGeneration()
        if (!canPrepareSend(walletGeneration)) return
        val preparation = paymentRequestPreparation.value
        if (isPresentingPaymentRequest || isPaymentRequestPresentationBlocked(preparation)) return
        if (preparation == null && requestedPaymentRequestId.value == null) {
            paykitAllowanceRepo.proposalForPresentation()?.let {
                showSheet(Sheet.Allowance(AllowanceRoute.Review(it.id)))
                return
            }
            paykitPaymentRequestRepo.automaticSubscriptionProposals().firstOrNull()?.let {
                showSheet(Sheet.Subscription(SubscriptionRoute.Review(it.id)))
                return
            }
        }
        val candidates = paymentRequestsForPresentation(preparation) ?: return
        if (finishRequestedAutomaticPayment(candidates)) return
        val requests = candidates
            .filterNot { paykitAllowanceRepo.keepsOffPending(it) || isAllowancePending(it) }
            .takeIf { it.isNotEmpty() }
            ?: return
        val generation = paymentRequestPresentationGeneration
        isPresentingPaymentRequest = true
        activePaymentRequestPresentationGeneration = generation
        var stopped = false
        try {
            for (request in requests) {
                // Checked right before the sheet shows: an allowance refresh may have started since the filter ran.
                if (!canPrepareSend(walletGeneration)) return
                if (!isAllowancePending(request) &&
                    presentIncomingPaymentRequestOrStop(request, generation, walletGeneration)
                ) {
                    stopped = true
                    break
                }
            }
        } finally {
            isPresentingPaymentRequest = false
            activePaymentRequestPresentationGeneration = null
        }

        if (isPaymentRequestPresentationBlocked()) return
        if (
            stopped && generation != paymentRequestPresentationGeneration ||
            paymentRequestsForPresentation()
                ?.filterNot { paykitAllowanceRepo.keepsOffPending(it) || isAllowancePending(it) }
                ?.any { next -> requests.none { it.id == next.id } } == true
        ) {
            presentNextIncomingPaykitPaymentRequest()
        }
    }

    /** A request an allowance may cover is held while the allowance state is updating, so it is never paid twice. */
    private fun isAllowancePending(request: PaykitPaymentRequest): Boolean =
        paykitAllowanceRepo.isUpdating && paykitAllowanceRepo.mayCover(request)

    /** A manual retry of a failed automatic invoice reuses its hash; a pending manual payment owns it then. */
    private fun isAutomaticAllowancePayment(paymentHash: String): Boolean =
        !pendingPaymentRepo.isPending(paymentHash) && paykitAllowanceRepo.isAutomaticPayment(paymentHash)

    /**
     * A request the user opened while an allowance pays it, or that this wallet already paid, is released,
     * so it never holds other requests back.
     */
    private suspend fun finishRequestedAutomaticPayment(candidates: List<PaykitPaymentRequest>): Boolean {
        val requestedId = requestedPaymentRequestId.value ?: return false
        val request = candidates.singleOrNull { it.id == requestedId } ?: return false
        if (!paykitAllowanceRepo.keepsOffPending(request)) return false
        // An automatic payment the node may still fail reads as in progress; any other payment is "already paid".
        val isPaid = paykitAllowanceRepo.hasSentPayment(request) && !paykitAllowanceRepo.isPayingAutomatically(request)
        val restorePaymentRequestSheet = shouldRestorePaymentRequestSheet
        clearRequestedPaymentRequest()
        toast(
            type = Toast.ToastType.INFO,
            title = context.getString(
                if (isPaid) {
                    R.string.subscriptions__allowance_request_already_paid
                } else {
                    R.string.subscriptions__allowance_payment_in_progress
                },
            ),
            testTag = if (isPaid) "AllowanceRequestPaidToast" else "AllowancePaymentInProgressToast",
        )
        if (restorePaymentRequestSheet) showSheet(Sheet.PaymentRequests)
        return true
    }

    private fun paymentRequestsForPresentation(preparation: PaymentRequestPreparation?): List<PaykitPaymentRequest>? =
        paymentRequestsForPresentation()
            ?.filter { preparation == null || it.id == preparation.request.id }
            ?.takeIf { it.isNotEmpty() }

    private fun paymentRequestsForPresentation(): List<PaykitPaymentRequest>? {
        val requestedId = requestedPaymentRequestId.value
        return if (requestedId == null) {
            paykitPaymentRequestRepo.automaticPendingRequests().filter { request ->
                val isCompleting = synchronized(contactPaymentContextLock) {
                    request.id in paymentRequestPresentationCompletionJobs
                }
                !paykitPaymentRequestRepo.isProcessing(request) &&
                    request.id !in dismissedPreparingRequestIds &&
                    !isCompleting &&
                    paymentRequestPresentationRetryJobs[request.id]?.isActive != true
            }.takeIf { it.isNotEmpty() }
        } else {
            when {
                !requestedPaymentRequestTargetsCurrentIdentity() -> {
                    invalidatePaymentRequestPresentation()
                    clearRequestedPaymentRequest()
                    null
                }
                paymentRequestPresentationRetryJobs[requestedId]?.isActive == true -> null
                else -> {
                    val request = paykitPaymentRequestRepo.pendingRequest(requestedId)
                    if (request != null) {
                        requestedPaymentRequest = request
                        listOf(request)
                    } else {
                        if (requestedPaymentRequestIdentity != null) return null
                        requestedPaymentRequest?.takeIf { it.id == requestedId }?.let {
                            if (paykitPaymentRequestRepo.isExpired(it)) {
                                finishExpiredPaymentRequestPresentation(it)
                            } else {
                                finishUnavailablePaymentRequestPresentation(it)
                            }
                        } ?: run {
                            invalidatePaymentRequestPresentation()
                            clearRequestedPaymentRequest()
                        }
                        null
                    }
                }
            }
        }
    }

    private fun requestedPaymentRequestTargetsCurrentIdentity(): Boolean {
        val requestedIdentity = requestedPaymentRequestIdentity ?: return true
        val currentIdentity = pubkyRepo.publicKey.value ?: return false
        return PubkyPublicKeyFormat.matches(currentIdentity, requestedIdentity)
    }

    private fun subscriptionNotificationToDefer(): SubscriptionNotificationTarget? {
        val presentationInProgress = isPresentingPaymentRequest || isSubmittingPaymentRequest ||
            paymentRequestPreparation.value != null
        val paymentInProgress = hasActiveContactPaymentContext() || isScanPendingOrActive() ||
            paymentRequestSheetTransitionJob?.isActive == true
        if (presentationInProgress || paymentInProgress) return null
        val identity = requestedPaymentRequestIdentity ?: return null
        val requestId = requestedPaymentRequestId.value ?: return null
        if (!PubkyPublicKeyFormat.matches(identity, pubkyRepo.publicKey.value) ||
            paykitPaymentRequestRepo.pendingRequest(requestId) != null
        ) {
            return null
        }
        return SubscriptionNotificationTarget(identity, requestId)
    }

    private suspend fun presentIncomingPaymentRequestOrStop(
        request: PaykitPaymentRequest,
        generation: Long,
        walletGeneration: Long?,
    ): Boolean {
        val preparation = paymentRequestPreparation.value?.takeIf {
            it.request == request && it.generation == generation && ownsPaymentRequestPreparation(it)
        } ?: paymentRequestIdentity?.takeIf {
            request.billingPeriod == null && !paykitPaymentRequestRepo.isExpired(request) &&
                PubkyPublicKeyFormat.matches(it, pubkyRepo.publicKey.value)
        }?.let {
            PaymentRequestPreparation(request, it, generation)
        }
        paymentRequestPreparation.update { preparation }
        try {
            if (preparation != null) {
                if (currentSheet.value !== preparation.sheet) {
                    showSheet(preparation.sheet) { canPrepareSend(walletGeneration) }
                    sheetTransitionJob?.join()
                }
                if (!ownsPaymentRequestPreparation(preparation)) return true
            }
            if (!canPrepareSend(walletGeneration)) return true
            if (reopenRetainedHardwarePayment(request, generation, preparation, walletGeneration)) return true
            val started = timeSource.markNow()
            val presentationResult = privatePaykitRepo.beginPaymentRequest(request)
            if (!canPrepareSend(walletGeneration)) return true
            paykitPaymentRequestRepo.syncPaymentProofs()
            if (!canPrepareSend(walletGeneration)) return true
            val resolvedAfter = started.elapsedNow()
            val result = finishIncomingPaymentRequestPreparation(
                request,
                generation,
                preparation,
                presentationResult,
                walletGeneration,
            )
            Logger.debug(
                "Paykit request preparation: resolveMs=${resolvedAfter.inWholeMilliseconds} " +
                    "dispatchMs=${(started.elapsedNow() - resolvedAfter).inWholeMilliseconds}",
                context = TAG,
            )
            return result
        } finally {
            if (scheduledScan?.contactPaymentContext?.incomingPaymentRequest?.id != request.id &&
                paymentRequestPresentationRetryJobs[request.id]?.isActive != true
            ) {
                finishPaymentRequestPreparation(preparation)
            }
        }
    }

    private suspend fun reopenRetainedHardwarePayment(
        request: PaykitPaymentRequest,
        generation: Long,
        preparation: PaymentRequestPreparation?,
        walletGeneration: Long?,
    ): Boolean {
        if (!canPrepareSend(walletGeneration)) return true
        val retained = runSuspendCatching { paykitPaymentProofRepo.retainedHardwareOnchainRequest(request) }
        if (!canPrepareSend(walletGeneration)) return true
        retained.exceptionOrNull()?.let {
            toast(it)
            return true
        }
        if (!canPrepareSend(walletGeneration)) return true
        val proof = retained.getOrNull() ?: return false
        val identity = proof.identity
        if (!isCurrentPaymentRequestPresentation(request, generation, preparation) ||
            !PubkyPublicKeyFormat.matches(identity, pubkyRepo.publicKey.value)
        ) {
            return true
        }
        val permission = paykitPaymentRequestRepo.ensurePaymentAllowed(request)
        if (!canPrepareSend(walletGeneration)) return true
        permission.exceptionOrNull()?.let {
            toast(it)
            return true
        }
        val originalTerms = runCatching { proof.onchainPaymentTerms(request) }.getOrElse {
            toast(it)
            return true
        }
        if (!resetSendState(
                isPaymentRequest = true,
                paymentRequestNote = request.note,
                isMerchantPaymentRequest = request.isMerchantRequest,
                hardwareWalletId = proof.onchainWalletId,
                incomingPaymentRequestId = request.id,
                selectedTags = requestedPaymentRequestTags,
                walletGeneration = walletGeneration,
            )
        ) {
            return true
        }
        if (!isCurrentPaymentRequestPresentation(request, generation, preparation) ||
            !PubkyPublicKeyFormat.matches(identity, pubkyRepo.publicKey.value)
        ) {
            return true
        }
        paykitPaymentTerms = originalTerms
        paykitReviewedAmount = originalTerms.amount
        // The retained receipt authorizes only reopening the same signed payment, not preparing another spend.
        setActiveContactPaymentContext(
            ContactPaymentContext(publicKey = request.counterparty, incomingPaymentRequest = request),
        )
        _sendUiState.update {
            it.copy(
                contactPaymentProfile = activeContactPaymentProfile(),
                address = requireNotNull(proof.onchainAddress),
                addressInput = requireNotNull(proof.onchainAddress),
                isAddressInputValid = true,
                amount = requireNotNull(proof.onchainAmountSats),
                payMethod = SendMethod.ONCHAIN,
            ).withLockedRetainedFee(
                feeRate = requireNotNull(proof.hardwareFeeRate),
                miningFeeSats = requireNotNull(proof.hardwareMiningFeeSats),
            )
        }
        preparation?.let { paymentRequestPreparation.compareAndSet(it, null) }
        showSheet(
            Sheet.Send(SendRoute.Confirm, hardwareWalletId = proof.onchainWalletId)
        ) { canPrepareSend(walletGeneration) }
        return true
    }

    private fun finishIncomingPaymentRequestPreparation(
        request: PaykitPaymentRequest,
        generation: Long,
        preparation: PaymentRequestPreparation?,
        presentationResult: Result<PublicPaykitPaymentResult>,
        walletGeneration: Long?,
    ): Boolean {
        if (!isCurrentPaymentRequestPresentation(request, generation, preparation) ||
            isPaymentRequestPresentationBlocked(preparation)
        ) {
            return true
        }
        val error = presentationResult.exceptionOrNull()
        if (error is PaykitPaymentRequestError.RequestExpired) {
            finishExpiredPaymentRequestPresentation(request)
            return false
        }
        if (error != null) paykitPaymentRequestDiagnostics.logPresentationFailure(request.counterparty, error)
        if (!paykitPaymentRequestRepo.isPending(request)) {
            if (requestedPaymentRequestId.value == request.id && requestedPaymentRequestIdentity == null) {
                invalidatePaymentRequestPresentation()
                clearRequestedPaymentRequest()
            }
            return false
        }
        val result = presentationResult.getOrNull()
        if (result !is PublicPaykitPaymentResult.Opened) {
            if (result == PublicPaykitPaymentResult.PrivateLinkPending) {
                finishPrivateLinkPendingPaymentRequestPresentation(request)
            } else if (result == PublicPaykitPaymentResult.NotOpened) {
                finishUnavailablePaymentRequestPresentation(
                    request,
                    IncomingPaykitPaymentRequestFailureReason.EndpointNotPayable,
                )
            } else if (
                result != PublicPaykitPaymentResult.WaitingForUpdatedPaymentList &&
                requestedPaymentRequestId.value == request.id
            ) {
                finishFailedRequestedPaymentRequestPresentation(
                    request = request,
                    reason = result?.incomingPaymentRequestFailureReason
                        ?: IncomingPaykitPaymentRequestFailureReason.ResolutionFailed,
                )
            } else {
                deferPaymentRequestPresentation(
                    request = request,
                    reason = result?.incomingPaymentRequestFailureReason
                        ?: IncomingPaykitPaymentRequestFailureReason.ResolutionFailed,
                )
            }
            return preparation != null && paymentRequestPresentationRetryJobs[request.id]?.isActive == true
        }
        openContactPayment(
            paymentRequest = result.paymentRequest,
            publicKey = request.counterparty,
            privatePaymentContext = result.privatePaymentContext,
            incomingPaymentRequest = request,
            selectedTags = requestedPaymentRequestTags.takeIf { requestedPaymentRequestId.value == request.id }
                ?: persistentListOf(),
            endpoints = result.endpoints,
            walletGeneration = walletGeneration,
        )
        return true
    }

    private fun finishFailedRequestedPaymentRequestPresentation(
        request: PaykitPaymentRequest,
        reason: IncomingPaykitPaymentRequestFailureReason,
    ) {
        paykitPaymentRequestDiagnostics.logPresentationRejection(request.counterparty, reason)
        val restorePaymentRequestSheet = shouldRestorePaymentRequestSheet
        paymentRequestPresentationGeneration++
        clearRequestedPaymentRequest()
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__payment_request),
            description = context.getString(R.string.slashtags__error_pay_waiting_msg),
            testTag = "PaymentRequestWaitingForDetailsToast",
        )
        if (restorePaymentRequestSheet) showSheet(Sheet.PaymentRequests)
        completePaymentRequestPresentation(request)
    }

    private fun finishPrivateLinkPendingPaymentRequestPresentation(request: PaykitPaymentRequest) {
        paykitPaymentRequestDiagnostics.logPresentationRejection(
            request.counterparty,
            IncomingPaykitPaymentRequestFailureReason.PaymentDetailsPending,
        )
        val isRequested = requestedPaymentRequestId.value == request.id
        val restorePaymentRequestSheet = isRequested && shouldRestorePaymentRequestSheet
        if (isRequested) {
            paymentRequestPresentationGeneration++
            clearRequestedPaymentRequest()
        }
        clearPaymentRequestPresentationRetry(request.id)
        if (paymentRequestPreparation.value?.request?.id == request.id) {
            dismissedPreparingRequestIds.add(request.id)
        }
        if (!isRequested) return
        finishPaymentRequestPreparation(paymentRequestPreparation.value)
        toast(
            type = Toast.ToastType.INFO,
            title = context.getString(R.string.wallet__payment_request),
            description = context.getString(R.string.slashtags__error_pay_waiting_msg),
        )
        if (restorePaymentRequestSheet && currentSheet.value == null) showSheet(Sheet.PaymentRequests)
    }

    private fun isCurrentPaymentRequestPresentation(
        request: PaykitPaymentRequest,
        generation: Long,
        preparation: PaymentRequestPreparation?,
    ): Boolean {
        if (preparation != null && !ownsPaymentRequestPreparation(preparation)) return false
        return activePaymentRequestPresentationGeneration == generation &&
            paymentRequestPresentationGeneration == generation &&
            !paykitPaymentRequestRepo.isProcessing(request) &&
            (requestedPaymentRequestId.value?.let { it == request.id } ?: true)
    }

    private fun deferPaymentRequestPresentation(
        request: PaykitPaymentRequest,
        reason: IncomingPaykitPaymentRequestFailureReason,
    ) {
        paykitPaymentRequestDiagnostics.logPresentationRejection(request.counterparty, reason)
        val attempt = paymentRequestPresentationRetryAttempts[request.id] ?: 0
        val retryDelay = PAYKIT_PAYMENT_REQUEST_PRESENTATION_RETRY_DELAYS.getOrNull(attempt)
            ?: if (requestedPaymentRequestId.value == request.id) {
                Logger.warn(
                    "Stopped retrying requested incoming Paykit payment request after " +
                        "'${attempt + 1}' presentation attempts",
                    context = TAG,
                )
                val restorePaymentRequestSheet = shouldRestorePaymentRequestSheet
                paymentRequestPresentationGeneration++
                clearRequestedPaymentRequest()
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.wallet__payment_request),
                    description = context.getString(R.string.wallet__payment_request_unavailable),
                    testTag = "PaymentRequestUnavailableToast",
                )
                if (restorePaymentRequestSheet) showSheet(Sheet.PaymentRequests)
                completePaymentRequestPresentation(request)
                return
            } else {
                PAYKIT_PAYMENT_REQUEST_PRESENTATION_RETRY_INTERVAL
            }
        paymentRequestPresentationRetryAttempts[request.id] =
            (attempt + 1).coerceAtMost(PAYKIT_PAYMENT_REQUEST_PRESENTATION_RETRY_DELAYS.size)
        if (attempt == 0 && requestedPaymentRequestId.value == request.id) {
            toast(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.wallet__payment_request),
                description = context.getString(R.string.wallet__payment_request_waiting_for_details),
            )
        }
        paymentRequestPresentationRetryJobs.remove(request.id)?.cancel()
        paymentRequestPresentationRetryJobs[request.id] = viewModelScope.launch {
            delay(retryDelay)
            paymentRequestPresentationRetryJobs.remove(request.id)
            presentNextIncomingPaykitPaymentRequest()
        }
    }

    private fun toastExpiredPaymentRequests(expired: List<PaykitPaymentRequest>) {
        if (!isPaykitEnabled.value) return
        // The opened request and the one being paid get their own feedback.
        val handledIds = setOfNotNull(requestedPaymentRequestId.value, activeIncomingPaymentRequest()?.id)
        val newlyExpired = expired.filter { it.id !in handledIds && it.id !in expiredFeedbackRequestIds }
        if (newlyExpired.isEmpty()) return
        // A refresh that started before the expiry can restore a request, so toast each one once.
        expiredFeedbackRequestIds += newlyExpired.map { it.id }
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__payment_request),
            description = context.getString(R.string.wallet__payment_request_expired),
            testTag = "PaymentRequestExpiredToast",
        )
    }

    private fun finishExpiredPaymentRequestPresentation(request: PaykitPaymentRequest) {
        paykitPaymentRequestDiagnostics.logPresentationRejection(
            request.counterparty,
            IncomingPaykitPaymentRequestFailureReason.RequestExpired,
        )
        val restorePaymentRequestSheet =
            requestedPaymentRequestId.value == request.id && shouldRestorePaymentRequestSheet
        val showExpiredToast = requestedPaymentRequestId.value == request.id
        if (requestedPaymentRequestId.value == request.id) {
            val hideExpiredRequestSendSheet = invalidatePaymentRequestPresentation(requestId = request.id)
            clearRequestedPaymentRequest()
            if (hideExpiredRequestSendSheet) hideSheet()
        }
        clearPaymentRequestPresentationRetry(request.id)
        if (!showExpiredToast) return
        expiredFeedbackRequestIds += request.id
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__payment_request),
            description = context.getString(R.string.wallet__payment_request_expired),
            testTag = "PaymentRequestExpiredToast",
        )
        if (restorePaymentRequestSheet && currentSheet.value == null) showSheet(Sheet.PaymentRequests)
    }

    private fun finishUnavailablePaymentRequestPresentation(
        request: PaykitPaymentRequest,
        reason: IncomingPaykitPaymentRequestFailureReason = IncomingPaykitPaymentRequestFailureReason.ResolutionFailed,
    ) {
        paykitPaymentRequestDiagnostics.logPresentationRejection(request.counterparty, reason)
        val endpointNotPayable = reason == IncomingPaykitPaymentRequestFailureReason.EndpointNotPayable
        val restorePaymentRequestSheet =
            requestedPaymentRequestId.value == request.id && shouldRestorePaymentRequestSheet
        val showUnavailableToast = requestedPaymentRequestId.value == request.id || endpointNotPayable
        if (endpointNotPayable) dismissedPreparingRequestIds.add(request.id)
        if (requestedPaymentRequestId.value == request.id) {
            invalidatePaymentRequestPresentation()
            clearRequestedPaymentRequest()
        }
        clearPaymentRequestPresentationRetry(request.id)
        if (!showUnavailableToast) return
        finishPaymentRequestPreparation(paymentRequestPreparation.value)
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__payment_request),
            description = context.getString(R.string.wallet__payment_request_unavailable),
            testTag = "PaymentRequestUnavailableToast",
        )
        if (restorePaymentRequestSheet && currentSheet.value == null) showSheet(Sheet.PaymentRequests)
    }

    private fun retainPaymentRequestPresentationState(requests: List<PaykitPaymentRequest>) {
        val requestIds = requests.mapTo(mutableSetOf()) { it.id }
        dismissedPreparingRequestIds.retainAll(requestIds)
        paymentRequestPresentationRetryAttempts.keys.retainAll(requestIds)
        paymentRequestPresentationRetryJobs.keys.filter { it !in requestIds }.forEach {
            paymentRequestPresentationRetryJobs.remove(it)?.cancel()
        }
        if (requestedPaymentRequestIdentity != null) return
        val requestedRequest = requestedPaymentRequest
        if (requestedRequest != null && requestedRequest.id !in requestIds) {
            if (paykitPaymentRequestRepo.isExpired(requestedRequest)) {
                finishExpiredPaymentRequestPresentation(requestedRequest)
                return
            }
            finishUnavailablePaymentRequestPresentation(requestedRequest)
        } else if (requestedPaymentRequestId.value?.let { it !in requestIds } == true) {
            invalidatePaymentRequestPresentation()
            clearRequestedPaymentRequest()
        }
    }

    private fun clearPaymentRequestPresentationRetry(requestId: PaykitPaymentRequestId) {
        paymentRequestPresentationRetryAttempts.remove(requestId)
        paymentRequestPresentationRetryJobs.remove(requestId)?.cancel()
    }

    private fun clearPaymentRequestPresentationRetries() {
        paymentRequestPresentationRetryJobs.values.forEach { it.cancel() }
        paymentRequestPresentationRetryJobs.clear()
        paymentRequestPresentationRetryAttempts.clear()
    }

    private fun completePaymentRequestPresentation(request: PaykitPaymentRequest) {
        synchronized(contactPaymentContextLock) {
            if (request.id in paymentRequestPresentationCompletionJobs) return
            val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                paykitPaymentRequestRepo.markPresented(request)
            }
            paymentRequestPresentationCompletionJobs[request.id] = job
            job.invokeOnCompletion {
                synchronized(contactPaymentContextLock) {
                    paymentRequestPresentationCompletionJobs.remove(request.id, job)
                }
            }
            job.start()
        }
    }

    private fun resetPaykitPresentationState(
        dismissActiveRequest: Boolean,
        preserveRequestedPaymentRequest: Boolean,
    ) {
        _sendUiState.update { it.copy(resolvedHardwarePaymentTxId = null) }
        dismissedPreparingRequestIds.clear()
        invalidatePaymentRequestPresentation(dismissActiveRequest)
        clearPaymentRequestPresentationRetries()
        val completions = synchronized(contactPaymentContextLock) {
            paymentRequestPresentationCompletionJobs.values.toList().also {
                paymentRequestPresentationCompletionJobs.clear()
            }
        }
        completions.forEach { it.cancel() }
        if (!preserveRequestedPaymentRequest) {
            deferredSubscriptionNotification = null
            clearRequestedPaymentRequest()
        }
        paymentRequestSheetTransitionJob?.cancel()
        paymentRequestSheetTransitionJob = null
    }

    private fun clearRequestedPaymentRequest(restoreDeferredReminder: Boolean = true) {
        _requestedPaymentRequestId.update { null }
        requestedPaymentRequest = null
        shouldRestorePaymentRequestSheet = false
        requestedPaymentRequestIdentity = null
        requestedPaymentRequestTags = persistentListOf()
        if (restoreDeferredReminder) restoreDeferredSubscriptionNotification()
    }

    private fun restoreDeferredSubscriptionNotification() {
        if (requestedPaymentRequestId.value != null) return
        val reminder = deferredSubscriptionNotification?.takeIf {
            PubkyPublicKeyFormat.matches(it.identity, pubkyRepo.publicKey.value)
        }
        deferredSubscriptionNotification = null
        _requestedPaymentRequestId.update { reminder?.requestId }
        requestedPaymentRequestIdentity = reminder?.identity
    }

    fun setPaymentRequestOverlayVisible(visible: Boolean) {
        if (isPaymentRequestOverlayVisible == visible) return
        isPaymentRequestOverlayVisible = visible
        if (visible) {
            clearPaymentRequestPreparation()
        } else {
            viewModelScope.launch { presentNextIncomingPaykitPaymentRequest() }
        }
    }

    private fun clearPaymentRequestPreparation() {
        clearPaymentRequestPreparation(paymentRequestPreparation.value)
    }

    private fun ownsPaymentRequestPreparation(preparation: PaymentRequestPreparation): Boolean {
        if (paymentRequestPreparation.value !== preparation || currentSheet.value !== preparation.sheet) return false
        if (preparation.generation != paymentRequestPresentationGeneration || !_isAuthenticated.value) return false
        return PubkyPublicKeyFormat.matches(preparation.identity, pubkyRepo.publicKey.value) &&
            paykitPaymentRequestRepo.pendingRequest(preparation.request.id) == preparation.request
    }

    private fun finishPaymentRequestPreparation(preparation: PaymentRequestPreparation?) {
        if (preparation == null || !paymentRequestPreparation.compareAndSet(preparation, null)) return
        _currentSheet.update { if (it === preparation.sheet) null else it }
    }

    private fun clearPaymentRequestPreparation(preparation: PaymentRequestPreparation?) {
        if (preparation == null || !paymentRequestPreparation.compareAndSet(preparation, null)) return
        paymentRequestPresentationGeneration++
        scheduledScan?.takeIf { it.contactPaymentContext?.incomingPaymentRequest?.id == preparation.request.id }
            ?.job?.cancel()
        synchronized(contactPaymentContextLock) {
            if (activeContactPaymentContext?.incomingPaymentRequest?.id == preparation.request.id) {
                activeContactPaymentContext = null
                preparedContactPaymentContext = null
            }
        }
        _currentSheet.update { if (it === preparation.sheet) null else it }
    }

    private fun invalidatePaymentRequestPresentation(
        dismissActiveRequest: Boolean = false,
        requestId: PaykitPaymentRequestId? = null,
    ): Boolean {
        clearPaymentRequestPreparation()
        fun targetsRequest(context: ContactPaymentContext?): Boolean {
            val scanRequestId = context?.incomingPaymentRequest?.id ?: return false
            return requestId == null || scanRequestId == requestId
        }

        paymentRequestPresentationGeneration++
        scheduledScan
            ?.takeIf { targetsRequest(it.contactPaymentContext) }
            ?.job
            ?.cancel()
        synchronized(deferredScanLock) {
            if (targetsRequest(deferredScan?.contactPaymentContext)) {
                val admission = deferredScan?.admission
                deferredScan = null
                admission?.cancel()
            }
            if (targetsRequest(scanAfterPubkyAuth?.contactPaymentContext)) {
                val admission = scanAfterPubkyAuth?.admission
                scanAfterPubkyAuth = null
                admission?.cancel()
            }
        }
        val shouldHideRequestSendSheet = if (requestId != null) {
            synchronized(contactPaymentContextLock) {
                val ownsActiveContext = activeContactPaymentContext?.incomingPaymentRequest?.id == requestId
                if (ownsActiveContext) {
                    activeContactPaymentContext = null
                }
                if (preparedContactPaymentContext?.incomingPaymentRequest?.id == requestId) {
                    preparedContactPaymentContext = null
                }
                ownsActiveContext && currentSheet.value is Sheet.Send
            }
        } else {
            false
        }
        if (dismissActiveRequest && activeIncomingPaymentRequest() != null) {
            if (currentSheet.value is Sheet.Send) {
                hideSheet(shouldFlushDeferredScan = false)
            } else {
                clearActiveContactPaymentContext()
            }
        }
        return shouldHideRequestSendSheet
    }

    private suspend fun refreshPrivateOnlyPaykitApp(reason: String, onlyIfNeeded: Boolean = false) {
        val signIn = pubkyRepo.currentSignIn() ?: return
        val isStillCurrent = publicPaykitPublicationAdmission(signIn)
        val settings = settingsStore.data.first()
        if (!isStillCurrent()) return
        if (!settings.sharesPrivatePaykitEndpoints || settings.sharesPublicPaykitEndpoints) return
        val identity = signIn.publicKey
        if (onlyIfNeeded && PubkyPublicKeyFormat.matches(privatePaykitAppRegistrationIdentity, identity)) return
        privatePaykitAppRegistrationIdentity = null

        val canSync: suspend () -> Boolean = {
            val current = settingsStore.data.first()
            isStillCurrent() && current.sharesPrivatePaykitEndpoints && !current.sharesPublicPaykitEndpoints
        }
        publicPaykitRepo.syncPaykitApp(priority = Priority.Background, canSync = canSync)
            .onSuccess {
                if (canSync()) {
                    privatePaykitAppRegistrationIdentity = identity
                }
            }
            .onFailure {
                Logger.warn("Failed to refresh private Paykit app registration for '$reason'", it, context = TAG)
            }
    }

    private suspend fun retryPendingPaykitEndpointRemoval(contactKeys: Collection<String>, reason: String) {
        val signIn = pubkyRepo.currentSignIn()
        val isStillCurrent = publicPaykitPublicationAdmission(signIn)
        if (!isStillCurrent()) return
        contactPaymentSettingsRepo.reconcilePendingEndpoints {
            privatePaykitRepo.retryPendingEndpointRemoval(contactKeys, isStillCurrent)
                .onFailure {
                    Logger.warn("Failed to retry private Paykit endpoint removal for '$reason'", it, context = TAG)
                }

            val settings = settingsStore.data.first()
            if (!isStillCurrent()) return@reconcilePendingEndpoints
            if (settings.publicPaykitCleanupPending ||
                settings.sharesPublicPaykitEndpoints && publicPaykitRepo.hasPendingLightningRefresh
            ) {
                val reconciliationResult = if (settings.sharesPublicPaykitEndpoints) {
                    publicPaykitRepo.syncCurrentPublishedEndpoints(canPublish = isStillCurrent)
                } else {
                    publicPaykitRepo.syncPublishedEndpoints(
                        publish = false,
                        appSyncPriority = Priority.Ordered,
                        isStillCurrent = isStillCurrent,
                    )
                }
                reconciliationResult
                    .onFailure {
                        Logger.warn("Failed to reconcile public Paykit state for '$reason'", it, context = TAG)
                    }
            }
        }
    }

    private fun handleLdkEvent(update: NodeEventUpdate) {
        val event = update.event
        if (!walletRepo.walletExists()) return
        val isStoredIdentityCurrent = pubkyRepo.storedIdentityGuard()
        val signIn = pubkyRepo.currentSignIn()
        val isPaykitIdentityCurrent = {
            isStoredIdentityCurrent() && (signIn == null || pubkyRepo.isCurrent(signIn))
        }
        val publicPaykitAdmission = publicPaykitPublicationAdmission(signIn)
        val walletGeneration = connectionRecovery.currentGeneration()
        Logger.debug("LDK-node event received in $TAG: ${event.toLogText()}", context = TAG)

        val receiveSheetToClose = receiveSheetContext?.takeIf { context ->
            context.isSettledBy(update) && _currentSheet.value === context.sheet
        }

        viewModelScope.launch {
            runCatching {
                when (event) {
                    is PaymentEvent.Failed -> handlePaymentFailed(event)
                    is PaymentEvent.Received -> handlePaymentReceived(
                        event,
                        receiveSheetToClose,
                        walletGeneration,
                        isPaykitIdentityCurrent,
                    )
                    is PaymentEvent.Successful -> handlePaymentSuccessful(event)
                    is LdkNodeEvent -> handleLdkNodeEvent(event, publicPaykitAdmission)
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                Logger.error("LDK event handler error", e, context = TAG)
            }
        }
    }

    private suspend fun handleLdkNodeEvent(
        nodeEvent: LdkNodeEvent,
        publicPaykitAdmission: () -> Boolean,
    ) {
        when (val event = nodeEvent.event) {
            is Event.BalanceChanged -> handleBalanceChanged()
            is Event.ChannelClosed -> handleChannelClosed(event)
            is Event.ChannelPending -> handleChannelPending()
            is Event.ChannelReady -> handleChannelReady()
            is Event.SyncCompleted -> handleSyncCompleted(publicPaykitAdmission)
            // The on-chain wallet tells of its transactions itself
            else -> Unit
        }
    }

    private suspend fun handleBalanceChanged() {
        walletRepo.syncBalances()
        transferRepo.syncTransferStates()
    }

    private suspend fun handleChannelReady() {
        refreshPaykitEndpointsAfterChannelAvailabilityChanged("channel ready")
        notifyChannelReady()
        delay(PAYKIT_CHANNEL_USABILITY_REFRESH_DELAY_MS)
        refreshPaykitEndpointsAfterChannelAvailabilityChanged(
            reason = "channel ready delayed",
            forceRefreshLightning = true,
        )
    }

    private suspend fun refreshPaykitEndpointsAfterChannelAvailabilityChanged(
        reason: String,
        forceRefreshLightning: Boolean = false,
    ) {
        transferRepo.syncTransferStates()
        walletRepo.syncBalances()
        refreshPublicPaykitEndpointsIfEnabled(forceRefreshLightning = forceRefreshLightning)
        refreshPrivatePaykitEndpointsIfEnabled(reason, forceRefreshLightning = forceRefreshLightning)
    }

    private suspend fun handleChannelPending() = transferRepo.syncTransferStates()

    private suspend fun handleChannelClosed(event: Event.ChannelClosed) {
        val reason = event.reason
        if (reason != null) {
            val (isCounterpartyClose, isForceClose) = classifyClosureReason(reason)
            if (isCounterpartyClose) {
                createTransferForCounterpartyClose(event.channelId, isForceClose)
                if (isSavingsWaiting()) isConnectionClosedQueued = true else showSheet(Sheet.ConnectionClosed)
            }
        }
        transferRepo.syncTransferStates()
        walletRepo.syncBalances()
        refreshPublicPaykitEndpointsIfEnabled()
        refreshPrivatePaykitEndpointsIfEnabled("channel closed")
    }

    private suspend fun createTransferForCounterpartyClose(channelId: String, isForceClose: Boolean) {
        val transferType = if (isForceClose) TransferType.FORCE_CLOSE else TransferType.COOP_CLOSE

        val balances = lightningRepo.getBalancesAsync().getOrNull()
        val lightningBalance = balances?.lightningBalances?.find { it.channelId() == channelId }
        var channelBalance = lightningBalance?.amountSats() ?: 0uL

        // The sweep holds what the close actually paid us.
        if (channelBalance == 0uL) {
            channelBalance = balances?.pendingBalancesFromChannelClosures.orEmpty()
                .filter { it.channelId() == channelId }
                .fold(0uL) { total, sweep -> total.safe() + sweep.amountSats().safe() }
        }

        // Last resort, from the record kept at close: outbound capacity plus our reserve, which overstates a balance
        // below the reserve, but never the channel capacity.
        if (channelBalance == 0uL) {
            val closedChannels = runCatching {
                coreService.activity.closedChannels(SortDirection.DESC)
            }.getOrNull()
            channelBalance = closedChannels
                ?.firstOrNull { it.channelId == channelId }
                ?.amountOnClose ?: 0uL
        }

        if (channelBalance > 0uL) {
            transferRepo.createTransfer(
                type = transferType,
                amountSats = channelBalance.toLong(),
                channelId = channelId,
                claimableAtHeight = lightningBalance?.claimableAtHeight(),
            )
        }
    }

    private fun classifyClosureReason(reason: ClosureReason): Pair<Boolean, Boolean> {
        return when (reason) {
            is ClosureReason.CounterpartyForceClosed -> true to true
            is ClosureReason.CommitmentTxConfirmed -> true to true
            is ClosureReason.CounterpartyInitiatedCooperativeClosure -> true to false
            is ClosureReason.CounterpartyCoopClosedUnfundedChannel -> true to false
            else -> false to false
        }
    }

    private suspend fun handleSyncCompleted(canPublish: () -> Boolean) {
        walletRepo.debounceSyncByEvent {
            viewModelScope.launch { refreshPublicPaykitAddressAfterActivitySync(canPublish) }
        }

        privatePaykitRepo.reconcileReceivedPayments()
            .onFailure {
                Logger.warn("Failed to reconcile private Paykit invoices", it, context = TAG)
            }
        privatePaykitRepo.handleOnchainActivity()
            .onFailure {
                Logger.warn("Failed to reconcile private Paykit on-chain activity", it, context = TAG)
            }
    }

    /** Runs until the address types without a balance were looked at once with the whole history known. */
    private suspend fun pruneAddressTypesAfterRestore() {
        do {
            delay(POST_RESTORE_PRUNE_DELAY_MS)
        } while (!lightningRepo.pruneEmptyAddressTypesAfterRestore())
        withContext(NonCancellable) {
            settingsStore.update { it.copy(pendingRestoreAddressTypePrune = false) }
            walletRepo.debounceSyncByEvent {}
        }
    }

    /** Whether the RN app's channel files can be the only copy of its channels, which a wipe then keeps. */
    suspend fun isChannelMigrationPending(): Boolean = withContext(bgDispatcher) {
        migrationService.shouldWarnAboutChannelsOnReset()
    }

    private fun showOnchainNotice(notice: OnchainEventNotice) {
        when (notice) {
            is OnchainEventNotice.Received -> showTransactionSheet(
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.ONCHAIN,
                    direction = NewTransactionSheetDirection.RECEIVED,
                    paymentHashOrTxId = notice.txid,
                    sats = notice.sats.toLong(),
                ),
            )
            is OnchainEventNotice.ReceivedReplaced -> notifyReceivedTransactionReplaced()
            is OnchainEventNotice.SentReplaced -> notifySentTransactionReplaced()
            is OnchainEventNotice.Unconfirmed -> notifyTransactionUnconfirmed()
            is OnchainEventNotice.Removed -> notifyTransactionRemoved()
            is OnchainEventNotice.AddressTypeOn -> notifyAddressTypeOn(notice.type)
            is OnchainEventNotice.AddressTypesFound -> {
                notifyAddressTypesFound(notice.types)
                viewModelScope.launch { lightningRepo.toldTypes(notice.types) }
            }
        }
    }

    /** The receive screen saw [sats] at its address before the wallet lists the payment, so there is no txid yet. */
    fun onOnchainReceivedAtShownAddress(sats: ULong) {
        showTransactionSheet(
            NewTransactionSheetDetails(
                type = NewTransactionSheetType.ONCHAIN,
                direction = NewTransactionSheetDirection.RECEIVED,
                sats = sats.toLong(),
            ),
        )
    }

    private suspend fun schedulePublicPaykitRefreshAfterActivitySync(canPublish: () -> Boolean) {
        if (!canPublish() || !isPaykitEnabled.value || !settingsStore.data.first().sharesPublicPaykitEndpoints) return
        walletRepo.debounceSyncByEvent {
            viewModelScope.launch { refreshPublicPaykitAddressAfterActivitySync(canPublish) }
        }
    }

    private suspend fun refreshPublicPaykitAddressAfterActivitySync(canPublish: () -> Boolean) {
        if (!canPublish() || !isPaykitEnabled.value) return
        val settings = settingsStore.data.first()
        if (!settings.sharesPublicPaykitEndpoints) return
        val signIn = pubkyRepo.currentSignIn() ?: return
        if (!settings.publicPaykitCleanupPending && !publicPaykitRepo.hasPendingLightningRefresh) {
            if (!PublicPaykitRepo.isOnchainPaymentOptionEnabled(settings)) return
            val needsRotation = privatePaykitAddressReservationRepo.needsPublicAddressRotation(signIn.publicKey)
                .onFailure { Logger.warn("Failed to check public Paykit address rotation", it, context = TAG) }
                .getOrDefault(false)
            if (!needsRotation) return
        }
        refreshPublicPaykitEndpointsIfEnabled(canPublish = canPublish)
    }

    private suspend fun handlePaymentFailed(event: PaymentEvent.Failed) {
        val outcome = quickPayRepo.signalCompletion(
            paymentId = event.paymentId,
            paymentHash = event.paymentHash,
            success = false,
            failureReason = event.reason,
        )
        val paymentHash = event.paymentHash ?: outcome.invoicePaymentHash ?: event.paymentId
        if (paymentHash != null) {
            viewModelScope.launch {
                paykitPaymentProofRepo.failLightningPayment(paymentHash)
                refreshIncomingPaykitPaymentRequests()
            }
            refreshPaymentActivity(paymentHash)
            // A failed automatic Allowance payment falls back to the request's manual flow without a send error.
            if (isAutomaticAllowancePayment(paymentHash)) return
            if (pendingPaymentRepo.isPending(paymentHash)) {
                releaseFailedSwapHold(paymentHash)
                clearPendingContactPaymentContext(paymentHash)
                clearSentSend(paymentHash)
                pendingPaymentRepo.resolve(PendingPaymentResolution.Failure(paymentHash, event.reason))
                if (shouldNotifyPendingResolution(paymentHash)) {
                    notifyPendingPaymentFailed()
                }
                return
            }
            if (outcome.sessionNotified) return
            if (closeActiveSendForFailedPayment(paymentHash, event.reason)) return
        }
        notifyPaymentFailed(event.reason)
    }

    private fun shouldNotifyPendingResolution(paymentHash: String): Boolean {
        if (isQuickPayHandling(paymentHash)) return false
        if (_quickPayData.value != null && _currentSheet.value !is Sheet.Send) return true
        return _currentSheet.value !is Sheet.Send || !pendingPaymentRepo.isActive(paymentHash)
    }

    private fun closeActiveSendForFailedPayment(paymentHash: String, reason: PaymentFailureReason?): Boolean {
        val activePaymentHash = _sendUiState.value.decodedInvoice?.paymentHash?.toHex()
            ?: _sendUiState.value.activePaykitSwapRoute?.holdPaymentHash
        if (_currentSheet.value !is Sheet.Send || activePaymentHash != paymentHash) return false

        setSendEffect(
            SendEffect.NavigateToError(
                failure = reason.toSendFailureDetails(
                    context = context,
                    paymentRequest = _sendUiState.value.currentLightningPaymentRequest(),
                ),
                // The swap provider consumed the committed quote, so a retry re-quotes from the amount.
                retryRoute = if (_sendUiState.value.activePaykitSwapRoute != null) {
                    SendRetryRoute.Amount
                } else {
                    SendRetryRoute.Confirm
                },
            )
        )
        return true
    }

    private fun SendUiState.currentLightningPaymentRequest(): String? {
        if (payMethod != SendMethod.LIGHTNING) return null
        return decodedInvoice?.bolt11 ?: (lnurl as? LnurlParams.LnurlPay)?.data?.supportPaymentRequest()
    }

    private suspend fun handlePaymentReceived(
        event: PaymentEvent.Received,
        receiveSheetToClose: ReceiveSheetContext?,
        walletGeneration: Long?,
        isIdentityCurrent: () -> Boolean,
    ) {
        val isWalletCurrent = { connectionRecovery.isCurrentGeneration(walletGeneration) }
        if (!isWalletCurrent()) return
        closeSettledReceiveSheet(receiveSheetToClose)
        activityRepo.notifyPaymentActivityChanged()

        val shouldReconcileReceipts = runSuspendCatching { presentPaymentReceived(event, isWalletCurrent) }
            .onFailure {
                Logger.warn("Failed to present Lightning receipt for '${event.paymentHash}'", it, context = TAG)
            }
            .getOrDefault(false)

        val isPaykitSessionCurrent = { isWalletCurrent() && isIdentityCurrent() }
        refreshPaykitAfterLightningReceive(event.paymentHash, isPaykitSessionCurrent)
        if (shouldReconcileReceipts) reconcilePaykitReceipts(isPaykitSessionCurrent)
    }

    private suspend fun refreshPaykitAfterLightningReceive(
        paymentHash: String,
        isSessionCurrent: () -> Boolean,
    ) {
        if (!isSessionCurrent()) return
        privatePaykitRepo.contactPublicKeyForPrivateInvoicePaymentHash(paymentHash)?.let { publicKey ->
            if (!isSessionCurrent()) return
            activityRepo.setContact(
                contactPublicKey = publicKey,
                forPaymentId = paymentHash,
                syncLdkPayments = false,
            )
        }
        if (!isSessionCurrent()) return
        if (pubkyRepo.currentSignIn() == null) pubkyRepo.isRestoringSession.first { !it }
        if (!isSessionCurrent()) return
        publicPaykitRepo.refreshPublishedBolt11ForPayment(
            paymentHash,
            canPublish = publicPaykitPublicationAdmission(),
            isStillCurrent = isSessionCurrent,
            admitPublication = { publication ->
                contactPaymentSettingsRepo.reconcilePendingEndpoints(waitForTurn = true, reconcile = publication)
            },
        ).onFailure {
            Logger.warn("Failed to refresh public Paykit invoice for '$paymentHash'", it, context = TAG)
        }
        if (!isSessionCurrent()) return
        privatePaykitRepo.handleReceivedPayment(paymentHash)
            .onFailure {
                Logger.warn("Failed to rotate private Paykit invoice for '$paymentHash'", it, context = TAG)
            }
    }

    private fun closeSettledReceiveSheet(context: ReceiveSheetContext?) {
        if (context == null) return
        if (receiveSheetContext !== context || _currentSheet.value !== context.sheet) return
        hideSheet()
    }

    private suspend fun handlePaymentSuccessful(event: PaymentEvent.Successful) {
        val paymentHash = event.paymentHash
        viewModelScope.launch {
            paykitPaymentProofRepo.completeLightningPayment(paymentHash, event.paymentPreimage)
            refreshIncomingPaykitPaymentRequests()
        }
        val isQuickPay = quickPayRepo.signalCompletion(
            paymentId = event.paymentId,
            paymentHash = paymentHash,
            success = true,
            feePaidMsat = event.feePaidMsat,
        ).wasQuickPay
        refreshPaymentActivity(paymentHash)
        // An automatic Allowance payment settles headlessly; the allowance repo posts its notice and contact tag.
        if (isAutomaticAllowancePayment(paymentHash)) return
        if (!pendingPaymentRepo.isPending(paymentHash)) {
            notifyPaymentSentOnLightning(event)
            return
        }
        // Send may show another payment by now, so only this one's contact counts.
        syncContactForActivity(paymentHash, isPendingOnly = true)
        val amountWithFeeSats = quickPaySettledAmountSats(paymentHash, isQuickPay, event.feePaidMsat)
        pendingPaymentRepo.resolve(
            PendingPaymentResolution.Success(
                paymentHash = paymentHash,
                amountWithFeeSats = amountWithFeeSats,
            ),
        )
        if (shouldNotifyPendingResolution(paymentHash)) {
            notifyPendingPaymentSucceeded()
        }
    }

    private fun isQuickPayHandling(paymentHash: String): Boolean {
        if (_quickPayData.value == null || _currentSheet.value !is Sheet.Send) return false
        return _sendUiState.value.decodedInvoice?.paymentHash?.toHex() == paymentHash
    }

    private suspend fun refreshPaymentActivity(paymentHash: String) {
        // Spark records its own sends; the node's record of the hash is an earlier attempt that would overwrite it.
        if (lightningRepo.isSparkSend(paymentHash)) return
        runSuspendCatching { activityRepo.handlePaymentEvent(paymentHash) }.onFailure {
            Logger.warn("Failed to refresh payment activity for '$paymentHash'", it, context = TAG)
        }
    }

    private suspend fun quickPaySettledAmountSats(
        paymentHash: String,
        isQuickPay: Boolean,
        feePaidMsat: ULong?,
    ): Long? {
        if (!isQuickPay) return null
        val principal = (
            activityRepo.findActivityByPaymentId(
                paymentHashOrTxId = paymentHash,
                type = ActivityFilter.LIGHTNING,
                txType = PaymentType.SENT,
                retry = true,
            ).getOrNull() as? Activity.Lightning
            )?.v1?.value
        return principal?.let {
            (it.safe() + msatFloorOf(feePaidMsat ?: 0u).safe()).toLong()
        }
    }

    // region Notifications

    private fun notifyChannelReady() {
        toast(
            type = Toast.ToastType.LIGHTNING,
            title = context.getString(R.string.lightning__channel_opened_title),
            description = context.getString(R.string.lightning__channel_opened_msg),
            testTag = "SpendingBalanceReadyToast",
        )
    }

    private fun notifyTransactionRemoved() = toast(
        type = Toast.ToastType.WARNING,
        title = context.getString(R.string.wallet__toast_transaction_removed_title),
        description = context.getString(R.string.wallet__toast_transaction_removed_description),
        testTag = "TransactionRemovedToast",
    )

    private fun notifyAddressTypeOn(type: AddressType) = toast(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.settings__addr_type__settings_updated),
        description = context.getString(R.string.settings__addr_type__on_again)
            .replace("{type}", type.addressTypeInfo().shortName),
        testTag = "AddressTypeOnToast",
    )

    private fun notifyAddressTypesFound(types: Set<AddressType>) = toast(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.settings__addr_type__settings_updated),
        description = context.getString(R.string.settings__addr_type__found_on)
            .replace("{types}", types.joinToString { it.addressTypeInfo().shortName }),
        testTag = "AddressTypesFoundToast",
    )

    private suspend fun presentPaymentReceived(event: PaymentEvent.Received, canPresent: () -> Boolean): Boolean {
        val command = NotifyPaymentReceived.Command.Lightning(event)
        val sheet = prepareReceivedSheet(command, canPresent) ?: return false
        val canPresentImmediately = { deferredLightningReceiptIds.isEmpty() && isLightningReceiptSlotFree() }
        val presented = presentLightningReceivedSheet(command, sheet) { canPresent() && canPresentImmediately() }
        if (!presented && !canPresentImmediately() && canPresent()) deferLightningReceivedSheet(command, canPresent)
        return true
    }

    private suspend fun prepareReceivedSheet(
        command: NotifyPaymentReceived.Command,
        canPresent: () -> Boolean,
    ): NewTransactionSheetDetails? {
        if (!canPresent()) return null
        return (notifyPaymentReceivedHandler(command).getOrNull() as? NotifyPaymentReceived.Result.ShowSheet)?.sheet
    }

    private suspend fun presentLightningReceivedSheet(
        command: NotifyPaymentReceived.Command.Lightning,
        sheet: NewTransactionSheetDetails,
        canPresent: () -> Boolean,
    ): Boolean = notifyPaymentReceivedHandler.present(
        command,
        canPresent = { canPresent() && canShowTransactionSheet() },
    ) { updateTransactionSheet(sheet) }

    private fun deferLightningReceivedSheet(
        command: NotifyPaymentReceived.Command.Lightning,
        canPresent: () -> Boolean,
    ) {
        val paymentId = command.event.paymentId ?: return
        val walletGeneration = connectionRecovery.currentGeneration() ?: return
        val receiptKey = walletGeneration to paymentId
        if (!canPresent() || !deferredLightningReceiptIds.add(receiptKey)) return
        viewModelScope.launch {
            try {
                runSuspendCatching {
                    deferredLightningReceiptMutex.withLock {
                        val isSheetSlotFree = combine(transactionSheetsEnabled, transactionSheet) { enabled, sheet ->
                            enabled && sheet == NewTransactionSheetDetails.EMPTY
                        }
                        while (canPresent()) {
                            isSheetSlotFree.first { it }
                            val sheet = prepareReceivedSheet(command, canPresent) ?: return@withLock
                            val presented = presentLightningReceivedSheet(command, sheet) {
                                canPresent() && isLightningReceiptSlotFree()
                            }
                            if (presented || isLightningReceiptSlotFree()) return@withLock
                        }
                    }
                }.onFailure {
                    Logger.warn("Failed to present deferred Lightning receipt for '$paymentId'", it, context = TAG)
                }
            } finally {
                deferredLightningReceiptIds.remove(receiptKey)
            }
        }
    }

    private fun reconcilePaykitReceipts(canReconcile: () -> Boolean = { true }) {
        if (!isPaykitEnabled.value) return
        viewModelScope.launch {
            if (canReconcile()) paykitReceiptRepo.reconcile()
        }
    }

    private fun notifyTransactionUnconfirmed() = toast(
        type = Toast.ToastType.WARNING,
        title = context.getString(R.string.wallet__toast_transaction_unconfirmed_title),
        description = context.getString(R.string.wallet__toast_transaction_unconfirmed_description),
        testTag = "TransactionUnconfirmedToast",
    )

    private fun notifyReceivedTransactionReplaced() = toast(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.wallet__toast_received_transaction_replaced_title),
        description = context.getString(R.string.wallet__toast_received_transaction_replaced_description),
        testTag = "ReceivedTransactionReplacedToast",
    )

    private fun notifySentTransactionReplaced() = toast(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.wallet__toast_transaction_replaced_title),
        description = context.getString(R.string.wallet__toast_transaction_replaced_description),
        testTag = "TransactionReplacedToast",
    )

    private fun notifyPendingPaymentSucceeded() = PendingPaymentNotification.success(context).let {
        toast(
            type = Toast.ToastType.LIGHTNING,
            title = it.title,
            description = it.body,
            testTag = "PendingPaymentSucceededToast",
        )
    }

    private fun notifyPendingPaymentFailed() = PendingPaymentNotification.error(context).let {
        toast(
            type = Toast.ToastType.ERROR,
            title = it.title,
            description = it.body,
            testTag = "PendingPaymentFailedToast",
        )
    }

    private fun notifyPaymentFailed(reason: PaymentFailureReason? = null) =
        notifyPaymentFailed(reason.toUserMessage(context))

    private fun notifyPaymentFailed(description: String) = toast(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.wallet__toast_payment_failed_title),
        description = description,
        testTag = "PaymentFailedToast",
    )

    private suspend fun notifyPaymentSentOnLightning(event: PaymentEvent.Successful): Result<Activity> {
        val paymentHash = event.paymentHash
        // TODO Temporary solution while LDK node doesn't return the sent value in the event
        return activityRepo.findActivityByPaymentId(
            paymentHashOrTxId = paymentHash,
            type = ActivityFilter.LIGHTNING,
            txType = PaymentType.SENT,
            retry = true
        ).onSuccess { activity ->
            onSendSuccess(
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.LIGHTNING,
                    direction = NewTransactionSheetDirection.SENT,
                    paymentHashOrTxId = event.paymentHash,
                    sats = activity.totalValue().toLong(),
                ),
            )
        }.onFailure {
            Logger.warn("Failed displaying sheet for event: $event", it, context = TAG)
        }
    }

    // endregion

    // region send

    private fun observeSendEvents() {
        viewModelScope.launch {
            sendEvents.collect {
                try {
                    when (it) {
                        SendEvent.EnterManually -> onEnterManuallyClick()
                        SendEvent.Paste -> onPasteClick()
                        SendEvent.Scan -> onScanClick()

                        is SendEvent.AddressChange -> onAddressChange(it.value)
                        SendEvent.AddressReset -> resetAddressInput()
                        is SendEvent.AddressContinue -> onAddressContinue(it)

                        is SendEvent.AmountChange -> onAmountChange(it.amount)
                        is SendEvent.AmountMax -> onAmountMax(it.amount)
                        SendEvent.AmountMaxAskAgain -> askMaxAgain()
                        SendEvent.AmountReset -> resetAmountInput()
                        SendEvent.AmountContinue -> try {
                            onAmountContinue()
                        } finally {
                            amountContinuePending = false
                        }
                        SendEvent.PaymentMethodSwitch, is SendEvent.PaymentMethodSelect -> try {
                            onPaymentMethodSwitch((it as? SendEvent.PaymentMethodSelect)?.source)
                        } finally {
                            fundingSourceSwitchPending = false
                            _sendUiState.update { state -> state.copy(isFundingSourceLoading = false) }
                        }

                        is SendEvent.CoinSelectionContinue -> onCoinSelectionContinue(it.utxos)

                        is SendEvent.CommentChange -> onCommentChange(it.value)

                        SendEvent.SpeedAndFee -> {
                            if (_sendUiState.value.isRetainedHardwarePayment) return@collect
                            if (_sendUiState.value.onchainFeeUi.estimates.isEmpty()) {
                                val generation = sendStateGeneration
                                val walletGeneration = connectionRecovery.currentGeneration()
                                launchOnchainFeeRefresh(generation, walletGeneration) {
                                    refreshOnchainFeeUi(walletGeneration)
                                    val refreshJob = currentCoroutineContext().job
                                    setSendEffect(SendEffect.NavigateToFee) {
                                        refreshJob.isActive && generation == sendStateGeneration &&
                                            connectionRecovery.isCurrentGeneration(walletGeneration)
                                    }.join()
                                }
                            } else {
                                setSendEffect(SendEffect.NavigateToFee)
                            }
                        }
                        is SendEvent.SwipeToPay -> onSwipeToPay(it.session)
                        SendEvent.StartInitialSubscriptionPayment -> onStartInitialSubscriptionPayment()
                        SendEvent.CancelInitialSubscriptionPayment -> onCancelInitialSubscriptionPayment()
                        is SendEvent.ConfirmAmountWarning -> onConfirmAmountWarning(it.warning)
                        SendEvent.DismissAmountWarning -> onDismissAmountWarning()
                        is SendEvent.EstimateMaxRoutingFee -> estimateMaxAmountRoutingFee(it)

                        SendEvent.PayConfirmed -> onConfirmPay()
                        SendEvent.ClearPayConfirmation -> _sendUiState.update { s -> s.copy(shouldConfirmPay = false) }
                        SendEvent.CancelPayConfirmation -> {
                            isSwipeUnchecked = true
                            sendsEarlierAgain = null
                        }
                        is SendEvent.OfEarlierPayment -> onEarlierPaymentEvent(it)
                        SendEvent.BackToAmount -> setSendEffect(SendEffect.PopBack(SendRoute.Amount))
                        SendEvent.NavToAddress -> setSendEffect(SendEffect.NavigateToAddress)
                        SendEvent.Contacts -> onContactsClick()
                    }
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }

    private fun onContactsClick() {
        cancelSendVisitScan()
        hasLeftSendRecipient = true
        setSendEffect(
            if (isPaykitEnabled.value) SendEffect.NavigateToContacts else SendEffect.NavigateToComingSoon,
        )
    }

    private val isMainScanner get() = currentSheet.value !is Sheet.Send

    private val activeHardwareWalletId: String?
        get() = (currentSheet.value as? Sheet.Send)?.hardwareWalletId

    /** A request still decoding must not route over the choice the user just made, or after Send closed. */
    private fun cancelSendVisitScan() {
        sendVisitScanJob?.cancel()
        sendVisitScanJob = null
    }

    /** The recipient screen is shown, at the start of a Send visit or on the way back to it, so it reads again. */
    fun onSendRecipientShown() {
        hasLeftSendRecipient = false
    }

    private fun onEnterManuallyClick() {
        cancelSendVisitScan()
        hasLeftSendRecipient = true
        clearActiveContactPaymentContext()
        resetAddressInput()
        setSendEffect(SendEffect.NavigateToAddress)
    }

    /** Amount is current again, so its Max quotes can reprice the amount once more. */
    fun onAmountShown() {
        acceptedAmountInvoice = null
        // Quotes Amount sent while Confirm opened, or for a limit that changed meanwhile, were dropped: it asks again
        // with the limit it shows now, even when its quote keys are unchanged after a quick Back
        _sendUiState.update { it.copy(maxQuoteRequest = it.maxQuoteRequest + 1) }
    }

    /** Back from the contact picker drops the contact payment it started, so it cannot reach QuickPay later. */
    fun onContactPickerBack() {
        clearActiveContactPaymentContext()
        cancelSendVisitScan()
    }

    /** Back from manual entry drops the request its Continue was preparing, so it cannot open Amount later. */
    fun onAddressBack() {
        cancelAddressValidation()
        cancelSendVisitScan()
    }

    /** A typed address can wait for the node, so leaving it must stop that wait and its late result. */
    fun cancelAddressValidation() {
        addressValidationJob?.cancel()
    }

    private fun resetAddressInput() {
        addressValidationJob?.cancel()
        _sendUiState.update { state ->
            state.copy(
                addressInput = "",
                isAddressInputValid = false,
            )
        }
    }

    private fun onAddressChange(value: String) {
        val valueWithoutSpaces = value.removeSpaces()

        // Update text immediately, reset validity until validation completes
        _sendUiState.update {
            it.copy(
                addressInput = valueWithoutSpaces,
                isAddressInputValid = false,
            )
        }

        // Cancel pending validation
        addressValidationJob?.cancel()

        // Skip validation for empty input
        if (valueWithoutSpaces.isEmpty()) return

        if (PubkyAuthRequest.isProtocolUrl(valueWithoutSpaces)) return

        if (PubkyPublicKeyFormat.normalized(valueWithoutSpaces) != null) {
            if (isPaykitEnabled.value) {
                _sendUiState.update { it.copy(isAddressInputValid = true) }
            }
            return
        }

        // Start debounced validation
        addressValidationJob = viewModelScope.launch {
            delay(ADDRESS_VALIDATION_DEBOUNCE_MS)
            validateAddressWithFeedback(valueWithoutSpaces)
        }
    }

    private suspend fun validateAddressWithFeedback(input: String) = withContext(bgDispatcher) {
        if (activeHardwareWalletId == null && rejectUsdtSelfSend(input)) return@withContext

        if (isUsdtPaymentInput(input)) {
            validateUsdtAddressWithFeedback(input)
            return@withContext
        }

        // Decoding would contact an LNURL service that a hardware wallet cannot pay.
        if (activeHardwareWalletId != null && isAddresslessWithoutInvoice(input)) {
            showHardwareOnchainOnlyValidationError()
            return@withContext
        }

        val scanResult = runSuspendCatching {
            val request = input.removeLightningSchemes()
            check(!isRefusedScan(request)) { "Refused request the decoder reads through its LNURL fallback" }
            coreService.decode(request)
        }

        if (scanResult.isFailure) {
            showAddressValidationError(
                titleRes = R.string.other__scan_err_decoding,
                descriptionRes = R.string.other__scan__error__generic,
                testTag = "InvalidAddressToast",
            )
            return@withContext
        }

        when (val decoded = scanResult.getOrNull()) {
            is Scanner.OnChain -> validateOnChainAddress(decoded.invoice)
            is Scanner.Lightning -> if (activeHardwareWalletId == null) {
                validateLightningInvoice(decoded.invoice)
            } else {
                showHardwareOnchainOnlyValidationError()
            }
            is Scanner.LnurlChannel, is Scanner.NodeId -> if (activeHardwareWalletId == null) {
                toastUnsupportedConnection()
            } else {
                showHardwareOnchainOnlyValidationError()
            }
            else -> if (activeHardwareWalletId == null) {
                _sendUiState.update { it.copy(isAddressInputValid = true) }
            } else {
                showHardwareOnchainOnlyValidationError()
            }
        }
    }

    private suspend fun validateLightningInvoice(invoice: LightningInvoice) {
        if (invoice.isExpired) {
            showAddressValidationError(
                titleRes = R.string.other__scan_err_decoding,
                descriptionRes = R.string.other__scan__error__expired,
                testTag = "ExpiredLightningToast",
            )
            return
        }

        if (invoice.isOwnInvoice()) {
            showAddressValidationError(
                titleRes = R.string.other__pay_self_invoice_title,
                descriptionRes = R.string.other__pay_self_invoice_description,
                testTag = "SelfPaymentToast",
            )
            return
        }

        if (invoice.amountSatoshis > 0uL) {
            // Manual entry opens before the node runs or its channels reconnect, so wait for them unless Spark covers
            // the amount. The published channels go stale once a peer drops, so a running node refreshes them first.
            val isRunning = lightningRepo.lightningState.value.nodeLifecycleState.isRunning()
            if (isRunning) lightningRepo.syncState()
            val channels = lightningRepo.lightningState.value.channels
            val isReconnecting = channels.isNotEmpty() && channels.none { it.isUsable }
            if (!isRunning || isReconnecting) {
                waitForUsableChannels(amountSats = invoice.amountSatoshis)
                lightningRepo.syncState()
            }
            if (!lightningRepo.canSend(invoice.amountSatoshis)) {
                val maxSendLightning = walletRepo.balanceState.value.maxSendLightningSats
                val shortfall = invoice.amountSatoshis.safe() - maxSendLightning.safe()
                showAddressValidationError(
                    titleRes = R.string.other__pay_insufficient_spending,
                    descriptionRes = R.string.other__pay_insufficient_spending_amount_description,
                    descriptionArgs = mapOf("amount" to formatMoneyValue(shortfall)),
                    testTag = "InsufficientSpendingToast",
                )
                return
            }
        }

        _sendUiState.update { it.copy(isAddressInputValid = true) }
    }

    private suspend fun validateOnChainAddress(invoice: OnChainInvoice) {
        val validatedAddress = runSuspendCatching { coreService.validateBitcoinAddress(invoice.address) }
            .getOrElse {
                showAddressValidationError(
                    titleRes = R.string.other__scan_err_decoding,
                    descriptionRes = R.string.wallet__error_invalid_bitcoin_address,
                    testTag = "InvalidAddressToast",
                )
                return
            }

        if (NetworkValidationHelper.isNetworkMismatch(validatedAddress.network.toNetwork(), Env.network)) {
            showAddressValidationError(
                titleRes = R.string.other__scan_err_decoding,
                descriptionRes = R.string.other__scan__error__generic,
                testTag = "InvalidAddressToast",
            )
            return
        }

        val hardwareWalletId = activeHardwareWalletId
        if (hardwareWalletId == null) {
            extractViableLightningInvoice(invoice.params)?.let { lnInvoice ->
                _sendUiState.update {
                    it.copy(
                        isAddressInputValid = true,
                        isUnified = true,
                        decodedInvoice = lnInvoice,
                        payMethod = SendMethod.LIGHTNING,
                    )
                }
                updateCanSwitchWallet()
                return
            }
        }

        // A hardware wallet's exact maximum composes a transaction, which syncs its wallet first: several seconds
        // per keystroke. Typing checks the cached balance instead. Continue composes the exact maximum before it
        // navigates for an amount, a payment request or a zero cached estimate; otherwise it follows on Amount.
        val selectedMaxSendOnchain = hardwareWalletId?.let {
            hardwareEstimatedAvailable(it, _sendUiState.value.speed)
        } ?: walletRepo.balanceState.value.onchainAmountCapSats
        var maxSendOnchain = maxSendOnchainWithRetainedRetry(
            maximumAvailableOnchainSats(selectedMaxSendOnchain, hardwareWalletId),
            hardwareWalletId,
            invoice.address,
            invoice.amountSatoshis,
        )

        // The estimate holds back a worst-case fee, so a small balance or a near-max amount checks the exact
        // maximum before it is refused.
        if (hardwareWalletId != null && (maxSendOnchain == 0uL || invoice.amountSatoshis > maxSendOnchain)) {
            maxSendOnchain = maximumAvailableOnchainSats(
                hardwareMaxSpendable(hardwareWalletId, invoice.address, _sendUiState.value.speed),
                hardwareWalletId,
            )
        }

        // Savings not synced in this run can predate a deposit, and ones that catch up can spend nothing yet: Continue
        // checks them after the sync.
        val isCachedSavings = hardwareWalletId == null &&
            (walletRepo.savingsSyncedAt.value == null || onchainReadiness.state.value.isCatchingUp)
        if (maxSendOnchain == 0uL) {
            if (hardwareWalletId == null && hasOwnLightningInvoice(invoice.params)) {
                showAddressValidationError(
                    titleRes = R.string.other__pay_self_invoice_title,
                    descriptionRes = R.string.other__pay_self_invoice_description,
                    testTag = "SelfPaymentToast",
                )
                return
            }
        }
        if (maxSendOnchain == 0uL && !isCachedSavings) {
            showAddressValidationError(
                titleRes = R.string.other__pay_insufficient_savings,
                descriptionRes = R.string.other__pay_insufficient_savings_description,
                testTag = "InsufficientSavingsToast",
                wait = savingsWait(hardwareWalletId),
            )
            return
        }

        if (invoice.amountSatoshis > 0uL && invoice.amountSatoshis > maxSendOnchain && !isCachedSavings) {
            val shortfall = invoice.amountSatoshis - maxSendOnchain
            showAddressValidationError(
                titleRes = R.string.other__pay_insufficient_savings,
                descriptionRes = R.string.other__pay_insufficient_savings_amount_description,
                descriptionArgs = mapOf("amount" to formatMoneyValue(shortfall)),
                testTag = "InsufficientSavingsToast",
                wait = savingsWait(hardwareWalletId),
            )
            return
        }

        _sendUiState.update { it.copy(isAddressInputValid = true) }
    }

    private fun validateUsdtAddressWithFeedback(input: String) {
        val request = if (Env.isUsdtEnabled) parseUsdtPaymentRequest(input).getOrNull() else null
        when {
            activeHardwareWalletId != null -> showHardwareOnchainOnlyValidationError()
            request == null -> showAddressValidationError(
                titleRes = R.string.other__scan_err_decoding,
                descriptionRes = R.string.other__scan__error__generic,
                testTag = "InvalidAddressToast",
            )
            !rejectUsdtSelfSend(request.recipient) -> _sendUiState.update { it.copy(isAddressInputValid = true) }
        }
    }

    private fun rejectUsdtSelfSend(address: String): Boolean {
        val ownAddress = usdtRepo.state.value.address
        if (!Env.isUsdtEnabled || ownAddress.isBlank() || !address.equals(ownAddress, ignoreCase = true)) return false
        showAddressValidationError(
            titleRes = R.string.common__error,
            descriptionRes = R.string.usdt__error_self_send,
            testTag = "SelfPaymentToast",
        )
        return true
    }

    private fun showHardwareOnchainOnlyValidationError() {
        showAddressValidationError(
            titleRes = R.string.hardware__send_onchain_only_title,
            descriptionRes = hardwareOnchainOnlyTextRes(),
            testTag = "HardwareOnchainOnlyToast",
        )
    }

    private fun hardwareOnchainOnlyTextRes(): Int {
        val vendor = hwWalletRepo.wallets.value.find { it.id == activeHardwareWalletId }?.vendor
        return when (vendor) {
            HwWalletVendor.BLOCKSTREAM -> R.string.hardware__send_onchain_only_text_jade
            else -> R.string.hardware__send_onchain_only_text
        }
    }

    /**
     * [replaysOpenQuickPay] is whether the invoice only replays a payment QuickPay still tracks, which needs neither
     * the node nor its channels. It is asked first, since a payment in flight can outlast its invoice.
     */
    private suspend fun extractViableLightningInvoice(
        params: Map<String, String>?,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        replaysOpenQuickPay: suspend (LightningInvoice) -> Boolean = { false },
    ): LightningInvoice? =
        decodeLightningParam(params).also { requireCurrentPaymentPreparation(walletGeneration) }
            ?.takeIf { lnInv ->
                val isReplay = replaysOpenQuickPay(lnInv)
                requireCurrentPaymentPreparation(walletGeneration)
                if (isReplay) return@takeIf true
                if (lnInv.isExpired) {
                    Logger.debug(
                        "Lightning invoice expired in unified URI, defaulting to onchain-only",
                        context = TAG
                    )
                    return@takeIf false
                }
                val isOwnInvoice = lnInv.isOwnInvoice()
                requireCurrentPaymentPreparation(walletGeneration)
                if (isOwnInvoice) {
                    Logger.debug(
                        "Skipped own lightning invoice in unified URI, defaulting to onchain",
                        context = TAG,
                    )
                    return@takeIf false
                }
                waitForUsableChannels(walletGeneration, lnInv.amountSatoshis.coerceAtLeast(1u))
                val canSend = lightningRepo.canSend(lnInv.amountSatoshis.coerceAtLeast(1u))
                if (!canSend) {
                    val nodeState = lightningRepo.lightningState.value.nodeLifecycleState
                    if (nodeState is NodeLifecycleState.Stopped && !savingsCover(lnInv.amountSatoshis)) {
                        Logger.debug(
                            "Node stopped, optimistically including LN invoice in unified QR",
                            context = TAG,
                        )
                        return@takeIf true
                    }
                    Logger.debug(
                        "Cannot pay unified invoice using LN, defaulting to onchain-only",
                        context = TAG,
                    )
                }
                return@takeIf canSend
            }

    private fun savingsCover(amountSats: ULong): Boolean =
        walletRepo.balanceState.value.onchainAmountCapSats >= amountSats.coerceAtLeast(1u)

    /**
     * Whether this wallet created the invoice: the node is its payee, or it pays the wallet's Spark balance, which
     * the phone and a paired watch share. On a cold start the node id is known only once the node runs, so that wait
     * is shown.
     */
    private suspend fun LightningInvoice.isOwnInvoice(): Boolean = isPayee(
        lightningRepo.getLastKnownNodeId() ?: showingNodeWait { lightningRepo.awaitNodeId() }
    ) || isOwnSparkInvoice()

    private suspend fun LightningInvoice.isOwnSparkInvoice(): Boolean =
        lightningRepo.isOwnSparkInvoice(bolt11, paymentHash.toHex())

    private suspend fun LightningInvoice.hasOpenQuickPay(): Boolean =
        paymentHash.toHex().let { it.isNotBlank() && quickPayRepo.hasOpen(it) }

    private fun LightningInvoice.isPayee(nodeId: String?): Boolean {
        val payee = payeeNodeId?.toHex() ?: return false
        return nodeId != null && payee.equals(nodeId, ignoreCase = true)
    }

    private suspend fun hasOwnLightningInvoice(
        params: Map<String, String>?,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
    ): Boolean = decodeLightningParam(params).also { requireCurrentPaymentPreparation(walletGeneration) }
        ?.let { it.isPayee(lightningRepo.getLastKnownNodeId()) || it.isOwnSparkInvoice() } == true

    private suspend fun decodeLightningParam(params: Map<String, String>?): LightningInvoice? =
        params?.get("lightning")?.let { bolt11 ->
            runSuspendCatching { coreService.decode(bolt11) }.getOrNull()
                ?.let { it as? Scanner.Lightning }
                ?.invoice
        }

    private fun showAddressValidationError(
        @StringRes titleRes: Int,
        @StringRes descriptionRes: Int,
        descriptionArgs: Map<String, String> = emptyMap(),
        testTag: String? = null,
        wait: OnchainWait? = null,
    ) {
        _sendUiState.update { it.copy(isAddressInputValid = false) }
        var description = context.getString(descriptionRes)
        descriptionArgs.forEach { (key, value) ->
            description = description.replace("{$key}", value)
        }
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(
                if (wait?.isReason == true) sendErrorTitle(wait) else titleRes
            ),
            description = context.refusalText(description, wait),
            testTag = testTag,
        )
    }

    /** What a refused payment from savings waits for. A hardware wallet does not wait for the savings. */
    private fun savingsWait(hardwareWalletId: String?, error: Throwable? = null): OnchainWait? =
        if (hardwareWalletId == null) onchainReadiness.waitForUser(error) else null

    /** Savings that catch up are no error. */
    private fun sendErrorTitle(wait: OnchainWait?) =
        if (wait == OnchainWait.CATCHING_UP) R.string.wallet__savings__title else R.string.wallet__error_sending_title

    /** [text] for a refused boost, with what the user has to know of savings that are not ready. */
    fun savingsRefusalText(text: String): String = context.refusalText(text, savingsWait(hardwareWalletId = null))

    /** Tells why nothing can be moved out of savings now. False when they are ready, so that they are really empty. */
    fun tellSavingsWait(): Boolean {
        val wait = savingsWait(hardwareWalletId = null)?.takeIf { it.isReason } ?: return false
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(sendErrorTitle(wait)),
            description = context.refusalText("", wait),
            testTag = "SavingsWaitToast",
        )
        return true
    }

    private suspend fun toastInsufficientSavings(hardwareWalletId: String?, shortfall: ULong? = null) {
        val wait = savingsWait(hardwareWalletId)
        val text = if (shortfall == null) {
            context.getString(R.string.other__pay_insufficient_savings_description)
        } else {
            context.getString(R.string.other__pay_insufficient_savings_amount_description)
                .replace("{amount}", formatMoneyValue(shortfall))
        }
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(
                if (wait?.isReason == true) {
                    sendErrorTitle(wait)
                } else {
                    R.string.other__pay_insufficient_savings
                }
            ),
            description = context.refusalText(text, wait),
            testTag = "InsufficientSavingsToast",
        )
    }

    /** Tells once per start of the app that the savings could not be opened, after a few more tries. */
    private suspend fun tellSavingsUnavailable() {
        var unavailable: OnchainWalletPhase.Unavailable? = null
        while (unavailable == null) {
            onchainReadiness.state.first { it.phase is OnchainWalletPhase.Unavailable }
            delay(SAVINGS_UNAVAILABLE_DELAY)
            unavailable = onchainReadiness.state.value.phase as? OnchainWalletPhase.Unavailable
        }
        toast(
            type = Toast.ToastType.WARNING,
            title = context.getString(R.string.wallet__savings__title),
            description = context.refusalText("", unavailable.wait),
            testTag = "SavingsUnavailableToast",
        )
    }

    private fun launchScan(
        source: ScanSource,
        data: String,
        startDelay: Duration = Duration.ZERO,
        routePubkyKeys: Boolean = false,
        contactPaymentContext: ContactPaymentContext? = null,
        preserveUntilComplete: Boolean = false,
        allowPubkyAuth: Boolean = isMainScanner,
        suppressQuickPay: Boolean = false,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        receiptAdmission: Deferred<Boolean>? = null,
    ): Job? {
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return null
        if (contactPaymentContext == null &&
            isUsdtPaymentInput(data.trim()) && hasActiveUsdtSend()
        ) {
            return null
        }
        val admission = receiptAdmission ?: viewModelScope.async(start = CoroutineStart.LAZY) {
            isWalletReadyForSend(walletGeneration)
        }
        val previousPreparation = paymentRequestPreparation.value?.takeUnless {
            it.request.id == contactPaymentContext?.incomingPaymentRequest?.id
        }
        val deferrable = DeferredScan(
            source = source,
            data = data,
            startDelay = startDelay,
            routePubkyKeys = routePubkyKeys,
            contactPaymentContext = contactPaymentContext,
            allowPubkyAuth = allowPubkyAuth,
            suppressQuickPay = suppressQuickPay,
            walletGeneration = walletGeneration,
            admission = admission,
        )
        if (receiptAdmission == null) {
            admission.invokeOnCompletion {
                viewModelScope.launch {
                    if (admission.isCancelled || !admission.await()) {
                        synchronized(deferredScanLock) {
                            if (deferredScan?.admission === admission) deferredScan = null
                            if (scanAfterPubkyAuth?.admission === admission) scanAfterPubkyAuth = null
                        }
                        flushDeferredScan()
                    }
                }
            }
        }
        if (!_isAuthenticated.value) {
            enqueueDeferredScan(deferrable)
            admission.start()
            return null
        }

        val normalized = data.removeLightningSchemes()
        val scheduled = scheduledScan
        val scanId = scanLogId(data, contactPaymentContext ?: scheduled?.contactPaymentContext)
        val isSameActiveScan = walletGeneration == scheduled?.walletGeneration &&
            normalized == scheduled?.normalizedInput &&
            scheduled.job.isActive &&
            (scheduled.contactPaymentContext == contactPaymentContext || contactPaymentContext == null)
        if (isSameActiveScan) {
            Logger.info("Skipping duplicate scan from '${source.label}': '$scanId'", context = TAG)
            if (receiptAdmission == null) admission.cancel()
            return null
        }

        if (scheduled?.job?.isActive == true && scheduled.mustComplete && _savingsWait.value == SavingsWait.NONE) {
            enqueueDeferredScan(deferrable)
            admission.start()
            return null
        }

        if (isPubkyAuthSheetShownOrPending() && !deferrable.isPubkyAuth) {
            enqueueDeferredScan(deferrable)
            admission.start()
            return null
        }

        val previousJob = scheduled?.job
        val lockAtStart = lockGeneration
        val nextJob = viewModelScope.launch(isRunningScan.asContextElement(true), start = CoroutineStart.LAZY) {
            if (!admission.await() || !canPrepareSend(walletGeneration)) return@launch
            clearPaymentRequestPreparation(previousPreparation)
            scanMutex.withLock {
                try {
                    if (!canPrepareSend(walletGeneration)) return@withLock
                    if (!awaitPubkyDeeplinkInitialization(source, data, allowPubkyAuth)) return@withLock
                    if (!canPrepareSend(walletGeneration)) return@withLock
                    if (deferLockedScan(deferrable)) return@withLock
                    prepareContactPaymentContextForScan(normalized, allowPubkyAuth, contactPaymentContext)
                    if (startDelay > Duration.ZERO) delay(startDelay)
                    scanLockGeneration = lockAtStart
                    handleScan(
                        data,
                        routePubkyKeys,
                        contactPaymentContext,
                        allowPubkyAuth,
                        suppressQuickPay,
                        walletGeneration
                    )
                } finally {
                    scanLockGeneration = null
                    hidePubkyAuthWaitToast()
                }
            }
        }
        val nextScheduledScan = ScheduledScan(
            job = nextJob,
            normalizedInput = normalized,
            contactPaymentContext = contactPaymentContext,
            mustComplete = preserveUntilComplete,
            walletGeneration = walletGeneration,
        )

        scheduledScan = nextScheduledScan
        nextJob.invokeOnCompletion {
            admission.cancel()
            if (scheduledScan === nextScheduledScan) {
                scheduledScan = null
                // The sheet stays for a scan that replaced this one
                endSavingsWaitSheet()
            }
            if (nextJob.isCancelled) return@invokeOnCompletion clearCancelledContactContext(contactPaymentContext)
            viewModelScope.launch {
                flushDeferredScan()
                retryUsdtIntro()
            }
        }

        Logger.debug("Starting scan from '${source.label}': '$scanId'", context = TAG)
        nextJob.start()
        previousJob?.let {
            Logger.info("Cancelling prior scan for new '${source.label}': '$scanId'", context = TAG)
            it.cancel()
        }
        return nextJob
    }

    private fun hasActiveUsdtSend(): Boolean = usdtRepo.isSendPresented ||
        (
            currentSheet.value is Sheet.Send && _sendUiState.value.usdtRecipient != null &&
                hasActiveContactPaymentContext()
            )

    private suspend fun awaitPubkyDeeplinkInitialization(
        source: ScanSource,
        data: String,
        allowPubkyAuth: Boolean,
    ): Boolean {
        if (source != ScanSource.DEEPLINK) return true
        val uri = data.toUri()
        val isContactLink = PubkyContactLink.matches(uri)
        if (isContactLink) {
            if (PubkyContactLink.publicKey(uri) == null) return true
        } else if (!allowPubkyAuth || !PubkyAuthRequest.isProtocolUrl(data)) {
            return true
        }

        if (!PubkyAuthRequest.isSignupUrl(data) || PubkyAuthRequest.isGrantSignupUrl(data)) {
            if (!isContactLink) showPubkyAuthWaitToastIfRestoring()
            val timeout = if (isContactLink) PubkyService.AUTHORIZATION_TIMEOUT else PUBKY_AUTH_DEEPLINK_TIMEOUT
            val isInitializationReady = withTimeoutOrNull(timeout) {
                pubkyRepo.awaitInitialization()
                if (!isContactLink && !awaitPubkyAuthIdentity()) return@withTimeoutOrNull false
                awaitContactDataForDeeplink(isContactLink)
            } ?: false
            if (!isInitializationReady) {
                Logger.warn("Failed to initialize Pubky deeplink", context = TAG)
                if (!isContactLink) {
                    hidePubkyAuthWaitToast()
                    showPubkyIdentityUnavailableToast()
                    return false
                }
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(
                        if (isContactLink) R.string.other__scan_err_decoding else R.string.profile__auth_error_title,
                    ),
                    description = context.getString(
                        if (isContactLink) {
                            R.string.other__scan__error__generic
                        } else {
                            R.string.profile__auth_error_timeout
                        },
                    ),
                )
                return false
            }
        }
        return isPaykitUiEnabledFromSettings() && walletRepo.walletExists()
    }

    private suspend fun awaitPubkyAuthIdentity(): Boolean {
        while (true) {
            when (pubkyRepo.awaitIdentityReady()) {
                PubkyIdentityReadiness.RecoveryRequired -> return false
                PubkyIdentityReadiness.Ready, PubkyIdentityReadiness.Missing -> return true
                PubkyIdentityReadiness.Unavailable -> {
                    if (pubkyRepo.requiresProfileRecovery()) return false
                    if (isOnline.value == ConnectivityState.CONNECTED && pubkyRepo.localIdentityPublicKey() != null) {
                        return !pubkyRepo.requiresProfileRecovery()
                    }
                    delay(PUBKY_AUTH_DEEPLINK_RETRY_INTERVAL)
                    // A pending local cleanup must end this wait even while connectivity stays offline.
                    combine(isOnline, pubkyRepo.profileRecoveryPending) { online, pending ->
                        online == ConnectivityState.CONNECTED || pending == true
                    }.first { it }
                }
            }
        }
    }

    private suspend fun showPubkyAuthWaitToastIfRestoring() {
        if (pubkyRepo.requiresProfileRecovery()) return
        if (pubkyRepo.publicKey.value != null) return
        if (!isPaykitUiEnabledFromSettings() || !walletRepo.walletExists()) return
        if (!runSuspendCatching { pubkyRepo.hasIdentity() }.getOrDefault(false)) return
        val waitToast = Toast(
            type = Toast.ToastType.INFO,
            title = context.getString(R.string.pubky_auth__loading_identity),
            description = context.getString(R.string.pubky_auth__loading_identity_desc),
            autoHide = false,
            testTag = PUBKY_AUTH_WAIT_TOAST_TAG,
            isLoading = true,
        )
        pubkyAuthWaitToast = waitToast
        toastManager.enqueue(waitToast)
    }

    private fun hidePubkyAuthWaitToast() {
        val waitToast = pubkyAuthWaitToast ?: return
        pubkyAuthWaitToast = null
        toastManager.dismiss(waitToast)
    }

    private suspend fun awaitContactDataForDeeplink(isContactLink: Boolean): Boolean {
        if (!isContactLink || pubkyRepo.publicKey.value == null) return true
        return pubkyRepo.refreshContacts()
    }

    private suspend fun isPaykitUiEnabledFromSettings() =
        PaykitFeatureFlags.isUiEnabled(settingsStore.isPaykitEnabled.first())

    private fun deferLockedScan(scan: DeferredScan): Boolean {
        if (_isAuthenticated.value) return false

        synchronized(deferredScanLock) {
            if (deferredScan == null || (scan.isPubkyAuth && deferredScan?.isPubkyAuth == false)) {
                enqueueDeferredScan(scan)
            } else {
                Logger.info(
                    "Skipping '${scan.source.label}' scan because another deferred scan is queued: " +
                        "'${scanLogId(scan.data)}'",
                    context = TAG,
                )
            }
        }
        return true
    }

    private fun scanLogId(data: String, contactPaymentContext: ContactPaymentContext? = null): String {
        if (contactPaymentContext?.incomingPaymentRequest != null) return "incoming payment request target"
        val scanLogInput = data.removeLightningSchemes().sanitizedQrLogValue()
        return if (scanLogInput.length > SCAN_LOG_ID_MAX_LENGTH) {
            "${scanLogInput.take(SCAN_LOG_ID_AFFIX_LENGTH)}…${scanLogInput.takeLast(SCAN_LOG_ID_AFFIX_LENGTH)}"
        } else {
            scanLogInput
        }
    }

    private fun enqueueDeferredScan(scan: DeferredScan) {
        val scanId = scanLogId(scan.data, scan.contactPaymentContext)
        val normalized = scan.data.removeLightningSchemes()
        synchronized(deferredScanLock) {
            val queued = deferredScan
            if (queued?.walletGeneration == scan.walletGeneration &&
                queued?.data?.removeLightningSchemes() == normalized
            ) {
                val merged = queued.mergeDuplicate(scan, scanId)
                deferredScan = merged
                if (merged.admission !== queued.admission) queued.admission.cancel()
                if (merged.admission !== scan.admission) scan.admission.cancel()
                return
            }
            if (!scan.isPubkyAuth && (queued?.isPubkyAuth == true || scanAfterPubkyAuth != null)) {
                val followUp = scanAfterPubkyAuth
                if (followUp?.walletGeneration == scan.walletGeneration &&
                    followUp?.data?.removeLightningSchemes() == normalized
                ) {
                    val merged = followUp.mergeDuplicate(scan, scanId)
                    scanAfterPubkyAuth = merged
                    if (merged.admission !== followUp.admission) followUp.admission.cancel()
                    if (merged.admission !== scan.admission) scan.admission.cancel()
                    return
                }
                scanAfterPubkyAuth = scan
                followUp?.admission?.cancel()
                Logger.info("Queuing '${scan.source.label}' scan after a sign-in link: '$scanId'", context = TAG)
                return
            }
            if (queued != null && scan.isPubkyAuth && !queued.isPubkyAuth) {
                scanAfterPubkyAuth = queued
                deferredScan = scan
                Logger.info("Queuing '${scan.source.label}' sign-in link first: '$scanId'", context = TAG)
                return
            }
            if (queued != null) {
                Logger.warn(
                    "Replacing deferred scan from '${queued.source.label}': " +
                        "'${scanLogId(queued.data, queued.contactPaymentContext)}'",
                    context = TAG,
                )
            }
            deferredScan = scan
            queued?.admission?.cancel()
        }
        Logger.info("Queuing '${scan.source.label}' scan for deferred handling: '$scanId'", context = TAG)
    }

    private fun DeferredScan.mergeDuplicate(scan: DeferredScan, scanId: String): DeferredScan {
        val suppressQuickPay = scan.suppressQuickPay || this.suppressQuickPay
        if (scan.contactPaymentContext != null) return scan.copy(suppressQuickPay = suppressQuickPay)
        Logger.info("Skipping duplicate queued scan from '${scan.source.label}': '$scanId'", context = TAG)
        return copy(suppressQuickPay = suppressQuickPay)
    }

    private fun hasDeferredScan() = synchronized(deferredScanLock) {
        deferredScan != null || scanAfterPubkyAuth != null
    }

    private fun isScanPendingOrActive(): Boolean {
        if (scheduledScan?.job?.isActive == true) return true
        return hasDeferredScan()
    }

    private fun isPaymentRequestPresentationBlocked(preparation: PaymentRequestPreparation? = null) =
        isPaymentRequestIdentityActivating || isPaymentRequestPollingStopped.value || isPaymentRequestOverlayVisible ||
            !_isAuthenticated.value ||
            (currentSheet.value != null && currentSheet.value !== preparation?.sheet) ||
            sheetTransitionJob?.isActive == true ||
            paymentRequestSheetTransitionJob?.isActive == true ||
            hasActiveContactPaymentContext() ||
            isScanPendingOrActive()

    private fun flushDeferredScan() {
        if (!_isAuthenticated.value) return
        if (scheduledScan?.job?.isActive == true) return
        if (sheetTransitionJob?.isActive == true) return
        if (_currentSheet.value != null) return

        val pending = synchronized(deferredScanLock) {
            deferredScan?.also { deferredScan = null } ?: scanAfterPubkyAuth.also { scanAfterPubkyAuth = null }
        } ?: run {
            viewModelScope.launch { presentNextIncomingPaykitPaymentRequest() }
            return
        }

        launchScan(
            source = pending.source,
            data = pending.data,
            startDelay = pending.startDelay,
            routePubkyKeys = pending.routePubkyKeys,
            contactPaymentContext = pending.contactPaymentContext,
            preserveUntilComplete = true,
            allowPubkyAuth = pending.allowPubkyAuth,
            suppressQuickPay = pending.suppressQuickPay,
            walletGeneration = pending.walletGeneration,
            receiptAdmission = pending.admission,
        )
    }

    private fun onAddressContinue(event: SendEvent.AddressContinue) {
        val (data, suppressQuickPay, isNearbyRead) = event
        if (event.isRecipientRead && hasLeftSendRecipient) {
            Logger.info("Ignoring read from the recipient screen the user left", context = TAG)
            return
        }
        // Bluetooth reads suppress QuickPay; NFC reads come from a tap, like a QR scan or a paste.
        val isPassiveRead = isNearbyRead && suppressQuickPay
        // A Bluetooth read never replaces a request still preparing: one the user chose, or the strongest receiver
        // the scanner read first. A QR, paste or NFC request still replaces a Bluetooth one.
        if (isPassiveRead && scheduledScan?.job?.isActive == true) {
            Logger.info("Ignoring nearby read while another request is preparing", context = TAG)
            return
        }
        clearActiveContactPaymentContext()
        val job = launchScan(
            source = ScanSource.ADDRESS_CONTINUE,
            data = data,
            routePubkyKeys = true,
            suppressQuickPay = suppressQuickPay,
        )
        // A read can still be decoding when the user moves on, so Enter Manually must be able to drop it.
        // Cancelling it never stops a payment: the job sends none. After it routes to the confirmation it only
        // estimates fees, which stop with it for a request the user left.
        // A duplicate read returns no job; keep the handle of the scan still running.
        job?.let { sendVisitScanJob = it }
    }

    fun onUsdtAmountChange(value: String) {
        if (activeIncomingPaymentRequest() != null) return
        _sendUiState.update { it.copy(paykitAmount = value, isAmountInputValid = validUsdtAmount(value)) }
    }

    suspend fun refreshPaykitRequestAmount() {
        val original = activeIncomingPaymentRequest() ?: return
        val request = paykitPaymentRequestRepo.pendingRequests.value.firstOrNull { it.id == original.id } ?: original
        if (request != original) {
            synchronized(contactPaymentContextLock) {
                activeContactPaymentContext?.takeIf { it.incomingPaymentRequest?.id == original.id }?.let {
                    activeContactPaymentContext = it.copy(incomingPaymentRequest = request)
                }
            }
        }
        val target = if (_sendUiState.value.paykitUsesUsdt) PaykitAsset.USDT else PaykitAsset.BTC
        val converted = runCatching {
            request.payment(_sendUiState.value.paykitMethod(), Clock.System.now())
                .takeIf { it.isValid(Clock.System.now()) }?.amount
        }.getOrNull()
        _sendUiState.update { state ->
            val sats = if (target == PaykitAsset.BTC) converted?.atomic ?: 0u else state.amount
            val tokenAmount = if (target == PaykitAsset.USDT) converted?.inputValue.orEmpty() else state.paykitAmount
            state.copy(
                paykitRateUnavailable = converted == null,
                amount = sats,
                paykitAmount = tokenAmount,
                isAmountInputValid = converted != null && if (state.paykitUsesUsdt) {
                    validUsdtAmount(tokenAmount)
                } else {
                    validateAmount(sats)
                }
            )
        }
    }

    private fun validUsdtAmount(value: String): Boolean = runCatching {
        PaykitAmount.parseInput(PaykitAsset.USDT, value).atomic <= (usdtRepo.state.value.balance ?: 0u)
    }.getOrDefault(false)

    suspend fun sendPaykitUsdt(quote: UsdtQuote) {
        val current = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
            ?.takeUnless { isSubmittingPaymentRequest || isSoftwarePaymentSubmissionActive }
            ?: throw PaykitPaymentRequestError.RequestUnavailable
        isSubmittingPaymentRequest = true
        isSoftwarePaymentSubmissionActive = true
        val finishSubmission = beginPaymentSubmission()
        val reviewedAmount = paykitReviewedAmount
        val paymentTerms = paykitPaymentTerms
        val session = sendSession
        var isHandedOver = false
        try {
            notePaidAnyway(session)
            paykitUsdtPayments.prepare(current, quote, reviewedAmount, paymentTerms).getOrThrow()
            if (synchronized(contactPaymentContextLock) { activeContactPaymentContext } != current ||
                !prepareContactPayment(current) ||
                synchronized(contactPaymentContextLock) { activeContactPaymentContext } != current
            ) {
                throw PaykitPaymentRequestError.RequestUnavailable
            }
            paykitUsdtPayments.send(
                quote,
                submissionDeadline = current.incomingPaymentRequest?.submissionDeadline(paymentTerms),
            ) {
                authorizeUsdtExecution(current, reviewedAmount, paymentTerms)
                isHandedOver = true
            }.getOrThrow()
            isHandedOver = true
        } finally {
            if (!isHandedOver) takeBackPaidAnyway(session)
            finishSubmission()
            isSubmittingPaymentRequest = false
            isSoftwarePaymentSubmissionActive = false
        }
    }

    private suspend fun authorizeUsdtExecution(
        current: ContactPaymentContext,
        reviewedAmount: PaykitAmount?,
        paymentTerms: PaykitRequestPayment?,
    ) {
        current.incomingPaymentRequest?.let { paykitPaymentRequestRepo.ensurePaymentAllowed(it).getOrThrow() }
        if (synchronized(contactPaymentContextLock) { activeContactPaymentContext } != current ||
            paykitReviewedAmount != reviewedAmount || paykitPaymentTerms != paymentTerms
        ) {
            throw PaykitPaymentRequestError.RequestUnavailable
        }
        current.incomingPaymentRequest?.let { request ->
            val now = Clock.System.now()
            val terms = request.payment(MethodId.UsdtArbitrum, now, paymentTerms?.quoteId)
            if (terms != paymentTerms || !terms.isValid(now) || terms.amount != reviewedAmount) {
                throw PaykitPaymentRequestError.RequestUnavailable
            }
        }
    }

    suspend fun reconcilePaykitUsdt() {
        if (!Env.isUsdtEnabled || (!isUsdtEnabled.value && !usdtRepo.hasStoredWallet())) return
        val previousReceipts = paykitUsdtPayments.receipts.value
        paykitUsdtPayments.reconcile().onSuccess {
            if (previousReceipts != paykitUsdtPayments.receipts.value) {
                paykitPaymentRequestRepo.refreshAfterStateChange(PaykitPaymentRequestRefreshMode.STORED)
            }
        }.onFailure {
            Logger.warn("Failed to reconcile Paykit USDT payments", it, context = TAG)
        }
    }

    private fun needsUsdtEnable(hasUsdt: Boolean, resumesPayment: Boolean, usdtOnly: Boolean) =
        hasUsdt && !isUsdtEnabled.value && !resumesPayment && usdtOnly

    private fun enableUsdtForContactPayment(
        payment: ContactPaymentContext,
        fromMainScanner: Boolean,
        walletGeneration: Long?,
    ) {
        requestUsdtEnable(onCancel = { cancelUsdtContactPayment(payment) }) {
            if (canPrepareSend(walletGeneration) &&
                synchronized(contactPaymentContextLock) { activeContactPaymentContext } == payment
            ) {
                openPaykitEndpoints(payment, fromMainScanner, walletGeneration)
            }
        }
    }

    private fun cancelUsdtContactPayment(payment: ContactPaymentContext) {
        if (synchronized(contactPaymentContextLock) { activeContactPaymentContext } != payment) return
        clearActiveContactPaymentContext(retryIncomingRequest = false)
        _sendUiState.update { it.copy(isLoading = false) }
        _currentSheet.update { sheet ->
            val review = (sheet as? Sheet.Subscription)?.route as? SubscriptionRoute.Review
            val request = payment.incomingPaymentRequest
            if (payment.isInitialSubscriptionPayment && request != null &&
                review?.id == PaykitSubscriptionId(request.paymentRequestId, request.counterparty)
            ) {
                null
            } else {
                sheet
            }
        }
    }

    private suspend fun openPaykitEndpoints(
        payment: ContactPaymentContext,
        fromMainScanner: Boolean,
        walletGeneration: Long?,
    ) {
        requireCurrentPaymentPreparation(walletGeneration)
        val bitcoinEndpoints = payment.endpoints.filter { it.methodId != MethodId.UsdtArbitrum }
        val decoded = bitcoinEndpoints.map {
            coreService.decode(it.paymentRequest).also { requireCurrentPaymentPreparation(walletGeneration) }
        }
        val onchainEndpoint = bitcoinEndpoints.zip(decoded).lastOrNull { it.second is Scanner.OnChain }
        val address = (onchainEndpoint?.second as? Scanner.OnChain)?.invoice?.address.orEmpty()
        val invoice = decoded.filterIsInstance<Scanner.Lightning>().lastOrNull()?.invoice
        val lnurl = decoded.filterIsInstance<Scanner.LnurlPay>().lastOrNull()?.let { LnurlParams.LnurlPay(it.data) }
        val usdtEndpoint = payment.endpoints.firstOrNull { it.methodId == MethodId.UsdtArbitrum }
        val resumesUsdtPayment = payment.incomingPaymentRequest?.let { paykitUsdtPayments.hasBinding(it.id) } == true
        if (needsUsdtEnable(usdtEndpoint != null, resumesUsdtPayment, decoded.isEmpty())) {
            enableUsdtForContactPayment(payment, fromMainScanner, walletGeneration)
            return
        }
        val recipient = usdtEndpoint?.value?.takeIf { isUsdtEnabled.value || resumesUsdtPayment }
        val hasBitcoinEndpoint = address.isNotEmpty() || invoice != null || lnurl != null
        val canUseLightning = canFundPaykitLightning(invoice, lnurl)
        requireCurrentPaymentPreparation(walletGeneration)
        val canUseOnchain = address.isNotEmpty() &&
            walletRepo.balanceState.value.onchainAmountCapSats > Defaults.dustLimit.toULong()
        val useUsdt = recipient != null && prefersUsdt(payment, hasBitcoinEndpoint, canUseLightning || canUseOnchain)
        // The Spark leg stays offered beside USDT, so switching such a contact to Spending can still route through it.
        val offersSparkLeg = offersSparkLeg(payment, address)
        paykitRouteDecided = false
        val route = PaykitRouteUi(
            endpoints = payment.endpoints.filter { it.methodId != MethodId.UsdtArbitrum }
                .map { PaykitEndpoint(methodId = it.methodId.rawValue, value = it.value) }
                .toImmutableList(),
            offersSparkLeg = offersSparkLeg,
            invoice = invoice,
            lnurl = lnurl,
        ).takeIf { it.endpoints.isNotEmpty() }
        // Without a Spark leg, a Pubky Swaps provider can pay it from Spending: the router weighs swaps after service
        // legs.
        val swapRoute = if (offersSparkLeg) {
            null
        } else {
            paykitSwapRoute(
                payment = payment,
                methodId = onchainEndpoint?.first?.methodId,
                address = address,
                canPayDirectly = canUseLightning || canUseOnchain || useUsdt,
            )
        }
        val payMethod = if (swapRoute != null || offersSparkLeg && !canUseOnchain) {
            SendMethod.LIGHTNING
        } else {
            paykitBitcoinMethod(canUseLightning, address, invoice, lnurl)
        }
        _sendUiState.update {
            it.copy(
                address = address, addressInput = address, isAddressInputValid = address.isNotEmpty(),
                decodedInvoice = invoice, lnurl = lnurl, paykitUsesUsdt = useUsdt, usdtRecipient = recipient,
                amount = invoice?.amountSatoshis?.takeIf { payMethod == SendMethod.LIGHTNING } ?: 0u,
                paykitAmount = "",
                payMethod = payMethod,
                paykitRoute = route,
                paykitSwapRoute = swapRoute,
            )
        }
        if (usdtRepo.shouldRefresh(isUsdtEnabled.value)) usdtRepo.refresh(history = false)
        requireCurrentPaymentPreparation(walletGeneration)
        _sendUiState.update {
            it.copy(
                isAmountInputValid = if (it.paykitUsesUsdt) {
                    validUsdtAmount(
                        it.paykitAmount
                    )
                } else {
                    validateAmount(it.amount)
                }
            )
        }
        refreshPaykitRequestAmount()
        requireCurrentPaymentPreparation(walletGeneration)
        updateCanSwitchWallet()
        val initialPayment = payment.initialUsdtSubscriptionPayment(Clock.System.now())?.takeIf { useUsdt }
        if (initialPayment != null) {
            paykitReviewedAmount = initialPayment.amount
            paykitPaymentTerms = initialPayment
            _sendUiState.update { it.copy(requiresAmountReview = false) }
            navigateToSendRoute(
                fromMainScanner,
                SendRoute.UsdtReview,
                SendEffect.NavigateToUsdtReview,
                walletGeneration
            )
        } else if (!openPaykitRequestConfirmation(fromMainScanner, walletGeneration)) {
            navigateToSendRoute(fromMainScanner, SendRoute.Amount, SendEffect.NavigateToAmount, walletGeneration)
        }
    }

    fun takeInitialUsdtSubscriptionAuthorization(): Boolean {
        val state = _sendUiState.value
        if (!state.initialSubscriptionPaymentAutoStartPending || !state.paykitUsesUsdt) return false
        _sendUiState.update { it.copy(initialSubscriptionPaymentAutoStartPending = false) }
        val payment = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
            ?.initialUsdtSubscriptionPayment(Clock.System.now()) ?: return false
        return state.shouldAutomaticallyPay && payment == paykitPaymentTerms && payment.amount == paykitReviewedAmount
    }

    /**
     * A request's amount is fixed, so it opens on the confirm step of its preselected asset.
     * Amount is the fallback when those terms cannot be bound.
     */
    private suspend fun openPaykitRequestConfirmation(
        fromMainScanner: Boolean,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
    ): Boolean {
        if (activeIncomingPaymentRequest() == null) return false
        if (_sendUiState.value.paykitUsesUsdt) {
            if (!bindUsdtRequestTerms()) return false
            requireCurrentPaymentPreparation(walletGeneration)
            navigateToSendRoute(
                fromMainScanner,
                SendRoute.UsdtReview,
                SendEffect.NavigateToUsdtReview,
                walletGeneration
            )
            return true
        }
        _sendUiState.value.paykitRoute?.takeIf { _sendUiState.value.routesPaykitPayment }?.let {
            preferSparkWhenSavingsShort(it)
            val outcome = routePaykitPayment(it)
            if (outcome == PaykitRouteOutcome.Refused || outcome == PaykitRouteOutcome.Stale) return false
            // Validity was set against the source before routing; the route may have moved the payment to Spark.
            _sendUiState.update { state -> state.copy(isAmountInputValid = validateAmount(state.amount)) }
        }
        if (!bindBitcoinRequestTerms()) return false
        requireCurrentPaymentPreparation(walletGeneration)
        navigateToSendRoute(fromMainScanner, SendRoute.Confirm, SendEffect.NavigateToConfirm, walletGeneration)
        refreshOnchainSendIfNeeded(walletGeneration)
        estimateLightningRoutingFeesIfNeeded(walletGeneration)
        return true
    }

    /**
     * A request skips the amount step, so its source is picked here: Savings only when it covers the amount with its
     * fee, else Spending, where the router can take the Spark leg.
     */
    private fun preferSparkWhenSavingsShort(route: PaykitRouteUi) {
        val state = _sendUiState.value
        if (!route.offersSparkLeg || state.payMethod != SendMethod.ONCHAIN || state.hardwareWalletId != null) return
        if (walletRepo.balanceState.value.onchainAmountCapSats >= state.amount) return
        _sendUiState.update { it.copy(payMethod = SendMethod.LIGHTNING) }
    }

    private suspend fun bindUsdtRequestTerms(): Boolean {
        if (!_sendUiState.value.paykitUsesUsdt || !_sendUiState.value.isAmountInputValid) return false
        paykitPaymentTerms = null
        paykitReviewedAmount = null
        reviewPaykitAmount(navigateToUsdtReview = false)
        return paykitReviewedAmount != null
    }

    /** Switching asset on a request's confirm step opens the other asset's confirm step in place of Amount. */
    private suspend fun switchPaykitRequestAsset(previous: SendUiState, wasReviewed: Boolean): Boolean {
        val current = _sendUiState.value
        if (!wasReviewed || activeIncomingPaymentRequest() == null ||
            previous.paykitUsesUsdt == current.paykitUsesUsdt
        ) {
            return false
        }
        paykitPaymentTerms = null
        paykitReviewedAmount = null
        val route = when {
            current.paykitUsesUsdt -> SendRoute.UsdtReview.takeIf { bindUsdtRequestTerms() }
            bindBitcoinRequestTerms() -> SendRoute.Confirm
            else -> null
        }
        if (route == null) {
            setSendEffect(SendEffect.NavigateToAmount)
            return true
        }
        setSendEffect(SendEffect.ShowPaykitConfirmation(route))
        if (route == SendRoute.Confirm) {
            refreshOnchainSendIfNeeded()
            estimateLightningRoutingFeesIfNeeded()
        }
        return true
    }

    private suspend fun bindBitcoinRequestTerms(): Boolean {
        val state = _sendUiState.value
        if (state.paykitUsesUsdt) return false
        val lnurl = state.lnurl as? LnurlParams.LnurlPay
        if (state.payMethod == SendMethod.LIGHTNING && lnurl != null && state.routedPaykitRoute?.serviceLeg == null &&
            !lnurl.accepts(state.amount)
        ) {
            return false
        }
        return reviewPaykitAmount()
    }

    private fun prefersUsdt(
        payment: ContactPaymentContext,
        hasBitcoinEndpoint: Boolean,
        canUseBitcoin: Boolean,
    ): Boolean {
        val request = payment.incomingPaymentRequest
        if (!hasBitcoinEndpoint || request?.let { paykitUsdtPayments.hasBinding(it.id) } == true) return true
        val balance = usdtRepo.state.value.balance ?: 0u
        if (request != null && request.amount.asset != PaykitAsset.BTC) {
            val now = Clock.System.now()
            val quoted = runCatching { request.payment(MethodId.UsdtArbitrum, now) }.getOrNull()
            return quoted != null && quoted.isValid(now) && balance >= quoted.amount.atomic
        }
        return !canUseBitcoin && balance > 0u
    }

    /**
     * A contact whose only reachable endpoint is on-chain, paid from spending when savings cannot cover it: bitkit-core
     * routes it through a Pubky Swaps provider. Incoming requests keep their own proof flow and are never swap-routed.
     */
    private fun paykitSwapRoute(
        payment: ContactPaymentContext,
        methodId: MethodId?,
        address: String,
        canPayDirectly: Boolean,
    ): PaykitSwapRouteUi? {
        if (!pubkySwapsRouteRepo.isEnabled || canPayDirectly || address.isEmpty()) return null
        if (payment.incomingPaymentRequest != null) return null
        if (walletRepo.balanceState.value.maxSendLightningSats == 0uL) return null
        if (methodId?.isOnchain != true) return null
        return PaykitSwapRouteUi(endpoint = PaykitEndpoint(methodId = methodId.rawValue, value = address))
    }

    /**
     * Offered whatever Lightning can pay when the payment opens: an amount entered later can pass Lightning's limit,
     * and the router still prefers a direct payment that works.
     */
    private fun offersSparkLeg(payment: ContactPaymentContext, address: String): Boolean {
        if (!paykitRouteRepo.canRouteThroughSpark || address.isEmpty()) return false
        return payment.endpoints.any { it.methodId.isOnchain }
    }

    private fun canFundPaykitLightning(invoice: LightningInvoice?, lnurl: LnurlParams.LnurlPay?): Boolean {
        if (invoice == null && lnurl == null) return false
        val amount = invoice?.amountSatoshis?.coerceAtLeast(1u) ?: lnurl?.data?.minSendableSat() ?: 1u
        return amount <= walletRepo.balanceState.value.maxSendLightningSats && lightningRepo.canSend(amount)
    }

    private fun paykitBitcoinMethod(
        canUseLightning: Boolean,
        address: String,
        invoice: LightningInvoice?,
        lnurl: LnurlParams.LnurlPay?,
    ): SendMethod {
        val hasLightningEndpoint = invoice != null || lnurl != null
        return if (canUseLightning || (address.isEmpty() && hasLightningEndpoint)) {
            SendMethod.LIGHTNING
        } else {
            SendMethod.ONCHAIN
        }
    }

    private suspend fun onAmountChange(amount: ULong) {
        if (_sendUiState.value.paykitUsesUsdt || !_sendUiState.value.isAmountEditable) return
        paykitRouteDecided = false
        _sendUiState.update {
            // A quote is for the amount it was made for, so a new amount needs a new quote.
            val staleQuote = it.paykitSwapRoute?.quote?.let { quote -> quote.deliveredSat != amount } == true
            it.copy(
                amount = amount,
                isAmountInputValid = validateAmount(amount),
                isMaxAmount = it.isMaxAmount && amount == it.amount,
                isHardwareMax = it.isHardwareMax && amount == it.amount,
                confirmedWarnings = persistentListOf(),
                paykitSwapRoute = if (staleQuote) {
                    it.paykitSwapRoute.copy(quote = null, providerName = null, holdPaymentHash = null)
                } else {
                    it.paykitSwapRoute
                },
                lightningFeeSats = if (staleQuote) 0 else it.lightningFeeSats,
            )
        }
        updateCanSwitchWallet()
    }

    private var maxQuoteJob: Job? = null

    /** Reads the balance with the quote of its maximum again. Typed amounts go on meanwhile. */
    private fun askMaxAgain() {
        if (maxQuoteJob?.isActive == true) return
        maxQuoteJob = viewModelScope.launch { walletRepo.syncBalances() }
    }

    private suspend fun onAmountMax(amount: ULong) {
        onAmountChange(amount)
        _sendUiState.update {
            val isWalletOnchain = it.payMethod == SendMethod.ONCHAIN && it.hardwareWalletId == null
            it.copy(
                // An amount from a code is never a payment of everything: a retry could make that one smaller
                isMaxAmount = isWalletOnchain && it.isAmountEditable && it.amount == amount,
                isHardwareMax = it.hardwareWalletId != null && it.amount == amount,
            )
        }
    }

    private fun onCommentChange(comment: String) {
        // Apply maxLength from lnurlPay commentAllowed
        val maxLength = (_sendUiState.value.lnurl as? LnurlParams.LnurlPay)?.data?.commentAllowed ?: 0u
        val trimmed = comment.take(maxLength.toInt())
        _sendUiState.update {
            it.copy(comment = trimmed)
        }
    }

    fun onSelectSpeed(speed: TransactionSpeed) {
        if (_sendUiState.value.isRetainedHardwarePayment) return
        if (speed is TransactionSpeed.Custom && speed.satsPerVByte == 0u) {
            setSendEffect(SendEffect.NavigateToFeeCustom)
        } else {
            setTransactionSpeed(speed)
        }
    }

    fun setTransactionSpeed(speed: TransactionSpeed) {
        if (_sendUiState.value.isRetainedHardwarePayment) return
        cancelOnchainSendRefresh()
        val previous = _sendUiState.value
        _sendUiState.update {
            it.copy(
                payMethod = SendMethod.ONCHAIN,
                speed = speed,
                onchainFeeUi = it.onchainFeeUi.copy(isLoading = true),
                minFeeRate = null,
                feeRefusal = null,
            )
        }
        if (!reviewPaykitMethodChange(previous)) {
            setSendEffect(SendEffect.PopBack(SendRoute.Confirm))
        }
        val generation = sendStateGeneration
        val walletGeneration = connectionRecovery.currentGeneration()
        refreshOnchainSendIfNeeded(walletGeneration) {
            val shouldResetUtxos = when (settingsStore.data.first().coinSelectAuto) {
                true -> {
                    val currentSatsPerVByte = previous.feeRates?.getSatsPerVByteFor(previous.speed)
                    val newSatsPerVByte = previous.feeRates?.getSatsPerVByteFor(speed)
                    // Unknown rates can differ, and the coins of the old one may lack the fee of the new one
                    currentSatsPerVByte == null || currentSatsPerVByte != newSatsPerVByte
                }

                else -> false
            }
            // A scanned amount or a payment request's amount is the payee's, so it never follows the
            // send-max amount, even when it equals what the wallet can spend.
            val wasHardwareMax = activeIncomingPaymentRequest() == null &&
                previous.hardwareWalletId != null && previous.fixedOnchainAmount == null &&
                previous.amount > 0uL &&
                previous.amount == previous.hardwareAvailableSats
            val hardwareAvailableSats = previous.hardwareWalletId?.let { walletId ->
                hardwareMaxSpendable(walletId, previous.address, speed, walletGeneration)
            } ?: previous.hardwareAvailableSats
            requireCurrentPaymentPreparation(walletGeneration)
            if (generation != sendStateGeneration) return@refreshOnchainSendIfNeeded
            _sendUiState.update {
                it.copy(
                    amount = if (wasHardwareMax) hardwareAvailableSats else it.amount,
                    hardwareAvailableSats = hardwareAvailableSats,
                    selectedUtxos = if (shouldResetUtxos) null else it.selectedUtxos,
                )
            }
            updateCanSwitchWallet()
        }
    }

    private fun updateCanSwitchWallet() {
        val state = _sendUiState.value
        val canSwitchWallet = if (state.hardwareWalletId != null || !state.isUnified) {
            false
        } else {
            val amount = state.amount
            val balance = walletRepo.balanceState.value
            amount > Defaults.dustLimit.toULong() &&
                amount <= balance.onchainAmountCapSats &&
                amount <= balance.maxSendLightningSats
        }
        _sendUiState.update {
            it.copy(
                canSwitchWallet = canSwitchWallet,
                canSwitchFundingSource = availableFundingSources(state).size > 1,
                fundingOptions = fundingOptions(state),
            )
        }
    }

    private suspend fun onPaymentMethodSwitch(requested: SendFundingSource? = null) {
        val current = _sendUiState.value
        if (current.isRetainedHardwarePayment) return
        val nextSource = nextFundingSource(current, requested) ?: return
        val canReviewInPlace = canRebindBitcoinRequestTerms(current, nextSource)
        val wasReviewed = paykitReviewedAmount != null
        val target = if (nextSource == SendFundingSource.Usdt) PaykitAsset.USDT else PaykitAsset.BTC
        val converted = try {
            paymentAmountForSource(current, nextSource)
        } catch (_: PaykitAmountError.RateUnavailable) {
            if (wasReviewed && !canReviewInPlace) {
                // The reviewed quote is still payable, so keep its confirmation and its fee refresh running.
                toast(
                    type = Toast.ToastType.WARNING,
                    title = context.getString(R.string.wallet__payment_request_rate_unavailable),
                    testTag = "PaykitRateUnavailableToast",
                )
                return
            }
            ++sendStateGeneration
            cancelOnchainSendRefresh()
            _sendUiState.update { it.copy(paykitRateUnavailable = true) }
            if (canReviewInPlace) {
                paykitPaymentTerms = null
                paykitReviewedAmount = null
                setSendEffect(SendEffect.NavigateToAmount)
            }
            return
        } catch (_: PaykitAmountError) {
            ++sendStateGeneration
            cancelOnchainSendRefresh()
            _sendUiState.update { it.copy(paykitRateUnavailable = false) }
            return
        }
        val generation = ++sendStateGeneration
        cancelOnchainSendRefresh()
        _sendUiState.update {
            val nextAmount = if (target == PaykitAsset.BTC) converted?.atomic ?: 0u else it.amount
            it.copy(
                isFundingSourceLoading = nextSource is SendFundingSource.Hardware,
                paykitUsesUsdt = target == PaykitAsset.USDT,
                paykitRateUnavailable = false,
                amount = nextAmount,
                isMaxAmount = it.isMaxAmount && nextAmount == it.amount,
                // The maximum was the old source's, so the amount stays and is checked against the new one.
                isHardwareMax = false,
                paykitAmount = if (target == PaykitAsset.USDT) {
                    converted?.takeIf { amount -> amount.atomic > 0uL }?.inputValue.orEmpty()
                } else {
                    it.paykitAmount
                }
            )
        }
        selectFundingSource(nextSource, current)
        if (sendStateGeneration != generation) return
        _sendUiState.update {
            it.copy(
                isAmountInputValid = when {
                    it.paykitUsesUsdt -> validUsdtAmount(it.paykitAmount)
                    // the Savings refresh checked it against the max for this recipient and speed
                    nextSource == SendFundingSource.Savings -> it.isAmountInputValid
                    else -> validateAmount(it.amount)
                },
            )
        }
        updateCanSwitchWallet()
        // A source switch on Confirm asks the router again, for a request (no amount step) or a route already decided.
        // A swap route pays its own quote, so the router never adds a Spark leg beside it.
        val reroutes = activeIncomingPaymentRequest() != null || paykitRouteDecided
        if (_sendUiState.value.paykitSwapRoute == null && reroutes) {
            _sendUiState.value.paykitRoute?.takeIf { _sendUiState.value.routesPaykitPayment }?.let {
                // A refused route leaves no leg or invoice to pay, and a picked LNURL past its limits can't be paid;
                // switching the source again recomputes validity.
                val outcome = routePaykitPayment(it)
                val routed = _sendUiState.value
                val lnurl = routed.lnurl as? LnurlParams.LnurlPay
                val isPastLnurlLimits = outcome == PaykitRouteOutcome.Direct && lnurl != null &&
                    routed.payMethod == SendMethod.LIGHTNING && !lnurl.accepts(routed.amount)
                if (outcome == PaykitRouteOutcome.Refused || isPastLnurlLimits) {
                    _sendUiState.update { state -> state.copy(isAmountInputValid = false) }
                }
            }
        }
        reviewFundingSourceChange(current, canReviewInPlace, wasReviewed)
    }

    private suspend fun reviewFundingSourceChange(
        previous: SendUiState,
        rebindBitcoinTerms: Boolean,
        wasReviewed: Boolean,
    ) {
        if (switchPaykitRequestAsset(previous, wasReviewed)) return
        if (rebindBitcoinTerms && previous.paykitMethod() != _sendUiState.value.paykitMethod()) {
            paykitPaymentTerms = null
            paykitReviewedAmount = null
            if (bindBitcoinRequestTerms()) return
        }
        reviewPaykitMethodChange(previous)
    }

    private fun canRebindBitcoinRequestTerms(state: SendUiState, source: SendFundingSource): Boolean =
        paykitPaymentTerms != null && paykitReviewedAmount != null && !state.paykitUsesUsdt &&
            source != SendFundingSource.Usdt

    private fun nextFundingSource(current: SendUiState, requested: SendFundingSource?): SendFundingSource? {
        val includesUsdt = requested != null || activeIncomingPaymentRequest() != null
        val sources = availableFundingSources(current).filter { includesUsdt || it != SendFundingSource.Usdt }
        if (sources.isEmpty() || requested != null && requested !in sources) return null
        val selected = current.selectedFundingSource()
        val priced = sources.filter { it == selected || hasPaymentRate(current, it) }.takeIf { it.size > 1 } ?: sources
        return (requested ?: priced.nextAfter(selected)).takeUnless { it == selected }
    }

    private fun hasPaymentRate(current: SendUiState, source: SendFundingSource): Boolean {
        val request = activeIncomingPaymentRequest() ?: return true
        return runCatching { request.payment(current.paykitMethod(source), Clock.System.now()) }
            .exceptionOrNull() !is PaykitAmountError.RateUnavailable
    }

    private fun reviewPaykitMethodChange(previous: SendUiState): Boolean {
        if (previous.paykitMethod() == _sendUiState.value.paykitMethod() ||
            activeIncomingPaymentRequest()?.pricing?.conversion == null
        ) {
            return false
        }
        paykitPaymentTerms = null
        paykitReviewedAmount = null
        setSendEffect(SendEffect.NavigateToAmount)
        return true
    }

    private fun paymentAmountForSource(current: SendUiState, source: SendFundingSource): PaykitAmount? {
        val target = if (source == SendFundingSource.Usdt) PaykitAsset.USDT else PaykitAsset.BTC
        if (source == SendFundingSource.Spending) {
            fixedContactLightningAmount(current)?.let {
                return PaykitAmount(PaykitAsset.BTC, it)
            }
        } else if (source != SendFundingSource.Usdt) {
            // An amount typed on Spending must not replace the payee's on-chain amount.
            current.fixedOnchainAmount?.let { return PaykitAmount(PaykitAsset.BTC, it) }
        }
        val input = activeIncomingPaymentRequest()?.amount ?: if (current.paykitUsesUsdt) {
            runCatching { PaykitAmount.parseInput(PaykitAsset.USDT, current.paykitAmount) }.getOrNull()
        } else {
            PaykitAmount(PaykitAsset.BTC, current.amount)
        }
        return activeIncomingPaymentRequest()?.payment(current.paykitMethod(source), Clock.System.now())?.amount
            ?: paykitAmountConversion.convert(input, target, currencyRepo.currencyState.value.paykitRate, nowMillis())
    }

    private fun fixedContactLightningAmount(state: SendUiState): ULong? =
        state.decodedInvoice?.amountSatoshis?.takeIf {
            it > 0u && state.lnurl == null && activeIncomingPaymentRequest() == null
        }

    private suspend fun selectFundingSource(nextSource: SendFundingSource, current: SendUiState) {
        when (nextSource) {
            SendFundingSource.Usdt -> _sendUiState.update {
                it.copy(
                    hardwareWalletId = null,
                    hardwareWalletName = null
                )
            }

            SendFundingSource.Spending -> {
                _sendUiState.update {
                    it.copy(
                        payMethod = SendMethod.LIGHTNING,
                        hardwareWalletId = null,
                        hardwareWalletName = null,
                        hardwareAvailableSats = 0uL,
                        // A quoted swap route pays the quote's fee on Spending.
                        lightningFeeSats = it.paykitSwapRoute?.quote?.totalFeeSat?.toLong() ?: 0,
                        selectedUtxos = null,
                        confirmedWarnings = persistentListOf(),
                        isAmountInputValid = validateAmount(it.amount, SendMethod.LIGHTNING),
                    )
                }
                estimateLightningRoutingFeesIfNeeded()
            }

            SendFundingSource.Savings -> {
                _sendUiState.update {
                    it.copy(
                        payMethod = SendMethod.ONCHAIN,
                        hardwareWalletId = null,
                        hardwareWalletName = null,
                        hardwareAvailableSats = 0uL,
                        selectedUtxos = null,
                        confirmedWarnings = persistentListOf(),
                    )
                }
                // the cached max stands in until the refresh prices this recipient and speed, or when it can't
                _sendUiState.update { it.copy(isAmountInputValid = validateAmount(it.amount)) }
                refreshOnchainSendIfNeeded()?.join()
            }

            is SendFundingSource.Hardware -> selectHardwareFundingSource(nextSource.walletId, current)
        }
    }

    private suspend fun selectHardwareFundingSource(walletId: String, current: SendUiState) {
        val initialAvailable = hardwareEstimatedAvailable(walletId, current.speed)
        val retainedAmount = retainedRetry(walletId, current.address)?.amountSats
        val walletName = hwWalletRepo.wallets.value.find { it.id == walletId }?.name
        _sendUiState.update {
            it.copy(
                payMethod = SendMethod.ONCHAIN,
                hardwareWalletId = walletId,
                hardwareWalletName = walletName,
                hardwareAvailableSats = initialAvailable,
                isAmountInputValid = it.amount > Defaults.dustLimit.toULong() &&
                    (it.amount <= initialAvailable || it.amount == retainedAmount),
                selectedUtxos = null,
                confirmedWarnings = persistentListOf(),
                onchainFeeUi = it.onchainFeeUi.copy(isLoading = true),
            )
        }
        val available = hardwareMaxSpendable(walletId, current.address, current.speed)
        _sendUiState.update {
            if (it.hardwareWalletId != walletId) return@update it
            it.copy(hardwareAvailableSats = available)
        }
        refreshOnchainSendIfNeeded()?.join()
    }

    private suspend fun selectHardwareFundingSourceForAmount(
        amount: ULong,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
    ): Boolean {
        val state = _sendUiState.value
        val wallets = hwWalletRepo.wallets.value.sortedByDescending { it.fundingBalanceSats }
        // A retained send was fundable when signed, so its retry goes out at the original fee, not today's.
        val retainedWallet = wallets.firstOrNull { retainedRetry(it.id, state.address)?.amountSats == amount }
        for (wallet in listOfNotNull(retainedWallet) + wallets) {
            val available = if (wallet == retainedWallet) {
                hardwareMaxSpendable(wallet.id, state.address, state.speed, walletGeneration)
            } else {
                hardwareAvailableForPayment(wallet, amount, state, walletGeneration)
            }
            if (wallet != retainedWallet && amount > available) continue
            _sendUiState.update {
                it.copy(
                    payMethod = SendMethod.ONCHAIN,
                    hardwareWalletId = wallet.id,
                    hardwareWalletName = wallet.name,
                    hardwareAvailableSats = available,
                    isAmountInputValid = true,
                    selectedUtxos = null,
                    confirmedWarnings = persistentListOf(),
                )
            }
            // The caller refreshes the confirm fee once it navigates; refreshing here too would
            // start a refresh that the caller's then cancels.
            updateCanSwitchWallet()
            return true
        }
        return false
    }

    /**
     * What [wallet] can spend toward [amount]. Composing the exact payment proves it can pay and
     * leaves its fee in [HwWalletRepo] for the confirm screen, so the request is composed once.
     * When that fails, the max-spendable compose says how far short the wallet is.
     */
    private suspend fun hardwareAvailableForPayment(
        wallet: HwWallet,
        amount: ULong,
        state: SendUiState,
        walletGeneration: Long?,
    ): ULong {
        val satsPerVByte = state.feeRates?.getSatsPerVByteFor(state.speed) ?: 0u
        if (wallet.fundingBalanceSats >= amount && satsPerVByte > 0u) {
            requireCurrentPaymentPreparation(walletGeneration)
            val fee = hwWalletRepo.estimateFundingMiningFee(
                walletId = wallet.id,
                address = state.address,
                sats = amount,
                satsPerVByte = satsPerVByte.toULong(),
            ).also { requireCurrentPaymentPreparation(walletGeneration) }.getOrNull()
            if (fee != null) return wallet.fundingBalanceSats.safe() - fee.safe()
        }
        return hardwareMaxSpendable(wallet.id, state.address, state.speed, walletGeneration)
    }

    fun switchToLightning() {
        viewModelScope.launch {
            sendStateGeneration++
            val previous = _sendUiState.value
            val amount = fixedContactLightningAmount(previous) ?: previous.amount
            _sendUiState.update {
                it.copy(
                    payMethod = SendMethod.LIGHTNING,
                    hardwareWalletId = null,
                    hardwareWalletName = null,
                    hardwareAvailableSats = 0uL,
                    lightningFeeSats = 0,
                    amount = amount,
                    isMaxAmount = it.isMaxAmount && amount == it.amount,
                    isAmountInputValid = validateAmount(amount, SendMethod.LIGHTNING),
                    confirmedWarnings = persistentListOf(),
                )
            }
            if (reviewPaykitMethodChange(previous)) return@launch
            estimateLightningRoutingFeesIfNeeded()
        }
    }

    private suspend fun onAmountContinue() {
        if (_sendUiState.value.isLoading || !reviewPaykitAmount()) return
        if (!isAmountlessInvoiceWithinLimit()) return
        val session = sendSession
        val resets = amountResets

        // Back or a dismiss while Continue waits leaves this amount behind, so Continue stops.
        fun isAmountLeft() = session != sendSession || resets != amountResets

        // A Max amount is the estimate until the exact maximum lands; the fee is quoted for the exact one.
        if (_sendUiState.value.isHardwareMax && hardwareAvailableRefresh?.isActive == true) {
            _sendUiState.update { it.copy(isLoading = true) }
            try {
                hardwareAvailableRefresh?.join()
            } finally {
                _sendUiState.update { it.copy(isLoading = false) }
            }
            if (isAmountLeft()) return
        }
        _sendUiState.update {
            it.copy(
                selectedUtxos = null,
            )
        }

        if (!prepareCoinSelection()) return

        val lnurl = _sendUiState.value.lnurl
        if (lnurl is LnurlParams.LnurlWithdraw) {
            setSendEffect(SendEffect.NavigateToWithdrawConfirm)
            return
        }
        if (!routePaykitPaymentOnContinue()) return
        _sendUiState.value.activePaykitSwapRoute?.let {
            if (quotePaykitSwapRoute(it)) setSendEffect(SendEffect.NavigateToConfirm)
            return
        }
        // The route can restore an LNURL a BOLT11 pick cleared, so its limits are read after routing. An on-chain
        // pick keeps the contact's LNURL in state, and its limits never apply to that payment.
        val payLnurl = _sendUiState.value.lnurl
        if (payLnurl is LnurlParams.LnurlPay && _sendUiState.value.payMethod == SendMethod.LIGHTNING &&
            !validateLnurlAmount(payLnurl, _sendUiState.value.amount)
        ) {
            return
        }

        _sendUiState.update { it.copy(isLoading = true) }
        try {
            if (!prepareHardwareSendFee()) return
            refreshOnchainSendIfNeeded()
            estimateLightningRoutingFeesIfNeeded()
        } finally {
            _sendUiState.update { it.copy(isLoading = false) }
        }
        updateCanSwitchWallet()

        setSendEffect(SendEffect.NavigateToConfirm) {
            !isAmountLeft() && isAmountlessInvoiceWithinLimit().also { isAccepted ->
                // Amount stays composed until Confirm replaces it: its quotes meanwhile must not reprice the amount
                val bolt11 = _sendUiState.value.decodedInvoice?.bolt11
                if (isAccepted && bolt11 != null) acceptedAmountInvoice = sendSession to bolt11
            }
        }
    }

    private suspend fun isAmountlessInvoiceWithinLimit(): Boolean {
        val state = _sendUiState.value
        return !state.isAmountlessLightningInvoice || (!state.awaitsSparkMaxFee && validateAmount(state.amount))
    }

    /**
     * Asks the router first: a swap route alone is quoted on its own, but next to a Spark leg the swap covers only
     * what Spark can't pay, so a smaller amount entered later goes back to Spark. False when Continue stops here.
     */
    private suspend fun routePaykitPaymentOnContinue(): Boolean {
        val state = _sendUiState.value
        // A Spark leg pays the on-chain endpoint, so the unselected LNURL's limits never apply to it.
        val route = state.paykitRoute
            ?.takeIf { state.routesPaykitPayment && (state.activePaykitSwapRoute == null || it.offersSparkLeg) }
            ?: return true
        val swapFallback = if (route.offersSparkLeg && state.payMethod == SendMethod.LIGHTNING) {
            paykitSwapRouteFallback(route, state.address)
        } else {
            null
        }
        return when (routePaykitPayment(route, hasSwapFallback = swapFallback != null)) {
            PaykitRouteOutcome.Leg -> {
                _sendUiState.update { it.copy(paykitSwapRoute = null) }
                setSendEffect(SendEffect.NavigateToConfirm)
                false
            }
            PaykitRouteOutcome.Refused, PaykitRouteOutcome.Stale -> false
            PaykitRouteOutcome.Direct -> {
                _sendUiState.update { it.copy(paykitSwapRoute = null) }
                true
            }
            PaykitRouteOutcome.SwapFallback -> {
                _sendUiState.update { it.copy(paykitSwapRoute = swapFallback) }
                true
            }
        }
    }

    /** The Pubky Swaps route that pays an on-chain contact from Spending when Spark can't, or null when no swap can. */
    private fun paykitSwapRouteFallback(route: PaykitRouteUi, address: String): PaykitSwapRouteUi? {
        val payment = synchronized(contactPaymentContextLock) { activeContactPaymentContext } ?: return null
        val methodId = route.endpoints.lastOrNull { it.isOnchain() }?.methodId
            ?.let { MethodId.fromRawValue(it) }
        val canPayFromSavings = walletRepo.balanceState.value.onchainAmountCapSats > Defaults.dustLimit.toULong()
        return paykitSwapRoute(payment, methodId, address, canPayDirectly = canPayFromSavings)
    }

    private suspend fun quotePaykitSwapRoute(route: PaykitSwapRouteUi): Boolean {
        val generation = sendStateGeneration
        val walletGeneration = connectionRecovery.currentGeneration()
        val payment = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
        _sendUiState.update { it.copy(isLoading = true) }
        val balances = walletRepo.balanceState.value
        val result = pubkySwapsRouteRepo.route(
            amountSats = _sendUiState.value.amount,
            endpoints = listOf(route.endpoint),
            lightningSpendableSats = maxSendableLightningSats(),
            onchainSpendableSats = balances.onchainAmountCapSats,
        )
        _sendUiState.update { it.copy(isLoading = false) }
        if (
            generation != sendStateGeneration || !connectionRecovery.isCurrentGeneration(walletGeneration) ||
            synchronized(contactPaymentContextLock) { activeContactPaymentContext } != payment
        ) {
            return false
        }
        val paykitRoute = result.getOrElse {
            Logger.error("Failed to route Paykit payment through Pubky Swaps", it, context = TAG)
            toast(it)
            return false
        }
        val quote = when (paykitRoute) {
            is PaykitRoute.Swap -> paykitRoute.quote
            is PaykitRoute.None -> {
                toast(AppError(paykitRoute.reason))
                return false
            }
            // No service legs are passed in yet, so the router cannot pick one.
            is PaykitRoute.Service -> {
                Logger.error("Unexpected service route '${paykitRoute.leg.service}'", context = TAG)
                toast(AppError(context.getString(R.string.common__error_body)))
                return false
            }
            // Savings now covers the payment, so it goes on-chain directly.
            is PaykitRoute.Direct -> {
                _sendUiState.update { it.copy(paykitSwapRoute = null) }
                selectFundingSource(SendFundingSource.Savings, _sendUiState.value)
                _sendUiState.update { it.copy(isAmountInputValid = validateAmount(it.amount, SendMethod.ONCHAIN)) }
                updateCanSwitchWallet()
                toast(AppError(context.getString(R.string.common__error_body)))
                return false
            }
        }
        _sendUiState.update {
            it.copy(
                // A new quote replaces the committed one, so its hold payment is no longer this send's.
                paykitSwapRoute = route.copy(
                    quote = quote,
                    providerName = pubkySwapsRouteRepo.providerContact(quote.providerPubky)?.name,
                    holdPaymentHash = null,
                ),
                lightningFeeSats = quote.totalFeeSat.toLong(),
            )
        }
        return true
    }

    /** Shows [lnurl]'s too-low or too-high toast when [amount] is outside its limits; true when it accepts it. */
    private suspend fun validateLnurlAmount(lnurl: LnurlParams.LnurlPay, amount: ULong): Boolean {
        val minSendable = lnurl.data.minSendableSat()
        if (amount < minSendable) {
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__lnurl_pay__error_min__title),
                description = context.getString(R.string.wallet__lnurl_pay__error_min__description)
                    .replace("{amount}", formatMoneyValue(minSendable)),
                testTag = "LnurlPayAmountTooLowToast",
            )
            return false
        }
        if (amount > lnurl.data.maxSendableSat()) {
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__lnurl_pay__error_max__title),
                description = context.getString(R.string.wallet__lnurl_pay__error_max__description),
                testTag = "LnurlPayAmountTooHighToast",
            )
            return false
        }
        return true
    }

    /**
     * Asks bitkit-core's router how to pay the contact from the selected source: Spending offers every endpoint but an
     * LNURL whose limits refuse the amount, and a Spark leg to on-chain ones; Savings only the on-chain endpoints.
     * Direct pays the endpoint it names.
     */
    private suspend fun routePaykitPayment(route: PaykitRouteUi, hasSwapFallback: Boolean = false): PaykitRouteOutcome {
        val state = _sendUiState.value
        val generation = sendStateGeneration
        val contact = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
        val fromSpending = state.payMethod == SendMethod.LIGHTNING
        // The same capacity Amount accepted the amount against, Spark's live balance included.
        val lightningSpendable = if (fromSpending) spendingCapacitySats(state.amount) else 0uL
        val onchainSpendable = if (fromSpending) 0uL else walletRepo.balanceState.value.onchainAmountCapSats
        _sendUiState.update { it.copy(isLoading = true) }
        // An LNURL whose limits refuse the amount must never win over an affordable Spark leg.
        val refusingLnurl = route.lnurl?.takeIf { fromSpending && !it.accepts(state.amount) }
        val isLnurlOverLimit = isLnurlOverNodeLimit(route, fromSpending, state.amount)
        val skipsLnurl = refusingLnurl != null || isLnurlOverLimit
        val endpoints = routeEndpoints(route, fromSpending, skipsLnurl)
        val result = paykitRouteRepo.route(
            amountSats = state.amount,
            endpoints = endpoints,
            lightningSpendableSats = lightningSpendable,
            onchainSpendableSats = onchainSpendable,
            quoteServiceLegs = fromSpending && route.offersSparkLeg,
        )
        // A dismissed or replaced payment's route must never land on the one that followed it.
        if (generation != sendStateGeneration ||
            synchronized(contactPaymentContextLock) { activeContactPaymentContext } !== contact
        ) {
            return PaykitRouteOutcome.Stale
        }
        // An amount a rate refresh wrote, or a source picked, while the router answered needs a new route.
        val current = _sendUiState.value
        if (current.amount != state.amount || current.payMethod != state.payMethod) {
            paykitRouteDecided = false
            _sendUiState.update { it.copy(isLoading = false) }
            return PaykitRouteOutcome.Stale
        }
        _sendUiState.update { it.copy(isLoading = false) }
        // Spark could reach the contact, but not with the withdrawal fee on top, so no route pays for want of balance.
        val isLegOverBalance = result.exceptionOrNull() is SparkError.WithdrawalOverBalance
        // Only a Spark leg could pay, and Spark takes one contact withdrawal at a time.
        val settling = result.exceptionOrNull() as? SparkError.WithdrawalPending
        val isLegSettling = settling != null
        // A swap pays from Spending, so only a withdrawal still settling to this contact, or to an unknown one, keeps
        // the payment from a swap that could pay the contact a second time.
        val isSettlingHere = settling != null && (
            settling.address == null || settling.address in route.endpoints.map { it.value } ||
                settling.contact == contact?.publicKey
            )
        val picked = if (isLegOverBalance || isLegSettling) {
            PaykitRoute.None(result.exceptionOrNull()?.message.orEmpty())
        } else {
            result.getOrElse {
                Logger.error("Failed to route Paykit payment", it, context = TAG)
                toast(it)
                return PaykitRouteOutcome.Refused
            }
        }
        // Once the router answered, even with no route, every later source switch asks it again: a stale source
        // must never fall through to a payment the router never picked.
        paykitRouteDecided = true
        return when (picked) {
            is PaykitRoute.Direct -> {
                payDirectEndpoint(route, picked.endpoint)
                PaykitRouteOutcome.Direct
            }
            is PaykitRoute.Service -> {
                _sendUiState.update {
                    it.copy(
                        paykitRoute = route.copy(serviceLeg = picked.leg),
                        lightningFeeSats = (picked.leg.debitSat - picked.leg.deliveredSat).toLong(),
                    )
                }
                _sendUiState.update { it.copy(isAmountInputValid = validateAmount(it.amount)) }
                PaykitRouteOutcome.Leg
            }
            // The app never offers Pubky Swaps providers, so a Swap route can't come back; it pays nothing either.
            is PaykitRoute.None, is PaykitRoute.Swap -> {
                val reason = (picked as? PaykitRoute.None)?.reason ?: "Swap routes are unsupported"
                Logger.warn("Found no Paykit route: '$reason'", context = TAG)
                _sendUiState.update { it.copy(paykitRoute = route.copy(serviceLeg = null)) }
                // A Spark balance too small for the amount and fee, or no route at all, leaves the payment to a swap
                // provider when one can carry it: its quote follows, so nothing shows here.
                if (hasSwapFallback && !isSettlingHere) return PaykitRouteOutcome.SwapFallback
                // The router's reason is English for the log: the app tells a short balance from an unusable contact.
                val isAmountShort = state.amount > lightningSpendable.safe() + onchainSpendable.safe()
                // The router never saw an LNURL whose limits refuse the amount, so its limit says why.
                if (!isAmountShort && refusingLnurl != null) {
                    validateLnurlAmount(refusingLnurl, state.amount)
                    return PaykitRouteOutcome.Refused
                }
                // The node's limit says why only when it dropped the contact's last endpoint, an LNURL.
                val isBalanceShort = isAmountShort || isLegOverBalance || (isLnurlOverLimit && endpoints.isEmpty())
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(
                        if (isBalanceShort) {
                            R.string.wallet__send_amount_exceeded__title
                        } else {
                            R.string.wallet__send_paykit_no_route__title
                        }
                    ),
                    description = context.getString(
                        when {
                            isBalanceShort -> R.string.wallet__send_amount_exceeded__description
                            isLegSettling -> R.string.wallet__send_paykit_withdrawal_settling__description
                            else -> R.string.wallet__send_paykit_no_route__description
                        }
                    ),
                    testTag = when {
                        isBalanceShort -> "PaykitRouteBalanceToast"
                        isLegSettling -> "PaykitRouteSettlingToast"
                        else -> "PaykitRouteNoneToast"
                    },
                )
                PaykitRouteOutcome.Refused
            }
        }
    }

    private fun payDirectEndpoint(route: PaykitRouteUi, endpoint: PaykitEndpoint) {
        _sendUiState.update {
            when {
                endpoint.isOnchain() -> it.copy(
                    payMethod = SendMethod.ONCHAIN,
                    address = endpoint.value,
                    paykitRoute = route.copy(serviceLeg = null),
                )
                // An earlier pick cleared the other Lightning endpoint, so the picked one comes back from the route.
                endpoint.methodId == MethodId.Lnurl.rawValue -> it.copy(
                    payMethod = SendMethod.LIGHTNING,
                    decodedInvoice = null,
                    lnurl = route.lnurl ?: it.lnurl,
                    // No invoice to estimate yet, so an earlier Spark leg's withdrawal fee would stay on Confirm.
                    lightningFeeSats = null,
                    paykitRoute = route.copy(serviceLeg = null),
                )
                else -> it.copy(
                    payMethod = SendMethod.LIGHTNING,
                    decodedInvoice = route.invoice ?: it.decodedInvoice,
                    lnurl = null,
                    lightningFeeSats = null,
                    paykitRoute = route.copy(serviceLeg = null),
                )
            }
        }
    }

    private suspend fun reviewPaykitAmount(navigateToUsdtReview: Boolean = true): Boolean {
        val paykit = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
        if (paykit == null || paykit.endpoints.isEmpty()) return true
        val current = _sendUiState.value
        var terms: PaykitRequestPayment? = null
        val payment = try {
            val amount = enteredPaykitAmount(current)
            terms = paykit.incomingPaymentRequest?.payment(current.paykitMethod(), Clock.System.now())
            if (terms?.isValid(Clock.System.now()) == false) throw PaykitAmountError.RateUnavailable
            terms?.amount ?: amount
        } catch (_: PaykitAmountError.RateUnavailable) {
            _sendUiState.update { it.copy(paykitRateUnavailable = true, isAmountInputValid = false) }
            return false
        } catch (_: PaykitAmountError) {
            _sendUiState.update { it.copy(paykitRateUnavailable = false, isAmountInputValid = false) }
            return false
        }
        paykit.incomingPaymentRequest?.let {
            val expected = payment
            val displayed = enteredPaykitAmount(current)
            if (expected != displayed) {
                _sendUiState.update { state ->
                    state.copy(
                        amount = if (payment.asset == PaykitAsset.BTC) expected.atomic else state.amount,
                        paykitAmount = if (payment.asset == PaykitAsset.USDT) {
                            expected.inputValue
                        } else {
                            state.paykitAmount
                        },
                        paykitRateUnavailable = false,
                        isAmountInputValid = if (payment.asset == PaykitAsset.USDT) {
                            validUsdtAmount(expected.value)
                        } else {
                            validateAmount(expected.atomic)
                        },
                    )
                }
                return false
            }
        }
        paykitReviewedAmount = payment
        paykitPaymentTerms = terms
        if (current.paykitUsesUsdt && navigateToUsdtReview) setSendEffect(SendEffect.NavigateToUsdtReview)
        return !current.paykitUsesUsdt
    }

    private fun enteredPaykitAmount(current: SendUiState): PaykitAmount = if (current.paykitUsesUsdt) {
        PaykitAmount.parseInput(PaykitAsset.USDT, current.paykitAmount)
    } else {
        PaykitAmount(PaykitAsset.BTC, current.amount)
    }

    private suspend fun prepareHardwareSendFee(): Boolean {
        val payment = _sendUiState.value
        val walletId = payment.hardwareWalletId ?: return true
        retainedRetry(walletId, payment.address)?.takeIf { it.amountSats == payment.amount }?.let {
            val status = HwRetainedSendStatus.Retry(it.feeRate, it.miningFeeSats)
            applyRetainedSendStatus(walletId, payment.address, payment.amount, status)
            return true
        }
        // A lock kept from an earlier review must not price a payment that has no signed bytes to go out.
        releaseRetainedFeeLock()
        val state = _sendUiState.value
        val satsPerVByte = state.feeRates
            ?.getSatsPerVByteFor(state.speed)
            ?.toULong()
            ?.takeIf { it > 0uL }
            ?: HW_SEND_FALLBACK_SATS_PER_VBYTE
        val miningFeeSats = hwWalletRepo.estimateFundingMiningFee(
            walletId = walletId,
            address = state.address,
            sats = state.amount,
            satsPerVByte = satsPerVByte,
        ).getOrElse { error ->
            toast(error)
            return false
        }
        updateOnchainFeeUi {
            it.copy(
                rate = FeeRate.fromSpeed(state.speed),
                sats = miningFeeSats.toLong(),
                isLoading = false,
                requiresRefresh = false,
            )
        }
        return true
    }

    private suspend fun prepareCoinSelection(session: Long = sendSession): Boolean {
        val state = _sendUiState.value
        val generation = sendStateGeneration
        val sheet = currentSheet.value
        if (
            state.hardwareWalletId != null ||
            state.payMethod == SendMethod.LIGHTNING ||
            state.selectedUtxos != null
        ) {
            return true
        }

        val coinSelectAuto = settingsStore.data.first().coinSelectAuto
        val current = _sendUiState.value
        val paymentChanged = current.selectedFundingSource() != state.selectedFundingSource() ||
            current.address != state.address || current.amount != state.amount
        val manualCoinsChanged = !coinSelectAuto && current.selectedUtxos != state.selectedUtxos
        val sendInvalidated = session != sendSession || generation != sendStateGeneration ||
            currentSheet.value !== sheet
        if (sendInvalidated || paymentChanged || manualCoinsChanged) return false
        if (coinSelectAuto) return true

        _sendEffect.emit(SendEffect.NavigateToCoinSelection)
        return false
    }

    private suspend fun onCoinSelectionContinue(utxos: List<OnchainUtxo>) {
        val generation = sendStateGeneration
        val walletGeneration = connectionRecovery.currentGeneration()
        _sendUiState.update {
            it.copy(selectedUtxos = utxos.toImmutableList())
        }
        launchOnchainFeeRefresh(generation, walletGeneration) {
            refreshMaxSendOnchain()
            refreshOnchainFeeUi(walletGeneration)
            val refreshJob = currentCoroutineContext().job
            setSendEffect(SendEffect.NavigateToConfirm) {
                refreshJob.isActive && generation == sendStateGeneration &&
                    connectionRecovery.isCurrentGeneration(walletGeneration)
            }.join()
        }?.join()
    }

    private suspend fun validateAmount(
        amount: ULong,
        payMethod: SendMethod = _sendUiState.value.payMethod,
        routingFee: ULong = _sendUiState.value.estimatedRoutingFee,
    ): Boolean {
        if (amount == 0uL) return false

        return when (payMethod) {
            SendMethod.LIGHTNING -> {
                sparkWithdrawalValidity(amount)?.let { return it }
                val maxSendable = maxSendableLightningSats(routingFee)
                // Spark keeps the routing reserve that Available leaves out
                val sparkDebit = amount.safe() + routingFee.safe()
                if (onlySparkTakesInvoiceAmount(_sendUiState.value)) {
                    return lightningRepo.canSendWithSpark(sparkDebit)
                }
                when (val lnurl = _sendUiState.value.lnurl) {
                    null -> amount <= spendingCapacitySats(amount, routingFee) && lightningRepo.canSend(amount)
                    is LnurlParams.LnurlWithdraw -> amount <= lnurl.data.maxWithdrawableSat()
                    is LnurlParams.LnurlPay -> {
                        val maxSat = lnurl.data.maxSendableSat()
                        amount <= maxSat && amount <= maxSendable && lightningRepo.canSend(amount)
                    }
                }
            }

            SendMethod.ONCHAIN -> {
                val state = _sendUiState.value
                val maxSendable = state.hardwareAvailableSats
                    .takeIf { state.hardwareWalletId != null }
                    ?: walletRepo.balanceState.value.onchainAmountCapSats
                amount > Defaults.dustLimit.toULong() && (
                    amount <= maxSendable ||
                        state.hardwareWalletId?.let { retainedRetry(it, state.address)?.amountSats } == amount
                    )
            }
        }
    }

    private suspend fun retainedRetry(walletId: String, address: String): HwRetainedSend? {
        if (_sendUiState.value.incomingPaymentRequestId != null || activeIncomingPaymentRequest() != null) return null
        val record = hwRetainedSendRepo.record(walletId).getOrElse {
            Logger.warn("Failed to read retained hardware send for '$walletId'", it, context = TAG)
            return null
        }
        return record?.takeIf { it.offersRetryTo(address) }
    }

    private suspend fun maxSendOnchainWithRetainedRetry(
        maxSendOnchain: ULong,
        hardwareWalletId: String?,
        address: String,
        invoiceAmountSats: ULong,
    ): ULong {
        val retainedAmount = hardwareWalletId?.let { retainedRetry(it, address)?.amountSats } ?: return maxSendOnchain
        val isRetainedPayment = invoiceAmountSats == 0uL || invoiceAmountSats == retainedAmount
        return if (isRetainedPayment) maxOf(maxSendOnchain, retainedAmount) else maxSendOnchain
    }

    /** Lets the amount input reach a retained amount above today's maximum. Validation reads the record itself. */
    suspend fun refreshRetainedRetryAmount() {
        val state = _sendUiState.value
        val amount = state.hardwareWalletId?.let { retainedRetry(it, state.address)?.amountSats }
        _sendUiState.update { it.copy(retainedRetryAmountSats = amount) }
    }

    /**
     * A Spark withdrawal is paid from Spark's whole balance, so Lightning's limit never applies to it: a quoted leg is
     * valid only when its debit fits, and before the quote an amount Spark's balance covers lets Continue ask for one.
     * Null leaves the amount to the Lightning checks.
     */
    private fun sparkWithdrawalValidity(amount: ULong): Boolean? {
        val state = _sendUiState.value
        val route = state.paykitRoute?.takeIf { state.routesPaykitPayment && it.offersSparkLeg } ?: return null
        val leg = route.serviceLeg?.takeIf { it.deliveredSat == amount }
        if (leg != null) return lightningRepo.canWithdrawWithSpark(leg.debitSat)
        return true.takeIf { lightningRepo.canWithdrawWithSpark(amount) }
    }

    private fun maxSendableLightningSats(fee: ULong = _sendUiState.value.estimatedRoutingFee): ULong {
        val max = walletRepo.balanceState.value.maxSendLightningSats
        return max.safe() - fee.safe()
    }

    private fun routeEndpoints(route: PaykitRouteUi, fromSpending: Boolean, skipsLnurl: Boolean) = when {
        !fromSpending -> route.endpoints.filter { it.isOnchain() }
        skipsLnurl -> route.endpoints.filterNot { it.methodId == MethodId.Lnurl.rawValue }
        else -> route.endpoints
    }

    private fun isLnurlOverNodeLimit(route: PaykitRouteUi, fromSpending: Boolean, amount: ULong) =
        fromSpending && amount > maxSendableLightningSats() &&
            route.endpoints.any { it.methodId == MethodId.Lnurl.rawValue }

    private fun spendingCapacitySats(amount: ULong, fee: ULong = _sendUiState.value.estimatedRoutingFee): ULong {
        val cached = maxSendableLightningSats(fee)
        return if (amount > cached && lightningRepo.canSendWithSpark(amount.safe() + fee.safe())) amount else cached
    }

    private fun onPasteClick() {
        clearActiveContactPaymentContext()
        val data = context.getClipboardText()?.trim()
        if (data.isNullOrBlank()) {
            toast(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.wallet__send_clipboard_empty_title),
                description = context.getString(R.string.wallet__send_clipboard_empty_text),
            )
            return
        }
        launchScan(source = ScanSource.PASTE, data = data, routePubkyKeys = true)?.let { sendVisitScanJob = it }
    }

    private fun onScanClick() {
        clearActiveContactPaymentContext()
        setSendEffect(SendEffect.NavigateToScan)
    }

    fun onScanResult(
        data: String,
        startDelay: Duration = Duration.ZERO,
        routePubkyKeys: Boolean = false,
        contactPaymentContext: ContactPaymentContext? = null,
        allowPubkyAuth: Boolean = isMainScanner,
        suppressQuickPay: Boolean = false,
        fromSendScanner: Boolean = false,
    ) {
        val job = launchScan(
            source = ScanSource.SCAN_RESULT,
            data = data,
            startDelay = startDelay,
            routePubkyKeys = routePubkyKeys,
            contactPaymentContext = contactPaymentContext,
            allowPubkyAuth = allowPubkyAuth,
            suppressQuickPay = suppressQuickPay,
        )
        // A read from Send's own scanner (camera, NFC or Bluetooth) belongs to this Send visit.
        if (fromSendScanner) job?.let { sendVisitScanJob = it }
    }

    fun openContactPayment(
        paymentRequest: String,
        publicKey: String,
        privatePaymentContext: PrivatePaykitPaymentContext? = null,
        incomingPaymentRequest: PaykitPaymentRequest? = null,
        isInitialSubscriptionPayment: Boolean = false,
        selectedTags: ImmutableList<String> = persistentListOf(),
        endpoints: List<Endpoint> = emptyList(),
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        fromSendVisit: Boolean = false,
    ): Job? {
        val context = ContactPaymentContext(
            publicKey = publicKey,
            privatePaymentContext = privatePaymentContext,
            incomingPaymentRequest = incomingPaymentRequest,
            isInitialSubscriptionPayment = isInitialSubscriptionPayment,
            selectedTags = selectedTags,
            endpoints = endpoints,
        )
        return launchScan(
            source = ScanSource.SCAN_RESULT,
            data = paymentRequest,
            contactPaymentContext = context,
            allowPubkyAuth = false,
            walletGeneration = walletGeneration,
        ).also { job ->
            // A contact picked in Send belongs to that visit: closing Send cancels it, so it cannot reach QuickPay
            // in a later visit without the contact's confirmation
            if (fromSendVisit) job?.let { sendVisitScanJob = it }
        }
    }

    fun preserveContactPaymentContext(
        paymentHash: String,
        contactPaymentContext: ContactPaymentContext? = currentContactPaymentContext(),
    ) {
        synchronized(contactPaymentContextLock) {
            if (contactPaymentContext != null) {
                pendingContactPaymentContexts[paymentHash] = contactPaymentContext
                if (activeContactPaymentContext === contactPaymentContext) activeContactPaymentContext = null
            }
        }
    }

    private suspend fun handleScan(
        result: String,
        routePubkyKeys: Boolean,
        contactPaymentContext: ContactPaymentContext?,
        allowPubkyAuth: Boolean,
        suppressQuickPay: Boolean,
        walletGeneration: Long?,
    ) = withContext(bgDispatcher) {
        if (!canPrepareSend(walletGeneration)) {
            clearCancelledContactContext(contactPaymentContext)
            return@withContext
        }
        if (rejectPubkyAuthScan(result, allowPubkyAuth, contactPaymentContext)) return@withContext

        val input = normalizedScanInput(result, routePubkyKeys) ?: return@withContext

        if (contactPaymentContext == null && isUsdtPaymentInput(input.trim())) {
            handleUsdtPaymentInput(input.trim(), walletGeneration)
            return@withContext
        }

        val contactPaymentProfile = activeContactPaymentProfile()
        val incomingPaymentRequest = activeIncomingPaymentRequest()
        val isPaymentRequest = incomingPaymentRequest != null
        // always reset state on new scan
        if (!resetSendState(
                contactPaymentProfile = contactPaymentProfile,
                isPaymentRequest = isPaymentRequest,
                paymentRequestNote = incomingPaymentRequest?.note,
                isMerchantPaymentRequest = incomingPaymentRequest?.isMerchantRequest == true,
                isSubscriptionPayment = incomingPaymentRequest?.billingPeriod != null,
                isInitialSubscriptionPayment = synchronized(contactPaymentContextLock) {
                    activeContactPaymentContext?.isInitialSubscriptionPayment == true
                },
                incomingPaymentRequestId = incomingPaymentRequest?.id,
                selectedTags = synchronized(contactPaymentContextLock) {
                    activeContactPaymentContext?.selectedTags ?: persistentListOf()
                },
                walletGeneration = walletGeneration,
            )
        ) {
            clearCancelledContactContext(contactPaymentContext)
            return@withContext
        }
        resetQuickPay()

        val fromMainScanner = isMainScanner
        if (
            contactPaymentContext != null &&
            (
                requiresPaykitAssetSelection(contactPaymentContext) ||
                    requiresPaykitServiceRoute(contactPaymentContext) ||
                    requiresPaykitSwapRoute(contactPaymentContext)
                )
        ) {
            openPaykitContactPayment(contactPaymentContext, fromMainScanner, suppressQuickPay, walletGeneration)
            return@withContext
        }

        SamRockSetupRequest.parse(input)?.let {
            handleSamRockSetup(it)
            return@withContext
        }

        if (SamRockSetupRequest.isProtocolUrl(input)) {
            handleInvalidSamRockSetup(input)
            return@withContext
        }

        if (PubkyAuthRequest.isProtocolUrl(input)) {
            clearActiveContactPaymentContext(
                failureReason = IncomingPaykitPaymentRequestFailureReason.InvalidPaymentTarget,
            )
            if (isPaykitUiEnabledFromSettings()) {
                handlePubkyAuth(input)
            } else {
                hideSheet()
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.other__scan_err_decoding),
                    description = context.getString(R.string.other__scan__error__generic),
                )
            }
            return@withContext
        }

        if (routePubkyKeys && isPaykitUiEnabledFromSettings()) {
            val route = resolvePastedPubkyRoute(
                input = input,
                ownPublicKey = pubkyRepo.publicKey.value,
                contacts = pubkyRepo.contacts.value,
                isPaykitEnabled = true,
            )

            if (route != null) {
                clearActiveContactPaymentContext(
                    failureReason = IncomingPaykitPaymentRequestFailureReason.InvalidPaymentTarget,
                )
                if (currentSheet.value is Sheet.Send) hideSheet()
                mainScreenEffect(MainScreenEffect.Navigate(route))
                if (route is Routes.ContactDetail) {
                    refreshContactPaykitLink(route.publicKey)
                }
                return@withContext
            }
        }

        // Decoding would contact an LNURL service that a hardware wallet cannot pay.
        if (activeHardwareWalletId != null && isAddresslessWithoutInvoice(input)) {
            rejectHardwarePaymentTarget()
            return@withContext
        }

        val scan = runSuspendCatching {
            check(!isRefusedScan(input)) { "Refused request the decoder reads through its LNURL fallback" }
            coreService.decode(input)
        }
            .onFailure {
                if (isPaymentRequest) {
                    Logger.error("Failed to decode incoming Paykit payment request target", context = TAG)
                } else {
                    val safeLogInput = SamRockSetupRequest.sanitizedDescription(input) ?: input
                    Logger.error("Failed to decode scan data: '$safeLogInput'", it, context = TAG)
                }
            }
            .onSuccess { logDecodedScan(it, isPaymentRequest) }
            .getOrNull()

        currentCoroutineContext().ensureActive()
        if (!canPrepareSend(walletGeneration)) {
            clearCancelledContactContext(contactPaymentContext)
            return@withContext
        }
        handleDecodedScan(scan, input, fromMainScanner, suppressQuickPay, walletGeneration)
    }

    private fun normalizedScanInput(result: String, routePubkyKeys: Boolean): String? {
        return if (routePubkyKeys && PubkyContactLink.matches(result.toUri())) {
            PubkyContactLink.publicKey(result.toUri()) ?: run {
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.other__scan_err_decoding),
                    description = context.getString(R.string.other__scan__error__generic),
                )
                return null
            }
        } else {
            result.removeLightningSchemes()
        }
    }

    private suspend fun handleUsdtPaymentInput(input: String, walletGeneration: Long?) {
        if (!canPrepareSend(walletGeneration)) return
        val request = if (Env.isUsdtEnabled && activeHardwareWalletId == null && !usdtRepo.isSendPresented) {
            parseUsdtPaymentRequest(input).getOrNull()
        } else {
            null
        }
        if (request == null) {
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__qr_error_header),
                description = context.getString(R.string.other__qr_error_text),
            )
            return
        }
        if (!isUsdtEnabled.value) {
            requestUsdtEnable { handleUsdtPaymentInput(input, walletGeneration) }
            return
        }
        val amount = request.amount?.let { PaykitAmount(PaykitAsset.USDT, it).value }.orEmpty()
        hideSheet()
        mainScreenEffect(MainScreenEffect.Navigate(Routes.UsdtPayment(request.recipient, amount))) {
            canPrepareSend(walletGeneration)
        }
    }

    private fun requiresPaykitSwapRoute(payment: ContactPaymentContext): Boolean {
        if (!pubkySwapsRouteRepo.isEnabled || payment.incomingPaymentRequest != null) return false
        if (payment.endpoints.isEmpty() || !payment.endpoints.all { it.methodId.isOnchain }) return false
        val balances = walletRepo.balanceState.value
        return balances.onchainAmountCapSats <= Defaults.dustLimit.toULong() && balances.maxSendLightningSats > 0uL
    }

    /** Any on-chain endpoint lets Spark pay an amount the contact's Lightning endpoints or Savings can't. */
    private fun requiresPaykitServiceRoute(payment: ContactPaymentContext): Boolean {
        if (!paykitRouteRepo.canRouteThroughSpark) return false
        return payment.endpoints.any { it.methodId.isOnchain }
    }

    private fun requiresPaykitAssetSelection(payment: ContactPaymentContext): Boolean =
        payment.endpoints.isNotEmpty() && (
            payment.endpoints.any { it.methodId == MethodId.UsdtArbitrum } ||
                payment.incomingPaymentRequest?.let {
                    it.amount.asset != PaykitAsset.BTC || it.pricing.conversion != null
                } == true
            )

    private fun logDecodedScan(scan: Scanner, isPaymentRequest: Boolean) {
        if (isPaymentRequest) {
            Logger.info("Decoded incoming Paykit payment request target", context = TAG)
        } else {
            Logger.info("Handling decoded scan data: $scan", context = TAG)
        }
    }

    private suspend fun handleDecodedScan(
        scan: Scanner?,
        input: String,
        fromMainScanner: Boolean,
        suppressQuickPay: Boolean,
        walletGeneration: Long?,
    ) {
        requireCurrentPaymentPreparation(walletGeneration)
        if (activeHardwareWalletId != null && scan != null && scan !is Scanner.OnChain) {
            rejectHardwarePaymentTarget()
            return
        }

        when (scan) {
            is Scanner.OnChain -> onScanOnchain(
                scan.invoice,
                input,
                fromMainScanner,
                suppressQuickPay,
                walletGeneration
            )
            is Scanner.Lightning -> onScanLightning(
                scan.invoice,
                input,
                fromMainScanner,
                suppressQuickPay,
                walletGeneration
            )
            is Scanner.LnurlPay -> onScanLnurlPay(scan.data, fromMainScanner, suppressQuickPay, walletGeneration)
            is Scanner.LnurlWithdraw -> handleNonPaymentScan { onScanLnurlWithdraw(scan.data, fromMainScanner) }
            is Scanner.LnurlAuth -> handleNonPaymentScan { onScanLnurlAuth(scan.data, fromMainScanner) }
            is Scanner.LnurlChannel, is Scanner.NodeId -> handleNonPaymentScan { onScanUnsupportedConnection() }
            else -> {
                val hasIncomingPaymentRequest = clearIncomingPaymentRequestTarget()
                val logMessage = if (hasIncomingPaymentRequest) {
                    "Received unhandled incoming Paykit payment request target"
                } else if (scan == null) {
                    "Failed to decode scan data"
                } else {
                    "Received unhandled scan data '$scan'"
                }
                Logger.warn(
                    logMessage,
                    context = TAG,
                )
                if (hasIncomingPaymentRequest) return
                if (scan == null && input.trim().startsWith("bitcoin:", ignoreCase = true)) {
                    toast(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.other__scan_err_decoding),
                        description = context.getString(R.string.other__scan__error__generic),
                        testTag = "InvalidAddressToast",
                    )
                    return
                }
                toast(
                    type = Toast.ToastType.WARNING,
                    title = context.getString(R.string.other__qr_error_header),
                    description = context.getString(R.string.other__qr_error_text),
                )
            }
        }
    }

    private suspend fun handleSamRockSetup(setup: SamRockSetupRequest) {
        clearActiveContactPaymentContext(
            failureReason = IncomingPaykitPaymentRequestFailureReason.InvalidPaymentTarget,
        )

        if (!setup.requestsBitcoinOnchain) {
            hideSheet()
            toast(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.btcpay__unsupported_title),
                description = context.getString(R.string.btcpay__unsupported_text),
                testTag = "BTCPayUnsupportedToast",
            )
            return
        }

        showSheet(Sheet.BTCPayConnection(setup))
    }

    private suspend fun handleInvalidSamRockSetup(input: String) {
        clearActiveContactPaymentContext(
            failureReason = IncomingPaykitPaymentRequestFailureReason.InvalidPaymentTarget,
        )
        hideSheet()
        val descriptionRes = when {
            SamRockSetupRequest.isPublicHttpProtocolUrl(input) -> R.string.btcpay__unsupported_http_text
            else -> R.string.btcpay__invalid_link_text
        }
        toast(
            type = Toast.ToastType.WARNING,
            title = context.getString(R.string.btcpay__unsupported_title),
            description = context.getString(descriptionRes),
            testTag = "BTCPayInvalidSetupToast",
        )
    }

    private suspend fun handleNonPaymentScan(action: suspend () -> Unit) {
        clearActiveContactPaymentContext(
            failureReason = IncomingPaykitPaymentRequestFailureReason.InvalidPaymentTarget,
        )
        action()
    }

    fun clearActiveContactPaymentContext(retryIncomingRequest: Boolean = true) =
        clearActiveContactPaymentContext(
            failureReason = IncomingPaykitPaymentRequestFailureReason.ResolutionFailed,
            retryIncomingRequest = retryIncomingRequest,
        )

    private fun clearIncomingPaymentRequestTarget(
        failureReason: IncomingPaykitPaymentRequestFailureReason =
            IncomingPaykitPaymentRequestFailureReason.InvalidPaymentTarget,
    ): Boolean {
        val hasIncomingPaymentRequest = activeIncomingPaymentRequest() != null
        val shouldHideSheet = !hasIncomingPaymentRequest ||
            currentSheet.value is Sheet.Send && paymentRequestPreparation.value == null
        clearActiveContactPaymentContext(failureReason = failureReason)
        if (shouldHideSheet) hideSheet()
        return hasIncomingPaymentRequest
    }

    private fun clearActiveContactPaymentContext(
        failureReason: IncomingPaykitPaymentRequestFailureReason,
        retryIncomingRequest: Boolean = true,
    ) {
        isSubmittingPaymentRequest = false
        uncertainOnchainPaymentRequestId = null
        // A closed send never takes a late Spark settlement onto the next one.
        uncertainSparkWithdrawal = null
        val interruptedRequest = synchronized(contactPaymentContextLock) {
            val request = activeContactPaymentContext?.incomingPaymentRequest
            if (request != null && !retryIncomingRequest) completePaymentRequestPresentation(request)
            activeContactPaymentContext = null
            preparedContactPaymentContext = null
            request
        }
        if (interruptedRequest == null) return
        paymentRequestPreparation.value?.takeIf { it.request.id == interruptedRequest.id }?.let {
            finishPaymentRequestPreparation(it)
        }

        if (!retryIncomingRequest) {
            paymentRequestPresentationGeneration++
            if (requestedPaymentRequestId.value == interruptedRequest.id) {
                clearRequestedPaymentRequest()
            }
            clearPaymentRequestPresentationRetry(interruptedRequest.id)
            return
        }

        if (
            requestedPaymentRequestId.value == interruptedRequest.id ||
            paykitPaymentRequestRepo.automaticPendingRequests().any { it.id == interruptedRequest.id }
        ) {
            deferPaymentRequestPresentation(interruptedRequest, failureReason)
        }
    }

    private suspend fun rejectPubkyAuthScan(
        input: String,
        allowPubkyAuth: Boolean,
        contactPaymentContext: ContactPaymentContext?,
    ): Boolean {
        val unwrappedInput = input.removeLightningSchemes()
        if (!PubkyAuthRequest.isProtocolUrl(unwrappedInput)) return false
        if (allowPubkyAuth && input == unwrappedInput) return false
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.other__qr_error_header),
            description = context.getString(R.string.other__qr_error_text),
        )
        clearRejectedContactPaymentContext(contactPaymentContext)
        return true
    }

    private suspend fun clearRejectedContactPaymentContext(context: ContactPaymentContext?) {
        if (context == null) return
        synchronized(contactPaymentContextLock) {
            if (activeContactPaymentContext != context) return
            activeContactPaymentContext = null
            preparedContactPaymentContext = null
        }
        context.incomingPaymentRequest?.let { markIncomingPaymentRequestPresented(it) }
    }

    private suspend fun markIncomingPaymentRequestPresented(request: PaykitPaymentRequest) {
        paymentRequestPresentationGeneration++
        if (requestedPaymentRequestId.value == request.id) {
            clearRequestedPaymentRequest()
        }
        clearPaymentRequestPresentationRetry(request.id)
        paykitPaymentRequestRepo.markPresented(request)
    }

    private fun clearCancelledContactContext(context: ContactPaymentContext?) {
        if (context == null) return
        synchronized(contactPaymentContextLock) {
            if (activeContactPaymentContext !== context) return
            activeContactPaymentContext = null
            preparedContactPaymentContext = null
        }
    }

    private fun setActiveContactPaymentContext(context: ContactPaymentContext?) {
        synchronized(contactPaymentContextLock) {
            if (activeContactPaymentContext != context) preparedContactPaymentContext = null
            activeContactPaymentContext = context
        }
    }

    private fun prepareContactPaymentContextForScan(
        input: String,
        allowPubkyAuth: Boolean,
        context: ContactPaymentContext?,
    ) {
        val preservesExistingContext = PubkyAuthRequest.isProtocolUrl(input) && !allowPubkyAuth && context == null
        if (!preservesExistingContext) setActiveContactPaymentContext(context)
    }

    private fun clearPendingContactPaymentContext(paymentHash: String) {
        synchronized(contactPaymentContextLock) {
            pendingContactPaymentContexts.remove(paymentHash)
        }
    }

    private fun hasActiveContactPaymentContext() = synchronized(contactPaymentContextLock) {
        activeContactPaymentContext != null
    }

    private fun currentContactPaymentContext() = synchronized(contactPaymentContextLock) { activeContactPaymentContext }

    private fun activeContactPaymentPublicKey() = synchronized(contactPaymentContextLock) {
        activeContactPaymentContext?.publicKey
    }

    private fun activeIncomingPaymentRequest() = synchronized(contactPaymentContextLock) {
        activeContactPaymentContext?.incomingPaymentRequest
    }

    private fun activeContactPaymentProfile(): PubkyProfile? {
        val publicKey = activeContactPaymentPublicKey() ?: return null
        return pubkyRepo.contacts.value.firstOrNull {
            PubkyPublicKeyFormat.matches(it.publicKey, publicKey)
        } ?: PubkyProfile.placeholder(publicKey)
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun onScanOnchain(
        invoice: OnChainInvoice,
        scanResult: String,
        fromMainScanner: Boolean,
        suppressQuickPay: Boolean,
        walletGeneration: Long?,
    ) {
        requireCurrentPaymentPreparation(walletGeneration)
        val validation = runSuspendCatching { coreService.validateBitcoinAddress(invoice.address) }
        requireCurrentPaymentPreparation(walletGeneration)
        val validatedAddress = validation.getOrElse {
            if (clearIncomingPaymentRequestTarget()) return
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__scan_err_decoding),
                description = context.getString(R.string.wallet__error_invalid_bitcoin_address),
                testTag = "InvalidAddressToast",
            )
            return
        }

        if (NetworkValidationHelper.isNetworkMismatch(validatedAddress.network.toNetwork(), Env.network)) {
            if (clearIncomingPaymentRequestTarget()) return
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__scan_err_decoding),
                description = context.getString(R.string.other__scan__error__generic),
                testTag = "InvalidAddressToast",
            )
            return
        }
        val hardwareWalletId = activeHardwareWalletId
        // With no amount the next screen is Amount, so it opens on the cached estimate and the exact maximum, which
        // syncs the hardware wallet first, follows there instead of holding Continue for that sync.
        val defersHardwareMax = hardwareWalletId != null && invoice.amountSatoshis == 0uL &&
            activeIncomingPaymentRequest() == null
        val hardwareEstimate = hardwareWalletId?.takeIf { defersHardwareMax }
            ?.let { hardwareEstimatedAvailable(it, _sendUiState.value.speed) }
        // A zero estimate composes the exact maximum here, so Amount opens on it and needs no refresh.
        val refreshesHardwareMax = hardwareEstimate != null && hardwareEstimate > 0uL
        val selectedMaxSendOnchain = if (hardwareWalletId != null && defersHardwareMax) {
            hardwareEstimate?.takeIf { it > 0uL }
                ?: hardwareMaxSpendable(hardwareWalletId, invoice.address, _sendUiState.value.speed, walletGeneration)
        } else if (hardwareWalletId != null) {
            hardwareMaxSpendable(hardwareWalletId, invoice.address, _sendUiState.value.speed, walletGeneration)
        } else {
            walletRepo.balanceState.value.onchainAmountCapSats
        }
        var maxSendOnchain = maxSendOnchainWithRetainedRetry(
            maximumAvailableOnchainSats(selectedMaxSendOnchain, hardwareWalletId),
            hardwareWalletId,
            invoice.address,
            invoice.amountSatoshis,
        )

        val incomingPaymentRequest = activeIncomingPaymentRequest()
        var hasOpenQuickPay = false
        val lnInvoice = if (hardwareWalletId == null) {
            extractViableLightningInvoice(invoice.params, walletGeneration) {
                hasOpenQuickPay = !hasActiveContactPaymentContext() && it.amountSatoshis > 0uL && it.hasOpenQuickPay()
                hasOpenQuickPay
            }?.takeIf {
                incomingPaymentRequest?.acceptsLightningInvoiceAmountSats(it.amountSatoshis) != false
            }
        } else {
            null
        }
        if (hasOpenQuickPay && lnInvoice != null) {
            // Still being paid over Lightning, so Savings is not offered: it would pay the code a second time
            onScanLightning(
                invoice = lnInvoice,
                scanResult = scanResult,
                fromMainScanner = fromMainScanner,
                suppressQuickPay = suppressQuickPay,
                walletGeneration = walletGeneration,
                hasOpenQuickPay = true,
            )
            return
        }
        var amount = incomingPaymentRequest?.payment(
            if (lnInvoice != null) MethodId.Bolt11 else PublicPaykitRepo.onchainMethodId(invoice.address),
            Clock.System.now()
        )?.amount?.atomic ?: lnInvoice?.amountSatoshis?.takeIf { it > 0uL } ?: invoice.amountSatoshis
        // Before the send state changes, so a request left during this wait leaves the current review as it was.
        // A request below the on-chain minimum is refused on its amount alone, without that wait.
        val isBelowRequestMinimum = incomingPaymentRequest != null && amount <= Defaults.dustLimit.toULong()
        val isBelowUriMinimum = incomingPaymentRequest == null && lnInvoice == null &&
            amount in 1uL..Defaults.dustLimit.toULong()
        if (lnInvoice == null && !isBelowRequestMinimum && !isBelowUriMinimum) {
            maxSendOnchain = liveMaxSendOnchain(
                cachedMax = maxSendOnchain,
                amountSats = invoice.amountSatoshis,
                hardwareWalletId = hardwareWalletId,
                walletGeneration = walletGeneration,
            )
        }
        _sendUiState.update {
            it.copy(
                address = invoice.address,
                addressInput = scanResult,
                isAddressInputValid = true,
                amount = amount,
                isUnified = hardwareWalletId == null && lnInvoice != null &&
                    amount <= maxSendOnchain && maxSendOnchain > 0u,
                decodedInvoice = lnInvoice,
                payMethod = if (hardwareWalletId != null) {
                    SendMethod.ONCHAIN
                } else {
                    lnInvoice?.let { SendMethod.LIGHTNING } ?: SendMethod.ONCHAIN
                },
                hardwareWalletId = hardwareWalletId,
                hardwareAvailableSats = selectedMaxSendOnchain.takeIf { hardwareWalletId != null } ?: 0uL,
                fixedOnchainAmount = invoice.amountSatoshis.takeIf { it > 0uL && incomingPaymentRequest == null },
            )
        }
        updateCanSwitchWallet()

        if (incomingPaymentRequest != null) {
            if (lnInvoice != null) {
                waitForUsableChannels(walletGeneration)
                val onchainAmount = incomingPaymentRequest.payment(
                    PublicPaykitRepo.onchainMethodId(invoice.address),
                    Clock.System.now()
                ).amount.atomic
                if (!lightningRepo.canSend(amount) && onchainAmount <= maxSendOnchain) {
                    amount = onchainAmount
                    _sendUiState.update { it.copy(payMethod = SendMethod.ONCHAIN, amount = onchainAmount) }
                }
            }
            if (_sendUiState.value.payMethod == SendMethod.ONCHAIN && amount <= Defaults.dustLimit.toULong()) {
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.wallet__lnurl_pay__error_min__title),
                    description = context.getString(R.string.wallet__lnurl_pay__error_min__description)
                        .replace("{amount}", formatMoneyValue(Defaults.dustLimit.toULong().safe() + 1uL.safe())),
                    testTag = "PaymentRequestAmountTooLowToast",
                )
                clearActiveContactPaymentContext(retryIncomingRequest = false)
                return
            }
            if (
                !validateAmount(amount) &&
                _sendUiState.value.payMethod == SendMethod.ONCHAIN &&
                _sendUiState.value.hardwareWalletId == null
            ) {
                selectHardwareFundingSourceForAmount(amount, walletGeneration)
            }
            if (!validateAmount(amount)) {
                val isLightning = _sendUiState.value.payMethod == SendMethod.LIGHTNING
                val maxSendable = if (isLightning) {
                    walletRepo.balanceState.value.maxSendLightningSats
                } else {
                    maxSendOnchain
                }
                val shortfall = amount.safe() - maxSendable.safe()
                if (isLightning) {
                    toast(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.other__pay_insufficient_spending),
                        description = context.getString(R.string.other__pay_insufficient_spending_amount_description)
                            .replace("{amount}", formatMoneyValue(shortfall)),
                    )
                } else {
                    toastInsufficientSavings(_sendUiState.value.hardwareWalletId, shortfall)
                }
                clearActiveContactPaymentContext(retryIncomingRequest = false)
                return
            }

            _sendUiState.update { it.copy(isAmountInputValid = validateAmount(amount)) }
            navigateToSendRoute(fromMainScanner, SendRoute.Confirm, SendEffect.NavigateToConfirm, walletGeneration)
            refreshOnchainSendIfNeeded(walletGeneration)
            estimateLightningRoutingFeesIfNeeded(walletGeneration)
            return
        }

        val lnAmountSats = lnInvoice?.amountSatoshis ?: 0u
        if (lnAmountSats > 0u) {
            Logger.info("Found amount in unified invoice, checking QuickPay conditions", context = TAG)

            val quickPayHandled = handleQuickPayIfApplicable(
                amountSats = lnAmountSats,
                invoice = lnInvoice,
                onchainAddress = invoice.address,
                fromMainScanner = fromMainScanner,
                suppressQuickPay = suppressQuickPay,
                walletGeneration = walletGeneration,
            )
            if (quickPayHandled) return
            _sendUiState.update { it.copy(isAmountInputValid = true) }

            navigateToSendRoute(fromMainScanner, SendRoute.Confirm, SendEffect.NavigateToConfirm, walletGeneration)
            refreshOnchainSendIfNeeded(walletGeneration)
            estimateLightningRoutingFeesIfNeeded(walletGeneration)
            return
        }

        // Refused on its amount alone, before Savings it skipped the wait for
        if (isBelowUriMinimum && routeOnchainInvoiceAmount(amount, fromMainScanner, walletGeneration)) return

        // Check on-chain balance before proceeding to amount screen
        if (maxSendOnchain == 0uL && _sendUiState.value.payMethod == SendMethod.ONCHAIN) {
            if (hardwareWalletId == null && hasOwnLightningInvoice(invoice.params, walletGeneration)) {
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.other__pay_self_invoice_title),
                    description = context.getString(R.string.other__pay_self_invoice_description),
                    testTag = "SelfPaymentToast",
                )
                clearActiveContactPaymentContext()
                return
            }
            toastInsufficientSavings(_sendUiState.value.hardwareWalletId)
            clearActiveContactPaymentContext()
            return
        }

        // Check if on-chain invoice amount exceeds available balance
        if (
            invoice.amountSatoshis > 0uL &&
            invoice.amountSatoshis > maxSendOnchain &&
            _sendUiState.value.payMethod == SendMethod.ONCHAIN
        ) {
            val shortfall = invoice.amountSatoshis - maxSendOnchain
            toastInsufficientSavings(_sendUiState.value.hardwareWalletId, shortfall)
            clearActiveContactPaymentContext()
            return
        }

        if (amount > 0u && routeOnchainInvoiceAmount(amount, fromMainScanner, walletGeneration)) return

        Logger.info(
            when (amount > 0u) {
                true -> "Found amount in invoice, proceeding to edit amount"
                else -> "No amount found in invoice, proceeding to enter amount"
            },
            context = TAG,
        )

        navigateToSendRoute(fromMainScanner, SendRoute.Amount, SendEffect.NavigateToAmount, walletGeneration)
        // Outside the scan job, so the scan ends when Amount opens and a later Continue is not taken as a duplicate.
        if (hardwareWalletId != null && refreshesHardwareMax) {
            launchHardwareAvailableRefresh(hardwareWalletId, invoice.address, walletGeneration)
        }
    }

    private fun launchHardwareAvailableRefresh(walletId: String, address: String, walletGeneration: Long?) {
        hardwareAvailableRefresh?.cancel()
        hardwareAvailableRefresh = viewModelScope.launch {
            refreshHardwareAvailable(walletId, address, walletGeneration)
        }
    }

    private suspend fun refreshHardwareAvailable(walletId: String, address: String, walletGeneration: Long?) {
        val speed = _sendUiState.value.speed
        val available = hardwareMaxSpendable(walletId, address, speed, walletGeneration)

        // A speed change composes its own maximum, so a result for the old speed is dropped.
        fun SendUiState.isSameTarget() = hardwareWalletId == walletId && this.address == address && this.speed == speed
        _sendUiState.update {
            if (!it.isSameTarget()) return@update it
            it.copy(
                hardwareAvailableSats = available,
                amount = if (it.isHardwareMax) available else it.amount,
            )
        }
        _sendUiState.update {
            if (!it.isSameTarget()) return@update it
            it.copy(isAmountInputValid = validateAmount(it.amount))
        }
    }

    /**
     * The payee set the amount, so it opens Confirm and never Amount. Returns false only when the
     * request is paid another way. Manual coin selection opens the picker from the swipe.
     */
    private suspend fun routeOnchainInvoiceAmount(
        amount: ULong,
        fromMainScanner: Boolean,
        walletGeneration: Long?,
    ): Boolean {
        if (_sendUiState.value.payMethod != SendMethod.ONCHAIN || hasActiveContactPaymentContext()) return false
        if (amount <= Defaults.dustLimit.toULong()) {
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.wallet__lnurl_pay__error_min__title),
                description = context.getString(R.string.wallet__lnurl_pay__error_min__description)
                    .replace("{amount}", formatMoneyValue(Defaults.dustLimit.toULong().safe() + 1uL.safe())),
                testTag = "AmountTooLowToast",
            )
            return true
        }
        // Savings cannot cover it but a hardware wallet can, so pay from that instead of opening Amount.
        // The balance check above counts raw hardware balances, so no wallet may cover it once fees are taken.
        if (
            !validateAmount(amount) &&
            _sendUiState.value.hardwareWalletId == null &&
            !selectHardwareFundingSourceForAmount(amount, walletGeneration)
        ) {
            toastInsufficientSavings(_sendUiState.value.hardwareWalletId)
            clearActiveContactPaymentContext()
            return true
        }
        if (!validateAmount(amount)) return false
        requireCurrentPaymentPreparation(walletGeneration)
        // A failed estimate has shown its error; the user stays where the scan started.
        if (!prepareHardwareSendFee()) return true
        requireCurrentPaymentPreparation(walletGeneration)

        Logger.info("Found payable amount in invoice, proceeding to confirm", context = TAG)
        _sendUiState.update { it.copy(isAmountInputValid = true) }
        navigateToSendRoute(fromMainScanner, SendRoute.Confirm, SendEffect.NavigateToConfirm, walletGeneration)
        refreshOnchainSendIfNeeded(walletGeneration)
        return true
    }

    private suspend fun hardwareMaxSpendable(
        walletId: String,
        address: String,
        speed: TransactionSpeed,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
    ): ULong {
        requireCurrentPaymentPreparation(walletGeneration)
        val satsPerVByte = hardwareSatsPerVByte(speed)
        return hwWalletRepo.maxSpendableFunding(
            walletId = walletId,
            address = address,
            satsPerVByte = satsPerVByte,
        ).also { requireCurrentPaymentPreparation(walletGeneration) }.getOrElse {
            hardwareEstimatedAvailable(walletId, speed)
        }
    }

    private fun hardwareEstimatedAvailable(
        walletId: String,
        speed: TransactionSpeed,
        feeRates: FeeRates? = _sendUiState.value.feeRates,
    ): ULong {
        val balance = hwWalletRepo.wallets.value.find { it.id == walletId }?.fundingBalanceSats ?: 0uL
        val reserve = HW_SEND_FALLBACK_TX_VBYTES.safe() * hardwareSatsPerVByte(speed, feeRates).safe()
        return balance.safe() - reserve.safe()
    }

    private fun hardwareSatsPerVByte(
        speed: TransactionSpeed,
        feeRates: FeeRates? = _sendUiState.value.feeRates,
    ): ULong =
        feeRates
            ?.getSatsPerVByteFor(speed)
            ?.toULong()
            ?.takeIf { it > 0uL }
            ?: HW_SEND_FALLBACK_SATS_PER_VBYTE

    private fun maximumHardwareFundingBalanceSats(): ULong =
        hwWalletRepo.wallets.value.maxOfOrNull { it.fundingBalanceSats } ?: 0uL

    /**
     * Savings from the last run can predate a deposit, so until they synced in this run a refusal waits for a sync, for
     * [SAVINGS_SYNC_WAIT] at most, instead of turning the recipient away. While the wallet opens or catches up it can
     * spend nothing yet, so then it waits until that ended or failed, or the user closed the wait. A hardware wallet
     * reads its own balance.
     */
    private suspend fun liveMaxSendOnchain(
        cachedMax: ULong,
        amountSats: ULong,
        hardwareWalletId: String?,
        walletGeneration: Long?,
    ): ULong {
        if (hardwareWalletId != null) return cachedMax
        // Re-read: a Lightning check before this one can have waited while the savings were published
        fun currentMax() = maximumAvailableOnchainSats(walletRepo.balanceState.value.onchainAmountCapSats, null)
        fun refuses() = currentMax().let { it == 0uL || amountSats > it }
        if (refuses() && onchainReadiness.state.value.let { it.isOpening || it.isCatchingUp }) {
            showingSavingsWait {
                awaitSavingsCaughtUp()
                // Nothing opens over the lock screen
                _isAuthenticated.first { it }
                walletRepo.syncBalances()
            }
            requireCurrentPaymentPreparation(walletGeneration)
        }
        val canBeOld = walletRepo.savingsSyncedAt.value == null && !onchainReadiness.state.value.isCatchingUp
        if (!refuses() || !canBeOld) return currentMax()
        showingNodeWait {
            withTimeoutOrNull(SAVINGS_SYNC_WAIT) {
                onchainStarter.sync(OnchainSyncReason.SEND_REFUSED).onSuccess { walletRepo.syncBalances() }
            }
        }
        requireCurrentPaymentPreparation(walletGeneration)
        return currentMax()
    }

    /**
     * Waits while the wallet opens and catches up. Returns also when it cannot be opened, a sync failed or the network
     * went away. The savings then still refuse the payment.
     */
    private suspend fun awaitSavingsCaughtUp() = coroutineScope {
        val waiting = launch {
            var error: Throwable?
            do {
                val state = onchainReadiness.state.first { !it.isOpening && !it.isScanRunning }
                if (!state.isCatchingUp) return@launch
                error = onchainStarter.sync(OnchainSyncReason.SEND_REFUSED).exceptionOrNull()
                // No sync runs beside a scan, nor in a wallet that takes long to open
                val isTooEarly = error is OnchainScanRunning || error is OnchainWalletNotOpen
                if (isTooEarly) delay(SAVINGS_SYNC_POLL)
            } while (isTooEarly)
            if (error == null) onchainReadiness.state.first { !it.isCatchingUp || it.isLastSyncFailed }
        }
        val watching = launch {
            onchainReadiness.state.first { it.isOffline && !it.isOpening }
            waiting.cancel()
        }
        waiting.join()
        watching.cancel()
    }

    private fun maximumAvailableOnchainSats(selectedMax: ULong, hardwareWalletId: String?): ULong =
        if (hardwareWalletId == null) maxOf(selectedMax, maximumHardwareFundingBalanceSats()) else selectedMax

    private fun rejectHardwarePaymentTarget() {
        if (activeIncomingPaymentRequest() == null) {
            toast(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.hardware__send_onchain_only_title),
                description = context.getString(hardwareOnchainOnlyTextRes()),
            )
        }
        clearActiveContactPaymentContext(
            failureReason = IncomingPaykitPaymentRequestFailureReason.PaymentTargetNotRoutable,
        )
    }

    private suspend fun openPaykitContactPayment(
        payment: ContactPaymentContext,
        fromMainScanner: Boolean,
        suppressQuickPay: Boolean,
        walletGeneration: Long?,
    ) {
        requireCurrentPaymentPreparation(walletGeneration)
        if (activeHardwareWalletId == null) {
            openPaykitEndpoints(payment, fromMainScanner, walletGeneration)
            return
        }
        val endpoint = payment.endpoints.firstOrNull { it.methodId.isOnchain }
        if (endpoint == null) {
            rejectHardwarePaymentTarget()
            return
        }
        handleDecodedScan(
            coreService.decode(endpoint.paymentRequest),
            endpoint.paymentRequest,
            fromMainScanner,
            suppressQuickPay,
            walletGeneration,
        )
    }

    private fun List<SendFundingSource>.nextAfter(selected: SendFundingSource): SendFundingSource {
        val selectedIndex = indexOf(selected)
        return this[(selectedIndex + 1) % size]
    }

    private fun fundingOptions(state: SendUiState): ImmutableList<SendFundingOption> {
        val enabled = availableFundingSources(state)
        return buildList {
            add(SendFundingOption(SendFundingSource.Savings, enabled = SendFundingSource.Savings in enabled))
            add(SendFundingOption(SendFundingSource.Spending, enabled = SendFundingSource.Spending in enabled))
            hwWalletRepo.wallets.value.forEach { wallet ->
                val source = SendFundingSource.Hardware(wallet.id)
                add(
                    SendFundingOption(
                        source = source,
                        name = wallet.name,
                        balance = wallet.fundingBalanceSats,
                        enabled = source in enabled,
                        transportType = wallet.transportType,
                        isConnected = wallet.isConnected,
                    )
                )
            }
            if (isUsdtEnabled.value || state.paykitUsesUsdt) {
                add(SendFundingOption(SendFundingSource.Usdt, enabled = SendFundingSource.Usdt in enabled))
            }
        }.toImmutableList()
    }

    private fun availableFundingSources(state: SendUiState): List<SendFundingSource> = buildList {
        if (state.isRetainedHardwarePayment) {
            state.hardwareWalletId?.let { add(SendFundingSource.Hardware(it)) }
            return@buildList
        }
        if (activeIncomingPaymentRequest()?.let { paykitUsdtPayments.hasBinding(it.id) } == true) {
            if (state.usdtRecipient != null) add(SendFundingSource.Usdt)
            return@buildList
        }
        if (state.usdtRecipient != null) add(SendFundingSource.Usdt)
        if (
            state.isUnified || state.decodedInvoice != null || state.lnurl is LnurlParams.LnurlPay ||
            state.paykitSwapRoute != null || state.paykitRoute?.offersSparkLeg == true
        ) {
            add(
                SendFundingSource.Spending
            )
        }
        if (state.address.isNotEmpty()) {
            add(SendFundingSource.Savings)
            hwWalletRepo.wallets.value.forEach { wallet ->
                if (wallet.fundingBalanceSats > 0uL || wallet.id == state.hardwareWalletId) {
                    add(SendFundingSource.Hardware(wallet.id))
                }
            }
        }
    }

    private fun SendUiState.paykitMethod(
        source: SendFundingSource = selectedFundingSource(),
    ): MethodId = when (source) {
        SendFundingSource.Usdt -> MethodId.UsdtArbitrum
        SendFundingSource.Spending -> routedPaykitRoute?.serviceLeg?.let { MethodId.fromRawValue(it.endpoint.methodId) }
            ?: when {
                lnurl is LnurlParams.LnurlPay -> MethodId.Lnurl
                // With no Lightning payment to make, Spending funds the Spark leg to the on-chain endpoint, so it takes
                // that endpoint's price before the router picks the leg.
                decodedInvoice == null && paykitRoute?.offersSparkLeg == true && address.isNotEmpty() ->
                    PublicPaykitRepo.onchainMethodId(address)
                else -> MethodId.Bolt11
            }
        SendFundingSource.Savings, is SendFundingSource.Hardware -> PublicPaykitRepo.onchainMethodId(address)
    }

    private fun SendUiState.selectedFundingSource(): SendFundingSource = when {
        paykitUsesUsdt -> SendFundingSource.Usdt
        hardwareWalletId != null -> SendFundingSource.Hardware(hardwareWalletId)
        payMethod == SendMethod.LIGHTNING -> SendFundingSource.Spending
        else -> SendFundingSource.Savings
    }

    private fun rejectExpiredInvoiceScan() {
        if (clearIncomingPaymentRequestTarget()) return
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.other__scan_err_decoding),
            description = context.getString(R.string.other__scan__error__expired),
            testTag = "ExpiredLightningToast",
        )
    }

    private suspend fun onScanLightning(
        invoice: LightningInvoice,
        scanResult: String,
        fromMainScanner: Boolean,
        suppressQuickPay: Boolean,
        walletGeneration: Long?,
        hasOpenQuickPay: Boolean? = null,
    ) {
        requireCurrentPaymentPreparation(walletGeneration)
        // A rescan of a payment QuickPay still tracks only replays its status, which needs neither the node nor its
        // channels, so it skips the waits. Its invoice can have expired since, which does not end a payment in flight.
        // This wallet is paying it, so it is not the wallet's own invoice either, and the node id that check waits for
        // on a cold start is not needed.
        val replaysOpenQuickPay = hasOpenQuickPay ?: invoice.hasOpenQuickPay()
        requireCurrentPaymentPreparation(walletGeneration)
        if (invoice.isExpired && !replaysOpenQuickPay) {
            rejectExpiredInvoiceScan()
            return
        }

        val isOwnInvoice = !replaysOpenQuickPay && invoice.isOwnInvoice()
        requireCurrentPaymentPreparation(walletGeneration)
        if (isOwnInvoice) {
            rejectOwnInvoiceScan()
            return
        }

        val incomingPaymentRequest = activeIncomingPaymentRequest()
        if (incomingPaymentRequest?.acceptsLightningInvoiceAmountSats(invoice.amountSatoshis) == false) {
            rejectMismatchedPaymentRequest()
            return
        }

        val amount = incomingPaymentRequest?.let {
            runCatching {
                it.payment(MethodId.Bolt11, Clock.System.now()).amount.atomic
            }.getOrNull()
        } ?: invoice.amountSatoshis

        if (replaysOpenQuickPay) {
            // Read once: if the tracked payment ends meanwhile, this stays its replay and never sends a new payment
            val quickPayHandled = handleQuickPayIfApplicable(
                amountSats = amount,
                invoice = invoice,
                hasOpenQuickPay = true,
                fromMainScanner = fromMainScanner,
                suppressQuickPay = suppressQuickPay,
                walletGeneration = walletGeneration,
            )
            if (quickPayHandled) return
            if (invoice.isExpired) {
                rejectExpiredInvoiceScan()
                return
            }
        }

        // Checked before QuickPay, which pays without review
        waitForUsableChannels(walletGeneration, amount.coerceAtLeast(1u))
        val canSend = lightningRepo.canSend(amount)
        requireCurrentPaymentPreparation(walletGeneration)
        if (canSend && !replaysOpenQuickPay) {
            val quickPayHandled = handleQuickPayIfApplicable(
                amountSats = amount,
                invoice = invoice,
                fromMainScanner = fromMainScanner,
                suppressQuickPay = suppressQuickPay,
                walletGeneration = walletGeneration,
            )
            if (quickPayHandled) return
        }
        if (!canSend) {
            val maxSendLightning = walletRepo.balanceState.value.maxSendLightningSats
            val shortfall = amount.safe() - maxSendLightning.safe()
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__pay_insufficient_spending),
                description = context.getString(R.string.other__pay_insufficient_spending_amount_description)
                    .replace("{amount}", formatMoneyValue(shortfall)),
                testTag = "InsufficientSpendingToast",
            )
            clearActiveContactPaymentContext(retryIncomingRequest = false)
            hideSheet()
            return
        }

        _sendUiState.update {
            it.copy(
                amount = amount,
                addressInput = scanResult,
                isAddressInputValid = true,
                isAmountInputValid = true,
                decodedInvoice = invoice,
                payMethod = SendMethod.LIGHTNING,
            )
        }

        if (amount > 0uL) {
            Logger.info("Found amount in invoice, proceeding with payment", context = TAG)

            navigateToSendRoute(fromMainScanner, SendRoute.Confirm, SendEffect.NavigateToConfirm, walletGeneration)
            estimateLightningRoutingFeesIfNeeded(walletGeneration)
            return
        }
        Logger.info("No amount found in invoice, proceeding to enter amount", context = TAG)

        navigateToSendRoute(fromMainScanner, SendRoute.Amount, SendEffect.NavigateToAmount, walletGeneration)
    }

    private fun rejectOwnInvoiceScan() {
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.other__pay_self_invoice_title),
            description = context.getString(R.string.other__pay_self_invoice_description),
            testTag = "SelfPaymentToast",
        )
        clearActiveContactPaymentContext(retryIncomingRequest = false)
        hideSheet()
    }

    private suspend fun onScanLnurlPay(
        data: LnurlPayData,
        fromMainScanner: Boolean,
        suppressQuickPay: Boolean,
        walletGeneration: Long?,
    ) {
        requireCurrentPaymentPreparation(walletGeneration)
        Logger.debug("LNURL: $data", context = TAG)

        val isFixed = data.isFixedAmount()
        val displaySats = data.minSendableSat()
        val incomingAmount = activeIncomingPaymentRequest()?.let {
            runCatching {
                it.payment(MethodId.Lnurl, Clock.System.now()).amount.atomic
            }.getOrNull()
        }
        if (incomingAmount != null && incomingAmount !in displaySats..data.maxSendableSat()) {
            if (clearIncomingPaymentRequestTarget()) return
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.other__lnurl_pay_error),
                description = context.getString(R.string.other__scan__error__generic),
            )
            clearActiveContactPaymentContext(
                failureReason = IncomingPaykitPaymentRequestFailureReason.InvalidPaymentTarget,
            )
            return
        }
        val paymentAmount = incomingAmount ?: displaySats

        waitForUsableChannels(walletGeneration, paymentAmount.coerceAtLeast(1u))
        if (!lightningRepo.canSend(paymentAmount.coerceAtLeast(1u))) {
            toast(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.other__lnurl_pay_error),
                description = context.getString(R.string.other__lnurl_pay_error_no_capacity),
            )
            clearActiveContactPaymentContext(retryIncomingRequest = false)
            hideSheet()
            return
        }

        val initialAmount = incomingAmount ?: if (isFixed) displaySats else 0u

        _sendUiState.update {
            it.copy(
                amount = initialAmount,
                // The review takes no swipe until QuickPay, which pays without one, is ruled out.
                isAmountInputValid = false,
                payMethod = SendMethod.LIGHTNING,
                lnurl = LnurlParams.LnurlPay(data),
            )
        }

        if (isFixed || incomingAmount != null) {
            Logger.info("Found fixed amount '$displaySats' sats in lnurlPay, proceeding with payment", context = TAG)

            val quickPayHandled = handleQuickPayIfApplicable(
                amountSats = initialAmount,
                lnurlPay = data,
                fromMainScanner = fromMainScanner,
                suppressQuickPay = suppressQuickPay,
                walletGeneration = walletGeneration,
            )
            if (quickPayHandled) return
            _sendUiState.update { it.copy(isAmountInputValid = initialAmount > 0uL) }

            navigateToSendRoute(fromMainScanner, SendRoute.Confirm, SendEffect.NavigateToConfirm, walletGeneration)
            return
        }

        Logger.info("No amount found in lnurlPay, proceeding to enter amount manually", context = TAG)
        navigateToSendRoute(fromMainScanner, SendRoute.Amount, SendEffect.NavigateToAmount, walletGeneration)
    }

    private suspend fun onScanLnurlWithdraw(data: LnurlWithdrawData, fromMainScanner: Boolean) {
        Logger.debug("LNURL: $data", context = TAG)

        val isFixed = data.isFixedAmount()
        val minWithdrawable = data.minWithdrawableSat()
        val maxWithdrawable = data.maxWithdrawableSat()

        if (!isFixed && minWithdrawable > maxWithdrawable) {
            hideSheet()
            toast(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.other__lnurl_withdr_error),
                description = context.getString(R.string.other__lnurl_withdr_error_minmax)
            )
            return
        }

        val displayAmount = minWithdrawable

        _sendUiState.update {
            it.copy(
                payMethod = SendMethod.LIGHTNING,
                amount = displayAmount,
                lnurl = LnurlParams.LnurlWithdraw(data = data)
            )
        }

        if (isFixed || minWithdrawable == maxWithdrawable) {
            delay(TRANSITION_SCREEN_MS)
            navigateToSendRoute(
                fromMainScanner,
                SendRoute.WithdrawConfirm,
                SendEffect.NavigateToWithdrawConfirm,
            )
            return
        }

        navigateToSendRoute(fromMainScanner, SendRoute.Amount, SendEffect.NavigateToAmount)
    }

    private suspend fun onScanLnurlAuth(data: LnurlAuthData, fromMainScanner: Boolean) {
        Logger.debug("LNURL: $data", context = TAG)
        if (!fromMainScanner) {
            hideSheet()
            delay(TRANSITION_SCREEN_MS)
        }
        showSheet(Sheet.LnurlAuth(domain = data.domain, lnurl = data.uri, k1 = data.k1))
    }

    private suspend fun navigateToSendRoute(
        fromMainScanner: Boolean,
        route: SendRoute,
        effect: SendEffect,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
    ) {
        if (!canPrepareSend(walletGeneration)) return
        val preparation = paymentRequestPreparation.value
        if (preparation != null) {
            if (!ownsPaymentRequestPreparation(preparation)) return
            if (activeIncomingPaymentRequest()?.id != preparation.request.id) return
            if (!paymentRequestPreparation.compareAndSet(preparation, null)) return
            _currentSheet.update {
                if (it === preparation.sheet) preparation.sheet.copy(route = route, preparingRequest = null) else it
            }
            return
        }
        if (fromMainScanner) {
            showSheet(Sheet.Send(route)) { canPrepareSend(walletGeneration) }
            return
        }

        setSendEffect(effect) { canPrepareSend(walletGeneration) }
    }

    fun requestLnurlAuth(callback: String, k1: String, domain: String) {
        viewModelScope.launch {
            lightningRepo.requestLnurlAuth(
                callback = callback,
                k1 = k1,
                domain = domain,
            ).onFailure {
                toast(
                    type = Toast.ToastType.WARNING,
                    title = context.getString(R.string.other__lnurl_auth_error),
                    description = context.getString(R.string.other__lnurl_auth_error_msg)
                        .replace("{raw}", it.message?.takeIf { m -> m.isNotBlank() } ?: it.javaClass.simpleName),
                )
            }.onSuccess {
                toast(
                    type = Toast.ToastType.SUCCESS,
                    title = context.getString(R.string.other__lnurl_auth_success_title),
                    description = when (domain.isNotBlank()) {
                        true -> context.getString(R.string.other__lnurl_auth_success_msg_domain)
                            .replace("{domain}", domain)

                        else -> context.getString(R.string.other__lnurl_auth_success_msg_no_domain)
                    },
                )
            }
            hideSheet()
        }
    }

    private fun onScanUnsupportedConnection() {
        Logger.info("Refused a scanned Lightning node or channel request", context = TAG)
        hideSheet() // hide scan sheet if opened
        toastUnsupportedConnection()
    }

    private fun toastUnsupportedConnection() = toast(
        type = Toast.ToastType.WARNING,
        title = context.getString(R.string.other__connection_unsupported_title),
        description = context.getString(R.string.other__connection_unsupported_text),
        testTag = "ConnectionUnsupportedToast",
    )

    /** Whether the wallet is locked, or locked since the running scan started: whoever unlocked did not confirm it. */
    private fun scanCrossedLock(): Boolean =
        !_isAuthenticated.value || scanLockGeneration.let { it != null && it != lockGeneration }

    private suspend fun handleQuickPayIfApplicable(
        amountSats: ULong,
        fromMainScanner: Boolean,
        suppressQuickPay: Boolean,
        lnurlPay: LnurlPayData? = null,
        invoice: LightningInvoice? = null,
        onchainAddress: String? = null,
        hasOpenQuickPay: Boolean = false,
        walletGeneration: Long?,
    ): Boolean {
        requireCurrentPaymentPreparation(walletGeneration)
        if (suppressQuickPay || scanCrossedLock()) {
            Logger.info(
                "Skipping QuickPay for '$amountSats' sats: suppressed for this scan " +
                    "(deferred across the lock, or read from a nearby device)",
                context = TAG,
            )
            return false
        }
        if (hasActiveContactPaymentContext()) return false
        // The review asks about it, which QuickPay skips
        if (onchainAddress != null && earlierPayment.isOpenTo(onchainAddress)) return false
        val canApply = hasOpenQuickPay || canApplyQuickPay(amountSats)
        requireCurrentPaymentPreparation(walletGeneration)
        if (!canApply) return false
        // Checked again: the wallet can lock while the QuickPay checks above suspend.
        if (scanCrossedLock()) return false

        Logger.info("Using QuickPay for '$amountSats' sats", context = TAG)

        val quickPayData: QuickPayData = when {
            lnurlPay != null -> {
                QuickPayData.LnurlPay(
                    sats = amountSats,
                    data = lnurlPay,
                )
            }

            else -> {
                val decodedInvoice = requireNotNull(invoice)
                QuickPayData.Bolt11(amountSats, decodedInvoice.bolt11, onchainAddress)
            }
        }

        _quickPayData.update {
            QuickPayRequest(
                id = quickPayRequestIds.incrementAndGet(),
                data = quickPayData,
                lockGeneration = scanLockGeneration ?: lockGeneration,
                replaysOpenPayment = hasOpenQuickPay,
            )
        }

        if (lnurlPay != null) {
            _sendUiState.update {
                it.copy(
                    amount = amountSats,
                    payMethod = SendMethod.LIGHTNING,
                    lnurl = LnurlParams.LnurlPay(lnurlPay),
                )
            }
        } else if (invoice != null) {
            _sendUiState.update {
                it.copy(
                    amount = amountSats,
                    addressInput = invoice.bolt11,
                    isAddressInputValid = true,
                    decodedInvoice = invoice,
                    payMethod = SendMethod.LIGHTNING,
                )
            }
        }

        Logger.debug("QuickPayData: $quickPayData", context = TAG)

        navigateToSendRoute(fromMainScanner, SendRoute.QuickPay, SendEffect.NavigateToQuickPay, walletGeneration)
        return true
    }

    private suspend fun canApplyQuickPay(amountSats: ULong): Boolean {
        if (hasActiveContactPaymentContext()) return false
        return quickPayRepo.canApply(amountSats).getOrDefault(false)
    }

    private fun resetAmountInput() {
        _sendUiState.update { state ->
            state.copy(
                amount = 0u,
                isAmountInputValid = false,
                isMaxAmount = false,
                isHardwareMax = false,
            )
        }
    }

    private fun onSwipeToPay(session: Long = sendSession, isResumed: Boolean = false) {
        Logger.debug("Swipe to pay event, checking send confirmation conditions", context = TAG)
        // A payment link can open another send at any time, and a swipe pays only the one it was made on.
        if (session != sendSession) return
        if (!_sendUiState.value.isAmountInputValid || !_sendUiState.value.isHardwareReviewReady) return
        if (isSwipeTaken() || showSentAgain(session)) return
        // The answer to a question goes on with the swipe that led to it, and approves no other fee
        if (!isResumed || swipedOnchainFee?.first != session) {
            swipedOnchainFee = session to _sendUiState.value.onchainFeeUi.sats
        }
        isSwipeUnchecked = true
        sendsEarlierAgain = null
        // Undispatched, so the next swipe already finds this one running
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            whileSendSwipeRuns(session) {
                val review = preparedFeeReview
                if (review == null && !prepareCoinSelection(session)) return@whileSendSwipeRuns
                val amount = _sendUiState.value.amount

                if (blockingSend(session)?.let { openBlockingSend(it) } != null) return@whileSendSwipeRuns
                // Asked before a send is prepared; one under fee review passed it at its first swipe. The question
                // comes first: its answer decides whether the fee has to pay for a replacement
                if (review == null && (asksAboutEarlierPayment(session) || asksForHigherFee(session))) {
                    return@whileSendSwipeRuns
                }
                handleSanityChecks(session, amount, preparedFeeSats = review?.feeSats)
                if (session != sendSession) return@whileSendSwipeRuns
                // await for dialog UI interaction
                if (_sendUiState.value.showSanityWarningDialog != null) return@whileSendSwipeRuns

                if (preparedFeeReview !== review) return@whileSendSwipeRuns
                review?.isSwiped = true
                isSwipeUnchecked = false
                _sendUiState.update { if (it.session == session) it.copy(shouldConfirmPay = true) else it }
            }
        }
    }

    // region an earlier payment that can still go through

    private fun onEarlierPaymentEvent(event: SendEvent.OfEarlierPayment) = when (event) {
        SendEvent.SendEarlierPaymentAgain -> onSendEarlierPaymentAgain()
        SendEvent.ViewEarlierPayment -> onViewEarlierPayment()
        SendEvent.PayAnyway -> onPayAnyway()
        SendEvent.DismissEarlierPayment -> onDismissEarlierPayment()
        SendEvent.ViewRefusingPayment -> onViewRefusingPayment()
        SendEvent.DismissRefusal -> onDismissRefusal()
    }

    private fun newPayment(state: SendUiState): NewPayment {
        val contact = currentContactPaymentContext()
        val request = contact?.incomingPaymentRequest
        return NewPayment(
            evidence = OnchainPaymentEvidence(
                address = state.address.takeIf { it.isNotBlank() },
                contactPublicKey = contact?.publicKey ?: state.contactPaymentProfile?.publicKey,
                requestId = request?.id,
            ),
            isFromSavings = state.payMethod == SendMethod.ONCHAIN && state.hardwareWalletId == null &&
                !state.paykitUsesUsdt,
            recipientName = state.contactPaymentProfile?.name,
            request = request,
        )
    }

    private fun coinsUnderReview(new: NewPayment): List<OnchainOutpoint> {
        if (!new.isFromSavings || cannotReplaceSession == sendSession) return emptyList()
        return _sendUiState.value.selectedUtxos.orEmpty().map { it.outpoint }
    }

    private suspend fun coinsToReplace(state: SendUiState): List<OnchainOutpoint> =
        if (cannotReplaceSession == sendSession) emptyList() else earlierPayment.coinsToReplace(newPayment(state))

    /** Opens the fee when the wallet has already named a higher one than the selected; true when it did. */
    private fun asksForHigherFee(session: Long): Boolean {
        val state = _sendUiState.value
        val text = state.feeRefusal ?: return false
        if (state.payMethod != SendMethod.ONCHAIN || session != sendSession) return false
        openHigherFee(text)
        return true
    }

    private fun openHigherFee(text: String) {
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__error_sending_title),
            description = text,
            testTag = "SendFeeRefusedToast",
        )
        viewModelScope.launch {
            // In order: the review gets its swipe back, then the fee opens over it
            setSendEffect(SendEffect.ReviewAgain).join()
            setSendEffect(SendEffect.NavigateToFeeCustom)
        }
    }

    /**
     * Nothing was sent, as the prepared payment did not replace the earlier one. Asks again with what it can do: with
     * coins that are picked again, and after a second time for the same earlier payment without replacing it.
     */
    private suspend fun askAgainToReplace(session: Long) {
        Logger.info("Asking again, the payment does not replace the earlier one", context = TAG)
        val tried = paidAnyway?.let { session to it.question.txid }
        paidAnyway = null
        if (_sendUiState.value.isMaxAmount || (tried != null && tried == notReplaced)) {
            cannotReplaceSession = session
        } else {
            notReplaced = tried
            refreshOnchainSendIfNeeded {
                if (!settingsStore.data.first().coinSelectAuto) return@refreshOnchainSendIfNeeded
                _sendUiState.update { it.copy(selectedUtxos = null) }
            }?.join()
        }
        if (session != sendSession) return
        setSendEffect(SendEffect.ReviewAgain)
        asksAboutEarlierPayment(session)
    }

    /** Shows the question of an earlier payment to the same person, once per send; true while it waits. */
    private suspend fun asksAboutEarlierPayment(session: Long): Boolean {
        if (_sendUiState.value.earlierPaymentQuestion != null) return true
        val new = newPayment(_sendUiState.value)
        val question = earlierPayment.questionBefore(new, coinsUnderReview(new)) ?: run {
            paidAnyway = null
            return false
        }
        if (paidAnyway?.isFor(session, new, question) == true) return false
        if (session != sendSession) return true
        Logger.info("Asking about an earlier payment to the same recipient", context = TAG)
        _sendUiState.update { if (it.session == session) it.copy(earlierPaymentQuestion = question) else it }
        return true
    }

    /** Whether a USDT payment to the contact under review waits for the answer about an earlier one. */
    suspend fun asksAboutEarlierPayment(): Boolean = asksAboutEarlierPayment(sendSession)

    /** Takes the answer to pay a contact in USDT although an earlier payment can still go through. */
    fun paysUsdtAnyway(): Boolean = takePayAnyway()

    private fun takeEarlierPaymentQuestion(): EarlierPaymentQuestion? {
        val question = _sendUiState.value.earlierPaymentQuestion ?: return null
        if (!_isAuthenticated.value || _sendUiState.value.session != sendSession) return null
        _sendUiState.update { it.copy(earlierPaymentQuestion = null) }
        return question
    }

    private fun takePayAnyway(): Boolean {
        val question = takeEarlierPaymentQuestion()?.takeIf { it.canPayAnyway } ?: return false
        paidAnyway = EarlierPaymentAnswer(sendSession, newPayment(_sendUiState.value), question)
        return true
    }

    private fun onPayAnyway() {
        if (takePayAnyway()) onSwipeToPay(sendSession, isResumed = true)
    }

    private fun onDismissEarlierPayment() {
        _sendUiState.update { it.copy(earlierPaymentQuestion = null) }
        setSendEffect(SendEffect.ReviewAgain)
    }

    /**
     * To be called when the review opens, and cancelled when it closes: an open earlier send that blocks this one opens
     * Payment Pending at once. With another way to pay than Savings the user can still switch to it, so then only a
     * swipe looks. The send itself checks again.
     */
    suspend fun leaveReviewIfBlocked() {
        val session = sendSession
        if (availableFundingSources(_sendUiState.value).any { it != SendFundingSource.Savings }) return
        val attempt = blockingSend(session) ?: return
        // A swipe that began meanwhile looks for itself
        if (_isSendSwipeRunning.value || _sendUiState.value.shouldConfirmPay) return
        openBlockingSend(attempt)
    }

    /** The open send that blocks the one of [session] from Savings. Null too when that cannot be told in time. */
    private suspend fun blockingSend(session: Long): OnchainSendAttempt? {
        fun canBeBlocked() = session == sendSession && preparedFeeReview == null &&
            activeIncomingPaymentRequest() == null && newPayment(_sendUiState.value).isFromSavings
        if (!canBeBlocked()) return null
        // Goes on when the wait ends: it writes what the wallet tells
        val settled = viewModelScope.async {
            runSuspendCatching { lightningRepo.settleOnchainSend() }
                .onFailure { Logger.warn("Failed to look for an open send: ${redacted(it)}", context = TAG) }
                .getOrNull()
        }
        return withTimeoutOrNull(BLOCKING_SEND_TIMEOUT) { settled.await() }
            ?.takeIf { it.isUnresolved && canBeBlocked() }
    }

    private fun openBlockingSend(attempt: OnchainSendAttempt) {
        Logger.info("Opened an earlier send that blocks the one under review", context = TAG)
        clearCancelledContactContext(currentContactPaymentContext())
        followEarlierSend(attempt.requestId, attempt.paidSats)
        _sendUiState.update { it.copy(address = attempt.address) }
        showUnresolvedOnchainSend(
            attempt.txid,
            attempt.paidSats,
            requestId = attempt.requestId,
            refusalReason = attempt.refusalReason,
        )
    }

    private fun onViewEarlierPayment() {
        val question = takeEarlierPaymentQuestion() ?: return
        when (val way = question.wayOut) {
            is EarlierPaymentQuestion.WayOut.ViewPending -> {
                clearCancelledContactContext(currentContactPaymentContext())
                followEarlierSend(way.requestId, way.amountSats)
                showUnresolvedOnchainSend(way.txid, way.amountSats, requestId = way.requestId)
            }

            else -> question.activityId?.let { navigateToActivity(it) }
        }
    }

    private fun onSendEarlierPaymentAgain() {
        val question = takeEarlierPaymentQuestion() ?: return
        if (question.wayOut != EarlierPaymentQuestion.WayOut.SendAgain) return
        val session = sendSession
        val answer = EarlierPaymentAnswer(session, newPayment(_sendUiState.value), question)
        viewModelScope.launch {
            whileSendSwipeRuns(session) {
                earlierPayment.checkSendAgain(question).onFailure {
                    showSendAgainFailure(it, answer)
                    return@whileSendSwipeRuns
                }
                if (session != sendSession) return@whileSendSwipeRuns
                // PIN or biometrics are asked as for the send under review
                sendsEarlierAgain = answer
                isSwipeUnchecked = false
                _sendUiState.update { if (it.session == session) it.copy(shouldConfirmPay = true) else it }
            }
        }
    }

    private fun sendEarlierPaymentAgain(answer: EarlierPaymentAnswer) {
        viewModelScope.launch {
            whileSendSwipeRuns(answer.session) {
                val outcome = earlierPayment.sendAgain(answer.question, answer.new).getOrElse {
                    showSendAgainFailure(it, answer)
                    return@whileSendSwipeRuns
                }
                val (type, text) = when (outcome) {
                    OnchainRebroadcastOutcome.Accepted -> Toast.ToastType.SUCCESS to R.string.wallet__send_again_sent
                    OnchainRebroadcastOutcome.Unknown -> Toast.ToastType.INFO to R.string.wallet__send_again_unknown
                    is OnchainRebroadcastOutcome.Refused ->
                        Toast.ToastType.ERROR to R.string.wallet__send_again_refused
                }
                val title = R.string.wallet__send_again_title
                toast(type, context.getString(title), context.getString(text), testTag = "SendAgainToast")
                if (answer.session != sendSession) return@whileSendSwipeRuns
                val activityId = answer.question.activityId
                if (outcome is OnchainRebroadcastOutcome.Refused || activityId == null) {
                    setSendEffect(SendEffect.ReviewAgain)
                } else {
                    navigateToActivity(activityId)
                }
            }
        }
    }

    private suspend fun showSendAgainFailure(error: Throwable, answer: EarlierPaymentAnswer) {
        Logger.warn("Did not send an earlier payment again: ${redacted(error)}", context = TAG)
        val isSendCurrent = answer.session == sendSession
        if (error is TransferUnavailableError) {
            if (isSendCurrent) showSheet(Sheet.TransferUnavailable)
            return
        }
        val request = answer.new.request
        if (error is PaykitAllowanceError.PaymentAlreadyRecorded && request != null) {
            // The person is being paid through the request, so both ways to pay are closed
            val isPaid = paykitAllowanceRepo.hasSentPayment(request) &&
                !paykitAllowanceRepo.isPayingAutomatically(request)
            val text = if (isPaid) {
                R.string.subscriptions__allowance_request_already_paid
            } else {
                R.string.subscriptions__allowance_payment_in_progress
            }
            val title = context.getString(R.string.wallet__send_again_title)
            toast(Toast.ToastType.WARNING, title, context.getString(text))
            if (isSendCurrent) hideSheet()
            return
        }
        val refusal = if (error is OnchainPaymentNoLongerDropped) {
            OnchainRefusal(R.string.wallet__send_again_not_dropped)
        } else {
            OnchainError.of(error)?.refusalOnSendAgain()
        }
        if (isSendCurrent) setSendEffect(SendEffect.ReviewAgain)
        if (refusal?.earlierTxid != null && isSendCurrent) {
            showRefusalOf(refusal, answer.session)
            return
        }
        val fallback = if (error.isPaykitError()) R.string.other__try_again else R.string.wallet__send_again_failed
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__send_again_title),
            description = refusal?.let { context.textOf(it) }
                ?: context.refusalText(context.getString(fallback), savingsWait(hardwareWalletId = null, error)),
        )
    }

    /** A refusal that ends only once another payment is dealt with, with the way to that one. */
    private suspend fun showRefusalOf(refusal: OnchainRefusal, session: Long) {
        val activityId = refusal.earlierTxid?.let { earlierPayment.activityIdOf(it) }
        val shown = SendRefusal(context.textOf(refusal), activityId)
        _sendUiState.update { if (it.session == session) it.copy(refusal = shown) else it }
    }

    private fun onViewRefusingPayment() {
        val activityId = _sendUiState.value.refusal?.activityId
        _sendUiState.update { it.copy(refusal = null) }
        activityId?.let { navigateToActivity(it) }
    }

    private fun onDismissRefusal() {
        _sendUiState.update { it.copy(refusal = null) }
        setSendEffect(SendEffect.ReviewAgain)
    }

    /** Shows why bitkit-core refused the send on the review, where the user can act on it; false for other reasons. */
    private suspend fun showRefusalOnReview(reason: OnchainError, session: Long): Boolean {
        val refusal = reason.refusalOnSend() ?: return false
        val minFeeRate = refusal.minFeeRate
        when {
            reason is OnchainError.UnsettledPayment || reason is OnchainError.DroppedPayment -> {
                val txid = requireNotNull(refusal.earlierTxid)
                val question = earlierPayment.questionAfterRefusal(txid, newPayment(_sendUiState.value)) ?: return false
                _sendUiState.update { if (it.session == session) it.copy(earlierPaymentQuestion = question) else it }
            }

            refusal.earlierTxid != null -> showRefusalOf(refusal, session)
            minFeeRate != null -> {
                _sendUiState.update { if (it.session == session) it.copy(minFeeRate = minFeeRate) else it }
                openHigherFee(context.textOf(refusal))
            }

            else -> return false
        }
        return true
    }
    // endregion

    private fun isSwipeOfEarlierSend() = swipedOnchainFee?.let { it.first != sendSession } == true

    /**
     * Whether a swipe of this send, or the payment it confirmed, still runs, so another swipe starts nothing. Only a
     * payment that waits for its prepared fee to be approved takes one more.
     */
    private fun isSwipeTaken() = isSendSwipeRunning.value && preparedFeeReview == null

    /** Shows the result again when the send of [session] has paid or may have, which then pays nothing more. */
    private fun showSentAgain(session: Long): Boolean {
        val sent = sentSend?.takeIf { it.session == session } ?: return false
        Logger.warn("Refused to pay a send again that has paid or may have", context = TAG)
        _sendUiState.update { it.copy(shouldConfirmPay = false) }
        setSendEffect(sent.effect)
        return true
    }

    /** The payment known by [key] sent nothing after all, so its send can be paid by another swipe. */
    private fun clearSentSend(key: Any) {
        if (sentSend?.key == key) sentSend = null
    }

    private fun sentSendSession(key: Any): Long? = sentSend?.takeIf { it.key == key }?.session

    private suspend fun whileSendSwipeRuns(session: Long, block: suspend () -> Unit) {
        synchronized(sendSwipeRuns) { sendSwipeRuns[session] = (sendSwipeRuns[session] ?: 0) + 1 }
        refreshSendSwipeRunning()
        try {
            block()
        } finally {
            synchronized(sendSwipeRuns) {
                val runs = (sendSwipeRuns[session] ?: 1) - 1
                if (runs > 0) sendSwipeRuns[session] = runs else sendSwipeRuns.remove(session)
            }
            refreshSendSwipeRunning()
        }
    }

    private fun refreshSendSwipeRunning() = synchronized(sendSwipeRuns) {
        _isSendSwipeRunning.update { sendSwipeRuns.containsKey(sendSession) }
    }

    private fun onStartInitialSubscriptionPayment() {
        val state = _sendUiState.value
        if (!state.initialSubscriptionPaymentAutoStartPending) return
        _sendUiState.update { it.copy(initialSubscriptionPaymentAutoStartPending = false) }
        if (!state.shouldAutomaticallyPay) return
        val generation = sendStateGeneration
        viewModelScope.launch {
            val isFeeKnown = awaitAutomaticOnchainFee()
            if (generation != sendStateGeneration) return@launch
            val hasQuestion = earlierPayment.questionBefore(newPayment(_sendUiState.value)) != null
            if (generation != sendStateGeneration) return@launch
            // The refresh it waited for can find that Savings no longer covers the amount, which a swipe ignores
            if (!isFeeKnown || !_sendUiState.value.isAmountInputValid || hasQuestion) {
                _sendUiState.update { it.copy(initialSubscriptionPaymentNeedsConfirmation = true) }
                return@launch
            }
            val current = _sendUiState.value
            if (current.payMethod == SendMethod.ONCHAIN && current.selectedUtxos == null) {
                _sendUiState.update { it.copy(initialSubscriptionPaymentNeedsConfirmation = true) }
            }
            onSwipeToPay()
        }
    }

    private suspend fun awaitAutomaticOnchainFee(): Boolean {
        if (_sendUiState.value.payMethod != SendMethod.ONCHAIN) return true
        while (true) {
            val job = onchainSendRefreshJob?.takeIf { it.isActive } ?: break
            job.join()
        }
        val state = _sendUiState.value
        if (state.onchainFeeUi.sats == null) return false
        return state.selectedUtxos != null || !settingsStore.data.first().coinSelectAuto
    }

    private fun onCancelInitialSubscriptionPayment() {
        if (!_sendUiState.value.isInitialSubscriptionPayment) return
        val contactPaymentContext = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
        handlePaymentPreparationFailure(PaykitPaymentRequestError.RequestUnavailable, contactPaymentContext)
    }

    private fun showSanityWarning(session: Long, warning: SanityWarning?) {
        if (session != sendSession) return
        _sendUiState.update { if (it.session == session) it.copy(showSanityWarningDialog = warning) else it }
    }

    private suspend fun handleSanityChecks(session: Long, amountSats: ULong, preparedFeeSats: ULong? = null) {
        if (_sendUiState.value.showSanityWarningDialog != null) return

        if (_sendUiState.value.needsRetainedSendWarning) {
            showSanityWarning(session, SanityWarning.RETAINED_HARDWARE_SEND)
            return
        }

        val settings = settingsStore.data.first()
        // A Spark leg spends its debit, the amount plus Spark's fees, from Spark's balance; a swap quote its debit
        // from Spending.
        val leg = _sendUiState.value.routedPaykitRoute?.serviceLeg
        val spentSats = _sendUiState.value.activePaykitSwapRoute?.quote?.debitSat ?: leg?.debitSat ?: amountSats
        val balanceToCheck = when (_sendUiState.value.payMethod) {
            SendMethod.ONCHAIN -> {
                _sendUiState.value.hardwareAvailableSats
                    .takeIf { _sendUiState.value.hardwareWalletId != null }
                    ?: walletRepo.balanceState.value.maxSendOnchainSats
            }
            SendMethod.LIGHTNING -> walletRepo.balanceState.value.maxSendLightningSats
        }
        if (
            spentSats > BigDecimal.valueOf(balanceToCheck.toLong())
                .times(BigDecimal(MAX_BALANCE_FRACTION)).toLong().toUInt() &&
            SanityWarning.OVER_HALF_BALANCE !in _sendUiState.value.confirmedWarnings
        ) {
            showSanityWarning(session, SanityWarning.OVER_HALF_BALANCE)
            return
        }

        val amountInUsd = currencyRepo.convertSatsToFiat(amountSats.toLong(), USD).getOrNull()
        if (
            amountInUsd != null &&
            amountInUsd.value > BigDecimal(SEND_AMOUNT_WARNING_THRESHOLD) &&
            settings.enableSendAmountWarning &&
            SanityWarning.VALUE_OVER_100_USD !in _sendUiState.value.confirmedWarnings
        ) {
            showSanityWarning(session, SanityWarning.VALUE_OVER_100_USD)
            return
        }

        if (_sendUiState.value.payMethod != SendMethod.ONCHAIN && leg == null) return

        val totalFee = if (preparedFeeSats != null) {
            preparedFeeSats
        } else if (leg != null) {
            leg.debitSat.safe() - leg.deliveredSat.safe()
        } else if (_sendUiState.value.hardwareWalletId != null) {
            _sendUiState.value.onchainFeeUi.sats?.toULong() ?: return
        } else {
            // A max send shows its drain's fee, which is the one it is approved at.
            _sendUiState.value.onchainFeeUi.sats?.toULong()?.takeIf { _sendUiState.value.isMaxAmount }
                ?: lightningRepo.calculateTotalFee(
                    amountSats = amountSats,
                    address = _sendUiState.value.address,
                    speed = _sendUiState.value.speed,
                    utxosToSpend = _sendUiState.value.selectedUtxos,
                ).getOrNull() ?: return
        }

        if (
            totalFee > BigDecimal.valueOf(
                amountSats.toLong()
            ).times(BigDecimal(MAX_FEE_AMOUNT_RATIO)).toLong().toUInt() &&
            SanityWarning.FEE_OVER_HALF_VALUE !in _sendUiState.value.confirmedWarnings
        ) {
            showSanityWarning(session, SanityWarning.FEE_OVER_HALF_VALUE)
            return
        }

        val feeInUsd = currencyRepo.convertSatsToFiat(totalFee.toLong(), USD).getOrNull() ?: return
        if (
            feeInUsd.value > BigDecimal(TEN_USD) &&
            SanityWarning.FEE_OVER_10_USD !in _sendUiState.value.confirmedWarnings
        ) {
            showSanityWarning(session, SanityWarning.FEE_OVER_10_USD)
            return
        }

        showSanityWarning(session, null)
    }

    private suspend fun proceedWithPayment(contactPaymentContext: ContactPaymentContext?) {
        // Not the fee on screen now, which a refresh can replace while the PIN is entered. A swipe made without a fee
        // approved none, so the fee is reviewed.
        val swiped = swipedOnchainFee?.takeIf { it.first == sendSession }
        val reviewedFee = if (swiped != null) swiped.second else _sendUiState.value.onchainFeeUi.sats
        val reviewedOnchainFeeSats = reviewedFee?.toULong() ?: 0uL
        val session = swipedOnchainFee?.first ?: sendSession
        val generation = sendStateGeneration
        delay(SCREEN_TRANSITION_DELAY) // wait for screen transitions when applicable
        if (session != sendSession) return

        if (showCommittedSwap()) return
        if (!validateIncomingPaymentRequest(contactPaymentContext, session)) return
        _sendUiState.value.activePaykitSwapRoute?.let { route ->
            if (route.quote?.deliveredSat == _sendUiState.value.amount) return@let
            // The route must be quoted for the confirmed amount before it is committed.
            _sendUiState.update {
                it.copy(paykitSwapRoute = route.copy(quote = null, providerName = null), lightningFeeSats = 0)
            }
            setSendEffect(SendEffect.NavigateToAmount)
            return
        }
        // Paying again an invoice already paid sends nothing: its earlier send of the same invoice is the receipt, with
        // the amount it paid. A repeat nothing backs, as with another invoice sharing the payment hash, is refused.
        val repeat = lightningRepeat(contactPaymentContext)
        // A swipe from a send the user left neither pays nor shows a receipt or a refusal.
        if (generation != sendStateGeneration) return
        if (repeat != null) {
            val earlierSentSats = repeat.earlierSentSats ?: run {
                Logger.warn("Refused paying '${repeat.paymentHash}' again, no send of it backs it", context = TAG)
                setSendEffect(SendEffect.NavigateToError(alreadyPaidFailure(repeat.bolt11)))
                return
            }
            Logger.info("Showed the earlier send of '${repeat.paymentHash}' for paying it again", context = TAG)
            onSendSuccess(
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.LIGHTNING,
                    direction = NewTransactionSheetDirection.SENT,
                    paymentHashOrTxId = repeat.paymentHash,
                    sats = earlierSentSats.toLong(),
                ),
                allowDuplicateHash = true,
                syncContact = false,
            )
            return
        }

        val incomingPaymentRequest = contactPaymentContext?.incomingPaymentRequest
        val proofPreparation = preparePaymentProof(incomingPaymentRequest, contactPaymentContext)
        val preparedPaymentProofRequest = proofPreparation.getOrNull()
        if (session != sendSession) {
            // The payment list was not used yet, so there is none to give back.
            cancelPaymentProofPreparation(preparedPaymentProofRequest)
            return
        }
        if (proofPreparation.isFailure) {
            if (showEarlierOnchainSend(incomingPaymentRequest, session)) return
            handlePaymentPreparationFailure(
                requireNotNull(proofPreparation.exceptionOrNull()),
                contactPaymentContext,
                isSendCurrent = session == sendSession,
            )
            return
        }

        claimIncomingPaymentRequestIfNeeded(contactPaymentContext).onFailure {
            cancelPaymentProofPreparation(preparedPaymentProofRequest)
            handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
            return
        }
        consumePrivatePaymentListIfNeeded(contactPaymentContext).onFailure {
            cancelPaymentProofPreparation(preparedPaymentProofRequest)
            handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
            return
        }
        if (stopsLeftSend(session, contactPaymentContext, preparedPaymentProofRequest)) return

        acceptIncomingPaymentRequestIfNeeded(contactPaymentContext).onFailure {
            releasePrivatePaymentListIfNeeded(contactPaymentContext)
            cancelPaymentProofPreparation(preparedPaymentProofRequest)
            handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
            return
        }
        // Read before the session is checked, as a link opened meanwhile replaces them.
        var send = _sendUiState.value
        val paymentTerms = paykitPaymentTerms
        if (stopsLeftSend(session, contactPaymentContext, preparedPaymentProofRequest)) return

        val amount = send.amount
        val lnurl = send.lnurl
        // An on-chain payment, from Savings or a Spark leg, fetches no invoice from the unselected LNURL.
        val isLnurlPay = lnurl is LnurlParams.LnurlPay && send.payMethod == SendMethod.LIGHTNING &&
            send.routedPaykitRoute?.serviceLeg == null && send.activePaykitSwapRoute == null

        if (isLnurlPay) {
            val amountMsats = lnurl.data.callbackAmountMsats(amount)
            lightningRepo.fetchLnurlInvoice(
                data = lnurl.data,
                amountMsats = amountMsats,
                comment = send.comment.takeIf { it.isNotEmpty() },
            ).also {
                if (stopsLeftSend(session, contactPaymentContext, preparedPaymentProofRequest)) return
            }.onSuccess { invoice ->
                send = send.copy(decodedInvoice = invoice)
                keepLnurlInvoice(invoice, session)
            }.onFailure {
                releasePrivatePaymentListIfNeeded(contactPaymentContext)
                cancelPaymentProofPreparation(preparedPaymentProofRequest)
                val message = getLnurlInvoiceFetchErrorMessage(it)
                val error = AppError(message, it)
                val isSendCurrent = session == sendSession
                if (incomingPaymentRequest != null && isSendCurrent) {
                    setSendEffect(
                        SendEffect.NavigateToError(
                            error.toSendFailureDetails(context, send.currentLightningPaymentRequest()),
                        ),
                    )
                } else {
                    handlePaymentPreparationFailure(error, contactPaymentContext, isSendCurrent)
                }
                return
            }
        }

        notePaidAnyway(session)
        val allowanceAttemptId = beginManualAllowancePayment(
            preparedPaymentProofRequest,
            contactPaymentContext,
            send,
        ).getOrElse {
            takeBackPaidAnyway(session)
            releasePrivatePaymentListIfNeeded(contactPaymentContext)
            cancelPaymentProofPreparation(preparedPaymentProofRequest)
            handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
            return
        }
        if (stopsLeftSend(session, contactPaymentContext, preparedPaymentProofRequest)) {
            releaseUnsentPayment(allowanceAttemptId, session)
            return
        }

        send.activePaykitSwapRoute?.quote?.let {
            proceedWithSwapRoutedPayment(send, it, contactPaymentContext, allowanceAttemptId, session)
            return
        }

        send.routedPaykitRoute?.serviceLeg?.let {
            proceedWithServiceRoutedPayment(
                send = send,
                paymentTerms = paymentTerms,
                leg = it,
                incomingPaymentRequest = incomingPaymentRequest,
                preparedPaymentProofRequest = preparedPaymentProofRequest,
                contactPaymentContext = contactPaymentContext,
                allowanceAttemptId = allowanceAttemptId,
                session = session,
            )
            return
        }

        when (send.payMethod) {
            SendMethod.ONCHAIN -> proceedWithOnchainPayment(
                send,
                paymentTerms,
                incomingPaymentRequest,
                preparedPaymentProofRequest,
                contactPaymentContext,
                amount,
                allowanceAttemptId,
                reviewedOnchainFeeSats,
                session,
            )

            SendMethod.LIGHTNING -> proceedWithLightningPayment(
                send,
                paymentTerms,
                incomingPaymentRequest,
                preparedPaymentProofRequest,
                contactPaymentContext,
                amount,
                allowanceAttemptId,
                session,
            )
        }
    }

    /** Whether [request] has an on-chain payment already, shown while Send still has [session]. */
    private suspend fun showEarlierOnchainSend(request: PaykitPaymentRequest?, session: Long): Boolean {
        if (request == null || _sendUiState.value.payMethod != SendMethod.ONCHAIN) return false
        val previous = runSuspendCatching { lightningRepo.currentOnchainSendAttempt() }.getOrNull()
            ?.takeIf { it.requestId == request.id }
            ?: return false
        if (session != sendSession) return true
        val txid = previous.txid
        if (previous.hasPositiveEvidence && txid != null) {
            onSendSuccess(
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.ONCHAIN,
                    direction = NewTransactionSheetDirection.SENT,
                    paymentHashOrTxId = txid,
                    sats = previous.paidSats.toLong(),
                    isLoadingDetails = false,
                )
            )
        } else {
            showUnresolvedOnchainSend(txid, previous.paidSats, requestId = previous.requestId)
        }
        return true
    }

    /** Whether another send replaced the one of [session], which then gives back what it was prepared with. */
    private suspend fun stopsLeftSend(
        session: Long,
        contactPaymentContext: ContactPaymentContext?,
        preparedPaymentProofRequest: PaykitPaymentRequest?,
    ): Boolean {
        if (session == sendSession) return false
        releasePrivatePaymentListIfNeeded(contactPaymentContext)
        cancelPaymentProofPreparation(preparedPaymentProofRequest)
        return true
    }

    /** Before the hand-over: an app that ends in between keeps a note too many and never a payment without its note. */
    private suspend fun notePaidAnyway(session: Long) {
        notedPaidAnyway = null
        val answer = paidAnyway?.takeIf { it.session == session } ?: return
        withContext(NonCancellable) {
            if (earlierPayment.onPayAnyway(answer.question, answer.new)) notedPaidAnyway = answer
        }
    }

    /** The payment of [session] ended before anything was sent, so no other payment was made after all. */
    private suspend fun takeBackPaidAnyway(session: Long) {
        val answer = notedPaidAnyway?.takeIf { it.session == session } ?: return
        notedPaidAnyway = null
        withContext(NonCancellable) { earlierPayment.takeBackPayAnyway(answer.question) }
    }

    private suspend fun releaseUnsentPayment(allowanceAttemptId: String?, session: Long) {
        finishManualAllowancePayment(allowanceAttemptId, succeeded = false)
        takeBackPaidAnyway(session)
    }

    /**
     * Reports a manual payment of an incoming request to the allowance ledger, so an allowance never pays the same
     * request again. Only a payment the ledger already holds stops this one; any other ledger failure is logged.
     */
    private suspend fun beginManualAllowancePayment(
        request: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
        send: SendUiState,
    ): Result<String?> {
        if (request == null) return Result.success(null)
        val endpointIdentifier = paymentProofPreparation(contactPaymentContext, send).endpointIdentifier
        val paymentHash = send.decodedInvoice
            ?.takeIf { send.payMethod == SendMethod.LIGHTNING }
            ?.takeIf { send.routedPaykitRoute?.serviceLeg == null }
            ?.paymentHash?.toHex()
        return paykitAllowanceRepo.beginManualPayment(request, endpointIdentifier, paymentHash)
            .recoverCatching {
                if (it is PaykitAllowanceError.PaymentAlreadyRecorded) throw it
                Logger.warn("Failed to report a manual payment to the allowance ledger", it, context = TAG)
                null
            }
    }

    private fun finishManualAllowancePayment(attemptId: String?, succeeded: Boolean?, transactionId: String? = null) {
        if (attemptId == null) return
        viewModelScope.launch { paykitAllowanceRepo.finishManualPayment(attemptId, succeeded, transactionId) }
    }

    private fun keepLnurlInvoice(invoice: LightningInvoice, session: Long) = _sendUiState.update {
        if (it.session == session) it.copy(decodedInvoice = invoice) else it
    }

    private suspend fun proceedWithOnchainPayment(
        send: SendUiState,
        paymentTerms: PaykitRequestPayment?,
        incomingPaymentRequest: PaykitPaymentRequest?,
        preparedPaymentProofRequest: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
        amount: ULong,
        allowanceAttemptId: String?,
        reviewedFeeSats: ULong,
        session: Long,
    ) {
        val proofPreparation = incomingPaymentRequest?.let { paymentProofPreparation(contactPaymentContext, send) }
        val originalPayer = preparedPaymentProofRequest?.let {
            paykitPaymentProofRepo.captureOriginalOnchainPayer(it).getOrElse { error ->
                releasePrivatePaymentListIfNeeded(contactPaymentContext)
                cancelPaymentProofPreparation(preparedPaymentProofRequest)
                releaseUnsentPayment(allowanceAttemptId, session)
                handlePaymentPreparationFailure(error, contactPaymentContext, isSendCurrent = session == sendSession)
                return
            }
        }
        var proofRequest = preparedPaymentProofRequest
        var paymentProofStarted = false
        var sendAttempted = false
        val answer = paidAnyway?.takeIf { it.session == session }
        val new = answer?.new ?: newPayment(send)
        sendOnchain(
            send = send,
            amount = amount,
            requestId = incomingPaymentRequest?.id,
            payerIdentity = originalPayer,
            contactPublicKey = contactPaymentContext?.publicKey,
            paymentDeadlineAt = incomingPaymentRequest?.submissionDeadline(paymentTerms),
            beforeSendAttempt = {
                if (preparedPaymentProofRequest != null) {
                    markOnchainPaymentStarted(
                        incomingPaymentRequest,
                        send.address,
                        amount,
                        contactPaymentContext = contactPaymentContext,
                    ).getOrThrow()
                    paymentProofStarted = true
                    paykitPaymentProofRepo.verifyOriginalOnchainPayer(
                        preparedPaymentProofRequest,
                        requireNotNull(originalPayer),
                    ).getOrThrow()
                }
                incomingPaymentRequest?.let { paykitPaymentRequestRepo.ensurePaymentAllowed(it).getOrThrow() }
                sendAttempted = true
            },
            approvedMiningFeeSats = reviewedFeeSats,
            reviewHigherFee = { receipt ->
                reviewPreparedFee(receipt, reviewedFeeSats, session)
                // The request and its payer are checked again, since the renewed approval can come much later.
                if (preparedPaymentProofRequest != null) {
                    paykitPaymentProofRepo.verifyOriginalOnchainPayer(
                        preparedPaymentProofRequest,
                        requireNotNull(originalPayer),
                    ).getOrThrow()
                }
                incomingPaymentRequest?.let { paykitPaymentRequestRepo.ensurePaymentAllowed(it).getOrThrow() }
            },
            recheckBeforeSubmission = { receipt ->
                earlierPayment.onPrepared(answer?.question, new, receipt)
                incomingPaymentRequest?.let { paykitPaymentRequestRepo.ensurePaymentAllowed(it).getOrThrow() }
            },
        ).onSuccess { outcome ->
            proofRequest = null
            when (outcome) {
                is OnchainSendOutcome.Accepted -> {
                    Logger.info("Accepted on-chain send", context = TAG)
                    completeOnchainPaymentProofInBackground(
                        incomingPaymentRequest,
                        outcome.txid,
                        proofPreparation,
                        paymentTerms?.quoteId,
                        outcome,
                    )
                    finishManualAllowancePayment(allowanceAttemptId, succeeded = true, transactionId = outcome.txid)
                    onSendSuccess(
                        NewTransactionSheetDetails(
                            type = NewTransactionSheetType.ONCHAIN,
                            direction = NewTransactionSheetDirection.SENT,
                            paymentHashOrTxId = outcome.txid,
                            sats = (outcome.amountSats ?: amount).toLong(),
                            isLoadingDetails = true,
                        ),
                        contactPaymentContext = contactPaymentContext,
                        paidSession = session,
                    )
                    if (incomingPaymentRequest == null) {
                        withContext(NonCancellable) {
                            lightningRepo.completeAcceptedOrdinaryFollowup(outcome.txid)
                        }
                    }
                    activityRepo.syncActivities()
                    _successSendUiState.update { it.copy(isLoadingDetails = false) }
                }

                is OnchainSendOutcome.Rejected -> {
                    finishManualAllowancePayment(allowanceAttemptId, succeeded = null)
                    val wait = savingsWait(hardwareWalletId = null)
                    toast(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(sendErrorTitle(wait)),
                        description = context.refusalText(outcome.reason, wait),
                    )
                    showUnresolvedOnchainSend(
                        outcome.txid,
                        amount,
                        incomingPaymentRequest,
                        refusalReason = outcome.reason
                    )
                }

                is OnchainSendOutcome.Unknown -> {
                    finishManualAllowancePayment(allowanceAttemptId, succeeded = null)
                    showUnresolvedOnchainSend(outcome.txid, amount, incomingPaymentRequest)
                }
            }
        }.onFailure { error ->
            handleOnchainPaymentFailure(
                error = error,
                amount = amount,
                sendAttempted = sendAttempted,
                paymentProofStarted = paymentProofStarted,
                incomingPaymentRequest = incomingPaymentRequest,
                preparedPaymentProofRequest = proofRequest,
                contactPaymentContext = contactPaymentContext,
                allowanceAttemptId = allowanceAttemptId,
                session = session,
            )
        }
    }

    private fun isUnsentBlockedRequest(
        sendAttempted: Boolean,
        previous: OnchainSendAttempt?,
        request: PaykitPaymentRequest?,
    ): Boolean = !sendAttempted && previous != null && request != null && previous.requestId != request.id

    private suspend fun handleOnchainPaymentFailure(
        error: Throwable,
        amount: ULong,
        sendAttempted: Boolean,
        paymentProofStarted: Boolean,
        incomingPaymentRequest: PaykitPaymentRequest?,
        preparedPaymentProofRequest: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
        session: Long,
        allowanceAttemptId: String? = null,
    ) {
        val unresolved = error is OnchainSendPendingError || error is OnchainSendBlockedError ||
            error is OnchainSendAttemptUnreadableError ||
            (sendAttempted && error !is OnchainSendNotDispatchedError)
        if (unresolved) {
            Logger.warn("On-chain payment outcome is uncertain after send started", error, context = TAG)
            val previous = (error as? OnchainSendBlockedError)?.attempt
            val unsentRequest = isUnsentBlockedRequest(sendAttempted, previous, incomingPaymentRequest)
            finishManualAllowancePayment(allowanceAttemptId, succeeded = if (unsentRequest) false else null)
            if (!sendAttempted) {
                releasePrivatePaymentListIfNeeded(contactPaymentContext)
                takeBackPaidAnyway(session)
            }
            if (!paymentProofStarted) cancelPaymentProofPreparation(preparedPaymentProofRequest)
            if (previous != null &&
                (incomingPaymentRequest == null || previous.requestId != incomingPaymentRequest.id)
            ) {
                clearCancelledContactContext(contactPaymentContext)
            }
            val priorAccepted = previous?.takeIf {
                it.hasPositiveEvidence && it.txid != null && !it.isTransfer &&
                    incomingPaymentRequest != null && it.requestId == incomingPaymentRequest.id
            }
            if (priorAccepted != null) {
                val txid = requireNotNull(priorAccepted.txid)
                onSendSuccess(
                    NewTransactionSheetDetails(
                        type = NewTransactionSheetType.ONCHAIN,
                        direction = NewTransactionSheetDirection.SENT,
                        paymentHashOrTxId = txid,
                        sats = priorAccepted.paidSats.toLong(),
                        isLoadingDetails = false,
                    ),
                    contactPaymentContext = contactPaymentContext,
                    paidSession = session,
                )
                return
            }
            if (previous != null && previous.hasPositiveEvidence && previous.txid != null &&
                !previous.isTransfer && previous.requestId == null
            ) {
                // Finish the earlier payment, but this blocked confirmation did not send the new payment.
                runSuspendCatching { lightningRepo.completeAcceptedOrdinaryFollowup(previous.txid) }
                    .onFailure { Logger.warn("Failed to finish earlier ordinary send locally", it, context = TAG) }
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.wallet__error_sending_title),
                    description = context.getString(R.string.wallet__send_pending__blocked_new_send),
                )
                if (isSendShown(session)) hideSheet()
                return
            }
            previous?.refusalReason?.let {
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.wallet__error_sending_title),
                    description = it,
                )
            }
            val unresolvedRequestId = if (previous != null) previous.requestId else incomingPaymentRequest?.id
            if (previous != null && session == sendSession) {
                followEarlierSend(unresolvedRequestId, previous.paidSats)
                _sendUiState.update { it.copy(address = previous.address) }
            }
            uncertainOnchainPaymentRequestId = unresolvedRequestId
            paykitPaymentProofRepo.onchainPaymentResolutions.value
                .firstOrNull {
                    it.requestId == unresolvedRequestId &&
                        PubkyPublicKeyFormat.matches(pubkyRepo.publicKey.value, it.identity)
                }
                ?.let {
                    handlePaykitOnchainPaymentResolution(it)
                    return
                }
            showUnresolvedOnchainSend(
                txid = (error as? OnchainSendPendingError)?.txid ?: previous?.txid,
                amount = previous?.paidSats ?: amount,
                requestId = unresolvedRequestId,
                refusalReason = previous?.refusalReason,
            )
            return
        }
        if (paymentProofStarted) {
            incomingPaymentRequest?.let { paykitPaymentProofRepo.failOnchainPayment(it) }
        }
        releaseUnsentPayment(allowanceAttemptId, session)
        releasePrivatePaymentListIfNeeded(contactPaymentContext)
        cancelPaymentProofPreparation(preparedPaymentProofRequest)
        if (error is OnchainSendNotDispatchedError) paykitPaymentProofRepo.reconcile()
        showOnchainPaymentFailure(error, contactPaymentContext, session)
    }

    private fun isSendShown(session: Long) = session == sendSession && currentSheet.value is Sheet.Send

    private suspend fun showOnchainPaymentFailure(
        error: Throwable,
        contactPaymentContext: ContactPaymentContext?,
        session: Long,
    ) {
        val cancelled = error.cause as? PreparedFeeReviewCancelledError
        val isInterrupted = error.cause is OnchainSendReviewInterruptedError
        if (cancelled != null || isInterrupted) {
            Logger.info("Cancelled on-chain send at its prepared fee review", context = TAG)
            if (cancelled?.isNotified == false) return
            toastFeeChangedNotSent()
            // The cleanup before this can outlast the send, so only the sheet of that same send is closed.
            if (isSendShown(session) && (cancelled?.closesSend == true || isInterrupted)) hideSheet()
            return
        }
        if (error.cause is EarlierPaymentNotReplacedError && isSendShown(session)) {
            askAgainToReplace(session)
            return
        }
        val newAmountSats = (error.cause as? OnchainSendChangedError)?.newAmountSats
        if (newAmountSats != null && isSendShown(session) && contactPaymentContext?.incomingPaymentRequest == null) {
            askForChangedAmount(newAmountSats)
            return
        }
        Logger.error("Error sending onchain payment", error, context = TAG)
        val isSendCurrent = session == sendSession
        val hasOwnScreen = contactPaymentContext?.isInitialSubscriptionPayment != true
        val reason = OnchainError.of(error)
        if (error.isCoinGone && hasOwnScreen && isSendShown(session) && askWithOtherCoins(session)) return
        if (reason != null && hasOwnScreen && isSendShown(session) && showRefusalOnReview(reason, session)) return
        val refusalText = reason?.refusalOnSend()?.let { context.textOf(it) }
        if (isSendCurrent && !hasOwnScreen) {
            val shown = refusalText?.let { AppError(it, error) } ?: error
            setSendEffect(SendEffect.NavigateToError(shown.toSendFailureDetails(context, _sendUiState.value.address)))
        } else {
            val wait = savingsWait(hardwareWalletId = null, error)
            val text = if (error.isUnsentWithoutServer) {
                context.getString(R.string.wallet__send_server_unreachable)
            } else {
                refusalText ?: error.message ?: context.getString(R.string.common__error_body)
            }
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(sendErrorTitle(wait)),
                description = context.refusalText(text, wait),
            )
            if (isSendShown(session)) hideSheet()
        }
    }

    /** Nothing was sent, as savings can send another amount now than the one approved. Shows it for a new swipe. */
    private suspend fun askForChangedAmount(amountSats: ULong) {
        Logger.info("Asking to approve the changed amount of a send of everything", context = TAG)
        _sendUiState.update {
            it.copy(
                amount = amountSats,
                isAmountInputValid = amountSats > Defaults.dustLimit.toULong(),
                shouldConfirmPay = false,
                showSanityWarningDialog = null,
                confirmedWarnings = persistentListOf(),
            )
        }
        toastAmountChanged(amountSats)
        setSendEffect(SendEffect.ReviewAgain)
        refreshOnchainSendIfNeeded()
    }

    private suspend fun toastAmountChanged(amountSats: ULong) = toast(
        type = Toast.ToastType.WARNING,
        title = context.getString(R.string.wallet__send_amount_changed_title),
        description = context.getString(R.string.wallet__send_amount_changed)
            .replace("{amount}", "$BITCOIN_SYMBOL ${formatMoneyValue(amountSats)}"),
        testTag = "SendAmountChangedToast",
    )

    /**
     * Nothing was sent, as a coin of this payment was spent meanwhile. Coins that Bitkit picked are picked again and
     * shown with their fee for a new swipe. Coins the user picked stay, with the reason. False when the payment cannot
     * be shown again.
     */
    private suspend fun askWithOtherCoins(session: Long): Boolean {
        val before = _sendUiState.value
        if (before.payMethod != SendMethod.ONCHAIN || before.hardwareWalletId != null) return false
        // Its answer was for the coins that are gone
        paidAnyway = null
        _sendUiState.update {
            it.copy(
                shouldConfirmPay = false,
                showSanityWarningDialog = null,
                confirmedWarnings = persistentListOf(),
            )
        }
        if (!settingsStore.data.first().coinSelectAuto) {
            val refusal = SendRefusal(context.getString(R.string.wallet__send_error_coin_gone), activityId = null)
            _sendUiState.update { if (it.session == session) it.copy(refusal = refusal) else it }
            return true
        }
        refreshOnchainSendIfNeeded { _sendUiState.update { it.copy(selectedUtxos = null) } }?.join()
        if (!isSendShown(session)) return true
        val after = _sendUiState.value
        val feeSats = after.onchainFeeUi.sats
        when {
            !after.isAmountInputValid -> toastInsufficientSavings(hardwareWalletId = null)
            feeSats == null -> return false
            after.amount != before.amount -> toastAmountChanged(after.amount)
            else -> toastCoinsChanged(feeSats, isFeeChanged = feeSats != before.onchainFeeUi.sats)
        }
        setSendEffect(SendEffect.ReviewAgain)
        return true
    }

    private suspend fun toastCoinsChanged(feeSats: Long, isFeeChanged: Boolean) = toast(
        type = Toast.ToastType.WARNING,
        title = context.getString(
            if (isFeeChanged) {
                R.string.lightning__spending_confirm__fees_changed_title
            } else {
                R.string.wallet__error_sending_title
            }
        ),
        description = context.getString(R.string.wallet__send_coins_changed)
            .replace("{amount}", "$BITCOIN_SYMBOL ${formatMoneyValue(feeSats.toULong())}"),
        testTag = "SendCoinsChangedToast",
    )

    /**
     * Shows the prepared send on the confirmation and returns once it is approved again, by the swipe and the PIN or
     * biometrics the first approval used. Throws when the send is cancelled, no longer the one on screen, or not
     * approved within [PREPARED_FEE_REVIEW_TIMEOUT]. The held transaction keeps the fee rate it was prepared at.
     */
    private suspend fun reviewPreparedFee(receipt: OnchainPreparedReceipt, reviewedFeeSats: ULong, session: Long) =
        withContext(Dispatchers.Main.immediate) {
            val feeSats = requireNotNull(receipt.miningFeeSats)
            check(feeSats <= Long.MAX_VALUE.toULong())
            val increase = formatMoneyValue(feeSats.safe() - reviewedFeeSats.safe())
            // The send was authorized, so leaving its confirmation before the review must not drop it silently.
            if (session != sendSession || currentSheet.value !is Sheet.Send || !isSendReviewVisible ||
                receipt.address != _sendUiState.value.address
            ) {
                throw PreparedFeeReviewCancelledError(isNotified = true)
            }
            val review = PreparedFeeReview(feeSats)
            preparedFeeReview = review
            Logger.info("Asking to approve prepared fee '$feeSats' above reviewed '$reviewedFeeSats'", context = TAG)
            _sendUiState.update {
                it.copy(
                    amount = receipt.amountSats,
                    onchainFeeUi = it.onchainFeeUi.copy(sats = feeSats.toLong(), isLoading = false),
                    confirmedWarnings = it.confirmedWarnings
                        .filterNot { warning ->
                            warning == SanityWarning.FEE_OVER_HALF_VALUE || warning == SanityWarning.FEE_OVER_10_USD
                        }
                        .toImmutableList(),
                    showSanityWarningDialog = null,
                    shouldConfirmPay = false,
                    isPreparedFeeReview = true,
                )
            }
            toast(
                type = Toast.ToastType.INFO,
                title = context.getString(R.string.lightning__spending_confirm__fees_changed_title),
                description = context.getString(R.string.lightning__spending_confirm__fees_changed_network)
                    .replace("{amount}", "$BITCOIN_SYMBOL $increase"),
            )
            try {
                val isApproved = withTimeoutOrNull(PREPARED_FEE_REVIEW_TIMEOUT) {
                    val dismissal = launch {
                        currentSheet.first { it !is Sheet.Send }
                        review.answer.complete(false)
                    }
                    review.answer.await().also { dismissal.cancel() }
                }
                val current = _sendUiState.value
                val isSameSend = session == sendSession && current.amount == receipt.amountSats &&
                    current.address == receipt.address && current.onchainFeeUi.sats == feeSats.toLong()
                when {
                    isApproved == false -> throw PreparedFeeReviewCancelledError(isNotified = review.isRouteLost)
                    isApproved == null || !isSameSend -> {
                        throw PreparedFeeReviewCancelledError(isNotified = true, closesSend = session == sendSession)
                    }
                }
            } finally {
                if (preparedFeeReview === review) {
                    preparedFeeReview = null
                    _sendUiState.update { it.copy(isPreparedFeeReview = false) }
                }
            }
        }

    /** Whether the send sheet shows the confirmation or its PIN check, the only screens a fee review can use. */
    fun onSendReviewVisible(isVisible: Boolean) {
        isSendReviewVisible = isVisible
        if (isVisible) return
        preparedFeeReview?.isRouteLost = true
        cancelPreparedFeeReview()
    }

    private fun toastFeeChangedNotSent() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            // A review can end while the app is in the background, where its toast would expire unseen.
            if (isPaymentRequestPollingStopped.value) {
                isPaymentRequestPollingStopped.first { !it }
                _isAuthenticated.first { it }
            }
            toast(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.lightning__spending_confirm__fees_changed_title),
                description = context.getString(R.string.wallet__send_fee_changed_not_sent),
            )
        }
    }

    private fun cancelPreparedFeeReview() {
        preparedFeeReview?.answer?.complete(false)
    }

    suspend fun retryOriginalOnchainSend(
        original: OnchainSendAttempt,
        feeRateSatsPerVByte: ULong,
        approvePrepared: suspend (OnchainPreparedReceipt, List<SanityWarning>) -> Unit = { _, _ -> },
    ): Result<OnchainSendOutcome> {
        // Kept for the end: an accepted payment can take its request off the lists
        val request = original.requestId?.let { id ->
            (paykitPaymentRequestRepo.pendingRequests.value + paykitPaymentRequestRepo.paymentRequestHistory.value)
                .firstOrNull { it.id == id }
        }
        val paymentDeadline = authorizeSendAgain(OnchainSendAgain(original)).getOrElse {
            if (it !is TransferUnavailableError) return Result.failure(it)
            Logger.warn("Stopped retrying a transfer to spending: transfers are unavailable", context = TAG)
            showSheet(Sheet.TransferUnavailable)
            return Result.failure(
                IllegalStateException(context.getString(R.string.lightning__transfer_unavailable__nav_title))
            )
        }
        // A Spark exit needs the amount it asked for, and one that cannot be read may be the one that is paid
        val isExitFunding = runSuspendCatching { paykitPaymentProofRepo.isSparkExitFunding(original) }
            .getOrDefault(true)
        val result = lightningRepo.retryOriginalOnchainSend(
            original.attemptId,
            original.walletId,
            feeRateSatsPerVByte,
            follower = onchainPaymentFollowers,
            paymentDeadlineAt = paymentDeadline,
            mayPayLess = !isExitFunding,
            approvePrepared = { receipt ->
                val fee = requireNotNull(receipt.miningFeeSats)
                check(fee <= Long.MAX_VALUE.toULong())
                val feeInUsd = currencyRepo.convertSatsToFiat(fee.toLong(), USD).getOrNull()
                val warnings = buildList {
                    if (fee > receipt.amountSats / 2uL) add(SanityWarning.FEE_OVER_HALF_VALUE)
                    if (feeInUsd != null && feeInUsd.value > BigDecimal(TEN_USD)) add(SanityWarning.FEE_OVER_10_USD)
                }
                approvePrepared(receipt, warnings)
            },
        ) { attempt ->
            check(
                attempt.attemptId == original.attemptId && attempt.requestId == original.requestId &&
                    attempt.orderId == original.orderId && attempt.payerIdentity == original.payerIdentity
            )
            check(authorizeSendAgain(OnchainSendAgain(attempt)).getOrThrow() == paymentDeadline)
        }
        if (result.getOrNull() is OnchainSendOutcome.Accepted) {
            runSuspendCatching {
                val winner = lightningRepo.currentOnchainSendAttempt() ?: return@runSuspendCatching
                if (request != null) {
                    paykitPaymentProofRepo.completeRecoveredOnchainPayment(request, winner)
                } else {
                    lightningRepo.completeAcceptedOrdinaryFollowup(requireNotNull(winner.txid))
                }
            }.onFailure { Logger.warn("Failed to finish original recovered send locally", it, context = TAG) }
        }
        return result
    }

    fun onRecoveredTransfer(original: OnchainSendAttempt) {
        viewModelScope.launch {
            runSuspendCatching {
                val current = lightningRepo.currentOnchainSendAttempt() ?: return@runSuspendCatching
                if (current != original || !current.isTransfer || current.requestId != null) return@runSuspendCatching
                if (!current.hasPositiveEvidence || !current.localFollowupComplete) return@runSuspendCatching
                if (current.txid == null) return@runSuspendCatching
                if (current.isSparkFunding && lightningRepo.isFundingFollowedOnScreen(current.attemptId)) {
                    // The open funding screen settles it at the speed the user chose and moves on to Setting Up.
                    hideSheet()
                    return@runSuspendCatching
                }
                if (current.isSparkFunding) {
                    lightningRepo.followRecoveredSparkFunding(current)
                    hideSheet()
                    // Leave the funding flow, whose confirm screen would offer the sent transfer again.
                    mainScreenEffect(MainScreenEffect.Navigate(Routes.Home, clearStack = true))
                    return@runSuspendCatching
                }
                if (current.transferContext == null || current.orderId == null) return@runSuspendCatching
                hideSheet()
                mainScreenEffect(MainScreenEffect.Navigate(Routes.Home, clearStack = true))
            }.onFailure { Logger.warn("Failed to open recovered transfer", it, context = TAG) }
        }
    }

    /** Opens Payment Pending for a transfer whose signed funding was not accepted, so it can be retried. */
    fun showPendingTransfer(attempt: OnchainSendAttempt) {
        if (!attempt.isTransfer || !attempt.blocksNextSend) return
        showSheet(
            Sheet.Send(
                SendRoute.Pending(
                    paymentHash = attempt.txid.orEmpty(),
                    amount = attempt.paidSats.toLong(),
                    observeResolution = false,
                    isOnchain = true,
                    walletId = attempt.walletId,
                    refusalReason = attempt.refusalReason,
                )
            )
        )
    }

    /** Payment Pending shows an earlier payment from here on: its end is not the one of the send it stopped. */
    private fun followEarlierSend(requestId: PaykitPaymentRequestId?, amountSats: ULong) = _sendUiState.update {
        val isSameRequest = requestId != null && requestId == it.incomingPaymentRequestId
        it.copy(
            incomingPaymentRequestId = requestId,
            isPaymentRequest = requestId != null,
            isInitialSubscriptionPayment = it.isInitialSubscriptionPayment && isSameRequest,
            selectedTags = if (isSameRequest) it.selectedTags else persistentListOf(),
            address = if (isSameRequest) it.address else "",
            amount = amountSats,
        )
    }

    private fun showUnresolvedOnchainSend(
        txid: String?,
        amount: ULong,
        request: PaykitPaymentRequest? = null,
        requestId: PaykitPaymentRequestId? = request?.id,
        refusalReason: String? = null,
    ) {
        uncertainOnchainPaymentRequestId = requestId
        setSendEffect(unresolvedOnchainSend(txid, amount, requestId, refusalReason))
    }

    private fun unresolvedOnchainSend(
        txid: String?,
        amount: ULong,
        requestId: PaykitPaymentRequestId?,
        refusalReason: String? = null,
    ) = SendEffect.NavigateToPending(
        paymentHash = txid ?: requestId?.paymentRequestId.orEmpty(),
        amount = amount.toLong(),
        observeResolution = false,
        isOnchain = true,
        refusalReason = refusalReason,
    )

    private suspend fun proceedWithSwapRoutedPayment(
        send: SendUiState,
        quote: PubkySwapRouteQuote,
        contactPaymentContext: ContactPaymentContext?,
        allowanceAttemptId: String?,
        session: Long,
    ) {
        val sendGeneration = sendStateGeneration
        // A payment edited from Amount in the same sheet holds a fresh quote or none, so the result is no longer its.
        val isSendCurrent = {
            sendGeneration == sendStateGeneration &&
                _sendUiState.value.paykitSwapRoute?.quote?.quoteId == quote.quoteId
        }
        val payment = pubkySwapsRouteRepo.commit(quote.quoteId).getOrElse {
            failSwapRoutedPayment(it, contactPaymentContext, allowanceAttemptId, session, isSendCurrent())
            return
        }
        Logger.info("Committed Pubky Swaps route '${payment.swapId}'", context = TAG)
        val holdPaymentHash = runSuspendCatching {
            requireNotNull((coreService.decode(payment.invoice) as? Scanner.Lightning)?.invoice) {
                "Swap hold invoice is not a Lightning invoice"
            }.paymentHash.toHex()
        }.getOrElse {
            // No hold payment goes out, so the provider never funds the swap.
            pubkySwapsRouteRepo.dropFailedSwap(payment.swapId)
            failSwapRoutedPayment(it, contactPaymentContext, allowanceAttemptId, session, isSendCurrent())
            return
        }
        // A failed hold payment closes the send through the node's failure event, like a regular Lightning send.
        if (isSendCurrent()) {
            _sendUiState.update {
                it.copy(paykitSwapRoute = it.paykitSwapRoute?.copy(holdPaymentHash = holdPaymentHash))
            }
        }
        val tagsSaved = saveSwapRouteTags(holdPaymentHash, send.selectedTags, send.address)
        // Recorded before the payment goes out, so a hold failing at any point stops the swap.
        pubkySwapsRouteRepo.watchHold(payment.swapId, holdPaymentHash)
        val holdFailure = viewModelScope.async(start = CoroutineStart.UNDISPATCHED) {
            lightningRepo.paymentEvents.watchUntil {
                when (it) {
                    is PaymentEvent.Failed if it.paymentHash == holdPaymentHash -> WatchResult.Complete(it.reason)
                    else -> WatchResult.Continue()
                }
            }
        }
        contactPaymentContext?.let {
            synchronized(contactPaymentContextLock) { pendingContactPaymentContexts[holdPaymentHash] = it }
        }
        committedSwap = CommittedSwap(session, holdPaymentHash, payment.deliveredSat)
        swapIdsByHoldHash[holdPaymentHash] = payment.swapId
        // The hold invoice settles only after the claim reveals the preimage, so its payment stays pending.
        lightningRepo.payInvoice(payment.invoice).onFailure {
            // Spark may have sent it, so an unknown outcome waits on the claim like a sent hold payment.
            if (it is PaymentPendingException) return@onFailure
            holdFailure.cancel()
            swapIdsByHoldHash.remove(holdPaymentHash)
            pubkySwapsRouteRepo.dropFailedSwap(payment.swapId)
            clearCommittedSwap(holdPaymentHash)
            clearPendingContactPaymentContext(holdPaymentHash)
            if (tagsSaved) preActivityMetadataRepo.deletePreActivityMetadata(holdPaymentHash)
            failSwapRoutedPayment(it, contactPaymentContext, allowanceAttemptId, session, isSendCurrent())
            return
        }
        // The provider settles the hold payment once it sees the claim, so the send waits on it as a pending Lightning
        // payment. Pending has no way back to Amount, where a fresh quote could pay the contact a second time.
        // A hold payment that failed before payInvoice returned already opened the error screen through its event.
        val holdFailedEarly = holdFailure.isCompleted
        if (!holdFailedEarly) pendingPaymentRepo.track(holdPaymentHash)
        if (!holdFailedEarly && isSendCurrent()) {
            synchronized(contactPaymentContextLock) { activeContactPaymentContext = null }
            setSendEffect(
                SendEffect.NavigateToPending(
                    paymentHash = holdPaymentHash,
                    amount = payment.deliveredSat.toLong(),
                    // The provider consumed the committed quote, so a retry re-quotes from the amount.
                    retryRoute = SendRetryRoute.Amount,
                ),
            )
        }
        // The claim wait can take minutes, so it runs outside this send's submission: other sends, backups and
        // Paykit's background work go on meanwhile.
        viewModelScope.launch {
            finishSwapRoutedPayment(
                SwapRoutedPayment(
                    payment = payment,
                    holdPaymentHash = holdPaymentHash,
                    tagsSaved = tagsSaved,
                    contactPaymentContext = contactPaymentContext,
                    allowanceAttemptId = allowanceAttemptId,
                    sendSession = session,
                ),
                holdFailure,
                isSendCurrent,
            )
        }
    }

    private suspend fun finishSwapRoutedPayment(
        swap: SwapRoutedPayment,
        holdFailure: Deferred<PaymentFailureReason?>,
        isSendCurrent: () -> Boolean,
    ) {
        val payment = swap.payment
        val holdPaymentHash = swap.holdPaymentHash
        // The send itself finishes on the hold payment's own events; this drives the swap to its claim.
        val claim = try {
            awaitSwapClaim(payment, holdFailure)
        } finally {
            holdFailure.cancel()
        }
        claim.onSuccess {
            swapIdsByHoldHash.remove(holdPaymentHash)
            finishManualAllowancePayment(swap.allowanceAttemptId, succeeded = true)
            Logger.info("Claimed Pubky Swaps route '${payment.swapId}' in '$it'", context = TAG)
        }.onFailure {
            if (it is PubkySwapClaimTimeoutException) {
                // The provider may still settle the hold payment, so the send stays pending on it.
                Logger.warn("Pubky Swaps route '${payment.swapId}' outcome unknown", it, context = TAG)
                return
            }
            // A failed hold payment keeps its hash on the send: its own failure handler may still be on its way to
            // the error screen and finds the send by that hash.
            clearSwapRouteQuote(isSendCurrent(), keepHoldPaymentHash = it is LightningPaymentFailedError)
            clearCommittedSwap(holdPaymentHash)
            swapIdsByHoldHash.remove(holdPaymentHash)
            finishManualAllowancePayment(swap.allowanceAttemptId, succeeded = false)
            clearPendingContactPaymentContext(holdPaymentHash)
            releaseSwapPrivatePaymentList(swap.contactPaymentContext)
            if (swap.tagsSaved) preActivityMetadataRepo.deletePreActivityMetadata(holdPaymentHash)
            if (it is LightningPaymentFailedError) {
                restoreSwapContact(swap)
                return
            }
            // A failed swap never reveals the preimage, so its hold payment cannot settle and a retry is safe.
            Logger.error("Failed Pubky Swaps route '${payment.swapId}'", it, context = TAG)
            pendingPaymentRepo.resolve(PendingPaymentResolution.Failure(holdPaymentHash))
            if (shouldNotifyPendingResolution(holdPaymentHash)) notifyPendingPaymentFailed()
        }
    }

    private fun restoreSwapContact(swap: SwapRoutedPayment) {
        if (swap.sendSession != sendSession) return
        synchronized(contactPaymentContextLock) {
            if (activeContactPaymentContext == null) activeContactPaymentContext = swap.contactPaymentContext
        }
    }

    /** A swap that failed before its hold payment went out moved no funds, so the send retries from the amount. */
    private suspend fun failSwapRoutedPayment(
        error: Throwable,
        contactPaymentContext: ContactPaymentContext?,
        allowanceAttemptId: String?,
        session: Long,
        isCurrent: Boolean,
    ) {
        clearSwapRouteQuote(isCurrent)
        releaseSwapPrivatePaymentList(contactPaymentContext)
        releaseUnsentPayment(allowanceAttemptId, session)
        if (!isCurrent) {
            handlePaymentPreparationFailure(error, contactPaymentContext, isSendCurrent = false)
            return
        }
        setSendEffect(
            SendEffect.NavigateToError(
                failure = error.toSendFailureDetails(context, paymentRequest = null),
                retryRoute = SendRetryRoute.Amount,
            ),
        )
        if (contactPaymentContext?.incomingPaymentRequest != null) {
            viewModelScope.launch {
                refreshIncomingPaykitPaymentRequests(PaykitPaymentRequestRefreshMode.STORED, forceFresh = true)
            }
        }
    }

    private fun showCommittedSwap(): Boolean {
        val swap = committedSwap?.takeIf { it.sendSession == sendSession } ?: return false
        setSendEffect(
            SendEffect.NavigateToPending(
                paymentHash = swap.holdPaymentHash,
                amount = swap.deliveredSat.toLong(),
                retryRoute = SendRetryRoute.Amount,
            ),
        )
        return true
    }

    private suspend fun releaseSwapPrivatePaymentList(context: ContactPaymentContext?) {
        val privatePaymentContext = context?.privatePaymentContext ?: return
        privatePaykitRepo.releasePrivatePaymentList(context.publicKey, privatePaymentContext)
    }

    private fun clearCommittedSwap(holdPaymentHash: String) {
        if (committedSwap?.holdPaymentHash == holdPaymentHash) committedSwap = null
    }

    private fun releaseFailedSwapHold(paymentHash: String) {
        // A failed hold payment paid the contact's list nothing; the swaps repo stops the swap itself.
        swapIdsByHoldHash.remove(paymentHash)?.let {
            val context = synchronized(contactPaymentContextLock) { pendingContactPaymentContexts[paymentHash] }
            viewModelScope.launch { releaseSwapPrivatePaymentList(context) }
        }
        val swap = committedSwap?.takeIf { it.holdPaymentHash == paymentHash } ?: return
        committedSwap = null
        if (swap.sendSession != sendSession) return
        synchronized(contactPaymentContextLock) {
            if (activeContactPaymentContext == null) {
                activeContactPaymentContext = pendingContactPaymentContexts[paymentHash]
            }
        }
    }

    private fun clearSwapRouteQuote(isSendCurrent: Boolean, keepHoldPaymentHash: Boolean = false) {
        if (!isSendCurrent) return
        _sendUiState.update {
            val route = it.paykitSwapRoute
            it.copy(
                paykitSwapRoute = route?.copy(
                    quote = null,
                    providerName = null,
                    holdPaymentHash = route.holdPaymentHash.takeIf { keepHoldPaymentHash },
                ),
                lightningFeeSats = 0,
            )
        }
    }

    private suspend fun awaitSwapClaim(
        payment: PubkySwapRoutePayment,
        holdFailure: Deferred<PaymentFailureReason?>,
    ): Result<String> = coroutineScope {
        val claim = async { pubkySwapsRouteRepo.awaitClaim(payment.swapId, holdFailure = holdFailure) }
        select {
            claim.onAwait { it }
            holdFailure.onAwait {
                Result.failure(LightningPaymentFailedError(reason = it, paymentRequest = payment.invoice))
            }
        }.also { claim.cancel() }
    }

    private suspend fun saveSwapRouteTags(paymentHash: String, tags: List<String>, address: String): Boolean {
        if (tags.isEmpty()) return false
        return preActivityMetadataRepo.savePreActivityMetadata(
            id = paymentHash,
            paymentHash = paymentHash,
            address = address,
            isReceive = false,
            tags = tags,
        ).isSuccess
    }

    private suspend fun proceedWithServiceRoutedPayment(
        send: SendUiState,
        paymentTerms: PaykitRequestPayment?,
        leg: ServiceRouteLeg,
        incomingPaymentRequest: PaykitPaymentRequest?,
        preparedPaymentProofRequest: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
        allowanceAttemptId: String?,
        session: Long,
    ) {
        uncertainSparkWithdrawal = null
        var earlierTxids: Set<String>? = null
        var authorizationError: Throwable? = null
        val txid = paykitRouteRepo.payServiceLeg(
            leg,
            contactPaymentContext?.publicKey,
            send.selectedTags,
            incomingPaymentRequest?.submissionDeadline(paymentTerms),
            recheckBeforeSend = {
                authorizationError = incomingPaymentRequest?.let {
                    paykitPaymentRequestRepo.ensurePaymentAllowed(it).exceptionOrNull()
                }
                authorizationError == null
            },
        ) {
            val earlier = lightningRepo.sparkWithdrawalTxidsTo(leg.endpoint.value)
            startSparkOnchainProof(
                leg = leg,
                incomingPaymentRequest = incomingPaymentRequest,
                preparedPaymentProofRequest = preparedPaymentProofRequest,
                contactPaymentContext = contactPaymentContext,
                earlierTxids = earlier,
            ).getOrThrow()
            earlierTxids = earlier
            true
        }.getOrElse {
            handleServiceLegFailure(
                error = it,
                authorizationError = authorizationError,
                leg = leg,
                earlierTxids = earlierTxids,
                incomingPaymentRequest = incomingPaymentRequest,
                preparedPaymentProofRequest = preparedPaymentProofRequest,
                contactPaymentContext = contactPaymentContext,
                allowanceAttemptId = allowanceAttemptId,
                session = session,
            )
            return
        }
        incomingPaymentRequest?.let { request ->
            // The journaled withdrawal and Spark's payment list let a later reconcile finish a proof that fails here.
            viewModelScope.launch { paykitPaymentProofRepo.completeSparkOnchainPayment(request, txid) }
        }
        finishManualAllowancePayment(allowanceAttemptId, succeeded = true, transactionId = txid)
        Logger.info("Paid Paykit contact through '${leg.service}'", context = TAG)
        onSendSuccess(
            NewTransactionSheetDetails(
                type = NewTransactionSheetType.ONCHAIN,
                direction = NewTransactionSheetDirection.SENT,
                paymentHashOrTxId = txid,
                sats = leg.deliveredSat.toLong(),
            ),
            contactPaymentContext = contactPaymentContext,
            paidSession = session,
        )
    }

    /**
     * Only a withdrawal Spark shows never sent is a definite failure: it releases the started proof, the private list
     * and the allowance attempt. Once a send was attempted and Spark can't tell yet, they stay, as on-chain.
     */
    @Suppress("LongParameterList")
    private suspend fun handleServiceLegFailure(
        error: Throwable,
        authorizationError: Throwable?,
        leg: ServiceRouteLeg,
        earlierTxids: Set<String>?,
        incomingPaymentRequest: PaykitPaymentRequest?,
        preparedPaymentProofRequest: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
        allowanceAttemptId: String?,
        session: Long,
    ) {
        // Spark refuses a send past its deadline, or one its balance can't cover, before it sends and clears its
        // journal, so no listing is needed.
        if (error is ServiceError.PaymentDeadlineExpired || error is SparkError.SendRefused ||
            error is ServiceError.PaymentStoppedAtSubmission
        ) {
            incomingPaymentRequest?.let { paykitPaymentProofRepo.releaseRefusedSparkOnchainProof(it) }
            // A request refused at its last check shows why, as a refusal up front does.
            val shown = authorizationError ?: error
            failServiceLegBeforeSend(
                shown,
                preparedPaymentProofRequest,
                contactPaymentContext,
                allowanceAttemptId,
                session,
            )
            return
        }
        // Registered before the outcome is read, so a journal that closes meanwhile still reaches this send.
        val attempt = leg.endpoint.value to leg.deliveredSat
        val sentKey: Any = incomingPaymentRequest?.id ?: attempt
        if (earlierTxids != null) {
            val pending = unresolvedOnchainSend(null, leg.deliveredSat, incomingPaymentRequest?.id)
            sentSend = SentSend(session, pending, key = sentKey)
        }
        incomingPaymentRequest?.let { paykitPaymentProofRepo.releaseUnsentSparkOnchainProof(it) }
        if (incomingPaymentRequest == null && earlierTxids != null) uncertainSparkWithdrawal = attempt
        val outcome = earlierTxids?.let {
            runSuspendCatching { lightningRepo.sparkWithdrawalOutcome(leg.endpoint.value, leg.deliveredSat, it) }
                .onFailure { Logger.warn("Failed to read a Spark withdrawal outcome", it, context = TAG) }
                .getOrDefault(SparkWithdrawalOutcome.Unknown)
        }
        if (incomingPaymentRequest == null && earlierTxids != null && uncertainSparkWithdrawal != attempt) {
            Logger.info("Settled a Spark withdrawal while its outcome was read", context = TAG)
            return
        }
        if (outcome == SparkWithdrawalOutcome.Unsent || outcome is SparkWithdrawalOutcome.Sent) {
            uncertainSparkWithdrawal = null
        }
        if (outcome is SparkWithdrawalOutcome.Sent) {
            // Spark already lists it, so the send succeeded: its proof's resolution may have gone by already.
            incomingPaymentRequest?.let { request ->
                viewModelScope.launch { paykitPaymentProofRepo.completeSparkOnchainPayment(request, outcome.txid) }
            }
            finishManualAllowancePayment(allowanceAttemptId, succeeded = true, transactionId = outcome.txid)
            onSendSuccess(
                sparkWithdrawalSent(outcome.txid, leg.deliveredSat),
                contactPaymentContext = contactPaymentContext,
                paidSession = session,
            )
            return
        }
        if (outcome != null && outcome != SparkWithdrawalOutcome.Unsent) {
            Logger.warn("Left a Spark withdrawal with an uncertain send result to Spark", error, context = TAG)
            finishManualAllowancePayment(allowanceAttemptId, succeeded = null)
            showUnresolvedOnchainSend(null, leg.deliveredSat, incomingPaymentRequest)
            return
        }
        clearSentSend(sentKey)
        failServiceLegBeforeSend(error, preparedPaymentProofRequest, contactPaymentContext, allowanceAttemptId, session)
    }

    private suspend fun failServiceLegBeforeSend(
        error: Throwable,
        preparedPaymentProofRequest: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
        allowanceAttemptId: String?,
        session: Long,
    ) {
        releasePrivatePaymentListIfNeeded(contactPaymentContext)
        cancelPaymentProofPreparation(preparedPaymentProofRequest)
        releaseUnsentPayment(allowanceAttemptId, session)
        handlePaymentPreparationFailure(error, contactPaymentContext, isSendCurrent = session == sendSession)
    }

    /**
     * Runs once the Spark withdrawal is prepared, right before it sends: checks the request may still be paid, then
     * marks its on-chain proof started for the leg's address and checks the original payer.
     */
    private suspend fun startSparkOnchainProof(
        leg: ServiceRouteLeg,
        incomingPaymentRequest: PaykitPaymentRequest?,
        preparedPaymentProofRequest: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
        earlierTxids: Set<String>,
    ): Result<Unit> = runSuspendCatching {
        val request = incomingPaymentRequest ?: return@runSuspendCatching
        paykitPaymentRequestRepo.ensurePaymentAllowed(request).getOrThrow()
        val prepared = preparedPaymentProofRequest
        if (prepared != null) {
            val originalPayer = paykitPaymentProofRepo.captureOriginalOnchainPayer(prepared).getOrThrow()
            val privateContext = contactPaymentContext?.privatePaymentContext
            paykitPaymentProofRepo.markSparkOnchainPaymentStarted(
                request = request,
                address = leg.endpoint.value,
                amountSats = leg.deliveredSat,
                privatePaymentListVersion = privateContext?.paymentListVersion,
                previousPrivatePaymentListVersion = privateContext?.previousPaymentListVersion,
                earlierWithdrawalTxids = earlierTxids,
            ).getOrThrow()
            paykitPaymentProofRepo.verifyOriginalOnchainPayer(prepared, originalPayer).getOrThrow()
        }
    }

    private suspend fun proceedWithLightningPayment(
        send: SendUiState,
        paymentTerms: PaykitRequestPayment?,
        incomingPaymentRequest: PaykitPaymentRequest?,
        preparedPaymentProofRequest: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
        amount: ULong,
        allowanceAttemptId: String?,
        session: Long,
    ) {
        val decodedInvoice = requireNotNull(send.decodedInvoice)
        val paymentAmount = if (decodedInvoice.amountSatoshis > 0uL) null else amount
        val displayAmountSats = decodedInvoice.amountSatoshis.takeIf { it > 0uL } ?: amount
        var proofRequest = preparedPaymentProofRequest
        var createdMetadataPaymentId: String? = null
        val paymentHash = decodedInvoice.paymentHash.toHex()
        // Paying again an invoice already paid this session shows its success again, so the swipe ends.
        val wasPaidBefore = synchronized(processedPaymentsLock) { paymentHash in processedPayments }
        associateLightningPaymentProof(incomingPaymentRequest, contactPaymentContext, send, paymentHash).onFailure {
            releasePrivatePaymentListIfNeeded(contactPaymentContext)
            cancelPaymentProofPreparation(proofRequest)
            releaseUnsentPayment(allowanceAttemptId, session)
            handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
            return
        }

        if (send.selectedTags.isNotEmpty()) {
            preActivityMetadataRepo.savePreActivityMetadata(
                id = paymentHash,
                paymentHash = paymentHash,
                address = send.address,
                isReceive = false,
                tags = send.selectedTags,
            ).onSuccess {
                createdMetadataPaymentId = paymentHash
            }
        }

        val lnurlComment = savePendingLnurlComment(send, decodedInvoice, paymentHash)
        // The node's payment events settle this attempt by hash, like an automatic one.
        allowanceAttemptId?.let { paykitAllowanceRepo.manualLightningPaymentSent(it, paymentHash) }

        var authorizationError: Throwable? = null
        // A request's authorization has no side effects, so it is checked again right before submission.
        val result = sendLightning(
            decodedInvoice.bolt11,
            paymentAmount,
            incomingPaymentRequest?.submissionDeadline(paymentTerms),
            rechecksAtSubmission = incomingPaymentRequest != null,
        ) {
            authorizationError = incomingPaymentRequest?.let {
                paykitPaymentRequestRepo.ensurePaymentAllowed(it).exceptionOrNull()
            }
            authorizationError == null
        }
        // A refusal ends the request only when nothing left: a Spark resend refused after an earlier try stays pending.
        val sentNothing = result.exceptionOrNull()?.let { error ->
            generateSequence(error) { it.cause }.any { it is PaymentAbortedBeforeSend } ||
                error.isStoppedAtSubmission()
        } == true
        authorizationError?.takeIf { sentNothing }?.let {
            allowanceAttemptId?.let { paykitAllowanceRepo.manualLightningPaymentRefused(it) }
            paykitPaymentProofRepo.failLightningPayment(paymentHash, incomingPaymentRequest?.id)
            releasePrivatePaymentListIfNeeded(contactPaymentContext)
            cancelPaymentProofPreparation(proofRequest)
            releaseUnsentPayment(allowanceAttemptId, session)
            createdMetadataPaymentId?.let { preActivityMetadataRepo.deletePreActivityMetadata(it) }
            lnurlComment?.let { activityRepo.clearPendingLightningMessage(paymentHash) }
            handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
            return
        }
        result.onSuccess { actualPaymentHash ->
            proofRequest = null
            Logger.info("Lightning send result payment hash: $actualPaymentHash", context = TAG)
            // A repeat sends nothing, so it shows what the earlier payment sent, also when its amount was typed.
            val sentSats = if (wasPaidBefore) earlierLightningSend(actualPaymentHash)?.value else null
            onSendSuccess(
                NewTransactionSheetDetails(
                    type = NewTransactionSheetType.LIGHTNING,
                    direction = NewTransactionSheetDirection.SENT,
                    paymentHashOrTxId = actualPaymentHash,
                    sats = (sentSats ?: displayAmountSats).toLong(),
                ),
                allowDuplicateHash = wasPaidBefore,
                contactPaymentContext = contactPaymentContext,
                paidSession = session,
            )
            lnurlComment?.let { activityRepo.setLightningMessageIfEmpty(paymentHash, it) }
        }.onFailure { error ->
            if (!clearFailedLightningPayment(paymentHash, error, incomingPaymentRequest?.id)) {
                val pendingHash = (error as? PaymentPendingException)?.paymentHash ?: paymentHash
                proofRequest = null
                Logger.info("Lightning payment pending", context = TAG)
                // A repeat of a pending payment shows what that payment sends, also when its amount was typed.
                val pendingSats = earlierLightningSendSats(pendingHash) ?: displayAmountSats
                val pending = SendEffect.NavigateToPending(pendingHash, pendingSats.toLong())
                // Marked before it is tracked, so its failure always finds the mark to clear
                sentSend = SentSend(session, pending, key = pendingHash)
                pendingPaymentRepo.track(pendingHash)
                preserveContactPaymentContext(pendingHash, contactPaymentContext)
                if (incomingPaymentRequest != null) refreshIncomingPaykitPaymentRequests()
                setSendEffect(pending)
                lnurlComment?.let { activityRepo.setLightningMessageIfEmpty(paymentHash, it) }
                resolveSettledPendingSend(pendingHash)
                return@onFailure
            }
            releasePrivatePaymentListIfNeeded(contactPaymentContext)
            cancelPaymentProofPreparation(proofRequest)
            releaseUnsentPayment(allowanceAttemptId, session)
            createdMetadataPaymentId?.let { preActivityMetadataRepo.deletePreActivityMetadata(it) }
            lnurlComment?.let { activityRepo.clearPendingLightningMessage(paymentHash) }
            Logger.error("Error sending lightning payment", error, context = TAG)
            val failure = when (error) {
                is LightningPaymentFailedError -> error.reason.toSendFailureDetails(context, error.paymentRequest)
                is SparkError.InvoiceExpired ->
                    PaymentFailureReason.PAYMENT_EXPIRED.toSendFailureDetails(context, decodedInvoice.bolt11)
                        .copy(message = context.getString(R.string.other__scan__error__expired))
                else -> error.toSendFailureDetails(context, send.currentLightningPaymentRequest())
            }
            if (session == sendSession) {
                setSendEffect(SendEffect.NavigateToError(failure))
            } else if (error !is LightningPaymentFailedError) {
                // The event of a payment that failed on its way tells it.
                notifyPaymentFailed(failure.message)
            }
        }
    }

    private suspend fun earlierLightningSendSats(paymentHash: String): ULong? {
        val sent = (activityRepo.getActivity(paymentHash).getOrNull() as? Activity.Lightning)?.v1
            ?.takeIf { it.txType == PaymentType.SENT && it.status != PaymentState.FAILED }
        if (sent != null) return sent.value
        val hash = paymentHash.lowercase()
        val cache = cacheStore.data.first()
        return cache.sparkSendAttempts[hash]?.amountSats?.takeIf { hash in cache.sparkUncertainSends }
    }

    private class LightningRepeat(val paymentHash: String, val bolt11: String, val earlierSentSats: ULong?)

    private suspend fun lightningRepeat(contactPaymentContext: ContactPaymentContext?): LightningRepeat? {
        if (contactPaymentContext != null) return null
        val state = _sendUiState.value
        if (state.payMethod != SendMethod.LIGHTNING || state.lnurl is LnurlParams.LnurlPay) return null
        if (state.routedPaykitRoute?.serviceLeg != null || state.activePaykitSwapRoute != null) return null
        val invoice = state.decodedInvoice ?: return null
        val paymentHash = invoice.paymentHash.toHex()
        // A send recorded without its invoice ("No invoice", "migrated:<id>") cannot tell which invoice it paid.
        val earlierSend = earlierLightningSend(paymentHash)?.takeIf { it.invoice.startsWith("ln", ignoreCase = true) }
        val wasPaidBefore = earlierSend != null ||
            synchronized(processedPaymentsLock) { paymentHash in processedPayments }
        if (!wasPaidBefore) return null
        val earlierSentSats = earlierSend?.takeIf { it.invoice.equals(invoice.bolt11, ignoreCase = true) }?.value
        return LightningRepeat(paymentHash, invoice.bolt11, earlierSentSats)
    }

    private suspend fun earlierLightningSend(paymentHash: String): LightningActivity? =
        (activityRepo.getActivity(paymentHash).getOrNull() as? Activity.Lightning)?.v1
            ?.takeIf { it.txType == PaymentType.SENT && it.status == PaymentState.SUCCEEDED }

    private fun alreadyPaidFailure(bolt11: String) = SendFailureDetails(
        message = context.getString(R.string.wallet__send_quickpay__already_paid),
        failureType = "DuplicatePayment",
        resetRoutingCachesOnRetry = false,
        paymentRequest = bolt11,
    )

    /** Resolves a pending send whose outcome was handled before it was tracked, which no later event resolves. */
    private suspend fun resolveSettledPendingSend(paymentHash: String) {
        val event = lightningRepo.settledSparkSendEvent(paymentHash) ?: return
        if (!pendingPaymentRepo.isPending(paymentHash)) return
        when (event) {
            is PaymentEvent.Successful if event.paymentHash == paymentHash -> {
                // The send screen may have moved on to another payment meanwhile, so only this send's contact counts.
                syncContactForActivity(paymentHash, isPendingOnly = true)
                pendingPaymentRepo.resolve(PendingPaymentResolution.Success(paymentHash, amountWithFeeSats = null))
            }

            is PaymentEvent.Failed if event.paymentHash == paymentHash -> {
                releaseFailedSwapHold(paymentHash)
                clearPendingContactPaymentContext(paymentHash)
                clearSentSend(paymentHash)
                pendingPaymentRepo.resolve(PendingPaymentResolution.Failure(paymentHash, event.reason))
            }

            else -> Unit
        }
    }

    private suspend fun savePendingLnurlComment(
        send: SendUiState,
        invoice: LightningInvoice,
        paymentHash: String,
    ): String? {
        if (send.lnurl !is LnurlParams.LnurlPay || send.comment.isBlank()) return null
        if (!invoice.description.isNullOrEmpty()) return null
        activityRepo.savePendingLightningMessage(paymentHash, send.comment)
        return send.comment
    }

    private suspend fun clearFailedLightningPayment(
        paymentHash: String,
        error: Throwable,
        requestId: PaykitPaymentRequestId?,
    ): Boolean = when (error) {
        is PaymentPendingException -> false
        else if requestId == null -> true
        else if error is LightningPaymentFailedError -> {
            paykitPaymentProofRepo.failLightningPayment(paymentHash, requestId)
            true
        }
        else -> paykitPaymentProofRepo.failLightningPayment(paymentHash, error, requestId)
    }

    private suspend fun prepareContactPayment(
        contactPaymentContext: ContactPaymentContext?,
        beforePrivateConsumption: (suspend () -> Result<Unit>)? = null,
    ): Boolean {
        if (isPreparedContactPayment(contactPaymentContext)) return true
        val session = sendSession
        if (!validateIncomingPaymentRequest(contactPaymentContext, session)) return false

        contactPaymentContext?.incomingPaymentRequest?.takeIf {
            beforePrivateConsumption != null || !it.requiresAcceptance ||
                requiresPrivatePaymentListConsumption(contactPaymentContext)
        }?.let { request ->
            paykitPaymentRequestRepo.claimForPayment(request).onFailure {
                handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
                return false
            }
        }
        if (session != sendSession) return false
        beforePrivateConsumption?.invoke()?.onFailure {
            releasePrivatePaymentListIfNeeded(contactPaymentContext)
            handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
            return false
        }
        consumePrivatePaymentListIfNeeded(contactPaymentContext).onFailure {
            handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
            return false
        }
        acceptIncomingPaymentRequestIfNeeded(contactPaymentContext).onFailure {
            releasePrivatePaymentListIfNeeded(contactPaymentContext)
            handlePaymentPreparationFailure(it, contactPaymentContext, isSendCurrent = session == sendSession)
            return false
        }
        synchronized(contactPaymentContextLock) {
            if (activeContactPaymentContext == contactPaymentContext) {
                preparedContactPaymentContext = contactPaymentContext
            }
        }
        return true
    }

    private fun isPreparedContactPayment(contactPaymentContext: ContactPaymentContext?): Boolean =
        contactPaymentContext != null &&
            synchronized(contactPaymentContextLock) { preparedContactPaymentContext == contactPaymentContext }

    private suspend fun preparePaymentProof(
        request: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
    ): Result<PaykitPaymentRequest?> {
        if (request == null) return Result.success(null)
        val preparation = runSuspendCatching { paymentProofPreparation(contactPaymentContext, _sendUiState.value) }
            .getOrElse { return Result.failure(it) }
        return paykitPaymentProofRepo.prepare(
            request = request,
            paymentEndpointIdentifier = preparation.endpointIdentifier,
            paymentAppId = preparation.appId,
            kind = preparation.kind,
            paymentTerms = paykitPaymentTerms,
        ).map { request }
    }

    private suspend fun associateLightningPaymentProof(
        request: PaykitPaymentRequest?,
        contactPaymentContext: ContactPaymentContext?,
        send: SendUiState,
        paymentHash: String,
    ): Result<Unit> = runSuspendCatching {
        if (request == null) return@runSuspendCatching
        val preparation = paymentProofPreparation(contactPaymentContext, send)
        paykitPaymentProofRepo.associateLightningPayment(
            request = request,
            paymentHash = paymentHash,
            paymentEndpointIdentifier = preparation.endpointIdentifier,
            paymentAppId = preparation.appId,
        ).getOrThrow()
    }

    private fun completeOnchainPaymentProofInBackground(
        request: PaykitPaymentRequest?,
        txId: String,
        preparation: PaymentProofPreparation?,
        quoteId: String?,
        acceptedOutcome: OnchainSendOutcome.Accepted? = null,
    ) {
        val paymentRequest = request ?: return
        if (preparation == null) return
        viewModelScope.launch {
            runSuspendCatching {
                paykitPaymentProofRepo.completeOnchainPayment(
                    request = paymentRequest,
                    txid = txId,
                    paymentEndpointIdentifier = preparation.endpointIdentifier,
                    paymentAppId = preparation.appId,
                    acceptedOutcome = acceptedOutcome,
                    conversionQuoteId = quoteId,
                )
                if (paymentRequest.billingPeriod != null) refreshIncomingPaykitPaymentRequests()
            }.onFailure {
                Logger.warn("Deferred on-chain Paykit proof completion for reconciliation", context = TAG)
            }
        }
    }

    private suspend fun markOnchainPaymentStarted(
        request: PaykitPaymentRequest?,
        address: String,
        amount: ULong,
        walletId: String = WalletScope.default,
        contactPaymentContext: ContactPaymentContext? = null,
    ): Result<Unit> = request?.let {
        val privateContext = contactPaymentContext?.privatePaymentContext
        paykitPaymentProofRepo.markOnchainPaymentStarted(
            it, address, amount, walletId,
            privatePaymentListVersion = privateContext?.paymentListVersion,
            previousPrivatePaymentListVersion = privateContext?.previousPaymentListVersion,
        )
    } ?: Result.success(Unit)

    private suspend fun cancelPaymentProofPreparation(request: PaykitPaymentRequest?) {
        request?.let { paykitPaymentProofRepo.cancelPreparation(it) }
    }

    private fun paymentProofPreparation(
        contactPaymentContext: ContactPaymentContext?,
        send: SendUiState,
    ): PaymentProofPreparation {
        val methodId = send.paykitMethod()
        val appId = contactPaymentContext?.privatePaymentContext?.paymentAppsByEndpoint?.get(methodId.rawValue)
            ?: throw PaykitPaymentRequestError.RequestUnavailable
        return PaymentProofPreparation(
            endpointIdentifier = methodId.rawValue,
            appId = appId,
            kind = if (methodId.isOnchain) PaykitPaymentProofKind.Onchain else PaykitPaymentProofKind.Lightning,
        )
    }

    private suspend fun hasMismatchedIncomingPaymentRequest(contactPaymentContext: ContactPaymentContext?): Boolean {
        val incomingPaymentRequest = contactPaymentContext?.incomingPaymentRequest ?: return false
        if (_sendUiState.value.paykitUsesUsdt) {
            return runCatching {
                val terms = incomingPaymentRequest.payment(
                    MethodId.UsdtArbitrum,
                    Clock.System.now(),
                    paykitPaymentTerms?.quoteId
                )
                terms != paykitPaymentTerms || !terms.isValid(Clock.System.now()) ||
                    terms.amount != paykitReviewedAmount
            }.getOrDefault(true)
        }
        if (!incomingPaymentRequest.acceptsPaymentAmount(
                _sendUiState.value.amount,
                _sendUiState.value.paykitMethod(),
                paykitPaymentTerms,
                Clock.System.now()
            )
        ) {
            return true
        }
        return _sendUiState.value.payMethod == SendMethod.LIGHTNING &&
            _sendUiState.value.decodedInvoice?.let { !incomingPaymentRequest.acceptsLightningInvoice(it) } == true
    }

    private suspend fun PaykitPaymentRequest.acceptsLightningInvoice(invoice: LightningInvoice): Boolean =
        withContext(bgDispatcher) {
            val amountMsats = runCatching { Bolt11.parse(invoice.bolt11).amountMsat }
                .getOrElse { return@withContext false }
            acceptsLightningInvoiceAmountMsats(amountMsats, paykitPaymentTerms, Clock.System.now())
        }

    private suspend fun validateIncomingPaymentRequest(
        contactPaymentContext: ContactPaymentContext?,
        session: Long,
    ): Boolean {
        if (!_sendUiState.value.paykitUsesUsdt &&
            contactPaymentContext?.incomingPaymentRequest?.let { paykitUsdtPayments.hasBinding(it.id) } == true
        ) {
            rejectMismatchedPaymentRequest()
            return false
        }
        val incomingPaymentRequest = contactPaymentContext?.incomingPaymentRequest
        val state = _sendUiState.value
        val missingRequest = state.isPaymentRequest && incomingPaymentRequest == null
        val invoiceAmountMismatch = state.fixedLightningAmount?.let { it != state.amount } == true
        val isMismatched = missingRequest || invoiceAmountMismatch ||
            hasMismatchedIncomingPaymentRequest(contactPaymentContext)
        if (incomingPaymentRequest != null && !isMismatched) paykitPaymentRequestRepo.syncPaymentProofs()
        // None of this is about the send that replaced this one meanwhile.
        if (session != sendSession) return false
        if (isMismatched) {
            rejectMismatchedPaymentRequest()
            return false
        }
        if (incomingPaymentRequest != null && !paykitPaymentRequestRepo.isPending(incomingPaymentRequest)) {
            toast(PaykitPaymentRequestError.RequestUnavailable)
            hideSheet()
            return false
        }
        return true
    }

    private fun rejectMismatchedPaymentRequest() {
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.wallet__toast_payment_failed_title),
            description = context.getString(R.string.wallet__payment_request_mismatch),
            testTag = "PaymentFailedToast",
        )
        clearIncomingPaymentRequestTarget()
    }

    private fun getLnurlInvoiceFetchErrorMessage(error: Throwable): String = when (error) {
        is LnurlPayInvoiceMismatchError -> context.getString(R.string.lightning__order_state__payment_canceled)
        else -> context.getString(R.string.wallet__error_lnurl_invoice_fetch)
    }

    /** Records the withdraw Confirm the Send sheet shows: its back stack entry's id, or null on any other step. */
    fun onWithdrawConfirmVisit(visit: String?) {
        withdrawConfirmVisit = visit
    }

    /** Records whether the Send sheet is on a step that picks a recipient, such as Enter Manually or Contacts. */
    fun onRecipientStepShown(isShown: Boolean) {
        isRecipientStepShown = isShown
    }

    fun onConfirmWithdraw() {
        _sendUiState.update { it.copy(isLoading = true) }
        // A late result belongs to the Send it started in: closing that Send or scanning another one starts a new
        // session, whose sheet and screens the result must neither close nor replace.
        val session = sendSession
        val k1 = (_sendUiState.value.lnurl as? LnurlParams.LnurlWithdraw)?.data?.k1
        // The Send still shows this withdrawal: another sheet can replace it without a new session, and a recipient
        // being prepared after Back holds the session until its state resets
        val ownsSend = {
            session == sendSession && currentSheet.value is Sheet.Send &&
                (_sendUiState.value.lnurl as? LnurlParams.LnurlWithdraw)?.data?.k1 == k1
        }
        // Back to Amount leaves this Confirm, so the result must not act on a Confirm shown again in the same Send
        val visit = withdrawConfirmVisit
        val isCurrentWithdrawal = { ownsSend() && visit == withdrawConfirmVisit }
        // Amount's Continue waits while loading, so the same Send clears it even when the payer has left Confirm
        val endLoading = { if (ownsSend()) _sendUiState.update { it.copy(isLoading = false) } }
        val onWithdrawFailed = {
            endLoading()
            if (isCurrentWithdrawal()) {
                setSendEffect(SendEffect.NavigateToWithdrawError)
            } else {
                // The payer left this Confirm or closed its Send: the failure is told without replacing what they see
                toast(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.other__lnurl_withdr_error),
                    description = context.getString(R.string.wallet__withdraw_error),
                )
            }
        }
        viewModelScope.launch {
            val lnurl = _sendUiState.value.lnurl as? LnurlParams.LnurlWithdraw

            if (lnurl == null) {
                onWithdrawFailed()
                return@launch
            }

            val invoice = if (lnurl.data.isFixedAmount()) {
                lightningRepo.createInvoiceMsats(
                    amountMsats = lnurl.data.maxWithdrawable,
                    description = lnurl.data.defaultDescription,
                    expirySeconds = LNURL_WITHDRAW_EXPIRY_SEC,
                )
            } else {
                val withdrawAmountSats = _sendUiState.value.amount.coerceAtLeast(
                    msatFloorOf(lnurl.data.minWithdrawable ?: 0u)
                )
                _sendUiState.update { it.copy(amount = withdrawAmountSats) }
                lightningRepo.createInvoice(
                    amountSats = withdrawAmountSats,
                    description = lnurl.data.defaultDescription,
                    expirySeconds = LNURL_WITHDRAW_EXPIRY_SEC,
                )
            }.getOrNull()

            if (invoice == null) {
                onWithdrawFailed()
                return@launch
            }

            lightningRepo.requestLnurlWithdraw(
                k1 = lnurl.data.k1,
                callback = lnurl.data.callback,
                paymentRequest = invoice
            ).onSuccess {
                toast(
                    type = Toast.ToastType.SUCCESS,
                    title = context.getString(R.string.other__lnurl_withdr_success_title),
                    description = context.getString(R.string.other__lnurl_withdr_success_msg),
                )
                endLoading()
                // The withdrawal is done, so its Send closes even when the payer went Back to Amount: its k1 is spent
                // The next payment being picked in this Send holds its session until a scan resets it, and closing
                // would drop what was typed or scanned
                val isPickingNext = isRecipientStepShown || sendVisitScanJob?.isActive == true
                if (!ownsSend() || isPickingNext) return@onSuccess
                hideSheet()
                mainScreenEffect(MainScreenEffect.Navigate(Routes.Home))
            }.onFailure {
                onWithdrawFailed()
            }
        }
    }

    fun onClickActivityDetail() {
        val details = _transactionSheet.value
        details.usdtTransferId?.let {
            hideNewTransactionSheet()
            navigateToUsdtActivity(it)
            return
        }
        details.activityId?.let {
            hideNewTransactionSheet()
            mainScreenEffect(
                MainScreenEffect.Navigate(
                    Routes.ActivityDetail(it, details.activityWalletId)
                )
            )
            return
        }

        val activityType = _transactionSheet.value.type.toActivityFilter()
        val txType = _transactionSheet.value.direction.toTxType()
        val paymentHashOrTxId = _transactionSheet.value.paymentHashOrTxId ?: return
        val activityWalletId = _transactionSheet.value.activityWalletId ?: WalletScope.default
        _transactionSheet.update { it.copy(isLoadingDetails = true) }
        viewModelScope.launch {
            activityRepo.findActivityByPaymentId(
                paymentHashOrTxId = paymentHashOrTxId,
                type = activityType,
                txType = txType,
                retry = activityWalletId == WalletScope.default,
                walletId = activityWalletId,
            ).onSuccess { activity ->
                hideNewTransactionSheet()
                _transactionSheet.update { it.copy(isLoadingDetails = false) }
                val nextRoute = Routes.ActivityDetail(activity.rawId(), activity.walletId())
                mainScreenEffect(MainScreenEffect.Navigate(nextRoute))
            }.onFailure { e ->
                Logger.error(msg = "Activity not found", context = TAG)
                toast(e)
                _transactionSheet.update { it.copy(isLoadingDetails = false) }
            }
        }
    }

    fun onClickSendDetail() {
        val activityType = _successSendUiState.value.type.toActivityFilter()
        val txType = _successSendUiState.value.direction.toTxType()
        val paymentHashOrTxId = _successSendUiState.value.paymentHashOrTxId ?: return
        val activityWalletId = _successSendUiState.value.activityWalletId ?: WalletScope.default
        _successSendUiState.update { it.copy(isLoadingDetails = true) }
        viewModelScope.launch {
            activityRepo.findActivityByPaymentId(
                paymentHashOrTxId = paymentHashOrTxId,
                type = activityType,
                txType = txType,
                retry = activityWalletId == WalletScope.default,
                walletId = activityWalletId,
            ).onSuccess { activity ->
                hideSheet()
                _successSendUiState.update { it.copy(isLoadingDetails = false) }
                val nextRoute = Routes.ActivityDetail(activity.rawId(), activity.walletId())
                mainScreenEffect(MainScreenEffect.Navigate(nextRoute))
            }.onFailure { e ->
                Logger.error(msg = "Activity not found", context = TAG)
                toast(e)
                _successSendUiState.update { it.copy(isLoadingDetails = false) }
            }
        }
    }

    private suspend fun sendOnchain(
        send: SendUiState,
        amount: ULong,
        requestId: PaykitPaymentRequestId? = null,
        payerIdentity: String? = null,
        contactPublicKey: String? = null,
        paymentDeadlineAt: Instant? = null,
        beforeSendAttempt: suspend () -> Unit = {},
        onBroadcast: suspend (String) -> Unit = {},
        approvedMiningFeeSats: ULong? = null,
        reviewHigherFee: (suspend (OnchainPreparedReceipt) -> Unit)? = null,
        recheckBeforeSubmission: suspend (OnchainPreparedReceipt) -> Unit = {},
    ): Result<OnchainSendOutcome> = lightningRepo.sendOnChain(
        address = send.address,
        sats = amount,
        speed = send.speed,
        utxosToSpend = send.selectedUtxos,
        feeRates = send.feeRates,
        isMaxAmount = requestId == null && send.payMethod == SendMethod.ONCHAIN && send.isMaxAmount,
        tags = send.selectedTags,
        requestId = requestId,
        payerIdentity = payerIdentity,
        contactPublicKey = contactPublicKey,
        paymentDeadlineAt = paymentDeadlineAt,
        beforeSendAttempt = beforeSendAttempt,
        onBroadcast = onBroadcast,
        approvedMiningFeeSats = approvedMiningFeeSats,
        reviewHigherFee = reviewHigherFee,
        recheckBeforeSubmission = recheckBeforeSubmission,
    )

    private suspend fun sendLightning(
        bolt11: String,
        amount: ULong? = null,
        paymentDeadlineAt: Instant? = null,
        rechecksAtSubmission: Boolean = false,
        onBeforeSend: suspend () -> Boolean,
    ): Result<String> {
        val sent = if (rechecksAtSubmission) {
            lightningRepo.payInvoiceRecheckedAtSubmission(
                bolt11,
                amount,
                paymentDeadlineAt,
                onBeforeSend = onBeforeSend
            )
        } else {
            lightningRepo.payInvoice(bolt11, amount, paymentDeadlineAt, onBeforeSend)
        }
        return sent.onSuccess { hash ->
            fun outcome(event: PaymentEvent): Result<String>? = when (event) {
                is PaymentEvent.Successful if event.paymentHash == hash -> Result.success(hash)
                is PaymentEvent.Failed if event.paymentHash == hash -> Result.failure(
                    LightningPaymentFailedError(reason = event.reason, paymentRequest = bolt11)
                )

                else -> null
            }
            // Wait until matching payment event is received (with timeout for hold invoices)
            val result = coroutineScope {
                val watch = async(start = CoroutineStart.UNDISPATCHED) {
                    lightningRepo.paymentEvents.watchUntil(LightningRepo.SEND_LN_TIMEOUT) {
                        outcome(it)?.let { result -> WatchResult.Complete(result) } ?: WatchResult.Continue()
                    }
                }
                // A node failure comes with its reason in the watched event, which the payment list does not carry.
                lightningRepo.settledSparkSendEvent(hash, includeNodeFailure = false)
                    ?.let(::outcome)
                    ?.also { watch.cancel() }
                    ?: watch.await()
            }
            return result ?: Result.failure(PaymentPendingException(hash))
        }
    }

    fun clearClipboardForAutoRead() {
        viewModelScope.launch {
            val isAutoReadClipboardEnabled = settingsStore.data.first().enableAutoReadClipboard
            if (isAutoReadClipboardEnabled) {
                context.setClipboardText("")
            }
        }
    }

    fun resetQuickPay() = _quickPayData.update { null }

    /**
     * Leaves QuickPay for the swipe review. QuickPay takes a fixed invoice before the scan marks its amount
     * valid, so it is marked here as the fixed LNURL-pay path does: the request sets the amount, and paying
     * checks the funds. A check against the spending limit here could run before the node publishes it and
     * keep Swipe to Pay disabled.
     *
     * Returns false, closing the send, when its invoice has expired: one is opened only to replay a payment in flight,
     * which has ended since or crossed a lock.
     */
    fun fallBackFromQuickPay(): Boolean {
        resetQuickPay()
        if (_sendUiState.value.decodedInvoice?.hasExpiredByNow() == true) {
            rejectExpiredInvoiceScan()
            return false
        }
        _sendUiState.update { it.copy(isAmountInputValid = it.isAmountInputValid || it.amount > 0uL) }
        return true
    }

    /** [LightningInvoice.isExpired] is read when the invoice is decoded, so it misses one that expires afterwards. */
    private fun LightningInvoice.hasExpiredByNow() = isExpired ||
        timestampSeconds.safe() + expirySeconds.safe() <= Clock.System.now().epochSeconds.toULong()

    /**
     * Whether the QuickPay screen may start paying [request] now: the wallet is unlocked and has not locked since
     * the scan that made the request. Otherwise whoever unlocked did not choose the payment, so it goes to review.
     */
    fun canStartQuickPay(request: QuickPayRequest): Boolean =
        _isAuthenticated.value && request.lockGeneration == lockGeneration

    fun navigateToUsdtDeposits() {
        viewModelScope.launch {
            hideSheet()
            mainScreenEffect(MainScreenEffect.Navigate(Routes.UsdtDeposits))
        }
    }

    fun navigateToUsdtActivity(transferId: String) {
        viewModelScope.launch {
            hideSheet()
            mainScreenEffect(MainScreenEffect.Navigate(Routes.UsdtActivity(transferId)))
        }
    }

    fun navigateToActivity(activityRawId: String, walletId: String? = null) {
        viewModelScope.launch {
            hideSheet()
            mainScreenEffect(MainScreenEffect.Navigate(Routes.ActivityDetail(activityRawId, walletId)))
        }
    }

    fun navigateToReportIssue(prefillMessage: String) {
        viewModelScope.launch {
            hideSheet()
            mainScreenEffect(MainScreenEffect.Navigate(Routes.ReportIssue(prefillMessage)))
        }
    }

    private fun cancelOnchainSendRefresh() {
        val job = onchainSendRefreshJob
        onchainSendRefreshJob = null
        job?.cancel()
    }

    /**
     * Records whether the payer is approving the send: from the swipe gesture, through its warning, PIN or biometrics,
     * until the payment starts or Confirm can be swiped again.
     */
    fun onSendApprovalChange(isPending: Boolean) = isSendApprovalPending.update { isPending }

    /**
     * Starts the approval as the payer releases the swipe, before its animation ends, so a sync landing meanwhile does
     * not change the amount or fee on screen. Refuses it if one is already changing them, or has changed them from what
     * [shown] had when the payer swiped.
     */
    fun onSendSwipeRelease(shown: SendUiState): Boolean {
        val state = _sendUiState.value
        if (state.session != shown.session || state.session != sendSession || !state.canSwipeToPay()) return false
        if (state.hasOtherOnchainCostThan(shown) || isSwipeTaken()) return false
        onSendApprovalChange(true)
        return true
    }

    private fun isSendApprovedOrPending() = isSendApprovalPending.value || isSendSwipeRunning.value

    /**
     * Estimates the Savings send on screen again from the coins a sync found. The fee shows as loading at once, so a
     * swipe cannot confirm the earlier one meanwhile. A send being approved keeps the fee the payer saw: it syncs
     * before it goes out, with a higher fee reviewed again, and is refreshed here only if the approval ends unpaid.
     */
    private suspend fun refreshSendAfterSavingsSync() {
        while (true) {
            if (isSendApprovedOrPending()) {
                combine(isSendApprovalPending, isSendSwipeRunning) { _, _ -> isSendApprovedOrPending() }.first { !it }
            }
            // A running refresh can have more to do than the fee, such as opening Confirm, so it is not replaced
            val runningRefresh = onchainSendRefreshJob?.takeIf { it.isActive } ?: break
            runningRefresh.join()
        }
        if (!isSendSheetShownOrPending() || confirmedSendSession == sendSession) return
        // A hardware wallet's send does not depend on the Savings sync
        if (_sendUiState.value.hardwareWalletId != null) return
        refreshOnchainSendIfNeeded {
            // Coins auto-selected from the cached wallet may be gone after the sync, so they are picked again
            if (!settingsStore.data.first().coinSelectAuto) return@refreshOnchainSendIfNeeded
            _sendUiState.update { if (it.hardwareWalletId == null) it.copy(selectedUtxos = null) else it }
        }
    }

    /** Recheck the max sendable, reselect utxos for current amount & speed, then refresh fees using updated utxos */
    private fun refreshOnchainSendIfNeeded(
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        prepare: (suspend () -> Unit)? = null,
    ): Job? {
        val generation = sendStateGeneration
        val currentState = _sendUiState.value
        if (prepare == null && (
                currentState.payMethod != SendMethod.ONCHAIN ||
                    currentState.amount == 0uL || currentState.address.isEmpty()
                )
        ) {
            return null
        }

        return launchOnchainFeeRefresh(generation, walletGeneration) {
            prepare?.invoke()
            requireCurrentPaymentPreparation(walletGeneration)
            if (generation != sendStateGeneration) return@launchOnchainFeeRefresh
            refreshMaxSendOnchain()
            requireCurrentPaymentPreparation(walletGeneration)
            if (generation != sendStateGeneration) return@launchOnchainFeeRefresh
            val currentState = _sendUiState.value
            if (currentState.payMethod != SendMethod.ONCHAIN ||
                currentState.amount == 0uL || currentState.address.isEmpty()
            ) {
                updateOnchainFeeUi { it.copy(isLoading = false) }
                return@launchOnchainFeeRefresh
            }
            val settings = settingsStore.data.first()
            requireCurrentPaymentPreparation(walletGeneration)
            if (generation != sendStateGeneration) return@launchOnchainFeeRefresh
            // preselect utxos for deterministic fee estimation
            if (
                currentState.hardwareWalletId == null &&
                settings.coinSelectAuto &&
                currentState.selectedUtxos == null
            ) {
                lightningRepo.getFeeRateForSpeed(currentState.speed, currentState.feeRates)
                    .mapCatching { satsPerVByte ->
                        requireCurrentPaymentPreparation(walletGeneration)
                        if (generation != sendStateGeneration) throw CancellationException("Send state changed")
                        lightningRepo.determineUtxosToSpend(
                            sats = currentState.amount,
                            satsPerVByte = satsPerVByte,
                            address = currentState.address,
                            toReplace = coinsToReplace(currentState),
                        )
                    }
                    .onSuccess { utxos ->
                        requireCurrentPaymentPreparation(walletGeneration)
                        if (generation != sendStateGeneration) return@onSuccess
                        _sendUiState.update { it.copy(selectedUtxos = utxos?.toImmutableList()) }
                    }
            }
            requireCurrentPaymentPreparation(walletGeneration)
            if (generation != sendStateGeneration) return@launchOnchainFeeRefresh
            // Each hardware fee is a compose of several seconds on the single core queue; signing
            // would wait behind the other speeds, so they are estimated when the picker opens.
            refreshOnchainFeeUi(walletGeneration, selectedSpeedOnly = currentState.hardwareWalletId != null)
        }
    }

    private fun launchOnchainFeeRefresh(
        generation: Long,
        walletGeneration: Long?,
        refresh: suspend () -> Unit,
    ): Job? {
        if (generation != sendStateGeneration || !connectionRecovery.isCurrentGeneration(walletGeneration) ||
            _sendUiState.value.isRetainedHardwarePayment
        ) {
            return null
        }
        updateOnchainFeeUi { it.copy(isLoading = true) }
        cancelOnchainSendRefresh()
        val job = viewModelScope.launch(bgDispatcher, start = CoroutineStart.LAZY) { refresh() }
        onchainSendRefreshJob = job
        job.invokeOnCompletion { cause ->
            if (cause != null) {
                _sendUiState.update {
                    if (onchainSendRefreshJob !== job || generation != sendStateGeneration ||
                        !connectionRecovery.isCurrentGeneration(walletGeneration) || it.isRetainedHardwarePayment
                    ) {
                        it
                    } else {
                        it.copy(
                            onchainFeeUi = OnchainFeeUi(
                                rate = FeeRate.fromSpeed(it.speed),
                                requiresRefresh = true,
                            ),
                        )
                    }
                }
            }
            if (onchainSendRefreshJob === job) onchainSendRefreshJob = null
        }
        job.start()
        return job
    }

    /**
     * Moves a Max send to the max sendable to this recipient at the selected speed, so the confirmed figure matches
     * what the drain delivers. Any other amount is kept as entered and marked invalid when it no longer fits.
     */
    private suspend fun refreshMaxSendOnchain() {
        val generation = sendStateGeneration
        val state = _sendUiState.value
        if (state.payMethod != SendMethod.ONCHAIN || state.hardwareWalletId != null || state.paykitUsesUsdt) return
        // a payment request fixes the amount, so it is never lowered to the max or sent as a drain
        val isFixedAmount = activeIncomingPaymentRequest() != null
        if (state.amount == 0uL || state.address.isEmpty()) return

        val max = lightningRepo.quoteMaxSend(
            address = state.address,
            speed = state.speed,
            feeRates = state.feeRates,
            picked = state.selectedUtxos,
        ).getOrElse {
            // The rate is too low, which says nothing about the amount
            if (OnchainError.of(it) is OnchainError.ReplacementFeeTooLow) return
            null
        }?.recipientAmountSats?.takeIf { it > 0uL }

        if (max == null) {
            if (isFixedAmount) return
            // the cached max is priced at the default speed, so draining on it can deliver another amount
            _sendUiState.update {
                if (generation != sendStateGeneration || it.divergedFrom(state)) return@update it
                it.copy(isMaxAmount = false)
            }
            return
        }

        if (state.isMaxAmount && !isFixedAmount) {
            if (state.amount != max) {
                Logger.info(
                    "Updating max amount '${state.amount}' to '$max' at speed '${state.speed.serialized()}'",
                    context = TAG,
                )
            }
            _sendUiState.update {
                if (generation != sendStateGeneration || it.divergedFrom(state)) return@update it
                // validateAmount caps at the cached max, which a max at a cheaper speed can exceed
                it.copy(amount = max, isAmountInputValid = max > Defaults.dustLimit.toULong())
            }
            return
        }

        // Not the cached max, which is updated only after the sync that can have started this refresh
        val isAmountInputValid = state.amount > Defaults.dustLimit.toULong() && state.amount <= max
        _sendUiState.update {
            if (generation != sendStateGeneration || it.divergedFrom(state)) return@update it
            it.copy(isAmountInputValid = isAmountInputValid)
        }
        if (state.amount <= max || generation != sendStateGeneration || _sendUiState.value.divergedFrom(state)) return
        toastInsufficientSavings(hardwareWalletId = null, shortfall = state.amount.safe() - max.safe())
    }

    private fun SendUiState.hasOtherOnchainCostThan(shown: SendUiState) = payMethod == SendMethod.ONCHAIN &&
        (amount != shown.amount || onchainFeeUi.sats != shown.onchainFeeUi.sats)

    private fun SendUiState.divergedFrom(snapshot: SendUiState) = amount != snapshot.amount ||
        payMethod != snapshot.payMethod ||
        address != snapshot.address ||
        speed != snapshot.speed ||
        hardwareWalletId != snapshot.hardwareWalletId

    /**
     * With [selectedSpeedOnly], only the selected speed's fee is estimated and `estimates` is left
     * empty, so opening the speed picker estimates the rest ([SendEvent.SpeedAndFee]).
     */
    private suspend fun refreshOnchainFeeUi(
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        selectedSpeedOnly: Boolean = false,
    ) = withContext(bgDispatcher) {
        requireCurrentPaymentPreparation(walletGeneration)
        val generation = sendStateGeneration
        val currentState = _sendUiState.value
        if (currentState.isRetainedHardwarePayment) return@withContext
        updateOnchainFeeUi { it.copy(isLoading = true) }

        if (selectedSpeedOnly) {
            val fee = if (currentState.feeRates?.getSatsPerVByteFor(currentState.speed) != 0u) {
                getFeeEstimate(currentState.speed, walletGeneration)
            } else {
                0
            }
            requireCurrentPaymentPreparation(walletGeneration)
            if (generation != sendStateGeneration) return@withContext
            updateOnchainFeeUi {
                OnchainFeeUi(
                    rate = FeeRate.fromSpeed(currentState.speed),
                    sats = fee.takeIf { sats -> sats > 0 },
                    isLoading = false,
                )
            }
            return@withContext
        }

        val speeds = listOf(
            TransactionSpeed.Fast,
            TransactionSpeed.Medium,
            TransactionSpeed.Slow,
            when (val speed = currentState.speed) {
                is TransactionSpeed.Custom -> speed
                else -> TransactionSpeed.Custom(0u)
            }
        )

        var refusal: OnchainRefusal? = null
        val estimates = coroutineScope {
            speeds.map { speed ->
                async {
                    val rate = FeeRate.fromSpeed(speed)
                    val fee = if (currentState.feeRates?.getSatsPerVByteFor(speed) != 0u) {
                        getFeeEstimate(speed, walletGeneration) {
                            if (speed == currentState.speed) refusal = it.refusalOnSend()
                        }
                    } else {
                        0
                    }
                    rate to fee
                }
            }.awaitAll().toMap()
        }
        requireCurrentPaymentPreparation(walletGeneration)
        if (generation != sendStateGeneration) return@withContext
        val rate = FeeRate.fromSpeed(currentState.speed)
        _sendUiState.update {
            if (it.speed != currentState.speed) return@update it
            it.copy(
                minFeeRate = refusal?.minFeeRate ?: it.minFeeRate,
                feeRefusal = refusal?.let { reason -> context.textOf(reason) },
            )
        }

        updateOnchainFeeUi {
            OnchainFeeUi(
                rate = rate,
                sats = estimates[rate]?.takeIf { sats -> sats > 0 },
                estimates = estimates.toImmutableMap(),
                isLoading = false,
            )
        }
    }

    private fun updateOnchainFeeUi(transform: (OnchainFeeUi) -> OnchainFeeUi) {
        _sendUiState.update {
            if (it.isRetainedHardwarePayment || it.isPreparedFeeReview) {
                it
            } else {
                it.copy(onchainFeeUi = transform(it.onchainFeeUi))
            }
        }
    }

    private suspend fun estimateLightningRoutingFeesIfNeeded(
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
    ) {
        requireCurrentPaymentPreparation(walletGeneration)
        val generation = sendStateGeneration
        val currentState = _sendUiState.value
        if (currentState.payMethod != SendMethod.LIGHTNING) return
        // A Spark leg pays the contact's other endpoint, so its fee is the leg's, never the retained invoice's.
        if (currentState.routedPaykitRoute?.serviceLeg != null) return
        val decodedInvoice = currentState.decodedInvoice ?: return

        val feeResult = if (decodedInvoice.amountSatoshis > 0uL) {
            lightningRepo.estimateRoutingFees(decodedInvoice.bolt11)
        } else {
            lightningRepo.estimateRoutingFeesForAmount(decodedInvoice.bolt11, currentState.amount)
        }

        requireCurrentPaymentPreparation(walletGeneration)
        feeResult.onSuccess { fee ->
            _sendUiState.update {
                if (generation != sendStateGeneration || it.routedPaykitRoute?.serviceLeg != null) return@update it
                it.copy(
                    lightningFeeSats = fee.toLong(),
                    lastLightningFee = fee.toLong(),
                )
            }
        }
    }

    /** Until a channel is usable only Spark can take the amount, even with the node running. */
    private fun onlySparkTakesInvoiceAmount(state: SendUiState): Boolean {
        val lightning = lightningRepo.lightningState.value
        val hasUsableChannels = lightning.nodeLifecycleState.isRunning() && lightning.channels.any { it.isUsable }
        return state.isAmountlessLightningInvoice && !hasUsableChannels && lightningRepo.canSendWithSpark(1u)
    }

    private fun estimateMaxAmountRoutingFee(quote: SendEvent.EstimateMaxRoutingFee) {
        val session = sendSession
        val current = _sendUiState.value
        if (current.payMethod != SendMethod.LIGHTNING || current.decodedInvoice?.bolt11 != quote.bolt11) return
        if (acceptedAmountInvoice == (session to quote.bolt11)) return
        maxRoutingFeeJob?.cancel()
        // Any rail's late reserve can lower the limit, so Continue waits for the quote before it leaves Amount
        val pendingInvoice = quote.bolt11.takeIf { current.isAmountlessLightningInvoice }
        _sendUiState.update { it.copy(pendingSparkMaxInvoice = pendingInvoice) }
        maxRoutingFeeJob = viewModelScope.launch {
            val fee = if (quote.maxSendSats == 0uL) {
                0uL
            } else {
                lightningRepo.estimateMaxSendFee(quote.bolt11, quote.maxSendSats).getOrElse { error ->
                    Logger.warn("Failed to estimate routing fee for max amount", error, context = TAG)
                    0uL
                }
            }
            ensureActive()
            _sendUiState.update { state ->
                if (session != sendSession || state.payMethod != SendMethod.LIGHTNING ||
                    state.decodedInvoice?.bolt11 != quote.bolt11
                ) {
                    return@update state
                }
                val valid = if (state.isAmountlessLightningInvoice) {
                    validateAmount(state.amount, routingFee = fee)
                } else {
                    state.isAmountInputValid
                }
                state.copy(estimatedRoutingFee = fee, isAmountInputValid = valid, pendingSparkMaxInvoice = null)
            }
        }
    }

    private suspend fun getFeeEstimate(
        speed: TransactionSpeed? = null,
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
        onRateTooLow: (OnchainError.ReplacementFeeTooLow) -> Unit = {},
    ): Long {
        requireCurrentPaymentPreparation(walletGeneration)
        val currentState = _sendUiState.value
        val hardwareWalletId = currentState.hardwareWalletId
        if (hardwareWalletId != null) {
            val selectedSpeed = speed ?: currentState.speed
            val satsPerVByte = currentState.feeRates?.getSatsPerVByteFor(selectedSpeed) ?: 0u
            if (satsPerVByte == 0u) return 0
            return hwWalletRepo.estimateFundingMiningFee(
                walletId = hardwareWalletId,
                address = currentState.address,
                sats = currentState.amount,
                satsPerVByte = satsPerVByte.toULong(),
            ).also { requireCurrentPaymentPreparation(walletGeneration) }.getOrNull()?.toLong() ?: 0
        }
        // A max send is prepared as a drain, whose fee can be above the one of a fixed send of the same amount.
        val drainFee = if (currentState.isMaxAmount && currentState.payMethod == SendMethod.ONCHAIN) {
            lightningRepo.quoteMaxSend(
                address = currentState.address,
                speed = speed ?: currentState.speed,
                feeRates = currentState.feeRates,
                picked = currentState.selectedUtxos,
            ).also { requireCurrentPaymentPreparation(walletGeneration) }
                .getOrElse {
                    (OnchainError.of(it) as? OnchainError.ReplacementFeeTooLow)?.let { reason ->
                        onRateTooLow(reason)
                        return 0
                    }
                    null
                }?.takeIf { it.recipientAmountSats > 0uL }?.feeSats
        } else {
            null
        }
        if (drainFee != null) return drainFee.toLong()
        return lightningRepo.calculateTotalFee(
            amountSats = currentState.amount,
            address = currentState.address,
            speed = speed ?: currentState.speed,
            utxosToSpend = currentState.selectedUtxos,
            feeRates = currentState.feeRates,
            // A fee that is not known stays open: a guess turns rates off and is approved by the swipe
            allowFallback = false,
        ).also { requireCurrentPaymentPreparation(walletGeneration) }.onFailure {
            (OnchainError.of(it) as? OnchainError.ReplacementFeeTooLow)?.let(onRateTooLow)
        }.getOrDefault(0u).toLong()
    }

    suspend fun resetSendState(
        contactPaymentProfile: PubkyProfile? = null,
        isPaymentRequest: Boolean = false,
        paymentRequestNote: String? = null,
        isMerchantPaymentRequest: Boolean = false,
        hardwareWalletId: String? = activeHardwareWalletId,
        isSubscriptionPayment: Boolean = false,
        isInitialSubscriptionPayment: Boolean = false,
        incomingPaymentRequestId: PaykitPaymentRequestId? = null,
        selectedTags: ImmutableList<String> = persistentListOf(),
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
    ): Boolean {
        if (!canPrepareSend(walletGeneration)) return false
        val speed = settingsStore.data.first().defaultTransactionSpeed
        if (!canPrepareSend(walletGeneration)) return false
        blocktankRepo.refreshInfo()
        if (!canPrepareSend(walletGeneration)) return false
        val rates = blocktankRepo.blocktankState.value.info?.onchain?.feeRates
        val hardwareAvailableSats = hardwareWalletId?.let { hardwareEstimatedAvailable(it, speed, rates) } ?: 0uL
        if (!canPrepareSend(walletGeneration)) return false
        sendStateGeneration++
        sendSession++
        refreshSendSwipeRunning()
        cancelPreparedFeeReview()
        // A payment still running for the send this replaces, or left at its signing, must not block the next.
        if (confirmedPaymentSubmission != null || !isSoftwarePaymentSubmissionActive) {
            releaseConfirmedPaymentSubmission()
        }
        addressValidationJob?.cancel()
        paykitReviewedAmount = null
        paykitAmountConversion = PaykitAmountConversion()
        paykitPaymentTerms = null
        val heldRequestNote = incomingPaymentRequestId?.let { earlierPayment.noteOnRequest(it) }
        _sendUiState.update {
            SendUiState(
                session = sendSession,
                speed = speed,
                feeRates = rates,
                onchainFeeUi = OnchainFeeUi(rate = FeeRate.fromSpeed(speed)),
                contactPaymentProfile = contactPaymentProfile,
                isPaymentRequest = isPaymentRequest,
                paymentRequestNote = paymentRequestNote,
                isMerchantPaymentRequest = isMerchantPaymentRequest,
                hardwareWalletId = hardwareWalletId,
                hardwareWalletName = hardwareWalletId?.let { walletId ->
                    hwWalletRepo.wallets.value.find { it.id == walletId }?.name
                },
                hardwareAvailableSats = hardwareAvailableSats,
                isFundingSourceLoading = it.isFundingSourceLoading,
                isSubscriptionPayment = isSubscriptionPayment,
                isInitialSubscriptionPayment = isInitialSubscriptionPayment,
                initialSubscriptionPaymentAutoStartPending = isInitialSubscriptionPayment,
                requiresAmountReview = activeIncomingPaymentRequest()?.pricing?.conversion != null,
                incomingPaymentRequestId = incomingPaymentRequestId,
                selectedTags = selectedTags,
                heldRequestNote = heldRequestNote,
            )
        }
        return true
    }

    private suspend fun requireCurrentPaymentPreparation(walletGeneration: Long?) {
        currentCoroutineContext().ensureActive()
        if (!canPrepareSend(walletGeneration)) throw CancellationException("Payment preparation owner changed")
    }

    private suspend fun canPrepareSend(walletGeneration: Long?): Boolean {
        val generation = sendStateGeneration
        val preparation = paymentRequestPreparation.value
        val payment = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
        return isWalletReadyForSend(walletGeneration) &&
            generation == sendStateGeneration && preparation === paymentRequestPreparation.value &&
            synchronized(contactPaymentContextLock) { activeContactPaymentContext } == payment
    }

    private suspend fun isWalletReadyForSend(walletGeneration: Long?): Boolean {
        currentCoroutineContext().ensureActive()
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return false
        val pending = runSuspendCatching { backupRepo.hasPendingWalletRestore() }
            .onFailure {
                Logger.warn("Unable to read required wallet recovery before payment entry", it, context = TAG)
            }
            .getOrDefault(true)
        currentCoroutineContext().ensureActive()
        return !pending && connectionRecovery.isCurrentGeneration(walletGeneration)
    }
    // endregion

    // region TxSheet
    fun enabledTransactionSheet(enabled: Boolean) {
        transactionSheetsEnabled.update { enabled }
    }

    fun showTransactionSheet(
        details: NewTransactionSheetDetails,
        shouldShow: () -> Boolean = { true },
    ) = viewModelScope.launch {
        if (canShowTransactionSheet() && shouldShow()) updateTransactionSheet(details)
    }

    private fun canShowTransactionSheet(): Boolean {
        if (wipeState.value.isGateUp || backupRepo.isRestoring.value) return false

        if (_isCriticalUpdateRequired.value) {
            Logger.verbose("Blocked NewTransactionSheet while a critical update is required", context = TAG)
            return false
        }

        if (!transactionSheetsEnabled.value) {
            Logger.verbose("NewTransactionSheet blocked by isNewTransactionSheetEnabled=false", context = TAG)
            return false
        }
        return true
    }

    private fun isLightningReceiptSlotFree(): Boolean =
        transactionSheetsEnabled.value && transactionSheet.value == NewTransactionSheetDetails.EMPTY

    private fun updateTransactionSheet(details: NewTransactionSheetDetails) {
        timedSheetManager.cancelPendingCheck()
        _transactionSheet.update { details }
    }

    /** Receipt status by the payment's hash, txid or USDT transfer id, lowercase. */
    val paykitReceiptStatuses get() = paykitReceiptRepo.statuses

    fun retryPaykitReceipt(paymentId: String) = viewModelScope.launch(bgDispatcher) {
        paykitReceiptRepo.retry(paymentId)
    }

    fun hideNewTransactionSheet() {
        _transactionSheet.update { NewTransactionSheetDetails.EMPTY }
    }

    /** Shows the payment that waits in the store. It leaves the store only once its sheet can show. */
    fun consumePaymentReceivedInBackground() = viewModelScope.launch(bgDispatcher) {
        backgroundReceiveMutex.withLock {
            val generation = connectionRecovery.currentGeneration() ?: return@withLock
            val details = cacheStore.data.first().backgroundReceive ?: return@withLock
            val isShown = withContext(Dispatchers.Main.immediate) {
                val canShow = canShowTransactionSheet() && connectionRecovery.isCurrentGeneration(generation)
                canShow.also { if (it) updateTransactionSheet(details) }
            }
            if (isShown) cacheStore.clearBackgroundReceive(details)
        }
    }

    fun isForegroundServiceRunning(): Boolean = nodeServiceFgState.isForegroundServiceRunning
    // endregion

    // region Sheets
    private var scanResultHandler: ((String) -> Unit)? = null

    fun showScannerSheet(
        isPubkyScan: Boolean = false,
        showBackButton: Boolean = true,
        onResult: ((String) -> Unit)? = null,
    ) {
        scanResultHandler = onResult
        showSheet(
            Sheet.QrScanner(
                isPubkyScan = isPubkyScan,
                showBackButton = showBackButton,
                // A caller with its own handler scans for a setting or a contact, not for a payment.
                readsNearby = !isPubkyScan && onResult == null,
            )
        )
    }

    fun onScannerSheetResult(data: String, suppressQuickPay: Boolean = false) {
        val handler = scanResultHandler
        val shouldHandleAsProtocol = SamRockSetupRequest.isProtocolUrl(data.removeLightningSchemes())
        scanResultHandler = null
        hideSheet(shouldFlushDeferredScan = false)
        if (handler != null && !shouldHandleAsProtocol) {
            viewModelScope.launch {
                delay(SCREEN_TRANSITION_DELAY)
                handler(data)
                flushDeferredScan()
            }
        } else {
            launchScan(
                source = ScanSource.SCANNER_SHEET,
                data = data,
                startDelay = SCREEN_TRANSITION_DELAY,
                routePubkyKeys = true,
                suppressQuickPay = suppressQuickPay,
            )
        }
    }

    fun hideScannerSheet() {
        scanResultHandler = null
        hideSheet()
    }

    fun connectBTCPay(setup: SamRockSetupRequest) {
        viewModelScope.launch {
            updateBTCPayConnectionSheet(setup) {
                it.copy(
                    isConnecting = true,
                    errorText = null,
                )
            }

            samRockRepo.registerBitcoinOnchain(setup)
                .onSuccess {
                    hideSheet()
                    toast(
                        type = Toast.ToastType.SUCCESS,
                        title = context.getString(R.string.btcpay__success_title),
                        description = context.getString(R.string.btcpay__success_description),
                        testTag = "BTCPayConnectedToast",
                    )
                }
                .onFailure {
                    val description = it.message ?: context.getString(R.string.btcpay__request_error)
                    updateBTCPayConnectionSheet(setup) {
                        it.copy(
                            isConnecting = false,
                            errorText = description,
                        )
                    }
                    toast(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.btcpay__error_title),
                        description = description,
                        testTag = "BTCPayConnectionErrorToast",
                    )
                }
        }
    }

    private fun updateBTCPayConnectionSheet(
        setup: SamRockSetupRequest,
        update: (Sheet.BTCPayConnection) -> Sheet.BTCPayConnection,
    ) {
        _currentSheet.update {
            val sheet = it as? Sheet.BTCPayConnection ?: return@update it
            if (sheet.setup == setup) update(sheet) else sheet
        }
    }

    fun showSheet(sheetType: Sheet, canPresent: suspend () -> Boolean = { true }) {
        if (sheetType !is Sheet.SavingsWait) cancelSavingsWait()
        val previousJob = sheetTransitionJob
        transitionSheet = sheetType
        val nextJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            if (!canPresent()) return@launch
            timedSheetManager.cancelPendingCheck()
            if (sheetType !== paymentRequestPreparation.value?.sheet) clearPaymentRequestPreparation()
            val replacedReceive = receiveSheetContext?.takeIf { _currentSheet.value === it.sheet }
            receiveSheetContext = null
            if (_currentSheet.value != null && !replacesSubscriptionReview(sheetType)) {
                val replacesTimedSheet = _currentSheet.value is Sheet.TimedSheet
                _currentSheet.update { null }
                if (replacesTimedSheet) dismissTimedSheet()
                delay(SCREEN_TRANSITION_DELAY)
            }
            if (!canPresent()) return@launch
            receiveSheetContext = (sheetType as? Sheet.Receive)?.let { newReceiveSheetContext(it, replacedReceive) }
            if (!canPresent()) return@launch
            // A stale amount above inbound liquidity would hide the Auto tab until the receive state refreshes
            if (sheetType is Sheet.Receive) walletRepo.setBip21AmountSats(null)
            if (sheetType is Sheet.PubkyAuth && pubkyRepo.requiresProfileRecovery()) {
                hidePubkyAuthWaitToast()
                showPubkyIdentityUnavailableToast()
                return@launch
            }
            _currentSheet.update { sheetType }
        }
        sheetTransitionJob = nextJob
        nextJob.invokeOnCompletion {
            if (sheetTransitionJob === nextJob) {
                sheetTransitionJob = null
                transitionSheet = null
                closeSavingsWaitSheet()
            }
        }
        previousJob?.cancel()
        nextJob.start()
    }

    private fun isPubkyAuthSheetShownOrPending() = _currentSheet.value is Sheet.PubkyAuth ||
        (sheetTransitionJob?.isActive == true && transitionSheet is Sheet.PubkyAuth)

    private fun isSendSheetShownOrPending() = _currentSheet.value is Sheet.Send ||
        (sheetTransitionJob?.isActive == true && transitionSheet is Sheet.Send)

    private fun replacesSubscriptionReview(sheet: Sheet): Boolean {
        if (sheet !is Sheet.Send || !_sendUiState.value.isInitialSubscriptionPayment) return false
        val review = (_currentSheet.value as? Sheet.Subscription)?.route as? SubscriptionRoute.Review ?: return false
        val requestId = _sendUiState.value.incomingPaymentRequestId ?: return false
        return review.id == PaykitSubscriptionId(requestId.paymentRequestId, requestId.counterparty)
    }

    fun hideSheet() = hideSheet(shouldFlushDeferredScan = true)

    private fun hideSheet(shouldFlushDeferredScan: Boolean) {
        if (
            shouldFlushDeferredScan &&
            _currentSheet.value == null &&
            paymentRequestSheetTransitionJob?.isActive == true
        ) {
            return
        }
        paymentRequestPreparation.value?.takeIf { currentSheet.value === it.sheet }?.let {
            dismissedPreparingRequestIds.add(it.request.id)
            clearPaymentRequestPreparation(it)
            if (requestedPaymentRequestId.value == it.request.id) clearRequestedPaymentRequest()
            clearPaymentRequestPresentationRetry(it.request.id)
        }
        if (_currentSheet.value is Sheet.Send || _currentSheet.value is Sheet.SavingsWait) cancelSavingsWait()
        if (_currentSheet.value is Sheet.Send) {
            // A read still preparing belongs to this Send visit: it must not reopen a sheet or reach QuickPay.
            // A scan that closes Send itself keeps running, and no later visit may cancel it.
            if (isRunningScan.get() != true) cancelSendVisitScan() else sendVisitScanJob = null
            cancelAddressValidation()
            hasLeftSendRecipient = true
            sendStateGeneration++
            // A closed send is over: a swap failing for it later gives no contact back to whatever comes next.
            sendSession++
            refreshSendSwipeRunning()
            cancelPreparedFeeReview()
            // A payment still running for the dismissed send, like a slow swap commit, must not block the next.
            if (confirmedPaymentSubmission != null) releaseConfirmedPaymentSubmission()
            cancelHardwarePaymentRequestIfNeeded()
            resetQuickPay()
            quickPayRepo.detachAll()
        }
        scanResultHandler = null
        receiveSheetContext = null
        sheetTransitionJob?.cancel()
        sheetTransitionJob = null
        clearActiveContactPaymentContext()
        when {
            currentSheet.value is Sheet.TimedSheet -> {
                // Only dismiss if manager still has a sheet (user initiated)
                // If manager already cleared it, just update our state
                if (timedSheetManager.currentSheet.value != null) {
                    dismissTimedSheet()
                } else {
                    _currentSheet.update { null }
                }
            }

            else -> _currentSheet.update { null }
        }
        restoreDeferredSubscriptionNotification()
        showQueuedSheet()
        if (shouldFlushDeferredScan) flushDeferredScan()
    }

    // endregion

    // region Toasts
    fun toast(
        type: Toast.ToastType,
        title: String,
        description: String? = null,
        autoHide: Boolean = true,
        visibilityTime: Long = Toast.VISIBILITY_TIME_DEFAULT,
        testTag: String? = null,
        replaceKey: String? = null,
    ) {
        toastManager.enqueue(
            Toast(
                type = type,
                title = title,
                description = description,
                autoHide = autoHide,
                visibilityTime = visibilityTime,
                testTag = testTag,
                replaceKey = replaceKey,
            )
        )
    }

    fun toast(error: Throwable) {
        if (error.isHwUserCancellation()) return
        val description = if (error.isPaykitError()) {
            Logger.error("Paykit error shown as toast", error, context = TAG)
            context.getString(R.string.other__try_again)
        } else {
            error.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.common__error_body)
        }
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.common__error),
            description = description,
        )
    }

    fun toast(toast: Toast) = toastManager.enqueue(toast)

    fun hideToast() = toastManager.dismissCurrentToast()

    fun pauseToast() = toastManager.pauseCurrentToast()

    fun resumeToast() = toastManager.resumeCurrentToast()
    // endregion

    // region security
    private suspend fun resetIsAuthenticatedStateInternal() {
        if (wipeState.value.isGateUp) {
            _isAuthenticated.update { false }
            return
        }
        val settings = settingsStore.data.first()
        val needsAuth = settings.isPinEnabled
        if (needsAuth) lockGeneration++
        _isAuthenticated.value = !needsAuth
        if (!needsAuth) flushDeferredScan()
    }

    fun resetIsAuthenticatedState() {
        viewModelScope.launch {
            resetIsAuthenticatedStateInternal()
        }
    }

    /**
     * Requires the PIN again after the app process moves to the background.
     *
     * Runs without suspending so the lock is applied before the activity can resume.
     */
    fun lockOnBackground() {
        backgroundLocks.incrementAndGet()
        if (wipeState.value.isGateUp) {
            setIsAuthenticated(false)
            return
        }
        if (!isPinEnabled.value) return
        if (!walletRepo.walletExists()) return
        if (lightningRepo.isRecoveryMode.value) return
        lockGeneration++
        _isAuthenticated.update { false }
        Logger.debug("Locked app on background", context = TAG)
    }

    /** Cold recovery reads must not treat the ordinary UI's initial false as a loaded PIN policy. */
    val recoveryPinRequired
        get() = flow<Boolean?> {
            emit(null)
            settingsStore.data.collect { settings ->
                emit(settings.isPinEnabled || keychain.loadString(Keychain.Key.PIN.name) != null)
            }
        }.catch { emit(null) }

    /** Recovery authentication cannot erase a wallet whose cleanup state is unknown. */
    @Synchronized
    fun validateRecoveryPin(pin: String): Boolean = runCatching {
        keychain.accessBlocking {
            val stored = load(Keychain.Key.PIN.name)?.decodeToString() ?: return@accessBlocking false
            val encodedAttempts = load(Keychain.Key.PIN_ATTEMPTS_REMAINING.name)?.decodeToString()
            if (encodedAttempts == RECOVERY_PIN_EXHAUSTED) {
                showRecoveryPinExhausted()
                return@accessBlocking false
            }
            val remaining = if (encodedAttempts == null) {
                Env.PIN_ATTEMPTS
            } else {
                encodedAttempts.toIntOrNull() ?: return@accessBlocking false
            }
            if (remaining !in 1..Env.PIN_ATTEMPTS) return@accessBlocking false
            val next = if (remaining == 1) RECOVERY_PIN_EXHAUSTED else (remaining - 1).toString()
            upsert(Keychain.Key.PIN_ATTEMPTS_REMAINING.name, next.toByteArray())
            if (stored != pin) {
                if (remaining == 1) showRecoveryPinExhausted()
                return@accessBlocking false
            }
            restoreRecoveryPinAttempts()
            true
        }
    }.getOrElse {
        Logger.warn("Recovery authentication is unavailable", it, context = TAG)
        false
    }

    private fun Keychain.BlockingAccess.restoreRecoveryPinAttempts() {
        val counter = Keychain.Key.PIN_ATTEMPTS_REMAINING.name
        try {
            upsert(counter, Env.PIN_ATTEMPTS.toString().toByteArray())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.warn("Failed to reset recovery PIN attempts", e, context = TAG)
            // Only after a match, a missing counter restores the full allowance without encryption.
            delete(counter)
            check(load(counter) == null)
        }
    }

    private fun showRecoveryPinExhausted() {
        toast(
            type = Toast.ToastType.ERROR,
            title = context.getString(R.string.common__error),
            description = context.getString(R.string.security__recovery_pin_exhausted),
        )
    }

    suspend fun validatePin(pin: String): Boolean {
        val locksBeforeCheck = backgroundLocks.get()
        val result = pinVerifier.verify(pin)
        // A check that ends after the app went to the background must not unlock it past that lock
        if (backgroundLocks.get() != locksBeforeCheck) {
            Logger.info("Discarded a PIN check that ended after the app was locked", context = TAG)
            return false
        }
        return pinResultIsCorrect(result)
    }

    private suspend fun pinResultIsCorrect(result: PinResult): Boolean = when (result) {
        PinResult.Correct -> true
        is PinResult.Incorrect, PinResult.LockedOut -> false
        PinResult.Unavailable -> {
            toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.common__error),
                description = context.getString(R.string.security__pin_check_error),
            )
            false
        }
    }

    fun addPin(pin: String) {
        viewModelScope.launch {
            settingsStore.addDismissedSuggestion(Suggestion.SECURE)
        }
        editPin(pin)
    }

    fun editPin(newPin: String) {
        viewModelScope.launch(bgDispatcher) {
            settingsStore.update { it.copy(isPinEnabled = true) }
            keychain.upsertString(Keychain.Key.PIN.name, newPin)
            keychain.upsertString(Keychain.Key.PIN_ATTEMPTS_REMAINING.name, Env.PIN_ATTEMPTS.toString())
        }
    }

    fun removePin() {
        viewModelScope.launch(bgDispatcher) {
            settingsStore.update {
                it.resetPin()
            }
            keychain.delete(Keychain.Key.PIN.name)
            keychain.upsertString(Keychain.Key.PIN_ATTEMPTS_REMAINING.name, Env.PIN_ATTEMPTS.toString())
        }
    }
    // endregion

    private fun isUsdtPaymentInput(input: String): Boolean =
        input.startsWith("ethereum:", ignoreCase = true) ||
            (input.length == USDT_ADDRESS_LENGTH && input.startsWith("0x", ignoreCase = true))

    suspend fun canDecodeClipboard(text: String): Boolean = withContext(bgDispatcher) {
        when {
            isUsdtPaymentInput(text.trim()) ->
                isUsdtEnabled.value && !hasActiveUsdtSend() && parseUsdtPaymentRequest(text.trim()).isSuccess
            else -> SamRockSetupRequest.isProtocolUrl(text) ||
                ClipboardPromptValidator.isSupported(text) { coreService.decode(it) }
        }
    }

    fun onClipboardAutoRead(data: String) {
        if (isUsdtPaymentInput(data.trim()) && (!isUsdtEnabled.value || hasActiveUsdtSend())) return
        viewModelScope.launch {
            mainScreenEffect(MainScreenEffect.ProcessClipboardAutoRead(data))
        }
    }

    private fun onConfirmAmountWarning(warning: SanityWarning) {
        if (!_isAuthenticated.value || isSwipeOfEarlierSend()) return
        val session = swipedOnchainFee?.first ?: sendSession
        // Saved before the swipe goes on, which reads it at once
        _sendUiState.update {
            if (it.session != session) return@update it
            it.copy(
                showSanityWarningDialog = null,
                confirmedWarnings = (it.confirmedWarnings + warning).toImmutableList()
            )
        }
        onSwipeToPay(session)
    }

    private fun onDismissAmountWarning() {
        _sendUiState.update {
            it.copy(showSanityWarningDialog = null)
        }
    }

    private fun onConfirmPay() {
        Logger.debug("Payment checks confirmed, proceeding…", context = TAG)
        val session = swipedOnchainFee?.first ?: sendSession
        sendsEarlierAgain?.let {
            val isApproved = it.session == sendSession && !isSwipeUnchecked
            sendsEarlierAgain = null
            // Another confirmation needs another swipe, also for a send that was opened over that approval
            isSwipeUnchecked = true
            _sendUiState.update { state -> state.copy(shouldConfirmPay = false) }
            if (isApproved) sendEarlierPaymentAgain(it) else setSendEffect(SendEffect.ReviewAgain)
            return
        }
        // The PIN or biometrics were for the send that was swiped, once its warnings were accepted.
        if (isSwipeUnchecked || isSwipeOfEarlierSend()) {
            _sendUiState.update { it.copy(shouldConfirmPay = false) }
            setSendEffect(SendEffect.ReviewAgain)
            return
        }
        preparedFeeReview?.let { review ->
            _sendUiState.update { it.copy(shouldConfirmPay = false) }
            // Only the confirmation of a swipe made on the prepared fee approves it.
            if (review.isSwiped) review.answer.complete(true)
            return
        }
        // The payment of an earlier swipe may have ended while this one was checked or its PIN was entered
        if (showSentAgain(session)) return
        if (
            isSubmittingPaymentRequest || isSoftwarePaymentSubmissionActive ||
            !_sendUiState.value.isHardwareReviewReady
        ) {
            _sendUiState.update { it.copy(shouldConfirmPay = false) }
            // The payment of an earlier send still goes out, so this one can be swiped again.
            if (isSoftwarePaymentSubmissionActive && !isSendSwipeRunning.value) setSendEffect(SendEffect.ReviewAgain)
            return
        }

        val contactPaymentContext = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
        if (_sendUiState.value.isPaymentRequest && contactPaymentContext?.incomingPaymentRequest == null) {
            rejectMismatchedPaymentRequest()
            return
        }

        isSubmittingPaymentRequest = contactPaymentContext?.incomingPaymentRequest != null
        if (_sendUiState.value.hardwareWalletId != null) {
            _sendUiState.update { it.copy(shouldConfirmPay = false) }
            setSendEffect(SendEffect.NavigateToHardwareSign(session))
            return
        }
        isSoftwarePaymentSubmissionActive = true
        // Only an on-chain send: a failed Lightning one can be retried from Savings in the same session
        if (_sendUiState.value.payMethod == SendMethod.ONCHAIN) confirmedSendSession = session
        val submission = Any().also { confirmedPaymentSubmission = it }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val finishSubmission = beginPaymentSubmission()
            try {
                _sendUiState.update { it.copy(shouldConfirmPay = false) }
                whileSendSwipeRuns(session) { proceedWithPayment(contactPaymentContext) }
            } finally {
                finishSubmission()
                if (confirmedPaymentSubmission === submission) releaseConfirmedPaymentSubmission()
            }
        }
    }

    private fun releaseConfirmedPaymentSubmission() {
        confirmedPaymentSubmission = null
        isSubmittingPaymentRequest = false
        isSoftwarePaymentSubmissionActive = false
    }

    override fun onCleared() {
        isSubmittingPaymentRequest = false
    }

    fun beginHardwarePaymentSubmission(): () -> Unit {
        // A try that ends before its last check must not take back the note of an earlier one
        notedPaidAnyway = null
        return beginPaymentSubmission()
    }

    fun beginPaymentReview(): () -> Unit = paykitPaymentRequestRepo.beginPaymentReview()

    private fun beginPaymentSubmission(): () -> Unit {
        val submission = Any()
        synchronized(activePaymentSubmissions) {
            activePaymentSubmissions.add(submission)
            paykitPaymentRequestRepo.setPaymentSubmissionActive(true)
        }
        return {
            synchronized(activePaymentSubmissions) {
                activePaymentSubmissions.remove(submission)
                paykitPaymentRequestRepo.setPaymentSubmissionActive(activePaymentSubmissions.isNotEmpty())
            }
        }
    }

    fun hardwarePaymentIdentity(): String? = pubkyRepo.publicKey.value?.let(PubkyPublicKeyFormat::normalized)

    suspend fun prepareHardwareContactPayment(
        walletId: String? = _sendUiState.value.hardwareWalletId,
        address: String = _sendUiState.value.address,
        requestId: PaykitPaymentRequestId? = activeIncomingPaymentRequest()?.id,
        identity: String? = hardwarePaymentIdentity(),
        signedTx: HwFundingSignedTx? = null,
    ): Boolean {
        val amount = _sendUiState.value.amount
        val contactPaymentContext = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
        val incomingPaymentRequest = contactPaymentContext?.incomingPaymentRequest
        if (!validateHardwarePaymentRequest(incomingPaymentRequest, requestId, identity, signedTx)) return false
        // A retry of the original signed transaction skips this hook in HwSendViewModel.
        // A new Shop payment must consult the durable paymentStarted guard again.
        if (incomingPaymentRequest == null && isPreparedContactPayment(contactPaymentContext)) return true
        val proofPreparation = preparePaymentProof(incomingPaymentRequest, contactPaymentContext)
        val preparedPaymentProofRequest = proofPreparation.getOrElse {
            handlePaymentPreparationFailure(it, contactPaymentContext)
            return false
        }
        var proofStarted = false
        if (!prepareContactPayment(contactPaymentContext) {
                if (preparedPaymentProofRequest == null) {
                    Result.success(Unit)
                } else {
                    // Persist the signed original receipt and cleanup boundary before consuming its endpoint.
                    paykitPaymentProofRepo.markOnchainPaymentStarted(
                        requireNotNull(incomingPaymentRequest),
                        address,
                        amount,
                        walletId ?: WalletScope.default,
                        contactPaymentContext.privatePaymentContext?.paymentListVersion,
                        signedTx,
                        contactPaymentContext.privatePaymentContext?.previousPaymentListVersion,
                    ).onSuccess { proofStarted = true }
                }
            }
        ) {
            if (proofStarted && incomingPaymentRequest != null && identity != null) {
                paykitPaymentProofRepo.failHardwareOnchainPaymentBeforeDispatch(
                    incomingPaymentRequest,
                    walletId ?: WalletScope.default,
                    identity,
                    hasAttemptedBroadcast = false,
                )
            }
            cancelPaymentProofPreparation(preparedPaymentProofRequest)
            return false
        }
        return incomingPaymentRequest == null || PubkyPublicKeyFormat.matches(identity, pubkyRepo.publicKey.value)
    }

    private fun validateHardwarePaymentRequest(
        request: PaykitPaymentRequest?,
        requestId: PaykitPaymentRequestId?,
        identity: String?,
        signedTx: HwFundingSignedTx?,
    ): Boolean {
        if (request?.let { paykitUsdtPayments.hasBinding(it.id) } == true) {
            rejectMismatchedPaymentRequest()
            return false
        }
        if (request?.id != requestId) return false
        if (request != null &&
            (identity == null || !PubkyPublicKeyFormat.matches(identity, pubkyRepo.publicKey.value))
        ) {
            return false
        }
        return request == null || signedTx != null
    }

    val hardwarePaymentDeadlineAt: Instant?
        get() = synchronized(contactPaymentContextLock) {
            activeContactPaymentContext?.incomingPaymentRequest?.submissionDeadline(paykitPaymentTerms)
        }

    /** A hardware payment ended without a broadcast, also after its last check. */
    suspend fun onHardwarePaymentNotSent() = takeBackPaidAnyway(sendSession)

    suspend fun onHardwarePaymentDeadlineExpired(
        hasAttemptedBroadcast: Boolean,
        requestId: PaykitPaymentRequestId? = activeIncomingPaymentRequest()?.id,
        identity: String? = hardwarePaymentIdentity(),
        walletId: String? = _sendUiState.value.hardwareWalletId,
    ) {
        val context = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
        val request = context?.incomingPaymentRequest ?: return
        if (request.id != requestId || identity == null || walletId == null ||
            walletId != _sendUiState.value.hardwareWalletId ||
            !PubkyPublicKeyFormat.matches(identity, pubkyRepo.publicKey.value)
        ) {
            return
        }
        handleHardwarePaymentFailure(
            PaykitPaymentRequestError.RequestExpired,
            context,
            request,
            walletId,
            identity,
            hasAttemptedBroadcast
        )
    }

    /** The last check before a signed hardware payment goes out, so what was answered about it is noted here. */
    suspend fun authorizeHardwareContactPayment(
        hasAttemptedBroadcast: Boolean,
        requestId: PaykitPaymentRequestId? = activeIncomingPaymentRequest()?.id,
        identity: String? = hardwarePaymentIdentity(),
        walletId: String? = _sendUiState.value.hardwareWalletId,
    ): Boolean {
        val session = sendSession
        if (!canPayFromHardware(hasAttemptedBroadcast, requestId, identity, walletId)) return false
        notePaidAnyway(session)
        return true
    }

    private suspend fun canPayFromHardware(
        hasAttemptedBroadcast: Boolean,
        requestId: PaykitPaymentRequestId?,
        identity: String?,
        walletId: String?,
    ): Boolean {
        val contactPaymentContext = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
        if (contactPaymentContext?.incomingPaymentRequest?.let { paykitUsdtPayments.hasBinding(it.id) } == true) {
            rejectMismatchedPaymentRequest()
            return false
        }
        if (contactPaymentContext?.incomingPaymentRequest?.id != requestId) return false
        val request = contactPaymentContext?.incomingPaymentRequest ?: return true
        if (identity == null || walletId == null) return false
        if (walletId != _sendUiState.value.hardwareWalletId ||
            !PubkyPublicKeyFormat.matches(identity, pubkyRepo.publicKey.value)
        ) {
            return false
        }
        val error = paykitPaymentRequestRepo.ensurePaymentAllowed(request).exceptionOrNull()
        if (walletId != _sendUiState.value.hardwareWalletId ||
            !PubkyPublicKeyFormat.matches(identity, pubkyRepo.publicKey.value) ||
            synchronized(contactPaymentContextLock) { activeContactPaymentContext } != contactPaymentContext
        ) {
            return false
        }
        if (error == null) return true
        return handleHardwarePaymentFailure(
            error,
            contactPaymentContext,
            request,
            walletId,
            identity,
            hasAttemptedBroadcast
        )
    }

    private suspend fun handleHardwarePaymentFailure(
        error: Throwable,
        contactPaymentContext: ContactPaymentContext?,
        request: PaykitPaymentRequest,
        walletId: String,
        identity: String,
        hasAttemptedBroadcast: Boolean,
    ): Boolean {
        if (hasAttemptedBroadcast) {
            toast(error)
            return false
        }

        if (!paykitPaymentProofRepo.failHardwareOnchainPaymentBeforeDispatch(
                request,
                walletId,
                identity,
                hasAttemptedBroadcast,
            )
        ) {
            toast(error)
            return false
        }
        releasePrivatePaymentListIfNeeded(contactPaymentContext)
        synchronized(contactPaymentContextLock) {
            if (preparedContactPaymentContext == contactPaymentContext) preparedContactPaymentContext = null
        }
        isSubmittingPaymentRequest = false
        handlePaymentPreparationFailure(error, contactPaymentContext)
        return false
    }

    suspend fun completeHardwareContactPayment(
        txId: String,
        walletId: String,
        requestId: PaykitPaymentRequestId?,
        identity: String?,
    ): Boolean {
        if (requestId == null) return true
        val completed = paykitPaymentProofRepo.completeHardwareOnchainPayment(requestId, walletId, txId, identity) &&
            PubkyPublicKeyFormat.matches(identity, pubkyRepo.publicKey.value)
        if (!completed) uncertainOnchainPaymentRequestId = requestId
        return completed
    }

    fun acknowledgeHardwarePaymentResolution(txId: String) {
        _sendUiState.update {
            if (it.resolvedHardwarePaymentTxId == txId) it.copy(resolvedHardwarePaymentTxId = null) else it
        }
    }

    /** Applies the durable record's answer to the review. A Shop payment keeps its own retained state. */
    suspend fun applyRetainedSendStatus(
        walletId: String,
        address: String,
        amountSats: ULong,
        status: HwRetainedSendStatus,
    ) {
        val state = _sendUiState.value
        val releasesFeeLock = state.isRetainedHardwarePayment && state.incomingPaymentRequestId == null &&
            status !is HwRetainedSendStatus.Retry
        val defaultSpeed = if (releasesFeeLock) settingsStore.data.first().defaultTransactionSpeed else state.speed
        val wasFeeLocked = _sendUiState.value.isRetainedHardwarePayment
        _sendUiState.update { it.withRetainedSendStatus(walletId, address, amountSats, status, defaultSpeed) }
        val isFeeLocked = _sendUiState.value.isRetainedHardwarePayment
        if (isFeeLocked) cancelOnchainSendRefresh()
        if (isFeeLocked == wasFeeLocked) return
        updateCanSwitchWallet()
        if (isFeeLocked) return
        _sendUiState.update { it.copy(isAmountInputValid = validateAmount(it.amount)) }
        refreshOnchainSendIfNeeded()
    }

    /**
     * The original fee only holds on the review, so Amount can switch funding source and edit the payment. The review
     * locks it again when it reads the record. A Shop payment keeps its own lock.
     */
    suspend fun releaseRetainedFeeLock() {
        val state = _sendUiState.value
        if (!state.isRetainedHardwarePayment || state.incomingPaymentRequestId != null) return
        val defaultSpeed = settingsStore.data.first().defaultTransactionSpeed
        _sendUiState.update { it.withoutRetainedFeeLock(defaultSpeed) }
        _sendUiState.update { it.copy(isAmountInputValid = validateAmount(it.amount)) }
        updateCanSwitchWallet()
    }

    /** One consent covers one signing attempt: the sign flow holds it from here, and the review asks again. */
    fun consumeRetainedSendConsent() {
        _sendUiState.update {
            it.copy(
                retainedSendCheck = it.retainedSendCheck?.takeUnless { check -> check.isBlocking },
                confirmedWarnings = (it.confirmedWarnings - SanityWarning.RETAINED_HARDWARE_SEND).toImmutableList(),
            )
        }
    }

    fun onHardwareSignCancelled() {
        cancelHardwarePaymentRequestIfNeeded()
    }

    private fun cancelHardwarePaymentRequestIfNeeded() {
        val request = synchronized(contactPaymentContextLock) {
            activeContactPaymentContext
                ?.takeIf { it == preparedContactPaymentContext && _sendUiState.value.hardwareWalletId != null }
                ?.incomingPaymentRequest
        }
        // A returned Core result may still lack a durable txid when its candidate save failed.
        // Dismissing that uncertain original payment must not reopen its started proof for a new send.
        if (request == null || uncertainOnchainPaymentRequestId == request.id) {
            isSubmittingPaymentRequest = false
            return
        }

        viewModelScope.launch {
            try {
                paykitPaymentProofRepo.cancelPreparation(request)
            } finally {
                isSubmittingPaymentRequest = false
            }
        }
    }

    fun onSendSuccess(
        details: NewTransactionSheetDetails,
        allowDuplicateHash: Boolean = false,
        walletId: String = WalletScope.default,
        navigate: Boolean = true,
        syncContact: Boolean = true,
        contactPaymentContext: ContactPaymentContext? = currentContactPaymentContext(),
        paidSession: Long? = null,
    ) {
        if (paidSession != null) sentSend = SentSend(paidSession, SendEffect.PaymentSuccess)
        details.paymentHashOrTxId?.let {
            val isNewPayment = synchronized(processedPaymentsLock) {
                processedPayments.add(it)
            }
            when {
                isNewPayment -> if (syncContact) syncContactForActivity(it, contactPaymentContext, walletId)
                !allowDuplicateHash -> {
                    Logger.debug("Skipped duplicate processed payment '$it'", context = TAG)
                    return
                }
            }
        }

        _successSendUiState.update { details }
        if (navigate) setSendEffect(SendEffect.PaymentSuccess)
    }

    private fun syncContactForActivity(
        paymentHashOrTxId: String,
        contactPaymentContext: ContactPaymentContext? = currentContactPaymentContext(),
        walletId: String = WalletScope.default,
        isPendingOnly: Boolean = false,
    ) {
        val openRequestId = activeIncomingPaymentRequest()?.id
        val contactContext = synchronized(contactPaymentContextLock) {
            val pendingContext = pendingContactPaymentContexts.remove(paymentHashOrTxId)
            val context = pendingContext ?: contactPaymentContext.takeUnless { isPendingOnly }
            if (pendingContext == null && activeContactPaymentContext === context) {
                activeContactPaymentContext = null
            }
            if (preparedContactPaymentContext == context) preparedContactPaymentContext = null
            context
        }
        // An earlier send that ends, like a pending one settling later, leaves the send under way alone.
        if (!isPendingOnly && contactContext?.incomingPaymentRequest?.id == openRequestId) {
            isSubmittingPaymentRequest = false
        }
        contactContext ?: return

        viewModelScope.launch {
            activityRepo.setContact(
                contactPublicKey = contactContext.publicKey,
                forPaymentId = paymentHashOrTxId,
                syncLdkPayments = walletId == WalletScope.default,
                walletId = walletId,
            )
        }
    }

    private fun requiresPrivatePaymentListConsumption(context: ContactPaymentContext?): Boolean =
        !_sendUiState.value.paykitUsesUsdt && context?.privatePaymentContext?.paymentListVersion != null

    private suspend fun claimIncomingPaymentRequestIfNeeded(context: ContactPaymentContext?): Result<Unit> {
        val request = context?.incomingPaymentRequest ?: return Result.success(Unit)
        if (request.requiresAcceptance && !requiresPrivatePaymentListConsumption(context)) return Result.success(Unit)
        return paykitPaymentRequestRepo.claimForPayment(request)
    }

    private suspend fun consumePrivatePaymentListIfNeeded(context: ContactPaymentContext?): Result<Unit> {
        context ?: return Result.success(Unit)
        if (_sendUiState.value.paykitUsesUsdt) return Result.success(Unit)
        val privatePaymentContext = context.privatePaymentContext ?: return Result.success(Unit)
        return privatePaykitRepo.consumePrivatePaymentList(context.publicKey, privatePaymentContext)
    }

    private suspend fun releasePrivatePaymentListIfNeeded(context: ContactPaymentContext?) {
        if (context?.incomingPaymentRequest == null) return
        val privatePaymentContext = context.privatePaymentContext ?: return
        privatePaykitRepo.releasePrivatePaymentList(context.publicKey, privatePaymentContext)
    }

    private suspend fun acceptIncomingPaymentRequestIfNeeded(context: ContactPaymentContext?): Result<Unit> {
        val request = context?.incomingPaymentRequest ?: return Result.success(Unit)
        return paykitPaymentRequestRepo.accept(request)
    }

    fun showPaymentRequests() {
        showSheet(Sheet.PaymentRequests)
        viewModelScope.launch { refreshPaymentRequestTargetsForPicker() }
    }

    fun showPaymentRequestRecipient() {
        showSheet(Sheet.Receive(route = ReceiveRoute.PaymentRequestRecipient))
        viewModelScope.launch { refreshPaymentRequestTargetsForPicker() }
    }

    fun showSubscriptionCreator() {
        showSheet(Sheet.CreateSubscription)
        viewModelScope.launch { refreshPaymentRequestTargetsForPicker() }
    }

    /**
     * Settles the recipient picker on open: no profile means no saved contacts, a stored profile that is not signed in
     * (restoring, or its restore failed) cannot be checked, and saved contacts that are not loaded and not loading are
     * loaded again, which retries a failed load.
     */
    private suspend fun refreshPaymentRequestTargetsForPicker() {
        if (pubkyRepo.publicKey.value == null) {
            // A stored profile whose session failed to restore is not "no profile": its contacts cannot be checked.
            val hasStoredProfile = pubkyRepo.isRestoringSession.value ||
                runSuspendCatching { pubkyRepo.hasIdentity() }.getOrDefault(true)
            if (hasStoredProfile) {
                paykitPaymentRequestRepo.markEligibleTargetsUnknown()
            } else {
                paykitPaymentRequestRepo.markNoEligibleTargets()
            }
            return
        }
        if (pubkyRepo.contactsLoadVersion.value == 0L) {
            paykitPaymentRequestRepo.markEligibleTargetsLoading()
            if (pubkyRepo.isLoadingContacts.value) {
                pubkyRepo.isLoadingContacts.first { !it }
            } else {
                pubkyRepo.loadContacts()
            }
            // The load can also end cancelled, which marks no completion.
            if (pubkyRepo.contactsLoadVersion.value == 0L) {
                paykitPaymentRequestRepo.markEligibleTargetsUnknown()
                return
            }
        }
        refreshPaymentRequestTargets(force = true)
    }

    fun subscription(id: PaykitSubscriptionId): PaykitSubscription? =
        paykitPaymentRequestRepo.subscriptions.value.firstOrNull { it.id == id }

    fun subscriptionAcceptedAt(id: PaykitSubscriptionId) =
        subscription(id)?.let(paykitPaymentRequestRepo::acceptedAt)

    suspend fun acceptSubscriptionAndStartPayment(
        displayedSubscription: PaykitSubscription,
    ): Result<Boolean> {
        val walletGeneration = connectionRecovery.currentGeneration()
        if (!canPrepareSend(walletGeneration)) return Result.failure(PaykitPaymentRequestError.RequestUnavailable)
        if (!_isAcceptingSubscription.compareAndSet(false, true)) {
            return Result.failure<Boolean>(PaykitPaymentRequestError.OperationInProgress).onFailure(::toast)
        }

        return try {
            runSuspendCatching {
                val subscription = subscription(displayedSubscription.id)
                    ?.takeIf { it == displayedSubscription }
                    ?: throw PaykitPaymentRequestError.RequestUnavailable
                val acceptance = paykitPaymentRequestRepo.accept(subscription)
                if (!canPrepareSend(walletGeneration)) throw PaykitPaymentRequestError.RequestUnavailable
                val acceptedDueRequest = acceptance.getOrThrow()
                if (acceptedDueRequest == null) {
                    val accepted = subscription(displayedSubscription.id)
                    if (accepted?.lifecycleState != PaymentRequestLifecycleState.ACTIVE_RECURRING) {
                        throw PaykitPaymentRequestError.RequestUnavailable
                    }
                    return@runSuspendCatching false
                }

                val resolution = privatePaykitRepo.beginPaymentRequestWaitingForUpdatedList(acceptedDueRequest)
                    .getOrElse { error ->
                        if (!showInitialSubscriptionPaymentFailure(acceptedDueRequest, error, walletGeneration)) {
                            throw PaykitPaymentRequestError.RequestUnavailable
                        }
                        return@runSuspendCatching true
                    }
                if (!canPrepareSend(walletGeneration)) throw PaykitPaymentRequestError.RequestUnavailable
                if (resolution !is PublicPaykitPaymentResult.Opened) {
                    if (!showInitialSubscriptionPaymentFailure(
                            acceptedDueRequest,
                            PaykitPaymentRequestError.RequestUnavailable,
                            walletGeneration,
                        )
                    ) {
                        throw PaykitPaymentRequestError.RequestUnavailable
                    }
                    return@runSuspendCatching true
                }
                val scanJob = openContactPayment(
                    paymentRequest = resolution.paymentRequest,
                    publicKey = acceptedDueRequest.counterparty,
                    privatePaymentContext = resolution.privatePaymentContext,
                    incomingPaymentRequest = acceptedDueRequest,
                    endpoints = resolution.endpoints,
                    isInitialSubscriptionPayment = true,
                    walletGeneration = walletGeneration,
                )
                scanJob?.join()
                sheetTransitionJob?.join()
                if (!canPrepareSend(walletGeneration)) throw PaykitPaymentRequestError.RequestUnavailable
                if (_currentSheet.value !is Sheet.Send && !showUsdtEnablePrompt) {
                    val paymentContext = synchronized(contactPaymentContextLock) { activeContactPaymentContext }
                    paykitPaymentRequestRepo.markPresented(acceptedDueRequest)
                    if (!canPrepareSend(walletGeneration)) {
                        clearCancelledContactContext(paymentContext)
                        throw PaykitPaymentRequestError.RequestUnavailable
                    }
                    val error = PaykitPaymentRequestError.RequestUnavailable
                    val failure = error.toSendFailureDetails(
                        context,
                        _sendUiState.value.currentLightningPaymentRequest()
                    )
                    showSheet(Sheet.Send(SendRoute.errorFromFailure(failure))) { canPrepareSend(walletGeneration) }
                }
                true
            }.onFailure { if (canPrepareSend(walletGeneration)) toast(it) }
        } finally {
            _isAcceptingSubscription.update { false }
        }
    }

    private suspend fun showInitialSubscriptionPaymentFailure(
        request: PaykitPaymentRequest,
        error: Throwable,
        walletGeneration: Long?,
    ): Boolean {
        if (!canPrepareSend(walletGeneration)) return false
        val paymentContext = ContactPaymentContext(
            publicKey = request.counterparty,
            incomingPaymentRequest = request,
            isInitialSubscriptionPayment = true,
        )
        val profile = pubkyRepo.contacts.value.firstOrNull {
            PubkyPublicKeyFormat.matches(it.publicKey, request.counterparty)
        } ?: PubkyProfile.placeholder(request.counterparty)
        if (!resetSendState(
                contactPaymentProfile = profile,
                isPaymentRequest = true,
                isSubscriptionPayment = true,
                isInitialSubscriptionPayment = true,
                incomingPaymentRequestId = request.id,
                walletGeneration = walletGeneration,
            )
        ) {
            return false
        }
        setActiveContactPaymentContext(paymentContext)
        _sendUiState.update { it.copy(requiresAmountReview = request.pricing.conversion != null) }
        paykitPaymentRequestRepo.markPresented(request)
        if (!canPrepareSend(walletGeneration)) {
            clearCancelledContactContext(paymentContext)
            return false
        }
        val failure = error.toSendFailureDetails(context, paymentRequest = null)
        if (_currentSheet.value is Sheet.Send) {
            setSendEffect(SendEffect.NavigateToError(failure)) { canPrepareSend(walletGeneration) }
        } else {
            showSheet(Sheet.Send(SendRoute.errorFromFailure(failure))) { canPrepareSend(walletGeneration) }
        }
        return true
    }

    suspend fun cancelSubscription(id: PaykitSubscriptionId): Result<Unit> = viewModelScope.async {
        val subscription = subscription(id) ?: return@async Result.failure(PaykitPaymentRequestError.RequestUnavailable)
        paykitPaymentRequestRepo.cancel(subscription)
            .onFailure(::toast)
    }.await()

    fun createSubscription(
        draft: PaykitSubscriptionDraft,
        target: PaykitPaymentRequestTarget,
        onCreated: (PaykitSubscription) -> Unit,
    ) {
        val sourceSheet = currentSheet.value.takeIf { it is Sheet.CreateSubscription }
        viewModelScope.launch {
            paykitPaymentRequestRepo.proposeSubscription(
                draft = draft,
                target = target,
                savedPublicKeys = pubkyRepo.contacts.value.map { it.publicKey },
            ).onSuccess { creation ->
                val creatorIsCurrent = PubkyPublicKeyFormat.matches(
                    creation.creatorIdentity,
                    pubkyRepo.publicKey.value,
                )
                if (creation.wasPublishedToActiveState && creatorIsCurrent) {
                    onCreated(creation.subscription)
                } else {
                    if (sourceSheet != null && currentSheet.value === sourceSheet) hideSheet()
                    toast(
                        type = Toast.ToastType.INFO,
                        title = context.getString(R.string.subscriptions__title),
                        description = context.getString(R.string.subscriptions__proposal_queued_description),
                        testTag = "SubscriptionProposalQueuedToast",
                    )
                }
            }.onFailure {
                if (it is PaykitPaymentRequestError.SubscriptionTooLong) {
                    toast(
                        type = Toast.ToastType.ERROR,
                        title = context.getString(R.string.common__error),
                        description = context.getString(R.string.subscriptions__content_too_long),
                    )
                } else {
                    toast(it)
                }
            }
        }
    }

    fun openIncomingPaymentRequest(id: PaykitPaymentRequestId) {
        openIncomingPaymentRequestWithTags(id, emptyList())
    }

    fun openIncomingPaymentRequestWithTags(id: PaykitPaymentRequestId, tags: List<String>) {
        val request = paykitPaymentRequestRepo.pendingRequest(id) ?: return
        val reminder = subscriptionNotificationToDefer()
        if (paykitPaymentRequestRepo.isProcessing(request) ||
            (requestedPaymentRequestId.value != null && reminder == null)
        ) {
            toast(PaykitPaymentRequestError.OperationInProgress)
            return
        }
        if (reminder != null) deferredSubscriptionNotification = reminder
        dismissedPreparingRequestIds.remove(id)
        invalidatePaymentRequestPresentation()
        clearPaymentRequestPresentationRetry(id)
        _requestedPaymentRequestId.update { id }
        requestedPaymentRequestIdentity = null
        requestedPaymentRequest = request
        shouldRestorePaymentRequestSheet = _currentSheet.value is Sheet.PaymentRequests
        requestedPaymentRequestTags = tags.filter(String::isNotBlank).distinct().toImmutableList()

        if (
            _currentSheet.value is Sheet.PaymentRequests ||
            _currentSheet.value is Sheet.Subscription ||
            _currentSheet.value is Sheet.Send
        ) {
            hideSheet(shouldFlushDeferredScan = false)
            paymentRequestSheetTransitionJob?.cancel()
            val job = viewModelScope.launch {
                delay(SCREEN_TRANSITION_DELAY)
                paymentRequestSheetTransitionJob = null
                presentNextIncomingPaykitPaymentRequest()
            }
            paymentRequestSheetTransitionJob = job
        } else {
            viewModelScope.launch { presentNextIncomingPaykitPaymentRequest() }
        }
    }

    fun retryIncomingPaymentRequest(id: PaykitPaymentRequestId) {
        if (_sendUiState.value.isInitialSubscriptionPayment && _currentSheet.value is Sheet.Send) {
            retryInitialSubscriptionPaymentInCurrentSheet(id, _sendUiState.value.selectedTags)
            return
        }
        clearActiveContactPaymentContext()
        viewModelScope.launch {
            refreshIncomingPaykitPaymentRequests(forceFresh = true)
            openIncomingPaymentRequestWithTags(id, _sendUiState.value.selectedTags)
        }
    }

    private fun retryInitialSubscriptionPaymentInCurrentSheet(
        id: PaykitPaymentRequestId,
        tags: ImmutableList<String>,
    ) {
        val walletGeneration = connectionRecovery.currentGeneration()
        if (!connectionRecovery.isCurrentGeneration(walletGeneration)) return
        if (!_isRetryingInitialSubscriptionPayment.compareAndSet(false, true)) {
            toast(PaykitPaymentRequestError.OperationInProgress)
            return
        }
        viewModelScope.launch {
            try {
                if (!canPrepareSend(walletGeneration)) return@launch
                clearActiveContactPaymentContext()
                refreshIncomingPaykitPaymentRequests(forceFresh = true)
                if (!canPrepareSend(walletGeneration)) return@launch
                val request = paykitPaymentRequestRepo.pendingRequest(id) ?: run {
                    toast(PaykitPaymentRequestError.RequestUnavailable)
                    return@launch
                }
                val resolution = privatePaykitRepo.beginPaymentRequestWaitingForUpdatedList(request).getOrElse {
                    showInitialSubscriptionPaymentFailure(request, it, walletGeneration)
                    return@launch
                }
                if (!canPrepareSend(walletGeneration)) return@launch
                if (resolution !is PublicPaykitPaymentResult.Opened) {
                    showInitialSubscriptionPaymentFailure(
                        request,
                        PaykitPaymentRequestError.RequestUnavailable,
                        walletGeneration,
                    )
                    return@launch
                }
                val scanJob = openContactPayment(
                    paymentRequest = resolution.paymentRequest,
                    publicKey = request.counterparty,
                    privatePaymentContext = resolution.privatePaymentContext,
                    incomingPaymentRequest = request,
                    endpoints = resolution.endpoints,
                    isInitialSubscriptionPayment = true,
                    selectedTags = tags,
                    walletGeneration = walletGeneration,
                )
                scanJob?.join()
            } finally {
                _isRetryingInitialSubscriptionPayment.update { false }
            }
        }
    }

    suspend fun dismissIncomingPaymentRequest(request: PaykitPaymentRequest): Result<Unit> {
        if (requestedPaymentRequestId.value == request.id || request.id in _rejectingPaymentRequestIds.value) {
            return Result.failure<Unit>(PaykitPaymentRequestError.OperationInProgress).onFailure(::toast)
        }
        _rejectingPaymentRequestIds.update { it + request.id }
        return try {
            paykitPaymentRequestRepo.dismiss(request).onFailure(::toast)
        } finally {
            _rejectingPaymentRequestIds.update { it - request.id }
        }
    }

    private suspend fun createPaymentRequest(
        draft: PaykitPaymentRequestDraft,
        target: PaykitPaymentRequestTarget,
    ): Result<PaykitPaymentRequestCreation> = paykitPaymentRequestRepo.propose(
        draft = draft,
        target = target,
        savedPublicKeys = pubkyRepo.contacts.value.map { it.publicKey },
    )

    fun createPaymentRequest(
        draft: PaykitPaymentRequestDraft,
        target: PaykitPaymentRequestTarget,
        onCreated: (PaykitPaymentRequest) -> Unit,
    ) {
        val sourceReceiveSheet = currentSheet.value as? Sheet.Receive
        viewModelScope.launch {
            createPaymentRequest(draft, target)
                .onSuccess { creation ->
                    val creatorIsCurrent = PubkyPublicKeyFormat.matches(
                        creation.creatorIdentity,
                        pubkyRepo.publicKey.value,
                    )
                    if (creation.wasPublishedToActiveState && creatorIsCurrent) {
                        onCreated(creation.request)
                    } else {
                        if (sourceReceiveSheet != null && currentSheet.value === sourceReceiveSheet) hideSheet()
                        toast(
                            type = Toast.ToastType.INFO,
                            title = context.getString(R.string.wallet__payment_request),
                            description = context.getString(R.string.wallet__payment_request_queued_description),
                            testTag = "PaymentRequestQueuedToast",
                        )
                    }
                }
                .onFailure {
                    if (it is PaykitPaymentRequestError.RequestTooLong) {
                        toast(
                            type = Toast.ToastType.ERROR,
                            title = context.getString(R.string.common__error),
                            description = context.getString(R.string.wallet__payment_request_note_too_long),
                        )
                    } else {
                        toast(it)
                    }
                }
        }
    }

    private fun handlePaymentPreparationFailure(
        error: Throwable,
        contactPaymentContext: ContactPaymentContext?,
        isSendCurrent: Boolean = true,
    ) {
        if (isSendCurrent && contactPaymentContext?.isInitialSubscriptionPayment == true) {
            setSendEffect(
                SendEffect.NavigateToError(
                    error.toSendFailureDetails(context, _sendUiState.value.currentLightningPaymentRequest())
                )
            )
        } else {
            toast(error)
            if (isSendCurrent) hideSheet()
        }
        if (contactPaymentContext?.incomingPaymentRequest != null) {
            viewModelScope.launch {
                refreshIncomingPaykitPaymentRequests(PaykitPaymentRequestRefreshMode.STORED, forceFresh = true)
            }
        }
    }

    fun handleDeeplinkIntent(intent: Intent) {
        if (intent.action !in DEEPLINK_ACTIONS) return
        intent.data?.let { uri ->
            Logger.debug("Received deeplink '${uri.toString().sanitizedDeeplinkLogValue()}'", context = TAG)
            // A tapped tag goes through the same refusal as a scanner read.
            val value = if (intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED) {
                nfcPaymentRequest(uri.toString()) ?: return showNfcReadError()
            } else {
                uri.toString()
            }
            processDeeplink(uri, value)
        }
    }

    private fun showNfcReadError() = toast(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.other__nfc_read_error_title),
        description = context.getString(R.string.other__nfc_read_error_text),
    )

    fun onUsbDeviceAttached(
        deviceId: String? = null,
        deviceModel: String = "",
        vendor: HwWalletVendor? = null,
    ) {
        hwWalletRepo.onTransportRestored(TransportType.USB, vendor)
        deviceId ?: return

        viewModelScope.launch {
            if (hwWalletRepo.hasKnownDevice(deviceId, vendor)) return@launch
            if (isHighPrioritySheet(_currentSheet.value) || isSavingsWaiting()) return@launch
            if (_currentSheet.value is Sheet.Hardware) return@launch

            showSheet(
                Sheet.Hardware(
                    route = HardwareRoute.Found(
                        deviceId = deviceId,
                        deviceModel = deviceModel,
                        vendor = vendor ?: HwWalletVendor.TREZOR,
                    ),
                )
            )
        }
    }

    fun submitPairingCode(code: String) = hwWalletRepo.submitPairingCode(code)

    fun cancelPairingCode() = hwWalletRepo.cancelPairingCode()

    /**
     * The device asks for its one-time pairing code mid-connect, which can happen on
     * any screen via silent reconnects, so the sheet is shown app-wide. High-priority
     * sheets are not interrupted: the pairing sheet waits until the active sheet closes.
     */
    private fun showPairingCodeSheet(requestId: Long) {
        if (isHighPrioritySheet(_currentSheet.value) || isSavingsWaiting()) {
            queuedPairingCodeRequestId = requestId
            return
        }

        // The Connect Hardware flow drives pair-code requests through its own NavHost. An app-wide
        // PairCode sheet has no connect back stack to preserve, so replace its start route when the
        // device requests a new code and force the input state to reset.
        val currentSheet = _currentSheet.value
        if (currentSheet is Sheet.Hardware) {
            if (currentSheet.route is HardwareRoute.PairCode && currentSheet.route.requestId != requestId) {
                _currentSheet.update { Sheet.Hardware(route = HardwareRoute.PairCode(requestId)) }
            }
            return
        }

        queuedPairingCodeRequestId = null
        showSheet(Sheet.Hardware(route = HardwareRoute.PairCode(requestId)))
    }

    private fun showQueuedSheet() {
        if (!isConnectionClosedQueued) return showQueuedPairingCodeSheet()
        isConnectionClosedQueued = false
        showSheet(Sheet.ConnectionClosed)
    }

    private fun showQueuedPairingCodeSheet() {
        val requestId = queuedPairingCodeRequestId ?: return
        if (!hwWalletRepo.needsPairingCode.value) {
            queuedPairingCodeRequestId = null
            return
        }

        showPairingCodeSheet(requestId)
    }

    private fun isHighPrioritySheet(sheet: Sheet?) = sheet is Sheet.Send ||
        sheet is Sheet.BTCPayConnection ||
        sheet is Sheet.LnurlAuth ||
        sheet is Sheet.Pin ||
        sheet is Sheet.PubkyAuth

    fun discardPendingPubkyImport() {
        viewModelScope.launch {
            pubkyRepo.discardPendingImport()
        }
    }

    private fun processDeeplink(
        uri: Uri,
        value: String = uri.toString(),
        walletGeneration: Long? = connectionRecovery.currentGeneration(),
    ) = viewModelScope.launch {
        val isContactLink = PubkyContactLink.matches(uri)
        if (SamRockSetupRequest.isProtocolUrl(value)) {
            if (!walletRepo.walletExists()) return@launch

            launchScan(
                source = ScanSource.DEEPLINK,
                data = value,
                startDelay = SCREEN_TRANSITION_DELAY,
                walletGeneration = walletGeneration,
            )
            return@launch
        }

        if (ScreenDeepLinks.isScreenDeepLink(uri)) {
            if (!ScreenDeepLinks.shouldQueue(settingsStore.data.first().isDevModeEnabled)) {
                Logger.warn("Ignoring screen deeplink, not queued", context = TAG)
                return@launch
            }

            _pendingScreenDeepLink.value = uri
            return@launch
        }

        if (!isContactLink && uri.isRecoveryModeDeeplink()) {
            lightningRepo.setRecoveryMode(enabled = true)
            delay(SCREEN_TRANSITION_DELAY)
            mainScreenEffect(
                MainScreenEffect.Navigate(
                    route = Routes.RecoveryMode,
                    clearStack = true,
                )
            )
            return@launch
        }

        if (PubkyAuthRequest.isProtocolUrl(value)) {
            launchScan(
                source = ScanSource.DEEPLINK,
                walletGeneration = walletGeneration,
                data = value,
                startDelay = SCREEN_TRANSITION_DELAY,
                allowPubkyAuth = true,
            )
            return@launch
        }

        if (!walletRepo.walletExists()) return@launch

        launchScan(
            source = ScanSource.DEEPLINK,
            walletGeneration = walletGeneration,
            data = value,
            startDelay = SCREEN_TRANSITION_DELAY,
            routePubkyKeys = isContactLink,
        )
    }

    fun consumeScreenDeepLink() {
        _pendingScreenDeepLink.value = null
    }

    private fun Uri.isRecoveryModeDeeplink(): Boolean {
        val normalizedScheme = scheme?.lowercase()
        if (normalizedScheme != BITKIT_SCHEME) return false

        return host == RECOVERY_MODE_DEEPLINK ||
            pathSegments.singleOrNull() == RECOVERY_MODE_DEEPLINK
    }

    private suspend fun handlePubkyAuth(authUrl: String) {
        if (pubkyRepo.requiresProfileRecovery()) return showPubkyIdentityUnavailableToast()
        val isSignup = PubkyAuthRequest.isSignupUrl(authUrl)
        val createsIdentity = isSignup &&
            (
                !PubkyAuthRequest.isGrantSignupUrl(authUrl) ||
                    !runSuspendCatching { pubkyRepo.hasIdentity() }.getOrDefault(true)
                )
        if (createsIdentity) {
            if (rejectPubkySignupForExistingIdentity()) return
            if (pubkyRepo.requiresProfileRecovery()) return showPubkyIdentityUnavailableToast()
            showSheet(Sheet.PubkyAuth(authUrl))
            return
        }

        if (pubkyRepo.publicKey.value == null) {
            if (pubkyRepo.localIdentityPublicKey() == null) return showPubkyIdentityUnavailableToast()
            if (pubkyRepo.requiresProfileRecovery()) return showPubkyIdentityUnavailableToast()
            showSheet(Sheet.PubkyAuth(authUrl))
            return
        }

        val expectedSigner = pubkyRepo.validExpectedSigner(authUrl)
        val publicKey = pubkyRepo.publicKey.value
        if (expectedSigner != null && publicKey != null &&
            !PubkyAuthRequest.isExpectedSigner(expectedSigner, publicKey)
        ) {
            Logger.warn("Refused auth request for another pubky", context = TAG)
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.profile__auth_error_title),
                description = PubkyAuthRequestError.SignerMismatch(expectedSigner).localizedPubkyAuthMessage(context),
            )
            return
        }

        if (!pubkyRepo.hasSecretKey()) {
            ToastEventBus.send(
                type = Toast.ToastType.WARNING,
                title = context.getString(R.string.pubky_auth__use_ring),
                description = context.getString(R.string.pubky_auth__use_ring_desc),
            )
            return
        }
        if (pubkyRepo.requiresProfileRecovery()) return showPubkyIdentityUnavailableToast()
        showSheet(Sheet.PubkyAuth(authUrl))
    }

    private suspend fun showPubkyIdentityUnavailableToast() {
        if (pubkyRepo.requiresProfileRecovery()) {
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.profile__nav_title),
                description = context.getString(R.string.profile__cleanup_pending),
                visibilityTime = Toast.VISIBILITY_TIME_LONG,
            )
            return
        }
        val hasIdentity = runSuspendCatching { pubkyRepo.hasIdentity() }.getOrDefault(true)
        if (hasIdentity) {
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.pubky_auth__identity_unavailable),
                description = context.getString(R.string.pubky_auth__identity_unavailable_desc),
                visibilityTime = Toast.VISIBILITY_TIME_LONG,
            )
            return
        }
        ToastEventBus.send(
            type = Toast.ToastType.WARNING,
            title = context.getString(R.string.pubky_auth__no_identity),
            description = context.getString(R.string.pubky_auth__no_identity_desc),
        )
    }

    private suspend fun rejectPubkySignupForExistingIdentity(): Boolean {
        val hasIdentity = runSuspendCatching { pubkyRepo.hasIdentity() }.getOrElse {
            ToastEventBus.send(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.profile__auth_error_title),
                description = it.localizedPubkyAuthMessage(context),
            )
            return true
        }
        if (!hasIdentity) return false

        ToastEventBus.send(
            type = Toast.ToastType.INFO,
            title = context.getString(R.string.pubky_auth__already_signed_in),
        )
        return true
    }

    // TODO Temporary fix while these schemes can't be decoded https://github.com/synonymdev/bitkit-core/issues/70
    private fun String.removeLightningSchemes(): String = LIGHTNING_SCHEME_PATTERNS.fold(this) { acc, regex ->
        acc.replace(regex, "")
    }

    private fun tryShowTimedSheet(type: TimedSheetType): Boolean {
        if (!canShowTimedSheet()) return false
        _currentSheet.update { Sheet.TimedSheet(type) }
        if (type == TimedSheetType.USDT) isUsdtIntroPresented = true
        return true
    }

    fun checkTimedSheets() = timedSheetManager.onHomeScreenEntered(
        canShowSheet = ::canShowTimedSheet,
        showSheet = { tryShowTimedSheet(it) },
    )

    private suspend fun retryUsdtIntro() {
        if (!isUsdtIntroPresented && usdtSheet.shouldShow()) timedSheetManager.reevaluate()
    }

    private fun canShowTimedSheet() = _isAuthenticated.value && !_showForgotPinSheet.value &&
        _currentSheet.value == null &&
        sheetTransitionJob?.isActive != true &&
        paymentRequestSheetTransitionJob?.isActive != true &&
        _transactionSheet.value == NewTransactionSheetDetails.EMPTY &&
        !showUsdtEnablePrompt &&
        !isScanPendingOrActive() &&
        !_isCriticalUpdateRequired.value

    fun onAppResumed() {
        viewModelScope.launch {
            if (pubkyRepo.sessionRestorationNeedsUpdate.value) showPaykitUpdatePrompt()
            if (isOnline.value == ConnectivityState.CONNECTED) pubkyRepo.restoreSessionIfNeeded()
        }
    }

    private fun showPaykitUpdatePrompt() {
        pubkyRepo.clearSessionRestorationNeedsUpdate()
        toastManager.enqueue(
            Toast(
                type = Toast.ToastType.ERROR,
                title = context.getString(R.string.common__error),
                description = context.getString(R.string.profile__update_required),
                autoHide = true,
                interruptible = false,
            )
        )
    }

    fun onHomeResumed() {
        checkTimedSheets()
        hwWalletRepo.onAppForegrounded()
        viewModelScope.launch {
            if (isPaymentRequestPollingStopped.value) return@launch
            refreshIncomingPaykitPaymentRequests(onlyWhileActive = true)
            if (!isPaymentRequestPollingStopped.value) refreshPaymentRequestTargets(force = true)
        }
    }

    fun onLeftHome() = timedSheetManager.onHomeScreenExited()

    fun dismissTimedSheet() = timedSheetManager.dismissCurrentSheet()

    /**
     * Pair on the prompt to pair a watch: opens the Watch sheet on a pairing with the watch the prompt offered, which
     * is noted as offered only once that pairing succeeded.
     */
    fun pairPromptedWatch() = showSheet(Sheet.Watch(pairNodeId = watchPairSheet.takeOfferedNodeId()))

    @VisibleForTesting
    internal suspend fun checkCriticalAppUpdate(isDebug: Boolean = Env.isDebug) = withContext(bgDispatcher) {
        if (isDebug) return@withContext

        runSuspendCatching {
            appUpdaterService.getReleaseInfo().platforms.android
        }.onSuccess {
            currentCoroutineContext().ensureActive()
            if (it.updateFor(BuildConfig.VERSION_CODE) == AppUpdate.REQUIRED) {
                _isCriticalUpdateRequired.update { true }
                hideNewTransactionSheet()
            }
        }.onFailure {
            Logger.warn("Failure fetching new releases", it, context = TAG)
        }
    }

    companion object {
        private const val TAG = "AppViewModel"
        private val LIGHTNING_SCHEME_PATTERNS = listOf("lightning", "lnurl", "lnurlw", "lnurlc", "lnurlp")
            .map { Regex("^$it:", RegexOption.IGNORE_CASE) }
        private const val SEND_AMOUNT_WARNING_THRESHOLD = 100.0
        private const val TEN_USD = 10
        private const val MAX_BALANCE_FRACTION = 0.5
        private const val MAX_FEE_AMOUNT_RATIO = 0.5
        private const val HW_SEND_FALLBACK_TX_VBYTES = 1_200uL
        private const val HW_SEND_FALLBACK_SATS_PER_VBYTE = 3uL
        private val SCREEN_TRANSITION_DELAY = TRANSITION_SCREEN_MS.milliseconds
        private val SAVINGS_UNAVAILABLE_DELAY = 5.seconds
        private const val POST_RESTORE_PRUNE_DELAY_MS = 30_000L
        private const val AUTH_CHECK_INITIAL_DELAY_MS = 1000L
        private const val AUTH_CHECK_SPLASH_DELAY_MS = 500L
        private const val ADDRESS_VALIDATION_DEBOUNCE_MS = 1000L
        private const val PAYKIT_CHANNEL_USABILITY_REFRESH_DELAY_MS = 5_000L
        private val PAYKIT_PAYMENT_REQUEST_REFRESH_INTERVAL = 10.seconds

        private val PAYKIT_MAINTENANCE_INTERVALS = listOf(30.seconds, 60.seconds)
        private val PAYKIT_PAYMENT_REQUEST_PRESENTATION_RETRY_DELAYS = List(14) { 2.seconds }
        private val PAYKIT_PAYMENT_REQUEST_PRESENTATION_RETRY_INTERVAL = 120.seconds
        private val PUBLIC_PAYKIT_SYNC_DEBOUNCE = 1.seconds
        private val PUBLIC_PAYKIT_BOLT11_REFRESH_WINDOW = 30.minutes

        /** Longest wait for the saved Pubky session before a sign-in link fails. */
        internal val PUBKY_AUTH_DEEPLINK_TIMEOUT = 60.seconds

        /** Pause between Pubky session restore attempts while a sign-in link waits. */
        private val PUBKY_AUTH_DEEPLINK_RETRY_INTERVAL = 3.seconds

        /** Test tag of the toast shown while a sign-in link waits for the Pubky session. */
        internal const val PUBKY_AUTH_WAIT_TOAST_TAG = "PubkyAuthWaitToast"
        internal const val NODE_WAIT_TOAST_TAG = "NodeWaitToast"
        private val NODE_WAIT_TOAST_DELAY = 1.seconds

        /** How long a refusal waits for the first sync of the savings in this run. */
        private val SAVINGS_SYNC_WAIT = 10.seconds
        private val SAVINGS_SYNC_POLL = 1.seconds

        private const val BITKIT_SCHEME = "bitkit"
        private const val RECOVERY_MODE_DEEPLINK = "recovery-mode"

        private const val USDT_ADDRESS_LENGTH = 42

        /** Max characters kept in a scan log id before truncating. */
        private const val SCAN_LOG_ID_MAX_LENGTH = 24

        /** Characters kept on each side of a truncated scan log id. */
        private const val SCAN_LOG_ID_AFFIX_LENGTH = 11

        private val LNURL_WITHDRAW_EXPIRY_SEC = 1.hours.inWholeSeconds.toUInt()

        /** Intent actions carrying a deeplink URI: browsers and apps send VIEW, NFC tag taps send NDEF_DISCOVERED. */
        internal val DEEPLINK_ACTIONS = setOf(Intent.ACTION_VIEW, NfcAdapter.ACTION_NDEF_DISCOVERED)
    }
}

private enum class ScanSource(val label: String) {
    PASTE("paste"),
    SCAN_RESULT("scan result"),
    SCANNER_SHEET("scanner sheet"),
    ADDRESS_CONTINUE("address continue"),
    DEEPLINK("deeplink"),
}

private data class ScheduledScan(
    val job: Job,
    val normalizedInput: String,
    val contactPaymentContext: ContactPaymentContext?,
    val mustComplete: Boolean,
    val walletGeneration: Long?,
)

private data class DeferredScan(
    val source: ScanSource,
    val data: String,
    val startDelay: Duration,
    val routePubkyKeys: Boolean,
    val contactPaymentContext: ContactPaymentContext?,
    val allowPubkyAuth: Boolean,
    val suppressQuickPay: Boolean,
    val walletGeneration: Long?,
    val admission: Deferred<Boolean>,
) {
    val isPubkyAuth: Boolean get() = allowPubkyAuth && PubkyAuthRequest.isProtocolUrl(data)
}

// region send contract
/** Whether the amount and fee on Confirm are final, so a swipe can approve them. */
internal fun SendUiState.canSwipeToPay() = isAmountInputValid &&
    !isFundingSourceLoading &&
    isHardwareReviewReady &&
    !(payMethod == SendMethod.ONCHAIN && onchainFeeUi.isLoading)

@Stable
data class SendUiState(
    /** Tells one send from the next, which a payment link can open at any time. */
    val session: Long = 0L,
    val address: String = "",
    val bolt11: String? = null,
    val addressInput: String = "",
    val isAddressInputValid: Boolean = false,
    val amount: ULong = 0u,
    val isAmountInputValid: Boolean = false,
    val isMaxAmount: Boolean = false,
    /** The amount was picked with Available on a hardware wallet, so it follows that wallet's exact maximum. */
    val isHardwareMax: Boolean = false,
    val isUnified: Boolean = false,
    val canSwitchWallet: Boolean = false,
    val canSwitchFundingSource: Boolean = false,
    val fundingOptions: ImmutableList<SendFundingOption> = persistentListOf(),
    val isFundingSourceLoading: Boolean = false,
    val payMethod: SendMethod = SendMethod.ONCHAIN,
    val selectedTags: ImmutableList<String> = persistentListOf(),
    val decodedInvoice: LightningInvoice? = null,
    val showSanityWarningDialog: SanityWarning? = null,
    val confirmedWarnings: ImmutableList<SanityWarning> = persistentListOf(),
    val shouldConfirmPay: Boolean = false,
    /** Asked before this send is made, as an earlier payment to the same person can still go through. */
    val earlierPaymentQuestion: EarlierPaymentQuestion? = null,
    /** Why this send was refused, while the review is the place to act on it. */
    val refusal: SendRefusal? = null,
    /** The lowest rate in sat/vB the wallet asked for, which the custom fee starts from. */
    val minFeeRate: ULong? = null,
    /** Why no fee is shown at the selected rate, with the rate that works. */
    val feeRefusal: String? = null,
    /** The earlier payment for which an allowance left this request to the user. */
    val heldRequestNote: HeldRequestNote? = null,
    /** The confirmation shows a prepared send's actual mining fee, above the one first reviewed, for approval. */
    val isPreparedFeeReview: Boolean = false,
    val selectedUtxos: ImmutableList<OnchainUtxo>? = null,
    val lnurl: LnurlParams? = null,
    val isLoading: Boolean = false,
    val speed: TransactionSpeed = TransactionSpeed.default(),
    val comment: String = "",
    val feeRates: FeeRates? = null,
    val onchainFeeUi: OnchainFeeUi = OnchainFeeUi(),
    val lightningFeeSats: Long? = null,
    val estimatedRoutingFee: ULong = 0uL,
    /** Bumped when Amount is current again, so it sends a new Max quote; see [AppViewModel.onAmountShown]. */
    val maxQuoteRequest: Int = 0,
    val pendingSparkMaxInvoice: String? = null,
    val lastLightningFee: Long = 0L,
    val contactPaymentProfile: PubkyProfile? = null,
    val isPaymentRequest: Boolean = false,
    val paymentRequestNote: String? = null,
    val isMerchantPaymentRequest: Boolean = false,
    val paykitUsesUsdt: Boolean = false,
    val paykitRateUnavailable: Boolean = false,
    val paykitAmount: String = "",
    val usdtRecipient: String? = null,
    val hardwareWalletId: String? = null,
    val resolvedHardwarePaymentTxId: String? = null,
    val isRetainedHardwarePayment: Boolean = false,
    val hardwareWalletName: String? = null,
    val hardwareAvailableSats: ULong = 0uL,
    val isSubscriptionPayment: Boolean = false,
    val isInitialSubscriptionPayment: Boolean = false,
    val initialSubscriptionPaymentAutoStartPending: Boolean = false,
    val requiresAmountReview: Boolean = false,
    /** The amount of a scanned on-chain request; the payee set it, so it cannot be edited. */
    val fixedOnchainAmount: ULong? = null,
    val initialSubscriptionPaymentNeedsConfirmation: Boolean = false,
    val incomingPaymentRequestId: PaykitPaymentRequestId? = null,
    val retainedSendCheck: RetainedSendCheck? = null,
    val retainedRetryAmountSats: ULong? = null,
    val paykitSwapRoute: PaykitSwapRouteUi? = null,
    val paykitRoute: PaykitRouteUi? = null,
) {
    /** Whether a dialog waits for the user, so the swipe neither runs nor holds the review. */
    val isAsking: Boolean
        get() = showSanityWarningDialog != null || earlierPaymentQuestion != null || refusal != null

    /** The swap route while Spending pays: picking another funding source pays that source directly. */
    val activePaykitSwapRoute: PaykitSwapRouteUi?
        get() = paykitSwapRoute?.takeIf { payMethod == SendMethod.LIGHTNING && hardwareWalletId == null }

    private val currentRetainedSendCheck: RetainedSendCheck?
        get() = retainedSendCheck?.takeIf {
            it.walletId == hardwareWalletId && it.address == address && it.amountSats == amount
        }

    /** An ordinary hardware send cannot be confirmed before its durable record has been read. */
    val isRetainedSendCheckPending: Boolean
        get() = hardwareWalletId != null && incomingPaymentRequestId == null && currentRetainedSendCheck == null

    val needsRetainedSendWarning: Boolean
        get() = currentRetainedSendCheck?.isBlocking == true &&
            SanityWarning.RETAINED_HARDWARE_SEND !in confirmedWarnings

    /** The wallet whose retained send the user accepted replacing for the payment on review. */
    val retainedSendToReplace: String?
        get() = currentRetainedSendCheck
            ?.takeIf { it.isBlocking && SanityWarning.RETAINED_HARDWARE_SEND in confirmedWarnings }
            ?.walletId

    /** The Paykit route this payment takes: a Spark leg runs only while Spending is the source. */
    val routedPaykitRoute: PaykitRouteUi?
        get() = paykitRoute?.takeIf { payMethod == SendMethod.LIGHTNING }

    val awaitsSparkMaxFee: Boolean
        get() = isAmountlessLightningInvoice && pendingSparkMaxInvoice != null &&
            pendingSparkMaxInvoice == decodedInvoice?.bolt11

    val isAmountlessLightningInvoice: Boolean
        get() = payMethod == SendMethod.LIGHTNING && decodedInvoice?.amountSatoshis == 0uL &&
            lnurl == null && paykitRoute == null && !isPaymentRequest && !paykitUsesUsdt

    /** Whether bitkit-core's router picks how this contact payment is paid; USDT and hardware wallets pay as picked. */
    val routesPaykitPayment: Boolean
        get() = !paykitUsesUsdt && hardwareWalletId == null && lnurl !is LnurlParams.LnurlWithdraw

    val canSwitchBitcoinFundingSource: Boolean
        get() = fundingOptions.count { it.enabled && it.source != SendFundingSource.Usdt } > 1

    /** A payment request's confirm step also switches between bitcoin and USDT. */
    val canSwitchConfirmFundingSource: Boolean
        get() = when {
            incomingPaymentRequestId != null && usdtRecipient != null -> fundingOptions.count { it.enabled } > 1
            paykitUsesUsdt -> false
            else -> canSwitchBitcoinFundingSource
        }

    val fixedLightningAmount: ULong?
        get() = decodedInvoice?.amountSatoshis?.takeIf {
            it > 0u && !paykitUsesUsdt && payMethod == SendMethod.LIGHTNING && lnurl == null
        }

    val isHardwareFeeReady: Boolean
        get() = hardwareWalletId == null || (!onchainFeeUi.isLoading && !onchainFeeUi.requiresRefresh)

    val isHardwareReviewReady: Boolean
        get() = isHardwareFeeReady && !isRetainedSendCheckPending

    val isAmountEditable: Boolean
        get() = !isPaymentRequest && fixedLightningAmount == null &&
            !(payMethod == SendMethod.ONCHAIN && fixedOnchainAmount != null)

    val shouldAutomaticallyPay: Boolean
        get() = isInitialSubscriptionPayment && hardwareWalletId == null &&
            !initialSubscriptionPaymentNeedsConfirmation && !requiresAmountReview
}

/** A send that was refused until another payment is dealt with, the one of [activityId]. */
@Immutable
data class SendRefusal(val text: String, val activityId: String?)

/** An answer to [question], for the send of [session] as it was then. */
private data class EarlierPaymentAnswer(
    val session: Long,
    val new: NewPayment,
    val question: EarlierPaymentQuestion,
) {
    fun isFor(session: Long, new: NewPayment, question: EarlierPaymentQuestion) =
        session == this.session && new.evidence == this.new.evidence && question.txid == this.question.txid &&
            question.isReplaced == this.question.isReplaced && question.canPayAnyway
}

/** A Paykit payment routed through a Pubky Swaps provider: the endpoint, the route once quoted, and its provider. */
@Stable
data class PaykitSwapRouteUi(
    val endpoint: PaykitEndpoint,
    val quote: PubkySwapRouteQuote? = null,
    val providerName: String? = null,
    val holdPaymentHash: String? = null,
)

/**
 * A contact payment bitkit-core's router picks the way for: the contact's bitcoin endpoints, whether a Spark leg may
 * reach its on-chain ones, the leg once the router picked one, and the decoded invoice and LNURL a Direct pick pays.
 */
@Stable
data class PaykitRouteUi(
    val endpoints: ImmutableList<PaykitEndpoint>,
    val offersSparkLeg: Boolean = false,
    val serviceLeg: ServiceRouteLeg? = null,
    val invoice: LightningInvoice? = null,
    val lnurl: LnurlParams.LnurlPay? = null,
)

private enum class PaykitRouteOutcome { Direct, Leg, Refused, Stale, SwapFallback }

private fun PaykitEndpoint.isOnchain(): Boolean = MethodId.fromRawValue(methodId)?.isOnchain == true

private fun LnurlParams.LnurlPay.accepts(amount: ULong): Boolean =
    amount in data.minSendableSat()..data.maxSendableSat()

@Immutable
data class OnchainFeeUi(
    val rate: FeeRate = FeeRate.fromSpeed(TransactionSpeed.default()),
    val sats: Long? = null,
    val estimates: ImmutableMap<FeeRate, Long> = persistentMapOf(),
    val isLoading: Boolean = false,
    val requiresRefresh: Boolean = false,
)

/** What the durable record said about one ordinary hardware payment. */
@Immutable
data class RetainedSendCheck(
    val walletId: String,
    val address: String,
    val amountSats: ULong,
    val isBlocking: Boolean,
)

/** [LONG] is one that needs an explanation. */
enum class SavingsWait { NONE, STARTED, LONG }

/**
 * Whether this Savings send waits for the wallet's first on-chain sync ever: before it the wallet has no coins, so the
 * fee estimate falls back to a placeholder. A wallet synced on an earlier run estimates from its stored coins. A
 * hardware wallet pays from its own coins, a prepared fee review was estimated already, and a USDT payment leaves
 * Savings out.
 */
internal fun SendUiState.awaitsSavingsSync(hasSavingsHistory: Boolean): Boolean =
    payMethod == SendMethod.ONCHAIN && hardwareWalletId == null && !isPreparedFeeReview && !paykitUsesUsdt &&
        !hasSavingsHistory

/** Shows the fee of the signed bytes that will go out, and stops it being edited. */
internal fun SendUiState.withLockedRetainedFee(feeRate: ULong, miningFeeSats: ULong): SendUiState = copy(
    isRetainedHardwarePayment = true,
    isAmountInputValid = true,
    speed = TransactionSpeed.Custom(feeRate.toUInt()),
    onchainFeeUi = OnchainFeeUi(rate = FeeRate.CUSTOM, sats = miningFeeSats.toLong()),
)

/**
 * Locks the original fee while the signed bytes can go out again, and unlocks it once the review moves to another
 * payment. A reply for a payment no longer on review changes nothing, and each new answer needs its own consent.
 */
internal fun SendUiState.withRetainedSendStatus(
    walletId: String,
    address: String,
    amountSats: ULong,
    status: HwRetainedSendStatus,
    defaultSpeed: TransactionSpeed,
): SendUiState {
    if (incomingPaymentRequestId != null || hardwareWalletId != walletId ||
        this.address != address || amount != amountSats
    ) {
        return this
    }
    val check = RetainedSendCheck(walletId, address, amountSats, isBlocking = status is HwRetainedSendStatus.Blocking)
    val checked = copy(
        retainedSendCheck = check,
        confirmedWarnings = if (check == retainedSendCheck) {
            confirmedWarnings
        } else {
            (confirmedWarnings - SanityWarning.RETAINED_HARDWARE_SEND).toImmutableList()
        },
    )
    return when (status) {
        is HwRetainedSendStatus.Retry -> checked.withLockedRetainedFee(status.feeRate, status.miningFeeSats)
        HwRetainedSendStatus.Blocking, HwRetainedSendStatus.None ->
            if (isRetainedHardwarePayment) checked.withoutRetainedFeeLock(defaultSpeed) else checked
    }
}

private fun SendUiState.withoutRetainedFeeLock(defaultSpeed: TransactionSpeed): SendUiState = copy(
    isRetainedHardwarePayment = false,
    speed = defaultSpeed,
    onchainFeeUi = OnchainFeeUi(rate = FeeRate.fromSpeed(defaultSpeed)),
)

enum class SanityWarning(
    @StringRes val message: Int,
    val testTag: String,
    @StringRes val title: Int = R.string.common__are_you_sure,
) {
    VALUE_OVER_100_USD(R.string.wallet__send_dialog1, "SendDialog1"),
    OVER_HALF_BALANCE(R.string.wallet__send_dialog2, "SendDialog2"),
    OVER_HALF_USDT_BALANCE(R.string.wallet__send_dialog2_usdt, "SendDialog2"),
    FEE_OVER_HALF_VALUE(R.string.wallet__send_dialog3, "SendDialog3"),
    FEE_OVER_10_USD(R.string.wallet__send_dialog4, "SendDialog4"),
    RETAINED_HARDWARE_SEND(
        R.string.hardware__send_broadcast_uncertain_text,
        "SendDialogRetainedHardwareSend",
        R.string.hardware__send_broadcast_uncertain_title,
    ),
    // TODO SendDialog5 https://github.com/synonymdev/bitkit/blob/master/src/screens/Wallets/Send/ReviewAndSend.tsx#L457-L466
}

enum class SendMethod { ONCHAIN, LIGHTNING }

sealed interface SendFundingSource {
    data object Spending : SendFundingSource
    data object Savings : SendFundingSource
    data object Usdt : SendFundingSource
    data class Hardware(val walletId: String) : SendFundingSource
}

data class SendFundingOption(
    val source: SendFundingSource,
    val name: String? = null,
    /** The balance to show, where it isn't the wallet's own send maximum. */
    val balance: ULong? = null,
    val enabled: Boolean,
    val transportType: TransportType? = null,
    val isConnected: Boolean = false,
)

data class ContactPaymentContext(
    val publicKey: String,
    val privatePaymentContext: PrivatePaykitPaymentContext? = null,
    val incomingPaymentRequest: PaykitPaymentRequest? = null,
    val isInitialSubscriptionPayment: Boolean = false,
    val selectedTags: ImmutableList<String> = persistentListOf(),
    val endpoints: List<Endpoint> = emptyList(),
) {
    fun initialUsdtSubscriptionPayment(at: Instant): PaykitRequestPayment? {
        val request = incomingPaymentRequest ?: return null
        if (!isInitialSubscriptionPayment || request.billingPeriod == null || request.isExpired(at)) return null
        if (request.acceptedPaymentEndpointIdentifiers.toSet() != setOf(MethodId.UsdtArbitrum.rawValue) ||
            endpoints.isEmpty() || endpoints.any { it.methodId != MethodId.UsdtArbitrum }
        ) {
            return null
        }
        val unchangedAmount = when (request.amount.asset) {
            PaykitAsset.USDT -> request.pricing.conversion == null
            PaykitAsset.USD -> {
                val rates = (request.pricing.conversion as? PaymentConversion.Fixed)?.rates.orEmpty()
                val rate = rates.firstOrNull { it.asset == "usdt-arbitrum" } ?: rates.firstOrNull { it.asset == "usdt" }
                rate?.value?.toBigDecimalOrNull()?.compareTo(BigDecimal.ONE) == 0
            }
            else -> false
        }
        if (!unchangedAmount) return null
        return runCatching { request.payment(MethodId.UsdtArbitrum, at) }.getOrNull()?.takeIf { it.isValid(at) }
    }
}

private data class PaymentProofPreparation(
    val endpointIdentifier: String,
    val appId: String,
    val kind: PaykitPaymentProofKind,
)

private data class PaymentRequestPreparation(
    val request: PaykitPaymentRequest,
    val identity: String,
    val generation: Long,
) {
    val sheet = Sheet.Send(SendRoute.Confirm, preparingRequest = request)
}

private data class PaykitContactSyncState(
    val publicKey: String?,
    val contactKeys: Set<String>,
    val contactsLoaded: Boolean,
    val isPaykitEnabled: Boolean,
    val areAllowancesEnabled: Boolean,
    val allowancePauseRevision: Long,
)

sealed class SendEffect {
    data class PopBack(val route: SendRoute) : SendEffect()
    data object NavigateToAddress : SendEffect()
    data object NavigateToAmount : SendEffect()
    data object NavigateToScan : SendEffect()
    data object NavigateToConfirm : SendEffect()
    data object NavigateToUsdtReview : SendEffect()
    data class ShowPaykitConfirmation(val route: SendRoute) : SendEffect()

    /** Signs the send of [session], see [SendUiState.session]. */
    data class NavigateToHardwareSign(val session: Long) : SendEffect()
    data object NavigateToWithdrawConfirm : SendEffect()
    data object NavigateToWithdrawError : SendEffect()
    data object NavigateToCoinSelection : SendEffect()
    data object NavigateToQuickPay : SendEffect()
    data object NavigateToFee : SendEffect()
    data object NavigateToFeeCustom : SendEffect()
    data object NavigateToContacts : SendEffect()
    data object NavigateToComingSoon : SendEffect()
    data object PaymentSuccess : SendEffect()

    /** Shows the review again, ready for another swipe, as the last one paid nothing. */
    data object ReviewAgain : SendEffect()

    data class NavigateToError(
        val failure: SendFailureDetails,
        val retryRoute: SendRetryRoute = SendRetryRoute.Confirm,
    ) : SendEffect()
    data class NavigateToPending(
        val paymentHash: String,
        val amount: Long,
        val observeResolution: Boolean = true,
        val isOnchain: Boolean = false,
        val refusalReason: String? = null,
        val retryRoute: SendRetryRoute = SendRetryRoute.Confirm,
    ) : SendEffect()
}

sealed class MainScreenEffect {
    data class Navigate(
        val route: Routes,
        val clearStack: Boolean = false,
    ) : MainScreenEffect()

    data object NavigateToPubkyChoice : MainScreenEffect()
    data class ProcessClipboardAutoRead(val data: String) : MainScreenEffect()
}

sealed interface SendEvent {
    data object EnterManually : SendEvent
    data object Paste : SendEvent
    data object Scan : SendEvent

    data object AddressReset : SendEvent
    data class AddressChange(val value: String) : SendEvent
    data class AddressContinue(
        val data: String,
        val suppressQuickPay: Boolean = false,
        val isNearbyRead: Boolean = false,
        /** Read by the recipient screen on its own (camera, gallery or nearby), not continued by the user. */
        val isRecipientRead: Boolean = isNearbyRead,
    ) : SendEvent

    data object AmountReset : SendEvent
    data object AmountContinue : SendEvent
    data class AmountChange(val amount: ULong) : SendEvent
    data class AmountMax(val amount: ULong) : SendEvent

    /** The available amount was tapped while the maximum had no quote. */
    data object AmountMaxAskAgain : SendEvent

    data class CoinSelectionContinue(val utxos: List<OnchainUtxo>) : SendEvent

    data class CommentChange(val value: String) : SendEvent

    /** A swipe on the review of the send of [session], see [SendUiState.session]. */
    data class SwipeToPay(val session: Long) : SendEvent
    data object StartInitialSubscriptionPayment : SendEvent
    data object CancelInitialSubscriptionPayment : SendEvent
    data object SpeedAndFee : SendEvent
    data object PaymentMethodSwitch : SendEvent
    data class PaymentMethodSelect(val source: SendFundingSource) : SendEvent
    data class ConfirmAmountWarning(val warning: SanityWarning) : SendEvent
    data class EstimateMaxRoutingFee(val bolt11: String, val maxSendSats: ULong) : SendEvent
    data object DismissAmountWarning : SendEvent
    data object PayConfirmed : SendEvent
    data object ClearPayConfirmation : SendEvent
    data object CancelPayConfirmation : SendEvent

    /** An answer to a dialog about another payment. */
    sealed interface OfEarlierPayment : SendEvent
    data object SendEarlierPaymentAgain : OfEarlierPayment
    data object ViewEarlierPayment : OfEarlierPayment
    data object PayAnyway : OfEarlierPayment
    data object DismissEarlierPayment : OfEarlierPayment
    data object ViewRefusingPayment : OfEarlierPayment
    data object DismissRefusal : OfEarlierPayment

    data object BackToAmount : SendEvent
    data object NavToAddress : SendEvent
    data object Contacts : SendEvent
}

private fun SendEvent.changesReviewedSend(): Boolean = when (this) {
    SendEvent.SpeedAndFee, SendEvent.BackToAmount, SendEvent.NavToAddress, SendEvent.PaymentMethodSwitch,
    is SendEvent.PaymentMethodSelect -> true

    else -> false
}

private class PreparedFeeReview(val feeSats: ULong) {
    val answer = CompletableDeferred<Boolean>()

    @Volatile
    var isSwiped = false

    @Volatile
    var isRouteLost = false
}

/**
 * [isNotified] when the user did not cancel the review themselves, so they are told the payment was not sent.
 * [closesSend] when that send is still the one on screen.
 */
private class PreparedFeeReviewCancelledError(val isNotified: Boolean = false, val closesSend: Boolean = false) :
    OnchainSendReviewEndedError("On-chain send was cancelled at its prepared fee review")

/**
 * How long a prepared send waits for its higher fee to be approved. Its attempt blocks other on-chain sends, wallet
 * backup and Paykit sync meanwhile, and it keeps the fee rate it was prepared at, so the wait is kept to what
 * reading the fee, answering a warning and entering a PIN take.
 */
private val PREPARED_FEE_REVIEW_TIMEOUT = 2.minutes
private val BLOCKING_SEND_TIMEOUT = 2.seconds

private data class SwapRoutedPayment(
    val payment: PubkySwapRoutePayment,
    val holdPaymentHash: String,
    val tagsSaved: Boolean,
    val contactPaymentContext: ContactPaymentContext?,
    val allowanceAttemptId: String?,
    val sendSession: Long,
)

private data class SentSend(
    val session: Long,
    /** Shows the result of the payment. */
    val effect: SendEffect,
    /** What tells a pending payment that can still fail; see [AppViewModel.clearSentSend]. */
    val key: Any? = null,
)

private data class CommittedSwap(
    val sendSession: Long,
    val holdPaymentHash: String,
    val deliveredSat: ULong,
)

private class LightningPaymentFailedError(
    val reason: PaymentFailureReason?,
    val paymentRequest: String?,
) : AppError(reason?.name)

sealed interface LnurlParams {
    data class LnurlPay(val data: LnurlPayData) : LnurlParams
    data class LnurlWithdraw(val data: LnurlWithdrawData) : LnurlParams
}

@Stable
sealed interface QuickPayData {
    val sats: ULong

    /** @property onchainAddress The address the same code offers. */
    @Stable
    data class Bolt11(
        override val sats: ULong,
        val bolt11: String,
        val onchainAddress: String? = null,
    ) : QuickPayData

    @Stable
    data class LnurlPay(override val sats: ULong, val data: LnurlPayData) : QuickPayData
}

@Stable
data class QuickPayRequest(
    val id: Long,
    val data: QuickPayData,
    /** The wallet's lock count when the scan behind this request started. */
    val lockGeneration: Long,
    /**
     * A rescan of a payment QuickPay already tracks: it shows that payment's status without waiting for the node, and
     * never sends a new payment should the tracked one end first.
     */
    val replaysOpenPayment: Boolean = false,
)
// endregion

internal fun resolvePastedPubkyRoute(
    input: String,
    ownPublicKey: String?,
    contacts: List<PubkyProfile>,
    isPaykitEnabled: Boolean = true,
): Routes? {
    if (!isPaykitEnabled) return null

    val normalizedKey = PubkyPublicKeyFormat.canonicalized(input) ?: return null

    if (PubkyPublicKeyFormat.matches(normalizedKey, ownPublicKey)) {
        return Routes.Profile
    }

    if (contacts.any { PubkyPublicKeyFormat.matches(it.publicKey, normalizedKey) }) {
        return Routes.ContactDetail(normalizedKey)
    }

    return Routes.AddContact(normalizedKey)
}

/**
 * One "Allowance Added" description for every offer accepted at once, or null when there is none; [formatNames] joins
 * several names as the locale lists them.
 */
internal fun allowanceOffersAcceptedDescription(
    names: List<String>,
    single: String,
    several: String,
    formatNames: (List<String>) -> String,
): String? {
    return when (names.size) {
        0 -> null
        1 -> single.replace("{name}", names.single())
        else -> several.replace("{names}", formatNames(names))
    }
}
